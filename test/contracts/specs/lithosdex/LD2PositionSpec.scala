package contracts.specs.lithosdex

import lithosdex.LDGenesisBuilder
import lithosdex.v2.LD2Scripts.OpAdmin
import lithosdex.v2.LD2SwapMath.Reserves
import org.ergoplatform.appkit._
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8

/** Minting a CL position of any pair, and the owner's four admin sub-operations. */
class LD2PositionSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val seed = Reserves(10L * erg, 20L * erg, BigInt(30L * erg), BigInt(60L * erg))
  private val rent = 100000000L

  private case class Owner(ctx: BlockchainContext) {
    val key: ErgoProver = proverWith(ctx, funderSecret)
    val other: ErgoProver = proverWith(ctx, otherSecret)
    def funding(value: Long = erg, tokens: Seq[Token] = Seq.empty, index: Int = 2): InputUTXO =
      inputAt(UTXO(contractOf(key), value, tokens), ctx, index, "73" * 32)
  }

  // ─── mint ──────────────────────────────────────────────────────────────────────────────

  private def request(o: Owner, policy: Array[Long] = ClPolicy, identity: Seq[Array[Byte]] = ErgLit.idBytes,
                      tokens: Seq[Token] = Seq(Token(litId, seed.realY)),
                      offsets: (BigInt, BigInt) = (seed.virtualX, seed.virtualY)): InputUTXO =
    inputAt(UTXO(v2(o.ctx).positionMint, seed.realX + rent, tokens, Seq(
      longs(policy: _*),
      ErgoValue.pairOf(number(offsets._1), number(offsets._2)),
      ErgoValue.of(rent),
      ErgoValue.pairOf(bytes(contractOf(o.key).propBytes), ErgoValue.of(o.key.getAddress.getSigmaBoolean)),
      ErgoValue.pairOf(bytes("LD2 position".getBytes(UTF_8)), bytes("ERG/LIT".getBytes(UTF_8))),
      byteColls(identity))), o.ctx, 0, "7d" * 32)

  private def mint(o: Owner, req: InputUTXO, position: Position): UnsignedTransaction =
    TxBuilder(o.ctx)
      .setInputs(req.withCtxVar(0.toByte, ErgoValue.of(0.toByte)), o.funding())
      .setOutputs(LDGenesisBuilder.nftBox(contractOf(o.key), req.id, "LD2 position", "ERG/LIT"), position.box(o.ctx))
      .buildTx(Parameters.MinFee, o.key.getAddress)

  property("A mint request issues the owner unit and a position holding its assets under the CL guard") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val req = request(o)
      val position = Position(ErgLit, seed, rentBuffer = rent, id = req.id)
      accepts(o.key, mint(o, req, position))
      rejectsAtSigning(o.key, mint(o, req, position.copy(policy = ClPolicy.updated(4, 5000L))))
      rejectsAtSigning(o.key, mint(o, req, position.copy(pendingX = 1L, reserves = seed.copy(realX = seed.realX - 1))))
    }
  }

  property("A malformed mint request can still be refunded") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val bad = request(o, policy = Array(9925L), identity = Seq(Array.emptyByteArray))
      val refund = TxBuilder(ctx).setInputs(bad.withCtxVar(0.toByte, ErgoValue.of(1.toByte)), o.funding())
        .setOutputs(UTXO(contractOf(o.key), seed.realX + rent, Seq(Token(litId, seed.realY))))
        .buildTx(Parameters.MinFee, o.key.getAddress)
      accepts(o.key, refund)
      rejectsAtSigning(o.key, mint(o, bad, Position(ErgLit, seed, rentBuffer = rent, policy = Array(9925L), id = bad.id)))
    }
  }

  property("A refund mints nothing and reads no mint register, whatever their types (H10-11)") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val req = request(o)
      def refund(in: InputUTXO, minted: Seq[Token] = Seq.empty) =
        TxBuilder(ctx).setInputs(in.withCtxVar(0.toByte, ErgoValue.of(1.toByte)), o.funding())
          .setOutputs(UTXO(contractOf(o.key), seed.realX + rent, Seq(Token(litId, seed.realY)) ++ minted))
          .buildTx(Parameters.MinFee, o.key.getAddress)
      accepts(o.key, refund(req))
      // Spent first, the request's ID is the one token the transaction may issue: a refund issuing
      // the position's units would skip every mint check.
      rejectsAtSigning(o.key, refund(req, Seq(Token(req.id, 3L))))
      rejectsAtSigning(o.key, refund(req, Seq(Token(req.id, 1L))))
      // Every mint register of the wrong type: the refund reads none of them.
      val mistyped = inputAt(UTXO(v2(ctx).positionMint, seed.realX + rent, Seq(Token(litId, seed.realY)), Seq(
        ErgoValue.of(7L), ErgoValue.of(3), longs(1L),
        ErgoValue.pairOf(bytes(contractOf(o.key).propBytes), ErgoValue.of(o.key.getAddress.getSigmaBoolean)),
        ErgoValue.of(5L), ErgoValue.of(9))), ctx, 0, "7d" * 32)
      accepts(o.key, refund(mistyped))
      rejectsAtSigning(o.key, mint(o, mistyped, Position(ErgLit, seed, rentBuffer = rent, id = mistyped.id)))
    }
  }

  property("Offsets go up to Long.MaxValue, the width a settlement venue entry gives them") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val cap = BigInt(Long.MaxValue)
      def minted(vx: BigInt, vy: BigInt) = {
        val req = request(o, offsets = (vx, vy))
        mint(o, req, Position(ErgLit, seed.copy(virtualX = vx, virtualY = vy), rentBuffer = rent, id = req.id))
      }
      accepts(o.key, minted(cap, cap))
      rejectsAtSigning(o.key, minted(cap + 1, cap))
      rejectsAtSigning(o.key, minted(cap, cap + 1))
    }
  }

  // ─── admin ─────────────────────────────────────────────────────────────────────────────

  private val held = Position(ErgLit, seed, pendingX = 4000L, pendingY = 9000L, rentBuffer = rent)

  /** The position at input 0, the owner unit at input 1; successor 0, owner unit 1, payout 2. */
  private def admin(o: Owner, position: Position, sub: Byte, outputs: Seq[UTXO], withUnit: Boolean = true,
                    burn: Seq[Token] = Seq.empty, payoutIdx: Int = 2): UnsignedTransaction = {
    val pos = poolInput(o.ctx, position.box(o.ctx), v2(o.ctx).cl, OpAdmin, 0, 0)
      .withCtxVar(2.toByte, ErgoValue.of(sub)).withCtxVar(3.toByte, ErgoValue.of(1))
      .withCtxVar(4.toByte, ErgoValue.of(1)).withCtxVar(5.toByte, ErgoValue.of(payoutIdx))
    val unitTokens = if (withUnit) Seq(Token(positionId, 1L)) else Seq.empty
    val unit = inputAt(UTXO(contractOf(o.key), erg, unitTokens), o.ctx, 1, "7e" * 32)
    build(o.ctx, Seq(pos, unit, o.funding(index = 3)), outputs, o.key.getAddress, burn = burn)
  }

  private def ownerUnit(o: Owner): UTXO = UTXO(contractOf(o.key), erg / 2, Seq(Token(positionId, 1L)))

  private def tagged(o: Owner, position: Position, value: Long, tokens: Seq[Token]): UTXO =
    UTXO(contractOf(o.key), value, tokens, Seq(bytes(inputAt(position.box(o.ctx), o.ctx, 0).id.getBytes)))

  property("Sweep pays pending balances to the owner and leaves reserves alone") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val next = held.copy(pendingX = 0L, pendingY = 0L)
      val payout = tagged(o, held, erg / 100, Seq(Token(litId, 9000L)))
      accepts(o.key, admin(o, held, 1, Seq(next.box(ctx), ownerUnit(o), payout)))
      rejectsAtSigning(o.key, admin(o, held, 1, Seq(next.box(ctx), UTXO(contractOf(o.key), erg / 2), payout), withUnit = false))
      rejectsAtSigning(o.key, admin(o, held, 1, Seq(next.box(ctx), ownerUnit(o),
        tagged(o, held, erg / 100, Seq(Token(litId, 8999L))))))
    }
  }

  property("Reconfigure changes fees and offsets but keeps the rent floor and compounding share") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val moved = held.copy(reserves = held.reserves.copy(virtualX = BigInt(40L * erg), virtualY = BigInt(70L * erg)))
      accepts(o.key, admin(o, held, 2, Seq(moved.copy(policy = Array(9950L, 9980L, 5L, 50000000L, 0L)).box(ctx), ownerUnit(o))))
      rejectsAtSigning(o.key, admin(o, held, 2, Seq(moved.copy(policy = ClPolicy.updated(4, 2500L)).box(ctx), ownerUnit(o))))
      rejectsAtSigning(o.key, admin(o, held, 2, Seq(moved.copy(policy = ClPolicy.updated(3, 20000000L)).box(ctx), ownerUnit(o))))
      val atCap = held.copy(reserves = held.reserves.copy(virtualX = BigInt(Long.MaxValue), virtualY = BigInt(Long.MaxValue)))
      accepts(o.key, admin(o, held, 2, Seq(atCap.box(ctx), ownerUnit(o))))
      val overCap = held.copy(reserves = held.reserves.copy(virtualY = BigInt(Long.MaxValue) + 1))
      rejectsAtSigning(o.key, admin(o, held, 2, Seq(overCap.box(ctx), ownerUnit(o))))
    }
  }

  property("Resize scales reserves and offsets together and pays out what it withdraws") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val r = held.reserves
      val nextVx = r.virtualX / 2
      def scaled(v: BigInt): BigInt = v * nextVx / r.virtualX
      val half = held.copy(reserves = Reserves(scaled(r.realX).toLong, scaled(r.realY).toLong, nextVx, scaled(r.virtualY)))
      val outX = r.realX - half.reserves.realX
      val outY = r.realY - half.reserves.realY
      accepts(o.key, admin(o, held, 0, Seq(half.box(ctx), ownerUnit(o), tagged(o, held, outX, Seq(Token(litId, outY))))))
      rejectsAtSigning(o.key, admin(o, held, 0, Seq(half.box(ctx), ownerUnit(o), tagged(o, held, outX - 1, Seq(Token(litId, outY))))))
    }
  }

  property("Extinguish burns all three units and pays the owner everything") {
    withCtx { ctx =>
      val o = Owner(ctx)
      val everything = held.box(ctx)
      val yHeld = held.reserves.realY + held.pendingY
      accepts(o.key, admin(o, held, 3, Seq(tagged(o, held, everything.value, Seq(Token(litId, yHeld)))),
        burn = Seq(Token(positionId, 3L)), payoutIdx = 0))
      rejectsAtSigning(o.key, admin(o, held, 3, Seq(tagged(o, held, everything.value - 1, Seq(Token(litId, yHeld)))),
        burn = Seq(Token(positionId, 3L)), payoutIdx = 0))
    }
  }
}
