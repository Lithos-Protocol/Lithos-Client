package transactions.batching.lithosdex

import akka.actor.{ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import com.google.gson.JsonParser
import configs.CandidateSourceConfig
import contracts.specs.harness.ContractSpecBase
import lithosdex.LDHelpers
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Genesis, LD2Swaps}
import node.MutationConversions._
import node.model._
import node.rest.NodeCodecs
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{never, verify, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import sigma.Colls
import support.FakeNodeContext
import transactions.candidate.BlockTxMessages._
import work.lithos.mutations.{InputUTXO, Token, UTXO}

import scala.concurrent.duration._
import scala.util.Success

class LD2CandidateFlushSpec extends TestKit(ActorSystem("LD2CandidateFlushSpec"))
  with AnyFlatSpecLike with ContractSpecBase with MockitoSugar with BeforeAndAfterAll {
  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  "V2 candidate flush" should "move both pending assets and checkpoints without a fee or wallet input" in {
    val (node, api, wallet) = FakeNodeContext()
    node.getClient.execute { ctx =>
      val hub = new LD2Contracts.Hub(ErgoId.create("51" * 32), ErgoId.create("52" * 32), ErgoId.create("53" * 32),
        LDHelpers.getTokenY(ctx.getNetworkType), ctx.getNetworkType)
      val rent = Parameters.OneErg
      val seed = LD2Genesis.HubSeed(100L * Parameters.OneErg, 200L * Parameters.OneErg, rent)
      val pendingX = 750000L
      val pendingY = 1400000L
      val height = ctx.getHeight + 1
      val parent = LD2CandidateContext.parentId(ctx)
      val feeAccX = LDHelpers.SCALE * pendingX / LDHelpers.GENESIS_SUPPLY
      val feeAccY = LDHelpers.SCALE * pendingY / LDHelpers.GENESIS_SUPPLY
      val pool = inputAt(UTXO(hub.pool.guard, seed.realX + rent + pendingX,
        Seq(Token(hub.poolNft, 1L), Token(hub.tokenY, seed.realY + pendingY), Token(hub.provisionToken, 100L)),
        Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY), longs(seed.policy: _*),
          longs(pendingX, pendingY, rent), ErgoValue.pairOf(big(feeAccX), big(feeAccY)),
          ErgoValue.pairOf(longs(0L, 0L, 0L), bytes(Array.emptyByteArray)))), ctx, 1)
      val vault = inputAt(UTXO(hub.feeVault, LDHelpers.VAULT_MIN, Seq(Token(hub.vaultNft, 1L)),
        Seq(big(0), big(0))), ctx, 2)
      def setBox(nft: ErgoId, input: InputUTXO): Unit =
        when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(indexed(input))))

      setBox(hub.poolNft, pool)
      setBox(hub.vaultNft, vault)
      Seq(pool, vault).foreach(box => when(api.unconfirmedInputByBoxId(box.id.toString)).thenReturn(Success(None)))
      val status = mock[NodeInfo]
      when(status.bestFullHeaderId).thenReturn(Some(parent))
      when(api.info()).thenReturn(Success(status))
      val limits = CandidateSourceConfig(enabled = true, maxTxs = 1, maxBytes = 16384L, maxCost = 100000L)

      val source = system.actorOf(Props(new LD2CandidateFlush(node, hub, limits, 10000L)))
      val collector = TestProbe()
      collector.send(source, PrepareBlockTxs(height, 1, parent))
      collector.send(source, RequestBlockTxs(height, 1))
      val bundle = collector.expectMsgType[BlockTxsReady](12.seconds).bundles.head
      val tx = bundle.members.head
      tx.kind shouldBe LD2CandidateFlush.Kind
      val signed = NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject)
      signed.inputs.map(_.boxId) shouldBe Seq(pool.id.toString, vault.id.toString)
      signed.outputs.size shouldBe 2
      signed.outputs.map(_.value).sum shouldBe pool.value + vault.value
      val next = LD2Swaps.hub(signed.outputs.head.toInputUTXO(ctx), hub).get
      next.reserves shouldBe LD2Swaps.hub(pool, hub).get.reserves
      next.hubAccounting shouldBe ((feeAccX, feeAccY, LDHelpers.GENESIS_SUPPLY))
      next.balances shouldBe Vector(0L, 0L, rent)
      val fundedVault = signed.outputs(1).toInputUTXO(ctx)
      fundedVault.value shouldBe (vault.value + pendingX)
      fundedVault.tokens shouldBe Seq(Token(hub.vaultNft, 1L), Token(hub.tokenY, pendingY))
      fundedVault.registers shouldBe Seq(big(feeAccX), big(feeAccY))

      when(api.unconfirmedInputByBoxId(vault.id.toString)).thenReturn(Success(Some(mock[NodeTransaction])))
      collector.send(source, RequestBlockTxs(height, 1, refresh = true))
      collector.expectMsgType[BlockTxsReady](12.seconds).bundles shouldBe empty

      when(api.unconfirmedInputByBoxId(vault.id.toString)).thenReturn(Success(None))
      val closed = pool.toUTXO.withRegNum(8, ErgoValue.pairOf(longs(height.toLong, 2L, 0L), bytes(wallet.contract.hashedPropBytes)))
      setBox(hub.poolNft, inputAt(closed, ctx, 3))
      collector.send(source, RequestBlockTxs(height, 1, refresh = true))
      collector.expectMsgType[BlockTxsReady](12.seconds).bundles shouldBe empty

      setBox(hub.poolNft, pool)
      when(status.bestFullHeaderId).thenReturn(Some("54" * 32))
      collector.send(source, RequestBlockTxs(height, 1, refresh = true))
      collector.expectMsgType[BlockTxsReady](12.seconds).bundles shouldBe empty
      verify(api, never()).sendTransaction(anyString())
    }
  }

  private def indexed(box: InputUTXO): IndexedBox = {
    val input = box.input
    IndexedBox(NodeBox(box.id.toString, input.getTransactionId, box.value, input.getTransactionIndex,
      input.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex))), "", input.getCreationHeight, 0L)
  }

  private def big(n: BigInt) = ErgoValue.of(n.bigInteger)
  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
}
