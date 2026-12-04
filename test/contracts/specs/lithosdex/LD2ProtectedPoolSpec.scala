package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2Contracts, LD2Orders, LD2RollupFees, LD2Swaps}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.impl.{BlockchainContextImpl, InputBoxImpl, UnsignedTransactionImpl}
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.UnsignedErgoLikeTransaction
import org.ergoplatform.sdk.ExtendedInputBox
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import sigma.ast.IntConstant
import transactions.batching.lithosdex.LD2CandidateArbitrage
import transactions.candidate.CandidateBudget
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.io.Source

class LD2ProtectedPoolSpec extends AnyPropSpec with LithosDexSpecBase {
  import LithosDexSpecBase.{poolNFT, tokenY}

  private val poolId = ErgoId.create("14" * 32)
  private val vaultId = ErgoId.create("15" * 32)
  private val provisions = ErgoId.create("16" * 32)
  private val configNft = ErgoId.create("17" * 32)
  private val collat = ErgoId.create("18" * 32)
  private val rent = 2L * Parameters.OneErg
  private val realX = 100L * Parameters.OneErg
  private val realY = 200L * Parameters.OneErg
  private val policy = Array(9955L, 9955L, 15L, 150L, 7500L, 6000L, 1000L, 200L, 500L)

  private def bytes(v: Array[Byte]) = ErgoValue.of(Colls.fromArray(v), scalaByteType)
  private def longs(v: Long*) = ErgoValue.of(Colls.fromArray(v.toArray), scalaLongType)
  private def number(v: BigInt) = ErgoValue.of(v.bigInteger)
  private def pairs(v: (Int, Int)*) = ErgoValue.of(Colls.fromArray(v.toArray), ErgoType.pairType(scalaIntType, scalaIntType))

  private def hubBox(guard: Contract, height: Long = 0L, phase: Long = 0L, bid: Long = 0L,
                     producer: Array[Byte] = Array.emptyByteArray): UTXO =
    UTXO(guard, realX + rent, Seq(Token(poolId, 1L), Token(tokenY, realY), Token(provisions, 100L)),
      Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY), longs(policy: _*), longs(0L, 0L, rent),
        ErgoValue.pairOf(number(0), number(0)), ErgoValue.pairOf(longs(height, phase, bid), bytes(producer))))

  private def readResource(path: String): String = {
    val resource = Source.fromResource("mockwebserver/node_responses/" + path)
    try resource.mkString finally resource.close()
  }

  private def withParent[A](digest: Array[Byte])(run: BlockchainContext => A): A = {
    val headers = new JsonParser().parse(readResource("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = readResource("response_NodeInfo_v6.json")
    val height = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val parent = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    parent.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava,
      Seq.empty[String].asJava, true).execute(ctx => run(ctx))
  }

  private def buildProtected(ctx: BlockchainContext, inputs: Seq[InputUTXO], outputs: Seq[UTXO],
                             change: Address, data: Seq[InputUTXO]): UnsignedTransaction = {
    val candidate = LD2CandidateContext.child(ctx, ctx.getHeight + 1, change.getPublicKeyGE)
    TxBuilder(candidate.context).setInputs(inputs: _*).setOutputs(outputs: _*).setDataInputs(data: _*).setPreHeader(candidate.preHeader)
      .buildTx(Parameters.MinFee, change)
  }

  private def protectedHub(ctx: BlockchainContext): (LD2Contracts.Hub, Contract) = {
    val gate = ScriptGenerator.mkSigTrue(ctx)
    val config = LD2Contracts.ProtectedConfig(configNft, collat, gate, poolNFT, poolContract(ctx))
    (new LD2Contracts.Hub(poolId, vaultId, provisions, tokenY, ctx.getNetworkType, Some(config)), gate)
  }

  private def legacyContracts(ctx: BlockchainContext): LDContracts =
    LDContracts(ctx, poolNFT, LithosDexSpecBase.vaultNFT, LithosDexSpecBase.provToken)

  property("Opening proves the parent box, authentic beacon and sibling holding box before charging the bid") {
    withCtx { ctx =>
      val (hub, gate) = protectedHub(ctx)
      val start = inputAt(hubBox(hub.pool.guard), ctx, 0)
      val tree = treeWith(Seq(start.id.getBytes -> start.bytes))
      val proof = tree.lookUp(start.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      withParent(tree.digest) { live =>
        val owner = user(live)
        val producer = contractOf(owner)
        val holdingScript = contractOf(proverWith(live, otherSecret))
        val height = live.getHeight + 1
        val holdingRegs = Seq.fill(3)(ErgoValue.of(0L)) ++ Seq(longs(height, height, 0L), bytes(producer.hashedPropBytes))
        val holding = UTXO(holdingScript, Parameters.OneErg, registers = holdingRegs).setCreationHeight(height - 1)
        val emission = UTXO(gate, Parameters.OneErg, Seq(Token(configNft, 1L)),
          Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes))
        val beacon = UTXO(gate, Parameters.OneErg, Seq(Token(collat, 1L))).setCreationHeight(height)
        val configBox = inputAt(emission, live, 9)
        val beaconBox = inputAt(beacon, live, 5)
        val holdingBox = inputAt(holding, live, 6)
        val winning = 4000000L
        val opener = inputAt(UTXO(producer, 5L * Parameters.OneErg, Seq(Token(tokenY, Parameters.OneErg))), live, 1)
          .withCtxVar(3, ErgoValue.of(winning))
        val matchVolume = LD2Swaps.Matched(100000000L, 200000000L)
        val opening = LD2Swaps.Opening(height, proof, 0, 1, 2, 1, producer, winning, 1, matched = matchVolume)
        val plan = LD2Swaps.hub(start, hub).get.open(0L, xIn = true, 0L, 0, opening).get
        val nextPool = plan.successor
        nextPool.value shouldBe start.value + 3150000L
        nextPool.tokens(1).amount shouldBe realY + 300000L
        val reward = UTXO(hub.pool.rollupFee, 1075000L, Seq(Token(tokenY, 150000L)),
          registers = Seq(bytes(start.id.getBytes)))
        val open = plan.input
        val data = Seq(beaconBox, configBox, holdingBox)
        val signed = withClue("Open with fee receipt. ") {
          accepts(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress, data))
        }
        rejectsAtSigning(owner, buildProtected(live, Seq(open, opener),
          Seq(nextPool, reward.setContract(producer)), owner.getAddress, data))
        val wrongBid = opener.setCtxVars(ContextVar.of(3.toByte, ErgoValue.of(winning - 1L)))
        rejectsAtSigning(owner, buildProtected(live, Seq(open, wrongBid), Seq(nextPool, reward), owner.getAddress, data))
        val otherHolding = inputAt(holding, live, 6, "32" * 32)
        rejectsAtSigning(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress, data.updated(2, otherHolding)))
        rejectsAtSigning(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress,
          data.updated(0, inputAt(beacon.setCreationHeight(height - 1), live, 5))))

        val active = InputUTXO(signed.getOutputsToSpend.get(0))
        val openedPool = LD2Swaps.hub(active, hub).get
        openedPool.balances shouldBe Vector(3000000L, 0L, rent)
        openedPool.reserves.realX shouldBe realX + 150000L
        openedPool.reserves.realY shouldBe realY + 300000L
        val follow = LD2Swaps.hub(active, hub).get.continue(0L, xIn = true, 0L, 0, LD2Swaps.Continuation(height, proof, 0)).get
        withClue("Continue with zero fees. ") {
          accepts(owner, buildProtected(live, Seq(follow.input, opener), Seq(follow.successor), owner.getAddress, Seq(start)))
        }
        val residual = Parameters.OneErg
        val quote = openedPool.quote(residual, xIn = true, lithos = true).get
        val skewed = openedPool.continue(residual, xIn = true, 0L, 0,
          LD2Swaps.Continuation(height, proof, 0, Some(LD2Swaps.hub(start, hub).get), matchVolume)).get
        val matchedFee = UTXO(hub.pool.rollupFee, Parameters.MinFee, Seq(Token(tokenY, 150000L)),
          registers = Seq(bytes(active.id.getBytes)))
        val skewedTx = accepts(owner, buildProtected(live, Seq(skewed.input.withCtxVar(16, ErgoValue.of(1)), opener),
          Seq(skewed.successor, matchedFee), owner.getAddress, Seq(start)))
        val afterSkew = LD2Swaps.hub(InputUTXO(skewedTx.getOutputsToSpend.get(0)), hub).get
        val compoundedLit = (BigInt(150000L) * quote.reserves.realY / quote.reserves.realX).toLong
        afterSkew.reserves.realX shouldBe quote.reserves.realX + 150000L
        afterSkew.reserves.realY shouldBe quote.reserves.realY + compoundedLit
        afterSkew.balances(1) shouldBe quote.feeY + 300000L - compoundedLit
        val other = proverWith(live, otherSecret)
        val unrelatedSponsor = fundingInput(live, other)
        rejectsAtSigning(other, buildProtected(live, Seq(follow.input, unrelatedSponsor),
          Seq(follow.successor), other.getAddress, Seq(start)))
        rejectsAtSigning(owner, buildProtected(live, Seq(follow.input, opener),
          Seq(nextPool.withRegNum(8, ErgoValue.pairOf(longs(height, 1L, winning + 1L), bytes(producer.hashedPropBytes)))),
          owner.getAddress, Seq(start)))

        val candidate = LD2CandidateContext.child(live, height, owner.getAddress.getPublicKeyGE)
        val position = LD2Swaps.hub(start, hub).get
        val openArb = LD2Arbitrage.Lot(position, Parameters.OneErg, Some(LD2Swaps.GenesisProof(proof, 0, 1, 2)))
        val close = LD2Arbitrage.build(candidate.context, candidate.preHeader, height, inputAt(poolUTXO(live, genesis), live, 4),
          legacyContracts(live), Seq(openArb), soldLit = true, data, Seq(opener), producer, owner.getAddress).get
        accepts(owner, close.tx)
      }
    }
  }

  property("A rollup fee can trade with an unpinned counterparty and preserve all net ERG in custody") {
    withCtx { ctx =>
      val (hub, gate) = protectedHub(ctx)
      val owner = user(ctx)
      val producer = contractOf(owner)
      val upcoming = LD2CandidateContext.upcoming(ctx, owner.getAddress.getPublicKeyGE)
      val height = upcoming.getHeight
      val coin = Parameters.OneErg
      val holdingRegs = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(producer.hashedPropBytes))
      val holding = inputAt(UTXO(producer, coin, registers = holdingRegs).setCreationHeight(height - 1), ctx, 6)
      val beacon = inputAt(UTXO(gate, coin, Seq(Token(collat, 1L))).setCreationHeight(height), ctx, 5)
      val config = inputAt(UTXO(gate, coin, Seq(Token(configNft, 1L)),
        Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(producer.hashedPropBytes)), ctx, 9)
      val data = Seq(beacon, config, holding)
      val fee1 = inputAt(UTXO(hub.pool.rollupFee, coin, Seq(Token(tokenY, 30L))), ctx, 10)
      val fee2 = inputAt(UTXO(hub.pool.rollupFee, coin, Seq(Token(tokenY, 60L))), ctx, 11)
      val counterparty = inputAt(UTXO(producer, 4L * coin), ctx, 12)
      val successor = counterparty.toUTXO.setValue(3L * coin).addToken(Token(tokenY, 90L))
      val conversion = LD2RollupFees.convert(upcoming, Vector(fee1, fee2), Vector(counterparty -> successor),
        data, owner.getAddress)
      val result = InputUTXO(accepts(owner, conversion).getOutputsToSpend.get(1))
      result.contract shouldBe hub.pool.rollupFee
      result.value shouldBe 3L * coin
      result.tokens shouldBe empty

      val staleBeacon = inputAt(beacon.toUTXO.setCreationHeight(height - 1), ctx, 5)
      rejectsAtSigning(owner, LD2RollupFees.convert(upcoming, Vector(fee1, fee2),
        Vector(counterparty -> successor), data.updated(0, staleBeacon), owner.getAddress))
      val unauthorizedOutput = successor.setContract(gate)
      rejectsAtSigning(owner, LD2RollupFees.convert(upcoming, Vector(fee1, fee2),
        Vector(counterparty -> unauthorizedOutput), data, owner.getAddress))

      val natives = Vector(13, 14).map(index => inputAt(UTXO(hub.pool.rollupFee, coin), ctx, index))
      def sweep(escrows: Vector[InputUTXO], addition: Long, funding: Seq[InputUTXO] = Seq.empty)
      : UnsignedTransaction =
        TxBuilder(upcoming).setInputs((holding +: (escrows.map(LD2RollupFees.sweepInput) ++ funding)): _*)
          .setOutputs(holding.toUTXO.addValue(addition).setCreationHeight(height))
          .setDataInputs(beacon, config).buildTx(0L, owner.getAddress)
      accepts(owner, sweep(natives, 2L * coin))
      rejectsAtSigning(owner, sweep(natives, coin))
      rejectsAtSigning(owner, sweep(Vector(fee1), coin, Seq(fundingInput(ctx, owner, Parameters.MinFee))))
    }
  }

  property("Customer orders cross at the parent midpoint and preserve the 9, 2, 6, 9 bid ceiling and refunds") {
    withCtx { ctx =>
      val (hub, gate) = protectedHub(ctx)
      val start = inputAt(hubBox(hub.pool.guard), ctx, 0)
      val tree = treeWith(Seq(start.id.getBytes -> start.bytes))
      val proof = tree.lookUp(start.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      withParent(tree.digest) { live =>
        val owner = user(live)
        val producer = contractOf(owner)
        val trader = contractOf(proverWith(live, otherSecret))
        val upcoming = LD2CandidateContext.upcoming(live, owner.getAddress.getPublicKeyGE)
        val height = upcoming.getHeight
        val holdingRegs = Seq.fill(3)(ErgoValue.of(0L)) ++ Seq(longs(height, height, 0L), bytes(producer.hashedPropBytes))
        val holding = inputAt(UTXO(trader, Parameters.OneErg, registers = holdingRegs).setCreationHeight(height - 1), live, 6)
        val beacon = inputAt(UTXO(gate, Parameters.OneErg, Seq(Token(collat, 1L))).setCreationHeight(height), live, 5)
        val config = inputAt(UTXO(gate, Parameters.OneErg, Seq(Token(configNft, 1L)),
          Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(trader.hashedPropBytes)), live, 9)
        val script = LD2Orders.contract(live.getNetworkType, tokenY)
        val parent = LD2Swaps.hub(start, hub).get
        val fee = Parameters.MinFee
        val erg = Parameters.OneErg

        def order(index: Int, bid: Long, sellsErg: Boolean): LD2Orders.Order = {
          val terms = LD2Orders.Terms(sellsErg, if (sellsErg) erg else 2L * erg, 1L, fee,
            bid * fee, openerOnly = false, 0, height + 6)
          val box = inputAt(LD2Orders.fund(script, parent, trader, terms), live, index)
          LD2Orders.parse(box, script, tokenY).get
        }

        val winner = order(11, 9L, sellsErg = true)
        val peer = order(12, 2L, sellsErg = false)
        val open = LD2Orders.fill(upcoming, parent, Vector(winner, peer), producer, owner.getAddress,
          Seq(fundingInput(live, owner)), Some(LD2Swaps.GenesisProof(proof, 0, 1, 2)), None,
          Seq(beacon, config, holding)).get
        val opened = withClue("Opening CoW fill. ") { accepts(owner, open) }
        opened.getOutputsToSpend.get(1).getValue shouldBe fee
        opened.getOutputsToSpend.get(1).getTokens.get(0).getValue shouldBe 1995500000L
        opened.getOutputsToSpend.get(2).getValue shouldBe 997750000L + 3L * fee
        val receipt = InputUTXO(opened.getOutputsToSpend.get(3))
        receipt.contract shouldBe hub.pool.rollupFee
        receipt.value shouldBe 5L * fee
        receipt.tokens shouldBe Seq(Token(tokenY, 1500000L))

        var active = LD2Swaps.hub(InputUTXO(opened.getOutputsToSpend.get(0)), hub).get
        Vector(6L, 9L).zipWithIndex.foreach { case (bid, index) =>
          val follower = order(13 + index, bid, sellsErg = true)
          val fill = LD2Orders.fill(upcoming, active, Vector(follower), producer, owner.getAddress,
            Seq(fundingInput(live, owner)), None, Some(parent -> proof), Seq(start)).get
          val signed = withClue(s"Continuation for bid $bid. ") { accepts(owner, fill) }
          signed.getOutputsToSpend.get(1).getValue shouldBe (bid + 1L) * fee
          InputUTXO(signed.getOutputsToSpend.get(2)).contract shouldBe hub.pool.rollupFee
          active = LD2Swaps.hub(InputUTXO(signed.getOutputsToSpend.get(0)), hub).get
          active.session shouldBe Vector(height.toLong, 1L, 9L * fee)
        }
        val overCeiling = order(16, 10L, sellsErg = true)
        LD2Orders.fill(upcoming, active, Vector(overCeiling), producer, owner.getAddress,
          Seq(fundingInput(live, owner)), None, Some(parent -> proof), Seq(start)).isFailure shouldBe true

        val expired = order(17, 2L, sellsErg = false)
        intercept[IllegalArgumentException] {
          LD2Orders.refund(upcoming, expired, expire = true, Seq(fundingInput(live, owner)), owner.getAddress)
        }
        val traderProver = proverWith(live, otherSecret)
        val cancel = LD2Orders.refund(upcoming, expired, expire = false,
          Seq(fundingInput(live, traderProver)), traderProver.getAddress)
        withClue("Wallet cancellation. ") { accepts(traderProver, cancel) }

        val fallbackTerms = winner.terms.copy(fallbackHeight = height)
        val fallbackInput = inputAt(LD2Orders.fund(script, parent, trader, fallbackTerms), live, 18)
        val fallback = LD2Orders.parse(fallbackInput, script, tokenY).get
        val publicFill = LD2Orders.fill(upcoming, parent, Vector(fallback), producer, owner.getAddress,
          Seq.empty, None, None, Seq.empty).get
        val publiclyFilled = withClue("Public fallback. ") { accepts(owner, publicFill) }
        publiclyFilled.getOutputsToSpend.get(1).getValue shouldBe fallback.terms.bid + fee

        val expiryTerms = peer.terms.copy(expiryHeight = height)
        val expiryInput = inputAt(LD2Orders.fund(script, parent, trader, expiryTerms), live, 19)
        val expiryOrder = LD2Orders.parse(expiryInput, script, tokenY).get
        val expiryRefund = LD2Orders.refund(upcoming, expiryOrder, expire = true,
          Seq(fundingInput(live, owner)), owner.getAddress)
        val expiredTx = withClue("Permissionless expiry refund. ") { accepts(owner, expiryRefund) }
        val refunded = InputUTXO(expiredTx.getOutputsToSpend.get(0))
        refunded.value shouldBe expiryInput.value
        refunded.tokens shouldBe expiryInput.tokens
      }
    }
  }

  property("An active pool can rebate a capital-free legacy LithosDex trade and closes to further same-height operations") {
    withCtx { ctx =>
      val (hub, _) = protectedHub(ctx)
      val scripts = hub.pool.protectedOps
      val owner = user(ctx)
      val producer = contractOf(owner)
      val height = ctx.getHeight.toLong
      val position = inputAt(hubBox(hub.pool.guard, height, 1L, 0L, producer.hashedPropBytes), ctx, 2)
      val venue = poolInput(ctx, poolUTXO(ctx, genesis), LDHelpers.POOL_SWAP)
      val lot = Parameters.OneErg
      val venueSuccessor = poolUTXO(ctx, afterSwap(genesis, lot, ergIn = false))
      val proceeds = venue.value - venueSuccessor.value
      val base = lithosdex.v2.LD2SwapMath.Reserves(realX, realY, 0, 0).swapFor(lot, xIn = true, policy(1), policy(2)).get.amountIn
      val miner = (proceeds - base) * (10000L - policy(5)) / 10000L
      val rebate = proceeds - base - miner
      val closed = hubBox(hub.pool.guard, height, 2L, 0L, producer.hashedPropBytes).addValue(base + rebate).removeToken(tokenY, lot)
        .withRegNum(6, longs(rebate, 0L, rent)).withRegNum(7,
          ErgoValue.pairOf(number(LDHelpers.SCALE * rebate / LDHelpers.GENESIS_SUPPLY), number(0)))
      val payout = UTXO(hub.pool.rollupFee, miner, registers = Seq(bytes(venue.id.getBytes)))
      val close = position.withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(1.toByte, ErgoValue.of(1))
        .withCtxVar(20.toByte, pairs(1 -> 1)).withCtxVar(21.toByte, ErgoValue.of(2))
        .withCtxVar(64.toByte, bytes(scripts.close.valueBytes))
      val sponsor = fundingInput(ctx, owner, Parameters.MinFee)
      val inputs = Seq(venue, close, sponsor)
      val signed = accepts(owner, build(ctx, inputs, Seq(venueSuccessor, closed, payout), owner.getAddress))
      rejectsAtSigning(owner, build(ctx, inputs, Seq(venueSuccessor, closed, payout.setContract(producer)), owner.getAddress))
      rejectsAtSigning(owner, build(ctx, Seq(venue, close, fundingInput(ctx, owner)),
        Seq(venueSuccessor, closed, payout.subValue(1)), owner.getAddress))

      val noTrade = LD2Swaps.hub(position, hub).get.close(height.toInt, producer, 0, Vector.empty, 0,
        0L, ergProceeds = true, 0L, 0L, None).get
      accepts(owner, build(ctx, Seq(noTrade.input, sponsor), Seq(noTrade.successor), owner.getAddress))

      val subsequent = InputUTXO(signed.getOutputsToSpend.get(1)).withCtxVar(0.toByte, ErgoValue.of(3.toByte))
        .withCtxVar(1.toByte, ErgoValue.of(0)).withCtxVar(20.toByte, pairs()).withCtxVar(64.toByte, bytes(scripts.close.valueBytes))
      rejectsAtSigning(owner, build(ctx, Seq(subsequent, sponsor), Seq(closed), owner.getAddress))
    }
  }

  property("A V1 venue settles exactly one V2 lot, from either a hub or a CL position, in both directions") {
    withCtx { ctx =>
      val (hub, _) = protectedHub(ctx)
      val cl = new LD2Contracts.CL(tokenY, ctx.getNetworkType, Some(hub.settlementFamily))
      val owner = user(ctx)
      val producer = contractOf(owner)
      val height = ctx.getHeight
      val preHeader = ctx.createPreHeader().height(height).build()
      val hubPosition = LD2Swaps.hub(inputAt(hubBox(hub.pool.guard, height, 1, 0, producer.hashedPropBytes), ctx, 2), hub).get
      val positionId = ErgoId.create("19" * 32)
      val band = UTXO(cl.pool.guard, realX + rent, Seq(Token(positionId, 2L), Token(tokenY, realY)),
        Seq(longs(9955L, 9955L, 15L, 7500L, 6000L, 50000000L),
          ErgoValue.pairOf(number(realX * 2L), number(realY * 2L)), longs(0L, 0L, rent),
          longs(height, 1L, 0L), bytes(producer.hashedPropBytes)))
      val clPosition = LD2Swaps.position(inputAt(band, ctx, 3), cl, positionId).get
      val sponsor = fundingInput(ctx, owner, Parameters.MinFee)
      val lots = Vector(LD2Arbitrage.Lot(clPosition, Parameters.OneErg), LD2Arbitrage.Lot(hubPosition, Parameters.OneErg))
      for (soldLit <- Seq(true, false)) {
        val price = if (soldLit) genesis else genesis.copy(reservesY = 4L * genesis.reservesY)
        val venue = inputAt(poolUTXO(ctx, price), ctx, 0)
        // The token-proceeds variant needs native dust for the miner's token output in addition to the fee.
        val funding = if (soldLit) sponsor else fundingInput(ctx, owner, 2L * Parameters.MinFee)
        def sign(selected: Vector[LD2Arbitrage.Lot]): SignedTransaction = {
          val plan = LD2Arbitrage.build(ctx, preHeader, height, venue, legacyContracts(ctx), selected, soldLit,
            Seq.empty, Seq(funding), producer, owner.getAddress).get
          accepts(owner, plan.tx)
        }
        val deadline = 10.seconds.fromNow
        LD2Arbitrage.build(ctx, preHeader, height, venue, legacyContracts(ctx), lots, soldLit,
          Seq.empty, Seq(funding), producer, owner.getAddress).isFailure shouldBe true
        lots.foreach(lot => sign(Vector(lot)))
        val bundle = LD2CandidateArbitrage.fit(lots, deadline, deadline, CandidateBudget(64000L, 1000000L))(sign).get
        val tx = bundle.members.head
        tx.inputIds shouldBe Set(venue.id, hubPosition.input.id, funding.id).map(_.toString)
        info(s"soldLit=$soldLit bytes=${tx.sizeBytes} cost=${tx.cost}")
        val oneLegTx = sign(lots.sortBy(_.position.input.tokens.head.id.toString).take(1))
        val oneLegSize = transactions.candidate.BlockTxMessages.CandidateTx.signedSize(oneLegTx)
        val fitted = LD2CandidateArbitrage.fit(lots, deadline, deadline, CandidateBudget(oneLegSize, 1000000L))(sign).get
        fitted.members.head.inputIds.size shouldBe 3
      }
    }
  }

  property("Venue-free Op 3 settles eight and twenty-four positions with both surplus assets") {
    withCtx { ctx =>
      val gate = ScriptGenerator.mkSigTrue(ctx)
      val group = LD2Contracts.HubDeployment(poolId, vaultId, provisions)
      val second = LD2Contracts.HubDeployment(ErgoId.create("71" * 32), ErgoId.create("72" * 32), ErgoId.create("73" * 32))
      val protection = LD2Contracts.ProtectedConfig(configNft, collat, gate, poolNFT, poolContract(ctx), Vector(group, second))
      val hub = new LD2Contracts.Hub(poolId, vaultId, provisions, tokenY, ctx.getNetworkType, Some(protection))
      val secondHub = new LD2Contracts.Hub(second.poolNft, second.vaultNft, second.provisionToken,
        tokenY, ctx.getNetworkType, Some(protection))
      val cl = new LD2Contracts.CL(tokenY, ctx.getNetworkType, Some(protection))
      val owner = user(ctx)
      val producer = contractOf(owner)
      val height = ctx.getHeight
      val sponsor = fundingInput(ctx, owner)
      val preHeader = ctx.createPreHeader().height(height).build()
      val hubInput = inputAt(hubBox(hub.pool.guard, height, 1, 0, producer.hashedPropBytes), ctx, 2)
      val hubPool = LD2Swaps.hub(hubInput, hub).get
      val secondInput = inputAt(hubBox(secondHub.pool.guard, height, 1, 0, producer.hashedPropBytes)
        .setTokens(Token(second.poolNft, 1L), Token(tokenY, realY), Token(second.provisionToken, 100L)), ctx, 33)
      val secondPool = LD2Swaps.hub(secondInput, secondHub).get
      val erg = Parameters.OneErg
      for (count <- Seq(8, LD2Contracts.MaxGroupMembers)) {
        val bandLots = (3 to count + 1).map { index =>
          val sellsLit = index >= 2 + count / 2
          val litReserve = if (sellsLit) 4L * realX else realY
          val id = ErgoId.create(f"${32 + index}%02x" * 32)
          val band = UTXO(cl.pool.guard, realX + rent, Seq(Token(id, 2L), Token(tokenY, litReserve)),
            Seq(longs(9955L, 9955L, 15L, 7500L, 6000L, 50000000L),
              ErgoValue.pairOf(number(realX), number(litReserve)), longs(0L, 0L, rent),
              longs(height, 1L, 0L), bytes(producer.hashedPropBytes)))
          val pool = LD2Swaps.position(inputAt(band, ctx, index), cl, id).get
          LD2Arbitrage.GroupLot(pool, sellsLit, if (sellsLit) 3L * erg else erg)
        }
        val otherLots = if (count == 8) bandLots.toVector
          else LD2Arbitrage.GroupLot(secondPool, soldLit = false, erg) +: bandLots.tail.toVector
        val lots = LD2Arbitrage.GroupLot(hubPool, soldLit = false, erg) +: otherLots
        val quote = LD2Arbitrage.quoteGroup(lots).get
        assert(quote.rewardErg > 0 && quote.rewardLit > 0)
        val tx = LD2Arbitrage.buildGroup(ctx, preHeader, height, lots, Seq.empty, Seq(sponsor), producer, owner.getAddress).get
        val signed = accepts(owner, tx)
        val outputs = signed.getOutputsToSpend.asScala
        InputUTXO(outputs.head).contract shouldBe hub.pool.rollupFee
        outputs.head.getValue shouldBe quote.rewardErg
        outputs.head.getTokens.get(0).getValue shouldBe quote.rewardLit
        quote.legs.zip(outputs.tail).foreach { case (leg, successor) =>
          val box = InputUTXO(successor)
          box.tokens.head shouldBe leg.lot.position.input.tokens.head
          val pending = box.parseCollReg[Long](2)
          pending(if (leg.lot.soldLit) 0 else 1) shouldBe leg.rebate
          val parsed = box.tokens.head.id match {
            case id if id == poolId => LD2Swaps.hub(box, hub)
            case id if id == second.poolNft => LD2Swaps.hub(box, secondHub)
            case id => LD2Swaps.position(box, cl, id)
          }
          parsed.get.session shouldBe Vector(height.toLong, 2L, 0L)
        }
        val signedBytes = transactions.candidate.BlockTxMessages.CandidateTx.signedSize(signed)
        info(s"V2-only $count-position close: $signedBytes bytes, ${signed.getCost} evaluator cost")

        if (count == 8) {
          val plan = tx.asInstanceOf[UnsignedTransactionImpl]
          val inputs = plan.getBoxesToSpend.asScala.toVector
          def rebuild(boxes: Vector[ExtendedInputBox]): UnsignedTransaction = {
            val updated = UnsignedErgoLikeTransaction(boxes.map(_.toUnsignedInput), plan.getTx.dataInputs,
              plan.getTx.outputCandidates)
            new UnsignedTransactionImpl(updated, boxes.asJava, plan.getDataBoxes, plan.getChangeAddress,
              plan.getStateContext, ctx.asInstanceOf[BlockchainContextImpl], plan.getTokensToBurn)
          }
          def changeIndex(index: Int, variable: Byte, value: Int): UnsignedTransaction = {
            val input = inputs(index)
            val extension = input.extension.copy(values = input.extension.values.updated(variable, IntConstant(value)))
            rebuild(inputs.updated(index, input.copy(extension = extension)))
          }

          rejectsAtSigning(owner, changeIndex(2, 1, 1))
          rejectsAtSigning(owner, changeIndex(2, 28, 0))
          rejectsAtSigning(owner, changeIndex(2, 27, 2))
          rejectsAtSigning(owner, changeIndex(1, 21, 1))

          // Matching balances and context fields cannot substitute for an approved dispatcher.
          val peer = inputs(2)
          val disguised = inputAt(lots(1).position.input.toUTXO.setContract(producer), ctx, 30)
          val sameBalances = peer.copy(box = disguised.input.asInstanceOf[InputBoxImpl].getErgoBox)
          rejectsAtSigning(owner, rebuild(inputs.updated(2, sameBalances)))
        }
      }
    }
  }
}
