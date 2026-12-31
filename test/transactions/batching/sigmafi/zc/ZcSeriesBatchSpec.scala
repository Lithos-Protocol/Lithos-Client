package transactions.batching.sigmafi.zc

import configs.{SigmaFiBatchingConfig, ZcConfig}
import mutations.NodeWallet
import node.model.{IndexedBox, IndexedTransaction, NodeBox}
import org.ergoplatform.appkit.Parameters
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcExpression, ZcKind, ZcMarket}
import support.FakeNodeContext
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.CandidateBudget
import work.lithos.mutations.UTXO

import scala.concurrent.ExecutionContext
import scala.util.Success

/**
 * The work of series pools, planned by the batcher from a book and signed, so the pinned pool, slot, order and rule contracts
 * accept every transaction here. Each scene is a set of real boxes, and a later one can start from what an earlier build left.
 */
class ZcSeriesBatchSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement {

  import ZcBatchTransactions._
  import ZcFixtures._

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val H = 1900000
  private val Fee = 5000000L

  /** Deposits open for 5,000 blocks more, unless `more` says otherwise. */
  private def world(more: Vector[Long] => Vector[Long] = identity, markets: Seq[ZcMarket] = ZcMarket.withOracle)
                   (f: ZcSeriesWorld => Unit): Unit = markets.foreach { m =>
    client.execute { ctx => withClue(s"$m: ")(f(new ZcSeriesWorld(ctx, wallet, m, H, t => more(t.updated(6, H + 5000L))))) }
  }

  /** The boxes standing before a build, and every box spent before it that proves a token's origin. */
  private case class Scene(w: ZcSeriesWorld, boxes: Vector[NodeBox], spent: Map[String, NodeBox], landing: Int = H, price: Long = 500000000L,
                           settings: SigmaFiBatchingConfig = SigmaFiBatchingConfig.Default, unknownScripts: Set[String] = Set.empty) {

    def build(broadcast: Boolean = false, reads: Int = 1000, held: Set[String] = Set.empty,
              oracleUsable: Boolean = true, room: CandidateBudget = CandidateBudget.Unbounded): ZcBatchBuild = {
      val built = ZcBatchPlanner.build(w.ctx, wallet, book, resolver, settings,
        signingHeight = if (broadcast) landing - 1 else landing, minerFee = if (broadcast) Parameters.MinFee else 0L, feeTo = wallet.contract,
        slots = 40, allowance = room, deadline = None, oracleUsable = oracleUsable,
        broadcastWait = if (broadcast) Some(0) else None, resolverReads = reads, heldPools = held)
      (boxes ++ outputs(built)).foreach(b => seen += b.boxId -> b)
      built
    }

    lazy val book: ZcBook = w.book(landing - 1, w.oracle(landing - 3, price), boxes: _*)
    /** A resolver that knows nothing yet, over a node holding these boxes. */
    def resolver: ZcResolver = {
      val chain = new ScriptedChain
      val trees = Seq(w.seller, w.lender).map(_.ergoTreeHex)
      doAnswer(inv => {
        val id = inv.getArgument[String](0)
        Success(boxes.find(_.transactionId == id).map(b => IndexedTransaction(id, Seq.empty, Seq.empty,
          (if (unknownScripts(b.boxId)) Nil else trees).map(t => IndexedBox(b.copy(ergoTree = t), "", H - 90, 1L)), H - 90, 1, "", 0L, 0, 0L, 100)))
      }).when(chain.api).indexedTransactionById(anyString())
      doAnswer(inv => Success(spent.get(inv.getArgument[String](0)).map(w.spent))).when(chain.api).indexedBoxById(anyString())
      new ZcResolver(() => chain.api, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    }

    private def outputs(b: ZcBatchBuild): Vector[NodeBox] = b.txs.flatMap { case (tx, _) =>
      (0 until tx.signed.getOutputsToSpend.size).map(i => nodeBoxOf(tx.signed.getOutputsToSpend.get(i), tx.txId, i)) }

    /** What the chain holds once `b` is mined and `blocks` more pass. */
    def after(b: ZcBatchBuild, blocks: Int = 1): Scene = {
      val made = outputs(b).filter(o => ZcBoxes.read(o).isDefined)
      val gone = b.txs.flatMap(_._1.spentIds).toSet
      val all = boxes ++ made
      copy(boxes = all.filterNot(x => gone(x.boxId)), spent = spent ++ all.filter(x => gone(x.boxId)).map(x => x.boxId -> x),
        landing = landing + blocks)
    }
    def at(height: Int): Scene = copy(landing = height)
    def add(more: NodeBox*): Scene = copy(boxes = boxes ++ more)
    def reads[A](pick: PartialFunction[ZcRecord, A]): Vector[A] = boxes.flatMap(ZcBoxes.read(_)).collect(pick)
    def pool: ZcSeriesPool = reads { case p: ZcSeriesPool => p }.loneElement
  }

  private def scene(w: ZcSeriesWorld, boxes: NodeBox*): Scene = Scene(w, boxes.toVector, Map(w.units -> w.minting))
  private def kinds(b: ZcBatchBuild): Seq[String] = b.txs.map(_._1.kind)
  /**
   * The build, none of whose work a contract refused: the client's own rules decide what is tried. The statistics count each
   * step at exactly what it paid.
   */
  private def clean(b: ZcBatchBuild): ZcBatchBuild = {
    b.failedIds shouldBe empty
    b.txs.map(_._1).filter(tx => tx.kind.startsWith("sigmafi-zc-series")).foreach(tx => withClue(s"${tx.kind} counted: ")(
      _root_.stats.ZcCounted(tx, seen.get, wallet.contract.ergoTreeHex) shouldBe (if (tx.fees == 0L) Seq.empty else Seq((tx.fees, true)))))
    b
  }
  /** Every box a scene or a build here held, by id. */
  private val seen = scala.collection.concurrent.TrieMap.empty[String, NodeBox]

  /** A resting order by the lender: action 0 deposits, 1 and 2 redeem. */
  private def resting(w: ZcSeriesWorld, action: Long, amount: Long, minimum: Long = 0L, fee: Long = Fee, expiry: Long = H + 60000L,
                      nano: Long = 100000000L, owner: Option[String] = None): NodeBox = {
    val p = ZcBoxes.read(w.pool(Seq.empty)).collect { case p: ZcSeriesPool => p }.get
    w.seeded(ZcSeriesTransactions.restingOrder(p, action, amount, if (action == 0L && w.erg) amount else if (action == 0L) nano else 0L,
      minimum, fee, expiry, owner.getOrElse(w.lenderHash)))
  }

  /** An order for `principal` over the pool's own term, repaid with `pct`% on it, on $`usd` of SigUSD and `nano` nanoERG. */
  private def order(w: ZcSeriesWorld, principal: Long, pct: Long = 20, usd: Long = 100000L, nano: Long = 0L, expiry: Long = H + 4000L): NodeBox = {
    val repayment = principal * (100 + pct) / 100
    w.seeded(UTXO(w.script(ZcKind.Order), Fee + w.MinBox + nano, if (usd == 0L) Nil else Seq(w.tok(w.SigUsd, usd)),
      Seq(longs(repayment, if (w.erg) principal else 0L, if (w.erg) repayment else w.MinBox, w.maturity.toLong, expiry, Fee, 0L, 15000L, 60L),
        tokens((if (w.erg) Nil else Seq(w.SigUsd -> principal)): _*), bytes(w.sellerHash), bytes(expr(ZcExpression.OracleLiquidation)))))
  }

  private def money(w: ZcSeriesWorld, erg: Long, usd: Long): Long = if (w.erg) erg else usd

  /** `l`'s slot once pulled, selling a token nobody here buys. */
  private def onSale(w: ZcSeriesWorld, l: SeriesLoan): NodeBox = {
    val cash = w.pulled(l)
    w.seeded(UTXO(w.script(ZcKind.SeriesSlot), cash.value, Seq(w.tok(w.marker, 1L), w.tok(Junk, 5L)),
      (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(cash.additionalRegisters.get(i).get))))
  }
  private val Junk = "77" * 32

  // ─── the whole life of a series ──────────────────────────────────────────

  "A series" should "be minted, lend, lose a borrower, pay its holders and close, each step by the batcher alone" in world() { w =>
    val nano = 500000000L
    val request = w.seeded(UTXO(w.script(ZcKind.SeriesMint), if (w.erg) w.seed + 2 * w.MinBox + Fee else nano + Fee + w.MinBox,
      w.tok("cd" * 32, Long.MaxValue) +: w.money(w.seed), metadata.map(bytes) ++
        Seq(bytes(w.sellerHash + w.rules.policy + w.rules.pricing + w.rules.settlement),
          longs(Seq(Fee, if (w.erg) 0L else nano) ++ w.terms: _*), bytesList(metadata: _*))))
    val s0 = Scene(w, Vector(request), Map.empty)
    val minted = clean(s0.build())
    kinds(minted) shouldBe Seq(KindSeriesMint)
    val s1 = s0.after(minted)
    (s1.pool.unitId, s1.pool.supply, s1.pool.cash) shouldBe ((request.boxId, w.supply, w.seed))

    // The pool is its own mint's, so the next build lends from it to an order no offer takes
    val s2 = s1.add(order(w, money(w, 2 * Erg, 4000L), usd = 0L, nano = money(w, 6 * Erg, 40 * Erg)))
    val lent = clean(s2.build())
    kinds(lent) shouldBe Seq(KindSeriesLend)
    val s3 = s2.after(lent)
    (s3.pool.loans, s3.pool.principal) shouldBe ((1L, money(w, 2 * Erg, 4000L)))
    s3.reads { case s: ZcSeriesSlot => s }.loneElement.holding shouldBe true

    // Nobody repays. The bond is ERG alone: enough of it is the lender's in ERG, and in SigUSD it goes on sale.
    val s4 = s3.at(w.maturity)
    val split = clean(s4.build())
    kinds(split) shouldBe Seq(KindPack)
    val s5 = s4.after(split)
    if (w.erg) {
      // Pulled and swept in one build
      val settled = clean(s5.build())
      kinds(settled) shouldBe Seq(KindSeriesPull, KindSeriesSweep)
      settled.txs(1)._2 shouldBe Seq(settled.txs.head._1.txId)
      val s6 = s5.after(settled)
      (s6.pool.empty, s6.pool.cash > w.seed) shouldBe ((true, true))

      // Everyone leaves: the last order out ends the series and takes what rounding left
      val s7 = s6.add((1 to 3).map(i => seededUnits(w, s6.pool, if (i == 3) w.supply - 2 * (w.supply / 3) else w.supply / 3)): _*)
      val ended = clean(s7.build())
      kinds(ended) shouldBe Seq(KindSeriesFill)
      ended.txs.loneElement._1.signed.getOutputsToSpend.size shouldBe 4
      s7.after(ended).reads { case p: ZcSeriesPool => p } shouldBe empty
    } else {
      // Nobody buys. At 110% the pool takes what is left into its own auction, and after that for nothing.
      clean(s5.build()).txs shouldBe empty
      kinds(clean(s5.at(w.maturity + 91).build())) shouldBe empty
      val down = clean(s5.at(w.maturity + 92).build())
      kinds(down) shouldBe Seq(KindSeriesPull)
      val s6 = s5.at(w.maturity + 92).after(down)
      val slot = s6.reads { case s: ZcSeriesSlot => s }.loneElement
      (slot.auctioning, slot.left, slot.heldAtStart, slot.start) shouldBe ((true, ZcSalePricing.Whole, 0L, w.maturity + 92L))
      kinds(clean(s6.at(w.maturity + 92 + 179).build())) shouldBe empty
      val cleared = clean(s6.at(w.maturity + 92 + 180).build())
      kinds(cleared) shouldBe Seq(KindSeriesClear, KindSeriesSweep)
      s6.after(cleared).pool.empty shouldBe true
    }
  }

  private def seededUnits(w: ZcSeriesWorld, p: ZcSeriesPool, units: Long): NodeBox =
    w.seeded(ZcSeriesTransactions.restingOrder(p, 1L, units, 0L, 0L, Fee, w.maturity + 9000L, w.lenderHash))

  // ─── lending ─────────────────────────────────────────────────────────────

  "A pool" should "lend to the order paying most over its minimum first, and again on the pool that leaves" in world() { w =>
    val (poor, rich) = (order(w, money(w, Erg, 2000L), pct = 10), order(w, money(w, Erg, 2000L), pct = 20))
    val s = scene(w, w.pool(Seq.empty), poor, rich)
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesLend, KindSeriesLend)
    built.txs.head._1.spentIds should contain(rich.boxId)
    built.txs(1)._2 shouldBe Seq(built.txs.head._1.txId)
    s.after(built).pool.loans shouldBe 2L
  }

  it should "leave an order to a lend offer that takes it" in world() { w =>
    val offer = w.offer(if (w.erg) 100 * Erg else 100000L)
    val built = clean(scene(w, w.pool(Seq.empty), offer, order(w, money(w, Erg, 2000L))).build())
    kinds(built) shouldBe Seq(KindMatchOrder)
  }

  it should "refuse an order paying under its rate, one of another maturity, and one its cap or its oracle does not allow" in world() { w =>
    val pool = w.pool(Seq.empty)
    val good = order(w, money(w, Erg, 2000L))
    def lends(s: Scene): Boolean = kinds(clean(s.build())).contains(KindSeriesLend)
    lends(scene(w, pool, good)) shouldBe true
    lends(scene(w, pool, order(w, money(w, Erg, 2000L), pct = 0))) shouldBe false
    lends(scene(w, pool, w.order(money(w, Erg, 2000L)))) shouldBe false
    lends(scene(w, pool, order(w, money(w, w.seed, w.seed), usd = 2000000L))) shouldBe false
    // $20 of collateral for about $2.40 of debt at the going price, and for $24 at a tenth of it
    lends(scene(w, pool, order(w, money(w, Erg, 2000L), usd = 100L))) shouldBe false
  }

  it should "buy a live bond's unit from an ask, naming the borrower for whoever settles it" in world() { w =>
    val (principal, asset) = (money(w, Erg, 2000L), order(w, money(w, Erg, 2000L)))
    val loan = w.loan(asset.boxId, face = principal * 12 / 10)
    val ask = w.ask(principal * 101 / 100, amount = 1L, token = asset.boxId)
    val s = Scene(w, Vector(w.pool(Seq.empty), loan.bond, ask), Map(w.units -> w.minting, asset.boxId -> asset))
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesLend)
    val slot = s.after(built).reads { case x: ZcSeriesSlot => x }.loneElement
    (slot.asset, slot.price, slot.borrowerHash) shouldBe ((Some(asset.boxId), principal * 101 / 100, w.sellerHash))
    val named = built.txs.head._1.signed.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.inputs.head
      .spendingProof.extension.values.contains(ZcUserTransactions.DisclosureVar)
    // The borrower is also the seller here, whom the payout shows
    named shouldBe false
  }

  it should "do nothing for a pool no mint made, or one on rules this client does not know" in world() { w =>
    val s = scene(w, w.pool(Seq.empty), order(w, money(w, Erg, 2000L)), resting(w, 0L, money(w, Erg, 2000L)))
    kinds(clean(s.build())) should contain(KindSeriesLend)
    clean(s.copy(spent = Map.empty).build()).txs shouldBe empty
    val odd = w.rules.copy(pricing = "ab" * 32)
    val other = Scene(w, Vector(w.pool(Seq.empty, rules = odd), order(w, money(w, Erg, 2000L)), resting(w, 0L, money(w, Erg, 2000L))),
      Map(w.units -> w.minting.copy(additionalRegisters = w.request(rules = odd).additionalRegisters)))
    clean(other.build()).txs shouldBe empty
    clean(s.copy(settings = SigmaFiBatchingConfig.Default.copy(seriesEnabled = false)).build()).txs shouldBe empty
  }

  // ─── loans that ended ────────────────────────────────────────────────────

  /** `l`'s settlement as a repayment leaves it, or with `more` tokens as a default does. */
  private def settlement(w: ZcSeriesWorld, l: SeriesLoan, liquidated: Boolean, currency: Long, more: Seq[(String, Long)] = Nil): NodeBox =
    w.seeded(UTXO(sigmafi.zc.ZcContracts.script(ZcKind.BondVault, None).contract, if (w.erg) currency else 50000000L * (if (liquidated) 0 else 1) + w.MinBox,
      Seq(w.tok(l.asset, 2L)) ++ w.money(currency) ++ more.map { case (t, n) => w.tok(t, n) }, Seq(bytes(l.bond.boxId), byte(if (liquidated) 1 else 0))))

  "Loans that ended" should "be swept once repaid, pulled once a default is cash, and sold once it is not" in world() { w =>
    val Seq(repaid, cash, tokens) = Seq("11", "22", "33").map(b => w.loan(b * 32))
    val s = scene(w, w.pool(Seq(repaid, cash, tokens)), repaid.slot, cash.slot, tokens.slot, settlement(w, repaid, liquidated = false, repaid.face),
      settlement(w, cash, liquidated = true, cash.face * 11 / 10), settlement(w, tokens, liquidated = true, if (w.erg) w.MinBox else 0L, Seq(Junk -> 5L)))
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesPull, KindSeriesPull, KindSeriesSweep)
    // All of what a default brings is the pool's
    built.txs.map(_._1).filter(_.kind == KindSeriesPull).map(_.signed.getOutputsToSpend.size) shouldBe Seq(2, 2)
    val next = s.after(built)
    (next.pool.loans, next.reads { case x: ZcSeriesSlot => x.state }) shouldBe ((1L, Vector(1.toByte)))
    next.pool.cash shouldBe w.seed + repaid.face + cash.face * 11 / 10 + (if (w.erg) 4 * w.MinBox else 0L)
  }

  it should "be left alone while the loan is live, and swept apart from one that cannot be" in world() { w =>
    val Seq(live, repaid) = Seq("11", "22").map(b => w.loan(b * 32))
    val s = scene(w, w.pool(Seq(live, repaid)), live.slot, live.bond, repaid.slot, settlement(w, repaid, liquidated = false, repaid.face))
    kinds(clean(s.build())) shouldBe Seq(KindSeriesSweep)
    // A slot whose terms say another price than the pool counted cannot return, and keeps no honest one
    val bad = w.loan("44" * 32)
    val forged = bad.copy(price = live.price)
    val both = scene(w, w.pool(Seq(repaid, forged)), repaid.slot, w.loan("44" * 32, face = Long.MaxValue / 1000).slot,
      settlement(w, repaid, liquidated = false, repaid.face), settlement(w, bad, liquidated = false, bad.face))
    val built = both.build()
    kinds(built) shouldBe Seq(KindSeriesSweep)
    built.txs.head._1.spentIds should contain(repaid.slot.boxId)
  }

  it should "be pulled from a sale once its price is down to the debt, and by nobody before" in world() { w =>
    val loan = w.loan("11" * 32)
    def built(since: Long, wait: Boolean = false): ZcBatchBuild = {
      val sale = new ZcSaleWorld(w.ctx, wallet, H).loan(w.market, loan.face, w.MinBox, Seq(Junk -> 500L) ++ w.market.tokenId.map(_ -> 100L), since,
        asset = loan.asset)
      scene(w, w.pool(Seq(loan)), loan.slot, sale.record.box).build(broadcast = wait)
    }
    kinds(clean(built(91L))) shouldBe empty
    val pulled = clean(built(92L))
    kinds(pulled) shouldBe Seq(KindSeriesPull)
    kinds(clean(built(92L, wait = true))) shouldBe empty
    kinds(clean(built(93L, wait = true))) shouldBe Seq(KindSeriesPull)
  }

  it should "clear a lot of nothing but ERG that waited in the auction, unpaid, in this miner's own block alone" in world(markets = Seq(ZcMarket.Erg)) { w =>
    val loan = w.loan("11" * 32)
    def lot(since: Long) = new ZcSaleWorld(w.ctx, wallet, H).slot(w.market, loan.face, loan.face * 9 / 10, Nil, since).record
    // The slot of this series and loan, holding 90% of what it repays
    def waiting(since: Long) = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), lot(since).box.value, Seq(w.tok(w.marker, 1L)),
      (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(lot(since).box.additionalRegisters.get(i).get).asInstanceOf[org.ergoplatform.appkit.ErgoValue[_]])
        .updated(3, bytes(w.units + w.sellerHash + w.rules.settlement))
        .updated(4, longs(ZcBoxes.read(loan.slot).collect { case x: ZcSeriesSlot => x }.get.terms.updated(9, H - since): _*))))
    clean(scene(w, w.pool(Seq(loan)), waiting(179L)).build()).txs shouldBe empty
    val s = scene(w, w.pool(Seq(loan)), waiting(180L))
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesClear, KindSeriesSweep)
    built.txs.head._1.feeBox shouldBe None
    s.after(built).pool.empty shouldBe true
    clean(s.build(broadcast = true)).txs shouldBe empty
  }

  it should "clear tokens nobody bought beside work that pays for their box, and by themselves where the lot's own ERG does" in world() { w =>
    val loan = w.loan("11" * 32)
    val sales = new ZcSaleWorld(w.ctx, wallet, H)
    def free(erg: Long, since: Long = 180L): NodeBox = {
      val made = sales.slot(w.market, loan.face, erg, Seq(Junk -> 5L), since).record.box
      w.seeded(UTXO(w.script(ZcKind.SeriesSlot), made.value, Seq(w.tok(w.marker, 1L), w.tok(Junk, 5L)),
        (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(made.additionalRegisters.get(i).get).asInstanceOf[org.ergoplatform.appkit.ErgoValue[_]])
          .updated(3, bytes(w.units + w.sellerHash + w.rules.settlement))
          .updated(4, longs(ZcBoxes.read(loan.slot).collect { case x: ZcSeriesSlot => x }.get.terms.updated(9, H - since): _*))))
    }
    val expired = resting(w, 0L, money(w, Erg, 2000L), expiry = H.toLong)
    val alone = scene(w, w.pool(Seq(loan)), free(w.MinBox))
    // An ERG pool keeps the lot's ERG, so the box for its tokens is paid for by something else
    kinds(clean(alone.build())) shouldBe (if (w.erg) Seq.empty else Seq(KindPack))
    val beside = clean(alone.add(expired).build())
    kinds(beside).head shouldBe KindPack
    beside.txs.head._1.spentIds should contain(expired.boxId)
    val next = alone.add(expired).after(beside)
    next.reads { case x: ZcSeriesSlot => x }.forall(_.ready) shouldBe true
    val kept = (0 until beside.txs.head._1.signed.getOutputsToSpend.size).map(beside.txs.head._1.signed.getOutputsToSpend.get)
      .find(o => o.getTokens.size > 0 && o.getTokens.get(0).getId.toString == Junk).get
    (kept.getErgoTree.bytesHex, kept.getTokens.get(0).getValue) shouldBe ((wallet.contract.ergoTreeHex, 5L))
    // Not while anything is still asked for them
    kinds(clean(scene(w, w.pool(Seq(loan)), free(w.MinBox, since = 179L), expired).build())) shouldBe Seq(KindPack)
    clean(scene(w, w.pool(Seq(loan)), free(w.MinBox, since = 179L), expired).build()).txs.head._1.spentIds shouldBe Set(expired.boxId)
  }


  /** `loan`'s slot of `w`'s series, or one of no series made by hand, whose lot of `tokens` nobody bought and which is free since 180 blocks. */
  private def unsold(w: ZcSeriesWorld, loan: SeriesLoan, tokens: Seq[(String, Long)] = Seq(Junk -> 5L), forged: Option[(Int, Long)] = None): NodeBox = {
    val made = new ZcSaleWorld(w.ctx, wallet, H).slot(w.market, loan.face, w.MinBox, tokens, 180L).record.box
    val terms = ZcBoxes.read(loan.slot).collect { case x: ZcSeriesSlot => x }.get.terms.updated(9, H - 180L)
    w.seeded(UTXO(w.script(ZcKind.SeriesSlot), made.value, w.tok(forged.fold(w.marker)(f => f"${f._1}%064x"), 1L) +: tokens.map(t => w.tok(t._1, t._2)),
      (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(made.additionalRegisters.get(i).get).asInstanceOf[org.ergoplatform.appkit.ErgoValue[_]])
        .updated(3, bytes(w.units + w.sellerHash + w.rules.settlement)).updated(4, longs(forged.fold(terms)(f => terms.updated(3, f._2)): _*))))
  }

  it should "clear as many worthless lots as the work beside them carries, and never one of a position made by hand" in world() { w =>
    val loans = (1 to 6).map(i => w.loan(f"$i%02x" * 32))
    val expired = resting(w, 0L, money(w, Erg, 2000L), expiry = H.toLong)
    val lots = loans.map(unsold(w, _))
    def taken(work: NodeBox, more: NodeBox*): Set[String] = {
      val built = scene(w, (w.pool(loans) +: work +: (lots ++ more)): _*).build()
      // The statistics count what the pack brought, less what the lots' boxes cost
      val pack = built.txs.map(_._1).filter(_.kind == KindPack).loneElement
      _root_.stats.ZcCounted(pack, seen.get, wallet.contract.ergoTreeHex).map(_._1).sum shouldBe pack.fees
      built.txs.flatMap(_._1.spentIds).toSet
    }
    // An ERG pool keeps the lot's ERG, so each lot costs a box, and the fee of 0.005 ERG has to leave one for itself
    val honest = lots.map(_.boxId).toSet
    (taken(expired) & honest) should have size (if (w.erg) 4 else 6)
    // A default that is divided at once pays more, and makes two boxes ahead of theirs
    val due = w.seeded(UTXO(sigmafi.zc.ZcContracts.script(ZcKind.Bond, Some(ZcMarket.Erg)).contract, 3 * Erg + 50000000L, Seq(w.tok("ce" * 32, 2L)),
      Seq(bytes("ce" * 32), bytes(w.sellerHash), longs(2 * Erg, Erg, 2 * Erg, H - 5L, H - 1000L, 5000000L, 0L), tokens(),
        bytes(expr(ZcExpression.AuctionLiquidation)), longs(50000000L, H - 1000L, H - 5L))))
    taken(due) & honest shouldBe honest
    // Anyone can make a slot of these terms, and one whose funding would cost 100 ERG. Neither is taken, nor keeps the others waiting
    val forged = Seq(unsold(w, loans.head, forged = Some(901 -> 100 * Erg)), unsold(w, loans.head, Seq("ab" * 32 -> 5L), Some(902 -> 2000000L)))
    (taken(expired, forged: _*) & honest) should have size (if (w.erg) 4 else 6)
    taken(expired, forged: _*) & forged.map(_.boxId).toSet shouldBe empty
  }

  it should "find room for a worthless lot when there is work enough to fill every pack" in world(markets = Seq(ZcMarket.Erg)) { w =>
    val loan = w.loan("11" * 32)
    val expired = (1 to 20).map(i => resting(w, 0L, 2 * Erg + i, expiry = H.toLong))
    val lot = unsold(w, loan)
    val built = clean(scene(w, (w.pool(Seq(loan)) +: lot +: expired): _*).build())
    built.txs.map(_._1).filter(_.kind == KindPack).flatMap(_.spentIds) should contain allElementsOf (lot +: expired).map(_.boxId)
  }


  // ─── resting orders ──────────────────────────────────────────────────────

  "Resting deposits" should "all fill at one price, best fee first, and wait while a default is unswept" in world() { w =>
    val orders = (1 to 14).map(i => resting(w, 0L, money(w, Erg, 2000L) * i, fee = 3000000L + i, nano = Erg))
    val s = scene(w, w.pool(Seq.empty) +: orders: _*)
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesFill, KindSeriesFill)
    built.txs.map(_._1.spentIds.size) shouldBe Seq(13, 3)
    built.txs.head._1.spentIds should not contain orders.head.boxId
    val pool = s.after(built).pool
    pool.cash shouldBe w.seed + money(w, Erg, 2000L) * 105
    // An empty pool sells units at what the seed paid
    pool.supply shouldBe w.supply + money(w, Erg, 2000L) * 105 * (if (w.erg) 1L else 1000000L)

    val lost = w.loan("11" * 32)
    val hurt = scene(w, Seq(w.pool(Seq(lost)), onSale(w, lost)) ++ orders: _*)
    kinds(clean(hurt.build())) should not contain KindSeriesFill
    // Nor does one fill while a loan the pool counts is not to be found
    kinds(clean(scene(w, w.pool(Seq(lost)) +: orders: _*).build())) should not contain KindSeriesFill
    kinds(clean(scene(w, Seq(w.pool(Seq(lost)), lost.slot, lost.bond) ++ orders: _*).build())) should contain(KindSeriesFill)
  }

  it should "stop at the cutoff, at its own expiry, and under the units its owner asks" in world() { w =>
    def fills(o: NodeBox, landing: Int = H): Boolean = kinds(clean(scene(w, w.pool(Seq.empty), o).at(landing).build())).contains(KindSeriesFill)
    val amount = money(w, Erg, 2000L)
    val units = amount * (if (w.erg) 1L else 1000000L)
    fills(resting(w, 0L, amount), H + 4999) shouldBe true
    fills(resting(w, 0L, amount), H + 5000) shouldBe false
    fills(resting(w, 0L, amount, expiry = H + 1L)) shouldBe true
    kinds(clean(scene(w, w.pool(Seq.empty), resting(w, 0L, amount, expiry = H)).build())) shouldBe Seq(KindPack)
    fills(resting(w, 0L, amount, minimum = units)) shouldBe true
    fills(resting(w, 0L, amount, minimum = units + 1L)) shouldBe false
  }

  it should "not be crowded out by orders that name a high fee and can never fill" in world(markets = Seq(ZcMarket.Erg)) { w =>
    val honest = resting(w, 0L, 2 * Erg)
    // Each names an owner of its own, so looking one up would cost a read the honest order needs
    val crowd = (1 to 250).map(i => resting(w, 0L, 2 * Erg, minimum = Long.MaxValue - i, fee = Fee + i, owner = Some(f"$i%064x")))
    val built = clean(scene(w, Seq(w.pool(Seq.empty), honest) ++ crowd: _*).build(reads = 20))
    built.txs.loneElement._1.spentIds should contain(honest.boxId)
  }

  it should "wait while a live loan holds less than it repays, though nothing can liquidate it yet" in world() { w =>
    val deposit = resting(w, 0L, money(w, 2 * Erg, 4000L))
    def fills(cover: Long, age: Long = 60L, oracleUsable: Boolean = true): Boolean = {
      val loan = w.loan("11" * 32, cover = cover, age = age)
      kinds(clean(scene(w, w.pool(Seq(loan)), loan.slot, loan.bond, deposit).build(oracleUsable = oracleUsable))).contains(KindSeriesFill)
    }
    // Refreshes compete, or the oracle is older than the bond allows: neither lets the bond be liquidated
    fills(cover = 9999L, oracleUsable = false) shouldBe false
    fills(cover = 9999L, age = 2L) shouldBe false
    fills(cover = 10000L, oracleUsable = false) shouldBe true
    fills(cover = 10000L, age = 2L) shouldBe true
  }

  "A pool someone is moving themself" should "be left to them, and one another batcher moves be taken over" in world(markets = Seq(ZcMarket.Erg)) { w =>
    import state.synchronization.CompleteMempool.MempoolTx
    import node.model.{NodeInput, NodeSpendingProof, NodeTransaction}
    val (pool, order, own) = (w.pool(Seq.empty), resting(w, 0L, 2 * Erg), w.seeded(UTXO(wallet.contract, Erg)))
    val (moved, again) = (w.pool(Seq.empty), w.pool(Seq.empty))
    def tx(id: String, in: Seq[NodeBox], out: NodeBox) =
      MempoolTx(id * 32, NodeTransaction(id * 32, in.map(b => NodeInput(b.boxId, NodeSpendingProof.empty)), Seq.empty, Seq(out)), 100)
    val book = w.book(H - 1, w.oracle(H - 3), pool, order)
    def held(txs: MempoolTx*): Set[String] = {
      val spenders = txs.flatMap(t => t.body.inputs.map(_.boxId -> t)).groupBy(_._1).map { case (k, v) => k -> v.map(_._2).toVector }
      ZcSeriesPlanner.movedByHand(book, spenders, txs.flatMap(t => t.body.outputs.map(_.boxId -> t)).toMap)
    }
    held() shouldBe empty
    held(tx("a1", Seq(pool, order), moved)) shouldBe empty
    held(tx("a2", Seq(pool, own), moved)) shouldBe Set(pool.boxId)
    // A deposit on top of a batcher's fill would be lost with it
    held(tx("a1", Seq(pool, order), moved), tx("a3", Seq(moved, own), again)) shouldBe Set(pool.boxId)
    kinds(clean(scene(w, pool, order).build(held = Set(pool.boxId)))) shouldBe empty
    kinds(clean(scene(w, pool, order).build())) shouldBe Seq(KindSeriesFill)
  }

  "Redemptions" should "wait for maturity and for every loan, unless they ask to leave early" in world() { w =>
    val loan = w.loan("11" * 32)
    val (patient, early) = (resting(w, 1L, w.supply / 4), resting(w, 2L, w.supply / 4, minimum = 1L))
    val s = scene(w, w.pool(Seq(loan)), onSale(w, loan), patient, early)
    kinds(clean(s.at(w.maturity - 1).build())) shouldBe empty
    val built = clean(s.at(w.maturity).build())
    kinds(built) shouldBe Seq(KindSeriesFill)
    built.txs.head._1.spentIds should (contain(early.boxId) and not contain patient.boxId)
    clean(scene(w, w.pool(Seq.empty), patient, early).at(w.maturity).build()).txs.loneElement._1.spentIds.size shouldBe 3
  }

  it should "never take the last unit while a loan is unswept" in world() { w =>
    val loan = w.loan("11" * 32)
    val (half, rest) = (resting(w, 2L, w.supply / 2, minimum = 1L, fee = Fee + 1L), resting(w, 2L, w.supply - w.supply / 2, minimum = 1L))
    val built = clean(scene(w, w.pool(Seq(loan)), onSale(w, loan), half, rest).at(w.maturity).build())
    built.txs.loneElement._1.spentIds should (contain(half.boxId) and not contain rest.boxId)
  }

  // ─── cycles ──────────────────────────────────────────────────────────────

  private val Cycle = 25000L
  private val Window = 720L
  private val renewing: Vector[Long] => Vector[Long] = _.updated(27, Cycle).updated(28, Window)

  "A renewing pool" should "open its window at maturity, start the next cycle after it, and lend again at once" in world(renewing) { w =>
    val s = scene(w, w.pool(Seq.empty))
    clean(s.at(w.maturity - 1).build()).txs shouldBe empty
    val opened = clean(s.at(w.maturity).build())
    kinds(opened) shouldBe Seq(KindSeriesRenew)
    val s1 = s.at(w.maturity).after(opened)
    val end = s1.pool.terms.windowEnd
    end shouldBe w.maturity + Window
    clean(s1.at(end.toInt - 1).build()).txs shouldBe empty
    // A deposit that rested past the old cutoff fills in the new cycle, in the same block
    val waiting = resting(w, 0L, money(w, Erg, 2000L), expiry = end + 5000L)
    val started = clean(s1.add(waiting).at(end.toInt).build())
    kinds(started) shouldBe Seq(KindSeriesRenew, KindSeriesFill)
    val next = s1.add(waiting).at(end.toInt).after(started).pool
    (next.terms.maturity, next.terms.cutoff, next.terms.windowEnd) shouldBe ((w.maturity + Cycle, H + 5000L + Cycle, 0L))
    ZcSeries.originRefusal(next, Some(ZcOrigin.of(ZcBoxes.read(w.minting).get, "ab" * 32, Some(H)))) shouldBe None
  }

  it should "fill the redemptions that wait before it starts a cycle, and start none past one it cannot place yet" in world(renewing) { w =>
    val leaving = resting(w, 1L, w.supply / 4)
    val open = w.pool(Seq.empty, terms = w.terms.updated(29, w.maturity + Window))
    val s = scene(w, open, leaving).at((w.maturity + Window).toInt)
    kinds(clean(s.build())) shouldBe Seq(KindSeriesFill, KindSeriesRenew)
    // With reads for the pool's mint alone, its owner's script is not looked up yet: the cycle waits for it
    kinds(clean(s.build(reads = 1))) shouldBe empty
    // Its owner's script is nowhere to be found: nobody can fill it, and it holds up no one
    kinds(s.copy(unknownScripts = Set(leaving.boxId)).build()) shouldBe Seq(KindSeriesRenew)
  }

  it should "not renew with less than its smallest loan or fewer units than the renewal minimum (SF-02)" in world(t => renewing(t).updated(7, 400000000L)) { w =>
    val (few, enough) = (if (w.erg) 399999999L else 399999999L, if (w.erg) 400000000L + Fee else 400000000L)
    kinds(clean(scene(w, w.pool(Seq.empty, cash = few)).at(w.maturity).build())) shouldBe empty
    kinds(clean(scene(w, w.pool(Seq.empty, cash = enough)).at(w.maturity).build())) shouldBe Seq(KindSeriesRenew)
    // Supply boundary on both OPEN and NEXT CYCLE
    def withSupply(units: Long, terms: Seq[Long] = w.terms) =
      w.pool(Seq.empty, cash = enough, terms = terms, circulating = units)
    val minUnits = ZcSeriesMath.minRenewalUnits(w.market)
    kinds(clean(scene(w, withSupply(minUnits - 1L)).at(w.maturity).build())) shouldBe empty
    kinds(clean(scene(w, withSupply(minUnits)).at(w.maturity).build())) shouldBe Seq(KindSeriesRenew)
    val openTerms = w.terms.updated(29, w.maturity + Window)
    kinds(clean(scene(w, withSupply(minUnits - 1L, openTerms)).at((w.maturity + Window).toInt).build())) shouldBe empty
    kinds(clean(scene(w, withSupply(minUnits, openTerms)).at((w.maturity + Window).toInt).build())) shouldBe Seq(KindSeriesRenew)
  }

  // ─── refunds, refreshes, broadcasts ──────────────────────────────────────

  "Expired series orders" should "go back to their owners, protected ones by themselves" in world() { w =>
    val expired = Seq(resting(w, 0L, money(w, Erg, 2000L), expiry = H), resting(w, 1L, 1000000L, expiry = H - 5L))
    val guarded = w.seeded(UTXO(w.script(ZcKind.SeriesProtected), (if (w.erg) Erg else 100000000L) + Fee + w.MinBox, w.money(2000L), Seq(
      bytes(w.lenderHash), bytes(w.units + w.marker), longs(1L, Fee, 2000000L, H.toLong), bytes(""), longs(0L, 0L, 0L))))
    val built = clean(scene(w, guarded +: expired: _*).build())
    kinds(built).sorted shouldBe Seq(KindPack, KindSeriesRefund).sorted
    built.txs.map(_._1.fees).sum shouldBe 2 * Fee + 2000000L
  }

  "Boxes that disclose no script" should "keep no honest mint or refund from its place, whatever they pay" in world(markets = Seq(ZcMarket.Erg)) { w =>
    def request(owner: String, fee: Long, n: Int): NodeBox = w.seeded(UTXO(w.script(ZcKind.SeriesMint), w.seed + 2 * w.MinBox + fee,
      Seq(w.tok(f"$n%064x", Long.MaxValue)), metadata.map(bytes) ++ Seq(bytes(owner + w.rules.policy + w.rules.pricing + w.rules.settlement),
        longs(Seq(fee, 0L) ++ w.terms: _*), bytesList(metadata: _*))))
    def guarded(owner: String, fee: Long): NodeBox = w.seeded(UTXO(w.script(ZcKind.SeriesProtected), 20000000L, Seq.empty, Seq(
      bytes(owner), bytes(w.units + w.marker), longs(1L, Fee, fee, H.toLong), bytes(""), longs(0L, 0L, 0L))))
    val n = 2 * ZcSeriesPlanner.MaxRequests
    val (mint, refund) = (request(w.sellerHash, Fee, 900), guarded(w.lenderHash, 2000000L))
    val crowd = (1 to n).flatMap(i => Seq(request("ef" * 32, Fee + 1L, 900 + i), guarded("ef" * 32, 3000000L)))
    val built = clean(Scene(w, (mint +: refund +: crowd).toVector, Map.empty).build())
    built.txs.flatMap(_._1.spentIds) should contain theSameElementsAs Seq(mint.boxId, refund.boxId)
  }

  "An old pool and its slots" should "be made again unchanged, and a pool past the storage-rent age left alone" in world() { w =>
    val loan = w.loan("11" * 32)
    val made = H - 525601
    val old = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), loan.slot.value + 20000000L, loan.slot.assets.map(a => w.tok(a.tokenId, a.amount)),
      (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(loan.slot.additionalRegisters.get(i).get))), made)
    val s = scene(w, w.pool(Seq(loan), at = made), old, loan.bond)
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesRefresh, KindSeriesRefresh)
    built.txs.map(_._1.fees) shouldBe Seq(10000000L, 10000000L)
    clean(scene(w, w.pool(Seq.empty, at = H - 1051200), resting(w, 0L, money(w, Erg, 2000L))).build()).txs shouldBe empty
    kinds(clean(scene(w, w.pool(Seq.empty, at = H - 1051199), resting(w, 0L, money(w, Erg, 2000L))).build())) should contain(KindSeriesFill)
  }

  "A broadcast" should "run the same chain at the tip, each step paying its own miner fee" in world() { w =>
    val repaid = w.loan("11" * 32)
    val s = scene(w, w.pool(Seq(repaid)), repaid.slot, settlement(w, repaid, liquidated = false, repaid.face),
      resting(w, 0L, money(w, Erg, 2000L)), order(w, money(w, Erg, 2000L)))
    val built = clean(s.build(broadcast = true))
    kinds(built) shouldBe Seq(KindSeriesSweep, KindSeriesFill, KindSeriesLend)
    built.txs.sliding(2).foreach { case Seq((a, _), (_, parents)) => parents shouldBe Seq(a.txId) }
    built.txs.foreach { case (tx, _) => tx.feeBox.get.value shouldBe tx.fees - Parameters.MinFee }
    // The deposit is quoted eight blocks past the tip, so it still holds if it waits that long
    val fill = built.txs.map(_._1).find(_.kind == KindSeriesFill).get
    val vars = fill.signed.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.inputs(0).spendingProof.extension.values
    vars(5.toByte).value shouldBe H - 1 + 8
  }

  /** An order holding `n` tokens beside its SigUSD, which makes its loan larger, and paying more than [[order]]'s. */
  private def heavy(w: ZcSeriesWorld, n: Int): NodeBox = {
    val o = order(w, 2 * Erg, pct = 30)
    w.seeded(UTXO(w.script(ZcKind.Order), o.value + 20000000L, w.tok(w.SigUsd, 100000L) +: (1 to n).map(i => w.tok(f"${i + 100}%064x", 1L)),
      (4 to 7).map(r => org.ergoplatform.appkit.ErgoValue.fromHex(o.additionalRegisters.get(r).get))))
  }

  /** The kinds a plan over `s` signs, in order, when the build has room for those `fits` names alone. */
  private def signed(s: Scene)(fits: String => Boolean): Seq[String] = {
    val oracle = s.book.oracle.get
    val made = Seq.newBuilder[String]
    new ZcSeriesPlanner(s.w.ctx, wallet, ZcMarketBook.of(ZcView(s.book, None, 0L)), s.resolver, new ZcBudget(1000), ZcSeriesPlanner.Settings(10, 50),
      ZcSeriesPlanner.Build(H, 0L, wallet.contract, 2000000L, Some(oracle), _root_.transactions.batching.sigmafi.SigmaFiBoxes.input(oracle.box, s.w.ctx),
        claimed = _ => false, leftAlone = _ => false, waitCleared = _ => true, canContinue = () => true,
        record = (tx, _) => { made += tx.kind; fits(tx.kind) }, onFailure = () => fail("nothing here fails to sign"), fail = _ => ())).run()
    made.result()
  }

  "Loans that do not fit" should "keep no smaller one out, however many pay more" in world(markets = Seq(ZcMarket.Erg)) { w =>
    val small = order(w, Erg)
    def bytes(o: NodeBox): Long = scene(w, w.pool(Seq.empty), o).build().txs.loneElement._1.sizeBytes
    val room = CandidateBudget((bytes(small) + bytes(heavy(w, 25))) / 2, Long.MaxValue)
    val s = scene(w, Seq(w.pool(Seq.empty), small) ++ Seq.fill(20)(heavy(w, 25)): _*)
    clean(s.build(room = room)).txs.loneElement._1.spentIds should contain(small.boxId)
  }

  it should "be signed once for each size, and end the plan after a few sizes" in world(markets = Seq(ZcMarket.Erg)) { w =>
    signed(scene(w, w.pool(Seq.empty) +: Seq.fill(8)(heavy(w, 5)): _*))(_ => false).size shouldBe 1
    signed(scene(w, w.pool(Seq.empty) +: (1 to 20).map(heavy(w, _)): _*))(_ => false).size should (be > 1 and be <= ZcSeriesPlanner.MaxUnplaced)
  }

  it should "not stop the work of another pool" in world(markets = Seq(ZcMarket.Erg)) { w =>
    val second = w.request(at = H - 4000)
    val b = w.pool(Seq.empty, cash = 5 * Erg, series = second.boxId)
    val rests = w.seeded(ZcSeriesTransactions.restingOrder(ZcBoxes.read(b).collect { case p: ZcSeriesPool => p }.get, 0L, Erg, Erg, 0L, Fee, H + 60000L, w.lenderHash))
    val loans = (1 to 4).map(i => heavy(w, 5 * i))
    val s = Scene(w, (Seq(w.pool(Seq.empty), b, rests) ++ loans).toVector, Map(w.units -> w.minting, second.boxId -> second))
    val kinds = signed(s)(_ != KindSeriesLend)
    kinds.head shouldBe KindSeriesLend
    kinds should contain(KindSeriesFill)
  }

  it should "go on from what an unconfirmed one left, the pool with every loan it counts" in world() { w =>
    import state.synchronization.CompleteMempool.{MempoolTx, Snapshot}
    val s = scene(w, w.pool(Seq.empty), order(w, money(w, Erg, 2000L)))
    val lent = clean(s.build(broadcast = true)).txs.loneElement._1
    val deposit = resting(w, 0L, money(w, Erg, 2000L))
    val next = order(w, money(w, Erg, 2000L), pct = 25)
    val body = _root_.node.rest.NodeCodecs.transaction(new com.google.gson.JsonParser().parse(lent.signed.toJson(false)).getAsJsonObject)
    val placed = Seq(deposit, next).map(b => MempoolTx(b.transactionId, node.model.NodeTransaction(b.transactionId,
      Seq(node.model.NodeInput(b.transactionId, node.model.NodeSpendingProof.empty)), Seq.empty, Seq(b)), 300))
    val txs = (MempoolTx(body.id, body, 900) +: placed).toVector
    val snapshot = Snapshot(s.book.headerId, txs.map(_.id).toSet, txs.flatMap(_.body.inputs.map(_.boxId)).toSet, 0L, transactions = txs)
    val resolver = s.resolver
    resolver.learn(Map(w.sellerHash -> w.seller.ergoTreeHex, w.lenderHash -> w.lender.ergoTreeHex))
    val tips = ZcUnconfirmed.tips(s.book, ZcMempool.over(s.book, snapshot, None).get, snapshot, resolver, ZcUnconfirmed.Limits(64, 4), H - 1)
    val pool = ZcMarketBook.of(ZcView(tips, None, 0L)).pools(w.units).record
    pool.loans shouldBe 1L
    pool.boxId should not be s.pool.boxId
    val built = ZcBatchPlanner.build(w.ctx, wallet, tips, resolver, SigmaFiBatchingConfig.Default, H - 1, Parameters.MinFee, wallet.contract, 40,
      CandidateBudget.Unbounded, None, broadcastWait = Some(0), resolverReads = 1000)
    kinds(built) shouldBe Seq(KindSeriesFill, KindSeriesLend)
    built.txs.head._1.spentIds shouldBe Set(pool.boxId, deposit.boxId)
  }

  "Work on series" should "stay within its own number of transactions, and serve two pools side by side" in world() { w =>
    val second = w.request(at = H - 4000)
    val slotToken = w.marker
    val (a, b) = (w.pool(Seq.empty), w.pool(Seq.empty, series = second.boxId, slotToken = slotToken))
    val forB = { val p = ZcBoxes.read(b).collect { case p: ZcSeriesPool => p }.get
      w.seeded(ZcSeriesTransactions.restingOrder(p, 0L, money(w, Erg, 2000L), if (w.erg) money(w, Erg, 0L) else 100000000L, 0L, Fee, H + 60000L, w.lenderHash)) }
    val s = Scene(w, Vector(a, b, resting(w, 0L, money(w, Erg, 2000L)), forB), Map(w.units -> w.minting, second.boxId -> second))
    val built = clean(s.build())
    kinds(built) shouldBe Seq(KindSeriesFill, KindSeriesFill)
    built.txs.flatMap(_._2) shouldBe empty
    clean(s.copy(settings = SigmaFiBatchingConfig.Default.copy(maxSeriesTxsPerPass = 1)).build()).txs.size shouldBe 1
    clean(s.copy(settings = SigmaFiBatchingConfig.Default.copy(maxSeriesTracked = 1)).build()).txs.size shouldBe 1
  }
}
