package contracts.specs.lithosdex

import lithosdex.v2.LD2Settlement
import org.ergoplatform.appkit._
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger

/** The settlement singleton guard: Lithos-block detection, producer authorization, successor and vote. */
class LD2SettlementSingletonSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val params = LD2Settlement.Params().toSeq
  private val venueHash = Array.fill[Byte](32)(9)

  private def script(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  private case class Block(ctx: BlockchainContext) {
    val height: Int = ctx.getHeight
    val lender: ErgoProver = miner(ctx)
    val outsider: ErgoProver = proverWith(ctx, otherSecret)
    val producer: ErgoProver = proverWith(ctx, funderSecret)
    val logic: Contract = script(ctx, "{ sigmaProp(HEIGHT > 0) }")
    val gate: Contract = v2(ctx).protocol.gate

    private val holdingScript = contractOf(proverWith(ctx, BigInteger.valueOf(4004L)))
    val emission: InputUTXO = inputAt(emissionBox(ctx, Seq(entryOf(lender))), ctx, 0, "72" * 32)
    def beacon(created: Int = height): InputUTXO =
      inputAt(UTXO(gate, erg, Seq(Token(collatToken, 1L))).setCreationHeight(created), ctx, 5)
    val config: InputUTXO = inputAt(UTXO(gate, erg, Seq(Token(configNft, 1L)),
      Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(holdingScript.hashedPropBytes)), ctx, 9, "76" * 32)
    def holding(producerHash: Array[Byte] = contractOf(producer).hashedPropBytes): InputUTXO =
      inputAt(UTXO(holdingScript, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
        Seq(longs(height, height, 0L), bytes(producerHash))).setCreationHeight(height - 1), ctx, 6)
    def data: Seq[InputUTXO] = Seq(emission, beacon(), config, holding())

    def box(excluded: Seq[Array[Byte]] = Seq.empty, logicHash: Array[Byte] = logic.hashedValueBytes,
            lastHeight: Int = height - 3, venues: Array[Byte] = venueHash,
            previous: Array[Byte] = Array.fill[Byte](32)(7), parameters: Seq[Long] = params,
            value: Long = erg): UTXO =
      UTXO(v2(ctx).settlement, value, Seq(Token(settlementNft, 1L)), Seq(
        longs(parameters: _*), byteColls(excluded), byteColls(v2(ctx).poolTypes), bytes(logicHash),
        ErgoValue.pairOf(ErgoValue.of(lastHeight), bytes(venues)), bytes(previous)))

    def settling(spent: UTXO, run: Contract = logic): InputUTXO =
      inputAt(spent, ctx, 0, "71" * 32)
        .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
        .withCtxVar(2.toByte, ErgoValue.of(0)).withCtxVar(3.toByte, ErgoValue.of(1))
        .withCtxVar(4.toByte, ErgoValue.of(2)).withCtxVar(5.toByte, ErgoValue.of(3))
        .withCtxVar(64.toByte, bytes(run.valueBytes))

    def producerInput: InputUTXO = inputAt(UTXO(contractOf(producer), erg), ctx, 1, "73" * 32)

    /** The successor the guard expects for `spent`. */
    def next(spent: InputUTXO, excluded: Seq[Array[Byte]] = Seq.empty): UTXO =
      box(excluded = excluded, lastHeight = height, previous = spent.id.getBytes)

    def settle(spent: InputUTXO, successor: UTXO, minedBy: ErgoProver = lender,
               dataInputs: Seq[InputUTXO] = data, others: Seq[InputUTXO] = Seq(producerInput)): UnsignedTransaction =
      buildMined(ctx, minedBy, spent +: others, Seq(successor), producer.getAddress, dataInputs)
  }

  property("A settlement spend in a Lithos block by its producer keeps the voted fields and links back") {
    withCtx { ctx =>
      val b = Block(ctx)
      val spent = b.settling(b.box())
      accepts(b.producer, b.settle(spent, b.next(spent)))
    }
  }

  property("A settlement spend is refused outside Lithos blocks") {
    withCtx { ctx =>
      val b = Block(ctx)
      val spent = b.settling(b.box())
      rejectsAtSigning(b.producer, b.settle(spent, b.next(spent), minedBy = b.outsider))

      val excluded = Seq(entryOf(b.lender))
      val listed = b.settling(b.box(excluded = excluded))
      rejectsAtSigning(b.producer, b.settle(listed, b.next(listed, excluded)))

      val fakeEmission = inputAt(emissionBox(ctx, Seq(entryOf(b.lender)), tokenA), ctx, 0, "74" * 32)
      rejectsAtSigning(b.producer, b.settle(spent, b.next(spent), dataInputs = b.data.updated(0, fakeEmission)))
    }
  }

  property("A settlement spend needs this height's beacon, its Holding and the producer co-spent") {
    withCtx { ctx =>
      val b = Block(ctx)
      val spent = b.settling(b.box())
      val successor = b.next(spent)
      rejectsAtSigning(b.producer, b.settle(spent, successor, dataInputs = b.data.updated(1, b.beacon(b.height - 1))))
      rejectsAtSigning(b.producer, b.settle(spent, successor,
        dataInputs = b.data.updated(3, inputAt(b.holding().toUTXO, ctx, 6, "77" * 32))))
      val stranger = inputAt(UTXO(contractOf(b.outsider), erg), ctx, 1, "73" * 32)
      rejectsAtSigning(b.outsider, b.settle(spent, successor, others = Seq(stranger)))
      rejectsAtSigning(b.producer, b.settle(spent, successor,
        dataInputs = b.data.updated(3, b.holding(Array.fill[Byte](32)(3)))))
    }
  }

  property("The successor keeps script, NFT, value floor and voted fields, records the height and links back") {
    withCtx { ctx =>
      val b = Block(ctx)
      val spent = b.settling(b.box())
      val good = b.next(spent)
      def withRegister(index: Int, value: ErgoValue[_]): UTXO = good.copy(registers = good.registers.updated(index, value))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(0, longs(params.updated(0, 4000L): _*))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(1, byteColls(Seq(entryOf(b.outsider))))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(2, byteColls(Seq(v2(ctx).poolTypes.head)))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(3, bytes(Array.fill[Byte](32)(1)))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(4, ErgoValue.pairOf(ErgoValue.of(b.height - 1), bytes(venueHash)))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(4, ErgoValue.pairOf(ErgoValue.of(b.height), bytes(venueHash.take(31))))))
      rejectsAtSigning(b.producer, b.settle(spent, withRegister(5, bytes(Array.fill[Byte](32)(7)))))
      rejectsAtSigning(b.producer, b.settle(spent, good.copy(value = erg - 1)))
      rejectsAtSigning(b.producer, b.settle(spent, good.copy(contract = contractOf(b.producer))))
      accepts(b.producer, b.settle(spent, good.copy(value = erg + erg / 2)))
    }
  }

  property("The settlement logic runs, and only the one whose hash R7 holds") {
    withCtx { ctx =>
      val b = Block(ctx)
      val other = script(ctx, "{ sigmaProp(HEIGHT > 1) }")
      val spent = b.settling(b.box(), other)
      rejectsAtSigning(b.producer, b.settle(spent, b.next(spent)))

      val refusing = script(ctx, "{ sigmaProp(HEIGHT < 0) }")
      val strict = b.settling(b.box(logicHash = refusing.hashedValueBytes), refusing)
      val strictNext = b.box(logicHash = refusing.hashedValueBytes, lastHeight = b.height, previous = strict.id.getBytes)
      rejectsAtSigning(b.producer, b.settle(strict, strictNext))
    }
  }

  // ─── votes ─────────────────────────────────────────────────────────────────────────────

  private case class Vote(b: Block) {
    val ctx: BlockchainContext = b.ctx
    val changed: Seq[Long] = params.updated(0, 4000L)
    val nextLogic: Contract = script(ctx, "{ sigmaProp(HEIGHT > 4) }")

    /** The hash a vote records for the change to parameter 0 and the next logic. */
    val change: Array[Byte] =
      LD2Settlement.voteChange(v2(ctx).settlement.propBytes, changed, v2(ctx).poolTypes, nextLogic.hashedValueBytes)

    def votes(count: Long): InputUTXO =
      inputAt(UTXO(contractOf(b.producer), 2L * erg, Seq(Token(voteToken, count))), ctx, 1, "78" * 32)

    val keepVotes: UTXO = UTXO(contractOf(b.producer), erg, Seq(Token(voteToken, 3L)))

    def voting(box: UTXO): InputUTXO = inputAt(box, ctx, 0, "71" * 32).withCtxVar(0.toByte, ErgoValue.of(1.toByte))

    /** A singleton holding `r7`, otherwise the default box. */
    def holding(r7: Array[Byte]): UTXO = {
      val base = b.box()
      base.copy(registers = base.registers.updated(3, bytes(r7)))
    }

    /** The vote successor of `spent`: state kept, linked back, with the fields given. */
    def successor(spent: InputUTXO, excluded: Seq[Array[Byte]] = Seq.empty, parameters: Seq[Long] = params,
                  r7: Array[Byte] = b.logic.hashedValueBytes, value: Long = erg): UTXO = {
      val kept = spent.toUTXO
      kept.copy(value = value, registers = kept.registers
        .updated(0, longs(parameters: _*)).updated(1, byteColls(excluded)).updated(3, bytes(r7))
        .updated(5, bytes(spent.id.getBytes)))
    }

    def tx(spent: InputUTXO, outputs: Seq[UTXO], count: Long = 3L, at: Int = b.height): UnsignedTransaction =
      buildAt(ctx, at, Seq(spent, votes(count)), outputs, b.producer.getAddress)
  }

  property("Three of the five vote tokens change the exclusion list at once, the successor leading OUTPUTS(0)") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val spent = v.voting(v.b.box())
      val excluding = v.successor(spent, excluded = Seq(entryOf(v.b.outsider)))
      accepts(v.b.producer, v.tx(spent, Seq(excluding, v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(excluding, v.keepVotes.copy(tokens = Seq(Token(voteToken, 2L)))), count = 2L))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(v.keepVotes, excluding)))
      // An exclusion-list vote cannot replace R5 with another type and brick future settlements.
      val badR5 = excluding.copy(registers = excluding.registers.updated(1, longs(1L)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(badR5, v.keepVotes)))
    }
  }

  property("A vote keeps the settlement state, the value and the link back") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val spent = v.voting(v.b.box())
      val good = v.successor(spent)
      rejectsAtSigning(v.b.producer, v.tx(spent,
        Seq(good.copy(registers = good.registers.updated(4, ErgoValue.pairOf(ErgoValue.of(v.b.height), bytes(venueHash)))), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent,
        Seq(good.copy(registers = good.registers.updated(5, bytes(Array.fill[Byte](32)(7)))), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(good.copy(value = erg - 1), v.keepVotes)))
      accepts(v.b.producer, v.tx(spent, Seq(good, v.keepVotes)))
    }
  }

  property("Any other change is refused at once: parameters, venue types, logic or script") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val spent = v.voting(v.b.box())
      val good = v.successor(spent)
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(v.successor(spent, parameters = v.changed), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent,
        Seq(good.copy(registers = good.registers.updated(2, byteColls(Seq(v2(ctx).poolTypes.head)))), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(v.successor(spent, r7 = v.nextLogic.hashedValueBytes), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(good.copy(contract = contractOf(v.b.producer)), v.keepVotes)))
    }
  }

  property("A vote records a change with the height it is recorded at, the fields themselves kept") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val spent = v.voting(v.b.box())
      val logicHash = v.b.logic.hashedValueBytes
      accepts(v.b.producer, v.tx(spent, Seq(v.successor(spent, r7 = LD2Settlement.pendingR7(logicHash, v.change, v.b.height)),
        v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent,
        Seq(v.successor(spent, r7 = LD2Settlement.pendingR7(logicHash, v.change, v.b.height - 1)), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent,
        Seq(v.successor(spent, r7 = LD2Settlement.pendingR7(v.nextLogic.hashedValueBytes, v.change, v.b.height)), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(spent, Seq(v.successor(spent, parameters = v.changed,
        r7 = LD2Settlement.pendingR7(logicHash, v.change, v.b.height)), v.keepVotes)))
    }
  }

  property("A recorded change is enacted 2,160 blocks later, exactly as recorded") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val recordedAt = v.b.height - LD2Settlement.VoteDelay
      val pending = v.voting(v.holding(LD2Settlement.pendingR7(v.b.logic.hashedValueBytes, v.change, recordedAt)))
      val enacted = v.successor(pending, parameters = v.changed, r7 = v.nextLogic.hashedValueBytes)
      accepts(v.b.producer, v.tx(pending, Seq(enacted, v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(pending, Seq(enacted, v.keepVotes), at = v.b.height - 1))
      rejectsAtSigning(v.b.producer, v.tx(pending,
        Seq(v.successor(pending, parameters = params.updated(0, 3000L), r7 = v.nextLogic.hashedValueBytes), v.keepVotes)))
      rejectsAtSigning(v.b.producer, v.tx(pending, Seq(enacted, v.keepVotes.copy(tokens = Seq(Token(voteToken, 2L)))), count = 2L))
    }
  }

  property("Every vote keeps R5 a list of hashes, an enacted change included (C)") {
    withCtx { ctx =>
      val v = Vote(Block(ctx))
      val recordedAt = v.b.height - LD2Settlement.VoteDelay
      val pending = v.voting(v.holding(LD2Settlement.pendingR7(v.b.logic.hashedValueBytes, v.change, recordedAt)))
      val enacted = v.successor(pending, parameters = v.changed, r7 = v.nextLogic.hashedValueBytes)
      accepts(v.b.producer, v.tx(pending, Seq(enacted, v.keepVotes)))
      // Every pool's public swap reads R5 as a list of hashes, so either successor would stop them all.
      val asLongs = enacted.copy(registers = enacted.registers.updated(1, longs(1L)))
      rejectsAtSigning(v.b.producer, v.tx(pending, Seq(asLongs, v.keepVotes)))
      val asBytes = enacted.copy(registers = enacted.registers.updated(1, bytes(Array.fill[Byte](32)(1))))
      rejectsAtSigning(v.b.producer, v.tx(pending, Seq(asBytes, v.keepVotes)))
    }
  }

  property("A settlement spend carries a pending change through unchanged") {
    withCtx { ctx =>
      val b = Block(ctx)
      val v = Vote(b)
      val r7 = LD2Settlement.pendingR7(b.logic.hashedValueBytes, v.change, b.height - 10)
      val spent = b.settling(v.holding(r7))
      val next = b.next(spent)
      accepts(b.producer, b.settle(spent, next.copy(registers = next.registers.updated(3, bytes(r7)))))
      rejectsAtSigning(b.producer, b.settle(spent, next))
    }
  }
}
