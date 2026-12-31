package transactions.batching.sigmafi.zc

import node.model.NodeBox
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}

/** One loan of a pool: its slot, and its bond while that is live. `ended` says why there is no live bond. */
final case class ZcSeriesLoan(slot: ZcSeriesSlot, bond: Option[ZcBond], ended: String)

/** A proven pool and every loan it counts, read at one state of the book. */
final case class ZcSeriesState(pool: ZcSeriesPool, loans: Vector[ZcSeriesLoan]) {
  /** The boxes a match reads beside the oracle. */
  def reads: Set[String] = loans.flatMap(l => l.slot.boxId +: l.bond.map(_.boxId).toSeq).toSet + pool.boxId
}

/** What a lend offer asks of each loan behind units it buys: its R5(4), R5(5) and R5(8). */
final case class ZcLoanBounds(reserve: Long, floorBps: Long, maxAge: Long)

object ZcLoanBounds {
  def of(o: ZcOffer): ZcLoanBounds = ZcLoanBounds(ZcRules.feeReserve(o), ZcRules.floorBps(o), ZcRules.maxAge(o))
  /** Every live loan covered at its own ratio, whatever that is. */
  val None: ZcLoanBounds = ZcLoanBounds(0L, 0L, 0L)
}

/**
 * Units of `pool` as the unit rule proves them: all of them together repay at least `repayment` at maturity if the
 * `counted` loans do. `counted` goes by bond asset id and `others`, the pool's other slots, by box id, both as the signed
 * numbers the rule compares. `left` says for each of `others` why it counts as nothing.
 */
final case class ZcUnitClaim(pool: ZcSeriesPool, counted: Vector[(ZcSeriesSlot, ZcBond)], others: Vector[ZcSeriesSlot],
                             left: Vector[(String, String)], repayment: Long) {
  def maturity: Long = pool.terms.maturity
  /** The offer's variable 8. */
  def longs: Seq[Long] = Seq(repayment, pool.supply, maturity)
  /** What the rule reads from the pool's data input on, in its order. */
  def dataInputs(oracle: NodeBox): Seq[NodeBox] =
    Seq(pool.box, oracle) ++ counted.map(_._1.box) ++ counted.map(_._2.box) ++ others.map(_.box)
}

/**
 * Series pools as a lend offer reads them, exact to what the pinned unit rule (`ZC_Series_UnitClaim`) accepts. A unit is a
 * claim on a known amount at a known height from the deposit cutoff on: no more units are issued, and every loan earns more
 * than it costs, so without a default what a unit repays can only stay or rise, but for a refill of ERG and the fee for
 * opening a withdrawal window, which a claim leaves out.
 */
object ZcSeries {

  /** The most units ever in circulation. One pool box holds the rest of [[Issued]], so always the majority. */
  final val MaxUnits = 1000000000000000L
  final val Issued: Long = 2L * MaxUnits + 1L

  /**
   * What the unit rule asks of a pool's own auction, whatever the offer: exactly this opening and at least this floor, in bps of the
   * repayment, and the least blocks for its price to halve, before its floor ends and of its fallback. Also the oldest oracle
   * price, in blocks, the pool may lend on.
   */
  final val UnitOpeningBps = 11000L
  final val LeastFloorBps = 8000L
  final val LeastHalving = 60L
  final val LeastExpiry = 90L
  final val LeastFallback = 90L
  final val MostOracleAge = 720L

  /** The most loans one match shows. Each costs about 485 of the block's cost and 64 bytes. */
  final val MaxLoans = 200

  /** The rules a client makes a series with, and the only ones whose units the pinned unit rule buys. */
  def standardRules(m: ZcMarket): ZcSeriesRules = {
    def hash(e: ZcExpression) = ZcContracts.expression(e, Some(m)).hash
    ZcSeriesRules(hash(ZcExpression.CollateralPolicy), hash(ZcExpression.SeriesCurvePricing),
      hash(ZcExpression.SeriesAuctionSettlement))
  }

  /** Why `origin`, the mint of `pool`'s units, does not prove the pool, or None. A renewed pool has other dates than its request. */
  def originRefusal(pool: ZcSeriesPool, origin: Option[ZcOrigin]): Option[String] = origin match {
    case None => Some("the units' origin is unverified")
    case Some(o) if o.kind != ZcKind.SeriesMint || !o.market.contains(pool.market) => Some(fakeUnits(pool.unitId))
    case Some(o) if !o.held.exists(_.tokenId == pool.slotToken) || !o.rules.contains(pool.rules) ||
      ZcSeriesTerms(o.terms).undated != pool.terms.undated => Some("the pool differs from the request that minted its units")
    case _ => None
  }

  def fakeUnits(token: String): String =
    s"$token sits in a series pool box, but no series mint minted it: anyone can make such a box, so it claims nothing"

  /** Why the pool's slots found, `slots`, are not all it counts, or None. The unit rule compares the same totals. */
  def slotsRefusal(pool: ZcSeriesPool, slots: Seq[ZcSeriesSlot]): Option[String] = {
    def sum(f: ZcSeriesSlot => Long): BigInt = slots.map(s => BigInt(f(s))).sum
    if (slots.size.toLong != pool.loans) Some(s"${slots.size} of the pool's ${pool.loans} loans were found: the index may be behind")
    else if (sum(_.face) != pool.state(1) || sum(_.price) != pool.state(2) || sum(_.slope) != pool.state(3))
      Some("the pool's loans do not add up to its totals")
    else if (slots.size > MaxLoans) Some(s"the pool has ${slots.size} loans, over the $MaxLoans one match can show")
    else None
  }

  /**
   * Why an offer cannot buy units of `pool` in a transaction whose script may run at any height from `first` to `last`,
   * or None. `minted` is the height the mint request was made at.
   */
  def timeRefusal(pool: ZcSeriesPool, minted: Option[Int], first: Long, last: Long): Option[String] =
    if (first < pool.terms.cutoff) Some(s"offers buy units from the deposit cutoff, height ${pool.terms.cutoff}")
    else if (last >= pool.terms.maturity) Some(s"the series matures at height ${pool.terms.maturity}")
    else if (!minted.exists(c => ZcPricing.underRentAge(c.toLong, last)))
      Some("the request that minted the units was made too long ago to prove them")
    else if (!ZcPricing.underRentAge(pool.box.creationHeight.toLong, last)) Some("the pool box is too old to prove its units")
    else None

  /**
   * Why no offer buys units of a series on terms `t`, or None. The pool goes on lending after a purchase, so the unit rule
   * wants an auction in which a loan's collateral cannot be had for nothing, and loans made on a recent price. One that opens too high
   * keeps every buyer out until the lot is free, so its opening has a most as well.
   */
  def termsRefusal(t: ZcSeriesTerms): Option[String] =
    if (t.auctionOpeningBps != UnitOpeningBps || t.auctionFloorBps < LeastFloorBps)
      Some(s"its auction opens at ${t.auctionOpeningBps} bps and holds at ${t.auctionFloorBps} bps of the repayment, and offers ask " +
        s"for exactly $UnitOpeningBps and at least $LeastFloorBps")
    else if (t.auctionHalving < LeastHalving)
      Some(s"its auction's price halves in ${t.auctionHalving} blocks, and offers ask for at least $LeastHalving")
    else if (t.auctionExpiry < LeastExpiry || t.auctionFallback < LeastFallback)
      Some(s"its auction keeps its floor for ${t.auctionExpiry} blocks and its fallback takes ${t.auctionFallback}, and offers ask for " +
        s"at least $LeastExpiry and $LeastFallback")
    else if (t.oracleAge > MostOracleAge)
      Some(s"it lends on an oracle price up to ${t.oracleAge} blocks old, and offers ask for at most $MostOracleAge")
    else None

  /**
   * Why offer `o` buys no units of a series on terms `t` in a transaction whose script may run from height `first` on, or
   * None: the pool must ask of its loans what the offer does. Whoever misses a renewing pool's window stays for a cycle,
   * so the maturity after the next one must be within the offer's longest term too.
   */
  def offerRefusal(t: ZcSeriesTerms, o: ZcOffer, first: Long): Option[String] = {
    val bounds = ZcLoanBounds.of(o)
    val last = BigInt(t.maturity) + t.cycle - first
    if (t.reserve < bounds.reserve) Some(s"the series' liquidation reserve of ${t.reserve} is under the offer's ${bounds.reserve}")
    else if (t.floorBps < bounds.floorBps) Some(s"the series lends at a ${t.floorBps} bps collateral floor, under the offer's ${bounds.floorBps}")
    else if (t.oracleAge < bounds.maxAge) Some(s"the series' oracle age of ${t.oracleAge} blocks is under the offer's ${bounds.maxAge}")
    else if (last > ZcRules.maxBlocks(o)) Some(s"the units may stay in the series for $last blocks" +
      (if (t.renews) ", its next cycle included" else "") + s", over the offer's longest term of ${ZcRules.maxBlocks(o)}")
    else None
  }

  /** Why `loan` counts as nothing for an offer asking `bounds`, at oracle price `price`, or None. */
  def uncounted(loan: ZcSeriesLoan, bounds: ZcLoanBounds, price: Long): Option[String] = loan.bond match {
    case None => Some(loan.ended)
    case Some(bond) =>
      val b = ZcBondTerms.of(bond)
      if (b.payload.size < 2 || b.payload(0) < bounds.floorBps) Some("its own ratio is under the offer's floor")
      else if (b.payload(1) < bounds.maxAge) Some("its oracle age is under the offer's")
      else if (b.feeReserve < bounds.reserve) Some("its fee reserve is under the offer's")
      else if (!ZcRules.cover(b, price).exists(ZcPricing.atLeast(_, b.payload(0)))) Some("it is under its own ratio")
      else if (ZcPricing.reserveOverLimit(b.market, b.feeReserve, b.repayment, price))
        Some("its fee reserve is worth more than 5% of its repayment")
      else None
  }

  /** nanoERG a SigUSD pool still buys at `height`: none once its shortest loan no longer fits before maturity. */
  def refillGap(pool: ZcSeriesPool, height: Long): Long = {
    val t = pool.terms
    if (pool.market.tokenId.isEmpty || height >= t.maturity - t.minBlocks) 0L else math.max(0L, t.ergTarget - pool.ergHeld)
  }

  /** SigUSD a pool may still pay at `height` for the ERG it is short of, rounded down, at `price` nanoERG a dollar. */
  def refillCost(pool: ZcSeriesPool, height: Long, price: Long): BigInt =
    BigInt(refillGap(pool, height)) * 100 * (10000L + pool.terms.refillPremiumBps) / (BigInt(price) * 10000)

  /** nanoERG an ERG pool that renews may still pay whoever opens its withdrawal window. A SigUSD claim counts no ERG. */
  def windowFee(pool: ZcSeriesPool): Long = if (pool.market.tokenId.isEmpty && pool.terms.renews) pool.terms.sweepFee else 0L

  /** What an unsigned sort gets wrong: the unit rule compares ids as signed 256-bit numbers. */
  private def signed(id: String): BigInt = BigInt(org.bouncycastle.util.encoders.Hex.decode(id))

  /**
   * The claim units of `state` make for an offer asking `bounds`. Loans that do not count lower it, and stay shown. `height`
   * is at or under any the script may run at: what a refill can cost never grows with height.
   */
  def claim(state: ZcSeriesState, bounds: ZcLoanBounds, oracle: Option[ZcOracle], height: Long): Either[String, ZcUnitClaim] =
    oracle.toRight("no usable oracle").flatMap { or =>
      val pool = state.pool
      val judged = state.loans.map(l => l -> uncounted(l, bounds, or.price))
      val counted = judged.collect { case (ZcSeriesLoan(slot, Some(bond), _), scala.None) => slot -> bond }
        .sortBy { case (_, b) => signed(b.asset) }
      val others = judged.collect { case (l, Some(why)) => l.slot -> why }.sortBy { case (s, _) => signed(s.boxId) }
      // An ERG sweep returns the reserve counted and two box minimums beside each repayment
      val due = counted.map { case (s, _) =>
        BigInt(s.face) + (if (pool.market.tokenId.isEmpty) BigInt(s.reserve) + 2L * ZcBoxes.MinBox else BigInt(0)) }.sum
      val total = BigInt(pool.cash) - windowFee(pool) + due - refillCost(pool, height, or.price)
      if (total <= 0 || !total.isValidLong) Left("nothing the pool holds can be counted")
      else Right(ZcUnitClaim(pool, counted, others.map(_._1), others.map { case (s, why) => s.boxId -> why }, total.toLong))
    }

  /**
   * The least units worth selling at once: those that claim one raw unit of the pool's currency. A SigUSD series has a
   * million units to the cent, so fewer would round to nothing.
   */
  def lot(pool: ZcSeriesPool): Long = {
    val whole = BigInt(pool.cash) + pool.state(1)
    if (whole <= 0) 1L else ZcPricing.ceilDiv(BigInt(pool.supply), whole).max(1).toLong
  }
}
