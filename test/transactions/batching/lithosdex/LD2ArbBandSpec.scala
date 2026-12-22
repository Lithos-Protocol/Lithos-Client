package transactions.batching.lithosdex

import contracts.specs.emission.EmissionSpecBase
import lithosdex.LDHelpers
import lithosdex.v2._
import lithosdex.v2.LD2SettlementBuilder.{PlannedLeg, V1HubVenue, V2Venue, Venue}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigma.Colls
import support.FakeNodeContext
import work.lithos.mutations.{Contract, Mutator, Token, UTXO}

import java.math.BigInteger
import scala.util.Random

/**
 * Arbitrage plans end inside the no-arb band. Outputs are whole units, so the surplus is flat over a stretch
 * of inputs and the smallest of them can leave two venues a rounding hair apart, which the strict no-gap
 * check refuses. A venue whose gap no plan closes is also left out of the block's venue list.
 */
class LD2ArbBandSpec extends AnyFlatSpec with EmissionSpecBase with Matchers {

  private val erg    = Parameters.OneErg
  private val params = LD2Settlement.Params()
  private val zero   = ErgoValue.of(BigInteger.ZERO)

  private def longs(values: Long*): ErgoValue[_] = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def byteColls(values: Seq[Array[Byte]]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))

  /** Builds ERG/LIT venues at chosen reserves, against the real pool and position scripts. */
  private final class Venues(ctx: BlockchainContext) {
    private val network = ctx.getNetworkType
    val litId: ErgoId   = LDHelpers.getTokenY(network)
    val scripts: LD2Scripts.Compiled =
      LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, ErgoId.create("71" * 32)))
    private val hubScript =
      Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 4) }", Seq.empty[Mutator])
    private val hubIds = LD2Scripts.FullRangeIds(
      ErgoId.create("41" * 32), ErgoId.create("42" * 32), ErgoId.create("43" * 32), None, litId)
    private val clId = ErgoId.create("51" * 32)
    private val rent = 10000000L

    def v1Hub(x: Long, y: Long, pendingX: Long = 0L, pendingY: Long = 0L): V1HubVenue =
      V1HubVenue.parse(inputAt(UTXO(hubScript, x + pendingX,
        Seq(Token(ErgoId.create("83" * 32), 1L), Token(litId, y + pendingY), Token(ErgoId.create("84" * 32), 1000L)),
        Seq(ErgoValue.of(1000L), longs(9985L, 15L, 15L), longs(pendingX, pendingY), zero, zero)), ctx, 0, "c1" * 32), litId).get

    def v2Hub(x: Long, y: Long): V2Venue =
      V2Venue(LD2Swaps.fullRange(inputAt(UTXO(scripts.fullRange.guard, x + rent,
        Seq(Token(hubIds.poolNft, 1L), Token(litId, y), Token(hubIds.provisionToken, 100L)),
        Seq(longs(9900L, 9955L, 20L, 15L), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes, hubIds.vaultNft.getBytes, hubIds.provisionToken.getBytes,
            scripts.fullRangePool(hubIds).provisionGuard.hashedPropBytes)),
          ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY))), ctx, 0, "c2" * 32), scripts).get)

    def position(x: Long, y: Long, virtualX: BigInt, virtualY: BigInt, pendingX: Long = 0L, pendingY: Long = 0L): V2Venue =
      V2Venue(LD2Swaps.parse(inputAt(UTXO(scripts.cl.guard, x + pendingX + rent,
        Seq(Token(clId, 2L), Token(litId, y + pendingY)),
        Seq(longs(9700L, 9970L, 15L, LDHelpers.MIN_RENT, 0L),
          ErgoValue.pairOf(ErgoValue.of(virtualX.bigInteger), ErgoValue.of(virtualY.bigInteger)), longs(pendingX, pendingY, rent),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes)))), ctx, 0, "c3" * 32), scripts).get)

    /** A venue of `kind` holding about `x` nanoERG, quoting `price` raw LIT per nanoERG at its midpoint. */
    def at(kind: String, x: Long, price: Double): Venue = kind match {
      case "V1 hub" => v1Hub(x, (x * price).toLong)
      case "V2 hub" => v2Hub(x, (x * price).toLong)
      case "CL"     =>
        val shiftedY = BigDecimal(x) * 4 * BigDecimal(price)
        position(x, (shiftedY / 4).toLong, BigInt(x) * 3, (shiftedY * 3 / 4).toBigInt())
    }
  }

  private def withVenues[A](run: Venues => A): A = {
    val (node, _, _) = FakeNodeContext(numAddresses = 1)
    node.getClient.execute(ctx => run(new Venues(ctx)))
  }

  private def fee(kind: String): Double = kind match {
    case "V1 hub" => (9985L * 9985L / 10000L) / 10000.0
    case "V2 hub" => 0.9955
    case "CL"     => 0.9970
  }

  private def outOfBand(a: Venue, b: Venue): Boolean =
    LD2Settlement.bandAbove(a.entry, b.entry) || LD2Settlement.bandAbove(b.entry, a.entry)

  private def surplus(legs: Seq[PlannedLeg]): BigInt = -legs.map(_.toSettlementLeg.flowX).sum

  /** The plan over all of `venues`, checked for the no-gap rule. Y sold is never more than Y bought. */
  private def closing(venues: Seq[Venue]): Option[Vector[PlannedLeg]] = {
    val plan = LD2SettlementBuilder.planArbitrage(params, venues.map(_.entry), venues)
    plan.foreach { legs =>
      LD2SettlementBuilder.noGap(params, venues.map(_.entry), legs) shouldBe true
      legs.map(_.toSettlementLeg.flowY).sum should be <= BigInt(0)
      surplus(legs) should be >= BigInt(1)
    }
    plan
  }

  "The two-venue arb planner" should "close the gap between the V1 hub and the CL position mined before 1,940,482, and list the CL" in withVenues { v =>
    // Reserves, pending fees and offsets of boxes 742e819d and 341e2cf0
    val hub = v.v1Hub(2677037188113L, 565035709536994L, pendingX = 957715675L, pendingY = 221992690912L)
    val cl  = v.position(20237611692L, 5947277520506L, BigInt(113142897582L), BigInt(22022095917574L),
      pendingX = 178342L, pendingY = 62234435L)
    outOfBand(hub, cl) shouldBe true
    closing(Seq(hub, cl)) should not be empty
    LD2VenueRoster.select(params, None, Some(hub), Seq.empty, Seq.empty, Seq.empty, Seq(cl)).map(_.idHex) shouldBe
      Vector(hub.idHex, cl.idHex)
  }

  it should "find a plan that closes the gap for every pair of venue kinds, whichever is pricier" in withVenues { v =>
    val rnd = new Random(1940482L)
    val sizes = Map("V1 hub" -> 2677L * erg, "V2 hub" -> 100L * erg, "CL" -> 20L * erg)
    for ((a, b) <- Seq("V1 hub" -> "CL", "V1 hub" -> "V2 hub", "V2 hub" -> "CL"); (high, low) <- Seq(a -> b, b -> a)) {
      val missed = (1 to 300).filter { _ =>
        def size(kind: String) = (sizes(kind) * (0.5 + rnd.nextDouble())).toLong
        val price = 211.0 * (0.9 + rnd.nextDouble() * 0.2)
        val gap   = 0.0001 + rnd.nextDouble() * 0.03
        val venues = Seq(v.at(high, size(high), price / (fee(high) * fee(low)) * (1 + gap)), v.at(low, size(low), price))
        LD2Settlement.bandAbove(venues.head.entry, venues(1).entry) shouldBe true
        closing(venues).isEmpty
      }
      withClue(s"$high above $low, plans that left the gap open: ")(missed.size shouldBe 0)
    }
  }

  it should "close the gap to a CL position near an end of its range, whose real reserve there is small" in withVenues { v =>
    val price = 211.0
    val hub   = v.v1Hub(2677L * erg, (2677L * erg * price).toLong)
    for (gap <- Seq(0.002, 0.01, 0.05); left <- Seq(1000000L, 10000000L, 100000000L)) {
      val shiftedX = BigInt(80L * erg)
      val band     = fee("V1 hub") * fee("CL")
      // Almost all LIT, at the dear end, then almost all ERG, at the cheap end
      val dear  = (BigDecimal(shiftedX) * price / band * (1 + gap)).toBigInt()
      val cheap = (BigDecimal(shiftedX) * price * band / (1 + gap)).toBigInt()
      val leftY = (left * price).toLong
      withClue(s"gap $gap, $left nanoERG left: ") {
        closing(Seq(hub, v.position(left, (dear / 4).toLong, shiftedX - left, dear - dear / 4))) should not be empty
        closing(Seq(hub, v.position((shiftedX / 4).toLong, leftY, shiftedX - shiftedX / 4, cheap - leftY))) should not be empty
      }
    }
  }

  /** A CL position holding `left` nanoERG whose range ends 0.1% above `price`, all of it for sale before then. */
  private def ending(v: Venues, left: Long, price: Double): V2Venue = {
    val shiftedX = BigInt(left) * 2000
    val shiftedY = (BigDecimal(shiftedX) * price).toBigInt()
    v.position(left, (shiftedY / 2).toLong, shiftedX - left, shiftedY - shiftedY / 2)
  }

  it should "empty a CL position whose range ends inside the gap" in withVenues { v =>
    val price = 211.0
    val hub   = v.v1Hub(2677L * erg, (2677L * erg * price).toLong)
    for (gap <- Seq(0.01, 0.03); left <- Seq(erg / 10, erg, 7L * erg + 13L)) withClue(s"gap $gap, $left nanoERG left: ") {
      val cl   = ending(v, left, price * fee("V1 hub") * fee("CL") / (1 + gap))
      val legs = closing(Seq(hub, cl)).get
      val sold = legs.find(_.venue.idHex == cl.idHex).get
      cl.previewSwap(sold.amountIn, sellsX = false).get._2 shouldBe 0L
      // What the hub's whole-unit outputs overshoot by stays small change
      -legs.map(_.toSettlementLeg.flowY).sum should be <= BigInt(1000)
    }
  }

  "The arb planner over three venues" should "find a plan whenever a V2 venue sits out of band" in withVenues { v =>
    val rnd = new Random(1940498L)
    var tried = 0
    val missed = (1 to 600).filter { _ =>
      def near(range: Double) = 211.0 * (1 + (rnd.nextDouble() * 2 - 1) * range)
      def size(x: Long)       = (x * (0.5 + rnd.nextDouble())).toLong
      val venues = Seq(v.at("V1 hub", size(2677L * erg), near(0.02)), v.at("V2 hub", size(100L * erg), near(0.02)),
        v.at("CL", size(20L * erg), near(0.02)))
      val open = venues.combinations(2).exists { case Seq(a, b) => outOfBand(a, b) }
      if (open) tried += 1
      open && closing(venues).isEmpty
    }
    withClue(s"plans that left a gap open, of $tried: ")(missed.size shouldBe 0)
  }

  it should "empty a CL position whose range ends inside the gap to both hubs" in withVenues { v =>
    val price = 211.0
    val v1    = v.at("V1 hub", 2677L * erg, price)
    val v2    = v.at("V2 hub", 100L * erg, price)
    for (gap <- Seq(0.01, 0.03); left <- Seq(erg / 10, erg, 7L * erg + 13L)) withClue(s"gap $gap, $left nanoERG left: ") {
      closing(Seq(v1, v2, ending(v, left, price * fee("V2 hub") * fee("CL") / (1 + gap)))) should not be empty
    }
  }

  "A quote on an out-of-band pair" should "be made at the prices the block's opening arb leaves, at any size" in withVenues { v =>
    val listed = Vector(v.at("V1 hub", 2677L * erg, 207.6), v.at("V2 hub", 527L * erg, 205.7), v.at("CL", 160L * erg, 204.9))
    def quote(venues: Vector[Venue], amount: Long, sellsErg: Boolean): Option[Long] = {
      val (in, out) = if (sellsErg) (None, Some(v.litId)) else (Some(v.litId), None)
      LD2ChainPlanner.directLegs(params, venues.map(_.entry), venues, in, out, amount).map(_._1)
    }
    // Too small a sell to close the gap itself has no route at the prices before the arb
    quote(listed, 125L * erg, sellsErg = false) shouldBe None

    val opened = LD2ChainPlanner.afterOpeningArbs(params, listed)
    opened.combinations(2).exists { case Seq(a, b) => outOfBand(a, b) } shouldBe false
    val plan = LD2SettlementBuilder.planArbitrage(params, listed.map(_.entry), listed).get
    opened.map(o => (o.idHex, o.entry.curX, o.entry.curY)) shouldBe
      LD2SettlementBuilder.applyToEntries(listed.map(_.entry), plan).map(e => (new ErgoId(e.id).toString, e.curX, e.curY))
    for (lit <- Seq(erg / 100, erg, 125L * erg, 3000L * erg)) withClue(s"$lit raw LIT: ") {
      quote(opened, lit, sellsErg = false) should not be empty
      quote(opened, lit / 200L, sellsErg = true) should not be empty
    }
    LD2ChainPlanner.afterOpeningArbs(params, opened) shouldBe opened
  }
}
