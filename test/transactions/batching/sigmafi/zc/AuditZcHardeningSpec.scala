package transactions.batching.sigmafi.zc

import api.LithosApiErrors.LithosBadRequest
import api.zc.{ZcDrafts, ZcFilters, ZcReads}
import configs.ZcConfig
import node.model.{NodeAsset, NodeBox}
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import play.api.libs.json.Json
import sigmafi.zc.{ZcKind, ZcMarket}
import support.LDNodeFixtures
import transactions.batching.tracking.ScriptedChain

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

/**
 * Regression tests for Follow-Up Audit 2 fixes in ZC:
 * T5 (ZcTracker refusing truncated rescan over complete book), T6 (poisoned LendOffer holding extra tokens),
 * T8.2 (ZcRules.windowMaturity cap & ZcMatcher.batch deadline), O10 (orderbook band, lot item cap, shareRequestBox overflow).
 */
class AuditZcHardeningSpec extends AnyFlatSpec with Matchers with Eventually {

  import ZcFixtures._
  import ZcMarketFixtures._

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(20, Millis))

  "ZcBoxes.offer" should "reject ERG offers carrying any token and SigUSD offers carrying extra tokens (T6)" in {
    val cleanErg = ergOffer(id(20))
    ZcBoxes.read(cleanErg) shouldBe defined

    val poisonedErg = cleanErg.copy(assets = Seq(NodeAsset(id(99), 1L)))
    ZcBoxes.read(poisonedErg) shouldBe None

    val cleanSig = cleanErg.copy(
      boxId = id(21),
      ergoTree = tree(ZcKind.LendOffer, ZcMarket.SigUsd),
      value = ZcBoxes.MinBox + 5000000L,
      assets = Seq(NodeAsset(sigmafi.zc.ZcContracts.SigUsdId, 100000L)))
    ZcBoxes.read(cleanSig) shouldBe defined

    val poisonedSig = cleanSig.copy(assets = cleanSig.assets :+ NodeAsset(id(99), 1L))
    ZcBoxes.read(poisonedSig) shouldBe None
  }

  "ZcMatcher.batch" should "respect an already-overdue deadline without running full matching rounds (T8.2)" in {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans(Seq(ergOffer(id(20)), oracleOrder(id(1)), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val book = ZcMarketBook.of(t.view.get)
    val matcher = new ZcMatcher(book, _ => None)
    val overdue = Deadline.now - 1.second
    val run = matcher.batch(ZcMarket.Erg, deadline = Some(overdue))
    run.taken shouldBe empty
    run.takenBy shouldBe empty
    run.rounds shouldBe 0
  }

  "ZcReads.orderbook" should "reject negative band and clamp band overflow safely (O10.1)" in {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans(Seq(ergOffer(id(20)), oracleOrder(id(1)), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)
    val reads = new ZcReads(t, r, () => c.api, () => Set.empty, () => (0L, Seq.empty), warmer = None)
    val f = ZcFilters(15000L, "all", matchable = true, grid = false)
    a[LithosBadRequest] should be thrownBy reads.orderbook("ERG", f, None, Some(10000L), Some(-1L))
    // Near Long.MaxValue band must not wrap negative
    val res = reads.orderbook("ERG", f, None, Some(10000L), Some(Long.MaxValue - 100L))
    (res \ "range" \ "from").as[Long] shouldBe 1L
    (res \ "range" \ "to").as[Long] shouldBe Long.MaxValue
  }

  "ZcDrafts.lotOf" should "cap distinct item count at ZcSizing.MaxCollateralTokens (O10.2)" in {
    val tooMany = (1 to (ZcSizing.MaxCollateralTokens + 1)).map(i =>
      Json.obj("tokenId" -> id(500 + i), "amount" -> "1"))
    val body = Json.obj("market" -> "ERG", "items" -> tooMany, "opening" -> "2000000000", "floor" -> "1000000000",
      "end" -> (H + 1000L))
    a[LithosBadRequest] should be thrownBy ZcDrafts.lotOf(body, H.toLong)
  }

  "ZcUserTransactions.shareRequestBox" should "throw ArithmeticException on fee overflow (O10.4)" in {
    an[ArithmeticException] should be thrownBy ZcUserTransactions.shareRequestBox(
      id(1), ZcMarket.Erg, Seq(1000L, Long.MaxValue, 5000000L), auction = false, Seq("n", "d", "0"), "aa" * 32)
  }

  "ZcResolver" should "resolve all named scripts from a multi-output pending tx in one fetch and cap Var(64) decoding" in {
    val packSize = (1 to ZcBatchTransactions.PackLimit).map(i => party(400 + i))
    ZcBoxes.disclosedTrees(bytesList(packSize: _*).toHex).size shouldBe ZcBatchTransactions.PackLimit
    val many = (1 to (ZcResolver.MaxDisclosedPerVar + 10)).map(i => party(500 + i))
    ZcBoxes.disclosedTrees(bytesList(many: _*).toHex).size shouldBe ZcResolver.MaxDisclosedPerVar

    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans()
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)

    val txId = "ab" * 32
    val offerBox = offer(id(601), owner = 11)
    val bondBox = bond(id(602), id(600), borrower = 12)
    val pendingTx = nodeTx(txId, Seq(id(600)), Seq(offerBox, bondBox), disclose = Seq(party(11), party(12)))
    org.mockito.Mockito.when(c.api.unconfirmedTransactionById(txId)).thenReturn(scala.util.Success(Some(pendingTx)))

    val offerRec = ZcBoxes.read(pendingTx.outputs(0)).get
    val bondRec = ZcBoxes.read(pendingTx.outputs(1)).get
    val budget = new ZcBudget(4)

    r.script(offerRec, pending = true, budget) shouldBe Some(party(11))
    r.script(bondRec, pending = true, budget) shouldBe Some(party(12))
    r.reads.get() shouldBe 1L
  }

  it should "cache unsettled origins pinned to the canonical block and invalidate them on a shallow reorg" in {
    val c = new ScriptedChain
    c.extend(H - 40, H - 1)
    c.indexed = H - 1
    c.scans()
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.map(_.book.height) shouldBe Some(H - 1))
    // Extend canonical block H so book.base == H - 1 and a fork at H rolls back cleanly
    c.extend(H, H)
    c.block(H)
    val h0 = c.header(H)
    t.offer(state.messages.BlockInfo(h0.id, H, Seq.empty, h0.parentId))
    eventually(t.view.map(_.book.height) shouldBe Some(H))
    val r = new ZcResolver(() => c.api, t)

    val mintBox = order(id(701), borrower = 15)
    val spentMint = LDNodeFixtures.indexed(mintBox, H - 5).copy(
      spentTransactionId = Some("cd" * 32), spendingHeight = Some(H - 2))
    org.mockito.Mockito.when(c.api.indexedBoxById(id(701))).thenReturn(scala.util.Success(Some(spentMint)))

    // First lookup hits the node once and populates unsettledOrigins pinned to (H, headerId(H))
    val orig = r.origin(id(701), new ZcBudget(2))
    orig.map(_.txId) shouldBe Some("cd" * 32)
    r.reads.get() shouldBe 1L
    r.knownOrigin(id(701)) shouldBe orig

    // Extending the canonical chain beyond 20 blocks (past old MaxHistory=16, below Settled=30) preserves the unsettled
    // origin without re-reading from the node.
    for (hh <- (H + 1) to (H + 20)) {
      c.extend(hh, hh)
      c.block(hh)
      val hdr = c.header(hh)
      t.offer(state.messages.BlockInfo(hdr.id, hh, Seq.empty, hdr.parentId))
      eventually(t.view.map(_.book.height) shouldBe Some(hh))
    }
    r.knownOrigin(id(701)) shouldBe orig
    r.reads.get() shouldBe 1L

    // Reorging H onto a competing branch invalidates the pinned unsettled origin
    c.extend(H, H, branch = 1)
    c.block(H)
    val alt0 = c.header(H)
    t.offer(state.messages.BlockInfo(alt0.id, H, Seq.empty, alt0.parentId))
    eventually(t.view.map(_.book.headerId) shouldBe Some(alt0.id))
    r.knownOrigin(id(701)) shouldBe None

    // A concurrent reorg occurring DURING indexedBoxById must NOT cache the old-branch origin under the replacement tip
    val staleMint = LDNodeFixtures.indexed(order(id(702), borrower = 16), H - 5).copy(
      spentTransactionId = Some("ef" * 32), spendingHeight = Some(H - 1))
    org.mockito.Mockito.when(c.api.indexedBoxById(id(702))).thenAnswer { _ =>
      c.extend(H, H, branch = 2)
      c.block(H)
      val alt2 = c.header(H)
      t.offer(state.messages.BlockInfo(alt2.id, H, Seq.empty, alt2.parentId))
      eventually(t.view.map(_.book.headerId) shouldBe Some(alt2.id))
      scala.util.Success(Some(staleMint))
    }
    r.origin(id(702), new ZcBudget(2)).map(_.txId) shouldBe Some("ef" * 32)
    r.knownOrigin(id(702)) shouldBe None
  }
}
