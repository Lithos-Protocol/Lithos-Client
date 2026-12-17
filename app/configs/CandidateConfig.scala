package configs

import play.api.{ConfigLoader, Configuration}

/** Optional mining package settings. Durations are milliseconds and revenue is nanoERG. */
case class CandidateConfig(collateralPoolSize: Int,
                           collateralRefreshInterval: Int,
                           blockTransactions: Boolean,
                           sources: Map[String, CandidateSourceConfig],
                           blockShare: Double,
                           useTruePropCollection: Boolean,
                           genesisWaitMs: Int,
                           mempoolRefreshMs: Int,
                           blockTxTimeout: Int,
                           logTimings: Boolean,
                           minCandidateChangeRevenue: Long = 1000000L,
                           waitForBlockPackage: Boolean = true,
                           logBudgets: Boolean = false,
                           clearanceAge: Int = 7200,
                           refreshForProtocolTxs: Boolean = true,
                           minNewProtocolTxs: Int = 1,
                           pinnedInputs: Int = 1,
                           collateralStrategy: String = CandidateConfig.HighestFee,
                           cacheRefreshMs: Int = 30000,
                           arbReservedShare: Double = CandidateConfig.DefaultArbReservedShare) {

  /** One source's limits. Every source this client wires has an entry, so any other name is a defect. */
  def limitsFor(name: String): CandidateSourceConfig =
    sources.getOrElse(name, throw new IllegalArgumentException(s"no candidate source named '$name'"))
}

object CandidateConfig {

  final val HighestFee = "highestFee"
  final val Random = "random"
  final val CollateralStrategies: Seq[String] = Seq(HighestFee, Random)

  /**
   * Bounds on `clearanceAge`. Below 100 a box that bids nothing overtakes the bids almost at once, and
   * above 14400 blocks, about 20 days on mainnet, a box can sit in the active set for weeks.
   */
  final val MinClearanceAge: Int = 100
  final val MaxClearanceAge: Int = 14400

  /**
   * Bounds on `cacheRefreshMs`. The node replaces a cached candidate once it is 60 s old, so a re-send
   * must reach it within 60 s of that; the upper bound leaves 5 s for a request already in flight.
   */
  final val MinCacheRefreshMs: Int = 20000
  final val MaxCacheRefreshMs: Int = 55000

  /**
   * Share of the package's bytes and cost the other sources leave for arbitrage, up to what it offers. Arb is
   * admitted last, so without it a block where every source fills leaves arb nothing.
   */
  final val DefaultArbReservedShare: Double = 0.25

  /** Mirrors the `stratum.candidate` block in `application.conf`; keep the two in step. */
  val Default: CandidateConfig = CandidateConfig(
    collateralPoolSize = 100,
    collateralRefreshInterval = 60000,
    blockTransactions = true,
    sources = Map(
      CandidateSourceConfig.Rollups -> CandidateSourceConfig.Default,
      // Room for a run of Clears; Activates alone stop at `emission.candidateActivates`.
      CandidateSourceConfig.Emissions -> CandidateSourceConfig.Default.copy(maxTxs = 20),
      // Each collection is two transactions: one sweep, and the merge folding its proceeds into one box. Twice the
      // usual cost, because a claim with its own proceeds output also pays for a signed merge input.
      CandidateSourceConfig.Rent ->
        CandidateSourceConfig.Default.copy(enabled = true, maxTxs = 8, maxCost = 2000000L),
      // The slots include placement ancestors and executions.
      CandidateSourceConfig.ErgoDex -> CandidateSourceConfig.Default.copy(maxTxs = 40),
      // On by default: V1 LithosDex is the protocol's own DEX. Slots include placements and the flush.
      CandidateSourceConfig.LithosDex -> CandidateSourceConfig.Default.copy(enabled = true, maxTxs = 20,
        maxBytes = 131072L, maxCost = 500000L),
      // On by default: fee-free flush of the V2 hub's pending fees in spare block space.
      // Does nothing without a V2 hub deployment.
      CandidateSourceConfig.LithosDexV2Flush -> CandidateSourceConfig(enabled = true, maxTxs = 1,
        maxBytes = 16384L, maxCost = 100000L),
      // On by default: recording difficulty keeps the protocol's forwards settleable. One recording and the
      // settlements chained after it.
      CandidateSourceConfig.Forwards -> CandidateSourceConfig.Default.copy(enabled = true, maxTxs = 10),
      // On by default: liquidating matured SigmaFi bonds needs no stake. One transaction holds a whole batch, and a
      // batch split to fit takes a slot per part, so as many slots as bonds in a batch keep every bond.
      CandidateSourceConfig.SigmaFi -> CandidateSourceConfig.Default.copy(enabled = true, maxTxs = 20),
      // Asked only while `batching.arb.enabled`, after the DEX batchers. Every leg of a cycle takes a slot, and
      // 150 of the costliest arb transaction fit the cost and the bytes.
      CandidateSourceConfig.Arb -> CandidateSourceConfig.Default.copy(enabled = true, maxTxs = 150, maxBytes = 491520L,
        maxCost = 3000000L)),
    blockShare = 0.75,
    useTruePropCollection = false,
    genesisWaitMs = 1500,
    mempoolRefreshMs = 20000,
    blockTxTimeout = 20000,
    logTimings = false,
    minCandidateChangeRevenue = 1000000L,
    waitForBlockPackage = true,
    logBudgets = false,
    clearanceAge = 7200,
    refreshForProtocolTxs = true,
    minNewProtocolTxs = 1,
    pinnedInputs = 1,
    collateralStrategy = HighestFee,
    cacheRefreshMs = 30000,
    arbReservedShare = DefaultArbReservedShare
  )

  /**
   * Wallet boxes the engine pins for candidate funding. Zero unless candidates are actually built
   * with rollup work, since a pin nothing uses only withholds a box.
   */
  def pinTarget(config: Configuration): Int = {
    val candidate = CandidateConfig(config)
    val rollups = candidate.limitsFor(CandidateSourceConfig.Rollups)
    val mining = scala.util.Try(new TasksConfig(config).stratumServerTaskConfig.enabled).getOrElse(false)
    val transforming = !new StateConfig(config).disableTransforms.getOrElse(false)
    if (mining && transforming && candidate.blockTransactions && rollups.enabled && rollups.maxTxs > 0)
      candidate.pinnedInputs
    else 0
  }

  def apply(config: Configuration): CandidateConfig = {
    def int(key: String, fallback: Int): Int =
      config.getOptional(s"stratum.candidate.$key")(ConfigLoader.intLoader).getOrElse(fallback)

    def bool(key: String, fallback: Boolean): Boolean =
      config.getOptional(s"stratum.candidate.$key")(ConfigLoader.booleanLoader).getOrElse(fallback)

    def double(key: String, fallback: Double): Double =
      config.getOptional(s"stratum.candidate.$key")(ConfigLoader.doubleLoader).getOrElse(fallback)

    CandidateConfig(
      collateralPoolSize = int("collateralPoolSize", Default.collateralPoolSize),
      collateralRefreshInterval = int("collateralRefreshInterval", Default.collateralRefreshInterval),
      blockTransactions = bool("blockTransactions", Default.blockTransactions),
      sources = Default.sources.map { case (name, fallback) =>
        name -> CandidateSourceConfig(config, name, fallback) },
      blockShare = double("blockShare", Default.blockShare),
      useTruePropCollection = bool("useTruePropCollection", Default.useTruePropCollection),
      genesisWaitMs = int("genesisWaitMs", Default.genesisWaitMs),
      mempoolRefreshMs = int("mempoolRefreshMs", Default.mempoolRefreshMs),
      blockTxTimeout = int("blockTxTimeout", Default.blockTxTimeout),
      logTimings = bool("logTimings", Default.logTimings),
      minCandidateChangeRevenue = config.getOptional[Long]("stratum.candidate.minCandidateChangeRevenue")
        .getOrElse(Default.minCandidateChangeRevenue),
      waitForBlockPackage = bool("waitForBlockPackage", Default.waitForBlockPackage),
      logBudgets = bool("logBudgets", Default.logBudgets),
      clearanceAge = int("clearanceAge", Default.clearanceAge),
      refreshForProtocolTxs = bool("refreshForProtocolTxs", Default.refreshForProtocolTxs),
      minNewProtocolTxs = int("minNewProtocolTxs", Default.minNewProtocolTxs),
      pinnedInputs = int("pinnedInputs", Default.pinnedInputs),
      collateralStrategy = config.getOptional[String]("stratum.candidate.collateralStrategy")
        .getOrElse(Default.collateralStrategy),
      cacheRefreshMs = int("cacheRefreshMs", Default.cacheRefreshMs),
      arbReservedShare = config.getOptional(s"stratum.candidate.sources.${CandidateSourceConfig.Arb}.reservedShare")(
        ConfigLoader.doubleLoader).getOrElse(Default.arbReservedShare)
    )
  }
}
