package lithosdex.v2

import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, Mutator}

/** The offline contract sets. The caller keeps a single compiled instance for each fixture deployment. */
object LD2Contracts {

  final case class PoolScripts(guard: Contract, publicSwap: Contract, admin: Contract, refresh: Contract)

  final class Hub(val poolNft: ErgoId, val vaultNft: ErgoId, val provisionToken: ErgoId, val tokenY: ErgoId,
                  network: NetworkType) {
    require(Set(poolNft, vaultNft, provisionToken, tokenY).size == 4, "Hub assets must have distinct token IDs")

    private def constants: ConstantsBuilder = ConstantsBuilder.create()
      .item("CONST_POOL_NFT", Colls.fromArray(poolNft.getBytes))
      .item("CONST_VAULT_NFT", Colls.fromArray(vaultNft.getBytes))
      .item("CONST_PROV_TOKEN", Colls.fromArray(provisionToken.getBytes))
      .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
      .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    lazy val provisionLogic: Contract = compile(network, "LD2_Provision", constants.build())
    lazy val provision: Contract = compile(network, "LD_Provision_Guard", ConstantsBuilder.create()
      .item("CONST_PROVISION_LOGIC_HASH", Colls.fromArray(provisionLogic.hashedValueBytes)).build())
    lazy val feeVault: Contract = compile(network, "LD2_FeeVault", constants.build())
    lazy val pool: PoolScripts = {
      val publicSwap = compile(network, "LD2_HubPublicSwap", constants.build())
      val liquidity = compile(network, "LD2_HubLiquidity", constants
        .item("CONST_PROVISION_HASH", Colls.fromArray(provision.hashedPropBytes)).build())
      val refresh = compile(network, "LD2_HubRefresh", constants.build())
      offlinePool(network, publicSwap, liquidity, refresh)
    }
  }

  final class CL(val tokenY: ErgoId, network: NetworkType) {
    private def constants: ConstantsBuilder = ConstantsBuilder.create()
      .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
      .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    lazy val pool: PoolScripts = offlinePool(network,
      compile(network, "LD2_CLPublicSwap", constants.build()),
      compile(network, "LD2_CLOwnerAdmin", constants.build()),
      compile(network, "LD2_CLRefresh", constants.build()))

    lazy val mint: Contract = compile(network, "LD2_CLMint", constants
      .item("CONST_GUARD_HASH", Colls.fromArray(pool.guard.hashedPropBytes)).build())
  }

  private def offlinePool(network: NetworkType, swap: Contract, admin: Contract, refresh: Contract): PoolScripts = {
    val disabled = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(false) }", Seq.empty[Mutator])
    val hashes = Seq(swap, disabled, disabled, disabled, admin, refresh).map(c => Colls.fromArray(c.hashedValueBytes))
    val guardConstants = ConstantsBuilder.create().item("CONST_OP_HASHES", Colls.fromArray(hashes.toArray)).build()
    PoolScripts(compile(network, "LD2_HubGuard", guardConstants), swap, admin, refresh)
  }

  private def compile(network: NetworkType, name: String, constants: Constants): Contract =
    Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(name), Seq.empty[Mutator])
}
