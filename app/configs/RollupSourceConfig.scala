package configs

import play.api.{ConfigLoader, Configuration}

/**
 * Settings of the rollup candidate source and payout execution beyond the per-source block budget.
 *
 * @param maxAncestorTxs              unconfirmed transactions one rollup spend may carry into the block ahead of
 *                                    itself: the chain behind that rollup's mempool tip, often other miners'
 *                                    submissions. Work needing more is left out of the block until they confirm;
 *                                    its funded copy still goes to the mempool.
 * @param payoutBroadcastAfterBlocks  blocks after a rollup enters PAYOUT during which payouts are withheld
 *                                    from mempool broadcast and offered fee-less in Lithos candidate blocks.
 *                                    0 disables withholding.
 * @param payoutBroadcastJitterBlocks deterministic spread (`0 until N` blocks, derived from rollup id and
 *                                    local miner hash) added to `payoutBroadcastAfterBlocks` so miners do not
 *                                    all broadcast on the same block. 0 or 1 disables jitter.
 * @param payoutMaxBatchSize          maximum number of miners paid in a single batched payout transaction.
 */
case class RollupSourceConfig(maxAncestorTxs: Int,
                              payoutBroadcastAfterBlocks: Int = RollupSourceConfig.DefaultPayoutBroadcastAfterBlocks,
                              payoutBroadcastJitterBlocks: Int = RollupSourceConfig.DefaultPayoutBroadcastJitterBlocks,
                              payoutMaxBatchSize: Int = RollupSourceConfig.DefaultPayoutMaxBatchSize)

object RollupSourceConfig {

  final val DefaultMaxAncestorTxs: Int = 4
  final val DefaultPayoutBroadcastAfterBlocks: Int = 32
  final val DefaultPayoutBroadcastJitterBlocks: Int = 8
  final val DefaultPayoutMaxBatchSize: Int = 128

  /** Mirrors the `stratum.candidate.sources.rollups` block in `application.conf`; keep them in step. */
  val Default: RollupSourceConfig = RollupSourceConfig(
    maxAncestorTxs = DefaultMaxAncestorTxs,
    payoutBroadcastAfterBlocks = DefaultPayoutBroadcastAfterBlocks,
    payoutBroadcastJitterBlocks = DefaultPayoutBroadcastJitterBlocks,
    payoutMaxBatchSize = DefaultPayoutMaxBatchSize)

  def apply(config: Configuration): RollupSourceConfig =
    RollupSourceConfig(
      maxAncestorTxs = config.getOptional("stratum.candidate.sources.rollups.maxAncestorTxs")(ConfigLoader.intLoader)
        .getOrElse(Default.maxAncestorTxs),
      payoutBroadcastAfterBlocks = config
        .getOptional("stratum.candidate.sources.rollups.payoutBroadcastAfterBlocks")(ConfigLoader.intLoader)
        .getOrElse(Default.payoutBroadcastAfterBlocks),
      payoutBroadcastJitterBlocks = config
        .getOptional("stratum.candidate.sources.rollups.payoutBroadcastJitterBlocks")(ConfigLoader.intLoader)
        .getOrElse(Default.payoutBroadcastJitterBlocks),
      payoutMaxBatchSize = config
        .getOptional("stratum.candidate.sources.rollups.payoutMaxBatchSize")(ConfigLoader.intLoader)
        .getOrElse(Default.payoutMaxBatchSize))
}
