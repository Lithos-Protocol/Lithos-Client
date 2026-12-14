package transactions.candidate

/** Messages shared by the mining path and transaction sources when preparing candidate bundles. */
object BlockTxMessages {

  /**
   * Signed transaction with input IDs, serialized bytes and execution cost. A carried ancestor's
   * cost is 0 when the node did not report one. `leaf` is the digest a block's transaction tree
   * carries for this transaction, which an inclusion proof is matched against.
   */
  case class CandidateTx(id: String, json: String, kind: String, inputIds: Set[String] = Set.empty,
                        sizeBytes: Int = 0, cost: Long = 0L, leaf: String = "")

  /** Declares how a bundle relates to unconfirmed transactions; admission checks its actual inputs. */
  sealed trait MempoolInteraction

  /** Include an existing unconfirmed transaction, and its unique ancestor closure, unchanged. */
  final case class IncludeExisting(txId: String) extends MempoolInteraction

  /**
   * Spend an output of `parentTxId`, which is still unconfirmed. The parent and every ancestor it
   * needs must appear in the same bundle, before the child: a block carrying the child alone is
   * invalid.
   */
  final case class ChainFromMempool(parentTxId: String) extends MempoolInteraction

  /**
   * Replace competing unconfirmed spends. Their descendants become invalid with them, and their
   * displaced fees are the package's to account for.
   */
  final case class Supersede(conflicting: Set[String]) extends MempoolInteraction

  /**
   * Spend an output of `parentTxId`, a transaction another source's bundle earlier in this package carries.
   * Admitted only once that transaction is: a block carrying this bundle without it is invalid.
   */
  final case class ChainFromPackage(parentTxId: String) extends MempoolInteraction

  object CandidateTx {
    final val Genesis = "genesis"
    final val NispSubmission = "nisp-submission"
    final val FraudProof = "fraud-proof"
    final val HoldingTransform = "holding-transform"
    final val EvalTransform = "eval-transform"
    final val Payout = "payout"
    final val Activate = "activate"
    final val Clear = "clear"
    final val MempoolAncestor = "mempool-ancestor"

    /**
     * An unconfirmed transaction carried ahead of a member that spends its outputs. Sized at the
     * serialized size the node reports, falling back to the encoded length, and at the cost the node
     * measured on mempool admission, or 0 when it reported none.
     */
    def ancestor(body: _root_.node.model.NodeTransaction): CandidateTx = {
      val encoded = _root_.node.rest.NodeCodecs.encodeTransaction(body).toString
      CandidateTx(body.id, encoded, MempoolAncestor, body.inputs.map(_.boxId).toSet,
        body.size.getOrElse(encoded.length), body.cost.getOrElse(0L), body.id)
    }

    /**
     * A candidate for a transaction this client signed. Its leaf is its id, because a block's
     * transaction tree is built over transaction ids, not over the signed bytes.
     */
    def signed(tx: org.ergoplatform.appkit.SignedTransaction, kind: String): CandidateTx = {
      val id = txId(tx)
      CandidateTx(id, signedJson(tx), kind, inputIds(tx), signedSize(tx), tx.getCost.toLong, id)
    }

    /** A transaction's id. Appkit can return it wrapped in quotes, which no node response carries. */
    def txId(tx: org.ergoplatform.appkit.SignedTransaction): String = tx.getId.replace("\"", "")

    /** Every input's box id, so a conflict between two builders shows without decoding a body. */
    def inputIds(tx: org.ergoplatform.appkit.SignedTransaction): Set[String] = {
      import scala.collection.JavaConverters._
      tx.getInputBoxesIds.asScala.map(_.replace("\"", "")).toSet
    }

    /** Serialized size as the node counts it towards the block limit, not the JSON length. */
    def signedSize(tx: org.ergoplatform.appkit.SignedTransaction): Int =
      org.ergoplatform.ErgoLikeTransactionSerializer.toBytes(
        tx.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx).length

    /**
     * The most context variables on one input that the node rebuilds in the order the JSON lists
     * them. Its decoder builds a Scala map, which keeps insertion order up to four entries and hashes
     * past that, landing on the order this client's own map signed with.
     */
    private final val JsonOrderedVariables = 4

    /**
     * The JSON a candidate carries for a transaction this client signed.
     *
     * The id and every signature cover each input's context variables in signed order. An input with
     * two to four of them is rebuilt in the order this JSON lists, so JSON listing another order is a
     * different transaction to the node and is refused here, loudly.
     */
    def signedJson(tx: org.ergoplatform.appkit.SignedTransaction): String = {
      import scala.collection.JavaConverters._
      val json = tx.toJson(false, false)
      val signed = tx.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.inputs
        .map(_.spendingProof.extension.values.keys.map(_.toString).toVector).toVector
      val ordered = signed.map(keys => keys.size >= 2 && keys.size <= JsonOrderedVariables)
      // Most transactions have no input whose order the node takes from the JSON, so skip the parse
      if (!ordered.contains(true)) return json
      val inputs = new com.google.gson.JsonParser().parse(json).getAsJsonObject.getAsJsonArray("inputs")
      val listed = (0 until inputs.size).map { i =>
        Option(inputs.get(i).getAsJsonObject.getAsJsonObject("spendingProof"))
          .flatMap(proof => Option(proof.getAsJsonObject("extension")))
          .map(_.keySet().asScala.toVector).getOrElse(Vector.empty[String])
      }.toVector
      require(listed.size == signed.size && signed.indices.forall(i => !ordered(i) || signed(i) == listed(i)),
        s"transaction ${txId(tx)} was signed with context variables " +
        s"${signed.map(_.mkString("(", ",", ")")).mkString(" ")} but its JSON lists " +
        s"${listed.map(_.mkString("(", ",", ")")).mkString(" ")}")
      json
    }
  }

  /**
   * Starts source construction for a height and caches the result for collection. `parentId` is the block the
   * candidate builds on, at `blockHeight - 1`; empty where a sender does not know it.
   */
  case class PrepareBlockTxs(blockHeight: Int, limit: Int, parentId: String = "")

  /** Collects source offers. Refresh rebuilds mempool-dependent work while preserving height-held wallet funding. */
  case class RequestBlockTxs(blockHeight: Int, limit: Int, refresh: Boolean = false)

  /**
   * Asks the arb stage for its bundles, built on `basis`: the bundles the ErgoDEX and LithosDex batchers had
   * admitted for this round. The stage takes pools at the successors those bundles leave, never spends a box
   * they spend, and answers with [[BlockTxsReady]].
   */
  case class RequestArbTxs(blockHeight: Int, limit: Int, refresh: Boolean, basis: Seq[CandidateBundle])

  /**
   * Asks a source that runs after the arb stage (the V1 LithosDex batcher when V2 settlements are
   * active) for its bundles, carrying the arb stage's admitted bundles as `basis` so it can chain
   * onto pool successors left by settlements and skip any boxes settlements spent.
   */
  case class RequestPostArbTxs(blockHeight: Int, limit: Int, refresh: Boolean, basis: Seq[CandidateBundle])

  /**
   * Wraps [[RequestArbTxs]] with the confirmed parent header ID and signed genesis transaction data
   * so an opt-in protected LithosDex V2 close can reference the current-height beacon and holding outputs.
   */
  case class RequestProtectedArbTxs(request: RequestArbTxs, parentId: String, genesis: stratum.CollateralData,
                                    packageBudget: Option[CandidateBudget] = None)

  /**
   * A source's answer, in the order the node must apply it — any unconfirmed ancestor before
   * whatever chains off it. An empty sequence is a normal answer.
   */
  case class BlockTxsReady(blockHeight: Int, bundles: Seq[CandidateBundle])

  /**
   * Drops an obsolete height and reconciles any wallet reservations its candidate held.
   *
   * @param rebuilding the same height is built again straight after, so only the dropped package's
   *                   work is over, not the height
   */
  case class CandidateTxsDropped(blockHeight: Int, rebuilding: Boolean = false)
}
