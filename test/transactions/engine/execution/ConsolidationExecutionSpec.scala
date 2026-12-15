package transactions.engine.execution

import configs.WalletConfig
import node.NodeApi
import node.model._
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.when
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar

import scala.util.{Failure, Success}

class ConsolidationExecutionSpec extends AnyFlatSpec with Matchers with MockitoSugar {

  /** A busy engine answers late. The pass gives up after the configured wait, not a fixed one. */
  "A consolidation pass" should "stop waiting on an engine that does not answer after request-timeout-ms" in {
    val system = akka.actor.ActorSystem("consolidation-request-timeout")
    try {
      val silent = akka.testkit.TestProbe()(system)
      val limits = WalletConfig.Default.copy(
        consolidation = WalletConfig.Default.consolidation.copy(requestTimeoutMs = 300L))
      val (nodeContext, api, _) = support.FakeNodeContext(numAddresses = 1)
      val pass = new ConsolidationExecution(nodeContext, api, silent.ref, limits)(system.dispatcher)
      val started = System.nanoTime()
      a[java.util.concurrent.TimeoutException] should be thrownBy pass.execute(500, () => true)
      (System.nanoTime() - started) should be < 5000000000L
    } finally akka.testkit.TestKit.shutdownActorSystem(system)
  }

  private def entry(i: Int, height: Int, token: Boolean = false): WalletBox = {
    val b = NodeBox(f"$i%064x", "ab" * 32, 2000000L, 0, height, "wallet",
      if (token) Seq(NodeAsset("cd" * 32, 1)) else Seq.empty)
    WalletBox(b, "", Some(5), b.transactionId, 0, Some(height), None, None, false, true, Seq.empty)
  }
  private def serve(api: NodeApi, entries: Vector[WalletBox]): Unit =
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { invocation =>
      val p = invocation.getArgument[Paging](1)
      Success(entries.slice(p.offset, p.offset + p.limit))
    }

  "A pass of several transactions" should "report a rejection that follows an accepted send" in {
    // Sends report broadcast outcomes, never "eligible", so comparing against it always surfaced
    // the first transaction's outcome and hid any rejection behind it.
    ConsolidationExecution.passOutcome(Seq("accepted", "rejected")) shouldBe "rejected"
    ConsolidationExecution.passOutcome(Seq("accepted", "accepted")) shouldBe "accepted"
    ConsolidationExecution.passOutcome(Seq.empty) shouldBe ConsolidationExecution.OutcomeAwaitingReconciliation
  }

  "Consolidation selection" should "find the oldest boxes across unsorted pages and reduce only the excess" in {
    val api = mock[NodeApi]
    val entries = Vector.tabulate(5000)(i => entry(i + 1, 5000 - i))
    serve(api, entries)
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 10000, 4998)
    plan.status.total shouldBe 5000
    plan.boxes.map(_.creationHeight) shouldBe Vector(1, 2, 3)
    plan.status.blocksUntilRent shouldBe Some(org.ergoplatform.wallet.protocol.Constants.StoragePeriod.toLong + 1 - 10000)
  }
  it should "count an owned box without selecting it" in {
    val api = mock[NodeApi]
    // Box 1 carries a token, which is selectable now; box 2 is owned by something else.
    serve(api, Vector(entry(1, 1, token = true), entry(2, 2), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set(f"${2}%064x"), 100, 1)
    plan.boxes.map(_.creationHeight) shouldBe Vector(1, 3)
    plan.status.total shouldBe 3
    plan.status.oldestExcluded shouldBe Some(2)
  }
  it should "count an unconfirmed box but select only boxes already in a block" in {
    val api = mock[NodeApi]
    val pending = {
      val e = entry(1, 1)
      e.copy(confirmationsNum = None, inclusionHeight = None, onchain = false)
    }
    serve(api, Vector(pending, entry(2, 2), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 1)
    plan.boxes.map(_.creationHeight) shouldBe Vector(2, 3)
    plan.status.total shouldBe 3
    plan.status.eligible shouldBe 2
    plan.status.oldestExcluded shouldBe Some(1)
  }

  it should "neither count nor select a spent box or one under a tree it cannot sign" in {
    val api = mock[NodeApi]
    val spent = entry(1, 1).copy(spent = true)
    val foreign = entry(2, 2).copy(box = entry(2, 2).box.copy(ergoTree = "someone-else"))
    serve(api, Vector(spent, foreign, entry(3, 3), entry(4, 4), entry(5, 5)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 1)
    plan.status.total shouldBe 3
    plan.boxes.map(_.creationHeight) shouldBe Vector(3, 4, 5)
  }

  it should "discard a partial scan when a later page fails" in {
    val api = mock[NodeApi]
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenReturn(
      Success(Vector.tabulate(WalletConfig.Default.pageSize)(i => entry(i + 1, i))), Failure(new RuntimeException("unavailable")))
    intercept[RuntimeException](ConsolidationExecution.select(api, Set("wallet"), Set.empty, 1000, 1))
  }

  it should "merge both reward sources once and exclude locked and owned coinbases" in {
    val api = mock[NodeApi]
    val master = entry(1, 1).copy(box = entry(1, 1).box.copy(ergoTree = "master-reward"))
    val locked = entry(2, 280).copy(box = entry(2, 280).box.copy(ergoTree = "master-reward"))
    val derived = entry(3, 2).copy(box = entry(3, 2).box.copy(ergoTree = "derived-reward"))
    val owned = entry(4, 3).copy(box = entry(4, 3).box.copy(ergoTree = "derived-reward"))
    serve(api, Vector(master, locked, entry(5, 4)))
    val trees = Set("master-reward", "derived-reward")
    // The master reward remains usable when the node has no indexer.
    val unindexed = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 1000, 1, rewardTrees = trees)
    unindexed.boxes.map(_.boxId) shouldBe Vector(master.box.boxId, entry(5, 4).box.boxId)
    when(api.indexerEnabled).thenReturn(true)
    when(api.unspentBoxesByErgoTree(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer { inv =>
        val p = inv.getArgument[Paging](1)
        Success(Vector(master, locked, derived, owned).filter(_.box.ergoTree == inv.getArgument[String](0))
          .slice(p.offset, p.offset + p.limit).map(e => IndexedBox(e.box, "reward", e.box.creationHeight, 1L)))
      }
    val selected = ConsolidationExecution.select(api, Set("wallet"), Set(owned.box.boxId), 1000, 1,
      rewardTrees = trees)
    selected.status.total shouldBe 5
    selected.status.eligible shouldBe 3
    selected.boxes.map(_.boxId) shouldBe Vector(master.box.boxId, derived.box.boxId, entry(5, 4).box.boxId)
    ConsolidationExecution.select(api, Set("wallet"), Set.empty, 1001, 1, rewardTrees = trees)
      .boxes.map(_.boxId) should contain(locked.box.boxId)
  }

  // ─── the floor below which a pass is not worth its fee ─────────────────────

  /** Merging n boxes into one removes n - 1, so a pass that can only merge two buys one box. */
  "The minimum-inputs floor" should "report no work rather than paying a fee for one box" in {
    val api = mock[NodeApi]
    serve(api, Vector(entry(1, 1), entry(2, 2), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 2, minInputs = 3)
    plan.boxes shouldBe empty
    plan.status.outcome shouldBe ConsolidationExecution.OutcomeNoWork
    withClue("the totals are still observed, so the refusal is informed rather than blind: ") {
      plan.status.total shouldBe 3
      plan.status.eligible shouldBe 3
    }
  }

  it should "admit the same wallet once the floor is met" in {
    val api = mock[NodeApi]
    serve(api, Vector(entry(1, 1), entry(2, 2), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 2, minInputs = 2)
    plan.boxes.map(_.creationHeight) shouldBe Vector(1, 2)
    plan.status.outcome shouldBe ConsolidationExecution.OutcomeEligible
  }

  it should "refuse a floor that cannot remove a box at all" in {
    val api = mock[NodeApi]
    serve(api, Vector(entry(1, 1)))
    intercept[IllegalArgumentException](
      ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 1, minInputs = 1))
  }

  /**
   * The walk is paged from configuration, so a large wallet costs fewer node reads.
   *
   * A short page ends the walk, so 250 boxes at a page of 300 is one read where the default page of
   * 100 would be three. That ratio is the whole point on a wallet of thousands.
   */
  "The scan" should "page at the configured size" in {
    val api = mock[NodeApi]
    val wallet = Vector.tabulate(250)(i => entry(i + 1, i + 1))

    serve(api, wallet)
    val wide = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 1000, 249,
      minInputs = 2, limits = configs.WalletConfig.Default.copy(pageSize = 300))
    wide.status.total shouldBe 250
    org.mockito.Mockito.verify(api, org.mockito.Mockito.times(1))
      .walletUnspentBoxes(any[ConfirmationRange], any[Paging])

    val narrow = mock[NodeApi]
    serve(narrow, wallet)
    ConsolidationExecution.select(narrow, Set("wallet"), Set.empty, 1000, 249,
      minInputs = 2, limits = configs.WalletConfig.Default.copy(pageSize = 100))
    org.mockito.Mockito.verify(narrow, org.mockito.Mockito.times(3))
      .walletUnspentBoxes(any[ConfirmationRange], any[Paging])
  }

  // ─── token boxes ──────────────────────────────────────────────────────────

  /**
   * Emission pays LIT in amounts that leave dust behind, so token boxes are most of what a
   * fragmented wallet accumulates. Excluding them would leave the bulk of the problem untouched.
   */
  "Token boxes" should "be eligible rather than excluded" in {
    val api = mock[NodeApi]
    serve(api, Vector(entry(1, 1, token = true), entry(2, 2, token = true), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 1)
    plan.status.eligible shouldBe 3
    plan.boxes.map(_.creationHeight) shouldBe Vector(1, 2, 3)
  }

  /**
   * Registers do not exclude a box either.
   *
   * The consolidated output carries value and tokens only, so a register on a spent box is dropped.
   * That is the intent: registers on a box at this miner's own key are data someone attached, not
   * protocol state, and leaving those boxes behind would strand part of a fragmented wallet.
   */
  it should "be eligible even when carrying registers" in {
    val api = mock[NodeApi]
    val withRegister = {
      val e = entry(1, 1)
      e.copy(box = e.box.copy(additionalRegisters = NodeRegisters(Map("R4" -> "0400"))))
    }
    serve(api, Vector(withRegister, entry(2, 2), entry(3, 3)))
    val plan = ConsolidationExecution.select(api, Set("wallet"), Set.empty, 100, 1)
    plan.status.eligible shouldBe 3
    plan.boxes.map(_.creationHeight) shouldBe Vector(1, 2, 3)
  }

  // ─── laying tokens out across outputs ─────────────────────────────────────

  private val fee = 1000000L
  private val min = work.lithos.mutations.UTXO.MIN_CHANGE

  /** An input holding `n` distinct tokens, each of amount 1. */
  private def held(value: Long, tokenIds: Seq[String]): work.lithos.mutations.InputUTXO =
    support.OfflineContext.withCtx { ctx =>
      work.lithos.mutations.UTXO(work.lithos.mutations.Contract.SIGMA_TRUE, value,
        tokenIds.map(id => work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(id), 1L)))
        .toInput(ctx, org.ergoplatform.sdk.ErgoId.create("ab" * 32), 0.toShort)
    }

  private def id(i: Int): String = f"$i%064x"

  "The output plan" should "put a token-free batch into one output" in {
    val plan = ConsolidationExecution.outputPlan(Seq(held(min * 4, Seq.empty)), fee, 0L)
    plan.size shouldBe 1
    plan.head._1 shouldBe empty
    plan.head._2 shouldBe (min * 4 - fee)
  }

  it should "sum a token id held across several inputs" in {
    val inputs = Seq(held(min * 3, Seq(id(1))), held(min * 3, Seq(id(1))))
    val plan = ConsolidationExecution.outputPlan(inputs, fee, 0L)
    plan.size shouldBe 1
    plan.head._1.map(t => t.id.toString -> t.amount) shouldBe Seq(id(1) -> 2L)
  }

  it should "keep 50 distinct ids on one output" in {
    val plan = ConsolidationExecution.outputPlan(
      Seq(held(min * 10, (1 to 50).map(id))), fee, 0L)
    plan.size shouldBe 1
    plan.head._1.size shouldBe 50
  }

  /** One past the ceiling is the case that has to split rather than overfill a box. */
  it should "split 51 distinct ids across two outputs" in {
    val plan = ConsolidationExecution.outputPlan(
      Seq(held(min * 10, (1 to 51).map(id))), fee, 0L)
    plan.size shouldBe 2
    plan.map(_._1.size) shouldBe Seq(50, 1)
    withClue("the first output takes the remainder so the rest sit at the minimum: ") {
      plan(1)._2 shouldBe min
      plan.map(_._2).sum shouldBe (min * 10 - fee)
    }
  }

  it should "give every token exactly one output and lose none" in {
    val ids = (1 to 130).map(id)
    val plan = ConsolidationExecution.outputPlan(Seq(held(min * 20, ids)), fee, 0L)
    plan.size shouldBe 3
    plan.flatMap(_._1).map(_.id.toString) should contain theSameElementsAs ids
    plan.flatMap(_._1).map(_.id.toString).distinct.size shouldBe 130
  }

  /**
   * Cancelled rather than trimmed. Dropping a group to fit would leave those tokens unaccounted for
   * and the transaction would not balance, so the batch waits for a pass that can fund it.
   */
  it should "refuse a batch that cannot fund one minimum output per group" in {
    val thin = Seq(held(fee + min, (1 to 51).map(id)))
    intercept[IllegalArgumentException](ConsolidationExecution.outputPlan(thin, fee, 0L))
  }

  /** Re-emission tokens are burned by the build, so they never reach an output. */
  it should "leave re-emission tokens out and set their obligation aside" in {
    val reemission = work.lithos.mutations.MainnetEip27Constants.TokenId
    val inputs = Seq(held(min * 10, Seq(reemission, id(1))))
    val plan = ConsolidationExecution.outputPlan(inputs, fee, obligation = min)
    plan.flatMap(_._1).map(_.id.toString) shouldBe Seq(id(1))
    withClue("the obligation is paid to the proxy, so it is not the plan's to spend: ") {
      plan.map(_._2).sum shouldBe (min * 10 - fee - min)
    }
  }

  private val chosen = Seq("aa" * 32, "bb" * 32)

  "The recheck after a scan" should "ignore mempool traffic that does not touch the selection" in {
    val unrelated = Set("cc" * 32, "dd" * 32, "ee" * 32)
    ConsolidationExecution.unspendable(chosen, chosen.toSet, unrelated) shouldBe None
  }

  it should "refuse when a chosen box no longer exists" in {
    ConsolidationExecution.unspendable(chosen, Set(chosen.head), Set.empty)
      .getOrElse(fail("expected a refusal")) should include("spent")
  }

  it should "refuse when a chosen box is claimed by an unconfirmed transaction" in {
    // The node's with-pool read still returns it, so this case is invisible without the spend index.
    ConsolidationExecution.unspendable(chosen, chosen.toSet, Set(chosen.last))
      .getOrElse(fail("expected a refusal")) should include("claimed")
  }

  it should "have nothing to check when the scan chose nothing" in {
    ConsolidationExecution.unspendable(Seq.empty, Set.empty, Set("aa" * 32)) shouldBe None
  }
}

class ConsolidationRequestSpec extends akka.testkit.TestKit(akka.actor.ActorSystem("consolidation-request-spec"))
  with org.scalatest.flatspec.AnyFlatSpecLike with Matchers with MockitoSugar with org.scalatest.BeforeAndAfterAll
  with org.scalatest.LoneElement {
  import akka.actor.{Actor, Props}
  import node.MutationConversions._
  import org.ergoplatform.appkit.Parameters
  import org.ergoplatform.sdk.ErgoId
  import state.synchronization.CompleteMempool
  import transactions.engine.wallet.EngineWalletMessages._
  import work.lithos.mutations.{Token, UTXO}

  import java.util.concurrent.atomic.AtomicReference

  override def afterAll(): Unit = akka.testkit.TestKit.shutdownActorSystem(system)

  private val Erg = Parameters.OneErg
  private val anchor = "cc" * 32
  private val tokenId = "5e" * 32

  /** Stands in for the engine: its holds, the inputs it owns, the mempool's spends, and every reservation granted. */
  private class Engine(holds: Vector[EngineHold], owned: Set[String], spent: Set[String]) extends Actor {
    override def receive: Receive = {
      case GetEngineHolds => sender() ! EngineHolds(holds)
      case GetOwnedInputIds => sender() ! owned
      case CompleteMempool.Refresh =>
        sender() ! CompleteMempool.Observation(1L,
          Some(CompleteMempool.Snapshot(anchor, Set.empty, spent, System.nanoTime())), None)
      case ReserveKnownInputs(inputs, id, _) => sender() ! WalletInputs(inputs, id)
      case _: PinEngineInputs => sender() ! true
      case _ => ()
    }
  }

  private case class Wallet(pass: ConsolidationExecution, byValue: Map[Long, NodeBox],
                            sent: AtomicReference[Vector[NodeTransaction]])

  /**
   * Boxes of 1, 2, 3 and 4 ERG at the wallet's first address, the 3 ERG box holding a token. The engine owns
   * the 1 ERG box and the mempool spends the 4 ERG one, so only the 2 and 3 ERG boxes can be merged.
   */
  private def wallet(holds: Vector[EngineHold] = Vector.empty): Wallet = {
    val api = mock[NodeApi]
    val (ctx, _, w) = support.FakeNodeContext(api, numAddresses = 1)
    val boxes = ctx.getClient.execute { c =>
      Seq(1L, 2L, 3L, 4L).map { n =>
        val tokens = if (n == 3L) Seq(Token(ErgoId.create(tokenId), 7L)) else Seq.empty
        support.LDNodeFixtures.nodeBox(c, UTXO(w.contract, n * Erg, tokens), n.toInt, f"$n%064x")
      }
    }
    val byValue = boxes.map(b => b.value / Erg -> b).toMap
    val entries = boxes.map(b => WalletBox(b, "", Some(5), b.transactionId, b.index, Some(b.creationHeight), None,
      None, spent = false, onchain = true, Seq.empty)).toVector
    when(api.indexerEnabled).thenReturn(false)
    when(api.walletUnspentBoxes(any[ConfirmationRange], any[Paging])).thenAnswer { inv =>
      val p = inv.getArgument[Paging](1)
      Success(entries.slice(p.offset, p.offset + p.limit))
    }
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(100000).copy(bestFullHeaderId = Some(anchor))))
    when(api.boxesWithPoolByIds(any[Seq[String]])).thenAnswer { inv =>
      Success(boxes.filter(b => inv.getArgument[Seq[String]](0).contains(b.boxId)))
    }
    val sent = new AtomicReference(Vector.empty[NodeTransaction])
    when(api.sendTransaction(anyString())).thenAnswer { inv =>
      val tx = node.rest.NodeCodecs.transaction(
        new com.google.gson.JsonParser().parse(inv.getArgument[String](0)).getAsJsonObject)
      sent.set(sent.get :+ tx)
      Success(tx.id)
    }
    val engine = system.actorOf(Props(new Engine(holds, Set(byValue(1L).boxId), Set(byValue(4L).boxId))))
    Wallet(new ConsolidationExecution(ctx, api, engine)(system.dispatcher), byValue, sent)
  }

  "A requested consolidation's check" should "merge only boxes nothing else holds, carry their tokens and count the wallet after" in {
    val w = wallet()
    val preview = w.pass.preview(1)
    preview.status.outcome shouldBe ConsolidationExecution.OutcomeEligible
    preview.status.total shouldBe 4
    preview.status.eligible shouldBe 2
    preview.inputs shouldBe 2
    preview.nanoErgs shouldBe 5 * Erg
    preview.tokens.map(t => t.id.toString -> t.amount) shouldBe Seq(tokenId -> 7L)
    preview.outputs shouldBe 1
    preview.fee shouldBe transactions.engine.wallet.EngineWalletState.MaintenanceFee
    preview.burn shouldBe 0L
    preview.after shouldBe 3
    w.sent.get shouldBe empty
  }

  it should "find nothing to do at or under the target" in {
    val preview = wallet().pass.preview(4)
    preview.status.outcome shouldBe ConsolidationExecution.OutcomeNoWork
    preview.inputs shouldBe 0
    preview.after shouldBe 4
  }

  it should "wait out an earlier consolidation that is not confirmed" in {
    val hold = EngineHold("consolidation", "r", "ab" * 32, Set.empty, Set.empty)
    val preview = wallet(Vector(hold)).pass.preview(1)
    preview.status.outcome shouldBe ConsolidationExecution.OutcomeAwaitingReconciliation
    preview.inputs shouldBe 0
  }

  "A requested consolidation" should "send the transaction its check describes, every token and the rest of the ERG to the wallet" in {
    val w = wallet()
    val requested = w.pass.request(1, () => true)
    requested.outcome shouldBe transactions.engine.EngineBroadcast.Accepted
    val tx = w.sent.get.loneElement
    requested.txId shouldBe Some(tx.id)
    tx.inputs.map(_.boxId).toSet shouldBe Set(w.byValue(2L).boxId, w.byValue(3L).boxId)
    val change = tx.outputs.filter(_.ergoTree == w.byValue(2L).ergoTree)
    change.map(_.value).sum shouldBe 5 * Erg - transactions.engine.wallet.EngineWalletState.MaintenanceFee
    change.flatMap(_.assets) shouldBe Seq(NodeAsset(tokenId, 7L))
    requested.preview.inputs shouldBe 2
  }

  it should "send nothing when there is nothing to merge" in {
    val w = wallet()
    val requested = w.pass.request(4, () => true)
    requested.txId shouldBe None
    requested.outcome shouldBe ConsolidationExecution.OutcomeNoWork
    w.sent.get shouldBe empty
  }
}
