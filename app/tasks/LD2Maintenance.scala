package tasks

import akka.Done
import akka.actor.{Actor, ActorSystem, CoordinatedShutdown, Props}
import configs.{Contexts, LD2AuctionBuyerConfig, LD2ClientConfig, LD2FallbackExecutorConfig, LD2MaintenanceConfig}
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json.JsObject
import transactions.batching.lithosdex.{LD2AuctionBuyer, LD2FallbackExecutor}
import transactions.engine.PublicTxRetry
import transactions.engine.execution.LD2Execution

import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Background scheduler for LithosDex V2 maintenance, stranded-creation advancement,
 * public-fallback order execution, and mempool fee-auction buying.
 *
 * Every pass runs on the DEX worker dispatcher (never on Akka's default or mining dispatchers), and
 * becomes a zero-I/O no-op when no V2 deployment exists for the configured network:
 *   - Under `lithosdex-v2.client.enabled = true` (default):
 *     - Wallet-funded fee flushes run every `lithosdex-v2.maintenance.interval` (>= 1 minute) only
 *       when a positive `minPendingNanoErg` or `minPendingRawLit` threshold is configured.
 *     - Provision renewals (`refreshProvisions`, on by default), optional pool/vault renewals
 *       (`refresh`, off by default), and permissionless advancement of stranded
 *       `LD2_FullRangeCreate` boxes (`advanceCreations`, on by default) run on their schedules.
 *   - Under `lithosdex-v2.fallbackExecutor.enabled = true` (default): fills fallback-ready
 *     `LD2_Order` boxes in normal blocks via `LD2FallbackExecutor`.
 *   - Under `lithosdex-v2.auctionBuyer.enabled = true` (default): buys profitable `LD2_FeeAuction`
 *     boxes and resells through public ERG pools via `LD2AuctionBuyer`.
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

  private val log         = LoggerFactory.getLogger(getClass)
  private val clientCfg   = LD2ClientConfig(config)
  private val maintCfg    = LD2MaintenanceConfig(config)

  if (clientCfg.enabled) {
    val minPendingErg = maintCfg.minPendingNanoErg.filter(_ > 0L)
    val minPendingLit = maintCfg.minPendingRawLit.filter(_ > 0L)
    val maintenanceInterval = maintCfg.interval.filter(_ >= 1.minute)

    if (minPendingErg.nonEmpty || minPendingLit.nonEmpty) {
      maintenanceInterval.foreach { flushInterval =>
        schedulePass("flush", flushInterval)(dex.maintain(minPendingErg, minPendingLit, refresh = false))
      }
    }

    if (maintCfg.refreshInterval >= 1.minute) {
      if (maintCfg.refresh) {
        schedulePass("refresh", maintCfg.refreshInterval)(dex.maintain(None, None, refresh = true))
      }
      if (maintCfg.refreshProvisions) {
        schedulePass("refresh-provisions", maintCfg.refreshInterval)(dex.maintainProvisions())
      }
    }

    if (maintCfg.advanceCreations) {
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
    val worker = system.actorOf(Props(new LD2Maintenance.PublicWorker(operationName, period, () => attempt(dexWorker))))

    shutdown.addTask(CoordinatedShutdown.PhaseBeforeServiceUnbind, s"stop-lithosdex-v2-$operationName") { () =>
      system.stop(worker)
      Future.successful(Done)
    }
  }
}

private object LD2Maintenance {
  private case class Finished(result: Try[Int])

  /** One pass at a time per source. Collapse any number of new revisions into one follow-up. */
  final class PublicWorker(name: String, period: FiniteDuration, attempt: () => Int) extends Actor {
    import context.dispatcher
    private val log = LoggerFactory.getLogger(getClass)
    private val worker = context.system.dispatchers.lookup(Contexts.key(Contexts.Dex))
    private val timer = context.system.scheduler.scheduleWithFixedDelay(1.second, period, self, PublicTxRetry.Recheck)
    private var busy = false
    private var again = false

    override def preStart(): Unit = context.system.eventStream.subscribe(self, PublicTxRetry.Recheck.getClass)
    override def postStop(): Unit = {
      timer.cancel()
      context.system.eventStream.unsubscribe(self)
    }

    override def receive: Receive = {
      case PublicTxRetry.Recheck if busy => again = true
      case PublicTxRetry.Recheck =>
        busy = true
        Try(Future(attempt())(worker).onComplete(result => self ! Finished(result)))
          .failed.foreach(ex => self ! Finished(Failure(ex)))
      case Finished(result) =>
        busy = false
        result match {
          case Success(count) if count > 0 => log.info(s"LithosDex V2 $name broadcast $count transaction(s)")
          case Success(_) => ()
          case Failure(error) => log.warn(s"LithosDex V2 $name skipped: ${error.getMessage}")
        }
        if (again) { again = false; self ! PublicTxRetry.Recheck }
    }
  }
}
