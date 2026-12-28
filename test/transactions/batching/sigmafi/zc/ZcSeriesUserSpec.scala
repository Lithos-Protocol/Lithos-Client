package transactions.batching.sigmafi.zc

import api.zc.{ZcEvent, ZcHistory}
import mutations.NodeWallet
import node.model.{IndexedTransaction, NodeBox}
import org.ergoplatform.appkit.SignedTransaction
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcKind, ZcMarket}
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.Batcher
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.sigmafi.zc.ZcUserTransactions.ZcSpend
import transactions.candidate.BlockTxMessages.CandidateTx
import work.lithos.mutations.{InputUTXO, Token, UTXO}

import scala.util.Try

/**
 * What this wallet does with a series by hand, funded from its own box and signed against the pinned contracts, and what the
 * wallet's history makes of each transaction.
 */
class ZcSeriesUserSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement {

  import ZcFixtures._

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val Junk = "77" * 32

  /** A series whose deposits close `left` blocks from the tip the transactions are signed at. */
  private def world(left: Int = 5000)(f: ZcSeriesWorld => Unit): Unit = ZcMarket.withOracle.foreach(m => client.execute { ctx =>
    withClue(s"$m: ")(f(new ZcSeriesWorld(ctx, wallet, m, ctx.getHeight + left, t => t))) })

  private def in(w: ZcSeriesWorld, b: NodeBox): InputUTXO = SigmaFiBoxes.input(b, w.ctx).get
  private def poolOf(b: NodeBox): ZcSeriesPool = ZcBoxes.read(b).collect { case p: ZcSeriesPool => p }.get
  private def out(tx: SignedTransaction, i: Int): NodeBox = ZcBatchTransactions.nodeBoxOf(tx.getOutputsToSpend.get(i), CandidateTx.txId(tx), i)
  private def money(w: ZcSeriesWorld, erg: Long, usd: Long): Long = if (w.erg) erg else usd

  /** `s` with this wallet's box added, signed, and as the node would take it from its JSON. */
  private def sent(w: ZcSeriesWorld, s: ZcSpend, inputs: Seq[NodeBox], tokens: Token*): (SignedTransaction, Seq[ZcEvent]) = {
    val funding = w.seeded(UTXO(wallet.contract, 50 * Erg, tokens), w.ctx.getHeight - 5)
    val plan = ZcUserTransactions.plan(w.ctx, wallet, s)
    val paid = !ZcUserTransactions.selfFunded(plan)
    val signed = Batcher.withNodeMinimums(w.ctx, wallet.sign(plan.build(if (paid) Seq(in(w, funding)) else Nil)))
    CandidateTx.signed(signed, "zc").json should not be empty
    val ins = inputs ++ (if (paid) Seq(funding) else Nil)
    val tx = IndexedTransaction(CandidateTx.txId(signed), ins.map(LDNodeFixtures.indexed(_, 1)), Seq.empty,
      (0 until signed.getOutputsToSpend.size).map(i => LDNodeFixtures.indexed(out(signed, i), 2)), 2, 1, "", 0L, 0, 0L, 100)
    signed -> ZcHistory.classify(tx, Set(ZcUserTransactions.hashOf(wallet.contract.propBytes)))
  }

  "A deposit" should "buy units at the pool's price eight blocks on, and stand in the wallet's history at what it cost" in world() { w =>
    val loan = w.loan("11" * 32)
    val box = w.pool(Seq(loan))
    val (pool, amount, quote) = (poolOf(box), money(w, 3 * Erg, 6000L), w.ctx.getHeight + 8L)
    val units = ZcSeriesMath.unitsFor(pool, amount, quote).get
    // The loan has earned some of its interest, so a unit costs more than the seed paid for one
    units should be < amount * ZcSeriesMath.unitsPerRaw(w.market)
    def spend(n: Long) = ZcSeriesTransactions.deposit(pool, in(w, box), amount, n, quote, wallet.contract)
    val (tx, events) = sent(w, spend(units), Seq(box), w.money(amount): _*)
    val next = poolOf(out(tx, 0))
    (next.cash, next.supply) shouldBe ((pool.cash + amount, pool.supply + units))
    val e = events.loneElement
    (e.kind, e.units, e.amount, e.token, e.refs("seriesId")) shouldBe (("seriesDeposited", units, BigInt(amount), Some(w.units), w.units))
    // One unit more than it pays for, or a quote nine blocks on, is not the contract's price
    Try(sent(w, spend(units + 1L), Seq(box), w.money(amount): _*)).isFailure shouldBe true
    Try(sent(w, ZcSeriesTransactions.deposit(pool, in(w, box), amount, units, quote + 1L, wallet.contract), Seq(box), w.money(amount): _*))
      .isFailure shouldBe true
  }

  "A redemption" should "pay its part of the cash from maturity on, and all of the pool to whoever holds every unit" in world(-20000) { w =>
    val box = w.pool(Seq.empty)
    val pool = poolOf(box)
    val part = pool.supply / 3
    val (nano, tokens) = ZcSeriesMath.payout(pool, part)
    val (tx, events) = sent(w, ZcSeriesTransactions.redeem(pool, in(w, box), part), Seq(box), w.tok(w.units, part))
    val next = poolOf(out(tx, 0))
    (next.supply, next.box.value) shouldBe ((pool.supply - part, pool.box.value - nano))
    val e = events.loneElement
    (e.kind, e.units, e.amount) shouldBe (("seriesRedeemed", part, BigInt(if (w.erg) nano else tokens)))
  }

  it should "end the series before maturity only for whoever holds every unit, and only with no loan out" in world() { w =>
    val box = w.pool(Seq.empty)
    val pool = poolOf(box)
    val all = w.tok(w.units, pool.supply)
    val (tx, events) = sent(w, ZcSeriesTransactions.close(pool, in(w, box), wallet.contract), Seq(box), all)
    (0 until tx.getOutputsToSpend.size).map(out(tx, _)).flatMap(_.assets).filter(a => Set(w.units, w.marker)(a.tokenId)) shouldBe empty
    (events.loneElement.kind, events.loneElement.amount) shouldBe (("seriesRedeemed", BigInt(pool.cash)))
    Try(sent(w, ZcSeriesTransactions.redeem(pool, in(w, box), pool.supply / 3), Seq(box), all)).isFailure shouldBe true
    val lent = w.pool(Seq(w.loan("11" * 32)))
    Try(sent(w, ZcSeriesTransactions.close(poolOf(lent), in(w, lent), wallet.contract), Seq(lent), all)).isFailure shouldBe true
  }

  "A position" should "sell its lot at the auction's price, no less, and send the borrower what is over the debt" in world() { w =>
    val loan = w.loan("11" * 32)
    val h = w.ctx.getHeight
    // Repays about 1.1 ERG or $110, for sale for 200 blocks: 300% falling to 90% over 360
    val slotOnly = ZcBoxes.read(loan.slot).collect { case s: ZcSeriesSlot => s }.get
    val box = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), 2 * w.MinBox + 2000000L + (if (w.erg) 1000000L else 30000000L),
      Seq(w.tok(w.marker, 1L), w.tok(Junk, 9L)), Seq(bytes(""), bytes(""), bytes(""), bytes(w.units + w.sellerHash + w.rules.settlement),
        longs(slotOnly.terms.updated(9, h - 200L): _*), byte(1))), h - 20)
    val slot = ZcBoxes.read(box).collect { case s: ZcSeriesSlot => s }.get
    val (kept, surplus) = ZcSeriesMath.sale(slot, h).toOption.get
    kept shouldBe slot.owed
    kept + surplus shouldBe ZcPricing.ceilDiv(BigInt(slot.face) * (30000L * 360L - 21000L * 200L), BigInt(10000L * 360L)).toLong
    def buy(k: Long, s: Long) = sent(w, ZcSeriesTransactions.settleLot(w.ctx, slot, in(w, box), k, s, Some(w.seller)), Seq(box), w.money(k + s): _*)
    val (tx, events) = buy(kept, surplus)
    val next = ZcBoxes.read(out(tx, 0)).collect { case s: ZcSeriesSlot => s }.get
    (next.ready, ZcSeriesMath.held(next)) shouldBe ((true, BigInt(kept)))
    (out(tx, 1).ergoTree, if (w.erg) out(tx, 1).value else out(tx, 1).assets.head.amount) shouldBe ((w.seller.ergoTreeHex, surplus))
    events.map(e => e.kind -> e.amount) shouldBe Seq("positionBought" -> (BigInt(kept) + surplus - ZcSeriesMath.held(slot)))
    Try(buy(kept, surplus - 1L)).isFailure shouldBe true
    Try(buy(kept + surplus, 0L)).isFailure shouldBe true
  }

  it should "sell without its rule only after the whole auction, at the contract's last resort" in world() { w =>
    val loan = w.loan("11" * 32)
    val h = w.ctx.getHeight
    val base = ZcBoxes.read(loan.slot).collect { case s: ZcSeriesSlot => s }.get
    def at(since: Long): (NodeBox, ZcSeriesSlot) = {
      val b = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), 2 * w.MinBox + 2000000L + 1000000L, Seq(w.tok(w.marker, 1L), w.tok(Junk, 9L)),
        Seq(bytes(""), bytes(""), bytes(""), bytes(w.units + w.sellerHash + "ab" * 32), longs(base.terms.updated(9, h - since): _*), byte(1))), h - 20)
      b -> ZcBoxes.read(b).collect { case s: ZcSeriesSlot => s }.get
    }
    ZcSeriesMath.sale(at(1440L)._2, h).left.toOption.get should include("does not know")
    val (box, slot) = at(1441L + 1080L)
    val (kept, none) = ZcSeriesMath.sale(slot, h).toOption.get
    none shouldBe 0L
    def buy(k: Long) = sent(w, ZcSeriesTransactions.settleLot(w.ctx, slot, in(w, box), k, 0L, None), Seq(box), w.money(k): _*)
    ZcSeriesMath.held(ZcBoxes.read(out(buy(kept)._1, 0)).collect { case s: ZcSeriesSlot => s }.get) shouldBe BigInt(kept)
    Try(buy(kept - 1L)).isFailure shouldBe true
  }

  "A resting order" should "come back whole to its owner, less the miner fee, and be named in the history" in world() { w =>
    val own = ZcUserTransactions.hashOf(wallet.contract.propBytes)
    val order = w.seeded(ZcSeriesTransactions.restingOrder(poolOf(w.pool(Seq.empty)), 0L, money(w, 3 * Erg, 6000L), money(w, 3 * Erg, 100000000L), 1L,
      5000000L, w.ctx.getHeight + 100L, own), w.ctx.getHeight - 5)
    val auth = w.seeded(UTXO(wallet.contract, Erg), w.ctx.getHeight - 5)
    val signed = wallet.sign(ZcUserTransactions.cancel(w.ctx, wallet, in(w, order), in(w, auth), wallet.contract))
    signed.getOutputsToSpend.get(0).getValue shouldBe order.value + Erg - ZcUserTransactions.TxFee
    val tx = IndexedTransaction(CandidateTx.txId(signed), Seq(order, auth).map(LDNodeFixtures.indexed(_, 1)), Seq.empty,
      Seq(LDNodeFixtures.indexed(out(signed, 0), 2)), 2, 1, "", 0L, 0, 0L, 100)
    ZcHistory.classify(tx, Set(own)).map(e => (e.kind, e.refs.get("seriesId"))) shouldBe Seq("returned" -> Some(w.units))
    val posted = tx.copy(inputs = Seq(LDNodeFixtures.indexed(auth, 1)), outputs = Seq(LDNodeFixtures.indexed(order, 2)))
    ZcHistory.classify(posted, Set(own)).map(e => (e.kind, e.refs.get("seriesId"))) shouldBe Seq("posted" -> Some(w.units))
  }
}
