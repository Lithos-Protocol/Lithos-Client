package mining

import akka.actor.{Actor, ActorRef, Cancellable, Props}
import configs.{CandidateConfig, Contexts}
import evaluation.NTable
import lfsm.LFSMHelpers
import mining.LithosPool._
import mining.MiningMessages._
import mutations.NodeWallet
import nisp.{NISPDatabase, SuperShare}
import node.model.NodeInfo
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.HeaderWithoutPowSerializer
import org.ergoplatform.appkit.ErgoClient
import org.slf4j.LoggerFactory
import scorex.crypto.hash.Blake2b256
import scorex.utils.Ints
import state.messages.StateFrameMessages.CheckBlock
import stratum.BlockTemplate
import stats.{ActiveStratumJob, BlockPackageView, StratumDifficulty}
import stats.StatsCollector.StratumObserved
import stratum.data.{MiningCandidate, Options}
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.rollups.{CommitmentSchedule, CommitmentTransactions, DataBoxSource}
import utils.Globals

import java.util.UUID
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/** Coordinates mining jobs with separate workers for candidate requests, chain polling and solved blocks. */
class LithosPool(options: Options,
                 useCollateral: Boolean,
                 client: ErgoClient,
                 prover: NodeWallet,
                 apiKey: String,
                 reducedShareMessages: Boolean,
                 reductionMultiplier: Int,
                 nispDB: NISPDatabase,
                 stateFrame: ActorRef,
                 forceConfigDiff: Boolean,
                 diffRefreshInterval: Int,
                 candidateConfig: CandidateConfig = CandidateConfig.Default,
                 txSources: Seq[CandidateSource] = Seq.empty,
                 statsCollector: Option[ActorRef] = None,
                 statsRefreshIntervalMs: Int = configs.StatsConfig.Default.refreshIntervalMs) extends Actor {

  private val logger = LoggerFactory.getLogger("LithosPool")
  private implicit val ec: ExecutionContext = context.dispatcher
  private val candidateEc = context.system.dispatchers.lookup(Contexts.key(Contexts.CandidateIo))
  private val controlEc = context.system.dispatchers.lookup(Contexts.key(Contexts.MiningControlIo))
  private val backgroundEc = context.system.dispatchers.lookup(Contexts.key(Contexts.Database))
  private val incarnation = UUID.randomUUID()

  protected def createJobManager(): ActorRef = context.actorOf(Props(new LithosJobManager(options, statsCollector)), "job-manager")
  private val solutionStatistics = new stats.LocalMiningStats("solutions")
  lazy val jobManagerActor: ActorRef = createJobManager()

  /** Dependency seams keep the production handshake testable without Globals or live HTTP. */
  protected lazy val nodeInterface: MiningNodeInterface = new MiningNodeInterface(options.nodeApiUrl)
  protected def createCandidateBuilder(): Option[ActorRef] =
    if (useCollateral) Some(context.actorOf(Props(new CandidateBuilder(
      client, prover, Globals.getNodeConfig.getNodeApi, candidateConfig, txSources, Globals.getNodeConfig.candidateTracker)), "candidate-builder"))
    else None
  lazy val candidateBuilder: Option[ActorRef] = createCandidateBuilder()
  protected def nowNanos(): Long = System.nanoTime()

  private lazy val commitments = new CommitmentTransactions(Globals.getNodeConfig, DataBoxSource.Stored)
  private val connections = mutable.HashMap.empty[String, ActorRef]
  private var pollTicker: Option[Cancellable] = None
  private var diffTicker: Option[Cancellable] = None
  private var candidateTimer: Option[Cancellable] = None
  private var tau = BigInt(options.tau)
  private var refreshingDifficulty = false
  /** The commitment list as last read, for display; never consulted when choosing `tau`. */
  private var schedule: Option[CommitmentSchedule] = None
  private var readingCommitments = false
  private var tip: Option[ChainTip] = None
  private var protocolVersion = options.data.protocolVersion
  private var observing: Option[UUID] = None
  private var observationRequired = true
  /** Set while the node reports mining disabled: when that error was last logged. */
  private var notMiningReportedAt: Option[Long] = None
  /** The last chain a candidate request was overtaken on. */
  private var overtakenOn: Option[ChainTip] = None
  private var blockPackage: Option[BlockPackage] = None
  private var collectingAdditions = false
  private var activeRequest: Option[CandidateRequest] = None
  private var publishing: Option[(CandidateRequest, MiningCandidate, Option[CandidateMaterialized])] = None
  private var statsTicker: Option[Cancellable] = None
  private var statsSequence = 0L
  private var activeStatsJob: Option[ActiveStratumJob] = None
  private var servedCandidate: Option[CandidateIdentity] = None
  private var servedWork: Option[(String, String)] = None
  private var publishedGenesis: Option[(ChainTip, String)] = None
  private var extrasRejected: Option[(ChainTip, String)] = None
  private var rejectedGenesis = Set.empty[String]
  private var rebuilds = 0
  private var leftOutRebuilds = 0
  private var genesisDeadline = 0L
  private var lastRefreshAt = 0L
  /** When the node was last asked for this job's candidate, which paces `cacheRefreshMs`. */
  private var lastCandidateCallAt = 0L
  private var servedRevenue = 0L
  /** The served package's contributing sources, and those that had not answered when it was assembled. */
  private var servedSources = Set.empty[String]
  private var servedLate = Set.empty[String]
  /** The served package's rollup and emission transaction ids. */
  private var servedProtocol = Set.empty[String]
  private val hasPackageSources = candidateConfig.blockTransactions && txSources.exists { source =>
    val limits = candidateConfig.limitsFor(source.name)
    limits.enabled && limits.maxTxs > 0
  }
  private var cacheDirty = true
  private var restoreGenesis = false

  // One useful solution per work message is sufficient. The bound covers the job manager's
  // retained job window; a flood cannot create an unbounded HTTP queue.
  private var submitting: Option[SolutionWork] = None
  private var solutionQueue = Vector.empty[SolutionWork]

  override def preStart(): Unit = {
    NTable.lookUp(1)
    jobManagerActor
    candidateBuilder
    self ! PollBlockTemplate
    pollTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
      options.blockRefreshInterval.milliseconds, options.blockRefreshInterval.milliseconds,
      self, PollBlockTemplate))
    diffTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
      diffRefreshInterval.milliseconds, diffRefreshInterval.milliseconds, self, RefreshDifficulty))
    statsCollector.foreach { _ =>
      readCommitments()
      publishStats()
      statsTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
        statsRefreshIntervalMs.milliseconds, statsRefreshIntervalMs.milliseconds, self, PublishStats))
    }
  }

  override def postStop(): Unit = {
    pollTicker.foreach(_.cancel())
    diffTicker.foreach(_.cancel())
    candidateTimer.foreach(_.cancel())
    statsTicker.foreach(_.cancel())
    publishStats(stopped = true)
  }

  override def receive: Receive = {
    case PublishStats => publishStats()
    case JobManagerStopped if sender() == jobManagerActor =>
      activeStatsJob = None
      publishStats()
    case PollBlockTemplate => observeChain()
    case ChainObserved(id, result) if observing.contains(id) =>
      observing = None
      result match {
        case Success(info) =>
          if (notMiningReportedAt.nonEmpty) logger.info("The node now reports mining enabled; resuming work")
          notMiningReportedAt = None
          acceptObservation(info)
          driveCandidate()
        case Failure(ex: NodeNotMining) =>
          observationRequired = true
          if (notMiningReportedAt.forall(nowNanos() - _ >= NotMiningReportInterval.toNanos)) {
            notMiningReportedAt = Some(nowNanos())
            logger.error(ex.getMessage)
          }
        case Failure(ex) =>
          observationRequired = true
          logger.warn(s"Cannot refresh mining chain state: ${ex.getMessage}; retaining existing work")
      }

    case BlockPackageReady(pkg, collecting, refreshed) =>
      if (tip.contains(ChainTip(pkg.blockHeight, pkg.parentId)) &&
        rejectedGenesis.size <= MaxRebuildsPerBlock &&
        !rejectedGenesis.contains(pkg.collateral.txId) &&
        blockPackage.forall(p => p.collateral.txId != pkg.collateral.txId || pkg.revision >= p.revision)) {
        val sameGenesis = servedCandidate.exists(_.sameGenesis(pkg.identity))
        val gain = pkg.revenue - servedRevenue
        val judged = refreshed && !cacheDirty && sameGenesis
        // A source late for this refresh whose transactions the served job carries would lose them, and a
        // source late for the served job that this refresh brings back is worth more than its ERG says
        val dropped = pkg.late.intersect(servedSources)
        val recovered = servedLate.intersect(pkg.sources)
        val settlementRecovered = pkg.settlementRecovery && gain >= 0 &&
          servedProtocol.subsetOf(pkg.protocolTxs) &&
          pkg.blockTxs.exists(_.kind == transactions.batching.lithosdex.LD2ArbSource.SettlementKind)
        // Rollup and emission work earns nothing, so no revenue gain can reflect it
        val newProtocol = (pkg.protocolTxs -- servedProtocol).size
        val protocolGain = candidateConfig.refreshForProtocolTxs && newProtocol >= candidateConfig.minNewProtocolTxs
        if (judged && dropped.nonEmpty) {
          logger.warn(s"Keeping published package for block ${pkg.blockHeight}: it carries work from " +
            s"${dropped.mkString(", ")}, which did not answer the refresh")
        } else if (!judged || settlementRecovered || recovered.nonEmpty || candidateConfig.minCandidateChangeRevenue == 0L ||
          gain >= candidateConfig.minCandidateChangeRevenue || protocolGain) {
          // Taken when it is the first package for a height, a new genesis or a dirty node cache, or
          // when the refresh gains enough revenue, enough rollup or emission transactions, or brings
          // back a source that was late for the served package.
          blockPackage = Some(pkg)
          collectingAdditions = collecting
          logger.info(s"Ready: ${pkg.describe} with" +
            s" txSize: ${pkg.collateral.txBytes.length} and collatBytes: " +
            s"${pkg.collateral.collateralBoxBytes.length}${pkg.elapsedTime.getOrElse("")}")
          driveCandidate(refreshMempool = refreshed && candidateConfig.minCandidateChangeRevenue == 0L)
        } else {
          // If logBudgets is on, we can log every candidate package. Otherwise we'll only log
          // when they are relevant.
          if(candidateConfig.logBudgets) {
            logger.info(s"Ready: ${pkg.describe} with" +
              s" txSize: ${pkg.collateral.txBytes.length} and collatBytes: " +
              s"${pkg.collateral.collateralBoxBytes.length}${pkg.elapsedTime.getOrElse("")}")
          }
          logger.info(s"Keeping published package for block ${pkg.blockHeight}: " +
            s"Not enough additional revenue $gain/${candidateConfig.minCandidateChangeRevenue} nanoERG" +
            (if (candidateConfig.refreshForProtocolTxs)
              s" or new protocol transactions $newProtocol/${candidateConfig.minNewProtocolTxs}" else ""))
        }
      }

    case CandidateFetched(id, result) if activeRequest.exists(_.id == id) =>
      val request = activeRequest.get
      activeRequest = None
      if (result.isSuccess) context.system.eventStream.publish(transactions.engine.PublicTxRetry.CandidateBuilt)
      admitCandidate(request, result)

    case CandidateExpired(id) if activeRequest.orElse(publishing.map(_._1)).exists(_.id == id) =>
      val request = activeRequest.orElse(publishing.map(_._1)).get
      if (request.hasExtras && current(request)) {
        rejectExtras(request, "candidate request exceeded its publication deadline")
        invalidateCachedJob()
        driveCandidate()
      }

    case NewJobAvailable(template, publication) if sender() == jobManagerActor =>
      publishing.filter { case (request, candidate, _) =>
        publication.contains(publicationFor(request)) &&
          work(candidate) == work(template.candidate)
      }.foreach { case (request, _, materialized) =>
        candidateTimer.foreach(_.cancel())
        candidateTimer = None
        publishing = None
        if (current(request) && !expired(request)) recordPublication(request, template, materialized)
        else {
          if (current(request) && expired(request)) rejectExtras(request, "job publication missed its deadline")
          invalidateCachedJob()
        }
        driveCandidate()
      }

    case TemplateRejected(publication) if publishing.exists { case (request, _, _) =>
      publication == publicationFor(request)
    } =>
      publishing.foreach { case (request, _, _) =>
        if (request.hasExtras && current(request)) rejectExtras(request, "job manager refused augmentation")
      }
      publishing = None
      invalidateCachedJob()
      observationRequired = true
      observeChain()
    case true | false => ()

    case GetJobManager => sender() ! jobManagerActor
    case MinerConnected(id, connection) => connections.put(id, connection)
    case MinerDisconnected(id) => connections.remove(id)
    case RequestSubscription => jobManagerActor.forward(RequestSubscription)
    case share: ProcessShare => jobManagerActor.forward(share)

    case accepted: ShareAccepted =>
      if (accepted.isBlock) enqueueSolution(accepted)
      if (accepted.isSuperShare) run(backgroundEc)(saveSuperShare(accepted))(BackgroundDone.apply)

    case SolutionSubmitted(id, result) if submitting.exists(_.id == id) =>
      val submitted = submitting.get
      submitting = None
      if (statsCollector.isDefined) solutionStatistics.add(if (result.getOrElse(false)) "nodeAccepted" else "nodeRejectedOrFailed")
      if (result.getOrElse(false)) {
        submitted.collateralId.foreach(id => candidateBuilder.foreach(_ ! CollateralSpent(id)))
        logger.info(s"Block solution submitted for ${submitted.key._1}${timing("solutionMs", submitted.startedAt)}")
      } else logger.warn(s"Block solution failed for ${submitted.key._1}: ${result.failed.toOption.map(_.getMessage).getOrElse("node refused solution")}")
      observationRequired = true
      startSolution()
      observeChain()

    case RefreshDifficulty if !refreshingDifficulty =>
      refreshingDifficulty = true
      val currentTau = tau
      run(backgroundEc)(commitments.committedTau(currentTau).get)(DifficultyRead(incarnation, _))
      readCommitments()
    case CommitmentsRead(id, result) if id == incarnation =>
      readingCommitments = false
      result match {
        case Success(read) => schedule = Some(read)
        case Failure(ex) => logger.debug(s"Could not read the commitment list for statistics: ${ex.getMessage}")
      }
    case DifficultyRead(id, result) if id == incarnation =>
      refreshingDifficulty = false
      result match {
        case Success(next) if !forceConfigDiff => tau = next
        case Failure(ex) => logger.warn(s"Cannot refresh mining difficulty: ${ex.getMessage}")
        case _ => ()
      }
    case BackgroundDone(Failure(ex)) => logger.warn(s"Super-share worker unavailable: ${ex.getMessage}")
    case _: ChainObserved | _: CandidateFetched | _: CandidateExpired | _: SolutionSubmitted |
         _: DifficultyRead | _: CommitmentsRead | RefreshDifficulty | _: BackgroundDone => ()
  }

  /** Dispatch rejection is an ordinary completion, so saturation cannot restart the mailbox. */
  private def run[A](worker: ExecutionContext)(body: => A)(completed: Try[A] => Any): Unit =
    Try(Future(Try(body))(worker).foreach(result => self ! completed(result)))
      .failed.foreach(ex => self ! completed(Failure(ex)))

  private def observeChain(): Unit = if (observing.isEmpty) {
    val id = UUID.randomUUID()
    observing = Some(id)
    val node = nodeInterface
    val nodeUrl = options.nodeApiUrl
    run(controlEc) {
      val info = node.info()
      if (!info.isMining) throw new NodeNotMining(nodeUrl)
      chainTip(info)
      require(info.parameters != null && info.parameters.blockVersion > 0, "node has no mining parameters")
      info
    }(ChainObserved(id, _))
  }

  /**
   * Apply a chain observation. A new tip discards every package, publication record and rejection
   * from the old height, because none of them describe work that can still be mined.
   */
  private def acceptObservation(info: NodeInfo): Unit = {
    val observed = chainTip(info)
    protocolVersion = info.parameters.blockVersion
    options.data.protocolVersion = protocolVersion
    options.data.chainDifficulty = info.difficulty.getOrElse(BigInt(0)).bigInteger
      .multiply(java.math.BigInteger.valueOf(options.difficultyMultiplier))
    observationRequired = false
    if (!tip.contains(observed)) {
      tip = Some(observed)
      blockPackage = None
      collectingAdditions = false
      publishedGenesis = None
      extrasRejected = None
      rejectedGenesis = Set.empty
      rebuilds = 0
      leftOutRebuilds = 0
      genesisDeadline = nowNanos() + candidateConfig.genesisWaitMs.milliseconds.toNanos
      lastRefreshAt = nowNanos()
      servedRevenue = 0L
      servedSources = Set.empty
      servedLate = Set.empty
      servedProtocol = Set.empty
      invalidateCachedJob()
      candidateBuilder.foreach(_ ! ChainAdvanced(observed.height, observed.parentId))
      stateFrame ! CheckBlock
    }
  }

  /** Selects current work or waits within the genesis deadline. Rejected additions fall back to genesis. */
  private def desired: Option[(CandidateIdentity, Option[BlockPackage])] = tip.flatMap { chain =>
    blockPackage.filterNot(candidate => rejectedGenesis.contains(candidate.collateral.txId)) match {
      case Some(pkg) if candidateConfig.waitForBlockPackage && collectingAdditions &&
        !publishedGenesis.contains(chain -> pkg.collateral.txId) && nowNanos() < genesisDeadline => None
      case Some(pkg) =>
        val carriesExtras = pkg.blockTxs.nonEmpty &&
          (candidateConfig.waitForBlockPackage || publishedGenesis.contains(chain -> pkg.collateral.txId)) &&
          !extrasRejected.contains(chain -> pkg.collateral.txId) && !restoreGenesis
        val selected = if (carriesExtras) pkg else pkg.withoutBlockTxs.copy(revision = 0)
        Some(selected.identity -> Some(selected))
      case None if candidateBuilder.isDefined && nowNanos() < genesisDeadline => None
      case None => Some(CandidateIdentity(chain.height, chain.parentId, "", 0) -> None)
    }
  }

  /**
   * Issue at most one candidate request. Candidate calls mutate the node's cached mining work, so
   * they are serialised here rather than overlapped, and a found block always takes precedence.
   */
  private def driveCandidate(refreshMempool: Boolean = false): Unit = {
    if (observationRequired || activeRequest.nonEmpty || publishing.nonEmpty || submitting.nonEmpty ||
      solutionQueue.nonEmpty) return
    desired.foreach { case (identity, pkg) =>
      val refresh = refreshMempool || (candidateConfig.mempoolRefreshMs > 0 &&
        nowNanos() - lastRefreshAt >= candidateConfig.mempoolRefreshMs.milliseconds.toNanos)
      val refreshPackage = refresh && !refreshMempool && hasPackageSources && pkg.nonEmpty &&
        !extrasRejected.contains(ChainTip(identity.height, identity.parentId) -> identity.genesisId)
      val renew = cacheDirty || !servedCandidate.contains(identity) || (refresh && !refreshPackage)
      // The node swaps a 60 s old candidate for its own, so the served package is re-sent before then
      val keepAlive = !renew && nowNanos() - lastCandidateCallAt >= candidateConfig.cacheRefreshMs.milliseconds.toNanos
      if (!cacheDirty && servedCandidate.contains(identity) && refreshPackage) {
        lastRefreshAt = nowNanos()
        candidateBuilder.foreach(_ ! RefreshBlockPackage(identity))
      } else if (renew || keepAlive) {
        if (renew) lastRefreshAt = nowNanos()
        lastCandidateCallAt = nowNanos()
        val request = CandidateRequest(UUID.randomUUID(), identity, pkg, protocolVersion, nowNanos(), keepAlive)
        activeRequest = Some(request)
        if (request.hasDeadline) candidateTimer = Some(context.system.scheduler.scheduleOnce(
          candidateConfig.blockTxTimeout.milliseconds, self, CandidateExpired(request.id)))
        val node = nodeInterface
        run(candidateEc)(fetch(node, request, apiKey))(CandidateFetched(request.id, _))
      }
    }
  }

  /**
   * Whether this request still describes work worth publishing. Height alone is not enough: a
   * same-height reorg or a replacement genesis changes the identity while the number stays put.
   */
  private def current(request: CandidateRequest): Boolean =
    tip.contains(request.chain) && request.version == protocolVersion && (request.pkg match {
      case None => desired.exists(_._1.genesisId.isEmpty)
      case Some(pkg) => blockPackage.exists { latest =>
        latest.collateral.txId == pkg.collateral.txId &&
          !rejectedGenesis.contains(pkg.collateral.txId) &&
          (!request.hasExtras || (latest.identity == request.identity &&
            !extrasRejected.contains(request.chain -> pkg.collateral.txId)))
      }
    })

  /**
   * Decide what to do with a returned candidate. The deadline is enforced here as well as by the
   * timer, so a collection that completes late cannot restore extras that were already rejected.
   */
  private def admitCandidate(request: CandidateRequest, result: Try[Fetched]): Unit = {
    if (!current(request)) {
      // Only the package moved during a re-send: the served job stays with miners until the newer one
      // is published, rather than being withdrawn first
      if (request.keepAlive && tip.contains(request.chain) && request.version == protocolVersion &&
        servedCandidate.contains(request.identity)) {
        candidateTimer.foreach(_.cancel())
        candidateTimer = None
        driveCandidate()
        return
      }
      invalidateCachedJob()
      restoreGenesis = !candidateConfig.waitForBlockPackage
      driveCandidate()
      return
    }
    result match {
      case Success(fetched) if fetched.chain != request.chain || fetched.version != request.version =>
        invalidateCachedJob()
        observationRequired = true
        observeChain()
      case Success(_) if expired(request) =>
        rejectExtras(request, "candidate completed after its publication deadline")
        invalidateCachedJob()
        driveCandidate()
      case Success(fetched) if request.pkg.exists(pkg =>
        fetched.materialized.exists(_.unproven.contains(pkg.collateral.txId))) =>
        val pkg = request.pkg.get
        fetched.materialized.foreach(recordMaterialization(_, request.pkg))
        logger.warn(s"Node omitted genesis ${pkg.collateral.txId.take(8)} at block ${pkg.blockHeight}; " +
          s"skipping collateral ${pkg.collateral.collateralId.take(8)} and rebuilding")
        rejectedGenesis += pkg.collateral.txId
        blockPackage = None
        if (rebuilds < MaxRebuildsPerBlock) {
          rebuilds += 1
          genesisDeadline = nowNanos() + candidateConfig.genesisWaitMs.milliseconds.toNanos
          candidateBuilder.foreach { builder =>
            builder ! CollateralSpent(pkg.collateral.collateralId)
            builder ! RebuildCandidate
          }
        } else genesisDeadline = 0L
        invalidateCachedJob()
        driveCandidate()
      case Success(fetched) if request.hasExtras && CandidateMaterialized.requireCorrespondence &&
        fetched.materialized.exists(!_.inclusionProven) =>
        val materialized = fetched.materialized.get
        recordMaterialization(materialized, request.pkg)
        // Members left out besides the genesis and top-up are what caused the omission or partial bundle
        val loadBearingIds = request.pkg.map { pkg =>
          Set(pkg.collateral.txId) ++ pkg.blockTxs.filter(_.kind == transactions.candidate.CandidateTopUp.Kind).map(_.id)
        }.getOrElse(Set.empty)
        val leftOut = materialized.unproven -- loadBearingIds
        if (leftOut.nonEmpty && leftOutRebuilds < MaxLeftOutRebuildsPerBlock) leaveOut(request, leftOut)
        else rejectExtras(request, "the returned proof did not account for " +
          materialized.unprovenInclusions.map(_.take(8)).mkString(", "))
        invalidateCachedJob()
        driveCandidate()
      case Success(fetched) =>
        val candidate = fetched.candidate
        fetched.materialized.foreach(recordMaterialization(_, request.pkg))
        if (!cacheDirty && servedWork.contains(work(candidate)) && servedCandidate.contains(request.identity)) {
          candidateTimer.foreach(_.cancel())
          candidateTimer = None
          // A re-send answered from the node's cache refreshed nothing, so the package rebuild stays due
          if (request.keepAlive) logger.debug(s"Node still holds the served candidate for block ${request.identity.height}")
          else lastRefreshAt = nowNanos()
        } else {
          if (request.keepAlive)
            logger.info(s"Node had replaced the served candidate for block ${request.identity.height}; " +
              "publishing the one it rebuilt from the same package")
          publishing = Some((request, candidate, fetched.materialized))
          jobManagerActor ! ProcessTemplate(candidate, tau.bigInteger, request.pkg.isDefined,
            reducedShareMessages, reductionMultiplier, mustPublish = true,
            publication = Some(publicationFor(request)))
        }
      case Failure(overtaken: ChainMoved) =>
        // The node refused nothing, so neither the additions nor the genesis are rejected
        invalidateCachedJob()
        observationRequired = true
        logger.info(s"Candidate request overtaken by a new block: ${overtaken.getMessage}; reading the chain before asking again")
        // Once per chain: a node whose /info trails its own candidate is read again on the next poll, not in a loop
        if (!overtakenOn.contains(request.chain)) {
          overtakenOn = Some(request.chain)
          observeChain()
        }
      case Failure(ex) if request.keepAlive =>
        // The node took this package for this block already, so one failed re-send rejects none of it
        candidateTimer.foreach(_.cancel())
        candidateTimer = None
        logger.warn(s"Could not re-send the served package for block ${request.identity.height}: " +
          s"${ex.getMessage}; keeping the current job and trying again in ${candidateConfig.cacheRefreshMs} ms")
      case Failure(ex) =>
        invalidateCachedJob()
        if (request.hasExtras) rejectExtras(request, ex.getMessage)
        else request.pkg.foreach { pkg =>
          rejectedGenesis += pkg.collateral.txId
          blockPackage = None
          genesisDeadline = 0L
          if (rebuilds < MaxRebuildsPerBlock) {
            rebuilds += 1
            candidateBuilder.foreach(_ ! RebuildCandidate)
          }
        }
        logger.warn(s"Candidate request failed: ${ex.getMessage}; falling back to ${if (request.hasExtras) "genesis" else "solo"}")
        // A failed solo request waits for the next poll; it must not spin against an unavailable node.
        if (request.pkg.isDefined) driveCandidate()
    }
  }

  /**
   * Logs proven package membership and any required transaction proofs that could not be verified.
   * An unproven member is one the node refused while assembling; its own log says why.
   */
  private def recordMaterialization(materialized: CandidateMaterialized, pkg: Option[BlockPackage]): Unit = {
    if (materialized.fullyProven)
      logger.debug(s"Candidate ${materialized.identity.height} proved all " +
        s"${materialized.included.size} requested transaction(s), " +
        s"${materialized.knownBytes} byte(s) and ${materialized.knownCost} cost supplied")
    else {
      val kinds = pkg.map(_.blockTxs.map(tx => tx.id -> tx.kind).toMap).getOrElse(Map.empty[String, String])
      logger.info(s"Node left ${materialized.unproven.size} of " +
        s"${materialized.included.size + materialized.unproven.size} requested transaction(s) out of " +
        s"candidate ${materialized.identity.height}: " + materialized.unproven.toSeq.sorted
        .map(id => s"${kinds.getOrElse(id, "genesis")}:${id.take(8)}").mkString(", ") +
        "; the node log may log them as 'Not included transaction'")
    }
    if (CandidateMaterialized.requireCorrespondence && !materialized.inclusionProven)
      logger.warn(s"Candidate ${materialized.identity.height} has unproven tx membership: " +
        materialized.unprovenInclusions.map(_.take(8)).mkString(", "))
  }

  /** Fall back to genesis-only for this package. Mining continues; only the extras are dropped. */
  /**
   * Serves genesis alone while the builder rebuilds the package without `txIds`. The top-up spent
   * their outputs, so it went with them; everything else in the package still stands.
   */
  private def leaveOut(request: CandidateRequest, txIds: Set[String]): Unit = {
    leftOutRebuilds += 1
    blockPackage = blockPackage.map(pkg => if (pkg.identity == request.identity) pkg.withoutBlockTxs else pkg)
    candidateBuilder.foreach(_ ! BlockTxsLeftOut(request.identity.height, request.identity, txIds))
    logger.warn(s"Node left ${txIds.size} transaction(s) out of block ${request.identity.height}, and the " +
      s"top-up spending their outputs with them (${txIds.map(_.take(8)).mkString(", ")}); mining genesis " +
      "while the package is rebuilt without them")
  }

  private def rejectExtras(request: CandidateRequest, reason: String): Unit = {
    extrasRejected = Some(request.chain -> request.identity.genesisId)
    candidateBuilder.foreach(_ ! BlockTxsRejected(request.identity.height, Some(request.identity)))
    logger.warn(s"Dropping optional candidate transactions: $reason; mining genesis for this package")
  }

  private def publicationFor(request: CandidateRequest): CandidatePublication =
    CandidatePublication(request.identity, request.id,
      if (request.hasDeadline) Some(request.startedAt + candidateConfig.blockTxTimeout.milliseconds.toNanos) else None)

  /** Only augmented requests have a publication deadline; genesis-only requests and re-sends never expire. */
  private def expired(request: CandidateRequest): Boolean = request.hasDeadline &&
    nowNanos() - request.startedAt >= candidateConfig.blockTxTimeout.milliseconds.toNanos

  /**
   * Forget the served job and the node's cached work. Called whenever a late or failed request may
   * have left the node holding work this client can no longer identify.
   */
  private def invalidateCachedJob(): Unit = {
    candidateTimer.foreach(_.cancel())
    candidateTimer = None
    cacheDirty = true
    servedCandidate = None
    publishing = None
    jobManagerActor ! InvalidateTemplate
    activeStatsJob = None
    publishStats()
  }

  private def recordPublication(request: CandidateRequest, template: BlockTemplate,
                                materialized: Option[CandidateMaterialized]): Unit = {
    servedCandidate = Some(request.identity)
    servedWork = Some(work(template.candidate))
    cacheDirty = false
    restoreGenesis = false
    lastRefreshAt = nowNanos()
    servedRevenue = request.pkg.map(_.revenue).getOrElse(0L)
    servedSources = request.pkg.map(_.sources).getOrElse(Set.empty)
    servedLate = request.pkg.map(_.late).getOrElse(Set.empty)
    servedProtocol = request.pkg.map(_.protocolTxs).getOrElse(Set.empty) intersect
      materialized.map(_.included).getOrElse(Set.empty)
    connections.values.foreach(_ ! BroadcastJob(template))
    statsCollector.foreach { _ =>
      activeStatsJob = Some(ActiveStratumJob(template.jobId, request.identity.height, request.identity.parentId,
        work(template.candidate)._1, request.id.toString, System.currentTimeMillis(),
        if (request.hasExtras) "augmented" else if (request.pkg.isDefined) "genesis" else "solo",
        request.pkg.map(pkg => BlockPackageView.from(pkg, materialized))))
      publishStats()
    }
    logger.info(s"Broadcasting job ${template.jobId} to ${connections.size} miner(s); " +
      s"candidateStage=${if (request.hasExtras) "augmented" else if (request.pkg.isDefined) "genesis" else "solo"}" +
      timing("publicationMs", request.startedAt))
    request.pkg.filter(_ => !request.hasExtras).foreach { pkg =>
      publishedGenesis = Some(request.chain -> pkg.collateral.txId)
      candidateBuilder.foreach(_ ! GenesisPublished(request.identity))
    }
    stateFrame ! CheckBlock
  }

  /** Repeating the immutable view repairs dropped telemetry without waiting for the collector. */
  private def publishStats(stopped: Boolean = false): Unit = statsCollector.foreach { collector =>
    collector.tell(solutionStatistics.snapshot(stopped), self)
    statsSequence += 1L
    val difficulty = if (stopped) None else StratumDifficulty.of(tau, reducedShareMessages, reductionMultiplier,
      forceConfigDiff, schedule.flatMap(_.inForce), schedule.flatMap(_.pending), schedule.map(_.height))
    collector.tell(StratumObserved(incarnation, statsSequence, System.currentTimeMillis(), System.nanoTime(),
      if (stopped) 0 else connections.size, if (stopped) None else activeStatsJob, stopped, difficulty), self)
  }

  /**
   * Reads the commitment list for display. A separate read from the one that sets `tau`, so nothing
   * about showing the commitments can move the difficulty the stratum serves.
   */
  private def readCommitments(): Unit = if (statsCollector.isDefined && !readingCommitments) {
    readingCommitments = true
    run(backgroundEc)(commitments.commitmentSchedule.get)(CommitmentsRead(incarnation, _))
  }

  private def enqueueSolution(accepted: ShareAccepted): Unit = {
    val key = work(accepted.candidate)
    if (submitting.exists(_.key == key) || solutionQueue.exists(_.key == key)) return
    if (solutionQueue.size >= MaxQueuedSolutions) {
      logger.error("Solved-block queue is full; refusing another solution until node submission progresses")
    } else {
      solutionQueue :+= SolutionWork(UUID.randomUUID(), key, Hex.toHexString(accepted.nonce),
        Option(accepted.candidate.collateralData).map(_.collateralId), nowNanos())
      startSolution()
    }
  }

  private def startSolution(): Unit = if (submitting.isEmpty && solutionQueue.nonEmpty) {
    val solution = solutionQueue.head
    solutionQueue = solutionQueue.tail
    submitting = Some(solution)
    val node = nodeInterface
    run(controlEc)(node.sendSolution(solution.nonce, solution.key._2))(SolutionSubmitted(solution.id, _))
  }

  private def saveSuperShare(accepted: ShareAccepted): Unit =
    try {
      val share = SuperShare.fromCandidate(
        accepted.nonce, accepted.candidate, accepted.candidate.collateralData
      )

      val score   = LFSMHelpers.convertTauOrScore(scala.math.BigInt(accepted.difficulty)).longValue()
      val success = nispDB.addNISP(score, share)
      if (success) {
        logger.info(s"Super share with nonce ${Hex.toHexString(accepted.nonce)} was saved. NISP-DB entries=${nispDB.size}, lastHeight=${Ints.fromByteArray(nispDB.lastHeight.get)}, currentHeight=${Ints.fromByteArray(nispDB.currentHeight.get)}")
      } else {
        throw new RuntimeException("Failed to save super share to NISP database")
      }
    } catch {
      case ex: Exception =>
        val msg = Option(ex.getMessage).getOrElse("")
        if (msg.contains("Cannot store non-distinct NISP"))
          logger.warn("Got duplicate nonce on super-share submission")
        else
          // A share the collateral's inclusion proof does not cover is unpayable, so it is an error
          // here rather than something to carry on past.
          logger.error("Error while saving super-share", ex)
    }

  private def timing(label: String, startedAt: Long): String =
    if (candidateConfig.logTimings) s"; $label=${(nowNanos() - startedAt) / 1000000L}" else ""
}

object LithosPool {
  private[mining] case object PublishStats
  private val MaxRebuildsPerBlock = 3
  /** Packages rebuilt per block without what the node left out, before the extras are dropped. */
  private[mining] val MaxLeftOutRebuildsPerBlock = 2
  private val MaxQueuedSolutions = 6
  private[mining] case class ChainTip(height: Int, parentId: String)

  /** The node built its candidate on another chain than the request names. Nothing in the request was refused. */
  private[mining] final class ChainMoved(message: String) extends RuntimeException(message)

  /**
   * The node's /info reports `isMining = false`, which mirrors `ergo.node.mining` in its config. Such a
   * node registers no /mining routes, so no candidate of any kind (Lithos or solo) can be served.
   */
  private[mining] final class NodeNotMining(nodeUrl: String) extends RuntimeException(
    s"The Ergo node at $nodeUrl is NOT mining: its /info reports isMining = false. A node only serves " +
      "mining candidates and accepts block solutions when mining is enabled, so this client can neither " +
      "hand out work (Lithos or solo) nor submit a solved block. Set mining = true and " +
      "useExternalMiner = true under ergo.node in the node's config file, then restart the node. " +
      "This client keeps polling and resumes on its own once the node reports mining.")
  /** How often the not-mining error repeats while it lasts; chain polls are too frequent to log each one. */
  private val NotMiningReportInterval = 1.minute
  /** `keepAlive` marks a re-send of the served package, made only so the node keeps the job miners are on. */
  private[mining] case class CandidateRequest(id: UUID, identity: CandidateIdentity,
                                             pkg: Option[BlockPackage], version: Int, startedAt: Long,
                                             keepAlive: Boolean = false) {
    def chain: ChainTip = ChainTip(identity.height, identity.parentId)
    def hasExtras: Boolean = pkg.exists(_.blockTxs.nonEmpty)
    /** Whether miners wait on this request. A re-send has none, since they keep mining the served job. */
    def hasDeadline: Boolean = hasExtras && !keepAlive
  }
  private[mining] case class Fetched(candidate: MiningCandidate, chain: ChainTip, version: Int,
                                     materialized: Option[CandidateMaterialized] = None)
  private case class ChainObserved(id: UUID, result: Try[NodeInfo])
  private case class CandidateFetched(id: UUID, result: Try[Fetched])
  private case class CandidateExpired(id: UUID)
  private case class SolutionWork(id: UUID, key: (String, String), nonce: String,
                                 collateralId: Option[String], startedAt: Long)
  private case class SolutionSubmitted(id: UUID, result: Try[Boolean])
  private case class DifficultyRead(incarnation: UUID, result: Try[BigInt])
  private case class CommitmentsRead(incarnation: UUID, result: Try[CommitmentSchedule])
  private case class BackgroundDone(result: Try[Unit])

  private def work(candidate: MiningCandidate): (String, String) = (Hex.toHexString(candidate.msg), candidate.pk)

  private[mining] def chainTip(info: NodeInfo): ChainTip = {
    val height = info.fullHeight.filter(h => h >= 0 && h < Int.MaxValue)
      .getOrElse(throw new IllegalArgumentException("node has no usable full height"))
    val parent = info.bestFullHeaderId.filter(_.matches("[0-9a-fA-F]{64}"))
      .getOrElse(throw new IllegalArgumentException("node has no full-header identity"))
    ChainTip(height + 1, parent.toLowerCase(java.util.Locale.ROOT))
  }

  /** One cache-changing call and a fresh chain observation. Fallbacks are chosen by the actor
    * after checking whether this attempt still owns the package, never by a stale worker.
    */
  private[mining] def fetch(node: MiningNodeInterface, request: CandidateRequest, apiKey: String): Fetched = {
    val candidateJson = request.pkg match {
      case Some(pkg) => node.candidateWithTxs(pkg.allTxs, Some(apiKey), Some(pkg.collateral.pk))
      case None => node.soloCandidate()
    }
    val candidate = request.pkg match {
      case Some(pkg) => MiningCandidate.fromJson(candidateJson, request.version, pkg.collateral)
      case None => MiningCandidate.fromJson(candidateJson, request.version)
    }
    require(candidate.msg.length == 32, "candidate work message is not 32 bytes")
    if (candidate.height != request.identity.height)
      throw new ChainMoved(s"node built height ${candidate.height} for a request at ${request.identity.height}")
    require(candidate.b != null && candidate.b.signum() > 0, "candidate has no positive target")
    request.pkg.foreach { pkg =>
      require(candidate.pk.equalsIgnoreCase(pkg.collateral.pk), "candidate uses a different miner key")
      require(candidate.proof != null, "collateral candidate has no proof")
      val preimage = Hex.decode(candidate.proof.getString("msgPreimage"))
      val header = HeaderWithoutPowSerializer.fromBytes(preimage)
      require(Blake2b256(preimage).sameElements(candidate.msg), "candidate preimage does not bind its work message")
      if (header.parentId != request.identity.parentId || header.height != request.identity.height)
        throw new ChainMoved(s"node built on parent ${header.parentId.take(12)} at height ${header.height} " +
          s"for a request on ${request.identity.parentId.take(12)} at ${request.identity.height}")
      require(header.version >= 2, "candidate preimage uses an unsupported PoW version")
      // At a voting boundary the upcoming header can activate a newer version than /info.
      // The bound preimage supplies that version before this fresh candidate leaves the worker.
      candidate.version = header.version
      require(candidate.proof.getJSONArray("txProofs") != null, "collateral candidate has no transaction proofs")
    }
    // Retain the supplied transaction proofs for package membership checks.
    val materialized = request.pkg.map { pkg =>
      val genesis = CandidateTx(pkg.collateral.txId, pkg.collateral.txJSON, CandidateTx.Genesis,
        sizeBytes = pkg.collateral.signedSizeBytes, cost = pkg.collateral.cost,
        leaf = pkg.collateral.txId)
      CandidateMaterialized(request.identity, request.id, Hex.toHexString(candidate.msg),
        candidate.proof, genesis +: pkg.blockTxs, pkg.atomicGroups)
    }
    val observed = node.info()
    Fetched(candidate, chainTip(observed), observed.parameters.blockVersion, materialized)
  }
}
