package transactions.batching.lithosdex

import lithosdex.contracts.{LDContractKind, LDContracts, LDT2TContracts, LithosDexContracts}
import lithosdex.v2.LD2Scripts
import node.NodeApi
import lithosdex.LDHelpers
import node.model.{IndexedBox, MempoolOptions, NodeBox, Paging, SortDirection}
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

  // ── LithosDex V2 authentication ────────────────────────────────────────────

  /** Authenticate a V2 settlement singleton box against its guard tree and settlement NFT. */
  def verifyV2Singleton(box: NodeBox, scripts: LD2Scripts.Compiled): Boolean =
    box.ergoTree.equalsIgnoreCase(scripts.settlement.ergoTreeHex) &&
    box.assets.size == 1 &&
    box.assets.head.tokenId.equalsIgnoreCase(scripts.protocol.settlementNft.toString) &&
    box.assets.head.amount == 1L

  /** Authenticate a V2 full-range pool box against the shared full-range guard and exact token slots. */
  def verifyV2FullRange(box: NodeBox,
                        scripts: LD2Scripts.Compiled,
                        ids: LD2Scripts.FullRangeIds): Boolean = {
    val expectedSize = if (ids.tokenX.isEmpty) 3 else 4
    val yIdx = expectedSize - 2
    val pIdx = expectedSize - 1
    box.ergoTree.equalsIgnoreCase(scripts.fullRange.guard.ergoTreeHex) &&
    box.assets.size == expectedSize &&
    box.assets.head.tokenId.equalsIgnoreCase(ids.poolNft.toString) &&
    box.assets.head.amount == 1L &&
    ids.tokenX.forall(x => box.assets(1).tokenId.equalsIgnoreCase(x.toString) && box.assets(1).amount > 0L) &&
    box.assets(yIdx).tokenId.equalsIgnoreCase(ids.tokenY.toString) &&
    box.assets(yIdx).amount > 0L &&
    box.assets(pIdx).tokenId.equalsIgnoreCase(ids.provisionToken.toString) &&
    box.assets(pIdx).amount > 0L
  }

  /** Authenticate a V2 vault box against its per-pool script, vault NFT, and optional pair tokens. */
  def verifyV2Vault(box: NodeBox,
                    poolScripts: LD2Scripts.FullRangeScripts,
                    ids: LD2Scripts.FullRangeIds): Boolean =
    box.ergoTree.equalsIgnoreCase(poolScripts.vault.ergoTreeHex) &&
    box.assets.headOption.exists(asset => asset.tokenId.equalsIgnoreCase(ids.vaultNft.toString) && asset.amount == 1L) &&
    box.assets.size <= 3 &&
    box.assets.drop(1).forall { asset =>
      asset.amount > 0L &&
      (ids.tokenX.exists(x => asset.tokenId.equalsIgnoreCase(x.toString)) ||
        asset.tokenId.equalsIgnoreCase(ids.tokenY.toString))
    }

  /**
   * Authenticate a V2 CL position box by tracing its mint provenance on chain.
   *
   * Because every CL position shares the same guard tree, the guard alone cannot distinguish a
   * genuine position from an arbitrary box carrying 2 units of a spoofed token. We verify that the
   * token ID equals a spent `LD2_PositionMint` request box whose confirmed spending transaction
   * issued exactly 1 unit to output 0 (owner bearer NFT), 2 units to output 1 under the CL guard,
   * and 0 units elsewhere.
   */
  def verifyV2Position(node: NodeApi, box: NodeBox, scripts: LD2Scripts.Compiled): Try[Boolean] =
    v2PositionIdentity(box, scripts).fold(Try(false))(verifyV2PositionMint(node, _, scripts))

  /** Cheap structural screening before parsing registers or making mint-provenance RPCs. */
  def v2PositionIdentity(box: NodeBox, scripts: LD2Scripts.Compiled): Option[String] =
    for {
      identity <- box.assets.headOption
      if box.ergoTree.equalsIgnoreCase(scripts.cl.guard.ergoTreeHex)
      if identity.amount == 2L && identity.tokenId.matches("[0-9a-fA-F]{64}")
      if box.assets.size <= 3
      if box.assets.drop(1).forall(asset => !asset.tokenId.equalsIgnoreCase(identity.tokenId) && asset.amount > 0L)
    } yield identity.tokenId.toLowerCase(java.util.Locale.ROOT)

  /** Verify the confirmed issuance transaction for a position ID that passed the local checks. */
  def verifyV2PositionMint(node: NodeApi, positionTokenId: String, scripts: LD2Scripts.Compiled): Try[Boolean] = Try {
    node.indexedBoxById(positionTokenId).get.exists { mintRequestBox =>
      mintRequestBox.boxId.equalsIgnoreCase(positionTokenId) &&
      mintRequestBox.ergoTree.equalsIgnoreCase(scripts.positionMint.ergoTreeHex) &&
      mintRequestBox.spentTransactionId.flatMap(node.indexedTransactionById(_).get).exists { mintTx =>
        mintTx.numConfirmations > 0 &&
        mintTx.inputs.headOption.exists(_.boxId.equalsIgnoreCase(positionTokenId)) &&
        mintTx.outputs.headOption.exists(_.assets.exists(a => a.tokenId.equalsIgnoreCase(positionTokenId) && a.amount == 1L)) &&
        mintTx.outputs.lift(1).exists { positionOutput =>
          positionOutput.ergoTree.equalsIgnoreCase(scripts.cl.guard.ergoTreeHex) &&
          positionOutput.assets.headOption.exists(a => a.tokenId.equalsIgnoreCase(positionTokenId) && a.amount == 2L)
        } &&
        !mintTx.outputs.drop(2).exists(_.assets.exists(_.tokenId.equalsIgnoreCase(positionTokenId)))
      }
    }
  }

  /**
   * Verify a V2 full-range pool's genesis on chain, for pools anyone can create, such as LIT/X.
   *
   * Every full-range pool shares one guard, so the guard alone cannot tell a genesis from a box
   * whose pool NFT was issued twice or whose provision token was minted beyond its supply. The
   * provision token's ID is the genesis transaction's first input, which held the pool NFT. That
   * confirmed transaction must mint the whole provision supply, all but one unit into the pool at
   * output 0, and put the vault NFT under the pool's vault script at output 1. The pool and vault
   * NFTs must each have been issued once.
   */
  def verifyV2FullRangeGenesis(node: NodeApi,
                               ids: LD2Scripts.FullRangeIds,
                               scripts: LD2Scripts.Compiled): Try[Boolean] = Try {
    val poolNft   = ids.poolNft.toString
    val provision = ids.provisionToken.toString
    val vaultTree = scripts.fullRangePool(ids).vault.ergoTreeHex
    def issuedOnce(id: ErgoId): Boolean = node.tokenById(id.toString).get.exists(_.emissionAmount == 1L)
    def amountOf(box: IndexedBox, id: String): Long =
      box.assets.iterator.filter(_.tokenId.equalsIgnoreCase(id)).map(_.amount).sum

    issuedOnce(ids.poolNft) && issuedOnce(ids.vaultNft) &&
    node.indexedBoxById(provision).get.exists { seed =>
      amountOf(seed, poolNft) == 1L &&
      seed.spentTransactionId.flatMap(node.indexedTransactionById(_).get).exists { genesis =>
        genesis.numConfirmations > 0 &&
        genesis.inputs.headOption.exists(_.boxId.equalsIgnoreCase(provision)) &&
        genesis.outputs.headOption.exists { pool =>
          pool.ergoTree.equalsIgnoreCase(scripts.fullRange.guard.ergoTreeHex) &&
          amountOf(pool, poolNft) == 1L &&
          amountOf(pool, provision) == LDHelpers.PROV_TOKEN_SUPPLY - 1L
        } &&
        genesis.outputs.lift(1).exists { vault =>
          vault.ergoTree.equalsIgnoreCase(vaultTree) && amountOf(vault, ids.vaultNft.toString) == 1L
        } &&
        genesis.outputs.iterator.map(amountOf(_, provision)).sum == LDHelpers.PROV_TOKEN_SUPPLY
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
