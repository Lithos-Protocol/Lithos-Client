package configs

import play.api.{ConfigLoader, Configuration}

import scala.concurrent.duration._

/**
 * Configuration for the LithosDex V2 mempool fee-auction buyer (`lithosdex-v2.auctionBuyer.*`).
 *
 * Buys one or more confirmed `LD2_FeeAuction` boxes of one token in a single broadcast transaction,
 * reselling through a public ERG pool (ErgoDEX, V1, or V2 public Op 0) whenever the signed
 * transaction clears both `minProfitNanoErg` and `minReturnPercent` of the ERG paid out.
 */
final case class LD2AuctionBuyerConfig(enabled: Boolean,
                                       interval: FiniteDuration,
                                       minProfitNanoErg: Long,
                                       minReturnPercent: Int,
                                       maxErgIn: Long,
                                       maxAuctionsPerTx: Int,
                                       maxPerPass: Int)

object LD2AuctionBuyerConfig {
  final val Prefix = "lithosdex-v2.auctionBuyer"

  /** Mirrors `lithosdex-v2.auctionBuyer` in `conf/application.conf`; keep the two in step. */
  val Default: LD2AuctionBuyerConfig = LD2AuctionBuyerConfig(
    enabled = false,
    interval = 30.seconds,
    minProfitNanoErg = 1000000L,
    minReturnPercent = 2,
    maxErgIn = 100000000000L,
    maxAuctionsPerTx = 8,
    maxPerPass = 4
  )

  def apply(config: Configuration): LD2AuctionBuyerConfig = {
    def path(key: String): String = s"$Prefix.$key"
    LD2AuctionBuyerConfig(
      enabled = config.getOptional(path("enabled"))(ConfigLoader.booleanLoader).getOrElse(Default.enabled),
      interval = config.getOptional[FiniteDuration](path("interval")).getOrElse(Default.interval),
      minProfitNanoErg = config.getOptional(path("minProfitNanoErg"))(ConfigLoader.longLoader).getOrElse(Default.minProfitNanoErg),
      minReturnPercent = config.getOptional(path("minReturnPercent"))(ConfigLoader.intLoader).getOrElse(Default.minReturnPercent),
      maxErgIn = config.getOptional(path("maxErgIn"))(ConfigLoader.longLoader).getOrElse(Default.maxErgIn),
      maxAuctionsPerTx = config.getOptional(path("maxAuctionsPerTx"))(ConfigLoader.intLoader).getOrElse(Default.maxAuctionsPerTx),
      maxPerPass = config.getOptional(path("maxPerPass"))(ConfigLoader.intLoader).getOrElse(Default.maxPerPass)
    )
  }
}

/**
 * Configuration for the LithosDex V2 public-fallback order executor (`lithosdex-v2.fallbackExecutor.*`).
 *
 * Scans live `LD2_Order` boxes past their `fallbackHeight` (including order-backed public swaps)
 * and fills them via mode 3 (`LD2Orders.publicFallbackRouted`) in normal blocks, rebuilding
 * automatically when pool state moves or a Lithos block evicts an earlier broadcast.
 */
final case class LD2FallbackExecutorConfig(enabled: Boolean,
                                           interval: FiniteDuration,
                                           minRevenueNanoErg: Long,
                                           maxPerPass: Int,
                                           skipTtlMs: Long,
                                           maxSkipped: Int)

object LD2FallbackExecutorConfig {
  final val Prefix = "lithosdex-v2.fallbackExecutor"

  /** Mirrors `lithosdex-v2.fallbackExecutor` in `conf/application.conf`; keep the two in step. */
  val Default: LD2FallbackExecutorConfig = LD2FallbackExecutorConfig(
    enabled = false,
    interval = 15.seconds,
    minRevenueNanoErg = 1000000L,
    maxPerPass = 4,
    skipTtlMs = 120000L,
    maxSkipped = 512
  )

  def apply(config: Configuration): LD2FallbackExecutorConfig = {
    def path(key: String): String = s"$Prefix.$key"
    LD2FallbackExecutorConfig(
      enabled = config.getOptional(path("enabled"))(ConfigLoader.booleanLoader).getOrElse(Default.enabled),
      interval = config.getOptional[FiniteDuration](path("interval")).getOrElse(Default.interval),
      minRevenueNanoErg = config.getOptional(path("minRevenueNanoErg"))(ConfigLoader.longLoader).getOrElse(Default.minRevenueNanoErg),
      maxPerPass = config.getOptional(path("maxPerPass"))(ConfigLoader.intLoader).getOrElse(Default.maxPerPass),
      skipTtlMs = config.getOptional(path("skipTtlMs"))(ConfigLoader.longLoader).getOrElse(Default.skipTtlMs),
      maxSkipped = config.getOptional(path("maxSkipped"))(ConfigLoader.intLoader).getOrElse(Default.maxSkipped)
    )
  }
}
