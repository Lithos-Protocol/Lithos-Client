package transactions.batching.lithosdex

import lithosdex.v2.{LD2Arbitrage, LD2Swaps}
import org.ergoplatform.appkit.Parameters
import org.ergoplatform.sdk.ErgoId

import scala.concurrent.duration.Deadline

/** Bounded search for opposing V2 lots. The on-chain close recomputes all settlement amounts. */
private[lithosdex] object LD2GroupPlanner {
  private val FeeDenominator = 10000L
  private val MaxPriceSamples = 9
  private val SizeDivisors = Vector(1L, 2L, 4L, 8L, 16L, 32L)

  /**
   * At each sampled price, bound each pool's exact-out quantity by its curve and real reserve.
   * Allocate the smaller executable side across all enabled pools in proportion to capacity.
   * The price is only a search parameter. Each LP's proceeds and rebate use the exact group quote.
   */
  def choose(pools: Vector[LD2Swaps.Pool],
             minRewardNanoErg: Long,
             until: Deadline,
             requiredInput: Option[ErgoId] = None): Vector[Vector[LD2Arbitrage.GroupLot]] = {
    val shifted = pools.map { pool =>
      pool -> (pool.reserves.realX + pool.reserves.virtualX, pool.reserves.realY + pool.reserves.virtualY)
    }.filter { case (_, (x, y)) => x > 0 && y > 0 }
      .sortBy { case (pool, (x, y)) => (BigDecimal(y) / BigDecimal(x), pool.input.id.toString) }

    if (shifted.size < 2) return Vector.empty

    val changes = shifted.zip(shifted.tail).filter { case ((_, (lx, ly)), (_, (rx, ry))) => ly * rx < ry * lx }
    if (changes.isEmpty) return Vector.empty

    val sampleIndexes = Vector.tabulate(MaxPriceSamples)(index => index * (changes.size - 1) / (MaxPriceSamples - 1)).distinct
    val middle = shifted(shifted.size / 2)._2
    val quotes = sampleIndexes.iterator.takeWhile(_ => until.hasTimeLeft()).flatMap { index =>
      val ((_, (lx, ly)), (_, (rx, ry))) = changes(index)
      val priceX = 2 * lx * rx
      val priceY = ly * rx + ry * lx
      val capacities = shifted.map { case (pool, (x, y)) =>
        val sellsLit = y * priceX > x * priceY
        val curveCap = if (sellsLit) y - (x * FeeDenominator * priceY / (pool.policy(1) * priceX))
          else x - (y * FeeDenominator * priceX / (pool.policy(1) * priceY))
        val realOut = if (sellsLit) pool.reserves.realY else pool.reserves.realX
        val fullRange = pool.reserves.virtualX == 0
        val cap = curveCap.min(BigInt(realOut) - (if (fullRange) 1L else 0L)).max(BigInt(0)).toLong
        LD2Arbitrage.GroupLot(pool, sellsLit, cap)
      }.filter(_.quantity > 0L)
      val (lit, erg) = capacities.partition(_.soldLit)
      val capErg = erg.foldLeft(BigInt(0))(_ + _.quantity)
      val capLit = lit.foldLeft(BigInt(0))(_ + _.quantity)
      val maximumErg = capErg.min(capLit * priceX / priceY)

      SizeDivisors.iterator.takeWhile(_ => until.hasTimeLeft()).map { divisor =>
        val soldErg = maximumErg / divisor
        val soldLit = soldErg * priceY / priceX
        allocate(erg, capErg, soldErg) ++ allocate(lit, capLit, soldLit)
      }.filter(lots => requiredInput.forall(id => lots.exists(_.position.input.id == id))).flatMap { lots =>
        LD2Arbitrage.quoteGroup(lots).toOption.map { quote =>
          val receiptFunding = math.max(0L, Parameters.MinFee - quote.rewardErg)
          val netReward = BigInt(quote.rewardErg) + BigInt(quote.rewardLit) * middle._1 / middle._2 - receiptFunding
          (lots, netReward)
        }.filter(_._2 >= minRewardNanoErg)
      }
    }.toVector

    // Keep the strongest feasible route at each size so an oversized group has a smaller fallback.
    quotes.groupBy(_._1.size).valuesIterator
      .map(_.maxBy(_._2))
      .toVector.sortBy { case (lots, reward) => (-reward, -lots.size) }
      .map(_._1)
  }

  private def allocate(lots: Vector[LD2Arbitrage.GroupLot],
                       capacity: BigInt,
                       target: BigInt): Vector[LD2Arbitrage.GroupLot] = {
    if (target <= 0 || capacity <= 0) Vector.empty
    else {
      var prefix = BigInt(0)
      lots.flatMap { lot =>
        val allocated = (prefix + lot.quantity) * target / capacity - prefix * target / capacity
        prefix += lot.quantity
        if (allocated > 0) Some(lot.copy(quantity = allocated.toLong)) else None
      }
    }
  }
}
