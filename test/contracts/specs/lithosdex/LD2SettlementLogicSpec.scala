package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lithosdex.v2.LD2Scripts.{OpRefresh, OpSettle}
import lithosdex.v2.{LD2CandidateContext, LD2Settlement}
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
  private val feeErg = erg / 100
  private val refund = 2000000L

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
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 6))
    def producerInput(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(producer), value, tokens), ctx, 1, "73" * 32)

    def singleton(last: Int, state: Array[Byte], p: Params = params): UTXO =
      UTXO(v2(ctx).settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(v2(ctx).settlementLogic.hashedValueBytes),
        ErgoValue.pairOf(ErgoValue.of(last), bytes(state)), bytes(Array.fill[Byte](32)(7))))

    def successor(spent: InputUTXO, state: Array[Byte]): UTXO =
      spent.toUTXO.copy(registers = spent.registers.updated(4, ErgoValue.pairOf(ErgoValue.of(height), bytes(state)))
        .updated(5, bytes(spent.id.getBytes))).setCreationHeight(height)

    /** The singleton input with the guard's variables, the logic and `extra` logic variables. */
    def spend(box: UTXO, successorIdx: Int, extra: (Byte, ErgoValue[_])*): InputUTXO =
      extra.foldLeft(inputAt(box, ctx, 0, "71" * 32)
        .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(successorIdx))
        .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
        .withCtxVar(4.toByte, ErgoValue.of(2)).withCtxVar(5.toByte, ErgoValue.of(3))
        .withCtxVar(64.toByte, bytes(v2(ctx).settlementLogic.valueBytes))) { case (in, (key, value)) => in.withCtxVar(key, value) }

    def mined(inputs: Seq[InputUTXO], outputs: Seq[UTXO], burn: Seq[Token] = Seq.empty): UnsignedTransaction =
      buildMined(ctx, lender, inputs, outputs, producer.getAddress, guardData, height = height, burn = burn)
  }

  // ─── variables, venues and orders ──────────────────────────────────────────────────────

  private def entryColl(entries: Seq[Entry]): ErgoValue[_] = byteColls(entries.map(_.bytes))

  private def legsVar(legs: (Int, (Int, Int))*): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(legs.toArray), ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))

  /** A batch's logic variables: venue list, legs, pair, rollup sales and the tokens the rollup sold earlier. */
  private def batchVars(entries: Seq[Entry], legs: Seq[(Int, (Int, Int))], pair: (Array[Byte], Array[Byte]) = (ErgId, lit),
                        sold: (Long, Long) = (0L, 0L), soldBefore: Seq[Array[Byte]] = Seq.empty): Seq[(Byte, ErgoValue[_])] =
    Seq(6.toByte -> entryColl(entries), 9.toByte -> legsVar(legs: _*),
      10.toByte -> ErgoValue.pairOf(bytes(pair._1), bytes(pair._2)), 11.toByte -> longs(sold._1, sold._2)) ++
      (if (soldBefore.nonEmpty) Seq(12.toByte -> byteColls(soldBefore)) else Seq.empty)

  private def stateHash(entries: Seq[Entry], sold: Seq[Array[Byte]] = Seq.empty): Array[Byte] =
    LD2Settlement.stateHash(entries, sold)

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
                    venues: Seq[ErgoId] = Seq(poolNft), cancelKey: Option[ErgoProver] = None): InputUTXO = {
    val value = (if (in.isEmpty) amountIn else 0L) + feeErg + refund
    inputAt(UTXO(v2(b.ctx).order, value, in.map(id => Token(id, amountIn)).toSeq, Seq(
      bytes(contractOf(b.trader).propBytes), byteColls(venues.map(_.getBytes)),
      longs(amountIn, 1L, maxDrop, feeErg, 0L, 0L, 1000000L),
      ErgoValue.pairOf(bytes(in.fold(Array.emptyByteArray)(_.getBytes)), bytes(out.fold(Array.emptyByteArray)(_.getBytes))),
      ErgoValue.of(cancelKey.getOrElse(b.trader).getAddress.getSigmaBoolean))),
      b.ctx, index, "8" + index.toString + "a" + "0" * 61)
  }

  private def ergLitOrder(b: Block, amountIn: Long, sellsErg: Boolean, maxDrop: Long, index: Int,
                          venues: Seq[ErgoId] = Seq(poolNft), cancelKey: Option[ErgoProver] = None): InputUTXO =
    order(b, amountIn, if (sellsErg) None else Some(litId), if (sellsErg) Some(litId) else None, maxDrop, index, venues, cancelKey)

  /** An order spent beside the singleton at input 0, paying out at `payoutIdx`. */
  private def filled(o: InputUTXO, payoutIdx: Int, mode: Byte = 0): InputUTXO =
    o.withCtxVar(0.toByte, ErgoValue.of(mode)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(payoutIdx))

  private def paid(b: Block, o: InputUTXO, out: Option[ErgoId], owed: BigInt): UTXO =
    out.fold(UTXO(contractOf(b.trader), refund + owed.toLong, Seq.empty, Seq(bytes(o.id.getBytes))))(id =>
      UTXO(contractOf(b.trader), refund, Seq(Token(id, owed.toLong)), Seq(bytes(o.id.getBytes))))

  private def rollupBox(ctx: BlockchainContext, value: BigInt, tokens: (ErgoId, BigInt)*): UTXO =
    UTXO(v2(ctx).rollupFeeBox, value.toLong, tokens.filter(_._2 > 0).map { case (id, amount) => Token(id, amount.toLong) })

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
           extraInputs: Seq[InputUTXO] = Seq.empty): UnsignedTransaction = {
      val spent = b.spend(b.singleton(b.height - 3, Array.fill[Byte](32)(1)), 0,
        6.toByte -> entryColl(entries), 7.toByte -> bytes(proof.getOrElse(proofFor(inputs))),
        8.toByte -> ErgoValue.of(Colls.fromArray(inputs.indices.map(_ + 4).toArray), scalaIntType))
      val child = LD2CandidateContext.child(b.ctx, b.height, b.lender.getAddress.getPublicKeyGE)
      TxBuilder(child.context).setInputs(Seq(spent, b.producerInput(erg)) ++ extraInputs: _*)
        .setOutputs(b.successor(spent, next.getOrElse(stateHash(entries))))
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

  property("Initialization releases no fee box (H7-01)") {
    initialized(ctx => Seq(hub.box(ctx))) { init =>
      val hubE = hubEntry(init.venues.head, hub)
      val released = inputAt(UTXO(v2(init.b.ctx).rollupFeeBox, 3L * erg), init.b.ctx, 7, "8f" + "0" * 62)
        .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
      accepts(init.b.producer, init.tx(Seq(hubE), init.venues))
      rejectsAtSigning(init.b.producer, init.tx(Seq(hubE), init.venues, extraInputs = Seq(released)))
    }
  }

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
                       offPairNamed: Boolean = false): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val others = if (offPair) Seq(offPairEntry) else Seq.empty
    val firstVenues = Seq(poolNft) ++ (if (offPairNamed) Seq(ergANft) else Seq.empty)
    val amounts = Seq(10L * erg, 5L * erg, 6L * erg)
    val orders = Seq(ergLitOrder(b, amounts(0), sellsErg = true, 1000L, 2, firstVenues),
      ergLitOrder(b, amounts(1), sellsErg = true, maxDropSmall, 3),
      ergLitOrder(b, amounts(2), sellsErg = false, 1000L, 4, cancelKey = if (cancelled == 2) Some(b.producer) else None))

    val residual = 12L * erg
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(entry, residual, -quoteOut)
    val plan = LD2Settlement.batch(params, Seq(entry), 15L * erg, 6L * erg, 0, 0, Seq(leg))
    require(plan.residualX == residual, s"planned residual ${plan.residualX}")
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn = true, pool.policy(1), pool.policy(3),
      extra = (dueX.toLong - (if (lpShort) 1L else 0L), dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextEntry = moved(entry, ctx, nextBox, nextPool.reserves)
    val listed = stateHash(entry +: others)

    val spent = b.spend(b.singleton(b.height, if (staleHash) Array.fill[Byte](32)(2) else listed), 0,
      batchVars(entry +: others, Seq((0, (1, 1))), pair): _*)
    val payouts = orders.zipWithIndex.map { case (o, i) =>
      val sellsErg = i < 2
      val owed = plan.owedFor(BigInt(amounts(i)), sellsErg) - (if (payShort == i) 1 else 0)
      paid(b, o, if (sellsErg) Some(litId) else None, owed)
    }
    val fills = orders.zipWithIndex.map { case (o, i) => filled(o, 2 + i, if (i == cancelled) 1.toByte else 0.toByte) }
    val (rollX, rollY) = plan.rollup
    val rollup = rollupBox(ctx, 3L * feeErg + rollX - (if (rollupShort) 1 else 0), litId -> rollY)
    b.mined(Seq(spent, legInput(hubIn, xIn = true, residual, out)) ++ fills :+ b.producerInput(5L * erg, Seq(Token(litId, 10L * erg))),
      Seq(b.successor(spent, stateHash(nextEntry +: others)), nextBox) ++ payouts :+ rollup)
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

  // ─── routing ───────────────────────────────────────────────────────────────────────────

  private val basePosition = Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)))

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
      if (sellsErg) 0 else BigInt(amount), 0, 0, legs)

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
    val rollup = rollupBox(ctx, feeErg + rollX - (if (sellsErg) 0L else rollShort), litId -> (rollY - (if (sellsErg) rollShort else 0L)))
    val tx = b.mined(Seq(spent) ++ legInputs ++ Seq(filled(o, payoutIdx), b.producerInput(5L * erg, Seq(Token(litId, 10L * erg)))),
      Seq(b.successor(spent, stateHash(after))) ++ hubBox.toSeq ++ clBox.toSeq ++ Seq(payout, rollup))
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
      0, 0, Seq(leg))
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
      Seq(b.successor(spent, stateHash(Seq(nextE, legacyE))), nextBox) ++ payouts :+
        rollupBox(ctx, 2L * feeErg + rollX, litId -> rollY))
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
    val residual = LD2Settlement.batch(params, planned, BigInt(ergIn), BigInt(litIn), 0, 0, Seq.empty).residualX.toLong
    val quoteOut = pool.reserves.swap(residual, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(hubE, residual, -quoteOut)
    val plan = LD2Settlement.batch(params, planned, BigInt(ergIn), BigInt(litIn), 0, 0, Seq(leg))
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
      Seq(b.successor(spent, stateHash(Seq(moved(hubE, ctx, nextBox, nextPool.reserves), dustMid))), nextBox) ++
        payouts :+ rollupBox(ctx, 2L * feeErg + rollX, litId -> rollY))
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
    val plan = LD2Settlement.batch(p, entries, BigInt(ergIn), BigInt(litIn), 0, 0, planLegs)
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
    val rollup = rollupBox(ctx, 2L * feeErg + rollX - (if (dropUnowned) plan.cowUnownedX else 0),
      litId -> (rollY - (if (dropUnowned) plan.cowUnownedY else 0)))
    val tx = b.mined(Seq(spent) ++ placed.map(_._1) ++ orders.zipWithIndex.map { case (o, i) => filled(o, 1 + legs.size + i) } :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(after))) ++ placed.map(_._2) ++ payouts :+ rollup)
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
      assert(plan.cowShare(plan.onPair(0), xSide = true) == plan.cowLpX, "the minor pool's share reaches the hub")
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
    val plan = LD2Settlement.batch(params, Seq(hubE, clE), 0, 0, 0, 0, Seq(hubLeg, clLeg))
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
      Seq(b.successor(spent, stateHash(after)), nextHub, nextCl, rollupBox(ctx, plan.rollup._1 - rollShort)))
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
  private def reverseArb(b: Block, litIn: Long, orderErg: Long): Routed = {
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
    val o = if (orderErg > 0) Some(ergLitOrder(b, orderErg, sellsErg = true, 1000L, 3, Seq(poolNft, positionId))) else None
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(hubE, clE))), 0,
      batchVars(Seq(hubE, clE), Seq((0, (1, 1)), (1, (2, 2)))): _*)
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = false, litIn, ergOut),
        legInput(clIn, xIn = true, ergOut + orderErg, clQuote.amountOut)) ++ o.map(filled(_, 3)).toSeq :+
        b.producerInput(5L * erg),
      Seq(b.successor(spent, stateHash(after)), nextHub, nextCl) ++
        o.map(paid(b, _, Some(litId), plan.owedFor(BigInt(orderErg), sellsX = true))).toSeq :+
        rollupBox(ctx, feeErg + plan.rollup._1, litId -> plan.rollup._2))
    Routed(tx, after, plan)
  }

  private def reversePlan(hubE: Entry, clE: Entry, litIn: Long, orderErg: Long) = {
    val hubQuote = hub.reserves.swap(litIn, xIn = false, hub.policy(1), hub.policy(3)).get
    val ergIn = hubQuote.amountOut + orderErg
    val clQuote = dearPosition.reserves.swap(ergIn, xIn = true, ClPolicy(1), ClPolicy(2)).get
    val hubLeg = Leg(hubE, -hubQuote.amountOut, litIn)
    val clLeg = Leg(clE, ergIn, -clQuote.amountOut)
    (hubLeg, clLeg, LD2Settlement.batch(params, Seq(hubE, clE), BigInt(orderErg), 0, 0, 0, Seq(hubLeg, clLeg)),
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
    val plan = LD2Settlement.batch(params, listed, 0, 0, 0, 0, hubLeg +: clLegs)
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
      Seq(b.successor(spent, stateHash(after)), nextHub) ++ nextBoxes :+ rollupBox(ctx, plan.rollup._1))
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

  // ─── rollup sales and burns ────────────────────────────────────────────────────────────

  /** Where the 100 unlisted tokens in a released fee box end up. */
  private sealed trait Foreign
  private case object Burned extends Foreign
  private case object Kept extends Foreign
  private case object Taken extends Foreign

  /**
   * A released fee box sells `soldLit` LIT (and `soldErg` ERG) beside an ERG seller of `ergIn` and a
   * LIT seller of `litIn`, the hub the only venue. The fee box also holds 100 of an unlisted token.
   * `soldBefore` is what the rollup sold earlier in the block.
   */
  private def rollupBatch(b: Block, ergIn: Long, litIn: Long, soldLit: Long, p: Params = params,
                          feeShort: Boolean = false, foreign: Foreign = Burned, soldErg: Long = 0L,
                          soldBefore: Seq[Array[Byte]] = Seq.empty): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(hubIn, pool)
    val sides = Seq((ergIn, true), (litIn, false)).filter(_._1 > 0)
    val orders = sides.zipWithIndex.map { case ((amount, sellsErg), i) => ergLitOrder(b, amount, sellsErg, 1000L, 2 + i) }
    val feeValue = erg / 10
    val feeIn = inputAt(UTXO(v2(ctx).rollupFeeBox, feeValue + soldErg,
        (if (soldLit > 0) Seq(Token(litId, soldLit)) else Seq.empty) :+ Token(tokenA, 100L)),
      ctx, 2 + orders.size, "8d" + "0" * 62)
      .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))

    def plan(legs: Seq[Leg]) = LD2Settlement.batch(p, Seq(entry), BigInt(ergIn), BigInt(litIn), BigInt(soldErg), BigInt(soldLit), legs)
    val crossed = plan(Seq.empty)
    val xIn = crossed.residualX > 0
    val residual = (if (xIn) crossed.residualX else crossed.residualY).toLong
    val quoteOut = pool.reserves.swap(residual, xIn, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = if (xIn) Leg(entry, residual, -quoteOut) else Leg(entry, -quoteOut, residual)
    val batch = plan(Seq(leg))
    val (dueX, dueY) = batch.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val nextEntry = moved(entry, ctx, nextBox, nextPool.reserves)
    val sold = soldBefore ++ (if (soldErg > 0) Seq(ErgId) else Seq.empty) ++ (if (soldLit > 0) Seq(lit) else Seq.empty)

    val spent = b.spend(b.singleton(b.height, stateHash(Seq(entry), soldBefore), p), 0,
      batchVars(Seq(entry), Seq((0, (1, 1))), sold = (soldErg, soldLit), soldBefore = soldBefore): _*)
    val payouts = orders.zip(sides).map { case (o, (amount, sellsErg)) =>
      paid(b, o, if (sellsErg) Some(litId) else None, batch.owedFor(BigInt(amount), sellsErg))
    }
    val fills = orders.zipWithIndex.map { case (o, i) => filled(o, 2 + i) }
    val (rollX, rollY) = batch.rollup
    val rollupErg = feeValue + soldErg + feeErg * orders.size + rollX - (if (feeShort) 1 else 0)
    val rollup = rollupBox(ctx, rollupErg, litId -> (soldLit + rollY), tokenA -> BigInt(if (foreign == Kept) 100L else 0L))
    b.mined(Seq(spent, legInput(hubIn, xIn, residual, out)) ++ fills ++ Seq(feeIn, b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(Seq(nextEntry), sold)), nextBox) ++ payouts :+ rollup,
      burn = if (foreign == Burned) Seq(Token(tokenA, 100L)) else Seq.empty)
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

  property("The rollup never sells ERG, and may sell what it bought earlier in the block (H7-06)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // 5 ERG of the rollup's cross a 20 LIT seller well within parameter 6: refused for selling ERG.
      rejectsAtSigning(b.producer, rollupBatch(b, 0L, 20L * erg, 0L, soldErg = 5L * erg))
      // Having sold token A for LIT earlier in the block, it sells that LIT for ERG.
      accepts(b.producer, rollupBatch(b, 10L * erg, 0L, 8L * erg, soldBefore = Seq(tokenABytes)))
    }
  }

  /**
   * A LIT/A batch on the token/token pool at 3 A per LIT: a 10 LIT seller beside the rollup's sales
   * of `soldLit` LIT and `soldA` A, the residual through the pool. `soldBefore` is what the rollup
   * sold earlier in the block.
   */
  private def tokenPairBatch(b: Block, soldLit: Long, soldA: Long, soldBefore: Seq[Array[Byte]] = Seq.empty): UnsignedTransaction = {
    val ctx = b.ctx
    val pool = litAPool
    val poolIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val entry = hubEntry(poolIn, pool)
    val litOrder = order(b, 10L * erg, Some(litId), Some(tokenA), 1000L, 2, Seq(pairPoolNft))
    val feeValue = erg / 10
    val feeIn = inputAt(rollupBox(ctx, feeValue, litId -> soldLit, tokenA -> soldA), ctx, 3, "8d" + "0" * 62)
      .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
    def plan(legs: Seq[Leg]) = LD2Settlement.batch(params, Seq(entry), BigInt(10L * erg), 0, BigInt(soldLit), BigInt(soldA), legs)
    val crossed = plan(Seq.empty)
    val xIn = crossed.residualX > 0
    val residual = (if (xIn) crossed.residualX else crossed.residualY).toLong
    val quoteOut = pool.reserves.swap(residual, xIn, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = if (xIn) Leg(entry, residual, -quoteOut) else Leg(entry, -quoteOut, residual)
    val batch = plan(Seq(leg))
    val (dueX, dueY) = batch.lpDue(leg)
    val (nextPool, out) = pool.swapped(residual, xIn, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextBox = nextPool.box(ctx).setCreationHeight(b.height)
    val after = moved(entry, ctx, nextBox, nextPool.reserves)
    val sold = soldBefore ++ (if (soldLit > 0) Seq(lit) else Seq.empty) ++ (if (soldA > 0) Seq(tokenABytes) else Seq.empty)
    val spent = b.spend(b.singleton(b.height, stateHash(Seq(entry), soldBefore)), 0,
      batchVars(Seq(entry), Seq((0, (1, 1))), (lit, tokenABytes), (soldLit, soldA), soldBefore): _*)
    val (rollLit, rollA) = batch.rollup
    b.mined(Seq(spent, legInput(poolIn, xIn, residual, out), filled(litOrder, 2), feeIn, b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(Seq(after), sold)), nextBox,
        paid(b, litOrder, Some(tokenA), batch.owedFor(BigInt(10L * erg), sellsX = true)),
        rollupBox(ctx, feeValue + feeErg, litId -> (soldLit + rollLit), tokenA -> (soldA + rollA))))
  }

  property("A token/token pair settles the same way, and the rollup sells one side and never buys back (H7-06)") {
    withCtx { ctx =>
      val b = Block(ctx)
      // The rollup's 20 A cross the LIT seller; the LIT residual routes through the pool.
      accepts(b.producer, tokenPairBatch(b, 0L, 20L * erg))
      // It sold LIT earlier in the block, so it may not buy LIT now.
      rejectsAtSigning(b.producer, tokenPairBatch(b, 0L, 20L * erg, soldBefore = Seq(lit)))
      // Selling both sides at once crosses the rollup with itself.
      rejectsAtSigning(b.producer, tokenPairBatch(b, 2L * erg, 20L * erg))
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
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, 0, 0, Seq(hubLeg, Leg(legacyE, legacyShare, -legacyOut)))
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
      Seq(b.successor(spent, stateHash(after)), nextHub, nextLegacy,
        paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true)), rollupBox(ctx, feeErg + rollX, litId -> rollY)))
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
        val plan = LD2Settlement.batch(params, Seq(hubE, legacyE), BigInt(amount), 0, 0, 0, Seq(hubLeg, Leg(legacyE, legacyShare, -underOut)))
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
          Seq(b.successor(spent, stateHash(after)), nextHub, nextLegacy,
            paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true)), rollupBox(ctx, feeErg + rollX, litId -> rollY)))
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
      val plan = LD2Settlement.batch(params, Seq(hubE, clE), BigInt(amount), 0, 0, 0, Seq(hubLeg, clLeg))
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
        Seq(b.successor(spent, stateHash(after)), nextHub, nextRealCl, decoyOneUnit,
          paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true)),
          rollupBox(ctx, feeErg + rollX, litId -> rollY)))
      rejectsAtSigning(b.producer, decoyTx)
    }
  }

  property("A zero-move V2 leg does not divert routed LP shares away from the rollup") {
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
      val nearPlan = LD2Settlement.batch(params, Seq(nearE, dexE), BigInt(amount), 0, 0, 0,
        Seq(Leg(nearE, 0, 0), Leg(dexE, amount, -dexOut)))
      assert(nearPlan.lpRouted == 0 && nearPlan.rollRouted > 0, "with v2Moved == 0, the rollup takes the full 35% of the saving")
      val nearNextHub = nearHub.box(ctx).setCreationHeight(b.height)
      val nextDex = legacyPool(ctx, dexBefore.ergReserve + amount, dexBefore.litReserve - dexOut, dexBefore.nft, dexBefore.fee)
        .setCreationHeight(b.height)
      val nearAfter = Seq(moved(nearE, ctx, nearNextHub, nearHub.reserves),
        dexE.copy(state = LD2Settlement.stateOf(inputAt(nextDex, ctx, 0)),
          curX = dexBefore.ergReserve + amount, curY = dexBefore.litReserve - dexOut))
      assert(inBand(nearAfter) && nearPlan.bestExecution(nearAfter))
      def nearTx(rollLit: BigInt) = {
        val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 3, Seq(poolNft, dexBefore.nft))
        val spent = b.spend(b.singleton(b.height, stateHash(Seq(nearE, dexE))), 0,
          batchVars(Seq(nearE, dexE), Seq((0, (1, 1)), (1, (2, 2)))): _*)
        b.mined(Seq(spent, legInput(nearIn, xIn = true, 0L, 0L), dexIn, filled(o, 3), b.producerInput(5L * erg)),
          Seq(b.successor(spent, stateHash(nearAfter)), nearNextHub, nextDex,
            paid(b, o, Some(litId), nearPlan.owedFor(BigInt(amount), sellsX = true)),
            rollupBox(ctx, feeErg + nearPlan.rollup._1, litId -> rollLit)))
      }
      accepts(b.producer, nearTx(nearPlan.rollup._2))
      rejectsAtSigning(b.producer, nearTx(nearPlan.rollup._2 - 1))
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
  private def hubAlone(b: Block, others: Seq[Entry]): (UnsignedTransaction, Entry) = {
    val ctx = b.ctx
    val pool = hub
    val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
    val hubE = hubEntry(hubIn, pool)
    val listed = hubE +: others
    val amount = 5L * erg
    val quoteOut = pool.reserves.swap(amount, xIn = true, pool.policy(1), pool.policy(3)).get.amountOut
    val leg = Leg(hubE, amount, -quoteOut)
    val plan = LD2Settlement.batch(params, listed, BigInt(amount), 0, 0, 0, Seq(leg))
    val (dueX, dueY) = plan.lpDue(leg)
    val (nextPool, out) = pool.swapped(amount, xIn = true, pool.policy(1), pool.policy(3), extra = (dueX.toLong, dueY.toLong))
    val nextHub = nextPool.box(ctx).setCreationHeight(b.height)
    val after = moved(hubE, ctx, nextHub, nextPool.reserves)
    val o = ergLitOrder(b, amount, sellsErg = true, 1000L, 2)
    val spent = b.spend(b.singleton(b.height, stateHash(listed)), 0, batchVars(listed, Seq((0, (1, 1)))): _*)
    val (rollX, rollY) = plan.rollup
    val tx = b.mined(Seq(spent, legInput(hubIn, xIn = true, amount, out), filled(o, 2), b.producerInput(5L * erg)),
      Seq(b.successor(spent, stateHash(after +: others)), nextHub,
        paid(b, o, Some(litId), plan.owedFor(BigInt(amount), sellsX = true)), rollupBox(ctx, feeErg + rollX, litId -> rollY)))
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
}
