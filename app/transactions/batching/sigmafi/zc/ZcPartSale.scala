package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import sigmafi.zc.{ZcContracts, ZcExpression, ZcMarket}
import transactions.batching.sigmafi.zc.ZcPricing.ceilDiv

/**
 * What defaulted collateral costs while it is sold in parts, in exact integers. Three contracts sell this way: the lender's vault,
 * auctioned share vaults and series pools. A lot is counted in billionths of what it was at the start, never by the cash raised,
 * so an earlier part makes no later one cheaper.
 */
object ZcSalePricing {

  /** A whole lot, in the billionths a sale counts in. */
  final val Whole = 1000000000L

  /** The least one purchase takes, 0.01% of the original lot, unless it takes all that is left or ends the sale. */
  final val SmallestPart = 100000L

  /** The range of a sale's start price at maturity, in bps of the repayment, and the blocks its price takes to halve. */
  final val MinStart = 30000L
  final val MaxStart = 60000L
  final val Halving = 60L

  /** Blocks a selling vault rests before its holder collects without the rule. */
  final val LastResort = 21600L

  /** Blocks a purchase's successor vault may be older than the block it lands in. */
  final val StampAge = 15L

  /** Halvings after which an auctioned share vault's price stays where it is. A series' own auction ends before that. */
  private final val MostHalvings = 40L

  /** `bps` of `repayment`, `elapsed` blocks into a price that halves every `halving`, as a fraction. */
  private def fallen(repayment: BigInt, bps: BigInt, halving: Long, elapsed: Long, most: Long): (BigInt, BigInt) =
    (repayment * bps * (2 * halving - elapsed % halving), (BigInt(20000) * halving) << math.min(elapsed / halving, most).toInt)

  /** What a loan's whole lot costs, its own currency included: never under the debt. */
  def price(repayment: Long, start: Long, elapsed: Long): BigInt = {
    val (n, d) = fallen(repayment, start, Halving, elapsed, MostHalvings)
    ceilDiv(n, d).max(ZcPricing.debtOf(repayment))
  }

  /** The blocks a sale starting at `start` takes to come down to the debt, from when on the holder may collect. */
  def blocksToDebt(repayment: Long, start: Long): Long = {
    val debt = ZcPricing.debtOf(repayment)
    Iterator.iterate(0L)(_ + 1L).find(t => price(repayment, start, t) == debt).get
  }

  /** The start price of a sale before maturity: 1.2 times the loan's ratio, and 300% at least with a token no oracle prices. */
  def earlyStart(ratio: Long, unpriced: Boolean): Long = {
    val tight = if (ratio >= MaxStart * 10L / 12L) MaxStart else ratio * 12L / 10L
    if (unpriced) math.max(tight, MinStart) else tight
  }

  /** What `sold` billionths cost of a lot that costs `whole`. */
  def cost(whole: BigInt, sold: Long): BigInt = ceilDiv(whole * sold, Whole)

  /**
   * The price of the lot a loan's own sale left a share vault or a series with, of which it held `held` in cash from the start. It
   * opens at what the cash is short of `opening`, halves every `halving` blocks, and stops at its share of the floor. With `ends`, a
   * series' expiry and fallback, it then falls in a straight line to nothing.
   */
  def backupPrice(repayment: Long, opening: Long, floor: Long, halving: Long, elapsed: Long, held: Long,
                  ends: Option[(Long, Long)] = None): BigInt = {
    val missing = (BigInt(repayment) * opening - BigInt(held) * 10000).max(0)
    val (n, d) = ends match {
      case Some((expiry, fallback)) if elapsed > expiry =>
        (BigInt(floor) * (BigInt(expiry) + fallback - elapsed).max(0), BigInt(opening) * fallback)
      case _ =>
        val over = BigInt(2 * halving - elapsed % halving)
        val under = BigInt(2 * halving) << math.min(elapsed / halving, if (ends.isEmpty) MostHalvings else Long.MaxValue).toInt
        if (over * opening < under * floor) (BigInt(floor), BigInt(opening)) else (over, under)
    }
    if (missing == 0) BigInt(0) else ceilDiv(missing * n, d * 10000)
  }

  /** The price of the items a share vault sells together because they cannot be split, once its holders have the floor in cash. */
  def thinPrice(repayment: Long, opening: Long, halving: Long, elapsed: Long): BigInt = {
    val (n, d) = fallen(repayment, opening, halving, elapsed, MostHalvings)
    ceilDiv(n, d)
  }

  /** What stays of `amount` when a lot goes from `before` to `after` billionths: rounded up, so nothing indivisible leaves with a part. */
  def stays(amount: Long, before: Long, after: Long): Long =
    if (after <= 0L) 0L else ceilDiv(BigInt(amount) * after, before).toLong

  /** The least to sell of a lot at `before` billionths for `units` of `amount` to leave with it. */
  def leastFor(amount: Long, before: Long, units: Long): Long =
    if (units >= amount) before else before - (BigInt(amount - units) * before / amount).toLong
}

/**
 * The terms a bond vault sells a defaulted loan's collateral on, which its R7 and R8 hold. `start` is in bps of the repayment, `began`
 * a height, `left` what is unsold in billionths and `own` the loan's currency the lot held at the start.
 */
final case class ZcSaleTerms(market: ZcMarket, repayment: Long, start: Long, began: Long, left: Long, own: Long, borrowerHash: String) {
  val debt: Long = ZcPricing.debtOf(repayment).toLong
  /** The first height the price is down to the debt, from when on the holder may collect. */
  lazy val downAt: Long = began + ZcSalePricing.blocksToDebt(repayment, start)
}

/** What a bond vault does with its contents until whoever holds the bond's unit collects them. */
sealed trait ZcVaultState

object ZcVaultState {
  /** Nothing: they are there to collect. */
  case object Plain extends ZcVaultState
  final case class Selling(terms: ZcSaleTerms) extends ZcVaultState
  /** It names a rule, or terms for the standard one, this client cannot read. Only its last resort is open. */
  case object Unknown extends ZcVaultState
}

/** How much of a sale a person asks for. */
sealed trait ZcTake

object ZcTake {
  /** What ends a loan's sale, or all that is left of another lot. */
  case object Needed extends ZcTake
  case object All extends ZcTake
  /** `bps` of what is left. */
  final case class Share(bps: Long) extends ZcTake
  /** What `amount` raw units of the sale's currency buy. */
  final case class Pay(amount: Long) extends ZcTake
}

/**
 * Collateral anyone may buy in parts at a price that only falls: a defaulted loan's, out of its lender's vault, or what that sale
 * left with a share vault or a series.
 */
sealed trait ZcPartSale {
  def record: ZcRecord
  def market: ZcMarket
  /** What is unsold, in billionths of the original lot. */
  def left: Long
  /** The loan's currency the box holds now, which is never for sale. */
  def held: BigInt
  /** What is for sale: nanoERG, and tokens in the box's order. */
  def lotErg: Long
  def lot: Seq[NodeAsset]
  /** Whether anyone may buy at `height`. */
  def open(height: Long): Boolean
  /** What the whole original lot costs at `height`, beside the currency it held. */
  def whole(height: Long): BigInt
  /** Whether less than everything left may be bought at `height`. */
  def divides(height: Long): Boolean
  /** The currency that ends a loan's sale, or None where only selling everything does. */
  def missing: Option[BigInt] = None
  /** The script a purchase that ends the sale has to pay, by its hash. */
  def borrowerHash: Option[String] = None
  /** The last height a purchase signed at `height` may land at. */
  def lastLanding(height: Long): Long
  /** What a purchase going to `after` has to leave: nanoERG and tokens. */
  def stays(after: Long): (Long, Seq[NodeAsset]) = (ZcSalePricing.stays(lotErg, left, after),
    if (after <= 0L) Seq.empty else lot.map(t => t.copy(amount = ZcSalePricing.stays(t.amount, left, after))))

  /** The purchase of `sold` billionths at `height`, or None when the contract would refuse one that size. */
  def part(height: Long, sold: Long): Option[ZcPart] =
    if (!open(height) || sold < 1L || sold > left || (sold < left && (!divides(height) || sold < ZcSalePricing.SmallestPart))) None
    else priced(sold, ZcSalePricing.cost(whole(height), sold))

  /**
   * The largest purchase this client makes at `height`. It ends a loan's sale and takes no more, which leaves the borrower the rest;
   * of anything else it takes all that is left.
   */
  def last(height: Long): Option[ZcPart] = missing match {
    case None => part(height, left)
    case Some(owed) =>
      val all = whole(height)
      if (!open(height) || owed <= 0) None
      else priced(if (all <= 0) left else (owed * ZcSalePricing.Whole / all).min(BigInt(left)).toLong, owed)
  }

  /** Everything that is left at `height`, for at least what ends the sale. */
  def all(height: Long): Option[ZcPart] =
    if (!open(height)) None else priced(left, ZcSalePricing.cost(whole(height), left).max(missing.getOrElse(BigInt(0))))

  /** The purchase of what `take` asks for at `height`, or why there is none. */
  def asked(height: Long, take: ZcTake): Either[String, ZcPart] = {
    def outOfRange = "the price is out of range"
    def sized(sold: Long, least: BigInt): Either[String, ZcPart] =
      if (sold >= left) all(height).toRight(outOfRange)
      else if (!divides(height)) Left("this lot sells whole: buy all of it")
      else {
        val pay = ZcSalePricing.cost(whole(height), sold).max(least)
        if (sold < 1L || (sold < ZcSalePricing.SmallestPart && !missing.exists(_ <= pay)))
          Left(s"one purchase takes at least 0.01% of the lot, for ${ZcSalePricing.cost(whole(height), math.min(left, ZcSalePricing.SmallestPart))} now")
        else priced(sold, pay).toRight(outOfRange)
      }
    if (!open(height)) Left("nothing is for sale now")
    else take match {
      case ZcTake.Needed => last(height).toRight(outOfRange)
      case ZcTake.All => all(height).toRight(outOfRange)
      case ZcTake.Share(bps) if bps < 1L || bps > 10000L => Left("buy 1 to 10000 bps of what is left")
      case ZcTake.Share(bps) => sized((BigInt(left) * bps / 10000).toLong, 0)
      case ZcTake.Pay(amount) if amount < 1L => Left("pay at least one raw unit")
      case ZcTake.Pay(amount) =>
        val all = whole(height)
        // Rounding can leave the price a unit short of what ends a sale. Whoever offers that much pays the unit
        sized(if (all <= 0) left else (BigInt(amount) * ZcSalePricing.Whole / all).min(BigInt(left)).toLong,
          missing.filter(_ <= amount).getOrElse(BigInt(0)))
    }
  }

  private def priced(sold: Long, pay: BigInt): Option[ZcPart] =
    if (pay.isValidLong && (held + pay).isValidLong) Some(ZcPart(this, left - sold, pay.toLong)) else None
}

object ZcPartSale {

  /** What `r` has for sale in parts, whatever the height. */
  def of(r: ZcRecord): Option[ZcPartSale] = r match {
    case v: ZcSettlement => v.sale.map(ZcLoanSale(v, _))
    case v: ZcShareVault if ZcRules.auctionOpen(v) => ZcMarket.of(ZcRules.vaultCurrency(v)).map(ZcVaultAuction(v, _))
    case s: ZcSeriesSlot if s.auctioning && s.left >= 1L && s.left <= ZcSalePricing.Whole => Some(ZcSlotAuction(s))
    case _ => None
  }

  lazy val rule: Array[Byte] = ZcContracts.expression(ZcExpression.VaultSale, None).bytes

  private[zc] def units(tokens: Seq[NodeAsset], m: ZcMarket): BigInt =
    tokens.filter(t => m.tokenId.contains(t.tokenId)).map(t => BigInt(t.amount)).sum
  private[zc] def others(tokens: Seq[NodeAsset], m: ZcMarket): Seq[NodeAsset] = tokens.filterNot(t => m.tokenId.contains(t.tokenId))
}

/** A defaulted loan's collateral, sold out of its lender's vault until the debt is raised. The rest is the borrower's. */
final case class ZcLoanSale(record: ZcSettlement, terms: ZcSaleTerms) extends ZcPartSale {
  def market: ZcMarket = terms.market
  def left: Long = terms.left
  private def erg: Boolean = market.tokenId.isEmpty
  lazy val held: BigInt = if (erg) BigInt(record.box.value) else ZcPartSale.units(record.proceeds, market)
  def lotErg: Long = if (erg) 0L else math.max(0L, record.box.value - ZcBoxes.MinBox)
  lazy val lot: Seq[NodeAsset] = ZcPartSale.others(record.proceeds, market)
  def open(height: Long): Boolean = height >= terms.began && held < terms.debt
  def whole(height: Long): BigInt = ZcSalePricing.price(terms.repayment, terms.start, height - terms.began) - terms.own
  def divides(height: Long): Boolean = true
  override def missing: Option[BigInt] = Some(BigInt(terms.debt) - held)
  override def borrowerHash: Option[String] = Some(terms.borrowerHash)
  def lastLanding(height: Long): Long = height + ZcSalePricing.StampAge
}

/**
 * What a loan's sale left a share vault, sold in parts down to its floor. When the holders already have the floor in cash only the items too
 * thin to split are sold, together, and the others stay for the claims.
 */
final case class ZcVaultAuction(record: ZcShareVault, market: ZcMarket) extends ZcPartSale {
  private val Seq(repayment, opening, floor, halving, expiry, _, began, unsold, atStart) = record.auction.take(9)
  private def excess: Boolean = ZcRules.excessAuction(record)
  private def assets: Seq[NodeAsset] = record.box.assets.drop(1)
  private def thin(n: Long): Boolean = !excess || n < ZcRules.threshold(record)
  def left: Long = unsold
  lazy val held: BigInt = ZcRules.currencyHeld(record)
  private def spareErg: Long = if (market.tokenId.isEmpty) 0L else math.max(0L, record.box.value - ZcBoxes.MinBox)
  def lotErg: Long = if (thin(spareErg)) spareErg else 0L
  lazy val lot: Seq[NodeAsset] = ZcPartSale.others(assets, market).filter(t => thin(t.amount))
  /** What an excess auction keeps for pro rata claims, whoever buys the rest. */
  def kept: (Long, Seq[NodeAsset]) = (spareErg - lotErg, ZcPartSale.others(assets, market).filterNot(t => thin(t.amount)))
  def open(height: Long): Boolean = height >= began && (!excess || height < claimableFrom)
  private def claimableFrom: Long = ZcRules.claimableFrom(record)
  def whole(height: Long): BigInt =
    if (excess) ZcSalePricing.thinPrice(repayment, opening, halving, height - began)
    else ZcSalePricing.backupPrice(repayment, opening, floor, halving, height - began, atStart)
  def divides(height: Long): Boolean = !excess
  /** An excess auction sells its items for the whole price, however the count stands. */
  override def part(height: Long, sold: Long): Option[ZcPart] =
    if (!excess) super.part(height, sold)
    else if (sold != left || !open(height)) None
    else Some(whole(height)).filter(p => (held + p).isValidLong).map(p => ZcPart(this, 0L, p.toLong))
  override def all(height: Long): Option[ZcPart] = part(height, left)
  def lastLanding(height: Long): Long = if (excess) claimableFrom - 1L else Long.MaxValue
}

/** What a loan's sale left a series, sold in parts until nobody is asked for anything. All of it is the series'. */
final case class ZcSlotAuction(record: ZcSeriesSlot) extends ZcPartSale {
  def market: ZcMarket = record.market
  def left: Long = record.left
  private def known: Boolean = ZcSeriesMath.knownSettlement(record)
  lazy val held: BigInt = ZcSeriesMath.held(record)
  def lotErg: Long = if (market.tokenId.isEmpty) 0L else math.max(0L, record.box.value - ZcBoxes.MinBox - record.sweepFee)
  lazy val lot: Seq[NodeAsset] = ZcSeriesMath.lot(record)
  def open(height: Long): Boolean = height >= record.start && (known || ZcSeriesMath.lastResort(record, height).isDefined)
  def whole(height: Long): BigInt =
    if (known) ZcSeriesMath.price(record, height)
    // Without the settlement rule all that is left goes for one price, whatever part of the lot it is
    else ZcSeriesMath.lastResort(record, height).fold(BigInt(0))(p => p * ZcSalePricing.Whole / left)
  def divides(height: Long): Boolean = known && whole(height) > 0
  override def part(height: Long, sold: Long): Option[ZcPart] =
    if (known) super.part(height, sold)
    else if (sold != left) None
    else ZcSeriesMath.lastResort(record, height).filter(p => (held + p).isValidLong).map(p => ZcPart(this, 0L, p.toLong))
  override def all(height: Long): Option[ZcPart] = part(height, left)
  def lastLanding(height: Long): Long = Long.MaxValue
}

/**
 * One purchase from `sale`, which goes to `after` billionths for `pay` of its currency. Tokens in `leave` stay whole, though the buyer
 * pays for their part of them: what nobody sells is not worth a box of its own.
 */
final case class ZcPart(sale: ZcPartSale, after: Long, pay: Long, leave: Set[String] = Set.empty) {
  def market: ZcMarket = sale.market
  def sold: Long = sale.left - after
  /** The currency the box holds afterwards, all of it for its holders but what ends a loan's sale over the debt. */
  def raised: Long = (sale.held + pay).toLong
  /** Whether the purchase ends the sale. */
  def ends: Boolean = sale.missing.fold(after == 0L)(_ <= pay)
  private lazy val required: (Long, Seq[NodeAsset]) = sale.stays(after)
  /** The nanoERG and the tokens that stay in the lot. */
  def keptErg: Long = required._1
  lazy val kept: Seq[NodeAsset] =
    if (leave.isEmpty || (after == 0L && sale.missing.isEmpty)) required._2
    else sale.lot.flatMap(t => (if (leave(t.tokenId)) Some(t) else required._2.find(_.tokenId == t.tokenId)))
  def takesErg: Long = sale.lotErg - keptErg
  lazy val takes: Seq[NodeAsset] = {
    val stays = kept.map(t => t.tokenId -> t.amount).toMap
    sale.lot.flatMap(t => Some(t.copy(amount = t.amount - stays.getOrElse(t.tokenId, 0L))).filter(_.amount > 0L))
  }
}
