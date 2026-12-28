package transactions.batching.sigmafi.zc

import akka.actor.{ActorRef, ActorSystem, Props}
import akka.testkit.{TestActor, TestActorRef, TestKit, TestProbe}
import configs.{BatchingConfig, SigmaFiBatchingConfig, ZcCollateralArbConfig, ZcConfig}
import mutations.NodeWallet
import node.model._
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ConstantsBuilder, ErgoValue, NetworkType, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{doAnswer, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.{JsObject, Json}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import state.synchronization.CompleteMempool
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.Batcher.BroadcastResult
import transactions.batching.arb.ArbFixtures
import transactions.batching.tracking.{PoolTracker, ScriptedChain}
import transactions.candidate.CandidateBudget
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.EngineWalletMessages.PinEngineInputs
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Boxes nobody can serve must not keep the batcher from the rest. An owner's script of about 2,800 bytes makes a box of
 * 0.001 ERG too small for the node, though a wallet signs it, and a node may refuse a transaction for one of its boxes.
 */
class ZcBatcherStallSpec extends TestKit(ActorSystem("zc-batcher-stall-spec", ZcBatcherSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll {

  import ZcFixtures._

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val MinBox = ZcBoxes.MinBox
  private val Reserve = 50000000L
  private val Fee = 5000000L
  private val SigUsd = ZcContracts.SigUsdId
  private val H = 1900000

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val borrower: Contract = Contract.fromErgoContract(wallet.addresses(1).toErgoContract)
  private val lender: Contract = Contract.fromErgoContract(wallet.addresses(2).toErgoContract)
  private val long: Contract = client.execute { ctx: BlockchainContext => Contract.fromErgoContract(ctx.compileContract(
    ConstantsBuilder.empty(), s"""{ sigmaProp(SELF.R4[Coll[Byte]].get == fromBase16("${"ab" * 2800}")) }""")) }
  private def hash(c: Contract): String = Hex.toHexString(c.hashedPropBytes)

  private var made = 7000
  private def boxOf(ctx: BlockchainContext, u: UTXO, at: Int): NodeBox = {
    made += 1
    val in = u.setCreationHeight(at).toInput(ctx, ErgoId.create(f"$made%064x"), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  }
  private def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def script(kind: ZcKind): Contract = ZcContracts.script(kind, if (kind.perMarket) Some(ZcMarket.Erg) else None).contract

  private def oracle(ctx: BlockchainContext, h: Int): NodeBox = boxOf(ctx, UTXO(Contract.SIGMA_TRUE, MinBox,
    Seq(tok(ZcContracts.OracleNft, 1L)), Seq(ErgoValue.of(500000000L), ErgoValue.of(1))), h - 5)

  private def order(ctx: BlockchainContext, h: Int, by: Contract, repayment: Long = 2 * Erg, expiry: Long = 5000L, fee: Long = Fee): NodeBox =
    boxOf(ctx, UTXO(script(ZcKind.Order), fee + MinBox, Seq(tok(SigUsd, 4000L)), Seq(longs(repayment, Erg, repayment, h + 50000L,
      h + expiry, fee, 0L, 15000L, 60L), tokens(), bytes(hash(by)), bytes(expr(ZcExpression.OracleLiquidation)))), h - 10)

  private def offer(ctx: BlockchainContext, h: Int, by: Contract, capital: Long, fee: Long = Fee): NodeBox =
    boxOf(ctx, UTXO(script(ZcKind.LendOffer), capital, Seq.empty, Seq(bytes(hash(by)), longs(500L, 720L, 262800L, fee, Reserve,
      13000L, h + 5000L, 1L, 30L, 0L, 0L), bytes(offerRules()), longs(), ZcUserTransactions.bytesList(Seq.empty), bytes(""))), h - 10)

  /** A bond past maturity holding its debt, which anyone may split for `reserve`. */
  private def matured(ctx: BlockchainContext, h: Int, asset: String, reserve: Long = Reserve): NodeBox = boxOf(ctx, UTXO(script(ZcKind.Bond),
    2 * Erg + reserve, Seq(tok(asset, 2L)), Seq(bytes(asset), bytes(hash(borrower)), longs(2 * Erg, Erg, 2 * Erg, h - 10L, h - 100L, Fee, 0L),
      tokens(), bytes(expr(ZcExpression.AuctionLiquidation)), longs(reserve, h - 100L, h - 10L))), h - 100)

  /** A resolver whose index has each box's creating transaction, carrying every party's script. */
  private def resolver(chain: ScriptedChain, boxes: Seq[NodeBox], tracker: ZcTracker): ZcResolver = {
    val byTx = boxes.map(b => b.transactionId -> b).toMap
    doAnswer(inv => Success(byTx.get(inv.getArgument[String](0)).map(b => IndexedTransaction(b.transactionId, Seq.empty, Seq.empty,
      Seq(borrower, lender, long).map(c => IndexedBox(b.copy(ergoTree = c.ergoTreeHex), "", H - 90, 1L)), H - 90, 1, "", 0L, 0, 0L, 100))))
      .when(chain.api).indexedTransactionById(anyString())
    new ZcResolver(() => chain.api, tracker)
  }

  private def bookOf(h: Int, oracle: Option[NodeBox], boxes: Seq[NodeBox]): ZcBook = ZcBook.seeded(h, "00" * 32,
    boxes.map(b => ZcEntry(ZcBoxes.read(b).get, h - 100)), oracle.map(_ -> (h - 5)).toSeq, cut = false)

  /** What one pass makes of `boxes` in the first build that sees them: in this miner's block, or as a broadcast. */
  private def build(ctx: BlockchainContext, boxes: Seq[NodeBox], broadcast: Boolean): ZcBatchBuild = {
    val chain = new ScriptedChain
    val r = resolver(chain, boxes, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    val book = bookOf(H - 1, Some(oracle(ctx, H)), boxes)
    ZcBatchPlanner.warmCaches(book, ctx, r, SigmaFiBatchingConfig.Default, H - 1L)
    ZcBatchPlanner.build(ctx, wallet, book, r, SigmaFiBatchingConfig.Default, signingHeight = if (broadcast) H - 1 else H,
      minerFee = if (broadcast) Parameters.MinFee else 0L, feeTo = wallet.contract, slots = 10, allowance = CandidateBudget.Unbounded,
      deadline = None, broadcastWait = if (broadcast) Some(1) else None)
  }
  private def spent(b: ZcBatchBuild): Set[String] = b.txs.flatMap(_._1.spentIds).toSet
  private def bothWays(f: (BlockchainContext, Boolean) => Unit): Unit = client.execute { ctx: BlockchainContext =>
    Seq(false, true).foreach(b => withClue(if (b) "broadcast: " else "own block: ")(f(ctx, b))) }

  // ─── long scripts ────────────────────────────────────────────────────────

  "An order whose borrower's script is too long" should "leave the offer to the next order in the same build" in bothWays { (ctx, broadcast) =>
    // It pays most, and the offer has the capital for one
    val (bad, honest) = (order(ctx, H, long, repayment = 3 * Erg), order(ctx, H, borrower))
    val lend = offer(ctx, H, lender, Erg * 3 / 2)
    spent(build(ctx, Seq(bad, honest, lend), broadcast)) shouldBe Set(honest.boxId, lend.boxId)
  }

  "Offers whose owner's script is too long" should "leave the order to an honest offer in the same build" in bothWays { (ctx, broadcast) =>
    val bad = (4 to 6).map(n => offer(ctx, H, long, 50 * Erg, fee = n * Fee))
    val (honest, wanted) = (offer(ctx, H, lender, 10 * Erg), order(ctx, H, borrower))
    spent(build(ctx, bad ++ Seq(honest, wanted), broadcast)) shouldBe Set(honest.boxId, wanted.boxId)
  }

  "An ask whose seller's script is too long" should "leave the offer to the next ask in the same build" in client.execute { ctx: BlockchainContext =>
    val w = new ZcSeriesWorld(ctx, wallet, ZcMarket.SigUsd, H)
    val (bad, honest, lend) = (w.ask(w.seed / 2L, by = hash(long)), w.ask(w.seed / 100L * 98L), w.offer(w.seed))
    val boxes = Seq(w.pool(Nil), bad, honest, lend)
    val chain = new ScriptedChain
    doAnswer(inv => Success(Some(w.spent(w.minting)).filter(_ => inv.getArgument[String](0) == w.units))).when(chain.api).indexedBoxById(anyString())
    val r = resolver(chain, boxes, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    spent(ZcBatchPlanner.build(ctx, wallet, w.book(H - 1, w.oracle(H - 3), boxes: _*), r, SigmaFiBatchingConfig.Default, signingHeight = H,
      minerFee = 0L, feeTo = wallet.contract, slots = 10, allowance = CandidateBudget.Unbounded, deadline = None)) shouldBe
      Set(honest.boxId, lend.boxId)
  }

  "Refunds no box can hold" should "keep neither the rest of their pack nor other work from one build" in bothWays { (ctx, broadcast) =>
    // More of them than failures a build puts up with, each paying more than the honest work
    val bad = (1 to 20).map(i => order(ctx, H, long, expiry = -5L, fee = Reserve * 2L + i))
    val honest = Seq(matured(ctx, H, "31" * 32), order(ctx, H, borrower, expiry = -5L), offer(ctx, H, lender, 10 * Erg), order(ctx, H, borrower))
    val built = build(ctx, bad ++ honest, broadcast)
    spent(built) shouldBe honest.map(_.boxId).toSet
    built.failedIds shouldBe bad.map(_.boxId).toSet
  }

  "An order nothing can fill" should "leave a plan worked out before the block in use once it is skipped" in client.execute { ctx: BlockchainContext =>
    // Its R8 is no guard its script can read, which only signing shows
    val bad = boxOf(ctx, UTXO(script(ZcKind.Order), Fee + MinBox, Seq(tok(SigUsd, 4000L)), Seq(longs(3 * Erg, Erg, 3 * Erg, H + 50000L,
      H + 5000L, Fee, 0L, 15000L, 60L), tokens(), bytes(hash(borrower)), bytes(expr(ZcExpression.OracleLiquidation)), ErgoValue.of(42L))), H - 10)
    val (honest, lend) = (order(ctx, H, borrower), offer(ctx, H, lender, Erg * 3 / 2))
    val boxes = Seq(bad, honest, lend)
    // The first build to see it gives the offer the next order, and names it to be skipped
    val first = build(ctx, boxes, broadcast = false)
    (spent(first), first.failedIds) shouldBe ((Set(honest.boxId, lend.boxId), Set(bad.boxId)))
    val chain = new ScriptedChain
    val r = resolver(chain, boxes, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    val book = bookOf(H - 1, Some(oracle(ctx, H)), boxes)
    ZcBatchPlanner.precomputeMatches(book, r).uses(first.failedIds) shouldBe true
    val plan = ZcBatchPlanner.precomputeMatches(book, r, SigmaFiBatchingConfig.Default, first.failedIds)
    plan.runs(ZcMarket.Erg).takenBy.keySet shouldBe Set(honest.boxId)
    plan.matches(book, H - 1, r.generation, first.failedIds) shouldBe true
  }

  "An ask whose token has no proof to show" should "be passed over once the index was asked for it" in client.execute { ctx: BlockchainContext =>
    val chain = new ScriptedChain
    doAnswer(_ => Success(None)).when(chain.api).indexedBoxById(anyString())
    val ask = ZcBoxes.read(boxOf(ctx, UTXO(script(ZcKind.SaleOrder), 3 * MinBox, Seq(tok("42" * 32, 1L)), Seq(bytes(hash(borrower)),
      longs(Erg, 1L, 1L, H + 5000L))), H - 10)).get.asInstanceOf[ZcAsk]
    val r = resolver(chain, Seq(ask.box), new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    r.passedOver(ask) shouldBe false
    val before = r.generation
    r.boxBytes(ask.token.tokenId, ctx, new ZcBudget(1)) shouldBe None
    r.passedOver(ask) shouldBe true
    r.generation should be > before
  }

  "An offer under the least fee this client runs work for" should "keep no order from one that pays it" in client.execute { ctx: BlockchainContext =>
    // Each can pay for either order. In the second round the cheap one would hold what the other still wants
    val (cheap, good) = (offer(ctx, H, lender, 10 * Erg, fee = 2000000L), offer(ctx, H, lender, 10 * Erg))
    val orders = Seq(order(ctx, H, borrower), order(ctx, H, borrower, repayment = 3 * Erg))
    val chain = new ScriptedChain
    val r = resolver(chain, Seq(cheap, good) ++ orders, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    val built = ZcBatchPlanner.build(ctx, wallet, bookOf(H - 1, Some(oracle(ctx, H)), Seq(cheap, good) ++ orders), r,
      SigmaFiBatchingConfig.Default.copy(minActionFeeNanoErg = 3000000L), signingHeight = H, minerFee = 0L, feeTo = wallet.contract, slots = 10,
      allowance = CandidateBudget.Unbounded, deadline = None)
    built.txs should have size 2
    built.txs.flatMap(_._1.spentIds) should contain allElementsOf orders.map(_.boxId)
  }

  // ─── refusals by the node ────────────────────────────────────────────────

  /** A batcher over `boxes` at the offline node's tip, whose node takes a transaction unless it spends one of `refuses`. */
  private class Sending(boxes: BlockchainContext => Seq[NodeBox], refuses: Seq[NodeBox] => Set[String] = _ => Set.empty) {
    @volatile var answering = true
    @volatile var refusing = false
    /** The transactions the node's mempool holds, as the next walk finds them. */
    @volatile var standing = Set.empty[String]
    val ids = new ConcurrentLinkedQueue[String]()
    val (nodeContext, _, _) = FakeNodeContext(new ScriptedChain().api, numAddresses = 3)
    val tip: Int = nodeContext.getClient.execute { ctx: BlockchainContext => ctx.getHeight }
    val chain = new ScriptedChain
    chain.extend(tip - 40, tip)
    chain.indexed = tip
    val all: Seq[NodeBox] = nodeContext.getClient.execute { ctx: BlockchainContext => boxes(ctx) }
    chain.scans(all.map(LDNodeFixtures.indexed(_, tip - 5)): _*)
    val anchor: String = chain.header(tip).id
    val sent = new ConcurrentLinkedQueue[Set[String]]()
    when(chain.api.info()).thenReturn(Success(support.ChainFixtures.infoAt(tip).copy(bestFullHeaderId = Some(anchor))))
    doAnswer { inv =>
      val json = inv.getArgument[String](0)
      val tx = Json.parse(json)
      val inputs = (tx \ "inputs").as[Seq[JsObject]].map(i => (i \ "boxId").as[String]).toSet
      if (!answering) Failure(new RuntimeException("no answer in the test"))
      else if (refusing || inputs.exists(refuses(all))) Failure(_root_.node.NodeError.Rejected("refused by the test"))
      else { sent.add(inputs); ids.add((tx \ "id").as[String]); Success("\"" + (tx \ "id").as[String] + "\"") }
    }.when(chain.api).sendTransaction(anyString())
    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    val scripts: ZcResolver = resolver(chain, all, tracker)
    tracker.poke()
    awaitAssert(tracker.view.map(_.book.height) shouldBe Some(tip), 10.seconds, 50.millis)
    val engine = TestProbe()
    engine.setAutoPilot(new TestActor.AutoPilot {
      def run(sender: ActorRef, msg: Any): TestActor.AutoPilot = {
        msg match {
          case CompleteMempool.Refresh => sender ! CompleteMempool.Observation(1L, Some(CompleteMempool.Snapshot(anchor, standing,
            Set.empty, System.nanoTime(), transactions = Vector.empty)), None)
          case _: PinEngineInputs => sender ! true
          case _ => ()
        }
        this
      }
    })
    private val api = chain.api
    private val withApi = new configs.NodeContext {
      override def getNetwork: NetworkType = nodeContext.getNetwork
      override def getExplorerURL: String = nodeContext.getExplorerURL
      override def getClient: org.ergoplatform.appkit.ErgoClient = nodeContext.getClient
      override def getNodeWallet: NodeWallet = nodeContext.getNodeWallet
      override def getNodeKey: String = nodeContext.getNodeKey
      override def getNodeApi: _root_.node.NodeApi = api
      override def getNodeUrl: String = nodeContext.getNodeUrl
    }
    class Open extends ZcBatcher(withApi, SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(
      broadcast = false, scanIntervalMs = 3600000L)), servesCandidates = false, engine.ref, tracker, scripts, useTrueProp = false) {
      // Every walk here starts after the sends before it
      override protected def sendSettleNanos: Long = 0L
      def pass(refused: Map[String, String]): BroadcastResult = broadcastPass(Map.empty, refused)
      def recheck(): BroadcastResult = retryPass(Map.empty, Map.empty)
      def subscribes: Boolean = retryPublic
    }
    val batcher: TestActorRef[Open] = TestActorRef[Open](Props(new Open))
    /** One broadcast pass after another, each given what the ones before it refused, as the actor does. */
    def passes(n: Int): Seq[Set[String]] = {
      (1 to n).foldLeft(Map.empty[String, String])((refused, _) => refused ++ batcher.underlyingActor.pass(refused).refused)
      sent.asScala.toSeq
    }
  }

  "A pack the node refuses for one box" should "be sent again one box at a time, without that box" in {
    val s = new Sending(ctx => (1 to 4).map(i => matured(ctx, ctx.getHeight, f"$i%02x" * 32)), all => Set(all(1).boxId))
    val ids = s.all.map(_.boxId)
    // The actor keeps what a pass answers for as long as the box is open, so the box to skip for a while is not in it
    s.batcher.underlyingActor.pass(Map.empty).refused shouldBe empty
    s.sent.asScala.toSet shouldBe Seq(ids.head, ids(2), ids(3)).map(Set(_)).toSet
    // Only the box refused by itself is left out of the next pass
    s.sent.clear()
    s.passes(1).toSet shouldBe Set(Set(ids.head, ids(2), ids(3)))
  }

  "A pack the node gives no answer to" should "be sent again by the next pass" in {
    val s = new Sending(ctx => (1 to 3).map(i => matured(ctx, ctx.getHeight, f"$i%02x" * 32)))
    s.answering = false
    s.passes(1) shouldBe empty
    s.answering = true
    s.passes(1) shouldBe Seq(s.all.map(_.boxId).toSet)
  }

  "A broadcast that drops out of the mempool" should "be sent again by the next check, and one that stands left alone" in {
    val s = new Sending(ctx => (1 to 3).map(i => matured(ctx, ctx.getHeight, f"$i%02x" * 32)))
    val batcher = s.batcher.underlyingActor
    batcher.subscribes shouldBe true
    s.passes(1) shouldBe Seq(s.all.map(_.boxId).toSet)
    s.standing = s.ids.asScala.toSet
    (1 to 3).foreach(_ => batcher.recheck())
    s.sent should have size 1
    s.standing = Set.empty
    batcher.recheck()
    s.sent should have size 2
    s.sent.asScala.toSet should have size 1
  }

  it should "be left out only briefly when the node refuses it then, and a box it never took for the usual time" in {
    val s = new Sending(ctx => Seq(matured(ctx, ctx.getHeight, "01" * 32)))
    val batcher = s.batcher.underlyingActor
    s.passes(1) should have size 1
    s.refusing = true
    batcher.recheck()
    batcher.leftOut(s.all.head.boxId).get should be <= ZcInFlight.ResendHoldMs
    val never = new Sending(ctx => Seq(matured(ctx, ctx.getHeight, "01" * 32)))
    never.refusing = true
    never.passes(1) shouldBe empty
    never.batcher.underlyingActor.leftOut(never.all.head.boxId).get should be > ZcInFlight.ResendHoldMs
  }

  "A check on a new block" should "plan everything without waiting for the next scan" in {
    val s = new Sending(ctx => Seq(matured(ctx, ctx.getHeight, "01" * 32)))
    s.batcher.underlyingActor.recheck()
    s.sent should have size 1
  }

  // ─── collateral bought with the wallet's ERG ─────────────────────────────

  "A lot whose seller's script is too long" should "not take the pool another lot sells through" in {
    val tokenA = "aa" * 32
    val chain = new ScriptedChain
    val tip = H
    chain.extend(tip - 20, tip)
    chain.indexed = tip
    val anchor = chain.header(tip).id
    val (nodeContext, _, _) = FakeNodeContext(chain.api, numAddresses = 2)
    def lot(ctx: BlockchainContext, by: Contract, price: Long): NodeBox = boxOf(ctx, UTXO(script(ZcKind.LotAuction), MinBox, Seq(tok(tokenA, 5000L)),
      Seq(bytes(hash(by)), longs(price, price, tip - 10L, tip + 100L, tip + 500L, 0L))), tip - 10)
    val (pool, bad, better, honest) = nodeContext.getClient.execute { ctx: BlockchainContext =>
      (ArbFixtures.nativePool(ctx, ArbFixtures.id(1), tokenA, 1000 * Erg, 1000000L), lot(ctx, long, 1000L), lot(ctx, borrower, Erg),
        lot(ctx, borrower, 2 * Erg)) }
    chain.scans(Seq(pool, bad, better, honest).map(LDNodeFixtures.indexed(_, tip - 5)): _*)
    val pools = new PoolTracker(() => chain.api, NetworkType.MAINNET, ExecutionContext.global, retryMs = 20L)
    pools.follow(tip, anchor)
    awaitAssert(pools.latest.map(_.headerId) shouldBe Some(anchor), 10.seconds, 50.millis)
    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    val scripts = resolver(chain, Seq(bad, better, honest), tracker)
    tracker.poke()
    awaitAssert(tracker.view.map(_.book.headerId) shouldBe Some(anchor), 10.seconds, 50.millis)
    val observed = CompleteMempool.Observation(1L, Some(CompleteMempool.Snapshot(anchor, Set.empty, Set.empty, System.nanoTime(),
      transactions = Vector.empty)), None)
    val settings = SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(scanIntervalMs = 3600000L,
      broadcast = false), collateralArb = ZcCollateralArbConfig.Default)
    def tried(answer: ZcMempoolPlan => Try[JsObject], passes: Int = 1): Seq[String] = {
      val asked = new ConcurrentLinkedQueue[String]()
      val ref = TestActorRef[ZcBatcher](Props(new ZcBatcher(nodeContext, settings, servesCandidates = false, TestProbe().ref, tracker, scripts,
        useTrueProp = false, pools = Some(pools)) {
        override protected def submitArb(planned: ZcMempoolPlan): Try[JsObject] = { asked.add(planned.targetId); answer(planned) }
      }))
      try Seq.fill(passes)(()).foreach(_ => nodeContext.getClient.execute { ctx: BlockchainContext =>
        ref.underlyingActor.collateralArbPass(ctx, tracker.book.get, observed, Set.empty, tip + 1) })
      finally system.stop(ref)
      asked.asScala.toSeq
    }
    val refusal = Json.obj("outcome" -> EngineBroadcast.Rejected, "reason" -> "refused by the test")
    val accepted = Json.obj("outcome" -> EngineBroadcast.Accepted, "txId" -> "ab" * 32)
    // The box of a seller nobody can pay is never tried, and one refused for another reason leaves the pool to the next,
    // in the pass that hears of it and in those that hold it back
    tried(p => Success(if (p.targetId == better.boxId) refusal else accepted), passes = 2) shouldBe
      Seq(better.boxId, honest.boxId, honest.boxId)
  }
}
