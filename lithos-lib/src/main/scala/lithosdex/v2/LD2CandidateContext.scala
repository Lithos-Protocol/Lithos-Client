package lithosdex.v2

import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.impl.{BlockchainContextImpl, ScalaBridge}
import sigma.crypto.CryptoConstants
import sigma.data.CGroupElement
import sigma.{Coll, GroupElement}

import java.util
import scala.collection.JavaConverters._

/**
 * Helpers for constructing child-height Appkit [[BlockchainContext]] instances from a confirmed parent snapshot.
 *
 * Ergo nodes validate both candidate-block transactions and mempool transactions at `parentHeight + 1`,
 * whereas Appkit's default `BlockchainContext` exposes the confirmed tip as header 0 and drops it when
 * deriving `CONTEXT.LastBlockUtxoRootHash`. These helpers adjust header alignment without extra node I/O.
 */
object LD2CandidateContext {

  /** Child signing context paired with its explicit candidate [[PreHeader]]. */
  final case class Child(context: BlockchainContext, preHeader: PreHeader)

  /** Hex header ID of the confirmed tip (header 0) inside an Appkit node context. */
  def parentId(context: BlockchainContext): String = {
    val impl = requireNodeContext(context)
    Hex.toHexString(ScalaBridge.toSigmaHeader(impl.getHeaders.get(0)).id.toArray)
  }

  /** The root used by LastBlockUtxoRootHash in the child, from the same header as parentId. */
  def parentRoot(context: BlockchainContext): Array[Byte] =
    ScalaBridge.toSigmaHeader(requireNodeContext(context).getHeaders.get(0)).stateRoot.digest.toArray

  /**
   * Build a child context and explicit pre-header for candidate-block signing at `height = parentHeight + 1`.
   *
   * Appkit treats its first header as the block being built and drops it from the proof context.
   * Prepending a duplicate of the confirmed tip causes Appkit to drop that leading slot and sign
   * AVL+ parent-UTXO membership proofs against the real confirmed tip without re-querying the node.
   */
  def child(parent: BlockchainContext, height: Int, miner: GroupElement): Child =
    buildChild(parent, height, miner, useUpcomingHeight = false)

  /**
   * Build a mempool-signing context evaluated at `parentHeight + 1`.
   *
   * Because the node validates mempool transactions at the upcoming block height, signing at
   * `parentHeight + 1` ensures a pool with a session in the latest confirmed block is immediately eligible
   * for its next public swap without waiting for another block to be mined.
   */
  def upcoming(parent: BlockchainContext, miner: GroupElement): BlockchainContext =
    buildChild(parent, Math.addExact(parent.getHeight, 1), miner, useUpcomingHeight = true).context

  /**
   * Ergo's simplifiedUpcoming uses the group generator for mempool validation. The signing
   * wallet may itself be a lender, which says nothing about the miner of a future public fill.
   * Candidate builders must still supply the actual miner to child or upcoming.
   */
  def admission(parent: BlockchainContext): BlockchainContext =
    upcoming(parent, CGroupElement(CryptoConstants.dlogGroup.generator))

  private def buildChild(parent: BlockchainContext,
                         height: Int,
                         miner: GroupElement,
                         useUpcomingHeight: Boolean): Child = {
    val parentImpl = requireNodeContext(parent)
    require(parent.getHeight.toLong + 1L == height.toLong, "Candidate parent height changed")

    val confirmedTip    = parentImpl.getHeaders.get(0)
    val shiftedHeaders  = (confirmedTip +: parentImpl.getHeaders.asScala.toVector).asJava
    val underlyingSource = parentImpl.getDataSource

    // Wrap the data source so header queries return the cached shifted snapshot with zero extra HTTP calls.
    val cachedSource = new BlockchainDataSource {
      override def getParameters(): BlockchainParameters = parentImpl.getParameters
      override def getLastBlockHeaders(count: Int, onlyFullHeaders: Boolean): util.List[BlockHeader] = shiftedHeaders
      override def getBoxById(id: String, inPool: Boolean, spent: Boolean): InputBox =
        underlyingSource.getBoxById(id, inPool, spent)
      override def sendTransaction(tx: SignedTransaction): String =
        underlyingSource.sendTransaction(tx)
      override def getUnspentBoxesFor(address: Address, offset: Int, limit: Int): util.List[InputBox] =
        underlyingSource.getUnspentBoxesFor(address, offset, limit)
      override def getUnconfirmedUnspentBoxesFor(address: Address, offset: Int, limit: Int): util.List[InputBox] =
        underlyingSource.getUnconfirmedUnspentBoxesFor(address, offset, limit)
      override def getUnconfirmedTransactions(offset: Int, limit: Int): util.List[Transaction] =
        underlyingSource.getUnconfirmedTransactions(offset, limit)
    }

    val parentHeaderId = ScalaBridge.toSigmaHeader(confirmedTip).id.asInstanceOf[Coll[java.lang.Byte]]
    val childPreHeader = parentImpl.createPreHeader()
      .parentId(parentHeaderId)
      .height(height)
      .minerPk(miner)
      .build()

    val childContext =
      if (useUpcomingHeight) {
        new BlockchainContextImpl(cachedSource, parent.getNetworkType) {
          override def getHeight: Int = height
          override def newTxBuilder(): UnsignedTransactionBuilder = super.newTxBuilder().preHeader(childPreHeader)
        }
      } else {
        new BlockchainContextImpl(cachedSource, parent.getNetworkType)
      }

    Child(childContext, childPreHeader)
  }

  private def requireNodeContext(context: BlockchainContext): BlockchainContextImpl = context match {
    case impl: BlockchainContextImpl => impl
    case _ => throw new IllegalArgumentException("V2 signing requires an Appkit node context")
  }
}
