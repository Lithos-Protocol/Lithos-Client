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
   * `tokenIn` / `tokenOut` use `None` for ERG and `Some(id)` for a token.
   */
  final case class Terms(tokenIn: Option[ErgoId],
                         tokenOut: Option[ErgoId],
                         amountIn: Long,
                         minOut: Long,
                         maxDropBps: Long,
                         execFeeErg: Long,
                         execFeeLit: Long,
                         fallbackHeight: Int,
                         expiryHeight: Int,
                         venues: Vector[ErgoId]) {
    require(tokenIn != tokenOut, "Order input and output assets must be distinct")
    require(amountIn > 0L && minOut > 0L, "Order input and minimum output must be positive")
    require(maxDropBps >= 0L && maxDropBps <= 10000L, "maxDropBps must be between 0 and 10000")
    require(execFeeErg >= 0L && execFeeLit >= 0L, "Execution fees must be nonnegative")
    require(fallbackHeight >= 0 && expiryHeight > fallbackHeight, "Invalid order heights")
    require(venues.nonEmpty, "An order must name at least one venue")

    def fields: Array[Long] =
      Array(amountIn, minOut, maxDropBps, execFeeErg, execFeeLit, fallbackHeight.toLong, expiryHeight.toLong)

    def principalErg: Long = if (tokenIn.isEmpty) amountIn else 0L

    /** Canonical `(tokenX, tokenY)` pair bytes and whether this order sells canonical `tokenX`. */
    def canonicalSide: ((Array[Byte], Array[Byte]), Boolean) = {
      val inBytes  = LD2Settlement.canon(tokenIn)
      val outBytes = LD2Settlement.canon(tokenOut)
      if (LD2Settlement.canonical(inBytes, outBytes)) ((inBytes, outBytes), true)
      else ((outBytes, inBytes), false)
    }

    /** Tokens held by a properly funded order box, merging `tokenIn` and `execFeeLit` when selling LIT. */
    def fundedTokens(litId: ErgoId): Seq[Token] = {
      val sellsLit = tokenIn.contains(litId)
      if (sellsLit) {
        Seq(Token(litId, Math.addExact(amountIn, execFeeLit)))
      } else {
        tokenIn.map(Token(_, amountIn)).toSeq ++
          (if (execFeeLit > 0L) Seq(Token(litId, execFeeLit)) else Seq.empty)
      }
    }
  }

  /** Parsed live `LD2_Order` box. */
  final case class Order(input: InputUTXO, recipient: Contract, terms: Terms) {

    /** ERG returned to the recipient alongside bought assets on settlement or public fallback. */
    def refundErg: Long = Math.subtractExact(Math.subtractExact(input.value, terms.principalErg), terms.execFeeErg)

    /** Canonical `(tokenX, tokenY)` pair bytes. */
    def canonicalPair: (Array[Byte], Array[Byte]) = terms.canonicalSide._1

    /** True when this order sells canonical `tokenX` for canonical `tokenY`. */
    def sellsCanonicalX: Boolean = terms.canonicalSide._2

    /** Bind this order as a settlement fill (mode 0) beside singleton input `singletonIdx`. */
    def settleInput(singletonIdx: Int, payoutOutIdx: Int): InputUTXO =
      input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(2.toByte, ErgoValue.of(payoutOutIdx))

    /** Attributed payout box carrying `refundErg` plus `bought` units of `terms.tokenOut`. */
    def payoutBox(bought: Long): UTXO = {
      require(bought >= terms.minOut, "Order payout falls below minOut")
      terms.tokenOut match {
        case None =>
          UTXO(recipient, Math.addExact(refundErg, bought), Seq.empty, Seq(bytes(input.id.getBytes)))
        case Some(outId) =>
          UTXO(recipient, refundErg, Seq(Token(outId, bought)), Seq(bytes(input.id.getBytes)))
      }
    }
  }

  /** Build a funded, cancellable `LD2_Order` output box. */
  def fund(scripts: LD2Scripts.Compiled,
           recipient: Contract,
           cancelProp: SigmaBoolean,
           terms: Terms,
           refundErg: Long = Parameters.MinFee): UTXO = {
    require(refundErg >= Parameters.MinFee, "Order refundErg must cover a valid payout box")
    val totalErg = Math.addExact(terms.principalErg, Math.addExact(terms.execFeeErg, refundErg))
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
    val rawVenues      = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
    require(rawVenues.nonEmpty && rawVenues.forall(_.length == 32), "Invalid V2 order venue list")
    val venues = rawVenues.map(new ErgoId(_))

    val rawTerms = input.parseCollReg[Long](2)
    require(rawTerms.size == 7, "Invalid V2 order terms")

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
      execFeeErg = rawTerms(3),
      execFeeLit = rawTerms(4),
      fallbackHeight = Math.toIntExact(rawTerms(5)),
      expiryHeight = Math.toIntExact(rawTerms(6)),
      venues = venues
    )

    val litId      = scripts.protocol.litId
    val heldLit    = tokenSum(input, litId)
    val heldIn     = tokenIn.fold(0L)(tokenSum(input, _))
    val sellsLit   = tokenIn.contains(litId)
    val expectedLit = Math.addExact(terms.execFeeLit, if (sellsLit) terms.amountIn else 0L)
    require(
      input.tokens.forall(t => tokenIn.contains(t.id) || t.id == litId) &&
      heldLit == expectedLit &&
      (tokenIn.isEmpty || sellsLit || heldIn == terms.amountIn),
      "Order tokens do not match its declared input and LIT fee"
    )

    val refund = BigInt(input.value) - terms.principalErg - terms.execFeeErg
    require(refund >= Parameters.MinFee, "Order ERG balance is insufficient to fund a payout")

    Order(input, recipient, terms)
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
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout).buildTx(Parameters.MinFee, change)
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
    TxBuilder(ctx).setInputs((spent +: funding): _*).setOutputs(payout).buildTx(Parameters.MinFee, change)
  }

  /**
   * Build a public fallback fill (mode 3) against one authenticated V2 pool outside a Lithos block.
   *
   * Data inputs: `[0: emissionBox, 1: singletonBox]`.
   * Outputs: `[0: poolSuccessor, 1: orderPayout]`. Any execution fees above the miner fee return
   * to `change`.
   */
  def publicFallback(ctx: BlockchainContext,
                     order: Order,
                     pool: LD2Swaps.Pool,
                     emissionBox: InputUTXO,
                     singletonBox: InputUTXO,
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
      emissionDataIdx = 0,
      singletonDataIdx = 1
    ).get

    val orderInput = order.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeFallback))
      .withCtxVar(2.toByte, ErgoValue.of(1))
      .withCtxVar(3.toByte, ErgoValue.of(0))
      .withCtxVar(4.toByte, ErgoValue.of(1))

    val payout = order.payoutBox(poolPlan.outputAmount)
    TxBuilder(ctx)
      .setInputs((Seq(poolPlan.input, orderInput) ++ funding): _*)
      .setDataInputs(emissionBox, singletonBox)
      .setOutputs(poolPlan.successor, payout)
      .buildTx(Parameters.MinFee, change)
  }

  private def tokenSum(box: InputUTXO, tokenId: ErgoId): Long =
    box.tokens.foldLeft(0L)((sum, t) => if (t.id == tokenId) Math.addExact(sum, t.amount) else sum)

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
