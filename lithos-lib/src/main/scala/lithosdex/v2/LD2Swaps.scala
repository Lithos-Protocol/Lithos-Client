package lithosdex.v2

import lithosdex.LDHelpers
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Pool state parsing and swap/session transition builders for authenticated LithosDex V2 boxes.
 *
 * Callers must authenticate the hub deployment or CL mint provenance via `LDDeployments` before
 * wrapping an input box into a [[Pool]]. All amounts are in raw units (nanoERG for X, raw LIT for Y).
 */
object LD2Swaps {

  /** One prepared pool spend: context-bound input, successor box, and gross swap output amount. */
  final case class Plan(input: InputUTXO, successor: UTXO, outputAmount: Long)

  /** Gross ERG/LIT volume cleared via CoW at the proven parent midpoint. */
  final case class Matched(x: Long = 0L, y: Long = 0L)
  private[v2] final case class CowFees(lp: Matched, holding: Matched)

  /**
   * Context parameters for opening a protected session (Op 1, `OpenCustomerBatch`).
   *
   * @param height           candidate block height being opened
   * @param proof            AVL+ parent UTXO membership proof bytes for this pool box
   * @param beaconIndex      data input index of the current-height genesis beacon
   * @param configIndex      data input index of the emission config NFT box
   * @param holdingIndex     data input index of the sibling genesis holding box
   * @param openerIndex      input index of the opening customer order box
   * @param producer         designated producer script from holding R8
   * @param winningBid       opening winner's priority first-place bid in nanoERG
   * @param rollupFeeIndex   output index of the rollup fee receipt (tagged with SELF.id)
   * @param close            true to seal directly into Closed (phase 2), false for Active (phase 1)
   * @param matched          optional CoW volume cleared at the parent midpoint
   */
  final case class Opening(height: Int,
                           proof: Array[Byte],
                           beaconIndex: Int,
                           configIndex: Int,
                           holdingIndex: Int,
                           openerIndex: Int,
                           producer: Contract,
                           winningBid: Long,
                           rollupFeeIndex: Int,
                           close: Boolean = false,
                           matched: Matched = Matched())

  /** Context parameters for continuing an Active protected session (Op 2, `ContinueCustomer`). */
  final case class Continuation(height: Int,
                                proof: Array[Byte],
                                anchorIndex: Int,
                                anchor: Option[Pool] = None,
                                matched: Matched = Matched())

  /** Parent proof and genesis data-input indices required when closing directly from idle (`OpenArb`). */
  final case class GenesisProof(proof: Array[Byte],
                                beaconIndex: Int,
                                configIndex: Int,
                                holdingIndex: Int)

  /** Per-position witness for a venue-free close. Only the coordinator carries aggregate terms. */
  final case class GroupWitness(coordinator: Int,
                                memberIndex: Int,
                                terms: Vector[Long],
                                totals: Option[Vector[Long]],
                                producerInput: Int)

  private val MaxProofBytes: Int      = 16384
  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue).pow(2)

  // ── Parsed pool representation ─────────────────────────────────────────────────────────────────

  /**
   * Validated snapshot of one live V2 hub or CL position box.
   *
   * @param input       on-chain input box carrying the pool NFT (hub) or 2 position units (CL)
   * @param tokenY      paired token ID (LIT)
   * @param reserves    tradable reserves excluding pending fees and rent buffer, plus virtual offsets
   * @param policy      9-field hub R5 policy or 6-field CL R4 policy
   * @param balances    R6 `[pendingErg, pendingLit, rentBuffer]`
   * @param session     `[sessionHeight, phase, winningBid]`
   * @param scripts     compiled guard and operation scripts for this pool
   * @param accumulator `Some((accErg, accLit, liveSupply))` for the hub, `None` for CL positions
   */
  final class Pool private[LD2Swaps](val input: InputUTXO,
                                     val tokenY: ErgoId,
                                     val reserves: LD2SwapMath.Reserves,
                                     val policy: Vector[Long],
                                     val balances: Vector[Long],
                                     val session: Vector[Long],
                                     scripts: LD2Contracts.PoolScripts,
                                     accumulator: Option[(BigInt, BigInt, Long)],
                                     parse: InputUTXO => Try[Pool]) {

    /** Read `box` as a later state of this same position. */
    def follow(box: InputUTXO): Try[Pool] = parse(box)

    /** Hub fee-per-share accumulators `(accErg, accLit)` at 1e27 scale and live LP share supply. */
    def hubAccounting: (BigInt, BigInt, Long) =
      accumulator.getOrElse(throw new IllegalArgumentException("Position is not a hub"))

    /** LP arbitrage rebate share in basis points (`policy(5)` on hub, `policy(4)` on CL). */
    def rebateBps: Long = policy(if (accumulator.isDefined) 5 else 4)

    private[v2] def groupPins: Vector[Byte] = scripts.groupPins
    def rollupFee: Contract = scripts.rollupFee

    /** Portion of the opening bid that goes to pending ERG. */
    def lpPriorityBid(bid: Long): Long =
      (BigInt(bid) * policy(if (accumulator.isDefined) 4 else 3) / LDHelpers.FEE_DENOM).toLong

    /**
     * Quote an exact-input swap on the public tier (`lithos = false`, with hub surge) or protected Lithos tier.
     * `from` prices a later trade on the reserves an earlier quote leaves.
     */
    def quote(amount: Long,
              xIn: Boolean,
              lithos: Boolean = false,
              from: LD2SwapMath.Reserves = reserves): Option[LD2SwapMath.Swap] = {
      val publicSurge =
        if (lithos || accumulator.isEmpty) None
        else Some(LD2SwapMath.Surge(policy(6), policy(7), policy(8)))
      val feeNum = policy(if (lithos) 1 else 0)

      from.swap(amount, xIn, feeNum, policy(2), publicSurge)
    }

    /** Public swaps can spend idle or same-height closed positions. */
    def publicReadyAt(height: Int): Boolean =
      session.head < height || (session.head == height && session(1) == 2L)

    /** Prepare an Op 0 (`PublicSwap`) input and successor box targeting output index `successor`. */
    def publicSwap(height: Int,
                   amount: Long,
                   xIn: Boolean,
                   minOut: Long,
                   successor: Int): Try[Plan] = Try {
      require(publicReadyAt(height), "Position is unavailable for public swaps at this height")

      val (nextPoolBox, outputAmount) = applySwapAndFees(
        amount = amount,
        xIn = xIn,
        minOut = minOut,
        lithos = false
      )
      Plan(bindOpLogic(0.toByte, successor, scripts.publicSwap), nextPoolBox, outputAmount)
    }

    /** Prepare an Op 1 (`OpenCustomerBatch`) input and session-stamped successor box. */
    def open(amount: Long,
             xIn: Boolean,
             minOut: Long,
             successor: Int,
             opening: Opening): Try[Plan] = Try {
      require(session.head < opening.height && opening.winningBid >= 0L, "Invalid opening height or priority bid")

      val protectedOps = scripts.protectedOps
      val lpBidNanoErg = lpPriorityBid(opening.winningBid)
      val cow = computeCowFees(opening.matched, Some(this))

      val (updatedPoolBox, outputAmount) = applySwapAndFees(
        amount = amount,
        xIn = xIn,
        minOut = minOut,
        lithos = true,
        priorityLpErg = lpBidNanoErg,
        cowLp = cow.lp
      )

      val targetPhase    = if (opening.close) 2L else 1L
      val sessionTerms   = encodeLongColl(Vector(opening.height.toLong, targetPhase, opening.winningBid))
      val producerDigest = encodeByteColl(opening.producer.hashedPropBytes)
      val stampedSuccessor =
        if (accumulator.isDefined) updatedPoolBox.withRegNum(8, ErgoValue.pairOf(sessionTerms, producerDigest))
        else updatedPoolBox.withRegNum(7, sessionTerms).withRegNum(8, producerDigest)

      val openInput = attachMatchedVars(bindOpeningVars(successor, input, opening), opening.matched)
        .withCtxVar(27.toByte, ErgoValue.of(scripts.cowHoldingFeeTenthsBps))
        .withCtxVar(64.toByte, encodeByteColl(protectedOps.open.valueBytes))

      Plan(openInput, stampedSuccessor, outputAmount)
    }

    /** Prepare an Op 2 (`ContinueCustomer`) input and successor box against an Active session. */
    def continue(amount: Long,
                 xIn: Boolean,
                 minOut: Long,
                 successor: Int,
                 continuation: Continuation): Try[Plan] = Try {
      require(session.head == continuation.height && session(1) == 1L, "Position has no active session at this height")
      requireBoundedProof(continuation.proof)

      val protectedOps = scripts.protectedOps
      val cowFees = computeCowFees(continuation.matched, continuation.anchor)

      val (nextPoolBox, outputAmount) = applySwapAndFees(
        amount = amount,
        xIn = xIn,
        minOut = minOut,
        lithos = true,
        cowLp = cowFees.lp
      )

      val continueInput = input
        .withCtxVar(0.toByte, ErgoValue.of(2.toByte))
        .withCtxVar(1.toByte, ErgoValue.of(successor))
        .withCtxVar(10.toByte, encodeByteColl(continuation.proof))
        .withCtxVar(18.toByte, ErgoValue.of(continuation.anchorIndex))

      val boundInput = attachMatchedVars(continueInput, continuation.matched)
        .withCtxVar(27.toByte, ErgoValue.of(scripts.cowHoldingFeeTenthsBps))
        .withCtxVar(64.toByte, encodeByteColl(protectedOps.continue.valueBytes))

      Plan(boundInput, nextPoolBox, outputAmount)
    }

    /**
     * Prepare an Op 3 (`ArbAndClose` or `OpenArb`) input and Closed (phase 2) successor box.
     *
     * Credits `base` directly to tradable reserves and `rebate` into pending fees (and hub
     * accumulators) in the proceeds asset, matching `LD2_ArbClose`.
     */
    def close(height: Int,
              producer: Contract,
              successor: Int,
              members: Vector[(Int, Int)],
              payout: Int,
              lot: Long,
              ergProceeds: Boolean,
              base: Long,
              rebate: Long,
              genesis: Option[GenesisProof],
              group: Option[GroupWitness] = None): Try[Plan] = Try {
      val isOpenArb = session.head < height
      require(
        isOpenArb == genesis.isDefined && (isOpenArb || (session.head == height && session(1) == 1L)),
        "A close requires the current active session or a fresh genesis and parent proof"
      )
      require(
        lot >= 0L && base >= 0L && rebate >= 0L &&
          (if (group.isDefined) lot > 0L else (lot == 0L) == members.isEmpty),
        "Invalid close accounting"
      )

      val protectedOps = scripts.protectedOps
      val grossProceeds = Math.addExact(base, rebate)
      val initialBox    = input.toUTXO

      val adjustedBox =
        if (ergProceeds) {
          initialBox.setValue(Math.addExact(initialBox.value, grossProceeds)).removeToken(tokenY, lot)
        } else {
          val existingLit = input.tokens.lift(1).map(_.amount).getOrElse(0L)
          Math.addExact(existingLit, grossProceeds)
          if (grossProceeds == 0L) initialBox
          else initialBox.subValue(lot).addToken(Token(tokenY, grossProceeds))
        }

      val closedSessionTerms = encodeLongColl(Vector(height.toLong, 2L, if (isOpenArb) 0L else session(2)))
      val producerDigest     = encodeByteColl(producer.hashedPropBytes)
      val creditedBox = creditPendingFees(
        output = adjustedBox,
        feeErg = if (ergProceeds) rebate else 0L,
        feeLit = if (ergProceeds) 0L else rebate
      )
      val stampedSuccessor =
        if (accumulator.isDefined) creditedBox.withRegNum(8, ErgoValue.pairOf(closedSessionTerms, producerDigest))
        else creditedBox.withRegNum(7, closedSessionTerms).withRegNum(8, producerDigest)

      val baseSpend = input
        .withCtxVar(0.toByte, ErgoValue.of(3.toByte))
        .withCtxVar(1.toByte, ErgoValue.of(successor))

      val genesisBoundSpend = genesis.fold(baseSpend) { proofData =>
        requireBoundedProof(proofData.proof)
        baseSpend
          .withCtxVar(10.toByte, encodeByteColl(proofData.proof))
          .withCtxVar(11.toByte, ErgoValue.of(proofData.beaconIndex))
          .withCtxVar(12.toByte, ErgoValue.of(proofData.configIndex))
          .withCtxVar(13.toByte, ErgoValue.of(proofData.holdingIndex))
      }

      val pairType = ErgoType.pairType(scalaIntType, scalaIntType)
      val closeInput = genesisBoundSpend
        .withCtxVar(20.toByte, ErgoValue.of(Colls.fromArray(members.toArray), pairType))
        .withCtxVar(21.toByte, ErgoValue.of(payout))
        .withCtxVar(64.toByte, encodeByteColl(protectedOps.close.valueBytes))

      val boundInput = group.fold(closeInput) { witness =>
        val participant = closeInput
          .withCtxVar(27, ErgoValue.of(witness.coordinator))
          .withCtxVar(28, ErgoValue.of(witness.memberIndex))
          .withCtxVar(29, encodeByteColl(groupPins.toArray))
          .withCtxVar(30, encodeLongColl(witness.terms))

        witness.totals.fold(participant) { totals =>
          participant.withCtxVar(31, encodeLongColl(totals))
            .withCtxVar(32, ErgoValue.of(witness.producerInput))
        }
      }
      Plan(boundInput, stampedSuccessor, lot)
    }

    private def bindOpLogic(opCode: Byte, successorIndex: Int, logic: Contract): InputUTXO =
      input
        .withCtxVar(0.toByte, ErgoValue.of(opCode))
        .withCtxVar(1.toByte, ErgoValue.of(successorIndex))
        .withCtxVar(64.toByte, encodeByteColl(logic.valueBytes))

    /** Validate CoW matched totals against the proven parent midpoint and compute floored ERG/LIT fees. */
    private[v2] def computeCowFees(matched: Matched, anchorOpt: Option[Pool]): CowFees = {
      if (matched.x == 0L && matched.y == 0L) {
        CowFees(Matched(), Matched())
      } else {
        val anchorPool = anchorOpt.getOrElse(
          throw new IllegalArgumentException("Matched flow needs the proven parent quote")
        )
        require(
          anchorPool.input.tokens.head == input.tokens.head && anchorPool.input.contract == input.contract,
          "Anchor is for another position"
        )
        require(
          matched.x > 0L && matched.y > 0L && matchAtParent(anchorPool, matched.x, matched.y) == matched,
          "Matched amounts do not clear at the parent midpoint"
        )

        val lpRate = if (accumulator.isDefined) policy(3) else LD2Contracts.ClCowLpFeeTenthsBps
        def fee(rate: Long): Matched = Matched(
          (BigInt(matched.x) * rate / LD2Contracts.CowFeeDenominator).toLong,
          (BigInt(matched.y) * rate / LD2Contracts.CowFeeDenominator).toLong)
        CowFees(fee(lpRate), fee(scripts.cowHoldingFeeTenthsBps))
      }
    }

    /** Apply the residual swap, then add the LP bid and proportional CoW liquidity at the resulting price. */
    private def applySwapAndFees(amount: Long,
                                 xIn: Boolean,
                                 minOut: Long,
                                 lithos: Boolean,
                                 priorityLpErg: Long = 0L,
                                 cowLp: Matched = Matched()): (UTXO, Long) = {
      require(amount >= 0L && minOut >= 0L, "Invalid input amount or minimum payout")

      val baseBox = input.toUTXO
      val (swappedBox, outputAmount, swapFeeErg, swapFeeLit, postSwap) =
        if (lithos && amount == 0L) {
          (baseBox, 0L, 0L, 0L, reserves)
        } else {
          val swapQuote = quote(amount, xIn, lithos).getOrElse(
            throw new IllegalArgumentException("Amount has no executable quote")
          )
          val updatedBox =
            if (xIn) {
              baseBox.setValue(Math.addExact(baseBox.value, amount)).removeToken(tokenY, swapQuote.amountOut)
            } else {
              val existingLit = input.tokens.lift(1).map(_.amount).getOrElse(0L)
              Math.addExact(existingLit, amount)
              baseBox.subValue(swapQuote.amountOut).addToken(Token(tokenY, amount))
            }
          (updatedBox, swapQuote.amountOut, swapQuote.feeX, swapQuote.feeY, swapQuote.reserves)
        }

      require(outputAmount >= minOut, "Pool quote falls below the minimum payout")

      val extraErg = Math.addExact(priorityLpErg, cowLp.x)
      val extraLit = cowLp.y
      val withExtraErg = swappedBox.setValue(Math.addExact(swappedBox.value, extraErg))
      val withExtraAssets =
        if (extraLit == 0L) {
          withExtraErg
        } else {
          Math.addExact(withExtraErg.tokens.lift(1).map(_.amount).getOrElse(0L), extraLit)
          withExtraErg.addToken(Token(tokenY, extraLit))
        }

      val compounded = proportionalCow(cowLp, postSwap)
      val finalBox = creditPendingFees(
        output = withExtraAssets,
        feeErg = Math.addExact(swapFeeErg, extraErg - compounded.x),
        feeLit = Math.addExact(swapFeeLit, extraLit - compounded.y)
      )
      (finalBox, outputAmount)
    }

    /** Update R6 pending balances and, for the hub, advance R7 fee-per-share accumulators at 1e27 scale. */
    private def creditPendingFees(output: UTXO, feeErg: Long, feeLit: Long): UTXO = {
      val updatedPending = output.withRegNum(
        6,
        encodeLongColl(Vector(Math.addExact(balances(0), feeErg), Math.addExact(balances(1), feeLit), balances(2)))
      )

      accumulator.fold(updatedPending) { case (accErg, accLit, liveSupply) =>
        val nextAccErg = accErg + LDHelpers.SCALE * feeErg / liveSupply
        val nextAccLit = accLit + LDHelpers.SCALE * feeLit / liveSupply
        updatedPending.withRegNum(7, ErgoValue.pairOf(ErgoValue.of(nextAccErg.bigInteger), ErgoValue.of(nextAccLit.bigInteger)))
      }
    }
  }

  /** Add the largest available pair at the shifted post-swap ratio, rounding the other side down. */
  private def proportionalCow(fees: Matched, reserves: LD2SwapMath.Reserves): Matched = {
    val shiftedErg = reserves.virtualX + reserves.realX
    val shiftedLit = reserves.virtualY + reserves.realY
    if (fees.x == 0L || fees.y == 0L || shiftedErg <= 0 || shiftedLit <= 0) Matched()
    else {
      val ergIsLimiting = shiftedLit * fees.x <= shiftedErg * fees.y
      val erg = if (ergIsLimiting) fees.x else (shiftedErg * fees.y / shiftedLit).toLong
      val lit = if (ergIsLimiting) (shiftedLit * fees.x / shiftedErg).toLong else fees.y
      if (erg == 0L || lit == 0L) Matched() else Matched(erg, lit)
    }
  }

  // ── Midpoint matching & authenticated state parsing ────────────────────────────────────────────

  /**
   * Largest integer `(matchedX, matchedY)` pair up to `(offeredX, offeredY)` satisfying the on-chain
   * CoW midpoint equality `matchedY == floor(matchedX * anchorShiftedY / anchorShiftedX)`.
   */
  def matchAtParent(anchor: Pool, offeredX: Long, offeredY: Long): Matched = {
    val startReserves   = anchor.reserves
    val anchorShiftedX  = startReserves.virtualX + startReserves.realX
    val anchorShiftedY  = startReserves.virtualY + startReserves.realY

    if (offeredX <= 0L || offeredY <= 0L || anchorShiftedX <= 0 || anchorShiftedY <= 0) {
      Matched()
    } else {
      val matchedX = BigInt(offeredX).min(((BigInt(offeredY) + 1) * anchorShiftedX - 1) / anchorShiftedY)
      val matchedY = matchedX * anchorShiftedY / anchorShiftedX
      if (matchedY == 0) Matched() else Matched(matchedX.toLong, matchedY.toLong)
    }
  }

  /** Parse and validate a live V2 hub input box against its compiled [[LD2Contracts.Hub]]. */
  def hub(input: InputUTXO, contracts: LD2Contracts.Hub): Try[Pool] = Try {
    require(
      input.tokens.size == 3 &&
      input.tokens.head == Token(contracts.poolNft, 1L) &&
      input.tokens(1).id == contracts.tokenY &&
      input.tokens(2).id == contracts.provisionToken,
      "Wrong hub identity"
    )

    val rawAcc     = input.parseReg[(sigma.BigInt, sigma.BigInt)](3)
    val liveSupply = Math.subtractExact(LDHelpers.LOCKED_LP, input.parseReg[Long](0))
    require(liveSupply >= LDHelpers.MIN_SUPPLY, "Invalid hub share supply")

    val sessionMeta = input.parseReg[(Coll[Long], Coll[Byte])](4)._1.toArray.toVector
    val feePolicy   = input.parseCollReg[Long](1).toVector
    val hubAcc      = (BigInt(rawAcc._1.toBytes.toArray), BigInt(rawAcc._2.toBytes.toArray), liveSupply)

    parsePoolBox(input, contracts.tokenY, contracts.pool, feePolicy, sessionMeta, BigInt(0), BigInt(0), Some(hubAcc),
      hub(_, contracts))
  }

  /** Parse and validate a live V2 CL position input box for a mint-proven `positionId`. */
  def position(input: InputUTXO, contracts: LD2Contracts.CL, positionId: ErgoId): Try[Pool] = Try {
    require(
      input.tokens.size <= 2 &&
      input.tokens.headOption.contains(Token(positionId, 2L)) &&
      positionId != contracts.tokenY &&
      input.tokens.lift(1).forall(_.id == contracts.tokenY),
      "Wrong CL identity"
    )

    val rawOffsets = input.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val virtualX   = BigInt(rawOffsets._1.toBytes.toArray)
    val virtualY   = BigInt(rawOffsets._2.toBytes.toArray)
    require(
      virtualX > 0 && virtualY > 0 && virtualX <= MaxClVirtualOffset && virtualY <= MaxClVirtualOffset,
      "Invalid CL virtual reserves"
    )

    parsePoolBox(
      input = input,
      tokenY = contracts.tokenY,
      scripts = contracts.pool,
      policy = input.parseCollReg[Long](0).toVector,
      session = input.parseCollReg[Long](3).toVector,
      virtualX = virtualX,
      virtualY = virtualY,
      accumulator = None,
      parse = position(_, contracts, positionId)
    )
  }

  /** Build a single-pool direct public swap transaction (Op 0, successor at output 0, payout at output 1). */
  def direct(ctx: BlockchainContext,
             pool: Pool,
             amount: Long,
             xIn: Boolean,
             minOut: Long,
             funding: Seq[InputUTXO],
             recipient: Address,
             change: Address): Try[UnsignedTransaction] =
    pool.publicSwap(ctx.getHeight, amount, xIn, minOut, successor = 0).map { plan =>
      val payoutTokens = if (xIn) Seq(Token(pool.tokenY, plan.outputAmount)) else Seq.empty
      val payoutErg    = if (xIn) Parameters.MinFee else math.max(Parameters.MinFee, plan.outputAmount)
      val payoutBox    = UTXO(Contract.fromAddress(recipient), payoutErg, payoutTokens)

      TxBuilder(ctx)
        .setInputs((plan.input +: funding): _*)
        .setOutputs(plan.successor, payoutBox)
        .buildTx(Parameters.MinFee, change)
    }

  // ── Internal parsing & context-var binding helpers ─────────────────────────────────────────────

  private def parsePoolBox(input: InputUTXO,
                           tokenY: ErgoId,
                           scripts: LD2Contracts.PoolScripts,
                           policy: Vector[Long],
                           session: Vector[Long],
                           virtualX: BigInt,
                           virtualY: BigInt,
                           accumulator: Option[(BigInt, BigInt, Long)],
                           parse: InputUTXO => Try[Pool]): Pool = {
    require(input.contract == scripts.guard && input.registers.size == 5, "Unexpected pool contract or registers")

    val pendingAndRent     = input.parseCollReg[Long](2).toVector
    val expectedPolicySize = if (accumulator.isDefined) 9 else 6
    require(
      pendingAndRent.size == 3 && pendingAndRent.forall(_ >= 0L) &&
      policy.size == expectedPolicySize && session.size == 3,
      "Invalid pool state"
    )

    val minRentFloor = if (accumulator.isDefined) LDHelpers.MIN_RENT else policy(5)
    require(pendingAndRent(2) >= minRentFloor, "Insufficient rent buffer")

    val realX = Math.subtractExact(Math.subtractExact(input.value, pendingAndRent(0)), pendingAndRent(2))
    val realY = Math.subtractExact(input.tokens.lift(1).map(_.amount).getOrElse(0L), pendingAndRent(1))
    require(
      if (accumulator.isDefined) realX > 0L && realY > 0L else realX >= 0L && realY >= 0L,
      "Invalid tradable reserves"
    )

    val reserves = LD2SwapMath.Reserves(realX, realY, virtualX, virtualY)
    new Pool(input, tokenY, reserves, policy, pendingAndRent, session, scripts, accumulator, parse)
  }

  private def bindOpeningVars(successorIndex: Int, input: InputUTXO, opening: Opening): InputUTXO = {
    requireBoundedProof(opening.proof)
    input
      .withCtxVar(0.toByte, ErgoValue.of(1.toByte))
      .withCtxVar(1.toByte, ErgoValue.of(successorIndex))
      .withCtxVar(10.toByte, encodeByteColl(opening.proof))
      .withCtxVar(11.toByte, ErgoValue.of(opening.beaconIndex))
      .withCtxVar(12.toByte, ErgoValue.of(opening.configIndex))
      .withCtxVar(13.toByte, ErgoValue.of(opening.holdingIndex))
      .withCtxVar(14.toByte, ErgoValue.of(opening.openerIndex))
      .withCtxVar(15.toByte, ErgoValue.of(opening.winningBid))
      .withCtxVar(16.toByte, ErgoValue.of(opening.rollupFeeIndex))
      .withCtxVar(17.toByte, ErgoValue.of(if (opening.close) 2L else 1L))
  }

  private def requireBoundedProof(proof: Array[Byte]): Unit =
    require(proof.nonEmpty && proof.length <= MaxProofBytes, "Parent UTXO proof is outside the pool limit")

  private def attachMatchedVars(input: InputUTXO, matched: Matched): InputUTXO =
    if (matched.x == 0L && matched.y == 0L) input
    else input
      .withCtxVar(23.toByte, ErgoValue.of(matched.x))
      .withCtxVar(24.toByte, ErgoValue.of(matched.y))

  private def encodeByteColl(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def encodeLongColl(values: Seq[Long])   = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
}
