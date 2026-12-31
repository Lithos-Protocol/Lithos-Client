package transactions.batching.sigmafi.zc

import node.model.NodeAsset
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import sigmafi.zc.{ZcContracts, ZcExpression}
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

/**
 * Purchases of collateral in parts. Each spends the one box that sells, and names the outputs its contract requires, the box's
 * successor first. What a purchase takes is whatever its inputs hold over those outputs.
 *
 * {{{
 *   part of a loan's sale        IN  bond vault    OUT vault, still selling
 *   the end of a loan's sale     IN  bond vault    OUT vault to collect, [borrower]
 *   part of a vault's auction    IN  share vault   OUT share vault
 *   part of a series' lot        IN  slot          OUT slot
 * }}}
 */
object ZcPartTransactions {

  import ZcUserTransactions.{byte, bytes, int, long, longs, raw, token}

  private final val MinBox: Long = ZcBoxes.MinBox

  private def tokens(ts: Seq[NodeAsset]): Seq[Token] = ts.map(t => token(t.tokenId, t.amount))

  private def withVars(in: InputUTXO, vars: Seq[(Int, ErgoValue[_])]): InputUTXO =
    ZcUserTransactions.wired(vars.foldLeft(in) { case (b, (id, v)) => b.withCtxVar(id.toByte, v) })

  /**
   * The box `p` buys from as a purchase at `height` spends it, and the outputs it requires, from output `at` on. `borrower` is
   * paid when the purchase ends a loan's sale and leaves something over.
   */
  def purchase(ctx: BlockchainContext, p: ZcPart, in: InputUTXO, borrower: Option[Contract], at: Int, height: Int): (InputUTXO, Seq[UTXO]) = {
    require(in.id.toString == p.sale.record.boxId, s"box ${p.sale.record.boxId} reads back as ${in.id}")
    p.sale match {
      case s: ZcLoanSale => loan(ctx, s, p, in, borrower, at, height)
      case s: ZcVaultAuction => (withVars(in, Seq(0 -> int(at))), Seq(vault(ctx, s, p, in)))
      case s: ZcSlotAuction => (withVars(in, Seq(0 -> int(at)) ++ settlementRule(s.record)), Seq(slot(ctx, s, p)))
    }
  }

  /** The scripts the outputs of `p` name by hash. Whoever settles them next finds each disclosed. */
  def named(p: ZcPart, borrower: Option[Contract]): Seq[Contract] = p.sale match {
    case _: ZcLoanSale if p.ends => Seq.empty
    case _: ZcVaultAuction => Seq.empty
    case _ => borrower.toSeq
  }

  /** A purchase this wallet makes: what it takes reaches the wallet as change. */
  def spend(ctx: BlockchainContext, p: ZcPart, in: InputUTXO, borrower: Option[Contract], height: Int): ZcUserTransactions.ZcSpend = {
    val (spent, outputs) = purchase(ctx, p, in, borrower, 0, height)
    ZcUserTransactions.ZcSpend(Seq(spent), outputs, named = named(p, borrower))
  }

  /** What `p` leaves the borrower: nanoERG and tokens. None while the sale goes on, and when only ERG under a box minimum is left. */
  def back(p: ZcPart): Option[(Long, Seq[NodeAsset])] = p.sale match {
    case s: ZcLoanSale if p.ends =>
      val over = p.raised - s.terms.debt
      val erg = if (s.market.tokenId.isEmpty) over else p.keptErg
      val left = p.kept ++ s.market.tokenId.filter(_ => over > 0L).map(NodeAsset(_, over))
      if (left.isEmpty && erg < MinBox) None else Some(erg -> left)
    case _ => None
  }

  /**
   * The nanoERG `p`'s outputs take, without a node to ask for its price of a byte: each at least its box minimum, and a share vault or a
   * slot, which can be past the smallest one, the minimum of the box it follows.
   */
  def outputErg(p: ZcPart): BigInt = {
    val erg = p.market.tokenId.isEmpty
    def least(n: BigInt): BigInt = n.max(BigInt(MinBox)).max(BigInt(ZcSizing.restLeast(p.sale.record.box)))
    p.sale match {
      case s: ZcLoanSale if p.ends =>
        val rest = back(p)
        val dust = if (rest.isDefined) 0L else if (erg) p.raised - s.terms.debt else p.keptErg
        BigInt(if (erg) math.max(s.terms.debt, MinBox) else MinBox) + dust + rest.fold(BigInt(0))(r => BigInt(math.max(r._1, MinBox)))
      case _: ZcLoanSale => if (erg) BigInt(p.raised) else BigInt(MinBox) + p.keptErg
      case s: ZcVaultAuction => least(if (erg) BigInt(p.raised) else BigInt(MinBox) + p.keptErg + s.kept._1)
      case s: ZcSlotAuction => if (erg) BigInt(s.record.box.value) + p.pay else BigInt(MinBox) + s.record.sweepFee + p.keptErg
    }
  }

  private def loan(ctx: BlockchainContext, s: ZcLoanSale, p: ZcPart, in: InputUTXO, borrower: Option[Contract], at: Int,
                   height: Int): (InputUTXO, Seq[UTXO]) = {
    val (t, m, script) = (s.terms, s.market, s.record.script.contract)
    val rest = back(p)
    val outputs =
      if (!p.ends) {
        // The tokens keep their order, the currency its place among them
        val kept = p.kept.map(a => a.tokenId -> a.amount).toMap ++ m.tokenId.map(_ -> p.raised)
        val there = s.record.proceeds.map(a => token(a.tokenId, kept(a.tokenId)))
        val cash = m.tokenId.filterNot(id => s.record.proceeds.exists(_.tokenId == id)).map(token(_, p.raised)).toSeq
        val next = UTXO(script, MinBox, in.tokens.head +: (there ++ cash), in.registers.take(5)
          .updated(3, longs(Seq(t.repayment, t.start, t.began, p.after, t.own))), Some(height))
        Seq(ZcSizing.sized(ctx, next, if (m.tokenId.isEmpty) p.raised else MinBox + p.keptErg))
      } else {
        val dust = if (rest.isDefined) 0L else if (m.tokenId.isEmpty) p.raised - t.debt else p.keptErg
        val next = UTXO(script, MinBox, in.tokens.head +: m.tokenId.map(token(_, t.debt)).toSeq, in.registers.take(2), Some(height))
        ZcSizing.sized(ctx, next, Math.addExact(if (m.tokenId.isEmpty) t.debt else MinBox, dust)) +: rest.toSeq.map { case (erg, ts) =>
          val to = borrower.getOrElse(throw new IllegalArgumentException(
            s"the sale of bond ${s.record.asset} owes its borrower the rest, and does not disclose their script"))
          ZcSizing.sized(ctx, UTXO(to, MinBox, tokens(ts), Seq(bytes(s.record.boxId)), Some(height)), erg)
        }
      }
    val vars = Seq(0 -> int(at)) ++ (if (outputs.size > 1) Seq(2 -> int(at + 1)) else Seq.empty) ++
      Seq(3 -> long(p.after), 8 -> raw(ZcPartSale.rule))
    (withVars(in, vars), outputs)
  }

  /** The share vault after `p`, keeping only its own registers. What an excess auction does not sell stays in it. */
  private def vault(ctx: BlockchainContext, s: ZcVaultAuction, p: ZcPart, in: InputUTXO): UTXO = {
    val (stayErg, stay) = s.kept
    val regs = in.registers.take(s.record.schemaRegisters).updated(2, byte((if (p.after == 0L) 2 else 1).toByte))
      .updated(3, longs(s.record.auction.updated(7, p.after)))
    // In the vault's own order, whichever of them were for sale
    val left = (p.kept ++ stay).map(t => t.tokenId -> t).toMap
    val ordered = s.record.box.assets.drop(1).flatMap(t => left.get(t.tokenId))
    val cash = s.market.tokenId.filter(_ => p.raised > 0L).map(token(_, p.raised)).toSeq
    ZcSizing.sized(ctx, UTXO(s.record.script.contract, MinBox, (in.tokens.head +: cash) ++ tokens(ordered), regs),
      if (s.market.tokenId.isEmpty) p.raised else MinBox + p.keptErg + stayErg)
  }

  /** The slot after `p`: still at auction, or all cash and ready for a sweep. */
  private def slot(ctx: BlockchainContext, s: ZcSlotAuction, p: ZcPart): UTXO = {
    val r = s.record
    val cash = r.market.tokenId.filter(_ => p.raised > 0L).map(NodeAsset(_, p.raised)).toSeq
    val next = ZcSeriesTransactions.movedSlot(r, MinBox, p.kept ++ cash, if (p.after == 0L) 2 else 1, r.start,
      if (p.after == 0L) None else Some(p.after -> r.heldAtStart))
    ZcSizing.sized(ctx, next, if (r.market.tokenId.isEmpty) Math.addExact(r.box.value, p.pay) else MinBox + r.sweepFee + p.keptErg)
  }

  /** The rule `s`'s lot is priced by, when this client knows it. Without it only the slot's own last resort is open. */
  private[zc] def settlementRule(s: ZcSeriesSlot): Seq[(Int, ErgoValue[_])] =
    if (ZcSeriesMath.knownSettlement(s)) Seq(8 -> raw(ZcContracts.expression(ZcExpression.SeriesAuctionSettlement, Some(s.market)).bytes))
    else Seq.empty

  /**
   * The bond vault `s` as an input of whoever burns the bond's units at `height`: a claim, a share vault's pull or a series'. One
   * on sale can be collected once its price is down to the debt, beside its rule, or by its last resort.
   */
  def collecting(s: ZcSettlement, in: InputUTXO, height: Long): InputUTXO = {
    require(in.id.toString == s.boxId, "the settlement does not match its id")
    require(s.collectable(height), s"the collateral of bond ${s.asset} is on sale, and can be collected from height ${s.collectableFrom.getOrElse(0L)}")
    if (s.sale.isEmpty || height >= s.lastResort) in else in.withCtxVar(8.toByte, raw(ZcPartSale.rule))
  }
}
