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
  final val KindV1Hub: Byte      = 4

  /** ERG an LD2_BuyLit box keeps out of what it sells, to fund its payout. */
  final val BuyLitKeepErg: Long = 1000000L

  final val EntrySize: Int = 185

  /** Blocks a recorded singleton change waits before it can be enacted: 72 hours at two minutes. */
  final val VoteDelay: Int = 2160

  /** Least ERG a fee auction holds: the minimum box value. A settlement's auction holds under twice it. */
  final val AuctionMinErg: Long = 1000000L

  /** Fee auction terms for a token on an ERG pair, or LIT quoted through ERG/LIT: 110% of the best quote. */
  final val FastHalvingBlocks: Long = 15L
  final val FastMaxHalvings: Long   = 4L
  /** Fee auction terms for any other token, or a zero quote: 1,000 ERG halving every 10 blocks, 25 times. */
  final val SlowOpening: Long       = 1000000000000L
  final val SlowHalvingBlocks: Long = 10L
  final val SlowMaxHalvings: Long   = 25L

  /** Direction list bytes: a residual in X or in Y. */
  final val DirX: Byte = 1
  final val DirY: Byte = 2

  /**
   * Settlement parameters as the singleton's R4 holds them. The last three are set from measured
   * batches:
   *  - `minLegacyDepthBps = 1000` (10% of the traded V2 pool's real X) filters thin ErgoDEX pools
   *    out of `noGap` while keeping meaningful competing pools bound.
   *  - `minCowShareBps = 1000` (10% of eligible reserves on each side) caps worst-case mandatory CoW
   *    deposit legs at 10 (~39.5 KB / 226k cost, leaving ample room for venue entries and orders).
   *  - `bestExecutionBps = 10` (0.10%) covers discrete integer-floor rounding down to ~1,000 raw
   *    units on low-decimal pairs while keeping best-execution margins tight.
   * Execution fees come in two tiers. ERG only: at least `minLithosFeeErg` (0.022 ERG), of which
   * `buyLitErg` (0.010 ERG) goes into the producer's LD2_BuyLit box; an external order pays this tier
   * once. With LIT: at least `minLitTierErg` (0.010 ERG) in ERG beside LIT worth `minLitFeeValueErg`
   * (0.010 ERG) at the listed ERG/LIT midpoint, priced only while that midpoint's ERG weight is at
   * least `minLitDepthErg` (100 ERG). An LD2_BuyLit group's rate may sit at most `buyLitLimitBps`
   * below the best previous-block ERG/LIT quote.
   */
  final case class Params(rebateBps: Long = 5000L, routedLpBps: Long = 1500L, routedRollupBps: Long = 2000L,
                          cowLpTenthBps: Long = 150L, cowRollupTenthBps: Long = 150L, compoundBps: Long = 5000L,
                          minLithosFeeErg: Long = 22000000L, cowEligibleFeeBps: Long = 100L,
                          minLegacyDepthBps: Long = 1000L, minCowShareBps: Long = 1000L,
                          bestExecutionBps: Long = 10L, minLitTierErg: Long = 10000000L,
                          minLitFeeValueErg: Long = 10000000L, buyLitErg: Long = 10000000L,
                          minLitDepthErg: Long = 100000000000L, buyLitLimitBps: Long = 500L) {
    def toSeq: Seq[Long] = Seq(rebateBps, routedLpBps, routedRollupBps, cowLpTenthBps, cowRollupTenthBps,
      compoundBps, minLithosFeeErg, cowEligibleFeeBps, minLegacyDepthBps, minCowShareBps, bestExecutionBps,
      minLitTierErg, minLitFeeValueErg, buyLitErg, minLitDepthErg, buyLitLimitBps)

    /** Does a venue's fee numerator fall within the CoW cap, so it sets the price and earns the fee? */
    def withinCowCap(feeNum: Long): Boolean = feeNum >= 10000L - cowEligibleFeeBps

    /**
     * Effective per-order ERG routed into the producer's `LD2_BuyLit` box, mirroring
     * `LD2_SettlementLogic`: capped at `minLithosFeeErg` so rollup income cannot be drained, and
     * disabled (`0L`) at or below [[BuyLitKeepErg]] so no unspendable box is ever required.
     */
    def effectiveBuyLitErg: Long = {
      val capped = math.min(buyLitErg, minLithosFeeErg)
      if (capped > BuyLitKeepErg) capped else 0L
    }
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
    def quote(amountIn: BigInt, sellsX: Boolean): BigInt = quoteAt(amountIn, sellsX, prevX, prevY)

    /** Exact-input quote at current reserves, as the contract's `direct` takes it. */
    def quoteNow(amountIn: BigInt, sellsX: Boolean): BigInt = quoteAt(amountIn, sellsX, curX, curY)

    private def quoteAt(amountIn: BigInt, sellsX: Boolean, realX: Long, realY: Long): BigInt = {
      val (shiftedIn, shiftedOut, realOut) =
        if (sellsX) (BigInt(realX) + virtualX, BigInt(realY) + virtualY, BigInt(realY))
        else (BigInt(realY) + virtualY, BigInt(realX) + virtualX, BigInt(realX))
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

  /** The singleton's R8 state hash: the venue list and the direction list of this block. */
  def stateHash(entries: Seq[Entry], directions: Seq[Array[Byte]] = Seq.empty): Array[Byte] =
    Blake2b256.hash(listHash(entries) ++ chainHash(directions))

  /** A direction list entry: the pair and 1 for a residual in X, 2 in Y. */
  def direction(tokenX: Array[Byte], tokenY: Array[Byte], residualInX: Boolean): Array[Byte] =
    tokenX ++ tokenY :+ (if (residualInX) DirX else DirY)

  /**
   * The terms a settlement pins on a fee auction of `amount` of `token`, made at `height` by a
   * batch on the pair whose X is `tokenX`: `[opening, height, halvingBlocks, maxHalvings]`.
   * `onPair` are the pair's listed entries and `listed` every listed entry, for LIT's ERG/LIT quote.
   */
  def auctionTerms(onPair: Seq[Entry], listed: Seq[Entry], tokenX: Array[Byte], token: Array[Byte],
                   litId: Array[Byte], amount: Long, height: Int): Seq[Long] = {
    def best(over: Seq[Entry]): BigInt = over.map(_.quote(BigInt(amount), sellsX = false)).foldLeft(BigInt(0))(_ max _)
    val quoted =
      if (tokenX.sameElements(ErgId)) best(onPair)
      else if (token.sameElements(litId)) best(listed.filter(e => e.tokenX.sameElements(ErgId) && e.tokenY.sameElements(litId)))
      else BigInt(0)
    if (quoted > 0) Seq((quoted * 110 / 100).toLong, height.toLong, FastHalvingBlocks, FastMaxHalvings)
    else Seq(SlowOpening, height.toLong, SlowHalvingBlocks, SlowMaxHalvings)
  }

  /**
   * An auction's price at `height`, as LD2_FeeAuction computes it: 0 before its start block ends,
   * halving every `halvingBlocks`, straight-line inside each interval, 0 from `maxHalvings` on.
   * Returns None while the auction cannot be bought yet.
   */
  def auctionPrice(terms: Seq[Long], height: Int): Option[BigInt] = {
    require(terms.size == 4, "Auction terms are four longs")
    val Seq(opening, start, halving, maxHalvings) = terms
    require(opening >= 0L && halving >= 1L && maxHalvings >= 0L && maxHalvings <= 25L, "Auction terms are malformed")
    val h = BigInt(height)
    val s = BigInt(start)
    if (h <= s) None
    else {
      val elapsed = h - s
      val half = BigInt(halving)
      val halvings = elapsed / half
      if (halvings >= BigInt(maxHalvings)) Some(BigInt(0))
      else {
        val top = BigInt(opening) >> halvings.toInt
        val twoHalf = half * 2
        Some(top * (twoHalf - (elapsed % half)) / twoHalf)
      }
    }
  }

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
                         totalX: BigInt, totalY: BigInt,
                         crossX: BigInt, crossY: BigInt,
                         cowLpX: BigInt, cowLpY: BigInt, cowRollX: BigInt, cowRollY: BigInt,
                         residualX: BigInt, residualY: BigInt, direct: BigInt, routeOut: BigInt,
                         lpRouted: BigInt, rollRouted: BigInt, traderRouted: BigInt,
                         surplusX: BigInt, surplusY: BigInt, lpArbX: BigInt, lpArbY: BigInt,
                         owedToXSellers: BigInt, owedToYSellers: BigInt) {

    /** Do both sides have orders, so they cross at the midpoint? */
    def crossing: Boolean = totalX > 0 && totalY > 0

    /** A crossing residual no listed venue can turn into one unit: nothing swaps and the rollup takes it. */
    def dust: Boolean = crossing && (residualX > 0 || residualY > 0) && direct == 0

    def routed: Boolean = (residualX > 0 || residualY > 0) && !dust
    def sellsX: Boolean = residualX > 0

    /** With a residual, every leg takes the residual's input and none pays it out: no arb rides along. */
    def oneWay: Boolean = !routed || legs.forall(leg => (if (sellsX) leg.flowX else leg.flowY) >= 0)

    /**
     * The legs' net flow matches the residual, or with no residual every leg's surplus is paid out,
     * or a dust batch swaps nothing: the contract's `validFlow`.
     */
    def validFlow: Boolean = {
      val netX = legs.map(_.flowX).sum
      val netY = legs.map(_.flowY).sum
      if (dust) legs.forall(leg => leg.flowX == 0 && leg.flowY == 0)
      else if (residualX > 0) netX == residualX && netY <= 0
      else if (residualY > 0) netY == residualY && netX <= 0
      else netX <= 0 && netY <= 0
    }

    /** The direction list entry this batch records, if it routes a residual. */
    def direction(tokenX: Array[Byte], tokenY: Array[Byte]): Option[Array[Byte]] =
      if (routed) Some(LD2Settlement.direction(tokenX, tokenY, residualX > 0)) else None

    /** Does this batch keep the block's direction lock, given the list the previous spend left? */
    def directionKept(tokenX: Array[Byte], tokenY: Array[Byte], before: Seq[Array[Byte]]): Boolean =
      !routed || !before.exists(_.sameElements(LD2Settlement.direction(tokenX, tokenY, residualX <= 0)))

    /** The direction list after this batch. */
    def directionsAfter(tokenX: Array[Byte], tokenY: Array[Byte], before: Seq[Array[Byte]]): Seq[Array[Byte]] =
      direction(tokenX, tokenY) match {
        case Some(own) if !before.exists(_.sameElements(own)) => before :+ own
        case _ => before
      }

    def owedFor(amountIn: BigInt, sellsX: Boolean): BigInt =
      if (sellsX) (if (totalX > 0) amountIn * owedToXSellers / totalX else 0)
      else (if (totalY > 0) amountIn * owedToYSellers / totalY else 0)

    private def isLeg(entry: Entry): Boolean = legs.exists(_.entry.sameVenue(entry))

    /** V2 venues on the pair that earn the CoW LP fee: in range at the previous block, within the cap. */
    def eligible: Seq[Entry] =
      onPair.filter(e => e.isV2 && e.prevX > 0L && e.prevY > 0L && params.withinCowCap(e.feeNum))

    /** Eligible venues that are legs, which take their share of the CoW LP fee. */
    def paidEligible: Seq[Entry] = eligible.filter(isLeg)

    /** Eligible venues holding the minimum share of both currencies, which must be legs. */
    def majors: Seq[Entry] = {
      val eligibleX = eligible.map(e => BigInt(e.prevX)).sum
      val eligibleY = eligible.map(e => BigInt(e.prevY)).sum
      eligible.filter(e => BigInt(e.prevX) * 10000 >= eligibleX * params.minCowShareBps &&
        BigInt(e.prevY) * 10000 >= eligibleY * params.minCowShareBps)
    }

    /** A leg's share of the CoW LP fee: by its previous-block reserves over every eligible venue's. */
    def cowShare(entry: Entry, xSide: Boolean): BigInt = {
      val total = eligible.map(e => BigInt(if (xSide) e.prevX else e.prevY)).sum
      if (paidEligible.exists(_.sameVenue(entry)) && total > 0)
        (if (xSide) cowLpX else cowLpY) * (if (xSide) entry.prevX else entry.prevY) / total
      else 0
    }

    /** The CoW LP fee no leg is paid: eligible venues that are not legs, or all of it with none eligible. */
    def cowUnownedX: BigInt = cowLpX - paidEligible.map(cowShare(_, xSide = true)).sum
    def cowUnownedY: BigInt = cowLpY - paidEligible.map(cowShare(_, xSide = false)).sum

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

    /** The rollup's income per currency before execution fees: (X, Y). */
    def rollup: (BigInt, BigInt) =
      (cowRollX + cowUnownedX + (if (residualY > 0) rollRouted else 0) + (surplusX - lpArbX) + (if (dust) residualX else 0),
        cowRollY + cowUnownedY + (if (residualX > 0) rollRouted else 0) + (surplusY - lpArbY) + (if (dust) residualY else 0))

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
     * pushed toward; a leg with no swap that sits out of range is skipped. A legacy venue that is a
     * leg always counts as deep enough.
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
      other.isV2 || isLeg(other) || BigInt(other.curX) * 10000L >= BigInt(traded.curX) * params.minLegacyDepthBps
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

  /** The listed ERG/LIT venues, whose midpoint prices LIT execution fees and LD2_BuyLit fills. */
  def ergLitEntries(listed: Seq[Entry], litId: Array[Byte]): Seq[Entry] =
    listed.filter(e => e.tokenX.sameElements(ErgId) && e.tokenY.sameElements(litId))

  /**
   * LIT's price as (LIT weight, ERG weight) over the listed ERG/LIT venues, or None while their ERG
   * weight is under `minLitDepthErg`, when no LIT fee or LD2_BuyLit fill can settle.
   */
  def litPrice(params: Params, listed: Seq[Entry], litId: Array[Byte]): Option[(BigInt, BigInt)] = {
    val (refY, refX) = midpoint(params, ergLitEntries(listed, litId))
    if (refX >= params.minLitDepthErg && refY > 0) Some((refY, refX)) else None
  }

  /** Is a LIT execution fee of `litFee` raw LIT worth at least `minLitFeeValueErg`? As the contract checks. */
  def litFeeValid(params: Params, listed: Seq[Entry], litId: Array[Byte], litFee: Long): Boolean =
    litPrice(params, listed, litId).exists { case (refY, refX) => BigInt(litFee) * refX >= BigInt(params.minLitFeeValueErg) * refY }

  /**
   * The least raw LIT worth `minLitFeeValueErg` at the ERG/LIT midpoint, raised by `cushionBps` so a
   * fee quoted now still clears if the price moves before the order settles.
   */
  def litFeeQuote(params: Params, listed: Seq[Entry], litId: Array[Byte], cushionBps: Long): Option[Long] =
    litPrice(params, listed, litId).map { case (refY, refX) =>
      val least = (BigInt(params.minLitFeeValueErg) * refY + refX - 1) / refX
      (least * (10000 + cushionBps) / 10000 + 1).toLong
    }

  /** Does a pair with these order totals have the midpoint it needs? Only crossing batches need one. */
  def validRef(params: Params, onPair: Seq[Entry], totalX: BigInt, totalY: BigInt): Boolean = {
    val (refY, refX) = midpoint(params, onPair)
    !(totalX > 0 && totalY > 0) || (refX > 0 && refY > 0)
  }

  /**
   * Plan a batch of `orderedX` and `orderedY` sold, whose venue `legs` carry the residual: orders,
   * LD2_BuyLit boxes (their value less [[BuyLitKeepErg]]) and the external order together.
   * `onPair` is every listed venue on the pair, with `curX`/`curY` as earlier batches left them.
   * With a residual, every leg must take the residual's input ([[Batch.oneWay]]); its output is all
   * routed and there is no arb surplus. With none, every leg's surplus is arb surplus.
   */
  def batch(params: Params, onPair: Seq[Entry], orderedX: BigInt, orderedY: BigInt, legs: Seq[Leg]): Batch = {
    val netX = legs.map(_.flowX).sum
    val netY = legs.map(_.flowY).sum
    val v2Moved = legs.filter(_.entry.isV2).map(_.movedX).sum
    val v2OnRoute = v2Moved > 0
    val totalX = orderedX
    val totalY = orderedY
    val crossing = totalX > 0 && totalY > 0
    val (refY, refX) = midpoint(params, onPair)
    val xHeavy = totalX * refY >= totalY * refX
    val crossY = if (!crossing) BigInt(0) else if (xHeavy) totalY else if (refX > 0) totalX * refY / refX else BigInt(0)
    val crossX = if (!crossing) BigInt(0) else if (xHeavy) (if (refY > 0) totalY * refX / refY else BigInt(0)) else totalX
    val residualX = totalX - crossX
    val residualY = totalY - crossY
    val sellsX = residualX > 0
    val direct = onPair.map(e => if (sellsX) e.quoteNow(residualX, sellsX = true) else e.quoteNow(residualY, sellsX = false))
      .foldLeft(BigInt(0))(_ max _)
    val dust = crossing && (residualX > 0 || residualY > 0) && direct == 0
    val routed = (residualX > 0 || residualY > 0) && !dust
    val routeOut = if (sellsX) -netY else -netX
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
    Batch(params, onPair, legs, totalX, totalY, crossX, crossY, cowLpX, cowLpY, cowRollX, cowRollY,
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
