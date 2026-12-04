package contracts.specs.lithosdex

import lfsm.ScriptGenerator
import lithosdex.LDHelpers
import lithosdex.v2.LD2Contracts
import lithosdex.v2.LD2SwapMath.{Reserves, Surge, Swap => SwapQuote}
import org.ergoplatform.ErgoLikeTransactionSerializer
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.impl.SignedTransactionImpl
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

object LD2PoolPublicSwapSpec {
  import LithosDexSpecBase.tokenY

  final case class Scripts(guard: Contract, swap: Contract)

  val hubNft: ErgoId = ErgoId.create("10" * 32)
  val hubProvisionToken: ErgoId = ErgoId.create("11" * 32)
  private val hubVaultNft = ErgoId.create("14" * 32)

  private def hubContracts(network: NetworkType): LD2Contracts.Hub =
    new LD2Contracts.Hub(hubNft, hubVaultNft, hubProvisionToken, tokenY, network)

  def hubScripts(ctx: BlockchainContext): Scripts = {
    val pool = hubContracts(ctx.getNetworkType).pool
    Scripts(pool.guard, pool.publicSwap)
  }

  def clScripts(ctx: BlockchainContext): Scripts = {
    val hub = hubContracts(ctx.getNetworkType)
    val pool = new LD2Contracts.CL(tokenY, ctx.getNetworkType, Some(hub.settlementFamily)).pool
    Scripts(pool.guard, pool.publicSwap)
  }
}

class LD2PoolPublicSwapSpec extends AnyPropSpec with LithosDexSpecBase {
  import LD2PoolPublicSwapSpec.{clScripts, hubNft, hubProvisionToken, hubScripts}
  import LithosDexSpecBase.tokenY

  private val policy = Array(9955L, 9955L, 15L, 150L, 7500L, 6000L, 0L, 200L, 500L)
  private val supply = 1000000L
  private val rent = 2L * Parameters.OneErg

  private def longs(values: Array[Long]) = ErgoValue.of(Colls.fromArray(values), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)

  private case class State(reserves: Reserves,
                           pendingX: Long = 0L,
                           pendingY: Long = 0L,
                           rentBuffer: Long = rent,
                           accX: BigInt = 0,
                           accY: BigInt = 0,
                           session: Array[Long] = Array(0L, 0L, 0L),
                           producerHash: Array[Byte] = Array.emptyByteArray,
                           feePolicy: Array[Long] = policy,
                           extraRegister: Seq[ErgoValue[_]] = Seq.empty) {

    def box(guard: Contract): UTXO = UTXO(guard, reserves.realX + pendingX + rentBuffer,
      tokens = Seq(Token(hubNft, 1L), Token(tokenY, reserves.realY + pendingY), Token(hubProvisionToken, 100L)),
      registers = Seq(ErgoValue.of(LDHelpers.LOCKED_LP - supply), longs(feePolicy),
        longs(Array(pendingX, pendingY, rentBuffer)),
        ErgoValue.pairOf(ErgoValue.of(accX.bigInteger), ErgoValue.of(accY.bigInteger)),
        ErgoValue.pairOf(longs(session), bytes(producerHash))) ++ extraRegister)

    def swap(xIn: Boolean, amount: Long = 1000000000L, withSurge: Boolean = true): State = {
      val surge = if (withSurge) Some(Surge(feePolicy(6), feePolicy(7), feePolicy(8))) else None
      val quote = reserves.swap(amount, xIn, feePolicy(0), feePolicy(2), surge).get
      copy(reserves = quote.reserves, pendingX = pendingX + quote.feeX, pendingY = pendingY + quote.feeY,
        accX = accX + quote.feeX * LDHelpers.SCALE / supply, accY = accY + quote.feeY * LDHelpers.SCALE / supply)
    }
  }

  property("Hub public surge leaves small swaps on the base fee and charges configured larger swaps") {
    withCtx { ctx =>
      val state = initial.copy(feePolicy = policy.updated(6, 1000L))
      val amount = 10L * Parameters.OneErg
      state.swap(xIn = true).reserves shouldBe initial.swap(xIn = true).reserves
      val next = state.swap(xIn = true, amount)
      val unsurcharged = state.swap(xIn = true, amount, withSurge = false)
      next.reserves.realY should be > unsurcharged.reserves.realY
      def funded(out: State) = {
        val scripts = hubScripts(ctx)
        val trader = miner(ctx)
        val extra = fundingInput(ctx, trader, 30L * Parameters.OneErg)
        val pool = v2Input(ctx, state.box(scripts.guard), scripts.swap, 2, 0)
        build(ctx, Seq(extra, pool), Seq(out.box(scripts.guard)), trader.getAddress)
      }
      accepts(miner(ctx), funded(next))
      rejectsAtSigning(miner(ctx), funded(unsurcharged))
    }
  }

  private val initial = State(Reserves(100000000000L, 200000000000L, 0, 0),
    pendingX = 30L, pendingY = 40L, accX = 11, accY = 22)

  private def v2Input(ctx: BlockchainContext, box: UTXO, logic: Contract, input: Int, output: Int, op: Byte = 0): InputUTXO =
    inputAt(box, ctx, input)
      .withCtxVar(0.toByte, ErgoValue.of(op))
      .withCtxVar(1.toByte, ErgoValue.of(output))
      .withCtxVar(64.toByte, bytes(logic.valueBytes))

  private def tx(ctx: BlockchainContext,
                 before: State,
                 after: State,
                 outputIndex: Int = 1,
                 op: Byte = 0,
                 logic: Option[Contract] = None): UnsignedTransaction = {
    val scripts = hubScripts(ctx)
    val user = miner(ctx)
    val funding = UTXO(contractOf(user), 10L * Parameters.OneErg,
      tokens = Seq(Token(tokenY, 2000000000L)))
    val pool = v2Input(ctx, before.box(scripts.guard), logic.getOrElse(scripts.swap), 2, outputIndex, op)
    // The guard runs in slot 1, alongside an ordinary payment in slot 0.
    build(ctx, Seq(inputAt(funding, ctx, 0), pool),
      Seq(UTXO(contractOf(user), Parameters.MinFee), after.box(scripts.guard)), user.getAddress)
  }

  property("Op 0 signs swaps in both directions with the successor at a nonzero index") {
    withCtx { ctx =>
      for (xIn <- Seq(true, false)) accepts(miner(ctx), tx(ctx, initial, initial.swap(xIn)))
    }
  }

  property("Hub Op 0 preserves the session and fee accounting on a same-height closed successor") {
    withCtx { ctx =>
      val old = initial.copy(session = Array(ctx.getHeight.toLong - 1L, 2L, 9L), producerHash = Array.fill(32)(1.toByte))
      accepts(miner(ctx), tx(ctx, old, old.swap(xIn = true)))
      val closed = old.copy(session = Array(ctx.getHeight.toLong, 2L, 9L))
      val next = closed.swap(xIn = true)
      accepts(miner(ctx), tx(ctx, closed, next))
      rejectsAtSigning(miner(ctx), tx(ctx, closed, next.copy(session = old.session)))
      rejectsAtSigning(miner(ctx), tx(ctx, closed, next.copy(producerHash = Array.fill(32)(2.toByte))))
      rejectsAtSigning(miner(ctx), tx(ctx, closed, next.copy(pendingX = next.pendingX - 1L)))
      val active = closed.copy(session = Array(ctx.getHeight.toLong, 1L, 9L))
      rejectsAtSigning(miner(ctx), tx(ctx, active, active.swap(xIn = true)))
      val future = closed.copy(session = Array(ctx.getHeight.toLong + 1L, 2L, 9L))
      rejectsAtSigning(miner(ctx), tx(ctx, future, future.swap(xIn = true)))
    }
  }

  property("Op 0 rejects pending, accumulator, reserve, rent buffer and register mutations") {
    withCtx { ctx =>
      val next = initial.swap(xIn = true)
      val badSuccessors = Seq(
        next.copy(pendingX = next.pendingX - 1L, reserves = next.reserves.copy(realX = next.reserves.realX + 1L)),
        next.copy(accY = next.accY + 1),
        next.copy(reserves = next.reserves.copy(realY = next.reserves.realY - 1L)),
        next.copy(rentBuffer = next.rentBuffer - 1L, reserves = next.reserves.copy(realX = next.reserves.realX + 1L)),
        next.copy(extraRegister = Seq(ErgoValue.of(1L))))
      badSuccessors.foreach(bad => rejectsAtSigning(miner(ctx), tx(ctx, initial, bad)))
    }
  }

  property("The guard rejects a mismatched successor and foreign logic for every operation pin") {
    withCtx { ctx =>
      val next = initial.swap(xIn = true)
      val scripts = hubScripts(ctx)
      rejectsAtSigning(miner(ctx), tx(ctx, initial, next, outputIndex = 0))
      val foreignLogic = ScriptGenerator.mkSigTrue(ctx)
      rejectsAtSigning(miner(ctx), tx(ctx, initial, next, logic = Some(foreignLogic)))
      (1 to 5).foreach(op => rejectsAtSigning(miner(ctx), tx(ctx, initial, next, op = op.toByte, logic = Some(foreignLogic))))
      rejectsAtSigning(miner(ctx), tx(ctx, initial, next, op = 6.toByte))
    }
  }

  private val clPolicy = Array(9925L, 9970L, 15L, 7500L, 6000L, 50000000L)

  private case class Position(id: ErgoId,
                              reserves: Reserves,
                              pendingX: Long = 0L,
                              pendingY: Long = 0L,
                              session: Array[Long] = Array(0L, 0L, 0L),
                              producerHash: Array[Byte] = Array.emptyByteArray) {
    def box(guard: Contract): UTXO = {
      val litBalance = reserves.realY + pendingY
      val tokens = if (litBalance == 0L) Seq(Token(id, 2L)) else Seq(Token(id, 2L), Token(tokenY, litBalance))
      UTXO(guard, reserves.realX + pendingX + rent, tokens = tokens,
        registers = Seq(longs(clPolicy),
          ErgoValue.pairOf(ErgoValue.of(reserves.virtualX.bigInteger), ErgoValue.of(reserves.virtualY.bigInteger)),
          longs(Array(pendingX, pendingY, rent)), longs(session), bytes(producerHash)))
    }

    def settled(quote: SwapQuote): Position = copy(reserves = quote.reserves,
      pendingX = pendingX + quote.feeX, pendingY = pendingY + quote.feeY)

    def swap(amount: Long, xIn: Boolean): Position = settled(reserves.swap(amount, xIn, clPolicy(0), clPolicy(2)).get)
  }

  private def traderFunds(ctx: BlockchainContext, prover: ErgoProver): InputUTXO =
    inputAt(UTXO(contractOf(prover), 10L * Parameters.OneErg, tokens = Seq(Token(tokenY, 10000000000L))), ctx, 4)

  property("CL Op 0 signs into and out of a single-sided range with no LIT token entry") {
    withCtx { ctx =>
      val cl = clScripts(ctx)
      val trader = miner(ctx)
      val position = Position(ErgoId.create("12" * 32), Reserves(2000000000L, 1000000000L, 3000000000L, 6000000000L))
      val toEdge = position.reserves.swapFor(position.reserves.realY, xIn = true, clPolicy(0), clPolicy(2)).get
      val edge = position.settled(toEdge)
      edge.reserves.realY shouldBe 0L
      edge.pendingY shouldBe 0L
      val nearEdgeQuote = position.reserves.swapFor(position.reserves.realY - 1L, xIn = true, clPolicy(0), clPolicy(2)).get
      val nearEdge = position.settled(nearEdgeQuote)
      nearEdge.reserves.realY shouldBe 0L
      nearEdge.pendingY shouldBe 1L

      for ((before, after) <- Seq(position -> edge, position -> nearEdge, edge -> edge.swap(100000000L, xIn = false))) {
        val input = v2Input(ctx, before.box(cl.guard), cl.swap, 2, 0)
        accepts(trader, build(ctx, Seq(traderFunds(ctx, trader), input), Seq(after.box(cl.guard)), trader.getAddress))
      }
    }
  }

  property("CL Op 0 trades a closed position at its public tier and preserves its fees and session") {
    withCtx { ctx =>
      val cl = clScripts(ctx)
      val trader = miner(ctx)
      val closed = Position(ErgoId.create("12" * 32),
        Reserves(2000000000L, 1000000000L, 3000000000L, 6000000000L),
        pendingX = 123L, pendingY = 456L, session = Array(ctx.getHeight.toLong, 2L, 100L),
        producerHash = Array.fill(32)(1.toByte))
      def swap(before: Position, after: Position): UnsignedTransaction = {
        val input = v2Input(ctx, before.box(cl.guard), cl.swap, 2, 0)
        build(ctx, Seq(traderFunds(ctx, trader), input), Seq(after.box(cl.guard)), trader.getAddress)
      }
      val next = closed.swap(Parameters.OneErg, xIn = true)
      accepts(trader, swap(closed, next))
      rejectsAtSigning(trader, swap(closed, next.copy(pendingY = next.pendingY - 1L)))
      rejectsAtSigning(trader, swap(closed, next.copy(session = Array(0L, 0L, 0L))))
      val active = closed.copy(session = closed.session.updated(1, 1L))
      rejectsAtSigning(trader, swap(active, active.swap(Parameters.OneErg, xIn = true)))
    }
  }

  property("The legacy pool at slot 0 composes atomically with the hub and two CL positions in both directions") {
    withCtx { ctx =>
      val hub = hubScripts(ctx)
      val cl = clScripts(ctx)
      val trader = miner(ctx)
      val amount = Parameters.OneErg
      val positions = Seq(
        Position(ErgoId.create("12" * 32), Reserves(20000000000L, 40000000000L, 30000000000L, 60000000000L)),
        Position(ErgoId.create("13" * 32), Reserves(30000000000L, 60000000000L, 60000000000L, 120000000000L)))

      for (xIn <- Seq(true, false)) {
        val legacyIn = poolInput(ctx, poolUTXO(ctx, genesis), LDHelpers.POOL_SWAP)
        val legacyOut = poolUTXO(ctx, afterSwap(genesis, amount, xIn))
        val hubIn = v2Input(ctx, initial.box(hub.guard), hub.swap, 1, 3)
        val hubOut = initial.swap(xIn).box(hub.guard)
        val clIns = positions.zipWithIndex.map { case (position, index) =>
          v2Input(ctx, position.box(cl.guard), cl.swap, 2 + index, 2 - index)
        }
        val clOuts = positions.reverse.map(_.swap(amount, xIn).box(cl.guard))
        val inputs = Seq(legacyIn, hubIn) ++ clIns :+ traderFunds(ctx, trader)
        val outputs = Seq(legacyOut) ++ clOuts :+ hubOut
        val unsigned = build(ctx, inputs, outputs, trader.getAddress)
        val start = System.nanoTime()
        val signed = accepts(trader, unsigned)
        val elapsedMs = (System.nanoTime() - start) / 1000000.0
        val serializedBytes = ErgoLikeTransactionSerializer.toBytes(signed.asInstanceOf[SignedTransactionImpl].getTx).length
        info(f"xIn=$xIn cost=${signed.getCost} bytes=$serializedBytes signMs=$elapsedMs%.2f")
        // Both CL guards have the same tree; swapping their successors must still fail at signing.
        val wrongOutputs = Seq(legacyOut) ++ clOuts.reverse :+ hubOut
        rejectsAtSigning(trader, build(ctx, inputs, wrongOutputs, trader.getAddress))
      }
    }
  }
}
