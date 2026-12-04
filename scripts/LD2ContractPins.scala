import lithosdex.LDHelpers
import lithosdex.v2.{LD2Contracts, LD2Orders}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.sdk.ErgoId
import work.lithos.mutations.Contract

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** Export exact ErgoTrees and operation pins for the default ERG/LIT deployment policy. */
object LD2ContractPins {
  def main(args: Array[String]): Unit = {
    require(args.length == 1 || args.length == 4,
      "Usage: LD2ContractPins <output.tsv> [<poolNFT> <vaultNFT> <provisionToken>]")
    val deployment = args.drop(1).map(ErgoId.create) match {
      case Array(pool, vault, provision) => Some(LD2Contracts.HubDeployment(pool, vault, provision))
      case _ => None
    }
    val header = Seq("network", "family", "hub_pool_nft", "hub_vault_nft", "hub_provision_token", "lit_token",
      "contract", "operation", "proposition_hash", "value_hash", "tree_bytes", "op_and_family_pins",
      "template_hex", "ergo_tree_hex")
    val rows = Seq(NetworkType.MAINNET, NetworkType.TESTNET).flatMap { network =>
      val lit = LDHelpers.getTokenY(network)
      Seq(None, deployment).distinct.flatMap { hubDeployment =>
        val protection = LD2Contracts.networkProtection(network, hubDeployment.toVector)
        val cl = new LD2Contracts.CL(lit, network, Some(protection))
        val hub = hubDeployment.map(ids => new LD2Contracts.Hub(ids.poolNft, ids.vaultNft, ids.provisionToken,
          lit, network, Some(protection)))
        val family = hubDeployment.fold(Seq("cl-only", "", "", ""))(ids =>
          Seq("hub-and-cl", ids.poolNft.toString, ids.vaultNft.toString, ids.provisionToken.toString))
        val prefix = network.toString +: (family :+ lit.toString)

        def row(name: String, contract: Contract, op: String = "", pins: String = ""): Seq[String] =
          prefix ++ Seq(name, op, contract.hashedPropBytesHex, Hex.toHexString(contract.hashedValueBytes),
            contract.propBytes.length.toString, pins, Hex.toHexString(contract.ergoTree.template), contract.ergoTreeHex)

        def poolRows(name: String, pool: LD2Contracts.PoolScripts): Seq[Seq[String]] = {
          val ops = Seq("PublicSwap" -> pool.publicSwap, "OpenCustomerBatch" -> pool.protectedOps.open,
            "ContinueCustomer" -> pool.protectedOps.continue, "ArbAndClose" -> pool.protectedOps.close,
            "Admin" -> pool.admin, "Refresh" -> pool.refresh)
          require(pool.groupPins.take(6 * 32) == ops.flatMap(_._2.hashedValueBytes), s"Wrong dispatcher pins for $name")
          row(s"$name.Guard", pool.guard, pins = Hex.toHexString(pool.groupPins.toArray)) +:
            ops.zipWithIndex.map { case ((operation, contract), index) => row(s"$name.$operation", contract, index.toString) }
        }

        val clRows = poolRows("CL", cl.pool) ++ Seq(row("CL.Mint", cl.mint),
          row("CL.SwapOrder", LD2Orders.contract(network, lit, concentrated = true)), row("RollupFee", cl.pool.rollupFee))
        clRows ++ hub.toSeq.flatMap { contracts =>
          poolRows("Hub", contracts.pool) ++ Seq(row("Hub.FeeVault", contracts.feeVault), row("Hub.Provision", contracts.provision),
            row("Hub.ProvisionLogic", contracts.provisionLogic), row("Hub.SwapOrder", LD2Orders.contract(network, lit)))
        }
      }
    }
    val lines = (header +: rows).map(_.mkString("\t")).mkString("", "\n", "\n")
    Files.write(Paths.get(args(0)), lines.getBytes(UTF_8))
  }
}
