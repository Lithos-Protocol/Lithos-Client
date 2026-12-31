package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import node.model.{NodeAsset, NodeBox, NodeRegisters}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.impl.UnsignedTransactionImpl
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, InputBox, SignedTransaction, UnsignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.ergoplatform.validation.ValidationRules
import org.ergoplatform.wallet.interpreter.ErgoInterpreter
import org.ergoplatform.{ErgoLikeContext, ErgoLikeInterpreter}
import sigma.Colls
import sigma.data.TrivialProp
import sigmastate.interpreter.Interpreter.ReductionResult
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import transactions.batching.Batcher
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage, Supersede}
import transactions.candidate.{CandidateBundle, CapitalEntry, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.JavaConverters._
import scala.util.Try
import scala.util.control.NonFatal

/**
 * One signed, self-funded ZC batching transaction: never spends a wallet box, pays its reward less any miner fee
 * into `feeBox`, and names every protocol box it spends so the planner never spends a box twice. `feeBox` is None for work
 * that pays nothing itself and lets other work be paid, which only this miner's own block can carry. `apart` makes the work of
 * a pack once more for each of its boxes, one transaction a box, for a sender whose node refuses the pack.
 */
final case class ZcBatchTx(signed: SignedTransaction, kind: String, spentIds: Set[String], feeBox: Option[InputUTXO],
                           fees: Long, apart: Vector[(String, () => Try[ZcBatchTx])] = Vector.empty) {
  def txId: String = CandidateTx.txId(signed)
  def candidateTx: CandidateTx = CandidateTx.signed(signed, kind)
  def sizeBytes: Long = CandidateTx.signedSize(signed).toLong
  def cost: Long = signed.getCost.toLong

  /** For this miner's block: supersedes competing mempool spends and credits `feeBox` to the holding top-up. */
  def bundle(competitors: Set[String] = Set.empty, parents: Seq[String] = Seq.empty): CandidateBundle =
    CandidateBundle(Vector(candidateTx),
      parents.distinct.map(ChainFromPackage) ++ (if (competitors.isEmpty) Seq.empty else Seq(Supersede(competitors))),
      feeBox.toSeq.map(CapitalEntry(CapitalOrigin.ExecutorReward, _, txId)))
}

/**
 * One piece of a packed ZC transaction (liquidation, expiry refund or non-wrap refresh). `aged` marks a bond
 * refresh, whose successor is stamped 60 blocks back (EIP-39) and therefore packs only with other bond refreshes. `level` marks a
 * piece whose one output has to stand at its input's own place, as a series' slot asks when others of its script are spent beside it.
 * `loose` are outputs no contract looks for, which follow those of every piece.
 */
final case class ZcPiece(boxId: String, input: Int => InputUTXO, outputs: Seq[UTXO], reward: Long,
                         oracle: Option[InputUTXO] = None, disclose: Seq[Contract] = Seq.empty,
                         aged: Boolean = false, level: Boolean = false, loose: Seq[UTXO] = Seq.empty)

/** Result of matching an offer against an order: the signed fill and the offer's live continuation for chaining. */
final case class ZcOrderMatchBuilt(tx: ZcBatchTx, nextOffer: ZcOffer, nextOfferInput: InputUTXO)

/** Result of matching an offer against an ask: the signed fill, the offer's continuation and any ask continuation. */
final case class ZcAskMatchBuilt(tx: ZcBatchTx, nextOffer: ZcOffer, nextOfferInput: InputUTXO,
                                 nextAsk: Option[(ZcAsk, InputUTXO)])

/**
 * Self-funded transaction builders for SigmaFi ZC Standard batching: offer matches (against orders and asks,
 * chaining through continuations), packed liquidations/refunds/refreshes (up to 20 pieces per transaction),
 * share mints, pulls, wrap mints and wrap vault refreshes.
 *
 * Every builder balances protocol inputs to protocol outputs + `feeBox` + `minerFee` with zero change and zero
 * wallet boxes, signs with `preHeader.height(height)`, discloses any named script no output carries in context
 * variable 64 of `INPUTS(0)` (zcs1), and checks node output minimums.
 */
object ZcBatchTransactions {

  final val KindPack = "sigmafi-zc-pack"
  final val KindBondRefresh = "sigmafi-zc-refresh"
  final val KindMatchOrder = "sigmafi-zc-match-order"
  final val KindMatchAsk = "sigmafi-zc-match-ask"
  final val KindMintShares = "sigmafi-zc-mint-shares"
  final val KindPull = "sigmafi-zc-pull"
  final val KindMintWrap = "sigmafi-zc-mint-wrap"
  final val KindWrapRefresh = "sigmafi-zc-wrap-refresh"
  final val KindSeriesMint = "sigmafi-zc-series-mint"
  final val KindSeriesPull = "sigmafi-zc-series-pull"
  final val KindSeriesClear = "sigmafi-zc-series-clear"
  final val KindSeriesSweep = "sigmafi-zc-series-sweep"
  final val KindSeriesFill = "sigmafi-zc-series-fill"
  final val KindSeriesLend = "sigmafi-zc-series-lend"
  final val KindSeriesRenew = "sigmafi-zc-series-renew"
  final val KindSeriesRefresh = "sigmafi-zc-series-refresh"
  final val KindSeriesRefund = "sigmafi-zc-series-refund"
  final val KindSeriesRefill = "sigmafi-zc-series-refill"

  /** Most pieces packed into one transaction, matching zcs1 (`StandardBatch.PackLimit`). */
  final val PackLimit = 20

  private final val MinBox: Long = ZcBoxes.MinBox

  private def bytes(hex: String): ErgoValue[_] = ErgoValue.of(Colls.fromArray(Hex.decode(hex)), scalaByteType)
  private def raw(b: Array[Byte]): ErgoValue[_] = ErgoValue.of(Colls.fromArray(b), scalaByteType)
  private def longs(xs: Seq[Long]): ErgoValue[_] = ErgoValue.of(Colls.fromArray(xs.toArray), scalaLongType)
  private def int(i: Int): ErgoValue[_] = ErgoValue.of(i)
  private def byte(b: Byte): ErgoValue[_] = ErgoValue.of(b)
  private def long(l: Long): ErgoValue[_] = ErgoValue.of(l)
  private def utf8(texts: Seq[String]): Seq[ErgoValue[_]] = texts.map(t => raw(t.getBytes(UTF_8)))
  private def token(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def script(kind: ZcKind, market: Option[ZcMarket]): Contract = ZcContracts.script(kind, market).contract

  private def tokenPairs(ts: Seq[(String, Long)]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(ts.map { case (t, n) => Colls.fromArray(Hex.decode(t)) -> n }.toArray)(
      sigma.data.RType.pairRType(sigma.collRType(sigma.ByteType), sigma.LongType)),
      org.ergoplatform.appkit.ErgoType.pairType(org.ergoplatform.appkit.ErgoType.collType(scalaByteType), scalaLongType))

  /** The value left in a refreshed box: at most `RefreshBounty` less, never below `floor` or its current value. */
  def refreshedValue(value: Long, floor: Long): Long = {
    val kept = math.min(value, floor)
    math.max(value - ZcPricing.RefreshBounty, kept)
  }

  /** Whether a box made at `created` is old enough to refresh at signing height `height`. */
  def refreshable(created: Long, height: Long): Boolean = created < height - ZcPricing.RefreshAge

  /** An output the node would refuse, found before anything was signed. */
  final class UnpayableOutput(message: String) extends IllegalArgumentException(message)

  /** Refuses `outputs` when the node would not take one of them, which a wallet signs all the same. */
  private[zc] def payable(ctx: BlockchainContext, outputs: Seq[UTXO]): Unit = outputs.zipWithIndex.foreach { case (o, i) =>
    ZcSizing.refusal(ctx, o, floor = 0L).foreach(r => throw new UnpayableOutput(s"output $i would be $r")) }

  /**
   * Signs `spend`, one operation of a series pool, paying `feeTo` what it leaves over the miner fee. One that leaves exactly
   * nothing is signed without an output for it, which needs no miner fee either.
   */
  def signSeries(ctx: BlockchainContext, wallet: NodeWallet, spend: ZcUserTransactions.ZcSpend, feeTo: Contract, minerFee: Long,
                 height: Int, kind: String): ZcBatchTx =
    signSelfFunded(ctx, wallet, spend.inputs, spend.outputs, feeTo, ZcSeriesTransactions.reward(spend), minerFee, height, kind,
      spend.inputs.map(_.id.toString).toSet, spend.dataInputs, spend.burn, spend.named)

  /** Signs a self-funded transaction at `height`, asserting zero change and node output minimums. */
  private def signSelfFunded(ctx: BlockchainContext, wallet: NodeWallet, inputs: Seq[InputUTXO], outputs: Seq[UTXO],
                             feeTo: Contract, reward: Long, minerFee: Long, height: Int, kind: String,
                             spentIds: Set[String], dataInputs: Seq[InputUTXO] = Seq.empty,
                             burn: Seq[Token] = Seq.empty, named: Seq[Contract] = Seq.empty): ZcBatchTx = {
    require(minerFee >= 0L, "miner fee cannot be negative")
    val net = reward - minerFee
    val unpaid = reward == 0L && minerFee == 0L
    require(unpaid || net >= MinBox, s"reward $reward does not cover miner fee $minerFee and a minimum output")
    val allOutputs = if (unpaid) outputs else outputs :+ UTXO(feeTo, net, creationHeight = Some(height))
    payable(ctx, allOutputs)
    val finalInputs = ZcUserTransactions.disclosedAll(inputs, allOutputs, named)
    val unsigned = TxBuilder(ctx)
      .setInputs(finalInputs: _*)
      .setDataInputs(dataInputs: _*)
      .setOutputs(allOutputs: _*)
      .setPreHeader(ctx.createPreHeader().height(height).build())
      .buildTx(minerFee, wallet.p2pk, burn)
    val signed = Batcher.withNodeMinimums(ctx, wallet.sign(unsigned))
    val expectedOutputs = allOutputs.size + (if (minerFee > 0L) 1 else 0)
    require(signed.getOutputsToSpend.size == expectedOutputs,
      s"$kind produced ${signed.getOutputsToSpend.size} outputs, expected $expectedOutputs (no change allowed)")
    val feeBox = if (unpaid) None else Some(InputUTXO(signed.getOutputsToSpend.get(outputs.size)))
    require(feeBox.forall(b => b.value == net && b.tokens.isEmpty),
      s"$kind reward output holds ${feeBox.map(_.value)} nanoERG and ${feeBox.map(_.tokens.size)} token(s), expected $net")
    ZcBatchTx(signed, kind, spentIds, feeBox, reward)
  }

  /** The boxes `tx` reads and does not spend. */
  def dataInputIds(tx: ZcBatchTx): Seq[String] =
    tx.signed.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.dataInputs.map(d => Hex.toHexString(d.boxId))

  /** Converts a signed output back to a `NodeBox` so a chained fill can read it as a live ZC record. */
  def nodeBoxOf(out: InputBox, txId: String, index: Int): NodeBox =
    NodeBox(out.getId.toString, txId, out.getValue, index, out.getCreationHeight, Hex.toHexString(out.getErgoTree.bytes),
      out.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
      NodeRegisters(out.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))

  // ─── packable pieces ───────────────────────────────────────────────────────

  /**
   * Liquidating `bond` at `height`: its vault, which may start a sale, then `borrower`'s part when anything is due at once. The reward
   * is the bond's value less both outputs, which is its fee reserve unless an output had to be raised to its size minimum.
   */
  def liquidationPiece(ctx: BlockchainContext, bond: ZcBond, input: InputUTXO, does: ZcLiquidation,
                       borrower: Option[Contract], oracle: Option[InputUTXO], height: Int): ZcPiece = {
    require(input.id.toString == bond.boxId, "bond input does not match its id")
    val outputs = ZcUserTransactions.defaultOutputs(ctx, bond, does, borrower, height)
    val reward = bond.box.value - outputs.map(_.value).sum
    require(reward > 0L, "the bond's fee reserve does not cover its outputs' box minimums")
    ZcPiece(bond.boxId, i => ZcUserTransactions.defaultInput(bond, input, i, outputs.size > 1), outputs, reward,
      oracle = oracle, disclose = borrower.toSeq)
  }

  /**
   * Taking what nobody bought of a series' lot once its price is nothing, so that a sweep can collect the loan. Its tokens go to
   * `keeper`, in a box the lot's own ERG pays for as far as it goes: the rest is a cost, which the pieces beside it cover.
   */
  def unsoldPiece(ctx: BlockchainContext, part: ZcPart, input: InputUTXO, borrower: Option[Contract], keeper: Contract, height: Int): ZcPiece = {
    require(part.pay == 0L && part.after == 0L, "the lot is not free yet")
    val (_, outputs) = ZcPartTransactions.purchase(ctx, part, input, borrower, 0, height)
    val taken = if (part.takes.isEmpty) Seq.empty
      else Seq(ZcSizing.sized(ctx, UTXO(keeper, MinBox, part.takes.map(t => token(t.tokenId, t.amount)), Seq.empty, Some(height)), MinBox))
    ZcPiece(part.sale.record.boxId, i => ZcPartTransactions.purchase(ctx, part, input, borrower, i, height)._1, outputs,
      part.sale.record.box.value - (outputs ++ taken).map(_.value).sum, disclose = ZcPartTransactions.named(part, borrower), level = true, loose = taken)
  }

  /** Refunding an expired order to `borrower` for its expiry fee. */
  def orderRefundPiece(order: ZcOrder, input: InputUTXO, borrower: Contract): ZcPiece = {
    require(input.id.toString == order.boxId, "order input does not match its id")
    require(order.expiryFee >= ZcPricing.MinBatchingFee && order.expiryFee <= order.box.value - MinBox,
      "order expiry fee out of bounds")
    val refund = UTXO(borrower, order.box.value - order.expiryFee, input.tokens, Seq(bytes(order.boxId)))
    ZcPiece(order.boxId, i => input.withCtxVar(0.toByte, int(i)), Seq(refund), order.expiryFee)
  }

  /** Refunding an expired offer to `owner` for its batcher fee. */
  def offerRefundPiece(offer: ZcOffer, input: InputUTXO, owner: Contract): ZcPiece = {
    require(input.id.toString == offer.boxId, "offer input does not match its id")
    val fee = ZcRules.batcherFee(offer)
    require(fee > 0L && fee <= offer.box.value - MinBox, "offer refund fee out of bounds")
    val refund = UTXO(owner, offer.box.value - fee, input.tokens, Seq(bytes(offer.boxId)))
    ZcPiece(offer.boxId, i => input.withCtxVar(0.toByte, int(i)), Seq(refund), fee)
  }

  /** Refunding an expired ask to `seller` for its nanoERG above `MinBox`. */
  def askRefundPiece(ask: ZcAsk, input: InputUTXO, seller: Contract): ZcPiece = {
    require(input.id.toString == ask.boxId, "ask input does not match its id")
    val fee = ask.box.value - MinBox
    require(fee > 0L, "ask carries no refund fee above MinBox")
    val refund = UTXO(seller, MinBox, input.tokens, Seq(bytes(ask.boxId)))
    ZcPiece(ask.boxId, i => input.withCtxVar(0.toByte, int(i)), Seq(refund), fee)
  }

  /** Refunding an expired resting series order to `owner` for its batcher fee. */
  def seriesRefundPiece(order: ZcSeriesIntent, input: InputUTXO, owner: Contract): ZcPiece = {
    require(input.id.toString == order.boxId, "series order input does not match its id")
    val refund = UTXO(owner, order.box.value - order.fee, input.tokens, Seq(bytes(order.boxId)))
    ZcPiece(order.boxId, i => input.withCtxVar(0.toByte, int(i)), Seq(refund), order.fee)
  }

  /** Refunding an expired lot auction to `seller` for its refund fee. */
  def lotRefundPiece(lot: ZcLot, input: InputUTXO, seller: Contract): ZcPiece = {
    require(input.id.toString == lot.boxId, "lot input does not match its id")
    val fee = ZcRules.lotRefundFee(lot)
    require(fee > 0L && lot.box.value - fee >= MinBox, "lot refund fee out of bounds")
    val refund = UTXO(seller, lot.box.value - fee, input.tokens, Seq(bytes(lot.boxId)))
    ZcPiece(lot.boxId, i => input.withCtxVar(0.toByte, int(i)), Seq(refund), fee)
  }

  /**
   * Paid refresh of an aged bond: stamped 60 blocks back so the borrower can recollateralize immediately, and
   * disclosing `borrower` in var 64 so later batchers still resolve it. Packs only with other bond refreshes.
   */
  def bondRefreshPiece(ctx: BlockchainContext, bond: ZcBond, input: InputUTXO, borrower: Contract,
                       height: Int): ZcPiece = {
    require(input.id.toString == bond.boxId, "bond input does not match its id")
    require(refreshable(input.input.getCreationHeight.toLong, height.toLong), "bond is not old enough to refresh")
    require(height.toLong >= bond.maturity || height.toLong < bond.maturity - ZcPricing.RefreshMaturityGap,
      "bond is inside the 720-block pre-maturity refresh guard")
    val stamp = (height.toLong - ZcPricing.RecollateralizeWait).toInt
    require(input.input.getCreationHeight <= stamp, "bond input is newer than its refresh stamp")
    val (successor, bounty) = refreshed(ctx, input, input.registers, bond.feeReserve + MinBox, stamp)
    require(bounty > 0L, "bond pays no refresh bounty")
    ZcPiece(bond.boxId, i => input.withCtxVar(9.toByte, int(i)), Seq(successor), bounty,
      disclose = Seq(borrower), aged = true)
  }

  /** Paid refresh of an aged bond vault (`BondVault`). */
  def settlementRefreshPiece(ctx: BlockchainContext, s: ZcSettlement, input: InputUTXO, height: Int): ZcPiece = {
    require(input.id.toString == s.boxId, "settlement input does not match its id")
    require(refreshable(input.input.getCreationHeight.toLong, height.toLong), "settlement is not old enough to refresh")
    val (successor, bounty) = refreshed(ctx, input, input.registers.take(s.schemaRegisters), MinBox, height)
    require(bounty > 0L, "settlement pays no refresh bounty")
    ZcPiece(s.boxId, i => input.withCtxVar(9.toByte, int(i)), Seq(successor), bounty)
  }

  /** Paid refresh of an aged fractional or Dutch share vault. */
  def shareVaultRefreshPiece(ctx: BlockchainContext, v: ZcShareVault, input: InputUTXO, height: Int): ZcPiece = {
    require(input.id.toString == v.boxId, "share vault input does not match its id")
    require(refreshable(input.input.getCreationHeight.toLong, height.toLong), "share vault is not old enough to refresh")
    val floor = if (v.holding) MinBox + v.pullFee else MinBox
    val (successor, bounty) = refreshed(ctx, input, input.registers.take(v.schemaRegisters), floor, height)
    require(bounty > 0L, "share vault pays no refresh bounty")
    ZcPiece(v.boxId, i => input.withCtxVar(9.toByte, int(i)), Seq(successor), bounty)
  }

  /**
   * `input`'s refreshed successor keeping `registers`, stamped `stamp`, and the bounty it pays: at most
   * `RefreshBounty` comes out, never taking the box under `floor` or under its own size minimum. A box already under
   * that minimum pays no bounty.
   */
  private def refreshed(ctx: BlockchainContext, input: InputUTXO, registers: Seq[ErgoValue[_]], floor: Long,
                        stamp: Int): (UTXO, Long) = {
    val base = UTXO(input.contract, MinBox, input.tokens, registers, Some(stamp))
    val next = ZcSizing.sized(ctx, base, refreshedValue(input.value, math.max(floor, ZcSizing.least(ctx, base))))
    (next, input.value - next.value)
  }

  /**
   * Packs up to [[PackLimit]] independent pieces into one self-funded transaction. Aged bond refreshes must not be
   * mixed with non-aged pieces (EIP-39). `level` ones go first, so that each has as many outputs as inputs ahead of it.
   */
  def pack(ctx: BlockchainContext, wallet: NodeWallet, unordered: Seq[ZcPiece], feeTo: Contract, minerFee: Long,
           height: Int): ZcBatchTx = {
    val pieces = { val (level, others) = unordered.partition(_.level); level ++ others }
    require(pieces.nonEmpty && pieces.size <= PackLimit, s"pack takes 1..$PackLimit pieces, got ${pieces.size}")
    require(pieces.map(_.boxId).distinct.size == pieces.size, "duplicate box in pack")
    val aged = pieces.head.aged
    require(pieces.forall(_.aged == aged), "bond refreshes cannot be packed with non-bond pieces (EIP-39)")
    require(pieces.forall(p => !p.level || p.outputs.size == 1), "a piece level with its input has one output")
    val starts = pieces.scanLeft(0)(_ + _.outputs.size)
    val inputs = pieces.zip(starts).map { case (p, at) => p.input(at) }
    val outputs = pieces.flatMap(_.outputs) ++ pieces.flatMap(_.loose)
    val totalReward = pieces.map(_.reward).foldLeft(0L)(Math.addExact)
    val oracle = pieces.flatMap(_.oracle).headOption.toSeq
    val named = pieces.flatMap(_.disclose)
    signSelfFunded(ctx, wallet, inputs, outputs, feeTo, totalReward, minerFee, height,
      if (aged) KindBondRefresh else KindPack, pieces.map(_.boxId).toSet, dataInputs = oracle, named = named)
  }

  // ─── offer matches ─────────────────────────────────────────────────────────

  /**
   * Builds the delivery output for a bond unit bought by `offer`: either straight to `owner` (tagged with R7 = offerId)
   * or into the share mint request `offer` names (R7 = ownerHash ++ offerId, R8 = fractional, R9 = metadata).
   */
  private def unitDelivery(offer: ZcOffer, owner: Contract, asset: String,
                           eip4: Seq[ErgoValue[_]]): (UTXO, Long) = {
    if (!ZcRules.delivers(offer)) {
      val front = if (eip4.nonEmpty) eip4 else Seq.fill(3)(raw(Array.emptyByteArray))
      (UTXO(owner, MinBox, Seq(token(asset, 1L)), front :+ bytes(offer.boxId)), MinBox)
    } else {
      val fracHash = ZcContracts.script(ZcKind.FractionalMint, None).treeHash
      val dutchHash = ZcContracts.script(ZcKind.DutchAuctionMint, Some(offer.market)).treeHash
      val targetHex = Hex.toHexString(offer.mintHash)
      val mintContract =
        if (targetHex == fracHash) script(ZcKind.FractionalMint, None)
        else if (targetHex == dutchHash) script(ZcKind.DutchAuctionMint, Some(offer.market))
        else throw new IllegalArgumentException(s"offer ${offer.boxId} names an unknown mint script $targetHex")
      val funding = ZcRules.deliveryErg(offer, shares = false)
      val front = if (eip4.nonEmpty) eip4 else offer.metadata.map(raw)
      val ownerBytes = Hex.decode(offer.ownerHash) ++ Hex.decode(offer.boxId)
      (UTXO(mintContract, funding, Seq(token(asset, 1L)),
        front ++ Seq(raw(ownerBytes), longs(offer.fractional), ZcUserTransactions.bytesList(offer.metadata))), funding)
    }
  }

  /**
   * Offer continuation box after paying `price` and `ergOut`: R6 keeps both rule hashes and names `offer.boxId` after them.
   * Refused when what is left is under the box's own size minimum: the offer's ERG is all it has.
   */
  private def offerContinuation(ctx: BlockchainContext, offer: ZcOffer, offerInput: InputUTXO, price: Long,
                                ergOut: Long): UTXO = {
    val leftCap = offer.capital - price
    val tokens = offer.market.tokenId match {
      case None => Seq.empty[Token]
      case Some(id) => if (leftCap > 0L) Seq(token(id, leftCap)) else Seq.empty
    }
    val value = offer.box.value - ergOut
    val rest = UTXO(offer.script.contract, MinBox, tokens, offerInput.registers)
      .withRegNum(6, bytes(ZcBoxes.offerRules(offer.policyHash, offer.unitRule) + offer.boxId))
    val least = ZcSizing.least(ctx, rest)
    require(value >= least, s"offer ${offer.boxId} leaves $value nanoERG after $ergOut, under its box minimum $least")
    ZcSizing.sized(ctx, rest, value)
  }

  /**
   * A deterministic fault on an offer match (pre-signing validation, signing script reduction, or post-signing output
   * sizing), naming which side caused it so the planner blacklists the poisoned box instead of its counterparty.
   */
  final class MatchFault(val blameOffer: Boolean, val blameSource: Boolean, message: String, cause: Throwable = null)
    extends IllegalArgumentException(message, cause)

  private def checkedSizing(ctx: BlockchainContext, box: UTXO, blameOffer: Boolean, blameSource: Boolean,
                            label: String): Unit = {
    val refusal = try ZcSizing.refusal(ctx, box) catch {
      case ex: IllegalArgumentException =>
        throw new MatchFault(blameOffer, blameSource, s"$label invalid: ${ex.getMessage}", ex)
    }
    refusal.foreach(r => throw new MatchFault(blameOffer, blameSource, s"$label invalid: $r"))
  }

  private def safeAdd(a: Long, b: Long, blameOffer: Boolean, blameSource: Boolean, label: String): Long =
    try Math.addExact(a, b) catch {
      case ex: ArithmeticException =>
        throw new MatchFault(blameOffer, blameSource, s"$label overflow: ${ex.getMessage}", ex)
    }

  private final class DiagnosticInterpreter extends ErgoLikeInterpreter {
    override type CTX = ErgoLikeContext
  }

  /**
   * Evaluates `INPUTS(0)` (source) and `INPUTS(1)` (offer) independently when signing an offer match fails, attributing
   * the fault to the failing side so a poisoned order or ask cannot blacklist an honest lend offer.
   */
  private def diagnoseMatchSignFailure(ctx: BlockchainContext, unsigned: UnsignedTransaction, cause: Throwable): Throwable =
    Try {
      unsigned match {
        case impl: UnsignedTransactionImpl =>
          val boxesToSpend = impl.getBoxesToSpend.asScala.toIndexedSeq
          if (boxesToSpend.size >= 2) {
            val stateCtx = impl.getStateContext
            val tx = impl.getTx
            val spendBoxes = boxesToSpend.map(_.box)
            val dataBoxes = impl.getDataBoxes.asScala.toIndexedSeq
            val avlTree = ErgoInterpreter.avlTreeFromDigest(stateCtx.previousStateDigest)
            val params = ctx.getDataSource.getParameters
            val maxCost = params.getMaxBlockCost.toLong
            val scriptVersion = math.max(0, params.getBlockVersion - 1).toByte
            val interpreter = new DiagnosticInterpreter

            def evalInput(idx: Int): Try[ReductionResult] = Try {
              val ergoCtx = new ErgoLikeContext(
                avlTree, stateCtx.sigmaLastHeaders, stateCtx.sigmaPreHeader,
                dataBoxes, spendBoxes, tx, idx, boxesToSpend(idx).extension,
                ValidationRules.currentSettings, maxCost, 0L, scriptVersion)
              interpreter.fullReduction(spendBoxes(idx).ergoTree, ergoCtx)
            }

            val srcRes = evalInput(0)
            val offerRes = evalInput(1)
            val srcOk = srcRes.toOption.exists(_.value == TrivialProp.TrueProp)
            val offerOk = offerRes.toOption.exists(_.value == TrivialProp.TrueProp)
            if (!srcOk) {
              val detail = srcRes.failed.toOption.map(_.getMessage).getOrElse(srcRes.get.value.toString)
              new MatchFault(blameOffer = false, blameSource = true,
                s"source input failed script reduction ($detail): ${cause.getMessage}", cause)
            } else if (!offerOk) {
              val detail = offerRes.failed.toOption.map(_.getMessage).getOrElse(offerRes.get.value.toString)
              new MatchFault(blameOffer = true, blameSource = false,
                s"offer input failed script reduction ($detail): ${cause.getMessage}", cause)
            } else {
              val srcCost = srcRes.get.cost
              val offerCost = offerRes.get.cost
              if (srcCost > offerCost)
                new MatchFault(blameOffer = false, blameSource = true,
                  s"source input cost ($srcCost) drove combined signing failure: ${cause.getMessage}", cause)
              else if (offerCost > srcCost)
                new MatchFault(blameOffer = true, blameSource = false,
                  s"offer input cost ($offerCost) drove combined signing failure: ${cause.getMessage}", cause)
              else cause
            }
          } else cause
        case _ => cause
      }
    }.getOrElse(cause)

  private def checkMatchNodeMinimums(ctx: BlockchainContext, signed: SignedTransaction,
                                     outputBlame: Int => (Boolean, Boolean)): Unit = {
    val perByte = ctx.getDataSource.getParameters.getMinValuePerByte.toLong
    signed.getOutputsToSpend.asScala.zipWithIndex.foreach { case (box, index) =>
      val bytes = box.getBytes.length
      val problem =
        if (bytes > Batcher.MaxBoxBytes)
          Some(s"output $index is $bytes bytes, over the node's ${Batcher.MaxBoxBytes}-byte limit")
        else if (box.getValue < bytes * perByte)
          Some(s"output $index holds ${box.getValue} nanoERG, under the node's ${bytes * perByte} minimum for $bytes bytes")
        else None
      problem.foreach { msg =>
        val (blameOffer, blameSource) = outputBlame(index)
        if (blameOffer || blameSource) throw new MatchFault(blameOffer, blameSource, msg)
        else throw new IllegalArgumentException(msg)
      }
    }
  }

  /**
   * Signs a two-input offer match (`INPUTS(0)` = source, `INPUTS(1)` = offer), attributing failures to the culpable side.
   * With `judgesSource` the offer's script also proves what the source sells, so its refusal counts against the source.
   */
  private def signMatch(ctx: BlockchainContext, wallet: NodeWallet, inputs: Seq[InputUTXO], outputs: Seq[UTXO],
                        outputBlame: Int => (Boolean, Boolean), feeTo: Contract, reward: Long, minerFee: Long,
                        height: Int, kind: String, spentIds: Set[String], dataInputs: Seq[InputUTXO],
                        named: Seq[Contract], judgesSource: Boolean = false): ZcBatchTx = {
    require(minerFee >= 0L, "miner fee cannot be negative")
    val net = reward - minerFee
    require(net >= MinBox, s"reward $reward does not cover miner fee $minerFee and a minimum output")
    val feeOut = UTXO(feeTo, net, creationHeight = Some(height))
    val allOutputs = outputs :+ feeOut
    val finalInputs = ZcUserTransactions.disclosedAll(inputs, allOutputs, named)
    val unsigned = TxBuilder(ctx)
      .setInputs(finalInputs: _*)
      .setDataInputs(dataInputs: _*)
      .setOutputs(allOutputs: _*)
      .setPreHeader(ctx.createPreHeader().height(height).build())
      .buildTx(minerFee, wallet.p2pk, Seq.empty)
    val signed = try wallet.sign(unsigned) catch {
      case NonFatal(ex) => throw (diagnoseMatchSignFailure(ctx, unsigned, ex) match {
        case f: MatchFault if judgesSource => new MatchFault(blameOffer = false, blameSource = true, f.getMessage, f)
        case other => other
      })
    }
    checkMatchNodeMinimums(ctx, signed, outputBlame)
    val expectedOutputs = allOutputs.size + (if (minerFee > 0L) 1 else 0)
    require(signed.getOutputsToSpend.size == expectedOutputs,
      s"$kind produced ${signed.getOutputsToSpend.size} outputs, expected $expectedOutputs (no change allowed)")
    val feeBox = InputUTXO(signed.getOutputsToSpend.get(outputs.size))
    require(feeBox.value == net && feeBox.tokens.isEmpty,
      s"$kind reward output holds ${feeBox.value} nanoERG and ${feeBox.tokens.size} token(s), expected $net")
    ZcBatchTx(signed, kind, spentIds, Some(feeBox), reward)
  }

  /**
   * Matches `offer` against `originalOrder`, minting the bond asset from `INPUTS(0)` = order and paying the batcher
   * fee to `feeTo`. Returns the signed transaction plus the offer's live continuation for same-block chaining.
   */
  def matchOrder(ctx: BlockchainContext, wallet: NodeWallet, offer: ZcOffer, offerInput: InputUTXO,
                 originalOrder: ZcOrder, orderInput: InputUTXO, borrower: Contract, owner: Contract,
                 maturity: Long, resolvedPrincipal: Long, oracle: InputUTXO, feeTo: Contract, minerFee: Long,
                 height: Int): ZcOrderMatchBuilt = {
    require(offerInput.id.toString == offer.boxId && orderInput.id.toString == originalOrder.boxId,
      "matchOrder inputs do not match their records")
    val order = ZcUserTransactions.resolved(originalOrder, resolvedPrincipal)
    val m = order.market
    val asset = order.boxId
    val start = height.toLong
    val feeReserve = ZcRules.feeReserve(offer)
    ZcRules.borrowerRefusal(m, borrower.propBytes.length).foreach(r =>
      throw new MatchFault(blameOffer = false, blameSource = true, s"order ${order.boxId}: $r"))
    val rule = ZcRules.rule(order.liqHash)
    val metadata = ZcMetadata.bond(ZcMetadata.BondFacts(m, asset, order.principal, order.repayment, start, maturity,
      ZcMetadata.ruleFields(rule, order.payload, order.liqHash)))
    val (delivery, deliveryFunding) = try unitDelivery(offer, owner, asset, utf8(metadata)) catch {
      case ex: IllegalArgumentException =>
        throw new MatchFault(blameOffer = true, blameSource = false, ex.getMessage, ex)
    }
    checkedSizing(ctx, delivery, blameOffer = true, blameSource = false, s"offer ${offer.boxId} delivery box")
    val collateralErg = order.box.value - order.expiryFee
    if (collateralErg < 0L)
      throw new MatchFault(blameOffer = false, blameSource = true, s"order ${order.boxId} expiry fee exceeds its ERG value")
    val bondValue = safeAdd(collateralErg, feeReserve,
      blameOffer = feeReserve >= collateralErg, blameSource = collateralErg > feeReserve, s"order ${order.boxId} bond value")
    val bondOut = UTXO(script(ZcKind.Bond, Some(m)), bondValue,
      token(asset, 2L) +: order.box.assets.map(a => token(a.tokenId, a.amount)),
      Seq(bytes(asset), bytes(order.borrowerHash), longs(order.terms),
        tokenPairs(order.principalTokens.map(t => t.tokenId -> t.amount)),
        bytes(order.liqHash), longs(Seq(feeReserve, start, maturity))), Some(height))
    checkedSizing(ctx, bondOut, blameOffer = false, blameSource = true, s"order ${order.boxId} bond box")
    val principalValue = safeAdd(order.expiryFee, order.principalErg,
      blameOffer = false, blameSource = true, s"order ${order.boxId} principal value")
    val principalOut = UTXO(borrower, principalValue,
      order.principalTokens.map(t => token(t.tokenId, t.amount)), Seq(bytes(asset)))
    checkedSizing(ctx, principalOut, blameOffer = false, blameSource = true, s"order ${order.boxId} principal box")
    val fee = ZcRules.fillFee(ZcOfferState.of(offer), order.principal)
    val offerErg = safeAdd(
      safeAdd(fee, deliveryFunding, blameOffer = true, blameSource = false, s"offer ${offer.boxId} erg out"),
      feeReserve, blameOffer = true, blameSource = false, s"offer ${offer.boxId} erg out")
    val ergOut = safeAdd(offerErg, order.principalErg,
      blameOffer = order.principalErg <= offer.capital, blameSource = order.principalErg > offer.capital,
      s"offer ${offer.boxId} total erg out")
    val rest = try offerContinuation(ctx, offer, offerInput, order.principal, ergOut) catch {
      case ex: IllegalArgumentException =>
        throw new MatchFault(blameOffer = true, blameSource = false, ex.getMessage, ex)
    }

    val guardedOrder = if (order.guardHash.isEmpty) orderInput
      else orderInput.withCtxVar(1.toByte, raw(ZcContracts.expression(ZcExpression.FillGuard, Some(m)).bytes))
    val pricingExpr = if (!order.priced) None
      else Some(order.pricingHash.flatMap(ZcContracts.expressionByHash).getOrElse(
        throw new MatchFault(blameOffer = false, blameSource = true,
          s"order ${order.boxId} names an unknown pricing expression")))
    val pricedOrder = pricingExpr.fold(guardedOrder)(e => guardedOrder.withCtxVar(2.toByte, raw(e.bytes)))
    val policy = ZcContracts.expression(ZcExpression.CollateralPolicy, Some(m)).bytes
    val offerIn = offerInput.withCtxVar(0.toByte, int(3)).withCtxVar(1.toByte, raw(policy))

    val blameOutput: Int => (Boolean, Boolean) = {
      case 0 | 3 => (true, false)
      case 1 | 2 => (false, true)
      case _ => (false, false)
    }
    val built = signMatch(ctx, wallet, Seq(pricedOrder, offerIn), Seq(delivery, bondOut, principalOut, rest),
      blameOutput, feeTo, fee, minerFee, height, KindMatchOrder, Set(order.boxId, offer.boxId),
      dataInputs = Seq(oracle), named = Seq(owner, borrower))
    val nextBox = built.signed.getOutputsToSpend.get(3)
    val nextNode = nodeBoxOf(nextBox, built.txId, 3)
    val nextOffer = ZcBoxes.read(nextNode, offer.script).collect { case o: ZcOffer => o }
      .getOrElse(throw new IllegalStateException("offer continuation did not read back as a ZcOffer"))
    ZcOrderMatchBuilt(built, nextOffer, InputUTXO(nextBox))
  }

  /**
   * Matches `offer` against `ask` (a bond unit or Selective/Dutch shares). Inputs: 0 ask, 1 offer. Data inputs:
   * 0 live bond, 1 oracle. Outputs: 0 seller payout, 1 delivery, 2 offer continuation, [3 ask continuation], reward.
   */
  def matchAsk(ctx: BlockchainContext, wallet: NodeWallet, offer: ZcOffer, offerInput: InputUTXO, ask: ZcAsk,
               askInput: InputUTXO, seller: Contract, owner: Contract, units: Long, price: Long,
               bondInput: InputUTXO, oracle: InputUTXO, originBytes: Array[Byte], requestBytes: Option[Array[Byte]],
               feeTo: Contract, minerFee: Long, height: Int): ZcAskMatchBuilt = {
    val straight = straightDelivery(owner, ask.token.tokenId, units, offer)
    val vars = Seq(1 -> raw(ZcContracts.expression(ZcExpression.CollateralPolicy, Some(offer.market)).bytes),
      4 -> raw(originBytes)) ++ requestBytes.map(6 -> raw(_))
    matchClaim(ctx, wallet, offer, offerInput, ask, askInput, seller, owner, units, price,
      if (requestBytes.isDefined) straight else unitDelivery(offer, owner, ask.token.tokenId, Seq.empty),
      vars, Seq(bondInput, oracle), feeTo, minerFee, height, judgesSource = false)
  }

  /**
   * Matches `offer` against `ask` for units of the series pool behind `claim`. The offer runs its unit rule in place of its
   * policy, and reads the serialized request that minted the units (`requestBytes`), the claim and `dataInputs`: the pool,
   * the oracle, the counted slots, their bonds, then every other slot. Outputs are those of [[matchAsk]].
   */
  def matchUnits(ctx: BlockchainContext, wallet: NodeWallet, offer: ZcOffer, offerInput: InputUTXO, ask: ZcAsk,
                 askInput: InputUTXO, seller: Contract, owner: Contract, units: Long, price: Long, claim: ZcUnitClaim,
                 dataInputs: Seq[InputUTXO], requestBytes: Array[Byte], feeTo: Contract, minerFee: Long,
                 height: Int): ZcAskMatchBuilt =
    matchClaim(ctx, wallet, offer, offerInput, ask, askInput, seller, owner, units, price,
      straightDelivery(owner, ask.token.tokenId, units, offer),
      Seq(1 -> raw(ZcRules.unitRule(offer.market).bytes), 4 -> raw(requestBytes), 8 -> longs(claim.longs),
        9 -> int(claim.counted.size)), dataInputs, feeTo, minerFee, height, judgesSource = true)

  /** Shares or units of a series, sent to the owner as they are, and the nanoERG that takes. */
  private def straightDelivery(owner: Contract, tokenId: String, units: Long, offer: ZcOffer): (UTXO, Long) =
    (UTXO(owner, MinBox, Seq(token(tokenId, units)), Seq.fill(3)(raw(Array.emptyByteArray)) :+ bytes(offer.boxId)), MinBox)

  /**
   * An offer's purchase of `units` from `ask`. `vars` are the offer's variables that prove the claim, beside the indexes
   * every purchase names; its proof's data inputs start at 0.
   */
  private def matchClaim(ctx: BlockchainContext, wallet: NodeWallet, offer: ZcOffer, offerInput: InputUTXO, ask: ZcAsk,
                         askInput: InputUTXO, seller: Contract, owner: Contract, units: Long, price: Long,
                         delivered: => (UTXO, Long), vars: Seq[(Int, ErgoValue[_])], dataInputs: Seq[InputUTXO],
                         feeTo: Contract, minerFee: Long, height: Int, judgesSource: Boolean): ZcAskMatchBuilt = {
    require(offerInput.id.toString == offer.boxId && askInput.id.toString == ask.boxId,
      "matchAsk inputs do not match their records")
    val m = offer.market
    val paidErg = if (m.tokenId.isEmpty) math.max(price, MinBox) else MinBox
    val tag = Seq(bytes(ask.boxId), long(units))
    val payout = m.tokenId match {
      case None => UTXO(seller, paidErg, Seq.empty, tag)
      case Some(id) => UTXO(seller, MinBox, Seq(token(id, price)), tag)
    }
    checkedSizing(ctx, payout, blameOffer = false, blameSource = true, s"ask ${ask.boxId} payout box")
    val (delivery, deliveryFunding) = try delivered catch {
      case ex: IllegalArgumentException =>
        throw new MatchFault(blameOffer = true, blameSource = false, ex.getMessage, ex)
    }
    checkedSizing(ctx, delivery, blameOffer = true, blameSource = false, s"offer ${offer.boxId} delivery box")
    val fee = ZcRules.fillFee(ZcOfferState.of(offer), price)
    val offerErg = safeAdd(fee, deliveryFunding, blameOffer = true, blameSource = false, s"offer ${offer.boxId} erg out")
    val ergOut = safeAdd(offerErg, paidErg,
      blameOffer = price <= offer.capital, blameSource = price > offer.capital, s"offer ${offer.boxId} total erg out")
    val offerRest = try offerContinuation(ctx, offer, offerInput, price, ergOut) catch {
      case ex: IllegalArgumentException =>
        throw new MatchFault(blameOffer = true, blameSource = false, ex.getMessage, ex)
    }
    val remaining = ask.token.amount - units
    val askRest = if (remaining <= 0L) None
      else Some(UTXO(ask.script.contract, ask.box.value, Seq(token(ask.token.tokenId, remaining)), askInput.registers)
        .withRegNum(if (ask.priced) 8 else 6, bytes(ask.boxId)))
    askRest.foreach(checkedSizing(ctx, _, blameOffer = false, blameSource = true, s"ask ${ask.boxId} continuation box"))
    val totalReward = if (askRest.isDefined) fee
      else safeAdd(fee, ask.box.value,
        blameOffer = fee >= ask.box.value, blameSource = ask.box.value > fee, s"ask ${ask.boxId} total reward")

    val askBase = askRest.foldLeft(askInput.withCtxVar(0.toByte, int(0)))((b, _) => b.withCtxVar(1.toByte, int(3)))
    val askPricing = if (!ask.priced) None
      else Some(ask.pricingHash.flatMap(ZcContracts.expressionByHash).getOrElse(
        throw new MatchFault(blameOffer = false, blameSource = true,
          s"ask ${ask.boxId} names an unknown pricing expression")))
    val askIn = askPricing.fold(askBase)(e =>
      askBase.withCtxVar(2.toByte, raw(e.bytes)).withCtxVar(3.toByte, int(0)))
    val offerIn = (Seq(0 -> int(2), 2 -> int(0), 3 -> int(0), 5 -> int(1), 7 -> int(0)) ++ vars)
      .foldLeft(offerInput) { case (in, (id, v)) => in.withCtxVar(id.toByte, v) }

    val outputs = Seq(payout, delivery, offerRest) ++ askRest.toSeq
    val hasAskRest = askRest.isDefined
    val blameOutput: Int => (Boolean, Boolean) = {
      case 0 => (false, true)
      case 1 | 2 => (true, false)
      case 3 if hasAskRest => (false, true)
      case _ => (false, false)
    }
    val built = signMatch(ctx, wallet, Seq(askIn, offerIn), outputs, blameOutput, feeTo, totalReward, minerFee, height,
      KindMatchAsk, Set(ask.boxId, offer.boxId), dataInputs = dataInputs, named = Seq(owner, seller),
      judgesSource = judgesSource)
    val nextOfferBox = built.signed.getOutputsToSpend.get(2)
    val nextOffer = ZcBoxes.read(nodeBoxOf(nextOfferBox, built.txId, 2), offer.script).collect { case o: ZcOffer => o }
      .getOrElse(throw new IllegalStateException("offer continuation did not read back as a ZcOffer"))
    val nextAsk = askRest.map { _ =>
      val b = built.signed.getOutputsToSpend.get(3)
      val rec = ZcBoxes.read(nodeBoxOf(b, built.txId, 3), ask.script).collect { case a: ZcAsk => a }
        .getOrElse(throw new IllegalStateException("ask continuation did not read back as a ZcAsk"))
      rec -> InputUTXO(b)
    }
    ZcAskMatchBuilt(built, nextOffer, InputUTXO(nextOfferBox), nextAsk)
  }

  // ─── standalone actions: mints, pulls, wrap refresh ────────────────────────

  /** Mints `req`'s shares: N to `owner`, N+1 + bond unit into the share vault, and `mintFee - minerFee` to `feeTo`. */
  def mintShares(ctx: BlockchainContext, wallet: NodeWallet, req: ZcShareRequest, input: InputUTXO, owner: Contract,
                 state: Option[(InputUTXO, Long, Option[Array[Byte]])], feeTo: Contract, minerFee: Long,
                 height: Int): ZcBatchTx = {
    require(input.id.toString == req.boxId, "share request input does not match its id")
    val spend = ZcUserTransactions.mintShares(req, input, owner, state)
    val mintFee = req.terms(2)
    signSelfFunded(ctx, wallet, spend.inputs, spend.outputs, feeTo, mintFee, minerFee, height, KindMintShares,
      Set(req.boxId), dataInputs = spend.dataInputs)
  }

  /** Pulls `source` settlement into `vault`, burning all 3 bond units and sending `pullFee - minerFee` to `feeTo`. */
  def pull(ctx: BlockchainContext, wallet: NodeWallet, vault: ZcShareVault, vaultInput: InputUTXO,
           source: ZcSettlement, sourceInput: InputUTXO, feeTo: Contract, minerFee: Long, height: Int): ZcBatchTx = {
    require(vaultInput.id.toString == vault.boxId && sourceInput.id.toString == source.boxId,
      "pull inputs do not match their records")
    val spend = ZcUserTransactions.pull(ctx, vault, vaultInput, source, sourceInput, height.toLong)
    signSelfFunded(ctx, wallet, spend.inputs, spend.outputs, feeTo, ZcSeriesTransactions.reward(spend), minerFee, height, KindPull,
      Set(vault.boxId, source.boxId), burn = spend.burn)
  }

  /** Mints `req`'s wrap receipt as the transaction's ONLY input, keeping `mintFee - minerFee`. */
  def mintWrap(ctx: BlockchainContext, wallet: NodeWallet, req: ZcWrapRequest, input: InputUTXO, owner: Contract,
               feeTo: Contract, minerFee: Long, height: Int): ZcBatchTx = {
    require(input.id.toString == req.boxId, "wrap request input does not match its id")
    val spend = ZcUserTransactions.mintWrap(req, input, owner)
    signSelfFunded(ctx, wallet, spend.inputs, spend.outputs, feeTo, req.mintFee, minerFee, height, KindMintWrap,
      Set(req.boxId))
  }

  /** Refreshes an aged wrap vault as the transaction's ONLY input, keeping its bounty less `minerFee`. */
  def refreshWrapVault(ctx: BlockchainContext, wallet: NodeWallet, vault: ZcWrapVault, input: InputUTXO,
                       feeTo: Contract, minerFee: Long, height: Int): ZcBatchTx = {
    require(input.id.toString == vault.boxId, "wrap vault input does not match its id")
    require(refreshable(input.input.getCreationHeight.toLong, height.toLong), "wrap vault is not old enough to refresh")
    val (successor, bounty) = refreshed(ctx, input, Seq.empty, MinBox, height)
    require(bounty > 0L, "wrap vault pays no refresh bounty")
    signSelfFunded(ctx, wallet, Seq(input.withCtxVar(9.toByte, int(0))), Seq(successor), feeTo, bounty, minerFee,
      height, KindWrapRefresh, Set(vault.boxId))
  }
}
