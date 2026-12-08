package transactions.batching.lithosdex

import akka.actor.ActorRef
import com.github.benmanes.caffeine.cache.Caffeine
import configs.NodeContext
import lithosdex.LDHelpers
import lithosdex.v2.{LD2BuyLits, LD2CandidateContext, LD2FeeAuctions, LD2Orders, LD2PublicGate, LD2Routes, LD2Scripts, LD2Settlement, LD2SettlementBuilder, LD2Streams, LD2Swaps}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{Address, BlockchainContext, NetworkType, Parameters}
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
import work.lithos.mutations.{Contract, InputUTXO, UTXO}

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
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
                                            useTrueProp: Boolean = false) {

  import LD2ArbSource._

  private val logger       = LoggerFactory.getLogger(getClass)
  private val parentProofs = new LD2ParentProofs(node.getNodeApi)
  private val isPreparing  = new AtomicBoolean(false)
  private val positionMints = Caffeine.newBuilder().maximumSize(1024L)
    .expireAfterWrite(5L, TimeUnit.MINUTES).build[String, java.lang.Boolean]()
  private val cachedArbIndex = new AtomicReference[Option[ArbIndex]](None)

  @volatile private var preparedSnapshot: Option[PreparedSnapshot] = None
  private var cachedBundle: Option[(String, String, Option[Long], CandidateBundle)] = None
  private var heldFunding: Option[(String, String, Seq[InputUTXO])] = None

  /**
   * Prepare confirmed singleton, emission boxes, authenticated venues, combined parent-UTXO proof,
   * confirmed orders and confirmed fee boxes on `worker`.
   */
  def prepare(parent: String)(implicit worker: ExecutionContext): Future[Unit] = {
    val alreadyPrepared = preparedSnapshot.exists(_.parentHeaderId == parent)
    if (parent.nonEmpty && !alreadyPrepared && isPreparing.compareAndSet(false, true)) {
      Future {
        try {
          val nodeApi = node.getNodeApi

          def loadConfirmedSingleton(tokenId: ErgoId): NodeBox = {
            val matches = nodeApi
              .unspentBoxesByTokenId(tokenId.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly)
              .get
            require(matches.size == 1, s"Expected one confirmed box holding $tokenId")
            matches.head.box
          }

          Try(node.getClient.execute { parentCtx =>
            require(LD2CandidateContext.parentId(parentCtx) == parent, "Appkit loaded a different candidate parent")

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
                  LDDeployments.checkVault(nodeApi, ids.vaultNft.toString, poolScripts.vault.ergoTreeHex) == LDDeployments.VaultCheck.Standing,
                  "V2 hub has no authenticated standing vault"
                )
                val pool = LD2Swaps.fullRange(box.toInputUTXO(parentCtx), scripts).get
                boxes += box.boxId -> box
                LD2SettlementBuilder.V2Venue(pool)
              }.recover { case ex =>
                logger.debug(s"V2 hub unavailable at $parent: ${ex.getMessage}")
                null
              }.toOption.filter(_ != null)
            }

            val fullRanges = discoverFullRanges(parentCtx, hubIds.map(_.poolNft), MaxPreparedVenues - hubVenueOpt.size, deadline)
            fullRanges.foreach { case (_, box) => boxes += box.boxId -> box }
            val positions = discoverPositions(parentCtx, MaxPreparedVenues - hubVenueOpt.size - fullRanges.size, deadline)
            positions.foreach { case (v, box) => boxes += box.boxId -> box }

            val legacyList = legacyVenues.flatMap { case (nft, kind) =>
              Try {
                val box = loadConfirmedSingleton(nft)
                val in  = box.toInputUTXO(parentCtx)
                require(kind >= 2 && kind < singleton.venueTypes.size &&
                  in.contract.hashedPropBytes.sameElements(singleton.venueTypes(kind)),
                  s"Legacy venue $nft script does not match singleton R6($kind)")
                val venue = LD2SettlementBuilder.LegacyVenue.parse(in, kind).get
                boxes += box.boxId -> box
                venue
              }.toOption
            }

            // The V1 ERG/LIT hub, listed as kind 4 while liquidity moves to V2, when the singleton's
            // venue types name its script.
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
              loaded.failed.foreach(ex => logger.debug(s"V1 hub unlisted at $parent: ${ex.getMessage}"))
              loaded.toOption
            }

            // The ERG/LIT hubs and full-range pools come first, so neither positions nor ErgoDEX
            // pools can push them out of the venue cap: LIT fees and LD2_BuyLit boxes price on them.
            val prioritized = (hubVenueOpt.toVector ++ v1Hub.toVector ++ fullRanges.map(_._1) ++ positions.map(_._1) ++ legacyList)
              .foldLeft(Vector.empty[LD2SettlementBuilder.Venue]) { (kept, v) => if (kept.exists(_.idHex == v.idHex)) kept else kept :+ v }
            val allVenues: Vector[LD2SettlementBuilder.Venue] =
              listable(singleton.params, prioritized).take(MaxPreparedVenues).sortBy(_.idHex)

            val publicGate = LD2PublicGate.load(nodeApi, parentCtx, emissionBox, singleton.input,
              scripts.protocol.gate.ergoTreeHex).toOption

            val initProofOpt =
              if (allVenues.isEmpty) None
              else {
                val ids = allVenues.map(_.input.id.toString)
                val fetched = parentProofs.ready(parent, ids)
                  .map(Success(_))
                  .getOrElse(parentProofs.fetch(parent, ids))
                fetched.failed.foreach(ex => logger.debug(s"V2 init proof unavailable at $parent: ${ex.getMessage}"))
                fetched.toOption
              }

            // Orders and streams, each capped on its own so neither crowds out the other.
            def confirmedFills(tree: String, kind: String): Vector[LD2Orders.Fill] =
              if (!customerOrdersEnabled) Vector.empty
              else Try(nodeApi.unspentBoxesByErgoTree(tree,
                Paging(0, LD2OrderDiscovery.MaxScannedOrders), SortDirection.Desc,
                MempoolOptions(excludeMempoolSpent = true)).get)
                .map(_.take(LD2OrderDiscovery.MaxScannedOrders).flatMap(b => parseFill(b.box, parentCtx)).toVector)
                .recover { case ex =>
                  logger.warn(s"V2 $kind discovery skipped: ${ex.getMessage}")
                  Vector.empty
                }.get
            val confirmedOrders = confirmedFills(scripts.order.ergoTreeHex, "order") ++
              confirmedFills(scripts.streamOrder.ergoTreeHex, "stream")

            // Oldest first, so boxes that missed a block settle before newer ones.
            val buyLits = Try(nodeApi.unspentBoxesByErgoTree(scripts.buyLit.ergoTreeHex, Paging(0, MaxScannedBuyLits),
              SortDirection.Asc, MempoolOptions(excludeMempoolSpent = true)).get)
              .map(_.flatMap(b => Try(b.box.toInputUTXO(parentCtx)).flatMap(LD2BuyLits.parse(_, scripts)).toOption).toVector)
              .recover { case ex =>
                logger.warn(s"V2 LD2_BuyLit discovery skipped: ${ex.getMessage}")
                Vector.empty
              }.get

            val feeBoxes = LD2FeeCollection.confirmed(nodeApi, parentCtx, scripts.rollupFeeBox)
            val auctions = LD2FeeCollection.confirmed(nodeApi, parentCtx, scripts.feeAuction)
            val (externalBase, resalePools) = prepareExternalSources(parentCtx, auctions)
            require(nodeApi.info().get.bestFullHeaderId.contains(parent), "Candidate parent changed during preparation")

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
              buyLits = buyLits,
              feeBoxes = feeBoxes,
              auctions = auctions,
              boxes = boxes.toMap,
              externalBase = externalBase,
              resalePools = resalePools
            )
          }) match {
            case Success(snapshot) => preparedSnapshot = Some(snapshot)
            case Failure(ex)       => logger.warn(s"V2 settlement preparation skipped at $parent: ${ex.getMessage}")
          }
        } finally {
          isPreparing.set(false)
        }
      }
    } else {
      Future.successful(())
    }
  }

  /**
   * Build the block's settlement chain (initialization + one-pair batches) if actionable work
   * exists: customer orders, rollup fee-box token sales, or profitable cross-venue arbitrage.
   */
  def build(parent: String,
            height: Int,
            genesis: CollateralData,
            basis: Seq[CandidateBundle],
            until: Deadline,
            maxTransactions: Int = 8,
            observation: Option[CompleteMempool.Observation] = None)
           (implicit ec: ExecutionContext): Vector[CandidateBundle] = {
    val basisMembers  = basis.iterator.flatMap(_.members.iterator).toVector
    val basisIds      = basisMembers.iterator.map(_.id).toSet
    val spentInputIds = basisMembers.iterator.flatMap(_.inputIds).toSet + genesis.collateralId
    val observed      = observation.filter(_.fresh).filter(_.snapshot.exists(_.anchor == parent))
    val orderRevision = if (customerOrdersEnabled) observed.map(_.revision) else None
    val mempoolSpent  = observed.flatMap(_.snapshot).fold(Set.empty[String])(_.spent)

    def reusable(bundle: CandidateBundle): Boolean =
      bundle.members.size <= maxTransactions &&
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
        case (`parent`, cachedGenesisId, `orderRevision`, bundle)
            if cachedGenesisId == genesis.txId && reusable(bundle) => Vector(bundle)
      }.getOrElse {
        val built = buildSettlementChain(
          snapshot = snapshot,
          initProof = initProof,
          height = height,
          genesis = genesis,
          guardData = LD2SettlementBuilder.GuardData(snapshot.emissionBox, beaconBox, snapshot.emissionConfig, holdingBox),
          spentInputIds = spentInputIds,
          mempoolSpent = mempoolSpent,
          basisIds = basisIds,
          observed = observed,
          maxTransactions = maxTransactions,
          until = until
        )
        built.foreach(b => cachedBundle = Some((parent, genesis.txId, orderRevision, b)))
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
                until: Deadline): Option[CandidateBundle] = {
    if (slots <= 0 || !until.hasTimeLeft()) None
    else preparedSnapshot.filter(s => s.parentHeaderId == parent && s.context.getHeight + 1 == height).flatMap { state =>
      val members   = arb.flatMap(_.members)
      val remaining = budget.less(members.map(_.sizeBytes.toLong).sum, members.map(_.cost).sum)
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
          scripts, state.auctions, state.resalePools, profitTo, basis ++ arb ++ merge.toSeq,
          slots - usedAfterMerge, afterMerge, until)).recover { case ex =>
          logger.warn(s"V2 auction resale omitted at height $height: ${ex.getMessage}")
          None
        }.get
      val usedAfterResales = usedAfterMerge + resales.fold(0)(_.members.size)
      val afterResales = resales.fold(afterMerge)(r => afterMerge.less(r.members.map(_.sizeBytes.toLong).sum, r.members.map(_.cost).sum))
      val sweep = if (slots - usedAfterResales <= 0) None
        else Try(LD2FeeCollection.buildFloorSweep(state.context, node.getNodeWallet, genesis, state.emissionConfig,
          scripts, state.auctions, basis ++ arb ++ merge.toSeq ++ resales.toSeq, afterResales, until)).recover { case ex =>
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
          onPair.sortBy(p => (-positionDepth(p), p.input.id.toString)).take(cap)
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
                                   until: Deadline)
                                  (implicit ec: ExecutionContext): Option[CandidateBundle] =
    Try {
      val wallet   = node.getNodeWallet
      val producer = wallet.contract
      val lenderPk = Address.create(genesis.lenderAddress).getPublicKeyGE
      val child    = LD2CandidateContext.child(snapshot.context, height, lenderPk)

      val listedVenues = snapshot.venues.filterNot(v => spentInputIds(v.input.id.toString))
      if (listedVenues.isEmpty) return None
      val listedVenueIds = listedVenues.map(_.idHex).toSet

      // Gather pending + confirmed orders and streams due at this height whose named venues are all
      // listed on their pair.
      val orderTreeSet = Set(scripts.order.ergoTreeHex, scripts.streamOrder.ergoTreeHex)
      val pendingOrders =
        if (!customerOrdersEnabled) Vector.empty
        else observed.toVector.flatMap(_.snapshot).flatMap { pool =>
          LD2OrderDiscovery.pending(pool, orderTreeSet, until)(parseFill(_, snapshot.context))
        }
      val confirmedOrders = snapshot.orders.iterator
        .filterNot(o => mempoolSpent(o.input.id.toString))
        .map(LD2OrderDiscovery.Prepared(_)).toVector
      val pendingIds = pendingOrders.iterator.map(_.order.input.id).toSet
      val allOrders = (pendingOrders ++ confirmedOrders.filterNot(p => pendingIds(p.order.input.id)))
        .filter { item =>
          val o = item.order
          !spentInputIds(o.input.id.toString) &&
          o.fillableAt(height) &&
          o.settles(snapshot.singleton.params, listedVenues.map(_.entry)) &&
          o.terms.venues.forall(v => listedVenueIds(v.toString))
        }

      val ordersByPair = allOrders.groupBy(p => pairKey(p.order.canonicalPair))
      val params = snapshot.singleton.params

      // Pairs with the most waiting orders first.
      val distinctPairs = listedVenues.map(_.pair).groupBy(pairKey).values.map(_.head).toVector
      val allPairs = distinctPairs.sortBy(p => (-ordersByPair.getOrElse(pairKey(p), Vector.empty).size, pairKey(p)))

      // Check whether any pair has orders or an arb worth a batch of its own.
      val initialEntries = listedVenues.map(_.entry)
      val initialById    = listedVenues.map(v => v.idHex -> v).toMap
      val probeState     = LD2SettlementBuilder.ChainState(snapshot.singleton, initialEntries, initialById, Vector.empty)

      val ergLitKey = pairKey((LD2Settlement.ErgId, scripts.protocol.litId.getBytes))
      val confirmedBuyLits = snapshot.buyLits.filterNot { b =>
        spentInputIds(b.input.id.toString) || mempoolSpent(b.input.id.toString)
      }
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
            minProfitNanoErg = minMinerReward, deadline = until)
          found.foreach(probedExternal.put(key, _))
          found.isDefined
        })
      }
      if (activePairs.isEmpty || !until.hasTimeLeft()) return None

      // Reserve one confirmed ERG-only producer input to authorize and fund dust across the chain.
      val batchCap     = math.max(1, math.min(maxBatchesPerBlock, maxTransactions - 1))
      val reserveValue = Math.addExact(batchCap.toLong * ProducerReservePerBatch * Parameters.MinFee, 2L * UTXO.MIN_CHANGE)
      def canSpend(in: InputUTXO): Boolean =
        !spentInputIds(in.id.toString) && !mempoolSpent(in.id.toString) && in.tokens.isEmpty

      val held = heldFunding.collect {
        case (p, gId, boxes) if p == snapshot.parentHeaderId && gId == genesis.txId &&
          boxes.forall(canSpend) && boxes.map(_.value).sum >= reserveValue => boxes
      }
      val allocation =
        if (held.isDefined) None
        else Some(EngineFunding(walletRef, math.max(1L, until.timeLeft.toMillis).milliseconds, ec)
          .reserveCoveringConfirmed(reserveValue, Some(producer.ergoTreeHex)))

      try {
        val producerInputs = held.getOrElse(allocation.get.inputs)
        require(producerInputs.forall(canSpend), "Candidate or mempool spends the producer input")

        var remainingBudget = budget
        var accepted        = Vector.empty[CandidateTx]
        var receipts        = Vector.empty[CapitalEntry]
        var carried         = basisIds
        var packageParents  = Set.empty[String]
        var claims          = spentInputIds
        var funding         = producerInputs
        // LD2_BuyLit boxes this block's batches make, which its ERG/LIT batch can settle.
        var madeBuyLits     = Vector.empty[LD2BuyLits.BuyLitBox]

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
            val signedInit = Batcher.withNodeMinimums(child.context, wallet.sign(initBuilt._1))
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

        // Step 2: One-pair batches chained from `initState`, carrying the direction list between batches.
        var chainState     = initState
        var batchesBuilt   = 0
        val touchedPairs   = scala.collection.mutable.HashSet.empty[String]

        // Sign `built`, charge it and the order ancestors it uses to the candidate budget, and advance
        // the chain from it. A batch that does not fit is skipped and the chain stays where it was.
        def commit(built: LD2SettlementBuilder.BuiltBatch,
                   usedOrders: Vector[LD2Orders.Fill],
                   selected: Vector[LD2OrderDiscovery.Prepared],
                   key: String): Boolean =
          Try {
            val signed = Batcher.withNodeMinimums(child.context, wallet.sign(built.tx))
            val member = CandidateTx.signed(signed, SettlementKind)
            val usedAnc = selected.filter(p => usedOrders.exists(_.input.id == p.order.input.id))
              .flatMap(_.ancestors).distinct
            val missingUsedAnc = usedAnc.filterNot(tx => carried(tx.id))
            val totalBytes = member.sizeBytes.toLong + missingUsedAnc.map(_.sizeBytes.toLong).sum
            val totalCost  = member.cost + missingUsedAnc.map(_.cost).sum
            require(
              until.hasTimeLeft() &&
              accepted.size + missingUsedAnc.size + 1 <= maxTransactions &&
              totalBytes <= remainingBudget.maxBytes &&
              totalCost <= remainingBudget.maxCost,
              "Batch exceeds remaining candidate budget"
            )
            accepted = accepted ++ missingUsedAnc :+ member
            receipts ++= CapitalOrigin.rollupFees(signed, scripts.rollupFeeBox, snapshot.emissionConfig)
            carried ++= missingUsedAnc.map(_.id)
            packageParents ++= usedAnc.iterator.map(_.id).filter(basisIds)
            claims ++= missingUsedAnc.flatMap(_.inputIds) ++ member.inputIds
            remainingBudget = remainingBudget.less(totalBytes, totalCost)
            chainState = chainState.advance(signed, scripts, built.updatedEntries, built.directionsAfter).get
            funding = producerChangeOutputs(signed, producer)
            madeBuyLits ++= signed.getOutputsToSpend.asScala.iterator.map(InputUTXO(_))
              .filter(_.contract.ergoTreeHex == scripts.buyLit.ergoTreeHex)
              .flatMap(LD2BuyLits.parse(_, scripts).toOption)
            touchedPairs += key
            batchesBuilt += 1
          } match {
            case Success(_) => true
            case Failure(ex) =>
              logger.debug(s"V2 batch on pair $key skipped: ${ex.getMessage}")
              false
          }

        def roomForBatch: Boolean =
          batchesBuilt < batchCap && accepted.size < maxTransactions && funding.nonEmpty && until.hasTimeLeft()

        def waitingOn(key: String): Vector[LD2OrderDiscovery.Prepared] =
          ordersByPair.getOrElse(key, Vector.empty).filterNot(p => claims(p.order.input.id.toString))

        // 1. Order-less arb batches first. A batch with a residual carries no arb, so a pair that
        //    opens outside the band fills orders only once its arb batch has closed the gap. Ahead
        //    of orders any surplus is worth it; alone, it must pay at least the miner reward and any
        //    fee auction the producer funds.
        activePairs.foreach { pair =>
          val key = pairKey(pair)
          worthyArb(chainState, pair, pendingOrders = waitingOn(key).nonEmpty).filter(_ => roomForBatch).foreach { legs =>
            tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, funding, wallet.p2pk, height,
              explicitArb = Some(legs), requiredDirection = None)
              .foreach { case (built, _, _) => commit(built, Vector.empty, Vector.empty, key) }
          }
        }

        // 2. Each pair's orders on the state the arb left, grouped by the block's net direction so
        //    no second batch reverses the first: the direction lock would refuse it. ERG/LIT goes
        //    last, so the LD2_BuyLit boxes the other pairs' batches make join its first batch with
        //    the confirmed ones. Only that batch takes them: a later one selling ERG for LIT after
        //    one that sold LIT would reverse the block's direction.
        def orderBatches(pair: (Array[Byte], Array[Byte]), offeredBuyLits: Vector[LD2BuyLits.BuyLitBox]): Unit = {
          val key       = pairKey(pair)
          val onPairNow = chainState.entriesOnPair(pair._1, pair._2)
          val grouping  = netDirectionGroups(waitingOn(key), params, onPairNow)
          val priced    = LD2Settlement.litPrice(params, chainState.entries, scripts.protocol.litId.getBytes).isDefined
          var buyLits   = if (priced) offeredBuyLits.filterNot(b => claims(b.input.id.toString)).take(MaxBuyLitsPerBatch)
                          else Vector.empty
          var pairHandled = false
          Seq(grouping.first, grouping.second).foreach { group =>
            if (roomForBatch && (group.nonEmpty || buyLits.nonEmpty)) {
              val fitting = selectFittingOrders(
                group.filterNot(p => claims(p.order.input.id.toString)).take(MaxOrdersPerBatch),
                carried, claims, maxTransactions - accepted.size, remainingBudget
              )
              // Truncation by budget or the order cap may drop orders on the net side; trim the
              // opposing side until the batch nets the block's way again.
              val selectedOrders = grouping.direction.fold(fitting)(dir => trimToDirection(fitting, dir, grouping.refs))
              val pairOrders     = selectedOrders.map(_.order)
              val missingAnc     = selectedOrders.flatMap(_.ancestors).distinct.filterNot(tx => carried(tx.id))
              val batchAllowance = remainingBudget.less(missingAnc.map(_.sizeBytes.toLong).sum, missingAnc.map(_.cost).sum)

              if ((pairOrders.nonEmpty || buyLits.nonEmpty) && batchAllowance.maxBytes > 0L && batchAllowance.maxCost > 0L) {
                val extOpt =
                  if (extSnapshot.isEmpty || !until.hasTimeLeft()) None
                  else LD2ExternalOrders.best(child.context, scripts, chainState, pair, pairOrders, buyLits,
                    extSnapshot, claims ++ mempoolSpent, height, producer,
                    requiredDirection = grouping.direction, minProfitNanoErg = 1L, deadline = until).map(_.order)
                val builtOpt =
                  extOpt.flatMap(ext => tryBuildPairBatch(child, chainState, guardData, pair, pairOrders, funding,
                    wallet.p2pk, height, explicitArb = None, requiredDirection = grouping.direction,
                    buyLits = buyLits, external = Some(ext)))
                    .orElse(tryBuildPairBatch(child, chainState, guardData, pair, pairOrders, funding, wallet.p2pk,
                      height, explicitArb = None, requiredDirection = grouping.direction, buyLits = buyLits))
                builtOpt.foreach { case (built, usedOrders, _) =>
                  if (commit(built, usedOrders, selectedOrders, key)) pairHandled = true
                }
              }
              buyLits = Vector.empty
            }
          }
          // Standalone external order batch (e.g. fee auction, SigmaFi, Machina, SigmaUSD, ErgoDEX CL, or V1 LIT/X)
          // when no customer batch ran on this pair or another profitable external opportunity remains.
          if (roomForBatch && !pairHandled && extCandidateKeys(key)) {
            val allClaims = claims ++ mempoolSpent
            val cached =
              if (buyLits.isEmpty && !touchedPairs(key))
                probedExternal.get(key).filter(_.spentBoxIds.forall(id => !allClaims(id)))
              else None
            cached.orElse(
              LD2ExternalOrders.best(child.context, scripts, chainState, pair, Vector.empty, buyLits,
                extSnapshot, allClaims, height, producer,
                requiredDirection = None, minProfitNanoErg = minMinerReward, deadline = until)
            ).foreach { candidate =>
              tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, funding, wallet.p2pk, height,
                explicitArb = None, requiredDirection = None, buyLits = buyLits, external = Some(candidate.order))
                .foreach { case (built, _, _) => commit(built, Vector.empty, Vector.empty, key) }
            }
          }
        }

        val (ergLitPairs, otherPairs) = activePairs.partition(pair => pairKey(pair) == ergLitKey)
        otherPairs.foreach(pair => if (roomForBatch) orderBatches(pair, Vector.empty))
        // ERG/LIT may have had no work of its own until another pair's batch made an LD2_BuyLit box.
        val ergLitPair = ergLitPairs.headOption.orElse(
          if (madeBuyLits.isEmpty) None else distinctPairs.find(pair => pairKey(pair) == ergLitKey))
        ergLitPair.foreach(pair => if (roomForBatch) orderBatches(pair, confirmedBuyLits ++ madeBuyLits))

        if (batchesBuilt == 0 || !until.hasTimeLeft()) {
          None
        } else {
          allocation.foreach { alloc =>
            alloc.holdForCandidate(until.timeLeft)
            heldFunding = Some((snapshot.parentHeaderId, genesis.txId, producerInputs))
          }
          val interactions =
            accepted.filter(_.kind == CandidateTx.MempoolAncestor).map(tx => ChainFromMempool(tx.id)) ++
            packageParents.toVector.sorted.map(ChainFromPackage)
          Some(CandidateBundle(accepted, interactions, receipts.filterNot(r => claims(r.outputId))))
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
   * other way and strand the block's second batch.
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
                                external: Option[LD2SettlementBuilder.ExternalOrder] = None)
  : Option[(LD2SettlementBuilder.BuiltBatch, Vector[LD2Orders.Fill], Vector[LD2BuyLits.BuyLitBox])] = {
    def attempt(currentOrders: Vector[LD2Orders.Fill],
                currentBuyLits: Vector[LD2BuyLits.BuyLitBox]): Option[LD2SettlementBuilder.BuiltBatch] =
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
        external = external
      ).toOption.filter(built => requiredDirection.forall(dir => !built.plan.routed || built.plan.sellsX == dir))

    // With LD2_BuyLit boxes first; a batch they tip against the block's direction goes without them.
    def withOrders(currentOrders: Vector[LD2Orders.Fill]) =
      (if (buyLits.isEmpty) None else attempt(currentOrders, buyLits).map(b => (b, currentOrders, buyLits)))
        .orElse(if (currentOrders.isEmpty && external.isEmpty) None
          else attempt(currentOrders, Vector.empty).map(b => (b, currentOrders, Vector.empty)))

    if (orders.isEmpty && buyLits.isEmpty && external.isEmpty)
      attempt(Vector.empty, Vector.empty).map(b => (b, Vector.empty, Vector.empty))
    else withOrders(orders).orElse {
      orders.iterator.flatMap(single => withOrders(Vector(single))).take(1).toVector.headOption
    }
  }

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
    var chosen       = Vector.empty[LD2OrderDiscovery.Prepared]
    var seenAncIds   = carried
    var claimedIns   = claims
    var usedAncSlots = 0
    var usedBytes    = 0L
    var usedCost     = 0L

    candidates.foreach { item =>
      val orderId = item.order.input.id.toString
      val missing = item.ancestors.filterNot(tx => seenAncIds(tx.id))
      val ancIns  = missing.flatMap(_.inputIds)
      val addBytes = missing.map(_.sizeBytes.toLong).sum
      val addCost  = missing.map(_.cost).sum
      val fits = !claimedIns(orderId) &&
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
    val indexOpt = externalSources.poolTracker.flatMap(_.latest).flatMap { tracked =>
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

  /** An order or a stream, live past the next block, whose settlement payout the node accepts. */
  private def parseFill(box: NodeBox, ctx: BlockchainContext): Option[LD2Orders.Fill] =
    Try(box.toInputUTXO(ctx)).filter(_.id.toString == box.boxId).toOption.flatMap { in =>
      val parsed: Try[LD2Orders.Fill] =
        if (in.contract == scripts.streamOrder) LD2Streams.parse(in, scripts) else LD2Orders.parse(in, scripts)
      parsed.toOption.filter(f => f.terms.expiryHeight > ctx.getHeight + 1 && settledPayoutFits(ctx, f))
    }

  /**
   * Authenticate genesis-proven full-range pools other than the hub, such as LIT/X, with standing
   * vaults, before listing them in settlement initialization.
   */
  private def discoverFullRanges(ctx: BlockchainContext,
                                 hubNft: Option[ErgoId],
                                 limit: Int,
                                 deadline: Deadline): Vector[(LD2SettlementBuilder.V2Venue, NodeBox)] = {
    if (limit <= 0) return Vector.empty
    val api  = node.getNodeApi
    val seen = scala.collection.mutable.HashSet.empty[String]
    api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, MaxScannedPositions),
      SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)).toOption.toVector.flatten.iterator
      .take(MaxScannedPositions)
      .takeWhile(_ => deadline.hasTimeLeft())
      .flatMap { indexed =>
        val box = indexed.box
        Try(box.toInputUTXO(ctx)).flatMap(LD2Swaps.fullRange(_, scripts)).toOption
          .filterNot(pool => hubNft.contains(pool.id))
          .flatMap(pool => pool.fullRangeIds.map(ids => (pool, ids, box)))
      }
      .filter { case (pool, _, _) => seen.add(pool.id.toString) }
      .take(MaxProvenanceChecks)
      .filter { case (_, ids, box) =>
        deadline.hasTimeLeft() && Try {
          LDDeployments.verifyV2FullRange(box, scripts, ids) &&
          positionMints.get(FullRangeKey + ids.poolNft, _ =>
            java.lang.Boolean.valueOf(LDDeployments.verifyV2FullRangeCreation(api, ids, scripts).get)).booleanValue() &&
          LDDeployments.checkVault(api, ids.vaultNft.toString, scripts.fullRangePool(ids).vault.ergoTreeHex) ==
            LDDeployments.VaultCheck.Standing
        }.getOrElse(false)
      }
      .map { case (pool, _, box) => LD2SettlementBuilder.V2Venue(pool) -> box }
      .take(limit).toVector
  }

  /**
   * Drop V2 venues that would block their pair. A batch must leave every V2 pool it trades inside
   * the no-arb band of every listed in-range venue on the pair, at any depth. A venue outside the
   * band of the pair's deepest in-range venue therefore stays listed only if an arb can close its
   * gap; a dust pool priced off market would otherwise fail every batch on the pair. A venue out
   * of range, such as a one-sided range order, never binds the check and always stays, and so does
   * every venue of a pair with none in range. The input order, and so the venue cap's priority, is
   * kept.
   */
  private def listable(params: LD2Settlement.Params,
                       venues: Vector[LD2SettlementBuilder.Venue]): Vector[LD2SettlementBuilder.Venue] = {
    val deepestByPair = venues.groupBy(v => pairKey(v.pair)).flatMap { case (key, onPair) =>
      onPair.filter(_.entry.inRange).sortBy(v => (-v.entry.curX, v.idHex)).headOption.map(key -> _)
    }
    venues.filter { venue =>
      deepestByPair.get(pairKey(venue.pair)).forall { deepest =>
        !venue.isV2 || !venue.entry.inRange || venue.idHex == deepest.idHex ||
        (!LD2Settlement.bandAbove(venue.entry, deepest.entry) && !LD2Settlement.bandAbove(deepest.entry, venue.entry)) ||
        LD2SettlementBuilder.planArbitrage(params, Seq(deepest.entry, venue.entry), Seq(deepest, venue), minSurplusX = 1L).nonEmpty
      }
    }
  }

  /**
   * Authenticate standing CL positions before listing them in settlement initialization. Every
   * position shares one guard, so the scan covers all pairs; at most [[MaxPositionsPerPair]] of
   * each pair are kept, the deepest first, so no pair's positions crowd out another's.
   */
  private def discoverPositions(ctx: BlockchainContext,
                                limit: Int,
                                deadline: Deadline): Vector[(LD2SettlementBuilder.V2Venue, NodeBox)] = {
    if (limit <= 0) return Vector.empty
    val api       = node.getNodeApi
    val confirmed = MempoolOptions(excludeMempoolSpent = true)
    val seen      = scala.collection.mutable.HashSet.empty[String]
    val scanned = api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, MaxScannedPositions),
      SortDirection.Desc, confirmed).toOption.toVector.flatten.iterator
      .take(MaxScannedPositions)
      .takeWhile(_ => deadline.hasTimeLeft())
      .flatMap { indexed =>
        val box = indexed.box
        LDDeployments.v2PositionIdentity(box, scripts).flatMap { id =>
          Try(box.toInputUTXO(ctx)).flatMap(LD2Swaps.position(_, scripts, ErgoId.create(id)))
            .toOption.map(pool => LD2SettlementBuilder.V2Venue(pool) -> box)
        }
      }.filter { case (v, _) => seen.add(v.idHex) }.toVector
    val perPair = scanned.groupBy { case (v, _) => pairKey(v.pair) }.values.toVector.flatMap { onPair =>
      onPair.sortBy { case (v, _) => (-positionDepth(v.pool), v.idHex) }.take(MaxPositionsPerPair)
    }
    perPair.sortBy { case (v, _) => (-positionDepth(v.pool), v.idHex) }.iterator
      .take(MaxProvenanceChecks)
      .filter { case (v, _) =>
        deadline.hasTimeLeft() && Try {
          positionMints.get(v.idHex, key =>
            java.lang.Boolean.valueOf(LDDeployments.verifyV2PositionMint(api, key, scripts).get)).booleanValue()
        }.getOrElse(false)
      }.take(limit).toVector
  }

  /** A position's real X plus its real Y at its own shifted price, in X. */
  private def positionDepth(pool: LD2Swaps.Pool): BigInt = {
    val at = pool.reserves
    BigInt(at.realX) + (at.virtualX + at.realX) * at.realY / (at.virtualY + at.realY).max(BigInt(1))
  }

  private def pairKey(pair: (Array[Byte], Array[Byte])): String = LD2ArbSource.pairKey(pair)
}

object LD2ArbSource {

  /** Transaction kind tag for all settlement initialization and batch transactions. */
  final val SettlementKind = "lithosdex-v2-settlement"

  /** Settlement batches per block when the config does not say: a pair takes at most three. */
  final val DefaultMaxBatchesPerBlock = 16
  /** Whether the V1 ERG/LIT hub is listed as kind 4 by default when the singleton names its script. */
  final val DefaultListV1Hub = true

  /** True when `order`'s payout box satisfies the node's box-size and minimum-value-per-byte rules. */
  private[lithosdex] def payoutMeetsMinimum(ctx: BlockchainContext,
                                            order: LD2Orders.Order,
                                            publicFill: Boolean): Boolean =
    Try(boxFits(ctx, order.payoutBox(probeOut(order), publicFill))).getOrElse(false)

  /** True when a fill's settlement payout at its minimum, and every carry output, meet the node's rules. */
  private[lithosdex] def settledPayoutFits(ctx: BlockchainContext, fill: LD2Orders.Fill): Boolean =
    Try(boxFits(ctx, fill.settledPayout(probeOut(fill))) &&
      fill.carryOutputs(ctx.getHeight + 1).forall(boxFits(ctx, _))).getOrElse(false)

  private def probeOut(fill: LD2Orders.Fill): Long =
    if (fill.terms.tokenOut.isDefined) math.max(1L, fill.terms.minOut) else fill.terms.minOut

  private def boxFits(ctx: BlockchainContext, box: UTXO): Boolean = {
    val bytes = utils.BoxMinimum.bytes(ctx, box)
    bytes <= utils.BoxMinimum.MaxBoxBytes &&
      box.value >= Math.multiplyExact(bytes.toLong, utils.BoxMinimum.perByte(ctx))
  }
  private val MaxOrdersPerBatch   = 12
  // A batch's rollup outputs: one ERG-only fee box and an auction for each of the pair's tokens.
  private val ProducerReservePerBatch = 3L
  private[lithosdex] val LargeOrderImpactBps = 100L
  private[lithosdex] val ImpactProbeDivisor  = 100
  // Genesis verdicts share the CL mint cache under this prefix.
  private val FullRangeKey        = "full-range:"
  private val MaxScannedPositions = 128
  private val MaxPositionsPerPair = 8
  private val MaxProvenanceChecks = 24
  private val MaxPreparedVenues   = 32
  // LD2_BuyLit boxes scanned per block and settled in one batch, each one input and part of a payout.
  private val MaxScannedBuyLits   = 64
  private val MaxBuyLitsPerBatch  = 8

  private[lithosdex] def pairKey(pair: (Array[Byte], Array[Byte])): String =
    Hex.toHexString(pair._1) + ":" + Hex.toHexString(pair._2)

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
                                            buyLits: Vector[LD2BuyLits.BuyLitBox],
                                            feeBoxes: Vector[InputUTXO],
                                            auctions: Vector[InputUTXO],
                                            boxes: Map[String, NodeBox],
                                            externalBase: LD2ExternalOrders.Snapshot = LD2ExternalOrders.Snapshot(),
                                            resalePools: Vector[(ArbPool, NodeBox)] = Vector.empty)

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
   * ErgoDEX pools the settlement lists beside the V2 venues, from
   * `lithosdex-v2.settlement.legacyVenues`: entries `"<pool NFT hex>:<kind>"`, kind 2 for an
   * ERG/token pool and 3 for a token/token pool. Malformed entries are skipped.
   */
  def configuredLegacyVenues(config: Configuration): Vector[(ErgoId, Byte)] =
    config.getOptional[Seq[String]]("lithosdex-v2.settlement.legacyVenues").getOrElse(Seq.empty).flatMap { raw =>
      raw.split(":") match {
        case Array(nft, kind) =>
          Try((ErgoId.create(nft.trim), kind.trim.toByte)).toOption
            .filter { case (_, k) => k == LD2Settlement.KindErgoDexN2T || k == LD2Settlement.KindErgoDexT2T }
        case _ => None
      }
    }.toVector

  /** Compile the shared [[LD2Scripts.Compiled]] set when `batching.arb.lithosdexV2.settlementNft` is configured. */
  def configuredScripts(config: Configuration, network: NetworkType): Option[LD2Scripts.Compiled] =
    config.getOptional[String]("batching.arb.lithosdexV2.settlementNft")
      .map(_.trim).filter(_.nonEmpty)
      .map(nft => LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, ErgoId.create(nft))))

  /** Configured canonical ERG/LIT hub full-range IDs when `poolNft`, `vaultNft`, and `provisionToken` are set. */
  def configuredHubIds(config: Configuration, network: NetworkType): Option[LD2Scripts.FullRangeIds] =
    config.getOptional[String]("batching.arb.lithosdexV2.poolNft").map(_.trim).filter(_.nonEmpty).map { poolId =>
      LD2Scripts.FullRangeIds(
        poolNft = ErgoId.create(poolId),
        vaultNft = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.vaultNft")),
        provisionToken = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.provisionToken")),
        tokenX = None,
        tokenY = LDHelpers.getTokenY(network)
      )
    }

  /** Both compiled protocol scripts and configured ERG/LIT hub IDs, for candidate flush and API execution. */
  def configuredHub(config: Configuration,
                    node: NodeContext): Option[(LD2Scripts.Compiled, LD2Scripts.FullRangeIds)] =
    for {
      compiled <- configuredScripts(config, node.getNetwork)
      hubIds   <- configuredHubIds(config, node.getNetwork)
    } yield (compiled, hubIds)
}
