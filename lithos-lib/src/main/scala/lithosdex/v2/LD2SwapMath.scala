package lithosdex.v2

import lithosdex.LDHelpers

/**
 * Exact integer swap arithmetic for LithosDex V2 full-range hub and concentrated-liquidity pools.
 *
 * All quantities are in raw asset units: X is nanoERG and Y is raw LIT for the ERG/LIT pair.
 * Rounding rules mirror `LD2_HubPublicSwap`, `LD2_CLPublicSwap`, `LD2_ProtectedSwap`, and
 * `LD2_ArbClose` exactly so every off-chain quote matches on-chain validation to the last raw unit.
 */
object LD2SwapMath {

  private val FeeDenominator: Long = LDHelpers.FEE_DENOM

  /**
   * Optional public-swap surge fee parameters from hub R5(6..8).
   *
   * Above `thresholdBps` of `realIn`, an additional surcharge grows linearly with excess impact
   * at rate `slopeBps` until total fees reach `maxTotalBps`. The surcharge is applied in
   * weighted-input units rather than rounded to whole basis points so exact-in quotes remain
   * monotone at raw-unit precision.
   *
   * @param slopeBps     surcharge rate over [[FeeDenominator]] per unit of excess impact (0 disables surge)
   * @param maxTotalBps  maximum total public fee in basis points, capped at 500 bps (5%)
   * @param thresholdBps impact threshold as a fraction of `realIn` in basis points, capped at 5,000 bps (50%)
   */
  final case class Surge(slopeBps: Long, maxTotalBps: Long, thresholdBps: Long) {

    def valid(baseNum: Long): Boolean =
      slopeBps >= 0L && slopeBps <= 10000L &&
      maxTotalBps >= FeeDenominator - baseNum && maxTotalBps <= 500L &&
      thresholdBps >= 0L && thresholdBps <= 5000L

    /** Net weighted input (`amount * baseNum - surcharge`) matching `LD2_HubPublicSwap`. */
    def weightedInput(amount: Long, realIn: Long, baseNum: Long): BigInt = {
      val excessImpactScaled = BigInt(amount) * FeeDenominator - BigInt(realIn) * thresholdBps
      val surchargeWeighted =
        if (realIn <= 0L || excessImpactScaled <= 0 || slopeBps == 0L) BigInt(0)
        else {
          val impactSurcharge = BigInt(amount) * slopeBps * excessImpactScaled / (BigInt(realIn) * FeeDenominator)
          val cappedSurcharge = BigInt(amount) * (maxTotalBps - FeeDenominator + baseNum)
          impactSurcharge.min(cappedSurcharge)
        }

      BigInt(amount) * baseNum - surchargeWeighted
    }
  }

  /**
   * Tradable reserves and virtual curve offsets for a V2 pool or CL position.
   *
   * `realX` and `realY` exclude both the storage-rent buffer and pending fees. A full-range hub
   * sets `virtualX = 0` and `virtualY = 0`; a CL position sets both strictly positive.
   */
  final case class Reserves(realX: Long, realY: Long, virtualX: BigInt, virtualY: BigInt) {

    private def valid: Boolean =
      realX >= 0L && realY >= 0L &&
      ((virtualX == 0 && virtualY == 0) || (virtualX > 0 && virtualY > 0)) &&
      virtualX + realX > 0 && virtualY + realY > 0

    private def orientedSides(xIn: Boolean): (Long, Long, BigInt, BigInt) =
      if (xIn) (realX, realY, virtualX, virtualY) else (realY, realX, virtualY, virtualX)

    /**
     * Exact-input quote: maximum payout allowed by the shifted constant-product curve, floored
     * and capped at the available real output reserve.
     *
     * @param amountIn       gross input in raw units (nanoERG if `xIn`, raw LIT otherwise)
     * @param xIn            true for ERG -> LIT, false for LIT -> ERG
     * @param feeNum         fee numerator over 10,000 (e.g. 9,955 for a 45 bps total fee)
     * @param externalFeeBps total externalized fee rate in bps (split 50/50 across input and output sides)
     * @param surge          optional public-tier surge configuration (unused on protected Lithos-tier swaps)
     */
    def swap(amountIn: Long,
             xIn: Boolean,
             feeNum: Long,
             externalFeeBps: Long,
             surge: Option[Surge] = None): Option[Swap] = {
      if (!valid || amountIn <= 0L || !validFees(feeNum, externalFeeBps) || !surge.forall(_.valid(feeNum))) {
        None
      } else {
        val (realIn, realOut, virtualIn, virtualOut) = orientedSides(xIn)
        val effectiveWeightedIn = surge.fold(BigInt(amountIn) * feeNum)(_.weightedInput(amountIn, realIn, feeNum))
        val shiftedOut          = virtualOut + realOut
        val shiftedIn           = virtualIn + realIn

        val curveOut  = shiftedOut * effectiveWeightedIn / (shiftedIn * FeeDenominator + effectiveWeightedIn)
        val amountOut = curveOut.min(BigInt(realOut)).toLong

        settle(amountIn, amountOut, xIn, externalFeeBps)
      }
    }

    /**
     * Exact-output quote: minimum gross input (ceiled) required to receive `amountOut` raw units.
     *
     * Used both to cap CL routing legs at a position's real reserve edge and to compute exact
     * Lithos-tier base proceeds during protected arbitrage closes (`LD2_ArbClose`).
     */
    def swapFor(amountOut: Long,
                xIn: Boolean,
                feeNum: Long,
                externalFeeBps: Long): Option[Swap] = {
      if (!valid || amountOut <= 0L || !validFees(feeNum, externalFeeBps)) {
        None
      } else {
        val (realIn, realOut, virtualIn, virtualOut) = orientedSides(xIn)
        val shiftedOutRemaining = virtualOut + realOut - amountOut

        if (amountOut > realOut || shiftedOutRemaining <= 0) {
          None
        } else {
          val numerator   = BigInt(amountOut) * (virtualIn + realIn) * FeeDenominator
          val denominator = shiftedOutRemaining * feeNum
          // Ceiling division guarantees the resulting input satisfies the on-chain curve inequality.
          val requiredIn  = (numerator + denominator - 1) / denominator

          if (requiredIn.isValidLong) settle(requiredIn.toLong, amountOut, xIn, externalFeeBps) else None
        }
      }
    }

    /**
     * Extract balanced externalized fees into pending balances after the gross swap.
     *
     * Floors the input-side half first, then prices the output-side counterpart at the post-swap
     * shifted reserve ratio and caps it to the remaining real output reserve (for CL range edges).
     */
    private def settle(amountIn: Long,
                       amountOut: Long,
                       xIn: Boolean,
                       externalFeeBps: Long): Option[Swap] = {
      val (realIn, realOut, virtualIn, virtualOut) = orientedSides(xIn)
      val postSwapRealIn = BigInt(realIn) + amountIn

      if (amountOut <= 0L || !postSwapRealIn.isValidLong) {
        None
      } else {
        val postSwapRealOut = realOut - amountOut
        val externalFeeIn   = BigInt(amountIn) * externalFeeBps / (2 * FeeDenominator)
        val quotedFeeOut    = externalFeeIn * (virtualOut + postSwapRealOut) / (virtualIn + postSwapRealIn)
        val externalFeeOut  = quotedFeeOut.min(BigInt(postSwapRealOut))

        val nextRealIn  = (postSwapRealIn - externalFeeIn).toLong
        val nextRealOut = (postSwapRealOut - externalFeeOut).toLong

        if (xIn) {
          Some(Swap(
            amountIn = amountIn,
            amountOut = amountOut,
            reserves = copy(realX = nextRealIn, realY = nextRealOut),
            feeX = externalFeeIn.toLong,
            feeY = externalFeeOut.toLong
          ))
        } else {
          Some(Swap(
            amountIn = amountIn,
            amountOut = amountOut,
            reserves = copy(realX = nextRealOut, realY = nextRealIn),
            feeX = externalFeeOut.toLong,
            feeY = externalFeeIn.toLong
          ))
        }
      }
    }
  }

  /** Result of a settled V2 swap quote, with post-extraction reserves and pending fee increments. */
  final case class Swap(amountIn: Long,
                        amountOut: Long,
                        reserves: Reserves,
                        feeX: Long,
                        feeY: Long)

  private def validFees(feeNum: Long, externalFeeBps: Long): Boolean =
    feeNum > 0L && feeNum <= FeeDenominator &&
    externalFeeBps >= 0L && externalFeeBps <= FeeDenominator - feeNum
}
