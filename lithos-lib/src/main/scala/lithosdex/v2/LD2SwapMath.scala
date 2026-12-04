package lithosdex.v2

import lithosdex.LDHelpers

/** Public swap arithmetic in raw asset units. X is nanoERG and Y is raw LIT for ERG/LIT. */
object LD2SwapMath {

  private val FeeDenominator = LDHelpers.FEE_DENOM

  /** The public fee increases continuously above the threshold, up to the configured total fee. */
  final case class Surge(slopeBps: Long, maxTotalBps: Long, thresholdBps: Long) {
    def valid(baseNum: Long): Boolean = slopeBps >= 0L && slopeBps <= 10000L &&
      maxTotalBps >= FeeDenominator - baseNum && maxTotalBps <= 500L && thresholdBps >= 0L && thresholdBps <= 5000L

    def weightedInput(amount: Long, realIn: Long, baseNum: Long): BigInt = {
      val beyondThreshold = BigInt(amount) * FeeDenominator - BigInt(realIn) * thresholdBps
      val surcharge = if (realIn <= 0L || beyondThreshold <= 0 || slopeBps == 0L) BigInt(0)
      else (BigInt(amount) * slopeBps * beyondThreshold / (BigInt(realIn) * FeeDenominator))
        .min(BigInt(amount) * (maxTotalBps - FeeDenominator + baseNum))
      BigInt(amount) * baseNum - surcharge
    }
  }

  /** `realX` and `realY` exclude both the storage rent buffer and pending fees. */
  final case class Reserves(realX: Long, realY: Long, virtualX: BigInt, virtualY: BigInt) {
    private def valid: Boolean =
      realX >= 0L && realY >= 0L &&
        ((virtualX == 0 && virtualY == 0) || (virtualX > 0 && virtualY > 0)) &&
        virtualX + realX > 0 && virtualY + realY > 0

    private def sides(xIn: Boolean): (Long, Long, BigInt, BigInt) =
      if (xIn) (realX, realY, virtualX, virtualY) else (realY, realX, virtualY, virtualX)

    /** Most the curve can pay, rounded down and bounded by the available real output. */
    def swap(amountIn: Long, xIn: Boolean, feeNum: Long, externalFeeBps: Long,
             surge: Option[Surge] = None): Option[Swap] = {
      if (!valid || amountIn <= 0L || !validFees(feeNum, externalFeeBps) || !surge.forall(_.valid(feeNum))) None
      else {
        val (realIn, realOut, virtualIn, virtualOut) = sides(xIn)
        val effectiveIn = surge.fold(BigInt(amountIn) * feeNum)(_.weightedInput(amountIn, realIn, feeNum))
        val shiftedOut = virtualOut + realOut
        val curveOut = shiftedOut * effectiveIn / ((virtualIn + realIn) * FeeDenominator + effectiveIn)
        val amountOut = curveOut.min(BigInt(realOut)).toLong
        settle(amountIn, amountOut, xIn, externalFeeBps)
      }
    }

    /** Least input for an exact payout. Routes can use this to stop at a CL edge without overpaying. */
    def swapFor(amountOut: Long, xIn: Boolean, feeNum: Long, externalFeeBps: Long): Option[Swap] = {
      if (!valid || amountOut <= 0L || !validFees(feeNum, externalFeeBps)) None
      else {
        val (realIn, realOut, virtualIn, virtualOut) = sides(xIn)
        val shiftedOutLeft = virtualOut + realOut - amountOut
        if (amountOut > realOut || shiftedOutLeft <= 0) None
        else {
          val numerator = BigInt(amountOut) * (virtualIn + realIn) * FeeDenominator
          val denominator = shiftedOutLeft * feeNum
          val amountIn = (numerator + denominator - 1) / denominator
          if (amountIn.isValidLong) settle(amountIn.toLong, amountOut, xIn, externalFeeBps) else None
        }
      }
    }

    private def settle(amountIn: Long, amountOut: Long, xIn: Boolean, externalFeeBps: Long): Option[Swap] = {
      val (realIn, realOut, virtualIn, virtualOut) = sides(xIn)
      val midRealIn = BigInt(realIn) + amountIn
      if (amountOut <= 0L || !midRealIn.isValidLong) None
      else {
        val midRealOut = realOut - amountOut
        val feeIn = BigInt(amountIn) * externalFeeBps / (2 * FeeDenominator)
        // Match the input fee at the post-swap shifted price. At a CL edge, only real funds can enter pending.
        val feeOut = (feeIn * (virtualOut + midRealOut) / (virtualIn + midRealIn)).min(BigInt(midRealOut))
        val nextRealIn = (midRealIn - feeIn).toLong
        val nextRealOut = (midRealOut - feeOut).toLong
        if (xIn) Some(Swap(amountIn, amountOut, copy(realX = nextRealIn, realY = nextRealOut), feeIn.toLong, feeOut.toLong))
        else Some(Swap(amountIn, amountOut, copy(realX = nextRealOut, realY = nextRealIn), feeOut.toLong, feeIn.toLong))
      }
    }
  }

  final case class Swap(amountIn: Long, amountOut: Long, reserves: Reserves, feeX: Long, feeY: Long)

  private def validFees(feeNum: Long, externalFeeBps: Long): Boolean =
    feeNum > 0L && feeNum <= FeeDenominator && externalFeeBps >= 0L && externalFeeBps <= FeeDenominator - feeNum
}
