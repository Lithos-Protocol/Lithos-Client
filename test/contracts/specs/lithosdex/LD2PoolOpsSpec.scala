package contracts.specs.lithosdex

import lithosdex.v2.LD2Scripts
import lithosdex.v2.LD2Scripts.{OpPublicSwap, OpRefresh, OpSettle}
import lithosdex.v2.LD2SwapMath.Reserves
import org.ergoplatform.appkit._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{InputUTXO, Token, UTXO}

/** Public swaps, settlement legs and refresh on the shared full-range and CL templates. */
class LD2PoolOpsSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val payoutValue = 1000000L

  private case class Block(ctx: BlockchainContext) {
    val lender: ErgoProver = miner(ctx)
    val outsider: ErgoProver = proverWith(ctx, otherSecret)
    val trader: ErgoProver = proverWith(ctx, funderSecret)
    val emission: InputUTXO = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32)
    def singletonData(excluded: Seq[Array[Byte]] = Seq.empty): InputUTXO =
      inputAt(singletonStandIn(ctx, excluded), ctx, 0, "71" * 32)
    def funding(value: Long, tokens: Seq[Token] = Seq.empty): InputUTXO =
      inputAt(UTXO(contractOf(trader), value, tokens), ctx, 0, "73" * 32)
    def paid(value: Long, tokens: Seq[Token] = Seq.empty): UTXO = UTXO(contractOf(trader), value, tokens)
  }

  private def hubErgLit = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0))
  private def hubLitA = FullRange(LitA, Reserves(200L * erg, 50L * erg, 0, 0))
  private def clErgLit = Position(ErgLit, Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg)))

  // ─── Op 0: public swap ─────────────────────────────────────────────────────────────────

  /**
   * A public swap at index 0 with the emission box and singleton as data inputs 0 and 1, and any
   * queue boxes after them, which the swap proves in CTX(5).
   */
  private def publicSwap(b: Block, before: UTXO, after: UTXO, ops: LD2Scripts.PoolOps, payout: UTXO,
                         funding: InputUTXO, minedBy: ErgoProver,
                         data: Seq[InputUTXO] = Seq.empty): UnsignedTransaction = {
    val dataInputs = if (data.nonEmpty) data else Seq(b.emission, b.singletonData())
    val pool = poolInput(b.ctx, before, ops, OpPublicSwap, 0, 0)
      .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
      .withCtxVar(5.toByte, queueVar((2 until dataInputs.size): _*))
    buildMined(b.ctx, minedBy, Seq(pool, funding), Seq(after, payout), b.trader.getAddress, dataInputs)
  }

  private def hubSwap(b: Block, minedBy: ErgoProver, data: Seq[InputUTXO] = Seq.empty,
                      tweak: FullRange => FullRange = identity): UnsignedTransaction = {
    val pool = hubErgLit
    val (next, out) = pool.swapped(erg, xIn = true, HubPolicy(0), HubPolicy(2))
    publicSwap(b, pool.box(b.ctx), tweak(next).box(b.ctx), v2(b.ctx).fullRange,
      b.paid(payoutValue, Seq(Token(litId, out))), b.funding(2L * erg), minedBy, data)
  }

  property("A public swap runs outside Lithos blocks at the public fee and pays out exactly its paid-out fee") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.trader, hubSwap(b, b.outsider))
    }
  }

  property("A public swap is refused in a Lithos block") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.trader, hubSwap(b, b.lender))
    }
  }

  property("A lender key on the exclusion list counts as a normal block") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.trader, hubSwap(b, b.lender, Seq(b.emission, b.singletonData(Seq(entryOf(b.lender))))))
    }
  }

  property("A public swap mined by a lender waiting in the queue's first five fails, unless excluded") {
    withCtx { ctx =>
      val b = Block(ctx)
      val queued = (0 until 6).map(i => proverWith(ctx, java.math.BigInteger.valueOf(6100L + i)))
      def data(length: Int, proven: Seq[Int], excluded: Seq[Array[Byte]] = Seq.empty): Seq[InputUTXO] =
        Seq(inputAt(emissionBox(ctx, Seq(entryOf(b.lender)), tail = length.toLong), ctx, 0, "72" * 32),
          b.singletonData(excluded)) ++
          proven.map(p => inputAt(queueBox(ctx, queued(p), p.toLong), ctx, p, "7f" * 32))
      val window = 0 until 5
      accepts(b.trader, hubSwap(b, b.outsider, data(6, window)))
      rejectsAtSigning(b.trader, hubSwap(b, queued(4), data(6, window)))
      accepts(b.trader, hubSwap(b, queued(4), data(6, window, Seq(entryOf(queued(4))))))
      // The sixth activates no earlier than the next block, so it may mine a public swap now.
      accepts(b.trader, hubSwap(b, queued(5), data(6, window)))
      // The whole window, in order, and only from the real queue token.
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, data(6, 0 until 4)))
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, data(6, Seq(1, 0, 2, 3, 4))))
      val forged = data(6, window).updated(6, inputAt(queueBox(ctx, queued(4), 4L, tokenA), ctx, 4, "7f" * 32))
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, forged))
      // A queue of two proves two boxes.
      rejectsAtSigning(b.trader, hubSwap(b, queued(1), data(2, 0 until 2)))
      accepts(b.trader, hubSwap(b, b.outsider, data(2, 0 until 2)))
    }
  }

  property("Detection reads only the authentic emission box and singleton") {
    withCtx { ctx =>
      val b = Block(ctx)
      val fakeEmission = inputAt(emissionBox(ctx, Seq.empty, tokenA), ctx, 0, "74" * 32)
      rejectsAtSigning(b.trader, hubSwap(b, b.lender, Seq(fakeEmission, b.singletonData())))
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, Seq(fakeEmission, b.singletonData())))
      val fakeSingleton = inputAt(singletonStandIn(ctx, Seq(entryOf(b.lender)), tokenA), ctx, 0, "75" * 32)
      rejectsAtSigning(b.trader, hubSwap(b, b.lender, Seq(b.emission, fakeSingleton)))
    }
  }

  property("A public swap must pay out exactly its paid-out fee and advance the accumulators by it") {
    withCtx { ctx =>
      val b = Block(ctx)
      // One unit moved from pending to reserves keeps every balance and underpays the fee.
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, tweak = next =>
        next.copy(pendingX = next.pendingX - 1, reserves = next.reserves.copy(realX = next.reserves.realX + 1))))
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, tweak = next => next.copy(accX = next.accX + 1)))
      rejectsAtSigning(b.trader, hubSwap(b, b.outsider, tweak = next => next.copy(policy = Array(9900L, 9955L, 0L, 15L))))
    }
  }

  property("A public swap cannot take more than the curve allows at the public fee") {
    withCtx { ctx =>
      val b = Block(ctx)
      val pool = hubErgLit
      val (next, out) = pool.swapped(erg, xIn = true, HubPolicy(0), HubPolicy(2))
      val greedy = next.copy(reserves = next.reserves.copy(realY = next.reserves.realY - 1))
      rejectsAtSigning(b.trader, publicSwap(b, pool.box(ctx), greedy.box(ctx), v2(ctx).fullRange,
        b.paid(payoutValue, Seq(Token(litId, out + 1))), b.funding(2L * erg), b.outsider))
    }
  }

  property("A token/token pool swaps both tokens and holds exactly its rent buffer in ERG") {
    withCtx { ctx =>
      val b = Block(ctx)
      val pool = hubLitA
      val (next, out) = pool.swapped(erg, xIn = false, HubPolicy(0), HubPolicy(2))
      val funding = b.funding(erg, Seq(Token(tokenA, erg)))
      val payout = b.paid(payoutValue, Seq(Token(litId, out)))
      accepts(b.trader, publicSwap(b, pool.box(ctx), next.box(ctx), v2(ctx).fullRange, payout, funding, b.outsider))
      rejectsAtSigning(b.trader, publicSwap(b, pool.box(ctx), next.copy(rentBuffer = Rent + 1).box(ctx),
        v2(ctx).fullRange, payout, funding, b.outsider))
      rejectsAtSigning(b.trader, publicSwap(b, pool.box(ctx), next.box(ctx).addValue(1L),
        v2(ctx).fullRange, payout, funding, b.outsider))
    }
  }

  property("A CL position swaps on its shifted curve and keeps only X and Y beside its token") {
    withCtx { ctx =>
      val b = Block(ctx)
      val position = clErgLit
      val (next, out) = position.swapped(erg, xIn = true, ClPolicy(0))
      val payout = b.paid(payoutValue, Seq(Token(litId, out)))
      accepts(b.trader, publicSwap(b, position.box(ctx), next.box(ctx), v2(ctx).cl, payout, b.funding(2L * erg), b.outsider))
      rejectsAtSigning(b.trader, publicSwap(b, position.box(ctx), next.box(ctx), v2(ctx).cl, payout,
        b.funding(2L * erg), b.lender))

      val padded = next.box(ctx).copy(tokens = next.box(ctx).tokens :+ Token(tokenA, 1L))
      rejectsAtSigning(b.trader, publicSwap(b, position.box(ctx), padded, v2(ctx).cl, payout,
        b.funding(2L * erg, Seq(Token(tokenA, 1L))), b.outsider))
    }
  }

  // ─── Op 1: settlement leg ──────────────────────────────────────────────────────────────

  /** A settlement leg at input 1, beside the stand-in singleton at input 0. */
  private def settleLeg(b: Block, before: UTXO, after: UTXO, ops: LD2Scripts.PoolOps, terms: Seq[Long],
                        payout: UTXO, funding: InputUTXO, singletonOp: Byte = 0,
                        singletonNft: ErgoId = settlementNft): UnsignedTransaction = {
    val singleton = singletonInput(b.ctx, 0, singletonOp, singletonNft)
    val pool = poolInput(b.ctx, before, ops, OpSettle, 1, 1)
      .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(4.toByte, longs(terms: _*))
    buildMined(b.ctx, b.lender, Seq(singleton, pool, funding), Seq(singleton.toUTXO, after, payout), b.trader.getAddress)
  }

  private def hubLeg(b: Block, extra: (Long, Long) = (0L, 0L), compound: (Long, Long) = (0L, 0L),
                     declared: Long => Long = identity, singletonOp: Byte = 0,
                     singletonNft: ErgoId = settlementNft): UnsignedTransaction = {
    val pool = hubErgLit
    val (next, out) = pool.swapped(erg, xIn = true, HubPolicy(1), HubPolicy(3), extra, compound)
    val lit = extra._2 + compound._2
    val funding = b.funding(3L * erg + extra._1 + compound._1, if (lit > 0) Seq(Token(litId, lit)) else Seq.empty)
    settleLeg(b, pool.box(ctx = b.ctx), next.box(b.ctx), v2(b.ctx).fullRange,
      Seq(1L, erg, declared(out), compound._1, compound._2),
      b.paid(payoutValue, Seq(Token(litId, out))), funding, singletonOp, singletonNft)
  }

  /** The post-swap real reserves of the standard hub leg, for sizing a proportional deposit. */
  private def hubPostSwap: Reserves = hubErgLit.reserves.swap(erg, xIn = true, HubPolicy(1), HubPolicy(3)).get.reserves

  property("A settlement leg trades at the protected fee beside the singleton's settlement op") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.trader, hubLeg(b))
    }
  }

  property("A settlement leg needs the singleton spent under its settlement op") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.trader, hubLeg(b, singletonOp = 1))
      rejectsAtSigning(b.trader, hubLeg(b, singletonNft = tokenA))
    }
  }

  property("A settlement leg's real reserve deltas must match its declared terms and exact curve output") {
    withCtx { ctx =>
      val b = Block(ctx)
      rejectsAtSigning(b.trader, hubLeg(b, declared = _ - 1))
      rejectsAtSigning(b.trader, hubLeg(b, declared = _ + 1))
      // Under-taking by 1 raw unit (reserves matching the lower output) cannot skim output into the pool.
      val pool = hubErgLit
      val quote = pool.reserves.swap(erg, xIn = true, HubPolicy(1), HubPolicy(3)).get
      val underOut = quote.amountOut - 1L
      val underNext = pool.copy(
        reserves = Reserves(quote.reserves.realX, pool.reserves.realY - underOut - quote.feeY, 0, 0)
      ).advance(quote.feeX, quote.feeY)
      rejectsAtSigning(b.trader, settleLeg(b, pool.box(ctx), underNext.box(ctx), v2(ctx).fullRange,
        Seq(1L, erg, underOut, 0L, 0L), b.paid(payoutValue, Seq(Token(litId, underOut))), b.funding(3L * erg)))
    }
  }

  property("A settlement leg accepts deposits into pending, and the accumulators take all of it") {
    withCtx { ctx =>
      val b = Block(ctx)
      accepts(b.trader, hubLeg(b, extra = (erg / 100, 3L * erg / 100)))
    }
  }

  property("A compounding deposit must keep the post-swap price") {
    withCtx { ctx =>
      val b = Block(ctx)
      val post = hubPostSwap
      val depositX = erg
      val depositY = (BigInt(depositX) * post.realY / post.realX).toLong
      accepts(b.trader, hubLeg(b, compound = (depositX, depositY)))
      val otherY = 2L * erg
      val otherX = (BigInt(otherY) * post.realX / post.realY).toLong
      accepts(b.trader, hubLeg(b, compound = (otherX, otherY)))
      rejectsAtSigning(b.trader, hubLeg(b, compound = (depositX, depositY + 10)))
      rejectsAtSigning(b.trader, hubLeg(b, compound = (depositX, 0L)))
    }
  }

  property("A settlement leg may deposit without swapping") {
    withCtx { ctx =>
      val b = Block(ctx)
      val pool = hubErgLit
      val depositX = erg
      val depositY = (BigInt(depositX) * pool.reserves.realY / pool.reserves.realX).toLong
      val fee = erg / 100
      val next = pool.copy(reserves = pool.reserves.copy(realX = pool.reserves.realX + depositX,
        realY = pool.reserves.realY + depositY)).advance(fee, 0L)
      def deposit(terms: Seq[Long]) = settleLeg(b, pool.box(ctx), next.box(ctx), v2(ctx).fullRange, terms,
        b.paid(payoutValue), b.funding(3L * erg, Seq(Token(litId, depositY))))
      accepts(b.trader, deposit(Seq(0L, 0L, 0L, depositX, depositY)))
      rejectsAtSigning(b.trader, deposit(Seq(0L, 1L, 0L, depositX, depositY)))
      rejectsAtSigning(b.trader, deposit(Seq(0L, 0L, 0L, depositX, depositY - 1)))
    }
  }

  property("A CL settlement leg trades at the protected fee and takes a proportional deposit") {
    withCtx { ctx =>
      val b = Block(ctx)
      val position = clErgLit
      val quote = position.reserves.swap(erg, xIn = true, ClPolicy(1), ClPolicy(2)).get
      val shiftedX = BigInt(quote.reserves.realX) + position.reserves.virtualX
      val shiftedY = BigInt(quote.reserves.realY) + position.reserves.virtualY
      val depositX = erg / 10
      val depositY = (BigInt(depositX) * shiftedY / shiftedX).toLong
      val next = position.copy(
        reserves = quote.reserves.copy(realX = quote.reserves.realX + depositX, realY = quote.reserves.realY + depositY),
        pendingX = quote.feeX, pendingY = quote.feeY)
      val funding = b.funding(3L * erg, Seq(Token(litId, depositY)))
      val payout = b.paid(payoutValue, Seq(Token(litId, quote.amountOut)))
      accepts(b.trader, settleLeg(b, position.box(ctx), next.box(ctx), v2(ctx).cl,
        Seq(1L, erg, quote.amountOut, depositX, depositY), payout, funding))
      rejectsAtSigning(b.trader, settleLeg(b, position.box(ctx), next.box(ctx), v2(ctx).cl,
        Seq(1L, erg, quote.amountOut, depositX, depositY), payout, funding, singletonOp = 1))
    }
  }

  // A position holding 1 raw LIT and no ERG at an extreme price (Vx = 1, Vy = 2^62): 1 nanoERG
  // empties it, and every larger input would pay the same 1 LIT.
  private val dustPosition = Position(ErgLit, Reserves(0L, 1L, BigInt(1), BigInt(1L << 62)))

  property("A CL settlement leg that empties a position takes exactly the least input that empties it (A)") {
    withCtx { ctx =>
      val b = Block(ctx)
      def drain(position: Position, amountIn: Long): UnsignedTransaction = {
        val quote = position.reserves.swap(amountIn, xIn = true, ClPolicy(1), ClPolicy(2)).get
        val out = position.reserves.realY
        assert(quote.amountOut == out, "the input empties the position")
        val next = position.copy(reserves = quote.reserves, pendingX = quote.feeX, pendingY = quote.feeY)
        settleLeg(b, position.box(ctx), next.box(ctx), v2(ctx).cl, Seq(1L, amountIn, out, 0L, 0L),
          b.paid(payoutValue, Seq(Token(litId, out))), b.funding(12L * erg))
      }
      def least(position: Position): Long =
        position.reserves.swapFor(position.reserves.realY, xIn = true, ClPolicy(1), ClPolicy(2)).get.amountIn
      assert(least(dustPosition) == 1L)
      accepts(b.trader, drain(dustPosition, 1L))
      // 10 ERG for the same 1 LIT would park an arb's surplus in a position the producer owns.
      rejectsAtSigning(b.trader, drain(dustPosition, 10L * erg))
      rejectsAtSigning(b.trader, drain(dustPosition, 2L))
      // A position near the market emptied at its range edge, the least input and one more.
      val shallow = Position(ErgLit, Reserves(10L * erg, 2L * erg, BigInt(30L * erg), BigInt(94L * erg)))
      accepts(b.trader, drain(shallow, least(shallow)))
      rejectsAtSigning(b.trader, drain(shallow, least(shallow) + 1))
    }
  }

  // ─── Op 3: refresh ─────────────────────────────────────────────────────────────────────

  property("Refresh renews a box older than 525,600 blocks and keeps every balance") {
    withCtx { ctx =>
      val b = Block(ctx)
      val height = ctx.getHeight + 600000
      val pool = hubErgLit.copy(pendingX = 5000L, pendingY = 7000L)
      def refresh(created: Int, next: FullRange, nextHeight: Int = height): UnsignedTransaction = {
        val old = poolInput(ctx, pool.box(ctx).setCreationHeight(created), v2(ctx).fullRange, OpRefresh, 0, 0)
        buildAt(ctx, height, Seq(old, b.funding(3L * erg)), Seq(next.box(ctx).setCreationHeight(nextHeight)),
          b.trader.getAddress)
      }
      val aged = height - 525601
      accepts(b.trader, refresh(aged, pool.copy(rentBuffer = Rent - 10000000L)))
      accepts(b.trader, refresh(aged, pool.copy(rentBuffer = Rent + erg)))
      rejectsAtSigning(b.trader, refresh(height - 525600, pool))
      rejectsAtSigning(b.trader, refresh(aged, pool.copy(rentBuffer = Rent - 10000001L)))
      rejectsAtSigning(b.trader, refresh(aged, pool.copy(pendingX = 4000L, reserves =
        pool.reserves.copy(realX = pool.reserves.realX + 1000L))))
      rejectsAtSigning(b.trader, refresh(aged, pool, nextHeight = height - 1000))
    }
  }
}
