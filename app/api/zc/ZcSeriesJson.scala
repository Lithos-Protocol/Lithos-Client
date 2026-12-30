package api.zc

import play.api.libs.json._
import transactions.batching.sigmafi.zc._

/**
 * The `/sigmafi/zc/series` records: a pool with its terms and loans, one loan's position, and an order resting for a pool.
 * Raw amounts are integer strings, in the pool's currency or in units, and rates are integer basis points.
 */
final class ZcSeriesJson(matcher: ZcMatcher, known: ZcKnown) {

  private val book = matcher.book
  private val h: Long = book.height.toLong
  private val json = new ZcJson(matcher, known)
  import json.str

  /** Whether pool `p` runs the rules this client knows, by what each decides. */
  private def rules(p: ZcSeriesPool): JsObject = {
    val standard = ZcSeries.standardRules(p.market)
    def one(hash: String, of: String): JsObject = Json.obj("hash" -> hash, "known" -> (hash == of))
    Json.obj("policy" -> one(p.rules.policy, standard.policy), "pricing" -> one(p.rules.pricing, standard.pricing),
      "settlement" -> one(p.rules.settlement, standard.settlement))
  }

  private def terms(t: ZcSeriesTerms): JsObject = Json.obj(
    "maturity" -> t.maturity, "cutoff" -> t.cutoff, "lendFrom" -> t.lendFrom, "minBlocks" -> t.minBlocks,
    "minDeposit" -> str(t.minDeposit), "minLoan" -> str(t.minLoan),
    "curve" -> Json.obj("baseBps" -> t.baseBps, "kinkBps" -> t.kinkBps, "kinkRateBps" -> t.kinkRateBps, "fullRateBps" -> t.fullRateBps,
      "capBps" -> t.capBps),
    "collateral" -> Json.obj("floorBps" -> t.floorBps, "oracleAge" -> t.oracleAge, "maxTokens" -> t.maxTokens),
    "reserveNanoErg" -> str(t.reserve), "loanCharge" -> str(t.loanCharge), "liquidationChargeBps" -> t.liquidationChargeBps,
    "fees" -> Json.obj("fillNanoErg" -> str(t.fillFee), "pullNanoErg" -> str(t.pullFee), "sweepNanoErg" -> str(t.sweepFee)),
    "auction" -> Json.obj("openingBps" -> t.auctionOpeningBps, "floorBps" -> t.auctionFloorBps, "fall" -> t.auctionFall, "hold" -> t.auctionHold,
      "fallback" -> t.auctionFallback),
    "refill" -> Json.obj("ergTargetNanoErg" -> str(t.ergTarget), "premiumBps" -> t.refillPremiumBps),
    "renews" -> t.renews, "cycle" -> t.cycle, "window" -> t.window, "windowEnd" -> (if (t.windowEnd > 0L) JsNumber(t.windowEnd) else JsNull),
    "longestLock" -> (if (t.renews) JsNumber(t.longestLock) else JsNull))

  /** Where the series stands: taking deposits, only lending, waiting for its last loans, or paying out. */
  private def phase(p: ZcSeriesPool): String =
    if (h + 1L < p.terms.cutoff) "deposits" else if (h + 1L < p.terms.maturity) "lending" else if (!p.empty) "settling" else "withdrawals"

  /** The live loans whose collateral the oracle prices under what they repay. */
  private def short(loans: Seq[(ZcSeriesSlot, ZcLoanState)]): Int = ZcLoanState.short(loans, book.currentOracle.map(_.price))

  private def shortNote(n: Int): String = s"$n live loans hold less oracle-priced collateral than they repay, and count in full in the price"

  /** What makes units of `p` worth less than its value says, which counts every loan in full. */
  def risks(p: ZcSeriesPool, loans: Seq[(ZcSeriesSlot, ZcLoanState)]): Seq[String] =
    ZcLoanState.depositDoubt(p, loans).toSeq ++ (short(loans) match {
      case 0 => Seq.empty
      case n => Seq(shortNote(n))
    })

  def record(open: ZcOpen[ZcSeriesPool], detail: Boolean): JsObject = {
    val p = open.record
    val loans = ZcLoanState.all(book, p)
    val standard = p.rules == ZcSeries.standardRules(p.market)
    val doubt = ZcLoanState.depositDoubt(p, loans).orElse(Some(short(loans)).filter(_ > 0).map(shortNote))
    val taking = standard && h + 1L < p.terms.cutoff
    val orders = book.seriesOrders.filter(o => o.record.unitId == p.unitId && o.record.market == p.market)
    def count(f: PartialFunction[ZcLoanState, Boolean]): Int = loans.count(l => f.applyOrElse(l._2, (_: ZcLoanState) => false))
    val base = Json.obj("seriesId" -> p.unitId, "code" -> ZcMetadata.seriesCode(p.slotToken), "poolBoxId" -> p.boxId, "market" -> p.market.name, "unitDecimals" -> ZcSeriesMath.unitDecimals(p.market),
      "pending" -> open.pending, "phase" -> phase(p), "terms" -> terms(p.terms), "rules" -> rules(p),
      "circulating" -> str(p.supply), "cash" -> str(p.cash), "ergHeldNanoErg" -> str(p.ergHeld),
      "value" -> str(ZcSeriesMath.value(p, h)),
      // What a whole unit is worth, in millionths of a raw unit of the currency, so a price needs no rounding here
      "unitPrice" -> Json.obj("scaled" -> str(ZcSeriesMath.scaledValue(p, math.min(h, p.terms.maturity)) *
        BigInt(10).pow(ZcSeriesMath.unitDecimals(p.market)) / p.supply), "scale" -> ZcSeriesMath.Scale.toLong),
      "lent" -> Json.obj("principal" -> str(p.principal), "repays" -> str(p.face), "bps" -> ZcSeriesMath.lentBps(p)),
      "loans" -> Json.obj("count" -> p.loans,
        "live" -> count { case ZcLoanState.Live(_) => true },
        "repaid" -> count { case ZcLoanState.Settled(v) => !v.liquidated },
        "liquidated" -> count { case ZcLoanState.Settled(v) => v.liquidated },
        "atAuction" -> count { case ZcLoanState.Auction => true },
        "cash" -> count { case ZcLoanState.Cash => true },
        "unknown" -> (count { case ZcLoanState.Unknown => true } + math.max(0L, p.loans - loans.size)),
        "underRepayment" -> short(loans)),
      "restingOrders" -> Json.obj("deposits" -> orders.count(_.record.deposit), "redemptions" -> orders.count(!_.record.deposit)),
      "deposits" -> Json.obj("open" -> taking, "safe" -> (taking && doubt.isEmpty), "reason" -> (
        if (!standard) Some("the series runs a rule this client does not know, so it cannot say what backs its loans or what they earn")
        else if (h + 1L >= p.terms.cutoff) Some(s"deposits stopped at height ${p.terms.cutoff}") else doubt)),
      "redemptions" -> Json.obj("open" -> (h >= p.terms.maturity), "whole" -> p.empty, "reason" -> (
        if (h < p.terms.maturity) Some(s"redemptions open at height ${p.terms.maturity}")
        else if (!p.empty) Some(s"${p.loans} loans are not swept yet; redeeming now gives them up") else None)),
      "warnings" -> risks(p, loans))
    if (!detail) base
    else base ++ Json.obj("positions" -> loans.sortBy(_._1.boxId).map { case (s, _) => position(s) },
      "orders" -> orders.sortBy(o => (-o.record.fee, o.boxId)).map(order))
  }

  private def stateName(s: ZcLoanState): String = s match {
    case ZcLoanState.Live(_) => "live"
    case ZcLoanState.Settled(v) => if (v.liquidated) "liquidated" else "repaid"
    case ZcLoanState.Auction => "atAuction"
    case ZcLoanState.Cash => "cash"
    case ZcLoanState.Unknown => "unknown"
  }

  /** One loan in a series' custody, with its lot's price now while its collateral is for sale. */
  def position(s: ZcSeriesSlot): JsObject = {
    val state = ZcLoanState.of(book, s)
    val sale = if (!s.auctioning) None else Some(ZcSeriesMath.sale(s, h) match {
      case Left(why) => Json.obj("priceNow" -> JsNull, "reason" -> why)
      case Right((kept, surplus)) =>
        val total = BigInt(kept) + surplus
        Json.obj("priceNow" -> str((total - ZcSeriesMath.held(s)).max(0)), "toSeries" -> str(kept), "toBorrower" -> str(surplus),
          "cashOnly" -> ZcSeriesMath.cashLot(s), "ends" -> ZcSeriesMath.auctionEnd(s))
    })
    val lot = if (!s.auctioning) None else Some(json.collateral(
      if (s.market.tokenId.isEmpty) 0L else math.max(0L, s.box.value - ZcBoxes.MinBox - s.sweepFee), ZcSeriesMath.lot(s)))
    Json.obj("boxId" -> s.boxId, "seriesId" -> s.unitId, "market" -> s.market.name, "state" -> stateName(state), "assetId" -> s.asset,
      "price" -> str(s.price), "repays" -> str(s.face), "owedAfterDefault" -> str(s.owed),
      "coverBps" -> (state match { case ZcLoanState.Live(b) => json.coverBps(ZcBondTerms.of(b)); case _ => None }),
      "auctionStart" -> (if (s.auctioning) Some(s.start) else None), "lot" -> lot, "sale" -> sale)
  }

  def order(o: ZcOpen[ZcSeriesIntent]): JsObject = {
    val i = o.record
    Json.obj("boxId" -> i.boxId, "seriesId" -> i.unitId, "market" -> i.market.name, "pending" -> o.pending, "mine" -> known.mine(i.ownerHash),
      "action" -> (if (i.deposit) "deposit" else "redeem"), "early" -> i.early, "amount" -> str(i.amount), "minimum" -> str(i.minimum),
      "feeNanoErg" -> str(i.fee), "expiry" -> i.expiry)
  }
}
