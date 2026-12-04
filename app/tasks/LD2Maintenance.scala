package tasks

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import configs.Contexts
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json.JsObject
import transactions.engine.execution.LD2Execution

import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Opt-in background scheduler for LithosDex V2 wallet-funded maintenance passes.
 *
 * Runs at most one maintenance transaction per pass on the DEX worker dispatcher (never on Akka's
 * default or mining dispatchers) when `lithosdex-v2.client.enabled = true`:
 *   - Fee flushes run every `lithosdex-v2.maintenance.interval` (>= 1 minute) whenever a positive
 *     `minPendingNanoErg` or `minPendingRawLit` threshold is configured.
 *   - Pool rent renewals run on an independent `lithosdex-v2.maintenance.refreshInterval`
 *     (default 24 hours, >= 1 minute) when `lithosdex-v2.maintenance.refresh = true`.
 *   - Wallet-owned provision renewals use the same interval when `maintenance.refreshProvisions = true`.
 */
@Singleton
class LD2Maintenance @Inject()(system: ActorSystem,
                               shutdown: CoordinatedShutdown,
                               config: Configuration,
                               dex: LD2Execution) {

  private val log          = LoggerFactory.getLogger(getClass)
  private val configPrefix = "lithosdex-v2.maintenance."

  if (config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
    val minPendingErg = config.getOptional[Long](configPrefix + "minPendingNanoErg").filter(_ > 0L)
    val minPendingLit = config.getOptional[Long](configPrefix + "minPendingRawLit").filter(_ > 0L)

    if (minPendingErg.nonEmpty || minPendingLit.nonEmpty) {
      config.getOptional[FiniteDuration](configPrefix + "interval")
        .filter(_ >= 1.minute)
        .foreach { flushInterval =>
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
}
