package transactions.batching.arb

import akka.actor.{Actor, ActorRef}
import configs.{ArbConfig, BatchingConfig, NodeContext}
import node.model.NodeBox
import org.slf4j.{Logger, LoggerFactory}
import transactions.batching.lithosdex.{LD2ArbSource, LD2PublicPools, LDDeployments}
import transactions.batching.sigmafi.zc.{ZcBook, ZcDirectSale, ZcPartSale, ZcResolver, ZcSeriesRefill, ZcTracker, ZcTried}
import akka.pattern.ask
import akka.util.Timeout
import state.synchronization.CompleteMempool
import transactions.batching.tracking.{PoolDeployment, PoolTracker, TrackedPools}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTx, CandidateTxsDropped, PrepareBlockTxs, RequestArbTxs, RequestProtectedArbTxs}
import transactions.candidate.{CandidateBundle, CandidateCapital}
import work.lithos.mutations.UTXO

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * The arb stage: asked by the candidate builder once both DEX batchers have answered, it builds cycles on what
 * they admitted and answers with one bundle per cycle. Started only while `batching.arb` is active, so with arb
 * off none of this runs.
 *
 * Pools come from the pool tracker, which reads each block the candidate builds on as it arrives; a build waits
 * for it at most a quarter of its budget. LithosDex V2 pools come from the protected source, which reads them on the
 * same parent. The stake is the box at the arb address, checked once for the block being built on. Without the pools
 * nothing is offered, and without the stake no cycle; a later refresh at the same height tries again.
 * A build whose inputs all match the last one's answers with that build's cycles, their stake outputs noted
 * again, rather than signing anew. ERG/token Machina orders the ErgoDEX batcher hands over for the block are filled
 * first, with or without a stake, and so is SigmaFi collateral one transaction can pay for; token/token grid orders it hands over run on the stake, before the cycles.
 *
 * @param buildBudgetMs how long one build may run; selection stops at half of it
 * With `batching.arb.pendingSwaps` on, a build also reads the mempool observation the batchers' round already took
 * (never a walk of its own) when it was taken on the same parent, and pools the batchers left alone stand where
 * their pending swaps leave them; a new pending pool spend makes a refresh at the same height build again.
 *
 * @param machina       where the ErgoDEX batcher hands over the Machina orders a LithosDex pool pays more for, and
 *                      token/token grids
 * @param mempool       the mempool view, asked only for the observation it holds
 * @param refillSeries  whether SigUSD series pools short of ERG are sold some, with or without a stake
 */
class ArbStage(nodeContext: NodeContext,
               arb: ArbConfig,
               ergoDex: BatchingConfig,
               deniedPools: Set[String],
               tracker: PoolTracker,
               stakes: ArbStake,
               useTrueProp: Boolean,
               buildBudgetMs: Long,
               machina: MachinaHandoff = MachinaHandoff.idle,
               zcTracker: Option[ZcTracker] = None,
               zcResolver: Option[ZcResolver] = None,
               mempool: Option[ActorRef] = None,
               protectedSource: Option[LD2ArbSource] = None,
               refillSeries: Boolean = false) extends Actor {

  import ArbStage._

  private val logger: Logger = LoggerFactory.getLogger("ArbStage")
  private val worker: ExecutionContext = context.system.dispatchers.lookup(configs.Contexts.key(configs.Contexts.ArbIo))
  /** Delivers completions only, kept off the worker so a full worker cannot drop one. */
  private val completions: ExecutionContext = context.dispatcher

  /** The last build's pool index, which the next one updates rather than rebuilds. */
  private var index: Option[ArbIndex] = None
  /** The last complete build, which a build with the same inputs answers with. */
  private var last: Option[LastBuild] = None
  /** The last pending view, which a build on the same observation reuses. */
  private var pendingView: Option[ArbPending] = None
  private var building = false

  // A single running preparation and the newest target. Never enqueue a worker per tip.
  private var wanted = Option.empty[Target]
  private var preparing = Option.empty[Target]
  private var waiting = Option.empty[Waiting]
  private var missed = Option.empty[RequestProtectedArbTxs]

  protected def preparation: Option[Preparation] = protectedSource

  private def prepare(target: Target): Unit = preparation.foreach { source =>
    if (preparing.isEmpty) {
      preparing = Some(target)
      val start = System.nanoTime()
      Try(source.prepare(target.parent, () => latestMempool(25.millis.fromNow)
        .filter(_.fresh).flatMap(_.snapshot).filter(_.anchor == target.parent).map(_.spent))(worker))
        .fold(Future.failed, identity)
        .onComplete(_ => self ! Prepared(target, (System.nanoTime() - start) / 1000000L))(completions)
    }
  }

  /** Resume one parked ask on readiness or expiry. The actor and both arb workers remain free. */
  private def resume(pending: Waiting): Unit = if (waiting.exists(_ eq pending)) {
    waiting = None
    val work = pending.work
    if (wanted.exists(_.parent == work.parentId)) {
      if (!preparation.exists(_.ready(work.parentId))) missed = Some(work)
      startBuild(work.request, Some(work), pending.replyTo)
    } else pending.replyTo ! BlockTxsReady(work.request.blockHeight, Seq.empty)
  }

  private def recoverMiss(): Unit = if (!building) for {
    work <- missed
    target <- wanted if target.parent == work.parentId
    source <- preparation if source.ready(target.parent)
  } {
    missed = None
    target.owner ! ProtectedReady(target.parent, work.genesis.txId)
  }
  /** Pool and route counts and the route and position caps last logged, so the index logs only when they change. */
  private var logged: (Int, Int, Boolean, Boolean) = (-1, -1, false, false)
  /** ZC boxes that priced for arb but failed to sign, each left out for a while. */
  private[arb] val zcRefused = new ZcRefused(() => clockMs)
  protected def clockMs: Long = System.currentTimeMillis()
  /** ZC boxes earlier builds priced for nothing, with no stake and on it, which later builds price last. */
  private val (triedZc, triedZcOnStake) = (new ZcTried, new ZcTried)

  override def preStart(): Unit =
    logger.info(s"ArbStage started: stakeNanoErg=${arb.stakeNanoErg}, minProfitNanoErg=${arb.minProfitNanoErg}, " +
      s"zcEnabled=${arb.zcEnabled}, buildBudgetMs=$buildBudgetMs, arb address ${stakes.address}")

  override def receive: Receive = {

    // Starts the pool and ZC trackers' reads of the parent before any round asks
    case PrepareBlockTxs(blockHeight, _, parentId) =>
      Try(tracker.follow(blockHeight - 1, parentId)).failed
        .foreach(ex => logger.warn(s"Could not pass block $parentId to pool tracking: ${ex.getMessage}"))
      zcTracker.filter(_ => arb.zcEnabled).foreach { zt =>
        Try(zt.follow(blockHeight - 1, parentId)).failed
          .foreach(ex => logger.warn(s"Could not pass block $parentId to ZC tracking: ${ex.getMessage}"))
      }
      preparation.foreach { _ =>
        val target = Target(parentId, sender())
        wanted = Some(target)
        missed = None
        waiting.foreach(resume)
        prepare(target)
      }

    case Prepared(target, elapsed) if preparing.contains(target) =>
      preparing = None
      if (wanted.exists(_ eq target)) {
        val ready = preparation.exists(_.ready(target.parent))
        logger.debug(s"V2 parent=${target.parent} preparationMs=$elapsed ready=$ready")
        if (!ready && !target.retried) {
          val retry = target.copy(retried = true)
          wanted = Some(retry)
          context.system.scheduler.scheduleOnce(150.millis, self, Retry(retry))(completions)
        } else {
          waiting.foreach(resume)
          recoverMiss()
        }
      } else wanted.foreach(prepare)
    case Retry(target) => if (wanted.exists(_ eq target)) prepare(target)
    case pending: Waiting => resume(pending)

    case request: RequestArbTxs => startBuild(request, None, sender())
    case work: RequestProtectedArbTxs if preparation.isDefined && !wanted.exists(_.parent == work.parentId) =>
      sender() ! BlockTxsReady(work.request.blockHeight, Seq.empty)
    case work: RequestProtectedArbTxs if preparation.isDefined =>
      if (building || waiting.nonEmpty) {
        missed = Some(work)
        sender() ! BlockTxsReady(work.request.blockHeight, Seq.empty)
      } else if (!preparation.exists(_.ready(work.parentId)) && preparing.nonEmpty) {
        val pending = Waiting(work, sender())
        waiting = Some(pending)
        context.system.scheduler.scheduleOnce(math.min(600L, math.max(1L, buildBudgetMs / 4)).millis,
          self, pending)(completions)
      } else {
        if (!preparation.exists(_.ready(work.parentId))) missed = Some(work)
        startBuild(work.request, Some(work), sender())
      }
    case request: RequestProtectedArbTxs => startBuild(request.request, Some(request), sender())

    case Built(blockHeight, replyTo, result) =>
      building = false
      val bundles = result match {
        case Success(outcome) =>
          outcome.index.foreach { found =>
            if (index.forall(_.height <= found.height)) index = Some(found)
            if ((found.pools.size, found.routes.size, found.cut, found.positionsCut) != logged) {
              logged = (found.pools.size, found.routes.size, found.cut, found.positionsCut)
              logger.info(s"Arb pools at height ${found.height}: ${found.pools.size} pool(s) on " +
                s"${found.routes.size} route(s)")
              if (found.cut) logger.warn(s"Arb found more than ${ArbDiscovery.MaxRoutes} routes; the longest are left out")
              if (found.positionsCut) logger.warn(s"Arb found more than ${ArbDiscovery.MaxPositions} ErgoDEX CL " +
                "positions; those holding the least ERG are left out")
            }
          }
          outcome.build.foreach(b => last = Some(b))
          outcome.pending.foreach(p => pendingView = Some(p))
          outcome.bundles
        case Failure(ex) =>
          logger.warn(s"Arb build for block $blockHeight failed, offering no cycles: ${ex.getMessage}")
          Seq.empty[CandidateBundle]
      }
      replyTo ! BlockTxsReady(blockHeight, bundles)
      recoverMiss()

    // The tracker follows a new parent through the next PrepareBlockTxs, and a stake output whose block never
    // came is dropped at the next height's stake check
    case CandidateTxsDropped(_, _) => ()
  }

  /**
   * Build V2 customer fills and their optional close first. Ordinary cycles then use the remaining
   * slots and updated pool basis. One through a position the fills leave Active carries the close that
   * reopens it. Fee conversion follows both and can spend the receipts they leave.
   */
  private def startBuild(request: RequestArbTxs,
                         protectedRequest: Option[RequestProtectedArbTxs],
                         replyTo: ActorRef): Unit = {
    val blockHeight = request.blockHeight
    if (request.limit <= 0) {
      replyTo ! BlockTxsReady(blockHeight, Seq.empty)
    } else if (building) {
      logger.info(s"An arb build is still running; offering no cycles for block $blockHeight")
      replyTo ! BlockTxsReady(blockHeight, Seq.empty)
    } else {
      building = true
      val (previousIndex, previousBuild, previousPending) = (index, last, pendingView)

      offMailbox {
        val started = Deadline.now
        val buildDeadline = started + buildBudgetMs.milliseconds
        val protectedDeadline = started + math.max(1L, buildBudgetMs / 2L).milliseconds

        lazy val observation = latestMempool(protectedDeadline)
        val protectedBundles = Try {
          (for {
            protectedWork <- protectedRequest
            v2ArbSource   <- protectedSource
          } yield {
            // The settlement chain splits its producer input off the stake, which only this miner's blocks
            // spend, and cycles then start from what it leaves. The check is the one the cycles reuse.
            val parent = protectedWork.parentId
            val stake = stakes.at(blockHeight, parent).map { box =>
              LD2ArbSource.StakeFunding(box, stakes.extrasAt(blockHeight, parent),
                id => stakes.handOn(box.boxId, id, blockHeight))
            }
            v2ArbSource.build(
              parent = parent,
              height = blockHeight,
              genesis = protectedWork.genesis,
              basis = request.basis,
              until = protectedDeadline,
              maxTransactions = request.limit,
              observation = observation,
              budgetOverride = protectedWork.packageBudget,
              stake = stake
            )(completions)
          }).getOrElse(Vector.empty)
        }.recover { case ex =>
          logger.warn(s"Skipping V2 protected work for block $blockHeight: ${ex.getMessage}")
          Vector.empty
        }.get

        val remainingSlots = request.limit - protectedBundles.map(_.members.size).sum
        val ordinaryOutcome = Try {
          buildFor(previousIndex, previousBuild, previousPending, blockHeight, remainingSlots,
            request.basis ++ protectedBundles, buildDeadline, lithosBlock = protectedRequest.isDefined)
        }.recover { case ex =>
          logger.warn(s"Skipping ordinary arb for block $blockHeight: ${ex.getMessage}")
          Outcome(None, None, Seq.empty)
        }.get
        val arbBundles = if (protectedBundles.isEmpty) ordinaryOutcome.bundles
          else protectedBundles ++ ordinaryOutcome.bundles
        val feeBundle = for {
          work <- protectedRequest
          source <- protectedSource
          fees <- source.buildFees(work.parentId, blockHeight, work.genesis, request.basis, arbBundles,
            request.limit - arbBundles.map(_.members.size).sum, buildDeadline, observation, work.packageBudget)
        } yield fees
        ordinaryOutcome.copy(bundles = feeBundle.fold(arbBundles)(arbBundles :+ _))
      }(result => Built(blockHeight, replyTo, result))
    }
  }

  /** Reuse the mempool owner's completed observation within the optional arb worker's deadline. */
  private def latestMempool(deadline: Deadline): Option[CompleteMempool.Observation] =
    mempool.flatMap { ref =>
      val wait = deadline.timeLeft min PendingObservationWaitMs.milliseconds
      if (wait <= Duration.Zero) None
      else Try(Await.result((ref ? CompleteMempool.Latest)(Timeout(wait)).mapTo[CompleteMempool.Observation], wait))
        .toOption
    }

  /** Cycles for `blockHeight`, on the pools as of its parent and the stake found unspent after that parent. */
  private def buildFor(previous: Option[ArbIndex], previousBuild: Option[LastBuild], previousPending: Option[ArbPending],
                       blockHeight: Int, limit: Int, basisBundles: Seq[CandidateBundle], buildUntil: Deadline,
                       lithosBlock: Boolean): Outcome = {
    val remaining = buildUntil.timeLeft
    if (limit <= 0 || remaining <= Duration.Zero) return Outcome(None, None, Seq.empty)

    val selectUntil = Deadline.now + remaining / 2
    // A quarter of the budget at most, so selection, which stops at half, keeps at least a quarter
    tracker.at(blockHeight - 1, remaining / 4) match {
      case None =>
        logger.debug(s"Pool tracking has not read the parent of block $blockHeight; offering no cycles")
        Outcome(None, None, Seq.empty)
      case Some(tracked) =>
        // V2 public swaps (Op 0) refuse Lithos blocks; in Lithos blocks V2 pools settle via protectedSource.
        val v2Pools = if (lithosBlock) Vector.empty[ArbPoolEntry]
          else protectedSource.fold(Vector.empty[ArbPoolEntry])(_.arbPools(tracked.headerId, blockHeight))
        val rebated = Set.empty[String]
        val pending = pendingFor(tracked, previousPending, selectUntil, v2Pools)
        val nodeApi = nodeContext.getNodeApi
        val found = nodeContext.getClient.execute(ctx => ArbDiscovery.index(ctx, tracked, previous, ergoDex,
          deniedPools, {
            case PoolDeployment.LithosDexNative(c) => LDDeployments.vaultStands(nodeApi, c)
            case PoolDeployment.LithosDexToken(c) => LDDeployments.vaultStands(nodeApi, c)
            case _ => true
          }, v2 = v2Pools, rebated = rebated))
        val basis = ArbBasis.of(basisBundles)
        val orders = machina.at(blockHeight)
        val wallet = nodeContext.getNodeWallet
        // A fill's takings need an output of their own, as a cycle's profit does
        val minFill = math.max(ergoDex.minRevenueNanoErg, MinProfitOutput)
        val minProfit = math.max(arb.minProfitNanoErg, MinProfitOutput)
        val zcBook: Option[ZcBook] =
          if (!arb.zcEnabled || arb.zcMaxTxsPerBlock <= 0) None
          else zcTracker.filter(_.enabled).flatMap { zt =>
            val wait = (buildBudgetMs / 8).milliseconds.min(selectUntil.timeLeft).max(Duration.Zero)
            zt.at(blockHeight - 1, wait).orElse(zt.book.filter(_.height == blockHeight - 1))
          }
        // The mempool is read only when some series needs ERG
        val heldSeries: Option[Set[String]] = zcBook.filter(b => refillSeries && ZcSeriesRefill.wanted(b, blockHeight.toLong))
          .flatMap(b => latestMempool(selectUntil).filter(_.fresh).flatMap(_.snapshot).flatMap(ZcSeriesRefill.held(b, _, basis)))
        // Collateral someone is already buying from their own wallet, the borrower included, is left to them
        val takenZc: Set[String] = zcBook.flatMap(b => latestMempool(selectUntil).filter(_.fresh).flatMap(_.snapshot)
          .filter(_.anchor.equalsIgnoreCase(b.headerId)).map(ZcDirectSale.taken(b, _, tracked.pools.map(_.box.boxId).toSet,
            tracked.pools.map(_.box.ergoTree.toLowerCase).toSet ++ LD2PublicPools.trees(nodeContext.getNetwork),
            ids => Try(nodeApi.boxesWithPoolByIds(ids).get.map(x => x.boxId -> x).toMap).getOrElse(Map.empty))))
          .getOrElse(Set.empty)
        var zcCut = false
        val zcCtx: Option[ArbCycles.ZcArbContext] = for {
          book <- zcBook
          res <- zcResolver
        } yield {
          // A box this client's own broadcast already buys is left to that transaction, which the block can carry
          ArbCycles.ZcArbContext(book, res, arb.zcMaxTxsPerBlock, arb.zcMaxCostNanoErg,
            math.max(arb.zcMinProfitNanoErg, MinProfitOutput), arb.zcMinLegProceedsNanoErg,
            zcRefused.boxes ++ takenZc ++ zcTracker.fold(Set.empty[String])(_.ownArbs.boxes),
            id => zcRefused.note(id, onSale = book.entry(id).forall(e => ZcPartSale.of(e.record).isDefined)), heldSeries = heldSeries,
            tried = triedZc, triedOnStake = triedZcOnStake, percent = arb.zcMinProfitPercent, budgetMs = arb.zcBuildBudgetMs,
            onCut = () => zcCut = arb.zcBuildBudgetMs > 0L)
        }
        def built(stake: Option[NodeBox], stakeParent: Option[String], maxIn: Long,
                  reserve: String => Boolean): Seq[CandidateBundle] =
          nodeContext.getClient.execute(ctx => ArbCycles.build(ctx, wallet, found, basis, stake, orders, minFill,
            blockHeight, limit, maxIn, minProfit, CandidateCapital.collectionContract(wallet, useTrueProp),
            selectUntil, buildUntil, reserve, machina.refuse, zcCtx, pending, reopening = None,
            stakeParent = stakeParent))
        // Successors are noted against the confirmed stake, whichever box the cycles start from
        val stakeAt = stakes.at(blockHeight, tracked.headerId)
          .flatMap(stake => ArbCycles.stakeStart(basis, stake).map(start => (stake, start._1, start._2)))
        val outcome = stakeAt match {
          case Some((stake, start, startParent)) =>
            val maxIn = math.min(arb.stakeNanoErg, start.value - ArbLeg.MinCarryValue)
            val key = BuildKey(blockHeight, tracked.headerId, stake.boxId, basis, limit, maxIn, minProfit,
              orders.map(o => o.boxId -> o.poolNft), zcBook.map(_.headerId).getOrElse(""),
              zcResolver.map(_.generation).getOrElse(0L), pending.key, None, heldSeries, takenZc)
            def reserve(boxId: String): Boolean = stakes.handOn(stake.boxId, boxId, blockHeight)
            previousBuild.filter(b => b.key == key && b.routes.eq(found.routes) && b.reserved.forall(reserve)) match {
              case Some(same) => Outcome(Some(found), Some(same), same.bundles)
              case None =>
                var reserved = Vector.empty[String]
                val bundles = built(Some(start), startParent, maxIn,
                  id => { val held = reserve(id); if (held) reserved :+= id; held })
                if (bundles.nonEmpty)
                  logger.info(s"Arb offers ${bundles.size} bundle(s) for block $blockHeight, " +
                    s"${bundles.map(_.capital.map(_.value).sum).sum} nanoERG of takings and profit")
                // A build a deadline cut short is not reused: a later one with time to spare may take more cycles
                val complete = !selectUntil.isOverdue() && !zcCut
                Outcome(Some(found), if (complete) Some(LastBuild(key, found.routes, reserved, bundles)) else None,
                  bundles)
            }
          case None if orders.nonEmpty || zcCtx.isDefined =>
            logger.debug(s"No arb stake to build on for block $blockHeight; offering only what needs none")
            Outcome(Some(found), None, built(None, None, 0L, _ => false))
          case None =>
            logger.debug(s"No arb stake to build on for block $blockHeight; offering no cycles")
            Outcome(Some(found), None, Seq.empty)
        }
        val carried = outcome.bundles.flatMap(_.members).count(_.kind == CandidateTx.MempoolAncestor)
        if (carried > 0)
          logger.info(s"Arb carries $carried pending transaction(s) into block $blockHeight ahead of its cycles")
        outcome.copy(pending = Some(pending).filter(_.revision >= 0L))
    }
  }

  /**
   * The pending pool spends for a build on `tracked`, from the observation the mempool view holds when it was
   * taken on that same block, reused while the observation is the same one. Empty with the option off, with no
   * observation, or with one taken on another block.
   */
  private def pendingFor(tracked: TrackedPools, previous: Option[ArbPending], until: Deadline,
                         v2Pools: Vector[ArbPoolEntry]): ArbPending =
    if (!arb.pendingSwaps) ArbPending.Empty
    else latestMempool(Deadline.now + (until.timeLeft min math.max(1L, buildBudgetMs / 8).milliseconds))
      .flatMap(observed => observed.snapshot.map(observed.revision -> _))
      .filter { case (_, snapshot) => snapshot.anchor.equalsIgnoreCase(tracked.headerId) } match {
      case None => ArbPending.Empty
      case Some((revision, snapshot)) =>
        val avoidBoxes = zcTracker.fold(Set.empty[String])(_.ownArbs.boxes)
        val v2Boxes = v2Pools.map(entry => entry.nft -> entry.box)
        val v2Ids = v2Boxes.map(_._2.boxId).toSet
        previous.filter(p => p.revision == revision && p.anchor == snapshot.anchor && p.avoided == avoidBoxes &&
          p.v2Pools == v2Ids).getOrElse {
          val nodeApi = nodeContext.getNodeApi
          val pools = tracked.pools.filter(t => PoolDeployment.dex(t.deployment) || t.deployment == PoolDeployment.SigmaUsdBank)
            .map(t => t.nft -> t.box).toMap ++ v2Boxes
          val bankNfts = tracked.pools.filter(_.deployment == PoolDeployment.SigmaUsdBank).map(_.nft).toSet
          val clFees = tracked.pools.filter(_.deployment == PoolDeployment.ErgoDexClConfig)
            .flatMap(t => ClConfig.feeScript(t.box)).toSet
          // A view that cannot be built leaves every pool confirmed, as with the option off
          Try(ArbPending.of(snapshot, revision, pools,
            ids => nodeApi.boxesWithPoolByIds(ids).get.map(b => b.boxId -> b).toMap,
            previous.map(_.boxes).getOrElse(Map.empty), clFees, avoidBoxes, bankNfts = bankNfts)
            .copy(v2Pools = v2Ids)).recover { case ex =>
            logger.warn(s"Could not read the pending pool spends for block ${tracked.height + 1}; pricing " +
              s"confirmed pools only: ${ex.getMessage}")
            ArbPending.Empty
          }.get
        }
    }

  /** Runs `work` on the worker and delivers its result as `wrap`, including a refused submission. */
  private def offMailbox[T](work: => T)(wrap: Try[T] => Any): Unit =
    Try(Future(work)(worker).onComplete(result => self ! wrap(result))(completions))
      .failed.foreach(ex => self ! wrap(Failure(ex)))
}

object ArbStage {
  /** Preparations are serialized by the actor. The observation is fetched on the preparation worker. */
  trait Preparation {
    def ready(parent: String): Boolean
    def prepare(parent: String, observation: () => Option[Set[String]])(implicit worker: ExecutionContext): Future[Unit]
  }
  private final case class Target(parent: String, owner: ActorRef, retried: Boolean = false)
  private final case class Prepared(target: Target, elapsed: Long)
  private final case class Retry(target: Target)
  private final case class Waiting(work: RequestProtectedArbTxs, replyTo: ActorRef)
  final case class ProtectedReady(parent: String, genesisId: String)

  /** The least profit a cycle can take, since its profit needs an output of its own. */
  final val MinProfitOutput: Long = UTXO.MIN_CHANGE

  /**
   * How long a ZC box that priced for arb but failed to sign is left out. Defaulted collateral comes back sooner: its sale lasts a few hours,
   * and its price halves every two.
   */
  private[arb] final val ZcRefusalTtlMs: Long = 3600000L
  private[arb] final val ZcSaleRefusalTtlMs: Long = 600000L
  private[arb] final val MaxZcRefused: Int = 1024

  /** The ZC boxes left out by `now`, each until its own time, at most [[MaxZcRefused]]: when full, the ones due back first go. */
  private[arb] final class ZcRefused(now: () => Long) {
    private val until = new java.util.concurrent.atomic.AtomicReference(Map.empty[String, Long])

    def boxes: Set[String] = { val at = now(); until.get.collect { case (id, end) if end > at => id }.toSet }

    /** Leaves `boxId` out, for the shorter time when it is defaulted collateral `onSale`. */
    def note(boxId: String, onSale: Boolean): Unit = {
      val at = now()
      until.updateAndGet { held =>
        val live = held.filter { case (_, end) => end > at } + (boxId -> (at + (if (onSale) ZcSaleRefusalTtlMs else ZcRefusalTtlMs)))
        if (live.size <= MaxZcRefused) live else live.toVector.sortBy(-_._2).take(MaxZcRefused).toMap
      }
    }
  }

  /**
   * Everything a build's fills, ZC arbs and cycles follow from besides the pool states, which `headerId` and the
   * basis fix: `machina` is each handed-over order's box id and pool; `zcHeader` and `zcGen` track ZC state;
   * `pending` names the pending pool spends the build carried or displaced, `reopening` the V2 close it could use, and
   * `heldSeries` the series pools it left alone, when it sold ERG to any, and `takenZc` the collateral others are buying.
   */
  private[arb] final case class BuildKey(blockHeight: Int, headerId: String, stakeId: String, basis: ArbBasis,
                                         limit: Int, maxIn: Long, minProfit: Long,
                                         machina: Vector[(String, String)] = Vector.empty,
                                         zcHeader: String = "", zcGen: Long = 0L,
                                         pending: Vector[String] = Vector.empty,
                                         reopening: Option[String] = None,
                                         heldSeries: Option[Set[String]] = None, takenZc: Set[String] = Set.empty)

  /**
   * A complete build: its key, the routes it priced, the stake outputs it had the wallet hold, in order, and the
   * cycles it offered.
   */
  private[arb] final case class LastBuild(key: BuildKey, routes: Vector[ArbRoute], reserved: Vector[String],
                                          bundles: Seq[CandidateBundle])

  /** A build's result: the index it read, the build to reuse next time, the cycles it offers, and its pending view. */
  private[arb] final case class Outcome(index: Option[ArbIndex], build: Option[LastBuild], bundles: Seq[CandidateBundle],
                                        pending: Option[ArbPending] = None)

  /** Longest a build waits for the mempool view to answer with the observation it holds. */
  private[arb] final val PendingObservationWaitMs: Long = 250L

  private[arb] final case class Built(blockHeight: Int, replyTo: ActorRef, result: Try[Outcome])

  /** A build's budget: a third of a batcher's, which leaves the arb stage's answer inside the source deadline. */
  def buildBudgetMs(batcherBudgetMs: Long): Long = math.max(1L, batcherBudgetMs / 3L)
}
