package api.zc

import api.LithosApiErrors.{LithosBadRequest, LithosNotFound}
import mutations.NodeWallet
import node.model.{NodeAsset, NodeBox}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json._
import sigmafi.zc.{ZcKind, ZcMarket}
import support.FakeNodeContext
import transactions.batching.sigmafi.zc._
import work.lithos.mutations.UTXO

/** Series pools in the reads: their own calls, and what the calls across markets show of them with `markets=all` alone. */
class ZcSeriesReadsSpec extends AnyFlatSpec with Matchers with LoneElement {

  import ZcFixtures._
  import ZcMarketFixtures.H

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val Junk = "77" * 32

  /** A series taking deposits, with a live loan and `lost` ones at auction, a deposit resting for it, and a pool nobody minted. */
  private case class Shown(w: ZcSeriesWorld, lost: Boolean) {
    val Seq(good, bad) = Seq("81", "11").map(b => w.loan(b * 32))
    private val cash = w.pulled(bad)
    val onSale: NodeBox = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), cash.value, Seq(w.tok(w.marker, 1L), w.tok(Junk, 5L)),
      (4 to 9).map(i => ErgoValue.fromHex(cash.additionalRegisters.get(i).get).asInstanceOf[ErgoValue[_]])
        .updated(0, ZcSaleFixtures.counted(ZcSalePricing.Whole / 2)).updated(1, ZcSaleFixtures.counted(1000000L)).updated(4, longs(ZcBoxes.read(cash).collect { case s: ZcSeriesSlot => s }.get.terms.updated(9, H - 40L): _*))))
    val pool: NodeBox = w.pool(if (lost) Seq(good, bad) else Seq(good))
    val order: NodeBox = w.seeded(ZcSeriesTransactions.restingOrder(ZcBoxes.read(pool).collect { case p: ZcSeriesPool => p }.get, 0L, 3 * Erg, 3 * Erg, 7L,
      5000000L, H + 50L, hashOf(party(1))))
    val forged: NodeBox = w.pool(Nil, series = "ee" * 32, slotToken = "ef" * 32)
    private val boxes = Seq(pool, good.slot, good.bond, order, forged) ++ (if (lost) Seq(onSale) else Nil)
    def named(names: Map[String, String]): ZcReads =
      ZcPanelWorld.reads(boxes, Map(w.units -> w.spent(w.minting)), Seq(NodeAsset(w.units, w.supply / 4)), names)
    val reads: ZcReads = named(Map.empty)
  }
  private def shown[A](lost: Boolean = false)(f: Shown => A): A = client.execute { ctx: BlockchainContext =>
    f(Shown(new ZcSeriesWorld(ctx, wallet, ZcMarket.Erg, H, _.updated(6, H + 100L)), lost)) }

  "The series list" should "hold every series its mint proves, with its price, and count the rest" in shown() { s =>
    import s._
    val list = reads.series(None, None, None)
    (list \ "unverified").as[Int] shouldBe 1
    val row = (list \ "items").as[Seq[JsObject]].loneElement
    val p = ZcBoxes.read(pool).collect { case x: ZcSeriesPool => x }.get
    ((row \ "seriesId").as[String], (row \ "phase").as[String], (row \ "circulating").as[String]) shouldBe ((w.units, "deposits", p.supply.toString))
    (row \ "value").as[String] shouldBe ZcSeriesMath.value(p, H).toString
    // One unit of nine decimals is worth its part of the pool, scaled by a million
    BigInt((row \ "unitPrice" \ "scaled").as[String]) / (row \ "unitPrice" \ "scale").as[Long] shouldBe ZcSeriesMath.worth(p, 1000000000L, H)
    ((row \ "deposits" \ "open").as[Boolean], (row \ "deposits" \ "safe").as[Boolean]) shouldBe ((true, true))
    ((row \ "loans" \ "count").as[Int], (row \ "loans" \ "live").as[Int], (row \ "restingOrders" \ "deposits").as[Int]) shouldBe ((1, 1, 1))
    (row \ "terms" \ "maturity").as[Long] shouldBe w.maturity
    (row \ "rules" \ "pricing" \ "known").as[Boolean] shouldBe true
    (row \ "positions").toOption shouldBe None
    (reads.series(Some("SigUSD"), None, None) \ "items").as[Seq[JsObject]] shouldBe empty
    (the[LithosBadRequest] thrownBy reads.series(Some("LIT"), None, None)).reason should include("LIT")
  }

  it should "say a deposit is unsafe while a default is unswept, and price the lot" in shown(lost = true) { s =>
    import s._
    val one = (reads.seriesById(w.units) \ "series").as[JsObject]
    (one \ "deposits" \ "safe").as[Boolean] shouldBe false
    (one \ "deposits" \ "reason").as[String] should include("could pay for a loss")
    (one \ "warnings").as[Seq[String]].loneElement should include("1 of the series' 2 loans")
    val positions = (one \ "positions").as[Seq[JsObject]].map(p => (p \ "state").as[String] -> p).toMap
    positions.keySet shouldBe Set("live", "atAuction")
    val slot = ZcBoxes.read(onSale).collect { case x: ZcSeriesSlot => x }.get
    // Half of the lot is left, at half of the price of all of it
    slot.left shouldBe ZcSalePricing.Whole / 2
    (positions("atAuction") \ "sale" \ "priceNow").as[String] shouldBe ZcPartSale.of(slot).get.last(H).get.pay.toString
    val order0 = (one \ "orders").as[Seq[JsObject]].loneElement
    ((order0 \ "action").as[String], (order0 \ "mine").as[Boolean], (order0 \ "minimum").as[String]) shouldBe (("deposit", true, "7"))
    (reads.seriesById(w.units, includeOwn = false) \ "series" \ "orders" \ 0 \ "mine").as[Boolean] shouldBe false
    (the[LithosNotFound] thrownBy reads.seriesById("ee" * 32)).reason should include("unverified")
    an[LithosNotFound] should be thrownBy reads.seriesById("dd" * 32)
  }

  "Calls across markets" should "show series with markets=all, and only count them without" in shown(lost = true) { s =>
    import s._
    (reads.auctions(None, all = true) \ "positions").as[Seq[JsObject]].map(p => (p \ "boxId").as[String]) shouldBe Seq(onSale.boxId)
    val plain = reads.auctions(None)
    ((plain \ "positions").toOption, (plain \ "hiddenMarkets" \ "series").as[Int]) shouldBe ((None, 1))

    val held = (reads.portfolio(all = true) \ "series").as[Seq[JsObject]].loneElement
    val p = ZcBoxes.read(pool).collect { case x: ZcSeriesPool => x }.get
    ((held \ "units").as[String], (held \ "worth").as[String]) shouldBe (((w.supply / 4).toString, ZcSeriesMath.worth(p, w.supply / 4, H).toString))
    (reads.portfolio(all = true) \ "open" \ "seriesOrders").as[Seq[JsObject]].map(o => (o \ "boxId").as[String]) shouldBe Seq(order.boxId)
    ((reads.portfolio() \ "series").toOption, (reads.portfolio() \ "open" \ "seriesOrders").toOption) shouldBe ((None, None))
    (reads.portfolio() \ "hiddenMarkets" \ "series").as[Int] shouldBe 2

    def asset(id: String, all: Boolean) = (reads.assets(Seq(id), all = all) \ "tokens" \ id).as[JsObject]
    ((asset(w.units, all = true) \ "kind").as[String], (asset(w.units, all = true) \ "series" \ "seriesId").as[String]) shouldBe (("seriesUnit", w.units))
    (asset(w.units, all = true) \ "series" \ "code").as[String] shouldBe w.marker.take(6).toUpperCase
    // Its own name passes, and another series' is flagged
    Seq(s"ZC Pool Series #${w.marker.take(6).toUpperCase}" -> Seq.empty[String], s"ZC Pool Series: ${w.marker.take(6).toUpperCase}" -> Seq.empty[String],
      "ZC Pooled Bond Series" -> Seq.empty[String], "ZC Pool Series #000000" -> Seq("name"))
      .foreach { case (name, flags) =>
        val token = named(Map(w.units -> name)).assets(Seq(w.units), all = true) \ "tokens" \ w.units
        withClue(name)(((token \ "name").as[String], (token \ "flags").as[Seq[String]]) shouldBe ((name, flags)))
      }
    ((asset(w.units, all = false) \ "kind").as[String], (asset(w.units, all = false) \ "hidden").as[JsObject]) shouldBe
      (("token", Json.obj("market" -> "ERG", "kind" -> "seriesUnit")))
    // A pool box nobody minted proves nothing of its token
    ((asset("ee" * 32, all = true) \ "kind").as[String], (asset("ee" * 32, all = false) \ "hidden").toOption) shouldBe (("token", None))

    (reads.search(w.units.take(8), all = true) \ "hits").as[Seq[JsObject]].map(h => (h \ "type").as[String]) shouldBe Seq("series")
    (reads.search(w.units.take(8)) \ "hits").as[Seq[JsObject]] shouldBe empty
    Seq(w.units -> "series", pool.boxId -> "series", onSale.boxId -> "position", order.boxId -> "seriesOrder").foreach { case (id, kind) =>
      (reads.lookup(id, all = true) \ "type").as[String] shouldBe kind
      (the[LithosNotFound] thrownBy reads.lookup(id)).reason should include("markets=all")
    }
  }
}
