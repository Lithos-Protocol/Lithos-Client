package lithosdex.v2

import node.MutationConversions._
import node.NodeApi
import node.model.{MempoolOptions, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import org.ergoplatform.appkit.scalaapi.scalaIntType
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import work.lithos.mutations.InputUTXO

import scala.util.Try

/**
 * The data inputs a public V2 swap (pool Op 0) or an order's public fallback (mode 3) proves its
 * block with: the emission box, the settlement singleton, and the queue boxes at the head of the
 * collateral queue, at positions `head` to `head + k - 1` with `k = min(5, tail - head)`.
 *
 * A Lithos block's lender is live already or activated in that block, and activation takes the
 * queue in order, so the contracts refuse a public swap mined by a live lender or by one of those
 * `k` queued lenders, unless the key is on the singleton's exclusion list. Data inputs are laid out
 * `[emission, singleton, queue...]`, so the queue's indices start at 2.
 */
final case class LD2PublicGate(emission: InputUTXO, singleton: InputUTXO, queue: Vector[InputUTXO]) {
  def dataInputs: Seq[InputUTXO] = Vector(emission, singleton) ++ queue
  def emissionIdx: Int = 0
  def singletonIdx: Int = 1
  def queueIdx: Seq[Int] = queue.indices.map(_ + 2)

  /** The queue indices as the `Coll[Int]` context variable both contracts read in CTX(5). */
  def queueVar: ErgoValue[Coll[Int]] = LD2PublicGate.indicesVar(queueIdx)
}

object LD2PublicGate {

  /** Queue boxes a public spend proves at most. */
  final val Window: Int = 5

  /** The emission box's queue head (R6) and tail (R7) positions. */
  def head(emission: InputUTXO): Long = emission.parseReg[Long](2)
  def tail(emission: InputUTXO): Long = emission.parseReg[Long](3)

  /** How many head queue boxes a public spend must prove against this emission box. */
  def windowSize(emission: InputUTXO): Int = {
    val backlog = tail(emission) - head(emission)
    if (backlog <= 0L) 0 else math.min(Window.toLong, backlog).toInt
  }

  /** The queue token, the emission box's second token. */
  def queueToken(emission: InputUTXO): ErgoId = emission.tokens(1).id

  /** A queue box's position, its R7. */
  def position(queueBox: InputUTXO): Option[Long] = Try(queueBox.parseReg[Long](3)).toOption

  /**
   * The gate for `emission`, taking the queue window's boxes from `candidates` in queue order.
   * Fails when a box of the window is missing: a public spend without it cannot validate.
   */
  def apply(emission: InputUTXO, singleton: InputUTXO, candidates: Seq[InputUTXO]): Try[LD2PublicGate] = Try {
    val token = queueToken(emission)
    val first = head(emission)
    val window = (0 until windowSize(emission)).map { offset =>
      candidates.find(box =>
        box.tokens.headOption.exists(t => t.id == token && t.amount == 1L) && position(box).contains(first + offset)
      ).getOrElse(throw new IllegalStateException(s"Queue box at position ${first + offset} is unavailable"))
    }.toVector
    LD2PublicGate(emission, singleton, window)
  }

  /** Queue boxes paged through for the window: lenders re-create their boxes, so creation order is not queue order. */
  final val QueueScanLimit: Int = 500

  /**
   * The gate for `emission` with the window's confirmed queue boxes, those under `gateTreeHex`.
   * A queue box spent in the mempool still validates as a data input until its spend confirms.
   */
  def load(api: NodeApi,
           ctx: BlockchainContext,
           emission: InputUTXO,
           singleton: InputUTXO,
           gateTreeHex: String): Try[LD2PublicGate] =
    if (windowSize(emission) == 0) Try(LD2PublicGate(emission, singleton, Vector.empty))
    else api.unspentBoxesByTokenId(queueToken(emission).toString, Paging(0, QueueScanLimit), SortDirection.Asc,
      MempoolOptions.ConfirmedOnly).flatMap { found =>
      apply(emission, singleton, found.filter(_.box.ergoTree == gateTreeHex).map(_.box.toInputUTXO(ctx)))
    }

  def indicesVar(indices: Seq[Int]): ErgoValue[Coll[Int]] =
    ErgoValue.of(Colls.fromArray(indices.toArray), scalaIntType)
}
