package lithosdex.v2

import org.ergoplatform.appkit._
import org.ergoplatform.appkit.impl.{BlockchainContextImpl, ScalaBridge}
import sigma.{Coll, GroupElement}

import java.util
import scala.collection.JavaConverters._

object LD2CandidateContext {
  final case class Child(context: BlockchainContext, preHeader: PreHeader)

  /**
   * Appkit treats its first header as the block being built and drops it from the proof context. A node gives
   * us confirmed headers only, so supply a leading entry and an explicit child pre-header. The builder drops
   * that entry and signs proofs against the real confirmed tip. This does not read the node again.
   */
  def child(parent: BlockchainContext, height: Int, miner: GroupElement): Child = {
    val context = parent match {
      case impl: BlockchainContextImpl => impl
      case _ => throw new IllegalArgumentException("Protected candidates require an Appkit node context")
    }
    require(parent.getHeight.toLong + 1L == height.toLong, "Candidate parent height changed")
    val tip = context.getHeaders.get(0)
    val snapshot = (tip +: context.getHeaders.asScala.toVector).asJava
    val source = context.getDataSource
    val cached = new BlockchainDataSource {
      override def getParameters(): BlockchainParameters = context.getParameters
      override def getLastBlockHeaders(count: Int, onlyFullHeaders: Boolean): util.List[BlockHeader] = snapshot
      override def getBoxById(id: String, inPool: Boolean, spent: Boolean): InputBox = source.getBoxById(id, inPool, spent)
      override def sendTransaction(tx: SignedTransaction): String = source.sendTransaction(tx)
      override def getUnspentBoxesFor(address: Address, offset: Int, limit: Int): util.List[InputBox] =
        source.getUnspentBoxesFor(address, offset, limit)
      override def getUnconfirmedUnspentBoxesFor(address: Address, offset: Int, limit: Int): util.List[InputBox] =
        source.getUnconfirmedUnspentBoxesFor(address, offset, limit)
      override def getUnconfirmedTransactions(offset: Int, limit: Int): util.List[Transaction] =
        source.getUnconfirmedTransactions(offset, limit)
    }
    val child = new BlockchainContextImpl(cached, parent.getNetworkType)
    val parentId = ScalaBridge.toSigmaHeader(tip).id.asInstanceOf[Coll[java.lang.Byte]]
    val preHeader = child.createPreHeader().parentId(parentId).height(height).minerPk(miner).build()
    Child(child, preHeader)
  }
}
