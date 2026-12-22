package transactions.batching.lithosdex

import lithosdex.v2.{LD2Settlement, LD2SettlementBuilder, LD2Swaps}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory

import scala.collection.concurrent.TrieMap
import scala.util.Try

/**
 * The venues a settlement lists, chosen the same way by the batcher that builds blocks and the API
 * that plans orders for them. An order naming a venue the block left out cannot fill.
 */
object LD2VenueRoster {

  private val logger  = LoggerFactory.getLogger("LD2VenueRoster")
  private val dropped = new LogOnce(256)

  /** Venues in a block's list. Each needs its box in the initialization's parent-UTXO proof. */
  final val MaxVenues = 32
  /** CL positions listed on one pair. */
  final val MaxPositionsPerPair = 8

  /**
   * The configured pools outside LithosDex, with at most one ErgoDEX pool per pair.
   *
   * ErgoDEX pools and the V1 hub need output 0, so a batch trades at most one of them. A second on
   * the pair would stand untraded, and its price band alone can refuse a large batch. The first
   * configured pool on a pair is listed, and the V1 hub takes ERG/LIT while it is listed.
   *
   * The choice never follows reserves: orders already on chain name the listed pool, so a choice
   * that moved with depth would strand them. A pool that fails to load keeps its place for the same
   * reason, once its pair is known.
   *
   * Mew pools need no output 0, so any number pass through.
   */
  final class ConfiguredPools(configured: Vector[(ErgoId, Byte)]) {
    private val logger = LoggerFactory.getLogger(classOf[ConfiguredPools])
    private val known  = TrieMap.empty[String, String] // a pool NFT's pair, which never changes
    private val warned = TrieMap.empty[String, Unit]

    /**
     * Load the pools to list, in configured order. `hubPair` is the pair the V1 hub occupies, when
     * it is listed. A pool whose pair is already taken is not read again.
     */
    def load(hubPair: Option[(Array[Byte], Array[Byte])])
            (read: (ErgoId, Byte) => Try[LD2SettlementBuilder.LegacyVenue]): Vector[LD2SettlementBuilder.LegacyVenue] = {
      var taken = hubPair.map(pair => LD2ArbSource.pairKey(pair) -> "the V1 hub").toMap
      configured.distinct.flatMap { case (nft, kind) =>
        val id     = nft.toString
        val single = LD2Settlement.isOnePerTx(kind)
        def claim(pair: String): Boolean = !single || (taken.get(pair) match {
          case Some(holder) =>
            if (warned.putIfAbsent(id, ()).isEmpty)
              logger.warn(s"Configured ErgoDEX pool $id shares its pair with $holder and is not listed. " +
                "Keep one pool per pair in lithosdex-v2.settlement.legacyVenues")
            false
          case None =>
            taken += pair -> id
            true
        })
        known.get(id) match {
          case Some(pair) => if (claim(pair)) read(nft, kind).toOption else None
          case None => read(nft, kind).toOption.filter { venue =>
            val pair = LD2ArbSource.pairKey(venue.pair)
            known.put(id, pair)
            claim(pair)
          }
        }
      }
    }
  }

  /**
   * A block's venue list in priority order, capped at [[MaxVenues]]. The ERG/LIT hubs and
   * full-range pools come first, since LIT fees and LD2_BuyLit boxes price on them, then Mew pools
   * and the configured pools, which chained orders name as permanent venues. CL positions, which
   * anyone can open, fill what is left, the deepest first.
   */
  def select(params: LD2Settlement.Params,
             hub: Option[LD2SettlementBuilder.V2Venue],
             v1Hub: Option[LD2SettlementBuilder.V1HubVenue],
             fullRanges: Seq[LD2SettlementBuilder.V2Venue],
             mewPools: Seq[LD2SettlementBuilder.LegacyVenue],
             configured: Seq[LD2SettlementBuilder.LegacyVenue],
             positions: Seq[LD2SettlementBuilder.V2Venue]): Vector[LD2SettlementBuilder.Venue] = {
    val ranked: Vector[LD2SettlementBuilder.Venue] =
      (hub.toVector ++ v1Hub ++ fullRanges ++ mewPools ++ configured ++ positions)
        .foldLeft(Vector.empty[LD2SettlementBuilder.Venue])((kept, v) => if (kept.exists(_.idHex == v.idHex)) kept else kept :+ v)
    listable(params, ranked).take(MaxVenues)
  }

  /** Full-range pools, deepest in ERG first. */
  def rankFullRanges[A](found: Seq[A], prices: LD2ArbSource.ErgPrices)(pool: A => LD2Swaps.Pool): Vector[A] =
    found.toVector.sortBy(item => depthOrder(pool(item), prices))

  /** The deepest [[MaxPositionsPerPair]] positions of each pair, deepest first. */
  def rankPositions[A](found: Seq[A], prices: LD2ArbSource.ErgPrices)(pool: A => LD2Swaps.Pool): Vector[A] =
    found.groupBy(item => LD2ArbSource.pairKey(pool(item).canonicalPair)).values.toVector
      .flatMap(_.sortBy(item => depthOrder(pool(item), prices)).take(MaxPositionsPerPair))
      .sortBy(item => depthOrder(pool(item), prices))

  private def depthOrder(pool: LD2Swaps.Pool, prices: LD2ArbSource.ErgPrices): (BigInt, String) =
    (-LD2ArbSource.ergDepth(pool, prices), pool.id.toString)

  /**
   * Drop V2 venues that would block their pair. A batch must leave every V2 pool it trades inside
   * the no-arb band of every listed in-range venue on the pair, at any depth. A venue outside the
   * band of the pair's deepest in-range venue therefore stays listed only if an arb can close its
   * gap; a dust pool priced off market would otherwise fail every batch on the pair. A venue out
   * of range, such as a one-sided range order, never binds the check and always stays, and so does
   * every venue of a pair with none in range. The input order, and so the venue cap's priority, is
   * kept.
   */
  private def listable(params: LD2Settlement.Params,
                       venues: Vector[LD2SettlementBuilder.Venue]): Vector[LD2SettlementBuilder.Venue] = {
    val deepestByPair = venues.groupBy(v => LD2ArbSource.pairKey(v.pair)).flatMap { case (key, onPair) =>
      onPair.filter(_.entry.inRange).sortBy(v => (-v.entry.curX, v.idHex)).headOption.map(key -> _)
    }
    venues.filter { venue =>
      deepestByPair.get(LD2ArbSource.pairKey(venue.pair)).forall { deepest =>
        val listed = !venue.isV2 || !venue.entry.inRange || venue.idHex == deepest.idHex ||
          (!LD2Settlement.bandAbove(venue.entry, deepest.entry) && !LD2Settlement.bandAbove(deepest.entry, venue.entry)) ||
          LD2SettlementBuilder.planArbitrage(params, Seq(deepest.entry, venue.entry), Seq(deepest, venue), minSurplusX = 1L).nonEmpty
        if (!listed) dropped(venue.idHex, (venue.entry.curX, venue.entry.curY)) {
          val gapBps = (midpoint(venue.entry) / midpoint(deepest.entry) - 1.0) * 10000.0
          logger.info(f"V2 venue ${venue.idHex} is not listed on pair ${LD2ArbSource.pairKey(venue.pair)}: its price is " +
            f"$gapBps%+.2f bps from the deepest venue ${deepest.idHex}, past their fees, and no arb closes that")
        }
        listed
      }
    }
  }

  /** Raw Y per raw X, virtual offsets included. */
  private def midpoint(e: LD2Settlement.Entry): Double =
    (e.curY.toDouble + e.virtualY.toDouble) / (e.curX.toDouble + e.virtualX.toDouble)
}
