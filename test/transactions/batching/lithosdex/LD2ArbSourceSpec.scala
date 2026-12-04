package transactions.batching.lithosdex

import akka.actor.ActorSystem
import akka.testkit.{TestKit, TestProbe}
import com.google.gson.JsonParser
import configs.{CandidateConfig, NodeContext}
import contracts.specs.emission.EmissionSpecBase
import lfsm.LFSMHelpers
import lithosdex.{LDGenesisBuilder, LDHelpers}
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Genesis}
import mining.{BlockPackage, CandidateTxBuilder}
import node.NodeApi
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.scalaLongType
import org.ergoplatform.sdk.ErgoId
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import sigma.Colls
import support.FakeNodeContext
import transactions.ProtocolContracts
import transactions.candidate.{CandidateBudget, CandidateBundle}
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{InputUTXO, Token, UTXO}

import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.io.Source
import scala.util.Success

class LD2ArbSourceSpec extends TestKit(ActorSystem("LD2ArbSourceSpec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {
  private implicit val worker: scala.concurrent.ExecutionContext = system.dispatcher
  private val budget = CandidateBudget(10000L, 100000L)

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  "The V2 candidate source" should "sign a close using node proof bytes and the production genesis outputs" in {
    val (node, api, producer) = FakeNodeContext()
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      genesis.beaconOutput.get.input.getCreationHeight shouldBe height
      genesis.holdingOutput.get.input.getCreationHeight shouldBe ctx.getHeight

      val network = ctx.getNetworkType
      val cfg = LD2ArbSource.protection(network)
      val tokenY = LDHelpers.getTokenY(network)
      val legacy = LDContracts(LDHelpers.getPoolNFT(network), LDHelpers.getVaultNFT(network),
        LDHelpers.getProvToken(network), network)
      val hub = new LD2Contracts.Hub(ErgoId.create("41" * 32), ErgoId.create("42" * 32),
        ErgoId.create("43" * 32), tokenY, network, Some(cfg))
      val poolSeed = LD2Genesis.HubSeed(100L * Parameters.OneErg, 200L * Parameters.OneErg, 2L * Parameters.OneErg)
      val zero = ErgoValue.of(java.math.BigInteger.ZERO)
      val pool = inputAt(UTXO(hub.pool.guard, poolSeed.realX + poolSeed.rentBuffer,
        Seq(Token(hub.poolNft, 1L), Token(tokenY, poolSeed.realY), Token(hub.provisionToken, 100L)),
        Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY), longColl(poolSeed.policy: _*),
          longColl(0L, 0L, poolSeed.rentBuffer), ErgoValue.pairOf(zero, zero),
          ErgoValue.pairOf(longColl(0L, 0L, 0L), bytesValue(Array.emptyByteArray)))), ctx, 1)
      val venue = inputAt(LDGenesisBuilder.n2tPool(legacy, LDGenesisBuilder.N2TSeed(
        tokenY, 500L * Parameters.OneErg, 500L * Parameters.OneErg)), ctx, 2)
      val vault = inputAt(UTXO(hub.feeVault, LDHelpers.VAULT_MIN, Seq(Token(hub.vaultNft, 1L)), Seq(zero, zero)), ctx, 3)
      val config = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      val producerInput = inputAt(UTXO(producer.contract, Parameters.OneErg), ctx, 4)
      val tree = treeWith(Seq(pool, venue, vault, config, collateral, producerInput).map(box => box.id.getBytes -> box.bytes))
      val proof = tree.lookUp(pool.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      val nodeInfo = new JsonParser().parse(resource("response_NodeInfo_v6.json")).getAsJsonObject
      val headers = new JsonParser().parse(resource("response_LastHeaders_v6.json")).getAsJsonArray
      val header = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == ctx.getHeight).get
      LD2CandidateContext.parentId(ctx) shouldBe header.get("id").getAsString
      header.addProperty("stateRoot", Hex.toHexString(tree.digest))
      def client() = new FileMockedErgoClient(Seq(nodeInfo.toString, headers.toString).asJava, Seq.empty[String].asJava, true)
      val parent = client().execute[String](ctx => LD2CandidateContext.parentId(ctx))
      header.addProperty("id", parent)
      val status = NodeCodecs.info(nodeInfo).copy(bestFullHeaderId = Some(parent))
      when(api.info()).thenReturn(Success(status))
      when(api.boxesBinaryProof(Seq(pool.id.toString))).thenReturn(Success(
        Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(proof), Hex.toHexString(tree.digest)))))
      Seq(hub.poolNft -> pool, hub.vaultNft -> vault, legacy.poolNFT -> venue, cfg.configNft -> config).foreach {
        case (nft, box) => when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc,
          MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq(indexed(box))))
      }
      val wrapped = mock[NodeContext]
      when(wrapped.getClient).thenReturn(client())
      when(wrapped.getNodeApi).thenReturn(api)
      when(wrapped.getNodeWallet).thenReturn(producer)
      val funding = TestProbe()
      val source = new LD2ArbSource(wrapped, funding.ref, hub, legacy, cfg.configNft, budget, 2L * Parameters.MinFee)
      when(api.info()).thenReturn(Success(status), Success(status.copy(bestFullHeaderId = Some("01" * 32))))
      Await.result(source.prepare(parent), 10.seconds)
      source.build(parent, height, genesis, Seq.empty, 1.second.fromNow) shouldBe None
      funding.expectNoMessage(100.millis)
      when(api.info()).thenReturn(Success(status))
      Await.result(source.prepare(parent), 10.seconds)

      val conflicting = CandidateBundle(Vector(CandidateTx("competing-legacy-swap", "{}", "swap", Set(venue.id.toString))))
      source.build(parent, height, genesis, Seq(conflicting), 4.seconds.fromNow) shouldBe None
      source.build("01" * 32, height + 1, genesis, Seq.empty, 4.seconds.fromNow) shouldBe None
      val started = System.nanoTime()
      val attempt = scala.concurrent.Future(source.build(parent, height, genesis, Seq.empty, 10.seconds.fromNow))
      val selection = funding.expectMsgType[SelectInputs]
      selection.confirmedOnly shouldBe true
      selection.requiredTree shouldBe Some(producer.contract.ergoTreeHex)
      funding.reply(WalletInputs(Seq(producerInput), selection.reservationId))
      funding.expectMsg(HoldReservationForCandidate(selection.reservationId))
      funding.reply(ReservationHeldForCandidate(selection.reservationId, accepted = true))
      val signed = Await.result(attempt, 10.seconds).get.members.head
      val collectMs = (System.nanoTime() - started) / 1000000L
      val decoded = NodeCodecs.transaction(new JsonParser().parse(signed.json).getAsJsonObject)
      decoded.inputs.map(_.boxId) shouldBe Seq(venue.id.toString, pool.id.toString, producerInput.id.toString)
      decoded.dataInputs.map(_.boxId) shouldBe Seq(genesis.beaconOutput.get.id.toString, config.id.toString,
        genesis.holdingOutput.get.id.toString)
      val pkg = BlockPackage(height, genesis, CandidateBundle.select(Seq(CandidateBundle(Vector(signed))), 1, budget),
        parentId = parent)
      pkg.allTxs shouldBe Seq(genesis.txJSON, signed.json)
      CandidateBundle.select(Seq(conflicting, CandidateBundle(Vector(signed))), 2, budget).map(_.id) shouldBe
        Vector(conflicting.members.head.id)
      source.build(parent, height, genesis, Seq.empty, 4.seconds.fromNow).get.members.head.id shouldBe signed.id
      source.build(parent, height, genesis, Seq(conflicting), 4.seconds.fromNow) shouldBe None
      status.parameters.maxBlockCost.toLong should be > signed.cost
      status.parameters.maxBlockSize should be > signed.sizeBytes
      info(s"protected close: ${signed.sizeBytes} bytes, ${signed.cost} evaluator cost, ${collectMs} ms including fixture wallet replies")
    }
  }

  private def indexed(box: InputUTXO): IndexedBox = {
    val source = box.input
    val model = NodeBox(box.id.toString, source.getTransactionId, box.value, source.getTransactionIndex,
      source.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex)))
    IndexedBox(model, "", source.getCreationHeight, 0L)
  }

  private def longColl(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)

  private def resource(name: String): String = {
    val src = Source.fromResource(s"mockwebserver/node_responses/$name")
    try src.mkString finally src.close()
  }
}
