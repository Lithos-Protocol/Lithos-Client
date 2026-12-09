import api._
import com.google.inject.AbstractModule
import configs.{ConfigValidationException, NodeContext}
import org.slf4j.LoggerFactory
import play.api.{Configuration, Environment}
import play.libs.akka.AkkaGuiceSupport
import state.synchronization._
import state.persistence.StateSnapshotActor
import tasks.{LD2Maintenance, MDSyncTask, RollupSyncTask, StartMiningServer, StartupTasks}
import transactions.rollups.{CommitmentSends, DataBoxSource, MinerPropositionSource, RollupEvaluator, RollupProcessor, RollupPublisher}
import utils.Globals

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.util.Try

class Module(environment: Environment, configuration: Configuration) extends AbstractModule with AkkaGuiceSupport
{
  @Override
  override def configure(): Unit = {

    // Validate all configuration before constructing components that depend on it.
    haltOnConfigProblem {
      configs.Configs.validateAll(configuration)

      // Convert NodeConfig startup failures into the same concise configuration report.
      Globals.setConfigs(configuration)
    }

    // Share one NodeContext across all consumers.
    bind(classOf[NodeContext]).toInstance(Globals.getNodeConfig)

    // Compile contracts once because the Sigma compiler mutates shared state during construction.
    bind(classOf[SyncProtocolContext]).toInstance {
      val nodeContext = Globals.getNodeConfig
      SyncProtocolContext(nodeContext.getNetwork, new configs.SyncConfig(configuration).startHeight,
        nodeContext.getNodeWallet.contract.hashedPropBytes)
    }

    // Bind the disk-backed data-box and miner-proposition sources so consumers can substitute them in tests.
    bind(classOf[DataBoxSource]).toInstance(DataBoxSource.Stored)
    bind(classOf[MinerPropositionSource]).toInstance(MinerPropositionSource.Stored)
    // The engine records every registration and commitment change here; the loop and the API read it.
    bind(classOf[CommitmentSends]).toInstance(CommitmentSends.Shared)

    // The one NISP store the stratum writes super shares into, for readers outside the mining path.
    bind(classOf[nisp.NISPStorage]).toInstance(Globals.nispDB)

    // Bindings
    bind(classOf[stats.DexStatsSource]).to(classOf[stats.NodeDexStatsSource])
    bind(classOf[stats.PoolStatsSource]).to(classOf[stats.NodeDexStatsSource])
    bind(classOf[stats.V2StatsSource]).to(classOf[stats.NodeV2StatsSource])
    bindActor(classOf[stats.StatsCollector], "stats-collector", p =>
      p.withDispatcher("lithos-contexts.stats-dispatcher").withMailbox("stats-mailbox"))
    bindActor(classOf[StateSnapshotActor], "state-snapshot", p => p.withDispatcher("lithos-contexts.database-dispatcher"))
    bindActor(classOf[StateFrame], "state-frame", p => p.withDispatcher("lithos-contexts.sync-dispatcher"))
    bindActor(classOf[MempoolView], "mempool-view", p => p.withDispatcher("lithos-contexts.sync-dispatcher"))
    bindActor(classOf[SyncHandler], "sync-handler", p => p.withDispatcher("lithos-contexts.sync-dispatcher"))

    bindActor(classOf[transactions.engine.TransactionEngine], "transaction-engine", p => p.withDispatcher("lithos-contexts.tx-dispatcher"))
    bindActor(classOf[RollupEvaluator],      "rollup-evaluator",      p => p.withDispatcher("lithos-contexts.tx-dispatcher"))
    bindActor(classOf[RollupProcessor], "transaction-processor", p => p.withDispatcher("lithos-contexts.tx-dispatcher"))
    bindActor(classOf[RollupPublisher], "transaction-publisher", p => p.withDispatcher("lithos-contexts.tx-dispatcher"))

    // Batchers run whether or not this node mines: broadcasts need no stratum, and the stratum asks them
    // for block transactions only when it is running.
    bindActor(classOf[transactions.batching.ergodex.ErgoDexBatcher], "ergodex-batcher")
    bindActor(classOf[transactions.batching.lithosdex.LithosDexBatcher], "lithosdex-batcher")
    bindActor(classOf[transactions.batching.forwards.ForwardsBatcher], "forwards-batcher")
    bindActor(classOf[transactions.batching.sigmafi.zc.ZcBatcher], "sigmafi-batcher")
    // Follows ZC boxes for the API whether or not this node mines; idle when sigmafi.zc.enabled is off.
    bindActor(classOf[transactions.batching.sigmafi.zc.ZcFeed], "zc-feed")

    bind(classOf[BlocksApi]).to(classOf[BlocksApiImpl])
    bind(classOf[CollateralMarketApi]).to(classOf[CollateralMarketApiImpl])
    bind(classOf[InfoApi]).to(classOf[InfoApiImpl])
    bind(classOf[MiningApi]).to(classOf[MiningApiImpl])
    bind(classOf[PaymentsApi]).to(classOf[PaymentsApiImpl])
    bind(classOf[LithosDexApi]).to(classOf[LithosDexApiImpl])
    bind(classOf[LDPoolsApi]).to(classOf[LDPoolsApiImpl])
    bind(classOf[ForwardsApi]).to(classOf[ForwardsApiImpl])
    bind(classOf[SigmaFiApi]).to(classOf[SigmaFiApiImpl])
    bind(classOf[OraclesApi]).to(classOf[OraclesApiImpl])
    bind(classOf[WalletApi]).to(classOf[WalletApiImpl])
    bind[StartupTasks](classOf[StartupTasks]).asEagerSingleton()
    bind[LD2Maintenance](classOf[LD2Maintenance]).asEagerSingleton()
    //bind[StartStratumServer](classOf[StartStratumServer]).asEagerSingleton()
    bind[StartMiningServer](classOf[StartMiningServer]).asEagerSingleton()
    bind[RollupSyncTask](classOf[RollupSyncTask]).asEagerSingleton()
    bind[MDSyncTask](classOf[MDSyncTask]).asEagerSingleton()

  }

  /** Reports configuration failures, flushes the logger, and exits with a failure status. */
  private def haltOnConfigProblem[A](f: => A): A =
    try f
    catch {
      case c: ConfigValidationException =>
        LoggerFactory.getLogger("Module").error("Got error during startup: ", c)
        removeOwnPidFile()
        Thread.sleep(1000)
        System.exit(1)
        throw c
    }

  /** Removes Play's PID file after early startup failure, but only when it names this process. */
  private def removeOwnPidFile(): Unit = {
    val logger = LoggerFactory.getLogger("Module")
    Try {
      val configured = configuration.getOptional[String]("play.server.pidfile.path").map(_.trim)
      // Play's sentinel for "write no pid file at all".
      if (!configured.contains("/dev/null")) {
        val path = configured.filter(_.nonEmpty).map(Paths.get(_)).getOrElse {
          val dir = sys.props.getOrElse("play.server.dir", sys.props.getOrElse("user.dir", "."))
          Paths.get(dir).resolve("RUNNING_PID")
        }
        // Java 8 exposes the process identifier as the prefix of "<pid>@<host>".
        val ownPid = ManagementFactory.getRuntimeMXBean.getName.takeWhile(_ != '@')
        if (Files.exists(path)) {
          val recorded = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim
          if (recorded == ownPid) {
            Files.delete(path)
            logger.info(s"Removed $path so the next start is not refused")
          } else
            logger.warn(s"Left $path in place: it names pid $recorded, not this process ($ownPid)")
        }
      }
    }.failed.foreach(ex =>
      // PID cleanup failure must not replace the original configuration error.
      logger.warn(s"Could not remove Play's RUNNING_PID file: ${ex.getMessage}"))
  }
}
