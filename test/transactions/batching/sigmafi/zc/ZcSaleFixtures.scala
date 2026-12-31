package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import node.model.NodeBox
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import transactions.batching.Batcher
import transactions.batching.arb.ArbSwap
import transactions.batching.sigmafi.SigmaFiBoxes
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.util.Try

/**
 * Defaulted collateral on sale at height `h` in each of the three places that sell it in parts, as boxes the pinned contracts
 * accept, and the purchases and claims of it this wallet signs.
 */
final class ZcSaleWorld(val ctx: BlockchainContext, wallet: NodeWallet, val h: Int, owner: Option[Contract] = None) {

  import ZcFixtures._
  import ZcSaleFixtures._

  val MinBox: Long = ZcBoxes.MinBox
  /** Whose loans these are: `owner`'s, or another of the wallet's keys. */
  val borrower: Contract = owner.getOrElse(Contract.fromErgoContract(wallet.addresses(1).toErgoContract))
  val borrowerHash: String = Hex.toHexString(borrower.hashedPropBytes)

  private var made = 700000
  def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def toks(ts: Seq[(String, Long)]): Seq[Token] = ts.map { case (id, n) => tok(id, n) }
  def seeded(u: UTXO, at: Int = h - 5): InputUTXO = {
    made += 1
    u.setCreationHeight(at).toInput(ctx, ErgoId.create(f"$made%064x"), 0)
  }
  def nodeOf(in: InputUTXO): NodeBox = ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  def read[A <: ZcRecord](b: NodeBox): A =
    ZcBoxes.read(b).getOrElse(throw new IllegalArgumentException(s"not a ZC box: ${b.boxId}")).asInstanceOf[A]
  def input(r: ZcRecord): InputUTXO = SigmaFiBoxes.input(r.box, ctx).get
  def out(tx: SignedTransaction, i: Int): NodeBox =
    ZcBatchTransactions.nodeBoxOf(tx.getOutputsToSpend.get(i), tx.getId.replace("\"", ""), i)

  /** A loan of `repayment` whose vault began to sell `lot` and `erg` nanoERG `since` blocks ago, `left` billionths of it unsold. */
  def loan(m: ZcMarket, repayment: Long, erg: Long, lot: Seq[(String, Long)], since: Long, start: Long = 30000L,
           left: Long = ZcSalePricing.Whole, own: Option[Long] = None, asset: String = "a5" * 32): ZcLoanSale = {
    val held = own.getOrElse(m.tokenId.fold(erg)(id => lot.toMap.getOrElse(id, 0L)))
    val v = read[ZcSettlement](nodeOf(seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, erg, tok(asset, 2L) +: toks(lot),
      Seq(bytes("b0" * 32), byte(1)) ++ saleRegisters(m, repayment, start, h - since, left, held, borrowerHash)))))
    ZcLoanSale(v, v.sale.get)
  }

  /** What a loan's sale left a share vault, whose auction opened `since` blocks ago. `state` 4 sells only what is under `thin` units. */
  def shares(m: ZcMarket, repayment: Long, erg: Long, lot: Seq[(String, Long)], since: Long, left: Long = ZcSalePricing.Whole,
             held: Option[Long] = None, state: Int = 1, thin: Long = Long.MaxValue, terms: Seq[Long] = Seq(11000L, 8000L, 60L, 180L)): ZcVaultAuction = {
    val own = held.getOrElse(m.tokenId.fold(erg)(id => lot.toMap.getOrElse(id, 0L)))
    val v = read[ZcShareVault](nodeOf(seeded(UTXO(ZcContracts.script(ZcKind.DutchAuctionVault, None).contract, erg,
      tok("55" * 32, 1001L) +: toks(lot), Seq(bytes("66" * 32), longs(1000L, 1000L, 5000000L), byte(state.toByte),
        longs((repayment +: terms) ++ Seq(thin, h - since, left, own): _*), bytes(m.tokenId.getOrElse("")))))))
    ZcPartSale.of(v).get.asInstanceOf[ZcVaultAuction]
  }

  /** What a loan's sale left a series, whose auction opened `since` blocks ago. `erg` is beside the slot's own funding. */
  def slot(m: ZcMarket, face: Long, erg: Long, lot: Seq[(String, Long)], since: Long, left: Long = ZcSalePricing.Whole,
           held: Option[Long] = None, terms: Seq[Long] = Seq(11000L, 8000L, 60L, 90L, 90L), rule: Option[String] = None): ZcSlotAuction = {
    val own = held.getOrElse(m.tokenId.fold(erg)(id => lot.toMap.getOrElse(id, 0L)))
    val s = read[ZcSeriesSlot](nodeOf(seeded(UTXO(ZcContracts.script(ZcKind.SeriesSlot, Some(m)).contract, 2 * MinBox + SweepFee + erg,
      tok("ad" * 32, 1L) +: toks(lot), Seq(counted(left), counted(own), bytes(""),
        bytes("be" * 32 + borrowerHash + rule.getOrElse(ZcSeries.standardRules(m).settlement)),
        longs(Seq(face, face * 9 / 10, 2000000L, SweepFee) ++ terms ++ Seq(h - since, 0L, 50000000L, face * 11 / 10, 0L): _*), byte(1))))))
    ZcPartSale.of(s).get.asInstanceOf[ZcSlotAuction]
  }

  /** `s` signed by this wallet at the context's height, `tokens` and enough ERG beside its inputs. */
  def sign(s: ZcUserTransactions.ZcSpend, tokens: Token*): Try[SignedTransaction] = Try {
    val plan = ZcUserTransactions.plan(ctx, wallet, s)
    val funding = if (ZcUserTransactions.selfFunded(plan)) Nil else Seq(seeded(UTXO(wallet.contract, 1000000L * Erg, tokens)))
    Batcher.withNodeMinimums(ctx, wallet.sign(plan.build(funding)))
  }

  /** `p` as this wallet buys it, `change` making something else of what it signs. */
  def buy(p: ZcPart, change: ZcUserTransactions.ZcSpend => ZcUserTransactions.ZcSpend = identity): Try[SignedTransaction] =
    sign(change(ZcPartTransactions.spend(ctx, p, input(p.sale.record), Some(borrower), h)),
      p.market.tokenId.filter(_ => p.pay > 0L).map(tok(_, p.pay)).toSeq: _*)

  /** What the box `p` bought from is after `tx`. */
  def next(p: ZcPart, tx: SignedTransaction): ZcRecord = read[ZcRecord](out(tx, 0))
}

object ZcSaleFixtures {

  import ZcFixtures._

  final val SweepFee = 2000000L

  /** R6 to R8 of a bond vault that sells a loan's collateral. */
  def saleRegisters(m: ZcMarket, repayment: Long, start: Long, began: Long, left: Long, own: Long, borrowerHash: String): Seq[ErgoValue[_]] =
    Seq(bytes(expr(ZcExpression.VaultSale)), longs(repayment, start, began, left, own), bytes(borrowerHash + m.tokenId.getOrElse("")))

  /** A slot's count, as the 8 bytes its R4 and R5 hold. */
  def counted(n: Long): ErgoValue[_] = bytes(f"$n%016x")

  /** The transactions of one purchase on `stake`, which gets its own nanoERG back, with the pools they moved and the profit they pay out. */
  final case class Staked(legs: Vector[SignedTransaction], moved: Vector[(ArbSwap, InputUTXO, String)], carry: InputUTXO, profit: InputUTXO)

  /** The round `first` signs on `stake`, and the one `next` plans from what it left and the swap that moved its pool. */
  def rounds(ctx: BlockchainContext, wallet: NodeWallet, first: ZcArbPlan, stake: InputUTXO, h: Int, profitTo: Contract, boxes: String => InputUTXO)(
             next: (ZcCollateralArb.Round, ArbSwap) => ZcArbPlan): (ZcCollateralArb.Round, ZcCollateralArb.Round) = {
    val one = ZcCollateralArb.sign(ctx, wallet, first, boxes, stake, h, profitTo, ZcBoxes.MinBox).get
    val (swap, box, _) = one.moved.last
    val moved = swap.copy(after = swap.after.withBox(box.id.toString))
    one -> ZcCollateralArb.sign(ctx, wallet, next(one, moved), nft => if (nft == swap.pool.nft) box else boxes(nft), one.carry, h, profitTo, ZcBoxes.MinBox).get
  }

  def staked(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan, boxes: String => InputUTXO, stake: InputUTXO, h: Int,
             profitTo: Contract, minProfit: Long = ZcBoxes.MinBox): Staked = {
    val round = ZcCollateralArb.sign(ctx, wallet, plan, boxes, stake, h, profitTo, minProfit).get
    val end = round.closed(stake.value).get
    Staked(round.legs.init :+ end.last, round.moved, end.stake, end.profit)
  }
}
