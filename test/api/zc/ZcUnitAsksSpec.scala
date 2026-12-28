package api.zc

import api.LithosApiErrors.{LithosBadRequest, LithosNotFound}
import mutations.NodeWallet
import node.model.NodeAsset
import org.ergoplatform.appkit.BlockchainContext
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json._
import sigmafi.zc.ZcMarket
import support.FakeNodeContext
import transactions.batching.sigmafi.zc._

/**
 * Asks of pooled units in the reads: listed with `markets=all` alone, with their pool and what stands behind them, and
 * nothing the web panel reads changed by them.
 */
class ZcUnitAsksSpec extends AnyFlatSpec with Matchers with LoneElement {

  import ZcFixtures._
  import ZcMarketFixtures.H

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))

  /** An ERG series past its cutoff with a good loan and a repaid one, and an ask of half its units by this wallet. */
  private case class Shown(w: ZcSeriesWorld, cutoff: Int) {
    val Seq(good, repaid) = Seq("81", "11").map(b => w.loan(b * 32))
    val pool = w.pool(Seq(good, repaid))
    val ask = w.ask(10 * Erg, w.supply / 2, by = hashOf(party(1)))
    val boxes = Seq(pool, ask, good.slot, good.bond, repaid.slot, w.settled(repaid, liquidated = false))
    val reads: ZcReads = ZcPanelWorld.reads(boxes, Map(w.units -> w.spent(w.minting)), Seq(NodeAsset(w.units, 7L)))
  }
  private def shown[A](cutoff: Int = H - 10)(f: Shown => A): A =
    // The offers of the panel's market ask a floor of 150%, so the series does too
    client.execute { ctx: BlockchainContext => f(Shown(new ZcSeriesWorld(ctx, wallet, ZcMarket.Erg, cutoff, _.updated(5, 15000L)), cutoff)) }

  private val every = ZcFilters(coverage = 0L, matchable = false)
  private def rows(j: JsObject): Seq[JsObject] = (j \ "items").as[Seq[JsObject]]
  private def ids(j: JsObject): Seq[String] = rows(j).map(i => (i \ "boxId").as[String])

  "An ask of units" should "be listed with markets=all, with its pool, what it repays and the loans that do not count" in shown() { s =>
    import s._
    val row = rows(reads.asks("ERG", every, None, None, None, None, None, all = true)).find(i => (i \ "boxId").as[String] == ask.boxId).get
    (row \ "kind").as[String] shouldBe "units"
    (row \ "status").as[String] shouldBe "ok"
    ((row \ "coverBps").toOption, (row \ "bond").toOption) shouldBe ((Some(JsNull), Some(JsNull)))
    val series = (row \ "series").as[JsObject]
    val all = w.repays(Seq(good))
    ((series \ "seriesId").as[String], (series \ "poolBoxId").as[String], (series \ "maturity").as[Long]) shouldBe
      ((w.units, pool.boxId, w.maturity.toLong))
    ((series \ "repays" \ "all").as[String], (series \ "repays" \ "units").as[String]) shouldBe ((all.toString, (all / 2).toString))
    ((series \ "loans" \ "count").as[Int], (series \ "loans" \ "counted").as[Int]) shouldBe ((2, 1))
    val left = (series \ "loans" \ "left").as[Seq[JsObject]].loneElement
    ((left \ "slotBoxId").as[String], (left \ "reason").as[String]) shouldBe ((repaid.slot.boxId, "it was repaid and is not swept yet"))
    ((row \ "quote" \ "cost").as[String], (row \ "quote" \ "face").as[String]) shouldBe (((10 * Erg).toString, (all / 2).toString))
    (row \ "quote" \ "yieldBps").as[Long] should be > 0L
    ids(reads.asks("ERG", every.copy(kind = "units"), None, None, None, None, None, all = true)) shouldBe Seq(ask.boxId)
  }

  it should "otherwise only be counted" in shown() { s =>
    import s._
    val plain = reads.asks("ERG", every, None, None, None, None, None)
    ids(plain) should not contain ask.boxId
    (plain \ "hiddenUnits").as[Int] shouldBe 1
    (the[LithosBadRequest] thrownBy reads.asks("ERG", every.copy(kind = "units"), None, None, None, None, None)).reason should include("markets=all")
    // The ask, and the units this wallet holds
    (reads.portfolio() \ "hiddenMarkets" \ "series").as[Int] shouldBe 2
    (reads.portfolio(all = true) \ "open" \ "asks").as[Seq[JsObject]].map(i => (i \ "boxId").as[String]) should contain(ask.boxId)
    (reads.search(ask.boxId.take(8)) \ "hits").as[Seq[JsObject]] shouldBe empty
    (reads.search(ask.boxId.take(8), all = true) \ "hits").as[Seq[JsObject]] should have size 1
    (the[LithosNotFound] thrownBy reads.lookup(ask.boxId)).reason should include("markets=all")
    (reads.lookup(ask.boxId, all = true) \ "record" \ "kind").as[String] shouldBe "units"
    // The pool's own boxes, and the units, whose id is their mint request's
    Seq(pool.boxId, good.slot.boxId, w.units).foreach(x =>
      (the[LithosNotFound] thrownBy reads.lookup(x)).reason should include("part of a series pool"))
  }

  it should "leave every answer the panel reads as it was, but for the offers that now buy it" in shown() { s =>
    val before = ZcPanelWorld.answers(ZcPanelWorld.reads())
    val now = ZcPanelWorld.answers(s.reads)
    def settled(j: JsObject): JsObject =
      // Which offer takes the order first moves too, since one of them now spends on units before it
      j - "hiddenMarkets" - "hiddenUnits" - "searched" - "first" + ("at" -> ((j \ "at").as[JsObject] - "revision"))
    before.keySet shouldBe now.keySet
    before.toSeq.sortBy(_._1).filterNot(_._1 == "matches offer").foreach { case (call, was) => withClue(s"$call: ") {
      val same = if (call != "portfolio") settled(now(call)) else settled(now(call)) + ("wallet" -> (was \ "wallet").get)
      same shouldBe settled(was)
    }}
    // The units this wallet holds are a plain token to it
    (now("portfolio") \ "wallet" \ "tokens").as[Seq[JsObject]].filter(t => (t \ "tokenId").as[String] == s.w.units)
      .map(t => (t \ "kind").as[String]) shouldBe Seq("token")
    def buys(j: JsObject) = (j \ "buys").as[Seq[JsObject]]
    val (units, others) = buys(now("matches offer")).partition(b => (b \ "kind").asOpt[String].contains("units"))
    units.map(b => (b \ "askId").as[String]) shouldBe Seq(s.ask.boxId)
    others shouldBe buys(before("matches offer"))
  }

  it should "be paused while no offer can buy it" in {
    def standing(cutoff: Int): (String, Seq[String]) = shown(cutoff) { s =>
      val row = rows(s.reads.asks("ERG", every, None, None, None, None, None, all = true)).find(i => (i \ "boxId").as[String] == s.ask.boxId).get
      ((row \ "status").as[String], (row \ "reasons").as[Seq[String]])
    }
    standing(H + 2) shouldBe (("paused", Seq("beforeCutoff")))
    standing(H + 1) shouldBe (("ok", Seq.empty))
    // The series matures 20,000 blocks after its cutoff
    standing(H + 1 - 20000) shouldBe (("paused", Seq("matured")))
  }

  it should "be paused when no offer buys units of a series on its terms, and say why" in client.execute { ctx: BlockchainContext =>
    val s = Shown(new ZcSeriesWorld(ctx, wallet, ZcMarket.Erg, H - 10, _.updated(16, 10499L)), H - 10)
    val row = rows(s.reads.asks("ERG", every, None, None, None, None, None, all = true)).find(i => (i \ "boxId").as[String] == s.ask.boxId).get
    ((row \ "status").as[String], (row \ "reasons").as[Seq[String]]) shouldBe (("paused", Seq("seriesState")))
    (row \ "checks").as[Seq[JsObject]].map(c => (c \ "detail").as[String]).mkString should include("its auction opens at 10499 bps")
  }

  "An ask of a token in a forged pool" should "stay an unproven claim, flagged" in client.execute { ctx: BlockchainContext =>
    val w = new ZcSeriesWorld(ctx, wallet, ZcMarket.Erg, H - 10)
    val ask = w.ask(10 * Erg)
    val z = ZcPanelWorld.reads(Seq(w.pool(Nil), ask))
    val row = rows(z.asks("ERG", every, None, None, None, None, None)).find(i => (i \ "boxId").as[String] == ask.boxId).get
    ((row \ "status").as[String], (row \ "reasons").as[Seq[String]]) shouldBe (("flagged", Seq("origin")))
  }

  "An offer's record" should "say whether it buys pooled units" in {
    import ZcMarketFixtures.ergOffer
    val z = ZcPanelWorld.reads(Seq(ergOffer(id(901)), ergOffer(id(902), rules = offerRules(pooled = false)),
      ergOffer(id(903), rules = ZcBoxes.offerRules(offerRules().take(64), Some("11" * 32)))))
    val any = every.copy(coverage = 15000L)
    val said = rows(z.offers("ERG", any, None, None, None, None, None)).map(o => (o \ "boxId").as[String] -> (o \ "pooledUnits").get).toMap
    Seq(901, 902, 903).map(n => said(id(n))) shouldBe Seq(JsTrue, JsFalse, JsString("unknown"))
    val buying = ids(z.offers("ERG", any.copy(kind = "units"), None, None, None, None, None))
    buying should contain(id(901))
    buying should contain noneOf (id(902), id(903))
  }

  "A draft offer" should "buy pooled units unless told not to" in {
    val body = Json.obj("market" -> "SigUSD", "capital" -> "100000", "minYieldBps" -> 500, "floorBps" -> 13000)
    def rule(more: JsObject) = ZcDrafts.offerOf(body ++ more, H).unitRule
    val pinned = Some(expr(sigmafi.zc.ZcExpression.SeriesUnitClaim, ZcMarket.SigUsd))
    Seq(Json.obj(), Json.obj("pooledUnits" -> true), Json.obj("pooledUnits" -> JsNull)).map(rule) shouldBe Seq.fill(3)(pinned)
    rule(Json.obj("pooledUnits" -> false)) shouldBe None
    (the[LithosBadRequest] thrownBy rule(Json.obj("pooledUnits" -> "no"))).reason should include("pooledUnits")
  }

  "A draft ask of units" should "sell at a fixed price, a raw unit of the currency at a time" in client.execute { ctx: BlockchainContext =>
    Seq(ZcMarket.Erg, ZcMarket.SigUsd).foreach { market =>
      val w = new ZcSeriesWorld(ctx, wallet, market, H - 10)
      def matcher(mint: Option[ZcOrigin]) = new ZcMatcher(ZcMarketBook.of(ZcView(w.book(H, w.oracle(H - 3), w.pool(Nil)), None, 0L)), _ => mint)
      val proven = matcher(ZcBoxes.read(w.minting).map(ZcOrigin.of(_, "ab" * 32, Some(H - 100))))
      val body = Json.obj("tokenId" -> w.units, "units" -> w.supply.toString, "pricing" -> Json.obj("kind" -> "fixed", "price" -> "1000"))
      val ask = ZcDrafts.askOf(body, proven)
      (ask.script.kind, ask.market) shouldBe ((sigmafi.zc.ZcKind.SaleOrder, market))
      // A million raw units to the cent in SigUSD, one to the nanoERG in ERG
      ZcRules.minFill(ask) shouldBe (if (market == ZcMarket.Erg) 1L else 1000000L)
      ZcRules.minFill(ZcDrafts.askOf(body ++ Json.obj("minFill" -> "5"), proven)) shouldBe 5L
      def refused(more: JsObject, m: ZcMatcher = proven) = (the[LithosBadRequest] thrownBy ZcDrafts.askOf(body ++ more, m)).reason
      refused(Json.obj("pricing" -> Json.obj("kind" -> "yield", "startBps" -> 500))) should include("fixed price only")
      refused(Json.obj("saleGuard" -> Json.obj("ratioBps" -> 15000))) should include("fixed price only")
      refused(Json.obj("paidIn" -> (if (market == ZcMarket.Erg) "SigUSD" else "ERG"))) should include(s"sell for $market")
      refused(Json.obj(), matcher(None)) should include("claims nothing")
      refused(Json.obj(), matcher(Some(ZcMarketFixtures.unitOrigin(w.units)))) should include("no series mint")
    }
  }
}
