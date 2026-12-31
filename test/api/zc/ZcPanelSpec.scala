package api.zc

import node.model.{IndexedBox, NodeAsset, NodeBox, NodeRegisters}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json._
import sigmafi.zc.{ZcExpression, ZcKind, ZcMarket}
import transactions.batching.sigmafi.zc._

import scala.io.Source

/**
 * The web panel knows ERG and SigUSD alone and reads any other market as SigUSD with 2 decimals. So every answer it reads
 * keeps the fields client 1.1.1 gave, and holds nothing of a token market unless it is asked for with `markets=all`.
 */
class ZcPanelSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement {

  import ZcFixtures._
  import ZcMarketFixtures._

  private val lit = ZcMarket.Lit
  private val LitId = lit.tokenId.get
  private val (litBond, litSettled, litShare) = (id(830), id(832), id(840))
  /** A LIT loan whose collateral is on sale. */
  private val litOnSale = id(850)

  private def litOrder(boxId: String, borrower: Int = 1): NodeBox = box(boxId, tree(ZcKind.Order, lit), 9 * Erg, Seq(id(700) -> 5L),
    regs(longs(1100L, 0L, 1000000L, 1749600L, H + 5000L, 5000000L, 0L), tokens(LitId -> 1000L), bytes(hashOf(party(borrower))),
      bytes(expr(ZcExpression.AuctionLiquidation))))

  private def bondOf(boxId: String, asset: String, maturity: Long): NodeBox =
    box(boxId, tree(ZcKind.Bond, lit), 9 * Erg, Seq(asset -> 2L, id(700) -> 5L), regs(bytes(asset), bytes(hashOf(party(1))),
      longs(1100L, 0L, 1000000L, maturity, H + 5000L, 5000000L, 0L), tokens(LitId -> 1000L),
      bytes(expr(ZcExpression.AuctionLiquidation)), longs(50000000L, H - 1000L, maturity)))

  /** One of each LIT box, all of them this wallet's where a box names someone. */
  private val litBoxes = Seq(litOrder("c0ffee" + id(801).drop(6)), bondOf(id(831), litBond, H - 100L),
    box(id(833), tree(ZcKind.BondVault), 2 * Erg, Seq(litSettled -> 2L, LitId -> 1100L), regs(bytes(id(834)), byte(1))),
    shareVault(id(841), litShare, litBond).copy(additionalRegisters = regs(bytes(litBond), longs(100000000L, 100000000L, 5000000L),
      byte(0), longs(1100L, 10000L, 9000L, 720L, 2160L, 100L, 0L), bytes(LitId))),
    // A claim on the LIT bond sold for ERG, and another for LIT
    ask(id(842), litBond, 1L, Erg, 1L, seller = 1),
    box(id(843), tree(ZcKind.SaleOrder, lit), 3000000L, Seq(litBond -> 1L), regs(bytes(hashOf(party(1))), longs(900L, 1L, 1L, H + 5000L))),
    box(id(846), tree(ZcKind.DutchAuctionVault), 3 * Erg, Seq(id(845) -> 1001L, LitId -> 5L, id(700) -> 50L), regs(bytes(id(847)),
      longs(1000L, 1000L, 5000000L), byte(1), longs(1100L, 10000L, 9000L, 720L, 2160L, Long.MaxValue, H - 100L, ZcSalePricing.Whole, 5L), bytes(LitId))),
    box(id(851), tree(ZcKind.BondVault), 9 * Erg, Seq(litOnSale -> 2L, id(700) -> 5L), regs(Seq(bytes(id(852)), byte(1)) ++
      ZcSaleFixtures.saleRegisters(lit, 1100L, 30000L, H - 60L, ZcSalePricing.Whole, 0L, hashOf(party(1))): _*)))

  private def spent(b: NodeBox, tx: String) = IndexedBox(b, "", H - 1001, 1L, Some(tx * 32), Some(H - 1000))
  private val litOrigins = Map(litBond -> spent(litOrder(litBond), "aa"), litSettled -> spent(litOrder(litSettled), "ac"), litOnSale -> spent(litOrder(litOnSale), "ad"),
    litShare -> spent(shareRequest(litShare, litBond).copy(ergoTree = tree(ZcKind.DutchAuctionMint, lit)), "ab"))
  private def mixed: ZcReads = ZcPanelWorld.reads(litBoxes, litOrigins,
    Seq(NodeAsset(litBond, 1L), NodeAsset(litSettled, 1L), NodeAsset(litShare, 1000L)))

  private val plain = ZcPanelWorld.answers(ZcPanelWorld.reads())

  /** Values a repin changes: the contracts' own hashes and addresses, and which commit they come from. */
  private val pinned = Set("treeHash", "templateHash", "address", "hash", "pinnedCommit", "expressions", "mintHash")

  /** Where `now` lacks something `then` had, or holds another value: added fields are fine. */
  private def lost(path: String, before: JsValue, now: JsValue): Seq[String] = (before, now) match {
    case (a: JsObject, b: JsObject) => a.fields.toSeq.flatMap { case (k, v) =>
      if (pinned(k) || path.endsWith(".contracts")) Seq.empty
      else b.value.get(k).fold(Seq(s"$path.$k is gone"))(lost(s"$path.$k", v, _)) }
    case (a: JsArray, b: JsArray) if path.endsWith(".actions") => a.value.toSeq.flatMap { x =>
      b.value.find(y => (y \ "name") == (x \ "name")).fold(Seq(s"$path ${x \ "name"} is gone"))(lost(s"$path.action", x, _)) }
    case (a: JsArray, b: JsArray) =>
      if (a.value.size != b.value.size) Seq(s"$path holds ${b.value.size}, not ${a.value.size}")
      else a.value.zip(b.value).toSeq.zipWithIndex.flatMap { case ((x, y), i) => lost(s"$path[$i]", x, y) }
    case (a, b) => if (a == b) Seq.empty else Seq(s"$path is $b, not $a")
  }

  "Every answer the panel reads" should "keep all that client 1.1.1 answered but the auction's price and defaults, adding fields only" in {
    val source = Source.fromInputStream(getClass.getClassLoader.getResourceAsStream("sigmafi/zc-panel-1.1.1.json"), "UTF-8")
    val before = try Json.parse(source.mkString).as[Map[String, JsObject]] finally source.close()
    before.keySet shouldBe plain.keySet
    before.toSeq.sortBy(_._1).flatMap { case (call, was) => lost(call, was, plain(call)) }.map(_.split(" is ").head).toSet shouldBe Set("info.defaults.auctionLength", "info.defaults.auctionExpiry") ++
      // The price halves where it fell in a straight line
      Seq("auctions", "auctions ERG").flatMap(c => Seq("targetRaw", "payRaw", "bps").map(f => s"$c.vaults[0].quote.$f"))
    (plain("info") \ "defaults").as[JsObject].value.collect { case (k, v) if k.startsWith("auction") => k -> v.as[Long] } shouldBe
      Map("auctionOpeningBps" -> 11000L, "auctionFloorBps" -> 8000L, "auctionLength" -> 60L, "auctionExpiry" -> 180L)
  }

  it should "say the same with token markets in the book, but for what it hid" in {
    val now = ZcPanelWorld.answers(mixed)
    // The book itself moved on, and says so
    def settled(j: JsObject): JsObject = (j - "hiddenMarkets") + ("at" -> ((j \ "at").as[JsObject] - "revision"))
    plain.toSeq.sortBy(_._1).foreach { case (call, was) => withClue(s"$call: ") {
      // The wallet does list the tokens it holds, as plain ones
      val same = if (call != "portfolio") settled(now(call)) else settled(now(call)) + ("wallet" -> (was \ "wallet").get)
      same shouldBe settled(was)
      now(call).toString should not include "LIT\"}"
    }}
    def hidden(call: String): Int = (now(call) \ "hiddenMarkets" \ "LIT").asOpt[Int].getOrElse(0)
    hidden("portfolio") should be > 0
    hidden("auctions") shouldBe 3 // the loan on sale, the one due and the vault auction
    hidden("search") shouldBe 1
    (plain("portfolio") \ "hiddenMarkets").as[JsObject].keys shouldBe empty
    (now("portfolio") \ "wallet" \ "tokens").as[Seq[JsObject]].filter(t => litOrigins.contains((t \ "tokenId").as[String]))
      .map(t => (t \ "kind").as[String]) shouldBe Seq.fill(3)("token")
  }

  "markets=all" should "show what was hidden, in the token market's own terms" in {
    val z = mixed
    val p = z.portfolio(all = true)
    (p \ "hiddenMarkets").toOption shouldBe None
    val byToken = (p \ "lending").as[Seq[JsObject]].map(x => (x \ "tokenId").as[String] -> x).toMap
    byToken.keySet should contain allOf (litBond, litSettled, litShare)
    // Settled in LIT, valued in LIT, with no price for the ERG beside it
    (byToken(litSettled) \ "mark" \ "value").as[String] shouldBe "1100"
    (p \ "borrowing").as[Seq[JsObject]].map(b => (b \ "bond" \ "market").as[String]) should contain("LIT")
    // Matured with nothing but another token: anyone can put it on sale
    val held = byToken(litBond)
    ((held \ "bond" \ "liquidation" \ "state").as[String], (held \ "bond" \ "liquidation" \ "startsSale").as[Boolean]) shouldBe (("ready", true))
    (held \ "bond" \ "coverBps").asOpt[Long] shouldBe None
    def action(name: String) = (held \ "actions").as[Seq[JsObject]].find(a => (a \ "name").as[String] == name).get
    (action("liquidate") \ "enabled").as[Boolean] shouldBe true
    (action("buyCollateral") \ "enabled").as[Boolean] shouldBe false
    (z.lookup(litBond, all = true) \ "record" \ "market").as[String] shouldBe "LIT"
    (the[api.LithosApiErrors.LithosNotFound] thrownBy z.lookup(litBond)).reason should include("markets=all")
    (z.search("c0ffee", all = true) \ "hits").as[Seq[JsObject]] should have size 2
    val auctions = z.auctions(None, all = true)
    // On sale, and apart from it what anyone could put on sale for its fee reserve
    (auctions \ "bonds").as[Seq[JsObject]].map(b => (b \ "assetId").as[String]) shouldBe Seq(litOnSale)
    val due = (auctions \ "due").as[Seq[JsObject]].loneElement
    ((due \ "assetId").as[String], (due \ "reserveNanoErg").as[String]) shouldBe ((litBond, "50000000"))
    (auctions \ "vaults").as[Seq[JsObject]] should have size 2
    ((z.assets(Seq(litShare), all = true) \ "tokens" \ litShare) \ "kind").as[String] shouldBe "shares"
    ((z.assets(Seq(litShare)) \ "tokens" \ litShare) \ "kind").as[String] shouldBe "token"
  }

  "A token of a market left out" should "say which market it is of and what it is, and no other token should" in {
    val z = mixed
    def hidden(token: String, all: Boolean = false) = (z.assets(Seq(token), all = all) \ "tokens" \ token \ "hidden").toOption
    hidden(litBond) shouldBe Some(Json.obj("market" -> "LIT", "kind" -> "bondUnit"))
    hidden(litShare) shouldBe Some(Json.obj("market" -> "LIT", "kind" -> "shares"))
    // Shown in full, an ERG bond, and a token no ZC contract minted
    Seq(hidden(litBond, all = true), hidden(ZcPanelWorld.Bond), hidden(id(702))) shouldBe Seq(None, None, None)
  }

  "A token market" should "list its orders and every claim on its bonds, whatever they sell for, with no cover" in {
    val z = mixed
    val f = ZcFilters(coverage = 30000L, matchable = false)
    val items = (z.asks("LIT", f, None, None, Some("maturity"), None, None) \ "items").as[Seq[JsObject]]
    items.map(i => (i \ "boxId").as[String]) should contain allOf ("c0ffee" + id(801).drop(6), id(842), id(843))
    items.foreach(i => (i \ "coverBps").asOpt[Long] shouldBe None)
    val forErg = items.find(i => (i \ "boxId").as[String] == id(842)).get
    (forErg \ "paidIn").as[String] shouldBe "ERG"
    (forErg \ "quote" \ "yieldBps").asOpt[Long] shouldBe None
    (z.asks("ERG", f, None, None, None, None, None) \ "items").as[Seq[JsObject]].map(i => (i \ "boxId").as[String]) should not contain id(842)
    Seq[() => JsObject](() => z.offers("LIT", f, None, None, None, None, None), () => z.curves("LIT", f),
      () => z.orderbook("LIT", f, None, None, None)).foreach { call =>
      (the[api.LithosApiErrors.LithosBadRequest] thrownBy call()).reason should include("LIT has no lend offers")
    }
    val info = (z.info() \ "tokenMarkets").as[Seq[JsObject]]
    info should have size 10
    val row = info.find(m => (m \ "market").as[String] == "LIT").get
    (row \ "decimals").as[Int] shouldBe 9
    (row \ "hasOracle").as[Boolean] shouldBe false
    (row \ "contracts").as[JsObject].keys should contain allOf ("Bond", "Order", "SaleOrder", "DutchAuctionMint", "BondVault")
    (row \ "contracts").as[JsObject].keys should not contain "LendOffer"
  }
}
