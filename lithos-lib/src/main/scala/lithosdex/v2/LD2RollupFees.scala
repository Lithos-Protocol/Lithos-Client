package lithosdex.v2

import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoType, ErgoValue, Parameters, UnsignedTransaction}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaIntType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/** Native and token revenue held for the Lithos rollup, with no producer withdrawal path. */
object LD2RollupFees {

  /** Tag a settlement receipt with the originating pool, venue or group input. */
  def receipt(guard: Contract, origin: ErgoId, nanoErg: Long, tokenId: ErgoId, tokens: Long): Vector[UTXO] =
    if (nanoErg == 0L && tokens == 0L) Vector.empty
    else Vector(UTXO(guard, math.max(Parameters.MinFee, nanoErg),
      if (tokens == 0L) Seq.empty else Seq(Token(tokenId, tokens)), Seq(bytes(origin.getBytes))))

  /** Holding occupies slot 0, so the first fee input in a top-up occupies slot 1. */
  def sweepInput(input: InputUTXO): InputUTXO =
    bind(input, 0.toByte, 1)

  /**
   * Merge a denomination, or atomically sell it across prepared venue spends. Their ERG delta increases
   * the fee successor. The separate Holding top-up can spend that successor in this or a later block.
   */
  def convert(ctx: BlockchainContext,
              fees: Vector[InputUTXO],
              venues: Vector[(InputUTXO, UTXO)],
              genesis: Seq[InputUTXO],
              change: Address): UnsignedTransaction = {
    require(fees.nonEmpty && genesis.size == 3, "Fee conversion requires escrow inputs and Lithos genesis data")
    val guard = fees.head.contract
    val assets = fees.flatMap(_.tokens)
    require(fees.forall(box => box.contract == guard && box.tokens.size <= 1) &&
      assets.map(_.id).distinct.size <= 1, "Fee inputs must share one guard and denomination")
    require(venues.isEmpty || assets.nonEmpty, "Selling fee assets requires a token balance")
    val proceeds = venues.foldLeft(BigInt(0)) { case (sum, (input, output)) => sum + input.value - output.value }
    require(venues.isEmpty || proceeds > 0, "Fee conversion must receive ERG")
    val newValue = fees.foldLeft(proceeds)((sum, box) => sum + box.value)
    require(newValue.isValidLong, "Fee conversion exceeds the ERG amount range")

    val rest = if (venues.nonEmpty) Seq.empty else assets.headOption.toSeq.map { token =>
      val total = assets.foldLeft(0L)((sum, asset) => Math.addExact(sum, asset.amount))
      Token(token.id, total)
    }
    val successor = UTXO(guard, newValue.toLong, rest).setCreationHeight(ctx.getHeight)
    val slots = Colls.fromArray(venues.indices.map(index => index -> index).toArray)
    val slotType = ErgoType.pairType(scalaIntType, scalaIntType)
    val feeInputs = fees.zipWithIndex.map { case (fee, index) =>
      val bound = bind(fee, 1.toByte, venues.size)
      if (index != 0) bound else bound
        .withCtxVar(2, ErgoValue.of(venues.size))
        .withCtxVar(5, ErgoValue.of(2))
        .withCtxVar(6, ErgoValue.of(slots, slotType))
        .withCtxVar(7, bytes(assets.headOption.fold(Array.emptyByteArray)(_.id.getBytes)))
    }
    TxBuilder(ctx)
      .setInputs((venues.map(_._1) ++ feeInputs): _*)
      .setOutputs((venues.map(_._2.setCreationHeight(ctx.getHeight)) :+ successor): _*)
      .setDataInputs(genesis: _*)
      .buildTx(0L, change)
  }

  private def bind(input: InputUTXO, op: Byte, coordinator: Int): InputUTXO =
    input.withCtxVar(0, ErgoValue.of(op))
      .withCtxVar(1, ErgoValue.of(coordinator))
      .withCtxVar(3, ErgoValue.of(0))
      .withCtxVar(4, ErgoValue.of(1))

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
}
