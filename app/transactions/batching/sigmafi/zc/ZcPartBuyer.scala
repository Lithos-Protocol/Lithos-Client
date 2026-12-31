package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import transactions.batching.arb.{ArbPool, ArbSwap}
import work.lithos.mutations.Contract

import scala.collection.mutable
import scala.concurrent.duration.Deadline

/**
 * How a purchase may be made.
 *
 * @param maxErgIn       the most nanoERG it may have out at once
 * @param maxLegs        the most transactions it may take, its own included
 * @param minLegProceeds the least nanoERG the sale of a token is worth a swap for
 * @param minProfit      the least it must leave
 * @param percent        the least every nanoERG spent has to earn, in percent
 * @param direct         whether a token of the lot may be swapped for the currency owed, which one transaction can hold
 * @param fits           whether the pools a plan goes through can be used together
 * @param traded         whether anything buys a token, through these pools or others. One nothing buys is left in the lot
 */
final case class ZcBuying(maxErgIn: Long, maxLegs: Int, minLegProceeds: Long, minProfit: Long, percent: Int = 0, direct: Boolean = false,
                          fits: ZcArbPlan => Boolean = _ => true, traded: Option[String => Boolean] = None,
                          deadline: Option[Deadline] = None)

/**
 * Sizes a purchase of `sale` at `height` against `index`: the part that earns most, up to what ends a loan's sale or all that is left of
 * another lot. Every pool's price gets worse with size, so a part grows until the last nanoERG spent earns only what is asked of it.
 * What is left then goes through other pools, or waits for a lower price.
 */
private[zc] final class ZcPartBuyer(sale: ZcPartSale, height: Long, index: ZcPoolIndex, buying: ZcBuying, pricer: ZcAssetPricer,
                                    script: => Option[Contract]) {

  import ZcPartBuyer._

  private val market = sale.market
  private lazy val borrower: Option[Contract] = script
  private def traded(id: String): Boolean = buying.traded.fold(index.hasRoute(id) || (buying.direct && swappable(id)))(_(id))
  private def swappable(id: String): Boolean = market.tokenId.exists(owed => index.trades(owed, Seq(NodeAsset(id, 1L))))
  /** What nothing buys, which a purchase leaves behind wherever it may. */
  private lazy val worthless: Set[String] = sale.lot.map(_.tokenId).filterNot(traded).toSet

  /** One size priced: `score` is its profit over what is asked of it, below zero for a loss. */
  private final case class Priced(plan: ZcArbPlan, score: Double)
  private val seen = mutable.HashMap.empty[Long, Option[Priced]]

  private def late: Boolean = buying.deadline.exists(_.isOverdue())

  /** What is asked of a purchase that costs `erg` nanoERG. */
  private def hurdle(erg: Double): Double = erg * buying.percent / 100.0

  private def priced(part: ZcPart): Option[Priced] = {
    val left = part.copy(leave = worthless)
    val rest = ZcPartTransactions.back(left)
    if ((left.takes.isEmpty && left.takesErg <= 0L) || (rest.isDefined && borrower.isEmpty)) None
    else {
      val target = ZcPartTarget(left, borrower)
      val short = if (market.tokenId.isEmpty) 0L else left.pay
      // What the box's own nanoERG leaves once its outputs are paid, or what the buyer adds to them
      val spare = BigInt(sale.record.box.value) - ZcPartTransactions.outputErg(left)
      if (!spare.isValidLong) None
      else (bought(target, left, short, spare.toLong) ++ swapped(target, left, short, spare.toLong))
        .reduceLeftOption((a, b) => if (b.score > a.score) b else a)
    }
  }

  /** The currency owed bought with ERG, and what the lot holds sold for it. */
  private def bought(target: ZcPartTarget, part: ZcPart, short: Long, spare: Long): Seq[Priced] = {
    val ways = if (short == 0L) Vector((Vector.empty[ArbSwap], index))
      else index.acquisitions(market.tokenId.get, short, buying.maxLegs - 1).map { case (a, next) => (a.swaps, next) }
    ways.flatMap { case (acq, after) =>
      val acqCost = acq.headOption.fold(0L)(_.amountIn)
      val legs = 1 + acq.size
      if (buying.maxLegs < legs) None
      else {
        val (gained, added) = (math.max(0L, spare), math.max(0L, -spare))
        val valn = ZcCollateralPricing.evaluateBasket(gained, part.takes, after.pools, pricer,
          math.min(ZcCollateralPricing.MaxLiquidationLegs, buying.maxLegs - legs), buying.minLegProceeds, Some(after))
        val cost = BigInt(acqCost) + added
        val peak = (cost + valn.sweepErgCost - gained).max(acqCost)
        val net = BigInt(valn.totalErgOut) - cost - valn.sweepErgCost
        if (peak > buying.maxErgIn || !net.isValidLong || !cost.isValidLong) None
        else {
          val plan = ZcArbPlan(target, acq, valn, cost.toLong, net.toLong, valn.poolsAfter)
          val paid = if (market.tokenId.isEmpty) part.pay.toDouble else acqCost.toDouble
          if (buying.fits(plan)) Some(Priced(plan, net.toDouble - hurdle(paid))) else None
        }
      }
    }
  }

  /**
   * A token of the lot swapped straight for the currency owed. The box's own ERG is then the gain, with what the rest of the token
   * brings beside that swap, or in transactions after it.
   */
  private def swapped(target: ZcPartTarget, part: ZcPart, short: Long, spare: Long): Option[Priced] =
    if (!buying.direct || short <= 0L) None
    else index.acquireWith(market.tokenId.get, short, part.takes).flatMap { case (swap, next) =>
      val over = part.takes.map(t => if (swap.assetIn.tokenId.contains(t.tokenId.toLowerCase)) t.copy(amount = t.amount - swap.amountIn) else t)
        .filter(_.amount > 0L)
      def value(ts: Seq[NodeAsset]): Double = ts.map(t =>
        next.priceDefault(t.tokenId, t.amount, 2, buying.minLegProceeds).fold(0.0)(_._1.ergOut.toDouble)).sum
      val spent = swap.assetIn.tokenId.flatMap(id => index.priceDefault(id, swap.amountIn, 2, 1L)).fold(0.0)(_._1.ergOut.toDouble)
      Seq(math.min(ZcCollateralPricing.MaxLiquidationLegs, buying.maxLegs - 2), 0).distinct.filter(_ >= 0).flatMap { legs =>
        val valn = ZcCollateralPricing.evaluateBasket(math.max(0L, spare), over, next.pools, pricer, legs, buying.minLegProceeds, Some(next))
        val net = BigInt(valn.totalErgOut) - math.max(0L, -spare) - valn.sweepErgCost
        val plan = ZcArbPlan(target, Vector(swap), valn, math.max(0L, -spare), net.max(Long.MinValue).toLong, valn.poolsAfter)
        if (buying.fits(plan)) Some(Priced(plan, net.toDouble + value(valn.unpriced) - hurdle(spent))) else None
      }.reduceLeftOption((a, b) => if (b.score > a.score) b else a)
    }

  /** The purchase of `sold` billionths, or of as much less as takes the same. None when it cannot be made or paid for. */
  private def at(sold: Long): Option[Priced] = seen.getOrElseUpdate(sold, if (late) None else {
    val least = if (sold >= sale.left) sold else {
      val taken = sale.stays(sale.left - sold)
      val units = sale.lot.filterNot(t => worthless(t.tokenId)).map(t => t.amount -> (t.amount - taken._2.find(_.tokenId == t.tokenId).fold(0L)(_.amount))) :+
        (sale.lotErg -> (sale.lotErg - taken._1))
      units.collect { case (all, some) if some > 0L => ZcSalePricing.leastFor(all, sale.left, some) }.foldLeft(0L)(math.max(_, _))
    }
    if (least <= 0L) None else sale.part(height, math.max(least, ZcSalePricing.SmallestPart).min(sold)).flatMap(priced)
  })

  private def pays(p: Priced): Boolean = p.score > 0.0 && p.plan.netProfit >= buying.minProfit

  /** The largest purchase there is, which ends the sale. */
  private lazy val last: Option[ZcPart] = sale.last(height)
  private lazy val ending: Option[Priced] = last.flatMap(priced)

  /** The better of `a` and `b`, a purchase that ends the sale before one that does not when both earn the same. */
  private def better(a: Option[Priced], b: Option[Priced]): Option[Priced] = (a, b) match {
    case (Some(x), Some(y)) => if (y.score > x.score) b else a
    case _ => a.orElse(b)
  }

  def best: Option[ZcArbPlan] = last.filter(p => p.sold > 0L || p.ends).flatMap { end =>
    val sized = if (!sale.divides(height) || end.sold <= ZcSalePricing.SmallestPart) ending else search(end.sold)
    val chosen = sized.filter(pays).map(p => if (ending.exists(_ eq p)) divided(p) else p)
    chosen.flatMap(finished).orElse(undivided.filter(pays)).map(_.plan)
  }

  /**
   * The best size up to `most`: that itself when a little less earns no more, else the best of a few sizes, each half the one before,
   * and then of those around it.
   */
  private def search(most: Long): Option[Priced] = {
    val near = at(most - math.max(1L, most / Near))
    if (ending.exists(e => near.forall(_.score <= e.score))) ending
    else fewest.filter(_ <= Counted).fold(narrowed(most))(_ => counted(most))
  }

  private def narrowed(most: Long): Option[Priced] = {
    val sizes = Iterator.iterate(most)(_ / 2L).takeWhile(_ >= ZcSalePricing.SmallestPart).toVector
    // Past its best size a purchase only earns less, so two in a row that do end the look
    var (found, worse) = (Option.empty[(Long, Priced)], 0)
    val it = sizes.iterator
    while (it.hasNext && worse < 2) {
      val size = it.next()
      val here = if (size == most) at(most - 1L) else at(size)
      here match {
        case Some(p) if found.forall(_._2.score < p.score) => found = Some(size -> p); worse = 0
        case Some(_) => worse += 1
        case None => ()
      }
    }
    found.flatMap { case (size, _) =>
      val inner = golden(math.max(ZcSalePricing.SmallestPart, size / 2L), math.min(most - 1L, size * 2L))
      better(better(ending, at(size)), inner)
    }.orElse(ending)
  }

  /** Halves the range of sizes around the best one, four at most, until it is within a [[Fine]]th. */
  private def golden(from: Long, to: Long): Option[Priced] = {
    var (lo, hi) = (from, to)
    def inner(l: Long, h: Long): (Long, Long) = { val d = ((h - l) * 0.381966).toLong; (l + d, h - d) }
    var (a, b) = inner(lo, hi)
    while (hi - lo > math.max(2L, hi / Fine) && !late) {
      (at(a), at(b)) match {
        // A size that cannot be paid for is past the most that can
        case (_, None) => hi = b
        case (None, _) => lo = a
        case (Some(x), Some(y)) => if (x.score >= y.score) hi = b else lo = a
      }
      val next = inner(lo, hi)
      a = next._1; b = next._2
    }
    Seq(lo, a, b, hi).flatMap(at(_)).reduceLeftOption((x, y) => if (y.score > x.score) y else x)
  }

  /** The least units of any token here that something buys: few enough are tried one by one. */
  private lazy val fewest: Option[Long] = {
    val few = sale.lot.filterNot(t => worthless(t.tokenId)).map(_.amount)
    if (few.isEmpty) None else Some(few.min)
  }

  private def counted(most: Long): Option[Priced] =
    sale.lot.filter(t => fewest.contains(t.amount)).headOption.fold(ending)(t =>
      (1L to t.amount).map(ZcSalePricing.leastFor(t.amount, sale.left, _)).takeWhile(_ < most).map(at(_)).foldLeft(ending)(better))

  /**
   * `p` ends the sale through one set of pools. When others pay for some of the lot as well, a smaller purchase that leaves them their
   * share earns more in all: both then sell down to the same price, and the rest is bought after it.
   */
  private def divided(p: Priced): Priced = {
    val sold = p.plan.valuation.liquidations
    if (sold.size != 1 || !sale.divides(height)) p
    else {
      val (token, amount) = (sold.head.tokenId, sold.head.amount.toDouble)
      val used = p.plan.allSwaps.map(_.pool.holder).toSet
      val estimate = new ZcEstimate(index)
      val ways = estimate.exits(token)
      val here = ways.filter { case (_, holders) => holders == sold.head.swaps.map(_.pool.holder).toSet }.map(_._1).headOption
      val elsewhere = ways.collect { case (r, holders) if !holders.exists(used) => r }
      here.fold(p) { mine =>
        val whole = mine.out(amount)
        val split = elsewhere.map { other =>
          val here = mine.share(other, amount)
          (here, mine.out(here) + other.out(amount - here) - whole, other.out(amount - here) - whole * (amount - here) / amount)
        }.filter(_._1 > 0.0).sortBy(-_._2).headOption
        split.filter { case (_, gain, rest) => gain > buying.minProfit && rest > buying.minProfit }
          .flatMap { case (mineOf, _, _) => at((p.plan.target.asInstanceOf[ZcPartTarget].part.sold * (mineOf / amount)).toLong) }
          .filter(pays).getOrElse(p)
      }
    }
  }

  /**
   * `p`, or all that is left when `p` leaves next to nothing: a lot that is gone frees whoever waits for it. None when `p` would leave a
   * rest nobody takes and all of it does not pay yet: the price still falls.
   */
  private def finished(p: Priced): Option[Priced] = {
    val part = p.plan.target.asInstanceOf[ZcPartTarget].part
    if (sale.missing.isDefined || part.after == 0L) Some(p)
    else if (strands(part)) ending.filter(pays)
    else if (part.after > sale.left / Rest) Some(p)
    else ending.filter(pays).orElse(Some(p))
  }

  /** Whether what `part` leaves of a series' lot would bring less, when nothing is asked for it, than the box its tokens need. Its pool then waits. */
  private def strands(part: ZcPart): Boolean = sale match {
    case _: ZcSlotAuction =>
      val rest = ZcCollateralPricing.evaluateBasket(part.keptErg, part.kept, index.pools, pricer,
        math.min(ZcCollateralPricing.MaxLiquidationLegs, buying.maxLegs - 1), buying.minLegProceeds, Some(index))
      rest.totalErgOut - rest.sweepErgCost < buying.minProfit
    case _ => false
  }

  /** Everything a loan's vault has left, when what it holds is too few units for any part of it to pay. */
  private def undivided: Option[Priced] =
    if (sale.missing.isEmpty || fewest.forall(_ >= Thin)) None else sale.all(height).flatMap(priced)
}

private[zc] object ZcPartBuyer {
  /** A purchase is taken whole when one smaller by this part of it earns no more. */
  final val Near = 32L
  /** How finely a size is searched. Near the best one the profit hardly changes with it. */
  final val Fine = 256L
  /** Up to this many units each count is tried. */
  final val Counted = 64L
  /** Under this many raw units an item counts as too thin to split, as the contracts have it. */
  final val Thin = 100L
  /** The part of a lot that is next to nothing. */
  final val Rest = 50L

  /** The most `sale` could leave at `height` over what it costs, by `e`'s curves alone: enough to tell which are worth pricing. */
  def estimate(sale: ZcPartSale, height: Long, e: ZcEstimate, direct: Boolean, legs: Int): Option[Double] =
    sale.last(height).flatMap { end =>
      val (market, price) = (sale.market, sale.whole(height).toDouble)
      val sellable = sale.lot.filter(_.amount > 0L)
      def at(sold: Double): Double = {
        val part = sold / sale.left
        val pay = price * sold / ZcSalePricing.Whole
        val cost = market.tokenId.fold(pay)(id => if (pay < 1.0) 0.0 else if (pay >= Long.MaxValue.toDouble) Double.PositiveInfinity else e.cost(id, pay.toLong))
        val exits = legs - 1 - (if (market.tokenId.isDefined) 1 else 0)
        val sales = if (exits <= 0) 0.0 else sellable.map(t => e.sale(t.tokenId, math.max(1L, (t.amount * part).toLong), two = exits > 1))
          .filter(_ > 0.0).sorted(Ordering[Double].reverse).take(exits).sum
        val erg = sale.lotErg * part
        val straight = if (direct && market.tokenId.exists(id => sellable.exists(t =>
          e.swaps(t.tokenId, math.max(1L, (t.amount * part).toLong), id, math.max(1.0, pay).toLong)))) erg + 1.0 else 0.0
        math.max(erg + sales - cost, straight)
      }
      // Whatever divides sells least dear in its smallest part, and what does not only whole
      val whole = math.max(end.sold, 1L).toDouble
      val sizes = if (!sale.divides(height)) Vector(whole)
        else Iterator.iterate(whole)(_ / 2.0).takeWhile(_ >= ZcSalePricing.SmallestPart).toVector :+ sale.left.toDouble
      Some((if (sizes.isEmpty) Vector(whole) else sizes).map(at).max).filter(_ > 0.0)
    }
}
