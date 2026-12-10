package lithosdex.v2

import lfsm.{LFSMHelpers, ScriptGenerator}
import lfsm.contracts.CollateralContract
import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit.{Constants, ConstantsBuilder, NetworkType}
import org.ergoplatform.sdk.ErgoId
import scorex.crypto.hash.Blake2b256
import sigma.ast.{ByteArrayConstant, Constant, ErgoTree, SByte, SCollection, SType}
import sigma.serialization.ErgoTreeSerializer
import sigma.{Colls, VersionContext}
import work.lithos.mutations.{Contract, Mutator}

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentHashMap

/**
 * Compiled LithosDex V2 contracts for the settlement design: one exact guard for every full-range
 * pool and one for every CL position, the per-pool vault and provision scripts, the position mint,
 * the settlement singleton, the rollup fee box, the fee auction, the order, the stream order,
 * the chained order and its surplus box, and the producer's LD2_BuyLit box.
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
   * MewFinance's token/token pool tree, as every live Mew pool carries it: tokens [pool NFT, LP minted
   * at Long.MaxValue, X, Y], R4 an Int fee over 10,000, the successor at OUTPUTS(CTX(0)). It holds no
   * per-pool constants and no network bytes, so one tree serves every pool on both networks. Listed
   * as venue kind 5.
   */
  final val MewT2TPoolTreeHex: String =
    "19fa0316040004020402040404040406040605feffffffffffffffff0105feffffffffffffffff0106022710040004080500" +
    "040004a09c0105000500050004a00b040004000402d81ad601b2a5e4e3000400d602e4c6a70404d603db63087201d604db63" +
    "08a7d605b27204730000d606b27203730100d607b27204730200d608b27203730300d609b27204730400d60ab27203730500" +
    "d60bb27204730600d60c9973078c720702d60d999973088c720602720cd60e8c720902d60f998c720802720ed6108c720b02" +
    "d6117e721006d6127e720f06d613998c720a027210d6147e721306d6157e720e06d6167309d6177e720d06d6187e720c06d6" +
    "199c72127218d61a9c72147218d1edededededededededed93c27201c2a793e4c672010404720293b27203730a007205938c" +
    "7206018c720701938c7208018c720901938c720a018c720b0193b17203730b9593720d730ceded917202730d907202730ed8" +
    "01d61b7e7202069591720f730f929c9c72117212721b9cf072149a9c721572169c7212721b929c9c72157214721b9cf07212" +
    "9a9c721172169c7214721b95ed91720f73109172137311907217a19d721972159d721a7211ed9272199c7217721592721a9c" +
    "7217721192c17201c1a7928cc772010199a3731293b1b5a4d9011b63d801d61ddb6308721bed91b1721d7313938cb2721d73" +
    "1400018c7205017315"

  /** The Mew token/token pool contract, from [[MewT2TPoolTreeHex]]. */
  lazy val mewT2TPool: Contract = Contract(ErgoTree.fromHex(MewT2TPoolTreeHex))

  /** Settlement ops, by the guard's CTX(63) and their slot in the singleton's R7. */
  final val SubOpInit: Byte  = 0
  final val SubOpPlain: Byte = 1
  final val SubOpChain: Byte = 2

  /** The section names LD2_SettlementLogic gives each settlement op, in sub-op order. */
  final val SubOpNames: Vector[String] = Vector("init", "plain", "chain")

  private final val OpsDirective = "//#ops"

  /**
   * One settlement op's source: the lines of LD2_SettlementLogic in force for `op`. A line starting
   * `//#ops` names the ops that compile the lines after it, up to the next such line. Directive lines
   * and other ops' lines are blanked, so compiler line numbers match the file.
   */
  def opSource(source: String, op: String): String = {
    require(SubOpNames.contains(op), s"Unknown settlement op $op")
    var active = SubOpNames.toSet
    source.split("\n", -1).map { line =>
      val trimmed = line.trim
      if (trimmed.startsWith(OpsDirective)) {
        val named = trimmed.stripPrefix(OpsDirective).trim.split("\\s+").filter(_.nonEmpty).toSet
        require(named.nonEmpty && named.subsetOf(SubOpNames.toSet), s"Bad settlement op section: $trimmed")
        active = named
        ""
      } else if (active(op)) line
      else ""
    }.mkString("\n")
  }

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

  /** Identity slots of a full-range pool's per-pool scripts, as the creation logic numbers them. */
  final val SlotVaultNft  = 0
  final val SlotPoolNft   = 1
  final val SlotProvToken = 2
  final val SlotTokenX    = 3
  final val SlotTokenY    = 4

  /** Identities no real token takes, compiled into the per-pool templates and replaced per pool. */
  object Sentinels {
    val vaultNft: ErgoId       = ErgoId.create("e1" * 32)
    val poolNft: ErgoId        = ErgoId.create("e2" * 32)
    val provisionToken: ErgoId = ErgoId.create("e3" * 32)
    val tokenX: ErgoId         = ErgoId.create("e4" * 32)
    val tokenY: ErgoId         = ErgoId.create("e5" * 32)
    val logicHash: ErgoId      = ErgoId.create("e6" * 32)

    def bySlot: Seq[(Int, Array[Byte])] = Seq(SlotVaultNft -> vaultNft.getBytes, SlotPoolNft -> poolNft.getBytes,
      SlotProvToken -> provisionToken.getBytes, SlotTokenX -> tokenX.getBytes, SlotTokenY -> tokenY.getBytes)
  }

  /** A tree compiled with sentinels: the constant positions holding one, and its slot at each. */
  final case class Template(template: Contract, positions: Seq[Int], slots: Seq[Int])

  object Template {
    def of(compiled: Contract, sentinels: Seq[(Int, Array[Byte])]): Template = {
      val found = compiled.ergoTree.constants.zipWithIndex.flatMap { case (constant, position) =>
        if (constant.tpe != SCollection(SByte)) None
        else {
          val held = constant.value.asInstanceOf[sigma.Coll[Byte]].toArray
          sentinels.find(s => java.util.Arrays.equals(s._2, held)).map(s => position -> s._1)
        }
      }
      require(found.map(_._2).distinct.size == sentinels.size,
        s"Template lacks a sentinel: found slots ${found.map(_._2).distinct.sorted}")
      Template(compiled, found.map(_._1), found.map(_._2))
    }
  }

  /** Value bytes cut at each sentinel: `pieces(i)` is followed by slot `slots(i)`, the last piece by nothing. */
  final case class Splice(pieces: Seq[Array[Byte]], slots: Seq[Int]) {
    def splice(values: Int => Array[Byte]): Array[Byte] =
      pieces.zipWithIndex.flatMap { case (piece, i) => piece ++ slots.lift(i).map(values).getOrElse(Array.emptyByteArray) }.toArray
  }

  object Splice {
    def of(bytes: Array[Byte], sentinels: Seq[(Int, Array[Byte])]): Splice = {
      val pieces = Seq.newBuilder[Array[Byte]]
      val slots = Seq.newBuilder[Int]
      var from = 0
      var at = 0
      while (at <= bytes.length - 32) {
        sentinels.find(s => java.util.Arrays.equals(java.util.Arrays.copyOfRange(bytes, at, at + 32), s._2)) match {
          case Some((slot, _)) =>
            pieces += java.util.Arrays.copyOfRange(bytes, from, at)
            slots += slot
            at += 32
            from = at
          case None => at += 1
        }
      }
      pieces += java.util.Arrays.copyOfRange(bytes, from, bytes.length)
      val made = Splice(pieces.result(), slots.result())
      require(made.slots.nonEmpty, "No sentinel found in the value bytes")
      made
    }
  }

  /** Substitute byte-array constants into a segregated tree, as the contract's substConstants does. */
  def substitute(treeBytes: Array[Byte], positions: Seq[Int], values: Seq[Array[Byte]]): Array[Byte] =
    VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
      ErgoTreeSerializer.DefaultSerializer.substituteConstants(treeBytes, positions.toArray,
        values.map(v => ByteArrayConstant(v).asInstanceOf[Constant[SType]]).toArray)._1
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

    /** Full-range liquidity op; the provision supply tells it when a redeem takes the last provision. */
    private def fullRangeLiquidity: Contract =
      compile("LD2_FRLiquidity", ConstantsBuilder.create()
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .item("CONST_PROV_SUPPLY", LDHelpers.PROV_TOKEN_SUPPLY)
        .build())

    private def guarded(publicSwap: Contract, settle: Contract, admin: Contract, refresh: Contract): PoolOps = {
      val pins = Seq(publicSwap, settle, admin, refresh).flatMap(_.hashedValueBytes).toArray
      val guard = compile("LD2_PoolGuard", ConstantsBuilder.create().item("CONST_GUARD_PINS", Colls.fromArray(pins)).build())
      PoolOps(guard, publicSwap, settle, admin, refresh)
    }

    /** The one guard and op set every full-range pool runs, whatever its pair. */
    lazy val fullRange: PoolOps =
      guarded(swapOp(cl = false, settle = false), swapOp(cl = false, settle = true),
        fullRangeLiquidity, refreshOp(cl = false))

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

    /** Rollup fee box: ERG-only, settling into the current Lithos block's Holding. */
    lazy val rollupFeeBox: Contract =
      compile("LD2_RollupFeeBox", ConstantsBuilder.create()
        .item("CONST_CONFIG_NFT", bytes(protocol.configNft))
        .item("CONST_COLLAT_TOKEN", bytes(protocol.collateralToken))
        .item("CONST_GATE_HASH", hash(protocol.gate))
        .build())

    /** Dutch auction for one token the rollup was paid, buying into an ERG-only fee box. */
    lazy val feeAuction: Contract =
      compile("LD2_FeeAuction", ConstantsBuilder.create()
        .item("CONST_FEE_BOX_HASH", hash(rollupFeeBox))
        .build())

    /** The swap order for every pair. */
    lazy val order: Contract =
      compile("LD2_Order", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_EMISSION_NFT", bytes(protocol.emissionNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .build())

    /** The streamed TWAP order for every pair: equal chunks, one per settlement fill. */
    lazy val streamOrder: Contract =
      compile("LD2_StreamOrder", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .build())

    /** The chained order for every path: 2 to 4 hops, one per settlement batch of the hop's pair. */
    lazy val chainOrder: Contract =
      compile("LD2_ChainOrder", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .item("CONST_FEE_BOX_HASH", hash(rollupFeeBox))
        .item("CONST_EXIT_FEE", LD2Settlement.ChainExitFeeErg)
        .build())

    /** What a chain's last hop still owes pools and the rollup, released in later batches. */
    lazy val chainSurplus: Contract =
      compile("LD2_ChainSurplus", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .build())

    /** A producer's ERG share of execution fees, spent buying LIT in an ERG/LIT settlement batch. */
    lazy val buyLit: Contract =
      compile("LD2_BuyLit", ConstantsBuilder.create()
        .item("CONST_SETTLEMENT_NFT", bytes(protocol.settlementNft))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .build())

    /** The settlement ops in sub-op order: initialization, plain batch, chain batch. */
    lazy val settlementOps: Vector[Contract] = SubOpNames.map(settlementOp)

    def settlementInit: Contract  = settlementOps(SubOpInit)
    def settlementPlain: Contract = settlementOps(SubOpPlain)
    def settlementChain: Contract = settlementOps(SubOpChain)

    /** The singleton's R7 while no change is pending: each op's value-bytes hash, in sub-op order. */
    def settlementOpHashes: Array[Byte] = settlementOps.flatMap(_.hashedValueBytes).toArray

    private def settlementOp(op: String): Contract =
      Contract.fromErgoScript(network, settlementConstants,
        opSource(ScriptGenerator.mkLithosDexScript("LD2_SettlementLogic"), op), Seq.empty[Mutator])

    private def settlementConstants: Constants =
      ConstantsBuilder.create()
        .item("CONST_ERG_ID", Colls.fromArray(Array.fill[Byte](32)(0)))
        .item("CONST_ORDER_HASH", hash(order))
        .item("CONST_STREAM_HASH", hash(streamOrder))
        .item("CONST_CHAIN_HASH", hash(chainOrder))
        .item("CONST_SURPLUS_HASH", hash(chainSurplus))
        .item("CONST_FEE_BOX_HASH", hash(rollupFeeBox))
        .item("CONST_AUCTION_HASH", hash(feeAuction))
        .item("CONST_BUYLIT_HASH", hash(buyLit))
        .item("CONST_LIT_ID", bytes(protocol.litId))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .build()

    /** Proposition hashes of the V2 pool kinds, for the singleton's venue type list. */
    def poolTypes: Vector[Array[Byte]] = Vector(fullRange.guard.hashedPropBytes, cl.guard.hashedPropBytes)

    private final val MaxFullRangeCacheSize = 256

    private val fullRangeCache =
      new java.util.LinkedHashMap[FullRangeIds, FullRangeScripts](64, 0.75f, true) {
        override def removeEldestEntry(eldest: java.util.Map.Entry[FullRangeIds, FullRangeScripts]): Boolean =
          size() > MaxFullRangeCacheSize
      }

    /** Current number of compiled per-pool full-range script sets held in the bounded LRU cache. */
    def cachedFullRangePoolCount: Int = fullRangeCache.synchronized(fullRangeCache.size())

    /**
     * Vault, provision logic and provision guard for one full-range pool, built the way the creation
     * logic checks them: the vault and guard by substitution into their sentinel templates, the
     * guard pinning the hash of the provision logic's value bytes spliced with these identities.
     */
    def fullRangePool(ids: FullRangeIds): FullRangeScripts = {
      val cached = fullRangeCache.synchronized(fullRangeCache.get(ids))
      if (cached != null) cached
      else {
        val built = buildFullRangePool(ids)
        fullRangeCache.synchronized {
          val existing = fullRangeCache.get(ids)
          if (existing != null) existing
          else {
            fullRangeCache.put(ids, built)
            built
          }
        }
      }
    }

    private def buildFullRangePool(key: FullRangeIds): FullRangeScripts = {
      val slots = slotValues(key)
      val vault = Contract(ErgoTree.fromBytes(substitute(vaultTemplate.template.propBytes,
        vaultTemplate.positions, vaultTemplate.slots.map(slots))))
      val logicBytes = provisionLogicSplice.splice(slots)
      val provisionLogic = compile("LD2_ProvisionLogic", ConstantsBuilder.create()
        .item("CONST_PROV_TOKEN", bytes(key.provisionToken))
        .item("CONST_VAULT_NFT", bytes(key.vaultNft))
        .item("CONST_POOL_NFT", bytes(key.poolNft))
        .build())
      require(java.util.Arrays.equals(provisionLogic.valueBytes, logicBytes),
        "LD2_ProvisionLogic compiled for this pool differs from its spliced template")
      val provisionGuard = Contract(ErgoTree.fromBytes(substitute(guardTemplate.template.propBytes,
        guardTemplate.positions, Seq(Blake2b256.hash(logicBytes)))))
      FullRangeScripts(vault, provisionLogic, provisionGuard)
    }

    /** The identities a full-range pool's scripts take, by creation-logic slot. */
    private def slotValues(ids: FullRangeIds): Int => Array[Byte] = {
      case SlotVaultNft  => ids.vaultNft.getBytes
      case SlotPoolNft   => ids.poolNft.getBytes
      case SlotProvToken => ids.provisionToken.getBytes
      case SlotTokenX    => ids.tokenX.fold(Array.emptyByteArray)(_.getBytes)
      case SlotTokenY    => ids.tokenY.getBytes
      case other         => throw new IllegalArgumentException(s"Unknown identity slot $other")
    }

    /** LD2_Vault with sentinel identities, its identity constants and the slot each takes. */
    lazy val vaultTemplate: Template = {
      val compiled = compile("LD2_Vault", ConstantsBuilder.create()
        .item("CONST_VAULT_NFT", bytes(Sentinels.vaultNft))
        .item("CONST_POOL_NFT", bytes(Sentinels.poolNft))
        .item("CONST_PROV_TOKEN", bytes(Sentinels.provisionToken))
        .item("CONST_TOKEN_X", bytes(Sentinels.tokenX))
        .item("CONST_TOKEN_Y", bytes(Sentinels.tokenY))
        .build())
      Template.of(compiled, Sentinels.bySlot)
    }

    /** LD_Provision_Guard pinning a sentinel logic hash, and that constant's position. */
    lazy val guardTemplate: Template = {
      val compiled = compile("LD_Provision_Guard", ConstantsBuilder.create()
        .item("CONST_PROVISION_LOGIC_HASH", bytes(Sentinels.logicHash))
        .build())
      Template.of(compiled, Seq(0 -> Sentinels.logicHash.getBytes))
    }

    /** LD2_ProvisionLogic's value bytes cut at each sentinel identity. */
    lazy val provisionLogicSplice: Splice = {
      val compiled = compile("LD2_ProvisionLogic", ConstantsBuilder.create()
        .item("CONST_PROV_TOKEN", bytes(Sentinels.provisionToken))
        .item("CONST_VAULT_NFT", bytes(Sentinels.vaultNft))
        .item("CONST_POOL_NFT", bytes(Sentinels.poolNft))
        .build())
      Splice.of(compiled.valueBytes, Sentinels.bySlot)
    }

    /** The staged logic that creates every full-range pool, with the per-pool templates inline. */
    lazy val fullRangeCreateLogic: Contract =
      compile("LD2_FullRangeCreateLogic", ConstantsBuilder.create()
        .item("CONST_FR_GUARD_HASH", hash(fullRange.guard))
        .item("CONST_VAULT_TEMPLATE", Colls.fromArray(vaultTemplate.template.propBytes))
        .item("CONST_VAULT_POSITIONS", Colls.fromArray(vaultTemplate.positions.toArray))
        .item("CONST_VAULT_SLOTS", Colls.fromArray(vaultTemplate.slots.toArray))
        .item("CONST_LOGIC_PIECES", Colls.fromArray(provisionLogicSplice.pieces.map(p => Colls.fromArray(p)).toArray))
        .item("CONST_LOGIC_SLOTS", Colls.fromArray(provisionLogicSplice.slots.toArray))
        .item("CONST_GUARD_TEMPLATE", Colls.fromArray(guardTemplate.template.propBytes))
        .item("CONST_GUARD_POSITION", guardTemplate.positions.head)
        .item("CONST_TOKEN_NAMES", Colls.fromArray(LD2Genesis.CreationNames.map(n => Colls.fromArray(n.getBytes(UTF_8))).toArray))
        .item("CONST_MIN_RENT", LDHelpers.MIN_RENT)
        .item("CONST_VAULT_MIN", LDHelpers.VAULT_MIN)
        .item("CONST_PROVISION_MIN", LDHelpers.PROVISION_MIN)
        .item("CONST_NFT_BOX_VALUE", LDGenesisBuilder.NFT_BOX_VALUE)
        .item("CONST_LOCKED_LP", LDHelpers.LOCKED_LP)
        .item("CONST_GENESIS_SUPPLY", LDHelpers.GENESIS_SUPPLY)
        .item("CONST_MIN_SUPPLY", LDHelpers.MIN_SUPPLY)
        .item("CONST_PROV_SUPPLY", LDHelpers.PROV_TOKEN_SUPPLY)
        .item("CONST_STAGE_FEE", LD2Genesis.CreationStageFee)
        .build())

    /** The script on a full-range creation request and its stage boxes. */
    lazy val fullRangeCreate: Contract =
      compile("LD2_FullRangeCreate", ConstantsBuilder.create()
        .item("CONST_CREATE_LOGIC_HASH", Colls.fromArray(fullRangeCreateLogic.hashedValueBytes))
        .build())

    private def compile(scriptName: String, constants: Constants): Contract =
      Contract.fromErgoScript(network, constants, ScriptGenerator.mkLithosDexScript(scriptName), Seq.empty[Mutator])
  }

  private val compiledSets = new ConcurrentHashMap[(NetworkType, Protocol), Compiled]()

  /** The compiled set for this network and protocol, shared across callers. */
  def apply(network: NetworkType, protocol: Protocol): Compiled =
    compiledSets.computeIfAbsent((network, protocol), key => new Compiled(key._1, key._2))
}
