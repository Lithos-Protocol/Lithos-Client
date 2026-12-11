package configs

import akka.actor.ActorSystem

import scala.concurrent.ExecutionContext


class Contexts (system: ActorSystem) {

  // Name the dispatcher block when lookup fails during component construction.
  private def dispatcher(name: String): ExecutionContext =
    try system.dispatchers.lookup(Contexts.key(name))
    catch {
      case t: Throwable => Configs.fail(Contexts.key(name),
        s"no dispatcher could be loaded for this name: check the ${Contexts.key(name)} block in " +
          s"application.conf (${t.getMessage})")
    }

  val stratumContext:      ExecutionContext = dispatcher(Contexts.Stratum)
  val pollingContext:      ExecutionContext = dispatcher(Contexts.Polling)
  val syncContext:         ExecutionContext = dispatcher(Contexts.Sync)
  val txContext:      ExecutionContext = dispatcher(Contexts.Tx)
  val dexContext:     ExecutionContext = dispatcher(Contexts.Dex)
  val databaseContext: ExecutionContext = dispatcher(Contexts.Database)
  // No snapshot-I/O entry: StateSnapshotActor looks that dispatcher up itself, and
  // ConfigValidation already requires a block for every name in Contexts.Names.
}

object Contexts {

  final val Stratum: String = "stratum-dispatcher"
  final val Polling: String = "polling-dispatcher"
  final val Sync:    String = "sync-dispatcher"
  final val Tx:      String = "tx-dispatcher"
  final val Dex:     String = "dex-dispatcher"
  final val Database: String = "database-dispatcher"
  final val SnapshotIo: String = "snapshot-io-dispatcher"
  final val CandidateIo: String = "candidate-io-dispatcher"
  final val MiningControlIo: String = "mining-control-io-dispatcher"
  final val Genesis: String = "genesis-dispatcher"
  final val EngineIo: String = "engine-io-dispatcher"
  final val MempoolIo: String = "mempool-io-dispatcher"
  final val WalletIo: String = "wallet-io-dispatcher"
  final val WalletMaintenance: String = "wallet-maintenance-dispatcher"
  final val EngineCandidate: String = "engine-candidate-dispatcher"
  final val CriticalWallet: String = "critical-wallet-dispatcher"
  final val CriticalTx: String = "critical-tx-dispatcher"
  final val BatchingIo: String = "batching-io-dispatcher"
  final val LithosDexBatchingIo: String = "lithosdex-batching-io-dispatcher"
  final val ForwardsBatchingIo: String = "forwards-batching-io-dispatcher"
  final val SigmaFiBatchingIo: String = "sigmafi-batching-io-dispatcher"
  final val ArbIo: String = "arb-io-dispatcher"
  final val CandidateTracking = "candidate-tracking-dispatcher"
  final val PoolTracking: String = "pool-tracking-dispatcher"
  final val Stats: String = "stats-dispatcher"
  final val StatsRead: String = "stats-read-dispatcher"
  final val StatsStore: String = "stats-store-dispatcher"
  final val MiningStats: String = "mining-stats-dispatcher"

  /** Dispatcher names shared with startup configuration validation. */
  final val Names: Seq[String] = Seq(Stratum, Polling, Sync, Tx, Dex, Database, SnapshotIo,
    CandidateIo, MiningControlIo, Genesis, EngineIo, MempoolIo, WalletIo, WalletMaintenance, EngineCandidate, CriticalWallet, CriticalTx,
    BatchingIo, LithosDexBatchingIo, ForwardsBatchingIo, SigmaFiBatchingIo, ArbIo, PoolTracking, CandidateTracking, Stats, StatsRead, StatsStore, MiningStats)

  def key(name: String): String = s"lithos-contexts.$name"
}
