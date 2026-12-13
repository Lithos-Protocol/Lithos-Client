package transactions.engine

import node.{NodeApi, NodeError}
import node.model.NodeBox
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{never, times, verify, when}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import state.synchronization.CompleteMempool.{Observation, Snapshot}
import support.ChainFixtures
import transactions.engine.PublicTxRetry._
import transactions.engine.wallet.EngineWalletMessages.EngineHold

import scala.concurrent.duration._
import scala.util.{Failure, Success}

class PublicTxRetrySpec extends AnyFlatSpec with Matchers with MockitoSugar {
  private val anchor = "11" * 32
  private val replacement = "22" * 32
  private val order = Watch("order", "signed-order", Set("fund"), Set.empty, Set("placed"),
    Set("reservation"), Window(until = 103))
  private val fill = Watch("fill", "signed-fill", Set("placed", "pool"), Set("gate"), Set("paid"),
    Set.empty, Window(101, 102))
  private val held = Vector(EngineHold("swap", "reservation", order.id, order.inputs, order.inputs,
    sendFinished = true, accepted = false, publicSpend = true))
  private def view(ids: Set[String] = Set.empty, spent: Set[String] = Set.empty,
                   parent: String = anchor) =
    Observation(1L, Some(Snapshot(parent, ids, spent, System.nanoTime())), None)
  private def info(parent: String, height: Int = 100) =
    Success(ChainFixtures.infoAt(height).copy(bestFullHeaderId = Some(parent)))

  private def node(entries: Seq[Watch] = Seq(order, fill)): NodeApi = {
    val api = mock[NodeApi]
    when(api.info()).thenReturn(info(anchor))
    entries.foreach { e =>
      val ids = (e.inputs ++ e.data).toVector.sorted
      when(api.boxesWithPoolByIds(ids)).thenReturn(Success(ids.map(id => NodeBox(id, "", 1000000L, 0, 1, "tree"))))
      when(api.checkTransaction(e.json)).thenReturn(Success(e.id))
      when(api.sendTransaction(e.json)).thenReturn(Success(e.id))
    }
    api
  }

  "Local retries" should "recover an evicted parent first, skip a cached candidate, and restore a missing suffix" in {
    Interval shouldBe 10.seconds
    val api = node()
    val start = System.nanoTime()
    val sent = retry(Vector(fill, order), view(), held, api, () => true, start)
    val calls = org.mockito.Mockito.inOrder(api)
    calls.verify(api).sendTransaction(order.json)
    calls.verify(api).sendTransaction(fill.json)
    retry(sent, view(Set(order.id, fill.id)), held, api, () => true, start + 10.seconds.toNanos)
    retry(sent, view(Set(order.id)), held, api, () => true, start + 9.seconds.toNanos)
    verify(api, times(1)).checkTransaction(fill.json)
    retry(sent, view(Set(order.id)), held, api, () => true, start + 10.seconds.toNanos)
    verify(api, times(1)).sendTransaction(order.json)
    verify(api, times(2)).sendTransaction(fill.json)
  }

  it should "keep an ambiguous parent's children private and retry only while the original inputs are pinned" in {
    val api = node()
    when(api.sendTransaction(order.json)).thenReturn(Failure(new RuntimeException("lost reply")))
    retry(Vector(order, fill), view(), held, api, () => true)
    verify(api, never()).checkTransaction(fill.json)
    retry(Vector(order), view(), Vector.empty, api, () => true) shouldBe empty
    retry(Vector(order), view(), held.map(_.copy(txId = "cancel")), api, () => true) shouldBe empty
    retry(Vector(order), view(), held, api, () => true, stillOwned = _ => false)
    verify(api, times(1)).sendTransaction(order.json)
  }

  it should "stop on stale, partial, spent or expired state and a tip change after preflight" in {
    val api = node()
    intercept[IllegalArgumentException] {
      retry(Vector(fill), view().copy(failure = Some("incomplete")), held, api, () => true)
    }
    intercept[IllegalArgumentException] {
      retry(Vector(fill), view(parent = replacement), held, api, () => true)
    }
    retry(Vector(fill), view(spent = Set("pool")), held, api, () => true)
    retry(Vector(fill), view(), held, api, () => false)
    when(api.info()).thenReturn(info(anchor, 99), info(anchor, 101), info(anchor), info(replacement))
    retry(Vector(fill), view(), held, api, () => true)
    retry(Vector(fill), view(), held, api, () => true)
    verify(api, never()).checkTransaction(anyString())
    retry(Vector(fill), view(), held, api, () => true)
    verify(api).checkTransaction(fill.json)
    verify(api, never()).sendTransaction(anyString())
  }

  it should "allow a still-confirmed queue data input when its pending activation is not yet mined" in {
    val api = node()
    val inputs = fill.inputs.toVector.sorted
    when(api.boxesWithPoolByIds(inputs)).thenReturn(Success(inputs.map(id => NodeBox(id, "", 1000000L, 0, 1, "tree"))))
    retry(Vector(fill), view(spent = Set("gate")), held, api, () => true)
    verify(api).checkTransaction(fill.json)
    verify(api).sendTransaction(fill.json)
  }

  it should "defer a confirmed conflict, then recheck immediately on a same-height rollback" in {
    val api = node()
    val ids = (fill.inputs ++ fill.data).toVector.sorted
    when(api.boxesWithPoolByIds(ids)).thenReturn(Success(Seq.empty[NodeBox]))
    val deferred = retry(Vector(fill), view(), held, api, () => true)
    retry(deferred, view(), held, api, () => true)
    verify(api, times(1)).boxesWithPoolByIds(ids)
    verify(api, never()).checkTransaction(anyString())
    val recovered = node()
    when(recovered.info()).thenReturn(info(replacement))
    retry(deferred, view(parent = replacement), held, recovered, () => true)
    verify(recovered).sendTransaction(fill.json)
  }

  it should "back off invalid scripts, bound each pass and retire old or exhausted entries" in {
    val entries = Vector.tabulate(12)(i => fill.copy(id = i.toString, json = s"tx$i", inputs = Set(s"pool$i")))
    val api = node(entries)
    when(api.checkTransaction(entries.head.json)).thenReturn(Failure(NodeError.Rejected("Script reduced to false")))
    val now = System.nanoTime()
    val next = retry(entries, view(), held, api, () => true, now)
    next.count(_.attempts == 1) shouldBe 8
    retry(next, view(), held, api, () => true, now + 10.seconds.toNanos)
    verify(api, times(1)).checkTransaction(entries.head.json)
    verify(api, never()).sendTransaction(entries.head.json)
    retry(Vector(fill.copy(attempts = 24)), view(), held, api, () => true) shouldBe empty
    retry(entries, view(), held, api, () => true, now + 31.minutes.toNanos) shouldBe empty
  }
}
