package lithosdex.v2

import lithosdex.LDHelpers
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/** Transaction construction for an authenticated V2 box. Indexers establish the hub or mint identity first. */
object LD2Swaps {
  final case class Plan(input: InputUTXO, successor: UTXO, outputAmount: Long)
  final case class Matched(x: Long = 0L, y: Long = 0L)
  final case class Opening(height: Int, proof: Array[Byte], beaconIndex: Int, configIndex: Int, holdingIndex: Int,
                           openerIndex: Int, producer: Contract, winningBid: Long, minerPayoutIndex: Int, close: Boolean = false,
                           matched: Matched = Matched())
  final case class Continuation(height: Int, proof: Array[Byte], anchorIndex: Int, anchor: Option[Pool] = None,
                                matched: Matched = Matched())
  final case class GenesisProof(proof: Array[Byte], beaconIndex: Int, configIndex: Int, holdingIndex: Int)

  final class Pool private[LD2Swaps](val input: InputUTXO, val tokenY: ErgoId, val reserves: LD2SwapMath.Reserves,
                                    val policy: Vector[Long], val balances: Vector[Long], val session: Vector[Long],
                                    scripts: LD2Contracts.PoolScripts, accumulator: Option[(BigInt, BigInt, Long)]) {
    def hubAccounting: (BigInt, BigInt, Long) =
      accumulator.getOrElse(throw new IllegalArgumentException("Position is not a hub"))

    def quote(amount: Long, xIn: Boolean, lithos: Boolean = false): Option[LD2SwapMath.Swap] = {
      val surge = if (lithos || accumulator.isEmpty) None else Some(LD2SwapMath.Surge(policy(6), policy(7), policy(8)))
      reserves.swap(amount, xIn, policy(if (lithos) 1 else 0), policy(2), surge)
    }

    def publicSwap(height: Int, amount: Long, xIn: Boolean, minOut: Long, successor: Int): Try[Plan] = Try {
      require(session.head < height, "Position already has a protected session at this height")
      val (next, out) = settlement(amount, xIn, minOut, lithos = false, (0L, 0L))
      Plan(contextual(0, successor, scripts.publicSwap), next, out)
    }

    def open(amount: Long, xIn: Boolean, minOut: Long, successor: Int, opening: Opening): Try[Plan] = Try {
      require(session.head < opening.height && opening.winningBid >= 0L, "Invalid opening height or priority bid")
      val ops = scripts.protectedOps.getOrElse(throw new IllegalArgumentException("Position has no protected operations"))
      val lp = (BigInt(opening.winningBid) * policy(if (accumulator.isDefined) 4 else 3) / LDHelpers.FEE_DENOM).toLong
      val cross = crossing(opening.matched, Some(this))
      val (next, out) = settlement(amount, xIn, minOut, lithos = true, (Math.addExact(lp, cross._1), cross._2))
      val phase = if (opening.close) 2L else 1L
      val terms = longs(Vector(opening.height.toLong, phase, opening.winningBid))
      val producer = bytes(opening.producer.hashedPropBytes)
      val stamped = if (accumulator.isDefined) next.withRegNum(8, ErgoValue.pairOf(terms, producer))
      else next.withRegNum(7, terms).withRegNum(8, producer)
      val spend = matchedInput(openingInput(successor, input, opening), opening.matched).withCtxVar(64.toByte, bytes(ops.open.valueBytes))
      Plan(spend, stamped, out)
    }

    def continue(amount: Long, xIn: Boolean, minOut: Long, successor: Int, continuation: Continuation): Try[Plan] = Try {
      require(session.head == continuation.height && session(1) == 1L, "Position has no active session at this height")
      requireProof(continuation.proof)
      val ops = scripts.protectedOps.getOrElse(throw new IllegalArgumentException("Position has no protected operations"))
      val (next, out) = settlement(amount, xIn, minOut, lithos = true, crossing(continuation.matched, continuation.anchor))
      val spend = input.withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(successor))
        .withCtxVar(10.toByte, bytes(continuation.proof)).withCtxVar(18.toByte, ErgoValue.of(continuation.anchorIndex))
      Plan(matchedInput(spend, continuation.matched).withCtxVar(64.toByte, bytes(ops.continue.valueBytes)), next, out)
    }

    def rebateBps: Long = policy(if (accumulator.isDefined) 5 else 4)

    /** An authenticated close spends a known lot and credits the rebate separately from the base curve proceeds. */
    def close(height: Int, producer: Contract, successor: Int, members: Vector[(Int, Int)], payout: Int,
              lot: Long, ergProceeds: Boolean, base: Long, rebate: Long, genesis: Option[GenesisProof],
              feeOutput: Int = -1): Try[Plan] = Try {
      val opens = session.head < height
      require(opens == genesis.isDefined && (opens || (session.head == height && session(1) == 1L)),
        "A close requires the current active session or a fresh genesis and parent proof")
      require(lot >= 0L && base >= 0L && rebate >= 0L && (lot == 0L) == members.isEmpty, "Invalid close accounting")
      val ops = scripts.protectedOps.getOrElse(throw new IllegalArgumentException("Position has no protected operations"))
      val gross = Math.addExact(base, rebate)
      val start = input.toUTXO
      val next = if (ergProceeds) start.setValue(Math.addExact(start.value, gross)).removeToken(tokenY, lot)
      else {
        val oldLit = input.tokens.lift(1).map(_.amount).getOrElse(0L)
        Math.addExact(oldLit, gross)
        if (gross == 0L) start else start.subValue(lot).addToken(Token(tokenY, gross))
      }
      val terms = longs(Vector(height.toLong, 2L, if (opens) 0L else session(2)))
      val producerHash = bytes(producer.hashedPropBytes)
      val accounted = withFees(next, if (ergProceeds) rebate else 0L, if (ergProceeds) 0L else rebate)
      val stamped = if (accumulator.isDefined) accounted.withRegNum(8, ErgoValue.pairOf(terms, producerHash))
      else accounted.withRegNum(7, terms).withRegNum(8, producerHash)
      val spend = input.withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(1.toByte, ErgoValue.of(successor))
      val witnessed = genesis.fold(spend) { g =>
        requireProof(g.proof)
        spend.withCtxVar(10.toByte, bytes(g.proof)).withCtxVar(11.toByte, ErgoValue.of(g.beaconIndex))
          .withCtxVar(12.toByte, ErgoValue.of(g.configIndex)).withCtxVar(13.toByte, ErgoValue.of(g.holdingIndex))
      }
      val acted = witnessed.withCtxVar(20.toByte, ErgoValue.of(Colls.fromArray(members.toArray), ErgoType.pairType(scalaIntType, scalaIntType)))
        .withCtxVar(21.toByte, ErgoValue.of(payout)).withCtxVar(22.toByte, ErgoValue.of(feeOutput))
        .withCtxVar(64.toByte, bytes(ops.close.valueBytes))
      Plan(acted, stamped, lot)
    }

    private def contextual(op: Byte, successor: Int, logic: Contract): InputUTXO =
      input.withCtxVar(0.toByte, ErgoValue.of(op)).withCtxVar(1.toByte, ErgoValue.of(successor))
        .withCtxVar(64.toByte, bytes(logic.valueBytes))

    private def crossing(matched: Matched, anchor: Option[Pool]): (Long, Long) = {
      if (matched.x == 0L && matched.y == 0L) (0L, 0L)
      else {
        val parent = anchor.getOrElse(throw new IllegalArgumentException("Matched flow needs the proven parent quote"))
        require(parent.input.tokens.head == input.tokens.head && parent.input.contract == input.contract, "Anchor is for another position")
        require(matched.x > 0L && matched.y > 0L && matchAtParent(parent, matched.x, matched.y) == matched,
          "Matched amounts do not clear at the parent midpoint")
        val share = if (accumulator.isDefined) policy(3) else 5000L
        val fee = BigInt(LDHelpers.FEE_DENOM - policy(1)) * share
        val scale = BigInt(LDHelpers.FEE_DENOM).pow(2)
        ((matched.x * fee / scale).toLong, (matched.y * fee / scale).toLong)
      }
    }

    private def settlement(amount: Long, xIn: Boolean, minOut: Long, lithos: Boolean,
                           extra: (Long, Long)): (UTXO, Long) = {
      require(amount >= 0L && minOut >= 0L, "Invalid input amount or minimum payout")
      val initial = input.toUTXO
      val (changed, out, feeX, feeY) = if (lithos && amount == 0L) (initial, 0L, 0L, 0L)
      else {
        val swap = quote(amount, xIn, lithos).getOrElse(throw new IllegalArgumentException("Amount has no executable quote"))
        val next = if (xIn) initial.setValue(Math.addExact(initial.value, amount)).removeToken(tokenY, swap.amountOut)
        else {
          val oldLit = input.tokens.lift(1).map(_.amount).getOrElse(0L)
          Math.addExact(oldLit, amount)
          initial.subValue(swap.amountOut).addToken(Token(tokenY, amount))
        }
        (next, swap.amountOut, swap.feeX, swap.feeY)
      }
      require(out >= minOut, "Pool quote falls below the minimum payout")
      val funded = changed.setValue(Math.addExact(changed.value, extra._1))
      val paid = if (extra._2 == 0L) funded else {
        Math.addExact(funded.tokens.lift(1).map(_.amount).getOrElse(0L), extra._2)
        funded.addToken(Token(tokenY, extra._2))
      }
      (withFees(paid, Math.addExact(feeX, extra._1), Math.addExact(feeY, extra._2)), out)
    }

    private def withFees(output: UTXO, earnedX: Long, feeY: Long): UTXO = {
      val accounted = output.withRegNum(6,
        longs(Vector(Math.addExact(balances(0), earnedX), Math.addExact(balances(1), feeY), balances(2))))
      accumulator.fold(accounted) { case (x, y, supply) =>
        val accX = x + LDHelpers.SCALE * earnedX / supply
        val accY = y + LDHelpers.SCALE * feeY / supply
        accounted.withRegNum(7, ErgoValue.pairOf(ErgoValue.of(accX.bigInteger), ErgoValue.of(accY.bigInteger)))
      }
    }
  }

  def matchAtParent(anchor: Pool, offeredX: Long, offeredY: Long): Matched = {
    val start = anchor.reserves
    val x = start.virtualX + start.realX
    val y = start.virtualY + start.realY
    if (offeredX <= 0L || offeredY <= 0L || x <= 0 || y <= 0) Matched()
    else {
      val matchedX = BigInt(offeredX).min(((BigInt(offeredY) + 1) * x - 1) / y)
      val matchedY = matchedX * y / x
      if (matchedY == 0) Matched() else Matched(matchedX.toLong, matchedY.toLong)
    }
  }

  def hub(input: InputUTXO, contracts: LD2Contracts.Hub): Try[Pool] = Try {
    require(input.tokens.size == 3 && input.tokens.head == Token(contracts.poolNft, 1L) &&
      input.tokens(1).id == contracts.tokenY && input.tokens(2).id == contracts.provisionToken, "Wrong hub identity")
    val acc = input.parseReg[(sigma.BigInt, sigma.BigInt)](3)
    val supply = Math.subtractExact(LDHelpers.LOCKED_LP, input.parseReg[Long](0))
    require(supply >= LDHelpers.MIN_SUPPLY, "Invalid hub share supply")
    val session = input.parseReg[(Coll[Long], Coll[Byte])](4)._1.toArray.toVector
    val policy = input.parseCollReg[Long](1).toVector
    read(input, contracts.tokenY, contracts.pool, policy, session, 0, 0,
      Some((BigInt(acc._1.toBytes.toArray), BigInt(acc._2.toBytes.toArray), supply)))
  }

  def position(input: InputUTXO, contracts: LD2Contracts.CL, positionId: ErgoId): Try[Pool] = Try {
    require(input.tokens.size <= 2 && input.tokens.headOption.contains(Token(positionId, 2L)) &&
      positionId != contracts.tokenY && input.tokens.lift(1).forall(_.id == contracts.tokenY), "Wrong CL identity")
    val offsets = input.parseReg[(sigma.BigInt, sigma.BigInt)](1)
    val maxOffset = BigInt(Long.MaxValue).pow(2)
    val vx = BigInt(offsets._1.toBytes.toArray)
    val vy = BigInt(offsets._2.toBytes.toArray)
    require(vx > 0 && vy > 0 && vx <= maxOffset && vy <= maxOffset, "Invalid CL virtual reserves")
    read(input, contracts.tokenY, contracts.pool, input.parseCollReg[Long](0).toVector,
      input.parseCollReg[Long](3).toVector, vx, vy, None)
  }

  def direct(ctx: BlockchainContext, pool: Pool, amount: Long, xIn: Boolean, minOut: Long,
             funding: Seq[InputUTXO], recipient: Address, change: Address): Try[UnsignedTransaction] =
    pool.publicSwap(ctx.getHeight, amount, xIn, minOut, successor = 0).map { plan =>
      val tokens = if (xIn) Seq(Token(pool.tokenY, plan.outputAmount)) else Seq.empty
      val value = if (xIn) Parameters.MinFee else math.max(Parameters.MinFee, plan.outputAmount)
      val payment = UTXO(Contract.fromAddress(recipient), value, tokens)
      TxBuilder(ctx).setInputs((plan.input +: funding): _*).setOutputs(plan.successor, payment).buildTx(Parameters.MinFee, change)
    }

  private def read(input: InputUTXO, tokenY: ErgoId, scripts: LD2Contracts.PoolScripts, policy: Vector[Long],
                   session: Vector[Long], vx: BigInt, vy: BigInt, acc: Option[(BigInt, BigInt, Long)]): Pool = {
    require(input.contract == scripts.guard && input.registers.size == 5, "Unexpected pool contract or registers")
    val balances = input.parseCollReg[Long](2).toVector
    require(balances.size == 3 && balances.forall(_ >= 0L) && policy.size == (if (acc.isDefined) 9 else 6) &&
      session.size == 3, "Invalid pool state")
    require(balances(2) >= (if (acc.isDefined) LDHelpers.MIN_RENT else policy(5)), "Insufficient rent buffer")
    val realX = Math.subtractExact(Math.subtractExact(input.value, balances(0)), balances(2))
    val realY = Math.subtractExact(input.tokens.lift(1).map(_.amount).getOrElse(0L), balances(1))
    require(if (acc.isDefined) realX > 0L && realY > 0L else realX >= 0L && realY >= 0L, "Invalid tradable reserves")
    new Pool(input, tokenY, LD2SwapMath.Reserves(realX, realY, vx, vy), policy, balances, session, scripts, acc)
  }

  private def openingInput(successor: Int, input: InputUTXO, o: Opening): InputUTXO = {
    requireProof(o.proof)
    input.withCtxVar(0.toByte, ErgoValue.of(1.toByte)).withCtxVar(1.toByte, ErgoValue.of(successor))
      .withCtxVar(10.toByte, bytes(o.proof)).withCtxVar(11.toByte, ErgoValue.of(o.beaconIndex))
      .withCtxVar(12.toByte, ErgoValue.of(o.configIndex)).withCtxVar(13.toByte, ErgoValue.of(o.holdingIndex))
      .withCtxVar(14.toByte, ErgoValue.of(o.openerIndex)).withCtxVar(15.toByte, ErgoValue.of(o.winningBid))
      .withCtxVar(16.toByte, ErgoValue.of(o.minerPayoutIndex)).withCtxVar(17.toByte, ErgoValue.of(if (o.close) 2L else 1L))
  }

  private def requireProof(proof: Array[Byte]): Unit =
    require(proof.nonEmpty && proof.length <= 16384, "Parent UTXO proof is outside the pool limit")

  private def matchedInput(input: InputUTXO, matched: Matched): InputUTXO =
    if (matched.x == 0L && matched.y == 0L) input
    else input.withCtxVar(23.toByte, ErgoValue.of(matched.x)).withCtxVar(24.toByte, ErgoValue.of(matched.y))

  private def bytes(v: Array[Byte]) = ErgoValue.of(Colls.fromArray(v), scalaByteType)
  private def longs(v: Seq[Long]) = ErgoValue.of(Colls.fromArray(v.toArray), scalaLongType)
}
