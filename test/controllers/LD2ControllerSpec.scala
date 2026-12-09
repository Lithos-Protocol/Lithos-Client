package controllers

import akka.actor.ActorSystem
import akka.testkit.TestKit
import api.{LDPoolIndex, LDPoolsApi}
import configs.NodeContext
import org.bouncycastle.util.encoders.Hex
import org.mockito.Mockito.{verify, verifyNoInteractions, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import play.api.libs.json.Json
import play.api.test.Helpers._
import play.api.test.{FakeRequest, Helpers}
import scorex.crypto.hash.Blake2b256
import stats.StatsCache
import transactions.engine.execution.LD2Execution

class LD2ControllerSpec extends TestKit(ActorSystem("LD2ControllerSpec"))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar {
  private val apiKey = "ld2-fixture-api-key"
  private val config = Configuration.from(Map("lithos.apiKeyHash" -> Hex.toHexString(Blake2b256.hash(apiKey))))
  private val request = FakeRequest(POST, "/dex/v2/swap").withJsonBody(Json.obj("amountIn" -> "1000000000"))

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private def controller(v2: LD2Execution, cache: StatsCache = mock[StatsCache]) = {
    implicit val mat: akka.stream.Materializer = akka.stream.Materializer(system)
    val parsers = play.api.mvc.PlayBodyParsers()
    val cc = Helpers.stubControllerComponents(
      bodyParser = parsers.default,
      playBodyParsers = parsers
    )
    new LDPoolsApiController(cc, mock[LDPoolsApi], config, system, cache,
      mock[LDPoolIndex], mock[NodeContext], v2)
  }

  "V2 wallet routes" should "keep wallet views and auction buys behind the key, and quotes, lookups and auctions open" in {
    val v2 = mock[LD2Execution]
    val c = controller(v2)
    val read = FakeRequest(GET, "/dex/v2/orders")
    Seq(c.listV2Orders(None, None), c.listV2Provisions(None), c.listV2Positions(None))
      .foreach(action => status(action.apply(read)) shouldBe FORBIDDEN)
    status(c.buyV2Auctions().apply(request)) shouldBe FORBIDDEN
    verifyNoInteractions(v2)

    val body = request.body.asJson.get.as[play.api.libs.json.JsObject]
    when(v2.placeStream(body, send = false)).thenReturn(Json.obj("chunks" -> 24))
    when(v2.checkOrder(body)).thenReturn(Json.obj("amountOut" -> "1"))
    when(v2.checkHubOperation("deposit", body)).thenReturn(Json.obj("shares" -> "1"))
    when(v2.buyAuctions(body, send = false)).thenReturn(Json.obj("totalPriceNanoErg" -> "1"))
    when(v2.buyAuctions(body, send = true)).thenReturn(Json.obj("outcome" -> "accepted"))
    when(v2.auctions()).thenReturn(Json.obj("auctions" -> Json.arr()))
    when(v2.lookupPosition("05" * 32)).thenReturn(Json.obj("kind" -> "provision"))
    when(v2.listOrders("all", 50)).thenReturn(Json.obj("orders" -> Json.arr()))
    when(v2.hubProvisions(None)).thenReturn(Json.obj("provisions" -> Json.arr()))
    when(v2.positions(None)).thenReturn(Json.obj("positions" -> Json.arr()))
    Seq(c.quoteV2Stream(), c.quoteV2Order(), c.quoteV2Hub("deposit"), c.quoteV2AuctionBuy())
      .foreach(action => status(action.apply(request)) shouldBe OK)
    status(c.listV2Auctions().apply(read)) shouldBe OK
    status(c.lookupV2Position("05" * 32).apply(read)) shouldBe OK
    val keyed = read.withHeaders("api_key" -> apiKey)
    Seq(c.listV2Orders(None, None), c.listV2Provisions(None), c.listV2Positions(None))
      .foreach(action => status(action.apply(keyed)) shouldBe OK)
    status(c.buyV2Auctions().apply(request.withHeaders("api_key" -> apiKey))) shouldBe OK
    verify(v2).listOrders("all", 50)
    verify(v2).buyAuctions(body, send = true)
  }

  it should "serve V2 charts from the stats collector, 503 until its first pass and 400 for a malformed id" in {
    val c = controller(mock[LD2Execution], new StatsCache(configs.StatsConfig()))
    status(c.getV2PoolPriceHistory("zz", None).apply(FakeRequest())) shouldBe BAD_REQUEST
    val loading = c.getV2PoolPriceHistory("06" * 32, Some("1D")).apply(FakeRequest())
    status(loading) shouldBe SERVICE_UNAVAILABLE
    header("Retry-After", loading) shouldBe Some("5")
    status(c.getV2PoolRecentActivity("06" * 32, None).apply(FakeRequest())) shouldBe SERVICE_UNAVAILABLE
  }

  "V2 routes" should "keep quotes public and require the API key for every wallet mutation" in {
    val v2 = mock[LD2Execution]
    val c = controller(v2)
    val mutations = Seq(c.executeV2Swap(), c.executeV2PoolCreate(), c.executeV2Hub("flush"), c.executeV2Hub("refresh-vault"),
      c.fundV2Mint(), c.finishV2Mint("01" * 32), c.refundV2Mint("02" * 32), c.executeV2Position("03" * 32, "sweep"),
      c.placeV2Order(), c.placeV2Stream(), c.placeV2Chain(), c.finishV2Order("04" * 32, "cancel"),
      c.finishV2Order("04" * 32, "expire"), c.finishV2Order("04" * 32, "fallback"), c.executeV2Hub("refresh-provision"))
    mutations.foreach(action => status(action.apply(request)) shouldBe FORBIDDEN)
    verifyNoInteractions(v2)
    val body = request.body.asJson.get.as[play.api.libs.json.JsObject]
    when(v2.swap(body, send = false)).thenReturn(Json.obj("amountOut" -> "199"))
    when(v2.swap(body, send = true)).thenReturn(Json.obj("outcome" -> "accepted"))
    when(v2.createPool(body, send = false)).thenReturn(Json.obj("creationValueNanoErg" -> "1000"))
    when(v2.createPool(body, send = true)).thenReturn(Json.obj("outcome" -> "accepted"))
    when(v2.placeChain(body, send = false)).thenReturn(Json.obj("mode" -> "chain-only"))
    when(v2.placeChain(body, send = true)).thenReturn(Json.obj("outcome" -> "accepted"))
    status(c.quoteV2Swap().apply(request)) shouldBe OK
    status(c.executeV2Swap().apply(request.withHeaders("api_key" -> apiKey))) shouldBe OK
    status(c.quoteV2PoolCreate().apply(request)) shouldBe OK
    status(c.executeV2PoolCreate().apply(request.withHeaders("api_key" -> apiKey))) shouldBe OK
    status(c.quoteV2Chain().apply(request)) shouldBe OK
    status(c.placeV2Chain().apply(request.withHeaders("api_key" -> apiKey))) shouldBe OK
    verify(v2).swap(body, send = false)
    verify(v2).swap(body, send = true)
    verify(v2).createPool(body, send = false)
    verify(v2).createPool(body, send = true)
    verify(v2).placeChain(body, send = false)
    verify(v2).placeChain(body, send = true)
  }

  it should "mark every POST /dex/v2 route +nocsrf and pass Play CSRFFilter with the route modifier" in {
    import play.api.routing.{HandlerDef, Router}
    import play.filters.csrf.{CSRFConfig, CSRFFilter}

    val lines = scala.io.Source.fromFile("conf/routes").getLines().toVector
    val v2Posts = lines.zipWithIndex.collect {
      case (line, idx) if line.trim.startsWith("POST") && line.contains("/dex/v2/") => (line.trim, idx)
    }
    v2Posts.map(_._1) should not be empty
    v2Posts.exists(_._1.contains("/dex/v2/orders ")) shouldBe true
    v2Posts.exists(_._1.contains("/dex/v2/orders/:orderId/:operation")) shouldBe true
    Seq("/dex/v2/orders/check", "/dex/v2/hub/:operation/check", "/dex/v2/auctions/buy/check", "/dex/v2/auctions/buy ")
      .foreach(path => v2Posts.exists(_._1.contains(path)) shouldBe true)

    val modifiersByLine = v2Posts.map { case (line, idx) =>
      val prev = lines.lift(idx - 1).map(_.trim).getOrElse("")
      withClue(s"Route '$line' must have '+ nocsrf' on the preceding line: ") {
        prev shouldBe "+ nocsrf"
      }
      line -> Seq("nocsrf")
    }.toMap

    val v2 = mock[LD2Execution]
    val c = controller(v2)
    val body = Json.obj("tokenIn" -> "ERG", "amountIn" -> "1000000000", "minOutput" -> "1", "expiryHeight" -> 100)
    when(v2.placeOrder(body)).thenReturn(Json.obj("outcome" -> "accepted"))
    when(v2.finishOrder("04" * 32, "cancel")).thenReturn(Json.obj("outcome" -> "accepted"))

    implicit val mat: akka.stream.Materializer = akka.stream.Materializer(system)
    val tokenSigner = new play.api.libs.crypto.DefaultCSRFTokenSigner(
      new play.api.libs.crypto.DefaultCookieSigner(play.api.http.SecretConfiguration("0123456789abcdef0123456789abcdef")),
      java.time.Clock.systemUTC()
    )
    val csrfCfg = CSRFConfig.fromConfiguration(Configuration.reference)
    val csrfFilter = new CSRFFilter(
      csrfCfg,
      tokenSigner,
      play.api.http.SessionConfiguration(),
      new play.filters.csrf.CSRF.SignedTokenProvider(tokenSigner),
      new play.filters.csrf.CSRF.ErrorHandler {
        override def handle(req: play.api.mvc.RequestHeader, msg: String) =
          scala.concurrent.Future.successful(play.api.mvc.Results.Forbidden(msg))
      }
    )

    def withHandler[A](req: FakeRequest[A], path: String, mods: Seq[String]) =
      req.addAttr(Router.Attrs.HandlerDef, HandlerDef(
        getClass.getClassLoader, "router", "controllers.LDPoolsApiController",
        "placeV2Order", Nil, "POST", path, "", mods
      ))

    val orderReq = FakeRequest(POST, "/dex/v2/orders")
      .withHeaders("api_key" -> apiKey, "Content-Type" -> "application/json")
      .withBody(body)
    val orderLine = v2Posts.find(_._1.contains("/dex/v2/orders ")).get._1
    val placeWithMod = Helpers.call(csrfFilter(c.placeV2Order()),
      withHandler(orderReq, "/dex/v2/orders", modifiersByLine(orderLine)))
    status(placeWithMod) shouldBe OK

    // Cookie-bearing POST with text/plain (CSRF-checked by Play's reference.conf CSRFFilter): passes with +nocsrf, 403 without it.
    val finishReq = FakeRequest(POST, s"/dex/v2/orders/${"04" * 32}/cancel")
      .withHeaders("api_key" -> apiKey, "Cookie" -> "PLAY_SESSION=abc", "Content-Type" -> "text/plain")
      .withBody("x")
    val finishLine = v2Posts.find(_._1.contains("/dex/v2/orders/:orderId/:operation")).get._1
    val finishWithMod = Helpers.call(csrfFilter(c.finishV2Order("04" * 32, "cancel")),
      withHandler(finishReq, s"/dex/v2/orders/${"04" * 32}/cancel", modifiersByLine(finishLine)))
    status(finishWithMod) shouldBe OK

    val finishWithoutMod = Helpers.call(csrfFilter(c.finishV2Order("04" * 32, "cancel")),
      withHandler(finishReq, s"/dex/v2/orders/${"04" * 32}/cancel", Seq.empty))
    status(finishWithoutMod) shouldBe FORBIDDEN
  }
}
