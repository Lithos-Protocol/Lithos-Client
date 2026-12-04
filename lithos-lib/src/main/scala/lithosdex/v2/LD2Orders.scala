package lithosdex.v2

import lfsm.ScriptGenerator
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.scalaByteType
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import sigma.serialization.ErgoTreeSerializer
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Builds ERG/LIT order funding and atomic fills against an authenticated V2 pool.
 *
 * Orders commit a minimum net payout, target pool identity and guard, priority escrow and
 * expiry. An optional public fallback unlocks at the chosen height. Protected settlement
 * can cross two opposing orders at the parent price before routing one residual to the pool.
 */
object LD2Orders {
  private val scripts = new java.util.concurrent.ConcurrentHashMap[(NetworkType, ErgoId, Boolean), Contract]()

  /** Full-fill terms. Heights are block heights and amounts use nanoERG or raw LIT. */
  final case class Terms(sellsErg: Boolean,
                         amount: Long,
                         minimum: Long,
                         executionFee: Long,
                         bid: Long,
                         openerOnly: Boolean,
                         fallbackHeight: Int,
                         expiryHeight: Int) {
    require(amount > 0L && minimum > 0L && executionFee >= 0L && bid >= 0L, "Invalid order amounts")
    require(fallbackHeight >= 0 && expiryHeight > fallbackHeight, "Invalid order heights")
    require(!openerOnly || fallbackHeight == 0, "An opener-only order cannot use public fallback")

    private[v2] def fields: Array[Long] =
      Array(if (sellsErg) 1L else 0L, amount, minimum, executionFee, bid,
        if (openerOnly) 1L else 0L, fallbackHeight.toLong, expiryHeight.toLong)

    private[v2] def principalErg: Long = if (sellsErg) amount else 0L
    private[v2] def inputTokens(tokenY: ErgoId): Seq[Token] =
      if (sellsErg) Seq.empty else Seq(Token(tokenY, amount))
  }

  final case class Order(input: InputUTXO, target: ErgoId, guardHash: Array[Byte], terms: Terms)

  /** Compile the pair and pool register layout. The customer chooses the pool identity and guard. */
  def contract(network: NetworkType, tokenY: ErgoId, concentrated: Boolean = false): Contract =
    scripts.computeIfAbsent((network, tokenY, concentrated), _ => {
      val constants = ConstantsBuilder.create()
        .item("CONST_TOKEN_Y", Colls.fromArray(tokenY.getBytes))
        .item("CONST_CL", concentrated)
        .item("CONST_CL_COW_LP_TENTHS_BPS", LD2Contracts.ClCowLpFeeTenthsBps)
        .build()
      // Each layout must contain only its own typed register reads in the compiled expression.
      val source = ScriptGenerator.mkLithosDexScript("LD2_SwapOrder")
        .replace("POOL_SUCCESSOR_SESSION", if (concentrated) "successor.R7[Coll[Long]].get"
          else "successor.R8[(Coll[Long], Coll[Byte])].get._1")
        .replace("POOL_FEE_POLICY", if (concentrated) "pool.R4[Coll[Long]].get" else "pool.R5[Coll[Long]].get")
        .replace("POOL_VIRTUAL_OFFSETS", if (concentrated) "pool.R5[(BigInt, BigInt)].get" else "(0L.toBigInt, 0L.toBigInt)")
      Contract.fromErgoScript(network, constants, source, Seq.empty)
    })

  /** Build a funded, cancellable order. R9 carries the recipient tree for permissionless builders. */
  def fund(script: Contract, pool: LD2Swaps.Pool, recipient: Contract, terms: Terms): UTXO = {
    val cancellation = recipient.sigmaBoolean.getOrElse(
      throw new IllegalArgumentException("Order cancellation needs a wallet proposition")
    )
    val amount = Math.addExact(terms.principalErg,
      Math.addExact(Parameters.MinFee, Math.addExact(terms.executionFee, terms.bid)))
    UTXO(script, amount, terms.inputTokens(pool.tokenY), Seq(
      bytes(recipient.hashedPropBytes),
      bytes(pool.input.tokens.head.id.getBytes),
      ErgoValue.of(Colls.fromArray(terms.fields), org.ergoplatform.appkit.scalaapi.scalaLongType),
      bytes(pool.input.contract.hashedPropBytes),
      ErgoValue.of(cancellation),
      bytes(recipient.propBytes)
    ))
  }

  def parse(input: InputUTXO, script: Contract, tokenY: ErgoId): Try[Order] = Try {
    require(input.contract == script && input.registers.size == 6, "Invalid V2 order")
    val raw = input.parseCollReg[Long](2)
    require(raw.size == 8 && Set(0L, 1L)(raw(0)) && Set(0L, 1L)(raw(5)), "Invalid V2 order terms")
    val terms = Terms(raw(0) == 1L, raw(1), raw(2), raw(3), raw(4), raw(5) == 1L,
      Math.toIntExact(raw(6)), Math.toIntExact(raw(7)))
    val recipientTree = recipient(input)
    require(java.util.Arrays.equals(recipientTree.hashedPropBytes, input.parseCollReg[Byte](0)), "Invalid order recipient")
    val guard = input.parseCollReg[Byte](3)
    require(guard.length == 32 && input.tokens == terms.inputTokens(tokenY), "Invalid order assets")
    require(BigInt(input.value) > BigInt(terms.principalErg) + terms.executionFee + terms.bid, "Order is underfunded")
    val target = input.parseCollReg[Byte](1)
    require(target.length == 32, "Invalid order target")
    Order(input, new ErgoId(target), guard, terms)
  }

  /** Build an owner cancellation or a permissionless full refund at expiry. The caller funds the fee. */
  def refund(ctx: BlockchainContext,
             order: Order,
             expire: Boolean,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    require(!expire || ctx.getHeight >= order.terms.expiryHeight, "The order has not expired")
    val input = order.input.withCtxVar(0, ErgoValue.of(if (expire) 2.toByte else 1.toByte))
      .withCtxVar(2, ErgoValue.of(0))
    val payout = orderPayout(order, order.input.value, order.input.tokens)
    TxBuilder(ctx).setInputs((input +: funding): _*).setOutputs(payout).buildTx(Parameters.MinFee, change)
  }

  /** Fill an opening, continuing, or public single-order transaction. */
  def fill(ctx: BlockchainContext,
           pool: LD2Swaps.Pool,
           orders: Vector[Order],
           producer: Contract,
           change: Address,
           funding: Seq[InputUTXO],
           opening: Option[LD2Swaps.GenesisProof],
           continuation: Option[(LD2Swaps.Pool, Array[Byte])],
           data: Seq[InputUTXO],
           closeOpening: Boolean = false): Try[UnsignedTransaction] = Try {
    require(orders.nonEmpty && orders.size <= 2 && orders.map(_.terms.sellsErg).distinct.size == orders.size,
      "Select at most one order per asset")
    require(opening.isEmpty || continuation.isEmpty, "Choose one pool session transition")

    val protectedFill = opening.nonEmpty || continuation.nonEmpty
    val height        = ctx.getHeight
    val ordered       = orders.sortBy(order => (-order.terms.bid, order.input.id.toString))
    val opener        = ordered.head
    val winningBid    = if (opening.nonEmpty) opener.terms.bid else pool.session(2)
    val positionId    = pool.input.tokens.head.id
    ordered.zipWithIndex.foreach { case (order, index) =>
      val terms = order.terms
      require(order.target == positionId && order.guardHash.sameElements(pool.input.contract.hashedPropBytes),
        "Order targets another pool")
      require(height < terms.expiryHeight, "Order is expired")
      if (protectedFill && (opening.isEmpty || index != 0)) {
        require(!terms.openerOnly && terms.bid <= winningBid, "Order exceeds the bid ceiling or requires priority")
      }
      if (!protectedFill) {
        require(orders.size == 1 && !terms.openerOnly && terms.fallbackHeight > 0 && height >= terms.fallbackHeight,
          "Order is unavailable for public execution")
      }
    }

    val anchor = continuation.map(_._1).getOrElse(pool)
    val sellErg = ordered.find(_.terms.sellsErg).fold(0L)(_.terms.amount)
    val sellLit = ordered.find(!_.terms.sellsErg).fold(0L)(_.terms.amount)
    val matched = if (orders.size == 2) LD2Swaps.matchAtParent(anchor, sellErg, sellLit) else LD2Swaps.Matched()
    val residualErg = sellErg - matched.x
    val residualLit = sellLit - matched.y
    require(residualErg == 0L || residualLit == 0L, "The selected orders do not form one executable residual")
    val residualSellsErg = residualErg > 0L
    val residualAmount = math.max(residualErg, residualLit)
    val cow = pool.computeCowFees(matched, Some(anchor))
    val poolPlan = opening match {
      case Some(proof) =>
        pool.open(residualAmount, residualSellsErg, 0L, 0, LD2Swaps.Opening(
          height, proof.proof, proof.beaconIndex, proof.configIndex, proof.holdingIndex, 1,
          producer, winningBid, ordered.size + 1, closeOpening, matched
        )).get
      case None =>
        continuation match {
          case Some((parent, proof)) =>
            require(data.headOption.exists(_.id == parent.input.id), "Continuation needs the proven parent at data slot 0")
            pool.continue(residualAmount, residualSellsErg, 0L, 0,
              LD2Swaps.Continuation(height, proof, 0, Some(parent), matched)).get
          case None => pool.publicSwap(height, residualAmount, residualSellsErg, opener.terms.minimum, 0).get
        }
    }

    val orderInputs = ordered.zipWithIndex.map { case (order, index) =>
      order.input.withCtxVar(0, ErgoValue.of(0.toByte))
        .withCtxVar(1, ErgoValue.of(0))
        .withCtxVar(2, ErgoValue.of(index + 1))
        .withCtxVar(3, ErgoValue.of(order.terms.bid))
        .withCtxVar(4, ErgoValue.of(order.terms.executionFee))
    }
    val ergIndex = ordered.indexWhere(_.terms.sellsErg)
    val litIndex = ordered.indexWhere(!_.terms.sellsErg)
    val poolInput = poolPlan.input
      .withCtxVar(25, ErgoValue.of(if (ergIndex < 0) -1 else ergIndex + 1))
      .withCtxVar(26, ErgoValue.of(if (litIndex < 0) -1 else litIndex + 1))
    val creditedPoolInput = if (continuation.nonEmpty) poolInput.withCtxVar(16, ErgoValue.of(ordered.size + 1))
      else poolInput
    val payouts = ordered.zipWithIndex.map { case (order, index) =>
      val terms = order.terms
      val crossed = if (terms.sellsErg) matched.y - cow.lp.y - cow.holding.y
        else matched.x - cow.lp.x - cow.holding.x
      val residualOutput = if (terms.sellsErg == residualSellsErg) poolPlan.outputAmount else 0L
      val bought = Math.addExact(crossed, residualOutput)
      require(bought >= terms.minimum, "Order minimum payout cannot be met")
      val isOpener = opening.nonEmpty && index == 0
      if (isOpener) {
        require(pool.quote(terms.amount, terms.sellsErg, lithos = true).forall(_.amountOut <= bought),
          "Opening order would receive less than the parent quote")
      }
      val ergRefund = order.input.value - terms.principalErg - terms.executionFee - (if (isOpener) terms.bid else 0L)
      if (terms.sellsErg) orderPayout(order, ergRefund, Seq(Token(pool.tokenY, bought)))
      else orderPayout(order, Math.addExact(ergRefund, bought), Seq.empty)
    }
    val minerBid = if (opening.nonEmpty) winningBid - pool.lpPriorityBid(winningBid) else 0L
    val executionFees = ordered.foldLeft(0L)((sum, order) => Math.addExact(sum, order.terms.executionFee))
    val feeOutput = if (protectedFill) LD2RollupFees.receipt(pool.rollupFee, pool.input.id,
      Math.addExact(Math.addExact(executionFees, minerBid), cow.holding.x), pool.tokenY, cow.holding.y)
    else Vector.empty
    val fee = if (protectedFill) 0L else math.max(Parameters.MinFee, executionFees)

    TxBuilder(ctx)
      .setInputs((creditedPoolInput +: orderInputs) ++ funding: _*)
      .setOutputs((poolPlan.successor +: payouts) ++ feeOutput: _*)
      .setDataInputs(data: _*)
      .buildTx(fee, change)
  }

  private def recipient(input: InputUTXO): Contract =
    Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(input.parseCollReg[Byte](5)))

  private def orderPayout(order: Order, erg: Long, tokens: Seq[Token]): UTXO =
    UTXO(recipient(order.input), erg, tokens, Seq(bytes(order.input.id.getBytes)))

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
}
