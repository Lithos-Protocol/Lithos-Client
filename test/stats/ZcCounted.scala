package stats

import node.model.NodeBox
import node.rest.NodeCodecs
import org.ergoplatform.appkit.NetworkType
import state.messages.{BlockInfo, NodeSync}
import transactions.batching.sigmafi.zc.ZcBatchTx
import transactions.candidate.BlockTxMessages.CandidateTx

/** What the batching statistics make of a built ZC transaction, for specs outside this package. */
object ZcCounted {

  /** What `tx` counts for as arbitrage: the box it bought, the gross and the miner fee in nanoERG, and whether `minerTree` got it. */
  def arbs(tx: ZcBatchTx, spent: String => Option[NodeBox], minerTree: String): Vector[(String, Long, Long, Boolean)] = {
    val decoded = NodeSync.blockTx(NodeCodecs.transaction(
      new com.google.gson.JsonParser().parse(CandidateTx.signed(tx.signed, "zc").json).getAsJsonObject))
    val inputs = decoded.inputs.flatMap(in => spent(in.id).map(b => in.id -> NodeSync.txOutput(b))).toMap
    val block = BlockInfo("block", 1, Seq(decoded), resolvedInputs = inputs)
    require(BatchingStatistics.read(block, decoded, NetworkType.MAINNET, minerTree).isEmpty, "it is counted as batching too")
    BatchingStatistics.arbCycles(block, NetworkType.MAINNET, minerTree).map(c =>
      (c.fee.orderId, c.fee.grossNanoErg.toLong, c.fee.transactionFeeNanoErg.toLong, c.fee.local))
  }

  /** The nanoERG counted for each fee of `tx`, with whether it went to `minerTree`. `spent` finds the boxes it spends. */
  def apply(tx: ZcBatchTx, spent: String => Option[NodeBox], minerTree: String): Seq[(Long, Boolean)] = {
    val decoded = NodeSync.blockTx(NodeCodecs.transaction(
      new com.google.gson.JsonParser().parse(CandidateTx.signed(tx.signed, "zc").json).getAsJsonObject))
    val inputs = decoded.inputs.flatMap(in => spent(in.id).map(b => in.id -> NodeSync.txOutput(b))).toMap
    BatchingStatistics.read(BlockInfo("block", 1, Seq(decoded), resolvedInputs = inputs), decoded, NetworkType.MAINNET, minerTree)
      .map(f => f.grossNanoErg.toLong -> f.local)
  }
}
