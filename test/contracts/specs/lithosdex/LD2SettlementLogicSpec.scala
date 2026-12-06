package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lithosdex.v2.LD2Scripts.OpSettle
import lithosdex.v2.{LD2CandidateContext, LD2Settlement}
import lithosdex.v2.LD2Settlement.{Entry, Params}
import lithosdex.v2.LD2SwapMath.Reserves
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.io.Source

/** The first settlement logic behind the real singleton guard: initialization and a one-pair batch. */
class LD2SettlementLogicSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val params = Params()
  private val lpNft = org.ergoplatform.sdk.ErgoId.create("68" * 32)
  private val legacyNft = org.ergoplatform.sdk.ErgoId.create("69" * 32)

  private def script(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  /** Stand-ins for the ErgoDEX pool kinds: the logic reads their layout, never their scripts. */
  private def legacyTypes(ctx: BlockchainContext): Seq[Contract] =
    Seq(script(ctx, "{ sigmaProp(HEIGHT > 2) }"), script(ctx, "{ sigmaProp(HEIGHT > 3) }"))

  private def venueTypes(ctx: BlockchainContext): Seq[Array[Byte]] =
    v2(ctx).poolTypes ++ legacyTypes(ctx).map(_.hashedPropBytes)

  private def readResource(path: String): String = {
    val resource = Source.fromResource("mockwebserver/node_responses/" + path)
    try resource.mkString finally resource.close()
  }

  /** A context whose tip has state root `digest`; build one block above it to read it as the parent. */
  private def withParent[A](digest: Array[Byte])(run: BlockchainContext => A): A = {
    val headers = new JsonParser().parse(readResource("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = readResource("response_NodeInfo_v6.json")
    val height = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val tip = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    tip.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava, Seq.empty[String].asJava, true).execute(ctx => run(ctx))
  }

  /** The block's producer, beacon, config and Holding, as data inputs 0 to 3 with the emission box. */
  private case class Block(ctx: BlockchainContext, above: Boolean = false) {
    val height: Int = if (above) ctx.getHeight + 1 else ctx.getHeight
    val lender: ErgoProver = miner(ctx)
    val producer: ErgoProver = proverWith(ctx, funderSecret)
    val trader: ErgoProver = proverWith(ctx, otherSecret)
    private val gate = v2(ctx).protocol.gate
    private val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4004L)))
    val guardData: Seq[InputUTXO] = Seq(
      inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32),
      inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5),
      inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)), Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)),
        ctx, 9, "76" * 32),
      inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 6))
    def producerInput(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(producer), value, tokens), ctx, 1, "73" * 32)

    def singleton(last: Int, listHash: Array[Byte], p: Params = params): UTXO =
      UTXO(v2(ctx).settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(v2(ctx).settlementLogic.hashedValueBytes),
        ErgoValue.pairOf(ErgoValue.of(last), bytes(listHash)), bytes(Array.fill[Byte](32)(7))))

    def successor(spent: InputUTXO, listHash: Array[Byte]): UTXO =
      spent.toUTXO.copy(registers = spent.registers.updated(4, ErgoValue.pairOf(ErgoValue.of(height), bytes(listHash)))
        .updated(5, bytes(spent.id.getBytes))).setCreationHeight(height)

    /** The singleton input with the guard's variables, the logic and `extra` logic variables. */
    def spend(box: UTXO, successorIdx: Int, extra: (Byte, ErgoValue[_])*): InputUTXO =
      extra.foldLeft(inputAt(box, ctx, 0, "71" * 32)
        .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(successorIdx))
        .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
        .withCtxVar(4.toByte, ErgoValue.of(2)).withCtxVar(5.toByte, ErgoValue.of(3))
        .withCtxVar(64.toByte, bytes(v2(ctx).settlementLogic.valueBytes))) { case (in, (key, value)) => in.withCtxVar(key, value) }
  }

  private def entryColl(entries: Seq[Entry]): ErgoValue[_] = byteColls(entries.map(_.bytes))

  private def hub: FullRange = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0))

  /** An ErgoDEX-layout ERG/LIT pool: value is the ERG reserve, tokens [NFT, LP, LIT], R4 the fee over 1,000. */
  private def legacyPool(ctx: BlockchainContext, ergReserve: Long, litReserve: Long,
                         nft: org.ergoplatform.sdk.ErgoId = legacyNft): UTXO =
    UTXO(legacyTypes(ctx).head, ergReserve, Seq(Token(nft, 1L), Token(lpNft, 1000L), Token(litId, litReserve)),
      Seq(ErgoValue.of(997)))

  /** An ErgoDEX ERG/LIT pool's entry, previous and current reserves alike. */
  private def legacyEntry(box: InputUTXO, ergReserve: Long, litReserve: Long,
                          nft: org.ergoplatform.sdk.ErgoId = legacyNft): Entry =
    Entry(nft.getBytes, LD2Settlement.stateOf(box), LD2Settlement.ErgId, litId.getBytes, LD2Settlement.KindErgoDexN2T,
      9970L, ergReserve, litReserve, 0L, 0L, ergReserve, litReserve)

  /** ErgoDEX's exact-input output at a 997/1000 fee. */
  private def ergoDexOut(reserveIn: Long, reserveOut: Long, amountIn: Long): Long =
    (BigInt(reserveOut) * amountIn * 997 / (BigInt(reserveIn) * 1000 + BigInt(amountIn) * 997)).toLong

  private def hubEntry(box: InputUTXO, pool: FullRange): Entry =
    Entry(poolNft.getBytes, LD2Settlement.stateOf(box), LD2Settlement.ErgId, litId.getBytes, LD2Settlement.KindFullRange,
      pool.policy(1), pool.reserves.realX, pool.reserves.realY, 0L, 0L, pool.reserves.realX, pool.reserves.realY)

  // ─── initialization ────────────────────────────────────────────────────────────────────

  property("Initialization lists venues proven to be in the previous block's UTXO set") {
    val (hubIn, legacyIn, tree) = withCtx { ctx =>
      val h = inputAt(hub.box(ctx), ctx, 4, "82" * 32)
      val l = inputAt(legacyPool(ctx, 50L * erg, 100L * erg), ctx, 5, "83" * 32)
      (h, l, treeWith(Seq(h.id.getBytes -> h.bytes, l.id.getBytes -> l.bytes)))
    }
    val proof = tree.lookUp(hubIn.id.getBytes, legacyIn.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
    withParent(tree.digest) { ctx =>
      val b = Block(ctx, above = true)
      val hubE = hubEntry(hubIn, hub)
      val legacyE = Entry(legacyNft.getBytes, LD2Settlement.stateOf(legacyIn), LD2Settlement.ErgId, litId.getBytes,
        LD2Settlement.KindErgoDexN2T, 9970L, 50L * erg, 100L * erg, 0L, 0L, 50L * erg, 100L * erg)
      def init(entries: Seq[Entry], listed: Array[Byte], proofBytes: Array[Byte] = proof) = {
        val spent = b.spend(b.singleton(b.height - 3, Array.fill[Byte](32)(1)), 0,
          6.toByte -> entryColl(entries), 7.toByte -> bytes(proofBytes),
          8.toByte -> ErgoValue.of(Colls.fromArray(Array(4, 5)), scalaIntType))
        val child = LD2CandidateContext.child(ctx, b.height, b.lender.getAddress.getPublicKeyGE)
        TxBuilder(child.context).setInputs(spent, b.producerInput(erg)).setOutputs(b.successor(spent, listed))
          .setDataInputs(b.guardData ++ Seq(hubIn, legacyIn): _*).setPreHeader(child.preHeader)
          .buildTx(Parameters.MinFee, b.producer.getAddress)
      }
      val good = Seq(hubE, legacyE)
      accepts(b.producer, init(good, LD2Settlement.listHash(good)))
      rejectsAtSigning(b.producer, init(good, LD2Settlement.listHash(good.reverse)))
      val inflated = Seq(hubE.copy(prevY = hubE.prevY + 1, curY = hubE.curY + 1), legacyE)
      rejectsAtSigning(b.producer, init(inflated, LD2Settlement.listHash(inflated)))
      val unproven = treeWith(Seq(hubIn.id.getBytes -> hubIn.bytes))
      val wrongProof = unproven.lookUp(hubIn.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      rejectsAtSigning(b.producer, init(good, LD2Settlement.listHash(good), wrongProof))
    }
  }

  // ─── batch ─────────────────────────────────────────────────────────────────────────────

  private val feeErg = erg / 100
  private val refund = 2000000L

  private def order(b: Block, amountIn: Long, sellsErg: Boolean, maxDrop: Long, index: Int): InputUTXO = {
    val (tokenIn, tokenOut) = if (sellsErg) (Array.emptyByteArray, litId.getBytes) else (litId.getBytes, Array.emptyByteArray)
    val value = (if (sellsErg) amountIn else 0L) + feeErg + refund
    val tokens = if (sellsErg) Seq.empty else Seq(Token(litId, amountIn))
    inputAt(UTXO(v2(b.ctx).order, value, tokens, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(Seq(poolNft.getBytes)),
      longs(amountIn, 1L, maxDrop, feeErg, 0L, 0L, 1000000L),
      ErgoValue.pairOf(bytes(tokenIn), bytes(tokenOut)), ErgoValue.of(b.trader.getAddress.getSigmaBoolean))),
      b.ctx, index, "8" + index.toString + "a" + "0" * 61)
  }

  /**
   * Two ERG sellers and one LIT seller on ERG/LIT, the hub the only venue. The LIT seller crosses
   * at the hub's midpoint, the ERG residual trades through the hub, and the hub also takes the CoW
   * LP fee. `tweak` changes one planned amount for the negatives.
   */
  private def hubBatch(b: Block, maxDropSmall: Long = 1000L, payShort: Int = -1, lpShort: Boolean = false,
                       rollupShort: Boolean = false, staleHash: Boolean = false): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val orders = Seq(order(b, 10L * erg, sellsErg = true, 1000L, 2), order(b, 5L * erg, sellsErg = true, maxDropSmall, 3),
      order(b, 6L * erg, sellsErg = false, 1000L, 4))

    val residual = 12L * erg
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val plan = LD2Settlement.batch(params, Seq(entry), BigInt(15L * erg), BigInt(6L * erg), 0, 0,
      netY = BigInt(-quoteOut), netX = BigInt(residual), v2OnRoute = true)
    require(plan.residualX == residual, s"planned residual ${plan.residualX}")
    val lpExtra = (plan.cowLpX.toLong - (if (lpShort) 1L else 0L), plan.cowLpY.toLong)
    val (nextPool, out) = pool.swapped(residual, xIn = true, pool.policy(1), pool.policy(3), extra = lpExtra)
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextIn = inputAt(nextBox, ctx, 0, "84" * 32)
    val nextEntry = entry.copy(state = LD2Settlement.stateOf(nextIn), curX = nextPool.reserves.realX, curY = nextPool.reserves.realY)
    val listed = LD2Settlement.listHash(Seq(entry))

    val leg = hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, residual, out, 0L, 0L))
    val spent = b.spend(b.singleton(b.height, if (staleHash) Array.fill[Byte](32)(2) else listed), 0,
      6.toByte -> entryColl(Seq(entry)),
      9.toByte -> ErgoValue.of(Colls.fromArray(Array((0, (1, 1)))), ErgoType.pairType(scalaIntType,
        ErgoType.pairType(scalaIntType, scalaIntType))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val payouts = orders.zipWithIndex.map { case (o, i) =>
      val sellsErg = i < 2
      val owed = plan.owedFor(BigInt(o.registers(2).getValue.asInstanceOf[sigma.Coll[Long]](0)), sellsErg).toLong -
        (if (payShort == i) 1L else 0L)
      if (sellsErg) UTXO(contractOf(b.trader), refund, Seq(Token(litId, owed)), Seq(bytes(o.id.getBytes)))
      else UTXO(contractOf(b.trader), refund + owed, Seq.empty, Seq(bytes(o.id.getBytes)))
    }
    val filled = orders.zipWithIndex.map { case (o, i) =>
      o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(2 + i))
    }
    val rollupErg = 3L * feeErg + plan.cowRollX.toLong - (if (rollupShort) 1L else 0L)
    val rollup = UTXO(v2(ctx).rollupFeeBox, math.max(rollupErg, erg / 100), Seq(Token(litId, plan.cowRollY.toLong)))
    val outputs = Seq(b.successor(spent, LD2Settlement.listHash(Seq(nextEntry))), nextBox) ++ payouts :+ rollup
    buildMined(ctx, b.lender, Seq(spent, leg) ++ filled :+ b.producerInput(5L * erg, Seq(Token(litId, 10L * erg))),
      outputs, b.producer.getAddress, b.guardData)
  }

  /** Is a's price above b's by more than their fees absorb, at current reserves? As the logic checks it. */
  private def above(a: Entry, b: Entry): Boolean =
    (BigInt(a.curY) + a.virtualY) * (BigInt(b.curX) + b.virtualX) * a.feeNum * b.feeNum >
      (BigInt(b.curY) + b.virtualY) * (BigInt(a.curX) + a.virtualX) * 100000000L

  /**
   * One 20 ERG order routed across the hub and a CL position. `hubShare` is the hub's part of the
   * ERG; the rest goes to the position. Returns the batch and both venues' entries after it.
   */
  private def routedBatch(b: Block, hubShare: Long, clShort: Long = 0L,
                          rollShort: Long = 0L): (UnsignedTransaction, Seq[Entry]) = {
    val ctx = b.ctx
    val pool = hub
    val position = Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)))
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val clIn = poolInput(ctx, position.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
    val hubE = hubEntry(hubIn, pool)
    val clE = Entry(positionId.getBytes, LD2Settlement.stateOf(clIn), LD2Settlement.ErgId, litId.getBytes, LD2Settlement.KindCL,
      ClPolicy(1), 10L * erg, 20L * erg, 30L * erg, 60L * erg, 10L * erg, 20L * erg)
    val amount = 20L * erg
    val clShare = amount - hubShare
    val hubQuote = pool.reserves.swap(hubShare, xIn = true, pool.policy(1), pool.policy(3)).get
    val clQuote = position.reserves.swap(clShare, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val routeOut = hubQuote.amountOut + clQuote.amountOut
    val plan = LD2Settlement.batch(params, Seq(hubE, clE), BigInt(amount), 0, 0, 0,
      netY = BigInt(-routeOut), netX = BigInt(amount), v2OnRoute = true)
    val hubLp = (plan.lpRouted * hubShare / amount).toLong
    val clLp = (plan.lpRouted * clShare / amount).toLong - clShort
    val (nextPool, hubOut) = pool.swapped(hubShare, xIn = true, pool.policy(1), pool.policy(3), extra = (0L, hubLp))
    val nextPos = position.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX, pendingY = clQuote.feeY + clLp)
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextCl = nextPos.box(ctx).setCreationHeight(b.height)
    val updated = Seq(
      hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHub, ctx, 0)), curX = nextPool.reserves.realX, curY = nextPool.reserves.realY),
      clE.copy(state = LD2Settlement.stateOf(inputAt(nextCl, ctx, 0)), curX = nextPos.reserves.realX, curY = nextPos.reserves.realY))

    val o = inputAt(UTXO(v2(ctx).order, amount + feeErg + refund, Seq.empty, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(Seq(poolNft.getBytes, positionId.getBytes)),
      longs(amount, 1L, 1000L, feeErg, 0L, 0L, 1000000L),
      ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(litId.getBytes)), ErgoValue.of(b.trader.getAddress.getSigmaBoolean))),
      ctx, 3, "8c" + "0" * 62)
    val filled = o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(3))
    val legs = ErgoValue.of(Colls.fromArray(Array((0, (1, 1)), (1, (2, 2)))),
      ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(Seq(hubE, clE))), 0,
      6.toByte -> entryColl(Seq(hubE, clE)), 9.toByte -> legs,
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val payout = UTXO(contractOf(b.trader), refund, Seq(Token(litId, plan.owedFor(BigInt(amount), sellsX = true).toLong)),
      Seq(bytes(o.id.getBytes)))
    val rollup = UTXO(v2(ctx).rollupFeeBox, feeErg, Seq(Token(litId, plan.rollRouted.toLong - rollShort)))
    val tx = buildMined(ctx, b.lender,
      Seq(spent,
        hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, hubShare, hubOut, 0L, 0L)),
        clIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, clShare, clQuote.amountOut, 0L, 0L)),
        filled, b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))),
      Seq(b.successor(spent, LD2Settlement.listHash(updated)), nextHub, nextCl, payout, rollup),
      b.producer.getAddress, b.guardData)
    (tx, updated)
  }

  /** Do two venues sit inside each other's no-arb band? */
  private def inBand(after: Seq[Entry]): Boolean = !above(after(0), after(1)) && !above(after(1), after(0))

  /** The hub's ERG share that leaves the hub and the position closest in price, as the builder would pick. */
  private def balancedSplit(ctx: BlockchainContext): Long = {
    val position = Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)))
    (130 to 160).map(_ * erg / 10).minBy { hubShare =>
      val h = hub.reserves.swap(hubShare, xIn = true, hub.policy(1), hub.policy(3)).get.reserves
      val c = position.reserves.swap(20L * erg - hubShare, xIn = true, ClPolicy(1), ClPolicy(2)).get.reserves
      val hubPrice = BigDecimal(h.realY) / BigDecimal(h.realX)
      val clPrice = BigDecimal(c.realY + c.virtualY) / BigDecimal(c.realX + c.virtualX)
      (hubPrice - clPrice).abs
    }
  }

  property("A routed order splits its saving 65/20/15 and pays each V2 pool on the route by the X it moved") {
    withCtx { ctx =>
      val b = Block(ctx)
      val split = balancedSplit(ctx)
      val (balanced, after) = routedBatch(b, split)
      assert(inBand(after), "the balanced split leaves the hub and the position inside each other's band")
      accepts(b.producer, balanced)
      rejectsAtSigning(b.producer, routedBatch(b, split, clShort = 1L)._1)
      rejectsAtSigning(b.producer, routedBatch(b, split, rollShort = 1L)._1)
    }
  }

  property("A batch may not leave a traded V2 pool outside the no-arb band of another listed venue") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (lopsided, after) = routedBatch(b, 19L * erg)
      assert(!inBand(after), "19 ERG through the hub leaves it outside the position's band")
      rejectsAtSigning(b.producer, lopsided)
    }
  }

  property("A batch crosses at the hub's midpoint, routes the residual and pays everyone their share") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, hubBatch(b))
    }
  }

  property("A batch holds every order to its side's uniform rate and its own maxDropBps") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, hubBatch(b, payShort = 0))
      rejectsAtSigning(b.producer, hubBatch(b, payShort = 2))
      // At one rate per side, the 5 ERG order pays the 10 ERG order's slippage: 4% off its own quote.
      rejectsAtSigning(b.producer, hubBatch(b, maxDropSmall = 100L))
    }
  }

  property("A batch pays the CoW LP fee to the hub and the rollup its fees, and needs the listed state") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, hubBatch(b, lpShort = true))
      rejectsAtSigning(b.producer, hubBatch(b, rollupShort = true))
      rejectsAtSigning(b.producer, hubBatch(b, staleHash = true))
    }
  }

  // ─── CoW midpoint ──────────────────────────────────────────────────────────────────────

  private val ergoDexLit = 99500000000L

  /**
   * A 15 ERG seller and a 29.95 LIT seller cross exactly at the mean of the hub (2.0 LIT per ERG,
   * 100 ERG real X) and an ErgoDEX pool (1.99, 50 ERG real X): 299.5 / 150. Nothing routes, and the
   * hub takes the CoW LP fee as a deposit-only leg. `atHubMid` pays both sides at the hub's own price.
   */
  private def meanBatch(b: Block, atHubMid: Boolean = false): (UnsignedTransaction, LD2Settlement.Batch) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val legacyIn = inputAt(legacyPool(ctx, 50L * erg, ergoDexLit), ctx, 5, "65" * 32)
    val hubE = hubEntry(hubIn, pool)
    val legacyE = legacyEntry(legacyIn, 50L * erg, ergoDexLit)
    val (ergIn, litIn) = (15L * erg, 29950000000L)
    val plan = LD2Settlement.batch(params, if (atHubMid) Seq(hubE) else Seq(hubE, legacyE), BigInt(ergIn), BigInt(litIn),
      0, 0, netY = 0, netX = 0, v2OnRoute = true)
    val next = pool.advance(plan.cowLpX.toLong, plan.cowLpY.toLong)
    val nextBox = next.box(ctx).setCreationHeight(b.height)
    val nextE = hubE.copy(state = LD2Settlement.stateOf(inputAt(nextBox, ctx, 0)))
    val orders = Seq(order(b, ergIn, sellsErg = true, 1000L, 2), order(b, litIn, sellsErg = false, 1000L, 3))
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(Seq(hubE, legacyE))), 0,
      6.toByte -> entryColl(Seq(hubE, legacyE)), 9.toByte -> legsVar((0, (1, 1))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val payouts = Seq(
      UTXO(contractOf(b.trader), refund, Seq(Token(litId, plan.owedFor(BigInt(ergIn), sellsX = true).toLong)),
        Seq(bytes(orders(0).id.getBytes))),
      UTXO(contractOf(b.trader), refund + plan.owedFor(BigInt(litIn), sellsX = false).toLong, Seq.empty,
        Seq(bytes(orders(1).id.getBytes))))
    val filled = orders.zipWithIndex.map { case (o, i) =>
      o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(2 + i))
    }
    val rollup = UTXO(v2(ctx).rollupFeeBox, 2L * feeErg + plan.cowRollX.toLong, Seq(Token(litId, plan.cowRollY.toLong)))
    val tx = buildMined(ctx, b.lender,
      Seq(spent, hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, 0L, 0L, 0L, 0L))) ++ filled :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, LD2Settlement.listHash(Seq(nextE, legacyE))), nextBox) ++ payouts :+ rollup,
      b.producer.getAddress, b.guardData)
    (tx, plan)
  }

  property("Orders cross at the listed venues' previous-block prices, weighted by real X reserves") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (mean, plan) = meanBatch(b)
      assert(plan.residualX == 0 && plan.residualY == 0 && plan.crossX == BigInt(15L * erg),
        "both sides cross in full at the weighted mean")
      accepts(b.producer, mean)
      // At the hub's 2.0 alone, the LIT seller gets 0.025 ERG less than the weighted mean pays.
      val (hubOnly, hubPlan) = meanBatch(b, atHubMid = true)
      assert(hubPlan.crossX < plan.crossX)
      rejectsAtSigning(b.producer, hubOnly)
    }
  }

  // ─── arbitrage without orders ──────────────────────────────────────────────────────────

  /** A CL position at 2.4 LIT per ERG, against the hub's 2.0. */
  private val dearPosition = Position(ErgLit, Reserves(10L * erg, 24L * erg, BigInt(30L * erg), BigInt(72L * erg)))

  /**
   * A batch with no orders: `ergIn` ERG into the dear position and all the LIT it pays into the hub.
   * The ERG surplus splits by the rebate between the two pools, by the X each moved, and the rollup.
   */
  private def arbBatch(b: Block, ergIn: Long, hubShort: Long = 0L, rollShort: Long = 0L): (UnsignedTransaction, Seq[Entry]) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val clIn = poolInput(ctx, dearPosition.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
    val hubE = hubEntry(hubIn, pool)
    val clE = Entry(positionId.getBytes, LD2Settlement.stateOf(clIn), LD2Settlement.ErgId, litId.getBytes, LD2Settlement.KindCL,
      ClPolicy(1), 10L * erg, 24L * erg, 30L * erg, 72L * erg, 10L * erg, 24L * erg)
    val clQuote = dearPosition.reserves.swap(ergIn, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val litIn = clQuote.amountOut
    val ergOut = pool.reserves.swap(litIn, xIn = false, pool.policy(1), pool.policy(3)).get.amountOut
    val surplus = BigInt(ergOut - ergIn)
    val lpArb = surplus * params.rebateBps / 10000
    val hubLp = (lpArb * ergOut / (ergIn + ergOut)).toLong - hubShort
    val clLp = (lpArb * ergIn / (ergIn + ergOut)).toLong
    val (nextPool, _) = pool.swapped(litIn, xIn = false, pool.policy(1), pool.policy(3), extra = (hubLp, 0L))
    val nextPos = dearPosition.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX + clLp, pendingY = clQuote.feeY)
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextCl = nextPos.box(ctx).setCreationHeight(b.height)
    val updated = Seq(
      hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHub, ctx, 0)), curX = nextPool.reserves.realX, curY = nextPool.reserves.realY),
      clE.copy(state = LD2Settlement.stateOf(inputAt(nextCl, ctx, 0)), curX = nextPos.reserves.realX, curY = nextPos.reserves.realY))
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(Seq(hubE, clE))), 0,
      6.toByte -> entryColl(Seq(hubE, clE)), 9.toByte -> legsVar((0, (1, 1)), (1, (2, 2))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val tx = buildMined(ctx, b.lender,
      Seq(spent,
        hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(0L, litIn, ergOut, 0L, 0L)),
        clIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, ergIn, litIn, 0L, 0L)),
        b.producerInput(5L * erg)),
      Seq(b.successor(spent, LD2Settlement.listHash(updated)), nextHub, nextCl,
        UTXO(v2(ctx).rollupFeeBox, (surplus - lpArb).toLong - rollShort, Seq.empty)),
      b.producer.getAddress, b.guardData)
    (tx, updated)
  }

  property("With no orders, venue legs are an arb whose surplus splits by the rebate between the pools and the rollup") {
    withCtx { ctx =>
      val b = Block(ctx)
      val ergIn = (1 to 60).map(_ * erg / 10).minBy { a =>
        val c = dearPosition.reserves.swap(a, xIn = true, ClPolicy(1), ClPolicy(2)).get
        val h = hub.reserves.swap(c.amountOut, xIn = false, hub.policy(1), hub.policy(3)).get.reserves
        val clPrice = BigDecimal(c.reserves.realY + c.reserves.virtualY) / BigDecimal(c.reserves.realX + c.reserves.virtualX)
        (BigDecimal(h.realY) / BigDecimal(h.realX) - clPrice).abs
      }
      val (arb, after) = arbBatch(b, ergIn)
      assert(inBand(after), "the arb leaves the hub and the position inside each other's band")
      accepts(b.producer, arb)
      rejectsAtSigning(b.producer, arbBatch(b, ergIn, hubShort = 1L)._1)
      rejectsAtSigning(b.producer, arbBatch(b, ergIn, rollShort = 1L)._1)
    }
  }

  // ─── rollup sales and burns ────────────────────────────────────────────────────────────

  /** Where the 100 unlisted tokens in a released fee box end up. */
  private sealed trait Foreign
  private case object Burned extends Foreign
  private case object Kept extends Foreign
  private case object Taken extends Foreign

  /**
   * A released fee box sells `soldLit` LIT beside an ERG seller of `ergIn` and a LIT seller of
   * `litIn`, the hub the only venue. The fee box also holds 100 of an unlisted token.
   */
  private def rollupBatch(b: Block, ergIn: Long, litIn: Long, soldLit: Long, p: Params = params,
                          feeShort: Boolean = false, foreign: Foreign = Burned): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val sides = Seq((ergIn, true), (litIn, false)).filter(_._1 > 0)
    val orders = sides.zipWithIndex.map { case ((amount, sellsErg), i) => order(b, amount, sellsErg, 1000L, 2 + i) }
    val feeValue = erg / 10
    val feeIn = inputAt(UTXO(v2(ctx).rollupFeeBox, feeValue, Seq(Token(litId, soldLit), Token(tokenA, 100L))),
      ctx, 2 + orders.size, "8d" + "0" * 62)
      .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))

    def plan(netX: BigInt, netY: BigInt) =
      LD2Settlement.batch(p, Seq(entry), orderedX = BigInt(ergIn), orderedY = BigInt(litIn), soldX = 0,
        soldY = BigInt(soldLit), netY = netY, netX = netX, v2OnRoute = true)
    val crossed = plan(0, 0)
    val xIn = crossed.residualX > 0
    val residual = (if (xIn) crossed.residualX else crossed.residualY).toLong
    val (nextPool, out) = pool.swapped(residual, xIn, pool.policy(1), pool.policy(3),
      extra = (crossed.cowLpX.toLong, crossed.cowLpY.toLong))
    val batch = if (xIn) plan(BigInt(residual), BigInt(-out)) else plan(BigInt(-out), BigInt(residual))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextEntry = entry.copy(state = LD2Settlement.stateOf(inputAt(nextBox, ctx, 0)),
      curX = nextPool.reserves.realX, curY = nextPool.reserves.realY)

    val leg = hubIn.withCtxVar(2.toByte, ErgoValue.of(0))
      .withCtxVar(4.toByte, longs(if (xIn) 1L else 0L, residual, out, 0L, 0L))
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(Seq(entry)), p), 0,
      6.toByte -> entryColl(Seq(entry)),
      9.toByte -> ErgoValue.of(Colls.fromArray(Array((0, (1, 1)))), ErgoType.pairType(scalaIntType,
        ErgoType.pairType(scalaIntType, scalaIntType))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, soldLit))
    val payouts = orders.zip(sides).map { case (o, (amount, sellsErg)) =>
      val owed = batch.owedFor(BigInt(amount), sellsErg).toLong
      if (sellsErg) UTXO(contractOf(b.trader), refund, Seq(Token(litId, owed)), Seq(bytes(o.id.getBytes)))
      else UTXO(contractOf(b.trader), refund + owed, Seq.empty, Seq(bytes(o.id.getBytes)))
    }
    val filled = orders.zipWithIndex.map { case (o, i) =>
      o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(2 + i))
    }
    // The rollup's LIT income is its CoW share; it sold everything it held.
    val rollupErg = feeValue + feeErg * orders.size + batch.cowRollX + batch.owedFor(BigInt(soldLit), sellsX = false)
    val rollupTokens = (if (batch.cowRollY > 0) Seq(Token(litId, batch.cowRollY.toLong)) else Seq.empty) ++
      (if (foreign == Kept) Seq(Token(tokenA, 100L)) else Seq.empty)
    val rollup = UTXO(v2(ctx).rollupFeeBox, rollupErg.toLong - (if (feeShort) 1L else 0L), rollupTokens)
    buildMined(ctx, b.lender, Seq(spent, leg) ++ filled ++ Seq(feeIn, b.producerInput(5L * erg)),
      Seq(b.successor(spent, LD2Settlement.listHash(Seq(nextEntry))), nextBox) ++ payouts :+ rollup,
      b.producer.getAddress, b.guardData, burn = if (foreign == Burned) Seq(Token(tokenA, 100L)) else Seq.empty)
  }

  property("The rollup's tokens sell at the batch's rate, within parameter 6 of their best quote") {
    withCtx { ctx =>
      val b = Block(ctx)
      // 8 LIT cross a 10 ERG seller at the hub's midpoint.
      accepts(b.producer, rollupBatch(b, 10L * erg, 0L, 8L * erg))
      rejectsAtSigning(b.producer, rollupBatch(b, 10L * erg, 0L, 8L * erg, feeShort = true))
      // Beside a 40 LIT seller, 2 LIT take the batch's slippage: about 16% below their own quote.
      rejectsAtSigning(b.producer, rollupBatch(b, 0L, 40L * erg, 2L * erg))
      accepts(b.producer, rollupBatch(b, 0L, 40L * erg, 2L * erg, p = params.copy(rollupSellDropBps = 2000L)))
    }
  }

  property("Unlisted tokens a fee box releases are burned or kept in fee boxes, never taken") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, rollupBatch(b, 10L * erg, 0L, 8L * erg, foreign = Kept))
      rejectsAtSigning(b.producer, rollupBatch(b, 10L * erg, 0L, 8L * erg, foreign = Taken))
    }
  }

  // ─── legacy venues ─────────────────────────────────────────────────────────────────────

  private val legacyNft2 = org.ergoplatform.sdk.ErgoId.create("6a" * 32)

  private def legsVar(legs: (Int, (Int, Int))*): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(legs.toArray), ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))

  /**
   * One 20 ERG order routed across the hub and an ErgoDEX pool of half its depth. `skim` LIT more
   * than the ErgoDEX curve pays leaves that pool for the producer. Returns the batch and both
   * venues' entries after it.
   */
  private def legacyRoute(b: Block, hubShare: Long, skim: Long = 0L): (UnsignedTransaction, Seq[Entry]) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val legacyIn = inputAt(legacyPool(ctx, 50L * erg, 100L * erg), ctx, 2, "62" * 32)
    val hubE = hubEntry(hubIn, pool)
    val legacyE = legacyEntry(legacyIn, 50L * erg, 100L * erg)
    val amount = 20L * erg
    val legacyShare = amount - hubShare
    val legacyOut = ergoDexOut(50L * erg, 100L * erg, legacyShare)
    val hubOut = pool.reserves.swap(hubShare, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val plan = LD2Settlement.batch(params, Seq(hubE, legacyE), BigInt(amount), 0, 0, 0,
      netY = BigInt(-(hubOut + legacyOut)), netX = BigInt(amount), v2OnRoute = true)
    // Only V2 legs share the routed LP part, so the hub takes all of it.
    val (nextPool, _) = pool.swapped(hubShare, xIn = true, pool.policy(1), pool.policy(3), extra = (0L, plan.lpRouted.toLong))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextLegacy = legacyPool(ctx, 50L * erg + legacyShare, 100L * erg - legacyOut - skim).setCreationHeight(b.height)
    val updated = Seq(
      hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHub, ctx, 0)), curX = nextPool.reserves.realX, curY = nextPool.reserves.realY),
      legacyE.copy(state = LD2Settlement.stateOf(inputAt(nextLegacy, ctx, 0)), curX = 50L * erg + legacyShare,
        curY = 100L * erg - legacyOut - skim))

    val o = inputAt(UTXO(v2(ctx).order, amount + feeErg + refund, Seq.empty, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(Seq(poolNft.getBytes, legacyNft.getBytes)),
      longs(amount, 1L, 1000L, feeErg, 0L, 0L, 1000000L),
      ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(litId.getBytes)), ErgoValue.of(b.trader.getAddress.getSigmaBoolean))),
      ctx, 3, "8e" + "0" * 62)
    val filled = o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(3))
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(Seq(hubE, legacyE))), 0,
      6.toByte -> entryColl(Seq(hubE, legacyE)), 9.toByte -> legsVar((0, (1, 1)), (1, (2, 2))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val payout = UTXO(contractOf(b.trader), refund, Seq(Token(litId, plan.owedFor(BigInt(amount), sellsX = true).toLong)),
      Seq(bytes(o.id.getBytes)))
    val rollup = UTXO(v2(ctx).rollupFeeBox, feeErg, Seq(Token(litId, plan.rollRouted.toLong)))
    val tx = buildMined(ctx, b.lender,
      Seq(spent,
        hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, hubShare, hubOut, 0L, 0L)),
        legacyIn, filled, b.producerInput(5L * erg)),
      Seq(b.successor(spent, LD2Settlement.listHash(updated)), nextHub, nextLegacy, payout, rollup),
      b.producer.getAddress, b.guardData)
    (tx, updated)
  }

  property("An ErgoDEX pool can be a leg: the logic reads its reserve change, and only V2 legs share the LP part") {
    withCtx { ctx =>
      val b = Block(ctx)
      val split = (120 to 150).map(_ * erg / 10).minBy { hubShare =>
        val h = hub.reserves.swap(hubShare, xIn = true, hub.policy(1), hub.policy(3)).get.reserves
        val legacyErg = 50L * erg + 20L * erg - hubShare
        val legacyLit = 100L * erg - ergoDexOut(50L * erg, 100L * erg, 20L * erg - hubShare)
        (BigDecimal(h.realY) / BigDecimal(h.realX) - BigDecimal(legacyLit) / BigDecimal(legacyErg)).abs
      }
      val (balanced, after) = legacyRoute(b, split)
      assert(inBand(after), "the balanced split leaves the hub and the ErgoDEX pool inside each other's band")
      accepts(b.producer, balanced)
      // LIT skimmed from the ErgoDEX leg counts as route output, owed to the trader, the hub and the rollup.
      rejectsAtSigning(b.producer, legacyRoute(b, split, skim = 1000L)._1)
    }
  }

  /** A 5 ERG order through the hub alone, with `others` listed beside it. Returns the batch and the hub's entry after it. */
  private def hubAlone(b: Block, others: Seq[Entry]): (UnsignedTransaction, Entry) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = hubEntry(hubIn, pool)
    val listed = hubE +: others
    val amount = 5L * erg
    val (nextPool, out) = pool.swapped(amount, xIn = true, pool.policy(1), pool.policy(3))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val after = hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHub, ctx, 0)),
      curX = nextPool.reserves.realX, curY = nextPool.reserves.realY)
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, 0, 0,
      netY = BigInt(-out), netX = BigInt(amount), v2OnRoute = true)
    val o = order(b, amount, sellsErg = true, 1000L, 2)
    val spent = b.spend(b.singleton(b.height, LD2Settlement.listHash(listed)), 0,
      6.toByte -> entryColl(listed), 9.toByte -> legsVar((0, (1, 1))),
      10.toByte -> ErgoValue.pairOf(bytes(LD2Settlement.ErgId), bytes(litId.getBytes)),
      11.toByte -> longs(0L, 0L))
    val payout = UTXO(contractOf(b.trader), refund, Seq(Token(litId, plan.owedFor(BigInt(amount), sellsX = true).toLong)),
      Seq(bytes(o.id.getBytes)))
    val filled = o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(2))
    val tx = buildMined(ctx, b.lender,
      Seq(spent, hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, amount, out, 0L, 0L)),
        filled, b.producerInput(5L * erg)),
      Seq(b.successor(spent, LD2Settlement.listHash(after +: others)), nextHub, payout,
        UTXO(v2(ctx).rollupFeeBox, feeErg, Seq.empty)),
      b.producer.getAddress, b.guardData)
    (tx, after)
  }

  property("Between two ErgoDEX pools that disagree, a traded V2 pool only has to sit between them") {
    withCtx { ctx =>
      val b = Block(ctx)
      val cheap = inputAt(legacyPool(ctx, 20L * erg, 34L * erg), ctx, 5, "63" * 32)
      val dear = inputAt(legacyPool(ctx, 20L * erg, 40L * erg, legacyNft2), ctx, 6, "64" * 32)
      val cheapE = legacyEntry(cheap, 20L * erg, 34L * erg)
      val dearE = legacyEntry(dear, 20L * erg, 40L * erg, legacyNft2)
      val (between, after) = hubAlone(b, Seq(cheapE, dearE))
      assert(above(after, cheapE) && above(dearE, after), "the hub ends between the two, outside both bands")
      accepts(b.producer, between)
      rejectsAtSigning(b.producer, hubAlone(b, Seq(cheapE))._1)
    }
  }
}
