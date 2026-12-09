package lithosdex

import lithosdex.v2.LD2Settlement.HopRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A chain box's hop records are written by whoever created the box. The parser takes only records
 * the settlement could have written: a negative rate in one would make the default producer pay a
 * forged chain the rollup's share of its batch.
 */
class LD2ChainRecordSpec extends AnyFlatSpec with Matchers {

  private val pool = Array.fill[Byte](32)(7)

  // [routedBps, legacy, amountIn, amountOut, rollupAdvance, holdback, lpAdvance, weight]
  private def record(nums: Long*): HopRecord = HopRecord.fromRaw(nums, Seq(pool))

  "HopRecord.fromRaw" should "take a record the settlement writes" in {
    val ok = record(10000L, 0L, 100L, 90L, 2L, 3L, 1L, 10000L)
    ok.amountOut shouldBe 90L
    ok.pools.head.weight shouldBe 10000L
  }

  it should "refuse a negative amount out, which would make the chain's rate negative" in {
    an[IllegalArgumentException] should be thrownBy record(10000L, 0L, 100L, -90L, 0L, 0L, 0L, 0L)
  }

  it should "refuse a zero amount in, negative advances and weights, and routedBps out of range" in {
    an[IllegalArgumentException] should be thrownBy record(10000L, 0L, 0L, 90L, 0L, 0L, 0L, 0L)
    an[IllegalArgumentException] should be thrownBy record(10000L, 0L, 100L, 90L, -1L, 0L, 0L, 0L)
    an[IllegalArgumentException] should be thrownBy record(10000L, 0L, 100L, 90L, 0L, 0L, -1L, 0L)
    an[IllegalArgumentException] should be thrownBy record(10000L, 0L, 100L, 90L, 0L, 0L, 0L, -1L)
    an[IllegalArgumentException] should be thrownBy record(10001L, 0L, 100L, 90L, 0L, 0L, 0L, 0L)
    an[IllegalArgumentException] should be thrownBy record(-1L, 0L, 100L, 90L, 0L, 0L, 0L, 0L)
  }
}
