package lithosdex.v2

import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Try

/**
 * A limit fill's minimum output, `ceil(fill x limitOut / limitIn)`, kept exact past the Long range: a fill
 * whose minimum a Long cannot hold is never sized or built, and an order is set to the largest fill that fits.
 */
class LD2LimitFillRangeSpec extends AnyFlatSpec with Matchers {

  private val M     = Long.MaxValue
  private val venue = ErgoId.create("10" * 32)

  private def terms(left: Long, limitOut: Long, limitIn: Long, minFill: Long): LD2Streams.LimitTerms =
    LD2Streams.LimitTerms(None, Some(ErgoId.create("5b" * 32)), left, limitOut, limitIn, minFill, 1000L,
      22000000L, 0L, 100, 1, 1000, Vector(venue))

  "A limit fill's minimum" should "round up exactly" in {
    val t = terms(10L, 2L, 3L, 1L)
    (1L to 4L).map(t.minOutFor) shouldBe Seq(1L, 2L, 2L, 3L)
    terms(10L, 3L, 3L, 1L).minOutFor(7L) shouldBe 7L
  }

  it should "fit just below and at the Long limit, and not above it" in {
    terms(10L, M - 1L, 1L, 1L).minOutFor(1L) shouldBe M - 1L
    terms(10L, M, 1L, 1L).minOutFor(1L) shouldBe M
    val above = terms(10L, M, 1L, 1L)
    above.minOutBig(2L) shouldBe BigInt(M) * 2
    above.fits(2L) shouldBe false
    an[ArithmeticException] should be thrownBy above.minOutFor(2L)
  }

  it should "not fit when only rounding up carries it past the limit" in {
    // 3 x 6148914691236517205 = 2^64 - 1 = 2M + 1, so the quotient by 2 is M + 1/2: its floor fits, its ceiling does not
    val t = terms(10L, 6148914691236517205L, 2L, 1L)
    BigInt(3) * 6148914691236517205L shouldBe BigInt(M) * 2 + 1
    t.minOutBig(3L) shouldBe BigInt(M) + 1
    t.fits(3L) shouldBe false
    t.fits(2L) shouldBe true
    t.largestFittingFill shouldBe Some(2L)
  }

  "The largest fitting fill" should "be all that is left when its minimum fits" in {
    terms(10L, 3L, 2L, 4L).largestFittingFill shouldBe Some(10L)
    terms(1L, M, 1L, 1L).largestFittingFill shouldBe Some(1L)
  }

  it should "be the most a fill can sell otherwise, or none below the minimum fill" in {
    terms(2L, M, 1L, 1L).largestFittingFill shouldBe Some(1L)
    // Two units fit at M / 2 each, but every partial fill sells at least 5
    terms(10L, M, 2L, 5L).largestFittingFill shouldBe None
    terms(10L, M, 2L, 2L).largestFittingFill shouldBe Some(2L)
  }

  "A limit order" should "refuse a fill whose minimum a Long cannot hold" in {
    val t = terms(2L, M, 1L, 1L)
    def order(fill: Long) = Try(LD2Streams.LimitOrder(null, null, null, t, Array.fill[Byte](32)(0), venue, fill))
    order(2L).failed.get.getMessage should include("larger than a Long")
    order(1L).get.terms.minOut shouldBe M
  }

  "Limit and stream terms" should "refuse a minimum interval whose next fill height passes the Int range" in {
    an[IllegalArgumentException] should be thrownBy terms(10L, 1L, 1L, 1L).copy(minInterval = Int.MaxValue - 999)
    terms(10L, 1L, 1L, 1L).copy(minInterval = Int.MaxValue - 1000).next(1L, 999).nextFillHeight shouldBe Int.MaxValue - 1
  }
}
