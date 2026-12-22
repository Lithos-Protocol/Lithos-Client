package lithosdex.v2

import lithosdex.LDHelpers
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Pool state parsing and swap builders for authenticated LithosDex V2 full-range pools and
 * concentrated-liquidity (CL) positions under [[LD2Scripts]].
 *
 * Works uniformly for both ERG/token pairs (`tokenX = None`) and token/token pairs
 * (`tokenX = Some(id)`). All amounts are in raw asset units.
 */
object LD2Swaps {

  /** One prepared pool spend: context-bound input, successor box, and gross swap output amount. */
  final case class Plan(input: InputUTXO, successor: UTXO, outputAmount: Long)

  /** Full-range pool identity and fee-per-share accounting metadata from R5, R7 and R8. */
  final case class FullRangeMeta(vaultNft: ErgoId,
                                 provisionToken: ErgoId,
                                 provisionGuardHash: Array[Byte],
                                 accX: BigInt,
                                 accY: BigInt,
                                 liveSupply: Long)

  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue)

  /**
   * Validated snapshot of one live V2 full-range pool or CL position box.
   *
   * `tokenX`, `tokenY`, `reserves` and `balances` stay in the box's native orientation. Use
   * [[toEntry]] to obtain the canonically oriented [[LD2Settlement.Entry]] for settlement batches.
   *
   * @param input     on-chain input box carrying the pool NFT (1 unit) or CL position token (2 units)
   * @param tokenX    `None` when X is ERG, `Some(id)` for a token/token pool
   * @param tokenY    32-byte Y token ID
   * @param reserves  tradable reserves excluding pending fees and rent buffer, plus virtual offsets
   * @param policy    4-field full-range R4 policy or 5-field CL R4 policy
   * @param balances  R6 `[pendingX, pendingY, rentBuffer]`
   * @param scripts   compiled [[LD2Scripts.Compiled]] deployment set
   * @param fullRange `Some` for full-range pools, `None` for CL positions
   */
  final class Pool private[LD2Swaps](val input: InputUTXO,
                                     val tokenX: Option[ErgoId],
                                     val tokenY: ErgoId,
                                     val reserves: LD2SwapMath.Reserves,
                                     val policy: Vector[Long],
                                     val balances: Vector[Long],
                                     val scripts: LD2Scripts.Compiled,
                                     val fullRange: Option[FullRangeMeta],
                                     parseNext: InputUTXO => Try[Pool]) {

    /** Pool NFT (full-range) or position token ID (CL). */
    def id: ErgoId = input.tokens.head.id

    def isFullRange: Boolean = fullRange.isDefined
    def isCL: Boolean = fullRange.isEmpty
    def xIsErg: Boolean = tokenX.isEmpty

    /** Compiled guard and op scripts for this pool kind. */
    def ops: LD2Scripts.PoolOps = if (isFullRange) scripts.fullRange else scripts.cl

    /** Per-pool full-range identities, for compiling its vault and provision scripts. */
    def fullRangeIds: Option[LD2Scripts.FullRangeIds] = fullRange.map { meta =>
      LD2Scripts.FullRangeIds(id, meta.vaultNft, meta.provisionToken, tokenX, tokenY)
    }

    /** Rent buffer floor enforced by the pool ops (`MIN_RENT` for full-range, `policy(3)` for CL). */
    def minRent: Long = if (isFullRange) LDHelpers.MIN_RENT else policy(3)

    /** Public swap fee numerator over 10,000 (`R4(0)`). */
    def publicFeeNum: Long = policy(0)

    /** Protected settlement fee numerator over 10,000 (`R4(1)`). */
    def protectedFeeNum: Long = policy(1)

    /** Paid-out fee rate in bps for public (`settle = false`) or settlement (`settle = true`) swaps. */
    def paidOutBps(settle: Boolean): Long =
      if (isCL) policy(2) else if (settle) policy(3) else policy(2)

    /** CL compounding preference from `R4(4)`, or `None` on full-range pools. */
    def compoundShareBps: Option[Long] = if (isCL) Some(policy(4)) else None

    /** Full-range fee-per-share accumulators `(accX, accY)` at 1e27 scale and live LP share supply. */
    def hubAccounting: (BigInt, BigInt, Long) = fullRange match {
      case Some(meta) => (meta.accX, meta.accY, meta.liveSupply)
      case None       => throw new IllegalArgumentException("Position is not a full-range pool")
    }

    /** This pool at other reserves, to plan on. Its box and pending fees stay as they are, so it cannot be spent. */
    def holding(next: LD2SwapMath.Reserves): Pool =
      new Pool(input, tokenX, tokenY, next, policy, balances, scripts, fullRange, parseNext)

    /** Read `box` as a later state of this same pool or position. */
    def follow(box: InputUTXO): Try[Pool] = parseNext(box)

    /** Whether this pool's native `(tokenX, tokenY)` order is inverted relative to [[LD2Settlement.canonical]]. */
    def canonicalFlipped: Boolean = !LD2Settlement.canonical(LD2Settlement.canon(tokenX), tokenY.getBytes)

    /** Canonical `(X, Y)` pair bytes for settlement batches. */
    def canonicalPair: (Array[Byte], Array[Byte]) = {
      val cx = LD2Settlement.canon(tokenX)
      val cy = tokenY.getBytes
      if (canonicalFlipped) (cy, cx) else (cx, cy)
    }

    /** Build a settlement venue entry with previous and current reserves set from this box. */
    def toEntry: LD2Settlement.Entry = {
      val flipped = canonicalFlipped
      val (cx, cy) = canonicalPair
      val kind = if (isFullRange) LD2Settlement.KindFullRange else LD2Settlement.KindCL
      val realX = if (flipped) reserves.realY else reserves.realX
      val realY = if (flipped) reserves.realX else reserves.realY
      val virtX = (if (flipped) reserves.virtualY else reserves.virtualX).toLong
      val virtY = (if (flipped) reserves.virtualX else reserves.virtualY).toLong
      LD2Settlement.Entry(
        id = id.getBytes,
        state = LD2Settlement.stateOf(input),
        tokenX = cx,
        tokenY = cy,
        kind = kind,
        feeNum = protectedFeeNum,
        prevX = realX,
        prevY = realY,
        virtualX = virtX,
        virtualY = virtY,
        curX = realX,
        curY = realY
      )
    }

    /**
     * Quote an exact-input swap on the public tier (`settle = false`) or protected settlement tier
     * (`settle = true`). `xIn` uses this box's native orientation.
     */
    def quote(amount: Long,
              xIn: Boolean,
              settle: Boolean = false,
              from: LD2SwapMath.Reserves = reserves): Option[LD2SwapMath.Swap] = {
      val feeNum = if (settle) protectedFeeNum else publicFeeNum
      from.swap(amount, xIn, feeNum, paidOutBps(settle))
    }

    /**
     * Prepare an Op 0 (`PublicSwap`) input and successor box targeting output index `successor`.
     *
     * Callers attach `gate.dataInputs` as the transaction's data inputs, in that order.
     */
    def publicSwap(amount: Long,
                   xIn: Boolean,
                   minOut: Long,
                   successor: Int,
                   gate: LD2PublicGate): Try[Plan] = Try {
      require(amount > 0L && minOut >= 0L, "Invalid public swap input or minimum output")
      val swapQuote = quote(amount, xIn, settle = false).getOrElse(
        throw new IllegalArgumentException("Amount has no executable public quote")
      )
      require(swapQuote.amountOut >= minOut, "Pool quote falls below the minimum payout")

      val nextPoolBox = buildSuccessor(
        nextReserves = swapQuote.reserves,
        pendingXUp = swapQuote.feeX,
        pendingYUp = swapQuote.feeY
      )
      val boundInput = input
        .withCtxVar(0.toByte, ErgoValue.of(LD2Scripts.OpPublicSwap))
        .withCtxVar(1.toByte, ErgoValue.of(successor))
        .withCtxVar(2.toByte, ErgoValue.of(gate.emissionIdx))
        .withCtxVar(3.toByte, ErgoValue.of(gate.singletonIdx))
        .withCtxVar(5.toByte, gate.queueVar)
        .withCtxVar(64.toByte, encodeByteColl(ops.publicSwap.valueBytes))

      Plan(boundInput, nextPoolBox, swapQuote.amountOut)
    }

    /**
     * Prepare an Op 1 (`SettlementLeg`) input and successor box beside the settlement singleton.
     *
     * Supports both trading (`amountIn > 0`) and deposit-only (`amountIn == 0`, `amountOut == 0`).
     * `extraX` and `extraY` (in this box's native orientation) are the settlement's LP dues beyond
     * the swap's own paid-out fee; up to `compoundBps` of the largest proportional pair compounds
     * into reserves at the post-swap shifted ratio, and the remainder lands in pending balances.
     */
    def settleLeg(amountIn: Long,
                  xIn: Boolean,
                  singletonInputIdx: Int,
                  successor: Int,
                  extraX: Long = 0L,
                  extraY: Long = 0L,
                  compoundBps: Long = 0L): Try[Plan] = Try {
      require(amountIn >= 0L && extraX >= 0L && extraY >= 0L, "Settlement leg amounts must be nonnegative")
      require(compoundBps >= 0L && compoundBps <= 10000L, "Invalid compounding share")

      val (outputAmount, postReserves, ownFeeX, ownFeeY) =
        if (amountIn == 0L) {
          (0L, reserves, 0L, 0L)
        } else {
          val swapQuote = quote(amountIn, xIn, settle = true).getOrElse(
            throw new IllegalArgumentException("Amount has no executable settlement quote")
          )
          // Op 1 takes exactly the least input that empties a position; any more pays the same output.
          val realOut = if (xIn) reserves.realY else reserves.realX
          require(swapQuote.amountOut < realOut ||
            reserves.swapFor(realOut, xIn, protectedFeeNum, paidOutBps(settle = true)).exists(_.amountIn == amountIn),
            "A settlement leg that empties a position must take the least input that empties it")
          (swapQuote.amountOut, swapQuote.reserves, swapQuote.feeX, swapQuote.feeY)
        }

      val (compX, compY) = proportionalCompound(extraX, extraY, compoundBps, postReserves)
      val finalReserves = postReserves.copy(
        realX = Math.addExact(postReserves.realX, compX),
        realY = Math.addExact(postReserves.realY, compY)
      )
      val pendingXUp = Math.addExact(ownFeeX, Math.subtractExact(extraX, compX))
      val pendingYUp = Math.addExact(ownFeeY, Math.subtractExact(extraY, compY))
      val nextPoolBox = buildSuccessor(finalReserves, pendingXUp, pendingYUp)

      val terms = encodeLongColl(Vector(if (xIn) 1L else 0L, amountIn, outputAmount, compX, compY))
      val boundInput = input
        .withCtxVar(0.toByte, ErgoValue.of(LD2Scripts.OpSettle))
        .withCtxVar(1.toByte, ErgoValue.of(successor))
        .withCtxVar(2.toByte, ErgoValue.of(singletonInputIdx))
        .withCtxVar(4.toByte, terms)
        .withCtxVar(64.toByte, encodeByteColl(ops.settle.valueBytes))

      Plan(boundInput, nextPoolBox, outputAmount)
    }

    /** Construct the pool successor box with updated reserves, pending balances and (if FR) accumulators. */
    private[v2] def buildSuccessor(nextReserves: LD2SwapMath.Reserves,
                                   pendingXUp: Long,
                                   pendingYUp: Long): UTXO = {
      val nextPendingX = Math.addExact(balances(0), pendingXUp)
      val nextPendingY = Math.addExact(balances(1), pendingYUp)
      val rentBuffer   = balances(2)
      val totalX       = Math.addExact(nextReserves.realX, nextPendingX)
      val totalY       = Math.addExact(nextReserves.realY, nextPendingY)
      val nextValue    = if (xIsErg) Math.addExact(totalX, rentBuffer) else rentBuffer

      val nextTokens = fullRange match {
        case Some(meta) =>
          val provHeld = input.tokens.last
          val xTok = tokenX.map(tid => Token(tid, totalX)).toSeq
          Seq(Token(id, 1L)) ++ xTok ++ Seq(Token(tokenY, totalY), provHeld)
        case None =>
          val xTok = tokenX.filter(_ => totalX > 0L).map(tid => Token(tid, totalX)).toSeq
          val yTok = if (totalY > 0L) Seq(Token(tokenY, totalY)) else Seq.empty
          Seq(Token(id, 2L)) ++ xTok ++ yTok
      }

      val baseBox = input.toUTXO
        .copy(value = nextValue, tokens = nextTokens)
        .withRegNum(6, encodeLongColl(Vector(nextPendingX, nextPendingY, rentBuffer)))

      fullRange.fold(baseBox) { meta =>
        val nextAccX = meta.accX + LDHelpers.SCALE * pendingXUp / meta.liveSupply
        val nextAccY = meta.accY + LDHelpers.SCALE * pendingYUp / meta.liveSupply
        baseBox.withRegNum(5, ErgoValue.pairOf(ErgoValue.of(nextAccX.bigInteger), ErgoValue.of(nextAccY.bigInteger)))
      }
    }
  }

  /**
   * Compute the largest proportional `(compoundX, compoundY)` pair up to `compoundBps` of
   * `(extraX, extraY)` that leaves the post-swap shifted price unchanged under `LD2_PoolSwap`.
   */
  def proportionalCompound(extraX: Long,
                           extraY: Long,
                           compoundBps: Long,
                           postReserves: LD2SwapMath.Reserves): (Long, Long) = {
    if (extraX <= 0L || extraY <= 0L || compoundBps <= 0L) {
      (0L, 0L)
    } else {
      val postX = postReserves.virtualX + postReserves.realX
      val postY = postReserves.virtualY + postReserves.realY
      val capX  = (BigInt(extraX) * compoundBps / 10000).toLong
      val capY  = (BigInt(extraY) * compoundBps / 10000).toLong
      if (capX <= 0L || capY <= 0L || postX <= 0 || postY <= 0) {
        (0L, 0L)
      } else {
        val xIsLimiting = postY * capX <= postX * capY
        val cx = if (xIsLimiting) capX else (BigInt(capY) * postX / postY).toLong
        val cy = if (xIsLimiting) (BigInt(capX) * postY / postX).toLong else capY
        if (cx > 0L && cy > 0L) (cx, cy) else (0L, 0L)
      }
    }
  }

  // ── Authenticated state parsing ────────────────────────────────────────────────────────────────

  /** Parse and validate a live V2 full-range pool box against `scripts.fullRange.guard`. */
  def fullRange(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Pool] = Try {
    require(input.contract == scripts.fullRange.guard && input.registers.size == 5,
      "Unexpected full-range pool contract or register count")

    val policy   = input.parseCollReg[Long](0).toVector
    val rawAccs  = input.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val balances = input.parseCollReg[Long](2).toVector
    val identity = input.parseCollReg[Coll[Byte]](3).toVector.map(_.toArray)
    val lockedLp = input.parseReg[Long](4)

    require(identity.size == 5, "Full-range identity must have 5 entries")
    require(identity(1).length == 32 && (identity(0).isEmpty || identity(0).length == 32), "Invalid full-range pair IDs")
    require(!identity(0).sameElements(identity(1)), "Full-range pair tokens must be distinct")
    require(identity.drop(2).forall(_.length == 32), "Invalid full-range deployment IDs")

    val tokenX             = if (identity(0).isEmpty) None else Some(new ErgoId(identity(0)))
    val tokenY             = new ErgoId(identity(1))
    val vaultNft           = new ErgoId(identity(2))
    val provisionToken     = new ErgoId(identity(3))
    val provisionGuardHash = identity(4)
    val xIsErg             = tokenX.isEmpty

    require(
      policy.size == 4 &&
      policy(0) > 0L && policy(0) <= 10000L &&
      policy(1) >= policy(0) && policy(1) <= 10000L &&
      policy(2) >= 0L && policy(2) <= 10000L - policy(0) &&
      policy(3) >= 0L && policy(3) <= 10000L - policy(1),
      "Invalid full-range fee policy"
    )
    require(balances.size == 3 && balances(0) >= 0L && balances(1) >= 0L && balances(2) >= LDHelpers.MIN_RENT,
      "Invalid full-range balances or rent buffer")

    val expectedTokens = if (xIsErg) 3 else 4
    require(input.tokens.size == expectedTokens && input.tokens.head.amount == 1L, "Invalid full-range token layout")
    val poolNft = input.tokens.head.id
    // The vault NFT is in the set too, so `fullRangeIds` can never refuse a pool this accepts.
    require(
      Set(Some(poolNft), tokenX, Some(tokenY), Some(provisionToken), Some(vaultNft)).flatten.size == expectedTokens + 1,
      "Full-range identities must be distinct"
    )
    require(
      (xIsErg || input.tokens(1).id == tokenX.get) &&
      input.tokens(expectedTokens - 2).id == tokenY &&
      input.tokens(expectedTokens - 1).id == provisionToken,
      "Full-range token positions do not match identity"
    )
    require(xIsErg || input.value == balances(2), "Token/token pool ERG value must equal its rent buffer")

    val liveSupply = Math.subtractExact(LDHelpers.LOCKED_LP, lockedLp)
    require(lockedLp >= 0L && liveSupply >= LDHelpers.MIN_SUPPLY, "Invalid full-range share supply")
    val accX = BigInt(rawAccs._1.toBytes.toArray)
    val accY = BigInt(rawAccs._2.toBytes.toArray)
    require(accX >= 0 && accY >= 0, "Invalid full-range accumulators")

    val heldX = if (xIsErg) Math.subtractExact(input.value, balances(2)) else tokenSum(input, tokenX.get)
    val heldY = tokenSum(input, tokenY)
    val realX = Math.subtractExact(heldX, balances(0))
    val realY = Math.subtractExact(heldY, balances(1))
    require(realX > 0L && realY > 0L, "Full-range reserves must be positive")

    val meta = FullRangeMeta(vaultNft, provisionToken, provisionGuardHash, accX, accY, liveSupply)
    new Pool(input, tokenX, tokenY, LD2SwapMath.Reserves(realX, realY, BigInt(0), BigInt(0)),
      policy, balances, scripts, Some(meta), fullRange(_, scripts))
  }

  /** Parse and validate a live V2 CL position box for a mint-proven `positionId`. */
  def position(input: InputUTXO, scripts: LD2Scripts.Compiled, positionId: ErgoId): Try[Pool] = Try {
    require(input.contract == scripts.cl.guard && input.registers.size == 4,
      "Unexpected CL position contract or register count")

    val policy     = input.parseCollReg[Long](0).toVector
    val rawOffsets = input.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val balances   = input.parseCollReg[Long](2).toVector
    val identity   = input.parseCollReg[Coll[Byte]](3).toVector.map(_.toArray)

    require(identity.size == 2 && identity(1).length == 32 && (identity(0).isEmpty || identity(0).length == 32),
      "Invalid CL pair identity")
    require(!identity(0).sameElements(identity(1)), "CL pair tokens must be distinct")

    val tokenX = if (identity(0).isEmpty) None else Some(new ErgoId(identity(0)))
    val tokenY = new ErgoId(identity(1))
    val xIsErg = tokenX.isEmpty

    require(
      input.tokens.size <= 3 &&
      input.tokens.headOption.contains(Token(positionId, 2L)) &&
      !tokenX.contains(positionId) && positionId != tokenY &&
      input.tokens.drop(1).forall(t => tokenX.contains(t.id) || t.id == tokenY),
      "Wrong CL token layout"
    )
    require(
      policy.size == 5 &&
      policy(0) >= 9500L && policy(0) <= 9990L &&
      policy(1) >= policy(0) && policy(1) <= 10000L &&
      policy(2) >= 0L && policy(2) <= 10000L - policy(1) &&
      policy(3) >= LDHelpers.MIN_RENT &&
      policy(4) >= 0L && policy(4) <= 10000L,
      "Invalid CL fee policy"
    )
    require(balances.size == 3 && balances(0) >= 0L && balances(1) >= 0L && balances(2) >= policy(3),
      "Invalid CL balances or rent buffer")
    require(xIsErg || input.value == balances(2), "Token/token CL ERG value must equal its rent buffer")

    val virtualX = BigInt(rawOffsets._1.toBytes.toArray)
    val virtualY = BigInt(rawOffsets._2.toBytes.toArray)
    require(
      virtualX > 0 && virtualY > 0 && virtualX <= MaxClVirtualOffset && virtualY <= MaxClVirtualOffset,
      "Invalid CL virtual offsets"
    )

    val heldX = if (xIsErg) Math.subtractExact(input.value, balances(2)) else tokenSum(input, tokenX.get)
    val heldY = tokenSum(input, tokenY)
    val realX = Math.subtractExact(heldX, balances(0))
    val realY = Math.subtractExact(heldY, balances(1))
    require(realX >= 0L && realY >= 0L, "Invalid CL tradable reserves")

    new Pool(input, tokenX, tokenY, LD2SwapMath.Reserves(realX, realY, virtualX, virtualY),
      policy, balances, scripts, None, position(_, scripts, positionId))
  }

  /** Parse either a full-range pool or a CL position box, dispatching on its guard contract. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Pool] =
    if (input.contract == scripts.fullRange.guard) fullRange(input, scripts)
    else if (input.contract == scripts.cl.guard && input.tokens.nonEmpty) position(input, scripts, input.tokens.head.id)
    else Try(throw new IllegalArgumentException("Input is neither a V2 full-range pool nor a CL position"))

  /**
   * Build a single-pool direct public swap transaction (Op 0, successor at output 0, payout at
   * output 1, with the gate's data inputs).
   */
  def direct(ctx: BlockchainContext,
             pool: Pool,
             amount: Long,
             xIn: Boolean,
             minOut: Long,
             funding: Seq[InputUTXO],
             gate: LD2PublicGate,
             recipient: Address,
             change: Address): Try[UnsignedTransaction] =
    pool.publicSwap(amount, xIn, minOut, successor = 0, gate).map { plan =>
      val outToken = if (xIn) Some(pool.tokenY) else pool.tokenX
      val payoutTokens = outToken.map(id => Token(id, plan.outputAmount)).toSeq
      val payoutErg    = if (outToken.isDefined) Parameters.MinFee else math.max(Parameters.MinFee, plan.outputAmount)
      val payoutBox    = UTXO(Contract.fromAddress(recipient), payoutErg, payoutTokens)

      TxBuilder(ctx)
        .setInputs((plan.input +: funding): _*)
        .setDataInputs(gate.dataInputs: _*)
        .setOutputs(plan.successor, payoutBox)
        .buildTx(Parameters.MinFee, change)
    }

  private def tokenSum(box: InputUTXO, tokenId: ErgoId): Long =
    box.tokens.foldLeft(0L)((sum, t) => if (t.id == tokenId) Math.addExact(sum, t.amount) else sum)

  private def encodeByteColl(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def encodeLongColl(values: Seq[Long])   = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
}
