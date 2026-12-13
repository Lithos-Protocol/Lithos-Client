package configs

import play.api.{ConfigLoader, Configuration}

import scala.concurrent.duration._

/**
 * Configuration for LithosDex V2 HTTP client routes and background V2 stats/maintenance gate
 * (`lithosdex-v2.client.*`).
 *
 * Enabled by default; does nothing until a V2 deployment exists for the configured network (via
 * `LD2Deployment` constants or `batching.arb.lithosdexV2.settlementNft`).
 */
final case class LD2ClientConfig(enabled: Boolean)

object LD2ClientConfig {
  final val Prefix = "lithosdex-v2.client"

  /** Mirrors `lithosdex-v2.client` in `conf/application.conf`; keep the two in step. */
  val Default: LD2ClientConfig = LD2ClientConfig(enabled = true)

  def apply(config: Configuration): LD2ClientConfig =
    LD2ClientConfig(
      enabled = config.getOptional(s"$Prefix.enabled")(ConfigLoader.booleanLoader).getOrElse(Default.enabled)
    )
}

/**
 * Configuration for scheduled LithosDex V2 maintenance passes (`lithosdex-v2.maintenance.*`).
 *
 * Wallet-funded hub flushes (`interval` with a positive pending threshold) and `refresh` stay off
 * by default because candidate `lithosdexV2Flush` flushes the hub fee-free in mined blocks.
 * `refreshProvisions` (spends 0.001 ERG to renew this wallet's own provisions aged > 788,400
 * blocks) and `advanceCreations` (zero wallet ERG; advances stranded pool creation stages) ship on
 * by default and do nothing without deployment IDs.
 */
final case class LD2MaintenanceConfig(interval: Option[FiniteDuration],
                                      minPendingNanoErg: Option[Long],
                                      minPendingRawLit: Option[Long],
                                      refresh: Boolean,
                                      refreshProvisions: Boolean,
                                      refreshInterval: FiniteDuration,
                                      advanceCreations: Boolean)

object LD2MaintenanceConfig {
  final val Prefix = "lithosdex-v2.maintenance"

  /** Mirrors `lithosdex-v2.maintenance` in `conf/application.conf`; keep the two in step. */
  val Default: LD2MaintenanceConfig = LD2MaintenanceConfig(
    interval = None,
    minPendingNanoErg = None,
    minPendingRawLit = None,
    refresh = false,
    refreshProvisions = true,
    refreshInterval = 24.hours,
    advanceCreations = true
  )

  def apply(config: Configuration): LD2MaintenanceConfig = {
    def path(key: String): String = s"$Prefix.$key"
    LD2MaintenanceConfig(
      interval = config.getOptional[FiniteDuration](path("interval")),
      minPendingNanoErg = config.getOptional(path("minPendingNanoErg"))(ConfigLoader.longLoader),
      minPendingRawLit = config.getOptional(path("minPendingRawLit"))(ConfigLoader.longLoader),
      refresh = config.getOptional(path("refresh"))(ConfigLoader.booleanLoader).getOrElse(Default.refresh),
      refreshProvisions = config.getOptional(path("refreshProvisions"))(ConfigLoader.booleanLoader).getOrElse(Default.refreshProvisions),
      refreshInterval = config.getOptional[FiniteDuration](path("refreshInterval")).getOrElse(Default.refreshInterval),
      advanceCreations = config.getOptional(path("advanceCreations"))(ConfigLoader.booleanLoader).getOrElse(Default.advanceCreations)
    )
  }
}

/**
 * Configuration for the LithosDex V2 mempool fee-auction buyer (`lithosdex-v2.auctionBuyer.*`).
 *
 * Buys one or more confirmed `LD2_FeeAuction` boxes of one token in a single broadcast transaction,
 * reselling through a public ERG pool (ErgoDEX, V1, or V2 public Op 0) whenever the signed
 * transaction clears both `minProfitNanoErg` and `minReturnPercent` of the ERG paid out.
 * Zero-capital at the default 0.001 ERG profit floor; does nothing without deployment IDs.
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
    enabled = true,
    interval = 10.seconds,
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
 * Zero-capital at the default 0.001 ERG revenue floor; does nothing without deployment IDs.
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
    enabled = true,
    interval = 10.seconds,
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
