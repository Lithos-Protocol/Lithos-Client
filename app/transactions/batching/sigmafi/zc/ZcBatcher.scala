package transactions.batching.sigmafi.zc

import akka.actor.ActorRef
import configs.{ArbConfig, BatchingConfig, CandidateConfig, CandidateSourceConfig, LithosDexBatchingConfig, NodeContext,
  SigmaFiBatchingConfig}
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import play.api.Configuration
import state.synchronization.CompleteMempool
import transactions.batching.Batcher.{BroadcastResult, Tracked}
import transactions.batching.arb.{ArbBasis, ArbDiscovery, ArbIndex, ArbPool, ArbPoolEntry, ArbSwap}
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.lithosdex.{LD2PublicPools, LDDeployments}
import transactions.batching.tracking.{PoolDeployment, PoolTracker}
import transactions.batching.{Batcher, BatchingMempool, PublicRetryBackoff}
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, IncludeExisting}
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidateCapital}
import transactions.engine.wallet.{EngineFunding, FundingAllocation}
import transactions.engine.{EngineBroadcast, PublicTxRetry}
import work.lithos.mutations.{InputUTXO, MainnetEip27Constants}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import javax.inject.{Inject, Named}

/**
 * SigmaFi V2 ZC Standard batcher: replaces the legacy first-generation bond batcher, reading every ZC box from
 * [[ZcTracker]] and [[ZcResolver]] rather than paging the node per tick.
 *
 * Serves candidate blocks fee-less (offer matches, maturity and early oracle bond liquidations, which start sales, share/wrap mints,
 * vault pulls, expiry refunds and paid storage-rent refreshes), superseding competing mempool spends and sending
 * every fee to the block's holding top-up. When `broadcast` is enabled, broadcasts eligible work once
 * `broadcastAfterBlocks` have passed. Only [[ZcFundedPurchase]] spends wallet boxes, and it ships off. Both work boxes that have not confirmed yet
 * ([[ZcUnconfirmed]]).
 */
class ZcBatcher(nodeContext: NodeContext,
                settings: SigmaFiBatchingConfig,
                servesCandidates: Boolean,
                engine: ActorRef,
                tracker: ZcTracker,
                resolver: ZcResolver,
                useTrueProp: Boolean,
                buildBudgetMs: Long = Batcher.DefaultBuildBudgetMs,
                allowance: CandidateBudget = CandidateBudget.Unbounded,
                pools: Option[PoolTracker] = None,
                ergoDex: BatchingConfig = BatchingConfig.ErgoDexDefault,
                deniedPools: Set[String] = Set.empty,
                minLegProceeds: Long = ArbConfig.Default.zcMinLegProceedsNanoErg,
                publicPools: Option[LD2PublicPools] = None,
                fundingTimeout: FiniteDuration = EngineFunding.AskTimeout)
  extends Batcher(nodeContext, settings.batching, servesCandidates, engine, configs.Contexts.SigmaFiBatchingIo,
    buildBudgetMs) {

  @Inject()
  def this(nodeContext: NodeContext, config: Configuration, @Named("transaction-engine") engine: ActorRef,
           tracker: ZcTracker, resolver: ZcResolver, poolTracker: PoolTracker, publicPools: LD2PublicPools) =
    this(nodeContext, SigmaFiBatchingConfig(config), Batcher.servesCandidates(config, SigmaFiBatchingConfig.Name),
      engine, tracker, resolver, CandidateConfig(config).useTruePropCollection, Batcher.buildBudgetMs(config),
      CandidateConfig(config).limitsFor(SigmaFiBatchingConfig.Name).budget, Some(poolTracker),
      BatchingConfig(config, CandidateSourceConfig.ErgoDex),
      BatchingConfig(config, CandidateSourceConfig.ErgoDex).deniedPools ++ LithosDexBatchingConfig(config).batching.deniedPools,
      ArbConfig(config).zcMinLegProceedsNanoErg, Some(publicPools), EngineFunding.askTimeout(config))

  override protected val label: String = "SigmaFi ZC"

  private val batching = settings.batching

  /** Off-critical-path precomputed offer matches for the newest confirmed book revision. */
  private val cachedMatches = new AtomicReference[Option[ZcPrecomputedMatches]](None)
  /** What this node broadcast and has not seen mined or dropped, so that a dropped transaction is planned again. */
  private lazy val inFlight = new ZcInFlight(sendSettleNanos)
  protected def sendSettleNanos: Long = ZcInFlight.SettleNanos
  /** The block the last whole broadcast pass planned on, and the unconfirmed boxes it saw. */
  private val plannedOn = new AtomicReference[(String, Set[String])]("" -> Set.empty[String])
  /** Boxes refused by broadcast, each with when it may be tried again, even when the book exceeds `maxTrackedOrders`. */
  private val broadcastRefused = new AtomicReference[Map[String, Long]](Map.empty)
  private val arbRefused = new PublicRetryBackoff(batching.maxSkippedOrders, batching.skippedOrderTtlMs)
  /** Boxes earlier passes priced for nothing, which later ones price last. */
  private val tried = new ZcTried
  /** The same for purchases with the wallet's ERG. */
  private val triedFunded = new ZcTried
  /** Refills refused for one pool box through one ERG pool box. */
  private val refillRefused = new PublicRetryBackoff(256, ZcInFlight.ResendHoldMs)

  private def activeBroadcastRefused(): Set[String] = {
    val now = System.currentTimeMillis()
    broadcastRefused.get.collect { case (id, until) if until > now => id }.toSet
  }

  /** How much longer (ms) a refused box is left out, or None when it is not. */
  private[zc] def leftOut(boxId: String): Option[Long] =
    broadcastRefused.get.get(boxId).map(_ - System.currentTimeMillis()).filter(_ > 0L)

  /**
   * Leaves `ids` out for `skippedOrderTtlMs`, or briefly those the node took before: only its mempool changed its mind.
   * `raced` were refused because another transaction spent something first, which is no fault of theirs, so briefly too.
   */
  private def noteBroadcastRefused(ids: Iterable[String], raced: Boolean = false): Unit = if (ids.nonEmpty) {
    val now = System.currentTimeMillis()
    broadcastRefused.updateAndGet { held =>
      val live = held.filter { case (_, until) => until > now } ++ ids.iterator.map(id => id -> (now +
        (if (raced || inFlight.sentBefore(id)) math.min(ZcInFlight.ResendHoldMs, batching.skippedOrderTtlMs) else batching.skippedOrderTtlMs)))
      if (live.size <= batching.maxSkippedOrders) live
      else live.toSeq.sortBy(-_._2).take(batching.maxSkippedOrders).toMap
    }
  }

  /** Whether the confirmed book or the mempool holds any ZC box; idle otherwise. */
  override protected def broadcastDue(tracked: Tracked): Boolean = tracked.nonEmpty ||
    (batching.broadcastMempoolOrders && tracker.view.flatMap(_.mempool).exists(_.pending.nonEmpty))

  /** A candidate rebuild can push this node's own broadcasts out of its mempool, so they are checked after each, and between. */
  override protected def retryPublic: Boolean = true

  /**
   * Plans everything again on a new block, once an unconfirmed box appears that could be worked, or once a broadcast of
   * this node's has dropped out of the mempool. Otherwise only reprices refills and collateral purchases, which change with
   * the pools.
   */
  override protected def retryPass(orders: Tracked, refused: Map[String, String]): BroadcastResult = {
    tracker.book.filter(_ => tracker.enabled).foreach { book =>
      val observed = observation()
      if (observed.fresh && observed.snapshot.exists(_.anchor == book.headerId)) {
        val dropped = inFlight.settle(observed.snapshot.get)
        val (header, seen) = plannedOn.get
        broadcastOn(book, observed, refused, whole = dropped || header != book.headerId ||
          !withTips(book, observed.snapshot.get).unconfirmed.subsetOf(seen))
      }
    }
    BroadcastResult(Map.empty)
  }

  /**
   * Passes the candidate's parent block to [[ZcTracker]] on `PrepareBlockTxs` (via `receive` override) so the
   * confirmed ZC book is already moving to `blockHeight - 1` before `RequestBlockTxs` asks for it.
   */
  override def receive: Receive = {
    case msg @ transactions.candidate.BlockTxMessages.PrepareBlockTxs(blockHeight, _, parentId) =>
      Try(tracker.follow(blockHeight - 1, parentId)).failed
        .foreach(ex => logger.warn(s"Could not pass block $parentId to ZC tracking: ${ex.getMessage}"))
      super.receive(msg)
    case other => super.receive(other)
  }

  /**
   * Background tick: warms `resolver` caches (scripts, origins, box bytes) from the tracker's confirmed book and
   * precomputes offer matches off the candidate critical path so candidate builds make near-zero node reads and
   * skip `ZcMatcher.batch` on large books.
   */
  override protected def discover(): Tracked =
    if (!tracker.enabled) Map.empty
    else tracker.book match {
      case None => Map.empty
      case Some(book) =>
        nodeContext.getClient.execute { ctx =>
          ZcBatchPlanner.warmCaches(book, ctx, resolver, settings, book.height.toLong)
        }
        // Matched as candidates will read the book: at a single pending refresh's price, when there is one, and with what
        // wallets placed. Without an observation the placements are left to the build.
        val view = tracker.view.filter(_.book.headerId == book.headerId)
        val planned0 = view.flatMap(_.pendingOracle).fold(book)(book.withOracle)
        val planned = if (!servesCandidates || !view.flatMap(_.mempool).exists(_.read.nonEmpty)) planned0
          else Try(observation()).toOption.filter(_.fresh).flatMap(_.snapshot).fold(planned0)(s =>
            withPlaced(planned0, s, BatchingMempool.spenders(s), batching.maxOrdersPerBlock, book.height + 1).book)
        val key = (book.headerId, book.height, resolver.generation, planned.oracle.map(_.box.boxId), planned.unconfirmed)
        val skipped = skippedOrders()
        if (!cachedMatches.get().exists(p => (p.headerId, p.height, p.resolverGen, p.oracleBoxId, p.unconfirmed) == key && !p.uses(skipped)))
          cachedMatches.set(Some(ZcBatchPlanner.precomputeMatches(planned, resolver, settings, skipped)))
        // Return a lightweight summary map so Batcher's broadcastDue triggers when the ZC book is non-empty.
        book.boxes.keysIterator.take(batching.maxTrackedOrders).map(id => id -> "zc").toMap
    }

  /**
   * Builds candidate bundles for `blockHeight` on the confirmed ZC book as of `blockHeight - 1` and what wallets have placed
   * since, fee-less, superseding competing mempool spends of the boxes we take. A bundle using a box not confirmed yet
   * carries the transaction that placed it.
   */
  override protected def executions(orders: Tracked, blockHeight: Int, slots: Int,
                                    deadline: Deadline): Seq[CandidateBundle] =
    if (!tracker.enabled || slots <= 0) Seq.empty
    else {
      val wait = (buildBudgetMs / 4).milliseconds.min(deadline.timeLeft).max(Duration.Zero)
      val bookOpt = tracker.at(blockHeight - 1, wait).orElse(tracker.book.filter(_.height == blockHeight - 1))
      bookOpt match {
        case None =>
          logger.debug(s"ZC tracking has not reached the parent of block $blockHeight; offering no SigmaFi ZC work")
          Seq.empty
        case Some(book) =>
          val observed = observation(Some(deadline))
          if (!observed.fresh) {
            logger.info(s"No fresh mempool observation for block $blockHeight, offering no SigmaFi ZC work: " +
              observed.failure.getOrElse("observation too old"))
            Seq.empty
          } else {
            val snapshot = if (batching.maxAncestorTxs <= 0) observed.snapshot.get
              else evictedPlacements.restore(observed.snapshot.get, blockHeight, nodeApi)
            val spenders = BatchingMempool.spenders(snapshot)
            val oracle = oracleFor(book, snapshot, spenders)
            val placed = withPlaced(oracle.book, snapshot, spenders, slots, blockHeight)
            within(deadline, "reading ZC book")
            nodeContext.getClient.execute { ctx =>
              val feeTo = CandidateCapital.collectionContract(nodeContext.getNodeWallet, useTrueProp)
              val built = ZcBatchPlanner.build(ctx, nodeContext.getNodeWallet, placed.book, resolver, settings,
                signingHeight = blockHeight, minerFee = 0L, feeTo = feeTo, slots = slots, allowance = allowance,
                deadline = Some(deadline), excluded = skippedOrders(), oracleUsable = oracle.usable,
                broadcastWait = None, precomputed = cachedMatches.get(),
                onComputed = p => cachedMatches.set(Some(p)),
                heldPools = ZcSeriesPlanner.movedByHand(book, spenders, BatchingMempool.creators(snapshot)))
              built.failedIds.foreach(skipOrder)
              var carried = Vector.empty[CompleteMempool.MempoolTx]
              var left = slots
              val dropped = scala.collection.mutable.HashSet.empty[String]
              val bundles = built.txs.flatMap { case (tx, parents) =>
                val placements = placed.ahead(tx.spentIds ++ ZcBatchTransactions.dataInputIds(tx))
                val added = placements.filterNot(p => carried.exists(_.id == p.id))
                if (parents.exists(dropped.contains) || added.size + 1 > left) { dropped += tx.txId; None }
                else {
                  left -= added.size + 1
                  carried ++= added
                  val bundle = tx.bundle(BatchingMempool.competitors(spenders, tx.spentIds.toSeq), parents)
                  // The node validates a package in the order given, so what a box comes from goes ahead of what uses it
                  val ahead = oracle.carried.filter(r => readsPending(tx, r)).map(_.body).toVector ++ placements.map(_.body)
                  Some(bundle.copy(members = ahead.map(CandidateTx.ancestor(_)) ++ bundle.members,
                    interactions = ahead.flatMap(t => Seq(ChainFromMempool(t.id), IncludeExisting(t.id))) ++ bundle.interactions))
                }
              }
              evictedPlacements.remember(carried, blockHeight)
              bundles
            }
          }
      }
    }

  private val limits = ZcUnconfirmed.Limits(batching.maxMempoolOrders, batching.maxMempoolOrdersPerTx)

  /** `book` as the mempool leaves it, for a broadcast to build on, or as it is with `broadcastMempoolOrders` off. */
  private def withTips(book: ZcBook, snapshot: CompleteMempool.Snapshot): ZcBook =
    if (!batching.broadcastMempoolOrders) book
    else tracker.view.filter(_.book.headerId == book.headerId).flatMap(_.mempool)
      .fold(book)(ZcUnconfirmed.tips(book, _, snapshot, resolver, limits, book.height))

  /** `book` with what wallets have placed and a block of `slots` transactions can carry. A failed read adds nothing. */
  private def withPlaced(book: ZcBook, snapshot: CompleteMempool.Snapshot, spenders: BatchingMempool.Spenders, slots: Int,
                         height: Int): ZcUnconfirmed.Placed = {
    val ancestors = math.min(slots - 1, batching.maxAncestorTxs)
    if (ancestors <= 0) ZcUnconfirmed.Placed(book, Map.empty)
    else Try(ZcUnconfirmed.placed(book, snapshot, spenders, resolver, limits, height)(txs =>
      walletPlacements(txs, BatchingMempool.creators(snapshot), spenders, ancestors, (tx, boxes) =>
        BatchingMempool.placedByWallet(tx, boxes, spenders, ZcUnconfirmed.notPlaced)))) match {
      case Success(placed) => placed
      case Failure(ex) =>
        logger.warn(s"Could not read what wallets placed for block $height, working confirmed ZC boxes only: ${ex.getMessage}")
        ZcUnconfirmed.Placed(book, Map.empty)
    }
  }

  /**
   * Broadcasts ZC batching work eligible past `broadcastAfterBlocks` that nothing in the mempool spends, paying
   * the 0.001 ERG miner fee out of protocol fees and sending the rest to this wallet.
   */
  override protected def broadcastPass(orders: Tracked, refused: Map[String, String]): BroadcastResult =
    if (!tracker.enabled) BroadcastResult(Map.empty)
    else tracker.book match {
      case None => BroadcastResult(Map.empty)
      case Some(book) =>
        val observed = observation()
        require(observed.fresh, s"no fresh mempool observation: ${observed.failure.getOrElse("too old")}")
        inFlight.settle(observed.snapshot.get)
        broadcastOn(book, observed, refused, whole = true)
    }

  /** One broadcast pass on `book`, all of it when `whole`, else refills and collateral purchases alone. */
  private[zc] def broadcastOn(book: ZcBook, observed: CompleteMempool.Observation, refused: Map[String, String],
                              whole: Boolean): BroadcastResult = {
    val snapshot = observed.snapshot.get
    val confirmed = oracleFor(book, snapshot, BatchingMempool.spenders(snapshot))
    val oracle = confirmed.copy(book = withTips(confirmed.book, snapshot))
    val excluded = skippedOrders() ++ refused.keySet ++ activeBroadcastRefused() ++ snapshot.spent ++ inFlight.boxes
    nodeContext.getClient.execute { ctx =>
      val tip = ctx.getHeight
      val wallet = nodeContext.getNodeWallet.contract
      if (whole) plannedOn.set(book.headerId -> oracle.book.unconfirmed)
      val built = if (!whole) ZcBatchBuild(Vector.empty, Set.empty)
        else ZcBatchPlanner.build(ctx, nodeContext.getNodeWallet, oracle.book, resolver, settings,
        signingHeight = tip, minerFee = Parameters.MinFee, feeTo = wallet,
        slots = batching.maxOrdersPerBlock, allowance = CandidateBudget.Unbounded, deadline = None,
        excluded = excluded, oracleUsable = oracle.usable,
        broadcastWait = Some(settings.broadcastAfterBlocks),
        resolverReads = ZcBatchPlanner.BackgroundResolverReads)
      built.failedIds.foreach(skipOrder)
      val sender = broadcaster()
      // Boxes of a transaction the node refused, left out until `skippedOrderTtlMs` passes
      val refusedOut = scala.collection.mutable.HashSet.empty[String]
      // Boxes of a transaction another one beat to an input
      val raced = scala.collection.mutable.HashSet.empty[String]
      val failedTxs = scala.collection.mutable.HashSet.empty[String]
      // Work reading a pending refresh's box that miners could reach first waits, as do its children
      val waiting = scala.collection.mutable.HashSet.empty[String]
      built.txs.foreach { case (tx, parents) =>
        val held = oracle.pending.filter(r => readsPending(tx, r)).flatMap(r => ZcRefreshGuard.refusal(
          Parameters.MinFee, tx.sizeBytes, tx.cost, r, System.nanoTime()))
        // Miners may reach a transaction before the one making a box it only reads, and would then drop it
        val early = ZcBatchTransactions.dataInputIds(tx).exists(oracle.book.unconfirmed)
        if (parents.exists(waiting.contains) || held.isDefined || early) {
          waiting += tx.txId
          held.foreach(r => logger.debug(s"${tx.kind} ${tx.txId} waits for the oracle refresh: $r"))
        } else if (parents.exists(failedTxs.contains)) failedTxs += tx.txId
        else sent(sender, tx, observed) match {
          case Some(EngineBroadcast.Accepted) => inFlight.note(tx)
          case Some(EngineBroadcast.Rejected | ZcBatcher.Raced) if tx.apart.nonEmpty =>
            // Each box by itself: what fails alone is left out, and so is a box whose fee cannot pay for a transaction
            tx.apart.foreach { case (id, build) =>
              build().fold(_ => refusedOut += id, one => sent(sender, one, observed) match {
                case Some(EngineBroadcast.Accepted) => inFlight.note(one)
                case Some(ZcBatcher.Raced) => raced += id
                case Some(EngineBroadcast.Rejected) => refusedOut += id
                case _ =>
              }) }
          case Some(ZcBatcher.Raced) =>
            failedTxs += tx.txId
            raced ++= tx.spentIds
          case Some(EngineBroadcast.Rejected) =>
            failedTxs += tx.txId
            refusedOut ++= tx.spentIds
          // Never answered or never sent, which says nothing about its boxes
          case answer =>
            if (answer.contains(EngineBroadcast.Uncertain)) inFlight.note(tx)
            failedTxs += tx.txId
        }
      }
      noteBroadcastRefused(refusedOut)
      noteBroadcastRefused(raced, raced = true)
      // Both price against the pools of the book's own block
      if (pools.isDefined && tip == book.height && snapshot.anchor == book.headerId &&
          lithosdex.v2.LD2CandidateContext.parentId(ctx) == snapshot.anchor) {
        val busy = excluded ++ built.txs.flatMap(_._1.spentIds) ++ PublicTxRetry.heldInputs(engine)
        // A refresh still pending has a newer price than the box a refill could read
        tradingPasses(ctx, withTips(book, snapshot), observed, busy, refills = oracle.usable && oracle.pending.isEmpty)
      }
      BroadcastResult(Map.empty)
    }
  }

  /** The refills, unless they have to wait, and then the purchases of collateral, on `book` and the pools of its own block. */
  private[zc] def tradingPasses(ctx: BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation, busy: Set[String],
                                refills: Boolean): Unit = {
    val refilled = if (!refills) Set.empty[String] else apart("sell ERG to series")(refillPass(ctx, book, observed, busy))
    apart("buy collateral")(collateralArbPass(ctx, book, observed, busy ++ refilled, book.height + 1))
  }

  /** `f`, or nothing when it fails: neither pass may end the other, or what the broadcast sent before them. */
  private def apart(what: String)(f: => Set[String]): Set[String] = Try(f) match {
    case Success(boxes) => boxes
    case Failure(ex) =>
      logger.warn(s"Could not $what in this pass: $ex")
      Set.empty
  }

  /** The last pool index a pass built, which the next one updates rather than rebuilds. */
  private val arbIndex = new AtomicReference[Option[ArbIndex]](None)

  /** The pools the pool tracker holds at the block `book` and `snapshot` are of, or None while it is on another. */
  private def poolIndex(ctx: BlockchainContext, book: ZcBook, snapshot: CompleteMempool.Snapshot): Option[ArbIndex] =
    pools.flatMap(_.latest).filter(t => t.headerId.equalsIgnoreCase(snapshot.anchor) &&
      book.headerId.equalsIgnoreCase(snapshot.anchor)).map { tracked =>
      val nodeApi = nodeContext.getNodeApi
      val index = ArbDiscovery.index(ctx, tracked, arbIndex.get, ergoDex, deniedPools, {
        case PoolDeployment.LithosDexNative(c) => LDDeployments.vaultStands(nodeApi, c)
        case PoolDeployment.LithosDexToken(c) => LDDeployments.vaultStands(nodeApi, c)
        case _ => true
      })
      arbIndex.set(Some(index))
      index
    }

  /**
   * Broadcasts sales of ERG to the SigUSD series pools short of it, each paid for by a swap in the same transaction. Every
   * one goes through an ERG pool of its own, on the newest box the mempool leaves it. Returns the boxes they took.
   */
  private[zc] def refillPass(ctx: BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation,
                             excluded: Set[String]): Set[String] = {
    val tip = book.height
    val last = tip.toLong + ZcPricing.QuoteBlocks
    val short = if (!settings.seriesEnabled || !ZcSeriesRefill.wanted(book, last)) Vector.empty
      else ZcSeriesRefill.standing(book, ArbBasis.Empty, resolver, excluded, last).map(_._1)
        .filter(p => book.entry(p.boxId).exists(e => tip + 1L >= e.height.toLong + settings.broadcastAfterBlocks))
        .take(settings.maxSeriesTxsPerPass)
    var taken = Set.empty[String]
    for (oracle <- book.oracle if short.nonEmpty; oracleIn <- SigmaFiBoxes.input(oracle.box, ctx);
         index <- poolIndex(ctx, book, observed.snapshot.get)) {
      val least = math.max(settings.minActionFeeNanoErg, Parameters.MinFee + ZcBoxes.MinBox)
      def route(pool: ZcSeriesPool, venue: String): String = s"${pool.boxId}/$venue"
      short.foreach { pool =>
        val standing = venues(ctx, index, observed.snapshot.get, excluded ++ taken, tip)
          .filterNot { case (_, e) => refillRefused.blocked(route(pool, e.box.boxId)) }
        def boxes(nft: String) = standing(nft).box
        ZcSeriesRefill.best(pool, oracle, standing.values.map(_.pool), tip.toLong, last, least).foreach { refill =>
          Try {
            def read(box: node.model.NodeBox) = SigmaFiBoxes.input(box, ctx).filter(_.id.toString == box.boxId)
              .getOrElse(throw new IllegalStateException(s"box ${box.boxId} does not read back"))
            ZcBatchTransactions.signSeries(ctx, nodeContext.getNodeWallet, ZcSeriesTransactions.refill(refill, read(pool.box),
              read(boxes(refill.swap.pool.nft)), oracleIn), nodeContext.getNodeWallet.contract, Parameters.MinFee, tip,
              ZcBatchTransactions.KindSeriesRefill)
          } match {
            case Failure(ex) =>
              logger.warn(s"Could not sell ERG to series ${pool.unitId}: ${ex.getMessage}")
              refillRefused.failed(route(pool, boxes(refill.swap.pool.nft).boxId))
            case Success(tx) =>
              taken ++= tx.spentIds
              sendRefill(tx, observed) match {
                case Some(EngineBroadcast.Accepted) | Some(EngineBroadcast.Uncertain) =>
                  inFlight.note(tx)
                  tracker.ownArbs.note(tx.spentIds.toSeq, tx.txId)
                case Some(_) => refillRefused.failed(route(pool, boxes(refill.swap.pool.nft).boxId))
                case None =>
              }
          }
        }
      }
    }
    taken
  }

  protected def sendRefill(tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] = sent(broadcaster(), tx, observed)

  /**
   * The pools a broadcast at `height` may go through, as the mempool leaves them, by NFT: the tracked ones, and with `v2` those
   * of LithosDex V2 at their public tier. On confirmed boxes alone with `broadcastMempoolOrders` off.
   */
  private def venues(ctx: BlockchainContext, index: ArbIndex, snapshot: CompleteMempool.Snapshot, excluded: Set[String],
                     height: Int, v2: Map[String, ArbPoolEntry] = Map.empty): Map[String, ArbPoolEntry] = {
    val all = v2.filterNot { case (nft, _) => deniedPools.contains(nft.toLowerCase) } ++ index.parsed
    ZcDirectSale.tips(ctx, all, snapshot, excluded, height, if (batching.broadcastMempoolOrders) ZcDirectSale.MaxTipDepth else 0)
  }

  /**
   * Sends up to [[ZcDirectSale.MaxPerPass]] purchases of collateral, each paid for by what it sells for, then the sales of what
   * else the collateral held. `book` and the pools are as the mempool leaves them, and a purchase may build on the pools the one
   * before it moved, and on what a part it bought left for sale. A refused one leaves its pools to the next best. Returns the ZC boxes whose purchase was refused or failed.
   */
  private[zc] def collateralArbPass(ctx: BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation,
                                    excluded: Set[String], height: Int): Set[String] = {
    val arb = settings.collateralArb
    val snapshot = observed.snapshot.get
    tracker.ownArbs.prune(snapshot.ids, snapshot.observedAt)
    val pooled = if (!arb.broadcast) None else poolIndex(ctx, book, snapshot)
    if (pooled.isEmpty) Set.empty
    else {
      val index = pooled.get
      val public = publicPools.filter(_ => ZcDirectSale.forSale(book, index.parsed.valuesIterator.map(_.pool), height.toLong))
        .fold(Map.empty[String, ArbPoolEntry])(_.at(ctx, height)).filterNot { case (nft, _) => deniedPools.contains(nft.toLowerCase) }
      var pools = venues(ctx, index, snapshot, excluded, height, public)
      var skip = excluded ++ snapshot.spent
      val budget = new ZcBudget(ZcCollateralArb.MaxResolverReads)
      val resolveScript: ZcRecord => Option[work.lithos.mutations.Contract] = r =>
        resolver.script(r, pending = false, budget).flatMap(SigmaFiBoxes.parse).map(work.lithos.mutations.Contract(_))
      val wallet = nodeContext.getNodeWallet
      val fee = Parameters.MinFee
      var refused = Set.empty[String]
      var sent = 0
      var attempts = 0
      val doubted = new ZcDoubted
      def read(box: node.model.NodeBox) = SigmaFiBoxes.input(box, ctx).filter(_.id.toString == box.boxId)
        .getOrElse(throw new IllegalStateException(s"box ${box.boxId} does not read back"))
      def standing(tx: ZcBatchTx): Unit = { inFlight.note(tx); tracker.ownArbs.note(tx.spentIds.toSeq, tx.txId) }
      // Nothing is sent on an observation past its age, so the pass ends while there is time left to sign and send
      val age = (System.nanoTime() - snapshot.observedAt).nanos
      val passDeadline = Deadline.now + collateralArbPassBudget.min(CompleteMempool.MaxAgeNanos.nanos - age - ZcBatcher.SendMargin).max(Duration.Zero)
      def routeOf(plan: ZcArbPlan): String =
        (plan.target.boxId +: ZcDirectSale.swapsOf(plan).get.map(w => pools(w.pool.nft).box.boxId)).mkString("/")
      var going = true
      // Set once nothing is left that one transaction could buy
      var whole = false
      // What parts bought in this pass left for sale, with the transactions that made it
      var open = Vector.empty[(String, ZcRecord)]
      pools = sellHeld(ctx, observed, pools, height, excluded)
      while (going && sent < ZcDirectSale.MaxPerPass && attempts < ZcBatcher.MaxArbAttemptsPerPass &&
        !passDeadline.isOverdue() && observed.fresh && alive.get()) {
        val states = doubted.trusted(pools.map { case (nft, e) => nft -> e.pool })
        // One refused lately through the same boxes is no answer, nor is it tried again in this pass once another purchase moves its pool.
        // Half of the time left goes to each search, the rest to what follows it
        var held = Set.empty[String]
        def free(p: ZcArbPlan): Boolean = { val blocked = arbRefused.blocked(routeOf(p)); if (blocked) held += p.target.boxId; !blocked }
        val found = ZcDirectSale.search(book, open, states, resolveScript, height, Math.addExact(arb.minProfitNanoErg, fee), minLegProceeds,
          skip, deadline = Some(Deadline.now + passDeadline.timeLeft / 2), tried = Some(tried), admit = free, percent = arb.minProfitPercent)
        skip ++= held -- found.best.map(_._1.target.boxId)
        found.best match {
          case None =>
            going = false
            whole = !found.cut
          case Some((plan, _)) =>
            val target = plan.target.boxId
            val swaps = ZcDirectSale.swapsOf(plan).get
            skip += target
            val route = routeOf(plan)
            def failed(): Unit = {
              arbRefused.failed(route)
              refused += target
              doubted.failed(plan)
            }
            attempts += 1
            // Each later sale pays a miner fee of its own, so it has to be worth a few
            lazy val sales = ZcDirectSale.resale(plan.valuation.unpriced, swaps.foldLeft(states)((s, w) => ArbPool.moved(s, w.after)),
              ZcDirectSale.MaxResales, math.max(minLegProceeds, 3L * fee))
            Try(ZcDirectSale.sign(ctx, wallet, plan, nft => read(pools(nft).box), read(plan.target.box), wallet.contract, fee,
              height, arb.minProfitNanoErg, sales.tokens, sales.upfront(fee))) match {
              case Failure(ex) =>
                failed()
                logger.warn(s"Could not buy collateral $target: ${ex.getMessage}")
              case Success(bought) => sendPurchase(bought.tx, observed) match {
                case Some(EngineBroadcast.Accepted) =>
                  standing(bought.tx)
                  sent += 1
                  open ++= bought.left.map(bought.tx.txId -> _)
                  logger.info(s"Bought ${if (bought.left.isDefined) "part of the " else ""}collateral $target through ${swaps.map(_.pool.kind.label).mkString(", ")}: " +
                    s"${bought.tx.fees - fee} nanoERG net")
                  swaps.zipWithIndex.foreach { case (w, i) => pools = ZcDirectSale.moved(ctx, pools, w, bought.tx, ZcDirectSale.successorAt(i)) }
                  bought.spare.foreach { spare =>
                    Try(ZcDirectSale.signResale(ctx, wallet, spare, sales.swaps, nft => read(pools(nft).box), wallet.contract, fee, height)) match {
                      case Failure(ex) => logger.warn(s"Could not sell what the purchase of $target left, keeping it: ${ex.getMessage}")
                      case Success(txs) => txs.zip(sales.swaps).takeWhile { case (tx, w) =>
                        val accepted = sendPurchase(tx, observed).contains(EngineBroadcast.Accepted)
                        if (accepted) { standing(tx); pools = ZcDirectSale.moved(ctx, pools, w, tx, 0) }
                        else ArbPool.keys(w.after).foreach(pools -= _)
                        accepted
                      }
                    }
                  }
                // It may be in the mempool, so nothing else is built until the next walk says
                case Some(EngineBroadcast.Uncertain) =>
                  standing(bought.tx)
                  refused += target
                  going = false
                case Some(_) => failed()
                case None =>
                  refused += target
                  going = false
              }
            }
        }
      }
      if (whole && observed.fresh && alive.get() && arb.maxErgIn > 0L && looked && bought.isEmpty) {
        val all = (public ++ index.parsed ++ pools).map { case (nft, e) => nft -> e.pool }
        val trusted = doubted.trusted(pools.map { case (nft, e) => nft -> e.pool }).keySet
        refused ++= buyFunded(ctx, book, observed, pools.filter { case (nft, _) => trusted(nft) }, all, resolveScript, height, skip, passDeadline)
      }
      refused
    }
  }

  /** Collateral [[ZcFundedPurchase]] bought and this wallet still holds, by box, with the wallet's hold on it and when that was taken. */
  @volatile private var bought = Map.empty[String, (ZcFundedPurchase.Held, Option[FundingAllocation], Long)]
  /** Boxes of `bought` that left the chain and the mempool, by when, in case a dropped purchase comes back. */
  @volatile private var gone = Map.empty[String, (ZcFundedPurchase.Held, Long)]
  /** Whether the wallet was searched for collateral an earlier run left, before which nothing more is bought. */
  @volatile private var looked = false
  /** Funded purchases and sales of what they left that failed on one pool box, tried again before long: a pool or the wallet may just be busy. */
  private val fundedRefused = new PublicRetryBackoff(256, ZcInFlight.ResendHoldMs)
  /** The last block each unsold box was logged at. */
  @volatile private var warnedAt = Map.empty[String, Int]

  private def funding: EngineFunding = EngineFunding(engine, fundingTimeout, worker)

  private def readBox(ctx: BlockchainContext, box: node.model.NodeBox): InputUTXO =
    SigmaFiBoxes.input(box, ctx).filter(_.id.toString == box.boxId)
      .getOrElse(throw new IllegalStateException(s"box ${box.boxId} does not read back"))

  /** Keeps the rest of the wallet off `box`. A hold lapses by itself, so an old one is taken again. */
  private def holdBox(box: InputUTXO, old: Option[FundingAllocation], since: Long): (Option[FundingAllocation], Long) =
    if (old.isDefined && System.nanoTime() - since < ZcBatcher.RenewHoldNanos) (old, since)
    else {
      old.foreach(_.release())
      (Try(funding.reserveKnown(Seq(box))).toOption, System.nanoTime())
    }

  /** What the wallet holds that reads as a purchase's, whoever sent it. */
  private def walletCollateral(): Vector[ZcFundedPurchase.Held] = {
    val ours = nodeContext.getNodeWallet.contract.ergoTreeHex
    Iterator.iterate(node.model.Paging())(_.next).take(ZcBatcher.MaxWalletPages).map(p =>
      nodeApi.walletUnspentBoxes(node.model.ConfirmationRange.IncludeMempool, p).get -> p.limit)
      .foldLeft((Vector.empty[ZcFundedPurchase.Held], false)) {
        case (done @ (_, true), _) => done
        case ((all, _), (page, limit)) =>
          (all ++ page.filter(b => !b.spent && b.box.ergoTree == ours).flatMap(b => ZcFundedPurchase.held(b.box)), page.size < limit)
      }._1
  }

  /** Boxes found to record a purchase this wallet did not make, while the wallet is still being searched. */
  @volatile private var forged = Set.empty[String]

  /** Whether a transaction spending the boxes `in` bought `h` for this wallet: it spent the ZC box named and one only this wallet can. */
  private def boughtByUs(h: ZcFundedPurchase.Held, in: Seq[node.model.NodeBox], ours: Set[String]): Boolean =
    in.exists(_.boxId == h.source) && in.exists(b => ours(b.ergoTree.toLowerCase))

  /**
   * Looks for collateral an earlier run left: every box that records a purchase, told apart by what the transaction that made it spent, in
   * a block or still in the mempool. So no record someone else sends holds this up, and a purchase of this wallet's that is still pending
   * counts as open. Done once each has been told apart, a few at every pass.
   */
  private def findCollateral(): Unit = {
    val wallet = nodeContext.getNodeWallet
    // Any of its keys may have paid, from a block reward too
    val ours = (wallet.signableTrees ++ wallet.rewardTrees.keySet).map(_.toLowerCase)
    // None while the node has the transaction in neither place or not all it spends, as when a block has just taken it
    def made(h: ZcFundedPurchase.Held): Option[Boolean] = nodeApi.indexedTransactionById(h.box.transactionId).get match {
      case Some(tx) => Some(boughtByUs(h, tx.inputs.map(_.box), ours))
      case None => nodeApi.unconfirmedTransactionById(h.box.transactionId).get.flatMap { tx =>
        val in = tx.inputs.map(_.boxId)
        if (!in.contains(h.source) || in.size > ZcBatcher.MaxPurchaseInputs) Some(false)
        else {
          val read = nodeApi.boxesWithPoolByIds(in).get.filter(b => in.contains(b.boxId))
          // A box missing was spent by a block since, or its spender was dropped, and might have been this wallet's
          if (boughtByUs(h, read, ours)) Some(true) else if (read.map(_.boxId).toSet == in.toSet) Some(false) else None
        }
      }
    }
    val open = walletCollateral().filterNot(h => bought.contains(h.box.boxId) || forged(h.box.boxId))
    val answers = open.take(ZcBatcher.MaxPurchaseReads).map(h => h -> made(h))
    answers.foreach {
      case (h, Some(true)) => bought += h.box.boxId -> ((h, None, 0L))
      case (h, Some(false)) => forged += h.box.boxId
      case _ =>
    }
    if (open.size == answers.count(_._2.isDefined)) { looked = true; forged = Set.empty }
  }

  /**
   * Sells the collateral this wallet still holds from purchases whose sale did not land, each at the best price `start` pays, once
   * that returns what was spent. Returns the pools as the sales leave them. `excluded` has what the engine may still send again.
   */
  private def sellHeld(ctx: BlockchainContext, observed: CompleteMempool.Observation, start: Map[String, ArbPoolEntry], height: Int,
                       excluded: Set[String]): Map[String, ArbPoolEntry] = {
    val fee = Parameters.MinFee
    if (!looked && settings.collateralArb.maxErgIn > 0L) Try(findCollateral()).failed.foreach(ex =>
      logger.debug(s"Could not search the wallet for unsold collateral, buying none with its ERG: ${ex.getMessage}"))
    val now = System.nanoTime()
    gone = gone.filter { case (_, (_, at)) => now - at < ZcBatcher.GoneNanos }
    if (bought.isEmpty && gone.isEmpty) return start
    Try(nodeApi.boxesWithPoolByIds((bought.keys ++ gone.keys).toVector.sorted).get.map(_.boxId).toSet) match {
      case Failure(ex) =>
        logger.warn(s"Could not look up unsold collateral, leaving it for the next pass: ${ex.getMessage}")
        start
      case Success(standing) =>
        val back = gone.filter { case (id, _) => standing(id) }
        gone --= back.keys
        bought ++= back.map { case (id, (h, _)) => id -> ((h, None, 0L)) }
        val spent = observed.snapshot.get.spent ++ inFlight.boxes
        var pools = start
        bought.toVector.sortBy(_._1).foreach { case (id, (h, hold, since)) =>
          if (!standing(id) && !spent(id)) {
            // Its purchase dropped, or its sale was mined. While the engine may send the purchase again it still counts as open
            if (!excluded(h.source)) {
              hold.foreach(_.release())
              bought -= id
              warnedAt -= id
              gone += id -> ((h, now))
            }
          } else if (!spent(id)) {
            val box = readBox(ctx, h.box)
            val (held, at) = holdBox(box, hold, since)
            bought += id -> ((h, held, at))
            ZcFundedPurchase.resale(h, pools.map { case (nft, e) => nft -> e.pool }, fee) match {
              case Some((swap, net)) if net >= 0L =>
                val route = s"$id/${pools(swap.pool.nft).box.boxId}"
                if (!fundedRefused.blocked(route)) pools = sellCollateral(ctx, observed, pools, h, swap, net, route, height)
              case other => if (!warnedAt.get(id).contains(height)) {
                warnedAt += id -> height
                logger.warn(s"Keeping ${h.amount} of ${h.tokenId} bought for ${h.spent} nanoERG: " +
                  other.fold("no pool buys it now")(o => s"selling it now would lose ${-o._2} nanoERG"))
              }
            }
          }
        }
        pools
    }
  }

  /** Sends the sale of `h` by `swap`, and returns `pools` as it leaves them. */
  private def sellCollateral(ctx: BlockchainContext, observed: CompleteMempool.Observation, pools: Map[String, ArbPoolEntry],
                             h: ZcFundedPurchase.Held, swap: ArbSwap, net: Long, route: String, height: Int): Map[String, ArbPoolEntry] =
    Try(ZcFundedPurchase.signSale(ctx, nodeContext.getNodeWallet, h, readBox(ctx, h.box), swap, readBox(ctx, pools(swap.pool.nft).box),
      Parameters.MinFee, height)) match {
      case Failure(ex) =>
        fundedRefused.failed(route)
        logger.warn(s"Could not sell collateral ${h.box.boxId}: ${ex.getMessage}")
        pools
      case Success(tx) => finishSale(ctx, observed, pools, h, tx, swap, net, route)
    }

  private def finishSale(ctx: BlockchainContext, observed: CompleteMempool.Observation, pools: Map[String, ArbPoolEntry],
                         h: ZcFundedPurchase.Held, tx: ZcBatchTx, swap: ArbSwap, net: Long, route: String): Map[String, ArbPoolEntry] =
    sendPurchase(tx, observed) match {
      case Some(answer @ (EngineBroadcast.Accepted | EngineBroadcast.Uncertain)) =>
        inFlight.note(tx)
        tracker.ownArbs.note(tx.spentIds.toSeq, tx.txId)
        if (answer == EngineBroadcast.Accepted) {
          logger.info(s"Sold ${h.amount} of ${h.tokenId} through ${swap.pool.kind.label}: $net nanoERG net on ${h.spent} spent")
          ZcDirectSale.moved(ctx, pools, swap, tx, 0)
        } else pools -- ArbPool.keys(swap.after)
      case Some(_) =>
        fundedRefused.failed(route)
        pools
      case None => pools
    }

  /**
   * Buys the best token collateral that needs two swaps, with this wallet's ERG, and sells it by a second transaction. Both are
   * signed before either is sent, and only for the return `collateralArb` asks. Returns the ZC box when its purchase was refused.
   */
  private def buyFunded(ctx: BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation, pools: Map[String, ArbPoolEntry],
                        all: Map[String, ArbPool], resolveScript: ZcRecord => Option[work.lithos.mutations.Contract], height: Int,
                        skip: Set[String], deadline: Deadline): Set[String] = {
    val (arb, fee, wallet) = (settings.collateralArb, Parameters.MinFee, nodeContext.getNodeWallet)
    ZcFundedPurchase.best(book, pools.map { case (nft, e) => nft -> e.pool }, all, resolveScript, height, arb, minLegProceeds, fee, skip,
      Some(deadline), triedFunded).fold(Set.empty[String]) { plan =>
      val (venue, exit) = (pools(plan.buy.pool.nft).box, pools(plan.sell.pool.nft).box)
      val route = s"funded/${plan.target}/${venue.boxId}/${exit.boxId}"
      var holds = Vector.empty[FundingAllocation]
      if (fundedRefused.blocked(route)) Set.empty
      else Try {
        // A box holding a token of the trade would hide what the purchase left in the change
        val avoid = (plan.arb.target.box.assets ++ venue.assets).map(_.tokenId.toLowerCase).toSet + MainnetEip27Constants.TokenId
        val paying = funding.reserveAvoiding(Math.addExact(plan.spent(fee), ZcFundedPurchase.Cushion), Seq.empty, avoid)
        holds :+= paying
        val buy = ZcFundedPurchase.sign(ctx, wallet, plan, readBox(ctx, venue), readBox(ctx, plan.arb.target.box), paying.inputs, fee, height)
        val h = buy.collateral
        val box = readBox(ctx, h.box)
        val sale = ZcFundedPurchase.signSale(ctx, wallet, h, box, plan.sell, readBox(ctx, exit), fee, height)
        val net = sale.fees - h.spent
        require(ZcFundedPurchase.allowed(net, h.spent, arb), s"it would net $net nanoERG on ${h.spent} spent")
        val waiting = funding.reserveKnown(Seq(box))
        holds :+= waiting
        (buy, sale, net, paying, waiting)
      } match {
        case Failure(ex) =>
          holds.foreach(_.release())
          fundedRefused.failed(route)
          logger.warn(s"Could not buy collateral ${plan.target} with this wallet's ERG: ${ex.getMessage}")
          Set(plan.target)
        case Success((buy, sale, net, paying, waiting)) =>
          val h = buy.collateral
          def open(): Unit = {
            inFlight.note(buy.tx)
            tracker.ownArbs.note(buy.tx.spentIds.toSeq, buy.tx.txId)
            bought += h.box.boxId -> ((h, Some(waiting), System.nanoTime()))
          }
          sendFunded(buy.tx, paying, observed, PublicTxRetry.Window(height, ZcFundedPurchase.until(plan.arb.target, height))) match {
            case Some(EngineBroadcast.Accepted) =>
              open()
              logger.info(s"Bought collateral ${plan.target} for ${h.spent} nanoERG through ${plan.buy.pool.kind.label}")
              finishSale(ctx, observed, pools, h, sale, plan.sell, net, s"${h.box.boxId}/${exit.boxId}")
              Set.empty
            case Some(EngineBroadcast.Uncertain) =>
              open()
              Set(plan.target)
            case _ =>
              waiting.release()
              fundedRefused.failed(route)
              Set(plan.target)
          }
      }
    }
  }

  /** Sends a purchase `paying` funds, which the engine may send again while `window` lasts. None when it never reached the node. */
  protected def sendFunded(tx: ZcBatchTx, paying: FundingAllocation, observed: CompleteMempool.Observation,
                           window: PublicTxRetry.Window): Option[String] =
    Try(broadcaster().send(tx.signed, Seq(paying), tx.kind, () => alive.get(), Some(observed), Some(window))) match {
      case Success(s) =>
        if (s.outcome != EngineBroadcast.Accepted) logger.warn(s"${tx.kind} ${s.txId} was ${s.outcome}: ${s.reason.getOrElse("no reason given")}")
        Some(s.outcome)
      case Failure(ex) =>
        paying.release()
        logger.warn(s"${tx.kind} was not sent: ${ex.getMessage}")
        None
    }

  protected def collateralArbPassBudget: FiniteDuration = ZcBatcher.CollateralArbPassBudget

  protected def sendPurchase(tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] = sent(broadcaster(), tx, observed)

  /**
   * The oracle one build reads. With no spend of the confirmed oracle box pending, `book` as it is. With exactly one,
   * whose successor parses and which [[standsAlone]], `book` reading that successor, with the refresh as `pending`:
   * candidates carry it ahead of what reads its box, and broadcasts send only under [[ZcRefreshGuard]]. Otherwise
   * oracle-dependent work waits (`usable` false).
   */
  private def oracleFor(book: ZcBook, snapshot: CompleteMempool.Snapshot,
                        spenders: BatchingMempool.Spenders): ZcBatcher.OracleBasis = {
    val seen = tracker.view.flatMap(_.mempool).toSeq.flatMap(_.refreshes)
    val (spends, refreshes) = ZcRefresh.of(snapshot.transactions.map(_.body), book.oracle.map(_.box.boxId),
      snapshot.observedAt, seen)
    if (spends == 0) ZcBatcher.OracleBasis(book, usable = true, None)
    else refreshes.headOption.filter(r => spends == 1 && r.successor.isDefined && standsAlone(r, snapshot, spenders)) match {
      case Some(r) => ZcBatcher.OracleBasis(book.withOracle(r.successor.get), usable = true, Some(r))
      case None => ZcBatcher.OracleBasis(book, usable = false, None)
    }
  }

  /**
   * Whether `r` can be carried alone: every box it spends or reads is confirmed, and nothing else in the mempool
   * spends what it spends. Carried with an unconfirmed parent or beside a rival, the candidate would be refused.
   */
  private def standsAlone(r: ZcRefresh, snapshot: CompleteMempool.Snapshot, spenders: BatchingMempool.Spenders): Boolean = {
    val created = snapshot.transactions.iterator.flatMap(_.body.outputs.iterator.map(_.boxId)).toSet
    (r.body.inputs.map(_.boxId) ++ r.body.dataInputs.map(_.boxId)).forall(id => !created.contains(id)) &&
      r.body.inputs.forall(in => spenders.get(in.boxId).exists(c => c.size == 1 && c.head.id == r.txId))
  }

  /** Whether `tx` reads the box `r` creates. */
  private def readsPending(tx: ZcBatchTx, r: ZcRefresh): Boolean = r.successor.exists { o =>
    tx.signed.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.dataInputs
      .exists(d => org.bouncycastle.util.encoders.Hex.toHexString(d.boxId) == o.box.boxId)
  }

  /** The outcome of sending `tx`, [[ZcBatcher.Raced]] when an input was gone, or None when it never reached the node. */
  protected def sent(sender: EngineBroadcast, tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] =
    Try(sender.sendOwned(tx.signed, Seq.empty, tx.kind, () => alive.get(), observed = Some(observed))) match {
      case Success(s) if s.outcome == EngineBroadcast.Accepted =>
        logger.info(s"Broadcast ${tx.kind} ${s.txId} (${tx.spentIds.size} box(es), ${tx.fees} nanoERG reward)")
        Some(s.outcome)
      case Success(s) =>
        logger.warn(s"${tx.kind} ${s.txId} was ${s.outcome}: ${s.reason.getOrElse("no reason given")}")
        Some(if (EngineBroadcast.refusal(new EngineBroadcast.SubmissionOutcomeException(s.txId, s.outcome, s.reason)).isDefined)
          ZcBatcher.Raced else s.outcome)
      case Failure(ex) =>
        logger.warn(s"${tx.kind} was not sent: ${ex.getMessage}")
        None
    }
}

/**
 * This node's ZC broadcasts that spend no wallet box, from when the node took each until a mempool walk well after that no
 * longer holds it: mined, or dropped, as a candidate rebuild can do. What dropped is planned again from confirmed boxes.
 */
private[zc] final class ZcInFlight(settleNanos: Long = ZcInFlight.SettleNanos, now: () => Long = () => System.nanoTime()) {

  import ZcInFlight._

  private var held = Map.empty[String, (Set[String], Long)]
  /** Boxes the node took a transaction for within the last hour, by when. */
  private var taken = Map.empty[String, Long]

  def note(tx: ZcBatchTx): Unit = note(tx.txId, tx.spentIds)

  def note(txId: String, boxes: Set[String]): Unit = synchronized {
    val at = now()
    held += txId -> (boxes -> at)
    val recent = taken.filter { case (_, t) => at - t < TakenNanos } ++ boxes.map(_ -> at)
    taken = if (recent.size <= MaxTaken) recent else recent.toVector.sortBy(-_._2).take(MaxTaken).toMap
  }

  /** Forgets what `snapshot` no longer holds, and says whether there was any. A walk may have missed what was just sent. */
  def settle(snapshot: CompleteMempool.Snapshot): Boolean = synchronized {
    val (standing, gone) = held.partition { case (id, (_, at)) => snapshot.ids.contains(id) || snapshot.observedAt - at < settleNanos }
    held = standing
    gone.nonEmpty
  }

  /** The boxes the broadcasts still standing spend. */
  def boxes: Set[String] = synchronized(held.valuesIterator.flatMap(_._1).toSet)

  def sentBefore(boxId: String): Boolean = synchronized(taken.get(boxId).exists(at => now() - at < TakenNanos))
}

private[zc] object ZcInFlight {
  /** How long after a send a finished walk is trusted to have seen it: less than the wait between two checks. */
  final val SettleNanos: Long = 5L * 1000000000L
  /** How long a box is left out when the node refuses a transaction for it that it took before. */
  final val ResendHoldMs: Long = 120000L
  private final val TakenNanos: Long = 3600L * 1000000000L
  private final val MaxTaken = 4096
}

object ZcBatcher {

  /** A refusal because another transaction already spent an input, or the one making it is not in the node's mempool. */
  final val Raced = "raced"

  /** Most collateral arb submissions attempted in one broadcast pass, whether accepted or refused. */
  final val MaxArbAttemptsPerPass: Int = ZcDirectSale.MaxPerPass * 2

  /** What a purchase pass leaves of its observation's age, to sign and send what it found. */
  final val SendMargin: FiniteDuration = 4.seconds

  /** How long a hold on unsold collateral stands before it is taken again: less than the wallet lets one last. */
  final val RenewHoldNanos: Long = 10L * 60L * 1000000000L

  /** How long collateral whose purchase dropped is looked for, in case another node still had it. */
  final val GoneNanos: Long = 30L * 60L * 1000000000L

  /** Most purchases looked up in one pass to see whether this wallet made them. */
  final val MaxPurchaseReads = 32

  /** Most inputs of an unconfirmed purchase read to see who paid: a pool, the ZC box and as many as the wallet gives. */
  final val MaxPurchaseInputs: Int = EngineBroadcast.MaxSignedInputs

  /** Most pages of the wallet searched for collateral an earlier run left. */
  final val MaxWalletPages = 500

  /** The most one collateral purchase pass takes, less when its observation is older. Every other broadcast waits for it. */
  final val CollateralArbPassBudget: FiniteDuration = 10.seconds

  /** The book one build plans on, whether oracle-dependent work may run, and the pending refresh it reads, if any. */
  final case class OracleBasis(book: ZcBook, usable: Boolean, pending: Option[ZcRefresh]) {
    def carried: Option[ZcRefresh] = pending
  }
}
