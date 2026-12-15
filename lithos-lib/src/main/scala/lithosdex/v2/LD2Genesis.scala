package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoType, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.sdk.ErgoId
import sigma.ast.ErgoTree
import sigma.data.{CSigmaProp, SigmaBoolean}
import sigma.serialization.ErgoTreeSerializer
import sigma.{Coll, Colls, SigmaProp}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8

/**
 * Unsigned genesis and mint transaction builders for LithosDex V2 full-range pools, CL positions,
 * and the settlement singleton under [[LD2Scripts]].
 *
 * All reserve and rent amounts are in raw units. Works for both ERG/token (`tokenX = None`) and
 * token/token (`tokenX = Some(id)`) pairs.
 */
object LD2Genesis {

  /**
   * Default 4-field launch hub policy:
   *   `[publicFeeNum = 9900 (1.00%), protectedFeeNum = 9955 (0.45%),
   *     publicPaidOutBps = 20 (0.20%), protectedPaidOutBps = 15 (0.15%)]`.
   */
  val DefaultFullRangePolicy: Vector[Long] = Vector(9900L, 9955L, 20L, 15L)

  /**
   * Default 5-field Balanced CL policy:
   *   `[publicFeeNum = 9700 (3.00%), protectedFeeNum = 9970 (0.30%),
   *     paidOutBps = 15 (0.15%), minRentReserve = MIN_RENT, compoundShareBps = 0]`.
   *
   * A position's virtual offsets stay fixed, so compounding slowly widens its range, and its owner
   * cannot change the share after the mint. Income beyond the swap fee is therefore paid out unless
   * the owner asks for compounding.
   */
  val DefaultClPolicy: Vector[Long] = Vector(9700L, 9970L, 15L, LDHelpers.MIN_RENT, 0L)

  /** UI preset metadata for concentrated-liquidity positions. Every preset caps protected fee <= 100 bp. */
  final case class ClPreset(id: String,
                            name: String,
                            publicFeeBps: Long,
                            protectedFeeBps: Long,
                            paidOutBps: Long,
                            compoundShareBps: Long,
                            offsetRange: String,
                            isDefault: Boolean,
                            guidance: String) {
    def policy: Vector[Long] =
      Vector(10000L - publicFeeBps, 10000L - protectedFeeBps, paidOutBps, LDHelpers.MIN_RENT, compoundShareBps)
  }

  /** UI preset metadata for full-range pools. */
  final case class FullRangePreset(id: String,
                                   name: String,
                                   publicFeeBps: Long,
                                   protectedFeeBps: Long,
                                   publicPaidOutBps: Long,
                                   protectedPaidOutBps: Long,
                                   isDefault: Boolean,
                                   guidance: String) {
    def policy: Vector[Long] =
      Vector(10000L - publicFeeBps, 10000L - protectedFeeBps, publicPaidOutBps, protectedPaidOutBps)
  }

  val ClPresets: Vector[ClPreset] = Vector(
    ClPreset("stable", "Stable / Pegged", 100L, 50L, 15L, 0L, "6x-10x", isDefault = false,
      "Low-volatility or correlated pairs"),
    ClPreset("balanced", "Balanced", 300L, 30L, 15L, 0L, "4x-8x", isDefault = true,
      "Default CL preset: resilient across moderate volatility and slot-zero routing"),
    ClPreset("volatile", "Volatile", 500L, 50L, 20L, 0L, "2x-4x", isDefault = false,
      "Higher-volatility token pairs needing wider range and stronger public protection"),
    ClPreset("trending", "Wide / Trending", 300L, 50L, 20L, 0L, "1x-2x", isDefault = false,
      "Directional pairs; prefer a full-range pool when sustained trend dominates")
  )

  val FullRangePresets: Vector[FullRangePreset] = Vector(
    FullRangePreset("hub", "Hub / Standard", 100L, 45L, 20L, 15L, isDefault = true,
      "Default launch hub and general full-range pool policy"),
    FullRangePreset("stable", "Stable", 60L, 25L, 15L, 10L, isDefault = false,
      "Tight-spread stable or correlated pairs"),
    FullRangePreset("volatile", "Volatile", 150L, 45L, 30L, 15L, isDefault = false,
      "Higher-volatility pairs needing a wider public spread")
  )

  /** How far a V2 LIT/X pool's public fee sits above its protected fee by default, in bps. */
  val DefaultPublicFeeGapBps: Long = 55L

  /**
   * A full-range policy with the public fee `publicGapBps` above `protectedFeeNum`. Outside Lithos
   * blocks one transaction can route across the hub, V2 LIT/X pools and an ErgoDEX pool and pay
   * nothing to LPs or the rollup, so every V2 pool charges more there. The defaults give the hub's
   * policy: 0.45% protected, 1% public.
   */
  def fullRangePolicy(protectedFeeNum: Long = 9955L,
                      publicGapBps: Long = DefaultPublicFeeGapBps,
                      publicPaidOutBps: Long = 20L,
                      protectedPaidOutBps: Long = 15L): Vector[Long] = {
    require(publicGapBps > 0L && protectedFeeNum - publicGapBps >= 1L && protectedFeeNum <= 10000L,
      "The public fee must sit above the protected fee and below 100%")
    Vector(protectedFeeNum - publicGapBps, protectedFeeNum, publicPaidOutBps, protectedPaidOutBps)
  }

  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue)

  /** Starting pair, reserves, rent buffer, and 4-element R4 policy for a new V2 full-range pool. */
  final case class FullRangeSeed(tokenX: Option[ErgoId],
                                 tokenY: ErgoId,
                                 realX: Long,
                                 realY: Long,
                                 rentBuffer: Long,
                                 policy: Seq[Long] = DefaultFullRangePolicy)

  /** Starting pair, reserves, virtual offsets, rent buffer, and 5-element R4 policy for a new CL position. */
  final case class CLSeed(tokenX: Option[ErgoId],
                          tokenY: ErgoId,
                          reserves: LD2SwapMath.Reserves,
                          rentBuffer: Long,
                          policy: Seq[Long])

  /** Decoded terms recovered from a funded `LD2_PositionMint` request box. */
  final case class CLTerms(seed: CLSeed,
                           owner: Contract,
                           name: String,
                           description: String)

  // ── Full-range pool genesis ────────────────────────────────────────────────────────────────────

  /**
   * Build the unsigned genesis transaction for a V2 full-range pool (ERG/token or token/token).
   *
   * `poolNft` occupies input 0 so its box ID mints the full `PROV_TOKEN_SUPPLY` of provision tokens
   * directly into the pool (less 1 unit handed to the creator's genesis provision).
   */
  def fullRange(ctx: BlockchainContext,
                scripts: LD2Scripts.Compiled,
                poolNft: InputUTXO,
                vaultNft: InputUTXO,
                ownerNft: InputUTXO,
                funding: Seq[InputUTXO],
                owner: Contract,
                seed: FullRangeSeed,
                change: Address): (UnsignedTransaction, LD2Scripts.FullRangeIds, LD2Scripts.FullRangeScripts) = {
    require(
      seed.realX > 0L && seed.realY > 0L && seed.rentBuffer >= LDHelpers.MIN_RENT,
      "Invalid full-range reserves or rent buffer"
    )
    require(
      seed.policy.size == 4 &&
      inRange(seed.policy(0), 1L, 10000L) &&
      inRange(seed.policy(1), seed.policy(0), 10000L) &&
      inRange(seed.policy(2), 0L, 10000L - seed.policy(0)) &&
      inRange(seed.policy(3), 0L, 10000L - seed.policy(1)),
      "Invalid full-range fee policy"
    )

    val ownerNftId = singletonNftId(ownerNft)
    val ids = LD2Scripts.FullRangeIds(
      poolNft = singletonNftId(poolNft),
      vaultNft = singletonNftId(vaultNft),
      provisionToken = poolNft.id,
      tokenX = seed.tokenX,
      tokenY = seed.tokenY
    )
    require(
      !Set(Some(ids.poolNft), Some(ids.vaultNft), Some(ids.provisionToken), ids.tokenX, Some(ids.tokenY)).flatten.contains(ownerNftId),
      "Owner NFT must be distinct"
    )

    val poolScripts = scripts.fullRangePool(ids)
    val xBytes      = seed.tokenX.fold(Array.emptyByteArray)(_.getBytes)
    val poolValue   = if (seed.tokenX.isEmpty) Math.addExact(seed.realX, seed.rentBuffer) else seed.rentBuffer
    val xToken      = seed.tokenX.map(Token(_, seed.realX)).toSeq

    // Output 0: V2 full-range pool box (R4 policy, R5 (0, 0), R6 [0, 0, rent], R7 identity, R8 lockedLp).
    val poolBox = UTXO(
      contract = scripts.fullRange.guard,
      value = poolValue,
      tokens = Seq(Token(ids.poolNft, 1L)) ++ xToken ++ Seq(
        Token(ids.tokenY, seed.realY),
        Token(ids.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)
      ),
      registers = Seq(
        encodeLongColl(seed.policy),
        ErgoValue.pairOf(bigZeroValue, bigZeroValue),
        encodeLongColl(Seq(0L, 0L, seed.rentBuffer)),
        encodeByteColls(Seq(xBytes, ids.tokenY.getBytes, ids.vaultNft.getBytes,
          ids.provisionToken.getBytes, poolScripts.provisionGuard.hashedPropBytes)),
        ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)
      )
    )

    // Output 1: standing V2 vault initialized with zero accumulators and VAULT_MIN nanoERG.
    val vaultBox = UTXO(
      contract = poolScripts.vault,
      value = LDHelpers.VAULT_MIN,
      tokens = Seq(Token(ids.vaultNft, 1L)),
      registers = Seq(bigZeroValue, bigZeroValue)
    )

    // Outputs 2 & 3: creator's genesis provision and its EIP-4 bearer owner NFT.
    val genesisProvisionBox = LDGenesisBuilder.genesisProvision(poolScripts.provisionGuard, ids.provisionToken, ownerNftId)
    val ownerBearerBox = LDGenesisBuilder.nftBox(
      owner,
      ownerNftId,
      "LithosDex V2 provision",
      "Owner unit for a LithosDex V2 full-range provision"
    )

    val unsignedTx = TxBuilder(ctx)
      .setInputs((Seq(poolNft, vaultNft, ownerNft) ++ funding): _*)
      .setOutputs(poolBox, vaultBox, genesisProvisionBox, ownerBearerBox)
      .buildTx(Parameters.MinFee, change)

    (unsignedTx, ids, poolScripts)
  }

  // ── Full-range creation through LD2_FullRangeCreate ────────────────────────────────────────────

  /** ERG each creation stage pays as its transaction fee, taken from the box. */
  val CreationStageFee: Long = Parameters.MinFee

  /**
   * Name and description of each token the creation mints, in mint order (pool NFT, vault NFT,
   * provision supply, owner NFT), then the decimals every one of them carries.
   */
  val CreationNames: Seq[String] = Seq(
    "LithosDex V2 pool", "Pool NFT of a LithosDex V2 full-range pool",
    "LithosDex V2 vault", "Vault NFT of a LithosDex V2 full-range pool",
    "LithosDex V2 provision token", "Provision token of a LithosDex V2 full-range pool",
    "LithosDex V2 provision", "Owner unit for a LithosDex V2 full-range provision",
    "0")

  /** ERG a creation request holds: the X reserve when X is ERG, the rent buffer, every later box and stage fee. */
  def creationValue(seed: FullRangeSeed): Long =
    Seq[Long](if (seed.tokenX.isEmpty) seed.realX else 0L, seed.rentBuffer, LDHelpers.VAULT_MIN, LDHelpers.PROVISION_MIN,
      LDGenesisBuilder.NFT_BOX_VALUE, 4L * CreationStageFee).reduce((a: Long, b: Long) => Math.addExact(a, b))

  /**
   * A full-range creation request: the starting reserves and the ERG of every later box, under
   * LD2_FullRangeCreate. Its box ID becomes the pool NFT's ID, and the owner NFT goes to `creator`.
   */
  def fullRangeRequest(scripts: LD2Scripts.Compiled, seed: FullRangeSeed, creator: Contract): UTXO = {
    require(seed.realX > 0L && seed.realY > 0L && seed.rentBuffer >= LDHelpers.MIN_RENT, "Invalid full-range reserves or rent buffer")
    require(LD2Settlement.canonical(LD2Settlement.canon(seed.tokenX), seed.tokenY.getBytes), "Pair must be in canonical order")
    require(
      seed.policy.size == 4 &&
      inRange(seed.policy(0), 9500L, 9990L) &&
      inRange(seed.policy(1), seed.policy(0), 10000L) &&
      inRange(seed.policy(2), 0L, 10000L - seed.policy(0)) &&
      inRange(seed.policy(3), 0L, 10000L - seed.policy(1)),
      "Full-range fees must sit within the CL bounds"
    )
    val reserves = seed.tokenX.map(Token(_, seed.realX)).toSeq :+ Token(seed.tokenY, seed.realY)
    UTXO(scripts.fullRangeCreate, creationValue(seed), reserves, Seq(
      encodeByteColl(Array.emptyByteArray), encodeByteColl(Array.emptyByteArray), encodeByteColl(Array.emptyByteArray),
      encodeLongColl(Seq(0L, seed.realX, seed.realY) ++ seed.policy),
      encodeByteColls(Seq(seed.tokenX.fold(Array.emptyByteArray)(_.getBytes), seed.tokenY.getBytes, creator.propBytes))))
  }

  /** A creation box spent with the creation logic, at input 0 of its stage's transaction. */
  def creationInput(scripts: LD2Scripts.Compiled, box: InputUTXO): InputUTXO =
    box.withCtxVar(64.toByte, encodeByteColl(scripts.fullRangeCreateLogic.valueBytes))

  /**
   * The outputs one stage creates from `box`, in order: the next stage box for stages 0 to 2; the
   * pool, its vault, the first provision and the owner NFT for stage 3. Its transaction fee is
   * [[CreationStageFee]], so the outputs and the fee spend the box exactly.
   */
  def creationOutputs(scripts: LD2Scripts.Compiled, box: InputUTXO): Seq[UTXO] = {
    val terms = box.parseCollReg[Long](3)
    val ids = box.registers(4).getValue.asInstanceOf[Coll[Coll[Byte]]].toArray.map(_.toArray)
    val stage = terms.head.toInt
    val tokenX = if (ids(0).isEmpty) None else Some(new ErgoId(ids(0)))
    val tokenY = new ErgoId(ids(1))
    val creator = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(ids(2)))
    stage match {
      case 0 | 1 | 2 =>
        val minted = Token(box.id, if (stage == 2) LDHelpers.PROV_TOKEN_SUPPLY else 1L)
        val held = box.tokens
        Seq(UTXO(scripts.fullRangeCreate, box.value - CreationStageFee,
          held.take(stage) ++ Seq(minted) ++ held.drop(stage),
          Seq(encodeByteColl(CreationNames(stage * 2).getBytes(UTF_8)), encodeByteColl(CreationNames(stage * 2 + 1).getBytes(UTF_8)),
            encodeByteColl(CreationNames(8).getBytes(UTF_8)), encodeLongColl((stage + 1L) +: terms.tail), box.registers(4))))
      case 3 =>
        val Seq(poolNft, vaultNft, provToken) = box.tokens.take(3).map(_.id)
        val ids = LD2Scripts.FullRangeIds(poolNft, vaultNft, provToken, tokenX, tokenY)
        val poolScripts = scripts.fullRangePool(ids)
        val realX = terms(1)
        val realY = terms(2)
        val poolValue = box.value - LDHelpers.VAULT_MIN - LDHelpers.PROVISION_MIN - LDGenesisBuilder.NFT_BOX_VALUE - CreationStageFee
        val rent = poolValue - (if (tokenX.isEmpty) realX else 0L)
        val pool = UTXO(scripts.fullRange.guard, poolValue,
          Seq(Token(poolNft, 1L)) ++ tokenX.map(Token(_, realX)).toSeq ++
            Seq(Token(tokenY, realY), Token(provToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)),
          Seq(encodeLongColl(terms.slice(3, 7)), ErgoValue.pairOf(bigZeroValue, bigZeroValue), encodeLongColl(Seq(0L, 0L, rent)),
            encodeByteColls(Seq(tokenX.fold(Array.emptyByteArray)(_.getBytes), tokenY.getBytes, vaultNft.getBytes,
              provToken.getBytes, poolScripts.provisionGuard.hashedPropBytes)),
            ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)))
        val vault = UTXO(poolScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(vaultNft, 1L)), Seq(bigZeroValue, bigZeroValue))
        val provision = LDGenesisBuilder.genesisProvision(poolScripts.provisionGuard, provToken, box.id)
        val owner = LDGenesisBuilder.nftBox(creator, box.id, CreationNames(6), CreationNames(7))
        Seq(pool, vault, provision, owner)
      case other => throw new IllegalArgumentException(s"Not a creation stage: $other")
    }
  }

  /** One stage's unsigned transaction: `box` alone, its outputs and the stage fee. */
  def creationStage(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, box: InputUTXO, change: Address): UnsignedTransaction =
    TxBuilder(ctx).setInputs(creationInput(scripts, box)).setOutputs(creationOutputs(scripts, box): _*)
      .buildTx(CreationStageFee, change)

  /**
   * All four stages after `request`, each spending the box the one before made, unsigned. The
   * default client builds and signs them all before it sends the request.
   */
  def fullRangeCreation(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, request: InputUTXO,
                        change: Address): Vector[UnsignedTransaction] =
    (0 until 4).foldLeft((Vector.empty[UnsignedTransaction], request)) { case ((built, box), _) =>
      val tx = creationStage(ctx, scripts, box, change)
      (built :+ tx, InputUTXO(tx.getOutputs.get(0).convertToInputWith(tx.getId, 0)))
    }._1

  // ── Concentrated-liquidity (CL) mint request & execution ───────────────────────────────────────

  /**
   * Construct a funded `LD2_PositionMint` request box carrying initial reserves and rent buffer.
   *
   * Execution fees and the owner bearer NFT box's minimum ERG value are funded separately when
   * [[clMint]] spends this box as input 0.
   */
  def clRequest(scripts: LD2Scripts.Compiled,
                seed: CLSeed,
                owner: Contract,
                refund: SigmaBoolean,
                name: String,
                description: String): UTXO = {
    val reserves = seed.reserves
    require(!seed.tokenX.contains(seed.tokenY), "CL pair tokens must be distinct")
    require(
      reserves.realX >= 0L && reserves.realY >= 0L && (reserves.realX > 0L || reserves.realY > 0L) &&
      reserves.virtualX > 0 && reserves.virtualY > 0 &&
      reserves.virtualX <= MaxClVirtualOffset && reserves.virtualY <= MaxClVirtualOffset,
      "Invalid CL reserves or offsets"
    )
    require(
      seed.policy.size == 5 &&
      inRange(seed.policy(0), 9500L, 9990L) &&
      inRange(seed.policy(1), seed.policy(0), 10000L) &&
      inRange(seed.policy(2), 0L, 10000L - seed.policy(1)) &&
      seed.policy(3) >= LDHelpers.MIN_RENT &&
      inRange(seed.policy(4), 0L, 10000L) &&
      seed.rentBuffer >= seed.policy(3),
      "Invalid CL fee policy or rent buffer"
    )

    val nameBytes        = name.getBytes(UTF_8)
    val descriptionBytes = description.getBytes(UTF_8)
    require(
      nameBytes.nonEmpty && nameBytes.length <= 64 && descriptionBytes.length <= 256,
      "Invalid position metadata length"
    )

    val xBytes = seed.tokenX.fold(Array.emptyByteArray)(_.getBytes)
    val value  = if (seed.tokenX.isEmpty) Math.addExact(reserves.realX, seed.rentBuffer) else seed.rentBuffer
    val tokens = seed.tokenX.filter(_ => reserves.realX > 0L).map(Token(_, reserves.realX)).toSeq ++
      (if (reserves.realY > 0L) Seq(Token(seed.tokenY, reserves.realY)) else Seq.empty)

    UTXO(
      contract = scripts.positionMint,
      value = value,
      tokens = tokens,
      registers = Seq(
        encodeLongColl(seed.policy),
        ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
        ErgoValue.of(seed.rentBuffer),
        ErgoValue.pairOf(encodeByteColl(owner.propBytes), ErgoValue.of(refund)),
        ErgoValue.pairOf(encodeByteColl(nameBytes), encodeByteColl(descriptionBytes)),
        encodeByteColls(Seq(xBytes, seed.tokenY.getBytes))
      )
    )
  }

  /**
   * Build the unsigned CL mint execution transaction (Op 0 on `LD2_PositionMint`).
   *
   * `request` occupies input 0 so `request.id` mints 3 units of the position identity token:
   * 1 unit to output 0 (owner EIP-4 bearer unit) and 2 units to output 1 (canonical CL position box).
   */
  def clMint(ctx: BlockchainContext,
             scripts: LD2Scripts.Compiled,
             request: InputUTXO,
             funding: Seq[InputUTXO],
             seed: CLSeed,
             owner: Contract,
             name: String,
             description: String,
             change: Address): UnsignedTransaction = {
    require(request.contract == scripts.positionMint, "Mint request must use the expected position mint contract")

    val reserves     = seed.reserves
    val ownerUnitBox = LDGenesisBuilder.nftBox(owner, request.id, name, description)
    val xBytes       = seed.tokenX.fold(Array.emptyByteArray)(_.getBytes)

    // Preserve the exact request token list after the two position units, as LD2_PositionMint checks.
    val positionBox = UTXO(
      contract = scripts.cl.guard,
      value = request.value,
      tokens = Token(request.id, 2L) +: request.tokens,
      registers = Seq(
        encodeLongColl(seed.policy),
        ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
        encodeLongColl(Seq(0L, 0L, seed.rentBuffer)),
        encodeByteColls(Seq(xBytes, seed.tokenY.getBytes))
      )
    )

    val mintInput = request.withCtxVar(0.toByte, ErgoValue.of(0.toByte))
    TxBuilder(ctx)
      .setInputs((mintInput +: funding): _*)
      .setOutputs(ownerUnitBox, positionBox)
      .buildTx(Parameters.MinFee, change)
  }

  /** Decode committed position terms and EIP-4 metadata from a live `LD2_PositionMint` request box. */
  def clTerms(scripts: LD2Scripts.Compiled, request: InputUTXO): CLTerms = {
    require(
      request.contract == scripts.positionMint &&
      request.registers.size == 6 &&
      request.tokens.size <= 2,
      "Invalid CL mint request"
    )

    val identity = request.parseCollReg[Coll[Byte]](5).toVector.map(_.toArray)
    require(identity.size == 2 && identity(1).length == 32 && (identity(0).isEmpty || identity(0).length == 32),
      "Invalid CL mint pair identity")
    val tokenX = if (identity(0).isEmpty) None else Some(new ErgoId(identity(0)))
    val tokenY = new ErgoId(identity(1))
    require(request.tokens.forall(t => tokenX.contains(t.id) || t.id == tokenY), "Unexpected token in CL mint request")

    val rawOffsets = request.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val rentBuffer = request.parseReg[Long](2)
    val realX =
      if (tokenX.isEmpty) Math.subtractExact(request.value, rentBuffer)
      else request.tokens.filter(_.id == tokenX.get).map(_.amount).sum
    val realY = request.tokens.filter(_.id == tokenY).map(_.amount).sum
    val reserves = LD2SwapMath.Reserves(
      realX = realX,
      realY = realY,
      virtualX = BigInt(rawOffsets._1.toBytes.toArray),
      virtualY = BigInt(rawOffsets._2.toBytes.toArray)
    )

    val ownerTreeBytes = request.parseReg[(Coll[Byte], SigmaProp)](3)._1
    val ownerContract  = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(ownerTreeBytes.toArray))
    val rawMetadata    = request.parseReg[(Coll[Byte], Coll[Byte])](4)

    CLTerms(
      seed = CLSeed(tokenX, tokenY, reserves, rentBuffer, request.parseCollReg[Long](0).toVector),
      owner = ownerContract,
      name = decodeUtf8(rawMetadata._1),
      description = decodeUtf8(rawMetadata._2)
    )
  }

  /** Recover the refund proposition independently of the issuance script, reserves, and metadata. */
  def clRefundContract(scripts: LD2Scripts.Compiled, request: InputUTXO): Contract = {
    require(request.contract == scripts.positionMint, "Invalid CL mint request")
    val (_, refund) = request.parseReg[(Coll[Byte], SigmaProp)](3)
    val CSigmaProp(proposition) = refund
    Contract(ErgoTree.fromSigmaBoolean(proposition))
  }

  // ── Settlement singleton genesis ───────────────────────────────────────────────────────────────

  /**
   * Create the initial `LD2_Settlement` singleton box from an existing 1-unit settlement NFT box.
   *
   * `venueTypes` holds one proposition hash per venue kind, in kind order: `scripts.poolTypes`, the
   * ErgoDEX N2T and T2T pools, the V1 ERG/LIT hub and the Mew token/token pool
   * (`[frGuardHash, clGuardHash, ergoDexN2THash, ergoDexT2THash, v1HubHash, mewT2THash]`).
   */
  def singleton(ctx: BlockchainContext,
                scripts: LD2Scripts.Compiled,
                settlementNftBox: InputUTXO,
                funding: Seq[InputUTXO],
                params: LD2Settlement.Params,
                venueTypes: Seq[Array[Byte]],
                exclusions: Seq[Array[Byte]] = Seq.empty,
                change: Address,
                value: Long = Parameters.OneErg): UnsignedTransaction = {
    val nftId = singletonNftId(settlementNftBox)
    require(nftId == scripts.protocol.settlementNft, "NFT input does not match the compiled settlement NFT")
    require(venueTypes.size >= 2 && venueTypes.forall(_.length == 32), "Venue types must be 32-byte proposition hashes")

    val singletonBox = UTXO(
      contract = scripts.settlement,
      value = value,
      tokens = Seq(Token(nftId, 1L)),
      registers = Seq(
        encodeLongColl(params.toSeq),
        encodeByteColls(exclusions),
        encodeByteColls(venueTypes),
        encodeByteColl(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(0), encodeByteColl(LD2Settlement.stateHash(Seq.empty))),
        encodeByteColl(Array.fill[Byte](32)(0))
      )
    )

    TxBuilder(ctx)
      .setInputs((settlementNftBox +: funding): _*)
      .setOutputs(singletonBox)
      .buildTx(Parameters.MinFee, change)
  }

  // ── Encoding & validation helpers ──────────────────────────────────────────────────────────────

  private def decodeUtf8(rawBytes: Coll[Byte]): String = {
    val decoded = new String(rawBytes.toArray, UTF_8)
    require(java.util.Arrays.equals(decoded.getBytes(UTF_8), rawBytes.toArray), "CL metadata is not valid UTF-8")
    decoded
  }

  private def singletonNftId(nftBox: InputUTXO): ErgoId = {
    require(nftBox.tokens.size == 1 && nftBox.tokens.head.amount == 1L, "Genesis NFT input must carry one token unit")
    nftBox.tokens.head.id
  }

  private def inRange(value: Long, minInclusive: Long, maxInclusive: Long): Boolean =
    value >= minInclusive && value <= maxInclusive

  private def encodeLongColl(values: Seq[Long]) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def encodeByteColl(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def encodeByteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
  private def bigZeroValue = ErgoValue.of(java.math.BigInteger.ZERO)
}
