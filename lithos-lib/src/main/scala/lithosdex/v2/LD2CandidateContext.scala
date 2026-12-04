package lithosdex.v2

import org.ergoplatform.appkit._
import org.ergoplatform.appkit.impl.{BlockchainContextImpl, ScalaBridge}
import org.bouncycastle.util.encoders.Hex
import sigma.{Coll, GroupElement}

import java.util
import scala.collection.JavaConverters._

object LD2CandidateContext {
  final case class Child(context: BlockchainContext, preHeader: PreHeader)

  def parentId(context: BlockchainContext): String = {
    val impl = nodeContext(context)
    Hex.toHexString(ScalaBridge.toSigmaHeader(impl.getHeaders.get(0)).id.toArray)
  }

  /**
   * Appkit treats its first header as the block being built and drops it from the proof context. A node gives
   * us confirmed headers only, so supply a leading entry and an explicit child pre-header. The builder drops
   * that entry and signs proofs against the real confirmed tip. This does not read the node again.
   */
  def child(parent: BlockchainContext, height: Int, miner: GroupElement): Child =
    buildChild(parent, height, miner, useUpcomingHeight = false)

  /** The node evaluates mempool spends at the upcoming height, including the first public spend after a close. */
  def upcoming(parent: BlockchainContext, miner: GroupElement): BlockchainContext =
    buildChild(parent, Math.addExact(parent.getHeight, 1), miner, useUpcomingHeight = true).context

  private def buildChild(parent: BlockchainContext, height: Int, miner: GroupElement, useUpcomingHeight: Boolean): Child = {
    val context = nodeContext(parent)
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
    val parentId = ScalaBridge.toSigmaHeader(tip).id.asInstanceOf[Coll[java.lang.Byte]]
    val preHeader = context.createPreHeader().parentId(parentId).height(height).minerPk(miner).build()
    val child = if (useUpcomingHeight) new BlockchainContextImpl(cached, parent.getNetworkType) {
      override def getHeight: Int = height
      override def newTxBuilder(): UnsignedTransactionBuilder = super.newTxBuilder().preHeader(preHeader)
    } else new BlockchainContextImpl(cached, parent.getNetworkType)
    Child(child, preHeader)
  }

  private def nodeContext(context: BlockchainContext): BlockchainContextImpl = context match {
    case impl: BlockchainContextImpl => impl
    case _ => throw new IllegalArgumentException("V2 signing requires an Appkit node context")
  }
}
