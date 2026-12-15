package transactions.engine

import akka.actor.{ActorRef, Cancellable}
import configs.NodeContext
import javax.inject.{Inject, Named}
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import transactions.engine.execution.{ArbReserveExecution, CommitmentExecution, ConsolidationExecution,
  DexAPIExecution, ForwardsAPIExecution, RollupExecution, SeedExecution, SigmaFiAPIExecution}
import transactions.engine.wallet.{EngineFunding, EngineWalletState}

object TransactionEngine {
  /** Register this miner with `diff` as its first commitment. Answered with a `CommitmentProgress.Sent`. */
  final case class RegisterMiner(diff: String)
  /** Move this miner's difficulty commitment to `diff`. Answered with a `CommitmentProgress`. */
  final case class CommitDifficulty(diff: String)
  final case class JoinCollateral(request: api.models.CollateralJoinExecuteRequest)

  final case class Submit(intent: EngineIntent)
  /** Admit work that only becomes eligible later. Same lifecycle as an immediate request. */
  final case class Schedule(intent: EngineIntent, notBeforeMillis: Long, expiresAtMillis: Long)
  case object GetConsolidationStatus
  /** Runs arb again after a reclaim paused it. Answered with [[ArbResumed]], or [[Deferred]] while a reclaim runs. */
  case object ResumeArb
  /** Arb runs again; `autoReserve` says whether the stake is sent to the arb address when none is there. */
  final case class ArbResumed(autoReserve: Boolean)

  private case object Maintenance
  /** A worker finished. `attempt` is checked against the schedule so stale results are dropped. */
  private case class WorkFinished(key: String, attempt: UUID, result: Try[Any])
  private case class Reconciled(attempt: UUID, result: Try[Unit])

  /** What the engine tells a caller. A transaction id is returned whenever one is known to exist. */
  sealed trait Outcome { def key: String }
  final case class Accepted(key: String, txId: String) extends Outcome
  /** Sent, but the node's answer was lost. The inputs stay owned until reconciliation. */
  final case class Uncertain(key: String, txId: String, reason: String) extends Outcome
  final case class Rejected(key: String, reason: String, txId: Option[String] = None) extends Outcome
  /** The chain already reflects this work, so there is nothing left to send. */
  final case class Completed(key: String) extends Outcome
  /** Not attempted now: refused at admission, or ineligible until state moves. */
  final case class Deferred(key: String, reason: String) extends Outcome

  private[engine] case object Reconcile

  /**
   * Queue depth per lane. Admission refuses on a lane's own count rather than on how fast it drains,
   * so a burst past the depth is rejected however quickly work completes. Entries are a key and a
   * small intent, so depth is cheap; per-key coalescing is what actually bounds the set.
   */
  private final val MaxCriticalQueued = 256
  private final val MaxOptionalQueued = 256
  /** Callers that may wait on one key before duplicates are refused rather than queued. */
  private final val MaxWaitersPerKey = 8
  /** Longest an admitted intent may sit before it is dropped as stale. */
  private final val DefaultExpiry = 5.minutes
  /** Upper bound on a caller-supplied deadline, so a bad request cannot pin a queue slot forever. */
  private final val MaxExpiry = 7.days
  private final val MaintenanceInterval = 15000L
  /** Gap between seed attempts while one is due. Before the registration confirms each costs one local read. */
  private final val SeedInterval = 60000L
  /** Gap between arb reserve attempts, about five blocks, so a stake sent by one confirms before the next looks. */
  private final val ArbReserveInterval = 600000L
  /** How long after start the first arb reserve attempt waits, so the wallet has been read once. */
  private final val ArbReserveDelay = 60000L
}

/**
 * The single owner of wallet spend authority. It admits typed intents, runs one at a time per lane
 * on bounded workers, and reconciles anything whose send outcome is unknown.
 *
 * The mailbox only validates identity and updates owned state; every build, signature and node call
 * happens on a worker, so optional work can never delay mining or a fraud proof.
 */
class TransactionEngine @Inject()(node: NodeContext,
  @Named("sync-handler") sync: ActorRef,
  @Named("mempool-view") mempool: ActorRef,
  protected val cacheApi: play.api.cache.SyncCacheApi,
  protected val config: play.api.Configuration,
  protected val dataBoxes: transactions.rollups.DataBoxSource,
  arbStakes: transactions.batching.arb.ArbStake,
  protected val propositions: transactions.rollups.MinerPropositionSource =
    transactions.rollups.MinerPropositionSource.Stored)
  extends EngineWalletState(node, configs.WalletConfig(config), configs.CandidateConfig.pinTarget(config))
    with EngineRollupCandidates with transactions.emissions.EmissionsCore {
  import TransactionEngine._
  import ExecutionSchedule._

  override protected def emissionNodeContext: NodeContext = node
  override protected def emissionWalletManager: ActorRef = self
  override protected def emissionNodeApi: _root_.node.NodeApi = nodeApi
  /**
   * The engine's own node client, separate from mining's, so raising these cannot slow a block.
   *
   * Read from configuration rather than fixed: the call deadline is what a whole-wallet page has to
   * finish inside, and on a wallet of tens of thousands of boxes no caller-side timeout can rescue
   * a page that overruns it. Built from `config` directly because this is forced before the class
   * body's own fields are initialised.
   */
  override lazy val nodeApi: _root_.node.NodeApi = {
    val limits = configs.WalletConfig(config)
    _root_.node.rest.RestNodeApi(
      _root_.node.rest.NodeHttpConfig(node.getNodeUrl, Some(node.getNodeKey),
        readTimeoutMs = limits.nodeReadTimeoutMs,
        maxResponseBytes = limits.nodeMaxResponseBytes,
        callTimeoutMs = limits.nodeCallTimeoutMs))
  }

  private val logger: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger("TransactionEngine")

  private val rollupWorker = context.system.dispatchers.lookup(configs.Contexts.key(configs.Contexts.CriticalTx))

  /**
   * By selection rather than injection: `RollupProcessor` already injects this engine by name, so
   * naming it back would be a construction cycle.
   */
  private def discardRollupStubs(blockId: String, reason: String): Unit =
    context.actorSelection("/user/transaction-processor") !
      transactions.rollups.TransactionMessages.DropRollupStubs(blockId, reason)

  private val fraudObserver = context.actorSelection("/user/rollup-evaluator")
  private val statisticsEnabled = config.getOptional[Boolean]("stats.enabled").getOrElse(true)
  private def newRollupExecution(eligible: () => Boolean): RollupExecution =
    new RollupExecution(node, self, sync, mempool, config, dataBoxes, nodeApi, eligible, rollupWorker,
      discardRollupStubs, (stub, txId) => {
        if (statisticsEnabled) stub.fpInfo.foreach { case (miner, proof) =>
          fraudObserver ! stats.FraudSubmissionObserved(stub.rollupBlockId,
            org.bouncycastle.util.encoders.Hex.toHexString(miner), proof, txId)
        }
      }, propositions)

  override protected def candidateExecution(eligible: () => Boolean): RollupExecution = newRollupExecution(eligible)
  private def newCommitmentExecution(eligible: () => Boolean): CommitmentExecution =
    new CommitmentExecution(node, sync, dataBoxes, nodeApi,
      EngineFunding(self, EngineFunding.askTimeout(config), ec), eligible)
  private val worker = context.system.dispatchers.lookup(configs.Contexts.key(configs.Contexts.EngineIo))

  /** Cleared on stop so an outstanding worker abandons its build instead of signing into a dead actor. */
  private val alive = new AtomicBoolean(true)


  /** Engine-wide: resolves outstanding sends for every operation */
  protected lazy val reconciler =
    new EngineReconciler(node, self, mempool, Some(nodeApi), () => alive.get(), walletConfig.reconcile)

  // Sized from the lane depths so neither lane can be refused by a smaller shared cap.
  private val schedule = new ExecutionSchedule[EngineIntent](MaxCriticalQueued + MaxOptionalQueued)
  /** Callers waiting on an outcome, by intent key. Timer-driven work has none. */
  private var waiters = Map.empty[String, Vector[ActorRef]]
  /** Entries a worker currently owns, so a completion can be matched back to its intent kind. */
  private var running = Map.empty[String, Entry[EngineIntent]]
  private var reconciling: Option[UUID] = None
  private var reconcileDue = true
  private var nextMaintenance = 0L
  private var ticker: Option[Cancellable] = None

  protected val walletConfig: configs.WalletConfig = configs.WalletConfig(config)
  private val consolidationEnabled = walletConfig.consolidation.enabled
  private val consolidationTarget = walletConfig.consolidation.targetUtxos
  require(consolidationTarget > 0, "consolidation target must be positive")
  /** A floor between passes, not a schedule: a pass also needs the critical lane clear. */
  private var nextConsolidation = 0L
  private var consolidationStatus = ConsolidationExecution.Status(0, consolidationTarget, 0, None, None, None,
    targetUnreachable = false,
    if (consolidationEnabled) ConsolidationExecution.OutcomeNotObserved else ConsolidationExecution.OutcomeDisabled)

  private lazy val consolidation = new ConsolidationExecution(node, nodeApi, self, walletConfig)

  /**
   * Whether this process may still seed the wallet. Set at start and after each registration this
   * client sends, and cleared once an attempt settles it: seeded, nothing to do, or no new registration.
   */
  private var seedDue = walletConfig.seed.onInitialCommitment
  private var nextSeed = 0L
  private lazy val seed = new SeedExecution(node, nodeApi, self, dataBoxes, walletConfig)

  /** The arb stake's size, zero with arb inactive. */
  private val arbStake = arbStakes.target
  /** `batching.arb.autoReserve`, read once so a resume re-arms the reserve without parsing config in `receive`. */
  private val autoReserve = configs.ArbConfig(config).autoReserve
  /**
   * Whether this process keeps checking the stake at the arb address: while arb is active and no reclaim paused
   * it. Each check tops a shrunken stake back up; with auto-reserve on it also sends a whole one when none is there.
   */
  private var arbReserveDue = arbStake > 0L
  /** Overridable so a test need not wait out the start-up delay. */
  protected def arbReserveDelayMs: Long = ArbReserveDelay
  /** Overridable, with [[maintenanceIntervalMs]], so a test can watch several attempts without waiting minutes. */
  protected def arbReserveIntervalMs: Long = ArbReserveInterval
  protected def maintenanceIntervalMs: Long = MaintenanceInterval
  private var nextArbReserve = System.currentTimeMillis() + arbReserveDelayMs
  /** The last attempt's outcome, so a wallet that stays short is told once rather than each pass. */
  private var arbReserveOutcome = ""
  private lazy val arbReserve = new ArbReserveExecution(node, nodeApi, self, arbStakes, walletConfig)
  private lazy val dex = new DexAPIExecution(node, EngineFunding(self, EngineFunding.askTimeout(config), ec),
    () => alive.get(), configs.LithosDexOrdersConfig(config)) {
    override protected def executionNode: _root_.node.NodeApi = TransactionEngine.this.nodeApi
  }
  private lazy val dexCache = new cache.LDCache(cacheApi)
  private lazy val forwardsDeployment = transactions.batching.forwards.ForwardsBatcher.deployment(node.getNetwork)
  private lazy val forwardsOffers = configs.ForwardsOffersConfig(config)

  /**
   * One attempt's forwards execution, which signs and sends nothing once `stillEligible` turns false. A caller
   * that scheduled the request is told nothing was sent, so it never finds the request sent after giving up.
   */
  protected def newForwardsExecution(stillEligible: () => Boolean): ForwardsAPIExecution =
    new ForwardsAPIExecution(node, EngineFunding(self, EngineFunding.askTimeout(config), ec), forwardsDeployment,
      forwardsOffers, stillEligible) {
      override protected def executionNode: _root_.node.NodeApi = TransactionEngine.this.nodeApi
    }

  private lazy val sigmaFiBonds = configs.SigmaFiBondsConfig(config)

  /** One attempt's SigmaFi execution, which signs and sends nothing once `stillEligible` turns false. */
  protected def newSigmaFiExecution(stillEligible: () => Boolean,
                                    capability: Seq[String] => Set[String] = _ => Set.empty): SigmaFiAPIExecution =
    new SigmaFiAPIExecution(node, EngineFunding(self, EngineFunding.askTimeout(config), ec), sigmaFiBonds,
      stillEligible, capability) {
      override protected def executionNode: _root_.node.NodeApi = TransactionEngine.this.nodeApi
    }

  /** One attempt's ZC write execution, over the tracker and resolver the intent carries. */
  protected def newZcExecution(intent: ZcIntent, stillEligible: () => Boolean): execution.ZcWriteExecution =
    new execution.ZcWriteExecution(node, EngineFunding(self, EngineFunding.askTimeout(config), ec), intent.tracker,
      intent.resolver, stillEligible, intent.capability) {
      override protected def executionNode: _root_.node.NodeApi = TransactionEngine.this.nodeApi
    }

  private lazy val publicRetry = context.actorOf(PublicTxRetry.props(self, nodeApi), "public-retry")

  override def preStart(): Unit = {
    super.preStart()
    publicRetry
    // Consolidation is invisible otherwise: it has no log of its own, and its status is only
    // readable over the API, so "nothing happened" and "it is switched off" look identical.
    if (consolidationEnabled)
      logger.info(s"Consolidation ON: target ${consolidationTarget} UTXOs, at most every " +
        s"${walletConfig.consolidation.intervalMs}ms, at least ${walletConfig.consolidation.minInputs} " +
        s"inputs and at most ${walletConfig.consolidation.attemptTimeoutMs}ms per pass. Deferred while critical work is queued.")
    else
      logger.info("Consolidation OFF (wallet.consolidation.enabled)")
    if (walletConfig.seed.onInitialCommitment)
      logger.info(s"Wallet seed ON: a registration confirmed within ${SeedExecution.InitialWindow} blocks splits " +
        s"the wallet towards ${walletConfig.seed.targetUtxos} plain boxes")
    else logger.info("Wallet seed OFF (wallet.seed.on-initial-commitment)")
    if (arbStake > 0L && autoReserve)
      logger.info(s"Arb auto-reserve ON: with nothing at the arb address ${arbStakes.address}, a wallet with at " +
        s"least ${arbStake * ArbReserveExecution.ReserveMultiple} nanoERG spendable sends a stake of $arbStake there")
    else if (arbStake > 0L)
      logger.info(s"Arb auto-reserve OFF (batching.arb.autoReserve): arb runs on ERG sent to ${arbStakes.address}")
    if (arbStake > 0L)
      logger.info(s"Arb stake refill ON: a stake under ${ArbReserveExecution.RefillBelowBps / 100}% of $arbStake " +
        "nanoERG is topped back up from the wallet while the wallet keeps a stake's worth")
    logger.info(s"Wallet limits: maxInputs=${walletConfig.maxInputs} pageSize=${walletConfig.pageSize} " +
      s"maxDescriptors=${walletConfig.maxDescriptors} " +
      s"reservationTimeout=${walletConfig.reservationTimeoutMs}ms " +
      s"nodeCallTimeout=${walletConfig.nodeCallTimeoutMs}ms " +
      s"nodeMaxResponse=${walletConfig.nodeMaxResponseBytes}B")
    ticker = Some(context.system.scheduler.scheduleWithFixedDelay(1.second, 1.second, self, Maintenance))
    self ! Reconcile
  }

  override def postStop(): Unit = { alive.set(false); ticker.foreach(_.cancel()); super.postStop() }

  override def receive: Receive = engineReceive.orElse(super.receive)

  private def engineReceive: Receive = {
    case sent: PublicTxRetry.Watch => publicRetry ! sent
    case state.synchronization.CompleteMempool.Refresh =>
      mempool.forward(state.synchronization.CompleteMempool.Refresh)
    case GetConsolidationStatus => sender() ! consolidationStatus

    // Re-arms the reserve as start-up does, so a stake the reclaim returned is sent back once the wallet affords it
    case ResumeArb =>
      val reclaim = EngineIntent.ArbReclaim.key
      if (arbStake <= 0L) sender() ! Deferred(reclaim, "arb is off in this client's configuration")
      else if (running.contains(reclaim) || schedule.contains(reclaim))
        sender() ! Deferred(reclaim, "a reclaim is still running")
      else {
        arbStakes.resume()
        arbReserveDue = true
        nextArbReserve = System.currentTimeMillis()
        arbReserveOutcome = ""
        logger.info(s"Arb resumed on request; auto-reserve ${if (autoReserve) "ON" else "OFF"}")
        sender() ! ArbResumed(autoReserve)
      }

    case Submit(intent) => admit(intent, sender())
    case intent: DexIntent => admit(EngineIntent.Dex(intent), sender())
    case intent: ForwardsIntent => admit(EngineIntent.Forwards(intent), sender())
    case intent: SigmaFiIntent => admit(EngineIntent.SigmaFi(intent), sender())
    case intent: ZcIntent => admit(EngineIntent.Zc(intent), sender())
    case JoinCollateral(request) => admit(EngineIntent.Join(request), sender())
    case RegisterMiner(diff) => admit(EngineIntent.Register(diff), sender())
    case CommitDifficulty(diff) => admit(EngineIntent.Commit(diff), sender())

    // A batch is acknowledged as soon as it is admitted; the submitter does not wait for the sends.
    case transactions.rollups.TransactionMessages.RollupBatch(stubs) if stubs.nonEmpty && stubs.size <= 100 =>
      if (admit(EngineIntent.Rollups(stubs.toVector), context.system.deadLetters))
        sender() ! transactions.rollups.TransactionMessages.BatchAccepted(stubs)
    case _: transactions.rollups.TransactionMessages.RollupBatch => ()

    case transactions.emissions.EmissionsCore.DriveQueue =>
      admit(EngineIntent.Queue, context.system.deadLetters)
    case transactions.emissions.EmissionsCore.Collateralize =>
      admit(EngineIntent.Collateralize, context.system.deadLetters)
    case Schedule(intent, notBefore, expiry) => admit(intent, sender(), Some(Scheduled(notBefore, expiry)))

    case Maintenance =>
      val now = System.currentTimeMillis()
      schedule.expire(now).foreach(entry =>
        completeWaiters(entry.key, Deferred(entry.key, "intent expired before dispatch")))
      if (now >= nextMaintenance) {
        nextMaintenance = now + maintenanceIntervalMs
        reconcileDue = true
        // Read before this pass admits anything: an admission starts the reconciliation that is due
        val clearAtPass = !schedule.occupied(Lane.Critical) && reconciling.isEmpty
        // Blocked by critical work only. Requiring the whole schedule to be empty meant a client
        // tracking rollups never consolidated at all, because the optional lane is rarely idle.
        // Consolidation still runs in the optional lane, so it cannot delay a NISP or a fraud proof.
        if (consolidationEnabled && now >= nextConsolidation &&
          !schedule.occupied(Lane.Critical) && reconciling.isEmpty) {
          nextConsolidation = now + walletConfig.consolidation.intervalMs
          logger.info(s"Consolidation pass starting: target $consolidationTarget UTXOs")
          admit(EngineIntent.Consolidate, context.system.deadLetters,
            Some(Immediate(now + walletConfig.consolidation.attemptTimeoutMs)))
        }
        // An attempt walks the wallet, so its deadline covers the walk and leaves a minute to send
        if (seedDue && now >= nextSeed && !schedule.occupied(Lane.Critical) && reconciling.isEmpty) {
          nextSeed = now + SeedInterval
          admit(EngineIntent.Seed, context.system.deadLetters,
            Some(Immediate(now + walletConfig.inventoryTimeoutMs + 60000L)))
        }
        // Every interval while arb is active, and never after a reclaim. Judged on the lanes as
        // the pass found them, so a seed admitted just above does not put the reserve off by a pass each time
        if (arbReserveDue && !arbStakes.paused && now >= nextArbReserve && clearAtPass) {
          nextArbReserve = now + arbReserveIntervalMs
          admit(EngineIntent.ArbReserve, context.system.deadLetters,
            Some(Immediate(now + walletConfig.inventoryTimeoutMs + 60000L)))
        }
      }
      drive()

    case Reconcile => reconcileDue = true; drive()

    case Reconciled(attempt, result) if reconciling.contains(attempt) =>
      reconciling = None
      result.failed.foreach(ex => logger.warn(s"Engine reconciliation deferred: ${ex.getMessage}"))
      drive(preferReconciliation = false)

    case WorkFinished(key, attempt, result) if running.get(key).exists(_.attempt.contains(attempt)) =>
      val entry = running(key)
      // Release the per-kind lock the mixin took when the work started.
      entry.work match {
        case _: EngineIntent.Join | EngineIntent.Queue | EngineIntent.Collateralize => finishEmission()
        case EngineIntent.Consolidate =>
          consolidationStatus = result.map(_.asInstanceOf[ConsolidationExecution.Status])
            .getOrElse(consolidationStatus.copy(outcome = ConsolidationExecution.OutcomeDeferred))
          // Say what the pass concluded. The status was previously readable only over the API, so a
          // wallet that never shrank gave no clue whether it was refused, empty, or never observed.
          result match {
            case Success(_) =>
              val s = consolidationStatus
              logger.info(s"Consolidation pass ${s.outcome}: ${s.total} wallet UTXO(s), " +
                s"${s.eligible} eligible, target ${s.target}" +
                (if (s.targetUnreachable) ", target unreachable from eligible boxes alone" else ""))
            case Failure(ex) =>
              logger.warn(s"Consolidation pass failed: ${ex.getMessage}")
          }
        case EngineIntent.Seed => seedFinished(result)
        case EngineIntent.ArbReserve => arbReserveFinished(result)
        case _: EngineIntent.Register =>
          if (result.isSuccess && walletConfig.seed.onInitialCommitment) seedDue = true
        case _ => ()
      }
      running -= key
      val retry = result match {
        // Ineligible for now, not wrong: the next attempt sees fresher state.
        case Success(_: Deferred) => true
        // The node saw the transaction. Rebuilding it would compete with the copy already in flight.
        case Failure(_: EngineBroadcast.SubmissionOutcomeException) => false
        // A malformed request cannot become valid by being retried.
        case Failure(_: IllegalArgumentException) => false
        case Failure(_) => true
        case _ => false
      }
      schedule.finish(key, attempt, retry, System.currentTimeMillis())
      // Only answer callers once the key is gone for good; a queued retry still owes them a result.
      if (!schedule.contains(key)) completeWaiters(key, result.fold(akka.actor.Status.Failure(_), identity))
      drive()

    case _: WorkFinished | _: Reconciled => ()
  }

  /**
   * Clear `seedDue` once an attempt settles it, and say what it concluded unless it is still waiting. A
   * seed that ends short of its target warns with the ERG a full one needs.
   */
  private def seedFinished(result: Try[Any]): Unit = result match {
    case Success(status: SeedExecution.Status) =>
      if (SeedExecution.settles(status.outcome)) seedDue = false
      status.outcome match {
        case SeedExecution.OutcomeWaiting => ()
        case SeedExecution.OutcomeNotInitial =>
          logger.info("Wallet seed skipped: this miner's registration is not new, so the wallet is left as it is")
        case SeedExecution.OutcomeNoWork if status.usable >= status.target =>
          logger.info(s"Wallet seed has nothing to do: ${status.usable} plain box(es) already meet the target " +
            s"of ${status.target}")
        case SeedExecution.OutcomeNoWork => ()
        case outcome =>
          logger.info(s"Wallet seed ${status.txId.getOrElse("")} $outcome: ${status.created} box(es) of " +
            s"${status.boxValue} nanoERG split off for a wallet of ${status.usable} plain box(es)" +
            (if (SeedExecution.settles(outcome)) "" else "; trying again later"))
      }
      SeedExecution.shortfall(status).foreach(logger.warn)
    case Success(other) => logger.warn(s"Unexpected wallet seed result: $other")
    case Failure(ex) => logger.warn(s"Wallet seed attempt failed, trying again later: ${ex.getMessage}")
  }

  /**
   * Say what an arb reserve attempt concluded, and stop attempting once a reclaim paused arb. A send is always
   * logged and looked for again by the next attempt; a wallet too small is warned about once until the outcome
   * changes.
   */
  private def arbReserveFinished(result: Try[Any]): Unit = result match {
    case Success(status: ArbReserveExecution.Status) =>
      val repeated = status.outcome == arbReserveOutcome
      arbReserveOutcome = status.outcome
      status.outcome match {
        // A held stake is checked again next interval, since this miner's blocks draw on it
        case ArbReserveExecution.OutcomeHeld | ArbReserveExecution.OutcomeEmpty => ()
        case ArbReserveExecution.OutcomePaused => arbReserveDue = false
        case ArbReserveExecution.OutcomeShort if !repeated =>
          logger.warn(s"No ERG was sent to the arb stake: this wallet's spendable ERG is ${status.walletValue} " +
            s"nanoERG, and sending ${status.stake} would leave it under the stake of $arbStake. Send ERG to this " +
            s"wallet, send some to the arb address ${arbStakes.address} yourself, or lower batching.arb.stakeNanoErg")
        case ArbReserveExecution.OutcomeShort | ArbReserveExecution.OutcomePending => ()
        case outcome =>
          logger.info(s"Arb reserve ${status.txId.getOrElse("")} $outcome: ${status.stake} nanoERG sent to the arb " +
            s"address ${arbStakes.address}; the stake takes it once it confirms")
      }
    case Success(other) => logger.warn(s"Unexpected arb reserve result: $other")
    case Failure(ex) => logger.warn(s"Arb reserve attempt failed, trying again later: ${ex.getMessage}")
  }

  private def completeWaiters(key: String, value: Any): Unit = {
    waiters.getOrElse(key, Vector.empty).foreach(_ ! value)
    waiters -= key
  }

  /**
   * Validate, bound and queue one intent, attaching `reply` as a waiter unless the work is
   * timer-driven. Returns whether it was admitted; a refusal always answers with [[Deferred]].
   */
  private def admit(work: EngineIntent, reply: ActorRef, timing: Option[Timing] = None): Boolean = {
    val now = System.currentTimeMillis()
    val valid = work match {
      case EngineIntent.Dex(request, requestId) => DexIntent.fitsBudget(request) && requestId.length <= 128
      case EngineIntent.Forwards(request, requestId) => ForwardsIntent.admissible(request) && requestId.length <= 128
      case EngineIntent.SigmaFi(request, requestId) => SigmaFiIntent.admissible(request) && requestId.length <= 128
      case EngineIntent.Zc(request, requestId) => ZcIntent.admissible(request) && requestId.length <= 128
      case EngineIntent.Rollups(stubs) =>
        stubs.nonEmpty && stubs.size <= 100 && stubs.forall(_.rollupBlockId.matches("[0-9a-f]{64}"))
      case EngineIntent.Join(request, requestId) =>
        request.count > 0 && request.count <= execution.CollateralExecution.MaxJoinCount && requestId.length <= 128
      case EngineIntent.Register(diff) => diff.length <= api.models.DifficultyCommitment.MaxDiffLength
      case EngineIntent.Commit(diff) => diff.length <= api.models.DifficultyCommitment.MaxDiffLength
      case _ => true
    }
    val key = work.key
    // A one-off API request is never retried: the caller has already been answered by then. The
    // commitment loop asks again every pass, so its own work is not retried here either.
    val policy = work match {
      case _: EngineIntent.Dex | _: EngineIntent.Forwards | _: EngineIntent.SigmaFi | _: EngineIntent.Zc | _: EngineIntent.Join |
           EngineIntent.ArbReclaim | _: EngineIntent.ConsolidateRequest |
           _: EngineIntent.Register | _: EngineIntent.Commit => OneOff
      case _: EngineIntent.Rollups => Critical
      case _ => Automatic
    }
    val when = timing.getOrElse(Immediate(now + DefaultExpiry.toMillis))
    // Each lane against its own depth, so a full optional lane never refuses a NISP batch.
    val queueLimit = if (work.lane == Lane.Critical) MaxCriticalQueued else MaxOptionalQueued
    if (!valid || when.expires <= math.max(now, when.notBefore) || when.expires - now > MaxExpiry.toMillis ||
      (!schedule.contains(key) && schedule.depth(work.lane) >= queueLimit)) {
      reply ! Deferred(key, "invalid intent, deadline, or admission limit")
      false
    } else if (waiters.getOrElse(key, Vector.empty).size >= MaxWaitersPerKey) {
      reply ! Deferred(key, "duplicate waiter limit")
      false
    } else if (!schedule.contains(key) && !schedule.register(Entry(key, work, work.lane, when, policy))) {
      reply ! Deferred(key, "admission limit")
      false
    } else {
      // A key already queued or running is not registered again: the request joins it as a waiter.
      if (reply != context.system.deadLetters) waiters += key -> (waiters.getOrElse(key, Vector.empty) :+ reply)
      drive()
      true
    }
  }

  /**
   * Start whatever may run now. Critical work is offered its lane first and unconditionally;
   * reconciliation and optional work share the other one, with reconciliation preferred so
   * uncertain inputs are resolved before more of them are created.
   */
  private def drive(preferReconciliation: Boolean = true): Unit = {
    val now = System.currentTimeMillis()
    schedule.next(Lane.Critical, now).foreach(start)
    if (!schedule.busy(Lane.Optional) && reconciling.isEmpty) {
      if (reconcileDue && (preferReconciliation || !schedule.nonEmpty)) {
        reconcileDue = false
        val attempt = UUID.randomUUID()
        reconciling = Some(attempt)
        Try(Future(reconciler.reconcile())(worker).onComplete(result => self ! Reconciled(attempt, result)))
          .failed.foreach(ex => self ! Reconciled(attempt, Failure(ex)))
      } else schedule.next(Lane.Optional, now).foreach(start)
    }
  }

  /**
   * Hand one entry to a worker. Rollup, emission and commitment work already returns a Future on
   * its own dispatcher; the rest is wrapped here. Dispatch failure is reported as an ordinary
   * completion so a saturated pool cannot leave the entry stuck in `running`.
   */
  private def start(entry: Entry[EngineIntent]): Unit = {
    running += entry.key -> entry
    val stillEligible = () => alive.get() && System.currentTimeMillis() < entry.timing.expires
    val dispatched: Try[Future[Any]] = Try(entry.work match {
      case EngineIntent.Rollups(stubs) => newRollupExecution(stillEligible).execute(stubs)
      case work @ (_: EngineIntent.Join | EngineIntent.Queue | EngineIntent.Collateralize) => executeEmission(work)
      case EngineIntent.Register(diff) => Future(newCommitmentExecution(stillEligible).register(diff))(worker)
      case EngineIntent.Commit(diff) => Future(newCommitmentExecution(stillEligible).commit(diff))(worker)
      case work => Future {
        require(stillEligible(), "engine attempt expired")
        executeOptional(work, stillEligible)
      }(worker)
    })
    dispatched match {
      case Success(future) => future.onComplete(result => self ! WorkFinished(entry.key, entry.attempt.get, result))
      case Failure(ex) => self ! WorkFinished(entry.key, entry.attempt.get, Failure(ex))
    }
  }
  /** Blocking optional operations run on the engine worker after admission and expiry checks. */
  protected def executeOptional(work: EngineIntent, stillEligible: () => Boolean): Any = work match {
    case EngineIntent.Dex(request, _) => request.execute(dex, dexCache)
    case EngineIntent.Forwards(request, _) => request.execute(newForwardsExecution(stillEligible))
    case EngineIntent.SigmaFi(request, _) => request.execute(newSigmaFiExecution(stillEligible, request.capability))
    case EngineIntent.Zc(request, _) => request.execute(newZcExecution(request, stillEligible))
    case EngineIntent.Consolidate =>
      consolidation.execute(consolidationTarget, stillEligible,
        walletConfig.consolidation.minInputs, walletConfig.consolidation.transactions)
    case EngineIntent.ConsolidateRequest(target) => consolidation.request(target, stillEligible)
    case EngineIntent.Seed => seed.execute(walletConfig.seed.targetUtxos, stillEligible)
    case EngineIntent.ArbReserve => arbReserve.execute(stillEligible, create = autoReserve)
    // In the reserve's lane, so the two never run at once and a reserve cannot refill what a reclaim empties
    case EngineIntent.ArbReclaim => arbReserve.reclaim(stillEligible)
    case _ => throw new IllegalArgumentException("unsupported engine intent")
  }
}
