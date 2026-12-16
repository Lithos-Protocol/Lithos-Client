package transactions.batching.lithosdex

import akka.actor.ActorSystem
import akka.testkit.{TestKit, TestProbe}
import api.LDPoolIndex
import com.typesafe.config.ConfigFactory
import configs.NodeContext
import lithosdex.LDHelpers
import lithosdex.v2.{LD2Deployment, LD2Scripts}
import org.ergoplatform.appkit.{ErgoClient, NetworkType}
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
 * constants, and provision maintenance with and without a hub, independent of which IDs are shipped.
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

  private def shippedId(raw: String): Option[String] = Option(raw.trim).filter(_.nonEmpty).map(_.toLowerCase)

  "The mainnet deployment" should "resolve exactly the shipped settlement NFT and hub, without config" in {
    val settlement = shippedId(LD2Deployment.SETTLEMENT_NFT_MAINNET)
    LD2Deployment.settlementNft(NetworkType.MAINNET).map(_.toString) shouldBe settlement
    LD2ArbSource.configuredScripts(Configuration.empty, NetworkType.MAINNET)
      .map(_.protocol.settlementNft.toString) shouldBe settlement

    val hub = LD2Deployment.hubIds(NetworkType.MAINNET)
    hub.map(_.poolNft.toString) shouldBe shippedId(LD2Deployment.HUB_POOL_NFT_MAINNET)
    hub.map(_.vaultNft.toString) shouldBe shippedId(LD2Deployment.HUB_VAULT_NFT_MAINNET)
    hub.map(_.provisionToken.toString) shouldBe shippedId(LD2Deployment.HUB_PROVISION_TOKEN_MAINNET)
    LD2ArbSource.configuredHubIds(Configuration.empty, NetworkType.MAINNET) shouldBe hub
  }

  // Client routes on, so only the hub decides whether maintenance runs.
  private def mainnetExecution(overrides: Map[String, Any]): (NodeContext, LDPoolIndex, LD2Execution) = {
    val node = mock[NodeContext]
    val index = mock[LDPoolIndex]
    when(node.getNetwork).thenReturn(NetworkType.MAINNET)
    val config = Configuration.from(overrides + ("lithosdex-v2.client.enabled" -> true))
      .withFallback(Configuration(ConfigFactory.parseResources("application.conf").resolve()))
    (node, index, new LD2Execution(node, index, config, system, TestProbe().ref))
  }

  "LD2Execution provision maintenance" should "do nothing and read nothing while no hub is configured" in {
    // A foreign settlement NFT with no hub override leaves the network without a hub.
    val (node, index, exec) = mainnetExecution(Map("batching.arb.lithosdexV2.settlementNft" -> otherNft.toString))

    exec.maintainProvisions() shouldBe None
    verifyNoInteractions(index)
    verify(node, never()).getNodeApi
    verify(node, never()).getClient
  }

  it should "reach the node once a hub is configured" in {
    val (node, _, exec) = mainnetExecution(Map(
      "batching.arb.lithosdexV2.settlementNft" -> otherNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> overrideHub.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> overrideHub.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> overrideHub.provisionToken.toString
    ))
    when(node.getClient).thenReturn(mock[ErgoClient])

    exec.maintainProvisions()
    verify(node).getClient
  }
}
