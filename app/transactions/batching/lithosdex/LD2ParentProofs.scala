package transactions.batching.lithosdex

import com.github.benmanes.caffeine.cache.Caffeine
import node.NodeApi
import org.bouncycastle.util.encoders.Hex

import scala.util.Try

/**
 * Bounded, parent-scoped cache for Ergo node AVL+ parent-UTXO membership proofs.
 *
 * Call [[fetch]] on an off-mailbox worker thread before candidate collection. During collection,
 * callers read only pre-fetched proofs via [[ready]] so signing never blocks on node HTTP I/O.
 * Proof lookups are keyed by both the exact parent header ID and the ordered box-ID sequence.
 */
final class LD2ParentProofs(node: NodeApi) {

  private case class CacheKey(parentHeaderId: String, boxIds: Vector[String])

  private val MaxKeysPerProof: Int  = 64
  private val MaxProofHexChars: Int = 98304 // 48 KiB raw proof cap for multi-venue settlement init
  private val MaxCachedProofs: Long = 128L

  private val proofCache = Caffeine.newBuilder().maximumSize(MaxCachedProofs).build[CacheKey, Array[Byte]]()

  /** Return a defensive copy of a previously fetched proof for `(parent, boxes)`, or `None` if absent. */
  def ready(parent: String, boxes: Seq[String]): Option[Array[Byte]] =
    Option(proofCache.getIfPresent(CacheKey(parent, boxes.toVector))).map(_.clone())

  /**
   * Fetch and cache a parent-UTXO binary proof from the node, verifying the tip did not advance
   * before or during the HTTP call.
   */
  def fetch(parent: String, boxes: Seq[String]): Try[Array[Byte]] = Try {
    require(
      boxes.nonEmpty && boxes.size <= MaxKeysPerProof && boxes.distinct.size == boxes.size,
      s"One to $MaxKeysPerProof distinct proof keys are required"
    )

    val cacheKey = CacheKey(parent, boxes.toVector)
    proofCache.get(cacheKey, _ => {
      require(node.info().get.bestFullHeaderId.contains(parent), "UTXO proof parent is stale")

      val encodedHex = node.boxesBinaryProof(cacheKey.boxIds).get
        .getOrElse(throw new IllegalArgumentException("Node has no UTXO proof"))
        .proof
      require(encodedHex.nonEmpty && encodedHex.length <= MaxProofHexChars, "UTXO proof exceeds the pool limit")

      val proofBytes = Hex.decode(encodedHex)
      require(node.info().get.bestFullHeaderId.contains(parent), "Parent changed while reading the UTXO proof")
      proofBytes
    }).clone()
  }
}
