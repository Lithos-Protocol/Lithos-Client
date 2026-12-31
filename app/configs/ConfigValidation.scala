package configs

import lfsm.{CollateralParams, LFSMHelpers, RollupProtocol}
import org.ergoplatform.appkit.Parameters
import play.api.{ConfigLoader, Configuration}

import java.net.{InetAddress, URI}
import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Success, Try}

/** One wrong value: where it lives, what is wrong with it, and what to do about it. */
final case class ConfigProblem(key: String, problem: String)

object ConfigProblem {
  def render(problems: Seq[ConfigProblem]): String = {
    val body = problems.map(p => s"  ${p.key}\n      ${p.problem}").mkString("\n\n")
    val plural = if (problems.size == 1) "problem" else "problems"
    s"""|
        |The client found ${problems.size} configuration $plural and cannot start safely:
        |
        |$body
        |
        |Fix these in conf/application.conf and restart.""".stripMargin
  }
}

/** Thrown once at startup carrying every problem found, so one edit session fixes all of them. */
final class ConfigValidationException(problems: Seq[ConfigProblem])
  extends RuntimeException(ConfigProblem.render(problems))

/** Validates all runtime configuration before dependency injection constructs its consumers. */
object Configs {

  /** The BLAKE2b-256 of "hello", the api key `lithos.apiKeyHash` ships with. */
  final val ShippedApiKeyHash = "324dcf027dd4a30a932c441f365a25e86b173defa4b8e58948253471b81b72cf"

  /** Throws immediately for a single fatal problem found outside the batch validation pass. */
  def fail(key: String, problem: String): Nothing =
    throw new ConfigValidationException(Seq(ConfigProblem(key, problem)))

  def validateAll(config: Configuration): Unit = {
    val v = new ConfigValidator(config)
    v.bool("stats.enabled")
    val statsRefresh = v.range("stats.refreshIntervalMs", v.int("stats.refreshIntervalMs"),
      100, 60000, "milliseconds").getOrElse(StatsConfig.Default.refreshIntervalMs)
    val statsStale = v.range("stats.staleAfterMs", v.int("stats.staleAfterMs"),
      101, 3600000, "milliseconds").getOrElse(StatsConfig.Default.staleAfterMs)
    if (statsStale <= statsRefresh)
      v.problem("stats.staleAfterMs", "must exceed stats.refreshIntervalMs")
    v.bool("stats.dex.enabled")
    v.bool("stats.dex.v1.enabled")
    v.bool("stats.dex.v1.storage")
    v.bool("stats.dex.v2.enabled")
    val dexRefresh = v.range("stats.dex.refreshIntervalMs", v.int("stats.dex.refreshIntervalMs"),
      1000, 3600000, "milliseconds").getOrElse(StatsConfig.Default.dex.refreshIntervalMs)
    val dexStale = v.range("stats.dex.staleAfterMs", v.int("stats.dex.staleAfterMs"),
      1001, 86400000, "milliseconds").getOrElse(StatsConfig.Default.dex.staleAfterMs)
    if (dexStale <= dexRefresh) v.problem("stats.dex.staleAfterMs", "must exceed stats.dex.refreshIntervalMs")
    v.range("stats.dex.readTimeoutMs", v.int("stats.dex.readTimeoutMs"), 100, 30000, "milliseconds")
    v.range("stats.dex.refreshBudgetMs", v.int("stats.dex.refreshBudgetMs"), 100, 120000, "milliseconds")
    v.range("stats.dex.historyPages", v.int("stats.dex.historyPages"), 1, 50, "pages of 200 pool boxes")
    v.range("stats.dex.timestampLookups", v.int("stats.dex.timestampLookups"), 0, 250, "header timestamps")
    StatsStorageConfig.validate(v)
    MiningStatsConfig.validate(v)
    // ---- wallet ----
    // Absent keys fall back to WalletConfig.Default, so these bound what is supplied rather than
    // requiring it. The upper bounds are what the engine can actually honour, not taste.
    v.range("wallet.max-inputs", v.int("wallet.max-inputs"), 1,
      transactions.engine.EngineBroadcast.MaxSignedInputs, "inputs per selection")
    v.range("wallet.max-descriptors", v.int("wallet.max-descriptors"), 1, 1000000, "cached descriptors")
    v.longRange("wallet.max-descriptor-bytes", v.long("wallet.max-descriptor-bytes"),
      1024L, 1024L * 1024L * 1024L, "descriptor cache bytes")
    v.range("wallet.max-input-bytes", v.int("wallet.max-input-bytes"), 512, 1024 * 1024, "bytes per box")
    v.range("wallet.page-size", v.int("wallet.page-size"), 1, 10000, "boxes per node read")
    v.longRange("wallet.inventory-walk-timeout-ms", v.long("wallet.inventory-walk-timeout-ms"),
      1000L, 3600000L, "milliseconds")
    v.longRange("wallet.reservation-timeout-ms", v.long("wallet.reservation-timeout-ms"),
      1000L, 600000L, "milliseconds")
    v.longRange("wallet.node-call-timeout-ms", v.long("wallet.node-call-timeout-ms"),
      1000L, 600000L, "milliseconds")
    v.longRange("wallet.node-read-timeout-ms", v.long("wallet.node-read-timeout-ms"),
      1000L, 600000L, "milliseconds")
    v.range("wallet.node-max-response-bytes", v.int("wallet.node-max-response-bytes"),
      65536, 268435456, "bytes in one node response")
    val walletInputs = v.range("wallet.max-wallet-inputs", v.int("wallet.max-wallet-inputs"),
      1, 100000, "wallet inputs the engine may own at once")
    val optionalInputs = v.range("wallet.max-optional-inputs", v.int("wallet.max-optional-inputs"),
      1, 100000, "wallet inputs optional work may own at once")
    // Optional work must leave the engine room for a critical one. Above the engine ceiling the
    // reserve is negative and a fraud proof can be starved by a saturated consolidation queue.
    for (ceiling <- walletInputs; optional <- optionalInputs if optional > ceiling)
      v.problem("wallet.max-optional-inputs",
        s"$optional exceeds wallet.max-wallet-inputs ($ceiling), which leaves nothing for a NISP " +
          "submission or fraud proof to fund itself with")

    val consolidating = v.bool("wallet.consolidation.enabled")
    val mergeTarget = v.range("wallet.consolidation.target-utxos", v.int("wallet.consolidation.target-utxos"),
      1, Int.MaxValue, "desired total wallet UTXO count")
    v.longRange("wallet.consolidation.interval-ms", v.long("wallet.consolidation.interval-ms"),
      1000L, 86400000L, "milliseconds")
    v.range("wallet.consolidation.min-inputs", v.int("wallet.consolidation.min-inputs"),
      2, 4096, "inputs worth one consolidation")
    v.range("wallet.consolidation.num-transactions", v.int("wallet.consolidation.num-transactions"),
      1, 1000, "consolidations per pass")
    val attemptTimeout = v.longRange("wallet.consolidation.attempt-timeout-ms",
      v.long("wallet.consolidation.attempt-timeout-ms"), 10000L, 86400000L, "milliseconds")
    v.bool("wallet.reward-sweep.enabled")
    v.longRange("wallet.reward-sweep.interval-ms", v.long("wallet.reward-sweep.interval-ms"),
      60000L, 86400000L, "milliseconds")
    v.longRange("wallet.consolidation.request-timeout-ms", v.long("wallet.consolidation.request-timeout-ms"),
      1000L, 600000L, "milliseconds")
    // Below a few blocks a send a peer still holds is cancelled before it could be mined.
    v.bool("wallet.reconcile.cancel-stale-sends")
    v.range("wallet.reconcile.cancel-after-blocks", v.int("wallet.reconcile.cancel-after-blocks"),
      5, 1440, "blocks out of the mempool")
    v.longRange("wallet.reconcile.hold-ceiling-ms", v.long("wallet.reconcile.hold-ceiling-ms"),
      3600000L, 604800000L, "milliseconds")
    val seeding = v.bool("wallet.seed.on-initial-commitment")
    val seedTarget = v.range("wallet.seed.target-utxos", v.int("wallet.seed.target-utxos"), 2, 256,
      "plain wallet boxes after a seed")
    // Consolidation merges whenever the wallet is above its own target, so a lower one undoes the seed
    for (on <- seeding; merging <- consolidating; seeded <- seedTarget; merged <- mergeTarget
         if on && merging && seeded >= merged)
      v.problem("wallet.seed.target-utxos",
        s"$seeded is not below wallet.consolidation.target-utxos ($merged), so consolidation would merge the seed back")
    // A walk that runs to its own limit would leave the pass nothing to sign and send in
    for (attempt <- attemptTimeout; walk <- v.long("wallet.inventory-walk-timeout-ms") if attempt <= walk)
      v.problem("wallet.consolidation.attempt-timeout-ms",
        s"$attempt is not longer than wallet.inventory-walk-timeout-ms ($walk), so a pass whose wallet walk " +
          "takes that long expires before it can send")

    // ---- node ----
    v.url("node.url", v.string("node.url"))
    v.requireExisting("node.key", v.string("node.key"))
    // Empty shipped values are placeholders validated by NodeConfig after user configuration.
    v.requireExisting("node.storagePath", v.string("node.storagePath"))
    v.requireExisting("node.pass", v.string("node.pass"))
    v.requireExisting("node.networkType", v.string("node.networkType")).foreach { raw =>
      if (!Set("MAINNET", "TESTNET").contains(raw.trim.toUpperCase))
        v.problem("node.networkType", s""""$raw" is not a network type - use MAINNET or TESTNET""")
    }
    v.url("node.explorerURL", v.string("node.explorerURL"), allowDefaultSentinel = true)
    // Require an explicit address count so lender keys cannot exceed available wallet secrets.
    val numAddresses =
      v.range("node.numAddresses", v.intReq("node.numAddresses"), 1, 1000,
        "how many EIP-3 addresses the prover holds keys for")

    // ---- stratum ----
    v.requireExisting("stratum.diff", v.string("stratum.diff")).foreach { d =>
      LFSMHelpers.parseDiffValueForStratum(d) match {
        case Failure(_) =>
          v.problem("stratum.diff",
            s""""$d" is not a difficulty value. Format it as <number><K|M|G|T|P>, e.g. "4.0G" or "1.52M"""")
        case Success(tau) if tau.signum() <= 0 =>
          v.problem("stratum.diff", s""""$d" resolves to zero or negative difficulty""")
        case Success(_) => ()
      }
    }
    // Require keys that StratumConfig reads without defaults.
    v.port("stratum.stratumPort", v.intReq("stratum.stratumPort"))
    // Checks only that the value resolves. An address this machine does not hold fails at bind,
    // which stops the stratum alone rather than the whole client.
    v.string("stratum.bindAddress").foreach { raw =>
      if (raw.trim.isEmpty || Try(InetAddress.getByName(raw.trim)).isFailure)
        v.problem("stratum.bindAddress",
          s""""$raw" is not an IP address or host name. Write the address alone, without a port: "0.0.0.0" for every interface, or one of this machine's addresses""")
    }
    v.range("stratum.extraNonce1Size", v.intReq("stratum.extraNonce1Size"), 1, 8,
      "hex bytes of extraNonce1; 2 is recommended, higher invites duplicate shares")
    v.range("stratum.connectionTimeout", v.intReq("stratum.connectionTimeout"), 1000, 3600000, "ms")
    v.range("stratum.blockRefreshInterval", v.intReq("stratum.blockRefreshInterval"), 100, 600000, "ms")
    v.boolReq("stratum.reduceShareMessages")
    v.int("stratum.reductionMultiplier").foreach { m =>
      if (!StratumConfig.ReductionMultipliers.contains(m))
        v.problem("stratum.reductionMultiplier",
          s"$m is not one of ${StratumConfig.ReductionMultipliers.mkString(", ")}")
    }
    v.range("stratum.diffRefreshInterval", v.intReq("stratum.diffRefreshInterval"), 1000, 3600000, "ms")
    v.range("stratum.rotateExtraNonceInterval", v.int("stratum.rotateExtraNonceInterval"), 0, 3600000,
      "ms without work before extraNonce rotation; 0 disables it")
    v.bool("stratum.forceConfigDiff")
    v.bool("stratum.niceHashMode")

    // ---- stratum.candidate ----
    v.range("stratum.candidate.collateralPoolSize", v.int("stratum.candidate.collateralPoolSize"), 1, 100,
      "collateral boxes pre-loaded; the active set never holds more than 100")
    v.range("stratum.candidate.collateralRefreshInterval", v.int("stratum.candidate.collateralRefreshInterval"), 100, 3600000, "ms")
    v.string("stratum.candidate.collateralStrategy").foreach { strategy =>
      if (!CandidateConfig.CollateralStrategies.contains(strategy))
        v.problem("stratum.candidate.collateralStrategy",
          s"must be one of ${CandidateConfig.CollateralStrategies.mkString(", ")}")
    }
    v.range("stratum.candidate.clearanceAge", v.int("stratum.candidate.clearanceAge"),
      CandidateConfig.MinClearanceAge, CandidateConfig.MaxClearanceAge,
      "blocks a collateral box may stay live before it is drawn ahead of every bid")
    v.doubleRange("stratum.candidate.blockShare", v.double("stratum.candidate.blockShare"), 0.0, 1.0,
      "fraction of the block's byte and cost limits this client's package may claim")
    Seq(configs.CandidateSourceConfig.Rollups, configs.CandidateSourceConfig.Emissions,
      configs.CandidateSourceConfig.Rent, configs.CandidateSourceConfig.ErgoDex,
      configs.CandidateSourceConfig.LithosDex, configs.CandidateSourceConfig.Forwards, configs.CandidateSourceConfig.SigmaFi,
      configs.CandidateSourceConfig.Arb, configs.CandidateSourceConfig.LithosDexV2Flush).foreach { source =>
      val enabled = v.bool(s"stratum.candidate.sources.$source.enabled")
      val maxTxs = v.range(s"stratum.candidate.sources.$source.maxTxs",
        v.int(s"stratum.candidate.sources.$source.maxTxs"), 0, CandidateSourceConfig.MaxTxs, "transactions inserted per block")
      // A rent collection with several claims is a sweep plus the merge of its proceeds, so one slot
      // would refuse every such collection while the source kept building them.
      if (source == configs.CandidateSourceConfig.Rent && enabled.contains(true) && maxTxs.contains(1))
        v.problem(s"stratum.candidate.sources.$source.maxTxs",
          "must be at least 2 while rent is enabled: a collection is a sweep plus the transaction " +
            "folding its proceeds")
      v.longRange(s"stratum.candidate.sources.$source.maxBytes",
        v.long(s"stratum.candidate.sources.$source.maxBytes"), 0L, 8388608L, "serialized bytes per block")
      v.longRange(s"stratum.candidate.sources.$source.maxCost",
        v.long(s"stratum.candidate.sources.$source.maxCost"), 0L, 100000000L, "execution cost per block")
    }
    v.doubleRange("stratum.candidate.sources.arb.reservedShare", v.double("stratum.candidate.sources.arb.reservedShare"),
      0.0, 1.0, "fraction of the package's bytes and cost only arbitrage may use")
    v.range("stratum.candidate.genesisWaitMs", v.int("stratum.candidate.genesisWaitMs"), 0, 60000, "ms to wait for the genesis transaction before falling back to a solo candidate")
    v.range("stratum.candidate.mempoolRefreshMs", v.int("stratum.candidate.mempoolRefreshMs"), 0, 3600000, "ms between candidate refreshes within a block; 0 mines the block's initial transaction set")
    v.range("stratum.candidate.cacheRefreshMs", v.int("stratum.candidate.cacheRefreshMs"),
      configs.CandidateConfig.MinCacheRefreshMs, configs.CandidateConfig.MaxCacheRefreshMs,
      "ms between re-sending the served package, so the node keeps the job miners are on")
    v.range("stratum.candidate.blockTxTimeout", v.int("stratum.candidate.blockTxTimeout"), 0, 600000, "ms")
    v.range("stratum.candidate.sources.rent.startBehindBlocks",
      v.int("stratum.candidate.sources.rent.startBehindBlocks"), 0, 1000000,
      "blocks behind the due frontier the storage-rent walk begins at")
    v.range("stratum.candidate.sources.rent.scanIntervalMs",
      v.int("stratum.candidate.sources.rent.scanIntervalMs"), 1000, 3600000, "ms")
    v.range("stratum.candidate.sources.rollups.maxAncestorTxs",
      v.int("stratum.candidate.sources.rollups.maxAncestorTxs"), 0, 64,
      "unconfirmed transactions one rollup transaction may carry into the block")
    v.range("stratum.candidate.sources.rollups.payoutBroadcastAfterBlocks",
      v.int("stratum.candidate.sources.rollups.payoutBroadcastAfterBlocks"), 0, 720,
      "blocks after entering payout before broadcasting a funded payout to the mempool")
    v.range("stratum.candidate.sources.rollups.payoutBroadcastJitterBlocks",
      v.int("stratum.candidate.sources.rollups.payoutBroadcastJitterBlocks"), 0, 64,
      "deterministic block spread added per rollup and miner to payout broadcast delay")
    v.range("stratum.candidate.sources.rollups.payoutMaxBatchSize",
      v.int("stratum.candidate.sources.rollups.payoutMaxBatchSize"), 1, 256,
      "maximum number of miners paid in a single payout transaction")
    v.range("stratum.candidate.sources.rent.blocksPerScan",
      v.int("stratum.candidate.sources.rent.blocksPerScan"), 1, 10000, "blocks read per scan pass")
    v.range("stratum.candidate.sources.rent.lookaheadBlocks",
      v.int("stratum.candidate.sources.rent.lookaheadBlocks"), 0, 10000,
      "blocks the storage-rent walk reads past what is already due")
    v.bool("stratum.candidate.useTruePropCollection")
    v.bool("stratum.candidate.logTimings")
    v.bool("stratum.candidate.waitForBlockPackage")
    v.bool("stratum.candidate.logBudgets")
    v.longRange("stratum.candidate.minCandidateChangeRevenue",
      v.long("stratum.candidate.minCandidateChangeRevenue"), 0L, Long.MaxValue, "additional package revenue in nanoERG")
    v.bool("stratum.candidate.refreshForProtocolTxs")
    // Zero would take every refresh, which is what minCandidateChangeRevenue = 0 already does
    v.range("stratum.candidate.minNewProtocolTxs", v.int("stratum.candidate.minNewProtocolTxs"), 1, 1000,
      "rollup or emission transactions a refresh must add")
    v.range("stratum.candidate.pinnedInputs", v.int("stratum.candidate.pinnedInputs"), 0, 16,
      "wallet boxes set aside for transactions in this miner's own blocks")

    // ---- batching.ergodex ----
    v.bool(s"batching.ergodex.enabled")
    v.longRange("batching.ergodex.scanIntervalMs", v.long("batching.ergodex.scanIntervalMs"),
      5000L, 3600000L, "ms between order scans; each pages the node's indexer")
    v.range("batching.ergodex.maxTrackedOrders", v.int("batching.ergodex.maxTrackedOrders"), 1, 4096,
      "order ids held between scans")
    v.range("batching.ergodex.maxTrackedPools", v.int("batching.ergodex.maxTrackedPools"), 1, 1024,
      "pools held between scans")
    v.range("batching.ergodex.maxOrdersPerBlock", v.int("batching.ergodex.maxOrdersPerBlock"), 0, 100,
      "orders executed per block or broadcast pass")
    v.longRange("batching.ergodex.minRevenueNanoErg", v.long("batching.ergodex.minRevenueNanoErg"),
      0L, 1000000000000L, "nanoERG")
    v.longRange("batching.ergodex.broadcastMinRevenueNanoErg",
      v.long("batching.ergodex.broadcastMinRevenueNanoErg"), 0L, 1000000000000L, "nanoERG")
    v.longRange("batching.ergodex.broadcastMinerFeeCeiling",
      v.long("batching.ergodex.broadcastMinerFeeCeiling"), 0L, 100000000L, "nanoERG per execution")
    v.range("batching.ergodex.maxPoolAgeBlocks", v.int("batching.ergodex.maxPoolAgeBlocks"), 1, 10000000,
      "blocks since a pool last traded")
    v.bool("batching.ergodex.broadcast")
    v.bool("batching.ergodex.broadcastMempoolOrders")
    v.range("batching.ergodex.maxMempoolOrders", v.int("batching.ergodex.maxMempoolOrders"), 0, 4096,
      "unconfirmed orders kept per build or broadcast pass")
    v.range("batching.ergodex.maxMempoolOrdersPerTx", v.int("batching.ergodex.maxMempoolOrdersPerTx"), 1, 4096,
      "unconfirmed orders one transaction may contribute")
    v.range("batching.ergodex.maxUnbuildablePerRun", v.int("batching.ergodex.maxUnbuildablePerRun"), 1, 1000,
      "unbuildable orders before a run stops trying")
    v.range("batching.ergodex.maxUnbuildablePerTx", v.int("batching.ergodex.maxUnbuildablePerTx"), 1, 1000,
      "unbuildable orders from one transaction before its others are passed over")
    v.longRange("batching.ergodex.skippedOrderTtlMs", v.long("batching.ergodex.skippedOrderTtlMs"),
      60000L, 86400000L, "ms an unbuildable order is left out")
    v.range("batching.ergodex.maxSkippedOrders", v.int("batching.ergodex.maxSkippedOrders"), 0, 100000,
      "unbuildable orders remembered; about 200 bytes each")
    v.range("batching.ergodex.maxAncestorTxs", v.int("batching.ergodex.maxAncestorTxs"), 0, 100,
      "unconfirmed transactions carried ahead of one order")
    v.strategy("batching.ergodex.strategy")
    v.longRange("batching.ergodex.searchBudgetMs", v.long("batching.ergodex.searchBudgetMs"), 0L, 10000L,
      "ms one plan may search; 0 plans greedily")

    // ---- batching.lithosdex ----
    v.bool("batching.lithosdex.enabled")
    v.longRange("batching.lithosdex.scanIntervalMs", v.long("batching.lithosdex.scanIntervalMs"),
      5000L, 3600000L, "ms between order scans; each pages the node's indexer")
    v.range("batching.lithosdex.maxTrackedOrders", v.int("batching.lithosdex.maxTrackedOrders"), 1, 4096,
      "order ids held between scans")
    v.range("batching.lithosdex.maxOrdersPerBlock", v.int("batching.lithosdex.maxOrdersPerBlock"), 0, 100,
      "orders executed per block or broadcast pass")
    v.longRange("batching.lithosdex.minRevenueNanoErg", v.long("batching.lithosdex.minRevenueNanoErg"),
      0L, 1000000000000L, "nanoERG")
    v.longRange("batching.lithosdex.broadcastMinRevenueNanoErg",
      v.long("batching.lithosdex.broadcastMinRevenueNanoErg"), 0L, 1000000000000L, "nanoERG")
    v.longRange("batching.lithosdex.broadcastMinerFeeCeiling",
      v.long("batching.lithosdex.broadcastMinerFeeCeiling"), 0L, 100000000L, "nanoERG per execution")
    v.bool("batching.lithosdex.broadcast")
    v.bool("batching.lithosdex.broadcastMempoolOrders")
    v.range("batching.lithosdex.maxMempoolOrders", v.int("batching.lithosdex.maxMempoolOrders"), 0, 4096,
      "unconfirmed orders kept per build or broadcast pass")
    v.range("batching.lithosdex.maxMempoolOrdersPerTx", v.int("batching.lithosdex.maxMempoolOrdersPerTx"), 1, 4096,
      "unconfirmed orders one transaction may contribute")
    v.range("batching.lithosdex.maxUnbuildablePerRun", v.int("batching.lithosdex.maxUnbuildablePerRun"), 1, 1000,
      "unbuildable orders before a run stops trying")
    v.range("batching.lithosdex.maxUnbuildablePerTx", v.int("batching.lithosdex.maxUnbuildablePerTx"), 1, 1000,
      "unbuildable orders from one transaction before its others are passed over")
    v.bool("batching.lithosdex.autoFlush")
    v.longRange("batching.lithosdex.skippedOrderTtlMs", v.long("batching.lithosdex.skippedOrderTtlMs"),
      60000L, 86400000L, "ms an unbuildable order is left out")
    v.range("batching.lithosdex.maxSkippedOrders", v.int("batching.lithosdex.maxSkippedOrders"), 0, 100000,
      "unbuildable orders remembered; about 200 bytes each")
    v.range("batching.lithosdex.maxAncestorTxs", v.int("batching.lithosdex.maxAncestorTxs"), 0, 100,
      "unconfirmed transactions carried ahead of one order")
    v.bool("batching.lithosdex.discoverPools")
    v.range("batching.lithosdex.maxTrackedPools", v.int("batching.lithosdex.maxTrackedPools"), 1, 1024,
      "pools held between scans besides ERG:LIT")
    v.strategy("batching.lithosdex.strategy")
    v.longRange("batching.lithosdex.searchBudgetMs", v.long("batching.lithosdex.searchBudgetMs"), 0L, 10000L,
      "ms one plan may search; 0 plans greedily")

    // ---- batching.forwards ----
    v.bool("batching.forwards.enabled")
    v.longRange("batching.forwards.scanIntervalMs", v.long("batching.forwards.scanIntervalMs"),
      5000L, 3600000L, "ms between scans; each reads the accumulator and pages the positions")
    v.range("batching.forwards.maxTrackedOrders", v.int("batching.forwards.maxTrackedOrders"), 1, 4096,
      "due positions held between scans")
    v.range("batching.forwards.maxOrdersPerBlock", v.int("batching.forwards.maxOrdersPerBlock"), 1, 100,
      "transactions per broadcast pass, the recording included")
    v.bool("batching.forwards.broadcast")
    // At 0 a recording can wait a block, since none signs at an epoch's first block; past 120 a broadcast
    // has under 8 blocks to be mined before its epoch ends and it becomes invalid
    v.range("batching.forwards.broadcastAfterBlocks", v.int("batching.forwards.broadcastAfterBlocks"), 0, 120,
      "blocks into each difficulty epoch before accumulator work is broadcast")
    v.longRange("batching.forwards.skippedOrderTtlMs", v.long("batching.forwards.skippedOrderTtlMs"),
      60000L, 86400000L, "ms an unbuildable position is left out")
    v.range("batching.forwards.maxSkippedOrders", v.int("batching.forwards.maxSkippedOrders"), 0, 100000,
      "unbuildable positions remembered; about 200 bytes each")

    // ---- sigmafi.zc ----
    v.bool("sigmafi.zc.enabled")
    v.range("sigmafi.zc.maxBoxes", v.int("sigmafi.zc.maxBoxes"), ZcConfig.MinBoxes, ZcConfig.MaxBoxes,
      "ZC boxes held in memory; about 2 KB each")
    v.range("sigmafi.zc.fillsFromHeight", v.int("sigmafi.zc.fillsFromHeight"), 0, Int.MaxValue,
      "the first block holding a ZC box, or 0 for no fill history")
    v.range("sigmafi.zc.fillsRetentionDays", v.int("sigmafi.zc.fillsRetentionDays"), 0, ZcConfig.MaxFillsRetentionDays,
      "days of ZC fill history retained (720 blocks/day), or 0 to keep forever")

    // ---- batching.sigmafi ----
    v.bool("batching.sigmafi.enabled")
    v.longRange("batching.sigmafi.scanIntervalMs", v.long("batching.sigmafi.scanIntervalMs"),
      5000L, 3600000L, "ms between scans; each pages the bond scripts once per indexed block")
    v.range("batching.sigmafi.maxTrackedOrders", v.int("batching.sigmafi.maxTrackedOrders"), 1, 4096,
      "due bonds held between scans")
    // Every bond is one input and one output of a single transaction, so this bounds that transaction's size
    v.range("batching.sigmafi.maxOrdersPerBlock", v.int("batching.sigmafi.maxOrdersPerBlock"), 1, 100,
      "bonds liquidated per candidate build or broadcast pass")
    v.bool("batching.sigmafi.broadcast")
    v.range("batching.sigmafi.broadcastAfterBlocks", v.int("batching.sigmafi.broadcastAfterBlocks"), 0, 720,
      "blocks after a bond matures before its liquidation is broadcast")
    v.longRange("batching.sigmafi.minBatchingFeeNanoErg", v.long("batching.sigmafi.minBatchingFeeNanoErg"),
      2000000L, 100000000000L, "least batching fee a bond pays to be liquidated; must cover a broadcast's miner fee")
    v.longRange("batching.sigmafi.minActionFeeNanoErg", v.long("batching.sigmafi.minActionFeeNanoErg"),
      2000000L, 100000000000L, "least fee a ZC match, mint, pull, refund or refresh must pay")
    v.bool("batching.sigmafi.broadcastMempoolOrders")
    v.range("batching.sigmafi.maxAncestorTxs", v.int("batching.sigmafi.maxAncestorTxs"), 0, 100,
      "unconfirmed transactions carried ahead of one box")
    v.range("batching.sigmafi.maxMempoolOrders", v.int("batching.sigmafi.maxMempoolOrders"), 0, 4096,
      "unconfirmed boxes worked per build or broadcast pass")
    v.range("batching.sigmafi.maxMempoolOrdersPerTx", v.int("batching.sigmafi.maxMempoolOrdersPerTx"), 1, 4096,
      "unconfirmed boxes one transaction may contribute")
    v.bool("batching.sigmafi.seriesEnabled")
    v.range("batching.sigmafi.maxSeriesTxsPerPass", v.int("batching.sigmafi.maxSeriesTxsPerPass"), 0, 100,
      "transactions one build or pass spends on series pools")
    v.range("batching.sigmafi.maxSeriesTracked", v.int("batching.sigmafi.maxSeriesTracked"), 0, 1000,
      "series pools worked in one build or pass")
    v.longRange("batching.sigmafi.skippedOrderTtlMs", v.long("batching.sigmafi.skippedOrderTtlMs"),
      60000L, 86400000L, "ms an unbuildable bond is left out")
    v.range("batching.sigmafi.maxSkippedOrders", v.int("batching.sigmafi.maxSkippedOrders"), 0, 100000,
      "unbuildable bonds remembered; about 200 bytes each")
    v.bool("batching.sigmafi.collateralArb.broadcast")
    v.longRange("batching.sigmafi.collateralArb.minProfitNanoErg", v.long("batching.sigmafi.collateralArb.minProfitNanoErg"),
      1000000L, 1000000000000L, "least net profit one collateral arb leaves after its miner fee")
    v.range("batching.sigmafi.collateralArb.minProfitPercent", v.int("batching.sigmafi.collateralArb.minProfitPercent"),
      0, 100, "least profit of a purchase of defaulted collateral, as a percentage of what it costs")
    v.range("batching.sigmafi.collateralArb.minReturnPercent", v.int("batching.sigmafi.collateralArb.minReturnPercent"),
      0, 1000, "least net profit of a purchase paid from the wallet, as a percentage of the ERG it spends")
    v.longRange("batching.sigmafi.collateralArb.maxErgIn", v.long("batching.sigmafi.collateralArb.maxErgIn"),
      0L, 10000000000000L, "most nanoERG one purchase spends from the wallet; 0 makes none")
    v.longRange("sigmafi.bonds.batchingFeeNanoErg", v.long("sigmafi.bonds.batchingFeeNanoErg"),
      configs.SigmaFiBatchingConfig.ShippedMinBatchingFee, 100000000000L,
      "reserve a fill through the API funds when its request names none; at least the shipped floor, which clients liquidate")

    // ---- arb ----
    v.bool("batching.arb.enabled")
    v.longRange("batching.arb.stakeNanoErg", v.long("batching.arb.stakeNanoErg"), 100000000L, 10000000000000L,
      "nanoERG held as the arb stake")
    v.longRange("batching.arb.minProfitNanoErg", v.long("batching.arb.minProfitNanoErg"), 0L, 1000000000000L,
      "nanoERG of profit a cycle must leave")
    v.bool("batching.arb.autoReserve")
    v.bool("batching.arb.zcEnabled")
    v.longRange("batching.arb.zcMinProfitNanoErg", v.long("batching.arb.zcMinProfitNanoErg"), 0L, 1000000000000L,
      "nanoERG of confirmed profit one ZC collateral purchase must leave")
    v.range("batching.arb.zcMinProfitPercent", v.int("batching.arb.zcMinProfitPercent"), 0, 100,
      "least profit of a purchase of defaulted collateral, as a percentage of what it costs")
    v.longRange("batching.arb.zcMaxCostNanoErg", v.long("batching.arb.zcMaxCostNanoErg"), 0L, 10000000000000L,
      "nanoERG cap per ZC collateral purchase on the stake; 0 uses all of the stake")
    v.range("batching.arb.zcMaxTxsPerBlock", v.int("batching.arb.zcMaxTxsPerBlock"), 0, 150,
      "transactions one block spends on ZC collateral")
    v.longRange("batching.arb.zcBuildBudgetMs", v.long("batching.arb.zcBuildBudgetMs"), 0L, 60000L,
      "ms one build spends on ZC collateral")
    v.longRange("batching.arb.zcMinLegProceedsNanoErg", v.long("batching.arb.zcMinLegProceedsNanoErg"),
      0L, 1000000000000L, "nanoERG a single token AMM liquidation leg must return")

    // ---- emission ----
    v.bool("emission.enabled")
    v.range("emission.queueInterval", v.int("emission.queueInterval"), 1000, 3600000, "ms")
    v.range("emission.maxQueueSpends", v.int("emission.maxQueueSpends"), 1, 128, "chained emission spends per pass")
    v.range("emission.candidateActivates", v.int("emission.candidateActivates"), 0, 100,
      "Activates in this miner's own block when no Clear is in reach")
    v.range("emission.maxChainDepth", v.int("emission.maxChainDepth"), 0, 4096, "unconfirmed emission spends followed")
    v.range("emission.queueScanLimit", v.int("emission.queueScanLimit"), 1, 100000, "queue boxes paged through per head search")
    v.long("emission.txFee").foreach { fee =>
      if (fee < Parameters.MinFee || fee > 1000000000L)
        v.problem("emission.txFee",
          s"$fee nanoERG is outside ${Parameters.MinFee}..1000000000 (at least the network minimum fee, at most 1 ERG)")
    }
    v.bool("emission.autoCollateralize")
    v.range("emission.collateralizeInterval", v.int("emission.collateralizeInterval"), 1000, 86400000, "ms")
    v.range("emission.maxJoinsPerRun", v.int("emission.maxJoinsPerRun"), 1, 128, "queue boxes created per pass")
    v.range("emission.maxOwnCollateral", v.int("emission.maxOwnCollateral"), 0, 2000,
      "own boxes live at once; includes collateral, queue, and newly made pos boxes")
    val maxLenderKeys =
      v.range("emission.maxLenderKeys", v.int("emission.maxLenderKeys"), 1, 1000, "wallet addresses dedicated to lending")
    v.long("emission.maxPermitPerJoin").foreach { permit =>
      if (permit <= 0)
        v.problem("emission.maxPermitPerJoin", s"$permit must be positive (LIT base units); joins stop once the thermostat passes this price")
    }
    // A fee past break-even is a deliberate bet on the mined block's fees, so `selfCollateralize`
    // warns about it per pass rather than refusing to start. What IS fatal is a fee too small for
    // the finder's share of it to be worth the output it arrives in.
    v.longRange("emission.priorityFeeNanoErgs", v.long("emission.priorityFeeNanoErgs"),
      0L, CollateralParams.BLOCK_REWARD,
      "nanoERG added to each position above the 2.915 ERG floor; 0 posts at the floor")
      .foreach { fee =>
        if (fee > 0 && fee < RollupProtocol.MinPriorityFee)
          v.problem("emission.priorityFeeNanoErgs",
            s"$fee must be 0 or at least ${RollupProtocol.MinPriorityFee} nanoERG " +
              s"(${RollupProtocol.MinPriorityFee / 1000000} mERG); below that the block's finder is " +
              "left too little to be worth the output it is paid in")
      }

    // Every lender key must have a wallet secret capable of spending returned funds.
    for {
      addr <- numAddresses
      keys <- maxLenderKeys
      if keys > addr
    } v.problem("emission.maxLenderKeys",
      s"$keys exceeds node.numAddresses ($addr). Addresses past index ${addr - 1} would receive funds this client cannot sign for. Raise node.numAddresses to at least $keys")

    // ---- state ----
    v.bool("state.disableTransforms")
    v.bool("state.autoCommit")

    // ---- sync ----
    v.range("sync.startHeight", v.intReq("sync.startHeight"), 2, 2000000000,
      "block height to start synchronizing from; minimum 1")
    // Cursors are ~100 bytes, and the node serves at most 16384 headers in one chainSlice.
    v.range("sync.cursorWindow", v.int("sync.cursorWindow"), 1, 16000,
      "canonical cursors retained for locating a fork after restart")
    v.range("sync.materializedDictionaryCacheEntries", v.int("sync.materializedDictionaryCacheEntries"),
      1, 64, "authenticated dictionaries retained after lazy materialization")
    v.range("sync.catchUpBatchBlocks", v.int("sync.catchUpBatchBlocks"), 1, 64,
      "blocks fetched per canonical round trip; each is held whole until it commits")
    // Intervals are floors, not just parseable durations. Zero or negative makes every tick due, and
    // the repair holds the producer, so a zero interval stops canonical synchronization outright.
    v.durationRangeReq("sync.pollInterval", 1000L, 600000L)
    v.durationRangeReq("sync.revalidationChecks", 1000L, 3600000L)
    v.durationRangeReq("sync.minerDictionary.repairInterval", 30000L, 86400000L)
    v.durationRangeReq("sync.mempool.refreshInterval", 1000L, 600000L)
    v.range("sync.retriesBeforeAlarm", v.int("sync.retriesBeforeAlarm"), 1, 10000,
      "consecutive failures at one height before synchronization reports itself stalled")
    v.range("sync.mempool.maxTransactions", v.int("sync.mempool.maxTransactions"), 1, 100000,
      "unconfirmed transactions read before the mempool view gives up on a complete revision")
    v.range("sync.quarantine.repairAttempts", v.int("sync.quarantine.repairAttempts"), 0, 100,
      "rebuild attempts for a quarantined rollup before it is dropped for good")
    v.range("sync.quarantine.retentionBlocks", v.int("sync.quarantine.retentionBlocks"), 1, 10000000,
      "committed blocks a terminal or retry-exhausted quarantine is retained for diagnostics")
    v.bool("sync.quarantine.maintenanceCheckpoints")
    v.range("sync.quarantine.checkpointIntervalBlocks",
      v.int("sync.quarantine.checkpointIntervalBlocks"), 1, 100000,
      "committed catch-up blocks between quarantine repair checkpoints")
    v.range("sync.quarantine.maxTransforms", v.int("sync.quarantine.maxTransforms"), 1, 10000000,
      "rollup spends followed during one quarantine rebuild")
    v.durationRangeReq("sync.quarantine.repairTimeout", 1000L, 3600000L)
    v.bool("sync.minerDictionary.bootstrap")
    v.range("sync.minerDictionary.maxTransforms", v.int("sync.minerDictionary.maxTransforms"), 1, 10000000,
      "dictionary spends followed during bootstrap")
    v.requireExisting("sync.storage.backend", v.string("sync.storage.backend")).foreach { backend =>
      storage.KeyValueStore.factoryFor(backend).left.foreach(error =>
        v.problem("sync.storage.backend", error.message))
    }
    v.requireExisting("sync.storage.path", v.string("sync.storage.path"))
    v.bool("sync.snapshots.enabled")
    v.range("sync.snapshots.intervalBlocks", v.int("sync.snapshots.intervalBlocks"), 1, 10000000,
      "committed blocks between persistent snapshots")
    v.range("sync.snapshots.retention", v.int("sync.snapshots.retention"), 2, 100,
      "complete snapshot generations retained")
    // Dictionary subtrees, headers, and the small generation record are each independently bounded.
    v.range("sync.snapshots.maxEntryBytes", v.int("sync.snapshots.maxEntryBytes"), 1048576, 536870912,
      "bytes one snapshot entry may reach before the generation is abandoned")

    // ---- lithos-tasks ----
    // Require every task field that TasksConfig reads without a default.
    TasksConfig.Names.foreach { name =>
      v.boolReq(TasksConfig.key(name, "enabled"))
      v.durationRangeReq(TasksConfig.key(name, "startup"), 1, 604800000L)
      v.durationRangeReq(TasksConfig.key(name, "interval"), 1, 604800000L)
    }

    // ---- lithos-contexts ----
    // Akka validates dispatcher contents; this pass verifies that each named block exists.
    Contexts.Names.foreach(name => v.requireBlock(Contexts.key(name)))

    // ---- api ----
    // Controllers require a Blake2b256 API-key hash at construction.
    v.requireExisting("lithos.apiKeyHash", v.string("lithos.apiKeyHash")).foreach { raw =>
      val hash = raw.trim
      if (!hash.matches("(?i)[0-9a-f]{64}"))
        v.problem("lithos.apiKeyHash",
          "is not a 64-character hex hash. This is the BLAKE2b-256 of your api key, not the key " +
            "itself - hash it the same way you set your node's apiKeyHash")
      // The API listens on every interface, so on mainnet the shipped key would leave the wallet
      // endpoints open to anyone who has read this file.
      else if (hash.equalsIgnoreCase(ShippedApiKeyHash) &&
        v.string("node.networkType").exists(_.trim.equalsIgnoreCase("MAINNET")))
        v.problem("lithos.apiKeyHash",
          "is still the shipped hash of \"hello\". Choose your own api key and set its BLAKE2b-256 " +
            "here before running on mainnet")
    }

    // ---- lithosdex-v2 & batching.arb.lithosdexV2 ----
    def optionalHexId(key: String): Option[String] =
      v.string(key).map(_.trim).filter(_.nonEmpty).flatMap { raw =>
        if (raw.matches("(?i)[0-9a-f]{64}")) Some(raw)
        else {
          v.problem(key, s""""$raw" is not a 64-character hex token ID""")
          None
        }
      }
    optionalHexId("batching.arb.lithosdexV2.settlementNft")
    val v2HubPool = optionalHexId("batching.arb.lithosdexV2.poolNft")
    val v2HubVault = optionalHexId("batching.arb.lithosdexV2.vaultNft")
    val v2HubProv = optionalHexId("batching.arb.lithosdexV2.provisionToken")
    if (v2HubPool.isDefined) {
      if (v2HubVault.isEmpty && v.string("batching.arb.lithosdexV2.vaultNft").forall(_.trim.isEmpty))
        v.problem("batching.arb.lithosdexV2.vaultNft", "is required when batching.arb.lithosdexV2.poolNft is set")
      if (v2HubProv.isEmpty && v.string("batching.arb.lithosdexV2.provisionToken").forall(_.trim.isEmpty))
        v.problem("batching.arb.lithosdexV2.provisionToken", "is required when batching.arb.lithosdexV2.poolNft is set")
    }

    v.bool("lithosdex-v2.client.enabled")
    v.bool("lithosdex-v2.customerOrders.candidate.enabled")
    v.range("lithosdex-v2.settlement.maxBatchesPerBlock",
      v.int("lithosdex-v2.settlement.maxBatchesPerBlock"), 1, CandidateSourceConfig.MaxTxs, "settlement batches per block")
    Try(config.getOptional[Seq[String]]("lithosdex-v2.settlement.legacyVenues")) match {
      case Success(Some(entries)) =>
        entries.foreach { raw =>
          val ok = raw.split(":") match {
            case Array(nft, kind) =>
              nft.trim.matches("(?i)[0-9a-f]{64}") &&
                Try(kind.trim.toByte).toOption.exists(k =>
                  k == lithosdex.v2.LD2Settlement.KindErgoDexN2T ||
                    k == lithosdex.v2.LD2Settlement.KindErgoDexT2T ||
                    k == lithosdex.v2.LD2Settlement.KindMewT2T)
            case _ => false
          }
          if (!ok)
            v.problem("lithosdex-v2.settlement.legacyVenues",
              s""""$raw" must be "<64-hex-nft>:<kind>" where kind is 2 (ERG/token), 3 (token/token), or 5 (Mew token/token)""")
        }
      case Success(None) => ()
      case Failure(_) =>
        v.problem("lithosdex-v2.settlement.legacyVenues", "must be a list of \"<64-hex-nft>:<kind>\" strings")
    }
    v.bool("lithosdex-v2.settlement.listV1Hub")
    v.duration("lithosdex-v2.maintenance.interval").foreach { d =>
      if (d.toMillis < 60000L || d.toMillis > 604800000L)
        v.problem("lithosdex-v2.maintenance.interval", s"${d.toString} is outside 60000ms..604800000ms")
    }
    v.longRange("lithosdex-v2.maintenance.minPendingNanoErg",
      v.long("lithosdex-v2.maintenance.minPendingNanoErg"), 0L, Long.MaxValue, "nanoERG")
    v.longRange("lithosdex-v2.maintenance.minPendingRawLit",
      v.long("lithosdex-v2.maintenance.minPendingRawLit"), 0L, Long.MaxValue, "raw LIT")
    v.bool("lithosdex-v2.maintenance.refresh")
    v.bool("lithosdex-v2.maintenance.refreshProvisions")
    v.duration("lithosdex-v2.maintenance.refreshInterval").foreach { d =>
      if (d.toMillis < 60000L || d.toMillis > 604800000L)
        v.problem("lithosdex-v2.maintenance.refreshInterval", s"${d.toString} is outside 60000ms..604800000ms")
    }
    v.bool("lithosdex-v2.maintenance.advanceCreations")
    v.bool(s"${LD2AuctionBuyerConfig.Prefix}.enabled")
    v.duration(s"${LD2AuctionBuyerConfig.Prefix}.interval").foreach { d =>
      if (d.toMillis < 5000L || d.toMillis > 86400000L)
        v.problem(s"${LD2AuctionBuyerConfig.Prefix}.interval", s"${d.toString} is outside 5000ms..86400000ms")
    }
    v.longRange(s"${LD2AuctionBuyerConfig.Prefix}.minProfitNanoErg",
      v.long(s"${LD2AuctionBuyerConfig.Prefix}.minProfitNanoErg"), 0L, Long.MaxValue, "nanoERG net profit")
    v.range(s"${LD2AuctionBuyerConfig.Prefix}.minReturnPercent",
      v.int(s"${LD2AuctionBuyerConfig.Prefix}.minReturnPercent"), 0, 10000, "percent return on ERG paid out")
    v.longRange(s"${LD2AuctionBuyerConfig.Prefix}.maxErgIn",
      v.long(s"${LD2AuctionBuyerConfig.Prefix}.maxErgIn"), 0L, Long.MaxValue, "nanoERG cap per auction buy")
    v.range(s"${LD2AuctionBuyerConfig.Prefix}.maxAuctionsPerTx",
      v.int(s"${LD2AuctionBuyerConfig.Prefix}.maxAuctionsPerTx"), 1, 32, "auctions per transaction")
    v.range(s"${LD2AuctionBuyerConfig.Prefix}.maxPerPass",
      v.int(s"${LD2AuctionBuyerConfig.Prefix}.maxPerPass"), 1, 32, "auction buys per pass")

    v.bool(s"${LD2FallbackExecutorConfig.Prefix}.enabled")
    v.duration(s"${LD2FallbackExecutorConfig.Prefix}.interval").foreach { d =>
      if (d.toMillis < 5000L || d.toMillis > 86400000L)
        v.problem(s"${LD2FallbackExecutorConfig.Prefix}.interval", s"${d.toString} is outside 5000ms..86400000ms")
    }
    v.longRange(s"${LD2FallbackExecutorConfig.Prefix}.minRevenueNanoErg",
      v.long(s"${LD2FallbackExecutorConfig.Prefix}.minRevenueNanoErg"), 0L, Long.MaxValue, "nanoERG net executor reward")
    v.range(s"${LD2FallbackExecutorConfig.Prefix}.maxPerPass",
      v.int(s"${LD2FallbackExecutorConfig.Prefix}.maxPerPass"), 1, 32, "fallback fills per pass")
    v.longRange(s"${LD2FallbackExecutorConfig.Prefix}.skipTtlMs",
      v.long(s"${LD2FallbackExecutorConfig.Prefix}.skipTtlMs"), 1000L, 3600000L, "milliseconds")
    v.range(s"${LD2FallbackExecutorConfig.Prefix}.maxSkipped",
      v.int(s"${LD2FallbackExecutorConfig.Prefix}.maxSkipped"), 1, 4096, "skipped order boxes")

    OracleConfig.validate(config)
    v.finish()
  }
}

/**
 * Accumulates problems across every section and raises them together in [[finish]], so a user sees
 * all their mistakes in one startup instead of fixing them one crash at a time.
 */
final class ConfigValidator(config: Configuration) {

  private val problems = ListBuffer.empty[ConfigProblem]
  private val flagged  = mutable.Set.empty[String]

  def problem(key: String, message: String): Unit = {
    problems += ConfigProblem(key, message)
    flagged += key
  }

  def finish(): Unit =
    if (problems.nonEmpty) throw new ConfigValidationException(problems.toList)

  def string(key: String): Option[String]         = read(ConfigLoader.stringLoader, key, "a string")
  def int(key: String): Option[Int]               = read(ConfigLoader.intLoader, key, "an integer")
  def long(key: String): Option[Long]             = read(ConfigLoader.longLoader, key, "an integer")
  def bool(key: String): Option[Boolean]          = read(ConfigLoader.booleanLoader, key, "true or false")
  def double(key: String): Option[Double]         = read(ConfigLoader.doubleLoader, key, "a number")
  def duration(key: String): Option[FiniteDuration] =
    read(ConfigLoader.finiteDurationLoader, key, "a duration such as \"30 seconds\"")

  /** An int whose absence is itself a problem - required keys the client cannot default sensibly. */
  def intReq(key: String): Option[Int] = requireExisting(key, int(key))

  /** As [[intReq]]. Use wherever the reading code calls `Configuration.get`, which throws. */
  def boolReq(key: String): Option[Boolean] = requireExisting(key, bool(key))

  /** A whole config block must exist, without saying anything about what is inside it. */
  def requireBlock(key: String): Unit =
    requireExisting(key, read(ConfigLoader.configurationLoader, key, "a configuration block"))

  /** Reports absence unless something was already reported for this key. */
  def requireExisting[A](key: String, value: Option[A]): Option[A] =
    value.orElse {
      if (!flagged.contains(key)) problem(key, "is required but missing from application.conf")
      None
    }

  def range(key: String, value: Option[Int], min: Long, max: Long, unit: String): Option[Int] =
    value match {
      case Some(v) if v < min || v > max =>
        problem(key, s"$v is outside $min..$max ($unit)")
        None
      case other => other
    }

  def longRange(key: String, value: Option[Long], min: Long, max: Long, unit: String): Option[Long] =
    value match {
      case Some(v) if v < min || v > max =>
        problem(key, s"$v is outside $min..$max ($unit)")
        None
      case other => other
    }

  def doubleRange(key: String, value: Option[Double], min: Double, max: Double,
                  unit: String): Option[Double] =
    value match {
      case Some(v) if v < min || v > max =>
        problem(key, s"$v is outside $min..$max ($unit)")
        None
      case other => other
    }

  def port(key: String, value: Option[Int]): Option[Int] =
    range(key, value, 1, 65535, "a TCP port")

  /** A batching strategy name, which must be one the client knows. */
  def strategy(key: String): Unit =
    string(key).foreach { name =>
      if (transactions.batching.RunStrategy.named(name).isEmpty)
        problem(key, s""""$name" is not a batching strategy. Known: ${transactions.batching.RunStrategy.all.map(_.name).mkString(", ")}""")
    }

  /** Validates a required task duration and reports one error for a malformed value. */
  def durationRangeReq(key: String, minMs: Long, maxMs: Long): Unit =
    requireExisting(key, duration(key)).foreach { d =>
      if (d.toMillis < minMs || d.toMillis > maxMs)
        problem(key, s"${d.toString} is outside ${minMs}ms..${maxMs}ms")
    }

  /** http(s) URL with a host; `allowDefaultSentinel` accepts the literal "default". */
  def url(key: String, value: Option[String], allowDefaultSentinel: Boolean = false): Unit = {
    requireExisting(key, value).foreach { raw =>
      if (!(allowDefaultSentinel && raw.trim == "default")) {
        val ok = Try(new URI(raw.trim)) match {
          case Success(uri) if Set("http", "https").contains(Option(uri.getScheme).getOrElse("")) =>
            Option(uri.getHost).exists(_.nonEmpty)
          case _ => false
        }
        if (!ok)
          problem(key, s""""$raw" is not a usable URL - use http:// or https:// with a host, e.g. http://127.0.0.1""")
      }
    }
  }

  private def read[A](loader: ConfigLoader[A], key: String, expected: String): Option[A] =
    Try(config.getOptional[A](key)(loader)) match {
      case Success(v) => v
      case Failure(_) =>
        problem(key, s"must be $expected")
        None
    }
}
