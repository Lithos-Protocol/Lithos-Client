package transactions.batching.lithosdex

import akka.actor.ActorRef
import com.github.benmanes.caffeine.cache.Caffeine
import configs.NodeContext
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2Contracts, LD2Orders, LD2Swaps}
import lithosdex.{LDHelpers, LDLiquidityPool}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{Address, BlockchainContext, NetworkType, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import state.synchronization.CompleteMempool
import stratum.CollateralData
import transactions.batching.Batcher
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalEntry, CapitalOrigin}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{Contract, InputUTXO, UTXO}

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * Opt-in protected candidate source for confirmed V2 ERG/LIT pools and an optional V1 venue.
 *
 * Node I/O and AVL+ proof fetching happen asynchronously in [[prepare]] on the arb worker;
 * candidate collection in [[build]] only reads the latest matching prepared snapshot and skips
 * cleanly on stale state, input conflicts with ordinary bundles, or tight deadlines.
 */
final class LD2ArbSource private[lithosdex](node: NodeContext,
                                            walletRef: ActorRef,
                                            hub: LD2Contracts.Hub,
                                            legacy: LDContracts,
                                            configNft: ErgoId,
                                            budget: CandidateBudget,
                                            minMinerReward: Long,
                                            val customerOrdersEnabled: Boolean = false,
                                            groupCl: Option[LD2Contracts.CL] = None,
                                            minFeeConversionNanoErg: Long = Parameters.MinFee) {

  import LD2ArbSource._

  private val logger        = LoggerFactory.getLogger(getClass)
  private val parentProofs  = new LD2ParentProofs(node.getNodeApi)
  private val isPreparing   = new AtomicBoolean(false)
  private lazy val orderScript = LD2Orders.contract(node.getNetwork, hub.tokenY)
  private lazy val clOrderScript = LD2Orders.contract(node.getNetwork, hub.tokenY, concentrated = true)
  private lazy val feeGuard = LD2Contracts.rollupFee(node.getNetwork, hub.settlementFamily)
  private val positionMints = Caffeine.newBuilder().maximumSize(1024L)
    .expireAfterWrite(5L, TimeUnit.MINUTES).build[String, java.lang.Boolean]()

  @volatile private var preparedSnapshot: Option[PreparedSnapshot] = None
  @volatile private var cachedBundle: Option[(String, String, Option[Long], CandidateBundle)] = None
  private var heldCustomerFunding: Option[(String, String, Seq[InputUTXO])] = None

  /**
   * Prepare confirmed pools, the optional V1 venue, and parent UTXO proofs on `worker`.
   *
   * At most one preparation runs at a time; both the Appkit context header ID and the node tip
   * after proof retrieval must match `parent` before the snapshot is published.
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
            require(matches.size == 1, s"Expected one confirmed ERG/LIT deployment box holding $tokenId")
            matches.head.box
          }

          Try(node.getClient.execute { parentCtx =>
            require(LD2CandidateContext.parentId(parentCtx) == parent, "Appkit loaded a different candidate parent")

            val decodedHub = Try {
              val hubBox = loadConfirmedSingleton(hub.poolNft)
              require(LDDeployments.verifyV2Hub(hubBox, hub), "V2 hub guard does not match the configured deployment")
              require(
                LDDeployments.checkVault(nodeApi, hub.vaultNft.toString, hub.feeVault.ergoTreeHex) == LDDeployments.VaultCheck.Standing,
                "V2 hub has no authenticated standing vault"
              )
              LD2Swaps.hub(hubBox.toInputUTXO(parentCtx), hub).get
            }
            decodedHub.failed.foreach(ex => logger.debug(s"V2 candidate hub unavailable at $parent: ${ex.getMessage}"))
            val legacyVenue = Try(loadConfirmedSingleton(legacy.poolNFT).toInputUTXO(parentCtx)).toOption
              .filter(_.contract == legacy.liquidityPool)

            val emissionConfigBox = loadConfirmedSingleton(configNft).toInputUTXO(parentCtx)
            val hubWithProof = decodedHub.toOption.filter { pool =>
              val proof = parentProofs.fetch(parent, Seq(pool.input.id.toString))
              proof.failed.foreach(ex => logger.debug(s"V2 candidate hub proof unavailable at $parent: ${ex.getMessage}"))
              proof.isSuccess
            }

            val deadline = 2.seconds.fromNow
            val positions = groupCl.toVector.flatMap(contracts =>
              discoverPositions(parentCtx, contracts, MaxPreparedGroupPools - hubWithProof.size, deadline))
            val customerPools = if (customerOrdersEnabled) {
              val proven = positions.iterator.takeWhile(_ => deadline.hasTimeLeft()).filter { pool =>
                val id = Seq(pool.input.id.toString)
                parentProofs.ready(parent, id).nonEmpty || parentProofs.fetch(parent, id).isSuccess
              }.toVector
              (hubWithProof.toVector ++ proven).map(pool => pool.input.tokens.head.id -> pool).toMap
            } else Map.empty[ErgoId, LD2Swaps.Pool]
            val groups = prepareGroups(parent, hubWithProof.toVector ++ positions, deadline)
            val orders = customerOrderScripts(customerPools).values.toVector.flatMap { script =>
              Try(nodeApi.unspentBoxesByErgoTree(script.ergoTreeHex, Paging(0, LD2OrderDiscovery.MaxScannedOrders),
                SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)).get)
                .map(_.take(LD2OrderDiscovery.MaxScannedOrders)
                  .flatMap(box => parseOrder(box.box, script, customerPools, parentCtx)))
                .recover { case ex =>
                  logger.warn(s"V2 customer order discovery skipped: ${ex.getMessage}")
                  Seq.empty
                }.get
            }
            val fees = LD2FeeCollection.confirmed(nodeApi, parentCtx, feeGuard, hub.tokenY)
            require(nodeApi.info().get.bestFullHeaderId.contains(parent), "Candidate parent changed during preparation")
            PreparedSnapshot(parent, parentCtx, hubWithProof, legacyVenue, emissionConfigBox, customerPools, orders,
              groups, decodedHub.toOption.toVector ++ positions, fees)
          }) match {
            case Success(snapshot) => preparedSnapshot = Some(snapshot)
            case Failure(ex)       => logger.warn(s"V2 arbitrage preparation skipped at $parent: ${ex.getMessage}")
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
   * Offer protected customer fills or one close bundle for `(parent, height, genesis)`.
   *
   * Ordinary DEX and arbitrage bundles take precedence. Any overlapping pool or funding input
   * makes that route unavailable, while independent prepared groups can still be used.
   */
  def build(parent: String,
            height: Int,
            genesis: CollateralData,
            basis: Seq[CandidateBundle],
            until: Deadline,
            maxTransactions: Int = 1,
            observation: Option[CompleteMempool.Observation] = None)
           (implicit ec: ExecutionContext): Option[CandidateBundle] = {
    val basisMembers = basis.iterator.flatMap(_.members.iterator).toVector
    val basisIds = basisMembers.iterator.map(_.id).toSet
    val spentInputIds = basisMembers.iterator.flatMap(_.inputIds).toSet + genesis.collateralId
    val observed = observation.filter(_.fresh).filter(_.snapshot.exists(_.anchor == parent))
    val orderRevision = if (customerOrdersEnabled) observed.map(_.revision) else None
    val mempoolSpent = observed.flatMap(_.snapshot).fold(Set.empty[String])(_.spent)
    def reusable(bundle: CandidateBundle): Boolean =
      bundle.members.size <= maxTransactions && bundle.packageParents.forall(basisIds) &&
        !bundle.members.exists(_.inputIds.exists(spentInputIds))

    for {
      snapshot <- preparedSnapshot.filter(state => state.parentHeaderId == parent && state.context.getHeight + 1 == height)
      usableHub = snapshot.hubPool.filter(pool =>
        pool.session.head < height && !spentInputIds(pool.input.id.toString))
      beaconBox  <- genesis.beaconOutput
      holdingBox <- genesis.holdingOutput
      if until.hasTimeLeft() && maxTransactions > 0
      bundle <- cachedBundle.collect {
        case (`parent`, cachedGenesisTxId, `orderRevision`, existingBundle)
            if cachedGenesisTxId == genesis.txId && reusable(existingBundle) =>
          existingBundle
      }.orElse {
        val scripts = customerOrderScripts(snapshot.customerPools)
        val pending = if (scripts.isEmpty) Vector.empty else observed.toVector.flatMap(_.snapshot).flatMap { pool =>
          LD2OrderDiscovery.pending(pool, scripts.keySet, until) { box =>
            parseOrder(box, scripts(box.ergoTree), snapshot.customerPools, snapshot.context)
          }
        }
        val confirmed = snapshot.orders.iterator.filterNot(order => mempoolSpent(order.input.id.toString))
          .map(order => LD2OrderDiscovery.Prepared(order)).toVector
        val pendingIds = pending.iterator.map(_.order.input.id).toSet
        val byPool = (pending ++ confirmed.filterNot(item => pendingIds(item.order.input.id)))
          .filterNot(item => spentInputIds(item.order.input.id.toString))
          .groupBy(_.order.target).toVector.flatMap { case (id, orders) =>
            val pool = snapshot.customerPools(id)
            val sorted = orders.sortBy(item => (-item.order.terms.bid, item.order.input.id.toString))
            if (pool.session.head < height && !spentInputIds(pool.input.id.toString)) Some(pool -> sorted)
            else None
          }.sortBy { case (pool, orders) => (-orders.head.order.terms.bid, pool.input.id.toString) }
        byPool.iterator.takeWhile(_ => until.hasTimeLeft()).flatMap { case (pool, orders) =>
          buildCustomers(snapshot, pool, orders, height, genesis, beaconBox, holdingBox,
            spentInputIds, mempoolSpent, basisIds, until, maxTransactions)
        }.take(1).toVector.headOption
          .map { bundle =>
            cachedBundle = Some((parent, genesis.txId, orderRevision, bundle))
            bundle
          }
      }.orElse {
        cachedBundle.collect {
          case (`parent`, cachedGenesisTxId, _, existingBundle)
              if cachedGenesisTxId == genesis.txId && reusable(existingBundle) &&
                !existingBundle.members.exists(_.kind == CustomerKind) => existingBundle
        }
      }.orElse {
        buildGroupedClose(snapshot, height, genesis, beaconBox, holdingBox, spentInputIds, until).map { group =>
          cachedBundle = Some((parent, genesis.txId, orderRevision, group))
          group
        }
      }.orElse {
        for {
          pool <- usableHub
          venue <- snapshot.legacyVenue.filterNot(input => spentInputIds(input.id.toString))
          close <- buildClose(snapshot, pool, venue, height, genesis, beaconBox, holdingBox, spentInputIds, until)
        } yield {
          cachedBundle = Some((parent, genesis.txId, orderRevision, close))
          close
        }
      }
    } yield bundle
  }

  private def customerOrderScripts(pools: Map[ErgoId, LD2Swaps.Pool]): Map[String, Contract] = {
    val hubScripts = if (pools.contains(hub.poolNft)) Vector(orderScript) else Vector.empty
    val scripts = if (pools.keysIterator.exists(_ != hub.poolNft)) hubScripts :+ clOrderScript else hubScripts
    scripts.map(script => script.ergoTreeHex -> script).toMap
  }

  private def parseOrder(box: NodeBox,
                         script: Contract,
                         pools: Map[ErgoId, LD2Swaps.Pool],
                         ctx: BlockchainContext): Option[LD2Orders.Order] =
    Try(box.toInputUTXO(ctx)).filter(_.id.toString == box.boxId)
      .flatMap(LD2Orders.parse(_, script, hub.tokenY)).toOption.filter { order =>
      pools.get(order.target).exists { pool =>
        val expected = if (order.target == hub.poolNft) orderScript else clOrderScript
        script == expected && order.guardHash.sameElements(pool.input.contract.hashedPropBytes)
      } && order.terms.expiryHeight > ctx.getHeight + 1
    }

  /** Authenticate standing CL positions before using them in protected customer and close routes. */
  private def discoverPositions(ctx: BlockchainContext,
                                contracts: LD2Contracts.CL,
                                limit: Int,
                                deadline: Deadline): Vector[LD2Swaps.Pool] = {
    val api = node.getNodeApi
    val confirmed = MempoolOptions(excludeMempoolSpent = true)
    val seen = scala.collection.mutable.HashSet.empty[String]
    api.unspentBoxesByErgoTree(contracts.pool.guard.ergoTreeHex, Paging(0, MaxScannedGroupBoxes),
      SortDirection.Desc, confirmed).toOption.toVector.flatten.iterator
      .take(MaxScannedGroupBoxes)
      .takeWhile(_ => deadline.hasTimeLeft())
      .flatMap { indexed =>
        val box = indexed.box
        LDDeployments.v2PositionIdentity(box, contracts).flatMap { id =>
          Try(box.toInputUTXO(ctx)).flatMap(LD2Swaps.position(_, contracts, ErgoId.create(id)))
            .toOption.filter(_.session.head <= ctx.getHeight)
        }
      }.filter(pool => seen.add(pool.input.tokens.head.id.toString))
      .take(MaxProvenanceChecks)
      .filter { pool =>
        deadline.hasTimeLeft() && Try {
          val id = pool.input.tokens.head.id.toString
          positionMints.get(id, key =>
            java.lang.Boolean.valueOf(LDDeployments.verifyV2PositionMint(api, key, contracts).get)).booleanValue()
        }.getOrElse(false)
      }.take(limit).toVector
  }

  /** Price alternative groups and prefetch individual parent proofs off the mining mailbox. */
  private def prepareGroups(parent: String,
                            all: Vector[LD2Swaps.Pool],
                            deadline: Deadline): Vector[Vector[LD2Arbitrage.GroupLot]] = {
    val ordered = all.sortBy { pool =>
      val reserves = pool.reserves
      val x = reserves.realX + reserves.virtualX
      val y = reserves.realY + reserves.virtualY
      (BigDecimal(y) / BigDecimal(x), pool.input.id.toString)
    }
    val alternatives = Vector(all.size, 10, 6, 4, 2).filter(n => n >= 2 && n <= all.size).distinct
      .flatMap { size =>
        val lower = size / 2
        val subset = if (size == all.size) all else ordered.take(lower) ++ ordered.takeRight(size - lower)
        LD2GroupPlanner.choose(subset, minMinerReward, deadline).headOption
      }
    val proofById = scala.collection.mutable.Map.empty[String, Option[Array[Byte]]]
    alternatives.flatMap { route =>
      val ready = route.flatMap { lot =>
        val id = lot.position.input.id.toString
        val proof = proofById.getOrElseUpdate(id, parentProofs.ready(parent, Seq(id)).orElse {
          if (deadline.hasTimeLeft()) parentProofs.fetch(parent, Seq(id)).toOption else None
        })
        proof.map(bytes => lot.copy(genesis = Some(LD2Swaps.GenesisProof(bytes, 0, 1, 2))))
      }
      if (ready.size == route.size) Some(ready) else None
    }
  }

  /** Try prepared groups in order, skipping those that conflict or exceed the current budget. */
  private def buildGroupedClose(snapshot: PreparedSnapshot,
                                height: Int,
                                genesis: CollateralData,
                                beacon: InputUTXO,
                                holding: InputUTXO,
                                spentInputIds: Set[String],
                                until: Deadline)
                               (implicit ec: ExecutionContext): Option[CandidateBundle] = {
    val candidates = snapshot.groups.filter(_.forall { lot =>
      lot.position.session.head < height && !spentInputIds(lot.position.input.id.toString)
    })
    if (candidates.isEmpty || !until.hasTimeLeft()) None
    else Try {
      val wallet = node.getNodeWallet
      val child = LD2CandidateContext.child(snapshot.context, height, Address.create(genesis.lenderAddress).getPublicKeyGE)
      val data = Seq(beacon, snapshot.emissionConfig, holding)
      val engineFunding = EngineFunding(walletRef, math.max(1L, until.timeLeft.toMillis).milliseconds, ec)
      val allocation = engineFunding.reserveCoveringConfirmed(2L * Parameters.MinFee + UTXO.MIN_CHANGE,
        Some(wallet.contract.ergoTreeHex))
      try {
        require(!allocation.inputs.exists(box => spentInputIds(box.id.toString)), "Candidate spends the producer input")
        val tx = candidates.iterator.takeWhile(_ => until.hasTimeLeft()).flatMap { lots =>
          LD2Arbitrage.buildGroup(child.context, child.preHeader, height, lots, data, allocation.inputs,
            wallet.contract, wallet.p2pk)
            .map(unsigned => Batcher.withNodeMinimums(child.context, wallet.sign(unsigned)))
            .map { signed =>
              val tx = CandidateTx.signed(signed, LD2CandidateArbitrage.Kind)
              CandidateBundle(Vector(tx), capital = CapitalOrigin.rollupFees(signed, feeGuard, snapshot.emissionConfig))
            }.toOption.filter { bundle =>
              val tx = bundle.members.head
              until.hasTimeLeft() && tx.sizeBytes <= budget.maxBytes && tx.cost <= budget.maxCost
            }
        }.take(1).toVector.headOption

        tx.filter(_ => until.hasTimeLeft()).map { accepted =>
          allocation.holdForCandidate(until.timeLeft)
          accepted
        }
      } finally {
        allocation.release()
      }
    }.recover { case ex =>
      logger.warn(s"V2 group omitted at height $height: ${ex.getMessage}")
      None
    }.get
  }

  /** Fit a single protected V1 close once ordinary trades and customer orders have been considered. */
  private def buildClose(snapshot: PreparedSnapshot,
                         hubPool: LD2Swaps.Pool,
                         venue: InputUTXO,
                         height: Int,
                         genesis: CollateralData,
                         beaconBox: InputUTXO,
                         holdingBox: InputUTXO,
                         spentInputIds: Set[String],
                         until: Deadline)
                        (implicit ec: ExecutionContext): Option[CandidateBundle] =
    Try {
      val producerWallet = node.getNodeWallet
      val dataInputs     = Seq(beaconBox, snapshot.emissionConfig, holdingBox)
      val genesisProof   = LD2CandidateArbitrage
        .proveOpening(snapshot.parentHeaderId, Vector(hubPool), parentProofs, beacon = 0, config = 1, holding = 2)
        .get
        .head

      val legacyPool = LDLiquidityPool(venue)

      // Compare both directions using the venue's parent midpoint to mark LIT proceeds in nanoERG.
      val profitableLots = Iterator(true, false).flatMap { soldLit =>
        val hubReserves = hubPool.reserves
        val maxLot =
          if (soldLit) math.min(hubReserves.realY - 1L, legacyPool.reservesY)
          else math.min(hubReserves.realX - 1L, legacyPool.reservesX)
        (1 to 20).iterator.takeWhile(_ => until.hasTimeLeft()).map(maxLot >> _).filter(_ > 0L).flatMap { quantity =>
          val venueQuote = legacyPool.simSwap(quantity, ergIn = !soldLit)
          if (!venueQuote.isExecutable) None
          else hubReserves.swapFor(quantity, xIn = soldLit, feeNum = hubPool.policy(1), externalFeeBps = 0L)
            .map { base =>
              val surplus = venueQuote.amountOut - base.amountIn
              val share = BigInt(surplus) * (LDHelpers.FEE_DENOM - hubPool.rebateBps) / LDHelpers.FEE_DENOM
              val netNanoErg = if (soldLit) share
                else share * legacyPool.reservesX / legacyPool.reservesY - Parameters.MinFee
              (quantity, soldLit, netNanoErg)
            }
        }
      }
        .filter(_._3 >= minMinerReward)
        .toVector
        .sortBy { case (quantity, soldLit, reward) => (-reward, quantity, !soldLit) }

      profitableLots.headOption.filter(_ => until.hasTimeLeft()).flatMap { case (quantity, soldLit, _) =>
        val lenderPubKey  = Address.create(genesis.lenderAddress).getPublicKeyGE
        val childCtx      = LD2CandidateContext.child(snapshot.context, height, lenderPubKey)
        val fundingWindow = math.max(1L, until.timeLeft.toMillis).milliseconds
        val walletFunding = EngineFunding(walletRef, fundingWindow, ec)

        // Reserve a confirmed input at the exact producer script to satisfy on-chain co-spend authorization.
        val allocation = walletFunding.reserveCoveringConfirmed(
          Parameters.MinFee + UTXO.MIN_CHANGE,
          Some(producerWallet.contract.ergoTreeHex)
        )
        try {
          require(
            !allocation.inputs.exists(box => spentInputIds(box.id.toString)),
            "The candidate already spends the producer input"
          )

          val selectedLot = Vector(LD2Arbitrage.Lot(hubPool, quantity, Some(genesisProof)))
          val fittedBundle = LD2CandidateArbitrage.fit(selectedLot, until, until, budget,
            rollupFee = Some(feeGuard -> snapshot.emissionConfig)) { lots =>
            val builtClose = LD2Arbitrage.build(
              ctx = childCtx.context,
              preHeader = childCtx.preHeader,
              height = height,
              venue = venue,
              deployment = legacy,
              lots = lots,
              soldLit = soldLit,
              data = dataInputs,
              funding = allocation.inputs,
              producer = producerWallet.contract,
              change = producerWallet.p2pk
            ).get
            Batcher.withNodeMinimums(childCtx.context, producerWallet.sign(builtClose.tx))
          }

          fittedBundle.filter(_ => until.hasTimeLeft()).map { readyBundle =>
            allocation.holdForCandidate(until.timeLeft)
            readyBundle
          }
        } finally {
          allocation.release()
        }
      }
    }.recover { case ex =>
      logger.warn(s"V2 arbitrage omitted at height $height: ${ex.getMessage}")
      None
    }.get

  /**
   * Open for the highest executable bid on one position, then fill follow-ons against its parent proof.
   * Carry each order's ancestry immediately before its first dependent fill. Each prefix ending
   * in a fill settles independently. The producer's change authorizes and funds continuations.
   */
  private def buildCustomers(snapshot: PreparedSnapshot,
                             parentPool: LD2Swaps.Pool,
                             available: Vector[LD2OrderDiscovery.Prepared],
                             height: Int,
                             genesis: CollateralData,
                             beacon: InputUTXO,
                             holding: InputUTXO,
                             spentInputIds: Set[String],
                             mempoolSpent: Set[String],
                             basisIds: Set[String],
                             until: Deadline,
                             maxTransactions: Int)
                            (implicit ec: ExecutionContext): Option[CandidateBundle] = {
    if (!until.hasTimeLeft()) None
    else Try {
      val wallet = node.getNodeWallet
      val producer = wallet.contract
      val context = LD2CandidateContext.upcoming(snapshot.context, Address.create(genesis.lenderAddress).getPublicKeyGE)
      require(context.getHeight == height, "Candidate parent height changed")
      val proofBytes = parentProofs.ready(snapshot.parentHeaderId, Seq(parentPool.input.id.toString)).get
      val proof = LD2Swaps.GenesisProof(proofBytes, beaconIndex = 0, configIndex = 1, holdingIndex = 2)
      val walletFunding = EngineFunding(walletRef, math.max(1L, until.timeLeft.toMillis).milliseconds, ec)
      val fillLimit = math.min(MaxCustomerTransactions, maxTransactions)
      val reserveValue = fillLimit.toLong * Parameters.MinFee + UTXO.MIN_CHANGE
      def canSpend(input: InputUTXO): Boolean =
        !spentInputIds(input.id.toString) && !mempoolSpent(input.id.toString)
      // A same-parent refresh can replace a candidate without claiming a fresh wallet box.
      val held = heldCustomerFunding.collect {
        case (parent, genesisId, boxes) if parent == snapshot.parentHeaderId && genesisId == genesis.txId &&
          boxes.forall(canSpend) && boxes.map(_.value).sum >= reserveValue => boxes
      }
      val allocation = if (held.isDefined) None
        else Some(walletFunding.reserveCoveringConfirmed(reserveValue, Some(producer.ergoTreeHex)))

      try {
        val producerInputs = held.getOrElse(allocation.get.inputs)
        require(producerInputs.forall(canSpend), "Candidate or mempool spends the producer input")
        var remaining = available
        var funding = producerInputs
        var pool = parentPool
        var remainingBudget = budget
        var accepted = Vector.empty[CandidateTx]
        var receipts = Vector.empty[CapitalEntry]
        var selectedFills = 0
        var carried = basisIds
        var packageParents = Set.empty[String]
        var claims = spentInputIds

        while (selectedFills < fillLimit && accepted.size < maxTransactions && funding.nonEmpty &&
          remaining.nonEmpty && until.hasTimeLeft()) {
          val opening = selectedFills == 0
          val eligible = if (opening) remaining
            else remaining.filter(item => !item.order.terms.openerOnly && item.order.terms.bid <= pool.session(2))
          val batches = eligible.take(MaxOpeningChoices).iterator.flatMap { first =>
            // In the opening transaction the first order must retain priority over its counterpart.
            val peers = eligible.iterator.dropWhile(_ != first).drop(1)
              .filter(peer => !peer.order.terms.openerOnly && peer.order.terms.sellsErg != first.order.terms.sellsErg)
              .take(MaxCounterpartChoices).map(peer => Vector(first, peer))
            peers ++ Iterator.single(Vector(first))
          }
          val built = batches.takeWhile(_ => until.hasTimeLeft()).flatMap { batch =>
            val orders = batch.map(_.order)
            val ancestors = batch.flatMap(_.ancestors).distinct
            val missing = ancestors.filterNot(tx => carried(tx.id))
            val ancestorInputs = missing.flatMap(_.inputIds)
            val fillInputs = (pool.input +: (orders.map(_.input) ++ funding)).map(_.id.toString).toSet
            val ancestorBytes = missing.map(_.sizeBytes.toLong).sum
            val ancestorCost = missing.map(_.cost).sum
            val fits = accepted.size + missing.size < maxTransactions &&
              ancestorBytes < remainingBudget.maxBytes && ancestorCost < remainingBudget.maxCost &&
              ancestorInputs.distinct.size == ancestorInputs.size &&
              !ancestorInputs.exists(id => claims(id) || fillInputs(id)) &&
              !orders.exists(order => claims(order.input.id.toString))
            val fillBudget = remainingBudget.less(ancestorBytes, ancestorCost)
            val openingProof = if (opening) Some(proof) else None
            val continuation = if (opening) None else Some(parentPool -> proofBytes)
            val dataInputs = if (opening) Seq(beacon, snapshot.emissionConfig, holding) else Seq(parentPool.input)
            if (!fits) None
            else LD2Orders.fill(context, pool, orders, producer, wallet.p2pk, funding, openingProof, continuation, dataInputs)
              .map(unsigned => Batcher.withNodeMinimums(context, wallet.sign(unsigned)))
              .map { signed =>
                val tx = CandidateTx.signed(signed, CustomerKind)
                (orders, signed, tx, ancestors, missing)
              }.toOption.filter { case (_, _, tx, _, _) =>
                until.hasTimeLeft() && tx.sizeBytes <= fillBudget.maxBytes && tx.cost <= fillBudget.maxCost
              }
          }.take(1).toVector.headOption

          built match {
            case Some((orders, signed, tx, ancestors, missing)) =>
              accepted = accepted ++ missing :+ tx
              receipts ++= CapitalOrigin.rollupFees(signed, feeGuard, snapshot.emissionConfig)
              selectedFills += 1
              carried ++= missing.map(_.id)
              packageParents ++= ancestors.iterator.map(_.id).filter(basisIds)
              claims ++= missing.flatMap(_.inputIds) ++ tx.inputIds
              remainingBudget = remainingBudget.less(tx.sizeBytes.toLong + missing.map(_.sizeBytes.toLong).sum,
                tx.cost + missing.map(_.cost).sum)
              val filled = orders.map(_.input.id).toSet
              remaining = remaining.filterNot(item => filled(item.order.input.id))
              val outputs = signed.getOutputsToSpend.asScala
              val successor = InputUTXO(outputs.head)
              pool = if (parentPool.input.tokens.head.id == hub.poolNft) LD2Swaps.hub(successor, hub).get
                else LD2Swaps.position(successor, groupCl.get, parentPool.input.tokens.head.id).get
              funding = outputs.iterator.drop(1).map(InputUTXO(_))
                .filter(out => out.contract == producer && out.registers.isEmpty).toVector
            case None =>
              remaining = Vector.empty
          }
        }

        if (accepted.isEmpty || !until.hasTimeLeft()) None
        else {
          allocation.foreach { selected =>
            selected.holdForCandidate(until.timeLeft)
            heldCustomerFunding = Some((snapshot.parentHeaderId, genesis.txId, producerInputs))
          }
          val interactions = accepted.filter(_.kind == CandidateTx.MempoolAncestor).map(tx => ChainFromMempool(tx.id)) ++
            packageParents.toVector.sorted.map(ChainFromPackage)
          Some(CandidateBundle(accepted, interactions, receipts))
        }
      } finally {
        allocation.foreach(_.release())
      }
    }.recover { case ex =>
      logger.warn(s"V2 customer orders omitted at height $height: ${ex.getMessage}")
      None
    }.get
  }

  /** Settle aged or newly minted fee receipts within the remaining arb allowance. */
  def buildFees(parent: String,
                height: Int,
                genesis: CollateralData,
                basis: Seq[CandidateBundle],
                arb: Seq[CandidateBundle],
                slots: Int,
                until: Deadline): Option[CandidateBundle] = {
    if (slots <= 0 || !until.hasTimeLeft()) None
    else preparedSnapshot.filter(state => state.parentHeaderId == parent && state.context.getHeight + 1 == height).flatMap { state =>
      val members = arb.flatMap(_.members)
      val remaining = budget.less(members.map(_.sizeBytes.toLong).sum, members.map(_.cost).sum)
      Try(LD2FeeCollection.build(state.context, node.getNodeWallet, genesis, state.emissionConfig, feeGuard,
        hub.tokenY, state.feeBoxes, state.legacyVenue, state.publicPools, basis ++ arb, remaining,
        minFeeConversionNanoErg, until)).recover { case ex =>
        logger.warn(s"V2 fee collection omitted at height $height: ${ex.getMessage}")
        None
      }.get
    }
  }
}

object LD2ArbSource {

  final val CustomerKind = "lithosdex-v2-customer"

  private val MaxCustomerTransactions = 4
  private val MaxOpeningChoices = 4
  private val MaxCounterpartChoices = 3
  private val MaxScannedGroupBoxes = 64
  private val MaxProvenanceChecks = 24
  private val MaxPreparedGroupPools = 16

  private final case class PreparedSnapshot(parentHeaderId: String,
                                            context: BlockchainContext,
                                            hubPool: Option[LD2Swaps.Pool],
                                            legacyVenue: Option[InputUTXO],
                                            emissionConfig: InputUTXO,
                                            customerPools: Map[ErgoId, LD2Swaps.Pool],
                                            orders: Vector[LD2Orders.Order],
                                            groups: Vector[Vector[LD2Arbitrage.GroupLot]],
                                            publicPools: Vector[LD2Swaps.Pool],
                                            feeBoxes: Vector[InputUTXO])

  /** Instantiate the protected candidate source when `batching.arb.lithosdexV2` IDs are configured. */
  def configured(config: Configuration,
                 node: NodeContext,
                 wallet: ActorRef,
                 budget: CandidateBudget): Option[LD2ArbSource] =
    configuredHub(config, node).map { hubContracts =>
      val network = node.getNetwork
      val protection = hubContracts.settlementFamily
      new LD2ArbSource(
        node = node,
        walletRef = wallet,
        hub = hubContracts,
        legacy = legacyVenue(network),
        configNft = protection.configNft,
        budget = budget,
        minMinerReward = 2L * Parameters.MinFee,
        customerOrdersEnabled = config.getOptional[Boolean]("lithosdex-v2.customerOrders.candidate.enabled").contains(true),
        groupCl = Some(new LD2Contracts.CL(hubContracts.tokenY, network, Some(protection))),
        minFeeConversionNanoErg = config.getOptional[Long]("lithosdex-v2.fees.minConversionNanoErg").getOrElse(Parameters.MinFee)
      )
    }

  /** Compile the canonical V2 hub contract set from `batching.arb.lithosdexV2.{poolNft,vaultNft,provisionToken}`. */
  def configuredHub(config: Configuration, node: NodeContext): Option[LD2Contracts.Hub] =
    configuredDeployment(config).map { deployment =>
      val network = node.getNetwork
      new LD2Contracts.Hub(
        poolNft = deployment.poolNft,
        vaultNft = deployment.vaultNft,
        provisionToken = deployment.provisionToken,
        tokenY = LDHelpers.getTokenY(network),
        network = network,
        protection = Some(configuredProtection(config, network))
      )
    }

  private def configuredDeployment(config: Configuration): Option[LD2Contracts.HubDeployment] =
    config.getOptional[String]("batching.arb.lithosdexV2.poolNft").map { poolId =>
      LD2Contracts.HubDeployment(ErgoId.create(poolId),
        ErgoId.create(config.get[String]("batching.arb.lithosdexV2.vaultNft")),
        ErgoId.create(config.get[String]("batching.arb.lithosdexV2.provisionToken")))
    }

  /** The API, mint builder and candidate source must compile the same approved family. */
  def configuredProtection(config: Configuration, network: NetworkType): LD2Contracts.ProtectedConfig =
    LD2Contracts.networkProtection(network, configuredDeployment(config).toVector)
      .copy(cowHoldingFeeTenthsBps = config.getOptional[Long]("lithosdex-v2.fees.cowHoldingFeeTenthsBps")
        .getOrElse(LD2Contracts.DefaultCowHoldingFeeTenthsBps))

  private def legacyVenue(network: NetworkType): LDContracts =
    LDContracts(
      LDHelpers.getPoolNFT(network),
      LDHelpers.getVaultNFT(network),
      LDHelpers.getProvToken(network),
      network
    )
}
