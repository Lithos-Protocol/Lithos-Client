package state.synchronization

import akka.actor.{Actor, ActorRef, Cancellable}
import akka.pattern.{ask, pipe}
import akka.util.Timeout
import configs.{Contexts, NodeContext, SyncConfig}
import org.slf4j.{Logger, LoggerFactory}
import play.api.Configuration
import state.messages.StateFrameMessages._
import state.messages.SyncMessages._
import state.messages.BlockInfo
import state.persistence.StateSnapshotActor.{RestoreLatest, SnapshotLoaded}

import javax.inject.{Inject, Named}
import java.util.UUID
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

object StateFrame {
  private case object Tick

  private sealed trait PollResult
  private final case class BatchFetched(blocks: Seq[BlockInfo], tipHeight: Int) extends PollResult
  private final case class AtTip(tipHeight: Int) extends PollResult
  private final case class ForkDetected(cursor: SyncCursor, detail: String, heights: NodeHeights)
    extends PollResult
  /** The header chain still covers the cursor; only the index cannot serve it yet. */
  private final case class IndexBehind(cursor: SyncCursor, heights: NodeHeights) extends PollResult
  private sealed trait OwnerCompletion {
    def incarnation: String
  }
  private final case class PollFinished(incarnation: String, result: Try[PollResult])
    extends OwnerCompletion
  private final case class CommitFinished(incarnation: String,
                                          block: BlockInfo,
                                          tipHeight: Int,
                                          result: Try[Any]) extends OwnerCompletion
  /** Result of a snapshot restore */
  private sealed trait RestoreOutcome
  private object RestoreOutcome {
    final case class Restored(state: CommittedSyncState) extends RestoreOutcome
    /** No usable generation exists. Only this may descend to a full re-seed. */
    case object Absent extends RestoreOutcome
    /** Storage or the node could not answer. Retry the same rung. */
    final case class Deferred(reason: String) extends RestoreOutcome
  }

  private final case class StartupState(incarnation: String,
                                        result: Try[RestoreOutcome]) extends OwnerCompletion
  private final case class CursorsLoaded(incarnation: String,
                                         result: Try[Seq[SyncCursor]],
                                         heights: NodeHeights) extends OwnerCompletion
  private final case class AncestorLocated(incarnation: String,
                                           result: Try[Option[SyncCursor]],
                                           heights: NodeHeights) extends OwnerCompletion
  private final case class RollbackFinished(incarnation: String,
                                            result: Try[Any],
                                            tipHeight: Int) extends OwnerCompletion
  private final case class ResetFinished(incarnation: String, result: Try[Any]) extends OwnerCompletion
  private final case class RecoveryPrepared(incarnation: String,
                                            result: Try[RestoreOutcome]) extends OwnerCompletion
  private final case class DictionaryPermitLoaded(incarnation: String, result: Try[Any])
  private final case class DictionaryRepaired(incarnation: String,
                                              atCursor: SyncCursor,
                                              repairPermit: String,
                                              result: Try[Either[String, MinerDictionarySeed]])
  private final case class DictionaryRepairPublished(incarnation: String, result: Try[Any])
  /** Identity and optional frozen catch-up tip for exactly one quarantine-repair cycle. */
  private final case class RepairCycle(incarnation: String, id: Long, maintenanceTip: Option[Int])
  private final case class QuarantinesLoaded(cycle: RepairCycle, result: Try[Any])
  private final case class RollupRepaired(cycle: RepairCycle,
                                          rollupId: String,
                                          atCursor: SyncCursor,
                                          repairPermit: String,
                                          result: Try[RollupRepairResult])
  private final case class RollupRepairTimedOut(cycle: RepairCycle,
                                                rollupId: String,
                                                atCursor: SyncCursor)
  private final case class RollupRepairPublished(cycle: RepairCycle,
                                                 rollupId: String,
                                                 atCursor: SyncCursor,
                                                 result: Try[Any])
}

/**
 * Manages the flow of canonical blocks to the SyncHandler, which
 * owns the current committed state. Waits for commitments to complete
 * before moving forward.
 *
 * Node I/O runs on the polling dispatcher; parent mismatches enter reorg recovery.
 */
class StateFrame @Inject()(config: Configuration,
                           nodeContext: NodeContext,
                           protocol: SyncProtocolContext,
                           @Named("sync-handler") syncHandler: ActorRef,
                           @Named("state-snapshot") snapshotActor: ActorRef)
  extends Actor with AutoSubscribable {

  import StateFrame._

  private implicit val timeout: Timeout = Timeout(30.seconds)
  private implicit val actorContext: ExecutionContext = context.dispatcher
  private val pollingContext: ExecutionContext =
    context.system.dispatchers.lookup(Contexts.key(Contexts.Polling))

  private val syncConfig = new SyncConfig(config)
  private val source = new CanonicalBlockSource(nodeContext.getNodeApi)
  private val quarantineAttempts = syncConfig.quarantineRepairAttempts
  private val quarantineCheckpoints = syncConfig.quarantineMaintenanceCheckpoints
  private val checkpointInterval = syncConfig.quarantineCheckpointIntervalBlocks
  private val quarantineRepairTimeout = syncConfig.quarantineRepairTimeout
  private val batchBlocks = syncConfig.catchUpBatchBlocks
  private val retriesBeforeAlarm = syncConfig.retriesBeforeAlarm
  private val tipRevalidation = syncConfig.revalidationChecks
  private val repairInterval = syncConfig.dictionaryRepairInterval
  // Dictionary history is bootstrapped separately, so canonical block sync starts here.
  private val firstHeight = syncConfig.startHeight
  private val incarnation = UUID.randomUUID().toString

  override val logger: Logger = LoggerFactory.getLogger("StateFrame")
  override var subscribers: Set[ActorRef] = Set.empty

  private var cursor = Option.empty[SyncCursor]
  private var nextHeight = firstHeight
  private var active = false
  private var inFlight = false
  // At the live tip rebuilds run beside polling. During catch-up, configured maintenance checkpoints
  // deliberately hold the producer so a long repair has one stable cursor at which it can install.
  //
  // Rollup and dictionary repair are gated separately.
  private var rollupRepairing = false
  private var dictionaryRepairing = false
  // Quarantine messages carry this identity so dictionary, live-tip, and checkpoint completions cannot
  // complete one another. A timed-out worker remains the only repair until it actually returns.
  private var activeRepairCycle = Option.empty[RepairCycle]
  private var nextRepairCycleId = 0L
  private var repairWalkInFlight = false
  private var repairWalkTimedOut = false
  private var repairTimeoutTask = Option.empty[Cancellable]
  private var committedSinceCheckpoint = 0
  // Fetched as a batch but committed one at a time in chain order.
  private var pending = Vector.empty[BlockInfo]
  // Consecutive failures at one height; moving to another height resets the alarm.
  private var stalledAt = Option.empty[Int]
  private var stalledAttempts = 0
  private var stalledSince = 0L
  // Written on the polling dispatcher, read there too; safe by the pipe-to-self between the two.
  private var lastTipCheck = 0L
  // Last attempt to rebuild a faulted Miner Dictionary.
  private var lastDictionaryRepair = 0L

  private val ticker: Cancellable =
    context.system.scheduler.scheduleWithFixedDelay(
      syncConfig.pollInterval, syncConfig.pollInterval, self, Tick)

  override def postStop(): Unit = {
    ticker.cancel()
    repairTimeoutTask.foreach(_.cancel())
  }

  /**
   * Nothing here may throw. A restart resets `active`, and the one message that sets it is scheduled,
   * so an escaped exception would leave this producer idle with a live ticker and no way back.
   */
  override def receive: Receive = handleSubscriptions orElse {
    case message if handlers.isDefinedAt(message) =>
      try handlers(message)
      catch {
        case NonFatal(ex) =>
          // Both repair gates are released only by the handlers that just failed, so an escaped
          // exception would otherwise end every rebuild for the life of the process while polling
          // carried on looking healthy.
          abandonRepairs()
          failPoll(s"Unhandled failure processing ${message.getClass.getSimpleName}", ex)
      }
  }

  /** Releases both repair gates after an escaped exception; no handler can still do it. */
  private def abandonRepairs(): Unit = {
    cancelRepairTimeout()
    rollupRepairing = false
    activeRepairCycle = None
    repairWalkInFlight = false
    repairWalkTimedOut = false
    dictionaryRepairing = false
    lastDictionaryRepair = System.currentTimeMillis()
  }

  private val handlers: Receive = {
    // Futures created by an older actor instance still target this ActorRef. They must not mutate the
    // replacement instance after an Akka restart.
    case completion: OwnerCompletion if completion.incarnation != incarnation => ()

    case StartSynchronization if !active =>
      active = true
      beginSeed()

    case StartSynchronization => self ! Tick
    case CheckBlock => self ! Tick
    case Tick =>
      if (active) beginRepairs()
      if (active && !inFlight) {
        if (cursor.isDefined) beginPoll()
        else beginSeed()
      }

    case StartupState(_, Success(RestoreOutcome.Restored(state))) =>
      cursor = Some(state.cursor)
      nextHeight = state.cursor.height + 1
      inFlight = false
      self ! Tick

    // Re-seeding here would discard a retained snapshot and rescan from sync.startHeight because
    // storage or the node was briefly unable to answer. Hold the rung and let the ticker retry.
    case StartupState(_, Success(RestoreOutcome.Deferred(reason))) => deferStartup(reason)

    case StartupState(_, Success(RestoreOutcome.Absent)) =>
      // Seeding always produces state, so this is only reachable if that contract is broken.
      failPoll("Startup produced no synchronization state",
        new IllegalStateException("seeding returned no committed state"))

    case StartupState(_, Failure(ex)) => failPoll("Could not read startup sync state", ex)

    case PollFinished(_, Success(BatchFetched(blocks, tip))) =>
      syncHandler ! BeginCatchUp(tip)
      pending = blocks.toVector
      if (pending.isEmpty)
        failPoll("Canonical block poll returned no blocks for a non-empty range",
          new IllegalStateException(s"expected at least one block from height $nextHeight"))
      else commitNext(tip)

    case PollFinished(_, Success(AtTip(_))) =>
      inFlight = false
      cursor match {
        case Some(_) => syncHandler ! MarkReady
        // Unreachable: a seed establishes the cursor before the first poll.
        case None => failPoll("Reached the tip with no committed cursor",
          new IllegalStateException("canonical polling ran before synchronization was seeded"))
      }

    // The chain is intact and only the index trails the cursor, so waiting is the correct option.
    case PollFinished(_, Success(IndexBehind(at, heights))) =>
      inFlight = false
      val reason = s"node index is at height ${heights.usable}, below the committed height " +
        s"${at.height} (headers reach ${heights.chain}); waiting for indexing to catch up"
      logger.warn(reason)
      recordStall(reason)
      syncHandler ! MarkStale(reason)

    case PollFinished(_, Success(ForkDetected(at, detail, heights))) =>
      logger.warn(s"Canonical chain diverged at height ${at.height}: $detail")
      syncHandler ! MarkStale(s"Canonical chain diverged at height ${at.height}: $detail")
      (syncHandler ? GetRetainedCursors)
        .map {
          case RetainedCursors(values) => CursorsLoaded(incarnation, Success(values), heights)
          case other => CursorsLoaded(incarnation, Failure(new IllegalStateException(
            s"Unexpected retained-cursor response $other")), heights)
        }
        .recover { case ex => CursorsLoaded(incarnation, Failure(ex), heights) }
        .pipeTo(self)

    case PollFinished(_, Failure(ex)) => failPoll("Canonical block poll failed", ex)

    case CommitFinished(_, block, tip, Success(committedBlock: BlockCommitted)) =>
      cursor = Some(committedBlock.cursor)
      nextHeight = committedBlock.cursor.height + 1
      committedSinceCheckpoint += 1
      clearStall()
      subscribers.foreach(_ ! NewBlock(block))
      if (maintenanceCheckpointDue(committedBlock.cursor, tip)) beginMaintenanceCheckpoint(tip)
      else continueCanonical(tip)

    // The state owner lost its state, so re-establish the seed rather than retrying blocks it
    // cannot place. Retrying would stall at this height until the process restarted.
    case CommitFinished(_, _, _, Success(SyncUnseeded)) =>
      pending = Vector.empty
      cursor = None
      nextHeight = firstHeight
      logger.error("Synchronization holds no committed state; re-establishing it before continuing")
      beginSeed()

    // Discard later blocks and derive the next batch from committed state.
    case CommitFinished(_, block, _, Success(rejected: BlockRejected)) =>
      inFlight = false
      pending = Vector.empty
      logger.error(s"Synchronization rejected block ${block.id}: ${rejected.reason}")
      recordStall(rejected.reason)
      syncHandler ! MarkStale(rejected.reason)

    case CommitFinished(_, block, _, Success(other)) =>
      failPoll(s"Unexpected block commit response for ${block.id}",
        new IllegalStateException(other.toString))

    case CommitFinished(_, block, _, Failure(ex)) =>
      failPoll(s"Block commit ask failed for ${block.id}", ex)

    case CursorsLoaded(_, Success(cursors), heights) =>
      Future(source.commonAncestor(cursors, heights.chain))(pollingContext)
        .map(result => AncestorLocated(incarnation, result, heights))
        .recover { case ex => AncestorLocated(incarnation, Failure(ex), heights) }
        .pipeTo(self)

    case CursorsLoaded(_, Failure(ex), _) => failPoll("Could not read retained rollback cursors", ex)

    case AncestorLocated(_, Success(Some(ancestor)), heights) =>
      (syncHandler ? RollbackTo(ancestor.blockId))
        .map(result => RollbackFinished(incarnation, Success(result), heights.usable))
        .recover { case ex => RollbackFinished(incarnation, Failure(ex), heights.usable) }
        .pipeTo(self)

    case AncestorLocated(_, Success(None), _) => beginSnapshotRecovery()
    case AncestorLocated(_, Failure(ex), _) => failPoll("Common-ancestor search failed", ex)

    case RollbackFinished(_, Success(done: RollbackCompleted), tip) =>
      cursor = Some(done.cursor)
      nextHeight = done.cursor.height + 1
      inFlight = false
      syncHandler ! BeginCatchUp(tip)
      self ! Tick

    // Persisted cursors can locate an ancestor whose exact state is no longer in memory.
    case RollbackFinished(_, Success(_: RollbackRejected), _) => beginSnapshotRecovery()
    case RollbackFinished(_, Success(other), _) =>
      failPoll("Unexpected rollback response", new IllegalStateException(other.toString))
    case RollbackFinished(_, Failure(ex), _) => failPoll("Rollback ask failed", ex)

    // A reset discards dictionary state, and catch-up starts above the dictionary genesis, so ordinary
    // polling could never rediscover it. Re-seed before resuming rather than committing against an
    // empty dictionary the client would treat as correct.
    case ResetFinished(_, Success(SyncStateReset)) =>
      cursor = None
      nextHeight = firstHeight
      logger.warn("Full rescan cleared synchronization state; rebuilding the Miner Dictionary before " +
        "canonical catch-up resumes")
      seedFromMinerDictionary()
        .map(state => StartupState(incarnation, Success(state)))
        .recover { case ex => StartupState(incarnation, Failure(ex)) }
        .pipeTo(self)
    case ResetFinished(_, Success(other)) =>
      failPoll("Unexpected state reset response", new IllegalStateException(other.toString))
    case ResetFinished(_, Failure(ex)) => failPoll("State reset failed", ex)

    case RecoveryPrepared(_, Success(RestoreOutcome.Restored(state))) =>
      cursor = Some(state.cursor)
      nextHeight = state.cursor.height + 1
      inFlight = false
      self ! Tick

    // A full rescan clears the durable data-box token and rebuilds the whole dictionary, so it may
    // only follow a snapshot search that actually completed.
    case RecoveryPrepared(_, Success(RestoreOutcome.Deferred(reason))) =>
      deferStartup(s"reorganization recovery is waiting: $reason")

    case RecoveryPrepared(_, Success(RestoreOutcome.Absent)) => beginFullRescan()
    case RecoveryPrepared(_, Failure(ex)) => failPoll("Snapshot reorg recovery failed", ex)

    case DictionaryPermitLoaded(token, _) if token != incarnation => ()

    case DictionaryPermitLoaded(_, Success(MinerDictionaryRepairPermit(at, permit))) =>
      logger.info(s"Retrying the Miner Dictionary bootstrap at ${at.blockId}@${at.height}")
      Future(Try(new MinerDictionaryBootstrap(nodeContext.getNodeApi, protocol,
        syncConfig.minerDictionaryMaxTransforms).run(at.height)))(pollingContext)
        .map(result => DictionaryRepaired(incarnation, at, permit, result))
        .recover { case ex => DictionaryRepaired(incarnation, at, permit, Failure(ex)) }
        .pipeTo(self)

    case DictionaryPermitLoaded(_, Success(rejected: BlockRejected)) =>
      logger.debug(s"Miner Dictionary repair was not started: ${rejected.reason}")
      completeDictionaryRepair()

    case DictionaryPermitLoaded(_, Success(other)) =>
      logger.warn(s"Unexpected Miner Dictionary repair-permit response: $other")
      completeDictionaryRepair()

    case DictionaryPermitLoaded(_, Failure(ex)) =>
      logger.warn(s"Could not obtain a Miner Dictionary repair permit: ${message(ex)}", ex)
      completeDictionaryRepair()

    case DictionaryRepaired(token, _, _, _) if token != incarnation => ()

    case DictionaryRepaired(_, at, permit, Success(Right(seed))) =>
      (syncHandler ? RepairMinerDictionary(at, seed.minerTree, seed.dataBoxToken, permit,
        seed.propositions, markPropositionsBackfilled = true))
        .map(result => DictionaryRepairPublished(incarnation, Success(result)))
        .recover { case ex => DictionaryRepairPublished(incarnation, Failure(ex)) }
        .pipeTo(self)

    case DictionaryRepaired(_, _, _, Success(Left(reason))) =>
      completeDictionaryRepair()
      logger.warn(s"Miner Dictionary bootstrap retry failed: $reason. Registration and commitment " +
        s"fraud proofs stay unavailable; retrying in $repairInterval")

    case DictionaryRepaired(_, _, _, Failure(ex)) =>
      completeDictionaryRepair()
      logger.warn(s"Miner Dictionary bootstrap retry could not run: ${message(ex)}", ex)

    case DictionaryRepairPublished(token, _) if token != incarnation => ()

    case DictionaryRepairPublished(_, Success(_: BlockCommitted)) =>
      completeDictionaryRepair()

    case DictionaryRepairPublished(_, Success(rejected: BlockRejected)) =>
      logger.warn(s"Rebuilt Miner Dictionary was not accepted: ${rejected.reason}")
      completeDictionaryRepair()

    case DictionaryRepairPublished(_, Success(other)) =>
      logger.warn(s"Unexpected Miner Dictionary repair response: $other")
      completeDictionaryRepair()

    case DictionaryRepairPublished(_, Failure(ex)) =>
      logger.warn(s"Could not publish the rebuilt Miner Dictionary: ${message(ex)}", ex)
      completeDictionaryRepair()

    case QuarantinesLoaded(cycle, _) if !activeRepairCycle.contains(cycle) =>
      logger.debug(s"Ignoring quarantine-list response for completed repair cycle ${cycle.id}")

    case QuarantinesLoaded(cycle, Success(rejected: BlockRejected)) =>
      val operation = if (cycle.maintenanceTip.isDefined) "Quarantine maintenance checkpoint"
      else "Quarantine repair query"
      logger.warn(s"$operation was not accepted: ${rejected.reason}")
      completeRepairCycle(cycle)

    case QuarantinesLoaded(cycle, Success(RepairableQuarantines(faults, at, permit))) =>
      faults.headOption match {
        case None => completeRepairCycle(cycle)
        case Some(fault) =>
          logger.info(s"Rebuilding quarantined rollup ${fault.rollupId} from height " +
            s"${fault.genesisHeight}, attempt ${fault.attempts + 1} of $quarantineAttempts")
          beginRollupRepair(cycle, fault, at, permit)
      }

    case QuarantinesLoaded(cycle, Success(other)) =>
      logger.warn(s"Unexpected quarantine-list response in repair cycle ${cycle.id}: $other")
      completeRepairCycle(cycle)

    case QuarantinesLoaded(cycle, Failure(ex)) =>
      logger.warn(s"Could not read repairable quarantines: ${message(ex)}", ex)
      completeRepairCycle(cycle)

    case RollupRepairTimedOut(cycle, rollupId, at)
      if activeRepairCycle.contains(cycle) && repairWalkInFlight && !repairWalkTimedOut =>
      repairTimeoutTask = None
      repairWalkTimedOut = true
      val checkpoint = cycle.maintenanceTip.fold("")(_ =>
        " Canonical catch-up is resuming from the frozen checkpoint.")
      logger.error(s"Repair walk for quarantined rollup $rollupId at ${at.blockId}@${at.height} " +
        s"exceeded sync.quarantine.repairTimeout ($quarantineRepairTimeout).$checkpoint " +
        "The worker remains the only repair in flight; its eventual result must still pass the exact " +
        "cursor guard.")
      resumeMaintenanceCheckpoint(cycle)

    case _: RollupRepairTimedOut => ()

    case RollupRepaired(cycle, _, _, _, _) if !activeRepairCycle.contains(cycle) =>
      logger.debug(s"Ignoring result for completed repair cycle ${cycle.id}")

    case RollupRepaired(cycle, rollupId, at, permit, result) =>
      cancelRepairTimeout()
      repairWalkInFlight = false
      if (repairWalkTimedOut) {
        logger.warn(s"Repair result for rollup $rollupId completed after repair cycle ${cycle.id} " +
          s"timed out; publishing it against the original cursor ${at.blockId}@${at.height}")
      }
      result match {
        case Success(outcome) => publishRollupRepair(cycle, rollupId, at, permit, outcome)
        case Failure(ex) =>
          publishRollupRepair(cycle, rollupId, at, permit,
            RollupRepairResult.Failed(s"rebuild could not run: ${message(ex)}", retryable = true))
      }

    case RollupRepairPublished(cycle, _, _, _) if !activeRepairCycle.contains(cycle) =>
      logger.debug(s"Ignoring publication response for completed repair cycle ${cycle.id}")

    case RollupRepairPublished(cycle, _, _, Success(_: BlockCommitted)) =>
      completeRepairCycle(cycle)

    case RollupRepairPublished(cycle, rollupId, at, Success(rejected: BlockRejected)) =>
      logger.warn(s"Repair result for rollup $rollupId rebuilt at ${at.blockId}@${at.height} was not " +
        s"installed: ${rejected.reason}")
      completeRepairCycle(cycle)

    case RollupRepairPublished(cycle, rollupId, at, Success(other)) =>
      logger.warn(s"Unexpected repair publication response for rollup $rollupId rebuilt at " +
        s"${at.blockId}@${at.height}: $other")
      completeRepairCycle(cycle)

    case RollupRepairPublished(cycle, rollupId, at, Failure(ex)) =>
      logger.warn(s"Could not publish repair result for rollup $rollupId rebuilt at " +
        s"${at.blockId}@${at.height}: ${message(ex)}", ex)
      completeRepairCycle(cycle)

    // MarkReady may reply to ask-based callers; this producer needs no response.
    case _: SyncStatus => ()
    case _: BlockCommitted => ()
  }

  /** Continue the retained batch, or return to polling after the last fetched block. */
  private def continueCanonical(tip: Int): Unit =
    if (pending.nonEmpty) commitNext(tip)
    else {
      inFlight = false
      if (cursor.exists(_.height >= tip)) {
        committedSinceCheckpoint = 0
        syncHandler ! MarkReady
      } else self ! Tick
    }

  /**
   * A maintenance checkpoint freezes the producer, so it stays suppressed while a dictionary walk
   * runs: the two together would stop catch-up for the length of the walk. Live-tip quarantine
   * repair is not suppressed, because it freezes nothing.
   */
  private def maintenanceCheckpointDue(at: SyncCursor, tip: Int): Boolean =
    quarantineCheckpoints && quarantineAttempts > 0 && !rollupRepairing && !dictionaryRepairing &&
      at.height < tip && committedSinceCheckpoint >= checkpointInterval

  /**
   * Keep the canonical producer occupied while one repair is selected, rebuilt, and published.
   * Because no next commit can start, the exact cursor guard can accept a long repair during catch-up.
   */
  private def beginMaintenanceCheckpoint(tip: Int): Unit = {
    val cycle = startRepairCycle(Some(tip))
    (syncHandler ? GetRepairableQuarantines)
      .map(result => QuarantinesLoaded(cycle, Success(result)))
      .recover { case ex => QuarantinesLoaded(cycle, Failure(ex)) }
      .pipeTo(self)
  }

  private def publishRollupRepair(cycle: RepairCycle,
                                  rollupId: String,
                                  at: SyncCursor,
                                  permit: String,
                                  outcome: RollupRepairResult): Unit =
    (syncHandler ? RepairRollup(rollupId, at, outcome, permit))
      .map(result => RollupRepairPublished(cycle, rollupId, at, Success(result)))
      .recover { case ex => RollupRepairPublished(cycle, rollupId, at, Failure(ex)) }
      .pipeTo(self)

  private def beginRollupRepair(cycle: RepairCycle,
                                fault: QuarantineFault,
                                at: SyncCursor,
                                permit: String): Unit = {
    repairWalkInFlight = true
    repairWalkTimedOut = false
    repairTimeoutTask = Some(context.system.scheduler.scheduleOnce(quarantineRepairTimeout, self,
      RollupRepairTimedOut(cycle, fault.rollupId, at)))
    Future(new RollupRepair(nodeContext.getNodeApi, protocol,
      syncConfig.quarantineMaxTransforms).run(fault, at.height))(pollingContext)
      .map(result => RollupRepaired(cycle, fault.rollupId, at, permit, Success(result)))
      .recover { case ex => RollupRepaired(cycle, fault.rollupId, at, permit, Failure(ex)) }
      .pipeTo(self)
  }

  private def startRepairCycle(maintenanceTip: Option[Int]): RepairCycle = {
    nextRepairCycleId += 1L
    val cycle = RepairCycle(incarnation, nextRepairCycleId, maintenanceTip)
    rollupRepairing = true
    activeRepairCycle = Some(cycle)
    repairWalkInFlight = false
    repairWalkTimedOut = false
    cycle
  }

  private def cancelRepairTimeout(): Unit = {
    repairTimeoutTask.foreach(_.cancel())
    repairTimeoutTask = None
  }

  /** Resume a frozen batch once. A timed-out worker stays active but no longer owns the producer. */
  private def resumeMaintenanceCheckpoint(cycle: RepairCycle): Unit =
    cycle.maintenanceTip.foreach { tip =>
      committedSinceCheckpoint = 0
      continueCanonical(tip)
    }

  /** Resume a frozen catch-up batch only after this exact repair cycle accepts, refuses, or times out. */
  private def completeRepairCycle(cycle: RepairCycle): Unit =
    if (activeRepairCycle.contains(cycle)) {
      val alreadyResumed = repairWalkTimedOut
      cancelRepairTimeout()
      rollupRepairing = false
      activeRepairCycle = None
      repairWalkInFlight = false
      repairWalkTimedOut = false
      if (!alreadyResumed) resumeMaintenanceCheckpoint(cycle)
    }

  /**
   * The retry interval runs from when an attempt ended
   */
  private def completeDictionaryRepair(): Unit = {
    dictionaryRepairing = false
    lastDictionaryRepair = System.currentTimeMillis()
  }

  private def beginPoll(): Unit = {
    inFlight = true
    Future(pollCanonical())(pollingContext)
      .map(result => PollFinished(incarnation, result))
      .recover { case ex => PollFinished(incarnation, Failure(ex)) }
      .pipeTo(self)
  }

  /** Hand the next fetched block to the state owner and wait for its commit before the one after. */
  private def commitNext(tip: Int): Unit = pending.headOption match {
    case None =>
      inFlight = false
      self ! Tick
    case Some(block) =>
      pending = pending.tail
      inFlight = true
      (syncHandler ? ApplyBlock(block))
        .map(result => CommitFinished(incarnation, block, tip, Success(result)))
        .recover { case ex => CommitFinished(incarnation, block, tip, Failure(ex)) }
        .pipeTo(self)
  }

  /**
   * Get initial source for seed state. Checks committed state first in case
   * this is an actor restart.
   */
  private def establishSeed(): Future[RestoreOutcome] =
    (syncHandler ? GetCommittedState).flatMap {
      // The owner outlived this producer, so its state is ahead of any snapshot and restoring one
      // would discard everything committed since.
      case CommittedState(state) =>
        logger.info(s"Resuming from state the owner still holds at ${state.cursor.blockId}@" +
          s"${state.cursor.height} rather than restoring a snapshot")
        Future.successful(RestoreOutcome.Restored(state))
      case _ => restoreSnapshot().flatMap {
        case restored: RestoreOutcome.Restored => Future.successful(restored)
        case deferred: RestoreOutcome.Deferred => Future.successful(deferred)
        case RestoreOutcome.Absent => seedFromMinerDictionary()
      }
    }

  /**
   * Holds the current recovery rung after an unanswered question. The ticker retries, and the stall
   * counter escalates if it keeps happening, so no state is discarded to make progress.
   */
  private def deferStartup(reason: String): Unit = {
    inFlight = false
    val detail = s"Deferring synchronization startup: $reason"
    logger.warn(detail)
    recordStall(detail)
    syncHandler ! MarkStale(detail)
  }

  private def beginSeed(): Unit = {
    inFlight = true
    establishSeed()
      .map(state => StartupState(incarnation, Success(state)))
      .recover { case ex => StartupState(incarnation, Failure(ex)) }
      .pipeTo(self)
  }

  /**
   * The newest canonical snapshot, or why there is none.
   */
  private def restoreSnapshot(): Future[RestoreOutcome] =
    (snapshotActor ? RestoreLatest).flatMap {
      case SnapshotLoaded(Some(snapshot), _, _) =>
        (syncHandler ? RestoreCommittedState(snapshot.state, snapshot.recentCursors)).map {
          case _: BlockCommitted => RestoreOutcome.Restored(snapshot.state)
          case rejected: BlockRejected => throw new IllegalStateException(rejected.reason)
          case other => throw new IllegalStateException(s"Unexpected snapshot restore response $other")
        }
      case SnapshotLoaded(None, warning, true) =>
        Future.successful(RestoreOutcome.Deferred(
          warning.getOrElse("the snapshot store could not be read")))
      case SnapshotLoaded(None, warning, false) =>
        warning.foreach(logger.warn)
        Future.successful(RestoreOutcome.Absent)
      case other => Future.failed(new IllegalStateException(s"Unexpected snapshot response $other"))
    }

  /**
   * Seeds dictionary state from its indexed spend chain.
   * A bootstrap failure is stored on the seed while block and rollup sync remain available.
   */
  private def seedFromMinerDictionary(): Future[RestoreOutcome] =
    Future {
      if (!syncConfig.minerDictionaryBootstrap)
        Left("sync.minerDictionary.bootstrap is disabled, so the dictionary is not tracked")
      else {
        logger.info(s"Rebuilding Miner Dictionary state up to height ${firstHeight - 1}")
        new MinerDictionaryBootstrap(nodeContext.getNodeApi, protocol,
          syncConfig.minerDictionaryMaxTransforms).run(firstHeight - 1)
      }
    }(pollingContext).flatMap { rebuilt =>
      rebuilt.left.foreach { reason =>
        // Disabling it is a configuration choice, not a failure to chase.
        if (!syncConfig.minerDictionaryBootstrap) logger.info(reason)
        else logger.error(s"Miner Dictionary bootstrap failed: $reason. Mining and submission " +
          "continue; registering a new miner and raising commitment fraud proofs do not.")
      }
      seedCursor().flatMap { cursor =>
        val seed = CommittedSyncState(cursor, 0L, Map.empty, Map.empty, Map.empty,
          rebuilt.map(_.minerTree).getOrElse(lfsm.states.MinerDictionary.initialState(protocol.networkType)),
          rebuilt.toOption.flatMap(_.dataBoxToken), rebuilt.left.toOption)
        (syncHandler ? RestoreCommittedState(seed, Vector(cursor),
          rebuilt.toOption.map(_.propositions).getOrElse(Map.empty),
          markPropositionsBackfilled = rebuilt.isRight)).map {
          case _: BlockCommitted => RestoreOutcome.Restored(seed)
          case rejected: BlockRejected => throw new IllegalStateException(rejected.reason)
          case other => throw new IllegalStateException(s"Unexpected seed restore response $other")
        }
      }
    }

  /** The real header below the start height, so the seed can be snapshotted and revalidated later. */
  private def seedCursor(): Future[SyncCursor] =
    Future(source.headerAt(firstHeight - 1))(pollingContext).flatMap {
      case Success(header) => Future.successful(SyncCursor(header.height, header.id, header.parentId))
      case Failure(ex) => Future.failed(ex)
    }

  private def beginSnapshotRecovery(): Unit = {
    logger.warn("Reorganization exceeds the in-memory window; checking retained snapshots")
    restoreSnapshot()
      .map(state => RecoveryPrepared(incarnation, Success(state)))
      .recover { case ex => RecoveryPrepared(incarnation, Failure(ex)) }
      .pipeTo(self)
  }

  /**
   * Fetches the committed header, successor headers, and matching blocks as one canonical batch.
   *
   * Both indexed and node heights used to determine synchronicity and the next action.
   */
  private def pollCanonical(): Try[PollResult] =
    source.heights.flatMap { heights =>
      cursor match {
        case Some(at) if heights.chain < at.height =>
          Success(ForkDetected(at,
            s"node header height ${heights.chain} is below the committed height ${at.height}", heights))
        case Some(at) if heights.usable < at.height => Success(IndexBehind(at, heights))
        case Some(at) if nextHeight > heights.usable => revalidateTip(at, heights.usable)
        case _ if nextHeight > heights.usable => Success(AtTip(heights.usable))
        case _ => fetchBatch(heights)
      }
    }

  private def revalidateTip(at: SyncCursor, tip: Int): Try[PollResult] =
    if (System.currentTimeMillis() - lastTipCheck < tipRevalidation.toMillis) Success(AtTip(tip))
    else source.headerAt(at.height).map { canonical =>
      lastTipCheck = System.currentTimeMillis()
      if (canonical.id != at.blockId)
        ForkDetected(at, s"header changed from ${at.blockId} to ${canonical.id}",
          NodeHeights(math.max(tip, at.height), tip))
      else AtTip(tip)
    }

  private def fetchBatch(heights: NodeHeights): Try[PollResult] = {
    val tip = heights.usable
    val last = math.min(nextHeight + batchBlocks - 1, tip)
    cursor match {
      case Some(at) =>
        source.headerSlice(at.height, last).flatMap { headers =>
          headers.headOption match {
            case Some(committedHeader) if committedHeader.id != at.blockId =>
              Success(ForkDetected(at,
                s"header changed from ${at.blockId} to ${committedHeader.id}", heights))
            case Some(_) => source.blocksFor(headers.tail).map(BatchFetched(_, tip))
            case None => Failure(new NoSuchElementException(
              s"Canonical chain slice returned no header at committed height ${at.height}"))
          }
        }
      // Unreachable: the producer never polls before a seed establishes the cursor.
      // Reaching it would mean committing blocks onto no base.
      case None => Failure(new IllegalStateException(
        "Canonical polling began before synchronization was seeded"))
    }
  }

  /** Whether a faulted dictionary is due another bootstrap attempt. */
  private def dictionaryRepairDue: Boolean =
    syncConfig.minerDictionaryBootstrap && cursor.isDefined &&
      utils.Globals.syncView.canonical.available &&
      !utils.Globals.syncView.minerDictionary.available &&
      System.currentTimeMillis() - lastDictionaryRepair >= repairInterval.toMillis

  /**
   * Rebuilds faulted protocol state beside block production, each entity on its own gate so a
   * dictionary walk cannot hold up the rollup rebuild that recovers a payout.
   */
  private def beginRepairs(): Unit = {
    if (!dictionaryRepairing && dictionaryRepairDue) beginDictionaryRepair()
    if (!rollupRepairing && quarantineAttempts > 0 && cursor.isDefined &&
      utils.Globals.syncView.canonical.available) askForQuarantines()
  }

  private def beginDictionaryRepair(): Unit = {
    dictionaryRepairing = true
    (syncHandler ? GetMinerDictionaryRepairPermit)
      .map(result => DictionaryPermitLoaded(incarnation, Success(result)))
      .recover { case ex => DictionaryPermitLoaded(incarnation, Failure(ex)) }
      .pipeTo(self)
  }

  private def askForQuarantines(): Unit = {
    val cycle = startRepairCycle(None)
    (syncHandler ? GetRepairableQuarantines)
      .map(result => QuarantinesLoaded(cycle, Success(result)))
      .recover { case ex => QuarantinesLoaded(cycle, Failure(ex)) }
      .pipeTo(self)
  }

  private def beginFullRescan(): Unit = {
    logger.warn(s"Reorganization exceeds the retained window; rescanning from height $firstHeight")
    (syncHandler ? ResetSyncState)
      .map(result => ResetFinished(incarnation, Success(result)))
      .recover { case ex => ResetFinished(incarnation, Failure(ex)) }
      .pipeTo(self)
  }

  private def message(ex: Throwable): String =
    Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)

  private def failPoll(message: String, ex: Throwable): Unit = {
    inFlight = false
    // Discard blocks fetched from a chain that is no longer being followed.
    pending = Vector.empty
    val reason = s"$message: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"
    logger.error(reason, ex)
    recordStall(reason)
    syncHandler ! MarkStale(reason)
  }

  /**
   * Reports persistent failures at one cursor while retries continue.
   * Keyed on the committed height, so alternating failure shapes cannot reset the count forever.
   */
  private def recordStall(reason: String): Unit = {
    val height = cursor.map(_.height).getOrElse(nextHeight)
    if (!stalledAt.contains(height)) {
      stalledAt = Some(height)
      stalledAttempts = 0
      stalledSince = System.currentTimeMillis()
    }
    stalledAttempts += 1
    if (stalledAttempts >= retriesBeforeAlarm && stalledAttempts % retriesBeforeAlarm == 0) {
      val stalledFor = (System.currentTimeMillis() - stalledSince) / 1000
      logger.error(s"Synchronization has not advanced past height $height in $stalledAttempts " +
        s"attempts over ${stalledFor}s. Submissions, fraud proofs and payouts are stopped until it " +
        s"does. Last failure: $reason. Retries continue; check that the node is reachable, caught up, " +
        "and finished indexing.")
    }
  }

  private def clearStall(): Unit = {
    stalledAt = None
    stalledAttempts = 0
  }
}
