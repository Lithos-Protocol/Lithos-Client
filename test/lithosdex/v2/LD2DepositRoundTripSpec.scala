package lithosdex.v2

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Random

/**
 * The full-range deposit round trip the hub check quotes: deposits round up and redemptions round down, so a
 * side loses at most one raw unit, none when it divides exactly, and a share count that loses less is
 * suggested within the caller's budget.
 */
class LD2DepositRoundTripSpec extends AnyFlatSpec with Matchers {

  private val erg    = 1000000000L
  private val supply = 1000000000000L

  "A deposit round trip" should "lose one raw unit on each side that does not divide, and nothing on one that does" in {
    val rnd = new Random(20261216L)
    (1 to 20000).foreach { _ =>
      val realX  = 1L + (rnd.nextLong() >>> 14)
      val realY  = 1L + (rnd.nextLong() >>> 14)
      val live   = 1000000L + (rnd.nextLong() >>> 14)
      val shares = 1L + (rnd.nextLong() >>> 1) % live
      val rt     = LD2Custody.roundTrip(realX, realY, live, shares)
      def exact(r: Long) = (BigInt(r) * shares) % live == 0
      rt.lossX shouldBe (if (exact(realX)) 0L else 1L)
      rt.lossY shouldBe (if (exact(realY)) 0L else 1L)
      rt.returnX should be <= rt.paidX
      rt.returnY should be <= rt.paidY
    }
  }

  it should "cost nothing on an exact deposit and need no other share count" in {
    val rt = LD2Custody.roundTrip(1000L * erg, 2000L * erg, supply, erg)
    (rt.paidX, rt.paidY, rt.returnX, rt.returnY) shouldBe ((erg, 2L * erg, erg, 2L * erg))
    rt.zeroReturn shouldBe false
    rt.material shouldBe false
    LD2Custody.betterDepositShares(1000L * erg, 2000L * erg, supply, erg, None, None) shouldBe None
  }

  it should "return none of a one-unit side: 0.1% of 1,000 ERG and one raw token pays 1 ERG and 1 unit, and gets 1 ERG back" in {
    val rt = LD2Custody.roundTrip(1000L * erg, 1L, supply, erg)
    (rt.paidX, rt.paidY, rt.returnX, rt.returnY) shouldBe ((erg, 1L, erg, 0L))
    rt.zeroReturn shouldBe true
    rt.lossBpsY shouldBe 10000L
  }

  it should "warn from 10 basis points: a side paying 1,111 raw units loses 10, one paying 1,112 loses 9" in {
    // 1,111 and 1,112 raw Y paid on a pool whose Y never divides
    val at  = LD2Custody.roundTrip(1000L * erg, 999L, supply, (BigInt(1110) * supply / 999 + 1).toLong)
    val off = LD2Custody.roundTrip(1000L * erg, 999L, supply, (BigInt(1111) * supply / 999 + 1).toLong)
    (at.paidY, at.lossBpsY, at.material) shouldBe ((1111L, 10L, true))
    (off.paidY, off.lossBpsY, off.material) shouldBe ((1112L, 9L, false))
  }

  "A suggested share count" should "prefer the nearest exact count at or below the request, which loses nothing" in {
    // Y divides at every second share: 3 shares pay 1.5 Y rounded up, 2 shares pay exactly 1
    val requested = LD2Custody.roundTrip(supply, supply / 2, supply, 3L)
    requested.material shouldBe true
    LD2Custody.betterDepositShares(supply, supply / 2, supply, 3L, None, None) shouldBe Some(2L)
  }

  it should "otherwise take the least count above the request that clears the threshold, within budget" in {
    val n = LD2Custody.betterDepositShares(1000L * erg, 999L, supply, erg, Some(2000L * erg), None)
    n shouldBe Some(1112112112113L)
    LD2Custody.betterDepositShares(1000L * erg, 999L, supply, erg, Some(1000L * erg), None) shouldBe None
    LD2Custody.betterDepositShares(1000L * erg, 999L, supply, erg, None, Some(1111L)) shouldBe None
    val rt = LD2Custody.roundTrip(1000L * erg, 999L, supply, n.get)
    rt.material shouldBe false
    rt.zeroReturn shouldBe false
  }
}
