package transactions.batching.sigmafi.zc

import configs.ZcConfig
import mutations.NodeWallet
import node.model.{IndexedBox, IndexedTransaction, NodeAsset, NodeBox}
import node.rest.NodeCodecs
import org.ergoplatform.appkit.BlockchainContext
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcMarket}
import support.FakeNodeContext
import transactions.batching.arb._
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.CandidateBundle
import work.lithos.mutations.{Contract, InputUTXO}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Random, Success}

/**
 * How large a part of defaulted collateral this client buys, against a search of every size, and the rounds a small stake goes through in one
 * block to buy a large lot, signed against the pools' and the sales' contracts.
 */
class ZcPartBuyerSpec extends AnyFlatSpec with Matchers with LoneElement {

  import ArbFixtures.{Erg => _, id => arbId, _}
  import ZcSalePricing.Whole

  private val Erg = 1000000000L
  private val MinBox = ZcBoxes.MinBox
  private val SigUsd = ZcContracts.SigUsdId
  private val TokenA = "aa" * 32
  private val Junk = "cc" * 32

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 2))
  private val profitTo: Contract = wallet.contract

  private def world[A](f: ZcSaleWorld => A): A = client.execute { ctx: BlockchainContext => f(new ZcSaleWorld(ctx, wallet, ctx.getHeight + 1)) }
  private def states(pools: ArbPoolEntry*): Map[String, ArbPool] = pools.map(p => p.nft -> p.pool).toMap
  private def poolA(w: ZcSaleWorld, erg: Long, n: Int = 1, perErg: Long = 1000L): ArbPoolEntry =
    entry(w.ctx, nativePool(w.ctx, arbId(n), TokenA, erg, erg / Erg * perErg))
  private def poolUsd(w: ZcSaleWorld, erg: Long, n: Int = 2): ArbPoolEntry = entry(w.ctx, nativePool(w.ctx, arbId(n), SigUsd, erg, erg / Erg * 200L))

  // ─── the size of a part ────────────────────────────────────────────────────

  "The part bought" should "earn at least what is asked, and as much as any other size there is" in world { w =>
    val random = new Random(5L)
    var (whole, parts, none) = (0, 0, 0)
    (1 to 250).foreach { run =>
      val m = if (random.nextBoolean()) ZcMarket.Erg else ZcMarket.SigUsd
      val worth = math.pow(10, 0.5 + 2.5 * random.nextDouble())
      val depth = (worth * math.pow(10, -0.7 + 2 * random.nextDouble())).toLong.max(2L) * Erg
      val (a, usd) = (poolA(w, depth), poolUsd(w, 1000000L * Erg))
      val percent = random.nextInt(4)
      val lot = Seq(TokenA -> (worth * 1000).toLong) ++ (if (random.nextBoolean()) Seq(Junk -> 1L) else Nil)
      val repayment = worth * (0.3 + 0.6 * random.nextDouble())
      val s: ZcPartSale = (m, random.nextBoolean()) match {
        case (ZcMarket.Erg, true) => w.loan(m, (repayment * Erg).toLong, MinBox, lot, since = random.nextInt(120))
        case (ZcMarket.Erg, _) => w.slot(m, (repayment * Erg).toLong, 0L, lot, since = random.nextInt(170))
        case (_, true) => w.loan(m, (repayment * 200).toLong.max(1L), 2 * MinBox, lot, since = random.nextInt(120))
        case _ => w.slot(m, (repayment * 200).toLong.max(1L), 2 * MinBox, lot, since = random.nextInt(170))
      }
      // Both pools at once, as in rounds on a stake with no end of ERG
      val buying = ZcBuying(ZcDirectSale.AnyCost, 6, 100000L, MinBox, percent)
      val plan = ZcCollateralArb.evaluatePart(s, states(a, usd), _ => Some(w.borrower), w.h, buying)

      /** What buying `p` nets by the pools' own quotes, over what is asked of it. */
      def score(p: ZcPart): (Double, Double) = {
        val kept = p.copy(leave = Set(Junk))
        val sold = kept.takes.filter(_.tokenId == TokenA).map(t => a.pool.quote(t.amount, xIn = false)).sum
        val sweep = if (kept.takes.exists(_.tokenId == Junk)) MinBox else 0L
        val cost = if (m == ZcMarket.Erg) p.pay else if (p.pay == 0L) 0L else usd.pool.swapFor(p.pay, xIn = true).fold(Long.MaxValue)(_.amountIn)
        val net = s.record.box.value.toDouble - ZcPartTransactions.outputErg(kept).toDouble + sold - sweep - (if (m == ZcMarket.Erg) 0L else cost)
        (net, net - cost * percent / 100.0)
      }
      val end = s.last(w.h)
      val sizes = end.toSeq.flatMap(e => (1 to 400).map(i => e.sold * i / 400)).flatMap(n => s.part(w.h, n)) ++ end
      val best = sizes.map(score).filter { case (net, over) => net >= MinBox && over > 0 }.sortBy(-_._2).headOption
      withClue(s"$run, $percent% of $s at ${w.h} on $depth: ")(plan match {
        case None => none += 1; best.map(_._2).getOrElse(0.0) should be <= 2.0 * MinBox
        case Some(found) =>
          val (net, over) = score(found.part.get.copy(leave = Set.empty))
          found.netProfit.toDouble shouldBe net +- 1000.0
          (net >= MinBox, over > 0.0) shouldBe ((true, true))
          // Within a thousandth of the best of 400 sizes, or of a box's nanoERG
          over should be >= best.fold(0.0)(_._2) * 0.999 - 2.0 * MinBox
          if (found.part.get.sold >= end.get.sold) whole += 1 else parts += 1
      })
    }
    Seq(whole, parts, none).foreach(_ should be >= 25)
  }

  it should "be all of a lot of too few units to divide, when no smaller part pays" in world { w =>
    // One token worth 3 ERG for a debt of 1.1: half the lot costs half of the price and brings nothing
    val rare = entry(w.ctx, nativePool(w.ctx, arbId(9), TokenA, 3000 * Erg, 1000L))
    def plan(s: ZcPartSale) = ZcCollateralArb.evaluatePart(s, states(rare), _ => Some(w.borrower), w.h, ZcBuying(10 * Erg, 3, 100000L, MinBox))
    val s = w.loan(ZcMarket.Erg, Erg, MinBox, Seq(TokenA -> 1L), since = 30L)
    val p = plan(s).get.part.get
    (p.takes, p.after, p.pay) shouldBe ((Seq(NodeAsset(TokenA, 1L)), 0L, s.whole(w.h).toLong))
    // The borrower gets what the price is over the debt
    ZcPartTransactions.back(p).get._1 shouldBe p.raised - 11 * Erg / 10
    // Of two, one is taken as soon as it pays, and the price needed for it is asked
    val two = plan(w.loan(ZcMarket.Erg, 3 * Erg, MinBox, Seq(TokenA -> 2L), since = 60L)).get.part.get
    (two.takes.loneElement.amount, two.after) shouldBe ((1L, Whole / 2))
  }

  "What a series is left with" should "never be a rest nobody would take, for want of the ERG its box needs" in world { w =>
    // One that takes any of it at one price, and one of a tenth of an ERG
    val (deep, small) = (poolA(w, 100000 * Erg), entry(w.ctx, nativePool(w.ctx, arbId(1), TokenA, Erg / 10, 100L)))
    def plan(units: Long, face: Long, since: Long, junk: Boolean = true, pool: ArbPoolEntry = deep) = ZcCollateralArb.evaluatePart(
      w.slot(ZcMarket.Erg, face, 0L, (TokenA -> units) +: (if (junk) Seq(Junk -> 1L) else Nil), since), states(pool), _ => None, w.h, ZcBuying(1000 * Erg, 6, 100000L, MinBox))
    // The junk comes along with the rest, at the cost of a box for it
    val p = plan(9000L, 5 * Erg, 60L).get
    (p.part.get.after, p.part.get.takes.map(_.tokenId), p.valuation.unpriced) shouldBe ((0L, Seq(TokenA, Junk), Vector(NodeAsset(Junk, 1L))))
    // Once free, a lot is still bought for what little a pool pays, and left only when it pays less than a box and the least profit
    plan(3L, 5 * Erg, 200L).get.part.get.pay shouldBe 0L
    plan(1L, 5 * Erg, 200L) shouldBe None
    // Every part bought on the way there leaves enough to pay for the last, or nothing
    val random = new Random(3L)
    var divided = 0
    (1 to 400).foreach { run =>
      val units = 1L + random.nextInt(60)
      val since = random.nextInt(180)
      val worth = units * Erg / 1000
      val pool = if (random.nextBoolean()) deep else small
      plan(units, (worth * (0.3 + random.nextDouble())).toLong.max(1L), since, junk = random.nextInt(4) > 0, pool).foreach { found =>
        val rest = found.part.get
        if (rest.after > 0L) divided += 1
        withClue(s"$run, $units units at $since: ")((rest.after == 0L ||
          rest.kept.filter(_.tokenId == TokenA).map(t => pool.pool.quote(t.amount, xIn = false)).sum >= 2 * MinBox) shouldBe true)
      }
    }
    // A lot larger than its pool still goes in parts
    val shallow = ZcCollateralArb.evaluatePart(w.slot(ZcMarket.Erg, 100 * Erg, 0L, Seq(TokenA -> 100000L, Junk -> 1L), 60L), states(poolA(w, 100 * Erg)),
      _ => None, w.h, ZcBuying(1000 * Erg, 6, 100000L, MinBox)).get.part.get
    (shallow.after > 0L, shallow.takes.map(_.tokenId)) shouldBe ((true, Seq(TokenA)))
    divided should be > 0
  }

  // ─── rounds on the stake ───────────────────────────────────────────────────

  /** Everything a block's rounds need, and what they made. Only the transaction that made each sale discloses its borrower. */
  private case class Built(w: ZcSaleWorld, sales: Seq[ZcPartSale], pools: Seq[ArbPoolEntry], stakeErg: Long, slots: Int = 60, percent: Int = 1,
                           broken: Seq[NodeBox] = Nil, reserve: Int => Boolean = _ => true) {
    val stake: InputUTXO = SigmaFiBoxes.input(arbStakeBox(w.ctx, wallet, stakeErg), w.ctx).get
    var refused: Vector[String] = Vector.empty
    private var asked = 0
    private val made: Seq[NodeBox] = sales.map(_.record.box) ++ broken
    private val resolver: ZcResolver = {
      val chain = new ScriptedChain
      doAnswer(inv => { val id = inv.getArgument[String](0)
        Success(made.find(_.transactionId == id).map(b => IndexedTransaction(id, Seq.empty, Seq.empty,
          Seq(IndexedBox(b.copy(ergoTree = w.borrower.ergoTreeHex), "", w.h - 5, 1L)), w.h - 5, 1, "", 0L, 0, 0L, 100)))
      }).when(chain.api).indexedTransactionById(anyString())
      new ZcResolver(() => chain.api, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    }
    private val began = System.nanoTime()
    val done: ZcCollateralArb.OnStake = ZcCollateralArb.buildAll(w.ctx, wallet,
      ZcBook.seeded(w.h - 1, "00" * 32, made.map(b => ZcEntry(ZcBoxes.read(b).get, w.h - 5)), Seq.empty, cut = false), resolver, ArbBasis.Empty, Vector.empty,
      states(pools: _*), pools.map(p => p.nft -> (Left(p.box) -> None)).toMap, stake, None, w.h,
      ZcCollateralArb.StakeLimits(slots, stakeErg, 0L, MinBox, percent, 100000L, Deadline.now + 20.seconds, Deadline.now + 20.seconds), profitTo,
      reserve = _ => { asked += 1; reserve(asked) }, refused = Set.empty, onRefuse = refused :+= _)
    val millis: Long = (System.nanoTime() - began) / 1000000L
    val bundles: Vector[CandidateBundle] = done.bundles
    val txs: Vector[node.model.NodeTransaction] = bundles.flatMap(_.members).map(m =>
      NodeCodecs.transaction(new com.google.gson.JsonParser().parse(m.json).getAsJsonObject))
    def outputs: Vector[NodeBox] = txs.flatMap(_.outputs)
    private val spent = txs.flatMap(_.inputs.map(_.boxId)).toSet
    /** The sales' boxes as this block leaves them. */
    def left: Vector[ZcRecord] = (made ++ outputs).filterNot(b => spent(b.boxId)).flatMap(b => ZcBoxes.read(b)).toVector
    def profit: Long = bundles.flatMap(_.capital).map(_.value).sum

    /** That a node would take the block, and that the stake is back whole at the end of it. */
    def checked: Built = {
      val known = (made ++ pools.map(_.box)).map(_.boxId).toSet + stake.id.toString
      txs.foldLeft((known, Set.empty[String])) { case ((there, ids), tx) =>
        withClue(s"${tx.id} spends what is not there: ")(tx.inputs.map(_.boxId).filterNot(there) shouldBe empty)
        (there -- tx.inputs.map(_.boxId) ++ tx.outputs.map(_.boxId), ids + tx.id)
      }
      // Each bundle names every transaction of another it builds on, or the block could take it alone
      bundles.foreach { b =>
        val own = b.members.map(_.id).toSet
        val from = b.members.flatMap(_.inputIds).flatMap(id => txs.find(_.outputs.exists(_.boxId == id))).map(_.id).filterNot(own).toSet
        from.diff(b.packageParents.toSet) shouldBe empty
      }
      if (bundles.isEmpty) done.carry.id shouldBe stake.id
      else {
        val back = outputs.filter(o => o.ergoTree == stake.contract.ergoTreeHex && !spent(o.boxId)).loneElement
        (back.value, back.assets, back.boxId) shouldBe ((stakeErg, Seq.empty, done.carry.id.toString))
        bundles.init.foreach(_.capital shouldBe empty)
        val gain = bundles.last.capital.loneElement
        gain.value should be >= MinBox
        outputs.count(o => o.boxId == gain.box.id.toString && o.assets.isEmpty) shouldBe 1
      }
      txs.size should be <= slots
      this
    }
  }

  "A loan of 200 ERG in one token, backed by another" should "be settled in one block on a stake of 10 ERG" in world { w =>
    // 150% of it in collateral, sold at 131%, on 20,000 ERG a side of both pools, which cannot share a transaction
    val s = w.loan(ZcMarket.SigUsd, 40000L, 2 * MinBox, Seq(TokenA -> 300000L), since = 75L)
    val b = Built(w, Seq(s), Seq(poolA(w, 20000 * Erg), poolUsd(w, 20000 * Erg)), 10 * Erg).checked
    val vault = b.left.loneElement.asInstanceOf[ZcSettlement]
    (vault.state, vault.proceeds) shouldBe ((ZcVaultState.Plain, Seq(NodeAsset(SigUsd, 44000L))))
    // The rest is the borrower's, whom only the transaction that started the sale discloses
    val back = b.outputs.filter(_.ergoTree == w.borrower.ergoTreeHex).loneElement
    back.assets.loneElement.tokenId shouldBe TokenA
    back.assets.loneElement.amount should be > 40000L
    // What each round earns goes round with the stake
    b.bundles.size should (be > 5 and be < 20)
    b.profit should be > 20 * Erg
    info(s"${b.bundles.size} rounds, ${b.txs.size} transactions, ${b.millis} ms")
  }

  "What such a sale left a share vault or a series" should "be sold whole the same way" in world { w =>
    val pools = Seq(poolA(w, 20000 * Erg), poolUsd(w, 20000 * Erg))
    val vault = Built(w, Seq(w.shares(ZcMarket.SigUsd, 40000L, 2 * MinBox, Seq(TokenA -> 250000L), since = 40L)), pools, 10 * Erg).checked
    val sold = vault.left.loneElement.asInstanceOf[ZcShareVault]
    (sold.state, ZcRules.currencyHeld(sold)) should (be >= ((Option(2.toByte), 32000L)) and be <= ((Option(2.toByte), 32100L)))
    vault.bundles.size should be > 5

    val slot = Built(w, Seq(w.slot(ZcMarket.SigUsd, 40000L, 2 * MinBox, Seq(TokenA -> 250000L), since = 40L)), pools, 10 * Erg).checked
    val done = slot.left.loneElement.asInstanceOf[ZcSeriesSlot]
    (done.ready, ZcSeriesMath.held(done) >= 32000) shouldBe ((true, true))
    slot.bundles.size should be > 5
  }

  it should "go on through other pools once the first is as dear, which earns more than any of them alone" in world { w =>
    def lot = w.loan(ZcMarket.Erg, 400 * Erg, MinBox, Seq(TokenA -> 800000L), since = 60L)
    val Seq(one, two, three) = Seq(1500L, 1000L, 600L).zipWithIndex.map { case (erg, i) => poolA(w, erg * Erg, n = 11 + i) }
    val alone = Seq(one, two, three).map(p => Built(w, Seq(lot), Seq(p), 500 * Erg).checked.profit)
    val all = Built(w, Seq(lot), Seq(one, two, three), 500 * Erg).checked
    all.profit should be > alone.max * 5 / 4
    all.txs.flatMap(_.inputs.map(_.boxId)).count(id => Seq(one, two, three).exists(_.box.boxId == id)) shouldBe 3
    // The three sold as one pool of all their depth would bring no more, and this comes near that
    val together = Built(w, Seq(lot), Seq(poolA(w, 3100 * Erg, n = 20)), 500 * Erg).checked
    all.profit should (be <= together.profit + Erg / 10 and be >= together.profit * 9 / 10)
  }

  "A sale one pool could end" should "still be divided over two, which leaves more" in world { w =>
    // Repays 100 ERG, and 147 ERG of TokenA end its sale for 110
    def lot = w.loan(ZcMarket.Erg, 100 * Erg, MinBox, Seq(TokenA -> 200000L), since = 60L)
    val pools = Seq(poolA(w, 1000 * Erg, n = 11), poolA(w, 1000 * Erg, n = 12))
    val alone = Built(w, Seq(lot), pools.take(1), 200 * Erg).checked
    val both = Built(w, Seq(lot), pools, 200 * Erg).checked
    Seq(alone, both).foreach(_.left.loneElement.asInstanceOf[ZcSettlement].state shouldBe ZcVaultState.Plain)
    (alone.bundles.size, both.bundles.size) shouldBe ((1, 2))
    // Half through each moves both prices half as far: about 26 ERG instead of 17
    both.profit should be > alone.profit * 14 / 10
    // Beside a pool too small to matter there is one purchase
    Built(w, Seq(lot), Seq(pools.head, poolA(w, Erg, n = 13)), 200 * Erg).checked.bundles should have size 1
  }

  "A round that fails" should "cost only itself, and leave the rounds before it whole" in world { w =>
    val pools = Seq(poolA(w, 20000 * Erg), poolUsd(w, 20000 * Erg))
    def lot = w.loan(ZcMarket.SigUsd, 40000L, 2 * MinBox, Seq(TokenA -> 300000L), since = 75L)
    val full = Built(w, Seq(lot), pools, 10 * Erg).checked.bundles.size
    // The box a round leaves cannot be noted, at any of them
    (1 to full).foreach { n =>
      val b = Built(w, Seq(lot), pools, 10 * Erg, reserve = _ != n).checked
      withClue(s"stopped at $n: ")(b.bundles.size shouldBe n - 1)
    }
    // Nothing is bought when the stake they return cannot be
    Built(w, Seq(lot), pools, 10 * Erg, reserve = _ <= full).checked.bundles shouldBe empty
    // Collateral that does not hash to its id looks better than the rest, and is left out for it
    val bad = w.loan(ZcMarket.SigUsd, 1000L, 2 * MinBox, Seq(TokenA -> 30000L), since = 75L).record.box.copy(boxId = "ee" * 32)
    val beside = Built(w, Seq(lot), pools, 10 * Erg, broken = Seq(bad)).checked
    (beside.bundles.size, beside.refused) shouldBe ((full, Vector("ee" * 32)))
  }

  "A block's limits" should "end the rounds in time for the stake to come back" in world { w =>
    val pools = Seq(poolA(w, 200000 * Erg), poolUsd(w, 200000 * Erg))
    def lot = w.loan(ZcMarket.SigUsd, 4000000L, 2 * MinBox, Seq(TokenA -> 30000000L), since = 85L)
    Seq(2, 3, 7, 60).foreach { slots =>
      val b = Built(w, Seq(lot), pools, 10 * Erg, slots = slots).checked
      withClue(s"$slots transactions: ")(b.bundles.size shouldBe slots / 3)
    }
  }
}
