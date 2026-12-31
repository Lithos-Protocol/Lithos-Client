package transactions.batching.sigmafi.zc

import transactions.batching.arb._

import scala.collection.mutable

/**
 * One way through one pool or two, as its curve: `in` pays `in / (a + in * k)`, and never more than `cap`. That is every constant
 * product pool, with `a` what a unit costs at first and `1 / k` what the pool could pay out at most.
 */
private[zc] final case class ZcRoute(a: Double, k: Double, cap: Double) {
  def out(in: Double): Double = if (in <= 0.0) 0.0 else math.min(in / (a + in * k), cap)

  /** The least input that pays `out`, infinite when none does. */
  def in(out: Double): Double = if (out <= 0.0) 0.0 else if (out > cap || out * k >= 1.0) Double.PositiveInfinity else out * a / (1.0 - out * k)

  /** This way, then `next` with all it pays. */
  def then(next: ZcRoute): ZcRoute = ZcRoute(a * next.a, next.a * k + next.k, if (cap.isInfinite) next.cap else next.out(cap))

  /** How much of `amount` to sell this way, and the rest by `other`, so that the last unit of each fetches the same. */
  def share(other: ZcRoute, amount: Double): Double = {
    val (mine, theirs) = (math.sqrt(a), math.sqrt(other.a))
    val slope = theirs * k + mine * other.k
    val even = if (slope <= 0.0) (if (a <= other.a) amount else 0.0) else (mine * other.a + mine * amount * other.k - theirs * a) / slope
    math.max(0.0, math.min(amount, even))
  }

  /** The most that selling between `lo` and `hi` leaves over `unit` for each one sold. */
  def gain(unit: Double, lo: Double, hi: Double): Double = {
    val best = if (k <= 0.0) hi else if (unit <= 0.0) hi else (math.sqrt(a / unit) - a) / k
    // Past what fills the cap, more is sold for nothing
    val n = math.max(lo, math.min(math.min(best, hi), in(cap)))
    out(n) - n * unit
  }
}

private[zc] object ZcRoute {
  /** `pool` as a route for X when `xIn`, else Y, or None when it pays nothing. Its fees are in the first price. */
  def of(pool: ArbPool, xIn: Boolean): Option[ZcRoute] = {
    // What the curve pays out of, and the most it pays
    val (depth, cap) = pool match {
      case v: LithosDexV2ArbPool =>
        val real = if (xIn) v.reserves.realY else v.reserves.realX
        (((if (xIn) v.reserves.virtualY else v.reserves.virtualX) + real).toDouble, real.toDouble)
      case _: ErgoDexClArbPool | _: SigmaUsdArbPool => (Double.PositiveInfinity, ZcCollateralArb.poolReserve(pool, xSide = !xIn))
      case _ => (ZcCollateralArb.poolReserve(pool, xSide = !xIn), Double.PositiveInfinity)
    }
    val rate = pool.marginal(xIn)
    if (rate > 0.0 && depth > 0.0 && cap > 0.0) Some(ZcRoute(1.0 / rate, 1.0 / depth, cap)) else None
  }
}

/**
 * What tokens are worth in ERG and cost in it through the pools of `index`, from the curves alone: enough to order what is for sale
 * without pricing each box. It follows the routes [[ZcPoolIndex]] prices, and errs in the seller's favour by up to [[Slack]].
 */
private[zc] final class ZcEstimate(index: ZcPoolIndex) {

  import ZcEstimate._

  private val single = mutable.HashMap.empty[(String, Boolean), Option[ZcRoute]]
  private val sales = mutable.HashMap.empty[(ArbAsset, Boolean), Vector[ZcRoute]]
  private val buys = mutable.HashMap.empty[ArbAsset, Vector[ZcRoute]]

  private def through(p: ArbPool, xIn: Boolean): Option[ZcRoute] = single.getOrElseUpdate(p.nft -> xIn, ZcRoute.of(p, xIn))
  private def direct(a: ArbAsset): Vector[ArbPool] = index.directByAsset.getOrElse(a, Vector.empty).take(AmmAssetPricer.MaxPoolsPerAsset)
  private def bank(a: ArbAsset): Vector[ArbPool] = index.bankByAsset.getOrElse(a, Vector.empty)
  private def between(a: ArbAsset): Vector[ArbPool] = index.t2tByAsset.getOrElse(a, Vector.empty).take(AmmAssetPricer.MaxPoolsPerAsset)
  private def other(p: ArbPool, a: ArbAsset): ArbAsset = if (p.x == a) p.y else p.x

  private def saleRoutes(a: ArbAsset, two: Boolean): Vector[ZcRoute] = sales.getOrElseUpdate(a -> two, best(
    (direct(a) ++ bank(a)).flatMap(through(_, xIn = false)) ++ (if (!two) Vector.empty else for {
      p <- between(a).iterator; first <- through(p, xIn = p.x == a).iterator; exit <- direct(other(p, a)); last <- through(exit, xIn = false)
    } yield first.then(last)).toVector))

  private def buyRoutes(a: ArbAsset): Vector[ZcRoute] = buys.getOrElseUpdate(a, best(
    (direct(a) ++ bank(a)).flatMap(through(_, xIn = true)) ++ (for {
      p <- between(a).iterator; last <- through(p, xIn = p.y == a).iterator; entry <- direct(other(p, a)) ++ bank(other(p, a)); first <- through(entry, xIn = true)
    } yield first.then(last)).toVector))

  /** Every way `token` sells for ERG in one swap or two, with the pools each goes through. None is left out for another that beats it. */
  def exits(token: String): Vector[(ZcRoute, Set[String])] = {
    val a = ArbAsset.token(token)
    (direct(a) ++ bank(a)).flatMap(p => through(p, xIn = false).map(_ -> Set(p.holder))) ++ (for {
      p <- between(a); first <- through(p, xIn = p.x == a).toVector; exit <- direct(other(p, a)) if exit.holder != p.holder
      last <- through(exit, xIn = false)
    } yield first.then(last) -> Set(p.holder, exit.holder))
  }

  /** The most nanoERG `amount` of `token` sells for in one swap, or in `two`. */
  def sale(token: String, amount: Long, two: Boolean): Double =
    saleRoutes(ArbAsset.token(token), two).foldLeft(0.0)((most, r) => math.max(most, r.out(amount.toDouble))) * (1.0 + Slack)

  /** The least nanoERG that buys `amount` of `token`, infinite when no pool could sell that many. */
  def cost(token: String, amount: Long): Double =
    buyRoutes(ArbAsset.token(token)).foldLeft(Double.PositiveInfinity)((least, r) => math.min(least, r.in(amount.toDouble))) * (1.0 - Slack)

  /** What the first unit of `token` costs, at the least. */
  def unit(token: String): Double = buyRoutes(ArbAsset.token(token)).foldLeft(Double.PositiveInfinity)((least, r) => math.min(least, r.a)) * (1.0 - Slack)

  /** The most that selling from `lo` to `hi` of `token` leaves over `unit` nanoERG for each. */
  def gain(token: String, unit: Double, lo: Long, hi: Long, two: Boolean): Double = if (unit.isInfinite) 0.0
    else saleRoutes(ArbAsset.token(token), two).foldLeft(0.0)((most, r) => math.max(most, r.gain(unit / (1.0 + Slack), lo.toDouble, hi.toDouble))) * (1.0 + Slack)

  /** Whether `held` of one token could buy `amount` of another at a pool of the two. */
  def swaps(from: String, held: Long, to: String, amount: Long): Boolean = {
    val (a, b) = (ArbAsset.token(from), ArbAsset.token(to))
    a != b && between(a).filter(_.trades(b)).flatMap(p => through(p, xIn = p.x == a)).exists(_.in(amount.toDouble) * (1.0 - Slack) <= held.toDouble)
  }
}

private[zc] object ZcEstimate {
  /** How far estimates lean towards buying, over what rounding a unit of a scarce token can move them. */
  final val Slack = 0.01

  /** `routes` without those another beats at every size. */
  private def best(routes: Vector[ZcRoute]): Vector[ZcRoute] = routes.sortBy(r => (r.a, r.k)).foldLeft(Vector.empty[ZcRoute])((kept, r) =>
    if (kept.exists(o => o.k <= r.k && o.cap >= r.cap)) kept else kept :+ r)
}

/**
 * The boxes searches priced and found nothing in, by when, the last [[ZcTried.Most]] of them. A search prices only so many boxes, and
 * those it priced for nothing go behind the rest at the next, so no number of worthless ones keeps another from its turn.
 *
 * A search goes through several sets of pools, each with its own share of the time, and what one set cannot buy another may. So each
 * set, by its number under [[ZcTried.Sets]], keeps its own order: a box one priced for nothing keeps its place in every other.
 */
final class ZcTried {
  import ZcTried._

  private var turn = 0
  private val at = new java.util.LinkedHashMap[String, Array[Int]]

  /** 0 for a box `set` did not find worthless, else higher the later it did. */
  def order(boxId: String, set: Int = 0): Long = synchronized(Option(at.get(boxId)).fold(0L)(_(set).toLong))

  /** Notes that `set` priced `boxIds` for nothing. */
  def note(boxIds: Iterable[String], set: Int = 0): Unit = synchronized {
    turn += 1
    boxIds.foreach { id =>
      val turns = Option(at.remove(id)).getOrElse(new Array[Int](Sets))
      turns(set) = turn
      at.put(id, turns)
    }
    val it = at.entrySet().iterator()
    while (at.size > Most) { it.next(); it.remove() }
  }
}

object ZcTried {
  final val Most = 16384

  /** The most sets of pools one search has: every pool by where it may stand, and three for each market's token. */
  val Sets: Int = 3 + 3 * sigmafi.zc.ZcMarket.all.size
}
