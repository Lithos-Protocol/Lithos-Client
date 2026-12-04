package transactions.batching.lithosdex

import lithosdex.contracts.{LDContractKind, LDContracts, LDT2TContracts, LithosDexContracts}
import lithosdex.v2.LD2Contracts
import node.NodeApi
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.sdk.ErgoId
import sigma.ast.SCollection.SByteArray
import sigma.ast.{Constant, ErgoTree, SType}

import scala.util.Try

/**
 * Checks that a pool box belongs to a LithosDex deployment before anything is built against it.
 *
 * Every deployment's contracts are the same four templates with its own ids put in. A pool box is one
 * deployment's only when the contracts built from its own ids (pool NFT at tokens(0), provision token at
 * tokens(2), vault NFT from its tree's CONST_VAULT_NFT) reproduce its tree exactly, and its vault is the
 * only box holding the vault NFT, at the vault tree built from the same ids. The pool tree never names
 * the provision token, so only the vault check ties it to the deployment.
 *
 * It cannot tell how a pool was minted: provision tokens kept back at genesis can be forged into provisions.
 * That matters to whoever lists a pool, not to an executor, which only builds what the contracts accept.
 */
object LDDeployments {

  /**
   * The deployment a pool box belongs to, if the contracts built from its own ids reproduce its tree and
   * it holds exactly three distinct tokens, the first a single unit. No node reads and no compiling.
   */
  def verify(networkType: NetworkType, ergoTreeHex: String, assets: Seq[(String, Long)]): Option[LDContracts] = {
    val tree = ergoTreeHex.toLowerCase
    for {
      (poolNft, poolAmount) <- assets.headOption
      if poolAmount == 1L && assets.size == 3 && assets.map(_._1.toLowerCase).distinct.size == 3
      parsed <- Try(ErgoTree.fromHex(tree)).toOption
      vault <- parsed.constants.lift(VaultNftIndex).flatMap(bytesOf) if vault.length == 32
      contracts <- Try(LDContracts(ErgoId.create(poolNft), new ErgoId(vault), ErgoId.create(assets(2)._1),
        networkType)).toOption
      if contracts.liquidityPool.ergoTreeHex == tree
    } yield contracts
  }

  /** Outcome of checking a deployment's fee vault against the node's indexed unspent boxes. */
  sealed trait VaultCheck
  object VaultCheck {
    case object Standing extends VaultCheck
    case object Empty extends VaultCheck
    case object Invalid extends VaultCheck
  }

  /** Checks a deployment's vault NFT against the node's indexed unspent boxes, distinguishing empty from invalid. */
  def checkVault(nodeApi: NodeApi, vaultNft: String, feeVaultErgoTree: String): VaultCheck = {
    val boxes = nodeApi.unspentBoxesByTokenId(vaultNft, Paging(0, 2), SortDirection.Desc,
      MempoolOptions.ConfirmedOnly).get
    if (boxes.isEmpty) VaultCheck.Empty
    else if (boxes.size == 1 && boxes.head.box.ergoTree.equalsIgnoreCase(feeVaultErgoTree)) VaultCheck.Standing
    else VaultCheck.Invalid
  }

  /** The deployment's vault: the only unspent box carrying its NFT, at the vault tree built from its ids. */
  def vaultStands(nodeApi: NodeApi, contracts: LDContracts): Boolean =
    checkVault(nodeApi, contracts.vaultNFT.toString, contracts.feeVault.ergoTreeHex) == VaultCheck.Standing

  /**
   * The token/token deployment a pool box belongs to, by the same test as [[verify]]: four distinct tokens
   * (NFT, X, Y, provision token), the first a single unit, and a tree the contracts built from its own ids
   * reproduce. Says nothing about how it was minted; that is `LDT2TGenesis`'s question.
   */
  def verifyT2T(ergoTreeHex: String, assets: Seq[(String, Long)]): Option[LDT2TContracts] = {
    val tree = ergoTreeHex.toLowerCase
    for {
      (poolNft, poolAmount) <- assets.headOption
      if poolAmount == 1L && assets.size == 4 && assets.map(_._1.toLowerCase).distinct.size == 4
      parsed <- Try(ErgoTree.fromHex(tree)).toOption
      vault <- parsed.constants.lift(T2TVaultNftIndex).flatMap(bytesOf) if vault.length == 32
      contracts <- Try(LDT2TContracts(ErgoId.create(poolNft), new ErgoId(vault), ErgoId.create(assets(3)._1))).toOption
      if contracts.liquidityPool.ergoTreeHex == tree
    } yield contracts
  }

  /** The token/token deployment's vault: the only unspent box carrying its NFT, at its vault tree. */
  def vaultStands(nodeApi: NodeApi, contracts: LDT2TContracts): Boolean =
    checkVault(nodeApi, contracts.vaultNFT.toString, contracts.feeVault.ergoTreeHex) == VaultCheck.Standing

  /** Authenticate against a precompiled, explicitly selected hub deployment. */
  def verifyV2Hub(box: NodeBox, contracts: LD2Contracts.Hub): Boolean =
    box.ergoTree.equalsIgnoreCase(contracts.pool.guard.ergoTreeHex) && box.assets.size == 3 &&
      box.assets.head.tokenId.equalsIgnoreCase(contracts.poolNft.toString) && box.assets.head.amount == 1L &&
      box.assets(1).tokenId.equalsIgnoreCase(contracts.tokenY.toString) && box.assets(1).amount > 0L &&
      box.assets(2).tokenId.equalsIgnoreCase(contracts.provisionToken.toString) && box.assets(2).amount > 0L

  def verifyV2Vault(box: NodeBox, contracts: LD2Contracts.Hub): Boolean =
    box.ergoTree.equalsIgnoreCase(contracts.feeVault.ergoTreeHex) &&
      box.assets.headOption.exists(a => a.tokenId.equalsIgnoreCase(contracts.vaultNft.toString) && a.amount == 1L) &&
      box.assets.size <= 2 && box.assets.lift(1).forall(a =>
        a.tokenId.equalsIgnoreCase(contracts.tokenY.toString) && a.amount > 0L)

  /** The CL guard alone cannot establish provenance. Check the spent mint input and the original outputs. */
  def verifyV2Position(node: NodeApi, box: NodeBox, contracts: LD2Contracts.CL): Try[Boolean] = Try {
    val guard = contracts.pool.guard.ergoTreeHex
    val position = box.assets.headOption.filter(_.amount == 2L).map(_.tokenId.toLowerCase(java.util.Locale.ROOT))
    val hasPair = box.assets.size == 1 ||
      (box.assets.size == 2 && box.assets(1).tokenId.equalsIgnoreCase(contracts.tokenY.toString) && box.assets(1).amount > 0L)
    if (!box.ergoTree.equalsIgnoreCase(guard) || !hasPair) false
    else position.exists { tokenId =>
      node.indexedBoxById(tokenId).get.exists { mint =>
        mint.boxId.equalsIgnoreCase(tokenId) && mint.ergoTree.equalsIgnoreCase(contracts.mint.ergoTreeHex) &&
          mint.spentTransactionId.flatMap(node.indexedTransactionById(_).get).exists { tx =>
            tx.numConfirmations > 0 && tx.inputs.headOption.exists(_.boxId.equalsIgnoreCase(tokenId)) &&
              tx.outputs.headOption.exists(_.assets.exists(a => a.tokenId.equalsIgnoreCase(tokenId) && a.amount == 1L)) &&
              tx.outputs.lift(1).exists(out => out.ergoTree.equalsIgnoreCase(guard) &&
                out.assets.headOption.exists(a => a.tokenId.equalsIgnoreCase(tokenId) && a.amount == 2L)) &&
              !tx.outputs.drop(2).exists(_.assets.exists(_.tokenId.equalsIgnoreCase(tokenId)))
          }
      }
    }
  }

  /** Where CONST_VAULT_NFT sits among a pool tree's constants; the same in every deployment. */
  private lazy val VaultNftIndex: Int =
    LithosDexContracts.indexOf(LDContractKind.LiquidityPool, LithosDexContracts.VAULT_NFT)

  private lazy val T2TVaultNftIndex: Int =
    LithosDexContracts.indexOf(LDContractKind.T2TLiquidityPool, LithosDexContracts.VAULT_NFT)

  private def bytesOf(constant: Constant[SType]): Option[Array[Byte]] =
    if (constant.tpe != SByteArray) None
    else constant.value match {
      case coll: sigma.Coll[_] => Try(coll.asInstanceOf[sigma.Coll[Byte]].toArray).toOption
      case _ => None
    }
}
