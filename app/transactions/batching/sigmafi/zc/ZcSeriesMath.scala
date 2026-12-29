package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import sigmafi.zc.ZcMarket

import scala.util.Try

/**
 * The amounts a series pool's operations work with, computed exactly as its contracts do. Pure: every height and the oracle's
 * rate (nanoERG a dollar, read only by a SigUSD series) are arguments.
 */
object ZcSeriesMath {

  import ZcPricing.ceilDiv

  final val Scale: BigInt = BigInt(1000000L)

  /** Loans or resting orders one pool transaction takes. */
  final val BatchLimit = 12

  /** Blocks a deposit's quote height and a window's end may lead inclusion, and a loan's stamp may trail it. */
  final val QuoteAhead = 8L

  /** Blocks over which a lot no rule has sold falls to nothing, once its auction has run out. */
  final val LastResortBlocks = 2160L
  /** The most blocks a series' auction and its fallback last together. */
  final val MaxAuction = 2160L
  /** The shortest withdrawal window, and what a cycle keeps to spare. */
  final val MinWindow = 720L
  final val CycleSlack = 720L

  private final val MinBox: Long = ZcBoxes.MinBox
  private def erg(m: ZcMarket): Boolean = m.tokenId.isEmpty
  private def long(n: BigInt): Option[Long] = if (n.isValidLong) Some(n.toLong) else None

  /** Units the seed gets for each raw unit of the currency. */
  def unitsPerRaw(m: ZcMarket): Long = if (erg(m)) 1L else 1000000L
  /** Decimals the units are named with. */
  def unitDecimals(m: ZcMarket): Int = if (erg(m)) 9 else 8
  /** The least a series starts with, in raw units. */
  def leastSeed(m: ZcMarket): Long = if (erg(m)) 100000000L else 1000L

  // ─── what a pool is worth ──────────────────────────────────────────────────

  /**
   * What the pool is worth at `height`, times 10^6: its cash, and every loan on a straight line from its price to its
   * repayment at maturity. An ERG pool adds the reserves and box minimums a sweep returns.
   */
  def scaledValue(p: ZcSeriesPool, height: Long): BigInt =
    (BigInt(p.cash) + p.face + (if (erg(p.market)) BigInt(p.reserves) + BigInt(2L * MinBox) * p.loans else BigInt(0))) * Scale -
      BigInt(p.slope) * (p.terms.maturity - height)

  /** What the whole pool is worth at `height`. It stops growing at maturity. */
  def value(p: ZcSeriesPool, height: Long): BigInt = scaledValue(p, math.min(height, p.terms.maturity)) / Scale

  /** What `units` are worth at `height`, in the pool's currency. */
  def worth(p: ZcSeriesPool, units: Long, height: Long): BigInt =
    if (p.supply <= 0L) BigInt(0) else scaledValue(p, math.min(height, p.terms.maturity)) * units / Scale / p.supply

  /** Units a deposit of `amount` buys at quote height `height`, rounded down; None when the pool is worth nothing. */
  def unitsFor(p: ZcSeriesPool, amount: Long, height: Long): Option[Long] = {
    val v = scaledValue(p, height)
    if (v <= 0) None else long(BigInt(amount) * p.supply * Scale / v)
  }

  /** The nanoERG buying `units` of a SigUSD pool adds for their part of the pool's ERG, rounded up. */
  def ergFor(p: ZcSeriesPool, units: Long): BigInt =
    if (erg(p.market)) BigInt(0)
    else ceilDiv((BigInt(p.ergHeld) + p.reserves + BigInt(3L * MinBox) * p.loans) * units, BigInt(p.supply))

  /** The (nanoERG, currency token) burning `units` takes from what the pool holds now. */
  def payout(p: ZcSeriesPool, units: Long): (Long, Long) = {
    def part(n: Long): Long = (BigInt(n) * units / p.supply).toLong
    (part(p.box.value - MinBox), if (erg(p.market)) 0L else part(p.cash))
  }

  // ─── loans ─────────────────────────────────────────────────────────────────

  /** The nanoERG a new slot holds: two box minimums and the fees that pull and sweep it. */
  def slotFunding(t: ZcSeriesTerms): Long = 2L * MinBox + t.pullFee + t.sweepFee

  /** nanoERG a purchase takes from the pool besides an ERG price. `seller` is the nanoERG paid beside a token price. */
  def purchaseErg(p: ZcSeriesPool, primary: Boolean, seller: Long): BigInt =
    BigInt(slotFunding(p.terms)) + p.terms.fillFee + (if (primary) p.terms.reserve else 0L) + (if (erg(p.market)) 0L else seller)

  /** Cash and principal together after a purchase: the capital the lent part is measured on. */
  private def capitalAfter(p: ZcSeriesPool, primary: Boolean): BigInt =
    BigInt(p.cash) + p.principal - (if (erg(p.market)) purchaseErg(p, primary, 0L) else BigInt(0))

  def withinCap(p: ZcSeriesPool, price: Long, primary: Boolean): Boolean =
    (BigInt(p.principal) + price) * 10000 <= capitalAfter(p, primary) * p.terms.capBps

  /** The part of the pool that is lent, in bps. */
  def lentBps(p: ZcSeriesPool): Long = {
    val all = BigInt(p.cash) + p.principal
    if (all <= 0) 0L else (BigInt(p.principal) * 10000 / all).toLong
  }

  /** What `nano` nanoERG costs the pool in its currency, rounded up: at the oracle plus its refill premium for SigUSD. */
  def costOf(p: ZcSeriesPool, nano: Long, rate: Long): BigInt =
    if (erg(p.market)) BigInt(nano) else ceilDiv(BigInt(nano) * 100 * (10000L + p.terms.refillPremiumBps), BigInt(rate) * 10000)

  /** What one loan costs the pool for good, in its currency: its charge, its fees and the box a token price is paid in. */
  def fixedCharge(p: ZcSeriesPool, rate: Long): BigInt =
    costOf(p, p.terms.fillFee + p.terms.pullFee + p.terms.sweepFee + (if (erg(p.market)) 0L else MinBox), rate) + p.terms.loanCharge

  /** The most a default leaves with the pool: the repayment, the charge on it and the reserve a liquidation spends. */
  def owed(p: ZcSeriesPool, face: Long, counted: Long, rate: Long): BigInt =
    BigInt(face) + BigInt(face) * p.terms.liquidationChargeBps / 10000 + costOf(p, counted, rate)

  /** What a loan's claim gains for each block, times 10^6. */
  def slopeOf(p: ZcSeriesPool, face: Long, price: Long, start: Long): Long =
    (BigInt(face - price) * Scale / (p.terms.maturity - start)).toLong

  /**
   * The least repayment a purchase at `price` from `start` must bring: the price, the loan's fixed cost, and the average of
   * the rate curve over the part of the pool it lends, for the blocks to maturity. The curve's exact area, rounded up.
   */
  def minimumFace(p: ZcSeriesPool, price: Long, start: Long, primary: Boolean, rate: Long): BigInt = {
    val t = p.terms
    val total = capitalAfter(p, primary)
    if (total <= 0) BigInt(Long.MaxValue)
    else {
      val kink = BigInt(t.kinkBps)
      val low = 10000 - kink
      val edge = total * kink
      def area(x: BigInt): BigInt =
        if (x <= edge) low * (2 * BigInt(t.baseBps) * edge * x + BigInt(t.kinkRateBps - t.baseBps) * x * x)
        else {
          val z = x - edge
          low * (BigInt(t.baseBps) + t.kinkRateBps) * edge * edge + 2 * BigInt(t.kinkRateBps) * z * edge * low +
            BigInt(t.fullRateBps - t.kinkRateBps) * z * z * kink
        }
      val interest = (area((BigInt(p.principal) + price) * 10000) - area(BigInt(p.principal) * 10000)) * (t.maturity - start)
      BigInt(price) + fixedCharge(p, rate) + ceilDiv(interest, 2 * edge * low * 10000 * ZcPricing.Year)
    }
  }

  /**
   * Why `p` would not buy `bond` at `price` in a transaction signed at `start` whose script may run up to height `last`, or
   * None. `seller` is the nanoERG paid beside a token price, and `primary` a loan made from an order. A pool on rules this
   * client does not know lends nothing here.
   */
  def purchaseRefusal(p: ZcSeriesPool, bond: ZcBondTerms, price: Long, seller: Long, primary: Boolean,
                      oracle: Option[ZcOracle], start: Long, last: Long): Option[String] = {
    val t = p.terms
    val m = p.market
    val face = bond.repayment
    lazy val rate = oracle.fold(0L)(_.price)
    lazy val cost = purchaseErg(p, primary, seller) + (if (erg(m)) price else 0L)
    lazy val least = minimumFace(p, price, start, primary, rate)
    lazy val debt = owed(p, face, math.min(bond.feeReserve, t.reserve), rate)
    if (bond.market != m) Some(s"the series lends $m, the bond repays ${bond.market}")
    else if (p.rules != ZcSeries.standardRules(m)) Some("the series does not run on the standard rules")
    else if (bond.maturity != t.maturity) Some(s"the bond matures at ${bond.maturity}, not the series' ${t.maturity}")
    else if (oracle.isEmpty) Some("no usable oracle")
    else if (start < t.lendFrom) Some(s"the series lends from height ${t.lendFrom}")
    else if (t.maturity - last < t.minBlocks) Some(s"under ${t.minBlocks} blocks are left to maturity, the series' shortest loan")
    else if (price < t.minLoan) Some(s"the series lends at least ${t.minLoan}")
    else if (bond.collateral.size > t.maxTokens) Some(s"the bond carries ${bond.collateral.size} collateral tokens, over the series' ${t.maxTokens}")
    else if (ZcRules.repeatsToken(bond.collateral)) Some("the bond's collateral lists a token twice")
    else if (bond.feeReserve < t.reserve) Some(s"the bond's fee reserve ${bond.feeReserve} is under the series' ${t.reserve}")
    else if (BigInt(p.box.value) - cost < MinBox || (!erg(m) && p.cash < price)) Some("the series cannot cover the loan and its costs")
    else if (!withinCap(p, price, primary)) Some(s"it would lend over ${t.capBps} bps of the series")
    else if (least > face) Some(s"the series lends $price for a repayment of at least $least, not $face")
    else if (debt * 10000 > BigInt(face) * t.floorBps) Some("the loan is too small for the series' fee reserve")
    else if (ZcRules.rule(bond.liqHash) != ZcRule.Oracle) Some("the bond's rule is not the oracle rule")
    else if (bond.payload.size < 2 || bond.payload(0) < t.floorBps || bond.payload(1) < t.oracleAge ||
      bond.payload(1) > ZcPricing.MaxOracleAge) Some("the bond's ratio or oracle age is under the series'")
    else if (last - oracle.get.box.creationHeight > t.oracleAge) Some(s"the oracle is older than the series' ${t.oracleAge} blocks")
    else if (!ZcRules.cover(bond, rate).exists(ZcPricing.atLeast(_, t.floorBps))) Some("the collateral is under the series' floor")
    else if (ZcRules.belowOwnRatio(bond, rate)) Some("the bond is under its own ratio: liquidate it instead")
    else if (ZcPricing.reserveOverCharge(m, bond.feeReserve, face, rate)) Some("the bond's fee reserve is worth more than the 5% charge on its repayment")
    else None
  }

  // ─── settling a loan ───────────────────────────────────────────────────────

  /** The slot's own funding once pulled, which is not proceeds. */
  def base(s: ZcSeriesSlot): Long = 2L * MinBox + s.sweepFee

  /** The pool's currency a pulled slot holds. */
  def held(s: ZcSeriesSlot): BigInt = s.market.tokenId.fold(BigInt(s.box.value) - base(s))(id =>
    s.box.assets.drop(1).filter(_.tokenId == id).map(a => BigInt(a.amount)).sum)

  /** What the auction's buyer takes: every token but the slot's own and the currency. */
  def lot(s: ZcSeriesSlot): Seq[NodeAsset] = s.box.assets.drop(1).filterNot(a => s.market.tokenId.contains(a.tokenId))

  /**
   * Whether a default left `nano` nanoERG and `tokens` that are the pool's own currency already. Such a lot is divided
   * instead of sold.
   */
  def isCash(m: ZcMarket, nano: Long, tokens: Seq[NodeAsset]): Boolean =
    tokens.forall(t => m.tokenId.contains(t.tokenId)) && (erg(m) || nano <= ZcPricing.SpareLotErg)

  /** A lot already in the currency that waited so long that it was pulled into an auction: it only divides. */
  def cashLot(s: ZcSeriesSlot): Boolean = s.auctioning && isCash(s.market, s.box.value - base(s), s.box.assets.drop(1))

  def auctionEnd(s: ZcSeriesSlot): Long = s.start + s.terms(7) + s.terms(8)

  /** Currency the slot and the borrower must hold together once the lot sells at `height`. It never rises with height. */
  def target(s: ZcSeriesSlot, height: Long): Option[Long] = {
    val has = held(s)
    if (cashLot(s)) long(has)
    else {
      val elapsed = height - s.start
      val Seq(opening, floor, fall, expiry, fallback) = s.terms.slice(4, 9)
      val asked =
        if (elapsed <= expiry) {
          val excess = has * 10000 >= BigInt(s.face) * floor
          val end = if (excess) 0L else floor
          ceilDiv(BigInt(s.face) * (BigInt(opening) * fall - BigInt(opening - end) * math.min(elapsed, fall)), BigInt(10000) * fall) +
            (if (excess) has else BigInt(0))
        } else {
          val left = expiry + fallback - elapsed
          if (left <= 0L) BigInt(0) else ceilDiv(BigInt(s.face) * floor * left, BigInt(10000) * fallback)
        }
      long(asked.max(has + (if (elapsed > expiry + fallback) 0 else 1)))
    }
  }

  /** How `total` recovered divides: (kept by the pool, returned to the borrower). Dust is not worth a box. */
  def split(s: ZcSeriesSlot, total: Long): (Long, Long) =
    if (total - s.owed < (if (erg(s.market)) MinBox else 1L)) (total, 0L) else (s.owed, total - s.owed)

  /**
   * Currency the slot must hold for anyone to buy its lot without the settlement rule once the whole auction has run out:
   * what it holds, and an extra falling from the opening price to nothing. None before that.
   */
  def lastResort(s: ZcSeriesSlot, height: Long): Option[Long] = {
    val late = height - auctionEnd(s)
    if (!s.auctioning || late <= 0L) None
    else long(held(s) + ceilDiv(BigInt(s.face) * s.terms(4) * math.max(0L, LastResortBlocks - late), BigInt(10000) * LastResortBlocks))
  }

  def knownSettlement(s: ZcSeriesSlot): Boolean = s.settlement == ZcSeries.standardRules(s.market).settlement

  /** What buying the lot leaves in the slot and with the borrower at `height`: (kept, returned), or why it cannot be bought. */
  def sale(s: ZcSeriesSlot, height: Long): Either[String, (Long, Long)] =
    if (!s.auctioning) Left("the position has no open auction")
    else if (knownSettlement(s)) target(s, height).toRight("the auction's price is outside the supported amount range").map(split(s, _))
    else lastResort(s, height).toRight("the series settles by a rule this client does not know; anyone may buy the lot without " +
      s"it after height ${auctionEnd(s)}").map(_ -> 0L)

  // ─── dates ─────────────────────────────────────────────────────────────────

  /** The terms of the next cycle if it starts at `height`: the fewest whole cycles on that leave a window's length of deposits. */
  def nextCycle(t: ZcSeriesTerms, height: Long): ZcSeriesTerms = {
    val moved = (height + t.window - t.cutoff + t.cycle - 1L) / t.cycle * t.cycle
    ZcSeriesTerms(t.values.updated(2, t.maturity + moved).updated(6, t.cutoff + moved).updated(22, 0L).updated(29, 0L))
  }

  /** The terms with a withdrawal window ending at `end`. */
  def opened(t: ZcSeriesTerms, end: Long): ZcSeriesTerms = ZcSeriesTerms(t.values.updated(29, end))

  /** What a renewal step can pay its sender: the sweep fee, or what the pool can spare of it. */
  def renewalFee(p: ZcSeriesPool): Long =
    math.max(0L, math.min(p.terms.sweepFee, if (erg(p.market)) p.cash - p.terms.minLoan else p.ergHeld))

  /** Why the pool takes no renewal step at `height`, or None. */
  def renewalRefusal(p: ZcSeriesPool, height: Long): Option[String] = {
    val t = p.terms
    if (!t.renews) Some("the series does not renew: it closes after its maturity")
    else if (height < t.maturity) Some(s"the series runs until height ${t.maturity}")
    else if (!p.empty) Some(s"${p.loans} loans are not swept yet: the window opens once each is settled and swept")
    else if (height < t.windowEnd) Some(s"the withdrawal window is open until height ${t.windowEnd}")
    else if (p.cash < t.minLoan) Some("the series holds less than its smallest loan, so it does not renew: its holders redeem")
    else None
  }

  // ─── the mint ──────────────────────────────────────────────────────────────

  /** Why the mint of `r` would be refused at `height`, or None. */
  def mintRefusal(r: ZcSeriesRequest, height: Long): Option[String] = {
    val units = r.seed * unitsPerRaw(r.market)
    termsRefusal(r.terms, r.market, height).orElse(
      if (r.mintFee < ZcPricing.MinBatchingFee) Some("the mint fee is under 0.002 ERG")
      else if (r.seed < leastSeed(r.market) || units > ZcSeries.MaxUnits) Some("the seed is out of bounds")
      else if (erg(r.market) && r.ergReserve != 0L) Some("an ERG series has no ERG reserve of its own")
      else if (!erg(r.market) && (r.ergReserve < MinBox || BigInt(r.box.value) - r.mintFee - MinBox != r.ergReserve))
        Some("the request does not hold the ERG reserve it names")
      else None)
  }

  /**
   * Whether a series' mint takes an auction opening at `opening` and falling over `fall` blocks to `floor`, both in bps, held until
   * `expiry` and gone `fallback` blocks later. Every genuine slot carries its series' own, so one with any other was made by hand.
   */
  def auctionPossible(opening: Long, floor: Long, fall: Long, expiry: Long, fallback: Long): Boolean =
    floor >= 0L && floor <= opening && opening <= 1000000L && fall >= 1L && expiry >= fall && fallback >= 1L &&
      BigInt(expiry) + fallback <= MaxAuction

  /** Why the mint refuses terms `t` in market `m` at `height`, or None. */
  def termsRefusal(t: ZcSeriesTerms, m: ZcMarket, height: Long): Option[String] = {
    def within(x: Long, lo: Long, hi: Long): Boolean = x >= lo && x <= hi
    val left = BigInt(t.maturity) - height
    val gap = BigInt(t.maturity) - t.cutoff
    if (t.minBlocks < 30L) Some("the shortest loan is under 30 blocks")
    else if (t.maturity > Int.MaxValue) Some("the maturity is out of range")
    else if (height >= t.cutoff) Some(s"deposits closed at height ${t.cutoff}")
    else if (gap < t.minBlocks || gap * 4 < left) Some("the deposit cutoff is too close to maturity")
    else if (t.lendFrom != 0L && (t.lendFrom <= height || t.lendFrom >= t.cutoff)) Some("the first lending height has passed, or is past the cutoff")
    else if (t.baseBps < 0L || t.baseBps > t.kinkRateBps || t.kinkRateBps > t.fullRateBps || t.fullRateBps > 1000000L) Some("the rates are out of bounds")
    else if (!within(t.kinkBps, 1L, 9999L) || !within(t.capBps, t.kinkBps, 10000L)) Some("the kink or the lending cap is out of bounds")
    else if (Seq(t.fillFee, t.pullFee, t.sweepFee).exists(!within(_, 2000000L, 1000000000L))) Some("a fee is outside 0.002 to 1 ERG")
    else if (!within(t.reserve, 5000000L, 1000000000L)) Some("the fee reserve is outside 0.005 to 1 ERG")
    else if (!within(t.floorBps, 1L, 1000000L)) Some("the collateral floor is out of bounds")
    else if (t.minLoan < 1L || t.minDeposit < 1L) Some("the smallest loan or deposit is under 1 raw unit")
    else if (!within(t.oracleAge, 1L, ZcPricing.MaxOracleAge)) Some("the oracle age is out of bounds")
    else if (!within(t.maxTokens, 1L, 30L)) Some("the most collateral tokens is outside 1 to 30")
    else if (!within(t.loanCharge, 0L, 1000000000000L) || !within(t.liquidationChargeBps, 0L, 5000L)) Some("a charge is out of bounds")
    else if (!within(t.ergTarget, 0L, if (erg(m)) 0L else 100000000000L) || !within(t.refillPremiumBps, 0L, if (erg(m)) 0L else 1000L))
      Some("the ERG target or the refill premium is out of bounds")
    else if (!auctionPossible(t.auctionOpeningBps, t.auctionFloorBps, t.auctionFall, t.values(19), t.auctionFallback))
      Some("the auction's prices or times are out of bounds")
    else if (t.windowEnd != 0L) Some("a new series has no withdrawal window open")
    else if (t.cycle == 0L) { if (t.window == 0L) None else Some("a withdrawal window is for a series that renews") }
    else if (t.window < MinWindow || BigInt(t.cycle) > gap * 4 ||
      BigInt(t.cycle) < gap + BigInt(t.window) * 2 + ZcPricing.AuctionBlocks + t.auctionFall + t.auctionHold + t.auctionFallback + CycleSlack)
      Some("the cycle or its withdrawal window is out of bounds")
    else None
  }

  /** `f`, or None when an amount it works out is past a Long. */
  def exact[A](f: => A): Option[A] = Try(f).toOption
}
