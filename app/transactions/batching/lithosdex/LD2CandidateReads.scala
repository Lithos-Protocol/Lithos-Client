package transactions.batching.lithosdex

import node.NodeApi
import node.model.{IndexedBox, MempoolOptions, NodeBox, Paging, SortDirection}
import transactions.batching.tracking.CandidateTracker.{Market, Protocol}
import utils.PagedScan

import java.util.concurrent.ConcurrentHashMap
import scala.collection.JavaConverters._
import scala.util.{Success, Try}

/** Parent-bound reads for a single preparation. Tracked trees contain confirmed boxes only.
 * When pending claims are unknown or a script exceeded its quota, preserve the original paged,
 * mempool-filtered read. No mempool result is written to confirmed state. */
private[transactions] final class LD2CandidateReads(api: NodeApi, core: Option[Protocol],
                                                    market: Option[Market], observation: () => Option[Set[String]],
                                                    remember: (String, IndexedBox) => Unit = (_, _) => ()) {
  def pinned(id: String): Option[NodeBox] =
    core.iterator.flatMap(s => Iterator(s.emission, s.config)).find(_.assets.head.tokenId == id)
      .orElse(market.flatMap(_.pins.get(id))).map(_.box)

  def standing(id: String, tree: String): Boolean =
    pinned(id) match {
      case Some(box) => box.ergoTree.equalsIgnoreCase(tree)
      case None if market.isEmpty => LDDeployments.checkVault(api, id, tree) == LDDeployments.VaultCheck.Standing
      case None =>
        api.unspentBoxesByTokenId(id, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly).get match {
          case Seq(b) if b.ergoTree.equalsIgnoreCase(tree) && b.assets.headOption.exists(a =>
            a.tokenId == id && a.amount == 1L) && api.boxById(b.boxId).get.exists(_.boxId == b.boxId) =>
            remember(id, b)
            true
          case _ => false
        }
    }

  // A newly advanced parent may not have a fresh mempool observation yet. One small page
  // handles a quiet node. Never infer absence from a full page.
  private lazy val spent = observation().orElse {
    Try(Option(api.unconfirmedTransactions(Paging(0, 33))).flatMap(_.toOption)).toOption.flatten
      .filter(_.size < 33)
      .map(_.iterator.flatMap(_.inputs.iterator.map(_.boxId)).toSet)
  }

  // A tentative spend can disappear on the very next revision. Retain the confirmed box
  // and the original veto separately, so a missing/stale later observation cannot lift it.
  private val hidden = ConcurrentHashMap.newKeySet[String]()
  def pendingAtPreparation: Set[String] = hidden.asScala.toSet

  /** True when `tree` is currently served in-memory from `CandidateTracker` for this preparation. */
  def isTracked(tree: String, filterSpent: Boolean = true): Boolean =
    market.flatMap(_.trees.get(tree)).exists(boxes => boxes.isEmpty || !filterSpent || spent.isDefined)

  def recoverable(tree: String, direction: SortDirection): Paging => Try[Seq[IndexedBox]] =
    spent match {
      case None => byTree(tree, direction)
      case Some(claimed) =>
        val read = byTree(tree, direction, filterSpent = false)
        paging => read(paging).map { page =>
          page.iterator.map(_.boxId).filter(claimed).foreach(hidden.add)
          page
        }
    }

  def byTree(tree: String, direction: SortDirection, filterSpent: Boolean = true): Paging => Try[Seq[IndexedBox]] = {
    val tracked = market.flatMap(_.trees.get(tree)).flatMap { boxes =>
      if (boxes.isEmpty || !filterSpent) Some(boxes)
      else spent.map(ids => boxes.filterNot(b => ids(b.boxId)))
    }
    tracked match {
      case Some(boxes) =>
        val ordered = if (direction == SortDirection.Asc) boxes else boxes.reverse
        paging => Success(ordered.slice(paging.offset, paging.offset + paging.limit))
      case None => PagedScan.byTree(api, tree, direction, MempoolOptions(excludeMempoolSpent = filterSpent))
    }
  }
}
