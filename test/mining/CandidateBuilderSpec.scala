package mining

import akka.actor.{ActorRef, ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import configs.CandidateConfig
import mining.MiningMessages._
import mutations.NodeWallet
import node.NodeApi
import node.model.NodeBox
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import stratum.{CollateralData, CollateralNotFoundException}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTx, CandidateTxsDropped, ChainFromPackage, PrepareBlockTxs, RequestArbTxs, RequestBlockTxs, RequestPostArbTxs, RequestProtectedArbTxs}
import support.FakeNodeContext
import transactions.candidate.{CandidateBundle, CapitalEntry, CapitalOrigin}
import work.lithos.mutations.{InputUTXO, UTXO}

import scala.concurrent.duration._

/** Offline actor tests for collateral selection, package collection and stale-result fencing. */
object CandidateBuilderSpec {
  val config: com.typesafe.config.Config =
    com.typesafe.config.ConfigFactory.parseString("akka.test.single-expect-default = 15s")
      .withFallback(com.typesafe.config.ConfigFactory.parseResources("application.conf").resolve())
}

class CandidateBuilderSpec extends TestKit(ActorSystem("candidate-builder-spec", CandidateBuilderSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar {

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  // Clearance at its minimum, so the ranking tests below can cross it within a few hundred blocks.
  private val cfg = CandidateConfig.Default.copy(blockTransactions = false, collateralRefreshInterval = 600000,
    waitForBlockPackage = false, clearanceAge = CandidateConfig.MinClearanceAge)

  /** A collateral box stand-in. Only its id, age and bid are ever read by the code under test. */
  private def box(ctx: BlockchainContext,
                  wallet: NodeWallet,
                  value: Long,
                  inclusionHeight: Int = 100,
                  finderFee: Long = 0L): CollateralCandidate = {
    import node.MutationConversions._
    val input = NodeBox(f"$value%064x", "aa" * 32, value, 0, 100, wallet.contract.ergoTreeHex)
      .toInputUTXO(ctx)
    CollateralCandidate(input, inclusionHeight, finderFee)
  }

  private def collateralData(boxId: String, holding: Option[InputUTXO] = None): CollateralData =
    CollateralData("tx-" + boxId.take(8), "{}", "pk-" + boxId.take(8), Array.emptyByteArray,
      Array.emptyByteArray, boxId, "9address", holdingOutput = holding)

  private class StubTxBuilder(prover: NodeWallet, api: NodeApi, c: CandidateConfig,
                              @volatile var available: Seq[CollateralCandidate],
                              @volatile var failing: Set[String])
    extends CandidateTxBuilder(prover, api, c) {

    @volatile var builtFor: Seq[String] = Seq.empty
    @volatile var failNextBuilds: Int = 0

    /**
     * Heights whose build blocks until [[release]]. A completion ordering has to be forced rather
     * than waited for: what is under test is a result arriving after its own block is over.
     */
    @volatile var holdAt: Set[Int] = Set.empty
    private val gate = new java.util.concurrent.CountDownLatch(1)

    def release(): Unit = gate.countDown()

    override def loadCollateral(ctx: BlockchainContext): Seq[CollateralCandidate] = available

    override def buildGenesis(ctx: BlockchainContext, collat: InputUTXO, blockHeight: Int): CollateralData = {
      val id = collat.id.toString
      builtFor = builtFor :+ id
      if (holdAt.contains(blockHeight))
        gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
      if (failNextBuilds > 0) {
        failNextBuilds -= 1
        throw new CollateralNotFoundException(s"stub refuses first build on $id")
      }
      if (failing.contains(id)) throw new CollateralNotFoundException(s"stub refuses $id")
      collateralData(id, Some(support.GenesisHolding(ctx, blockHeight)))
    }
  }

  private class TestableBuilder(client: org.ergoplatform.appkit.ErgoClient, prover: NodeWallet,
                                api: NodeApi, c: CandidateConfig, stub: StubTxBuilder,
                                sources: Seq[CandidateSource] = Seq.empty,
                                clock: () => Long = () => System.nanoTime())
    extends CandidateBuilder(client, prover, api, c, sources) {
    override protected val txBuilder: CandidateTxBuilder = stub
    override protected def nowNanos(): Long = clock()
  }

  private case class Fixture(builder: ActorRef, parent: TestProbe, stub: StubTxBuilder,
                             ids: Seq[String], node: configs.NodeContext, wallet: NodeWallet) {
    /** One past the offline context's tip, which is the height a real build would be for. */
    def nextHeight: Int = node.getClient.execute(_.getHeight) + 1
  }

  private def fixture(boxCount: Int = 4,
                      failing: Set[String] = Set.empty,
                      boxes: Option[Seq[CollateralCandidate]] = None,
                      sources: Seq[CandidateSource] = Seq.empty,
                      clock: () => Long = () => System.nanoTime(),
                      config: CandidateConfig = cfg): Fixture = {
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val set = boxes.getOrElse(
      ctx.getClient.execute(c => (1 to boxCount).map(i => box(c, wallet, i * 1000000L))))
    val stub = new StubTxBuilder(wallet, api, config, set, failing)
    val parent = TestProbe()
    val builder = parent.childActorOf(Props(
      new TestableBuilder(ctx.getClient, wallet, api, config, stub, sources, clock)))
    // preStart runs a refresh; let it land so the set is warm before the first block.
    Thread.sleep(600)
    Fixture(builder, parent, stub, set.map(_.id), ctx, wallet)
  }

  /** A set built against the offline context, so a test can choose each box age and bid. */
  private def boxesWith(specs: Seq[(Long, Int, Long)]): Seq[CollateralCandidate] = {
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    ctx.getClient.execute(c => specs.map { case (value, height, fee) =>
      box(c, wallet, value, height, fee)
    })
  }

  private def advanceTo(f: Fixture, height: Int): BlockPackage = {
    f.builder ! ChainAdvanced(height)
    published(f)
  }

  private def published(f: Fixture): BlockPackage = {
    val pkg = f.parent.expectMsgType[BlockPackageReady].pkg
    if (pkg.blockTxs.isEmpty) f.builder ! GenesisPublished(pkg.identity)
    pkg
  }

  "The chosen box" should "stay the same across rebuilds at one height" in {
    // The node caches one candidate per miner key and the collateral box decides that key, so
    // changing box between polls evicts that cache and forces a full regeneration.
    val f = fixture()
    val first = advanceTo(f, 100)

    f.builder ! RebuildCandidate
    val second = published(f)
    // A rebuild is asked for BECAUSE the current box did not work, so it must move...
    second.collateral.collateralId should not equal first.collateral.collateralId
  }

  it should "be re-ranked when a new block arrives, so no box can hold the set" in {
    // Selection is sticky within a height and only within one. Carrying it across blocks froze the
    // set on whichever box was picked first, and nothing would ever become overdue.
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 100, 5000000L)))
    val f = fixture(boxes = Some(boxes))
    advanceTo(f, 101).collateral.collateralId shouldEqual boxes(1).id
    // The higher bid is still the higher bid, so a re-rank must land on it again.
    advanceTo(f, 102).collateral.collateralId shouldEqual boxes(1).id
  }

  /** Two boxes whose ranking flips between one height and the next, purely on age. */
  private def flipAt101: Seq[CollateralCandidate] =
    boxesWith(Seq((1000000L, 1, 0L), (2000000L, 100, 9000000L)))

  "A genesis build that lands after its block" should "not become the next block's choice" in {
    // At 100 nothing is overdue and the high bid wins. At 101 the older box crosses the overdue line
    // and must win instead — which only happens if the late result's choice was not made sticky.
    val boxes = flipAt101
    val f = fixture(boxes = Some(boxes))
    f.stub.holdAt = Set(100)

    f.builder ! ChainAdvanced(100)
    f.parent.expectNoMessage(1.second) // held, so nothing is published for 100
    f.builder ! ChainAdvanced(101)
    f.stub.release()

    val pkg = published(f)
    pkg.blockHeight shouldEqual 101
    withClue("101 must re-rank rather than inherit the box 100 chose: ") {
      pkg.collateral.collateralId shouldEqual boxes.head.id
    }
    f.parent.expectNoMessage(1.second)
  }

  "A build failure that lands after its block" should "not skip a box the next block wants" in {
    // Both boxes are the same age at both heights, so the high bidder wins twice. The failure at 100
    // is about that block's attempt; applying its skip to 101 hands 101 the box nobody bid for.
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 100, 9000000L)))
    val f = fixture(boxes = Some(boxes))
    f.stub.holdAt = Set(100)
    f.stub.failNextBuilds = 1

    f.builder ! ChainAdvanced(100)
    f.builder ! ChainAdvanced(101)
    f.stub.release()

    val pkg = published(f)
    pkg.blockHeight shouldEqual 101
    withClue("100's failure must not exclude the highest bid from 101: ") {
      pkg.collateral.collateralId shouldEqual boxes(1).id
    }
  }

  "A collection round left running by a block" should "not suppress the next block's request" in {
    // The source never answers, so the flag for 100 is still set when 101's genesis is ready. Left
    // there, 101's request is a no-op that nothing restarts and the block mines on genesis alone.
    val source = TestProbe()
    val withTxs = cfg.copy(blockTransactions = true, blockTxTimeout = 30000, sources = sourceLimits(4))
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = withTxs)

    f.builder ! ChainAdvanced(100)
    published(f)
    requested(source).blockHeight shouldEqual 100

    f.builder ! ChainAdvanced(101)
    // Every source is told the previous height is over before anything is asked of it again.
    source.expectMsgType[CandidateTxsDropped].blockHeight shouldEqual 100
    published(f)
    withClue("101 has its own package, so it must get its own collection round: ") {
      requested(source, 10.seconds).blockHeight shouldEqual 101
    }
  }

  "A dropped height" should "be told only to the sources this client asks, and say whether it is rebuilt" in {
    val asked = TestProbe()
    val disabled = TestProbe()
    val limits = sourceLimits(4) + (configs.CandidateSourceConfig.Emissions ->
      configs.CandidateSourceConfig.Default.copy(enabled = false))
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, asked.ref),
      CandidateSource(configs.CandidateSourceConfig.Emissions, disabled.ref)),
      config = cfg.copy(blockTransactions = true, blockTxTimeout = 30000, sources = limits))
    f.builder ! ChainAdvanced(100, "ab" * 32)
    published(f)
    f.builder ! ChainAdvanced(100, "cd" * 32)
    asked.fishForSpecificMessage() { case dropped: CandidateTxsDropped => dropped } shouldBe
      CandidateTxsDropped(100, rebuilding = true)
    f.builder ! ChainAdvanced(101, "ef" * 32)
    asked.fishForSpecificMessage() { case dropped: CandidateTxsDropped => dropped } shouldBe
      CandidateTxsDropped(100)
    disabled.expectNoMessage(500.millis)
  }

  private val extras = Seq(CandidateTx("optional", "{}", CandidateTx.Payout))

  private def requested(source: TestProbe, within: FiniteDuration = 3.seconds): RequestBlockTxs =
    source.fishForSpecificMessage(within) { case request: RequestBlockTxs => request }

  /** One named source's allowance, which replaces the old single package-wide transaction cap. */
  private def sourceLimits(maxTxs: Int): Map[String, configs.CandidateSourceConfig] =
    Map(configs.CandidateSourceConfig.Rollups ->
      configs.CandidateSourceConfig.Default.copy(maxTxs = maxTxs))

  private val collectingConfig = cfg.copy(blockTransactions = true, blockTxTimeout = 30000, sources = sourceLimits(4))

  "Genesis publication" should "gate collection until the exact package reaches miners" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    f.builder ! ChainAdvanced(100, "ab" * 32)
    val pkg = f.parent.expectMsgType[BlockPackageReady].pkg
    // Building starts with the height, so the source is asked to prepare straight away. What is
    // gated is the request that collects the result.
    source.expectMsgType[PrepareBlockTxs].blockHeight shouldBe 100
    source.expectNoMessage(200.millis)
    f.builder ! GenesisPublished(pkg.identity.copy(parentId = "cd" * 32))
    source.expectNoMessage(200.millis)
    f.builder ! GenesisPublished(pkg.identity)
    source.expectMsgType[RequestBlockTxs].blockHeight shouldBe 100
  }

  /**
   * Preparation is what makes the collection deadline affordable: a source that only starts building
   * when asked spends the whole window on signing and node reads, and the block loses its extras.
   */
  "Preparation" should "reach a source with its own allowance as soon as the height is known" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = cfg.copy(blockTransactions = true, blockTxTimeout = 30000, sources = sourceLimits(7)))
    f.builder ! ChainAdvanced(100, "ab" * 32)
    // With the block it builds on, so a source following pool boxes knows which block to read
    source.expectMsg(PrepareBlockTxs(100, 7, "ab" * 32))
  }

  it should "not be sent to a source this client has turned off" in {
    val source = TestProbe()
    val off = Map(configs.CandidateSourceConfig.Rollups ->
      configs.CandidateSourceConfig.Default.copy(enabled = false))
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = cfg.copy(blockTransactions = true, blockTxTimeout = 30000, sources = off))
    advanceTo(f, 100).blockTxs shouldBe empty
    withClue("a disabled source costs no build and no node read: ") {
      source.expectNoMessage(1.second)
    }
  }

  /** A revenue output as an adapter's transaction would leave it, spendable by this miner. */
  private def revenueBox(f: Fixture, value: Long = Parameters.OneErg): InputUTXO =
    f.node.getClient.execute(ctx => UTXO(f.wallet.contract, value)
      .toInput(ctx, ErgoId.create("cd" * 32), 0.toShort))

  private def declaring(entry: CapitalEntry): CandidateBundle =
    CandidateBundle(extras.toVector, capital = Seq(entry))

  private def entryOn(box: InputUTXO): CapitalEntry =
    CapitalEntry(CapitalOrigin.ExecutorReward, box, parentTxId = "optional")

  /**
   * The top-up is built here rather than by a source, because it spends what the selected
   * transactions created and the holding box genesis created — neither exists until both are done.
   */
  "Revenue a source declares" should "leave the package as a holding top-up, last" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = collectingConfig)
    val height = f.nextHeight
    advanceTo(f, height)
    requested(source)

    source.reply(BlockTxsReady(height, Seq(declaring(entryOn(revenueBox(f))))))
    val pkg = published(f)
    pkg.blockTxs.map(_.kind) shouldBe Seq(CandidateTx.Payout, transactions.candidate.CandidateTopUp.Kind)
    withClue("the top-up spends the revenue output it was credited with: ") {
      pkg.blockTxs.last.inputIds should contain(revenueBox(f).id.toString)
    }
  }

  /**
   * A declaration is only worth as much as the bundle carrying it. One too large to be admitted
   * never reaches a block, so the outputs it named were never created and nothing may spend them.
   */
  it should "be dropped along with the bundle that declared it" in {
    val source = TestProbe()
    val oneSlot = collectingConfig.copy(sources = sourceLimits(1))
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = oneSlot)
    val height = f.nextHeight
    advanceTo(f, height)
    requested(source)

    // Two members against a one-slot allowance, so the bundle is refused whole.
    val tooBig = CandidateBundle(
      Vector(CandidateTx("first", "{}", CandidateTx.Payout),
        CandidateTx("second", "{}", CandidateTx.Payout)),
      capital = Seq(entryOn(revenueBox(f))))
    source.reply(BlockTxsReady(height, Seq(tooBig)))

    withClue("nothing was admitted, so there is no revenue and no top-up to publish: ") {
      f.parent.expectNoMessage(2.seconds)
    }
  }

  /**
   * A transaction the node leaves out takes the top-up spending its output with it, but nothing else
   * in the package depends on it. Only its bundle goes, and the top-up is rebuilt without it.
   */
  "A transaction the node left out" should "cost only its own bundle, for the rest of the block" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = collectingConfig)
    val height = f.nextHeight
    advanceTo(f, height)
    requested(source)

    def revenueAt(index: Int): InputUTXO =
      f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg)
        .toInput(ctx, ErgoId.create("cd" * 32), index.toShort))
    def bundle(id: String, index: Int): CandidateBundle =
      CandidateBundle(Vector(CandidateTx(id, "{}", CandidateTx.Payout)),
        capital = Seq(CapitalEntry(CapitalOrigin.ExecutorReward, revenueAt(index), parentTxId = id)))
    val offered = Seq(bundle("standing", 0), bundle("refused", 1))
    source.reply(BlockTxsReady(height, offered))
    val first = published(f)
    first.blockTxs.map(_.id) should contain allOf ("standing", "refused")

    f.builder ! BlockTxsLeftOut(height, first.identity, Set("refused"))
    val rebuilt = f.parent.expectMsgType[BlockPackageReady]
    withClue("a new package rather than a refresh, so the pool takes it without the revenue gate: ") {
      rebuilt.refreshed shouldBe false
    }
    rebuilt.pkg.revision shouldBe first.revision + 1
    rebuilt.pkg.blockTxs.map(_.id) should not contain "refused"
    rebuilt.pkg.blockTxs.map(_.kind) shouldBe Seq(CandidateTx.Payout, transactions.candidate.CandidateTopUp.Kind)
    withClue("the rebuilt top-up spends only what the remaining bundle created: ") {
      rebuilt.pkg.blockTxs.last.inputIds should contain(revenueAt(0).id.toString)
      rebuilt.pkg.blockTxs.last.inputIds should not contain revenueAt(1).id.toString
    }

    withClue("a later round at this height leaves the same bundle out when a source offers it again: ") {
      f.builder ! RefreshBlockPackage(rebuilt.pkg.identity)
      requested(source)
      source.reply(BlockTxsReady(height, offered))
      f.parent.expectMsgType[BlockPackageReady].pkg.blockTxs.map(_.id) should not contain "refused"
    }
  }

  "Budget logging" should "account for shared ancestors and report final source contributions" in {
    val messages = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val appender = new ch.qos.logback.core.AppenderBase[ch.qos.logback.classic.spi.ILoggingEvent] {
      override def append(event: ch.qos.logback.classic.spi.ILoggingEvent): Unit = {
        messages.add(event.getFormattedMessage)
        ()
      }
    }
    val logger = org.slf4j.LoggerFactory.getLogger("CandidateBuilder").asInstanceOf[ch.qos.logback.classic.Logger]
    appender.start()
    logger.addAppender(appender)
    val first = TestProbe()
    val second = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxBytes = 200L, maxCost = 100L)
    val config = collectingConfig.copy(logBudgets = true,
      sources = Map("rollups" -> limits, "emissions" -> limits))
    val f = fixture(sources = Seq(CandidateSource("rollups", first.ref), CandidateSource("emissions", second.ref)),
      config = config)
    try {
      advanceTo(f, 100)
      requested(first)
      requested(second)
      val ancestor = CandidateTx("shared", "{}", CandidateTx.MempoolAncestor, sizeBytes = 100, cost = 10L)
      val a = CandidateTx("a", "{}", CandidateTx.Payout, sizeBytes = 50, cost = 20L)
      val b = CandidateTx("b", "{}", CandidateTx.Clear, sizeBytes = 70, cost = 30L)
      val oversized = CandidateTx("large", "{}", CandidateTx.Payout, sizeBytes = 201, cost = 101L)
      first.reply(BlockTxsReady(100, Seq(CandidateBundle(Vector(ancestor, a)), CandidateBundle(Vector(oversized)))))
      second.reply(BlockTxsReady(100, Seq(CandidateBundle(Vector(ancestor, b)))))
      published(f).blockTxs.map(_.id) shouldBe Seq("shared", "a", "b")
      val logged = messages.toArray.mkString("\n")
      logged should include("src=rollups | txs=2/5, bytes=150/200, cost=30/100; package contribution: txs=2, bytes=150, cost=30")
      logged should include("src=emissions | txs=2/5, bytes=170/200, cost=40/100; package contribution: txs=1, bytes=70, cost=30")
      logged should include("package budgets: bytes=220/")
      logged should include("; block limits: bytes=")
      logged should include("; genesis: bytes=0, cost=0; top-up: bytes=0, cost=0")
    } finally {
      system.stop(f.builder)
      logger.detachAppender(appender)
      appender.stop()
    }
  }

  "A changed chain parent" should "replace same-height work and allow rollback to a lower height" in {
    val f = fixture()
    f.builder ! ChainAdvanced(100, "ab" * 32)
    published(f).parentId shouldBe "ab" * 32
    f.builder ! ChainAdvanced(100, "cd" * 32)
    published(f).parentId shouldBe "cd" * 32
    f.builder ! ChainAdvanced(99, "ef" * 32)
    val rollback = published(f)
    rollback.blockHeight shouldBe 99
    rollback.parentId shouldBe "ef" * 32
  }

  "A stale package rejection" should "not invalidate a replacement at the same height" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    f.builder ! ChainAdvanced(100, "ab" * 32)
    val old = published(f)
    requested(source)
    f.builder ! ChainAdvanced(100, "cd" * 32)
    source.expectMsg(CandidateTxsDropped(100, rebuilding = true))
    val replacement = published(f)
    requested(source)
    val replyTo = source.lastSender
    f.builder ! BlockTxsRejected(100, Some(old.identity))
    source.expectNoMessage(200.millis)
    replyTo ! BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector)))
    val augmented = published(f)
    augmented.parentId shouldBe replacement.parentId
    augmented.blockTxs shouldBe extras
  }

  "Optional collection" should "publish genesis first and then admit a timely response" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    advanceTo(f, 100).blockTxs shouldBe empty
    requested(source)
    source.reply(BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector))))
    published(f).blockTxs shouldEqual extras
  }

  it should "collect before genesis publication when the package wait is enabled" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = collectingConfig.copy(waitForBlockPackage = true))
    f.builder ! ChainAdvanced(100)
    val waiting = f.parent.expectMsgType[BlockPackageReady]
    waiting.collecting shouldBe true
    requested(source).refresh shouldBe false
    source.reply(BlockTxsReady(100, Seq.empty))
    val ready = f.parent.expectMsgType[BlockPackageReady]
    ready.collecting shouldBe false
    ready.pkg.blockTxs shouldBe empty
  }

  it should "refresh one package at a time and carry the admitted ERG revenue" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = collectingConfig)
    val height = f.nextHeight
    val base = advanceTo(f, height)
    requested(source)
    source.reply(BlockTxsReady(height, Seq(declaring(entryOn(revenueBox(f))))))
    val first = published(f)
    first.revenue shouldBe Parameters.OneErg
    f.builder ! RefreshBlockPackage(base.identity)
    requested(source).refresh shouldBe true
    val replyTo = source.lastSender
    f.builder ! RefreshBlockPackage(first.identity)
    source.expectNoMessage(200.millis)
    replyTo ! BlockTxsReady(height, Seq(declaring(entryOn(revenueBox(f, 2 * Parameters.OneErg)))))
    val refreshed = f.parent.expectMsgType[BlockPackageReady]
    refreshed.refreshed shouldBe true
    refreshed.pkg.revenue shouldBe 2 * Parameters.OneErg
    refreshed.pkg.revision shouldBe first.revision + 1
    refreshed.pkg.collateral shouldBe first.collateral
  }

  it should "keep the published package usable after a refresh times out" in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1L)
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)),
      config = collectingConfig, clock = () => clock.get())
    val base = advanceTo(f, 100)
    requested(source)
    source.reply(BlockTxsReady(100, Seq(CandidateBundle(extras.toVector))))
    val first = published(f)
    f.builder ! RefreshBlockPackage(base.identity)
    requested(source)
    clock.addAndGet(collectingConfig.blockTxTimeout.milliseconds.toNanos)
    source.reply(BlockTxsReady(100, Seq.empty))
    f.parent.expectNoMessage(200.millis)
    source.expectNoMessage(200.millis)
    f.builder ! RefreshBlockPackage(first.identity)
    requested(source).refresh shouldBe true
    source.reply(BlockTxsReady(100, Seq.empty))
    f.parent.expectMsgType[BlockPackageReady].pkg.blockTxs shouldBe empty
  }

  it should "discard a response after rejection even while its ask remains live" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    advanceTo(f, 100)
    requested(source)
    val replyTo = source.lastSender
    f.builder ! BlockTxsRejected(100)
    source.expectMsg(CandidateTxsDropped(100))
    replyTo ! BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector)))
    f.parent.expectNoMessage(500.millis)
  }

  it should "enforce the deadline before a delayed timer reaches the mailbox" in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1L)
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig, clock = () => clock.get())
    advanceTo(f, 100)
    requested(source)
    clock.addAndGet(collectingConfig.blockTxTimeout.milliseconds.toNanos)
    source.reply(BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector))))
    f.parent.expectNoMessage(500.millis)
    source.expectMsg(CandidateTxsDropped(100))
  }

  it should "keep an old same-height response out of the replacement genesis" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    val first = advanceTo(f, 100)
    requested(source)
    val oldReply = source.lastSender
    f.builder ! RebuildCandidate
    source.expectMsg(CandidateTxsDropped(100, rebuilding = true))
    val replacement = published(f)
    replacement.collateral.collateralId should not equal first.collateral.collateralId
    requested(source)
    val newReply = source.lastSender
    oldReply ! BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector)))
    f.parent.expectNoMessage(500.millis)
    newReply ! BlockTxsReady(100, Seq(transactions.candidate.CandidateBundle(extras.toVector)))
    published(f).collateral.collateralId shouldEqual
      replacement.collateral.collateralId
  }

  it should "ignore a stale rejection and reject a source response naming another height" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)), config = collectingConfig)
    advanceTo(f, 100)
    requested(source)
    source.reply(BlockTxsReady(99, Seq(transactions.candidate.CandidateBundle(extras.toVector))))
    f.parent.expectNoMessage(500.millis)
    f.builder ! BlockTxsRejected(99)
    source.expectNoMessage(500.millis)
  }

  /** Two sources with room for everything, and a deadline short enough to wait out: sources stop at 3 s. */
  private def twoSources(first: TestProbe, second: TestProbe): Fixture = {
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    fixture(sources = Seq(CandidateSource("rollups", first.ref), CandidateSource("emissions", second.ref)),
      config = collectingConfig.copy(blockTxTimeout = 4000, sources = Map("rollups" -> limits, "emissions" -> limits)))
  }

  private def payout(id: String): CandidateBundle = CandidateBundle(Vector(CandidateTx(id, "{}", CandidateTx.Payout)))

  "A late source" should "cost only its own transactions, never those of the sources that answered" in {
    val answers = TestProbe()
    val silent = TestProbe()
    val f = twoSources(answers, silent)
    advanceTo(f, 100)
    requested(answers)
    requested(silent)
    answers.reply(BlockTxsReady(100, Seq(payout("on-time"))))

    val pkg = f.parent.expectMsgType[BlockPackageReady](6.seconds).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("on-time")
    pkg.sources shouldBe Set("rollups")
    pkg.late shouldBe Set("emissions")
    withClue("a round that published is not expired, so no source is told to drop the height: ") {
      answers.expectNoMessage(1500.millis)
    }
    silent.reply(BlockTxsReady(100, Seq(payout("too-late"))))
    f.parent.expectNoMessage(500.millis)
  }

  it should "not hold back a package whose sources have all answered" in {
    val first = TestProbe()
    val second = TestProbe()
    val f = twoSources(first, second)
    advanceTo(f, 100)
    requested(first)
    requested(second)
    first.reply(BlockTxsReady(100, Seq(payout("a"))))
    second.reply(BlockTxsReady(100, Seq(payout("b"))))
    val pkg = f.parent.expectMsgType[BlockPackageReady](1.second).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("a", "b")
    pkg.sources shouldBe Set("rollups", "emissions")
    pkg.late shouldBe empty
  }

  it should "publish a refresh without its work, naming it late so the pool can keep the served package" in {
    val first = TestProbe()
    val second = TestProbe()
    val f = twoSources(first, second)
    val base = advanceTo(f, 100)
    requested(first)
    requested(second)
    first.reply(BlockTxsReady(100, Seq(payout("a"))))
    second.reply(BlockTxsReady(100, Seq(payout("b"))))
    published(f).sources shouldBe Set("rollups", "emissions")

    f.builder ! RefreshBlockPackage(base.identity)
    requested(first).refresh shouldBe true
    requested(second)
    first.reply(BlockTxsReady(100, Seq(payout("a2"))))
    val refreshed = f.parent.expectMsgType[BlockPackageReady](6.seconds)
    refreshed.refreshed shouldBe true
    refreshed.pkg.blockTxs.map(_.id) shouldBe Seq("a2")
    refreshed.pkg.sources shouldBe Set("rollups")
    refreshed.pkg.late shouldBe Set("emissions")
  }

  it should "count a source that answered with nothing as answered, not late" in {
    val first = TestProbe()
    val second = TestProbe()
    val f = twoSources(first, second)
    advanceTo(f, 100)
    requested(first)
    requested(second)
    first.reply(BlockTxsReady(100, Seq(payout("a"))))
    second.reply(BlockTxsReady(100, Seq.empty))
    val pkg = f.parent.expectMsgType[BlockPackageReady](1.second).pkg
    pkg.sources shouldBe Set("rollups")
    pkg.late shouldBe empty
  }

  /**
   * Both DEX batchers and the arb stage, with room for everything and a deadline short enough to wait out:
   * sources stop at 3 s. `dexLimit` caps each batcher's allowance.
   */
  private def withArb(lithosDex: TestProbe, ergoDex: TestProbe, arb: Option[TestProbe], dexLimit: Int = 4): Fixture = {
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    val dex = configs.CandidateSourceConfig.Default.copy(maxTxs = dexLimit)
    val named = Seq(CandidateSource("lithosdex", lithosDex.ref), CandidateSource("ergodex", ergoDex.ref)) ++
      arb.map(probe => CandidateSource("arb", probe.ref))
    fixture(sources = named, config = collectingConfig.copy(blockTxTimeout = 4000,
      sources = Map("lithosdex" -> dex, "ergodex" -> dex, "arb" -> limits)))
  }

  private def askedForArb(arb: TestProbe, within: FiniteDuration = 3.seconds): RequestArbTxs =
    arb.fishForSpecificMessage(within) { case request: RequestArbTxs => request }

  /** The arb requests `arb` receives within `window`, ignoring preparation and drop notices. */
  private def arbRequestsWithin(arb: TestProbe, window: FiniteDuration): Seq[RequestArbTxs] =
    arb.receiveWhile(window) { case message => message }.collect { case request: RequestArbTxs => request }

  private def run(id: String, box: String): CandidateBundle =
    CandidateBundle(Vector(CandidateTx(id, "{}", "dex-batch", Set(box))))

  /** One leg spending an output of `parent`, a batcher transaction, declared as its package parent. */
  private def cycle(id: String, parent: String): CandidateBundle =
    CandidateBundle(Vector(CandidateTx(id, "{}", "arb", Set(s"$parent-out"))), Seq(ChainFromPackage(parent)))

  "The arb stage" should "be asked only once both DEX batchers answer, build on their bundles, and go last" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val f = withArb(ld, ed, Some(arb))
    advanceTo(f, 100)
    requested(ld)
    requested(ed)
    ld.reply(BlockTxsReady(100, Seq(run("ld-run", "erg-lit"))))
    withClue("one batcher answering is not enough: ") {
      arbRequestsWithin(arb, 700.millis) shouldBe empty
    }
    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    val request = askedForArb(arb)
    request.blockHeight shouldBe 100
    request.refresh shouldBe false
    request.basis.flatMap(_.members.map(_.id)) shouldBe Seq("ld-run", "ed-run")
    arb.reply(BlockTxsReady(100, Seq(cycle("leg", "ld-run"))))
    val pkg = f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("ld-run", "ed-run", "leg")
    pkg.sources shouldBe Set("lithosdex", "ergodex", "arb")
    pkg.late shouldBe empty
  }

  it should "send the current genesis to a protected arb source and keep ordinary work when it has no offer" in {
    val arb = TestProbe()
    val rollups = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    val f = fixture(sources = Seq(CandidateSource("rollups", rollups.ref), CandidateSource("arb", arb.ref, needsGenesis = true)),
      config = collectingConfig.copy(sources = Map("rollups" -> limits, "arb" -> limits)))
    val genesis = advanceTo(f, 100)
    requested(rollups)
    rollups.reply(BlockTxsReady(100, Seq(payout("ordinary"))))
    val message = arb.fishForSpecificMessage(3.seconds) { case request: RequestProtectedArbTxs => request }
    message.request.blockHeight shouldBe genesis.blockHeight
    message.genesis.txId shouldBe genesis.collateral.txId
    message.parentId shouldBe genesis.parentId
    arb.reply(BlockTxsReady(100, Seq.empty))
    val published = f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
    published.collateral.txId shouldBe genesis.collateral.txId
    published.blockTxs.map(_.id) shouldBe Seq("ordinary")
  }

  it should "coalesce late V2 readiness during assembly and ignore stale parents and genesis IDs" in {
    import transactions.batching.arb.ArbStage.ProtectedReady
    val arb = TestProbe()
    val f = fixture(sources = Seq(CandidateSource("arb", arb.ref, needsGenesis = true)),
      config = collectingConfig.copy(waitForBlockPackage = true,
        sources = Map("arb" -> configs.CandidateSourceConfig.Default.copy(maxTxs = 4))))
    f.builder ! ChainAdvanced(100, "parent")
    val genesis = f.parent.expectMsgType[BlockPackageReady].pkg
    val req = arb.fishForSpecificMessage(3.seconds) { case r: RequestProtectedArbTxs => r }
    req.genesis.txId shouldBe genesis.collateral.txId
    val ready = ProtectedReady("parent", req.genesis.txId)
    arb.send(f.builder, ready.copy(parent = "old"))
    arb.send(f.builder, ready.copy(genesisId = "old"))
    arb.send(f.builder, ready)
    arb.reply(BlockTxsReady(100, Seq.empty))
    f.parent.expectMsgType[BlockPackageReady].pkg.settlementRecovery shouldBe false
    val retry = arb.expectMsgType[RequestProtectedArbTxs]
    retry.request.refresh shouldBe true
    retry.genesis shouldBe req.genesis
    arb.reply(BlockTxsReady(100, Seq.empty))
    f.parent.expectMsgType[BlockPackageReady].pkg.settlementRecovery shouldBe true
    arb.send(f.builder, ready)
    arb.expectNoMessage(200.millis)
  }

  it should "include the V2 flush only after other sources have claimed their inputs" in {
    val name = configs.CandidateSourceConfig.LithosDexV2Flush
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 1)
    for (arbSpendsHub <- Seq(false, true)) {
      val arb = TestProbe()
      val flush = TestProbe()
      val f = fixture(sources = Seq(CandidateSource(name, flush.ref), CandidateSource("arb", arb.ref)),
        config = collectingConfig.copy(sources = Map(name -> limits, "arb" -> limits)))
      advanceTo(f, 100)
      requested(flush)
      flush.reply(BlockTxsReady(100, Seq(CandidateBundle(Vector(
        CandidateTx("v2-flush", "{}", transactions.batching.lithosdex.LD2CandidateFlush.Kind, Set("hub", "vault")))))))
      askedForArb(arb).basis shouldBe empty
      arb.reply(BlockTxsReady(100, Seq(CandidateBundle(Vector(
        CandidateTx("arb", "{}", "arb", Set(if (arbSpendsHub) "hub" else "another-pool")))))))
      val pkg = f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
      pkg.blockTxs.map(_.id) shouldBe (if (arbSpendsHub) Seq("arb") else Seq("arb", "v2-flush"))
    }
  }

  it should "have its profit folded into the holding top-up, after the batcher run it builds on" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val f = withArb(ld, ed, Some(arb))
    // The top-up signs against the offline context, so the block is the one after its tip
    val height = f.nextHeight
    advanceTo(f, height)
    requested(ld)
    requested(ed)
    ld.reply(BlockTxsReady(height, Seq(run("ld-run", "erg-lit"))))
    ed.reply(BlockTxsReady(height, Seq.empty))
    askedForArb(arb)
    val profit = revenueBox(f, Parameters.OneErg / 10)
    arb.reply(BlockTxsReady(height, Seq(cycle("leg", "ld-run").copy(
      capital = Seq(CapitalEntry(CapitalOrigin.Arbitrage, profit, parentTxId = "leg"))))))
    val pkg = f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
    pkg.blockTxs.map(_.id).init shouldBe Seq("ld-run", "leg")
    pkg.blockTxs.last.kind shouldBe transactions.candidate.CandidateTopUp.Kind
    pkg.blockTxs.last.inputIds should contain(profit.id.toString)
  }

  it should "fail closed and drop SIGMA_TRUE revenue bundles when useTruePropCollection is enabled and top-up cannot land" in {
    def runCase(useTrueProp: Boolean): BlockPackage = {
      val ld = TestProbe()
      val ed = TestProbe()
      val arb = TestProbe()
      val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
      val cfgNoTopUp = collectingConfig.copy(blockTxTimeout = 4000, useTruePropCollection = useTrueProp,
        sources = Map("lithosdex" -> limits, "ergodex" -> limits, "arb" -> limits))
      val api = mock[NodeApi]
      val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
      val set = ctx.getClient.execute(c => (1 to 2).map(i => box(c, wallet, i * 1000000L)))
      // holdingOutput = None simulates an unbuildable/unfit holding top-up
      val stub = new StubTxBuilder(wallet, api, cfgNoTopUp, set, Set.empty) {
        override def buildGenesis(c: BlockchainContext, collat: InputUTXO, blockHeight: Int): CollateralData =
          collateralData(collat.id.toString, holding = None)
      }
      val parent = TestProbe()
      val builder = parent.childActorOf(Props(new TestableBuilder(ctx.getClient, wallet, api, cfgNoTopUp, stub,
        Seq(CandidateSource("lithosdex", ld.ref), CandidateSource("ergodex", ed.ref), CandidateSource("arb", arb.ref)))))
      Thread.sleep(600)
      val f = Fixture(builder, parent, stub, set.map(_.id), ctx, wallet)
      val height = f.nextHeight
      advanceTo(f, height)
      requested(ld)
      requested(ed)
      ld.reply(BlockTxsReady(height, Seq(run("ld-run", "erg-lit"))))
      ed.reply(BlockTxsReady(height, Seq.empty))
      askedForArb(arb)
      val profit = revenueBox(f, Parameters.OneErg / 10)
      arb.reply(BlockTxsReady(height, Seq(cycle("leg", "ld-run").copy(
        capital = Seq(CapitalEntry(CapitalOrigin.Arbitrage, profit, parentTxId = "leg"))))))
      f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
    }
    // Under default P2PK collection, the revenue bundle stays even without top-up.
    runCase(useTrueProp = false).blockTxs.map(_.id) shouldBe Seq("ld-run", "leg")
    // Under useTruePropCollection = true, uncollected SIGMA_TRUE revenue bundles must be dropped fail-closed.
    val safePkg = runCase(useTrueProp = true)
    safePkg.blockTxs.map(_.id) shouldBe Seq("ld-run")
    safePkg.revenue shouldBe 0L
  }

  it should "never leave overflow SIGMA_TRUE revenue entries uncollected past MaxRevenueInputs under useTruePropCollection" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 100)
    val cfgTrue = collectingConfig.copy(blockTxTimeout = 4000, useTruePropCollection = true,
      sources = Map("lithosdex" -> limits, "ergodex" -> limits, "arb" -> limits))
    val f = fixture(sources = Seq(CandidateSource("lithosdex", ld.ref), CandidateSource("ergodex", ed.ref),
      CandidateSource("arb", arb.ref)), config = cfgTrue)
    val height = f.nextHeight
    advanceTo(f, height)
    requested(ld)
    requested(ed)
    // Offer 76 distinct revenue bundles (exceeding CandidateTopUp.MaxRevenueInputs = 74)
    val excess = transactions.candidate.CandidateTopUp.MaxRevenueInputs + 2
    val bundles = (1 to excess).map { i =>
      val b = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
        .toInput(ctx, ErgoId.create(f"$i%064x"), 0.toShort))
      CandidateBundle(Vector(CandidateTx(s"ld-$i", "{}", "dex-batch", Set(s"in-$i"))),
        capital = Seq(CapitalEntry(CapitalOrigin.ExecutorReward, b, parentTxId = s"ld-$i")))
    }
    ld.reply(BlockTxsReady(height, bundles))
    ed.reply(BlockTxsReady(height, Seq.empty))
    askedForArb(arb)
    arb.reply(BlockTxsReady(height, Seq.empty))
    val pkg = f.parent.expectMsgType[BlockPackageReady](4.seconds).pkg
    val topUp = pkg.blockTxs.find(_.kind == transactions.candidate.CandidateTopUp.Kind)
    val admittedRev = pkg.blockTxs.filter(_.id.startsWith("ld-"))
    // The bounded retry must succeed with exactly MaxRevenueInputs (74) revenue bundles, and topUp must spend every
    // single admitted revenue box ID (not just match an input count).
    val boxByTx = bundles.map(b => b.members.head.id -> b.capital.head.outputId).toMap
    admittedRev.size shouldBe transactions.candidate.CandidateTopUp.MaxRevenueInputs
    topUp shouldBe defined
    admittedRev.map(t => boxByTx(t.id)).toSet.subsetOf(topUp.get.inputIds) shouldBe true
  }

  it should "not count ChainFromPackage children of cap-dropped bundles against MaxRevenueInputs on retry" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 100)
    val cfgTrue = collectingConfig.copy(blockTxTimeout = 4000, useTruePropCollection = true,
      sources = Map("lithosdex" -> limits, "ergodex" -> limits, "arb" -> limits))
    val f = fixture(sources = Seq(CandidateSource("lithosdex", ld.ref), CandidateSource("ergodex", ed.ref),
      CandidateSource("arb", arb.ref)), config = cfgTrue)
    val height = f.nextHeight
    advanceTo(f, height)
    requested(ld)
    requested(ed)
    // Offer 73 single-entry bundles plus one 2-entry bundle (exceeds 74 -> dropped on retry) so 1 cap slot stays free.
    val singles = (1 to (transactions.candidate.CandidateTopUp.MaxRevenueInputs - 1)).map { i =>
      val b = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
        .toInput(ctx, ErgoId.create(f"$i%064x"), 0.toShort))
      CandidateBundle(Vector(CandidateTx(s"ld-$i", "{}", "dex-batch", Set(s"in-$i"))),
        capital = Seq(CapitalEntry(CapitalOrigin.ExecutorReward, b, parentTxId = s"ld-$i")))
    }
    val overflowPair = {
      val b1 = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
        .toInput(ctx, ErgoId.create(f"${200}%064x"), 0.toShort))
      val b2 = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
        .toInput(ctx, ErgoId.create(f"${201}%064x"), 0.toShort))
      CandidateBundle(Vector(CandidateTx("ld-over", "{}", "dex-batch", Set("in-over"))),
        capital = Seq(
          CapitalEntry(CapitalOrigin.ExecutorReward, b1, parentTxId = "ld-over"),
          CapitalEntry(CapitalOrigin.ExecutorReward, b2, parentTxId = "ld-over")))
    }
    ld.reply(BlockTxsReady(height, singles :+ overflowPair))
    ed.reply(BlockTxsReady(height, Seq.empty))
    askedForArb(arb)
    // First arb chains off the cap-dropped ld-over via ChainFromPackage; second arb is independent.
    // The orphaned child must not steal the 74th revenue slot from the independent arb bundle.
    val orphanProfit = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
      .toInput(ctx, ErgoId.create(f"${202}%064x"), 0.toShort))
    val goodProfit = f.node.getClient.execute(ctx => UTXO(f.wallet.contract, Parameters.OneErg / 100)
      .toInput(ctx, ErgoId.create(f"${203}%064x"), 0.toShort))
    val orphanArb = cycle("arb-orphan", "ld-over").copy(
      capital = Seq(CapitalEntry(CapitalOrigin.Arbitrage, orphanProfit, parentTxId = "arb-orphan")))
    val goodArb = CandidateBundle(Vector(CandidateTx("arb-good", "{}", "arb", Set("in-good"))),
      capital = Seq(CapitalEntry(CapitalOrigin.Arbitrage, goodProfit, parentTxId = "arb-good")))
    arb.reply(BlockTxsReady(height, Seq(orphanArb, goodArb)))
    val pkg = f.parent.expectMsgType[BlockPackageReady](4.seconds).pkg
    val ids = pkg.blockTxs.map(_.id)
    ids should not contain "ld-over"
    ids should not contain "arb-orphan"
    ids should contain("arb-good")
    val topUp = pkg.blockTxs.find(_.kind == transactions.candidate.CandidateTopUp.Kind)
    topUp shouldBe defined
    topUp.get.inputIds should contain(goodProfit.id.toString)
  }

  it should "lose only its own cycle when the batcher bundle it builds on was not admitted" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    // LithosDex has room for one transaction, so its second run is refused at its own allowance
    val f = withArb(ld, ed, Some(arb), dexLimit = 1)
    advanceTo(f, 100)
    requested(ld)
    requested(ed)
    ld.reply(BlockTxsReady(100, Seq(run("ld-run", "erg-lit"), run("ld-second", "lit-x"))))
    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    askedForArb(arb).basis.flatMap(_.members.map(_.id)) shouldBe Seq("ld-run", "ed-run")
    arb.reply(BlockTxsReady(100, Seq(cycle("orphan", "ld-second"), cycle("leg", "ed-run"))))
    val pkg = f.parent.expectMsgType[BlockPackageReady](2.seconds).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("ld-run", "ed-run", "leg")
  }

  it should "be left out like a late source when it misses the deadline" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val f = withArb(ld, ed, Some(arb))
    advanceTo(f, 100)
    requested(ld)
    requested(ed)
    ld.reply(BlockTxsReady(100, Seq(run("ld-run", "erg-lit"))))
    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    askedForArb(arb)
    val pkg = f.parent.expectMsgType[BlockPackageReady](6.seconds).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("ld-run", "ed-run")
    pkg.sources shouldBe Set("lithosdex", "ergodex")
    pkg.late shouldBe Set("arb")
    arb.reply(BlockTxsReady(100, Seq(cycle("too-late", "ld-run"))))
    f.parent.expectNoMessage(500.millis)
  }

  it should "run again on a refresh, built on the refreshed batcher answers" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val f = withArb(ld, ed, Some(arb))
    val base = advanceTo(f, 100)
    requested(ld)
    requested(ed)
    ld.reply(BlockTxsReady(100, Seq(run("ld-run", "erg-lit"))))
    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    askedForArb(arb)
    arb.reply(BlockTxsReady(100, Seq(cycle("leg", "ld-run"))))
    published(f).blockTxs.map(_.id) shouldBe Seq("ld-run", "ed-run", "leg")

    f.builder ! RefreshBlockPackage(base.identity)
    requested(ld).refresh shouldBe true
    requested(ed)
    ld.reply(BlockTxsReady(100, Seq(run("ld-run-2", "erg-lit"))))
    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    val again = askedForArb(arb)
    again.refresh shouldBe true
    again.basis.flatMap(_.members.map(_.id)) shouldBe Seq("ld-run-2", "ed-run")
    arb.reply(BlockTxsReady(100, Seq(cycle("leg-2", "ld-run-2"))))
    val refreshed = f.parent.expectMsgType[BlockPackageReady](2.seconds)
    refreshed.refreshed shouldBe true
    refreshed.pkg.blockTxs.map(_.id) shouldBe Seq("ld-run-2", "ed-run", "leg-2")
  }

  it should "be asked at once when no DEX batcher is, with nothing to build on" in {
    val rollups = TestProbe()
    val arb = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    val f = fixture(sources = Seq(CandidateSource("rollups", rollups.ref), CandidateSource("arb", arb.ref)),
      config = collectingConfig.copy(blockTxTimeout = 4000, sources = Map("rollups" -> limits, "arb" -> limits)))
    advanceTo(f, 100)
    askedForArb(arb).basis shouldBe empty
  }

  it should "leave rounds and packages exactly as they were when this client runs none" in {
    def packaged(arb: Boolean): BlockPackage = {
      val ld = TestProbe()
      val ed = TestProbe()
      val stage = TestProbe()
      val f = withArb(ld, ed, if (arb) Some(stage) else None)
      advanceTo(f, 100)
      requested(ld)
      requested(ed)
      ld.reply(BlockTxsReady(100, Seq(run("ld-run", "erg-lit"))))
      ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
      if (arb) {
        askedForArb(stage)
        stage.reply(BlockTxsReady(100, Seq.empty))
      }
      f.parent.expectMsgType[BlockPackageReady](1.second).pkg
    }
    val without = packaged(arb = false)
    val withEmptyArb = packaged(arb = true)
    without.blockTxs shouldBe withEmptyArb.blockTxs
    without.sources shouldBe Set("lithosdex", "ergodex")
    without.late shouldBe empty
    withEmptyArb.late shouldBe empty
  }

  it should "sequence V1 LithosDex after the arb stage when V2 settlements are active (needsGenesis = true)" in {
    val ld = TestProbe()
    val ed = TestProbe()
    val arb = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    val f = fixture(
      sources = Seq(
        CandidateSource(configs.CandidateSourceConfig.LithosDex, ld.ref),
        CandidateSource(configs.CandidateSourceConfig.ErgoDex, ed.ref),
        CandidateSource(configs.CandidateSourceConfig.Arb, arb.ref, needsGenesis = true)
      ),
      config = collectingConfig.copy(blockTxTimeout = 4000,
        sources = Map("lithosdex" -> limits, "ergodex" -> limits, "arb" -> limits))
    )
    advanceTo(f, 100)
    // Pre-arb: ErgoDEX is asked immediately; LithosDex is NOT asked until ArbStage answers.
    requested(ed)
    ld.expectMsgType[PrepareBlockTxs].blockHeight shouldBe 100
    ld.expectNoMessage(250.millis)

    ed.reply(BlockTxsReady(100, Seq(run("ed-run", "erg-rsn"))))
    val arbReq = arb.fishForSpecificMessage(3.seconds) { case r: RequestProtectedArbTxs => r }
    arbReq.request.basis.flatMap(_.members.map(_.id)) shouldBe Seq("ed-run")
    ld.expectNoMessage(200.millis)

    val settlement = run("v2-settle", "v1-hub")
    arb.reply(BlockTxsReady(100, Seq(settlement)))

    val postReq = ld.fishForSpecificMessage(3.seconds) { case r: RequestPostArbTxs => r }
    postReq.blockHeight shouldBe 100
    postReq.basis.flatMap(_.members.map(_.id)) shouldBe Seq("v2-settle")

    // V1 LithosDex chains onto the post-settlement V1 hub box via ChainFromPackage.
    ld.reply(BlockTxsReady(100, Seq(cycle("v1-after-v2", "v2-settle"))))
    val pkg = f.parent.expectMsgType[BlockPackageReady](3.seconds).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("ed-run", "v2-settle", "v1-after-v2")
    pkg.sources shouldBe Set("ergodex", "arb", "lithosdex")
  }

  "Protocol work" should "be named by id, without the ancestors it carries or another source's work" in {
    // The pool compares these ids against the served job to decide whether a refresh adds rollup or
    // emission work. An ancestor is someone else's transaction, and a DEX execution has revenue.
    val rollups = TestProbe()
    val dex = TestProbe()
    val limits = configs.CandidateSourceConfig.Default.copy(maxTxs = 4)
    val f = fixture(sources = Seq(CandidateSource("rollups", rollups.ref), CandidateSource("lithosdex", dex.ref)),
      config = collectingConfig.copy(blockTxTimeout = 4000, sources = Map("rollups" -> limits, "lithosdex" -> limits)))
    advanceTo(f, 100)
    requested(rollups)
    requested(dex)
    val parent = CandidateTx("parent", "{}", CandidateTx.MempoolAncestor)
    val transform = CandidateTx("transform", "{}", CandidateTx.HoldingTransform)
    rollups.reply(BlockTxsReady(100, Seq(CandidateBundle(Vector(parent, transform),
      Seq(transactions.candidate.BlockTxMessages.ChainFromMempool("parent"))))))
    dex.reply(BlockTxsReady(100, Seq(payout("swap"))))

    val pkg = f.parent.expectMsgType[BlockPackageReady](1.second).pkg
    pkg.blockTxs.map(_.id) shouldBe Seq("parent", "transform", "swap")
    pkg.protocolTxs shouldBe Set("transform")
  }

  "A superseded genesis build" should "not publish when a rebuild arrives at the same height" in {
    val source = TestProbe()
    val f = fixture(sources = Seq(CandidateSource(configs.CandidateSourceConfig.Rollups, source.ref)))
    f.stub.holdAt = Set(100)
    f.builder ! ChainAdvanced(100)
    awaitAssert(f.stub.builtFor should have size 1)
    // Wait for the rebuild's source notification before releasing the old build.
    f.builder ! RebuildCandidate
    source.expectMsg(CandidateTxsDropped(100, rebuilding = true))
    f.stub.release()
    published(f).blockHeight shouldEqual 100
    awaitAssert(f.stub.builtFor should have size 2)
    f.parent.expectNoMessage(500.millis)
  }

  "Ranking" should "prefer the highest bid while every box is young" in {
    val boxes = boxesWith(Seq((1000000L, 100, 1000000L), (2000000L, 100, 9000000L), (3000000L, 100, 4000000L)))
    val f = fixture(boxes = Some(boxes))
    advanceTo(f, 150).collateral.collateralId shouldEqual boxes(1).id
  }

  it should "offer every usable box for random selection, regardless of age or bid" in {
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 180, 900000L),
      (3000000L, 190, 100L)))
    CandidateTxBuilder.selectionPool(boxes, 200, cfg.clearanceAge, CandidateConfig.HighestFee)
      .map(_.id) shouldBe Seq(boxes.head.id)
    CandidateTxBuilder.selectionPool(boxes, 200, cfg.clearanceAge, CandidateConfig.Random)
      .map(_.id) shouldBe boxes.map(_.id)
  }

  it should "keep the highest-fee pick when its lender key is not excluded" in {
    val boxes = boxesWith((1 to 30).map(i => (i * 1000000L, 100 + i, i * 100000L)))
    val random = new scala.util.Random(7)
    (1 to 20).foreach { _ =>
      CandidateTxBuilder.draw(boxes, 140, cfg.clearanceAge, CandidateConfig.HighestFee, _ => false, random)
        .id shouldBe boxes.last.id
    }
  }

  it should "draw from the 10 highest bids and the 10 oldest boxes when the pick's lender key is excluded" in {
    // Bids rise with inclusion height, so the highest bids are the newest boxes and the two sets are disjoint.
    val boxes = boxesWith((1 to 30).map(i => (i * 1000000L, 100 + i, i * 100000L)))
    val excluded: CollateralCandidate => Boolean = _.id == boxes.last.id
    val fallback = CandidateTxBuilder.excludedFallback(boxes, excluded).map(_.id).toSet
    fallback shouldBe (boxes.slice(19, 29) ++ boxes.take(10)).map(_.id).toSet
    val random = new scala.util.Random(7)
    val drawn = (1 to 400).map(_ =>
      CandidateTxBuilder.draw(boxes, 140, cfg.clearanceAge, CandidateConfig.HighestFee, excluded, random).id).toSet
    drawn shouldBe fallback
  }

  it should "leave high bids on excluded keys out of the fallback's highest bids, but not out of its oldest" in {
    // The 10 highest bids are on an excluded key; so is the oldest box.
    val boxes = boxesWith((1 to 30).map(i => (i * 1000000L, 100 + i, i * 100000L)))
    val excludedIds = (boxes.takeRight(10) :+ boxes.head).map(_.id).toSet
    val fallback = CandidateTxBuilder.excludedFallback(boxes, c => excludedIds(c.id)).map(_.id).toSet
    fallback shouldBe (boxes.slice(10, 20) ++ boxes.take(10)).map(_.id).toSet
    fallback should not contain boxes.last.id
    fallback should contain(boxes.head.id)
  }

  it should "count a box once when it is both a highest bid and one of the oldest" in {
    val boxes = boxesWith((1 to 12).map(i => (i * 1000000L, 100 + i, (13 - i) * 100000L)))
    CandidateTxBuilder.excludedFallback(boxes, _ => false).map(_.id) shouldBe boxes.take(10).map(_.id)
  }

  it should "tie every box in the highest bid step, whatever its age" in {
    // 80, 50 and 10 blocks old at 200, so none is overdue and only the lower step is left out.
    val boxes = boxesWith(Seq((1000000L, 120, 5000000L), (2000000L, 150, 5000000L), (3000000L, 190, 5000000L),
      (4000000L, 110, 4000000L)))
    CandidateTxBuilder.selectionPool(boxes, 200, cfg.clearanceAge, CandidateConfig.HighestFee)
      .map(_.id) shouldBe boxes.take(3).map(_.id)
  }

  it should "spread its draws across boxes tied on the highest bid" in {
    // If every client drew the same tied box, a lagging index would hand each of them the box the
    // last block spent. Two tied boxes landing on one side 30 times running is a 2-in-a-billion miss.
    val boxes = boxesWith(Seq((1000000L, 90, 5000000L), (2000000L, 100, 5000000L), (3000000L, 100, 4000000L)))
    val f = fixture(boxes = Some(boxes))
    val drawn = (101 to 130).map(h => advanceTo(f, h).collateral.collateralId).toSet
    drawn shouldBe boxes.take(2).map(_.id).toSet
  }

  it should "tie priority fees in the same 0.001 ERG step and leave out the step below" in {
    // Lenders outbid one another by a nanoERG or two, so the exact top bid is often a single box.
    // Finder shares here: priority fees 0.030000015, 0.030, 0.030999995 and 0.029999995 ERG.
    val boxes = boxesWith(Seq((1000000L, 150, 6000003L), (2000000L, 150, 6000000L), (3000000L, 150, 6199999L),
      (4000000L, 150, 5999999L)))
    CandidateTxBuilder.bestCandidates(boxes, 200).map(_.id) shouldBe boxes.take(3).map(_.id)
  }

  it should "separate priority fees one step apart even within a 0.001 ERG step of finder share" in {
    // 0.0002 ERG of finder share is 0.001 ERG of priority fee: 0.031 against 0.030.
    val boxes = boxesWith(Seq((1000000L, 150, 6200000L), (2000000L, 150, 6000000L)))
    CandidateTxBuilder.bestCandidates(boxes, 200).map(_.id) shouldBe Seq(boxes.head.id)
  }

  it should "let a bid one full step higher win alone, rounding steps down" in {
    val boxes = boxesWith(Seq((1000000L, 150, 7000000L), (2000000L, 150, 6999999L)))
    CandidateTxBuilder.bestCandidates(boxes, 200).map(_.id) shouldBe Seq(boxes.head.id)
  }

  it should "tie overdue boxes of the same age by bid step as well" in {
    // The first three are 100 blocks old at 200 and overdue; the last bids most but is not.
    val boxes = boxesWith(Seq((1000000L, 100, 2000001L), (2000000L, 100, 2000000L), (3000000L, 100, 1999999L),
      (4000000L, 150, 9000000L)))
    CandidateTxBuilder.bestCandidates(boxes, 200, clearanceAge = 100).map(_.id) shouldBe boxes.take(2).map(_.id)
  }

  it should "take the oldest overdue box even when a younger one bids more" in {
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 180, 9000000L)))
    val f = fixture(boxes = Some(boxes))
    // The first box is 100 blocks old at height 200, the second is 20.
    advanceTo(f, 200).collateral.collateralId shouldEqual boxes.head.id
  }

  it should "not treat a box one block short of the threshold as overdue" in {
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 180, 9000000L)))
    val f = fixture(boxes = Some(boxes))
    // One block earlier the same box is only 99 old, so the bid still decides.
    advanceTo(f, 199).collateral.collateralId shouldEqual boxes(1).id
  }

  it should "draw by the configured clearance age, not the minimum" in {
    // The same pair as above: 100 blocks old is overdue at the minimum, and nowhere near 7200.
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 180, 9000000L)))
    val f = fixture(boxes = Some(boxes), config = cfg.copy(clearanceAge = 7200))
    advanceTo(f, 200).collateral.collateralId shouldEqual boxes(1).id
  }

  "The default clearance age" should "let the bid decide until a box is 7200 blocks old" in {
    val boxes = boxesWith(Seq((1000000L, 100, 0L), (2000000L, 7000, 9000000L)))
    CandidateTxBuilder.bestCandidates(boxes, 7299).map(_.id) shouldEqual Seq(boxes(1).id)
    CandidateTxBuilder.bestCandidates(boxes, 7300).map(_.id) shouldEqual Seq(boxes.head.id)
    CandidateConfig.Default.clearanceAge shouldEqual 7200
  }

  "A box the block just spent" should "not be offered again on the next block" in {
    // Keep the spent collateral excluded while the indexer still reports it.
    val f = fixture()
    val first = advanceTo(f, 100)
    val spent = first.collateral.collateralId

    // The block is found: the pool reports the spend, then the chain advances.
    f.builder ! CollateralSpent(spent)
    val second = advanceTo(f, 101)
    second.collateral.collateralId should not equal spent
  }

  it should "stay out even when a lagging refresh reports it as unspent" in {
    // The sole collateral box must remain excluded when a later refresh still reports it.
    val f = fixture(boxCount = 1)
    val spent = f.ids.head
    advanceTo(f, 100).collateral.collateralId shouldEqual spent

    f.builder ! CollateralSpent(spent)
    // The indexer is behind and still reports the box as unspent.
    f.builder ! CandidateBuilder.RefreshCollateralSet
    Thread.sleep(500)

    f.builder ! ChainAdvanced(101)
    withClue("a box known to be spent must not be built on, even when the node still lists it: ") {
      f.parent.expectNoMessage(3.seconds)
    }
  }

  it should "be forgiven after the memory expires, so a good box is not lost forever" in {
    // CollateralSpent is also sent when the node merely declines a transaction, where the box may be
    // perfectly good — so the exclusion has a ceiling rather than being permanent.
    val f = fixture(boxCount = 1)
    val only = f.ids.head
    val first = advanceTo(f, 100)
    first.collateral.collateralId shouldEqual only

    f.builder ! CollateralSpent(only)
    // With the only box excluded there is nothing to build on for the next few blocks...
    f.builder ! ChainAdvanced(101)
    f.parent.expectNoMessage(2.seconds)

    // ...and past the ceiling it returns.
    val recovered = advanceTo(f, 100 + CandidateBuilder.SpentMemoryBlocks + 1)
    recovered.collateral.collateralId shouldEqual only
  }

  "A box that cannot build" should "be skipped so the next attempt draws another" in {
    // Fail the first draw so the retry must select the remaining collateral box.
    val f = fixture(boxCount = 2)
    f.stub.failNextBuilds = 1

    val recovered = advanceTo(f, 100)
    f.stub.builtFor should have size 2
    f.stub.builtFor.distinct should have size 2
    recovered.collateral.collateralId shouldEqual f.stub.builtFor.last
  }

  "A set where every box fails" should "produce no package rather than a bad one" in {
    val f = fixture(boxCount = 2)
    f.stub.failing = f.ids.toSet

    f.builder ! ChainAdvanced(100)
    f.parent.expectNoMessage(3.seconds)
  }

  "A package" should "name the height it was built for" in {
    val f = fixture()
    advanceTo(f, 4242).blockHeight shouldEqual 4242
  }

  "A ChainAdvanced that does not move forward" should "be ignored" in {
    val f = fixture()
    advanceTo(f, 100)
    f.builder ! ChainAdvanced(100)
    f.parent.expectNoMessage(1.second)
    f.builder ! ChainAdvanced(99)
    f.parent.expectNoMessage(1.second)
  }

  "No message" should "be able to restart the actor" in {
    // Every failure path here is supposed to degrade rather than stop. An exception in `receive`
    // restarts the actor and empties the collateral set, which is a mining outage.
    val f = fixture()
    advanceTo(f, 100)

    val hostile: Seq[Any] = Seq(
      ChainAdvanced(0), ChainAdvanced(-1), RebuildCandidate,
      CollateralSpent(""), CollateralSpent("not-a-box-id"), BlockTxsRejected(0),
      BlockTxsRejected(Int.MaxValue), CandidateBuilder.RefreshCollateralSet, "garbage", 42
    )
    hostile.foreach(m => f.builder ! m)
    Thread.sleep(1500)
    f.parent.receiveWhile(2.seconds) { case _: BlockPackageReady => () }

    // Still alive and still building.
    advanceTo(f, 200).blockHeight shouldEqual 200
  }
}
