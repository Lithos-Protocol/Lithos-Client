package lithosdex.v2

import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType, Parameters}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, Mutator}

/** The contract sets. Keep one compiled instance per deployment and reuse it across transactions. */
object LD2Contracts {

  final case class ProtectedConfig(configNft: ErgoId, collateralToken: ErgoId, gate: Contract,
                                   venueNft: ErgoId, venue: Contract)
  final case class ProtectedScripts(open: Contract, continue: Contract, close: Contract)
  final case class PoolScripts(guard: Contract, publicSwap: Contract, admin: Contract, refresh: Contract,
                               protectedOps: Option[ProtectedScripts])

  final class Hub(val poolNft: ErgoId, val vaultNft: ErgoId, val provisionToken: ErgoId, val tokenY: ErgoId,
                  network: NetworkType, protection: Option[ProtectedConfig] = None) {
    require(Set(poolNft, vaultNft, provisionToken, tokenY).size == 4, "Hub assets must have distinct token IDs")

    private def constants: ConstantsBuilder = ConstantsBuilder.create()
      .item("CONST_POOL_NFT", Colls.fromArray(poolNft.getBytes))
      .item("CONST_VAULT_NFT", Colls.fromArray(vaultNft.getBytes))
      .item("CONST_PROV_TOKEN", Colls.fromArray(provisionToken.getBytes))
      .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
      .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    lazy val provisionLogic: Contract = compile(network, "LD2_Provision_3Y", constants.build())
    lazy val provision: Contract = compile(network, "LD_Provision_Guard", ConstantsBuilder.create()
      .item("CONST_PROVISION_LOGIC_HASH", Colls.fromArray(provisionLogic.hashedValueBytes)).build())
    lazy val feeVault: Contract = compile(network, "LD2_FeeVault", constants.build())
    lazy val pool: PoolScripts = {
      val publicSwap = compile(network, "LD2_HubPublicSwap", constants.build())
      val liquidity = compile(network, "LD2_HubLiquidity", constants
        .item("CONST_PROVISION_HASH", Colls.fromArray(provision.hashedPropBytes)).build())
      val refresh = compile(network, "LD2_HubRefresh", constants.build())
      poolScripts(network, publicSwap, liquidity, refresh, protection.map(config =>
        protectedScripts(network, config, constants _, isCL = false)))
    }
  }

  final class CL(val tokenY: ErgoId, network: NetworkType, protection: Option[ProtectedConfig] = None) {
    private def constants: ConstantsBuilder = ConstantsBuilder.create()
      .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
      .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    lazy val pool: PoolScripts = poolScripts(network,
      compile(network, "LD2_CLPublicSwap", constants.build()),
      compile(network, "LD2_CLOwnerAdmin", constants.build()),
      compile(network, "LD2_CLRefresh", constants.build()), protection.map(config =>
        protectedScripts(network, config, constants _, isCL = true)))

    lazy val mint: Contract = compile(network, "LD2_CLMint", constants
      .item("CONST_GUARD_HASH", Colls.fromArray(pool.guard.hashedPropBytes)).build())
  }

  private def poolScripts(network: NetworkType, swap: Contract, admin: Contract, refresh: Contract,
                          protection: Option[ProtectedScripts]): PoolScripts = {
    val disabled = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(false) }", Seq.empty[Mutator])
    val protectedOps = protection.map(p => Seq(p.open, p.continue, p.close)).getOrElse(Seq.fill(3)(disabled))
    val hashes = ((swap +: protectedOps) ++ Seq(admin, refresh)).map(c => Colls.fromArray(c.hashedValueBytes))
    val guardConstants = ConstantsBuilder.create().item("CONST_OP_HASHES", Colls.fromArray(hashes.toArray)).build()
    PoolScripts(compile(network, "LD2_HubGuard", guardConstants), swap, admin, refresh, protection)
  }

  private def protectedScripts(network: NetworkType, config: ProtectedConfig, base: () => ConstantsBuilder,
                               isCL: Boolean): ProtectedScripts = {
    def constants = {
      val builder = base()
      if (isCL) {
        // The shared sources use these identifiers only in the hub branch.
        builder.item("CONST_POOL_NFT", Colls.fromArray(Array.emptyByteArray))
        builder.item("CONST_PROV_TOKEN", Colls.fromArray(Array.emptyByteArray))
      }
      builder.item("CONST_CL", isCL)
        .item("CONST_CONFIG_NFT", Colls.fromArray(config.configNft.getBytes))
        .item("CONST_COLLAT_TOKEN", Colls.fromArray(config.collateralToken.getBytes))
        .item("CONST_GATE_HASH", Colls.fromArray(config.gate.hashedPropBytes))
        .item("CONST_VENUE_NFT", Colls.fromArray(config.venueNft.getBytes))
        .item("CONST_VENUE_HASH", Colls.fromArray(config.venue.hashedPropBytes))
    }
    ProtectedScripts(
      compile(network, "LD2_ProtectedSwap", constants.item("CONST_OPEN", true).build()),
      compile(network, "LD2_ProtectedSwap", constants.item("CONST_OPEN", false).build()),
      compile(network, "LD2_ArbClose", constants.item("CONST_MINER_FEE", Parameters.MinFee)
        .item("CONST_MINER_FEE_HASH", Colls.fromArray(Contract.FEE.hashedPropBytes)).build()))
  }

  private def compile(network: NetworkType, name: String, constants: Constants): Contract =
    Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(name), Seq.empty[Mutator])
}
