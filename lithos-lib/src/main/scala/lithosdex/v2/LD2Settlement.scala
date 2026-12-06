package lithosdex.v2

import org.ergoplatform.appkit.impl.InputBoxImpl
import org.ergoplatform.sdk.ErgoId
import scorex.crypto.hash.Blake2b256
import work.lithos.mutations.InputUTXO

import java.nio.ByteBuffer

/**
 * Off-chain mirror of LD2_SettlementLogic and of the singleton's vote record: the venue list
 * encoding, the singleton's state hash, previous-block quotes, spot rates and a one-pair batch's
 * amounts, with the contract's rounding. A builder plans with this and the contract checks the
 * same numbers.
 */
object LD2Settlement {

  /** ERG in a venue entry: 32 zero bytes. */
  val ErgId: Array[Byte] = Array.fill[Byte](32)(0)

  /** Venue kinds, as indices into the singleton's R6. */
  final val KindFullRange: Byte = 0
  final val KindCL: Byte        = 1
  final val KindErgoDexN2T: Byte = 2
  final val KindErgoDexT2T: Byte = 3

  final val EntrySize: Int = 185

  /** Blocks a recorded singleton change waits before it can be enacted: 72 hours at two minutes. */
  final val VoteDelay: Int = 2160

  /**
   * Settlement parameters as the singleton's R4 holds them. The last three are set from measured
   * batches:
   *  - `minLegacyDepthBps = 1000` (10% of the traded V2 pool's real X) filters thin ErgoDEX pools
   *    out of `noGap` while keeping meaningful competing pools bound.
   *  - `minCowShareBps = 1000` (10% of eligible reserves on each side) caps worst-case mandatory CoW
   *    deposit legs at 10 (~39.5 KB / 226k cost, leaving ample room for venue entries and orders).
   *  - `bestExecutionBps = 10` (0.10%) covers discrete integer-floor rounding down to ~1,000 raw
   *    units on low-decimal pairs while keeping best-execution margins tight.
   */
  final case class Params(rebateBps: Long = 5000L, routedLpBps: Long = 1500L, routedRollupBps: Long = 2000L,
                          cowLpTenthBps: Long = 150L, cowRollupTenthBps: Long = 150L, compoundBps: Long = 5000L,
                          rollupSellDropBps: Long = 100L, cowEligibleFeeBps: Long = 100L,
                          minLegacyDepthBps: Long = 1000L, minCowShareBps: Long = 1000L,
                          bestExecutionBps: Long = 10L) {
    def toSeq: Seq[Long] = Seq(rebateBps, routedLpBps, routedRollupBps, cowLpTenthBps, cowRollupTenthBps,
      compoundBps, rollupSellDropBps, cowEligibleFeeBps, minLegacyDepthBps, minCowShareBps, bestExecutionBps)

    /** Does a venue's fee numerator fall within the CoW cap, so it sets the price and earns the fee? */
    def withinCowCap(feeNum: Long): Boolean = feeNum >= 10000L - cowEligibleFeeBps
  }

  /**
   * The pair's one orientation: ERG is X on ERG pairs; on token pairs X has the lower value read as
   * a signed big-endian integer, as the contract's byteArrayToBigInt reads it.
   */
  def canonical(x: Array[Byte], y: Array[Byte]): Boolean =
    !x.sameElements(y) && !y.sameElements(ErgId) && (x.sameElements(ErgId) || BigInt(x) < BigInt(y))

  /** One venue list entry. Token IDs use [[ErgId]] for ERG. */
  final case class Entry(id: Array[Byte], state: Array[Byte], tokenX: Array[Byte], tokenY: Array[Byte], kind: Byte,
                         feeNum: Long, prevX: Long, prevY: Long, virtualX: Long, virtualY: Long, curX: Long, curY: Long) {
    def bytes: Array[Byte] = {
      val buffer = ByteBuffer.allocate(EntrySize)
      buffer.put(id).put(state).put(tokenX).put(tokenY).put(kind)
      Seq(feeNum, prevX, prevY, virtualX, virtualY, curX, curY).foreach(value => buffer.putLong(value))
      buffer.array()
    }

    def onPair(x: Array[Byte], y: Array[Byte]): Boolean = tokenX.sameElements(x) && tokenY.sameElements(y)
    def isV2: Boolean = kind < 2
    def inRange: Boolean = curX > 0L && curY > 0L
    def sameVenue(other: Entry): Boolean = id.sameElements(other.id)

    /** Exact-input quote at previous-block reserves, capped at the real output reserve. */
    def quote(amountIn: BigInt, sellsX: Boolean): BigInt = {
      val (shiftedIn, shiftedOut, realOut) =
        if (sellsX) (BigInt(prevX) + virtualX, BigInt(prevY) + virtualY, BigInt(prevY))
        else (BigInt(prevY) + virtualY, BigInt(prevX) + virtualX, BigInt(prevX))
      val denominator = shiftedIn * 10000 + amountIn * feeNum
      val curveOut = if (denominator > 0 && amountIn > 0) shiftedOut * amountIn * feeNum / denominator else BigInt(0)
      curveOut.min(realOut)
    }

    /** Spot rate at current reserves, fee included, as (output numerator, input denominator). */
    def spot(sellsX: Boolean): (BigInt, BigInt) = {
      val shiftedX = BigInt(curX) + virtualX
      val shiftedY = BigInt(curY) + virtualY
      if (sellsX) (shiftedY * feeNum, shiftedX * 10000) else (shiftedX * feeNum, shiftedY * 10000)
    }

    /** Does the venue hold real output for a trade in this direction? */
    def usable(sellsX: Boolean): Boolean = (if (sellsX) curY else curX) > 0L
  }

  object Entry {
    def parse(bytes: Array[Byte]): Entry = {
      require(bytes.length == EntrySize, s"A venue entry is $EntrySize bytes")
      val buffer = ByteBuffer.wrap(bytes)
      def take(n: Int): Array[Byte] = { val out = new Array[Byte](n); buffer.get(out); out }
      Entry(take(32), take(32), take(32), take(32), buffer.get(),
        buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong)
    }
  }

  /** Is a's spot rate, raised by `toleranceBps`, at least b's? As the contract compares them. */
  def rateAtLeast(a: Entry, b: Entry, sellsX: Boolean, toleranceBps: Long): Boolean = {
    val (aNum, aDen) = a.spot(sellsX)
    val (bNum, bDen) = b.spot(sellsX)
    aNum * bDen * (10000 + toleranceBps) >= bNum * aDen * 10000
  }

  private def chainHash(items: Seq[Array[Byte]]): Array[Byte] =
    items.foldLeft(Blake2b256.hash(Array.emptyByteArray))((hash, item) => Blake2b256.hash(hash ++ item))

  /** The chained hash of a venue list. */
  def listHash(entries: Seq[Entry]): Array[Byte] = chainHash(entries.map(_.bytes))

  /** The singleton's R8 state hash: the venue list and the tokens the rollup has sold this block. */
  def stateHash(entries: Seq[Entry], sold: Seq[Array[Byte]] = Seq.empty): Array[Byte] =
    Blake2b256.hash(listHash(entries) ++ chainHash(sold))

  /** blake2b256 of a box's bytes without its transaction reference: an entry's state field. */
  def stateOf(box: InputUTXO): Array[Byte] =
    Blake2b256.hash(box.input.asInstanceOf[InputBoxImpl].getErgoBox.bytesWithNoRef)

  def canon(tokenId: Option[ErgoId]): Array[Byte] = tokenId.fold(ErgId)(_.getBytes)

  /** A venue leg: its entry before the batch and the swap flow into it, negative when it paid out. */
  final case class Leg(entry: Entry, flowX: BigInt, flowY: BigInt) {
    def movedX: BigInt = flowX.abs
  }

  /** A one-pair batch's amounts, as the contract derives them. */
  final case class Batch(params: Params, onPair: Seq[Entry], legs: Seq[Leg],
                         totalX: BigInt, totalY: BigInt, soldX: BigInt, soldY: BigInt,
                         crossX: BigInt, crossY: BigInt,
                         cowLpX: BigInt, cowLpY: BigInt, cowRollX: BigInt, cowRollY: BigInt,
                         residualX: BigInt, residualY: BigInt, direct: BigInt, routeOut: BigInt,
                         lpRouted: BigInt, rollRouted: BigInt, traderRouted: BigInt,
                         surplusX: BigInt, surplusY: BigInt, lpArbX: BigInt, lpArbY: BigInt,
                         owedToXSellers: BigInt, owedToYSellers: BigInt) {

    def routed: Boolean = residualX > 0 || residualY > 0
    def sellsX: Boolean = residualX > 0

    /** With a residual, every leg takes the residual's input and none pays it out: no arb rides along. */
    def oneWay: Boolean = !routed || legs.forall(leg => (if (sellsX) leg.flowX else leg.flowY) >= 0)

    /**
     * The legs' net flow matches the residual, or with no residual every leg's surplus is paid out:
     * the contract's `validFlow`.
     */
    def validFlow: Boolean = {
      val netX = legs.map(_.flowX).sum
      val netY = legs.map(_.flowY).sum
      if (residualX > 0) netX == residualX && netY <= 0
      else if (residualY > 0) netY == residualY && netX <= 0
      else netX <= 0 && netY <= 0
    }

    def owedFor(amountIn: BigInt, sellsX: Boolean): BigInt =
      if (sellsX) (if (totalX > 0) amountIn * owedToXSellers / totalX else 0)
      else (if (totalY > 0) amountIn * owedToYSellers / totalY else 0)

    private def isLeg(entry: Entry): Boolean = legs.exists(_.entry.sameVenue(entry))

    /** V2 venues on the pair that earn the CoW LP fee: in range at the previous block, within the cap. */
    def eligible: Seq[Entry] =
      onPair.filter(e => e.isV2 && e.prevX > 0L && e.prevY > 0L && params.withinCowCap(e.feeNum))

    /** Eligible venues that are legs, which take the CoW LP fee by previous-block reserves. */
    def paidEligible: Seq[Entry] = eligible.filter(isLeg)

    /** Eligible venues holding the minimum share of both currencies, which must be legs. */
    def majors: Seq[Entry] = {
      val eligibleX = eligible.map(e => BigInt(e.prevX)).sum
      val eligibleY = eligible.map(e => BigInt(e.prevY)).sum
      eligible.filter(e => BigInt(e.prevX) * 10000 >= eligibleX * params.minCowShareBps &&
        BigInt(e.prevY) * 10000 >= eligibleY * params.minCowShareBps)
    }

    def cowShare(entry: Entry, xSide: Boolean): BigInt = {
      val paid = paidEligible
      val total = paid.map(e => BigInt(if (xSide) e.prevX else e.prevY)).sum
      if (paid.exists(_.sameVenue(entry)) && total > 0)
        (if (xSide) cowLpX else cowLpY) * (if (xSide) entry.prevX else entry.prevY) / total
      else 0
    }

    /** The CoW LP fee no eligible leg is owed, which the rollup takes. */
    def cowUnownedX: BigInt = if (paidEligible.exists(_.prevX > 0L)) 0 else cowLpX
    def cowUnownedY: BigInt = if (paidEligible.exists(_.prevY > 0L)) 0 else cowLpY

    private def v2Moved: BigInt = legs.filter(_.entry.isV2).map(_.movedX).sum

    /** What a V2 leg's pending and compounded balances must gain beyond its own paid-out fee: (X, Y). */
    def lpDue(leg: Leg): (BigInt, BigInt) = {
      val moved = v2Moved
      val routedShare = if (moved > 0) lpRouted * leg.movedX / moved else BigInt(0)
      val arbX = if (moved > 0) lpArbX * leg.movedX / moved else BigInt(0)
      val arbY = if (moved > 0) lpArbY * leg.movedX / moved else BigInt(0)
      (cowShare(leg.entry, xSide = true) + arbX + (if (residualY > 0) routedShare else 0),
        cowShare(leg.entry, xSide = false) + arbY + (if (residualX > 0) routedShare else 0))
    }

    def rollupOwedY: BigInt = if (totalX > 0) soldX * owedToXSellers / totalX else 0
    def rollupOwedX: BigInt = if (totalY > 0) soldY * owedToYSellers / totalY else 0

    /** The rollup's income per currency, net of what it sold, before execution fees: (X, Y). */
    def rollup: (BigInt, BigInt) =
      (cowRollX + cowUnownedX + (if (residualY > 0) rollRouted else 0) + (surplusX - lpArbX) + rollupOwedX - soldX,
        cowRollY + cowUnownedY + (if (residualX > 0) rollRouted else 0) + (surplusY - lpArbY) + rollupOwedY - soldY)

    /**
     * Best execution, given every on-pair entry after the batch: each leg that took the residual's
     * input is no worse at the margin than any other usable venue, and an ErgoDEX leg is the best
     * ErgoDEX venue at the start, with the other ErgoDEX venues then left out.
     */
    def bestExecution(after: Seq[Entry]): Boolean = !routed || {
      val dexLegs = legs.map(_.entry).filter(!_.isV2)
      val bestDex = dexLegs.forall(used => onPair.forall(rival =>
        rival.isV2 || rival.sameVenue(used) || !rival.usable(sellsX) ||
          rateAtLeast(used, rival, sellsX, params.bestExecutionBps)))
      val margins = legs.filter(leg => (if (sellsX) leg.flowX else leg.flowY) > 0).forall { leg =>
        val legAfter = after.find(_.sameVenue(leg.entry)).get
        after.forall(rival => rival.sameVenue(legAfter) || !rival.usable(sellsX) ||
          !(rival.isV2 || dexLegs.isEmpty || isLeg(rival)) ||
          rateAtLeast(legAfter, rival, sellsX, params.bestExecutionBps))
      }
      bestDex && margins
    }

    /**
     * The no-gap check, given every on-pair entry after the batch: each V2 leg in range sits inside
     * the no-arb band of every deep enough in-range venue, or between two disagreeing legacy
     * venues. A leg that swapped and emptied its output side is checked only on the side it was
     * pushed toward; a leg with no swap that sits out of range is skipped.
     */
    def noGap(after: Seq[Entry]): Boolean = legs.forall { leg =>
      val traded = after.find(_.sameVenue(leg.entry)).get
      val emptiedY = leg.flowX > 0 && traded.curY == 0L
      val emptiedX = leg.flowY > 0 && traded.curX == 0L
      !traded.isV2 || !(traded.inRange || emptiedY || emptiedX) || after.forall { other =>
        val high = !emptiedY && bandAbove(traded, other)
        val low  = !emptiedX && bandAbove(other, traded)
        other.sameVenue(traded) || !other.inRange || !deepEnough(other, traded) || (!high && !low) ||
          (!other.isV2 && after.exists { bound =>
            !bound.isV2 && bound.inRange && deepEnough(bound, traded) &&
              (if (high) priceAbove(bound, traded) && bandAbove(bound, other)
               else priceAbove(traded, bound) && bandAbove(other, bound))
          })
      }
    }

    /** Does a legacy venue hold enough real X, against the traded V2 venue, to count in the no-gap check? */
    private def deepEnough(other: Entry, traded: Entry): Boolean =
      other.isV2 || BigInt(other.curX) * 10000L >= BigInt(traded.curX) * params.minLegacyDepthBps
  }

  /** Is a's price (Y per X) at current reserves above b's at all? As the contract's `higher`. */
  def priceAbove(a: Entry, b: Entry): Boolean =
    (BigInt(a.curY) + a.virtualY) * (BigInt(b.curX) + b.virtualX) > (BigInt(b.curY) + b.virtualY) * (BigInt(a.curX) + a.virtualX)

  /** Does a's price sit above b's by more than both fees absorb? As the contract's `above`. */
  def bandAbove(a: Entry, b: Entry): Boolean =
    (BigInt(a.curY) + a.virtualY) * (BigInt(b.curX) + b.virtualX) * a.feeNum * b.feeNum >
      (BigInt(b.curY) + b.virtualY) * (BigInt(a.curX) + a.virtualX) * 100000000L

  /**
   * The CoW midpoint as (Y, X) sums over the listed venues within the CoW fee cap that held both
   * currencies at the previous block. Each venue weighs in by the X value of its smaller real side
   * at its own shifted price p: it adds min(realX * p, realY) to Y and min(realX, realY / p) to X,
   * each division rounding down. Full-range and ErgoDEX pools add their real reserves unchanged.
   */
  def midpoint(params: Params, onPair: Seq[Entry]): (BigInt, BigInt) = {
    val priced = onPair.filter(e => e.prevX > 0L && e.prevY > 0L && params.withinCowCap(e.feeNum))
    priced.foldLeft((BigInt(0), BigInt(0))) { case ((sumY, sumX), entry) =>
      val realX = BigInt(entry.prevX)
      val realY = BigInt(entry.prevY)
      val shiftedX = realX + entry.virtualX
      val shiftedY = realY + entry.virtualY
      if (realX * shiftedY <= realY * shiftedX) (sumY + realX * shiftedY / shiftedX, sumX + realX)
      else (sumY + realY, sumX + realY * shiftedX / shiftedY)
    }
  }

  /**
   * Plan a batch of `orderedX` and `orderedY` from orders and `soldX` and `soldY` from the rollup,
   * whose venue `legs` carry the residual. `onPair` is every listed venue on the pair, before the batch.
   * With a residual, every leg must take the residual's input ([[Batch.oneWay]]); its output is all
   * routed and there is no arb surplus. With none, every leg's surplus is arb surplus.
   */
  def batch(params: Params, onPair: Seq[Entry], orderedX: BigInt, orderedY: BigInt,
            soldX: BigInt, soldY: BigInt, legs: Seq[Leg]): Batch = {
    val netX = legs.map(_.flowX).sum
    val netY = legs.map(_.flowY).sum
    val v2Moved = legs.filter(_.entry.isV2).map(_.movedX).sum
    val v2OnRoute = v2Moved > 0
    val totalX = orderedX + soldX
    val totalY = orderedY + soldY
    val (refY, refX) = midpoint(params, onPair)
    val xHeavy = totalX * refY >= totalY * refX
    val crossY = if (xHeavy) totalY else if (refX > 0) totalX * refY / refX else BigInt(0)
    val crossX = if (xHeavy) (if (refY > 0) totalY * refX / refY else BigInt(0)) else totalX
    val residualX = totalX - crossX
    val residualY = totalY - crossY
    val sellsX = residualX > 0
    val routed = residualX > 0 || residualY > 0
    val routeOut = if (sellsX) -netY else -netX
    val direct = onPair.map(e => if (sellsX) e.quote(residualX, sellsX = true) else e.quote(residualY, sellsX = false))
      .foldLeft(BigInt(0))(_ max _)
    val saving = if (routed && routeOut > direct) routeOut - direct else BigInt(0)
    val lpRouted = if (v2OnRoute) saving * params.routedLpBps / 10000 else BigInt(0)
    val rollRouted = saving * params.routedRollupBps / 10000 + (if (v2OnRoute) BigInt(0) else saving * params.routedLpBps / 10000)
    val traderRouted = if (routed) routeOut - lpRouted - rollRouted else BigInt(0)
    val surplusX = if (routed) BigInt(0) else -netX
    val surplusY = if (routed) BigInt(0) else -netY
    val lpArbX = if (v2OnRoute) surplusX * params.rebateBps / 10000 else BigInt(0)
    val lpArbY = if (v2OnRoute) surplusY * params.rebateBps / 10000 else BigInt(0)
    val cowLpX = crossX * params.cowLpTenthBps / 100000
    val cowLpY = crossY * params.cowLpTenthBps / 100000
    val cowRollX = crossX * params.cowRollupTenthBps / 100000
    val cowRollY = crossY * params.cowRollupTenthBps / 100000
    Batch(params, onPair, legs, totalX, totalY, soldX, soldY, crossX, crossY, cowLpX, cowLpY, cowRollX, cowRollY,
      residualX, residualY, direct, routeOut, lpRouted, rollRouted, traderRouted,
      surplusX, surplusY, lpArbX, lpArbY,
      owedToXSellers = crossY - cowLpY - cowRollY + (if (residualX > 0) traderRouted else BigInt(0)),
      owedToYSellers = crossX - cowLpX - cowRollX + (if (residualY > 0) traderRouted else BigInt(0)))
  }

  // ─── singleton votes ───────────────────────────────────────────────────────────────────

  /**
   * The hash a recorded singleton change commits to: the successor's script and its R4, R6 and R7.
   * Each part is hashed, and each R6 entry too, so no two changes share bytes.
   */
  def voteChange(script: Array[Byte], params: Seq[Long], types: Seq[Array[Byte]], r7: Array[Byte]): Array[Byte] = {
    val paramBytes = params.foldLeft(Array.emptyByteArray)((bytes, p) => bytes ++ ByteBuffer.allocate(8).putLong(p).array())
    val typeBytes = types.foldLeft(Array.emptyByteArray)((bytes, t) => bytes ++ Blake2b256.hash(t))
    Blake2b256.hash(Blake2b256.hash(script) ++ Blake2b256.hash(paramBytes) ++ Blake2b256.hash(typeBytes) ++ Blake2b256.hash(r7))
  }

  /** R7 while a change is pending: the logic hash, the change's hash and the height it was recorded at. */
  def pendingR7(logicHash: Array[Byte], change: Array[Byte], recordedAt: Int): Array[Byte] =
    logicHash ++ change ++ ByteBuffer.allocate(8).putLong(recordedAt.toLong).array()
}
