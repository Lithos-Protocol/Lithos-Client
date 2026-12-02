package transactions.rollups

import akka.actor.{ActorRef, ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import support.{FakeCache, FakeNodeContext}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, RequestBlockTxs}
import transactions.rollups.TransactionMessages.RollupTxType._
import transactions.rollups.TransactionMessages._
import transactions.rollups.RollupProcessor.ProcessTransactions

import scala.concurrent.duration._

/**
 * `RollupProcessor` owns the queue of stubs waiting to be sent, and the rule that decides when
 * one is forgotten.
 *
 * Two defects live here historically, and both are silent. Removal used to match on `txType` alone,
 * which deleted every fraud proof for a rollup once one was dispatched; and removal used to happen
 * on the SEND, which lost the whole batch whenever `RollupExecution` refused it — and nothing but
 * a fresh evaluation cycle re-derives a fraud proof stub.
 *
 * `pendingRollupTxs` is private, so everything here is asserted through the messages the actor
 * sends. That is the right level anyway: what matters is whether a stub comes back, not where it was
 * stored.
 */
object RollupProcessorSpec {
  val config: com.typesafe.config.Config =
    com.typesafe.config.ConfigFactory.parseString("akka.test.single-expect-default = 15s")
}

class RollupProcessorSpec extends TestKit(ActorSystem("tx-processor-spec", RollupProcessorSpec.config))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar {

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  /** Transforms disabled, so the three-minute ticker never fires and every tick here is deliberate. */
  private val quietConfig = Configuration.from(Map("state.disableTransforms" -> true))

  private case class Fixture(processor: ActorRef, sync: TestProbe, submission: TestProbe,
                             evaluator: TestProbe, probe: TestProbe, engine: TestProbe)

  private def fixture(): Fixture = {
    val (ctx, _, _) = FakeNodeContext()
    val sync = TestProbe()
    val submission = TestProbe()
    val evaluator = TestProbe()
    val engine = TestProbe()
    val processor = system.actorOf(Props(new RollupProcessor(
      quietConfig, ctx, new FakeCache, sync.ref, evaluator.ref, submission.ref)))
    Fixture(processor, sync, submission, evaluator, TestProbe(), engine)
  }

  private def fpStub(rollup: String, miner: Byte, period: Long = 100L): RollupTxStub =
    RollupTxStub(rollup, Some(period), NISPEvaluation, fpInfo = Some(Array.fill[Byte](32)(miner) -> "fp-hash"))

  private def evalStub(rollup: String, period: Long = 100L): RollupTxStub =
    RollupTxStub(rollup, Some(period), NISPEvaluation)

  /** Seed stubs without a sync round trip — FraudBatch merges straight into the pending map. */
  private def seed(f: Fixture, stubs: RollupTxStub*): Unit = {
    f.processor ! FraudBatch(stubs)
    Thread.sleep(200)
  }

  private def tick(f: Fixture): Unit = f.processor ! ProcessTransactions

  "A funded holding transform" should "share the batch and wait for batch admission" in {
    val f = fixture()
    val holding = RollupTxStub("ab" * 32, Some(100L), HoldingTransform)
    val evaluation = RollupTxStub("cd" * 32, Some(101L), EvalTransform)
    seed(f, holding, evaluation)
    tick(f)
    f.submission.expectMsg(RollupBatch(Seq(holding, evaluation)))
    tick(f)
    f.submission.expectMsg(RollupBatch(Seq(holding, evaluation)))
    f.submission.send(f.processor, BatchAccepted(Seq(holding, evaluation)))
    tick(f)
    f.submission.expectNoMessage(200.millis)
    f.engine.expectNoMessage(100.millis)
  }
  // ─── the §4b.2 regression ─────────────────────────────────────────────────

  "A dispatched batch" should "keep its stubs until they are acknowledged" in {
    // Removal used to happen on the send. Making `batchLock` real made RollupExecution's refusal
    // branch reachable, and a refused batch then lost its stubs outright.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    tick(f)
    val first = f.submission.expectMsgType[RollupBatch]
    first.stubs should have size 1

    // No BatchAccepted — as if the lock had refused it. The next tick must offer it again.
    tick(f)
    val second = f.submission.expectMsgType[RollupBatch]
    second.stubs.map(_.rollupBlockId) shouldEqual Seq("rollup-a")
  }

  it should "forget them once BatchAccepted comes back" in {
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    tick(f)
    val batch = f.submission.expectMsgType[RollupBatch]
    f.processor ! BatchAccepted(batch.stubs)
    Thread.sleep(200)

    tick(f)
    f.submission.expectNoMessage(1.second)
  }

  it should "not lose the others when only one is acknowledged" in {
    // A fraud proof stub is identified by its target, not just its type — matching on type alone is
    // what deleted every other miner's proof for the same rollup.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1), fpStub("rollup-a", 2), fpStub("rollup-a", 3))

    tick(f)
    val batch = f.submission.expectMsgType[RollupBatch]
    batch.stubs should have size 1 // one fraud proof per rollup per tick
    f.processor ! BatchAccepted(batch.stubs)
    Thread.sleep(200)

    // The other two must still be there, one per tick.
    tick(f)
    val next = f.submission.expectMsgType[RollupBatch]
    next.stubs should have size 1
    next.stubs.head.fpInfo.get._1 should not equal batch.stubs.head.fpInfo.get._1
  }

  "Three fraudulent miners on one rollup" should "all be slashed, one tick at a time" in {
    // The machinery is built for many proofs per rollup and was throttled to one in two independent
    // places. They are inherently serial — each spends the same evaluation box — so one per tick is
    // correct; what matters is that all three eventually go out and none silently vanishes.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1), fpStub("rollup-a", 2), fpStub("rollup-a", 3))

    val dispatched = (1 to 3).map { _ =>
      tick(f)
      val batch = f.submission.expectMsgType[RollupBatch]
      batch.stubs should have size 1
      f.processor ! BatchAccepted(batch.stubs)
      Thread.sleep(200)
      batch.stubs.head.fpInfo.get._1.toSeq
    }

    dispatched.distinct should have size 3
    tick(f)
    f.submission.expectNoMessage(1.second)
  }

  // ─── merging ──────────────────────────────────────────────────────────────

  "FraudBatch" should "keep one stub per fraudulent miner rather than collapsing them" in {
    // All the stubs in a batch share a rollupBlockId by construction, so keying them by that
    // collapsed every miner but the last.
    val f = fixture()
    f.processor ! FraudBatch(Seq(fpStub("rollup-a", 1), fpStub("rollup-a", 2)))
    Thread.sleep(200)

    val seen = (1 to 2).map { _ =>
      tick(f)
      val batch = f.submission.expectMsgType[RollupBatch]
      f.processor ! BatchAccepted(batch.stubs)
      Thread.sleep(200)
      batch.stubs.head.fpInfo.get._1.toSeq
    }
    seen.distinct should have size 2
  }

  it should "not add the same target twice" in {
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))
    seed(f, fpStub("rollup-a", 1))

    tick(f)
    val batch = f.submission.expectMsgType[RollupBatch]
    f.processor ! BatchAccepted(batch.stubs)
    Thread.sleep(200)

    tick(f)
    f.submission.expectNoMessage(1.second)
  }

  it should "not trigger a sync query" in {
    // FraudBatch is merged directly rather than through PublishedRollupMap, which would spend a full
    // GetSynced round trip re-validating entries the evaluator just derived from current state.
    val f = fixture()
    f.processor ! FraudBatch(Seq(fpStub("rollup-a", 1)))
    f.sync.expectNoMessage(1.second)
  }

  // ─── evaluation stubs ─────────────────────────────────────────────────────

  "Evaluation stubs" should "go to the evaluator and be consumed on the send" in {
    // RollupEvaluator takes every set it is given, so there is nothing to acknowledge.
    val f = fixture()
    f.processor ! FraudBatch(Seq(evalStub("rollup-b")))
    Thread.sleep(200)

    tick(f)
    f.evaluator.expectMsgType[EvaluationSet].stubs should have size 1
    f.submission.expectNoMessage(500.millis)

    tick(f)
    f.evaluator.expectNoMessage(1.second)
  }

  // ─── the block-assembly path ──────────────────────────────────────────────

  "RequestBlockTxs" should "answer empty immediately when the limit is zero" in {
    // A miner is waiting on this. Nothing may be asked of anyone else.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 0))
    f.probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
    f.submission.expectNoMessage(500.millis)
  }

  it should "answer empty immediately when nothing is queued" in {
    val f = fixture()
    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
  }

  it should "hand the build to RollupExecution with the miner as the reply address" in {
    // `tell(..., requester)` so the answer goes straight back to the builder rather than making a
    // second hop through this actor, which is on the block's critical path.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    val build = f.submission.expectMsgType[BuildBlockTxs]
    build.blockHeight shouldEqual 500
    build.stubs should have size 1
    f.submission.lastSender shouldEqual f.probe.ref
  }

  it should "pass a refresh through, so the engine rebuilds instead of answering with the prepared set" in {
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 5, refresh = true))
    val build = f.submission.expectMsgType[BuildBlockTxs]
    build.refresh shouldBe true
    build.limit shouldEqual 5
  }

  it should "offer more stubs than the limit, since most cannot be built at any given moment" in {
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))
    seed(f, fpStub("rollup-b", 1))
    seed(f, fpStub("rollup-c", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 1))
    val build = f.submission.expectMsgType[BuildBlockTxs]
    build.stubs should have size 3
    build.limit shouldEqual 1
  }

  it should "offer a rollup's fraud proof when its first stub belongs to the evaluator" in {
    // The same substitution the funded tick makes. Heads alone hid every fraud proof queued behind
    // an evaluation stub, and those are the highest-value work a block can carry.
    val f = fixture()
    seed(f, evalStub("rollup-a"))
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    val build = f.submission.expectMsgType[BuildBlockTxs]
    build.stubs.map(_.fpInfo.isDefined) shouldEqual Seq(true)
  }

  it should "ask the engine to report back what each build carries" in {
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.submission.expectMsgType[BuildBlockTxs].reportTo shouldEqual Some(f.processor)
  }

  it should "not consume the stubs it offers to a block" in {
    // Nothing is dispatched or removed there, so the funded copies still reach the mempool if no
    // block is found.
    val f = fixture()
    seed(f, fpStub("rollup-a", 1))

    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.submission.expectMsgType[BuildBlockTxs]

    tick(f)
    f.submission.expectMsgType[RollupBatch].stubs should have size 1
  }

  // ─── candidate first, funded later ────────────────────────────────────────
  //
  // Periods are chosen against block 500: a fraud proof opened at 400 has 260 blocks left, one
  // opened at 145 has 5, inside the ten-block margin that always sends at once.

  "A stub its candidate built" should "be left out of the funded batch while that block is mined" in {
    val f = fixture()
    val carried = fpStub("rollup-a", 1, period = 400L)
    val other = fpStub("rollup-b", 1, period = 400L)
    seed(f, carried, other)
    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.submission.expectMsgType[BuildBlockTxs]

    f.processor ! CandidateStubsBuilt(500, Seq(carried, other), Seq(carried))
    tick(f)
    f.submission.expectMsgType[RollupBatch].stubs.map(_.rollupBlockId) shouldEqual Seq("rollup-b")
  }

  it should "go out at once when its window is within ten blocks of closing" in {
    val f = fixture()
    val closing = fpStub("rollup-a", 1, period = 145L)
    seed(f, closing)
    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.submission.expectMsgType[BuildBlockTxs]

    f.processor ! CandidateStubsBuilt(500, Seq(closing), Seq(closing))
    tick(f)
    f.submission.expectMsgType[RollupBatch].stubs.map(_.rollupBlockId) shouldEqual Seq("rollup-a")
  }

  it should "not be offered to the next block's candidate" in {
    // Whether it landed is for the chain check to say, and the funded copy follows
    val f = fixture()
    val carried = fpStub("rollup-a", 1, period = 400L)
    seed(f, carried)
    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.submission.expectMsgType[BuildBlockTxs]
    f.processor ! CandidateStubsBuilt(500, Seq(carried), Seq(carried))

    f.probe.send(f.processor, RequestBlockTxs(501, 5))
    f.probe.expectMsgType[BlockTxsReady].bundles shouldBe empty
    f.submission.expectNoMessage(300.millis)
  }

  "A stub arriving while candidates are built" should "wait for a build to try it" in {
    val f = fixture()
    f.probe.send(f.processor, RequestBlockTxs(500, 5)) // nothing queued yet
    f.probe.expectMsgType[BlockTxsReady]
    val arriving = fpStub("rollup-a", 1, period = 400L)
    seed(f, arriving)

    tick(f)
    f.submission.expectNoMessage(500.millis)

    // Tried and not built: this block will not carry it, so the funded path takes it
    f.processor ! CandidateStubsBuilt(500, Seq(arriving), Seq.empty)
    tick(f)
    f.submission.expectMsgType[RollupBatch].stubs.map(_.rollupBlockId) shouldEqual Seq("rollup-a")
  }

  it should "go to the funded path once its block ends untried" in {
    val f = fixture()
    f.probe.send(f.processor, RequestBlockTxs(500, 5))
    f.probe.expectMsgType[BlockTxsReady]
    seed(f, fpStub("rollup-a", 1, period = 400L))

    f.processor ! RequestBlockTxs(501, 0)
    tick(f)
    f.submission.expectMsgType[RollupBatch].stubs.map(_.rollupBlockId) shouldEqual Seq("rollup-a")
  }

  "A chain check past the carried block" should "release what it still finds undone and drop what the block took" in {
    // Both carried for block 400. The fixture node reports a height far past it, where a holding
    // rollup opened at block 1 still needs its transform and one already in evaluation does not.
    val f = fixture()
    val undone = RollupTxStub("ab" * 32, Some(1L), HoldingTransform)
    val taken = RollupTxStub("cd" * 32, Some(1L), HoldingTransform)
    seed(f, undone, taken)
    f.probe.send(f.processor, RequestBlockTxs(400, 5))
    f.submission.expectMsgType[BuildBlockTxs]
    f.processor ! CandidateStubsBuilt(400, Seq(undone, taken), Seq(undone, taken))
    tick(f)
    f.submission.expectNoMessage(300.millis)

    val holding = support.SyncFixtures.emptyRollup(undone.rollupBlockId, "01" * 32, startHeight = 1)
    val evaluating = support.SyncFixtures.emptyRollup(taken.rollupBlockId, "02" * 32, startHeight = 1)
      .copy(state = lfsm.states.RollupInfoState.evaluation(401L, 1L, 0L))
    f.processor ! PublishedRollupMap(Map.empty)
    f.sync.expectMsg(state.messages.SyncMessages.GetSynced)
    f.sync.reply(state.messages.SyncMessages.FullSync(
      Seq(holding.blockId -> holding.metadata, evaluating.blockId -> evaluating.metadata), Map.empty))

    awaitAssert({
      tick(f)
      f.submission.expectMsgType[RollupBatch](500.millis).stubs shouldEqual Seq(undone)
    }, 15.seconds, 200.millis)
  }

  "A payout within its withholding window" should "be offered to consecutive candidates and broadcast only after the window" in {
    val (ctx, _, _) = FakeNodeContext()
    val sync = TestProbe()
    val submission = TestProbe()
    val evaluator = TestProbe()
    val probe = TestProbe()
    val cfg = Configuration.from(Map(
      "state.disableTransforms" -> true,
      "stratum.candidate.sources.rollups.payoutBroadcastAfterBlocks" -> 32,
      "stratum.candidate.sources.rollups.payoutBroadcastJitterBlocks" -> 1
    ))
    val processor = system.actorOf(Props(new RollupProcessor(
      cfg, ctx, new FakeCache, sync.ref, evaluator.ref, submission.ref)))

    val older = RollupTxStub("11" * 32, None, Payout, payoutHeight = Some(1000))
    val newer = RollupTxStub("22" * 32, None, Payout, payoutHeight = Some(1010))
    processor ! FraudBatch(Seq(newer, older))
    Thread.sleep(200)

    // Block 1005: both withheld from mempool, both offered to candidate oldest-first
    probe.send(processor, RequestBlockTxs(1005, 5))
    val firstOffer = submission.expectMsgType[BuildBlockTxs]
    firstOffer.stubs.map(_.rollupBlockId) shouldEqual Seq(older.rollupBlockId, newer.rollupBlockId)
    processor ! CandidateStubsBuilt(1005, firstOffer.stubs, firstOffer.stubs)

    processor ! ProcessTransactions
    submission.expectNoMessage(300.millis)

    // Block 1006: STILL offered to candidate (not locked out after one carried block!)
    probe.send(processor, RequestBlockTxs(1006, 5))
    val secondOffer = submission.expectMsgType[BuildBlockTxs]
    secondOffer.stubs.map(_.rollupBlockId) shouldEqual Seq(older.rollupBlockId, newer.rollupBlockId)

    // Block 1032: older (1000 + 32) becomes eligible for mempool broadcast; newer (1010 + 32 = 1042) stays withheld
    processor ! RequestBlockTxs(1032, 0)
    processor ! ProcessTransactions
    val batch = submission.expectMsgType[RollupBatch]
    batch.stubs.map(_.rollupBlockId) shouldEqual Seq(older.rollupBlockId)
  }
}
