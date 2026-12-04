package lithosdex.v2

import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType, Parameters}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, Mutator}

/**
 * Compiled LithosDex V2 contract sets for the full-range ERG/LIT hub and independent CL positions.
 *
 * Compiling ErgoScript templates is relatively expensive; callers should instantiate one [[Hub]] or
 * [[CL]] per deployment configuration and reuse it across transactions.
 */
object LD2Contracts {

  /**
   * On-chain protocol references pinned into protected session scripts (Ops 1–3).
   *
   * @param configNft       singleton NFT of the Lithos emission config box (supplies the holding script hash)
   * @param collateralToken token ID authenticating current-height genesis beacons at the emission gate
   * @param gate            emission gate contract guarding genesis beacons
   * @param venueNft        singleton NFT of the authenticated legacy V1 ERG/LIT pool venue
   * @param venue           compiled V1 pool contract for the authenticated venue
   */
  final case class ProtectedConfig(configNft: ErgoId,
                                   collateralToken: ErgoId,
                                   gate: Contract,
                                   venueNft: ErgoId,
                                   venue: Contract)

  /** Compiled protected-session operation scripts pinned behind slots 1..3 of [[LD2_HubGuard]]. */
  final case class ProtectedScripts(open: Contract,
                                    continue: Contract,
                                    close: Contract)

  /**
   * Complete guard and operation script table for a V2 hub or CL position.
   *
   * Operation indices in `CONST_OP_HASHES`:
   *   0 -> [[publicSwap]], 1 -> open, 2 -> continue, 3 -> close, 4 -> [[admin]], 5 -> [[refresh]].
   * When [[protectedOps]] is `None`, slots 1..3 pin `{ sigmaProp(false) }` for offline custody deployments.
   */
  final case class PoolScripts(guard: Contract,
                               publicSwap: Contract,
                               admin: Contract,
                               refresh: Contract,
                               protectedOps: Option[ProtectedScripts])

  // ── Full-range hub deployment ──────────────────────────────────────────────────────────────────

  /** Compiled contract suite for one canonical ERG/LIT full-range hub deployment. */
  final class Hub(val poolNft: ErgoId,
                  val vaultNft: ErgoId,
                  val provisionToken: ErgoId,
                  val tokenY: ErgoId,
                  network: NetworkType,
                  protection: Option[ProtectedConfig] = None) {

    require(
      Set(poolNft, vaultNft, provisionToken, tokenY).size == 4,
      "Hub assets must have distinct token IDs"
    )

    private def baseConstants(): ConstantsBuilder =
      ConstantsBuilder.create()
        .item("CONST_POOL_NFT", Colls.fromArray(poolNft.getBytes))
        .item("CONST_VAULT_NFT", Colls.fromArray(vaultNft.getBytes))
        .item("CONST_PROV_TOKEN", Colls.fromArray(provisionToken.getBytes))
        .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    /** Provision spend logic with 3-year (788,401-block) permissionless renewal, supplied via CTX(64). */
    lazy val provisionLogic: Contract =
      compile(network, "LD2_Provision_3Y", baseConstants().build())

    /** Thin guard carried by every live hub provision box; pins [[provisionLogic]]'s value hash. */
    lazy val provision: Contract =
      compile(
        network,
        "LD_Provision_Guard",
        ConstantsBuilder.create()
          .item("CONST_PROVISION_LOGIC_HASH", Colls.fromArray(provisionLogic.hashedValueBytes))
          .build()
      )

    /** Permanent singleton fee vault holding flushed hub fees. */
    lazy val feeVault: Contract =
      compile(network, "LD2_FeeVault", baseConstants().build())

    /** Hub guard and all operation scripts (public swap, liquidity/vault admin, refresh, and optional protected ops). */
    lazy val pool: PoolScripts = {
      val publicSwapScript = compile(network, "LD2_HubPublicSwap", baseConstants().build())
      val liquidityScript = compile(
        network,
        "LD2_HubLiquidity",
        baseConstants()
          .item("CONST_PROVISION_HASH", Colls.fromArray(provision.hashedPropBytes))
          .build()
      )
      val refreshScript = compile(network, "LD2_HubRefresh", baseConstants().build())
      val protectedOpt = protection.map { protectedConfig =>
        compileProtectedScripts(network, protectedConfig, baseConstants _, isClPosition = false)
      }

      assemblePoolScripts(network, publicSwapScript, liquidityScript, refreshScript, protectedOpt)
    }
  }

  // ── Concentrated-liquidity (CL) position family ────────────────────────────────────────────────

  /** Compiled contract suite shared by all V2 ERG/LIT concentrated-liquidity positions. */
  final class CL(val tokenY: ErgoId,
                 network: NetworkType,
                 protection: Option[ProtectedConfig] = None) {

    private def baseConstants(): ConstantsBuilder =
      ConstantsBuilder.create()
        .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)

    /** CL guard and operation scripts; individual positions are distinguished by their mint-proven token ID. */
    lazy val pool: PoolScripts = {
      val publicSwapScript = compile(network, "LD2_CLPublicSwap", baseConstants().build())
      val ownerAdminScript = compile(network, "LD2_CLOwnerAdmin", baseConstants().build())
      val refreshScript    = compile(network, "LD2_CLRefresh", baseConstants().build())
      val protectedOpt     = protection.map { protectedConfig =>
        compileProtectedScripts(network, protectedConfig, baseConstants _, isClPosition = true)
      }

      assemblePoolScripts(network, publicSwapScript, ownerAdminScript, refreshScript, protectedOpt)
    }

    /** Mint request contract pinning `pool.guard`'s proposition hash; compiling with vs. without protection yields distinct mint trees. */
    lazy val mint: Contract =
      compile(
        network,
        "LD2_CLMint",
        baseConstants()
          .item("CONST_GUARD_HASH", Colls.fromArray(pool.guard.hashedPropBytes))
          .build()
      )
  }

  // ── Internal script assembly helpers ───────────────────────────────────────────────────────────

  /** Compile `LD2_HubGuard` pinning the six operation value hashes in canonical op-code order [0..5]. */
  private def assemblePoolScripts(network: NetworkType,
                                  publicSwapScript: Contract,
                                  adminScript: Contract,
                                  refreshScript: Contract,
                                  protectedOpt: Option[ProtectedScripts]): PoolScripts = {
    val disabledOp = Contract.fromErgoScript(
      network,
      ConstantsBuilder.empty(),
      "{ sigmaProp(false) }",
      Seq.empty[Mutator]
    )

    val protectedSlotScripts = protectedOpt
      .map(ops => Seq(ops.open, ops.continue, ops.close))
      .getOrElse(Seq.fill(3)(disabledOp))

    val orderedOpHashes = ((publicSwapScript +: protectedSlotScripts) ++ Seq(adminScript, refreshScript))
      .map(script => Colls.fromArray(script.hashedValueBytes))

    val guardConstants = ConstantsBuilder.create()
      .item("CONST_OP_HASHES", Colls.fromArray(orderedOpHashes.toArray))
      .build()

    val guardContract = compile(network, "LD2_HubGuard", guardConstants)
    PoolScripts(guardContract, publicSwapScript, adminScript, refreshScript, protectedOpt)
  }

  /** Compile shared protected-session templates (`LD2_ProtectedSwap` and `LD2_ArbClose`) for hub or CL layout. */
  private def compileProtectedScripts(network: NetworkType,
                                      protectedConfig: ProtectedConfig,
                                      baseBuilder: () => ConstantsBuilder,
                                      isClPosition: Boolean): ProtectedScripts = {
    def sharedProtectedConstants(): ConstantsBuilder = {
      val builder = baseBuilder()
      if (isClPosition) {
        // Shared ErgoScript templates reference these identifiers only inside the `!CONST_CL` hub branch.
        builder.item("CONST_POOL_NFT", Colls.fromArray(Array.emptyByteArray))
        builder.item("CONST_PROV_TOKEN", Colls.fromArray(Array.emptyByteArray))
      }
      builder
        .item("CONST_CL", isClPosition)
        .item("CONST_CONFIG_NFT", Colls.fromArray(protectedConfig.configNft.getBytes))
        .item("CONST_COLLAT_TOKEN", Colls.fromArray(protectedConfig.collateralToken.getBytes))
        .item("CONST_GATE_HASH", Colls.fromArray(protectedConfig.gate.hashedPropBytes))
        .item("CONST_VENUE_NFT", Colls.fromArray(protectedConfig.venueNft.getBytes))
        .item("CONST_VENUE_HASH", Colls.fromArray(protectedConfig.venue.hashedPropBytes))
    }

    val openScript = compile(
      network,
      "LD2_ProtectedSwap",
      sharedProtectedConstants().item("CONST_OPEN", true).build()
    )
    val continueScript = compile(
      network,
      "LD2_ProtectedSwap",
      sharedProtectedConstants().item("CONST_OPEN", false).build()
    )
    val closeScript = compile(
      network,
      "LD2_ArbClose",
      sharedProtectedConstants()
        .item("CONST_MINER_FEE", Parameters.MinFee)
        .item("CONST_MINER_FEE_HASH", Colls.fromArray(Contract.FEE.hashedPropBytes))
        .build()
    )

    ProtectedScripts(openScript, continueScript, closeScript)
  }

  private def compile(network: NetworkType, scriptName: String, constants: Constants): Contract =
    Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(scriptName), Seq.empty[Mutator])
}
