package configs

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.Configuration

/** Ensures code defaults match the shipped configuration. */
class ConfigDefaultsSpec extends AnyFlatSpec with Matchers {

  private val shipped: Configuration =
    Configuration(ConfigFactory.parseResources("application.conf").resolve())

  "CandidateConfig.Default" should "equal what the shipped application.conf parses" in {
    CandidateConfig(shipped) shouldEqual CandidateConfig.Default
  }

  it should "load optional package refresh controls and their fallbacks" in {
    val defaults = CandidateConfig(Configuration.empty)
    defaults.minCandidateChangeRevenue shouldBe 1000000L
    defaults.waitForBlockPackage shouldBe true
    defaults.logBudgets shouldBe false
    defaults.clearanceAge shouldBe 7200
    defaults.collateralStrategy shouldBe CandidateConfig.HighestFee
    defaults.refreshForProtocolTxs shouldBe true
    defaults.minNewProtocolTxs shouldBe 1
    defaults.cacheRefreshMs shouldBe 30000
    val configured = CandidateConfig(Configuration(ConfigFactory.parseString("""
      stratum.candidate.minCandidateChangeRevenue = 0
      stratum.candidate.waitForBlockPackage = false
      stratum.candidate.logBudgets = true
      stratum.candidate.collateralStrategy = "random"
      stratum.candidate.refreshForProtocolTxs = false
      stratum.candidate.minNewProtocolTxs = 3
      stratum.candidate.cacheRefreshMs = 45000
    """)))
    configured.minCandidateChangeRevenue shouldBe 0L
    configured.waitForBlockPackage shouldBe false
    configured.logBudgets shouldBe true
    configured.collateralStrategy shouldBe CandidateConfig.Random
    configured.refreshForProtocolTxs shouldBe false
    configured.minNewProtocolTxs shouldBe 3
    configured.cacheRefreshMs shouldBe 45000
  }

  "CandidateConfig.pinTarget" should "pin only when this miner builds candidates with rollup work" in {
    def target(overrides: String): Int = CandidateConfig.pinTarget(Configuration(
      ConfigFactory.parseString(overrides).withFallback(shipped.underlying).resolve()))
    val building = """
      lithos-tasks.stratum-server.enabled = true
      stratum.candidate.blockTransactions = true
      stratum.candidate.sources.rollups.enabled = true
    """
    target(building) shouldBe 1
    target(building + "\nstratum.candidate.pinnedInputs = 3") shouldBe 3
    withClue("a pin nothing uses only withholds a box: ") {
      target(building + "\nstratum.candidate.blockTransactions = false") shouldBe 0
      target(building + "\nlithos-tasks.stratum-server.enabled = false") shouldBe 0
      target(building + "\nstratum.candidate.sources.rollups.enabled = false") shouldBe 0
      target(building + "\nstate.disableTransforms = true") shouldBe 0
    }
    CandidateConfig.pinTarget(Configuration.empty) shouldBe 0
  }

  "RollupSourceConfig.Default" should "equal what the shipped application.conf parses" in {
    RollupSourceConfig(shipped) shouldEqual RollupSourceConfig.Default
    RollupSourceConfig(Configuration.empty) shouldEqual RollupSourceConfig.Default
  }

  "A config without a source's block" should "leave storage rent on" in {
    CandidateConfig(Configuration.empty).sources(CandidateSourceConfig.Rent).enabled shouldBe true
  }

  it should "leave the DEX sources on, and block transactions with them" in {
    val defaults = CandidateConfig(Configuration.empty)
    defaults.blockTransactions shouldBe true
    defaults.sources(CandidateSourceConfig.LithosDex).enabled shouldBe true
    defaults.sources(CandidateSourceConfig.ErgoDex).enabled shouldBe true
  }

  it should "leave the separate V2 candidate flush source on by default" in {
    val name = CandidateSourceConfig.LithosDexV2Flush
    val defaults = CandidateConfig(Configuration.empty).sources(name)
    CandidateConfig(shipped).sources(name) shouldBe defaults
    defaults.enabled shouldBe true
    defaults.maxTxs shouldBe 1
  }

  "StratumConfig.DefaultReductionMultiplier" should "equal what the shipped application.conf parses" in {
    new StratumConfig(shipped).reductionMultiplier shouldEqual StratumConfig.DefaultReductionMultiplier
  }

  it should "apply when the key is absent, keeping the super-share diff for older configs" in {
    val absent = Configuration(shipped.underlying.withoutPath("stratum.reductionMultiplier"))
    new StratumConfig(absent).reductionMultiplier shouldEqual StratumConfig.DefaultReductionMultiplier
    StratumConfig.DefaultReductionMultiplier shouldEqual lfsm.LFSMHelpers.NISP_COEFFICIENT
  }

  "stratum.niceHashMode" should "ship off, and stay off when the key is absent" in {
    new StratumConfig(shipped).niceHashMode shouldBe false
    new StratumConfig(Configuration(shipped.underlying.withoutPath("stratum.niceHashMode"))).niceHashMode shouldBe false
  }

  "StratumConfig.DefaultBindAddress" should "equal what the shipped application.conf parses" in {
    new StratumConfig(shipped).bindAddress shouldEqual StratumConfig.DefaultBindAddress
  }

  it should "apply when the key is absent, so older configs keep listening on every interface" in {
    val absent = Configuration(shipped.underlying.withoutPath("stratum.bindAddress"))
    new StratumConfig(absent).bindAddress shouldEqual StratumConfig.DefaultBindAddress
  }

  "BatchingConfig" should "search each plan for 250 ms when searchBudgetMs is absent" in {
    BatchingConfig(Configuration.empty, "lithosdex").searchBudgetMs shouldBe 250L
    BatchingConfig(Configuration(ConfigFactory.parseString("batching.ergodex.searchBudgetMs = 0")), "ergodex")
      .searchBudgetMs shouldBe 0L
  }

  "StateConfig.DefaultAutoCommit" should "equal what the shipped application.conf parses" in {
    new StateConfig(shipped).autoCommit shouldEqual StateConfig.DefaultAutoCommit
  }

  it should "leave auto-commit off when the key is absent" in {
    new StateConfig(Configuration.empty).autoCommit shouldBe false
  }

  "BatchingConfig.ErgoDexDefault" should "equal what the shipped application.conf parses" in {
    BatchingConfig(shipped, "ergodex") shouldEqual BatchingConfig.ErgoDexDefault
  }

  "LithosDexBatchingConfig.Default" should "equal what the shipped application.conf parses" in {
    LithosDexBatchingConfig(shipped) shouldEqual LithosDexBatchingConfig.Default
  }

  "ForwardsBatchingConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    ForwardsBatchingConfig(shipped) shouldEqual ForwardsBatchingConfig.Default
    ForwardsBatchingConfig(Configuration.empty) shouldEqual ForwardsBatchingConfig.Default
  }

  it should "leave the forwards candidate source on, so this miner's blocks record difficulty" in {
    CandidateConfig(Configuration.empty).sources(CandidateSourceConfig.Forwards).enabled shouldBe true
  }

  "SigmaFiBatchingConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    SigmaFiBatchingConfig(shipped) shouldEqual SigmaFiBatchingConfig.Default
    SigmaFiBatchingConfig(Configuration.empty) shouldEqual SigmaFiBatchingConfig.Default
    CandidateConfig(Configuration.empty).sources(CandidateSourceConfig.SigmaFi) shouldEqual
      CandidateConfig(shipped).sources(CandidateSourceConfig.SigmaFi)
  }

  "SigmaFiBondsConfig.Default" should "equal what the shipped application.conf parses, at the shipped fee floor" in {
    SigmaFiBondsConfig(shipped) shouldEqual SigmaFiBondsConfig.Default
    SigmaFiBondsConfig(Configuration.empty) shouldEqual SigmaFiBondsConfig.Default
    SigmaFiBondsConfig.Default.batchingFeeNanoErg should be >= SigmaFiBatchingConfig.Default.minBatchingFeeNanoErg
  }

  "ZcConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    ZcConfig(shipped) shouldEqual ZcConfig.Default
    ZcConfig(Configuration.empty) shouldEqual ZcConfig.Default
  }

  "ArbConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    ArbConfig(shipped) shouldEqual ArbConfig.Default
    ArbConfig(Configuration.empty) shouldEqual ArbConfig.Default
  }

  "LD2ClientConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    LD2ClientConfig(shipped) shouldEqual LD2ClientConfig.Default
    LD2ClientConfig(Configuration.empty) shouldEqual LD2ClientConfig.Default
    LD2ClientConfig.Default.enabled shouldBe true
  }

  "LD2MaintenanceConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    LD2MaintenanceConfig(shipped) shouldEqual LD2MaintenanceConfig.Default
    LD2MaintenanceConfig(Configuration.empty) shouldEqual LD2MaintenanceConfig.Default
    LD2MaintenanceConfig.Default.interval shouldBe None
    LD2MaintenanceConfig.Default.minPendingNanoErg shouldBe None
    LD2MaintenanceConfig.Default.minPendingRawLit shouldBe None
    LD2MaintenanceConfig.Default.refresh shouldBe false
    LD2MaintenanceConfig.Default.refreshProvisions shouldBe true
    LD2MaintenanceConfig.Default.advanceCreations shouldBe true
  }

  "LD2AuctionBuyerConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    LD2AuctionBuyerConfig(shipped) shouldEqual LD2AuctionBuyerConfig.Default
    LD2AuctionBuyerConfig(Configuration.empty) shouldEqual LD2AuctionBuyerConfig.Default
    LD2AuctionBuyerConfig.Default.enabled shouldBe true
  }

  "LD2FallbackExecutorConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    LD2FallbackExecutorConfig(shipped) shouldEqual LD2FallbackExecutorConfig.Default
    LD2FallbackExecutorConfig(Configuration.empty) shouldEqual LD2FallbackExecutorConfig.Default
    LD2FallbackExecutorConfig.Default.enabled shouldBe true
  }

  "ForwardsOffersConfig.Default" should "equal what the shipped application.conf parses, and what an empty one does" in {
    ForwardsOffersConfig(shipped) shouldEqual ForwardsOffersConfig.Default
    ForwardsOffersConfig(Configuration.empty) shouldEqual ForwardsOffersConfig.Default
    ForwardsOffersConfig.Default.invalid shouldBe None
  }

  it should "limit only windows shorter than shortWindowEpochs, in LIT base units" in {
    val limits = ForwardsOffersConfig.Default
    limits.maxNotional(7) shouldBe Some(10000L * 1000000000L)
    limits.maxNotional(8) shouldBe None
    ForwardsOffersConfig(1, 0L).maxNotional(120) shouldBe None
    ForwardsOffersConfig(0, 5L).invalid should not be empty
    ForwardsOffersConfig(8, -1L).invalid should not be empty
  }

  "LithosDexOrdersConfig.Default" should "equal what the shipped application.conf parses" in {
    LithosDexOrdersConfig(shipped) shouldEqual LithosDexOrdersConfig.Default
    LithosDexOrdersConfig(Configuration.empty) shouldEqual LithosDexOrdersConfig.Default
  }

  "LithosDexPoolsConfig.Default" should "equal what the shipped application.conf parses" in {
    LithosDexPoolsConfig(shipped) shouldEqual LithosDexPoolsConfig.Default
    LithosDexPoolsConfig(Configuration.empty) shouldEqual LithosDexPoolsConfig.Default
  }

  it should "drop an entry that is not a pool NFT id, and read ids in any case" in {
    val listed = Configuration(ConfigFactory.parseString(
      s"""lithosdex.pools.hidden = ["${"AB" * 32}", "not-an-id"]"""))
    LithosDexPoolsConfig(listed).hidden shouldBe Set("ab" * 32)
    LithosDexPoolsConfig(Configuration(ConfigFactory.parseString("lithosdex.pools.hidden = []"))).hidden shouldBe empty
  }

  "LithosDexBatchingConfig" should "read autoFlush from the LithosDex block, on when absent" in {
    LithosDexBatchingConfig(Configuration.empty).autoFlush shouldBe true
    LithosDexBatchingConfig(Configuration(ConfigFactory.parseString("batching.lithosdex.autoFlush = false")))
      .autoFlush shouldBe false
  }

  it should "read discoverPools from the LithosDex block, on when absent" in {
    LithosDexBatchingConfig(Configuration.empty).discoverPools shouldBe true
    LithosDexBatchingConfig(Configuration(ConfigFactory.parseString("batching.lithosdex.discoverPools = false")))
      .discoverPools shouldBe false
  }

  /** The flag has to come from the adapter's own block, or turning one adapter off turns nothing off. */
  "BatchingConfig" should "read each adapter's enabled flag from that adapter's block" in {
    val configured = Configuration(ConfigFactory.parseString("""
      batching.ergodex.enabled = false
      stratum.candidate.enabled = true
    """))
    BatchingConfig(configured, "ergodex").enabled shouldBe false
    BatchingConfig(configured, "lithosdex").enabled shouldBe BatchingConfig.Default.enabled
  }

  "EmissionConfig.Default" should "equal what the shipped application.conf parses" in {
    EmissionConfig(shipped) shouldEqual EmissionConfig.Default
  }

  /**
   * Catches a renamed key, which is otherwise silent: the reader falls back to its default and the
   * client starts with a value the operator did not choose. A comparison against the shipped block
   * is the only thing that notices, since every key here is optional by design.
   */
  "WalletConfig.Default" should "equal what the shipped application.conf parses" in {
    WalletConfig(shipped) shouldEqual WalletConfig.Default
  }

  /**
   * And that validation is looking at keys that exist. A rule naming a key nothing ships is not a
   * loose rule, it is no rule at all, so the value it was meant to bound goes unchecked.
   */
  "Every wallet key validation names" should "be present in the shipped application.conf" in {
    val validated = Seq("max-inputs", "max-descriptors", "max-descriptor-bytes", "max-input-bytes",
      "page-size", "inventory-walk-timeout-ms", "reservation-timeout-ms", "node-call-timeout-ms",
      "node-read-timeout-ms", "node-max-response-bytes", "max-wallet-inputs", "max-optional-inputs",
      "consolidation.enabled", "consolidation.target-utxos", "consolidation.interval-ms",
      "consolidation.min-inputs", "consolidation.num-transactions", "consolidation.attempt-timeout-ms",
      "consolidation.request-timeout-ms", "reward-sweep.enabled", "reward-sweep.interval-ms",
      "reconcile.cancel-stale-sends", "reconcile.cancel-after-blocks", "reconcile.hold-ceiling-ms",
      "seed.on-initial-commitment", "seed.target-utxos")
    validated.foreach { key =>
      withClue(s"wallet.$key is validated but not shipped: ") {
        shipped.underlying.hasPath(s"wallet.$key") shouldBe true
      }
    }
  }

  /** Compares optional sync defaults field by field so failures identify the divergent key. */
  "SyncConfig defaults" should "equal what the shipped application.conf parses" in {
    val shippedSync = new SyncConfig(shipped)
    val absent = new SyncConfig(Configuration(ConfigFactory.parseString(
      s"sync.startHeight = ${shippedSync.startHeight}")))

    withClue("sync.materializedDictionaryCacheEntries: ") {
      absent.materializedDictionaryCacheEntries shouldEqual shippedSync.materializedDictionaryCacheEntries
    }
    withClue("sync.storage.backend: ") { absent.storageBackend shouldEqual shippedSync.storageBackend }
    withClue("sync.storage.path: ") { absent.storagePath shouldEqual shippedSync.storagePath }
    withClue("sync.snapshots.enabled: ") { absent.snapshotsEnabled shouldEqual shippedSync.snapshotsEnabled }
    withClue("sync.snapshots.intervalBlocks: ") { absent.snapshotInterval shouldEqual shippedSync.snapshotInterval }
    withClue("sync.snapshots.retention: ") { absent.snapshotRetention shouldEqual shippedSync.snapshotRetention }
    withClue("sync.catchUpBatchBlocks: ") { absent.catchUpBatchBlocks shouldEqual shippedSync.catchUpBatchBlocks }
    withClue("sync.mempool.maxTransactions: ") {
      absent.mempoolMaxTransactions shouldEqual shippedSync.mempoolMaxTransactions
    }
    withClue("sync.minerDictionary.bootstrap: ") {
      absent.minerDictionaryBootstrap shouldEqual shippedSync.minerDictionaryBootstrap
    }
    withClue("sync.minerDictionary.maxTransforms: ") {
      absent.minerDictionaryMaxTransforms shouldEqual shippedSync.minerDictionaryMaxTransforms
    }
    withClue("sync.retriesBeforeAlarm: ") {
      absent.retriesBeforeAlarm shouldEqual shippedSync.retriesBeforeAlarm
    }
    withClue("sync.revalidationChecks: ") { absent.revalidationChecks shouldEqual shippedSync.revalidationChecks }
    withClue("sync.cursorWindow: ") { absent.cursorWindow shouldEqual shippedSync.cursorWindow }
    withClue("sync.minerDictionary.repairInterval: ") {
      absent.dictionaryRepairInterval shouldEqual shippedSync.dictionaryRepairInterval
    }
    withClue("sync.pollInterval: ") { absent.pollInterval shouldEqual shippedSync.pollInterval }
    withClue("sync.mempool.refreshInterval: ") {
      absent.mempoolRefreshInterval shouldEqual shippedSync.mempoolRefreshInterval
    }
    withClue("sync.quarantine.repairAttempts: ") {
      absent.quarantineRepairAttempts shouldEqual shippedSync.quarantineRepairAttempts
    }
    withClue("sync.quarantine.retentionBlocks: ") {
      absent.quarantineRetentionBlocks shouldEqual shippedSync.quarantineRetentionBlocks
    }
    withClue("sync.quarantine.maintenanceCheckpoints: ") {
      absent.quarantineMaintenanceCheckpoints shouldEqual shippedSync.quarantineMaintenanceCheckpoints
    }
    withClue("sync.quarantine.checkpointIntervalBlocks: ") {
      absent.quarantineCheckpointIntervalBlocks shouldEqual shippedSync.quarantineCheckpointIntervalBlocks
    }
    withClue("sync.quarantine.maxTransforms: ") {
      absent.quarantineMaxTransforms shouldEqual shippedSync.quarantineMaxTransforms
    }
    withClue("sync.quarantine.repairTimeout: ") {
      absent.quarantineRepairTimeout shouldEqual shippedSync.quarantineRepairTimeout
    }
    withClue("sync.snapshots.maxEntryBytes: ") {
      absent.snapshotMaxEntryBytes shouldEqual shippedSync.snapshotMaxEntryBytes
    }
  }

  /**
   * Every optional key is compared above. This fails when one is added to `SyncConfig` and not to the
   * comparison, which is how a default silently drifts from the shipped file.
   */
  "SyncConfig" should "have every optional key covered by the defaults comparison" in {
    // Every value except `startHeight`, which is required and so has no default to drift from.
    val comparedOptional = 23
    val required = 1
    val fields = classOf[SyncConfig].getDeclaredMethods.count(m => m.getParameterCount == 0 &&
      !m.getName.contains("$") && m.getName != "config")
    withClue(s"SyncConfig exposes $fields values; the defaults test compares $comparedOptional " +
      s"optional plus $required required: ") {
      fields shouldEqual comparedOptional + required
    }
  }

  "sync.materializedDictionaryCacheEntries" should "bound always-resident AVL provers" in {
    val entries = new SyncConfig(shipped).materializedDictionaryCacheEntries
    entries should be <= 64
    entries should be > 0
  }

  /**
   * Intervals are floors: a zero repair interval makes every tick due, and the repair would then
   * crowd out block polling for as long as the dictionary stays faulted.
   */
  "sync interval keys" should "sit above the floors validation enforces" in {
    val sync = new SyncConfig(shipped)
    sync.pollInterval.toMillis should be >= 1000L
    sync.mempoolRefreshInterval.toMillis should be >= 1000L
    sync.revalidationChecks.toMillis should be >= 1000L
    sync.dictionaryRepairInterval.toMillis should be >= 30000L
    sync.quarantineRepairTimeout.toMillis should be >= 1000L
  }

  /** Cursors are cheap, so this is sized for fork discovery rather than dictionary retention. */
  "sync.cursorWindow" should "fit in one node chain-slice request" in {
    val sync = new SyncConfig(shipped)
    sync.cursorWindow should be > 0
    // The node serves at most 16384 headers in one chainSlice, and commonAncestor asks in one call.
    sync.cursorWindow should be <= 16000
  }

  // Every configured lender key must have a corresponding wallet secret.
  "node.numAddresses" should "cover every lender key the shipped config permits" in {
    val numAddresses = shipped.get[Int]("node.numAddresses")
    val maxLenderKeys = shipped.get[Int]("emission.maxLenderKeys")
    withClue(s"numAddresses=$numAddresses must be >= maxLenderKeys=$maxLenderKeys, or keys past " +
      s"index ${numAddresses - 1} receive funds this client cannot sign for: ") {
      numAddresses should be >= maxLenderKeys
    }
  }

  "LithosDex V2 config defaults" should "equal what the shipped application.conf parses and pass ConfigValidation" in {
    LD2ClientConfig(shipped) shouldEqual LD2ClientConfig.Default
    LD2ClientConfig(Configuration.empty) shouldEqual LD2ClientConfig.Default
    LD2MaintenanceConfig(shipped) shouldEqual LD2MaintenanceConfig.Default
    LD2MaintenanceConfig(Configuration.empty) shouldEqual LD2MaintenanceConfig.Default
    LD2AuctionBuyerConfig(shipped) shouldEqual LD2AuctionBuyerConfig.Default
    LD2AuctionBuyerConfig(Configuration.empty) shouldEqual LD2AuctionBuyerConfig.Default
    LD2FallbackExecutorConfig(shipped) shouldEqual LD2FallbackExecutorConfig.Default
    LD2FallbackExecutorConfig(Configuration.empty) shouldEqual LD2FallbackExecutorConfig.Default

    shipped.get[Boolean]("lithosdex-v2.settlement.listV1Hub") shouldBe
      transactions.batching.lithosdex.LD2ArbSource.DefaultListV1Hub
    shipped.get[Int]("lithosdex-v2.settlement.maxBatchesPerBlock") shouldBe
      transactions.batching.lithosdex.LD2ArbSource.DefaultMaxBatchesPerBlock

    // Mainnet ships its settlement singleton and hub.
    lithosdex.v2.LD2Deployment.settlementNft(org.ergoplatform.appkit.NetworkType.MAINNET).map(_.toString) shouldBe
      Some(lithosdex.v2.LD2Deployment.SETTLEMENT_NFT_MAINNET)
    lithosdex.v2.LD2Deployment.hubIds(org.ergoplatform.appkit.NetworkType.MAINNET)
      .map(ids => (ids.poolNft.toString, ids.vaultNft.toString, ids.provisionToken.toString)) shouldBe
      Some((lithosdex.v2.LD2Deployment.HUB_POOL_NFT_MAINNET, lithosdex.v2.LD2Deployment.HUB_VAULT_NFT_MAINNET,
        lithosdex.v2.LD2Deployment.HUB_PROVISION_TOKEN_MAINNET))

    // Every shipped venue parses, once: a malformed entry would be dropped without a warning.
    val shippedVenues = shipped.get[Seq[String]]("lithosdex-v2.settlement.legacyVenues")
    shippedVenues should not be empty
    shippedVenues.distinct shouldEqual shippedVenues
    transactions.batching.lithosdex.LD2ArbSource.configuredLegacyVenues(shipped)
      .map { case (nft, kind) => s"$nft:$kind" } shouldEqual shippedVenues

    // ConfigValidation rejects malformed lithosdex-v2.* and batching.arb.lithosdexV2.* keys.
    def withOverrides(hocon: String): Configuration =
      Configuration(ConfigFactory.parseString(hocon).withFallback(shipped.underlying).resolve())

    // Kind 5 (Mew token/token) is accepted alongside ErgoDEX kinds 2 and 3.
    noException should be thrownBy Configs.validateAll(withOverrides(s"""
      node.networkType = "TESTNET"
      lithosdex-v2.settlement.legacyVenues = ["${"11" * 32}:2", "${"22" * 32}:3", "${"33" * 32}:5"]
    """))

    val badHex = intercept[ConfigValidationException](Configs.validateAll(withOverrides("""
      node.networkType = "TESTNET"
      batching.arb.lithosdexV2.settlementNft = "not-a-hex-id"
      batching.arb.lithosdexV2.poolNft = "1111111111111111111111111111111111111111111111111111111111111111"
      lithosdex-v2.settlement.maxBatchesPerBlock = 0
      lithosdex-v2.settlement.legacyVenues = ["bad-entry"]
      lithosdex-v2.maintenance.interval = 5 seconds
      lithosdex-v2.auctionBuyer.minReturnPercent = -1
      batching.sigmafi.collateralArb.minReturnPercent = -1
      batching.sigmafi.collateralArb.maxErgIn = -1
    """)))
    val msg = badHex.getMessage
    Seq(
      "batching.arb.lithosdexV2.settlementNft",
      "batching.arb.lithosdexV2.vaultNft",
      "batching.arb.lithosdexV2.provisionToken",
      "lithosdex-v2.settlement.maxBatchesPerBlock",
      "lithosdex-v2.settlement.legacyVenues",
      "lithosdex-v2.maintenance.interval",
      "lithosdex-v2.auctionBuyer.minReturnPercent",
      "batching.sigmafi.collateralArb.minReturnPercent",
      "batching.sigmafi.collateralArb.maxErgIn"
    ).foreach(k => msg should include(k))
  }
}
