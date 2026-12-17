package contracts.specs.lithosdex

import lithosdex.v2.LD2Scripts.OpSettle
import lithosdex.v2.LD2Settlement.{Entry, ErgId, HopPool, HopRecord, Params}
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.v2._
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._

/**
 * Contract and builder specs for chained orders (`LD2_ChainOrder`), surplus release boxes
 * (`LD2_ChainSurplus`), and their checks in `LD2_SettlementLogic`, `LD2Settlement`, `LD2Chains`,
 * and `LD2SettlementBuilder.buildBatch`:
 *  - 2-, 3-, and 4-hop chains end-to-end (ERG-in, ERG-out, token/token, ERG-only and LIT fee tiers,
 *    legacy-hop fee scaling, CoW crossing, no direct venue, and midpoint fallback)
 *  - Deposit-only V2 legs off the batch's pair and off-pair surplus token auctions
 *  - Surplus box creation, partial release with successor, rollup-last enforcement, and 720-block timeout
 *  - Mid-route cancel (including malformed chain boxes) and expiry, and the exit fee past hop 0
 *  - The exploit table's rows and the over-hold row, each with a control
 *  - The routing fee: its rate and LP part across the V2 share, its independence from direct venues,
 *    what a thin V2 pool can draw from it, and forged records
 */
class LD2ChainSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg    = Parameters.OneErg
  private val params = Params()
  private val tokenB = ErgoId.create("59" * 32)
  private val tokenC = ErgoId.create("5a" * 32)

  private val legacyDirectNft = ErgoId.create("81" * 32)
  private val legacyHopNft1   = ErgoId.create("82" * 32)
  private val legacyHopNft2   = ErgoId.create("83" * 32)
  private val legacyLpToken   = ErgoId.create("89" * 32)

  private def idWith(prefix: Int): ErgoId = ErgoId.create(f"d0$prefix%02x" + "00" * 30)

  private def legacyN2tContract(ctx: BlockchainContext): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])

  private def legacyT2tContract(ctx: BlockchainContext): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 3) }", Seq.empty[Mutator])

  private def venueTypes(ctx: BlockchainContext): Vector[Array[Byte]] =
    v2(ctx).poolTypes ++ Vector(legacyN2tContract(ctx).hashedPropBytes, legacyT2tContract(ctx).hashedPropBytes)

  private def guardBlock(ctx: BlockchainContext, height: Int, lender: ErgoProver, producer: ErgoProver): LD2SettlementBuilder.GuardData = {
    val gate = v2(ctx).protocol.gate
    val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4404L)))
    LD2SettlementBuilder.GuardData(
      emission = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32),
      beacon   = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5, "74" * 32),
      config   = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
        Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32),
      holding  = inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0, "74" * 32)
    )
  }

  private def makeFrVenue(ctx: BlockchainContext, pair: Pair, rx: Long, ry: Long,
                          seed: Int, feePolicy: Array[Long] = HubPolicy): LD2SettlementBuilder.V2Venue = {
    val fr = FullRange(pair, Reserves(rx, ry, 0, 0), policy = feePolicy,
      nft = idWith(seed), vault = idWith(seed + 1), provision = idWith(seed + 2))
    val in = inputAt(fr.box(ctx), ctx, 1, f"$seed%02x" * 32)
    LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(in, v2(ctx)).get)
  }

  private def makeLegacyN2t(ctx: BlockchainContext, token: ErgoId, ergRes: Long, tokRes: Long,
                            nft: ErgoId, feeInt: Int = 970, txTag: String = "91"): LD2SettlementBuilder.LegacyVenue = {
    val box = UTXO(legacyN2tContract(ctx), ergRes,
      Seq(Token(nft, 1L), Token(legacyLpToken, 1000L), Token(token, tokRes)), Seq(ErgoValue.of(feeInt)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, txTag * 32), LD2Settlement.KindErgoDexN2T).get
  }

  private def makeLegacyT2t(ctx: BlockchainContext, tokA: ErgoId, tokB: ErgoId, resA: Long, resB: Long,
                            nft: ErgoId, feeInt: Int = 997, txTag: String = "92"): LD2SettlementBuilder.LegacyVenue = {
    val box = UTXO(legacyT2tContract(ctx), Parameters.MinFee,
      Seq(Token(nft, 1L), Token(legacyLpToken, 1000L), Token(tokA, resA), Token(tokB, resB)), Seq(ErgoValue.of(feeInt)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, txTag * 32), LD2Settlement.KindErgoDexT2T).get
  }

  private def initialState(ctx: BlockchainContext, height: Int, venues: Vector[LD2SettlementBuilder.Venue],
                           p: Params = params, dirs: Vector[Array[Byte]] = Vector.empty): LD2SettlementBuilder.ChainState = {
    val scripts = v2(ctx)
    val sorted  = venues.sortBy(_.idHex)
    val entries = sorted.map(_.entry)
    val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
      longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
      bytes(scripts.settlementOpHashes),
      ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries, dirs))),
      bytes(Array.fill[Byte](32)(0))
    )), ctx, 0, "70" * 32)
    LD2SettlementBuilder.ChainState(
      LD2SettlementBuilder.Singleton.parse(singBox, scripts).get,
      entries,
      sorted.map(v => v.idHex -> v).toMap,
      dirs
    )
  }

  private def findOutput(signed: SignedTransaction, pred: InputUTXO => Boolean): Option[InputUTXO] =
    signed.getOutputsToSpend.asScala.map(InputUTXO(_)).find(pred)

  /** [[rejectsAtSigning]], naming the negative in its failure, so a mutation run can tell which one was accepted. */
  private def refused(tag: String, prover: ErgoProver, tx: => UnsignedTransaction): Throwable =
    withClue(s"$tag: ")(rejectsAtSigning(prover, tx))

  private def allOutputs(signed: SignedTransaction): Vector[InputUTXO] =
    signed.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector

  private def producerChange(signed: SignedTransaction, producer: ErgoProver): Vector[InputUTXO] =
    allOutputs(signed).filter(_.contract == contractOf(producer))

  /** Raw `token` the trader's chain payout holds. */
  private def boughtBy(signed: SignedTransaction, trader: ErgoProver, token: ErgoId): Long =
    allOutputs(signed).filter(o => o.contract == contractOf(trader) && o.registers.nonEmpty)
      .flatMap(_.tokens).filter(_.id == token).map(_.amount).sum

  /** Raw `token` a transaction puts up in the rollup's fee auctions. */
  private def auctioned(signed: SignedTransaction, scripts: LD2Scripts.Compiled, token: ErgoId): Long =
    allOutputs(signed).filter(_.contract == scripts.feeAuction).flatMap(_.tokens).filter(_.id == token).map(_.amount).sum

  /** How `plan` settles `chain`'s route, from the batch's own last-hop record. */
  private def settlementOf(state: LD2SettlementBuilder.ChainState, chain: LD2Chains.Chain,
                           plan: LD2Settlement.Batch): LD2Settlement.RouteSettlement = {
    val cOwed = plan.owedFor(BigInt(chain.amountIn), chain.sellsCanonicalX).toLong
    LD2Settlement.settleRoute(state.singleton.params, state.entries, chain.chain.pathCanonBytes, chain.records,
      plan.hopRecord(chain.amountIn, chain.sellsCanonicalX, cOwed, holdback = 0L))
  }

  /** Build a candidate child context at arbitrary height `h` (for timeout and expiry boundary tests). */
  private def childAt(parent: BlockchainContext, h: Int, lender: ErgoProver,
                      attachPreHeader: Boolean = false): LD2CandidateContext.Child = {
    val base = LD2CandidateContext.child(parent, parent.getHeight + 1, lender.getAddress.getPublicKeyGE)
    val ph = base.context.createPreHeader()
      .parentId(base.preHeader.getParentId)
      .height(h)
      .minerPk(lender.getAddress.getPublicKeyGE)
      .build()
    val impl = base.context.asInstanceOf[org.ergoplatform.appkit.impl.BlockchainContextImpl]
    val wrapped = new org.ergoplatform.appkit.impl.BlockchainContextImpl(impl.getDataSource, parent.getNetworkType) {
      override def getHeight: Int = h
      override def newTxBuilder(): UnsignedTransactionBuilder =
        if (attachPreHeader) super.newTxBuilder().preHeader(ph) else super.newTxBuilder()
    }
    LD2CandidateContext.Child(wrapped, ph)
  }

  /** Run a batch via buildBatch, sign it, and return (signed, built, nextState, nextFunding). */
  private def runBatch(child: LD2CandidateContext.Child,
                       scripts: LD2Scripts.Compiled,
                       state: LD2SettlementBuilder.ChainState,
                       guard: LD2SettlementBuilder.GuardData,
                       pair: (Array[Byte], Array[Byte]),
                       orders: Seq[LD2Orders.Fill],
                       funding: Seq[InputUTXO],
                       producer: ErgoProver,
                       height: Int,
                       surpluses: Seq[LD2Chains.Surplus] = Seq.empty,
                       holdbackOf: Option[(LD2Chains.Chain, Long, HopRecord) => Long] = None,
                       deliverPoolIds: Option[Set[String]] = None)
  : (SignedTransaction, LD2SettlementBuilder.BuiltBatch, LD2SettlementBuilder.ChainState, Vector[InputUTXO]) = {
    val built = LD2SettlementBuilder.buildBatch(
      ctx = child.context,
      scripts = scripts,
      state = state,
      guardData = guard,
      pair = pair,
      orders = orders,
      producerFunding = funding,
      producerChange = producer.getAddress,
      height = height,
      preHeader = Some(child.preHeader),
      surpluses = surpluses,
      holdbackOf = holdbackOf,
      deliverPoolIds = deliverPoolIds
    ).get
    val signed = accepts(producer, built.tx)
    val nextState = state.advance(signed, scripts, built.updatedEntries, built.directionsAfter).get
    val nextFunding = producerChange(signed, producer)
    (signed, built, nextState, nextFunding)
  }

  /**
   * The inputs of `tx` with their context variables. `UnsignedTransaction.getInputs` rebuilds each
   * input without its extension, so a transaction rebuilt from it fails on the first `getVar.get`
   * whatever else it changes.
   */
  private def inputsWithVars(tx: UnsignedTransaction): Vector[InputUTXO] =
    tx.asInstanceOf[org.ergoplatform.appkit.impl.UnsignedTransactionImpl].getBoxesToSpend.asScala.toVector.map { spent =>
      val vars = spent.extension.values.toSeq.sortBy(_._1).map { case (id, value) =>
        ContextVar.of(id, ErgoValue.fromHex(org.bouncycastle.util.encoders.Hex.toHexString(
          sigma.serialization.ValueSerializer.serialize(value))))
      }
      InputUTXO(new org.ergoplatform.appkit.impl.InputBoxImpl(spent.box), vars)
    }

  /**
   * Build a raw settlement transaction directly from a known-good [[LD2SettlementBuilder.BuiltBatch]]
   * with optional mutations to specific inputs, outputs, or singleton context vars so contract
   * rejections can be asserted with `rejectsAtSigning`.
   */
  private def resignWith(child: LD2CandidateContext.Child,
                         baseTx: UnsignedTransaction,
                         producer: ErgoProver,
                         mapInputs: Seq[InputUTXO] => Seq[InputUTXO] = identity,
                         mapOutputs: Seq[UTXO] => Seq[UTXO] = identity,
                         extraFunding: Seq[InputUTXO] = Seq.empty): UnsignedTransaction = {
    val ins  = mapInputs(inputsWithVars(baseTx)) ++ extraFunding
    val data = baseTx.getDataInputs.asScala.map(InputUTXO(_)).toVector
    // Drop the change output at the end only when extraFunding is added; otherwise keep exact protocol outputs
    // and let TxBuilder rebalance ERG through producer change.
    // Keep each output's creation height: the settlement hashes a leg's successor box, height included.
    val rawOuts = baseTx.getOutputs.asScala.map(b =>
      InputUTXO(b.convertToInputWith("00" * 32, 0)).toUTXO.setCreationHeight(b.getCreationHeight)).toVector
    val protoOuts =
      if (rawOuts.lastOption.exists(_.contract == contractOf(producer))) rawOuts.init
      else rawOuts
    val outs = mapOutputs(protoOuts)
    TxBuilder(child.context)
      .setInputs(ins: _*)
      .setDataInputs(data: _*)
      .setOutputs(outs: _*)
      .setPreHeader(child.preHeader)
      .buildTx(0L, producer.getAddress)
  }

  // ── 1. End-to-end 2-, 3-, and 4-hop chains through buildBatch ─────────────────────────────────

  property("2-hop chain settles end-to-end through buildBatch with off-pair deposit leg and whole-route split") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Route: ERG -> LIT (deep V2 hub, 0.45%) -> tokenA (deep V2 LIT/A, 0.45%) beats shallow direct ErgoDEX ERG/A.
      val vHub  = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x10)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x14)
      val vDir  = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "91")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "a0" * 32))

      val amountIn = 20L * erg
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, amountIn), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val freshBox = LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms)
      val chain0   = LD2Chains.parse(inputAt(freshBox, bctx, 3, "c0" * 32), scripts).get
      assert(!chain0.lastHop && chain0.hop == 0 && chain0.origin.sameElements(chain0.input.id.getBytes))

      // Hop 0: ERG -> LIT. No execution fee paid, no LD2_BuyLit created, continuation created with positive holdback.
      val pair0 = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val (signed0, _, state1, prod1) = runBatch(child, scripts, state0, guard, pair0, Seq(chain0), prod0, producer, height)
      assert(allOutputs(signed0).forall(_.contract != scripts.buyLit), "hop 0 must not create LD2_BuyLit")
      assert(allOutputs(signed0).forall(_.contract != scripts.rollupFeeBox), "hop 0 pays no execution fee")
      val contBox = findOutput(signed0, _.contract == scripts.chainOrder).get
      val chain1  = LD2Chains.parse(contBox, scripts).get
      assert(chain1.lastHop && chain1.hop == 1 && chain1.origin.sameElements(chain0.origin))
      assert(chain1.records.size == 1 && chain1.records.head.holdback > 0L, "default estimator should hold back for hop 0's V2 hub")
      assert(chain1.reserveErg == chain0.reserveErg)

      // Hop 1 (last hop): LIT -> tokenA. Delivers hop 0's V2 hub due via deposit-only off-pair leg in the same tx!
      val pair1 = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA))
      val hubPendingBefore = state1.venuesById(vHub.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1)
      val (signed1, _, state2, _) = runBatch(child, scripts, state1, guard, pair1, Seq(chain1), prod1, producer, height)
      val outs1 = allOutputs(signed1)
      assert(outs1.forall(_.contract != scripts.chainSurplus), "live earlier hub should be paid directly without a surplus box")
      val hubPendingAfter = state2.venuesById(vHub.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1)
      assert(hubPendingAfter > hubPendingBefore, "earlier V2 hub should receive its LP share as an off-pair deposit leg")
      // 0 legacy hops => 1 fee tier => 1 LD2_BuyLit output and 1 tier rollup ERG.
      val buyLits1 = outs1.filter(_.contract == scripts.buyLit)
      assert(buyLits1.size == 1 && buyLits1.head.value == params.buyLitErg)
      val payout = outs1.find(o => o.contract == contractOf(trader) && o.registers.nonEmpty &&
        o.parseCollReg[Byte](0).sameElements(chain0.origin)).get
      val boughtA = payout.tokens.find(_.id == tokenA).map(_.amount).getOrElse(0L)
      assert(boughtA >= terms.minOut)
      // Unused 1 fee tier (2 funded - 1 used) + unused 0.001 surplus ERG returned in payout!
      assert(payout.value == terms.requiredReserveErg() - params.minLithosFeeErg)
    }
  }

  /** `in` run under settlement op `subOp` with `code`'s value bytes in CTX(64). */
  private def underOp(in: InputUTXO, subOp: Byte, code: Contract): InputUTXO =
    in.setCtxVars(in.ctxVars.filterNot(v => v.getId == 63.toByte || v.getId == 64.toByte): _*)
      .withCtxVar(63.toByte, ErgoValue.of(subOp))
      .withCtxVar(64.toByte, bytes(code.valueBytes))

  property("Cross-op: the plain op refuses chain hops and their off-pair deposit legs, and an op runs only at its own slot") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub  = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x10)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x14)
      val vDir  = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "91")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "a0" * 32))
      val amountIn = 20L * erg
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, amountIn), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val freshBox = LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms)
      val chain0   = LD2Chains.parse(inputAt(freshBox, bctx, 3, "c0" * 32), scripts).get

      def asOp(tx: UnsignedTransaction, subOp: Byte, code: Contract): UnsignedTransaction =
        resignWith(child, tx, producer, mapInputs = _.map { in =>
          if (in.contract == scripts.settlement) underOp(in, subOp, code) else in
        })

      // Hop 0: a chain input alone.
      val pair0 = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val (signed0, built0, state1, prod1) = runBatch(child, scripts, state0, guard, pair0, Seq(chain0), prod0, producer, height)
      accepts(producer, asOp(built0.tx, LD2Scripts.SubOpChain, scripts.settlementChain))
      refused("chain hop under the plain op", producer, asOp(built0.tx, LD2Scripts.SubOpPlain, scripts.settlementPlain))
      refused("chain op named as the plain op", producer, asOp(built0.tx, LD2Scripts.SubOpPlain, scripts.settlementChain))
      refused("plain op named as the chain op", producer, asOp(built0.tx, LD2Scripts.SubOpChain, scripts.settlementPlain))
      refused("chain hop under the initialization op", producer, asOp(built0.tx, LD2Scripts.SubOpInit, scripts.settlementInit))

      // Hop 1: the last hop, paying hop 0's hub through a deposit-only leg on ERG/LIT.
      val chain1 = LD2Chains.parse(findOutput(signed0, _.contract == scripts.chainOrder).get, scripts).get
      val pair1  = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA))
      val built1 = LD2SettlementBuilder.buildBatch(child.context, scripts, state1, guard, pair1, Seq(chain1), prod1,
        producer.getAddress, height, preHeader = Some(child.preHeader)).get
      accepts(producer, built1.tx)
      refused("last hop with an off-pair deposit leg under the plain op", producer,
        asOp(built1.tx, LD2Scripts.SubOpPlain, scripts.settlementPlain))
    }
  }

  property("3-hop chain with two legacy hops charges 2 fee tiers and returns unused LIT fee tiers") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Path: tokenB -> tokenA (legacy T2T) -> LIT (V2) -> ERG (legacy N2T + V2 hub).
      // Buying ERG at the last hop, paying LIT execution fee tier!
      val vHub   = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x20)
      val vLitA  = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x24)
      val vLegBA = makeLegacyT2t(bctx, tokenA, tokenB, 2000L * erg, 2000L * erg, legacyHopNft1, feeInt = 997, txTag = "93")
      val vLegEL = makeLegacyN2t(bctx, litId, 300L * erg, 600L * erg, legacyHopNft2, feeInt = 997, txTag = "94")
      val vDirEB = makeLegacyN2t(bctx, tokenB, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "95")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vLegBA, vLegEL, vDirEB))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 5, "a1" * 32))

      val litFeePerTier = LD2Settlement.litFeeQuote(params, state0.entries, litId.getBytes, 400L).get
      val amountIn = 20L * erg
      val terms = LD2Chains.Terms(
        path = Vector(
          LD2Chains.Step(Some(tokenB), amountIn),
          LD2Chains.Step(Some(tokenA), 15L * erg),
          LD2Chains.Step(Some(litId), 25L * erg),
          LD2Chains.Step(None, 12L * erg)
        ),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLitTierErg,
        lithosExecFeeLit = litFeePerTier,
        expiryHeight = height + 100,
        venues = Vector(legacyHopNft1, vLitA.pool.id, vHub.pool.id, legacyHopNft2, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c1" * 32), scripts).get
      assert(chain0.input.tokens.find(_.id == litId).map(_.amount).contains(3L * litFeePerTier))

      // Hop 0: tokenB -> tokenA (legacy T2T => legacy=true, 0 V2 pools => holdback=0).
      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenA)), Seq(chain0), prod0, producer, height)
      val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
      assert(chain1.records.head.legacy && chain1.records.head.holdback == 0L)

      // Hop 1: tokenA -> LIT (V2 LIT/A => legacy=false, V2 pool => positive holdback in LIT).
      val (s1, _, st2, p2) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(litId)), Seq(chain1), p1, producer, height)
      val chain2 = LD2Chains.parse(findOutput(s1, _.contract == scripts.chainOrder).get, scripts).get
      assert(chain2.lastHop && !chain2.records(1).legacy && chain2.records(1).holdback > 0L)

      // Hop 2 (last): LIT -> ERG (routes across V2 hub + legacy ERG/LIT => legacy=true -> 2 legacy hops => 2 tiers!).
      val (s2, _, _, p3) = runBatch(child, scripts, st2, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), None), Seq(chain2), p2, producer, height)
      val outs2 = allOutputs(s2)
      assert(outs2.forall(_.contract != scripts.buyLit), "LIT-tier chain creates no LD2_BuyLit box")
      val payout = outs2.find(o => o.contract == contractOf(trader) && o.registers.nonEmpty &&
        o.parseCollReg[Byte](0).sameElements(chain0.origin)).get
      // 3 hops funded, 2 legacy hops charged => 1 unused LIT fee tier returned in payout, 2 tiers go to producer!
      val returnedLit = payout.tokens.find(_.id == litId).map(_.amount).getOrElse(0L)
      assert(returnedLit >= litFeePerTier, s"expected at least 1 unused LIT fee tier returned, got $returnedLit")
      val producerLit = p3.flatMap(_.tokens).filter(_.id == litId).map(_.amount).sum
      assert(producerLit == 2L * litFeePerTier, s"producer should receive exactly 2 LIT fee tiers, got $producerLit")
      assert(payout.value >= terms.minOut + (terms.requiredReserveErg() - 2L * params.minLitTierErg))
    }
  }

  property("4-hop chain settles end-to-end across 4 batches with deposit-only off-pair legs") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // 4 hops: ERG -> LIT -> tokenA -> tokenB -> tokenC, beating a shallow direct ErgoDEX ERG/tokenC pool.
      val v0 = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x30)
      val v1 = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x34)
      val v2p = makeFrVenue(bctx, Pair(Some(tokenA), tokenB), 2000L * erg, 2000L * erg, 0x38)
      val v3p = makeFrVenue(bctx, Pair(Some(tokenB), tokenC), 2000L * erg, 2000L * erg, 0x3c)
      val vDir = makeLegacyN2t(bctx, tokenC, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "96")
      val state0 = initialState(bctx, height, Vector(v0, v1, v2p, v3p, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 6, "a2" * 32))

      val amountIn = 15L * erg
      val terms = LD2Chains.Terms(
        path = Vector(
          LD2Chains.Step(None, amountIn),
          LD2Chains.Step(Some(litId), 20L * erg),
          LD2Chains.Step(Some(tokenA), 10L * erg),
          LD2Chains.Step(Some(tokenB), 10L * erg),
          LD2Chains.Step(Some(tokenC), 10L * erg)
        ),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(v0.pool.id, v1.pool.id, v2p.pool.id, v3p.pool.id, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c2" * 32), scripts).get

      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get

      val (s1, _, st2, p2) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain1), p1, producer, height)
      val chain2 = LD2Chains.parse(findOutput(s1, _.contract == scripts.chainOrder).get, scripts).get

      val (s2, _, st3, p3) = runBatch(child, scripts, st2, guard,
        LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(tokenB)), Seq(chain2), p2, producer, height)
      val chain3 = LD2Chains.parse(findOutput(s2, _.contract == scripts.chainOrder).get, scripts).get
      assert(chain3.lastHop && chain3.records.size == 3)

      val (s3, _, st4, _) = runBatch(child, scripts, st3, guard,
        LD2SettlementBuilder.canonicalPair(Some(tokenB), Some(tokenC)), Seq(chain3), p3, producer, height)
      val payout = allOutputs(s3).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty &&
        o.parseCollReg[Byte](0).sameElements(chain0.origin)).get
      assert(payout.tokens.find(_.id == tokenC).exists(_.amount >= terms.minOut))
      // Every earlier V2 pool (v0, v1, v2p) received its LP due in the final batch via deposit-only off-pair legs!
      Seq(v0, v1, v2p).foreach { v =>
        val before = st3.venuesById(v.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1)
        val after  = st4.venuesById(v.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1)
        assert(after > before, s"earlier pool ${v.idHex} should gain LP dues on hop 3")
      }
    }
  }

  // ── 2. Surplus box lifecycle: creation, partial release + successor, rollup last, timeout ─────

  property("Surplus box: created when earlier pools undelivered, partial release keeps successor, rollup releases last, and 720-block timeout sends remainder to rollup") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // 3-hop chain: ERG -> LIT (v0) -> tokenA (v1) -> tokenB (v2p) vs shallow direct ERG/tokenB.
      val v0   = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x40)
      val v1   = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x44)
      val v2p  = makeFrVenue(bctx, Pair(Some(tokenA), tokenB), 2000L * erg, 2000L * erg, 0x48)
      val vDir = makeLegacyN2t(bctx, tokenB, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "97")
      val state0 = initialState(bctx, height, Vector(v0, v1, v2p, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 6, "a3" * 32))

      val terms = LD2Chains.Terms(
        path = Vector(
          LD2Chains.Step(None, 20L * erg),
          LD2Chains.Step(Some(litId), 30L * erg),
          LD2Chains.Step(Some(tokenA), 15L * erg),
          LD2Chains.Step(Some(tokenB), 15L * erg)
        ),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(v0.pool.id, v1.pool.id, v2p.pool.id, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c3" * 32), scripts).get

      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
      val (s1, _, st2, p2) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain1), p1, producer, height)
      val chain2 = LD2Chains.parse(findOutput(s1, _.contract == scripts.chainOrder).get, scripts).get

      // Last hop with deliverPoolIds = Some(Set.empty): both v0 and v1 go into LD2_ChainSurplus along with rollup's tokenB share!
      val (s2, _, st3, p3) = runBatch(child, scripts, st2, guard,
        LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(tokenB)), Seq(chain2), p2, producer, height,
        deliverPoolIds = Some(Set.empty))
      val surplusBox0 = findOutput(s2, _.contract == scripts.chainSurplus).get
      val surplus0    = LD2Chains.parseSurplus(surplusBox0, scripts).get
      assert(surplus0.shares.map(_.poolId) == Vector(v0.pool.id, v1.pool.id))
      assert(surplus0.rollupAmount > 0L && surplus0.rollupAsset.sameElements(tokenB.getBytes))
      assert(surplus0.origin.sameElements(chain0.origin) && surplus0.lastHopHeight == height)
      // Rollup's tokenB share stayed inside surplusBox0 (not auctioned yet).
      assert(allOutputs(s2).forall(_.contract != scripts.feeAuction))

      // Partial release (deliver only v0): v0 gets paid, successor surplus box keeps v1 AND rollup's tokenB share!
      val (s3, built3, st4, p4) = runBatch(child, scripts, st3, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq.empty, p3, producer, height,
        surpluses = Seq(surplus0), deliverPoolIds = Some(Set(v0.idHex)))
      val surplusBox1 = findOutput(s3, _.contract == scripts.chainSurplus).get
      val surplus1    = LD2Chains.parseSurplus(surplusBox1, scripts).get
      assert(surplus1.shares.map(_.poolId) == Vector(v1.pool.id))
      assert(surplus1.rollupAmount == surplus0.rollupAmount)
      assert(allOutputs(s3).forall(_.contract != scripts.feeAuction), "rollup share must wait until last pool releases")

      // Exploit 9 control: trying to omit the successor (claiming rollup share early before v1 is paid) fails at signing!
      val earlyClaim = resignWith(child, built3.tx, producer,
        mapOutputs = outs => outs.filterNot(_.contract == scripts.chainSurplus) :+
          LD2FeeAuctions.output(scripts, Token(tokenB, surplus0.rollupAmount),
            LD2Settlement.auctionTerms(st3.entriesOnPair(ErgId, litId.getBytes), st3.entries, ErgId, litId.getBytes,
              tokenB.getBytes, litId.getBytes, surplus0.rollupAmount, height), Parameters.MinFee).setCreationHeight(height))
      refused("Exploit 9: rollup share claimed before the last pool", producer, earlyClaim)

      // Cross-op: the same release under the plain op, which would let the surplus box go unchecked.
      refused("surplus release under the plain op", producer, resignWith(child, built3.tx, producer,
        mapInputs = _.map(in => if (in.contract == scripts.settlement) underOp(in, LD2Scripts.SubOpPlain, scripts.settlementPlain) else in)))

      // Final release (deliver v1 on ERG/LIT batch — off-pair deposit leg for v1 AND off-pair tokenB auction quoted via ERG/tokenB!).
      val (s4, _, st5, _) = runBatch(child, scripts, st4, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq.empty, p4, producer, height,
        surpluses = Seq(surplus1))
      assert(allOutputs(s4).forall(_.contract != scripts.chainSurplus), "no surplus successor once all pools released")
      val auction = findOutput(s4, _.contract == scripts.feeAuction).get
      val parsedAuction = LD2FeeAuctions.parse(auction, scripts).get
      assert(parsedAuction.token == Token(tokenB, surplus1.rollupAmount))
      // Off-pair tokenB has a listed ERG/tokenB venue (vDir), so its auction uses the fast 15-block schedule!
      assert(parsedAuction.terms(2) == LD2Settlement.FastHalvingBlocks)
      assert(st5.venuesById(v1.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1) >
        st4.venuesById(v1.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1))

      // Timeout test (Exploit 9): at height + 719 v1 cannot be dropped to rollup; at height + 720 v1's share + rollup share both go to rollup!
      val beforeTimeout = height + LD2Settlement.SurplusTimeoutBlocks - 1
      val childBefore   = childAt(ctx, beforeTimeout, lender)
      val guardBefore   = guardBlock(childBefore.context, beforeTimeout, lender, producer)
      val stBefore      = initialState(childBefore.context, beforeTimeout, Vector(v0, vDir)) // v1 NOT listed
      val prodBefore    = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), childBefore.context, 6, "a4" * 32))
      val (sKeep, builtKeep, _, _) = runBatch(childBefore, scripts, stBefore, guardBefore,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq.empty, prodBefore, producer, beforeTimeout,
        surpluses = Seq(surplus1), deliverPoolIds = Some(Set.empty))
      assert(findOutput(sKeep, _.contract == scripts.chainSurplus).isDefined, "before 720 blocks undelivered pool must stay in successor")
      // Attempting to drop the successor 1 block before timeout fails at signing.
      refused("Exploit 9: successor dropped before the timeout", producer, resignWith(childBefore, builtKeep.tx, producer,
        mapOutputs = outs => outs.filterNot(_.contract == scripts.chainSurplus)))

      val atTimeout   = height + LD2Settlement.SurplusTimeoutBlocks
      val childAfter  = childAt(ctx, atTimeout, lender)
      val guardAfter  = guardBlock(childAfter.context, atTimeout, lender, producer)
      val stAfter     = initialState(childAfter.context, atTimeout, Vector(v0, vDir))
      val prodAfter   = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), childAfter.context, 6, "a5" * 32))
      val (sTimeout, _, _, _) = runBatch(childAfter, scripts, stAfter, guardAfter,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq.empty, prodAfter, producer, atTimeout,
        surpluses = Seq(surplus1), deliverPoolIds = Some(Set.empty))
      assert(allOutputs(sTimeout).forall(_.contract != scripts.chainSurplus), "at timeout surplus box closes completely")
      val timeoutAuctions = allOutputs(sTimeout).filter(_.contract == scripts.feeAuction).map(LD2FeeAuctions.parse(_, scripts).get)
      assert(timeoutAuctions.exists(_.token == Token(tokenA, surplus1.shares.head.amount)))
      assert(timeoutAuctions.exists(_.token == Token(tokenB, surplus1.rollupAmount)))
    }
  }

  // ── 3. Exploit table rows (all 9 companion rows + handoff 14 over-hold row), each with control ─

  property("Exploit 1 & 2: holdbacks stay in continuation until last hop, and hop 0 pays its own split as an advance") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Two V2 pools on ERG/LIT so hop 0 splits and generates positive per-hop lpRouted & rollRouted advances!
      val vHub1 = makeFrVenue(bctx, ErgLit, 1000L * erg, 2000L * erg, 0x50)
      // The second is small, so the split saves less than the hub's share of the routing fee and a holdback remains.
      val vHub2 = makeFrVenue(bctx, ErgLit, 100L * erg, 200L * erg, 0x54)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x58)
      val vDir  = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "98")
      val state0 = initialState(bctx, height, Vector(vHub1, vHub2, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 5, "a6" * 32))

      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 30L * erg), LD2Chains.Step(Some(litId), 40L * erg), LD2Chains.Step(Some(tokenA), 20L * erg)),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(vHub1.pool.id, vHub2.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c4" * 32), scripts).get

      // Control: hop 0 pays its own split (lpRouted > 0, rollRouted > 0) and retains holdback inside continuation.
      val (signed0, built0, _, _) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      assert(built0.plan.lpRouted > 0 && built0.plan.rollRouted > 0, "hop 0 split must earn per-hop advances")
      val cont = LD2Chains.parse(findOutput(signed0, _.contract == scripts.chainOrder).get, scripts).get
      assert(cont.records.head.rollupAdvance > 0L && cont.records.head.lpAdvanceSum > 0 && cont.records.head.holdback > 0L)

      // Exploit 1: trying to divert 1 unit of holdback out of the continuation fails at signing (LD2_ChainOrder reserveOf).
      refused("Exploit 1: a holdback unit diverted", producer, resignWith(child, built0.tx, producer, mapOutputs = outs => outs.map { o =>
        if (o.contract == scripts.chainOrder)
          o.copy(tokens = o.tokens.map(t => if (t.id == litId) t.copy(amount = t.amount - 1L) else t))
        else o
      }))

      // Exploit 2: omitting hop 0's rollup fee auction (skipping hop 0's split before cancel) fails at signing.
      refused("Exploit 2: hop 0 rollup auction omitted", producer, resignWith(child, built0.tx, producer, mapOutputs = outs =>
        outs.filterNot(_.contract == scripts.feeAuction)))

      // Control: mid-route cancel after hop 0 works, while hop 0's split was already paid.
      val traderFund = inputAt(UTXO(contractOf(trader), erg), ctx, 7, "c5" * 32)
      accepts(trader, LD2Chains.cancel(ctx, scripts, cont.input, contractOf(trader), Seq(traderFund), trader.getAddress))
    }
  }

  property("Exploit 3 & 4: under-holding sends gap to rollup; over-holding leaves the routing fee whole and returns excess (> 1 unit) in kind, 1-unit dust to largest pool") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub  = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x60)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x64)
      val vDir  = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "99")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "a7" * 32))

      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 20L * erg), LD2Chains.Step(Some(tokenA), 10L * erg)),
        maxDropBps = 500L,
        lithosExecFeeErg = params.minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c6" * 32), scripts).get

      // Exploit 3: holdback = 0 on hop 0 -> gap goes to rollup in final asset (tokenA).
      val (sZero0, _, stZero1, pZero1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => 0L))
      val chainZero1 = LD2Chains.parse(findOutput(sZero0, _.contract == scripts.chainOrder).get, scripts).get
      val (sZero1, builtZero1, _, _) = runBatch(child, scripts, stZero1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chainZero1), pZero1, producer, height)
      val zeroAuction = LD2FeeAuctions.parse(findOutput(sZero1, _.contract == scripts.feeAuction).get, scripts).get
      assert(zeroAuction.token.id == tokenA && zeroAuction.token.amount > 0L)
      // Reducing the rollup's tokenA auction by 1 unit (refusing to pay the holdback gap) fails at signing!
      refused("Exploit 3: holdback gap auction one unit short", producer, resignWith(child, builtZero1.tx, producer, mapOutputs = outs => outs.map { o =>
        if (o.contract == scripts.feeAuction) {
          val reduced = zeroAuction.token.amount - 1L
          LD2FeeAuctions.output(scripts, Token(tokenA, reduced),
            LD2Settlement.auctionTerms(stZero1.entriesOnPair(litId.getBytes, tokenA.getBytes), stZero1.entries,
              litId.getBytes, tokenA.getBytes, tokenA.getBytes, litId.getBytes, reduced, height), o.value).setCreationHeight(height)
        } else o
      }))

      // Exploit 4: over-hold by 5 LIT on hop 0 -> the holdback still counts toward the routing fee, and excess returns
      // in kind (LIT) in the final payout!
      val (sOver0, _, stOver1, pOver1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => 5L * erg))
      val chainOver1 = LD2Chains.parse(findOutput(sOver0, _.contract == scripts.chainOrder).get, scripts).get
      val (sOver1, builtOver1, _, _) = runBatch(child, scripts, stOver1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chainOver1), pOver1, producer, height)
      val overPayout = allOutputs(sOver1).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty).get
      val excessLit  = overPayout.tokens.find(_.id == litId).map(_.amount).getOrElse(0L)
      assert(excessLit > 4L * erg, s"excess holdback should return to trader in kind (LIT), got $excessLit")
      // Keeping 1 unit of excess LIT instead of returning it to the trader fails at signing!
      refused("Exploit 4: one unit of excess kept", producer, resignWith(child, builtOver1.tx, producer, mapOutputs = outs => outs.map { o =>
        if (o.contract == contractOf(trader) && o.registers.nonEmpty)
          o.copy(tokens = o.tokens.map(t => if (t.id == litId) t.copy(amount = t.amount - 1L) else t))
        else o
      }))

      // 1-unit excess tolerance: solve exact fixed-point owed at hop 0, then verify:
      //  - holdback = exactOwed + 1 -> 1-unit dust goes to pool, 0 LIT returned to trader;
      //  - holdback = exactOwed + 2 -> 2 LIT returned to trader in kind!
      def owedAtHoldback(hb: Long): Long = {
        val (sx, _, stx, px) = runBatch(child, scripts, state0, guard,
          LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height,
          holdbackOf = Some((_, _, _) => hb))
        val cx = LD2Chains.parse(findOutput(sx, _.contract == scripts.chainOrder).get, scripts).get
        val lastBatch = LD2SettlementBuilder.buildBatch(bctx, scripts, stx, guard,
          LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(cx), px, producer.getAddress, height,
          preHeader = Some(child.preHeader)).get
        val owedAmt = lastBatch.plan.owedFor(BigInt(cx.amountIn), cx.sellsCanonicalX).toLong
        val lastRec = lastBatch.plan.hopRecord(cx.amountIn, cx.sellsCanonicalX, owedAmt, 0L)
        LD2Settlement.settleRoute(params, stx.entries, cx.chain.pathCanonBytes,
          cx.records, lastRec).heldSplits.head.owed.toLong
      }
      var fixedOwed = owedAtHoldback(0L)
      (0 until 4).foreach(_ => fixedOwed = owedAtHoldback(fixedOwed))
      assert(fixedOwed > 0L)
      val exactAtPlus1 = owedAtHoldback(fixedOwed + 1L)
      val hbPlus1 = exactAtPlus1 + 1L
      val (sDust0, _, stDust1, pDust1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => hbPlus1))
      val chainDust1 = LD2Chains.parse(findOutput(sDust0, _.contract == scripts.chainOrder).get, scripts).get
      val (sDust1, _, _, _) = runBatch(child, scripts, stDust1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chainDust1), pDust1, producer, height)
      val dustPayout = allOutputs(sDust1).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty).get
      val dustLit = dustPayout.tokens.find(_.id == litId).map(_.amount).getOrElse(0L)
      assert(dustLit == 0L, s"excess within 1 raw unit must go to the pool, not trader (got $dustLit LIT)")
      val (sTwo0, _, stTwo1, pTwo1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => exactAtPlus1 + 2L))
      val chainTwo1 = LD2Chains.parse(findOutput(sTwo0, _.contract == scripts.chainOrder).get, scripts).get
      val (sTwo1, _, _, _) = runBatch(child, scripts, stTwo1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chainTwo1), pTwo1, producer, height)
      val twoPayout = allOutputs(sTwo1).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty).get
      val twoLit = twoPayout.tokens.find(_.id == litId).map(_.amount).getOrElse(0L)
      assert(twoLit >= 2L, s"excess of 2 raw units must return to trader in kind (got $twoLit LIT)")
    }
  }

  property("Exploit 5, 6, 7 & 10: unlisted named venue, drained and better direct venues, looping path, and tight minOut over-hold") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub  = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x70)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x74)
      val vDir  = makeLegacyN2t(bctx, tokenA, 200L * erg, 200L * erg, legacyDirectNft, feeInt = 995, txTag = "9a")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "a8" * 32))

      // Exploit 5: omitting a venue named in R5 from the listed venue list fails at signing (control: listing it passes).
      val terms5 = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val chain5 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms5), bctx, 3, "c7" * 32), scripts).get
      val stateMissing = initialState(bctx, height, Vector(vHub, vLitA)) // legacyDirectNft omitted!
      // Control passes with all named venues listed:
      val (s5Ok, built5Ok, _, _) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain5), prod0, producer, height)
      assert(findOutput(s5Ok, _.contract == scripts.chainOrder).isDefined)
      // Omitting legacyDirectNft from entries is rejected by buildBatch AND by LD2_SettlementLogic at signing:
      assert(LD2SettlementBuilder.buildBatch(bctx, scripts, stateMissing, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain5), prod0, producer.getAddress, height,
        preHeader = Some(child.preHeader)).isFailure)
      val missingEntries = stateMissing.entries
      val singMissing = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(bctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(missingEntries))),
        bytes(Array.fill[Byte](32)(0))
      )), bctx, 0, "70" * 32)
      val badLegsIdx = missingEntries.indexWhere(_.id.sameElements(vHub.entry.id))
      val missingTx = resignWith(child, built5Ok.tx, producer,
        mapInputs = ins => ins.zipWithIndex.map { case (in, i) =>
          if (i == 0) singMissing
            .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
            .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
            .withCtxVar(4.toByte, ErgoValue.of(2)).withCtxVar(5.toByte, ErgoValue.of(3))
            .withCtxVar(6.toByte, byteColls(missingEntries.map(_.bytes)))
            .withCtxVar(9.toByte, ErgoValue.of(Colls.fromArray(Array((badLegsIdx, (1, 1)))),
              ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType))))
            .withCtxVar(10.toByte, ErgoValue.pairOf(bytes(ErgId), bytes(litId.getBytes)))
            .withCtxVar(63.toByte, ErgoValue.of(LD2Scripts.SubOpChain))
            .withCtxVar(64.toByte, bytes(scripts.settlementChain.valueBytes))
          else in
        },
        mapOutputs = outs => outs.zipWithIndex.map { case (out, i) =>
          if (i == 0) {
            val nextE = missingEntries.updated(badLegsIdx, built5Ok.updatedEntries.find(_.id.sameElements(vHub.entry.id)).get)
            singMissing.toUTXO
              .withRegNum(8, ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(nextE, built5Ok.directionsAfter))))
              .withRegNum(9, bytes(singMissing.id.getBytes)).setCreationHeight(height)
          } else out
        })
      refused("Exploit 5: named venue unlisted", producer, missingTx)

      // Exploit 6: draining the direct venue earlier in the block leaves the route's settlement untouched.
      val terms6 = terms5.copy(
        path = terms5.path.updated(2, LD2Chains.Step(Some(tokenA), 10L * erg)),
        maxDropBps = 200L // tight 2% maxDropBps against previous-block directRef
      )
      val chain6 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms6), bctx, 3, "c8" * 32), scripts).get
      val (s6Hop0, _, st6After0, p6) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain6), prod0, producer, height)
      val chain6Hop1 = LD2Chains.parse(findOutput(s6Hop0, _.contract == scripts.chainOrder).get, scripts).get
      // Control: untouched direct venue, clearing 2% maxDropBps against its previous-block quote.
      val (s6Hop1, _, _, _) = runBatch(child, scripts, st6After0, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain6Hop1), p6, producer, height)
      // Now simulate draining vDir's current reserves (curY cut to 20 A while prevX/prevY stay 200/200):
      val drainedDirEntry = vDir.entry.copy(curX = 1200L * erg, curY = 20L * erg)
      val drainedEntries  = st6After0.entries.map(e => if (e.sameVenue(vDir.entry)) drainedDirEntry else e)
      val drainedState    = initialState(bctx, height, Vector(vHub, vLitA, vDir), dirs = st6After0.directions)
        .copy(entries = drainedEntries)
      val drainedSing = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(bctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(drainedEntries, st6After0.directions))),
        bytes(Array.fill[Byte](32)(0))
      )), bctx, 0, "70" * 32)
      val stDrained = st6After0.copy(
        singleton = LD2SettlementBuilder.Singleton.parse(drainedSing, scripts).get,
        entries = drainedEntries
      )
      val (s6Drained, _, _, _) = runBatch(child, scripts, stDrained, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain6Hop1), p6, producer, height)
      assert(boughtBy(s6Drained, trader, tokenA) == boughtBy(s6Hop1, trader, tokenA))
      assert(auctioned(s6Drained, scripts, tokenA) == auctioned(s6Hop1, scripts, tokenA))

      // maxDropBps still binds: a named direct pool whose previous-block quote beats the route by 5% refuses
      // the chain at 200 bps, and the same batch settles for a chain signed at 10,000.
      val vDirRich = makeLegacyN2t(bctx, tokenA, 200L * erg, 225L * erg, legacyDirectNft, feeInt = 995, txTag = "9a")
      val stateRich = initialState(bctx, height, Vector(vHub, vLitA, vDirRich))
      def richHop1(terms: LD2Chains.Terms) = {
        val fresh = LD2Chains.parse(inputAt(
          LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "c8" * 32), scripts).get
        val (signed, _, next, funds) = runBatch(child, scripts, stateRich, guard,
          LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(fresh), prod0, producer, height,
          holdbackOf = Some((_, _, _) => chain6Hop1.records.head.holdback))
        (LD2Chains.parse(findOutput(signed, _.contract == scripts.chainOrder).get, scripts).get, next, funds)
      }
      val (tightHop1, stTight1, pTight1) = richHop1(terms6)
      assert(LD2SettlementBuilder.buildBatch(bctx, scripts, stTight1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(tightHop1), pTight1, producer.getAddress, height,
        preHeader = Some(child.preHeader)).isFailure)
      val (relHop1, stRel1, pRel1) = richHop1(terms6.copy(maxDropBps = 10000L))
      val builtRelaxed = LD2SettlementBuilder.buildBatch(bctx, scripts, stRel1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(relHop1), pRel1, producer.getAddress, height,
        preHeader = Some(child.preHeader)).get
      accepts(producer, builtRelaxed.tx)
      val tightChainSwap = tightHop1.input
        .withCtxVar(0.toByte, ErgoValue.of(0.toByte))
        .withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(builtRelaxed.tx.getOutputs.asScala.indexWhere(_.getErgoTree == contractOf(trader).ergoTree)))
      refused("Exploit 6: direct venue beats the route past maxDropBps", producer, resignWith(child, builtRelaxed.tx, producer,
        mapInputs = ins => ins.map(in => if (in.contract == scripts.chainOrder) tightChainSwap else in),
        mapOutputs = outs => outs.map(o => if (o.contract == contractOf(trader) && o.registers.nonEmpty)
          o.withRegNum(4, bytes(tightHop1.origin)) else o)))

      // Exploit 7: looping path [ERG, LIT, ERG] is rejected by LD2_ChainOrder at signing!
      val loopPathType = ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType)
      val loopPathVal = ErgoValue.of(Colls.fromArray(Array(
        (Colls.fromArray(Array.emptyByteArray), 20L * erg),
        (Colls.fromArray(litId.getBytes), 30L * erg),
        (Colls.fromArray(Array.emptyByteArray), 10L * erg)
      )), loopPathType)
      val loopR9 = ErgoValue.pairOf(loopPathVal, ErgoValue.pairOf(bytes(Array.emptyByteArray), ErgoValue.pairOf(
        ErgoValue.of(Colls.fromArray(Array.empty[sigma.Coll[Long]]), ErgoType.collType(scalaLongType)),
        ErgoValue.of(Colls.fromArray(Array.empty[sigma.Coll[sigma.Coll[Byte]]]), ErgoType.collType(ErgoType.collType(scalaByteType)))
      )))
      val loopChainIn = inputAt(UTXO(scripts.chainOrder, 20L * erg + terms5.requiredReserveErg(), Seq.empty, Seq(
        bytes(contractOf(trader).propBytes),
        byteColls(Vector(vHub.pool.id.getBytes)),
        longs(20L * erg, 30L * erg, 500L, params.minLithosFeeErg, 0L, 20L * erg, 0L, (height + 100).toLong),
        ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(litId.getBytes)),
        ErgoValue.of(trader.getAddress.getSigmaBoolean),
        loopR9
      )), bctx, 3, "c9" * 32)
      // The continuation carries the loop's own venues, terms, pair, origin and path, so path
      // distinctness is the only check that can refuse it.
      val cont5 = LD2Chains.parse(findOutput(s5Ok, _.contract == scripts.chainOrder).get, scripts).get
      val loopContR9 = ErgoValue.pairOf(loopPathVal, ErgoValue.pairOf(bytes(loopChainIn.id.getBytes), ErgoValue.pairOf(
        ErgoValue.of(Colls.fromArray(cont5.records.map(r => Colls.fromArray(r.longs.toArray)).toArray), ErgoType.collType(scalaLongType)),
        ErgoValue.of(Colls.fromArray(cont5.records.map(r => Colls.fromArray(r.poolIds.map(Colls.fromArray(_)).toArray)).toArray),
          ErgoType.collType(ErgoType.collType(scalaByteType))))))
      refused("Exploit 7: looping path", producer, resignWith(child, built5Ok.tx, producer,
        mapInputs = ins => ins.map(in => if (in.contract == scripts.chainOrder)
          loopChainIn.withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(2))
        else in),
        mapOutputs = outs => outs.map(o => if (o.contract == scripts.chainOrder) o.copy(registers = Seq(
          o.registers.head,
          byteColls(Vector(vHub.pool.id.getBytes)),
          longs(cont5.amountIn, 10L * erg, 500L, params.minLithosFeeErg, 0L, 20L * erg, 1L, (height + 100).toLong),
          ErgoValue.pairOf(bytes(litId.getBytes), bytes(Array.emptyByteArray)),
          o.registers(4),
          loopContR9))
        else o)))

      // Exploit 10 (Handoff 14 over-hold row): tight minOut chain stalls if producer deliberately over-holds,
      // while the default holdback still pays hop 0's pool and the tight chain succeeds!
      val vDirSlow = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "9b")
      val stateTight = initialState(bctx, height, Vector(vHub, vLitA, vDirSlow))
      // Probe achievable finalNet with holdback = 0 to pick a genuinely tight minOut (within 0.1% of max).
      val looseTerms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 20L * erg), LD2Chains.Step(Some(tokenA), 1L)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val loose0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, looseTerms), bctx, 3, "ca" * 32), scripts).get
      val (ls0, _, lst1, lp1) = runBatch(child, scripts, stateTight, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(loose0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => 0L))
      val loose1 = LD2Chains.parse(findOutput(ls0, _.contract == scripts.chainOrder).get, scripts).get
      val (ls1, _, _, _) = runBatch(child, scripts, lst1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(loose1), lp1, producer, height)
      val maxFinalA = allOutputs(ls1).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty).get
        .tokens.find(_.id == tokenA).get.amount
      val tightMinOut = maxFinalA - maxFinalA / 1000L // within 0.1% of best achievable

      val tightTerms = looseTerms.copy(path = looseTerms.path.updated(2, LD2Chains.Step(Some(tokenA), tightMinOut)))
      val tight0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, tightTerms), bctx, 3, "cb" * 32), scripts).get
      // A holdback is charged to the final payout as a gap when short, so holding it back costs the
      // tight minimum nothing: the default holds back hop 0's top-up and the chain settles cleanly!
      val (ts0, _, tst1, tp1) = runBatch(child, scripts, stateTight, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(tight0), prod0, producer, height)
      val tight1 = LD2Chains.parse(findOutput(ts0, _.contract == scripts.chainOrder).get, scripts).get
      assert(tight1.records.head.holdback > 0L, "the default holdback must pay hop 0's pool even under a tight minOut")
      val (tightLast, tightBuilt, _, _) = runBatch(child, scripts, tst1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(tight1), tp1, producer, height)
      assert(boughtBy(tightLast, trader, tokenA) >= tightMinOut)
      val tightRoute = settlementOf(tst1, tight1, tightBuilt.plan)
      assert(tightRoute.heldSplits.head.excess == 0 && tightRoute.heldSplits.head.gapFinal <= tightRoute.heldSplits.head.owed / 500,
        s"holdback ${tight1.records.head.holdback} against top-up ${tightRoute.heldSplits.head.owed}")
      // Deliberate over-hold of 2 LIT at hop 0 reduces hop 1 output below tightMinOut -> hop 1 fails!
      val (os0, _, ost1, op1) = runBatch(child, scripts, stateTight, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(tight0), prod0, producer, height,
        holdbackOf = Some((_, _, _) => 2L * erg))
      val overHeld1 = LD2Chains.parse(findOutput(os0, _.contract == scripts.chainOrder).get, scripts).get
      assert(LD2SettlementBuilder.buildBatch(bctx, scripts, ost1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(overHeld1), op1, producer.getAddress, height,
        preHeader = Some(child.preHeader)).isFailure)
      // Even stalled mid-route, the trader recovers everything at expiry!
      val atExpiry   = height + 100
      val childExp   = childAt(ctx, atExpiry, lender, attachPreHeader = true)
      val anyoneFund = inputAt(UTXO(contractOf(producer), erg), childExp.context, 9, "cc" * 32)
      accepts(producer, LD2Chains.expire(childExp.context, scripts, overHeld1, Seq(anyoneFund), producer.getAddress))
    }
  }

  property("Exploit 8: forged surplus box (wrong pool ID, short tokens, or shared by two chains) is rejected; valid creation passes") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub  = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x78)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0x7c)
      val vDir  = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "9c")
      val state0 = initialState(bctx, height, Vector(vHub, vLitA, vDir))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "a9" * 32))

      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub.pool.id, vLitA.pool.id, legacyDirectNft)
      )
      val chainA0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "cd" * 32), scripts).get
      val chainB0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 4, "ce" * 32), scripts).get

      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chainA0, chainB0), prod0, producer, height)
      val conts = allOutputs(s0).filter(_.contract == scripts.chainOrder).map(LD2Chains.parse(_, scripts).get)
      assert(conts.size == 2)

      // Control: two chains finishing in one batch create two distinct surplus boxes.
      val (s1, built1, _, _) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), conts, p1, producer, height,
        deliverPoolIds = Some(Set.empty))
      val surpluses = allOutputs(s1).filter(_.contract == scripts.chainSurplus)
      assert(surpluses.size == 2)

      // Forged pool ID in R4 of surplus box fails at signing.
      refused("Exploit 8: forged pool ID in surplus box", producer, resignWith(child, built1.tx, producer, mapOutputs = outs => {
        var mutated = false
        outs.map { o =>
          if (!mutated && o.contract == scripts.chainSurplus) {
            mutated = true
            o.withRegNum(4, byteColls(Seq(Array.fill[Byte](32)(0x11))))
          } else o
        }
      }))

      // Short 1 raw unit of LIT in surplus box fails at signing.
      refused("Exploit 8: surplus box one LIT short", producer, resignWith(child, built1.tx, producer, mapOutputs = outs => {
        var mutated = false
        outs.map { o =>
          if (!mutated && o.contract == scripts.chainSurplus) {
            mutated = true
            o.copy(tokens = o.tokens.map(t => if (t.id == litId) t.copy(amount = t.amount - 1L) else t))
          } else o
        }
      }))

      // Two finishing chains pointing CTX(4) at one surplus box fail at signing (distinctness check).
      // The second is a box made as a copy of the first, origin and records included, so each one's
      // own checks pass on the shared box and only distinctness can refuse it; the second surplus
      // box's assets would go to the producer.
      val twin = LD2Chains.parse(inputAt(conts.head.input.toUTXO.setCreationHeight(height), bctx, 6, "cf" * 32), scripts).get
      val (_, builtTwins, _, _) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(conts.head, twin), p1, producer, height,
        deliverPoolIds = Some(Set.empty))
      val twinSurplusIdx = builtTwins.tx.getOutputs.asScala.zipWithIndex
        .collect { case (o, i) if o.getErgoTree == scripts.chainSurplus.ergoTree => i }
      assert(twinSurplusIdx.size == 2)
      refused("Exploit 8: two chains share one surplus box", producer, resignWith(child, builtTwins.tx, producer,
        mapInputs = ins => ins.map { in =>
          if (in.id == twin.input.id) in.setCtxVars(
            in.ctxVars.filterNot(_.getId == 4.toByte) :+ ContextVar.of(4.toByte, ErgoValue.of(twinSurplusIdx.head)): _*)
          else in
        },
        mapOutputs = outs => outs.zipWithIndex.filterNot(_._2 == twinSurplusIdx(1)).map(_._1)))
    }
  }

  property("Audit C1: a forged surplus box with a negative rollup share cannot cut a batch's rollup payment") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub   = makeFrVenue(bctx, ErgLit, 500L * erg, 1000L * erg, 0x90)
      val state0 = initialState(bctx, height, Vector(vHub))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "ab" * 32))
      val order  = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
        LD2Orders.Terms(Some(litId), None, 10L * erg, 1L, 1000L, params.minLithosFeeErg, 0L, 0, height + 50,
          Vector(vHub.pool.id))), bctx, 4, "e0" * 32), scripts).get

      // Control: the honest batch pays the rollup its share of the ERG-only execution fee.
      val (_, built, _, _) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(order), prod0, producer, height)
      val singletonIdx = built.tx.getInputs.asScala.indexWhere(_.getErgoTree == scripts.settlement.ergoTree)
      assert(built.tx.getOutputs.asScala.exists(_.getErgoTree == scripts.rollupFeeBox.ergoTree))

      // A surplus box anyone can create, with no shares and the rollup's share set to `rollAmount`.
      def forged(rollAmount: Long, tag: String): InputUTXO =
        inputAt(LD2Chains.surplusBox(scripts, Vector.empty, LD2Settlement.ErgId, 0L, Array.fill[Byte](32)(0x33), 0)
          .withRegNum(6, ErgoValue.pairOf(bytes(LD2Settlement.ErgId), ErgoValue.of(rollAmount))), bctx, 6, tag * 32)
          .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
          .withCtxVar(3.toByte, ErgoValue.of(-1))
      val cutFee: Seq[UTXO] => Seq[UTXO] = outs => outs.map { o =>
        if (o.contract == scripts.rollupFeeBox) o.copy(value = Parameters.MinFee) else o
      }

      // A surplus box settles only under the chain op, so the forged box rides a chain-op batch.
      val chainOp: Seq[InputUTXO] => Seq[InputUTXO] = _.map { in =>
        if (in.contract == scripts.settlement) underOp(in, LD2Scripts.SubOpChain, scripts.settlementChain) else in
      }

      // Controls: the batch rebuilt unchanged signs under either batch op, and a forged surplus box
      // with a zero rollup share beside it is harmless under the chain op and refused under the plain op.
      assert(singletonIdx >= 0)
      withClue("unchanged rebuild: ") { accepts(producer, resignWith(child, built.tx, producer)) }
      withClue("unchanged rebuild, chain op: ") { accepts(producer, resignWith(child, built.tx, producer, mapInputs = chainOp)) }
      withClue("harmless forged box: ") {
        accepts(producer, resignWith(child, built.tx, producer, mapInputs = chainOp, extraFunding = Seq(forged(0L, "e3"))))
      }
      refused("forged surplus box under the plain op", producer,
        resignWith(child, built.tx, producer, extraFunding = Seq(forged(0L, "e4"))))
      // Isolating control: the same cut with a zero rollup share is refused.
      refused("C1: fee box cut with a zero share", producer, resignWith(child, built.tx, producer, mapInputs = chainOp,
        mapOutputs = cutFee, extraFunding = Seq(forged(0L, "e1"))))
      // The exploit: a negative rollup share must not pay for the cut. Accepted before the logic
      // required every surplus share to be at least 0.
      refused("C1: fee box cut with a negative share", producer, resignWith(child, built.tx, producer, mapInputs = chainOp,
        mapOutputs = cutFee, extraFunding = Seq(forged(-Parameters.OneErg, "e2"))))
    }
  }

  // ── Second audit: the exit fee, and C1's chain half ─────────────────────────────────────────

  property("Audit 2 exit fee: a chain past hop 0 pays one fee tier to cancel or expire; a fresh chain leaves free") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)
      val exitFee  = LD2Settlement.ChainExitFeeErg

      val vHub   = makeFrVenue(bctx, ErgLit, 1000L * erg, 2000L * erg, 0xa0)
      val vLitA  = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0xa4)
      val state0 = initialState(bctx, height, Vector(vHub, vLitA))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 5, "b0" * 32))
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 10L * erg), LD2Chains.Step(Some(litId), 15L * erg), LD2Chains.Step(Some(tokenA), 5L * erg)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 1, venues = Vector(vHub.pool.id, vLitA.pool.id))
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "b1" * 32), scripts).get

      // Hop 0 fills with no execution fee: a chain could stop here and leave.
      val (signed0, _, _, _) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      assert(allOutputs(signed0).forall(_.contract != scripts.rollupFeeBox), "hop 0 pays no execution fee")
      val cont = findOutput(signed0, _.contract == scripts.chainOrder).get

      val tFund = inputAt(UTXO(contractOf(trader), erg), ctx, 7, "b2" * 32)
      def cancelPaying(fee: Seq[UTXO], box: InputUTXO = cont, keep: Option[Seq[Token]] = None): UnsignedTransaction =
        TxBuilder(ctx).setInputs(box.withCtxVar(0.toByte, ErgoValue.of(LD2Chains.ModeCancel)), tFund)
          .setOutputs((UTXO(contractOf(trader), box.value, keep.getOrElse(box.tokens)) +: fee :+ UTXO.feeBox(Parameters.MinFee)): _*)
          .buildTx(0L, trader.getAddress)
      def feeBox(value: Long, tag: ErgoId = cont.id): UTXO = LD2RollupFees.output(scripts.rollupFeeBox, value, Some(tag))

      // The builder pays the exit fee, tagged with the continuation's ID, and the cancel signs.
      val viaBuilder = accepts(trader, LD2Chains.cancel(ctx, scripts, cont, contractOf(trader), Seq(tFund), trader.getAddress))
      assert(allOutputs(viaBuilder).exists(o => o.contract == scripts.rollupFeeBox && o.value >= exitFee &&
        o.parseCollReg[Byte](0).sameElements(cont.id.getBytes)))
      withClue("isolating control: ") { accepts(trader, cancelPaying(Seq(feeBox(exitFee)))) }
      withClue("no exit fee: ") { rejectsAtSigning(trader, cancelPaying(Seq.empty)) }
      withClue("one nanoERG short: ") { rejectsAtSigning(trader, cancelPaying(Seq(feeBox(exitFee - 1L)))) }
      withClue("tagged with another box: ") { rejectsAtSigning(trader, cancelPaying(Seq(feeBox(exitFee, chain0.input.id)))) }
      withClue("fee box holding a token: ") {
        val litHeld = cont.tokens.find(_.id == litId).get
        rejectsAtSigning(trader, cancelPaying(
          Seq(UTXO(scripts.rollupFeeBox, exitFee, Seq(Token(litId, 1L)), Seq(bytes(cont.id.getBytes)))),
          keep = Some(cont.tokens.map(t => if (t.id == litId) Token(litId, litHeld.amount - 1L) else t))))
      }
      // A fresh chain never traded and leaves free.
      withClue("fresh chain: ") { accepts(trader, cancelPaying(Seq.empty, box = chain0.input)) }
      // A box whose R6 has another type cannot show it is fresh: it can always be cancelled, paying the fee.
      val mistyped = inputAt(UTXO(scripts.chainOrder, erg, Seq.empty, Seq(
        bytes(Array.emptyByteArray), longs(1L), bytes(Array[Byte](1)), longs(0L), ErgoValue.of(trader.getAddress.getSigmaBoolean)
      )), ctx, 8, "b3" * 32)
      withClue("mistyped R6, no fee: ") { rejectsAtSigning(trader, cancelPaying(Seq.empty, box = mistyped)) }
      assert(!LD2Chains.exitsFree(mistyped))
      withClue("mistyped R6, fee paid: ") {
        accepts(trader, LD2Chains.cancel(ctx, scripts, mistyped, contractOf(trader), Seq(tFund), trader.getAddress))
      }

      // Expiry of a continuation pays the exit fee out of the box; refunding everything without it fails.
      val contChain = LD2Chains.parse(cont, scripts).get
      val childExp  = childAt(ctx, height + 1, lender, attachPreHeader = true)
      val anyone    = inputAt(UTXO(contractOf(producer), erg), childExp.context, 9, "b4" * 32)
      val expired   = accepts(producer, LD2Chains.expire(childExp.context, scripts, contChain, Seq(anyone), producer.getAddress))
      assert(allOutputs(expired).exists(o => o.contract == scripts.rollupFeeBox && o.value >= exitFee))
      withClue("expiry without the fee: ") {
        rejectsAtSigning(producer, TxBuilder(childExp.context)
          .setInputs(cont.withCtxVar(0.toByte, ErgoValue.of(LD2Chains.ModeExpire)).withCtxVar(2.toByte, ErgoValue.of(0)), anyone)
          .setOutputs(UTXO(contChain.recipient, cont.value, cont.tokens, Seq(bytes(contChain.origin))), UTXO.feeBox(Parameters.MinFee))
          .buildTx(0L, producer.getAddress))
      }
    }
  }

  property("Audit C1 chain half: a forged last-hop chain whose record values a hop below zero cannot lower the rollup's share") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Path tokenB -> tokenA -> LIT -> ERG. Hop 0's pair has a V2 pool, hop 1's (A/LIT) has no listed
      // venue, so the logic values hop 1 at the record's own rate. The last hop runs on ERG/LIT.
      val vAB    = makeFrVenue(bctx, Pair(Some(tokenA), tokenB), 4000L * erg, 4000L * erg, 0xb0)
      val vHub   = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0xb4)
      val vDirEB = makeLegacyN2t(bctx, tokenB, 5L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "9d")
      val state0 = initialState(bctx, height, Vector(vAB, vHub, vDirEB))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "b5" * 32))

      val amountIn = 10L * erg
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenB), 10L * erg), LD2Chains.Step(Some(tokenA), 1L),
          LD2Chains.Step(Some(litId), 1L), LD2Chains.Step(None, 1L)),
        maxDropBps = 10000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vAB.pool.id, vHub.pool.id, legacyDirectNft))
      val origin = Array.fill[Byte](32)(0x44)

      // A chain box made directly at its last hop: hop 0 owes vAB an LP top-up it never held back, and
      // hop 1 records `hop1Out` of LIT for 10 A, the rate the logic values hop 0's gap at.
      def forged(hop1Out: Long, tag: String): LD2Chains.Chain = {
        val records = Vector(
          HopRecord(10000L, legacy = false, 10L * erg, 10L * erg, 0L, 0L, Vector(HopPool(vAB.pool.id.getBytes, 0L, 100000000L))),
          HopRecord(10000L, legacy = false, 10L * erg, hop1Out, 0L, 0L, Vector.empty))
        val pathVal = ErgoValue.of(Colls.fromArray(terms.path.map(s => (Colls.fromArray(s.assetBytes), s.minAmount)).toArray),
          ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType))
        val r9 = ErgoValue.pairOf(pathVal, ErgoValue.pairOf(bytes(origin), ErgoValue.pairOf(
          ErgoValue.of(Colls.fromArray(records.map(r => Colls.fromArray(r.longs.toArray)).toArray), ErgoType.collType(scalaLongType)),
          ErgoValue.of(Colls.fromArray(records.map(r => Colls.fromArray(r.poolIds.map(Colls.fromArray(_)).toArray)).toArray),
            ErgoType.collType(ErgoType.collType(scalaByteType))))))
        val reserve = terms.fundedReserveErg()
        val box = inputAt(UTXO(scripts.chainOrder, reserve, Seq(Token(litId, amountIn)), Seq(
          bytes(contractOf(trader).propBytes),
          byteColls(terms.venues.map(_.getBytes)),
          longs(terms.r6Fields(amountIn, 2): _*),
          ErgoValue.pairOf(bytes(litId.getBytes), bytes(Array.emptyByteArray)),
          ErgoValue.of(trader.getAddress.getSigmaBoolean),
          r9)), bctx, 3, tag * 32)
        // Built past the parser, which refuses a negative record: what a producer trusting the record would build.
        LD2Chains.Chain(box, contractOf(trader), box.registers(4), terms, amountIn, 2, origin, records, reserve, litId)
      }
      def batchOf(c: LD2Chains.Chain) = LD2SettlementBuilder.buildBatch(bctx, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(c), prod0, producer.getAddress, height,
        preHeader = Some(child.preHeader)).get
      // The route as the builder settles it, from the batch's own last-hop record.
      def settled(c: LD2Chains.Chain) = {
        val plan  = batchOf(c).plan
        val cOwed = plan.owedFor(BigInt(amountIn), sellsX = false).toLong
        LD2Settlement.settleRoute(params, state0.entries, terms.pathCanonBytes, c.records,
          plan.hopRecord(amountIn, sellsX = false, cOwed, holdback = 0L))
      }

      // Control: a record in range parses, and its last hop settles.
      val honest = forged(10L * erg, "b6")
      assert(LD2Chains.parse(honest.input, scripts).isSuccess)
      accepts(producer, batchOf(honest).tx)

      // The exploit: hop 1 recorded at minus eight times its input values hop 0's gap below zero, so the rollup
      // is owed less than nothing and the payout gains it. The parser refuses the record (K1).
      val negative = forged(-80L * erg, "b7")
      assert(LD2Chains.parse(negative.input, scripts).isFailure)
      assert(settled(negative).rollOwed < 0, s"rollOwed ${settled(negative).rollOwed} should be negative")
      refused("C1 chain half: negative record", producer, batchOf(negative).tx)
    }
  }

  property("The last hop's final net meets the signed minimum on its own: no refund of the trader's reserve pads it") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Path tokenA -> LIT -> ERG, all V2, so one fee tier is charged while the chain reserves one per hop.
      val vLitA  = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0xc0)
      val vHub   = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0xc4)
      val state0 = initialState(bctx, height, Vector(vLitA, vHub))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "c8" * 32))
      val amountIn = 10L * erg
      val records = Vector(HopRecord(10000L, legacy = false, 20L * erg, amountIn, 0L, 0L,
        Vector(HopPool(vLitA.pool.id.getBytes, 0L, 100000000L))))
      def terms(minOut: Long) = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenA), 20L * erg), LD2Chains.Step(Some(litId), 1L), LD2Chains.Step(None, minOut)),
        maxDropBps = 10000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vLitA.pool.id, vHub.pool.id))
      def chainAt(minOut: Long, tag: String) = atLastHop(bctx, scripts, trader, terms(minOut), amountIn, records, tag)

      val low     = chainAt(1L, "c9")
      val built   = LD2SettlementBuilder.buildBatch(bctx, scripts, state0, guard, LD2SettlementBuilder.canonicalPair(None, Some(litId)),
        Seq(low), prod0, producer.getAddress, height, preHeader = Some(child.preHeader)).get
      accepts(producer, built.tx)
      val finalNet = settlementOf(state0, low, built.plan).finalNet.toLong
      // The same batch for a chain whose minimum is `minOut`: only the chain box changes.
      def withMinimum(minOut: Long, tag: String) = resignWith(child, built.tx, producer, mapInputs = ins => ins.map(in =>
        if (in.contract == scripts.chainOrder) InputUTXO(chainAt(minOut, tag).input.input, in.ctxVars) else in))

      accepts(producer, withMinimum(finalNet, "ca"))
      refused("T1: final net one nanoERG under the minimum", producer, withMinimum(finalNet + 1L, "cb"))
      // The chain reserves a fee per hop and a surplus box, so its own check counts 0.023 ERG of refund as bought.
      refused("T1: refund padding a final net 0.022 ERG short", producer, withMinimum(finalNet + params.minLithosFeeErg, "cc"))
    }
  }

  property("An earlier pool's top-up converts back from a coarse final asset without flooring it away") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // tokenB -> ERG -> LIT -> tokenC, all V2. LIT trades at 190 per ERG with ERG's nine decimals, and
      // tokenC's raw unit is worth 0.25 LIT, so the whole route's LP part is a few dozen raw tokenC.
      val vBE    = makeFrVenue(bctx, Pair(None, tokenB), 1000L * erg, 500L * erg, 0xe0)
      val vHub   = makeFrVenue(bctx, ErgLit, 1000L * erg, 190000L * erg, 0xe4)
      val vLitC  = makeFrVenue(bctx, Pair(Some(litId), tokenC), 190000L * erg, 760000L, 0xe8)
      val state0 = initialState(bctx, height, Vector(vBE, vHub, vLitC))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "ec" * 32))

      // Both holdbacks exceed what is owed, so each earlier pool is paid exactly its computed top-up.
      val heldErg = erg / 10
      val heldLit = 10L * erg
      val records = Vector(
        HopRecord(10000L, legacy = false, 10L * erg, 20L * erg, 0L, heldErg, Vector(HopPool(vBE.pool.id.getBytes, 0L, 100000000L))),
        HopRecord(10000L, legacy = false, 20L * erg - heldErg, 3800L * erg, 0L, heldLit, Vector(HopPool(vHub.pool.id.getBytes, 0L, 100000000L))))
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenB), 10L * erg), LD2Chains.Step(None, 1L), LD2Chains.Step(Some(litId), 1L),
          LD2Chains.Step(Some(tokenC), 1L)),
        maxDropBps = 10000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vBE.pool.id, vHub.pool.id, vLitC.pool.id))
      val chain = atLastHop(bctx, scripts, trader, terms, 3800L * erg - heldLit, records, "ed")

      val built = LD2SettlementBuilder.buildBatch(bctx, scripts, state0, guard, LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenC)),
        Seq(chain), prod0, producer.getAddress, height, preHeader = Some(child.preHeader)).get
      // The script computes every pool's due as the builder does, or the deposit legs would not sign.
      accepts(producer, built.tx)

      val route = settlementOf(state0, chain, built.plan)
      val share = route.lpShareAll * 100000000L
      // Converted exactly, floored once at the end.
      def exact(assetIdx: Int): BigInt = {
        val (num, den) = route.rates.indices.filter(_ >= assetIdx).foldLeft((share, route.totalWeight)) {
          case ((n, d), ri) => (n * route.rates(ri)._2, d * route.rates(ri)._1)
        }
        num / den
      }
      // Floored per pool in tokenC and undone first hop first, as the logic did before.
      val frontFirst = route.rates.indices.foldLeft(share / route.totalWeight) { (v, ri) =>
        if (ri >= 1 && route.rates(ri)._1 > 0) v * route.rates(ri)._2 / route.rates(ri)._1 else v
      }
      assert(route.lpShareAll > 0 && route.lpShareAll < 100, s"LP part ${route.lpShareAll} raw tokenC")
      assert(frontFirst == 0, s"front-first conversion should floor the ERG top-up to 0, got $frontFirst")
      val ergDue = route.heldSplits(0).owed
      val litDue = route.heldSplits(1).owed
      assert(ergDue > 0 && exact(1) - ergDue <= 2, s"ERG top-up $ergDue against exact ${exact(1)}")
      assert(litDue > 0 && exact(2) - litDue <= 1, s"LIT top-up $litDue against exact ${exact(2)}")
      assert(route.heldSplits.forall(_.gapFinal == 0) && route.heldSplits.forall(_.excess > 0))
    }
  }

  // ── Routing fee ──────────────────────────────────────────────────────────────────────────────

  /** A chain box at its last hop whose earlier hops carry the given records, as anyone can create one. */
  private def atLastHop(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, trader: ErgoProver, terms: LD2Chains.Terms,
                        amountIn: Long, records: Vector[HopRecord], tag: String): LD2Chains.Chain = {
    val hop     = terms.path.size - 2
    val origin  = Array.fill[Byte](32)(0x44)
    val sold    = terms.path(hop).asset
    val bought  = terms.path(hop + 1).asset
    val pathVal = ErgoValue.of(Colls.fromArray(terms.path.map(s => (Colls.fromArray(s.assetBytes), s.minAmount)).toArray),
      ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType))
    val r9 = ErgoValue.pairOf(pathVal, ErgoValue.pairOf(bytes(origin), ErgoValue.pairOf(
      ErgoValue.of(Colls.fromArray(records.map(r => Colls.fromArray(r.longs.toArray)).toArray), ErgoType.collType(scalaLongType)),
      ErgoValue.of(Colls.fromArray(records.map(r => Colls.fromArray(r.poolIds.map(Colls.fromArray(_)).toArray)).toArray),
        ErgoType.collType(ErgoType.collType(scalaByteType))))))
    val reserve = terms.fundedReserveErg()
    // Holdbacks stay in the box beside what the last hop sells.
    val held = (records.indices.map(i => terms.path(i + 1).asset -> records(i).holdback) :+ (sold -> amountIn))
      .groupBy(_._1).map { case (asset, amounts) => asset -> amounts.map(_._2).sum }
    val box = inputAt(UTXO(scripts.chainOrder, reserve + held.getOrElse(None, 0L),
      held.collect { case (Some(id), amount) if amount > 0L => Token(id, amount) }.toSeq, Seq(
        bytes(contractOf(trader).propBytes),
        byteColls(terms.venues.map(_.getBytes)),
        longs(terms.r6Fields(amountIn, hop): _*),
        ErgoValue.pairOf(bytes(sold.fold(Array.emptyByteArray)(_.getBytes)), bytes(bought.fold(Array.emptyByteArray)(_.getBytes))),
        ErgoValue.of(trader.getAddress.getSigmaBoolean),
        r9)), ctx, 3, tag * 32)
    LD2Chains.Chain(box, contractOf(trader), box.registers(4), terms, amountIn, hop, origin, records, reserve, litId)
  }

  property("Routing fee: a direct pool, thin or deep, changes nothing a route pays") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // tokenB -> ERG -> tokenA through two deep ErgoDEX pools, with no V2 pool on the route.
      val vBE   = makeLegacyN2t(bctx, tokenB, 3000L * erg, 6000L * erg, legacyHopNft1, feeInt = 997, txTag = "b1")
      val vEA   = makeLegacyN2t(bctx, tokenA, 3000L * erg, 1500L * erg, legacyHopNft2, feeInt = 997, txTag = "b2")
      val prod0 = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "b3" * 32))
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenB), 20L * erg), LD2Chains.Step(None, 1L), LD2Chains.Step(Some(tokenA), 1L)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(legacyHopNft1, legacyHopNft2))

      def run(direct: Option[LD2SettlementBuilder.Venue]) = {
        val state0 = initialState(bctx, height, Vector(vBE, vEA) ++ direct)
        val chain0 = LD2Chains.parse(inputAt(
          LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "b4" * 32), scripts).get
        val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), None), Seq(chain0), prod0, producer, height)
        val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
        val (s1, built1, _, _) = runBatch(child, scripts, st1, guard,
          LD2SettlementBuilder.canonicalPair(None, Some(tokenA)), Seq(chain1), p1, producer, height)
        (boughtBy(s1, trader, tokenA), auctioned(s1, scripts, tokenA), settlementOf(st1, chain1, built1.plan), built1, st1)
      }
      val (paid, rolled, settled, built, st1) = run(None)

      // With no V2 pool on the route it owes 10 bps of its output, all of it to the rollup.
      assert(settled.v2ShareBps == 0 && settled.lpShareAll == 0)
      assert(settled.routingFee == settled.grossFinal * 10 / 10000 && settled.routingFee > 0)
      assert(BigInt(rolled) == settled.routingFee && BigInt(paid) == settled.grossFinal - settled.routingFee)
      refused("rollup's 10 bps one unit short", producer, resignWith(child, built.tx, producer, mapOutputs = outs => outs.map { o =>
        if (o.contract == scripts.feeAuction)
          LD2FeeAuctions.output(scripts, Token(tokenA, rolled - 1L),
            LD2Settlement.auctionTerms(st1.entriesOnPair(ErgId, tokenA.getBytes), st1.entries,
              ErgId, tokenA.getBytes, tokenA.getBytes, litId.getBytes, rolled - 1L, height), o.value).setCreationHeight(height)
        else o
      }))

      // A pool holding 0.02 A against this 10 A trade, then one deep enough to beat the route.
      Seq(
        makeLegacyT2t(bctx, tokenA, tokenB, erg / 50, erg / 25, legacyDirectNft, txTag = "b5"),
        makeLegacyT2t(bctx, tokenA, tokenB, 2000L * erg, 4000L * erg, legacyDirectNft, txTag = "b6")
      ).foreach { direct =>
        val (paidBeside, rolledBeside, settledBeside, _, _) = run(Some(direct))
        assert((paidBeside, rolledBeside) == ((paid, rolled)), s"a direct pool of ${direct.entry.curX} changed the route's settlement")
        assert(settledBeside.routingFee == settled.routingFee)
      }
    }
  }

  property("Routing fee: a thin V2 pool draws only for what it moved, on its hop and across hops") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)
      val prod0    = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "ba" * 32))

      // Hop 0 sells 200 B into a deep ErgoDEX pool beside a V2 pool holding half an ERG.
      val vBE   = makeLegacyN2t(bctx, tokenB, 3000L * erg, 6000L * erg, legacyHopNft1, feeInt = 997, txTag = "b7")
      val vThin = makeFrVenue(bctx, Pair(None, tokenB), erg / 2, erg, 0xc0)
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenB), 200L * erg), LD2Chains.Step(None, 1L), LD2Chains.Step(Some(tokenA), 1L)),
        maxDropBps = 1000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(legacyHopNft1, legacyHopNft2))

      def run(hop1: LD2SettlementBuilder.Venue, named: ErgoId, tag: String) = {
        val state0 = initialState(bctx, height, Vector(vBE, vThin, hop1))
        val chain0 = LD2Chains.parse(inputAt(LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
          terms.copy(venues = Vector(legacyHopNft1, named))), bctx, 3, tag * 32), scripts).get
        val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
          LD2SettlementBuilder.canonicalPair(Some(tokenB), None), Seq(chain0), prod0, producer, height)
        val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
        val (_, built1, _, _) = runBatch(child, scripts, st1, guard,
          LD2SettlementBuilder.canonicalPair(None, Some(tokenA)), Seq(chain1), p1, producer, height)
        val record = chain1.records.head
        assert(record.legacy && record.pools.map(_.idHex) == Vector(vThin.idHex), "the thin pool must be a leg of hop 0")
        (record, settlementOf(st1, chain1, built1.plan))
      }

      // Its weight is the part of the hop's X it moved, the ErgoDEX leg's included: under 1 part in 1,000.
      val (record, settled) = run(makeLegacyN2t(bctx, tokenA, 3000L * erg, 1500L * erg, legacyHopNft2, feeInt = 997, txTag = "b8"),
        legacyHopNft2, "bb")
      assert(record.weightSum > 0 && record.weightSum < 100000)
      // The route stays at the legacy rate and the rollup keeps practically all of it.
      assert(settled.routingFee <= settled.grossFinal * 101 / 100000)
      assert(settled.lpShareAll * 400 < settled.routingFee)

      // Beside a V2 pool that carries all of hop 1, it gets its own part of the LPs' share, not half of it.
      val vDeep = makeFrVenue(bctx, Pair(None, tokenA), 3000L * erg, 1500L * erg, 0xc4)
      val (thinRecord, mixed) = run(vDeep, vDeep.pool.id, "bc")
      assert(mixed.totalWeight == thinRecord.weightSum + 100000000L)
      assert(mixed.lpShareAll > 0 && mixed.lpShareAll * thinRecord.weightSum * 1000 < mixed.lpShareAll * mixed.totalWeight)
    }
  }

  property("Routing fee: rate and LP part across the V2 share, voted rates, and forged records") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // B -> A -> ERG, the last hop through ErgoDEX alone, so the first hop's record sets the V2 share.
      val vAB    = makeFrVenue(bctx, Pair(Some(tokenA), tokenB), 4000L * erg, 4000L * erg, 0xc8)
      val vAE    = makeLegacyN2t(bctx, tokenA, 4000L * erg, 4000L * erg, legacyHopNft1, feeInt = 997, txTag = "bd")
      val state0 = initialState(bctx, height, Vector(vAB, vAE))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "be" * 32))
      val amount = 40L * erg
      val held   = erg
      val terms  = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(Some(tokenB), amount + held), LD2Chains.Step(Some(tokenA), 1L), LD2Chains.Step(None, 1L)),
        maxDropBps = 10000L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vAB.pool.id, legacyHopNft1))
      val pair = LD2SettlementBuilder.canonicalPair(Some(tokenA), None)

      def settle(state: LD2SettlementBuilder.ChainState, routedBps: Long, weight: Long, tag: String) = {
        val chain = atLastHop(bctx, scripts, trader, terms, amount,
          Vector(HopRecord(routedBps, legacy = false, amount + held, amount + held, 0L, held,
            Vector(HopPool(vAB.pool.id.getBytes, 0L, weight)))), tag)
        val built = LD2SettlementBuilder.buildBatch(bctx, scripts, state, guard, pair, Seq(chain), prod0,
          producer.getAddress, height, preHeader = Some(child.preHeader)).get
        (built, settlementOf(state, chain, built.plan))
      }
      def rollupErg(tx: UnsignedTransaction): Long =
        tx.getOutputs.asScala.filter(_.getErgoTree == scripts.rollupFeeBox.ergoTree).map(_.getValue.toLong).sum
      // What the rollup is paid beside the one execution fee tier's rollup part.
      val tierErg = params.minLithosFeeErg - params.effectiveBuyLitErg

      // A 2-hop route's V2 share is half hop 0's: (weight, share, fee and LP part per million of output).
      // The rollup's 1,000 caps the LP part up to a share of 2,635.
      val table = Seq(
        (0L, 0, 1000.0, 0.0),
        (2L * 10000L, 1, 1000.3, 0.3),
        (1000L * 10000L, 500, 1150.0, 150.0),
        (2000L * 10000L, 1000, 1300.0, 300.0),
        (5270L * 10000L, 2635, 1790.5, 790.5),
        (5272L * 10000L, 2636, 1790.8, 1790.8 * 55636 / 126000),
        (10000L * 10000L, 5000, 2500.0, 2500.0 * 58000 / 126000),
        (19998L * 10000L, 9999, 3999.7, 3999.7 * 62999 / 126000),
        (20000L * 10000L, 10000, 4000.0, 2000.0),
        // A record claiming more weight than its hop can hold stops at a wholly V2 route.
        (Long.MaxValue, 10000, 4000.0, 2000.0)
      )
      table.foreach { case (weight, share, feePerMillion, lpPerMillion) =>
        withClue(s"weight $weight: ") {
          val (built, settled) = settle(state0, 10000L, weight, "d5")
          assert(settled.v2ShareBps == share)
          val fee = BigDecimal(settled.grossFinal) * BigDecimal(feePerMillion.toString) / 1000000
          assert((BigDecimal(settled.routingFee) - fee).abs <= 1)
          assert((BigDecimal(settled.lpShareAll) - BigDecimal(settled.grossFinal) * BigDecimal(lpPerMillion) / 1000000).abs <= 2)
          assert(settled.rollShare + settled.lpShareAll == settled.routingFee)
          assert(settled.rollShare >= settled.grossFinal * 10 / 10000)
          accepts(producer, built.tx)
          assert(BigInt(rollupErg(built.tx) - tierErg) == settled.rollOwed)
          refused("rollup one nanoERG short", producer, resignWith(child, built.tx, producer, mapOutputs = outs => outs.map { o =>
            if (o.contract == scripts.rollupFeeBox) o.copy(value = o.value - 1L) else o
          }))
        }
      }

      // Voted rates apply: 25 and 25 charge a flat 25 bps, and the launch rates refuse what they leave the rollup.
      val flat = initialState(bctx, height, Vector(vAB, vAE), p = params.copy(chainLegacyTargetBps = 25L, chainAllV2TargetBps = 25L))
      val (flatBuilt, flatSettled) = settle(flat, 10000L, 0L, "d6")
      assert(flatSettled.routingFee == flatSettled.grossFinal * 25 / 10000)
      accepts(producer, flatBuilt.tx)
      // Equal rates leave LPs nothing even on a V2 route, and a V2 rate under the legacy one goes to the rollup whole.
      Seq((25L, 25L), (40L, 10L)).foreach { case (legacyBps, allV2Bps) =>
        withClue(s"$legacyBps to $allV2Bps bps: ") {
          val voted = initialState(bctx, height, Vector(vAB, vAE), p = params.copy(chainLegacyTargetBps = legacyBps, chainAllV2TargetBps = allV2Bps))
          val (votedBuilt, votedSettled) = settle(voted, 10000L, 20000L * 10000L, "d6")
          assert(votedSettled.routingFee == votedSettled.grossFinal * allV2Bps / 10000)
          assert(votedSettled.lpShareAll == 0 && votedSettled.rollShare == votedSettled.routingFee)
          accepts(producer, votedBuilt.tx)
        }
      }
      val free = initialState(bctx, height, Vector(vAB, vAE), p = params.copy(chainLegacyTargetBps = 0L, chainAllV2TargetBps = 0L))
      val (freeBuilt, freeSettled) = settle(free, 10000L, 0L, "d6")
      assert(freeSettled.routingFee == 0)
      accepts(producer, freeBuilt.tx)
      val launchSingleton = state0.singleton.input
      def atLaunchRates(tx: UnsignedTransaction) = resignWith(child, tx, producer,
        mapInputs = ins => ins.map(in =>
          if (in.contract == scripts.settlement) launchSingleton.setCtxVars(in.ctxVars: _*) else in),
        mapOutputs = outs => outs.map(o => if (o.contract == scripts.settlement)
          o.withRegNum(4, longs(params.toSeq: _*)).withRegNum(9, bytes(launchSingleton.id.getBytes)) else o))
      // Control: a batch built at rates that charge this route the same signs against the launch singleton.
      val alike = initialState(bctx, height, Vector(vAB, vAE), p = params.copy(chainAllV2TargetBps = 50L))
      accepts(producer, atLaunchRates(settle(alike, 10000L, 0L, "d6")._1.tx))
      refused("no routing fee at the launch rates", producer, atLaunchRates(freeBuilt.tx))

      // A record claiming a negative fraction counts as none: the hop that did route owes its half.
      val (negBuilt, negSettled) = settle(state0, -10000L, 0L, "d7")
      assert(negSettled.routedSum == 10000 && negSettled.routingFee == negSettled.grossFinal / 2 * 10 / 10000)
      accepts(producer, negBuilt.tx)
      refused("negative fraction cancelling the routed hop", producer, resignWith(child, negBuilt.tx, producer,
        mapOutputs = outs => outs.map { o =>
          if (o.contract == scripts.rollupFeeBox) o.copy(value = tierErg) else o
        }))
      // A route that crossed other traders' orders at every hop was routed nowhere and owes nothing.
      val crossed = atLastHop(bctx, scripts, trader, terms, amount,
        Vector(HopRecord(0L, legacy = false, amount + held, amount + held, 0L, held, Vector.empty)), "d4")
      val buyer = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
        LD2Orders.Terms(None, Some(tokenA), 80L * erg, 1L, 1000L, params.minLithosFeeErg, 0L, 0, height + 50,
          Vector(legacyHopNft1))), bctx, 6, "d3" * 32), scripts).get
      val crossedBuilt = LD2SettlementBuilder.buildBatch(bctx, scripts, state0, guard, pair, Seq(crossed, buyer), prod0,
        producer.getAddress, height, preHeader = Some(child.preHeader)).get
      val crossedSettled = settlementOf(state0, crossed, crossedBuilt.plan)
      assert(crossedSettled.routedSum == 0 && crossedSettled.routingFee == 0 && crossedSettled.finalNet > 0)
      accepts(producer, crossedBuilt.tx)

      // A negative weight cannot push the fee below the legacy rate or pay LPs from it.
      val (_, lightSettled) = settle(state0, 10000L, -100000000L, "d8")
      assert(lightSettled.v2ShareBps == 0 && lightSettled.lpShareAll == 0)
      assert(lightSettled.routingFee == lightSettled.grossFinal * 10 / 10000)
      accepts(producer, settle(state0, 10000L, -100000000L, "d8")._1.tx)
    }
  }

  property("Routing fee: hop advances count toward it, are never returned, and leave no top-up once they exceed it") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      // Two equal hubs halve hop 0's price impact, so its 20% and 15% of that saving exceed the routing fee.
      val vHub1 = makeFrVenue(bctx, ErgLit, 1000L * erg, 2000L * erg, 0xd0)
      val vHub2 = makeFrVenue(bctx, ErgLit, 1000L * erg, 2000L * erg, 0xd4)
      val vLitA = makeFrVenue(bctx, LitA, 4000L * erg, 2000L * erg, 0xd8)
      val state0 = initialState(bctx, height, Vector(vHub1, vHub2, vLitA))
      val prod0  = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 5, "d9" * 32))
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 60L * erg), LD2Chains.Step(Some(litId), 1L), LD2Chains.Step(Some(tokenA), 1L)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub1.pool.id, vHub2.pool.id, vLitA.pool.id))
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "da" * 32), scripts).get
      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
      assert(chain1.records.head.holdback == 0L, "nothing to hold back for pools already paid more than their share")
      val (s1, built1, _, _) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain1), p1, producer, height)
      val settled = settlementOf(st1, chain1, built1.plan)
      assert(settled.vRollAdv > settled.rollShare && settled.rollTop == 0 && settled.rollOwed == 0)
      assert(settled.heldSplits.head.owed == 0)
      // The last hop's pool is still owed its part, and the trader pays that beside the advances already taken.
      assert(settled.finalDues.map(_._3).sum > 0)
      assert(settled.routingCost == settled.vRollAdv + settled.vLpAdv + settled.finalDues.map(_._3).sum)
      assert(BigInt(boughtBy(s1, trader, tokenA)) == settled.finalNet && auctioned(s1, scripts, tokenA) == 0L)
    }
  }

  // ── 4. Cancel, expiry, malformed cancel, CoW & no-direct-venue ──────────────────────────────

  property("Cancel (fresh, mid-route, malformed), expiry boundaries, CoW crossing, and no direct venue") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub  = makeFrVenue(bctx, ErgLit, 500L * erg, 1000L * erg, 0x84)
      val vLitA = makeFrVenue(bctx, LitA, 1000L * erg, 500L * erg, 0x88)
      val stateNoDir = initialState(bctx, height, Vector(vHub, vLitA))
      val prod0 = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "aa" * 32))

      // No direct venue listed on ERG/tokenA: the route owes its routing fee all the same, on the fraction it routed.
      val termsNoDir = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 10L * erg), LD2Chains.Step(Some(litId), 15L * erg), LD2Chains.Step(Some(tokenA), 7L * erg)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub.pool.id, vLitA.pool.id)
      )
      val chainNoDir0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, termsNoDir), bctx, 3, "cf" * 32), scripts).get

      // Also cross hop 0 against an opposing regular LIT-sell order so hop 0 is partially CoW (routedBps < 10000).
      val crossOrder = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
        LD2Orders.Terms(Some(litId), None, 10L * erg, 1L, 1000L, params.minLithosFeeErg, 0L, 0, height + 50,
          Vector(vHub.pool.id))), bctx, 4, "d0" * 32), scripts).get

      val (sc0, builtc0, stc1, pc1) = runBatch(child, scripts, stateNoDir, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chainNoDir0, crossOrder), prod0, producer, height)
      assert(builtc0.plan.crossing)
      val chainNoDir1 = LD2Chains.parse(findOutput(sc0, _.contract == scripts.chainOrder).get, scripts).get
      assert(chainNoDir1.records.head.routedBps > 0L && chainNoDir1.records.head.routedBps < 10000L,
        s"expected partial CoW routedBps, got ${chainNoDir1.records.head.routedBps}")
      assert(chainNoDir1.records.head.holdback > 0L, "hop 0's V2 pool is owed part of the routing fee with no direct venue listed")

      val (sc1, builtc1, _, _) = runBatch(child, scripts, stc1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chainNoDir1), pc1, producer, height)
      val settledNoDir = settlementOf(stc1, chainNoDir1, builtc1.plan)
      // 40 bps on the mean of the two hops' routed fractions: what crossed another trader's order pays none.
      val meanRouted = BigInt(chainNoDir1.records.head.routedBps + 10000L)
      assert(settledNoDir.routingFee == settledNoDir.grossFinal * meanRouted / 20000 * 40 / 10000)
      assert(BigInt(auctioned(sc1, scripts, tokenA)) == settledNoDir.rollOwed && settledNoDir.rollOwed > 0)

      // Cancel fresh, cancel malformed (reading R8 only), and expiry boundary (fails before expiry, passes at expiry).
      val tFund = inputAt(UTXO(contractOf(trader), erg), ctx, 7, "d1" * 32)
      accepts(trader, LD2Chains.cancel(ctx, scripts, chainNoDir0.input, contractOf(trader), Seq(tFund), trader.getAddress))
      val malformed = inputAt(UTXO(scripts.chainOrder, erg, Seq.empty, Seq(
        bytes(Array.emptyByteArray), longs(1L), longs(0L), longs(0L), ErgoValue.of(trader.getAddress.getSigmaBoolean)
      )), ctx, 8, "d2" * 32)
      accepts(trader, LD2Chains.cancel(ctx, scripts, malformed, contractOf(trader), Seq(tFund), trader.getAddress))
      assertThrows[IllegalArgumentException](LD2Chains.expire(ctx, scripts, chainNoDir0, Seq(tFund), trader.getAddress))
      val expiredChain = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
          termsNoDir.copy(expiryHeight = ctx.getHeight)), ctx, 9, "d3" * 32), scripts).get
      val anyone = inputAt(UTXO(contractOf(producer), erg), ctx, 10, "d4" * 32)
      accepts(producer, LD2Chains.expire(ctx, scripts, expiredChain, Seq(anyone), producer.getAddress))
    }
  }

  property("Midpoint fallback: hop pair with only a one-sided CL position falls back to the hop's own (amountOut, amountIn) rate") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val vHub = makeFrVenue(bctx, ErgLit, 2000L * erg, 4000L * erg, 0x90)
      val clId = idWith(0x94)
      val oneSidedCl = Position(LitA, Reserves(0L, 500L * erg, BigInt(4000L * erg), BigInt(1500L * erg)), id = clId)
      val vCl = LD2SettlementBuilder.V2Venue(
        LD2Swaps.position(inputAt(oneSidedCl.box(bctx), bctx, 1, "e1" * 32), scripts, clId).get)
      val vDir = makeLegacyN2t(bctx, tokenA, 50L * erg, 50L * erg, legacyDirectNft, feeInt = 970, txTag = "e2")
      val state0 = initialState(bctx, height, Vector(vHub, vCl, vDir))
      assert(LD2Settlement.midpoint(params, state0.entriesOnPair(litId.getBytes, tokenA.getBytes)) == (BigInt(0), BigInt(0)))
      val prod0 = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 4, "e3" * 32))

      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L, lithosExecFeeErg = params.minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = height + 100, venues = Vector(vHub.pool.id, clId, legacyDirectNft)
      )
      val chain0 = LD2Chains.parse(inputAt(
        LD2Chains.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms), bctx, 3, "e4" * 32), scripts).get

      val (s0, _, st1, p1) = runBatch(child, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(chain0), prod0, producer, height)
      val chain1 = LD2Chains.parse(findOutput(s0, _.contract == scripts.chainOrder).get, scripts).get
      assert(chain1.records.head.holdback > 0L)
      val (s1, _, st2, _) = runBatch(child, scripts, st1, guard,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA)), Seq(chain1), p1, producer, height)
      assert(st2.venuesById(vHub.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1) >
        st1.venuesById(vHub.idHex).asInstanceOf[LD2SettlementBuilder.V2Venue].pool.balances(1))
      val payout = allOutputs(s1).find(o => o.contract == contractOf(trader) && o.registers.nonEmpty).get
      assert(payout.tokens.find(_.id == tokenA).exists(_.amount >= terms.minOut))
    }
  }

  property("Suggested minimum: each output-0 venue quoted alone at full size, not the best starting rate; the public fallback holds only the minimum") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val maker    = proverWith(ctx, BigInteger.valueOf(4777L))
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)
      val amountIn = 100L * erg
      val pair     = LD2SettlementBuilder.canonicalPair(None, Some(tokenA))
      val prod     = Vector(inputAt(UTXO(contractOf(producer), 100L * erg), bctx, 4, "f0" * 32))

      // The shallow pool starts at 2.1 A per ERG and the deep one at 2.0, but the deep one returns more for 100 ERG
      val shallow  = makeLegacyN2t(bctx, tokenA, 100L * erg, 210L * erg, legacyHopNft1, feeInt = 997, txTag = "f1")
      val deep     = makeLegacyN2t(bctx, tokenA, 10000L * erg, 20000L * erg, legacyHopNft2, feeInt = 997, txTag = "f2")
      val both     = initialState(bctx, height, Vector(shallow, deep))
      val deepOnly = initialState(bctx, height, Vector(deep))
      val live     = both.venuesById.values.toSeq

      val alternatives = LD2ChainPlanner.directAlternatives(params, both.entries, live, None, Some(tokenA), amountIn)
      assert(alternatives.map(a => a.slotZero.get.idHex -> a.amountOut).toMap ==
        Map(shallow.idHex -> 104842263395L, deep.idHex -> 197431606879L))
      assert(LD2ChainPlanner.directLegs(params, both.entries, live, None, Some(tokenA), amountIn).map(_._1).contains(104842263395L))
      val best      = alternatives.map(_.amountOut).max
      val suggested = LD2ChainPlanner.suggestedMinOutput(best, 50L, Some(100L * erg))
      assert(suggested == 196444448844L)
      assert(LD2ChainPlanner.suggestedMinOutput(best, 50L, Some(197000000000L)) == 197000000000L)
      assert(LD2ChainPlanner.suggestedMinOutput(best, 0L, None) == best)

      def order(minOut: Long, fallback: Int, venues: Vector[ErgoId], tag: String) = {
        val terms = LD2Orders.Terms(None, Some(tokenA), amountIn, minOut, 5000L, params.minLithosFeeErg, 3000000L,
          fallback, height + 100, venues)
        LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
          bctx, 3, tag * 32), scripts).get
      }

      // Control: with the loose minimum the listed pair trades the shallow pool
      val (looseTx, _, _, _) = runBatch(child, scripts, both, guard, pair,
        Seq(order(100L * erg, 0, Vector(legacyHopNft1, legacyHopNft2), "f3")), prod, producer, height)
      assert(boughtBy(looseTx, trader, tokenA) == 104842263395L)

      // Naming only the deep pool does not stop the shallow one trading while both are listed: the minimum does.
      // A block listing only the deep pool fills the same order.
      val tight    = order(suggested, 0, Vector(legacyHopNft2), "f4")
      val underMin = LD2SettlementBuilder.buildBatch(bctx, scripts, both, guard, pair, Seq(tight), prod, producer.getAddress,
        height, preHeader = Some(child.preHeader))
      assert(underMin.failed.get.getMessage.contains(s"payout 104842263395 < minOut $suggested"))
      val (deepTx, _, _, _) = runBatch(child, scripts, deepOnly, guard, pair, Seq(tight), prod, producer, height)
      assert(boughtBy(deepTx, trader, tokenA) == 197431606879L)

      // A public fallback is held to the signed minimum alone: it pays exactly that and not one unit less
      val h      = ctx.getHeight
      val public = order(suggested, h - 1, Vector(legacyHopNft1, legacyHopNft2), "f5")
      val data   = Seq(inputAt(emissionBox(ctx, Seq.empty), ctx, 0, "7a" * 32), inputAt(singletonStandIn(ctx), ctx, 1, "7b" * 32))
      val in     = public.input.withCtxVar(0, ErgoValue.of(LD2Orders.ModeFallback)).withCtxVar(2, ErgoValue.of(0))
        .withCtxVar(3, ErgoValue.of(0)).withCtxVar(4, ErgoValue.of(1)).withCtxVar(5, queueVar())
      val funds  = inputAt(UTXO(contractOf(maker), erg, Seq(Token(tokenA, suggested))), ctx, 0, "f6" * 32)
      def fill(paid: Long) = buildMined(ctx, maker, Seq(in, funds),
        Seq(public.payoutBox(suggested, publicFill = true).copy(tokens = Seq(Token(tokenA, paid)))), maker.getAddress, data)
      accepts(maker, fill(suggested))
      refused("public fill one unit under the minimum", maker, fill(suggested - 1))
    }
  }
}
