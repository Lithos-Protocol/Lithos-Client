package transactions.batching.lithosdex

import akka.actor.{Actor, ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import api.LDPoolIndex
import com.google.gson.JsonParser
import contracts.specs.emission.EmissionSpecBase
import lfsm.LFSMHelpers
import lithosdex.LDHelpers
import lithosdex.v2._
import node.MutationConversions._
import node.NodeError
import node.model._
import node.rest.NodeCodecs
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import sigma.Colls
import state.synchronization.CompleteMempool
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.engine.PublicTxRetry
import transactions.engine.execution.LD2Execution
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import java.math.BigInteger
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.util.{Failure, Success}

/**
 * Step 3 tests for low-share public execution responsiveness/recovery and Phase B client API inputs:
 *  - unconfirmed <5 ERG public order-backed swaps filled immediately from mempool snapshot
 *  - page-2 confirmed scan failure retaining page-1 fallback orders
 *  - eviction / pool box move recovery (new pool box bypasses old route backoff immediately)
 *  - shared pool conflict with auction buyer / held inputs routing cleanly around unavailable pool
 *  - expiry, cancellation, and wallet-funded vs zero-capital fallback paths
 *  - LD2Execution presets (300/30 Balanced CL + 100/45 Hub), coarsePrecision warnings, CL entry
 *    baseline (Vs Hold + range-edge alerts), and event-driven PublicTxRetry.Recheck wake-up
 */
class LD2FallbackExecutorSpec extends TestKit(ActorSystem("LD2FallbackExecutorSpec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {

  private implicit val ec: scala.concurrent.ExecutionContext = system.dispatcher
  private val erg  = Parameters.OneErg
  private val rent = 2L * erg
  private val zero = ErgoValue.of(BigInteger.ZERO)

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))

  private def makeFullRange(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            ids: LD2Scripts.FullRangeIds,
                            realX: Long,
                            realY: Long,
                            txTag: String): LD2Swaps.Pool = {
    val frScripts = scripts.fullRangePool(ids)
    val box = UTXO(scripts.fullRange.guard, realX + rent,
      Seq(Token(ids.poolNft, 1L), Token(ids.tokenY, realY), Token(ids.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)),
      Seq(
        longs(LD2Genesis.DefaultFullRangePolicy: _*),
        ErgoValue.pairOf(zero, zero),
        longs(0L, 0L, rent),
        byteColls(Seq(Array.emptyByteArray, ids.tokenY.getBytes, ids.vaultNft.getBytes,
          ids.provisionToken.getBytes, frScripts.provisionGuard.hashedPropBytes)),
        ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)
      ))
    LD2Swaps.fullRange(inputAt(box, ctx, 0, txTag * 32), scripts).get
  }

  private def toIndexed(box: InputUTXO): IndexedBox = {
    val input = box.input
    IndexedBox(NodeBox(box.id.toString, input.getTransactionId, box.value, input.getTransactionIndex,
      input.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex))), "", input.getCreationHeight, 0L)
  }

  "LD2FallbackExecutor" should "fill unconfirmed <5 ERG public order-backed swaps immediately, recover on pool moves, and route around held pool conflicts" in {
    val (node, api, producer) = FakeNodeContext(numAddresses = 1)
    val network = node.getNetwork
    val litId = LFSMHelpers.getLitId(network)
    val settlementNft = ErgoId.create("71" * 32)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("41" * 32), ErgoId.create("42" * 32),
      ErgoId.create("43" * 32), None, litId)
    val altIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32),
      ErgoId.create("46" * 32), None, litId)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.fallbackExecutor.enabled" -> true,
      "lithosdex-v2.fallbackExecutor.interval" -> "5 seconds",
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, network).get

    val (parentHeader, upcomingHeight, hubV1, hubV2, altPool, singBox, emBox, unconfOrderTx,
      confirmedOrder, expiredOrder, lowRewardOrder, walletFundBox) = node.getClient.execute { ctx =>
      val parent = LD2CandidateContext.parentId(ctx)
      val upcoming = LD2CandidateContext.admission(ctx)
      val h = upcoming.getHeight
      val p1 = makeFullRange(upcoming, scripts, hubIds, 400L * erg, 800L * erg, "a1")
      val p1Moved = makeFullRange(upcoming, scripts, hubIds, 405L * erg, 792L * erg, "a2")
      val p2 = makeFullRange(upcoming, scripts, altIds, 300L * erg, 600L * erg, "a3")
      val sBox = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(h - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), upcoming, 0, "a4" * 32)
      val eBox = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(upcoming), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(producer.contract.hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
        upcoming, 0, "a5" * 32)

      // Unconfirmed 2 ERG (<5 ERG) public swap order box placed for the upcoming block (fallbackHeight = h)
      val traderFund = inputAt(UTXO(producer.contract, 10L * erg), upcoming, 0, "a6" * 32)
      val pubSwapBox = LD2Orders.fund(scripts, producer.contract, producer.contract.sigmaBoolean.get,
        LD2Orders.Terms(tokenIn = None, tokenOut = Some(litId), amountIn = 2L * erg, minOut = 1L, maxDropBps = 500L,
          lithosExecFeeErg = 0L, publicExecFeeErg = 3000000L, fallbackHeight = h, expiryHeight = h + 100,
          venues = Vector(hubIds.poolNft)))
      val signedPlace = producer.sign(TxBuilder(upcoming).setInputs(traderFund)
        .setOutputs(pubSwapBox, UTXO.feeBox(Parameters.MinFee)).buildTx(0L, producer.p2pk))
      val placeNodeTx = NodeCodecs.transaction(new JsonParser().parse(signedPlace.toJson(false)).getAsJsonObject)

      // Confirmed fallback-ready order box
      val confOrd = inputAt(LD2Orders.fund(scripts, producer.contract, producer.contract.sigmaBoolean.get,
        LD2Orders.Terms(tokenIn = None, tokenOut = Some(litId), amountIn = 3L * erg, minOut = 1L, maxDropBps = 500L,
          lithosExecFeeErg = 0L, publicExecFeeErg = 3000000L, fallbackHeight = h, expiryHeight = h + 100,
          venues = Vector(hubIds.poolNft))),
        upcoming, 0, "a7" * 32)

      // Expired order box (expiryHeight == h -> must NOT execute)
      val expOrd = inputAt(LD2Orders.fund(scripts, producer.contract, producer.contract.sigmaBoolean.get,
        LD2Orders.Terms(tokenIn = None, tokenOut = Some(litId), amountIn = 2L * erg, minOut = 1L, maxDropBps = 500L,
          lithosExecFeeErg = 0L, publicExecFeeErg = 3000000L, fallbackHeight = h - 5, expiryHeight = h,
          venues = Vector(hubIds.poolNft))),
        upcoming, 0, "a8" * 32)

      // Low-reward order (publicExecFeeErg = 1.5 * MinFee -> reward = 0.5 * MinFee < MIN_CHANGE -> needs wallet funding!)
      val lowOrd = inputAt(LD2Orders.fund(scripts, producer.contract, producer.contract.sigmaBoolean.get,
        LD2Orders.Terms(tokenIn = None, tokenOut = Some(litId), amountIn = 2L * erg, minOut = 1L, maxDropBps = 500L,
          lithosExecFeeErg = 0L, publicExecFeeErg = 1500000L, fallbackHeight = h, expiryHeight = h + 100,
          venues = Vector(hubIds.poolNft))),
        upcoming, 0, "a9" * 32)

      val wFund = inputAt(UTXO(producer.contract, 5L * erg), upcoming, 0, "aa" * 32)
      (parent, h, p1, p1Moved, p2, sBox, eBox, placeNodeTx, confOrd, expOrd, lowOrd, wFund)
    }

    val index = mock[LDPoolIndex]
    val liveSingleton = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
    val activeHub = new AtomicReference[LD2Swaps.Pool](hubV1)
    val activeAlt = new AtomicReference[Vector[LD2Swaps.Pool]](Vector.empty)
    val mempoolSnap = new AtomicReference[CompleteMempool.Snapshot](
      CompleteMempool.Snapshot(parentHeader, Set(unconfOrderTx.id), Set.empty, System.nanoTime(),
        transactions = Vector(CompleteMempool.MempoolTx(unconfOrderTx.id, unconfOrderTx, 512)))
    )
    val heldInputs = new AtomicReference[Set[String]](Set.empty)
    val sendBehavior = new AtomicReference[String => scala.util.Try[String]](body =>
      Success(NodeCodecs.transaction(new JsonParser().parse(body).getAsJsonObject).id))
    val sentTxs = scala.collection.mutable.ArrayBuffer.empty[String]
    val reservedCount = new java.util.concurrent.atomic.AtomicInteger(0)

    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds]))
      .thenAnswer(_ => Success(Some(activeHub.get())))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenAnswer(_ => Success(activeAlt.get() -> false))
    when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(api.unspentBoxesByTokenId(scripts.protocol.emissionNft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
      .thenReturn(Success(Seq(toIndexed(emBox))))
    when(api.unspentBoxesByErgoTree(scripts.protocol.gate.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc, MempoolOptions.ConfirmedOnly))
      .thenReturn(Success(Seq.empty))
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(upcomingHeight - 1).copy(bestFullHeaderId = Some(parentHeader))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      val body = inv.getArgument[String](0)
      val res = sendBehavior.get()(body)
      if (res.isSuccess) sentTxs += body
      res
    }

    val walletRef = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case CompleteMempool.Refresh | CompleteMempool.Latest =>
          sender() ! CompleteMempool.Observation(1L, Some(mempoolSnap.get()), None)
        case GetEngineHolds =>
          val held = heldInputs.get()
          val list = if (held.isEmpty) Vector.empty else Vector(EngineHold("auction-buyer", "r1", "tx1", held, Set.empty))
          sender() ! EngineHolds(list)
        case s: SelectInputs =>
          reservedCount.incrementAndGet()
          sender() ! WalletInputs(Seq(walletFundBox), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case _: ReleaseInputs => ()
        case _ => ()
      }
    }))

    val executor = new LD2FallbackExecutor(node, config, index, walletRef)

    // 1. Unconfirmed <5 ERG public swap order is filled immediately from CompleteMempool.Snapshot with ZERO wallet funding!
    when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
      SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(expiredOrder))))
    executor.runPass() shouldBe 1
    sentTxs should have size 1
    reservedCount.get() shouldBe 0
    val fillTx1 = NodeCodecs.transaction(new JsonParser().parse(sentTxs.head).getAsJsonObject)
    fillTx1.inputs.map(_.boxId) should contain(unconfOrderTx.outputs.head.boxId)
    fillTx1.inputs.map(_.boxId) should not contain expiredOrder.id.toString

    // 2. Confirmed order behind page-1 failure: page-0 order survives AND recovers immediately when pool box moves after eviction!
    sentTxs.clear()
    mempoolSnap.set(CompleteMempool.Snapshot(parentHeader, Set.empty, Set.empty, System.nanoTime()))
    val junkOrder = node.getClient.execute(ctx => inputAt(UTXO(scripts.order, Parameters.MinFee), ctx, 99, "ab" * 32))
    val fullPage0 = Seq(toIndexed(confirmedOrder)) ++ Vector.fill(utils.PagedScan.PageSize - 1)(toIndexed(junkOrder))
    when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
      SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(fullPage0))
    when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(utils.PagedScan.PageSize, utils.PagedScan.PageSize),
      SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Failure(new RuntimeException("page 1 fault")))

    // First attempt rejected (simulating Lithos block eviction): marks (confirmedOrder, hubV1) in backoff.
    sendBehavior.set(_ => Failure(NodeError.Rejected("double spend")))
    executor.runPass() shouldBe 0
    // Same pool box stays backed off on immediate retry.
    sendBehavior.set(body => Success(NodeCodecs.transaction(new JsonParser().parse(body).getAsJsonObject).id))
    executor.runPass() shouldBe 0
    // Pool box advances to hubV2 -> route key changes -> immediate recovery on next pass!
    activeHub.set(hubV2)
    executor.runPass() shouldBe 1
    sentTxs should have size 1
    NodeCodecs.transaction(new JsonParser().parse(sentTxs.head).getAsJsonObject).inputs.map(_.boxId) should contain allOf (
      confirmedOrder.id.toString, hubV2.input.id.toString)

    // 3. Shared pool conflict (e.g. LD2AuctionBuyer holds hubV2): executor skips hubV2 and routes via altPool!
    sentTxs.clear()
    activeAlt.set(Vector(altPool))
    heldInputs.set(Set(hubV2.input.id.toString))
    executor.runPass() shouldBe 1
    NodeCodecs.transaction(new JsonParser().parse(sentTxs.head).getAsJsonObject).inputs.map(_.boxId) should contain(altPool.input.id.toString)

    // 4. Owner cancellation / already spent in mempool -> skipped cleanly without sending.
    sentTxs.clear()
    heldInputs.set(Set.empty)
    mempoolSnap.set(CompleteMempool.Snapshot(parentHeader, Set.empty, Set(confirmedOrder.id.toString), System.nanoTime()))
    executor.runPass() shouldBe 0
    sentTxs shouldBe empty

    // 5. Low-reward order (< MIN_CHANGE) reserves wallet funding input when minRevenueNanoErg allows it.
    val lowCfg = Configuration.from(Map("lithosdex-v2.fallbackExecutor.minRevenueNanoErg" -> 500000L)).withFallback(config)
    val lowExecutor = new LD2FallbackExecutor(node, lowCfg, index, walletRef)
    mempoolSnap.set(CompleteMempool.Snapshot(parentHeader, Set.empty, Set.empty, System.nanoTime()))
    when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
      SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(lowRewardOrder))))
    lowExecutor.runPass() shouldBe 1
    reservedCount.get() shouldBe 1
    sentTxs should have size 1
  }

  "LD2Execution Step 3 API inputs" should "expose CL/FR presets, coarsePrecision warnings, CL entry Vs Hold & range-edge alerts, and publish Recheck on public swap" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val network = node.getNetwork
    val litId = LFSMHelpers.getLitId(network)
    val coarseToken = ErgoId.create("91" * 32)
    val settlementNft = ErgoId.create("7a" * 32)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("64" * 32), ErgoId.create("65" * 32),
      ErgoId.create("66" * 32), None, litId)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, network).get

    val (hubPool, clPool, clMintReqBox, singBox, fundBox) = node.getClient.execute { ctx =>
      val h = makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "b1")
      val entrySeed = LD2Genesis.CLSeed(None, litId, LD2SwapMath.Reserves(100L * erg, 200L * erg, 400L * erg, 800L * erg),
        rent, LD2Genesis.DefaultClPolicy)
      val mintReq = inputAt(LD2Genesis.clRequest(scripts, entrySeed, wallet.contract, wallet.contract.sigmaBoolean.get, "CL", "Balanced"),
        ctx, 0, "b2" * 32)
      val clId = mintReq.id
      // Current CL box has moved near lower edge (small remaining realY) and earned pending fees!
      val clBox = inputAt(UTXO(scripts.cl.guard, 140L * erg + rent + 5L * erg, Seq(Token(clId, 2L), Token(litId, 12L * erg)),
        Seq(longs(LD2Genesis.DefaultClPolicy: _*),
          ErgoValue.pairOf(ErgoValue.of(BigInt(400L * erg).bigInteger), ErgoValue.of(BigInt(800L * erg).bigInteger)),
          longs(5L * erg, 0L, rent),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes)))), ctx, 1, "b3" * 32)
      val cl = LD2Swaps.position(clBox, scripts, clId).get
      val s = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "b4" * 32)
      val f = inputAt(UTXO(wallet.contract, 50L * erg), ctx, 0, "b5" * 32)
      (h, cl, mintReq, s, f)
    }

    val index = mock[LDPoolIndex]
    val liveSingleton = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(Some(hubPool)))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector(clPool) -> false))
    when(index.v2Position(any[BlockchainContext], any[ErgoId], any[LD2Scripts.Compiled])).thenReturn(Success(Some(clPool)))
    when(api.indexedBoxById(clPool.id.toString)).thenReturn(Success(Some(toIndexed(clMintReqBox))))
    when(api.tokenById(coarseToken.toString)).thenReturn(Success(Some(TokenInfo(coarseToken.toString, "92" * 32, 1000L, "COARSE", "", 0))))
    when(api.tokenById(litId.toString)).thenReturn(Success(Some(TokenInfo(litId.toString, "93" * 32, 1000000000L, "LIT", "", 9))))
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(123413).copy(bestFullHeaderId = Some("00" * 32))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      Success(NodeCodecs.transaction(new JsonParser().parse(inv.getArgument[String](0)).getAsJsonObject).id)
    }

    val engineProbe = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case s: SelectInputs => sender() ! WalletInputs(Seq(fundBox), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case CompleteMempool.Refresh | CompleteMempool.Latest =>
          sender() ! CompleteMempool.Observation(1L,
            Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())), None)
        case _ => ()
      }
    }))

    val exec = new LD2Execution(node, index, config, system, engineProbe)

    // 1. Status exposes CL presets (300/30 Balanced default, all protected <= 100bp, no 0bp preset, none compounding) and FR presets (100/45 Hub default)
    val status = exec.status()
    val clPresets = (status \ "presets" \ "cl").as[Vector[JsObject]]
    val frPresets = (status \ "presets" \ "fullRange").as[Vector[JsObject]]
    val defaultCl = clPresets.find(p => (p \ "default").as[Boolean]).get
    (defaultCl \ "id").as[String] shouldBe "balanced"
    (defaultCl \ "publicFeeBps").as[Long] shouldBe 300L
    (defaultCl \ "protectedFeeBps").as[Long] shouldBe 30L
    clPresets.forall(p => (p \ "protectedFeeBps").as[Long] > 0L && (p \ "protectedFeeBps").as[Long] <= 100L) shouldBe true
    clPresets.map(p => (p \ "compoundShareBps").as[Long]).toSet shouldBe Set(0L)
    LD2Genesis.DefaultClPolicy shouldBe LD2Genesis.ClPresets.find(_.isDefault).get.policy
    val defaultFr = frPresets.find(p => (p \ "default").as[Boolean]).get
    (defaultFr \ "id").as[String] shouldBe "hub"
    (defaultFr \ "publicFeeBps").as[Long] shouldBe 100L
    (defaultFr \ "protectedFeeBps").as[Long] shouldBe 45L

    // 2. Pool creation check flags coarse precision (<1000 raw units per ERG)
    val coarseQuote = exec.createPool(Json.obj(
      "tokenX" -> "ERG", "tokenY" -> coarseToken.toString,
      "amountX" -> (10L * erg).toString, "amountY" -> "500"
    ), send = false)
    (coarseQuote \ "coarsePrecision").as[Boolean] shouldBe true
    (coarseQuote \ "warnings").as[Vector[String]].exists(_.contains("coarse rounding")) shouldBe true
    (coarseQuote \ "tokenYMeta" \ "decimals").as[Int] shouldBe 0

    // 3. CL position lookup exposes range-edge status + mint-time entry baseline & Vs Hold
    val posLookup = exec.lookupPosition(clPool.id.toString)
    val pos = (posLookup \ "position").as[JsObject]
    (pos \ "entryRealX").as[String] shouldBe (100L * erg).toString
    (pos \ "entryRealY").as[String] shouldBe (200L * erg).toString
    (pos \ "valueVsHoldX").asOpt[String] shouldBe defined
    (pos \ "valueVsHoldBps").asOpt[Long] shouldBe defined
    (pos \ "rangeEdgeStatus").as[String] shouldBe "approaching-lower"
    (pos \ "distanceToLowerBps").as[Long] should be <= 500L
    (pos \ "tokenXMeta" \ "decimals").as[Int] shouldBe 9

    // 4. Order-backed public swap publishes PublicTxRetry.Recheck immediately on eventStream
    val recheckProbe = TestProbe()
    system.eventStream.subscribe(recheckProbe.ref, PublicTxRetry.Recheck.getClass)
    val swapRes = exec.swap(Json.obj("tokenIn" -> "ERG", "amountIn" -> erg.toString, "minOutput" -> "1"), send = true)
    (swapRes \ "outcome").as[String] shouldBe "accepted"
    recheckProbe.expectMsg(2.seconds, PublicTxRetry.Recheck)
  }
}
