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
 * Builders and parsers for all-or-nothing swap orders under `LD2_Order` (`LD2Scripts.Compiled.order`).
 *
 * One order script handles every pair (ERG/token and token/token). In Lithos blocks orders settle
 * inside batches built by [[LD2SettlementBuilder]]; outside Lithos blocks an order with a positive
 * `fallbackHeight` can execute publicly via [[publicFallback]].
 */
object LD2Orders {

  /** Mode codes passed in `CTX(0)` of `LD2_Order`. */
  final val ModeSettle: Byte   = 0
  final val ModeCancel: Byte   = 1
  final val ModeExpire: Byte   = 2
  final val ModeFallback: Byte = 3

  /**
   * Full-fill order terms. Heights are block heights and amounts are raw units.
   * `tokenIn` / `tokenOut` use `None` for ERG and `Some(id)` for a token. A settlement fill spends
   * the Lithos fees: `lithosExecFeeErg`, held to the ERG-only minimum when `lithosExecFeeLit` is 0
   * and to the LIT tier's ERG minimum otherwise, and the raw LIT `lithosExecFeeLit`, which goes to
   * the producer. A public fallback spends only `publicExecFeeErg`, which the executor takes, and
   * returns the LIT fee. Unspent ERG returns in the payout.
   */
  final case class Terms(tokenIn: Option[ErgoId],
                         tokenOut: Option[ErgoId],
                         amountIn: Long,
                         minOut: Long,
                         maxDropBps: Long,
                         lithosExecFeeErg: Long,
                         publicExecFeeErg: Long,
                         fallbackHeight: Int,
                         expiryHeight: Int,
                         venues: Vector[ErgoId],
                         lithosExecFeeLit: Long = 0L) {
    require(tokenIn != tokenOut, "Order input and output assets must be distinct")
    require(amountIn > 0L && minOut > 0L, "Order input and minimum output must be positive")
    require(maxDropBps >= 0L && maxDropBps <= 10000L, "maxDropBps must be between 0 and 10000")
    require(lithosExecFeeErg >= 0L && publicExecFeeErg >= 0L && lithosExecFeeLit >= 0L, "Execution fees must be nonnegative")
    require(fallbackHeight >= 0 && expiryHeight > fallbackHeight, "Invalid order heights")
    require(venues.nonEmpty, "An order must name at least one venue")

    def fields: Array[Long] =
      Array(amountIn, minOut, maxDropBps, lithosExecFeeErg, lithosExecFeeLit, publicExecFeeErg,
        fallbackHeight.toLong, expiryHeight.toLong)

    /** Does this order pay its Lithos fee partly in LIT? */
    def paysLit: Boolean = lithosExecFeeLit > 0L

    /** Does this order's Lithos fee meet its tier's minimums under `params`, given the listed venues? */
    def feeTierMet(params: LD2Settlement.Params, listed: Seq[LD2Settlement.Entry], litId: ErgoId): Boolean =
      if (paysLit) lithosExecFeeErg >= params.minLitTierErg &&
        LD2Settlement.litFeeValid(params, listed, litId.getBytes, lithosExecFeeLit)
      else lithosExecFeeErg >= params.minLithosFeeErg

    def principalErg: Long = if (tokenIn.isEmpty) amountIn else 0L

    /** The larger fee, the most a fill can spend. */
    def maxExecFeeErg: Long = math.max(lithosExecFeeErg, publicExecFeeErg)

    /** Canonical `(tokenX, tokenY)` pair bytes and whether this order sells canonical `tokenX`. */
    def canonicalSide: ((Array[Byte], Array[Byte]), Boolean) = {
      val inBytes  = LD2Settlement.canon(tokenIn)
      val outBytes = LD2Settlement.canon(tokenOut)
      if (LD2Settlement.canonical(inBytes, outBytes)) ((inBytes, outBytes), true)
      else ((outBytes, inBytes), false)
    }

    /**
     * Tokens held by a properly funded order box: the sold token, none when selling ERG, and the LIT
     * fee. Selling LIT, one entry holds the amount and the fee.
     */
    def fundedTokens(litId: ErgoId): Seq[Token] = {
      val sold = tokenIn.map(id => Token(id, if (id == litId) Math.addExact(amountIn, lithosExecFeeLit) else amountIn)).toSeq
      if (paysLit && !tokenIn.contains(litId)) sold :+ Token(litId, lithosExecFeeLit) else sold
    }
  }

  /**
   * An input a settlement batch fills as an order: an `LD2_Order`, or one chunk of an
   * `LD2_StreamOrder`. `terms` are what this fill sells and is held to, read by the logic from R6
   * indices 0 to 4 and R7 alike. A fill may leave carry outputs beside its payout, such as a
   * stream's successor; the builder places them after every payout.
   */
  trait Fill {
    def input: InputUTXO
    def terms: Terms
    def litId: ErgoId

    /** Canonical `(tokenX, tokenY)` pair bytes. */
    def canonicalPair: (Array[Byte], Array[Byte]) = terms.canonicalSide._1

    /** True when this fill sells canonical `tokenX` for canonical `tokenY`. */
    def sellsCanonicalX: Boolean = terms.canonicalSide._2

    /** Can this fill settle in a Lithos block under these parameters and venues? */
    def settles(params: LD2Settlement.Params, listed: Seq[LD2Settlement.Entry]): Boolean =
      terms.feeTierMet(params, listed, litId)

    /** Can this fill settle in a batch at `height`? */
    def fillableAt(height: Int): Boolean = height < terms.expiryHeight

    /** Outputs this fill leaves beside its payout, in order. */
    def carryOutputs(height: Int): Seq[UTXO] = Seq.empty

    /**
     * Bind this input as a settlement fill (mode 0) beside singleton input `singletonIdx`, paying
     * out at `payoutOutIdx`, with its carry outputs from `carryOutIdx` on.
     */
    def settleFill(singletonIdx: Int, payoutOutIdx: Int, carryOutIdx: Int): InputUTXO

    /** The payout box of a settlement fill that bought `bought` units of `terms.tokenOut`. */
    def settledPayout(bought: Long): UTXO
  }

  /** Parsed live `LD2_Order` box. `litId` is the network's LIT, which a LIT fee is paid in. */
  final case class Order(input: InputUTXO, recipient: Contract, terms: Terms, litId: ErgoId) extends Fill {

    /** ERG returned to the recipient alongside bought assets on a settlement fill. */
    def refundErg: Long = refundErgFor(publicFill = false)

    /** ERG returned to the recipient on a settlement fill (`publicFill = false`) or a public fallback. */
    def refundErgFor(publicFill: Boolean): Long =
      Math.subtractExact(Math.subtractExact(input.value, terms.principalErg),
        if (publicFill) terms.publicExecFeeErg else terms.lithosExecFeeErg)

    /**
     * Raw `tokenOut` in the payout box that this order held before it filled: buying ERG, the refund;
     * buying LIT, the LIT fee a public fill returns.
     */
    def ownFundsInPayout(publicFill: Boolean): Long = terms.tokenOut match {
      case None                                  => refundErgFor(publicFill)
      case Some(id) if id == litId && publicFill => terms.lithosExecFeeLit
      case _                                     => 0L
    }

    /** Bind this order as a settlement fill (mode 0) beside singleton input `singletonIdx`. */
    def settleInput(singletonIdx: Int, payoutOutIdx: Int): InputUTXO =
      input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(2.toByte, ErgoValue.of(payoutOutIdx))

    override def settleFill(singletonIdx: Int, payoutOutIdx: Int, carryOutIdx: Int): InputUTXO =
      settleInput(singletonIdx, payoutOutIdx)

    override def settledPayout(bought: Long): UTXO = payoutBox(bought)

    /**
     * Attributed payout box carrying the fill's refund plus `bought` units of `terms.tokenOut`. A
     * public fill also returns the LIT fee, merged into the bought LIT when the order buys LIT.
     */
    def payoutBox(bought: Long, publicFill: Boolean = false): UTXO = {
      require(bought >= terms.minOut, "Order payout falls below minOut")
      val refund   = refundErgFor(publicFill)
      val litBack  = if (publicFill) terms.lithosExecFeeLit else 0L
      val tag      = Seq(bytes(input.id.getBytes))
      val boughtTokens = terms.tokenOut match {
        case Some(outId) if outId == litId => Seq(Token(outId, Math.addExact(bought, litBack)))
        case Some(outId)                   => Seq(Token(outId, bought))
        case None                          => Seq.empty
      }
      val litTokens = if (litBack > 0L && !terms.tokenOut.contains(litId)) Seq(Token(litId, litBack)) else Seq.empty
      val ergOut = if (terms.tokenOut.isEmpty) Math.addExact(refund, bought) else refund
      UTXO(recipient, ergOut, boughtTokens ++ litTokens, tag)
    }
  }

  /**
   * Build a funded, cancellable `LD2_Order` output box: the sold amount, the larger execution fee
   * and `refundErg` for the payout box.
   */
  def fund(scripts: LD2Scripts.Compiled,
           recipient: Contract,
           cancelProp: SigmaBoolean,
           terms: Terms,
           refundErg: Long = Parameters.MinFee): UTXO = {
    require(refundErg >= Parameters.MinFee, "Order refundErg must cover a valid payout box")
    val totalErg = Math.addExact(terms.principalErg, Math.addExact(terms.maxExecFeeErg, refundErg))
    val inBytes  = terms.tokenIn.fold(Array.emptyByteArray)(_.getBytes)
    val outBytes = terms.tokenOut.fold(Array.emptyByteArray)(_.getBytes)
    UTXO(
      contract = scripts.order,
      value = totalErg,
      tokens = terms.fundedTokens(scripts.protocol.litId),
      registers = Seq(
        bytes(recipient.propBytes),
        byteColls(terms.venues.map(_.getBytes)),
        ErgoValue.of(Colls.fromArray(terms.fields), scalaLongType),
        ErgoValue.pairOf(bytes(inBytes), bytes(outBytes)),
        ErgoValue.of(cancelProp)
      )
    )
  }

  /** Parse and validate a live `LD2_Order` input box against `scripts.order`. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Order] = Try {
    require(input.contract == scripts.order && input.registers.size == 5, "Invalid V2 order")

    val recipientBytes = input.parseCollReg[Byte](0)
    val recipient      = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(recipientBytes))
    require(java.util.Arrays.equals(recipient.propBytes, recipientBytes), "Order recipient script does not reserialize")
    val rawVenues      = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
    require(rawVenues.nonEmpty && rawVenues.forall(_.length == 32), "Invalid V2 order venue list")
    val venues = rawVenues.map(new ErgoId(_))

    val rawTerms = input.parseCollReg[Long](2)
    require(rawTerms.size == 8, "Invalid V2 order terms")

    val (rawIn, rawOut) = input.parseReg[(Coll[Byte], Coll[Byte])](3)
    val inArr  = rawIn.toArray
    val outArr = rawOut.toArray
    require((inArr.isEmpty || inArr.length == 32) && (outArr.isEmpty || outArr.length == 32), "Invalid V2 order pair")
    val tokenIn  = if (inArr.isEmpty) None else Some(new ErgoId(inArr))
    val tokenOut = if (outArr.isEmpty) None else Some(new ErgoId(outArr))

    val terms = Terms(
      tokenIn = tokenIn,
      tokenOut = tokenOut,
      amountIn = rawTerms(0),
      minOut = rawTerms(1),
      maxDropBps = rawTerms(2),
      lithosExecFeeErg = rawTerms(3),
      lithosExecFeeLit = rawTerms(4),
      publicExecFeeErg = rawTerms(5),
      fallbackHeight = Math.toIntExact(rawTerms(6)),
      expiryHeight = Math.toIntExact(rawTerms(7)),
      venues = venues
    )

    // The box holds what the contract requires: the sold token and the LIT fee, nothing else.
    val litId = scripts.protocol.litId
    val held  = input.tokens.groupBy(_.id).map { case (id, ts) => id -> ts.map(t => BigInt(t.amount)).sum }
    val want  = terms.fundedTokens(litId).map(t => t.id -> BigInt(t.amount)).toMap
    require(held == want, "Order tokens do not match its declared input and LIT fee")

    val refund = BigInt(input.value) - terms.principalErg - terms.maxExecFeeErg
    require(refund >= Parameters.MinFee, "Order ERG balance is insufficient to fund a payout")

    Order(input, recipient, terms, litId)
  }

  /**
   * Build an owner cancellation transaction (mode 1). Works on any `LD2_Order` box whose `R8`
   * cancellation proposition this wallet can sign, even if the box's other fields are malformed.
   */
  def cancel(ctx: BlockchainContext,
             orderInput: InputUTXO,
             recipient: Contract,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    val spent  = orderInput.withCtxVar(0.toByte, ErgoValue.of(ModeCancel))
    val payout = UTXO(recipient, orderInput.value, orderInput.tokens, Seq(bytes(orderInput.id.getBytes)))
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, change)
  }

  /** Build a permissionless full refund after `expiryHeight` (mode 2). The caller funds the miner fee. */
  def expire(ctx: BlockchainContext,
             order: Order,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    require(ctx.getHeight >= order.terms.expiryHeight, "The order has not expired")
    val spent = order.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeExpire))
      .withCtxVar(2.toByte, ErgoValue.of(0))
    val payout = UTXO(order.recipient, order.input.value, order.input.tokens, Seq(bytes(order.input.id.getBytes)))
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, change)
  }

  /**
   * Build a public fallback fill (mode 3) against one authenticated V2 pool outside a Lithos block.
   *
   * Data inputs: the gate's, `[emission, singleton, queue...]`.
   * Outputs: `[0: poolSuccessor, 1: orderPayout, 2: minerFee]`. The executor keeps the public
   * execution fee, less the miner fee, in `change`; every other nanoERG of the order returns in
   * the payout.
   */
  def publicFallback(ctx: BlockchainContext,
                     order: Order,
                     pool: LD2Swaps.Pool,
                     gate: LD2PublicGate,
                     funding: Seq[InputUTXO],
                     change: Address): Try[UnsignedTransaction] = Try {
    val terms  = order.terms
    val height = ctx.getHeight
    require(terms.fallbackHeight > 0 && height >= terms.fallbackHeight && height < terms.expiryHeight,
      "Order is unavailable for public fallback at this height")

    val xIn =
      if (order.terms.tokenIn == pool.tokenX && order.terms.tokenOut.contains(pool.tokenY)) true
      else if (order.terms.tokenIn.contains(pool.tokenY) && order.terms.tokenOut == pool.tokenX) false
      else throw new IllegalArgumentException("Pool pair does not match order pair")

    val poolPlan = pool.publicSwap(
      amount = terms.amountIn,
      xIn = xIn,
      minOut = terms.minOut,
      successor = 0,
      gate = gate
    ).get

    val orderInput = order.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeFallback))
      .withCtxVar(2.toByte, ErgoValue.of(1))
      .withCtxVar(3.toByte, ErgoValue.of(gate.emissionIdx))
      .withCtxVar(4.toByte, ErgoValue.of(gate.singletonIdx))
      .withCtxVar(5.toByte, gate.queueVar)

    val payout = order.payoutBox(poolPlan.outputAmount, publicFill = true)
    TxBuilder(ctx)
      .setInputs((Seq(poolPlan.input, orderInput) ++ funding): _*)
      .setDataInputs(gate.dataInputs: _*)
      .setOutputs(poolPlan.successor, payout, UTXO.feeBox(Parameters.MinFee))
      .buildTx(0L, change)
  }

  /**
   * Build a public fallback fill (mode 3) routed across up to [[LD2Routes.MaxPools]] authenticated
   * V2 pools sharing the order's pair outside a Lithos block.
   *
   * Pool successors occupy outputs `0 .. legs.size - 1`, followed by the order payout at `legs.size`
   * and the explicit miner fee box at `legs.size + 1`.
   */
  def publicFallbackRouted(ctx: BlockchainContext,
                           order: Order,
                           legs: Vector[LD2Routes.Leg],
                           xIn: Boolean,
                           gate: LD2PublicGate,
                           funding: Seq[InputUTXO],
                           change: Address): Try[UnsignedTransaction] = Try {
    require(legs.nonEmpty, "Routed public fallback requires at least one pool leg")
    if (legs.size == 1) return publicFallback(ctx, order, legs.head.pool, gate, funding, change)

    val terms  = order.terms
    val height = ctx.getHeight
    require(terms.fallbackHeight > 0 && height >= terms.fallbackHeight && height < terms.expiryHeight,
      "Order is unavailable for public fallback at this height")
    require(legs.map(_.in).sum == terms.amountIn, "Route legs must sum to the order's exact input amount")
    val totalOut = LD2Routes.total(legs)
    require(totalOut.isValidLong && totalOut.toLong >= terms.minOut, "Routed public quote falls below minOut")

    val swapPlans = legs.zipWithIndex.map { case (leg, outIdx) =>
      leg.pool.publicSwap(amount = leg.in, xIn = xIn, minOut = leg.out, successor = outIdx, gate = gate).get
    }
    val orderInput = order.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeFallback))
      .withCtxVar(2.toByte, ErgoValue.of(legs.size))
      .withCtxVar(3.toByte, ErgoValue.of(gate.emissionIdx))
      .withCtxVar(4.toByte, ErgoValue.of(gate.singletonIdx))
      .withCtxVar(5.toByte, gate.queueVar)

    val payout = order.payoutBox(totalOut.toLong, publicFill = true)
    TxBuilder(ctx)
      .setInputs((swapPlans.map(_.input) ++ Seq(orderInput) ++ funding): _*)
      .setDataInputs(gate.dataInputs: _*)
      .setOutputs((swapPlans.map(_.successor) :+ payout :+ UTXO.feeBox(Parameters.MinFee)): _*)
      .buildTx(0L, change)
  }

  private def tokenSum(box: InputUTXO, tokenId: ErgoId): Long =
    box.tokens.foldLeft(0L)((sum, t) => if (t.id == tokenId) Math.addExact(sum, t.amount) else sum)

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
