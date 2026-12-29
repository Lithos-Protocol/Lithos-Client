package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import sigmafi.zc.{ZcContracts, ZcExpr, ZcExpression, ZcKind, ZcMarket}

import scala.util.Try

/**
 * The terms a bond's liquidation rule and an offer's policy read: those of a live bond, or of the bond a fill of an
 * order would make (`prospect`), whose collateral is the order's box less its expiry fee. `principalErg` is R4(1):
 * the nanoERG a fill pays the borrower, which is the whole principal on an ERG bond. `feeReserve` is what whoever
 * liquidates the bond keeps.
 */
final case class ZcBondTerms(market: ZcMarket, repayment: Long, principalErg: Long, payload: IndexedSeq[Long],
                             liqHash: String, collateralErg: Long, collateral: Seq[NodeAsset], start: Long, maturity: Long,
                             feeReserve: Long = 0L)

object ZcBondTerms {
  def of(b: ZcBond): ZcBondTerms = ZcBondTerms(b.market, b.repayment, b.terms(1), b.terms.drop(7), b.liqHash,
    b.collateralErg, b.collateral, b.start, b.maturity, b.feeReserve)

  /** The bond a fill of `o` at `start` paying `principal` would make, with `feeReserve` from its lender. */
  def prospect(o: ZcOrder, start: Long, maturity: Long, principal: Long, feeReserve: Long = 0L): ZcBondTerms =
    ZcBondTerms(o.market, o.repayment, if (o.market.tokenId.isEmpty) principal else o.principalErg, o.payload, o.liqHash,
      o.box.value - o.expiryFee, o.box.assets, start, maturity, feeReserve)
}

/** What a liquidation can do with a bond at one height. */
sealed trait ZcLiquidation

/**
 * Anyone may settle the bond now. The vault gets `vaultErg` and `proceeds`; `back` is what the borrower gets, None when
 * nothing is due. `whole`: all the collateral goes to the lender. `from` is the first height this was allowed at from
 * maturity on, or the bond's start when the oracle allows it early.
 */
final case class ZcSettleNow(vaultErg: Long, proceeds: Seq[NodeAsset], back: Option[(Long, Seq[NodeAsset])],
                             whole: Boolean, from: Long) extends ZcLiquidation

/**
 * The collateral is up for sale: `price` in the loan's currency buys all of it, of which `debt` goes to the lender and
 * the rest to the borrower. Unsold at height `ends`, all of it goes to the lender.
 */
final case class ZcOnSale(price: Long, debt: Long, ends: Long) extends ZcLiquidation {
  def due: Long = price - debt
}

/** How a box's liquidation rule reads: the maturity auction alone, the oracle rule, or anything else. */
sealed abstract class ZcRule(val name: String)

object ZcRule {
  case object Maturity extends ZcRule("maturity")
  case object Oracle extends ZcRule("oracle")
  case object Other extends ZcRule("other")
}

/**
 * An offer as a match sees it: the box, and its capital and nanoERG after the fills a simulation already gave it. A
 * real box has `capital` and `value` as the box holds them.
 */
final case class ZcOfferState(offer: ZcOffer, capital: Long, value: Long) {
  def boxId: String = offer.boxId
  def market: ZcMarket = offer.market
}

object ZcOfferState {
  def of(o: ZcOffer): ZcOfferState = ZcOfferState(o, o.capital, o.box.value)
}

/**
 * zcs1's rules for quoting, checking and matching ZC boxes, ported from the reference CLI and exact to one raw unit.
 * Every function is pure: heights and the oracle are arguments. A refusal is a reason, never an exception; an
 * unquotable box answers `Left` with why. `height` is where the signer runs scripts; a transaction lands at
 * `height + 1` or later.
 */
object ZcRules {

  import ZcPricing._

  private def hashOf(e: ZcExpression, m: ZcMarket): String =
    ZcContracts.expression(e, if (e.perMarket) Some(m) else None).hash

  private lazy val auctionRule = ZcContracts.expression(ZcExpression.AuctionLiquidation, None)
  private lazy val oracleRule = ZcContracts.expression(ZcExpression.OracleLiquidation, None)

  /** The rule `liqHash` names. Both rules read the loan's currency from the bond, so one of each serves every market. */
  def rule(liqHash: String): ZcRule =
    if (liqHash == auctionRule.hash) ZcRule.Maturity
    else if (liqHash == oracleRule.hash) ZcRule.Oracle
    else ZcRule.Other

  /** The expression a liquidation under `liqHash` runs, or None for a rule this client does not know. */
  def ruleBytes(liqHash: String): Option[Array[Byte]] = rule(liqHash) match {
    case ZcRule.Maturity => Some(auctionRule.bytes)
    case ZcRule.Oracle => Some(oracleRule.bytes)
    case ZcRule.Other => None
  }

  /**
   * The oracle rule's (ratio bps, oldest oracle in blocks) from a borrower payload, when it can fire before maturity.
   * The rule reads any other value as never, so terms outside its range promise a protection that does not exist.
   */
  def oracleTerms(m: ZcMarket, payload: Seq[Long]): Option[(Long, Long)] = payload match {
    case Seq(ratio, age, _*) if m.hasOracle && ratio > 0L && age >= 1L && age <= MaxOracleAge => Some(ratio -> age)
    case _ => None
  }

  /** The bond's oracle terms, when its rule is the oracle rule and they let it fire before maturity. */
  def earlyTerms(b: ZcBondTerms): Option[(Long, Long)] =
    if (rule(b.liqHash) == ZcRule.Oracle) oracleTerms(b.market, b.payload) else None

  /** The bond's own early-liquidation ratio, when its rule can fire before maturity. */
  def ownRatio(b: ZcBondTerms): Option[Long] = earlyTerms(b).map(_._1)

  def cover(b: ZcBondTerms, price: Long): Option[(BigInt, BigInt)] =
    coverOf(b.market, b.collateralErg, b.collateral, b.repayment, price)

  /** Whether the bond's collateral is strictly below its own oracle ratio at `price`: anyone may liquidate it. */
  def belowOwnRatio(b: ZcBondTerms, price: Long): Boolean =
    ownRatio(b).exists(r => cover(b, price).exists { case (c, d) => c * 10000 < d * r })

  /** Whether a token is listed twice. Ergo allows such a box, and the SDK this client signs with does not. */
  def repeatsToken(tokens: Seq[NodeAsset]): Boolean = tokens.map(_.tokenId).distinct.size != tokens.size

  // ─── liquidations ──────────────────────────────────────────────────────────

  /** The maturity auction's opening in bps of the repayment, as the bond's rule reads it: held to 300% to 1,000%. */
  def auctionOpening(b: ZcBondTerms): Long = {
    val asked = if (rule(b.liqHash) == ZcRule.Oracle) b.payload.lift(3) else b.payload.headOption
    math.min(MaxAuctionOpening, math.max(MinAuctionOpening, asked.getOrElse(MinAuctionOpening)))
  }

  /**
   * What the bond's own rule allows at `height`, computed exactly as the contract does, or why it allows nothing.
   * `price` is the oracle's nanoERG per USD, which only an early liquidation reads; its freshness is the caller's.
   */
  def liquidationOf(b: ZcBondTerms, height: Long, price: Option[Long]): Either[String, ZcLiquidation] = {
    val erg = b.market.tokenId.isEmpty
    val owed = debtOf(b.repayment)
    val nano = BigInt(b.collateralErg)
    val ends = b.maturity + AuctionBlocks
    def whole(from: Long) = ZcSettleNow(b.collateralErg, b.collateral, None, whole = true, from)
    def held(id: Option[String]): BigInt = b.collateral.filter(t => id.contains(t.tokenId)).map(t => BigInt(t.amount)).sum
    // The vault's share: `units` of token `id` and `ergs`. The borrower gets the rest, unless it is ERG dust.
    def split(id: Option[String], units: BigInt, ergs: BigInt, from: Long): ZcSettleNow = {
      val rest = b.collateral.flatMap { t =>
        if (!id.contains(t.tokenId)) Some(t)
        else if (BigInt(t.amount) > units) Some(NodeAsset(t.tokenId, (BigInt(t.amount) - units).toLong)) else None
      }
      val proceeds = id.filter(_ => units > 0).map(NodeAsset(_, units.toLong)).toSeq
      if (rest.isEmpty && nano - ergs < ZcBoxes.MinBox) ZcSettleNow(b.collateralErg, proceeds, None, whole = false, from)
      else ZcSettleNow(ergs.toLong, proceeds, Some((nano - ergs).toLong -> rest), whole = false, from)
    }
    rule(b.liqHash) match {
      case ZcRule.Other => Left("the bond names a liquidation expression this client does not know")
      case ZcRule.Maturity if height < b.maturity =>
        Left(s"the bond matures at height ${b.maturity}; it can be liquidated from then on")
      case ZcRule.Oracle if height < b.maturity => price match {
        case _ if !b.market.hasOracle =>
          Left(s"no oracle prices ${b.market}, so the bond's rule waits for maturity, height ${b.maturity}")
        case _ if oracleTerms(b.market, b.payload).isEmpty =>
          Left(s"the bond has no oracle terms its rule accepts; it can be liquidated from maturity, height ${b.maturity}")
        case None => Left("the oracle price is needed before maturity")
        case Some(p) if !belowOwnRatio(b, p) =>
          Left(s"the bond is at ${cover(b, p).map(ratioBps).getOrElse(0L)} bps, not below its ${b.payload.head}; " +
            s"it can be liquidated at maturity, height ${b.maturity}")
        case Some(p) =>
          val usd = Some(ZcContracts.SigUsdId)
          val have = held(usd)
          if (nano * 100 + have * p < owed * (if (erg) BigInt(100) else BigInt(p))) Right(whole(b.start))
          else if (erg) Right(split(usd, if (nano >= owed) 0 else ceilDiv((owed - nano) * 100, p), nano.min(owed), b.start))
          else {
            val units = have.min(owed)
            Right(split(usd, units, ceilDiv((owed - units) * p, 100).max(ZcBoxes.MinBox), b.start))
          }
      }
      case _ =>
        val have = if (erg) nano else held(b.market.tokenId)
        val elapsed = height - b.maturity
        val nothingToSell = b.collateral.forall(t => b.market.tokenId.contains(t.tokenId)) && (erg || nano <= ZcBoxes.MinBox)
        if (have >= owed)
          Right(split(b.market.tokenId, if (erg) 0 else owed, if (erg) owed else ZcBoxes.MinBox, b.maturity))
        else if (nothingToSell) Right(whole(b.maturity))
        else if (elapsed >= AuctionBlocks) Right(whole(ends))
        else {
          val opening = auctionOpening(b)
          val fallen = BigInt(opening) * AuctionBlocks - BigInt(opening - 10000L - ChargeBps) * elapsed
          val target = ceilDiv(BigInt(b.repayment) * fallen, BigInt(10000L) * AuctionBlocks).max(owed)
          if (!target.isValidLong) Left("the auction price is outside the supported amount range")
          else Right(ZcOnSale(target.toLong, owed.toLong, ends))
        }
    }
  }

  /**
   * [[liquidationOf]] for a transaction signed at `height` and landing at `landing`, with the oracle it has to read, if
   * any. An early liquidation needs an oracle fresh at `landing`, and `landing` still before maturity: at maturity the
   * auction applies and the split would be refused.
   */
  def liquidationFor(b: ZcBondTerms, height: Long, landing: Long,
                     oracle: Option[ZcOracle]): Either[String, (ZcLiquidation, Option[ZcOracle])] =
    if (height >= b.maturity || earlyTerms(b).isEmpty) liquidationOf(b, height, None).map(_ -> None)
    else if (landing >= b.maturity) Left(s"the bond matures at height ${b.maturity}, before this could land")
    else oracle match {
      case None => Left("no usable oracle")
      case Some(o) if landing - o.box.creationHeight > b.payload(1) =>
        Left(s"the oracle price is from height ${o.box.creationHeight}, older than the bond's ${b.payload(1)} blocks")
      case Some(o) => liquidationOf(b, height, Some(o.price)).map(_ -> Some(o))
    }

  /** Whether `oracle` is fresh enough for an age limit of `age` blocks at a landing height of `height + 1`. */
  def fresh(oracle: ZcOracle, age: Long, height: Long): Boolean = height + 1L - oracle.box.creationHeight <= age

  // ─── orders ────────────────────────────────────────────────────────────────

  def yieldOrder(o: ZcOrder): Boolean = o.market.hasOracle && o.pricingHash.contains(hashOf(ZcExpression.YieldOrderPricing, o.market))
  def curveOrder(o: ZcOrder): Boolean = o.market.hasOracle && o.pricingHash.contains(hashOf(ZcExpression.CurveOrderPricing, o.market))
  def window(o: ZcOrder): Boolean = o.mode == 2L
  def onClose(o: ZcOrder): Boolean = o.mode == 1L

  /** A window order's durations from the start: R4(3) the least, R9(0) the most. */
  def orderWindow(o: ZcOrder): Option[(Long, Long)] =
    if (!window(o) || o.pricingTerms.isEmpty) None else Some(o.terms(3) -> o.pricingTerms.head)

  /** A curve order's curve: R9 = (most duration, most yield, then `(bps, blocks)` points). */
  def borrowCurve(o: ZcOrder): Option[BorrowCurve] =
    if (!curveOrder(o) || o.pricingTerms.size < 2 || o.pricingTerms.size % 2 != 0) None
    else Some(BorrowCurve(o.pricingTerms(1), pairs(o.pricingTerms.drop(2))))

  /** A yield order's two points: R9 = (start height, start yield, end height, end yield). */
  def yieldLine(o: ZcOrder): Option[YieldLine] =
    if (!yieldOrder(o) || o.pricingTerms.size != 4) None
    else Some(YieldLine(o.pricingTerms(0), o.pricingTerms(1), o.pricingTerms(2), o.pricingTerms(3)))

  /** The fill guard's least ratio, at payload index 2, when the order carries the guard. */
  def fillRatio(o: ZcOrder): Option[Long] = o.guardHash.flatMap(_ => o.payload.lift(2))

  /** zcs1's default maturity for a wallet filling a window order: the earliest grid height in it, else its shortest. */
  def defaultWindowMaturity(o: ZcOrder, start: Long): Option[Long] =
    orderWindow(o).map { case (lo, hi) => gridBetween(start + lo, start + hi).headOption.getOrElse(start + lo) }

  /**
   * The maturity a fill at `start` gives the bond: the fixed height, the start plus an on-close duration, or for a
   * window order `chosen` (by default zcs1's), which must lie in the window.
   */
  def orderMaturity(o: ZcOrder, start: Long, chosen: Option[Long] = None): Either[String, Long] =
    if (window(o)) orderWindow(o) match {
      case None => Left("the window order has no most duration")
      case Some((lo, hi)) =>
        val m = chosen.orElse(defaultWindowMaturity(o, start)).get
        if (m - start < lo || m - start > hi) Left(s"maturity $m is outside the window ${start + lo} to ${start + hi}")
        else Right(m)
    } else {
      val fixed = if (onClose(o)) Try(Math.addExact(start, o.terms(3))).toOption else Some(o.terms(3))
      fixed match {
        case None => Left("the order's duration overflows")
        case Some(f) if chosen.exists(_ != f) => Left(s"only a window order lets the lender choose; this one matures at $f")
        case Some(f) => Right(f)
      }
    }

  /** The least principal at a landing height `at`, before fees, for a fill at `start` with `maturity`. */
  def orderPrincipal(o: ZcOrder, at: Long, maturity: Long): Either[String, Long] =
    if (!o.priced) Right(o.principal)
    else if (!yieldOrder(o) && !curveOrder(o)) Left("the order names an unknown pricing expression")
    else if (maturity <= at) Left("no blocks left to maturity")
    else {
      val price =
        if (curveOrder(o)) borrowCurve(o).filter(_.valid).map(_.price(o.repayment, maturity - at))
        else yieldLine(o).filter(_.valid).map(_.price(o.repayment, 1L, 1L, maturity - at, at))
      price match {
        case None => Left("the order's pricing terms are invalid")
        case Some(p) =>
          val result = p.max(BigInt(o.principal))
          if (result <= 0 || !result.isValidLong) Left("the priced principal is out of range") else Right(result.toLong)
      }
    }

  /** The principal a fill pays: the most the order asks at any landing height from `height` to three blocks on. */
  def resolvePrincipal(o: ZcOrder, height: Long, maturity: Long): Either[String, Long] =
    (0L to QuoteBlocks).foldLeft[Either[String, Long]](Right(0L)) { (acc, d) =>
      for (best <- acc; p <- orderPrincipal(o, height + d, maturity)) yield math.max(best, p)
    }

  /**
   * Why no fill of `o` can be built now, or None: the CLI's own checks before any offer or guard. A window order is
   * checked at `chosen` when the lender names a maturity, else at zcs1's default.
   */
  def orderRefusal(o: ZcOrder, height: Long, chosen: Option[Long] = None): Option[String] = {
    val windowIssue =
      if (window(o)) {
        if (!o.priced || !curveOrder(o)) Some("a window order not priced by CurveOrder_Pricing")
        else orderWindow(o) match {
          case Some((lo, hi)) if lo >= 30L && hi >= lo => None
          case _ => Some("the window order's window is malformed")
        }
      } else if (o.priced && curveOrder(o) && o.pricingTerms.isEmpty) Some("the curve order has no pricing terms")
      else None
    // A rule that promises an early liquidation it can never make, or that no batcher of this market will price.
    lazy val oracleRuleIssue = rule(o.liqHash) match {
      case ZcRule.Oracle if !o.market.hasOracle => Some(s"no oracle prices ${o.market}, so the order's oracle rule never fires before maturity")
      case ZcRule.Oracle if oracleTerms(o.market, o.payload).isEmpty => Some("the order's oracle rule has terms that never fire before maturity")
      case _ => None
    }
    lazy val oneAsset = o.market.tokenId match {
      case None => o.principalTokens.isEmpty && o.principalErg > 0L && o.terms(2) <= o.repayment
      case Some(id) => o.principalTokens.map(_.tokenId) == Seq(id) && o.principalErg <= ZcBoxes.MinBox &&
        o.terms(2) <= ZcBoxes.MinBox
    }
    windowIssue
      .orElse(if (o.priced && (o.policies != 2 || !o.pricingHash.exists(_.length == 64) ||
        o.guardHash.exists(_.length != 64) || o.pricingTerms.size > 64)) Some("the priced order has malformed policy commitments")
        else None)
      .orElse(if (o.priced) orderMaturity(o, height, chosen).flatMap(m => orderPrincipal(o, height + QuoteBlocks, m)).left.toOption
        else orderMaturity(o, height, chosen).left.toOption)
      .orElse(if (!oneAsset) Some(s"the order does not lend and repay in ${o.market} alone") else None)
      .orElse(if (o.repayment <= 0L || o.terms(2) <= 0L || o.principalErg < 0L) Some("the order has invalid amounts") else None)
      .orElse(if (o.mode != 0L && o.mode != 1L && !(o.mode == 2L && o.priced)) Some("unknown maturity mode") else None)
      .orElse(if (o.expiryFee < MinBatchingFee || o.expiryFee > o.box.value - ZcBoxes.MinBox)
        Some("the expiry fee is out of bounds") else None)
      .orElse(if (height + 1L >= o.expiry) Some(s"the order expired at ${o.expiry}") else None)
      .orElse(if (onClose(o) && o.terms(3) < 30L) Some("the duration is under 30 blocks") else None)
      .orElse(if (o.mode == 0L && o.terms(3) <= height + 2L) Some(s"the order matures at ${o.terms(3)}, too close to fill")
        else None)
      .orElse(if (repeatsToken(o.box.assets)) Some("the order's collateral lists a token twice") else None)
      .orElse(oracleRuleIssue)
      .orElse(if (o.guardHash.isDefined && !o.market.hasOracle) Some(s"no oracle prices ${o.market}, so the order's fill guard cannot pass")
        else None)
  }

  /** The longest borrower script an order of `m` fills for: the bond's own, so a settlement can always pay it in one box. */
  def longestBorrower(m: ZcMarket): Int = ZcContracts.script(ZcKind.Bond, Some(m)).contract.propBytes.length

  /** Why an order of `m` cannot be filled for a borrower whose script is `bytes` long, or None. */
  def borrowerRefusal(m: ZcMarket, bytes: Int): Option[String] =
    if (bytes <= longestBorrower(m)) None
    else Some(s"the borrower's script is $bytes bytes, over the ${longestBorrower(m)} the order's contract fills for")

  /** Why a claim on `bond` should not be bought by hand, or None: a rule or collateral that may leave its holder nothing. */
  def claimRefusal(bond: ZcBondTerms): Option[String] =
    if (rule(bond.liqHash) == ZcRule.Other) Some("the bond names a liquidation expression this client does not know")
    else if (repeatsToken(bond.collateral)) Some("the bond's collateral lists a token twice, which common wallets cannot sign for")
    else None

  /**
   * Why the order's fill guard would refuse a fill making `bond`, or None when it has none or would pass. The guard must
   * be the market's, its terms whole, and the confirmed oracle fresh enough with the bond's cover at the guard's ratio.
   */
  def guardRefusal(o: ZcOrder, bond: ZcBondTerms, oracle: Option[ZcOracle], height: Long): Option[String] =
    o.guardHash.flatMap { hash =>
      val p = o.payload
      if (!o.market.hasOracle || hash != hashOf(ZcExpression.FillGuard, o.market)) Some("the order names an unknown fill guard")
      else if (p.size < 3 || p(0) <= 0L || p(2) < p(0) || p(1) < 1L || p(1) > MaxOracleAge)
        Some("the order's fill guard terms are malformed")
      else oracle match {
        case None => Some("no usable oracle")
        case Some(or) if !fresh(or, p(1), height) => Some(s"the oracle is older than the order's ${p(1)} blocks")
        case Some(or) if !cover(bond, or.price).exists(atLeast(_, p(2))) => Some("under the order's fill guard")
        case _ => None
      }
    }

  // ─── auctions ──────────────────────────────────────────────────────────────

  /**
   * What to read before splitting a bond of `market` into shares with `auction`, or None. A token loan's collateral was already offered
   * down to the debt when it matured, so a vault that auctions it again can sell it for less than its holders would get in kind.
   */
  def sharesWarning(market: ZcMarket, auction: Option[ZcMetadata.Auction]): Option[String] =
    auction.filterNot(_ => market.hasOracle).map { a =>
      val unsold = "if the loan defaults and nobody buys its collateral at maturity, this vault"
      val again = s"all of it again, from ${ZcMetadata.percent(a.openingBps)}% down to ${ZcMetadata.percent(a.floorBps)}% of the " +
        "repayment, so shareholders can get less than the collateral is worth"
      if (a.selective) s"$unsold pays it in kind. But if any item is under ${a.threshold} raw units, such as an NFT, it can auction $again. A plain vault never auctions"
      else s"$unsold auctions $again. A selective vault pays in kind unless an item is too thin to split"
    }

  /** A lot's terms: 1 ≤ floor ≤ opening, a fall of at least one block, ending by the expiry. */
  def lotValid(l: ZcLot): Boolean = {
    val Seq(opening, floor, start, end, expiry, _) = l.terms.take(6)
    floor >= 1L && floor <= opening && start >= 0L && start < end && end <= expiry
  }

  /** The least a lot sells for at `height`: the opening, falling in a straight line to the floor, rounded up. */
  def lotPrice(l: ZcLot, height: Long): Long = {
    val Seq(opening, floor, start, end, _, _) = l.terms.take(6)
    val at = height.max(start).min(end)
    val span = BigInt(end) - BigInt(start)
    if (span <= 0) opening
    else {
      val owed = BigInt(opening) * span - (BigInt(opening) - BigInt(floor)) * (BigInt(at) - BigInt(start))
      ((owed + span - 1) / span).max(BigInt(0)).min(BigInt(Long.MaxValue)).toLong
    }
  }

  def lotRefundFee(l: ZcLot): Long = l.terms(5)

  /** A Dutch vault's currency: None for ERG, else the token R8 names. */
  def vaultCurrency(v: ZcShareVault): Option[String] =
    v.currency.filter(_.length == 32).map(org.bouncycastle.util.encoders.Hex.toHexString)

  /** Whether the vault's auction is open: a pulled Dutch vault in state 1 (floor) or 4 (excess). */
  def auctionOpen(v: ZcShareVault): Boolean =
    v.dutch && !v.holding && v.auction.size >= 7 && v.auction(3) >= 1L &&
      (v.state.contains(1.toByte) || v.state.contains(4.toByte))

  def excessAuction(v: ZcShareVault): Boolean = auctionOpen(v) && v.state.contains(4.toByte)

  def threshold(v: ZcShareVault): Long = v.auction(5)

  /** The first height holders may claim an unsold lot in kind: a floor auction's expiry, or an excess fall's end. */
  def claimableFrom(v: ZcShareVault): Long = {
    val sum = BigInt(v.auction(6)) + BigInt(if (excessAuction(v)) v.auction(3) else v.auction(4))
    sum.max(BigInt(0)).min(BigInt(Long.MaxValue)).toLong
  }

  /** What the vault holds of its currency now. */
  def currencyHeld(v: ZcShareVault): Long =
    vaultCurrency(v).fold(v.box.value)(id => v.box.assets.drop(1).filter(_.tokenId == id).map(_.amount).sum)

  /**
   * The least currency a floor auction's vault must hold after a sale at `at`, rounded up. None past a Long: no
   * buyer could pay it.
   */
  def lotTarget(v: ZcShareVault, at: Long): Option[Long] = {
    val Seq(repayment, opening, floor, length, _, _, began) = v.auction.take(7)
    if (length < 1L || repayment <= 0L) Some(0L)
    else {
      val since = (BigInt(at) - BigInt(began)).max(BigInt(0)).min(BigInt(length))
      val num = BigInt(repayment) * (BigInt(opening) * BigInt(length) - (BigInt(opening) - BigInt(floor)) * since)
      val den = BigInt(10000) * BigInt(length)
      Some((num + den - 1) / den).map(_.max(BigInt(0))).filter(_.isValidLong).map(_.toLong)
    }
  }

  /** What an excess auction's buyer adds at `at`, rounded up; None once the fall has ended. */
  def excessPrice(v: ZcShareVault, at: Long): Option[Long] = {
    val Seq(repayment, opening, _, length, _, _, began) = v.auction.take(7)
    if (length < 1L || repayment <= 0L || opening <= 0L) None
    else {
      val since = (BigInt(at) - BigInt(began)).max(BigInt(0))
      if (since >= BigInt(length)) None
      else {
        val num = BigInt(repayment) * BigInt(opening) * (BigInt(length) - since)
        val den = BigInt(10000) * BigInt(length)
        val p = (num + den - 1) / den
        if (p <= 0 || !p.isValidLong) None else Some(p.toLong)
      }
    }
  }

  /** The lot tokens an excess sale leaves for pro rata claims: those at or above the in-kind threshold. */
  def keptBySale(v: ZcShareVault): Seq[NodeAsset] =
    if (!excessAuction(v)) Seq.empty
    else v.box.assets.drop(1).filter(t => !vaultCurrency(v).contains(t.tokenId) && t.amount >= threshold(v))

  /** Whether a sale leaves a token currency's nanoERG in the vault: an excess sale does, unless it is thin. */
  def saleKeepsErg(v: ZcShareVault): Boolean =
    excessAuction(v) && vaultCurrency(v).isDefined && v.box.value - ZcBoxes.MinBox >= threshold(v)

  // ─── asks ──────────────────────────────────────────────────────────────────

  def guardedAsk(a: ZcAsk): Boolean = a.market.hasOracle && a.pricingHash.contains(hashOf(ZcExpression.GuardedYieldPricing, a.market))

  def yieldAsk(a: ZcAsk): Boolean =
    guardedAsk(a) || (a.market.hasOracle && a.pricingHash.contains(hashOf(ZcExpression.YieldAskPricing, a.market)))

  def wholeUnits(a: ZcAsk): Long = if (a.priced) a.terms(4) else 1L

  /** A yield ask's two points, R5(5..8). */
  def askLine(a: ZcAsk): Option[YieldLine] =
    if (!yieldAsk(a) || a.terms.size < 9) None else Some(YieldLine(a.terms(5), a.terms(6), a.terms(7), a.terms(8)))

  /** A guarded ask's (least cover bps, oracle age), R5(9..10). */
  def saleGuard(a: ZcAsk): Option[(Long, Long)] =
    if (!guardedAsk(a) || a.terms.size < 11) None else Some(a.terms(9) -> a.terms(10))

  /** The fixed price (a sale order's price, a priced ask's floor) of `units` raw units, rounded up. */
  def fixedPrice(a: ZcAsk, units: Long): BigInt = (BigInt(units) * a.terms(0) + a.terms(1) - 1) / a.terms(1)

  /**
   * What a buyer pays for `units` now: a sale order's fixed price, or a priced ask's most over the next three blocks
   * against `bond`, the live bond its R7 names, never under its floor.
   */
  def askPrice(a: ZcAsk, units: Long, bond: Option[ZcBondTerms], height: Long): Either[String, Long] =
    if (!a.priced) {
      val p = fixedPrice(a, units)
      if (p <= 0 || !p.isValidLong) Left("the ask price is out of range") else Right(p.toLong)
    } else if (!yieldAsk(a)) Left("the ask names an unknown pricing expression")
    else bond match {
      case None => Left("the bond the ask prices is not live")
      case Some(b) => askLine(a).filter(_.valid) match {
        case None => Left("the ask's yield terms are invalid")
        case Some(_) if wholeUnits(a) < 1L || wholeUnits(a) > 1000000000L => Left("invalid units per bond")
        case Some(_) if b.maturity <= height + QuoteBlocks => Left("no blocks left to maturity")
        case Some(line) =>
          val raw = (0L to QuoteBlocks).map(d => line.price(b.repayment, units, wholeUnits(a), b.maturity - (height + d),
            height + d)).max
          val owed = raw.max(fixedPrice(a, units))
          if (owed <= 0 || !owed.isValidLong) Left("the ask price is out of range") else Right(owed.toLong)
      }
    }

  /** Why the ask's sale guard would refuse a sale of `bond`'s claim now, or None. */
  def saleGuardRefusal(a: ZcAsk, bond: ZcBondTerms, oracle: Option[ZcOracle], height: Long): Option[String] =
    if (!guardedAsk(a)) None
    else saleGuard(a) match {
      case None => Some("the ask's sale guard terms are malformed")
      case Some((minBps, age)) if minBps <= 0L || age < 1L || age > MaxOracleAge =>
        Some("the ask's sale guard terms are malformed")
      case Some((minBps, age)) => oracle match {
        case None => Some("no usable oracle")
        case Some(or) if !fresh(or, age, height) => Some(s"the oracle is older than the ask's $age blocks")
        case Some(or) if !cover(bond, or.price).exists(atLeast(_, minBps)) => Some("under the seller's sale guard")
        case _ => None
      }
    }

  /** Why buying `units` from the ask cannot happen now, or None. */
  def fillRefusal(a: ZcAsk, units: Long, height: Long): Option[String] =
    if (height + 1L >= a.expiry) Some(s"the ask expired at ${a.expiry}")
    else if (minFill(a) < 1L) Some(s"the ask's least fill ${minFill(a)} is invalid")
    else if (units < 1L || units > a.token.amount) Some(s"the ask holds ${a.token.amount}")
    else if (units < minFill(a) && units != a.token.amount) Some(s"under the ask's least fill of ${minFill(a)}")
    else None

  def minFill(a: ZcAsk): Long = a.terms(2)

  // ─── offers ────────────────────────────────────────────────────────────────

  def offerCurve(o: ZcOffer): YieldCurve = YieldCurve(o.terms(0), o.curve)
  def minBlocks(o: ZcOffer): Long = o.terms(1)
  def maxBlocks(o: ZcOffer): Long = o.terms(2)
  def batcherFee(o: ZcOffer): Long = o.terms(3)
  def feeReserve(o: ZcOffer): Long = o.terms(4)
  def floorBps(o: ZcOffer): Long = o.terms(5)
  def minPrice(o: ZcOffer): Long = o.terms(7)
  def maxAge(o: ZcOffer): Long = o.terms(8)
  def token(o: ZcOffer): Boolean = o.market.tokenId.isDefined
  def originalCapital(s: ZcOfferState): Long = if (token(s.offer)) s.offer.terms(11) else s.value
  def spendBudget(o: ZcOffer): Long = if (token(o)) o.terms(12) else 0L
  def minFillBps(o: ZcOffer): Long = if (token(o)) o.terms(13) else 0L
  def rewardBudget(o: ZcOffer): Long = if (token(o)) o.terms(14) else 0L
  def buysShares(o: ZcOffer): Boolean = o.terms(10) > 0L
  def delivers(o: ZcOffer): Boolean = o.fractional.nonEmpty

  /**
   * Whether a Dutch share request's terms (shares, pull fee, mint fee, opening, floor, length, expiry, threshold) carry
   * an auction zcs1 lets a request make: `0 <= floor <= opening <= 1,000,000` bps and `1 <= length <= expiry <=
   * 1,000,000` blocks.
   */
  def auctionTermsValid(terms: Seq[Long]): Boolean = terms.size >= 8 && {
    val Seq(opening, floor, length, expiry) = terms.slice(3, 7)
    floor >= 0L && floor <= opening && opening <= 1000000L && length >= 1L && length <= expiry && expiry <= 1000000L
  }

  /** Whether `o` delivers what it buys into a Dutch or Selective share mint, whose vault is a Dutch vault. */
  def deliversDutch(o: ZcOffer): Boolean = delivers(o) &&
    org.bouncycastle.util.encoders.Hex.toHexString(o.mintHash) ==
      ZcContracts.script(ZcKind.DutchAuctionMint, Some(o.market)).treeHash

  /** Whether `o`'s delivery settings (if delivering into a share mint) are well-formed and name a pinned mint script. */
  def deliveryValid(o: ZcOffer): Boolean =
    if (!delivers(o)) true
    else {
      val targetHex = org.bouncycastle.util.encoders.Hex.toHexString(o.mintHash)
      val isFrac = targetHex == ZcContracts.script(ZcKind.FractionalMint, None).treeHash
      val isDutch = targetHex == ZcContracts.script(ZcKind.DutchAuctionMint, Some(o.market)).treeHash
      val needed = if (isDutch) 8 else 3
      (isFrac || isDutch) && o.fractional.size == needed && o.metadata.size == 3 &&
        o.fractional(0) >= 1L && o.fractional(0) <= 1000000000L &&
        o.fractional(1) >= MinBatchingFee && o.fractional(2) >= MinBatchingFee &&
        deliveryErgBig(o, shares = false).isValidLong
    }

  /** Whether `o`'s collateral policy commitment equals its market's pinned `CollateralPolicy` expression hash. */
  def policyValid(o: ZcOffer): Boolean = o.policyHash == hashOf(ZcExpression.CollateralPolicy, o.market)

  /** The unit rule of market `m`, by which an offer buys units of series pools on the standard rules. */
  def unitRule(m: ZcMarket): ZcExpr = ZcContracts.expression(ZcExpression.SeriesUnitClaim, Some(m))

  /** Whether `o` buys units of series pools: None when it names a unit rule this client does not know. */
  def pooledUnits(o: ZcOffer): Option[Boolean] = o.unitRule match {
    case None => Some(false)
    case Some(hash) if hash == unitRule(o.market).hash => Some(true)
    case _ => None
  }

  /** The batcher's reward for a fill at `price`: an ERG offer's fee, or a token offer's share of its reward budget. */
  def fillFee(s: ZcOfferState, price: Long): Long =
    if (!token(s.offer)) batcherFee(s.offer)
    else {
      val orig = originalCapital(s)
      val budget = rewardBudget(s.offer)
      if (orig <= 0L || budget <= 0L || price <= 0L || price > orig) 0L else (BigInt(budget) * price / orig).toLong
    }

  /** Exact BigInt nanoERG funding a fill's delivery (never overflows Long). */
  def deliveryErgBig(o: ZcOffer, shares: Boolean): BigInt =
    if (!delivers(o) || shares) BigInt(ZcBoxes.MinBox)
    else {
      val pull = BigInt(o.fractional.lift(1).getOrElse(0L))
      val mint = BigInt(o.fractional.lift(2).getOrElse(0L))
      BigInt(2L * ZcBoxes.MinBox) + pull + mint
    }

  /**
   * The nanoERG funding a fill's delivery: one box minimum for shares or a unit to the owner, or a unit delivered into
   * the share mint request the offer names, with that request's two box minimums and its pull and mint fees.
   */
  def deliveryErg(o: ZcOffer, shares: Boolean): Long =
    deliveryErgBig(o, shares).max(BigInt(ZcBoxes.MinBox)).min(BigInt(Long.MaxValue)).toLong

  /** What the offer pays per fill: the price, plus the batcher fee on an ERG offer. */
  def cost(s: ZcOfferState, price: Long): BigInt =
    if (token(s.offer)) BigInt(price) else BigInt(price) + fillFee(s, price)

  /**
   * The last height a fill built at `height` may land at and still be checked: `late` blocks after the next, for a
   * broadcast that a miner may take later, never at or past the offer's expiry.
   */
  private def lastLanding(o: ZcOffer, height: Long, late: Long): Long =
    math.max(height + 1L, math.min(height + 1L + late, o.expiry - 1L))

  /**
   * Why the offer would refuse paying `price` for `units` of `whole` of `bond`, or None: expiry, its window, least
   * price, the yield test, capital, the box minimum an ERG offer keeps, a token offer's budgets, a Dutch vault's token
   * limit, the policy at the oracle, and zcs1's refusal of a bond under its own ratio. `primary` is a new bond from an
   * order; `shares` a share purchase. The window and the yield must hold at every height up to `late` blocks on.
   */
  def offerRefusal(s: ZcOfferState, bond: ZcBondTerms, price: Long, units: Long, whole: Long, oracle: Option[ZcOracle],
                   height: Long, primary: Boolean = false, shares: Boolean = false,
                   ignoreYield: Boolean = false, late: Long = 0L): Option[String] = {
    val o = s.offer
    lazy val coverNow = oracle.flatMap(p => cover(bond, p.price))
    if (height + 1L >= o.expiry) Some(s"the offer expired at ${o.expiry}")
    else if (!policyValid(o)) Some("the offer names an unknown collateral policy")
    else if (feeReserve(o) < 0L || !deliveryValid(o)) Some("the offer's reserve or delivery terms are invalid")
    else termsRefusal(s, "bond", bond.market, bond.repayment, bond.maturity, price, units, whole,
      deliveryErgBig(o, shares) + (if (primary) BigInt(feeReserve(o)) else BigInt(0)) +
        (if (!token(o)) BigInt(0) else if (primary) BigInt(bond.principalErg) else BigInt(ZcBoxes.MinBox)),
      height, ignoreYield, late).orElse {
      if (bond.collateral.size > ZcSizing.MaxCollateralTokens)
        Some(s"the bond holds ${bond.collateral.size} collateral tokens, over the ${ZcSizing.MaxCollateralTokens} the offer's policy takes")
      else if (repeatsToken(bond.collateral)) Some("the bond's collateral lists a token twice, which the offer's policy refuses")
      else if (!primary && bond.feeReserve < feeReserve(o))
        Some(s"the bond's fee reserve ${bond.feeReserve} is under the ${feeReserve(o)} the offer names")
      else if (rule(bond.liqHash) != ZcRule.Oracle) Some("the bond's rule is not the oracle rule")
      else if (bond.payload.size < 2 || bond.payload(0) < floorBps(o) || bond.payload(1) < maxAge(o) ||
        bond.payload(1) > MaxOracleAge) Some("the bond's ratio or oracle age is under the offer's")
      else if (oracle.isEmpty) Some("no usable oracle")
      else if (!fresh(oracle.get, maxAge(o), height)) Some(s"the oracle is older than the offer's ${maxAge(o)} blocks")
      else if (!coverNow.exists(atLeast(_, floorBps(o)))) Some("the collateral is under the offer's floor")
      else if (belowOwnRatio(bond, oracle.get.price)) Some("the bond is under its own ratio: liquidate it instead")
      else if (reserveOverCharge(bond.market, if (primary) feeReserve(o) else bond.feeReserve, bond.repayment, oracle.get.price))
        Some("the bond's fee reserve is worth more than the 5% charge on its repayment")
      else None
    }
  }

  /**
   * Why the offer would refuse paying `price` for `units` of the series behind `claim`, or None. The claim was proven at
   * this offer's own bounds, so what is left is the offer's rule, its oracle and its terms. Units go straight to the
   * owner, whatever the offer does with a bond unit.
   */
  def unitRefusal(s: ZcOfferState, claim: ZcUnitClaim, price: Long, units: Long, oracle: Option[ZcOracle], height: Long,
                  ignoreYield: Boolean = false, late: Long = 0L): Option[String] = {
    val o = s.offer
    unitRuleRefusal(o)
      .orElse(if (oracle.exists(fresh(_, maxAge(o), height))) None else Some(s"no oracle under the offer's ${maxAge(o)} blocks"))
      .orElse(termsRefusal(s, "series", claim.pool.market, claim.repayment, claim.maturity, price, units, claim.pool.supply,
        BigInt(ZcBoxes.MinBox) + (if (token(o)) ZcBoxes.MinBox else 0L), height, ignoreYield, late))
  }

  /** Why `o` buys no units of any series, or None when it names the unit rule this client knows. */
  def unitRuleRefusal(o: ZcOffer): Option[String] = pooledUnits(o) match {
    case Some(true) => None
    case Some(false) => Some("the offer buys no units of series pools")
    case None => Some("the offer names an unknown unit rule")
  }

  /**
   * Why the offer's own terms would refuse paying `price` for `units` of `whole` units of a claim, `what`, on `repayment`
   * at `maturity`. `beside` is the nanoERG a fill takes out beside the batcher fee and an ERG price: the delivery, and a
   * new bond's reserve or a token payment's box.
   */
  private def termsRefusal(s: ZcOfferState, what: String, market: ZcMarket, repayment: Long, maturity: Long, price: Long,
                           units: Long, whole: Long, beside: BigInt, height: Long, ignoreYield: Boolean,
                           late: Long): Option[String] = {
    val o = s.offer
    val at = height + 1L
    val last = lastLanding(o, height, late)
    val remaining = maturity - at
    val fee = fillFee(s, price)
    val c = cost(s, price)
    val ergOut = BigInt(fee) + beside + (if (!token(o)) BigInt(price) else BigInt(0))
    if (at >= o.expiry) Some(s"the offer expired at ${o.expiry}")
    else if (minBlocks(o) < 1L || maxBlocks(o) < minBlocks(o)) Some("the offer's maturity bounds are invalid")
    else if (o.market != market) Some(s"the offer lends ${o.market}, the $what repays $market")
    else if (remaining <= 0L || maturity - last < minBlocks(o) || remaining > maxBlocks(o))
      Some(s"$remaining blocks to maturity, outside the offer's ${minBlocks(o)} to ${maxBlocks(o)}")
    else if (price <= 0L || price < minPrice(o)) Some("under the offer's least price")
    else if (!offerCurve(o).ordered || o.terms(0) < 0L) Some("the offer's curve is malformed")
    else if (!c.isValidLong || (!ignoreYield &&
      !(at to last).forall(h => offerCurve(o).accepts(repayment, units, c.toLong, whole, maturity - h))))
      Some(s"under the offer's ${offerCurve(o).bpsAt(remaining)} bps at $remaining blocks")
    else if (s.capital < price) Some("the offer's capital is short")
    else if (!ergOut.isValidLong || ergOut < 0) Some("the fill's ERG requirement overflows")
    else if (!token(o) && BigInt(s.value) - ergOut < BigInt(o.restLeast))
      Some("the offer cannot keep a box minimum after this fill")
    else if (token(o) && (originalCapital(s) <= 0L || s.capital > originalCapital(s) || spendBudget(o) <= 0L ||
      rewardBudget(o) <= 0L || rewardBudget(o) >= spendBudget(o) || minFillBps(o) < 100L || minFillBps(o) > 10000L ||
      batcherFee(o) < MinBatchingFee)) Some("the token offer's budget terms are invalid")
    else if (token(o) && BigInt(price) * 10000L < BigInt(originalCapital(s)) * minFillBps(o))
      Some("under the offer's least fill")
    else if (fee < MinBatchingFee) Some("the batcher reward is under 0.002 ERG")
    else if (token(o) && ergOut * originalCapital(s) > BigInt(spendBudget(o)) * price) Some("over the offer's ERG budget")
    else if (token(o) && BigInt(s.value) - ergOut < BigInt(ZcBoxes.MinBox) + batcherFee(o))
      Some("the fill would spend the offer's refund reserve")
    else None
  }

  /**
   * Why an offer or a series would refuse a bond asset minted from an order made at `created` in a transaction landing
   * at `landing`, or None. From [[StorageRentAge]] a box may have been spent without its script, so it proves nothing.
   */
  def orderAgeRefusal(created: Option[Int], landing: Long): Option[String] = created match {
    case None => Some("the age of the order behind the bond is unknown")
    case Some(c) if !underRentAge(c.toLong, landing) => Some(s"the order behind the bond was made at height $c, too long ago to prove it")
    case _ => None
  }

  /**
   * Why offer `o` would refuse shares minted as `mint` records, or None: it buys only Selective or Dutch shares, only
   * when it buys shares at all, and only with an auction floor and expiry inside its bounds.
   */
  def shareRefusal(o: ZcOffer, mint: ZcOrigin): Option[String] =
    if (mint.kind != ZcKind.DutchAuctionMint || mint.terms.size < 8) Some("offers buy only Selective or Dutch shares")
    else if (!buysShares(o)) Some("the offer buys no shares")
    else if (mint.terms(4) < o.terms(9) || mint.terms(6) > o.terms(10)) Some("the shares' auction is outside the offer's bounds")
    else None


  /**
   * zcs1's maturity for filling window order `order` from offer `s`, or None when none suits both. The candidates are
   * the ends of the heights both accept, both curves' breakpoints and the grid heights between. Both curves are
   * straight lines between breakpoints, but an ERG offer's fixed batcher fee bends the yield it earns, so a ternary
   * search adds the peak inside each span for an ERG offer. Of the candidates the offer and the guard accept: a grid
   * height first, then the widest gap between the yield earned and the yield required, then the shorter. The offer's
   * least maturity is checked at the last height a broadcast may land, `late` blocks on.
   */
  /** Bounds on candidate points evaluated per `(offer, windowOrder)` pair in [[windowMaturity]]. */
  private final val MaxWindowPeaks = 16
  private final val MaxWindowGrid = 64
  private final val MaxWindowCandidates = 128

  def windowMaturity(s: ZcOfferState, order: ZcOrder, oracle: Option[ZcOracle], height: Long,
                     ignoreYield: Boolean = false, late: Long = 0L): Option[Long] = {
    val o = s.offer
    val start = height
    val at = start + 1L
    (orderWindow(order), borrowCurve(order)) match {
      case (Some((lo, hi)), Some(borrow)) if minBlocks(o) >= 1L && maxBlocks(o) >= minBlocks(o) =>
        val fromBig = (BigInt(start) + BigInt(lo)).max(BigInt(lastLanding(o, height, late)) + BigInt(minBlocks(o)))
        val toBig = (BigInt(start) + BigInt(hi)).min(BigInt(at) + BigInt(maxBlocks(o))).min(BigInt(Long.MaxValue))
        if (!fromBig.isValidLong || fromBig > toBig) None
        else {
          val from = fromBig.toLong
          val to = toBig.toLong
          def gap(m: Long, principal: Long): BigInt = {
            val (rate, span) = offerCurve(o).at(m - at)
            rankYield(BigInt(order.repayment), cost(s, principal), m - at) - rate * 1000000 / span
          }
          def gapAt(m: Long): Option[BigInt] = resolvePrincipal(order, height, m).toOption.map(gap(m, _))
          val bPoints = borrow.breakpoints.flatMap(d => Seq(BigInt(start) + BigInt(d), BigInt(at) + BigInt(d)))
          val oPoints = o.curve.map(p => BigInt(at) + BigInt(p._2))
          val knots = (Seq(BigInt(from), BigInt(to)) ++ bPoints ++ oPoints)
            .filter(m => m >= fromBig && m <= toBig).map(_.toLong).distinct.sorted
          val peaks = if (token(o)) Seq.empty[Long]
            else knots.sliding(2).collect { case Seq(a, b) if b - a > 2L => (a, b) }
              .toVector.sortBy { case (a, b) => -(b - a) }.take(MaxWindowPeaks)
              .flatMap { case (a, b) => interiorPeak(a, b, gapAt) }
          val gridPoints = gridBetween(from, to).take(MaxWindowGrid)
          val candidates = (gridPoints ++ knots ++ peaks).filter(m => m >= from && m <= to).distinct.take(MaxWindowCandidates)
          val feasible = candidates.flatMap { m =>
            resolvePrincipal(order, height, m).toOption.flatMap { principal =>
              val bond = ZcBondTerms.prospect(order, start, m, principal, feeReserve(o))
              if (offerRefusal(s, bond, principal, 1L, 1L, oracle, height, primary = true, ignoreYield = ignoreYield,
                late = late).isEmpty && guardRefusal(order, bond, oracle, height).isEmpty) Some(m -> gap(m, principal))
              else None
            }
          }
          feasible.sortBy { case (m, gap) => (if (m % Grid == 0L) 0 else 1, -gap, m) }.headOption.map(_._1)
        }
      case _ => None
    }
  }

  /**
   * Heights strictly between `a` and `b` around the most of `gap`, which rises then falls there: a ternary search,
   * two probes a round and about 31 rounds for a span of a year of blocks. A height with no gap counts as the lowest.
   */
  private def interiorPeak(a: Long, b: Long, gap: Long => Option[BigInt]): Seq[Long] = {
    var l = a
    var r = b
    while (r - l > 2L) {
      val m1 = l + (r - l) / 3L
      val m2 = r - (r - l) / 3L
      (gap(m1), gap(m2)) match {
        case (Some(g1), g2) if g2.forall(g1 >= _) => r = m2
        case _ => l = m1
      }
    }
    (l to r).filter(m => m > a && m < b)
  }
}
