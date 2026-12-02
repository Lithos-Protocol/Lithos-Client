package transactions.rollups

import akka.actor.{Actor, ActorRef, Cancellable}
import akka.pattern.ask
import akka.util.Timeout
import configs.{NodeContext, StateConfig}
import lfsm.states.RollupMetadata
import org.ergoplatform.appkit.ErgoClient
import org.slf4j.{Logger, LoggerFactory}
import play.api.Configuration
import play.api.cache.SyncCacheApi
import play.api.libs.concurrent.InjectedActorSupport
import state.messages.MempoolMessages.MempoolRollupMetadata
import state.messages.SyncMessages._
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTxsDropped, PrepareBlockTxs, RequestBlockTxs}
import transactions.rollups.TransactionMessages.RollupTxType._
import transactions.rollups.TransactionMessages.{BatchAccepted, BuildBlockTxs, CandidateStubsBuilt, DropRollupStubs, EvaluationSet, FraudBatch, PublishedRollupMap, RollupBatch, RollupTxStub, RollupTxType}
import transactions.rollups.RollupProcessor._

import javax.inject.{Inject, Named}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success}

/** Owns pending rollup work, removes stale entries, and dispatches ready transaction stubs. */
class RollupProcessor @Inject()(config: Configuration, nodeContext: NodeContext,
                                cacheApi: SyncCacheApi,
                                @Named("sync-handler")        syncHandler:       ActorRef,
                                @Named("rollup-evaluator")    rollupEvaluator:   ActorRef,
                                @Named("transaction-engine") transactionEngine: ActorRef)
  extends Actor with InjectedActorSupport {

  implicit val timeout: Timeout     = Timeout(30.seconds)
  implicit val ec: ExecutionContext = context.dispatcher

  private val logger: Logger        = LoggerFactory.getLogger("RollupProcessor")

  private val nodeConfig: NodeContext        = nodeContext
  private val client: ErgoClient            = nodeConfig.getClient
  private val stateConfig: StateConfig      = new StateConfig(config)

  // ─── mutable state ────────────────────────────────────────────────────────

  /**
   * Map of rollupBlockId -> Seq[RollupTxStub] for all pending on-chain
   * transactions. Cleaned and extended on every PublishedRollupMap received.
   */
  private var pendingRollupTxs: Map[String, Seq[RollupTxStub]] = Map.empty

  /**
   * Whether a refresh within a block can bring rollup work into the served job: refreshes run, and
   * the pool adopts one for protocol work alone.
   */
  private val refreshesCarryRollups: Boolean = {
    val candidate = configs.CandidateConfig(config)
    candidate.mempoolRefreshMs > 0 && (candidate.refreshForProtocolTxs || candidate.minCandidateChangeRevenue == 0L)
  }

  private val rollupSourceConfig = configs.RollupSourceConfig(config)

  private val localMinerHash: Array[Byte] =
    try nodeConfig.getNodeWallet.contract.hashedPropBytes
    catch { case _: Throwable => Array.emptyByteArray }

  /** Which queued stubs the funded path leaves to this miner's own block for now. */
  private val candidateFirst = new CandidateFirst(
    logger,
    holdArrivals = refreshesCarryRollups,
    payoutBroadcastAfterBlocks = rollupSourceConfig.payoutBroadcastAfterBlocks,
    payoutBroadcastJitterBlocks = rollupSourceConfig.payoutBroadcastJitterBlocks,
    localMinerHash = localMinerHash)

  private var ticker: Option[Cancellable] = None

  // ─── lifecycle ────────────────────────────────────────────────────────────

  override def preStart(): Unit = {
    if (!stateConfig.disableTransforms.getOrElse(false)) {
      logger.info("RollupProcessor starting - processing pending transactions every 3 minutes")
      ticker = Some(
        context.system.scheduler.scheduleWithFixedDelay(35.seconds, 15.seconds, self, ProcessTransactions)(context.dispatcher)
      )
    } else {
      logger.info("RollupProcessor disabled via disableTransforms config")
    }
  }

  override def postStop(): Unit = ticker.foreach(_.cancel())

  // ─── receive ──────────────────────────────────────────────────────────────

  override def receive: Receive = {

    case ProcessTransactions =>
      // Collect only the first (highest-priority) stub from each rollup's Seq
      val headStubs: Seq[RollupTxStub] = pendingRollupTxs.values.flatMap(_.headOption).toSeq
      val fpHeads = pendingRollupTxs.values
        .filter(_.headOption.exists(_.txType == RollupTxType.NISPEvaluation))
        .filter(_.exists(_.fpInfo.isDefined))
        .map(_.filter(_.fpInfo.isDefined))
        .flatMap(_.headOption).toSeq
      // Separate by type; timed types sorted oldest-first by currentPeriod
      val nispSubmissions = headStubs.filter(_.txType == NISPSubmission).sortBy(_.currentPeriod)
      val transforms = headStubs.filter(s => s.txType == HoldingTransform || s.txType == EvalTransform)
        .sortBy(_.currentPeriod)
      val payouts         = headStubs.filter(_.txType == Payout)
        .sortBy(s => (s.payoutHeight.getOrElse(Int.MaxValue), s.rollupBlockId))
      val evaluations     = headStubs.filter(e => e.txType == NISPEvaluation && e.fpInfo.isEmpty).sortBy(_.currentPeriod)
      val fraudProofs     = fpHeads.sortBy(_.currentPeriod)
      // Priority order for the batch: submissions, fraud proofs, transforms, payouts

      // Filtered after heads are chosen: a held head holds its rollup, since what follows spends its output
      val batch   = RollupBatch((nispSubmissions ++ fraudProofs ++ transforms ++ payouts)
        .filter(candidateFirst.fundable).take(TX_BATCH_SIZE))

      // Evaluation tx stubs are sent to RollupEvaluator
      val evalSet = EvaluationSet(evaluations.take(EVAL_SET_SIZE))

      if (batch.stubs.nonEmpty)   transactionEngine ! batch
      if (evalSet.stubs.nonEmpty) rollupEvaluator   ! evalSet
      // Evaluation stubs are consumed on the send, because RollupEvaluator takes every set it is
      // given. The batch is not: RollupExecution refuses one while a batch is already running, so
      // its stubs are dropped only against a BatchAccepted. Dropping them here lost fraud proof
      // stubs outright, since nothing but a fresh evaluation cycle re-derives those.
      dropStubs(evalSet.stubs)

    case BatchAccepted(stubs) =>
      dropStubs(stubs)
    // One stub per fraudulent miner, all for the SAME rollup. Keying them by rollupBlockId collapsed
    // every miner but one, so a rollup with three fraudulent miners only ever slashed one of them.
    // Merged directly rather than through PublishedRollupMap, which would also spend a full sync
    // query re-validating entries the evaluator just derived from current state.
    case FraudBatch(fpStubs) =>
      logger.info(s"Merging ${fpStubs.size} fraud proof stub(s) for rollup " +
        s"${fpStubs.headOption.map(_.rollupBlockId).getOrElse("?")}")
      fpStubs.foreach(s => addRollupStubs(Map(s.rollupBlockId -> s)))
    // Prepare selected rollup work without dispatching its funded copies.
    case PrepareBlockTxs(blockHeight, limit, _) =>
      candidateFirst.candidateAsked(blockHeight)
      val chosen = chooseCandidateStubs(blockHeight, limit)
      if (chosen.nonEmpty) transactionEngine ! BuildBlockTxs(blockHeight, chosen, answer = false, limit = limit,
        reportTo = Some(self))

    // A refresh rebuilds from what is queued now; the engine reuses this height's bond reservations.
    case RequestBlockTxs(blockHeight, limit, refresh) =>
      val requester = sender()
      candidateFirst.candidateAsked(blockHeight)
      val chosen = chooseCandidateStubs(blockHeight, limit)

      // A refresh the pool will not adopt for rollup work alone carries nothing worth holding for
      if (chosen.isEmpty) requester ! BlockTxsReady(blockHeight, Seq.empty)
      else transactionEngine.tell(BuildBlockTxs(blockHeight, chosen, refresh = refresh, limit = limit,
        reportTo = Some(self).filter(_ => !refresh || refreshesCarryRollups)), requester)

    case CandidateStubsBuilt(blockHeight, tried, built) =>
      candidateFirst.built(blockHeight, tried, built, queued)

    // Nothing queued here is affected — the stubs were never dispatched — but RollupExecution may
    // be holding a wallet box for a submission it built into that package, so it has to be told.
    case dropped: CandidateTxsDropped =>
      transactionEngine ! dropped

    case DropRollupStubs(blockId, reason) =>
      pendingRollupTxs.get(blockId).foreach { stubs =>
        logger.warn(s"Discarding ${stubs.size} pending stub(s) for dropped rollup $blockId: $reason")
        pendingRollupTxs = pendingRollupTxs - blockId
      }
      candidateFirst.forgetRollup(blockId)

    // The height comes back with the sync state rather than being read in the handler. This actor
    // answers RequestBlockTxs, so a BlockchainContext opened on its own thread is a node round trip
    // in front of a miner assembling a block. Stubs are judged at the next block, where the node
    // validates anything sent now.
    case PublishedRollupMap(newEntries) =>
      (syncHandler ? GetSynced).mapTo[SyncMessage]
        .map(syncMsg => ProcessPublishedMap(syncMsg, newEntries, client.execute(_.getHeight) + 1))
        .onComplete {
          case Failure(ex) =>
            logger.error(s"RollupProcessor failed to query sync state: ${ex.getMessage}", ex)
          case Success(msg) =>
            self ! msg
        }

    // Preserve queued work when synchronization cannot provide a current rollup set.
    case ProcessPublishedMap(unavailable: SyncUnavailable, _, _) =>
      logger.warn(s"Keeping ${pendingRollupTxs.values.map(_.size).sum} pending stub(s) while " +
        s"synchronization is ${unavailable.status}")

    // Checked before the new entries arrive, so a stub carried by an earlier block is released only
    // once state past that block still shows it undone
    case ProcessPublishedMap(FullSync(rollups, projections), newEntries, height) =>
      cleanupRollupTxs(rollups, projections, height)
      candidateFirst.checked(height, queued)
      addRollupStubs(newEntries)
  }

  /** Removes dispatched stubs by both transaction type and fraud target. */
  private def dropStubs(dispatched: Seq[RollupTxStub]): Unit =
    dispatched.foreach { stub =>
      candidateFirst.forget(stub)
      pendingRollupTxs.get(stub.rollupBlockId).foreach { stubs =>
        val remaining = stubs.filterNot(s => s.txType == stub.txType && sameFraudTarget(s, stub))
        if (remaining.isEmpty)
          pendingRollupTxs = pendingRollupTxs - stub.rollupBlockId
        else
          pendingRollupTxs = pendingRollupTxs + (stub.rollupBlockId -> remaining)
      }
    }

  /**
   * Whether two stubs of the same type name the same fraud target. Always true for the four types
   * that carry no `fpInfo`, so they are still removed by type alone.
   */
  private def sameFraudTarget(a: RollupTxStub, b: RollupTxStub): Boolean =
    (a.fpInfo, b.fpInfo) match {
      case (Some(x), Some(y)) => x._1.sameElements(y._1)
      case (None, None) => true
      case _ => false
    }

  /**
   * Queued work in priority order, which preparation and the request have to agree on. More than
   * `limit`, because the engine builds until `limit` succeed and most stubs cannot be built at any
   * given moment; bounded so a long queue cannot hold up the block.
   */
  private def chooseCandidateStubs(blockHeight: Int, limit: Int): Seq[RollupTxStub] =
    if (limit <= 0) Seq.empty[RollupTxStub]
    else prioritise(pendingRollupTxs.values.flatMap(candidateHead).toSeq)
      .filter(candidateFirst.offerable(_, blockHeight))
      .take(math.min(TX_BATCH_SIZE, limit * CANDIDATE_ATTEMPTS_PER_SLOT))

  /** Whether a stub with this identity is still waiting to be sent. */
  private def queued(key: CandidateFirst.StubKey): Boolean =
    pendingRollupTxs.get(key.rollupBlockId).exists(_.exists(CandidateFirst.StubKey.of(_) == key))

  /**
   * A rollup's next spend: its first stub, or its first fraud proof when that stub belongs to the
   * evaluator. The same substitution the funded tick makes.
   */
  private def candidateHead(stubs: Seq[RollupTxStub]): Option[RollupTxStub] = stubs.headOption match {
    case Some(head) if head.txType == NISPEvaluation && head.fpInfo.isEmpty => stubs.find(_.fpInfo.isDefined)
    case head => head
  }

  /**
   * Priority order for this miner's own block. Submissions and fraud proofs first, since both are
   * time-boxed — a missed submission is a miner's whole claim on a rollup. Transforms and payouts
   * are on much longer clocks and lose nothing by riding the mempool instead.
   */
  private def prioritise(stubs: Seq[RollupTxStub]): Seq[RollupTxStub] = {
    val submissions = stubs.filter(_.txType == NISPSubmission).sortBy(_.currentPeriod)
    val fraudProofs = stubs.filter(s => s.txType == NISPEvaluation && s.fpInfo.isDefined).sortBy(_.currentPeriod)
    val transforms  = stubs.filter(s => s.txType == HoldingTransform || s.txType == EvalTransform).sortBy(_.currentPeriod)
    val payouts     = stubs.filter(_.txType == Payout)
      .sortBy(s => (s.payoutHeight.getOrElse(Int.MaxValue), s.rollupBlockId))
    submissions ++ fraudProofs ++ transforms ++ payouts
  }

  // ─── pending tx management ────────────────────────────────────────────────

  /**
   * Removes inactive rollups and stubs whose submission criteria no longer hold.
   */
  private def cleanupRollupTxs(rollups: Seq[(String, RollupMetadata)],
                               projections: Map[String, MempoolRollupMetadata],
                               executionHeight: Int): Unit = {
    val rawTrees = rollups

    // Projections arrive with the trees they belong to, so no second read can disagree with them.
    val memStates: Map[String, MempoolRollupMetadata] = rawTrees.flatMap { n =>
      projections.get(n._2.blockId).map(n._1 -> _)
    }.toMap

    val statesToRemove = memStates.filter(_._2.toBeRemoved)

    val updatedTrees: Seq[(String, RollupMetadata)] = rawTrees.map { t =>
      if (memStates.contains(t._1)) t._1 -> memStates(t._1).metadata else t
    }

    // Build the lookup map from trees not flagged for removal, keyed by blockId
    val syncedTrees: Map[String, RollupMetadata] =
      updatedTrees.filterNot(u => statesToRemove.contains(u._1))
                  .map(t => t._2.blockId -> t._2)
                  .toMap

    // Remove rollups that are no longer present in the synced trees
    pendingRollupTxs.keys.filterNot(syncedTrees.contains).toSeq.foreach { blockId =>
      logger.warn(s"Removing all pending stubs for rollup $blockId")
      pendingRollupTxs = pendingRollupTxs - blockId
    }

    // Validate remaining stubs against current on-chain criteria.
    // Both lookups below are unguarded `Map.apply`, which is safe only because the loop above has
    // just removed every key absent from `syncedTrees`. This runs on the mailbox, where a throw
    // restarts the actor and drops every queued stub including fraud proofs — so anything that
    // changes when or how keys leave `pendingRollupTxs` has to re-establish that guarantee.
    pendingRollupTxs.keys.toSeq.foreach { blockId =>
      val tree  = syncedTrees(blockId)
      val stubs = pendingRollupTxs(blockId)

      val validStubs = stubs.filter { stub =>
        val isValid = stub.validate(executionHeight, tree)
        if (!isValid)
          logger.warn(s"Removing stale [${stub.txType}] stub for rollup $blockId - criteria no longer met")
        isValid
      }

      if (validStubs.isEmpty) {
        logger.warn(s"All stubs removed for rollup $blockId - removing entry from pendingRollupTxs")
        pendingRollupTxs = pendingRollupTxs - blockId
      } else {
        pendingRollupTxs = pendingRollupTxs + (blockId -> validStubs)
      }
    }
  }

  /** Merges new stubs by rollup while suppressing duplicate transaction types. */
  private def addRollupStubs(newEntries: Map[String, RollupTxStub]): Unit = {
    newEntries.foreach { case (blockId, stub) =>
      pendingRollupTxs.get(blockId) match {
        case Some(existing) =>
          val isDuplicate = existing.exists(_.txType == stub.txType) &&
            !(stub.txType == RollupTxType.NISPEvaluation && stub.fpInfo.isDefined &&
              !existing.exists(_.fpInfo.exists(_._1 sameElements stub.fpInfo.get._1)))
          if (!isDuplicate) {
            pendingRollupTxs = pendingRollupTxs + (blockId -> (existing :+ stub))
            candidateFirst.arrived(stub)
          } else if (stub.txType == Payout && stub.payoutHeight.isDefined) {
            // Refresh payoutHeight if the rollup's EvalTransform confirmed after a mempool projection.
            val refreshed = existing.map { current =>
              if (current.txType == Payout && current.payoutHeight != stub.payoutHeight)
                current.copy(payoutHeight = stub.payoutHeight)
              else current
            }
            if (refreshed != existing) pendingRollupTxs = pendingRollupTxs + (blockId -> refreshed)
          }
        case None =>
          pendingRollupTxs = pendingRollupTxs + (blockId -> Seq(stub))
          candidateFirst.arrived(stub)
      }
    }
  }
}

object RollupProcessor {
  /** Maximum number of non-evaluation stubs dispatched to RollupExecution per tick. */
  private final val TX_BATCH_SIZE: Int  = 100

  /** Maximum number of NISPEvaluation stubs dispatched to RollupEvaluator per tick. */
  private final val EVAL_SET_SIZE: Int  = 20

  /** Stubs a candidate build may try for each transaction it is allowed to offer. */
  private final val CANDIDATE_ATTEMPTS_PER_SLOT: Int = 4

  /** Widened from `private` so the package's tests can drive a tick instead of waiting 3 minutes. */
  private[transactions] case object ProcessTransactions
  /** @param executionHeight the block a transaction sent now would be validated in */
  private case class  ProcessPublishedMap(syncMsg: SyncMessage, entries: Map[String, RollupTxStub],
                                          executionHeight: Int)
}
