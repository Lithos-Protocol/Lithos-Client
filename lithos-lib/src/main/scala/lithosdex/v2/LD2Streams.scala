package lithosdex.v2

import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.data.SigmaBoolean
import sigma.serialization.ErgoTreeSerializer
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Builders and parsers for streamed TWAP orders under `LD2_StreamOrder`
 * (`LD2Scripts.Compiled.streamOrder`).
 *
 * A stream sells `chunksLeft` equal chunks of `tokenIn`, one per Lithos settlement fill and at most
 * one per `minInterval` blocks. Each chunk joins its pair's batch as an order of `chunkIn` paying a
 * full fee tier ([[Stream]] is an [[LD2Orders.Fill]]); its payout holds only what it bought, and
 * the stream's successor holds the rest. The last chunk refunds what is left in a separate box.
 * There is no public fallback.
 */
object LD2Streams {

  /** Mode codes passed in `CTX(0)` of `LD2_StreamOrder`. */
  final val ModeSettle: Byte = 0
  final val ModeCancel: Byte = 1
  final val ModeExpire: Byte = 2

  /** ERG a payout buying a token takes from the stream, and the last chunk's refund at least holds. */
  final val PayoutBoxErg: Long = 1000000L

  /** Defaults for a stream its caller does not shape: chunks and blocks between fills. */
  final val DefaultChunks: Int      = 24
  final val DefaultMinInterval: Int = 1

  /**
   * A stream's terms. Heights are block heights and amounts raw units. `tokenIn` / `tokenOut` use
   * `None` for ERG. Fees are per chunk, in one of the two tiers an order pays.
   */
  final case class Terms(tokenIn: Option[ErgoId],
                         tokenOut: Option[ErgoId],
                         chunkIn: Long,
                         chunkMinOut: Long,
                         maxDropBps: Long,
                         lithosExecFeeErg: Long,
                         lithosExecFeeLit: Long,
                         chunksLeft: Int,
                         nextFillHeight: Int,
                         minInterval: Int,
                         expiryHeight: Int,
                         venues: Vector[ErgoId]) {
    require(tokenIn != tokenOut, "Stream input and output assets must be distinct")
    require(chunkIn > 0L && chunkMinOut > 0L, "Stream chunk input and minimum output must be positive")
    require(maxDropBps >= 0L && maxDropBps <= 10000L, "maxDropBps must be between 0 and 10000")
    require(lithosExecFeeErg >= 0L && lithosExecFeeLit >= 0L, "Execution fees must be nonnegative")
    require(chunksLeft >= 1 && minInterval >= 1, "A stream needs a chunk left and at least one block between fills")
    require(nextFillHeight >= 0 && expiryHeight > nextFillHeight, "Invalid stream heights")
    require(venues.nonEmpty, "A stream must name at least one venue")

    def fields: Array[Long] =
      Array(chunkIn, chunkMinOut, maxDropBps, lithosExecFeeErg, lithosExecFeeLit, chunksLeft.toLong,
        nextFillHeight.toLong, minInterval.toLong, expiryHeight.toLong)

    def paysLit: Boolean = lithosExecFeeLit > 0L

    /** ERG one chunk spends: what it sells, its fee and, buying a token, the payout's box value. */
    def chunkErg: Long =
      Math.addExact(Math.addExact(if (tokenIn.isEmpty) chunkIn else 0L, lithosExecFeeErg),
        if (tokenOut.isEmpty) 0L else PayoutBoxErg)

    /** The least ERG a stream with these terms holds: every chunk's, and the last refund's box value. */
    def requiredErg: Long = Math.addExact(Math.multiplyExact(chunksLeft.toLong, chunkErg), PayoutBoxErg)

    /** One chunk as the order a settlement batch fills. */
    def chunkTerms: LD2Orders.Terms =
      LD2Orders.Terms(tokenIn, tokenOut, chunkIn, chunkMinOut, maxDropBps, lithosExecFeeErg,
        publicExecFeeErg = 0L, fallbackHeight = 0, expiryHeight = expiryHeight, venues = venues,
        lithosExecFeeLit = lithosExecFeeLit)

    /** Tokens a stream with `chunks` chunks left holds: tokenIn and the LIT fees, one entry selling LIT. */
    def heldTokens(litId: ErgoId, chunks: Int): Seq[Token] =
      if (chunks <= 0) Seq.empty
      else {
        val n = chunks.toLong
        val sold = tokenIn.map(id => Token(id,
          if (id == litId) Math.addExact(Math.multiplyExact(n, chunkIn), Math.multiplyExact(n, lithosExecFeeLit))
          else Math.multiplyExact(n, chunkIn))).toSeq
        if (paysLit && !tokenIn.contains(litId)) sold :+ Token(litId, Math.multiplyExact(n, lithosExecFeeLit)) else sold
      }

    /** The successor's terms after a fill at `height`. */
    def next(height: Int): Terms = copy(chunksLeft = chunksLeft - 1, nextFillHeight = height + minInterval)
  }

  /**
   * A parsed live stream box. `origin` is the first stream box's ID, which every payout and refund
   * carries.
   */
  final case class Stream(input: InputUTXO,
                          recipient: Contract,
                          cancelReg: ErgoValue[_],
                          stream: Terms,
                          origin: Array[Byte],
                          litId: ErgoId) extends LD2Orders.Fill {

    override lazy val terms: LD2Orders.Terms = stream.chunkTerms

    override def fillableAt(height: Int): Boolean = height >= stream.nextFillHeight && height < stream.expiryHeight

    def lastChunk: Boolean = stream.chunksLeft == 1

    /** The successor after a fill at `height`, or on the last chunk the refund of what is left. */
    override def carryOutputs(height: Int): Seq[UTXO] = {
      val left = Math.subtractExact(input.value, stream.chunkErg)
      if (lastChunk) Seq(UTXO(recipient, left, Seq.empty, Seq(bytes(origin))).setCreationHeight(height))
      else Seq(streamBox(input.contract, recipient, cancelReg, stream.next(height), litId, left, Some(origin))
        .setCreationHeight(height))
    }

    override def settleFill(singletonIdx: Int, payoutOutIdx: Int, carryOutIdx: Int): InputUTXO =
      input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(2.toByte, ErgoValue.of(payoutOutIdx))
        .withCtxVar(3.toByte, ErgoValue.of(carryOutIdx))

    /** The chunk's payout: what it bought, and 0.001 ERG of the stream's when buying a token. */
    override def settledPayout(bought: Long): UTXO = {
      require(bought >= stream.chunkMinOut, "Stream payout falls below chunkMinOut")
      stream.tokenOut match {
        case Some(outId) => UTXO(recipient, PayoutBoxErg, Seq(Token(outId, bought)), Seq(bytes(origin)))
        case None        => UTXO(recipient, bought, Seq.empty, Seq(bytes(origin)))
      }
    }
  }

  /**
   * A funded, cancellable `LD2_StreamOrder` box for a fresh stream: [[Terms.requiredErg]] plus
   * `extraErg`, which returns in the last refund.
   */
  def fund(scripts: LD2Scripts.Compiled,
           recipient: Contract,
           cancelProp: SigmaBoolean,
           terms: Terms,
           extraErg: Long = 0L): UTXO = {
    require(extraErg >= 0L, "Extra ERG must be nonnegative")
    streamBox(scripts.streamOrder, recipient, ErgoValue.of(cancelProp), terms, scripts.protocol.litId,
      Math.addExact(terms.requiredErg, extraErg), None)
  }

  private def streamBox(contract: Contract,
                        recipient: Contract,
                        cancel: ErgoValue[_],
                        terms: Terms,
                        litId: ErgoId,
                        value: Long,
                        origin: Option[Array[Byte]]): UTXO = {
    val inBytes  = terms.tokenIn.fold(Array.emptyByteArray)(_.getBytes)
    val outBytes = terms.tokenOut.fold(Array.emptyByteArray)(_.getBytes)
    UTXO(
      contract = contract,
      value = value,
      tokens = terms.heldTokens(litId, terms.chunksLeft),
      registers = Seq(
        bytes(recipient.propBytes),
        byteColls(terms.venues.map(_.getBytes)),
        ErgoValue.of(Colls.fromArray(terms.fields), scalaLongType),
        ErgoValue.pairOf(bytes(inBytes), bytes(outBytes)),
        cancel
      ) ++ origin.map(bytes).toSeq
    )
  }

  /** Parse and validate a live `LD2_StreamOrder` input box against `scripts.streamOrder`. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Stream] = Try {
    require(input.contract == scripts.streamOrder && (input.registers.size == 5 || input.registers.size == 6),
      "Invalid V2 stream")

    val recipientBytes = input.parseCollReg[Byte](0)
    val recipient      = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(recipientBytes))
    require(java.util.Arrays.equals(recipient.propBytes, recipientBytes), "Stream recipient script does not reserialize")
    val rawVenues = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
    require(rawVenues.nonEmpty && rawVenues.forall(_.length == 32), "Invalid V2 stream venue list")

    val raw = input.parseCollReg[Long](2)
    require(raw.size == 9, "Invalid V2 stream terms")
    val (rawIn, rawOut) = input.parseReg[(Coll[Byte], Coll[Byte])](3)
    val inArr  = rawIn.toArray
    val outArr = rawOut.toArray
    require((inArr.isEmpty || inArr.length == 32) && (outArr.isEmpty || outArr.length == 32), "Invalid V2 stream pair")
    require(input.registers(4).getValue.isInstanceOf[sigma.SigmaProp], "Stream R8 must be a SigmaProp")
    val origin =
      if (input.registers.size == 6) input.parseCollReg[Byte](5)
      else input.id.getBytes
    require(origin.length == 32, "A stream's origin is a 32-byte box ID")

    val terms = Terms(
      tokenIn = if (inArr.isEmpty) None else Some(new ErgoId(inArr)),
      tokenOut = if (outArr.isEmpty) None else Some(new ErgoId(outArr)),
      chunkIn = raw(0),
      chunkMinOut = raw(1),
      maxDropBps = raw(2),
      lithosExecFeeErg = raw(3),
      lithosExecFeeLit = raw(4),
      chunksLeft = Math.toIntExact(raw(5)),
      nextFillHeight = Math.toIntExact(raw(6)),
      minInterval = Math.toIntExact(raw(7)),
      expiryHeight = Math.toIntExact(raw(8)),
      venues = rawVenues.map(new ErgoId(_))
    )

    // The box holds what the contract requires: exactly its chunks' tokens, and ERG for every chunk.
    val litId = scripts.protocol.litId
    val held  = input.tokens.groupBy(_.id).map { case (id, ts) => id -> ts.map(t => BigInt(t.amount)).sum }
    val want  = terms.heldTokens(litId, terms.chunksLeft).map(t => t.id -> BigInt(t.amount)).toMap
    require(held == want, "Stream tokens do not match its chunks and LIT fees")
    require(input.value >= terms.requiredErg, "Stream ERG balance does not cover its chunks")

    Stream(input, recipient, input.registers(4), terms, origin, litId)
  }

  /**
   * An owner cancellation (mode 1): every unit returns to `recipient`, tagged with the stream's
   * origin. Works on any `LD2_StreamOrder` box whose R8 this wallet can sign, even a malformed one.
   */
  def cancel(ctx: BlockchainContext,
             streamInput: InputUTXO,
             recipient: Contract,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    val spent  = streamInput.withCtxVar(0.toByte, ErgoValue.of(ModeCancel))
    val origin = Try(streamInput.parseCollReg[Byte](5)).toOption.filter(_.length == 32).getOrElse(streamInput.id.getBytes)
    val payout = UTXO(recipient, streamInput.value, streamInput.tokens, Seq(bytes(origin)))
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, change)
  }

  /** A permissionless full refund after `expiryHeight` (mode 2). The caller funds the miner fee. */
  def expire(ctx: BlockchainContext,
             stream: Stream,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    require(ctx.getHeight >= stream.stream.expiryHeight, "The stream has not expired")
    val spent = stream.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeExpire))
      .withCtxVar(2.toByte, ErgoValue.of(0))
    val payout = UTXO(stream.recipient, stream.input.value, stream.input.tokens, Seq(bytes(stream.origin)))
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, change)
  }

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
