package stats

import configs.ZcConfig
import node.model.IndexedBox
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.doAnswer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.ZcMarket
import transactions.batching.tracking.ScriptedChain

import scala.concurrent.ExecutionContext
import scala.util.Success

/**
 * The fill history over a scripted chain: a new bond from an order, a resale priced from the bond terms the replay
 * learned, a hand-made bond refused, a reorg undoing a fill, and an index that stays off until configured.
 */
class ZcFillsSpec extends AnyFlatSpec with Matchers {

  import transactions.batching.sigmafi.zc.ZcFixtures._
  import transactions.batching.sigmafi.zc.ZcMarketFixtures._

  private val start = H + 1
  private val inline: ExecutionContext = ExecutionContext.fromExecutor((r: Runnable) => r.run())
  private val zc = ZcConfig(enabled = true, 1000, fillsFromHeight = start)
  private val asset = id(30)
  private val askId = id(32)

  /** A chain to `H + 3`: the fill of order `asset` at `H + 1`, a resale of its unit at `H + 2`. */
  private def chain(): ScriptedChain = {
    val c = new ScriptedChain
    c.extend(H - 5, H + 3)
    c.indexed = H + 3
    c.block(H + 1, nodeTx("f1" * 32, Seq(asset, id(900)),
      Seq(wallet(id(33), assets = Seq(asset -> 1L)), oracleBond(id(31), asset, start = H + 1L), wallet(id(34)))))
    c.block(H + 2, nodeTx("f2" * 32, Seq(askId, id(901)),
      Seq(box(id(35), party(3), 1000000000L, Seq.empty, regs(bytes(askId), long(1L))), wallet(id(36), assets = Seq(asset -> 1L)))))
    val boxes = Map(asset -> oracleOrder(asset), askId -> ask(askId, asset, 1L, Erg, 1L))
    doAnswer(inv => Success(boxes.get(inv.getArgument[String](0)).map(b =>
      IndexedBox(b, "x", H, 1L, Some("aa" * 32), Some(H + 1)))))
      .when(c.api).indexedBoxById(anyString())
    c
  }

  private def index(c: ScriptedChain, settings: ZcConfig = zc): ZcFills =
    new ZcFills(settings, () => ZcFillStore.inMemory(settings), () => c.api, inline, enabled = true)

  "The fill history" should "record a new bond, then a resale priced from the bond it learned" in {
    val c = chain()
    val f = index(c)
    f.tick()
    f.standing.status shouldBe "ready"
    f.standing.indexedTo shouldBe Some(H + 3)
    val fills = f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills
    fills.map(x => (x.kind, x.height, x.via)) shouldBe Seq(("resale", H + 2, "wallet"), ("new", H + 1, "wallet"))
    val bond = fills.find(_.kind == "new").get
    (bond.cost, bond.face, bond.bondId, bond.maturity) shouldBe ((Erg, 1050000000L, asset, 1749600L))
    bond.yieldBps shouldBe transactions.batching.sigmafi.zc.ZcPricing.yieldBps(BigInt(1050000000L), BigInt(Erg), 1749600L - (H + 1))
    val resale = fills.find(_.kind == "resale").get
    (resale.id, resale.sourceId, resale.cost, resale.face) shouldBe ((s"${"f2" * 32}:0", askId, Erg, 1050000000L))
  }

  it should "refuse a bond whose INPUTS(0) was not an order" in {
    val c = chain()
    doAnswer(_ => Success(None)).when(c.api).indexedBoxById(anyString())
    val f = index(c)
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills shouldBe empty
  }

  it should "reject a spoofed ask fill created by a seller cancelling their own ask to themselves" in {
    val c = new ScriptedChain
    c.extend(H - 5, H + 3)
    c.indexed = H + 3
    c.block(H + 1, nodeTx("f1" * 32, Seq(asset, id(900)),
      Seq(wallet(id(33), assets = Seq(asset -> 1L)), oracleBond(id(31), asset, start = H + 1L), wallet(id(34)))))
    // 1. Seller (party(3)) cancels askId directly to themselves while emitting a fake payout tag (askId, 1L)
    c.block(H + 2, nodeTx("f9" * 32, Seq(askId, id(909)),
      Seq(box(id(35), party(3), 5000000000L, Seq(asset -> 1L), regs(bytes(askId), long(1L))))))
    // 2. Seller co-spends a seller-script box (cancel branch), EVEN WITH var 0 = 0 AND full ask price paid,
    //    routing the ask token to another wallet (party(8)) — must still be rejected as a seller cancel!
    val ask2 = id(37)
    val sellerAuthBox = box(id(910), party(3), Erg, Seq.empty, node.model.NodeRegisters.empty)
    val var0Zero = Map("0" -> int(0).toHex)
    val spoofWithVar0 = node.model.NodeTransaction("fa" * 32,
      Seq(node.model.NodeInput(ask2, node.model.NodeSpendingProof("", var0Zero)),
        node.model.NodeInput(sellerAuthBox.boxId, node.model.NodeSpendingProof("", Map.empty))),
      Seq.empty,
      Seq(box(id(38), party(3), Erg, Seq.empty, regs(bytes(ask2), long(1L)), txId = "fa" * 32, index = 0),
        wallet(id(39), n = 8, assets = Seq(asset -> 1L)).copy(transactionId = "fa" * 32, index = 1)))
    c.block(H + 3, spoofWithVar0)
    val boxes = Map(asset -> oracleOrder(asset), askId -> ask(askId, asset, 1L, Erg, 1L),
      ask2 -> ask(ask2, asset, 1L, Erg, 1L), sellerAuthBox.boxId -> sellerAuthBox)
    doAnswer(inv => Success(boxes.get(inv.getArgument[String](0)).map(b =>
      IndexedBox(b, "x", H, 1L, Some("aa" * 32), Some(H + 1)))))
      .when(c.api).indexedBoxById(anyString())
    val f = index(c)
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills.map(_.kind) shouldBe Seq("new")
  }

  it should "reject an expired ask refund tagged with R5 and memoize per-tx box lookups" in {
    val c = new ScriptedChain
    c.extend(H - 5, H + 5)
    c.indexed = H + 5
    c.block(H + 1, nodeTx("f1" * 32, Seq(asset, id(900)),
      Seq(wallet(id(33), assets = Seq(asset -> 1L)), oracleBond(id(31), asset, start = H + 1L), wallet(id(34)))))
    // Expired ask (expiry = H + 2): spent at height H + 3 on the permissionless expiry-refund branch with R5 = 1L,
    // returning tokens to seller while a parallel input transfers 1 unit of `asset` outside the seller script.
    val expiredAskId = id(38)
    val expiredAsk = box(expiredAskId, tree(sigmafi.zc.ZcKind.SaleOrder), 3000000L, Seq(asset -> 1L),
      regs(bytes(hashOf(party(3))), longs(1000000L, 1L, 1L, H + 2L)))
    val parallelIn = box(id(911), party(7), Erg, Seq(asset -> 1L), node.model.NodeRegisters.empty)
    val var0Zero = Map("0" -> int(0).toHex)
    val expiredRefundSpoof = node.model.NodeTransaction("fb" * 32,
      Seq(node.model.NodeInput(expiredAskId, node.model.NodeSpendingProof("", var0Zero)),
        node.model.NodeInput(parallelIn.boxId, node.model.NodeSpendingProof("", Map.empty))),
      Seq.empty,
      Seq(
        box(id(39), party(3), 1000000L, Seq(asset -> 1L), regs(bytes(expiredAskId), long(1L)), txId = "fb" * 32, index = 0),
        wallet(id(40), n = 8, assets = Seq(asset -> 1L)).copy(transactionId = "fb" * 32, index = 1)))
    c.block(H + 3, expiredRefundSpoof)
    // Repeated tagged outputs for the same ask in a single tx must look up the ask box at most once (memoized).
    val multiTagAskId = id(41)
    val multiTagAsk = ask(multiTagAskId, asset, 1L, Erg, 1L)
    val fillerIn = box(id(912), party(7), Erg, Seq.empty, node.model.NodeRegisters.empty)
    val multiTagTx = node.model.NodeTransaction("fc" * 32,
      Seq(node.model.NodeInput(multiTagAskId, node.model.NodeSpendingProof("", Map.empty)),
        node.model.NodeInput(fillerIn.boxId, node.model.NodeSpendingProof("", Map.empty))),
      Seq.empty,
      Seq(
        box(id(42), party(9), 1000000L, Seq.empty, regs(bytes(multiTagAskId), long(1L)), txId = "fc" * 32, index = 0),
        box(id(43), party(9), 1000000L, Seq.empty, regs(bytes(multiTagAskId), long(1L)), txId = "fc" * 32, index = 1),
        box(id(44), party(9), 1000000L, Seq.empty, regs(bytes(multiTagAskId), long(1L)), txId = "fc" * 32, index = 2)))
    c.block(H + 4, multiTagTx)

    val boxes = Map(asset -> oracleOrder(asset), expiredAskId -> expiredAsk, parallelIn.boxId -> parallelIn,
      multiTagAskId -> multiTagAsk, fillerIn.boxId -> fillerIn)
    val lookupCounts = new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicInteger]()
    doAnswer { inv =>
      val bid = inv.getArgument[String](0)
      lookupCounts.computeIfAbsent(bid, _ => new java.util.concurrent.atomic.AtomicInteger(0)).incrementAndGet()
      Success(boxes.get(bid).map(b => IndexedBox(b, "x", H, 1L, Some("aa" * 32), Some(H + 1))))
    }.when(c.api).indexedBoxById(anyString())

    val f = index(c)
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills.map(_.kind) shouldBe Seq("new")
    // Local checks rejected both txs before sellerCancel, and multiTagAskId was looked up once across all 3 tagged outputs.
    lookupCounts.get(multiTagAskId).get() shouldBe 1
    Option(lookupCounts.get(fillerIn.boxId)).map(_.get()).getOrElse(0) shouldBe 0
    Option(lookupCounts.get(parallelIn.boxId)).map(_.get()).getOrElse(0) shouldBe 0
  }

  it should "not advance the cursor when indexedBoxById fails transiently" in {
    val c = chain()
    doAnswer(_ => scala.util.Failure(new RuntimeException("node busy"))).when(c.api).indexedBoxById(anyString())
    val f = index(c)
    f.tick()
    f.standing.status shouldBe "unavailable"
    f.standing.indexedTo shouldBe None
  }

  it should "undo a fill the canonical chain drops" in {
    val c = chain()
    val f = index(c)
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills should have size 2
    // Another block at H + 2 without the resale, and the chain grows past it
    c.extend(H + 2, H + 4, branch = 1)
    c.indexed = H + 4
    f.tick()
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills.map(_.kind) shouldBe Seq("new")
    f.standing.indexedTo shouldBe Some(H + 4)
  }

  /** Testnet runs the mainnet start height: the history waits, then starts once the chain reaches it. */
  it should "wait, rather than fail, on a chain not yet at its start height" in {
    val c = chain()
    val f = index(c, zc.copy(fillsFromHeight = H + 10))
    f.tick()
    f.standing.status shouldBe "loading"
    c.sliceReads.get shouldBe 0

    c.extend(H + 4, H + 12)
    c.indexed = H + 12
    f.tick()
    f.standing.status shouldBe "ready"
    f.standing.indexedTo shouldBe Some(H + 12)
  }

  it should "stay off, reading nothing, until a start height is set" in {
    val c = chain()
    val f = index(c, zc.copy(fillsFromHeight = 0))
    f.tick()
    f.standing.status shouldBe "not-configured"
    c.sliceReads.get shouldBe 0
  }

  it should "prune fills older than fillsRetentionDays while preserving live bond facts for later resales" in {
    // 1 day retention = 720 blocks; bond created at H + 1 matures at 1749600 (well past cutoff)
    val retention = 1
    val c = new ScriptedChain
    val end = H + ZcFills.BlocksPerDay + ZcFills.RollbackBuffer + 20
    c.extend(H - 5, end)
    c.indexed = end
    c.block(H + 1, nodeTx("f1" * 32, Seq(asset, id(900)),
      Seq(wallet(id(33), assets = Seq(asset -> 1L)), oracleBond(id(31), asset, start = H + 1L), wallet(id(34)))))
    // A resale past the retention cutoff must still price from the preserved live BondFacts
    val resaleHeight = H + ZcFills.BlocksPerDay + 50
    c.block(resaleHeight, nodeTx("f2" * 32, Seq(askId, id(901)),
      Seq(box(id(35), party(3), 1000000000L, Seq.empty, regs(bytes(askId), long(1L))), wallet(id(36), assets = Seq(asset -> 1L)))))
    val boxes = Map(asset -> oracleOrder(asset), askId -> ask(askId, asset, 1L, Erg, 1L))
    doAnswer(inv => Success(boxes.get(inv.getArgument[String](0)).map(b =>
      IndexedBox(b, "x", H, 1L, Some("aa" * 32), Some(H + 1)))))
      .when(c.api).indexedBoxById(anyString())

    val settings = zc.copy(fillsRetentionDays = retention)
    val db = ZcFillStore.inMemory(settings)
    val f = new ZcFills(settings, () => db, () => c.api, inline, enabled = true, blocksPerCycle = 1000)
    f.tick()
    f.standing.status shouldBe "ready"
    // Old fill at H + 1 was pruned, recent resale at resaleHeight stays, and live bond facts stayed intact!
    val fills = f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills
    fills.map(x => (x.kind, x.height)) shouldBe Seq(("resale", resaleHeight))
    db.hasBlock(H + 1) shouldBe false
    db.hasBlock(end) shouldBe true
    db.bond(asset) shouldBe defined

    // Once pruning advances past a bond's maturity, both the matured bond fact and its shares are cleaned up
    val maturedAsset = id(40)
    val maturedShare = id(41)
    val liveAsset = id(42)
    val liveShare = id(43)
    val cleanChain = new ScriptedChain
    cleanChain.extend(100, 1000)
    val cleanDb = ZcFillStore.inMemory(settings)
    cleanDb.initialize(100, cleanChain.header(100).id)
    cleanDb.append(cleanChain.header(101), ZcFills.BlockFills(
      Vector.empty,
      Map(maturedAsset -> ZcFills.BondFacts("erg", Erg, maturity = 150L),
        liveAsset -> ZcFills.BondFacts("erg", Erg, maturity = 5000L)),
      Map(maturedShare -> (maturedAsset -> 10L), liveShare -> (liveAsset -> 10L))))
    cleanDb.append(cleanChain.header(1000), ZcFills.BlockFills(Vector.empty, Map.empty, Map.empty))
    cleanDb.prune(cutoffHeight = 200)
    cleanDb.hasBlock(101) shouldBe false
    cleanDb.bond(maturedAsset) shouldBe None
    cleanDb.share(maturedShare) shouldBe None
    cleanDb.bond(liveAsset) shouldBe defined
    cleanDb.share(liveShare) shouldBe defined
  }

  it should "keep fills forever when fillsRetentionDays is 0 and preserve store identity across retention changes" in {
    val c = new ScriptedChain
    val end = H + ZcFills.BlocksPerDay + ZcFills.RollbackBuffer + 20
    c.extend(H - 5, end)
    c.indexed = end
    c.block(H + 1, nodeTx("f1" * 32, Seq(asset, id(900)),
      Seq(wallet(id(33), assets = Seq(asset -> 1L)), oracleBond(id(31), asset, start = H + 1L), wallet(id(34)))))
    val boxes = Map(asset -> oracleOrder(asset))
    doAnswer(inv => Success(boxes.get(inv.getArgument[String](0)).map(b =>
      IndexedBox(b, "x", H, 1L, Some("aa" * 32), Some(H + 1)))))
      .when(c.api).indexedBoxById(anyString())

    val forever = zc.copy(fillsRetentionDays = 0)
    val db = ZcFillStore.inMemory(forever)
    val f = new ZcFills(forever, () => db, () => c.api, inline, enabled = true, blocksPerCycle = 1000)
    f.tick()
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills.map(_.height) shouldBe Seq(H + 1)
    db.hasBlock(H + 1) shouldBe true

    // Changing fillsRetentionDays must not alter store identity (no wipe & re-replay)
    ZcFillStore.identity(forever) shouldBe ZcFillStore.identity(zc.copy(fillsRetentionDays = 1460))
  }

  it should "preserve cursor and history on header read failures, lagging node index, and unverified reorg anchors" in {
    val c = chain()
    val db = ZcFillStore.inMemory(zc)
    val f = new ZcFills(zc, () => db, () => c.api, inline, enabled = true)
    f.tick()
    f.standing.status shouldBe "ready"
    f.standing.indexedTo shouldBe Some(H + 3)
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills should have size 2

    // Transient header read failure must mark stale without rolling back a single block
    doAnswer(_ => scala.util.Failure(new RuntimeException("node timeout"))).when(c.api).chainSlice(any(), any())
    f.tick()
    f.standing.status shouldBe "stale"
    f.standing.indexedTo shouldBe Some(H + 3)
    db.cursor.map(_._1) shouldBe Some(H + 3)
    f.fills(ZcMarket.Erg, 0, None, None, None, 50).fills should have size 2

    // A lagging indexedHeight must also preserve cursor and fills without rolling back
    val c2 = chain()
    val db2 = ZcFillStore.inMemory(zc)
    val f2 = new ZcFills(zc, () => db2, () => c2.api, inline, enabled = true)
    f2.tick()
    f2.standing.indexedTo shouldBe Some(H + 3)
    c2.indexed = H + 1
    f2.tick()
    f2.standing.status shouldBe "stale"
    db2.cursor.map(_._1) shouldBe Some(H + 3)
    f2.fills(ZcMarket.Erg, 0, None, None, None, 50).fills should have size 2

    // A deep reorg where the replacement anchor read fails must not clear the store first
    val c3 = chain()
    c3.extend(H + 1, H + 3, branch = 1)
    val origChain = c3.api
    val failingAnchor = org.mockito.Mockito.mock(classOf[node.NodeApi])
    org.mockito.Mockito.when(failingAnchor.indexedHeight()).thenAnswer(_ => origChain.indexedHeight())
    org.mockito.Mockito.when(failingAnchor.chainSlice(any(), any())).thenAnswer { inv =>
      val from = inv.getArgument[Option[Int]](0)
      val to = inv.getArgument[Option[Int]](1)
      if (to.contains(start - 1)) scala.util.Failure(new RuntimeException("anchor unreachable"))
      else origChain.chainSlice(from, to)
    }
    val db3NoUndo = new ZcFillStore(Some(new storage.InMemoryKeyValueStore()), ZcFillStore.identity(zc))
    db3NoUndo.append(c3.header(H + 1), ZcFills.BlockFills(
      Vector(ZcFill("tx:0", "aa" * 32, H + 1, 0L, "ERG", "new", "wallet", None, asset, asset, 100L, Erg, Erg, Some(100L), 200L, None)),
      Map.empty, Map.empty))
    db3NoUndo.initialize(H + 3, "ff" * 32) // H + 3 has no block/ undo record and disagrees with canonical header
    val f3c = new ZcFills(zc, () => db3NoUndo, () => failingAnchor, inline, enabled = true)
    f3c.tick()
    f3c.standing.status shouldBe "unavailable"
    db3NoUndo.cursor shouldBe Some((H + 3, "ff" * 32))
    db3NoUndo.fillsPage(0, _ => true, None, 50)._1 should have size 1
  }

  it should "avoid idle full-prefix scans, advance persisted prune cursors, and page fills from ordered storage" in {
    val backing = new storage.InMemoryKeyValueStore()
    val fullScans = new java.util.concurrent.atomic.AtomicInteger(0)
    val rangeScans = new java.util.concurrent.atomic.AtomicInteger(0)
    val trackedStore = new storage.KeyValueStore {
      override def path = backing.path
      override def backend = backing.backend
      override def get(k: Array[Byte]) = backing.get(k)
      override def scanPrefix(p: Array[Byte]) = { fullScans.incrementAndGet(); backing.scanPrefix(p) }
      override def scanKeys(p: Array[Byte]) = { fullScans.incrementAndGet(); backing.scanKeys(p) }
      override def scanKeysRange(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) = {
        rangeScans.incrementAndGet(); backing.scanKeysRange(p, s, e, l)
      }
      override def scanPrefixRange(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) = {
        rangeScans.incrementAndGet(); backing.scanPrefixRange(p, s, e, l)
      }
      override def scanPrefixReverse(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) = {
        rangeScans.incrementAndGet(); backing.scanPrefixReverse(p, s, e, l)
      }
      override def write(ms: Seq[storage.KeyValueMutation], d: storage.WriteDurability) = backing.write(ms, d)
      override def readSnapshot[A](f: storage.KeyValueReadView => Either[storage.StoreError, A]) = backing.readSnapshot(f)
      override def close() = backing.close()
    }
    val c = chain()
    val settings = zc.copy(fillsRetentionDays = 1)
    val db = new ZcFillStore(Some(trackedStore), ZcFillStore.identity(settings))
    val f = new ZcFills(settings, () => db, () => c.api, inline, enabled = true)
    f.tick()
    fullScans.get() shouldBe 0

    // Caught-up idle ticks must not invoke prune scans repeatedly
    val scansAfterCatchup = rangeScans.get()
    (1 to 5).foreach(_ => f.tick())
    rangeScans.get() shouldBe scansAfterCatchup
    fullScans.get() shouldBe 0

    // Bounded reverse paging with opaque cursor and scan limit
    val p1 = f.fills(ZcMarket.Erg, 0, None, None, None, 1)
    p1.fills.map(_.kind) shouldBe Seq("resale")
    p1.next shouldBe defined
    val p2 = f.fills(ZcMarket.Erg, 0, None, None, p1.next, 1)
    p2.fills.map(_.kind) shouldBe Seq("new")
    p2.next shouldBe None
    fullScans.get() shouldBe 0
    an[IllegalArgumentException] should be thrownBy f.fills(ZcMarket.Erg, 0, None, None, Some("not-a-cursor"), 10)

    // Persisted seek cursor sweeps matured bonds across multiple bounded pruneStep calls
    val bonds = (1 to 6).map(i => id(50 + i) -> ZcFills.BondFacts("ERG", Erg, maturity = if (i <= 3) 10L else 9999999L)).toMap
    db.append(c.header(H + 3).copy(height = H + 4, id = "ab" * 32, parentId = c.header(H + 3).id),
      ZcFills.BlockFills(Vector.empty, bonds, Map.empty))
    val step1 = db.pruneStep(cutoffHeight = H, limit = 2)
    step1.more shouldBe true
    val step2 = db.pruneStep(cutoffHeight = H, limit = 2)
    val step3 = db.pruneStep(cutoffHeight = H, limit = 2)
    val step4 = db.pruneStep(cutoffHeight = H, limit = 2)
    step4.more shouldBe false
    (1 to 3).foreach(i => db.bond(id(50 + i)) shouldBe None)
    (4 to 6).foreach(i => db.bond(id(50 + i)) shouldBe defined)
    fullScans.get() shouldBe 0
  }

  it should "skip completed bond/share prefixes during backlogs and throttle live fact sweeps to FactSweepInterval" in {
    val backing = new storage.InMemoryKeyValueStore()
    val bondScans = new java.util.concurrent.atomic.AtomicInteger(0)
    val shareScans = new java.util.concurrent.atomic.AtomicInteger(0)
    val trackedStore = new storage.KeyValueStore {
      override def path = backing.path
      override def backend = backing.backend
      override def get(k: Array[Byte]) = backing.get(k)
      override def scanPrefix(p: Array[Byte]) = backing.scanPrefix(p)
      override def scanKeys(p: Array[Byte]) = backing.scanKeys(p)
      override def scanKeysRange(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) = backing.scanKeysRange(p, s, e, l)
      override def scanPrefixRange(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) = {
        val prefix = new String(p, java.nio.charset.StandardCharsets.UTF_8)
        if (prefix == "bond/") bondScans.incrementAndGet()
        else if (prefix == "share/") shareScans.incrementAndGet()
        backing.scanPrefixRange(p, s, e, l)
      }
      override def scanPrefixReverse(p: Array[Byte], s: Array[Byte], e: Boolean, l: Int) =
        backing.scanPrefixReverse(p, s, e, l)
      override def write(ms: Seq[storage.KeyValueMutation], d: storage.WriteDurability) = backing.write(ms, d)
      override def readSnapshot[A](f: storage.KeyValueReadView => Either[storage.StoreError, A]) = backing.readSnapshot(f)
      override def close() = backing.close()
    }

    val db = new ZcFillStore(Some(trackedStore), ZcFillStore.identity(zc))
    val c = new ScriptedChain
    c.extend(H, H)
    val baseHeader = c.header(H)
    val start = H
    db.initialize(start, "aa" * 32)
    val liveBond = id(70)
    val soonMaturingBond = id(71)
    val soonMaturingShare = id(72)
    val baseCutoff = start + 6
    val maturityHeight = baseCutoff + ZcFills.FactSweepInterval - 10
    var parent = "aa" * 32
    // Append 6 old blocks (creating a 3-step block/ backlog at limit = 2) plus a long-dated bond and a bond maturing
    // before the next FactSweepInterval sweep.
    (1 to 6).foreach { i =>
      val h = start + i
      val hid = f"b$i%063x"
      val facts = if (i == 1)
        ZcFills.BlockFills(Vector.empty,
          Map(liveBond -> ZcFills.BondFacts("ERG", Erg, maturity = 9999999L),
            soonMaturingBond -> ZcFills.BondFacts("ERG", Erg, maturity = maturityHeight.toLong)),
          Map(soonMaturingShare -> (soonMaturingBond -> 100L)))
      else ZcFills.BlockFills(Vector.empty, Map.empty, Map.empty)
      db.append(baseHeader.copy(id = hid, height = h, timestamp = 1000L + i, parentId = parent), facts)
      parent = hid
    }
    // Advance cursor far enough ahead of RollbackBuffer so cutoffHeight governs maxPrune
    val tipH = baseCutoff + ZcFills.FactSweepInterval + ZcFills.RollbackBuffer + 20
    db.append(baseHeader.copy(id = "cc" * 32, height = tipH, timestamp = 2000L, parentId = parent),
      ZcFills.BlockFills(Vector.empty, Map.empty, Map.empty))

    // Step 1 scans bond/ (2 entries == limit, so 1 more step) and share/ (1 entry < limit, so share/ finishes on step 1)
    val s1 = db.pruneStep(cutoffHeight = baseCutoff + 1, limit = 2)
    s1.more shouldBe true
    bondScans.get() shouldBe 1
    shareScans.get() shouldBe 1

    // Step 2 finishes bond/ (0 remaining) while skipping completed share/; block/ backlog still has more
    val s2 = db.pruneStep(cutoffHeight = baseCutoff + 1, limit = 2)
    s2.more shouldBe true
    bondScans.get() shouldBe 2
    shareScans.get() shouldBe 1

    // Step 3 drains the remaining block/ backlog while skipping BOTH completed bond/ and share/ prefixes!
    val s3 = db.pruneStep(cutoffHeight = baseCutoff + 1, limit = 2)
    s3.more shouldBe false
    bondScans.get() shouldBe 2
    shareScans.get() shouldBe 1

    // Subsequent blocks within FactSweepInterval must NOT re-scan live bonds/shares on every block
    (2 to 15).foreach { d =>
      db.pruneStep(cutoffHeight = baseCutoff + d, limit = 2).more shouldBe false
    }
    bondScans.get() shouldBe 2
    shareScans.get() shouldBe 1
    db.bond(liveBond) shouldBe defined
    db.bond(soonMaturingBond) shouldBe defined
    db.share(soonMaturingShare) shouldBe defined

    // Once maxPrune advances by FactSweepInterval, a new sweep runs and deletes the now-matured bond & dead share
    var res = db.pruneStep(cutoffHeight = baseCutoff + 1 + ZcFills.FactSweepInterval, limit = 2)
    while (res.more) {
      res = db.pruneStep(cutoffHeight = baseCutoff + 1 + ZcFills.FactSweepInterval, limit = 2)
    }
    bondScans.get() should be > 2
    shareScans.get() should be > 1
    db.bond(liveBond) shouldBe defined
    db.bond(soonMaturingBond) shouldBe None
    db.share(soonMaturingShare) shouldBe None
  }

  it should "page and prune fills cleanly on the pure-Java IQ80 LevelDB backend" in {
    val dir = java.nio.file.Files.createTempDirectory("lithos-zc-fills-iq80-")
    val kv = storage.TestIq80Store.open(dir)
    try {
      val c = chain()
      val settings = zc.copy(fillsRetentionDays = 1)
      val db = new ZcFillStore(Some(kv), ZcFillStore.identity(settings))
      val f = new ZcFills(settings, () => db, () => c.api, inline, enabled = true)
      f.tick()
      f.standing.status shouldBe "ready"

      // Newest-first paging with cursor across heights
      val p1 = f.fills(ZcMarket.Erg, 0, None, None, None, 1)
      p1.fills.map(x => (x.kind, x.height)) shouldBe Seq(("resale", H + 2))
      p1.next shouldBe defined
      val p2 = f.fills(ZcMarket.Erg, 0, None, None, p1.next, 1)
      p2.fills.map(x => (x.kind, x.height)) shouldBe Seq(("new", H + 1))
      p2.next shouldBe None

      // fromHeight lower bound excludes older fill
      f.fills(ZcMarket.Erg, H + 2, None, None, None, 10).fills.map(_.height) shouldBe Seq(H + 2)

      // Pruning older fills works with forward-only range seeks on IQ80
      db.append(c.header(H + 3).copy(height = H + ZcFills.RollbackBuffer + 10, id = "bc" * 32, parentId = c.header(H + 3).id),
        ZcFills.BlockFills(Vector.empty, Map.empty, Map.empty))
      db.pruneStep(cutoffHeight = H + 2, limit = 10)
      f.fills(ZcMarket.Erg, 0, None, None, None, 10).fills.map(_.height) shouldBe Seq(H + 2)
    } finally {
      kv.close()
      val paths = java.nio.file.Files.walk(dir)
      try scala.collection.JavaConverters.asScalaIteratorConverter(paths.iterator()).asScala.toVector
        .sortBy(_.getNameCount).reverse.foreach(java.nio.file.Files.deleteIfExists)
      finally paths.close()
    }
  }
}
