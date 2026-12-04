package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, Parameters, UnsignedTransaction}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/** Bounded exact-input selection. Each position appears once in the unsigned transaction. */
object LD2Routes {
  final val MaxPools = 4
  private val Chunks = 32

  final case class Leg(pool: LD2Swaps.Pool, in: Long, out: Long)

  def select(pools: Vector[LD2Swaps.Pool], amount: Long, xIn: Boolean): Option[Vector[Leg]] = {
    require(pools.size <= MaxPools && amount > 0L, "Invalid V2 route size or amount")
    val ordered = pools.sortBy(_.input.tokens.head.id.toString)
    val limits = ordered.map { pool =>
      val reserveOut = if (xIn) pool.reserves.realY else pool.reserves.realX
      // A CL leg stops at its real reserve edge. Amounts above that buy no extra output.
      if (pool.reserves.virtualX == 0) Long.MaxValue
      else pool.reserves.swapFor(reserveOut, xIn, pool.policy.head, pool.policy(2)).fold(Long.MaxValue)(_.amountIn)
    }
    val step = (amount - 1L) / Chunks + 1L
    var legs = ordered.map(Leg(_, 0L, 0L))
    var left = amount
    var remainingSteps = Chunks + ordered.size
    while (left > 0L && remainingSteps > 0) {
      val offers = legs.zipWithIndex.flatMap { case (leg, index) =>
        val size = math.min(math.min(step, left), limits(index) - leg.in)
        if (size <= 0L) None
        else leg.pool.quote(leg.in + size, xIn).filter(_.amountOut >= leg.out)
          .map(q => (index, size, q.amountOut, BigDecimal(q.amountOut - leg.out) / size))
      }
      if (offers.isEmpty) remainingSteps = 0
      else {
        val (index, size, out, _) = offers.maxBy { case (i, _, _, gain) => (gain, -i) }
        legs = legs.updated(index, legs(index).copy(in = legs(index).in + size, out = out))
        left -= size
        remainingSteps -= 1
      }
    }
    val split = if (left == 0L) Some(legs.filter(_.in > 0L)) else None
    val single = ordered.zip(limits).flatMap { case (pool, limit) =>
      if (amount <= limit) pool.quote(amount, xIn).map(q => Vector(Leg(pool, amount, q.amountOut))) else None
    }
    (split.toVector ++ single).filter(legs => total(legs).isValidLong).sortBy(legs => (-total(legs), legs.size)).headOption
  }

  def total(legs: Seq[Leg]): BigInt = legs.foldLeft(BigInt(0))((sum, leg) => sum + leg.out)

  def build(ctx: BlockchainContext, legs: Vector[Leg], xIn: Boolean, funding: Seq[InputUTXO],
            change: Address): UnsignedTransaction = {
    if (legs.size == 1) {
      val leg = legs.head
      return LD2Swaps.direct(ctx, leg.pool, leg.in, xIn, leg.out, funding, change, change).get
    }
    val output = total(legs).toLong
    val payout = UTXO(Contract.fromAddress(change), if (xIn) Parameters.MinFee else math.max(Parameters.MinFee, output),
      if (xIn) Seq(Token(legs.head.pool.tokenY, output)) else Seq.empty)
    val parts = legs.zipWithIndex.map { case (leg, index) =>
      leg.pool.publicSwap(ctx.getHeight, leg.in, xIn, leg.out, index).get
    }
    TxBuilder(ctx).setInputs((parts.map(_.input) ++ funding): _*)
      .setOutputs((parts.map(_.successor) :+ payout): _*).buildTx(Parameters.MinFee, change)
  }
}
