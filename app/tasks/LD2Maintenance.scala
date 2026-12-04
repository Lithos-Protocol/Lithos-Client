package tasks

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import configs.Contexts
import org.slf4j.LoggerFactory
import play.api.Configuration
import transactions.engine.execution.LD2Execution
import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/** One bounded maintenance pass per interval on the DEX worker. */
@Singleton
class LD2Maintenance @Inject()(system: ActorSystem, shutdown: CoordinatedShutdown,
                               config: Configuration, dex: LD2Execution) {
  private val log = LoggerFactory.getLogger(getClass)
  private val prefix = "lithosdex-v2.maintenance."

  if (config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
    val x = config.getOptional[Long](prefix + "minPendingNanoErg").filter(_ > 0L)
    val y = config.getOptional[Long](prefix + "minPendingRawLit").filter(_ > 0L)
    val refresh = config.getOptional[Boolean](prefix + "refresh").contains(true)
    for (period <- config.getOptional[FiniteDuration](prefix + "interval").filter(_ >= 1.minute)
         if x.nonEmpty || y.nonEmpty || refresh) {
      val worker = system.dispatchers.lookup(Contexts.key(Contexts.Dex))
      val task = system.scheduler.scheduleWithFixedDelay(period, period)(new Runnable {
        override def run(): Unit = Try(dex.maintain(x, y, refresh)) match {
          case Success(Some(result)) =>
            log.info(s"LithosDex V2 maintenance outcome $result")
          case Success(None) => ()
          case Failure(error) => log.warn(s"LithosDex V2 maintenance skipped: ${error.getMessage}")
        }
      })(worker)
      shutdown.addTask(CoordinatedShutdown.PhaseBeforeServiceUnbind, "stop-lithosdex-v2-maintenance") { () =>
        task.cancel()
        Future.successful(Done)
      }
    }
  }
}
