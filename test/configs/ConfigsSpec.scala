package configs

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.Configuration

/** Verifies that startup validation accepts shipped configuration and aggregates invalid keys. */
class ConfigsSpec extends AnyFlatSpec with Matchers {

  private def asShipped: Configuration =
    Configuration(ConfigFactory.parseResources("application.conf").resolve())

  /** The shipped file with an api key of the miner's own, which a mainnet start requires. */
  private def shipped: Configuration = Configuration(ConfigFactory.parseString(
    s"""lithos.apiKeyHash = "${"ab" * 32}"""").withFallback(asShipped.underlying).resolve())

  "Configs.validateAll" should "refuse the shipped api key on mainnet, and only there" in {
    // The API listens on every interface, so a hand-run mainnet install left on the shipped key had
    // its wallet endpoints open to anyone who had read the default config.
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(asShipped)
    thrown.getMessage should include("lithos.apiKeyHash")
    thrown.getMessage should include("hello")
    noException should be thrownBy Configs.validateAll(Configuration(ConfigFactory.parseString(
      "node.networkType = TESTNET").withFallback(asShipped.underlying).resolve()))
  }

  it should "accept the shipped application.conf once an api key is set" in {
    try Configs.validateAll(shipped)
    catch {
      case t: ConfigValidationException => fail(t.getMessage)
    }
  }

  it should "reject negative candidate revenue thresholds" in {
    val configured = Configuration(ConfigFactory.parseString("stratum.candidate.minCandidateChangeRevenue = -1")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("stratum.candidate.minCandidateChangeRevenue")
  }

  it should "reject a protocol refresh count of zero, which would take every refresh" in {
    val configured = Configuration(ConfigFactory.parseString("stratum.candidate.minNewProtocolTxs = 0")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("stratum.candidate.minNewProtocolTxs")
  }

  it should "bound wallet.max-inputs by the most inputs a broadcast may carry" in {
    def withInputs(cap: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"wallet.max-inputs = $cap").withFallback(shipped.underlying).resolve())
    noException should be thrownBy Configs.validateAll(withInputs(150))
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withInputs(151))
    thrown.getMessage should include("wallet.max-inputs")
  }

  it should "bound the node cache refresh to 20000 through 55000 ms" in {
    def withRefresh(ms: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"stratum.candidate.cacheRefreshMs = $ms").withFallback(shipped.underlying).resolve())
    Seq(20000, 30000, 55000).foreach { ms =>
      withClue(s"cacheRefreshMs $ms: ")(noException should be thrownBy Configs.validateAll(withRefresh(ms)))
    }
    Seq(0, 19999, 55001, 60000).foreach { ms =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withRefresh(ms))
      thrown.getMessage should include("stratum.candidate.cacheRefreshMs")
    }
  }

  it should "bound pinned inputs to 0 through 16" in {
    def withPins(pins: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"stratum.candidate.pinnedInputs = $pins").withFallback(shipped.underlying).resolve())
    Seq(0, 1, 16).foreach { pins =>
      withClue(s"pinnedInputs $pins: ")(noException should be thrownBy Configs.validateAll(withPins(pins)))
    }
    Seq(-1, 17).foreach { pins =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withPins(pins))
      thrown.getMessage should include("stratum.candidate.pinnedInputs")
    }
  }

  it should "bound the rollup ancestor count to 0 through 64" in {
    def withCap(cap: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"stratum.candidate.sources.rollups.maxAncestorTxs = $cap").withFallback(shipped.underlying).resolve())
    Seq(0, 4, 64).foreach { cap =>
      withClue(s"maxAncestorTxs $cap: ")(noException should be thrownBy Configs.validateAll(withCap(cap)))
    }
    Seq(-1, 65).foreach { cap =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withCap(cap))
      thrown.getMessage should include("stratum.candidate.sources.rollups.maxAncestorTxs")
    }
  }

  it should "bound rollup payout withholding, jitter, and batch size settings" in {
    def withSetting(key: String, value: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"stratum.candidate.sources.rollups.$key = $value").withFallback(shipped.underlying).resolve())

    Seq(0, 32, 720).foreach(v => noException should be thrownBy Configs.validateAll(withSetting("payoutBroadcastAfterBlocks", v)))
    Seq(-1, 721).foreach { v =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withSetting("payoutBroadcastAfterBlocks", v))
      thrown.getMessage should include("stratum.candidate.sources.rollups.payoutBroadcastAfterBlocks")
    }

    Seq(0, 8, 64).foreach(v => noException should be thrownBy Configs.validateAll(withSetting("payoutBroadcastJitterBlocks", v)))
    Seq(-1, 65).foreach { v =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withSetting("payoutBroadcastJitterBlocks", v))
      thrown.getMessage should include("stratum.candidate.sources.rollups.payoutBroadcastJitterBlocks")
    }

    Seq(1, 128, 256).foreach(v => noException should be thrownBy Configs.validateAll(withSetting("payoutMaxBatchSize", v)))
    Seq(0, 257).foreach { v =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withSetting("payoutMaxBatchSize", v))
      thrown.getMessage should include("stratum.candidate.sources.rollups.payoutMaxBatchSize")
    }
  }

  it should "refuse an enabled rent source with room for the sweep but not its merge" in {
    def withRent(enabled: Boolean, maxTxs: Int): Configuration = Configuration(ConfigFactory.parseString(
      s"stratum.candidate.sources.rent { enabled = $enabled, maxTxs = $maxTxs }")
      .withFallback(shipped.underlying).resolve())
    Seq(true -> 0, true -> 2, true -> 5, false -> 1).foreach { case (enabled, maxTxs) =>
      withClue(s"rent enabled=$enabled maxTxs=$maxTxs: ")(
        noException should be thrownBy Configs.validateAll(withRent(enabled, maxTxs)))
    }
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withRent(enabled = true, 1))
    thrown.getMessage should include("stratum.candidate.sources.rent.maxTxs")
  }

  it should "bound the collateral clearance age to 100 through 14400 blocks" in {
    def withAge(age: Int): Configuration = Configuration(
      ConfigFactory.parseString(s"stratum.candidate.clearanceAge = $age").withFallback(shipped.underlying).resolve())
    Seq(100, 7200, 14400).foreach { age =>
      withClue(s"clearanceAge $age: ")(noException should be thrownBy Configs.validateAll(withAge(age)))
    }
    Seq(0, 99, 14401).foreach { age =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withAge(age))
      thrown.getMessage should include("stratum.candidate.clearanceAge")
    }
  }

  it should "accept only the two collateral selection strategies" in {
    def withStrategy(strategy: String): Configuration = Configuration(
      ConfigFactory.parseString(s"""stratum.candidate.collateralStrategy = "$strategy"""")
        .withFallback(shipped.underlying).resolve())
    CandidateConfig.CollateralStrategies.foreach { strategy =>
      withClue(s"strategy $strategy: ")(noException should be thrownBy Configs.validateAll(withStrategy(strategy)))
    }
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withStrategy("oldest"))
    thrown.getMessage should include("stratum.candidate.collateralStrategy")
  }

  it should "accept only the listed reduction multipliers" in {
    def withMultiplier(m: Int): Configuration = Configuration(
      ConfigFactory.parseString(s"stratum.reductionMultiplier = $m").withFallback(shipped.underlying).resolve())
    StratumConfig.ReductionMultipliers.foreach { m =>
      withClue(s"multiplier $m: ")(noException should be thrownBy Configs.validateAll(withMultiplier(m)))
    }
    Seq(0, 1, 50, 100000).foreach { m =>
      val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(withMultiplier(m))
      thrown.getMessage should include("stratum.reductionMultiplier")
    }
  }

  it should "never allow a reduction multiplier above the super-share coefficient" in {
    // Above it the advertised threshold is harder than a super share, and the miner never submits
    // the shares a NISP is built from.
    all(StratumConfig.ReductionMultipliers) should be <= lfsm.LFSMHelpers.NISP_COEFFICIENT
    StratumConfig.ReductionMultipliers should contain(StratumConfig.DefaultReductionMultiplier)
  }

  it should "reject statistics intervals that would always label fresh observations stale" in {
    val configured = Configuration(ConfigFactory.parseString(
      "stats.refreshIntervalMs = 15000\nstats.staleAfterMs = 1000")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("stats.staleAfterMs")
    an[ConfigValidationException] should be thrownBy StatsConfig(configured)
    StatsConfig(shipped) shouldBe StatsConfig.Default
  }

  it should "reject DEX collection settings that remove bounds or always produce stale results" in {
    val configured = Configuration(ConfigFactory.parseString(
      """stats.dex.refreshIntervalMs = 30000
        |stats.dex.staleAfterMs = 10000
        |stats.dex.readTimeoutMs = 0
        |stats.dex.refreshBudgetMs = 0
        |stats.dex.historyPages = 0
        |stats.dex.timestampLookups = 251""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("staleAfterMs", "readTimeoutMs", "refreshBudgetMs", "historyPages", "timestampLookups")
      .foreach(key => thrown.getMessage should include(s"stats.dex.$key"))
    an[ConfigValidationException] should be thrownBy StatsConfig(configured)
  }

  it should "read V1 and V2 DEX graphs on their own switches and save V1 only when asked" in {
    def dex(text: String): DexStatsConfig = {
      val configured = Configuration(ConfigFactory.parseString(text).withFallback(shipped.underlying).resolve())
      noException should be thrownBy Configs.validateAll(configured)
      StatsConfig(configured).dex
    }
    val asShipped = StatsConfig(shipped)
    (asShipped.dex.v1, asShipped.dex.v1Saved, asShipped.dex.v2) shouldBe ((true, false, true))
    stats.StatsPersistence.storage(asShipped).enabled shouldBe false
    val noV1 = dex("stats.dex.v1.enabled = false")
    (noV1.v1, noV1.v1Saved, noV1.v2) shouldBe ((false, false, true))
    val noV2 = dex("stats.dex.v2.enabled = false")
    (noV2.v1, noV2.v2) shouldBe ((true, false))
    dex("stats.dex.v1.storage = true").v1Saved shouldBe true
    val saving = Configuration(ConfigFactory.parseString("stats.dex.v1.storage = true")
      .withFallback(shipped.underlying).resolve())
    stats.StatsPersistence.storage(StatsConfig(saving)).enabled shouldBe true
    val noDisk = Configuration(ConfigFactory.parseString("stats.dex.v1.storage = true\nstats.storage.enabled = false")
      .withFallback(shipped.underlying).resolve())
    stats.StatsPersistence.storage(StatsConfig(noDisk)).enabled shouldBe false
    // The DEX switch still turns every graph off
    val off = dex("stats.dex.enabled = false\nstats.dex.v1.storage = true")
    (off.v1, off.v1Saved, off.v2) shouldBe ((false, false, false))
    val wrong = Configuration(ConfigFactory.parseString(
      "stats.dex.v1.enabled = never\nstats.dex.v1.storage = sometimes\nstats.dex.v2.enabled = maybe")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(wrong)
    Seq("stats.dex.v1.enabled", "stats.dex.v1.storage", "stats.dex.v2.enabled")
      .foreach(key => thrown.getMessage should include(key))
  }

  it should "validate stats storage bounds while allowing pruning to be disabled" in {
    val configured = Configuration(ConfigFactory.parseString(
      """stats.storage.backend = "unknown"
        |stats.storage.path = ""
        |stats.storage.flushIntervalMs = 0
        |stats.storage.sampleIntervalMinutes = 0
        |stats.storage.pruning.retentionDays = 0
        |stats.storage.pruning.intervalMs = 0
        |stats.storage.pruning.batchSize = 1441""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("backend", "path", "flushIntervalMs", "sampleIntervalMinutes", "pruning.retentionDays",
      "pruning.intervalMs", "pruning.batchSize").foreach(key => thrown.getMessage should include(s"stats.storage.$key"))
    an[ConfigValidationException] should be thrownBy StatsConfig(configured)
    val noPruning = Configuration(ConfigFactory.parseString("stats.storage.pruning.enabled = false")
      .withFallback(shipped.underlying).resolve())
    noException should be thrownBy Configs.validateAll(noPruning)
    StatsConfig(noPruning).storage.pruningEnabled shouldBe false
  }

  it should "prune older statistics schemas by default, unless told to keep them" in {
    StatsConfig(shipped).storage.pruneOldSchemas shouldBe true
    StatsStorageConfig().pruneOldSchemas shouldBe true
    val keep = Configuration(ConfigFactory.parseString("stats.storage.pruneOldSchemas = false")
      .withFallback(shipped.underlying).resolve())
    noException should be thrownBy Configs.validateAll(keep)
    StatsConfig(keep).storage.pruneOldSchemas shouldBe false
    val wrong = Configuration(ConfigFactory.parseString("stats.storage.pruneOldSchemas = sometimes")
      .withFallback(shipped.underlying).resolve())
    (the[ConfigValidationException] thrownBy Configs.validateAll(wrong)).getMessage should include("stats.storage.pruneOldSchemas")
  }

  /** A value the LithosDex batcher's constructor cannot read stops that actor, and the stratum then waits it out every block. */
  it should "reject LithosDex batching values before the batcher is built" in {
    val configured = Configuration(ConfigFactory.parseString(
      """batching.lithosdex.scanIntervalMs = 0
        |batching.lithosdex.autoFlush = "sometimes"
        |batching.lithosdex.skippedOrderTtlMs = 0
        |batching.lithosdex.maxSkippedOrders = -1
        |batching.lithosdex.maxAncestorTxs = -1
        |batching.lithosdex.broadcastMempoolOrders = "sometimes"
        |batching.lithosdex.maxMempoolOrders = -1
        |batching.lithosdex.maxMempoolOrdersPerTx = -1
        |batching.lithosdex.maxUnbuildablePerRun = -1
        |batching.lithosdex.maxUnbuildablePerTx = -1
        |batching.lithosdex.discoverPools = "sometimes"
        |batching.lithosdex.maxTrackedPools = 0
        |batching.lithosdex.strategy = "maxFee"
        |batching.lithosdex.searchBudgetMs = -1""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("scanIntervalMs", "autoFlush", "skippedOrderTtlMs", "maxSkippedOrders", "maxAncestorTxs",
      "broadcastMempoolOrders", "maxMempoolOrders", "maxMempoolOrdersPerTx", "maxUnbuildablePerRun", "maxUnbuildablePerTx",
      "discoverPools", "maxTrackedPools", "strategy", "searchBudgetMs")
      .foreach(key => thrown.getMessage should include(s"batching.lithosdex.$key"))
  }

  it should "name the known strategies when a batching strategy is misspelled" in {
    val configured = Configuration(ConfigFactory.parseString("batching.ergodex.strategy = \"maxfees\"")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("batching.ergodex.strategy")
    thrown.getMessage should include(transactions.batching.RunStrategy.Default.name)
  }

  it should "reject ErgoDEX skip-list values out of range" in {
    val configured = Configuration(ConfigFactory.parseString(
      """batching.ergodex.skippedOrderTtlMs = 0
        |batching.ergodex.maxSkippedOrders = -1
        |batching.ergodex.maxAncestorTxs = 101
        |batching.ergodex.broadcastMempoolOrders = "sometimes"
        |batching.ergodex.maxMempoolOrdersPerTx = 0
        |batching.ergodex.maxUnbuildablePerRun = 0
        |batching.ergodex.maxUnbuildablePerTx = 0
        |batching.ergodex.searchBudgetMs = 10001""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("skippedOrderTtlMs", "maxSkippedOrders", "maxAncestorTxs", "broadcastMempoolOrders",
      "maxMempoolOrdersPerTx", "maxUnbuildablePerRun", "maxUnbuildablePerTx", "searchBudgetMs")
      .foreach(key => thrown.getMessage should include(s"batching.ergodex.$key"))
  }

  it should "reject consolidation timeouts out of range" in {
    val configured = Configuration(ConfigFactory.parseString(
      """wallet.consolidation.attempt-timeout-ms = 0
        |wallet.consolidation.request-timeout-ms = 0
        |wallet.consolidation.num-transactions = 0""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("attempt-timeout-ms", "request-timeout-ms", "num-transactions")
      .foreach(key => thrown.getMessage should include(s"wallet.consolidation.$key"))
  }

  it should "reject a cancellation window or hold ceiling out of range" in {
    val configured = Configuration(ConfigFactory.parseString(
      """wallet.reconcile.cancel-stale-sends = "sometimes"
        |wallet.reconcile.cancel-after-blocks = 1
        |wallet.reconcile.hold-ceiling-ms = 60000""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("cancel-stale-sends", "cancel-after-blocks", "hold-ceiling-ms")
      .foreach(key => thrown.getMessage should include(s"wallet.reconcile.$key"))
  }

  it should "reject a seed target out of range" in {
    val configured = Configuration(ConfigFactory.parseString(
      """wallet.seed.on-initial-commitment = "sometimes"
        |wallet.seed.target-utxos = 1""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    Seq("on-initial-commitment", "target-utxos")
      .foreach(key => thrown.getMessage should include(s"wallet.seed.$key"))
  }

  /** Consolidation merges whenever the wallet is above its own target, so it would undo a larger seed. */
  it should "reject a seed target consolidation would merge back" in {
    val clashing = ConfigFactory.parseString(
      """wallet.consolidation.enabled = true
        |wallet.consolidation.target-utxos = 32
        |wallet.seed.target-utxos = 32""".stripMargin)
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(
      Configuration(clashing.withFallback(shipped.underlying).resolve()))
    thrown.getMessage should include("wallet.seed.target-utxos")
    thrown.getMessage should include("wallet.consolidation.target-utxos")
    noException should be thrownBy Configs.validateAll(Configuration(ConfigFactory.parseString(
      "wallet.seed.on-initial-commitment = false").withFallback(clashing).withFallback(shipped.underlying).resolve()))
  }

  /** The attempt deadline covers the wallet walk, so one no longer than the walk's own limit can expire every pass. */
  it should "reject a consolidation attempt timeout no longer than the wallet walk" in {
    val configured = Configuration(ConfigFactory.parseString(
      """wallet.inventory-walk-timeout-ms = 600000
        |wallet.consolidation.attempt-timeout-ms = 600000""".stripMargin)
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("wallet.consolidation.attempt-timeout-ms")
    thrown.getMessage should include("wallet.inventory-walk-timeout-ms")
  }

  it should "allow a maintenance checkpoint after every committed catch-up block" in {
    val configured = Configuration(ConfigFactory.parseString(
      "sync.quarantine.checkpointIntervalBlocks = 1")
      .withFallback(shipped.underlying).resolve())
    noException should be thrownBy Configs.validateAll(configured)
  }

  it should "reject a quarantine repair timeout below the supported floor" in {
    val configured = Configuration(ConfigFactory.parseString(
      "sync.quarantine.repairTimeout = 500 milliseconds")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("sync.quarantine.repairTimeout")
  }

  it should "reject a blank stratum.bindAddress, which the JDK would resolve to loopback" in {
    val configured = Configuration(ConfigFactory.parseString("""stratum.bindAddress = " """")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("stratum.bindAddress")
  }

  it should "reject a stratum.bindAddress written with its port" in {
    val configured = Configuration(ConfigFactory.parseString("""stratum.bindAddress = "127.0.0.1:4444"""")
      .withFallback(shipped.underlying).resolve())
    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(configured)
    thrown.getMessage should include("stratum.bindAddress")
  }

  it should "accept IPv4 and IPv6 stratum bind addresses" in {
    Seq("127.0.0.1", "::1", "::").foreach { address =>
      val configured = Configuration(ConfigFactory.parseString(s"""stratum.bindAddress = "$address"""")
        .withFallback(shipped.underlying).resolve())
      withClue(address)(noException should be thrownBy Configs.validateAll(configured))
    }
  }

  it should "name every required key missing from an empty configuration" in {
    // Required keys are those read without an application default.
    val thrown = the[ConfigValidationException] thrownBy
      Configs.validateAll(Configuration(ConfigFactory.empty()))
    val message = thrown.getMessage

    List(
      "node.url",
      "node.storagePath",
      "node.pass",
      "node.networkType",
      // NodeConfig falls back to ONE address, while emission.maxLenderKeys defaults to 32.
      "node.numAddresses",
      "stratum.diff",
      "stratum.stratumPort",
      "stratum.extraNonce1Size",
      "stratum.connectionTimeout",
      "stratum.blockRefreshInterval",
      "stratum.reduceShareMessages",
      "stratum.diffRefreshInterval",
      "sync.startHeight",
      // Every authenticated controller reads this at construction.
      "lithos.apiKeyHash",
      // TasksConfig reads all nine of these with `get`.
      "lithos-tasks.stratum-server.enabled",
      "lithos-tasks.rollup-sync-task.startup",
      "lithos-tasks.dictionary-sync-task.interval",
      // `Contexts` resolves these during Guice provisioning, past the readable report.
      "lithos-contexts.dex-dispatcher",
      "lithos-contexts.tx-dispatcher"
    ).foreach(key => withClue(s"expected $key in report:\n$message\n")(message should include(key)))
  }

  it should "name every dispatcher Contexts looks up" in {
    // Keep runtime dispatcher lookups and validation names aligned.
    Contexts.Names should contain theSameElementsAs
      Seq(Contexts.Stratum, Contexts.Polling, Contexts.Sync, Contexts.Tx, Contexts.Dex,
        Contexts.Database, Contexts.SnapshotIo, Contexts.CandidateIo, Contexts.MiningControlIo, Contexts.Genesis, Contexts.EngineIo, Contexts.MempoolIo, Contexts.WalletIo, Contexts.WalletMaintenance, Contexts.EngineCandidate, Contexts.CriticalWallet, Contexts.CriticalTx, Contexts.BatchingIo,
        Contexts.LithosDexBatchingIo, Contexts.ForwardsBatchingIo, Contexts.SigmaFiBatchingIo, Contexts.ArbIo, Contexts.PoolTracking, Contexts.CandidateTracking, Contexts.Stats,
        Contexts.StatsRead,
        Contexts.StatsStore, Contexts.MiningStats)
  }

  it should "reject an apiKeyHash that is the key rather than its hash" in {
    // A plaintext key must be reported even when the configuration has other errors.
    val thrown = the[ConfigValidationException] thrownBy
      Configs.validateAll(Configuration(ConfigFactory.parseString("""lithos.apiKeyHash = "hello"""")))
    thrown.getMessage should include("lithos.apiKeyHash")
  }

  it should "report every bad value together, naming each offending key" in {
    val broken = Configuration(ConfigFactory.parseString("""
      node.url = "ftp://not-a-node"
      node.networkType = "MAINNETT"
      node.numAddresses = 16
      stratum.stratumPort = 99999
      stratum.diff = "4.0Z"
      emission.maxLenderKeys = 64
    """).resolve())

    val thrown = the[ConfigValidationException] thrownBy Configs.validateAll(broken)
    val message = thrown.getMessage

    List(
      "node.url",
      "node.networkType",
      "stratum.stratumPort",
      "stratum.diff"
    ).foreach(key => withClue(s"expected $key in report:\n$message\n")(message should include(key)))

    // The cross-config rule: lender keys past the prover's last address strand funds.
    message should include("emission.maxLenderKeys")
  }

  "Configs.fail" should "throw a single-problem exception" in {
    val thrown = the[ConfigValidationException] thrownBy Configs.fail("node.pass", "rejected")
    thrown.getMessage should include("node.pass")
  }

  /** Distinguishes required task construction from tolerant status-message lookup. */
  "TasksConfig" should "throw on a missing task block, and read the flag tolerantly" in {
    val empty = Configuration(ConfigFactory.empty())

    an[Exception] should be thrownBy new TasksConfig(empty)
    TasksConfig.isEnabled(empty, TasksConfig.DictionarySync) shouldBe false

    val on = Configuration(ConfigFactory.parseString(
      s"""${TasksConfig.key(TasksConfig.DictionarySync, "enabled")} = true"""))
    TasksConfig.isEnabled(on, TasksConfig.DictionarySync) shouldBe true
  }

  it should "accept V2 legacyVenues kinds 2, 3 and 5 and reject other kinds or non-boolean V2 switches" in {
    def withV2(hocon: String): Configuration =
      Configuration(ConfigFactory.parseString(hocon).withFallback(shipped.underlying).resolve())

    noException should be thrownBy Configs.validateAll(withV2(s"""
      lithosdex-v2.client.enabled = false
      lithosdex-v2.maintenance.refreshProvisions = false
      lithosdex-v2.maintenance.advanceCreations = false
      lithosdex-v2.auctionBuyer.enabled = false
      lithosdex-v2.fallbackExecutor.enabled = false
      stratum.candidate.sources.lithosdexV2Flush.enabled = false
      lithosdex-v2.settlement.legacyVenues = ["${"aa" * 32}:2", "${"bb" * 32}:3", "${"cc" * 32}:5"]
    """))

    val badKind = the[ConfigValidationException] thrownBy Configs.validateAll(withV2(s"""
      lithosdex-v2.settlement.legacyVenues = ["${"aa" * 32}:4"]
    """))
    badKind.getMessage should include("lithosdex-v2.settlement.legacyVenues")

    val badBools = the[ConfigValidationException] thrownBy Configs.validateAll(withV2("""
      lithosdex-v2.client.enabled = "sometimes"
      lithosdex-v2.maintenance.refreshProvisions = "maybe"
      lithosdex-v2.maintenance.advanceCreations = "later"
      lithosdex-v2.auctionBuyer.enabled = "never"
      lithosdex-v2.fallbackExecutor.enabled = "always"
    """))
    Seq(
      "lithosdex-v2.client.enabled",
      "lithosdex-v2.maintenance.refreshProvisions",
      "lithosdex-v2.maintenance.advanceCreations",
      "lithosdex-v2.auctionBuyer.enabled",
      "lithosdex-v2.fallbackExecutor.enabled"
    ).foreach(k => badBools.getMessage should include(k))
  }

  it should "name every task the shipped conf configures" in {
    // Keep task construction and validation names aligned.
    TasksConfig.Names should contain theSameElementsAs
      Seq(TasksConfig.StratumServer, TasksConfig.RollupSync, TasksConfig.DictionarySync)
    noException should be thrownBy new TasksConfig(shipped)
  }
}
