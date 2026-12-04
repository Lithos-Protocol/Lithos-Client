package transactions.batching.arb

import configs.BatchingConfig
import lithosdex.LDHelpers
import lithosdex.v2.{LD2Contracts, LD2Genesis, LD2Swaps}
import node.MutationConversions._
import node.model.NodeBox
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import sigma.Colls
import support.LDNodeFixtures
import transactions.batching.tracking.{PoolDeployment, TrackedBox, TrackedPools}
import transactions.candidate.BlockTxMessages.CandidateTx
import work.lithos.mutations.{InputUTXO, Token, UTXO}

/** Arb legs through LithosDex V2 pools: each signs against the compiled contract, and each state reads back from its successor. */
class LithosDexV2ArbPoolSpec extends AnyFlatSpec with Matchers with MockitoSugar {
  import ArbFixtures.{Erg, Lit}

  private val (nodeContext, _, wallet) = support.FakeNodeContext(mock[node.NodeApi], numAddresses = 1)
  private val network = nodeContext.getNetwork
  private val tokenY = LDHelpers.getTokenY(network)
  private val hub = new LD2Contracts.Hub(ErgoId.create("41" * 32), ErgoId.create("42" * 32), ErgoId.create("43" * 32), tokenY, network)
  private val cl = new LD2Contracts.CL(tokenY, network)
  private val clId = ErgoId.create("51" * 32)
  private val rent = 2L * Erg

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private val noProducer = ErgoValue.of(Colls.fromArray(Array.emptyByteArray), scalaByteType)
  private val zero = ErgoValue.of(java.math.BigInteger.ZERO)

  private def hubBox(ctx: BlockchainContext, session: Seq[Long], erg: Long = 100L * Erg, lit: Long = 200L * Erg): NodeBox =
    LDNodeFixtures.nodeBox(ctx, UTXO(hub.pool.guard, erg + rent,
      Seq(Token(hub.poolNft, 1L), Token(tokenY, lit), Token(hub.provisionToken, 100L)),
      Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY),
        longs(LD2Genesis.HubSeed(erg, lit, rent).policy: _*), longs(0L, 0L, rent), ErgoValue.pairOf(zero, zero),
        ErgoValue.pairOf(longs(session: _*), noProducer))), 0, "a1" * 32)

  private def clBox(ctx: BlockchainContext, session: Seq[Long], erg: Long = 50L * Erg, lit: Long = 100L * Erg): NodeBox =
    LDNodeFixtures.nodeBox(ctx, UTXO(cl.pool.guard, erg + rent, Seq(Token(clId, 2L), Token(tokenY, lit)),
      Seq(longs(9955L, 9955L, 15L, 7500L, 6000L, LDHelpers.MIN_RENT),
        ErgoValue.pairOf(ErgoValue.of(BigInt(erg).bigInteger), ErgoValue.of(BigInt(lit).bigInteger)),
        longs(0L, 0L, rent), longs(session: _*), noProducer)), 0, "a2" * 32)

  private def read(ctx: BlockchainContext, box: NodeBox, height: Int): LithosDexV2ArbPool = {
    val input = box.toInputUTXO(ctx)
    val state = if (box.assets.head.tokenId == hub.poolNft.toString) LD2Swaps.hub(input, hub) else LD2Swaps.position(input, cl, clId)
    LithosDexV2ArbPool(state.get, height)
  }

  "A V2 leg" should "sign on idle and same-height closed pools and read back as the state it was priced on" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val limits = configs.CandidateConfig.Default.limitsFor(configs.CandidateSourceConfig.Arb)
      for {
        // Active at the tip is idle for the block after it
        session <- Seq(Seq(0L, 0L, 0L), Seq(height - 1L, 1L, 5L), Seq(height.toLong, 2L, 5L))
        box <- Seq(hubBox(ctx, session), clBox(ctx, session))
        xIn <- Seq(true, false)
      } {
        val pool = read(ctx, box, height)
        val swap = pool.swap(3L * Erg, xIn).get
        swap.amountOut shouldBe pool.quote(3L * Erg, xIn)
        (swap.amountOut.toDouble / swap.amountIn) should be < pool.marginal(xIn)
        val held = if (xIn) Seq.empty else Seq(Token(tokenY, 5L * Erg))
        val carry = LDNodeFixtures.nodeBox(ctx, UTXO(wallet.contract, 10L * Erg, held), 0, "b1" * 32).toInputUTXO(ctx)
        val leg = ArbLeg.build(ctx, wallet, swap, box.toInputUTXO(ctx), Seq(carry), wallet.contract, height)
        val next = LDNodeFixtures.nodeBox(ctx, InputUTXO(leg.getOutputsToSpend.get(0)).toUTXO, 0, "b2" * 32)
        val after = ArbPoolEntry(pool, box).read(ctx, next).get.asInstanceOf[LithosDexV2ArbPool]
        after.reserves shouldBe swap.after.asInstanceOf[LithosDexV2ArbPool].reserves
        after.state.session shouldBe session
        val member = CandidateTx.signed(leg, ArbKind.LithosDexCycle)
        // It shares its cap with the dearer ErgoDEX CL leg, which the cycle spec holds to the budget
        member.cost should be < 22000L
        limits.maxTxs.toLong * member.sizeBytes should be <= limits.maxBytes
        swap.after.quote(Erg, xIn) shouldBe after.quote(Erg, xIn)
      }
    }
  }

  it should "not read a pool in a protected session as tradable" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val idle = hubBox(ctx, Seq(0L, 0L, 0L))
      ArbPoolEntry(read(ctx, idle, height), idle).read(ctx, hubBox(ctx, Seq(height.toLong, 1L, 5L))) shouldBe None
      ArbKind.cycle(Seq(read(ctx, idle, height))) shouldBe ArbKind.LithosDexCycle
    }
  }

  "Discovery" should "leave trades between rebated pools to the protected close and route the rest" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val v1 = ArbFixtures.canonicalPool(ctx, 500L * Erg, 1000L * Erg)
      val ergoDex = ArbFixtures.nativePool(ctx, ArbFixtures.id(91), Lit, 1200L * Erg, 500L * Erg)
      val boxes = Seq(hubBox(ctx, Seq(0L, 0L, 0L)), clBox(ctx, Seq(0L, 0L, 0L)))
      val v2 = boxes.map(box => ArbPoolEntry(read(ctx, box, height), box))
      val ids = v2.map(_.nft)
      val tracked = TrackedPools.seeded(height - 1, "01" * 32, Seq(
        TrackedBox(v1, height - 1, PoolDeployment.LithosDexNative(transactions.batching.lithosdex.DexContracts(ctx))),
        TrackedBox(ergoDex, height - 1, PoolDeployment.ErgoDexNative)), cut = false)
      def found(previous: Option[ArbIndex], denied: Set[String] = Set.empty, pools: Seq[ArbPoolEntry] = v2) =
        ArbDiscovery.index(ctx, tracked, previous, BatchingConfig.Default, denied, _ => true, v2 = pools,
          rebated = ids.toSet + ArbFixtures.CanonicalNft)

      val index = found(None)
      index.pools.keySet shouldBe Set(ArbFixtures.CanonicalNft, ergoDex.assets.head.tokenId) ++ ids
      index.routes.map(_.pools).toSet shouldBe
        (ArbFixtures.CanonicalNft +: ids).map(nft => Set(nft, ergoDex.assets.head.tokenId)).toSet
      found(Some(index)).routes should be theSameInstanceAs index.routes
      found(None, denied = ids.toSet).pools.keySet shouldBe Set(ArbFixtures.CanonicalNft, ergoDex.assets.head.tokenId)
      found(Some(index), pools = Seq.empty).pools.keySet should contain noElementsOf ids
    }
  }
}
