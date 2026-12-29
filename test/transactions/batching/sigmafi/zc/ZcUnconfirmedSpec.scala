package transactions.batching.sigmafi.zc

import akka.actor.{ActorRef, ActorSystem, Props}
import akka.testkit.{TestActor, TestActorRef, TestKit, TestProbe}
import configs.{BatchingConfig, SigmaFiBatchingConfig, ZcConfig}
import mutations.NodeWallet
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, NetworkType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{doAnswer, when}
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.{BeforeAndAfterAll, LoneElement}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import state.synchronization.CompleteMempool
import state.synchronization.CompleteMempool.MempoolTx
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, IncludeExisting, Supersede}
import transactions.candidate.CandidateBundle
import transactions.engine.wallet.EngineWalletMessages.PinEngineInputs
import work.lithos.mutations.{Contract, Token, UTXO}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success}

/** Work on boxes that have not confirmed: broadcasts chained on the mempool, and placements carried into this miner's block. */
class ZcUnconfirmedSpec extends TestKit(ActorSystem("zc-unconfirmed-spec", ZcBatcherSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with LoneElement {

  import ZcFixtures._

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val MinBox = ZcBoxes.MinBox
  private val Fee = 5000000L
  private val wallet = NodeWallet(FakeNodeContext.proverWith(FakeNodeContext.offlineClient(), 3))
  private val borrower: Contract = Contract.fromErgoContract(wallet.addresses(1).toErgoContract)
  private val lender: Contract = Contract.fromErgoContract(wallet.addresses(2).toErgoContract)
  private def hash(c: Contract): String = Hex.toHexString(c.hashedPropBytes)

  private var made = 20000
  private def boxOf(ctx: BlockchainContext, u: UTXO, at: Int): NodeBox = {
    made += 1
    val in = u.setCreationHeight(at).toInput(ctx, ErgoId.create(f"$made%064x"), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  }
  private def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def script(kind: ZcKind): Contract = ZcContracts.script(kind, if (kind.perMarket) Some(ZcMarket.Erg) else None).contract

  /** A node at `tip` whose confirmed boxes are `confirmed`, with a mempool a test fills, and a batcher over it. */
  private class World(confirmed: World => Seq[NodeBox], change: BatchingConfig => BatchingConfig = identity, wait0: Int = 0) {
    @volatile var pool = Vector.empty[MempoolTx]
    /** Why the node refuses what is sent, when it does. */
    @volatile var refusal = Option.empty[String]
    @volatile var sent = Vector.empty[NodeTransaction]
    val (nodeContext, _, _) = FakeNodeContext(new ScriptedChain().api, numAddresses = 3)
    val tip: Int = nodeContext.getClient.execute { ctx: BlockchainContext => ctx.getHeight }
    val chain = new ScriptedChain
    chain.extend(tip - 40, tip)
    chain.indexed = tip
    val anchor: String = chain.header(tip).id

    def make(u: UTXO, at: Int = tip - 10): NodeBox = nodeContext.getClient.execute { ctx: BlockchainContext => boxOf(ctx, u, at) }
    def order(repayment: Long = 2 * Erg, by: Contract = borrower, at: Int = tip): NodeBox = make(UTXO(script(ZcKind.Order), Fee + MinBox,
      Seq(tok(ZcContracts.SigUsdId, 4000L)), Seq(longs(repayment, Erg, repayment, tip + 50000L, tip + 5000L, Fee, 0L, 15000L, 60L), tokens(),
        bytes(hash(by)), bytes(expr(ZcExpression.OracleLiquidation)))), at)
    def offer(capital: Long = 10 * Erg, at: Int = tip - 10): NodeBox = make(UTXO(script(ZcKind.LendOffer), capital, Seq.empty,
      Seq(bytes(hash(lender)), longs(500L, 720L, 262800L, Fee, 50000000L, 13000L, tip + 5000L, 1L, 30L, 0L, 0L), bytes(offerRules()), longs(),
        ZcUserTransactions.bytesList(Seq.empty), bytes(""))), at)
    def oracle: NodeBox = make(UTXO(Contract.SIGMA_TRUE, MinBox, Seq(tok(ZcContracts.OracleNft, 1L)),
      Seq(ErgoValue.of(500000000L), ErgoValue.of(1))), tip - 5)
    def coin(by: Contract = borrower): NodeBox = make(UTXO(by, 5 * Erg))

    private val known = scala.collection.concurrent.TrieMap.empty[String, NodeBox]
    /** A transaction spending `in` and making `out`, whose change shows its owner's script. */
    def tx(in: Seq[NodeBox], out: Seq[NodeBox], shows: Option[Contract] = Some(borrower)): MempoolTx = {
      in.foreach(b => known += b.boxId -> b)
      val id = out.headOption.fold(coin().transactionId)(_.transactionId)
      MempoolTx(id, NodeTransaction(id, in.map(b => NodeInput(b.boxId, NodeSpendingProof.empty)), Seq.empty, out ++ shows.map(coin(_))), 400)
    }
    /** `box` placed by a wallet. */
    def placing(box: NodeBox, shows: Option[Contract] = Some(borrower)): MempoolTx = tx(Seq(coin()), Seq(box), shows)

    val all: Seq[NodeBox] = confirmed(this) :+ oracle
    chain.scans(all.map(LDNodeFixtures.indexed(_, tip - 5)): _*)
    when(chain.api.info()).thenReturn(Success(support.ChainFixtures.infoAt(tip).copy(bestFullHeaderId = Some(anchor))))
    doAnswer(inv => Success(inv.getArgument[Seq[String]](0).flatMap(known.get))).when(chain.api).boxesWithPoolByIds(any[Seq[String]]())
    doAnswer(inv => Success(all.find(_.transactionId == inv.getArgument[String](0)).map(b => IndexedTransaction(b.transactionId, Seq.empty, Seq.empty,
      Seq(borrower, lender).map(c => IndexedBox(b.copy(ergoTree = c.ergoTreeHex), "", tip - 5, 1L)), tip - 5, 1, "", 0L, 0, 0L, 100))))
      .when(chain.api).indexedTransactionById(anyString())
    doAnswer(_ => Success(None)).when(chain.api).indexedBoxById(anyString())
    doAnswer { inv =>
      val body = NodeCodecs.transaction(new com.google.gson.JsonParser().parse(inv.getArgument[String](0)).getAsJsonObject)
      refusal match {
        case Some(why) => Failure(_root_.node.NodeError.Rejected(why))
        case None => sent :+= body; Success("\"" + body.id + "\"")
      }
    }.when(chain.api).sendTransaction(anyString())

    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    val resolver = new ZcResolver(() => chain.api, tracker)
    tracker.poke()
    awaitAssert(tracker.view.map(_.book.height) shouldBe Some(tip), 10.seconds, 50.millis)

    private var revision = 0L
    def snapshot: CompleteMempool.Snapshot = CompleteMempool.Snapshot(anchor, pool.map(_.id).toSet,
      pool.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime(), transactions = pool)
    /** Puts `txs` in the mempool, seen by the tracker. */
    def add(txs: MempoolTx*): Unit = {
      pool ++= txs
      revision += 1
      tracker.observe(CompleteMempool.Observation(revision, Some(snapshot), None))
      awaitAssert(tracker.view.flatMap(_.mempool).map(_.read.keySet) shouldBe
        Some(pool.flatMap(_.body.outputs).filter(ZcBoxes.read(_).isDefined).map(_.boxId).toSet), 10.seconds, 20.millis)
    }
    /** What was broadcast, in the mempool. */
    def settle(): Unit = add(sent.filterNot(t => pool.exists(_.id == t.id)).map(t => MempoolTx(t.id, t, 900)): _*)

    val engine = TestProbe()
    engine.setAutoPilot(new TestActor.AutoPilot {
      def run(sender: ActorRef, msg: Any): TestActor.AutoPilot = {
        msg match {
          case CompleteMempool.Refresh => sender ! CompleteMempool.Observation(revision, Some(snapshot), None)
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
    private val settings = SigmaFiBatchingConfig.Default.copy(broadcastAfterBlocks = wait0, batching = change(SigmaFiBatchingConfig.Default.batching
      .copy(broadcast = false, scanIntervalMs = 3600000L)))
    class Open extends ZcBatcher(withApi, settings, servesCandidates = true, engine.ref, tracker, resolver, useTrueProp = false) {
      override protected def sendSettleNanos: Long = 0L
      def recheck(): Unit = retryPass(Map.empty, Map.empty)
      def scan(): Unit = discover()
      def block(slots: Int): Seq[CandidateBundle] = executions(Map.empty, tip + 1, slots, 10.seconds.fromNow)
    }
    val batcher: Open = TestActorRef[Open](Props(new Open)).underlyingActor
    def inputs(t: NodeTransaction): Set[String] = t.inputs.map(_.boxId).toSet
  }

  // ─── broadcasts ──────────────────────────────────────────────────────────

  "A check" should "fill an order before it confirms, and the next one from what that fill leaves" in {
    val w = new World(w => Seq(w.offer()))
    val first = w.order()
    w.add(w.placing(first))
    w.batcher.recheck()
    w.inputs(w.sent.loneElement) shouldBe Set(first.boxId, w.all.head.boxId)

    // The offer's continuation is unconfirmed too
    w.settle()
    w.batcher.recheck()
    w.sent should have size 1
    val rest = w.sent.head.outputs.find(o => ZcBoxes.read(o).exists(_.isInstanceOf[ZcOffer])).get
    val second = w.order()
    w.add(w.placing(second))
    w.batcher.recheck()
    w.sent should have size 2
    w.inputs(w.sent.last) shouldBe Set(second.boxId, rest.boxId)
  }

  it should "wait for the order to confirm when told to, by either setting" in {
    Seq(new World(w => Seq(w.offer()), _.copy(broadcastMempoolOrders = false)), new World(w => Seq(w.offer()), wait0 = 1)).foreach { w =>
      w.add(w.placing(w.order()))
      w.batcher.recheck()
      w.sent shouldBe empty
    }
  }

  it should "leave an order whose owner is not disclosed, and one from a later height, to their confirmation" in {
    val w = new World(w => Seq(w.offer()))
    val hidden = w.order()
    w.add(w.placing(hidden, shows = None), w.placing(w.order(at = w.tip + 1)))
    w.batcher.recheck()
    w.sent shouldBe empty
    // It takes no part in the plan, so it holds nothing back there
    def taken: Set[String] = ZcUnconfirmed.tips(w.tracker.book.get, w.tracker.view.get.mempool.get, w.snapshot, w.resolver,
      ZcUnconfirmed.Limits(64, 4), w.tip).unconfirmed
    taken shouldBe empty
    w.resolver.learn(Map(hash(borrower) -> borrower.ergoTreeHex))
    taken shouldBe Set(hidden.boxId)
  }

  it should "leave boxes out only briefly when another transaction got there first" in {
    val w = new World(w => Seq(w.offer()))
    val order = w.order()
    w.add(w.placing(order))
    w.refusal = Some("Double spending attempt")
    w.batcher.recheck()
    w.batcher.leftOut(order.boxId).get should be <= ZcInFlight.ResendHoldMs
    val other = new World(w => Seq(w.offer()))
    val refused = other.order()
    other.add(other.placing(refused))
    other.refusal = Some("Script reduced to false")
    other.batcher.recheck()
    other.batcher.leftOut(refused.boxId).get should be > ZcInFlight.ResendHoldMs
  }

  it should "not send what reads a box still unconfirmed, which this miner's block can order" in {
    val w = new World(w => Seq(w.offer()))
    val order = w.order()
    w.add(w.placing(order))
    w.batcher.recheck()
    w.settle()
    // The lender sells the new bond's unit, and the offer that made the bond has the capital to buy it: only the bond is read
    val ask = w.make(UTXO(script(ZcKind.SaleOrder), 3 * MinBox, Seq(tok(order.boxId, 1L)), Seq(bytes(hash(lender)),
      longs(Erg, 1L, 1L, w.tip + 5000L))), w.tip)
    w.add(w.placing(ask, shows = Some(lender)))
    val book = ZcUnconfirmed.tips(w.tracker.book.get, w.tracker.view.get.mempool.get, w.snapshot, w.resolver, ZcUnconfirmed.Limits(64, 4), w.tip)
    val planned = w.nodeContext.getClient.execute { ctx: BlockchainContext => ZcBatchPlanner.build(ctx, w.nodeContext.getNodeWallet, book, w.resolver,
      SigmaFiBatchingConfig.Default, w.tip, 1000000L, wallet.contract, 10, transactions.candidate.CandidateBudget.Unbounded, None, broadcastWait = Some(0)) }
    planned.txs.loneElement._1.spentIds should contain(ask.boxId)
    w.batcher.recheck()
    w.sent should have size 1
  }

  "The boxes taken from the mempool" should "be bounded, a few from each transaction" in {
    val w = new World(_ => Nil)
    def many(n: Int): MempoolTx = w.tx(Seq(w.coin()), Seq.fill(n)(w.order()))
    val (crowd, single) = (many(30), w.placing(w.order()))
    w.add(crowd, single)
    def tips(limits: ZcUnconfirmed.Limits): Set[String] =
      ZcUnconfirmed.tips(w.tracker.book.get, w.tracker.view.get.mempool.get, w.snapshot, w.resolver, limits, w.tip).unconfirmed
    tips(ZcUnconfirmed.Limits(64, 4)) should (have size 5 and contain(single.body.outputs.head.boxId))
    tips(ZcUnconfirmed.Limits(2, 4)) should (have size 2 and contain(single.body.outputs.head.boxId))
  }

  // ─── this miner's block ──────────────────────────────────────────────────

  "This miner's block" should "carry the placement with the fill, fee-less, in place of a broadcast of it" in {
    val w = new World(w => Seq(w.offer()))
    val order = w.order()
    val placement = w.placing(order)
    w.add(placement)
    w.batcher.recheck()
    w.settle()
    val bundle = w.batcher.block(10).loneElement
    bundle.members.map(_.kind) shouldBe Vector(CandidateTx.MempoolAncestor, ZcBatchTransactions.KindMatchOrder)
    bundle.members.head.id shouldBe placement.id
    bundle.members.last.inputIds shouldBe Set(order.boxId, w.all.head.boxId)
    bundle.interactions should contain allOf(ChainFromMempool(placement.id), IncludeExisting(placement.id), Supersede(Set(w.sent.head.id)))
    bundle.carriesItsParents shouldBe true
    // The whole fee reaches the block, where the broadcast paid a miner fee
    bundle.capital.map(_.value).sum shouldBe Fee
    // Matches worked out ahead see the same boxes, and give the same block
    w.batcher.scan()
    w.batcher.block(10).loneElement.members.map(_.inputIds) shouldBe bundle.members.map(_.inputIds)
  }

  it should "carry a placement again once the node dropped it for being in the last candidate" in {
    val w = new World(w => Seq(w.offer()))
    w.add(w.placing(w.order()))
    val before = w.batcher.block(10).loneElement
    w.pool = Vector.empty
    w.batcher.block(10).loneElement.members.map(_.inputIds) shouldBe before.members.map(_.inputIds)
  }

  it should "fill an order placed after the matches were last worked out" in {
    val w = new World(w => Seq(w.offer()))
    w.resolver.learn(Seq(borrower, lender).map(c => hash(c) -> c.ergoTreeHex).toMap)
    w.batcher.scan()
    w.batcher.block(10) shouldBe empty
    w.add(w.placing(w.order()))
    w.batcher.block(10) should have size 1
  }

  it should "count what it carries towards its transactions, and work confirmed boxes alone when it may carry none" in {
    val w = new World(w => Seq(w.offer(), w.order(at = w.tip - 10)))
    w.add(w.placing(w.order()), w.placing(w.order()))
    def members(slots: Int): Int = w.batcher.block(slots).map(_.members.size).sum
    members(10) shouldBe 5
    (1 to 5).foreach(n => members(n) should be <= n)
    val none = new World(w => Seq(w.offer()), _.copy(maxAncestorTxs = 0))
    none.add(none.placing(none.order()))
    none.batcher.block(10) shouldBe empty
  }

  it should "leave an order its owner is taking back, and one not placed from wallet boxes alone" in {
    val w = new World(w => Seq(w.offer()))
    val (taken, odd) = (w.order(), w.order())
    val script = w.make(UTXO(Contract.SIGMA_TRUE, Erg))
    w.add(w.placing(taken), w.tx(Seq(taken, w.coin()), Seq.empty), w.tx(Seq(script), Seq(odd)))
    w.batcher.block(10) shouldBe empty
  }

  // ─── proofs ──────────────────────────────────────────────────────────────

  "A claim minted in the mempool" should "be proven from there, and its miss last a block at most" in {
    val w = new World(w => Seq(w.offer()))
    val order = w.order()
    w.add(w.placing(order))
    w.batcher.recheck()
    w.settle()
    w.nodeContext.getClient.execute { ctx: BlockchainContext =>
      w.resolver.knownOrigin(order.boxId).map(_.height) shouldBe Some(None)
      val reads = w.resolver.reads.get
      w.resolver.boxBytes(order.boxId, ctx, new ZcBudget(5)).map(bs => Hex.toHexString(scorex.crypto.hash.Blake2b256.hash(bs))) shouldBe
        Some(order.boxId)
      w.resolver.reads.get shouldBe reads
      // An unspent box, as the index has the minter of a token whose mint it has not seen
      doAnswer(_ => Success(Some(IndexedBox(order, "", w.tip, 1L)))).when(w.chain.api).indexedBoxById(anyString())
      val asked = "42" * 32
      w.resolver.origin(asked, new ZcBudget(5)) shouldBe None
      w.resolver.unproven(asked) shouldBe true
    }
    w.chain.extend(w.tip + 1, w.tip + 1)
    w.tracker.follow(w.tip + 1, w.chain.header(w.tip + 1).id)
    awaitAssert(w.tracker.view.map(_.book.height) shouldBe Some(w.tip + 1), 10.seconds, 50.millis)
    w.resolver.unproven("42" * 32) shouldBe false
  }
}
