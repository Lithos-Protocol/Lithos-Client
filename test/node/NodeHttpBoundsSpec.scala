package node

import node.rest.{NodeHttpConfig, RestNodeApi}
import okhttp3.mockwebserver.{MockResponse, MockWebServer}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import java.util.concurrent.TimeUnit

class NodeHttpBoundsSpec extends AnyFlatSpec with Matchers {
  "Bounded node HTTP" should "refuse an oversized body before JSON decoding" in {
    val server = new MockWebServer()
    server.start()
    try {
      server.enqueue(new MockResponse().setBody("x" * 1025))
      val api = RestNodeApi(NodeHttpConfig(server.url("/").toString, maxResponseBytes = 1024))
      val result = api.info()
      result.isFailure shouldBe true
      result.failed.get.getMessage should include("byte limit")
    } finally server.shutdown()
  }
  it should "bound an entire stalled call" in {
    val server = new MockWebServer()
    server.start()
    try {
      server.enqueue(new MockResponse().setBody("{}").setHeadersDelay(2, TimeUnit.SECONDS))
      val api = RestNodeApi(NodeHttpConfig(server.url("/").toString, callTimeoutMs = 100L))
      val start = System.nanoTime()
      api.info().isFailure shouldBe true
      ((System.nanoTime() - start) / 1000000L) should be < 1500L
    } finally server.shutdown()
  }

  it should "decode the node's JSON string response for a batch UTXO proof" in {
    val server = new MockWebServer()
    server.start()
    try {
      val api = RestNodeApi(server.url("/").toString)
      val boxId = "ab" * 32
      server.enqueue(new MockResponse().setBody("\"0012abcd\""))
      api.boxesBinaryProof(Seq(boxId)).get.map(_.proof) shouldBe Some("0012abcd")
      val request = server.takeRequest(1, TimeUnit.SECONDS)
      request.getPath shouldBe "/utxo/getBoxesBinaryProof"
      request.getBody.readUtf8() shouldBe s"""["$boxId"]"""
      server.enqueue(new MockResponse().setBody("\"not-a-proof\""))
      api.boxesBinaryProof(Seq(boxId)).isFailure shouldBe true
    } finally server.shutdown()
  }
}
