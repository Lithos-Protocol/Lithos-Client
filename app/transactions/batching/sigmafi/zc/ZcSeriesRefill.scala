package transactions.batching.sigmafi.zc

import sigmafi.zc.ZcContracts
import state.synchronization.CompleteMempool
import transactions.batching.BatchingMempool
import transactions.batching.arb.{ArbBasis, ArbPool, ArbSwap}

/**
 * ERG sold to a SigUSD series for its SigUSD, and that SigUSD sold for ERG through `swap`, in one transaction: the series
 * gets `added` nanoERG and pays `paid`, which the swap's pool buys for more than `added`.
 */
final case class ZcRefill(pool: ZcSeriesPool, added: Long, paid: Long, swap: ArbSwap) {
  /** nanoERG the swap pays over what the series gets. */
  def gain: Long = Math.subtractExact(swap.amountOut, added)
}

/**
 * Refills of the ERG a SigUSD series pays its loans' boxes, reserves and fees with. Below its target it buys ERG from anyone
 * at the oracle price plus a premium, and makes no loans once it runs out. Here an ERG/SigUSD pool supplies that ERG against
 * the series' own SigUSD, `[ERG pool, series pool] -> [ERG pool, series pool, gain]`, so no wallet or stake box takes part.
 */
object ZcSeriesRefill {

  /** The least nanoERG the contract takes in one refill. */
  final val MinAdded = 10000000L

  /** The SigUSD `added` nanoERG must be given for at most: `paid` for at least this many nanoERG. */
  private def leastAdded(pool: ZcSeriesPool, paid: Long, price: Long): BigInt = BigInt(MinAdded).max(
    ZcPricing.ceilDiv(BigInt(paid) * price * 10000, BigInt(100) * (10000L + pool.terms.refillPremiumBps)))

  /** Why `pool` buys no ERG between the heights `h` and `last`, or None. */
  def refusal(pool: ZcSeriesPool, oracle: ZcOracle, h: Long, last: Long): Option[String] =
    if (pool.market.tokenId.isEmpty) Some("an ERG series pays its costs from its own cash")
    else if (ZcSeries.refillGap(pool, last) < MinAdded) Some("the series needs no ERG")
    else if (pool.cash < 2L) Some("the series has no SigUSD to pay with")
    else if (!ZcPricing.underRentAge(pool.box.creationHeight.toLong, last)) Some("the pool box is due for storage rent")
    else if (oracle.price <= 0L || oracle.box.creationHeight > h || last - oracle.box.creationHeight > pool.terms.oracleAge)
      Some(s"the oracle is older than the series' ${pool.terms.oracleAge} blocks")
    else None

  /**
   * The refill of `pool` that gains most through one of `venues`, when it gains at least `least`, valid from the height `h`
   * to `last`. It may stop short of the target, where selling more SigUSD would move the venue's price too far.
   */
  def best(pool: ZcSeriesPool, oracle: ZcOracle, venues: Iterable[ArbPool], h: Long, last: Long, least: Long): Option[ZcRefill] =
    if (refusal(pool, oracle, h, last).isDefined) None
    else {
      // The contract keeps a SigUSD pool's third token, so one raw unit has to stay
      val most = ZcSeries.refillCost(pool, last, oracle.price).min(pool.cash - 1L).toLong
      venues.iterator.filter(v => ZcDirectSale.sellsForErg(v) && v.y.tokenId.contains(ZcContracts.SigUsdId)).flatMap { venue =>
        def gain(paid: Long): BigInt = BigInt(venue.quote(paid, xIn = false)) - leastAdded(pool, paid, oracle.price)
        // What a venue pays bends down as it is sold more, and what the series needs for it grows in a straight line
        var (lo, hi) = (1L, most)
        while (hi - lo > 2L) {
          val third = (hi - lo) / 3L
          if (gain(lo + third) < gain(hi - third)) lo = lo + third + 1L else hi = hi - third
        }
        (lo to hi).filter(gain(_) >= least).sortBy(p => -gain(p)).headOption
          .flatMap(paid => venue.swap(paid, xIn = false).map(ZcRefill(pool, leastAdded(pool, paid, oracle.price).toLong, paid, _)))
      }.toVector.sortBy(r => (-r.gain, r.swap.pool.nft)).headOption.filter(_.gain >= least)
    }

  /** Whether any series of `book` could be refilled at `height`, before anything is read or priced. */
  def wanted(book: ZcBook, height: Long): Boolean = book.boxes.valuesIterator.map(_.record).exists {
    case p: ZcSeriesPool => ZcSeries.refillGap(p, height) >= MinAdded
    case _ => false
  }

  /** The series of `book` short of ERG at `height`, as `basis` leaves them, with the transaction that made each, neediest first. */
  def standing(book: ZcBook, basis: ArbBasis, resolver: ZcResolver, excluded: Set[String],
               height: Long): Vector[(ZcSeriesPool, Option[String])] = {
    val created = basis.created.flatMap(c => ZcBoxes.read(c.box).collect { case p: ZcSeriesPool => p -> Option(c.txId) })
    val moved = created.map(_._1.unitId).toSet
    val confirmed = book.boxes.valuesIterator.map(_.record).collect {
      case p: ZcSeriesPool if !basis.spent.contains(p.boxId) && !moved(p.unitId) => p -> Option.empty[String]
    }
    (created ++ confirmed).filter { case (p, _) => ZcSeries.refillGap(p, height) >= MinAdded && !excluded(p.boxId) &&
      ZcSeries.originRefusal(p, resolver.knownOrigin(p.unitId)).isEmpty }
      .sortBy { case (p, _) => (-ZcSeries.refillGap(p, height), p.unitId) }
  }

  /** The oracle box a transaction after `basis` can read, with the transaction that made it. None once it is spent and gone. */
  def oracleAt(book: ZcBook, basis: ArbBasis): Option[(ZcOracle, Option[String])] = book.oracle.flatMap { o =>
    if (!basis.spent.contains(o.box.boxId)) Some(o -> None)
    else basis.created.flatMap(c => ZcBoxes.oracle(c.box).map(_ -> Option(c.txId))) match {
      case Vector(only) => Some(only)
      case _ => None
    }
  }

  /**
   * The series pools a build on `basis` leaves to the people moving them, or None when it refills nothing: with `snapshot`
   * taken on another block, or while an oracle refresh is pending that `basis` does not carry, as its price is newer.
   */
  def held(book: ZcBook, snapshot: CompleteMempool.Snapshot, basis: ArbBasis): Option[Set[String]] = {
    val stale = book.oracle.forall(o => snapshot.spent.contains(o.box.boxId) && !basis.spent.contains(o.box.boxId))
    if (stale || !snapshot.anchor.equalsIgnoreCase(book.headerId)) None
    else Some(ZcSeriesPlanner.movedByHand(book, BatchingMempool.spenders(snapshot), BatchingMempool.creators(snapshot)))
  }

  /** Whether a transaction that leaves `next` where `before` stood only sold it ERG. */
  def sold(before: ZcSeriesPool, next: ZcSeriesPool): Boolean = before.market.tokenId.isDefined && next.unitId == before.unitId &&
    next.state == before.state && next.held == before.held && next.ergHeld > before.ergHeld && next.cash < before.cash
}
