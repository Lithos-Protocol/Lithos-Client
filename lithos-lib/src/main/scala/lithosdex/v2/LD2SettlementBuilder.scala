package lithosdex.v2

import lithosdex.LDLiquidityPool
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.ByteBuffer
import scala.collection.JavaConverters._
import scala.util.Try

/**
 * Off-chain planner and transaction builder for LithosDex V2 settlement blocks and singleton votes.
 *
 * Covers the complete settlement lifecycle under [[LD2Scripts]] and [[LD2Settlement]]:
 *  - canonical pair ordering via [[canonicalPair]]
 *  - block initialization (`initialize`) with a combined parent-UTXO AVL+ proof
 *  - equal-marginal-rate residual splitting (`splitResidual`) across V2 pools and up to one ErgoDEX pool
 *  - cross-venue arbitrage planning (`planArbitrage`) and `noGap` validation
 *  - chained one-pair batch construction (`buildBatch`) carrying the updated venue list and the
 *    block's direction list across batches in [[ChainState]]
 *  - 3-of-5 singleton governance transactions (`voteExclusions`, `recordVote`, `enactVote`) using
 *    [[LD2Settlement.voteChange]] and [[LD2Settlement.pendingR7]]
 */
object LD2SettlementBuilder {

  /** Parsed live `LD2_Settlement` singleton box. */
  final case class Singleton(input: InputUTXO,
                             params: LD2Settlement.Params,
                             exclusions: Vector[Array[Byte]],
                             venueTypes: Vector[Array[Byte]],
                             opHashes: Array[Byte],
                             pendingVote: Option[(Array[Byte], Long)],
                             lastHeight: Int,
                             stateHash: Array[Byte],
                             prevId: Array[Byte]) {

    /** True when the singleton has not yet been initialized for `height`. */
    def needsInit(height: Int): Boolean = lastHeight < height

    /** Raw R7 bytes: the three 32-byte op hashes, plus the 40-byte pending change record if active. */
    def r7Bytes: Array[Byte] = pendingVote match {
      case None => opHashes
      case Some((changeHash, recordedAt)) =>
        LD2Settlement.pendingR7(opHashes, changeHash, Math.toIntExact(recordedAt))
    }

    /** The hash R7 holds for one settlement op. */
    def opHash(subOp: Byte): Array[Byte] = opHashes.slice(subOp * 32, subOp * 32 + 32)
  }

  object Singleton {
    /** Parse and validate a live `LD2_Settlement` singleton box against `scripts.settlement`. */
    def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Singleton] = Try {
      require(
        input.contract == scripts.settlement &&
        input.tokens == Seq(Token(scripts.protocol.settlementNft, 1L)) &&
        input.registers.size == 6,
        "Invalid settlement singleton box"
      )
      val rawParams = input.parseCollReg[Long](0)
      require(rawParams.size == LD2Settlement.ParamCount,
        s"Settlement singleton R4 must hold ${LD2Settlement.ParamCount} parameters, found ${rawParams.size}")
      val params = LD2Settlement.Params(
        rebateBps = rawParams(0),
        routedLpBps = rawParams(1),
        routedRollupBps = rawParams(2),
        cowLpTenthBps = rawParams(3),
        cowRollupTenthBps = rawParams(4),
        compoundBps = rawParams(5),
        minLithosFeeErg = rawParams(6),
        cowEligibleFeeBps = rawParams(7),
        minLegacyDepthBps = rawParams(8),
        minCowShareBps = rawParams(9),
        bestExecutionBps = rawParams(10),
        minLitTierErg = rawParams(11),
        minLitFeeValueErg = rawParams(12),
        buyLitErg = rawParams(13),
        minLitDepthErg = rawParams(14),
        buyLitLimitBps = rawParams(15),
        chainLegacyTargetBps = rawParams(16),
        chainAllV2TargetBps = rawParams(17)
      )
      val exclusions = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
      val venueTypes = input.parseCollReg[Coll[Byte]](2).toVector.map(_.toArray)
      val r7         = input.parseCollReg[Byte](3)
      val opSize = LD2Settlement.OpHashesSize
      require(r7.length == opSize || r7.length == LD2Settlement.PendingR7Size,
        s"Singleton R7 must be $opSize or ${LD2Settlement.PendingR7Size} bytes")
      val opHashes = r7.slice(0, opSize)
      val pendingVote =
        if (r7.length == LD2Settlement.PendingR7Size) Some((r7.slice(opSize, opSize + 32), ByteBuffer.wrap(r7, opSize + 32, 8).getLong))
        else None
      val (lastHeight, rawState) = input.parseReg[(Int, Coll[Byte])](4)
      val stateHash = rawState.toArray
      require(stateHash.length == 32, "Singleton R8 state hash must be 32 bytes")
      val prevId = input.parseCollReg[Byte](5)
      require(prevId.length == 32, "Singleton R9 previous box ID must be 32 bytes")

      Singleton(input, params, exclusions, venueTypes, opHashes, pendingVote, lastHeight, stateHash, prevId)
    }
  }

  /** Guard data inputs 0..3 required on every settlement initialization and batch spend. */
  final case class GuardData(emission: InputUTXO,
                             beacon: InputUTXO,
                             config: InputUTXO,
                             holding: InputUTXO) {
    def toSeq: Seq[InputUTXO] = Seq(emission, beacon, config, holding)

    /** The block producer's script: the funding input whose proposition hash the Holding's R8 names. */
    def producer(funding: Seq[InputUTXO]): Contract = {
      val producerHash = holding.parseCollReg[Byte](4)
      funding.find(_.contract.hashedPropBytes.sameElements(producerHash)).map(_.contract)
        .getOrElse(throw new IllegalArgumentException("No funding input carries the producer script the Holding names"))
    }
  }

  /**
   * An external order: a one-sided amount sold into the batch, `extX` or `extY`, funded by inputs
   * the logic does not read.
   *
   * Normal external orders (`headInputs = false`) follow `buyLitInputs` and `buyLitPayouts`:
   * `place(firstInput, firstOutput)` (or `placeWithData(firstInput, firstOutput, firstDataInput)`)
   * returns their inputs and protocol outputs built for those indices.
   *
   * Slot-0 external orders (`headInputs = true`, such as a V1 `LIT/X` pool or the SigmaUSD bank)
   * occupy the front of the transaction (`INPUTS(0..)` and `OUTPUTS(0..)`), shifting the singleton
   * past them; they cannot share a batch with a legacy leg. `prependDataInputs` precede `guardData`
   * (so SigmaUSD's oracle sits at `dataInputs(0)`); `appendDataInputs` follow `guardData` (so
   * ErgoDEX CL's config sits at `dataInputs(4)` and its index is passed to `placeWithData`).
   *
   * Of what the external order is owed, its sources and the producer's fee take `keep`; the rest is
   * profit. So is `surplusIn`: what its inputs bring of the currency it sells beyond what they sell
   * and the producer's fee. The batch shares both as an arb's surplus: parameter 0 to the V2 legs that
   * moved, by the X each moved, as extra dues, and the rest to the rollup.
   */
  final case class ExternalOrder(extX: Long,
                                 extY: Long,
                                 place: (Int, Int) => (Seq[InputUTXO], Seq[UTXO]),
                                 headInputs: Boolean = false,
                                 prependDataInputs: Seq[InputUTXO] = Seq.empty,
                                 appendDataInputs: Seq[InputUTXO] = Seq.empty,
                                 placeWithData: Option[(Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO])] = None,
                                 keep: Long,
                                 surplusIn: Long = 0L) {
    require(extX >= 0L && extY >= 0L && (extX == 0L || extY == 0L) && (extX > 0L || extY > 0L),
      "An external order sells one side only")
    require(keep >= 0L && surplusIn >= 0L, "An external order keeps and brings no negative amount")

    def build(firstIn: Int, firstOut: Int, firstAppendedDataIn: Int): (Seq[InputUTXO], Seq[UTXO]) =
      placeWithData.fold(place(firstIn, firstOut))(_(firstIn, firstOut, firstAppendedDataIn))
  }

  /** One live venue box eligible for listing and trading inside a settlement block. */
  sealed trait Venue {
    def entry: LD2Settlement.Entry
    def input: InputUTXO
    def isV2: Boolean
    /** An ErgoDEX pool or the V1 hub, which need input and output 0: a batch holds at most one. */
    def onePerTx: Boolean = entry.onePerTx
    def flipped: Boolean
    def idHex: String = new ErgoId(entry.id).toString
    def pair: (Array[Byte], Array[Byte]) = (entry.tokenX, entry.tokenY)

    /** Maximum executable exact-input amount in canonical direction `sellsX`. */
    def maxInput(sellsX: Boolean): Long

    /**
     * Exact-input swap preview in canonical orientation: returns
     * `(amountOut, nextCanonicalRealX, nextCanonicalRealY)`.
     */
    def previewSwap(amountIn: Long, sellsX: Boolean): Option[(Long, Long, Long)]

    /**
     * This venue holding what [[previewSwap]] leaves it, to plan a later trade on. `input` stays the box from
     * before the swap, so the result cannot be spent.
     */
    def afterSwap(amountIn: Long, sellsX: Boolean): Option[Venue]

    /** What anyone gets for `amountIn` from this venue alone, outside a settlement. */
    def publicQuote(amountIn: Long, sellsX: Boolean): Option[Long] = previewSwap(amountIn, sellsX).map(_._1)
  }

  /** A live V2 full-range pool or CL position venue. */
  final case class V2Venue(pool: LD2Swaps.Pool, entry: LD2Settlement.Entry) extends Venue {
    override def input: InputUTXO = pool.input
    override def isV2: Boolean = true
    override def flipped: Boolean = pool.canonicalFlipped

    override def maxInput(sellsX: Boolean): Long = {
      val nativeXIn = sellsX != flipped
      val availOut  = if (nativeXIn) pool.reserves.realY else pool.reserves.realX
      if (availOut <= 0L) 0L
      else if (pool.isFullRange) Long.MaxValue / 4L
      else pool.reserves.swapFor(availOut, nativeXIn, pool.protectedFeeNum, pool.paidOutBps(settle = true))
        .fold(Long.MaxValue / 4L)(_.amountIn)
    }

    override def previewSwap(amountIn: Long, sellsX: Boolean): Option[(Long, Long, Long)] = {
      if (amountIn <= 0L) return None
      val nativeXIn = sellsX != flipped
      pool.quote(amountIn, nativeXIn, settle = true).map { q =>
        val nx = if (flipped) q.reserves.realY else q.reserves.realX
        val ny = if (flipped) q.reserves.realX else q.reserves.realY
        (q.amountOut, nx, ny)
      }
    }

    override def afterSwap(amountIn: Long, sellsX: Boolean): Option[Venue] =
      previewSwap(amountIn, sellsX).flatMap { case (_, nx, ny) =>
        pool.quote(amountIn, sellsX != flipped, settle = true).map { q =>
          V2Venue(pool.holding(q.reserves), entry.copy(curX = nx, curY = ny))
        }
      }

    /** A V2 pool charges its public fee outside a settlement. */
    override def publicQuote(amountIn: Long, sellsX: Boolean): Option[Long] =
      if (amountIn <= 0L) None else pool.quote(amountIn, sellsX != flipped, settle = false).map(_.amountOut)
  }

  object V2Venue {
    def apply(pool: LD2Swaps.Pool): V2Venue = V2Venue(pool, pool.toEntry)
  }

  /**
   * The V1 ERG/LIT hub (`kind = 4`), listed while liquidity migrates. Its entry's fee is the pool fee
   * after the larger input fee. A leg pays its exact two-stage output, the input fee into pending and
   * then the curve at the pool fee on the rest, as [[LDLiquidityPool]] computes it.
   */
  final case class V1HubVenue(input: InputUTXO, pool: LDLiquidityPool, entry: LD2Settlement.Entry) extends Venue {
    override def isV2: Boolean = false
    override def flipped: Boolean = false

    override def maxInput(sellsX: Boolean): Long =
      if ((if (sellsX) entry.curY else entry.curX) <= 1L) 0L
      else math.min(Long.MaxValue / 4L, Long.MaxValue - (if (sellsX) pool.boxValue else pool.tokenBalance))

    override def previewSwap(amountIn: Long, sellsX: Boolean): Option[(Long, Long, Long)] =
      if (amountIn <= 0L) None
      else Try(pool.simSwap(amountIn, ergIn = sellsX)).toOption
        .filter(q => q.amountOut > 0L && q.amountOut < (if (sellsX) pool.reservesY else pool.reservesX))
        .map { q => val next = pool.afterSwap(q); (q.amountOut, next.reservesX, next.reservesY) }

    override def afterSwap(amountIn: Long, sellsX: Boolean): Option[Venue] =
      previewSwap(amountIn, sellsX).map { case (_, nx, ny) =>
        copy(pool = pool.afterSwap(pool.simSwap(amountIn, ergIn = sellsX)), entry = entry.copy(curX = nx, curY = ny))
      }

    /** The hub's input as a batch spends it: the V1 pool script reads its op, swap (0), from CTX(0). */
    def spent: InputUTXO = input.withCtxVar(0.toByte, ErgoValue.of(0.toByte))

    /** The hub's successor after an exact-input swap of `amountIn`, selling ERG when `sellsX`. */
    def swapSuccessor(amountIn: Long, sellsX: Boolean): Try[(UTXO, Long)] = Try {
      val (out, _, _) = previewSwap(amountIn, sellsX).getOrElse(
        throw new IllegalArgumentException("The V1 hub has no executable quote for this input"))
      val next = pool.afterSwap(pool.simSwap(amountIn, ergIn = sellsX))
      val base = input.toUTXO
      val nextBox = base.copy(
        value = Math.addExact(next.reservesX, next.pendingX),
        tokens = Seq(input.tokens(0), Token(pool.tokenY, Math.addExact(next.reservesY, next.pendingY)), input.tokens(2)),
        registers = Seq(input.registers(0), input.registers(1), longs(next.pendingX, next.pendingY),
          ErgoValue.of(next.accX.bigInteger), ErgoValue.of(next.accY.bigInteger))
      )
      (nextBox, out)
    }
  }

  object V1HubVenue {
    /** Parse the V1 hub box, which holds pool NFT, LIT and provision token. An R9 is ignored, as the logic ignores it. */
    def parse(input: InputUTXO, litId: ErgoId): Try[V1HubVenue] = Try {
      require(input.tokens.size == 3 && input.tokens.head.amount == 1L && input.tokens(1).id == litId,
        "Invalid V1 hub token layout")
      require(Set(input.tokens(0).id, litId, input.tokens(2).id).size == 3, "V1 hub token slots must be distinct")
      require(input.registers.size >= 5 && input.value > 10000000L, "Invalid V1 hub registers or value")
      val pool  = LDLiquidityPool(input)
      val inFee = math.max(pool.ergFeeNum, pool.tokenFeeNum)
      val entry = LD2Settlement.Entry(
        id = input.tokens(0).id.getBytes,
        state = LD2Settlement.stateOf(input),
        tokenX = LD2Settlement.ErgId,
        tokenY = litId.getBytes,
        kind = LD2Settlement.KindV1Hub,
        feeNum = pool.dexFeeNum * (10000L - inFee) / 10000L,
        prevX = pool.reservesX,
        prevY = pool.reservesY,
        virtualX = 0L,
        virtualY = 0L,
        curX = pool.reservesX,
        curY = pool.reservesY
      )
      V1HubVenue(input, pool, entry)
    }
  }

  /**
   * A live ErgoDEX N2T (`kind = 2`) or T2T (`kind = 3`) pool, or a MewFinance token/token pool
   * (`kind = 5`). All three swap at a fee on the input along the floored constant-product curve;
   * a Mew pool reads its successor's index from its own CTX(0), so a batch places it beside the V2
   * legs instead of at index 0.
   */
  final case class LegacyVenue(input: InputUTXO,
                               kind: Byte,
                               feeInt: Int,
                               tokenA: Option[ErgoId],
                               tokenB: ErgoId,
                               realA: Long,
                               realB: Long,
                               entry: LD2Settlement.Entry,
                               flipped: Boolean) extends Venue {
    override def isV2: Boolean = false

    override def maxInput(sellsX: Boolean): Long = {
      val availOut = if (sellsX) entry.curY else entry.curX
      if (availOut <= 1L) 0L else Long.MaxValue / 4L
    }

    override def previewSwap(amountIn: Long, sellsX: Boolean): Option[(Long, Long, Long)] = {
      if (amountIn <= 0L) return None
      val rIn  = BigInt(if (sellsX) entry.curX else entry.curY)
      val rOut = BigInt(if (sellsX) entry.curY else entry.curX)
      val fee  = BigInt(entry.feeNum)
      val denom = rIn * 10000L + BigInt(amountIn) * fee
      if (denom <= 0 || rOut <= 0) return None
      val out = (rOut * amountIn * fee / denom).toLong
      if (out <= 0L || out >= rOut) return None
      val nextIn  = BigInt(if (sellsX) entry.curX else entry.curY) + amountIn
      val nextOut = rOut - out
      if (!nextIn.isValidLong || nextOut <= 0) None
      else if (sellsX) Some((out, nextIn.toLong, nextOut.toLong))
      else Some((out, nextOut.toLong, nextIn.toLong))
    }

    override def afterSwap(amountIn: Long, sellsX: Boolean): Option[Venue] =
      previewSwap(amountIn, sellsX).map { case (_, nx, ny) =>
        copy(realA = if (flipped) ny else nx, realB = if (flipped) nx else ny, entry = entry.copy(curX = nx, curY = ny))
      }

    /** Build the ErgoDEX successor box for an exact-input swap of `amountIn` in canonical direction `sellsX`. */
    def swapSuccessor(amountIn: Long, sellsX: Boolean): Try[(UTXO, Long)] = Try {
      val (out, _, _) = previewSwap(amountIn, sellsX).getOrElse(
        throw new IllegalArgumentException("Legacy ErgoDEX swap has no executable quote")
      )
      val aIn = sellsX != flipped
      val (nextA, nextB) =
        if (aIn) (Math.addExact(realA, amountIn), Math.subtractExact(realB, out))
        else (Math.subtractExact(realA, out), Math.addExact(realB, amountIn))
      require(nextA > 0L && nextB > 0L, "ErgoDEX reserves must remain positive")

      val base = input.toUTXO
      val nextBox =
        if (kind == LD2Settlement.KindErgoDexN2T) {
          base.copy(
            value = nextA,
            tokens = Seq(input.tokens(0), input.tokens(1), Token(tokenB, nextB))
          )
        } else {
          base.copy(
            tokens = Seq(input.tokens(0), input.tokens(1), Token(tokenA.get, nextA), Token(tokenB, nextB))
          )
        }
      (nextBox, out)
    }

    /** The leg's input as a batch spends it: a Mew pool names its successor at `successorIdx`. */
    def spentAs(successorIdx: Int): InputUTXO =
      if (kind == LD2Settlement.KindMewT2T) input.withCtxVar(0.toByte, ErgoValue.of(successorIdx)) else input
  }

  object LegacyVenue {
    /** Parse an ErgoDEX N2T (`kind = 2`), ErgoDEX T2T (`kind = 3`) or Mew T2T (`kind = 5`) pool box. */
    def parse(input: InputUTXO, kind: Byte): Try[LegacyVenue] = Try {
      require(kind == LD2Settlement.KindErgoDexN2T || kind == LD2Settlement.KindErgoDexT2T ||
        kind == LD2Settlement.KindMewT2T, s"Unsupported legacy venue kind $kind")
      val mew = kind == LD2Settlement.KindMewT2T
      val expectedTokens = if (kind == LD2Settlement.KindErgoDexN2T) 3 else 4
      require(input.tokens.size == expectedTokens && input.tokens.head.amount == 1L,
        "Invalid pool token layout")
      // The settlement reads R4 only; a box with other registers is not a pool either protocol made.
      require(input.registers.size == 1, "Pool must carry only its fee register")
      val feeInt = input.parseReg[Int](0)
      // ErgoDEX fees are over 1,000 and Mew's over 10,000, as the settlement bounds them.
      require(feeInt > 0 && feeInt <= (if (mew) 10000 else 1000), "Invalid pool fee numerator")

      val nft     = input.tokens(0).id
      val lpToken = input.tokens(1).id
      val (tokenA, tokenB, realA, realB) =
        if (kind == LD2Settlement.KindErgoDexN2T) {
          (None, input.tokens(2).id, input.value, input.tokens(2).amount)
        } else {
          (Some(input.tokens(2).id), input.tokens(3).id, input.tokens(2).amount, input.tokens(3).amount)
        }

      require(realA > 0L && realB > 0L, "ErgoDEX pool reserves must be positive")
      require(
        Set(Some(nft), Some(lpToken), tokenA, Some(tokenB)).flatten.size == expectedTokens,
        "ErgoDEX pool token slots must be distinct"
      )

      val aBytes  = LD2Settlement.canon(tokenA)
      val bBytes  = tokenB.getBytes
      val flipped = !LD2Settlement.canonical(aBytes, bBytes)
      val (cx, cy) = if (flipped) (bBytes, aBytes) else (aBytes, bBytes)
      require(LD2Settlement.canonical(cx, cy), "ErgoDEX pair cannot be oriented canonically")
      val rx = if (flipped) realB else realA
      val ry = if (flipped) realA else realB
      val entry = LD2Settlement.Entry(
        id = nft.getBytes,
        state = LD2Settlement.stateOf(input),
        tokenX = cx,
        tokenY = cy,
        kind = kind,
        feeNum = if (mew) feeInt.toLong else feeInt.toLong * 10L,
        prevX = rx,
        prevY = ry,
        virtualX = 0L,
        virtualY = 0L,
        curX = rx,
        curY = ry
      )
      LegacyVenue(input, kind, feeInt, tokenA, tokenB, realA, realB, entry, flipped)
    }
  }

  /** Planned leg trade in canonical orientation (`amountIn == 0` for a deposit-only CoW leg). */
  final case class PlannedLeg(venue: Venue, sellsX: Boolean, amountIn: Long, amountOut: Long) {
    def toSettlementLeg: LD2Settlement.Leg =
      if (amountIn == 0L) LD2Settlement.Leg(venue.entry, BigInt(0), BigInt(0))
      else if (sellsX) LD2Settlement.Leg(venue.entry, BigInt(amountIn), BigInt(-amountOut))
      else LD2Settlement.Leg(venue.entry, BigInt(-amountOut), BigInt(amountIn))
  }

  /**
   * Running state of one block's settlement chain: current singleton box, current venue list
   * entries, live venue boxes indexed by lowercase venue ID hex, and the block's direction list:
   * the pairs that routed a residual in earlier batches, and which way.
   */
  final case class ChainState(singleton: Singleton,
                              entries: Vector[LD2Settlement.Entry],
                              venuesById: Map[String, Venue],
                              directions: Vector[Array[Byte]]) {

    /** All listed venue entries on canonical pair `(tokenX, tokenY)`. */
    def entriesOnPair(tokenX: Array[Byte], tokenY: Array[Byte]): Vector[LD2Settlement.Entry] =
      entries.filter(_.onPair(tokenX, tokenY))

    /** All live venue boxes on canonical pair `(tokenX, tokenY)` matching their current listed state. */
    def liveOnPair(tokenX: Array[Byte], tokenY: Array[Byte]): Vector[Venue] =
      entriesOnPair(tokenX, tokenY).flatMap { entry =>
        venuesById.get(new ErgoId(entry.id).toString).filter(v => v.entry.state.sameElements(entry.state))
      }

    /** A live V2 venue box matching its current listed state on any pair, by lowercase venue ID hex. */
    def liveV2(idHex: String): Option[V2Venue] =
      entries.find(e => new ErgoId(e.id).toString == idHex && e.isV2).flatMap { entry =>
        venuesById.get(idHex).collect { case v2: V2Venue if v2.entry.state.sameElements(entry.state) => v2 }
      }

    /** Advance the chain state from a signed initialization or batch transaction. */
    def advance(signedTx: SignedTransaction,
                scripts: LD2Scripts.Compiled,
                nextEntries: Vector[LD2Settlement.Entry],
                nextDirections: Vector[Array[Byte]]): Try[ChainState] = Try {
      val outputs = signedTx.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector
      // A legacy leg takes output 0 when the batch has one, so find the singleton by its NFT.
      val singletonOut = outputs.find(_.tokens.headOption.exists(_.id == scripts.protocol.settlementNft))
        .getOrElse(throw new IllegalArgumentException("No settlement singleton among the outputs"))
      val nextSingleton = Singleton.parse(singletonOut, scripts).get
      val updatedMap = nextEntries.foldLeft(venuesById) { (acc, entry) =>
        val key = new ErgoId(entry.id).toString
        acc.get(key) match {
          case Some(prevVenue) if !prevVenue.entry.state.sameElements(entry.state) =>
            outputs.find(box => box.tokens.headOption.exists(_.id.toString == key) &&
              LD2Settlement.stateOf(box).sameElements(entry.state)) match {
              case Some(nextBox) =>
                val refreshed: Venue = prevVenue match {
                  case v2: V2Venue =>
                    val nextPool = v2.pool.follow(nextBox).get
                    V2Venue(nextPool, entry)
                  case leg: LegacyVenue =>
                    val parsed = LegacyVenue.parse(nextBox, leg.kind).get
                    parsed.copy(entry = entry)
                  case hub: V1HubVenue =>
                    V1HubVenue.parse(nextBox, hub.pool.tokenY).get.copy(entry = entry)
                }
                acc.updated(key, refreshed)
              case None => acc - key
            }
          case _ => acc
        }
      }
      ChainState(nextSingleton, nextEntries, updatedMap, nextDirections)
    }
  }

  /**
   * Prepared unsigned batch transaction together with its plan and post-batch state fields.
   *
   * @param chainLinks each chain input filled at a hop before its last, with the output index of
   *                   the continuation that carries it on
   */
  final case class BuiltBatch(tx: UnsignedTransaction,
                              plan: LD2Settlement.Batch,
                              updatedEntries: Vector[LD2Settlement.Entry],
                              directionsAfter: Vector[Array[Byte]],
                              chainLinks: Vector[(ErgoId, Int)] = Vector.empty)

  // ── Canonical pair ordering ────────────────────────────────────────────────────────────────────

  /** Order any two distinct currencies (`None` = ERG) into the unique [[LD2Settlement.canonical]] pair. */
  def canonicalPair(a: Option[ErgoId], b: Option[ErgoId]): (Array[Byte], Array[Byte]) = {
    val aBytes = LD2Settlement.canon(a)
    val bBytes = LD2Settlement.canon(b)
    if (LD2Settlement.canonical(aBytes, bBytes)) (aBytes, bBytes)
    else {
      require(LD2Settlement.canonical(bBytes, aBytes), "Pair currencies must be distinct")
      (bBytes, aBytes)
    }
  }

  // ── Initialization ─────────────────────────────────────────────────────────────────────────────

  /**
   * Build the block's initialization transaction (first settlement spend at `height`).
   *
   * Proves all `venues` against `CONTEXT.LastBlockUtxoRootHash` with one combined `getMany` proof.
   * Data inputs: `[0: emission, 1: beacon, 2: config, 3: holding, 4..: venues]`.
   * Outputs: `[0: singletonSuccessor]`.
   */
  def initialize(ctx: BlockchainContext,
                 scripts: LD2Scripts.Compiled,
                 singleton: Singleton,
                 guardData: GuardData,
                 venues: Seq[Venue],
                 parentProof: Array[Byte],
                 producerFunding: Seq[InputUTXO],
                 producerChange: Address,
                 height: Int,
                 preHeader: Option[PreHeader] = None,
                 fee: Long = 0L): Try[(UnsignedTransaction, Vector[LD2Settlement.Entry])] = Try {
    require(singleton.needsInit(height), s"Singleton is already initialized at height ${singleton.lastHeight}")
    require(venues.nonEmpty && parentProof.nonEmpty, "Initialization requires at least one venue and a parent proof")
    require(producerFunding.nonEmpty, "Initialization requires a producer input")

    val distinctVenues = venues.groupBy(_.idHex).values.map(_.head).toVector.sortBy(_.idHex)
    require(distinctVenues.size == venues.size, "Venue IDs in initialization must be distinct")
    distinctVenues.foreach { v =>
      val kind = v.entry.kind.toInt
      require(kind >= 0 && kind <= LD2Settlement.KindMewT2T && kind < singleton.venueTypes.size, s"Unsupported venue kind $kind")
      require(v.input.contract.hashedPropBytes.sameElements(singleton.venueTypes(kind)),
        s"Venue ${v.idHex} proposition does not match singleton R6($kind)")
      require(LD2Settlement.canonical(v.entry.tokenX, v.entry.tokenY),
        s"Venue ${v.idHex} pair is not in canonical orientation")
    }

    val entries   = distinctVenues.map(_.entry)
    val nextHash  = LD2Settlement.stateHash(entries, Seq.empty)
    val boxIndices = (4 until (4 + distinctVenues.size)).toArray

    val spentSingleton = singleton.input
      .withCtxVar(0.toByte, ErgoValue.of(0.toByte))
      .withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(0))
      .withCtxVar(3.toByte, ErgoValue.of(1))
      .withCtxVar(4.toByte, ErgoValue.of(2))
      .withCtxVar(5.toByte, ErgoValue.of(3))
      .withCtxVar(6.toByte, byteColls(entries.map(_.bytes)))
      .withCtxVar(7.toByte, bytes(parentProof))
      .withCtxVar(8.toByte, ErgoValue.of(Colls.fromArray(boxIndices), scalaIntType))
      .withCtxVar(63.toByte, ErgoValue.of(LD2Scripts.SubOpInit))
      .withCtxVar(64.toByte, bytes(scripts.settlementInit.valueBytes))

    val nextSingleton = singletonSuccessor(singleton.input, height, nextHash)
    val builder = TxBuilder(ctx)
      .setInputs((spentSingleton +: producerFunding): _*)
      .setDataInputs((guardData.toSeq ++ distinctVenues.map(_.input)): _*)
      .setOutputs(nextSingleton)
    val withPreHeader = preHeader.fold(builder)(builder.setPreHeader)
    val tx = withPreHeader.buildTx(fee, producerChange)
    (tx, entries)
  }

  // ── Limit order sizing ─────────────────────────────────────────────────────────────────────────

  /** Most bisection steps [[sizeLimitFill]] takes: enough for any 63-bit amount. */
  final val MaxLimitSizingSteps: Int = 64

  /**
   * The most `limit` can sell in a batch on `pair` beside `others`: the largest fill, at least its
   * least fill, whose share at its side's uniform rate meets its limit rate and its maxDropBps
   * against the previous-block quotes of its venues. None when even its least fill cannot.
   *
   * A larger fill only lowers its side's rate, so the largest is found by bisection. Each step plans
   * the batch as [[buildBatch]] does, without building it; [[buildBatch]] then checks it in full. A
   * partial fill leaves at least the minimum fill behind, so no fill is ever smaller than the
   * minimum unless the order was. With `buyLitX`, the ERG that LD2_BuyLit boxes may sell beside it,
   * the fill meets its limit both with and without them. A fill whose minimum output is larger than
   * a Long never meets it, so a smaller one may, and an order that throws is left out rather than the batch.
   */
  def sizeLimitFill(state: ChainState,
                    pair: (Array[Byte], Array[Byte]),
                    others: Seq[LD2Orders.Fill],
                    limit: LD2Streams.LimitOrder,
                    buyLitX: BigInt = BigInt(0)): Option[LD2Streams.LimitOrder] =
    Try(sizeLimitFillUnchecked(state, pair, others, limit, buyLitX)).toOption.flatten

  private def sizeLimitFillUnchecked(state: ChainState,
                                     pair: (Array[Byte], Array[Byte]),
                                     others: Seq[LD2Orders.Fill],
                                     limit: LD2Streams.LimitOrder,
                                     buyLitX: BigInt): Option[LD2Streams.LimitOrder] = {
    val params = state.singleton.params
    val onPair = state.entriesOnPair(pair._1, pair._2)
    val live   = state.liveOnPair(pair._1, pair._2)
    val sellsX = limit.sellsCanonicalX
    val terms  = limit.limit
    val baseX  = others.filter(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum
    val baseY  = others.filterNot(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum
    val named  = terms.venues.map(_.toString).toSet

    def meets(fill: Long): Boolean =
      terms.fits(fill) && meetsBeside(fill, BigInt(0)) && (buyLitX <= 0 || meetsBeside(fill, buyLitX))

    def meetsBeside(fill: Long, extraX: BigInt): Boolean = Try {
      val ox    = (if (sellsX) baseX + fill else baseX) + extraX
      val oy    = if (sellsX) baseY else baseY + fill
      val probe = LD2Settlement.batch(params, onPair, ox, oy, Seq.empty)
      val legs =
        if (probe.dust) Vector.empty
        else if (probe.residualX > 0) splitResidual(params, onPair, live, probe.residualX.toLong, sellsX = true).get
        else if (probe.residualY > 0) splitResidual(params, onPair, live, probe.residualY.toLong, sellsX = false).get
        else Vector.empty
      val owed = LD2Settlement.batch(params, onPair, ox, oy, legs.map(_.toSettlementLeg)).owedFor(BigInt(fill), sellsX)
      val ref = onPair.foldLeft(BigInt(0)) { (best, e) =>
        if (named(new ErgoId(e.id).toString)) best.max(e.quote(BigInt(fill), sellsX)) else best
      }
      owed >= terms.minOutBig(fill) && owed * 10000L >= ref * (10000L - terms.maxDropBps)
    }.getOrElse(false)

    if (meets(terms.left)) Some(limit.withFill(terms.left))
    else if (!meets(limit.leastFill)) None
    else {
      var lo    = limit.leastFill
      var hi    = terms.left
      var steps = 0
      while (hi - lo > 1L && steps < MaxLimitSizingSteps) {
        val mid = lo + (hi - lo) / 2
        if (meets(mid)) lo = mid else hi = mid
        steps += 1
      }
      val fill = math.min(lo, terms.left - terms.minFill)
      if (fill >= limit.leastFill) Some(limit.withFill(fill)) else None
    }
  }

  // ── Equal-marginal-rate residual splitting ─────────────────────────────────────────────────────

  /** Compare executable single venues and splits by the residual output the trader retains.
   * The contract bounds post-swap spots. The output curve's derivative gives a second split
   * to try inside those bounds when fees differ.
   */
  def splitResidual(params: LD2Settlement.Params,
                    onPair: Seq[LD2Settlement.Entry],
                    liveVenues: Seq[Venue],
                    residualIn: Long,
                    sellsX: Boolean): Option[Vector[PlannedLeg]] = {
    if (residualIn <= 0L) return Some(Vector.empty)

    val liveV2 = liveVenues.filter(v => !v.onePerTx && v.entry.usable(sellsX) && v.maxInput(sellsX) > 0L)
      .sortBy(_.idHex).toVector
    val liveDex = liveVenues.filter(v => v.onePerTx && v.entry.usable(sellsX) && v.maxInput(sellsX) > 0L)
      .sortBy(v => (-spotRatio(v.entry, sellsX), v.idHex)).toVector

    val eligibleDex = liveDex.filter { dex =>
      onPair.forall { rival =>
        !rival.onePerTx || rival.sameVenue(dex.entry) || !rival.usable(sellsX) ||
          LD2Settlement.rateAtLeast(dex.entry, rival, sellsX, params.bestExecutionBps)
      }
    }
    def leg(v: Venue, amount: Long): Option[PlannedLeg] = {
      if (amount <= 0L || amount > v.maxInput(sellsX)) None
      else v.previewSwap(amount, sellsX).map(q => PlannedLeg(v, sellsX, amount, q._1))
    }
    val singles = (liveV2 ++ eligibleDex).flatMap(leg(_, residualIn)).map(Vector(_))
    // At a V1 fee step the final unit can produce nothing. Try it on another pool instead.
    val edgeSplits = singles.collect { case Vector(l @ PlannedLeg(_: V1HubVenue, _, _, _)) => l }
      .flatMap { full =>
        leg(full.venue, residualIn - 1L).filter(_.amountOut == full.amountOut).toVector.flatMap { shorter =>
          liveV2.flatMap(leg(_, 1L)).map(other => Vector(shorter, other))
        }
      }
    // One slot-zero venue per split. Try each eligible slot-zero venue, and when another legacy
    // venue stays untouched on the pair also try band-capped V2 splits so every traded V2 leg
    // finishes strictly between the traded slot-zero venue and the untouched legacy venue.
    val dexChoices = eligibleDex.take(4)
    val sets = Vector(liveV2) ++ dexChoices.map(d => liveV2 :+ d)
    val splits = sets.filter(_.size > 1).flatMap(waterFill(_, residualIn, sellsX))
    val x = if (sellsX) BigInt(residualIn) else BigInt(0)
    val y = if (sellsX) BigInt(0) else BigInt(residualIn)

    def pickBest(candidates: Vector[Vector[PlannedLeg]]): Option[Vector[PlannedLeg]] =
      candidates.map { legs =>
        val batch = LD2Settlement.batch(params, onPair, x, y, legs.map(_.toSettlementLeg))
        (legs, batch)
      }.sortBy { case (legs, batch) => (-batch.traderRouted, legs.size, -batch.routeOut) }
        .collectFirst { case (legs, batch) if {
          val after = applyToEntries(onPair, legs)
          batch.bestExecution(after) && batch.noGap(after)
        } => legs }

    val baseCandidates = singles ++ edgeSplits ++ splits ++ splits.flatMap(refineSplit(_, sellsX))
    pickBest(baseCandidates).orElse {
      // Only compute band-capped V2 splits when unconstrained splits fail bestExecution/noGap
      // against an untouched legacy venue on the same pair.
      if (liveV2.isEmpty) None
      else {
        val bandCapped = dexChoices.flatMap { dex =>
          val hasUntouchedLegacy = onPair.exists(o => !o.isV2 && !o.sameVenue(dex.entry) && o.inRange)
          if (!hasUntouchedLegacy) Vector.empty
          else Vector(0L, params.bestExecutionBps).distinct.flatMap(tol =>
            bandCappedSplit(liveV2, dex, residualIn, sellsX, tol))
        }
        pickBest(bandCapped)
      }
    }
  }

  /** For input reserve X, output reserve Y and fee multiplier f, equal derivatives give
   * input = t * sqrt(X * Y / f) - X / f. Keep the water fill's active set and verify each
   * integer allocation against the actual swaps, including the V1 input fee staircase.
   */
  private def refineSplit(legs: Vector[PlannedLeg], sellsX: Boolean): Vector[Vector[PlannedLeg]] = {
    if (legs.size < 2) return Vector.empty
    val scale = BigInt(1) << 96
    val total = legs.map(l => BigInt(l.amountIn)).sum
    val caps = legs.map(_.venue.maxInput(sellsX))
    def sideFee(hub: V1HubVenue): Long = if (sellsX) hub.pool.ergFeeNum else hub.pool.tokenFeeNum
    val hub = legs.zipWithIndex.collectFirst {
      case (PlannedLeg(h: V1HubVenue, _, _, _), i) => (i, sideFee(h))
    }
    val curves = legs.map { leg =>
      val e = leg.venue.entry
      val x = BigInt(e.curX) + e.virtualX
      val y = BigInt(e.curY) + e.virtualY
      val (in, out) = if (sellsX) (x, y) else (y, x)
      val fee = leg.venue match {
        case h: V1HubVenue => h.pool.dexFeeNum * (10000L - sideFee(h))
        case _             => e.feeNum * 10000L
      }
      if (fee <= 0L || in <= 0 || out <= 0) return Vector.empty
      val offset = in * scale * 100000000 / fee
      val weight = BigInt((offset * out * scale).bigInteger.sqrt())
      (offset, weight)
    }
    val budget = total * scale + curves.map(_._1).sum
    val weights = curves.map(_._2).sum
    val shares = curves.map { case (offset, weight) => (budget * weight / weights - offset) / scale }
    if (shares.exists(_ <= 0)) return Vector.empty
    val remainder = (total - shares.sum).toInt
    val base = shares.indices.map(i => shares(i) + (if (i < remainder) 1 else 0)).toVector

    // Immediately before a V1 fee increment, the same traded input costs one less raw unit.
    // Probe a fixed neighbourhood there, sharing the difference over the other legs.
    val probes = hub.toVector.flatMap { case (hubIndex, rate) =>
      if (rate <= 0L) Vector.empty
      else {
        val n = base(hubIndex)
        val edge = ((n * rate / 10000 + 1) * 10000 - 1) / rate
        (0 until 8).map { step =>
          val delta = edge - step - n
          val count = legs.size - 1
          base.indices.map { i =>
            val j = if (i < hubIndex) i else i - 1
            if (i == hubIndex) n + delta
            else base(i) - (delta * (j + 1) / count - delta * j / count)
          }.toVector
        }
      }
    }
    (base +: probes).flatMap { amounts =>
      val planned = legs.indices.flatMap { i =>
        val a = amounts(i)
        if (a <= 0 || a > caps(i)) None
        else legs(i).venue.previewSwap(a.toLong, sellsX).map(q => legs(i).copy(amountIn = a.toLong, amountOut = q._1))
      }.toVector
      if (planned.size == legs.size) Some(planned) else None
    }
  }

  /**
   * Split `amount` across `v2s :+ dex` while capping each V2 leg strictly inside `dex`'s post-swap
   * raw price (and within `spotTolBps` of `dex`'s post-swap spot) so `dex` bridges `noGap` against
   * any untouched legacy venue on the pair.
   */
  private def bandCappedSplit(v2s: Vector[Venue],
                              dex: Venue,
                              amount: Long,
                              sellsX: Boolean,
                              spotTolBps: Long): Option[Vector[PlannedLeg]] = {
    val maxDex = math.min(dex.maxInput(sellsX), amount)
    if (maxDex <= 0L) return None

    def afterEntry(v: Venue, dx: Long): Option[LD2Settlement.Entry] =
      if (dx <= 0L) Some(v.entry)
      else v.previewSwap(dx, sellsX).map { case (_, nx, ny) => v.entry.copy(curX = nx, curY = ny) }

    def insideBound(vAfter: LD2Settlement.Entry, dexAfter: LD2Settlement.Entry): Boolean = {
      val priceOk = if (sellsX) LD2Settlement.priceAbove(vAfter, dexAfter)
        else LD2Settlement.priceAbove(dexAfter, vAfter)
      priceOk && LD2Settlement.rateAtLeast(vAfter, dexAfter, sellsX, spotTolBps)
    }

    def maxV2For(v: Venue, dexAfter: LD2Settlement.Entry, limit: Long): Long = {
      val cap = math.min(v.maxInput(sellsX), limit)
      if (cap <= 0L || !insideBound(v.entry, dexAfter)) 0L
      else if (afterEntry(v, cap).exists(insideBound(_, dexAfter))) cap
      else {
        var lo = 0L
        var hi = cap
        while (lo < hi) {
          val mid = lo + (hi - lo + 1L) / 2L
          if (afterEntry(v, mid).exists(insideBound(_, dexAfter))) lo = mid else hi = mid - 1L
        }
        lo
      }
    }

    def capsAt(dxDex: Long): Option[(LD2Settlement.Entry, Vector[Long])] =
      afterEntry(dex, dxDex).map { dexAfter =>
        val rem = amount - dxDex
        dexAfter -> v2s.map(maxV2For(_, dexAfter, rem))
      }

    // Check feasibility at maxDex first; find the smallest dxDex where dxDex + sum(caps) >= amount.
    if (capsAt(maxDex).forall { case (_, caps) => BigInt(maxDex) + caps.map(BigInt(_)).sum < BigInt(amount) })
      return None

    var lo = 1L
    var hi = maxDex
    while (lo < hi) {
      val mid = lo + (hi - lo) / 2L
      val ok = capsAt(mid).exists { case (_, caps) => BigInt(mid) + caps.map(BigInt(_)).sum >= BigInt(amount) }
      if (ok) hi = mid else lo = mid + 1L
    }

    val dxDex = lo
    val remV2 = amount - dxDex
    for {
      (dexOut, _, _) <- dex.previewSwap(dxDex, sellsX)
      (_, v2Caps)    <- capsAt(dxDex)
      dexLeg = PlannedLeg(dex, sellsX, dxDex, dexOut)
      allLegs <- if (remV2 <= 0L) Some(Vector(dexLeg))
                 else waterFill(v2s, remV2, sellsX, Some(v2Caps)).map(dexLeg +: _)
    } yield allLegs
  }

  /**
   * Equal-marginal-rate water-filling across `candidates` for exact total input `amount`.
   *
   * Each venue's post-swap spot rate `afterSpot(v, dx)` is monotone non-increasing in `dx` up to
   * its real-output edge `maxInput`. Outer binary search over a normalized target rate `t / 2^60`
   * finds the equilibrium frontier. Each step searches only between the shares its neighbours gave.
   */
  private def waterFill(candidates: Vector[Venue],
                        amount: Long,
                        sellsX: Boolean,
                        maxCaps: Option[Vector[Long]] = None): Option[Vector[PlannedLeg]] = {
    val caps = candidates.indices.map { i =>
      val venueCap = maxCaps.fold(candidates(i).maxInput(sellsX))(c => math.min(c(i), candidates(i).maxInput(sellsX)))
      math.min(venueCap, amount)
    }.toVector
    if (caps.map(BigInt(_)).sum < BigInt(amount)) return None

    def afterSpot(v: Venue, dx: Long): (BigInt, BigInt) =
      if (dx <= 0L) v.entry.spot(sellsX)
      else v.previewSwap(dx, sellsX) match {
        case Some((_, nx, ny)) => v.entry.copy(curX = nx, curY = ny).spot(sellsX)
        case None              => (BigInt(0), BigInt(1))
      }

    // Normalize target rate against the highest starting spot rate across candidates.
    val (hiNum, hiDen) = candidates.map(_.entry.spot(sellsX)).maxBy { case (n, d) =>
      BigDecimal(n) / BigDecimal(d)
    }
    val scaleT: BigInt = BigInt(1) << 60

    def rateGeq(spot: (BigInt, BigInt), t: BigInt): Boolean =
      spot._1 * hiDen * scaleT >= hiNum * t * spot._2

    def ratio(spot: (BigInt, BigInt)): Double = spot._1.toDouble / spot._2.toDouble

    // Input-side reserve of each venue, virtual offset included.
    val reservesIn = candidates.map { v =>
      if (sellsX) v.entry.curX.toDouble + v.entry.virtualX.toDouble else v.entry.curY.toDouble + v.entry.virtualY.toDouble
    }

    // Largest dx in [least, most] whose post-swap spot rate stays >= (hiNum * t) / (hiDen * scaleT), where
    // `least` and `most` are the venue's shares at a higher and a lower target. The input-side reserve grows
    // in line with 1 / sqrt(rate), so a guess from that, corrected once, starts the search beside its answer.
    def shareAt(idx: Int, t: BigInt, least: Long, most: Long): Long = {
      val v = candidates(idx)
      if (least >= most) most
      else if (t <= 0) most
      else if (least == 0L && !rateGeq(afterSpot(v, 0L), t)) 0L
      else if (rateGeq(afterSpot(v, most), t)) most
      else {
        // The rate holds at `lo` and has fallen below the target at `hi`.
        var lo = least
        var hi = most
        val target = ratio(hiNum -> hiDen) * (t.toDouble / scaleT.toDouble)
        def towards(from: Long): Long = {
          val grown = (reservesIn(idx) + from) * math.sqrt(ratio(afterSpot(v, from)) / target) - reservesIn(idx)
          math.max(lo + 1L, math.min(hi - 1L, grown.toLong))
        }
        if (hi - lo > 16L) {
          var probe = towards(towards(lo))
          var step  = 1L
          var open  = true
          while (open && hi - lo > 1L) {
            val holds = rateGeq(afterSpot(v, probe), t)
            if (holds) lo = probe else hi = probe
            val next = if (holds) lo + step else hi - step
            open = next > lo && next < hi
            probe = next
            step *= 8L
          }
        }
        while (hi - lo > 1L) {
          val mid = lo + (hi - lo) / 2L
          if (rateGeq(afterSpot(v, mid), t)) lo = mid else hi = mid
        }
        lo
      }
    }

    def sharesAt(t: BigInt, least: Vector[Long], most: Vector[Long]): Vector[Long] =
      candidates.indices.map(i => shareAt(i, t, least(i), most(i))).toVector

    // Find the smallest t in [0, scaleT] such that sum(sharesAt(t)) <= amount. `least` holds the shares at
    // hiT and `most` those one step below loT, or the caps at 0.
    var loT = BigInt(0)
    var hiT = scaleT
    var most  = caps
    var least = sharesAt(scaleT, caps.map(_ => 0L), caps)
    while (loT < hiT) {
      val midT   = (loT + hiT) >> 1
      val shares = sharesAt(midT, least, most)
      if (shares.map(BigInt(_)).sum <= BigInt(amount)) { hiT = midT; least = shares }
      else { loT = midT + 1; most = shares }
    }

    val baseSum    = least.map(BigInt(_)).sum
    var rem        = (BigInt(amount) - baseSum).toLong

    // Distribute any discrete frontier gap proportionally to the jump across [loT, loT - 1].
    val adjusted = least.toArray
    if (rem > 0L) {
      val deltas    = candidates.indices.map(i => math.max(0L, math.min(caps(i), most(i)) - adjusted(i)))
      val deltaSum  = deltas.map(BigInt(_)).sum
      if (deltaSum > 0) {
        for (i <- candidates.indices) {
          val add = (BigInt(rem) * deltas(i) / deltaSum).toLong
          val bounded = math.min(add, caps(i) - adjusted(i))
          adjusted(i) += bounded
          rem -= bounded
        }
      }
      // Assign the last few single units greedily to the venue with the best post-swap rate.
      var guard = candidates.size * 4 + 16
      while (rem > 0L && guard > 0) {
        val bestIdx = candidates.indices.filter(i => adjusted(i) < caps(i)).sortBy { i =>
          val (n, d) = afterSpot(candidates(i), adjusted(i) + 1L)
          (-BigDecimal(n) / BigDecimal(d), i)
        }.headOption
        bestIdx match {
          case Some(idx) =>
            adjusted(idx) += 1L
            rem -= 1L
            guard -= 1
          case None =>
            guard = 0
        }
      }
    }

    if (rem != 0L) return None

    val legs = candidates.indices.flatMap { i =>
      val share = adjusted(i)
      if (share <= 0L) None
      else candidates(i).previewSwap(share, sellsX).map { case (out, _, _) =>
        PlannedLeg(candidates(i), sellsX, share, out)
      }
    }.toVector

    if (legs.map(l => BigInt(l.amountIn)).sum == BigInt(amount) && legs.forall(_.amountOut > 0L)) Some(legs)
    else None
  }

  // ── Pure arbitrage planning & noGap validation ─────────────────────────────────────────────────

  /**
   * Plan a pure cross-venue arbitrage batch (zero customer orders) on one canonical pair across
   * two or more live venues when prices sit outside the no-arb band, with at most one
   * one-per-transaction venue (ErgoDEX or the V1 hub).
   *
   * Evaluates every profitable 2-venue pair and, when 3+ venues exist on the pair, multi-venue
   * equilibrium water-filling across all V2 and Mew venues (alone or with one one-per-transaction
   * venue), returning the highest-surplus plan that satisfies `noGap` against `onPair`.
   */
  def planArbitrage(params: LD2Settlement.Params,
                    onPair: Seq[LD2Settlement.Entry],
                    liveVenues: Seq[Venue],
                    minSurplusX: Long = 1L): Option[Vector[PlannedLeg]] = {
    val pairPlans = planTwoVenueArbitrage(params, onPair, liveVenues, minSurplusX)
    val multiPlans =
      if (liveVenues.count(_.entry.inRange) < 3) Seq.empty
      else {
        val inRange = liveVenues.filter(_.entry.inRange)
        val v2Only  = inRange.filterNot(_.onePerTx)
        val legacies = inRange.filter(_.onePerTx)
        val subsets =
          (if (v2Only.size >= 3) Seq(v2Only) else Seq.empty) ++
          legacies.collect { case leg if v2Only.size >= 2 => v2Only :+ leg }
        subsets.flatMap(planMultiVenueArbitrage(params, onPair, _, minSurplusX))
      }

    (pairPlans ++ multiPlans).sortBy { case (surplus, legs) => (-surplus, legs.size) }.headOption.map(_._2)
  }

  /**
   * The most an arb sells into `v`: four times the input reserve it trades on, virtual offset included,
   * and never past the amount that empties its output side.
   */
  private def arbCap(v: Venue, sellsX: Boolean): Long = {
    val reserve = if (sellsX) BigInt(v.entry.curX) + v.entry.virtualX else BigInt(v.entry.curY) + v.entry.virtualY
    (reserve * 4).max(BigInt(1)).min(BigInt(v.maxInput(sellsX))).toLong
  }

  /** Two arb legs, the canonical X they leave over, and whether they end inside the two venues' band. */
  private final case class TwoLegArb(surplusX: Long, legs: Vector[PlannedLeg], closed: Boolean)

  /**
   * The profitable two-venue arbitrages on one pair: two live venues outside their combined fee
   * band ([[LD2Settlement.bandAbove]]), not both one-per-transaction, each plan yielding positive
   * canonical X surplus and satisfying `noGap` against `onPair`.
   *
   * Each takes the smallest input with the most surplus. Outputs are whole units, so surplus is flat
   * over a stretch of inputs and that one can end a rounding hair outside the band. The plan is then
   * the smallest larger input that ends inside it.
   */
  private def planTwoVenueArbitrage(params: LD2Settlement.Params,
                                    onPair: Seq[LD2Settlement.Entry],
                                    liveVenues: Seq[Venue],
                                    minSurplusX: Long): Seq[(Long, Vector[PlannedLeg])] = {
    val candidates = for {
      a <- liveVenues if a.entry.inRange
      b <- liveVenues if b.entry.inRange && a.idHex != b.idHex && !(a.onePerTx && b.onePerTx)
      if LD2Settlement.bandAbove(a.entry, b.entry)
    } yield (a, b)

    candidates.flatMap { case (highYPerX, lowYPerX) =>
      // Selling X into highYPerX buys cheap Y; selling that Y into lowYPerX recovers more X.
      val maxX = arbCap(highYPerX, sellsX = true)
      val maxY = lowYPerX.maxInput(sellsX = false)
      if (maxX <= 1L || maxY <= 0L) None
      else {
        // Y past what empties lowYPerX of X is left over, for the rollup.
        def arbAt(dx: Long): Option[TwoLegArb] =
          for {
            (outY, highX, highY) <- highYPerX.previewSwap(dx, sellsX = true)
            if outY > 0L
            soldY = math.min(outY, maxY)
            (outX, lowX, lowY) <- lowYPerX.previewSwap(soldY, sellsX = false)
          } yield TwoLegArb(
            surplusX = outX - dx,
            legs = Vector(PlannedLeg(highYPerX, sellsX = true, dx, outY), PlannedLeg(lowYPerX, sellsX = false, soldY, outX)),
            closed = highY <= 0L || lowX <= 0L || !LD2Settlement.bandAbove(
              highYPerX.entry.copy(curX = highX, curY = highY), lowYPerX.entry.copy(curX = lowX, curY = lowY))
          )
        def takes(arb: TwoLegArb): Boolean = arb.surplusX >= minSurplusX && noGap(params, onPair, arb.legs)

        // Ternary search on the unimodal surplus curve, then local refinement.
        var lo = 1L
        var hi = maxX
        while (hi - lo > 64L) {
          val m1 = lo + (hi - lo) / 3L
          val m2 = hi - (hi - lo) / 3L
          val s1 = arbAt(m1).fold(Long.MinValue)(_.surplusX)
          val s2 = arbAt(m2).fold(Long.MinValue)(_.surplusX)
          if (s1 < s2) lo = m1 else hi = m2
        }
        val best = (lo to hi).flatMap(dx => arbAt(dx).map(dx -> _))
          .sortBy { case (dx, arb) => (-arb.surplusX, dx) }
          .headOption

        best.filter(_._2.surplusX >= minSurplusX).flatMap { case (dx, arb) =>
          if (takes(arb)) Some(arb)
          else if (arb.closed || dx >= maxX) None
          else {
            // Prices only converge as the input grows, so the band closes once.
            var open   = dx
            var closed = maxX
            while (closed - open > 1L) {
              val mid = open + (closed - open) / 2L
              if (arbAt(mid).forall(_.closed)) closed = mid else open = mid
            }
            arbAt(closed).filter(takes)
          }
        }.map(arb => (arb.surplusX, arb.legs))
      }
    }
  }

  /**
   * Water-filling multi-venue arbitrage across `poolSet` (all in-range, at most one
   * one-per-transaction venue).
   * Bisects the common Y-per-X equilibrium price `p` where total Y bought from high-priced venues
   * equals total Y sold into low-priced venues, then balances Y to the exact single raw unit.
   */
  private def planMultiVenueArbitrage(params: LD2Settlement.Params,
                                      onPair: Seq[LD2Settlement.Entry],
                                      poolSet: Seq[Venue],
                                      minSurplusX: Long): Option[(Long, Vector[PlannedLeg])] = {
    def sellXRate(e: LD2Settlement.Entry, curX: Long, curY: Long): Double = {
      val sx = curX.toDouble + e.virtualX.toDouble
      val sy = curY.toDouble + e.virtualY.toDouble
      if (curY <= 0L || sx <= 0.0) 0.0 else (e.feeNum.toDouble / 10000.0) * (sy / sx)
    }
    def buyXPrice(e: LD2Settlement.Entry, curX: Long, curY: Long): Double = {
      val sx = curX.toDouble + e.virtualX.toDouble
      val sy = curY.toDouble + e.virtualY.toDouble
      if (curX <= 0L || sy <= 0.0 || e.feeNum <= 0L) Double.PositiveInfinity
      else (10000.0 / e.feeNum.toDouble) * (sy / sx)
    }

    val maxSellRate = poolSet.map(v => sellXRate(v.entry, v.entry.curX, v.entry.curY)).max
    val minBuyPrice = poolSet.map(v => buyXPrice(v.entry, v.entry.curX, v.entry.curY)).min
    if (!(maxSellRate > minBuyPrice) || minBuyPrice.isInfinite || maxSellRate <= 0.0) return None

    def buyYAt(v: Venue, targetP: Double): (Long, Long) = {
      if (sellXRate(v.entry, v.entry.curX, v.entry.curY) <= targetP) (0L, 0L)
      else {
        val cap = arbCap(v, sellsX = true)
        var lo = 0L
        var hi = cap
        while (lo < hi) {
          val mid = lo + (hi - lo + 1L) / 2L
          val above = v.previewSwap(mid, sellsX = true).exists { case (outY, nx, ny) =>
            outY > 0L && ny > 0L && sellXRate(v.entry, nx, ny) > targetP
          }
          if (above) lo = mid else hi = mid - 1L
        }
        val dx = (lo + 1L).min(cap)
        if (dx <= 0L) (0L, 0L)
        else v.previewSwap(dx, sellsX = true).fold((0L, 0L)) { case (outY, _, _) =>
          if (outY > 0L) (dx, outY) else (0L, 0L)
        }
      }
    }

    def sellYAt(v: Venue, targetP: Double): (Long, Long) = {
      if (buyXPrice(v.entry, v.entry.curX, v.entry.curY) >= targetP) (0L, 0L)
      else {
        val cap = arbCap(v, sellsX = false)
        var lo = 0L
        var hi = cap
        while (lo < hi) {
          val mid = lo + (hi - lo + 1L) / 2L
          val below = v.previewSwap(mid, sellsX = false).exists { case (outX, nx, ny) =>
            outX > 0L && nx > 0L && buyXPrice(v.entry, nx, ny) < targetP
          }
          if (below) lo = mid else hi = mid - 1L
        }
        val dy = (lo + 1L).min(cap)
        if (dy <= 0L) (0L, 0L)
        else v.previewSwap(dy, sellsX = false).fold((0L, 0L)) { case (outX, _, _) =>
          if (outX > 0L) (dy, outX) else (0L, 0L)
        }
      }
    }

    var loP = minBuyPrice
    var hiP = maxSellRate
    var iter = 0
    while (iter < 64 && hiP > loP) {
      val midP = loP + (hiP - loP) * 0.5
      val yBought = poolSet.map(v => BigInt(buyYAt(v, midP)._2)).sum
      val ySold   = poolSet.map(v => BigInt(sellYAt(v, midP)._1)).sum
      if (yBought > ySold) loP = midP else hiP = midP
      iter += 1
    }

    // Try both ends of the final bracket so discrete rounding cannot miss a clean balance point.
    val candidates = Seq(loP, (loP + hiP) * 0.5, hiP).flatMap { eqP =>
      var buyLegs = poolSet.flatMap { v =>
        val (dx, outY) = buyYAt(v, eqP)
        if (dx > 0L && outY > 0L) Some((v, dx, outY)) else None
      }.toVector
      val buyIds = buyLegs.map(_._1.idHex).toSet
      val sellCandidates = poolSet.filterNot(v => buyIds(v.idHex))
      var sellLegs = sellCandidates.flatMap { v =>
        val (dy, outX) = sellYAt(v, eqP)
        val cap = arbCap(v, sellsX = false)
        if (dy > 0L && outX > 0L) Some((v, dy, outX, cap)) else None
      }.toVector

      if (buyLegs.isEmpty || sellLegs.isEmpty) None
      else {
        // Ensure total Y bought fits within the selling venues' combined input capacity.
        val maxSellCap = sellLegs.map(l => BigInt(l._4)).sum
        var totalY = buyLegs.map(l => BigInt(l._3)).sum
        if (totalY > maxSellCap && maxSellCap > 0) {
          val scale = BigDecimal(maxSellCap) / BigDecimal(totalY)
          buyLegs = buyLegs.flatMap { case (v, dx, _) =>
            val scaledDx = (BigDecimal(dx) * scale).longValue.max(0L).min(dx)
            if (scaledDx <= 0L) None
            else v.previewSwap(scaledDx, sellsX = true).collect { case (outY, _, _) if outY > 0L => (v, scaledDx, outY) }
          }
          totalY = buyLegs.map(l => BigInt(l._3)).sum
        }

        // Adjust sellLegs so sum(dy) == totalY exactly (netY == 0).
        var sellSum = sellLegs.map(l => BigInt(l._2)).sum
        var guard = 0
        while (sellSum != totalY && sellLegs.nonEmpty && guard < 128) {
          val diff = totalY - sellSum
          if (diff > 0) {
            val ranked = sellLegs.indices.filter(i => sellLegs(i)._2 < sellLegs(i)._4)
              .sortBy { i =>
                val (v, dy, _, _) = sellLegs(i)
                v.previewSwap(dy, sellsX = false).fold(Double.PositiveInfinity) { case (_, nx, ny) =>
                  buyXPrice(v.entry, nx, ny)
                }
              }
            if (ranked.isEmpty) guard = 128
            else {
              val idx = ranked.head
              val (v, dy, _, cap) = sellLegs(idx)
              val step = diff.min(BigInt(cap - dy)).toLong
              v.previewSwap(dy + step, sellsX = false) match {
                case Some((outX, _, _)) if outX > 0L =>
                  sellLegs = sellLegs.updated(idx, (v, dy + step, outX, cap))
                  sellSum += step
                case _ => guard = 128
              }
            }
          } else {
            val needTrim = -diff
            val ranked = sellLegs.indices.sortBy { i =>
              val (v, dy, _, _) = sellLegs(i)
              -v.previewSwap(dy, sellsX = false).fold(0.0) { case (_, nx, ny) =>
                buyXPrice(v.entry, nx, ny)
              }
            }
            val idx = ranked.head
            val (v, dy, _, cap) = sellLegs(idx)
            val nextDy = (BigInt(dy) - needTrim).max(BigInt(0)).toLong
            val trimmed = dy - nextDy
            if (nextDy == 0L) {
              sellLegs = sellLegs.patch(idx, Nil, 1)
              sellSum -= trimmed
            } else {
              v.previewSwap(nextDy, sellsX = false) match {
                case Some((outX, _, _)) if outX > 0L =>
                  sellLegs = sellLegs.updated(idx, (v, nextDy, outX, cap))
                  sellSum -= trimmed
                case _ =>
                  sellLegs = sellLegs.patch(idx, Nil, 1)
                  sellSum -= dy
              }
            }
          }
          guard += 1
        }

        if (buyLegs.isEmpty || sellLegs.isEmpty || sellSum != totalY) None
        else {
          val totalXIn  = buyLegs.map(l => BigInt(l._2)).sum
          val totalXOut = sellLegs.map(l => BigInt(l._3)).sum
          val surplus   = totalXOut - totalXIn
          if (surplus < minSurplusX || !surplus.isValidLong) None
          else {
            val legs = buyLegs.map { case (v, dx, outY) => PlannedLeg(v, sellsX = true, dx, outY) } ++
              sellLegs.map { case (v, dy, outX, _) => PlannedLeg(v, sellsX = false, dy, outX) }
            if (legs.size >= 3 && legs.count(_.venue.onePerTx) <= 1 &&
              noGap(params, onPair, legs)) Some((surplus.toLong, legs))
            else None
          }
        }
      }
    }

    candidates.sortBy { case (surplus, legs) => (-surplus, legs.size) }.headOption
  }

  /**
   * Off-chain mirror of `LD2_SettlementLogic`'s no-gap check for `legs` traded against the listed
   * entries `onPair`, as [[LD2Settlement.Batch.noGap]] applies it after the batch.
   */
  def noGap(params: LD2Settlement.Params,
            onPair: Seq[LD2Settlement.Entry],
            legs: Seq[PlannedLeg]): Boolean =
    LD2Settlement.batch(params, onPair, 0, 0, legs.map(_.toSettlementLeg))
      .noGap(applyToEntries(onPair, legs))

  // ── Batch construction ─────────────────────────────────────────────────────────────────────────

  /**
   * Plan and build one settlement batch transaction for canonical pair `pair`.
   *
   * Automatically:
   *  - fills `orders`: `LD2_Order` boxes, `LD2_StreamOrder` chunks, and `LD2_ChainOrder` hops
   *    ([[LD2Orders.Fill]])
   *  - crosses orders at the pair's midpoint when both sides have orders
   *  - splits any residual at equal marginal rates via [[splitResidual]] (unless `explicitLegs`
   *    is supplied, e.g. from [[planArbitrage]]); a dust residual no venue can route goes to the
   *    rollup and nothing swaps
   *  - appends deposit-only legs for mandatory major eligible V2 venues (`plan.majors`) and for
   *    earlier V2 pools owed by finishing chains or released `surpluses` (on any pair when live
   *    and permitted by `deliverPoolIds`), parking remaining earlier dues plus rollup top-ups in
   *    `LD2_ChainSurplus` boxes
   *  - checks order limits (`minOut`, `maxDropBps`, listed `venues`, the Lithos fee tier), chain
   *    direct-pair `maxDropBps`, the block's direction lock, `bestExecution` and `noGap`
   *  - pays the rollup's ERG into an ERG-only fee box and each of its tokens (on-pair and any
   *    off-pair surplus tokens), with any integer rounding left in the batch, into one fee auction
   *    under the terms the logic pins
   *  - sells `buyLits` (ERG/LIT batches only) with one LIT payout per producer, sells `external`,
   *    and makes the producer's LD2_BuyLit box for ERG-only orders, last-hop ERG-only chain fee
   *    tiers, and the external order
   *
   * A one-per-transaction leg (ErgoDEX or the V1 hub) needs input and output 0, so with one the
   * singleton moves to index 1. Mew legs sit among the V2 legs, each naming its successor in its
   * own CTX(0). Inputs: `[legacy?, singleton, V2 and Mew legs, orders, surpluses, LD2_BuyLit boxes,
   * external, funding]`. Outputs: `[legacy?, singleton, V2 and Mew legs, order/stream/last-hop-chain
   * payouts, carry outputs (stream successors/refunds, chain continuations, created/kept surplus
   * boxes), rollup boxes, LD2_BuyLit box, LD2_BuyLit payouts, external]`.
   */
  def buildBatch(ctx: BlockchainContext,
                 scripts: LD2Scripts.Compiled,
                 state: ChainState,
                 guardData: GuardData,
                 pair: (Array[Byte], Array[Byte]),
                 orders: Seq[LD2Orders.Fill],
                 producerFunding: Seq[InputUTXO],
                 producerChange: Address,
                 height: Int,
                 explicitLegs: Option[Vector[PlannedLeg]] = None,
                 preHeader: Option[PreHeader] = None,
                 fee: Long = 0L,
                 buyLits: Seq[LD2BuyLits.BuyLitBox] = Seq.empty,
                 external: Option[ExternalOrder] = None,
                 surpluses: Seq[LD2Chains.Surplus] = Seq.empty,
                 holdbackOf: Option[(LD2Chains.Chain, Long, LD2Settlement.HopRecord) => Long] = None,
                 deliverPoolIds: Option[Set[String]] = None): Try[BuiltBatch] = Try {
    val (tokenX, tokenY) = pair
    val singleton = state.singleton
    val params = singleton.params
    require(!state.singleton.needsInit(height), "Initialize the settlement singleton before building batches")
    require(LD2Settlement.canonical(tokenX, tokenY), "Batch pair must be in canonical orientation")
    require(producerFunding.nonEmpty, "A settlement batch requires a producer input")
    require(surpluses.map(_.input.id).distinct.size == surpluses.size, "Duplicate surplus box inputs in batch")

    val onPair = state.entriesOnPair(tokenX, tokenY)
    require(onPair.nonEmpty, "No listed venues on this pair")
    val liveVenues = state.liveOnPair(tokenX, tokenY)
    val liveById   = liveVenues.map(v => v.idHex -> v).toMap

    // Validate orders belong to this pair, are not expired, pay the Lithos fee (last hop for chains)
    // and name listed venues (any listed venue for chains; on this pair for orders and streams).
    val pairListedIds = onPair.map(e => new ErgoId(e.id).toString).toSet
    val allListedIds  = state.entries.map(e => new ErgoId(e.id).toString).toSet
    orders.foreach { order =>
      val (opX, opY) = order.canonicalPair
      require(opX.sameElements(tokenX) && opY.sameElements(tokenY), "Order does not match batch pair")
      require(order.fillableAt(height), s"Order ${order.input.id} cannot fill at height $height")
      require(order.settles(params, state.entries),
        s"Order ${order.input.id} pays less than its Lithos execution fee tier")
      val allowedVenues = order match {
        case _: LD2Chains.Chain => allListedIds
        case _                  => pairListedIds
      }
      require(order.terms.venues.forall(v => allowedVenues(v.toString)),
        s"Order ${order.input.id} names an unlisted venue")
    }

    val litBytes = scripts.protocol.litId.getBytes
    val ergLitPair = tokenX.sameElements(LD2Settlement.ErgId) && tokenY.sameElements(litBytes)
    require(buyLits.isEmpty || ergLitPair, "LD2_BuyLit boxes settle only in ERG/LIT batches")
    require(buyLits.isEmpty || LD2Settlement.litPrice(params, state.entries, litBytes).isDefined,
      "LD2_BuyLit boxes need listed ERG/LIT venues over the LIT depth parameter")
    val extX = external.fold(0L)(_.extX)
    val extY = external.fold(0L)(_.extY)
    val buyLitX = buyLits.map(b => BigInt(b.sells)).sum
    val orderedX = orders.filter(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum + buyLitX + extX
    val orderedY = orders.filterNot(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum + extY
    val crossProbe = LD2Settlement.batch(params, onPair, orderedX, orderedY, Seq.empty)
    require(LD2Settlement.validRef(params, onPair, orderedX, orderedY), "Crossing orders need a priced venue on the pair")

    val extAtHead = external.exists(_.headInputs)
    val routableVenues = if (extAtHead) liveVenues.filterNot(_.onePerTx) else liveVenues
    val tradingLegs: Vector[PlannedLeg] = explicitLegs.getOrElse {
      if (crossProbe.dust) Vector.empty
      else if (crossProbe.residualX > 0) {
        splitResidual(params, onPair, routableVenues, crossProbe.residualX.toLong, sellsX = true)
          .getOrElse(throw new IllegalArgumentException("Could not find a best-execution route for X residual"))
      } else if (crossProbe.residualY > 0) {
        splitResidual(params, onPair, routableVenues, crossProbe.residualY.toLong, sellsX = false)
          .getOrElse(throw new IllegalArgumentException("Could not find a best-execution route for Y residual"))
      } else {
        Vector.empty
      }
    }

    // Add deposit-only legs for any mandatory major CoW pools not already trading.
    val tradingIds = tradingLegs.map(_.venue.idHex).toSet
    val majorExtras: Vector[PlannedLeg] =
      if (crossProbe.cowLpX == 0 && crossProbe.cowLpY == 0) Vector.empty
      else crossProbe.majors.toVector.filterNot(e => tradingIds(new ErgoId(e.id).toString)).map { majorEntry =>
        val majorVenue = liveById.getOrElse(
          new ErgoId(majorEntry.id).toString,
          throw new IllegalArgumentException(s"Mandatory CoW major venue ${new ErgoId(majorEntry.id)} is not live")
        )
        PlannedLeg(majorVenue, sellsX = true, amountIn = 0L, amountOut = 0L)
      }

    // Order base legs with any one-per-transaction leg first so hopRecord's V2 pool list matches CTX(9) order.
    val baseLegs        = tradingLegs ++ majorExtras
    val legacyLegs      = baseLegs.filter(_.venue.onePerTx)
    require(legacyLegs.size <= 1, "At most one ErgoDEX pool or V1 hub fits in a transaction")
    require(!extAtHead || legacyLegs.isEmpty, "A slot-0 external order cannot share a batch with an ErgoDEX or V1 hub leg")
    val orderedBaseLegs = legacyLegs ++ baseLegs.filterNot(_.venue.onePerTx)
    val basePlan        = LD2Settlement.batch(params, onPair, orderedX, orderedY, orderedBaseLegs.map(_.toSettlementLeg))
    // A batch with a residual carries no arb, so an out-of-band pair takes its order-less arb batch first.
    require(basePlan.oneWay, "A batch with a residual cannot carry arb legs")
    require(basePlan.validFlow, "Planned legs do not carry exactly the residual")
    require(basePlan.directionKept(tokenX, tokenY, state.directions),
      "The pair already routed the other way in this block")

    // Verify order price limits and minOut against previous-block quotes from each order's venues,
    // and compute chain hop continuations and last-hop route settlements.
    def bestQuote(named: Seq[ErgoId], amount: BigInt, sellsX: Boolean): BigInt = {
      val namedSet = named.map(_.toString).toSet
      onPair.foldLeft(BigInt(0)) { (best, entry) =>
        if (namedSet(new ErgoId(entry.id).toString)) best.max(entry.quote(amount, sellsX)) else best
      }
    }

    sealed trait FillOutcome
    final case class StandardFill(order: LD2Orders.Fill, bought: Long) extends FillOutcome
    final case class ChainHopFill(chain: LD2Chains.Chain, continuation: UTXO) extends FillOutcome
    final case class ChainFinalFill(chain: LD2Chains.Chain, settlement: LD2Settlement.RouteSettlement) extends FillOutcome

    val fillOutcomes: Vector[FillOutcome] = orders.map { order =>
      val sellsX = order.sellsCanonicalX
      val owed   = basePlan.owedFor(BigInt(order.terms.amountIn), sellsX)
      val ref    = bestQuote(order.terms.venues, BigInt(order.terms.amountIn), sellsX)
      require(owed * 10000L >= ref * (10000L - order.terms.maxDropBps),
        s"Order ${order.input.id} payout $owed breaches maxDropBps ${order.terms.maxDropBps}")

      order match {
        case c: LD2Chains.Chain if !c.lastHop =>
          val hopOut = owed.toLong
          require(hopOut >= c.terms.minOut,
            s"Chain ${c.input.id} hop ${c.hop} output $hopOut < step minimum ${c.terms.minOut}")
          val rec0 = basePlan.hopRecord(c.amountIn, sellsX, hopOut, holdback = 0L)
          val hb   = holdbackOf.fold(LD2Chains.estimateHoldback(c, hopOut, rec0, params, state.entries))(_(c, hopOut, rec0))
          val rec  = rec0.copy(holdback = hb)
          ChainHopFill(c, c.continuation(hopOut, hb, rec, height))

        case c: LD2Chains.Chain =>
          val cOwed   = owed.toLong
          val lastRec = basePlan.hopRecord(c.amountIn, sellsX, cOwed, holdback = 0L)
          val settled = LD2Settlement.settleRoute(params, state.entries, c.chain.pathCanonBytes, c.records, lastRec)
          require(settled.finalNet >= BigInt(c.chain.minOut),
            s"Chain ${c.input.id} finalNet ${settled.finalNet} < minOut ${c.chain.minOut}")
          val directRef = LD2Settlement.directReference(state.entries, c.chain.pathCanonBytes.head,
            c.chain.pathCanonBytes.last, c.chain.venues.map(_.getBytes), BigInt(c.chain.originalAmountIn))
          require(settled.finalNet * 10000L >= directRef * (10000L - c.chain.maxDropBps),
            s"Chain ${c.input.id} finalNet ${settled.finalNet} breaches direct maxDropBps ${c.chain.maxDropBps}")
          ChainFinalFill(c, settled)

        case _ =>
          require(owed >= BigInt(order.terms.minOut),
            s"Order ${order.input.id} payout $owed < minOut ${order.terms.minOut}")
          StandardFill(order, owed.toLong)
      }
    }.toVector

    // Append deposit-only V2 legs (on any pair) for live earlier pools owed by finishing chains or
    // released surplus boxes, unless restricted by `deliverPoolIds`.
    val baseLegIds = orderedBaseLegs.map(_.venue.idHex).toSet
    val owedExtraIds: Vector[String] = (
      fillOutcomes.collect { case ChainFinalFill(_, s) => s.earlierDues.map(d => new ErgoId(d._1).toString) }.flatten ++
      surpluses.flatMap(_.shares.map(_.poolId.toString))
    ).distinct.filterNot(baseLegIds)
    val extraDepositLegs: Vector[PlannedLeg] = owedExtraIds.flatMap { pidHex =>
      if (deliverPoolIds.exists(allowed => !allowed(pidHex))) None
      else state.liveV2(pidHex).map(v2 => PlannedLeg(v2, sellsX = true, amountIn = 0L, amountOut = 0L))
    }

    val orderedLegs    = orderedBaseLegs ++ extraDepositLegs
    val settlementLegs = orderedLegs.map(_.toSettlementLeg)
    val settlementOf   = orderedLegs.zip(settlementLegs).toMap
    val legPoolIds     = orderedLegs.map(_.venue.idHex).toSet
    // Recompute plan with all legs so any newly-added on-pair surplus deposit leg gets its CoW share.
    val plan           = LD2Settlement.batch(params, onPair, orderedX, orderedY, settlementLegs)

    // What the external order sells and is owed, per currency, as part of the batch's flows; its
    // sources take `keep` of what it is owed.
    val extOwedX = if (extY > 0L) plan.owedFor(BigInt(extY), sellsX = false) else BigInt(0)
    val extOwedY = if (extX > 0L) plan.owedFor(BigInt(extX), sellsX = true) else BigInt(0)
    val extKeep  = external.fold(BigInt(0))(e => BigInt(e.keep))
    require(extKeep <= extOwedX + extOwedY, "An external order keeps more than it is owed")

    // Resolve finishing chains' surplus boxes/payouts and released surplus boxes' dues/successors.
    val chainSurplusByIdx = scala.collection.mutable.HashMap.empty[Int, UTXO]
    val extraDuesBuf      = Vector.newBuilder[(Array[Byte], Array[Byte], BigInt)]
    val extraRollBuf      = Vector.newBuilder[(Array[Byte], BigInt)]
    var chainFeeErg       = BigInt(0)
    var chainErgOnlyTiers = 0L
    var chainLitFees      = BigInt(0)

    val resolvedFills: Vector[(FillOutcome, Option[UTXO], Seq[UTXO])] = fillOutcomes.zipWithIndex.map {
      case (f @ StandardFill(o, bought), _) =>
        (f, Some(o.settledPayout(bought).setCreationHeight(height)), o.carryOutputs(height))

      case (f @ ChainHopFill(_, cont), _) =>
        (f, None, Seq(cont))

      case (f @ ChainFinalFill(c, settled), idx) =>
        val undelivered = settled.undeliveredEarlierDues(legPoolIds)
        val surplusOpt =
          if (undelivered.isEmpty) None
          else {
            val shares = undelivered.map { case (pid, asset, amt) =>
              LD2Chains.SurplusShare(new ErgoId(pid), asset, amt.toLong)
            }
            Some(LD2Chains.surplusBox(scripts, shares, c.chain.pathCanonBytes.last,
              settled.rollOwed.toLong, c.origin, height).setCreationHeight(height))
          }
        surplusOpt.foreach(s => chainSurplusByIdx.put(idx, s))
        val payout = c.finalPayout(settled, surplusMade = surplusOpt.isDefined).setCreationHeight(height)
        extraDuesBuf ++= settled.legDues(legPoolIds)
        if (surplusOpt.isEmpty) extraRollBuf += (c.chain.pathCanonBytes.last -> settled.rollOwed)
        chainFeeErg += BigInt(settled.tiers) * c.chain.lithosExecFeeErg
        if (!c.chain.paysLit) chainErgOnlyTiers += settled.tiers
        chainLitFees += BigInt(settled.tiers) * c.chain.lithosExecFeeLit
        (f, Some(payout), surplusOpt.toSeq)
    }

    val surplusReleases = surpluses.map(_.planRelease(scripts, legPoolIds, height)).toVector
    surplusReleases.foreach { rel =>
      extraDuesBuf ++= rel.deliveredDues
      extraRollBuf ++= rel.rollupOut
    }

    // The external order's profit, in what it is owed and in what it sells, shared as an arb's surplus.
    external.foreach { e =>
      val owedAsset = if (extY > 0L) tokenX else tokenY
      val soldAsset = if (extY > 0L) tokenY else tokenX
      Seq(owedAsset -> (extOwedX + extOwedY - extKeep), soldAsset -> BigInt(e.surplusIn)).foreach { case (asset, profit) =>
        if (profit > 0) {
          val (lpShares, roll) = plan.profitShares(profit)
          extraDuesBuf ++= lpShares.collect { case (entry, amt) if amt > 0 => (entry.id, asset, amt) }
          if (roll > 0) extraRollBuf += (asset -> roll)
        }
      }
    }
    val extraDues = extraDuesBuf.result()
    val extraRoll = extraRollBuf.result()
    def extraDueIn(poolId: Array[Byte], asset: Array[Byte]): BigInt =
      extraDues.foldLeft(BigInt(0)) { case (sum, (pid, a, amt)) =>
        if (pid.sameElements(poolId) && a.sameElements(asset)) sum + amt else sum
      }
    def extraRollIn(asset: Array[Byte]): BigInt =
      extraRoll.foldLeft(BigInt(0)) { case (sum, (a, amt)) =>
        if (a.sameElements(asset)) sum + amt else sum
      }

    // Data inputs: optional external prefix (e.g. SigmaUSD oracle at 0), then guardData, then optional suffix (e.g. ErgoDEX CL config).
    val dataPre    = external.fold(Seq.empty[InputUTXO])(_.prependDataInputs)
    val dataApp    = external.fold(Seq.empty[InputUTXO])(_.appendDataInputs)
    val guardBase  = dataPre.size
    val appDataIdx = guardBase + 4

    // A legacy leg OR a slot-0 external order takes index 0, shifting the singleton past it.
    val (headExtIns, headExtOuts) =
      if (extAtHead) external.get.build(0, 0, appDataIdx) else (Seq.empty[InputUTXO], Seq.empty[UTXO])
    val singletonInIdx  = if (extAtHead) headExtIns.size else legacyLegs.size
    val singletonOutIdx = if (extAtHead) headExtOuts.size else legacyLegs.size

    // Build leg inputs and successors.
    val entryIndexById = state.entries.zipWithIndex.map { case (e, idx) => new ErgoId(e.id).toString -> idx }.toMap
    val legBuilt = orderedLegs.zipWithIndex.map { case (planned, legIdx) =>
      val sLeg    = settlementOf(planned)
      val inSlot  = if (!planned.venue.onePerTx) singletonInIdx + 1 + (legIdx - legacyLegs.size) else 0
      val outSlot = if (!planned.venue.onePerTx) singletonOutIdx + 1 + (legIdx - legacyLegs.size) else 0
      val entryId = planned.venue.idHex
      val entryIx = entryIndexById(entryId)
      planned.venue match {
        case v2: V2Venue =>
          val (baseDueX, baseDueY) = plan.lpDue(sLeg)
          val dueCanonX = baseDueX + extraDueIn(v2.entry.id, v2.entry.tokenX)
          val dueCanonY = baseDueY + extraDueIn(v2.entry.id, v2.entry.tokenY)
          val dueNativeX = (if (v2.flipped) dueCanonY else dueCanonX).toLong
          val dueNativeY = (if (v2.flipped) dueCanonX else dueCanonY).toLong
          val nativeXIn  = if (planned.amountIn == 0L) true else (planned.sellsX != v2.flipped)
          val compBps    = if (v2.pool.isCL) v2.pool.compoundShareBps.getOrElse(0L) else params.compoundBps
          val legPlan = v2.pool.settleLeg(
            amountIn = planned.amountIn,
            xIn = nativeXIn,
            singletonInputIdx = singletonInIdx,
            successor = outSlot,
            extraX = dueNativeX,
            extraY = dueNativeY,
            compoundBps = compBps
          ).get
          val nextBox  = legPlan.successor.setCreationHeight(height)
          val nextPool = v2.pool.follow(toBoxView(nextBox, ctx)).get
          val nextRealX = if (v2.flipped) nextPool.reserves.realY else nextPool.reserves.realX
          val nextRealY = if (v2.flipped) nextPool.reserves.realX else nextPool.reserves.realY
          val nextEntry = v2.entry.copy(
            state = LD2Settlement.stateOf(toBoxView(nextBox, ctx)),
            curX = nextRealX,
            curY = nextRealY
          )
          (entryIx, inSlot, outSlot, legPlan.input, nextBox, nextEntry)

        case leg: LegacyVenue =>
          require(planned.amountIn > 0L, "ErgoDEX and Mew legs must carry a positive swap")
          val (nextBoxRaw, _) = leg.swapSuccessor(planned.amountIn, planned.sellsX).get
          val nextBox = nextBoxRaw.setCreationHeight(height)
          val (_, nx, ny) = leg.previewSwap(planned.amountIn, planned.sellsX).get
          val nextEntry = leg.entry.copy(
            state = LD2Settlement.stateOf(toBoxView(nextBox, ctx)),
            curX = nx,
            curY = ny
          )
          (entryIx, inSlot, outSlot, leg.spentAs(outSlot), nextBox, nextEntry)

        case hub: V1HubVenue =>
          require(planned.amountIn > 0L, "V1 hub legs must carry a positive swap")
          val (nextBoxRaw, _) = hub.swapSuccessor(planned.amountIn, planned.sellsX).get
          val nextBox = nextBoxRaw.setCreationHeight(height)
          val (_, nx, ny) = hub.previewSwap(planned.amountIn, planned.sellsX).get
          val nextEntry = hub.entry.copy(state = LD2Settlement.stateOf(toBoxView(nextBox, ctx)), curX = nx, curY = ny)
          (entryIx, inSlot, outSlot, hub.spent, nextBox, nextEntry)
      }
    }

    val updatedEntries = legBuilt.foldLeft(state.entries) { case (acc, (entryIx, _, _, _, _, nextEntry)) =>
      acc.updated(entryIx, nextEntry)
    }
    val updatedOnPair = updatedEntries.filter(_.onPair(tokenX, tokenY))
    require(plan.bestExecution(updatedOnPair), "Planned batch fails bestExecution")
    require(plan.noGap(updatedOnPair), "Planned batch fails noGap")

    val directionsAfter = plan.directionsAfter(tokenX, tokenY, state.directions).toVector

    // Place payouts (orders, streams, last-hop chains), then carry outputs (stream successors/refunds,
    // chain continuations, created chain surplus boxes, and kept surplus-input successors).
    val v2LegCount     = legBuilt.size - legacyLegs.size
    val firstPayout    = singletonOutIdx + 1 + v2LegCount
    val payoutBoxesBuf = Vector.newBuilder[UTXO]
    var payoutCount    = 0
    val payoutIdxOf = resolvedFills.map { case (_, payoutOpt, _) =>
      payoutOpt match {
        case Some(box) =>
          val idx = firstPayout + payoutCount
          payoutBoxesBuf += box
          payoutCount += 1
          idx
        case None => -1
      }
    }
    val payoutBoxes = payoutBoxesBuf.result()

    val fillCarryStart    = firstPayout + payoutBoxes.size
    val fillCarries       = resolvedFills.map(_._3)
    val fillCarryIdx      = fillCarries.scanLeft(fillCarryStart)(_ + _.size)
    val surplusCarryStart = fillCarryIdx.last
    val surplusCarryBuf   = Vector.newBuilder[UTXO]
    var surplusCarryCount = 0
    val surplusInputs = surplusReleases.map { rel =>
      rel.successor match {
        case Some(succBox) =>
          val outIdx = surplusCarryStart + surplusCarryCount
          surplusCarryBuf += succBox
          surplusCarryCount += 1
          rel.surplus.spendInput(singletonInIdx, outIdx)
        case None =>
          rel.surplus.spendInput(singletonInIdx, -1)
      }
    }
    val carryOuts = fillCarries.flatten ++ surplusCarryBuf.result()

    val orderInputs = resolvedFills.zipWithIndex.map { case ((outcome, _, _), i) =>
      outcome match {
        case StandardFill(o, _) => o.settleFill(singletonInIdx, payoutIdxOf(i), fillCarryIdx(i))
        case ChainHopFill(c, _) => c.settleHop(singletonInIdx, fillCarryIdx(i))
        case ChainFinalFill(c, _) =>
          val sIdx = if (chainSurplusByIdx.contains(i)) fillCarryIdx(i) else -1
          c.settleLastHop(singletonInIdx, payoutIdxOf(i), sIdx)
      }
    }

    // The rollup's ERG: non-chain execution fees, finishing chains' fee tiers, the external order's
    // ERG-only fee, X when X is ERG, and extra ERG rollup from chains/surplus boxes, less the
    // effective buy-LIT share of each ERG-only order, ERG-only chain tier, and external order.
    val (rollX, rollY) = plan.rollup
    val nonChainOrders = orders.filterNot(_.isInstanceOf[LD2Chains.Chain])
    val buyLitUnit     = params.effectiveBuyLitErg
    val ergOnlyCount   = nonChainOrders.count(!_.terms.paysLit).toLong + chainErgOnlyTiers
    val buyLitCount    =
      if (buyLitUnit > 0L) ergOnlyCount + (if (external.isDefined) 1L else 0L)
      else 0L
    val execErg = nonChainOrders.map(o => BigInt(o.terms.lithosExecFeeErg)).sum + chainFeeErg +
      (if (external.isDefined) BigInt(params.minLithosFeeErg) else BigInt(0)) - BigInt(buyLitCount) * buyLitUnit
    val xIsErg    = tokenX.sameElements(LD2Settlement.ErgId)
    val rollupErg = execErg + (if (xIsErg) rollX else BigInt(0)) + extraRollIn(LD2Settlement.ErgId)

    // What each LD2_BuyLit group is owed in LIT, at the ERG sellers' uniform rate.
    val buyLitGroups = LD2BuyLits.groups(buyLits)
    val ergLitListed = LD2Settlement.ergLitEntries(state.entries, litBytes)
    val groupOwed = buyLitGroups.map { group =>
      val groupErg = group.map(b => BigInt(b.sells)).sum
      val owed = plan.owedFor(groupErg, sellsX = true)
      require(owed >= 1, "An LD2_BuyLit group is owed no LIT")
      require(LD2BuyLits.withinLimit(params, ergLitListed, groupErg, owed), "An LD2_BuyLit group's rate breaches the buy-LIT limit")
      owed.toLong
    }

    // Every rollup token (on-pair tokens plus off-pair surplus tokens) left in the batch beyond
    // non-funding outputs, rounding included, goes into its fee auction. The external order's sold
    // amount and surplus count as inputs and what its sources keep as an output; order and last-hop
    // chain LIT fees are the producer's.
    val litFees        = nonChainOrders.map(o => BigInt(o.terms.lithosExecFeeLit)).sum + chainLitFees
    val nonFundingIns  = (singleton.input +: legBuilt.map(_._4)) ++ orderInputs ++ surplusInputs
    val nonFundingOuts = legBuilt.map(_._5) ++ payoutBoxes ++ carryOuts
    val pairTokens     = Seq(tokenX, tokenY).filterNot(_.sameElements(LD2Settlement.ErgId)).map(new ErgoId(_))
    val extraTokens    = extraRoll.collect { case (a, amt) if !a.sameElements(LD2Settlement.ErgId) && amt > 0 => new ErgoId(a) }
    val auctionTokens  = (pairTokens ++ extraTokens).distinct
    def leftOver(tid: ErgoId): Long = {
      val isX = tid.getBytes.sameElements(tokenX)
      val isY = tid.getBytes.sameElements(tokenY)
      val extSurplus = BigInt(external.fold(0L)(_.surplusIn))
      val in  = nonFundingIns.flatMap(_.tokens).filter(_.id == tid).map(t => BigInt(t.amount)).sum +
        (if (isX && extX > 0L) BigInt(extX) + extSurplus else if (isY && extY > 0L) BigInt(extY) + extSurplus else BigInt(0))
      val out = nonFundingOuts.flatMap(_.tokens).filter(_.id == tid).map(t => BigInt(t.amount)).sum +
        (if ((isX && extY > 0L) || (isY && extX > 0L)) extKeep else BigInt(0)) +
        (if (tid == scripts.protocol.litId) litFees + BigInt(groupOwed.sum) else BigInt(0))
      require(in >= out, s"Batch outputs exceed non-funding inputs for token $tid by ${out - in}")
      (in - out).toLong
    }
    val auctions = auctionTokens.flatMap { tid =>
      val isX  = tid.getBytes.sameElements(tokenX)
      val isY  = tid.getBytes.sameElements(tokenY)
      val owed = (if (isX) rollX else if (isY) rollY else BigInt(0)) + extraRollIn(tid.getBytes)
      val held = leftOver(tid)
      require(BigInt(held) >= owed, s"Rollup token $tid: $held left in the batch, $owed owed")
      if (owed <= 0) None
      else Some(Token(tid, held) -> LD2Settlement.auctionTerms(onPair, state.entries, tokenX, tokenY, tid.getBytes,
        scripts.protocol.litId.getBytes, held, height))
    }
    val rollupOuts = LD2RollupFees.settlementOutputs(scripts, rollupErg.toLong, auctions).map(_.setCreationHeight(height))

    // The producer's LD2_BuyLit box, then one payout per LD2_BuyLit group, coordinated by its head.
    val producer   = if (buyLitCount > 0L || buyLits.nonEmpty) Some(guardData.producer(producerFunding)) else None
    val buyLitOuts = if (buyLitCount > 0L) Seq(LD2BuyLits.made(scripts, producer.get, buyLitCount, params).setCreationHeight(height)) else Seq.empty
    val firstGroupPayout = firstPayout + payoutBoxes.size + carryOuts.size + rollupOuts.size + buyLitOuts.size
    val firstBuyLitIn    = singletonInIdx + 1 + v2LegCount + orderInputs.size + surplusInputs.size
    val buyLitPlaced = buyLitGroups.zipWithIndex.flatMap { case (group, g) =>
      val coordIdx = firstBuyLitIn + buyLits.indexWhere(_.input.id == group.head.input.id)
      val payout = UTXO(group.head.producer, Math.multiplyExact(LD2Settlement.BuyLitKeepErg, group.size.toLong),
        Seq(Token(scripts.protocol.litId, groupOwed(g))), Seq(bytes(group.head.input.id.getBytes))).setCreationHeight(height)
      group.zipWithIndex.map { case (member, m) =>
        val spent = member.input
          .withCtxVar(1.toByte, ErgoValue.of(singletonInIdx))
          .withCtxVar(2.toByte, ErgoValue.of(coordIdx))
        (member.input.id, if (m == 0) spent.withCtxVar(3.toByte, ErgoValue.of(firstGroupPayout + g)) else spent, if (m == 0) Some(payout) else None)
      }
    }
    val buyLitInputs  = buyLits.map(b => buyLitPlaced.find(_._1 == b.input.id).get._2)
    val buyLitPayouts = buyLitPlaced.flatMap(_._3)

    val firstExtIn  = firstBuyLitIn + buyLitInputs.size
    val firstExtOut = firstGroupPayout + buyLitPayouts.size
    val (tailExtIns, tailExtOuts) =
      if (extAtHead) (Seq.empty[InputUTXO], Seq.empty[UTXO])
      else external.fold((Seq.empty[InputUTXO], Seq.empty[UTXO]))(_.build(firstExtIn, firstExtOut, appDataIdx))

    // Chained orders, surplus boxes and the deposit legs they pay settle only under the chain op.
    val subOp =
      if (orders.exists(_.isInstanceOf[LD2Chains.Chain]) || surpluses.nonEmpty) LD2Scripts.SubOpChain
      else LD2Scripts.SubOpPlain
    require(subOp == LD2Scripts.SubOpChain || extraDepositLegs.isEmpty, "Only the chain op pays deposits on other pairs")

    val legTuples = legBuilt.map { case (entryIx, inSlot, outSlot, _, _, _) => (entryIx, (inSlot, outSlot)) }.toArray
    val legsVar = ErgoValue.of(
      Colls.fromArray(legTuples),
      ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType))
    )
    val baseSingletonIn = singleton.input
      .withCtxVar(0.toByte, ErgoValue.of(0.toByte))
      .withCtxVar(1.toByte, ErgoValue.of(singletonOutIdx))
      .withCtxVar(2.toByte, ErgoValue.of(guardBase + 0))
      .withCtxVar(3.toByte, ErgoValue.of(guardBase + 1))
      .withCtxVar(4.toByte, ErgoValue.of(guardBase + 2))
      .withCtxVar(5.toByte, ErgoValue.of(guardBase + 3))
      .withCtxVar(6.toByte, byteColls(state.entries.map(_.bytes)))
      .withCtxVar(9.toByte, legsVar)
      .withCtxVar(10.toByte, ErgoValue.pairOf(bytes(tokenX), bytes(tokenY)))
      .withCtxVar(63.toByte, ErgoValue.of(subOp))
      .withCtxVar(64.toByte, bytes(scripts.settlementOps(subOp).valueBytes))
    val withDirections =
      if (state.directions.nonEmpty) baseSingletonIn.withCtxVar(12.toByte, byteColls(state.directions))
      else baseSingletonIn
    val spentSingleton =
      if (external.isDefined) withDirections.withCtxVar(11.toByte, ErgoValue.pairOf(ErgoValue.of(extX), ErgoValue.of(extY)))
      else withDirections

    val nextHash      = LD2Settlement.stateHash(updatedEntries, directionsAfter)
    val nextSingleton = singletonSuccessor(singleton.input, height, nextHash)

    val legacyIns  = legBuilt.take(legacyLegs.size).map(_._4)
    val legacyOuts = legBuilt.take(legacyLegs.size).map(_._5)
    val v2Ins      = legBuilt.drop(legacyLegs.size).map(_._4)
    val v2Outs     = legBuilt.drop(legacyLegs.size).map(_._5)
    val allInputs  = headExtIns ++ legacyIns ++ Seq(spentSingleton) ++ v2Ins ++ orderInputs ++ surplusInputs ++
      buyLitInputs ++ tailExtIns ++ producerFunding
    val allOutputs = headExtOuts ++ legacyOuts ++ Seq(nextSingleton) ++ v2Outs ++ payoutBoxes ++ carryOuts ++
      rollupOuts ++ buyLitOuts ++ buyLitPayouts ++ tailExtOuts
    val allDataInputs = dataPre ++ guardData.toSeq ++ dataApp
    val builder = TxBuilder(ctx)
      .setInputs(allInputs: _*)
      .setDataInputs(allDataInputs: _*)
      .setOutputs(allOutputs: _*)
    val withPreHeader = preHeader.fold(builder)(builder.setPreHeader)
    val tx = withPreHeader.buildTx(fee, producerChange)

    val chainLinks = resolvedFills.zipWithIndex.collect {
      case ((ChainHopFill(c, _), _, _), i) => c.input.id -> fillCarryIdx(i)
    }
    BuiltBatch(tx, plan, updatedEntries, directionsAfter, chainLinks)
  }

  // ── Singleton governance votes (Op 1) ──────────────────────────────────────────────────────────

  /**
   * Build an immediate 3-of-5 vote changing only the detection exclusion list (`R5`).
   *
   * `voteInputs` must collectively hold at least 3 units of `scripts.protocol.voteToken`; every
   * vote box is returned unchanged to its own script after `OUTPUTS(0)` (the singleton successor).
   */
  def voteExclusions(ctx: BlockchainContext,
                     scripts: LD2Scripts.Compiled,
                     singleton: Singleton,
                     voteInputs: Seq[InputUTXO],
                     newExclusions: Seq[Array[Byte]],
                     funding: Seq[InputUTXO],
                     change: Address): UnsignedTransaction = {
    requireVoteQuorum(voteInputs, scripts.protocol.voteToken)
    require(newExclusions.forall(_.length == 32), "Exclusion entries must be 32-byte proposition hashes")

    val nextSingleton = singleton.input.toUTXO
      .withRegNum(5, byteColls(newExclusions))
      .withRegNum(9, bytes(singleton.input.id.getBytes))
      .setCreationHeight(ctx.getHeight)

    buildVoteTx(ctx, singleton.input, nextSingleton, voteInputs, funding, change)
  }

  /**
   * Build a 3-of-5 vote recording a delayed singleton change in `R7` using
   * [[LD2Settlement.voteChange]] and [[LD2Settlement.pendingR7]].
   *
   * After `LD2Settlement.VoteDelay` (2,160) blocks, [[enactVote]] applies the recorded change.
   */
  def recordVote(ctx: BlockchainContext,
                 scripts: LD2Scripts.Compiled,
                 singleton: Singleton,
                 voteInputs: Seq[InputUTXO],
                 targetScript: Contract,
                 targetParams: Seq[Long],
                 targetVenueTypes: Seq[Array[Byte]],
                 targetR7: Array[Byte],
                 funding: Seq[InputUTXO],
                 change: Address): UnsignedTransaction = {
    requireVoteQuorum(voteInputs, scripts.protocol.voteToken)
    val changeHash = LD2Settlement.voteChange(targetScript.propBytes, targetParams, targetVenueTypes, targetR7)
    val pendingR7  = LD2Settlement.pendingR7(singleton.opHashes, changeHash, ctx.getHeight)

    val nextSingleton = singleton.input.toUTXO
      .withRegNum(7, bytes(pendingR7))
      .withRegNum(9, bytes(singleton.input.id.getBytes))
      .setCreationHeight(ctx.getHeight)

    buildVoteTx(ctx, singleton.input, nextSingleton, voteInputs, funding, change)
  }

  /**
   * Build a 3-of-5 vote enacting a previously recorded change once `HEIGHT >= recordedAt + VoteDelay`.
   *
   * `newExclusions` optionally updates `R5` in the same vote (defaults to keeping current exclusions).
   */
  def enactVote(ctx: BlockchainContext,
                scripts: LD2Scripts.Compiled,
                singleton: Singleton,
                voteInputs: Seq[InputUTXO],
                targetScript: Contract,
                targetParams: Seq[Long],
                targetVenueTypes: Seq[Array[Byte]],
                targetR7: Array[Byte],
                funding: Seq[InputUTXO],
                change: Address,
                newExclusions: Option[Seq[Array[Byte]]] = None): UnsignedTransaction = {
    requireVoteQuorum(voteInputs, scripts.protocol.voteToken)
    val (recordedHash, recordedAt) = singleton.pendingVote.getOrElse(
      throw new IllegalArgumentException("Singleton has no pending recorded vote to enact")
    )
    require(ctx.getHeight.toLong >= recordedAt + LD2Settlement.VoteDelay,
      s"Recorded vote at $recordedAt cannot be enacted until height ${recordedAt + LD2Settlement.VoteDelay}")
    val expectedHash = LD2Settlement.voteChange(targetScript.propBytes, targetParams, targetVenueTypes, targetR7)
    require(expectedHash.sameElements(recordedHash), "Target fields do not match the recorded change hash")

    val exclusions = newExclusions.getOrElse(singleton.exclusions)
    val nextSingleton = UTXO(
      contract = targetScript,
      value = singleton.input.value,
      tokens = singleton.input.tokens,
      registers = Seq(
        longs(targetParams: _*),
        byteColls(exclusions),
        byteColls(targetVenueTypes),
        bytes(targetR7),
        ErgoValue.pairOf(ErgoValue.of(singleton.lastHeight), bytes(singleton.stateHash)),
        bytes(singleton.input.id.getBytes)
      )
    ).setCreationHeight(ctx.getHeight)

    buildVoteTx(ctx, singleton.input, nextSingleton, voteInputs, funding, change)
  }

  // ── Internal helpers ───────────────────────────────────────────────────────────────────────────

  private def buildVoteTx(ctx: BlockchainContext,
                          singletonInput: InputUTXO,
                          nextSingleton: UTXO,
                          voteInputs: Seq[InputUTXO],
                          funding: Seq[InputUTXO],
                          change: Address): UnsignedTransaction = {
    val spentSingleton = singletonInput.withCtxVar(0.toByte, ErgoValue.of(1.toByte))
    val returnedVotes  = voteInputs.map(_.toUTXO.setCreationHeight(ctx.getHeight))
    TxBuilder(ctx)
      .setInputs(((spentSingleton +: voteInputs) ++ funding): _*)
      .setOutputs((nextSingleton +: returnedVotes): _*)
      .buildTx(Parameters.MinFee, change)
  }

  private def requireVoteQuorum(voteInputs: Seq[InputUTXO], voteToken: ErgoId): Unit = {
    val totalVotes = voteInputs.flatMap(_.tokens).filter(_.id == voteToken).map(_.amount).sum
    require(totalVotes >= 3L, s"Singleton vote requires at least 3 vote tokens (found $totalVotes)")
  }

  private def singletonSuccessor(spent: InputUTXO, height: Int, nextHash: Array[Byte]): UTXO =
    spent.toUTXO
      .withRegNum(8, ErgoValue.pairOf(ErgoValue.of(height), bytes(nextHash)))
      .withRegNum(9, bytes(spent.id.getBytes))
      .setCreationHeight(height)

  def applyToEntries(onPair: Seq[LD2Settlement.Entry], legs: Seq[PlannedLeg]): Seq[LD2Settlement.Entry] = {
    val moved = legs.flatMap { leg =>
      if (leg.amountIn == 0L) None
      else leg.venue.previewSwap(leg.amountIn, leg.sellsX).map { case (_, nx, ny) =>
        leg.venue.idHex -> (nx, ny)
      }
    }.toMap
    onPair.map { entry =>
      moved.get(new ErgoId(entry.id).toString) match {
        case Some((nx, ny)) => entry.copy(curX = nx, curY = ny)
        case None           => entry
      }
    }
  }

  private def spotRatio(entry: LD2Settlement.Entry, sellsX: Boolean): BigDecimal = {
    val (n, d) = entry.spot(sellsX)
    if (d == 0) BigDecimal(0) else BigDecimal(n) / BigDecimal(d)
  }

  private val ZeroTxId: String = "00" * 32

  private def toBoxView(box: UTXO, ctx: BlockchainContext): InputUTXO =
    InputUTXO(box.toOutBox(ctx).convertToInputWith(ZeroTxId, 0))

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def longs(values: Long*)      = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
