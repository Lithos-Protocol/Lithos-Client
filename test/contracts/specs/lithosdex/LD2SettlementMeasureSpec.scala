package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.v2.LD2Scripts.{OpPublicSwap, OpSettle}
import lithosdex.v2.LD2Settlement.{Entry, ErgId, Leg, Params}
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.v2.{LD2BuyLits, LD2CandidateContext, LD2Chains, LD2Orders, LD2RollupFees, LD2Scripts, LD2Settlement, LD2SettlementBuilder, LD2Swaps}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import transactions.candidate.BlockTxMessages.CandidateTx
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.io.Source

/**
 * Benchmarks for LithosDex V2 handoff 8 step 2:
 *   1. Contract sizes (including LD2_SettlementLogic).
 *   2. D8 shared vs ERG/token-specialized pool templates (10% fallback test).
 *   3. Initialization combined AVL+ proof + per-venue checks at realistic venue counts.
 *   4. Batch bytes and evaluator cost across total venue count, on-pair count, leg count, and CoW legs.
 *   5. N3 marginal-rate rounding error across trade sizes for parameter 10 (bestExecutionBps).
 */
class LD2SettlementMeasureSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val params = Params()
  private val lit: Array[Byte] = litId.getBytes
  private val feeErg = LD2Settlement.Params().minLithosFeeErg
  private val refund = 2000000L

  private def script(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  private def legacyTypes(ctx: BlockchainContext): Seq[Contract] =
    Seq(script(ctx, "{ sigmaProp(HEIGHT > 2) }"), script(ctx, "{ sigmaProp(HEIGHT > 3) }"))

  private def venueTypes(ctx: BlockchainContext): Seq[Array[Byte]] =
    v2(ctx).poolTypes ++ legacyTypes(ctx).map(_.hashedPropBytes)

  private def readResource(path: String): String = {
    val resource = Source.fromResource("mockwebserver/node_responses/" + path)
    try resource.mkString finally resource.close()
  }

  private def withParent[A](digest: Array[Byte])(run: BlockchainContext => A): A = {
    val headers = new JsonParser().parse(readResource("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = readResource("response_NodeInfo_v6.json")
    val height = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val tip = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    tip.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava, Seq.empty[String].asJava, true).execute(ctx => run(ctx))
  }

  private def idOf(prefix: Int, index: Int): ErgoId = {
    val b = Array.fill[Byte](32)(prefix.toByte)
    b(30) = ((index >> 8) & 0xff).toByte
    b(31) = (index & 0xff).toByte
    new ErgoId(b)
  }

  private def hexTxId(n: Int): String = f"$n%064x"

  /** A batch's rollup outputs on ERG/LIT: its ERG and an auction of the LIT owed, at the pinned terms. */
  private def rollupOuts(b: Block, onPair: Seq[LD2Settlement.Entry], ergValue: BigInt, litOwed: BigInt): Seq[UTXO] = {
    val auctions = if (litOwed <= 0) Seq.empty else Seq(Token(litId, litOwed.toLong) ->
      LD2Settlement.auctionTerms(onPair, onPair, ErgId, lit, lit, litOwed.toLong, b.height))
    LD2RollupFees.settlementOutputs(v2(b.ctx), ergValue.toLong, auctions)
  }

  /** The producer's LD2_BuyLit box for `count` ERG-only orders. */
  private def buyLitOut(b: Block, count: Int): UTXO =
    LD2BuyLits.made(v2(b.ctx), contractOf(b.producer), count.toLong, params).setCreationHeight(b.height)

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
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0))

    def producerInput(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(producer), value, tokens), ctx, 1, "73" * 32)

    def singleton(last: Int, state: Array[Byte]): UTXO =
      UTXO(v2(ctx).settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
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

    def mined(inputs: Seq[InputUTXO], outputs: Seq[UTXO]): UnsignedTransaction =
      buildMined(ctx, lender, inputs, outputs, producer.getAddress, guardData, height = height)
  }

  private def measure(label: String)(sign: => SignedTransaction): (Int, Long, Long) = {
    val t0 = System.nanoTime()
    val signed = sign
    val ms = (System.nanoTime() - t0) / 1000000L
    val bytes = CandidateTx.signedSize(signed)
    val cost = signed.getCost.toLong
    println(f"[MEASURE] $label%-55s | bytes=$bytes%6d | cost=$cost%7d | ms=$ms%4d")
    (bytes, cost, ms)
  }

  property("1. Measure compiled contract sizes in LD2Scripts") {
    withCtx { ctx =>
      val s = v2(ctx)
      val frIds = LD2Scripts.FullRangeIds(poolNft, vaultNft, provToken, None, litId)
      val frScripts = s.fullRangePool(frIds)
      val items = Seq(
        "fullRange.guard" -> s.fullRange.guard,
        "fullRange.publicSwap" -> s.fullRange.publicSwap,
        "fullRange.settle" -> s.fullRange.settle,
        "fullRange.admin (FRLiquidity)" -> s.fullRange.admin,
        "fullRange.refresh" -> s.fullRange.refresh,
        "cl.guard" -> s.cl.guard,
        "cl.publicSwap" -> s.cl.publicSwap,
        "cl.settle" -> s.cl.settle,
        "cl.admin (CLAdmin)" -> s.cl.admin,
        "cl.refresh" -> s.cl.refresh,
        "positionMint" -> s.positionMint,
        "settlement" -> s.settlement,
        "rollupFeeBox" -> s.rollupFeeBox,
        "order" -> s.order,
        "streamOrder" -> s.streamOrder,
        "chainOrder" -> s.chainOrder,
        "chainSurplus" -> s.chainSurplus,
        "buyLit" -> s.buyLit,
        "feeAuction" -> s.feeAuction,
        "settlementInit" -> s.settlementInit,
        "settlementPlain" -> s.settlementPlain,
        "settlementChain" -> s.settlementChain,
        "fullRangeCreate" -> s.fullRangeCreate,
        "fullRangeCreateLogic" -> s.fullRangeCreateLogic,
        "vault (ERG/LIT)" -> frScripts.vault,
        "provisionLogic" -> frScripts.provisionLogic,
        "provisionGuard" -> frScripts.provisionGuard
      )
      println("[MEASURE] === Contract sizes ===")
      items.foreach { case (name, c) =>
        println(f"[MEASURE] $name%-32s | propBytes=${c.propBytes.length}%5d | template=${c.ergoTree.template.length}%5d | valueBytes=${c.valueBytes.length}%5d")
      }
      // Every box-carried proposition must stay well below Ergo's 4096-byte MaxPropositionBytes limit.
      val logicModules = Set("settlementInit", "settlementPlain", "settlementChain", "fullRangeCreateLogic")
      items.filterNot(i => logicModules(i._1)).foreach { case (name, c) =>
        assert(c.propBytes.length <= 4096, s"$name exceeds 4096 propBytes")
      }
    }
  }

  property("2. Measure D8 shared vs ERG/token-specialized pool templates against the 10% fallback") {
    withCtx { ctx =>
      val s = v2(ctx)
      val proto = s.protocol
      def b(id: ErgoId) = Colls.fromArray(id.getBytes)
      // Specialized ERG/token source: replaces runtime xIsErg check with constant true and removes token-X scan.
      val rawSource = ScriptGenerator.mkLithosDexScript("LD2_PoolSwap")
      val specializedSource = rawSource
        .replace("val xIsErg       = tokenX.size == 0", "val xIsErg       = true")
        .replace(
          """  def xBalance(box: Box): BigInt = {
    val xTokens = box.tokens.fold(0L, { (xSum: Long, xEntry: (Coll[Byte], Long)) =>
      if (xEntry._1 == tokenX) xSum + xEntry._2 else xSum
    })
    if (xIsErg) box.value.toBigInt - box.R6[Coll[Long]].get(2) else xTokens.toBigInt
  }""",
          """  def xBalance(box: Box): BigInt = {
    box.value.toBigInt - box.R6[Coll[Long]].get(2)
  }""")
      def compileSpecialized(cl: Boolean, settle: Boolean): Contract =
        Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.create()
          .item("CONST_CL", cl).item("CONST_SETTLE", settle)
          .item("CONST_EMISSION_NFT", b(proto.emissionNft))
          .item("CONST_SETTLEMENT_NFT", b(proto.settlementNft))
          .item("CONST_MIN_RENT", LDHelpers.MIN_RENT).build(),
          specializedSource, Seq.empty[Mutator])

      val specPub = compileSpecialized(cl = false, settle = false)
      val specSet = compileSpecialized(cl = false, settle = true)
      val specPins = Seq(specPub, specSet, s.fullRange.admin, s.fullRange.refresh).flatMap(_.hashedValueBytes).toArray
      val specGuard = Contract.fromErgoScript(ctx.getNetworkType,
        ConstantsBuilder.create().item("CONST_GUARD_PINS", Colls.fromArray(specPins)).build(),
        ScriptGenerator.mkLithosDexScript("LD2_PoolGuard"), Seq.empty[Mutator])
      val specOps = LD2Scripts.PoolOps(specGuard, specPub, specSet, s.fullRange.admin, s.fullRange.refresh)

      println("[MEASURE] === D8 Shared vs ERG-only Specialized ===")
      val pubSizeDiffPct = 100.0 * (s.fullRange.publicSwap.valueBytes.length - specPub.valueBytes.length) / specPub.valueBytes.length
      val setSizeDiffPct = 100.0 * (s.fullRange.settle.valueBytes.length - specSet.valueBytes.length) / specSet.valueBytes.length
      println(f"[MEASURE] Hub Op 0 valueBytes: shared=${s.fullRange.publicSwap.valueBytes.length} vs ergOnly=${specPub.valueBytes.length} (diff=$pubSizeDiffPct%+.2f%%)")
      println(f"[MEASURE] Hub Op 1 valueBytes: shared=${s.fullRange.settle.valueBytes.length} vs ergOnly=${specSet.valueBytes.length} (diff=$setSizeDiffPct%+.2f%%)")

      val lender = miner(ctx)
      val outsider = proverWith(ctx, otherSecret)
      val trader = proverWith(ctx, funderSecret)
      val emission = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32)
      val singletonData = inputAt(singletonStandIn(ctx), ctx, 0, "71" * 32)
      val pool = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0))

      // `queued` lenders wait at the head of the collateral queue; the swap proves each of their boxes.
      def runOp0(ops: LD2Scripts.PoolOps, guard: Contract, queued: Int = 0): SignedTransaction = {
        val queuedEmission = inputAt(emissionBox(ctx, Seq(entryOf(lender)), tail = queued.toLong), ctx, 0, "72" * 32)
        val queue = (0 until queued).map(i =>
          inputAt(queueBox(ctx, proverWith(ctx, java.math.BigInteger.valueOf(7000L + i)), i.toLong), ctx, i, "7" + i + "a" + "0" * 61))
        val (next, out) = pool.swapped(erg, xIn = true, HubPolicy(0), HubPolicy(2))
        val inBox = pool.box(ctx).copy(contract = guard)
        val outBox = next.box(ctx).copy(contract = guard)
        val poolIn = poolInput(ctx, inBox, ops, OpPublicSwap, 0, 0)
          .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
          .withCtxVar(5.toByte, queueVar(queue.indices.map(_ + 2): _*))
        val tx = buildMined(ctx, outsider,
          Seq(poolIn, inputAt(UTXO(contractOf(trader), 2L * erg), ctx, 0, "73" * 32)),
          Seq(outBox, UTXO(contractOf(trader), 1000000L, Seq(Token(litId, out)))),
          trader.getAddress, Seq(queuedEmission, singletonData) ++ queue)
        accepts(trader, tx)
      }

      def runOp1(ops: LD2Scripts.PoolOps, guard: Contract): SignedTransaction = {
        val (next, out) = pool.swapped(erg, xIn = true, HubPolicy(1), HubPolicy(3))
        val inBox = pool.box(ctx).copy(contract = guard)
        val outBox = next.box(ctx).copy(contract = guard)
        val sing = singletonInput(ctx, 0, 0)
        val poolIn = poolInput(ctx, inBox, ops, OpSettle, 1, 1)
          .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, erg, out, 0L, 0L))
        val tx = buildMined(ctx, lender,
          Seq(sing, poolIn, inputAt(UTXO(contractOf(trader), 3L * erg), ctx, 0, "73" * 32)),
          Seq(sing.toUTXO, outBox, UTXO(contractOf(trader), 1000000L, Seq(Token(litId, out)))),
          trader.getAddress)
        accepts(trader, tx)
      }

      val (sh0Bytes, sh0Cost, _) = measure("D8 Hub Op 0 (shared)")(runOp0(s.fullRange, s.fullRange.guard))
      val (sp0Bytes, sp0Cost, _) = measure("D8 Hub Op 0 (ERG-only)")(runOp0(specOps, specGuard))
      measure("Hub Op 0 (shared), five lenders queued")(runOp0(s.fullRange, s.fullRange.guard, queued = 5))
      val (sh1Bytes, sh1Cost, _) = measure("D8 Hub Op 1 (shared)")(runOp1(s.fullRange, s.fullRange.guard))
      val (sp1Bytes, sp1Cost, _) = measure("D8 Hub Op 1 (ERG-only)")(runOp1(specOps, specGuard))
      println(f"[MEASURE] D8 Op 0 delta: bytes=${100.0 * (sh0Bytes - sp0Bytes) / sp0Bytes}%+.2f%%, cost=${100.0 * (sh0Cost - sp0Cost) / sp0Cost}%+.2f%%")
      println(f"[MEASURE] D8 Op 1 delta: bytes=${100.0 * (sh1Bytes - sp1Bytes) / sp1Bytes}%+.2f%%, cost=${100.0 * (sh1Cost - sp1Cost) / sp1Cost}%+.2f%%")
    }
  }

  property("3. Measure initialization combined AVL+ proof and per-venue checks at N = 5, 10, 20, 30, 40") {
    println("[MEASURE] === Initialization at realistic venue counts ===")
    val counts = Seq(5, 10, 20, 30, 40)
    counts.foreach { n =>
      val (inputs, entries, tree) = withCtx { ctx =>
        val pairs = (0 until 10).map(i => idOf(0x20, i))
        val boxesWithEntries: Seq[(UTXO, InputUTXO => Entry)] = (0 until n).map { i =>
          if (i == 0) {
            val h = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0))
            h.box(ctx) -> ((in: InputUTXO) => Entry(h.nft.getBytes, LD2Settlement.stateOf(in), ErgId, lit,
              LD2Settlement.KindFullRange, h.policy(1), h.reserves.realX, h.reserves.realY, 0L, 0L, h.reserves.realX, h.reserves.realY))
          } else if (i % 3 == 1) {
            val pid = idOf(0x30, i)
            val tok = if (i < 10) litId else pairs(i % pairs.size)
            val pos = Position(Pair(None, tok), Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)), id = pid)
            pos.box(ctx) -> ((in: InputUTXO) => Entry(pid.getBytes, LD2Settlement.stateOf(in), ErgId, tok.getBytes,
              LD2Settlement.KindCL, pos.policy(1), pos.reserves.realX, pos.reserves.realY,
              pos.reserves.virtualX.toLong, pos.reserves.virtualY.toLong, pos.reserves.realX, pos.reserves.realY))
          } else if (i % 3 == 2) {
            val nft = idOf(0x40, i)
            val lp = idOf(0x41, i)
            val tok = if (i < 10) litId else pairs(i % pairs.size)
            val dex = UTXO(legacyTypes(ctx).head, 50L * erg, Seq(Token(nft, 1L), Token(lp, 1000L), Token(tok, 100L * erg)),
              Seq(ErgoValue.of(997)))
            dex -> ((in: InputUTXO) => Entry(nft.getBytes, LD2Settlement.stateOf(in), ErgId, tok.getBytes,
              LD2Settlement.KindErgoDexN2T, 9970L, 50L * erg, 100L * erg, 0L, 0L, 50L * erg, 100L * erg))
          } else {
            val tok = pairs(i % pairs.size)
            val (x, y) = if (LD2Settlement.canonical(lit, tok.getBytes)) (litId, tok) else (tok, litId)
            val pNft = idOf(0x45, i)
            val vNft = idOf(0x46, i)
            val prTok = idOf(0x47, i)
            val fr = FullRange(Pair(Some(x), y), Reserves(100L * erg, 200L * erg, 0, 0),
              nft = pNft, vault = vNft, provision = prTok)
            fr.box(ctx) -> ((in: InputUTXO) => Entry(pNft.getBytes, LD2Settlement.stateOf(in), x.getBytes, y.getBytes,
              LD2Settlement.KindFullRange, fr.policy(1), fr.reserves.realX, fr.reserves.realY, 0L, 0L, fr.reserves.realX, fr.reserves.realY))
          }
        }
        val ins = boxesWithEntries.zipWithIndex.map { case ((box, _), i) => inputAt(box, ctx, 4 + i, hexTxId(100 + i)) }
        val ents = ins.zip(boxesWithEntries).map { case (in, (_, mk)) => mk(in) }
        val t = treeWith(ins.map(in => in.id.getBytes -> in.bytes))
        (ins, ents, t)
      }
      withParent(tree.digest) { ctx =>
        val b = Block(ctx, above = true)
        val proof = tree.lookUp(inputs.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
        val spent = b.spend(b.singleton(b.height - 3, Array.fill[Byte](32)(1)), 0,
          6.toByte -> byteColls(entries.map(_.bytes)),
          7.toByte -> bytes(proof),
          8.toByte -> ErgoValue.of(Colls.fromArray(inputs.indices.map(_ + 4).toArray), scalaIntType))
        val child = LD2CandidateContext.child(b.ctx, b.height, b.lender.getAddress.getPublicKeyGE)
        val unsigned = TxBuilder(child.context)
          .setInputs(spent, b.producerInput(erg))
          .setOutputs(b.successor(spent, LD2Settlement.stateHash(entries)))
          .setDataInputs((b.guardData ++ inputs): _*)
          .setPreHeader(child.preHeader)
          .buildTx(Parameters.MinFee, b.producer.getAddress)
        val (txBytes, txCost, _) = measure(s"Init N=$n venues (proof=${proof.length}B, list=${n * 185}B)")(accepts(b.producer, unsigned))
        assert(txBytes > 0 && txCost > 0)
      }
    }
  }

  property("4. Measure batch bytes and cost across total venues, on-pair venues, routed legs, and CoW legs") {
    println("[MEASURE] === Batch scaling: total venues N (with 4 on ERG/LIT, 2 routed legs, 3 orders) ===")
    withCtx { ctx =>
      val b = Block(ctx)
      val pool = FullRange(ErgLit, Reserves(1000L * erg, 2000L * erg, 0, 0))
      val pos1 = Position(ErgLit, Reserves(100L * erg, 200L * erg, BigInt(300L * erg), BigInt(600L * erg)), id = positionId)

      def offPairEntry(i: Int): Entry =
        Entry(idOf(0x48, i).getBytes, Array.fill[Byte](32)(7), ErgId, idOf(0x20, i % 10).getBytes,
          LD2Settlement.KindErgoDexN2T, 9970L, 50L * erg, 100L * erg, 0L, 0L, 50L * erg, 100L * erg)

      def runRoutedBatch(extraOnPair: Seq[Entry], offPair: Seq[Entry], orderCount: Int,
                         extraClLegs: Int = 0, perOrderErg: Long = 2L * erg, sellLit: Long = 4L * erg): (Int, Long, Long) = {
        val extraPositions = (0 until extraClLegs).map { i =>
          Position(ErgLit, Reserves(100L * erg, 200L * erg, BigInt(300L * erg), BigInt(600L * erg)), id = idOf(0x35, i))
        }
        val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
        val clIn = poolInput(ctx, pos1.box(ctx), v2(ctx).cl, OpSettle, 2, 2)
        val extraClIns = extraPositions.zipWithIndex.map { case (p, i) =>
          poolInput(ctx, p.box(ctx), v2(ctx).cl, OpSettle, 3 + i, 3 + i)
        }
        val hubE = Entry(pool.nft.getBytes, LD2Settlement.stateOf(hubIn), ErgId, lit, LD2Settlement.KindFullRange,
          pool.policy(1), pool.reserves.realX, pool.reserves.realY, 0L, 0L, pool.reserves.realX, pool.reserves.realY)
        val clE = Entry(pos1.id.getBytes, LD2Settlement.stateOf(clIn), ErgId, lit, LD2Settlement.KindCL,
          pos1.policy(1), pos1.reserves.realX, pos1.reserves.realY, pos1.reserves.virtualX.toLong, pos1.reserves.virtualY.toLong,
          pos1.reserves.realX, pos1.reserves.realY)
        val extraClEs = extraPositions.zip(extraClIns).map { case (p, in) =>
          Entry(p.id.getBytes, LD2Settlement.stateOf(in), ErgId, lit, LD2Settlement.KindCL,
            p.policy(1), p.reserves.realX, p.reserves.realY, p.reserves.virtualX.toLong, p.reserves.virtualY.toLong,
            p.reserves.realX, p.reserves.realY)
        }
        val legCount = 2 + extraClLegs
        val allEntries = (Seq(hubE, clE) ++ extraClEs) ++ extraOnPair ++ offPair
        val onPair = allEntries.filter(_.onPair(ErgId, lit))

        val totalErg = perOrderErg * orderCount
        val ordersX = (0 until orderCount).map { i =>
          inputAt(UTXO(v2(ctx).order, perOrderErg + feeErg + refund, Seq.empty, Seq(
            bytes(contractOf(b.trader).propBytes), byteColls(Seq(pool.nft.getBytes, pos1.id.getBytes)),
            longs(perOrderErg, 1L, 1000L, feeErg, 0L, 0L, 0L, 1000000L),
            ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(lit)),
            ErgoValue.of(b.trader.getAddress.getSigmaBoolean))), ctx, 1 + legCount + i, hexTxId(300 + i))
        }
        val orderY = inputAt(UTXO(v2(ctx).order, feeErg + refund, Seq(Token(litId, sellLit)), Seq(
          bytes(contractOf(b.trader).propBytes), byteColls(Seq(pool.nft.getBytes)),
          longs(sellLit, 1L, 1000L, feeErg, 0L, 0L, 0L, 1000000L),
          ErgoValue.pairOf(bytes(lit), bytes(Array.emptyByteArray)),
          ErgoValue.of(b.trader.getAddress.getSigmaBoolean))), ctx, 1 + legCount + orderCount, hexTxId(399))

        val crossPlan = LD2Settlement.batch(params, onPair, BigInt(totalErg), BigInt(sellLit), Seq.empty)
        val residual = crossPlan.residualX.toLong
        // Equal-margin split between hub and (1 + extraClLegs) identical CL positions.
        val nCl = 1 + extraClLegs
        var low = 0L; var high = residual
        while (low < high) {
          val mid = low + (high - low + 1) / 2
          val hR = pool.reserves.swap(mid, xIn = true, pool.policy(1), pool.policy(3)).get.reserves
          val perCl = (residual - mid) / nCl
          val cR = if (perCl > 0) pos1.reserves.swap(perCl, xIn = true, ClPolicy(1), ClPolicy(2)).get.reserves else pos1.reserves
          if (LD2Settlement.rateAtLeast(hubE.copy(curX = hR.realX, curY = hR.realY), clE.copy(curX = cR.realX, curY = cR.realY), sellsX = true, 0L)) low = mid
          else high = mid - 1
        }
        val hubShare = low
        val clRem = residual - hubShare
        val clShares = (0 until nCl).map(i => clRem / nCl + (if (i < (clRem % nCl)) 1L else 0L))
        val hQ = pool.reserves.swap(hubShare, xIn = true, pool.policy(1), pool.policy(3)).get
        val allCls = pos1 +: extraPositions
        val allClEs = clE +: extraClEs
        val allClIns = clIn +: extraClIns
        val cQs = allCls.zip(clShares).map { case (p, sh) => p.reserves.swap(sh, xIn = true, ClPolicy(1), ClPolicy(2)).get }
        val hubLeg = Leg(hubE, hubShare, -hQ.amountOut)
        val clLegs = allClEs.zip(clShares.zip(cQs)).map { case (e, (sh, q)) => Leg(e, sh, -q.amountOut) }
        val plan = LD2Settlement.batch(params, onPair, BigInt(totalErg), BigInt(sellLit), hubLeg +: clLegs)
        val (hDx, hDy) = plan.lpDue(hubLeg)
        val (nextHubP, _) = pool.swapped(hubShare, xIn = true, pool.policy(1), pool.policy(3), extra = (hDx.toLong, hDy.toLong))
        val nextHubBox = nextHubP.box(ctx).setCreationHeight(b.height)
        val nextClBoxes = allCls.zip(cQs.zip(clLegs)).map { case (p, (q, leg)) =>
          val (dx, dy) = plan.lpDue(leg)
          p.copy(reserves = q.reserves, pendingX = q.feeX + dx.toLong, pendingY = q.feeY + dy.toLong).box(ctx).setCreationHeight(b.height)
        }
        val after = (hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHubBox, ctx, 0)),
            curX = nextHubP.reserves.realX, curY = nextHubP.reserves.realY) +:
          allClEs.zip(cQs.zip(nextClBoxes)).map { case (e, (q, nb)) =>
            e.copy(state = LD2Settlement.stateOf(inputAt(nb, ctx, 0)), curX = q.reserves.realX, curY = q.reserves.realY)
          }) ++ extraOnPair ++ offPair

        val legTuples = (0 until legCount).map(i => (i, (1 + i, 1 + i))).toArray
        val legsVar = ErgoValue.of(Colls.fromArray(legTuples),
          ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))
        val spent = b.spend(b.singleton(b.height, LD2Settlement.stateHash(allEntries)), 0,
          6.toByte -> byteColls(allEntries.map(_.bytes)), 9.toByte -> legsVar,
          10.toByte -> ErgoValue.pairOf(bytes(ErgId), bytes(lit)))
        val allOrders = ordersX :+ orderY
        val fills = allOrders.zipWithIndex.map { case (o, i) =>
          o.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(1 + legCount + i))
        }
        val payouts = ordersX.map(o => UTXO(contractOf(b.trader), refund,
          Seq(Token(litId, plan.owedFor(BigInt(perOrderErg), sellsX = true).toLong)), Seq(bytes(o.id.getBytes)))) :+
          UTXO(contractOf(b.trader), refund + plan.owedFor(BigInt(sellLit), sellsX = false).toLong, Seq.empty, Seq(bytes(orderY.id.getBytes)))
        val (rollX, rollY) = plan.rollup
        val rollup = rollupOuts(b, onPair, allOrders.size * (feeErg - params.buyLitErg) + rollX, rollY) :+
          buyLitOut(b, allOrders.size)
        val clLegInputs = allClIns.zip(clShares.zip(cQs)).map { case (in, (sh, q)) =>
          in.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, sh, q.amountOut, 0L, 0L))
        }
        val tx = b.mined(
          (Seq(spent, hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, hubShare, hQ.amountOut, 0L, 0L))) ++
            clLegInputs ++ fills) :+ b.producerInput(5L * erg),
          Seq(b.successor(spent, LD2Settlement.stateHash(after, plan.directionsAfter(ErgId, lit, Seq.empty))), nextHubBox) ++
            nextClBoxes ++ payouts ++ rollup)
        measure(s"Batch totalN=${allEntries.size} onPair=${onPair.size} legs=$legCount orders=${allOrders.size}")(accepts(b.producer, tx))
      }

      val dexWide = Seq(
        Entry(idOf(0x40, 1).getBytes, Array.fill[Byte](32)(5), ErgId, lit, LD2Settlement.KindErgoDexN2T,
          9700L, 200L * erg, 396L * erg, 0L, 0L, 200L * erg, 396L * erg),
        Entry(idOf(0x40, 2).getBytes, Array.fill[Byte](32)(6), ErgId, lit, LD2Settlement.KindErgoDexN2T,
          9700L, 200L * erg, 404L * erg, 0L, 0L, 200L * erg, 404L * erg)
      )
      Seq(4, 10, 20, 30, 40).foreach { totalN =>
        val off = (0 until (totalN - 4)).map(offPairEntry)
        runRoutedBatch(dexWide, off, orderCount = 2)
      }

      println("[MEASURE] === Batch scaling: on-pair venues (N3 + noGap scaling), totalN=onPair, legs=2 ===")
      Seq(2, 4, 8, 12, 16).foreach { pairN =>
        val extras = (0 until (pairN - 2)).map { i =>
          val litR = (396L + (i % 9)) * erg
          Entry(idOf(0x42, i).getBytes, Array.fill[Byte](32)(5), ErgId, lit, LD2Settlement.KindErgoDexN2T,
            9700L, 200L * erg, litR, 0L, 0L, 200L * erg, litR)
        }
        runRoutedBatch(extras, Seq.empty, orderCount = 2)
      }

      println("[MEASURE] === Batch scaling: routed taking legs (N3 legs * onPair), onPair=10 ===")
      Seq(0, 1, 2, 4).foreach { extraCls =>
        val extras = (0 until (8 - extraCls)).map { i =>
          val litR = (396L + (i % 9)) * erg
          Entry(idOf(0x43, i).getBytes, Array.fill[Byte](32)(5), ErgId, lit, LD2Settlement.KindErgoDexN2T,
            9700L, 200L * erg, litR, 0L, 0L, 200L * erg, litR)
        }
        runRoutedBatch(extras, Seq.empty, orderCount = 3, extraClLegs = extraCls)
      }

      println("[MEASURE] === Batch scaling: order count (totalN=20, onPair=4, legs=2) ===")
      val off16 = (0 until 16).map(offPairEntry)
      Seq(2, 4, 6, 8, 12).foreach { ordX =>
        runRoutedBatch(dexWide, off16, orderCount = ordX, perOrderErg = erg / 2, sellLit = erg)
      }

      println("[MEASURE] === CoW deposit-only legs scaling (parameter 9: minCowShareBps) ===")
      Seq(1, 2, 4, 6, 8, 10, 12).foreach { legCount =>
        val cls = (1 until legCount).map(i =>
          Position(ErgLit, Reserves(100L * erg, 200L * erg, BigInt(300L * erg), BigInt(600L * erg)), id = idOf(0x31, i)))
        val hubIn = poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpSettle, 1, 1)
        val clIns = cls.zipWithIndex.map { case (p, i) => poolInput(ctx, p.box(ctx), v2(ctx).cl, OpSettle, 2 + i, 2 + i) }
        val hubE = Entry(pool.nft.getBytes, LD2Settlement.stateOf(hubIn), ErgId, lit, LD2Settlement.KindFullRange,
          pool.policy(1), pool.reserves.realX, pool.reserves.realY, 0L, 0L, pool.reserves.realX, pool.reserves.realY)
        val clEs = cls.zip(clIns).map { case (p, in) =>
          Entry(p.id.getBytes, LD2Settlement.stateOf(in), ErgId, lit, LD2Settlement.KindCL,
            p.policy(1), p.reserves.realX, p.reserves.realY, p.reserves.virtualX.toLong, p.reserves.virtualY.toLong,
            p.reserves.realX, p.reserves.realY)
        }
        val entries = hubE +: clEs
        val ergIn = 15L * erg
        val litIn = 30L * erg
        val legs = entries.map(Leg(_, 0, 0))
        val plan = LD2Settlement.batch(params, entries, BigInt(ergIn), BigInt(litIn), legs)
        val (hDx, hDy) = plan.lpDue(legs.head)
        val nextHubBox = pool.advance(hDx.toLong, hDy.toLong).box(ctx).setCreationHeight(b.height)
        val nextClBoxes = cls.zip(legs.tail).map { case (p, leg) =>
          val (dx, dy) = plan.lpDue(leg)
          p.copy(pendingX = dx.toLong, pendingY = dy.toLong).box(ctx).setCreationHeight(b.height)
        }
        val after = (hubE.copy(state = LD2Settlement.stateOf(inputAt(nextHubBox, ctx, 0))) +:
          clEs.zip(nextClBoxes).map { case (e, nb) => e.copy(state = LD2Settlement.stateOf(inputAt(nb, ctx, 0))) })
        val legIdx = entries.indices.map(i => (i, (1 + i, 1 + i))).toArray
        val legsVar = ErgoValue.of(Colls.fromArray(legIdx),
          ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType)))
        val spent = b.spend(b.singleton(b.height, LD2Settlement.stateHash(entries)), 0,
          6.toByte -> byteColls(entries.map(_.bytes)), 9.toByte -> legsVar,
          10.toByte -> ErgoValue.pairOf(bytes(ErgId), bytes(lit)))
        val oX = inputAt(UTXO(v2(ctx).order, ergIn + feeErg + refund, Seq.empty, Seq(
          bytes(contractOf(b.trader).propBytes), byteColls(Seq(pool.nft.getBytes)),
          longs(ergIn, 1L, 1000L, feeErg, 0L, 0L, 0L, 1000000L),
          ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(lit)),
          ErgoValue.of(b.trader.getAddress.getSigmaBoolean))), ctx, 1 + legCount, hexTxId(401))
        val oY = inputAt(UTXO(v2(ctx).order, feeErg + refund, Seq(Token(litId, litIn)), Seq(
          bytes(contractOf(b.trader).propBytes), byteColls(Seq(pool.nft.getBytes)),
          longs(litIn, 1L, 1000L, feeErg, 0L, 0L, 0L, 1000000L),
          ErgoValue.pairOf(bytes(lit), bytes(Array.emptyByteArray)),
          ErgoValue.of(b.trader.getAddress.getSigmaBoolean))), ctx, 2 + legCount, hexTxId(402))
        val pX = UTXO(contractOf(b.trader), refund, Seq(Token(litId, plan.owedFor(BigInt(ergIn), sellsX = true).toLong)), Seq(bytes(oX.id.getBytes)))
        val pY = UTXO(contractOf(b.trader), refund + plan.owedFor(BigInt(litIn), sellsX = false).toLong, Seq.empty, Seq(bytes(oY.id.getBytes)))
        val (rollX, rollY) = plan.rollup
        val rollup = rollupOuts(b, entries, 2L * (feeErg - params.buyLitErg) + rollX, rollY) :+ buyLitOut(b, 2)
        val tx = b.mined(
          Seq(spent, hubIn.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, 0L, 0L, 0L, 0L))) ++
            clIns.map(_.withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(1L, 0L, 0L, 0L, 0L))) ++
            Seq(oX.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(1 + legCount)),
                oY.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(2.toByte, ErgoValue.of(2 + legCount)),
                b.producerInput(5L * erg)),
          Seq(b.successor(spent, LD2Settlement.stateHash(after, plan.directionsAfter(ErgId, lit, Seq.empty))), nextHubBox) ++
            nextClBoxes ++ Seq(pX, pY) ++ rollup)
        measure(s"CoW legs=$legCount (all deposit-only, 2 orders)")(accepts(b.producer, tx))
      }
    }
  }

  property("5. Measure N3 equal-margin rounding error for parameter 10 (bestExecutionBps)") {
    println("[MEASURE] === N3 equal-margin rounding error across trade sizes ===")
    val hubR = Reserves(5000L * erg, 10000L * erg, 0, 0)
    val clR = Reserves(200L * erg, 400L * erg, BigInt(600L * erg), BigInt(1200L * erg))
    val hubE = Entry(poolNft.getBytes, Array.fill[Byte](32)(0), ErgId, lit, LD2Settlement.KindFullRange,
      9955L, hubR.realX, hubR.realY, 0L, 0L, hubR.realX, hubR.realY)
    val clE = Entry(positionId.getBytes, Array.fill[Byte](32)(0), ErgId, lit, LD2Settlement.KindCL,
      9970L, clR.realX, clR.realY, clR.virtualX.toLong, clR.virtualY.toLong, clR.realX, clR.realY)
    val sizes = Seq(1000000L, 10000000L, 100000000L, erg, 10L * erg, 100L * erg, 500L * erg)
    var worstGapBps = 0.0
    sizes.foreach { amount =>
      var low = 0L; var high = amount
      while (low < high) {
        val mid = low + (high - low + 1) / 2
        val hAfter = if (mid == 0) hubE else { val r = hubR.swap(mid, xIn = true, 9955L, 15L).get.reserves; hubE.copy(curX = r.realX, curY = r.realY) }
        val cAfter = if (amount - mid == 0) clE else { val r = clR.swap(amount - mid, xIn = true, 9970L, 10L).get.reserves; clE.copy(curX = r.realX, curY = r.realY) }
        if (LD2Settlement.rateAtLeast(hAfter, cAfter, sellsX = true, 0L)) low = mid else high = mid - 1
      }
      val hA = if (low == 0) hubE else { val r = hubR.swap(low, xIn = true, 9955L, 15L).get.reserves; hubE.copy(curX = r.realX, curY = r.realY) }
      val cA = if (amount - low == 0) clE else { val r = clR.swap(amount - low, xIn = true, 9970L, 10L).get.reserves; clE.copy(curX = r.realX, curY = r.realY) }
      val (hN, hD) = hA.spot(sellsX = true)
      val (cN, cD) = cA.spot(sellsX = true)
      val hRate = BigDecimal(hN) / BigDecimal(hD)
      val cRate = BigDecimal(cN) / BigDecimal(cD)
      val gapBps = ((hRate - cRate).abs / hRate.min(cRate) * 10000).toDouble
      if (low > 0 && amount - low > 0) worstGapBps = math.max(worstGapBps, gapBps)
      println(f"[MEASURE] size=${amount / 1e9}%7.3f ERG | hubShare=${low / 1e9}%7.3f | clShare=${(amount - low) / 1e9}%7.3f | gapBps=$gapBps%.6f | passAt1bp=${LD2Settlement.rateAtLeast(hA, cA, true, 1L) && LD2Settlement.rateAtLeast(cA, hA, true, 1L)}")
    }
    println(f"[MEASURE] Worst split gap across realistic sizes (ERG/LIT 9-dec): $worstGapBps%.6f bps")

    // Also measure low-decimal tokens (e.g. 2-decimal SigUSD at 1 ERG = $1.00 = 100 raw units)
    println("[MEASURE] === N3 equal-margin rounding error on 2-decimal token (ERG / SigUSD) ===")
    val cases = Seq(
      ("500 ERG / $500 hub + 50/150v CL", Reserves(500L * erg, 50000L, 0, 0), Reserves(50L * erg, 5000L, BigInt(150L * erg), BigInt(15000L))),
      ("50 ERG / $50 hub + 10/30v CL", Reserves(50L * erg, 5000L, 0, 0), Reserves(10L * erg, 1000L, BigInt(30L * erg), BigInt(3000L))),
      ("10 ERG / $10 hub + 2/6v CL", Reserves(10L * erg, 1000L, 0, 0), Reserves(2L * erg, 200L, BigInt(6L * erg), BigInt(600L)))
    )
    cases.foreach { case (label, h0, c0) =>
      val hE = Entry(poolNft.getBytes, Array.fill[Byte](32)(0), ErgId, lit, LD2Settlement.KindFullRange,
        9955L, h0.realX, h0.realY, 0L, 0L, h0.realX, h0.realY)
      val cE = Entry(positionId.getBytes, Array.fill[Byte](32)(0), ErgId, lit, LD2Settlement.KindCL,
        9970L, c0.realX, c0.realY, c0.virtualX.toLong, c0.virtualY.toLong, c0.realX, c0.realY)
      var worst = 0.0
      Seq(erg / 2, erg, 2L * erg, 5L * erg, 10L * erg).filter(_ < h0.realX / 2).foreach { amount =>
        var low = 0L; var high = amount
        while (low < high) {
          val mid = low + (high - low + 1) / 2
          val hA = if (mid == 0) hE else { val r = h0.swap(mid, xIn = true, 9955L, 15L).get.reserves; hE.copy(curX = r.realX, curY = r.realY) }
          val cA = if (amount - mid == 0) cE else { val r = c0.swap(amount - mid, xIn = true, 9970L, 10L).get.reserves; cE.copy(curX = r.realX, curY = r.realY) }
          if (LD2Settlement.rateAtLeast(hA, cA, sellsX = true, 0L)) low = mid else high = mid - 1
        }
        val hA = if (low == 0) hE else { val r = h0.swap(low, xIn = true, 9955L, 15L).get.reserves; hE.copy(curX = r.realX, curY = r.realY) }
        val cA = if (amount - low == 0) cE else { val r = c0.swap(amount - low, xIn = true, 9970L, 10L).get.reserves; cE.copy(curX = r.realX, curY = r.realY) }
        if (low > 0 && amount - low > 0) {
          val (hN, hD) = hA.spot(sellsX = true)
          val (cN, cD) = cA.spot(sellsX = true)
          val gapBps = ((BigDecimal(hN) / BigDecimal(hD) - BigDecimal(cN) / BigDecimal(cD)).abs /
            (BigDecimal(hN) / BigDecimal(hD)).min(BigDecimal(cN) / BigDecimal(cD)) * 10000).toDouble
          worst = math.max(worst, gapBps)
        }
      }
      println(f"[MEASURE] 2-dec $label%-34s | worstSplitGap=$worst%.4f bps")
    }
  }

  property("6. Measure 4-hop chain batches, off-pair deposit legs, surplus release, and multi-chain last-hop scaling") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val gate     = scripts.protocol.gate
      val holdingScript = contractOf(proverWith(bctx, BigInteger.valueOf(4404L)))
      val guard = LD2SettlementBuilder.GuardData(
        emission = inputAt(emissionBox(bctx, Seq(entryOf(lender))), bctx, 0, "72" * 32),
        beacon   = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), bctx, 5, "74" * 32),
        config   = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
          Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), bctx, 9, "76" * 32),
        holding  = inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
          Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), bctx, 0, "74" * 32)
      )

      val tokenB = ErgoId.create("59" * 32)
      val tokenC = ErgoId.create("5a" * 32)
      val legacyDirectNft = ErgoId.create("81" * 32)
      val legacyLpToken   = ErgoId.create("89" * 32)
      val vTypes = venueTypes(bctx).toVector
      val legN2t = legacyTypes(bctx).head

      def mkFr(pair: Pair, rx: Long, ry: Long, seed: Int): LD2SettlementBuilder.V2Venue = {
        val fr = FullRange(pair, Reserves(rx, ry, 0, 0), policy = HubPolicy,
          nft = idOf(0xd0, seed), vault = idOf(0xd0, seed + 1), provision = idOf(0xd0, seed + 2))
        LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(inputAt(fr.box(bctx), bctx, 1, hexTxId(800 + seed)), scripts).get)
      }
      def mkDir(tok: ErgoId): LD2SettlementBuilder.LegacyVenue = {
        val box = UTXO(legN2t, 50L * erg, Seq(Token(legacyDirectNft, 1L), Token(legacyLpToken, 1000L), Token(tok, 50L * erg)),
          Seq(ErgoValue.of(970)))
        LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, bctx, 0, hexTxId(900)), LD2Settlement.KindErgoDexN2T).get
      }
      def mkState(venues: Vector[LD2SettlementBuilder.Venue], extraEntries: Vector[Entry] = Vector.empty): LD2SettlementBuilder.ChainState = {
        val sorted  = venues.sortBy(_.idHex)
        val entries = (sorted.map(_.entry) ++ extraEntries).sortBy(e => new ErgoId(e.id).toString)
        val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
          longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(vTypes),
          bytes(scripts.settlementOpHashes),
          ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries))),
          bytes(Array.fill[Byte](32)(0))
        )), bctx, 0, "70" * 32)
        LD2SettlementBuilder.ChainState(
          LD2SettlementBuilder.Singleton.parse(singBox, scripts).get,
          entries, sorted.map(v => v.idHex -> v).toMap, Vector.empty
        )
      }
      def offEntry(i: Int): Entry =
        Entry(idOf(0xe0, i).getBytes, Array.fill[Byte](32)(7), ErgId, idOf(0x21, i % 10).getBytes,
          LD2Settlement.KindErgoDexN2T, 9970L, 50L * erg, 100L * erg, 0L, 0L, 50L * erg, 100L * erg)

      val v0   = mkFr(ErgLit, 2000L * erg, 4000L * erg, 1)
      val v1   = mkFr(LitA, 4000L * erg, 2000L * erg, 5)
      val v2p  = mkFr(Pair(Some(tokenA), tokenB), 2000L * erg, 2000L * erg, 9)
      val v3p  = mkFr(Pair(Some(tokenB), tokenC), 2000L * erg, 2000L * erg, 13)
      val vDir = mkDir(tokenC)
      val baseVenues = Vector[LD2SettlementBuilder.Venue](v0, v1, v2p, v3p, vDir)

      val terms = LD2Chains.Terms(
        path = Vector(
          LD2Chains.Step(None, 15L * erg),
          LD2Chains.Step(Some(litId), 20L * erg),
          LD2Chains.Step(Some(tokenA), 10L * erg),
          LD2Chains.Step(Some(tokenB), 10L * erg),
          LD2Chains.Step(Some(tokenC), 10L * erg)
        ),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(v0.pool.id, v1.pool.id, v2p.pool.id, v3p.pool.id, legacyDirectNft)
      )

      def runHop(label: String, state: LD2SettlementBuilder.ChainState, pair: (Array[Byte], Array[Byte]),
                 orders: Seq[LD2Orders.Fill], funding: Seq[InputUTXO],
                 surpluses: Seq[LD2Chains.Surplus] = Seq.empty,
                 deliverPoolIds: Option[Set[String]] = None): (SignedTransaction, LD2SettlementBuilder.ChainState, Vector[InputUTXO]) = {
        val built = LD2SettlementBuilder.buildBatch(
          bctx, scripts, state, guard, pair, orders, funding, producer.getAddress, height,
          preHeader = Some(child.preHeader), surpluses = surpluses, deliverPoolIds = deliverPoolIds
        ).get
        var signed: SignedTransaction = null
        measure(label) { signed = accepts(producer, built.tx); signed }
        val nextState = state.advance(signed, scripts, built.updatedEntries, built.directionsAfter).get
        val nextFund  = signed.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == contractOf(producer)).toVector
        (signed, nextState, nextFund)
      }

      println("[MEASURE] === 4-hop chain lifecycle across totalN = 5, 20, 40 ===")
      Seq(5, 20, 40).foreach { totalN =>
        val extras = (0 until (totalN - 5)).map(offEntry).toVector
        val st0    = mkState(baseVenues, extras)
        val prod0  = Vector(inputAt(UTXO(contractOf(producer), 20L * erg), bctx, 4, hexTxId(910 + totalN)))
        val ch0    = LD2Chains.parse(inputAt(
          LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, hexTxId(950 + totalN)), scripts).get

        val (s0, st1, p1) = runHop(s"4-hop hop0 (ERG->LIT) N=$totalN", st0,
          LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(ch0), prod0)
        val ch1 = LD2Chains.parse(s0.getOutputsToSpend.asScala.map(InputUTXO(_)).find(_.contract == scripts.chainOrder).get, scripts).get
        val (s1, st2, p2) = runHop(s"4-hop hop1 (LIT->A) N=$totalN", st1,
          LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(ch1), p1)
        val ch2 = LD2Chains.parse(s1.getOutputsToSpend.asScala.map(InputUTXO(_)).find(_.contract == scripts.chainOrder).get, scripts).get
        val (s2, st3, p3) = runHop(s"4-hop hop2 (A->B) N=$totalN", st2,
          LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(tokenB)), Seq(ch2), p2)
        val ch3 = LD2Chains.parse(s2.getOutputsToSpend.asScala.map(InputUTXO(_)).find(_.contract == scripts.chainOrder).get, scripts).get

        // Last hop delivering all 3 earlier V2 pools directly via off-pair deposit-only legs:
        runHop(s"4-hop hop3 (B->C, 3 off-pair deposit legs) N=$totalN", st3,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenC)), Seq(ch3), p3)

        // Last hop creating LD2_ChainSurplus instead, then releasing that surplus in an ERG/LIT batch:
        val (sSurp, st4, p4) = runHop(s"4-hop hop3 (B->C, create surplus box) N=$totalN", st3,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenC)), Seq(ch3), p3,
          deliverPoolIds = Some(Set.empty))
        val surpBox = LD2Chains.parseSurplus(
          sSurp.getOutputsToSpend.asScala.map(InputUTXO(_)).find(_.contract == scripts.chainSurplus).get, scripts).get
        runHop(s"4-hop surplus release (3 pools + tokenC auc) N=$totalN", st4,
          LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq.empty, p4, surpluses = Seq(surpBox))
      }

      println("[MEASURE] === Multi-chain last-hop scaling (K=1..4 4-hop chains finishing in one batch, N=20) ===")
      val extras15 = (0 until 15).map(offEntry).toVector
      Seq(1, 2, 3, 4).foreach { k =>
        val st0   = mkState(baseVenues, extras15)
        val prod0 = Vector(inputAt(UTXO(contractOf(producer), 20L * erg), bctx, 4, hexTxId(1000 + k)))
        val chs0  = (0 until k).map { i =>
          LD2Chains.parse(inputAt(
            LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
            bctx, 3 + i, hexTxId(1100 + k * 10 + i)), scripts).get
        }
        val (s0, st1, p1) = runHop(s"Multi K=$k 4-hop hop0 N=20", st0,
          LD2SettlementBuilder.canonicalPair(None, Some(litId)), chs0, prod0)
        val chs1 = s0.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == scripts.chainOrder).map(LD2Chains.parse(_, scripts).get).toVector
        val (s1, st2, p2) = runHop(s"Multi K=$k 4-hop hop1 N=20", st1,
          LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), chs1, p1)
        val chs2 = s1.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == scripts.chainOrder).map(LD2Chains.parse(_, scripts).get).toVector
        val (s2, st3, p3) = runHop(s"Multi K=$k 4-hop hop2 N=20", st2,
          LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(tokenB)), chs2, p2)
        val chs3 = s2.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == scripts.chainOrder).map(LD2Chains.parse(_, scripts).get).toVector
        runHop(s"Multi K=$k 4-hop hop3 (direct 3 deposit legs) N=20", st3,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenC)), chs3, p3)
        runHop(s"Multi K=$k 4-hop hop3 (create $k surplus boxes) N=20", st3,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenC)), chs3, p3,
          deliverPoolIds = Some(Set.empty))
      }
    }
  }
}
