package transactions.engine.execution

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LD2OrderJournalSpec extends AnyFlatSpec with Matchers {

  private def entry(id: String) = LD2OrderJournal.Entry(
    rootId = id, kind = "order", mode = "protected", tokenIn = "ERG", tokenOut = "ab" * 32, amountIn = 1L,
    minOutput = 1L, expectedOut = 1L, placementTxId = s"tx$id", placedHeight = 1, expiryHeight = 2,
    fallbackHeight = 0, feeTier = "erg", lithosExecFeeErg = 1L, lithosExecFeeLit = 0L, publicExecFeeErg = 0L,
    venues = Seq.empty, currentBoxId = id)

  "LD2OrderJournal" should "list newest first and drop the oldest past its capacity" in {
    val journal = new LD2OrderJournal(capacity = 2)
    Seq("a", "b", "c").foreach(id => journal.record(entry(id)))
    journal.all.map(_.rootId) shouldBe Vector("c", "b")
    journal.get("a") shouldBe None
  }

  it should "update a recorded entry and leave a dropped one dropped" in {
    val journal = new LD2OrderJournal(capacity = 1)
    journal.record(entry("a"))
    journal.update(entry("a").copy(status = LD2OrderJournal.Filled))
    journal.get("a").map(_.status) shouldBe Some(LD2OrderJournal.Filled)
    journal.record(entry("b"))
    journal.update(entry("a").copy(status = LD2OrderJournal.Cancelled))
    journal.get("a") shouldBe None
    LD2OrderJournal.finished(LD2OrderJournal.Filling) shouldBe false
    Seq(LD2OrderJournal.Filled, LD2OrderJournal.Cancelled, LD2OrderJournal.Expired).forall(LD2OrderJournal.finished) shouldBe true
  }
}
