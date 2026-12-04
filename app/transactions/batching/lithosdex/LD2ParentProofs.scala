package transactions.batching.lithosdex

import com.github.benmanes.caffeine.cache.Caffeine
import node.NodeApi
import org.bouncycastle.util.encoders.Hex

import scala.util.Try

/** Fetch on a worker before signing. A candidate only reads proofs prepared for its exact parent and lookup order. */
final class LD2ParentProofs(node: NodeApi) {
  private case class Key(parent: String, boxes: Vector[String])
  private val cache = Caffeine.newBuilder().maximumSize(128L).build[Key, Array[Byte]]()

  def ready(parent: String, boxes: Seq[String]): Option[Array[Byte]] =
    Option(cache.getIfPresent(Key(parent, boxes.toVector))).map(_.clone())

  def fetch(parent: String, boxes: Seq[String]): Try[Array[Byte]] = Try {
    require(boxes.nonEmpty && boxes.size <= 8 && boxes.distinct.size == boxes.size, "One to eight distinct proof keys are required")
    val key = Key(parent, boxes.toVector)
    cache.get(key, _ => {
      require(node.info().get.bestFullHeaderId.contains(parent), "UTXO proof parent is stale")
      val encoded = node.boxesBinaryProof(key.boxes).get.getOrElse(throw new IllegalArgumentException("Node has no UTXO proof")).proof
      require(encoded.nonEmpty && encoded.length <= 32768, "UTXO proof exceeds the pool limit")
      val bytes = Hex.decode(encoded)
      require(node.info().get.bestFullHeaderId.contains(parent), "Parent changed while reading the UTXO proof")
      bytes
    }).clone()
  }
}
