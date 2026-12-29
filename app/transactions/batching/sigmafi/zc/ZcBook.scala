package transactions.batching.sigmafi.zc

import node.model.{NodeAsset, NodeBox, NodeTransaction}
import org.bouncycastle.util.encoders.Hex
import scorex.crypto.hash.Blake2b256
import sigmafi.zc.{ZcContracts, ZcKind, ZcMarket}
import state.messages.{BlockTx, TxOutput}
import state.synchronization.CompleteMempool
import transactions.batching.tracking.BlockKept

import scala.collection.immutable.TreeSet
import scala.util.Try

/**
 * One transaction as the book reads it: the boxes it spends, and only the outputs that can matter (a ZC tree or
 * the oracle NFT), each keeping its own index. `carried` lists the scripts it discloses, by hash, and is built
 * only when one of its new boxes names a hash the client cannot resolve yet: variable 64 on any input, then its
 * input and output trees, each at most [[ZcTx.MaxScriptChars]] long.
 */
final class ZcTx(val id: String, val inputs: IndexedSeq[String], val outputs: Seq[NodeBox],
                 extensions: () => Seq[Map[String, String]], trees: () => Seq[String],
                 val resolvedFirstMinter: Option[ZcRecord] = None,
                 val hasResolvedFirstInput: Boolean = false) {
  lazy val carried: Map[String, String] =
    (extensions().flatMap(_.get(ZcTx.DisclosureVar).toSeq.flatMap(ZcBoxes.disclosedTrees)) ++ trees())
      .filter(t => t.length <= ZcTx.MaxScriptChars)
      .flatMap(t => Try(Hex.toHexString(Blake2b256.hash(Hex.decode(t)))).toOption.map(_ -> t.toLowerCase)).toMap
}

object ZcTx {

  /** The context variable zcs1 script disclosure writes, on `INPUTS(0)` by writers and on any input by readers. */
  final val DisclosureVar = "64"

  /** The longest script kept: a box script is at most 4,096 bytes. */
  final val MaxScriptChars = 8192

  def relevant(box: NodeBox): Boolean = ZcContracts.classify(box.ergoTree).isDefined || ZcBoxes.holdsOracleNft(box)

  /** A transaction read from the node, whose input trees it does not carry. */
  def of(tx: NodeTransaction): ZcTx =
    new ZcTx(tx.id, tx.inputs.map(_.boxId).toIndexedSeq, tx.outputs.filter(relevant),
      () => tx.inputs.map(_.spendingProof.extension), () => tx.outputs.map(_.ergoTree))

  /** A transaction of an indexed block, with the input boxes the block resolved. */
  def of(tx: BlockTx, resolved: Map[String, TxOutput]): ZcTx = {
    val firstOut = tx.inputs.headOption.flatMap(i => resolved.get(i.id))
    val firstMinter = firstOut.flatMap(o => ZcBoxes.read(nodeBox(o))).filter(ZcBook.isMinter)
    new ZcTx(tx.id, tx.inputs.map(_.id).toIndexedSeq, tx.outputs.filter(relevantOutput).map(nodeBox),
      () => tx.inputs.flatMap(_.spendingProof.map(_.ext)),
      () => tx.inputs.flatMap(i => resolved.get(i.id).map(_.ergoTree)) ++ tx.outputs.map(_.ergoTree),
      resolvedFirstMinter = firstMinter, hasResolvedFirstInput = firstOut.isDefined)
  }

  private val oracleNftBytes = Hex.decode(ZcContracts.OracleNft)

  private def relevantOutput(o: TxOutput): Boolean =
    ZcContracts.classify(o.ergoTree).isDefined || o.assets.exists(t => java.util.Arrays.equals(t.id.getBytes, oracleNftBytes))

  private def nodeBox(o: TxOutput): NodeBox =
    NodeBox(o.id, o.txId, o.value, o.index, o.creationHeight, o.ergoTree,
      o.assets.map(t => NodeAsset(t.id.toString, t.amount)),
      node.model.NodeRegisters(o.registers.zipWithIndex.map { case (r, i) => s"R${i + 4}" -> r }.toMap))
}

/** A ZC box in the confirmed book, and the height of the block that created it. */
final case class ZcEntry(record: ZcRecord, height: Int) {
  def boxId: String = record.boxId
  def value: Long = record.box.value
}

/**
 * The box whose id is `token` was spent as INPUTS(0) of `txId` under a minting contract and the token exists:
 * zcs1's origin proof for a bond asset (`Order`, `PricedOrder`), shares (a share mint request) or a receipt
 * (`WrapMint`). For shares `terms` is the request's R8 (N, fees, auction) and `held` the bond unit it held; for a
 * receipt `held` is the wrapped token. For a series' units `terms` are the series' terms, `held` its slot token and
 * `rules` the ones it chose. `height` is None while the transaction is in the mempool. `created` is the
 * spent box's own creation height, which decides how long offers and series take the token as proven.
 */
final case class ZcOrigin(token: String, kind: ZcKind, market: Option[ZcMarket], txId: String, height: Option[Int],
                          terms: IndexedSeq[Long], held: Option[NodeAsset], created: Option[Int] = None,
                          rules: Option[ZcSeriesRules] = None)

object ZcOrigin {
  def of(minter: ZcRecord, txId: String, height: Option[Int]): ZcOrigin = minter match {
    case r: ZcShareRequest => ZcOrigin(r.boxId, r.script.kind, r.script.market, txId, height, r.terms,
      r.box.assets.headOption, Some(r.box.creationHeight))
    case r: ZcWrapRequest => ZcOrigin(r.boxId, r.script.kind, None, txId, height, IndexedSeq.empty, Some(r.wrapped),
      Some(r.box.creationHeight))
    case r: ZcSeriesRequest => ZcOrigin(r.boxId, r.script.kind, Some(r.market), txId, height, r.terms.values,
      Some(r.slotToken), Some(r.box.creationHeight), Some(r.rules))
    case r => ZcOrigin(r.boxId, r.script.kind, r.script.market, txId, height, IndexedSeq.empty, None,
      Some(r.box.creationHeight))
  }
}

/** What applying one block changed, so it can be undone after a fork. Evicted boxes count as removed. */
final case class ZcApplied(height: Int, headerId: String, parentId: String, removed: Vector[ZcEntry], added: Vector[String],
                           oracleRemoved: Vector[(NodeBox, Int)], oracleAdded: Vector[String],
                           originsAdded: Vector[String], originsDropped: Vector[ZcOrigin],
                           prevCut: Boolean = false, prevStateCut: Boolean = false, prevMinterCut: Boolean = false)

/**
 * Every unspent ZC box as of block `headerId` at `height`, kept from blocks. Boxes are indexed by their first token
 * (a bond's or vault's reserve, an ask's token for sale), by the party hash they name, and by market and eviction score,
 * which decide what stays when the book is full ([[ZcBook.victim]]).
 * `oracleBoxes` holds every box carrying the oracle NFT; the oracle is read only when exactly one does. `origins`
 * holds the mints seen for tokens whose state box is in the book. `cut` says any box was evicted or left out;
 * `stateCut` says a state box was evicted or a state-script scan hit the scan limit; `minterCut` says a minter box
 * (`Order`, `PricedOrder`, `ShareRequest`, `WrapRequest`) was evicted or its scan hit the scan limit. `unconfirmed` names
 * the boxes [[withMempool]] laid over the confirmed ones for one build, and is empty in every tracked book.
 */
final case class ZcBook(height: Int, headerId: String, boxes: Map[String, ZcEntry], byToken: Map[String, Set[String]],
                        byParty: Map[String, Set[String]], byValue: Map[String, TreeSet[(Long, String)]],
                        oracleBoxes: Map[String, (NodeBox, Int)], origins: Map[String, ZcOrigin],
                        history: Vector[ZcApplied], cut: Boolean, scannedAt: Int,
                        stateCut: Boolean = false, minterCut: Boolean = false,
                        unconfirmed: Set[String] = Set.empty) extends BlockKept[ZcBook] {

  import ZcBook._

  /** The oracle pool's state, when exactly one confirmed box carries its NFT and reads. */
  lazy val oracle: Option[ZcOracle] =
    if (oracleBoxes.size == 1) ZcBoxes.oracle(oracleBoxes.head._2._1) else None

  /**
   * This book reading `pending`, a refresh's oracle box still in the mempool, as its oracle. For planning a build
   * only: no block is ever applied to it.
   */
  def withOracle(pending: ZcOracle): ZcBook = copy(oracleBoxes = Map(pending.box.boxId -> (pending.box -> height)))

  /**
   * This book without `spent` and with `pending`, boxes still in the mempool, as if the next block had made them. For
   * planning a build only: no block is ever applied to it.
   */
  def withMempool(spent: Set[String], pending: Seq[ZcRecord]): ZcBook = {
    val b = new Builder(this)
    boxes.valuesIterator.filter(e => spent.contains(e.boxId)).foreach(b.remove)
    val added = pending.filterNot(r => b.boxes.contains(r.boxId))
    added.foreach(r => b.add(ZcEntry(r, height + 1)))
    b.result(height, headerId, history).copy(unconfirmed = added.map(_.boxId).toSet)
  }

  def entry(boxId: String): Option[ZcEntry] = boxes.get(boxId)

  /** Every box whose first token is `token`. */
  def holding(token: String): Seq[ZcEntry] = byToken.getOrElse(token, Set.empty).toSeq.flatMap(boxes.get)

  /** Every box naming `partyHash` as its owner, borrower or seller. */
  def namedBy(partyHash: String): Seq[ZcEntry] = byParty.getOrElse(partyHash, Set.empty).toSeq.flatMap(boxes.get)

  /**
   * The state box of a bond asset, share, receipt or series unit: the one live bond or settlement holding two units,
   * the share vault holding N+1 shares, the wrap vault holding two receipts, or the pool holding the units not in
   * circulation. None when no box or several do.
   */
  def stateOf(token: String): Option[ZcEntry] = holding(token).filter(isState) match {
    case Seq(one) => Some(one)
    case _ => None
  }

  def idAt(at: Int): Option[String] =
    if (at == height) Some(headerId)
    else history.find(_.height == at).map(_.headerId).orElse(history.find(_.height == at + 1).map(_.parentId))

  def base: Int = history.headOption.map(_.height - 1).getOrElse(height)

  /**
   * This book with block `blockId` applied. Each transaction in order drops the boxes it spends and adds the ZC
   * boxes it creates, a state box only when the transaction moves its token from a tracked state box or mints it.
   * A mint whose INPUTS(0) is a tracked order or request records the token's origin, and a token left with no
   * state box loses its origin. Returns the scripts disclosed for hashes the new boxes name that `known` lacks.
   */
  def applied(blockHeight: Int, blockId: String, parentId: String, txs: Seq[ZcTx], cap: Int,
              known: String => Boolean): (ZcBook, Map[String, String]) = {
    require(parentId == headerId && blockHeight == height + 1,
      s"block $blockId at $blockHeight does not follow $headerId at $height")
    val b = new Builder(this)
    var found = Map.empty[String, String]
    var removed = Vector.empty[ZcEntry]
    var added = Vector.empty[String]
    var oracleRemoved = Vector.empty[(NodeBox, Int)]
    var oracleAdded = Vector.empty[String]
    var minted = Vector.empty[String]
    var emptied = Set.empty[String]
    txs.foreach { tx =>
      val minter = tx.inputs.headOption.flatMap(b.boxes.get).map(_.record).filter(isMinter).orElse(tx.resolvedFirstMinter)
      val allowUnseenMinter = b.minterCut && !tx.hasResolvedFirstInput
      // The tokens whose state box this transaction spends: the only way two units or N+1 shares can move
      val moved = tx.inputs.flatMap(b.boxes.get).flatMap(e => movable(e.record)).toSet
      tx.inputs.foreach { in =>
        b.boxes.get(in).foreach { gone =>
          b.remove(gone)
          removed :+= gone
          if (isState(gone)) firstToken(gone).foreach(emptied += _)
        }
        b.oracleBoxes.get(in).foreach { gone => b.oracleBoxes -= in; oracleRemoved :+= gone }
      }
      tx.outputs.foreach { out =>
        if (ZcBoxes.holdsOracleNft(out) && !b.oracleBoxes.contains(out.boxId)) {
          b.oracleBoxes += out.boxId -> (out -> blockHeight)
          oracleAdded :+= out.boxId
        }
        ZcBoxes.read(out).filter(r => admissible(r, moved, minter, tx.inputs.headOption, b.stateCut, allowUnseenMinter)).foreach { record =>
          val entry = ZcEntry(record, blockHeight)
          val admitted = if (b.boxes.contains(record.boxId)) None else b.admit(entry, cap)
          admitted.foreach { evicted =>
            evicted.foreach { e =>
              removed :+= e
              if (isState(e)) firstToken(e).foreach(emptied += _)
            }
            added :+= record.boxId
            record.scriptHash.filterNot(h => known(h) || found.contains(h))
              .foreach(h => tx.carried.get(h).foreach(tree => found += h -> tree))
          }
        }
      }
      minter.filter(m => !b.origins.contains(m.boxId) && tx.outputs.exists(_.assets.exists(_.tokenId == m.boxId)))
        .foreach { m =>
          b.origins += m.boxId -> ZcOrigin.of(m, tx.id, Some(blockHeight))
          minted :+= m.boxId
        }
    }
    // A token whose state box left the book and was not replaced has nothing left for its origin to prove
    val dropped = emptied.toVector.filter(t => b.origins.contains(t) && !b.holdsState(t)).map(b.origins)
    dropped.foreach(o => b.origins -= o.token)
    val applied = ZcApplied(blockHeight, blockId, parentId, removed, added, oracleRemoved, oracleAdded, minted, dropped,
      prevCut = cut, prevStateCut = stateCut, prevMinterCut = minterCut)
    (b.result(blockHeight, blockId, trimmed(history :+ applied, cap)), found)
  }

  /** This book as it stood at `at`, undoing retained blocks above it, or None when `at` is below [[base]]. */
  def rolledBackTo(at: Int): Option[ZcBook] =
    if (at < base || at > height) None
    else Some(history.reverseIterator.takeWhile(_.height > at).foldLeft(this) { (state, block) =>
      val b = new Builder(state)
      val added = block.added.toSet
      block.added.foreach(id => b.boxes.get(id).foreach(b.remove))
      // A box the block both added and spent was never in the book before it
      block.removed.filterNot(e => added.contains(e.boxId)).foreach(b.add)
      val oracleAdded = block.oracleAdded.toSet
      block.oracleAdded.foreach(id => b.oracleBoxes -= id)
      block.oracleRemoved.filterNot(o => oracleAdded.contains(o._1.boxId)).foreach(o => b.oracleBoxes += o._1.boxId -> o)
      val originsAdded = block.originsAdded.toSet
      block.originsAdded.foreach(t => b.origins -= t)
      // A token both minted and dropped in the same block had no origin before the block
      block.originsDropped.filterNot(o => originsAdded.contains(o.token)).foreach(o => b.origins += o.token -> o)
      b.cut = block.prevCut
      b.stateCut = block.prevStateCut
      b.minterCut = block.prevMinterCut
      b.result(block.height - 1, block.parentId, state.history.dropRight(1))
    })
}

object ZcBook {

  /** Blocks kept for undoing a fork and validating unsettled origins (must exceed [[ZcResolver.Settled]]). */
  final val MaxHistory = 32

  /** The kinds whose box is a token's state box. */
  val StateKinds: Set[ZcKind] = Set(ZcKind.Bond, ZcKind.BondVault, ZcKind.FractionalVault, ZcKind.DutchAuctionVault,
    ZcKind.WrapVault, ZcKind.SeriesPool)

  val MinterKinds: Set[ZcKind] = Set(ZcKind.Order, ZcKind.PricedOrder, ZcKind.FractionalMint, ZcKind.DutchAuctionMint,
    ZcKind.WrapMint, ZcKind.SeriesMint)

  def isState(e: ZcEntry): Boolean = StateKinds.contains(e.record.script.kind)

  private def firstToken(e: ZcEntry): Option[String] = e.record.box.assets.headOption.map(_.tokenId)

  /** The kinds whose spending as INPUTS(0) mints a token named after the spent box. */
  def isMinter(r: ZcRecord): Boolean = r match {
    case _: ZcOrder | _: ZcShareRequest | _: ZcWrapRequest | _: ZcSeriesRequest => true
    case _ => false
  }

  /**
   * The tokens spending `r` lets a new box hold as proof: a state box's own, and the slot token, which only a series' pool
   * and its genuine slots ever hold.
   */
  private[zc] def movable(r: ZcRecord): Seq[String] = r match {
    case p: ZcSeriesPool => Seq(p.unitId, p.slotToken)
    case s: ZcSeriesSlot => Seq(s.marker.tokenId)
    case _ if StateKinds.contains(r.script.kind) => r.box.assets.headOption.map(_.tokenId).toSeq
    case _ => Seq.empty
  }

  /**
   * Whether a new box may join the book. A state box's reserve can only come from the token's previous state box
   * or its mint, so one made any other way is hand-made and proves nothing. Once a state box was cut (`stateCut`)
   * any state box joins on value alone; if only minters were cut (`minterCut`), a fresh EIP-4 mint naming `INPUTS(0)`
   * is still admitted while forged copies of unrelated existing tokens stay rejected. Downstream consumers
   * (`ZcMatcher`, `ZcReads`, `ZcCollateralArb`) still verify `resolver.origin` before trusting any state box. A series
   * slot joins only when its slot token comes from the pool or another slot.
   */
  private[zc] def admissible(r: ZcRecord, moved: Set[String], minter: Option[ZcRecord], firstInput: Option[String],
                             stateCut: Boolean, minterCut: Boolean): Boolean = r match {
    case s: ZcSeriesSlot => stateCut || moved.contains(s.marker.tokenId)
    case _ => !StateKinds.contains(r.script.kind) || stateCut || r.box.assets.headOption.exists { t =>
      moved.contains(t.tokenId) || minter.exists(_.boxId == t.tokenId) ||
        (minterCut && firstInput.contains(t.tokenId))
    }
  }

  /**
   * `history` with its oldest blocks dropped while the boxes it holds for undoing exceed `cap`, keeping the newest
   * block. A fork deeper than what is left rescans instead.
   */
  private def trimmed(history: Vector[ZcApplied], cap: Int): Vector[ZcApplied] = {
    var kept = history.takeRight(MaxHistory)
    var held = kept.map(_.removed.size).sum
    while (kept.size > 1 && held > cap) {
      held -= kept.head.removed.size
      kept = kept.tail
    }
    kept
  }

  /** Conservative nanoERG floor per raw SigUSD cent (0.01 ERG/cent = 1 ERG/$1) for cap ranking. */
  private final val SigUsdRankFloorPerRaw: Long = 10000000L
  /** Maximum value score within one tier, well below [[StatePriorityOffset]]. */
  private final val MaxTierValue: Long = 1000000000000000000L
  /** Offset ensuring state boxes (`Bond`, `BondVault`, `ShareVault`, `WrapVault`) always outrank non-state boxes. */
  private final val StatePriorityOffset: Long = 2000000000000000000L

  /**
   * Eviction score for `e`: state boxes always outrank non-state boxes, and SigUSD holdings add a conservative
   * ERG-equivalent floor so low-ERG SigUSD positions are not evicted by dust spam. A series' slots rank as state boxes: they
   * hold little, and a pool missing one is not worked.
   */
  def evictionScore(e: ZcEntry): Long = {
    val sigUsd = e.record.box.assets.collect {
      case a if a.tokenId.equalsIgnoreCase(ZcContracts.SigUsdId) => BigInt(a.amount)
    }.sum
    val combined = (BigInt(e.value) + sigUsd * SigUsdRankFloorPerRaw).min(BigInt(MaxTierValue)).toLong
    if (outranks(e)) StatePriorityOffset + combined else combined
  }

  private def outranks(e: ZcEntry): Boolean = isState(e) || e.record.script.kind == ZcKind.SeriesSlot

  /** The market `e` counts towards when the book is full, or one name for the boxes every market shares. */
  private[zc] def quotaOf(e: ZcEntry): String = e.record.script.market.fold("shared")(_.name)

  /** How many groups share a full book: each market, and the boxes with none. */
  private final val Quotas = ZcMarket.all.size + 1

  /**
   * The box a full book of `cap` drops to take `e`, or None when `e` stays out. A market under an even share of the book
   * always finds room, at the expense of the one holding most; past its share a box has to outrank the lowest of those
   * that also passed theirs. So no market crowds out another, whose boxes hold little that this client can value. A box
   * that is no token's state never takes the place of one that is.
   */
  private[zc] def victim(ranks: Map[String, TreeSet[(Long, String)]], e: ZcEntry, cap: Int): Option[(Long, String)] = {
    val share = cap / Quotas
    val own = ranks.get(quotaOf(e)).fold(0)(_.size)
    val score = evictionScore(e)
    val lowest =
      if (own < share) ranks.toSeq.maxBy { case (name, set) => (set.size, name) }._2.headOption
      else ranks.toSeq.collect { case (name, set) if set.size > share || name == quotaOf(e) => set.head }.sorted.headOption
        .filter(_._1 < score)
    lowest.filter(l => outranks(e) || l._1 < StatePriorityOffset)
  }

  private[zc] def ranked(ranks: Map[String, TreeSet[(Long, String)]], e: ZcEntry): Map[String, TreeSet[(Long, String)]] = {
    val name = quotaOf(e)
    ranks.updated(name, ranks.getOrElse(name, TreeSet.empty[(Long, String)]) + (evictionScore(e) -> e.boxId))
  }

  private[zc] def unranked(ranks: Map[String, TreeSet[(Long, String)]], e: ZcEntry): Map[String, TreeSet[(Long, String)]] = {
    val name = quotaOf(e)
    val left = ranks.getOrElse(name, TreeSet.empty[(Long, String)]) - (evictionScore(e) -> e.boxId)
    if (left.isEmpty) ranks - name else ranks.updated(name, left)
  }

  /**
   * A book read from a scan at `height`, with no history. `found` is already within the cap; a box seen twice
   * (one tree scanned across a moving page) is kept once.
   */
  def seeded(height: Int, headerId: String, found: Seq[ZcEntry], oracle: Seq[(NodeBox, Int)], cut: Boolean,
             stateCut: Option[Boolean] = None, minterCut: Option[Boolean] = None): ZcBook = {
    val b = new Builder(ZcBook(height, headerId, Map.empty, Map.empty, Map.empty, Map.empty, Map.empty, Map.empty,
      Vector.empty, cut, height, stateCut.getOrElse(cut), minterCut.getOrElse(cut)))
    found.foreach(e => if (!b.boxes.contains(e.boxId)) b.add(e))
    oracle.foreach(o => b.oracleBoxes += o._1.boxId -> o)
    b.result(height, headerId, Vector.empty)
  }

  /** The book's maps under change, so one block's edits allocate one new book. */
  private final class Builder(from: ZcBook) {
    var boxes: Map[String, ZcEntry] = from.boxes
    var byToken: Map[String, Set[String]] = from.byToken
    var byParty: Map[String, Set[String]] = from.byParty
    var byValue: Map[String, TreeSet[(Long, String)]] = from.byValue
    var oracleBoxes: Map[String, (NodeBox, Int)] = from.oracleBoxes
    var origins: Map[String, ZcOrigin] = from.origins
    var cut: Boolean = from.cut
    var stateCut: Boolean = from.stateCut
    var minterCut: Boolean = from.minterCut

    def add(e: ZcEntry): Unit = {
      val id = e.boxId
      boxes += id -> e
      byValue = ranked(byValue, e)
      firstToken(e).foreach(t => byToken = plus(byToken, t, id))
      e.record.namedHash.foreach(p => byParty = plus(byParty, p, id))
    }

    def remove(e: ZcEntry): Unit = {
      val id = e.boxId
      boxes -= id
      byValue = unranked(byValue, e)
      firstToken(e).foreach(t => byToken = minus(byToken, t, id))
      e.record.namedHash.foreach(p => byParty = minus(byParty, p, id))
    }

    /**
     * Adds `e` while the book is under `cap`, or in place of its [[victim]].
     * Returns None when `e` was left out, else the box evicted for it, if any. Sets `stateCut` when a state
     * box is evicted/dropped and `minterCut` when a minter box is evicted/dropped.
     */
    def admit(e: ZcEntry, cap: Int): Option[Option[ZcEntry]] =
      if (boxes.size < cap) { add(e); Some(None) }
      else {
        cut = true
        victim(byValue, e, cap).flatMap(least => boxes.get(least._2)) match {
          case Some(evicted) =>
            if (isState(evicted)) stateCut = true
            if (isMinter(evicted.record)) minterCut = true
            remove(evicted)
            add(e)
            Some(Some(evicted))
          case None =>
            if (isState(e)) stateCut = true
            if (isMinter(e.record)) minterCut = true
            None
        }
      }

    def holdsState(token: String): Boolean = byToken.getOrElse(token, Set.empty).exists(id => boxes.get(id).exists(isState))

    def result(height: Int, headerId: String, history: Vector[ZcApplied]): ZcBook =
      ZcBook(height, headerId, boxes, byToken, byParty, byValue, oracleBoxes, origins, history, cut, from.scannedAt,
        stateCut, minterCut)
  }

  private def plus(m: Map[String, Set[String]], key: String, id: String): Map[String, Set[String]] =
    m.updated(key, m.getOrElse(key, Set.empty) + id)

  private def minus(m: Map[String, Set[String]], key: String, id: String): Map[String, Set[String]] = {
    val left = m.getOrElse(key, Set.empty) - id
    if (left.isEmpty) m - key else m.updated(key, left)
  }
}

/** A ZC box a mempool transaction creates and no other mempool transaction spends. */
final case class ZcPending(record: ZcRecord, txId: String)

/**
 * A mempool transaction spending the confirmed oracle box. `successor` is its output holding the oracle NFT, when
 * that parses as the oracle. `fee`, `size` and `cost` are what miners order it by (size and cost as the node reports
 * them, cost measured on admission), and `firstSeen` the `System.nanoTime` of the first observation holding it.
 */
final case class ZcRefresh(body: NodeTransaction, successor: Option[ZcOracle], fee: Long, size: Option[Int],
                           cost: Option[Long], firstSeen: Long) {
  def txId: String = body.id
}

object ZcRefresh {

  /** Spends of the oracle box kept per observation; more only count, since any two already pause oracle work. */
  final val MaxKept = 4

  private val FeeTree: String = work.lithos.mutations.Contract.FEE.ergoTreeHex

  /**
   * How many mempool transactions spend `oracleBox`, and up to [[MaxKept]] of them, each first seen when `seen`
   * says it was, else at `observedAt`.
   */
  def of(txs: Seq[NodeTransaction], oracleBox: Option[String], observedAt: Long,
         seen: Seq[ZcRefresh]): (Int, Vector[ZcRefresh]) = oracleBox match {
    case None => (0, Vector.empty)
    case Some(id) =>
      val spends = txs.filter(_.inputs.exists(_.boxId == id))
      (spends.size, spends.take(MaxKept).map { tx =>
        val fee = tx.outputs.filter(_.ergoTree.equalsIgnoreCase(FeeTree)).map(_.value).foldLeft(0L)((a, v) =>
          Try(Math.addExact(a, v)).getOrElse(Long.MaxValue))
        ZcRefresh(tx, tx.outputs.find(ZcBoxes.holdsOracleNft).flatMap(ZcBoxes.oracle), fee, tx.size, tx.cost,
          seen.find(_.txId == tx.id).map(_.firstSeen).getOrElse(observedAt))
      }.toVector)
  }
}

/**
 * Whether a broadcast reading a pending refresh's oracle box may be sent now. The node orders its mempool by fee per
 * byte or per cost, as `fee * 1024 / factor`, and a transaction reaching a miner's walk before the refresh it reads
 * is dropped. So both of ours must be strictly below the refresh's, the refresh first seen at least [[SeenNanos]]
 * ago so peers hold it first, and the fee at least the node's minimum.
 */
object ZcRefreshGuard {

  final val SeenNanos: Long = 10L * 1000000000L

  /** Our cost is counted at this share of what signing measured, in case the node measures less. */
  final val CostShare: BigDecimal = BigDecimal("0.9")

  def weight(fee: Long, factor: BigInt): BigInt = if (factor <= 0) BigInt(Long.MaxValue) else BigInt(fee) * 1024 / factor

  /** Why `fee`, `size` and `cost` of ours may not chain off `refresh` at `now` (nanoTime), or None when they may. */
  def refusal(fee: Long, size: Long, cost: Long, refresh: ZcRefresh, now: Long): Option[String] = {
    val ourCost = (BigDecimal(cost) * CostShare).toBigInt
    if (fee < org.ergoplatform.appkit.Parameters.MinFee) Some(s"the fee $fee is under the node's minimum")
    else if (refresh.size.isEmpty) Some(s"the node reports no size for refresh ${refresh.txId}")
    else if (refresh.cost.isEmpty) Some(s"the node reports no cost for refresh ${refresh.txId}")
    else if (weight(fee, size) >= weight(refresh.fee, refresh.size.get))
      Some(s"its fee per byte is not below refresh ${refresh.txId}'s, so a miner could reach it first")
    else if (weight(fee, ourCost) >= weight(refresh.fee, refresh.cost.get))
      Some(s"its fee per cost is not below refresh ${refresh.txId}'s, so a miner could reach it first")
    else if (now - refresh.firstSeen < SeenNanos) Some(s"refresh ${refresh.txId} was first seen under 10 s ago")
    else None
  }
}

/**
 * The mempool laid over a book: which confirmed ZC boxes a mempool transaction spends (and which one), the ZC boxes
 * mempool transactions create that nothing in the mempool spends, the mints among them, and the transactions
 * spending the oracle box (`oracleSpends` of them, the first few in `refreshes`). Built only from an observation
 * taken on the book's own block. `read` holds every ZC box the mempool creates, so the next observation parses only
 * boxes it has not seen.
 */
final case class ZcMempool(anchor: String, observedAt: Long, spentBy: Map[String, String],
                           pending: Map[String, ZcPending], origins: Map[String, ZcOrigin],
                           oracleSpends: Int, refreshes: Vector[ZcRefresh], read: Map[String, ZcPending]) {

  /** The one transaction spending the oracle box, when exactly one does. */
  def refresh: Option[ZcRefresh] = if (oracleSpends == 1) refreshes.headOption else None

  def oracleSpentBy: Option[String] = refreshes.headOption.map(_.txId)
}

object ZcMempool {

  /**
   * `snapshot` over `book`, reusing what `previous` parsed, or None when the snapshot was taken on another block.
   * A refresh `seen` lists keeps the time it was first seen.
   */
  def over(book: ZcBook, snapshot: CompleteMempool.Snapshot, previous: Option[ZcMempool],
           seen: Seq[ZcRefresh] = Seq.empty): Option[ZcMempool] =
    if (!snapshot.anchor.equalsIgnoreCase(book.headerId)) None
    else {
      val txs = snapshot.transactions.map(_.body)
      val seenBoxes = previous.map(_.read).getOrElse(Map.empty)
      var spentBy = Map.empty[String, String]
      txs.foreach(tx => tx.inputs.foreach { in =>
        if (book.boxes.contains(in.boxId) && !spentBy.contains(in.boxId)) spentBy += in.boxId -> tx.id
      })
      val (oracleSpends, refreshes) = ZcRefresh.of(txs, book.oracle.map(_.box.boxId), snapshot.observedAt,
        seen ++ previous.toSeq.flatMap(_.refreshes))
      // Every ZC box the mempool creates, chained ones included, so a mint or state move of a pending box is still seen.
      // Pre-parse ZC outputs once before the fixpoint loop so reverse-ordered chains do not re-parse non-ZC outputs.
      val parsedTxs = txs.map { tx =>
        val zcOuts = tx.outputs.flatMap(o => seenBoxes.get(o.boxId).orElse(ZcBoxes.read(o).map(ZcPending(_, tx.id))))
        (tx, zcOuts)
      }.filter(_._2.nonEmpty)
      var read = Map.empty[String, ZcPending]
      var grew = true
      while (grew) {
        grew = false
        parsedTxs.foreach { case (tx, zcOuts) =>
          val minter = tx.inputs.headOption
            .flatMap(in => book.boxes.get(in.boxId).map(_.record).orElse(read.get(in.boxId).map(_.record)))
            .filter(ZcBook.isMinter)
          val moved = tx.inputs.flatMap(in => book.boxes.get(in.boxId).map(_.record).orElse(read.get(in.boxId).map(_.record)))
            .flatMap(ZcBook.movable).toSet
          zcOuts.foreach { p =>
            if (!read.contains(p.record.boxId) &&
              ZcBook.admissible(p.record, moved, minter, tx.inputs.headOption.map(_.boxId), book.stateCut, book.minterCut)) {
              read += p.record.boxId -> p
              grew = true
            }
          }
        }
      }
      val pending = read.filter { case (id, _) => !snapshot.spent.contains(id) && !book.boxes.contains(id) }
      val origins = txs.flatMap { tx =>
        tx.inputs.headOption.map(_.boxId).flatMap(id => book.boxes.get(id).map(_.record).orElse(read.get(id).map(_.record)))
          .filter(m => ZcBook.isMinter(m) && !book.origins.contains(m.boxId) &&
            tx.outputs.exists(_.assets.exists(_.tokenId == m.boxId)))
          .map(m => m.boxId -> ZcOrigin.of(m, tx.id, None))
      }.toMap
      Some(ZcMempool(snapshot.anchor, snapshot.observedAt, spentBy, pending, origins, oracleSpends, refreshes, read))
    }
}

/**
 * One published snapshot of the ZC market: the confirmed book, the mempool over it when an observation on the
 * book's block exists, and `revision`, which changes only when either changes what a reader would see.
 */
final case class ZcView(book: ZcBook, mempool: Option[ZcMempool], revision: Long) {

  /** Every open ZC box: confirmed ones no mempool transaction spends, then pending ones, with a pending flag. */
  def open: Iterator[(ZcRecord, Boolean)] =
    book.boxes.valuesIterator.filterNot(e => mempool.exists(_.spentBy.contains(e.boxId))).map(_.record -> false) ++
      mempool.iterator.flatMap(_.pending.valuesIterator.map(_.record -> true))

  /** The open box `boxId`, with its pending flag. */
  def record(boxId: String): Option[(ZcRecord, Boolean)] =
    book.entry(boxId).filterNot(_ => mempool.exists(_.spentBy.contains(boxId))).map(_.record -> false)
      .orElse(mempool.flatMap(_.pending.get(boxId)).map(_.record -> true))

  /** The mempool transaction spending `boxId`, when one does. */
  def spentBy(boxId: String): Option[String] = mempool.flatMap(_.spentBy.get(boxId))

  def origin(token: String): Option[ZcOrigin] = book.origins.get(token).orElse(mempool.flatMap(_.origins.get(token)))

  /** The one pending refresh of the confirmed oracle box, when exactly one spends it and its successor parses. */
  def refresh: Option[ZcRefresh] = mempool.flatMap(_.refresh).filter(_.successor.isDefined)

  /** The oracle box that refresh creates, which trades read while it is pending. */
  def pendingOracle: Option[ZcOracle] = refresh.flatMap(_.successor)

  /** The oracle a trade reads: a single pending refresh's successor, else the confirmed box. */
  def oracle: Option[ZcOracle] = pendingOracle.orElse(book.oracle)

  /**
   * Whether trades reading the oracle wait for the next block: two or more mempool transactions spend the confirmed
   * oracle box, or one does whose oracle output does not parse.
   */
  def refreshPending: Boolean = mempool.exists(_.oracleSpends > 0) && pendingOracle.isEmpty

  /** What `revision` follows: the block, and the mempool's effect on the market. */
  def fingerprint: ZcView.Fingerprint =
    ZcView.Fingerprint(book.headerId, mempool.map(_.spentBy.keySet).getOrElse(Set.empty),
      mempool.map(_.pending.keySet).getOrElse(Set.empty), refreshPending, pendingOracle.map(_.box.boxId))
}

object ZcView {
  final case class Fingerprint(headerId: String, spent: Set[String], pending: Set[String], refreshPending: Boolean,
                               pendingOracle: Option[String])
}
