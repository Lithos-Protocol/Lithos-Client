package tasks

import akka.Done
import akka.actor.{ActorRef, ActorSystem, CoordinatedShutdown}
import configs.TasksConfig.TaskConfiguration
import configs._
import lfsm.LFSMHelpers
import mining.MiningStratumServer
import org.slf4j.{Logger, LoggerFactory}
import play.api.Configuration
import transactions.batching.lithosdex.{LD2ArbSource, LD2CandidateFlush}
import transactions.rollups.{CommitmentTransactions, DataBoxSource}
import stratum.data.{Data, Options}
import utils.Globals

import java.math.BigInteger
import javax.inject.{Inject, Named, Singleton}
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}
import scala.language.postfixOps
import scala.util.{Failure, Success, Try}

/**
 * Eager singleton that bootstraps the actor-based mining server.
 *
 * Mirrors the setup logic of StartStratumServer but creates a MiningStratumServer
 * instead of ErgoStratumServer.  Block-template polling is handled internally by
 * LithosPool, so no external scheduler is registered here.
 *
 * Uses the same `stratum-server` task config key as the legacy server — only one
 * of the two startup tasks should be enabled at a time via application.conf.
 */
@Singleton
class StartMiningServer @Inject()(system: ActorSystem, config: Configuration,
                                  cs: CoordinatedShutdown,
                                  @Named("state-frame") stateFrame: ActorRef,
                                  @Named("transaction-processor") transactionProcessor: ActorRef,
                                  @Named("transaction-engine") emissionHandler: ActorRef,
                                  @Named("ergodex-batcher") ergoDexBatcher: ActorRef,
                                  @Named("lithosdex-batcher") lithosDexBatcher: ActorRef,
                                  @Named("forwards-batcher") forwardsBatcher: ActorRef,
                                  @Named("sigmafi-batcher") sigmaFiBatcher: ActorRef,
                                  @Named("stats-collector") statsCollector: ActorRef,
                                  @Named("mempool-view") mempoolView: ActorRef,
                                  poolTracker: transactions.batching.tracking.PoolTracker,
                                  arbStakes: transactions.batching.arb.ArbStake,
                                  machinaHandoff: transactions.batching.arb.MachinaHandoff,
                                  zcTracker: transactions.batching.sigmafi.zc.ZcTracker,
                                  zcResolver: transactions.batching.sigmafi.zc.ZcResolver) {

  val logger: Logger = LoggerFactory.getLogger("StartMiningServer")

  val taskConfig: TaskConfiguration = new TasksConfig(config).stratumServerTaskConfig
  val stratumParams: StratumConfig  = new StratumConfig(config)
  val nodeConfig: NodeConfig        = Globals.getNodeConfig
  val commitments                   = new CommitmentTransactions(nodeConfig, DataBoxSource.Stored)
  val contexts: Contexts            = new Contexts(system)
  private val statsConfig = StatsConfig(config)

  if (taskConfig.enabled) {
    logger.info("Starting actor-based Mining Server")

    // Retrieve the committed difficulty (tau) from the on-chain state, identical
    // to the approach used by StartStratumServer.
    val tau: Try[BigInteger] = {
      if(!stratumParams.forceConfigDifficulty) {
        nodeConfig.getClient.execute { ctx =>
          commitments.committedScore(ctx, stratumParams.diff, "stratum mining").map { s =>
            LFSMHelpers.convertTauOrScore(s).bigInteger
          }
        }
      }else{
        logger.warn("forceConfigDiff is enabled in the configuration file.")
        logger.warn("NISPs mined and submitted in this manner may be considered fraudulent")
        Try{
            LFSMHelpers.parseDiffValueForStratum(stratumParams.diff).get
        }
      }
    }

    tau match {
      case Success(t) =>
        val options = new Options(
          stratumParams.extraNonce1Size,
          256,
          stratumParams.connectionTimeout,
          stratumParams.blockRefreshInterval,
          nodeConfig.getNodeUrl,
          t,
          new Data()
        )


        if (stratumParams.reduceShareMessages) {
          // Must be the multiplier the job itself advertises, or this banner reports a difficulty
          // no miner is ever served.
          val multiplier = stratumParams.reductionMultiplier
          val displayTau = t.divide(BigInteger.valueOf(multiplier))
          logger.info(s"Reduced share messages enabled: stratum diff is ${multiplier}x real diff")
          logger.info(s"Stratum tau: $displayTau (score: ${LFSMHelpers.convertTauOrScore(displayTau)})")
        }
        logger.info(s"Using tau $t (score: ${LFSMHelpers.convertTauOrScore(t)}) for NISPs")
        if (stratumParams.niceHashMode)
          logger.info("NiceHash mode enabled: mining.set_difficulty carries each job's share difficulty " +
            "instead of 1. Mining software other than NiceHash may misread it")

        // Started only when enabled: the walk is a standing timer against the node, and a source
        // that is off is never asked for anything either.
        val rentLimits = stratumParams.candidate.limitsFor(configs.CandidateSourceConfig.Rent)
        val rentSource = if (!rentLimits.enabled) None else Some(
          mining.MiningMessages.CandidateSource(configs.CandidateSourceConfig.Rent,
            system.actorOf(akka.actor.Props(new transactions.rent.StorageRentSource(
              nodeConfig, configs.RentConfig(config), rentLimits,
              stratumParams.candidate.useTruePropCollection)), "storage-rent-source")))
        // Started either way: a node collecting rent itself pays it to the lender whether or not this
        // client's own sweep is on.
        system.actorOf(akka.actor.Props(new transactions.rent.RentClaimWatch(nodeConfig, stateFrame)),
          "rent-claim-watch")

        // Batchers run from Module either way; this only decides whether the stratum asks them.
        def batcherSource(name: String, batcher: ActorRef): Option[mining.MiningMessages.CandidateSource] =
          if (!transactions.batching.Batcher.servesCandidates(config, name)) None
          else Some(mining.MiningMessages.CandidateSource(name, batcher))
        val lithosDexSource = batcherSource(configs.CandidateSourceConfig.LithosDex, lithosDexBatcher)
        val ergoDexSource = batcherSource(configs.CandidateSourceConfig.ErgoDex, ergoDexBatcher)
        val forwardsSource = batcherSource(configs.CandidateSourceConfig.Forwards, forwardsBatcher)
        val sigmaFiSource = batcherSource(configs.CandidateSourceConfig.SigmaFi, sigmaFiBatcher)

        // Optional candidate-only V2 hub flush; runs independently of arb and wallet mempool maintenance.
        val v2FlushName   = CandidateSourceConfig.LithosDexV2Flush
        val v2FlushLimits = stratumParams.candidate.limitsFor(v2FlushName)
        val v2FlushSource =
          if (!stratumParams.candidate.blockTransactions || !v2FlushLimits.enabled || v2FlushLimits.maxTxs <= 0) {
            None
          } else {
            Try(LD2ArbSource.configuredHub(config, nodeConfig)) match {
              case Success(Some((scripts, hubIds))) =>
                val flushActor = system.actorOf(
                  akka.actor.Props(new LD2CandidateFlush(
                    nodeConfig,
                    scripts,
                    hubIds,
                    v2FlushLimits,
                    math.min(transactions.batching.Batcher.buildBudgetMs(config), LD2CandidateFlush.MaxBuildMs.toLong)
                  )),
                  "lithosdex-v2-candidate-flush"
                )
                Some(mining.MiningMessages.CandidateSource(v2FlushName, flushActor))
              case Success(None) =>
                logger.debug("No LithosDex V2 hub deployment for this network; mining without V2 candidate flushes")
                None
              case Failure(ex) =>
                logger.warn(s"Ignoring invalid V2 candidate flush deployment: ${ex.getMessage}")
                None
            }
          }

        // Started only while arb is active: off, no arb code runs and the arb address is never read
        val arbSource = if (!ArbConfig.active(config)) None else {
          val ergoDexBatching = BatchingConfig(config, configs.CandidateSourceConfig.ErgoDex)
          val denied = ergoDexBatching.deniedPools ++ LithosDexBatchingConfig(config).batching.deniedPools
          val arbBudget = stratumParams.candidate.limitsFor(configs.CandidateSourceConfig.Arb).budget

          // Opt-in protected V2 close source wired only when batching.arb.lithosdexV2 IDs are configured.
          val externalSources = LD2ArbSource.ExternalSources(
            poolTracker = Some(poolTracker),
            zcTracker = Some(zcTracker),
            zcResolver = Some(zcResolver),
            machina = Some(machinaHandoff),
            ergoDexConfig = ergoDexBatching,
            deniedPools = denied
          )
          val protectedSource = Try(LD2ArbSource.configured(config, nodeConfig, emissionHandler, arbBudget,
            externalSources, stratumParams.candidate.useTruePropCollection)) match {
            case Success(sourceOpt) => sourceOpt
            case Failure(ex) =>
              logger.warn(s"Ignoring invalid V2 arbitrage deployment: ${ex.getMessage}")
              None
          }

          val arbActor = system.actorOf(
            akka.actor.Props(new transactions.batching.arb.ArbStage(
              nodeConfig,
              ArbConfig(config),
              ergoDexBatching,
              denied,
              poolTracker,
              arbStakes,
              stratumParams.candidate.useTruePropCollection,
              transactions.batching.arb.ArbStage.buildBudgetMs(transactions.batching.Batcher.buildBudgetMs(config)),
              machinaHandoff,
              Some(zcTracker),
              Some(zcResolver),
              Some(mempoolView),
              protectedSource,
              refillSeries = Some(configs.SigmaFiBatchingConfig(config)).exists(c => c.batching.enabled && c.seriesEnabled)
            )),
            "arb-stage"
          )
          Some(mining.MiningMessages.CandidateSource(
            configs.CandidateSourceConfig.Arb,
            arbActor,
            needsGenesis = protectedSource.nonEmpty
          ))
        }

        val server = new MiningStratumServer(
          system          = system,
          options         = options,
          useCollateral   = true,
          client          = nodeConfig.getClient,
          prover          = nodeConfig.getNodeWallet,
          apiKey          = nodeConfig.getNodeKey,
          reducedShareMessages = stratumParams.reduceShareMessages,
          reductionMultiplier = stratumParams.reductionMultiplier,
          nispDB          = Globals.nispDB,
          stateFrame      = stateFrame,
          forceConfigDiff = stratumParams.forceConfigDifficulty,
          diffRefreshInterval = stratumParams.diffRefreshInterval,
          candidateConfig = stratumParams.candidate,
          // Asked in this order for this miner's own block, so rollup work — submissions and fraud
          // proofs first — gets the slots ahead of collateral-queue maintenance.
          txSources       = Seq(
            mining.MiningMessages.CandidateSource(
              configs.CandidateSourceConfig.Rollups, transactionProcessor),
            mining.MiningMessages.CandidateSource(
              configs.CandidateSourceConfig.Emissions, emissionHandler)) ++ rentSource ++ forwardsSource ++ sigmaFiSource ++
            lithosDexSource ++ ergoDexSource ++ arbSource ++ v2FlushSource,
          rotateExtraNonceInterval = stratumParams.rotateExtraNonceInterval,
          niceHashMode = stratumParams.niceHashMode,
          statsCollector = if (statsConfig.enabled) Some(statsCollector) else None,
          statsRefreshIntervalMs = statsConfig.refreshIntervalMs
        )

        // ── shutdown hooks ───────────────────────────────────────────────────
        cs.addTask(CoordinatedShutdown.PhaseServiceUnbind, "close-mining-server") { () =>
          logger.info("Stopping actor-based mining server")
          Await.result(Future(server.stopListening())(contexts.stratumContext), 10 seconds)
          Future(Done.getInstance())(contexts.stratumContext)
        }
        cs.addJvmShutdownHook { () =>
          logger.info("Stopping actor-based mining server on JVM shutdown")
          server.stopListening()
        }

        // ── start TCP listener ───────────────────────────────────────────────
        // LithosPool.preStart handles node connectivity checks and the initial
        // block template fetch, so startListening is all that is needed here. A failed bind or accept
        // loop leaves rigs unable to connect, so it is logged rather than lost with the Future.
        val bindAddress = stratumParams.bindAddress
        val port        = stratumParams.stratumPort
        Future(server.startListening(port, bindAddress))(contexts.stratumContext)
          .failed.foreach { e =>
            logger.error(s"Stratum is not accepting rigs on $bindAddress, port $port: ${e.getMessage}. " +
              "Rigs cannot connect until the client restarts; check stratum.bindAddress and stratum.stratumPort", e)
          }(contexts.stratumContext)

      case Failure(e) =>
        logger.error("Failed to start mining server: could not retrieve on-chain difficulty", e)
    }
  } else {
    logger.info("Mining server was not enabled")
  }
}
