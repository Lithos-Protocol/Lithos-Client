package contracts.specs.lithosdex

import lithosdex.v2.LD2Settlement.Params
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.v2._
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.util.Try

/**
 * Limit orders with partial fills: \`LD2_StreamOrder\` with ten terms, filled through
 * \`LD2SettlementBuilder.buildBatch\` against the real settlement logic:
 *  - a fill sized to the limit leaves the rest in a successor; a later fill sells the rest and refunds
 *  - sizing skips an order resting away from the price and never leaves less than the minimum fill
 *  - the contract holds every fill to the limit rate, the minimum fill and the ERG it may spend
 */
class LD2LimitOrderSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg    = Parameters.OneErg
  private val params = Params()

  private def idWith(prefix: Int): ErgoId = ErgoId.create(f"d0$prefix%02x" + "00" * 30)

  private def guardBlock(ctx: BlockchainContext, height: Int, lender: ErgoProver, producer: ErgoProver): LD2SettlementBuilder.GuardData = {
    val gate = v2(ctx).protocol.gate
    val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4604L)))
    LD2SettlementBuilder.GuardData(
      emission = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32),
      beacon   = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5, "74" * 32),
      config   = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
        Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32),
      holding  = inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0, "74" * 32)
    )
  }

  private def hubVenue(ctx: BlockchainContext, ergRes: Long, litRes: Long): LD2SettlementBuilder.V2Venue = {
    val fr = FullRange(ErgLit, Reserves(ergRes, litRes, 0, 0), policy = HubPolicy,
      nft = idWith(0x10), vault = idWith(0x11), provision = idWith(0x12))
    LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(inputAt(fr.box(ctx), ctx, 1, "10" * 32), v2(ctx)).get)
  }

  private def initialState(ctx: BlockchainContext, height: Int, venues: Vector[LD2SettlementBuilder.Venue]): LD2SettlementBuilder.ChainState = {
    val scripts = v2(ctx)
    val sorted  = venues.sortBy(_.idHex)
    val entries = sorted.map(_.entry)
    val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
      longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
      bytes(scripts.settlementOpHashes),
      ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries, Seq.empty))),
      bytes(Array.fill[Byte](32)(0))
    )), ctx, 0, "70" * 32)
    LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singBox, scripts).get, entries,
      sorted.map(v => v.idHex -> v).toMap, Vector.empty)
  }

  /** A candidate child of \`parent\` at height \`h\`, which may be more than one block above it. */
  private def childAt(parent: BlockchainContext, h: Int, lender: ErgoProver): LD2CandidateContext.Child = {
    val base = LD2CandidateContext.child(parent, parent.getHeight + 1, lender.getAddress.getPublicKeyGE)
    val ph = base.context.createPreHeader().parentId(base.preHeader.getParentId).height(h)
      .minerPk(lender.getAddress.getPublicKeyGE).build()
    val impl = base.context.asInstanceOf[org.ergoplatform.appkit.impl.BlockchainContextImpl]
    val wrapped = new org.ergoplatform.appkit.impl.BlockchainContextImpl(impl.getDataSource, parent.getNetworkType) {
      override def getHeight: Int = h
    }
    LD2CandidateContext.Child(wrapped, ph)
  }

  private def allOutputs(signed: SignedTransaction): Vector[InputUTXO] =
    signed.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector

  /** The inputs of \`tx\` with their context variables, which \`getInputs\` drops. */
  private def inputsWithVars(tx: UnsignedTransaction): Vector[InputUTXO] =
    tx.asInstanceOf[org.ergoplatform.appkit.impl.UnsignedTransactionImpl].getBoxesToSpend.asScala.toVector.map { spent =>
      val vars = spent.extension.values.toSeq.sortBy(_._1).map { case (id, value) =>
        ContextVar.of(id, ErgoValue.fromHex(org.bouncycastle.util.encoders.Hex.toHexString(
          sigma.serialization.ValueSerializer.serialize(value))))
      }
      InputUTXO(new org.ergoplatform.appkit.impl.InputBoxImpl(spent.box), vars)
    }

  /** \`tx\` rebuilt with its inputs and protocol outputs mapped, keeping context variables and creation heights. */
  private def resignWith(child: LD2CandidateContext.Child, tx: UnsignedTransaction, producer: ErgoProver,
                         mapInputs: Seq[InputUTXO] => Seq[InputUTXO] = identity,
                         mapOutputs: Seq[UTXO] => Seq[UTXO] = identity): UnsignedTransaction = {
    val outs = tx.getOutputs.asScala.map(b =>
      InputUTXO(b.convertToInputWith("00" * 32, 0)).toUTXO.setCreationHeight(b.getCreationHeight)).toVector
    val protocolOuts = if (outs.lastOption.exists(_.contract == contractOf(producer))) outs.init else outs
    TxBuilder(child.context)
      .setInputs(mapInputs(inputsWithVars(tx)): _*)
      .setDataInputs(tx.getDataInputs.asScala.map(InputUTXO(_)).toVector: _*)
      .setOutputs(mapOutputs(protocolOuts): _*)
      .setPreHeader(child.preHeader)
      .buildTx(0L, producer.getAddress)
  }

  private val ergLitPair = LD2SettlementBuilder.canonicalPair(None, Some(litId))

  /** ERG for LIT at \`limitOut\` LIT per \`limitIn\` ERG, selling \`left\` in fills of at least \`minFill\`. */
  private def terms(height: Int, left: Long, limitOut: Long, limitIn: Long, minFill: Long): LD2Streams.LimitTerms =
    LD2Streams.LimitTerms(None, Some(litId), left, limitOut, limitIn, minFill, 1000L, params.minLithosFeeErg, 0L,
      height, 1, height + 500, Vector(idWith(0x10)))

  /** A limit order box at input 6 of transaction `tag`, continuing \`origin\` when given. */
  private def limitAt(ctx: BlockchainContext, trader: ErgoProver, t: LD2Streams.LimitTerms,
                      origin: Option[Array[Byte]] = None, tag: String = "c4"): LD2Streams.LimitOrder = {
    val box = LD2Streams.fundLimit(v2(ctx), contractOf(trader), trader.getAddress.getSigmaBoolean, t)
    val held = origin.fold(box)(o => box.copy(registers = box.registers :+ bytes(o)))
    LD2Streams.parseLimit(inputAt(held, ctx, 6, tag * 32), v2(ctx)).get
  }

  private case class Block(child: LD2CandidateContext.Child, guard: LD2SettlementBuilder.GuardData,
                           producer: ErgoProver, trader: ErgoProver, height: Int) {
    def ctx: BlockchainContext = child.context
    def build(state: LD2SettlementBuilder.ChainState, fills: Seq[LD2Orders.Fill]): LD2SettlementBuilder.BuiltBatch =
      LD2SettlementBuilder.buildBatch(ctx, v2(ctx), state, guard, ergLitPair, fills,
        Vector(inputAt(UTXO(contractOf(producer), 10L * erg), ctx, 4, "a0" * 32)), producer.getAddress, height,
        preHeader = Some(child.preHeader)).get
  }

  private def block(parent: BlockchainContext, h: Int): Block = {
    val lender = miner(parent)
    val producer = proverWith(parent, funderSecret)
    val child = childAt(parent, h, lender)
    Block(child, guardBlock(child.context, h, lender, producer), producer, proverWith(parent, otherSecret), h)
  }

  /** Two fills of an order selling LIT for ERG: part of it, then all that is left. `feeLit` is each fill's LIT fee. */
  private def sellsLitInTwoFills(ctx: BlockchainContext, feeErg: Long, feeLit: Long)
                                (check: (LD2Streams.LimitOrder, InputUTXO) => Unit): Unit = {
    val b1 = block(ctx, ctx.getHeight + 1)
    val state1 = initialState(b1.ctx, b1.height, Vector(hubVenue(b1.ctx, 1000L * erg, 2000L * erg)))
    // 200 LIT at 0.475 ERG per LIT or better: the hub meets it for about 96
    val order = limitAt(b1.ctx, b1.trader, terms(b1.height, 200L * erg, 475L * erg, 1000L * erg, 20L * erg)
      .copy(tokenIn = Some(litId), tokenOut = None, lithosExecFeeErg = feeErg, lithosExecFeeLit = feeLit))
    assert(order.lastFill, "a limit is parsed set to sell all it has left")
    val sized = LD2SettlementBuilder.sizeLimitFill(state1, ergLitPair, Seq.empty, order).get
    assert(!sized.lastFill && sized.fill > 50L * erg, s"fill ${sized.fill}")
    val outs1 = allOutputs(accepts(b1.producer, b1.build(state1, Seq(sized)).tx))
    val next = LD2Streams.parseLimit(outs1.find(_.contract == v2(ctx).streamOrder).get, v2(ctx)).get
    assert(next.limit.left == 200L * erg - sized.fill)
    assert(next.input.tokens == Seq(Token(litId, order.input.tokens.head.amount - sized.fill - feeLit)))

    val b2 = block(ctx, b1.height + 1)
    val state2 = initialState(b2.ctx, b2.height, Vector(hubVenue(b2.ctx, 10000L * erg, 20000L * erg)))
    val rest = LD2Streams.parseLimit(inputAt(next.input.toUTXO, b2.ctx, 6, "c5" * 32), v2(ctx)).get
    val last = LD2SettlementBuilder.sizeLimitFill(state2, ergLitPair, Seq.empty, rest).get
    assert(last.lastFill)
    val outs2 = allOutputs(accepts(b2.producer, b2.build(state2, Seq(last)).tx))
    assert(outs2.forall(_.contract != v2(ctx).streamOrder), "the last fill leaves no successor")
    val refund = outs2.filter(o => o.contract == contractOf(b2.trader) && o.registers.nonEmpty &&
      o.parseCollReg[Byte](0).sameElements(order.input.id.getBytes) &&
      o.value == rest.input.value - rest.limit.fillErg(rest.limit.left))
    assert(refund.size == 1, "one refund of the ERG left")
    check(rest, refund.head)
  }

  property("A limit selling LIT fills in part, then sells the rest and refunds ERG and no tokens") {
    withCtx { ctx =>
      sellsLitInTwoFills(ctx, params.minLithosFeeErg, 0L) { (_, refund) => assert(refund.tokens.isEmpty) }
    }
  }

  property("A limit selling LIT with its fee in LIT refunds the LIT its unused fills had set aside") {
    withCtx { ctx =>
      val fee = erg
      sellsLitInTwoFills(ctx, params.minLitTierErg, fee) { (rest, refund) =>
        // 200 LIT in fills of at least 20 reserves ten fees, and two fills paid one each
        assert(refund.tokens == Seq(Token(litId, 8L * fee)))
        assert(rest.input.tokens.head.amount == rest.limit.left + 9L * fee)
      }
    }
  }

  property("A limit fill sells as much as its limit allows, leaves the rest, and a later fill sells the rest and refunds") {
    withCtx { ctx =>
      val b1 = block(ctx, ctx.getHeight + 1)
      val state1 = initialState(b1.ctx, b1.height, Vector(hubVenue(b1.ctx, 1000L * erg, 2000L * erg)))
      val order = limitAt(b1.ctx, b1.trader, terms(b1.height, 100L * erg, 190L * erg, 100L * erg, 10L * erg))
      // At 1.9 LIT per ERG the hub takes about 48 ERG, leaving more than the minimum fill.
      val sized = LD2SettlementBuilder.sizeLimitFill(state1, ergLitPair, Seq.empty, order).get
      assert(sized.fill > 40L * erg && sized.fill < 50L * erg, s"fill ${sized.fill}")
      val built1 = b1.build(state1, Seq(sized))
      val signed1 = accepts(b1.producer, built1.tx)
      val outs1 = allOutputs(signed1)
      val payout1 = outs1.find(o => o.contract == contractOf(b1.trader) && o.tokens.exists(_.id == litId)).get
      assert(payout1.tokens.head.amount >= sized.limit.minOutFor(sized.fill))
      val next = LD2Streams.parseLimit(outs1.find(_.contract == v2(ctx).streamOrder).get, v2(ctx)).get
      assert(next.limit.left == 100L * erg - sized.fill && next.limit.nextFillHeight == b1.height + 1)
      assert(next.origin.sameElements(order.input.id.getBytes) && next.input.value == order.input.value - sized.limit.fillErg(sized.fill))
      // Filled no sooner than the next block.
      assert(Try(b1.build(state1, Seq(next))).isFailure)

      // A block later, on a deeper hub: the rest fills at once and returns what is left in a refund.
      val b2 = block(ctx, b1.height + 1)
      val state2 = initialState(b2.ctx, b2.height, Vector(hubVenue(b2.ctx, 10000L * erg, 20000L * erg)))
      val rest = LD2Streams.parseLimit(inputAt(next.input.toUTXO, b2.ctx, 6, "c5" * 32), v2(ctx)).get
      val sized2 = LD2SettlementBuilder.sizeLimitFill(state2, ergLitPair, Seq.empty, rest).get
      assert(sized2.lastFill)
      val signed2 = accepts(b2.producer, b2.build(state2, Seq(sized2)).tx)
      val outs2 = allOutputs(signed2)
      assert(outs2.forall(_.contract != v2(ctx).streamOrder), "the last fill leaves no successor")
      val tagged = outs2.filter(o => o.contract == contractOf(b2.trader) && o.registers.nonEmpty &&
        o.parseCollReg[Byte](0).sameElements(order.input.id.getBytes))
      assert(tagged.size == 2, "a payout and a refund, both tagged with the first box's ID")
      assert(tagged.exists(o => o.tokens.isEmpty && o.value == rest.input.value - rest.limit.fillErg(rest.limit.left)))
    }
  }

  property("A limit fill in its last interval leaves a successor only the expiry refunds") {
    withCtx { ctx =>
      val b = block(ctx, ctx.getHeight + 1)
      val state = initialState(b.ctx, b.height, Vector(hubVenue(b.ctx, 1000L * erg, 2000L * erg)))
      // One block between fills and expiring next block: the successor's next fill is its expiry
      val t = terms(b.height, 100L * erg, 190L * erg, 100L * erg, 10L * erg).copy(expiryHeight = b.height + 1)
      val sized = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, limitAt(b.ctx, b.trader, t)).get
      assert(!sized.lastFill)
      val signed = accepts(b.producer, b.build(state, Seq(sized)).tx)
      val next = LD2Streams.parseLimit(allOutputs(signed).find(_.contract == v2(ctx).streamOrder).get, v2(ctx)).get
      assert(next.limit.nextFillHeight == b.height + 1 && !next.fillableAt(b.height + 1))
    }
  }

  property("Sizing skips an order resting away from the price and never leaves less than the minimum fill") {
    withCtx { ctx =>
      val b = block(ctx, ctx.getHeight + 1)
      val state = initialState(b.ctx, b.height, Vector(hubVenue(b.ctx, 1000L * erg, 2000L * erg)))
      val onPair = state.entriesOnPair(ergLitPair._1, ergLitPair._2)
      val resting = limitAt(b.ctx, b.trader, terms(b.height, 30L * erg, 210L * erg, 100L * erg, 10L * erg))
      assert(!resting.quotedAtLimit(onPair) && LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, resting).isEmpty)
      // About 12 ERG meets 1.967 LIT per ERG. With 15 ERG left that would leave 3, under the minimum
      // fill of 10, so nothing fills; with 30 left, 12 fills and 18 stay.
      val tight = limitAt(b.ctx, b.trader, terms(b.height, 15L * erg, 1967L * erg / 10, 100L * erg, 10L * erg))
      assert(tight.quotedAtLimit(onPair) && LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, tight).isEmpty)
      val wider = limitAt(b.ctx, b.trader, terms(b.height, 30L * erg, 1967L * erg / 10, 100L * erg, 10L * erg))
      val sized = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, wider).get
      assert(sized.fill >= 10L * erg && sized.fill < 13L * erg && 30L * erg - sized.fill >= 10L * erg)
      accepts(b.producer, b.build(state, Seq(sized)).tx)
    }
  }

  property("A fill whose minimum outgrows a Long is never sized: a smaller fill under the limit signs beside another order") {
    withCtx { ctx =>
      val b = block(ctx, ctx.getHeight + 1)
      // 9e6 raw LIT per nanoERG at the hub
      val state = initialState(b.ctx, b.height, Vector(hubVenue(b.ctx, 1000L * erg, 9000000000000000000L)))
      // 3,000 ERG at 4.5e6 raw LIT per nanoERG wants 1.35e19 raw LIT: no Long holds that minimum
      val t = terms(b.height, 3000L * erg, 4500000000000000L, erg, 10L * erg)
      assert(!t.fits(t.left))
      val cap = t.largestFittingFill.get
      assert(cap < t.left && t.fits(cap) && !t.fits(cap + 1L), s"cap $cap")
      val order = limitAt(b.ctx, b.trader, t)
      assert(order.fill == cap)
      // Its own fill pays at the batch's rate after the large one, so it takes any drop
      val other = limitAt(b.ctx, b.trader,
        terms(b.height, 20L * erg, 1L, 100L * erg, 20L * erg).copy(maxDropBps = 10000L), tag = "c8")
      val sized = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq(other), order).get
      // The hub meets the limit up to about 1,000 ERG, well under the fill that fits
      assert(sized.fill > 900L * erg && sized.fill < 1000L * erg && !sized.lastFill, s"fill ${sized.fill}")
      val signed = accepts(b.producer, b.build(state, Seq(other, sized)).tx)
      val payout = allOutputs(signed).filter(o => o.contract == contractOf(b.trader) && o.tokens.exists(_.id == litId))
        .map(_.tokens.head.amount)
      assert(payout.exists(_ >= sized.limit.minOutFor(sized.fill)) && payout.size == 2)
    }
  }

  property("Sizing beside LD2_BuyLit boxes meets the limit with the ERG they sell") {
    withCtx { ctx =>
      val b = block(ctx, ctx.getHeight + 1)
      val state = initialState(b.ctx, b.height, Vector(hubVenue(b.ctx, 1000L * erg, 2000L * erg)))
      val order = limitAt(b.ctx, b.trader, terms(b.height, 100L * erg, 190L * erg, 100L * erg, 10L * erg))
      val alone = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, order).get
      val withBuyLits = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, order, buyLitX = 20L * erg).get
      // 20 ERG sold beside it by another order: the fill sized for LD2_BuyLit boxes signs there.
      val other = limitAt(b.ctx, b.trader, terms(b.height, 20L * erg, 1L, 100L * erg, 20L * erg), tag = "c7")
      val beside = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq(other), order).get
      assert(withBuyLits.fill < alone.fill && withBuyLits.fill == beside.fill, s"${withBuyLits.fill} ${alone.fill} ${beside.fill}")
      accepts(b.producer, b.build(state, Seq(other, withBuyLits)).tx)
    }
  }

  property("The contract holds a limit fill to its rate, its minimum fill and the ERG it may spend") {
    withCtx { ctx =>
      val b = block(ctx, ctx.getHeight + 1)
      val scripts = v2(ctx)
      val state = initialState(b.ctx, b.height, Vector(hubVenue(b.ctx, 1000L * erg, 2000L * erg)))
      val origin = Array.fill[Byte](32)(0x5d)
      val order = limitAt(b.ctx, b.trader, terms(b.height, 100L * erg, 190L * erg, 100L * erg, 10L * erg), Some(origin))
      val sized = LD2SettlementBuilder.sizeLimitFill(state, ergLitPair, Seq.empty, order).get
      val tx = b.build(state, Seq(sized)).tx

      def r6(fields: Array[Long]): ErgoValue[_] = ErgoValue.of(Colls.fromArray(fields), scalaLongType)
      // Term `at` set to `value` on the order and on its successor alike.
      def withTerm(at: Int, value: Long): UnsignedTransaction = resignWith(b.child, tx, b.producer,
        mapInputs = _.map { in =>
          if (in.contract != scripts.streamOrder) in
          else inputAt(in.toUTXO.copy(registers = in.registers.updated(2, r6(in.parseCollReg[Long](2).updated(at, value)))),
            b.ctx, 6, "c6" * 32).setCtxVars(in.ctxVars: _*)
        },
        mapOutputs = _.map { out =>
          if (out.contract != scripts.streamOrder) out
          else out.copy(registers = out.registers.updated(2, r6(out.toInput(b.ctx, ErgoId.create("00" * 32), 0.toShort)
            .parseCollReg[Long](2).updated(at, value))))
        })

      accepts(b.producer, resignWith(b.child, tx, b.producer))
      // A limit above what the fill bought: 2.2 LIT per ERG.
      accepts(b.producer, withTerm(1, 180L * erg))
      rejectsAtSigning(b.producer, withTerm(1, 220L * erg))
      // A minimum fill above the fill, which is not the last.
      accepts(b.producer, withTerm(9, sized.fill))
      rejectsAtSigning(b.producer, withTerm(9, sized.fill + 1))
      // A successor one nanoERG short.
      rejectsAtSigning(b.producer, resignWith(b.child, tx, b.producer, mapOutputs = _.map { out =>
        if (out.contract == scripts.streamOrder) out.copy(value = out.value - 1L) else out
      }))
    }
  }
}
