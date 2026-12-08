package tasks

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import configs.{Contexts, LD2AuctionBuyerConfig, LD2FallbackExecutorConfig}
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json.JsObject
import transactions.batching.lithosdex.{LD2AuctionBuyer, LD2FallbackExecutor}
import transactions.engine.execution.LD2Execution

import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Opt-in background scheduler for LithosDex V2 maintenance, stranded-creation advancement,
 * public-fallback order execution, and mempool fee-auction buying.
 *
 * Every pass runs on the DEX worker dispatcher (never on Akka's default or mining dispatchers):
 *   - Under `lithosdex-v2.client.enabled = true`:
 *     - Fee flushes run every `lithosdex-v2.maintenance.interval` (>= 1 minute) whenever a positive
 *       `minPendingNanoErg` or `minPendingRawLit` threshold is configured.
 *     - Pool rent renewals, provision renewals, and optional permissionless advancement of stranded
 *       `LD2_FullRangeCreate` boxes run on `maintenance.refreshInterval` / `maintenance.interval`.
 *   - Under `lithosdex-v2.fallbackExecutor.enabled = true`: fills fallback-ready `LD2_Order` boxes
 *     in normal blocks via `LD2FallbackExecutor`.
 *   - Under `lithosdex-v2.auctionBuyer.enabled = true`: buys profitable `LD2_FeeAuction` boxes and
 *     resells through public ERG pools via `LD2AuctionBuyer`.
 */
@Singleton
class LD2Maintenance(system: ActorSystem,
                     shutdown: CoordinatedShutdown,
                     config: Configuration,
                     dex: LD2Execution,
                     fallbackExecutor: Option[LD2FallbackExecutor] = None,
                     auctionBuyer: Option[LD2AuctionBuyer] = None) {

  @Inject()
  def this(system: ActorSystem,
           shutdown: CoordinatedShutdown,
           config: Configuration,
           dex: LD2Execution,
           fallbackExecutor: LD2FallbackExecutor,
           auctionBuyer: LD2AuctionBuyer) =
    this(system, shutdown, config, dex, Some(fallbackExecutor), Some(auctionBuyer))

  private val log          = LoggerFactory.getLogger(getClass)
  private val configPrefix = "lithosdex-v2.maintenance."

  if (config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
    val minPendingErg = config.getOptional[Long](configPrefix + "minPendingNanoErg").filter(_ > 0L)
    val minPendingLit = config.getOptional[Long](configPrefix + "minPendingRawLit").filter(_ > 0L)
    val maintenanceInterval = config.getOptional[FiniteDuration](configPrefix + "interval").filter(_ >= 1.minute)

    if (minPendingErg.nonEmpty || minPendingLit.nonEmpty) {
      maintenanceInterval.foreach { flushInterval =>
        schedulePass("flush", flushInterval)(dex.maintain(minPendingErg, minPendingLit, refresh = false))
      }
    }

    val refreshInterval = config.getOptional[FiniteDuration](configPrefix + "refreshInterval").getOrElse(1.day)
    if (refreshInterval >= 1.minute) {
      if (config.getOptional[Boolean](configPrefix + "refresh").contains(true)) {
        schedulePass("refresh", refreshInterval)(dex.maintain(None, None, refresh = true))
      }
      if (config.getOptional[Boolean](configPrefix + "refreshProvisions").contains(true)) {
        schedulePass("refresh-provisions", refreshInterval)(dex.maintainProvisions())
      }
    }

    if (config.getOptional[Boolean](configPrefix + "advanceCreations").contains(true)) {
      val creationPeriod = maintenanceInterval.getOrElse(5.minutes)
      schedulePass("advance-creations", creationPeriod)(dex.advanceCreations())
    }
  }

  val fallbackCfg = LD2FallbackExecutorConfig(config)
  if (fallbackCfg.enabled && fallbackCfg.interval >= 5.seconds) {
    fallbackExecutor.foreach { executor =>
      scheduleWorker("fallback-executor", fallbackCfg.interval)(ec => executor.runPass()(ec))
    }
  }

  val auctionCfg = LD2AuctionBuyerConfig(config)
  if (auctionCfg.enabled && auctionCfg.interval >= 5.seconds) {
    auctionBuyer.foreach { buyer =>
      scheduleWorker("auction-buyer", auctionCfg.interval)(ec => buyer.runPass()(ec))
    }
  }

  /** Register a fixed-delay DEX worker pass and hook its cancellation into coordinated shutdown. */
  private def schedulePass(operationName: String, period: FiniteDuration)(attempt: => Option[JsObject]): Unit = {
    val dexWorker = system.dispatchers.lookup(Contexts.key(Contexts.Dex))
    val scheduledTask = system.scheduler.scheduleWithFixedDelay(period, period)(new Runnable {
      override def run(): Unit = Try(attempt) match {
        case Success(Some(outcomeJson)) => log.info(s"LithosDex V2 $operationName outcome $outcomeJson")
        case Success(None)              => ()
        case Failure(error)             => log.warn(s"LithosDex V2 $operationName skipped: ${error.getMessage}")
      }
    })(dexWorker)

    shutdown.addTask(CoordinatedShutdown.PhaseBeforeServiceUnbind, s"stop-lithosdex-v2-$operationName") { () =>
      scheduledTask.cancel()
      Future.successful(Done)
    }
  }

  private def scheduleWorker(operationName: String, period: FiniteDuration)(attempt: scala.concurrent.ExecutionContext => Int): Unit = {
    val dexWorker = system.dispatchers.lookup(Contexts.key(Contexts.Dex))
    val scheduledTask = system.scheduler.scheduleWithFixedDelay(period, period)(new Runnable {
      override def run(): Unit = Try(attempt(dexWorker)) match {
        case Success(count) if count > 0 => log.info(s"LithosDex V2 $operationName broadcast $count transaction(s)")
        case Success(_)                  => ()
        case Failure(error)              => log.warn(s"LithosDex V2 $operationName skipped: ${error.getMessage}")
      }
    })(dexWorker)

    shutdown.addTask(CoordinatedShutdown.PhaseBeforeServiceUnbind, s"stop-lithosdex-v2-$operationName") { () =>
      scheduledTask.cancel()
      Future.successful(Done)
    }
  }
}
