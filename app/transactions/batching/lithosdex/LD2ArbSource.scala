package transactions.batching.lithosdex

import akka.actor.ActorRef
import com.github.benmanes.caffeine.cache.Caffeine
import configs.NodeContext
import lithosdex.LDHelpers
import lithosdex.v2.{LD2CandidateContext, LD2Orders, LD2Routes, LD2Scripts, LD2Settlement, LD2SettlementBuilder, LD2Swaps}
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
import transactions.batching.arb.{ArbPoolEntry, LithosDexV2ArbPool}
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalEntry, CapitalOrigin}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{Contract, InputUTXO, UTXO}

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
 * batches carrying the updated venue list and rollup `soldList`), skipping cleanly when there is
 * no actionable work or on stale state, input conflicts, or tight deadlines. A batch with orders
 * carries no arb, so a pair that opens outside the no-arb band gets an order-less arb batch first.
 */
final class LD2ArbSource private[lithosdex](node: NodeContext,
                                            walletRef: ActorRef,
                                            val scripts: LD2Scripts.Compiled,
                                            hubIds: Option[LD2Scripts.FullRangeIds],
                                            budget: CandidateBudget,
                                            minMinerReward: Long,
                                            val customerOrdersEnabled: Boolean = true,
                                            minFeeConversionNanoErg: Long = Parameters.MinFee,
                                            legacyVenues: Vector[(ErgoId, Byte)] = Vector.empty) {

  import LD2ArbSource._

  private val logger       = LoggerFactory.getLogger(getClass)
  private val parentProofs = new LD2ParentProofs(node.getNodeApi)
  private val isPreparing  = new AtomicBoolean(false)
  private val positionMints = Caffeine.newBuilder().maximumSize(1024L)
    .expireAfterWrite(5L, TimeUnit.MINUTES).build[String, java.lang.Boolean]()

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
                LD2SettlementBuilder.LegacyVenue.parse(in, kind).get
              }.toOption
            }

            val allVenues: Vector[LD2SettlementBuilder.Venue] = listable(singleton.params,
              (hubVenueOpt.toVector ++ fullRanges.map(_._1) ++ positions.map(_._1) ++ legacyList)
                .groupBy(_.idHex).values.map(_.head).toVector.sortBy(_.idHex))
                .take(MaxPreparedVenues)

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

            val confirmedOrders =
              if (!customerOrdersEnabled) Vector.empty
              else Try(nodeApi.unspentBoxesByErgoTree(scripts.order.ergoTreeHex,
                Paging(0, LD2OrderDiscovery.MaxScannedOrders), SortDirection.Desc,
                MempoolOptions(excludeMempoolSpent = true)).get)
                .map(_.take(LD2OrderDiscovery.MaxScannedOrders).flatMap(b => parseOrder(b.box, parentCtx)).toVector)
                .recover { case ex =>
                  logger.warn(s"V2 order discovery skipped: ${ex.getMessage}")
                  Vector.empty
                }.get

            val feeBoxes = LD2FeeCollection.confirmed(nodeApi, parentCtx, scripts.rollupFeeBox)
            require(nodeApi.info().get.bestFullHeaderId.contains(parent), "Candidate parent changed during preparation")

            PreparedSnapshot(
              parentHeaderId = parent,
              context = parentCtx,
              singleton = singleton,
              emissionBox = emissionBox,
              emissionConfig = emissionConfigBox,
              venues = allVenues,
              initProof = initProofOpt,
              orders = confirmedOrders,
              feeBoxes = feeBoxes,
              boxes = boxes.toMap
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

  /** Merge confirmed ERG-only `LD2_RollupFeeBox`es inside the remaining arb allowance. */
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
      Try(LD2FeeCollection.buildMerge(state.context, node.getNodeWallet, genesis, state.emissionConfig,
        scripts.rollupFeeBox, state.feeBoxes, basis ++ arb, remaining, until)).recover { case ex =>
        logger.warn(s"V2 fee merge omitted at height $height: ${ex.getMessage}")
        None
      }.get
    }
  }

  /**
   * Public-tier V2 pools for ordinary arb outside Lithos blocks. Inside Lithos blocks `ArbStage`
   * leaves V2 pools to the settlement chain because `LD2_PoolSwap` Op 0 refuses Lithos blocks.
   */
  def arbPools(parent: String, height: Int): Vector[ArbPoolEntry] =
    preparedSnapshot.filter(s => s.parentHeaderId == parent && s.context.getHeight + 1 == height).toVector.flatMap { state =>
      val v2Pools = state.venues.collect { case v: LD2SettlementBuilder.V2Venue => v.pool }
      def depth(pool: LD2Swaps.Pool): BigInt = {
        val at = pool.reserves
        at.realX + (at.virtualX + at.realX) * at.realY / (at.virtualY + at.realY)
      }
      val (hubs, positions) = v2Pools.partition(_.isFullRange)
      val deepest = positions.sortBy(p => (-depth(p), p.input.id.toString)).take(LD2Routes.MaxPools - hubs.size)
      (hubs ++ deepest).flatMap(pool => state.boxes.get(pool.input.id.toString).map { box =>
        ArbPoolEntry(LithosDexV2ArbPool(pool, state.emissionBox, state.singleton.input, height), box)
      })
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

      // Gather pending + confirmed orders whose named venues are all listed on their pair.
      val orderTreeSet = Set(scripts.order.ergoTreeHex)
      val pendingOrders =
        if (!customerOrdersEnabled) Vector.empty
        else observed.toVector.flatMap(_.snapshot).flatMap { pool =>
          LD2OrderDiscovery.pending(pool, orderTreeSet, until)(parseOrder(_, snapshot.context))
        }
      val confirmedOrders = snapshot.orders.iterator
        .filterNot(o => mempoolSpent(o.input.id.toString))
        .map(LD2OrderDiscovery.Prepared(_)).toVector
      val pendingIds = pendingOrders.iterator.map(_.order.input.id).toSet
      val allOrders = (pendingOrders ++ confirmedOrders.filterNot(p => pendingIds(p.order.input.id)))
        .filter { item =>
          val o = item.order
          !spentInputIds(o.input.id.toString) &&
          height < o.terms.expiryHeight &&
          o.terms.venues.forall(v => listedVenueIds(v.toString))
        }

      val ordersByPair = allOrders.groupBy(p => pairKey(p.order.canonicalPair))
      val feeBoxes = snapshot.feeBoxes.filterNot(b => spentInputIds(b.id.toString) || mempoolSpent(b.id.toString))

      // The rollup sells the currency further from ERG on each pair, so its tokens move toward ERG.
      // It may not buy back a token it sold earlier in the block, so pairs whose sale buys a token
      // run before the pairs that sell it: furthest from ERG first, then by order count.
      val distinctPairs = listedVenues.map(_.pair).groupBy(pairKey).values.map(_.head).toVector
      val hops          = hopsFromErg(distinctPairs)
      val allPairs = distinctPairs.sortBy { p =>
        (-saleLevel(p, hops), -ordersByPair.getOrElse(pairKey(p), Vector.empty).size, pairKey(p))
      }

      // Check whether any pair has orders, sellable token fee boxes, or profitable arbitrage.
      val initialEntries = listedVenues.map(_.entry)
      val initialById    = listedVenues.map(v => v.idHex -> v).toMap
      val probeState     = LD2SettlementBuilder.ChainState(snapshot.singleton, initialEntries, initialById, Vector.empty)

      val activePairs = allPairs.filter { pair =>
        val key = pairKey(pair)
        val hasOrders = ordersByPair.get(key).exists(_.nonEmpty)
        val hasSellableFees = pickRollupSale(feeBoxes, pair, probeState, standalone = true, hops)._1.nonEmpty
        val hasArb = LD2SettlementBuilder.planArbitrage(
          snapshot.singleton.params, probeState.entriesOnPair(pair._1, pair._2),
          probeState.liveOnPair(pair._1, pair._2), minSurplusX = minMinerReward
        ).nonEmpty
        hasOrders || hasSellableFees || hasArb
      }
      if (activePairs.isEmpty || !until.hasTimeLeft()) return None

      // Reserve one confirmed ERG-only producer input to authorize and fund dust across the chain.
      val batchCap     = math.min(MaxBatchesPerBlock, maxTransactions - 1)
      val reserveValue = Math.addExact(batchCap.toLong * MaxFeeBoxesPerBatch * Parameters.MinFee, 2L * UTXO.MIN_CHANGE)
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

        // Step 2: One-pair batches chained from `initState`, carrying `soldList` between batches.
        var chainState     = initState
        var batchesBuilt   = 0
        var availableFees  = feeBoxes

        // Sign `built`, charge it and the order ancestors it uses to the candidate budget, and advance
        // the chain from it. A batch that does not fit is skipped and the chain stays where it was.
        def commit(built: LD2SettlementBuilder.BuiltBatch,
                   usedOrders: Vector[LD2Orders.Order],
                   selected: Vector[LD2OrderDiscovery.Prepared],
                   key: String): Unit =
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
            chainState = chainState.advance(signed, scripts, built.updatedEntries, built.soldAfter).get
            funding = producerChangeOutputs(signed, producer)
            // A token the rollup bought here can sell on a pair nearer ERG later in the block.
            availableFees = availableFees.filterNot(b => claims(b.id.toString)) ++
              signed.getOutputsToSpend.asScala.iterator.map(InputUTXO(_))
                .filter(out => out.contract == scripts.rollupFeeBox && out.tokens.size == 1)
            batchesBuilt += 1
          }.failed.foreach(ex => logger.debug(s"V2 batch on pair $key skipped: ${ex.getMessage}"))

        def roomForBatch: Boolean =
          batchesBuilt < batchCap && accepted.size < maxTransactions && funding.nonEmpty && until.hasTimeLeft()

        val pairIter = activePairs.iterator
        while (pairIter.hasNext && roomForBatch) {
          val pair = pairIter.next()
          val key  = pairKey(pair)
          val pendingOrders = ordersByPair.getOrElse(key, Vector.empty).exists(p => !claims(p.order.input.id.toString))
          val pendingSale   = pickRollupSale(availableFees.filterNot(b => claims(b.id.toString)), pair, chainState,
            standalone = !pendingOrders, hops)._1.nonEmpty

          // 1. An order-less arb batch first. A batch with a residual carries no arb, so a pair that
          //    opens outside the band fills orders only once this batch has closed the gap. Ahead of
          //    orders any surplus is worth it; alone, it must pay at least the miner reward.
          val arbLegs = LD2SettlementBuilder.planArbitrage(
            chainState.singleton.params,
            chainState.entriesOnPair(pair._1, pair._2),
            chainState.liveOnPair(pair._1, pair._2),
            minSurplusX = if (pendingOrders || pendingSale) 1L else minMinerReward
          )
          arbLegs.filter(_ => roomForBatch).foreach { legs =>
            tryBuildPairBatch(child, chainState, guardData, pair, Vector.empty, Vector.empty, 0L, 0L,
              funding, wallet.p2pk, height, explicitArb = Some(legs))
              .foreach { case (built, _) => commit(built, Vector.empty, Vector.empty, key) }
          }

          // 2. The pair's orders and the rollup's sale, on the state the arb left. Every order on a
          //    side gets one rate, so large orders settle in a second batch after the small orders
          //    on their side. The rollup's sale goes with the first.
          val waiting = ordersByPair.getOrElse(key, Vector.empty).filterNot(p => claims(p.order.input.id.toString))
          val (firstGroup, secondGroup) = sizeGroups(waiting, chainState, pair)
          Seq(firstGroup -> true, secondGroup -> false).foreach { case (group, withSale) =>
            if (roomForBatch && (group.nonEmpty || withSale)) {
              val selectedOrders = selectFittingOrders(
                group.filterNot(p => claims(p.order.input.id.toString)).take(MaxOrdersPerBatch),
                carried, claims, maxTransactions - accepted.size, remainingBudget
              )
              val pairOrders     = selectedOrders.map(_.order)
              val missingAnc     = selectedOrders.flatMap(_.ancestors).distinct.filterNot(tx => carried(tx.id))
              val batchAllowance = remainingBudget.less(missingAnc.map(_.sizeBytes.toLong).sum, missingAnc.map(_.cost).sum)

              // Token fee boxes to sell on this pair (never ERG, respecting soldList).
              val (releasedFees, soldX, soldY) =
                if (!withSale) (Vector.empty[InputUTXO], 0L, 0L)
                else pickRollupSale(availableFees.filterNot(b => claims(b.id.toString)), pair, chainState,
                  pairOrders.isEmpty, hops)

              val hasWork = pairOrders.nonEmpty || soldX > 0L || soldY > 0L
              if (hasWork && batchAllowance.maxBytes > 0L && batchAllowance.maxCost > 0L) {
                tryBuildPairBatch(child, chainState, guardData, pair, pairOrders, releasedFees, soldX, soldY,
                  funding, wallet.p2pk, height, explicitArb = None)
                  .foreach { case (built, usedOrders) => commit(built, usedOrders, selectedOrders, key) }
              }
            }
          }
        }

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
          // A fee box output a later batch sold is no longer capital.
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
   * that causes the batch to fail, drop the failing order and retry (bounded by order count).
   */
  private def tryBuildPairBatch(child: LD2CandidateContext.Child,
                                chainState: LD2SettlementBuilder.ChainState,
                                guardData: LD2SettlementBuilder.GuardData,
                                pair: (Array[Byte], Array[Byte]),
                                orders: Vector[LD2Orders.Order],
                                releasedFees: Vector[InputUTXO],
                                soldX: Long,
                                soldY: Long,
                                funding: Seq[InputUTXO],
                                change: Address,
                                height: Int,
                                explicitArb: Option[Vector[LD2SettlementBuilder.PlannedLeg]])
  : Option[(LD2SettlementBuilder.BuiltBatch, Vector[LD2Orders.Order])] = {
    def attempt(currentOrders: Vector[LD2Orders.Order], fees: Vector[InputUTXO], sx: Long, sy: Long)
    : Try[LD2SettlementBuilder.BuiltBatch] =
      LD2SettlementBuilder.buildBatch(
        ctx = child.context,
        scripts = scripts,
        state = chainState,
        guardData = guardData,
        pair = pair,
        orders = currentOrders,
        releasedFeeBoxes = fees,
        soldX = sx,
        soldY = sy,
        producerFunding = funding,
        producerChange = change,
        height = height,
        explicitLegs = explicitArb,
        preHeader = Some(child.preHeader),
        fee = 0L
      )

    if (orders.isEmpty) {
      attempt(Vector.empty, releasedFees, soldX, soldY).toOption.map(_ -> Vector.empty)
    } else {
      attempt(orders, releasedFees, soldX, soldY).toOption.map(_ -> orders).orElse {
        // Retry without rollup sale if the rollup sale violated rollupSellDropBps, then prune tight orders.
        val withoutFees = if (soldX > 0L || soldY > 0L) attempt(orders, Vector.empty, 0L, 0L).toOption else None
        withoutFees.map(_ -> orders).orElse {
          orders.iterator.flatMap { single =>
            attempt(Vector(single), Vector.empty, 0L, 0L).toOption.map(_ -> Vector(single))
          }.take(1).toVector.headOption
        }
      }
    }
  }

  /**
   * Pick fee boxes holding the token the rollup sells on `pair`: the currency further from ERG, so
   * every sale moves toward ERG. Never ERG, never buying back a token in `state.sold`, one side per
   * batch, and none when both currencies are as far from ERG. With `standalone` (no customer
   * orders on this pair), the quoted proceeds must meet `minFeeConversionNanoErg` on ERG pairs.
   */
  private def pickRollupSale(feeBoxes: Vector[InputUTXO],
                             pair: (Array[Byte], Array[Byte]),
                             state: LD2SettlementBuilder.ChainState,
                             standalone: Boolean,
                             hops: Map[String, Int]): (Vector[InputUTXO], Long, Long) = {
    val (tokenX, tokenY) = pair
    val xIsErg = tokenX.sameElements(LD2Settlement.ErgId)
    val xHops  = hops.getOrElse(Hex.toHexString(tokenX), Int.MaxValue)
    val yHops  = hops.getOrElse(Hex.toHexString(tokenY), Int.MaxValue)
    val sellX  = xHops > yHops
    val bought = if (sellX) tokenY else tokenX

    if (xHops == yHops || state.wasSold(bought)) (Vector.empty, 0L, 0L)
    else {
      val sellId   = new ErgoId(if (sellX) tokenX else tokenY)
      val matching = feeBoxes.filter(_.tokens.exists(_.id == sellId)).take(MaxReleasedFeeBoxes)
      val total    = matching.flatMap(_.tokens).filter(_.id == sellId).map(t => BigInt(t.amount)).sum
      val bestOut  =
        if (matching.isEmpty || total <= 0 || !total.isValidLong) BigInt(0)
        else state.entriesOnPair(tokenX, tokenY).map(_.quote(total, sellX)).foldLeft(BigInt(0))(_ max _)
      val worthIt  = !standalone || !xIsErg || bestOut >= BigInt(math.max(1L, minFeeConversionNanoErg))
      if (bestOut <= 0 || !worthIt) (Vector.empty, 0L, 0L)
      else if (sellX) (matching, total.toLong, 0L)
      else (matching, 0L, total.toLong)
    }
  }

  /**
   * Split a pair's orders into two batches. Every order on a side gets one rate, so a small order
   * beside a large one on its side would pay part of the large one's price impact. Large orders
   * settle second unless their side has no small order. An order is large when the best single
   * venue quotes it more than [[LargeOrderImpactBps]] below a hundredth of it, scaled up.
   */
  private def sizeGroups(orders: Vector[LD2OrderDiscovery.Prepared],
                         state: LD2SettlementBuilder.ChainState,
                         pair: (Array[Byte], Array[Byte]))
  : (Vector[LD2OrderDiscovery.Prepared], Vector[LD2OrderDiscovery.Prepared]) = {
    val onPair = state.entriesOnPair(pair._1, pair._2)
    def best(amount: BigInt, sellsX: Boolean): BigInt =
      onPair.map(_.quote(amount, sellsX)).foldLeft(BigInt(0))(_ max _)
    def large(order: LD2Orders.Order): Boolean = {
      val amount = BigInt(order.terms.amountIn)
      val probe  = amount / ImpactProbeDivisor
      probe > 0 &&
        best(amount, order.sellsCanonicalX) * 10000 <
          best(probe, order.sellsCanonicalX) * ImpactProbeDivisor * (10000 - LargeOrderImpactBps)
    }
    val (largeOrders, smallOrders) = orders.partition(p => large(p.order))
    val sidesWithSmall = smallOrders.map(_.order.sellsCanonicalX).toSet
    val (later, alongside) = largeOrders.partition(p => sidesWithSmall(p.order.sellsCanonicalX))
    (smallOrders ++ alongside, later)
  }

  /** Hops from ERG to each listed currency, by hex ID; a currency with no path to ERG is absent. */
  private def hopsFromErg(pairs: Seq[(Array[Byte], Array[Byte])]): Map[String, Int] = {
    val links = pairs.flatMap { case (a, b) =>
      val (aHex, bHex) = (Hex.toHexString(a), Hex.toHexString(b))
      Seq(aHex -> bHex, bHex -> aHex)
    }.groupBy(_._1).map { case (from, edges) => from -> edges.map(_._2) }
    var reached  = Map(Hex.toHexString(LD2Settlement.ErgId) -> 0)
    var frontier = reached.keys.toVector
    var level    = 0
    while (frontier.nonEmpty) {
      level += 1
      frontier = frontier.flatMap(links.getOrElse(_, Seq.empty)).distinct.filterNot(reached.contains)
      reached ++= frontier.map(_ -> level)
    }
    reached
  }

  /** How far from ERG the currency the rollup sells on `pair` is; 0 when it sells neither. */
  private def saleLevel(pair: (Array[Byte], Array[Byte]), hops: Map[String, Int]): Int = {
    val xHops = hops.getOrElse(Hex.toHexString(pair._1), Int.MaxValue)
    val yHops = hops.getOrElse(Hex.toHexString(pair._2), Int.MaxValue)
    if (xHops == yHops) 0 else math.max(xHops, yHops)
  }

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
      .filter(out => out.contract == producer && out.registers.isEmpty && out.tokens.isEmpty)
      .toVector

  private def parseOrder(box: NodeBox, ctx: BlockchainContext): Option[LD2Orders.Order] =
    Try(box.toInputUTXO(ctx)).filter(_.id.toString == box.boxId)
      .flatMap(LD2Orders.parse(_, scripts)).toOption
      .filter(_.terms.expiryHeight > ctx.getHeight + 1)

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
            java.lang.Boolean.valueOf(LDDeployments.verifyV2FullRangeGenesis(api, ids, scripts).get)).booleanValue() &&
          LDDeployments.checkVault(api, ids.vaultNft.toString, scripts.fullRangePool(ids).vault.ergoTreeHex) ==
            LDDeployments.VaultCheck.Standing
        }.getOrElse(false)
      }
      .map { case (pool, _, box) => LD2SettlementBuilder.V2Venue(pool) -> box }
      .take(limit).toVector
  }

  /**
   * Drop V2 venues that would block their pair. A batch must leave every V2 pool it trades inside
   * the no-arb band of every listed V2 venue on the pair, at any depth. A venue outside the band of
   * the pair's deepest venue therefore stays listed only if an arb can close its gap; a dust pool
   * priced off market would otherwise fail every batch on the pair.
   */
  private def listable(params: LD2Settlement.Params,
                       venues: Vector[LD2SettlementBuilder.Venue]): Vector[LD2SettlementBuilder.Venue] =
    venues.groupBy(v => pairKey(v.pair)).values.flatMap { onPair =>
      val deepest = onPair.maxBy(v => (v.entry.curX, v.idHex))
      onPair.filter { venue =>
        !venue.isV2 || venue.idHex == deepest.idHex ||
        (!LD2Settlement.bandAbove(venue.entry, deepest.entry) && !LD2Settlement.bandAbove(deepest.entry, venue.entry)) ||
        LD2SettlementBuilder.planArbitrage(params, Seq(deepest.entry, venue.entry), Seq(deepest, venue), minSurplusX = 1L).nonEmpty
      }
    }.toVector.sortBy(_.idHex)

  /** Authenticate standing CL positions before listing them in settlement initialization. */
  private def discoverPositions(ctx: BlockchainContext,
                                limit: Int,
                                deadline: Deadline): Vector[(LD2SettlementBuilder.V2Venue, NodeBox)] = {
    if (limit <= 0) return Vector.empty
    val api       = node.getNodeApi
    val confirmed = MempoolOptions(excludeMempoolSpent = true)
    val seen      = scala.collection.mutable.HashSet.empty[String]
    api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, MaxScannedPositions),
      SortDirection.Desc, confirmed).toOption.toVector.flatten.iterator
      .take(MaxScannedPositions)
      .takeWhile(_ => deadline.hasTimeLeft())
      .flatMap { indexed =>
        val box = indexed.box
        LDDeployments.v2PositionIdentity(box, scripts).flatMap { id =>
          Try(box.toInputUTXO(ctx)).flatMap(LD2Swaps.position(_, scripts, ErgoId.create(id)))
            .toOption.map(pool => LD2SettlementBuilder.V2Venue(pool) -> box)
        }
      }.filter { case (v, _) => seen.add(v.idHex) }
      .take(MaxProvenanceChecks)
      .filter { case (v, _) =>
        deadline.hasTimeLeft() && Try {
          positionMints.get(v.idHex, key =>
            java.lang.Boolean.valueOf(LDDeployments.verifyV2PositionMint(api, key, scripts).get)).booleanValue()
        }.getOrElse(false)
      }.take(limit).toVector
  }

  private def pairKey(pair: (Array[Byte], Array[Byte])): String =
    Hex.toHexString(pair._1) + ":" + Hex.toHexString(pair._2)
}

object LD2ArbSource {

  /** Transaction kind tag for all settlement initialization and batch transactions. */
  final val SettlementKind = "lithosdex-v2-settlement"

  // An out-of-band pair can take three batches: its arb, its small orders and its large ones.
  private val MaxBatchesPerBlock  = 8
  private val MaxOrdersPerBatch   = 12
  private val MaxReleasedFeeBoxes = 8
  // A batch's fee box outputs hold one token each: the pair's two currencies and LIT.
  private val MaxFeeBoxesPerBatch = 3L
  private val LargeOrderImpactBps = 100L
  private val ImpactProbeDivisor  = 100
  // Genesis verdicts share the CL mint cache under this prefix.
  private val FullRangeKey        = "full-range:"
  private val MaxScannedPositions = 64
  private val MaxProvenanceChecks = 24
  private val MaxPreparedVenues   = 32

  private final case class PreparedSnapshot(parentHeaderId: String,
                                            context: BlockchainContext,
                                            singleton: LD2SettlementBuilder.Singleton,
                                            emissionBox: InputUTXO,
                                            emissionConfig: InputUTXO,
                                            venues: Vector[LD2SettlementBuilder.Venue],
                                            initProof: Option[Array[Byte]],
                                            orders: Vector[LD2Orders.Order],
                                            feeBoxes: Vector[InputUTXO],
                                            boxes: Map[String, NodeBox])

  /** Instantiate the settlement candidate source when `batching.arb.lithosdexV2.settlementNft` is set. */
  def configured(config: Configuration,
                 node: NodeContext,
                 wallet: ActorRef,
                 budget: CandidateBudget): Option[LD2ArbSource] =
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
        minFeeConversionNanoErg = config.getOptional[Long]("lithosdex-v2.fees.minConversionNanoErg").getOrElse(Parameters.MinFee)
      )
    }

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
