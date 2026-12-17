import lithosdex.v2.{LD2Scripts, LD2Settlement}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{Address, NetworkType}
import org.ergoplatform.sdk.ErgoId
import work.lithos.mutations.Contract

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/**
 * Export exact ErgoTrees, addresses, value bytes, template bytes, hashes, sizes and operation pin tables for the
 * settlement-design LithosDex V2 contract set ([[LD2Scripts]]).
 *
 * Usage:
 *   LD2ContractPins <output.tsv> <settlementNFT> [<poolNFT> <vaultNFT> <provisionToken> [<tokenXOrErg> <tokenY>]]
 */
object LD2ContractPins {
  def main(args: Array[String]): Unit = {
    require(args.length == 2 || args.length == 5 || args.length == 7,
      "Usage: LD2ContractPins <output.tsv> <settlementNFT> [<poolNFT> <vaultNFT> <provisionToken> [<tokenXOrErg> <tokenY>]]")
    val settlementNft = ErgoId.create(args(1))
    val poolDeployment: Option[(ErgoId, ErgoId, ErgoId, Option[Option[ErgoId]], Option[ErgoId])] = args.drop(2) match {
      case Array(pool, vault, provision) =>
        Some((ErgoId.create(pool), ErgoId.create(vault), ErgoId.create(provision), None, None))
      case Array(pool, vault, provision, tokenX, tokenY) =>
        val parsedX = if (tokenX.equalsIgnoreCase("ERG") || tokenX.isEmpty) None else Some(ErgoId.create(tokenX))
        Some((ErgoId.create(pool), ErgoId.create(vault), ErgoId.create(provision), Some(parsedX), Some(ErgoId.create(tokenY))))
      case _ => None
    }

    val header = Seq(
      "network", "settlement_nft", "scope", "pool_nft", "vault_nft", "provision_token", "token_x", "token_y", "lit_token",
      "contract", "operation", "proposition_hash", "value_hash", "tree_bytes", "value_bytes",
      "op_pins", "template_hex", "ergo_tree_hex", "value_hex", "address"
    )

    val rows = Seq(NetworkType.MAINNET, NetworkType.TESTNET).flatMap { network =>
      val protocol = LD2Scripts.Protocol.forNetwork(network, settlementNft)
      val lit      = protocol.litId
      val scripts  = LD2Scripts(network, protocol)

      val sharedPrefix = Seq(network.toString, settlementNft.toString, "protocol", "", "", "", "", "", lit.toString)

      def row(prefix: Seq[String], name: String, contract: Contract, op: String = "", pins: String = ""): Seq[String] =
        prefix ++ Seq(
          name,
          op,
          contract.hashedPropBytesHex,
          Hex.toHexString(contract.hashedValueBytes),
          contract.propBytes.length.toString,
          contract.valueBytes.length.toString,
          pins,
          Hex.toHexString(contract.ergoTree.template),
          contract.ergoTreeHex,
          Hex.toHexString(contract.valueBytes),
          Address.fromErgoTree(contract.ergoTree, network).toString
        )

      def poolRows(name: String, ops: LD2Scripts.PoolOps): Seq[Seq[String]] = {
        val table = Seq(
          "PublicSwap" -> ops.publicSwap,
          "Settle"     -> ops.settle,
          "Admin"      -> ops.admin,
          "Refresh"    -> ops.refresh
        )
        val pins = table.flatMap(_._2.hashedValueBytes).toArray
        require(pins.length == 4 * 32, s"Expected 4 pinned operations for $name")
        row(sharedPrefix, s"$name.Guard", ops.guard, pins = Hex.toHexString(pins)) +:
          table.zipWithIndex.map { case ((opName, contract), idx) =>
            row(sharedPrefix, s"$name.$opName", contract, idx.toString)
          }
      }

      val protocolRows =
        poolRows("FullRange", scripts.fullRange) ++
        poolRows("CL", scripts.cl) ++
        Seq(
          row(sharedPrefix, "PositionMint", scripts.positionMint, pins = scripts.cl.guard.hashedPropBytesHex),
          row(sharedPrefix, "Settlement", scripts.settlement,
            pins = Hex.toHexString(scripts.settlementOpHashes)),
          row(sharedPrefix, "SettlementInit", scripts.settlementInit, LD2Scripts.SubOpInit.toString),
          row(sharedPrefix, "SettlementPlain", scripts.settlementPlain, LD2Scripts.SubOpPlain.toString),
          row(sharedPrefix, "SettlementChain", scripts.settlementChain, LD2Scripts.SubOpChain.toString),
          row(sharedPrefix, "RollupFeeBox", scripts.rollupFeeBox),
          row(sharedPrefix, "FeeAuction", scripts.feeAuction),
          row(sharedPrefix, "Order", scripts.order),
          row(sharedPrefix, "StreamOrder", scripts.streamOrder),
          row(sharedPrefix, "ChainOrder", scripts.chainOrder),
          row(sharedPrefix, "ChainSurplus", scripts.chainSurplus),
          row(sharedPrefix, "BuyLit", scripts.buyLit),
          row(sharedPrefix, "MewT2TPool", LD2Scripts.mewT2TPool, LD2Settlement.KindMewT2T.toString),
          row(sharedPrefix, "FullRangeCreate", scripts.fullRangeCreate,
            pins = Hex.toHexString(scripts.fullRangeCreateLogic.hashedValueBytes)),
          row(sharedPrefix, "FullRangeCreateLogic", scripts.fullRangeCreateLogic),
          // The templates a created pool's vault and provision guard are substituted into.
          row(sharedPrefix, "FullRange.VaultTemplate", scripts.vaultTemplate.template,
            pins = scripts.vaultTemplate.positions.mkString(",")),
          row(sharedPrefix, "FullRange.GuardTemplate", scripts.guardTemplate.template,
            pins = scripts.guardTemplate.positions.mkString(","))
        )

      val hubRows = poolDeployment.toSeq.flatMap { case (poolNft, vaultNft, provToken, optX, optY) =>
        val tokenX = optX.getOrElse(None)
        val tokenY = optY.getOrElse(lit)
        val ids = LD2Scripts.FullRangeIds(poolNft, vaultNft, provToken, tokenX, tokenY)
        val fr  = scripts.fullRangePool(ids)
        val scope = if (tokenX.isEmpty && tokenY == lit) "full-range-hub" else "full-range-pool"
        val hubPrefix = Seq(
          network.toString, settlementNft.toString, scope,
          poolNft.toString, vaultNft.toString, provToken.toString,
          tokenX.fold("ERG")(_.toString), tokenY.toString, lit.toString
        )
        Seq(
          row(hubPrefix, "FullRange.Vault", fr.vault),
          row(hubPrefix, "FullRange.ProvisionLogic", fr.provisionLogic),
          row(hubPrefix, "FullRange.ProvisionGuard", fr.provisionGuard,
            pins = Hex.toHexString(fr.provisionLogic.hashedValueBytes))
        )
      }

      protocolRows ++ hubRows
    }

    val lines = (header +: rows).map(_.mkString("\t")).mkString("", "\n", "\n")
    Files.write(Paths.get(args(0)), lines.getBytes(UTF_8))
  }
}
