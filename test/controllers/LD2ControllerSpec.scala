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

  private def controller(v2: LD2Execution) =
    new LDPoolsApiController(Helpers.stubControllerComponents(), mock[LDPoolsApi], config, system, mock[StatsCache],
      mock[LDPoolIndex], mock[NodeContext], v2)

  "V2 routes" should "keep quotes public and require the API key for every wallet mutation" in {
    val v2 = mock[LD2Execution]
    val c = controller(v2)
    val mutations = Seq(c.executeV2Swap(), c.executeV2Hub("flush"), c.executeV2Hub("refresh-vault"),
      c.fundV2Mint(), c.finishV2Mint("01" * 32), c.refundV2Mint("02" * 32), c.executeV2Position("03" * 32, "sweep"),
      c.placeV2Order(), c.finishV2Order("04" * 32, "cancel"), c.finishV2Order("04" * 32, "expire"),
      c.finishV2Order("04" * 32, "fallback"), c.executeV2Hub("refresh-provision"))
    mutations.foreach(action => status(action.apply(request)) shouldBe FORBIDDEN)
    verifyNoInteractions(v2)
    val body = request.body.asJson.get.as[play.api.libs.json.JsObject]
    when(v2.swap(body, send = false)).thenReturn(Json.obj("amountOut" -> "199"))
    when(v2.swap(body, send = true)).thenReturn(Json.obj("outcome" -> "accepted"))
    status(c.quoteV2Swap().apply(request)) shouldBe OK
    status(c.executeV2Swap().apply(request.withHeaders("api_key" -> apiKey))) shouldBe OK
    verify(v2).swap(body, send = false)
    verify(v2).swap(body, send = true)
  }
}
