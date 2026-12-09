package transactions.batching.lithosdex

import lithosdex.v2.LD2Orders
import node.model.NodeBox
import state.synchronization.CompleteMempool
import transactions.batching.{Batcher, BatchingMempool}
import transactions.candidate.BlockTxMessages.CandidateTx

import scala.concurrent.duration.Deadline

/** Reads V2 order, stream, and chain placements from the client's existing, parent-pinned mempool snapshot. */
private[lithosdex] object LD2OrderDiscovery {
  final val MaxScannedOrders = 64
  // Most unconfirmed orders one creating transaction may contribute, as for the V1 batcher.
  final val MaxOrdersPerTransaction = 4
  private val MaxPlacementTransactions = 4

  final case class Prepared(order: LD2Orders.Fill, ancestors: Vector[CandidateTx] = Vector.empty)

  /**
   * Carry every spending and data-input dependency in node order. The complete snapshot supplies the
   * node-accepted transaction bodies, roots and conflicting claims. The candidate builder still checks
   * conflicts with its selected package and the node revalidates the carried transactions in block context.
   */
  def pending(snapshot: CompleteMempool.Snapshot,
              orderTrees: Set[String],
              deadline: Deadline)
             (parse: NodeBox => Option[LD2Orders.Fill]): Vector[Prepared] = {
    lazy val creators = BatchingMempool.creators(snapshot)
    // Taken in rounds across creating transactions, so one transaction of junk orders takes
    // MaxOrdersPerTransaction places rather than the whole window.
    val taken = Batcher.mempoolOrderBoxes(snapshot,
      box => orderTrees(box.ergoTree) && !snapshot.spent(box.boxId), MaxScannedOrders, MaxOrdersPerTransaction)
    val takenIds = taken.iterator.map(_.boxId).toSet
    val creatorOf = snapshot.transactions.iterator
      .flatMap(tx => tx.body.outputs.iterator.collect { case out if takenIds(out.boxId) => out.boxId -> tx }).toMap
    taken.iterator
      .takeWhile(_ => deadline.hasTimeLeft())
      .flatMap(box => creatorOf.get(box.boxId).map(_ -> box))
      .flatMap { case (tx, box) =>
        parse(box).flatMap { order =>
          BatchingMempool.placementChain(tx, creators, MaxPlacementTransactions, includeDataInputs = true)
            .filter(_.forall(member => member.body.inputs.forall(input => !snapshot.conflicts.contains(input.boxId))))
            .map(chain => Prepared(order, chain.map(member => CandidateTx.ancestor(member.body))))
        }
      }.toVector
  }
}
