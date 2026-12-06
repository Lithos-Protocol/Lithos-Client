package contracts.specs.lithosdex

import org.ergoplatform.appkit._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.math.BigInteger

/** The rollup fee box's three ops and every order mode. */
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
      val holding = inputAt(b.holdingBox, ctx, 6)
      def fees(op: Byte) = Seq(feeBox(ctx, erg), feeBox(ctx, 2L * erg)).zipWithIndex.map { case (fee, i) =>
        grouped(inputAt(fee, ctx, i, "79" * 32), op, 1, 3 -> 0, 4 -> 1)
      }
      def settle(feeInputs: Seq[InputUTXO], added: Long) =
        TxBuilder(ctx).setInputs((holding +: feeInputs) :+ inputAt(UTXO(b.holdingScript, erg), ctx, 7, "7c" * 32): _*)
          .setDataInputs(b.beacon, b.config)
          .setOutputs(b.holdingBox.addValue(added).setCreationHeight(b.height)).buildTx(Parameters.MinFee, b.producer.getAddress)
      accepts(b.producer, settle(fees(0), 3L * erg))
      rejectsAtSigning(b.producer, settle(fees(0), 2L * erg))
    }
  }

  property("Merge combines fee boxes holding one common token, conserving every unit") {
    withCtx { ctx =>
      val b = Block(ctx)
      val holding = inputAt(b.holdingBox, ctx, 6)
      val tokenVar = bytes(tokenA.getBytes)
      def fees(amounts: Seq[Long]) = amounts.zipWithIndex.map { case (amount, i) =>
        grouped(inputAt(feeBox(ctx, erg, Seq(Token(tokenA, amount))), ctx, i, "79" * 32), 1, 0,
          2 -> 0, 3 -> 0, 4 -> 1, 5 -> 2).withCtxVar(7.toByte, tokenVar)
      }
      def merge(inputs: Seq[InputUTXO], out: UTXO) =
        TxBuilder(ctx).setInputs(inputs: _*).setDataInputs(b.beacon, b.config, holding)
          .setOutputs(out).buildTx(0L, b.producer.getAddress)
      accepts(b.producer, merge(fees(Seq(10L, 20L)), feeBox(ctx, 2L * erg, Seq(Token(tokenA, 30L)))))
      rejectsAtSigning(b.producer, merge(fees(Seq(10L, 20L)) :+ b.funding(erg),
        feeBox(ctx, 3L * erg, Seq(Token(tokenA, 30L)))))
    }
  }

  property("Release lets the singleton's settlement take every token and burn any but LIT") {
    withCtx { ctx =>
      val b = Block(ctx)
      val fee = feeBox(ctx, erg, Seq(Token(litId, 500L), Token(tokenA, 100L)))
      def release(singletonOp: Byte = 0, nft: ErgoId = settlementNft, litKept: Long = 500L, burnLit: Long = 0L,
                  lastSettled: Int = -1) = {
        val singleton = singletonInput(ctx, 0, singletonOp, nft, lastSettled)
        val released = inputAt(fee, ctx, 1, "79" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        val burn = Seq(Token(tokenA, 100L)) ++ (if (burnLit > 0) Seq(Token(litId, burnLit)) else Seq.empty)
        buildAt(ctx, b.height, Seq(singleton, released), Seq(singleton.toUTXO, UTXO(contractOf(b.producer), erg / 2,
          Seq(Token(litId, litKept)))), b.producer.getAddress, burn = burn)
      }
      accepts(b.producer, release())
      rejectsAtSigning(b.producer, release(litKept = 499L, burnLit = 1L))
      rejectsAtSigning(b.producer, release(singletonOp = 1))
      rejectsAtSigning(b.producer, release(nft = tokenA))
      // The block's first settlement spend initializes, and its fee accounting cannot see a release.
      rejectsAtSigning(b.producer, release(lastSettled = b.height - 1))
    }
  }

  // ─── orders ────────────────────────────────────────────────────────────────────────────

  private val amountIn = 10L * erg
  private val minOut = 19L * erg
  private val feeErg = erg / 100
  private val refund = 2000000L

  private def terms(b: Block, feeLit: Long = 0L, fallback: Int = 1, expiry: Int = 1000000): Seq[Long] =
    Seq(amountIn, minOut, 100L, feeErg, feeLit, fallback.toLong, expiry.toLong)

  private def order(b: Block, value: Long, tokens: Seq[Token], terms: Seq[Long],
                    tokenIn: Array[Byte] = Array.emptyByteArray, tokenOut: Array[Byte] = litId.getBytes): UTXO =
    UTXO(v2(b.ctx).order, value, tokens, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(Seq(poolNft.getBytes)), longs(terms: _*),
      ErgoValue.pairOf(bytes(tokenIn), bytes(tokenOut)), ErgoValue.of(b.trader.getAddress.getSigmaBoolean)))

  private def ergOrder(b: Block, feeLit: Long = 0L, extra: Seq[Token] = Seq.empty, fallback: Int = 1,
                       expiry: Int = 1000000): InputUTXO = {
    val lit = if (feeLit > 0) Seq(Token(litId, feeLit)) else Seq.empty
    inputAt(order(b, amountIn + feeErg + refund, lit ++ extra, terms(b, feeLit, fallback, expiry)), b.ctx, 1, "7a" * 32)
  }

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

  property("A settlement fill pays the recipient at least minOut and every nanoERG it does not spend") {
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

  property("An order pays its execution fee in LIT and holds nothing else") {
    withCtx { ctx =>
      val b = Block(ctx)
      val withLit = ergOrder(b, feeLit = 5L)
      accepts(b.trader, settleFill(b, withLit, payout(b, withLit, refund, Seq(Token(litId, minOut)))))
      val padded = ergOrder(b, extra = Seq(Token(tokenA, 1L)))
      rejectsAtSigning(b.trader, settleFill(b, padded, payout(b, padded, refund, Seq(Token(litId, minOut), Token(tokenA, 1L)))))
    }
  }

  property("A token-selling order counts the bought ERG above the refund") {
    withCtx { ctx =>
      val b = Block(ctx)
      val sell = inputAt(order(b, feeErg + refund, Seq(Token(litId, amountIn)), terms(b),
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
      val malformed = UTXO(v2(ctx).order, amountIn + feeErg + refund, Seq.empty, Seq(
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
      val o = ergOrder(b, feeLit = 5L, expiry = expiry)
      val refunding = o.withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
      def expire(at: Int, back: UTXO) =
        buildAt(ctx, at, Seq(refunding, b.funding(erg)), Seq(back), b.outsider.getAddress)
      val whole = payout(b, o, o.value, o.tokens)
      accepts(b.trader, expire(expiry, whole))
      rejectsAtSigning(b.trader, expire(expiry - 1, whole))
      rejectsAtSigning(b.trader, expire(expiry, whole.copy(value = o.value - 1)))
    }
  }

  property("A public fallback fill runs only outside Lithos blocks, from its fallback height") {
    withCtx { ctx =>
      val b = Block(ctx)
      def fill(o: InputUTXO, minedBy: ErgoProver, excluded: Seq[Array[Byte]] = Seq.empty) = {
        val filling = o.withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
          .withCtxVar(3.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, ErgoValue.of(1))
        val singleton = inputAt(singletonStandIn(ctx, excluded), ctx, 0, "71" * 32)
        buildMined(ctx, minedBy, Seq(filling, b.funding(erg, Seq(Token(litId, 100L * erg)))),
          Seq(payout(b, o, refund, Seq(Token(litId, minOut)))), b.outsider.getAddress, Seq(b.emission, singleton))
      }
      accepts(b.trader, fill(ergOrder(b), b.outsider))
      accepts(b.trader, fill(ergOrder(b), b.lender, Seq(entryOf(b.lender))))
      rejectsAtSigning(b.trader, fill(ergOrder(b), b.lender))
      rejectsAtSigning(b.trader, fill(ergOrder(b, fallback = 0), b.outsider))
      rejectsAtSigning(b.trader, fill(ergOrder(b, fallback = b.height + 1), b.outsider))
    }
  }
}
