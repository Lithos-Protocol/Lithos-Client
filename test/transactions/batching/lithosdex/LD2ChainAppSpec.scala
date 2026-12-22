package transactions.batching.lithosdex

import akka.actor.{Actor, ActorSystem, Props}
import akka.testkit.TestKit
import api.LDPoolIndex
import api.LithosApiErrors.{LithosBadRequest, LithosUnprocessable}
import com.google.gson.JsonParser
import configs.CandidateConfig
import contracts.specs.emission.EmissionSpecBase
import lfsm.LFSMHelpers
import lithosdex.LDHelpers
import lithosdex.v2._
import mining.CandidateTxBuilder
import mutations.NodeWallet
import node.MutationConversions._
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import play.api.libs.json.{JsObject, JsString, Json}
import sigma.Colls
import state.synchronization.CompleteMempool
import support.FakeNodeContext
import transactions.ProtocolContracts
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.CandidateBudget
import transactions.engine.execution.LD2Execution
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.io.Source
import scala.util.Success

/**
 * App-layer specs for chained orders and surplus boxes:
 *  - [[LD2VenueRoster]]: one ErgoDEX pool per pair, and the list's priority and cap
 *  - [[LD2ChainPlanner]]: 2-to-4-hop path search, equal-marginal-price direct/chain splitting,
 *    intermediate arrival minimums consistent with `minOutput`, and default named venues
 *  - [[LD2ArbSource]]: confirmed and mempool chain discovery, path-ordered multi-batch scheduling
 *    with in-block continuations, `missingDirectLimit` skipping, all-hops-fit rollback, and
 *    standalone + piggybacked `LD2_ChainSurplus` release
 *  - [[LD2Execution]]: `/dex/v2/chains/check` and `/dex/v2/chains` (`chain-only`, `split`,
 *    `direct-only` 422) plus `finishOrder` (`cancel`, `expire`, `fallback` 400)
 */
class LD2ChainAppSpec extends TestKit(ActorSystem("LD2ChainAppSpec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {

  private implicit val worker: scala.concurrent.ExecutionContext = system.dispatcher
  private val budget = CandidateBudget(491520L, 3000000L)
  private val erg    = Parameters.OneErg
  private val rent   = 2L * erg
  private val zero   = ErgoValue.of(BigInteger.ZERO)

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private def makeFullRange(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            ids: LD2Scripts.FullRangeIds,
                            realX: Long,
                            realY: Long,
                            txTag: String): LD2Swaps.Pool = {
    val poolScripts = scripts.fullRangePool(ids)
    val value = if (ids.tokenX.isEmpty) realX + rent else rent
    val toks = Seq(Token(ids.poolNft, 1L)) ++
      ids.tokenX.map(Token(_, realX)).toSeq ++
      Seq(Token(ids.tokenY, realY), Token(ids.provisionToken, 100L))
    val box = UTXO(scripts.fullRange.guard, value, toks, Seq(
      longs(LD2Genesis.DefaultFullRangePolicy: _*),
      ErgoValue.pairOf(zero, zero),
      longs(0L, 0L, rent),
      byteColls(Seq(
        ids.tokenX.fold(Array.emptyByteArray)(_.getBytes),
        ids.tokenY.getBytes,
        ids.vaultNft.getBytes,
        ids.provisionToken.getBytes,
        poolScripts.provisionGuard.hashedPropBytes
      )),
      ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)
    ))
    LD2Swaps.fullRange(inputAt(box, ctx, 1, txTag * 32), scripts).get
  }

  private def makeLegacyN2t(ctx: BlockchainContext,
                            script: Contract,
                            token: ErgoId,
                            ergRes: Long,
                            tokRes: Long,
                            nft: ErgoId,
                            feeInt: Int,
                            txTag: String): LD2SettlementBuilder.LegacyVenue = {
    val lp = ErgoId.create("89" * 32)
    val box = UTXO(script, ergRes, Seq(Token(nft, 1L), Token(lp, 1000L), Token(token, tokRes)), Seq(ErgoValue.of(feeInt)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, txTag * 32), LD2Settlement.KindErgoDexN2T).get
  }

  // ── LD2VenueRoster ─────────────────────────────────────────────────────────────────────────────

  "LD2VenueRoster" should "list one ErgoDEX pool per pair by configured order, reserve its place, and leave room for positions last" in {
    val (node, _, _) = FakeNodeContext(numAddresses = 1)
    val network = node.getNetwork
    val litId   = LDHelpers.getTokenY(network)
    val tokenA  = ErgoId.create("57" * 32)
    val tokenB  = ErgoId.create("59" * 32)
    val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, ErgoId.create("71" * 32)))
    val ergLit  = LD2SettlementBuilder.canonicalPair(None, Some(litId))
    def nft(n: Int): ErgoId = ErgoId.create(f"8$n%x" * 32)
    val N2T = LD2Settlement.KindErgoDexN2T
    val Mew = LD2Settlement.KindMewT2T

    node.getClient.execute { ctx =>
      val script = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      def mew(id: ErgoId, tag: String): LD2SettlementBuilder.LegacyVenue = {
        val box = UTXO(script, erg, Seq(Token(id, 1L), Token(ErgoId.create("89" * 32), 1000L),
          Token(tokenA, 100L * erg), Token(tokenB, 100L * erg)), Seq(ErgoValue.of(9970)))
        LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, tag * 32), Mew).get
      }
      val shallow = makeLegacyN2t(ctx, script, tokenA, 10L * erg, 10L * erg, nft(1), feeInt = 997, txTag = "a1")
      val deep    = makeLegacyN2t(ctx, script, tokenA, 9000L * erg, 9000L * erg, nft(2), feeInt = 990, txTag = "a2")
      val onLit   = makeLegacyN2t(ctx, script, litId, 9000L * erg, 9000L * erg, nft(3), feeInt = 997, txTag = "a3")
      val mew1    = mew(nft(4), "a4")
      val mew2    = mew(nft(5), "a5")
      val boxes   = Seq(shallow, deep, onLit, mew1, mew2).map(v => new ErgoId(v.entry.id) -> v).toMap

      val reads = scala.collection.mutable.ArrayBuffer.empty[ErgoId]
      def load(pools: LD2VenueRoster.ConfiguredPools, hub: Option[(Array[Byte], Array[Byte])] = None,
               missing: Set[ErgoId] = Set.empty): Vector[ErgoId] = {
        reads.clear()
        pools.load(hub) { (id, _) =>
          reads += id
          if (missing(id)) scala.util.Failure(new RuntimeException("index behind")) else Success(boxes(id))
        }.map(v => new ErgoId(v.entry.id))
      }

      // The first pool configured on a pair is listed however much deeper the second is. Mew pools all pass.
      val pools = new LD2VenueRoster.ConfiguredPools(Vector(nft(1) -> N2T, nft(2) -> N2T, nft(3) -> N2T, nft(4) -> Mew, nft(5) -> Mew))
      load(pools) shouldBe Vector(nft(1), nft(3), nft(4), nft(5))
      // Once its pair is known, the unlisted pool is not read again.
      load(pools) shouldBe Vector(nft(1), nft(3), nft(4), nft(5))
      reads should not contain nft(2)
      // The listed pool failing to load leaves its pair without one, not with the other.
      load(pools, missing = Set(nft(1))) shouldBe Vector(nft(3), nft(4), nft(5))
      // The V1 hub takes ERG/LIT while it is listed, and gives it back when it is not.
      load(pools, hub = Some(ergLit)) shouldBe Vector(nft(1), nft(4), nft(5))
      load(pools) should contain(nft(3))
      // Configured the other way round, the deep pool is the canonical one.
      load(new LD2VenueRoster.ConfiguredPools(Vector(nft(2) -> N2T, nft(1) -> N2T))) shouldBe Vector(nft(2))

      // Positions, which anyone can open, take only the places that the hubs and configured pools leave.
      def range(n: Int): LD2SettlementBuilder.V2Venue = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts,
        LD2Scripts.FullRangeIds(ErgoId.create(f"b1$n%02x" + "00" * 30), ErgoId.create(f"b2$n%02x" + "00" * 30),
          ErgoId.create(f"b3$n%02x" + "00" * 30), None, ErgoId.create(f"b4$n%02x" + "00" * 30)), 100L * erg, 100L * erg, f"$n%02x"))
      val hub   = range(0)
      val many  = (1 to 40).map(range)
      val roster = LD2VenueRoster.select(LD2Settlement.Params(), Some(hub), None, Seq(hub, many.head), Seq(mew2), Seq(deep, mew1, mew2), many.tail)
      roster should have size LD2VenueRoster.MaxVenues
      roster.take(5).map(_.idHex) shouldBe Vector(hub, many.head, mew2, deep, mew1).map(_.idHex)
      roster.map(_.idHex).distinct should have size roster.size
    }
  }

  // ── 1. LD2ChainPlanner unit tests ──────────────────────────────────────────────────────────────

  "LD2ChainPlanner" should "pick the best multi-hop path, split with a direct pool at equal marginal price, and derive tight step minimums" in {
    val (node, _, _) = FakeNodeContext(numAddresses = 1)
    val network = node.getNetwork
    val litId   = LDHelpers.getTokenY(network)
    val tokenA  = ErgoId.create("57" * 32)
    val tokenB  = ErgoId.create("59" * 32)
    val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, ErgoId.create("71" * 32)))
    val params  = LD2Settlement.Params()

    node.getClient.execute { ctx =>
      val legacyContract = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      val vHub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts,
        LD2Scripts.FullRangeIds(ErgoId.create("41" * 32), ErgoId.create("42" * 32), ErgoId.create("43" * 32), None, litId),
        2000L * erg, 4000L * erg, "a1"))
      val vLitA = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts,
        LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32), ErgoId.create("46" * 32), Some(litId), tokenA),
        4000L * erg, 2000L * erg, "a2"))
      val vAB = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts,
        LD2Scripts.FullRangeIds(ErgoId.create("47" * 32), ErgoId.create("48" * 32), ErgoId.create("49" * 32), Some(tokenA), tokenB),
        2000L * erg, 2000L * erg, "a3"))
      val vDirShallow = makeLegacyN2t(ctx, legacyContract, tokenA, 50L * erg, 50L * erg, ErgoId.create("81" * 32), feeInt = 997, txTag = "a4")
      val venues  = Vector[LD2SettlementBuilder.Venue](vHub, vLitA, vAB, vDirShallow)
      val entries = venues.map(_.entry)

      // 1. Finds 2-hop ERG -> LIT -> tokenA and 3-hop ERG -> LIT -> tokenA -> tokenB.
      LD2ChainPlanner.findPaths(entries, None, Some(tokenA)) should contain(Vector(None, Some(litId), Some(tokenA)))
      LD2ChainPlanner.findPaths(entries, None, Some(tokenB)) should contain(Vector(None, Some(litId), Some(tokenA), Some(tokenB)))

      // 2. For 100 ERG against shallow direct (50/50, 0.3% fee) + deep 2-hop (2000/4000 -> 4000/2000, 0.45% each),
      //    equal-marginal-price split sends a small slice to direct and the bulk to the chain, beating both!
      val split = LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 100L * erg, 1L, splitDirect = true).get
      split.mode shouldBe "split"
      split.directAmountIn should be > 0L
      split.chainAmountIn should be > 0L
      split.directAmountIn + split.chainAmountIn shouldBe 100L * erg
      split.totalExpectedOut should be > split.directOnlyOut
      split.totalExpectedOut should be > split.chainOnlyOut
      split.chain.get.namedVenues should contain allOf (vDirShallow.input.tokens.head.id, vHub.pool.id, vLitA.pool.id)

      // 3. Intermediate step minimums scale with minOutput so tight minOutput produces tight intermediate minimums.
      val chainOnly = LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 20L * erg, 1L, splitDirect = false).get
      chainOnly.mode shouldBe "chain-only"
      val expNet = chainOnly.chain.get.expectedFinalNet
      val tightMin = expNet * 99L / 100L
      val tightPlan = LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 20L * erg, tightMin, splitDirect = false).get.chain.get
      val hop0Fwd = tightPlan.hops.head.forwardAmount
      tightPlan.path(1).minAmount should be >= (hop0Fwd * 98L / 100L)
      tightPlan.path(1).minAmount should be <= hop0Fwd

      // 4. When direct pool is deep enough that its post-trade marginal rate beats the 2-hop zero-impact rate,
      //    planner recommends direct-only unless splitDirect = false.
      val vDirDeep = makeLegacyN2t(ctx, legacyContract, tokenA, 5000L * erg, 5000L * erg, ErgoId.create("82" * 32), feeInt = 997, txTag = "a5")
      val deepVenues = Vector[LD2SettlementBuilder.Venue](vHub, vLitA, vDirDeep)
      val deepPlan = LD2ChainPlanner.plan(params, deepVenues.map(_.entry), deepVenues, None, Some(tokenA), 5L * erg, 1L, splitDirect = true).get
      deepPlan.mode shouldBe "direct-only"
      val forcedChain = LD2ChainPlanner.plan(params, deepVenues.map(_.entry), deepVenues, None, Some(tokenA), 5L * erg, 1L, splitDirect = false).get
      forcedChain.mode shouldBe "chain-only"

      // 5. The amount comes from the caller. A split search over 10^18 nanoERG still evaluates only a
      //    bounded number of splits, where an uncapped one would evaluate millions.
      val started = System.nanoTime()
      val huge = LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 1000000000000000000L, 1L, splitDirect = true).get
      val tookMs = (System.nanoTime() - started) / 1000000L
      huge.directAmountIn + huge.chainAmountIn shouldBe 1000000000000000000L
      withClue(s"planning took $tookMs ms: ")(tookMs should be < 20000L)

      // 6. Each leg of a split takes at least 1% of the amount. Against a direct pool 500 times deeper
      //    than the chain, the best split gives the chain about 0.1%; it still gets 1%, which needs the
      //    amount times 100 without wrapping.
      val vDirHuge = makeLegacyN2t(ctx, legacyContract, tokenA, 1000000L * erg, 1000000L * erg, ErgoId.create("83" * 32), feeInt = 997, txTag = "a6")
      val hugeVenues = Vector[LD2SettlementBuilder.Venue](vHub, vLitA, vDirHuge)
      val leastLeg = LD2ChainPlanner.plan(params, hugeVenues.map(_.entry), hugeVenues, None, Some(tokenA), 1000000000000000000L, 1L, splitDirect = true).get
      leastLeg.mode shouldBe "split"
      leastLeg.chainAmountIn should be >= 10000000000000000L
      leastLeg.directAmountIn should be >= 10000000000000000L

      // 7. Routes compare by what the trader keeps: a direct order pays one tier, a chain one per hop,
      //    a split both. Whatever a tier is worth, the plan is the one with the most output left.
      val grossSplit = LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 100L * erg, 1L, splitDirect = true).get
      grossSplit.mode shouldBe "split"
      val (s, c, d) = (grossSplit.totalExpectedOut, grossSplit.chainOnlyOut, grossSplit.directOnlyOut)
      val hops = grossSplit.chain.get.feeTiers.toLong
      def best(t: Long): String = Seq(
        "split"       -> (BigInt(s) - BigInt(1 + hops) * t),
        "chain-only"  -> (BigInt(c) - BigInt(hops) * t),
        "direct-only" -> (BigInt(d) - BigInt(t))).maxBy(_._2)._1
      Seq(0L, (s - d) / (hops * 4), (s - d) / hops + 1, c).foreach { t =>
        withClue(s"tier worth $t: ") {
          LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 100L * erg, 1L, splitDirect = true,
            tierValueOut = t).get.mode shouldBe best(t)
        }
      }
      // A tier worth more than the gap between the routes takes the one paying fewest tiers
      val gap = BigInt(s) - BigInt(d)
      best((gap / hops + 1).toLong) should not be "split"
      // 8. What the trader gets without Lithos: V2 pools at their public fee, one pool per swap, no routing fee.
      val (directOut, directVia) = LD2ChainPlanner.bestPublicSwap(venues, None, Some(tokenA), 20L * erg).get
      directVia shouldBe vDirShallow.input.tokens.head.id
      directOut shouldBe vDirShallow.entry.quoteNow(BigInt(20L * erg), sellsX = true).toLong
      val (manualOut, via) = LD2ChainPlanner.manualTwoSwap(entries, venues, None, Some(tokenA), 20L * erg).get
      via shouldBe Some(litId)
      val litOut = vHub.pool.quote(20L * erg, xIn = true).get.amountOut
      manualOut shouldBe vLitA.pool.quote(litOut, xIn = vLitA.pool.tokenX.contains(litId)).get.amountOut
      litOut should be < vHub.pool.quote(20L * erg, xIn = true, settle = true).get.amountOut
      LD2ChainPlanner.manualTwoSwap(entries, venues, None, Some(tokenB), 20L * erg).map(_._2) shouldBe Some(Some(tokenA))
      LD2ChainPlanner.manualTwoSwap(Seq(vDirShallow.entry), Vector(vDirShallow), None, Some(tokenA), erg) shouldBe None

      // 9. The plan reports the routing fee it was quoted with. A chain through V2 pools alone pays the top rate.
      chainOnly.chain.get.v2ShareBps shouldBe 10000L
      chainOnly.chain.get.routingFeeBps shouldBe BigDecimal(40)
      chainOnly.feeTiers shouldBe 1L
      grossSplit.feeTiers shouldBe 1L + hops
      val gross = chainOnly.chain.get.expectedFinalNet + chainOnly.chain.get.routingCost
      BigDecimal(chainOnly.chain.get.routingCost) / gross * 10000 should (be >= BigDecimal(39.9) and be <= BigDecimal(40.1))

      // 10. A longer route is taken only when it leaves the trader more. tokenA -> tokenB is direct here, and the
      //     detour tokenA -> LIT -> ERG -> tokenB loses to ERG's own pool, so every plan keeps the shorter path.
      val vErgB = makeLegacyN2t(ctx, legacyContract, tokenB, 2000L * erg, 2000L * erg, ErgoId.create("84" * 32), feeInt = 997, txTag = "a7")
      val detour = venues :+ vErgB
      val routed = LD2ChainPlanner.plan(params, detour.map(_.entry), detour, Some(litId), Some(tokenB), 20L * erg, 1L, splitDirect = false).get
      val longer = LD2ChainPlanner.findPaths(detour.map(_.entry), Some(litId), Some(tokenB)).filter(_.size > 3)
      longer should not be empty
      routed.chain.get.path should have size 3
      longer.flatMap(p => LD2ChainPlanner.quoteChain(params, detour.map(_.entry), detour, p, 20L * erg))
        .foreach(_.expectedFinalNet should be <= routed.chain.get.expectedFinalNet)

      // The extra placement changes close decisions only. A single placement wins the exact tie.
      val reverse = LD2ChainPlanner.plan(params, entries, venues, Some(tokenA), None, 17L * erg, 1L,
        tierValueOut = params.minLithosFeeErg).get
      reverse.mode shouldBe "split"
      val margin = reverse.totalExpectedOut - reverse.chainOnlyOut - params.minLithosFeeErg
      margin shouldBe 40714L +- 5L
      def priced(placement: Long) = LD2ChainPlanner.planWithFees(params, entries, venues, Some(tokenA), None,
        17L * erg, 1L, true, None, None, Some(LD2ChainPlanner.RouteFees(params.minLithosFeeErg, placement, 1))).get
      priced(margin - 1L).mode shouldBe "split"
      priced(margin).mode shouldBe "chain-only"
      priced(Parameters.MinFee).placements shouldBe 1
      LD2ChainPlanner.planWithFees(params, entries, venues, Some(tokenA), None, 17L * erg, 1L,
        true, None, None, None) shouldBe LD2ChainPlanner.plan(params, entries, venues, Some(tokenA), None, 17L * erg, 1L)

      // A negative tier value is no quote at all
      LD2ChainPlanner.plan(params, entries, venues, None, Some(tokenA), 100L * erg, 1L, tierValueOut = -1L) shouldBe None
    }
  }

  it should "resolve the ERG/LIT slot-zero conflict via band-capped splits on 30bp CL and direct+multi-hop split on 20bp CL" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val network = node.getNetwork
    val litId   = LDHelpers.getTokenY(network)
    val usdId   = ErgoId.create("58" * 32)
    val settlementNft = ErgoId.create("71" * 32)
    val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, settlementNft))
    val params  = LD2Settlement.Params()
    val litPerErg = 18L

    node.getClient.execute { ctx =>
      val legN2tContract = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      val legT2tContract = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 3) }", Seq.empty[Mutator])
      val v1Contract     = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 4) }", Seq.empty[Mutator])
      val vTypes         = scripts.poolTypes ++ Vector(legN2tContract.hashedPropBytes, legT2tContract.hashedPropBytes, v1Contract.hashedPropBytes)

      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("41" * 32), ErgoId.create("42" * 32), ErgoId.create("43" * 32), None, litId)
      val litUsdIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32), ErgoId.create("46" * 32), Some(litId), usdId)
      val vHub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 539L * erg, 539L * litPerErg * erg, "c1"))
      val vLitUsd = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, litUsdIds, 400L * litPerErg * erg, 400L * erg, "c2"))
      val vErgUsd = makeLegacyN2t(ctx, legN2tContract, usdId, 1800L * erg, 1800L * erg, ErgoId.create("81" * 32), feeInt = 997, txTag = "c3")
      val vErgoDexLit = makeLegacyN2t(ctx, legN2tContract, litId, 246L * erg, 246L * litPerErg * erg, ErgoId.create("82" * 32), feeInt = 996, txTag = "c4")
      val v1Box = inputAt(UTXO(v1Contract, 849L * erg,
        Seq(Token(ErgoId.create("83" * 32), 1L), Token(litId, 849L * litPerErg * erg), Token(ErgoId.create("84" * 32), 1000L)),
        Seq(ErgoValue.of(1000L), longs(9985L, 15L, 15L), longs(0L, 0L), zero, zero)), ctx, 0, "c5" * 32)
      val v1Hub = LD2SettlementBuilder.V1HubVenue.parse(v1Box, litId).get

      def makeCl(clIdHex: String, protFeeNum: Long, tag: String): LD2SettlementBuilder.V2Venue = {
        val clId = ErgoId.create(clIdHex * 32)
        val realX = 77L * erg
        val realY = 77L * litPerErg * erg
        val box = UTXO(scripts.cl.guard, realX + rent, Seq(Token(clId, 2L), Token(litId, realY)), Seq(
          longs(9700L, protFeeNum, 15L, LDHelpers.MIN_RENT, 5000L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(5L * realX).bigInteger), ErgoValue.of(BigInt(5L * realY).bigInteger)),
          longs(0L, 0L, rent),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes))
        ))
        LD2SettlementBuilder.V2Venue(LD2Swaps.parse(inputAt(box, ctx, 0, tag * 32), scripts).get)
      }

      // (a) With Balanced 30bp CL + 45bp Hub + 30bp V1 + 40bp ErgoDEX, band-capped splits clear
      //     both 24 ERG and 100 ERG in both directions in a single direct batch and sign cleanly.
      val cl30 = makeCl("51", 9970L, "c6")
      val pair30 = Vector[LD2SettlementBuilder.Venue](vHub, cl30, v1Hub, vErgoDexLit)
      val entries30 = pair30.map(_.entry)
      for (sizeErg <- Seq(24L, 100L); sellsErg <- Seq(true, false)) {
        val amt = if (sellsErg) sizeErg * erg else sizeErg * litPerErg * erg
        val legsOpt = LD2SettlementBuilder.splitResidual(params, entries30, pair30, amt, sellsX = sellsErg)
        withClue(s"30bp CL size=$sizeErg sellsErg=$sellsErg: ") {
          legsOpt.isDefined shouldBe true
          val legs = legsOpt.get
          legs.map(_.amountIn).sum shouldBe amt
          val batch = LD2Settlement.batch(params, entries30,
            if (sellsErg) BigInt(amt) else BigInt(0), if (sellsErg) BigInt(0) else BigInt(amt),
            legs.map(_.toSettlementLeg))
          val after = LD2SettlementBuilder.applyToEntries(entries30, legs)
          batch.bestExecution(after) shouldBe true
          batch.noGap(after) shouldBe true
        }
      }

      // Sign a real 100 ERG -> LIT direct batch with all 4 venues listed on ERG/LIT!
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val lenderKey = lender(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lenderKey, lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0, "c7" * 32)
      val (_, _, apiKeyUnused) = (0, 0, 0)
      val singStateHash = LD2Settlement.stateHash(entries30, Seq.empty)
      val singIn30 = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(vTypes), bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(singStateHash)), bytes(Array.fill[Byte](32)(0))
      )), ctx, 0, "c8" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))), ctx, 0, "ca" * 32)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      val genesis30 = new CandidateTxBuilder(wallet, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val guard30 = LD2SettlementBuilder.GuardData(emIn, genesis30.beaconOutput.get, cfgIn, genesis30.holdingOutput.get)
      val state30 = LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singIn30, scripts).get, entries30,
        pair30.map(v => v.idHex -> v).toMap, Vector.empty)
      val order100 = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get,
        LD2Orders.Terms(None, Some(litId), 100L * erg, 1L, 1000L, params.minLithosFeeErg, 0L, 0, height + 50,
          Vector(hubIds.poolNft))), ctx, 0, "cb" * 32), scripts).get
      val prodIn = inputAt(UTXO(wallet.contract, 20L * erg), ctx, 0, "cc" * 32)
      val lenderPk = Address.create(genesis30.lenderAddress).getPublicKeyGE
      val child = LD2CandidateContext.child(ctx, height, lenderPk)
      val built30 = LD2SettlementBuilder.buildBatch(child.context, scripts, state30, guard30,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Vector(order100), Seq(prodIn), wallet.p2pk, height,
        preHeader = Some(child.preHeader)).get
      wallet.sign(built30.tx).getId should not be empty

      // (a2) ERG/RSN as on mainnet: a deep 1% ErgoDEX pool and a shallow 0.3% one. The settlement takes whichever
      //      starts at the better rate, so listing both sends a large order into the shallow pool. With the deep
      //      pool alone, as the roster lists them, 250 and 500 ERG fill at its depth and sign.
      val rsnId   = ErgoId.create("5d" * 32)
      val deep    = makeLegacyN2t(ctx, legN2tContract, rsnId, 234957L * erg, 234957L * erg, ErgoId.create("85" * 32), feeInt = 990, txTag = "d1")
      val shallow = makeLegacyN2t(ctx, legN2tContract, rsnId, 4338L * erg, 4338L * erg, ErgoId.create("86" * 32), feeInt = 997, txTag = "d2")
      val rsnPool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, LD2Scripts.FullRangeIds(ErgoId.create("4a" * 32),
        ErgoId.create("4b" * 32), ErgoId.create("4c" * 32), None, rsnId), 200L * erg, 200L * erg, "d3"))
      val listed = new LD2VenueRoster.ConfiguredPools(Vector(deep, shallow).map(v => new ErgoId(v.entry.id) -> v.entry.kind))
        .load(None)((id, _) => Success(Vector(deep, shallow).find(_.entry.id.sameElements(id.getBytes)).get))
      listed.map(_.idHex) shouldBe Vector(deep.idHex)
      def outputOf(venues: Vector[LD2SettlementBuilder.Venue], ergIn: Long): Long =
        LD2SettlementBuilder.splitResidual(params, venues.map(_.entry), venues, ergIn * erg, sellsX = true)
          .fold(0L)(_.map(_.amountOut).sum)
      val canonicalRsn = Vector[LD2SettlementBuilder.Venue](rsnPool) ++ listed
      Seq(250L, 500L).foreach { size =>
        withClue(s"$size ERG to RSN: ") {
          outputOf(canonicalRsn, size) should be > outputOf(canonicalRsn :+ shallow, size) / 100L * 102L
          val entries = canonicalRsn.map(_.entry)
          val singRsn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
            longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(vTypes), bytes(scripts.settlementOpHashes),
            ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries, Seq.empty))), bytes(Array.fill[Byte](32)(0))
          )), ctx, 0, "d4" * 32)
          val state = LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singRsn, scripts).get, entries,
            canonicalRsn.map(v => v.idHex -> v).toMap, Vector.empty)
          val order = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get,
            LD2Orders.Terms(None, Some(rsnId), size * erg, 1L, 200L, params.minLithosFeeErg, 0L, 0, height + 50,
              canonicalRsn.map(v => new ErgoId(v.entry.id)))), ctx, 0, "d5" * 32), scripts).get
          val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard30,
            LD2SettlementBuilder.canonicalPair(None, Some(rsnId)), Vector(order), Seq(prodIn), wallet.p2pk, height,
            preHeader = Some(child.preHeader)).get
          wallet.sign(built.tx).getId should not be empty
        }
      }

      // (b) On the exact 20bp CL + 30bp V1 + 40bp ErgoDEX case where directOnlyOut == 0 for 24 & 100 ERG
      //     (1,800 LIT), LD2ChainPlanner.plan(..., splitDirect = true) probes maxDirect inside the noGap band
      //     and splits direct + multi-hop (beating chain-only) while signing both legs cleanly!
      val cl20 = makeCl("52", 9980L, "cd")
      val all20 = Vector[LD2SettlementBuilder.Venue](vHub, cl20, v1Hub, vErgoDexLit, vErgUsd, vLitUsd)
      val entries20 = all20.map(_.entry)
      val lit1800 = 100L * litPerErg * erg
      val splitLit = LD2ChainPlanner.plan(params, entries20, all20, Some(litId), None, lit1800, 1L, splitDirect = true).get
      splitLit.directOnlyOut shouldBe 0L
      splitLit.mode shouldBe "split"
      splitLit.directAmountIn should be > 0L
      splitLit.chainAmountIn should be > 0L
      splitLit.directAmountIn + splitLit.chainAmountIn shouldBe lit1800
      splitLit.totalExpectedOut should be > splitLit.chainOnlyOut

      val splitErg24 = LD2ChainPlanner.plan(params, entries20, all20, None, Some(litId), 24L * erg, 1L, splitDirect = true).get
      splitErg24.directOnlyOut shouldBe 0L
      splitErg24.mode shouldBe "split"
      splitErg24.totalExpectedOut should be > splitErg24.chainOnlyOut

      // Sign the direct slice + both hops of the 1,800 LIT split plan in real settlement batches!
      val singIn20 = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(params.toSeq: _*), byteColls(Seq.empty), byteColls(vTypes), bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries20, Seq.empty))), bytes(Array.fill[Byte](32)(0))
      )), ctx, 0, "ce" * 32)
      var st = LD2SettlementBuilder.ChainState(LD2SettlementBuilder.Singleton.parse(singIn20, scripts).get, entries20,
        all20.map(v => v.idHex -> v).toMap, Vector.empty)
      var funding = Seq(prodIn)

      val dirOrd = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get,
        LD2Orders.Terms(Some(litId), None, splitLit.directAmountIn, 1L, 1000L, params.minLithosFeeErg, 0L, 0, height + 50,
          splitLit.directVenues)), ctx, 0, "cf" * 32), scripts).get
      val cp = splitLit.chain.get
      val chOrd = LD2Chains.parse(inputAt(LD2Chains.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get,
        LD2Chains.Terms(cp.path, 2000L, params.minLithosFeeErg, 0L, height + 50, cp.namedVenues)), ctx, 0, "d0" * 32), scripts).get

      // Batch 1: direct LIT -> ERG slice inside the noGap band
      val bDir = LD2SettlementBuilder.buildBatch(child.context, scripts, st, guard30,
        LD2SettlementBuilder.canonicalPair(Some(litId), None), Vector(dirOrd), funding, wallet.p2pk, height,
        preHeader = Some(child.preHeader)).get
      val sDir = wallet.sign(bDir.tx)
      st = st.advance(sDir, scripts, bDir.updatedEntries, bDir.directionsAfter).get
      funding = sDir.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == wallet.contract).toSeq

      // Batch 2: hop 0 (LIT -> USD6)
      val bHop0 = LD2SettlementBuilder.buildBatch(child.context, scripts, st, guard30,
        LD2SettlementBuilder.canonicalPair(Some(litId), Some(usdId)), Vector(chOrd), funding, wallet.p2pk, height,
        preHeader = Some(child.preHeader)).get
      val sHop0 = wallet.sign(bHop0.tx)
      st = st.advance(sHop0, scripts, bHop0.updatedEntries, bHop0.directionsAfter).get
      funding = sHop0.getOutputsToSpend.asScala.map(InputUTXO(_)).filter(_.contract == wallet.contract).toSeq
      val contChain = sHop0.getOutputsToSpend.asScala.map(InputUTXO(_))
        .flatMap(o => LD2Chains.parse(o, scripts).toOption).head

      // Batch 3: hop 1 (USD6 -> ERG) finishing the chain with holdbacks & fee tiers settled
      val bHop1 = LD2SettlementBuilder.buildBatch(child.context, scripts, st, guard30,
        LD2SettlementBuilder.canonicalPair(Some(usdId), None), Vector(contChain), funding, wallet.p2pk, height,
        preHeader = Some(child.preHeader)).get
      val sHop1 = wallet.sign(bHop1.tx)
      sHop1.getId should not be empty
    }
  }

  // ── 2. LD2ArbSource chain + surplus discovery and path-ordered block scheduling ────────────────

  "LD2ArbSource" should "schedule a 2-hop mempool chain across batches in path order, skip missing-direct or non-fitting chains, and release surplus boxes" in {
    val (node, api, producer) = FakeNodeContext()
    val network = node.getNetwork
    val litId   = LDHelpers.getTokenY(network)
    val tokenA  = ErgoId.create("57" * 32)
    val settlementNft = ErgoId.create("71" * 32)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("41" * 32), ErgoId.create("42" * 32),
      ErgoId.create("43" * 32), None, litId)
    val litAIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32),
      ErgoId.create("46" * 32), Some(litId), tokenA)
    val dirNft = ErgoId.create("81" * 32)
    val spareNft = ErgoId.create("88" * 32)

    val settings = Configuration.from(Map(
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      // The second shares the first's pair, and the init proof stubbed below covers only the venues without it.
      "lithosdex-v2.settlement.legacyVenues" -> Seq(s"$dirNft:2", s"$spareNft:2")
    ))
    val scripts     = LD2ArbSource.configuredScripts(settings, network).get
    val hubScripts  = scripts.fullRangePool(hubIds)
    val litAScripts = scripts.fullRangePool(litAIds)

    val (hubPool, litAPool, dirVenue, spareVenue, singBox, emBox, cfgBox, prodBox, traderFund,
      litACreateTx, litACreateReq, tree) = node.getClient.execute { ctx =>
      val protocol  = ProtocolContracts(ctx)
      val lenderKey = lender(ctx)
      val legN2t    = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      val legT2t    = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 3) }", Seq.empty[Mutator])
      val vTypes    = scripts.poolTypes ++ Vector(legN2t.hashedPropBytes, legT2t.hashedPropBytes)

      val hub  = makeFullRange(ctx, scripts, hubIds, 2000L * erg, 4000L * erg, "b1")
      val litA = makeFullRange(ctx, scripts, litAIds, 4000L * erg, 2000L * erg, "b2")
      val dir  = makeLegacyN2t(ctx, legN2t, tokenA, 50L * erg, 50L * erg, dirNft, feeInt = 970, txTag = "b3")
      val spare = makeLegacyN2t(ctx, legN2t, tokenA, 500L * erg, 500L * erg, spareNft, feeInt = 970, txTag = "bd")

      val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(vTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0))
      )), ctx, 0, "b4" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
        ctx, 0, "b5" * 32)
      val cfgIn  = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      val prodIn = inputAt(UTXO(producer.contract, 20L * erg), ctx, 6, "b6" * 32)
      val tFund  = inputAt(UTXO(contractOf(lenderKey), 30L * erg), ctx, 7, "b7" * 32)

      // Genesis provenance stub for litA (stage-0 request box with R7 = [0L] -> confirmed stage-0 tx).
      val reqOut = inputAt(UTXO(scripts.fullRangeCreate, erg, Seq(Token(litAIds.poolNft, 1L)),
        Seq(bytes(Array.emptyByteArray), bytes(Array.emptyByteArray), bytes(Array.emptyByteArray), longs(0L))),
        ctx, 0, "c0" * 32)
      val reqBox = toIndexed(reqOut).copy(
        box = toIndexed(reqOut).box.copy(boxId = litAIds.poolNft.toString, ergoTree = scripts.fullRangeCreate.ergoTreeHex),
        spentTransactionId = Some("c0" * 32)
      )
      val stage0Tx = IndexedTransaction("c0" * 32, Seq(reqBox), Seq.empty, Seq(toIndexed(reqOut)),
        ctx.getHeight, 100, "ff" * 32, 0L, 0, 0L, 100)

      val t = treeWith(Seq(hub.input, litA.input, dir.input).map(in => in.id.getBytes -> in.bytes))
      (hub, litA, dir, spare, singIn, emIn, cfgIn, prodIn, tFund, stage0Tx, reqBox, t)
    }

    val digest = tree.digest
    val rootedClient = clientWithRoot(digest)
    val rootedNode = mock[configs.NodeContext]
    when(rootedNode.candidateTracker).thenReturn(None)
    when(rootedNode.getClient).thenReturn(rootedClient)
    when(rootedNode.getNodeApi).thenReturn(api)
    when(rootedNode.getNodeWallet).thenReturn(producer)
    when(rootedNode.getNetwork).thenReturn(network)

    rootedClient.execute { ctx =>
      val height   = ctx.getHeight + 1
      val parent   = LD2CandidateContext.parentId(ctx)
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)

      val hubVault  = inputAt(UTXO(hubScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(hubIds.vaultNft, 1L)), Seq(zero, zero)), ctx, 0, "b8" * 32)
      val litAVault = inputAt(UTXO(litAScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(litAIds.vaultNft, 1L)), Seq(zero, zero)), ctx, 0, "b9" * 32)

      def stubSingleton(nft: ErgoId, box: InputUTXO): Unit =
        when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(toIndexed(box))))

      stubSingleton(settlementNft, singBox)
      stubSingleton(scripts.protocol.emissionNft, emBox)
      stubSingleton(scripts.protocol.configNft, cfgBox)
      stubSingleton(hubIds.poolNft, hubPool.input)
      stubSingleton(hubIds.vaultNft, hubVault)
      stubSingleton(litAIds.vaultNft, litAVault)
      stubSingleton(dirNft, dirVenue.input)
      stubSingleton(spareNft, spareVenue.input)

      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(hubPool.input), toIndexed(litAPool.input))))
      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      when(api.indexedBoxById(litAIds.poolNft.toString)).thenReturn(Success(Some(litACreateReq)))
      when(api.indexedTransactionById("c0" * 32)).thenReturn(Success(Some(litACreateTx)))

      // Also verify litA vault & creation provenance using stage-1/2 boxes if queried:
      // Note LDDeployments.verifyV2FullRangeCreation checks stage-0 tx + poolNft mint.
      val orderedVenues = Vector(hubPool.input, litAPool.input, dirVenue.input).sortBy(_.tokens.head.id.toString)
      val proofBytes = tree.lookUp(orderedVenues.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      when(api.boxesBinaryProof(orderedVenues.map(_.id.toString)))
        .thenReturn(Success(Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(proofBytes), Hex.toHexString(digest)))))

      val status = mock[NodeInfo]
      when(status.bestFullHeaderId).thenReturn(Some(parent))
      when(api.info()).thenReturn(Success(status))

      // Empty defaults for standard order/stream/chain/surplus/fee/auction/buyLit scans.
      Seq(scripts.order, scripts.streamOrder, scripts.chainOrder).foreach { sc =>
        when(api.unspentBoxesByErgoTree(sc.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
          SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      }
      when(api.unspentBoxesByErgoTree(scripts.chainSurplus.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      when(api.unspentBoxesByErgoTree(scripts.buyLit.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      Seq(SortDirection.Asc, SortDirection.Desc).foreach { d =>
        when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), d,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
        when(api.unspentBoxesByErgoTree(scripts.feeAuction.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), d,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      }

      val walletActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case s: SelectInputs => sender() ! WalletInputs(Seq(prodBox), s.reservationId)
          case h: HoldReservationForCandidate => sender() ! ReservationHeldForCandidate(h.reservationId, accepted = true)
          case _: ReleaseInputs => ()
        }
      }))

      // Build an unconfirmed mempool 2-hop chain placement (ERG -> LIT -> tokenA) + its placement ancestor!
      val lenderKey = lender(ctx)
      val chainTerms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 20L * erg), LD2Chains.Step(Some(litId), 30L * erg), LD2Chains.Step(Some(tokenA), 15L * erg)),
        maxDropBps = 500L,
        lithosExecFeeErg = LD2Settlement.Params().minLithosFeeErg,
        lithosExecFeeLit = 0L,
        expiryHeight = height + 100,
        venues = Vector(hubIds.poolNft, litAIds.poolNft, dirNft)
      )
      val placeChainTx = lenderKey.sign(TxBuilder(ctx)
        .setInputs(traderFund)
        .setOutputs(LD2Chains.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean, chainTerms))
        .buildTx(Parameters.MinFee, lenderKey.getAddress))
      val placeNodeTx = NodeCodecs.transaction(new JsonParser().parse(placeChainTx.toJson(false)).getAsJsonObject)
      val chainObs = CompleteMempool.Observation(
        revision = 1L,
        snapshot = Some(CompleteMempool.Snapshot(
          anchor = parent, ids = Set(placeNodeTx.id), spent = Set(traderFund.id.toString),
          observedAt = System.nanoTime(), transactions = Vector(CompleteMempool.MempoolTx(placeNodeTx.id, placeNodeTx, 512))
        )),
        failure = None
      )

      // 1. Happy path: 2-hop mempool chain settles in path order in one block:
      //    [init, mempoolChainAncestor, hop0 (ERG/LIT), hop1 (LIT/A + off-pair vHub deposit + LD2_BuyLit), buyLit settle (ERG/LIT)].
      val source = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(source.prepare(parent), 10.seconds)
      val bundles = source.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 8, observation = Some(chainObs))
      bundles should have size 1
      val members = bundles.head.members
      members.map(_.kind) shouldBe Vector(
        LD2ArbSource.SettlementKind,
        CandidateTx.MempoolAncestor,
        LD2ArbSource.SettlementKind,
        LD2ArbSource.SettlementKind,
        LD2ArbSource.SettlementKind
      )
      // Hop 1 (members(3)) spends the continuation box created by Hop 0 (members(2))!
      val hop0ContId = placeChainTx.getOutputsToSpend.get(0).getId.toString
      members(2).inputIds should contain(hop0ContId)
      members(3).inputIds should contain(litAPool.input.id.toString)
      members(3).inputIds.exists(id => id != hubPool.input.id.toString && id != litAPool.input.id.toString) shouldBe true

      // 1b. Time running out ends the block's work without undoing it. The wallet stalls past the deadline
      //     while signing a chosen batch, and a later build of the same block starts again in full.
      val signedInputs = scala.collection.mutable.ArrayBuffer.empty[Set[String]]
      var stallOn      = Option.empty[(String, Deadline)]
      val stalling = new NodeWallet(producer.prover) {
        override def sign(uTx: UnsignedTransaction): SignedTransaction = {
          val ins = uTx.getInputs.asScala.map(_.getId.toString).toSet
          signedInputs += ins
          stallOn.filter(s => ins(s._1)).foreach { case (_, until) =>
            Thread.sleep(until.timeLeft.toMillis.max(0L) + 20L)
          }
          super.sign(uTx)
        }
      }
      when(rootedNode.getNodeWallet).thenReturn(stalling)
      val buyLitId = NodeCodecs.transaction(new JsonParser().parse(members(3).json).getAsJsonObject).outputs
        .find(_.ergoTree == scripts.buyLit.ergoTreeHex).get.boxId
      members(4).inputIds should contain(buyLitId)
      Seq(buyLitId -> 4, hop0ContId -> 0).foreach { case (boxId, kept) =>
        withClue(s"stalling on $boxId: ") {
          val stalled = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
          Await.result(stalled.prepare(parent), 10.seconds)
          val until = 4.seconds.fromNow
          stallOn = Some(boxId -> until)
          signedInputs.clear()
          val cut = stalled.build(parent, height, genesis, Seq.empty, until, maxTransactions = 8, observation = Some(chainObs))
          signedInputs.exists(_(boxId)) shouldBe true
          until.isOverdue() shouldBe true
          cut.flatMap(_.members).map(_.id) shouldBe members.take(kept).map(_.id)
          stallOn = None
          stalled.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8,
            observation = Some(chainObs)).flatMap(_.members).map(_.id) shouldBe members.map(_.id)
        }
      }
      when(rootedNode.getNodeWallet).thenReturn(producer)

      // 2. Non-fitting cap: maxTransactions = 2 leaves only 1 batch slot after init -> 2-hop chain MUST NOT start!
      val tooTight = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(tooTight.prepare(parent), 10.seconds)
      tooTight.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 2, observation = Some(chainObs)) shouldBe empty

      // 3. Impossible hop 1 minOut: hop 0 would succeed, hop 1 fails -> fresh chain rolls back and never starts!
      val impossibleTerms = chainTerms.copy(path = chainTerms.path.updated(2, LD2Chains.Step(Some(tokenA), 500L * erg)))
      val impossibleChainBox = inputAt(
        LD2Chains.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean, impossibleTerms),
        ctx, 5, "d1" * 32)
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(impossibleChainBox))))
      val rollbackSource = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(rollbackSource.prepare(parent), 10.seconds)
      rollbackSource.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8) shouldBe empty

      // 4. Chain missing a direct venue while one is listed (`missingDirectLimit`) is skipped!
      val noDirectTerms = chainTerms.copy(venues = Vector(hubIds.poolNft, litAIds.poolNft))
      val noDirectBox = inputAt(
        LD2Chains.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean, noDirectTerms),
        ctx, 5, "d2" * 32)
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(noDirectBox))))
      val skipSource = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(skipSource.prepare(parent), 10.seconds)
      skipSource.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8) shouldBe empty

      // 5. Confirmed LD2_ChainSurplus box is discovered and released in a standalone batch even with zero orders!
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      val surplusBox = inputAt(LD2Chains.surplusBox(scripts,
        Vector(LD2Chains.SurplusShare(hubIds.poolNft, litId.getBytes, 100000L)),
        tokenA.getBytes, 50000L, Array.fill[Byte](32)(9), height - 1), ctx, 2, "d3" * 32)
      when(api.unspentBoxesByErgoTree(scripts.chainSurplus.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(surplusBox))))
      val surpSource = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(surpSource.prepare(parent), 10.seconds)
      val surpBundles = surpSource.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8)
      surpBundles should have size 1
      surpBundles.head.members should have size 2 // [init, standalone surplus release batch]
      surpBundles.head.members(1).inputIds should contain(surplusBox.id.toString)

      // ── Second audit regressions ──
      def noChains(): Unit = when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      def surplusesAre(boxes: Seq[InputUTXO]): Unit =
        when(api.unspentBoxesByErgoTree(scripts.chainSurplus.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(boxes.map(toIndexed)))
      def built(): Vector[transactions.candidate.CandidateBundle] = {
        val fresh = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
        Await.result(fresh.prepare(parent), 10.seconds)
        fresh.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8)
      }

      // 6. A chain box made directly at hop 1 of 3 (tokenB -> ERG -> LIT -> tokenA), whose final minimum
      //    no route reaches. Hop 1 would fill with no fee and its continuation strand, so the trader
      //    could cancel a fee-free trade; a chain must finish in the block that moves it, so it never
      //    fills. Control: the same box with a reachable minimum fills both its hops.
      surplusesAre(Seq.empty)
      val tokenB = ErgoId.create("59" * 32)
      def laterHopChain(finalMin: Long, tag: String): InputUTXO = {
        val forward = 5L * erg
        val terms = LD2Chains.Terms(
          path = Vector(LD2Chains.Step(Some(tokenB), 10L * erg), LD2Chains.Step(None, 1L), LD2Chains.Step(Some(litId), 1L),
            LD2Chains.Step(Some(tokenA), finalMin)),
          maxDropBps = 10000L, lithosExecFeeErg = LD2Settlement.Params().minLithosFeeErg, lithosExecFeeLit = 0L,
          expiryHeight = height + 100, venues = Vector(hubIds.poolNft, litAIds.poolNft))
        val record = LD2Settlement.HopRecord(10000L, legacy = false, 10L * erg, forward, 0L, 0L, Vector.empty)
        val pathVal = ErgoValue.of(Colls.fromArray(terms.path.map(s => (Colls.fromArray(s.assetBytes), s.minAmount)).toArray),
          ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType))
        val r9 = ErgoValue.pairOf(pathVal, ErgoValue.pairOf(bytes(Array.fill[Byte](32)(0x66)), ErgoValue.pairOf(
          ErgoValue.of(Colls.fromArray(Array(Colls.fromArray(record.longs.toArray))), ErgoType.collType(scalaLongType)),
          ErgoValue.of(Colls.fromArray(Array(Colls.fromArray(Array.empty[sigma.Coll[Byte]]))),
            ErgoType.collType(ErgoType.collType(scalaByteType))))))
        inputAt(UTXO(scripts.chainOrder, forward + terms.fundedReserveErg(), Seq.empty, Seq(
          bytes(contractOf(lenderKey).propBytes),
          byteColls(terms.venues.map(_.getBytes)),
          longs(terms.r6Fields(forward, 1): _*),
          ErgoValue.pairOf(bytes(Array.emptyByteArray), bytes(litId.getBytes)),
          ErgoValue.of(lenderKey.getAddress.getSigmaBoolean),
          r9)), ctx, 5, tag * 32)
      }
      val reachable = laterHopChain(1L, "d4")
      LD2Chains.parse(reachable, scripts).get.hop shouldBe 1
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(reachable))))
      val finishing = built()
      withClue("control: a later-hop chain that can finish fills both hops: ") {
        finishing should have size 1
        finishing.head.members.count(_.inputIds.contains(reachable.id.toString)) shouldBe 1
      }
      val stranding = laterHopChain(1000000000000000L, "d5")
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(stranding))))
      withClue("a later-hop chain that would strand never fills: ") { built() shouldBe empty }

      // 6b. Beside scenario 3's fresh chain, which would strand at hop 1, a box made directly at the
      //     last hop of the same path, carrying the fresh chain's box ID as its origin, which can finish.
      //     A chain is tracked by the box this block first spent, so the forged finish does not count
      //     for the fresh chain: the fresh chain never starts, and the forged box still fills.
      val forgedForward = 40L * erg
      val forgedTerms = chainTerms.copy(path = chainTerms.path.updated(2, LD2Chains.Step(Some(tokenA), 1L)), maxDropBps = 10000L)
      val forgedRecord = LD2Settlement.HopRecord(10000L, legacy = false, 20L * erg, forgedForward, 0L, 0L, Vector.empty)
      val forgedPath = ErgoValue.of(Colls.fromArray(forgedTerms.path.map(s => (Colls.fromArray(s.assetBytes), s.minAmount)).toArray),
        ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType))
      val forgedR9 = ErgoValue.pairOf(forgedPath, ErgoValue.pairOf(bytes(impossibleChainBox.id.getBytes), ErgoValue.pairOf(
        ErgoValue.of(Colls.fromArray(Array(Colls.fromArray(forgedRecord.longs.toArray))), ErgoType.collType(scalaLongType)),
        ErgoValue.of(Colls.fromArray(Array(Colls.fromArray(Array.empty[sigma.Coll[Byte]]))),
          ErgoType.collType(ErgoType.collType(scalaByteType))))))
      val forgedLastHop = inputAt(UTXO(scripts.chainOrder, forgedTerms.fundedReserveErg(), Seq(Token(litId, forgedForward)), Seq(
        bytes(contractOf(lenderKey).propBytes),
        byteColls(forgedTerms.venues.map(_.getBytes)),
        longs(forgedTerms.r6Fields(forgedForward, 1): _*),
        ErgoValue.pairOf(bytes(litId.getBytes), bytes(tokenA.getBytes)),
        ErgoValue.of(lenderKey.getAddress.getSigmaBoolean),
        forgedR9)), ctx, 6, "d9" * 32)
      val forgedChain = LD2Chains.parse(forgedLastHop, scripts).get
      forgedChain.lastHop shouldBe true
      forgedChain.origin shouldBe impossibleChainBox.id.getBytes
      when(api.unspentBoxesByErgoTree(scripts.chainOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)))
        .thenReturn(Success(Seq(toIndexed(impossibleChainBox), toIndexed(forgedLastHop))))
      val copiedOrigin = built()
      withClue("a forged finish under a copied origin does not let a fresh chain strand: ") {
        copiedOrigin should have size 1
        copiedOrigin.head.members.exists(_.inputIds.contains(forgedLastHop.id.toString)) shouldBe true
        copiedOrigin.head.members.exists(_.inputIds.contains(impossibleChainBox.id.toString)) shouldBe false
      }
      noChains()

      // 7. Forty surplus boxes anyone made, older than a real one, that never become actionable: shares
      //    for an unlisted pool, and one last-hop height near Int.MaxValue, which an Int sum read as timed
      //    out. The real box still releases; no window of junk holds it back.
      val junkSurpluses = (0 until 40).map { i =>
        inputAt(LD2Chains.surplusBox(scripts, Vector(LD2Chains.SurplusShare(ErgoId.create(f"$i%04x" + "44" * 30), litId.getBytes, 0L)),
          tokenA.getBytes, 0L, Array.fill[Byte](32)(7), height - 1), ctx, 2, f"$i%04x" + "55" * 30)
      }
      val overflowJunk = inputAt(LD2Chains.surplusBox(scripts, Vector.empty, litId.getBytes, 0L,
        Array.fill[Byte](32)(8), Int.MaxValue - 100), ctx, 2, "d6" * 32)
      LD2Chains.parseSurplus(overflowJunk, scripts).get.isTimedOut(height) shouldBe false
      surplusesAre(junkSurpluses ++ Seq(overflowJunk, surplusBox))
      val behindJunk = built()
      behindJunk should have size 1
      behindJunk.head.members.exists(_.inputIds.contains(surplusBox.id.toString)) shouldBe true
      behindJunk.head.members.flatMap(_.inputIds).toSet.intersect((junkSurpluses :+ overflowJunk).map(_.id.toString).toSet) shouldBe empty
      surplusesAre(Seq.empty)

      // 8. A surplus box the scripts refuse, beside an ordinary order on its pair: the order still settles
      //    without it, and the box is set aside. The wallet stands in for the scripts here, refusing any
      //    transaction that spends the box.
      val order = inputAt(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
        LD2Orders.Terms(None, Some(litId), erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0, height + 50,
          Vector(hubIds.poolNft))), ctx, 3, "d7" * 32)
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(order))))
      surplusesAre(Seq(surplusBox))
      val refusing = org.mockito.Mockito.spy(producer)
      org.mockito.Mockito.doAnswer(new org.mockito.stubbing.Answer[SignedTransaction] {
        override def answer(call: org.mockito.invocation.InvocationOnMock): SignedTransaction = {
          val tx = call.getArgument[UnsignedTransaction](0)
          if (tx.getInputs.asScala.exists(_.getId.toString == surplusBox.id.toString))
            throw new IllegalStateException("the scripts refuse this surplus box")
          call.callRealMethod().asInstanceOf[SignedTransaction]
        }
      }).when(refusing).sign(any[UnsignedTransaction])
      when(rootedNode.getNodeWallet).thenReturn(refusing)
      val besideOrder = built()
      when(rootedNode.getNodeWallet).thenReturn(producer)
      besideOrder should have size 1
      besideOrder.head.members.exists(_.inputIds.contains(order.id.toString)) shouldBe true
      besideOrder.head.members.exists(_.inputIds.contains(surplusBox.id.toString)) shouldBe false
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))

      // 8b. Four actionable surplus boxes the scripts refuse, older than a real one, and nothing else to
      //     settle. A release takes four boxes: the first build tries them together and each alone, and
      //     passes each over, so the next build of the same source releases the real one.
      val refusedSurpluses = (0 until 4).map { i =>
        inputAt(LD2Chains.surplusBox(scripts, Vector(LD2Chains.SurplusShare(hubIds.poolNft, litId.getBytes, 100000L)),
          tokenA.getBytes, 50000L, Array.fill[Byte](32)(9), height - 1), ctx, 2, f"$i%02x" + "5a" * 31)
      }
      val refusedIds = refusedSurpluses.map(_.id.toString).toSet
      surplusesAre(refusedSurpluses :+ surplusBox)
      val refusingFour = org.mockito.Mockito.spy(producer)
      org.mockito.Mockito.doAnswer(new org.mockito.stubbing.Answer[SignedTransaction] {
        override def answer(call: org.mockito.invocation.InvocationOnMock): SignedTransaction = {
          val tx = call.getArgument[UnsignedTransaction](0)
          if (tx.getInputs.asScala.exists(in => refusedIds(in.getId.toString)))
            throw new IllegalStateException("the scripts refuse this surplus box")
          call.callRealMethod().asInstanceOf[SignedTransaction]
        }
      }).when(refusingFour).sign(any[UnsignedTransaction])
      when(rootedNode.getNodeWallet).thenReturn(refusingFour)
      val releasing = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(releasing.prepare(parent), 10.seconds)
      val firstRelease = releasing.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8)
      val nextRelease  = releasing.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8)
      when(rootedNode.getNodeWallet).thenReturn(producer)
      firstRelease shouldBe empty
      withClue("the real surplus box releases once the refused ones are passed over: ") {
        nextRelease should have size 1
        nextRelease.head.members.exists(_.inputIds.contains(surplusBox.id.toString)) shouldBe true
        nextRelease.head.members.flatMap(_.inputIds).toSet.intersect(refusedIds) shouldBe empty
      }
      surplusesAre(Seq.empty)

      // 9. Thirty pools made under the full-range guard, newer and thinner than litA, whose genesis is
      //    refuted: litA is still listed, though they come first in the newest-first scan.
      val fakePools = (0 until 30).map { i =>
        val ids = LD2Scripts.FullRangeIds(ErgoId.create(f"$i%04x" + "11" * 30), ErgoId.create(f"$i%04x" + "22" * 30),
          ErgoId.create(f"$i%04x" + "33" * 30), Some(litId), tokenA)
        val pool = makeFullRange(ctx, scripts, ids, 1000L, 1000L, f"${0xe0 + i}%02x")
        val notACreation = toIndexed(pool.input).copy(box = toIndexed(pool.input).box.copy(boxId = ids.poolNft.toString,
          ergoTree = scripts.order.ergoTreeHex))
        when(api.indexedBoxById(ids.poolNft.toString)).thenReturn(Success(Some(notACreation)))
        pool
      }
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true)))
        .thenReturn(Success((fakePools.map(_.input) ++ Seq(hubPool.input, litAPool.input)).map(toIndexed)))
      val listing = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(listing.prepare(parent), 10.seconds)
      listing.settledPoolIds(parent) should contain(litAIds.poolNft.toString)
      listing.settledPoolIds(parent).intersect(fakePools.map(_.id.toString).toSet) shouldBe empty

      // 9b. Thirty refuted pools deeper in LIT than litA, so they rank ahead of it. One prepare spends
      //     its 24 checks on them and cannot reach litA. Their verdicts are then known and cost no check,
      //     so the next prepare of the same source lists litA.
      val deepFakes = (0 until 30).map { i =>
        val ids = LD2Scripts.FullRangeIds(ErgoId.create(f"$i%04x" + "77" * 30), ErgoId.create(f"$i%04x" + "78" * 30),
          ErgoId.create(f"$i%04x" + "79" * 30), Some(litId), tokenA)
        val pool = makeFullRange(ctx, scripts, ids, 5000L * erg, 1000L, f"${0x10 + i}%02x")
        val notACreation = toIndexed(pool.input).copy(box = toIndexed(pool.input).box.copy(boxId = ids.poolNft.toString,
          ergoTree = scripts.order.ergoTreeHex))
        when(api.indexedBoxById(ids.poolNft.toString)).thenReturn(Success(Some(notACreation)))
        pool
      }
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true)))
        .thenReturn(Success((deepFakes.map(_.input) ++ Seq(hubPool.input, litAPool.input)).map(toIndexed)))
      val relisting = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(relisting.prepare(parent), 10.seconds)
      withClue("the first prepare's checks all go to deeper refuted pools: ") {
        relisting.settledPoolIds(parent) should not contain litAIds.poolNft.toString
      }
      // A new parent prepares again; the fixture has one parent, so the snapshot is dropped instead.
      val prepared = classOf[LD2ArbSource].getDeclaredFields.find(_.getName.endsWith("preparedSnapshot")).get
      prepared.setAccessible(true)
      prepared.set(relisting, None)
      Await.result(relisting.prepare(parent), 10.seconds)
      withClue("known refuted verdicts cost no check: ") {
        relisting.settledPoolIds(parent) should contain(litAIds.poolNft.toString)
        relisting.settledPoolIds(parent).intersect(deepFakes.map(_.id.toString).toSet) shouldBe empty
      }
    }
  }

  "LD2OrderDiscovery" should "take a real mempool order behind one transaction of 64 junk order outputs" in {
    val (node, _, _) = FakeNodeContext()
    val settlementNft = ErgoId.create("71" * 32)
    val settings = Configuration.from(Map("batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString))
    val scripts = LD2ArbSource.configuredScripts(settings, node.getNetwork).get
    node.getClient.execute { ctx =>
      val key   = lender(ctx)
      val litId = LDHelpers.getTokenY(node.getNetwork)
      val junkFund = inputAt(UTXO(contractOf(key), 100L * erg), ctx, 0, "e1" * 32)
      val realFund = inputAt(UTXO(contractOf(key), 10L * erg), ctx, 1, "e2" * 32)
      // One transaction of 64 outputs under the order script, none of which parses as an order.
      val junkTx = key.sign(TxBuilder(ctx).setInputs(junkFund)
        .setOutputs(Seq.fill(64)(UTXO(scripts.order, Parameters.MinFee)): _*).buildTx(Parameters.MinFee, key.getAddress))
      val realTx = key.sign(TxBuilder(ctx).setInputs(realFund)
        .setOutputs(LD2Orders.fund(scripts, contractOf(key), key.getAddress.getSigmaBoolean,
          LD2Orders.Terms(None, Some(litId), erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0,
            ctx.getHeight + 50, Vector(ErgoId.create("41" * 32)))))
        .buildTx(Parameters.MinFee, key.getAddress))
      def nodeTx(signed: SignedTransaction) = NodeCodecs.transaction(new JsonParser().parse(signed.toJson(false)).getAsJsonObject)
      val (junkNode, realNode) = (nodeTx(junkTx), nodeTx(realTx))
      val snapshot = CompleteMempool.Snapshot(
        anchor = "00" * 32, ids = Set(junkNode.id, realNode.id), spent = Set(junkFund.id.toString, realFund.id.toString),
        observedAt = System.nanoTime(),
        transactions = Vector(CompleteMempool.MempoolTx(junkNode.id, junkNode, 90000), CompleteMempool.MempoolTx(realNode.id, realNode, 512)))
      val realOrderId = realTx.getOutputsToSpend.get(0).getId.toString
      val taken = LD2OrderDiscovery.pending(snapshot, Set(scripts.order.ergoTreeHex), 10.seconds.fromNow) { box =>
        scala.util.Try(box.toInputUTXO(ctx)).flatMap(LD2Orders.parse(_, scripts)).toOption
      }
      taken.map(_.order.input.id.toString) shouldBe Vector(realOrderId)
    }
  }

  "Route fees" should "round once in raw output units even for fractional tiers and large values" in {
    val fees = LD2ChainPlanner.RouteFees(BigDecimal("1.25"), 1L, BigDecimal(5))
    fees.costOut(2L, 2) shouldBe BigInt(1)
    fees.costOut(3L, 2) shouldBe BigInt(2)
    LD2ChainPlanner.RouteFees(Long.MaxValue, Long.MaxValue, 1).costOut(4L, 2) shouldBe BigInt(Long.MaxValue) * 6
  }

  "LD2FeeCollection" should "read past a page of fee boxes holding a token, and of auctions on other schedules, to the real ones" in {
    val (fake, api, _) = FakeNodeContext()
    val settings = Configuration.from(Map("batching.arb.lithosdexV2.settlementNft" -> ("71" * 32)))
    val scripts = LD2ArbSource.configuredScripts(settings, fake.getNetwork).get
    fake.getClient.execute { ctx =>
      val junkToken = ErgoId.create("5b" * 32)
      // Each end of the index starts with a full page of boxes that never leave, then the real one.
      def pages(tree: String, junk: Seq[InputUTXO], real: InputUTXO): Unit =
        Seq(SortDirection.Asc, SortDirection.Desc).foreach { d =>
          when(api.unspentBoxesByErgoTree(tree, Paging(0, utils.PagedScan.PageSize), d,
            MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(junk.map(toIndexed)))
          when(api.unspentBoxesByErgoTree(tree, Paging(utils.PagedScan.PageSize, utils.PagedScan.PageSize), d,
            MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(real))))
        }

      // A fee box holding a token can never be spent.
      val stuckFees = (0 until utils.PagedScan.PageSize).map { i =>
        inputAt(LD2RollupFees.output(scripts.rollupFeeBox, erg).copy(tokens = Seq(Token(junkToken, 1L))), ctx, 0,
          f"$i%04x" + "5c" * 30)
      }
      val feeBox = inputAt(LD2RollupFees.output(scripts.rollupFeeBox, erg), ctx, 0, "5d" * 32)
      pages(scripts.rollupFeeBox.ergoTreeHex, stuckFees, feeBox)
      LD2FeeCollection.confirmedFeeBoxes(api, ctx, scripts).map(_.id.toString) shouldBe Vector(feeBox.id.toString)

      // An auction on a schedule no settlement makes may never reach a price anyone pays.
      val slowest = Seq(erg, 0L, LD2FeeAuctions.MaxHalvingBlocks, 25L)
      val offSchedule = (0 until utils.PagedScan.PageSize).map { i =>
        inputAt(LD2FeeAuctions.output(scripts, Token(junkToken, 1L), slowest, erg), ctx, 0, f"$i%04x" + "5e" * 30)
      }
      val auction = inputAt(LD2FeeAuctions.output(scripts, Token(junkToken, 1L),
        Seq(erg, 0L, LD2Settlement.FastHalvingBlocks, LD2Settlement.FastMaxHalvings), erg), ctx, 0, "5f" * 32)
      pages(scripts.feeAuction.ergoTreeHex, offSchedule, auction)
      LD2FeeCollection.confirmedAuctions(api, ctx, scripts).map(_.id.toString) shouldBe Vector(auction.id.toString)

      val both = LD2FeeCollection.scanAuctions(api, ctx, scripts)
      both.reads.map(_.direction) shouldBe Vector(SortDirection.Asc, SortDirection.Desc)
      both.reads.forall(m => m.complete && m.kept == 1 && m.pages == 2 && m.elapsedNanos >= 0L) shouldBe true
      val size = utils.PagedScan.PageSize
      val opts = MempoolOptions(excludeMempoolSpent = true)
      val tree = scripts.rollupFeeBox.ergoTreeHex
      val first = toIndexed(feeBox) +: stuckFees.tail.map(toIndexed)
      when(api.unspentBoxesByErgoTree(tree, Paging(0, size), SortDirection.Asc, opts)).thenReturn(Success(first))
      when(api.unspentBoxesByErgoTree(tree, Paging(size, size), SortDirection.Asc, opts))
        .thenReturn(scala.util.Failure(new java.io.IOException("page unavailable")))
      when(api.unspentBoxesByErgoTree(tree, Paging(0, size), SortDirection.Desc, opts)).thenReturn(Success(Seq.empty))
      val partial = LD2FeeCollection.scanFeeBoxes(api, ctx, scripts)
      partial.items.map(_.id) shouldBe Vector(feeBox.id)
      partial.reads.map(_.pages) shouldBe Vector(2, 1)
      partial.reads.map(_.failed) shouldBe Vector(true, false)
      partial.reads.map(_.complete) shouldBe Vector(false, true)
      partial.reads.exists(_.capped) shouldBe false

      val auctionTree = scripts.feeAuction.ergoTreeHex
      val maxRows = transactions.batching.Batcher.MaxScannedPerTemplate
      val page = offSchedule.map(toIndexed)
      (0 until maxRows by size).foreach { offset =>
        when(api.unspentBoxesByErgoTree(auctionTree, Paging(offset, size), SortDirection.Desc, opts))
          .thenReturn(Success(page))
      }
      val capped = LD2FeeCollection.scanAuctions(api, ctx, scripts)
      capped.items.map(_.id) shouldBe Vector(auction.id)
      capped.reads.map(_.capped) shouldBe Vector(false, true)
      capped.reads.last.failed shouldBe false
      capped.reads.last.pages shouldBe maxRows / size
    }
  }

  // ── 3. LD2Execution API tests (placeChain + finishOrder for chains) ────────────────────────────

  "LD2Execution" should "plan and fund chain-only and direct/chain split orders and cancel or expire chains" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val network       = node.getNetwork
    val settlementNft = ErgoId.create("7a" * 32)
    val litId         = LFSMHelpers.getLitId(network)
    val tokenA        = ErgoId.create("57" * 32)
    val hubIds        = LD2Scripts.FullRangeIds(ErgoId.create("64" * 32), ErgoId.create("65" * 32), ErgoId.create("66" * 32), None, litId)
    val litAIds       = LD2Scripts.FullRangeIds(ErgoId.create("67" * 32), ErgoId.create("68" * 32), ErgoId.create("69" * 32), Some(litId), tokenA)
    val dirNft        = ErgoId.create("81" * 32)
    val spareNft      = ErgoId.create("88" * 32)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "lithosdex-v2.settlement.legacyVenues" -> Seq(s"$dirNft:2", s"$spareNft:2"),
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, network).get

    val (hubPool, litAPool, dirVenue, spareVenue, singBox, fundBox) = node.getClient.execute { ctx =>
      val legN2t = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      val legT2t = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 3) }", Seq.empty[Mutator])
      val vTypes = scripts.poolTypes ++ Vector(legN2t.hashedPropBytes, legT2t.hashedPropBytes)
      val h = makeFullRange(ctx, scripts, hubIds, 2000L * erg, 4000L * erg, "f1")
      val a = makeFullRange(ctx, scripts, litAIds, 4000L * erg, 2000L * erg, "f2")
      val d = makeLegacyN2t(ctx, legN2t, tokenA, 50L * erg, 50L * erg, dirNft, feeInt = 997, txTag = "f3")
      val spare = makeLegacyN2t(ctx, legN2t, tokenA, 500L * erg, 500L * erg, spareNft, feeInt = 997, txTag = "f9")
      val s = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(vTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0))
      )), ctx, 0, "f4" * 32)
      val f = inputAt(UTXO(wallet.contract, 200L * erg, Seq(Token(litId, 500L * erg))), ctx, 0, "f5" * 32)
      (h, a, d, spare, s, f)
    }

    val index = mock[LDPoolIndex]
    val liveSingleton = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds]))
      .thenReturn(Success(Some(hubPool)))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenReturn(Success(Vector(litAPool) -> false))
    when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(api.unspentBoxesByTokenId(dirNft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
      .thenReturn(Success(Seq(toIndexed(dirVenue.input))))
    when(api.unspentBoxesByTokenId(spareNft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
      .thenReturn(Success(Seq(toIndexed(spareVenue.input))))

    val sentTxs = scala.collection.mutable.ArrayBuffer.empty[String]
    var secondFailure = Option.empty[Throwable]
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(123413).copy(bestFullHeaderId = Some("00" * 32))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      val body = inv.getArgument[String](0)
      val id = NodeCodecs.transaction(new JsonParser().parse(body).getAsJsonObject).id
      sentTxs += body
      if (sentTxs.size == 2 && secondFailure.nonEmpty) scala.util.Failure(secondFailure.get)
      else Success(id)
    }

    val engineProbe = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case s: SelectInputs => sender() ! WalletInputs(Seq(fundBox), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case CompleteMempool.Refresh | CompleteMempool.Latest =>
          sender() ! CompleteMempool.Observation(
            revision = 1L,
            snapshot = Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())),
            failure = None
          )
        case _ => ()
      }
    }))

    val exec = new LD2Execution(node, index, config, system, engineProbe)

    // 1. /check returns a split plan for 100 ERG -> tokenA without sending anything.
    val splitReq = Json.obj("tokenIn" -> "ERG", "tokenOut" -> tokenA.toString, "amountIn" -> (100L * erg).toString,
      "minOutput" -> (50L * erg).toString)
    val splitQuote = exec.placeChain(splitReq, send = false)
    (splitQuote \ "mode").as[String] shouldBe "split"
    (splitQuote \ "direct" \ "amountIn").as[String].toLong should be > 0L
    (splitQuote \ "chain" \ "amountIn").as[String].toLong should be > 0L
    sentTxs shouldBe empty

    // The order names the pair's canonical ErgoDEX pool alone, as the batcher lists it, though the second is deeper.
    val named = (splitQuote \ "chain" \ "venues").as[Seq[String]] ++ (splitQuote \ "direct" \ "venues").as[Seq[String]]
    named should contain(dirNft.toString)
    named should not contain spareNft.toString

    // The quote sets the plan beside what the trader gets without it.
    def raw(json: JsObject, field: String): BigInt = BigInt((json \ field).as[String])
    (splitQuote \ "chain" \ "v2ShareBps").as[Long] shouldBe 10000L
    (splitQuote \ "chain" \ "effectiveTargetBps").as[BigDecimal] shouldBe BigDecimal(40)
    BigInt((splitQuote \ "chain" \ "routingCost").as[String]) should be > BigInt(0)
    (splitQuote \ "feeTiers").as[Long] shouldBe 2L
    raw(splitQuote, "lithosNetOut") shouldBe raw(splitQuote, "totalExpectedOut") - raw(splitQuote, "tierValueOut") * 2
    (splitQuote \ "placementCount").as[Int] shouldBe 2
    raw(splitQuote, "placementFeeNanoErg") shouldBe BigInt(Parameters.MinFee) * 2
    raw(splitQuote, "walletNetOut") shouldBe raw(splitQuote, "lithosNetOut") - 2L * Parameters.MinFee
    raw(splitQuote, "bestDirectOut") shouldBe dirVenue.entry.quoteNow(BigInt(100L * erg), sellsX = true)
    raw(splitQuote, "manualTwoSwapOut") should be > BigInt(0)
    (splitQuote \ "manualTwoSwapVia").as[String] shouldBe litId.toString
    raw(splitQuote, "lithosNetOut") should be > raw(splitQuote, "manualTwoSwapOut")
    (splitQuote \ "warnings").as[Seq[String]] shouldBe empty

    // A 1 ERG chain is warned about: one 0.022 ERG tier is about 2.2% of it, more than two swaps lose to fees.
    val smallQuote = exec.placeChain(splitReq ++ Json.obj("amountIn" -> erg.toString, "minOutput" -> "1", "splitDirect" -> false), send = false)
    (smallQuote \ "feeDragBps").as[Long] should (be >= 200L and be <= 240L)
    raw(smallQuote, "lithosNetOut") should be < raw(smallQuote, "manualTwoSwapOut")
    (smallQuote \ "warnings").as[Seq[String]] should have size 2

    def reverseQuote(amount: Long) = exec.placeChain(Json.obj("tokenIn" -> tokenA.toString, "tokenOut" -> "ERG",
      "amountIn" -> amount.toString, "minOutput" -> "1"), send = false)
    val close = reverseQuote(17L * erg)
    (close \ "mode").as[String] shouldBe "chain-only"
    (close \ "placementCount").as[Int] shouldBe 1
    raw(close, "placementFeeNanoErg") shouldBe BigInt(Parameters.MinFee)
    raw(close, "walletNetOut") shouldBe BigInt(16478667884L)
    raw(close, "minOutput") shouldBe BigInt(1)
    val clear = reverseQuote(20L * erg)
    (clear \ "mode").as[String] shouldBe "split"
    raw(clear, "walletNetOut") - (raw(clear, "chainOnlyOut") - raw(clear, "tierValueOut") - Parameters.MinFee) shouldBe BigInt(5288554L)
    sentTxs shouldBe empty

    // The live rates are served beside the other settlement parameters.
    val served = (exec.status() \ "params").as[JsObject]
    (served \ "chainLegacyTargetBps").as[Long] shouldBe 10L
    (served \ "chainAllV2TargetBps").as[Long] shouldBe 40L

    // 2. /chains with splitDirect = true signs and broadcasts TWO separate transactions (chain box + direct order box).
    val splitPlaced = exec.placeChain(splitReq, send = true)
    (splitPlaced \ "outcome").as[String] shouldBe "accepted"
    (splitPlaced \ "chainBoxId").as[String] should have length 64
    (splitPlaced \ "directOrder" \ "outcome").as[String] shouldBe "accepted"
    (splitPlaced \ "directOrder" \ "orderBoxId").as[String] should have length 64
    sentTxs should have size 2

    // A split can have an accepted chain even when its direct transaction is refused or uncertain.
    Seq("rejected" -> _root_.node.NodeError.Rejected("direct refused"),
        "uncertain" -> new java.io.IOException("response lost")).foreach { case (outcome, failure) =>
      sentTxs.clear()
      secondFailure = Some(failure)
      val partial = exec.placeChain(splitReq, send = true)
      (partial \ "chainOutcome").as[String] shouldBe "accepted"
      (partial \ "outcome").as[String] shouldBe outcome
      (partial \ "directOrder" \ "outcome").as[String] shouldBe outcome
      sentTxs should have size 2
      val chainTx = NodeCodecs.transaction(new JsonParser().parse(sentTxs.head).getAsJsonObject)
      (partial \ "txId").as[String] shouldBe chainTx.id
      Vector(scripts.order, scripts.streamOrder, scripts.chainOrder).foreach { guard =>
        val rows = if (guard == scripts.chainOrder) Seq(IndexedBox(chainTx.outputs.head, "", 0, 0L)) else Seq.empty
        when(api.unspentBoxesByErgoTree(guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
          SortDirection.Desc, MempoolOptions.WithMempool)).thenReturn(Success(rows))
      }
      val open = (exec.listOrders("open", 10) \ "orders").as[Vector[JsObject]]
      open should have size 1
      raw(open.head, "expectedOut") shouldBe raw((partial \ "chain").as[JsObject], "expectedFinalNet")
      (open.head \ "companionOrderId").asOpt[String] shouldBe
        (if (outcome == "rejected") None else (partial \ "directOrder" \ "orderBoxId").asOpt[String])
    }
    secondFailure = None

    // 3. /chains with splitDirect = false signs and broadcasts ONE chain-only transaction.
    sentTxs.clear()
    val chainOnlyReq = Json.obj("tokenIn" -> "ERG", "tokenOut" -> tokenA.toString, "amountIn" -> (20L * erg).toString,
      "minOutput" -> (15L * erg).toString, "splitDirect" -> false)
    val chainPlaced = exec.placeChain(chainOnlyReq, send = true)
    (chainPlaced \ "mode").as[String] shouldBe "chain-only"
    (chainPlaced \ "outcome").as[String] shouldBe "accepted"
    (chainPlaced \ "chainBoxId").as[String] should have length 64
    sentTxs should have size 1

    // 4. Reject quote below minOutput with 422 (LithosUnprocessable).
    assertThrows[LithosUnprocessable] {
      exec.placeChain(chainOnlyReq + ("minOutput" -> JsString((500L * erg).toString)), send = true)
    }

    // 5. finishOrder on an LD2_ChainOrder: cancel works, expire works past expiry, fallback throws 400.
    val placedNodeTx = NodeCodecs.transaction(new JsonParser().parse(sentTxs.head).getAsJsonObject)
    val liveChainNodeBox = placedNodeTx.outputs.head
    when(api.unconfirmedInputByBoxId(liveChainNodeBox.boxId)).thenReturn(Success(None))
    when(api.indexedBoxById(liveChainNodeBox.boxId)).thenReturn(Success(Some(IndexedBox(liveChainNodeBox, "", 100, 0L))))

    assertThrows[LithosBadRequest] {
      exec.finishOrder(liveChainNodeBox.boxId, "fallback")
    }
    sentTxs.clear()
    val cancelled = exec.finishOrder(liveChainNodeBox.boxId, "cancel")
    (cancelled \ "outcome").as[String] shouldBe "accepted"
    (cancelled \ "payoutBoxId").as[String] should have length 64
    sentTxs should have size 1

    // Expired chain box -> expire succeeds!
    val expiredBox = node.getClient.execute { ctx =>
      val terms = LD2Chains.Terms(
        path = Vector(LD2Chains.Step(None, 5L * erg), LD2Chains.Step(Some(litId), 1L), LD2Chains.Step(Some(tokenA), 1L)),
        maxDropBps = 200L, lithosExecFeeErg = LD2Settlement.Params().minLithosFeeErg, lithosExecFeeLit = 0L,
        expiryHeight = ctx.getHeight, venues = Vector(hubIds.poolNft, litAIds.poolNft)
      )
      inputAt(LD2Chains.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get, terms), ctx, 0, "f6" * 32)
    }
    when(api.unconfirmedInputByBoxId(expiredBox.id.toString)).thenReturn(Success(None))
    when(api.indexedBoxById(expiredBox.id.toString)).thenReturn(Success(Some(toIndexed(expiredBox))))
    sentTxs.clear()
    val expired = exec.finishOrder(expiredBox.id.toString, "expire")
    (expired \ "outcome").as[String] shouldBe "accepted"
    (expired \ "payoutBoxId").as[String] should have length 64
    sentTxs should have size 1
  }

  /** A route settled at `net` with `tiers` fee tiers charged, and nothing held back. */
  private def settledAt(net: Long, tiers: Long): LD2Settlement.RouteSettlement = {
    val z = BigInt(0)
    LD2Settlement.RouteSettlement(rates = Vector.empty, vHeld = z, vRollAdv = z, vLpAdv = z, totalWeight = z, routedSum = z,
      grossFinal = z, v2ShareBps = z, routingFee = z, lpShareAll = z, rollShare = z, rollTop = z, heldSplits = Vector.empty,
      earlierDues = Vector.empty, finalDues = Vector.empty, heldGaps = z, rollOwed = z, finalNet = BigInt(net),
      legacyHops = 0L, tiers = tiers)
  }

  "A finishing payout" should "count what an order or chain bought, not its own ERG and LIT coming back" in {
    val (node, _, wallet) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a6" * 32)))
    val lit     = scripts.protocol.litId
    val tokenA  = ErgoId.create("57" * 32)
    val venue   = ErgoId.create("64" * 32)
    val cancel  = wallet.contract.sigmaBoolean.get
    val net     = 7L * erg
    def held(box: UTXO, asset: Option[ErgoId]): Long =
      asset.fold(box.value)(id => box.tokens.filter(_.id == id).map(_.amount).sum)

    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      for {
        sold       <- Seq(None, Some(lit), Some(tokenA))
        bought     <- Seq(None, Some(lit), Some(tokenA)) if bought != sold
        litFee     <- Seq(0L, 5L * erg)
        publicFill <- Seq(false, true)
      } {
        val terms = LD2Orders.Terms(sold, bought, 2L * erg, 1L, 500L, 12000000L, 3000000L, height, height + 50, Vector(venue), litFee)
        val order = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, wallet.contract, cancel, terms), ctx, 0, "d1" * 32), scripts).get
        withClue(s"$sold -> $bought, LIT fee $litFee, public $publicFill: ") {
          held(order.payoutBox(net, publicFill), bought) - order.ownFundsInPayout(publicFill) shouldBe net
        }
      }

      for {
        path         <- Seq(Vector(Some(tokenA), Some(lit), None), Vector(Some(tokenA), None, Some(lit)), Vector(None, Some(lit), Some(tokenA)))
        litFee       <- Seq(0L, 5L * erg)
        firstLegacy  <- Seq(false, true)
        lastLegacy   <- Seq(false, true)
        surplusMade  <- Seq(false, true)
      } {
        val terms = LD2Chains.Terms(path.zipWithIndex.map { case (a, i) => LD2Chains.Step(a, if (i == 0) 20L * erg else 1L) },
          500L, 22000000L, litFee, height + 50, Vector(venue))
        val start = LD2Chains.parse(inputAt(LD2Chains.fund(scripts, wallet.contract, cancel, terms), ctx, 0, "d2" * 32), scripts).get
        val record = LD2Settlement.HopRecord(10000L, firstLegacy, 20L * erg, 10L * erg, 0L, 0L, Vector.empty)
        val chain = LD2Chains.parse(inputAt(start.continuation(10L * erg, 0L, record, height), ctx, 0, "d3" * 32), scripts).get
        val tiers = if (firstLegacy && lastLegacy) 2L else 1L
        withClue(s"$path, LIT fee $litFee, legacy $firstLegacy $lastLegacy, surplus $surplusMade: ") {
          held(chain.finalPayout(settledAt(net, tiers), surplusMade), path.last) -
            chain.ownFundsInPayout(lastLegacy, surplusMade) shouldBe net
        }
      }
    }
  }

  "The order listing" should "report an order's output alone, and a stream's output for exactly the chunks its box shows filled" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val network       = node.getNetwork
    val settlementNft = ErgoId.create("7a" * 32)
    val litId         = LFSMHelpers.getLitId(network)
    val hubIds        = LD2Scripts.FullRangeIds(ErgoId.create("64" * 32), ErgoId.create("65" * 32), ErgoId.create("66" * 32), None, litId)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, network).get
    val (hub, singleton, fundBox) = node.getClient.execute { ctx =>
      val s = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0))
      )), ctx, 0, "f4" * 32)
      (makeFullRange(ctx, scripts, hubIds, 2000L * erg, 4000L * erg, "f1"), LD2SettlementBuilder.Singleton.parse(s, scripts).get,
        inputAt(UTXO(wallet.contract, 200L * erg, Seq(Token(litId, 500L * erg))), ctx, 0, "f5" * 32))
    }
    val index = mock[LDPoolIndex]
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(singleton)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(Some(hub)))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    var sent = Option.empty[NodeTransaction]
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(123413).copy(bestFullHeaderId = Some("00" * 32))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      sent = Some(NodeCodecs.transaction(new JsonParser().parse(inv.getArgument[String](0)).getAsJsonObject))
      Success(sent.get.id)
    }
    val engine = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case s: SelectInputs => sender() ! WalletInputs(Seq(fundBox), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case CompleteMempool.Refresh | CompleteMempool.Latest => sender() ! CompleteMempool.Observation(1L,
          Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())), None)
        case _ => ()
      }
    }))
    val exec = new LD2Execution(node, index, config, system, engine)
    val live = scala.collection.mutable.HashMap.empty[String, Seq[IndexedBox]].withDefaultValue(Seq.empty)
    when(api.unspentBoxesByErgoTree(any[String], any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer(inv => Success(live(inv.getArgument[String](0))))
    when(api.indexedBoxById(any[String])).thenReturn(Success(None))

    /** Has transaction `txId` spend `box` as the settlement's fill into `outputs`. */
    def fill(box: NodeBox, txId: String, outputs: Seq[NodeBox]): Unit = {
      val vars = Map("0" -> ErgoValue.of(LD2Orders.ModeSettle).toHex, "1" -> ErgoValue.of(0).toHex)
      when(api.indexedBoxById(box.boxId)).thenReturn(Success(Some(IndexedBox(box, "", 100, 0L, Some(txId), Some(101),
        Some(NodeSpendingProof("", vars))))))
      when(api.indexedTransactionById(txId)).thenReturn(Success(Some(IndexedTransaction(txId, Seq.empty, Seq.empty,
        outputs.map(IndexedBox(_, "", 101, 0L)), 101, 1, "", 0L, 0, 0L, 0))))
    }
    def listed(kind: String): JsObject =
      (exec.listOrders("all", 10) \ "orders").as[Vector[JsObject]].find(o => (o \ "orderKind").as[String] == kind).get
    def raw(json: JsObject, field: String): Long = (json \ field).as[String].toLong

    // Selling LIT for ERG, the payout box holds the output and the 0.001 ERG the order was funded with.
    val expiry = node.getClient.execute(_.getHeight) + 200
    (exec.placeOrder(Json.obj("tokenIn" -> litId.toString, "tokenOut" -> "ERG", "amountIn" -> (4L * erg).toString,
      "minOutput" -> erg.toString, "protected" -> true, "expiryHeight" -> expiry)) \ "outcome").as[String] shouldBe "accepted"
    val orderBox = sent.get.outputs.head
    val payout = node.getClient.execute { ctx =>
      toIndexed(inputAt(LD2Orders.parse(orderBox.toInputUTXO(ctx), scripts).get.payoutBox(2L * erg), ctx, 0, "e1" * 32)).box
    }
    payout.value shouldBe 2L * erg + Parameters.MinFee
    fill(orderBox, "e1" * 32, Seq(payout))
    val order = listed("order")
    (order \ "status").as[String] shouldBe "filled"
    raw(order, "filledAmountOut") shouldBe 2L * erg

    (exec.placeStream(Json.obj("tokenIn" -> litId.toString, "tokenOut" -> "ERG", "amountIn" -> (24L * erg).toString,
      "minOutput" -> (12L * erg).toString, "chunks" -> 12), send = true) \ "outcome").as[String] shouldBe "accepted"
    var streamBox = sent.get.outputs.head
    def fillChunks(from: Int, count: Int): Unit = (from until from + count).foreach { i =>
      val txId = f"$i%02d" * 32
      val (paid, successor) = node.getClient.execute { ctx =>
        val stream = LD2Streams.parse(streamBox.toInputUTXO(ctx), scripts).get
        (toIndexed(inputAt(stream.settledPayout(erg + 5L), ctx, 0, txId)).box,
          toIndexed(inputAt(stream.carryOutputs(ctx.getHeight).head, ctx, 1, txId)))
      }
      fill(streamBox, txId, Seq(paid, successor.box))
      live(scripts.streamOrder.ergoTreeHex) = Seq(successor)
      streamBox = successor.box
    }

    // One listing reads both the filled chunk's output and the box that shows the chunk gone.
    fillChunks(from = 1, count = 1)
    val stream = listed("stream")
    (stream \ "chunksLeft").as[Int] shouldBe 11
    raw(stream, "filledAmountOut") shouldBe erg + 5L

    // Nine more fills are one past what a listing follows: the output is left out until the next one catches up.
    fillChunks(from = 2, count = 9)
    val behind = listed("stream")
    (behind \ "chunksLeft").as[Int] shouldBe 2
    (behind \ "filledAmountOut").toOption shouldBe None
    raw(listed("stream"), "filledAmountOut") shouldBe 10L * (erg + 5L)

    // A restarted client has no record of the placement, so it gives no output rather than zero.
    val restarted = new LD2Execution(node, index, config, system, engine)
    val unknown   = (restarted.listOrders("all", 10) \ "orders").as[Vector[JsObject]].head
    (unknown \ "chunksLeft").as[Int] shouldBe 2
    (unknown \ "filledAmountOut").toOption shouldBe None
  }

  private def clientWithRoot(digest: Array[Byte]): ErgoClient = {
    def read(name: String): String = {
      val s = Source.fromResource("mockwebserver/node_responses/" + name)
      try s.mkString finally s.close()
    }
    val headers  = new JsonParser().parse(read("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = read("response_NodeInfo_v6.json")
    val height   = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val tip      = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    tip.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava, Seq.empty[String].asJava, true)
  }

  private def toIndexed(box: InputUTXO): IndexedBox = {
    val input = box.input
    IndexedBox(NodeBox(box.id.toString, input.getTransactionId, box.value, input.getTransactionIndex,
      input.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex))), "", input.getCreationHeight, 0L)
  }

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
