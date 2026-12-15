package transactions.batching.lithosdex

import akka.actor.ActorSystem
import akka.testkit.{TestKit, TestProbe}
import api.LDPoolIndex
import com.typesafe.config.ConfigFactory
import configs.NodeContext
import lithosdex.LDHelpers
import lithosdex.v2.{LD2Deployment, LD2Scripts}
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.sdk.ErgoId
import org.mockito.Mockito.{never, verify, verifyNoInteractions, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import transactions.engine.execution.LD2Execution

/**
 * Verifies per-network deployment constant resolution, config override precedence, the shipped mainnet
 * settlement, and zero-I/O provision maintenance while a network ships no hub.
 */
class LD2DeploymentFallbackSpec extends TestKit(ActorSystem("LD2DeploymentFallbackSpec"))
  with AnyFlatSpecLike with Matchers with BeforeAndAfterAll with MockitoSugar {

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private val shippedNft = ErgoId.create("11" * 32)
  private val otherNft   = ErgoId.create("22" * 32)
  private val shippedHub = LD2Scripts.FullRangeIds(
    poolNft = ErgoId.create("33" * 32),
    vaultNft = ErgoId.create("44" * 32),
    provisionToken = ErgoId.create("55" * 32),
    tokenX = None,
    tokenY = LDHelpers.getTokenY(NetworkType.TESTNET)
  )
  private val overrideHub = LD2Scripts.FullRangeIds(
    poolNft = ErgoId.create("66" * 32),
    vaultNft = ErgoId.create("77" * 32),
    provisionToken = ErgoId.create("88" * 32),
    tokenX = None,
    tokenY = LDHelpers.getTokenY(NetworkType.TESTNET)
  )

  "LD2ArbSource deployment lookup" should "fall back to per-network constants when config keys are absent or blank" in {
    LD2ArbSource.configuredSettlementNft(Configuration.empty, None) shouldBe None
    LD2ArbSource.configuredHubIds(Configuration.empty, NetworkType.TESTNET, None, None) shouldBe None

    LD2ArbSource.configuredSettlementNft(Configuration.empty, Some(shippedNft)) shouldBe Some(shippedNft)
    LD2ArbSource.configuredHubIds(Configuration.empty, NetworkType.TESTNET, Some(shippedNft), Some(shippedHub)) shouldBe
      Some(shippedHub)

    val blank = Configuration.from(Map("batching.arb.lithosdexV2.settlementNft" -> "  ", "batching.arb.lithosdexV2.poolNft" -> ""))
    LD2ArbSource.configuredSettlementNft(blank, Some(shippedNft)) shouldBe Some(shippedNft)
    LD2ArbSource.configuredHubIds(blank, NetworkType.TESTNET, Some(shippedNft), Some(shippedHub)) shouldBe Some(shippedHub)
  }

  it should "let config overrides win and never pair shipped hub IDs with a foreign settlement NFT" in {
    val foreignOnly = Configuration.from(Map("batching.arb.lithosdexV2.settlementNft" -> otherNft.toString))
    LD2ArbSource.configuredSettlementNft(foreignOnly, Some(shippedNft)) shouldBe Some(otherNft)
    LD2ArbSource.configuredHubIds(foreignOnly, NetworkType.TESTNET, Some(shippedNft), Some(shippedHub)) shouldBe None

    val sameNft = Configuration.from(Map("batching.arb.lithosdexV2.settlementNft" -> shippedNft.toString.toUpperCase))
    LD2ArbSource.configuredHubIds(sameNft, NetworkType.TESTNET, Some(shippedNft), Some(shippedHub)) shouldBe Some(shippedHub)

    val customHub = Configuration.from(Map(
      "batching.arb.lithosdexV2.settlementNft" -> otherNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> overrideHub.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> overrideHub.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> overrideHub.provisionToken.toString
    ))
    LD2ArbSource.configuredSettlementNft(customHub, Some(shippedNft)) shouldBe Some(otherNft)
    LD2ArbSource.configuredHubIds(customHub, NetworkType.TESTNET, Some(shippedNft), Some(shippedHub)) shouldBe Some(overrideHub)
  }

  private val mainnetSettlementNft = "5cfadd8a09a53c556d61b2a9ccd13ab5079056c52c6dce5e497f15175a97c2d9"

  "The mainnet deployment" should "ship the launched settlement NFT and no hub until one is created" in {
    LD2Deployment.settlementNft(NetworkType.MAINNET).map(_.toString) shouldBe Some(mainnetSettlementNft)
    LD2Deployment.hubIds(NetworkType.MAINNET) shouldBe None
    LD2ArbSource.configuredScripts(Configuration.empty, NetworkType.MAINNET)
      .map(_.protocol.settlementNft.toString) shouldBe Some(mainnetSettlementNft)
    LD2ArbSource.configuredHubIds(Configuration.empty, NetworkType.MAINNET) shouldBe None
  }

  "LD2Execution provision maintenance" should "do nothing and read nothing on mainnet while no hub is shipped" in {
    val node = mock[NodeContext]
    val index = mock[LDPoolIndex]
    val engine = TestProbe()
    when(node.getNetwork).thenReturn(NetworkType.MAINNET)
    // Client routes on, so only the missing hub can stop the pass
    val shipped = Configuration.from(Map("lithosdex-v2.client.enabled" -> true))
      .withFallback(Configuration(ConfigFactory.parseResources("application.conf").resolve()))
    val exec = new LD2Execution(node, index, shipped, system, engine.ref)

    exec.maintainProvisions() shouldBe None
    verifyNoInteractions(index)
    verify(node, never()).getNodeApi
  }
}
