package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lithosdex.LDHelpers
import lithosdex.v2._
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
import scala.util.Try

/**
 * End-to-end verification of all Step 3 client builders against the real compiled [[LD2Scripts]]
 * contracts: genesis, custody, public swaps/routes, orders, rollup fee boxes, initialization,
 * equal-marginal-rate residual splitting, multi-batch `soldList` chaining, arbitrage, and 3-of-5
 * singleton votes.
 */
class LD2SettlementBuilderSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg      = Parameters.OneErg
  private val tokenB   = ErgoId.create("58" * 32)
  private val legacyNft = ErgoId.create("69" * 32)
  private val lpNft     = ErgoId.create("68" * 32)
  private val ownerNft  = ErgoId.create("6d" * 32)

  private def script(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  private def legacyTypes(ctx: BlockchainContext): Seq[Contract] =
    Seq(script(ctx, "{ sigmaProp(HEIGHT > 2) }"), script(ctx, "{ sigmaProp(HEIGHT > 3) }"))

  private def venueTypes(ctx: BlockchainContext): Vector[Array[Byte]] =
    v2(ctx).poolTypes ++ legacyTypes(ctx).map(_.hashedPropBytes)

  private def readResource(path: String): String = {
    val resource = Source.fromResource("mockwebserver/node_responses/" + path)
    try resource.mkString finally resource.close()
  }

  private def withParent[A](digest: Array[Byte])(run: BlockchainContext => A): A = {
    val headers  = new JsonParser().parse(readResource("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = readResource("response_NodeInfo_v6.json")
    val height   = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val tip      = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    tip.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava, Seq.empty[String].asJava, true).execute(ctx => run(ctx))
  }

  private def guardBlock(ctx: BlockchainContext, height: Int, lender: ErgoProver, producer: ErgoProver)
  : LD2SettlementBuilder.GuardData = {
    val gate = v2(ctx).protocol.gate
    val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4004L)))
    val emission = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32)
    val beacon = inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(height), ctx, 5)
    val config = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
      Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32)
    val holding = inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
      Seq(longs(height, height, 0L), bytes(contractOf(producer).hashedPropBytes))).setCreationHeight(height - 1), ctx, 0)
    LD2SettlementBuilder.GuardData(emission, beacon, config, holding)
  }

  property("LD2Genesis, LD2Swaps, LD2Routes, LD2Custody and LD2Orders sign cleanly for ERG/LIT and token/token") {
    withCtx { ctx =>
      val scripts = v2(ctx)
      val user    = proverWith(ctx, funderSecret)
      val nonLithosMiner = proverWith(ctx, otherSecret)
      val height  = ctx.getHeight

      // 1. Full-range genesis (ERG/LIT) + parse + public swap + deposit + flush + claim + resize + redeem + refresh
      val poolNftIn  = inputAt(UTXO(contractOf(user), erg, Seq(Token(poolNft, 1L))), ctx, 0, "11" * 32)
      val vaultNftIn = inputAt(UTXO(contractOf(user), erg, Seq(Token(vaultNft, 1L))), ctx, 1, "12" * 32)
      val ownerNftIn = inputAt(UTXO(contractOf(user), erg, Seq(Token(ownerNft, 1L))), ctx, 2, "13" * 32)
      val fundIn     = inputAt(UTXO(contractOf(user), 200L * erg, Seq(Token(litId, 500L * erg))), ctx, 3, "14" * 32)

      val seed = LD2Genesis.FullRangeSeed(None, litId, 100L * erg, 200L * erg, Rent)
      val (genTx, ids, frScripts) = LD2Genesis.fullRange(
        ctx, scripts, poolNftIn, vaultNftIn, ownerNftIn, Seq(fundIn), contractOf(user), seed, user.getAddress
      )
      val signedGen = accepts(user, genTx)
      val genOuts   = signedGen.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector
      val liveHub   = LD2Swaps.fullRange(genOuts(0), scripts).get
      val liveVault = genOuts(1)
      val liveProv  = LD2Custody.provision(genOuts(2), frScripts, ids)
      val liveOwner = genOuts(3)
      assert(liveHub.reserves == Reserves(100L * erg, 200L * erg, 0, 0))

      // Singleton genesis + parse
      val sNftIn = inputAt(UTXO(contractOf(user), 2L * erg, Seq(Token(settlementNft, 1L))), ctx, 0, "15" * 32)
      val singTx = LD2Genesis.singleton(ctx, scripts, sNftIn, Seq.empty, LD2Settlement.Params(), venueTypes(ctx), Seq.empty, user.getAddress)
      val liveSingBox = InputUTXO(accepts(user, singTx).getOutputsToSpend.get(0))
      val liveSing = LD2SettlementBuilder.Singleton.parse(liveSingBox, scripts).get
      assert(liveSing.params == LD2Settlement.Params())

      // Public swap outside Lithos block via LD2Swaps.direct & LD2Routes
      val emBox = inputAt(emissionBox(ctx, Seq(entryOf(miner(ctx)))), ctx, 0, "16" * 32)
      val gate = LD2PublicGate(emBox, liveSingBox, Vector.empty)
      val swapFund = inputAt(UTXO(contractOf(user), 20L * erg), ctx, 1, "17" * 32)
      val directTx = LD2Swaps.direct(ctx, liveHub, 5L * erg, xIn = true, 1L, Seq(swapFund), gate,
        user.getAddress, user.getAddress).get
      val directSigned = accepts(user, directTx)
      val swappedHub = liveHub.follow(InputUTXO(directSigned.getOutputsToSpend.get(0))).get
      assert(swappedHub.balances(0) > 0L && swappedHub.balances(1) > 0L)

      // Deposit -> Flush -> Claim -> Resize -> Redeem
      val depPlan = LD2Custody.deposit(ctx, swappedHub, 100000000L, user.getAddress)
      val depFund = inputAt(UTXO(contractOf(user), depPlan.erg + erg, depPlan.tokens), ctx, 0, "18" * 32)
      val depSigned = accepts(user, depPlan.build(Seq(depFund)))
      val hubAfterDep = swappedHub.follow(InputUTXO(depSigned.getOutputsToSpend.get(0))).get

      val flushTx = LD2Custody.candidateFlush(ctx, hubAfterDep, liveVault, user.getAddress)
      val flushSigned = accepts(user, flushTx)
      val hubAfterFlush = hubAfterDep.follow(InputUTXO(flushSigned.getOutputsToSpend.get(0))).get
      val vaultAfterFlush = InputUTXO(flushSigned.getOutputsToSpend.get(1))
      assert(hubAfterFlush.balances(0) == 0L && hubAfterFlush.balances(1) == 0L)

      val claimPlan = LD2Custody.claim(ctx, frScripts, ids, vaultAfterFlush, liveProv, user.getAddress)
      val claimFund = inputAt(UTXO(contractOf(user), claimPlan.erg + erg), ctx, 4, "19" * 32)
      val claimSigned = accepts(user, claimPlan.build(Seq(liveOwner, claimFund)))
      val ownerAfterClaim = InputUTXO(claimSigned.getOutputsToSpend.get(0))
      val vaultAfterClaim = InputUTXO(claimSigned.getOutputsToSpend.get(1))
      val provAfterClaim  = LD2Custody.provision(InputUTXO(claimSigned.getOutputsToSpend.get(2)), frScripts, ids)

      val resizePlan = LD2Custody.resize(ctx, hubAfterFlush, vaultAfterClaim, provAfterClaim,
        provAfterClaim.shares + 50000000L, user.getAddress)
      val resizeFund = inputAt(UTXO(contractOf(user), resizePlan.erg + erg, resizePlan.tokens), ctx, 5, "1a" * 32)
      val resizeSigned = accepts(user, resizePlan.build(Seq(ownerAfterClaim, resizeFund)))
      val hubAfterResize   = hubAfterFlush.follow(InputUTXO(resizeSigned.getOutputsToSpend.get(0))).get
      val ownerAfterResize = InputUTXO(resizeSigned.getOutputsToSpend.get(1))
      val provAfterResize  = LD2Custody.provision(InputUTXO(resizeSigned.getOutputsToSpend.get(2)), frScripts, ids)

      val redeemPlan = LD2Custody.redeem(ctx, hubAfterResize, provAfterResize, user.getAddress)
      val redeemFund = inputAt(UTXO(contractOf(user), redeemPlan.erg + erg), ctx, 6, "1b" * 32)
      val redeemSigned = accepts(user, redeemPlan.build(Seq(ownerAfterResize, redeemFund)))
      val hubAfterRedeem = hubAfterResize.follow(InputUTXO(redeemSigned.getOutputsToSpend.get(0))).get

      // The deposit's provision is now the last: redeeming it deletes the hub and its vault
      val vaultAfterResize = InputUTXO(resizeSigned.getOutputsToSpend.get(3))
      val lastProv  = LD2Custody.provision(InputUTXO(depSigned.getOutputsToSpend.get(1)), frScripts, ids)
      val lastOwner = InputUTXO(depSigned.getOutputsToSpend.get(2))
      assert(!LD2Custody.isLastProvision(hubAfterResize) && LD2Custody.isLastProvision(hubAfterRedeem))
      assert(Try(LD2Custody.redeem(ctx, hubAfterRedeem, lastProv, user.getAddress)).isFailure)
      val (closeErg, _, closeY) = LD2Custody.closeAmounts(hubAfterRedeem, vaultAfterResize, lastProv)
      val closePlan   = LD2Custody.closePool(ctx, hubAfterRedeem, vaultAfterResize, lastProv, user.getAddress)
      val closeFund   = inputAt(UTXO(contractOf(user), closePlan.erg + erg), ctx, 7, "1d" * 32)
      val closeSigned = accepts(user, closePlan.build(Seq(lastOwner, closeFund)))
      val closeOuts   = closeSigned.getOutputsToSpend.asScala.toVector
      val closedIds   = Set(ids.poolNft, ids.vaultNft, ids.provisionToken, lastProv.ownerId)
      assert(closeOuts.forall(_.getTokens.asScala.forall(t => !closedIds.contains(t.getId))))
      assert(closeOuts.head.getValue == closeErg &&
        closeOuts.head.getTokens.asScala.map(t => t.getId -> t.getValue).toMap == Map(litId -> closeY))

      // 2. CL mint request -> clTerms -> clMint -> resize -> reconfigure -> sweep -> exit
      val clSeed = LD2Genesis.CLSeed(None, litId, Reserves(20L * erg, 40L * erg, BigInt(60L * erg), BigInt(120L * erg)),
        100000000L, ClPolicy.toVector)
      val reqBox = LD2Genesis.clRequest(scripts, clSeed, contractOf(user), user.getAddress.getSigmaBoolean, "CL1", "Test CL")
      val reqIn  = inputAt(reqBox, ctx, 0, "1c" * 32)
      val decoded = LD2Genesis.clTerms(scripts, reqIn)
      assert(decoded.seed == clSeed && decoded.name == "CL1")
      assert(LD2Genesis.clRefundContract(scripts, reqIn) == contractOf(user))
      val mintFund = inputAt(UTXO(contractOf(user), 2L * erg), ctx, 1, "1d" * 32)
      val mintSigned = accepts(user, LD2Genesis.clMint(ctx, scripts, reqIn, Seq(mintFund), clSeed,
        contractOf(user), "CL1", "Test CL", user.getAddress))
      val clOwner = InputUTXO(mintSigned.getOutputsToSpend.get(0))
      val liveCl  = LD2Swaps.position(InputUTXO(mintSigned.getOutputsToSpend.get(1)), scripts, reqIn.id).get

      // Multi-pool public route across hub + CL
      val routeLegs = LD2Routes.select(Vector(hubAfterFlush, liveCl), 6L * erg, xIn = true).get
      assert(routeLegs.size == 2)
      val routeFund = inputAt(UTXO(contractOf(user), 10L * erg), ctx, 2, "1e" * 32)
      accepts(user, LD2Routes.build(ctx, routeLegs, xIn = true, Seq(routeFund), gate, user.getAddress))

      // CL reconfigure (3 fee fields) & exit
      val reconfPlan = LD2Custody.reconfigurePosition(ctx, liveCl, BigInt(55L * erg), BigInt(110L * erg),
        Vector(9930L, 9975L, 10L), user.getAddress)
      val reconfFund = inputAt(UTXO(contractOf(user), reconfPlan.erg + erg), ctx, 3, "1f" * 32)
      val reconfSigned = accepts(user, reconfPlan.build(Seq(clOwner, reconfFund)))
      val clOwner2 = InputUTXO(reconfSigned.getOutputsToSpend.get(0))
      val liveCl2  = liveCl.follow(InputUTXO(reconfSigned.getOutputsToSpend.get(1))).get
      assert(liveCl2.policy == Vector(9930L, 9975L, 10L, ClPolicy(3), ClPolicy(4)))

      val exitPlan = LD2Custody.exitPosition(ctx, liveCl2, user.getAddress)
      val exitFund = inputAt(UTXO(contractOf(user), exitPlan.erg + erg), ctx, 4, "20" * 32)
      accepts(user, exitPlan.build(Seq(clOwner2, exitFund)))

      // 3. Orders: fund, parse, public fallback, cancel (even malformed), expire
      val oTerms = LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 1000L, Parameters.MinFee, 0L,
        fallbackHeight = height, expiryHeight = height + 100, venues = Vector(ids.poolNft))
      val oIn = inputAt(LD2Orders.fund(scripts, contractOf(user), user.getAddress.getSigmaBoolean, oTerms), ctx, 0, "21" * 32)
      val parsedOrder = LD2Orders.parse(oIn, scripts).get
      assert(parsedOrder.terms == oTerms)

      val fbFund = inputAt(UTXO(contractOf(user), erg), ctx, 2, "22" * 32)
      accepts(user, LD2Orders.publicFallback(ctx, parsedOrder, hubAfterFlush, gate, Seq(fbFund), user.getAddress).get)

      // Cancel works even on a malformed order box holding only R8
      val malformedOrder = inputAt(UTXO(scripts.order, erg, Seq.empty,
        Seq(bytes(Array.emptyByteArray), byteColls(Seq.empty), longs(0L),
          ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(Array.emptyByteArray)),
          ErgoValue.of(user.getAddress.getSigmaBoolean))), ctx, 0, "23" * 32)
      val cancelFund = inputAt(UTXO(contractOf(user), erg), ctx, 1, "24" * 32)
      accepts(user, LD2Orders.cancel(ctx, malformedOrder, contractOf(user), Seq(cancelFund), user.getAddress))

      // 4. Token/token full-range genesis + parse + canonical pair flipping
      val t2tSeed = LD2Genesis.FullRangeSeed(Some(tokenB), tokenA, 50L * erg, 100L * erg, Rent)
      val p2In = inputAt(UTXO(contractOf(user), erg, Seq(Token(pairPoolNft, 1L))), ctx, 0, "25" * 32)
      val v2In = inputAt(UTXO(contractOf(user), erg, Seq(Token(pairVaultNft, 1L))), ctx, 1, "26" * 32)
      val o2In = inputAt(UTXO(contractOf(user), erg, Seq(Token(ErgoId.create("6e" * 32), 1L))), ctx, 2, "27" * 32)
      val f2In = inputAt(UTXO(contractOf(user), 10L * erg, Seq(Token(tokenB, 60L * erg), Token(tokenA, 120L * erg))), ctx, 3, "28" * 32)
      val (t2tTx, _, _) = LD2Genesis.fullRange(ctx, scripts, p2In, v2In, o2In, Seq(f2In), contractOf(user), t2tSeed, user.getAddress)
      val t2tHub = LD2Swaps.fullRange(InputUTXO(accepts(user, t2tTx).getOutputsToSpend.get(0)), scripts).get
      // tokenB ("58"*32) > tokenA ("57"*32), so native (tokenB, tokenA) flips to canonical (tokenA, tokenB)!
      assert(t2tHub.canonicalFlipped)
      val (cx, cy) = t2tHub.canonicalPair
      assert(LD2Settlement.canonical(cx, cy) && cx.sameElements(tokenA.getBytes) && cy.sameElements(tokenB.getBytes))
      assert(t2tHub.toEntry.prevX == 100L * erg && t2tHub.toEntry.prevY == 50L * erg)
    }
  }

  property("LD2SettlementBuilder initializes, splits at equal margins, chains multi-batch soldList, and plans arb") {
    val (seedBoxes, tree) = withCtx { ctx =>
      val scripts = v2(ctx)
      val hubErgLit = FullRange(ErgLit, Reserves(500L * erg, 1000L * erg, 0, 0))
      val cl1 = Position(ErgLit, Reserves(80L * erg, 160L * erg, BigInt(240L * erg), BigInt(480L * erg)), id = positionId)
      val cl2 = Position(ErgLit, Reserves(40L * erg, 80L * erg, BigInt(120L * erg), BigInt(240L * erg)), id = ErgoId.create("6b" * 32))
      // Pair 2: ERG / tokenA
      val hubErgA = FullRange(Pair(None, tokenA), Reserves(300L * erg, 600L * erg, 0, 0),
        nft = pairPoolNft, vault = pairVaultNft, provision = pairProvToken)
      // ErgoDEX pool on ERG / LIT slightly better than hub to exercise single-ErgoDEX water-filling
      val dexErgLit = UTXO(legacyTypes(ctx).head, 200L * erg,
        Seq(Token(legacyNft, 1L), Token(lpNft, 1000L), Token(litId, 401L * erg)), Seq(ErgoValue.of(997)))

      val raw = Seq(
        inputAt(hubErgLit.box(ctx), ctx, 0, "a1" * 32),
        inputAt(cl1.box(ctx), ctx, 1, "a2" * 32),
        inputAt(cl2.box(ctx), ctx, 2, "a3" * 32),
        inputAt(hubErgA.box(ctx), ctx, 3, "a4" * 32),
        inputAt(dexErgLit, ctx, 4, "a5" * 32)
      )
      (raw, treeWith(raw.map(in => in.id.getBytes -> in.bytes)))
    }
    val digest = tree.digest

    withParent(digest) { parentCtx =>
      val scripts  = v2(parentCtx)
      val lender   = miner(parentCtx)
      val producer = proverWith(parentCtx, funderSecret)
      val trader   = proverWith(parentCtx, otherSecret)
      val height   = parentCtx.getHeight + 1
      val child    = LD2CandidateContext.child(parentCtx, height, lender.getAddress.getPublicKeyGE)
      val ctx      = child.context
      val guard    = guardBlock(ctx, height, lender, producer)

      val venues: Vector[LD2SettlementBuilder.Venue] = Vector(
        LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(seedBoxes(0), scripts).get),
        LD2SettlementBuilder.V2Venue(LD2Swaps.position(seedBoxes(1), scripts, positionId).get),
        LD2SettlementBuilder.V2Venue(LD2Swaps.position(seedBoxes(2), scripts, ErgoId.create("6b" * 32)).get),
        LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(seedBoxes(3), scripts).get),
        LD2SettlementBuilder.LegacyVenue.parse(seedBoxes(4), LD2Settlement.KindErgoDexN2T).get
      ).sortBy(_.idHex)

      val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "b0" * 32)
      val sing = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
      val prodIn = inputAt(UTXO(contractOf(producer), 10L * erg), ctx, 1, "b1" * 32)

      // 1. Initialization
      val proof = tree.lookUp(venues.map(_.input.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      val (initTx, initEntries) = LD2SettlementBuilder.initialize(
        ctx, scripts, sing, guard, venues, proof, Seq(prodIn), producer.getAddress, height, Some(child.preHeader)
      ).get
      val signedInit = accepts(producer, initTx)
      val state0 = LD2SettlementBuilder.ChainState(sing, initEntries, venues.map(v => v.idHex -> v).toMap, Vector.empty)
        .advance(signedInit, scripts, initEntries, Vector.empty).get
      val prodAfterInit = InputUTXO(signedInit.getOutputsToSpend.get(1))

      // 2. Batch on ERG/LIT: CoW + equal-margin residual split across hub + CLs + ErgoDEX; the rollup's
      //    LIT leaves in a fee auction and the block's direction list records ERG.
      val minFee = LD2Settlement.Params().minLithosFeeErg
      def ergLitTerms(sellsErg: Boolean, amount: Long, venues: Vector[ErgoId]) =
        LD2Orders.Terms(if (sellsErg) None else Some(litId), if (sellsErg) Some(litId) else None, amount, 1L, 1000L,
          minFee, 0L, 0, height + 50, venues)
      def fundedOrder(terms: LD2Orders.Terms, index: Int, tx: String) =
        LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
          ctx, index, tx * 32), scripts).get
      val pairLit = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val o1 = fundedOrder(ergLitTerms(sellsErg = true, 20L * erg, Vector(poolNft, positionId)), 6, "b3")
      val o2 = fundedOrder(ergLitTerms(sellsErg = false, 10L * erg, Vector(poolNft)), 7, "b4")
      val lowFee = fundedOrder(ergLitTerms(sellsErg = true, 2L * erg, Vector(poolNft)).copy(lithosExecFeeErg = minFee - 1), 8, "b5")
      assert(!lowFee.settles(LD2Settlement.Params(), state0.entries))
      assert(LD2SettlementBuilder.buildBatch(ctx, scripts, state0, guard, pairLit, Seq(lowFee), Seq(prodAfterInit),
        producer.getAddress, height, preHeader = Some(child.preHeader)).isFailure)

      val batch1 = LD2SettlementBuilder.buildBatch(
        ctx, scripts, state0, guard, pairLit, Seq(o1, o2), Seq(prodAfterInit), producer.getAddress, height,
        preHeader = Some(child.preHeader)
      ).get
      assert(batch1.plan.crossX > 0 && batch1.plan.residualX > 0)
      val ergWay = LD2Settlement.direction(LD2Settlement.ErgId, litId.getBytes, residualInX = true)
      assert(batch1.directionsAfter.map(_.toSeq) == Seq(ergWay.toSeq))
      val signedB1 = accepts(producer, batch1.tx)

      // The fee boxes hold ERG alone; each of the rollup's tokens sits in one auction holding the
      // minimum box value, at the terms the logic pins.
      val outs = signedB1.getOutputsToSpend.asScala.map(InputUTXO(_))
      assert(outs.filter(_.contract == scripts.rollupFeeBox).forall(_.tokens.isEmpty))
      val auctions = outs.filter(_.contract == scripts.feeAuction).map(LD2FeeAuctions.parse(_, scripts).get)
      assert(auctions.map(_.token.id) == Seq(litId))
      assert(auctions.forall(a => a.input.value >= Parameters.MinFee && a.input.value < 2L * Parameters.MinFee))
      assert(auctions.head.startHeight == height.toLong && auctions.head.priceAt(height).isEmpty)

      val state1 = state0.advance(signedB1, scripts, batch1.updatedEntries, batch1.directionsAfter).get
      def producerChange(signed: SignedTransaction) = signed.getOutputsToSpend.asScala.map(InputUTXO(_))
        .find(b => b.contract == contractOf(producer) && b.registers.isEmpty && b.tokens.isEmpty).get
      val prodAfterB1 = producerChange(signedB1)

      // 3. A LIT seller alone would route the other way and close the sandwich: the builder refuses it.
      val reverse = fundedOrder(ergLitTerms(sellsErg = false, 5L * erg, Vector(poolNft)), 9, "b6")
      assert(LD2SettlementBuilder.buildBatch(ctx, scripts, state1, guard, pairLit, Seq(reverse), Seq(prodAfterB1),
        producer.getAddress, height, preHeader = Some(child.preHeader)).isFailure)
      // Another ERG seller follows the block's direction and settles.
      val follow = fundedOrder(ergLitTerms(sellsErg = true, 2L * erg, Vector(poolNft)), 10, "b7")
      val batch2 = LD2SettlementBuilder.buildBatch(ctx, scripts, state1, guard, pairLit, Seq(follow), Seq(prodAfterB1),
        producer.getAddress, height, preHeader = Some(child.preHeader)).get
      assert(batch2.directionsAfter.map(_.toSeq) == Seq(ergWay.toSeq))
      accepts(producer, batch2.tx)

      // 4. Pure arbitrage planning when a CL position sits off-market
      val cheapCl = Position(ErgLit, Reserves(10L * erg, 26L * erg, BigInt(30L * erg), BigInt(78L * erg)), id = positionId)
      val vHub = LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(seedBoxes(0), scripts).get)
      val vCheap = LD2SettlementBuilder.V2Venue(LD2Swaps.position(inputAt(cheapCl.box(ctx), ctx, 9, "b6" * 32), scripts, positionId).get)
      val arbLegs = LD2SettlementBuilder.planArbitrage(LD2Settlement.Params(), Seq(vHub.entry, vCheap.entry), Seq(vHub, vCheap)).get
      assert(arbLegs.size == 2)
      val arbPlan = LD2Settlement.batch(LD2Settlement.Params(), Seq(vHub.entry, vCheap.entry), 0, 0, arbLegs.map(_.toSettlementLeg))
      assert(arbPlan.surplusX > 0 && arbPlan.lpArbX > 0)

      // 5. Multi-venue arbitrage across 3 venues (H10-12c): two off-market CL positions on the same
      //    side against the hub capture strictly more surplus than any 2-venue pair and sign cleanly.
      val clId2 = ErgoId.create("6b" * 32)
      val cheapCl2 = Position(ErgLit, Reserves(12L * erg, 32L * erg, BigInt(36L * erg), BigInt(96L * erg)), id = clId2)
      val vCheap2 = LD2SettlementBuilder.V2Venue(LD2Swaps.position(inputAt(cheapCl2.box(ctx), ctx, 10, "b9" * 32), scripts, clId2).get)
      val threeVenues = Vector(vHub, vCheap, vCheap2).sortBy(_.idHex)
      val threeEntries = threeVenues.map(_.entry)
      val multiLegs = LD2SettlementBuilder.planArbitrage(LD2Settlement.Params(), threeEntries, threeVenues).get
      assert(multiLegs.size == 3)
      val multiSurplus = -multiLegs.map(_.toSettlementLeg.flowX).sum
      val bestTwoSurplus = Seq(Seq(vHub, vCheap), Seq(vHub, vCheap2), Seq(vCheap, vCheap2)).flatMap { pair =>
        LD2SettlementBuilder.planArbitrage(LD2Settlement.Params(), threeEntries, pair)
          .map(ls => -ls.map(_.toSettlementLeg.flowX).sum)
      }.foldLeft(BigInt(0))(_ max _)
      assert(multiSurplus > bestTwoSurplus, s"3-venue surplus $multiSurplus did not beat 2-venue $bestTwoSurplus")

      val multiSingBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(threeEntries))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "ba" * 32)
      val multiState = LD2SettlementBuilder.ChainState(
        LD2SettlementBuilder.Singleton.parse(multiSingBox, scripts).get,
        threeEntries,
        threeVenues.map(v => v.idHex -> v).toMap,
        Vector.empty
      )
      val multiBatch = LD2SettlementBuilder.buildBatch(
        ctx, scripts, multiState, guard, pairLit, Seq.empty, Seq(prodIn), producer.getAddress, height,
        explicitLegs = Some(multiLegs), preHeader = Some(child.preHeader)
      ).get
      accepts(producer, multiBatch.tx)

      // 6. A CL position whose range ends inside its gap to the hub is emptied of ERG.
      val lastErg  = erg + 13L
      val endingCl = Position(ErgLit, Reserves(lastErg, 900L * erg, BigInt(1000L * erg), BigInt(1043L * erg)), id = clId2)
      val vEnding  = LD2SettlementBuilder.V2Venue(LD2Swaps.position(inputAt(endingCl.box(ctx), ctx, 10, "bb" * 32), scripts, clId2).get)
      assert(LD2Settlement.bandAbove(vHub.entry, vEnding.entry))
      val endVenues  = Vector(vHub, vEnding).sortBy(_.idHex)
      val endEntries = endVenues.map(_.entry)
      val endLegs    = LD2SettlementBuilder.planArbitrage(LD2Settlement.Params(), endEntries, endVenues).get
      assert(vEnding.previewSwap(endLegs.find(_.venue.idHex == vEnding.idHex).get.amountIn, sellsX = false).get._2 == 0L)
      val endSingBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(endEntries))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "bc" * 32)
      val endBatch = LD2SettlementBuilder.buildBatch(ctx, scripts,
        LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(endSingBox, scripts).get, endEntries,
          endVenues.map(v => v.idHex -> v).toMap, Vector.empty),
        guard, pairLit, Seq.empty, Seq(prodIn), producer.getAddress, height,
        explicitLegs = Some(endLegs), preHeader = Some(child.preHeader)).get
      accepts(producer, endBatch.tx)
    }
  }

  property("LD2SettlementBuilder builds valid 3-of-5 singleton votes: exclusions, recordVote and enactVote") {
    withCtx { ctx =>
      val scripts = v2(ctx)
      val voter   = proverWith(ctx, funderSecret)
      val height  = ctx.getHeight
      val votesIn = Seq(inputAt(UTXO(contractOf(voter), erg, Seq(Token(voteToken, 3L))), ctx, 1, "c1" * 32))
      val fundIn  = Seq(inputAt(UTXO(contractOf(voter), 2L * erg), ctx, 2, "c2" * 32))
      val sing0Box = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(ctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(0), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "c0" * 32)
      val sing0 = LD2SettlementBuilder.Singleton.parse(sing0Box, scripts).get

      // 1. Immediate exclusion list vote
      val exclHash = Array.fill[Byte](32)(9)
      val exclTx = LD2SettlementBuilder.voteExclusions(ctx, scripts, sing0, votesIn, Seq(exclHash), fundIn, voter.getAddress)
      val exclSigned = accepts(voter, exclTx)
      val sing1 = LD2SettlementBuilder.Singleton.parse(InputUTXO(exclSigned.getOutputsToSpend.get(0)), scripts).get
      assert(sing1.exclusions.size == 1 && sing1.exclusions.head.sameElements(exclHash))

      // 2. Record a parameter change with voteChange and pendingR7
      val nextParams = LD2Settlement.Params(bestExecutionBps = 15L, chainLegacyTargetBps = 15L, chainAllV2TargetBps = 45L).toSeq
      val recTx = LD2SettlementBuilder.recordVote(
        ctx, scripts, sing1, votesIn, scripts.settlement, nextParams, sing1.venueTypes, sing1.opHashes, fundIn, voter.getAddress
      )
      val recSigned = accepts(voter, recTx)
      val sing2 = LD2SettlementBuilder.Singleton.parse(InputUTXO(recSigned.getOutputsToSpend.get(0)), scripts).get
      assert(sing2.pendingVote.exists(_._2 == height.toLong))

      // 3. Enact after VoteDelay (2,160 blocks); refused 1 block early
      val enactHeight = height + LD2Settlement.VoteDelay
      val earlyCtx = org.mockito.Mockito.spy(ctx)
      org.mockito.Mockito.when(earlyCtx.getHeight).thenReturn(enactHeight - 1)
      assertThrows[IllegalArgumentException](
        LD2SettlementBuilder.enactVote(earlyCtx, scripts, sing2, votesIn, scripts.settlement,
          nextParams, sing2.venueTypes, sing2.opHashes, fundIn, voter.getAddress)
      )

      // Construct an enact tx using a real pending record recorded VoteDelay blocks in the past
      val pastR7 = LD2Settlement.pendingR7(
        sing2.opHashes,
        LD2Settlement.voteChange(scripts.settlement.propBytes, nextParams, sing2.venueTypes, sing2.opHashes),
        height - LD2Settlement.VoteDelay
      )
      val pastSingBox = inputAt(sing0Box.toUTXO.withRegNum(7, bytes(pastR7)), ctx, 0, "c3" * 32)
      val pastSing = LD2SettlementBuilder.Singleton.parse(pastSingBox, scripts).get
      val enactTx = LD2SettlementBuilder.enactVote(
        ctx, scripts, pastSing, votesIn, scripts.settlement, nextParams, pastSing.venueTypes, pastSing.opHashes,
        fundIn, voter.getAddress
      )
      val enactedSing = LD2SettlementBuilder.Singleton.parse(InputUTXO(accepts(voter, enactTx).getOutputsToSpend.get(0)), scripts).get
      assert(enactedSing.params.bestExecutionBps == 15L && enactedSing.pendingVote.isEmpty)
      // The routing fee rates are the last two of 18 parameters, and a vote moves them like any other.
      assert(enactedSing.params.toSeq == nextParams && nextParams.size == 18 && nextParams.takeRight(2) == Seq(15L, 45L))
      // A singleton holding fewer parameters is refused rather than read with the missing ones guessed.
      val short = inputAt(sing0Box.toUTXO.withRegNum(4, longs(nextParams.take(16): _*)), ctx, 0, "c4" * 32)
      assert(LD2SettlementBuilder.Singleton.parse(short, scripts).isFailure)
    }
  }

  property("LD2SettlementBuilder mirrors A14 buy-LIT disablement and parameter-6 clamping against real LD2_SettlementLogic") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val hubIn   = inputAt(FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0)).box(bctx), bctx, 1, "d1" * 32)
      val vHub    = LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(hubIn, scripts).get)
      val entries = Vector(vHub.entry)
      val pairLit = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val prodIn  = inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 2, "d2" * 32)

      def runWith(p: LD2Settlement.Params, tag: String): SignedTransaction = {
        val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
          longs(p.toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(bctx)),
          bytes(scripts.settlementOpHashes),
          ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries))),
          bytes(Array.fill[Byte](32)(0)))), bctx, 0, tag * 32)
        val state = LD2SettlementBuilder.ChainState(
          LD2SettlementBuilder.Singleton.parse(singBox, scripts).get,
          entries,
          Map(vHub.idHex -> vHub),
          Vector.empty
        )
        val terms = LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 1000L, p.minLithosFeeErg, 0L, 0, height + 50, Vector(poolNft))
        val ord = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
          bctx, 3, (tag.head.toString + "9") * 32), scripts).get
        val built = LD2SettlementBuilder.buildBatch(
          bctx, scripts, state, guard, pairLit, Seq(ord), Seq(prodIn), producer.getAddress, height,
          preHeader = Some(child.preHeader)
        ).get
        accepts(producer, built.tx)
      }

      val pDisabled = LD2Settlement.Params(buyLitErg = 0L)
      val signedOff = runWith(pDisabled, "d3")
      val outsOff = signedOff.getOutputsToSpend.asScala.map(InputUTXO(_))
      assert(outsOff.forall(_.contract != scripts.buyLit))
      assert(outsOff.filter(_.contract == scripts.rollupFeeBox).map(_.value).sum == pDisabled.minLithosFeeErg)

      val pOver = LD2Settlement.Params(buyLitErg = 30000000L)
      val signedOver = runWith(pOver, "d4")
      val outsOver = signedOver.getOutputsToSpend.asScala.map(InputUTXO(_))
      val buyLitBoxes = outsOver.filter(_.contract == scripts.buyLit)
      assert(buyLitBoxes.size == 1 && buyLitBoxes.head.value == pOver.minLithosFeeErg)
      assert(outsOver.forall(_.contract != scripts.rollupFeeBox))
    }
  }

  property("LD2Streams funds, fills a chunk and a last chunk through buildBatch, cancels and expires") {
    withCtx { ctx =>
      val scripts  = v2(ctx)
      val lender   = miner(ctx)
      val producer = proverWith(ctx, funderSecret)
      val trader   = proverWith(ctx, otherSecret)
      val height   = ctx.getHeight + 1
      val child    = LD2CandidateContext.child(ctx, height, lender.getAddress.getPublicKeyGE)
      val bctx     = child.context
      val guard    = guardBlock(bctx, height, lender, producer)

      val hubIn   = inputAt(FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0)).box(bctx), bctx, 1, "e1" * 32)
      val vHub    = LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(hubIn, scripts).get)
      val entries = Vector(vHub.entry)
      val pairLit = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val prodIn  = inputAt(UTXO(contractOf(producer), 10L * erg), bctx, 2, "e2" * 32)
      val singBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(venueTypes(bctx)),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries))),
        bytes(Array.fill[Byte](32)(0)))), bctx, 0, "e0" * 32)
      val state = LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singBox, scripts).get, entries,
        Map(vHub.idHex -> vHub), Vector.empty)

      val minFee = LD2Settlement.Params().minLithosFeeErg
      def streamOf(terms: LD2Streams.Terms, index: Int, tx: String): LD2Streams.Stream =
        LD2Streams.parse(inputAt(LD2Streams.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
          bctx, index, tx * 32), scripts).get

      // Two chunks of 1 ERG, three blocks apart, and the last chunk of a LIT seller's stream buying ERG.
      val ergTerms = LD2Streams.Terms(None, Some(litId), erg, 1L, 1000L, minFee, 0L, chunksLeft = 2,
        nextFillHeight = height, minInterval = 3, expiryHeight = height + 100, venues = Vector(poolNft))
      val litTerms = LD2Streams.Terms(Some(litId), None, erg / 2, Parameters.MinFee, 1000L, minFee, 0L, chunksLeft = 1,
        nextFillHeight = height - 5, minInterval = 1, expiryHeight = height + 100, venues = Vector(poolNft))
      val ergStream = streamOf(ergTerms, 3, "e3")
      val litStream = streamOf(litTerms, 4, "e4")
      assert(ergStream.input.value == 2L * (erg + minFee + LD2Streams.PayoutBoxErg) + LD2Streams.PayoutBoxErg)
      assert(ergStream.stream == ergTerms && ergStream.origin.sameElements(ergStream.input.id.getBytes))
      assert(!ergStream.fillableAt(height - 1) && ergStream.fillableAt(height) && !ergStream.fillableAt(height + 100))

      val built = LD2SettlementBuilder.buildBatch(bctx, scripts, state, guard, pairLit, Seq(ergStream, litStream), Seq(prodIn),
        producer.getAddress, height, preHeader = Some(child.preHeader)).get
      assert(built.plan.crossing)
      val outs = accepts(producer, built.tx).getOutputsToSpend.asScala.map(InputUTXO(_)).toVector
      def tagged(origin: Array[Byte]) = outs.filter(o => o.contract == contractOf(trader) && o.registers.nonEmpty &&
        o.parseCollReg[Byte](0).sameElements(origin))

      // The ERG seller's payout holds its LIT and 0.001 ERG; its successor one chunk less, three blocks on.
      val ergPayout = tagged(ergStream.origin)
      assert(ergPayout.size == 1 && ergPayout.head.value == LD2Streams.PayoutBoxErg &&
        ergPayout.head.tokens.map(_.amount).sum.toLong == built.plan.owedFor(BigInt(erg), sellsX = true))
      val next = LD2Streams.parse(outs.find(_.contract == scripts.streamOrder).get, scripts).get
      assert(next.stream == ergTerms.next(height) && next.origin.sameElements(ergStream.origin))
      assert(next.input.value == ergStream.input.value - ergTerms.chunkErg && !next.fillableAt(height))
      assert(LD2SettlementBuilder.buildBatch(bctx, scripts, state, guard, pairLit, Seq(next), Seq(prodIn),
        producer.getAddress, height, preHeader = Some(child.preHeader)).isFailure)

      // The LIT seller's last chunk: a payout of the ERG it bought alone, and a refund of the rest.
      val litBoxes = tagged(litStream.origin).sortBy(_.value)
      val owedErg = built.plan.owedFor(BigInt(erg / 2), sellsX = false).toLong
      assert(litBoxes.map(_.value) == Seq(owedErg, litStream.input.value - litTerms.chunkErg).sorted)
      assert(litBoxes.forall(_.tokens.isEmpty))

      // Cancel returns everything, even from a malformed stream; expiry is open to anyone.
      val fundIn = inputAt(UTXO(contractOf(trader), erg), ctx, 5, "e5" * 32)
      accepts(trader, LD2Streams.cancel(ctx, next.input, contractOf(trader), Seq(fundIn), trader.getAddress))
      val malformed = inputAt(UTXO(scripts.streamOrder, erg, Seq.empty, Seq(bytes(Array.emptyByteArray), longs(1L),
        longs(0L), longs(0L), ErgoValue.of(trader.getAddress.getSigmaBoolean))), ctx, 6, "e6" * 32)
      accepts(trader, LD2Streams.cancel(ctx, malformed, contractOf(trader), Seq(fundIn), trader.getAddress))
      val lapsed = LD2Streams.parse(inputAt(LD2Streams.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
        ergTerms.copy(nextFillHeight = 0, expiryHeight = ctx.getHeight)), ctx, 7, "e7" * 32), scripts).get
      val anyone = inputAt(UTXO(contractOf(producer), erg), ctx, 8, "e8" * 32)
      accepts(producer, LD2Streams.expire(ctx, lapsed, Seq(anyone), producer.getAddress))
      assertThrows[IllegalArgumentException](LD2Streams.expire(ctx, ergStream, Seq(anyone), producer.getAddress))
    }
  }
}
