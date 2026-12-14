package stats

import configs.StatsConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.{Failure, Success}

class V2PoolHistorySpec extends AnyFlatSpec with Matchers {

  private def state(height: Int, realX: Long, realY: Long, pendingX: Long = 0L, pendingY: Long = 0L,
                    supply: Long = 1000000L, units: Long = 100L, virtualX: BigInt = 0, virtualY: BigInt = 0,
                    policy: Vector[Long] = Vector(9970L, 9985L, 1500L, 1500L)): V2PoolState =
    V2PoolState(height, height.toLong, s"box$height", s"tx$height", realX, realY, virtualX, virtualY,
      pendingX, pendingY, supply, units, policy)

  "V2PoolHistory.transition" should "read a swap's volume and the fee the pool kept, paid out and compounded" in {
    // 1000 X in at a 0.3% fee on a 1e6/1e6 curve: 996 Y out, 1 X of the fee to pending, the rest left in
    val prev = state(10, 1000000L, 1000000L)
    val next = state(11, 1000999L, 999004L, pendingX = 1L)
    val swap = V2PoolHistory.transition(prev, next, cl = false).get
    swap.kind shouldBe "SWAP"
    swap.xIn shouldBe Some(true)
    swap.amountIn shouldBe 1000L
    swap.amountOut shouldBe 996L
    swap.volumeX shouldBe BigDecimal(1000)
    swap.feesX.toDouble shouldBe 3.0 +- 0.01

    // The same swap the other way is valued in X at the pool's spot
    val back = V2PoolHistory.transition(state(10, 1000000L, 1000000L), state(11, 999004L, 1000999L, pendingY = 1L), cl = false).get
    back.xIn shouldBe Some(false)
    back.volumeX.toDouble shouldBe 1000.0 +- 1.0
    back.feesX.toDouble shouldBe 3.0 +- 0.02
  }

  it should "tell deposits, redeems and resizes apart by the provision units the pool gives out" in {
    val prev = state(10, 1000000L, 1000000L)
    val deposit = V2PoolHistory.transition(prev, state(11, 1100000L, 1100000L, supply = 1100000L, units = 99L), cl = false).get
    deposit.kind shouldBe "DEPOSIT"
    deposit.shares shouldBe Some(100000L)
    deposit.amountX shouldBe 100000L
    val redeem = V2PoolHistory.transition(prev, state(11, 900000L, 900000L, supply = 900000L, units = 101L), cl = false).get
    redeem.kind shouldBe "REDEEM"
    redeem.shares shouldBe Some(100000L)
    val resize = V2PoolHistory.transition(prev, state(11, 950000L, 950000L, supply = 950000L), cl = false).get
    resize.kind shouldBe "RESIZE"
    resize.shares shouldBe Some(-50000L)
  }

  it should "read flushes, sweeps and CL changes, and pass over a spend that moved nothing" in {
    val pending = state(10, 1000000L, 1000000L, pendingX = 40L, pendingY = 7L)
    val flush = V2PoolHistory.transition(pending, state(11, 1000000L, 1000000L), cl = false).get
    flush.kind shouldBe "FLUSH"
    (flush.amountX, flush.amountY) shouldBe ((40L, 7L))
    V2PoolHistory.transition(pending, state(11, 1000000L, 1000000L), cl = true).get.kind shouldBe "SWEEP"
    V2PoolHistory.transition(pending, pending.copy(height = 11), cl = false) shouldBe None

    val cl = state(10, 5000L, 5000L, supply = 0L, units = 0L, virtualX = 100000, virtualY = 100000)
    V2PoolHistory.transition(cl, cl.copy(policy = Vector(9950L, 9970L, 1000L, 1000000L, 0L)), cl = true)
      .get.kind shouldBe "CONFIGURE"
    V2PoolHistory.transition(cl, cl.copy(realX = 6000L, realY = 6000L, virtualX = 120000, virtualY = 120000), cl = true)
      .get.kind shouldBe "RESIZE"
  }

  "V2PoolHistory.series" should "put points on bucket multiples so pools line up, and mark an unreached start partial" in {
    val states = Vector(state(800, 1000000L, 2000000L), state(1000, 1000999L, 1998004L, pendingX = 1L))
    val moves = V2PoolHistory.transitions(states, cl = false)
    val chart = V2PoolHistory.series("p", "1D", states, moves, tip = 1005, complete = false, decimalsX = 9,
      decimalsY = 9, timestamp = h => Some(h * 1000L))
    chart.history.map(_.height).init.forall(_ % 8 == 0) shouldBe true
    chart.history.last.height shouldBe 1005
    chart.history.head.height should be >= 800
    chart.partial shouldBe true
    chart.history.find(_.height == 1000).get.volumeX shouldBe "1000"
    chart.history.find(_.height == 1000).get.price shouldBe (1998004.0 / 1000999.0) +- 1e-9

    val full = V2PoolHistory.series("p", "1D", states, moves, tip = 1005, complete = true, decimalsX = 9,
      decimalsY = 9, timestamp = _ => None)
    full.history.map(_.height).head shouldBe 800
    full.returnSamples should be >= 2
    full.realizedVolatility shouldBe defined
    full.volatilityBps shouldBe defined
  }

  it should "compute daily realized volatility and block-weighted CL time-in-range percentage" in {
    val flatPoints = (0 until 10).map(i => V2PricePoint(100 + i * 8, None, 2.0, "100", "200", "200", "0", "0"))
    val (flatVol, flatBps, flatSamples) = V2PoolHistory.realizedVolatility(flatPoints, bucketBlocks = 8)
    flatSamples shouldBe 9
    flatVol shouldBe Some(0.0)
    flatBps shouldBe Some(0L)

    // Alternating +/-2% log-moves per 8-block bucket -> positive daily volatility scaled by sqrt(720 / 8)
    val swinging = (0 until 10).map { i =>
      val p = if (i % 2 == 0) 2.0 else 2.04
      V2PricePoint(100 + i * 8, None, p, "100", "200", "200", "0", "0")
    }
    val (vol, volBps, samples) = V2PoolHistory.realizedVolatility(swinging, bucketBlocks = 8)
    samples shouldBe 9
    vol.get should be > 0.1
    volBps.get should be > 1000L

    // CL time-in-range weights each state by blocks until the next state (or tip)
    val clStates = Vector(
      state(100, realX = 1000L, realY = 1000L, supply = 0L, units = 0L, virtualX = 5000, virtualY = 5000), // 100..150 = 50 blocks in range
      state(150, realX = 0L, realY = 2000L, supply = 0L, units = 0L, virtualX = 5000, virtualY = 5000),    // 150..200 = 50 blocks out of range
      state(200, realX = 1000L, realY = 1000L, supply = 0L, units = 0L, virtualX = 5000, virtualY = 5000)  // 200..300 = 100 blocks in range
    )
    V2PoolHistory.timeInRangePct(clStates, tip = 300, cl = true) shouldBe Some(75.0)
    V2PoolHistory.timeInRangePct(clStates, tip = 300, cl = false) shouldBe None
  }

  "V2PoolHistory.day" should "total the last 720 blocks' swaps in raw X" in {
    val states = Vector(state(100, 1000000L, 1000000L), state(1000, 1000999L, 999004L, pendingX = 1L))
    val (vol, fees, swaps, partial) =
      V2PoolHistory.day(states, V2PoolHistory.transitions(states, cl = false), tip = 1010, complete = true)
    vol shouldBe BigInt(1000)
    fees shouldBe BigInt(3) // 0.3% of 1000: 2 compounded, 1 paid out
    swaps shouldBe 1
    partial shouldBe false
  }

  "V2PoolHistory.rangeName" should "take the chart ranges and the V1 names for them" in {
    V2PoolHistory.rangeName(None) shouldBe Some("1D")
    V2PoolHistory.rangeName(Some("1w")) shouldBe Some("1W")
    V2PoolHistory.rangeName(Some("30D")) shouldBe Some("1M")
    V2PoolHistory.rangeName(Some("1H")) shouldBe None
  }

  "StatsCache V2 readings" should "be loading before a pass, ready after, stale after a failed read, and dropped when not read" in {
    val cache = new StatsCache(StatsConfig())
    val reading = V2PoolStats("aa" * 32, 1000, 0, complete = true, 9, 9, Map.empty, Vector.empty, 0, 0, 0, partial24h = false)
    cache.v2PoolStats("aa" * 32) shouldBe Left("loading")
    cache.publishV2(Map("aa" * 32 -> Success(reading)), System.nanoTime())
    cache.v2PoolStats("AA" * 32).map(_._2) shouldBe Right("ready")
    cache.v2PoolStats("bb" * 32) shouldBe Left("not-collected")
    cache.publishV2(Map("aa" * 32 -> Failure(new RuntimeException("node"))), System.nanoTime())
    cache.v2PoolStats("aa" * 32).map(_._2) shouldBe Right("stale")
    cache.publishV2(Map.empty, System.nanoTime())
    cache.v2PoolStats("aa" * 32) shouldBe Left("not-collected")
  }
}
