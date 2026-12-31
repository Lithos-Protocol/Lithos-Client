package transactions.batching.arb

import akka.actor.{ActorSystem, Props}
import akka.testkit.{TestActorRef, TestKit, TestProbe}
import com.typesafe.config.ConfigFactory
import configs.{ArbConfig, BatchingConfig, ZcConfig}
import node.model.{IndexedBox, IndexedTransaction}
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcKind, ZcMarket}
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.sigmafi.zc.{ZcBoxes, ZcFixtures, ZcResolver, ZcSaleWorld, ZcTracker}
import transactions.batching.tracking.{ScriptedChain, TrackerFixtures}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, PrepareBlockTxs, RequestArbTxs}
import work.lithos.mutations.{Contract, UTXO}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.Success

object ArbStageSpec {
  val config: com.typesafe.config.Config = ConfigFactory.parseString("akka.test.single-expect-default = 20s")
    .withFallback(ConfigFactory.parseResources("application.conf").resolve())
}

/**
 * The arb stage on a scripted chain, a real pool tracker and the stake at its arb address. These pin that a
 * round is answered with a signed cycle once the tracker has read the block being built on, that a refresh with
 * nothing changed answers with the same cycles without building them again, that a block moving a pool is built
 * on its new box, that a new parent at the same height is built on rather than answered from the last build,
 * and that a round on a block the tracker was never told of, or with the stake paused, gets nothing.
 */
class ArbStageSpec extends TestKit(ActorSystem("arb-stage-spec", ArbStageSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll {
  import ArbFixtures._
  import TrackerFixtures.tx

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val tip = 1908200

  "Protected preparation" should "park the first ask, coalesce tips and signal a missed deadline once" in {
    import scala.concurrent.{ExecutionContext, Future, Promise}
    import transactions.candidate.BlockTxMessages.RequestProtectedArbTxs
    val chain = new ScriptedChain
    chain.extend(tip - 1, tip + 3)
    chain.indexed = tip
    val (node, _, wallet) = FakeNodeContext(chain.api, numAddresses = 1)
    val stakes = new ArbStake(() => chain.api, stakeContract(wallet), node.getNetwork, 10 * Erg)
    val starts = TestProbe()
    val owner = TestProbe()
    val asks = TestProbe()
    val ids = Vector.tabulate(4)(i => chain.header(tip + i).id)
    val waits = ids.map(_ -> Promise[Unit]()).toMap
    val controlled = new ArbStage.Preparation {
      def ready(parent: String): Boolean = waits(parent).isCompleted
      def prepare(parent: String, observation: () => Option[Set[String]])(implicit worker: ExecutionContext): Future[Unit] = {
        starts.ref ! parent
        waits(parent).future
      }
    }
    val stage = system.actorOf(Props(new ArbStage(node, ArbConfig.Default, BatchingConfig.Default, Set.empty,
      TrackerFixtures.tracker(chain), stakes, useTrueProp = false, buildBudgetMs = 2400L) {
      override protected def preparation: Option[ArbStage.Preparation] = Some(controlled)
    }))
    val genesis = stratum.CollateralData("id", "{}", "pk", Array.emptyByteArray, Array.emptyByteArray, "c", "a")
    def ask(i: Int): Unit = asks.send(stage, RequestProtectedArbTxs(
      RequestArbTxs(tip + i + 1, 0, refresh = false, Seq.empty), ids(i), genesis))
    def prepare(i: Int): Unit = owner.send(stage, PrepareBlockTxs(tip + i + 1, 1, ids(i)))
    prepare(0)
    starts.expectMsg(ids(0))
    ask(0)
    asks.expectNoMessage(80.millis)
    waits(ids(0)).success(())
    asks.expectMsgType[BlockTxsReady]
    owner.expectNoMessage(80.millis)
    prepare(1)
    starts.expectMsg(ids(1))
    prepare(2)
    prepare(3)
    // A stale ask also acts as a mailbox barrier before the old worker completes.
    owner.send(stage, RequestProtectedArbTxs(RequestArbTxs(tip + 2, 1, false, Seq.empty), ids(1), genesis))
    owner.expectMsgType[BlockTxsReady]
    waits(ids(1)).success(())
    starts.expectMsg(ids(3))
    ask(3)
    asks.expectMsgType[BlockTxsReady](2.seconds)
    waits(ids(3)).success(())
    owner.expectMsg(ArbStage.ProtectedReady(ids(3), "id"))
    owner.expectNoMessage(100.millis)
    system.stop(stage)
  }

  "The arb stage" should "offer a signed cycle on the tracked pools, and the same cycles on a refresh without rebuilding" in {
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val (cheap, dear, dearer, dearest) = nodeContext.getClient.execute { ctx =>
      (nativePool(ctx, id(1), id(101), 1000 * Erg, 1000000000000L),
        nativePool(ctx, id(2), id(101), 1100 * Erg, 1000000000000L),
        nativePool(ctx, id(2), id(101), 1200 * Erg, 1000000000000L),
        nativePool(ctx, id(2), id(101), 1300 * Erg, 1000000000000L))
    }
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    // The stake sits at the arb address, where the index lists it and the UTXO set holds it; no wallet is asked
    val stakeBox = nodeContext.getClient.execute(ctx => arbStakeBox(ctx, wallet, 12 * Erg))
    chain.scans(LDNodeFixtures.indexed(cheap, tip - 5), LDNodeFixtures.indexed(dear, tip - 5),
      LDNodeFixtures.indexed(stakeBox, tip - 5))
    when(api.indexerEnabled).thenReturn(true)
    when(api.boxById(anyString())).thenAnswer { inv =>
      Success(Some(stakeBox).filter(_.boxId == inv.getArgument[String](0)))
    }

    val stakes = new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg)
    val tracker = TrackerFixtures.tracker(chain)
    val stage = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(enabled = true),
      BatchingConfig.Default, Set.empty, tracker, stakes, useTrueProp = false, buildBudgetMs = 10000L)))
    val probe = TestProbe()

    stage ! PrepareBlockTxs(tip + 1, 8, chain.header(tip).id)
    var first: BlockTxsReady = null
    awaitAssert({
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = false, Seq.empty))
      first = probe.expectMsgType[BlockTxsReady]
      first.blockHeight shouldBe tip + 1
      first.bundles should not be empty
    }, 30.seconds, 300.millis)
    // A ten percent gap: the stake caps each pass at 10 ERG, so the pair is taken again while it still pays
    first.bundles.foreach(_.members.size shouldBe 2)
    first.bundles.size should be <= 4
    withClue("the first cycle starts from the box at the arb address and no cycle spends a wallet box: ") {
      first.bundles.head.members.head.inputIds should contain(stakeBox.boxId)
      stakes.current.map(_.boxId) shouldBe Some(stakeBox.boxId)
    }
    chain.scanPages.get should be > 0
    val scanned = chain.scanPages.get

    withClue("a refresh with the same stake, basis and parent answers with the build it already made: ") {
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = true, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles should be theSameInstanceAs first.bundles
    }

    withClue("the next block moves a pool: its new box is read from the block, with no scan: ") {
      chain.extend(tip + 1, tip + 1)
      chain.block(tip + 1, tx("t", Seq(dear.boxId), Seq(dearer)))
      stage ! PrepareBlockTxs(tip + 2, 8, chain.header(tip + 1).id)
      awaitAssert({
        probe.send(stage, RequestArbTxs(tip + 2, 8, refresh = false, Seq.empty))
        val next = probe.expectMsgType[BlockTxsReady]
        next.bundles should not be empty
        val spent = next.bundles.flatMap(_.members).flatMap(_.inputIds).toSet
        spent should contain(dearer.boxId)
        spent should not contain dear.boxId
      }, 30.seconds, 300.millis)
      chain.scanPages.get shouldBe scanned
    }

    withClue("a new parent at the same height that moves the pool elsewhere is built on, not answered from the " +
      "last build, and undone without a scan: ") {
      chain.extend(tip + 1, tip + 1, branch = 1)
      chain.block(tip + 1, tx("u", Seq(dear.boxId), Seq(dearest)))
      stage ! PrepareBlockTxs(tip + 2, 8, chain.header(tip + 1).id)
      awaitAssert({
        probe.send(stage, RequestArbTxs(tip + 2, 8, refresh = true, Seq.empty))
        val spent = probe.expectMsgType[BlockTxsReady].bundles.flatMap(_.members).flatMap(_.inputIds).toSet
        spent should contain(dearest.boxId)
        spent should not contain dearer.boxId
      }, 30.seconds, 300.millis)
      chain.scanPages.get shouldBe scanned
    }

    withClue("a block the tracker was never told of gets no cycles: ") {
      probe.send(stage, RequestArbTxs(tip + 5, 8, refresh = false, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
    }

    withClue("a paused stake gets no cycles, on a block that had them: ") {
      stakes.pause()
      probe.send(stage, RequestArbTxs(tip + 2, 8, refresh = true, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
    }
  }

  it should "search again at the same height after a build whose time for SigmaFi collateral ran out" in {
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 2)
    val (cheap, dear, stakeBox, loan) = nodeContext.getClient.execute { ctx =>
      (nativePool(ctx, id(1), id(101), 1000 * Erg, 1000000000000L), nativePool(ctx, id(2), id(101), 1100 * Erg, 1000000000000L),
        arbStakeBox(ctx, wallet, 12 * Erg),
        new ZcSaleWorld(ctx, wallet, tip + 1).loan(ZcMarket.Erg, 5 * Erg, ZcBoxes.MinBox, Seq(id(101) -> 20000000000L), since = 60L).record.box)
    }
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    chain.scans(Seq(cheap, dear, stakeBox, loan).map(LDNodeFixtures.indexed(_, tip - 5)): _*)
    when(api.indexerEnabled).thenReturn(true)
    when(api.boxById(anyString())).thenAnswer(inv => Success(Some(stakeBox).filter(_.boxId == inv.getArgument[String](0))))
    Seq(9000L -> true, 1L -> false).foreach { case (budget, reused) => withClue(s"$budget ms for collateral: ") {
      val zc = new ZcTracker(() => api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
      zc.follow(tip, chain.header(tip).id)
      awaitAssert(zc.book.map(_.boxes.keySet) shouldBe Some(Set(loan.boxId)), 30.seconds, 50.millis)
      val stage = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(zcBuildBudgetMs = budget), BatchingConfig.Default, Set.empty,
        TrackerFixtures.tracker(chain), new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg), useTrueProp = false,
        buildBudgetMs = 40000L, zcTracker = Some(zc), zcResolver = Some(new ZcResolver(() => api, zc)))))
      val probe = TestProbe()
      def ask(): BlockTxsReady = {
        probe.send(stage, RequestArbTxs(tip + 1, 12, refresh = true, Seq.empty))
        probe.expectMsgType[BlockTxsReady]
      }
      stage ! PrepareBlockTxs(tip + 1, 12, chain.header(tip).id)
      var first = ask()
      awaitAssert({ first = ask(); first.bundles should not be empty }, 30.seconds, 300.millis)
      (ask().bundles eq first.bundles) shouldBe reused
      system.stop(stage)
    }}
  }


  it should "try defaulted collateral that failed to sign again after 10 minutes, and any other box after an hour" in {
    import ZcFixtures.{bytes, longs}
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 2)
    // Neither hashes to its id, which shows only once it is signed for
    val (pool, loan, lot) = nodeContext.getClient.execute { ctx =>
      val w = new ZcSaleWorld(ctx, wallet, tip + 1)
      (nativePool(ctx, id(1), id(101), 1000 * Erg, 1000000000000L),
        w.loan(ZcMarket.Erg, 5 * Erg, ZcBoxes.MinBox, Seq(id(101) -> 20000000000L), since = 60L).record.box.copy(boxId = "ee" * 32),
        w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.LotAuction, Some(ZcMarket.Erg)).contract, 3000000L, Seq(w.tok(id(101), 20000000000L)),
          Seq(bytes(w.borrowerHash), longs(2 * Erg, 2 * Erg, tip - 10L, tip + 100L, tip + 500L, 2000000L))))).copy(boxId = "ef" * 32))
    }
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    chain.scans(Seq(pool, loan, lot).map(LDNodeFixtures.indexed(_, tip - 5)): _*)
    when(api.boxById(anyString())).thenReturn(Success(None))
    when(api.indexedTransactionById(anyString())).thenAnswer { inv =>
      val seller = Contract.fromErgoContract(wallet.addresses(1).toErgoContract).ergoTreeHex
      Success(Some(IndexedTransaction(inv.getArgument[String](0), Nil, Nil, Seq(IndexedBox(lot.copy(ergoTree = seller), "", tip - 5, 1L)), tip - 5, 1, "", 0L, 0, 0L, 100)))
    }
    val zc = new ZcTracker(() => api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    zc.follow(tip, chain.header(tip).id)
    awaitAssert(zc.book.map(_.boxes.keySet) shouldBe Some(Set(loan.boxId, lot.boxId)), 30.seconds, 50.millis)
    @volatile var now = 1000000000000L
    val stage = TestActorRef[ArbStage](Props(new ArbStage(nodeContext, ArbConfig.Default, BatchingConfig.Default, Set.empty, TrackerFixtures.tracker(chain),
      new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg), useTrueProp = false, buildBudgetMs = 20000L,
      zcTracker = Some(zc), zcResolver = Some(new ZcResolver(() => api, zc))) { override protected def clockMs: Long = now }))
    val probe = TestProbe()
    def left(): Set[String] = stage.underlyingActor.zcRefused.boxes
    stage ! PrepareBlockTxs(tip + 1, 12, chain.header(tip).id)
    awaitAssert({
      probe.send(stage, RequestArbTxs(tip + 1, 12, refresh = true, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
      left() shouldBe Set(loan.boxId, lot.boxId)
    }, 30.seconds, 300.millis)
    val began = now
    now = began + 599999L
    left() shouldBe Set(loan.boxId, lot.boxId)
    now = began + 600000L
    left() shouldBe Set(lot.boxId)
    now = began + 3600000L
    left() shouldBe empty
    system.stop(stage)
  }


  it should "build again at the same height when a swap enters the mempool, carrying it ahead of the cycle behind it" in {
    import node.model.{NodeInput, NodeSpendingProof, NodeTransaction}
    import state.synchronization.CompleteMempool
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val swapId = "5a" * 32
    val (cheap, dear, swapped) = nodeContext.getClient.execute { ctx =>
      (nativePool(ctx, id(1), id(101), 1000 * Erg, 1000000000000L),
        nativePool(ctx, id(2), id(101), 1100 * Erg, 1000000000000L),
        // A trader buys the token from the dear pool, which leaves it dearer still
        nativePool(ctx, id(2), id(101), 1150 * Erg, 957000000000L, txId = swapId))
    }
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    val stakeBox = nodeContext.getClient.execute(ctx => arbStakeBox(ctx, wallet, 12 * Erg))
    chain.scans(LDNodeFixtures.indexed(cheap, tip - 5), LDNodeFixtures.indexed(dear, tip - 5),
      LDNodeFixtures.indexed(stakeBox, tip - 5))
    when(api.indexerEnabled).thenReturn(true)
    when(api.boxById(anyString())).thenAnswer { inv =>
      Success(Some(stakeBox).filter(_.boxId == inv.getArgument[String](0)))
    }
    val traderBox = id(90)
    val swap = NodeTransaction(swapId, Seq(NodeInput(dear.boxId, NodeSpendingProof("", Map.empty)),
      NodeInput(traderBox, NodeSpendingProof("", Map.empty))), Seq.empty,
      Seq(swapped, swapped.copy(boxId = id(91), index = 1, ergoTree = wallet.contract.ergoTreeHex, assets = Seq.empty)))
    val observed = new java.util.concurrent.atomic.AtomicReference(CompleteMempool.Observation(1L,
      Some(CompleteMempool.Snapshot(chain.header(tip).id, Set.empty, Set.empty, System.nanoTime())), None))
    val mempoolView = system.actorOf(Props(new akka.actor.Actor {
      def receive: Receive = { case CompleteMempool.Latest => sender() ! observed.get }
    }))
    def pendingSwap(anchor: String, revision: Long): Unit = observed.set(CompleteMempool.Observation(revision,
      Some(CompleteMempool.Snapshot(anchor, Set(swapId), swap.inputs.map(_.boxId).toSet, System.nanoTime(),
        transactions = Vector(CompleteMempool.MempoolTx(swapId, swap, 0)))), None))

    val stakes = new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg)
    val stage = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(enabled = true),
      BatchingConfig.Default, Set.empty, TrackerFixtures.tracker(chain), stakes, useTrueProp = false,
      buildBudgetMs = 10000L, mempool = Some(mempoolView))))
    val probe = TestProbe()
    stage ! PrepareBlockTxs(tip + 1, 8, chain.header(tip).id)
    var first: BlockTxsReady = null
    awaitAssert({
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = false, Seq.empty))
      first = probe.expectMsgType[BlockTxsReady]
      first.bundles should not be empty
    }, 30.seconds, 300.millis)
    first.bundles.flatMap(_.members).flatMap(_.inputIds) should contain(dear.boxId)

    withClue("a swap pending on another block is not carried, and the last build stands: ") {
      pendingSwap(id(77), 2L)
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = true, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles should be theSameInstanceAs first.bundles
    }

    withClue("the same swap pending on this block is a new build, on the box the swap leaves: ") {
      pendingSwap(chain.header(tip).id, 3L)
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = true, Seq.empty))
      val next = probe.expectMsgType[BlockTxsReady].bundles
      next should not be theSameInstanceAs(first.bundles)
      next.head.members.head.id shouldBe swapId
      val ours = next.flatMap(_.members).filterNot(_.id == swapId).flatMap(_.inputIds).toSet
      ours should contain(swapped.boxId)
      ours should not contain dear.boxId
      next.flatMap(_.members).count(_.id == swapId) shouldBe 1
    }

    withClue("with the option off, the pending swap is ignored: ") {
      val off = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(enabled = true,
        pendingSwaps = false), BatchingConfig.Default, Set.empty, TrackerFixtures.tracker(chain),
        new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg), useTrueProp = false,
        buildBudgetMs = 10000L, mempool = Some(mempoolView))))
      off ! PrepareBlockTxs(tip + 1, 8, chain.header(tip).id)
      awaitAssert({
        probe.send(off, RequestArbTxs(tip + 1, 8, refresh = false, Seq.empty))
        val bundles = probe.expectMsgType[BlockTxsReady].bundles
        bundles should not be empty
        bundles.flatMap(_.members).map(_.id) should not contain swapId
      }, 30.seconds, 300.millis)
    }
  }

  it should "fill the Machina orders handed over for the block, with no stake at the arb address" in {
    import node.model.{IndexedBox, MempoolOptions, NodeAsset, NodeBox, Paging, SortDirection}
    import org.mockito.ArgumentMatchers.{any, eq => is}
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val gridSells = support.MachinaFixtures.gridSells
    val live = transactions.batching.ergodex.MachinaOrder.parse(gridSells.order).get
    val ld = nodeContext.getClient.execute(ctx => support.MachinaFixtures.lithosDexFakuPoolAt(ctx, live.ask.get * 1.5))
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    chain.scans(LDNodeFixtures.indexed(ld, tip - 5))
    when(api.indexerEnabled).thenReturn(true)
    when(api.boxById(anyString())).thenReturn(Success(None))
    // The pool's fee vault stands, as its deployment's own script holding its NFT
    val contracts = transactions.batching.lithosdex.LDDeployments.verify(org.ergoplatform.appkit.NetworkType.MAINNET,
      ld.ergoTree, ld.assets.map(a => a.tokenId -> a.amount)).get
    val vault = NodeBox(id(61), id(62), 1000000L, 0, tip - 5, contracts.feeVault.ergoTreeHex,
      Seq(NodeAsset(contracts.vaultNFT.toString, 1L)))
    when(api.unspentBoxesByTokenId(is(contracts.vaultNFT.toString), any[Paging], any[SortDirection],
      any[MempoolOptions])).thenReturn(Success(Seq(IndexedBox(vault, "", tip - 5, 9L))))

    val handoff = new MachinaHandoff(active = true, Set.empty)
    val order = live.routedThrough(ld.assets.head.tokenId)
    handoff.offer(tip + 1, Seq(order))
    val stakes = new ArbStake(() => api, stakeContract(wallet), nodeContext.getNetwork, 10 * Erg)
    val stage = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(enabled = true),
      BatchingConfig.Default, Set.empty, TrackerFixtures.tracker(chain), stakes, useTrueProp = false,
      buildBudgetMs = 10000L, machina = handoff)))
    val probe = TestProbe()
    stage ! PrepareBlockTxs(tip + 1, 8, chain.header(tip).id)
    awaitAssert({
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = false, Seq.empty))
      val bundles = probe.expectMsgType[BlockTxsReady].bundles
      bundles.map(_.members.map(_.inputIds)) shouldBe Seq(Vector(Set(ld.boxId, order.boxId)))
    }, 30.seconds, 300.millis)
    stakes.current shouldBe None
    withClue("orders offered for another block are not filled in this one: ") {
      handoff.offer(tip + 2, Seq(order))
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh = true, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
    }
  }

  it should "read the handoff at every request, so an order handed over before, between or after builds is filled" in {
    import node.model.{IndexedBox, MempoolOptions, NodeAsset, NodeBox, Paging, SortDirection}
    import org.mockito.ArgumentMatchers.{any, eq => is}
    val chain = new ScriptedChain
    val api = chain.api
    val (nodeContext, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val live = transactions.batching.ergodex.MachinaOrder.parse(support.MachinaFixtures.gridSells.order).get
    val ld = nodeContext.getClient.execute(ctx => support.MachinaFixtures.lithosDexFakuPoolAt(ctx, live.ask.get * 1.5))
    val stakeBox = nodeContext.getClient.execute(ctx => arbStakeBox(ctx, wallet, 12 * Erg))
    chain.extend(tip - 1, tip)
    chain.indexed = tip
    chain.scans(LDNodeFixtures.indexed(ld, tip - 5), LDNodeFixtures.indexed(stakeBox, tip - 5))
    when(api.indexerEnabled).thenReturn(true)
    when(api.boxById(anyString())).thenAnswer { inv =>
      Success(Some(stakeBox).filter(_.boxId == inv.getArgument[String](0)))
    }
    val contracts = transactions.batching.lithosdex.LDDeployments.verify(org.ergoplatform.appkit.NetworkType.MAINNET,
      ld.ergoTree, ld.assets.map(a => a.tokenId -> a.amount)).get
    val vault = NodeBox(id(61), id(62), 1000000L, 0, tip - 5, contracts.feeVault.ergoTreeHex,
      Seq(NodeAsset(contracts.vaultNFT.toString, 1L)))
    when(api.unspentBoxesByTokenId(is(contracts.vaultNFT.toString), any[Paging], any[SortDirection],
      any[MempoolOptions])).thenReturn(Success(Seq(IndexedBox(vault, "", tip - 5, 9L))))

    val handoff = new MachinaHandoff(active = true, Set.empty)
    val order = live.routedThrough(ld.assets.head.tokenId)
    val tracker = TrackerFixtures.tracker(chain)
    // Read to the tip first, so an empty answer below is the handoff's and not a tracker still reading
    TrackerFixtures.warmed(chain, tracker)
    val stage = system.actorOf(Props(new ArbStage(nodeContext, ArbConfig.Default.copy(enabled = true),
      BatchingConfig.Default, Set.empty, tracker, new ArbStake(() => api, stakeContract(wallet),
        nodeContext.getNetwork, 10 * Erg), useTrueProp = false, buildBudgetMs = 10000L, machina = handoff)))
    val probe = TestProbe()
    def filled(refresh: Boolean): Boolean = {
      probe.send(stage, RequestArbTxs(tip + 1, 8, refresh, Seq.empty))
      probe.expectMsgType[BlockTxsReady].bundles.flatMap(_.members).exists(_.inputIds.contains(order.boxId))
    }
    stage ! PrepareBlockTxs(tip + 1, 8, chain.header(tip).id)
    // A one-pool index has no cycle, so with the stake read this build is complete, empty and kept for reuse
    withClue("a request before the batcher hands anything over fills nothing: ")(filled(refresh = false) shouldBe false)
    withClue("an order handed over after that build is filled by the next request at the same height: ") {
      handoff.offer(tip + 1, Seq(order))
      filled(refresh = true) shouldBe true
    }
    withClue("a handoff the batcher replaced between two requests is read anew: ") {
      handoff.offer(tip + 1, Seq.empty)
      filled(refresh = true) shouldBe false
      handoff.offer(tip + 1, Seq(order))
      filled(refresh = true) shouldBe true
    }
  }
}
