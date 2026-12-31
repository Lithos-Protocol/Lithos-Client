package transactions.batching.sigmafi.zc

import akka.actor.{ActorSystem, Props}
import akka.testkit.{TestActorRef, TestKit, TestProbe}
import configs.{ArbConfig, BatchingConfig, SigmaFiBatchingConfig, ZcConfig}
import mutations.NodeWallet
import node.model.{NodeBox, NodeInput, NodeSpendingProof, NodeTransaction}
import org.ergoplatform.appkit.Parameters
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{doReturn, when}
import org.scalatest.{BeforeAndAfterAll, LoneElement}
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcMarket}
import state.synchronization.CompleteMempool
import state.synchronization.CompleteMempool.MempoolTx
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.arb._
import transactions.batching.ergodex.ErgoDexPool
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.tracking.{ScriptedChain, TrackerFixtures}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, PrepareBlockTxs, RequestArbTxs}
import transactions.candidate.CandidateBundle
import transactions.engine.EngineBroadcast
import work.lithos.mutations.{Contract, InputUTXO, UTXO}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Success, Try}

/**
 * ERG sold to a SigUSD series against a swap of the SigUSD it pays, in one transaction signed against the pinned series
 * contracts and the ErgoDEX pool contract: what it prices, where it stops, and how blocks and broadcasts carry it.
 */
class ZcSeriesRefillSpec extends TestKit(ActorSystem("zc-refill-spec", ArbStageSpec.config)) with AnyFlatSpecLike with Matchers
  with LoneElement with BeforeAndAfterAll {

  import ArbFixtures.{nativePool, id => arbId}
  import ZcFixtures.Erg

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val H = 1900000
  private val SigUsd = ZcContracts.SigUsdId
  private val MinBox = ZcBoxes.MinBox
  /** nanoERG a dollar, as [[ZcSeriesWorld]] prices it. */
  private val Rate = 500000000L

  /** A SigUSD series that keeps 1 ERG and pays 2% over the oracle for it, unless `more` changes that. */
  private def world(more: Vector[Long] => Vector[Long] = identity)(f: ZcSeriesWorld => Unit): Unit =
    client.execute(ctx => f(new ZcSeriesWorld(ctx, wallet, ZcMarket.of(Some(SigUsd)).get, H, t => more(t.updated(25, Erg)))))

  private def record(b: NodeBox): ZcSeriesPool = ZcBoxes.read(b).get.asInstanceOf[ZcSeriesPool]
  private def oracle(b: NodeBox): ZcOracle = ZcBoxes.oracle(b).get
  /** The series holding `held` nanoERG for its loans and `cash` cents. */
  private def series(w: ZcSeriesWorld, held: Long = Erg / 5, cash: Long = 200000L, at: Int = H - 100): NodeBox =
    w.pool(Seq.empty, cash = cash, nano = held + MinBox, at = at)
  /** An ERG/SigUSD pool of `erg` nanoERG at `rate` nanoERG a dollar. */
  private def venue(w: ZcSeriesWorld, erg: Long = 100000 * Erg, rate: Long = Rate, n: Int = 1): ArbPoolEntry = {
    val box = nativePool(w.ctx, arbId(n), SigUsd, erg, (BigInt(erg) * 100 / rate).toLong)
    ArbPoolEntry(ErgoDexArbPool(ErgoDexPool.parse(box).get), box)
  }
  private def best(p: NodeBox, o: NodeBox, v: ArbPoolEntry, h: Long = H, least: Long = MinBox): Option[ZcRefill] =
    ZcSeriesRefill.best(record(p), oracle(o), Seq(v.pool), h, h, least)
  private def input(w: ZcSeriesWorld, b: NodeBox): InputUTXO = SigmaFiBoxes.input(b, w.ctx).get
  private def signed(w: ZcSeriesWorld, r: ZcRefill, v: ArbPoolEntry, o: NodeBox, h: Int = H, fee: Long = 0L): ZcBatchTx =
    ZcBatchTransactions.signSeries(w.ctx, wallet, ZcSeriesTransactions.refill(r, input(w, r.pool.box), input(w, v.box), input(w, o)),
      wallet.contract, fee, h, ZcBatchTransactions.KindSeriesRefill)
  private def output(tx: ZcBatchTx, i: Int): NodeBox = ZcBatchTransactions.nodeBoxOf(tx.signed.getOutputsToSpend.get(i), tx.txId, i)
  private def counted(tx: ZcBatchTx, boxes: NodeBox*): Seq[(Long, Boolean)] =
    _root_.stats.ZcCounted(tx, boxes.map(b => b.boxId -> b).toMap.get, wallet.contract.ergoTreeHex)

  // ─── one refill ────────────────────────────────────────────────────────────

  "A refill" should "bring a series to its target from its own SigUSD, with no box of this wallet's" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    val r = best(p, o, v).get
    r.added should (be <= 800000000L and be > 797000000L)
    // 2% over the oracle, less the pool's 0.3% fee
    r.gain.toDouble / r.added should (be > 0.016 and be < 0.0175)
    val tx = signed(w, r, v, o)
    tx.spentIds shouldBe Set(p.boxId, v.box.boxId)
    tx.signed.getOutputsToSpend.size shouldBe 3
    val next = record(output(tx, 1))
    next.ergHeld shouldBe Erg / 5 + r.added
    next.cash shouldBe 200000L - r.paid
    (next.state, next.held, next.terms) shouldBe ((record(p).state, record(p).held, record(p).terms))
    tx.feeBox.get.value shouldBe r.gain
    counted(tx, p, v.box) shouldBe Seq(r.gain -> true)
  }

  it should "pay its miner fee from the swap when broadcast" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    val r = best(p, o, v).get
    val tx = signed(w, r, v, o, fee = Parameters.MinFee)
    tx.spentIds shouldBe Set(p.boxId, v.box.boxId)
    tx.feeBox.get.value shouldBe r.gain - Parameters.MinFee
    counted(tx, p, v.box) shouldBe Seq(r.gain -> true)
  }

  it should "gain as much as any size could, stopping short where the pool is thin" in world(_.updated(25, 20 * Erg)) { w =>
    val (p, o, thin) = (series(w), w.oracle(H - 3), venue(w, erg = 200 * Erg))
    val r = best(p, o, thin).get
    r.added should be < 3 * Erg
    val premium = record(p).terms.refillPremiumBps
    val most = (1L to 5000L).map { paid =>
      val added = BigInt(ZcSeriesRefill.MinAdded).max(ZcPricing.ceilDiv(BigInt(paid) * Rate * 10000, BigInt(100) * (10000L + premium)))
      BigInt(thin.pool.quote(paid, xIn = false)) - added
    }.max
    BigInt(r.gain) shouldBe most
    signed(w, r, thin, o).feeBox.get.value shouldBe r.gain
  }

  it should "leave a series alone while SigUSD sells for less than it costs, or the gain is under the least asked" in world() { w =>
    val (p, o) = (series(w), w.oracle(H - 3))
    // The series pays 2% over the oracle and the swap costs 0.3%
    best(p, o, venue(w, rate = Rate * 984 / 1000), least = 1L) shouldBe defined
    best(p, o, venue(w, rate = Rate * 983 / 1000), least = 1L) shouldBe None
    val gain = best(p, o, venue(w)).get.gain
    best(p, o, venue(w), least = gain) shouldBe defined
    best(p, o, venue(w), least = gain + 1L) shouldBe None
  }

  it should "take the pool that pays most, and never one that trades another token or pays no ERG" in world() { w =>
    val (p, o) = (series(w), w.oracle(H - 3))
    val (poor, rich) = (venue(w, n = 1), venue(w, rate = Rate * 101 / 100, n = 2))
    ZcSeriesRefill.best(record(p), oracle(o), Seq(poor.pool, rich.pool), H, H, MinBox).get.swap.pool.nft shouldBe rich.nft
    val other = nativePool(w.ctx, arbId(3), "aa" * 32, 100000 * Erg, 1000L)
    ZcSeriesRefill.best(record(p), oracle(o), Seq(ErgoDexArbPool(ErgoDexPool.parse(other).get)), H, H, MinBox) shouldBe None
  }

  /** `r`, as if the client's own checks had let it through. */
  private def forced(p: NodeBox, v: ArbPoolEntry, added: Long, paid: Long): ZcRefill =
    ZcRefill(record(p), added, paid, v.pool.swap(paid, xIn = false).get)

  it should "stop where the contract does: at the target, by the oracle's age, before maturity and at 0.01 ERG" in world() { w =>
    val v = venue(w)
    val maturity = w.maturity
    def refused(r: ZcRefill, o: NodeBox, h: Int = H) = Try(signed(w, r, v, o, h)).isFailure

    // A gap of exactly the least refill, and one nanoERG under it. It gains under a box minimum, so only the signing shows it.
    val o = w.oracle(H - 3)
    val (edge, under) = (series(w, held = Erg - ZcSeriesRefill.MinAdded), series(w, held = Erg - ZcSeriesRefill.MinAdded + 1L))
    ZcSeriesRefill.refusal(record(edge), oracle(o), H, H) shouldBe None
    ZcSeriesRefill.refusal(record(under), oracle(o), H, H) shouldBe defined
    val full = series(w)
    val whole = best(full, o, v).get
    refused(whole.copy(added = 800000001L), o) shouldBe true
    refused(forced(full, v, 800000000L, whole.paid + 1L), o) shouldBe true
    refused(forced(full, v, ZcSeriesRefill.MinAdded - 1L, 1L), o) shouldBe true

    // The oracle's 30 blocks
    val (old, older) = (w.oracle(H - 30), w.oracle(H - 31))
    signed(w, best(full, old, v).get, v, old)
    best(full, older, v) shouldBe None
    refused(whole, older) shouldBe true

    // The shortest loan, 400 blocks, no longer fits before maturity
    val minBlocks = record(full).terms.minBlocks.toInt
    val (open, shut) = (maturity - minBlocks - 1, maturity - minBlocks)
    val fresh = w.oracle(open - 3)
    signed(w, best(full, fresh, v, open).get, v, fresh, open)
    best(full, fresh, v, shut) shouldBe None
    refused(whole, fresh, shut) shouldBe true
  }

  it should "leave the last cent, which keeps the pool's token slot" in world() { w =>
    val (p, o, v) = (series(w, cash = 100L), w.oracle(H - 3), venue(w))
    val r = best(p, o, v).get
    r.paid shouldBe 99L
    record(output(signed(w, r, v, o), 1)).cash shouldBe 1L
    best(series(w, cash = 0L), o, v) shouldBe None
  }

  it should "never be made for an ERG series" in client.execute { ctx =>
    val w = new ZcSeriesWorld(ctx, wallet, ZcMarket.Erg, H)
    best(w.pool(Seq.empty), w.oracle(H - 3), venue(w)) shouldBe None
  }

  // ─── own blocks ────────────────────────────────────────────────────────────

  /** A resolver that has read the series' mint, unless `proven` is off. Its tracker follows a chain, or nothing is kept. */
  private def resolving(w: ZcSeriesWorld, proven: Boolean): ZcResolver = {
    val chain = new ScriptedChain
    chain.extend(H - 200, H - 1)
    chain.indexed = H - 1
    doReturn(Success(Some(w.spent(w.minting))), Nil: _*).when(chain.api).indexedBoxById(anyString())
    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    tracker.poke()
    // The view, which follows the book: a mint proven before it is there is not kept
    awaitAssert(tracker.view.map(_.book.height) shouldBe Some(H - 1), 10.seconds, 20.millis)
    val resolver = new ZcResolver(() => chain.api, tracker)
    if (proven) resolver.origin(w.units, new ZcBudget(5)) shouldBe defined
    resolver
  }

  private def cycles(w: ZcSeriesWorld, o: NodeBox, p: NodeBox, venues: Seq[ArbPoolEntry], basis: ArbBasis = ArbBasis.Empty,
                     held: Option[Set[String]] = Some(Set.empty), pending: ArbPending = ArbPending.Empty, slots: Int = 10,
                     proven: Boolean = true, refused: String => Unit = _ => ()): Vector[CandidateBundle] = {
    val index = ArbDiscovery.index(H - 1, venues).copy(parsed = venues.map(v => v.nft -> v).toMap)
    val zc = ArbCycles.ZcArbContext(w.book(H - 1, o, p), resolving(w, proven), maxTxs = 60, maxCost = 10 * Erg,
      minProfit = MinBox, minLegProceeds = 100000L, onRefuse = refused, heldSeries = held)
    ArbCycles.build(w.ctx, wallet, index, basis, None, Seq.empty, MinBox, H, slots, maxIn = 0L, minProfit = MinBox,
      profitTo = wallet.contract, selectUntil = Deadline.now + 10.seconds, buildUntil = Deadline.now + 10.seconds,
      reserve = _ => false, zc = Some(zc), pending = pending)
  }

  "A block" should "refill a series with no arb stake, its gain going to the pool" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    val bundle = cycles(w, o, p, Seq(v)).loneElement
    bundle.members.loneElement.kind shouldBe ZcBatchTransactions.KindSeriesRefill
    bundle.members.head.inputIds.toSet shouldBe Set(p.boxId, v.box.boxId)
    bundle.capital.loneElement.value shouldBe best(p, o, v).get.gain
    bundle.packageParents shouldBe empty
  }

  it should "leave alone a series that is held, unproven or already refilled, and all of them when refills are off" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    cycles(w, o, p, Seq(v), held = Some(Set(p.boxId))) shouldBe empty
    cycles(w, o, p, Seq(v), held = None) shouldBe empty
    cycles(w, o, p, Seq(v), proven = false) shouldBe empty
    cycles(w, o, p, Seq(v), slots = 0) shouldBe empty
    cycles(w, o, series(w, held = Erg), Seq(v)) shouldBe empty
  }

  it should "build on the series, the ERG pool and the oracle its earlier transactions leave" in world() { w =>
    val (stale, o, p, before) = (w.oracle(H - 40), w.oracle(H - 1), series(w, held = 2 * Erg), venue(w))
    val lent = series(w, at = H)
    val after = venue(w, erg = 100100 * Erg)
    val basis = ArbBasis(Set(p.boxId, before.box.boxId, stale.boxId),
      Vector(ArbBasis.Created("a1" * 32, lent), ArbBasis.Created("a2" * 32, after.box), ArbBasis.Created("a3" * 32, o)),
      Set("a1" * 32, "a2" * 32, "a3" * 32))
    val bundle = cycles(w, stale, p, Seq(before), basis).loneElement
    bundle.members.head.inputIds.toSet shouldBe Set(lent.boxId, after.box.boxId)
    bundle.packageParents.toSet shouldBe basis.txIds
    // The oracle was spent and nothing readable stands in its place
    cycles(w, stale, p, Seq(before), basis.copy(created = basis.created.init)) shouldBe empty
  }

  it should "leave a series to the pending chain that already moves it, and displace what else spends its boxes" in world() { w =>
    import transactions.candidate.BlockTxMessages.{CandidateTx, Supersede}
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    val theirs = signed(w, best(p, o, v).get, v, o, fee = Parameters.MinFee)
    val carried = CandidateTx.signed(theirs.signed, CandidateTx.MempoolAncestor)
    val chain = ArbPending.Chain(v.box.boxId, Vector(carried), output(theirs, 0))
    val spends = Map(p.boxId -> Vector(carried.id), v.box.boxId -> Vector(carried.id))
    val (other, plain) = (venue(w, n = 2), ArbPending.Empty.copy(spenders = spends))
    cycles(w, o, p, Seq(v, other), pending = plain.copy(chains = Map(v.nft -> chain))) shouldBe empty
    val bundle = cycles(w, o, p, Seq(v), pending = plain).loneElement
    bundle.interactions should contain(Supersede(Set(carried.id)))
  }

  it should "leave out a series whose refill cannot be signed" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    var refused = Vector.empty[String]
    // A box that does not hash to the id it is listed under
    val broken = p.copy(boxId = "ee" * 32)
    cycles(w, o, broken, Seq(v), refused = refused :+= _) shouldBe empty
    refused shouldBe Vector(broken.boxId)
  }

  // ─── who is moving a pool ──────────────────────────────────────────────────

  private def pending(id: String, in: Seq[String], out: NodeBox*): MempoolTx =
    MempoolTx(id * 32, NodeTransaction(id * 32, in.map(NodeInput(_, NodeSpendingProof.empty)), Seq.empty, out), 100)

  "A pending refill" should "not hold its pool for its sender, while a deposit on top of it does" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 3), venue(w))
    val tx = signed(w, best(p, o, v).get, v, o)
    val book = w.book(H - 1, o, p)
    def held(txs: MempoolTx*): Option[Set[String]] = ZcSeriesRefill.held(book, CompleteMempool.Snapshot(book.headerId,
      txs.map(_.id).toSet, txs.flatMap(_.body.inputs.map(_.boxId)).toSet, 0L, transactions = txs.toVector), ArbBasis.Empty)
    val refill = pending("a1", tx.spentIds.toSeq, output(tx, 0), output(tx, 1))
    held(refill) shouldBe Some(Set.empty)
    held(refill, pending("a2", Seq(output(tx, 1).boxId, "ab" * 32), series(w))) shouldBe Some(Set(p.boxId))
    // A gift takes nothing for its ERG, so it is its sender's to make
    held(pending("a3", Seq(p.boxId, "ab" * 32), series(w, held = Erg / 2))) shouldBe Some(Set(p.boxId))
  }

  "ZcSeriesRefill.held" should "stop refills on another block's mempool, and while an uncarried oracle refresh is pending" in world() { w =>
    val (p, o) = (series(w), w.oracle(H - 3))
    val book = w.book(H - 1, o, p)
    def held(anchor: String, spent: Set[String], basis: ArbBasis = ArbBasis.Empty) =
      ZcSeriesRefill.held(book, CompleteMempool.Snapshot(anchor, Set.empty, spent, 0L), basis)
    held(book.headerId, Set.empty) shouldBe Some(Set.empty)
    held("ff" * 32, Set.empty) shouldBe None
    held(book.headerId, Set(o.boxId)) shouldBe None
    held(book.headerId, Set(o.boxId), ArbBasis(Set(o.boxId), Vector.empty, Set.empty)) shouldBe Some(Set.empty)
  }

  "ZcInFlight" should "call a send dropped only once a walk that must have seen it no longer holds it" in {
    var now = 1000L
    val sends = new ZcInFlight(settleNanos = 50L, now = () => now)
    def walk(ids: String*) = sends.settle(CompleteMempool.Snapshot("", ids.toSet, Set.empty, now))
    sends.note("a", Set("1", "2"))
    now += 49L
    walk() shouldBe false
    sends.boxes shouldBe Set("1", "2")
    now += 1L
    walk("a") shouldBe false
    sends.boxes shouldBe Set("1", "2")
    walk() shouldBe true
    sends.boxes shouldBe empty
    walk() shouldBe false
    (sends.sentBefore("1"), sends.sentBefore("3")) shouldBe ((true, false))
  }

  // ─── the stage and the broadcast pass ──────────────────────────────────────

  /** A scripted chain at H - 1 holding `boxes`, with the series' mint in its index and both trackers read to its tip. */
  private class Live(w: ZcSeriesWorld, boxes: (NodeBox, Int)*) {
    val chain = new ScriptedChain
    val tip: Int = H - 1
    chain.extend(tip - 200, tip)
    chain.indexed = tip
    val anchor: String = chain.header(tip).id
    chain.scans(boxes.map { case (b, at) => LDNodeFixtures.indexed(b, at) }: _*)
    when(chain.api.indexerEnabled).thenReturn(true)
    doReturn(Success(Some(w.spent(w.minting))), Nil: _*).when(chain.api).indexedBoxById(anyString())
    val node = FakeNodeContext(chain.api, numAddresses = 2)._1
    val pools = TrackerFixtures.tracker(chain)
    TrackerFixtures.warmed(chain, pools)
    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default, retryMs = 20L)
    tracker.poke()
    awaitAssert(tracker.view.map(_.book.headerId) shouldBe Some(anchor), 10.seconds, 50.millis)
    val resolver = new ZcResolver(() => chain.api, tracker)
    resolver.origin(w.units, new ZcBudget(5)) shouldBe defined
    def observed(spent: Set[String] = Set.empty): CompleteMempool.Observation = CompleteMempool.Observation(1L,
      Some(CompleteMempool.Snapshot(anchor, Set.empty, spent, System.nanoTime())), None)
  }

  "The arb stage" should "offer a refill with no stake at its address, and none when series are off" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 4), venue(w))
    val live = new Live(w, p -> (H - 90), o -> (H - 4), v.box -> (H - 90))
    val view = system.actorOf(Props(new akka.actor.Actor {
      def receive: Receive = { case CompleteMempool.Latest => sender() ! live.observed() }
    }))
    def offered(on: Boolean): Seq[CandidateBundle] = {
      val stage = system.actorOf(Props(new ArbStage(live.node, ArbConfig.Default.copy(enabled = true), BatchingConfig.Default,
        Set.empty, live.pools, new ArbStake(() => live.chain.api, ArbFixtures.stakeContract(live.node.getNodeWallet), live.node.getNetwork,
          10 * Erg), useTrueProp = false, buildBudgetMs = 10000L, zcTracker = Some(live.tracker), zcResolver = Some(live.resolver),
        mempool = Some(view), refillSeries = on)))
      val probe = TestProbe()
      stage ! PrepareBlockTxs(H, 8, live.anchor)
      probe.send(stage, RequestArbTxs(H, 8, refresh = false, Seq.empty))
      try probe.expectMsgType[BlockTxsReady](30.seconds).bundles finally system.stop(stage)
    }
    offered(on = true).loneElement.members.loneElement.inputIds.toSet shouldBe Set(p.boxId, v.box.boxId)
    offered(on = false) shouldBe empty
  }

  private class Sending(live: Live, answer: ZcBatchTx => Option[String], settings: SigmaFiBatchingConfig)
    extends ZcBatcher(live.node, settings, servesCandidates = false, TestProbe().ref, live.tracker, live.resolver, useTrueProp = false,
      pools = Some(live.pools)) {
    override protected def sendRefill(tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] = answer(tx)
  }

  "The refill pass" should "refill a series once its blocks have passed, through a pool nothing pending spends" in world() { w =>
    val (p, o, v) = (series(w), w.oracle(H - 4), venue(w))
    val quiet = SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(scanIntervalMs = 3600000L,
      broadcast = false))
    def pass(live: Live, answer: String = EngineBroadcast.Accepted, excluded: Set[String] = Set.empty,
             settings: SigmaFiBatchingConfig = quiet): (Seq[ZcBatchTx], Set[String]) = {
      var sent = Vector.empty[ZcBatchTx]
      val ref = TestActorRef[ZcBatcher](Props(new Sending(live, tx => { sent :+= tx; Some(answer) }, settings)))
      try live.node.getClient.execute { ctx =>
        val taken = ref.underlyingActor.refillPass(ctx, live.tracker.book.get, live.observed(excluded), excluded)
        sent -> taken
      } finally system.stop(ref)
    }
    val live = new Live(w, p -> (H - 90), o -> (H - 4), v.box -> (H - 90))
    val (sent, taken) = pass(live)
    sent.loneElement.spentIds shouldBe Set(p.boxId, v.box.boxId)
    sent.head.feeBox.get.value should be >= MinBox
    taken shouldBe sent.head.spentIds
    live.tracker.ownArbs.boxes shouldBe sent.head.spentIds
    pass(live, excluded = Set(v.box.boxId))._1 shouldBe empty
    pass(live, excluded = Set(p.boxId))._1 shouldBe empty
    pass(live, settings = quiet.copy(seriesEnabled = false))._1 shouldBe empty
    // One block for Lithos blocks alone, so a pool that moved in the tip block waits
    pass(live, settings = quiet.copy(broadcastAfterBlocks = 90))._1 should have size 1
    pass(live, settings = quiet.copy(broadcastAfterBlocks = 91))._1 shouldBe empty

    val refusing = new Live(w, p -> (H - 90), o -> (H - 4), v.box -> (H - 90))
    pass(refusing, answer = EngineBroadcast.Rejected)._1 should have size 1
    refusing.tracker.ownArbs.boxes shouldBe empty
  }

  // ─── collateral bought with what it sells for ────────────────────────────

  private val (tokenA, tokenB) = ("aa" * 32, "bb" * 32)
  /** A share vault auctioning `tokens` for 80 ERG at H, which nobody else has to be found for. */
  private def forSale(w: ZcSeriesWorld, n: Int, tokens: (String, Long)*): NodeBox = forSaleIn(w, n, "", 100 * Erg, tokens: _*)
  private def forSaleIn(w: ZcSeriesWorld, n: Int, currency: String, repayment: Long, tokens: (String, Long)*): NodeBox = {
    import ZcFixtures.{byte, bytes, longs}
    val shares = ZcPricing.ShareCount
    val in = UTXO(ZcContracts.script(sigmafi.zc.ZcKind.DutchAuctionVault, None).contract, 3000000L,
      (("5" + f"$n%063x") -> (shares + 1L)) +: tokens map { case (id, amount) => work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(id), amount) },
      Seq(bytes("66" * 32), longs(shares, shares, 5000000L), byte(1), longs(repayment, 11000L, 8000L, 60L, 5000L, Long.MaxValue, H - 200L,
        ZcSalePricing.Whole, if (currency.isEmpty) 3000000L else 0L), bytes(currency)),
      Some(H - 100)).toInput(w.ctx, org.ergoplatform.sdk.ErgoId.create(f"d$n%063x"), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, 0)
  }
  /** 1,000 of `token` an ERG. */
  private def dex(w: ZcSeriesWorld, n: Int, token: String, erg: Long = 100000L): ArbPoolEntry = {
    val box = nativePool(w.ctx, arbId(n), token, erg * Erg, 100000000L)
    ArbPoolEntry(ErgoDexArbPool(ErgoDexPool.parse(box).get), box)
  }

  private def purchases(live: Live, answer: ZcBatchTx => String = _ => EngineBroadcast.Accepted, txs: Seq[MempoolTx] = Nil,
                        settings: SigmaFiBatchingConfig => SigmaFiBatchingConfig = identity,
                        v2: Option[transactions.batching.lithosdex.LD2PublicPools] = None, ageNanos: Long = 0L): (Vector[ZcBatchTx], Set[String]) = {
    var out = Vector.empty[ZcBatchTx]
    val quiet = SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(scanIntervalMs = 3600000L, broadcast = false))
    val ref = TestActorRef[ZcBatcher](Props(new ZcBatcher(live.node, settings(quiet), servesCandidates = false, TestProbe().ref, live.tracker,
      live.resolver, useTrueProp = false, pools = Some(live.pools), publicPools = v2) {
      override protected def sendPurchase(tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] = { out :+= tx; Some(answer(tx)) }
    }))
    val snapshot = CompleteMempool.Snapshot(live.anchor, txs.map(_.id).toSet, txs.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime() - ageNanos,
      transactions = txs.toVector)
    try live.node.getClient.execute { ctx =>
      val refused = ref.underlyingActor.collateralArbPass(ctx, live.tracker.book.get, CompleteMempool.Observation(1L, Some(snapshot), None), Set.empty, H)
      out -> refused
    } finally system.stop(ref)
  }

  "The broadcast pass" should "buy collateral with no wallet box, then sell what else it held on top" in world() { w =>
    val (a, b) = (dex(w, 11, tokenA), dex(w, 12, tokenB))
    val both = forSale(w, 1, tokenA -> 200000L, tokenB -> 50000L)
    val again = forSale(w, 2, tokenA -> 150000L)
    def live = new Live(w, Seq(a.box, b.box, both, again).map(_ -> (H - 90)): _*)
    val on = live
    val (sent, refused) = purchases(on)
    refused shouldBe empty
    sent should have size 3
    sent.map(_.spentIds.intersect(Set(both.boxId, again.boxId)).size) shouldBe Vector(1, 0, 1)
    // Each on boxes the ones before it made, or confirmed contracts'
    sent(1).spentIds should contain(b.box.boxId)
    sent(2).spentIds should contain(output(sent.head, 0).boxId)
    sent.flatMap(_.spentIds).toSet.subsetOf(on.tracker.ownArbs.boxes) shouldBe true
    // A refused purchase sells nothing after it, and the next takes the pool
    val (tried, bad) = purchases(live, tx => if (tx.spentIds(both.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted)
    (tried should have size 2, bad) shouldBe ((succeed, Set(both.boxId)))
    // One whose later sale is refused has still been bought
    purchases(live, tx => if (tx.spentIds(b.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted)._2 shouldBe empty
    purchases(live, settings = s => s.copy(collateralArb = s.collateralArb.copy(broadcast = false)))._1 shouldBe empty
  }

  it should "sell what reaches ERG only through two pools as well, and leave the wallet no token" in world() { w =>
    val tokenC = "dd" * 32
    val (a, c) = (dex(w, 11, tokenA), dex(w, 12, tokenC))
    val between = transactions.batching.arb.ArbFixtures.tokenPool(w.ctx, arbId(13), tokenB, tokenC, 100000000L, 100000000L)
    val sale = forSale(w, 1, tokenA -> 200000L, tokenB -> 50000L)
    val (sent, refused) = purchases(new Live(w, Seq(a.box, c.box, between, sale).map(_ -> (H - 90)): _*))
    refused shouldBe empty
    sent.map(tx => Seq(sale, between, c.box).map(_.boxId).filter(tx.spentIds)) shouldBe Vector(Seq(sale.boxId), Seq(between.boxId), Seq(c.box.boxId))
    sent.last.feeBox.map(b => (b.tokens.isEmpty, b.value > 40 * Erg)) shouldBe Some((true, true))
  }


  it should "sell one lot in parts through pools that cannot share a transaction, each part on the box the last one left" in world() { w =>
    def pool(n: Int) = { val box = nativePool(w.ctx, arbId(n), tokenA, 1000 * Erg, 1000000L); ArbPoolEntry(ErgoDexArbPool(ErgoDexPool.parse(box).get), box) }
    val pools = Seq(pool(11), pool(12), pool(13))
    // 800 ERG for what a pool of 1,000 ERG a side would pay 600 for
    val sale = forSaleIn(w, 1, "", 1000 * Erg, tokenA -> 1500000L)
    val (sent, refused) = purchases(new Live(w, (pools.map(_.box) :+ sale).map(_ -> (H - 90)): _*))
    refused shouldBe empty
    sent should have size 3
    sent.map(tx => pools.map(_.box.boxId).filter(tx.spentIds)).foreach(_ should have size 1)
    sent.flatMap(tx => pools.map(_.box.boxId).filter(tx.spentIds)).toSet should have size 3
    val vaults = sale.boxId +: sent.map(tx => ZcBatchTransactions.nodeBoxOf(tx.signed.getOutputsToSpend.get(2), tx.txId, 2)).map { b =>
      ZcBoxes.read(b).collect { case v: ZcShareVault => v.state shouldBe Some(1.toByte) } shouldBe defined
      b.boxId
    }
    sent.zip(vaults).foreach { case (tx, vault) => tx.spentIds should contain(vault) }
    // No box of the wallet's in any of them, and each a gain of its own
    sent.foreach { tx => tx.spentIds should have size 2; tx.feeBox.get.value should be > Erg }
  }

  it should "go through a pool's unconfirmed box, unless told to use confirmed ones alone" in world() { w =>
    val a = dex(w, 11, tokenA)
    val next = dex(w, 11, tokenA, erg = 100001L).box
    val sale = forSale(w, 1, tokenA -> 200000L)
    def live = new Live(w, Seq(a.box, sale).map(_ -> (H - 90)): _*)
    val swap = pending("a1", Seq(a.box.boxId, "ab" * 32), next)
    purchases(live, txs = Seq(swap))._1.loneElement.spentIds shouldBe Set(next.boxId, sale.boxId)
    purchases(live, txs = Seq(swap), settings = s => s.copy(batching = s.batching.copy(broadcastMempoolOrders = false)))._1 shouldBe empty
    purchases(live, txs = Seq(swap, pending("a2", Seq(a.box.boxId), next)))._1 shouldBe empty
  }

  it should "read the V2 pools only for collateral that is for sale" in world() { w =>
    import org.mockito.ArgumentMatchers.any
    import org.mockito.Mockito.{mock, never, times, verify}
    val a = dex(w, 11, tokenA)
    def pools = {
      val m = mock(classOf[transactions.batching.lithosdex.LD2PublicPools])
      when(m.at(any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenReturn(Map.empty[String, ArbPoolEntry])
      m
    }
    val (idle, due) = (pools, pools)
    purchases(new Live(w, a.box -> (H - 90)), v2 = Some(idle))._1 shouldBe empty
    verify(idle, never()).at(any(), org.mockito.ArgumentMatchers.anyInt(), any())
    purchases(new Live(w, Seq(a.box, forSale(w, 1, tokenA -> 200000L)).map(_ -> (H - 90)): _*), v2 = Some(due))._1 should have size 1
    verify(due, times(1)).at(any(), org.mockito.ArgumentMatchers.anyInt(), any())
  }

  /** A batcher over `live` whose passes may be run one after another, its wallet holding one box of `erg` when asked. */
  private class Buyer(live: Live, erg: Long = 60 * Erg, tweak: configs.ZcCollateralArbConfig => configs.ZcCollateralArbConfig = identity) {
    import transactions.engine.wallet.EngineWalletMessages._
    import transactions.engine.wallet.FundingAllocation
    @volatile var answer: ZcBatchTx => String = (_: ZcBatchTx) => EngineBroadcast.Accepted
    @volatile var bought = Vector.empty[ZcBatchTx]
    @volatile var sold = Vector.empty[ZcBatchTx]
    @volatile var asked = Vector.empty[Any]
    @volatile var busy = false
    val ours: Contract = live.node.getNodeWallet.contract
    private val engine = system.actorOf(Props(new akka.actor.Actor {
      def receive: Receive = {
        case m: SelectInputs => asked :+= m
          val box = live.node.getClient.execute(ctx => UTXO(ours, erg).toInput(ctx, org.ergoplatform.sdk.ErgoId.create("fa" * 32), 0))
          sender() ! WalletInputs(if (erg >= m.erg) Seq(box) else Seq.empty, m.reservationId)
        case ReserveKnownInputs(in, id, _) => sender() ! WalletInputs(if (busy) Seq.empty else in, id)
        case m: ReleaseInputs => asked :+= m
        case _ =>
      }
    }))
    private val quiet = SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(scanIntervalMs = 3600000L,
      broadcast = false), collateralArb = tweak(configs.ZcCollateralArbConfig.Default.copy(maxErgIn = 25 * Erg)))
    val ref: TestActorRef[ZcBatcher] = TestActorRef[ZcBatcher](Props(new ZcBatcher(live.node, quiet, servesCandidates = false, engine, live.tracker,
      live.resolver, useTrueProp = false, pools = Some(live.pools), fundingTimeout = 5.seconds) {
      override protected def sendPurchase(tx: ZcBatchTx, observed: CompleteMempool.Observation): Option[String] = { sold :+= tx; Some(answer(tx)) }
      override protected def sendFunded(tx: ZcBatchTx, paying: FundingAllocation, observed: CompleteMempool.Observation,
                                        window: transactions.engine.PublicTxRetry.Window): Option[String] = { bought :+= tx; Some(answer(tx)) }
    }))
    def pass(txs: Seq[MempoolTx] = Nil, excluded: Set[String] = Set.empty): Set[String] = {
      val snapshot = CompleteMempool.Snapshot(live.anchor, txs.map(_.id).toSet, txs.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime(),
        transactions = txs.toVector)
      live.node.getClient.execute { ctx => ref.underlyingActor.collateralArbPass(ctx, live.tracker.book.get,
        CompleteMempool.Observation(1L, Some(snapshot), None), excluded, H) }
    }
    def collateral: NodeBox = bought.last.signed.getOutputsToSpend.toArray.indices.map(output(bought.last, _)).find(ZcFundedPurchase.held(_).isDefined).get
    def selections: Int = asked.count(_.isInstanceOf[SelectInputs])
    def releases: Int = asked.count(_.isInstanceOf[ReleaseInputs])
    /** Whether every wallet box handed out was given back. */
    def returned: Boolean = asked.collect { case m: SelectInputs => m.reservationId }.toSet.subsetOf(asked.collect { case ReleaseInputs(id) => id }.toSet)
  }
  /** Which boxes the node says stand beside the wallet's own, for `live`. */
  private def standing(live: Live, wallet: Seq[NodeBox], boxes: NodeBox*): Unit = {
    import org.mockito.ArgumentMatchers.any
    doReturn(Success(boxes), Nil: _*).when(live.chain.api).boxesWithPoolByIds(any[Seq[String]])
    doReturn(Success(wallet.map(b => node.model.WalletBox(b, "", None, b.transactionId, b.index, None, None, None, spent = false, onchain = false, Nil))),
      Nil: _*).when(live.chain.api).walletUnspentBoxes(any[node.model.ConfirmationRange], any[node.model.Paging])
  }
  /** Has the index say that `made`'s transaction spent the boxes `in`, by id and script; not found when empty. */
  private def spending(live: Live, made: NodeBox, in: (String, String)*): Unit =
    doReturn(Success(if (in.isEmpty) None else Some(node.model.IndexedTransaction(made.transactionId, in.map { case (id, tree) =>
      node.model.IndexedBox(made.copy(boxId = id, ergoTree = tree), "", H - 50, 1L) }, Nil, Nil, H - 40, 1, "", 0L, 0, 0L, 100))), Nil: _*)
      .when(live.chain.api).indexedTransactionById(made.transactionId)
  /** Two vaults auctioning 5 ERG of `tokenA` for about 2.7 ERG of SigUSD, and a pool of each at 1,000 an ERG. */
  private def twoSwaps(w: ZcSeriesWorld): (ArbPoolEntry, ArbPoolEntry, NodeBox, NodeBox, Live) = {
    val (a, usd) = (dex(w, 11, tokenA), dex(w, 13, SigUsd))
    val (one, two) = (forSaleIn(w, 1, SigUsd, 3000L, tokenA -> 6000L), forSaleIn(w, 2, SigUsd, 3000L, tokenA -> 5000L))
    val live = new Live(w, Seq(a.box, usd.box, one, two).map(_ -> (H - 90)): _*)
    standing(live, Nil)
    (a, usd, one, two, live)
  }

  "A purchase from the wallet" should "send its sale behind it, and be the only one open until that lands" in world() { w =>
    val (a, usd, one, two, live) = twoSwaps(w)
    val b = new Buyer(live)
    b.pass() shouldBe empty
    b.bought.loneElement.spentIds should contain allOf (usd.box.boxId, one.boxId)
    b.sold.loneElement.spentIds shouldBe Set(a.box.boxId, b.collateral.boxId)
    // Its sale is pending, though the pool it went through could take another
    standing(live, Nil, b.collateral)
    b.pass(Seq(pending("a1", Seq(b.collateral.boxId))), excluded = Set(one.boxId))
    (b.bought.size, b.sold.size, b.selections) shouldBe ((1, 1, 1))
  }

  it should "sell what a dropped sale left at the next price that returns what was spent, with no more of the wallet's ERG" in world() { w =>
    val (a, _, one, two, live) = twoSwaps(w)
    val b = new Buyer(live)
    b.answer = tx => if (tx.spentIds(a.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    b.pass() shouldBe empty
    val left = b.collateral
    standing(live, Nil, left)
    b.answer = _ => EngineBroadcast.Accepted
    // The pool fell to a third: kept, and nothing else is bought meanwhile
    val fell = dex(w, 11, tokenA, erg = 30000L).box
    b.pass(Seq(pending("a1", Seq(a.box.boxId, "ab" * 32), fell)), excluded = Set(one.boxId))
    (b.bought.size, b.sold.size) shouldBe ((1, 1))
    // It came most of the way back
    val next = dex(w, 11, tokenA, erg = 90000L).box
    b.pass(Seq(pending("a1", Seq(a.box.boxId, "ab" * 32), next)), excluded = Set(one.boxId))
    b.sold.last.spentIds shouldBe Set(next.boxId, left.boxId)
    (b.bought.size, b.sold.size, b.selections) shouldBe ((1, 2, 1))
  }

  it should "find what an earlier run left, and buy nothing until the wallet has been searched" in world() { w =>
    val (a, _, one, two, live) = twoSwaps(w)
    val first = new Buyer(live)
    first.answer = tx => if (tx.spentIds(a.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    first.pass()
    val left = first.collateral
    standing(live, Seq(left), left)
    spending(live, left, one.boxId -> one.ergoTree, "ab" * 32 -> live.node.getNodeWallet.signableTrees.last)
    val again = new Buyer(live)
    again.pass(excluded = Set(one.boxId))
    again.sold.loneElement.spentIds shouldBe Set(a.box.boxId, left.boxId)
    again.bought shouldBe empty
    val blind = new Buyer(live)
    doReturn(scala.util.Failure(new RuntimeException("busy")), Nil: _*).when(live.chain.api).walletUnspentBoxes(
      org.mockito.ArgumentMatchers.any[node.model.ConfirmationRange], org.mockito.ArgumentMatchers.any[node.model.Paging])
    blind.pass()
    (blind.bought, blind.selections) shouldBe ((Vector.empty, 0))
  }

  /** Has the node hold `made`'s transaction unconfirmed, spending `in`, and nothing of it in its index. */
  private def unconfirmed(live: Live, made: NodeBox, in: String*): Unit = {
    spending(live, made)
    doReturn(Success(if (in.isEmpty) None else Some(NodeTransaction(made.transactionId, in.map(NodeInput(_, NodeSpendingProof.empty)), Nil, Seq(made)))), Nil: _*)
      .when(live.chain.api).unconfirmedTransactionById(made.transactionId)
  }
  /** A box at this wallet's script with the record of `like`, sent by transaction `by`, for more than any pool will pay. */
  private def recorded(w: ZcSeriesWorld, like: NodeBox, by: Int): NodeBox = {
    val h = ZcFundedPurchase.held(like).get
    val in = UTXO(new Contract(sigma.ast.ErgoTree.fromHex(like.ergoTree)), like.value, Seq(work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(h.tokenId), 1L)), Seq(
      ZcFixtures.longs(1000 * Erg, h.fee), ZcFixtures.bytes(h.source), ZcFixtures.bytes(org.bouncycastle.util.encoders.Hex.toHexString("lithos-zc-collateral".getBytes("UTF-8")))))
      .toInput(w.ctx, org.ergoplatform.sdk.ErgoId.create(f"f1$by%062x"), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, 0)
  }

  it should "not be held up by a record this wallet never made, in a block or on its way to one" in world() { w =>
    val (a, _, one, _, live) = twoSwaps(w)
    val first = new Buyer(live)
    first.pass()
    val ours = live.node.getNodeWallet.contract.ergoTreeHex
    val wallets = a.box.copy(boxId = "ab" * 32, ergoTree = ours)
    val forged = recorded(w, first.collateral, 1)
    ZcFundedPurchase.held(forged).map(_.source) shouldBe Some(one.boxId)
    standing(live, Seq(forged), forged)
    // One that spent the ZC box and no box of this wallet's, or a box of this wallet's and another ZC box
    Seq(Seq(one.boxId -> one.ergoTree, "ac" * 32 -> a.box.ergoTree), Seq("ad" * 32 -> one.ergoTree, "ab" * 32 -> ours)).foreach { in =>
      spending(live, forged, in: _*)
      val again = new Buyer(live)
      again.pass()
      again.bought.loneElement.spentIds should contain(one.boxId)
      again.sold should have size 1
    }
    // A new one in the mempool at every pass, each made by someone else's boxes
    val b = new Buyer(live)
    val more = (2 to 4).map(recorded(w, first.collateral, _))
    more.foreach(unconfirmed(live, _, one.boxId, a.box.boxId))
    standing(live, more, more ++ Seq(one, a.box): _*)
    b.pass()
    b.bought should have size 1
    // While the node has its transaction nowhere, who made it is not known, and nothing is bought
    val unknown = new Buyer(live)
    more.foreach(unconfirmed(live, _))
    unknown.pass()
    (unknown.bought, unknown.sold) shouldBe ((Vector.empty, Vector.empty))
  }

  it should "still count as open while pending across a restart" in world() { w =>
    val (a, usd, one, two, live) = twoSwaps(w)
    val first = new Buyer(live)
    first.answer = tx => if (tx.spentIds(a.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    first.pass()
    val left = first.collateral
    val paid = a.box.copy(boxId = "ab" * 32, ergoTree = live.node.getNodeWallet.contract.ergoTreeHex)
    unconfirmed(live, left, usd.box.boxId, one.boxId, paid.boxId)
    standing(live, Seq(left), left, usd.box, one, paid)
    val again = new Buyer(live)
    again.pass(Seq(pending("a7", Seq(usd.box.boxId, one.boxId, paid.boxId), dex(w, 13, SigUsd, erg = 100001L).box, left)))
    again.bought shouldBe empty
    // Its sale is made up for, on the box the mempool holds
    again.sold.loneElement.spentIds shouldBe Set(a.box.boxId, left.boxId)
  }

  it should "be over once its collateral is gone, unless the engine may still send it" in world() { w =>
    val (a, _, one, two, live) = twoSwaps(w)
    val b = new Buyer(live)
    b.answer = tx => if (tx.spentIds(a.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    b.pass()
    val left = b.collateral
    b.pass(Seq(pending("a1", Seq(left.boxId))), excluded = Set(one.boxId))
    b.bought should have size 1
    b.pass(excluded = Set(one.boxId))
    // `excluded` is what holds it open, as the engine's holds do
    b.bought should have size 1
    b.answer = _ => EngineBroadcast.Accepted
    b.pass(Seq(pending("a9", Seq(one.boxId))))
    b.bought should have size 2
    b.bought.last.spentIds should contain(two.boxId)
    // A dropped purchase that came back after all is sold too
    standing(live, Nil, left)
    b.pass(Seq(pending("a2", Seq(a.box.boxId), dex(w, 11, tokenA, erg = 100001L).box)), excluded = Set(one.boxId, two.boxId))
    b.sold.last.spentIds should contain(left.boxId)
  }

  it should "send nothing it cannot pay for, sell or have accepted, and give the wallet its boxes back" in world() { w =>
    val (a, usd, one, two, live) = twoSwaps(w)
    val poor = new Buyer(live, erg = Erg)
    poor.pass() shouldBe Set(one.boxId)
    (poor.bought, poor.sold) shouldBe ((Vector.empty, Vector.empty))
    val off = new Buyer(live, tweak = _.copy(maxErgIn = 0L))
    off.pass() shouldBe empty
    (off.bought, off.selections) shouldBe ((Vector.empty, 0))
    // Nor is the wallet searched for what an earlier run left
    val api = org.mockito.Mockito.mockingDetails(live.chain.api)
    def searches: Int = api.getInvocations.toArray.count(_.toString.contains("walletUnspentBoxes"))
    val before = searches
    new Buyer(live, tweak = _ => configs.ZcCollateralArbConfig.Default).pass()
    searches shouldBe before
    val torn = new Buyer(live)
    torn.busy = true
    torn.pass() shouldBe Set(one.boxId)
    (torn.bought.size, torn.selections) shouldBe ((0, 1))
    awaitAssert(torn.returned shouldBe true, 3.seconds, 20.millis)
    val refused = new Buyer(live)
    refused.answer = _ => EngineBroadcast.Rejected
    refused.pass() shouldBe Set(one.boxId)
    (refused.bought.size, refused.sold.size) shouldBe ((1, 0))
    awaitAssert(refused.releases should be >= 1, 3.seconds, 20.millis)
    // The next pass leaves that route alone, and a purchase never known to have landed holds the place
    val unsure = new Buyer(live)
    unsure.answer = _ => EngineBroadcast.Uncertain
    unsure.pass() shouldBe Set(one.boxId)
    unsure.sold shouldBe empty
    unsure.pass(excluded = Set(one.boxId))
    unsure.bought should have size 1
  }

  it should "come after everything one transaction can buy" in world() { w =>
    val (a, usd) = (dex(w, 11, tokenA), dex(w, 13, SigUsd))
    val (alone, both) = (forSale(w, 1, tokenA -> 200000L), forSaleIn(w, 2, SigUsd, 3000L, tokenA -> 6000L))
    val live = new Live(w, Seq(a.box, usd.box, alone, both).map(_ -> (H - 90)): _*)
    standing(live, Nil)
    val b = new Buyer(live)
    b.pass()
    b.sold.head.spentIds shouldBe Set(a.box.boxId, alone.boxId)
    b.bought.loneElement.spentIds should contain(both.boxId)
    // The sale builds on the pool as the first purchase left it
    b.sold(1).spentIds should contain(output(b.sold.head, 0).boxId)
    // Nor does it follow one that may or may not have landed
    val unsure = new Buyer(live)
    unsure.answer = _ => EngineBroadcast.Uncertain
    unsure.pass()
    (unsure.sold.size, unsure.bought.size) shouldBe ((1, 0))
  }

  "A stage without a stake" should "buy collateral, but not what a wallet is already buying" in world() { w =>
    val a = dex(w, 11, tokenA)
    val sale = forSale(w, 1, tokenA -> 200000L)
    val live = new Live(w, Seq(a.box, sale).map(_ -> (H - 90)): _*)
    def offered(txs: MempoolTx*): Seq[CandidateBundle] = {
      val seen = CompleteMempool.Observation(1L, Some(CompleteMempool.Snapshot(live.anchor, txs.map(_.id).toSet,
        txs.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime(), transactions = txs.toVector)), None)
      val view = system.actorOf(Props(new akka.actor.Actor { def receive: Receive = { case CompleteMempool.Latest => sender() ! seen } }))
      val stage = system.actorOf(Props(new ArbStage(live.node, ArbConfig.Default.copy(enabled = true), BatchingConfig.Default,
        Set.empty, live.pools, new ArbStake(() => live.chain.api, ArbFixtures.stakeContract(live.node.getNodeWallet), live.node.getNetwork,
          10 * Erg), useTrueProp = false, buildBudgetMs = 10000L, zcTracker = Some(live.tracker), zcResolver = Some(live.resolver),
        mempool = Some(view))))
      val probe = TestProbe()
      stage ! PrepareBlockTxs(H, 8, live.anchor)
      probe.send(stage, RequestArbTxs(H, 8, refresh = false, Seq.empty))
      try probe.expectMsgType[BlockTxsReady](30.seconds).bundles finally system.stop(stage)
    }
    offered().loneElement.members.loneElement.inputIds.toSet shouldBe Set(a.box.boxId, sale.boxId)
    offered(pending("a1", Seq(sale.boxId, "ab" * 32))) shouldBe empty
    // Another batcher's gives way
    offered(pending("a1", Seq(a.box.boxId, sale.boxId))).loneElement.members should not be empty
  }

  // ─── boxes nobody honest made ────────────────────────────────────────────

  /** What a stage with no stake offers for `live`'s next block while the mempool holds `txs`. */
  private def stageOffers(live: Live, txs: MempoolTx*): Seq[CandidateBundle] = {
    val seen = CompleteMempool.Observation(1L, Some(CompleteMempool.Snapshot(live.anchor, txs.map(_.id).toSet,
      txs.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime(), transactions = txs.toVector)), None)
    val view = system.actorOf(Props(new akka.actor.Actor { def receive: Receive = { case CompleteMempool.Latest => sender() ! seen } }))
    val stage = system.actorOf(Props(new ArbStage(live.node, ArbConfig.Default.copy(enabled = true), BatchingConfig.Default,
      Set.empty, live.pools, new ArbStake(() => live.chain.api, ArbFixtures.stakeContract(live.node.getNodeWallet), live.node.getNetwork,
        10 * Erg), useTrueProp = false, buildBudgetMs = 10000L, zcTracker = Some(live.tracker), zcResolver = Some(live.resolver),
      mempool = Some(view))))
    val probe = TestProbe()
    stage ! PrepareBlockTxs(H, 8, live.anchor)
    probe.send(stage, RequestArbTxs(H, 8, refresh = false, Seq.empty))
    try probe.expectMsgType[BlockTxsReady](30.seconds).bundles finally system.stop(stage)
  }

  /** A box under the slot script that no series made, its auction's price halving in `halving` blocks. */
  private def handMade(w: ZcSeriesWorld, halving: Long): NodeBox = {
    import ZcFixtures.{byte, bytes, longs}
    val in = UTXO(ZcContracts.script(sigmafi.zc.ZcKind.SeriesSlot, Some(ZcMarket.Erg)).contract, 2 * MinBox + 2000000L,
      Seq("ad" * 32, "ae" * 32).map(id => work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(id), 1L)),
      Seq(ZcSaleFixtures.counted(ZcSalePricing.Whole), ZcSaleFixtures.counted(0L), bytes(""), bytes("be" * 32 + "ab" * 32 + ZcSeries.standardRules(ZcMarket.Erg).settlement),
        longs(Erg, Erg, 2000000L, 2000000L, 11000L, 8000L, halving, 90L, 90L, H - 60L, 0L, 50000000L, Erg, 0L), byte(1)), Some(H - 100))
      .toInput(w.ctx, org.ergoplatform.sdk.ErgoId.create("d6" * 32), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, 0)
  }

  "A hand-made slot whose auction halves in no blocks" should "stop neither the arb stage nor the broadcast pass" in world() { w =>
    val a = dex(w, 11, tokenA)
    val sale = forSale(w, 1, tokenA -> 200000L)
    Seq(60L -> true, 0L -> false).foreach { case (halving, tracked) => withClue(s"halving in $halving: ") {
      val slot = handMade(w, halving)
      val live = new Live(w, Seq(a.box, sale, slot).map(_ -> (H - 90)): _*)
      live.tracker.book.get.boxes.contains(slot.boxId) shouldBe tracked
      stageOffers(live).loneElement.members.loneElement.inputIds.toSet shouldBe Set(a.box.boxId, sale.boxId)
      purchases(live)._1.loneElement.spentIds shouldBe Set(a.box.boxId, sale.boxId)
    }}
  }

  "Purchases the node refuses" should "not stand in the way of collateral that defaults later" in world() { w =>
    val junk = "de" * 32
    val honest = forSale(w, 1, tokenA -> 100000L)
    // Each sells for about 900 ERG of its maker's pool against 90
    val bad = (1 to 70).map(i => forSale(w, 100 + i, junk -> 90000000L))
    val live = new Live(w, (Seq(dex(w, 11, tokenA).box, dex(w, 14, junk, erg = 2000L).box, honest) ++ bad).map(_ -> (H - 90)): _*)
    standing(live, Nil)
    val b = new Buyer(live, tweak = _.copy(maxErgIn = 0L))
    val ids = bad.map(_.boxId).toSet
    b.answer = tx => if (tx.spentIds.exists(ids)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    (1 to 40).foreach(_ => b.pass(excluded = Set(honest.boxId)))
    // Every one is tried once, then left alone for a while
    b.sold.size shouldBe 70
    b.pass()
    b.sold.last.spentIds should contain(honest.boxId)
  }

  "A purchase pass" should "send what it finds before its view of the mempool is too old, whatever else is for sale" in world() { w =>
    import ZcFixtures.{bytes, longs}
    val junk = "de" * 32
    val honest = forSale(w, 1, tokenA -> 100000L)
    def mew(n: Int, token: String): NodeBox = ArbFixtures.mewPool(w.ctx, arbId(n), token, Erg / 20, 1000000000L)
    val pools = (1 to 32).map(i => mew(20000 + i, junk)) ++ (1 to 32).flatMap(i => Seq(mew(20200 + i, f"b$i%063x"),
      ArbFixtures.mewTokenPool(w.ctx, arbId(20100 + i), junk, f"b$i%063x", 1000000000L, 1000000000L)))
    val asks = (1 to 200).map { i =>
      val in = UTXO(ZcContracts.script(sigmafi.zc.ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract, MinBox,
        Seq(work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(junk), 1000000000L)),
        Seq(bytes("ab" * 32), longs(Erg / 40, 1000000000L, 1L, H + 5000L)), Some(H - 100)).toInput(w.ctx, org.ergoplatform.sdk.ErgoId.create(f"d5$i%062x"), 0)
      ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, 0)
    }
    val invented = (1 to 40).flatMap { i => val id = f"0a$i%062x"
      Seq(forSaleIn(w, 500 + i, id, 1000L, "dd" * 32 -> 5L), nativePool(w.ctx, arbId(30000 + i), id, 20000000L, 1000L)) }
    val live = new Live(w, (Seq(dex(w, 11, tokenA).box, honest) ++ pools ++ asks ++ invented).map(_ -> (H - 90)): _*)
    val start = System.nanoTime()
    // Seen 7 seconds ago, so 8 are left of it, 4 of them to sign and send
    val sent = purchases(live, ageNanos = 7000000000L)._1
    (System.nanoTime() - start).nanos should be < 8.seconds
    sent.head.spentIds should contain(honest.boxId)
  }

  "Another batcher's purchase" should "give way in a block, through an unconfirmed pool box or a V2 pool, and a swap it was built on with it" in world() { w =>
    import transactions.candidate.BlockTxMessages.Supersede
    val a = dex(w, 11, tokenA)
    val sale = forSale(w, 1, tokenA -> 200000L)
    val next = dex(w, 11, tokenA, erg = 100001L).box
    val live = new Live(w, Seq(a.box, sale).map(_ -> (H - 90)): _*)
    // A person's own swap, then a purchase on the pool box it makes. The collateral goes first: the swap is not kept
    val (swap, theirs) = (pending("a1", Seq(a.box.boxId, "ab" * 32), next), pending("a2", Seq(next.boxId, sale.boxId), dex(w, 11, tokenA, erg = 99900L).box, sale.copy(boxId = "f4" * 32)))
    val taken = stageOffers(live, swap, theirs).loneElement
    taken.members.loneElement.inputIds.toSet shouldBe Set(a.box.boxId, sale.boxId)
    taken.interactions should contain(Supersede(Set(swap.id, theirs.id)))
    // With no purchase on it, the swap is carried and the purchase built on what it leaves
    val carried = stageOffers(live, swap).loneElement
    carried.members.map(_.id).head shouldBe swap.id
    carried.members.last.inputIds.toSet shouldBe Set(next.boxId, sale.boxId)
    // Nobody tracks a V2 pool's box here, so the node is asked what script it is at
    val tree = transactions.batching.lithosdex.LD2PublicPools.trees(live.node.getNetwork).head
    val (public, key) = (a.box.copy(boxId = "f2" * 32, ergoTree = tree), a.box.copy(boxId = "f3" * 32, ergoTree = live.node.getNodeWallet.contract.ergoTreeHex))
    standing(live, Nil, public, key)
    stageOffers(live, pending("a3", Seq(public.boxId, sale.boxId))).loneElement.members.loneElement.inputIds should contain(sale.boxId)
    stageOffers(live, pending("a3", Seq(public.boxId, sale.boxId, key.boxId))) shouldBe empty
  }

  "A purchase pass on an old view" should "look for nothing it could no longer send" in world() { w =>
    val live = new Live(w, Seq(dex(w, 11, tokenA).box, forSale(w, 1, tokenA -> 200000L)).map(_ -> (H - 90)): _*)
    purchases(live)._1 should have size 1
    // 15 seconds is all it is good for, and 4 are kept to sign and send
    purchases(live, ageNanos = 11500000000L)._1 shouldBe empty
  }

  "A failing pass" should "end neither the other nor what the broadcast already sent" in world() { w =>
    val live = new Live(w, Seq(dex(w, 11, tokenA).box, forSale(w, 1, tokenA -> 200000L)).map(_ -> (H - 90)): _*)
    var steps = Vector.empty[String]
    def run(failing: String): Unit = {
      val quiet = SigmaFiBatchingConfig.Default.copy(batching = SigmaFiBatchingConfig.Default.batching.copy(scanIntervalMs = 3600000L, broadcast = false))
      val ref = TestActorRef[ZcBatcher](Props(new ZcBatcher(live.node, quiet, servesCandidates = false, TestProbe().ref, live.tracker, live.resolver,
        useTrueProp = false, pools = Some(live.pools)) {
        private def step(name: String): Set[String] = { steps :+= name; if (name == failing) throw new IllegalStateException("in the test") else Set(name) }
        override private[zc] def refillPass(ctx: org.ergoplatform.appkit.BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation,
                                            excluded: Set[String]): Set[String] = step("refill")
        override private[zc] def collateralArbPass(ctx: org.ergoplatform.appkit.BlockchainContext, book: ZcBook, observed: CompleteMempool.Observation,
                                                   excluded: Set[String], height: Int): Set[String] = { steps ++= excluded.toVector.map("without " + _); step("purchase") }
      }))
      try live.node.getClient.execute(ctx => ref.underlyingActor.tradingPasses(ctx, live.tracker.book.get, live.observed(), Set.empty, refills = true))
      finally system.stop(ref)
    }
    run("refill")
    steps shouldBe Vector("refill", "purchase")
    steps = Vector.empty
    run("purchase")
    steps shouldBe Vector("refill", "without refill", "purchase")
  }

  "Two refused purchases" should "cost a broadcast pass the pool that made them look good, and not one an honest loan needs" in world() { w =>
    val junk = "de" * 32
    val usd = dex(w, 13, SigUsd)
    def mew(n: Int, token: String, erg: Long) = ArbFixtures.entry(w.ctx, ArbFixtures.mewPool(w.ctx, arbId(n), token, erg * Erg, 100000000L))
    val honest = forSaleIn(w, 1, SigUsd, 3000L, tokenB -> 6000L)
    // Owed in SigUSD too, and worth more, by the junk's own pool
    val bad = (1 to 12).map(i => forSaleIn(w, 100 + i, SigUsd, 3000L, junk -> 2000000L))
    val live = new Live(w, (Seq(usd.box, mew(20001, junk, 2000L).box, mew(20002, tokenB, 100000L).box, honest) ++ bad).map(_ -> (H - 90)): _*)
    val ids = bad.map(_.boxId).toSet
    val sent = purchases(live, tx => if (tx.spentIds.exists(ids)) EngineBroadcast.Rejected else EngineBroadcast.Accepted)._1
    sent.map(_.spentIds.exists(ids)) shouldBe Vector(true, true, false)
    sent.last.spentIds should contain allOf (honest.boxId, usd.box.boxId)
  }

  "A purchase mined while it is looked up" should "not be taken for someone else's" in world() { w =>
    val (a, usd, one, _, live) = twoSwaps(w)
    val first = new Buyer(live)
    first.answer = tx => if (tx.spentIds(a.box.boxId)) EngineBroadcast.Rejected else EngineBroadcast.Accepted
    first.pass()
    val left = first.collateral
    val paid = a.box.copy(boxId = "ab" * 32, ergoTree = live.node.getNodeWallet.contract.ergoTreeHex)
    // The node still had it unconfirmed, and by the next read no longer has the box that paid
    unconfirmed(live, left, usd.box.boxId, one.boxId, paid.boxId)
    standing(live, Seq(left), left, usd.box, one)
    val again = new Buyer(live)
    again.pass(excluded = Set(one.boxId))
    (again.bought, again.sold) shouldBe ((Vector.empty, Vector.empty))
    spending(live, left, one.boxId -> one.ergoTree, paid.boxId -> paid.ergoTree)
    standing(live, Seq(left), left)
    again.pass(excluded = Set(one.boxId))
    again.bought shouldBe empty
    again.sold.loneElement.spentIds shouldBe Set(a.box.boxId, left.boxId)
  }

  "Purchases with the wallet's ERG" should "go past worthless boxes from one pass to the next" in world() { w =>
    import ZcFixtures.{bytes, longs}
    val junk = "de" * 32
    val (a, usd, one) = (dex(w, 11, tokenA), dex(w, 13, SigUsd), forSaleIn(w, 1, SigUsd, 3000L, tokenA -> 6000L))
    // Each sells for 10 ERG against 1, to a seller nobody disclosed
    val lots = (1 to 250).map { i =>
      val in = UTXO(ZcContracts.script(sigmafi.zc.ZcKind.LotAuction, Some(ZcMarket.Erg)).contract, 2 * MinBox,
        Seq(work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(junk), 10000L)),
        Seq(bytes("ab" * 32), longs(Erg, Erg, H - 10L, H + 100L, H + 500L, 2000000L)), Some(H - 100)).toInput(w.ctx, org.ergoplatform.sdk.ErgoId.create(f"d4$i%062x"), 0)
      ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, 0)
    }
    val live = new Live(w, (Seq(a.box, usd.box, dex(w, 14, junk).box, one) ++ lots).map(_ -> (H - 90)): _*)
    standing(live, Nil)
    val b = new Buyer(live)
    b.pass()
    b.bought shouldBe empty
    b.pass()
    b.bought.loneElement.spentIds should contain(one.boxId)
  }
}
