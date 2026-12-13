package transactions.engine

import akka.actor.{Actor, ActorRef, Cancellable, Props}
import akka.pattern.ask
import akka.util.Timeout
import configs.Contexts
import node.NodeApi
import org.slf4j.LoggerFactory
import state.synchronization.CompleteMempool
import transactions.engine.wallet.EngineWalletMessages._

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{Await, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/**
 * Only explicit public sends enter this queue. A candidate revision is a wake-up, never a
 * source of transaction bytes. Autonomous zero-capital executors instead reprice from their
 * confirmed inventory. An evicted wallet send may reuse only its original signed body.
 */
object PublicTxRetry {
  val Interval: FiniteDuration = 10.seconds

  /** Notifications carry no templates, transactions or signing material. */
  case object CandidateBuilt
  case object Recheck

  /** Half-open next-block window. Placement transactions need an explicit upper bound too:
   * unlike a fill, funding an expired order can still pass script verification. */
  final case class Window(from: Long = 0L, until: Long = Long.MaxValue) {
    def allows(height: Long): Boolean = from <= height && height < until
  }

  private[engine] final case class Watch(id: String, json: String, inputs: Set[String], data: Set[String],
                                         outputs: Set[String], reservations: Set[String], window: Window,
                                         firstSeen: Long = System.nanoTime(), due: Long = 0L,
                                         attempts: Int = 0, failedAt: Option[String] = None)
  private[engine] final val MaxTracked = 128
  private[engine] final val MaxChars = 2 * 1024 * 1024
  private final val MaxChecks = 8
  private final val MaxAttempts = 24
  private final val Lifetime = 30.minutes
  private final val Delay = 500.millis
  private case object Timer
  private case object AfterBuild
  private case class Completed(result: Try[Vector[Watch]])

  def props(owner: ActorRef, api: NodeApi): Props = Props(new PublicTxRetry(owner, api))

  /** An outstanding send can own a purchase even if its transaction vanished locally. */
  def heldInputs(owner: ActorRef): Set[String] =
    holds(owner).iterator.flatMap(_.signedInputIds).toSet

  private def holds(owner: ActorRef): Vector[EngineHold] = {
    implicit val timeout: Timeout = Timeout(5.seconds)
    Await.result((owner ? GetEngineHolds).mapTo[EngineHolds], timeout.duration).holds
  }

  /**
   * Inspect only absent transactions. A recheck of a missing parent must succeed before a
   * child is considered. A failed/ambiguous parent defers its entire suffix. Node preflight
   * also checks the current UTXOs and data inputs, height, scripts and proofs. No key access.
   */
  private[engine] def retry(entries: Vector[Watch], observed: CompleteMempool.Observation,
                            held: Vector[EngineHold], api: NodeApi, alive: () => Boolean,
                            now: Long = System.nanoTime(),
                            stillOwned: Watch => Boolean = _ => true): Vector[Watch] = {
    require(observed.fresh, "stale public retry observation")
    val snapshot = observed.snapshot.get
    val info = api.info().get
    require(info.bestFullHeaderId.contains(snapshot.anchor), "public retry parent changed")
    val height = info.fullHeight.get.toLong + 1L
    val remaining = entries.filter { e =>
      now - e.firstSeen < Lifetime.toNanos && e.attempts < MaxAttempts && owns(e, held)
    }
    val missing = remaining.filterNot(e => snapshot.ids(e.id))
    val parents = missing.iterator.flatMap(e => e.outputs.iterator.map(_ -> e.id)).toMap
    var accepted = Set.empty[String]
    var taken = snapshot.spent
    var checked = 0
    val deadline = Deadline.now + 8.seconds
    val updates = scala.collection.mutable.Map.empty[String, Watch]
    val log = LoggerFactory.getLogger("PublicTxRetry")
    var waiting = missing.sortBy(e => (e.due, e.firstSeen))
    var progress = true
    while (progress && waiting.nonEmpty && checked < MaxChecks && deadline.hasTimeLeft()) {
      progress = false
      val (ready, later) = waiting.partition(e =>
        (e.inputs ++ e.data).forall(id => parents.get(id).forall(accepted)))
      waiting = later
      ready.foreach { e =>
        val changed = e.failedAt.exists(_ != snapshot.anchor)
        if (checked < MaxChecks && deadline.hasTimeLeft() && observed.fresh && alive() &&
            e.window.allows(height) && (e.due == 0L || now - e.due >= 0L || changed) &&
            !e.inputs.exists(taken)) {
          checked += 1
          val attempts = e.attempts + 1
          try {
            // A pending spend of a confirmed data input (e.g. activation of a queued
            // lender) does not consume it on chain. Let node preflight validate those
            // references against its state. Require every spending input in the UTXO view.
            val required = e.inputs ++ (e.data -- taken)
            val available = api.boxesWithPoolByIds(required.toVector.sorted).get.iterator.map(_.boxId).toSet
            require(required.subsetOf(available), "input or data input no longer available")
            val valid = api.checkTransaction(e.json).get.replace("\"", "") == e.id
            require(valid && stillOwned(e), "transaction invalid or reservation superseded")
            require(observed.fresh && alive() && deadline.hasTimeLeft() &&
              CompleteMempool.anchor(api) == snapshot.anchor, "preflight or parent changed")
            taken ++= e.inputs
            val response = api.sendTransaction(e.json)
            val ok = response.toOption.exists(_.replace("\"", "") == e.id)
            if (ok) {
              accepted += e.id
              progress = true
            }
            log.info(s"Local public retry ${e.id} at $height attempt=$attempts accepted=$ok")
            val rejected = response.failed.toOption.exists(_.isInstanceOf[node.NodeError.Rejected])
            updates(e.id) = e.copy(attempts = attempts,
              due = now + (if (rejected) 120.seconds else Interval).toNanos,
              failedAt = if (rejected) Some(snapshot.anchor) else None)
          } catch {
            case NonFatal(ex) =>
              // Do not infer a confirmed conflict from a missing index entry or a transport failure.
              log.debug(s"Public retry ${e.id} deferred at $height: ${ex.getMessage}")
              updates(e.id) = e.copy(attempts = attempts, due = now + 120.seconds.toNanos,
                failedAt = Some(snapshot.anchor))
          }
        }
      }
    }
    remaining.map { e =>
      if (snapshot.ids(e.id) && e.failedAt.nonEmpty) e.copy(failedAt = None, due = 0L)
      else updates.getOrElse(e.id, e)
    }
  }

  private def owns(e: Watch, held: Vector[EngineHold]): Boolean =
    e.reservations.isEmpty || e.reservations.subsetOf(held.iterator.filter(h =>
      h.sendFinished && h.txId == e.id && h.signedInputIds == e.inputs).map(_.reservationId).toSet)
}

/** Coalesces candidate notifications and timer ticks. No node work on either actor mailbox. */
private final class PublicTxRetry(owner: ActorRef, api: NodeApi) extends Actor {
  import PublicTxRetry._
  import context.dispatcher

  private val log = LoggerFactory.getLogger(getClass)
  private lazy val worker = context.system.dispatchers.lookup(Contexts.key(Contexts.Dex))
  private val alive = new AtomicBoolean(true)
  private val timer = context.system.scheduler.scheduleWithFixedDelay(Interval, Interval, self, Timer)
  private var wake: Option[Cancellable] = None
  private var queue = Vector.empty[Watch]
  private var running = Set.empty[String]
  private var pending = false

  override def preStart(): Unit = context.system.eventStream.subscribe(self, CandidateBuilt.getClass)
  override def postStop(): Unit = {
    alive.set(false)
    timer.cancel()
    wake.foreach(_.cancel())
    context.system.eventStream.unsubscribe(self)
  }

  override def receive: Receive = {
    case e: Watch =>
      if (!queue.exists(_.id == e.id)) {
        if (queue.size < MaxTracked && e.json.length <= MaxChars - queue.map(_.json.length).sum) queue :+= e
        else log.warn(s"Public retry capacity reached for ${e.id}, retaining normal wallet reconciliation")
      }
    case CandidateBuilt =>
      if (wake.isEmpty) wake = Some(context.system.scheduler.scheduleOnce(Delay, self, AfterBuild))
    case AfterBuild =>
      wake = None
      context.system.eventStream.publish(Recheck)
      start()
    case Timer => start()
    case Completed(result) =>
      result match {
        case Success(next) => queue = next ++ queue.filterNot(e => running(e.id))
        case Failure(ex) => log.warn(s"Public retry check deferred: ${ex.getMessage}")
      }
      running = Set.empty
      if (pending) { pending = false; start() }
  }

  private def start(): Unit = if (running.nonEmpty) pending = true else if (queue.nonEmpty) {
    val batch = queue
    running = batch.iterator.map(_.id).toSet
    Try(Future {
      val observation = CompleteMempool.observe(owner, api, 40.seconds, "public retry")
      retry(batch, observation, holds(owner), api, () => alive.get(),
        stillOwned = e => e.reservations.isEmpty || owns(e, holds(owner)))
    }(worker).onComplete(result => self ! Completed(result))).failed.foreach(ex => self ! Completed(Failure(ex)))
  }
}
