package transactions.batching.lithosdex

import configs.VerifiedRegistry
import lithosdex.v2.{LD2Scripts, LD2Settlement, LD2SettlementBuilder}
import node.MutationConversions._
import node.NodeApi
import node.model.{MempoolOptions, NodeBox, SortDirection}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.BlockchainContext
import transactions.batching.Batcher

import scala.util.Try

/**
 * MewFinance token/token pools a settlement can list as venue kind 5. Every Mew pool runs one tree, so
 * one scan of that tree finds them all, confirmed boxes only, since initialization proves each venue
 * against the parent block's UTXO set.
 *
 * Anyone can make a Mew pool, and each listed venue costs initialization bytes, so only pools whose two
 * tokens are both on the shipped verified list count, and at most [[MaxPerPair]] per pair, deepest in
 * canonical X first. Nothing is found unless the singleton's venue types name the Mew tree at kind 5.
 */
object LD2MewPools {

  /** Most Mew pools listed on one pair. */
  final val MaxPerPair: Int = 2

  /** Whether the singleton's venue types list the Mew tree at kind 5. */
  def listed(singleton: LD2SettlementBuilder.Singleton): Boolean =
    singleton.venueTypes.lift(LD2Settlement.KindMewT2T).exists(_.sameElements(LD2Scripts.mewT2TPool.hashedPropBytes))

  /**
   * The Mew pools to list: confirmed, parsed as kind 5, both tokens verified, the deepest [[MaxPerPair]]
   * of each pair. The scan reads up to the batcher's ceiling; a failed read lists none.
   */
  def discover(api: NodeApi,
               ctx: BlockchainContext,
               singleton: LD2SettlementBuilder.Singleton,
               verified: VerifiedRegistry, reads: Option[LD2CandidateReads] = None): Try[Vector[(LD2SettlementBuilder.LegacyVenue, NodeBox)]] =
    if (!listed(singleton)) Try(Vector.empty)
    else scan(api, ctx, reads).map(found => select(found._1.filter { case (v, _) => bothVerified(v.entry, verified) }))

  /**
   * Every confirmed Mew token/token pool that parses as kind 5, whatever its tokens, up to the batcher's
   * ceiling, and whether that ceiling cut the scan short.
   */
  def scan(api: NodeApi,
           ctx: BlockchainContext,
           reads: Option[LD2CandidateReads] = None): Try[(Vector[(LD2SettlementBuilder.LegacyVenue, NodeBox)], Boolean)] = Try {
    val (found, exhausted) = utils.PagedScan.collect(Batcher.MaxScannedPerTemplate)(
      reads.map(_.byTree(LD2Scripts.MewT2TPoolTreeHex, SortDirection.Desc, filterSpent = false))
        .getOrElse(utils.PagedScan.byTree(api, LD2Scripts.MewT2TPoolTreeHex, SortDirection.Desc, MempoolOptions.ConfirmedOnly))) { indexed =>
      val raw = indexed.box
      if (raw.assets.size < 4) None
      else LD2ScanSupport.toInputWithContract(raw, LD2Scripts.mewT2TPool, LD2Scripts.MewT2TPoolTreeHex,
        raw.additionalRegisters.ordered, ctx)
        .flatMap(LD2SettlementBuilder.LegacyVenue.parse(_, LD2Settlement.KindMewT2T).toOption)
        .map(_ -> raw)
    }
    (found, !exhausted)
  }

  /** The deepest [[MaxPerPair]] pools of each pair, by canonical X reserve, ties by pool ID. */
  def select[A](found: Vector[(LD2SettlementBuilder.LegacyVenue, A)]): Vector[(LD2SettlementBuilder.LegacyVenue, A)] =
    found.groupBy { case (v, _) => Hex.toHexString(v.entry.tokenX) + ":" + Hex.toHexString(v.entry.tokenY) }
      .values.toVector
      .flatMap(_.sortBy { case (v, _) => (-v.entry.curX, v.idHex) }.take(MaxPerPair))
      .sortBy { case (v, _) => v.idHex }

  private def bothVerified(entry: LD2Settlement.Entry, verified: VerifiedRegistry): Boolean =
    Seq(entry.tokenX, entry.tokenY).forall(id => verified.token(Hex.toHexString(id)).isDefined)
}
