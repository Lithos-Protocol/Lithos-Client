package mining

import akka.actor.{Actor, Cancellable}
import akka.pattern.{AskTimeoutException, ask}
import akka.util.Timeout
import configs.CandidateConfig
import configs.Contexts
import mining.CandidateBuilder._
import mining.MiningMessages._
import mutations.NodeWallet
import node.NodeApi
import org.ergoplatform.appkit.ErgoClient
import org.slf4j.{Logger, LoggerFactory}
import stratum.{CollateralData, CollateralNotFoundException}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTx, CandidateTxsDropped, PrepareBlockTxs, RequestArbTxs, RequestBlockTxs, RequestPostArbTxs, RequestProtectedArbTxs}
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidateCapital, CandidateRefusal}
import java.util.UUID

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Random, Success, Try}

/** Builds genesis and bounded source packages asynchronously for the mining pool. */
class CandidateBuilder(client: ErgoClient,
                       prover: NodeWallet,
                       nodeApi: NodeApi,
                       config: CandidateConfig,
                       txSources: Seq[MiningMessages.CandidateSource],
                       tracking: Option[transactions.batching.tracking.CandidateTracker] = None) extends Actor {

  private val logger: Logger = LoggerFactory.getLogger("CandidateBuilder")

  private implicit val ec: ExecutionContext = context.dispatcher
  /** Only genesis construction uses this capacity; refresh cannot delay a cached-input build. */
  private val buildEc: ExecutionContext =
    context.system.dispatchers.lookup(Contexts.key(Contexts.Genesis))
  private val refreshEc: ExecutionContext =
    context.system.dispatchers.lookup(Contexts.key(Contexts.Polling))
  /** Shared with the engine's candidate builds, whose slots it counts against. */
  private val collection: configs.BoundedWorker = configs.BoundedWorkers(context.system)(Contexts.EngineCandidate)

  /**
   * How long a collection round waits for sources. The rest of `blockTxTimeout` is left for admission and
   * the holding top-up, so a round that stops waiting can still publish inside the deadline.
   */
  private val sourceDeadlineMs: Int =
    math.max(1, config.blockTxTimeout - math.min(MaxAssemblyReserveMs, config.blockTxTimeout / 4))
  private val sourceDeadlineNanos: Long = sourceDeadlineMs.milliseconds.toNanos

  private implicit val askTimeout: Timeout = Timeout(sourceDeadlineMs.milliseconds)

  private def limitsFor(name: String): configs.CandidateSourceConfig = config.limitsFor(name)

  /** Every source this client will actually ask. A disabled one costs no build and no node read. */
  private val askedSources: Seq[MiningMessages.CandidateSource] =
    txSources.filter(source => limitsFor(source.name).enabled && limitsFor(source.name).maxTxs > 0)

  /**
   * The arb stage, when this client runs one. It is asked only once the DEX batchers have answered, builds on
   * what they admitted, and is admitted after ordinary sources but before the optional V2 flush.
   */
  private val arbStage: Option[MiningMessages.CandidateSource] =
    askedSources.find(_.name == configs.CandidateSourceConfig.Arb)

  /** The sources asked at the start of every round: all but the arb stage. */
  private val enabledSources: Seq[MiningMessages.CandidateSource] =
    askedSources.filterNot(_.name == configs.CandidateSourceConfig.Arb)

  /**
   * Sources asked after the arb stage answers rather than before it. When V2 settlements are active
   * (`arbStage.needsGenesis`), the V1 LithosDex batcher runs after settlements so V2 can list and
   * settle the confirmed V1 ERG/LIT hub first, and V1 mempool swaps chain onto the hub box V2 leaves.
   */
  private val postArbIndices: Seq[Int] =
    if (arbStage.exists(_.needsGenesis))
      enabledSources.indices.filter(i => enabledSources(i).name == configs.CandidateSourceConfig.LithosDex)
    else Seq.empty

  /** Sources asked at the start of a collection round (everything except `postArbIndices`). */
  private val preArbIndices: Seq[Int] =
    enabledSources.indices.filterNot(postArbIndices.contains)

  /** Where in `enabledSources` the batchers sit whose admitted bundles the arb stage builds on. */
  private val arbBasisIndices: Seq[Int] =
    preArbIndices.filter(i => ArbBasisSources.contains(enabledSources(i).name))

  /** The package cannot hold more than every asked source is allowed between them. */
  private val totalTxLimit: Int = askedSources.map(source => limitsFor(source.name).maxTxs).sum

  /** Overridable so a test can drive the actor's selection rules without signing real transactions. */
  protected val txBuilder: CandidateTxBuilder = new CandidateTxBuilder(prover, nodeApi, config)
  private val random = new Random()

  // ─── state ────────────────────────────────────────────────────────────────

  /** Height of the block being built — one past the confirmed chain tip. */
  private var blockHeight: Int = 0
  private var parentId: String = ""
  private var augmentationStarted: Boolean = false

  private var currentPackage: Option[BlockPackage] = None

  /** The pre-loaded collateral set, and the box ranked out of it for the height being mined. */
  private var collateralSet: Vector[CollateralCandidate] = Vector.empty
  private var refreshParent = ""
  private var recovery = Option.empty[String]
  private var recovered = false

  private def followParent(): Unit = tracking.foreach(_.follow(blockHeight - 1, parentId,
    config.blockTransactions && (arbStage.exists(_.needsGenesis) ||
      askedSources.exists(_.name == configs.CandidateSourceConfig.LithosDexV2Flush)),
    context.system.dispatchers.lookup(Contexts.key(Contexts.CandidateTracking)), ec))

  /** A readiness event may overtake the answer to the first collection. Coalesce it until assembly
   * completes, and never bypass the ordinary admission, conflict and publication checks. */
  private def recoverSettlement(): Unit =
    if (!recovered && collectingFor.isEmpty && !blockTxsBlockedAt.contains(blockHeight))
      currentPackage.filter(p => recovery.contains(p.collateral.txId)).foreach { pkg =>
        recovered = true
        if (!pkg.blockTxs.exists(_.kind == transactions.batching.lithosdex.LD2ArbSource.SettlementKind))
          collectBlockTxs(blockHeight, refresh = true, catchUp = true)
      }
  private var selectedId: Option[String] = None

  /** Collateral boxes excluded after a build failure or rejection at this height. */
  private var skipped: Set[String] = Set.empty

  /** Spent collateral IDs and their observation heights, retained briefly across blocks for indexer lag. */
  private var knownSpent: Map[String, Int] = Map.empty

  /** The genesis build a worker currently owns. A result carrying any other id is discarded. */
  private var activeBuild: Option[UUID] = None
  private var refreshing: Boolean = false

  /**
   * The only collection round allowed to update the current genesis: its identity and deadline, each
   * source's admitted bundles at that source's index in `enabledSources`, and whether it has stopped
   * waiting on sources.
   */
  private final class Collection(val attempt: CollectionAttempt,
                                 val budgets: Future[(CandidateBudget, CandidateBudget)]) {
    val answers: Array[Option[Seq[CandidateBundle]]] = Array.fill(enabledSources.size)(None)
    var waitingOn: Int = enabledSources.size
    var assembling: Boolean = false
    /** The arb stage's admitted bundles once it answers, and whether it has been asked this round. */
    var arbAnswer: Option[Seq[CandidateBundle]] = None
    var arbAsked: Boolean = false
    /** Whether post-arb sources (`postArbIndices`) have been asked for this round. */
    var postArbAsked: Boolean = postArbIndices.isEmpty
  }

  /** Every source asked has answered, the arb stage included when this client runs one. */
  private def complete(round: Collection): Boolean =
    round.waitingOn == 0 && (arbStage.isEmpty || round.arbAnswer.nonEmpty)

  private var collectingFor: Option[Collection] = None

  /** The round the current package was assembled from, kept so it can be assembled again. */
  private var lastAssembled: Option[Collection] = None

  /** Last resolved package budget, reused if a round asks arb before `readBudgets` completes. */
  @volatile private var lastPackageBudget: Option[CandidateBudget] = None

  /** Last observed bytes and cost per pre-arb source, used to reserve headroom before it answers. */
  private var lastPreArbUsage: Map[String, (Long, Long)] = Map.empty

  /** Transactions the node left out of a candidate at `leftOutAt`; bundles holding them are not offered again. */
  private var leftOut: Set[String] = Set.empty
  private var leftOutAt: Int = 0

  /** The round `attempt` names, while it is still waiting on sources. */
  private def waitingRound(attempt: CollectionAttempt): Option[Collection] =
    collectingFor.filter(round => round.attempt == attempt && !round.assembling)

  /** Fences build results across chain changes and replacement genesis transactions. */
  private var buildGeneration: UUID = UUID.randomUUID()

  /** Monotonic clock seam for testing result admission independently of scheduler delivery. */
  protected def nowNanos(): Long = System.nanoTime()

  /** `System.nanoTime` when the in-flight build and collection began; 0 when none is. */
  private var buildStartedAt: Long = 0L
  private var collectStartedAt: Long = 0L

  /** A height that asked for a build while one was already running. */
  private var pendingBuild: Option[Int] = None

  /** Set when a build fails so the next completed refresh retries it, bounded by [[MaxBuildRetries]]. */
  private var rebuildAfterRefresh: Boolean = false
  private var buildRetries: Int = 0

  /** The height whose block transactions the node refused — do not offer them again for that block. */
  private var blockTxsBlockedAt: Option[Int] = None

  private var refreshTicker: Option[Cancellable] = None

  // ─── lifecycle ────────────────────────────────────────────────────────────

  override def preStart(): Unit = {
    logger.info(s"CandidateBuilder started: collateralPoolSize=${config.collateralPoolSize}, " +
      s"blockTransactions=${config.blockTransactions}, sources=[" +
      askedSources.map(s => s"${s.name}:${limitsFor(s.name).maxTxs}").mkString(", ") + "]")

    // Warms both the collateral set and the compiled contract cache before the first block.
    startRefresh()

    refreshTicker = Some(context.system.scheduler.scheduleWithFixedDelay(
      config.collateralRefreshInterval.milliseconds,
      config.collateralRefreshInterval.milliseconds,
      self, RefreshCollateralSet)(context.dispatcher))
  }

  override def postStop(): Unit = refreshTicker.foreach(_.cancel())

  // ─── receive ──────────────────────────────────────────────────────────────

  override def receive: Receive = {

    // Replace chain-local work and defer collateral refresh until after genesis starts.
    case ChainAdvanced(height, parent) =>
      if (height > 0 && (height > blockHeight ||
        (parent.nonEmpty && (parent != parentId || height != blockHeight)))) {
        // Told before anything else: a source holding a wallet box for the previous height's
        // candidate has no other way to learn that height is over. A new parent at the same height
        // rebuilds that height rather than ending it.
        if (blockHeight > 0) dropCandidates(blockHeight, rebuilding = height == blockHeight)
        blockHeight = height
        parentId = parent
        recovery = None
        recovered = false
        followParent()
        buildGeneration = UUID.randomUUID()
        currentPackage = None
        blockTxsBlockedAt = None
        rebuildAfterRefresh = false
        buildRetries = 0
        skipped = Set.empty
        // Re-ranked from scratch at every height. Holding the previous choice would freeze the set
        // on whichever box happened to be picked first and no box would ever become overdue.
        selectedId = None
        // Retires the previous height's collection round. Its answer can no longer reach a package
        collectingFor = None
        lastAssembled = None
        knownSpent = knownSpent.filter(e => height - e._2 < SpentMemoryBlocks)
        startBuild(height)
        prepareBlockTxs(height)
        context.system.scheduler.scheduleOnce(
          PostBlockRefreshDelay, self, RefreshCollateralSet)(context.dispatcher)
      }

    // The node refused the whole package. Drop the chosen box before rebuilding; a box spent out
    // from under us is the usual cause and looks exactly like this.
    case RebuildCandidate =>
      if (blockHeight > 0) {
        buildGeneration = UUID.randomUUID()
        collectingFor = None
        dropCandidates(blockHeight, rebuilding = true)
        currentPackage = None
        buildRetries = 0
        selectedId.foreach(id => skipped += id)
        selectedId = None
        startBuild(blockHeight)
      }

    // One source's transaction cost the top-up; the rest of the package need not go with it.
    case BlockTxsLeftOut(height, identity, txIds) if height == blockHeight &&
      currentPackage.exists(_.identity.sameGenesis(identity)) && !blockTxsBlockedAt.contains(height) =>
      if (leftOutAt != height) {
        leftOut = Set.empty
        leftOutAt = height
      }
      leftOut ++= txIds
      // A round already collecting applies the exclusion itself when it assembles
      if (collectingFor.isEmpty)
        lastAssembled.filter(round => round.attempt.height == height && round.attempt.genesisId == identity.genesisId)
          .foreach(reassemble)

    // Stop offering additions for the rejected genesis.
    case BlockTxsRejected(height, identity) if height == blockHeight &&
      identity.forall(id => currentPackage.exists(_.identity.sameGenesis(id))) =>
      collectingFor = None
      if (!blockTxsBlockedAt.contains(height)) {
        logger.warn(s"Node rejected the inserted transactions for block $height: " +
          "mining on the genesis transaction alone until the next block")
        blockTxsBlockedAt = Some(height)
        dropCandidates(height)
      }
      currentPackage.filter(p => p.blockHeight == height && p.blockTxs.nonEmpty).foreach { pkg =>
        currentPackage = Some(pkg.withoutBlockTxs)
      }

    // Without the package wait, collection starts after this genesis reaches miners.
    case GenesisPublished(identity) =>
      currentPackage.filter(pkg => pkg.identity == identity && pkg.blockTxs.isEmpty).foreach { _ =>
        if (!augmentationStarted && config.blockTransactions && !blockTxsBlockedAt.contains(blockHeight)) {
          augmentationStarted = true
          collectBlockTxs(blockHeight)
        }
      }

    case transactions.batching.arb.ArbStage.ProtectedReady(parent, genesis)
        if parent == parentId && arbStage.exists(s => s.needsGenesis && s.ref == sender()) &&
          currentPackage.exists(_.collateral.txId == genesis) =>
      recovery = Some(genesis)
      recoverSettlement()

    case RefreshBlockPackage(identity) =>
      currentPackage.filter(_.identity.sameGenesis(identity)).foreach { pkg =>
        if (config.blockTransactions && askedSources.nonEmpty && !blockTxsBlockedAt.contains(blockHeight))
          collectBlockTxs(blockHeight, refresh = true)
        else context.parent ! BlockPackageReady(pkg, refreshed = true)
      }

    // Drop it now rather than waiting for the refresh to notice. The build for the next block starts
    // in the same instant this arrives, and it works off this set.
    case CollateralSpent(boxId) =>
      if (collateralSet.exists(_.id == boxId)) {
        // Sent both when a block of ours spends the box and when the node refuses the transaction
        // built on it, so the message says what is known rather than assuming which.
        logger.info(s"Collateral box $boxId is no longer usable, removing it from the set")
        collateralSet = collateralSet.filterNot(_.id == boxId)
      }
      // Remembered across blocks, not just this one: the refresh runs against an indexer that has
      // not necessarily applied the block yet, and would otherwise hand the box straight back.
      knownSpent += boxId -> blockHeight
      skipped += boxId
      if (selectedId.contains(boxId)) selectedId = None

    case RefreshCollateralSet =>
      startRefresh()

    // ------------------------------------------------------------------
    // Build results
    // ------------------------------------------------------------------

    case GenesisReady(generation, height, loaded, chosenId, data) if activeBuild.contains(generation) =>
      activeBuild = None
      // Only carries a set when the build had to load one, which is the bootstrap case. Otherwise
      // the build worked off this actor's own snapshot and there is nothing to write back.
      if (height == blockHeight && generation == buildGeneration) {
        loaded.foreach(boxes => collateralSet = usable(boxes))
        // Height-local, so it is claimed here rather than before the check.
        selectedId = Some(chosenId)
        buildRetries = 0
        val pkg = BlockPackage(height, data, parentId = parentId)
        currentPackage = Some(pkg)
        if (config.waitForBlockPackage && config.blockTransactions && !blockTxsBlockedAt.contains(height)) {
          augmentationStarted = true
          collectBlockTxs(height)
        }
        publish(pkg, "genesisBuildMs", buildStartedAt)
      } else {
        logger.info(s"Discarding genesis transaction for block $height: the chain is at $blockHeight")
      }
      drainPending()

    // A timer can reach the mailbox late, so an answer at or past the source deadline is not taken.
    case SourceAnswered(attempt, index, bundles) =>
      waitingRound(attempt).foreach { round =>
        if (nowNanos() - attempt.startedAt >= sourceDeadlineNanos) stopWaiting(round)
        else {
          if (round.answers(index).isEmpty) {
            round.answers(index) = Some(bundles)
            round.waitingOn -= 1
            if (preArbIndices.contains(index)) {
              val name = enabledSources(index).name
              if (name != configs.CandidateSourceConfig.LithosDexV2Flush) {
                val ms = bundles.flatMap(_.members)
                lastPreArbUsage = lastPreArbUsage.updated(name, (ms.map(_.sizeBytes.toLong).sum, ms.map(_.cost).sum))
              }
            }
          }
          if (arbStage.nonEmpty && !round.arbAsked && arbBasisIndices.forall(i => round.answers(i).nonEmpty))
            askArb(round)
          if (complete(round)) assemble(round)
        }
      }

    // Held to the same source deadline as every other answer.
    case ArbAnswered(attempt, bundles) =>
      waitingRound(attempt).foreach { round =>
        if (nowNanos() - attempt.startedAt >= sourceDeadlineNanos) stopWaiting(round)
        else {
          if (round.arbAnswer.isEmpty) round.arbAnswer = Some(bundles)
          if (postArbIndices.nonEmpty && !round.postArbAsked) askPostArb(round)
          if (complete(round)) assemble(round)
        }
      }

    case SourcesDue(attempt) =>
      waitingRound(attempt).foreach(stopWaiting)

    case BlockTxsCollected(attempt, txs, revenue, from, late, limits, share, revenueByTx, protocol, atomicGroups) =>
      if (collectingFor.exists(_.attempt == attempt)) {
        if (nowNanos() - attempt.startedAt >= config.blockTxTimeout.milliseconds.toNanos) {
          expireCollection(attempt)
        } else {
          collectingFor = None
          currentPackage.filter(p => p.blockHeight == attempt.height &&
            p.collateral.txId == attempt.genesisId && !blockTxsBlockedAt.contains(attempt.height))
            .filter(_ => txs.nonEmpty || attempt.refresh || config.waitForBlockPackage).foreach { pkg =>
              val updated = pkg.withBlockTxs(txs, revenue, from, late, limits, share, revenueByTx, protocol, atomicGroups)
              currentPackage = Some(updated)
              publish(updated.copy(settlementRecovery = attempt.catchUp), "augmentedBuildMs", collectStartedAt, refreshed = attempt.refresh)
            }
        }
      }

      recoverSettlement()

    case CollectTimedOut(attempt) =>
      if (collectingFor.exists(_.attempt == attempt)) expireCollection(attempt)

    case _: CollateralSetLoaded if tracking.isDefined && refreshParent != parentId =>
      refreshing = false
      if (rebuildAfterRefresh) startRefresh()

    case CollateralSetLoaded(boxes) =>
      refreshing = false
      val changed = boxes.size != collateralSet.size
      collateralSet = usable(boxes)
      val lost = selectedId.exists(id => !collateralSet.exists(_.id == id))
      if (lost) {
        logger.info(s"Collateral box ${selectedId.get} is gone, a new one will be chosen")
        selectedId = None
      }
      if (changed) logger.info(s"Collateral set holds ${collateralSet.size} live box(es)")
      if ((lost || rebuildAfterRefresh) && blockHeight > 0) {
        rebuildAfterRefresh = false
        startBuild(blockHeight)
      }

    case RefreshFailed(ex) =>
      refreshing = false
      // Whatever was already loaded still mines, so this is not fatal on its own.
      logger.error(s"Failed to refresh the collateral set: ${ex.getMessage}", ex)

    case BuildFailed(generation, height, failedId, ex) if activeBuild.contains(generation) =>
      activeBuild = None
      // Everything a failure touches — the skip set, the current choice and the retry budget — is
      // owned by the height it was raised for.
      if (height == blockHeight && generation == buildGeneration) {
        logger.error(s"Failed to build the genesis transaction for block $height: ${ex.getMessage}", ex)
        // Skip the box before retrying, so the next attempt draws a different one. Bounded until MaxBuildRetries.
        failedId.foreach(id => skipped += id)
        selectedId.foreach(id => skipped += id)
        selectedId = None
        if (buildRetries < MaxBuildRetries) {
          buildRetries += 1
          rebuildAfterRefresh = true
          startRefresh()
        }
      } else {
        logger.info(s"Discarding a failed build for block $height: the chain is at $blockHeight " +
          s"(${ex.getMessage})")
      }
      drainPending()
  }

  // ─── private helpers ──────────────────────────────────────────────────────

  /** Filters observed spends and retires spent IDs the indexer no longer reports. */
  private def usable(boxes: Seq[CollateralCandidate]): Vector[CollateralCandidate] = {
    val reported = boxes.map(_.id).toSet
    val canonical = tracking.flatMap(_.at(blockHeight - 1, parentId, Duration.Zero))
    knownSpent = knownSpent.filter { case (id, _) =>
      reported(id) && (skipped(id) || !canonical.exists(_.collateral.contains(id)))
    }
    boxes.filterNot(b => knownSpent.contains(b.id)).toVector
  }

  /**
   * Tells every source this client asks that `height`'s package is gone. The engine hears it twice,
   * as the emissions source and through the rollups source, and both copies reach it before any
   * request for a rebuild, so the second ends nothing the rebuild has taken.
   */
  private def dropCandidates(height: Int, rebuilding: Boolean = false): Unit =
    askedSources.foreach(_.ref ! CandidateTxsDropped(height, rebuilding))

  private def expireCollection(attempt: CollectionAttempt): Unit = {
    collectingFor = None
    if (attempt.refresh) {
      logger.warn(s"Package refresh for block ${attempt.height} exceeded ${config.blockTxTimeout}ms; retaining published work")
    } else {
      blockTxsBlockedAt = Some(attempt.height)
      dropCandidates(attempt.height)
      if (config.waitForBlockPackage) currentPackage.foreach(pkg => context.parent ! BlockPackageReady(pkg))
      logger.warn(s"Transaction collection for block ${attempt.height} exceeded " +
        s"${config.blockTxTimeout}ms; mining on genesis alone until the next block")
    }
  }

  private def publish(pkg: BlockPackage, stage: String, startedAtNanos: Long, refreshed: Boolean = false): Unit = {
    val publication = pkg.copy(elapsedTime = Some(elapsed(stage, startedAtNanos)))

    context.parent ! BlockPackageReady(publication, collecting = collectingFor.nonEmpty, refreshed = refreshed)
    if (config.logBudgets && publication.revision == 0 && collectingFor.isEmpty)
      readBudgets(publication.blockHeight).foreach { case (block, budget) =>
        logBudgets(publication.blockHeight, Seq.empty, Seq.empty, Seq.empty, None,
          publication.collateral.signedSizeBytes.toLong, publication.collateral.cost, block, budget)
      }
  }

  /** `; genesisBuildMs=N`, or empty when timing is off or the stage never started. */
  private def elapsed(stage: String, startedAtNanos: Long): String =
    if (!config.logTimings || startedAtNanos == 0L) ""
    else s"; $stage=${(System.nanoTime() - startedAtNanos) / 1000000L}"

  /** Runs a build that arrived while another was in flight, if it is still the block being mined. */
  private def drainPending(): Unit =
    pendingBuild.foreach { height =>
      pendingBuild = None
      if (height == blockHeight && currentPackage.isEmpty) startBuild(height)
    }

  /** Signs genesis on its own worker, loading collateral only when the cached set is empty. */
  private def startBuild(height: Int): Unit = {
    if (activeBuild.nonEmpty) {
      pendingBuild = Some(height)
    } else {
      activeBuild = Some(buildGeneration)
      augmentationStarted = false
      collectingFor = None
      val generation = buildGeneration
      buildStartedAt = System.nanoTime()
      val snapshot = collateralSet
      val parent = parentId
      val sticky = selectedId
      // knownSpent as well as skipped, because the bootstrap branch below loads its own set and
      // would otherwise be the one path that can still draw a box we watched get spent.
      val refused = skipped
      val avoid = skipped ++ knownSpent.keySet
      Future {
        client.execute { ctx =>
          val tracked = tracking.flatMap(_.at(height - 1, parent, 90.millis))
          if (tracking.isDefined && parent.nonEmpty)
            require(ctx.getHeight == height - 1 && lithosdex.v2.LD2CandidateContext.parentId(ctx) == parent,
              "genesis context no longer matches its parent")
          val loaded = tracked.map(s => txBuilder.parseCollateral(ctx, s.collateral.values.toVector, snapshot))
            .orElse(if (snapshot.isEmpty) Some(txBuilder.loadCollateral(ctx)) else None)
          val all = loaded.getOrElse(snapshot)
          // A rolled-back spend can legitimately put a box back into the authoritative set.
          val exclusions = if (tracked.isDefined) refused else avoid
          val boxes = all.filterNot(b => exclusions.contains(b.id))
          if (boxes.isEmpty)
            throw new CollateralNotFoundException(
              s"no usable collateral boxes: ${all.size} live, ${exclusions.size} skipped this block")

          // Keep the selected miner key at this height; otherwise draw under the configured strategy.
          val excludedKeys = lfsm.MinerExclusions.forNetwork(ctx.getNetworkType)
          def choose(boxes: Seq[CollateralCandidate]) = sticky
            .flatMap(id => boxes.find(_.id == id))
            .getOrElse(CandidateTxBuilder.draw(boxes, height, config.clearanceAge, config.collateralStrategy,
              box => box.lenderEntry.exists(excludedKeys.contains), random))

          // During catch-up the index may still list a spent box. Check
          // only the drawn ID against the node's UTXO state, with a bounded redraw.
          var available = boxes
          var chosen = choose(available)
          if (tracking.isDefined && tracked.isEmpty) {
            var checks = 0
            while (checks < 3 && nodeApi.boxById(chosen.id).get.isEmpty) {
              checks += 1
              available = available.filterNot(_.id == chosen.id)
              if (available.isEmpty || checks == 3)
                throw new CollateralNotFoundException("no live collateral in bounded UTXO checks")
              chosen = choose(available)
            }
          }
          val chosenId = chosen.id
          Try(txBuilder.buildGenesis(ctx, chosen.input, height)) match {
            case Success(data) => GenesisReady(generation, height, loaded, chosenId, data)
            case Failure(ex) => BuildFailed(generation, height, Some(chosenId), ex)
          }
        }
      }(buildEc).onComplete {
        case Success(msg) => self ! msg
        case Failure(ex) => self ! BuildFailed(generation, height, None, ex)
      }
    }
  }

  /** Starts enabled sources alongside genesis construction. */
  private def prepareBlockTxs(height: Int): Unit =
    if (config.blockTransactions) {
      if (arbStage.exists(_.needsGenesis)) readBudgets(height)
      askedSources.foreach(source =>
        source.ref ! PrepareBlockTxs(height, limitsFor(source.name).maxTxs, parentId))
    }

  /** Reports bundles rejected by source or package admission. */
  private def logRefusals(where: String, height: Int, refused: Seq[CandidateRefusal]): Unit =
    if (refused.nonEmpty)
      logger.info(s"Block $height $where refused ${refused.size} bundle(s): " +
        refused.map(_.toString).mkString("; "))

  /**
   * Asks every enabled source for its allowance. Each answer reaches the mailbox on its own, and the
   * round assembles once all have answered or the source deadline passes, whichever is first.
   */
  private def collectBlockTxs(height: Int, refresh: Boolean = false, catchUp: Boolean = false): Unit =
    if (collectingFor.isEmpty && askedSources.nonEmpty && totalTxLimit > 0) {
      val attempt = CollectionAttempt(UUID.randomUUID(), height,
        currentPackage.get.collateral.txId, nowNanos(), refresh, catchUp)
      // Started with the round so assembly does not wait on it
      val round = new Collection(attempt, readBudgets(height))
      collectingFor = Some(round)
      collectStartedAt = System.nanoTime()
      context.system.scheduler.scheduleOnce(
        sourceDeadlineMs.milliseconds, self, SourcesDue(attempt))(context.dispatcher)
      context.system.scheduler.scheduleOnce(
        config.blockTxTimeout.milliseconds, self, CollectTimedOut(attempt))(context.dispatcher)

      // Each source is bounded against its own allowance before anything is combined, so a busy
      // source cannot take the space a quieter one was given. Post-arb sources wait for `askPostArb`.
      preArbIndices.foreach { index =>
        val source = enabledSources(index)
        val limits = limitsFor(source.name)
        // Cap the V2 candidate flush wait at 1s so optional fee flushes never stretch block collection.
        val sourceTimeout =
          if (source.name == configs.CandidateSourceConfig.LithosDexV2Flush)
            Timeout(math.min(sourceDeadlineMs, transactions.batching.lithosdex.LD2CandidateFlush.MaxBuildMs).milliseconds)
          else askTimeout
        (source.ref ? RequestBlockTxs(height, limits.maxTxs, refresh))(sourceTimeout)
          .mapTo[BlockTxsReady]
          .map { reply =>
            if (reply.blockHeight != height) Seq.empty[CandidateBundle]
            else {
              val (fitted, _, refused) =
                CandidateBundle.admit(reply.bundles, limits.maxTxs, limits.budget)
              logRefusals(s"${source.name} allowance", height, refused)
              fitted
            }
          }
          .recover {
            // A source that missed the deadline is named by the round itself
            case _: AskTimeoutException => Seq.empty[CandidateBundle]
            case ex =>
              logger.warn(s"Transaction source ${source.name} failed for block $height: ${ex.getMessage}")
              Seq.empty[CandidateBundle]
          }
          .foreach(bundles => self ! SourceAnswered(attempt, index, bundles))
      }
      // With no DEX batcher asked there is nothing to wait for
      if (arbStage.nonEmpty && arbBasisIndices.isEmpty) askArb(round)
    }

  /**
   * Asks sources sequenced after the arb stage (V1 LithosDex when V2 settlements are active),
   * passing the arb stage's admitted bundles as basis so they chain onto post-settlement pool boxes.
   */
  private def askPostArb(round: Collection): Unit = {
    round.postArbAsked = true
    val attempt = round.attempt
    val arbBasis = round.arbAnswer.getOrElse(Seq.empty)
    val arbBasisTxs = arbBasis.iterator.flatMap(_.members.iterator.map(_.id)).toSet
    postArbIndices.foreach { index =>
      val source = enabledSources(index)
      val limits = limitsFor(source.name)
      (source.ref ? RequestPostArbTxs(attempt.height, limits.maxTxs, attempt.refresh, arbBasis))
        .mapTo[BlockTxsReady]
        .map { reply =>
          if (reply.blockHeight != attempt.height) Seq.empty[CandidateBundle]
          else {
            val (fitted, _, refused) =
              CandidateBundle.admit(reply.bundles, limits.maxTxs, limits.budget, arbBasisTxs)
            logRefusals(s"${source.name} allowance", attempt.height, refused)
            fitted
          }
        }
        .recover {
          case _: AskTimeoutException => Seq.empty[CandidateBundle]
          case ex =>
            logger.warn(s"Transaction source ${source.name} failed after arb for block ${attempt.height}: ${ex.getMessage}")
            Seq.empty[CandidateBundle]
        }
        .foreach(bundles => self ! SourceAnswered(attempt, index, bundles))
    }
  }

  /**
   * Asks the arb stage for its allowance, built on the bundles the DEX batchers answered this round. Its own
   * allowance is checked with those batchers' transactions taken as admitted, since its cycles build on them;
   * package admission then refuses a cycle whose batcher bundle did not make the package.
   */
  private def askArb(round: Collection): Unit =
    arbStage.foreach { stage =>
      round.arbAsked = true
      val attempt = round.attempt
      val basis = arbBasisIndices.flatMap(i => round.answers(i).getOrElse(Seq.empty))
      val basisTxs = basis.iterator.flatMap(_.members.iterator.map(_.id)).toSet
      val limits = limitsFor(stage.name)
      val arbRequest = RequestArbTxs(attempt.height, limits.maxTxs, attempt.refresh, basis)
      // Attach the current package's parent ID, signed genesis, and remaining package budget so a
      // monolithic V2 settlement chain sizes itself to fit inside the package rather than being refused whole.
      val remainingPkg = round.budgets.value.flatMap(_.toOption).map(_._2)
        .filterNot(_ == CandidateBudget.Unbounded)
        .orElse(lastPackageBudget)
        .map { pkgBudget =>
          val gen = currentPackage.filter(_.collateral.txId == attempt.genesisId).map(_.collateral)
          val (preBytes, preCost) = preArbIndices.foldLeft((0L, 0L)) { case ((b, c), i) =>
            val name = enabledSources(i).name
            if (name == configs.CandidateSourceConfig.LithosDexV2Flush) (b, c)
            else round.answers(i) match {
              case Some(answered) =>
                val ms = answered.flatMap(_.members)
                (b + ms.map(_.sizeBytes.toLong).sum, c + ms.map(_.cost).sum)
              case None =>
                val (estB, estC) = lastPreArbUsage.getOrElse(name,
                  if (configs.CandidateSourceConfig.Protocol.contains(name)) (8192L, 120000L) else (0L, 0L))
                (b + estB, c + estC)
            }
          }
          val topUpReserveBytes = 2048L
          val topUpReserveCost  = 25000L
          val usedBytes = gen.map(_.signedSizeBytes.toLong).getOrElse(0L) + preBytes + topUpReserveBytes
          val usedCost  = gen.map(_.cost).getOrElse(0L) + preCost + topUpReserveCost
          val left = pkgBudget.less(usedBytes, usedCost)
          CandidateBudget(math.min(limits.budget.maxBytes, left.maxBytes), math.min(limits.budget.maxCost, left.maxCost))
        }
      val arbMessage =
        if (stage.needsGenesis)
          currentPackage
            .filter(_.collateral.txId == attempt.genesisId)
            .map(pkg => RequestProtectedArbTxs(arbRequest, pkg.parentId, pkg.collateral, remainingPkg))
            .getOrElse(arbRequest)
        else arbRequest
      (stage.ref ? arbMessage)
        .mapTo[BlockTxsReady]
        .map { reply =>
          if (reply.blockHeight != attempt.height) Seq.empty[CandidateBundle]
          else {
            val (fitted, _, refused) = CandidateBundle.admit(reply.bundles, limits.maxTxs, limits.budget, basisTxs)
            logRefusals(s"${stage.name} allowance", attempt.height, refused)
            fitted
          }
        }
        .recover {
          case _: AskTimeoutException => Seq.empty[CandidateBundle]
          case ex =>
            logger.warn(s"Transaction source ${stage.name} failed for block ${attempt.height}: ${ex.getMessage}")
            Seq.empty[CandidateBundle]
        }
        .foreach(bundles => self ! ArbAnswered(attempt, bundles))
    }

  /**
   * Stops waiting on sources that have not answered and assembles what the others offered. The package
   * names the late sources, so the pool can keep the job it serves rather than drop their work from it.
   */
  private def stopWaiting(round: Collection): Unit = {
    val attempt = round.attempt
    val askedIndices = enabledSources.indices.filter(i => preArbIndices.contains(i) || round.postArbAsked)
    val (answeredAt, lateAt) = askedIndices.partition(i => round.answers(i).nonEmpty)
    val (arbAnswered, arbLate) = arbStage.map(_.name).toSeq.partition(_ => round.arbAnswer.nonEmpty)
    val answered = answeredAt.map(i => enabledSources(i).name) ++ arbAnswered
    val late = lateAt.map(i => enabledSources(i).name) ++ arbLate
    val summary = s"${late.mkString(", ")} did not answer within " +
      s"${sourceDeadlineMs}ms (answered: " +
      s"${if (answered.isEmpty) "none" else answered.mkString(", ")})"
    if (attempt.refresh) logger.warn(s"Package refresh for block ${attempt.height}: $summary")
    else logger.error(s"Block ${attempt.height}: $summary; building the package without them")
    assemble(round)
  }

  /**
   * Assembles `round`'s answers again under a fresh attempt, published as a new package rather than
   * a refresh, so the bundles left out since it was assembled are dropped without the revenue gate.
   */
  private def reassemble(round: Collection): Unit = {
    val attempt = round.attempt.copy(id = UUID.randomUUID(), startedAt = nowNanos(), refresh = false)
    val retry = new Collection(attempt, round.budgets)
    round.answers.indices.foreach(i => retry.answers(i) = round.answers(i))
    retry.waitingOn = 0
    retry.arbAnswer = round.arbAnswer
    retry.arbAsked = true
    retry.postArbAsked = true
    collectingFor = Some(retry)
    collectStartedAt = System.nanoTime()
    context.system.scheduler.scheduleOnce(
      config.blockTxTimeout.milliseconds, self, CollectTimedOut(attempt))(context.dispatcher)
    assemble(retry)
  }

  /** Admits what the round's sources offered, in source order, and builds the top-up off the mailbox. */
  private def assemble(round: Collection): Unit = {
    round.assembling = true
    lastAssembled = Some(round)
    val attempt = round.attempt
    val height = attempt.height
    // A bundle goes whole, since its later members spend its earlier ones' outputs.
    val excluded = if (leftOutAt == height) leftOut else Set.empty[String]
    def withoutLeftOut(name: String, bundles: Seq[CandidateBundle]): (String, Seq[CandidateBundle]) = {
      val (dropped, kept) = bundles.partition(_.members.exists(tx => excluded.contains(tx.id)))
      if (dropped.nonEmpty)
        logger.info(s"Leaving ${dropped.size} $name bundle(s) out of block $height: " +
          "the node left one of their transactions out")
      name -> kept
    }
    val preAnswers  = preArbIndices.flatMap(i => round.answers(i).map(withoutLeftOut(enabledSources(i).name, _)))
    val postAnswers = postArbIndices.flatMap(i => round.answers(i).map(withoutLeftOut(enabledSources(i).name, _)))
    val (v2Flush, otherPreOffers) = preAnswers.partition(_._1 == configs.CandidateSourceConfig.LithosDexV2Flush)
    // Dependency order: pre-arb batchers, then arb/V2 settlements, then post-arb V1 LithosDex.
    val offered = otherPreOffers ++
      arbStage.flatMap(stage => round.arbAnswer.map(withoutLeftOut(stage.name, _))) ++
      postAnswers
    val late = (enabledSources.indices.filter(i => round.answers(i).isEmpty).map(i => enabledSources(i).name) ++
      arbStage.filter(_ => round.arbAnswer.isEmpty).map(_.name)).toSet
    // Charge the signed genesis bytes and cost before admitting source bundles.
    val genesis = currentPackage.map(_.collateral)
    val genesisBytes = genesis.map(_.signedSizeBytes.toLong).getOrElse(0L)
    val genesisCost = genesis.map(_.cost).getOrElse(0L)
    // With every slot taken the round collects nothing, rather than assembling on this mailbox.
    round.budgets
      .flatMap { case (blockBudget, packageBudget) => collection.submit {
        val budget = packageBudget.less(genesisBytes, genesisCost)
        def arbStartOf(list: Seq[(String, Seq[CandidateBundle])]): Int =
          list.takeWhile(_._1 != configs.CandidateSourceConfig.Arb).map(_._2.size).sum
        // Arb's floor: the sources before it leave it its share of the package, up to what it offered
        val arbOffered = arbStage.flatMap(stage => offered.find(_._1 == stage.name)).toSeq.flatMap(_._2)
        val bundles = offered.flatMap(_._2)
        def unsecured(bundle: CandidateBundle): Seq[transactions.candidate.CapitalEntry] =
          bundle.capital.filter(_.rollupConfig.isEmpty)
        def allCollected(l: CandidateCapital, tu: Option[CandidateTx]): Boolean =
          l.entries.forall(e => e.rollupConfig.nonEmpty || tu.exists(_.inputIds(e.outputId)))
        def admitWith(capBudget: CandidateBudget, candidateBundles: Seq[CandidateBundle],
                      candidateArb: Seq[CandidateBundle], arbStart: Int)
        : (Vector[CandidateBundle], Vector[CandidateTx], Vector[CandidateRefusal], CandidateCapital, Option[CandidateTx], Option[CandidateTx]) = {
          val res = CandidateBundle.reserve(capBudget, config.arbReservedShare, candidateArb)
          val (k, t, r) = CandidateBundle.admit(candidateBundles, totalTxLimit, capBudget,
            reserved = res, reservedFrom = arbStart)
          val l = capitalFor(height, k, t.iterator.flatMap(_.inputIds).toSet)
          val (fittedTopUp, rawTopUp) = buildAndFitTopUp(height, l, t, budget, genesis)
          (k, t, r, l, fittedTopUp, rawTopUp)
        }
        val (kept0, txs0, refused0, ledger0, topUp0, rawTopUp0) =
          admitWith(budget, bundles, arbOffered, arbStartOf(offered))
        // Under useTruePropCollection = true, revenue outputs sit at Contract.SIGMA_TRUE: never mine them unless the
        // holding top-up lands in the same block AND spends EVERY revenue entry (respecting MaxRevenueInputs = 74).
        val (kept, txs, refused, ledger, topUp) =
          if (!config.useTruePropCollection || allCollected(ledger0, topUp0))
            (kept0, txs0, refused0, ledger0, topUp0)
          else {
            val cappedOffered = {
              var seenCap = 0
              var droppedTxIds = Set.empty[String]
              offered.map { case (name, bs) =>
                name -> bs.filter { b =>
                  if (b.members.exists(tx => droppedTxIds.contains(tx.id)) ||
                      b.packageParents.exists(droppedTxIds.contains)) {
                    droppedTxIds ++= b.members.map(_.id)
                    droppedTxIds ++= unsecured(b).map(_.parentTxId)
                    false
                  } else if (unsecured(b).isEmpty) true
                  else if (seenCap + unsecured(b).size <= transactions.candidate.CandidateTopUp.MaxRevenueInputs) {
                    seenCap += unsecured(b).size; true
                  } else {
                    droppedTxIds ++= b.members.map(_.id)
                    droppedTxIds ++= unsecured(b).map(_.parentTxId)
                    false
                  }
                }
              }
            }
            val cappedBundles = cappedOffered.flatMap(_._2)
            val cappedArb = arbStage.flatMap(stage => cappedOffered.find(_._1 == stage.name)).toSeq.flatMap(_._2)
            val tighter = rawTopUp0.fold(budget)(oversized => budget.less(oversized.sizeBytes.toLong, oversized.cost))
            val (k2, t2, r2, l2, tu2, _) = admitWith(tighter, cappedBundles, cappedArb, arbStartOf(cappedOffered))
            if (allCollected(l2, tu2)) (k2, t2, r2, l2, tu2)
            else {
              logger.warn(s"Dropping uncollected SIGMA_TRUE revenue bundles for block $height because holding top-up could not cover all entries")
              var droppedTxIds = bundles.iterator.filter(b => unsecured(b).nonEmpty)
                .flatMap(b => b.members.iterator.map(_.id) ++ unsecured(b).iterator.map(_.parentTxId)).toSet
              var changed = true
              while (changed) {
                changed = false
                bundles.foreach { b =>
                  val touches = b.members.exists(tx => droppedTxIds.contains(tx.id)) ||
                    b.packageParents.exists(droppedTxIds.contains)
                  if (touches) {
                    val add = b.members.iterator.map(_.id).filterNot(droppedTxIds.contains).toSeq
                    if (add.nonEmpty) { droppedTxIds ++= add; changed = true }
                  }
                }
              }
              def isSafe(b: CandidateBundle): Boolean =
                unsecured(b).isEmpty &&
                !b.members.exists(tx => droppedTxIds.contains(tx.id)) &&
                !b.packageParents.exists(droppedTxIds.contains)
              val safeOffered = offered.map { case (n, bs) => n -> bs.filter(isSafe) }
              val safeBundles = safeOffered.flatMap(_._2)
              val safeArb = arbStage.flatMap(stage => safeOffered.find(_._1 == stage.name)).toSeq.flatMap(_._2)
              val safeRes = CandidateBundle.reserve(budget, config.arbReservedShare, safeArb)
              val (ks, ts, rs) = CandidateBundle.admit(safeBundles, totalTxLimit, budget,
                reserved = safeRes, reservedFrom = arbStartOf(safeOffered))
              val safeLedger = capitalFor(height, ks, ts.iterator.flatMap(_.inputIds).toSet)
              val (safeTopUp, _) = buildAndFitTopUp(height, safeLedger, ts, budget, genesis)
              (ks, ts, rs, safeLedger, safeTopUp)
            }
          }
        logRefusals("package", height, refused)
        // A flush can use only space and boxes left by the other work, including the holding top-up.
        val (flushBundles, flushTxs) =
          if (v2Flush.forall(_._2.isEmpty)) {
            (Vector.empty, Vector.empty)
          } else {
            val earlierTxs       = txs ++ topUp
            val claimedInputIds  = earlierTxs.iterator.flatMap(_.inputIds).toSet ++ genesis.map(_.collateralId)
            val remainingBudget  = budget.less(earlierTxs.map(_.sizeBytes.toLong).sum, earlierTxs.map(_.cost).sum)
            val unconflicted     = v2Flush.flatMap(_._2).filterNot(_.members.exists(_.inputIds.exists(claimedInputIds)))
            val (admittedBundles, admittedMembers, flushRefusals) =
              CandidateBundle.admit(unconflicted, totalTxLimit - txs.size, remainingBudget)
            logRefusals("V2 flush allowance", height, flushRefusals)
            (admittedBundles, admittedMembers)
          }
        val withFlush = txs ++ flushTxs
        if (config.logBudgets)
          logBudgets(height, offered ++ v2Flush, kept ++ flushBundles, withFlush, topUp,
            genesisBytes, genesisCost, blockBudget, packageBudget)
        val selected = withFlush.iterator.map(_.id).toSet
        val from = (offered ++ v2Flush).collect {
          case (name, bundles) if bundles.exists(_.members.exists(tx => selected.contains(tx.id))) => name
        }.toSet
        // Revenue per member, credited to whichever transaction created the output, so these sum to
        // exactly the package revenue reported alongside them.
        val revenue = ledger.entries.groupBy(_.parentTxId)
          .map { case (txId, entries) => txId -> entries.map(_.value).sum }
        val protocol = offered.collect {
          case (name, bundles) if configs.CandidateSourceConfig.Protocol.contains(name) =>
            bundles.flatMap(_.members).filter(tx =>
              tx.kind != CandidateTx.MempoolAncestor && selected.contains(tx.id)).map(_.id)
        }.flatten.toSet
        val atomic = kept.collect {
          case b if b.members.exists(tx => transactions.batching.arb.ArbKind.StakeBearing.contains(tx.kind)) =>
            b.members.filter(tx => transactions.batching.arb.ArbKind.StakeBearing.contains(tx.kind)).map(_.id).toSet
        }.filter(_.size > 1)
        // Carried so the served job can report what the packing was actually measured against.
        // Unbounded means the node's parameters could not be read, which is not a limit to publish.
        BlockTxsCollected(attempt, withFlush ++ topUp, ledger.availableErg, from, late,
          Some(blockBudget).filterNot(_ == CandidateBudget.Unbounded),
          Some(packageBudget).filterNot(_ == CandidateBudget.Unbounded), revenue, protocol, atomic)
      }.getOrElse(Future.failed(new java.util.concurrent.RejectedExecutionException(
        "every engine candidate worker is busy")))
      }
      .onComplete {
        case Success(msg) => self ! msg
        case Failure(ex) =>
          logger.warn(s"Could not collect block transactions for $height: ${ex.getMessage}")
          self ! BlockTxsCollected(attempt, Seq.empty[CandidateTx], late = late)
      }
  }

  /** Credits each admitted revenue output once. */
  private def capitalFor(height: Int, kept: Seq[CandidateBundle], spent: Set[String]): CandidateCapital =
    kept.flatMap(_.capital).filterNot(entry => spent(entry.outputId)).foldLeft(CandidateCapital(height)) {
      (ledger, entry) =>
        // Two sources naming one output is a defect in a source, and the box is spendable once
        // either way. Taking the first keeps the rest of the package rather than losing it here.
        if (ledger.entries.exists(_.outputId == entry.outputId)) {
          logger.warn(s"Candidate output ${entry.outputId} was declared twice for block $height; " +
            "the later declaration is ignored")
          ledger
        } else ledger.credit(entry)
    }

  private def buildAndFitTopUp(height: Int,
                               ledger: CandidateCapital,
                               selected: Seq[CandidateTx],
                               budget: CandidateBudget,
                               genesis: Option[CollateralData]): (Option[CandidateTx], Option[CandidateTx]) = {
    if (ledger.entries.isEmpty) (None, None)
    else {
      val remaining = budget.less(selected.map(_.sizeBytes.toLong).sum, selected.map(_.cost).sum)
      val built = genesis.flatMap(data => Try(client.execute(ctx =>
        transactions.candidate.CandidateTopUp.build(ctx, prover, data, ledger, height))).toOption.flatten)
      // Under default P2PK collection, dropped top-ups stay spendable in a later block; under useTruePropCollection
      // the caller retries with top-up headroom or fails closed.
      val fitted = built.filter { tx =>
        val fits = tx.sizeBytes <= remaining.maxBytes && tx.cost <= remaining.maxCost
        if (!fits) logger.info(s"Holding top-up for block $height does not fit what is left of the " +
          s"package budget (${tx.sizeBytes}B, ${tx.cost} cost)")
        fits
      }
      (fitted, built)
    }
  }

  /** The node limits read for one height, reused by that height's refreshes. A failed read is not kept. */
  private var budgetsRead = Option.empty[(Int, Future[(CandidateBudget, CandidateBudget)])]

  /** Active node limits and the configured package share, read off the mailbox once per height. */
  private def readBudgets(height: Int): Future[(CandidateBudget, CandidateBudget)] = {
    val read = budgetsRead match {
      case Some((`height`, cached)) if !cached.value.exists(_.isFailure) => cached
      case _ =>
        val fresh = Future(client.execute { ctx =>
          val parameters = ctx.getDataSource.getParameters
          val block = CandidateBudget(parameters.getMaxBlockSize, parameters.getMaxBlockCost)
          val pkg = CandidateBudget.of(block.maxBytes, block.maxCost, config.blockShare)
          lastPackageBudget = Some(pkg)
          block -> pkg
        })(refreshEc)
        budgetsRead = Some(height -> fresh)
        fresh
    }
    read.recover { case ex =>
      logger.warn(s"Cannot read candidate budgets for block $height: ${ex.getMessage}")
      CandidateBudget.Unbounded -> CandidateBudget.Unbounded
    }
  }

  /** Source contributions count shared ancestors once, in package admission order. */
  private def logBudgets(height: Int, sources: Seq[(String, Seq[CandidateBundle])],
                          kept: Seq[CandidateBundle], txs: Seq[CandidateTx], topUp: Option[CandidateTx],
                          genesisBytes: Long, genesisCost: Long,
                          block: CandidateBudget, budget: CandidateBudget): Unit = {
    val admitted = kept.toSet
    var charged = Set.empty[String]
    sources.foreach { case (name, offered) =>
      val fitted = CandidateBundle.select(offered, limitsFor(name).maxTxs)
      val contributed = offered.filter(admitted.contains).flatMap(_.members).filter { tx =>
        val first = !charged.contains(tx.id)
        charged += tx.id
        first
      }
      val limits = limitsFor(name)
      logger.info(s"Block $height src=$name | txs=${fitted.size}/${limits.maxTxs}, " +
        s"bytes=${fitted.map(_.sizeBytes.toLong).sum}/${limits.maxBytes}, " +
        s"cost=${fitted.map(_.cost).sum}/${limits.maxCost}; package contribution: " +
        s"txs=${contributed.size}, bytes=${contributed.map(_.sizeBytes.toLong).sum}, cost=${contributed.map(_.cost).sum}")
    }
    val bytes = genesisBytes + txs.map(_.sizeBytes.toLong).sum + topUp.map(_.sizeBytes.toLong).getOrElse(0L)
    val cost = genesisCost + txs.map(_.cost).sum + topUp.map(_.cost).getOrElse(0L)
    logger.info(s"Block $height package budgets: bytes=$bytes/${budget.maxBytes}, cost=$cost/${budget.maxCost}; " +
      s"block limits: bytes=${block.maxBytes}, cost=${block.maxCost}; " +
      s"genesis: bytes=$genesisBytes, cost=$genesisCost; " +
      s"top-up: bytes=${topUp.map(_.sizeBytes).getOrElse(0)}, cost=${topUp.map(_.cost).getOrElse(0L)}; " +
      "carried ancestors count only the cost the node reported")
  }

  private def startRefresh(): Unit =
    if (!refreshing) {
      refreshing = true
      refreshParent = parentId
      val parent = parentId
      val height = blockHeight
      val cached = collateralSet
      if (height > 0) followParent()
      Future {
        client.execute { ctx =>
          val tracked = tracking.flatMap(_.at(height - 1, parent, 100.millis))
          CollateralSetLoaded(tracked.map(s => txBuilder.parseCollateral(ctx, s.collateral.values.toVector, cached))
            .getOrElse(txBuilder.loadCollateral(ctx)))
        }
      }(refreshEc).onComplete {
        case Success(msg) => self ! msg
        case Failure(ex) => self ! RefreshFailed(ex)
      }
    }
}

object CandidateBuilder {

  /** How many times a failed genesis build is retried before the block is left to solo mining. */
  private[mining] final val MaxBuildRetries = 2

  /** How long after a block to run the collateral refresh, so it is not competing with the build. */
  private[mining] final val PostBlockRefreshDelay: FiniteDuration = 2.seconds

  /** Most of `blockTxTimeout` held back from sources for admission and the top-up; never over a quarter of it. */
  private[mining] final val MaxAssemblyReserveMs = 2000

  /** Number of blocks to exclude a spent collateral box still reported by the indexer. */
  private[mining] final val SpentMemoryBlocks: Int = 3

  /** The batchers whose admitted bundles the arb stage builds on, and waits for. */
  private[mining] final val ArbBasisSources: Set[String] =
    Set(configs.CandidateSourceConfig.LithosDex, configs.CandidateSourceConfig.ErgoDex,
      configs.CandidateSourceConfig.SigmaFi)

  /** Scheduler tick and manual trigger for the background collateral refresh. */
  private[mining] case object RefreshCollateralSet

  private[mining] case class CollateralSetLoaded(boxes: Seq[CollateralCandidate])

  private[mining] case class RefreshFailed(ex: Throwable)

  private[mining] case class GenesisReady(generation: UUID, blockHeight: Int,
                                          loaded: Option[Seq[CollateralCandidate]],
                                          chosenId: String,
                                          data: CollateralData)

  private[mining] case class CollectionAttempt(id: UUID, height: Int, genesisId: String, startedAt: Long,
                                              refresh: Boolean = false, catchUp: Boolean = false)

  /** One source's admitted bundles for a round; empty when it failed. `index` is its place among enabled sources. */
  private[mining] case class SourceAnswered(attempt: CollectionAttempt, index: Int, bundles: Seq[CandidateBundle])

  /** A round's source deadline: stop waiting on sources that have not answered. */
  private[mining] case class SourcesDue(attempt: CollectionAttempt)

  /** The arb stage's admitted bundles for a round; empty when it failed. */
  private[mining] case class ArbAnswered(attempt: CollectionAttempt, bundles: Seq[CandidateBundle])

  /**
   * @param from     names of the sources whose transactions `txs` carries
   * @param late     names of the sources that had not answered when `txs` was assembled
   * @param protocol ids of the admitted rollup and emission transactions, ancestors excluded
   */
  private[mining] case class BlockTxsCollected(attempt: CollectionAttempt, txs: Seq[CandidateTx], revenue: Long = 0L,
                                               from: Set[String] = Set.empty, late: Set[String] = Set.empty,
                                               limits: Option[CandidateBudget] = None,
                                               share: Option[CandidateBudget] = None,
                                               revenueByTx: Map[String, Long] = Map.empty,
                                               protocol: Set[String] = Set.empty,
                                               atomicGroups: Seq[Set[String]] = Seq.empty)

  private[mining] case class CollectTimedOut(attempt: CollectionAttempt)

  private[mining] case class BuildFailed(generation: UUID, blockHeight: Int, failedId: Option[String], ex: Throwable)
}
