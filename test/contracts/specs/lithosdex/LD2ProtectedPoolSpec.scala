package contracts.specs.lithosdex

import com.google.gson.JsonParser
import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2Contracts, LD2Swaps}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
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
  private val policy = Array(9955L, 9955L, 15L, 5000L, 7500L, 6000L, 1000L, 200L, 500L)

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
        val opener = inputAt(UTXO(producer, 5L * Parameters.OneErg, Seq(Token(tokenY, Parameters.OneErg))), live, 1)

        val winning = 4000000L
        val matchVolume = LD2Swaps.Matched(100000000L, 200000000L)
        val opening = LD2Swaps.Opening(height, proof, 0, 1, 2, 1, producer, winning, 1, matched = matchVolume)
        val plan = LD2Swaps.hub(start, hub).get.open(0L, xIn = true, 0L, 0, opening).get
        val nextPool = plan.successor
        nextPool.value shouldBe start.value + 3225000L
        nextPool.tokens(1).amount shouldBe realY + 450000L
        val reward = UTXO(producer, winning - 3000000L, registers = Seq(bytes(start.id.getBytes)))
        val open = plan.input
        val data = Seq(beaconBox, configBox, holdingBox)
        val signed = accepts(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress, data))
        val otherHolding = inputAt(holding, live, 6, "32" * 32)
        rejectsAtSigning(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress, data.updated(2, otherHolding)))
        rejectsAtSigning(owner, buildProtected(live, Seq(open, opener), Seq(nextPool, reward), owner.getAddress,
          data.updated(0, inputAt(beacon.setCreationHeight(height - 1), live, 5))))

        val active = InputUTXO(signed.getOutputsToSpend.get(0))
        val follow = LD2Swaps.hub(active, hub).get.continue(0L, xIn = true, 0L, 0, LD2Swaps.Continuation(height, proof, 0)).get
        accepts(owner, buildProtected(live, Seq(follow.input, opener), Seq(follow.successor), owner.getAddress, Seq(start)))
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

  property("An active pool can rebate a capital-free legacy LithosDex trade and closes to further same-height operations") {
    withCtx { ctx =>
      val (hub, _) = protectedHub(ctx)
      val scripts = hub.pool.protectedOps.get
      val owner = user(ctx)
      val producer = contractOf(owner)
      val height = ctx.getHeight.toLong
      val position = inputAt(hubBox(hub.pool.guard, height, 1L, 0L, producer.hashedPropBytes), ctx, 2)
      val venue = poolInput(ctx, poolUTXO(ctx, genesis), LDHelpers.POOL_SWAP)
      val lot = Parameters.OneErg
      val venueSuccessor = poolUTXO(ctx, afterSwap(genesis, lot, ergIn = false))
      val proceeds = venue.value - venueSuccessor.value - Parameters.MinFee
      val base = lithosdex.v2.LD2SwapMath.Reserves(realX, realY, 0, 0).swapFor(lot, xIn = true, policy(1), policy(2)).get.amountIn
      val miner = (proceeds - base) * (10000L - policy(5)) / 10000L
      val rebate = proceeds - base - miner
      val closed = hubBox(hub.pool.guard, height, 2L, 0L, producer.hashedPropBytes).addValue(base + rebate).removeToken(tokenY, lot)
        .withRegNum(6, longs(rebate, 0L, rent)).withRegNum(7,
          ErgoValue.pairOf(number(LDHelpers.SCALE * rebate / LDHelpers.GENESIS_SUPPLY), number(0)))
      val payout = UTXO(producer, miner, registers = Seq(bytes(venue.id.getBytes)))
      val close = position.withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(1.toByte, ErgoValue.of(1))
        .withCtxVar(20.toByte, pairs(1 -> 1)).withCtxVar(21.toByte, ErgoValue.of(2)).withCtxVar(22.toByte, ErgoValue.of(3))
        .withCtxVar(64.toByte, bytes(scripts.close.valueBytes))
      val sponsor = fundingInput(ctx, owner, Parameters.MinFee)
      val inputs = Seq(venue, close, sponsor)
      val signed = accepts(owner, build(ctx, inputs, Seq(venueSuccessor, closed, payout), owner.getAddress))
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

  property("A protected close apportions two positions' lots against the legacy venue in both directions") {
    withCtx { ctx =>
      val (hub, gate) = protectedHub(ctx)
      val cl = new LD2Contracts.CL(tokenY, ctx.getNetworkType,
        Some(LD2Contracts.ProtectedConfig(configNft, collat, gate, poolNFT, poolContract(ctx))))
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
        val whole = sign(lots)
        val bundle = LD2CandidateArbitrage.fit(lots, deadline, deadline, CandidateBudget(64000L, 1000000L))(sign).get
        val tx = bundle.members.head
        tx.id shouldBe transactions.candidate.BlockTxMessages.CandidateTx.txId(whole)
        tx.inputIds shouldBe Set(venue.id, hubPosition.input.id, clPosition.input.id, funding.id).map(_.toString)
        info(s"soldLit=$soldLit bytes=${tx.sizeBytes} cost=${tx.cost}")
        val oneLegTx = sign(lots.sortBy(_.position.input.tokens.head.id.toString).take(1))
        val oneLegSize = transactions.candidate.BlockTxMessages.CandidateTx.signedSize(oneLegTx)
        val fitted = LD2CandidateArbitrage.fit(lots, deadline, deadline, CandidateBudget(oneLegSize, 1000000L))(sign).get
        fitted.members.head.inputIds.size shouldBe 3
      }
    }
  }
}
