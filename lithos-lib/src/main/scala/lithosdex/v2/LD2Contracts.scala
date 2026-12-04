package lithosdex.v2

import lfsm.{LFSMHelpers, ScriptGenerator}
import lfsm.contracts.CollateralContract
import lithosdex.LDHelpers
import lithosdex.contracts.LDContracts
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import sigma.ast.ErgoTree
import work.lithos.mutations.{Contract, Mutator}

import java.util.Arrays

/**
 * Compiled LithosDex V2 contract sets for the full-range ERG/LIT hub and independent CL positions.
 *
 * Compiling ErgoScript templates is relatively expensive; callers should instantiate one [[Hub]] or
 * [[CL]] per deployment configuration and reuse it across transactions.
 */
object LD2Contracts {

  /** Maximum number of trading inputs in a single V2-only close. */
  val MaxGroupMembers: Int = 24
  final val DefaultCowHoldingFeeTenthsBps = 75L
  private[v2] final val ClCowLpFeeTenthsBps = 150L
  private[v2] final val CowFeeDenominator = 100000L

  /** Deployment identities pinned by a full-range hub's custody and public operations. */
  final case class HubDeployment(poolNft: ErgoId, vaultNft: ErgoId, provisionToken: ErgoId)

  /**
   * On-chain protocol references pinned into protected session scripts (Ops 1–3).
   *
   * @param configNft       singleton NFT of the Lithos emission config box (supplies the holding script hash)
   * @param collateralToken token ID authenticating current-height genesis beacons at the emission gate
   * @param gate            emission gate contract guarding genesis beacons
   * @param venueNft        singleton NFT of the authenticated legacy V1 ERG/LIT pool venue
   * @param venue           compiled V1 pool contract for the authenticated venue
   * @param groupHubs       full-range deployments in this settlement family, together with its CL contract
   */
  final case class ProtectedConfig(configNft: ErgoId,
                                   collateralToken: ErgoId,
                                   gate: Contract,
                                   venueNft: ErgoId,
                                   venue: Contract,
                                   groupHubs: Vector[HubDeployment] = Vector.empty,
                                   cowHoldingFeeTenthsBps: Long = DefaultCowHoldingFeeTenthsBps) {
    require(cowHoldingFeeTenthsBps >= 0L && cowHoldingFeeTenthsBps <= 10000L, "Invalid CoW Holding fee")
  }

  private val networkConfigs = new java.util.concurrent.ConcurrentHashMap[NetworkType, ProtectedConfig]()

  /** Standard emission and V1 venue references for a new ERG/LIT settlement family. */
  def networkProtection(network: NetworkType, groupHubs: Vector[HubDeployment] = Vector.empty): ProtectedConfig =
    networkConfigs.computeIfAbsent(network, key => {
      val legacy = LDContracts(LDHelpers.getPoolNFT(key), LDHelpers.getVaultNFT(key),
        LDHelpers.getProvToken(key), key)
      ProtectedConfig(LFSMHelpers.getEmConfigNft(key), LFSMHelpers.getCollatToken(key),
        CollateralContract.mkEmissionGateContract(key), legacy.poolNFT, legacy.liquidityPool)
    }).copy(groupHubs = groupHubs)

  /** Compiled protected-session operations pinned behind dispatcher slots 1 through 3. */
  final case class ProtectedScripts(open: Contract,
                                    continue: Contract,
                                    close: Contract)

  /**
   * Complete guard and operation script table for a V2 hub or CL position.
   *
   * Operation indices in `CONST_GUARD_PINS`:
   *   0 -> [[publicSwap]], 1 -> open, 2 -> continue, 3 -> close, 4 -> [[admin]], 5 -> [[refresh]].
   */
  final case class PoolScripts(guard: Contract,
                               publicSwap: Contract,
                               admin: Contract,
                               refresh: Contract,
                               protectedOps: ProtectedScripts,
                               groupPins: Vector[Byte],
                               rollupFee: Contract,
                               cowHoldingFeeTenthsBps: Long)

  private val feeContracts = new java.util.concurrent.ConcurrentHashMap[(NetworkType, ErgoId, ErgoId, Contract), Contract]()

  /** Custody is shared across pools and fee rates on this Lithos emission deployment. */
  def rollupFee(network: NetworkType, config: ProtectedConfig): Contract =
    feeContracts.computeIfAbsent((network, config.configNft, config.collateralToken, config.gate), _ =>
      compile(network, "LD2_RollupFee", ConstantsBuilder.create()
        .item("CONST_CONFIG_NFT", Colls.fromArray(config.configNft.getBytes))
        .item("CONST_COLLAT_TOKEN", Colls.fromArray(config.collateralToken.getBytes))
        .item("CONST_GATE_HASH", Colls.fromArray(config.gate.hashedPropBytes))
        .build()))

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

    private val deployment = HubDeployment(poolNft, vaultNft, provisionToken)

    /** Use this configuration for the CL mint that will share this hub's settlement family. */
    lazy val settlementFamily: ProtectedConfig = {
      val config = protection.getOrElse(networkProtection(network))
      val hubs = if (config.groupHubs.nonEmpty) config.groupHubs else Vector(deployment)
      require(hubs.contains(deployment), "Hub deployment is outside the protected settlement group")
      config.copy(groupHubs = hubs)
    }

    /** Hub guard and all six operations, including grouped protected settlement. */
    lazy val pool: PoolScripts = groupScripts(network, tokenY, settlementFamily).hubs(deployment)

    private[LD2Contracts] def core(config: ProtectedConfig): PoolCore = {
      val publicSwapScript = compile(network, "LD2_HubPublicSwap", baseConstants().build())
      val liquidityScript = compile(
        network,
        "LD2_HubLiquidity",
        baseConstants()
          .item("CONST_PROVISION_HASH", Colls.fromArray(provision.hashedPropBytes))
          .build()
      )
      val refreshScript = compile(network, "LD2_HubRefresh", baseConstants().build())
      val (open, continue) = compileCustomerScripts(network, config, baseConstants _, isClPosition = false)
      PoolCore(publicSwapScript, liquidityScript, refreshScript, open, continue)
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
    lazy val pool: PoolScripts =
      groupScripts(network, tokenY, protection.getOrElse(networkProtection(network))).cl

    private[LD2Contracts] def core(config: ProtectedConfig): PoolCore = {
      val publicSwapScript = compile(network, "LD2_CLPublicSwap", baseConstants().build())
      val ownerAdminScript = compile(network, "LD2_CLOwnerAdmin", baseConstants().build())
      val refreshScript    = compile(network, "LD2_CLRefresh", baseConstants().build())
      val (open, continue) = compileCustomerScripts(network, config, baseConstants _, isClPosition = true)
      PoolCore(publicSwapScript, ownerAdminScript, refreshScript, open, continue)
    }

    /** Mint request contract pinning this settlement family's CL guard. */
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

  /** Operations whose hashes can be computed before the close program is compiled. */
  private final case class PoolCore(publicSwap: Contract, admin: Contract, refresh: Contract,
                                    open: Contract, continue: Contract) {
    def pins: Array[Byte] = Seq(publicSwap, open, continue, admin, refresh).flatMap(_.hashedValueBytes).toArray
  }

  /** Compile protected customer opens and continuations for the hub or CL layout. */
  private def compileCustomerScripts(network: NetworkType,
                                     protectedConfig: ProtectedConfig,
                                     baseBuilder: () => ConstantsBuilder,
                                     isClPosition: Boolean): (Contract, Contract) = {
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
        .item("CONST_ROLLUP_FEE_HASH", Colls.fromArray(rollupFee(network, protectedConfig).hashedPropBytes))
        .item("CONST_COW_HOLDING_TENTHS_BPS", protectedConfig.cowHoldingFeeTenthsBps)
        .item("CONST_CL_COW_LP_TENTHS_BPS", ClCowLpFeeTenthsBps)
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
    (openScript, continueScript)
  }

  private final case class GroupScripts(cl: PoolScripts, hubs: Map[HubDeployment, PoolScripts])
  private val groupCache = new java.util.LinkedHashMap[(NetworkType, ErgoId, ProtectedConfig), GroupScripts]()
  private val MaxCachedGroups = 8
  private val MaxConfiguredHubs = 8

  /**
   * Compile the approved partial tables first. The typed close programs can pin their
   * fingerprints before any close hash exists. Finally every guard pins the resulting
   * close hashes in the same order. No contract needs the hash of its own final tree.
   */
  private def groupScripts(network: NetworkType, token: ErgoId, config: ProtectedConfig): GroupScripts =
    groupCache.synchronized {
      val key = (network, token, config)
      Option(groupCache.get(key)).getOrElse {
        val built = compileGroupScripts(network, token, config)
        if (groupCache.size() >= MaxCachedGroups) {
          groupCache.remove(groupCache.keySet().iterator().next())
        }
        groupCache.put(key, built)
        built
      }
    }

  private def compileGroupScripts(network: NetworkType, token: ErgoId, config: ProtectedConfig): GroupScripts = {
    val hubs = config.groupHubs.sortBy(_.poolNft.toString)
    require(hubs.size <= MaxConfiguredHubs && hubs.map(_.poolNft).distinct.size == hubs.size,
      "The settlement group has too many hubs or repeats an identity")
    val clCore = new CL(token, network).core(config)
    val feeGuard = rollupFee(network, config)
    val hubCores = hubs.map { hub =>
      new Hub(hub.poolNft, hub.vaultNft, hub.provisionToken, token, network).core(config)
    }
    val pools = clCore +: hubCores
    val cores = pools.map(_.pins)

    val probePins = Array.fill((6 + pools.size) * 32)(0x7b.toByte)
    val pinIndex = guardPinIndex(compileGroupGuard(network, probePins), probePins)
    val fingerprints = Colls.fromArray(cores.map(core => Colls.fromArray(scorex.crypto.hash.Blake2b256.hash(core))).toArray)
    val closeScripts = (None +: hubs.map(Some(_))).map { deployment =>
      val constants = ConstantsBuilder.create()
        .item("CONST_TOKEN_Y", Colls.fromArray(token.getBytes))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .item("CONST_CL", deployment.isEmpty)
        .item("CONST_POOL_NFT", Colls.fromArray(deployment.fold(Array.emptyByteArray)(_.poolNft.getBytes)))
        .item("CONST_PROV_TOKEN", Colls.fromArray(deployment.fold(Array.emptyByteArray)(_.provisionToken.getBytes)))
        .item("CONST_CONFIG_NFT", Colls.fromArray(config.configNft.getBytes))
        .item("CONST_COLLAT_TOKEN", Colls.fromArray(config.collateralToken.getBytes))
        .item("CONST_GATE_HASH", Colls.fromArray(config.gate.hashedPropBytes))
        .item("CONST_VENUE_NFT", Colls.fromArray(config.venueNft.getBytes))
        .item("CONST_VENUE_HASH", Colls.fromArray(config.venue.hashedPropBytes))
        .item("CONST_ROLLUP_FEE_HASH", Colls.fromArray(feeGuard.hashedPropBytes))
        .item("CONST_GROUP_CORES", fingerprints)
        .item("CONST_GUARD_PIN_INDEX", pinIndex)
        .item("CONST_MAX_GROUP_MEMBERS", MaxGroupMembers)
        .build()
      compile(network, "LD2_ArbClose", constants)
    }
    val compatibleCloses = closeScripts.flatMap(_.hashedValueBytes).toArray
    val groupPools = pools.indices.map { index =>
      val pool = pools(index)
      val core = cores(index)
      val close = closeScripts(index)
      val pins = core.take(3 * 32) ++ close.hashedValueBytes ++ core.drop(3 * 32) ++ compatibleCloses
      val guard = compileGroupGuard(network, pins)
      require(guardPinIndex(guard, pins) == pinIndex, "Grouped guard constant layout changed")
      PoolScripts(guard, pool.publicSwap, pool.admin, pool.refresh, ProtectedScripts(pool.open, pool.continue, close),
        pins.toVector, feeGuard, config.cowHoldingFeeTenthsBps)
    }
    GroupScripts(groupPools.head, hubs.zip(groupPools.tail).toMap)
  }

  private def compileGroupGuard(network: NetworkType, pins: Array[Byte]): Contract = {
    val constants = ConstantsBuilder.create().item("CONST_GUARD_PINS", Colls.fromArray(pins)).build()
    val guard = compile(network, "LD2_HubGuard", constants)
    Contract(ErgoTree.withSegregation(guard.ergoTree.header, guard.ergoTree.toProposition(true)))
  }

  private def guardPinIndex(guard: Contract, pins: Array[Byte]): Int = {
    val index = guard.ergoTree.constants.indexWhere(constant => constant.value match {
      case coll: sigma.Coll[_] if coll.tItem == Colls.fromArray(Array.emptyByteArray).tItem =>
        Arrays.equals(coll.asInstanceOf[sigma.Coll[Byte]].toArray, pins)
      case _ => false
    })
    require(index >= 0, "Grouped guard needs one segregated pin table")
    index
  }

  private def compile(network: NetworkType, scriptName: String, constants: Constants): Contract =
    Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(scriptName), Seq.empty[Mutator])
}
