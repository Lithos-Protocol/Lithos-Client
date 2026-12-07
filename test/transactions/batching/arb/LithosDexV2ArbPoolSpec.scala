package transactions.batching.arb

import configs.BatchingConfig
import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.v2.{LD2Genesis, LD2PublicGate, LD2Scripts, LD2Settlement, LD2Swaps}
import node.MutationConversions._
import node.model.NodeBox
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{BlockchainContext, ErgoType, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import sigma.Colls
import support.LDNodeFixtures
import transactions.batching.tracking.{PoolDeployment, TrackedBox, TrackedPools}
import transactions.candidate.BlockTxMessages.CandidateTx
import work.lithos.mutations.{InputUTXO, Token, UTXO}

/** Arb legs through LithosDex V2 pools at the public tier (Op 0, non-Lithos blocks). */
class LithosDexV2ArbPoolSpec extends AnyFlatSpec with Matchers with MockitoSugar {
  import ArbFixtures.{Erg, Lit}

  private val (nodeContext, _, wallet) = support.FakeNodeContext(mock[node.NodeApi], numAddresses = 1)
  private val network = nodeContext.getNetwork
  private val tokenY = LDHelpers.getTokenY(network)
  private val settlementNft = ErgoId.create("71" * 32)
  private val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, settlementNft))
  private val hubIds = LD2Scripts.FullRangeIds(
    ErgoId.create("41" * 32), ErgoId.create("42" * 32), ErgoId.create("43" * 32), None, tokenY
  )
  private val hubPoolScripts = scripts.fullRangePool(hubIds)
  private val clId = ErgoId.create("51" * 32)
  private val rent = 2L * Erg

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
  private val zero = ErgoValue.of(java.math.BigInteger.ZERO)

  private def emissionBox(ctx: BlockchainContext, lenders: Seq[Array[Byte]] = Seq.empty): InputUTXO =
    LDNodeFixtures.nodeBox(ctx, UTXO(ScriptGenerator.mkSigTrue(ctx), Erg,
      Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
      Seq(ErgoValue.of(7), byteColls(lenders), ErgoValue.of(0L), ErgoValue.of(0L))), 0, "c1" * 32).toInputUTXO(ctx)

  private def singletonBox(ctx: BlockchainContext, exclusions: Seq[Array[Byte]] = Seq.empty): InputUTXO =
    LDNodeFixtures.nodeBox(ctx, UTXO(scripts.settlement, Erg,
      Seq(Token(settlementNft, 1L)),
      Seq(longs(LD2Settlement.Params().toSeq: _*), byteColls(exclusions), byteColls(scripts.poolTypes),
        bytes(scripts.settlementLogic.hashedValueBytes),
        ErgoValue.pairOf(ErgoValue.of(0), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), 0, "c2" * 32).toInputUTXO(ctx)

  private def hubBox(ctx: BlockchainContext, erg: Long = 100L * Erg, lit: Long = 200L * Erg): NodeBox =
    LDNodeFixtures.nodeBox(ctx, UTXO(scripts.fullRange.guard, erg + rent,
      Seq(Token(hubIds.poolNft, 1L), Token(tokenY, lit), Token(hubIds.provisionToken, 100L)),
      Seq(longs(LD2Genesis.DefaultFullRangePolicy: _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
        byteColls(Seq(Array.emptyByteArray, tokenY.getBytes, hubIds.vaultNft.getBytes,
          hubIds.provisionToken.getBytes, hubPoolScripts.provisionGuard.hashedPropBytes)),
        ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY))), 0, "a1" * 32)

  private def clBox(ctx: BlockchainContext, erg: Long = 50L * Erg, lit: Long = 100L * Erg): NodeBox =
    LDNodeFixtures.nodeBox(ctx, UTXO(scripts.cl.guard, erg + rent, Seq(Token(clId, 2L), Token(tokenY, lit)),
      Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
        ErgoValue.pairOf(ErgoValue.of(BigInt(erg).bigInteger), ErgoValue.of(BigInt(lit).bigInteger)),
        longs(0L, 0L, rent),
        byteColls(Seq(Array.emptyByteArray, tokenY.getBytes)))), 0, "a2" * 32)

  private def read(ctx: BlockchainContext, box: NodeBox, height: Int,
                   lenders: Seq[Array[Byte]] = Seq.empty): LithosDexV2ArbPool = {
    val input = box.toInputUTXO(ctx)
    val state = if (box.assets.head.tokenId == hubIds.poolNft.toString) LD2Swaps.fullRange(input, scripts)
      else LD2Swaps.position(input, scripts, clId)
    LithosDexV2ArbPool(state.get, LD2PublicGate(emissionBox(ctx, lenders), singletonBox(ctx), Vector.empty), height)
  }

  "A V2 leg" should "sign public Op 0 swaps outside Lithos blocks and read back matching reserves" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val limits = configs.CandidateConfig.Default.limitsFor(configs.CandidateSourceConfig.Arb)
      for {
        box <- Seq(hubBox(ctx), clBox(ctx))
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
        val member = CandidateTx.signed(leg, ArbKind.LithosDexCycle)
        member.cost should be < 26000L
        limits.maxTxs.toLong * member.sizeBytes should be <= limits.maxBytes
        swap.after.quote(Erg, xIn) shouldBe after.quote(Erg, xIn)
      }
    }
  }

  it should "refuse Op 0 public swaps when the block miner is a live non-excluded lender" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val box = hubBox(ctx)
      val pool = read(ctx, box, height, lenders = Seq(wallet.contract.hashedPropBytes))
      val swap = pool.swap(3L * Erg, xIn = true).get
      val carry = LDNodeFixtures.nodeBox(ctx, UTXO(wallet.contract, 10L * Erg), 0, "b3" * 32).toInputUTXO(ctx)
      an[Exception] should be thrownBy ArbLeg.build(ctx, wallet, swap, box.toInputUTXO(ctx), Seq(carry), wallet.contract, height)
      ArbKind.cycle(Seq(pool)) shouldBe ArbKind.LithosDexCycle
    }
  }

  "Discovery" should "route public V2 pools alongside other DEX venues and honor denied pools" in {
    nodeContext.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val v1 = ArbFixtures.canonicalPool(ctx, 500L * Erg, 1000L * Erg)
      val ergoDex = ArbFixtures.nativePool(ctx, ArbFixtures.id(91), Lit, 1200L * Erg, 500L * Erg)
      val boxes = Seq(hubBox(ctx), clBox(ctx))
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
