package lithosdex.v2

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[LD2Chains.estimateV2Share]]: how much of a later hop V2 pools will fill, which sets how much of
 * an earlier hop's output a chained order holds back for its liquidity providers.
 */
class LD2RouteShareSpec extends AnyFlatSpec with Matchers {

  private val erg    = 1000000000L
  private val tokenY = Array.fill[Byte](32)(7)

  private def entry(id: Int, kind: Byte, feeNum: Long, reserve: Long, virtualTimes: Int = 0): LD2Settlement.Entry =
    LD2Settlement.Entry(
      id = Array.fill[Byte](32)(id.toByte), state = Array.emptyByteArray, tokenX = LD2Settlement.ErgId, tokenY = tokenY,
      kind = kind, feeNum = feeNum, prevX = reserve * erg, prevY = reserve * erg,
      virtualX = reserve * erg * virtualTimes, virtualY = reserve * erg * virtualTimes,
      curX = reserve * erg, curY = reserve * erg)

  private val FR  = LD2Settlement.KindFullRange
  private val CL  = LD2Settlement.KindCL
  private val Dex = LD2Settlement.KindErgoDexN2T
  private val Mew = LD2Settlement.KindMewT2T

  private def share(sellsX: Boolean, amountErg: Double, entries: LD2Settlement.Entry*): (Double, Boolean) =
    LD2Chains.estimateV2Share(entries, BigInt((amountErg * erg).toLong), sellsX)

  "The V2 share estimate" should "split pools of one price and fee by their depth, either way" in {
    Seq(true, false).foreach { sellsX =>
      val (v2, outside) = share(sellsX, 10, entry(1, FR, 9970, 100), entry(2, Dex, 9970, 300))
      v2 shouldBe 0.25 +- 1e-3
      outside shouldBe true
    }
  }

  it should "be all or nothing where only one kind of pool trades" in {
    share(sellsX = true, 10, entry(1, FR, 9970, 100), entry(2, CL, 9970, 50, virtualTimes = 4)) shouldBe ((1.0, false))
    share(sellsX = true, 10, entry(2, Dex, 9970, 300)) shouldBe ((0.0, true))
    share(sellsX = true, 10) shouldBe ((0.0, false))
  }

  it should "give a small trade to the cheaper pool until its price moves past the other's fee" in {
    val cheap = entry(1, FR, 9970, 100)
    val dear  = entry(2, Dex, 9900, 10000)
    share(sellsX = true, 0.1, cheap, dear) shouldBe ((1.0, false))
    val (large, outside) = share(sellsX = true, 500, cheap, dear)
    large should (be > 0.0 and be < 0.02)
    outside shouldBe true
  }

  it should "use one of the pools that need the same transaction slot, and every other pool" in {
    // Two ErgoDEX pools would take 600 of 700 parts of depth; a batch can trade with only one of them
    share(sellsX = true, 10, entry(1, FR, 9970, 100), entry(2, Dex, 9970, 300), entry(3, Dex, 9970, 300))._1 shouldBe 0.25 +- 1e-3
    share(sellsX = true, 10, entry(1, FR, 9970, 100), entry(2, Dex, 9970, 300), entry(3, Mew, 9970, 400))._1 shouldBe 0.125 +- 1e-3
  }

  it should "stop a CL position where its range ends" in {
    // 10 real and 90 virtual on each side: about 11 ERG takes the last of the token, whatever the trade
    val position = entry(1, CL, 9970, 10, virtualTimes = 9)
    val (v2, _)  = share(sellsX = true, 1000, position, entry(2, Dex, 9970, 1000))
    v2 * 1000 shouldBe (100.0 * 10 / (0.997 * 90)) +- 0.1
  }
}
