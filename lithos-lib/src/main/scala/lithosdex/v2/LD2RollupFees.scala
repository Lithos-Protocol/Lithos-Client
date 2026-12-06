package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.appkit.scalaapi.scalaByteType
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Builders for `LD2_RollupFeeBox` (`LD2Scripts.Compiled.rollupFeeBox`):
 *  - Op 0 (`Settle`): ERG-only fee boxes sweep into the genesis Holding at `INPUTS(0)` / `OUTPUTS(0)`.
 *  - Op 1 (`Merge`): fee boxes holding ERG and at most one common token consolidate into one successor.
 *  - Op 2 (`Release`): spent beside a settlement batch so `LD2_SettlementLogic` sells tokens or burns spam.
 */
object LD2RollupFees {

  final val OpSettle: Byte  = 0
  final val OpMerge: Byte   = 1
  final val OpRelease: Byte = 2

  /** Create a rollup fee box output holding `nanoErg` and `tokens`, optionally tagged in R4. */
  def output(guard: Contract,
             nanoErg: Long,
             tokens: Seq[Token] = Seq.empty,
             tag: Option[ErgoId] = None): UTXO =
    UTXO(
      contract = guard,
      value = math.max(Parameters.MinFee, nanoErg),
      tokens = tokens.filter(_.amount > 0L),
      registers = tag.map(id => bytes(id.getBytes)).toSeq
    )

  /**
   * Fee box outputs holding `nanoErg` and `tokens`, one token ID per box so Merge can take each.
   *
   * Token boxes hold the minimum value, paid from `nanoErg` while it lasts. The rest goes to an
   * ERG-only box that Settle can pay into the Holding, unless it is below the minimum, when it
   * joins the first token box. When `nanoErg` cannot cover the token boxes, the transaction's
   * funding pays the difference.
   */
  def outputs(guard: Contract, nanoErg: Long, tokens: Seq[Token]): Seq[UTXO] = {
    val held = tokens.filter(_.amount > 0L)
    if (held.isEmpty) {
      if (nanoErg > 0L) Seq(output(guard, nanoErg)) else Seq.empty
    } else {
      val rest = nanoErg - Math.multiplyExact(held.size.toLong, Parameters.MinFee)
      val tokenBoxes = held.zipWithIndex.map { case (token, index) =>
        val joined = if (index == 0 && rest > 0L && rest < Parameters.MinFee) rest else 0L
        output(guard, Parameters.MinFee + joined, Seq(token))
      }
      if (rest >= Parameters.MinFee) output(guard, rest) +: tokenBoxes else tokenBoxes
    }
  }

  /**
   * Bind an ERG-only fee box for Op 0 (`Settle`) inside a Holding top-up transaction.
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

  /** Bind a fee box for Op 2 (`Release`) beside the settlement singleton at `singletonInputIdx`. */
  def releaseInput(input: InputUTXO, singletonInputIdx: Int = 0): InputUTXO =
    input
      .withCtxVar(0.toByte, ErgoValue.of(OpRelease))
      .withCtxVar(1.toByte, ErgoValue.of(singletonInputIdx))

  /**
   * Candidate-only Op 1 (`Merge`): consolidate fee boxes holding ERG and at most one common token
   * into a single fee box successor with zero miner fee.
   *
   * `LD2_RollupFeeBox` requires `feeInputs.size == INPUTS.size && OUTPUTS.size == 1 && nextFee.value == valueIn`.
   */
  def merge(ctx: BlockchainContext,
            fees: Vector[InputUTXO],
            beacon: InputUTXO,
            config: InputUTXO,
            holding: InputUTXO,
            change: Address): UnsignedTransaction = {
    require(fees.size >= 2, "Merging rollup fee boxes requires at least two fee inputs")
    val guard = fees.head.contract
    require(fees.forall(box => box.contract == guard && box.tokens.size <= 1),
      "Fee inputs must share one guard and hold at most one token each")
    val tokenIds = fees.flatMap(_.tokens.map(_.id)).distinct
    require(tokenIds.size <= 1, "Merged fee inputs may carry at most one common token")

    val totalErg = fees.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
    val mergedToken = tokenIds.headOption.map { tid =>
      val total = fees.flatMap(_.tokens).foldLeft(0L)((sum, t) => Math.addExact(sum, t.amount))
      Token(tid, total)
    }
    val commonIdBytes = tokenIds.headOption.fold(Array.emptyByteArray)(_.getBytes)
    val successor = UTXO(guard, totalErg, mergedToken.toSeq).setCreationHeight(ctx.getHeight)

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
        .withCtxVar(7.toByte, bytes(commonIdBytes))
    }

    TxBuilder(ctx)
      .setInputs(feeInputs: _*)
      .setDataInputs(beacon, config, holding)
      .setOutputs(successor)
      .buildTx(0L, change)
  }

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
}
