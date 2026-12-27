package transactions.batching.lithosdex

import akka.actor.ActorRef
import configs.NodeContext
import lithosdex.LDHelpers
import lithosdex.v2.{LD2BuyLits, LD2CandidateContext, LD2Chains, LD2Deployment, LD2FeeAuctions, LD2Orders, LD2PublicGate, LD2Routes, LD2Scripts, LD2Settlement, LD2SettlementBuilder, LD2Streams, LD2Swaps}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{Address, BlockchainContext, NetworkType, Parameters, SignedTransaction, UnsignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import state.synchronization.CompleteMempool
import stratum.CollateralData
import transactions.batching.Batcher
import transactions.batching.arb.{ArbDiscovery, ArbIndex, ArbPool, ArbPoolEntry, ArbPoolKind, ErgoDexArbPool, ErgoDexClArbPool, LithosDexArbPool, LithosDexT2TArbPool, LithosDexV2ArbPool, MachinaHandoff, SigmaUsdArbPool}
import transactions.batching.ergodex.MachinaOrder
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.sigmafi.zc.{ZcAsk, ZcBook, ZcBudget, ZcLot, ZcResolver, ZcRules, ZcTracker}
import transactions.batching.tracking.{PoolDeployment, PoolTracker}
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidateCapital, CapitalEntry, CapitalOrigin}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{Contract, InputUTXO, MainnetEip27Constants, Token, TxBuilder, UTXO}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * Settlement-chain candidate source for LithosDex V2, started when a settlement singleton NFT is
 * configured (`batching.arb.lithosdexV2.settlementNft`).
 *
 * Node I/O, venue authentication, and the combined parent-UTXO AVL+ proof fetch run asynchronously
 * in [[prepare]] on the arb worker. Candidate collection in [[build]] reads only the matching
 * prepared snapshot and emits one chained settlement bundle (initialization followed by one-pair
 * batches carrying the updated venue list and the block's direction list), skipping cleanly when
 * there is no actionable work or on stale state, input conflicts, or tight deadlines. A batch with
 * orders carries no arb, so a pair that opens outside the no-arb band gets an order-less arb batch
 * first. The rollup's tokens leave each batch in fee auctions.
 */
final class LD2ArbSource private[lithosdex](node: NodeContext,
                                            walletRef: ActorRef,
                                            val scripts: LD2Scripts.Compiled,
                                            hubIds: Option[LD2Scripts.FullRangeIds],
                                            budget: CandidateBudget,
                                            minMinerReward: Long,
                                            val customerOrdersEnabled: Boolean = true,
                                            maxBatchesPerBlock: Int = LD2ArbSource.DefaultMaxBatchesPerBlock,
                                            legacyVenues: Vector[(ErgoId, Byte)] = Vector.empty,
                                            listV1Hub: Boolean = LD2ArbSource.DefaultListV1Hub,
                                            externalSources: LD2ArbSource.ExternalSources = LD2ArbSource.ExternalSources(),
                                            useTrueProp: Boolean = false) extends transactions.batching.arb.ArbStage.Preparation {

  import LD2ArbSource._

  private val logger       = LoggerFactory.getLogger(getClass)
  private val parentProofs = new LD2ParentProofs(node.getNodeApi)
  // Final verdicts on which pools and positions a creation or mint contract made.
  private val verdicts     = new LDDeployments.ProvenanceCache()
  private val configuredPools = new LD2VenueRoster.ConfiguredPools(legacyVenues)
  private val cachedArbIndex = new AtomicReference[Option[ArbIndex]](None)

  // Shared immutable script encodings and per-script bounded LRU parse caches + rotating cursors.
  private val orderHex          = scripts.order.ergoTreeHex
  private val streamHex         = scripts.streamOrder.ergoTreeHex
  private val chainHex          = scripts.chainOrder.ergoTreeHex
  private val surplusHex        = scripts.chainSurplus.ergoTreeHex
  private val buyLitHex         = scripts.buyLit.ergoTreeHex
  private val fullRangeGuardHex = scripts.fullRange.guard.ergoTreeHex
  private val clGuardHex        = scripts.cl.guard.ergoTreeHex
  private val orderTreeHash     = scripts.order.hashedPropBytes
  private val streamTreeHash    = scripts.streamOrder.hashedPropBytes
  private val chainTreeHash     = scripts.chainOrder.hashedPropBytes
  private val surplusTreeHash   = scripts.chainSurplus.hashedPropBytes
  private val buyLitTreeHash    = scripts.buyLit.hashedPropBytes

  private val orderCache   = new LD2ScanSupport.ParseCache[LD2ScanSupport.CachedFill](weighValue = _.estimatedBytes)
  private val streamCache  = new LD2ScanSupport.ParseCache[LD2ScanSupport.CachedFill](weighValue = _.estimatedBytes)
  private val chainCache   = new LD2ScanSupport.ParseCache[LD2ScanSupport.CachedFill](weighValue = _.estimatedBytes)
  private val surplusCache = new LD2ScanSupport.ParseCache[LD2Chains.Surplus](weighValue = s => 256 + s.input.bytes.length)
  private val buyLitCache  = new LD2ScanSupport.ParseCache[LD2BuyLits.BuyLitBox](weighValue = b => 128 + b.input.bytes.length)

  private val orderCursor   = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
  private val streamCursor  = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
  private val chainCursor   = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
  private val surplusCursor = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
  private val buyLitCursor  = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)

  @volatile private var preparedSnapshot: Option[PreparedSnapshot] = None
  @volatile private var latestMetrics: Option[LD2ScanSupport.PreparationMetrics] = None
  @volatile private var latestBuildDroppedEligible: Int = 0
  private var cachedBundle: Option[(String, String, Option[Long], Option[String], CandidateBundle)] = None
  // The last reason the arb stake could not fund the producer, so a lasting one is logged once.
  @volatile private var lastSplitRefusal: String = ""
  // The wallet box held for a parent and genesis, so a later build of the same block spends it again.
  private var heldFunding: Option[(String, String, InputUTXO)] = None
  // The last batch attempt that signed, kept so committing it does not sign it again.
  private var lastSigned: Option[(UnsignedTransaction, SignedTransaction)] = None
  // Surplus and LD2_BuyLit boxes no batch could settle on their own, by box ID, with when. Each is
  // passed over for RefusedTtlMs, so a box anyone made to fail cannot hold back the boxes behind it.
  private val refusedBoxes = new AtomicReference(Map.empty[String, Long])
  private val leftOut = new LogOnce(1024)
  // Orders whose payout check threw, each named in the log once per reason.
  private val payoutThrew = new LogOnce(1024)

  /** Telemetry snapshot from the most recent completed preparation. */
  def lastPreparationMetrics: Option[LD2ScanSupport.PreparationMetrics] = latestMetrics

  /** Count of eligible orders on listed pairs not settled in the most recent build. */
  def lastBuildDroppedEligible: Int = latestBuildDroppedEligible

  /** A failed proof may be retried once by the arb actor for the same parent. */
  def ready(parent: String): Boolean =
    preparedSnapshot.exists(s => s.parentHeaderId == parent && (s.venues.isEmpty || s.initProof.nonEmpty))

  /** Drop the prepared snapshot, so the next prepare reads every box again through the parse caches. */
  private[lithosdex] def forgetPrepared(): Unit = preparedSnapshot = None

  /**
   * Prepare confirmed singleton, emission boxes, authenticated venues, combined parent-UTXO proof,
   * confirmed orders and confirmed fee boxes on `worker`.
   */
  def prepare(parent: String, observation: () => Option[Set[String]] = () => None)(implicit worker: ExecutionContext): Future[Unit] = {
    val alreadyPrepared = ready(parent)
    if (parent.nonEmpty && !alreadyPrepared) {
      Future {
          val nodeApi = node.getNodeApi

          val started = System.nanoTime()
          val until = 200.millis.fromNow
          Try(node.getClient.execute { parentCtx =>
            require(LD2CandidateContext.parentId(parentCtx) == parent, "Appkit loaded a different candidate parent")
            val core = node.candidateTracker.flatMap(_.at(parentCtx.getHeight, parent, until.timeLeft))
            // A negative membership proof warrants a fresh indexed read on the bounded second pass.
            val refresh = preparedSnapshot.exists(s => s.parentHeaderId == parent && s.initProof.isEmpty)
            val market = if (refresh) None else node.candidateTracker.flatMap(_.marketAt(parentCtx.getHeight, parent, until.timeLeft))
            val reads = new LD2CandidateReads(nodeApi, core, market, observation,
              (id, b) => node.candidateTracker.foreach(_.rememberVault(parentCtx.getHeight, parent, id, b)))
            def loadConfirmedSingleton(tokenId: ErgoId): NodeBox = reads.pinned(tokenId.toString).getOrElse {
              val matches = nodeApi.unspentBoxesByTokenId(tokenId.toString, Paging(0, 2),
                SortDirection.Desc, MempoolOptions.ConfirmedOnly).get
              require(matches.size == 1, s"Expected one confirmed box holding $tokenId")
              val box = matches.head.box
              if (node.candidateTracker.isDefined)
                require(nodeApi.boxById(box.boxId).get.isDefined, s"Stale indexed NFT $tokenId")
              box
            }

            val singletonBox = loadConfirmedSingleton(scripts.protocol.settlementNft)
            require(LDDeployments.verifyV2Singleton(singletonBox, scripts),
              "Settlement singleton does not match the compiled LD2_Settlement script")
            val singleton = LD2SettlementBuilder.Singleton.parse(singletonBox.toInputUTXO(parentCtx), scripts).get

            val emissionBox       = loadConfirmedSingleton(scripts.protocol.emissionNft).toInputUTXO(parentCtx)
            val emissionConfigBox = loadConfirmedSingleton(scripts.protocol.configNft).toInputUTXO(parentCtx)
            val boxes             = scala.collection.mutable.Map.empty[String, NodeBox]
            val deadline          = 2.seconds.fromNow

            val hubVenueOpt = hubIds.flatMap { ids =>
              val poolScripts = scripts.fullRangePool(ids)
              Try {
                val box = loadConfirmedSingleton(ids.poolNft)
                require(LDDeployments.verifyV2FullRange(box, scripts, ids),
                  "V2 hub guard does not match configured deployment")
                require(
                  reads.standing(ids.vaultNft.toString, poolScripts.vault.ergoTreeHex),
                  "V2 hub has no authenticated standing vault"
                )
                val pool = LD2Swaps.fullRange(box.toInputUTXO(parentCtx), scripts).get
                boxes += box.boxId -> box
                LD2SettlementBuilder.V2Venue(pool)
              }.recover { case ex =>
                logger.info(s"V2 hub unavailable at $parent: ${ex.getMessage}")
                null
              }.toOption.filter(_ != null)
            }

            val sameParent: () => Boolean = () =>
              Try(Option(nodeApi.info()).flatMap(_.toOption)).toOption.flatten
                .exists(_.bestFullHeaderId.contains(parent))

            val (fullRanges, ergPrices) = discoverFullRanges(parentCtx, reads, hubIds.map(_.poolNft),
              hubVenueOpt.map(_.pool), LD2VenueRoster.MaxVenues - hubVenueOpt.size, sameParent, deadline)
            fullRanges.foreach { case (_, box) => boxes += box.boxId -> box }
            val positions = discoverPositions(parentCtx, reads, LD2VenueRoster.MaxVenues - hubVenueOpt.size - fullRanges.size,
              ergPrices, sameParent, deadline)
            positions.foreach { case (v, box) => boxes += box.boxId -> box }

            // The V1 ERG/LIT hub, listed as kind 4 while liquidity moves to V2, when the singleton's
            // venue types name its script.
            val hubListed = listV1Hub && LD2Settlement.KindV1Hub < singleton.venueTypes.size
            val v1Hub = if (!listV1Hub) None else {
              val loaded = Try {
                val box = loadConfirmedSingleton(LDHelpers.getPoolNFT(parentCtx.getNetworkType))
                val in  = box.toInputUTXO(parentCtx)
                require(LD2Settlement.KindV1Hub < singleton.venueTypes.size &&
                  in.contract.hashedPropBytes.sameElements(singleton.venueTypes(LD2Settlement.KindV1Hub)),
                  "V1 hub script does not match singleton R6(4)")
                val venue = LD2SettlementBuilder.V1HubVenue.parse(in, scripts.protocol.litId).get
                boxes += box.boxId -> box
                venue
              }
              loaded.failed.foreach(ex => logger.info(s"V1 hub unlisted at $parent: ${ex.getMessage}"))
              loaded.toOption
            }

            val legacyList = configuredPools.load(
              if (hubListed) Some(LD2SettlementBuilder.canonicalPair(None, Some(scripts.protocol.litId))) else None
            ) { (nft, kind) =>
              Try {
                val box = loadConfirmedSingleton(nft)
                val in  = box.toInputUTXO(parentCtx)
                require(kind >= 2 && kind < singleton.venueTypes.size &&
                  in.contract.hashedPropBytes.sameElements(singleton.venueTypes(kind)),
                  s"Legacy venue $nft script does not match singleton R6($kind)")
                val venue = LD2SettlementBuilder.LegacyVenue.parse(in, kind).get
                boxes += box.boxId -> box
                venue
              }
            }

            // Mew token/token pools with both tokens verified, when the singleton lists kind 5.
            val mewPools = LD2MewPools.discover(nodeApi, parentCtx, singleton,
              configs.VerifiedRegistry.forNetwork(parentCtx.getNetworkType), Some(reads)).recover { case ex =>
              logger.warn(s"V2 Mew pool discovery skipped at $parent: ${ex.getMessage}")
              Vector.empty
            }.get
            mewPools.foreach { case (_, box) => boxes += box.boxId -> box }

            val allVenues: Vector[LD2SettlementBuilder.Venue] =
              LD2VenueRoster.select(singleton.params, hubVenueOpt, v1Hub, fullRanges.map(_._1), mewPools.map(_._1),
                legacyList, positions.map(_._1)).sortBy(_.idHex)

            // The protected path never needs a queue scan. Public quotes require a complete prefix.
            val publicGate = core match {
              case Some(s) => Try(s.window.map(_.toInputUTXO(parentCtx))).flatMap(candidates =>
                LD2PublicGate(emissionBox, singleton.input, candidates = candidates)).toOption
              case None if node.candidateTracker.isDefined => None
              case _ => LD2PublicGate.load(nodeApi, parentCtx, emissionBox, singleton.input,
                scripts.protocol.gate.ergoTreeHex).toOption
            }

            val proofStart = System.nanoTime()
            val initProofOpt =
              if (allVenues.isEmpty) None
              else {
                val fetched = parentProofs.membership(parent, LD2CandidateContext.parentRoot(parentCtx),
                  allVenues.map(_.input))
                fetched.failed.foreach(ex => logger.info(s"V2 init proof unavailable at $parent: ${ex.getMessage}"))
                fetched.toOption
              }

            val proofEnd = System.nanoTime()
            val scanDeadline = 1500.millis.fromNow

            def scanOrders(tree: String,
                           contract: Contract,
                           treeHash: Array[Byte],
                           kind: String,
                           cache: LD2ScanSupport.ParseCache[LD2ScanSupport.CachedFill],
                           cursor: AtomicInteger,
                           recoverable: Boolean): (Vector[LD2Orders.Fill], LD2ScanSupport.ScriptMetrics) =
              if (!customerOrdersEnabled) {
                (Vector.empty, LD2ScanSupport.ScriptMetrics(kind, tracked = false, 0, 0, 0, 0,
                  capExhausted = false, 0, 0, 0, 0, 0, 0, 0))
              } else {
                val tracked = reads.isTracked(tree, filterSpent = !recoverable)
                val read = if (recoverable) reads.recoverable(tree, SortDirection.Desc)
                  else reads.byTree(tree, SortDirection.Desc)
                LD2ScanSupport.scanResilient(kind, tracked, read, sameParent, scanDeadline, cursor)(
                  parseConfirmedFill(_, contract, tree, treeHash, cache, parentCtx)
                )
              }

            def scanOldest[A <: AnyRef](tree: String,
                              contract: Contract,
                              treeHash: Array[Byte],
                              kind: String,
                              cache: LD2ScanSupport.ParseCache[A],
                              cursor: AtomicInteger,
                              prefilter: (NodeBox, String, Seq[String]) => Boolean)
                             (parse: InputUTXO => Try[A]): (Vector[A], LD2ScanSupport.ScriptMetrics) = {
              val tracked = reads.isTracked(tree, filterSpent = true)
              LD2ScanSupport.scanResilient(kind, tracked, reads.byTree(tree, SortDirection.Asc),
                sameParent, scanDeadline, cursor) { box =>
                parseConfirmedBox(box, contract, tree, treeHash, cache, parentCtx, prefilter)(parse)
              }
            }

            // Scan independent confirmed scripts concurrently on the bounded scan pool while
            // CandidateTracker-tracked scripts complete in memory without node I/O.
            sealed trait ScanOutcome
            final case class OrderOutcome(idx: Int, items: Vector[LD2Orders.Fill], m: LD2ScanSupport.ScriptMetrics) extends ScanOutcome
            final case class SurplusOutcome(items: Vector[LD2Chains.Surplus], m: LD2ScanSupport.ScriptMetrics) extends ScanOutcome
            final case class BuyLitOutcome(items: Vector[LD2BuyLits.BuyLitBox], m: LD2ScanSupport.ScriptMetrics) extends ScanOutcome
            final case class FeeOutcome(scan: LD2FeeCollection.ScanResult) extends ScanOutcome
            final case class AuctionOutcome(scan: LD2FeeCollection.ScanResult) extends ScanOutcome

            val parallelResults = LD2ScanSupport.runParallel[ScanOutcome](Vector(
              () => {
                val (items, m) = scanOrders(orderHex, scripts.order, orderTreeHash, "order", orderCache, orderCursor, recoverable = true)
                OrderOutcome(0, items, m)
              },
              () => {
                val (items, m) = scanOrders(streamHex, scripts.streamOrder, streamTreeHash, "stream", streamCache, streamCursor, recoverable = false)
                OrderOutcome(1, items, m)
              },
              () => {
                val (items, m) = scanOrders(chainHex, scripts.chainOrder, chainTreeHash, "chain", chainCache, chainCursor, recoverable = false)
                OrderOutcome(2, items, m)
              },
              () => {
                val (items, m) = scanOldest(surplusHex, scripts.chainSurplus, surplusTreeHash, "chain surplus",
                  surplusCache, surplusCursor, LD2ScanSupport.prefilterSurplus)(LD2Chains.parseSurplus(_, scripts))
                SurplusOutcome(items, m)
              },
              () => {
                val (items, m) = scanOldest(buyLitHex, scripts.buyLit, buyLitTreeHash, "LD2_BuyLit",
                  buyLitCache, buyLitCursor, LD2ScanSupport.prefilterBuyLit)(LD2BuyLits.parse(_, scripts))
                BuyLitOutcome(items, m)
              },
              () => FeeOutcome(LD2FeeCollection.scanFeeBoxes(nodeApi, parentCtx, scripts, Some(reads))),
              () => AuctionOutcome(LD2FeeCollection.scanAuctions(nodeApi, parentCtx, scripts, Some(reads)))
            ))

            val orderOutcomes = parallelResults.collect { case o: OrderOutcome => o }.sortBy(_.idx)
            val confirmedOrders    = orderOutcomes.flatMap(_.items)
            val surplusOutcome     = parallelResults.collectFirst { case s: SurplusOutcome => s }.get
            val confirmedSurpluses = surplusOutcome.items
            val buyLitOutcome      = parallelResults.collectFirst { case b: BuyLitOutcome => b }.get
            val buyLits            = buyLitOutcome.items
            val feeScan            = parallelResults.collectFirst { case FeeOutcome(scan) => scan }.get
            val auctionScan        = parallelResults.collectFirst { case AuctionOutcome(scan) => scan }.get
            val feeBoxes           = feeScan.items
            val auctions           = auctionScan.items

            val (externalBase, resalePools) = prepareExternalSources(parentCtx, auctions)
            require(sameParent(), "Candidate parent changed during preparation")

            val finishedAt = System.nanoTime()
            val scriptMetrics = orderOutcomes.map(_.m) :+ surplusOutcome.m :+ buyLitOutcome.m
            val prepMetrics = LD2ScanSupport.PreparationMetrics(
              parentHeaderId = parent,
              trackedProtocol = core.isDefined,
              trackedMarket = market.isDefined,
              venuesCount = allVenues.size,
              venuesMs = (proofStart - started) / 1000000L,
              proofMs = (proofEnd - proofStart) / 1000000L,
              ordersAndFeesMs = (finishedAt - proofEnd) / 1000000L,
              totalMs = (finishedAt - started) / 1000000L,
              scripts = scriptMetrics,
              feeReads = feeScan.reads,
              auctionReads = auctionScan.reads
            )
            latestMetrics = Some(prepMetrics)
            lazy val feeSummary = s"fees=[${feeScan.reads.map(_.summary).mkString(", ")}] " +
              s"auctions=[${auctionScan.reads.map(_.summary).mkString(", ")}]"
            if (prepMetrics.incompletePages > 0 || prepMetrics.capExhausted > 0) {
              logger.warn(s"V2 scan degraded at $parent: incompletePages=${prepMetrics.incompletePages} " +
                s"capExhausted=${prepMetrics.capExhausted} parseRejected=${prepMetrics.parseRejected} " +
                s"revalidated=${prepMetrics.revalidated} recovered=${prepMetrics.recovered} $feeSummary")
            }
            if (logger.isDebugEnabled) logger.debug(s"V2 parent=$parent trackedProtocol=${core.isDefined} trackedMarket=${market.isDefined} " +
              s"venues=${allVenues.size} venuesMs=${prepMetrics.venuesMs} proofMs=${prepMetrics.proofMs} " +
              s"ordersAndFeesMs=${prepMetrics.ordersAndFeesMs} cacheHits=${prepMetrics.cacheHits} " +
              s"cacheMisses=${prepMetrics.cacheMisses} rejected=${prepMetrics.parseRejected} " +
              s"incomplete=${prepMetrics.incompletePages} capped=${prepMetrics.capExhausted} " +
              s"revalidated=${prepMetrics.revalidated} recovered=${prepMetrics.recovered} $feeSummary")

            PreparedSnapshot(
              parentHeaderId = parent,
              context = parentCtx,
              singleton = singleton,
              emissionBox = emissionBox,
              publicGate = publicGate,
              emissionConfig = emissionConfigBox,
              venues = allVenues,
              initProof = initProofOpt,
              orders = confirmedOrders,
              pendingAtPreparation = reads.pendingAtPreparation,
              surpluses = confirmedSurpluses,
              buyLits = buyLits,
              feeBoxes = feeBoxes,
              auctions = auctions,
              boxes = boxes.toMap,
              externalBase = externalBase,
              resalePools = resalePools,
              ergPrices = ergPrices
            )
          }) match {
            case Success(snapshot) => preparedSnapshot = Some(snapshot)
            case Failure(ex)       => logger.warn(s"V2 settlement preparation skipped at $parent: ${ex.getMessage}")
          }
      }
    } else {
      Future.successful(())
    }
  }

  /**
   * Build the block's settlement chain (initialization + one-pair batches) if actionable work
   * exists: customer orders, rollup fee-box token sales, or profitable cross-venue arbitrage.
   *
   * @param stake the arb stake found unspent at `parent`. When it can, the chain's first transaction
   *              splits the producer input off it; otherwise the wallet funds the producer input.
   */
  def build(parent: String,
            height: Int,
            genesis: CollateralData,
            basis: Seq[CandidateBundle],
            until: Deadline,
            maxTransactions: Int = 8,
            observation: Option[CompleteMempool.Observation] = None,
            budgetOverride: Option[CandidateBudget] = None,
            stake: Option[StakeFunding] = None)
           (implicit ec: ExecutionContext): Vector[CandidateBundle] = {
    val activeBudget = budgetOverride.fold(budget)(o =>
      CandidateBudget(math.min(budget.maxBytes, o.maxBytes), math.min(budget.maxCost, o.maxCost)))
    val basisMembers  = basis.iterator.flatMap(_.members.iterator).toVector
    val basisIds      = basisMembers.iterator.map(_.id).toSet
    val spentInputIds = basisMembers.iterator.flatMap(_.inputIds).toSet + genesis.collateralId
    val observed      = observation.filter(_.fresh).filter(_.snapshot.exists(_.anchor == parent))
    val orderRevision = observed.map(_.revision)
    val stakeId       = stake.map(_.box.boxId)

    def reusable(bundle: CandidateBundle): Boolean =
      bundle.members.size <= maxTransactions &&
      bundle.members.map(_.sizeBytes.toLong).sum <= activeBudget.maxBytes &&
      bundle.members.map(_.cost).sum <= activeBudget.maxCost &&
      bundle.packageParents.forall(basisIds) &&
      !bundle.members.exists(_.inputIds.exists(spentInputIds))

    val result = for {
      snapshot   <- preparedSnapshot.filter(s => s.parentHeaderId == parent && s.context.getHeight + 1 == height)
      if !spentInputIds(snapshot.singleton.input.id.toString) && snapshot.venues.nonEmpty
      initProof  <- snapshot.initProof
      beaconBox  <- genesis.beaconOutput
      holdingBox <- genesis.holdingOutput
      if until.hasTimeLeft() && maxTransactions >= 2
    } yield {
      cachedBundle.collect {
        case (`parent`, cachedGenesisId, `orderRevision`, `stakeId`, bundle)
            if cachedGenesisId == genesis.txId && reusable(bundle) => Vector(bundle)
      }.getOrElse {
        val built = buildSettlementChain(
          snapshot = snapshot,
          initProof = initProof,
          height = height,
          genesis = genesis,
          guardData = LD2SettlementBuilder.GuardData(snapshot.emissionBox, beaconBox, snapshot.emissionConfig, holdingBox),
          spentInputIds = spentInputIds,
          mempoolSpent = observed.flatMap(_.snapshot).fold(snapshot.pendingAtPreparation)(_.spent),
          basisIds = basisIds,
          observed = observed,
          maxTransactions = maxTransactions,
          activeBudget = activeBudget,
          until = until,
          stake = stake
        )
        // One that time cut short is not reused: a later build of this block may fit more batches
        if (until.hasTimeLeft()) built.foreach(b => cachedBundle = Some((parent, genesis.txId, orderRevision, stakeId, b)))
        built.toVector
      }
    }
    result.getOrElse(Vector.empty)
  }

  /**
   * Merge confirmed ERG-only `LD2_RollupFeeBox`es, resell eligible fee auctions through tracked
   * ErgoDEX/V1 ERG pools, and sweep floor auctions, inside the remaining arb allowance.
   */
  def buildFees(parent: String,
                height: Int,
                genesis: CollateralData,
                basis: Seq[CandidateBundle],
                arb: Seq[CandidateBundle],
                slots: Int,
                until: Deadline,
                observation: Option[CompleteMempool.Observation] = None,
                budgetOverride: Option[CandidateBudget] = None): Option[CandidateBundle] = {
    if (slots <= 0 || !until.hasTimeLeft()) None
    else preparedSnapshot.filter(s => s.parentHeaderId == parent && s.context.getHeight + 1 == height).flatMap { state =>
      val activeBudget = budgetOverride.fold(budget)(o =>
        CandidateBudget(math.min(budget.maxBytes, o.maxBytes), math.min(budget.maxCost, o.maxCost)))
      val members   = arb.flatMap(_.members)
      val pending = observation.filter(_.fresh).flatMap(_.snapshot).filter(_.anchor == parent)
        .fold(state.pendingAtPreparation)(_.spent)
      val available = state.auctions.filterNot(a => pending(a.id.toString))
      val remaining = activeBudget.less(members.map(_.sizeBytes.toLong).sum, members.map(_.cost).sum)
      val merge = Try(LD2FeeCollection.buildMerge(state.context, node.getNodeWallet, genesis, state.emissionConfig,
        scripts.rollupFeeBox, state.feeBoxes, basis ++ arb, remaining, until)).recover { case ex =>
        logger.warn(s"V2 fee merge omitted at height $height: ${ex.getMessage}")
        None
      }.get
      val usedAfterMerge = merge.fold(0)(_.members.size)
      val afterMerge = merge.fold(remaining)(m => remaining.less(m.members.map(_.sizeBytes.toLong).sum, m.members.map(_.cost).sum))
      val profitTo = CandidateCapital.collectionContract(node.getNodeWallet, useTrueProp)
      val resales = if (slots - usedAfterMerge <= 0 || state.resalePools.isEmpty) None
        else Try(LD2FeeCollection.buildAuctionResales(state.context, node.getNodeWallet, genesis, state.emissionConfig,
          scripts, available, state.resalePools, profitTo, basis ++ arb ++ merge.toSeq,
          slots - usedAfterMerge, afterMerge, until)).recover { case ex =>
          logger.warn(s"V2 auction resale omitted at height $height: ${ex.getMessage}")
          None
        }.get
      val usedAfterResales = usedAfterMerge + resales.fold(0)(_.members.size)
      val afterResales = resales.fold(afterMerge)(r => afterMerge.less(r.members.map(_.sizeBytes.toLong).sum, r.members.map(_.cost).sum))
      val sweep = if (slots - usedAfterResales <= 0) None
        else Try(LD2FeeCollection.buildFloorSweep(state.context, node.getNodeWallet, genesis, state.emissionConfig,
          scripts, available, basis ++ arb ++ merge.toSeq ++ resales.toSeq, afterResales, until)).recover { case ex =>
          logger.warn(s"V2 auction sweep omitted at height $height: ${ex.getMessage}")
          None
        }.get
      (merge.toSeq ++ resales.toSeq ++ sweep.toSeq).reduceOption((a, b) =>
        CandidateBundle(a.members ++ b.members, a.interactions ++ b.interactions, a.capital ++ b.capital))
    }
  }

  /**
   * Public-tier V2 pools for ordinary arb outside Lithos blocks. Inside Lithos blocks `ArbStage`
   * leaves V2 pools to the settlement chain because `LD2_PoolSwap` Op 0 refuses Lithos blocks.
   */
  def arbPools(parent: String, height: Int): Vector[ArbPoolEntry] =
    preparedSnapshot.filter(s => s.parentHeaderId == parent && s.context.getHeight + 1 == height).toVector.flatMap { state =>
      val v2Pools = state.venues.collect { case v: LD2SettlementBuilder.V2Venue => v.pool }
      val (hubs, positions) = v2Pools.partition(_.isFullRange)
      val hubsByPair = hubs.groupBy(p => pairKey(p.canonicalPair)).mapValues(_.size)
      val deepest = positions
        .groupBy(p => pairKey(p.canonicalPair))
        .toVector
        .sortBy(_._1)
        .flatMap { case (key, onPair) =>
          val cap = math.max(1, LD2Routes.MaxPools - hubsByPair.getOrElse(key, 0))
          onPair.sortBy(p => (-ergDepth(p, state.ergPrices), p.input.id.toString)).take(cap)
        }
      state.publicGate.toVector.flatMap(gate => (hubs ++ deepest).flatMap(pool => state.boxes.get(pool.input.id.toString).map { box =>
        ArbPoolEntry(LithosDexV2ArbPool(pool, gate, height), box)
      }))
    }

  /** Pool NFTs covered by the V2 settlement chain. */
  def settledPoolIds(parent: String): Set[String] =
    preparedSnapshot.filter(_.parentHeaderId == parent).fold(Set.empty[String])(_.venues.map(_.idHex).toSet)

  // ── Chained settlement block assembly ──────────────────────────────────────────────────────────

  private def buildSettlementChain(snapshot: PreparedSnapshot,
                                   initProof: Array[Byte],
                                   height: Int,
                                   genesis: CollateralData,
                                   guardData: LD2SettlementBuilder.GuardData,
                                   spentInputIds: Set[String],
                                   mempoolSpent: Set[String],
                                   basisIds: Set[String],
                                   observed: Option[CompleteMempool.Observation],
                                   maxTransactions: Int,
                                   activeBudget: CandidateBudget,
                                   until: Deadline,
                                   stake: Option[StakeFunding] = None)
                                  (implicit ec: ExecutionContext): Option[CandidateBundle] =
    Try {
      val wallet   = node.getNodeWallet
      val producer = wallet.contract
      val lenderPk = Address.create(genesis.lenderAddress).getPublicKeyGE
      val child    = LD2CandidateContext.child(snapshot.context, height, lenderPk)

      val listedVenues = snapshot.venues.filterNot(v => spentInputIds(v.input.id.toString))
      if (listedVenues.isEmpty) return None
      val listedVenueIds = listedVenues.map(_.idHex).toSet
      val initialEntries = listedVenues.map(_.entry)
      val initialById    = listedVenues.map(v => v.idHex -> v).toMap
      val params         = snapshot.singleton.params
      val batchCap       = math.max(1, math.min(maxBatchesPerBlock, maxTransactions - 1))
      val distinctPairs  = listedVenues.map(_.pair).groupBy(pairKey).values.map(_.head).toVector
      val listedPairKeys = distinctPairs.map(pairKey).toSet

      def chainAdmissible(c: LD2Chains.Chain): Boolean =
        !c.missingDirectLimit(initialEntries) &&
        c.chain.hopOrderTerms(c.amountIn, c.chain.hops - 1).feeTierMet(params, initialEntries, c.litId) &&
        (c.hop until c.chain.hops).forall { h =>
          listedPairKeys(pairKey(LD2SettlementBuilder.canonicalPair(c.chain.path(h).asset, c.chain.path(h + 1).asset)))
        } &&
        c.chain.hops - c.hop <= batchCap

      // Gather pending + confirmed orders, streams, and chains due at this height whose named venues
      // are all listed; skip chains missing a direct-pair limit or whose hops cannot fit this block.
      val orderTreeSet = Set(scripts.order.ergoTreeHex, scripts.streamOrder.ergoTreeHex, scripts.chainOrder.ergoTreeHex)
      val pendingOrders =
        if (!customerOrdersEnabled) Vector.empty
        else observed.toVector.flatMap(_.snapshot).flatMap { pool =>
          LD2OrderDiscovery.pending(pool, orderTreeSet, until)(parseFill(_, snapshot.context))
        }
      val confirmedOrders = snapshot.orders.iterator
        .filterNot(o => mempoolSpent(o.input.id.toString))
        .map(LD2OrderDiscovery.Prepared(_)).toVector
      val pendingIds = pendingOrders.iterator.map(_.order.input.id).toSet
      // An order whose terms throw is left out on its own; the rest still settle.
      def admits(id: String)(check: => Boolean): Boolean = Try(check) match {
        case Success(ok) => ok
        case Failure(ex) =>
          logger.info(s"V2 order $id passed over: ${ex.getMessage}")
          false
      }
      val gathered = (pendingOrders ++ confirmedOrders.filterNot(p => pendingIds(p.order.input.id)))
        .filter { item =>
          val o = item.order
          admits(o.input.id.toString) {
            !spentInputIds(o.input.id.toString) &&
            o.fillableAt(height) &&
            o.settles(params, initialEntries) &&
            o.terms.venues.forall(v => listedVenueIds(v.toString)) &&
            (o match {
              case c: LD2Chains.Chain => chainAdmissible(c)
              case _                  => true
            })
          }
        }
      val allOrders = withoutRestingLimits(gathered, params, initialEntries,
        (id, why) => logger.info(s"V2 order $id passed over: $why"))

      val ordersByPair = allOrders.groupBy(p => pairKey(p.order.canonicalPair))
      val chainLaterPairKeys = allOrders.iterator.collect { case p if p.order.isInstanceOf[LD2Chains.Chain] =>
        val c = p.order.asInstanceOf[LD2Chains.Chain]
        ((c.hop + 1) until c.chain.hops).map(h => pairKey(LD2SettlementBuilder.canonicalPair(c.chain.path(h).asset, c.chain.path(h + 1).asset)))
      }.flatten.toSet

      // Pairs with the most waiting orders first.
      val allPairs = distinctPairs.sortBy(p => (-ordersByPair.getOrElse(pairKey(p), Vector.empty).size, pairKey(p)))

      // Check whether any pair has orders, chains, surpluses, or an arb worth a batch of its own.
      val probeState = LD2SettlementBuilder.ChainState(snapshot.singleton, initialEntries, initialById, Vector.empty)

      val ergLitKey = pairKey((LD2Settlement.ErgId, scripts.protocol.litId.getBytes))
      val confirmedBuyLits = snapshot.buyLits.filterNot { b =>
        val id = b.input.id.toString
        spentInputIds(id) || mempoolSpent(id) || isRefused(id)
      }
      val confirmedSurpluses = snapshot.surpluses.filterNot { s =>
        val id = s.input.id.toString
        spentInputIds(id) || mempoolSpent(id) || isRefused(id)
      }
      val initialLiveV2Ids = listedVenues.collect { case v: LD2SettlementBuilder.V2Venue => v.idHex }.toSet
      val hasActionableSurplus = confirmedSurpluses.exists(_.actionable(initialLiveV2Ids, height))
      val extSnapshot = snapshot.externalBase.copy(
        machina = externalSources.machina.fold(Vector.empty[MachinaOrder])(_.visibleAt(height))
      )
      val initialClaims = spentInputIds ++ mempoolSpent
      val extCandidateKeys = LD2ExternalOrders.activePairs(allPairs, scripts, extSnapshot, initialClaims, height)
        .map(pairKey).toSet
      val probedExternal = scala.collection.mutable.HashMap.empty[String, LD2ExternalOrders.Candidate]
      val activePairs = allPairs.filter { pair =>
        val key = pairKey(pair)
        ordersByPair.get(key).exists(_.nonEmpty) ||
        worthyArb(probeState, pair, pendingOrders = false).nonEmpty ||
        (key == ergLitKey && confirmedBuyLits.nonEmpty) ||
        (extCandidateKeys(key) && until.hasTimeLeft() && {
          val found = LD2ExternalOrders.best(child.context, scripts, probeState, pair,
            Vector.empty, Vector.empty, extSnapshot, initialClaims, height, producer,
            minProfitNanoErg = 0L, deadline = until)
          found.foreach(probedExternal.put(key, _))
          found.isDefined
        })
      }
      if ((activePairs.isEmpty && !hasActionableSurplus) || !until.hasTimeLeft()) return None

      // One ERG-only producer input authorizes every settlement transaction and funds dust across the chain.
      val reserveValue = Math.addExact(batchCap.toLong * ProducerReservePerBatch * Parameters.MinFee, 2L * UTXO.MIN_CHANGE)
      def claimed(id: String): Boolean = spentInputIds(id) || mempoolSpent(id)
      // What a wallet box must hold to fund the chain: a box with tokens also makes the change box that keeps them.
      def fundsChain(in: InputUTXO): Boolean =
        in.value >= (if (in.tokens.isEmpty) reserveValue else Math.addExact(reserveValue, UTXO.MIN_CHANGE))

      // The arb stake funds it when it can. Only this miner's own blocks spend the stake, so no wallet
      // selection, mempool spend or other candidate source can take the input out from under the chain.
      val fromStake = stake.filter(_ => maxTransactions >= 3).flatMap(s => stakeSplit(child, s, reserveValue, producer, claimed))
      // Otherwise one confirmed wallet box, never one the basis or the mempool already spends. The wallet offers
      // the smallest box without tokens that covers it, and one with tokens only when no other does.
      val held = if (fromStake.isDefined) None else heldFunding.collect {
        case (p, gId, box) if p == snapshot.parentHeaderId && gId == genesis.txId &&
          !claimed(box.id.toString) && fundsChain(box) => box
      }
      val allocation =
        if (fromStake.isDefined || held.isDefined) None
        else Some(EngineFunding(walletRef, math.max(1L, until.timeLeft.toMillis).milliseconds, ec)
          .reserveCoveringConfirmed(reserveValue, Some(producer.ergoTreeHex), avoidIds = mempoolSpent ++ spentInputIds,
            avoidTokens = Set(MainnetEip27Constants.TokenId)))

      try {
        val walletBox = held.orElse(allocation.map(_.inputs.head))
        walletBox.map(_.id.toString).filter(claimed).foreach { id =>
          val by = if (spentInputIds(id)) "another candidate transaction" else "the mempool"
          throw new IllegalStateException(s"The wallet's producer input $id is unusable: $by")
        }
        // No settlement may spend a box with tokens at the producer's key, so its ERG is split off first.
        val split = fromStake.orElse(walletBox.filter(_.tokens.nonEmpty).map { box =>
          require(maxTransactions >= 3,
            s"the wallet's producer input ${box.id} holds tokens, and the block has no room to split them off")
          walletSplit(child, box, reserveValue, producer)
        })
        val producerInputs = split.fold(walletBox.toSeq)(s => Seq(s.producerInput))

        var remainingBudget = activeBudget
        var accepted        = Vector.empty[CandidateTx]
        var claims          = spentInputIds
        var funding         = producerInputs

        // The split goes first: the initialization spends its producer output.
        split.foreach { s =>
          if (s.member.sizeBytes > remainingBudget.maxBytes || s.member.cost > remainingBudget.maxCost) return None
          accepted :+= s.member
          claims ++= s.member.inputIds
          remainingBudget = remainingBudget.less(s.member.sizeBytes.toLong, s.member.cost)
        }

        // Step 1: Initialization transaction (when singleton has not yet initialized for this height).
        val (initState, initDone) =
          if (!snapshot.singleton.needsInit(height)) {
            (probeState, true)
          } else {
            val initBuilt = LD2SettlementBuilder.initialize(
              ctx = child.context,
              scripts = scripts,
              singleton = snapshot.singleton,
              guardData = guardData,
              venues = listedVenues,
              parentProof = initProof,
              producerFunding = funding,
              producerChange = wallet.p2pk,
              height = height,
              preHeader = Some(child.preHeader),
              fee = 0L
            ).get
            val signedInit = Try(Batcher.withNodeMinimums(child.context, wallet.sign(initBuilt._1))).recover {
              case ex => throw new IllegalStateException(
                s"initialization singleton ${snapshot.singleton.input.id} on ${snapshot.parentHeaderId}, " +
                  s"venues ${listedVenues.map(_.input.id).mkString(",")}: ${ex.getMessage}", ex)
            }.get
            val initMember = CandidateTx.signed(signedInit, SettlementKind)
            if (!until.hasTimeLeft() || initMember.sizeBytes > remainingBudget.maxBytes || initMember.cost > remainingBudget.maxCost) {
              (probeState, false)
            } else {
              accepted :+= initMember
              claims ++= initMember.inputIds
              remainingBudget = remainingBudget.less(initMember.sizeBytes.toLong, initMember.cost)
              funding = producerChangeOutputs(signedInit, producer)
              val nextState = probeState.advance(signedInit, scripts, initBuilt._2, Vector.empty).get
              (nextState, true)
            }
          }

        if (!initDone || funding.isEmpty) return None

        // Snapshot state immediately after initialization so if a fresh chain fails to complete
        // all of its hops in this block we can rebuild cleanly without starting that chain.
        val initAccepted       = accepted
        val initReceipts       = Vector.empty[CapitalEntry]
        val initCarried        = basisIds
        val initPackageParents = Set.empty[String]
        val initClaims         = claims
        val initBudget         = remainingBudget
        val initFunding        = funding

        // Batches that leave no chain between hops, so a block can end after the last of them.
        // `change` is the last batch's producer change, and `budget` what the candidate has left after it.
        final case class FinishedBatches(accepted: Vector[CandidateTx],
                                         receipts: Vector[CapitalEntry],
                                         packageParents: Set[String],
                                         claims: Set[String],
                                         change: Seq[InputUTXO],
                                         budget: CandidateBudget)

        // Why each order last failed in a batch of its own, by box ID
        val refusals = scala.collection.mutable.HashMap.empty[String, String]
        // The orders the current pair's batches refused for a reason other than the direction, by box ID:
        // those that failed in a batch of their own, and limits not met beside the orders they were sized with.
        val failedAlone   = scala.collection.mutable.HashSet.empty[String]
        val unmetLimits   = scala.collection.mutable.HashMap.empty[String, LD2Streams.LimitOrder]
        def noteRefusal(orders: Vector[LD2Orders.Fill], why: String): Unit =
          if (orders.size == 1) {
            val id = orders.head.input.id.toString
            refusals.put(id, why)
            if (why == AgainstDirection) failedAlone -= id else failedAlone += id
          }
        def openingReserves(pair: (Array[Byte], Array[Byte])): Vector[(Long, Long)] =
          initState.entriesOnPair(pair._1, pair._2).map(e => (e.curX, e.curY)).toVector

        // finished: the run's batches up to the last one that left no chain between hops.
        // strandedRoots: the chain boxes this block took from the mempool or the UTXO set whose
        // chain it moved past a hop but did not finish.
        final case class BatchRunResult(finished: Option[FinishedBatches], strandedRoots: Set[String])

        // A chain is tracked by the box this block first spent, not by its origin, which a box made
        // directly at a later hop can copy from another chain.
        def runBatches(excludedRoots: Set[String]): BatchRunResult = {
          var runBudget      = initBudget
          var runAccepted    = initAccepted
          var runReceipts    = initReceipts
          var runCarried     = initCarried
          var runPkgParents  = initPackageParents
          var runClaims      = initClaims
          var runFunding     = initFunding
          var chainState     = initState
          var batchesBuilt   = 0
          var madeBuyLits    = Vector.empty[LD2BuyLits.BuyLitBox]
          var activeSurpluses = confirmedSurpluses
          val touchedPairs   = scala.collection.mutable.HashSet.empty[String]
          val handledPairs   = scala.collection.mutable.HashSet.empty[String]
          val regroupedPairs = scala.collection.mutable.HashSet.empty[String]
          // Continuations made this block, by box ID, to the root box their chain started from, and
          // the roots whose chain has moved past a hop and not yet finished.
          val rootOf         = scala.collection.mutable.HashMap.empty[String, String]
          val openRoots      = scala.collection.mutable.HashSet.empty[String]
          var finished       = Option.empty[FinishedBatches]

          val waitingByPair = scala.collection.mutable.HashMap.empty[String, Vector[LD2OrderDiscovery.Prepared]]
          allOrders.foreach { item =>
            val skip = item.order match {
              case c: LD2Chains.Chain => excludedRoots(c.input.id.toString)
              case _                  => false
            }
            if (!skip) {
              val k = pairKey(item.order.canonicalPair)
              waitingByPair.put(k, waitingByPair.getOrElse(k, Vector.empty) :+ item)
            }
          }

          def roomForBatch: Boolean =
            batchesBuilt < batchCap && runAccepted.size < maxTransactions && runFunding.nonEmpty && until.hasTimeLeft()

          def waitingOn(key: String): Vector[LD2OrderDiscovery.Prepared] =
            waitingByPair.getOrElse(key, Vector.empty).filterNot(p => runClaims(p.order.input.id.toString))

          def actionableSurpluses(): Vector[LD2Chains.Surplus] = {
            val liveV2Ids = chainState.entries.iterator
              .filter(_.isV2)
              .map(e => new ErgoId(e.id).toString)
              .filter(id => chainState.liveV2(id).isDefined)
              .toSet
            activeSurpluses
              .filter(s => !runClaims(s.input.id.toString) && !isRefused(s.input.id.toString) &&
                s.actionable(liveV2Ids, height))
              .take(MaxSurplusesPerBatch)
          }

          // Sign `built`, charge it and its order ancestors to the candidate budget, advance chainState,
          // and harvest any LD2_BuyLit, chain continuation, or chain surplus outputs for later batches.
          def commit(built: LD2SettlementBuilder.BuiltBatch,
                     usedOrders: Vector[LD2Orders.Fill],
                     selected: Vector[LD2OrderDiscovery.Prepared],
                     key: String): Boolean =
            Try {
              val signed = signedFor(child, built.tx)
              val member = CandidateTx.signed(signed, SettlementKind)
              val usedAnc = selected.filter(p => usedOrders.exists(_.input.id == p.order.input.id))
                .flatMap(_.ancestors).distinct
              val missingUsedAnc = usedAnc.filterNot(tx => runCarried(tx.id))
              val totalBytes = member.sizeBytes.toLong + missingUsedAnc.map(_.sizeBytes.toLong).sum
              val totalCost  = member.cost + missingUsedAnc.map(_.cost).sum
              require(until.hasTimeLeft(), s"signed ${-until.timeLeft.toMillis} ms past the build's deadline")
              require(
                runAccepted.size + missingUsedAnc.size + 1 <= maxTransactions &&
                totalBytes <= runBudget.maxBytes &&
                totalCost <= runBudget.maxCost,
                "Batch exceeds remaining candidate budget"
              )
              runAccepted = runAccepted ++ missingUsedAnc :+ member
              runReceipts ++= CapitalOrigin.rollupFees(signed, scripts.rollupFeeBox, snapshot.emissionConfig)
              runCarried ++= missingUsedAnc.map(_.id)
              runPkgParents ++= usedAnc.iterator.map(_.id).filter(basisIds)
              runClaims ++= missingUsedAnc.flatMap(_.inputIds) ++ member.inputIds
              runBudget = runBudget.less(totalBytes, totalCost)
              chainState = chainState.advance(signed, scripts, built.updatedEntries, built.directionsAfter).get
              runFunding = producerChangeOutputs(signed, producer)
              val signedOuts = signed.getOutputsToSpend
              usedOrders.foreach {
                case c: LD2Chains.Chain =>
                  val inputId = c.input.id.toString
                  val root    = rootOf.remove(inputId).getOrElse(inputId)
                  if (c.lastHop) openRoots -= root
                  else {
                    openRoots += root
                    built.chainLinks.find(_._1 == c.input.id).foreach { case (_, outIdx) =>
                      rootOf.put(signedOuts.get(outIdx).getId.toString, root)
                    }
                  }
                case _ => ()
              }
              signed.getOutputsToSpend.asScala.iterator.map(InputUTXO(_)).foreach { out =>
                val treeHex = out.contract.ergoTreeHex
                if (treeHex == scripts.buyLit.ergoTreeHex) {
                  LD2BuyLits.parse(out, scripts).toOption.foreach(madeBuyLits :+= _)
                } else if (treeHex == scripts.chainOrder.ergoTreeHex) {
                  LD2Chains.parse(out, scripts).toOption.foreach { nextChain =>
                    val nextKey = pairKey(nextChain.canonicalPair)
                    val cur = waitingByPair.getOrElse(nextKey, Vector.empty)
                    if (!cur.exists(_.order.input.id == nextChain.input.id)) {
                      waitingByPair.put(nextKey, cur :+ LD2OrderDiscovery.Prepared(nextChain))
                    }
                  }
                } else if (treeHex == scripts.chainSurplus.ergoTreeHex) {
                  LD2Chains.parseSurplus(out, scripts).toOption.foreach { nextSurplus =>
                    if (!activeSurpluses.exists(_.input.id == nextSurplus.input.id)) {
                      activeSurpluses :+= nextSurplus
                    }
                  }
                }
              }
              touchedPairs += key
              batchesBuilt += 1
              if (openRoots.isEmpty)
                finished = Some(FinishedBatches(runAccepted, runReceipts, runPkgParents, runClaims, runFunding,
                  runBudget))
            } match {
              case Success(_) => true
              case Failure(ex) =>
                logger.info(s"V2 batch on pair $key skipped: ${ex.getMessage}")
                false
            }

          // 1. Order-less arb batches first (including pairs visited by chains' later hops so no hop
          //    lands on an out-of-band pair), releasing any actionable surplus boxes alongside.
          val arbPairs = (activePairs ++ distinctPairs.filter(p => chainLaterPairKeys(pairKey(p)))).distinct
          arbPairs.foreach { pair =>
            val key = pairKey(pair)
            val hasPending = waitingOn(key).nonEmpty || chainLaterPairKeys(key)
            worthyArb(chainState, pair, pendingOrders = hasPending).filter(_ => roomForBatch).foreach { legs =>
              val surps = actionableSurpluses()
              var why   = ""
              tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, runFunding, wallet.p2pk, height,
                explicitArb = Some(legs), requiredDirection = None, surpluses = surps, onFailure = (_, reason) => why = reason) match {
                case Some((built, _, _)) => commit(built, Vector.empty, Vector.empty, key)
                case None =>
                  leftOut(s"arb $key", openingReserves(pair))(logger.info(s"V2 arb on pair $key left out at height $height: $why"))
              }
            }
          }

          // Limit orders sell as much as their limit allows beside the batch's other orders, each sized
          // against those before it, with and without the offered LD2_BuyLit boxes. One that cannot meet
          // its limit even at its least fill, or that time runs out before, is left out.
          def sizedLimits(fills: Vector[LD2Orders.Fill], pair: (Array[Byte], Array[Byte]),
                          buyLitX: BigInt): Vector[LD2Orders.Fill] = {
            val (limits, rest) = fills.partition(_.isInstanceOf[LD2Streams.LimitOrder])
            limits.collect { case l: LD2Streams.LimitOrder => l }.foldLeft(rest) { (acc, l) =>
              if (!until.hasTimeLeft()) acc
              else LD2SettlementBuilder.sizeLimitFill(chainState, pair, acc, l, buyLitX).map(acc :+ _).getOrElse {
                refusals.put(l.input.id.toString, "its limit is not met even at its least fill")
                unmetLimits.put(l.input.id.toString, l)
                acc
              }
            }
          }

          // 2. Order/stream/chain batches on `pair`. Releasing actionable surplus boxes in every batch.
          def orderBatches(pair: (Array[Byte], Array[Byte]), offeredBuyLits: Vector[LD2BuyLits.BuyLitBox]): Boolean = {
            val key       = pairKey(pair)
            val onPairNow = chainState.entriesOnPair(pair._1, pair._2)
            val grouping  = netDirectionGroups(waitingOn(key), params, onPairNow)
            val priced    = LD2Settlement.litPrice(params, chainState.entries, scripts.protocol.litId.getBytes).isDefined
            def offerableBuyLits =
              if (priced) offeredBuyLits.filterNot(b => runClaims(b.input.id.toString) || isRefused(b.input.id.toString))
                .take(MaxBuyLitsPerBatch)
              else Vector.empty
            var buyLits   = offerableBuyLits
            var pairHandled = false
            var committedDir: Option[Boolean] = None
            val MaxSeqBatchesPerGroup = 4
            failedAlone.clear()
            unmetLimits.clear()
            def fillGroups(grouping: Grouping): Unit = Seq(grouping.first, grouping.second).foreach { group =>
              var seqRounds = 0
              var seqProgress = true
              while (seqProgress && seqRounds < MaxSeqBatchesPerGroup && roomForBatch) {
                val unclaimedGroup = group.filterNot(p => runClaims(p.order.input.id.toString))
                if (unclaimedGroup.isEmpty && buyLits.isEmpty) {
                  seqProgress = false
                } else {
                  val reqDir = grouping.direction.orElse(committedDir)
                  val fitting = selectFittingOrders(
                    unclaimedGroup,
                    runCarried, runClaims, maxTransactions - runAccepted.size, runBudget
                  )
                  // Truncation by budget or caps may drop orders on the net side; trim the opposing
                  // side until the batch nets the block's way again.
                  val selectedOrders = reqDir.fold(fitting)(dir => trimToDirection(fitting, dir, grouping.refs))
                  val pairOrders     = sizedLimits(selectedOrders.map(_.order), pair, buyLits.map(b => BigInt(b.sells)).sum)
                  val missingAnc     = selectedOrders.flatMap(_.ancestors).distinct.filterNot(tx => runCarried(tx.id))
                  val batchAllowance = runBudget.less(missingAnc.map(_.sizeBytes.toLong).sum, missingAnc.map(_.cost).sum)

                  var committed = false
                  if ((pairOrders.nonEmpty || buyLits.nonEmpty) && batchAllowance.maxBytes > 0L && batchAllowance.maxCost > 0L) {
                    val surps = actionableSurpluses()
                    val extOpt =
                      if (extSnapshot.isEmpty || !until.hasTimeLeft()) None
                      else LD2ExternalOrders.best(child.context, scripts, chainState, pair, pairOrders, buyLits,
                        extSnapshot, runClaims ++ mempoolSpent, height, producer,
                        requiredDirection = reqDir, minProfitNanoErg = 0L, deadline = until).map(_.order)
                    // The external order joins only a batch that takes every order; otherwise the orders go
                    // without it, before any is dropped.
                    def buildWith(offered: Vector[LD2BuyLits.BuyLitBox]) =
                      extOpt.flatMap(ext => tryBuildPairBatch(child, chainState, guardData, pair, pairOrders, runFunding,
                        wallet.p2pk, height, explicitArb = None, requiredDirection = reqDir,
                        buyLits = offered, external = Some(ext), surpluses = surps, dropOrders = false))
                        .orElse(tryBuildPairBatch(child, chainState, guardData, pair, pairOrders, runFunding, wallet.p2pk,
                          height, explicitArb = None, requiredDirection = reqDir, buyLits = offered, surpluses = surps,
                          onFailure = noteRefusal))
                    val firstTry = buildWith(buyLits)
                    // A batch that could not take the offered LD2_BuyLit boxes ran without them. Each
                    // producer's group is then tried alone: a group no batch can settle is passed over,
                    // so the boxes behind it are offered from now on, and the batch is built again with
                    // the groups that settle. Not while the pair is locked to a residual in LIT, which
                    // refuses every group alike. A box this candidate made fails on the pair's state, not
                    // its own, so it is left out of this batch and not passed over.
                    val lockedToY = chainState.directions.exists(_.sameElements(pair._1 ++ pair._2 :+ LD2Settlement.DirY))
                    val builtOpt =
                      if (buyLits.isEmpty || firstTry.exists(_._3.nonEmpty) || lockedToY) firstTry
                      else {
                        val tried = LD2BuyLits.groups(buyLits).iterator.takeWhile(_ => until.hasTimeLeft()).map { producerGroup =>
                          var why = ""
                          val settles = tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, runFunding,
                            wallet.p2pk, height, explicitArb = None, requiredDirection = None, buyLits = producerGroup,
                            onFailure = (_, reason) => why = reason).isDefined
                          (producerGroup, settles, why)
                        }.toVector
                        val refusedGroups = tried.collect { case (g, false, why) => g.map(b => b.input.id.toString -> why) }
                        val madeHere = madeBuyLits.map(_.input.id.toString).toSet
                        val (waiting, refused) = refusedGroups.flatten.partition { case (id, _) => madeHere(id) }
                        refuse("LD2_BuyLit box", refused)
                        waiting.headOption.foreach { case (_, why) =>
                          leftOut(s"LD2_BuyLit $key", openingReserves(pair))(logger.info(
                            s"${waiting.size} V2 LD2_BuyLit box(es) made for height $height wait for a later block: $why"))
                        }
                        val settling = tried.collect { case (g, true, _) => g }.flatten
                        if (refusedGroups.isEmpty || settling.isEmpty) firstTry
                        else buildWith(settling).filter(_._3.nonEmpty).map { rebuilt => buyLits = settling; rebuilt }
                          .orElse(firstTry)
                      }
                    committed = builtOpt.exists { case (built, usedOrders, _) =>
                      val ok = commit(built, usedOrders, selectedOrders, key) || {
                        // If direct off-pair deposit legs exceeded remaining budget on a finishing chain,
                        // retry once parking earlier dues in a smaller LD2_ChainSurplus box.
                        val hasFinishing = usedOrders.exists { case c: LD2Chains.Chain => c.lastHop; case _ => false }
                        hasFinishing && tryBuildPairBatch(child, chainState, guardData, pair, usedOrders, runFunding,
                          wallet.p2pk, height, explicitArb = None, requiredDirection = reqDir,
                          buyLits = buyLits, surpluses = Vector.empty, deliverPoolIds = Some(Set.empty))
                          .exists { case (fallbackBuilt, fallbackOrders, _) =>
                            commit(fallbackBuilt, fallbackOrders, selectedOrders, key)
                          }
                      } || {
                        // Larger than the block has room for: once more with half the orders, still netting this way.
                        val netDir = reqDir.orElse(if (built.plan.routed) Some(built.plan.sellsX) else None)
                        usedOrders.size > 1 && until.hasTimeLeft() &&
                          tryBuildPairBatch(child, chainState, guardData, pair, usedOrders.take(usedOrders.size / 2), runFunding,
                            wallet.p2pk, height, explicitArb = None, requiredDirection = netDir, dropOrders = false)
                            .exists { case (halfBuilt, halfOrders, _) => commit(halfBuilt, halfOrders, selectedOrders, key) }
                      }
                      if (ok && built.plan.routed && committedDir.isEmpty) committedDir = Some(built.plan.sellsX)
                      ok
                    }
                    if (committed) pairHandled = true
                  }
                  buyLits = Vector.empty
                  seqRounds += 1
                  // Continue sequentially only if this round committed orders and more unclaimed orders remain in the group.
                  val stillUnclaimed = group.count(p => !runClaims(p.order.input.id.toString))
                  seqProgress = committed && stillUnclaimed > 0 && stillUnclaimed < unclaimedGroup.size
                }
              }
            }
            fillGroups(grouping)
            // Orders that cannot fill may have set the direction every fillable one was refused for. With no
            // batch made on the pair and none routed there, group once more without them. The contract keeps
            // the direction of a routed batch, so after one nothing is regrouped.
            def routedOnPair = chainState.directions.exists(_.startsWith(pair._1 ++ pair._2))
            if (grouping.direction.isDefined && !pairHandled && !regroupedPairs(key) && !routedOnPair && roomForBatch) {
              def unfillable(order: LD2Orders.Fill): Boolean = {
                val id = order.input.id.toString
                failedAlone(id) || unmetLimits.get(id).exists(l =>
                  LD2SettlementBuilder.sizeLimitFill(chainState, pair, Vector.empty, l).isEmpty)
              }
              val waiting  = waitingOn(key)
              val fillable = waiting.filterNot(p => unfillable(p.order))
              if (fillable.nonEmpty && fillable.size < waiting.size) {
                regroupedPairs += key
                buyLits = offerableBuyLits
                fillGroups(netDirectionGroups(fillable, params, onPairNow))
              }
            }
            // Standalone external order batch when no customer batch ran on this pair.
            if (roomForBatch && !pairHandled && !handledPairs(key) && extCandidateKeys(key)) {
              val allClaims = runClaims ++ mempoolSpent
              val cached =
                if (buyLits.isEmpty && !touchedPairs(key))
                  probedExternal.get(key).filter(_.spentBoxIds.forall(id => !allClaims(id)))
                else None
              cached.orElse(
                LD2ExternalOrders.best(child.context, scripts, chainState, pair, Vector.empty, buyLits,
                  extSnapshot, allClaims, height, producer,
                  requiredDirection = None, minProfitNanoErg = 0L, deadline = until)
              ).foreach { candidate =>
                tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, runFunding, wallet.p2pk, height,
                  explicitArb = None, requiredDirection = None, buyLits = buyLits, external = Some(candidate.order),
                  surpluses = actionableSurpluses())
                  .foreach { case (built, _, _) => if (commit(built, Vector.empty, Vector.empty, key)) pairHandled = true }
              }
            }
            if (pairHandled) handledPairs += key
            pairHandled
          }

          // 2a. Schedule chains in path order (topological waves by remaining hops) so continuations
          //     created in earlier batches join later batches in the same block.
          val stuckChainPairs = scala.collection.mutable.HashSet.empty[String]
          var chainPass = true
          while (chainPass && roomForBatch) {
            val allWaitingChains: Vector[LD2Chains.Chain] = distinctPairs.flatMap { p =>
              waitingOn(pairKey(p)).collect { case item if item.order.isInstanceOf[LD2Chains.Chain] =>
                item.order.asInstanceOf[LD2Chains.Chain]
              }
            }
            val candidateChainPairs = distinctPairs.filter { p =>
              val k = pairKey(p)
              !stuckChainPairs(k) && waitingOn(k).exists(_.order.isInstanceOf[LD2Chains.Chain])
            }
            if (candidateChainPairs.isEmpty) {
              chainPass = false
            } else {
              def incomingCount(targetKey: String): Int =
                allWaitingChains.count { c =>
                  ((c.hop + 1) until c.chain.hops).exists { h =>
                    pairKey(LD2SettlementBuilder.canonicalPair(c.chain.path(h).asset, c.chain.path(h + 1).asset)) == targetKey
                  }
                }
              val nextPair = candidateChainPairs.sortBy { p =>
                val k = pairKey(p)
                val chainsHere = waitingOn(k).collect { case item if item.order.isInstanceOf[LD2Chains.Chain] =>
                  item.order.asInstanceOf[LD2Chains.Chain]
                }
                val hasNonLast = chainsHere.exists(!_.lastHop)
                val deferErgLit = if (k == ergLitKey && !hasNonLast) 1 else 0
                val minHop = chainsHere.map(_.hop).min
                (incomingCount(k), deferErgLit, minHop, k)
              }.head
              val nextKey = pairKey(nextPair)
              val beforeCount = batchesBuilt
              val offered = if (nextKey == ergLitKey) confirmedBuyLits ++ madeBuyLits else Vector.empty
              orderBatches(nextPair, offered)
              if (batchesBuilt > beforeCount) stuckChainPairs.clear()
              else stuckChainPairs += nextKey
            }
          }

          // 2b. Remaining non-ERG/LIT pairs (standard orders, streams, and external orders), then
          //     ERG/LIT so LD2_BuyLit boxes created by other pairs settle in the same block.
          val (ergLitPairs, otherPairs) = activePairs.partition(pair => pairKey(pair) == ergLitKey)
          otherPairs.foreach { pair =>
            val key = pairKey(pair)
            if (roomForBatch && (waitingOn(key).nonEmpty || (!handledPairs(key) && extCandidateKeys(key)))) {
              orderBatches(pair, Vector.empty)
            }
          }
          val ergLitPair = ergLitPairs.headOption.orElse(
            if (madeBuyLits.isEmpty) None else distinctPairs.find(pair => pairKey(pair) == ergLitKey))
          ergLitPair.foreach { pair =>
            val allBuyLits = (confirmedBuyLits ++ madeBuyLits).filterNot(b => runClaims(b.input.id.toString))
            if (roomForBatch && (waitingOn(ergLitKey).nonEmpty || allBuyLits.nonEmpty ||
              (!handledPairs(ergLitKey) && extCandidateKeys(ergLitKey)))) {
              orderBatches(pair, allBuyLits)
            }
          }

          // 2c. Standalone surplus-release batch if actionable LD2_ChainSurplus boxes remain.
          //     When the boxes cannot release together, each is tried alone and a box no batch can
          //     release is passed over, so the boxes behind it come forward.
          if (roomForBatch) {
            val remainingSurpluses = actionableSurpluses()
            if (remainingSurpluses.nonEmpty) {
              val releasePair = distinctPairs.find(pairKey(_) == ergLitKey).getOrElse(distinctPairs.head)
              val key = pairKey(releasePair)
              def release(surps: Vector[LD2Chains.Surplus]): Either[String, LD2SettlementBuilder.BuiltBatch] = {
                var why = ""
                tryBuildPairBatch(child, chainState, guardData, releasePair, Vector.empty, runFunding,
                  wallet.p2pk, height, explicitArb = None, requiredDirection = None, surpluses = surps,
                  trySurplusesAlone = false, onFailure = (_, reason) => why = reason).map(_._1).toRight(why)
              }
              release(remainingSurpluses) match {
                case Right(built) => commit(built, Vector.empty, Vector.empty, key)
                case Left(_) =>
                  val alone = remainingSurpluses.iterator.takeWhile(_ => until.hasTimeLeft())
                    .map(s => s -> release(Vector(s))).toVector
                  refuse("chain surplus box", alone.collect { case (s, Left(why)) => s.input.id.toString -> why })
                  alone.collectFirst { case (_, Right(built)) => built }.foreach { built =>
                    if (roomForBatch) commit(built, Vector.empty, Vector.empty, key)
                  }
              }
            }
          }

          BatchRunResult(finished, openRoots.toSet)
        }

        // A chain moved past a hop and left there has traded with no fee and holds an intermediate
        // asset, so every chain a block starts must finish in it: drop the stranded ones and rebuild,
        // and in the last pass fill only chains at their last hop.
        var excludedRoots = Set.empty[String]
        var lastPass      = runBatches(excludedRoots)
        var finished      = lastPass.finished.toVector
        var rollbackTries = 0
        while (lastPass.strandedRoots.nonEmpty && rollbackTries < 2 && until.hasTimeLeft()) {
          excludedRoots ++= lastPass.strandedRoots
          lastPass = runBatches(excludedRoots)
          finished ++= lastPass.finished
          rollbackTries += 1
        }
        if (lastPass.strandedRoots.nonEmpty && until.hasTimeLeft()) {
          val everyUnfinished = allOrders.iterator.collect {
            case p if p.order.isInstanceOf[LD2Chains.Chain] && !p.order.asInstanceOf[LD2Chains.Chain].lastHop =>
              p.order.input.id.toString
          }.toSet
          finished ++= runBatches(everyUnfinished).finished
        }

        // Running out of time ends the work, it does not undo it: batches signed in time are offered.
        def unfilledBy(work: FinishedBatches): Int = allOrders.count(o => !work.claims(o.order.input.id.toString))
        def logLeftOut(filled: String => Boolean): Unit = {
          val unfilled = allOrders.map(_.order).filterNot(order => filled(order.input.id.toString))
          unfilled.take(MaxLeftOutLines).foreach { order =>
            val id = order.input.id.toString
            leftOut(s"order $id", openingReserves(order.canonicalPair))(logger.info(
              s"V2 order $id left out at height $height: " +
                refusals.getOrElse(id, "not tried alone; the block's room, time or direction went to other orders")))
          }
          if (unfilled.size > MaxLeftOutLines) leftOut("more orders", height)(logger.info(
            s"${unfilled.size - MaxLeftOutLines} more V2 order(s) left out at height $height"))
        }
        if (finished.isEmpty) {
          latestBuildDroppedEligible = allOrders.size
          logLeftOut(_ => false)
          None
        } else {
          val best = finished.minBy(work => (unfilledBy(work), -work.accepted.size))
          latestBuildDroppedEligible = unfilledBy(best)
          logLeftOut(best.claims)
          if (!until.hasTimeLeft())
            logger.info(s"V2 settlement chain at height $height ran out of time with ${best.accepted.size} " +
              s"transaction(s) finished and $latestBuildDroppedEligible order(s) left")
          allocation.foreach { alloc =>
            alloc.holdForCandidate(until.timeLeft max FundingHoldTimeout)
            heldFunding = walletBox.map(box => (snapshot.parentHeaderId, genesis.txId, box))
          }
          val interactions =
            best.accepted.filter(_.kind == CandidateTx.MempoolAncestor).map(tx => ChainFromMempool(tx.id)) ++
            best.packageParents.toVector.sorted.map(ChainFromPackage)
          // The stake funded the chain, so what its last batch hands back returns to the arb address
          val sweep = split.flatMap(_.stakeContract).flatMap(stakeSweep(child, best.change, _, producer))
            .filter(tx => best.accepted.size < maxTransactions &&
              tx.sizeBytes <= best.budget.maxBytes && tx.cost <= best.budget.maxCost)
          Some(CandidateBundle(best.accepted ++ sweep, interactions,
            best.receipts.filterNot(r => best.claims(r.outputId))))
        }
      } finally {
        allocation.foreach(_.release())
      }
    }.recover { case ex =>
      logger.warn(s"V2 settlement chain omitted at height $height: ${ex.getMessage}")
      None
    }.get

  /**
   * Attempt to build one pair's batch; if a customer order has a tight `minOut` or `maxDropBps`
   * that causes the batch to fail, retry with one order at a time (bounded by order count).
   * With `requiredDirection`, a batch is kept only if it routes no residual or routes one in that
   * direction (true for a residual in X): a retry that drops orders may not lock the pair the
   * other way and strand the block's second batch. Without `dropOrders`, no order is dropped.
   * `onFailure` hears of every attempt that failed: the orders it held, and why.
   */
  private def tryBuildPairBatch(child: LD2CandidateContext.Child,
                                chainState: LD2SettlementBuilder.ChainState,
                                guardData: LD2SettlementBuilder.GuardData,
                                pair: (Array[Byte], Array[Byte]),
                                orders: Vector[LD2Orders.Fill],
                                funding: Seq[InputUTXO],
                                change: Address,
                                height: Int,
                                explicitArb: Option[Vector[LD2SettlementBuilder.PlannedLeg]],
                                requiredDirection: Option[Boolean],
                                buyLits: Vector[LD2BuyLits.BuyLitBox] = Vector.empty,
                                external: Option[LD2SettlementBuilder.ExternalOrder] = None,
                                surpluses: Vector[LD2Chains.Surplus] = Vector.empty,
                                deliverPoolIds: Option[Set[String]] = None,
                                trySurplusesAlone: Boolean = true,
                                dropOrders: Boolean = true,
                                onFailure: (Vector[LD2Orders.Fill], String) => Unit = (_, _) => ())
  : Option[(LD2SettlementBuilder.BuiltBatch, Vector[LD2Orders.Fill], Vector[LD2BuyLits.BuyLitBox])] = {
    def attemptRaw(currentOrders: Vector[LD2Orders.Fill],
                   currentBuyLits: Vector[LD2BuyLits.BuyLitBox],
                   currentSurpluses: Vector[LD2Chains.Surplus]): Option[LD2SettlementBuilder.BuiltBatch] = {
      def failed(why: String): Option[LD2SettlementBuilder.BuiltBatch] = { onFailure(currentOrders, why); None }
      LD2SettlementBuilder.buildBatch(
        ctx = child.context,
        scripts = scripts,
        state = chainState,
        guardData = guardData,
        pair = pair,
        orders = currentOrders,
        producerFunding = funding,
        producerChange = change,
        height = height,
        explicitLegs = explicitArb,
        preHeader = Some(child.preHeader),
        fee = 0L,
        buyLits = currentBuyLits,
        external = external,
        surpluses = currentSurpluses,
        deliverPoolIds = deliverPoolIds
      ) match {
        case Failure(ex) => failed(ex.getMessage)
        case Success(built) if requiredDirection.exists(dir => built.plan.routed && built.plan.sellsX != dir) =>
          failed(AgainstDirection)
        case Success(built) => if (signs(child, built)) Some(built) else failed("refused at signing")
      }
    }

    // Try with actionable surplus boxes first; drop them on failure so they never block another batch.
    def attempt(currentOrders: Vector[LD2Orders.Fill],
                currentBuyLits: Vector[LD2BuyLits.BuyLitBox]): Option[LD2SettlementBuilder.BuiltBatch] = {
      val hasNonSurplusWork = currentOrders.nonEmpty || currentBuyLits.nonEmpty || external.isDefined || explicitArb.isDefined
      if (surpluses.isEmpty) attemptRaw(currentOrders, currentBuyLits, Vector.empty)
      else attemptRaw(currentOrders, currentBuyLits, surpluses).orElse {
        if (hasNonSurplusWork) attemptRaw(currentOrders, currentBuyLits, Vector.empty)
        else if (!trySurplusesAlone) None
        else surpluses.iterator.flatMap(single => attemptRaw(Vector.empty, Vector.empty, Vector(single))).take(1).toVector.headOption
      }
    }

    // With LD2_BuyLit boxes first; a batch they tip against the block's direction goes without them.
    def withOrders(currentOrders: Vector[LD2Orders.Fill]) =
      (if (buyLits.isEmpty) None else attempt(currentOrders, buyLits).map(b => (b, currentOrders, buyLits)))
        .orElse(if (currentOrders.isEmpty && external.isEmpty) None
          else attempt(currentOrders, Vector.empty).map(b => (b, currentOrders, Vector.empty)))

    if (orders.isEmpty && buyLits.isEmpty && external.isEmpty)
      attempt(Vector.empty, Vector.empty).map(b => (b, Vector.empty, Vector.empty))
    else withOrders(orders).orElse {
      if (!dropOrders) None
      else {
        // Shrink by halving prefixes first when the combined residual crosses a single-batch
        // no-gap band, then fall back to individual orders so later sequential batches clear the rest.
        val prefixCounts = (Iterator.iterate(orders.size / 2)(_ / 2).takeWhile(_ >= 2).toVector ++
          (if (orders.size > 2) Vector(2) else Vector.empty)).distinct
        prefixCounts.iterator.flatMap(k => withOrders(orders.take(k))).take(1).toVector.headOption
          .orElse(orders.iterator.flatMap(single => withOrders(Vector(single))).take(1).toVector.headOption)
      }
    }
  }

  /** Is box `id` passed over, refused on its own within the last [[RefusedTtlMs]]? */
  private def isRefused(id: String): Boolean =
    refusedBoxes.get.get(id).exists(at => System.currentTimeMillis() - at < RefusedTtlMs)

  /** Pass over the boxes in `refused`, each with why, for [[RefusedTtlMs]], keeping at most [[MaxRefused]] of the newest. */
  private def refuse(kind: String, refused: Seq[(String, String)]): Unit = if (refused.nonEmpty) {
    val now  = System.currentTimeMillis()
    val live = (refusedBoxes.get ++ refused.map(_._1 -> now)).filter { case (_, at) => now - at < RefusedTtlMs }
    refusedBoxes.set(if (live.size <= MaxRefused) live else live.toVector.sortBy(-_._2).take(MaxRefused).toMap)
    logger.warn(s"V2 $kind ${refused.map { case (id, why) => s"$id ($why)" }.mkString(", ")} refused on its own; " +
      s"passed over for ${RefusedTtlMs / 60000L} minutes")
  }

  /**
   * Signs `built` and keeps the result for [[signedFor]]. A batch the scripts refuse fails here, inside
   * the attempts, so they retry without surplus boxes and then order by order. Otherwise an input the
   * off-chain mirror accepts and a script refuses would be offered again in every later batch.
   */
  private def signs(child: LD2CandidateContext.Child, built: LD2SettlementBuilder.BuiltBatch): Boolean =
    Try(Batcher.withNodeMinimums(child.context, node.getNodeWallet.sign(built.tx))) match {
      case Success(signed) =>
        lastSigned = Some((built.tx, signed))
        true
      case Failure(ex) =>
        logger.info(s"V2 batch attempt refused at signing: ${ex.getMessage}")
        false
    }

  /**
   * The chain's first transaction when the arb stake can fund the producer input: the stake, and any
   * top-ups waiting at the arb address, to `value` at `producer` and the rest back to the stake's script,
   * with no fee. The settlement contracts want an input at the producer script the Holding names, which
   * the stake's script is not, so the input is split off at the producer's own key.
   *
   * None when the stake is claimed, is not under the producer's key, would keep less than a stake must
   * hold, or its successor cannot be noted. The wallet then funds the chain as before.
   */
  private def stakeSplit(child: LD2CandidateContext.Child,
                         stake: StakeFunding,
                         value: Long,
                         producer: Contract,
                         claimed: String => Boolean): Option[ProducerSplit] =
    Try {
      val ctx  = child.context
      val tree = stake.box.ergoTree
      require(!claimed(stake.box.boxId), "the basis or the mempool spends it")
      require(transactions.batching.arb.ArbStake.usable(stake.box, tree), "it is not a usable stake")
      require(arbitrage.contracts.ArbStakeContract.ownerP2PK(tree).contains(producer.ergoTreeHex),
        "it is not under the producer's key")
      val boxes  = stake.box +: stake.extras
        .filter(b => b.boxId != stake.box.boxId && !claimed(b.boxId) && b.ergoTree == tree && b.assets.isEmpty)
        .take(transactions.batching.arb.ArbStake.MaxExtras)
      val inputs = boxes.map(_.toInputUTXO(ctx))
      require(inputs.map(_.id.toString) == boxes.map(_.boxId), "a box does not read back as itself")
      val total = inputs.foldLeft(0L)((sum, in) => Math.addExact(sum, in.value))
      require(Math.subtractExact(total, value) >= transactions.batching.arb.ArbStake.MinStakeNanoErg,
        s"it holds $total nanoERG, and $value for the producer would leave it under a stake's minimum")
      val (member, producerInput, successor) = splitOff(child, inputs, value, producer)
      require(stake.handOn(successor.id.toString), "its successor could not be noted")
      if (lastSplitRefusal.nonEmpty) {
        lastSplitRefusal = ""
        logger.info(s"V2 settlement producer input is split off the arb stake again from ${stake.box.boxId}")
      }
      ProducerSplit(member, producerInput, Some(inputs.head.contract))
    } match {
      case Success(split) => Some(split)
      case Failure(ex) =>
        val reason = Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)
        if (reason != lastSplitRefusal) {
          lastSplitRefusal = reason
          logger.info(s"The arb stake ${stake.box.boxId} cannot fund the V2 settlement producer input, so the " +
            s"wallet does: $reason")
        }
        None
    }

  /**
   * The chain's first transaction when the wallet funds it with a box that holds tokens: `value` to `producer`,
   * and the rest of the ERG with every token back to the wallet in one box, with no fee. The initialization and
   * each batch then spend ERG alone, and the tokens leave the wallet's key in no transaction.
   */
  private def walletSplit(child: LD2CandidateContext.Child, box: InputUTXO, value: Long,
                          producer: Contract): ProducerSplit = {
    val (member, producerInput, _) = splitOff(child, Seq(box), value, producer)
    ProducerSplit(member, producerInput, None)
  }

  /**
   * A signed spend of `inputs` with exactly two outputs and no fee: `value` at `producer`, and what is left,
   * tokens included, back at the first input's script. Returns the transaction and both outputs.
   */
  private def splitOff(child: LD2CandidateContext.Child, inputs: Seq[InputUTXO], value: Long,
                       producer: Contract): (CandidateTx, InputUTXO, InputUTXO) = {
    val ctx     = child.context
    val total   = inputs.foldLeft(0L)((sum, in) => Math.addExact(sum, in.value))
    val rest    = UTXO(inputs.head.contract, Math.subtractExact(total, value), inputs.flatMap(_.tokens))
    val builder = TxBuilder(ctx).setInputs(inputs: _*).setOutputs(UTXO(producer, value), rest).setPreHeader(child.preHeader)
    val signed  = Batcher.withNodeMinimums(ctx, node.getNodeWallet.sign(builder.buildTx(0L, node.getNodeWallet.p2pk)))
    val outs    = signed.getOutputsToSpend
    require(outs.size == 2, "the split made change")
    val (producerInput, kept) = (InputUTXO(outs.get(0)), InputUTXO(outs.get(1)))
    require(producerInput.contract == producer && kept.contract == rest.contract && kept.value == rest.value &&
      kept.tokens == rest.tokens, "the split's outputs moved")
    (CandidateTx.signed(signed, SettlementKind), producerInput, kept)
  }

  /**
   * The chain's last transaction when the stake funded it: the last batch's producer change, its ERG back to
   * the arb address and any LIT to the producer, with no fee. It spends only boxes this chain created and
   * nothing in the block spends what it makes, so if it is refused nothing else goes with it. The box it leaves
   * at the arb address is folded into the stake by a later split. None when there is no change, or too little
   * ERG to be worth folding.
   */
  private def stakeSweep(child: LD2CandidateContext.Child,
                         change: Seq[InputUTXO],
                         stakeContract: Contract,
                         producer: Contract): Option[CandidateTx] =
    Try {
      val ctx   = child.context
      val total = change.foldLeft(0L)((sum, in) => Math.addExact(sum, in.value))
      val lit   = change.flatMap(_.tokens).groupBy(_.id.toString).toSeq.sortBy(_._1).map {
        case (_, held) => Token(held.head.id, held.foldLeft(0L)((sum, t) => Math.addExact(sum, t.amount)))
      }
      val litBox  = if (lit.isEmpty) None else Some(UTXO(producer, UTXO.MIN_CHANGE, lit))
      val toStake = total - litBox.fold(0L)(_.value)
      require(change.nonEmpty && toStake >= transactions.batching.arb.ArbStake.MinFoldNanoErg,
        s"$toStake nanoERG of change is too little to fold into the stake")
      val outputs = UTXO(stakeContract, toStake) +: litBox.toSeq
      val builder = TxBuilder(ctx).setInputs(change: _*).setOutputs(outputs: _*).setPreHeader(child.preHeader)
      val signed  = Batcher.withNodeMinimums(ctx, node.getNodeWallet.sign(builder.buildTx(0L, node.getNodeWallet.p2pk)))
      require(signed.getOutputsToSpend.size == outputs.size, "the sweep made change")
      CandidateTx.signed(signed, SettlementKind)
    } match {
      case Success(sweep) => Some(sweep)
      case Failure(ex) =>
        logger.debug(s"V2 settlement change stays at the producer: ${ex.getMessage}")
        None
    }

  /** The signature [[signs]] made for exactly this transaction, or a new one. */
  private def signedFor(child: LD2CandidateContext.Child, tx: UnsignedTransaction): SignedTransaction =
    lastSigned.collect { case (unsigned, signed) if unsigned eq tx => signed }
      .getOrElse(Batcher.withNodeMinimums(child.context, node.getNodeWallet.sign(tx)))

  /**
   * The arb a pair can take as a batch of its own, if it is worth one. Ahead of orders any surplus
   * is; alone, the rollup's ERG value of it must pay the miner reward and every fee auction the
   * producer funds, since an order-less batch has no execution fee to pay for them.
   */
  private def worthyArb(state: LD2SettlementBuilder.ChainState,
                        pair: (Array[Byte], Array[Byte]),
                        pendingOrders: Boolean): Option[Vector[LD2SettlementBuilder.PlannedLeg]] = {
    val params = state.singleton.params
    LD2SettlementBuilder.planArbitrage(params, state.entriesOnPair(pair._1, pair._2),
      state.liveOnPair(pair._1, pair._2), minSurplusX = 1L).filter { legs =>
      pendingOrders || {
        val flows = legs.map(_.toSettlementLeg)
        val surplusX = -flows.map(_.flowX).sum
        val surplusY = -flows.map(_.flowY).sum
        val ergValue = valueInErg(state, pair._1, surplusX) + valueInErg(state, pair._2, surplusY)
        val auctions = Seq(pair._1 -> surplusX, pair._2 -> surplusY)
          .count { case (token, surplus) => !token.sameElements(LD2Settlement.ErgId) && surplus > 0 }
        ergValue * (10000 - params.rebateBps) / 10000 >= BigInt(minMinerReward) + BigInt(auctions) * Parameters.MinFee
      }
    }
  }

  /** ERG value of `amount` of `currency`: itself for ERG, else its best previous-block quote on ERG/currency. */
  private def valueInErg(state: LD2SettlementBuilder.ChainState, currency: Array[Byte], amount: BigInt): BigInt =
    if (amount <= 0) BigInt(0)
    else if (currency.sameElements(LD2Settlement.ErgId)) amount
    else state.entriesOnPair(LD2Settlement.ErgId, currency).map(_.quote(amount, sellsX = false)).foldLeft(BigInt(0))(_ max _)

  private def selectFittingOrders(candidates: Vector[LD2OrderDiscovery.Prepared],
                                  carried: Set[String],
                                  claims: Set[String],
                                  slotsLeft: Int,
                                  budgetLeft: CandidateBudget): Vector[LD2OrderDiscovery.Prepared] = {
    var chosen          = Vector.empty[LD2OrderDiscovery.Prepared]
    var seenAncIds      = carried
    var claimedIns      = claims
    var usedAncSlots    = 0
    var usedBytes       = 0L
    var usedCost        = 0L
    var finishingChains = 0

    candidates.foreach { item =>
      val orderId = item.order.input.id.toString
      val isFinishingChain = item.order match {
        case c: LD2Chains.Chain => c.lastHop
        case _                  => false
      }
      val missing = item.ancestors.filterNot(tx => seenAncIds(tx.id))
      val ancIns  = missing.flatMap(_.inputIds)
      val addBytes = missing.map(_.sizeBytes.toLong).sum
      val addCost  = missing.map(_.cost).sum
      val fits = chosen.size < MaxOrdersPerBatch &&
        (!isFinishingChain || finishingChains < MaxFinishingChainsPerBatch) &&
        !claimedIns(orderId) &&
        usedAncSlots + missing.size + 1 <= slotsLeft &&
        usedBytes + addBytes < budgetLeft.maxBytes &&
        usedCost + addCost < budgetLeft.maxCost &&
        ancIns.distinct.size == ancIns.size &&
        !ancIns.exists(id => claimedIns(id) || id == orderId)
      if (fits) {
        chosen :+= item
        seenAncIds ++= missing.map(_.id)
        claimedIns ++= ancIns :+ orderId
        usedAncSlots += missing.size
        usedBytes += addBytes
        usedCost += addCost
        if (isFinishingChain) finishingChains += 1
      }
    }
    chosen
  }

  private def producerChangeOutputs(signed: org.ergoplatform.appkit.SignedTransaction,
                                    producer: Contract): Vector[InputUTXO] =
    signed.getOutputsToSpend.asScala.iterator.drop(1).map(InputUTXO(_))
      .filter(out => out.contract == producer && out.registers.isEmpty &&
        out.tokens.forall(_.id == scripts.protocol.litId))
      .toVector

  /** Prepare off-critical-path external source boxes (fee auctions, tracked pools, SigmaFi book/scripts). */
  private def prepareExternalSources(parentCtx: BlockchainContext,
                                     rawAuctions: Vector[InputUTXO])
  : (LD2ExternalOrders.Snapshot, Vector[(ArbPool, NodeBox)]) = {
    val parsedAuctions = rawAuctions.flatMap(LD2FeeAuctions.parse(_, scripts).toOption)
    val nodeApi = node.getNodeApi
    val indexOpt = externalSources.poolTracker.flatMap(_.latest).filter(_.headerId == LD2CandidateContext.parentId(parentCtx)).flatMap { tracked =>
      Try {
        val next = ArbDiscovery.index(parentCtx, tracked, cachedArbIndex.get, externalSources.ergoDexConfig,
          externalSources.deniedPools, {
            case PoolDeployment.LithosDexNative(c) => LDDeployments.vaultStands(nodeApi, c)
            case PoolDeployment.LithosDexToken(c)  => LDDeployments.vaultStands(nodeApi, c)
            case _ => true
          })
        cachedArbIndex.set(Some(next))
        next
      }.toOption
    }
    val parsedPools = indexOpt.map(_.parsed.values.toVector).getOrElse(Vector.empty)
    val sigmaUsd    = parsedPools.collect { case ArbPoolEntry(p: SigmaUsdArbPool, b) => p -> b }
    val ergoDexCl   = parsedPools.collect { case ArbPoolEntry(p: ErgoDexClArbPool, b) => p -> b }
    val v1T2T       = parsedPools.collect { case ArbPoolEntry(p: LithosDexT2TArbPool, b) => p -> b }
    val resalePools = parsedPools.collect {
      case ArbPoolEntry(p: ErgoDexArbPool, b) if p.x.isErg   => (p: ArbPool) -> b
      case ArbPoolEntry(p: LithosDexArbPool, b) if p.x.isErg => (p: ArbPool) -> b
    }

    val zcBook = externalSources.zcTracker.flatMap(_.book)
    val zcScripts = (for (book <- zcBook; resolver <- externalSources.zcResolver) yield {
      val budget = new ZcBudget(MaxExternalResolverReads)
      val out = scala.collection.mutable.HashMap.empty[String, Contract]
      book.boxes.valuesIterator.take(LD2ExternalOrders.MaxCandidatesPerSource).foreach { entry =>
        entry.record match {
          case l: ZcLot if l.market.tokenId.isEmpty && ZcRules.lotValid(l) && l.box.assets.size == 1 =>
            resolver.script(l, pending = false, budget).flatMap(SigmaFiBoxes.parse)
              .foreach(t => out.put(l.boxId, Contract(t)))
          case a: ZcAsk if !a.priced && a.market.tokenId.isEmpty =>
            resolver.script(a, pending = false, budget).flatMap(SigmaFiBoxes.parse)
              .foreach(t => out.put(a.boxId, Contract(t)))
          case _ => ()
        }
      }
      out.toMap
    }).getOrElse(Map.empty[String, Contract])

    (LD2ExternalOrders.Snapshot(parsedAuctions, sigmaUsd, ergoDexCl, v1T2T, zcBook, zcScripts), resalePools)
  }

  /**
   * An unconfirmed order, stream, or chain, live past the next block, whose settlement payout fits.
   * A box whose checks throw is passed over on its own.
   */
  private def parseFill(box: NodeBox, ctx: BlockchainContext): Option[LD2Orders.Fill] =
    Try(parseFillUnchecked(box, ctx)) match {
      case Success(fill) => fill
      case Failure(ex) =>
        logger.info(s"V2 mempool order ${box.boxId} passed over: ${ex.getMessage}")
        None
    }

  /** [[LD2ArbSource.settledPayoutFits]], naming an order whose check throws in the log once. */
  private def payoutFits(ctx: BlockchainContext, fill: LD2Orders.Fill): Boolean =
    settledPayoutFits(ctx, fill, why => payoutThrew(fill.input.id.toString, why)(
      logger.warn(s"V2 order ${fill.input.id} is not offered: its payout check failed: $why")))

  private def parseFillUnchecked(box: NodeBox, ctx: BlockchainContext): Option[LD2Orders.Fill] = {
    val orderedRegs = box.additionalRegisters.ordered
    val minExpiry   = ctx.getHeight + 1
    if (LD2ScanSupport.prefilterOrder(box, orderHex, orderedRegs, minExpiry)) {
      LD2ScanSupport.toInputWithContract(box, scripts.order, orderHex, orderedRegs, ctx)
        .flatMap(in => LD2Orders.parse(in, scripts).toOption)
        .filter(f => f.terms.expiryHeight > minExpiry && payoutFits(ctx, f))
    } else if (LD2ScanSupport.prefilterStream(box, streamHex, orderedRegs, minExpiry)) {
      LD2ScanSupport.toInputWithContract(box, scripts.streamOrder, streamHex, orderedRegs, ctx)
        .flatMap(in => LD2Streams.parseAny(in, scripts).toOption)
        .filter(f => f.terms.expiryHeight > minExpiry && payoutFits(ctx, f))
    } else if (LD2ScanSupport.prefilterChain(box, chainHex, orderedRegs, minExpiry)) {
      LD2ScanSupport.toInputWithContract(box, scripts.chainOrder, chainHex, orderedRegs, ctx)
        .flatMap(in => LD2Chains.parse(in, scripts).toOption)
        .filter(f => f.terms.expiryHeight > minExpiry && payoutFits(ctx, f))
    } else None
  }

  /**
   * Confirmed order, stream, or chain parse backed by a per-script bounded LRU verdict cache.
   * Always re-checks `expiryHeight > ctx.getHeight + 1` and node box-minimum rules on every tip.
   */
  private def parseConfirmedFill(box: NodeBox,
                                 contract: Contract,
                                 expectedHex: String,
                                 treeHash: Array[Byte],
                                 cache: LD2ScanSupport.ParseCache[LD2ScanSupport.CachedFill],
                                 ctx: BlockchainContext): LD2ScanSupport.ParseVerdict[LD2Orders.Fill] = {
    val orderedRegs = box.additionalRegisters.ordered
    val minExpiry   = ctx.getHeight + 1
    val preOk =
      if (contract eq scripts.order) LD2ScanSupport.prefilterOrder(box, expectedHex, orderedRegs, minExpiry)
      else if (contract eq scripts.streamOrder) LD2ScanSupport.prefilterStream(box, expectedHex, orderedRegs, minExpiry)
      else LD2ScanSupport.prefilterChain(box, expectedHex, orderedRegs, minExpiry)
    if (!preOk) return LD2ScanSupport.Rejected(cacheHit = false)

    def payoutFitsNow(cached: LD2ScanSupport.CachedFill): Boolean =
      cached.fill.terms.expiryHeight > minExpiry && (cached.staticPayout match {
        case Some((sizeBytes, value)) =>
          sizeBytes <= utils.BoxMinimum.MaxBoxBytes &&
            value >= Math.multiplyExact(sizeBytes.toLong, utils.BoxMinimum.perByte(ctx))
        case None => payoutFits(ctx, cached.fill)
      })

    val key = LD2ScanSupport.BoxFingerprint.of(box, treeHash, orderedRegs)
    cache.getPositive(key) match {
      case Some(cached) =>
        if (payoutFitsNow(cached)) LD2ScanSupport.Accepted(cached.fill, cacheHit = true)
        else LD2ScanSupport.Rejected(cacheHit = true)
      case None if cache.isNegative(key) =>
        LD2ScanSupport.Rejected(cacheHit = true)
      case None =>
        val parsed = LD2ScanSupport.toInputWithContract(box, contract, expectedHex, orderedRegs, ctx).flatMap { in =>
          val res: Try[LD2Orders.Fill] =
            if (contract eq scripts.streamOrder) LD2Streams.parseAny(in, scripts)
            else if (contract eq scripts.chainOrder) LD2Chains.parse(in, scripts)
            else LD2Orders.parse(in, scripts)
          res.toOption
        }
        parsed match {
          case Some(fill) =>
            val staticPayout = fill match {
              case o: LD2Orders.Order =>
                Try {
                  val payout = o.settledPayout(probeOut(o))
                  (utils.BoxMinimum.bytes(ctx, payout), payout.value)
                }.toOption
              case _ => None
            }
            val cached = LD2ScanSupport.CachedFill(fill, staticPayout)
            cache.putPositive(key, cached)
            if (payoutFitsNow(cached)) LD2ScanSupport.Accepted(fill, cacheHit = false)
            else LD2ScanSupport.Rejected(cacheHit = false)
          case None =>
            cache.putNegative(key)
            LD2ScanSupport.Rejected(cacheHit = false)
        }
    }
  }

  /** Confirmed surplus or `LD2_BuyLit` parse backed by a per-script bounded LRU verdict cache. */
  private def parseConfirmedBox[A <: AnyRef](box: NodeBox,
                                   contract: Contract,
                                   expectedHex: String,
                                   treeHash: Array[Byte],
                                   cache: LD2ScanSupport.ParseCache[A],
                                   ctx: BlockchainContext,
                                   prefilter: (NodeBox, String, Seq[String]) => Boolean)
                                  (parse: InputUTXO => Try[A]): LD2ScanSupport.ParseVerdict[A] = {
    val orderedRegs = box.additionalRegisters.ordered
    if (!prefilter(box, expectedHex, orderedRegs)) return LD2ScanSupport.Rejected(cacheHit = false)
    val key = LD2ScanSupport.BoxFingerprint.of(box, treeHash, orderedRegs)
    cache.getPositive(key) match {
      case Some(v) => LD2ScanSupport.Accepted(v, cacheHit = true)
      case None if cache.isNegative(key) => LD2ScanSupport.Rejected(cacheHit = true)
      case None =>
        LD2ScanSupport.toInputWithContract(box, contract, expectedHex, orderedRegs, ctx)
          .flatMap(in => parse(in).toOption) match {
          case Some(v) =>
            cache.putPositive(key, v)
            LD2ScanSupport.Accepted(v, cacheHit = false)
          case None =>
            cache.putNegative(key)
            LD2ScanSupport.Rejected(cacheHit = false)
        }
    }
  }

  /**
   * Authenticate genesis-proven full-range pools other than the hub, such as LIT/X, with standing
   * vaults, before listing them in settlement initialization, deepest in ERG first. Also returns
   * each token's ERG price from the deepest ERG pool for it among the hub and these pools.
   *
   * Anyone can make a box under the full-range guard, so the whole guard is read, to the
   * batcher's ceiling or the deadline, and a box whose genesis was refuted once is never checked
   * again: newer boxes cannot push a pool out of reach, and each costs its maker one check.
   */
  private def discoverFullRanges(ctx: BlockchainContext, reads: LD2CandidateReads,
                                 hubNft: Option[ErgoId],
                                 hub: Option[LD2Swaps.Pool],
                                 limit: Int,
                                 sameParent: () => Boolean,
                                 deadline: Deadline): (Vector[(LD2SettlementBuilder.V2Venue, NodeBox)], ErgPrices) = {
    val api  = node.getNodeApi
    val seen = scala.collection.mutable.HashSet.empty[String]
    val (candidates, _, _) = LD2ScanSupport.scanComplete(
      "full-range pool", reads.byTree(fullRangeGuardHex, SortDirection.Desc), sameParent, deadline) { box =>
      val regs = box.additionalRegisters.ordered
      if (regs.isEmpty) None
      else LD2ScanSupport.toInputWithContract(box, scripts.fullRange.guard, fullRangeGuardHex, regs, ctx)
        .flatMap(LD2Swaps.fullRange(_, scripts).toOption)
        .filterNot(pool => hubNft.contains(pool.id))
        .filter(pool => seen.add(pool.id.toString))
        .flatMap(pool => pool.fullRangeIds.map(ids => (pool, ids, box)))
        .filter { case (_, ids, b) => LDDeployments.verifyV2FullRange(b, scripts, ids) }
    }.get
    // Undecided pools are checked deepest first, valued at prices from the hub and pools already
    // proven, so a pile of thin boxes cannot spend the checks ahead of a real pool.
    val knownPrices = ergPricesOf(hub.toVector ++ candidates.collect {
      case (pool, ids, _) if verdicts.known(FullRangeKey + ids.poolNft).contains(true) => pool
    })
    val ranked = candidates.sortBy { case (pool, _, _) => (-ergDepth(pool, knownPrices), pool.id.toString) }
    val proven = provenOnly(ranked, deadline)(c => FullRangeKey + c._2.poolNft)(c =>
      LDDeployments.classifyV2FullRangeCreation(api, c._2.poolNft, scripts))
    val prices = ergPricesOf(hub.toVector ++ proven.map(_._1))
    if (limit <= 0) return (Vector.empty, prices)

    val listed = LD2VenueRoster.rankFullRanges(proven, prices)(_._1).iterator
      .filter { case (_, ids, _) =>
        deadline.hasTimeLeft() && Try(reads.standing(ids.vaultNft.toString,
          scripts.fullRangePool(ids).vault.ergoTreeHex)).getOrElse(false)
      }
      .map { case (pool, _, box) => LD2SettlementBuilder.V2Venue(pool) -> box }
      .take(limit).toVector
    (listed, prices)
  }

  /**
   * The candidates whose provenance is proven: known verdicts cost nothing, and at most
   * [[MaxProvenanceChecks]] undecided ones are checked, in the order given, before `deadline`.
   */
  private def provenOnly[A](candidates: Vector[A], deadline: Deadline)
                           (key: A => String)(check: A => Try[LDDeployments.Provenance]): Vector[A] = {
    var checks = 0
    candidates.filter { candidate =>
      verdicts.known(key(candidate)) match {
        case Some(proven) => proven
        case None if checks < MaxProvenanceChecks && deadline.hasTimeLeft() =>
          checks += 1
          verdicts.decide(key(candidate))(check(candidate)).toOption.contains(LDDeployments.Provenance.Proven)
        case None => false
      }
    }
  }

  /**
   * Authenticate mint-proven CL positions before listing them in settlement initialization. Every
   * position shares one guard, so the scan covers all pairs, read as full-range pools are. Positions
   * rank by their real reserves valued in ERG, never at their own shifted price, which a position's
   * offsets can set anywhere; at most [[LD2VenueRoster.MaxPositionsPerPair]] of each pair are kept, so no pair's
   * positions crowd out another's.
   */
  private def discoverPositions(ctx: BlockchainContext, reads: LD2CandidateReads,
                                limit: Int,
                                prices: ErgPrices,
                                sameParent: () => Boolean,
                                deadline: Deadline): Vector[(LD2SettlementBuilder.V2Venue, NodeBox)] = {
    if (limit <= 0) return Vector.empty
    val api  = node.getNodeApi
    val seen = scala.collection.mutable.HashSet.empty[String]
    val (scanned, _, _) = LD2ScanSupport.scanComplete(
      "CL position", reads.byTree(clGuardHex, SortDirection.Desc), sameParent, deadline) { box =>
      LDDeployments.v2PositionIdentity(box, scripts).filter(seen.add).flatMap { id =>
        LD2ScanSupport.toInputWithContract(box, scripts.cl.guard, clGuardHex, box.additionalRegisters.ordered, ctx)
          .flatMap(LD2Swaps.position(_, scripts, ErgoId.create(id)).toOption)
          .map(pool => LD2SettlementBuilder.V2Venue(pool) -> box)
      }
    }.get
    def depthOrder(found: (LD2SettlementBuilder.V2Venue, NodeBox)): (BigInt, String) =
      (-ergDepth(found._1.pool, prices), found._1.idHex)
    val proven = provenOnly(scanned.sortBy(depthOrder), deadline)(_._1.idHex)(found =>
      LDDeployments.classifyV2PositionMint(api, found._1.idHex, scripts))
    LD2VenueRoster.rankPositions(proven, prices)(_._1.pool).take(limit)
  }

  private def pairKey(pair: (Array[Byte], Array[Byte])): String = LD2ArbSource.pairKey(pair)
}

object LD2ArbSource {

  /** Transaction kind tag for every transaction of the settlement chain, the producer split included. */
  final val SettlementKind = "lithosdex-v2-settlement"

  /**
   * The arb stake a settlement chain may fund its producer input from.
   *
   * @param box    the stake, found unspent in the confirmed UTXO set at the chain's parent
   * @param extras other confirmed boxes at the arb address, which the split folds into the stake
   * @param handOn notes an output as the stake's successor, and says whether it did. The split is not
   *               offered unless it did, so the stake is never lost track of in the block that carries it
   */
  final case class StakeFunding(box: NodeBox, extras: Vector[NodeBox], handOn: String => Boolean)

  /**
   * A signed split the chain starts with: `member` makes `producerInput`. `stakeContract` is the arb stake's
   * script when the stake was split, and None when a wallet box was.
   */
  private final case class ProducerSplit(member: CandidateTx, producerInput: InputUTXO, stakeContract: Option[Contract])

  /** Settlement batches per block when the config does not say: a pair takes at most three. */
  final val DefaultMaxBatchesPerBlock = 16
  /** Whether the V1 ERG/LIT hub is listed as kind 4 by default when the singleton names its script. */
  final val DefaultListV1Hub = true

  /** True when `order`'s payout box satisfies the node's box-size and minimum-value-per-byte rules. */
  private[lithosdex] def payoutMeetsMinimum(ctx: BlockchainContext,
                                            order: LD2Orders.Order,
                                            publicFill: Boolean): Boolean =
    Try(boxFits(ctx, order.payoutBox(probeOut(order), publicFill))).getOrElse(false)

  /**
   * True when a fill's settlement payout at its minimum, and every carry output, meet the node's rules.
   * False when building one throws, after `onThrow` hears why.
   */
  private[lithosdex] def settledPayoutFits(ctx: BlockchainContext, fill: LD2Orders.Fill,
                                           onThrow: String => Unit = _ => ()): Boolean =
    Try(boxFits(ctx, fill.settledPayout(probeOut(fill))) &&
      fill.carryOutputs(ctx.getHeight + 1).forall(boxFits(ctx, _))) match {
      case Success(fits) => fits
      case Failure(ex) =>
        onThrow(Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName))
        false
    }

  private def probeOut(fill: LD2Orders.Fill): Long = fill match {
    case c: LD2Chains.Chain => if (c.chain.tokenOut.isDefined) math.max(1L, c.chain.minOut) else c.chain.minOut
    case _                  => if (fill.terms.tokenOut.isDefined) math.max(1L, fill.terms.minOut) else fill.terms.minOut
  }

  private def boxFits(ctx: BlockchainContext, box: UTXO): Boolean = {
    val bytes = utils.BoxMinimum.bytes(ctx, box)
    bytes <= utils.BoxMinimum.MaxBoxBytes &&
      box.value >= Math.multiplyExact(bytes.toLong, utils.BoxMinimum.perByte(ctx))
  }
  private val MaxOrdersPerBatch   = 12
  // Left-out orders one build names in the log, each once per reserve state; the rest are counted.
  private val MaxLeftOutLines     = 50
  private[lithosdex] val MaxFinishingChainsPerBatch = 4
  private val MaxSurplusesPerBatch = 4
  // The least time the wallet has to hold a finished chain's funding, which may end at the build's deadline.
  private val FundingHoldTimeout = 100.milliseconds
  // A batch's rollup outputs: one ERG-only fee box and an auction for each of the pair's tokens.
  private val ProducerReservePerBatch = 3L
  private[lithosdex] val LargeOrderImpactBps = 100L
  private[lithosdex] val ImpactProbeDivisor  = 100
  // Genesis verdicts share the CL mint verdict cache under this prefix.
  private val FullRangeKey        = "full-range:"
  private val MaxProvenanceChecks = 24
  // LD2_BuyLit boxes settled in one batch, each one input and part of a payout.
  private val MaxBuyLitsPerBatch  = 8
  // How long a surplus or LD2_BuyLit box refused on its own is passed over, and how many such
  // refusals are remembered, the newest kept.
  private val RefusedTtlMs = 60L * 60L * 1000L
  private val MaxRefused   = 512

  /** Why a batch that would lock the pair the other way is refused. It is not the fault of the orders in it. */
  private val AgainstDirection = "it would route against the block's direction"

  /**
   * `gathered` without the resting limit orders nothing can fill at the previous block's prices. A limit
   * stays when a listed venue quotes its price, or when an order on the other side of its pair could cross
   * it and the midpoint meets its price. One kept wrongly would count towards the pair's direction. A limit
   * whose check throws is left out, and `onThrow` hears its box ID and why.
   */
  private[lithosdex] def withoutRestingLimits(gathered: Vector[LD2OrderDiscovery.Prepared],
                                              params: LD2Settlement.Params,
                                              entries: Seq[LD2Settlement.Entry],
                                              onThrow: (String, String) => Unit = (_, _) => ())
  : Vector[LD2OrderDiscovery.Prepared] = {
    val crossSides = gathered.iterator.filterNot(_.order.isInstanceOf[LD2Streams.LimitOrder])
      .map(p => (pairKey(p.order.canonicalPair), p.order.sellsCanonicalX)).toSet
    gathered.filter(_.order match {
      case l: LD2Streams.LimitOrder =>
        Try {
          val onPair = entries.filter(_.onPair(l.canonicalPair._1, l.canonicalPair._2))
          l.quotedAtLimit(onPair) ||
            (crossSides((pairKey(l.canonicalPair), !l.sellsCanonicalX)) && l.metAtMidpoint(params, onPair))
        } match {
          case Success(kept) => kept
          case Failure(ex) =>
            onThrow(l.input.id.toString, String.valueOf(ex.getMessage))
            false
        }
      case _ => true
    })
  }

  private[lithosdex] def pairKey(pair: (Array[Byte], Array[Byte])): String =
    Hex.toHexString(pair._1) + ":" + Hex.toHexString(pair._2)

  /** Each token's ERG price as the (ERG, token) real reserves of the deepest ERG pool for it, by token ID. */
  type ErgPrices = Map[String, (BigInt, BigInt)]

  /** Prices from full-range ERG pools only, whose price their real reserves set. */
  def ergPricesOf(pools: Seq[LD2Swaps.Pool]): ErgPrices =
    pools.filter(p => p.isFullRange && p.xIsErg && p.reserves.realX > 0L && p.reserves.realY > 0L)
      .groupBy(_.tokenY.toString)
      .map { case (token, onToken) =>
        val deepest = onToken.maxBy(p => (p.reserves.realX, p.id.toString))
        token -> (BigInt(deepest.reserves.realX), BigInt(deepest.reserves.realY))
      }

  /** A pool's real reserves in ERG: ERG as itself, a token at its price, a token with no price as 0. */
  private[lithosdex] def ergDepth(pool: LD2Swaps.Pool, prices: ErgPrices): BigInt = {
    def value(token: Option[ErgoId], amount: Long): BigInt = token match {
      case None     => BigInt(amount)
      case Some(id) => prices.get(id.toString).fold(BigInt(0)) { case (erg, held) => BigInt(amount) * erg / held }
    }
    value(pool.tokenX, pool.reserves.realX) + value(Some(pool.tokenY), pool.reserves.realY)
  }

  /**
   * A pair's waiting orders split into at most two batches that both net the block's direction, or
   * nothing, so the second never reverses the first under the direction lock.
   *
   * @param first     the batch to build first
   * @param second    the batch to build after it, or empty
   * @param direction the residual direction every batch must keep (true for X), when there are two
   * @param refs      the pair's CoW midpoint as (refY, refX)
   */
  final case class Grouping(first: Vector[LD2OrderDiscovery.Prepared],
                            second: Vector[LD2OrderDiscovery.Prepared],
                            direction: Option[Boolean],
                            refs: (BigInt, BigInt))

  /**
   * Group a pair's orders by the block's net direction. Every order on a side gets one rate, so a
   * small order beside a large one on its side would pay part of the large one's price impact; an
   * order is large when the best single venue quotes it more than [[LargeOrderImpactBps]] below a
   * hundredth of it, scaled up.
   *
   * The net direction comes from all waiting orders with the logic's own exact inequality,
   * `totalX * refY >= totalY * refX`. One batch when the opposing side's volume exceeds the large
   * orders on the net side, or when either size group on that side is empty. Otherwise two: the
   * small net-side orders plus opposing orders, smallest first, while the net holds; then the
   * large net-side orders with the remaining opposing ones, which they outweigh. With no midpoint
   * nothing crosses, so only the side with more orders fills and the other waits a block.
   */
  def netDirectionGroups(orders: Vector[LD2OrderDiscovery.Prepared],
                         params: LD2Settlement.Params,
                         onPair: Seq[LD2Settlement.Entry]): Grouping = {
    val (refY, refX) = LD2Settlement.midpoint(params, onPair)
    val refs = (refY, refX)
    if (orders.isEmpty) return Grouping(Vector.empty, Vector.empty, None, refs)

    def best(amount: BigInt, sellsX: Boolean): BigInt = onPair.map(_.quote(amount, sellsX)).foldLeft(BigInt(0))(_ max _)
    def large(order: LD2Orders.Fill): Boolean = {
      val amount = BigInt(order.terms.amountIn)
      val probe  = amount / ImpactProbeDivisor
      probe > 0 && best(amount, order.sellsCanonicalX) * 10000 <
        best(probe, order.sellsCanonicalX) * ImpactProbeDivisor * (10000 - LargeOrderImpactBps)
    }
    def amount(p: LD2OrderDiscovery.Prepared): BigInt = BigInt(p.order.terms.amountIn)
    val (xSide, ySide) = orders.partition(_.order.sellsCanonicalX)
    val totalX = xSide.map(amount).sum
    val totalY = ySide.map(amount).sum

    if (refX <= 0 || refY <= 0) {
      // No midpoint: nothing can cross, so the side with more orders fills alone.
      val (kept, sellsX) = if (xSide.size >= ySide.size) (xSide, true) else (ySide, false)
      val (largeKept, smallKept) = kept.partition(p => large(p.order))
      if (smallKept.isEmpty || largeKept.isEmpty) Grouping(kept, Vector.empty, Some(sellsX), refs)
      else Grouping(smallKept, largeKept, Some(sellsX), refs)
    } else {
      val netX = totalX * refY >= totalY * refX
      val (majority, opposing) = if (netX) (xSide, ySide) else (ySide, xSide)
      val (largeMaj, smallMaj) = majority.partition(p => large(p.order))
      // Volumes in common units: X-side amounts times refY against Y-side amounts times refX.
      def weight(sideX: Boolean, total: BigInt): BigInt = if (sideX) total * refY else total * refX
      val largeWeight = weight(netX, largeMaj.map(amount).sum)
      val oppWeight   = weight(!netX, opposing.map(amount).sum)
      if (oppWeight > largeWeight || smallMaj.isEmpty || largeMaj.isEmpty) Grouping(orders, Vector.empty, None, refs)
      else {
        var firstX = if (netX) smallMaj.map(amount).sum else BigInt(0)
        var firstY = if (netX) BigInt(0) else smallMaj.map(amount).sum
        var first  = smallMaj
        var rest   = Vector.empty[LD2OrderDiscovery.Prepared]
        opposing.sortBy(p => (amount(p), p.order.input.id.toString)).foreach { opp =>
          val (tryX, tryY) = if (netX) (firstX, firstY + amount(opp)) else (firstX + amount(opp), firstY)
          if (keepsDirection(tryX, tryY, netX, refs)) {
            first :+= opp; firstX = tryX; firstY = tryY
          } else rest :+= opp
        }
        Grouping(first, largeMaj ++ rest, Some(netX), refs)
      }
    }
  }

  /** Does a batch of these totals net in direction `sellsX` (true for X), or to nothing? */
  def keepsDirection(totalX: BigInt, totalY: BigInt, sellsX: Boolean, refs: (BigInt, BigInt)): Boolean = {
    val (refY, refX) = refs
    if (sellsX) totalX * refY >= totalY * refX else totalY * refX >= totalX * refY
  }

  /**
   * Drop opposing orders, largest first, until the selection nets in direction `sellsX` or to
   * nothing: truncation by budget or the order cap must not lock the pair the other way.
   */
  def trimToDirection(selected: Vector[LD2OrderDiscovery.Prepared],
                      sellsX: Boolean,
                      refs: (BigInt, BigInt)): Vector[LD2OrderDiscovery.Prepared] = {
    def totals(of: Vector[LD2OrderDiscovery.Prepared]): (BigInt, BigInt) =
      (of.filter(_.order.sellsCanonicalX).map(p => BigInt(p.order.terms.amountIn)).sum,
        of.filterNot(_.order.sellsCanonicalX).map(p => BigInt(p.order.terms.amountIn)).sum)
    var kept = selected
    while ({ val (x, y) = totals(kept); !keepsDirection(x, y, sellsX, refs) }) {
      val opposing = kept.filter(_.order.sellsCanonicalX != sellsX)
      if (opposing.isEmpty) return Vector.empty
      val drop = opposing.maxBy(p => (p.order.terms.amountIn, p.order.input.id.toString))
      kept = kept.filterNot(_ eq drop)
    }
    kept
  }

  /** Most SigmaFi script resolutions per `prepare` pass for V2 external orders. */
  private val MaxExternalResolverReads = 16

  /** Optional external source handles wired from the mining server when arb tracking is active. */
  final case class ExternalSources(poolTracker: Option[PoolTracker] = None,
                                   zcTracker: Option[ZcTracker] = None,
                                   zcResolver: Option[ZcResolver] = None,
                                   machina: Option[MachinaHandoff] = None,
                                   ergoDexConfig: configs.BatchingConfig = configs.BatchingConfig.ErgoDexDefault,
                                   deniedPools: Set[String] = Set.empty)

  private final case class PreparedSnapshot(parentHeaderId: String,
                                            context: BlockchainContext,
                                            singleton: LD2SettlementBuilder.Singleton,
                                            emissionBox: InputUTXO,
                                            publicGate: Option[LD2PublicGate],
                                            emissionConfig: InputUTXO,
                                            venues: Vector[LD2SettlementBuilder.Venue],
                                            initProof: Option[Array[Byte]],
                                            orders: Vector[LD2Orders.Fill],
                                            pendingAtPreparation: Set[String],
                                            surpluses: Vector[LD2Chains.Surplus] = Vector.empty,
                                            buyLits: Vector[LD2BuyLits.BuyLitBox],
                                            feeBoxes: Vector[InputUTXO],
                                            auctions: Vector[InputUTXO],
                                            boxes: Map[String, NodeBox],
                                            externalBase: LD2ExternalOrders.Snapshot = LD2ExternalOrders.Snapshot(),
                                            resalePools: Vector[(ArbPool, NodeBox)] = Vector.empty,
                                            ergPrices: ErgPrices = Map.empty)

  /** Instantiate the settlement candidate source when `batching.arb.lithosdexV2.settlementNft` is set. */
  def configured(config: Configuration,
                 node: NodeContext,
                 wallet: ActorRef,
                 budget: CandidateBudget,
                 externalSources: ExternalSources = ExternalSources(),
                 useTrueProp: Boolean = false): Option[LD2ArbSource] =
    configuredScripts(config, node.getNetwork).map { compiled =>
      val hubIds = configuredHubIds(config, node.getNetwork)
      new LD2ArbSource(
        node = node,
        walletRef = wallet,
        scripts = compiled,
        hubIds = hubIds,
        budget = budget,
        minMinerReward = 2L * Parameters.MinFee,
        customerOrdersEnabled = config.getOptional[Boolean]("lithosdex-v2.customerOrders.candidate.enabled").getOrElse(true),
        maxBatchesPerBlock = math.max(1, config.getOptional[Int]("lithosdex-v2.settlement.maxBatchesPerBlock")
          .getOrElse(DefaultMaxBatchesPerBlock)),
        legacyVenues = configuredLegacyVenues(config),
        listV1Hub = config.getOptional[Boolean]("lithosdex-v2.settlement.listV1Hub").getOrElse(DefaultListV1Hub),
        externalSources = externalSources,
        useTrueProp = useTrueProp
      )
    }

  /**
   * Pools outside LithosDex the settlement lists beside the V2 venues, from
   * `lithosdex-v2.settlement.legacyVenues`: entries `"<pool NFT hex>:<kind>"`, kind 2 for an ErgoDEX
   * ERG/token pool, 3 for an ErgoDEX token/token pool and 5 for a Mew token/token pool, which also lists
   * one whose tokens are not verified. Malformed entries are skipped.
   */
  def configuredLegacyVenues(config: Configuration): Vector[(ErgoId, Byte)] =
    config.getOptional[Seq[String]]("lithosdex-v2.settlement.legacyVenues").getOrElse(Seq.empty).flatMap { raw =>
      raw.split(":") match {
        case Array(nft, kind) =>
          Try((ErgoId.create(nft.trim), kind.trim.toByte)).toOption
            .filter { case (_, k) =>
              k == LD2Settlement.KindErgoDexN2T || k == LD2Settlement.KindErgoDexT2T || k == LD2Settlement.KindMewT2T
            }
        case _ => None
      }
    }.toVector

  /** Resolve the settlement NFT from `batching.arb.lithosdexV2.settlementNft`, falling back to [[LD2Deployment]]. */
  def configuredSettlementNft(config: Configuration, network: NetworkType): Option[ErgoId] =
    configuredSettlementNft(config, LD2Deployment.settlementNft(network))

  private[lithosdex] def configuredSettlementNft(config: Configuration,
                                                 defaultSettlementNft: Option[ErgoId]): Option[ErgoId] =
    config.getOptional[String]("batching.arb.lithosdexV2.settlementNft")
      .map(_.trim).filter(_.nonEmpty).map(ErgoId.create)
      .orElse(defaultSettlementNft)

  /** Compile the shared [[LD2Scripts.Compiled]] set when a settlement NFT is configured or shipped for `network`. */
  def configuredScripts(config: Configuration, network: NetworkType): Option[LD2Scripts.Compiled] =
    configuredSettlementNft(config, network)
      .map(nft => LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, nft)))

  /**
   * Canonical ERG/LIT hub full-range IDs from `batching.arb.lithosdexV2.{poolNft,vaultNft,provisionToken}`,
   * falling back to [[LD2Deployment.hubIds]] when no config override points at a different settlement NFT.
   */
  def configuredHubIds(config: Configuration, network: NetworkType): Option[LD2Scripts.FullRangeIds] =
    configuredHubIds(config, network, LD2Deployment.settlementNft(network), LD2Deployment.hubIds(network))

  private[lithosdex] def configuredHubIds(config: Configuration,
                                          network: NetworkType,
                                          defaultSettlementNft: Option[ErgoId],
                                          defaultHubIds: Option[LD2Scripts.FullRangeIds]): Option[LD2Scripts.FullRangeIds] = {
    val overrideHub = config.getOptional[String]("batching.arb.lithosdexV2.poolNft").map(_.trim).filter(_.nonEmpty).map { poolId =>
      LD2Scripts.FullRangeIds(
        poolNft = ErgoId.create(poolId),
        vaultNft = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.vaultNft")),
        provisionToken = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.provisionToken")),
        tokenX = None,
        tokenY = LDHelpers.getTokenY(network)
      )
    }
    overrideHub.orElse {
      val overrideNft = config.getOptional[String]("batching.arb.lithosdexV2.settlementNft").map(_.trim).filter(_.nonEmpty)
      val foreignSettlement = overrideNft.exists(id => !defaultSettlementNft.exists(_.toString.equalsIgnoreCase(id)))
      if (foreignSettlement) None else defaultHubIds
    }
  }

  /** Both compiled protocol scripts and configured ERG/LIT hub IDs, for candidate flush and API execution. */
  def configuredHub(config: Configuration,
                    node: NodeContext): Option[(LD2Scripts.Compiled, LD2Scripts.FullRangeIds)] =
    for {
      compiled <- configuredScripts(config, node.getNetwork)
      hubIds   <- configuredHubIds(config, node.getNetwork)
    } yield (compiled, hubIds)
}
