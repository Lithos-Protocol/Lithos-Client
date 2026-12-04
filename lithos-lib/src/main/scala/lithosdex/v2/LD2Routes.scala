package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, Parameters, UnsignedTransaction}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Bounded exact-input public swap router across up to [[MaxPools]] LithosDex V2 pools/CL positions.
 *
 * Greedily allocates input chunks across candidate pools ordered by marginal output per raw input
 * unit, caps each CL position at its exact real-reserve edge, compares the split route against every
 * feasible single-pool execution, and builds one atomic unsigned transaction where each pool appears once.
 */
object LD2Routes {

  /** Maximum number of distinct V2 pools considered or composed in a single atomic swap. */
  final val MaxPools: Int = 4

  /** Number of equal input chunks used by the greedy split allocator. */
  private val AllocationChunks: Int = 32

  /** One routed leg inside a public swap: exact input and expected output for one pool box. */
  final case class Leg(pool: LD2Swaps.Pool, in: Long, out: Long)

  /**
   * Select the highest-output exact-input route across `pools` for `amount` raw input units.
   *
   * Ties in total output prefer fewer legs (lower transaction size and evaluator cost).
   */
  def select(pools: Vector[LD2Swaps.Pool], amount: Long, xIn: Boolean): Option[Vector[Leg]] = {
    require(pools.size <= MaxPools && amount > 0L, "Invalid V2 route size or amount")

    // Canonical token-ID ordering makes tie-breaking deterministic across clients and scans.
    val orderedPools = pools.sortBy(_.input.tokens.head.id.toString)

    // Precompute the exact-in cap where each CL position exhausts its real output reserve;
    // allocating input past that edge buys zero additional output.
    val poolInputCaps = orderedPools.map { pool =>
      val availableOut = if (xIn) pool.reserves.realY else pool.reserves.realX
      if (availableOut <= 0L) 0L
      else if (pool.reserves.virtualX == 0) Long.MaxValue
      else pool.reserves.swapFor(availableOut, xIn, pool.policy.head, pool.policy(2)).fold(Long.MaxValue)(_.amountIn)
    }

    val chunkSize     = (amount - 1L) / AllocationChunks + 1L
    var currentLegs   = orderedPools.map(Leg(_, in = 0L, out = 0L))
    var remainingIn   = amount
    var remainingIter = AllocationChunks + orderedPools.size

    // Greedily assign each chunk (or remaining headroom to a CL cap) to the pool with the highest marginal output.
    while (remainingIn > 0L && remainingIter > 0) {
      val marginalOffers = currentLegs.zipWithIndex.flatMap { case (leg, poolIdx) =>
        val stepSize = math.min(math.min(chunkSize, remainingIn), poolInputCaps(poolIdx) - leg.in)
        if (stepSize <= 0L) {
          None
        } else {
          leg.pool.quote(leg.in + stepSize, xIn)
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
      if (amount <= inputCap) pool.quote(amount, xIn).map(q => Vector(Leg(pool, amount, q.amountOut)))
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
   * Pool successors occupy outputs `0 .. legs.size - 1` (each bound via `CTX(1)`), followed by one
   * combined trader payout output at index `legs.size`.
   */
  def build(ctx: BlockchainContext,
            legs: Vector[Leg],
            xIn: Boolean,
            funding: Seq[InputUTXO],
            change: Address): UnsignedTransaction = {
    if (legs.size == 1) {
      val singleLeg = legs.head
      return LD2Swaps.direct(ctx, singleLeg.pool, singleLeg.in, xIn, singleLeg.out, funding, change, change).get
    }

    val totalOutput  = total(legs).toLong
    val payoutErg    = if (xIn) Parameters.MinFee else math.max(Parameters.MinFee, totalOutput)
    val payoutTokens = if (xIn) Seq(Token(legs.head.pool.tokenY, totalOutput)) else Seq.empty
    val payoutBox    = UTXO(Contract.fromAddress(change), payoutErg, payoutTokens)

    val swapPlans = legs.zipWithIndex.map { case (leg, outputIdx) =>
      leg.pool.publicSwap(ctx.getHeight, leg.in, xIn, leg.out, successor = outputIdx).get
    }

    TxBuilder(ctx)
      .setInputs((swapPlans.map(_.input) ++ funding): _*)
      .setOutputs((swapPlans.map(_.successor) :+ payoutBox): _*)
      .buildTx(Parameters.MinFee, change)
  }
}
