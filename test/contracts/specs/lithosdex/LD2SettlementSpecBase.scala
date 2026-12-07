package contracts.specs.lithosdex

import contracts.specs.harness.ContractSpecBase
import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.v2.LD2Scripts
import lithosdex.v2.LD2SwapMath.Reserves
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/** Protocol identities and the compiled settlement-design set, shared by every V2 settlement spec. */
object LD2SettlementSpecBase {

  // Ids belonging to nothing in the protocol, so no spec stumbles on a real proposition token.
  val settlementNft: ErgoId = ErgoId.create("51" * 32)
  val emissionNft: ErgoId   = ErgoId.create("52" * 32)
  val configNft: ErgoId     = ErgoId.create("53" * 32)
  val collatToken: ErgoId   = ErgoId.create("54" * 32)
  val voteToken: ErgoId     = ErgoId.create("55" * 32)
  val litId: ErgoId         = ErgoId.create("56" * 32)
  val tokenA: ErgoId        = ErgoId.create("57" * 32)
  val poolNft: ErgoId       = ErgoId.create("61" * 32)
  val vaultNft: ErgoId      = ErgoId.create("62" * 32)
  val provToken: ErgoId     = ErgoId.create("63" * 32)
  val pairPoolNft: ErgoId   = ErgoId.create("64" * 32)
  val pairVaultNft: ErgoId  = ErgoId.create("65" * 32)
  val pairProvToken: ErgoId = ErgoId.create("66" * 32)
  val positionId: ErgoId    = ErgoId.create("67" * 32)
  val queueToken: ErgoId    = ErgoId.create("58" * 32)

  private var cache: Option[LD2Scripts.Compiled] = None

  /** One compiled set per run. The emission gate is a stand-in so the beacon's script is ours to make. */
  def scripts(ctx: BlockchainContext): LD2Scripts.Compiled = synchronized {
    cache.getOrElse {
      val protocol = LD2Scripts.Protocol(settlementNft, emissionNft, configNft, collatToken,
        ScriptGenerator.mkSigTrue(ctx), voteToken, litId)
      val compiled = LD2Scripts(ctx.getNetworkType, protocol)
      cache = Some(compiled)
      compiled
    }
  }
}

/**
 * Box builders for the settlement-design pools, singleton, emission box and orders.
 *
 * Positive cases build one known-good transaction and negatives change one field. The pool ops find
 * the singleton by its NFT and op variable alone, so pool specs spend a `sigmaProp(true)` stand-in
 * carrying the NFT; the singleton's own spec runs the real guard.
 */
trait LD2SettlementSpecBase extends ContractSpecBase {
  import LD2SettlementSpecBase._

  protected def v2(ctx: BlockchainContext): LD2Scripts.Compiled = LD2SettlementSpecBase.scripts(ctx)

  protected val Rent: Long = 2L * Parameters.OneErg
  protected val LockedLp: Long = LDHelpers.LOCKED_LP
  protected val Supply: Long = 1000000000L
  protected val Scale: BigInt = LDHelpers.SCALE

  /** Hub launch policy: public 1% with 0.20% paid out, protected 0.45% with 0.15% paid out. */
  protected val HubPolicy: Array[Long] = Array(9900L, 9955L, 20L, 15L)
  /** CL policy: public 0.75%, protected 0.30%, 0.10% paid out, 0.05 ERG rent floor, no compounding. */
  protected val ClPolicy: Array[Long] = Array(9925L, 9970L, 10L, 50000000L, 0L)

  protected def longs(values: Long*): ErgoValue[_] = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  protected def bytes(values: Array[Byte]): ErgoValue[_] = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  protected def number(value: BigInt): ErgoValue[_] = ErgoValue.of(value.bigInteger)
  protected def byteColls(values: Seq[Array[Byte]]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(values.map(v => Colls.fromArray(v)).toArray), ErgoType.collType(scalaByteType))

  /** The pair a pool trades. `x = None` means ERG. */
  protected case class Pair(x: Option[ErgoId], y: ErgoId) {
    def idBytes: Seq[Array[Byte]] = Seq(x.fold(Array.emptyByteArray)(_.getBytes), y.getBytes)
  }

  protected val ErgLit: Pair = Pair(None, litId)
  protected val LitA: Pair = Pair(Some(litId), tokenA)

  /** A full-range pool box, in the units the contract reasons in. */
  protected case class FullRange(pair: Pair,
                                 reserves: Reserves,
                                 pendingX: Long = 0L,
                                 pendingY: Long = 0L,
                                 rentBuffer: Long = Rent,
                                 supply: Long = Supply,
                                 provisionSupply: Long = 1000L,
                                 accX: BigInt = 0,
                                 accY: BigInt = 0,
                                 policy: Array[Long] = HubPolicy,
                                 nft: ErgoId = poolNft,
                                 vault: ErgoId = vaultNft,
                                 provision: ErgoId = provToken,
                                 provisionGuardHash: Option[Array[Byte]] = None,
                                 extra: Seq[ErgoValue[_]] = Seq.empty) {

    def ids: LD2Scripts.FullRangeIds = LD2Scripts.FullRangeIds(nft, vault, provision, pair.x, pair.y)

    def box(ctx: BlockchainContext): UTXO = {
      val guardHash = provisionGuardHash.getOrElse(v2(ctx).fullRangePool(ids).provisionGuard.hashedPropBytes)
      val xToken = pair.x.map(id => Token(id, reserves.realX + pendingX)).toSeq
      val value = if (pair.x.isEmpty) reserves.realX + pendingX + rentBuffer else rentBuffer
      UTXO(v2(ctx).fullRange.guard, value,
        Seq(Token(nft, 1L)) ++ xToken ++ Seq(Token(pair.y, reserves.realY + pendingY), Token(provision, provisionSupply)),
        Seq(longs(policy: _*), ErgoValue.pairOf(number(accX), number(accY)), longs(pendingX, pendingY, rentBuffer),
          byteColls(pair.idBytes ++ Seq(vault.getBytes, provision.getBytes, guardHash)),
          ErgoValue.of(LockedLp - supply)) ++ extra)
    }

    /** Raise pending balances, and the accumulators by the same increase per live share. */
    def advance(upX: Long, upY: Long): FullRange =
      copy(pendingX = pendingX + upX, pendingY = pendingY + upY,
        accX = accX + upX * Scale / supply, accY = accY + upY * Scale / supply)

    /**
     * An exact-input swap as the contract applies it. `extra` is deposited into pending beside the
     * swap's own paid-out fee and `compound` into reserves. Returns the successor and the amount out.
     */
    def swapped(amount: Long, xIn: Boolean, feeNum: Long, paidOutBps: Long,
                extra: (Long, Long) = (0L, 0L), compound: (Long, Long) = (0L, 0L)): (FullRange, Long) = {
      val quote = reserves.swap(amount, xIn, feeNum, paidOutBps).get
      val grown = quote.reserves.copy(realX = quote.reserves.realX + compound._1, realY = quote.reserves.realY + compound._2)
      (copy(reserves = grown).advance(quote.feeX + extra._1, quote.feeY + extra._2), quote.amountOut)
    }
  }

  /** A CL position box. Token entries are omitted when zero. */
  protected case class Position(pair: Pair,
                                reserves: Reserves,
                                pendingX: Long = 0L,
                                pendingY: Long = 0L,
                                rentBuffer: Long = 100000000L,
                                policy: Array[Long] = ClPolicy,
                                id: ErgoId = positionId,
                                extra: Seq[ErgoValue[_]] = Seq.empty) {

    def box(ctx: BlockchainContext): UTXO = {
      val xAmount = reserves.realX + pendingX
      val yAmount = reserves.realY + pendingY
      val xToken = pair.x.filter(_ => xAmount > 0).map(tid => Token(tid, xAmount)).toSeq
      val yToken = if (yAmount > 0) Seq(Token(pair.y, yAmount)) else Seq.empty
      val value = if (pair.x.isEmpty) xAmount + rentBuffer else rentBuffer
      UTXO(v2(ctx).cl.guard, value, Seq(Token(id, 2L)) ++ xToken ++ yToken,
        Seq(longs(policy: _*),
          ErgoValue.pairOf(number(reserves.virtualX), number(reserves.virtualY)),
          longs(pendingX, pendingY, rentBuffer),
          byteColls(pair.idBytes)) ++ extra)
    }

    def swapped(amount: Long, xIn: Boolean, feeNum: Long): (Position, Long) = {
      val quote = reserves.swap(amount, xIn, feeNum, policy(2)).get
      (copy(reserves = quote.reserves, pendingX = pendingX + quote.feeX, pendingY = pendingY + quote.feeY), quote.amountOut)
    }
  }

  /** Bind a pool op's logic and successor index to its input. */
  protected def poolInput(ctx: BlockchainContext, box: UTXO, ops: LD2Scripts.PoolOps, op: Byte,
                          index: Int, successor: Int, txId: String = dummyTxId): InputUTXO =
    inputAt(box, ctx, index, txId)
      .withCtxVar(0.toByte, ErgoValue.of(op))
      .withCtxVar(1.toByte, ErgoValue.of(successor))
      .withCtxVar(64.toByte, bytes(ops.logic(op).valueBytes))

  // ─── detection fixtures ────────────────────────────────────────────────────────────────

  protected def entryOf(prover: ErgoProver): Array[Byte] = contractOf(prover).hashedPropBytes

  /**
   * The emission box: its NFT, the queue token second, the R5 lender set, and the queue's head (R6)
   * and tail (R7). An empty queue by default, so a public spend proves no queue box.
   */
  protected def emissionBox(ctx: BlockchainContext, lenders: Seq[Array[Byte]], nft: ErgoId = emissionNft,
                            head: Long = 0L, tail: Long = 0L): UTXO =
    UTXO(ScriptGenerator.mkSigTrue(ctx), Parameters.OneErg, Seq(Token(nft, 1L), Token(queueToken, 1000000L)),
      Seq(ErgoValue.of(7), byteColls(lenders), ErgoValue.of(head), ErgoValue.of(tail)))

  /** A collateral queue box: one queue token, the fee bid, the lender's key, the flag and its position. */
  protected def queueBox(ctx: BlockchainContext, lender: ErgoProver, position: Long, token: ErgoId = queueToken): UTXO =
    UTXO(ScriptGenerator.mkSigTrue(ctx), Parameters.OneErg, Seq(Token(token, 1L)),
      Seq(ErgoValue.of(1000000L), ErgoValue.of(contractOf(lender).sigmaBoolean.get), ErgoValue.of(0.toByte),
        ErgoValue.of(position)))

  /** The queue indices a public spend passes in CTX(5). */
  protected def queueVar(indices: Int*): ErgoValue[_] = ErgoValue.of(Colls.fromArray(indices.toArray), scalaIntType)

  /**
   * A stand-in singleton under `sigmaProp(true)`, carrying the NFT, the exclusion list in R5 and, in
   * R8, the height of its last settlement spend: the mocked height unless `lastSettled` says otherwise.
   */
  protected def singletonStandIn(ctx: BlockchainContext, excluded: Seq[Array[Byte]] = Seq.empty,
                                 nft: ErgoId = settlementNft, lastSettled: Int = -1): UTXO =
    UTXO(ScriptGenerator.mkSigTrue(ctx), Parameters.OneErg, Seq(Token(nft, 1L)),
      Seq(longs(5000L), byteColls(excluded), byteColls(Seq.empty), bytes(Array.fill[Byte](32)(0)),
        ErgoValue.pairOf(ErgoValue.of(if (lastSettled > 0) lastSettled else ctx.getHeight), bytes(Array.fill[Byte](32)(0)))))

  /** A spendable stand-in singleton input, with its op variable set. */
  protected def singletonInput(ctx: BlockchainContext, index: Int, op: Byte = 0, nft: ErgoId = settlementNft,
                               lastSettled: Int = -1): InputUTXO =
    inputAt(singletonStandIn(ctx, nft = nft, lastSettled = lastSettled), ctx, index, "71" * 32)
      .withCtxVar(0.toByte, ErgoValue.of(op))

  /** Build with HEIGHT fixed and the block mined by `minedBy`. */
  protected def buildMined(ctx: BlockchainContext, minedBy: ErgoProver, inputs: Seq[InputUTXO],
                           outputs: Seq[UTXO], change: Address, dataInputs: Seq[InputUTXO] = Seq.empty,
                           height: Int = -1, burn: Seq[Token] = Seq.empty): UnsignedTransaction = {
    val at = if (height > 0) height else ctx.getHeight
    TxBuilder(ctx)
      .setInputs(inputs: _*)
      .setDataInputs(dataInputs: _*)
      .setOutputs(outputs: _*)
      .setPreHeader(ctx.createPreHeader().height(at).minerPk(minedBy.getAddress.getPublicKeyGE).build())
      .buildTx(Parameters.MinFee, change, burn)
  }
}
