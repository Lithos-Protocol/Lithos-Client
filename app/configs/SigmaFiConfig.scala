package configs

import play.api.{ConfigLoader, Configuration}

/**
 * The `batching.sigmafi` block: ZC Standard batching settings, broadcast wait and fee floors.
 *
 * @param broadcastAfterBlocks  blocks after a box becomes eligible that only this miner's own blocks carry its
 *                              execution, fee-less, its fee going to the pool. From then on, with `broadcast`,
 *                              it is broadcast, paying the miner fee out of the batching fee
 * @param minBatchingFeeNanoErg least fee reserve a ZC bond liquidation must pay
 * @param minActionFeeNanoErg   least reward a ZC match, share/wrap mint, pull, refund or refresh must pay
 * @param collateralArb         the `collateralArb` block: ZC collateral arb broadcast in one transaction each
 * @param seriesEnabled         whether series pools are worked at all: their mints, loans, sweeps, resting orders and renewals
 * @param maxSeriesTxsPerPass   most transactions one candidate build or broadcast pass spends on series pools
 * @param maxSeriesTracked      most series pools one build or pass works, those holding most first
 */
case class SigmaFiBatchingConfig(batching: BatchingConfig, broadcastAfterBlocks: Int, minBatchingFeeNanoErg: Long,
                                 minActionFeeNanoErg: Long = SigmaFiBatchingConfig.ShippedMinActionFee,
                                 collateralArb: ZcCollateralArbConfig = ZcCollateralArbConfig.Default,
                                 seriesEnabled: Boolean = true,
                                 maxSeriesTxsPerPass: Int = SigmaFiBatchingConfig.ShippedMaxSeriesTxs,
                                 maxSeriesTracked: Int = SigmaFiBatchingConfig.ShippedMaxSeriesTracked)

/**
 * The `batching.sigmafi.collateralArb` block: buying a defaulted loan's collateral, a Dutch vault's or a series' lot, a lot auction or a
 * sale order with what it sells for, in broadcast transactions that spend no wallet box. With `maxErgIn` over 0, token collateral of a
 * token loan that needs two swaps is bought with the wallet's ERG and sold by a second transaction. Only that reads `minReturnPercent`
 * and `maxErgIn`.
 *
 * @param broadcast        whether the background tick sends these at all
 * @param minProfitNanoErg least net ERG profit one purchase must leave, after its miner fees
 * @param minProfitPercent least a purchase of defaulted collateral must earn, as a percentage of what it costs
 * @param minReturnPercent least net ERG profit of a purchase paid from the wallet, as a percentage of what it spends
 * @param maxErgIn         most nanoERG one such purchase spends, its miner fee included; 0, the default, makes none and looks for none
 */
case class ZcCollateralArbConfig(broadcast: Boolean, minProfitNanoErg: Long, minReturnPercent: Int, maxErgIn: Long, minProfitPercent: Int = 1)

object ZcCollateralArbConfig {

  /** Mirrors `batching.sigmafi.collateralArb` in application.conf; keep the two in step. */
  val Default: ZcCollateralArbConfig = ZcCollateralArbConfig(broadcast = true, minProfitNanoErg = 10000000L,
    minReturnPercent = 10, maxErgIn = 0L, minProfitPercent = 1)

  def apply(config: Configuration, path: String): ZcCollateralArbConfig = {
    def key(name: String) = s"$path.collateralArb.$name"
    ZcCollateralArbConfig(
      config.getOptional(key("broadcast"))(ConfigLoader.booleanLoader).getOrElse(Default.broadcast),
      config.getOptional(key("minProfitNanoErg"))(ConfigLoader.longLoader).getOrElse(Default.minProfitNanoErg),
      config.getOptional(key("minReturnPercent"))(ConfigLoader.intLoader).getOrElse(Default.minReturnPercent),
      config.getOptional(key("maxErgIn"))(ConfigLoader.longLoader).getOrElse(Default.maxErgIn),
      config.getOptional(key("minProfitPercent"))(ConfigLoader.intLoader).getOrElse(Default.minProfitPercent))
  }
}

object SigmaFiBatchingConfig {

  /** The batching block and candidate source key the SigmaFi batcher reads. */
  final val Name: String = CandidateSourceConfig.SigmaFi

  /**
   * The shipped liquidation fee floor (0.005 ERG), the least a series may set for its loans. Anyone can build a bond
   * naming an asset they hold, and its liquidation pays everything back to them, so a bond paying nothing would be free
   * filler in every Lithos block. The highest rewards go first, so cheap bonds never push out better ones.
   */
  final val ShippedMinBatchingFee: Long = 5000000L

  /** The shipped floor for non-liquidation ZC actions (0.002 ERG), matching the zcs1 contract floor. */
  final val ShippedMinActionFee: Long = 2000000L

  final val ShippedMaxSeriesTxs = 10
  final val ShippedMaxSeriesTracked = 50

  /** Mirrors `batching.sigmafi` in application.conf; keep the two in step. */
  val Default: SigmaFiBatchingConfig = SigmaFiBatchingConfig(
    BatchingConfig.Default.copy(scanIntervalMs = 30000L, maxOrdersPerBlock = 20),
    broadcastAfterBlocks = 0,
    minBatchingFeeNanoErg = ShippedMinBatchingFee,
    minActionFeeNanoErg = ShippedMinActionFee)

  def apply(config: Configuration): SigmaFiBatchingConfig = {
    def count(name: String, default: Int): Int = {
      val key = s"batching.$Name.$name"
      val n = config.getOptional(key)(ConfigLoader.intLoader).getOrElse(default)
      if (n < 0) Configs.fail(key, "cannot be negative")
      n
    }
    SigmaFiBatchingConfig(
      BatchingConfig(config, Name, Default.batching),
      config.getOptional(s"batching.$Name.broadcastAfterBlocks")(ConfigLoader.intLoader)
        .getOrElse(Default.broadcastAfterBlocks),
      config.getOptional(s"batching.$Name.minBatchingFeeNanoErg")(ConfigLoader.longLoader)
        .getOrElse(Default.minBatchingFeeNanoErg),
      config.getOptional(s"batching.$Name.minActionFeeNanoErg")(ConfigLoader.longLoader)
        .getOrElse(Default.minActionFeeNanoErg),
      ZcCollateralArbConfig(config, s"batching.$Name"),
      config.getOptional(s"batching.$Name.seriesEnabled")(ConfigLoader.booleanLoader).getOrElse(Default.seriesEnabled),
      count("maxSeriesTxsPerPass", Default.maxSeriesTxsPerPass),
      count("maxSeriesTracked", Default.maxSeriesTracked))
  }
}

/**
 * The `sigmafi.zc` block: live tracking of the SigmaFi ZC Standard's boxes.
 *
 * @param enabled            whether this client follows ZC boxes at all; off leaves every ZC read unavailable
 * @param maxBoxes           most ZC boxes held in memory, at roughly 2 KB each. Past it a box joins only in place of one
 *                           holding less ERG, so crowding real boxes out costs a spammer ERG locked in every slot
 * @param fillsFromHeight    the height the fill history replays from: the first block holding a ZC box. 0 keeps the
 *                           fill history off, since replaying from genesis would read millions of blocks
 * @param fillsRetentionDays days of fill history retained (at 720 blocks per day; default 1460, ~4 years). 0 keeps
 *                           fills forever
 */
case class ZcConfig(enabled: Boolean, maxBoxes: Int, fillsFromHeight: Int = 0,
                    fillsRetentionDays: Int = ZcConfig.DefaultFillsRetentionDays)

object ZcConfig {

  final val MinBoxes = 100
  final val MaxBoxes = 200000
  final val DefaultFillsRetentionDays = 1460
  final val MaxFillsRetentionDays = 36500

  /** The first mainnet block holding a box under the pinned ZC contracts. */
  final val MainnetFirstBlock = 1918857

  /** Mirrors `sigmafi.zc` in application.conf; keep the two in step. */
  val Default: ZcConfig = ZcConfig(enabled = true, maxBoxes = 10000, fillsFromHeight = MainnetFirstBlock,
    fillsRetentionDays = DefaultFillsRetentionDays)

  def apply(config: Configuration): ZcConfig = {
    val c = ZcConfig(
      config.getOptional("sigmafi.zc.enabled")(ConfigLoader.booleanLoader).getOrElse(Default.enabled),
      config.getOptional("sigmafi.zc.maxBoxes")(ConfigLoader.intLoader).getOrElse(Default.maxBoxes),
      config.getOptional("sigmafi.zc.fillsFromHeight")(ConfigLoader.intLoader).getOrElse(Default.fillsFromHeight),
      config.getOptional("sigmafi.zc.fillsRetentionDays")(ConfigLoader.intLoader).getOrElse(Default.fillsRetentionDays))
    if (c.maxBoxes < MinBoxes || c.maxBoxes > MaxBoxes)
      Configs.fail("sigmafi.zc.maxBoxes", s"must be in $MinBoxes..$MaxBoxes")
    if (c.fillsFromHeight < 0) Configs.fail("sigmafi.zc.fillsFromHeight", "must be 0 (off) or a block height")
    if (c.fillsRetentionDays < 0 || c.fillsRetentionDays > MaxFillsRetentionDays)
      Configs.fail("sigmafi.zc.fillsRetentionDays", s"must be 0 (keep forever) or in 1..$MaxFillsRetentionDays")
    c
  }
}

/**
 * The `sigmafi.bonds` block: lender reserve selected on fill when the request leaves it out.
 *
 * @param batchingFeeNanoErg lender-funded reserve added above the order's collateral, refunded to the
 *                           lender on repayment or available to a liquidator. Fill requests may override it.
 */
case class SigmaFiBondsConfig(batchingFeeNanoErg: Long)

object SigmaFiBondsConfig {

  /** Mirrors `sigmafi.bonds` in application.conf; keep the two in step. */
  val Default: SigmaFiBondsConfig = SigmaFiBondsConfig(batchingFeeNanoErg = 50000000L)

  def apply(config: Configuration): SigmaFiBondsConfig =
    SigmaFiBondsConfig(config.getOptional("sigmafi.bonds.batchingFeeNanoErg")(ConfigLoader.longLoader)
      .getOrElse(Default.batchingFeeNanoErg))
}
