package contracts.specs.lithosdex

import org.ergoplatform.appkit._
import lithosdex.v2.LD2Settlement
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.math.BigInteger

/** The rollup fee box, the fee auction, and every order mode. */
class LD2SettlementPeripherySpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg

  private case class Block(ctx: BlockchainContext) {
    val height: Int = ctx.getHeight
    val lender: ErgoProver = miner(ctx)
    val outsider: ErgoProver = proverWith(ctx, otherSecret)
    val trader: ErgoProver = proverWith(ctx, funderSecret)
    val producer: ErgoProver = proverWith(ctx, BigInteger.valueOf(4004L))
    val gate: Contract = v2(ctx).protocol.gate
    val holdingScript: Contract = contractOf(producer)

    val beacon: InputUTXO = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5)
    val config: InputUTXO = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
      Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32)
    val holdingBox: UTXO = UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
      Seq(longs(height, height, 0L), bytes(Array.fill[Byte](32)(3)))).setCreationHeight(height - 1)
    val emission: InputUTXO = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32)

    def funding(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(trader), value, tokens), ctx, 0, "73" * 32)
  }

  // ─── rollup fee box ────────────────────────────────────────────────────────────────────

  private def feeBox(ctx: BlockchainContext, value: Long, tokens: Seq[Token] = Seq.empty): UTXO =
    UTXO(v2(ctx).rollupFeeBox, value, tokens)

  private def grouped(input: InputUTXO, op: Byte, coordinator: Int, vars: (Int, Int)*): InputUTXO =
    vars.foldLeft(input.withCtxVar(0.toByte, ErgoValue.of(op)).withCtxVar(1.toByte, ErgoValue.of(coordinator))) {
      case (box, (key, value)) => box.withCtxVar(key.toByte, ErgoValue.of(value))
    }

  property("Settle pays ERG-only fee boxes into the current Holding") {
    withCtx { ctx =>
      val b = Block(ctx)
      val holding = inputAt(b.holdingBox, ctx, 0)
      def fees(op: Byte) = Seq(feeBox(ctx, erg), feeBox(ctx, 2L * erg)).zipWithIndex.map { case (fee, i) =>
        grouped(inputAt(fee, ctx, i, "79" * 32), op, 1, 3 -> 0, 4 -> 1)
      }
      def settle(feeInputs: Seq[InputUTXO], added: Long, into: InputUTXO = holding) =
        TxBuilder(ctx).setInputs((into +: feeInputs) :+ inputAt(UTXO(b.holdingScript, erg), ctx, 7, "7c" * 32): _*)
          .setDataInputs(b.beacon, b.config)
          .setOutputs(b.holdingBox.addValue(added).setCreationHeight(b.height)).buildTx(Parameters.MinFee, b.producer.getAddress)
      accepts(b.producer, settle(fees(0), 3L * erg))
      rejectsAtSigning(b.producer, settle(fees(0), 2L * erg))
      // A second Holding-script output of the genesis transaction cannot take the fees.
      rejectsAtSigning(b.producer, settle(fees(0), 3L * erg, into = inputAt(b.holdingBox, ctx, 6)))
    }
  }

  property("Merge combines ERG-only fee boxes into one, conserving every nanoERG, and takes no token") {
    withCtx { ctx =>
      val b = Block(ctx)
      val holding = inputAt(b.holdingBox, ctx, 0)
      def fees(boxes: Seq[UTXO]) = boxes.zipWithIndex.map { case (box, i) =>
        grouped(inputAt(box, ctx, i, "79" * 32), 1, 0, 2 -> 0, 3 -> 0, 4 -> 1, 5 -> 2)
      }
      def merge(inputs: Seq[InputUTXO], out: UTXO, readHolding: InputUTXO = holding) =
        TxBuilder(ctx).setInputs(inputs: _*).setDataInputs(b.beacon, b.config, readHolding)
          .setOutputs(out).buildTx(0L, b.producer.getAddress)
      val two = Seq(feeBox(ctx, erg), feeBox(ctx, 2L * erg))
      accepts(b.producer, merge(fees(two), feeBox(ctx, 3L * erg)))
      rejectsAtSigning(b.producer, merge(fees(two), feeBox(ctx, 3L * erg), readHolding = inputAt(b.holdingBox, ctx, 6)))
      rejectsAtSigning(b.producer, merge(fees(two), feeBox(ctx, 3L * erg - Parameters.MinFee)))
      rejectsAtSigning(b.producer, merge(fees(two) :+ b.funding(erg), feeBox(ctx, 4L * erg)))
      // A fee box holding a token, which no settlement makes, merges with nothing.
      rejectsAtSigning(b.producer, merge(fees(Seq(feeBox(ctx, erg, Seq(Token(tokenA, 10L))), feeBox(ctx, 2L * erg))),
        feeBox(ctx, 3L * erg, Seq(Token(tokenA, 10L)))))
    }
  }

  property("No op releases a fee box to a settlement") {
    withCtx { ctx =>
      val b = Block(ctx)
      val singleton = singletonInput(ctx, 0)
      val released = inputAt(feeBox(ctx, erg), ctx, 1, "79" * 32)
        .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      rejectsAtSigning(b.producer, buildAt(ctx, b.height, Seq(singleton, released),
        Seq(singleton.toUTXO, UTXO(contractOf(b.producer), erg / 2)), b.producer.getAddress))
    }
  }

  // ─── fee auctions ──────────────────────────────────────────────────────────────────────

  /** An auction of `amount` of `token` with `terms`, holding the minimum box value. */
  private def auction(ctx: BlockchainContext, terms: Seq[Long], index: Int, token: ErgoId = litId,
                      amount: Long = 5L * erg): InputUTXO =
    inputAt(UTXO(v2(ctx).feeAuction, Parameters.MinFee, Seq(Token(token, amount)), Seq(longs(terms: _*))),
      ctx, index, "7d" * 32)

  /** Bind `auctions` as one batch buy from input 0, paying out at output 0. */
  private def bound(auctions: Seq[InputUTXO]): Seq[InputUTXO] =
    auctions.zipWithIndex.map { case (a, i) =>
      val first = a.withCtxVar(0.toByte, ErgoValue.of(0))
      if (i == 0) first.withCtxVar(1.toByte, ErgoValue.of(0)) else first
    }

  /** A batch buy at `height`: the auctions, then the buyer's ERG; the payout first, the tokens to the buyer. */
  private def buy(b: Block, height: Int, auctions: Seq[InputUTXO], paid: Long, payoutTokens: Seq[Token] = Seq.empty,
                  tag: Option[ErgoId] = None): UnsignedTransaction = {
    val payout = UTXO(v2(b.ctx).rollupFeeBox, paid, payoutTokens,
      Seq(bytes(tag.getOrElse(auctions.head.id).getBytes)))
    buildAt(b.ctx, height, bound(auctions) :+ b.funding(20L * erg, Seq(Token(tokenA, 1L))),
      Seq(payout, UTXO(contractOf(b.trader), Parameters.MinFee, auctions.flatMap(_.tokens))), b.trader.getAddress)
  }

  private def price(terms: Seq[Long], height: Int): Long = LD2Settlement.auctionPrice(terms, height).get.toLong

  property("A buy pays the auction's price and its ERG into one ERG-only fee box tagged with the coordinator") {
    withCtx { ctx =>
      val b = Block(ctx)
      val terms = Seq(erg, b.height - 20L, 15L, 4L)
      val a = auction(ctx, terms, 0)
      val owed = price(terms, b.height) + Parameters.MinFee
      assert(price(terms, b.height) == erg / 2 * 25 / 30, "one halving in, a third of the way down the next")
      accepts(b.trader, buy(b, b.height, Seq(a), owed))
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a), owed - 1))
      // A payout holding a token is not a fee box CandidateTopUp can settle.
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a), owed, payoutTokens = Seq(Token(tokenA, 1L))))
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a), owed, tag = Some(tokenA)))
    }
  }

  property("An auction cannot be bought in the block that made it") {
    withCtx { ctx =>
      val b = Block(ctx)
      val terms = Seq(erg, b.height.toLong, 15L, 4L)
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(auction(ctx, terms, 0)), erg + Parameters.MinFee))
      accepts(b.trader, buy(b, b.height + 1, Seq(auction(ctx, terms, 0)), price(terms, b.height + 1) + Parameters.MinFee))
    }
  }

  property("From its last halving an auction costs only its own ERG") {
    withCtx { ctx =>
      val b = Block(ctx)
      val terms = Seq(erg, b.height - 60L, 15L, 4L)
      assert(price(terms, b.height) == 0L)
      accepts(b.trader, buy(b, b.height, Seq(auction(ctx, terms, 0)), Parameters.MinFee))
    }
  }

  property("A batch buy pays every auction's price: a fake auction with a negative price offsets nothing") {
    withCtx { ctx =>
      val b = Block(ctx)
      val real = Seq(erg, b.height - 1L, 15L, 4L)
      val realPrice = price(real, b.height)
      val a = auction(ctx, real, 0)
      val other = auction(ctx, real, 1, tokenA)
      accepts(b.trader, buy(b, b.height, Seq(a, other), 2L * (realPrice + Parameters.MinFee)))
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a, other), 2L * Parameters.MinFee + realPrice))
      // The buyer's own box under the auction script, priced at minus the real one's price.
      val fake = auction(ctx, Seq(-erg, b.height - 1L, 15L, 4L), 1, tokenA, 1L)
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a, fake), 2L * Parameters.MinFee))
      // Malformed terms the same way: halving every 0 blocks, or more halvings than the table holds.
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a, auction(ctx, Seq(erg, b.height - 1L, 0L, 4L), 1, tokenA, 1L)),
        2L * Parameters.MinFee + realPrice))
      rejectsAtSigning(b.trader, buy(b, b.height, Seq(a, auction(ctx, Seq(erg, b.height - 1L, 15L, 26L), 1, tokenA, 1L)),
        2L * Parameters.MinFee + realPrice + price(Seq(erg, b.height - 1L, 15L, 25L), b.height)))
    }
  }

  // ─── orders ────────────────────────────────────────────────────────────────────────────

  private val amountIn = 10L * erg
  private val minOut = 19L * erg
  private val lithosFee = LD2Settlement.Params().minLithosFeeErg
  private val publicFee = 3000000L
  private val refund = 2000000L

  private def terms(b: Block, fallback: Int = 1, expiry: Int = 1000000, lithos: Long = lithosFee,
                    public: Long = publicFee, litFee: Long = 0L): Seq[Long] =
    Seq(amountIn, minOut, 100L, lithos, litFee, public, fallback.toLong, expiry.toLong)

  private def order(b: Block, value: Long, tokens: Seq[Token], terms: Seq[Long],
                    tokenIn: Array[Byte] = Array.emptyByteArray, tokenOut: Array[Byte] = litId.getBytes): UTXO =
    UTXO(v2(b.ctx).order, value, tokens, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(Seq(poolNft.getBytes)), longs(terms: _*),
      ErgoValue.pairOf(bytes(tokenIn), bytes(tokenOut)), ErgoValue.of(b.trader.getAddress.getSigmaBoolean)))

  /** An ERG seller funded with the larger of its two fees and the refund. */
  private def ergOrder(b: Block, extra: Seq[Token] = Seq.empty, fallback: Int = 1, expiry: Int = 1000000): InputUTXO =
    inputAt(order(b, amountIn + math.max(lithosFee, publicFee) + refund, extra, terms(b, fallback, expiry)), b.ctx, 1, "7a" * 32)

  private def payout(b: Block, of: InputUTXO, value: Long, tokens: Seq[Token]): UTXO =
    UTXO(contractOf(b.trader), value, tokens, Seq(bytes(of.id.getBytes)))

  /** A settlement fill: the stand-in singleton at input 0, the order at 1, its payout at output 1. */
  private def settleFill(b: Block, o: InputUTXO, paid: UTXO, singletonOp: Byte = 0): UnsignedTransaction = {
    val singleton = singletonInput(b.ctx, 0, singletonOp)
    val filled = o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(1))
    buildMined(b.ctx, b.lender, Seq(singleton, filled, b.funding(30L * erg, Seq(Token(litId, 100L * erg)))),
      Seq(singleton.toUTXO, paid), b.outsider.getAddress)
  }

  property("A settlement fill pays the recipient at least minOut and every nanoERG but the Lithos fee") {
    withCtx { ctx =>
      val b = Block(ctx)
      val o = ergOrder(b)
      accepts(b.trader, settleFill(b, o, payout(b, o, refund, Seq(Token(litId, minOut)))))
      rejectsAtSigning(b.trader, settleFill(b, o, payout(b, o, refund, Seq(Token(litId, minOut - 1)))))
      rejectsAtSigning(b.trader, settleFill(b, o, payout(b, o, refund - 1, Seq(Token(litId, minOut)))))
      rejectsAtSigning(b.trader, settleFill(b, o, payout(b, o, refund, Seq(Token(litId, minOut))).copy(
        registers = Seq(bytes(Array.fill[Byte](32)(5))))))
      rejectsAtSigning(b.trader, settleFill(b, o, payout(b, o, refund, Seq(Token(litId, minOut))).copy(
        contract = contractOf(b.outsider))))
      rejectsAtSigning(b.trader, settleFill(b, o, payout(b, o, refund, Seq(Token(litId, minOut))), singletonOp = 1))
    }
  }

  property("An order holds only the token it sells: no LIT it does not sell, no other token") {
    withCtx { ctx =>
      val b = Block(ctx)
      val withLit = ergOrder(b, extra = Seq(Token(litId, 5L)))
      rejectsAtSigning(b.trader, settleFill(b, withLit, payout(b, withLit, refund, Seq(Token(litId, minOut + 5L)))))
      val padded = ergOrder(b, extra = Seq(Token(tokenA, 1L)))
      rejectsAtSigning(b.trader, settleFill(b, padded, payout(b, padded, refund, Seq(Token(litId, minOut), Token(tokenA, 1L)))))
    }
  }

  property("A token-selling order counts the bought ERG above the refund") {
    withCtx { ctx =>
      val b = Block(ctx)
      val sell = inputAt(order(b, lithosFee + refund, Seq(Token(litId, amountIn)), terms(b, public = 0L),
        litId.getBytes, Array.emptyByteArray), ctx, 1, "7a" * 32)
      accepts(b.trader, settleFill(b, sell, payout(b, sell, refund + minOut, Seq.empty)))
      rejectsAtSigning(b.trader, settleFill(b, sell, payout(b, sell, refund + minOut - 1, Seq.empty)))
    }
  }

  property("Cancel needs the cancel key") {
    withCtx { ctx =>
      val b = Block(ctx)
      val o = ergOrder(b).withCtxVar(0.toByte, ErgoValue.of(1.toByte))
      def cancel(signer: ErgoProver) =
        build(ctx, Seq(o, inputAt(UTXO(contractOf(signer), erg), ctx, 2, "7b" * 32)),
          Seq(UTXO(contractOf(signer), erg)), signer.getAddress)
      accepts(b.trader, cancel(b.trader))
      rejectsAtSigning(b.outsider, cancel(b.outsider))
    }
  }

  property("A malformed order can still be cancelled by its cancel key") {
    withCtx { ctx =>
      val b = Block(ctx)
      val key = ErgoValue.of(b.trader.getAddress.getSigmaBoolean)
      // Every register but R8 has the wrong type, so no other mode could ever spend it.
      val malformed = UTXO(v2(ctx).order, amountIn + lithosFee + refund, Seq.empty, Seq(
        key, longs(1L), bytes(Array.fill[Byte](4)(1)), bytes(litId.getBytes), key))
      val o = inputAt(malformed, ctx, 1, "7a" * 32).withCtxVar(0.toByte, ErgoValue.of(1.toByte))
      def cancel(signer: ErgoProver) =
        build(ctx, Seq(o, inputAt(UTXO(contractOf(signer), erg), ctx, 2, "7b" * 32)),
          Seq(UTXO(contractOf(signer), erg)), signer.getAddress)
      accepts(b.trader, cancel(b.trader))
      rejectsAtSigning(b.outsider, cancel(b.outsider))
    }
  }

  property("Expiry returns everything to the recipient, and only once expired") {
    withCtx { ctx =>
      val b = Block(ctx)
      val expiry = b.height + 10
      val o = ergOrder(b, expiry = expiry)
      val refunding = o.withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
      def expire(at: Int, back: UTXO) =
        buildAt(ctx, at, Seq(refunding, b.funding(erg)), Seq(back), b.outsider.getAddress)
      val whole = payout(b, o, o.value, o.tokens)
      accepts(b.trader, expire(expiry, whole))
      rejectsAtSigning(b.trader, expire(expiry - 1, whole))
      rejectsAtSigning(b.trader, expire(expiry, whole.copy(value = o.value - 1)))
    }
  }

  /**
   * A public fallback fill mined by `minedBy`, proving `queued` against an emission box whose queue
   * holds `queueLength` lenders. Data inputs: emission, singleton, then the queue boxes passed.
   */
  private def fallbackFill(b: Block, o: InputUTXO, minedBy: ErgoProver, excluded: Seq[Array[Byte]] = Seq.empty,
                           queueLength: Int = 0, queued: Seq[(ErgoProver, Int)] = Seq.empty, refundPaid: Long = -1L,
                           paidTokens: Seq[Token] = Seq(Token(litId, minOut))): UnsignedTransaction = {
    val ctx = b.ctx
    val emission = inputAt(emissionBox(ctx, Seq(entryOf(b.lender)), tail = queueLength.toLong), ctx, 0, "72" * 32)
    val queue = queued.map { case (lender, position) =>
      inputAt(queueBox(ctx, lender, position.toLong), ctx, position, "7e" * 32)
    }
    val filling = o.withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
      .withCtxVar(3.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, ErgoValue.of(1))
      .withCtxVar(5.toByte, queueVar(queue.indices.map(_ + 2): _*))
    val singleton = inputAt(singletonStandIn(ctx, excluded), ctx, 0, "71" * 32)
    val back = if (refundPaid >= 0) refundPaid else o.value - amountIn - publicFee
    buildMined(ctx, minedBy, Seq(filling, b.funding(30L * erg, Seq(Token(litId, 100L * erg)))),
      Seq(payout(b, o, back, paidTokens)), b.outsider.getAddress, Seq(emission, singleton) ++ queue)
  }

  property("A public fallback fill runs only outside Lithos blocks, from its fallback height") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.trader, fallbackFill(b, ergOrder(b), b.outsider))
      accepts(b.trader, fallbackFill(b, ergOrder(b), b.lender, Seq(entryOf(b.lender))))
      rejectsAtSigning(b.trader, fallbackFill(b, ergOrder(b), b.lender))
      rejectsAtSigning(b.trader, fallbackFill(b, ergOrder(b, fallback = 0), b.outsider))
      rejectsAtSigning(b.trader, fallbackFill(b, ergOrder(b, fallback = b.height + 1), b.outsider))
    }
  }

  property("A fallback executor takes the public fee and no more") {
    withCtx { ctx =>
      val b = Block(ctx)
      val o = ergOrder(b)
      accepts(b.trader, fallbackFill(b, o, b.outsider, refundPaid = o.value - amountIn - publicFee))
      rejectsAtSigning(b.trader, fallbackFill(b, o, b.outsider, refundPaid = o.value - amountIn - publicFee - 1))
      // The Lithos fee is the larger here; a fallback may not spend it.
      rejectsAtSigning(b.trader, fallbackFill(b, o, b.outsider, refundPaid = o.value - amountIn - lithosFee))
    }
  }

  property("A fallback fill mined by a queued lender fails: activation in that block would make it a Lithos block") {
    withCtx { ctx =>
      val b = Block(ctx)
      val first = proverWith(ctx, BigInteger.valueOf(6001L))
      val second = proverWith(ctx, BigInteger.valueOf(6002L))
      val o = ergOrder(b)
      accepts(b.trader, fallbackFill(b, o, b.outsider, queueLength = 2, queued = Seq(first -> 0, second -> 1)))
      rejectsAtSigning(b.trader, fallbackFill(b, o, second, queueLength = 2, queued = Seq(first -> 0, second -> 1)))
      accepts(b.trader, fallbackFill(b, o, second, Seq(entryOf(second)), queueLength = 2, queued = Seq(first -> 0, second -> 1)))
      // Every box of the window must be proven, in queue order.
      rejectsAtSigning(b.trader, fallbackFill(b, o, b.outsider, queueLength = 2, queued = Seq(first -> 0)))
      rejectsAtSigning(b.trader, fallbackFill(b, o, b.outsider, queueLength = 2, queued = Seq(second -> 1, first -> 0)))
      // A queue of one proves one box; a lender beyond the window is not checked.
      accepts(b.trader, fallbackFill(b, o, b.outsider, queueLength = 1, queued = Seq(first -> 0)))
    }
  }

  // ─── LIT execution fees ────────────────────────────────────────────────────────────────

  private val litTier = LD2Settlement.Params().minLitTierErg
  private val litFee = 20000000L

  /** An order paying the LIT tier: its sold balance, `litFee` of LIT beside it, and the larger ERG fee. */
  private def litTierOrder(b: Block, tokenIn: Option[ErgoId], tokenOut: Option[ErgoId], amount: Long = amountIn,
                           held: Option[Seq[Token]] = None): InputUTXO = {
    def sold = tokenIn.fold(Seq.empty[Token])(id => Seq(Token(id, if (id == litId) amount + litFee else amount)))
    def withFee = if (tokenIn.contains(litId)) sold else sold :+ Token(litId, litFee)
    val value = (if (tokenIn.isEmpty) amount else 0L) + math.max(litTier, publicFee) + refund
    inputAt(order(b, value, held.getOrElse(withFee), Seq(amount, minOut, 100L, litTier, litFee, publicFee, 1L, 1000000L),
      tokenIn.fold(Array.emptyByteArray)(_.getBytes), tokenOut.fold(Array.emptyByteArray)(_.getBytes)), b.ctx, 1, "7a" * 32)
  }

  property("A settlement fill keeps the LIT fee; a public fill returns it beside the bought amount (E11)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // Buying LIT: a settlement fill pays minOut, a public fill minOut beyond the fee.
      val buys = litTierOrder(b, None, Some(litId))
      val back = buys.value - amountIn - publicFee
      accepts(b.trader, settleFill(b, buys, payout(b, buys, refund, Seq(Token(litId, minOut)))))
      accepts(b.trader, fallbackFill(b, buys, b.outsider, refundPaid = back, paidTokens = Seq(Token(litId, minOut + litFee))))
      rejectsAtSigning(b.trader, fallbackFill(b, buys, b.outsider, refundPaid = back, paidTokens = Seq(Token(litId, minOut + litFee - 1))))
      // Selling A for ERG: a public fill's payout holds the fee in LIT.
      val sellsA = litTierOrder(b, Some(tokenA), None)
      val backA = sellsA.value - publicFee + minOut
      accepts(b.trader, fallbackFill(b, sellsA, b.outsider, refundPaid = backA, paidTokens = Seq(Token(litId, litFee))))
      rejectsAtSigning(b.trader, fallbackFill(b, sellsA, b.outsider, refundPaid = backA, paidTokens = Seq(Token(litId, litFee - 1))))
      // An order holding LIT without a LIT fee, or a fee it does not hold.
      rejectsAtSigning(b.trader, settleFill(b, litTierOrder(b, None, Some(litId), held = Some(Seq(Token(litId, litFee - 1)))),
        payout(b, buys, refund, Seq(Token(litId, minOut)))))
    }
  }

  property("A LIT seller holds its amount and fee as one balance, summed without overflow (E11)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val sells = litTierOrder(b, Some(litId), None)
      accepts(b.trader, settleFill(b, sells, payout(b, sells, sells.value - litTier + minOut, Seq.empty)))
      val short = litTierOrder(b, Some(litId), None, held = Some(Seq(Token(litId, amountIn + litFee - 1))))
      rejectsAtSigning(b.trader, settleFill(b, short, payout(b, short, short.value - litTier + minOut, Seq.empty)))
      // A public fill returns the fee: the payout holds it in LIT beside the bought ERG.
      val back = sells.value - publicFee + minOut
      accepts(b.trader, fallbackFill(b, sells, b.outsider, refundPaid = back, paidTokens = Seq(Token(litId, litFee))))
      rejectsAtSigning(b.trader, fallbackFill(b, sells, b.outsider, refundPaid = back, paidTokens = Seq(Token(litId, litFee - 1))))
      // An amount and fee past Long's range: no fill can pay it, and the box still cancels and expires.
      val huge = litTierOrder(b, Some(litId), None, amount = Long.MaxValue - 5L, held = Some(Seq(Token(litId, Long.MaxValue))))
      // Built without the funding's LIT, which would overflow the transaction's own token sum.
      val singleton = singletonInput(ctx, 0)
      val hugeFill = huge.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(1))
      rejectsAtSigning(b.trader, buildMined(ctx, b.lender, Seq(singleton, hugeFill, b.funding(30L * erg)),
        Seq(singleton.toUTXO, payout(b, huge, huge.value - litTier + minOut, Seq.empty)), b.outsider.getAddress))
      val cancelled = huge.withCtxVar(0.toByte, ErgoValue.of(1.toByte))
      accepts(b.trader, build(ctx, Seq(cancelled, b.funding(erg)), Seq(UTXO(contractOf(b.trader), erg)), b.trader.getAddress))
    }
  }

  property("Expiry returns the LIT fee with everything else") {
    withCtx { ctx =>
      val b = Block(ctx)
      val o = litTierOrder(b, None, Some(litId))
      val expiring = o.withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
      def expire(back: UTXO) = buildAt(ctx, 1000000, Seq(expiring, b.funding(erg)), Seq(back), b.outsider.getAddress)
      accepts(b.trader, expire(payout(b, o, o.value, o.tokens)))
      rejectsAtSigning(b.trader, expire(payout(b, o, o.value, Seq(Token(litId, litFee - 1)))))
    }
  }

  // ─── LD2_BuyLit ────────────────────────────────────────────────────────────────────────

  private def buyLitBox(b: Block, producer: Contract, value: Long, tag: Int): InputUTXO =
    inputAt(UTXO(v2(b.ctx).buyLit, value, Seq.empty, Seq(bytes(producer.propBytes))), b.ctx, 0, f"9b$tag%02x" + "0" * 60)

  /**
   * A producer's boxes beside the stand-in singleton at input 0, coordinated by the first at input 1,
   * their one payout at output 1. `vars` overrides a member's (singleton, coordinator) indices.
   */
  private def buyLitSpend(b: Block, boxes: Seq[InputUTXO], paid: UTXO, singletonOp: Byte = 0,
                          vars: Map[Int, (Int, Int)] = Map.empty): UnsignedTransaction = {
    val singleton = singletonInput(b.ctx, 0, singletonOp)
    val bound = boxes.zipWithIndex.map { case (box, i) =>
      val (singletonAt, coordinatorAt) = vars.getOrElse(i, (0, 1))
      val member = box.withCtxVar(1.toByte, ErgoValue.of(singletonAt)).withCtxVar(2.toByte, ErgoValue.of(coordinatorAt))
      if (i == 0) member.withCtxVar(3.toByte, ErgoValue.of(1)) else member
    }
    buildMined(b.ctx, b.lender, singleton +: bound :+ b.funding(erg, Seq(Token(litId, 100L * erg))),
      Seq(singleton.toUTXO, paid), b.outsider.getAddress)
  }

  property("LD2_BuyLit spends only beside a settling singleton, one payout per producer tagged with its first box (E12)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val producer = contractOf(b.producer)
      val boxes = Seq(buyLitBox(b, producer, erg, 0), buyLitBox(b, producer, erg, 1))
      def paid(value: Long = 2000000L, lit: Long = 1L, to: Contract = producer, tag: ErgoId = boxes.head.id) =
        UTXO(to, value, Seq(Token(litId, lit)), Seq(bytes(tag.getBytes)))
      accepts(b.trader, buyLitSpend(b, boxes, paid()))
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(), singletonOp = 1))
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(value = 1999999L)))
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, UTXO(producer, 2000000L, Seq.empty, Seq(bytes(boxes.head.id.getBytes)))))
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(to = contractOf(b.trader))))
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(tag = boxes(1).id)))
      // The second member as coordinator: the payout's tag no longer names the group's first box.
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(tag = boxes(1).id), vars = Map(0 -> (0, 2), 1 -> (0, 2))))
      // A member pointing at the singleton as its coordinator.
      rejectsAtSigning(b.trader, buyLitSpend(b, boxes, paid(), vars = Map(1 -> (0, 0))))
      // Another producer's box cannot join the group.
      val mixed = Seq(boxes.head, buyLitBox(b, contractOf(b.trader), erg, 2))
      rejectsAtSigning(b.trader, buyLitSpend(b, mixed, paid()))
      // The R4 script is the payout's, whoever settles it: no preimage is needed.
      val stale = Seq(buyLitBox(b, contractOf(b.outsider), erg, 3))
      accepts(b.trader, buyLitSpend(b, stale, paid(value = 1000000L, to = contractOf(b.outsider), tag = stale.head.id)))
      // A stand-in singleton under another NFT.
      val fake = singletonInput(ctx, 0, 0.toByte, nft = ErgoId.create("5f" * 32))
      rejectsAtSigning(b.trader, buildMined(ctx, b.lender, Seq(fake, boxes.head.withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(1)).withCtxVar(3.toByte, ErgoValue.of(1)), b.funding(erg, Seq(Token(litId, 100L * erg)))),
        Seq(fake.toUTXO, paid(value = 1000000L)), b.outsider.getAddress))
    }
  }
}
