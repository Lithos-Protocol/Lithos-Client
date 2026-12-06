package lithosdex.v2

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
 *  - chained one-pair batch construction (`buildBatch`) carrying the updated venue list and rollup
 *    `soldList` across batches in [[ChainState]]
 *  - 3-of-5 singleton governance transactions (`voteExclusions`, `recordVote`, `enactVote`) using
 *    [[LD2Settlement.voteChange]] and [[LD2Settlement.pendingR7]]
 */
object LD2SettlementBuilder {

  /** Parsed live `LD2_Settlement` singleton box. */
  final case class Singleton(input: InputUTXO,
                             params: LD2Settlement.Params,
                             exclusions: Vector[Array[Byte]],
                             venueTypes: Vector[Array[Byte]],
                             logicHash: Array[Byte],
                             pendingVote: Option[(Array[Byte], Long)],
                             lastHeight: Int,
                             stateHash: Array[Byte],
                             prevId: Array[Byte]) {

    /** True when the singleton has not yet been initialized for `height`. */
    def needsInit(height: Int): Boolean = lastHeight < height

    /** Raw R7 bytes (32-byte logic hash, plus 40-byte pending change record if active). */
    def r7Bytes: Array[Byte] = pendingVote match {
      case None => logicHash
      case Some((changeHash, recordedAt)) =>
        LD2Settlement.pendingR7(logicHash, changeHash, Math.toIntExact(recordedAt))
    }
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
      require(rawParams.size == 11, "Settlement singleton R4 must hold 11 parameters")
      val params = LD2Settlement.Params(
        rebateBps = rawParams(0),
        routedLpBps = rawParams(1),
        routedRollupBps = rawParams(2),
        cowLpTenthBps = rawParams(3),
        cowRollupTenthBps = rawParams(4),
        compoundBps = rawParams(5),
        rollupSellDropBps = rawParams(6),
        cowEligibleFeeBps = rawParams(7),
        minLegacyDepthBps = rawParams(8),
        minCowShareBps = rawParams(9),
        bestExecutionBps = rawParams(10)
      )
      val exclusions = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
      val venueTypes = input.parseCollReg[Coll[Byte]](2).toVector.map(_.toArray)
      val r7         = input.parseCollReg[Byte](3)
      require(r7.length == 32 || r7.length == 72, "Singleton R7 must be 32 or 72 bytes")
      val logicHash = r7.slice(0, 32)
      val pendingVote =
        if (r7.length == 72) Some((r7.slice(32, 64), ByteBuffer.wrap(r7, 64, 8).getLong))
        else None
      val (lastHeight, rawState) = input.parseReg[(Int, Coll[Byte])](4)
      val stateHash = rawState.toArray
      require(stateHash.length == 32, "Singleton R8 state hash must be 32 bytes")
      val prevId = input.parseCollReg[Byte](5)
      require(prevId.length == 32, "Singleton R9 previous box ID must be 32 bytes")

      Singleton(input, params, exclusions, venueTypes, logicHash, pendingVote, lastHeight, stateHash, prevId)
    }
  }

  /** Guard data inputs 0..3 required on every settlement initialization and batch spend. */
  final case class GuardData(emission: InputUTXO,
                             beacon: InputUTXO,
                             config: InputUTXO,
                             holding: InputUTXO) {
    def toSeq: Seq[InputUTXO] = Seq(emission, beacon, config, holding)
  }

  /** One live venue box eligible for listing and trading inside a settlement block. */
  sealed trait Venue {
    def entry: LD2Settlement.Entry
    def input: InputUTXO
    def isV2: Boolean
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
  }

  object V2Venue {
    def apply(pool: LD2Swaps.Pool): V2Venue = V2Venue(pool, pool.toEntry)
  }

  /** A live ErgoDEX N2T (`kind = 2`) or T2T (`kind = 3`) venue. */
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
  }

  object LegacyVenue {
    /** Parse an ErgoDEX N2T (`kind = 2`) or T2T (`kind = 3`) pool box into a [[LegacyVenue]]. */
    def parse(input: InputUTXO, kind: Byte): Try[LegacyVenue] = Try {
      require(kind == LD2Settlement.KindErgoDexN2T || kind == LD2Settlement.KindErgoDexT2T,
        s"Unsupported legacy venue kind $kind")
      val expectedTokens = if (kind == LD2Settlement.KindErgoDexN2T) 3 else 4
      require(input.tokens.size == expectedTokens && input.tokens.head.amount == 1L,
        "Invalid ErgoDEX pool token layout")
      val feeInt = input.parseReg[Int](0)
      require(feeInt > 0 && feeInt <= 1000, "Invalid ErgoDEX pool fee numerator")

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
        feeNum = feeInt.toLong * 10L,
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
   * entries, live venue boxes indexed by lowercase venue ID hex, and the tokens already sold by
   * the rollup in earlier batches of this block (`soldList`).
   */
  final case class ChainState(singleton: Singleton,
                              entries: Vector[LD2Settlement.Entry],
                              venuesById: Map[String, Venue],
                              sold: Vector[Array[Byte]]) {

    /** All listed venue entries on canonical pair `(tokenX, tokenY)`. */
    def entriesOnPair(tokenX: Array[Byte], tokenY: Array[Byte]): Vector[LD2Settlement.Entry] =
      entries.filter(_.onPair(tokenX, tokenY))

    /** All live venue boxes on canonical pair `(tokenX, tokenY)` matching their current listed state. */
    def liveOnPair(tokenX: Array[Byte], tokenY: Array[Byte]): Vector[Venue] =
      entriesOnPair(tokenX, tokenY).flatMap { entry =>
        venuesById.get(new ErgoId(entry.id).toString).filter(v => v.entry.state.sameElements(entry.state))
      }

    /** True if `tokenId` has already been sold by the rollup in an earlier batch of this block. */
    def wasSold(tokenId: Array[Byte]): Boolean = sold.exists(_.sameElements(tokenId))

    /** Advance the chain state from a signed initialization or batch transaction. */
    def advance(signedTx: SignedTransaction,
                scripts: LD2Scripts.Compiled,
                nextEntries: Vector[LD2Settlement.Entry],
                nextSold: Vector[Array[Byte]]): Try[ChainState] = Try {
      val outputs = signedTx.getOutputsToSpend.asScala.map(InputUTXO(_)).toVector
      val nextSingleton = Singleton.parse(outputs.head, scripts).get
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
                }
                acc.updated(key, refreshed)
              case None => acc - key
            }
          case _ => acc
        }
      }
      ChainState(nextSingleton, nextEntries, updatedMap, nextSold)
    }
  }

  /** Prepared unsigned batch transaction together with its plan and post-batch state fields. */
  final case class BuiltBatch(tx: UnsignedTransaction,
                              plan: LD2Settlement.Batch,
                              updatedEntries: Vector[LD2Settlement.Entry],
                              soldAfter: Vector[Array[Byte]])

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
      require(kind >= 0 && kind < 4 && kind < singleton.venueTypes.size, s"Unsupported venue kind $kind")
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
      .withCtxVar(64.toByte, bytes(scripts.settlementLogic.valueBytes))

    val nextSingleton = singletonSuccessor(singleton.input, height, nextHash)
    val builder = TxBuilder(ctx)
      .setInputs((spentSingleton +: producerFunding): _*)
      .setDataInputs((guardData.toSeq ++ distinctVenues.map(_.input)): _*)
      .setOutputs(nextSingleton)
    val withPreHeader = preHeader.fold(builder)(builder.setPreHeader)
    val tx = withPreHeader.buildTx(fee, producerChange)
    (tx, entries)
  }

  // ── Equal-marginal-rate residual splitting ─────────────────────────────────────────────────────

  /**
   * Split `residualIn` across live venues on a pair at equal post-swap marginal rates, respecting
   * CL real-reserve edges, at most one ErgoDEX leg, and `LD2Settlement.Batch.bestExecution`.
   *
   * Uses scale-invariant water-filling over the post-swap shifted spot rate, comparing V2-only
   * against V2 + best live ErgoDEX venue and verifying `bestExecution` against every entry in
   * `onPair`.
   */
  def splitResidual(params: LD2Settlement.Params,
                    onPair: Seq[LD2Settlement.Entry],
                    liveVenues: Seq[Venue],
                    residualIn: Long,
                    sellsX: Boolean): Option[Vector[PlannedLeg]] = {
    if (residualIn <= 0L) return Some(Vector.empty)

    val liveV2 = liveVenues.filter(v => v.isV2 && v.entry.usable(sellsX) && v.maxInput(sellsX) > 0L)
      .sortBy(_.idHex).toVector
    val liveDex = liveVenues.filter(v => !v.isV2 && v.entry.usable(sellsX) && v.maxInput(sellsX) > 0L)
      .sortBy(v => (-spotRatio(v.entry, sellsX), v.idHex)).toVector

    // At most one ErgoDEX leg fits per batch, and if used it must satisfy bestDexLeg.
    val bestDexOpt = liveDex.headOption.filter { dex =>
      onPair.forall { rival =>
        rival.isV2 || rival.sameVenue(dex.entry) || !rival.usable(sellsX) ||
          LD2Settlement.rateAtLeast(dex.entry, rival, sellsX, params.bestExecutionBps)
      }
    }

    val venueSets = Vector(liveV2) ++ bestDexOpt.map(d => liveV2 :+ d).toVector
    val validPlans = venueSets.filter(_.nonEmpty).flatMap { candidates =>
      waterFill(candidates, residualIn, sellsX).filter { planned =>
        val settlementLegs = planned.map(_.toSettlementLeg)
        val after = applyToEntries(onPair, planned)
        val checkBatch = LD2Settlement.batch(
          params, onPair,
          orderedX = if (sellsX) BigInt(residualIn) else BigInt(0),
          orderedY = if (sellsX) BigInt(0) else BigInt(residualIn),
          soldX = BigInt(0), soldY = BigInt(0),
          legs = settlementLegs
        )
        checkBatch.bestExecution(after)
      }
    }

    validPlans
      .sortBy(legs => (-legs.map(l => BigInt(l.amountOut)).sum, legs.size))
      .headOption
  }

  /**
   * Equal-marginal-rate water-filling across `candidates` for exact total input `amount`.
   *
   * Each venue's post-swap spot rate `afterSpot(v, dx)` is monotone non-increasing in `dx` up to
   * its real-output edge `maxInput`. Outer binary search over a normalized target rate `t / 2^60`
   * finds the equilibrium frontier in O(K * log(amount) * 60) BigInt ops.
   */
  private def waterFill(candidates: Vector[Venue], amount: Long, sellsX: Boolean): Option[Vector[PlannedLeg]] = {
    val caps = candidates.map(v => math.min(v.maxInput(sellsX), amount))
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

    // Largest dx in [0, cap] whose post-swap spot rate stays >= (hiNum * t) / (hiDen * scaleT).
    def shareAt(idx: Int, t: BigInt): Long = {
      val v   = candidates(idx)
      val cap = caps(idx)
      if (cap <= 0L) 0L
      else if (t <= 0) cap
      else if (!rateGeq(afterSpot(v, 0L), t)) 0L
      else if (rateGeq(afterSpot(v, cap), t)) cap
      else {
        var lo = 0L
        var hi = cap
        while (lo < hi) {
          val mid = lo + (hi - lo + 1L) / 2L
          if (rateGeq(afterSpot(v, mid), t)) lo = mid else hi = mid - 1L
        }
        lo
      }
    }

    def sharesAt(t: BigInt): Vector[Long] = candidates.indices.map(shareAt(_, t)).toVector

    // Find the smallest t in [0, scaleT] such that sum(sharesAt(t)) <= amount.
    var loT = BigInt(0)
    var hiT = scaleT
    while (loT < hiT) {
      val midT = (loT + hiT) >> 1
      val sum  = sharesAt(midT).map(BigInt(_)).sum
      if (sum <= BigInt(amount)) hiT = midT else loT = midT + 1
    }

    val baseShares = sharesAt(loT)
    val baseSum    = baseShares.map(BigInt(_)).sum
    var rem        = (BigInt(amount) - baseSum).toLong

    // Distribute any discrete frontier gap proportionally to the jump across [loT, loT - 1].
    val adjusted = baseShares.toArray
    if (rem > 0L) {
      val nextT     = (loT - 1).max(BigInt(0))
      val nextShares = sharesAt(nextT)
      val deltas    = candidates.indices.map(i => math.max(0L, math.min(caps(i), nextShares(i)) - adjusted(i)))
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
   * Find the highest-surplus two-venue arbitrage on one pair when two live venues sit outside
   * their combined fee band ([[LD2Settlement.bandAbove]]). At least one venue must be V2 so the batch obeys
   * the single-ErgoDEX-per-tx constraint.
   *
   * Returns planned legs yielding positive canonical X surplus (`netX < 0`, `netY == 0`) or Y
   * surplus (`netY < 0`, `netX == 0`) that also satisfy `noGap` against `onPair`.
   */
  def planArbitrage(params: LD2Settlement.Params,
                    onPair: Seq[LD2Settlement.Entry],
                    liveVenues: Seq[Venue],
                    minSurplusX: Long = 1L): Option[Vector[PlannedLeg]] = {
    val candidates = for {
      a <- liveVenues if a.entry.inRange
      b <- liveVenues if b.entry.inRange && a.idHex != b.idHex && (a.isV2 || b.isV2)
      if LD2Settlement.bandAbove(a.entry, b.entry)
    } yield (a, b)

    val plans = candidates.flatMap { case (highYPerX, lowYPerX) =>
      // Selling X into highYPerX buys cheap Y; selling that Y into lowYPerX recovers more X.
      val maxX = math.min(highYPerX.maxInput(sellsX = true), highYPerX.entry.curX * 4L)
      if (maxX <= 1L) None
      else {
        def eval(dx: Long): Option[(Long, Long, Long)] =
          for {
            (outY, _, _) <- highYPerX.previewSwap(dx, sellsX = true)
            if outY > 0L && outY <= lowYPerX.maxInput(sellsX = false)
            (outX, _, _) <- lowYPerX.previewSwap(outY, sellsX = false)
            if outX > dx
          } yield (outX - dx, outY, outX)

        // Ternary search on the unimodal surplus curve, then local refinement.
        var lo = 1L
        var hi = maxX
        while (hi - lo > 64L) {
          val m1 = lo + (hi - lo) / 3L
          val m2 = hi - (hi - lo) / 3L
          val s1 = eval(m1).fold(-1L)(_._1)
          val s2 = eval(m2).fold(-1L)(_._1)
          if (s1 < s2) lo = m1 else hi = m2
        }
        val best = (lo to hi).flatMap(dx => eval(dx).map(r => (dx, r._1, r._2, r._3)))
          .sortBy { case (dx, surplus, _, _) => (-surplus, dx) }
          .headOption

        best.filter(_._2 >= minSurplusX).flatMap { case (dx, surplus, outY, outX) =>
          val legs = Vector(
            PlannedLeg(highYPerX, sellsX = true, dx, outY),
            PlannedLeg(lowYPerX, sellsX = false, outY, outX)
          )
          if (noGap(params, onPair, legs)) Some((surplus, legs)) else None
        }
      }
    }

    plans.sortBy(-_._1).headOption.map(_._2)
  }

  /**
   * Off-chain mirror of `LD2_SettlementLogic`'s no-gap check for `legs` traded against the listed
   * entries `onPair`, as [[LD2Settlement.Batch.noGap]] applies it after the batch.
   */
  def noGap(params: LD2Settlement.Params,
            onPair: Seq[LD2Settlement.Entry],
            legs: Seq[PlannedLeg]): Boolean =
    LD2Settlement.batch(params, onPair, 0, 0, 0, 0, legs.map(_.toSettlementLeg))
      .noGap(applyToEntries(onPair, legs))

  // ── Batch construction ─────────────────────────────────────────────────────────────────────────

  /**
   * Plan and build one settlement batch transaction for canonical pair `pair`.
   *
   * Automatically:
   *  - crosses orders (plus optional rollup sales `soldX`/`soldY`) at the pair's midpoint
   *  - splits any residual at equal marginal rates via [[splitResidual]] (unless `explicitLegs`
   *    is supplied, e.g. from [[planArbitrage]])
   *  - appends deposit-only legs for every mandatory major eligible V2 venue (`plan.majors`)
   *  - checks order limits (`minOut`, `maxDropBps`, listed `venues`), rollup sell limits
   *    (`rollupSellDropBps`, `soldList`), `bestExecution`, and `noGap`
   *  - routes all remaining non-ERG tokens (including integer rounding dust) into output
   *    `LD2_RollupFeeBox`es, one token ID each, so producer funding only supplies ERG
   *  - burns any unlisted spam tokens released from fee boxes when `burnUnlisted = true`
   *    (never burning LIT)
   */
  def buildBatch(ctx: BlockchainContext,
                 scripts: LD2Scripts.Compiled,
                 state: ChainState,
                 guardData: GuardData,
                 pair: (Array[Byte], Array[Byte]),
                 orders: Seq[LD2Orders.Order],
                 releasedFeeBoxes: Seq[InputUTXO],
                 soldX: Long,
                 soldY: Long,
                 producerFunding: Seq[InputUTXO],
                 producerChange: Address,
                 height: Int,
                 explicitLegs: Option[Vector[PlannedLeg]] = None,
                 preHeader: Option[PreHeader] = None,
                 fee: Long = 0L,
                 burnUnlisted: Boolean = true): Try[BuiltBatch] = Try {
    val (tokenX, tokenY) = pair
    val singleton = state.singleton
    val params = singleton.params
    require(!state.singleton.needsInit(height), "Initialize the settlement singleton before building batches")
    require(LD2Settlement.canonical(tokenX, tokenY), "Batch pair must be in canonical orientation")
    require(producerFunding.nonEmpty, "A settlement batch requires a producer input")
    require(soldX >= 0L && soldY >= 0L && (soldX == 0L || soldY == 0L), "Rollup may sell at most one side per batch")
    require(soldX == 0L || !tokenX.sameElements(LD2Settlement.ErgId), "Rollup never sells ERG")
    require(soldX == 0L || !state.wasSold(tokenY), "Rollup cannot buy back a token sold earlier in this block")
    require(soldY == 0L || !state.wasSold(tokenX), "Rollup cannot buy back a token sold earlier in this block")

    val onPair = state.entriesOnPair(tokenX, tokenY)
    require(onPair.nonEmpty, "No listed venues on this pair")
    val liveVenues = state.liveOnPair(tokenX, tokenY)
    val liveById   = liveVenues.map(v => v.idHex -> v).toMap

    // Validate orders belong to this pair, are not expired, and name listed venues.
    val listedIds = onPair.map(e => new ErgoId(e.id).toString).toSet
    orders.foreach { order =>
      val (opX, opY) = order.canonicalPair
      require(opX.sameElements(tokenX) && opY.sameElements(tokenY), "Order does not match batch pair")
      require(height < order.terms.expiryHeight, s"Order ${order.input.id} is expired at height $height")
      require(order.terms.venues.forall(v => listedIds(v.toString)),
        s"Order ${order.input.id} names a venue not listed on this pair")
    }

    val orderedX = orders.filter(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum
    val orderedY = orders.filterNot(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum
    val crossProbe = LD2Settlement.batch(params, onPair, orderedX, orderedY, BigInt(soldX), BigInt(soldY), Seq.empty)

    val tradingLegs: Vector[PlannedLeg] = explicitLegs.getOrElse {
      if (crossProbe.residualX > 0) {
        splitResidual(params, onPair, liveVenues, crossProbe.residualX.toLong, sellsX = true)
          .getOrElse(throw new IllegalArgumentException("Could not find a best-execution route for X residual"))
      } else if (crossProbe.residualY > 0) {
        splitResidual(params, onPair, liveVenues, crossProbe.residualY.toLong, sellsX = false)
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

    val allLegs        = tradingLegs ++ majorExtras
    val settlementLegs = allLegs.map(_.toSettlementLeg)
    val plan           = LD2Settlement.batch(params, onPair, orderedX, orderedY, BigInt(soldX), BigInt(soldY), settlementLegs)
    // A batch with a residual carries no arb, so an out-of-band pair takes its order-less arb batch first.
    require(plan.oneWay, "A batch with a residual cannot carry arb legs")
    require(plan.validFlow, "Planned legs do not carry exactly the residual")

    // Verify order price limits & minOut, and rollup sell limits.
    def bestQuote(named: Seq[ErgoId], amount: BigInt, sellsX: Boolean): BigInt = {
      val namedSet = named.map(_.toString).toSet
      onPair.foldLeft(BigInt(0)) { (best, entry) =>
        if (namedSet.isEmpty || namedSet(new ErgoId(entry.id).toString)) best.max(entry.quote(amount, sellsX))
        else best
      }
    }

    val orderPayouts = orders.map { order =>
      val sellsX = order.sellsCanonicalX
      val owed   = plan.owedFor(BigInt(order.terms.amountIn), sellsX)
      val ref    = bestQuote(order.terms.venues, BigInt(order.terms.amountIn), sellsX)
      require(owed >= BigInt(order.terms.minOut), s"Order ${order.input.id} payout $owed < minOut ${order.terms.minOut}")
      require(owed * 10000L >= ref * (10000L - order.terms.maxDropBps),
        s"Order ${order.input.id} payout $owed breaches maxDropBps ${order.terms.maxDropBps}")
      (order, owed.toLong)
    }

    if (soldX > 0L) {
      val ref = bestQuote(Seq.empty, BigInt(soldX), sellsX = true)
      require(plan.rollupOwedY * 10000L >= ref * (10000L - params.rollupSellDropBps),
        "Rollup X sale breaches rollupSellDropBps")
    }
    if (soldY > 0L) {
      val ref = bestQuote(Seq.empty, BigInt(soldY), sellsX = false)
      require(plan.rollupOwedX * 10000L >= ref * (10000L - params.rollupSellDropBps),
        "Rollup Y sale breaches rollupSellDropBps")
    }

    // Build leg inputs and successors (output indices 1 .. L).
    val entryIndexById = state.entries.zipWithIndex.map { case (e, idx) => new ErgoId(e.id).toString -> idx }.toMap
    val legBuilt = allLegs.zip(settlementLegs).zipWithIndex.map { case ((planned, sLeg), legIdx) =>
      val slot    = 1 + legIdx
      val entryId = planned.venue.idHex
      val entryIx = entryIndexById(entryId)
      planned.venue match {
        case v2: V2Venue =>
          val (dueCanonX, dueCanonY) = plan.lpDue(sLeg)
          val dueNativeX = (if (v2.flipped) dueCanonY else dueCanonX).toLong
          val dueNativeY = (if (v2.flipped) dueCanonX else dueCanonY).toLong
          val nativeXIn  = if (planned.amountIn == 0L) true else (planned.sellsX != v2.flipped)
          val compBps    = if (v2.pool.isCL) v2.pool.compoundShareBps.getOrElse(0L) else params.compoundBps
          val legPlan = v2.pool.settleLeg(
            amountIn = planned.amountIn,
            xIn = nativeXIn,
            singletonInputIdx = 0,
            successor = slot,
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
          (entryIx, slot, legPlan.input, nextBox, nextEntry)

        case leg: LegacyVenue =>
          require(planned.amountIn > 0L, "ErgoDEX legs must carry a positive swap")
          val (nextBoxRaw, _) = leg.swapSuccessor(planned.amountIn, planned.sellsX).get
          val nextBox = nextBoxRaw.setCreationHeight(height)
          val (_, nx, ny) = leg.previewSwap(planned.amountIn, planned.sellsX).get
          val nextEntry = leg.entry.copy(
            state = LD2Settlement.stateOf(toBoxView(nextBox, ctx)),
            curX = nx,
            curY = ny
          )
          (entryIx, slot, leg.input, nextBox, nextEntry)
      }
    }

    val updatedEntries = legBuilt.foldLeft(state.entries) { case (acc, (entryIx, _, _, _, nextEntry)) =>
      acc.updated(entryIx, nextEntry)
    }
    val updatedOnPair = updatedEntries.filter(_.onPair(tokenX, tokenY))
    require(plan.bestExecution(updatedOnPair), "Planned batch fails bestExecution")
    require(plan.noGap(updatedOnPair), "Planned batch fails noGap")

    val soldAfter =
      if (soldX > 0L && !state.wasSold(tokenX)) state.sold :+ tokenX
      else if (soldY > 0L && !state.wasSold(tokenY)) state.sold :+ tokenY
      else state.sold

    val legCount     = legBuilt.size
    val orderInputs  = orders.zipWithIndex.map { case (o, i) => o.settleInput(0, 1 + legCount + i) }
    val payoutBoxes  = orderPayouts.map { case (o, bought) => o.payoutBox(bought).setCreationHeight(height) }
    val feeInputs    = releasedFeeBoxes.map(LD2RollupFees.releaseInput(_, singletonInputIdx = 0))

    // Compute exact non-funding token balances left over for the output rollup fee box (plus burns).
    val litIdBytes = scripts.protocol.litId.getBytes
    val (rollX, rollY) = plan.rollup
    val execErg = orders.map(o => BigInt(o.terms.execFeeErg)).sum
    val execLit = orders.map(o => BigInt(o.terms.execFeeLit)).sum

    def owedForCurrency(c: Array[Byte]): BigInt =
      (if (c.sameElements(tokenX)) rollX else BigInt(0)) +
      (if (c.sameElements(tokenY)) rollY else BigInt(0)) +
      (if (c.sameElements(LD2Settlement.ErgId)) execErg else BigInt(0)) +
      (if (c.sameElements(litIdBytes)) execLit else BigInt(0))

    val spentFeeErg = releasedFeeBoxes.map(b => BigInt(b.value)).sum
    val neededFeeErg = spentFeeErg + owedForCurrency(LD2Settlement.ErgId)
    require(neededFeeErg >= 0, "Negative rollup ERG balance")

    // Sum every non-funding input and output token so all protocol tokens + dust land in the fee box.
    val nonFundingIns  = (singleton.input +: legBuilt.map(_._3)) ++ orderInputs ++ feeInputs
    val nonFundingOuts = legBuilt.map(_._4) ++ payoutBoxes
    val trackedTokenIds = (Seq(tokenX, tokenY, litIdBytes).filterNot(_.sameElements(LD2Settlement.ErgId)))
      .map(new ErgoId(_)).distinct

    val tokenInTotals = scala.collection.mutable.LinkedHashMap.empty[ErgoId, Long]
    nonFundingIns.flatMap(_.tokens).foreach { t =>
      tokenInTotals.update(t.id, Math.addExact(tokenInTotals.getOrElse(t.id, 0L), t.amount))
    }
    // Subtract singleton NFT (returned in singleton successor) and all leg + order outputs.
    tokenInTotals.update(scripts.protocol.settlementNft,
      Math.subtractExact(tokenInTotals(scripts.protocol.settlementNft), 1L))
    nonFundingOuts.flatMap(_.tokens).foreach { t =>
      tokenInTotals.update(t.id, Math.subtractExact(tokenInTotals.getOrElse(t.id, 0L), t.amount))
    }

    val trackedSet = trackedTokenIds.toSet
    val feeTokensOut = scala.collection.mutable.ArrayBuffer.empty[Token]
    val burnedTokens = scala.collection.mutable.ArrayBuffer.empty[Token]

    tokenInTotals.foreach { case (tid, remAmt) =>
      if (remAmt > 0L) {
        if (trackedSet(tid) || !burnUnlisted) {
          feeTokensOut += Token(tid, remAmt)
        } else {
          // Never burn LIT (already in trackedSet); burn unlisted spam tokens released from fee boxes.
          burnedTokens += Token(tid, remAmt)
        }
      } else if (remAmt < 0L) {
        throw new IllegalStateException(s"Batch outputs exceed non-funding inputs for token $tid by ${-remAmt}")
      }
    }

    // Verify feeGain >= owedTo for every tracked non-ERG token.
    trackedTokenIds.foreach { tid =>
      val spent  = releasedFeeBoxes.flatMap(_.tokens).filter(_.id == tid).map(t => BigInt(t.amount)).sum
      val gained = feeTokensOut.find(_.id == tid).map(t => BigInt(t.amount)).getOrElse(BigInt(0))
      val owed   = owedForCurrency(tid.getBytes)
      require(gained - spent >= owed, s"Fee box token $tid gain ${gained - spent} < owed $owed")
    }

    // One token ID per fee box, so Merge can consolidate each.
    val rollupFeeOuts = LD2RollupFees.outputs(scripts.rollupFeeBox, neededFeeErg.toLong, feeTokensOut.toSeq)
      .map(_.setCreationHeight(height))

    val legTuples = legBuilt.map { case (entryIx, slot, _, _, _) => (entryIx, (slot, slot)) }.toArray
    val legsVar = ErgoValue.of(
      Colls.fromArray(legTuples),
      ErgoType.pairType(scalaIntType, ErgoType.pairType(scalaIntType, scalaIntType))
    )
    val baseSingletonIn = singleton.input
      .withCtxVar(0.toByte, ErgoValue.of(0.toByte))
      .withCtxVar(1.toByte, ErgoValue.of(0))
      .withCtxVar(2.toByte, ErgoValue.of(0))
      .withCtxVar(3.toByte, ErgoValue.of(1))
      .withCtxVar(4.toByte, ErgoValue.of(2))
      .withCtxVar(5.toByte, ErgoValue.of(3))
      .withCtxVar(6.toByte, byteColls(state.entries.map(_.bytes)))
      .withCtxVar(9.toByte, legsVar)
      .withCtxVar(10.toByte, ErgoValue.pairOf(bytes(tokenX), bytes(tokenY)))
      .withCtxVar(11.toByte, longs(soldX, soldY))
      .withCtxVar(64.toByte, bytes(scripts.settlementLogic.valueBytes))
    val spentSingleton =
      if (state.sold.nonEmpty) baseSingletonIn.withCtxVar(12.toByte, byteColls(state.sold))
      else baseSingletonIn

    val nextHash      = LD2Settlement.stateHash(updatedEntries, soldAfter)
    val nextSingleton = singletonSuccessor(singleton.input, height, nextHash)

    val allInputs  = (spentSingleton +: legBuilt.map(_._3)) ++ orderInputs ++ feeInputs ++ producerFunding
    val allOutputs = (nextSingleton +: legBuilt.map(_._4)) ++ payoutBoxes ++ rollupFeeOuts
    val builder = TxBuilder(ctx)
      .setInputs(allInputs: _*)
      .setDataInputs(guardData.toSeq: _*)
      .setOutputs(allOutputs: _*)
    val withPreHeader = preHeader.fold(builder)(builder.setPreHeader)
    val tx = withPreHeader.buildTx(fee, producerChange, burnedTokens.toSeq)

    BuiltBatch(tx, plan, updatedEntries, soldAfter)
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
    val pendingR7  = LD2Settlement.pendingR7(singleton.logicHash, changeHash, ctx.getHeight)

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

  private def applyToEntries(onPair: Seq[LD2Settlement.Entry], legs: Seq[PlannedLeg]): Seq[LD2Settlement.Entry] = {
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
