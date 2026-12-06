package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, Parameters, UnsignedTransaction}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Bounded exact-input public swap router across up to [[MaxPools]] LithosDex V2 full-range pools
 * and CL positions sharing one pair.
 *
 * Greedily allocates input chunks across candidate pools ordered by marginal output per raw input
 * unit, caps each CL position at its exact real-reserve edge, compares the split route against every
 * feasible single-pool execution, and builds one atomic Op 0 transaction carrying the emission and
 * singleton data inputs.
 */
object LD2Routes {

  /** Maximum number of distinct V2 pools considered or composed in a single atomic public swap. */
  final val MaxPools: Int = 4

  /** Number of equal input chunks used by the greedy split allocator. */
  private val AllocationChunks: Int = 32

  /** One routed leg inside a public swap: exact input and expected output for one pool box. */
  final case class Leg(pool: LD2Swaps.Pool, in: Long, out: Long)

  /**
   * Select the highest-output exact-input public route across `pools` for `amount` raw input units.
   * All `pools` must share the same native `(tokenX, tokenY)` orientation. Ties prefer fewer legs.
   */
  def select(pools: Vector[LD2Swaps.Pool], amount: Long, xIn: Boolean): Option[Vector[Leg]] = {
    require(pools.size <= MaxPools && amount > 0L, "Invalid V2 route size or amount")
    if (pools.isEmpty) return None
    val refX = pools.head.tokenX
    val refY = pools.head.tokenY
    require(pools.forall(p => p.tokenX == refX && p.tokenY == refY), "All routed pools must share one pair")

    val orderedPools = pools.sortBy(_.id.toString)

    val poolInputCaps = orderedPools.map { pool =>
      val availableOut = if (xIn) pool.reserves.realY else pool.reserves.realX
      if (availableOut <= 0L) 0L
      else if (pool.isFullRange) Long.MaxValue
      else pool.reserves.swapFor(availableOut, xIn, pool.publicFeeNum, pool.paidOutBps(settle = false))
        .fold(Long.MaxValue)(_.amountIn)
    }

    val chunkSize     = (amount - 1L) / AllocationChunks + 1L
    var currentLegs   = orderedPools.map(Leg(_, in = 0L, out = 0L))
    var remainingIn   = amount
    var remainingIter = AllocationChunks + orderedPools.size

    while (remainingIn > 0L && remainingIter > 0) {
      val marginalOffers = currentLegs.zipWithIndex.flatMap { case (leg, poolIdx) =>
        val stepSize = math.min(math.min(chunkSize, remainingIn), poolInputCaps(poolIdx) - leg.in)
        if (stepSize <= 0L) {
          None
        } else {
          leg.pool.quote(leg.in + stepSize, xIn, settle = false)
            .filter(_.amountOut >= leg.out)
            .map { quote =>
              val marginalRate = BigDecimal(quote.amountOut - leg.out) / stepSize
              (poolIdx, stepSize, quote.amountOut, marginalRate)
            }
        }
      }

      if (marginalOffers.isEmpty) {
        remainingIter = 0
      } else {
        val (bestIdx, stepSize, nextOut, _) = marginalOffers.maxBy { case (idx, _, _, rate) => (rate, -idx) }
        val updatedLeg = currentLegs(bestIdx).copy(in = currentLegs(bestIdx).in + stepSize, out = nextOut)
        currentLegs = currentLegs.updated(bestIdx, updatedLeg)
        remainingIn -= stepSize
        remainingIter -= 1
      }
    }

    val splitCandidate = if (remainingIn == 0L) Some(currentLegs.filter(_.in > 0L)) else None
    val singlePoolCandidates = orderedPools.zip(poolInputCaps).flatMap { case (pool, inputCap) =>
      if (amount <= inputCap) pool.quote(amount, xIn, settle = false).map(q => Vector(Leg(pool, amount, q.amountOut)))
      else None
    }

    (splitCandidate.toVector ++ singlePoolCandidates)
      .filter(candidateLegs => total(candidateLegs).isValidLong)
      .sortBy(candidateLegs => (-total(candidateLegs), candidateLegs.size))
      .headOption
  }

  /** Sum of raw output units across all legs of a route. */
  def total(legs: Seq[Leg]): BigInt =
    legs.foldLeft(BigInt(0))((sum, leg) => sum + leg.out)

  /**
   * Build one atomic unsigned public-swap transaction executing every leg in `legs`.
   *
   * Pool successors occupy outputs `0 .. legs.size - 1`, followed by one combined trader payout
   * output at index `legs.size`. `[emissionBox, singletonBox]` are attached as data inputs 0 and 1.
   */
  def build(ctx: BlockchainContext,
            legs: Vector[Leg],
            xIn: Boolean,
            funding: Seq[InputUTXO],
            emissionBox: InputUTXO,
            singletonBox: InputUTXO,
            change: Address): UnsignedTransaction = {
    require(legs.nonEmpty, "Public route must contain at least one leg")
    if (legs.size == 1) {
      val singleLeg = legs.head
      return LD2Swaps.direct(
        ctx, singleLeg.pool, singleLeg.in, xIn, singleLeg.out, funding, emissionBox, singletonBox, change, change
      ).get
    }

    val totalOutput  = total(legs).toLong
    val outToken     = if (xIn) Some(legs.head.pool.tokenY) else legs.head.pool.tokenX
    val payoutErg    = if (outToken.isDefined) Parameters.MinFee else math.max(Parameters.MinFee, totalOutput)
    val payoutTokens = outToken.map(id => Token(id, totalOutput)).toSeq
    val payoutBox    = UTXO(Contract.fromAddress(change), payoutErg, payoutTokens)

    val swapPlans = legs.zipWithIndex.map { case (leg, outputIdx) =>
      leg.pool.publicSwap(
        amount = leg.in,
        xIn = xIn,
        minOut = leg.out,
        successor = outputIdx,
        emissionDataIdx = 0,
        singletonDataIdx = 1
      ).get
    }

    TxBuilder(ctx)
      .setInputs((swapPlans.map(_.input) ++ funding): _*)
      .setDataInputs(emissionBox, singletonBox)
      .setOutputs((swapPlans.map(_.successor) :+ payoutBox): _*)
      .buildTx(Parameters.MinFee, change)
  }
}
