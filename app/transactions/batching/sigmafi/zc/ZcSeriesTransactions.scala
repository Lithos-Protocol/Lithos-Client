package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

/** What one resting order gets from its pool: units or their payout in `output`, and its part of the pool's change. */
final case class ZcSeriesFill(intent: ZcSeriesIntent, units: Long, nanoErg: Long, tokens: Long, output: UTXO)

/** A finished loan on its way back to its pool: a cash slot, or a repaid one with the settlement its bond left. */
final case class ZcFinishedLoan(slot: ZcSeriesSlot, input: InputUTXO, repaid: Option[(ZcSettlement, InputUTXO)]) {
  /** What the sweep pays its sender for it. */
  def fee: Long = slot.sweepFee + (if (repaid.isDefined) slot.pullFee else 0L)
}

/**
 * The transactions of series pools, at the input and output positions and context variables of the reference CLI. Each is a
 * [[ZcUserTransactions.ZcSpend]] whose inputs hold more nanoERG than its outputs by what it pays its sender, so a batcher
 * signs it alone and this wallet can fund or keep the rest.
 *
 * {{{
 *   mint                    IN  request                     OUT units, pool
 *   lend to an order        IN  order, pool                 OUT slot, bond, principal, pool
 *   buy a bond from an ask  IN  ask, pool                   OUT payout, slot, pool
 *   pull a liquidated loan  IN  slot, settlement            OUT slot, [borrower]                 (3 bond units burned)
 *   buy or divide a lot     IN  slot                        OUT slot, [borrower]
 *   sweep                   IN  pool, slots, settlements    OUT pool                             (3 of each repaid bond burned)
 *   fill resting orders     IN  pool, orders                OUT one for each order, pool
 *   fill, closing           IN  pool, orders                OUT one for each order               (units and slot tokens burned)
 *   deposit                 IN  pool, wallet                OUT pool, units
 *   redeem                  IN  pool, wallet                OUT pool                             (the units return to it)
 *   renew, refresh          IN  pool                        OUT pool
 *   refill through a swap   IN  ERG pool, pool              OUT ERG pool, pool
 * }}}
 */
object ZcSeriesTransactions {

  import ZcSeriesMath._
  import ZcUserTransactions.{ZcSpend, bytes, byte, int, longs, raw, token}

  private final val MinBox: Long = ZcBoxes.MinBox
  private def erg(m: ZcMarket): Boolean = m.tokenId.isEmpty
  private def expression(e: ZcExpression, m: ZcMarket): ErgoValue[_] = raw(ZcContracts.expression(e, Some(m)).bytes)
  private def script(kind: ZcKind, m: ZcMarket): Contract = ZcContracts.script(kind, Some(m)).contract
  private val empty: ErgoValue[_] = raw(Array.emptyByteArray)

  /** What `s` leaves its sender: its inputs' nanoERG over its outputs'. */
  def reward(s: ZcSpend): Long = Math.subtractExact(s.inputs.map(_.value).foldLeft(0L)(Math.addExact),
    s.outputs.map(_.value).foldLeft(0L)(Math.addExact))

  /** `in` with each of `vars` set. */
  private def withVars(in: InputUTXO, vars: (Int, ErgoValue[_])*): InputUTXO =
    vars.foldLeft(in) { case (b, (id, v)) => b.withCtxVar(id.toByte, v) }

  private def poolInput(p: ZcSeriesPool, in: InputUTXO, operation: ZcExpression, vars: (Int, ErgoValue[_])*): InputUTXO =
    withVars(in, (0 -> expression(operation, p.market)) +: vars: _*)

  /** The pool holding `nano` nanoERG, `cash` of its currency and `units` out of circulation, counting `state`. */
  private def nextPool(p: ZcSeriesPool, in: InputUTXO, nano: Long, cash: Long, units: Long, state: Seq[Long]): UTXO =
    UTXO(p.script.contract, nano, Seq(token(p.unitId, units), token(p.slotToken, Long.MaxValue - state.head)) ++
      p.market.tokenId.filter(_ => cash > 0L).map(token(_, cash)), longs(state) +: in.registers.slice(1, 3))

  // ─── genesis ───────────────────────────────────────────────────────────────

  /** Mints `r`'s series: its units to `creator` at OUTPUTS(0), and the pool at OUTPUTS(1). */
  def mint(r: ZcSeriesRequest, in: InputUTXO, creator: Contract): ZcSpend = {
    val units = (r.seed * unitsPerRaw(r.market)).toLong
    val issue = UTXO(creator, MinBox, Seq(token(r.boxId, units)), r.metadata.map(raw))
    val trusts = r.rules.policy + ZcContracts.script(ZcKind.SeriesSlot, Some(r.market)).treeHash +
      ZcContracts.script(ZcKind.SeriesIntent, Some(r.market)).treeHash + r.rules.pricing + r.rules.settlement
    val pool = UTXO(script(ZcKind.SeriesPool, r.market), if (erg(r.market)) (r.seed + MinBox).toLong else r.ergReserve,
      token(r.boxId, ZcSeries.Issued - units) +: r.box.assets.map(a => token(a.tokenId, a.amount)),
      Seq(longs(Seq.fill(5)(0L)), longs(r.terms.values), bytes(trusts)))
    ZcSpend(Seq(in), Seq(issue, pool), minted = Some(r.boxId))
  }

  // ─── refills ───────────────────────────────────────────────────────────────

  /** Sells `r`'s series its ERG and the SigUSD it pays to the ERG pool `venue`, whose box must price as `r` was planned. */
  def refill(r: ZcRefill, in: InputUTXO, venue: InputUTXO, oracleIn: InputUTXO): ZcSpend = {
    val p = r.pool
    val swap = r.swap.pool.withBox(venue.id.toString).swap(r.swap.amountIn, r.swap.xIn).filter(_.amountOut == r.swap.amountOut)
      .getOrElse(throw new IllegalStateException(s"pool ${r.swap.pool.nft} no longer pays as priced"))
    ZcSpend(Seq(swap.pool.input(venue), poolInput(p, in, ZcExpression.SeriesRefillErg, 4 -> int(1))),
      Seq(swap.pool.successor(venue, swap.after),
        nextPool(p, in, Math.addExact(p.box.value, r.added), Math.subtractExact(p.cash, r.paid), p.held, p.state)),
      dataInputs = Seq(oracleIn))
  }

  // ─── lending ───────────────────────────────────────────────────────────────

  /**
   * The slot of a loan of `bond` bought at `price` from `start`, whose claim starts to grow there, and the pool that owns it.
   * `metadata` is the bond unit's when the purchase mints it.
   */
  private def bought(p: ZcSeriesPool, in: InputUTXO, asset: String, borrowerHash: String, bond: ZcBondTerms, price: Long,
                     seller: Long, primary: Boolean, rate: Long, start: Int, metadata: Seq[ErgoValue[_]]): (UTXO, UTXO) = {
    val t = p.terms
    val face = bond.repayment
    val slope = slopeOf(p, face, price, start)
    val counted = math.min(bond.feeReserve, t.reserve)
    val slot = UTXO(script(ZcKind.SeriesSlot, p.market), slotFunding(t), Seq(token(asset, 1L), token(p.slotToken, 1L)),
      metadata ++ Seq(bytes(p.unitId + borrowerHash + p.rules.settlement),
        longs((Seq(face, price) ++ t.values.slice(14, 21) ++
          Seq(0L, slope, counted, owed(p, face, counted, rate).toLong, fixedCharge(p, rate).toLong)) ++ t.extra), byte(0)), Some(start))
    val cost = purchaseErg(p, primary, seller).toLong + (if (erg(p.market)) price else 0L)
    (slot, nextPool(p, in, p.box.value - cost, if (erg(p.market)) 0L else p.cash - price, p.held,
      Seq(p.loans + 1L, p.face + face, p.principal + price, p.slope + slope, p.reserves + counted)))
  }

  /**
   * What a purchase runs beside its operation: the pool's collateral policy and its pricing rule. Up to four variables are
   * signed in the order they are set, and a transaction's JSON lists them by hash, 8 between 0 and 1, so they are set that way.
   */
  private def purchaseInput(p: ZcSeriesPool, in: InputUTXO, operation: ZcExpression, vars: (Int, ErgoValue[_])*): InputUTXO =
    poolInput(p, in, operation, Seq(8 -> expression(ZcExpression.SeriesCurvePricing, p.market),
      1 -> expression(ZcExpression.CollateralPolicy, p.market)) ++ vars: _*)

  /** Fills `order`, whose principal is already what this fill pays, with the pool's cash. */
  def lendToOrder(p: ZcSeriesPool, in: InputUTXO, order: ZcOrder, orderIn: InputUTXO, borrower: Contract, start: Int,
                  oracle: ZcOracle, oracleIn: InputUTXO): ZcSpend = {
    val reserve = p.terms.reserve
    val fill = ZcUserTransactions.fillOrder(order, orderIn, borrower, p.script.contract, start.toLong, p.terms.maturity, reserve,
      Some(oracleIn))
    val bond = ZcBondTerms.prospect(order, start.toLong, p.terms.maturity, order.principal, reserve)
    val (slot, next) = bought(p, in, order.boxId, order.borrowerHash, bond, order.principal, order.principalErg, primary = true,
      oracle.price, start, fill.outputs.head.registers)
    fill.copy(inputs = fill.inputs :+ purchaseInput(p, in, ZcExpression.SeriesFillPrimary, 4 -> int(3)),
      outputs = (slot +: fill.outputs.tail) :+ next, dataInputs = Seq(oracleIn))
  }

  /**
   * Buys live bond `bond`'s one unit from `ask` at `price` with the pool's cash. `origin` is the serialized order that minted
   * it, and `borrower` is disclosed for whoever settles the loan.
   */
  def lendToAsk(p: ZcSeriesPool, in: InputUTXO, ask: ZcAsk, askIn: InputUTXO, seller: Contract, bond: ZcBond, bondIn: InputUTXO,
                price: Long, origin: Array[Byte], borrower: Contract, start: Int, oracle: ZcOracle, oracleIn: InputUTXO): ZcSpend = {
    val sale = ZcUserTransactions.buyAsk(ask, askIn, seller, 1L, price, Some(bondIn), Some(oracleIn))
    val (slot, next) = bought(p, in, bond.asset, bond.borrowerHash, ZcBondTerms.of(bond), price, MinBox, primary = false,
      oracle.price, start, Seq.fill(3)(empty))
    val spend = purchaseInput(p, in, ZcExpression.SeriesBuySecondary, 2 -> int(0), 3 -> int(0), 4 -> raw(origin), 5 -> int(1),
      6 -> int(2), 7 -> int(0))
    sale.copy(inputs = sale.inputs :+ spend, outputs = sale.outputs ++ Seq(slot, next), named = Seq(seller, borrower))
  }

  // ─── deposits and redemptions ──────────────────────────────────────────────

  /** Lends `amount` for `units` at quote height `quote`: the pool at OUTPUTS(0), and the units to `to` at OUTPUTS(1). */
  def deposit(p: ZcSeriesPool, in: InputUTXO, amount: Long, units: Long, quote: Long, to: Contract): ZcSpend = {
    val nano = if (erg(p.market)) amount else ergFor(p, units).toLong
    ZcSpend(Seq(poolInput(p, in, ZcExpression.SeriesDepositRedeem, 4 -> int(0), 5 -> int(quote.toInt))),
      Seq(nextPool(p, in, Math.addExact(p.box.value, nano), if (erg(p.market)) 0L else Math.addExact(p.cash, amount), p.held - units, p.state),
        UTXO(to, MinBox, Seq(token(p.unitId, units)))))
  }

  /** Returns `units` to the pool for their part of what it holds now, which reaches the sender as change. */
  def redeem(p: ZcSeriesPool, in: InputUTXO, units: Long): ZcSpend = {
    val (nano, tokens) = payout(p, units)
    ZcSpend(Seq(poolInput(p, in, ZcExpression.SeriesDepositRedeem, 4 -> int(0))),
      Seq(nextPool(p, in, p.box.value - nano, if (erg(p.market)) 0L else p.cash - tokens, p.held + units, p.state)))
  }

  /** Every unit and slot token, which ending a series burns. */
  private def ended(p: ZcSeriesPool): Seq[Token] = Seq(token(p.unitId, ZcSeries.Issued), token(p.slotToken, Long.MaxValue))

  /** Ends the series: burns every unit, all of which the sender adds, and sends everything the pool holds to `to`. */
  def close(p: ZcSeriesPool, in: InputUTXO, to: Contract): ZcSpend =
    ZcSpend(Seq(poolInput(p, in, ZcExpression.SeriesDepositRedeem)), Seq.empty, burn = ended(p), sweep = Some(to))

  /**
   * What `i` gets from `p` in a transaction signed at `height` whose script may run up to height `last`, or why it cannot be
   * filled then. A deposit is priced at quote height `quote`.
   */
  def fillOf(ctx: BlockchainContext, p: ZcSeriesPool, i: ZcSeriesIntent, owner: Contract, height: Long, last: Long,
             quote: Long): Either[String, ZcSeriesFill] = fillRefusal(p, i, height, last).toLeft(()).flatMap { _ =>
    val tag = Seq(bytes(i.boxId))
    val fill = if (i.deposit) for {
      units <- unitsFor(p, i.amount, quote).filter(_ >= 1L).toRight("the deposit is too small to buy a unit")
      _ <- if (units < i.minimum) Left(s"it would get $units units, under its minimum ${i.minimum}") else Right(())
      nano = ergFor(p, units)
      back = if (erg(p.market)) BigInt(MinBox) else BigInt(i.box.value) - i.fee - nano
      _ <- if (back < MinBox) Left("it does not carry enough ERG for its part of the pool's") else Right(())
    } yield ZcSeriesFill(i, units, if (erg(p.market)) i.amount else nano.toLong, if (erg(p.market)) 0L else i.amount,
      UTXO(owner, back.toLong, Seq(token(p.unitId, units)), tag))
    else {
      val (nano, tokens) = payout(p, i.amount)
      val paid = if (erg(p.market)) nano else tokens
      if (paid < i.minimum) Left(s"it would get $paid, under its minimum ${i.minimum}")
      else Right(ZcSeriesFill(i, i.amount, nano, tokens, UTXO(owner, Math.addExact(i.box.value - i.fee, nano),
        p.market.tokenId.filter(_ => tokens > 0L).map(token(_, tokens)).toSeq, tag)))
    }
    fill.flatMap(f => ZcSizing.refusal(ctx, f.output).map(r => s"what it gets would be $r").toLeft(f))
  }

  /** Why no batcher can fill `i` from `p` at these heights, whatever its amount, or None. */
  def fillRefusal(p: ZcSeriesPool, i: ZcSeriesIntent, height: Long, last: Long): Option[String] =
    if (i.unitId != p.unitId || i.market != p.market) Some("it is for another series")
    else if (last >= i.expiry) Some(s"it expired at height ${i.expiry}")
    else if (i.deposit && last >= p.terms.cutoff) Some(s"deposits stopped at height ${p.terms.cutoff}")
    else if (i.deposit && i.amount < p.terms.minDeposit) Some("it is under the series' smallest deposit")
    else if (!i.deposit && height < p.terms.maturity) Some(s"redemptions open at height ${p.terms.maturity}")
    else if (!i.deposit && !i.early && !p.empty) Some("it waits until every loan is swept")
    else if (!i.deposit && i.amount > p.supply) Some("it holds more units than are in circulation")
    else None

  /**
   * Fills up to [[BatchLimit]] resting orders of one kind, every one at the same price. Redemptions of every unit left end the
   * series, and the last of them also gets what rounding left and the pool's own box.
   */
  def fillOrders(p: ZcSeriesPool, in: InputUTXO, fills: Seq[(ZcSeriesFill, InputUTXO)], quote: Long): ZcSpend = {
    require(fills.nonEmpty && fills.size <= BatchLimit, s"a pool fills 1 to $BatchLimit orders at once")
    val parts = fills.map(_._1)
    val deposits = parts.head.intent.deposit
    require(parts.forall(_.intent.deposit == deposits), "deposits and redemptions cannot share a transaction")
    val n = parts.size
    val units = parts.map(_.units).foldLeft(0L)(Math.addExact)
    val (nano, tokens) = (parts.map(_.nanoErg).foldLeft(0L)(Math.addExact), parts.map(_.tokens).foldLeft(0L)(Math.addExact))
    val cash = if (erg(p.market)) 0L else p.cash
    val orders = fills.map(_._2)
    def pool(vars: (Int, ErgoValue[_])*) = poolInput(p, in, ZcExpression.SeriesDepositRedeem, vars: _*)
    if (deposits) {
      require(p.supply <= ZcSeries.MaxUnits - units, "the series is full")
      ZcSpend(pool(4 -> int(n), 5 -> int(quote.toInt)) +: orders, parts.map(_.output) :+
        nextPool(p, in, Math.addExact(p.box.value, nano), Math.addExact(cash, tokens), p.held - units, p.state))
    } else if (units == p.supply && p.empty) {
      val last = parts.last.output.addValue(p.box.value - nano)
      val dust = cash - tokens
      val closing = if (dust <= 0L) last else last.setTokens(token(p.market.tokenId.get, parts.last.tokens + dust))
      ZcSpend(pool() +: orders, parts.init.map(_.output) :+ closing, burn = ended(p))
    } else {
      require(units < p.supply, "someone must stay to own the loans not swept yet")
      ZcSpend(pool(4 -> int(n)) +: orders, parts.map(_.output) :+
        nextPool(p, in, p.box.value - nano, cash - tokens, p.held + units, p.state))
    }
  }

  // ─── settling loans ────────────────────────────────────────────────────────

  /** The slot moved on to `state` with `tokens` after its own, its auction starting at `start`. */
  private def movedSlot(s: ZcSeriesSlot, value: Long, tokens: Seq[NodeAsset], state: Byte, start: Long): UTXO =
    UTXO(s.script.contract, value, (s.marker +: tokens).map(a => token(a.tokenId, a.amount)), Seq.fill(3)(empty) ++
      Seq(bytes(s.unitId + s.borrowerHash + s.settlement), longs(s.terms.updated(9, start)), byte(state)))

  /** The currency a default left over what it owed, back to `borrower`, tagged with the slot it came from. */
  private def surplusOutput(ctx: BlockchainContext, s: ZcSeriesSlot, surplus: Long, borrower: Option[Contract]): UTXO = {
    val to = borrower.getOrElse(throw new IllegalArgumentException(
      s"position ${s.boxId} owes its borrower a surplus, and does not disclose their script"))
    ZcSizing.sized(ctx, UTXO(to, MinBox, s.market.tokenId.map(token(_, surplus)).toSeq, Seq(bytes(s.boxId))),
      if (erg(s.market)) surplus else MinBox)
  }

  /** The slot's successor at output `at`, with any refund after it, and the settlement rule when it `runs`. */
  private def settlementVars(s: ZcSeriesSlot, runs: Boolean, returns: Boolean, at: Int = 0): Seq[(Int, ErgoValue[_])] = Seq(0 -> int(at)) ++
    (if (runs) Seq(8 -> expression(ZcExpression.SeriesAuctionSettlement, s.market)) else Seq.empty) ++
    (if (returns) Seq(2 -> int(at + 1)) else Seq.empty)

  /**
   * Brings liquidated bond `v`'s payout into the slot holding its unit, at `height`. Collateral that is not all the pool's
   * currency goes to auction at once. A payout in the currency is divided here between the pool and `borrower`; under a rule
   * this client does not know it goes to auction instead once it has waited long enough.
   */
  def pull(ctx: BlockchainContext, s: ZcSeriesSlot, in: InputUTXO, v: ZcSettlement, vaultIn: InputUTXO,
           borrower: Option[Contract], height: Int): ZcSpend = {
    require(v.liquidated && s.asset.contains(v.asset), "the settlement is not this loan's liquidation")
    val cash = isCash(s.market, v.box.value, v.proceeds)
    val divides = cash && knownSettlement(s)
    require(!cash || divides || height - v.box.creationHeight > LastResortBlocks,
      "the series settles by a rule this client does not know, and the payout has not waited long enough to go without it")
    val total = if (erg(s.market)) v.box.value else v.proceeds.map(_.amount).foldLeft(0L)(Math.addExact)
    val (kept, surplus) = if (divides) split(s, total) else (total, 0L)
    val refund = if (surplus > 0L) Seq(surplusOutput(ctx, s, surplus, borrower)) else Seq.empty
    // In a SigUSD series the box of a refund comes out of the ERG the settlement brought
    val nano = if (divides && erg(s.market)) kept else v.box.value - (if (surplus > 0L) MinBox else 0L)
    val tokens = if (divides) s.market.tokenId.filter(_ => kept > 0L).map(NodeAsset(_, kept)).toSeq else v.proceeds
    val next = movedSlot(s, Math.addExact(s.box.value - s.pullFee, nano), tokens, if (divides) 2 else 1, if (divides) 0L else height.toLong)
    ZcSpend(Seq(withVars(in, settlementVars(s, divides, refund.nonEmpty): _*), vaultIn), next +: refund,
      burn = Seq(token(v.asset, 3L)), named = borrower.toSeq)
  }

  /**
   * Buys the lot `s` is auctioning, leaving `kept` with the pool and `surplus` with `borrower`, or divides a lot that is all
   * currency already, for which nobody pays. What the lot holds beside the currency is the sender's. The outputs go from `at` on.
   */
  def settleLot(ctx: BlockchainContext, s: ZcSeriesSlot, in: InputUTXO, kept: Long, surplus: Long, borrower: Option[Contract],
                at: Int = 0): ZcSpend = {
    val refund = if (surplus > 0L) Seq(surplusOutput(ctx, s, surplus, borrower)) else Seq.empty
    val next = movedSlot(s, if (erg(s.market)) Math.addExact(base(s), kept) else MinBox + s.sweepFee,
      s.market.tokenId.filter(_ => kept > 0L).map(NodeAsset(_, kept)).toSeq, 2, s.start)
    ZcSpend(Seq(withVars(in, settlementVars(s, knownSettlement(s), refund.nonEmpty, at): _*)),
      ZcSizing.sized(ctx, next, next.value) +: refund, named = borrower.toSeq)
  }

  /** Returns up to [[BatchLimit]] finished loans to the pool, which counts them no more. */
  def sweep(p: ZcSeriesPool, in: InputUTXO, loans: Seq[ZcFinishedLoan]): ZcSpend = {
    require(loans.nonEmpty && loans.size <= BatchLimit, s"a sweep takes 1 to $BatchLimit loans")
    val slots = loans.map(_.slot)
    def less(i: Int, f: ZcSeriesSlot => Long): Long = p.state(i) - slots.map(f).sum
    val nano = loans.map(l => l.slot.box.value - l.fee + l.repaid.fold(0L)(_._1.box.value)).foldLeft(p.box.value)(Math.addExact)
    val cash = if (erg(p.market)) 0L else loans.map(l => l.repaid.fold(held(l.slot).toLong)(_._1.proceeds.head.amount))
      .foldLeft(p.cash)(Math.addExact)
    ZcSpend((poolInput(p, in, ZcExpression.SeriesSweepSlots, 4 -> int(0)) +: loans.map(l => withVars(l.input, 1 -> int(0)))) ++
      loans.flatMap(_.repaid.map(_._2)),
      Seq(nextPool(p, in, nano, cash, p.held, Seq(p.loans - slots.size, less(1, _.face), less(2, _.price), less(3, _.slope), less(4, _.reserve)))),
      burn = loans.flatMap(_.repaid).map { case (v, _) => token(v.asset, 3L) })
  }

  // ─── cycles and refreshes ──────────────────────────────────────────────────

  /**
   * Takes a renewing pool one step on at `height`, for what it can spare of its sweep fee: opens the withdrawal window, ending
   * `ahead` blocks later than its least, or starts the next cycle.
   */
  def renew(p: ZcSeriesPool, in: InputUTXO, height: Long, ahead: Long): ZcSpend = {
    val terms = if (p.terms.windowEnd == 0L) opened(p.terms, height + p.terms.window + ahead) else nextCycle(p.terms, height)
    ZcSpend(Seq(poolInput(p, in, ZcExpression.SeriesRenew, 4 -> int(0))),
      Seq(UTXO(p.script.contract, p.box.value - renewalFee(p), in.tokens, in.registers.take(3).updated(1, longs(terms.values)))))
  }

  /** An old pool made again unchanged, for its bounty. */
  def refreshPool(ctx: BlockchainContext, p: ZcSeriesPool, in: InputUTXO, height: Int): ZcSpend = {
    val same = UTXO(p.script.contract, MinBox, in.tokens, in.registers.take(3), Some(height))
    ZcSpend(Seq(poolInput(p, in, ZcExpression.SeriesRefresh, 4 -> int(0))),
      Seq(ZcSizing.sized(ctx, same, ZcBatchTransactions.refreshedValue(p.box.value, ZcSizing.least(ctx, same)))))
  }

  /** An old slot made again unchanged, disclosing its borrower. An ERG auction pays no bounty: its lot is priced by its ERG. */
  def refreshSlot(ctx: BlockchainContext, s: ZcSeriesSlot, in: InputUTXO, borrower: Contract, height: Int): ZcSpend = {
    val same = UTXO(s.script.contract, MinBox, in.tokens, in.registers.take(6), Some(height))
    val floor = math.max(MinBox + s.sweepFee + (if (s.holding) s.pullFee else 0L), ZcSizing.least(ctx, same))
    val value = if (erg(s.market) && s.auctioning) s.box.value else ZcBatchTransactions.refreshedValue(s.box.value, floor)
    ZcSpend(Seq(withVars(in, 9 -> int(0))), Seq(same.setValue(value)), named = Seq(borrower))
  }

  /** Returns an expired protected deposit to `owner` for its refund fee. Its refund sits at the order's own input index. */
  def refundProtected(o: ZcSeriesProtected, in: InputUTXO, owner: Contract): ZcSpend =
    ZcSpend(Seq(withVars(in, 0 -> byte(2))), Seq(UTXO(owner, o.box.value - o.refundFee, in.tokens, Seq(bytes(o.boxId)))))

  /** A resting order for `p`, naming `ownerHash`: `amount` to lend or units to redeem, and `nano` nanoERG beside its fee. */
  def restingOrder(p: ZcSeriesPool, action: Long, amount: Long, nano: Long, minimum: Long, fee: Long, expiry: Long,
                   ownerHash: String): UTXO = {
    val tokens = if (action != 0L) Seq(token(p.unitId, amount)) else p.market.tokenId.map(token(_, amount)).toSeq
    UTXO(script(ZcKind.SeriesIntent, p.market), Math.addExact(Math.addExact(nano, fee), MinBox), tokens,
      Seq(bytes(ownerHash), bytes(p.unitId), longs(Seq(action, minimum, fee, expiry))))
  }
}
