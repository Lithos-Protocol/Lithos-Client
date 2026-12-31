package transactions.batching.sigmafi.zc

import configs.{SigmaFiBatchingConfig, ZcConfig}
import mutations.NodeWallet
import node.model.{IndexedBox, IndexedTransaction, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters, SignedTransaction}
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcKind, ZcMarket}
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.CandidateBudget
import work.lithos.mutations.Contract

import scala.concurrent.ExecutionContext
import scala.util.Success

/**
 * Lend offers buying units of series pools from ordinary asks. Every match here is planned by the batcher from a book and
 * signed, so the pinned offer and unit rule accept it; what must not match is planned from the same book with one thing changed.
 */
class ZcPooledUnitsSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement {

  import ZcFixtures._

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val H = 1900000
  private val markets = ZcMarket.withOracle

  private def world(m: ZcMarket)(f: ZcSeriesWorld => Unit): Unit = client.execute { ctx => withClue(s"$m: ")(f(new ZcSeriesWorld(ctx, wallet, m, H))) }

  /** Bond asset ids on both sides of `80`, in the order the unit rule reads them: as signed numbers. */
  private val assets = Seq("80", "c1", "ff", "01", "3a", "7f").map(_ + "5c" * 31)

  /** What anyone pays for all the units when `counted` repay: about 1.5% under it, some ten times the offers' 2% a year. */
  private def under(w: ZcSeriesWorld, counted: Seq[SeriesLoan]): Long = w.repays(counted) / 1000L * 985L
  private def rich(w: ZcSeriesWorld): Long = if (w.erg) 100 * Erg else 1000000L

  private def resolverFor(w: ZcSeriesWorld, boxes: Seq[NodeBox], mints: Map[String, IndexedBox],
                          chain: ScriptedChain, tracker: ZcTracker): ZcResolver = {
    val trees = Seq(w.seller, w.lender).map(_.ergoTreeHex)
    val byTx = boxes.map(b => b.transactionId -> b).toMap
    doAnswer(inv => Success(byTx.get(inv.getArgument[String](0)).map(b => IndexedTransaction(b.transactionId, Seq.empty, Seq.empty,
      trees.map(t => IndexedBox(b.copy(ergoTree = t), "", H - 90, 1L)), H - 90, 1, "", 0L, 0, 0L, 100))))
      .when(chain.api).indexedTransactionById(anyString())
    doAnswer(inv => Success(mints.get(inv.getArgument[String](0)))).when(chain.api).indexedBoxById(anyString())
    new ZcResolver(() => chain.api, tracker)
  }

  /** `r` over a tracker that scanned its boxes, so its resolver keeps the origins it looks up. */
  private def tracked(r: Run, boxes: Seq[NodeBox]): Run = {
    val chain = new ScriptedChain
    chain.extend(r.book.height - 40, r.book.height)
    chain.indexed = r.book.height
    chain.scans((boxes :+ r.oracle).map(b => LDNodeFixtures.indexed(b, r.book.height - 5)): _*)
    val tracker = new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    val resolver = resolverFor(r.w, boxes, Map(r.w.units -> r.w.spent(r.w.minting)), chain, tracker)
    tracker.poke()
    val until = System.currentTimeMillis() + 10000L
    // The view is published after the book, and the resolver keeps origins against the view
    while (tracker.view.isEmpty && System.currentTimeMillis() < until) Thread.sleep(10L)
    r.copy(book = tracker.book.get, resolver = resolver)
  }

  private case class Run(w: ZcSeriesWorld, book: ZcBook, resolver: ZcResolver, oracle: NodeBox, landing: Int) {
    /** The block's own work at `landing`, or with `broadcast` what is signed at the tip before it. */
    def build(excluded: Set[String] = Set.empty, broadcast: Boolean = false, pre: Option[ZcPrecomputedMatches] = None): ZcBatchBuild =
      ZcBatchPlanner.build(w.ctx, wallet, book, resolver, SigmaFiBatchingConfig.Default,
        signingHeight = if (broadcast) landing - 1 else landing, minerFee = if (broadcast) Parameters.MinFee else 0L,
        feeTo = wallet.contract, slots = 10, allowance = CandidateBudget.Unbounded, deadline = None, excluded = excluded,
        broadcastWait = if (broadcast) Some(1) else None, precomputed = pre)
    /** The purchases of the build. Nothing may have been tried and refused by a contract: the client's own rules decide. */
    def sold(excluded: Set[String] = Set.empty, broadcast: Boolean = false): Seq[SignedTransaction] = {
      val built = build(excluded, broadcast)
      built.failedIds shouldBe empty
      bought(built)
    }
  }
  private def bought(b: ZcBatchBuild): Seq[SignedTransaction] =
    b.txs.map(_._1).filter(_.kind == ZcBatchTransactions.KindMatchAsk).map(_.signed)

  private def scene(w: ZcSeriesWorld, boxes: Seq[NodeBox], landing: Int = H, price: Long = 500000000L,
                  mints: ZcSeriesWorld => Map[String, IndexedBox] = w => Map(w.units -> w.spent(w.minting))): Run = {
    val oracle = w.oracle(landing - 3, price)
    val chain = new ScriptedChain
    Run(w, w.book(landing - 1, oracle, boxes: _*), resolverFor(w, boxes, mints(w), chain,
      new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default)), oracle, landing)
  }

  private def ergoTx(tx: SignedTransaction) = tx.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx
  private def dataInputs(tx: SignedTransaction): Seq[String] = ergoTx(tx).dataInputs.map(d => Hex.toHexString(d.boxId))
  private def out(tx: SignedTransaction, i: Int): NodeBox = ZcBatchTransactions.nodeBoxOf(tx.getOutputsToSpend.get(i), tx.getId.replace("\"", ""), i)
  /** Variable `id` of the offer, the second input. */
  private def variable(tx: SignedTransaction, id: Int): Option[Any] =
    ergoTx(tx).inputs(1).spendingProof.extension.values.get(id.toByte).map(_.value)
  private def claimed(tx: SignedTransaction): Seq[Long] = variable(tx, 8).get.asInstanceOf[sigma.Coll[Long]].toArray.toSeq
  private def offerIn(b: NodeBox): ZcOffer = ZcBoxes.read(b).collect { case o: ZcOffer => o }.get

  // ─── purchases ───────────────────────────────────────────────────────────

  "A lend offer" should "buy a whole ask of units, in both markets, and send them to its owner" in {
    markets.foreach(world(_) { w =>
      val loans = assets.take(3).map(w.loan(_))
      val pool = w.pool(loans)
      val (ask, offer) = (w.ask(under(w, loans)), w.offer(rich(w)))
      val r = scene(w, loans.flatMap(l => Seq(l.slot, l.bond)) ++ Seq(pool, ask, offer))
      val built = r.build()
      built.failedIds shouldBe empty
      val tx = bought(built).loneElement
      val (payout, delivery, rest) = (out(tx, 0), out(tx, 1), out(tx, 2))
      ZcBoxes.payoutTag(payout) shouldBe Some(ask.boxId -> w.supply)
      (if (w.erg) payout.value else payout.assets.head.amount) shouldBe under(w, loans)
      (delivery.ergoTree, delivery.assets.map(a => a.tokenId -> a.amount)) shouldBe ((w.lender.ergoTreeHex, Seq(w.units -> w.supply)))
      // The continuation keeps both rule hashes and names the offer it came from
      rest.additionalRegisters.get(6).get should endWith(offerRules(w.market) + offer.boxId)
      offerIn(rest).unitRule shouldBe offerIn(offer).unitRule
      dataInputs(tx) shouldBe Seq(pool.boxId, r.oracle.boxId) ++ loans.map(_.slot.boxId) ++ loans.map(_.bond.boxId)
      claimed(tx) shouldBe Seq(w.repays(loans), w.supply, w.maturity.toLong)
      variable(tx, 6) shouldBe None
      // The whole ask closes its box, whose ERG goes to the batcher with the offer's fee
      built.txs.head._1.fees shouldBe ZcRules.fillFee(ZcOfferState.of(offerIn(offer)), under(w, loans)) + ask.value
    })
  }

  it should "take the part of an ask it can pay for, and no less than the ask's smallest fill" in {
    markets.foreach(world(_) { w =>
      val loans = assets.take(1).map(w.loan(_))
      val around = Seq(w.pool(loans), loans.head.slot, loans.head.bond)
      val small = rich(w) / 10L
      val ask = w.ask(under(w, loans))
      val tx = scene(w, around ++ Seq(ask, w.offer(small))).sold().loneElement
      val units = ZcBoxes.payoutTag(out(tx, 0)).get._2
      units should (be > w.supply / 4 and be < w.supply)
      out(tx, 1).assets.map(_.amount) shouldBe Seq(units)
      val left = ZcBoxes.read(out(tx, 3)).collect { case a: ZcAsk => a }.get
      (left.token.amount, left.predecessor) shouldBe ((w.supply - units, Some(ask.boxId)))
      scene(w, around ++ Seq(w.ask(under(w, loans), minFill = units), w.offer(small))).sold() should have size 1
      scene(w, around ++ Seq(w.ask(under(w, loans), minFill = units + units / 100L), w.offer(small))).sold() shouldBe empty
    })
  }

  it should "send units to its owner even when it turns bond units into shares" in {
    markets.foreach(world(_) { w =>
      val tx = scene(w, Seq(w.pool(Nil), w.ask(under(w, Nil)), w.offer(rich(w), delivers = true))).sold().loneElement
      (out(tx, 1).ergoTree, out(tx, 1).assets.map(_.tokenId)) shouldBe ((w.lender.ergoTreeHex, Seq(w.units)))
    })
  }

  it should "buy units of a pool with no loans, from its cash alone" in {
    markets.foreach(world(_) { w =>
      val tx = scene(w, Seq(w.pool(Nil), w.ask(under(w, Nil)), w.offer(rich(w)))).sold().loneElement
      claimed(tx).head shouldBe w.seed
      variable(tx, 9) shouldBe Some(0)
    })
  }

  it should "hold units to its own yield, as any other source" in {
    markets.foreach(world(_) { w =>
      val loans = assets.take(1).map(w.loan(_))
      val around = Seq(w.pool(loans), loans.head.slot, loans.head.bond, w.offer(rich(w)))
      // 2% a year over the 20,000 blocks left is about 0.15%
      scene(w, around :+ w.ask(w.repays(loans) / 1000L * 998L)).sold() should have size 1
      scene(w, around :+ w.ask(w.repays(loans) / 1000L * 999L)).sold() shouldBe empty
    })
  }

  // ─── time ────────────────────────────────────────────────────────────────

  it should "buy them from the deposit cutoff to a block before maturity" in {
    markets.foreach(world(_) { w =>
      val loans = assets.take(1).map(w.loan(_))
      def sales(landing: Int, broadcast: Boolean = false): Int = scene(w, Seq(w.pool(loans), loans.head.slot, loans.head.bond,
        w.offer(rich(w)), w.ask(under(w, loans))), landing).sold(broadcast = broadcast).size
      Seq(H - 1, H, w.maturity - 1, w.maturity).map(sales(_)) shouldBe Seq(0, 1, 1, 0)
      // A broadcast is signed a block before the first it can land in, and its scripts run there too
      Seq(H, H + 1).map(sales(_, broadcast = true)) shouldBe Seq(0, 1)
      // It may land in any of three blocks, all of them before maturity
      Seq(w.maturity - 3, w.maturity - 2).map(sales(_, broadcast = true)) shouldBe Seq(1, 0)
    })
  }

  it should "buy none once the pool or its mint request could be spent as storage rent" in {
    markets.foreach(world(_) { w =>
      val rent = ZcPricing.StorageRentAge.toInt
      def sales(minted: Int, pool: Int): Int = {
        val minting = w.request(at = minted)
        scene(w, Seq(w.pool(Nil, series = minting.boxId, at = pool), w.offer(rich(w)), w.ask(under(w, Nil), token = minting.boxId)),
          mints = _ => Map(minting.boxId -> w.spent(minting))).sold().size
      }
      sales(H - rent + 1, H - rent + 1) shouldBe 1
      sales(H - rent, H - rent + 1) shouldBe 0
      sales(H - rent + 1, H - rent) shouldBe 0
    })
  }

  // ─── the loans ───────────────────────────────────────────────────────────

  it should "price a pool without its bad loans, and show every one of them" in {
    markets.foreach(world(_) { w =>
      val good = w.loan(assets.head)
      val Seq(sold, repaid) = assets.slice(1, 3).map(w.loan(_))
      // Under the offer's floor, under its own ratio, with a smaller reserve than the offer asks, and with a shorter oracle age
      val weak = Seq(w.loan(assets(3), ratio = 12999L), w.loan(assets(4), cover = 14999L), w.loan(assets(5), reserve = w.Reserve - 1L),
        w.loan("a0" + "5c" * 31, age = 29L))
      val pulled = w.pulled(sold)
      val pool = w.pool(Seq(good, sold, repaid) ++ weak)
      // The pool's own total counts each reserve it was shown, whatever the bond holds
      val shown = Seq(pulled, repaid.slot) ++ weak.map(_.slot)
      val around = Seq(pool, good.slot, good.bond, w.settled(repaid, liquidated = false), w.offer(rich(w))) ++ shown ++ weak.map(_.bond)
      val r = scene(w, around :+ w.ask(under(w, Seq(good))))
      val tx = r.sold().loneElement
      claimed(tx).head shouldBe w.repays(Seq(good))
      variable(tx, 9) shouldBe Some(1)
      dataInputs(tx).take(4) shouldBe Seq(pool.boxId, r.oracle.boxId, good.slot.boxId, good.bond.boxId)
      val rest = dataInputs(tx).drop(4)
      rest should contain theSameElementsAs shown.map(_.boxId)
      rest shouldBe rest.sortBy(id => BigInt(Hex.decode(id)))
      // At what the units would be worth if one more loan counted, there is no match
      scene(w, around :+ w.ask(w.repays(Seq(good)) + 1L)).sold() shouldBe empty
    })
  }

  it should "count a loan at each of its limits, and not one past it" in {
    markets.foreach(world(_) { w =>
      def counted(l: SeriesLoan): Int = {
        val tx = scene(w, Seq(w.pool(Seq(l)), l.slot, l.bond, w.offer(rich(w)), w.ask(under(w, Nil)))).sold().loneElement
        variable(tx, 9).get.asInstanceOf[Int]
      }
      val a = assets.head
      Seq(w.loan(a, ratio = 13000L), w.loan(a, ratio = 12999L)).map(counted) shouldBe Seq(1, 0)
      Seq(w.loan(a, cover = 15000L), w.loan(a, cover = 14999L)).map(counted) shouldBe Seq(1, 0)
      Seq(w.loan(a, age = 30L), w.loan(a, age = 29L)).map(counted) shouldBe Seq(1, 0)
      // A reserve worth 5% of the repayment
      val charge = if (w.erg) w.face / 20L else w.face * (w.Rate / 100L) / 20L
      Seq(w.loan(a, reserve = charge), w.loan(a, reserve = charge + 1L)).map(counted) shouldBe Seq(1, 0)
      Seq(w.loan(a, reserve = w.Reserve), w.loan(a, reserve = w.Reserve - 1L)).map(counted) shouldBe Seq(1, 0)
      // The block above liquidates a bond under its own ratio before it matches. The claim leaves it out by itself too
      def read(l: SeriesLoan) = ZcSeriesLoan(ZcBoxes.read(l.slot).collect { case s: ZcSeriesSlot => s }.get,
        ZcBoxes.read(l.bond).collect { case b: ZcBond => b }, "")
      ZcSeries.uncounted(read(w.loan(a, cover = 15000L)), ZcLoanBounds.None, w.Rate) shouldBe None
      ZcSeries.uncounted(read(w.loan(a, cover = 14999L)), ZcLoanBounds.None, w.Rate) shouldBe Some("it is under its own ratio")
    })
  }

  it should "order loans as the unit rule does, with ids on both sides of 80" in {
    markets.foreach(world(_) { w =>
      val loans = assets.map(w.loan(_))
      val boxes = Seq(w.pool(loans), w.offer(rich(w)), w.ask(under(w, loans))) ++ loans.reverse.flatMap(l => Seq(l.bond, l.slot))
      dataInputs(scene(w, boxes).sold().loneElement).slice(2, 8) shouldBe loans.map(_.slot.boxId)
      // None counted, so that every slot goes by its own box id
      val terms = w.terms.updated(5, 15001L)
      val minting = w.request(terms)
      val others = assets.map(w.loan(_, series = minting.boxId))
      val none = w.offer(rich(w), floor = 15001L)
      val tx = scene(w, Seq(w.pool(others, series = minting.boxId, terms = terms), none, w.ask(under(w, Nil), token = minting.boxId)) ++
        others.flatMap(l => Seq(l.bond, l.slot)), mints = _ => Map(minting.boxId -> w.spent(minting))).sold().loneElement
      val shown = dataInputs(tx).drop(2)
      shown.map(id => Integer.parseInt(id.take(2), 16) >= 128).distinct should have size 2
      shown should have size 6
    })
  }

  it should "leave out what a SigUSD pool can still pay for ERG, until it buys no more" in world(ZcMarket.SigUsd) { w =>
    // 1 ERG kept and half of that short: at $2 an ERG and a 2% premium, $1.02
    val terms = w.terms.updated(25, Erg)
    val minting = w.request(terms)
    val l = w.loan(assets.head, series = minting.boxId)
    def repays(landing: Int, target: Seq[Long] = terms, short: Long = Erg / 2): Long = claimed(scene(w, Seq(w.pool(Seq(l),
      nano = Erg - short + w.MinBox, series = minting.boxId, terms = target), l.slot, l.bond, w.offer(rich(w)),
      w.ask(under(w, Seq(l)), token = minting.boxId)), landing, mints = _ => Map(minting.boxId -> w.spent(minting))).sold().loneElement).head
    repays(H) shouldBe w.repays(Seq(l)) - 102L
    repays(H, short = 0L) shouldBe w.repays(Seq(l))
    // A pool stops buying ERG once its shortest loan, 30 blocks, no longer fits: the claim is worked out a block before it lands
    repays(w.maturity - 30) shouldBe w.repays(Seq(l)) - 102L
    repays(w.maturity - 29) shouldBe w.repays(Seq(l))
  }

  // ─── the pool's own terms ────────────────────────────────────────────────

  /** A pool with no loans minted on `terms`, an ask of its units and an offer, and what anyone may claim for them. */
  private def onTerms(w: ZcSeriesWorld, terms: Vector[Long], landing: Int = H): (Run, NodeBox, NodeBox, NodeBox) = {
    val minting = w.request(terms)
    val (ask, offer) = (w.ask(under(w, Nil), token = minting.boxId), w.offer(rich(w)))
    (scene(w, Seq(w.pool(Nil, series = minting.boxId, terms = terms), ask, offer), landing, mints = _ => Map(minting.boxId -> w.spent(minting))),
      minting, ask, offer)
  }

  /** Signs the purchase of `scene`'s whole ask with the claim `change` makes, whatever the client's own rules say of it. */
  private def signed(w: ZcSeriesWorld, scene: (Run, NodeBox, NodeBox, NodeBox), change: ZcUnitClaim => ZcUnitClaim = identity): ZcAskMatchBuilt = {
    val (r, minting, ask, offer) = scene
    val m = new ZcMatcher(ZcMarketBook.of(ZcView(r.book, None, 0L)), r.resolver.origin(_, new ZcBudget(5)))
    val c = change(m.unitClaim(m.seriesOf(minting.boxId).toOption.get._1, ZcLoanBounds.of(offerIn(offer))).toOption.get)
    def in(b: NodeBox) = SigmaFiBoxes.input(b, w.ctx).get
    ZcBatchTransactions.matchUnits(w.ctx, wallet, offerIn(offer), in(offer), ZcBoxes.read(ask).collect { case a: ZcAsk => a }.get, in(ask),
      w.seller, w.lender, w.supply, under(w, Nil), c, c.dataInputs(r.oracle).map(in), in(minting).bytes, wallet.contract, 0L, H)
  }

  it should "buy units of a pool at each limit on its terms, and none one step past it, as the contract does" in {
    markets.foreach(world(_) { w =>
      // Each term at its limit and one step past: the offer asks a 0.05 ERG reserve, a 130% floor and a 30-block oracle,
      // and takes units that may stay in for 262,800 blocks, of which 20,000 are left to maturity
      val limits = Seq("reserve" -> (4, w.Reserve, -1), "floor" -> (5, 13000L, -1), "oracle age" -> (8, 30L, -1), "oldest price" -> (8, 720L, 1),
        "opening, under" -> (16, 11000L, -1), "opening, over" -> (16, 11000L, 1), "auction floor" -> (17, 8000L, -1), "halving" -> (18, 60L, -1),
        "expiry" -> (19, 90L, -1), "fallback" -> (20, 90L, -1), "cycle" -> (27, 242800L, 1))
      limits.foreach { case (name, (index, limit, step)) => withClue(s"$name: ") {
        val (at, past) = (onTerms(w, w.terms.updated(index, limit)), onTerms(w, w.terms.updated(index, limit + step)))
        at._1.sold() should have size 1
        past._1.sold() shouldBe empty
        signed(w, at)
        val fault = the[ZcBatchTransactions.MatchFault] thrownBy signed(w, past)
        fault.blameSource shouldBe true
        fault.getMessage should include("offer input failed script reduction")
      }}
      // A broadcast is signed a block before the first it can land in
      Seq(242800L, 242801L).map(c => onTerms(w, w.terms.updated(27, c), landing = H + 1)._1.sold(broadcast = true).size) shouldBe Seq(1, 0)
    })
  }

  it should "leave out the fee an ERG pool that renews may pay for opening its window, and nothing in SigUSD" in {
    markets.foreach(world(_) { w =>
      // A sweep fee unlike any other amount here
      val fee = 7654321L
      def claimedBy(cycle: Long): Long = claimed(onTerms(w, w.terms.updated(15, fee).updated(27, cycle))._1.sold().loneElement).head
      claimedBy(0L) shouldBe w.seed
      claimedBy(21600L) shouldBe w.seed - (if (w.erg) fee else 0L)
      val renewing = onTerms(w, w.terms.updated(15, fee).updated(27, 21600L))
      signed(w, renewing)
      a[ZcBatchTransactions.MatchFault] should be thrownBy signed(w, renewing, c => c.copy(repayment = c.repayment + 1L))
    })
  }

  // ─── what never matches ──────────────────────────────────────────────────

  it should "never buy from a forged pool, or units no series mint made" in {
    markets.foreach(world(_) { w =>
      val l = w.loan(assets.head)
      def sales(pool: NodeBox, mint: Option[NodeBox] = Some(w.minting), rest: Seq[NodeBox] = Seq(l.slot, l.bond)): Int =
        scene(w, Seq(pool, w.offer(rich(w)), w.ask(under(w, Nil))) ++ rest, mints = _ => mint.map(b => w.units -> w.spent(b)).toMap).sold().size
      sales(w.pool(Seq(l))) shouldBe 1
      // Unknown to the index, or minted by something else
      sales(w.pool(Seq(l)), mint = None) shouldBe 0
      sales(w.pool(Seq(l)), mint = Some(w.order(Erg).copy(boxId = w.units))) shouldBe 0
      // Another slot token, other terms, another rule
      sales(w.pool(Seq(l), slotToken = "ae" * 32)) shouldBe 0
      sales(w.pool(Seq(l), terms = w.terms.updated(5, 1L))) shouldBe 0
      val odd = w.rules.copy(settlement = "11" * 32)
      sales(w.pool(Seq(l), rules = odd)) shouldBe 0
      // A pool as its request has it, on a rule this client does not know
      val strange = w.request(rules = odd)
      scene(w, Seq(w.pool(Nil, series = strange.boxId, rules = odd), w.offer(rich(w)), w.ask(under(w, Nil), token = strange.boxId)),
        mints = _ => Map(strange.boxId -> w.spent(strange))).sold() shouldBe empty
      // Fewer slots than the pool counts, or another in the place of one
      sales(w.pool(Seq(l)), rest = Seq(l.bond)) shouldBe 0
      sales(w.pool(Seq(l), count = Some(2L))) shouldBe 0
      sales(w.pool(Seq(l)), rest = Seq(w.loan(assets.head, w.face + 1L).slot, l.bond)) shouldBe 0
    })
  }

  it should "still match a renewed pool, whose dates moved on from its mint request" in {
    markets.foreach(world(_) { w =>
      val minting = w.request(w.terms.updated(27, 21600L).updated(28, 2160L).updated(2, w.maturity - 21600L).updated(6, H - 21600L), at = H - 40000)
      val pool = w.pool(Nil, series = minting.boxId, terms = w.terms.updated(27, 21600L).updated(28, 2160L))
      scene(w, Seq(pool, w.offer(rich(w)), w.ask(under(w, Nil), token = minting.boxId)),
        mints = _ => Map(minting.boxId -> w.spent(minting))).sold() should have size 1
    })
  }

  it should "buy no units when it names no unit rule or an unknown one, and still fill orders" in {
    markets.foreach(world(_) { w =>
      val order = w.order(if (w.erg) Erg else 20000L)
      Seq(offerRules(w.market, pooled = false), ZcBoxes.offerRules(w.rules.policy, Some("11" * 32))).foreach { rules =>
        val offer = w.offer(rich(w), rules)
        val built = scene(w, Seq(w.pool(Nil), offer, order, w.ask(under(w, Nil)))).build()
        built.txs.map(_._1.kind) shouldBe Seq(ZcBatchTransactions.KindMatchOrder)
        out(built.txs.head._1.signed, 3).additionalRegisters.get(6).get should endWith(rules + offer.boxId)
      }
    })
  }

  // ─── after a match, and between plans ────────────────────────────────────

  "The offer a purchase of units leaves" should "fill an order, in the same block and from the next" in {
    markets.foreach(world(_) { w =>
      // Half price, so the units go before the order
      val (order, ask) = (w.order(if (w.erg) Erg else 20000L), w.ask(w.seed / 2L))
      val boxes = Seq(w.pool(Nil), w.offer(rich(w)), ask)
      val both = scene(w, boxes :+ order).build()
      both.failedIds shouldBe empty
      both.txs.map(_._1.kind) shouldBe Seq(ZcBatchTransactions.KindMatchAsk, ZcBatchTransactions.KindMatchOrder)
      both.txs(1)._2 shouldBe Seq(both.txs.head._1.txId)
      val rest = out(scene(w, boxes).sold().loneElement, 2)
      offerIn(rest).predecessor shouldBe Some(boxes(1).boxId)
      val next = scene(w, Seq(rest, order), landing = H + 1).build()
      next.txs.map(_._1.kind) shouldBe Seq(ZcBatchTransactions.KindMatchOrder)
      out(next.txs.head._1.signed, 3).additionalRegisters.get(6).get should endWith(offerRules(w.market) + rest.boxId)
    })
  }

  "A plan" should "drop when its pool or a slot is spent, and leave out a loan whose bond is" in {
    markets.foreach(world(_) { w =>
      val loans = assets.take(3).map(w.loan(_))
      val pool = w.pool(loans)
      val boxes = Seq(pool, w.offer(rich(w)), w.ask(under(w, loans.take(2)))) ++ loans.flatMap(l => Seq(l.slot, l.bond))
      val r = scene(w, boxes)
      r.sold() should have size 1
      r.sold(Set(pool.boxId)) shouldBe empty
      r.sold(Set(loans(1).slot.boxId)) shouldBe empty
      // Not a source at all, so no offer picks it over one it could buy
      def sources(spent: String*) = new ZcMatcher(ZcMarketBook.of(ZcView(r.book, None, 0L)), r.resolver.origin(_, new ZcBudget(5)),
        spent = spent.contains).sources(w.market).map(_.boxId)
      Seq(sources(), sources(pool.boxId), sources(loans(1).slot.boxId)) shouldBe Seq(Seq(boxes(2).boxId), Seq.empty, Seq.empty)
      val tx = r.sold(Set(loans(2).bond.boxId)).loneElement
      claimed(tx).head shouldBe w.repays(loans.take(2))
      dataInputs(tx) should contain(loans(2).slot.boxId)
      dataInputs(tx) should not contain loans(2).bond.boxId
      // The same when the plan was worked out before the block, from a book the tracker scanned
      val t = tracked(r, boxes)
      ZcBatchPlanner.warmCaches(t.book, w.ctx, t.resolver, SigmaFiBatchingConfig.Default, t.book.height.toLong)
      val pre = ZcBatchPlanner.precomputeMatches(t.book, t.resolver)
      pre.askReads(boxes(2).boxId) shouldBe (pool.boxId +: loans.flatMap(l => Seq(l.slot.boxId, l.bond.boxId))).toSet
      val reads = t.resolver.reads.get
      claimed(bought(t.build(pre = Some(pre))).loneElement).head shouldBe w.repays(loans)
      // The background pass read everything the block's own build needs
      t.resolver.reads.get shouldBe reads
      Seq(id(9), pool.boxId, loans.head.slot.boxId, loans.head.bond.boxId).map(taken =>
        pre.matches(t.book, t.book.height, t.resolver.generation, Set(taken))) shouldBe Seq(true, false, false, false)
      val stopped = t.build(Set(pool.boxId), pre = Some(pre))
      (bought(stopped), stopped.failedIds) shouldBe ((Seq.empty, Set.empty))
      claimed(bought(t.build(Set(loans(2).bond.boxId), pre = Some(pre))).loneElement).head shouldBe w.repays(loans.take(2))
    })
  }

  "A claim the contract refuses" should "count against the ask, not the offer" in world(ZcMarket.Erg) { w =>
    val l = w.loan(assets.head)
    val (ask, offer) = (w.ask(under(w, Seq(l))), w.offer(rich(w)))
    val r = scene(w, Seq(w.pool(Seq(l)), l.slot, l.bond, ask, offer))
    val m = new ZcMatcher(ZcMarketBook.of(ZcView(r.book, None, 0L)), r.resolver.origin(_, new ZcBudget(5)))
    val claim = m.unitClaim(m.seriesOf(w.units).toOption.get._1, ZcLoanBounds.of(offerIn(offer))).toOption.get
    def in(b: NodeBox) = SigmaFiBoxes.input(b, w.ctx).get
    def sign(c: ZcUnitClaim) = ZcBatchTransactions.matchUnits(w.ctx, wallet, offerIn(offer), in(offer),
      ZcBoxes.read(ask).collect { case a: ZcAsk => a }.get, in(ask), w.seller, w.lender, w.supply, under(w, Seq(l)), c,
      c.dataInputs(r.oracle).map(in), in(w.minting).bytes, wallet.contract, 0L, H)
    sign(claim)
    sign(claim.copy(repayment = claim.repayment - 5L))
    val fault = the[ZcBatchTransactions.MatchFault] thrownBy sign(claim.copy(repayment = claim.repayment + 1L))
    (fault.blameOffer, fault.blameSource) shouldBe ((false, true))
  }

  "The book" should "follow a series from its mint, and take no pool or slot that no series made" in {
    markets.foreach(world(_) { w =>
      def apply(b: ZcBook, txs: ZcTx*): ZcBook =
        b.applied(b.height + 1, blockId(b.height + 1), b.headerId, txs, 1000, _ => false)._1
      val requested = apply(emptyBook(H - 200), zcTx("a0" * 32, Seq(id(1)), Seq(w.minting)))
      val first = w.pool(Nil)
      val minted = apply(requested, zcTx("a1" * 32, Seq(w.units), Seq(ZcFixtures.wallet(id(2), assets = Seq(w.units -> w.supply)), first)))
      minted.stateOf(w.units).map(_.boxId) shouldBe Some(first.boxId)
      val origin = minted.origins(w.units)
      (origin.kind, origin.market, origin.rules, origin.terms) shouldBe ((ZcKind.SeriesMint, Some(w.market), Some(w.rules), w.terms))
      ZcSeries.originRefusal(ZcBoxes.read(first).collect { case p: ZcSeriesPool => p }.get, Some(origin)) shouldBe None
      // A loan's slot comes with the pool that made it. One made beside neither the pool nor a slot has no place here
      val l = w.loan(assets.head)
      val second = w.pool(Seq(l))
      val lent = apply(minted, zcTx("a2" * 32, Seq(id(3), first.boxId), Seq(l.slot, second)))
      lent.entry(l.slot.boxId) shouldBe defined
      val hand = w.loan(assets(1)).slot
      apply(lent, zcTx("a3" * 32, Seq(id(4)), Seq(hand))).entry(hand.boxId) shouldBe None
      apply(lent, zcTx("a3" * 32, Seq(id(4)), Seq(w.pool(Seq(l), series = id(5))))).stateOf(id(5)) shouldBe None
      val pulled = w.pulled(l)
      val after = apply(lent, zcTx("a4" * 32, Seq(l.slot.boxId), Seq(pulled)))
      after.entry(pulled.boxId) shouldBe defined
      after.rolledBackTo(lent.height).get.boxes.keySet shouldBe lent.boxes.keySet
      minted.rolledBackTo(requested.height).get.origins shouldBe empty
    })
  }

  // ─── bounds and the rest of the book ─────────────────────────────────────

  "A pool of 200 loans" should "sell in one transaction, and one of 201 not at all" in world(ZcMarket.Erg) { w =>
    val loans = (0 to 200).map(i => w.loan(f"${(i * 37) % 256}%02x" + f"$i%062x"))
    def boxes(ls: Seq[SeriesLoan]) = Seq(w.pool(ls), w.offer(1000 * Erg), w.ask(under(w, ls))) ++ ls.flatMap(l => Seq(l.slot, l.bond))
    val built = scene(w, boxes(loans.take(200))).build().txs.head._1
    built.kind shouldBe ZcBatchTransactions.KindMatchAsk
    info(s"200 loans: cost ${built.cost}, ${built.sizeBytes} bytes")
    built.cost should be < 200000L
    built.sizeBytes should be < 30000L
    scene(w, boxes(loans)).sold() shouldBe empty
  }

  "A match too large for the block's budget" should "leave the offer to fill what fits" in world(ZcMarket.Erg) { w =>
    val loans = (1 to 60).map(i => w.loan(f"$i%064x"))
    val order = w.order(Erg)
    val r = scene(w, Seq(w.pool(loans), w.offer(rich(w)), w.ask(w.seed / 2L), order) ++ loans.flatMap(l => Seq(l.slot, l.bond)))
    val Seq(units, fill) = r.build().txs.map(_._1)
    (units.kind, fill.kind) shouldBe ((ZcBatchTransactions.KindMatchAsk, ZcBatchTransactions.KindMatchOrder))
    units.sizeBytes should be > fill.sizeBytes
    val small = ZcBatchPlanner.build(w.ctx, wallet, r.book, r.resolver, SigmaFiBatchingConfig.Default, signingHeight = H, minerFee = 0L,
      feeTo = wallet.contract, slots = 10, allowance = CandidateBudget(units.sizeBytes - 1L, 1000000L), deadline = None)
    small.txs.map(_._1.spentIds.contains(order.boxId)) shouldBe Seq(true)
  }

  "Bonds and shares" should "match alike whether or not an offer buys pooled units" in {
    import ZcMarketFixtures.{H => _, _}
    val (asset, share) = (id(30), id(40))
    val origins = Map(asset -> unitOrigin(asset), share -> shareOrigin(share, asset))
    def found(rules: String): Seq[ZcMatch] = {
      val m = matcher(Seq(ergOffer(id(20), shareBounds = Some((9000L, 2160L)), rules = rules), oracleBond(id(31), asset),
        shareVault(id(41), share, asset), ask(id(42), share, 100000000L, 10L, 1L), ask(id(43), asset, 1L, Erg, 1L), oracleOrder(id(1))), origins)
      m.candidates(m.offerStates(ZcMarket.Erg).head, m.sources(ZcMarket.Erg))
    }
    val plain = found(offerRules(pooled = false))
    plain.map(_.sourceId).toSet shouldBe Set(id(1), id(42), id(43))
    found(offerRules()) shouldBe plain
    found(ZcBoxes.offerRules(offerRules().take(64), Some("11" * 32))) shouldBe plain
  }
}
