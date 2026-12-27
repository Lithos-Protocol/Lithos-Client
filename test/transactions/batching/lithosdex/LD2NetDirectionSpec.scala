package transactions.batching.lithosdex

import contracts.specs.lithosdex.LD2SettlementSpecBase
import contracts.specs.lithosdex.LD2SettlementSpecBase._
import lithosdex.v2.LD2Settlement.{Entry, ErgId, Params}
import lithosdex.v2.{LD2Orders, LD2Settlement, LD2Streams}
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.scalatest.matchers.should.Matchers
import org.scalatest.propspec.AnyPropSpec

/**
 * How the settlement source groups a pair's orders under the direction lock: at most two batches,
 * both netting the block's direction, so the second never reverses the first.
 */
class LD2NetDirectionSpec extends AnyPropSpec with LD2SettlementSpecBase with Matchers {

  private val erg = Parameters.OneErg
  private val params = Params()
  private val lit = litId.getBytes
  private val hub = Entry(poolNft.getBytes, Array.fill[Byte](32)(0), ErgId, lit, LD2Settlement.KindFullRange,
    9955L, 100L * erg, 200L * erg, 0L, 0L, 100L * erg, 200L * erg)

  private def orders(ctx: BlockchainContext, amounts: (Long, Boolean)*): Vector[LD2OrderDiscovery.Prepared] =
    amounts.zipWithIndex.map { case ((amount, sellsErg), i) =>
      val terms = LD2Orders.Terms(if (sellsErg) None else Some(litId), if (sellsErg) Some(litId) else None, amount, 1L,
        1000L, params.minLithosFeeErg, 0L, 0, ctx.getHeight + 50, Vector(poolNft))
      val trader = proverWith(ctx, funderSecret)
      val box = LD2Orders.fund(v2(ctx), contractOf(trader), trader.getAddress.getSigmaBoolean, terms)
      LD2OrderDiscovery.Prepared(LD2Orders.parse(inputAt(box, ctx, i, "9" + i + "0" * 62), v2(ctx)).get)
    }.toVector

  private def amounts(group: Vector[LD2OrderDiscovery.Prepared]): Seq[(Long, Boolean)] =
    group.map(p => (p.order.terms.amountIn, p.order.sellsCanonicalX)).sortBy(_._1)

  property("Small orders on the net side batch first with the opposing ones they outweigh, large ones after") {
    withCtx { ctx =>
      val waiting = orders(ctx, (30L * erg, true), (erg, true), (erg / 2, true), (2L * erg, false), (erg, false))
      val grouped = LD2ArbSource.netDirectionGroups(waiting, params, Seq(hub))
      grouped.direction shouldBe Some(true)
      amounts(grouped.first) shouldBe Seq((erg / 2, true), (erg, true), (erg, false), (2L * erg, false))
      amounts(grouped.second) shouldBe Seq((30L * erg, true))
      // Both batches net ERG into the pools, so neither reverses the other.
      Seq(grouped.first, grouped.second).foreach { group =>
        val x = group.filter(_.order.sellsCanonicalX).map(p => BigInt(p.order.terms.amountIn)).sum
        val y = group.filterNot(_.order.sellsCanonicalX).map(p => BigInt(p.order.terms.amountIn)).sum
        LD2ArbSource.keepsDirection(x, y, sellsX = true, grouped.refs) shouldBe true
      }
    }
  }

  property("One batch when the opposing side outweighs the large orders, or a size group is empty") {
    withCtx { ctx =>
      val heavy = LD2ArbSource.netDirectionGroups(
        orders(ctx, (30L * erg, true), (erg, true), (100L * erg, false)), params, Seq(hub))
      heavy.direction shouldBe None
      heavy.first.size shouldBe 3
      heavy.second shouldBe empty
      val smallOnly = LD2ArbSource.netDirectionGroups(orders(ctx, (erg, true), (2L * erg, false)), params, Seq(hub))
      smallOnly.second shouldBe empty
      smallOnly.first.size shouldBe 2
    }
  }

  property("With no midpoint nothing crosses: the side with more orders fills and the other waits") {
    withCtx { ctx =>
      val unpriced = hub.copy(prevX = 0L, prevY = 0L)
      val grouped = LD2ArbSource.netDirectionGroups(
        orders(ctx, (erg, true), (2L * erg, true), (erg, false)), params, Seq(unpriced))
      grouped.direction shouldBe Some(true)
      (grouped.first ++ grouped.second).forall(_.order.sellsCanonicalX) shouldBe true
    }
  }

  property("Limits no venue quotes, and no cross at the midpoint could meet, do not set the direction") {
    withCtx { ctx =>
      // Mainnet's five ERG/LIT venues at height 1,945,156, and the orders that waited on them
      def venue(id: Int, kind: Byte, fee: Long, x: Long, y: Long, vx: Long, vy: Long) =
        Entry(Array.fill[Byte](32)(id.toByte), Array.fill[Byte](32)(0), ErgId, lit, kind, fee, x, y, vx, vy, x, y)
      val venues = Seq(
        venue(0x33, LD2Settlement.KindCL, 9900L, 131787820176L, 138391389490456L, 3016086715961L, 584062681081627L),
        venue(0x41, LD2Settlement.KindCL, 9950L, 194153050511L, 78864245682240L, 848506752984L, 160431765200041L),
        venue(0xbc, LD2Settlement.KindCL, 9970L, 113755232707L, 56559285054413L, 800000000000L, 153564790355008L),
        venue(0xf4, LD2Settlement.KindFullRange, 9955L, 577026985340L, 132496478085154L, 0L, 0L),
        venue(0xc0, LD2Settlement.KindV1Hub, 9970L, 2022963760532L, 465191722632226L, 0L, 0L))
      val swaps = orders(ctx, (3000L * erg, false), (3000L * erg, false))
      def limit(sellsErg: Boolean, left: Long, minOut: Long, at: Int, fills: Long = 10L) = {
        val trader = proverWith(ctx, funderSecret)
        val terms = LD2Streams.LimitTerms(if (sellsErg) None else Some(litId), if (sellsErg) Some(litId) else None, left, minOut,
          left, left / fills, 200L, params.minLithosFeeErg, 0L, ctx.getHeight, 1, ctx.getHeight + 500, Vector(poolNft))
        LD2OrderDiscovery.Prepared(LD2Streams.parseLimit(inputAt(LD2Streams.fundLimit(v2(ctx), contractOf(trader),
          trader.getAddress.getSigmaBoolean, terms), ctx, at, "8" + at + "0" * 62), v2(ctx)).get)
      }
      val away = Vector(limit(sellsErg = true, 50L * erg, 13000L * erg, 0), limit(sellsErg = true, 20L * erg, 5000L * erg, 1),
        limit(sellsErg = true, 10L * erg, 2400L * erg, 2), limit(sellsErg = false, 4650L * erg, 22142857143L, 3),
        limit(sellsErg = false, 2350L * erg, 10681818182L, 4), limit(sellsErg = false, 11700L * erg, 58500000000L, 5))
      LD2ArbSource.netDirectionGroups(swaps ++ away.take(3), params, venues).direction shouldBe Some(true)

      val kept = LD2ArbSource.withoutRestingLimits(swaps ++ away, params, venues)
      kept shouldBe swaps
      LD2ArbSource.netDirectionGroups(kept, params, venues).direction shouldBe None

      // 228.9 LIT per ERG is above what any venue gives 10 ERG, and under the midpoint after the CoW fee
      val atMidpoint = limit(sellsErg = true, 10L * erg, 2289L * erg, 6, fills = 1L)
      LD2ArbSource.withoutRestingLimits(swaps :+ atMidpoint, params, venues) should contain(atMidpoint)
      LD2ArbSource.withoutRestingLimits(Vector(atMidpoint), params, venues) shouldBe empty
      val quoted = limit(sellsErg = true, 10L * erg, 2275L * erg, 7, fills = 1L)
      LD2ArbSource.withoutRestingLimits(Vector(quoted), params, venues) should contain(quoted)
    }
  }

  property("Trimming drops the largest opposing orders until the batch nets the block's way") {
    withCtx { ctx =>
      val refs = LD2Settlement.midpoint(params, Seq(hub))
      val selected = orders(ctx, (erg, true), (5L * erg, false), (erg, false))
      amounts(LD2ArbSource.trimToDirection(selected, sellsX = true, refs)) shouldBe Seq((erg, true), (erg, false))
      LD2ArbSource.trimToDirection(orders(ctx, (erg, false)), sellsX = true, refs) shouldBe empty
    }
  }
}
