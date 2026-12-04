package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.sdk.ErgoId
import sigma.ast.ErgoTree
import sigma.data.{CSigmaProp, SigmaBoolean}
import sigma.serialization.ErgoTreeSerializer
import sigma.{Coll, Colls, SigmaProp}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8

/**
 * Unsigned genesis and mint transaction builders for the LithosDex V2 ERG/LIT hub and CL positions.
 *
 * All reserve and rent amounts are in raw units (nanoERG for X, raw LIT for Y).
 */
object LD2Genesis {

  /**
   * Default 9-field hub fee policy:
   *   [publicFeeNum = 9955 (45 bps), lithosFeeNum = 9955 (45 bps), externalFeeBps = 15,
   *    cowLpFeeTenthsBps = 150 (15 bps), firstFeeLpBps = 7500 (75%), arbRebateBps = 6000 (60%),
   *    surgeSlopeBps = 0 (disabled), surgeMaxTotalBps = 200 (2%), surgeThresholdBps = 500 (5%)].
   */
  private val DefaultErgLitHubPolicy: Vector[Long] =
    Vector(9955L, 9955L, 15L, 150L, 7500L, 6000L, 0L, 200L, 500L)

  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue).pow(2)

  /** Starting reserves, rent buffer, and 9-element R5 fee/surge policy for a new V2 hub. */
  final case class HubSeed(realX: Long,
                           realY: Long,
                           rentBuffer: Long,
                           policy: Seq[Long] = DefaultErgLitHubPolicy)

  /** Starting reserves, virtual offsets, rent buffer, and 6-element R4 policy for a new CL position. */
  final case class CLSeed(reserves: LD2SwapMath.Reserves,
                          rentBuffer: Long,
                          policy: Seq[Long])

  /** Decoded terms recovered from a funded `LD2_CLMint` request box. */
  final case class CLTerms(seed: CLSeed,
                           owner: Contract,
                           name: String,
                           description: String)

  // ── Full-range hub genesis ─────────────────────────────────────────────────────────────────────

  /**
   * Build the unsigned genesis transaction for a V2 ERG/LIT hub deployment and return its compiled contracts.
   *
   * `poolNft` must occupy input 0 so its box ID mints the full `PROV_TOKEN_SUPPLY` of provision tokens
   * directly into the hub (less 1 unit handed to the creator's genesis provision).
   * Use the returned hub's settlement family to compile a compatible CL mint.
   */
  def hub(ctx: BlockchainContext,
          poolNft: InputUTXO,
          vaultNft: InputUTXO,
          ownerNft: InputUTXO,
          funding: Seq[InputUTXO],
          tokenY: ErgoId,
          owner: Contract,
          seed: HubSeed,
          change: Address,
          protection: Option[LD2Contracts.ProtectedConfig] = None): (UnsignedTransaction, LD2Contracts.Hub) = {
    require(
      seed.realX > 0L && seed.realY > 0L && seed.rentBuffer >= LDHelpers.MIN_RENT,
      "Invalid hub reserves or rent buffer"
    )
    require(
      seed.policy.size == 9 &&
      validFeeTier(seed.policy.take(6), publicMin = 1L, publicMax = 10000L) &&
      inRange(seed.policy(3), 0L, 10000L) &&
      inRange(seed.policy(4), 0L, 10000L) &&
      inRange(seed.policy(5), 0L, 10000L) &&
      LD2SwapMath.Surge(seed.policy(6), seed.policy(7), seed.policy(8)).valid(seed.policy.head),
      "Invalid hub fee policy"
    )

    val ownerNftId = singletonNftId(ownerNft)
    val contracts = new LD2Contracts.Hub(
      poolNft = singletonNftId(poolNft),
      vaultNft = singletonNftId(vaultNft),
      provisionToken = poolNft.id,
      tokenY = tokenY,
      network = ctx.getNetworkType,
      protection = protection
    )
    require(
      !Set(contracts.poolNft, contracts.vaultNft, contracts.provisionToken, tokenY)(ownerNftId),
      "Owner NFT must be distinct"
    )

    // Output 0: V2 hub pool box (R4 locked LP, R5 policy, R6 [0, 0, rentBuffer], R7 (0, 0), R8 idle session).
    val hubBox = UTXO(
      contract = contracts.pool.guard,
      value = Math.addExact(seed.realX, seed.rentBuffer),
      tokens = Seq(
        Token(contracts.poolNft, 1L),
        Token(tokenY, seed.realY),
        Token(contracts.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)
      ),
      registers = Seq(
        ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY),
        encodeLongColl(seed.policy),
        encodeLongColl(Seq(0L, 0L, seed.rentBuffer)),
        ErgoValue.pairOf(bigZeroValue, bigZeroValue),
        ErgoValue.pairOf(encodeLongColl(Seq(0L, 0L, 0L)), encodeByteColl(Array.emptyByteArray))
      )
    )

    // Output 1: standing V2 fee vault initialized with zero accumulators and VAULT_MIN nanoERG.
    val vaultBox = UTXO(
      contract = contracts.feeVault,
      value = LDHelpers.VAULT_MIN,
      tokens = Seq(Token(contracts.vaultNft, 1L)),
      registers = Seq(bigZeroValue, bigZeroValue)
    )

    // Outputs 2 & 3: creator's genesis provision and its EIP-4 bearer owner NFT.
    val genesisProvisionBox = LDGenesisBuilder.genesisProvision(contracts.provision, contracts.provisionToken, ownerNftId)
    val ownerBearerBox = LDGenesisBuilder.nftBox(
      owner,
      ownerNftId,
      "LithosDex V2 provision",
      "Owner unit for a LithosDex V2 hub provision"
    )

    val unsignedTx = TxBuilder(ctx)
      .setInputs((Seq(poolNft, vaultNft, ownerNft) ++ funding): _*)
      .setOutputs(hubBox, vaultBox, genesisProvisionBox, ownerBearerBox)
      .buildTx(Parameters.MinFee, change)

    (unsignedTx, contracts)
  }

  // ── Concentrated-liquidity (CL) mint request & execution ───────────────────────────────────────

  /**
   * Construct a funded `LD2_CLMint` request box carrying the initial position reserves and rent buffer.
   *
   * Execution fees and the owner bearer NFT box's minimum ERG value are funded separately when
   * [[clMint]] spends this box as input 0.
   */
  def clRequest(contracts: LD2Contracts.CL,
                seed: CLSeed,
                owner: Contract,
                refund: SigmaBoolean,
                name: String,
                description: String): UTXO = {
    val reserves = seed.reserves
    require(
      reserves.realX >= 0L && reserves.realY >= 0L && (reserves.realX > 0L || reserves.realY > 0L) &&
      reserves.virtualX > 0 && reserves.virtualY > 0 &&
      reserves.virtualX <= MaxClVirtualOffset && reserves.virtualY <= MaxClVirtualOffset,
      "Invalid CL reserves or offsets"
    )
    require(
      validFeeTier(seed.policy, publicMin = 9500L, publicMax = 9990L) &&
      inRange(seed.policy(3), 0L, 10000L) &&
      inRange(seed.policy(4), 0L, 10000L) &&
      seed.policy(5) >= LDHelpers.MIN_RENT &&
      seed.rentBuffer >= seed.policy(5),
      "Invalid CL fee policy or rent buffer"
    )

    val nameBytes        = name.getBytes(UTF_8)
    val descriptionBytes = description.getBytes(UTF_8)
    require(
      nameBytes.nonEmpty && nameBytes.length <= 64 && descriptionBytes.length <= 256,
      "Invalid position metadata length"
    )

    val litTokens = if (reserves.realY == 0L) Seq.empty else Seq(Token(contracts.tokenY, reserves.realY))

    UTXO(
      contract = contracts.mint,
      value = Math.addExact(reserves.realX, seed.rentBuffer),
      tokens = litTokens,
      registers = Seq(
        encodeLongColl(seed.policy),
        ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
        ErgoValue.of(seed.rentBuffer),
        ErgoValue.pairOf(encodeByteColl(owner.propBytes), ErgoValue.of(refund)),
        ErgoValue.pairOf(encodeByteColl(nameBytes), encodeByteColl(descriptionBytes))
      )
    )
  }

  /**
   * Build the unsigned CL mint execution transaction (Op 0 on `LD2_CLMint`).
   *
   * `request` occupies input 0 so `request.id` mints 3 units of the position identity token:
   * 1 unit to output 0 (owner EIP-4 bearer unit) and 2 units to output 1 (canonical CL position box).
   */
  def clMint(ctx: BlockchainContext,
             contracts: LD2Contracts.CL,
             request: InputUTXO,
             funding: Seq[InputUTXO],
             seed: CLSeed,
             owner: Contract,
             name: String,
             description: String,
             change: Address): UnsignedTransaction = {
    require(request.contract == contracts.mint, "Mint request must use the expected position mint contract")

    val reserves     = seed.reserves
    val ownerUnitBox = LDGenesisBuilder.nftBox(owner, request.id, name, description)
    val litTokens    = if (reserves.realY == 0L) Seq.empty else Seq(Token(contracts.tokenY, reserves.realY))

    val positionBox = UTXO(
      contract = contracts.pool.guard,
      value = Math.addExact(reserves.realX, seed.rentBuffer),
      tokens = Token(request.id, 2L) +: litTokens,
      registers = Seq(
        encodeLongColl(seed.policy),
        ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
        encodeLongColl(Seq(0L, 0L, seed.rentBuffer)),
        encodeLongColl(Seq(0L, 0L, 0L)),
        encodeByteColl(Array.emptyByteArray)
      )
    )

    val mintInput = request.withCtxVar(0.toByte, ErgoValue.of(0.toByte))
    TxBuilder(ctx)
      .setInputs((mintInput +: funding): _*)
      .setOutputs(ownerUnitBox, positionBox)
      .buildTx(Parameters.MinFee, change)
  }

  /** Decode committed position terms and EIP-4 metadata from a live `LD2_CLMint` request box. */
  def clTerms(contracts: LD2Contracts.CL, request: InputUTXO): CLTerms = {
    require(
      request.contract == contracts.mint &&
      request.registers.size == 5 &&
      request.tokens.size <= 1 &&
      request.tokens.forall(_.id == contracts.tokenY),
      "Invalid CL mint request"
    )

    val rawOffsets = request.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val rentBuffer = request.parseReg[Long](2)
    val reserves = LD2SwapMath.Reserves(
      realX = Math.subtractExact(request.value, rentBuffer),
      realY = request.tokens.headOption.fold(0L)(_.amount),
      virtualX = BigInt(rawOffsets._1.toBytes.toArray),
      virtualY = BigInt(rawOffsets._2.toBytes.toArray)
    )

    val ownerTreeBytes = request.parseReg[(Coll[Byte], SigmaProp)](3)._1
    val ownerContract  = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(ownerTreeBytes.toArray))
    val rawMetadata    = request.parseReg[(Coll[Byte], Coll[Byte])](4)

    CLTerms(
      seed = CLSeed(reserves, rentBuffer, request.parseCollReg[Long](0).toVector),
      owner = ownerContract,
      name = decodeUtf8(rawMetadata._1),
      description = decodeUtf8(rawMetadata._2)
    )
  }

  /** Recover the refund proposition independently of the issuance script, reserves, and metadata. */
  def clRefundContract(contracts: LD2Contracts.CL, request: InputUTXO): Contract = {
    require(request.contract == contracts.mint, "Invalid CL mint request")
    val (_, refund) = request.parseReg[(Coll[Byte], SigmaProp)](3)
    val CSigmaProp(proposition) = refund
    Contract(ErgoTree.fromSigmaBoolean(proposition))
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

  private def validFeeTier(policy: Seq[Long], publicMin: Long, publicMax: Long): Boolean =
    policy.size == 6 &&
    inRange(policy.head, publicMin, publicMax) &&
    inRange(policy(1), policy.head, 10000L) &&
    inRange(policy(2), 0L, 10000L - policy(1))

  private def encodeLongColl(values: Seq[Long]) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def encodeByteColl(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def bigZeroValue = ErgoValue.of(java.math.BigInteger.ZERO)
}
