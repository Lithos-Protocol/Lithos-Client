package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import node.model.NodeAsset
import org.ergoplatform.appkit.{BlockchainContext, SignedTransaction}
import org.ergoplatform.appkit.impl.SignedTransactionImpl
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.{JsObject, Json}
import sigmafi.zc.{ZcContracts, ZcKind, ZcMarket}
import support.FakeNodeContext
import work.lithos.mutations.{Token, UTXO}

import scala.io.Source
import scala.util.Random

/**
 * Defaulted collateral bought in parts, from a loan's vault, an auctioned share vault and a series' slot: priced as the table every
 * client shares has it, and signed against the three contracts, which refuse a unit less paid or a unit more taken.
 */
class ZcPartSaleSpec extends AnyFlatSpec with Matchers {

  import ZcFixtures._
  import ZcSalePricing.Whole

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val (x, y, nft) = ("7e" * 32, "7f" * 32, "80" * 32)
  private val markets = Seq[(ZcMarket, Long)](ZcMarket.Erg -> (2 * Erg + 1L), ZcMarket.SigUsd -> 10001L, ZcMarket.Lit -> 1234567891011L,
    ZcMarket.SigRsv -> 33333L)

  private def world[A](f: ZcSaleWorld => A): A = client.execute { ctx: BlockchainContext => f(new ZcSaleWorld(ctx, wallet, ctx.getHeight)) }

  /** What every output of `tx` at this wallet's script holds of `id`. */
  private def got(tx: SignedTransaction, id: String): Long = (0 until tx.getOutputsToSpend.size).map(tx.getOutputsToSpend.get)
    .filter(_.getErgoTree.bytesHex == wallet.contract.ergoTreeHex).flatMap(o => (0 until o.getTokens.size).map(o.getTokens.get))
    .filter(_.getId.toString == id).map(_.getValue.longValue).sum

  // ─── the shared table ──────────────────────────────────────────────────────

  "The prices of all three sales" should "be the ones of the table the contracts were signed against, row by row" in world { w =>
    val source = Source.fromResource("sigmafi/zc-sale-prices.tsv")
    val rows = try source.getLines().filterNot(_.startsWith("#")).toVector finally source.close()
    rows should have size 815
    val began = w.h - 1000L
    val (vault, slot) = (w.shares(ZcMarket.Erg, 700L, Erg, Seq(x -> 5L), 1000L), w.slot(ZcMarket.Erg, 700L, Erg, Seq(x -> 5L), 1000L))
    val loan = w.loan(ZcMarket.Erg, 7 * Erg, Erg, Seq(x -> 5L), 1000L)
    rows.foreach { line =>
      val f = line.split("\t")
      val Array(repayment, start, floor, halving, expiry, fallback, held, before, after, blocks) = f.slice(1, 11).map(_.toLong)
      val s: ZcPartSale = f(0) match {
        case "loan" => loan.copy(terms = loan.terms.copy(repayment = repayment, start = start, began = began, left = before, own = held))
        case "shares" => ZcVaultAuction(vault.record.copy(auction =
          IndexedSeq(repayment, start, floor, halving, expiry, Long.MaxValue, began, before, held)), ZcMarket.Erg)
        case _ => ZcSlotAuction(slot.record.copy(left = before, heldAtStart = held, terms = slot.record.terms.updated(0, repayment)
          .updated(4, start).updated(5, floor).updated(6, halving).updated(7, expiry).updated(8, fallback).updated(9, began)))
      }
      val whole = s.whole(began + blocks)
      // A loan's price counts the currency the lot held, which its buyers do not pay again
      withClue(line + ": ")((whole + (if (f(0) == "loan") held else 0L), ZcSalePricing.cost(whole, before - after)) shouldBe
        ((BigInt(f(11)), BigInt(f(12)))))
    }
  }

  "A sale's price" should "reach the debt when the plan says it does, and never go under it" in {
    Seq(15600L -> 36L, 18000L -> 47L, 30000L -> 92L, 60000L -> 152L).foreach { case (start, blocks) =>
      ZcSalePricing.blocksToDebt(7 * Erg, start) shouldBe blocks
      ZcSalePricing.price(7 * Erg, start, blocks - 1L) should be > BigInt(77 * Erg / 10)
      ZcSalePricing.price(7 * Erg, start, 100000L) shouldBe BigInt(77 * Erg / 10)
    }
  }

  // ─── parts of a loan's sale ────────────────────────────────────────────────

  "Part of a loan's collateral" should "sell for its share of the price in every market, and for no unit less or more" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      // The loan's own currency stands between the others, where the bond had it
      val lot = Seq(x -> 1000L, nft -> 1L) ++ m.tokenId.map(_ -> repayment / 10) :+ (y -> 7L)
      val s = w.loan(m, repayment, if (m == ZcMarket.Erg) repayment / 10 else 3 * Erg, lot, since = 30L)
      val p = s.part(w.h, 300000001L).get
      p.pay shouldBe ZcPricing.ceilDiv((BigInt(repayment) * 30000 * 90 / (10000 * 120) + 1 - s.terms.own) * 300000001L, Whole).toLong +- 1L
      p.takes shouldBe Seq(NodeAsset(x, 300L), NodeAsset(y, 2L))
      val tx = w.buy(p).get
      val next = w.next(p, tx).asInstanceOf[ZcSettlement]
      next.sale shouldBe Some(s.terms.copy(left = 699999999L))
      next.proceeds.map(_.tokenId) shouldBe lot.map(_._1)
      ZcLoanSale(next, next.sale.get).held shouldBe s.held + p.pay
      (got(tx, x), got(tx, y), got(tx, nft)) shouldBe ((300L, 2L, 0L))

      def less(id: String): ZcUserTransactions.ZcSpend => ZcUserTransactions.ZcSpend = z => z.copy(outputs = z.outputs.map(o =>
        o.setTokens(o.tokens.flatMap(t => if (t.id.toString != id) Some(t) else if (t.amount > 1L) Some(Token(t.id, t.amount - 1L)) else None): _*)))
      w.buy(p, z => if (m == ZcMarket.Erg) z.copy(outputs = z.outputs.map(_.subValue(1L))) else less(m.tokenId.get)(z)).isFailure shouldBe true
      Seq(x, y, nft).foreach(id => withClue(s"one more of $id: ")(w.buy(p, less(id)).isFailure shouldBe true))
      // Nor may the buyer keep the box's ERG over their share, or count less as left than they paid for
      if (m != ZcMarket.Erg) w.buy(p, z => z.copy(outputs = z.outputs.map(_.subValue(1L)))).isFailure shouldBe true
      w.buy(p.copy(after = p.after - 1000000L)).isFailure shouldBe true
    }}
  }

  it should "be no smaller than 0.01% of the lot, nor sell before the sale began" in world { w =>
    val s = w.loan(ZcMarket.Erg, 2000 * Erg, Erg, Seq(x -> 1000000L), since = 10L)
    w.buy(s.part(w.h, ZcSalePricing.SmallestPart).get).isSuccess shouldBe true
    s.part(w.h, ZcSalePricing.SmallestPart - 1L) shouldBe None
    w.buy(ZcPart(s, Whole - ZcSalePricing.SmallestPart + 1L, Erg)).isFailure shouldBe true
    s.part(w.h - 11L, Whole / 2) shouldBe None
  }

  "Any split of a purchase at one height" should "cost at least what the whole does, and leave the next part no cheaper" in world { w =>
    val random = new Random(7L)
    markets.foreach { case (m, repayment) => (1 to 200).foreach { _ =>
      val s = w.loan(m, repayment, if (m == ZcMarket.Erg) MinBox + random.nextInt(1000000) else 3 * Erg, Seq(x -> 1000L), since = random.nextInt(200))
      val cuts = Seq.fill(3)(ZcSalePricing.SmallestPart + (random.nextDouble() * Whole / 4).toLong)
      val apart = cuts.map(n => ZcSalePricing.cost(s.whole(w.h), n)).sum
      apart should be >= ZcSalePricing.cost(s.whole(w.h), cuts.sum)
      apart should be <= ZcSalePricing.cost(s.whole(w.h), cuts.sum) + 3
    }}
  }
  private val MinBox = ZcBoxes.MinBox

  "The purchase that raises the debt" should "end the sale, leave the lender the debt alone, and owe the borrower all the rest" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      val s = w.loan(m, repayment, if (m == ZcMarket.Erg) MinBox else 3 * Erg, Seq(x -> 1000L, nft -> 1L), since = 60L)
      val debt = ZcPricing.debtOf(repayment).toLong
      val p = s.last(w.h).get
      (p.ends, p.raised) shouldBe ((true, debt))
      val tx = w.buy(p).get
      val vault = w.next(p, tx).asInstanceOf[ZcSettlement]
      (vault.state, vault.collectable(w.h)) shouldBe ((ZcVaultState.Plain, true))
      vault.proceeds shouldBe m.tokenId.map(NodeAsset(_, debt)).toSeq
      if (m == ZcMarket.Erg) vault.box.value shouldBe debt
      val back = w.out(tx, 1)
      back.ergoTree shouldBe w.borrower.ergoTreeHex
      back.assets shouldBe Seq(NodeAsset(x, 1000L - got(tx, x)), NodeAsset(nft, 1L))
      ZcBoxes.payoutTag(back).map(_._1).orElse(back.additionalRegisters.get(4)) should not be None
      back.additionalRegisters.get(4) shouldBe Some(bytes(s.record.boxId).toHex)

      // The rest is theirs whole, by their own script, and a purchase that ends the sale has to say so
      w.buy(p, z => z.copy(outputs = z.outputs.take(1))).isFailure shouldBe true
      w.buy(p, z => z.copy(outputs = Seq(z.outputs.head, z.outputs(1).copy(contract = wallet.contract)))).isFailure shouldBe true
      w.buy(p, z => z.copy(outputs = Seq(z.outputs.head, z.outputs(1).setTokens(z.outputs(1).tokens.take(1): _*)))).isFailure shouldBe true
    }}
  }

  it should "buy everything at once for the full price, the borrower getting what is over the debt" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      val s = w.loan(m, repayment, if (m == ZcMarket.Erg) MinBox else 3 * Erg, Seq(x -> 1000L, nft -> 1L), since = 10L)
      val p = s.all(w.h).get
      val tx = w.buy(p).get
      (got(tx, x), got(tx, nft)) shouldBe ((1000L, 1L))
      val over = p.raised - ZcPricing.debtOf(repayment).toLong
      over should be > 0L
      val back = w.out(tx, 1)
      (back.ergoTree, m.tokenId.fold(back.value)(_ => back.assets.head.amount)) shouldBe ((w.borrower.ergoTreeHex, over))
    }}
  }

  "Collateral of one raw unit, or a loan of one" should "still sell by the contract's own rounding" in world { w =>
    Seq(1L, 2L, 7L).foreach { repayment => Seq(1L, 3L).foreach { units => withClue(s"$repayment for $units: ") {
      val s = w.loan(ZcMarket.SigUsd, repayment, 2 * MinBox, Seq(x -> units), since = 20L)
      val end = s.last(w.h).get
      w.buy(end).isSuccess shouldBe true
      w.buy(s.all(w.h).get).isSuccess shouldBe true
    }}}
  }

  "A loan's sale bought by many" should "raise the debt in the end, whatever the parts and heights" in world { w =>
    val random = new Random(11L)
    var ended = 0
    (1 to 24).foreach { run =>
      val (m, repayment) = markets(run % 4)
      var s = w.loan(m, repayment, if (m == ZcMarket.Erg) MinBox + random.nextInt(5000000) else 3 * Erg,
        Seq(x -> (1L + random.nextInt(100000)), nft -> 1L), since = random.nextInt(160), start = 15600L + random.nextInt(44400))
      val (all, asked) = (s.lot.map(t => t.tokenId -> t.amount).toMap, scala.collection.mutable.HashMap.empty[String, Long].withDefaultValue(0L))
      var going = true
      var n = 0
      while (going) withClue(s"$run, part $n of $m: ") {
        n += 1
        val p = if (n > 4) s.last(w.h).get
          else s.asked(w.h, ZcTake.Share(200L + random.nextInt(5000))).toOption.getOrElse(s.last(w.h).get)
        val tx = w.buy(p).get
        s.lot.foreach(t => asked(t.tokenId) += got(tx, t.tokenId))
        val next = w.next(p, tx).asInstanceOf[ZcSettlement]
        next.sale match {
          case Some(terms) => s = ZcLoanSale(next, terms)
          case None =>
            going = false
            ended += 1
            (if (m == ZcMarket.Erg) next.box.value else next.proceeds.head.amount) should be >= ZcPricing.debtOf(repayment).toLong
            val back = if (tx.getOutputsToSpend.size > 2 && w.out(tx, 1).ergoTree == w.borrower.ergoTreeHex) w.out(tx, 1).assets else Seq.empty
            all.foreach { case (id, amount) => asked(id) + back.filter(_.tokenId == id).map(_.amount).sum shouldBe amount }
        }
      }
    }
    ended shouldBe 24
  }

  // ─── what a person asks for ────────────────────────────────────────────────

  "What a buyer asks for" should "be sized by a share, by an amount, or by what ends the sale" in world { w =>
    val s = w.loan(ZcMarket.SigUsd, 10000L, 3 * Erg, Seq(x -> 1000L), since = 60L)
    s.whole(w.h) shouldBe BigInt(15000)
    s.asked(w.h, ZcTake.Needed).map(p => (p.pay, p.ends, p.after)) shouldBe Right((11000L, true, Whole - 733333333L))
    s.asked(w.h, ZcTake.Share(2500L)).map(p => (p.pay, p.after)) shouldBe Right((3750L, 750000000L))
    s.asked(w.h, ZcTake.Pay(1500L)).map(p => (p.pay, p.after)) shouldBe Right((1500L, 900000000L))
    // Whoever offers exactly what is missing ends the sale, though the share it buys costs a unit less
    s.asked(w.h, ZcTake.Pay(11000L)).map(p => (p.pay, p.ends)) shouldBe Right((11000L, true))
    s.asked(w.h, ZcTake.All).map(p => (p.pay, p.after)) shouldBe Right((15000L, 0L))
    s.asked(w.h, ZcTake.Share(0L)).isLeft shouldBe true
    s.asked(w.h, ZcTake.Pay(1L)).left.toOption.get should include("0.01%")
    w.loan(ZcMarket.SigUsd, 10000L, 3 * Erg, Seq(x -> 1000L), since = -5L).asked(w.h, ZcTake.All).left.toOption.get should include("nothing is for sale")
  }

  // ─── what a loan's sale left ───────────────────────────────────────────────

  "A share vault's lot" should "sell in parts down to its floor, and close once all of it is gone" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      val cash = repayment / 2
      val s = w.shares(m, repayment, if (m == ZcMarket.Erg) cash else 3 * Erg, m.tokenId.map(_ -> cash).toSeq ++ Seq(x -> 1000L, nft -> 1L), since = 20L)
      val p = s.part(w.h, 400000000L).get
      val tx = w.buy(p).get
      val v = w.next(p, tx).asInstanceOf[ZcShareVault]
      (v.state, v.auction(7), v.auction(8), got(tx, x), got(tx, nft)) shouldBe ((Some(1.toByte), 600000000L, cash, 400L, 0L))
      w.buy(p.copy(pay = p.pay - 1L)).isFailure shouldBe true
      // The same height asks the same price of the rest, so the vault holds what the whole lot would have cost
      val rest = ZcPartSale.of(v).get
      rest.whole(w.h) shouldBe s.whole(w.h)
      val end = rest.last(w.h).get
      val done = w.next(end, w.buy(end).get).asInstanceOf[ZcShareVault]
      (done.state, ZcPartSale.of(done)) shouldBe ((Some(2.toByte), None))
      BigInt(ZcRules.currencyHeld(done)) should be >= s.held + s.whole(w.h)
    }}
  }

  it should "sell only what cannot be split when the holders have the floor in cash, whole and at one price" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      val s = w.shares(m, repayment, if (m == ZcMarket.Erg) repayment else 3 * Erg, m.tokenId.map(_ -> repayment).toSeq ++ Seq(x -> 50L, y -> 500L),
        since = 60L, state = 4, thin = 100L)
      s.lot shouldBe Seq(NodeAsset(x, 50L))
      s.part(w.h, Whole / 2) shouldBe None
      s.asked(w.h, ZcTake.Share(5000L)).left.toOption.get should include("sells whole")
      val p = s.last(w.h).get
      p.pay shouldBe ZcPricing.ceilDiv(BigInt(repayment) * 11000, 20000).toLong
      val tx = w.buy(p).get
      (got(tx, x), got(tx, y)) shouldBe ((50L, 0L))
      w.next(p, tx).asInstanceOf[ZcShareVault].state shouldBe Some(2.toByte)
      w.buy(p.copy(pay = p.pay - 1L)).isFailure shouldBe true
    }}
    w.shares(ZcMarket.Erg, 2 * Erg, 2 * Erg, Seq(x -> 50L), since = 180L, state = 4, thin = 100L).last(w.h) shouldBe None
  }

  "A series' lot" should "sell in parts, for less as it falls and for nothing in the end" in world { w =>
    ZcMarket.withOracle.foreach { m => withClue(s"$m: ") {
      val face = if (m == ZcMarket.Erg) 2 * Erg else 10000L
      def at(since: Long, left: Long = Whole) = w.slot(m, face, if (m == ZcMarket.Erg) face / 2 else 3 * Erg,
        m.tokenId.map(_ -> face / 2).toSeq ++ Seq(x -> 1000L, nft -> 1L), since, left)
      Seq(1L, 33L, 60L, 90L, 91L, 135L, 179L).foreach { since => withClue(s"block $since: ") {
        val s = at(since)
        val p = s.part(w.h, 250000000L).get
        val tx = w.buy(p).get
        val next = w.next(p, tx).asInstanceOf[ZcSeriesSlot]
        (next.left, next.auctioning, ZcSeriesMath.held(next), got(tx, x), got(tx, nft)) shouldBe ((750000000L, true, s.held + p.pay, 250L, 0L))
        w.buy(p.copy(pay = p.pay - 1L)).isFailure shouldBe true
        val end = ZcPartSale.of(next).get.last(w.h).get
        val done = w.next(end, w.buy(end).get).asInstanceOf[ZcSeriesSlot]
        (done.ready, ZcSeriesMath.lot(done)) shouldBe ((true, Seq.empty))
      }}
      // Nothing is asked for any more, and then only all of it is there to take
      val free = at(180L)
      (free.whole(w.h), free.divides(w.h), free.part(w.h, Whole / 2)) shouldBe ((BigInt(0), false, None))
      w.buy(free.last(w.h).get).isSuccess shouldBe true
      w.buy(ZcPart(free, Whole / 2, 0L)).isFailure shouldBe true
    }}
  }

  it should "sell whole without its rule, after the whole auction and by the slot's own last resort" in world { w =>
    def odd(since: Long, left: Long = Whole) = w.slot(ZcMarket.Erg, 2 * Erg, Erg, Seq(x -> 1000L), since, left, rule = Some("ab" * 32))
    odd(180L).last(w.h) shouldBe None
    val s = odd(180L + 1080L, left = Whole / 4)
    s.part(w.h, Whole / 8) shouldBe None
    val p = s.last(w.h).get
    p.pay shouldBe 2 * Erg * 11 / 20
    w.buy(p).isSuccess shouldBe true
    w.buy(p.copy(pay = p.pay - 1L)).isFailure shouldBe true
  }

  // ─── collecting ────────────────────────────────────────────────────────────

  "A loan on sale" should "be collected from the block its price reaches the debt, and by its last resort without the rule" in world { w =>
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      def at(since: Long) = w.loan(m, repayment, if (m == ZcMarket.Erg) MinBox else 3 * Erg, Seq(x -> 1000L, nft -> 1L), since).record
      val (early, down) = (at(91L), at(92L))
      (early.collectable(w.h), down.collectable(w.h), down.collectableFrom) shouldBe ((false, true, Some(w.h.toLong)))
      val unit = w.tok(down.asset, 1L)
      def claim(v: ZcSettlement) = ZcUserTransactions.claimUnit(v.asset, Seq(v -> w.input(v)), wallet.contract, w.h)
      val tx = w.sign(claim(down), unit).get
      (got(tx, x), got(tx, nft)) shouldBe ((1000L, 1L))
      an[IllegalArgumentException] should be thrownBy claim(early)
      // The contract says the same, whatever this client checks
      val forced = early.copy(state = ZcVaultState.Selling(early.sale.get.copy(began = w.h - 1000L)))
      w.sign(claim(forced), unit).isFailure shouldBe true
    }}
  }

  it should "say it is unknown under another rule, and wait out the last resort" in world { w =>
    val sale = w.loan(ZcMarket.Erg, 2 * Erg, MinBox, Seq(x -> 10L), since = 100L).record
    def vault(rule: String, at: Int) = w.read[ZcSettlement](w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, sale.box.value,
      Seq(w.tok(sale.asset, 2L), w.tok(x, 10L)), Seq(bytes("b0" * 32), byte(1), bytes(rule)) ++
        ZcSaleFixtures.saleRegisters(ZcMarket.Erg, 2 * Erg, 30000L, w.h - 100L, Whole, MinBox, w.borrowerHash).tail), at)))
    val odd = vault("ab" * 32, w.h - 21601)
    (odd.state, odd.sale, odd.collectableFrom, ZcPartSale.of(odd)) shouldBe ((ZcVaultState.Unknown, None, Some(w.h.toLong), None))
    val unit = w.tok(odd.asset, 1L)
    w.sign(ZcUserTransactions.claimUnit(odd.asset, Seq(odd -> w.input(odd)), wallet.contract, w.h), unit).isSuccess shouldBe true
    val young = vault("ab" * 32, w.h - 21600)
    young.collectable(w.h) shouldBe false
    w.sign(ZcUserTransactions.claimUnit(young.asset, Seq(young.copy(state = ZcVaultState.Plain) -> w.input(young)), wallet.contract, w.h), unit)
      .isFailure shouldBe true
  }

  "A loan of clients up to 1.1.1" should "be collected from its own vault by its unit, at once and with nothing for sale" in world { w =>
    val v = w.read[ZcSettlement](w.nodeOf(w.seeded(UTXO(ZcContracts.earlierVault.contract, 3 * Erg, Seq(w.tok("a5" * 32, 2L), w.tok(x, 9L)),
      Seq(bytes("b0" * 32), byte(1)) ++ ZcSaleFixtures.saleRegisters(ZcMarket.Erg, 2 * Erg, 30000L, w.h - 5L, Whole, 0L, w.borrowerHash)))))
    (v.script.earlier, v.liquidated, v.sale, v.collectable(w.h), ZcPartSale.of(v)) shouldBe ((true, true, None, true, None))
    def claim = ZcUserTransactions.claimUnit(v.asset, Seq(v -> w.input(v)), wallet.contract, w.h)
    got(w.sign(claim, w.tok(v.asset, 1L)).get, x) shouldBe 9L
    w.sign(claim).isFailure shouldBe true
  }

  // ─── boxes made for the next block ─────────────────────────────────────────

  "A purchase" should "build on a box that a pending transaction made for the next block, and be paid for with one" in world { w =>
    def newer[A <: ZcRecord](r: ZcRecord): A = {
      val in = w.input(r)
      w.read[A](w.nodeOf(w.seeded(UTXO(in.contract, in.value, in.tokens, in.registers), w.h + 1)))
    }
    markets.foreach { case (m, repayment) => withClue(s"$m: ") {
      val erg = if (m == ZcMarket.Erg) repayment / 10 else 3 * Erg
      val loan = newer[ZcSettlement](w.loan(m, repayment, erg, Seq(x -> 1000L), 60L).record)
      val sale = ZcLoanSale(loan, loan.sale.get)
      Seq(sale.part(w.h, Whole / 4), sale.last(w.h), sale.all(w.h)).flatten.foreach { p =>
        val tx = w.buy(p).get
        // No output is older than the box it came from, which consensus refuses
        (0 until tx.getOutputsToSpend.size).map(tx.getOutputsToSpend.get(_).getCreationHeight).min shouldBe w.h + 1
      }
      val vault = newer[ZcShareVault](w.shares(m, repayment, erg, Seq(x -> 1000L), 60L).record)
      w.buy(ZcPartSale.of(vault).get.part(w.h, Whole / 4).get).isSuccess shouldBe true
    }}
    val p = w.loan(ZcMarket.Erg, 2 * Erg, MinBox, Seq(x -> 1000L), 60L).last(w.h).get
    val spend = ZcPartTransactions.spend(w.ctx, p, w.input(p.sale.record), Some(w.borrower), w.h)
    val paid = ZcUserTransactions.plan(w.ctx, wallet, spend).build(Seq(w.seeded(UTXO(wallet.contract, 100 * Erg), w.h + 1)))
    noException should be thrownBy wallet.sign(paid)
  }

  "Any purchase this client prices" should "be signed as priced, whatever the lot, the height and what is left of it" in world { w =>
    val random = new Random(20261230L)
    var (signed, ended, whole) = (0, 0, 0)
    (1 to 250).foreach { run =>
      val (m, base) = markets(random.nextInt(markets.size))
      val repayment = math.max(1L, (base * math.pow(10, -3 + 4 * random.nextDouble())).toLong)
      val foreign = Seq(x, y).take(1 + random.nextInt(2)).map(_ -> math.pow(10, 6 * random.nextDouble()).toLong) ++ (if (random.nextInt(3) == 0) Seq(nft -> 1L) else Nil)
      val own = if (random.nextBoolean()) 0L else (repayment * 0.9 * random.nextDouble()).toLong
      val lot = random.shuffle(foreign ++ m.tokenId.filter(_ => own > 0L).map(_ -> own))
      val erg = if (m == ZcMarket.Erg) math.max(MinBox, own) else MinBox + (if (random.nextBoolean()) 0L else (Erg * random.nextDouble()).toLong)
      val (left, since) = (if (random.nextBoolean()) Whole else 1L + (random.nextDouble() * Whole).toLong, random.nextInt(170).toLong)
      val held = if (m == ZcMarket.Erg) erg else own
      val sale: Option[ZcPartSale] = random.nextInt(4) match {
        case 0 => Some(w.shares(m, repayment, erg, lot, since, left))
        case 1 if m.hasOracle => Some(w.slot(m, repayment, erg, lot, since, left))
        case _ => Some(held).filter(BigInt(_) < ZcPricing.debtOf(repayment)).map(_ => w.loan(m, repayment, erg, lot, since, 15600L + random.nextInt(44400), left))
      }
      val asked = sale.flatMap(s => random.nextInt(4) match {
        case 0 => s.last(w.h)
        case 1 => s.all(w.h)
        case 2 => s.asked(w.h, ZcTake.Pay(1L + (repayment * 1.3 * random.nextDouble()).toLong)).toOption
        case _ => s.part(w.h, 1L + (random.nextDouble() * s.left).toLong)
      })
      asked.map(_.copy(leave = foreign.map(_._1).filter(_ => random.nextInt(4) == 0).toSet)).foreach { p => withClue(s"run $run, $p at ${w.h}: ") {
        val next = ZcPartSale.of(w.next(p, w.buy(p).get))
        signed += 1
        if (p.ends) ended += 1
        if (p.after == 0L) whole += 1
        // What a plan counts on for the outputs is what they take, and the rest stays as dear
        val outputs = ZcPartTransactions.purchase(w.ctx, p, w.input(p.sale.record), Some(w.borrower), 0, w.h)._2.map(o => BigInt(o.value)).sum
        (ZcPartTransactions.outputErg(p) - outputs).toLong should (be >= 0L and be <= 100000L)
        next.map(n => (n.left, n.whole(w.h))) shouldBe (if (p.ends || p.after == 0L) None else Some((p.after, p.sale.whole(w.h))))
      }}
    }
    (signed > 150, ended > 40, whole > 40) shouldBe ((true, true, true))
  }


  // ─── how the node reads them ───────────────────────────────────────────────

  "Every purchase and claim" should "list its context variables in the order of its JSON, which the node hashes" in world { w =>
    val spends = Seq[ZcPartSale](w.loan(ZcMarket.Erg, 2 * Erg, MinBox, Seq(x -> 1000L), 60L), w.loan(ZcMarket.SigUsd, 10000L, 3 * Erg, Seq(x -> 1000L), 60L),
      w.shares(ZcMarket.SigUsd, 10000L, 3 * Erg, Seq(x -> 1000L), 60L), w.slot(ZcMarket.Erg, 2 * Erg, Erg, Seq(x -> 1000L), 60L))
      .flatMap(s => Seq(s.part(w.h, Whole / 3), s.last(w.h)).flatten).map(p => w.buy(p).get)
    val v = w.loan(ZcMarket.Erg, 2 * Erg, MinBox, Seq(x -> 1000L), 100L).record
    val claim = w.sign(ZcUserTransactions.claimUnit(v.asset, Seq(v -> w.input(v)), wallet.contract, w.h), w.tok(v.asset, 1L)).get
    var most = 0
    (spends :+ claim).foreach { tx =>
      val listed = (Json.parse(tx.toJson(false)) \ "inputs").as[Seq[JsObject]].map(i => (i \ "spendingProof" \ "extension").as[JsObject].fields.map(_._1).toSeq)
      val signed = tx.asInstanceOf[SignedTransactionImpl].getTx.inputs.map(_.spendingProof.extension.values.keys.map(_.toString).toSeq)
      // The node keeps the order it reads for up to four, and past that sorts them as the signer did
      signed.zip(listed).foreach { case (s, l) => if (s.size <= 4) s shouldBe l else s.toSet shouldBe l.toSet }
      most = math.max(most, signed.map(_.size).max)
    }
    most should be >= 4
  }
}
