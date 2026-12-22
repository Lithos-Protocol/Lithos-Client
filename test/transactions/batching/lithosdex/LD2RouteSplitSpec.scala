package transactions.batching.lithosdex

import contracts.specs.emission.EmissionSpecBase
import lithosdex.LDHelpers
import lithosdex.v2._
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigma.Colls
import support.FakeNodeContext
import work.lithos.mutations.{Contract, Mutator, Token, UTXO}

import java.math.BigInteger

/** Trades that split between a direct order and a route through LIT, beside a LIT/token pool of any depth. */
class LD2RouteSplitSpec extends AnyFlatSpec with EmissionSpecBase with Matchers {
  private val erg  = Parameters.OneErg
  private val zero = ErgoValue.of(BigInteger.ZERO)

  private def longs(values: Long*): ErgoValue[_] = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def byteColls(values: Seq[Array[Byte]]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))

  "The chain planner" should "place a split no even step beats, in bounded work at every pool depth" in {
    val (node, _, _) = FakeNodeContext(numAddresses = 1)
    node.getClient.execute { ctx =>
      val network = ctx.getNetworkType
      val lit     = LDHelpers.getTokenY(network)
      val rsv     = ErgoId.create("57" * 32)
      val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, ErgoId.create("71" * 32)))
      val script  = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[Mutator])
      val rent    = 10000000L
      def id(b: String) = ErgoId.create(b * 32)
      def range(tag: String, x: Option[ErgoId], y: ErgoId, rx: Long, ry: Long) = {
        val ids = LD2Scripts.FullRangeIds(id("4" + tag), id("5" + tag), id("6" + tag), x, y)
        val toks = Seq(Token(ids.poolNft, 1L)) ++ x.map(Token(_, rx)) ++ Seq(Token(y, ry), Token(ids.provisionToken, 100L))
        LD2SettlementBuilder.V2Venue(LD2Swaps.fullRange(inputAt(UTXO(scripts.fullRange.guard, if (x.isEmpty) rx + rent else rent, toks,
          Seq(longs(9900L, 9955L, 20L, 15L), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
            byteColls(Seq(x.fold(Array.emptyByteArray)(_.getBytes), y.getBytes, ids.vaultNft.getBytes, ids.provisionToken.getBytes,
              scripts.fullRangePool(ids).provisionGuard.hashedPropBytes)),
            ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY))), ctx, 0, ("c" + tag) * 32), scripts).get)
      }
      def cl(tag: String, x: Long, y: Long) =
        LD2SettlementBuilder.V2Venue(LD2Swaps.parse(inputAt(UTXO(scripts.cl.guard, x + rent,
          Seq(Token(id("7" + tag), 2L), Token(lit, y)), Seq(longs(9700L, 9970L, 15L, LDHelpers.MIN_RENT, 0L),
            ErgoValue.pairOf(ErgoValue.of(BigInt(x * 4).bigInteger), ErgoValue.of(BigInt(y * 4).bigInteger)), longs(0L, 0L, rent),
            byteColls(Seq(Array.emptyByteArray, lit.getBytes)))), ctx, 0, ("d" + tag) * 32), scripts).get)
      val price = 211L // raw LIT per nanoERG
      val v1 = LD2SettlementBuilder.V1HubVenue.parse(inputAt(UTXO(script, 2677L * erg,
        Seq(Token(id("83"), 1L), Token(lit, 2677L * erg * price), Token(id("84"), 1000L)),
        Seq(ErgoValue.of(1000L), longs(9985L, 15L, 15L), longs(0L, 0L), zero, zero)), ctx, 0, "e1" * 32), lit).get
      // SigRSV: 6 decimals, about 1 ERG each here, in an ErgoDEX pool of 400 ERG
      def dex(tag: String, e: Long) = LD2SettlementBuilder.LegacyVenue.parse(inputAt(UTXO(script, e, Seq(Token(id("8" + tag), 1L),
        Token(id("89"), 1000L), Token(rsv, e / 1000L)), Seq(ErgoValue.of(990))), ctx, 0, ("f" + tag) * 32), LD2Settlement.KindErgoDexN2T).get
      val base = Vector[LD2SettlementBuilder.Venue](v1, range("1", None, lit, 527L * erg, 527L * erg * price),
        cl("1", 162L * erg, 162L * erg * price), cl("2", 255L * erg, 255L * erg * price), cl("3", 167L * erg, 167L * erg * price), dex("1", 400L * erg))
      val params = LD2Settlement.Params()
      val threads = java.lang.management.ManagementFactory.getThreadMXBean
      for {
        depth <- Seq(5L, 50L, 500L)
        (in, out, amount) <- Seq[(Option[ErgoId], Option[ErgoId], Long)](
          (None, Some(rsv), 5L * erg), (Some(rsv), None, 5L * erg / 1000L), (Some(lit), Some(rsv), 5L * erg * price))
      } withClue(s"$depth ERG a side, $amount of $in for $out: ") {
        val venues  = base :+ range("2", Some(lit), rsv, depth * erg * price, depth * erg / 1000L)
        val entries = venues.map(_.entry)
        val started = threads.getCurrentThreadCpuTime
        val plan    = LD2ChainPlanner.plan(params, entries, venues, in, out, amount, 1L).get
        (threads.getCurrentThreadCpuTime - started) / 1000000L should be < 6000L
        plan.mode shouldBe "split"
        plan.directAmountIn + plan.chainAmountIn shouldBe amount

        // Within a millionth of the best of 24 even steps along the same route
        val route = plan.chain.get.path.map(_.asset)
        val best  = (1 until 25).map { i =>
          val direct = amount / 25L * i
          LD2ChainPlanner.quoteDirect(params, entries, venues, in, out, direct).fold(0L)(_._1) +
            LD2ChainPlanner.quoteChain(params, entries, venues, route, amount - direct).fold(0L)(_.expectedFinalNet)
        }.max
        plan.totalExpectedOut should be >= best - best / 1000000L - 1L
      }
    }
  }
}
