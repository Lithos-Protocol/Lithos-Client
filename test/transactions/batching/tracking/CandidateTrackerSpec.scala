package transactions.batching.tracking

import node.model._
import org.ergoplatform.appkit.ErgoValue
import org.mockito.Mockito.when
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import transactions.batching.lithosdex.LD2CandidateReads

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.Success

class CandidateTrackerSpec extends AnyFlatSpec with Matchers {
  import CandidateTracker._
  import TrackerFixtures.{plain, tx}

  private val rules = new CoreRules("em", "cfg", "coll", "q", "guard", "live", "gate")
  private def box(id: String, tree: String, token: String, regs: Long*): NodeBox =
    plain(id).copy(ergoTree = tree, assets = Seq(NodeAsset(token, 1L)),
      additionalRegisters = NodeRegisters.fromOrdered(regs.map(n => ErgoValue.of(n).toHex)))
  private def queue(i: Int): NodeBox = box("q" + i, "gate", "q", 0, 0, 0, i)
  private def emission(head: Int, tail: Int): NodeBox = box("e" + head, "guard", "em", 0, 0, head, tail)
  private val config = box("config", "config", "cfg", 1, 2, 3, 4)
  private def live(id: String) = box(id, "live", "coll", 1, 2, 3, 4, 5)
  private def indexed(b: NodeBox) = IndexedBox(b, "", 5, 0)
  private def chain(boxes: Seq[NodeBox]): ScriptedChain = {
    val c = new ScriptedChain
    c.extend(1, 11)
    c.indexed = 10
    c.scans(boxes.map(indexed): _*)
    c
  }

  "Protocol tracking" should "advance an outdated index, retain the last successor and undo same-height replacements" in {
    val c = chain(Seq(emission(0, 12), config, live("old")) ++ (0 until 12).reverse.map(queue))
    val proof = box("proof", "gate", "coll", 1)
    c.block(11, tx("a", Seq("old", "e0", "q0"), Seq(proof, emission(1, 12), live("new"))),
      tx("b", Seq("e1", "q1"), Seq(emission(2, 12))))
    (10 to 11).foreach(i => when(c.api.boxById("q" + i)).thenReturn(Success(Some(queue(i)))))
    val v = advance(c.api, rules, None, 11 -> c.header(11).id)
    v.value.emission.boxId shouldBe "e2"
    v.value.collateral.keySet shouldBe Set("new")
    v.value.collateral("new").inclusionHeight shouldBe 11
    v.value.proofs.keySet shouldBe Set("proof")
    v.value.positions.size shouldBe 10
    v.value.window.map(_.boxId) shouldBe (2 until 12).map("q" + _)
    c.scansFailing = true
    c.extend(11, 11, 1)
    val fork = advance(c.api, rules, Some(v), 11 -> c.header(11).id)
    fork.value.collateral.keySet shouldBe Set("old")
    fork.value.proofs shouldBe empty
    fork.value.window.map(_.boxId) shouldBe (0 until 10).map("q" + _)
    fork.value.emission.boxId shouldBe "e0"
  }

  it should "bound retained positions, reject dust and update a recreated queue box by position" in {
    val c = chain(Seq(config, emission(0, MaxPositions + 20)) ++ (0 until MaxPositions + 20).map(queue))
    val s = rules.seed(c.api)
    s.positions.size shouldBe MaxPositions
    s.queue.size shouldBe Window
    val replaced = queue(4).copy(boxId = "again")
    val dust = (1 to 2000).map(i => queue(3).copy(boxId = "junk" + i, assets = Nil))
    val next = rules.step(s, 11, Seq(tx("replace", Seq("q4"), dust :+ replaced)))
    next.positions(4L) shouldBe "again"
    next.queue(4L).boxId shouldBe "again"
    next.queue(3L).boxId shouldBe "q3"
    next.positions.size shouldBe MaxPositions
    an[IllegalArgumentException] should be thrownBy rules.step(s, 11, Seq(tx("bad", Seq("e0"), Nil)))
  }

  "Market tracking" should "drop only an overflowing script, preserve pins and exclude pending claims" in {
    val r = new MarketRules(Set("settlement"), Set("order", "pool", "stream"))
    val singleton = box("s", "guard", "settlement")
    val pool = box("p", "pool", "asset")
    val c = chain(Seq(singleton, pool, plain("order").copy(ergoTree = "order")))
    val original = r.seed(c.api)
    val flood = (1 to 2000).map(i => plain("spam" + i).copy(ergoTree = "order"))
    val heavy = (1 to 32).map(i => plain("heavy" + i).copy(ergoTree = "stream",
      additionalRegisters = NodeRegisters.fromOrdered(Seq("00" * 3000))))
    val next = r.step(original, 11, Seq(
      tx("first", Seq("s", "p"), flood ++ heavy ++ Seq(singleton.copy(boxId = "s2"), pool.copy(boxId = "p2"))),
      tx("last", Seq("s2"), Seq(singleton.copy(boxId = "s3")))))
    next.pins("settlement").boxId shouldBe "s3"
    next.trees.keySet shouldBe Set("pool")
    val reads = new LD2CandidateReads(c.api, None, Some(next), () => Some(Set("p2")))
    val scans = c.scanPages.get
    reads.byTree("pool", SortDirection.Desc)(Paging(0, 10)).get shouldBe empty
    reads.byTree("pool", SortDirection.Asc, filterSpent = false)(Paging(0, 10)).get.map(_.boxId) shouldBe Seq("p2")
    c.scanPages.get shouldBe scans
    reads.byTree("order", SortDirection.Asc)(Paging(0, 10)).get.map(_.boxId) shouldBe Seq("order")
    c.scanPages.get shouldBe scans + 1
  }

  it should "coalesce rapid parents, reject stale readers and avoid warm index reads" in {
    val c = chain(Seq(config, emission(0, 0)))
    val tasks = scala.collection.mutable.Queue.empty[Runnable]
    val io = ExecutionContext.fromExecutor(r => tasks.enqueue(r))
    val done = ExecutionContext.fromExecutor(r => r.run())
    val lane = new Lane[Protocol]("spec", () => Some(rules), () => c.api)
    def follow(i: Int): Unit = lane.follow(i -> c.header(i).id, io, done)
    follow(10)
    (1 to 100).foreach(_ => follow(11))
    tasks.size shouldBe 1
    tasks.dequeue().run()
    c.scansFailing = true
    tasks.size shouldBe 1
    tasks.dequeue().run()
    lane.at(11 -> c.header(11).id, Duration.Zero).get.head shouldBe 0
    lane.at(11 -> "orphan", Duration.Zero) shouldBe None
    lane.at(10 -> c.header(10).id, Duration.Zero) shouldBe None
    tasks shouldBe empty
  }
}
