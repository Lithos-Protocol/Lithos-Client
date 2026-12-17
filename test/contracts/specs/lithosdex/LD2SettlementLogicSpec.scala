package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lithosdex.v2.LD2Scripts.{OpRefresh, OpSettle}
import lithosdex.{LDHelpers, LDLiquidityPool}
import lithosdex.v2.{LD2BuyLits, LD2CandidateContext, LD2Chains, LD2FeeAuctions, LD2RollupFees, LD2Scripts, LD2Settlement, LD2SettlementBuilder, LD2Streams}
import lithosdex.v2.LD2Settlement.{Entry, ErgId, Leg, Params}
import lithosdex.v2.LD2SwapMath.Reserves
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.io.Source

/** The first settlement logic behind the real singleton guard: initialization and one-pair batches. */
class LD2SettlementLogicSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val params = Params()
  private val lit: Array[Byte] = litId.getBytes
  private val tokenABytes: Array[Byte] = tokenA.getBytes
  private val lpNft = ErgoId.create("68" * 32)
  private val legacyNft = ErgoId.create("69" * 32)
  private val legacyNft2 = ErgoId.create("6a" * 32)
  private val positionId2 = ErgoId.create("6b" * 32)
  private val ergANft = ErgoId.create("6c" * 32)
  private val feeErg = params.minLithosFeeErg
  /** What the rollup keeps of an ERG-only order's fee; the rest goes into the producer's LD2_BuyLit box. */
  private val rollFee = feeErg - params.buyLitErg
  private val refund = 2000000L

  private def script(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  /** Stand-ins for the ErgoDEX pool kinds: the logic reads their layout, never their scripts. */
  private def legacyTypes(ctx: BlockchainContext): Seq[Contract] =
    Seq(script(ctx, "{ sigmaProp(HEIGHT > 2) }"), script(ctx, "{ sigmaProp(HEIGHT > 3) }"))

  /** Kinds 0 to 5: the two V2 types, the two ErgoDEX stand-ins, the real V1 ERG/LIT hub script and
   *  the real Mew token/token pool tree. */
  private def venueTypes(ctx: BlockchainContext): Seq[Array[Byte]] =
    v2(ctx).poolTypes ++ legacyTypes(ctx).map(_.hashedPropBytes) :+
      LithosDexSpecBase.compiled(ctx).liquidityPool.hashedPropBytes :+ LD2Scripts.mewT2TPool.hashedPropBytes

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
  private case class Block(ctx: BlockchainContext, above: Boolean = false, at: Int = -1) {
    val height: Int = if (at > 0) at else if (above) ctx.getHeight + 1 else ctx.getHeight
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
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0))
    def producerInput(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(producer), value, tokens), ctx, 1, "73" * 32)

    def singleton(last: Int, state: Array[Byte], p: Params = params): UTXO =
      UTXO(v2(ctx).settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(v2(ctx).settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(last), bytes(state)), bytes(Array.fill[Byte](32)(7))))

    def successor(spent: InputUTXO, state: Array[Byte]): UTXO =
      spent.toUTXO.copy(registers = spent.registers.updated(4, ErgoValue.pairOf(ErgoValue.of(height), bytes(state)))
        .updated(5, bytes(spent.id.getBytes))).setCreationHeight(height)

    /** The singleton input with the guard's variables and `extra` logic variables: initialization when
     *  they carry a venue proof (CTX 7), otherwise the plain batch. */
    def spend(box: UTXO, successorIdx: Int, extra: (Byte, ErgoValue[_])*): InputUTXO =
      spendAs(if (extra.exists(_._1 == 7.toByte)) LD2Scripts.SubOpInit else LD2Scripts.SubOpPlain, box, successorIdx, extra: _*)

    /** The singleton input run under settlement op `subOp`. */
    def spendAs(subOp: Byte, box: UTXO, successorIdx: Int, extra: (Byte, ErgoValue[_])*): InputUTXO =
      extra.foldLeft(inputAt(box, ctx, 0, "71" * 32)
        .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(successorIdx))
        .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
        .withCtxVar(4.toByte, ErgoValue.of(2)).withCtxVar(5.toByte, ErgoValue.of(3))
        .withCtxVar(63.toByte, ErgoValue.of(subOp))
        .withCtxVar(64.toByte, bytes(v2(ctx).settlementOps(subOp).valueBytes))) { case (in, (key, value)) => in.withCtxVar(key, value) }

    def mined(inputs: Seq[InputUTXO], outputs: Seq[UTXO], burn: Seq[Token] = Seq.empty): UnsignedTransaction =
      buildMined(ctx, lender, inputs, outputs, producer.getAddress, guardData, height = height, burn = burn)
  }

  // ─── variables, venues and orders ──────────────────────────────────────────────────────

  private def entryColl(entries: Seq[Entry]): ErgoValue[_] = byteColls(entries.map(_.bytes))

  private def legsVar(legs: (Int, (Int, Int))*): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(legs.toArray), ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))

  /** A batch's logic variables: venue list, legs, pair, and the direction list earlier batches left. */
  private def batchVars(entries: Seq[Entry], legs: Seq[(Int, (Int, Int))], pair: (Array[Byte], Array[Byte]) = (ErgId, lit),
                        dirs: Seq[Array[Byte]] = Seq.empty): Seq[(Byte, ErgoValue[_])] =
    Seq(6.toByte -> entryColl(entries), 9.toByte -> legsVar(legs: _*),
      10.toByte -> ErgoValue.pairOf(bytes(pair._1), bytes(pair._2))) ++
      (if (dirs.nonEmpty) Seq(12.toByte -> byteColls(dirs)) else Seq.empty)

  private def stateHash(entries: Seq[Entry], dirs: Seq[Array[Byte]] = Seq.empty): Array[Byte] =
    LD2Settlement.stateHash(entries, dirs)

  /** The direction list after `plan` on `pair`, from `before`. */
  private def dirsAfter(plan: LD2Settlement.Batch, pair: (Array[Byte], Array[Byte]) = (ErgId, lit),
                        before: Seq[Array[Byte]] = Seq.empty): Seq[Array[Byte]] =
    plan.directionsAfter(pair._1, pair._2, before)

  private def hub: FullRange = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0))

  /** An ErgoDEX-layout ERG/LIT pool: value is the ERG reserve, tokens [NFT, LP, LIT], R4 the fee over 1,000. */
  private def legacyPool(ctx: BlockchainContext, ergReserve: Long, litReserve: Long, nft: ErgoId = legacyNft,
                         fee: Int = 997, lpHeld: Long = 1000L): UTXO =
    UTXO(legacyTypes(ctx).head, ergReserve, Seq(Token(nft, 1L), Token(lpNft, lpHeld), Token(litId, litReserve)),
      Seq(ErgoValue.of(fee)))

  /** An ErgoDEX ERG/LIT pool's entry, previous and current reserves alike. */
  private def legacyEntry(box: InputUTXO, ergReserve: Long, litReserve: Long, nft: ErgoId = legacyNft, fee: Int = 997): Entry =
    Entry(nft.getBytes, LD2Settlement.stateOf(box), ErgId, lit, LD2Settlement.KindErgoDexN2T,
      fee * 10L, ergReserve, litReserve, 0L, 0L, ergReserve, litReserve)

  /** A listed ErgoDEX ERG/LIT venue no batch here trades, so its state field is never checked. */
  private def listedLegacy(nft: ErgoId, ergReserve: Long, litReserve: Long, fee: Int = 997): Entry =
    Entry(nft.getBytes, Array.fill[Byte](32)(5), ErgId, lit, LD2Settlement.KindErgoDexN2T,
      fee * 10L, ergReserve, litReserve, 0L, 0L, ergReserve, litReserve)

  /** ErgoDEX's exact-input output at a fee over 1,000. */
  private def ergoDexOut(reserveIn: Long, reserveOut: Long, amountIn: Long, fee: Int = 997): Long =
    (BigInt(reserveOut) * amountIn * fee / (BigInt(reserveIn) * 1000 + BigInt(amountIn) * fee)).toLong

  private def hubEntryOf(pool: FullRange, state: Array[Byte] = Array.fill[Byte](32)(0)): Entry =
    Entry(pool.nft.getBytes, state, LD2Settlement.canon(pool.pair.x), pool.pair.y.getBytes, LD2Settlement.KindFullRange,
      pool.policy(1), pool.reserves.realX, pool.reserves.realY, 0L, 0L, pool.reserves.realX, pool.reserves.realY)

  private def hubEntry(box: InputUTXO, pool: FullRange): Entry = hubEntryOf(pool, LD2Settlement.stateOf(box))

  private def clEntryOf(position: Position, state: Array[Byte] = Array.fill[Byte](32)(0)): Entry = {
    val r = position.reserves
    Entry(position.id.getBytes, state, ErgId, lit, LD2Settlement.KindCL, position.policy(1),
      r.realX, r.realY, r.virtualX.toLong, r.virtualY.toLong, r.realX, r.realY)
  }

  private def clEntry(box: InputUTXO, position: Position): Entry = clEntryOf(position, LD2Settlement.stateOf(box))

  /** An entry after a batch: its successor's state and real reserves. */
  private def moved(entry: Entry, ctx: BlockchainContext, next: UTXO, reserves: Reserves): Entry =
    entry.copy(state = LD2Settlement.stateOf(inputAt(next, ctx, 0)), curX = reserves.realX, curY = reserves.realY)

  private def order(b: Block, amountIn: Long, in: Option[ErgoId], out: Option[ErgoId], maxDrop: Long, index: Int,
                    venues: Seq[ErgoId] = Seq(poolNft), cancelKey: Option[ErgoProver] = None, fee: Long = feeErg,
                    litFee: Long = 0L): InputUTXO = {
    val value = (if (in.isEmpty) amountIn else 0L) + fee + refund
    val sold = in.map(id => Token(id, if (id == litId) amountIn + litFee else amountIn)).toSeq
    val held = if (litFee > 0L && !in.contains(litId)) sold :+ Token(litId, litFee) else sold
    inputAt(UTXO(v2(b.ctx).order, value, held, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(venues.map(_.getBytes)),
      longs(amountIn, 1L, maxDrop, fee, litFee, 0L, 0L, 1000000L),
      ErgoValue.pairOf(bytes(in.fold(Array.emptyByteArray)(_.getBytes)), bytes(out.fold(Array.emptyByteArray)(_.getBytes))),
      ErgoValue.of(cancelKey.getOrElse(b.trader).getAddress.getSigmaBoolean))),
      b.ctx, index, "8" + index.toString + "a" + "0" * 61)
  }

  private def ergLitOrder(b: Block, amountIn: Long, sellsErg: Boolean, maxDrop: Long, index: Int,
                          venues: Seq[ErgoId] = Seq(poolNft), cancelKey: Option[ErgoProver] = None,
                          fee: Long = feeErg, litFee: Long = 0L): InputUTXO =
    order(b, amountIn, if (sellsErg) None else Some(litId), if (sellsErg) Some(litId) else None, maxDrop, index, venues,
      cancelKey, fee, litFee)

  /** An order spent beside the singleton at input 0, paying out at `payoutIdx`. */
  private def filled(o: InputUTXO, payoutIdx: Int, mode: Byte = 0): InputUTXO =
    o.withCtxVar(0.toByte, ErgoValue.of(mode)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(payoutIdx))

  private def paid(b: Block, o: InputUTXO, out: Option[ErgoId], owed: BigInt): UTXO =
    out.fold(UTXO(contractOf(b.trader), refund + owed.toLong, Seq.empty, Seq(bytes(o.id.getBytes))))(id =>
      UTXO(contractOf(b.trader), refund, Seq(Token(id, owed.toLong)), Seq(bytes(o.id.getBytes))))

  /**
   * A batch's rollup outputs on `pair`: `ergValue` nanoERG, and an auction for each token owed, with
   * the terms the logic pins at this block. `onPair` are the pair's listed entries.
   */
  private def rollupOuts(b: Block, onPair: Seq[Entry], ergValue: BigInt, owed: (ErgoId, BigInt)*): Seq[UTXO] = {
    val pairX = onPair.headOption.fold(ErgId)(_.tokenX)
    val auctions = owed.filter(_._2 > 0).map { case (id, amount) =>
      Token(id, amount.toLong) -> LD2Settlement.auctionTerms(onPair, onPair, pairX, id.getBytes, lit, amount.toLong, b.height)
    }
    LD2RollupFees.settlementOutputs(v2(b.ctx), ergValue.toLong, auctions).map(_.setCreationHeight(b.height))
  }

  /** The producer's LD2_BuyLit box for `count` ERG-only orders or external orders. */
  private def buyLitOut(b: Block, count: Int, p: Params = params): Seq[UTXO] =
    if (count == 0 || p.effectiveBuyLitErg == 0L) Seq.empty
    else Seq(LD2BuyLits.made(v2(b.ctx), contractOf(b.producer), count.toLong, p).setCreationHeight(b.height))

  /** A 1 LIT auction made long ago, now at its floor, bound as coordinator at `inputIdx`, and its payout. */
  private def floorAuction(ctx: BlockchainContext, inputIdx: Int, payoutIdx: Int): (InputUTXO, UTXO) = {
    val terms = Seq(erg, ctx.getHeight.toLong - 1000L, 15L, 4L)
    val in = inputAt(LD2FeeAuctions.output(v2(ctx), Token(litId, erg), terms, Parameters.MinFee), ctx, inputIdx, "8e" + "0" * 62)
    val bound = LD2FeeAuctions.buyInputs(Seq(LD2FeeAuctions.Auction(in, Token(litId, erg), terms)), payoutIdx, inputIdx).head
    (bound, LD2RollupFees.output(v2(ctx).rollupFeeBox, Parameters.MinFee, Some(in.id)))
  }

  /** A pool leg spent under Op 1 with its declared terms, beside the singleton at input 0. */
  private def legInput(input: InputUTXO, xIn: Boolean, amountIn: Long, amountOut: Long): InputUTXO =
    input.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(if (xIn) 1L else 0L, amountIn, amountOut, 0L, 0L))

  // ─── rates and bands ───────────────────────────────────────────────────────────────────

  /** Is a's price above b's by more than their fees absorb, at current reserves? As the logic checks it. */
  private def above(a: Entry, b: Entry): Boolean =
    (BigInt(a.curY) + a.virtualY) * (BigInt(b.curX) + b.virtualX) * a.feeNum * b.feeNum >
      (BigInt(b.curY) + b.virtualY) * (BigInt(a.curX) + a.virtualX) * 100000000L

  /** Is a's price above b's at all? */
  private def higher(a: Entry, b: Entry): Boolean =
    (BigInt(a.curY) + a.virtualY) * (BigInt(b.curX) + b.virtualX) > (BigInt(b.curY) + b.virtualY) * (BigInt(a.curX) + a.virtualX)

  /** Do two venues sit inside each other's no-arb band? */
  private def inBand(after: Seq[Entry]): Boolean = !above(after(0), after(1)) && !above(after(1), after(0))

  /** An entry after a swap of `share` into it; unchanged for no share. */
  private def hubAfter(entry: Entry, share: Long, xIn: Boolean): Entry =
    if (share <= 0) entry else {
      val r = hub.reserves.swap(share, xIn, hub.policy(1), hub.policy(3)).get.reserves
      entry.copy(curX = r.realX, curY = r.realY)
    }

  private def positionAfter(entry: Entry, position: Position, share: Long, xIn: Boolean): Entry =
    if (share <= 0) entry else {
      val r = position.reserves.swap(share, xIn, position.policy(1), position.policy(2)).get.reserves
      entry.copy(curX = r.realX, curY = r.realY)
    }

  /**
   * The largest share for venue a at which a's marginal rate still matches or beats b's, given both
   * venues' entries after taking their parts of `amount`: the split a builder routes at equal margins.
   */
  private def balancedShare(amount: Long, sellsX: Boolean)(after: Long => (Entry, Entry)): Long = {
    var low = 0L
    var high = amount
    while (low < high) {
      val mid = low + (high - low + 1) / 2
      val (a, other) = after(mid)
      if (LD2Settlement.rateAtLeast(a, other, sellsX, 0L)) low = mid else high = mid - 1
    }
    low
  }

  /** The same split by price alone, fees ignored. */
  private def priceShare(amount: Long, sellsX: Boolean)(after: Long => (Entry, Entry)): Long =
    balancedShare(amount, sellsX) { share =>
      val (a, other) = after(share)
      (a.copy(feeNum = 10000L), other.copy(feeNum = 10000L))
    }

  // ─── initialization ────────────────────────────────────────────────────────────────────

  /** Venue boxes in the parent block's UTXO set, and initializations listing some of them. */
  private case class Init(b: Block, venues: Seq[InputUTXO], tree: Tree) {
    def proofFor(inputs: Seq[InputUTXO]): Array[Byte] =
      tree.lookUp(inputs.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray

    /** Initialize with `entries` read from `inputs`, one each, as data inputs 4 onwards. */
    def tx(entries: Seq[Entry], inputs: Seq[InputUTXO], next: Option[Array[Byte]] = None, proof: Option[Array[Byte]] = None,
           extraInputs: Seq[InputUTXO] = Seq.empty, extraOutputs: Seq[UTXO] = Seq.empty,
           lastHeight: Int = b.height - 3): UnsignedTransaction = {
      val spent = b.spend(b.singleton(lastHeight, Array.fill[Byte](32)(1)), 0,
        6.toByte -> entryColl(entries), 7.toByte -> bytes(proof.getOrElse(proofFor(inputs))),
        8.toByte -> ErgoValue.of(Colls.fromArray(inputs.indices.map(_ + 4).toArray), scalaIntType))
      val child = LD2CandidateContext.child(b.ctx, b.height, b.lender.getAddress.getPublicKeyGE)
      TxBuilder(child.context).setInputs(Seq(spent, b.producerInput(erg)) ++ extraInputs: _*)
        .setOutputs(b.successor(spent, next.getOrElse(stateHash(entries))) +: extraOutputs: _*)
        .setDataInputs(b.guardData ++ inputs: _*).setPreHeader(child.preHeader)
        .buildTx(Parameters.MinFee, b.producer.getAddress)
    }
  }

  private def initialized(boxes: BlockchainContext => Seq[UTXO])(run: Init => Unit): Unit = {
    val (venues, tree) = withCtx { ctx =>
      val inputs = boxes(ctx).zipWithIndex.map { case (box, i) => inputAt(box, ctx, 4 + i, "8" + (2 + i).toString + "8" * 62) }
      (inputs, treeWith(inputs.map(in => in.id.getBytes -> in.bytes)))
    }
    withParent(tree.digest)(ctx => run(Init(Block(ctx, above = true), venues, tree)))
  }

  private val capPosition = Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(Long.MaxValue), BigInt(Long.MaxValue)))

  property("Initialization lists venues proven to be in the previous block's UTXO set, CL offsets up to the cap") {
    initialized(ctx => Seq(hub.box(ctx), legacyPool(ctx, 50L * erg, 100L * erg), capPosition.box(ctx))) { init =>
      val Seq(hubIn, legacyIn, clIn) = init.venues
      val hubE = hubEntry(hubIn, hub)
      val legacyE = legacyEntry(legacyIn, 50L * erg, 100L * erg)
      val clE = clEntry(clIn, capPosition)
      val good = Seq(hubE, legacyE, clE)
      accepts(init.b.producer, init.tx(good, init.venues))
      rejectsAtSigning(init.b.producer, init.tx(good, init.venues, next = Some(stateHash(good.reverse))))
      val inflated = Seq(hubE.copy(prevY = hubE.prevY + 1, curY = hubE.curY + 1), legacyE, clE)
      rejectsAtSigning(init.b.producer, init.tx(inflated, init.venues))
      val partial = treeWith(Seq(hubIn.id.getBytes -> hubIn.bytes))
      val wrongProof = partial.lookUp(hubIn.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      rejectsAtSigning(init.b.producer, init.tx(good, init.venues, proof = Some(wrongProof)))
    }
  }

  // A 0.001 ERG box under the CL guard listing 10^15 of fake reserves through negative pending
  // balances: no swap can spend it, so no arb could ever correct its price.
  private val fakeReserves = Position(ErgLit, Reserves(1000000000000000L, 1000000000000000L, BigInt(30L * erg), BigInt(60L * erg)),
    pendingX = -1000000000000000L, pendingY = -1000000000000000L, rentBuffer = 100000000L)

  property("Initialization refuses a venue box its own script would refuse to spend (H7-04)") {
    val aliasedHub = hub.copy(provision = litId, provisionGuardHash = Some(Array.fill[Byte](32)(9)))
    val aliasedLegacy = (ctx: BlockchainContext) =>
      UTXO(legacyTypes(ctx).head, 50L * erg, Seq(Token(legacyNft2, 1L), Token(litId, 1000L), Token(litId, 100L * erg)),
        Seq(ErgoValue.of(997)))
    initialized(ctx => Seq(hub.box(ctx), fakeReserves.box(ctx),
      capPosition.copy(id = positionId2).box(ctx).copy(tokens = Seq(Token(positionId2, 1L), Token(litId, 20L * erg))),
      legacyPool(ctx, 50L * erg, 100L * erg, fee = 0), aliasedHub.box(ctx), aliasedLegacy(ctx))) { init =>
      val Seq(hubIn, fakeIn, oneUnitIn, freeIn, aliasHubIn, aliasDexIn) = init.venues
      val hubE = hubEntry(hubIn, hub)
      accepts(init.b.producer, init.tx(Seq(hubE), Seq(hubIn)))
      rejectsAtSigning(init.b.producer, init.tx(Seq(hubE, clEntry(fakeIn, fakeReserves)), Seq(hubIn, fakeIn)))
      rejectsAtSigning(init.b.producer,
        init.tx(Seq(hubE, clEntry(oneUnitIn, capPosition.copy(id = positionId2))), Seq(hubIn, oneUnitIn)))
      rejectsAtSigning(init.b.producer,
        init.tx(Seq(hubE, legacyEntry(freeIn, 50L * erg, 100L * erg, fee = 0)), Seq(hubIn, freeIn)))
      rejectsAtSigning(init.b.producer,
        init.tx(Seq(hubE, hubEntry(aliasHubIn, aliasedHub.copy(reserves = Reserves(100L * erg, 200L * erg + 1000L, 0, 0)))),
          Seq(hubIn, aliasHubIn)))
      rejectsAtSigning(init.b.producer,
        init.tx(Seq(hubE, legacyEntry(aliasDexIn, 50L * erg, 100L * erg + 1000L, legacyNft2)), Seq(hubIn, aliasDexIn)))
    }
  }

  private val litAPool = FullRange(LitA, Reserves(100L * erg, 300L * erg, 0, 0), nft = pairPoolNft, vault = pairVaultNft,
    provision = pairProvToken)

  property("Initialization lists every pair in its one orientation (H7-05)") {
    initialized(ctx => Seq(hub.box(ctx), litAPool.box(ctx))) { init =>
      val Seq(hubIn, pairIn) = init.venues
      val hubE = hubEntry(hubIn, hub)
      val pairE = hubEntry(pairIn, litAPool)
      def flip(e: Entry) = e.copy(tokenX = e.tokenY, tokenY = e.tokenX, prevX = e.prevY, prevY = e.prevX,
        curX = e.curY, curY = e.curX)
      accepts(init.b.producer, init.tx(Seq(hubE, pairE), init.venues))
      rejectsAtSigning(init.b.producer, init.tx(Seq(flip(hubE), pairE), init.venues))
      rejectsAtSigning(init.b.producer, init.tx(Seq(hubE, flip(pairE)), init.venues))
    }
  }

  property("Initialization spends no fee box (H7-01)") {
    initialized(ctx => Seq(hub.box(ctx))) { init =>
      val hubE = hubEntry(init.venues.head, hub)
      val released = inputAt(UTXO(v2(init.b.ctx).rollupFeeBox, 3L * erg), init.b.ctx, 7, "8f" + "0" * 62)
        .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      accepts(init.b.producer, init.tx(Seq(hubE), init.venues))
      rejectsAtSigning(init.b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(released)))
    }
  }

  property("Initialization spends no stream, even one whose own terms its fill meets") {
    initialized(ctx => Seq(hub.box(ctx))) { init =>
      val b = init.b
      val hubE = hubEntry(init.venues.head, hub)
      val streamIn = streamInput(b, streamTerms(b, 2, -1, feeErg), 7, continued = false)
      val stream = LD2Streams.parse(streamIn, v2(b.ctx)).get
      val litIn = inputAt(UTXO(contractOf(b.producer), erg, Seq(Token(litId, 10L))), b.ctx, 8, "8d" * 32)
      accepts(b.producer, init.tx(Seq(hubE), init.venues))
      rejectsAtSigning(b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(streamFill(streamIn, 1, 2), litIn),
        extraOutputs = Seq(stream.settledPayout(10L), stream.carryOutputs(b.height).head)))
    }
  }

  property("Initialization spends no chain at its last hop and no surplus box, though each script alone allows it") {
    initialized(ctx => Seq(hub.box(ctx))) { init =>
      val b = init.b
      val scripts = v2(b.ctx)
      val hubE = hubEntry(init.venues.head, hub)
      accepts(b.producer, init.tx(Seq(hubE), init.venues))

      // A chain box made directly at the last hop of ERG -> LIT -> tokenA, holding 5 LIT. Its own
      // script lets the singleton's op 0 spend it once the recipient gets minOut of tokenA, which
      // the producer pays from its own box; the producer keeps the LIT.
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 10L * erg), LD2Chains.Step(Some(litId), 1L), LD2Chains.Step(Some(tokenA), 100L)),
        maxDropBps = 1000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = b.height + 100, venues = Vector(poolNft))
      val fresh = LD2Chains.parse(inputAt(LD2Chains.fund(scripts, contractOf(b.trader), b.trader.getAddress.getSigmaBoolean,
        terms), b.ctx, 7, "9a" * 32), scripts).get
      val record = LD2Settlement.HopRecord(10000L, legacy = false, 10L * erg, 5L * erg, 0L, 0L, Vector.empty)
      val lastHop = LD2Chains.parse(inputAt(fresh.continuation(5L * erg, 0L, record, b.height - 1), b.ctx, 7, "9b" * 32),
        scripts).get
      require(lastHop.lastHop)
      val tokenAIn = inputAt(UTXO(contractOf(b.producer), erg, Seq(Token(tokenA, 100L))), b.ctx, 8, "9c" * 32)
      val payout = UTXO(contractOf(b.trader), erg, Seq(Token(tokenA, 100L)), Seq(bytes(lastHop.origin)))
      refused("Initialization: chain at its last hop", b.producer, init.tx(Seq(hubE), init.venues,
        extraInputs = Seq(lastHop.settleLastHop(0, 1, -1), tokenAIn), extraOutputs = Seq(payout)))

      // A surplus box holding 2 ERG of shares. Its script needs only the singleton under op 0.
      val surplus = inputAt(LD2Chains.surplusBox(scripts, Vector(LD2Chains.SurplusShare(poolNft, ErgId, 2L * erg)),
        ErgId, 0L, Array.fill[Byte](32)(0x44), b.height - 1), b.ctx, 9, "9d" * 32).withCtxVar(1.toByte, ErgoValue.of(0))
      refused("Initialization: surplus box", b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(surplus)))
    }
  }

  /** [[rejectsAtSigning]], naming the negative in its failure, so a mutation run can tell which one was accepted. */
  private def refused(tag: String, prover: ErgoProver, tx: => UnsignedTransaction): Throwable =
    withClue(s"$tag: ")(rejectsAtSigning(prover, tx))

  // ─── one venue ─────────────────────────────────────────────────────────────────────────

  /** An ErgoDEX ERG/A pool listed beside the hub, on another pair. */
  private val offPairEntry = Entry(ergANft.getBytes, Array.fill[Byte](32)(3), ErgId, tokenABytes,
    LD2Settlement.KindErgoDexN2T, 9970L, 10L * erg, 10L * erg, 0L, 0L, 10L * erg, 10L * erg)

  /**
   * Two ERG sellers and one LIT seller on ERG/LIT, the hub the only venue on the pair. The LIT seller
   * crosses at the hub's midpoint, the ERG residual trades through the hub, and the hub also takes
   * the CoW LP fee. The parameters change one thing each for the negatives.
   */
  private def hubBatch(b: Block, maxDropSmall: Long = 1000L, payShort: Int = -1, lpShort: Boolean = false,
                       rollupShort: Boolean = false, staleHash: Boolean = false, cancelled: Int = -1,
                       pair: (Array[Byte], Array[Byte]) = (ErgId, lit), offPair: Boolean = false,
                       offPairNamed: Boolean = false, rollupTweak: Seq[UTXO] => Seq[UTXO] = identity,
                       withAuction: Boolean = false, lastHeight: Int = -1,
                       subOp: Byte = LD2Scripts.SubOpPlain, understated: Long = 0L): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val others = if (offPair) Seq(offPairEntry) else Seq.empty
    val firstVenues = Seq(poolNft) ++ (if (offPairNamed) Seq(ergANft) else Seq.empty)
    val amounts = Seq(10L * erg, 5L * erg, 6L * erg)
    // `understated`: the first order signs and holds that much more than the batch says it sold,
    // claiming the planned amount in variable 127; the extra ERG falls to the producer's change.
    val orders = Seq(ergLitOrder(b, amounts(0) + understated, sellsErg = true, 1000L, 2, firstVenues),
      ergLitOrder(b, amounts(1), sellsErg = true, maxDropSmall, 3),
      ergLitOrder(b, amounts(2), sellsErg = false, 1000L, 4, cancelKey = if (cancelled == 2) Some(b.producer) else None))

    val residual = 12L * erg
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(entry, residual, -quoteOut)
    val plan = LD2Settlement.batch(params, Seq(entry), 15L * erg, 6L * erg, Seq(leg))
    require(plan.residualX == residual, s"planned residual ${plan.residualX}")
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn = true, pool.policy(1), pool.policy(3),
      extra = (dueX.toLong - (if (lpShort) 1L else 0L), dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextEntry = moved(entry, ctx, nextBox, nextPool.reserves)
    val listed = stateHash(entry +: others)

    val spent = b.spendAs(subOp, b.singleton(if (lastHeight < 0) b.height else lastHeight,
      if (staleHash) Array.fill[Byte](32)(2) else listed), 0, batchVars(entry +: others, Seq((0, (1, 1))), pair): _*)
    val payouts = orders.zipWithIndex.map { case (o, i) =>
      val sellsErg = i < 2
      val owed = plan.owedFor(BigInt(amounts(i)), sellsErg) - (if (payShort == i) 1 else 0)
      paid(b, o, if (sellsErg) Some(litId) else None, owed)
    }
    val fills = orders.zipWithIndex.map { case (o, i) =>
      val fill = filled(o, 2 + i, if (i == cancelled) 1.toByte else 0.toByte)
      if (i == 0 && understated > 0L) fill.withCtxVar(127.toByte, ErgoValue.of(amounts(0))) else fill
    }
    val (rollX, rollY) = plan.rollup
    val rollup = rollupTweak(rollupOuts(b, Seq(entry), 3L * rollFee + rollX - (if (rollupShort) 1 else 0), litId -> rollY)) ++ buyLitOut(b, 3)
    val outputs = Seq(b.successor(spent, stateHash(nextEntry +: others, dirsAfter(plan))), nextBox) ++ payouts ++ rollup
    // A floor-priced auction from an earlier block, bought inside the batch: input 6, payout last.
    val bought = if (!withAuction) None else Some(floorAuction(ctx, 6, outputs.size))
    b.mined(Seq(spent, legInput(hubIn, xIn = true, residual, out)) ++ fills ++
        Seq(b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))) ++ bought.map(_._1).toSeq,
      outputs ++ bought.map(_._2).toSeq)
  }

  property("A batch crosses at the hub's midpoint, routes the residual and pays everyone their share") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, hubBatch(b))
    }
  }

  property("A batch runs under either batch op, never initialization, and only after the block's first spend") {
    withCtx { ctx =>
      val b = Block(ctx)
      // The chain op checks everything the plain op does, so a plain batch passes under it too.
      accepts(b.producer, hubBatch(b, subOp = LD2Scripts.SubOpChain))
      refused("batch under the initialization op", b.producer, hubBatch(b, subOp = LD2Scripts.SubOpInit))
      // The venue list the last spend left, at an earlier height: the block has not initialized, so
      // its state is last block's list, never proven against this block's parent.
      refused("plain batch at a fresh height", b.producer, hubBatch(b, lastHeight = b.height - 1))
      refused("chain batch at a fresh height", b.producer,
        hubBatch(b, lastHeight = b.height - 1, subOp = LD2Scripts.SubOpChain))
    }
  }

  property("Initialization runs only as the block's first spend") {
    initialized(ctx => Seq(hub.box(ctx), legacyPool(ctx, 50L * erg, 100L * erg))) { init =>
      val Seq(hubIn, legacyIn) = init.venues
      val good = Seq(hubEntry(hubIn, hub), legacyEntry(legacyIn, 50L * erg, 100L * erg))
      accepts(init.b.producer, init.tx(good, init.venues))
      // A second initialization would replace the block's venue list and direction list after a batch.
      refused("initialization after the block's first spend", init.b.producer,
        init.tx(good, init.venues, lastHeight = init.b.height))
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

  property("A fixed order sells exactly its signed amount: no context variable understates it") {
    withCtx { ctx =>
      val b = Block(ctx)
      // An order of 10.5 ERG settled as if it sold 10 ERG, the producer keeping 0.5 ERG. The order's own
      // floor still holds, so only the logic can refuse it.
      refused("order understated through variable 127", b.producer, hubBatch(b, understated = erg / 2))
      accepts(b.producer, hubBatch(b))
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

  property("Every order in a batch is spent as a settlement fill, never cancelled beside it (H7-02)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // The LIT seller's order carries the producer's cancel key and is spent under mode 1, which
      // skips the order's own terms check. The batch is otherwise the good one.
      rejectsAtSigning(b.producer, hubBatch(b, cancelled = 2))
    }
  }

  property("A batch trades its pair in its one orientation, and orders name only venues on it (H7-05)") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, hubBatch(b, pair = (lit, ErgId)))
      accepts(b.producer, hubBatch(b, offPair = true))
      rejectsAtSigning(b.producer, hubBatch(b, offPair = true, offPairNamed = true))
    }
  }

  /** A batch with no orders whose one leg, a hub idle for two years, moves nothing, spent under `op`. */
  private def idleLeg(b: Block, op: Byte): UnsignedTransaction = {
    val ctx = b.ctx
    val old = hub.box(ctx).setCreationHeight(b.height - 525601)
    val hubIn = poolInput(ctx, old, v2(ctx).fullRange, op, 1, 1)
    val entry = hubEntry(hubIn, hub)
    val next = hub.box(ctx).setCreationHeight(b.height)
    val after = entry.copy(state = LD2Settlement.stateOf(inputAt(next, ctx, 0)))
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(entry))), 0, batchVars(Seq(entry), Seq((0, (1, 1)))): _*)
    b.mined(Seq(spent, legInput(hubIn, xIn = true, 0L, 0L), b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(Seq(after))), next))
  }

  property("Every V2 leg is spent under Op 1, never Refresh, whose op never reads the declared terms (H7-03)") {
    withCtx { ctx =>
      val b = Block(ctx, at = ctx.getHeight + 600000)
      accepts(b.producer, idleLeg(b, OpSettle))
      rejectsAtSigning(b.producer, idleLeg(b, OpRefresh))
    }
  }

  // ─── streams ───────────────────────────────────────────────────────────────────────────

  private val streamOrigin: Array[Byte] = Array.fill[Byte](32)(0x5c)

  /** A stream selling 5 ERG chunks for LIT through the hub, `left` chunks left, two blocks apart. */
  private def streamTerms(b: Block, left: Int, nextFill: Int, fee: Long, expiry: Int = -1): LD2Streams.Terms =
    LD2Streams.Terms(None, Some(litId), 5L * erg, 1L, 1000L, fee, 0L, left, if (nextFill >= 0) nextFill else b.height, 2,
      if (expiry >= 0) expiry else b.height + 100, Vector(poolNft))

  /** A stream box at input `index`: fresh, or a continuation carrying its origin in R9. */
  private def streamInput(b: Block, terms: LD2Streams.Terms, index: Int, continued: Boolean): InputUTXO = {
    val fresh = LD2Streams.fund(v2(b.ctx), contractOf(b.trader), b.trader.getAddress.getSigmaBoolean, terms)
    inputAt(if (continued) fresh.copy(registers = fresh.registers :+ bytes(streamOrigin)) else fresh,
      b.ctx, index, "8" + index.toString + "c" + "0" * 61)
  }

  /** A stream input bound as a fill beside the singleton at input 0. */
  private def streamFill(in: InputUTXO, payoutIdx: Int, carryIdx: Int): InputUTXO =
    in.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(payoutIdx)).withCtxVar(3.toByte, ErgoValue.of(carryIdx))

  /**
   * One 5 ERG stream chunk beside a 6 LIT seller on ERG/LIT, the hub the only venue: the chunk
   * crosses part at the hub's midpoint and routes the rest. Outputs: singleton, hub, the chunk's
   * payout, the seller's payout, the stream's successor or last refund, the rollup's boxes. Each
   * parameter changes one thing for the negatives.
   */
  private def streamBatch(b: Block, left: Int = 3, continued: Boolean = false, nextFill: Int = -1, payShort: Long = 0L,
                          carryTweak: UTXO => UTXO = identity, merged: Boolean = false, fee: Long = feeErg,
                          payoutErg: Long = LD2Streams.PayoutBoxErg, expiry: Int = -1): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val streamIn = streamInput(b, streamTerms(b, left, nextFill, fee, expiry), 2, continued)
    val stream = LD2Streams.parse(streamIn, v2(ctx)).get
    val seller = ergLitOrder(b, 6L * erg, sellsErg = false, 1000L, 3)

    val residual = 2L * erg
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(entry, residual, -quoteOut)
    val plan = LD2Settlement.batch(params, Seq(entry), 5L * erg, 6L * erg, Seq(leg))
    require(plan.residualX == residual, s"planned residual ${plan.residualX}")
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextEntry = moved(entry, ctx, nextBox, nextPool.reserves)
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(entry))), 0, batchVars(Seq(entry), Seq((0, (1, 1)))): _*)

    val chunkPayout = stream.settledPayout((plan.owedFor(BigInt(5L * erg), sellsX = true) - payShort).toLong).copy(value = payoutErg)
    val carry = carryTweak(stream.carryOutputs(b.height).head)
    val payouts =
      if (merged) Seq(chunkPayout.copy(value = chunkPayout.value + carry.value), paid(b, seller, None, plan.owedFor(BigInt(6L * erg), sellsX = false)))
      else Seq(chunkPayout, paid(b, seller, None, plan.owedFor(BigInt(6L * erg), sellsX = false)), carry)
    val (rollX, rollY) = plan.rollup
    val rollup = rollupOuts(b, Seq(entry), BigInt(fee - params.buyLitErg) + rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 2)
    b.mined(Seq(spent, legInput(hubIn, xIn = true, residual, out), streamFill(streamIn, 2, if (merged) 2 else 4), filled(seller, 3),
        b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))),
      Seq(b.successor(spent, stateHash(Seq(nextEntry), dirsAfter(plan))), nextBox) ++ payouts ++ rollup)
  }

  property("A stream chunk fills as an order: it crosses, routes, pays a full fee tier and leaves the rest in a successor") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, streamBatch(b))
      accepts(b.producer, streamBatch(b, left = 2, continued = true))
    }
  }

  property("A stream's successor keeps every term but its chunks left and next fill, and holds the rest") {
    withCtx { ctx =>
      val b = Block(ctx)
      val heldTerms = streamTerms(b, 3, -1, feeErg).next(b.height).copy(nextFillHeight = b.height)
      rejectsAtSigning(b.producer, streamBatch(b, carryTweak = u => u.copy(registers = u.registers.updated(2, longs(heldTerms.fields: _*)))))
      rejectsAtSigning(b.producer, streamBatch(b, carryTweak = u => u.copy(value = u.value - 1L)))
      rejectsAtSigning(b.producer, streamBatch(b, continued = true, carryTweak = u => u.copy(registers = u.registers.updated(5, bytes(Array.fill[Byte](32)(1))))))
      rejectsAtSigning(b.producer, streamBatch(b, carryTweak = u => u.copy(registers = u.registers.updated(0, bytes(contractOf(b.producer).propBytes)))))
    }
  }

  property("A stream's last chunk refunds what is left in a box of its own, tagged with the stream's origin") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, streamBatch(b, left = 1, continued = true))
      rejectsAtSigning(b.producer, streamBatch(b, left = 1, continued = true, carryTweak = u => u.copy(value = u.value - 1L)))
      rejectsAtSigning(b.producer, streamBatch(b, left = 1, continued = true, carryTweak = u => u.copy(registers = Seq(bytes(Array.fill[Byte](32)(1))))))
      rejectsAtSigning(b.producer, streamBatch(b, left = 1, continued = true, merged = true))
    }
  }

  property("A stream chunk fills no sooner than its next fill height, at its side's rate, with a full fee tier and payout box") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, streamBatch(b, nextFill = b.height + 1))
      rejectsAtSigning(b.producer, streamBatch(b, payShort = 1L))
      rejectsAtSigning(b.producer, streamBatch(b, fee = feeErg - 1L))
      rejectsAtSigning(b.producer, streamBatch(b, payoutErg = LD2Streams.PayoutBoxErg - 1L))
    }
  }

  property("A stream chunk fills in its last interval and leaves a successor only the expiry refunds") {
    withCtx { ctx =>
      val b = Block(ctx)
      // Two blocks apart and expiring next block, so the successor's next fill falls after expiry
      accepts(b.producer, streamBatch(b, expiry = b.height + 1))
      val stream = LD2Streams.parse(streamInput(b, streamTerms(b, 3, -1, feeErg, b.height + 1), 2, continued = false), v2(ctx)).get
      val successor = LD2Streams.parse(inputAt(stream.carryOutputs(b.height).head, ctx, 2, "8d" + "0" * 62), v2(ctx)).get
      assert(successor.stream.nextFillHeight == b.height + 2 && successor.stream.chunksLeft == 2)
      assert(!successor.fillableAt(b.height + 1) && !successor.fillableAt(b.height + 2))
    }
  }

  // ─── routing ───────────────────────────────────────────────────────────────────────────

  private val basePosition =Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)))

  private case class Routed(tx: UnsignedTransaction, after: Seq[Entry], plan: LD2Settlement.Batch)

  /**
   * One order of `amount` routed across the hub and a CL position: `hubShare` through the hub, the
   * rest through the position. A venue with no share is listed but not a leg.
   */
  private def routedBatch(b: Block, hubShare: Long, amount: Long = 20L * erg, sellsErg: Boolean = true,
                          position: Position = basePosition, clShort: Long = 0L, rollShort: Long = 0L,
                          staleCl: Boolean = false): Routed = {
    val ctx = b.ctx
    val pool = hub
    val clShare = amount - hubShare
    val hubPos = 1
    val clPos = if (hubShare > 0) 2 else 1
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, hubPos)
    val clIn = poolInput(ctx, position.box(ctx), v2(ctx).cl, OpSettle, 2, clPos)
    val hubE = hubEntry(hubIn, pool)
    val clE = {
      val fresh = clEntry(clIn, position)
      if (staleCl) fresh.copy(state = LD2Settlement.stateOf(inputAt(position.copy(pendingX = 1L).box(ctx), ctx, 2))) else fresh
    }
    def flow(share: Long, out: Long): (BigInt, BigInt) = if (sellsErg) (BigInt(share), BigInt(-out)) else (BigInt(-out), BigInt(share))
    val hubQuote = if (hubShare > 0) Some(pool.reserves.swap(hubShare, sellsErg, pool.policy(1), pool.policy(3)).get) else None
    val clQuote = if (clShare > 0) Some(position.reserves.swap(clShare, sellsErg, position.policy(1), position.policy(2)).get) else None
    val hubLeg = hubQuote.map { q => val (fx, fy) = flow(hubShare, q.amountOut); Leg(hubE, fx, fy) }
    val clLeg = clQuote.map { q => val (fx, fy) = flow(clShare, q.amountOut); Leg(clE, fx, fy) }
    val legs = hubLeg.toSeq ++ clLeg.toSeq
    val plan = LD2Settlement.batch(params, Seq(hubE, clE), if (sellsErg) BigInt(amount) else 0,
      if (sellsErg) 0 else BigInt(amount), legs)

    val hubNext = hubLeg.map { leg =>
      val (dx, dy) = plan.lpDue(leg)
      pool.swapped(hubShare, sellsErg, pool.policy(1), pool.policy(3), extra = (dx.toLong, dy.toLong))
    }
    val clNext = clLeg.map { leg =>
      val (dx, dy) = plan.lpDue(leg)
      val q = clQuote.get
      position.copy(reserves = q.reserves, pendingX = q.feeX + dx.toLong - (if (sellsErg) 0L else clShort),
        pendingY = q.feeY + dy.toLong - (if (sellsErg) clShort else 0L))
    }
    val hubBox = hubNext.map(_._1.box(ctx).setCreationHeight(b.height))
    val clBox = clNext.map(_.box(ctx).setCreationHeight(b.height))
    val after = Seq(hubNext.fold(hubE)(n => moved(hubE, ctx, hubBox.get, n._1.reserves)),
      clNext.fold(clE)(n => moved(clE, ctx, clBox.get, n.reserves)))

    val legInputs = hubNext.map(n => legInput(hubIn, sellsErg, hubShare, n._2)).toSeq ++
      clQuote.map(q => legInput(clIn, sellsErg, clShare, q.amountOut)).toSeq
    val legVars = (hubLeg.map(_ => (0, (hubPos, hubPos))).toSeq ++ clLeg.map(_ => (1, (clPos, clPos))).toSeq)
    val o = ergLitOrder(b, amount, sellsErg, 1000L, 3, Seq(poolNft, position.id))
    val payoutIdx = 1 + legs.size
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, clE))), 0, batchVars(Seq(hubE, clE), legVars): _*)
    val payout = paid(b, o, if (sellsErg) Some(litId) else None, plan.owedFor(BigInt(amount), sellsErg))
    val (rollX, rollY) = plan.rollup
    val rollup = rollupOuts(b, Seq(hubE, clE), rollFee + rollX - (if (sellsErg) 0L else rollShort), litId -> (rollY - (if (sellsErg) rollShort else 0L))) ++ buyLitOut(b, 1)
    val tx = b.mined(Seq(spent) ++ legInputs ++ Seq(filled(o, payoutIdx), b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))),
      Seq(b.successor(spent, stateHash(after, dirsAfter(plan)))) ++ hubBox.toSeq ++ clBox.toSeq ++ Seq(payout) ++ rollup)
    Routed(tx, after, plan)
  }

  private val hubE0 = hubEntryOf(hub)
  private def clE0(position: Position): Entry = clEntryOf(position)

  /** The hub's share of `amount` at which the hub and `position` end at equal marginal rates. */
  private def hubClSplit(amount: Long, sellsErg: Boolean, position: Position = basePosition, byPrice: Boolean = false): Long = {
    val after = (share: Long) =>
      (hubAfter(hubE0, share, sellsErg), positionAfter(clE0(position), position, amount - share, sellsErg))
    if (byPrice) priceShare(amount, sellsErg)(after) else balancedShare(amount, sellsErg)(after)
  }

  property("A routed order splits its saving 65/20/15 and pays each V2 pool on the route by the X it moved") {
    withCtx { ctx =>
      val b = Block(ctx)
      val split = hubClSplit(20L * erg, sellsErg = true)
      val routed = routedBatch(b, split)
      assert(inBand(routed.after), "the balanced split leaves the hub and the position inside each other's band")
      assert(routed.plan.bestExecution(routed.after), "both legs end at equal marginal rates")
      val saving = routed.plan.lpRouted + routed.plan.rollRouted + (routed.plan.traderRouted - routed.plan.direct)
      assert(routed.plan.lpRouted > 0 && routed.plan.lpRouted * 10000 / saving == 1499 || routed.plan.lpRouted * 10000 / saving == 1500)
      assert(routed.plan.oneWay && routed.plan.surplusY == 0, "a routed batch carries no arb surplus")
      accepts(b.producer, routed.tx)
      rejectsAtSigning(b.producer, routedBatch(b, split, clShort = 1L).tx)
      rejectsAtSigning(b.producer, routedBatch(b, split, rollShort = 1L).tx)
    }
  }

  property("A LIT seller routes across the hub and a CL position the same way, its shares paid in ERG") {
    withCtx { ctx =>
      val b = Block(ctx)
      val amount = 40L * erg
      val split = hubClSplit(amount, sellsErg = false)
      val routed = routedBatch(b, split, amount, sellsErg = false)
      assert(inBand(routed.after) && routed.plan.bestExecution(routed.after))
      assert(routed.plan.lpRouted > 0)
      accepts(b.producer, routed.tx)
      rejectsAtSigning(b.producer, routedBatch(b, split, amount, sellsErg = false, clShort = 1L).tx)
    }
  }

  property("A batch may not leave a traded V2 pool outside the no-arb band of another listed venue") {
    withCtx { ctx =>
      val b = Block(ctx)
      val lopsided = routedBatch(b, 19L * erg)
      assert(!inBand(lopsided.after), "19 ERG through the hub leaves it outside the position's band")
      rejectsAtSigning(b.producer, lopsided.tx)
    }
  }

  property("Best execution: legs taking the residual end no worse at the margin than any usable venue (N3)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // 0.2 ERG all through the hub leaves both venues inside each other's band, but the unused
      // position still pays more at the margin.
      val small = 200000000L
      val hubOnly = routedBatch(b, small, small)
      assert(inBand(hubOnly.after) && !hubOnly.plan.bestExecution(hubOnly.after))
      rejectsAtSigning(b.producer, hubOnly.tx)
      val balanced = routedBatch(b, hubClSplit(small, sellsErg = true), small)
      assert(balanced.plan.bestExecution(balanced.after))
      accepts(b.producer, balanced.tx)

      // A producer's position charging 1% at the protected tier, split by price: inside the band,
      // but each unit it took paid 0.55% more than the hub would have charged.
      val dear = basePosition.copy(policy = Array(9800L, 9900L, 10L, 50000000L, 0L))
      val byPrice = routedBatch(b, hubClSplit(20L * erg, sellsErg = true, dear, byPrice = true), position = dear)
      assert(inBand(byPrice.after) && !byPrice.plan.bestExecution(byPrice.after))
      rejectsAtSigning(b.producer, byPrice.tx)
      val fair = routedBatch(b, hubClSplit(20L * erg, sellsErg = true, dear), position = dear)
      assert(inBand(fair.after) && fair.plan.bestExecution(fair.after))
      accepts(b.producer, fair.tx)
    }
  }

  property("A venue touched outside this chain cannot be a leg") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, routedBatch(b, hubClSplit(20L * erg, sellsErg = true), staleCl = true).tx)
    }
  }

  // ─── CoW midpoint and the CoW LP fee ───────────────────────────────────────────────────

  private val ergoDexLit = 99500000000L

  /**
   * An ERG seller and a LIT seller crossing in full against the hub (2.0 LIT per ERG, 100 ERG real X)
   * and an ErgoDEX pool (1.99, 50 ERG real X, fee `legacyFee` over 1,000), the hub taking the CoW LP
   * fee as a deposit-only leg. The plan prices with `planWith` and the listed venues `planVenues`.
   */
  private def meanBatch(b: Block, litIn: Long = 29950000000L, legacyFee: Int = 997,
                        hubOnlyPlan: Boolean = false): (UnsignedTransaction, LD2Settlement.Batch) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val legacyIn = inputAt(legacyPool(ctx, 50L * erg, ergoDexLit, fee = legacyFee), ctx, 5, "65" * 32)
    val hubE = hubEntry(hubIn, pool)
    val legacyE = legacyEntry(legacyIn, 50L * erg, ergoDexLit, fee = legacyFee)
    val ergIn = 15L * erg
    val leg = Leg(hubE, 0, 0)
    val plan = LD2Settlement.batch(params, if (hubOnlyPlan) Seq(hubE) else Seq(hubE, legacyE), BigInt(ergIn), BigInt(litIn),
      Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val next = pool.advance(dueX.toLong, dueY.toLong)
    val nextBox = next.box(ctx).setCreationHeight(b.height)
    val nextE = hubE.copy(state = LD2Settlement.stateOf(inputAt(nextBox, ctx, 0)))
    val orders = Seq(ergLitOrder(b, ergIn, sellsErg = true, 1000L, 2), ergLitOrder(b, litIn, sellsErg = false, 1000L, 3))
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, legacyE))), 0, batchVars(Seq(hubE, legacyE), Seq((0, (1, 1)))): _*)
    val payouts = Seq(paid(b, orders(0), Some(litId), plan.owedFor(BigInt(ergIn), sellsX = true)),
      paid(b, orders(1), None, plan.owedFor(BigInt(litIn), sellsX = false)))
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, 0L, 0L)) ++ orders.zipWithIndex.map { case (o, i) => filled(o, 2 + i) } :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(Seq(nextE, legacyE), dirsAfter(plan))), nextBox) ++ payouts ++
        rollupOuts(b, Seq(hubE, legacyE), 2L * rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 2))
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
      val (hubOnly, hubPlan) = meanBatch(b, hubOnlyPlan = true)
      assert(hubPlan.crossX < plan.crossX)
      rejectsAtSigning(b.producer, hubOnly)
    }
  }

  property("A venue charging more than the CoW cap does not move the CoW price") {
    withCtx { ctx =>
      val b = Block(ctx)
      // 15 ERG against 30 LIT cross exactly at the hub's 2.0. A 3% ErgoDEX pool at 1.99 is left out
      // of the midpoint; at 0.3% it pulls the price to 1.9967 and the same payouts fail.
      val (capped, plan) = meanBatch(b, litIn = 30L * erg, legacyFee = 970)
      assert(plan.residualX == 0 && plan.residualY == 0)
      accepts(b.producer, capped)
      rejectsAtSigning(b.producer, meanBatch(b, litIn = 30L * erg, legacyFee = 997, hubOnlyPlan = true)._1)
    }
  }

  // A producer's position that held 1 nanoERG and 1 raw LIT at the previous block, at 1.8e10 LIT per
  // nanoERG, and that a 1-nanoERG order emptied of its LIT earlier in this block. Out of range now,
  // it is skipped by the no-gap check, but the midpoint still reads its previous-block reserves.
  private val dustMid: Entry = Entry(positionId2.getBytes, Array.fill[Byte](32)(5), ErgId, lit, LD2Settlement.KindCL,
    ClPolicy(1), 1L, 1L, 1L, 36000000000L, 2L, 0L)

  /**
   * A 20 ERG seller and a 10 LIT seller beside the hub and `dustMid`, the ERG residual through the
   * hub. With `realXWeights`, the payouts follow a midpoint weighing each venue by its real X alone:
   * the dust then counts as 18 LIT, as a full-range pool holding 1 nanoERG and 18 LIT would.
   */
  private def dustMidBatch(b: Block, realXWeights: Boolean): (UnsignedTransaction, LD2Settlement.Batch) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = hubEntry(hubIn, pool)
    val listed = Seq(hubE, dustMid)
    val planned = if (realXWeights) Seq(hubE, dustMid.copy(prevY = 18000000000L, virtualX = 0L, virtualY = 0L)) else listed
    val (ergIn, litIn) = (20L * erg, 10L * erg)
    val residual = LD2Settlement.batch(params, planned, BigInt(ergIn), BigInt(litIn), Seq.empty).residualX.toLong
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(hubE, residual, -quoteOut)
    val plan = LD2Settlement.batch(params, planned, BigInt(ergIn), BigInt(litIn), Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val orders = Seq(ergLitOrder(b, ergIn, sellsErg = true, 1000L, 2), ergLitOrder(b, litIn, sellsErg = false, 1000L, 3))
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 0, batchVars(listed, Seq((0, (1, 1)))): _*)
    val payouts = Seq(paid(b, orders(0), Some(litId), plan.owedFor(BigInt(ergIn), sellsX = true)),
      paid(b, orders(1), None, plan.owedFor(BigInt(litIn), sellsX = false)))
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, residual, out)) ++
        orders.zipWithIndex.map { case (o, i) => filled(o, 2 + i) } :+ b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(Seq(moved(hubE, ctx, nextBox, nextPool.reserves), dustMid), dirsAfter(plan))), nextBox) ++
        payouts ++ rollupOuts(b, listed, 2L * rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 2))
    (tx, plan)
  }

  property("A dust CL position at an absurd price cannot set the CoW midpoint (D)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // Weighted by its smaller real side, the dust adds 1 raw LIT and no ERG.
      assert(LD2Settlement.midpoint(params, Seq(hubE0, dustMid)) == ((BigInt(200L * erg + 1), BigInt(100L * erg))))
      val (honest, plan) = dustMidBatch(b, realXWeights = false)
      accepts(b.producer, honest)
      val (skewed, skewedPlan) = dustMidBatch(b, realXWeights = true)
      assert(skewedPlan.crossX * 100 < plan.crossX * 93,
        "weighted by real X alone, the dust moves the cross price 9% against the LIT seller, inside its maxDropBps")
      rejectsAtSigning(b.producer, skewed)
    }
  }

  private val majorPosition = Position(ErgLit, Reserves(12L * erg, 24L * erg, BigInt(36L * erg), BigInt(72L * erg)))
  private val minorPosition = Position(ErgLit, Reserves(4L * erg, 8L * erg, BigInt(12L * erg), BigInt(24L * erg)))
  // 10.7% of the eligible ERG but 0.2% of the LIT: short of the minimum share in one currency.
  private val skewedPosition = Position(ErgLit, Reserves(12L * erg, 400000000L, BigInt(36L * erg), BigInt(95600000000L)))
  private val bigPosition = Position(ErgLit, Reserves(100L * erg, 200L * erg, BigInt(300L * erg), BigInt(600L * erg)))
  // Out of range at the previous block: no real LIT. At 2.25 LIT per ERG it would move the midpoint.
  private val emptyPosition = Position(ErgLit, Reserves(10L * erg, 0L, BigInt(30L * erg), BigInt(90L * erg)))

  /**
   * A 15 ERG seller and a 30 LIT seller crossing in full at 2.0 LIT per ERG. The hub and `positions`
   * are listed (or, with `dexOnly`, an ErgoDEX pool alone). `legs` names the venues, by list index,
   * that take their CoW share as deposit-only legs. `shortOf` underpays one leg by a raw LIT unit and
   * `dropUnowned` keeps from the rollup the CoW LP fee no leg is owed.
   */
  private def cowBatch(b: Block, positions: Seq[Position], legs: Seq[Int], p: Params = params, dexOnly: Boolean = false,
                       shortOf: Int = -1, dropUnowned: Boolean = false): (UnsignedTransaction, LD2Settlement.Batch) = {
    val ctx = b.ctx
    val pool = hub
    val positionsWithIds = positions.zipWithIndex.map { case (pos, i) => pos.copy(id = if (i == 0) positionId else positionId2) }
    val entries =
      if (dexOnly) Seq(legacyEntry(inputAt(legacyPool(ctx, 50L * erg, 100L * erg), ctx, 5, "65" * 32), 50L * erg, 100L * erg))
      else hubEntry(inputAt(pool.box(ctx), ctx, 1), pool) +:
        positionsWithIds.zipWithIndex.map { case (pos, i) => clEntry(inputAt(pos.box(ctx), ctx, 2 + i), pos) }
    val (ergIn, litIn) = (15L * erg, 30L * erg)
    val planLegs = legs.map(i => Leg(entries(i), 0, 0))
    val plan = LD2Settlement.batch(p, entries, BigInt(ergIn), BigInt(litIn), planLegs)
    require(plan.residualX == 0 && plan.residualY == 0, "both sides cross in full")

    val placed = legs.zipWithIndex.map { case (venue, place) =>
      val (dueX, dueY) = plan.lpDue(planLegs(place))
      val shortY = if (venue == shortOf) 1L else 0L
      val (input, next) =
        if (venue == 0) (poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1 + place),
          pool.advance(dueX.toLong, dueY.toLong - shortY).box(ctx))
        else {
          val pos = positionsWithIds(venue - 1)
          (poolInput(ctx, pos.box(ctx), v2(ctx).cl, OpSettle, 1 + venue, 1 + place),
            pos.copy(pendingX = pos.pendingX + dueX.toLong, pendingY = pos.pendingY + dueY.toLong - shortY).box(ctx))
        }
      val nextBox = next.setCreationHeight(b.height)
      (legInput(input, xIn = true, 0L, 0L), nextBox, venue -> entries(venue).copy(state = LD2Settlement.stateOf(inputAt(nextBox, ctx, 0))))
    }
    val after = entries.indices.map(i => placed.find(_._3._1 == i).fold(entries(i))(_._3._2))
    val venues = if (dexOnly) Seq(legacyNft) else Seq(poolNft)
    val orders = Seq(ergLitOrder(b, ergIn, sellsErg = true, 1000L, 7, venues), ergLitOrder(b, litIn, sellsErg = false, 1000L, 8, venues))
    val spent = b.spend(b.singleton(b.height, stateHash(entries), p), 0,
      batchVars(entries, legs.zipWithIndex.map { case (venue, place) => (venue, (1 + place, 1 + place)) }): _*)
    val payouts = Seq(paid(b, orders(0), Some(litId), plan.owedFor(BigInt(ergIn), sellsX = true)),
      paid(b, orders(1), None, plan.owedFor(BigInt(litIn), sellsX = false)))
    val (rollX, rollY) = plan.rollup
    val rollup = rollupOuts(b, entries, 2L * rollFee + rollX - (if (dropUnowned) plan.cowUnownedX else 0),
      litId -> (rollY - (if (dropUnowned) plan.cowUnownedY else 0))) ++ buyLitOut(b, 2)
    val tx = b.mined(Seq(spent) ++ placed.map(_._1) ++ orders.zipWithIndex.map { case (o, i) => filled(o, 1 + legs.size + i) } :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(after, dirsAfter(plan)))) ++ placed.map(_._2) ++ payouts ++ rollup)
    (tx, plan)
  }

  property("The CoW LP fee splits by reserves among the eligible pools that are legs") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (both, plan) = cowBatch(b, Seq(majorPosition), Seq(0, 1))
      assert(plan.cowShare(plan.onPair(1), xSide = true) > 0 && plan.cowShare(plan.onPair(0), xSide = true) > 0)
      accepts(b.producer, both)
      rejectsAtSigning(b.producer, cowBatch(b, Seq(majorPosition), Seq(0, 1), shortOf = 1)._1)
    }
  }

  property("A pool holding the minimum share of both currencies must be a leg; one below it need not be") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, cowBatch(b, Seq(majorPosition), Seq(0))._1)
      val (minor, plan) = cowBatch(b, Seq(minorPosition), Seq(0))
      // The minor pool is eligible but no leg: its share goes to the rollup, not to the hub.
      assert(plan.cowShare(plan.onPair(0), xSide = true) < plan.cowLpX && plan.cowUnownedX > 0)
      accepts(b.producer, minor)
      // Skewed toward ERG near its range edge, a position short of the minimum in LIT needs no leg.
      accepts(b.producer, cowBatch(b, Seq(skewedPosition), Seq(0))._1)
    }
  }

  property("On a pair with no pool at the minimum share and no eligible leg, the rollup takes the CoW LP fee") {
    withCtx { ctx =>
      val b = Block(ctx)
      val fragmented = params.copy(minCowShareBps = 6000L)
      val (none, plan) = cowBatch(b, Seq(bigPosition), Seq.empty, fragmented)
      assert(plan.majors.isEmpty && plan.cowUnownedX == plan.cowLpX && plan.cowLpX > 0)
      accepts(b.producer, none)
      rejectsAtSigning(b.producer, cowBatch(b, Seq(bigPosition), Seq.empty, fragmented, dropUnowned = true)._1)
    }
  }

  property("With no eligible V2 venue on the pair, the rollup takes the CoW LP fee (N2)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (dexPair, plan) = cowBatch(b, Seq.empty, Seq.empty, dexOnly = true)
      assert(plan.eligible.isEmpty && plan.cowUnownedY == plan.cowLpY && plan.cowLpY > 0)
      accepts(b.producer, dexPair)
      rejectsAtSigning(b.producer, cowBatch(b, Seq.empty, Seq.empty, dexOnly = true, dropUnowned = true)._1)
    }
  }

  property("A CL position out of range at the previous block sets no price and earns no CoW share") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (outOfRange, plan) = cowBatch(b, Seq(emptyPosition), Seq(0))
      assert(plan.eligible.size == 1 && LD2Settlement.midpoint(params, plan.onPair) == ((BigInt(200L * erg), BigInt(100L * erg))))
      accepts(b.producer, outOfRange)
    }
  }

  // ─── arbitrage ─────────────────────────────────────────────────────────────────────────

  /** A CL position at 2.4 LIT per ERG, against the hub's 2.0. */
  private val dearPosition = Position(ErgLit, Reserves(10L * erg, 24L * erg, BigInt(30L * erg), BigInt(72L * erg)))

  /**
   * A batch with no orders: `ergIn` ERG into the dear position and all the LIT it pays into the hub.
   * The ERG surplus splits by the rebate between the two pools, by the X each moved, and the rollup.
   */
  private def arbBatch(b: Block, ergIn: Long, hubShort: Long = 0L, rollShort: Long = 0L): Routed = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val clIn = poolInput(ctx, dearPosition.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
    val hubE = hubEntry(hubIn, pool)
    val clE = clEntry(clIn, dearPosition)
    val clQuote = dearPosition.reserves.swap(ergIn, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val litIn = clQuote.amountOut
    val ergOut = pool.reserves.swap(litIn, xIn = false, pool.policy(1), pool.policy(3)).get.amountOut
    val hubLeg = Leg(hubE, -ergOut, litIn)
    val clLeg = Leg(clE, ergIn, -litIn)
    val plan = LD2Settlement.batch(params, Seq(hubE, clE), 0, 0, Seq(hubLeg, clLeg))
    val (nextPool, _) = pool.swapped(litIn, xIn = false, pool.policy(1), pool.policy(3),
      extra = (plan.lpDue(hubLeg)._1.toLong - hubShort, 0L))
    val nextPos = dearPosition.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX + plan.lpDue(clLeg)._1.toLong,
      pendingY = clQuote.feeY)
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextCl = nextPos.box(ctx).setCreationHeight(b.height)
    val after = Seq(moved(hubE, ctx, nextHub, nextPool.reserves), moved(clE, ctx, nextCl, nextPos.reserves))
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, clE))), 0,
      batchVars(Seq(hubE, clE), Seq((0, (1, 1)), (1, (2, 2)))): _*)
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = false, litIn, ergOut), legInput(clIn, xIn = true, ergIn, litIn),
        b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(after)), nextHub, nextCl) ++ rollupOuts(b, Seq(hubE, clE), plan.rollup._1 - rollShort))
    Routed(tx, after, plan)
  }

  /** The ERG into the dear position at which the arb leaves it closest to the hub's price. */
  private lazy val balancedArbErg: Long = (1 to 60).map(_ * erg / 10).minBy { a =>
    val c = dearPosition.reserves.swap(a, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val h = hub.reserves.swap(c.amountOut, xIn = false, hub.policy(1), hub.policy(3)).get.reserves
    val clPrice = BigDecimal(c.reserves.realY + c.reserves.virtualY) / BigDecimal(c.reserves.realX + c.reserves.virtualX)
    (BigDecimal(h.realY) / BigDecimal(h.realX) - clPrice).abs
  }

  property("With no orders, venue legs are an arb whose surplus splits by the rebate between the pools and the rollup") {
    withCtx { ctx =>
      val b = Block(ctx)
      val ergIn = balancedArbErg
      val arb = arbBatch(b, ergIn)
      assert(inBand(arb.after), "the arb leaves the hub and the position inside each other's band")
      accepts(b.producer, arb.tx)
      rejectsAtSigning(b.producer, arbBatch(b, ergIn, hubShort = 1L).tx)
      rejectsAtSigning(b.producer, arbBatch(b, ergIn, rollShort = 1L).tx)
    }
  }

  /**
   * The dear-position arb run the other way round: `litIn` LIT into the hub and the ERG it pays into
   * the dear position, the surplus coming out in LIT. With `orderErg`, the producer's ERG order of
   * that size rides along and its nanoERG goes into the position too, so the batch has a residual
   * and the whole LIT output counts as routed for the order.
   */
  private def reverseArb(b: Block, litIn: Long, orderErg: Long, external: Boolean = false): Routed = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val clIn = poolInput(ctx, dearPosition.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
    val hubE = hubEntry(hubIn, pool)
    val clE = clEntry(clIn, dearPosition)
    val (hubLeg, clLeg, plan, hubQuote, clQuote) = reversePlan(hubE, clE, litIn, orderErg)
    val ergOut = hubQuote.amountOut
    val (nextPool, _) = pool.swapped(litIn, xIn = false, pool.policy(1), pool.policy(3),
      extra = (0L, plan.lpDue(hubLeg)._2.toLong))
    val nextPos = dearPosition.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX,
      pendingY = clQuote.feeY + plan.lpDue(clLeg)._2.toLong)
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextCl = nextPos.box(ctx).setCreationHeight(b.height)
    val after = Seq(moved(hubE, ctx, nextHub, nextPool.reserves), moved(clE, ctx, nextCl, nextPos.reserves))
    val o = if (orderErg > 0 && !external) Some(ergLitOrder(b, orderErg, sellsErg = true, 1000L, 3, Seq(poolNft, positionId))) else None
    val ext = if (external) Seq(11.toByte -> extVar(orderErg, 0L)) else Seq.empty
    // An external order pays the ERG-only tier: what the rollup keeps of it, and one LD2_BuyLit box.
    val fees = o.size + (if (external) 1 else 0)
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, clE))), 0,
      batchVars(Seq(hubE, clE), Seq((0, (1, 1)), (1, (2, 2)))) ++ ext: _*)
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = false, litIn, ergOut),
        legInput(clIn, xIn = true, ergOut + orderErg, clQuote.amountOut)) ++ o.map(filled(_, 3)).toSeq :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(after, dirsAfter(plan))), nextHub, nextCl) ++
        o.map(paid(b, _, Some(litId), plan.owedFor(BigInt(orderErg), sellsX = true))).toSeq ++
        rollupOuts(b, Seq(hubE, clE), fees * rollFee + plan.rollup._1, litId -> plan.rollup._2) ++ buyLitOut(b, fees))
    Routed(tx, after, plan)
  }

  private def reversePlan(hubE: Entry, clE: Entry, litIn: Long, orderErg: Long) = {
    val hubQuote = hub.reserves.swap(litIn, xIn = false, hub.policy(1), hub.policy(3)).get
    val ergIn = hubQuote.amountOut + orderErg
    val clQuote = dearPosition.reserves.swap(ergIn, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val hubLeg = Leg(hubE, -hubQuote.amountOut, litIn)
    val clLeg = Leg(clE, ergIn, -clQuote.amountOut)
    (hubLeg, clLeg, LD2Settlement.batch(params, Seq(hubE, clE), BigInt(orderErg), 0, Seq(hubLeg, clLeg)),
      hubQuote, clQuote)
  }

  property("A batch with a residual carries no arb: a 1-nanoERG order beside an arb fails, the arb alone settles (R4′)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val clE = clEntryOf(dearPosition)
      // An arb size that leaves both venues in band and the position no worse at the margin.
      val litIn = (1 to 300).map(_ * erg / 20).find { l =>
        val (_, _, plan, hubQuote, clQuote) = reversePlan(hubE0, clE, l, 1L)
        val after = Seq(hubE0.copy(curX = hubQuote.reserves.realX, curY = hubQuote.reserves.realY),
          clE.copy(curX = clQuote.reserves.realX, curY = clQuote.reserves.realY))
        inBand(after) && plan.bestExecution(after)
      }.getOrElse(fail("no balanced arb size"))
      // Without the rule, the order would take 65% of the arb's surplus as routed saving: every
      // other check passes, and the hub paying out the residual's ERG is all that refuses it.
      val beside = reverseArb(b, litIn, 1L)
      assert(beside.plan.residualX == 1 && beside.plan.traderRouted > erg / 100 && beside.plan.validFlow &&
        beside.plan.noGap(beside.after) && beside.plan.bestExecution(beside.after) && !beside.plan.oneWay)
      rejectsAtSigning(b.producer, beside.tx)
      val alone = reverseArb(b, litIn, 0L)
      assert(alone.plan.surplusY > erg / 100 && alone.plan.lpArbY > 0)
      accepts(b.producer, alone.tx)
      // A 1-nanoERG external order in the order's place (E2).
      val external = reverseArb(b, litIn, 1L, external = true)
      assert(external.plan.residualX == 1 && external.plan.validFlow && external.plan.bestExecution(external.after))
      rejectsAtSigning(b.producer, external.tx)
    }
  }

  /**
   * A batch with no orders: each CL position in `takers` takes its ERG (None: exactly the least input
   * that empties it of LIT) and the hub takes every LIT they pay. The ERG surplus splits by the rebate.
   */
  private def clArb(b: Block, takers: Seq[(Position, Option[Long])]): Routed = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = hubEntry(hubIn, pool)
    val placed = takers.zipWithIndex.map { case ((position, amount), i) =>
      val in = poolInput(ctx, position.box(ctx), v2(ctx).cl, OpSettle, 2 + i, 2 + i)
      val ergIn = amount.getOrElse(position.reserves.swapFor(position.reserves.realY, xIn = true,
        position.policy(1), position.policy(2)).get.amountIn)
      (position, in, clEntry(in, position), ergIn, position.reserves.swap(ergIn, xIn = true, position.policy(1), position.policy(2)).get)
    }
    val litIn = placed.map(_._5.amountOut).sum
    val ergOut = pool.reserves.swap(litIn, xIn = false, pool.policy(1), pool.policy(3)).get.amountOut
    val hubLeg = Leg(hubE, -ergOut, litIn)
    val clLegs = placed.map { case (_, _, entry, ergIn, quote) => Leg(entry, ergIn, -quote.amountOut) }
    val listed = hubE +: placed.map(_._3)
    val plan = LD2Settlement.batch(params, listed, 0, 0, hubLeg +: clLegs)
    val (nextPool, _) = pool.swapped(litIn, xIn = false, pool.policy(1), pool.policy(3),
      extra = (plan.lpDue(hubLeg)._1.toLong, 0L))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nexts = placed.zip(clLegs).map { case ((position, _, _, _, quote), leg) =>
      position.copy(reserves = quote.reserves, pendingX = position.pendingX + quote.feeX + plan.lpDue(leg)._1.toLong,
        pendingY = position.pendingY + quote.feeY)
    }
    val nextBoxes = nexts.map(_.box(ctx).setCreationHeight(b.height))
    val after = moved(hubE, ctx, nextHub, nextPool.reserves) +:
      placed.indices.map(i => moved(placed(i)._3, ctx, nextBoxes(i), nexts(i).reserves))
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 0,
      batchVars(listed, listed.indices.map(i => (i, (1 + i, 1 + i)))): _*)
    val legInputs = placed.map { case (_, in, _, ergIn, quote) => legInput(in, xIn = true, ergIn, quote.amountOut) }
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = false, litIn, ergOut)) ++ legInputs :+ b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(after)), nextHub) ++ nextBoxes ++ rollupOuts(b, listed, plan.rollup._1))
    Routed(tx, after, plan)
  }

  /**
   * A producer's position priced far below the market, holding 1,000 raw LIT and no ERG, its offsets
   * set so the least ERG that empties it is about half of `surplus`.
   */
  private def offMarket(surplus: Long): Position =
    Position(ErgLit, Reserves(0L, 1000L, BigInt(surplus / 2) * 997000, BigInt(erg)), id = positionId2)

  property("A leg that empties a position stays in the no-gap check on the side it was pushed toward (B)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val honest = clArb(b, Seq(dearPosition -> Some(balancedArbErg)))
      accepts(b.producer, honest.tx)
      // The same arb also empties the producer's off-market position, which keeps half its surplus
      // as reserves the owner withdraws. Out of range afterwards, it used to be skipped.
      val off = offMarket(honest.plan.surplusX.toLong)
      val parked = clArb(b, Seq(dearPosition -> Some(balancedArbErg), off -> None))
      val offAfter = parked.after(2)
      assert(offAfter.curY == 0L && offAfter.curX > honest.plan.surplusX.toLong / 3 && parked.plan.surplusX > 0)
      assert(LD2Settlement.bandAbove(parked.after.head, offAfter) && !parked.plan.noGap(parked.after))
      rejectsAtSigning(b.producer, parked.tx)
      // A position near the market that the arb empties ends at its range edge on the side it was
      // pushed toward, still above the hub, and passes.
      val shallow = Position(ErgLit, Reserves(10L * erg, 2L * erg, BigInt(30L * erg), BigInt(94L * erg)))
      val emptied = clArb(b, Seq(shallow -> None))
      assert(emptied.after(1).curY == 0L && emptied.plan.surplusX > 0 && emptied.plan.noGap(emptied.after))
      accepts(b.producer, emptied.tx)
    }
  }

  // ─── rollup outputs, auctions and the direction lock ──────────────────────────────────

  property("The rollup's tokens leave a batch in a fee auction at the terms the logic pins") {
    withCtx { ctx =>
      val b = Block(ctx)
      def auctionOf(outs: Seq[UTXO]): UTXO = outs.find(_.contract == v2(ctx).feeAuction).get
      def withAuction(outs: Seq[UTXO])(change: UTXO => UTXO): Seq[UTXO] =
        outs.map(o => if (o.contract == v2(ctx).feeAuction) change(o) else o)
      val good = hubBatch(b)
      accepts(b.producer, good)
      // An opening one nanoERG off the pinned 110% of the best quote.
      rejectsAtSigning(b.producer, hubBatch(b, rollupTweak = outs => withAuction(outs) { a =>
        val pinned = a.registers.head.getValue.asInstanceOf[sigma.Coll[Long]].toArray
        a.copy(registers = Seq(longs(pinned(0) + 1, pinned(1), pinned(2), pinned(3))))
      }))
      // Started a block early, which a buyer could take at once.
      rejectsAtSigning(b.producer, hubBatch(b, rollupTweak = outs => withAuction(outs) { a =>
        val pinned = a.registers.head.getValue.asInstanceOf[sigma.Coll[Long]].toArray
        a.copy(registers = Seq(longs(pinned(0), pinned(1) - 1, pinned(2), pinned(3))))
      }))
      // Two minimum box values in the auction: the ERG it returns on a buy would leave the rollup.
      rejectsAtSigning(b.producer, hubBatch(b, rollupTweak = outs => outs.map { o =>
        if (o.contract == v2(ctx).feeAuction) o.copy(value = o.value + Parameters.MinFee)
        else o.copy(value = o.value - Parameters.MinFee)
      }))
      // The LIT kept in the ERG fee box instead.
      rejectsAtSigning(b.producer, hubBatch(b, rollupTweak = outs => {
        val auction = auctionOf(outs)
        outs.filterNot(_.contract == v2(ctx).feeAuction).map(fee => fee.copy(value = fee.value + auction.value,
          tokens = auction.tokens))
      }))
    }
  }

  property("A batch may buy fee auctions beside it, but their payout never counts as its rollup ERG (E3)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (alone, payout) = floorAuction(ctx, 0, 0)
      accepts(b.producer, b.mined(Seq(alone, b.producerInput(erg)), Seq(payout)))
      accepts(b.producer, hubBatch(b, withAuction = true))
      // The batch's own fee box short by the buy's payout, which the auction's group already named.
      rejectsAtSigning(b.producer, hubBatch(b, withAuction = true, rollupTweak = outs => outs.map { o =>
        if (o.contract == v2(ctx).rollupFeeBox) o.copy(value = o.value - Parameters.MinFee) else o
      }))
    }
  }

  private val litWay: Array[Byte] = LD2Settlement.direction(ErgId, lit, residualInX = false)
  private val ergWay: Array[Byte] = LD2Settlement.direction(ErgId, lit, residualInX = true)

  property("A pair routes one way per block: a batch reversing an earlier one fails, one following it settles") {
    withCtx { ctx =>
      val b = Block(ctx)
      // An earlier batch routed LIT into the pools, so routing ERG now would reverse it: the back
      // half of a sandwich. The same way again settles, and adds nothing to the list.
      rejectsAtSigning(b.producer, hubAlone(b, Seq.empty, before = Seq(litWay))._1)
      accepts(b.producer, hubAlone(b, Seq.empty, before = Seq(ergWay))._1)
      accepts(b.producer, hubAlone(b, Seq.empty)._1)
    }
  }

  property("An order paying less than parameter 6's Lithos fee cannot settle") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, hubAlone(b, Seq.empty, fee = params.minLithosFeeErg)._1)
      rejectsAtSigning(b.producer, hubAlone(b, Seq.empty, fee = params.minLithosFeeErg - 1)._1)
    }
  }

  property("A one-sided batch needs no CoW midpoint (H10-09)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // The hub's previous-block reserves weigh nothing, so the pair has no midpoint; nothing crosses.
      assert(LD2Settlement.midpoint(params, Seq(hubE0.copy(prevX = 0L, prevY = 0L)))._2 == 0)
      accepts(b.producer, hubAlone(b, Seq.empty, prevZero = true)._1)
    }
  }

  /**
   * A 10 ERG seller crossing a LIT seller of 20 LIT and one raw unit at the hub's 2.0: the unit left
   * over buys nothing at any venue, so it goes to the rollup and no venue is a swap leg (H10-10).
   */
  private def dustBatch(b: Block, rollShort: Long = 0L): (UnsignedTransaction, LD2Settlement.Batch) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = hubEntry(hubIn, pool)
    val (ergIn, litIn) = (10L * erg, 20L * erg + 1L)
    val leg = Leg(hubE, 0, 0)
    val plan = LD2Settlement.batch(params, Seq(hubE), BigInt(ergIn), BigInt(litIn), Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val nextBox = pool.advance(dueX.toLong, dueY.toLong).box(ctx).setCreationHeight(b.height)
    val nextE = hubE.copy(state = LD2Settlement.stateOf(inputAt(nextBox, ctx, 0)))
    val orders = Seq(ergLitOrder(b, ergIn, sellsErg = true, 1000L, 2), ergLitOrder(b, litIn, sellsErg = false, 1000L, 3))
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE))), 0, batchVars(Seq(hubE), Seq((0, (1, 1)))): _*)
    val payouts = Seq(paid(b, orders(0), Some(litId), plan.owedFor(BigInt(ergIn), sellsX = true)),
      paid(b, orders(1), None, plan.owedFor(BigInt(litIn), sellsX = false)))
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, 0L, 0L)) ++ orders.zipWithIndex.map { case (o, i) => filled(o, 2 + i) } :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(Seq(nextE), dirsAfter(plan))), nextBox) ++ payouts ++
        rollupOuts(b, Seq(hubE), 2L * rollFee + rollX, litId -> (rollY - rollShort)) ++ buyLitOut(b, 2))
    (tx, plan)
  }

  property("A residual too small for any venue to quote goes to the rollup, and routes nothing (H10-10)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (dust, plan) = dustBatch(b)
      assert(plan.dust && plan.residualY == 1 && !plan.routed && plan.direction(ErgId, lit).isEmpty)
      assert(plan.rollup._2 >= plan.cowRollY + 1, "the unit is the rollup's")
      accepts(b.producer, dust)
      rejectsAtSigning(b.producer, dustBatch(b, rollShort = 1L)._1)
    }
  }

  // ─── legacy venues ─────────────────────────────────────────────────────────────────────

  private case class Dex(ergReserve: Long, litReserve: Long, nft: ErgoId = legacyNft, fee: Int = 997) {
    def entry: Entry = listedLegacy(nft, ergReserve, litReserve, fee)
  }

  private val halfDepthDex = Dex(50L * erg, 100L * erg)

  /** The hub's share of `amount` at which the hub and `dex` end at equal marginal rates. */
  private def hubDexSplit(amount: Long, dex: Dex): Long =
    balancedShare(amount, sellsX = true) { share =>
      val dexShare = amount - share
      val dexAfter = if (dexShare <= 0) dex.entry
        else dex.entry.copy(curX = dex.ergReserve + dexShare,
          curY = dex.litReserve - ergoDexOut(dex.ergReserve, dex.litReserve, dexShare, dex.fee))
      (hubAfter(hubE0, share, xIn = true), dexAfter)
    }

  /**
   * One order of `amount` ERG routed across the hub and the ErgoDEX pool `dex`; `unused` venues are
   * listed beside them. `skim` LIT more than the ErgoDEX curve pays, or `lpMinted` LP tokens taken
   * out of it, are left for the producer.
   */
  private def legacyRoute(b: Block, hubShare: Long, amount: Long = 20L * erg, dex: Dex = halfDepthDex,
                          unused: Seq[Entry] = Seq.empty, skim: Long = 0L, lpMinted: Long = 0L): Routed = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val legacyIn = inputAt(legacyPool(ctx, dex.ergReserve, dex.litReserve, dex.nft, dex.fee), ctx, 2, "62" * 32)
    val hubE = hubEntry(hubIn, pool)
    val legacyE = legacyEntry(legacyIn, dex.ergReserve, dex.litReserve, dex.nft, dex.fee)
    val legacyShare = amount - hubShare
    val legacyOut = ergoDexOut(dex.ergReserve, dex.litReserve, legacyShare, dex.fee)
    val hubOut = pool.reserves.swap(hubShare, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val hubLeg = Leg(hubE, hubShare, -hubOut)
    val listed = Seq(hubE, legacyE) ++ unused
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, Seq(hubLeg, Leg(legacyE, legacyShare, -legacyOut)))
    val (dueX, dueY) = plan.lpDue(hubLeg)
    val (nextPool, _) = pool.swapped(hubShare, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val nextLegacy = legacyPool(ctx, dex.ergReserve + legacyShare, dex.litReserve - legacyOut - skim, dex.nft, dex.fee,
      1000L - lpMinted).setCreationHeight(b.height)
    val after = Seq(moved(hubE, ctx, nextHub, nextPool.reserves),
      legacyE.copy(state = LD2Settlement.stateOf(inputAt(nextLegacy, ctx, 0)), curX = dex.ergReserve + legacyShare,
        curY = dex.litReserve - legacyOut - skim)) ++ unused

    val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 3, Seq(poolNft, dex.nft))
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 0, batchVars(listed, Seq((0, (1, 1)), (1, (2, 2)))): _*)
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, hubShare, plan.legs.head.flowY.abs.toLong), legacyIn,
        filled(o, 3), b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(after, dirsAfter(plan))), nextHub, nextLegacy,
        paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true))) ++ rollupOuts(b, listed, rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 1))
    Routed(tx, after, plan)
  }

  property("An ErgoDEX pool can be a leg: the logic reads its reserve change, and only V2 legs share the LP part") {
    withCtx { ctx =>
      val b = Block(ctx)
      val split = hubDexSplit(20L * erg, halfDepthDex)
      val balanced = legacyRoute(b, split)
      assert(inBand(balanced.after), "the balanced split leaves the hub and the ErgoDEX pool inside each other's band")
      assert(balanced.plan.bestExecution(balanced.after))
      accepts(b.producer, balanced.tx)
      // LIT skimmed from the ErgoDEX leg fails the exact floor curve check.
      rejectsAtSigning(b.producer, legacyRoute(b, split, skim = 1000L).tx)
      // Under-taking 1 raw LIT on the ErgoDEX leg (donating to the pool to skim saving) also fails.
      val underDex = {
        val pool = hub
        val amount = 20L * erg
        val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
        val legacyIn = inputAt(legacyPool(ctx, halfDepthDex.ergReserve, halfDepthDex.litReserve, halfDepthDex.nft, halfDepthDex.fee), ctx, 2, "62" * 32)
        val hubE = hubEntry(hubIn, pool)
        val legacyE = legacyEntry(legacyIn, halfDepthDex.ergReserve, halfDepthDex.litReserve, halfDepthDex.nft, halfDepthDex.fee)
        val legacyShare = amount - split
        val underOut = ergoDexOut(halfDepthDex.ergReserve, halfDepthDex.litReserve, legacyShare, halfDepthDex.fee) - 1L
        val hubOut = pool.reserves.swap(split, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
        val hubLeg = Leg(hubE, split, -hubOut)
        val plan = LD2Settlement.batch(params, Seq(hubE, legacyE), BigInt(amount), 0, Seq(hubLeg, Leg(legacyE, legacyShare, -underOut)))
        val (dueX, dueY) = plan.lpDue(hubLeg)
        val (nextPool, _) = pool.swapped(split, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
        val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
        val nextLegacy = legacyPool(ctx, halfDepthDex.ergReserve + legacyShare, halfDepthDex.litReserve - underOut,
          halfDepthDex.nft, halfDepthDex.fee).setCreationHeight(b.height)
        val after = Seq(moved(hubE, ctx, nextHub, nextPool.reserves),
          legacyE.copy(state = LD2Settlement.stateOf(inputAt(nextLegacy, ctx, 0)),
            curX = halfDepthDex.ergReserve + legacyShare, curY = halfDepthDex.litReserve - underOut))
        val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 3, Seq(poolNft, halfDepthDex.nft))
        val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, legacyE))), 0,
          batchVars(Seq(hubE, legacyE), Seq((0, (1, 1)), (1, (2, 2)))): _*)
        val (rollX, rollY) = plan.rollup
        b.mined(Seq(spent, legInput(hubIn, xIn = true, split, hubOut), legacyIn, filled(o, 3), b.producerInput(5L * erg)),
          Seq(b.successor(spent, stateHash(after, dirsAfter(plan))), nextHub, nextLegacy,
            paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true))) ++ rollupOuts(b, Seq(hubE, legacyE), rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 1))
      }
      rejectsAtSigning(b.producer, underDex)
    }
  }

  property("A V2 leg output must match the pool's own CTX(1) successor, blocking a 1-unit CL decoy") {
    withCtx { ctx =>
      val b = Block(ctx)
      val pool = hub
      val amount = 20L * erg
      val split = hubClSplit(amount, sellsErg = true)
      val clShare = amount - split
      val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
      val clIn = poolInput(ctx, basePosition.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
      val hubE = hubEntry(hubIn, pool)
      val clE = clEntry(clIn, basePosition)
      val hubQuote = pool.reserves.swap(split, xIn = true, pool.policy(1), pool.policy(3)).get
      val clQuote = basePosition.reserves.swap(clShare, xIn = true, ClPolicy(1), ClPolicy(2)).get
      val hubLeg = Leg(hubE, split, -hubQuote.amountOut)
      val clLeg = Leg(clE, clShare, -clQuote.amountOut)
      val plan = LD2Settlement.batch(params, Seq(hubE, clE), BigInt(amount), 0, Seq(hubLeg, clLeg))
      val (hubDueX, hubDueY) = plan.lpDue(hubLeg)
      val (clDueX, clDueY) = plan.lpDue(clLeg)
      val (nextPool, _) = pool.swapped(split, xIn = true, pool.policy(1), pool.policy(3), extra = (hubDueX.toLong, hubDueY.toLong))
      val realClNoLp = basePosition.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX, pendingY = clQuote.feeY)
      val decoyCl = basePosition.copy(reserves = clQuote.reserves, pendingX = clQuote.feeX + clDueX.toLong,
        pendingY = clQuote.feeY + clDueY.toLong).box(ctx).setCreationHeight(b.height)
      val decoyOneUnit = decoyCl.copy(tokens = Token(positionId, 1L) +: decoyCl.tokens.tail)
      val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
      val nextRealCl = realClNoLp.box(ctx).setCreationHeight(b.height)
      val after = Seq(moved(hubE, ctx, nextHub, nextPool.reserves), moved(clE, ctx, decoyOneUnit, clQuote.reserves))
      val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 3, Seq(poolNft, positionId))
      val ownerUnitIn = b.producerInput(30L * erg, Seq(Token(positionId, 1L), Token(litId, 30L * erg)))
      val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, clE))), 0,
        batchVars(Seq(hubE, clE), Seq((0, (1, 1)), (1, (2, 3)))): _*)
      val (rollX, rollY) = plan.rollup
      val decoyTx = b.mined(Seq(spent, legInput(hubIn, xIn = true, split, hubQuote.amountOut),
          legInput(clIn, xIn = true, clShare, clQuote.amountOut), filled(o, 4), ownerUnitIn),
        Seq(b.successor(spent, stateHash(after, dirsAfter(plan))), nextHub, nextRealCl, decoyOneUnit,
          paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true))) ++
          rollupOuts(b, Seq(hubE, clE), rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 1))
      rejectsAtSigning(b.producer, decoyTx)
    }
  }

  property("A venue improved earlier in the block is no routed saving: direct quotes at current reserves (H10-05)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // Hub holds a 0-swap deposit leg beside an ErgoDEX leg that improved after an earlier batch.
      val dexBefore = Dex(50L * erg, 110L * erg) // curY=110 > prevY=100, so routeOut > direct
      val nearHub = FullRange(ErgLit, Reserves(100L * erg, 210L * erg, 0, 0))
      val nearIn = poolInput(ctx, nearHub.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
      val dexIn = inputAt(legacyPool(ctx, dexBefore.ergReserve, dexBefore.litReserve, dexBefore.nft, dexBefore.fee), ctx, 2, "62" * 32)
      val nearE = hubEntry(nearIn, nearHub).copy(prevX = 100L * erg, prevY = 200L * erg)
      val dexE = legacyEntry(dexIn, dexBefore.ergReserve, dexBefore.litReserve, dexBefore.nft, dexBefore.fee)
        .copy(prevX = 50L * erg, prevY = 100L * erg)
      val amount = erg
      val dexOut = ergoDexOut(dexBefore.ergReserve, dexBefore.litReserve, amount, dexBefore.fee)
      val nearPlan = LD2Settlement.batch(params, Seq(nearE, dexE), BigInt(amount), 0,
        Seq(Leg(nearE, 0, 0), Leg(dexE, amount, -dexOut)))
      assert(nearPlan.lpRouted == 0 && nearPlan.rollRouted == 0, "the route pays what the ErgoDEX pool now quotes")
      // Quoted at its previous reserves, the pool would leave 35% of a saving to cut from the trader.
      val staleCut = (BigInt(dexOut) - dexE.quote(BigInt(amount), sellsX = true)) *
        (params.routedLpBps + params.routedRollupBps) / 10000
      assert(staleCut > 0)
      val nearNextHub = nearHub.box(ctx).setCreationHeight(b.height)
      val nextDex = legacyPool(ctx, dexBefore.ergReserve + amount, dexBefore.litReserve - dexOut, dexBefore.nft, dexBefore.fee)
        .setCreationHeight(b.height)
      val nearAfter = Seq(moved(nearE, ctx, nearNextHub, nearHub.reserves),
        dexE.copy(state = LD2Settlement.stateOf(inputAt(nextDex, ctx, 0)),
          curX = dexBefore.ergReserve + amount, curY = dexBefore.litReserve - dexOut))
      assert(inBand(nearAfter) && nearPlan.bestExecution(nearAfter))
      def nearTx(rollLit: BigInt, cut: BigInt = 0) = {
        val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 3, Seq(poolNft, dexBefore.nft))
        val spent = b.spend(b.singleton(b.height, stateHash(Seq(nearE, dexE))), 0,
          batchVars(Seq(nearE, dexE), Seq((0, (1, 1)), (1, (2, 2)))): _*)
        b.mined(Seq(spent, legInput(nearIn, xIn = true, 0L, 0L), dexIn, filled(o, 3), b.producerInput(5L * erg)),
          Seq(b.successor(spent, stateHash(nearAfter, dirsAfter(nearPlan))), nearNextHub, nextDex,
            paid(b, o, Some(litId), nearPlan.owedFor(BigInt(amount), sellsX = true) - cut)) ++
            rollupOuts(b, Seq(nearE, dexE), rollFee + nearPlan.rollup._1, litId -> rollLit) ++ buyLitOut(b, 1))
      }
      accepts(b.producer, nearTx(nearPlan.rollup._2))
      rejectsAtSigning(b.producer, nearTx(nearPlan.rollup._2 + staleCut, staleCut))
    }
  }

  property("An ErgoDEX leg swaps: it may not mint LP tokens for the producer (N1)") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.producer, legacyRoute(b, hubDexSplit(20L * erg, halfDepthDex), lpMinted = 1L).tx)
    }
  }

  property("An ErgoDEX leg must be the best-priced ErgoDEX venue at the start; the others then do not bind (N3)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // Two ErgoDEX pools of equal depth, the second paying 0.3% more LIT per ERG. Only one fits in a transaction.
      val worse = halfDepthDex
      val better = Dex(50L * erg, 100300000000L, legacyNft2)
      val amount = erg
      val throughBetter = legacyRoute(b, hubDexSplit(amount, better), amount, better, unused = Seq(worse.entry))
      assert(inBand(throughBetter.after.take(2)) && throughBetter.plan.bestExecution(throughBetter.after))
      accepts(b.producer, throughBetter.tx)
      val throughWorse = legacyRoute(b, hubDexSplit(amount, worse), amount, worse, unused = Seq(better.entry))
      assert(!throughWorse.plan.bestExecution(throughWorse.after))
      rejectsAtSigning(b.producer, throughWorse.tx)
    }
  }

  /** A 5 ERG order through the hub alone, with `others` listed beside it. Returns the batch and the hub's entry after it. */
  private def hubAlone(b: Block, others: Seq[Entry], before: Seq[Array[Byte]] = Seq.empty, fee: Long = feeErg,
                       prevZero: Boolean = false): (UnsignedTransaction, Entry) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = if (prevZero) hubEntry(hubIn, pool).copy(prevX = 0L, prevY = 0L) else hubEntry(hubIn, pool)
    val listed = hubE +: others
    val amount = 5L * erg
    val quoteOut = pool.reserves.swap(amount, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(hubE, amount, -quoteOut)
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(amount, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val after = moved(hubE, ctx, nextHub, nextPool.reserves)
    val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 2, fee = fee)
    val spent = b.spend(b.singleton(b.height, stateHash(listed, before)), 0, batchVars(listed, Seq((0, (1, 1))), dirs = before): _*)
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, amount, out), filled(o, 2), b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(after +: others, dirsAfter(plan, before = before))), nextHub,
        paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true))) ++ rollupOuts(b, listed, fee - params.buyLitErg + rollX, litId -> rollY) ++ buyLitOut(b, 1))
    (tx, after)
  }

  // ErgoDEX pools around the hub after a 5 ERG sale (1.81 LIT per ERG): a deep one at 1.70, and a
  // 3% one at 1.84 whose fee keeps it from binding best execution.
  private val cheapDex = listedLegacy(legacyNft, 20L * erg, 34L * erg)
  private val dearDex = listedLegacy(legacyNft2, 20L * erg, 36800000000L, fee = 970)

  property("Between two ErgoDEX pools that disagree, a traded V2 pool only has to sit between them") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (between, after) = hubAlone(b, Seq(cheapDex, dearDex))
      assert(above(after, cheapDex) && higher(dearDex, after) && inBand(Seq(after, dearDex)) && above(dearDex, cheapDex),
        "the hub ends between the two, outside the cheap pool's band")
      accepts(b.producer, between)
      rejectsAtSigning(b.producer, hubAlone(b, Seq(cheapDex))._1)
    }
  }

  property("An ErgoDEX pool under the minimum depth is left out of the no-gap check, as a venue and as a bound") {
    withCtx { ctx =>
      val b = Block(ctx)
      // 5 ERG against the hub's 105: under the 10% minimum.
      val thinDear = listedLegacy(legacyNft2, 5L * erg, 9200000000L, fee = 970)
      val thinCheap = listedLegacy(legacyNft, 5L * erg, 8500000000L)
      rejectsAtSigning(b.producer, hubAlone(b, Seq(cheapDex, thinDear))._1)
      val (unbound, after) = hubAlone(b, Seq(thinCheap))
      assert(above(after, thinCheap))
      accepts(b.producer, unbound)
    }
  }

  // ─── LIT fees, LD2_BuyLit and external orders ──────────────────────────────────────────

  /** The external order's declaration, CTX(11) on the singleton. */
  private def extVar(extX: Long, extY: Long): ErgoValue[_] = ErgoValue.pairOf(ErgoValue.of(extX), ErgoValue.of(extY))

  /** A box under LD2_BuyLit naming `producer`, holding `value`, the output of transaction `tag`. */
  private def buyLitBox(b: Block, producer: Contract, value: Long, tag: Int): InputUTXO =
    inputAt(UTXO(v2(b.ctx).buyLit, value, Seq.empty, Seq(bytes(producer.propBytes))), b.ctx, 0, f"9b$tag%02x" + "0" * 60)

  /** An ERG/A full-range pool priced like the hub, for batches off ERG/LIT. */
  private val ergAPool = FullRange(Pair(None, tokenA), Reserves(100L * erg, 200L * erg, 0, 0), nft = ErgoId.create("6d" * 32))

  /** Two producers other than the block's, whose LD2_BuyLit boxes an ERG/LIT batch may settle. */
  private def earlierProducers(ctx: BlockchainContext): (Contract, Contract) =
    (contractOf(proverWith(ctx, BigInteger.valueOf(5005L))), contractOf(proverWith(ctx, BigInteger.valueOf(6006L))))

  /** A batch through one pool, and each LD2_BuyLit group's coordinator with the LIT it is owed. */
  private final case class Flow(tx: UnsignedTransaction, plan: LD2Settlement.Batch, groups: Seq[(InputUTXO, BigInt)])

  /**
   * One batch through `pool` alone. ERG sellers: orders as (amount, ERG fee, LIT fee) and LD2_BuyLit
   * boxes as (producer, value). An external order sells `ext`, ERG when positive, LIT when negative,
   * from the producer's own input, and its proceeds go to the producer's change, which the logic
   * never reads. Every order and each producer's group of boxes gets its share at the uniform rate,
   * and the batch makes the block producer's box for its ERG-only orders and external order.
   * `fund` adds inputs and outputs at the indices it is given, after the boxes and the rollup.
   */
  private def litFlow(b: Block, orders: Seq[(Long, Long, Long)] = Seq.empty, boxes: Seq[(Contract, Long)] = Seq.empty,
                      ext: Long = 0L, declared: Option[(Long, Long)] = None, p: Params = params,
                      pool: FullRange = hub, others: Seq[Entry] = Seq.empty, before: Seq[Array[Byte]] = Seq.empty,
                      recorded: Option[Seq[Array[Byte]]] = None,
                      fund: (Int, Int) => (Seq[InputUTXO], Seq[UTXO]) = (_, _) => (Seq.empty, Seq.empty),
                      boxTweak: (Int, InputUTXO) => InputUTXO = (_, in) => in,
                      outsTweak: Seq[UTXO] => Seq[UTXO] = identity): Flow = {
    val ctx = b.ctx
    val tokenY = pool.pair.y
    val poolIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val poolE = hubEntry(poolIn, pool)
    val pair = (poolE.tokenX, poolE.tokenY)
    val listed = poolE +: others
    val pairOn = listed.filter(_.onPair(pair._1, pair._2))
    val orderIns = orders.zipWithIndex.map { case ((amount, fee, litFee), i) =>
      order(b, amount, None, Some(tokenY), 1000L, 2 + i, Seq(pool.nft), fee = fee, litFee = litFee)
    }
    val extX = math.max(ext, 0L)
    val extY = math.max(-ext, 0L)
    val boxErg = boxes.map(_._2 - LD2Settlement.BuyLitKeepErg).sum
    val totalX = BigInt(orders.map(_._1).sum + boxErg + extX)
    val totalY = BigInt(extY)
    val crossed = LD2Settlement.batch(p, pairOn, totalX, totalY, Seq.empty)
    val (xIn, amount) = if (crossed.residualX > 0) (true, crossed.residualX.toLong) else (false, crossed.residualY.toLong)
    val out = if (amount > 0) pool.reserves.swap(amount, xIn, pool.policy(1), pool.policy(3)).get.amountOut else 0L
    val leg = if (xIn) Leg(poolE, amount, -out) else Leg(poolE, -out, amount)
    val plan = LD2Settlement.batch(p, pairOn, totalX, totalY, Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val nextPool =
      if (amount > 0) pool.swapped(amount, xIn, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))._1
      else pool.advance(dueX.toLong, dueY.toLong)
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val after = moved(poolE, ctx, nextBox, nextPool.reserves)
    val declaration = declared.orElse(if (ext != 0L) Some((extX, extY)) else None)
    val spent = b.spend(b.singleton(b.height, stateHash(listed, before), p), 0,
      batchVars(listed, Seq((0, (1, 1))), pair, before) ++ declaration.map(d => 11.toByte -> extVar(d._1, d._2)).toSeq: _*)

    // Each producer's boxes form a group, coordinated by its first box, whose payout follows the orders'.
    val firstBox = 2 + orders.size
    val unbound = boxes.zipWithIndex.map { case ((producer, value), i) => buyLitBox(b, producer, value, i) }
    val groups = boxes.map(_._1.propBytes.toSeq).distinct.map(key => boxes.indices.filter(i => boxes(i)._1.propBytes.toSeq == key))
    val boxIns = unbound.zipWithIndex.map { case (in, i) =>
      val g = groups.indexWhere(_.contains(i))
      val coordinator = firstBox + groups(g).head
      val bound = in.withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(coordinator))
      boxTweak(i, if (firstBox + i == coordinator) bound.withCtxVar(3.toByte, ErgoValue.of(firstBox + g)) else bound)
    }
    val groupPaid = groups.map { members =>
      val groupErg = members.map(i => boxes(i)._2 - LD2Settlement.BuyLitKeepErg).sum
      val owed = plan.owedFor(BigInt(groupErg), sellsX = true)
      val head = unbound(members.head)
      (head, owed, UTXO(boxes(members.head)._1, members.size * LD2Settlement.BuyLitKeepErg,
        Seq(Token(litId, owed.toLong)), Seq(bytes(head.id.getBytes))))
    }

    // Fees: each ERG-only order and the external order put effectiveBuyLitErg into one LD2_BuyLit box.
    val ergOnly = orders.count(_._3 == 0L) + (if (ext != 0L) 1 else 0)
    val buyLitUnit = p.effectiveBuyLitErg
    val buyLitCount = if (buyLitUnit > 0L) ergOnly else 0
    val (rollX, rollY) = plan.rollup
    val rollErg = BigInt(orders.map(_._2).sum + (if (ext != 0L) p.minLithosFeeErg else 0L)) - BigInt(buyLitCount) * buyLitUnit + rollX
    val outs = Seq(b.successor(spent, stateHash(after +: others, recorded.getOrElse(plan.directionsAfter(pair._1, pair._2, before)))),
      nextBox) ++
      orderIns.zip(orders).map { case (o, (amountIn, _, _)) => paid(b, o, Some(tokenY), plan.owedFor(BigInt(amountIn), sellsX = true)) } ++
      groupPaid.map(_._3) ++ rollupOuts(b, pairOn, rollErg, tokenY -> rollY) ++ buyLitOut(b, buyLitCount, p)
    val (fundIns, fundOuts) = fund(firstBox + boxes.size, outs.size)
    val tx = b.mined(Seq(spent, legInput(poolIn, xIn, amount, out)) ++ orderIns.zipWithIndex.map { case (o, i) => filled(o, 2 + i) } ++
        boxIns ++ fundIns :+ b.producerInput(10L * erg + extX, Seq(Token(litId, 20L * erg + extY))),
      outsTweak(outs ++ fundOuts))
    Flow(tx, plan, groupPaid.map(g => (g._1, g._2)))
  }

  /** Each output under `contract` changed by `change`. */
  private def under(contract: Contract)(change: UTXO => UTXO): Seq[UTXO] => Seq[UTXO] =
    _.map(o => if (o.contract == contract) change(o) else o)

  private val litTierFee = 20000000L // 0.02 LIT: 0.010 ERG at the hub's 2 LIT per ERG

  property("An order may pay parameter 11 in ERG and LIT worth parameter 12 at the ERG/LIT midpoint") {
    withCtx { ctx =>
      val b = Block(ctx)
      val tier = params.minLitTierErg
      val good = litFlow(b, Seq((2L * erg, tier, litTierFee)))
      assert(LD2Settlement.litFeeValid(params, Seq(hubE0), lit, litTierFee) && !LD2Settlement.litFeeValid(params, Seq(hubE0), lit, litTierFee - 1))
      accepts(b.producer, good.tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, tier, litTierFee - 1))).tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, tier - 1, litTierFee))).tx)
      // The LIT tier's ERG without its LIT is an ERG-only fee under parameter 6.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, tier, 0L))).tx)
      // Beside an ERG-only order, which still makes its LD2_BuyLit box.
      accepts(b.producer, litFlow(b, Seq((2L * erg, tier, litTierFee), (erg, feeErg, 0L))).tx)
    }
  }

  property("LIT prices fees and LD2_BuyLit boxes only over parameter 14 of listed ERG/LIT depth (E10)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // The hub's 100 ERG of real reserves, 1 nanoERG under the floor.
      val shallow = params.copy(minLitDepthErg = 100L * erg + 1)
      val (earlier, _) = earlierProducers(ctx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, params.minLitTierErg, litTierFee)), p = shallow).tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), Seq((earlier, erg / 2)), p = shallow).tx)
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), p = shallow).tx)
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), Seq((earlier, erg / 2))).tx)
    }
  }

  property("The batch makes exactly one LD2_BuyLit box for its producer, never from the rollup's ERG (E13)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val two = Seq((2L * erg, feeErg, 0L), (erg, feeErg, 0L))
      val box = v2(ctx).buyLit
      accepts(b.producer, litFlow(b, two).tx)
      rejectsAtSigning(b.producer, litFlow(b, two, outsTweak = _.filterNot(_.contract == box)).tx)
      rejectsAtSigning(b.producer, litFlow(b, two, outsTweak = under(box)(o => o.copy(value = o.value - 1))).tx)
      rejectsAtSigning(b.producer, litFlow(b, two, outsTweak = under(box)(o =>
        o.copy(registers = Seq(bytes(contractOf(b.trader).propBytes))))).tx)
      rejectsAtSigning(b.producer, litFlow(b, two, outsTweak = outs => outs.flatMap(o =>
        if (o.contract == box) Seq(o.copy(value = o.value / 2), o.copy(value = o.value / 2)) else Seq(o))).tx)
      // The box paid out of the rollup's share: the rollup ERG short by what the box gained.
      rejectsAtSigning(b.producer, litFlow(b, two, outsTweak = outs => outs.map { o =>
        if (o.contract == box) o.copy(value = o.value + params.buyLitErg)
        else if (o.contract == v2(ctx).rollupFeeBox) o.copy(value = o.value - params.buyLitErg) else o
      }).tx)
      // A batch whose orders all pay in LIT makes none.
      val litOnly = Seq((2L * erg, params.minLitTierErg, litTierFee))
      rejectsAtSigning(b.producer, litFlow(b, litOnly, outsTweak = _ ++ buyLitOut(b, 1)).tx)
    }
  }

  property("Parameter 13 disables LD2_BuyLit at or below 0.001 ERG and clamps at parameter 6 without draining rollup ERG (A14)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val one = Seq((2L * erg, feeErg, 0L))
      val box = v2(ctx).buyLit
      val dummyBuyLit = UTXO(box, 2000000L, Seq.empty, Seq(bytes(contractOf(b.producer).propBytes))).setCreationHeight(b.height)

      // Parameter 13 at 0, at the 0.001 ERG keep floor, or negative: buy-LIT disabled, full fee to rollup.
      Seq(0L, LD2Settlement.BuyLitKeepErg, -1000000L).foreach { disabled =>
        val pOff = params.copy(buyLitErg = disabled)
        assert(pOff.effectiveBuyLitErg == 0L)
        accepts(b.producer, litFlow(b, one, p = pOff).tx)
        accepts(b.producer, litFlow(b, ext = 2L * erg, p = pOff).tx)
        rejectsAtSigning(b.producer, litFlow(b, one, p = pOff, outsTweak = _ :+ dummyBuyLit).tx)
        rejectsAtSigning(b.producer, litFlow(b, one, p = pOff, outsTweak = under(v2(ctx).rollupFeeBox)(o => o.copy(value = o.value - 1))).tx)
      }

      // 1 nanoERG above the keep floor enables buy-LIT and leaves a spendable box.
      val pMin = params.copy(buyLitErg = LD2Settlement.BuyLitKeepErg + 1L)
      assert(pMin.effectiveBuyLitErg == LD2Settlement.BuyLitKeepErg + 1L)
      accepts(b.producer, litFlow(b, one, p = pMin).tx)
      rejectsAtSigning(b.producer, litFlow(b, one, p = pMin, outsTweak = _.filterNot(_.contract == box)).tx)

      // Parameter 13 above parameter 6: clamped to parameter 6 so rollup CoW ERG (rollX) cannot be drained.
      // 8 ERG vs -4 LIT crosses 2 ERG -> rollX = 0.003 ERG (0.001 in LIT auction + 0.002 in rollupFeeBox).
      val overCap = params.copy(buyLitErg = feeErg + 8000000L)
      assert(overCap.effectiveBuyLitErg == feeErg)
      val crossed = litFlow(b, Seq((8L * erg, feeErg, 0L)), ext = -4L * erg, p = overCap)
      assert(crossed.plan.rollup._1 >= 2000000L)
      accepts(b.producer, crossed.tx)
      // Underpaying the clamped LD2_BuyLit box by 1 nanoERG fails.
      rejectsAtSigning(b.producer, litFlow(b, Seq((8L * erg, feeErg, 0L)), ext = -4L * erg, p = overCap,
        outsTweak = under(box)(o => o.copy(value = o.value - 1))).tx)
      // Draining 1 nanoERG from rollX into LD2_BuyLit (as unclamped params(13) > params(6) allowed) fails.
      rejectsAtSigning(b.producer, litFlow(b, Seq((8L * erg, feeErg, 0L)), ext = -4L * erg, p = overCap,
        outsTweak = outs => {
          assert(outs.exists(_.contract == v2(ctx).rollupFeeBox))
          outs.map { o =>
            if (o.contract == box) o.copy(value = o.value + 1)
            else if (o.contract == v2(ctx).rollupFeeBox) o.copy(value = o.value - 1) else o
          }
        }).tx)

      // Parameter 6 lowered below default parameter 13: clamps to parameter 6, or disables if <= 0.001 ERG.
      val lowerCap = params.copy(minLithosFeeErg = 8000000L)
      assert(lowerCap.effectiveBuyLitErg == 8000000L)
      accepts(b.producer, litFlow(b, Seq((8L * erg, 8000000L, 0L)), ext = -4L * erg, p = lowerCap).tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((8L * erg, 8000000L, 0L)), ext = -4L * erg, p = lowerCap,
        outsTweak = outs => {
          assert(outs.exists(_.contract == v2(ctx).rollupFeeBox))
          outs.map { o =>
            if (o.contract == box) o.copy(value = o.value + 1)
            else if (o.contract == v2(ctx).rollupFeeBox) o.copy(value = o.value - 1) else o
          }
        }).tx)

      val floorCap = params.copy(minLithosFeeErg = LD2Settlement.BuyLitKeepErg)
      assert(floorCap.effectiveBuyLitErg == 0L)
      accepts(b.producer, litFlow(b, Seq((2L * erg, LD2Settlement.BuyLitKeepErg, 0L)), p = floorCap).tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, LD2Settlement.BuyLitKeepErg, 0L)), p = floorCap,
        outsTweak = _ :+ dummyBuyLit).tx)
    }
  }

  property("LD2_BuyLit boxes sell their ERG less 0.001 ERG, each producer's group sharing one payout") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (first, second) = earlierProducers(ctx)
      val boxes = Seq((first, erg / 2), (first, erg / 4), (second, erg / 2))
      val good = litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes)
      assert(good.groups.size == 2 && good.groups.forall(_._2 > 0))
      accepts(b.producer, good.tx)
      val firstPayout = (o: UTXO) => o.contract == first
      // A group's payout one raw LIT short of its share.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes, outsTweak = _.map(o =>
        if (firstPayout(o)) o.copy(tokens = Seq(Token(litId, o.tokens.head.amount - 1))) else o)).tx)
      // Tagged with its second member rather than its coordinator.
      val second0 = buyLitBox(b, first, erg / 4, 1)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes, outsTweak = _.map(o =>
        if (firstPayout(o)) o.copy(registers = Seq(bytes(second0.id.getBytes))) else o)).tx)
      // Under 0.001 ERG per member.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes, outsTweak = _.map(o =>
        if (firstPayout(o)) o.copy(value = o.value - 1) else o)).tx)
      // Paid to the settling producer rather than the script in the boxes' R4 (E12).
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes, outsTweak = _.map(o =>
        if (firstPayout(o)) o.copy(contract = contractOf(b.producer)) else o)).tx)
      // A member naming a coordinator outside its group.
      // Inputs: singleton, hub, order, then the first producer's two boxes and the second's at 5.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), boxes, boxTweak = (i, in) =>
        if (i == 1) in.setCtxVars(ContextVar.of(1.toByte, ErgoValue.of(0)), ContextVar.of(2.toByte, ErgoValue.of(5))) else in).tx)
    }
  }

  // Records an accepted risk (first audit C2), so a change that closes or widens it shows up here.
  property("Accepted C2: a producer's own LD2_BuyLit box sells ERG for LIT in its ERG/LIT batch with no execution fee") {
    withCtx { ctx =>
      val b = Block(ctx)
      val own = litFlow(b, boxes = Seq((contractOf(b.producer), erg)))
      val settled = accepts(b.producer, own.tx)
      val outs = settled.getOutputsToSpend.asScala.map(InputUTXO(_))
      // No order and no external order: the rollup gets no execution fee and no LD2_BuyLit box is made.
      // Declared as an external order instead, the same ERG would pay parameter 6.
      assert(outs.forall(o => o.contract != v2(ctx).rollupFeeBox || o.value < params.minLithosFeeErg - params.buyLitErg))
      assert(outs.forall(_.contract != v2(ctx).buyLit))
    }
  }

  property("An LD2_BuyLit group's rate may sit at most parameter 15 under the best previous-block quote (E10)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (earlier, _) = earlierProducers(ctx)
      // 10 ERG beside the box moves the hub about 10%: the box would buy at that slippage.
      val deep = litFlow(b, Seq((10L * erg, feeErg, 0L)), Seq((earlier, erg / 2)))
      assert(!LD2BuyLits.withinLimit(params, Seq(hubE0), BigInt(erg / 2 - 1000000L), deep.groups.head._2))
      rejectsAtSigning(b.producer, deep.tx)
      accepts(b.producer, litFlow(b, Seq((10L * erg, feeErg, 0L)), Seq((earlier, erg / 2)), p = params.copy(buyLitLimitBps = 1500L)).tx)
    }
  }

  property("LD2_BuyLit boxes settle only in ERG/LIT batches, never in initialization") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (earlier, _) = earlierProducers(ctx)
      // An ERG/A batch with the hub listed beside it, so LIT is priced and the box's quote exists.
      val offPair = Seq(hubE0)
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), pool = ergAPool, others = offPair).tx)
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), Seq((earlier, erg / 2)), pool = ergAPool, others = offPair).tx)
    }
    initialized(ctx => Seq(hub.box(ctx))) { init =>
      val b = init.b
      val (earlier, _) = earlierProducers(b.ctx)
      val hubE = hubEntry(init.venues.head, hub)
      val box = buyLitBox(b, earlier, erg / 2, 0).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(2)).withCtxVar(3.toByte, ErgoValue.of(1))
      val litIn = inputAt(UTXO(contractOf(b.producer), erg, Seq(Token(litId, erg))), b.ctx, 0, "74" * 32)
      val payout = UTXO(earlier, LD2Settlement.BuyLitKeepErg, Seq(Token(litId, erg)), Seq(bytes(box.id.getBytes)))
      accepts(b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(litIn)))
      rejectsAtSigning(b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(box, litIn), extraOutputs = Seq(payout)))
    }
  }

  property("An external order is one-sided and pays the ERG-only tier once (E5, E7)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val ext = 2L * erg
      accepts(b.producer, litFlow(b, ext = ext).tx)
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), ext = ext).tx)
      // Negative, or on both sides: the flows are the one-sided batch's, only the declaration differs.
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, declared = Some((ext, -1L))).tx)
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, declared = Some((ext, 1L))).tx)
      // Its fee: the rollup's part 1 nanoERG short, or no LD2_BuyLit box.
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, outsTweak = under(v2(ctx).rollupFeeBox)(o => o.copy(value = o.value - 1))).tx)
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, outsTweak = _.filterNot(_.contract == v2(ctx).buyLit)).tx)
      // A LIT seller crossing an ERG order at the midpoint, the residual routed.
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), ext = -erg).tx)
    }
  }

  property("A routed external-only batch checks and records its pair's direction (E6)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val ext = 2L * erg
      accepts(b.producer, litFlow(b, ext = ext, before = Seq(ergWay)).tx)
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, before = Seq(litWay)).tx)
      rejectsAtSigning(b.producer, litFlow(b, ext = ext, recorded = Some(Seq.empty)).tx)
    }
  }

  property("Every venue-type input is a leg, so no ErgoDEX pool funds an external order (E1)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val ext = 2L * erg
      // The pool sells the external order's ERG for LIT outside the leg list, an arb no rebate covers.
      val fromDex = litFlow(b, ext = ext, fund = (inAt, _) => {
        val pool = inputAt(legacyPool(ctx, 20L * erg, 34L * erg), ctx, 0, "6e" * 32)
        val litIn = hub.reserves.swap(ext, xIn = true, hub.policy(1), hub.policy(3)).get.amountOut
        (Seq(pool), Seq(pool.toUTXO.copy(value = pool.value - ext,
          tokens = pool.tokens.map(t => if (t.id == litId) Token(litId, t.amount + litIn) else t))))
      })
      rejectsAtSigning(b.producer, fromDex.tx)
      accepts(b.producer, litFlow(b, ext = ext).tx)
    }
  }

  property("Any box may fund an external order: a fee auction bought beside it, or one the logic never reads (E4)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // A floor-priced 1 LIT auction, whose LIT the external order sells beside a customer order.
      val bought = litFlow(b, Seq((2L * erg, feeErg, 0L)), ext = -erg, fund = (inAt, outAt) => {
        val (auction, payout) = floorAuction(ctx, inAt, outAt)
        (Seq(auction), Seq(payout))
      })
      accepts(b.producer, bought.tx)
      // Its payout is a fee box, and never counts as the batch's rollup ERG.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), ext = -erg, fund = (inAt, outAt) => {
        val (auction, payout) = floorAuction(ctx, inAt, outAt)
        (Seq(auction), Seq(payout))
      }, outsTweak = outs => outs.zipWithIndex.map { case (o, i) =>
        if (o.contract == v2(ctx).rollupFeeBox && i < outs.size - 1) o.copy(value = o.value - Parameters.MinFee) else o
      }).tx)
      // A box under a script no rule reads funds the external order's ERG and earns nothing more.
      val anyScript = script(ctx, "{ sigmaProp(HEIGHT > 5) }")
      accepts(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), ext = 2L * erg, fund = (_, _) =>
        (Seq(inputAt(UTXO(anyScript, 2L * erg), ctx, 0, "6f" * 32)), Seq.empty)).tx)
    }
  }

  property("Order and LD2_BuyLit inputs count by script, never as the external order (E8)") {
    withCtx { ctx =>
      val b = Block(ctx)
      val (earlier, _) = earlierProducers(ctx)
      val sold = erg / 2 - LD2Settlement.BuyLitKeepErg
      // The external order's fee added, so only the double count is left to refuse.
      def extFee(outs: Seq[UTXO]): Seq[UTXO] = {
        val withFee = outs.map(o => if (o.contract == v2(ctx).rollupFeeBox) o.copy(value = o.value + feeErg - params.buyLitErg) else o)
        if (withFee.exists(_.contract == v2(ctx).buyLit))
          withFee.map(o => if (o.contract == v2(ctx).buyLit) o.copy(value = o.value + params.buyLitErg) else o)
        else withFee ++ buyLitOut(b, 1)
      }
      // The box declared as the external order, as if its ERG were the producer's.
      rejectsAtSigning(b.producer, litFlow(b, boxes = Seq((earlier, erg / 2)), declared = Some((sold, 0L)), outsTweak = extFee).tx)
      // The order's amount declared again as external.
      rejectsAtSigning(b.producer, litFlow(b, Seq((2L * erg, feeErg, 0L)), declared = Some((2L * erg, 0L)), outsTweak = extFee).tx)
      accepts(b.producer, litFlow(b, boxes = Seq((earlier, erg / 2))).tx)
    }
  }

  // ─── the V1 ERG/LIT hub ────────────────────────────────────────────────────────────────

  private def v1Contract(ctx: BlockchainContext): Contract = LithosDexSpecBase.compiled(ctx).liquidityPool

  /** The V1 hub with 100 ERG and `lit` LIT of reserves, its launch fees and supply, nothing pending. */
  private def v1Hub(lit: Long = 200L * erg): LDLiquidityPool =
    LDLiquidityPool(100L * erg, lit, 0L, 0L, LDHelpers.GENESIS_SUPPLY, LDHelpers.GENESIS_FEE_PARAMS, BigInt(0), BigInt(0),
      LithosDexSpecBase.poolNFT, litId, LithosDexSpecBase.provToken, LDHelpers.PROV_TOKEN_SUPPLY)

  private def v1Box(ctx: BlockchainContext, p: LDLiquidityPool, r9: Seq[ErgoValue[_]] = Seq.empty): UTXO =
    UTXO(v1Contract(ctx), p.boxValue,
      Seq(Token(p.poolNFT, 1L), Token(litId, p.tokenBalance), Token(p.provToken, p.provTokensLeft)),
      Seq(ErgoValue.of(p.liquidityReg), longs(p.feeParams.toSeq: _*), longs(p.pendingX, p.pendingY), number(p.accX),
        number(p.accY)) ++ r9)

  /** The V1 hub box as a leg's input: V1's own swap needs it at input 0, under its swap op. */
  private def v1Input(ctx: BlockchainContext, p: LDLiquidityPool, r9: Seq[ErgoValue[_]] = Seq.empty): InputUTXO =
    inputAt(v1Box(ctx, p, r9), ctx, 0, "5c" * 32).withCtxVar(0.toByte, ErgoValue.of(0.toByte))

  private def v1Entry(in: InputUTXO): Entry = LD2SettlementBuilder.V1HubVenue.parse(in, litId).get.entry

  /** A V1 swap of `amountIn`, the trader `short` of its exact output, which V1's own inequality allows. */
  private def v1Swapped(p: LDLiquidityPool, amountIn: Long, ergIn: Boolean, short: Long = 0L): (LDLiquidityPool, Long) = {
    val quote = p.simSwap(amountIn, ergIn)
    val next = p.afterSwap(quote)
    val kept = if (ergIn) next.copy(reservesY = next.reservesY + short) else next.copy(reservesX = next.reservesX + short)
    (kept, quote.amountOut - short)
  }

  private def v1After(entry: Entry, ctx: BlockchainContext, next: UTXO, p: LDLiquidityPool): Entry =
    entry.copy(state = LD2Settlement.stateOf(inputAt(next, ctx, 0)), curX = p.reservesX, curY = p.reservesY)

  /** A V2 leg whose singleton sits at `singletonIdx`. */
  private def legAt(input: InputUTXO, xIn: Boolean, amountIn: Long, amountOut: Long, singletonIdx: Int): InputUTXO =
    input.withCtxVar(2.toByte, ErgoValue.of(singletonIdx)).withCtxVar(4.toByte, longs(if (xIn) 1L else 0L, amountIn, amountOut, 0L, 0L))

  /**
   * One order of `amount` ERG (or LIT, when `sellsErg` is false) through the V1 hub at input and
   * output 0, the singleton at 1, and `v2Share` of it through the V2 hub at 2. `short` units of the
   * V1 output stay in V1. `listedFrom` lists V1 from another box than the one spent. With `external`,
   * the amount is an external order the producer funds rather than an order.
   */
  private def v1Route(b: Block, amount: Long, sellsErg: Boolean = true, v2Share: Long = 0L, short: Long = 0L,
                      v1Pool: LDLiquidityPool = v1Hub(), listedFrom: Option[LDLiquidityPool] = None,
                      external: Boolean = false, r9: Seq[ErgoValue[_]] = Seq.empty): Routed = {
    val ctx = b.ctx
    val v1In = v1Input(ctx, v1Pool, r9)
    val v1E = listedFrom.fold(v1Entry(v1In))(p => v1Entry(v1Input(ctx, p)))
    val v1Share = amount - v2Share
    val (v1Next, v1Out) = v1Swapped(v1Pool, v1Share, sellsErg, short)
    val v1NextBox = v1Box(ctx, v1Next, r9).setCreationHeight(b.height)
    val v1Leg = if (sellsErg) Leg(v1E, v1Share, -v1Out) else Leg(v1E, -v1Out, v1Share)
    val pool = hub
    val v2In = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 2, 2)
    val v2E = hubEntry(v2In, pool)
    val v2Out = if (v2Share > 0) pool.reserves.swap(v2Share, sellsErg, pool.policy(1), pool.policy(3)).get.amountOut else 0L
    val v2Leg = if (sellsErg) Leg(v2E, v2Share, -v2Out) else Leg(v2E, -v2Out, v2Share)
    val withV2 = v2Share > 0
    val listed = Seq(v1E) ++ (if (withV2) Seq(v2E) else Seq.empty)
    val legs = Seq(v1Leg) ++ (if (withV2) Seq(v2Leg) else Seq.empty)
    val plan = LD2Settlement.batch(params, listed, if (sellsErg) BigInt(amount) else 0, if (sellsErg) 0 else BigInt(amount), legs)
    val (dueX, dueY) = plan.lpDue(v2Leg)
    val v2Next = if (withV2) pool.swapped(v2Share, sellsErg, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))._1 else pool
    val v2NextBox = v2Next.box(ctx).setCreationHeight(b.height)
    val after = Seq(v1After(v1E, ctx, v1NextBox, v1Next)) ++
      (if (withV2) Seq(moved(v2E, ctx, v2NextBox, v2Next.reserves)) else Seq.empty)

    val payoutAt = if (withV2) 3 else 2
    val o = if (external) None
      else Some(ergLitOrder(b, amount, sellsErg, 1000L, 4, Seq(LithosDexSpecBase.poolNFT) ++ (if (withV2) Seq(poolNft) else Seq.empty)))
    val legVars = Seq((0, (0, 0))) ++ (if (withV2) Seq((1, (2, 2))) else Seq.empty)
    val ext = if (external) Seq(11.toByte -> extVar(if (sellsErg) amount else 0L, if (sellsErg) 0L else amount)) else Seq.empty
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 1, batchVars(listed, legVars) ++ ext: _*)
    val (rollX, rollY) = plan.rollup
    val out = if (sellsErg) Some(litId) else None
    val tx = b.mined(
      Seq(v1In, spent) ++ (if (withV2) Seq(legAt(v2In, sellsErg, v2Share, v2Out, 1)) else Seq.empty) ++
        o.map(_.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(1))
          .withCtxVar(2.toByte, ErgoValue.of(payoutAt))).toSeq :+
        b.producerInput(5L * erg + (if (external && sellsErg) amount else 0L),
          Seq(Token(litId, 10L * erg + (if (external && !sellsErg) amount else 0L)))),
      Seq(v1NextBox, b.successor(spent, stateHash(after, dirsAfter(plan)))) ++ (if (withV2) Seq(v2NextBox) else Seq.empty) ++
        o.map(paid(b, _, out, plan.owedFor(BigInt(amount), sellsX = sellsErg))).toSeq ++
        rollupOuts(b, listed, rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 1))
    Routed(tx, after, plan)
  }

  /**
   * An arb with no orders: `ergIn` ERG into the V2 hub for LIT, all of it sold to the V1 hub, which
   * prices LIT dearer. The ERG surplus splits by the rebate between the V2 hub and the rollup.
   */
  private def v1Arb(b: Block, ergIn: Long, v1Pool: LDLiquidityPool, lpShort: Long = 0L, rollShort: Long = 0L): Routed = {
    val ctx = b.ctx
    val v1In = v1Input(ctx, v1Pool)
    val v1E = v1Entry(v1In)
    val pool = hub
    val v2In = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 2, 2)
    val v2E = hubEntry(v2In, pool)
    val litOut = pool.reserves.swap(ergIn, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val (v1Next, ergOut) = v1Swapped(v1Pool, litOut, ergIn = false)
    val v2Leg = Leg(v2E, ergIn, -litOut)
    val listed = Seq(v1E, v2E)
    val plan = LD2Settlement.batch(params, listed, 0, 0, Seq(Leg(v1E, -ergOut, litOut), v2Leg))
    val (dueX, dueY) = plan.lpDue(v2Leg)
    val (v2Next, _) = pool.swapped(ergIn, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong - lpShort, dueY.toLong))
    val v1NextBox = v1Box(ctx, v1Next).setCreationHeight(b.height)
    val v2NextBox = v2Next.box(ctx).setCreationHeight(b.height)
    val after = Seq(v1After(v1E, ctx, v1NextBox, v1Next), moved(v2E, ctx, v2NextBox, v2Next.reserves))
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 1, batchVars(listed, Seq((0, (0, 0)), (1, (2, 2)))): _*)
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(v1In, spent, legAt(v2In, xIn = true, ergIn, litOut, 1), b.producerInput(5L * erg)),
      Seq(v1NextBox, b.successor(spent, stateHash(after, dirsAfter(plan))), v2NextBox) ++
        rollupOuts(b, listed, rollX - rollShort, litId -> rollY))
    Routed(tx, after, plan)
  }

  property("The V1 hub lists by its own layout, an R9 of any type ignored") {
    initialized(ctx => Seq(hub.box(ctx), v1Box(ctx, v1Hub()), v1Box(ctx, v1Hub(), Seq(ErgoValue.of(7))).copy(
      tokens = Seq(Token(legacyNft2, 1L), Token(litId, 200L * erg), Token(LithosDexSpecBase.provToken, LDHelpers.PROV_TOKEN_SUPPLY))))) { init =>
      val Seq(hubIn, v1In, v1WithR9) = init.venues
      val hubE = hubEntry(hubIn, hub)
      val v1E = v1Entry(v1In)
      assert(v1E.kind == LD2Settlement.KindV1Hub && v1E.feeNum == 9970L)
      accepts(init.b.producer, init.tx(Seq(hubE, v1E), Seq(hubIn, v1In)))
      accepts(init.b.producer, init.tx(Seq(hubE, v1Entry(v1WithR9)), Seq(hubIn, v1WithR9)))
      // Its fee field must be the two stages combined, as the box gives them.
      rejectsAtSigning(init.b.producer, init.tx(Seq(hubE, v1E.copy(feeNum = 9985L)), Seq(hubIn, v1In)))
    }
  }

  property("A V1 hub leg pays exactly V1's two-stage output: one unit short fails in both directions") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.producer, v1Route(b, 2L * erg).tx)
      rejectsAtSigning(b.producer, v1Route(b, 2L * erg, short = 1L).tx)
      accepts(b.producer, v1Route(b, 4L * erg, sellsErg = false).tx)
      rejectsAtSigning(b.producer, v1Route(b, 4L * erg, sellsErg = false, short = 1L).tx)
      // Its boxes carrying an R9 of another type change nothing: no read of a legacy leg names R9.
      accepts(b.producer, v1Route(b, 2L * erg, r9 = Seq(ErgoValue.of(7))).tx)
    }
  }

  property("A V1 hub box changed earlier in the block cannot be a leg") {
    withCtx { ctx =>
      val b = Block(ctx)
      // A public swap moved the hub after the previous block, so its box no longer matches the list.
      val (swappedBefore, _) = v1Swapped(v1Hub(), erg, ergIn = true)
      rejectsAtSigning(b.producer, v1Route(b, 2L * erg, v1Pool = swappedBefore, listedFrom = Some(v1Hub())).tx)
      accepts(b.producer, v1Route(b, 2L * erg, v1Pool = swappedBefore, listedFrom = Some(swappedBefore)).tx)
    }
  }

  property("An order routes across both hubs at equal margins, only the V2 hub sharing the LP part") {
    withCtx { ctx =>
      val b = Block(ctx)
      val amount = 10L * erg
      val v1E0 = v1Entry(v1Input(ctx, v1Hub()))
      val split = balancedShare(amount, sellsX = true) { share =>
        val (next, _) = v1Swapped(v1Hub(), math.max(amount - share, 1L), ergIn = true)
        (hubAfter(hubE0, share, xIn = true), v1E0.copy(curX = next.reservesX, curY = next.reservesY))
      }
      val routed = v1Route(b, amount, v2Share = split)
      assert(routed.plan.bestExecution(routed.after) && routed.plan.lpRouted > 0 && routed.plan.routeOut > routed.plan.direct)
      accepts(b.producer, routed.tx)
      // Nearly all through V1, though the V2 hub was the better margin.
      val v1Only = v1Route(b, amount, v2Share = erg / 10)
      assert(!v1Only.plan.bestExecution(v1Only.after))
      rejectsAtSigning(b.producer, v1Only.tx)
    }
  }

  property("A V1↔V2 arb pays the rebate to the V2 leg and the rest to the rollup; V1 earns only its own fees") {
    withCtx { ctx =>
      val b = Block(ctx)
      // V1 at 1.8 LIT per ERG, the V2 hub at 2.0: LIT bought in V2 sells dearer in V1.
      val v1Pool = v1Hub(180L * erg)
      val v1E0 = v1Entry(v1Input(ctx, v1Pool))
      val ergIn = (1 to 200).map(_ * erg / 20).find { size =>
        val litOut = hub.reserves.swap(size, xIn = true, hub.policy(1), hub.policy(3)).get.amountOut
        val (next, _) = v1Swapped(v1Pool, litOut, ergIn = false)
        inBand(Seq(hubAfter(hubE0, size, xIn = true), v1E0.copy(curX = next.reservesX, curY = next.reservesY)))
      }.getOrElse(fail("no balanced arb size"))
      val arb = v1Arb(b, ergIn, v1Pool)
      assert(arb.plan.surplusX > 0 && arb.plan.lpArbX > 0 && arb.plan.noGap(arb.after))
      accepts(b.producer, arb.tx)
      rejectsAtSigning(b.producer, v1Arb(b, ergIn, v1Pool, lpShort = 1L).tx)
      rejectsAtSigning(b.producer, v1Arb(b, ergIn, v1Pool, rollShort = 1L).tx)
    }
  }

  property("The V1 hub funds no external order: every venue-type input is a leg") {
    withCtx { ctx =>
      val b = Block(ctx)
      // An external ERG sale through the V1 hub as a leg settles.
      accepts(b.producer, v1Route(b, 2L * erg, external = true).tx)
      // The same V1 swap left off the leg list, its ERG funding an external sale into the V2 hub.
      val v1In = v1Input(ctx, v1Hub())
      val (v1Next, ergOut) = v1Swapped(v1Hub(), 4L * erg, ergIn = false)
      val pool = hub
      val v2In = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 2, 2)
      val v2E = hubEntry(v2In, pool)
      val litOut = pool.reserves.swap(ergOut, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
      val v2Leg = Leg(v2E, ergOut, -litOut)
      val plan = LD2Settlement.batch(params, Seq(v2E), BigInt(ergOut), 0, Seq(v2Leg))
      val (dueX, dueY) = plan.lpDue(v2Leg)
      val (v2Next, _) = pool.swapped(ergOut, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
      val v2NextBox = v2Next.box(ctx).setCreationHeight(b.height)
      val spent = b.spend(b.singleton(b.height, stateHash(Seq(v2E))), 1,
        batchVars(Seq(v2E), Seq((0, (2, 2)))) :+ (11.toByte -> extVar(ergOut, 0L)): _*)
      val (rollX, rollY) = plan.rollup
      rejectsAtSigning(b.producer, b.mined(Seq(v1In, spent, legAt(v2In, xIn = true, ergOut, litOut, 1),
          b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))),
        Seq(v1Box(ctx, v1Next).setCreationHeight(b.height),
          b.successor(spent, stateHash(Seq(moved(v2E, ctx, v2NextBox, v2Next.reserves)), dirsAfter(plan))), v2NextBox) ++
          rollupOuts(b, Seq(v2E), rollFee + rollX, litId -> rollY) ++ buyLitOut(b, 1)))
    }
  }

  // ─── Mew venues ────────────────────────────────────────────────────────────────────────

  /** A Mew LIT/tokenA pool under the real Mew tree: tokens [NFT, LP, LIT, tokenA], R4 the fee over 10,000. */
  private case class Mew(nft: ErgoId, lp: ErgoId, litReserve: Long, aReserve: Long, fee: Int = 9970) {
    def box: UTXO = UTXO(LD2Scripts.mewT2TPool, Parameters.MinFee,
      Seq(Token(nft, 1L), Token(lp, Long.MaxValue - 1000L), Token(litId, litReserve), Token(tokenA, aReserve)),
      Seq(ErgoValue.of(fee)))
    def entryAt(box: InputUTXO): Entry = Entry(nft.getBytes, LD2Settlement.stateOf(box), lit, tokenABytes,
      LD2Settlement.KindMewT2T, fee.toLong, litReserve, aReserve, 0L, 0L, litReserve, aReserve)
    /** Listed but untraded, so its state field is never checked. */
    def listed: Entry = Entry(nft.getBytes, Array.fill[Byte](32)(5), lit, tokenABytes, LD2Settlement.KindMewT2T,
      fee.toLong, litReserve, aReserve, 0L, 0L, litReserve, aReserve)
    /** Mew's exact-input tokenA output for `litIn`, floored. */
    def out(litIn: Long): Long = (BigInt(aReserve) * litIn * fee / (BigInt(litReserve) * 10000 + BigInt(litIn) * fee)).toLong
  }

  private val mewA = Mew(ErgoId.create("6e" * 32), ErgoId.create("6f" * 32), 100L * erg, 300L * erg)
  private val mewB = Mew(ErgoId.create("7e" * 32), ErgoId.create("7f" * 32), 100L * erg, 300L * erg)
  private val litA: (Array[Byte], Array[Byte]) = (lit, tokenABytes)

  /**
   * One order selling `amount` LIT for tokenA, all through the Mew pool `via` at input 1, which
   * names its successor through its own CTX(0); `unused` Mew pools are listed beside it. The pool
   * pays `under` tokenA less than its curve allows.
   */
  private def mewRoute(b: Block, via: Mew, amount: Long, unused: Seq[Mew] = Seq.empty, under: Long = 0L): Routed = {
    val ctx = b.ctx
    val mewIn = inputAt(via.box, ctx, 1, "63" * 32).withCtxVar(0.toByte, ErgoValue.of(1))
    val mewE = via.entryAt(mewIn)
    val listed = mewE +: unused.map(_.listed)
    val paidOut = via.out(amount) - under
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, Seq(Leg(mewE, amount, -paidOut)))
    val nextMew = via.copy(litReserve = via.litReserve + amount, aReserve = via.aReserve - paidOut).box
      .setCreationHeight(b.height)
    val after = mewE.copy(state = LD2Settlement.stateOf(inputAt(nextMew, ctx, 0)), curX = via.litReserve + amount,
      curY = via.aReserve - paidOut) +: unused.map(_.listed)
    val o = order(b, amount, Some(litId), Some(tokenA), 1000L, 2, Seq(via.nft))
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 0, batchVars(listed, Seq((0, (1, 1))), litA): _*)
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, mewIn, filled(o, 2), b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(after, dirsAfter(plan, litA))), nextMew,
        paid(b, o, Some(tokenA), plan.owedFor(BigInt(amount), sellsX = true))) ++
        rollupOuts(b, listed, rollFee, litId -> rollX, tokenA -> rollY) ++ buyLitOut(b, 1))
    Routed(tx, after, plan)
  }

  property("Initialization lists a Mew pool by the Mew tree and refuses a fee over 10,000") {
    val dearMew = mewB.copy(fee = 10001)
    initialized(_ => Seq(mewA.box, dearMew.box)) { init =>
      val Seq(mewIn, dearIn) = init.venues
      accepts(init.b.producer, init.tx(Seq(mewA.entryAt(mewIn)), Seq(mewIn)))
      rejectsAtSigning(init.b.producer, init.tx(Seq(mewA.entryAt(mewIn), dearMew.entryAt(dearIn)), Seq(mewIn, dearIn)))
      // Listed under ErgoDEX's token/token kind, the same box matches neither its type nor its fee scale.
      rejectsAtSigning(init.b.producer,
        init.tx(Seq(mewA.entryAt(mewIn).copy(kind = LD2Settlement.KindErgoDexT2T, feeNum = 99700L)), Seq(mewIn)))
    }
  }

  property("A Mew pool can be a leg away from input 0: it names its own successor, and the logic holds it to the exact floor") {
    withCtx { ctx =>
      val b = Block(ctx)
      val routed = mewRoute(b, mewA, 2L * erg)
      assert(routed.plan.routed && routed.plan.lpRouted == 0, "a Mew leg is outside the settlement: no LP part")
      accepts(b.producer, routed.tx)
      // One tokenA left in the pool: Mew's own curve accepts the gift, the settlement's exact floor does not.
      rejectsAtSigning(b.producer, mewRoute(b, mewA, 2L * erg, under = 1L).tx)
    }
  }

  property("Best execution binds between two Mew venues: the residual takes the better one at the margin") {
    withCtx { ctx =>
      val b = Block(ctx)
      val small = erg / 10
      val dearA = mewA.copy(fee = 9900)
      val better = mewRoute(b, mewB, small, unused = Seq(dearA))
      assert(better.plan.bestExecution(better.after))
      accepts(b.producer, better.tx)
      val worse = mewRoute(b, dearA, small, unused = Seq(mewB))
      assert(!worse.plan.bestExecution(worse.after))
      rejectsAtSigning(b.producer, worse.tx)
    }
  }
}
