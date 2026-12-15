package transactions.engine.wallet
import transactions.engine.wallet.EngineWalletState

import akka.actor.{ActorRef, ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import configs.NodeContext
import mutations.NodeWallet
import mutations.NodeWallet.MINER_REWARD_DELAY
import node.NodeApi
import node.model._
import node.MutationConversions._
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import org.ergoplatform.sdk.ErgoId
import support.FakeNodeContext
import transactions.engine.EngineJoinGuard
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{InputUTXO, Token, UTXO}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{Await, Future}
import scala.util.{Failure, Success}

/**
 * The reservation lifecycle — the launch blocker the 2026-08-11 audit closed, pinned by nothing
 * until now.
 *
 * The defect: `ResetUsedInputs` cleared every reservation on a fifteen-minute tick, while the
 * refresh RETAINED reserved boxes the node had stopped reporting — which is precisely the signal
 * they were spent. A box spent at t=0 survived the refresh because it was reserved, then became
 * selectable again at t=15min. These assert the three named endings that replaced it.
 *
 * Boxes are identified by VALUE, not by the id they are constructed with: `toInputUTXO` recomputes
 * the id from the box's contents, so a synthetic one does not survive the conversion.
 */
object EngineWalletStateSpec {
  val NoAutoSweep: configs.WalletConfig =
    configs.WalletConfig.Default.copy(rewardSweep = configs.RewardSweepConfig(enabled = false, intervalMs = 1800000L))
  val config: com.typesafe.config.Config =
    com.typesafe.config.ConfigFactory.parseString("akka.test.single-expect-default = 20s").withFallback(com.typesafe.config.ConfigFactory.load())
}
class EngineWalletStateSpec extends TestKit(ActorSystem("wallet-manager-spec", EngineWalletStateSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar {

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val erg = 1000000000L

  "Funding selection" should "finish while a full wallet refresh is stalled" in {
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val entered = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    when(api.indexerEnabled).thenAnswer { _ =>
      entered.countDown()
      release.await(15, java.util.concurrent.TimeUnit.SECONDS)
      false
    }
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging]))
      .thenReturn(Success(Seq(walletBox(wallet, erg))))
    val manager = system.actorOf(Props(new EngineWalletState(ctx)))
    try {
      manager ! RefreshBoxes
      entered.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      val funding = EngineFunding(manager, 2.seconds, system.dispatcher)
      val allocation = funding.reserveCovering(erg)
      allocation.inputs.map(_.value) shouldBe Seq(erg)
      allocation.release()
    } finally { release.countDown(); system.stop(manager) }
  }

  /** A EngineWalletState whose clock the test drives, so a reservation can age without waiting it out. */
  // The automatic reward sweep is off, so a coinbase in a fixture stays where the test put it.
  private class TestableEngineWalletState(ctx: NodeContext, clock: () => Long) extends EngineWalletState(ctx, EngineWalletStateSpec.NoAutoSweep) {
    override protected def now(): Long = clock()
  }

  private def walletBox(wallet: NodeWallet, value: Long, assets: Seq[NodeAsset] = Seq.empty): WalletBox =
    WalletBox(
      box = support.CanonicalNodeBox(boxId = f"$value%064x", transactionId = "aa" * 32, value = value, index = 0,
        creationHeight = 100, ergoTree = wallet.contract.ergoTreeHex, assets = assets),
      address = wallet.p2pk.toString, confirmationsNum = Some(10), creationTransaction = "aa" * 32,
      creationOutIndex = 0, inclusionHeight = Some(100), spendingTransaction = None,
      spendingHeight = None, spent = false, onchain = true, scans = Seq(10))

  private def coinbase(wallet: NodeWallet, value: Long, creationHeight: Int = 1): IndexedBox =
    IndexedBox(
      box = support.CanonicalNodeBox(boxId = f"$value%064x", transactionId = "bb" * 32, value = value, index = 0,
        creationHeight = creationHeight, ergoTree = wallet.rewardTrees.keys.head),
      address = "reward", inclusionHeight = creationHeight, globalIndex = 1L)

  // ─── harness ──────────────────────────────────────────────────────────────

  private case class Fixture(mgr: ActorRef, wallet: NodeWallet, probe: TestProbe, height: Int)

  /**
   * A started EngineWalletState with the node reporting what the builders say, and its first refresh
   * already applied — awaited rather than slept on, except where a test needs to observe an EMPTY
   * result, which cannot be distinguished from "not yet refreshed" by polling.
   */
  private def fixture(mkBoxes: NodeWallet => Seq[WalletBox] = _ => Seq.empty,
                      mkRewards: NodeWallet => Seq[IndexedBox] = _ => Seq.empty,
                      indexer: Boolean = true,
                      rewardsFail: Boolean = false,
                      time: () => Long = () => System.currentTimeMillis()): Fixture = {
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val boxes = mkBoxes(wallet)
    val rewards = mkRewards(wallet)

    when(api.indexerEnabled).thenReturn(indexer)
    // One page then a short one: `loadAll` pages to exhaustion and stops when a page is not full.
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      if (inv.getArgument[Paging](1).offset == 0) Success(boxes) else Success(Seq.empty[WalletBox])
    }
    if (rewardsFail)
      when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
        .thenReturn(Failure(new RuntimeException("indexer refused")))
    else
      when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
        .thenAnswer { inv =>
          Success(rewards.filter(_.box.ergoTree == inv.getArgument[String](0)))
        }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, time)))
    val probe = TestProbe()
    val height = ctx.getClient.execute(_.getHeight)
    mgr ! RefreshBoxes
    // Settle the refresh before any assertion. It runs in a Future off the mailbox, so an ask that
    // arrives first would see an empty wallet and read as a failure of the thing under test.
    Thread.sleep(1200)
    Fixture(mgr, wallet, probe, height)
  }

  /** What a selection hands out. Unless `track`, it is released again, so a later ask sees the same wallet. */
  private def offered(f: Fixture, need: Long, tokens: Seq[Token] = Seq.empty,
                      track: Boolean = false): Seq[InputUTXO] =
    selected(f, SelectInputs(need, tokens), track)

  private def selected(f: Fixture, request: SelectInputs, track: Boolean = false): Seq[InputUTXO] = {
    f.probe.send(f.mgr, request)
    val inputs = f.probe.expectMsgType[WalletInputs].inputs
    if (!track) f.probe.send(f.mgr, ReleaseInputs(request.reservationId))
    inputs
  }

  private def values(boxes: Seq[InputUTXO]): Seq[Long] = boxes.map(_.value).sorted

  "Settlement selection" should "leave the lender's circulating unit out of engine reservations" in {
    val asset = "ac" * 32
    val f = fixture(w => Seq(walletBox(w, 9 * erg, Seq(NodeAsset(asset, 1L))), walletBox(w, 3 * erg)))
    val inputs = selected(f, SelectInputs(erg, avoidTokens = Set(asset)))
    values(inputs) shouldBe Seq(3 * erg)
    inputs.flatMap(_.tokens).map(_.id.toString) should not contain asset
    system.stop(f.mgr)
  }

  "A one-box confirmed selection" should "pass over boxes the caller says are already spent" in {
    val f = fixture(w => Seq(walletBox(w, 2 * erg), walletBox(w, 3 * erg)))
    def pick(avoid: Set[String]): Seq[InputUTXO] =
      selected(f, SelectInputs(erg, single = true, confirmedOnly = true, avoidIds = avoid))
    // The smallest covering box, every time it is asked for alone
    val first = pick(Set.empty)
    values(first) shouldBe Seq(2 * erg)
    values(pick(Set.empty)) shouldBe Seq(2 * erg)
    // A mempool or candidate spend the node's wallet does not yet show moves the choice on
    values(pick(first.map(_.id.toString).toSet)) shouldBe Seq(3 * erg)
    system.stop(f.mgr)
  }

  // ─── the property the whole mechanism exists for ──────────────────────────

  "Engine input ownership" should "survive ordinary refresh and refuse stale-attempt reconciliation" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "engine-lease"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    val hold = EngineHold("holding-operation", "engine-lease", "ab" * 32, Set("cd" * 32), ids)
    f.probe.send(f.mgr, PinEngineInputs(hold))
    f.probe.expectMsg(true)
    f.probe.send(f.mgr, MarkReservationUncertain(hold.reservationId))
    f.probe.send(f.mgr, ResetUsedInputs)
    f.probe.send(f.mgr, RefreshBoxes)
    Thread.sleep(1200)
    offered(f, erg / 2) shouldBe empty
    f.probe.send(f.mgr, GetEngineHolds)
    f.probe.expectMsgType[EngineHolds].holds shouldBe Vector(hold)
    f.probe.send(f.mgr, ResolveEngineInputs(hold.reservationId, hold.txId, Set.empty, ids))
    f.probe.expectMsg(false)
    f.probe.send(f.mgr, EngineSendFinished(hold.reservationId, hold.txId, accepted = false))
    f.probe.send(f.mgr, ResolveEngineInputs(hold.reservationId, "ef" * 32, Set.empty, ids))
    f.probe.expectMsg(false)
    offered(f, erg / 2) shouldBe empty
    f.probe.send(f.mgr, ResolveEngineInputs(hold.reservationId, hold.txId, Set.empty, ids))
    f.probe.expectMsg(true)
    offered(f, erg / 2) should have size 1
  }

  it should "refuse to fund the same public auction twice while the first reply is uncertain" in {
    val f = fixture(w => Seq(walletBox(w, erg), walletBox(w, 2 * erg)))
    def purchase(name: String, tx: String, target: String): EngineHold = {
      val inputs = selected(f, SelectInputs(erg / 2, Seq.empty, reservationId = name), track = true)
      val ids = inputs.map(_.id.toString).toSet
      EngineHold("auction", name, tx, ids + target, ids, publicSpend = true)
    }
    val first = purchase("one", "ab" * 32, "ee" * 32)
    f.probe.send(f.mgr, PinEngineInputs(first))
    f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished(first.reservationId, first.txId, accepted = false))
    val second = purchase("two", "cd" * 32, "ee" * 32)
    f.probe.send(f.mgr, PinEngineInputs(second))
    f.probe.expectMsg(false)
    f.probe.send(f.mgr, PinEngineInputs(second.copy(signedInputIds = second.walletInputIds + ("ff" * 32))))
    f.probe.expectMsg(true)
    system.stop(f.mgr)
  }

  "Two selections inside one refresh window" should "never return the same box" in {
    // The highest-value test in the wallet list: the symptom of failure is a double spend that looks
    // like someone else's. Reservations are subtracted at SELECTION, not only at refresh.
    val f = fixture(w => Seq(walletBox(w, erg), walletBox(w, 2 * erg)))

    val first = offered(f, erg / 2, track = true)
    val second = offered(f, erg / 2, track = true)

    first should not be empty
    second should not be empty
    first.map(_.id.toString).intersect(second.map(_.id.toString)) shouldBe empty
  }

  "A reservation" should "hold without an intervening refresh" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    offered(f, erg / 2, track = true) should have size 1
    // Only one box exists and it is now reserved, so nothing is left to offer.
    offered(f, erg / 2) shouldBe empty
  }

  it should "survive a late release from an older lease of the same box" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    val firstId = "lease-one"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = firstId))
    f.probe.expectMsgType[WalletInputs].inputs should have size 1

    clock.addAndGet(EngineWalletState.ReservationTtlMs + 1L)
    f.mgr ! ResetUsedInputs
    val secondId = "lease-two"
    f.probe.awaitAssert {
      f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
        reservationId = secondId))
      f.probe.expectMsgType[WalletInputs].inputs should have size 1
    }

    f.mgr ! ReleaseInputs(firstId)
    offered(f, erg / 2) shouldBe empty
    f.mgr ! ReleaseInputs(secondId)
    f.probe.awaitAssert(offered(f, erg / 2) should have size 1)
  }

  it should "deny a late submission permit after the box was leased again" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    val firstId = "expired-submission"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = firstId))
    val first = f.probe.expectMsgType[WalletInputs].inputs
    first should have size 1

    clock.addAndGet(EngineWalletState.ReservationTtlMs + 1L)
    f.probe.send(f.mgr, ResetUsedInputs)
    val secondId = "replacement-submission"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = secondId))
    f.probe.expectMsgType[WalletInputs].inputs should have size 1

    f.probe.send(f.mgr, PinEngineInputs(EngineHold("test", firstId, "ab" * 32,
      first.map(_.id.toString).toSet, first.map(_.id.toString).toSet)))
    f.probe.expectMsg(false)
    offered(f, erg / 2) shouldBe empty

    f.probe.send(f.mgr, ReleaseInputs(secondId))
    f.probe.awaitAssert(offered(f, erg / 2) should have size 1, 5.seconds, 100.millis)
  }

  it should "reject an expired queued request without reserving anything" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = "expired", deadlineMillis = clock.get()))
    f.probe.expectMsgType[WalletInputs].inputs shouldBe empty
    offered(f, erg / 2) should have size 1
  }

  it should "not release a submitting lease by TTL or a delayed release message" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    val id = "submitting"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = id))
    val held = f.probe.expectMsgType[WalletInputs].inputs
    held should have size 1
    f.probe.send(f.mgr, PinEngineInputs(EngineHold("test", id, "ab" * 32,
      held.map(_.id.toString).toSet, held.map(_.id.toString).toSet)))
    f.probe.expectMsg(true)
    clock.addAndGet(EngineWalletState.ReservationTtlMs + 1L)
    f.mgr ! ResetUsedInputs
    f.mgr ! ReleaseInputs(id)
    offered(f, erg / 2) shouldBe empty
  }

  it should "cancel a pre-send lease only when every expected input id matches" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    val id = "cancel-before-send"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = id))
    val held = f.probe.expectMsgType[WalletInputs].inputs
    val expectedIds = held.map(_.id.toString).toSet

    f.probe.send(f.mgr, PinEngineInputs(EngineHold("test", id, "ab" * 32, expectedIds, expectedIds)))
    f.probe.expectMsg(true)

    f.probe.send(f.mgr, CancelEngineInputs(id, "ff" * 32))
    offered(f, erg / 2) shouldBe empty

    f.probe.send(f.mgr, CancelEngineInputs(id, "ab" * 32))
    offered(f, erg / 2) should have size 1
  }

  it should "reject commits for selected or unknown reservations without publishing their outputs" in {
    import node.MutationConversions._

    val f = fixture(w => Seq(walletBox(w, erg)))
    val id = "not-submitted"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = id))
    f.probe.expectMsgType[WalletInputs].inputs should have size 1

    val nodeOutput = support.CanonicalNodeBox("dd" * 32, "aa" * 32, 7 * erg, 0, 100,
      f.wallet.contract.ergoTreeHex)
    val output = FakeNodeContext.offlineClient().execute(ctx => nodeOutput.toInputUTXO(ctx))

    f.probe.send(f.mgr, ResolveEngineInputs(id, "ab" * 32, Set.empty, Set("cd" * 32)))
    f.probe.expectMsg(false)
    offered(f, 2 * erg) shouldBe empty

    f.probe.send(f.mgr, ResolveEngineInputs("unknown-reservation", "ab" * 32, Set.empty, Set("cd" * 32)))
    f.probe.expectMsg(false)
    offered(f, 2 * erg) shouldBe empty
  }

  it should "coordinate independent selector facades through one manager" in {
    implicit val ec = system.dispatcher
    val f = fixture(w => Seq(walletBox(w, erg), walletBox(w, 2 * erg)))
    val one = EngineFunding(f.mgr, 2.seconds, ec)
    val two = EngineFunding(f.mgr, 2.seconds, ec)

    val reservations = Await.result(Future.sequence(Seq(
      Future(one.reserve(erg / 2)), Future(two.reserve(erg / 2)))), 5.seconds)
    reservations.flatMap(_.inputs).map(_.id.toString).distinct should have size 2
    reservations.foreach(_.release())
  }

  it should "come back once the caller releases it" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    val reservationId = "explicit-release"
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = reservationId))
    val held = f.probe.expectMsgType[WalletInputs].inputs
    held should have size 1
    offered(f, erg / 2) shouldBe empty

    f.mgr ! ReleaseInputs(reservationId)
    f.probe.awaitAssert(offered(f, erg / 2) should have size 1, 5.seconds, 100.millis)
  }

  // ─── ending one: spent, detected by a complete refresh ────────────────────

  "A reserved box the node stops reporting" should "be collected with its reservation" in {
    // It was spent. Keeping the box because it is reserved, and then clearing the reservation on a
    // timer, is exactly what handed a spent box back out.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val small = walletBox(wallet, erg)
    val large = walletBox(wallet, 5 * erg)
    val reported = new AtomicReference[Seq[WalletBox]](Seq(small, large))

    when(api.indexerEnabled).thenReturn(false)
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      if (inv.getArgument[Paging](1).offset == 0) Success(reported.get()) else Success(Seq.empty[WalletBox])
    }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(erg / 2, Seq.empty))
    val taken = probe.expectMsgType[WalletInputs].inputs
    taken.map(_.value) shouldEqual Seq(erg) // dust-first takes the small one

    // The node now reports only the large box: the reserved one was spent and confirmed.
    reported.set(Seq(large))
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(1000L, Seq.empty))
    val after = probe.expectMsgType[WalletInputs].inputs
    withClue("the spent box must be gone, and only the survivor offered: ") {
      after.map(_.value) shouldEqual Seq(5 * erg)
    }
  }

  it should "retain a submitting lease across refresh so accepted change can still be committed" in {
    import node.MutationConversions._

    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val parent = walletBox(wallet, erg)
    val reported = new AtomicReference[Seq[WalletBox]](Seq(parent))
    val walletReads = new AtomicLong(0L)

    when(api.indexerEnabled).thenReturn(false)
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      if (inv.getArgument[Paging](1).offset == 0) {
        walletReads.incrementAndGet()
        Success(reported.get())
      } else Success(Seq.empty[WalletBox])
    }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    probe.send(mgr, RefreshBoxes)
    probe.awaitAssert(walletReads.get() should be >= 1L, 5.seconds, 50.millis)
    Thread.sleep(300)

    val reservationId = "accepted-after-refresh"
    probe.send(mgr, SelectInputs(erg / 2, Seq.empty,
      reservationId = reservationId))
    val selected = probe.expectMsgType[WalletInputs].inputs
    selected should have size 1
    probe.send(mgr, PinEngineInputs(EngineHold("test", reservationId, "ab" * 32,
      selected.map(_.id.toString).toSet, selected.map(_.id.toString).toSet)))
    probe.expectMsg(true)

    reported.set(Seq.empty)
    probe.send(mgr, RefreshBoxes)
    probe.awaitAssert(walletReads.get() should be >= 2L, 5.seconds, 50.millis)
    Thread.sleep(300)

    val nodeOutput = support.CanonicalNodeBox("ee" * 32, "bb" * 32, 7 * erg, 0, 101,
      wallet.contract.ergoTreeHex)
    val output = FakeNodeContext.offlineClient().execute(bctx => nodeOutput.toInputUTXO(bctx))
    probe.send(mgr, EngineSendFinished(reservationId, "ab" * 32, accepted = true))
    probe.send(mgr, ReturnInputs(Seq(output)))
    probe.send(mgr, SelectInputs(erg, Seq.empty))
    probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldEqual Seq(7 * erg)
  }

  // ─── ending three: stale, by age and only by age ──────────────────────────

  "The sweep" should "leave a young reservation alone" in {
    // The regression for the wholesale wipe. A reservation that is merely young is a box sitting in
    // an unconfirmed transaction, and handing it out again is the double spend.
    val f = fixture(w => Seq(walletBox(w, erg)))
    offered(f, erg / 2, track = true) should have size 1

    f.mgr ! ResetUsedInputs
    Thread.sleep(300)
    offered(f, erg / 2) shouldBe empty
  }

  it should "release one that has aged past the TTL" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    offered(f, erg / 2, track = true) should have size 1
    offered(f, erg / 2) shouldBe empty

    clock.addAndGet(EngineWalletState.ReservationTtlMs + 1)
    f.mgr ! ResetUsedInputs
    f.probe.awaitAssert(offered(f, erg / 2) should have size 1, 5.seconds, 100.millis)
  }

  // ─── single-box selection: which set it may draw from ─────────────────────
  //
  // A fraud proof recreates the slashed bond under input 1's own proposition. A matured coinbase
  // there is contract-valid and produces no error, and the reward is locked again for 720 blocks
  // from the new output's creation height — so the two requests must draw from different sets.

  private def covering(f: Fixture, need: Long): Seq[InputUTXO] =
    selected(f, SelectInputs(need, single = true))

  "The generic one-box request" should "leave matured coinbases for maintenance" in {
    val f = fixture(w => Seq(walletBox(w, 5 * erg)), w => Seq(coinbase(w, 2 * erg)))
    covering(f, erg).map(_.value) shouldEqual Seq(5 * erg)
    f.probe.send(f.mgr, GetSpendableBalance)
    f.probe.expectMsgType[SpendableBalance].nanoErgs shouldBe 5 * erg
    f.probe.send(f.mgr, GetUnlockedRewards)
    f.probe.expectMsgType[RewardSummary].unlockedNanoErgs shouldBe 2 * erg
  }

  "A one-box request" should "take the larger plain box over the cheaper coinbase" in {
    val f = fixture(w => Seq(walletBox(w, 5 * erg)), w => Seq(coinbase(w, 2 * erg)))
    covering(f, erg).map(_.value) shouldEqual Seq(5 * erg)
  }

  it should "refuse rather than reserve when only coinbases can cover it" in {
    // Refusing is the right ending: the caller drops the attempt and retries next tick, where a
    // reward selected and then filtered would have consumed and had to release a lease.
    val f = fixture(mkRewards = w => Seq(coinbase(w, 3 * erg)))
    f.probe.send(f.mgr, SelectInputs(erg, reservationId = "refused-p2pk", single = true))
    f.probe.expectMsgType[WalletInputs].inputs shouldBe empty

    covering(f, erg) shouldBe empty
    f.probe.send(f.mgr, GetUnlockedRewards)
    f.probe.expectMsgType[RewardSummary].unlockedBoxes shouldBe 1
  }

  it should "answer empty once its deadline has passed" in {
    val f = fixture(w => Seq(walletBox(w, 5 * erg)))
    f.probe.send(f.mgr, SelectInputs(erg,
      reservationId = "expired-p2pk", deadlineMillis = 1L, single = true))
    f.probe.expectMsgType[WalletInputs].inputs shouldBe empty

    withClue("an expired request must not have reserved the box on its way out: ") {
      covering(f, erg).map(_.value) shouldEqual Seq(5 * erg)
    }
  }

  it should "release its reservation so the box comes back" in {
    val f = fixture(w => Seq(walletBox(w, 5 * erg)))
    f.probe.send(f.mgr, SelectInputs(erg, reservationId = "held-p2pk", single = true))
    f.probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldEqual Seq(5 * erg)
    covering(f, erg) shouldBe empty

    f.probe.send(f.mgr, ReleaseInputs("held-p2pk"))
    awaitAssert(covering(f, erg).map(_.value) shouldEqual Seq(5 * erg), 5.seconds, 200.millis)
  }

  // ─── the reward-box regression (audit §4b.1) ──────────────────────────────

  "A reserved coinbase" should "survive a complete refresh" in {
    // Introduced by the FIRST version of the reservation fix: the collector compared reservations
    // against the wallet boxes alone, and coinbases live in a separate map — so every reserved
    // coinbase was declared spent on sight and released while its transaction was still in flight.
    val f = fixture(mkRewards = w => Seq(coinbase(w, 3 * erg)))
    val input = FakeNodeContext.offlineClient().execute(ctx => coinbase(f.wallet, 3 * erg).box.toInputUTXO(ctx))
    f.probe.send(f.mgr, ReserveKnownInputs(Seq(input), "consolidation-reward", Long.MaxValue))
    f.probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldEqual Seq(3 * erg)

    f.mgr ! RefreshBoxes
    Thread.sleep(1200)

    withClue("still reported by the node, so still reserved: ") {
      f.probe.send(f.mgr, GetOwnedInputIds)
      f.probe.expectMsgType[Set[String]] should contain(input.id.toString)
      f.probe.send(f.mgr, GetUnlockedRewards)
      f.probe.expectMsgType[RewardSummary].unlockedBoxes shouldBe 0
    }
  }

  "A failed reward lookup" should "not be read as the coinbase having been spent" in {
    // `loadRewards` used to swallow a per-address failure as an empty answer, which to a collector
    // reasoning from absence is indistinguishable from "spent". It now reports incompleteness, and
    // an incomplete refresh collects nothing.
    //
    // The assertion has to be made AFTER the lookup recovers. Asserting during the failure only
    // shows an empty offer, which the defect also produces — for the opposite reason, because the
    // box had vanished from `rewardBoxes` along with its reservation. An earlier version of this
    // test did exactly that and passed with the fix reverted.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val reward = coinbase(wallet, 3 * erg)
    val failing = new AtomicBoolean(false)

    when(api.indexerEnabled).thenReturn(true)
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenReturn(Success(Seq.empty[WalletBox]))
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer { inv =>
        if (failing.get()) Failure(new RuntimeException("indexer refused"))
        else Success(if (inv.getArgument[String](0) == reward.box.ergoTree) Seq(reward) else Seq.empty[IndexedBox])
      }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    val input = ctx.getClient.execute(c => reward.box.toInputUTXO(c))
    probe.send(mgr, ReserveKnownInputs(Seq(input), "consolidation-reward", Long.MaxValue))
    probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldEqual Seq(3 * erg)

    failing.set(true)
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    // The lookup recovers, so the box is reported again. With the reservation intact it stays
    // withheld; released at the failed refresh, it would be handed straight back out — which is the
    // double spend, and the only point at which the two behaviours differ observably.
    failing.set(false)
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, GetOwnedInputIds)
    withClue("a lookup that failed says nothing about whether the box was spent: ") {
      probe.expectMsgType[Set[String]] should contain(input.id.toString)
    }
  }

  // ─── the other half of the same inference (audit §4d.2) ───────────────────

  "An incomplete wallet read" should "collect nothing" in {
    // `loadAll` pages to exhaustion, and a page that fails part way leaves the read partial. A
    // partial read cannot tell "spent" from "not fetched", and guessing wrong releases a reservation
    // on a box sitting in an unconfirmed transaction — the double spend the whole mechanism exists
    // to stop.
    //
    // Asserted after the read RECOVERS, for the same reason as the failed-lookup case above: while
    // the read is partial the box is absent from the offer either way, so that moment cannot tell
    // the two behaviours apart.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val held = walletBox(wallet, erg)
    // A FULL first page is what forces a second request, which is where the blip lands. A read that
    // fails on its first page is partial too, but it would not exercise the paging loop.
    val filler = (1 to configs.WalletConfig.Default.pageSize).map(i => walletBox(wallet, erg + i))
    val blip = new AtomicBoolean(false)

    when(api.indexerEnabled).thenReturn(false)
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      val offset = inv.getArgument[Paging](1).offset
      if (!blip.get()) if (offset == 0) Success(Seq(held)) else Success(Seq.empty[WalletBox])
      else if (offset == 0) Success(filler)
      else Failure(new RuntimeException("connection reset mid-paging"))
    }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(erg / 2, Seq.empty))
    probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldEqual Seq(erg)

    blip.set(true)
    mgr ! RefreshBoxes
    Thread.sleep(2000) // 500 boxes to convert, plus the failed second page

    blip.set(false)
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(erg / 2, Seq.empty))
    withClue("a page that never arrived says nothing about whether the box was spent: ") {
      probe.expectMsgType[WalletInputs].inputs shouldBe empty
    }
  }

  "A coinbase" should "be excluded even when one covers the request outright" in {
    val f = fixture(w => Seq(walletBox(w, erg)), w => Seq(coinbase(w, 3 * erg)))
    offered(f, 1000L).map(_.value) shouldEqual Seq(erg)
  }

  it should "leave an irredundant plain-wallet selection" in {
    val f = fixture(w => Seq(walletBox(w, erg)), w => Seq(coinbase(w, 3 * erg)))
    offered(f, 1000L) should have size 1
  }

  it should "never be chosen when the request needs tokens" in {
    // A coinbase carries none, so preferring one for a token request returns a set that cannot cover
    // it.
    val tokenId = "cc" * 32
    val f = fixture(
      w => Seq(walletBox(w, erg, Seq(NodeAsset(tokenId, 50L)))),
      w => Seq(coinbase(w, 3 * erg)))

    val chosen = offered(f, 1000L, Seq(Token(ErgoId.create(tokenId), 10L)))
    values(chosen) shouldEqual Seq(erg)
    chosen.flatMap(_.tokens).map(_.id.toString) should contain(tokenId)
  }

  "A locked coinbase" should "never be selected" in {
    // The guard is `>`, not `>=`, and it runs against the height captured at the last refresh — which
    // is lower than the live one, so it errs toward holding a box back rather than offering one that
    // is still locked.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val height = ctx.getClient.execute(_.getHeight)
    val exactlyAtBoundary = coinbase(wallet, 3 * erg, creationHeight = height - MINER_REWARD_DELAY)

    when(api.indexerEnabled).thenReturn(true)
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenReturn(Success(Seq.empty[WalletBox]))
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer { inv =>
        Success(if (inv.getArgument[String](0) == exactlyAtBoundary.box.ergoTree) Seq(exactlyAtBoundary)
                else Seq.empty[IndexedBox])
      }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(1000L, Seq.empty))
    withClue(s"creationHeight + $MINER_REWARD_DELAY == chainHeight is still locked: ") {
      probe.expectMsgType[WalletInputs].inputs shouldBe empty
    }
    probe.send(mgr, GetUnlockedRewards)
    val locked = probe.expectMsgType[RewardSummary]
    locked.lockedBoxes shouldBe 1
    locked.unlockedBoxes shouldBe 0
    locked.blocksUntilFirstUnlock shouldBe Some(1)
    val input = ctx.getClient.execute(c => exactlyAtBoundary.box.toInputUTXO(c))
    probe.send(mgr, ReserveKnownInputs(Seq(input), "locked-consolidation", Long.MaxValue))
    probe.expectMsgType[WalletInputs].inputs shouldBe empty
    probe.send(mgr, ClaimUnlockedRewards)
    probe.expectMsgType[RewardsClaimed].chunks shouldBe empty
  }

  // ─── signable filter ──────────────────────────────────────────────────────

  "A box this client cannot sign for" should "never be selected" in {
    // Live since the genesis transaction started returning permit change to a derived lender
    // address: a P2PK box the node's wallet does track and the prover could not sign, which
    // surfaced as intermittent unexplained signing failures.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val foreign = WalletBox(
      box = support.CanonicalNodeBox("ff" * 32, "aa" * 32, erg, 0, 100,
        "0008cd02856c5e4eb4b915005dccb8e0f42bed1777cae48565be13a77cbf31e3c93f4515"),
      address = "foreign", confirmationsNum = Some(1), creationTransaction = "aa" * 32,
      creationOutIndex = 0, inclusionHeight = Some(100), spendingTransaction = None,
      spendingHeight = None, spent = false, onchain = true, scans = Seq(10))

    when(api.indexerEnabled).thenReturn(false)
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      if (inv.getArgument[Paging](1).offset == 0) Success(Seq(foreign)) else Success(Seq.empty[WalletBox])
    }

    val mgr = system.actorOf(Props(new TestableEngineWalletState(ctx, () => System.currentTimeMillis())))
    val probe = TestProbe()
    mgr ! RefreshBoxes
    Thread.sleep(1200)

    probe.send(mgr, SelectInputs(1000L, Seq.empty))
    probe.expectMsgType[WalletInputs].inputs shouldBe empty
    wallet.signableTrees should not contain foreign.box.ergoTree
  }

  // ─── complete selection ──────────────────────────────────────────────────

  "A token request" should "fail atomically when the token amount is unavailable" in {
    val tokenId = "ab" * 32
    val f = fixture(w => Seq(walletBox(w, erg, Seq(NodeAsset(tokenId, 5L)))))

    offered(f, 1000L, Seq(Token(ErgoId.create(tokenId), 6L)), track = true) shouldBe empty
    withClue("a failed request must not reserve its partial selection: ") {
      offered(f, 1000L).map(_.value) shouldEqual Seq(erg)
    }
  }

  it should "aggregate duplicate requirements for the same token" in {
    val tokenId = "ac" * 32
    val f = fixture(w => Seq(walletBox(w, erg, Seq(NodeAsset(tokenId, 15L)))))

    offered(f, 1000L, Seq(
      Token(ErgoId.create(tokenId), 10L),
      Token(ErgoId.create(tokenId), 5L))) should have size 1
  }

  it should "use remaining token-bearing boxes to cover an ERG shortfall" in {
    val tokenId = "ad" * 32
    val f = fixture(w => Seq(
      walletBox(w, 1000000L, Seq(NodeAsset(tokenId, 100L))),
      walletBox(w, erg, Seq(NodeAsset(tokenId, 1L)))))

    val chosen = offered(f, erg / 2, Seq(Token(ErgoId.create(tokenId), 50L)))
    values(chosen) shouldEqual Seq(1000000L, erg)
  }

  it should "skip boxes that no longer advance an unmet token requirement" in {
    val tokenA = "b1" * 32
    val tokenB = "b2" * 32
    val f = fixture { w =>
      walletBox(w, 20000000L, Seq(NodeAsset(tokenA, 100L))) +:
        (1 to configs.WalletConfig.Default.maxInputs).map { i =>
          walletBox(w, 10000000L + i, Seq(NodeAsset(tokenA, 99L)))
        } :+
        walletBox(w, 30000000L, Seq(NodeAsset(tokenB, 1L)))
    }

    val chosen = offered(f, 1000L, Seq(
      Token(ErgoId.create(tokenA), 100L),
      Token(ErgoId.create(tokenB), 1L)))

    chosen should have size 2
    chosen.flatMap(_.tokens).map(_.id).toSet should contain allOf (
      ErgoId.create(tokenA), ErgoId.create(tokenB))
  }

  it should "prune a mixed token box once two later boxes make it redundant" in {
    val tokenA = "c1" * 32
    val tokenB = "c2" * 32
    val f = fixture(w => Seq(
      walletBox(w, 3 * erg, Seq(NodeAsset(tokenA, 60L), NodeAsset(tokenB, 60L))),
      walletBox(w, 4 * erg, Seq(NodeAsset(tokenA, 100L))),
      walletBox(w, 5 * erg, Seq(NodeAsset(tokenB, 100L)))))

    val chosen = offered(f, 1000L, Seq(
      Token(ErgoId.create(tokenA), 100L), Token(ErgoId.create(tokenB), 100L)))
    chosen should have size 2
    chosen.map(_.value).toSet shouldEqual Set(4 * erg, 5 * erg)
  }

  it should "use a compact token-bearing ERG top-up when tokenless change would exceed the cap" in {
    val requiredTokenBoxes = configs.WalletConfig.Default.maxInputs - 1
    val requirements = (1 to requiredTokenBoxes).map { i =>
      val id = f"${i + 100}%064x"
      (NodeAsset(id, 1L), Token(ErgoId.create(id), 1L))
    }
    val f = fixture { w =>
      requirements.map { case (asset, _) => walletBox(w, 1000000L, Seq(asset)) } ++
        Seq(
          walletBox(w, 12000000L),
          walletBox(w, 14000000L),
          walletBox(w, 30000000L, Seq(NodeAsset("fe" * 32, 1L))))
    }

    val chosen = offered(f, 100000000L, requirements.map(_._2))
    chosen should have size configs.WalletConfig.Default.maxInputs
    chosen.map(_.value) should contain(30000000L)
    chosen.map(_.value) should not contain 12000000L
    chosen.map(_.value) should not contain 14000000L
  }

  it should "fail when surplus tokens need a change box the wallet cannot fund" in {
    val tokenId = "ae" * 32
    val f = fixture(w => Seq(walletBox(w, 1000L, Seq(NodeAsset(tokenId, 2L)))))

    offered(f, 1000L, Seq(Token(ErgoId.create(tokenId), 1L))) shouldBe empty
  }

  it should "fund only the remaining token-change deficit from small boxes" in {
    val tokenId = "c3" * 32
    val requiredErg = 10000000L
    val currentExcess = UTXO.MIN_CHANGE - 400000L
    val f = fixture(w => Seq(
      walletBox(w, requiredErg + currentExcess, Seq(NodeAsset(tokenId, 2L))),
      walletBox(w, 400000L)))

    val chosen = offered(f, requiredErg, Seq(Token(ErgoId.create(tokenId), 1L)))
    chosen should have size 2
  }

  "An ERG-only request" should "prefer tokenless boxes when they can cover it" in {
    val tokenId = "af" * 32
    val f = fixture(w => Seq(
      walletBox(w, erg / 2, Seq(NodeAsset(tokenId, 1L))),
      walletBox(w, erg)))

    val chosen = offered(f, erg / 2)
    chosen should have size 1
    chosen.head.tokens shouldBe empty
    chosen.head.value shouldEqual erg
  }

  it should "return no inputs for an empty request" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    offered(f, 0L) shouldBe empty
  }

  it should "fall back to a compact token-bearing box when tokenless funds exceed the input cap" in {
    val tokenId = "b3" * 32
    val tokenless = (1 to (configs.WalletConfig.Default.maxInputs + 1)).map(i => 1000000L + i)
    val required = tokenless.sum
    val f = fixture { w =>
      tokenless.map(walletBox(w, _)) :+ walletBox(w, erg, Seq(NodeAsset(tokenId, 1L)))
    }

    val chosen = offered(f, required)
    chosen should have size 1
    chosen.head.value shouldEqual erg
    chosen.head.tokens.map(_.id.toString) should contain(tokenId)
  }

  "The input cap" should "reject a selection requiring more than wallet.max-inputs boxes" in {
    val f = fixture(w => (1 to (configs.WalletConfig.Default.maxInputs + 1)).map(i => walletBox(w, i.toLong)))
    val total = (1L to (configs.WalletConfig.Default.maxInputs + 1).toLong).sum

    offered(f, total) shouldBe empty
  }

  // ─── change handed back mid-run ───────────────────────────────────────────

  "ReturnInputs" should "make unconfirmed change selectable before it confirms" in {
    // A chained run spends its own change before the node can report it. Without this the next
    // transaction in the run has nothing to draw on.
    import node.MutationConversions._

    val f = fixture()
    offered(f, 1000L) shouldBe empty

    val change = support.CanonicalNodeBox("dd" * 32, "aa" * 32, 7 * erg, 0, 100, f.wallet.contract.ergoTreeHex)
    val converted = FakeNodeContext.offlineClient().execute(ctx => change.toInputUTXO(ctx))

    f.mgr ! ReturnInputs(Seq(converted))
    f.probe.awaitAssert(offered(f, 1000L).map(_.value) shouldEqual Seq(7 * erg), 5.seconds, 100.millis)
  }

  it should "ignore change the prover cannot sign for" in {
    // Guards the same hazard as the selection filter, on the path that bypasses the node entirely.
    import node.MutationConversions._

    val f = fixture()
    val foreign = support.CanonicalNodeBox("dd" * 32, "aa" * 32, 7 * erg, 0, 100,
      "0008cd02856c5e4eb4b915005dccb8e0f42bed1777cae48565be13a77cbf31e3c93f4515")
    val converted = FakeNodeContext.offlineClient().execute(ctx => foreign.toInputUTXO(ctx))

    f.mgr ! ReturnInputs(Seq(converted))
    Thread.sleep(300)
    offered(f, 1000L) shouldBe empty
  }

  // ─── a wallet larger than the descriptor cache ────────────────────────────

  "A wallet past the descriptor cache" should "settle uncertain and spent reservations like any other" in {
    // The descriptor list stops at the ceiling, but the walk still reads every page. Treating that
    // read as partial left uncertain boxes withheld for good and spent selections for the TTL.
    val api = mock[NodeApi]
    val (ctx, _, wallet) = FakeNodeContext(api, numAddresses = 1)
    val (a, b, c) = (walletBox(wallet, erg), walletBox(wallet, 2 * erg), walletBox(wallet, 3 * erg))
    // The cache holds one descriptor, always `first`'s, so every read here is truncated and the
    // boxes under test sit past what the cache keeps.
    val (first, last) = (walletBox(wallet, 10 * erg), walletBox(wallet, 20 * erg))
    val reported = new AtomicReference[Seq[WalletBox]](Seq(first, a, b, c, last))
    when(api.indexerEnabled).thenReturn(false)
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      if (inv.getArgument[Paging](1).offset == 0) Success(reported.get()) else Success(Seq.empty[WalletBox])
    }
    val limits = configs.WalletConfig.Default.copy(maxDescriptors = 1)
    val mgr = system.actorOf(Props(new EngineWalletState(ctx, limits)))
    val probe = TestProbe()
    try {
      mgr ! RefreshBoxes
      Thread.sleep(1200)
      val (inputB, inputC) = ctx.getClient.execute(cx => (b.box.toInputUTXO(cx), c.box.toInputUTXO(cx)))
      probe.send(mgr, ReserveKnownInputs(Seq(inputB, inputC), "ambiguous", Long.MaxValue))
      probe.expectMsgType[WalletInputs].inputs should have size 2
      probe.send(mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "selected", single = true))
      probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldBe Seq(erg)
      probe.send(mgr, MarkReservationUncertain("ambiguous"))

      // a was spent by the selection's transaction and c by the ambiguous send; b survived.
      reported.set(Seq(first, b, last))
      mgr ! RefreshBoxes
      Thread.sleep(1200)

      probe.send(mgr, GetOwnedInputIds)
      probe.expectMsgType[Set[String]] shouldBe empty
      probe.send(mgr, SelectInputs(erg, Seq.empty, single = true))
      probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldBe Seq(2 * erg)
    } finally system.stop(mgr)
  }

  // ─── a send the node refused ──────────────────────────────────────────────

  "A send the node refused" should "free its inputs and the lender key pinned to it" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    val key = "ab" * 32
    val txId = "cd" * 32
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "refused"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    f.probe.send(f.mgr, EngineJoinGuard.Acquire(key, "join")); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineJoinGuard.Pin(key, "join", txId, Set("refused"))); f.probe.expectMsg(true)
    f.probe.send(f.mgr, PinEngineInputs(EngineHold("join", "refused", txId, ids, ids)))
    f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("refused", txId, accepted = false))
    offered(f, erg / 2) shouldBe empty

    f.probe.send(f.mgr, EngineSendRefused("refused", txId))
    offered(f, erg / 2) should have size 1
    f.probe.send(f.mgr, EngineJoinGuard.Keys)
    f.probe.expectMsg(Set.empty[String])
  }

  it should "fall back to the attempt a refused rebuild replaced" in {
    // The replaced attempt may still be pending, so its inputs stay held under its own hold.
    val f = fixture(w => Seq(walletBox(w, erg)))
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "rebuilt"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    val first = EngineHold("rollup", "rebuilt", "01" * 32, ids, ids)
    f.probe.send(f.mgr, PinEngineInputs(first)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("rebuilt", first.txId, accepted = true))
    val finished = first.copy(sendFinished = true, accepted = true)
    val second = EngineHold("rollup", "rebuilt", "02" * 32, ids, ids)
    f.probe.send(f.mgr, PinEngineInputs(second, Some(first.txId))); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("rebuilt", second.txId, accepted = false))

    f.probe.send(f.mgr, EngineSendRefused("rebuilt", second.txId, Some(finished)))
    f.probe.send(f.mgr, GetEngineHolds)
    f.probe.expectMsgType[EngineHolds].holds shouldBe Vector(finished)
    offered(f, erg / 2) shouldBe empty
  }

  // ─── cancelling a send that left the mempool ──────────────────────────────

  "A cancellation" should "take over a finished send's boxes only by spending some of its inputs" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "stale"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    val protocol = "ee" * 32
    val stale = EngineHold("join", "stale", "01" * 32, ids + protocol, ids)
    val cancel = EngineHold("cancel:" + stale.txId, "stale", "02" * 32, ids, ids)
    // Before the stale send finished, nothing may take its boxes over.
    f.probe.send(f.mgr, PinEngineInputs(cancel, None, cancelling = true)); f.probe.expectMsg(false)
    f.probe.send(f.mgr, PinEngineInputs(stale)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, PinEngineInputs(cancel, Some(stale.txId), cancelling = true)); f.probe.expectMsg(false)
    f.probe.send(f.mgr, EngineSendFinished("stale", stale.txId, accepted = true))
    // Spending a box the stale send did not, it would not conflict with it.
    f.probe.send(f.mgr, PinEngineInputs(cancel.copy(signedInputIds = ids + ("dd" * 32)), Some(stale.txId),
      cancelling = true))
    f.probe.expectMsg(false)
    f.probe.send(f.mgr, PinEngineInputs(cancel, Some("03" * 32), cancelling = true)); f.probe.expectMsg(false)
    f.probe.send(f.mgr, PinEngineInputs(cancel, Some(stale.txId), cancelling = true)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, GetEngineHolds)
    f.probe.expectMsgType[EngineHolds].holds.map(_.txId) shouldBe Vector(cancel.txId)
    offered(f, erg / 2) shouldBe empty
  }

  it should "release the lender key once it settles, though the key was pinned to the send it cancelled" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    val key = "ab" * 32
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "join-funding"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    val stale = EngineHold("join", "join-funding", "01" * 32, ids, ids)
    val cancel = EngineHold("cancel:" + stale.txId, "join-funding", "02" * 32, ids, ids)
    f.probe.send(f.mgr, EngineJoinGuard.Acquire(key, "lease")); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineJoinGuard.Pin(key, "lease", stale.txId, Set("join-funding"))); f.probe.expectMsg(true)
    f.probe.send(f.mgr, PinEngineInputs(stale)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("join-funding", stale.txId, accepted = true))
    f.probe.send(f.mgr, PinEngineInputs(cancel, Some(stale.txId), cancelling = true)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("join-funding", cancel.txId, accepted = true))
    f.probe.send(f.mgr, ResolveEngineInputs("join-funding", cancel.txId, ids, Set.empty))
    f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineJoinGuard.Keys)
    f.probe.expectMsg(Set.empty[String])
  }

  "A settled send" should "retire inputs that never reached the chain along with the spent ones" in {
    val f = fixture(w => Seq(walletBox(w, erg)))
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "chained"))
    val ids = f.probe.expectMsgType[WalletInputs].inputs.map(_.id.toString).toSet
    val hold = EngineHold("join", "chained", "01" * 32, ids, ids)
    f.probe.send(f.mgr, PinEngineInputs(hold)); f.probe.expectMsg(true)
    f.probe.send(f.mgr, EngineSendFinished("chained", hold.txId, accepted = true))
    f.probe.send(f.mgr, ResolveEngineInputs("chained", hold.txId, Set.empty, Set.empty, ids))
    f.probe.expectMsg(true)
    f.probe.send(f.mgr, GetOwnedInputIds)
    f.probe.expectMsg(Set.empty[String])
  }

  "A candidate hold" should "be released once it outlives the hold ceiling" in {
    // Normally ended when its height is over. One that never got that signal held its box until restart.
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "candidate"))
    f.probe.expectMsgType[WalletInputs].inputs should have size 1
    f.probe.send(f.mgr, HoldReservationForCandidate("candidate"))
    f.probe.expectMsg(ReservationHeldForCandidate("candidate", accepted = true))
    clock.addAndGet(EngineWalletState.ReservationTtlMs + 1L)
    f.probe.send(f.mgr, ResetUsedInputs)
    offered(f, erg / 2) shouldBe empty
    clock.addAndGet(configs.ReconcileConfig.Default.holdCeilingMs)
    f.probe.send(f.mgr, ResetUsedInputs)
    f.probe.awaitAssert(offered(f, erg / 2) should have size 1, 5.seconds, 100.millis)
  }

  // ─── why an empty answer is empty ─────────────────────────────────────────

  "An empty selection" should "say why unless the wallet is simply short" in {
    val clock = new AtomicLong(1000000L)
    val f = fixture(w => Seq(walletBox(w, erg)), time = () => clock.get())
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, deadlineMillis = clock.get()))
    f.probe.expectMsgType[WalletInputs].unavailable.get should include("expired")
    f.probe.send(f.mgr, SelectInputs(5 * erg, Seq.empty))
    val short = f.probe.expectMsgType[WalletInputs]
    short.inputs shouldBe empty
    short.unavailable shouldBe None
  }

  // ─── the balance summary after a release ──────────────────────────────────

  "A released box" should "count toward the spendable balance before the next refresh" in {
    // The refresh's summary excluded the box while it was held. Served after the release, it made a
    // join quote short of funds the wallet had just got back.
    val f = fixture(w => Seq(walletBox(w, erg), walletBox(w, 2 * erg)))
    f.probe.send(f.mgr, SelectInputs(erg / 2, Seq.empty, reservationId = "held"))
    f.probe.expectMsgType[WalletInputs].inputs.map(_.value) shouldBe Seq(erg)
    f.mgr ! RefreshBoxes
    Thread.sleep(1200)
    f.probe.send(f.mgr, GetSpendableBalance)
    f.probe.expectMsgType[SpendableBalance].nanoErgs shouldBe 2 * erg

    f.probe.send(f.mgr, ReleaseInputs("held"))
    f.probe.send(f.mgr, GetSpendableBalance)
    f.probe.expectMsgType[SpendableBalance].nanoErgs shouldBe 3 * erg
  }
}
