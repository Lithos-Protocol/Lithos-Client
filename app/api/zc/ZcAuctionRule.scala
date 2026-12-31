package api.zc

import transactions.batching.arb.{ArbAsset, ArbPool, ArbPoolKind}
import transactions.batching.sigmafi.zc.{ZcBondTerms, ZcCollateralArb, ZcDirectSale, ZcPricing, ZcRules}

/**
 * Whether selling a loan's collateral to `pools` raises the 110% its sale ends at, in one transaction or in parts. Every zcs1 client
 * answers by this rule. Pools that must stand first in a transaction count once in each.
 */
private[zc] final class ZcAuctionRule(pools: Iterable[ArbPool]) {

  import ZcAuctionRule._

  /** The deepest pools of each pair, those that must stand first apart from the others. */
  private val byPair: Map[Set[ArbAsset], Vector[ArbPool]] =
    pools.filter(ZcDirectSale.isVenue).toVector.groupBy(p => Set(p.x, p.y)).map { case (pair, all) =>
      pair -> all.groupBy(_.composable).values.flatMap(_.sortBy(p => (-depth(p), p.nft)).take(PoolsPerPair)).toVector
    }
  private val partners: Map[ArbAsset, Set[ArbAsset]] = byPair.keysIterator.flatMap(pair => pair.iterator.map(a => a -> (pair - a))).toVector
    .groupBy(_._1).map { case (a, all) => a -> all.flatMap(_._2).toSet }

  private def between(a: ArbAsset, b: ArbAsset): Vector[ArbPool] = byPair.getOrElse(Set(a, b), Vector.empty)

  /** One or two swaps from `from` to `to`. */
  private def paths(from: ArbAsset, to: ArbAsset): Vector[Path] =
    between(from, to).map(p => Vector(from -> p)) ++ (for {
      mid <- (partners.getOrElse(from, Set.empty) & partners.getOrElse(to, Set.empty)).toVector
      a <- between(from, mid)
      b <- between(mid, to)
      if fits(Vector(a, b))
    } yield Vector(from -> a, mid -> b))

  /** `bond`'s collateral without its fee reserve, which pays whoever starts the sale. */
  def sells(bond: ZcBondTerms): Boolean = {
    val owed = bond.market.tokenId.map(ArbAsset.token)
    // The loan's own currency in the collateral counts as raised
    val missing = ZcPricing.debtOf(bond.repayment) - ZcRules.ownHeld(bond)
    val onHand = if (owed.isEmpty) BigInt(0) else BigInt(bond.collateralErg) - OutputErg
    val lot = bond.collateral.filterNot(t => bond.market.tokenId.contains(t.tokenId)).map(t => ArbAsset.token(t.tokenId) -> t.amount)
    missing <= 0 || (missing.isValidLong && (atOnce(owed, missing.toLong, onHand, lot) || inParts(owed, missing, onHand, lot)))
  }

  /** One transaction that buys everything left, for `missing` of the loan's currency. */
  private def atOnce(owed: Option[ArbAsset], missing: Long, onHand: BigInt, lot: Seq[(ArbAsset, Long)]): Boolean = {
    // Each token sold whole for ERG: the pools it takes, and what they pay
    val sales = for ((token, amount) <- lot; path <- paths(token, ArbAsset.Erg); got <- sold(path, amount)) yield path.map(_._2) -> BigInt(got)
    owed match {
      case None => sales.exists { case (_, got) => got - missing >= Margin }
      case Some(currency) =>
        lazy val buys = for (path <- paths(ArbAsset.Erg, currency); cost <- costOf(path, missing)) yield path.map(_._2) -> BigInt(cost)
        // What a direct pool does not take of the token may still go for ERG
        def direct = lot.exists { case (token, amount) => between(token, currency).exists(pool =>
          costOf(Vector(token -> pool), missing).filter(_ <= amount).exists(cost => onHand >= Margin ||
            paths(token, ArbAsset.Erg).filter(path => fits(pool +: path.map(_._2))).exists(path =>
              sold(path, amount - cost).exists(_ + onHand >= Margin)))) }
        def throughErg = ((Vector.empty[ArbPool] -> BigInt(0)) +: sales).exists { case (through, got) =>
          buys.exists { case (bought, cost) => onHand + got - cost >= Margin && fits(through ++ bought) } }
        direct || throughErg
    }
  }

  /**
   * [[Parts]] equal parts of one token and the ERG, one after another, each through whichever route pays most for it at the pools the
   * parts before it left. Each stands in a transaction of its own, so different parts may use pools that cannot share one.
   */
  private def inParts(owed: Option[ArbAsset], missing: BigInt, onHand: BigInt, lot: Seq[(ArbAsset, Long)]): Boolean = {
    val erg = onHand - PartsMargin
    type Got = (Map[String, ArbPool], BigInt)
    def along(path: Path, amount: BigInt, from: Map[String, ArbPool]): Option[Got] =
      path.foldLeft(Option(from -> amount)) { case (at, (paid, pool)) => at.flatMap { case (state, in) =>
        if (in <= 0 || !in.isValidLong) None
        else {
          val now = state.getOrElse(pool.nft, pool)
          now.swap(in.toLong, now.x == paid).map(s => ArbPool.moved(state, s.after) -> BigInt(s.amountOut))
        }
      }}
    def raised(token: Option[(ArbAsset, Long)]): BigInt = {
      val units = token.fold(BigInt(0))(t => BigInt(t._2) / Parts)
      val sell = token.toVector.flatMap(t => paths(t._1, ArbAsset.Erg))
      val buy = owed.toVector.flatMap(paths(ArbAsset.Erg, _))
      // A box holding several pool states moves them all, so every pool on the way is followed from the start
      val start: Map[String, ArbPool] = byPair.valuesIterator.flatten.map(p => p.nft -> p).toMap
      (1 to Parts).foldLeft((start, BigInt(0))) { case ((moved, total), _) =>
        val exits = sell.flatMap(p => along(p, units, moved).map(p -> _))
        val options: Vector[Got] = if (owed.isEmpty) exits.map(_._2) else {
          val through = ((Vector.empty[(ArbAsset, ArbPool)] -> (moved -> BigInt(0))) +: exits).flatMap { case (first, (state, got)) =>
            buy.filter(second => fits((first ++ second).map(_._2))).flatMap(along(_, got + erg / Parts, state)) }
          val direct = if (erg < 0) Vector.empty
            else token.toVector.flatMap(t => between(t._1, owed.get).flatMap(p => along(Vector(t._1 -> p), units, moved)))
          through ++ direct
        }
        if (options.isEmpty) (moved, total) else { val (state, got) = options.maxBy(_._2); (state, total + got) }
      }._2
    }
    val goal = if (owed.isEmpty) missing + PartsMargin else missing
    (lot.filter(_._2 >= Parts).map(Option(_)) ++ (if (owed.isEmpty) Seq.empty else Seq(None))).exists(raised(_) >= goal)
  }

  /** What `amount` sells for along `path`. */
  private def sold(path: Path, amount: Long): Option[Long] = path.foldLeft(Option(amount)) { case (at, (paid, pool)) =>
    at.filter(_ > 0L).flatMap(in => pool.swap(in, pool.x == paid)).map(_.amountOut) }

  /** The least that buys `amount` along `path`. */
  private def costOf(path: Path, amount: Long): Option[Long] = path.foldRight(Option(amount)) { case ((paid, pool), at) =>
    at.filter(_ > 0L).flatMap(out => pool.swapAtLeast(out, pool.x == paid)).map(_.amountIn) }
}

private[zc] object ZcAuctionRule {
  private type Path = Vector[(ArbAsset, ArbPool)]

  /** The ERG a token loan's own outputs take, and what a buyer is left with: for one transaction, or for a sale in parts. */
  final val OutputErg = 2000000L
  final val Margin = 11000000L
  final val Parts = 20
  final val PartsMargin: Long = 5L * Margin

  private final val PoolsPerPair = 3

  private def depth(p: ArbPool): Double = ZcCollateralArb.poolReserve(p, xSide = true) * ZcCollateralArb.poolReserve(p, xSide = false)

  /** Whether one transaction can go through all of `route`: no box twice, one that must stand first at most, and the bank with no V2 pool. */
  private def fits(route: Vector[ArbPool]): Boolean = route.count(!_.composable) <= 1 && route.map(_.holder).distinct.size == route.size &&
    !(route.exists(_.kind == ArbPoolKind.SigmaUsdBank) && route.exists(_.kind == ArbPoolKind.LithosDexV2))
}
