package lithosdex.v2

import lfsm.{LFSMHelpers, ScriptGenerator}
import lfsm.contracts.CollateralContract
import lithosdex.LDHelpers
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, Mutator}

import java.util.concurrent.ConcurrentHashMap

/**
 * Compiled LithosDex V2 contracts for the settlement design: one exact guard for every full-range
 * pool and one for every CL position, the per-pool vault and provision scripts, the position mint,
 * the settlement singleton, the rollup fee box and the order.
 *
 * A pool's pair and identities live in its registers, so the pool ops and guards are the same for
 * every pair and the singleton's venue type list can name them by proposition hash. Compiling is
 * slow, so [[LD2Scripts.apply]] keeps one compiled set per network and [[Protocol]].
 */
object LD2Scripts {

  /** Operations in every pool guard's pin table, in op order. */
  final val OpPublicSwap: Byte = 0
  final val OpSettle: Byte     = 1
  final val OpAdmin: Byte      = 2
  final val OpRefresh: Byte    = 3

  /**
   * Protocol identities compiled into the pool, singleton, fee box and order scripts.
   *
   * @param settlementNft   NFT of the settlement singleton every pool pins
   * @param emissionNft     NFT of the emission box, whose R5 lists the live lenders
   * @param configNft       NFT of the emission config, whose R7 is the Holding script hash
   * @param collateralToken token carried by the current height's genesis beacon
   * @param gate            emission gate contract guarding the beacon
   * @param voteToken       emission config vote token (five exist)
   * @param litId           LIT token ID
   */
  final case class Protocol(settlementNft: ErgoId,
                            emissionNft: ErgoId,
                            configNft: ErgoId,
                            collateralToken: ErgoId,
                            gate: Contract,
                            voteToken: ErgoId,
                            litId: ErgoId)

  object Protocol {
    /** The network's emission identities with a given settlement NFT, which exists only once minted. */
    def forNetwork(network: NetworkType, settlementNft: ErgoId): Protocol =
      Protocol(
        settlementNft = settlementNft,
        emissionNft = LFSMHelpers.getEmissionNft(network),
        configNft = LFSMHelpers.getEmConfigNft(network),
        collateralToken = LFSMHelpers.getCollatToken(network),
        gate = CollateralContract.mkEmissionGateContract(network),
        voteToken = LFSMHelpers.getVoteToken(network),
        litId = LFSMHelpers.getLitId(network)
      )
  }

  /** A pool kind's guard and the four ops it pins. `admin` is liquidity on full-range pools. */
  final case class PoolOps(guard: Contract,
                           publicSwap: Contract,
                           settle: Contract,
                           admin: Contract,
                           refresh: Contract) {
    def logic(op: Byte): Contract = op match {
      case OpPublicSwap => publicSwap
      case OpSettle     => settle
      case OpAdmin      => admin
      case OpRefresh    => refresh
      case other        => throw new IllegalArgumentException(s"Unknown pool op $other")
    }
  }

  /** Scripts compiled for one full-range pool's identities: its vault and its provision boxes. */
  final case class FullRangeScripts(vault: Contract, provisionLogic: Contract, provisionGuard: Contract)

  /** Identities a full-range pool's vault and provisions are compiled for. `tokenX` is None for ERG. */
  final case class FullRangeIds(poolNft: ErgoId,
                                vaultNft: ErgoId,
                                provisionToken: ErgoId,
                                tokenX: Option[ErgoId],
                                tokenY: ErgoId) {
    require(
      Set(Some(poolNft), Some(vaultNft), Some(provisionToken), tokenX, Some(tokenY)).flatten.size == (if (tokenX.isDefined) 5 else 4),
      "Full-range pool identities must be distinct"
    )
  }

  /** Every script of one protocol deployment, compiled lazily and kept for the process lifetime. */
  final class Compiled private[LD2Scripts](val network: NetworkType, val protocol: Protocol) {

    private def bytes(id: ErgoId) = Colls.fromArray(id.getBytes)
    private def hash(contract: Contract) = Colls.fromArray(contract.hashedPropBytes)

    private def swapOp(cl: Boolean, settle: Boolean): Contract =
      compile("LD2_PoolSwap", ConstantsBuilder.create()
        .item("CONST_CL", cl)
        .item("CONST_SETTLE", settle)
        .item("CONST_EMISSION_NFT", bytes(protocol.emissionNft))
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .build())

    private def refreshOp(cl: Boolean): Contract =
      compile("LD2_PoolRefresh", ConstantsBuilder.create()
        .item("CONST_CL", cl)
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .build())

    private def minRentOnly(name: String): Contract =
      compile(name, ConstantsBuilder.create().item("CONST_MIN_RENT", LDHelpers.MIN_RENT).build())

    private def guarded(publicSwap: Contract, settle: Contract, admin: Contract, refresh: Contract): PoolOps = {
      val pins = Seq(publicSwap, settle, admin, refresh).flatMap(_.hashedValueBytes).toArray
      val guard = compile("LD2_PoolGuard", ConstantsBuilder.create().item("CONST_GUARD_PINS", Colls.fromArray(pins)).build())
      PoolOps(guard, publicSwap, settle, admin, refresh)
    }

    /** The one guard and op set every full-range pool runs, whatever its pair. */
    lazy val fullRange: PoolOps =
      guarded(swapOp(cl = false, settle = false), swapOp(cl = false, settle = true),
        minRentOnly("LD2_FRLiquidity"), refreshOp(cl = false))

    /** The one guard and op set every CL position runs, whatever its pair. */
    lazy val cl: PoolOps =
      guarded(swapOp(cl = true, settle = false), swapOp(cl = true, settle = true),
        minRentOnly("LD2_CLAdmin"), refreshOp(cl = true))

    /** Mint request that issues a position under the CL guard. */
    lazy val positionMint: Contract =
      compile("LD2_PositionMint", ConstantsBuilder.create()
        .item("CONST_GUARD_HASH", hash(cl.guard))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .build())

    /** Settlement singleton guard; its batch logic is supplied by hash in R7. */
    lazy val settlement: Contract =
      compile("LD2_Settlement", ConstantsBuilder.create()
        .item("CONST_EMISSION_NFT", bytes(protocol.emissionNft))
        .item("CONST_CONFIG_NFT", bytes(protocol.configNft))
        .item("CONST_COLLAT_TOKEN", bytes(protocol.collateralToken))
        .item("CONST_GATE_HASH", hash(protocol.gate))
        .item("CONST_VOTE_TOKEN", bytes(protocol.voteToken))
        .build())

    /** Rollup fee box: ERG settles into the Holding; tokens leave only beside the singleton. */
    lazy val rollupFeeBox: Contract =
      compile("LD2_RollupFeeBox", ConstantsBuilder.create()
        .item("CONST_CONFIG_NFT", bytes(protocol.configNft))
        .item("CONST_COLLAT_TOKEN", bytes(protocol.collateralToken))
        .item("CONST_GATE_HASH", hash(protocol.gate))
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .build())

    /** The swap order for every pair. */
    lazy val order: Contract =
      compile("LD2_Order", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_EMISSION_NFT", bytes(protocol.emissionNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .build())

    /** The first settlement logic: initialization and one-pair batches. Its value-bytes hash is the singleton's R7. */
    lazy val settlementLogic: Contract =
      compile("LD2_SettlementLogic", ConstantsBuilder.create()
        .item("CONST_ERG_ID", Colls.fromArray(Array.fill[Byte](32)(0)))
        .item("CONST_ORDER_HASH", hash(order))
        .item("CONST_FEE_BOX_HASH", hash(rollupFeeBox))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .build())

    /** Proposition hashes of the V2 pool kinds, for the singleton's venue type list. */
    def poolTypes: Vector[Array[Byte]] = Vector(fullRange.guard.hashedPropBytes, cl.guard.hashedPropBytes)

    private val fullRangeCache = new ConcurrentHashMap[FullRangeIds, FullRangeScripts]()

    /** Vault, provision logic and provision guard for one full-range pool. */
    def fullRangePool(ids: FullRangeIds): FullRangeScripts =
      fullRangeCache.computeIfAbsent(ids, key => {
        val tokenX = key.tokenX.fold(Array.emptyByteArray)(_.getBytes)
        val vault = compile("LD2_Vault", ConstantsBuilder.create()
          .item("CONST_VAULT_NFT", bytes(key.vaultNft))
          .item("CONST_POOL_NFT", bytes(key.poolNft))
          .item("CONST_PROV_TOKEN", bytes(key.provisionToken))
          .item("CONST_TOKEN_X", Colls.fromArray(tokenX))
          .item("CONST_TOKEN_Y", bytes(key.tokenY))
          .build())
        val provisionLogic = compile("LD2_ProvisionLogic", ConstantsBuilder.create()
          .item("CONST_PROV_TOKEN", bytes(key.provisionToken))
          .item("CONST_VAULT_NFT", bytes(key.vaultNft))
          .item("CONST_POOL_NFT", bytes(key.poolNft))
          .build())
        val provisionGuard = compile("LD_Provision_Guard", ConstantsBuilder.create()
          .item("CONST_PROVISION_LOGIC_HASH", Colls.fromArray(provisionLogic.hashedValueBytes))
          .build())
        FullRangeScripts(vault, provisionLogic, provisionGuard)
      })

    private def compile(scriptName: String, constants: Constants): Contract =
      Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(scriptName), Seq.empty[Mutator])
  }

  private val compiledSets = new ConcurrentHashMap[(NetworkType, Protocol), Compiled]()

  /** The compiled set for this network and protocol, shared across callers. */
  def apply(network: NetworkType, protocol: Protocol): Compiled =
    compiledSets.computeIfAbsent((network, protocol), key => new Compiled(key._1, key._2))
}
