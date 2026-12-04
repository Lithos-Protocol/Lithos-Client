package pricing

import lithosdex.v2.LD2SwapMath.Reserves
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LD2SwapMathSpec extends AnyFlatSpec with Matchers {

  private val hub = Reserves(1000000L, 2000000L, 0, 0)
  private val publicFeeNum = 9955L
  private val externalFeeBps = 15L

  "Full-range swaps" should "floor fees in input units before matching their value in the payout asset" in {
    val buy = hub.swap(10000L, xIn = true, publicFeeNum, externalFeeBps).get
    buy.amountOut shouldBe 19713L
    buy.feeX shouldBe 7L
    buy.feeY shouldBe 13L
    buy.reserves shouldBe Reserves(1009993L, 1980274L, 0, 0)
    val midX = BigInt(buy.reserves.realX) + buy.feeX
    val midY = BigInt(buy.reserves.realY) + buy.feeY
    val rounding = BigInt(buy.reserves.realY) * midX - BigInt(buy.reserves.realX) * midY
    rounding should be >= BigInt(0)
    rounding should be < midX

    val sell = hub.swap(10000L, xIn = false, publicFeeNum, externalFeeBps).get
    sell.amountOut shouldBe 4952L
    sell.feeX shouldBe 3L
    sell.feeY shouldBe 7L
    sell.reserves shouldBe Reserves(995045L, 2009993L, 0, 0)
  }

  it should "leave sub-unit fees in reserves and reject dust outputs, full drains and overflow" in {
    val dustFee = hub.swap(10L, xIn = true, publicFeeNum, externalFeeBps).get
    dustFee.feeX shouldBe 0L
    dustFee.feeY shouldBe 0L
    hub.swap(1L, xIn = false, publicFeeNum, externalFeeBps) shouldBe None
    hub.swapFor(hub.realY, xIn = true, publicFeeNum, externalFeeBps) shouldBe None
    hub.swap(Long.MaxValue, xIn = true, publicFeeNum, externalFeeBps) shouldBe None
    hub.swap(10000L, xIn = true, 9990L, externalFeeBps) shouldBe None
  }

  "Concentrated liquidity" should "match fees using shifted reserves and cap the payout-side fee at the real balance" in {
    val position = Reserves(200L, 1000L, 100000L, 200000L)
    val buy = position.swap(400L, xIn = true, 9500L, 500L).get
    buy.feeX shouldBe 10L
    buy.feeY shouldBe 19L // Real-reserve pricing would charge 4 units here.

    val edge = position.swapFor(position.realY, xIn = true, 9500L, 500L).get
    edge.amountOut shouldBe position.realY
    edge.reserves.realY shouldBe 0L
    edge.feeX should be > 0L
    edge.feeY shouldBe 0L
    position.swap(edge.amountIn - 1L, xIn = true, 9500L, 500L).get.amountOut should be < edge.amountOut
    edge.reserves.swap(100L, xIn = true, 9500L, 500L) shouldBe None
    edge.reserves.swap(100L, xIn = false, 9500L, 500L).get.amountOut should be > 0L
  }

  it should "find the least payment in either direction and preserve the shifted product after fee extraction" in {
    val position = Reserves(100000L, 200000L, BigInt("20000000000000000000"), BigInt("30000000000000000000"))
    val before = (position.virtualX + position.realX) * (position.virtualY + position.realY)
    for (xIn <- Seq(true, false); amountOut <- Seq(1L, 100L, 90000L)) {
      val swap = position.swapFor(amountOut, xIn, publicFeeNum, externalFeeBps).get
      val next = swap.reserves
      position.swap(swap.amountIn, xIn, publicFeeNum, externalFeeBps).get.amountOut should be >= amountOut
      position.swap(swap.amountIn - 1L, xIn, publicFeeNum, externalFeeBps).map(_.amountOut).getOrElse(0L) should be < amountOut
      (next.virtualX + next.realX) * (next.virtualY + next.realY) should be >= before
    }
  }
}
