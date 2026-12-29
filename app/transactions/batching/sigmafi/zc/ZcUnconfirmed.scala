package transactions.batching.sigmafi.zc

import node.model.NodeBox
import sigmafi.zc.{ZcContracts, ZcKind}
import state.synchronization.CompleteMempool
import transactions.batching.{Batcher, BatchingMempool}

/**
 * The confirmed book with boxes the mempool holds laid over it, so work on a box starts before the box confirms. A
 * broadcast builds on the newest unconfirmed boxes, whoever made them ([[tips]]). This miner's own block replaces other
 * batchers' work, so it adds only what wallets placed and carries the placing transactions with it ([[placed]]).
 *
 * A box whose named script its transaction does not show is left to its confirmation, when the index can be asked.
 */
object ZcUnconfirmed {

  /**
   * @param maxBoxes most orders, offers and requests taken, in rounds across the transactions that made them
   * @param perTx    most of them one transaction may add
   */
  final case class Limits(maxBoxes: Int, perTx: Int)

  /** `book` with unconfirmed boxes, and for each the transactions a block has to carry ahead of a spend of it. */
  final case class Placed(book: ZcBook, chains: Map[String, Vector[CompleteMempool.MempoolTx]]) {
    /** What has to come before a transaction using `boxes`, parents first. */
    def ahead(boxes: Iterable[String]): Vector[CompleteMempool.MempoolTx] =
      boxes.iterator.flatMap(chains.getOrElse(_, Vector.empty)).foldLeft(Vector.empty[CompleteMempool.MempoolTx])((kept, tx) =>
        if (kept.exists(_.id == tx.id)) kept else kept :+ tx)
  }

  private def kindOf(box: NodeBox): Option[ZcKind] = ZcContracts.classify(box.ergoTree).map(_.kind)

  /** The kinds that carry a token's state from box to box. The tracker admits one only from its predecessor or its mint. */
  private def carriesState(kind: ZcKind): Boolean = ZcBook.StateKinds.contains(kind) || kind == ZcKind.SeriesSlot

  /** Learns the scripts `records` name from the transactions that made them, and drops those still without one. */
  private def disclosed(records: Vector[(ZcRecord, CompleteMempool.MempoolTx)], resolver: ZcResolver): Vector[ZcRecord] = {
    val unknown = records.filter(_._1.scriptHash.exists(resolver.knownScript(_).isEmpty))
    val wanted = unknown.flatMap(_._1.scriptHash).toSet
    if (wanted.nonEmpty) unknown.map(_._2).groupBy(_.id).valuesIterator.map(_.head).foreach(tx =>
      resolver.learn(ZcTx.of(tx.body).carried.filter { case (hash, _) => wanted.contains(hash) }))
    records.map(_._1).filter(r => carriesState(r.script.kind) || r.scriptHash.forall(resolver.knownScript(_).isDefined))
  }

  /**
   * `book` as the mempool leaves it: without the boxes `snapshot` spends, and with the ones `mempool` creates and nothing
   * spends. Boxes that carry a token's state are all taken, as a pool missing one of its loans is not worked. A box from
   * past `height` waits, since no transaction signed there may spend it.
   */
  def tips(book: ZcBook, mempool: ZcMempool, snapshot: CompleteMempool.Snapshot, resolver: ZcResolver, limits: Limits,
           height: Int): ZcBook =
    if (mempool.anchor != book.headerId || !snapshot.anchor.equalsIgnoreCase(book.headerId)) book
    else {
      val bodies = snapshot.transactions.iterator.map(tx => tx.id -> tx).toMap
      val open = mempool.pending.filter { case (id, p) => bodies.contains(p.txId) && !snapshot.spent.contains(id) &&
        p.record.box.creationHeight <= height }
      val orders = Batcher.mempoolOrderBoxes(snapshot, b => open.contains(b.boxId) && !kindOf(b).exists(carriesState),
        limits.maxBoxes, limits.perTx).map(_.boxId)
      val states = open.valuesIterator.filter(p => carriesState(p.record.script.kind)).map(_.record.boxId).toVector.sorted
      val taken = (states ++ orders).map(open).map(p => p.record -> bodies(p.txId))
      book.withMempool(snapshot.spent, disclosed(taken, resolver))
    }

  /**
   * `book` and the orders, offers and requests wallets placed in `snapshot`. `chainsOf` gives, by transaction, the
   * placements among some transactions with their unconfirmed parents, those a block can carry. One whose owner is already
   * spending it is left to them: only the work of batchers, which spends contract boxes alone, is replaced.
   */
  def placed(book: ZcBook, snapshot: CompleteMempool.Snapshot, spenders: BatchingMempool.Spenders, resolver: ZcResolver,
             limits: Limits, height: Int)
            (chainsOf: Seq[CompleteMempool.MempoolTx] => Map[String, Vector[CompleteMempool.MempoolTx]]): Placed = {
    val creators = BatchingMempool.creators(snapshot)
    def contracts(boxId: String): Boolean = book.boxes.contains(boxId) ||
      creators.get(boxId).flatMap(_.body.outputs.find(_.boxId == boxId)).exists(kindOf(_).isDefined)
    def batchersOnly(boxId: String): Boolean =
      spenders.getOrElse(boxId, Vector.empty).forall(_.body.inputs.forall(in => contracts(in.boxId)))
    val shaped = Batcher.mempoolOrderBoxes(snapshot, b => !book.boxes.contains(b.boxId) && kindOf(b).exists(!carriesState(_)) &&
      b.creationHeight <= height && batchersOnly(b.boxId), limits.maxBoxes, limits.perTx)
    if (!snapshot.anchor.equalsIgnoreCase(book.headerId) || shaped.isEmpty) Placed(book, Map.empty)
    else {
      val chains = chainsOf(shaped.flatMap(b => creators.get(b.boxId)))
      val records = for (b <- shaped; tx <- creators.get(b.boxId) if chains.contains(tx.id); r <- ZcBoxes.read(b)) yield r -> tx
      val kept = disclosed(records, resolver)
      Placed(book.withMempool(Set.empty, kept), kept.map(r => r.boxId -> chains(creators(r.boxId).id)).toMap)
    }
  }

  /** Whether `box` could not come from a wallet's own boxes, so a transaction making one is no placement. */
  def notPlaced(box: NodeBox): Boolean = kindOf(box).exists(carriesState)
}
