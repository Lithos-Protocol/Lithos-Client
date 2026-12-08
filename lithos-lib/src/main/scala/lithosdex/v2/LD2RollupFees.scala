package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Builders for `LD2_RollupFeeBox` (`LD2Scripts.Compiled.rollupFeeBox`), which holds only ERG:
 *  - Op 0 (`Settle`): fee boxes sweep into the genesis Holding at `INPUTS(0)` / `OUTPUTS(0)`.
 *  - Op 1 (`Merge`): fee boxes consolidate into one successor.
 * A settlement pays the rollup's tokens into fee auctions ([[LD2FeeAuctions]]) instead.
 */
object LD2RollupFees {

  final val OpSettle: Byte = 0
  final val OpMerge: Byte  = 1

  /** An ERG-only rollup fee box output holding `nanoErg`, optionally tagged in R4. */
  def output(guard: Contract, nanoErg: Long, tag: Option[ErgoId] = None): UTXO =
    UTXO(
      contract = guard,
      value = math.max(Parameters.MinFee, nanoErg),
      tokens = Seq.empty,
      registers = tag.map(id => bytes(id.getBytes)).toSeq
    )

  /**
   * A settlement's rollup outputs: one fee auction per token, each holding the minimum box value,
   * paid from `nanoErg` while it lasts, and the rest in one ERG-only fee box. A rest below the
   * minimum joins the first auction, which keeps every auction under twice the minimum. When
   * `nanoErg` cannot cover the auctions, the transaction's funding pays the difference.
   *
   * @param auctions each token paid to the rollup with the terms the settlement logic pins on it
   */
  def settlementOutputs(scripts: LD2Scripts.Compiled, nanoErg: Long, auctions: Seq[(Token, Seq[Long])]): Seq[UTXO] = {
    val held = auctions.filter(_._1.amount > 0L)
    if (held.isEmpty) {
      if (nanoErg > 0L) Seq(output(scripts.rollupFeeBox, nanoErg)) else Seq.empty
    } else {
      val rest = nanoErg - Math.multiplyExact(held.size.toLong, Parameters.MinFee)
      val auctionBoxes = held.zipWithIndex.map { case ((token, terms), index) =>
        val joined = if (index == 0 && rest > 0L && rest < Parameters.MinFee) rest else 0L
        LD2FeeAuctions.output(scripts, token, terms, Parameters.MinFee + joined)
      }
      if (rest >= Parameters.MinFee) output(scripts.rollupFeeBox, rest) +: auctionBoxes else auctionBoxes
    }
  }

  /**
   * Bind a fee box for Op 0 (`Settle`) inside a Holding top-up transaction.
   *
   * Holding occupies slot 0, so the first fee input sits at `firstFeeIdx` (default 1), with
   * `[beacon, config]` at data input indices `beaconDataIdx` (0) and `configDataIdx` (1).
   */
  def settleInput(input: InputUTXO,
                  firstFeeIdx: Int = 1,
                  beaconDataIdx: Int = 0,
                  configDataIdx: Int = 1): InputUTXO =
    input
      .withCtxVar(0.toByte, ErgoValue.of(OpSettle))
      .withCtxVar(1.toByte, ErgoValue.of(firstFeeIdx))
      .withCtxVar(3.toByte, ErgoValue.of(beaconDataIdx))
      .withCtxVar(4.toByte, ErgoValue.of(configDataIdx))

  /**
   * Candidate-only Op 1 (`Merge`): consolidate ERG-only fee boxes into a single fee box successor
   * with zero miner fee. `LD2_RollupFeeBox` requires every input to be a fee box and one output.
   */
  def merge(ctx: BlockchainContext,
            fees: Vector[InputUTXO],
            beacon: InputUTXO,
            config: InputUTXO,
            holding: InputUTXO,
            change: Address): UnsignedTransaction = {
    require(fees.size >= 2, "Merging rollup fee boxes requires at least two fee inputs")
    val guard = fees.head.contract
    require(fees.forall(box => box.contract == guard && box.tokens.isEmpty),
      "Fee inputs must share one guard and hold no token")

    val totalErg = fees.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
    val successor = UTXO(guard, totalErg, Seq.empty).setCreationHeight(ctx.getHeight)

    val feeInputs = fees.zipWithIndex.map { case (fee, index) =>
      val base = fee
        .withCtxVar(0.toByte, ErgoValue.of(OpMerge))
        .withCtxVar(1.toByte, ErgoValue.of(0))
      if (index != 0) base
      else base
        .withCtxVar(2.toByte, ErgoValue.of(0))
        .withCtxVar(3.toByte, ErgoValue.of(0))
        .withCtxVar(4.toByte, ErgoValue.of(1))
        .withCtxVar(5.toByte, ErgoValue.of(2))
    }

    TxBuilder(ctx)
      .setInputs(feeInputs: _*)
      .setDataInputs(beacon, config, holding)
      .setOutputs(successor)
      .buildTx(0L, change)
  }

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
}

/**
 * Builders for `LD2_FeeAuction` (`LD2Scripts.Compiled.feeAuction`): the Dutch auctions a settlement
 * makes of the rollup's tokens, and the batch buy that pays their price into one ERG-only fee box.
 */
object LD2FeeAuctions {

  /** A live auction: its box, the one token on sale and its terms. */
  final case class Auction(input: InputUTXO, token: Token, terms: Seq[Long]) {
    def opening: Long = terms(0)
    def startHeight: Long = terms(1)

    /** The price at `height`, or None before the block after its start. */
    def priceAt(height: Int): Option[BigInt] = LD2Settlement.auctionPrice(terms, height)

    /** What buying it costs at `height`: its price plus its own ERG, which also returns to the rollup. */
    def costAt(height: Int): Option[BigInt] = priceAt(height).map(_ + input.value)

    /** Has it reached its floor, where it costs only its own ERG? */
    def atFloor(height: Int): Boolean = priceAt(height).contains(BigInt(0))
  }

  /** A fee auction output holding `token`, `nanoErg` and the pinned `terms`. */
  def output(scripts: LD2Scripts.Compiled, token: Token, terms: Seq[Long], nanoErg: Long): UTXO =
    UTXO(scripts.feeAuction, nanoErg, Seq(token), Seq(ErgoValue.of(Colls.fromArray(terms.toArray), scalaLongType)))

  /** Maximum halving period accepted when parsing auctions (~4 years of blocks, prevents 2 * halving Long overflow). */
  final val MaxHalvingBlocks: Long = 1000000L

  /** Parse an auction box, requiring well-formed terms and exactly one token. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): scala.util.Try[Auction] = scala.util.Try {
    require(input.contract == scripts.feeAuction, "Not a fee auction")
    require(input.tokens.size == 1, "A fee auction holds one token")
    val terms = input.parseCollReg[Long](0).toVector
    require(
      terms.size == 4 &&
        terms(0) >= 0L &&
        terms(1) >= 0L &&
        terms(2) >= 1L &&
        terms(2) <= MaxHalvingBlocks &&
        terms(3) >= 0L &&
        terms(3) <= 25L,
      "Fee auction terms are malformed"
    )
    Auction(input, input.tokens.head, terms)
  }

  /** Aggregate tokens by token ID so multi-auction outputs or burns never carry duplicate token IDs. */
  def mergeTokens(tokens: Seq[Token]): Vector[Token] =
    tokens
      .groupBy(_.id)
      .toVector
      .sortBy(_._1.toString)
      .map { case (id, ts) => Token(id, ts.map(_.amount).foldLeft(0L)(Math.addExact)) }

  /**
   * Bind `auctions` for one batch buy: the first is the coordinator and declares the payout at
   * `payoutIdx`. Returns the inputs in order, to be placed first in the transaction, or at
   * `firstInputIdx` onwards when other inputs precede them.
   */
  def buyInputs(auctions: Seq[Auction], payoutIdx: Int, firstInputIdx: Int = 0): Seq[InputUTXO] =
    auctions.zipWithIndex.map { case (auction, index) =>
      val bound = auction.input.withCtxVar(0.toByte, ErgoValue.of(firstInputIdx))
      if (index == 0) bound.withCtxVar(1.toByte, ErgoValue.of(payoutIdx)) else bound
    }

  /** The ERG-only payout a batch buy owes at `height`, tagged with the coordinator's ID. */
  def payout(scripts: LD2Scripts.Compiled, auctions: Seq[Auction], height: Int): UTXO = {
    require(auctions.nonEmpty, "A buy takes at least one auction")
    val owed = auctions.map(a => a.costAt(height).getOrElse(
      throw new IllegalArgumentException(s"Auction ${a.input.id} cannot be bought before height ${a.startHeight + 1}"))).sum
    require(owed.isValidLong, s"Auction payout overflows Long: $owed")
    LD2RollupFees.output(scripts.rollupFeeBox, owed.toLong, Some(auctions.head.input.id))
  }

  /**
   * A standalone batch buy: the auctions, then `funding`; the payout at output 0 and every bought
   * token to `recipient`, or burned when `burn` is set (floor sweeps of worthless tokens).
   */
  def buy(ctx: BlockchainContext,
          scripts: LD2Scripts.Compiled,
          auctions: Seq[Auction],
          funding: Seq[InputUTXO],
          recipient: Address,
          fee: Long,
          burn: Boolean = false): UnsignedTransaction = {
    val height = ctx.getHeight
    val payoutBox = payout(scripts, auctions, height).setCreationHeight(height)
    val tokens = mergeTokens(auctions.map(_.token))
    val delivered = if (burn || tokens.isEmpty) Seq.empty else Seq(UTXO(Contract.fromAddress(recipient), Parameters.MinFee, tokens))
    TxBuilder(ctx)
      .setInputs((buyInputs(auctions, payoutIdx = 0) ++ funding): _*)
      .setOutputs((payoutBox +: delivered): _*)
      .buildTx(fee, recipient, if (burn) tokens else Seq.empty)
  }
}
