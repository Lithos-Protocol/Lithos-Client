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
 * Builders and parsers for the two orders under `LD2_StreamOrder` (`LD2Scripts.Compiled.streamOrder`).
 *
 * A stream sells `chunksLeft` equal chunks of `tokenIn`, one per Lithos settlement fill and at most
 * one per `minInterval` blocks. Each chunk joins its pair's batch as an order of `chunkIn` paying a
 * full fee tier ([[Stream]] is an [[LD2Orders.Fill]]); its payout holds only what it bought, and
 * the stream's successor holds the rest. The last chunk refunds what is left in a separate box.
 *
 * A limit order ([[LimitOrder]]) sells any amount up to what is left in each fill, at least
 * `minFill` unless it sells all of it, buying at least `limitOut` per `limitIn`. The fill's size is
 * the producer's to choose and travels in the box's CTX(4). Neither has a public fallback.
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
   * `None` for ERG. Fees are per chunk, in one of the two tiers an order pays. A next fill at or past
   * expiry is valid: a fill late in the last interval leaves a successor that only the expiry refunds.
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
    require(nextFillHeight >= 0 && expiryHeight > 0, "Invalid stream heights")
    // Every fill is before expiry, so its successor's next fill height stays an Int
    require(expiryHeight.toLong + minInterval <= Int.MaxValue, "A stream's minInterval runs past the largest height")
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
    def next(height: Int): Terms = copy(chunksLeft = chunksLeft - 1, nextFillHeight = Math.addExact(height, minInterval))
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

  /**
   * A limit order's terms. It sells `left` of `tokenIn`, each fill at least `minFill` unless it sells
   * all that is left, and each buying at least `limitOut` per `limitIn` of `tokenOut`. Fees are per
   * fill. Since every fill but the last sells at least `minFill`, `ceil(left / minFill)` fills' fees
   * cover every fill the order can take. As for streams, a next fill at or past expiry is valid.
   */
  final case class LimitTerms(tokenIn: Option[ErgoId],
                              tokenOut: Option[ErgoId],
                              left: Long,
                              limitOut: Long,
                              limitIn: Long,
                              minFill: Long,
                              maxDropBps: Long,
                              lithosExecFeeErg: Long,
                              lithosExecFeeLit: Long,
                              nextFillHeight: Int,
                              minInterval: Int,
                              expiryHeight: Int,
                              venues: Vector[ErgoId]) {
    require(tokenIn != tokenOut, "Limit order input and output assets must be distinct")
    require(left > 0L && limitOut > 0L && limitIn > 0L && minFill > 0L,
      "A limit order needs a positive amount, limit rate and minimum fill")
    require(maxDropBps >= 0L && maxDropBps <= 10000L, "maxDropBps must be between 0 and 10000")
    require(lithosExecFeeErg >= 0L && lithosExecFeeLit >= 0L, "Execution fees must be nonnegative")
    require(minInterval >= 1, "A limit order needs at least one block between fills")
    require(nextFillHeight >= 0 && expiryHeight > 0, "Invalid limit order heights")
    require(expiryHeight.toLong + minInterval <= Int.MaxValue, "A limit order's minInterval runs past the largest height")
    require(venues.nonEmpty, "A limit order must name at least one venue")

    def fields: Array[Long] =
      Array(left, limitOut, maxDropBps, lithosExecFeeErg, lithosExecFeeLit, limitIn,
        nextFillHeight.toLong, minInterval.toLong, expiryHeight.toLong, minFill)

    def paysLit: Boolean = lithosExecFeeLit > 0L

    /** The most fills this order can still take. */
    def fillsMax: Long = ((BigInt(left) + minFill - 1L) / minFill).toLong

    /** ERG one fill spends beside what it sells: its fee and, buying a token, the payout's box value. */
    def fillFeeErg: Long = Math.addExact(lithosExecFeeErg, if (tokenOut.isEmpty) 0L else PayoutBoxErg)

    /** ERG a fill of `fill` spends. */
    def fillErg(fill: Long): Long = Math.addExact(if (tokenIn.isEmpty) fill else 0L, fillFeeErg)

    /** The least ERG the box holds: what is left when selling ERG, every fill's fee ERG and the refund. */
    def requiredErg: Long =
      Math.addExact(Math.addExact(if (tokenIn.isEmpty) left else 0L, Math.multiplyExact(fillsMax, fillFeeErg)),
        PayoutBoxErg)

    /** The least tokens the box holds: what is left and every fill's LIT fee, one entry selling LIT. */
    def heldTokens(litId: ErgoId): Seq[Token] = {
      val litFees = Math.multiplyExact(fillsMax, lithosExecFeeLit)
      val sold = tokenIn.map(id => Token(id, if (id == litId) Math.addExact(left, litFees) else left)).toSeq
      if (paysLit && !tokenIn.contains(litId)) sold :+ Token(litId, litFees) else sold
    }

    /** Can a fill sell `fill`? At least the minimum fill, or all that is left. */
    def validFill(fill: Long): Boolean = fill > 0L && fill <= left && (fill >= minFill || fill == left)

    /** The least a fill of `fill` buys: `fill x limitOut / limitIn`, rounded up. It can exceed a Long. */
    def minOutBig(fill: Long): BigInt = (BigInt(fill) * limitOut + limitIn - 1) / limitIn

    /** [[minOutBig]] as a Long. Throws when it is larger than a Long can hold. */
    def minOutFor(fill: Long): Long = minOutBig(fill).bigInteger.longValueExact()

    /** Can a fill sell `fill`, and can a payout hold its minimum? */
    def fits(fill: Long): Boolean = validFill(fill) && minOutBig(fill).isValidLong

    /**
     * The largest fill that [[fits]]: all that is left, or else the most a fill can sell while its
     * minimum stays a Long. `ceil(f x limitOut / limitIn) <= M` exactly when `f x limitOut <= M x limitIn`.
     */
    def largestFittingFill: Option[Long] = {
      val cap = BigInt(Long.MaxValue) * limitIn / limitOut
      if (BigInt(left) <= cap) Some(left) else Some(cap.toLong).filter(fits)
    }

    /** One fill of `fill` as the order a settlement batch fills. */
    def fillTerms(fill: Long): LD2Orders.Terms =
      LD2Orders.Terms(tokenIn, tokenOut, fill, minOutFor(fill), maxDropBps, lithosExecFeeErg,
        publicExecFeeErg = 0L, fallbackHeight = 0, expiryHeight = expiryHeight, venues = venues,
        lithosExecFeeLit = lithosExecFeeLit)

    /** The successor's terms after a fill of `fill` at `height`. */
    def next(fill: Long, height: Int): LimitTerms =
      copy(left = left - fill, nextFillHeight = Math.addExact(height, minInterval))
  }

  /**
   * A parsed live limit order, set to sell `fill` in the next batch: all that is left until
   * [[withFill]] sizes it. `origin` is the first box's ID, which every payout and refund carries.
   */
  final case class LimitOrder(input: InputUTXO,
                              recipient: Contract,
                              cancelReg: ErgoValue[_],
                              limit: LimitTerms,
                              origin: Array[Byte],
                              litId: ErgoId,
                              fill: Long) extends LD2Orders.Fill {
    require(limit.validFill(fill), s"A limit fill must sell at least ${limit.minFill} or all ${limit.left} left")
    require(limit.fits(fill), s"A limit fill of $fill needs a minimum output larger than a Long")

    override lazy val terms: LD2Orders.Terms = limit.fillTerms(fill)

    override def fillableAt(height: Int): Boolean = height >= limit.nextFillHeight && height < limit.expiryHeight

    /** This order set to sell `amount` in its next fill. */
    def withFill(amount: Long): LimitOrder = copy(fill = amount)

    /** The least a fill can sell: the minimum fill, or all that is left when less. */
    def leastFill: Long = math.min(limit.minFill, limit.left)

    def lastFill: Boolean = fill == limit.left

    /**
     * Whether a fill could meet the limit at `onPair`'s previous-block quotes: the least fill quoted at
     * the limit by some listed venue. An order resting away from the price is skipped with this check
     * alone, unless orders on the other side could cross it at the midpoint.
     */
    def quotedAtLimit(onPair: Seq[LD2Settlement.Entry]): Boolean = {
      val probe = leastFill
      onPair.exists(e => e.quote(BigInt(probe), sellsCanonicalX) * limit.limitIn >= BigInt(probe) * limit.limitOut)
    }

    /**
     * Whether a fill crossed in full against the other side would meet the limit: `onPair`'s CoW midpoint
     * less the CoW fees. False with no midpoint, when nothing crosses.
     */
    def metAtMidpoint(params: LD2Settlement.Params, onPair: Seq[LD2Settlement.Entry]): Boolean = {
      val (refY, refX)  = LD2Settlement.midpoint(params, onPair)
      val (bought, sold) = if (sellsCanonicalX) (refY, refX) else (refX, refY)
      val feeTenthBps   = params.cowLpTenthBps + params.cowRollupTenthBps
      refX > 0 && refY > 0 &&
        bought * limit.limitIn * (100000L - feeTenthBps) >= sold * limit.limitOut * 100000L
    }

    /** Tokens the box keeps after this fill: all it held less what the fill sells and its LIT fee. */
    private def keptTokens: Seq[Token] = {
      val spent = scala.collection.mutable.LinkedHashMap.empty[ErgoId, Long]
      limit.tokenIn.foreach(id => spent.put(id, fill))
      if (limit.paysLit) spent.put(litId, spent.getOrElse(litId, 0L) + limit.lithosExecFeeLit)
      // A Token cannot hold zero, which a fill of all that is left leaves of the token it sells.
      input.tokens.flatMap { t =>
        val kept = Math.subtractExact(t.amount, spent.getOrElse(t.id, 0L))
        require(kept >= 0L, s"The limit order holds ${t.amount} of ${t.id}, less than its fill spends")
        if (kept > 0L) Some(Token(t.id, kept)) else None
      }
    }

    /** The successor after a fill at `height`, or on the last fill the refund of what is left. */
    override def carryOutputs(height: Int): Seq[UTXO] = {
      val value = Math.subtractExact(input.value, limit.fillErg(fill))
      if (lastFill) Seq(UTXO(recipient, value, keptTokens, Seq(bytes(origin))).setCreationHeight(height))
      else Seq(limitBox(input.contract, recipient, cancelReg, limit.next(fill, height), value, keptTokens, Some(origin))
        .setCreationHeight(height))
    }

    override def settleFill(singletonIdx: Int, payoutOutIdx: Int, carryOutIdx: Int): InputUTXO =
      input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(2.toByte, ErgoValue.of(payoutOutIdx))
        .withCtxVar(3.toByte, ErgoValue.of(carryOutIdx))
        .withCtxVar(4.toByte, ErgoValue.of(fill))

    /** The fill's payout: what it bought, and 0.001 ERG of the order's when buying a token. */
    override def settledPayout(bought: Long): UTXO = {
      require(bought >= terms.minOut, "Limit payout falls below the limit rate")
      limit.tokenOut match {
        case Some(outId) => UTXO(recipient, PayoutBoxErg, Seq(Token(outId, bought)), Seq(bytes(origin)))
        case None        => UTXO(recipient, bought, Seq.empty, Seq(bytes(origin)))
      }
    }
  }

  /**
   * A funded, cancellable limit order box: [[LimitTerms.requiredErg]] plus `extraErg`, which returns
   * in the last refund.
   */
  def fundLimit(scripts: LD2Scripts.Compiled,
                recipient: Contract,
                cancelProp: SigmaBoolean,
                terms: LimitTerms,
                extraErg: Long = 0L): UTXO = {
    require(extraErg >= 0L, "Extra ERG must be nonnegative")
    limitBox(scripts.streamOrder, recipient, ErgoValue.of(cancelProp), terms,
      Math.addExact(terms.requiredErg, extraErg), terms.heldTokens(scripts.protocol.litId), None)
  }

  private def limitBox(contract: Contract,
                       recipient: Contract,
                       cancel: ErgoValue[_],
                       terms: LimitTerms,
                       value: Long,
                       tokens: Seq[Token],
                       origin: Option[Array[Byte]]): UTXO = {
    val inBytes  = terms.tokenIn.fold(Array.emptyByteArray)(_.getBytes)
    val outBytes = terms.tokenOut.fold(Array.emptyByteArray)(_.getBytes)
    UTXO(
      contract = contract,
      value = value,
      tokens = tokens,
      registers = Seq(
        bytes(recipient.propBytes),
        byteColls(terms.venues.map(_.getBytes)),
        ErgoValue.of(Colls.fromArray(terms.fields), scalaLongType),
        ErgoValue.pairOf(bytes(inBytes), bytes(outBytes)),
        cancel
      ) ++ origin.map(bytes).toSeq
    )
  }

  /** Parse a live `LD2_StreamOrder` box of either kind: a [[Stream]] or a [[LimitOrder]]. */
  def parseAny(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[LD2Orders.Fill] =
    Try(input.parseCollReg[Long](2).size).flatMap { size =>
      if (size == 10) parseLimit(input, scripts) else parse(input, scripts)
    }

  /** The recipient, venues, terms, pair, cancel register and origin every `LD2_StreamOrder` box carries. */
  private def common(input: InputUTXO, scripts: LD2Scripts.Compiled)
  : (Contract, Vector[ErgoId], Array[Long], Option[ErgoId], Option[ErgoId], Array[Byte]) = {
    require(input.contract == scripts.streamOrder && (input.registers.size == 5 || input.registers.size == 6),
      "Invalid V2 stream")
    val recipientBytes = input.parseCollReg[Byte](0)
    val recipient      = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(recipientBytes))
    require(java.util.Arrays.equals(recipient.propBytes, recipientBytes), "Stream recipient script does not reserialize")
    val rawVenues = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
    require(rawVenues.nonEmpty && rawVenues.forall(_.length == 32), "Invalid V2 stream venue list")
    val raw = input.parseCollReg[Long](2)
    val (rawIn, rawOut) = input.parseReg[(Coll[Byte], Coll[Byte])](3)
    val inArr  = rawIn.toArray
    val outArr = rawOut.toArray
    require((inArr.isEmpty || inArr.length == 32) && (outArr.isEmpty || outArr.length == 32), "Invalid V2 stream pair")
    require(input.registers(4).getValue.isInstanceOf[sigma.SigmaProp], "Stream R8 must be a SigmaProp")
    val origin =
      if (input.registers.size == 6) input.parseCollReg[Byte](5)
      else input.id.getBytes
    require(origin.length == 32, "A stream's origin is a 32-byte box ID")
    (recipient, rawVenues.map(new ErgoId(_)), raw, if (inArr.isEmpty) None else Some(new ErgoId(inArr)),
      if (outArr.isEmpty) None else Some(new ErgoId(outArr)), origin)
  }

  /**
   * Parse and validate a live limit order box, set to sell all that is left, or the most one fill can
   * sell with a minimum output a Long holds. Fails when no fill's minimum fits: no payout can meet it.
   */
  def parseLimit(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[LimitOrder] = Try {
    val (recipient, venues, raw, tokenIn, tokenOut, origin) = common(input, scripts)
    require(raw.length == 10, "Invalid V2 limit order terms")
    val terms = LimitTerms(
      tokenIn = tokenIn,
      tokenOut = tokenOut,
      left = raw(0),
      limitOut = raw(1),
      limitIn = raw(5),
      minFill = raw(9),
      maxDropBps = raw(2),
      lithosExecFeeErg = raw(3),
      lithosExecFeeLit = raw(4),
      nextFillHeight = Math.toIntExact(raw(6)),
      minInterval = Math.toIntExact(raw(7)),
      expiryHeight = Math.toIntExact(raw(8)),
      venues = venues
    )
    // The box holds what the contract requires: what is left, every fill's LIT fee and ERG, and no other token.
    val litId = scripts.protocol.litId
    val held  = input.tokens.groupBy(_.id).map { case (id, ts) => id -> ts.map(t => BigInt(t.amount)).sum }
    val want  = terms.heldTokens(litId).map(t => t.id -> BigInt(t.amount)).toMap
    require(held.keySet.subsetOf(want.keySet) && want.forall { case (id, n) => held.getOrElse(id, BigInt(0)) >= n },
      "Limit order tokens do not cover what is left and its LIT fees")
    require(input.value >= terms.requiredErg, "Limit order ERG balance does not cover its fills")
    val fill = terms.largestFittingFill.getOrElse(
      throw new IllegalArgumentException("No fill of this limit order has a minimum output a Long can hold"))
    LimitOrder(input, recipient, input.registers(4), terms, origin, litId, fill)
  }

  /** Parse and validate a live `LD2_StreamOrder` input box against `scripts.streamOrder`. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Stream] = Try {
    val (recipient, venues, raw, tokenIn, tokenOut, origin) = common(input, scripts)
    require(raw.length == 9, "Invalid V2 stream terms")
    val rawVenues = venues

    val terms = Terms(
      tokenIn = tokenIn,
      tokenOut = tokenOut,
      chunkIn = raw(0),
      chunkMinOut = raw(1),
      maxDropBps = raw(2),
      lithosExecFeeErg = raw(3),
      lithosExecFeeLit = raw(4),
      chunksLeft = Math.toIntExact(raw(5)),
      nextFillHeight = Math.toIntExact(raw(6)),
      minInterval = Math.toIntExact(raw(7)),
      expiryHeight = Math.toIntExact(raw(8)),
      venues = rawVenues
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
             change: Address): UnsignedTransaction =
    expireBox(ctx, stream.input, stream.recipient, stream.origin, stream.stream.expiryHeight, funding, change)

  /** [[expire]] for a stream or a limit order. */
  def expireAny(ctx: BlockchainContext, order: LD2Orders.Fill, funding: Seq[InputUTXO], change: Address): UnsignedTransaction =
    order match {
      case s: Stream     => expire(ctx, s, funding, change)
      case l: LimitOrder => expireBox(ctx, l.input, l.recipient, l.origin, l.limit.expiryHeight, funding, change)
      case other         => throw new IllegalArgumentException(s"Not an LD2_StreamOrder box: ${other.input.id}")
    }

  private def expireBox(ctx: BlockchainContext, input: InputUTXO, recipient: Contract, origin: Array[Byte],
                        expiryHeight: Int, funding: Seq[InputUTXO], change: Address): UnsignedTransaction = {
    require(ctx.getHeight >= expiryHeight, "The order has not expired")
    val spent = input
      .withCtxVar(0.toByte, ErgoValue.of(ModeExpire))
      .withCtxVar(2.toByte, ErgoValue.of(0))
    val payout = UTXO(recipient, input.value, input.tokens, Seq(bytes(origin)))
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, change)
  }

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
