package transactions.emissions

import akka.actor.{Actor, ActorRef, Cancellable}
import configs.{EmissionConfig, NodeContext}
import node.NodeApi
import org.ergoplatform.appkit.ErgoClient
import org.slf4j.{Logger, LoggerFactory}
import play.api.Configuration
import play.api.libs.concurrent.InjectedActorSupport
import transactions.candidate.BlockTxMessages
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTx, CandidateTxsDropped, PrepareBlockTxs, RequestBlockTxs}
import transactions.emissions.EmissionsCore._
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.InputUTXO

import scala.concurrent.duration._
import scala.concurrent.Future
import scala.collection.JavaConverters._
import scala.util.{Failure, Try}

/**
 * Owns the collateral queue: joining it with this miner's own funds, and driving it forward with
 * Activate and Clear. Mixed into the transaction engine, so it shares the rollup work's mailbox, but
 * keyed by queue position rather than rollup block id, and run whether or not this miner has rollups.
 *
 * Two timers, both broadcasting to the mempool: `collateralizeInterval` tops this miner's own
 * positions back up with Joins, `queueInterval` walks the head, Clearing duplicate-key boxes that
 * would stall it and Activating the rest. Broadcasting is what actually moves the queue;
 * [[RequestBlockTxs]] only guarantees the same work lands in a block this miner finds.
 */
trait EmissionsCore extends Actor with InjectedActorSupport {
  /** Config, node and wallet come from the engine this trait is mixed into. */
  protected def config: Configuration
  protected def emissionNodeContext: NodeContext
  protected def emissionWalletManager: ActorRef

  private val logger: Logger = LoggerFactory.getLogger("EmissionsCore")

  private val nodeConfig: NodeContext = emissionNodeContext
  private val client: ErgoClient = nodeConfig.getClient
  protected def emissionNodeApi: NodeApi = nodeConfig.getNodeApi
  private val emissionConfig: EmissionConfig = EmissionConfig(config)

  /** The emissions source's byte and cost allowance, which a bundle has to fit whole to be admitted. */
  private val emissionBudget: transactions.candidate.CandidateBudget =
    configs.CandidateConfig(config).limitsFor(configs.CandidateSourceConfig.Emissions).budget

  private val emissionWorker = context.system.dispatchers.lookup(configs.Contexts.key(configs.Contexts.EngineIo))

  /** Which side builds the queue head's Activates each block: the candidate first, then the funded pass. */
  private val queueOwnership = new QueueOwnership
  private val emissionPreparation = new transactions.candidate.CandidatePreparation(
    configs.BoundedWorkers(context.system)(configs.Contexts.EngineCandidate), self,
    queueOwnership.candidateStarted)
  private val emissionAlive = new java.util.concurrent.atomic.AtomicBoolean(true)
  private lazy val collateral = new transactions.engine.execution.CollateralExecution(
    emissionNodeContext, config, context.system, emissionWalletManager, () => emissionAlive.get()) {
    override protected def executionNode: NodeApi = emissionNodeApi
  }

  private val walletSelector = EngineFunding(emissionWalletManager, EngineFunding.askTimeout(config), context.dispatcher)
  private lazy val txs = new EmissionTransactions(
    nodeConfig.getNodeWallet, emissionNodeApi, emissionConfig, walletSelector, () => emissionAlive.get(),
    Some(new transactions.engine.EngineJoinGuard(emissionWalletManager, emissionNodeApi)),
    unlockWallet = () => nodeConfig.unlockNodeWallet())

  private var collateralizeTicker: Option[Cancellable] = None
  private var queueTicker: Option[Cancellable] = None

  /**
   * One lock for BOTH timers, not one each. Join, Activate and Clear all spend the emission box and
   * all chain off `emissionTip`, so two passes running at once build on the same tip and one of them
   * is a guaranteed double spend — taking every chained transaction behind it down with it. The
   * intervals make this collide on schedule: 120s and 600s coincide every 10 minutes.
   */
  private var spending: Boolean = false
  /** Written by queue passes, one at a time under `spending`. */
  @volatile private var keysProvisioned = false
  protected def executeEmission(intent: transactions.engine.EngineIntent): Future[Any] = {
    require(!spending, "an emission attempt is already running")
    spending = true
    Future {
      require(emissionAlive.get(), "emission attempt was superseded")
      intent match {
        case transactions.engine.EngineIntent.Join(request, _) => collateral.join(request)
        case transactions.engine.EngineIntent.Collateralize =>
          client.execute(ctx => txs.selfCollateralize(ctx,
            new transactions.engine.EngineBroadcast(emissionWalletManager, emissionNodeApi)))
        case transactions.engine.EngineIntent.Queue => client.execute { ctx =>
          // Until it succeeds once: derive the lender keys, so quotes count them as free. A failure
          // here costs only that, never the queue pass.
          if (!keysProvisioned) keysProvisioned = Try(txs.provisionLenderKeys(ctx)).getOrElse(false)
          val height = ctx.getHeight + 1
          // Activates this miner's own candidate holds for the block stay with it until they are
          // handed over; Clears are never held, so ordinary blocks still get this client's Clears.
          val activates = queueOwnership.fundedStarts(height)
          try {
            val spends = txs.fundedQueueSpends(ctx, height, emissionConfig.maxQueueSpends, activates)
            val result = sendQueue(ctx, spends)
            result.collectFirst { case (_, Failure(ex)) => ex }.foreach(throw _)
            result
          } finally queueOwnership.fundedFinished()
        }
        case _ => throw new IllegalArgumentException("unsupported emission intent")
      }
    }(emissionWorker)
  }
  protected def finishEmission(): Unit = { spending = false }

  /** Build the fee-less copies for one height, unless this source has nothing to offer. */
  private var candidateParent = ""
  private def startCandidateBuild(blockHeight: Int, limit: Int, replyTo: Option[ActorRef]): Unit = {
    val parent = candidateParent
    if (!emissionConfig.enabled || limit <= 0) emissionPreparation.answerEmpty(blockHeight, replyTo)
    else if (!emissionPreparation.start(blockHeight, replyTo)(candidateBundles(blockHeight, limit, parent)))
      logger.warn(s"Every engine candidate worker is busy; emissions offer nothing for block $blockHeight")
  }

  // ─── lifecycle ────────────────────────────────────────────────────────────

  abstract override def preStart(): Unit = {
    super.preStart()
    if (!emissionConfig.enabled) {
      logger.info("EmissionsCore disabled via emission.enabled")
    } else {
      logger.info(s"EmissionsCore starting - queue every ${emissionConfig.queueInterval}ms " +
        s"(max ${emissionConfig.maxQueueSpends} spends), autoCollateralize=" +
        s"${emissionConfig.autoCollateralize} every ${emissionConfig.collateralizeInterval}ms")

      // Both first passes wait rather than firing at startup: the node wallet has to be unlocked
      // and the client synced before a lender key can be derived, and a failed first pass is a
      // wasted round.
      queueTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
        firstDelay(emissionConfig.queueInterval), emissionConfig.queueInterval.milliseconds,
        self, DriveQueue)(context.dispatcher))

      // Offset from the queue timer so the two first passes do not land together — `firstDelay`
      // would otherwise put both at 60s, and one would immediately skip.
      if (emissionConfig.autoCollateralize)
        collateralizeTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
          firstDelay(emissionConfig.collateralizeInterval) + FirstPassStaggerMs.milliseconds,
          emissionConfig.collateralizeInterval.milliseconds,
          self, Collateralize)(context.dispatcher))
    }
  }

  abstract override def postStop(): Unit = {
    emissionAlive.set(false)
    collateralizeTicker.foreach(_.cancel())
    queueTicker.foreach(_.cancel())
    super.postStop()
  }

  // ─── receive ──────────────────────────────────────────────────────────────

  abstract override def receive: Receive = {
    val rest = super.receive
    emissionReceive(rest).orElse(emissionPreparation.receive).orElse(rest)
  }

  /**
   * Only the candidate path is handled here. Joins, queue passes and self-collateralization are
   * admitted by the engine as intents and reach this trait through [[executeEmission]]; the timers
   * below send the same messages the engine matches on. `rest` is the receive this trait is
   * stacked on, which a drop is passed on to.
   */
  private def emissionReceive(rest: Receive): Receive = {
    // ------------------------------------------------------------------
    // A block is being assembled — hand back fee-less copies
    // ------------------------------------------------------------------

    // The build for a height that can no longer land is forgotten, or it would be offered to a
    // later one. The drop is then passed on: the rollup candidates stacked beneath share this
    // mailbox and end their bond leases for that height on the same message.
    case dropped @ CandidateTxsDropped(blockHeight, _) =>
      emissionPreparation.drop(blockHeight)
      rest.applyOrElse(dropped, (_: Any) => ())

    case PrepareBlockTxs(blockHeight, limit, parent) =>
      candidateParent = parent
      startCandidateBuild(blockHeight, limit, None)

    case RequestBlockTxs(blockHeight, limit, refresh) =>
      val replyTo = sender()
      // Refresh requests rebuild the queue spends from the current emission tip.
      emissionPreparation.preparedFor(blockHeight).filterNot(_ => refresh) match {
        case Some(bundles) => replyTo ! BlockTxsReady(blockHeight, bundles)
        case None => startCandidateBuild(blockHeight, limit, Some(replyTo))
      }

  }

  /**
   * Builds fee-less queue spends from confirmed state on the candidate worker, reading no actor
   * state beyond the atomics in `queueOwnership`. The bundle carries no mempool ancestor: its spends
   * either stand alone or supersede the pending chain.
   */
  private def candidateBundles(blockHeight: Int, limit: Int, parent: String): Seq[transactions.candidate.CandidateBundle] =
    try {
      require(emissionAlive.get(), "emission engine attempt was superseded")
      client.execute(ctx => candidateBundlesAt(ctx, blockHeight, limit, parent))
    } finally queueOwnership.candidateFinished(blockHeight)

  private def candidateBundlesAt(ctx: org.ergoplatform.appkit.BlockchainContext,
                                 blockHeight: Int, limit: Int, parent: String): Seq[transactions.candidate.CandidateBundle] = {
    val (hold, fundedOwns) = queueOwnership.candidateView(blockHeight)
    val tracked = nodeConfig.candidateTracker.flatMap(_.at(blockHeight - 1, parent, scala.concurrent.duration.Duration(150, "ms")))
    if (tracked.nonEmpty) require(ctx.getHeight == blockHeight - 1 &&
      lithosdex.v2.LD2CandidateContext.parentId(ctx) == parent, "emission candidate parent changed")
    val (choice, spends) = txs.candidateQueueSpends(ctx, blockHeight, limit, hold, fundedOwns, tracked)
    queueOwnership.candidateDecided(blockHeight, choice.hold)
    // Refreshes repeat every few seconds, so only the first handover at a height runs a pass: a
    // failing funded pass then retries once a block rather than on every refresh.
    if (choice.driveFunded && queueOwnership.release(blockHeight)) {
      logger.info(s"Block $blockHeight hands the Activates at the queue head to the funded pass")
      self ! DriveQueue
    }
    if (spends.isEmpty) Seq.empty[transactions.candidate.CandidateBundle]
    else {
      val own = spends.map(s =>
        CandidateTx.signed(s.tx, if (s.kind == EmissionSpend.Clear) CandidateTx.Clear else CandidateTx.Activate))
      // Each spend depends only on those before it, so the longest prefix within the allowance is
      // still a valid chain, where the whole walk over it would be refused, Clears and all.
      val fits = own.scanLeft((0L, 0L)) { case ((bytes, cost), tx) => (bytes + tx.sizeBytes, cost + tx.cost) }
        .tail.takeWhile { case (bytes, cost) => bytes <= emissionBudget.maxBytes && cost <= emissionBudget.maxCost }
        .size
      if (fits < own.size)
        logger.warn(s"The emissions source's ${emissionBudget.maxBytes}-byte, ${emissionBudget.maxCost}-cost " +
          s"allowance holds $fits of ${own.size} queue spends for block $blockHeight; raise its maxBytes " +
          "or maxCost, or lower its maxTxs or emission.candidateActivates")
      if (fits == 0) Seq.empty[transactions.candidate.CandidateBundle]
      else Seq(transactions.candidate.CandidateBundle(own.take(fits).toVector,
        if (choice.supersedes.isEmpty) Seq.empty
        else Seq(BlockTxMessages.Supersede(choice.supersedes))))
    }
  }

  // ─── private helpers ──────────────────────────────────────────────────────

  private def sendQueue(ctx: org.ergoplatform.appkit.BlockchainContext,
                        spends: Seq[EmissionSpend]): Seq[(String, Try[String])] = {
    val allReservations = spends.flatMap(_.reservations)
    val finalChange =
      try spends.lastOption.toSeq.flatMap(_.tx.getOutputsToSpend.asScala).map(InputUTXO(_))
        .filter(box => nodeConfig.getNodeWallet.signableTrees.contains(box.contract.ergoTreeHex))
      catch {
        case ex: Throwable =>
          allReservations.foreach(_.release())
          throw ex
      }

    var stopped = false
    var attempted = Vector.empty[(String, Try[String])]
    spends.zipWithIndex.foreach { case (spend, idx) =>
      if (!stopped) {
        val result = Try {
          // A spend can own both ordinary wallet funding and actor-held change from its parent.
          // The engine pins the entire funding set before contacting the node.
          new transactions.engine.EngineBroadcast(emissionWalletManager, emissionNodeApi)
            .send(spend.tx, spend.reservations, "emission:" + CandidateTx.txId(spend.tx), () => emissionAlive.get())
            .requireAccepted()
        }
        attempted :+= spend.kind -> result
        if (result.isFailure) {
          stopped = true
          spends.drop(idx + 1).flatMap(_.reservations).foreach(_.release())
        }
      }
    }
    if (!stopped && finalChange.nonEmpty) walletSelector.giveBack(finalChange)
    attempted
  }

  /** Hold the first pass back, but never longer than the timer's own interval. */
  private def firstDelay(interval: Int): FiniteDuration =
    math.min(interval.toLong, FirstPassDelayMs).milliseconds
}

object EmissionsCore {

  /** Delay before the first pass of either timer, so the node wallet has time to unlock. */
  private[transactions] final val FirstPassDelayMs = 60000L

  /** Gap between the two timers' first passes, so they do not both fire at FirstPassDelayMs. */
  private[transactions] final val FirstPassStaggerMs = 30000L

  /** Widened from `private` so the package's tests can drive a tick instead of waiting minutes. */
  private[transactions] case object Collateralize
  private[transactions] case object DriveQueue

}
