package stats

import play.api.libs.json._

import java.math.MathContext

/**
 * One box of a V2 full-range pool or CL position lineage: raw units, native orientation.
 *
 * @param supply         live share supply of a full-range pool, 0 for a CL position
 * @param provisionUnits provision tokens the full-range pool box holds, 0 for a CL position
 */
final case class V2PoolState(height: Int, globalIndex: Long, boxId: String, txId: String,
                             realX: Long, realY: Long, virtualX: BigInt, virtualY: BigInt,
                             pendingX: Long, pendingY: Long, supply: Long, provisionUnits: Long,
                             policy: Vector[Long]) {
  def shiftedX: BigDecimal = BigDecimal(realX) + BigDecimal(virtualX)
  def shiftedY: BigDecimal = BigDecimal(realY) + BigDecimal(virtualY)

  /** Raw X per raw Y at the pool's spot. */
  def xPerY: BigDecimal = if (shiftedY > 0) (shiftedX / shiftedY)(V2PoolHistory.Precision) else BigDecimal(0)

  /** The real reserves' worth in raw X at the pool's spot. */
  def liquidityX: BigDecimal = BigDecimal(realX) + BigDecimal(realY) * xPerY
}

/**
 * What one spend did to the pool. `volumeX` and `feesX` are raw X: the fee is what the pool kept,
 * both the part paid out to pending and the part left in its reserves.
 */
final case class V2Transition(txId: String, height: Int, kind: String, xIn: Option[Boolean],
                              amountIn: Long, amountOut: Long, amountX: Long, amountY: Long,
                              shares: Option[Long], volumeX: BigDecimal, feesX: BigDecimal)

/** How a transaction reached the pool, read from its inputs, and when its block was made. */
final case class V2TxFacts(via: String, orderBoxId: Option[String], timestamp: Long)

final case class V2ActivityEntry(txId: String, `type`: String, via: String, orderBoxId: Option[String],
                                 status: String, height: Option[Int], timestamp: Option[Long],
                                 tokenIn: Option[String] = None, tokenOut: Option[String] = None,
                                 amountIn: Option[String] = None, amountOut: Option[String] = None,
                                 amountX: Option[String] = None, amountY: Option[String] = None,
                                 shares: Option[String] = None)

/**
 * One chart point: the pool as it stood at `height`, and the volume and fees of the bucket ending
 * there. `price` is display Y per display X; the other figures are raw.
 */
final case class V2PricePoint(height: Int, timestamp: Option[Long], price: Double, reservesX: String,
                              reservesY: String, liquidityX: String, volumeX: String, feesX: String)

final case class V2PriceHistory(poolId: String, range: String, changePct: Double, partial: Boolean,
                                history: Seq[V2PricePoint],
                                realizedVolatility: Option[Double] = None,
                                volatilityBps: Option[Long] = None,
                                returnSamples: Int = 0)

/**
 * One pass's reading of one pool: its charts per range, its newest activity and its 24-hour
 * totals in raw X. `complete` says the read reached back past the longest range.
 */
final case class V2PoolStats(poolId: String, height: Int, fromHeight: Int, complete: Boolean,
                             decimalsX: Int, decimalsY: Int, prices: Map[String, V2PriceHistory],
                             activity: Vector[V2ActivityEntry], volume24hX: BigInt, fees24hX: BigInt,
                             swaps24h: Int, partial24h: Boolean,
                             timeInRangePct: Option[Double] = None)

object V2PoolStats {
  implicit val activityWrites: OWrites[V2ActivityEntry] = Json.writes[V2ActivityEntry]
  implicit val pointWrites: OWrites[V2PricePoint]       = Json.writes[V2PricePoint]
  implicit val historyWrites: OWrites[V2PriceHistory]   = Json.writes[V2PriceHistory]
}

object V2PoolHistory {
  val Precision: MathContext = MathContext.DECIMAL128

  /** Blocks each range covers, and the blocks one point buckets. */
  val Ranges: Map[String, (Int, Int)] = Map(
    "1D" -> (720, 8),
    "1W" -> (5040, 42),
    "1M" -> (21600, 180),
    "3M" -> (64800, 540))
  val Aliases: Map[String, String] = Map("24H" -> "1D", "7D" -> "1W", "30D" -> "1M")
  val DefaultRange: String = "1D"
  val LongestRange: Int = Ranges.values.map(_._1).max
  val DayBlocks: Int = 720

  def rangeName(raw: Option[String]): Option[String] = raw.map(_.trim.toUpperCase) match {
    case None       => Some(DefaultRange)
    case Some(name) => Some(Aliases.getOrElse(name, name)).filter(Ranges.contains)
  }

  /**
   * Classify the spend from `prev` to `next`, or None when it moved nothing a chart shows (a rent
   * refresh). Full-range share changes are told apart by the provision units the pool gives out (a
   * deposit) or takes back (a redeem); a resize moves neither.
   */
  def transition(prev: V2PoolState, next: V2PoolState, cl: Boolean): Option[V2Transition] = {
    val dX     = next.realX - prev.realX
    val dY     = next.realY - prev.realY
    val dPendX = next.pendingX - prev.pendingX
    val dPendY = next.pendingY - prev.pendingY
    val virtualMoved = next.virtualX != prev.virtualX || next.virtualY != prev.virtualY
    def move(kind: String, shares: Option[Long]) =
      Some(V2Transition(next.txId, next.height, kind, None, 0L, 0L, math.abs(dX), math.abs(dY), shares, 0, 0))

    if (!cl && next.supply != prev.supply) {
      val unitsGiven = prev.provisionUnits - next.provisionUnits
      val dShares    = next.supply - prev.supply
      if (unitsGiven > 0) move("DEPOSIT", Some(math.abs(dShares)))
      else if (unitsGiven < 0) move("REDEEM", Some(math.abs(dShares)))
      else move("RESIZE", Some(dShares))
    } else if (cl && virtualMoved && (dX != 0L || dY != 0L)) {
      move("RESIZE", None)
    } else if (cl && (virtualMoved || next.policy != prev.policy) && dX == 0L && dY == 0L) {
      move("CONFIGURE", None)
    } else if (dX == 0L && dY == 0L && (dPendX < 0L || dPendY < 0L)) {
      Some(V2Transition(next.txId, next.height, if (cl) "SWEEP" else "FLUSH", None, 0L, 0L,
        math.max(0L, -dPendX), math.max(0L, -dPendY), None, 0, 0))
    } else if (dPendX >= 0L && dPendY >= 0L && ((dX > 0L && dY < 0L) || (dY > 0L && dX < 0L))) {
      Some(swap(prev, next, xIn = dX > 0L))
    } else None
  }

  /**
   * A swap's volume and the fee the pool kept, in raw X. The kept fee is the input the curve did not
   * need to reach the new output reserve, plus what went to pending.
   */
  private def swap(prev: V2PoolState, next: V2PoolState, xIn: Boolean): V2Transition = {
    val dPendX = BigDecimal(next.pendingX - prev.pendingX)
    val dPendY = BigDecimal(next.pendingY - prev.pendingY)
    val k      = prev.shiftedX * prev.shiftedY
    val midXPerY = (prev.xPerY + next.xPerY) / 2
    if (xIn) {
      val amountIn = next.realX - prev.realX + (next.pendingX - prev.pendingX)
      val kept     = (next.shiftedX - (k / next.shiftedY)(Precision)).max(0)
      V2Transition(next.txId, next.height, "SWAP", Some(true), amountIn, prev.realY - next.realY, 0L, 0L, None,
        BigDecimal(amountIn), kept + dPendX + dPendY * next.xPerY)
    } else {
      val amountIn = next.realY - prev.realY + (next.pendingY - prev.pendingY)
      val kept     = (next.shiftedY - (k / next.shiftedX)(Precision)).max(0)
      V2Transition(next.txId, next.height, "SWAP", Some(false), amountIn, prev.realX - next.realX, 0L, 0L, None,
        BigDecimal(amountIn) * midXPerY, (kept + dPendY) * next.xPerY + dPendX)
    }
  }

  def transitions(states: Vector[V2PoolState], cl: Boolean): Vector[V2Transition] =
    states.sliding(2).collect { case Vector(a, b) => transition(a, b, cl) }.flatten.toVector

  /** Display Y per display X. */
  def price(state: V2PoolState, decimalsX: Int, decimalsY: Int): Double =
    if (state.shiftedX <= 0) 0.0
    else ((state.shiftedY / state.shiftedX)(Precision) * BigDecimal(10).pow(decimalsX - decimalsY)).toDouble

  private def whole(v: BigDecimal): String = v.setScale(0, BigDecimal.RoundingMode.FLOOR).toBigInt.toString

  /**
   * One range's chart. Points sit on heights that are multiples of the bucket, so charts of several
   * pools read in one pass line up, then one more at the tip. A point before the first state read is
   * left out and the chart marked partial.
   *
   * @param states   the lineage, oldest first, starting with the last state before the window if read
   * @param complete the read reached the lineage's start or a state before the longest range
   */
  def series(poolId: String, range: String, states: Vector[V2PoolState], moves: Vector[V2Transition], tip: Int,
             complete: Boolean, decimalsX: Int, decimalsY: Int, timestamp: Int => Option[Long]): V2PriceHistory = {
    val (blocks, bucket) = Ranges(range)
    val last    = (tip / bucket) * bucket
    val count   = blocks / bucket
    val heights = ((count - 1) to 0 by -1).map(k => last - k * bucket).filter(_ > 0).toVector ++
      (if (tip > last) Vector(tip) else Vector.empty)
    def stateAt(h: Int): Option[V2PoolState] = states.takeWhile(_.height <= h).lastOption
    val points = heights.zipWithIndex.flatMap { case (h, i) =>
      val from = if (i == 0) h - bucket else heights(i - 1)
      stateAt(h).map { s =>
        val inBucket = moves.filter(m => m.height > from && m.height <= h)
        V2PricePoint(h, timestamp(h), price(s, decimalsX, decimalsY), s.realX.toString, s.realY.toString,
          whole(s.liquidityX), whole(inBucket.map(_.volumeX).sum), whole(inBucket.map(_.feesX).sum))
      }
    }
    val covered = complete || states.headOption.exists(_.height <= tip - blocks)
    val change  = (for (first <- points.headOption; end <- points.lastOption if first.price > 0)
      yield end.price / first.price - 1).getOrElse(0.0)
    val (vol, volBps, samples) = realizedVolatility(points, bucket)
    V2PriceHistory(poolId, range, change, !covered || points.size < heights.size, points, vol, volBps, samples)
  }

  /**
   * Daily realized volatility from consecutive bucket log-returns: sample std dev scaled by
   * `sqrt(DayBlocks / bucketBlocks)`. Returns `(sigmaDaily, sigmaDailyBps, sampleCount)`.
   */
  def realizedVolatility(points: Seq[V2PricePoint], bucketBlocks: Int): (Option[Double], Option[Long], Int) = {
    val returns = points.sliding(2).collect {
      case Seq(a, b) if a.price > 0.0 && b.price > 0.0 && a.height < b.height =>
        val dt = (b.height - a.height).toDouble / math.max(1, bucketBlocks).toDouble
        math.log(b.price / a.price) / math.sqrt(dt)
    }.toVector
    val n = returns.size
    if (n < 2) (None, None, n)
    else {
      val mean = returns.sum / n.toDouble
      val variance = returns.iterator.map { r => val d = r - mean; d * d }.sum / (n - 1).toDouble
      val daily = math.sqrt(math.max(0.0, variance)) * math.sqrt(DayBlocks.toDouble / math.max(1, bucketBlocks).toDouble)
      if (!java.lang.Double.isFinite(daily)) (None, None, n)
      else {
        val rounded = BigDecimal(daily).setScale(6, BigDecimal.RoundingMode.HALF_UP).toDouble
        (Some(rounded), Some(math.round(daily * 10000.0)), n)
      }
    }
  }

  /** Block-weighted percentage of time a CL position held both real reserves in range across `states`. */
  def timeInRangePct(states: Vector[V2PoolState], tip: Int, cl: Boolean): Option[Double] = {
    if (!cl || states.isEmpty) None
    else {
      var inRangeBlocks = 0L
      var totalBlocks   = 0L
      states.indices.foreach { i =>
        val cur = states(i)
        val endHeight = if (i + 1 < states.size) states(i + 1).height else math.max(tip, cur.height)
        val span = math.max(1L, (endHeight - cur.height).toLong)
        totalBlocks += span
        if (cur.realX > 0L && cur.realY > 0L) inRangeBlocks += span
      }
      if (totalBlocks <= 0L) None
      else Some((BigDecimal(inRangeBlocks) * 100 / BigDecimal(totalBlocks))
        .setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble)
    }
  }

  /** The window's 24-hour volume, fees and swap count in raw X, and whether the read covered it. */
  def day(states: Vector[V2PoolState], moves: Vector[V2Transition], tip: Int,
          complete: Boolean): (BigInt, BigInt, Int, Boolean) = {
    val recent = moves.filter(_.height > tip - DayBlocks)
    (recent.map(_.volumeX).sum.setScale(0, BigDecimal.RoundingMode.FLOOR).toBigInt,
      recent.map(_.feesX).sum.setScale(0, BigDecimal.RoundingMode.FLOOR).toBigInt,
      recent.count(_.kind == "SWAP"),
      !(complete || states.headOption.exists(_.height <= tip - DayBlocks)))
  }

  /** The newest moves as activity rows, each with what its transaction's inputs say about it. */
  def activity(moves: Vector[V2Transition], tokenX: String, tokenY: String, limit: Int,
               facts: String => Option[V2TxFacts]): Vector[V2ActivityEntry] =
    moves.reverseIterator.take(limit).map { m =>
      val f = facts(m.txId)
      val base = V2ActivityEntry(m.txId, m.kind, f.fold("UNKNOWN")(_.via), f.flatMap(_.orderBoxId), "CONFIRMED",
        Some(m.height), f.map(_.timestamp))
      m.xIn match {
        case Some(xIn) => base.copy(
          tokenIn = Some(if (xIn) tokenX else tokenY), tokenOut = Some(if (xIn) tokenY else tokenX),
          amountIn = Some(m.amountIn.toString), amountOut = Some(m.amountOut.toString))
        case None => base.copy(amountX = Some(m.amountX.toString), amountY = Some(m.amountY.toString),
          shares = m.shares.map(_.toString))
      }
    }.toVector
}
