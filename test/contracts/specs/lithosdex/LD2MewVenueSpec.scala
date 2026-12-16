package contracts.specs.lithosdex

import lithosdex.v2.LD2Settlement.Params
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.{LDHelpers, LDLiquidityPool}
import lithosdex.v2._
import org.ergoplatform.appkit._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._

/**
 * MewFinance token/token pools as venue kind 5, through `LD2SettlementBuilder.buildBatch` against the
 * real Mew tree and the real settlement logic:
 *  - a Mew leg beside a V2 leg and an ErgoDEX leg in one batch, naming its successor in its own CTX(0)
 *  - two Mew legs in one batch, split at equal margins, and best execution between them
 *  - arbitrage between two Mew pools
 *  - a chain through a Mew hop pays one fee tier for its one ErgoDEX hop
 *  - parsing a Mew pool box
 *  - choosing which Mew pools to list
 *  - the V1 ERG/LIT hub as a leg, spent under its own swap op
 */
class LD2MewVenueSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg    = Parameters.OneErg
  private val params = Params()
  private val tokenB = ErgoId.create("59" * 32)

  private val dexNft   = ErgoId.create("82" * 32)
  private val dexLp    = ErgoId.create("89" * 32)
  private val mewNft1  = ErgoId.create("a1" * 32)
  private val mewNft2  = ErgoId.create("a2" * 32)

  private def idWith(prefix: Int): ErgoId = ErgoId.create(f"d0$prefix%02x" + "00" * 30)

  private def stand(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  /** Kinds 0 to 5: the V2 types, ErgoDEX and V1 hub stand-ins, and the real Mew tree. */
  private def venueTypes(ctx: BlockchainContext): Vector[Array[Byte]] =
    v2(ctx).poolTypes ++ Vector(stand(ctx, "{ sigmaProp(HEIGHT > 2) }"), stand(ctx, "{ sigmaProp(HEIGHT > 3) }"),
      stand(ctx, "{ sigmaProp(HEIGHT > 4) }")).map(_.hashedPropBytes) :+ LD2Scripts.mewT2TPool.hashedPropBytes

  private def guardBlock(ctx: BlockchainContext, height: Int, lender: ErgoProver, producer: ErgoProver): LD2SettlementBuilder.GuardData = {
    val gate = v2(ctx).protocol.gate
    val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4504L)))
    LD2SettlementBuilder.GuardData(
      emission = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32),
      beacon   = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5, "74" * 32),
      config   = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
        Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32),
      holding  = inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0, "74" * 32)
    )
  }

  private def frVenue(ctx: BlockchainContext, pair: Pair, rx: Long, ry: Long, seed: Int): LD2SettlementBuilder.V2Venue = {
    val fr = FullRange(pair, Reserves(rx, ry, 0, 0), policy = HubPolicy,
      nft = idWith(seed), vault = idWith(seed + 1), provision = idWith(seed + 2))
    LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(inputAt(fr.box(ctx), ctx, 1, f"$seed%02x" * 32), v2(ctx)).get)
  }

  private def n2tVenue(ctx: BlockchainContext, token: ErgoId, ergRes: Long, tokRes: Long, nft: ErgoId,
                       tag: String): LD2SettlementBuilder.LegacyVenue = {
    val box = UTXO(stand(ctx, "{ sigmaProp(HEIGHT > 2) }"), ergRes,
      Seq(Token(nft, 1L), Token(dexLp, 1000L), Token(token, tokRes)), Seq(ErgoValue.of(997)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, tag * 32), LD2Settlement.KindErgoDexN2T).get
  }

  private def t2tVenue(ctx: BlockchainContext, tokA: ErgoId, tokB: ErgoId, resA: Long, resB: Long, nft: ErgoId,
                       tag: String): LD2SettlementBuilder.LegacyVenue = {
    val box = UTXO(stand(ctx, "{ sigmaProp(HEIGHT > 3) }"), Parameters.MinFee,
      Seq(Token(nft, 1L), Token(dexLp, 1000L), Token(tokA, resA), Token(tokB, resB)), Seq(ErgoValue.of(997)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, tag * 32), LD2Settlement.KindErgoDexT2T).get
  }

  /** A Mew pool box under the real Mew tree: tokens [NFT, LP, A, B], R4 the fee over 10,000. */
  private def mewBox(tokA: ErgoId, tokB: ErgoId, resA: Long, resB: Long, nft: ErgoId, fee: Int): UTXO =
    UTXO(LD2Scripts.mewT2TPool, Parameters.MinFee,
      Seq(Token(nft, 1L), Token(ErgoId.create("b" + nft.toString.drop(1)), Long.MaxValue - 1000L),
        Token(tokA, resA), Token(tokB, resB)), Seq(ErgoValue.of(fee)))

  private def mewVenue(ctx: BlockchainContext, tokA: ErgoId, tokB: ErgoId, resA: Long, resB: Long, nft: ErgoId,
                       tag: String, fee: Int = 9970): LD2SettlementBuilder.LegacyVenue =
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(mewBox(tokA, tokB, resA, resB, nft, fee), ctx, 0, tag * 32),
      LD2Settlement.KindMewT2T).get

  private def initialState(ctx: BlockchainContext, height: Int, venues: Vector[LD2SettlementBuilder.Venue],
                           p: Params = params,
                           types: BlockchainContext => Vector[Array[Byte]] = venueTypes): LD2SettlementBuilder.ChainState = {
    val scripts = v2(ctx)
    val sorted  = venues.sortBy(_.idHex)
    val entries = sorted.map(_.entry)
    val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
      longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(types(ctx)),
      bytes(scripts.settlementOpHashes),
      ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries, Seq.empty))),
      bytes(Array.fill[Byte](32)(0))
    )), ctx, 0, "70" * 32)
    LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singBox, scripts).get, entries,
      sorted.map(v => v.idHex -> v).toMap, Vector.empty)
  }

  private def allOutputs(signed: SignedTransaction): Vector[InputUTXO] =
    signed.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector

  /** The inputs of `tx` with their context variables, which `getInputs` drops. */
  private def inputsWithVars(tx: UnsignedTransaction): Vector[InputUTXO] =
    tx.asInstanceOf[org.ergoplatform.appkit.impl.UnsignedTransactionImpl].getBoxesToSpend.asScala.toVector.map { spent =>
      val vars = spent.extension.values.toSeq.sortBy(_._1).map { case (id, value) =>
        ContextVar.of(id, ErgoValue.fromHex(org.bouncycastle.util.encoders.Hex.toHexString(
          sigma.serialization.ValueSerializer.serialize(value))))
      }
      InputUTXO(new org.ergoplatform.appkit.impl.InputBoxImpl(spent.box), vars)
    }

  /** Each Mew input of `tx` names, in its own CTX(0), the output carrying its NFT under the Mew tree. */
  private def mewSuccessorsNamed(tx: UnsignedTransaction): Int = {
    val outs = tx.getOutputs.asScala.toVector
    val mews = inputsWithVars(tx).filter(_.contract == LD2Scripts.mewT2TPool)
    mews.foreach { in =>
      val idx = in.ctxVars.find(_.getId == 0.toByte).get.getValue.getValue.asInstanceOf[Int]
      val out = outs(idx)
      assert(out.getErgoTree.bytes.sameElements(LD2Scripts.mewT2TPool.ergoTree.bytes) &&
        out.getTokens.get(0).getId == in.tokens.head.id, s"Mew input ${in.id} names output $idx")
    }
    mews.size
  }

  private case class Setup(child: LD2CandidateContext.Child, guard: LD2SettlementBuilder.GuardData,
                           producer: ErgoProver, trader: ErgoProver, height: Int) {
    def ctx: BlockchainContext = child.context
    def funding(tag: String): Vector[InputUTXO] = Vector(inputAt(UTXO(contractOf(producer), 10L * erg), ctx, 4, tag * 32))
    def build(state: LD2SettlementBuilder.ChainState, pair: (Array[Byte], Array[Byte]), orders: Seq[LD2Orders.Fill],
              explicitLegs: Option[Vector[LD2SettlementBuilder.PlannedLeg]] = None) =
      LD2SettlementBuilder.buildBatch(ctx, v2(ctx), state, guard, pair, orders, funding("a0"), producer.getAddress,
        height, explicitLegs = explicitLegs, preHeader = Some(child.preHeader))
  }

  private def setup[A](run: Setup => A): A = withCtx { ctx =>
    val lender = miner(ctx)
    val producer = proverWith(ctx, funderSecret)
    val height = ctx.getHeight + 1
    val child = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
    run(Setup(child, guardBlock(child.context, height, lender, producer), producer, proverWith(ctx, otherSecret), height))
  }

  private def litForA(s: Setup, amount: Long, venues: Vector[ErgoId]): LD2Orders.Fill = {
    val terms = LD2Orders.Terms(Some(litId), Some(tokenA), amount, 1L, 1000L, params.minLithosFeeErg, 0L, 0,
      s.height + 50, venues)
    LD2Orders.parse(inputAt(LD2Orders.fund(v2(s.ctx), contractOf(s.trader), s.trader.getAddress.getSigmaBoolean, terms),
      s.ctx, 6, "b3" * 32), v2(s.ctx)).get
  }

  private val litAPair = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenA))

  property("A Mew leg settles beside a V2 leg and an ErgoDEX leg, naming its successor in its own CTX(0)") {
    setup { s =>
      val v2Pool = frVenue(s.ctx, LitA, 1000L * erg, 1000L * erg, 0x10)
      val mew = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, mewNft1, "a5")
      val dex = t2tVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, dexNft, "a6")
      val state = initialState(s.ctx, s.height, Vector(v2Pool, mew, dex))
      val built = s.build(state, litAPair, Seq(litForA(s, 30L * erg, Vector(v2Pool.pool.id)))).get
      assert(built.plan.legs.map(_.entry.kind.toInt).sorted == Seq(0, 3, 5), "all three venues take a share")
      assert(inputsWithVars(built.tx).head.contract != LD2Scripts.mewT2TPool, "only the ErgoDEX leg sits at input 0")
      assert(mewSuccessorsNamed(built.tx) == 1)
      val signed = accepts(s.producer, built.tx)
      val mewOut = allOutputs(signed).find(_.contract == LD2Scripts.mewT2TPool).get
      assert(mewOut.tokens(2).amount > 1000L * erg && mewOut.tokens(3).amount < 1000L * erg)
      state.advance(signed, v2(s.ctx), built.updatedEntries, built.directionsAfter).get
    }
  }

  property("An ERG/LIT batch spends the V1 hub under its swap op, CTX(0) = 0") {
    setup { s =>
      val v1Script = LithosDexSpecBase.compiled(s.ctx).liquidityPool
      val v1Types: BlockchainContext => Vector[Array[Byte]] =
        c => venueTypes(c).updated(LD2Settlement.KindV1Hub.toInt, v1Script.hashedPropBytes)
      val p = LDLiquidityPool(100L * erg, 200L * erg, 0L, 0L, LDHelpers.GENESIS_SUPPLY, LDHelpers.GENESIS_FEE_PARAMS,
        BigInt(0), BigInt(0), LithosDexSpecBase.poolNFT, litId, LithosDexSpecBase.provToken, LDHelpers.PROV_TOKEN_SUPPLY)
      val v1Box = UTXO(v1Script, p.boxValue,
        Seq(Token(p.poolNFT, 1L), Token(litId, p.tokenBalance), Token(p.provToken, p.provTokensLeft)),
        Seq(ErgoValue.of(p.liquidityReg), longs(p.feeParams.toSeq: _*), longs(p.pendingX, p.pendingY), number(p.accX),
          number(p.accY)))
      val v1 = LD2SettlementBuilder.V1HubVenue.parse(inputAt(v1Box, s.ctx, 0, "5c" * 32), litId).get
      assert(v1.input.ctxVars.isEmpty, "the listed hub carries no context variables of its own")
      val state = initialState(s.ctx, s.height, Vector(v1), types = v1Types)
      val leg = LD2SettlementBuilder.PlannedLeg(v1, sellsX = true, 2L * erg, v1.previewSwap(2L * erg, sellsX = true).get._1)
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val terms = LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 1000L, params.minLithosFeeErg, 0L, 0,
        s.height + 50, Vector(p.poolNFT))
      val order = LD2Orders.parse(inputAt(LD2Orders.fund(v2(s.ctx), contractOf(s.trader), s.trader.getAddress.getSigmaBoolean,
        terms), s.ctx, 6, "b3" * 32), v2(s.ctx)).get
      val built = s.build(state, pair, Seq(order), explicitLegs = Some(Vector(leg))).get
      val hubIn = inputsWithVars(built.tx).head
      assert(hubIn.tokens.head.id == p.poolNFT, "the hub sits at input 0")
      assert(hubIn.ctxVars.find(_.getId == 0.toByte).map(_.getValue.getValue) == Some(0.toByte))
      accepts(s.producer, built.tx)

      // Reconstruct the pre-ef97f84a spend, removing only the V1 input's swap selector.
      val inputs = inputsWithVars(built.tx)
      val outputs = built.tx.getOutputs.asScala.map(b =>
        InputUTXO(b.convertToInputWith("00" * 32, 0)).toUTXO.setCreationHeight(b.getCreationHeight))
      def rebuild(first: InputUTXO): UnsignedTransaction = TxBuilder(s.ctx)
        .setInputs((first +: inputs.tail): _*)
        .setDataInputs(built.tx.getDataInputs.asScala.map(InputUTXO(_)): _*)
        .setOutputs(outputs: _*)
        .setPreHeader(s.child.preHeader)
        .buildTx(0L, s.producer.getAddress)
      assert(rebuild(hubIn).getId == built.tx.getId)
      val missingOp = rebuild(v1.input)
      assert(rejects(s.producer, missingOp).getMessage.contains("None.get"))
    }
  }

  property("Two Mew legs share one batch at equal margins; routing only through the dearer one fails best execution") {
    setup { s =>
      val cheap = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, mewNft1, "a5")
      val dear = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, mewNft2, "a7", fee = 9900)
      val state = initialState(s.ctx, s.height, Vector(cheap, dear))
      val order = litForA(s, 20L * erg, Vector(mewNft1))
      val built = s.build(state, litAPair, Seq(order)).get
      assert(built.plan.legs.size == 2 && built.plan.legs.forall(_.entry.kind == LD2Settlement.KindMewT2T))
      val shares = built.plan.legs.map(l => new ErgoId(l.entry.id) -> l.flowX).toMap
      assert(shares(mewNft1) > shares(mewNft2), "the cheaper pool takes more")
      assert(mewSuccessorsNamed(built.tx) == 2)
      accepts(s.producer, built.tx)

      val dearOnly = LD2SettlementBuilder.PlannedLeg(dear, sellsX = true, 20L * erg, dear.previewSwap(20L * erg, sellsX = true).get._1)
      assert(s.build(state, litAPair, Seq(order), explicitLegs = Some(Vector(dearOnly))).isFailure)
    }
  }

  property("Arbitrage runs between two Mew pools, the surplus going to the rollup") {
    setup { s =>
      val low = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, mewNft1, "a5")
      val high = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1100L * erg, mewNft2, "a7")
      val state = initialState(s.ctx, s.height, Vector(low, high))
      val legs = LD2SettlementBuilder.planArbitrage(params, state.entries, Seq(low, high)).get
      assert(legs.size == 2)
      val built = s.build(state, litAPair, Seq.empty, explicitLegs = Some(legs)).get
      assert(built.plan.surplusX > 0 || built.plan.surplusY > 0)
      assert(mewSuccessorsNamed(built.tx) == 2)
      accepts(s.producer, built.tx)
    }
  }

  /**
   * ERG → tokenA through an ErgoDEX pool, then tokenA → tokenB through `hop1`, run to the payout.
   * Returns the trader's payout box and the chain's terms.
   */
  private def twoHopChain(s: Setup, hop1: LD2SettlementBuilder.LegacyVenue): (InputUTXO, LD2Chains.Terms) = {
    val scripts = v2(s.ctx)
    val dex = n2tVenue(s.ctx, tokenA, 2000L * erg, 2000L * erg, dexNft, "a6")
    val state0 = initialState(s.ctx, s.height, Vector(dex, hop1))
    val terms = LD2Chains.Terms(
      path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(tokenA), 15L * erg),
        LD2Chains.Step(Some(tokenB), 14L * erg)),
      maxDropBps = 500L,
      lithosExecFeeErg = params.minLithosFeeErg,
      lithosExecFeeLit = 0L,
      expiryHeight = s.height + 100,
      venues = Vector(dexNft, new ErgoId(hop1.entry.id))
    )
    val chain0 = LD2Chains.parse(inputAt(LD2Chains.fund(scripts, contractOf(s.trader), s.trader.getAddress.getSigmaBoolean,
      terms), s.ctx, 3, "c0" * 32), scripts).get
    def run(state: LD2SettlementBuilder.ChainState, pair: (Array[Byte], Array[Byte]), chain: LD2Chains.Chain,
            funding: Seq[InputUTXO]) = {
      val built = LD2SettlementBuilder.buildBatch(s.ctx, scripts, state, s.guard, pair, Seq(chain), funding,
        s.producer.getAddress, s.height, preHeader = Some(s.child.preHeader)).get
      val signed = accepts(s.producer, built.tx)
      (signed, state.advance(signed, scripts, built.updatedEntries, built.directionsAfter).get,
        allOutputs(signed).filter(o => o.contract == contractOf(s.producer)))
    }
    val (signed0, state1, change0) = run(state0, LD2SettlementBuilder.canonicalPair(None, Some(tokenA)), chain0, s.funding("a0"))
    val chain1 = LD2Chains.parse(allOutputs(signed0).find(_.contract == scripts.chainOrder).get, scripts).get
    assert(chain1.records.head.legacy, "the ErgoDEX hop routed, so it counts as a legacy hop")
    val (signed1, _, _) = run(state1, LD2SettlementBuilder.canonicalPair(Some(tokenA), Some(tokenB)), chain1, change0)
    val payout = allOutputs(signed1).find(o => o.contract == contractOf(s.trader) && o.registers.nonEmpty &&
      o.parseCollReg[Byte](0).sameElements(chain0.origin)).get
    (payout, terms)
  }

  property("A chain through a Mew hop pays one fee tier for its one ErgoDEX hop; an ErgoDEX second hop pays two") {
    setup { s =>
      val (viaMew, terms) = twoHopChain(s, mewVenue(s.ctx, tokenA, tokenB, 2000L * erg, 2000L * erg, mewNft1, "a5"))
      assert(viaMew.tokens.find(_.id == tokenB).exists(_.amount >= 14L * erg))
      assert(viaMew.value == terms.requiredReserveErg() - params.minLithosFeeErg, "one tier charged")
      val (viaDex, _) = twoHopChain(s, t2tVenue(s.ctx, tokenA, tokenB, 2000L * erg, 2000L * erg, mewNft1, "a5"))
      assert(viaDex.value == terms.requiredReserveErg() - 2L * params.minLithosFeeErg, "two legacy hops, two tiers")
    }
  }

  property("A Mew pool parses as kind 5 with its fee over 10,000, and only a Mew leg carries a successor index") {
    setup { s =>
      val mew = mewVenue(s.ctx, tokenA, litId, 500L * erg, 300L * erg, mewNft1, "a5")
      assert(mew.flipped && mew.entry.feeNum == 9970L && mew.entry.curX == 300L * erg && !mew.onePerTx && !mew.isV2)
      assert(mew.spentAs(3).ctxVars.exists(v => v.getId == 0.toByte && v.getValue.getValue == 3))
      assert(LD2SettlementBuilder.LegacyVenue.parse(inputAt(mewBox(litId, tokenA, erg, erg, mewNft2, 10001), s.ctx, 0),
        LD2Settlement.KindMewT2T).isFailure)
      val dex = t2tVenue(s.ctx, litId, tokenA, erg, erg, dexNft, "a6")
      assert(dex.onePerTx && dex.spentAs(3).ctxVars.isEmpty && dex.entry.feeNum == 9970L)
    }
  }

  property("Mew discovery keeps the two deepest pools of each pair, and only while the singleton names the Mew tree") {
    setup { s =>
      val shallow = mewVenue(s.ctx, litId, tokenA, 1000L * erg, 1000L * erg, mewNft1, "a5")
      val deepest = mewVenue(s.ctx, litId, tokenA, 3000L * erg, 3000L * erg, mewNft2, "a7")
      val middle  = mewVenue(s.ctx, litId, tokenA, 2000L * erg, 2000L * erg, ErgoId.create("a3" * 32), "a8")
      val other   = mewVenue(s.ctx, tokenA, tokenB, 10L * erg, 10L * erg, ErgoId.create("a4" * 32), "a9")
      val picked  = transactions.batching.lithosdex.LD2MewPools.select(Vector(shallow, deepest, middle, other).map(_ -> ()))
      assert(picked.map(_._1.idHex) == Vector(deepest, middle, other).map(_.idHex).sorted)

      val singleton = initialState(s.ctx, s.height, Vector(shallow)).singleton
      assert(transactions.batching.lithosdex.LD2MewPools.listed(singleton))
      assert(!transactions.batching.lithosdex.LD2MewPools.listed(singleton.copy(venueTypes = singleton.venueTypes.take(5))))
    }
  }
}
