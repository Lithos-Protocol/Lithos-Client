package controllers

import akka.actor.ActorSystem
import akka.testkit.TestKit
import api.zc.ZcReads
import com.typesafe.config.ConfigFactory
import configs.{NodeContext, ZcConfig}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import play.api.libs.json.Json
import play.api.test.Helpers._
import play.api.test.{FakeRequest, Helpers}
import scorex.crypto.hash.Blake2b256
import support.LDNodeFixtures
import transactions.batching.sigmafi.zc.{ZcResolver, ZcTracker}
import transactions.batching.tracking.ScriptedChain

import scala.concurrent.ExecutionContext

/**
 * The `/sigmafi/zc` routes: a poll at the current revision is answered 304 without running the read, the portfolio
 * needs the key, simulations are rate-limited per caller, and each failure gets the status a caller can act on.
 */
class ZcApiControllerSpec
  extends TestKit(ActorSystem("zc-controller-spec",
    ConfigFactory.parseResources("application.conf").resolve().withFallback(ConfigFactory.load())))
    with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar with Eventually {

  import transactions.batching.sigmafi.zc.ZcFixtures._
  import transactions.batching.sigmafi.zc.ZcMarketFixtures._

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(20, Millis))

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val apiKey = "zc-controller-spec-key"
  private val config = Configuration(ConfigFactory.parseString(
    s"""lithos.apiKeyHash = "${org.bouncycastle.util.encoders.Hex.toHexString(Blake2b256.hash(apiKey))}""""))

  /** @param heldChecks order checks wait on this before answering */
  private def controller(heldChecks: Option[java.util.concurrent.CountDownLatch] = None): (ZcApiController, ZcTracker) = {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans(Seq(ergOffer(id(20)), oracleOrder(id(1)), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)
    val built = new ZcReads(t, r, () => c.api, () => Set.empty, () => (0L, Seq.empty), warmer = None)
    val fills = new stats.ZcFills(ZcConfig(enabled = true, 1000), () => stats.ZcFillStore.inMemory(ZcConfig(enabled = true, 1000)),
      () => c.api, ExecutionContext.global, enabled = false)
    val ctl = new ZcApiController(Helpers.stubControllerComponents(), t, r, mock[NodeContext], config, system, fills,
      new api.zc.ZcWrites(mock[NodeContext], system.deadLetters, t, r, config, system) {
        override def createOrder(b: Option[play.api.libs.json.JsValue], send: Boolean): play.api.libs.json.JsObject = {
          heldChecks.foreach(_.await(10, java.util.concurrent.TimeUnit.SECONDS))
          Json.obj("held" -> true)
        }
      },
      new api.zc.ZcHistory(() => c.api, () => Set.empty[String], t, 0)) {
      override protected lazy val reads: ZcReads = built
    }
    (ctl, t)
  }

  "A poll at the current revision" should "be 304, and one at an older revision the read" in {
    val (c, t) = controller()
    val revision = t.view.get.revision
    status(c.info(Some(revision)).apply(FakeRequest())) shouldBe NOT_MODIFIED
    val fresh = c.info(Some(revision - 1)).apply(FakeRequest())
    status(fresh) shouldBe OK
    (contentAsJson(fresh) \ "at" \ "revision").as[Long] shouldBe revision
  }

  "The portfolio" should "be 403 without the key" in {
    val (c, _) = controller()
    status(c.portfolio(None, None).apply(FakeRequest())) shouldBe FORBIDDEN
    status(c.portfolio(None, None).apply(FakeRequest().withHeaders("api_key" -> apiKey))) shouldBe OK
  }

  "Every other read" should "need no key" in {
    val (c, _) = controller()
    status(c.asks("ERG", None, None, None, None, None, None, None, None, None, None, None).apply(FakeRequest())) shouldBe OK
    status(c.curves("ERG", None, None, None, None, None).apply(FakeRequest())) shouldBe OK
    status(c.auctions(None, None, None).apply(FakeRequest())) shouldBe OK
  }

  "Failures" should "map to 400, 404 and the like" in {
    val (c, _) = controller()
    status(c.asks("DOGE", None, None, None, None, None, None, None, None, None, None, None).apply(FakeRequest())) shouldBe BAD_REQUEST
    status(c.asks("ERG", None, Some("odd"), None, None, None, None, None, None, None, None, None).apply(FakeRequest())) shouldBe BAD_REQUEST
    status(c.matches(id(77), None).apply(FakeRequest())) shouldBe NOT_FOUND
    status(c.simulate(None).apply(FakeRequest(POST, "/").withJsonBody(Json.obj("draft" -> Json.obj("type" -> "x"))))) shouldBe BAD_REQUEST
  }

  "Simulations" should "be limited per caller to a burst, then a rate" in {
    val (c, _) = controller()
    val body = Json.obj("draft" -> Json.obj("type" -> "walletLend", "market" -> "ERG", "amount" -> "1000000000"))
    val answers = (1 to ZcApiController.SimulateBurst + 5).map(_ =>
      status(c.simulate(None).apply(FakeRequest(POST, "/").withJsonBody(body))))
    answers.take(ZcApiController.SimulateBurst).toSet shouldBe Set(OK)
    answers.drop(ZcApiController.SimulateBurst + 2) should contain(TOO_MANY_REQUESTS)
  }

  "Quotes and simulations" should "share the preview slots, refusing past them before anything is queued" in {
    val latch = new java.util.concurrent.CountDownLatch(1)
    val (c, _) = controller(Some(latch))
    val held = (1 to ZcApiController.MaxPreviews).map(_ => c.checkCreateOrder().apply(FakeRequest(POST, "/").withJsonBody(Json.obj())))
    status(c.checkCreateOrder().apply(FakeRequest(POST, "/").withJsonBody(Json.obj()))) shouldBe TOO_MANY_REQUESTS
    val body = Json.obj("draft" -> Json.obj("type" -> "walletLend", "market" -> "ERG", "amount" -> "1000000000"))
    status(c.simulate(None).apply(FakeRequest(POST, "/").withJsonBody(body))) shouldBe TOO_MANY_REQUESTS
    latch.countDown()
    held.map(status(_)).toSet shouldBe Set(OK)
    status(c.checkCreateOrder().apply(FakeRequest(POST, "/").withJsonBody(Json.obj()))) shouldBe OK
  }

  "Wallet-reading quotes" should "need the API key, since they read this wallet's holdings or keys" in {
    val (c, _) = controller()
    val x = id(1)
    val keyedChecks = Seq(c.checkCreateWrap(), c.checkClaim(x), c.checkCancel(x), c.checkRepay(x),
      c.checkRecollateralize(x), c.checkExtinguish(x), c.checkUnwrap(x))
    keyedChecks.map(a => status(a.apply(FakeRequest(POST, "/").withJsonBody(Json.obj("tokenId" -> x)))))
      .toSet shouldBe Set(FORBIDDEN)
    status(c.checkClaim("not-a-hex-id").apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(Json.obj()))) shouldBe BAD_REQUEST
    status(c.checkExtinguish("not-a-hex-id").apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(Json.obj()))) shouldBe BAD_REQUEST
  }

  "Expensive public reads" should "share the heavy-read slots, refusing past them before anything is queued" in {
    val latch = new java.util.concurrent.CountDownLatch(1)
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans(Seq(ergOffer(id(20)), oracleOrder(id(1)), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)
    val blockingReads = new ZcReads(t, r, () => c.api, () => Set.empty, () => (0L, Seq.empty), warmer = None) {
      override def orderbook(marketName: String, f: api.zc.ZcFilters, to: Option[Long], around: Option[Long],
                             band: Option[Long], includeOwn: Boolean): play.api.libs.json.JsObject = {
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        super.orderbook(marketName, f, to, around, band, includeOwn)
      }
    }
    val fills = new stats.ZcFills(ZcConfig(enabled = true, 1000), () => stats.ZcFillStore.inMemory(ZcConfig(enabled = true, 1000)),
      () => c.api, ExecutionContext.global, enabled = false)
    val ctl = new ZcApiController(Helpers.stubControllerComponents(), t, r, mock[NodeContext], config, system, fills,
      new api.zc.ZcWrites(mock[NodeContext], system.deadLetters, t, r, config, system),
      new api.zc.ZcHistory(() => c.api, () => Set.empty[String], t, 0)) {
      override protected lazy val reads: ZcReads = blockingReads
    }
    val held = (1 to ZcApiController.MaxHeavyReads).map(_ =>
      ctl.orderbook("ERG", None, None, None, None, None, None, None, None).apply(FakeRequest()))
    status(ctl.orderbook("ERG", None, None, None, None, None, None, None, None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    status(ctl.asks("ERG", None, None, None, None, None, None, None, None, Some(1), None, None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    status(ctl.offers("ERG", None, None, None, None, None, None, None, None, Some(1), None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    status(ctl.curves("ERG", None, None, None, None, None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    status(ctl.matches(id(1), None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    status(ctl.fills("ERG", None, None, None, None, None).apply(FakeRequest())) shouldBe TOO_MANY_REQUESTS
    // 304 revision polls bypass the heavy-read slots
    status(ctl.orderbook("ERG", None, None, None, None, None, None, None, t.view.map(_.revision)).apply(FakeRequest())) shouldBe NOT_MODIFIED
    status(ctl.asks("ERG", None, None, None, None, None, None, None, None, Some(1), None, t.view.map(_.revision)).apply(FakeRequest())) shouldBe NOT_MODIFIED
    status(ctl.offers("ERG", None, None, None, None, None, None, None, None, Some(1), t.view.map(_.revision)).apply(FakeRequest())) shouldBe NOT_MODIFIED
    latch.countDown()
    held.map(status(_)).toSet shouldBe Set(OK)
    status(ctl.asks("ERG", None, None, None, None, None, None, None, None, Some(1), None, None).apply(FakeRequest())) shouldBe OK
    status(ctl.offers("ERG", None, None, None, None, None, None, None, None, Some(1), None).apply(FakeRequest())) shouldBe OK
    status(ctl.fills("ERG", None, None, None, None, None).apply(FakeRequest())) shouldBe OK
  }

  "Every ZC send" should "need the API key, and activity too" in {
    val (c, _) = controller()
    val x = id(1)
    val sends = Seq(c.createLot(), c.buyLot(x), c.fillOrder(x), c.buyAsk(x), c.buyVault(x), c.pull(x), c.fractionalize(x),
      c.repay(x), c.recollateralize(x), c.liquidate(x), c.extinguish(x), c.claim(x), c.createWrap(), c.unwrap(x), c.mint(x),
      c.buyCollateral(x), c.depositSeries(x), c.redeemSeries(x), c.checkRedeemSeries(x), c.buyPosition(x), c.cancel(x),
      c.activity(None, None, None))
    sends.map(a => status(a.apply(FakeRequest(POST, "/").withJsonBody(play.api.libs.json.Json.obj())))).toSet shouldBe Set(FORBIDDEN)
    // checkExtinguish requires the API key, and once authorized validates the bond asset id before hitting the node
    status(c.checkExtinguish("not-a-hex-id").apply(FakeRequest(POST, "/").withJsonBody(play.api.libs.json.Json.obj()))) shouldBe FORBIDDEN
    status(c.checkExtinguish("not-a-hex-id").apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(play.api.libs.json.Json.obj()))) shouldBe BAD_REQUEST
  }

  "Public GET /sigmafi/zc reads" should "hide wallet ownership without the API key and reveal it with the key" in {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    val myOrder = oracleOrder(id(1))
    val myOffer = ergOffer(id(20))
    c.scans(Seq(myOffer, myOrder, oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)
    val ownHash = hashOf(party(1))
    val ownOfferHash = hashOf(party(2))
    val built = new ZcReads(t, r, () => c.api, () => Set(ownHash, ownOfferHash), () => (0L, Seq.empty), warmer = None)
    val fills = new stats.ZcFills(ZcConfig(enabled = true, 1000), () => stats.ZcFillStore.inMemory(ZcConfig(enabled = true, 1000)),
      () => c.api, ExecutionContext.global, enabled = false)
    val upperCfg = Configuration(ConfigFactory.parseString(
      s"""lithos.apiKeyHash = "${org.bouncycastle.util.encoders.Hex.toHexString(Blake2b256.hash(apiKey)).toUpperCase}""""))
    val ctl = new ZcApiController(Helpers.stubControllerComponents(), t, r, mock[NodeContext], upperCfg, system, fills,
      new api.zc.ZcWrites(mock[NodeContext], system.deadLetters, t, r, upperCfg, system),
      new api.zc.ZcHistory(() => c.api, () => Set.empty[String], t, 0)) {
      override protected lazy val reads: ZcReads = built
    }
    val anonAsks = contentAsJson(ctl.asks("ERG", None, None, Some(false), None, None, None, None, None, None, None, None).apply(FakeRequest()))
    ((anonAsks \ "items")(0) \ "mine").as[Boolean] shouldBe false
    val authedAsks = contentAsJson(ctl.asks("ERG", None, None, Some(false), None, None, None, None, None, None, None, None)
      .apply(FakeRequest().withHeaders("api_key" -> apiKey)))
    ((authedAsks \ "items")(0) \ "mine").as[Boolean] shouldBe true
    val anonOffers = contentAsJson(ctl.offers("ERG", None, None, Some(false), None, None, None, None, None, None, None).apply(FakeRequest()))
    ((anonOffers \ "items")(0) \ "mine").as[Boolean] shouldBe false
    val authedOffers = contentAsJson(ctl.offers("ERG", None, None, Some(false), None, None, None, None, None, None, None)
      .apply(FakeRequest().withHeaders("api_key" -> apiKey)))
    ((authedOffers \ "items")(0) \ "mine").as[Boolean] shouldBe true
    // POST /sigmafi/zc/assets must also hide wallet ownership without api_key
    val bondId = id(31)
    val bondAsset = id(30)
    val spentMint = LDNodeFixtures.indexed(oracleOrder(bondAsset), H - 15).copy(
      spentTransactionId = Some("ab" * 32), spendingHeight = Some(H - 10))
    org.mockito.Mockito.when(c.api.indexedBoxById(bondAsset)).thenReturn(scala.util.Success(Some(spentMint)))
    c.scans(Seq(myOffer, myOrder, oracleBond(bondId, bondAsset), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t2 = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t2.poke()
    eventually(t2.view.isDefined shouldBe true)
    val r2 = new ZcResolver(() => c.api, t2)
    val built2 = new ZcReads(t2, r2, () => c.api, () => Set(ownHash), () => (0L, Seq.empty), warmer = None)
    val ctl2 = new ZcApiController(Helpers.stubControllerComponents(), t2, r2, mock[NodeContext], upperCfg, system, fills,
      new api.zc.ZcWrites(mock[NodeContext], system.deadLetters, t2, r2, upperCfg, system),
      new api.zc.ZcHistory(() => c.api, () => Set.empty[String], t2, 0)) {
      override protected lazy val reads: ZcReads = built2
    }
    val anonAssets = contentAsJson(ctl2.assets(None).apply(FakeRequest(POST, "/").withJsonBody(Json.obj("tokenIds" -> Seq(bondAsset)))))
    ((anonAssets \ "tokens" \ bondAsset \ "bond" \ "borrowedByMe").asOpt[Boolean]) shouldBe Some(false)
    val authedAssets = contentAsJson(ctl2.assets(None).apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(Json.obj("tokenIds" -> Seq(bondAsset)))))
    ((authedAssets \ "tokens" \ bondAsset \ "bond" \ "borrowedByMe").asOpt[Boolean]) shouldBe Some(true)
  }

  "Unauthenticated checks" should "be rate-limited per IP and isolated from authenticated wallet checks" in {
    val latch = new java.util.concurrent.CountDownLatch(1)
    val (c, _) = controller(Some(latch))
    val held = (1 to ZcApiController.MaxPreviews).map(_ => c.checkCreateOrder().apply(FakeRequest(POST, "/").withJsonBody(Json.obj())))
    // Authenticated wallet check and authenticated simulate use authedPreviews and are NOT starved by saturated publicPreviews
    status(c.checkClaim("not-a-hex-id").apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(Json.obj()))) shouldBe BAD_REQUEST
    val simBody = Json.obj("draft" -> Json.obj("type" -> "walletLend", "market" -> "ERG", "amount" -> "1000000000"))
    status(c.simulate(None).apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey)
      .withJsonBody(simBody))) shouldBe OK
    latch.countDown()
    held.map(status(_)).toSet shouldBe Set(OK)
    val (c2, _) = controller()
    val burst = (1 to ZcApiController.CheckBurst + 4).map(_ =>
      status(c2.checkCreateOrder().apply(FakeRequest(POST, "/").withJsonBody(Json.obj()))))
    burst.take(ZcApiController.CheckBurst).toSet shouldBe Set(OK)
    burst.drop(ZcApiController.CheckBurst) should contain(TOO_MANY_REQUESTS)
  }

  it should "pass includeOwn = false on unauthenticated open checks and true when authenticated" in {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans(Seq(ergOffer(id(20)), oracleOrder(id(1)), oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.isDefined shouldBe true)
    val r = new ZcResolver(() => c.api, t)
    val seen = scala.collection.mutable.ArrayBuffer.empty[(String, Boolean)]
    val spyWrites = new api.zc.ZcWrites(mock[NodeContext], system.deadLetters, t, r, config, system) {
      override def write(action: String, id: Option[String], b: Option[play.api.libs.json.JsValue], send: Boolean,
                         includeOwn: Boolean): play.api.libs.json.JsObject = {
        seen += (action -> includeOwn)
        Json.obj("action" -> action, "includeOwn" -> includeOwn)
      }
    }
    val fills = new stats.ZcFills(ZcConfig(enabled = true, 1000), () => stats.ZcFillStore.inMemory(ZcConfig(enabled = true, 1000)),
      () => c.api, ExecutionContext.global, enabled = false)
    val ctl = new ZcApiController(Helpers.stubControllerComponents(), t, r, mock[NodeContext], config, system, fills,
      spyWrites, new api.zc.ZcHistory(() => c.api, () => Set.empty[String], t, 0))
    val x = id(1)
    Seq(ctl.checkFillOrder(x), ctl.checkBuyAsk(x), ctl.checkBuyLot(x), ctl.checkMint(x)).foreach { act =>
      val anon = act.apply(FakeRequest(POST, "/").withJsonBody(Json.obj()))
      status(anon) shouldBe OK
      (contentAsJson(anon) \ "includeOwn").as[Boolean] shouldBe false
      val authed = act.apply(FakeRequest(POST, "/").withHeaders("api_key" -> apiKey).withJsonBody(Json.obj()))
      status(authed) shouldBe OK
      (contentAsJson(authed) \ "includeOwn").as[Boolean] shouldBe true
    }
    seen.toSeq shouldBe Seq("fillOrder" -> false, "fillOrder" -> true, "buyAsk" -> false, "buyAsk" -> true,
      "buyLot" -> false, "buyLot" -> true, "mint" -> false, "mint" -> true)
  }
}
