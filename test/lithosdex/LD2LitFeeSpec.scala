package lithosdex

import lithosdex.v2.{LD2Orders, LD2Settlement}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The LIT fee tier as the order API quotes it: a quote at the listed ERG/LIT midpoint clears the
 * tier's value with its cushion to spare, and nothing is quoted while the listed venues are shallow.
 */
class LD2LitFeeSpec extends AnyFlatSpec with Matchers {

  private val lit    = ErgoId.create("57" * 32)
  private val erg    = 1000000000L
  private val params = LD2Settlement.Params()

  private def ergLit(id: Byte, realErg: Long, realLit: Long, feeNum: Long = 9970L) =
    LD2Settlement.Entry(Array.fill[Byte](32)(id), Array.fill[Byte](32)(0), LD2Settlement.ErgId, lit.getBytes,
      LD2Settlement.KindFullRange, feeNum, realErg, realLit, 0L, 0L, realErg, realLit)

  // 2 LIT per ERG over 150 ERG of depth across two venues.
  private val listed = Seq(ergLit(1, 100L * erg, 200L * erg), ergLit(2, 50L * erg, 100L * erg))

  "A quoted LIT fee" should "clear the LIT tier with its cushion to spare" in {
    val quote = LD2Settlement.litFeeQuote(params, listed, lit.getBytes, cushionBps = 400L).get
    // 0.010 ERG at 2 LIT per ERG is 0.020 LIT; 4% over it.
    quote shouldBe 20800001L
    LD2Settlement.litFeeValid(params, listed, lit.getBytes, quote) shouldBe true
    LD2Settlement.litFeeValid(params, listed, lit.getBytes, 20000000L) shouldBe true
    LD2Settlement.litFeeValid(params, listed, lit.getBytes, 19999999L) shouldBe false
    // LIT falling 4% still clears; falling 5% does not.
    val fallen4 = listed.map(e => e.copy(prevY = e.prevY * 104 / 100))
    val fallen5 = listed.map(e => e.copy(prevY = e.prevY * 105 / 100))
    LD2Settlement.litFeeValid(params, fallen4, lit.getBytes, quote) shouldBe true
    LD2Settlement.litFeeValid(params, fallen5, lit.getBytes, quote) shouldBe false
  }

  it should "not be quoted while the listed ERG/LIT venues hold under the depth parameter" in {
    val shallow = Seq(ergLit(1, 60L * erg, 120L * erg), ergLit(2, 39L * erg, 78L * erg))
    LD2Settlement.litFeeQuote(params, shallow, lit.getBytes, 400L) shouldBe None
    // A venue whose fee is above the CoW cap prices nothing.
    LD2Settlement.litFeeQuote(params, shallow :+ ergLit(3, 50L * erg, 100L * erg, feeNum = 9800L), lit.getBytes, 400L) shouldBe None
    LD2Settlement.litFeeQuote(params, shallow :+ ergLit(3, 50L * erg, 100L * erg), lit.getBytes, 400L) shouldBe defined
  }

  "An order's fee tier" should "hold the ERG-only and LIT tiers to their own minimums" in {
    def terms(feeErg: Long, feeLit: Long) = LD2Orders.Terms(None, Some(lit), 10L * erg, 1L, 200L, feeErg, 0L, 0, 1000,
      Vector(ErgoId.create("01" * 32)), lithosExecFeeLit = feeLit)
    terms(params.minLithosFeeErg, 0L).feeTierMet(params, listed, lit) shouldBe true
    terms(params.minLithosFeeErg - 1L, 0L).feeTierMet(params, listed, lit) shouldBe false
    terms(params.minLitTierErg, 20000000L).feeTierMet(params, listed, lit) shouldBe true
    terms(params.minLitTierErg - 1L, 20000000L).feeTierMet(params, listed, lit) shouldBe false
    terms(params.minLitTierErg, 19999999L).feeTierMet(params, listed, lit) shouldBe false
    // A LIT fee prices nothing without depth, so the order cannot meet its tier.
    terms(params.minLitTierErg, 20000000L).feeTierMet(params, listed.take(1).map(_.copy(prevX = 50L * erg, prevY = 100L * erg)), lit) shouldBe false
  }

  "Params.effectiveBuyLitErg" should "disable at or below BuyLitKeepErg and clamp at minLithosFeeErg" in {
    params.effectiveBuyLitErg shouldBe 10000000L
    params.copy(buyLitErg = 0L).effectiveBuyLitErg shouldBe 0L
    params.copy(buyLitErg = -5L).effectiveBuyLitErg shouldBe 0L
    params.copy(buyLitErg = LD2Settlement.BuyLitKeepErg).effectiveBuyLitErg shouldBe 0L
    params.copy(buyLitErg = LD2Settlement.BuyLitKeepErg + 1L).effectiveBuyLitErg shouldBe LD2Settlement.BuyLitKeepErg + 1L
    params.copy(buyLitErg = params.minLithosFeeErg + 5000000L).effectiveBuyLitErg shouldBe params.minLithosFeeErg
    params.copy(minLithosFeeErg = 8000000L).effectiveBuyLitErg shouldBe 8000000L
    params.copy(minLithosFeeErg = LD2Settlement.BuyLitKeepErg).effectiveBuyLitErg shouldBe 0L
  }
}
