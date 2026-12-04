package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls, SigmaProp}
import sigma.serialization.ErgoTreeSerializer
import sigma.data.SigmaBoolean
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8

/** Unsigned genesis transactions for the ERG/LIT hub and CL position contracts. */
object LD2Genesis {
  private val ErgLitHubPolicy = Vector(9955L, 9955L, 15L, 5000L, 7500L, 6000L, 0L, 200L, 500L)
  final case class HubSeed(realX: Long, realY: Long, rentBuffer: Long, policy: Seq[Long] = ErgLitHubPolicy)
  final case class CLSeed(reserves: LD2SwapMath.Reserves, rentBuffer: Long, policy: Seq[Long])
  final case class CLTerms(seed: CLSeed, owner: Contract, name: String, description: String)

  def hub(ctx: BlockchainContext, poolNft: InputUTXO, vaultNft: InputUTXO, ownerNft: InputUTXO,
          funding: Seq[InputUTXO], tokenY: ErgoId, owner: Contract, seed: HubSeed,
          change: Address, protection: Option[LD2Contracts.ProtectedConfig] = None): (UnsignedTransaction, LD2Contracts.Hub) = {
    require(seed.realX > 0L && seed.realY > 0L && seed.rentBuffer >= LDHelpers.MIN_RENT, "Invalid hub reserves or rent buffer")
    require(seed.policy.size == 9 && validFees(seed.policy.take(6), 1L, 10000L) && between(seed.policy(3), 0L, 10000L) &&
      between(seed.policy(4), 0L, 10000L) && between(seed.policy(5), 0L, 10000L) &&
      LD2SwapMath.Surge(seed.policy(6), seed.policy(7), seed.policy(8)).valid(seed.policy.head), "Invalid hub fee policy")
    val ownerId = nft(ownerNft)
    val contracts = new LD2Contracts.Hub(nft(poolNft), nft(vaultNft), poolNft.id, tokenY, ctx.getNetworkType, protection)
    require(!Set(contracts.poolNft, contracts.vaultNft, contracts.provisionToken, tokenY)(ownerId), "Owner NFT must be distinct")
    val pool = UTXO(contracts.pool.guard, Math.addExact(seed.realX, seed.rentBuffer),
      Seq(Token(contracts.poolNft, 1L), Token(tokenY, seed.realY), Token(contracts.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)),
      Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY), longs(seed.policy), longs(Seq(0L, 0L, seed.rentBuffer)),
        ErgoValue.pairOf(zero, zero), ErgoValue.pairOf(longs(Seq(0L, 0L, 0L)), bytes(Array.emptyByteArray))))
    val vault = UTXO(contracts.feeVault, LDHelpers.VAULT_MIN, Seq(Token(contracts.vaultNft, 1L)), Seq(zero, zero))
    val provision = LDGenesisBuilder.genesisProvision(contracts.provision, contracts.provisionToken, ownerId)
    val bearer = LDGenesisBuilder.nftBox(owner, ownerId, "LithosDex V2 provision", "Owner unit for a LithosDex V2 hub provision")
    val tx = TxBuilder(ctx).setInputs((Seq(poolNft, vaultNft, ownerNft) ++ funding): _*)
      .setOutputs(pool, vault, provision, bearer).buildTx(Parameters.MinFee, change)
    (tx, contracts)
  }

  /** Fund the request separately from the execution fee and owner-output rent. */
  def clRequest(contracts: LD2Contracts.CL, seed: CLSeed, owner: Contract, refund: SigmaBoolean,
                name: String, description: String): UTXO = {
    val reserves = seed.reserves
    val maxOffset = BigInt(Long.MaxValue).pow(2)
    require(reserves.realX >= 0L && reserves.realY >= 0L && (reserves.realX > 0L || reserves.realY > 0L) &&
      reserves.virtualX > 0 && reserves.virtualY > 0 && reserves.virtualX <= maxOffset && reserves.virtualY <= maxOffset,
      "Invalid CL reserves or offsets")
    require(validFees(seed.policy, 9500L, 9990L) && between(seed.policy(3), 0L, 10000L) &&
      between(seed.policy(4), 0L, 10000L) && seed.policy(5) >= LDHelpers.MIN_RENT && seed.rentBuffer >= seed.policy(5),
      "Invalid CL fee policy or rent buffer")
    val nameBytes = name.getBytes(UTF_8)
    val descriptionBytes = description.getBytes(UTF_8)
    require(nameBytes.nonEmpty && nameBytes.length <= 64 && descriptionBytes.length <= 256, "Invalid position metadata length")
    val tokens = if (reserves.realY == 0L) Seq.empty else Seq(Token(contracts.tokenY, reserves.realY))
    UTXO(contracts.mint, Math.addExact(reserves.realX, seed.rentBuffer), tokens, Seq(longs(seed.policy),
      ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
      ErgoValue.of(seed.rentBuffer), ErgoValue.pairOf(bytes(owner.propBytes), ErgoValue.of(refund)),
      ErgoValue.pairOf(bytes(nameBytes), bytes(descriptionBytes))))
  }

  def clMint(ctx: BlockchainContext, contracts: LD2Contracts.CL, request: InputUTXO, funding: Seq[InputUTXO],
             seed: CLSeed, owner: Contract, name: String, description: String, change: Address): UnsignedTransaction = {
    require(request.contract == contracts.mint, "Mint request must use the expected position mint contract")
    val reserves = seed.reserves
    val ownerUnit = LDGenesisBuilder.nftBox(owner, request.id, name, description)
    val lit = if (reserves.realY == 0L) Seq.empty else Seq(Token(contracts.tokenY, reserves.realY))
    val position = UTXO(contracts.pool.guard, Math.addExact(reserves.realX, seed.rentBuffer), Token(request.id, 2L) +: lit,
      Seq(longs(seed.policy), ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
        longs(Seq(0L, 0L, seed.rentBuffer)), longs(Seq(0L, 0L, 0L)), bytes(Array.emptyByteArray)))
    TxBuilder(ctx).setInputs((request.withCtxVar(0.toByte, ErgoValue.of(0.toByte)) +: funding): _*)
      .setOutputs(ownerUnit, position).buildTx(Parameters.MinFee, change)
  }

  def clTerms(contracts: LD2Contracts.CL, request: InputUTXO): CLTerms = {
    require(request.contract == contracts.mint && request.registers.size == 5 &&
      request.tokens.size <= 1 && request.tokens.forall(_.id == contracts.tokenY), "Invalid CL mint request")
    val offsets = request.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val rent = request.parseReg[Long](2)
    val reserves = LD2SwapMath.Reserves(Math.subtractExact(request.value, rent),
      request.tokens.headOption.fold(0L)(_.amount), BigInt(offsets._1.toBytes.toArray), BigInt(offsets._2.toBytes.toArray))
    val ownerTree = request.parseReg[(Coll[Byte], SigmaProp)](3)._1
    val owner = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(ownerTree.toArray))
    val metadata = request.parseReg[(Coll[Byte], Coll[Byte])](4)
    CLTerms(CLSeed(reserves, rent, request.parseCollReg[Long](0).toVector), owner,
      text(metadata._1), text(metadata._2))
  }

  private def text(value: Coll[Byte]): String = {
    val decoded = new String(value.toArray, UTF_8)
    require(java.util.Arrays.equals(decoded.getBytes(UTF_8), value.toArray), "CL metadata is not valid UTF-8")
    decoded
  }

  private def nft(box: InputUTXO): ErgoId = {
    require(box.tokens.size == 1 && box.tokens.head.amount == 1L, "Genesis NFT input must carry one token unit")
    box.tokens.head.id
  }

  private def between(n: Long, lo: Long, hi: Long): Boolean = n >= lo && n <= hi

  private def validFees(policy: Seq[Long], publicMin: Long, publicMax: Long): Boolean =
    policy.size == 6 && between(policy.head, publicMin, publicMax) && between(policy(1), policy.head, 10000L) &&
      between(policy(2), 0L, 10000L - policy(1))

  private def longs(values: Seq[Long]) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def zero = ErgoValue.of(java.math.BigInteger.ZERO)
}
