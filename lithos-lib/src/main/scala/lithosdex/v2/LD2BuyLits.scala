package lithosdex.v2

import org.ergoplatform.appkit.ErgoValue
import org.ergoplatform.appkit.scalaapi.scalaByteType
import sigma.Colls
import sigma.serialization.ErgoTreeSerializer
import work.lithos.mutations.{Contract, InputUTXO, UTXO}

import scala.util.Try

/**
 * The producer's `LD2_BuyLit` boxes. A settlement batch holding ERG-only orders or an external
 * order makes one for the block's producer, holding the buy-LIT parameter per such order. An ERG/LIT
 * batch later spends them as ERG sellers of their value less [[LD2Settlement.BuyLitKeepErg]], and the
 * boxes naming one producer share one payout of LIT to that producer, tagged with the first box's ID.
 */
object LD2BuyLits {

  /** A live box: its input and the producer script its payout carries, as R4's exact bytes. */
  final case class BuyLitBox(input: InputUTXO, producerBytes: Array[Byte]) {
    def producerHex: String = org.bouncycastle.util.encoders.Hex.toHexString(producerBytes)

    /** ERG the box sells into the batch. */
    def sells: Long = input.value - LD2Settlement.BuyLitKeepErg

    /** The producer as a contract, for the payout box. */
    def producer: Contract = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(producerBytes))
  }

  /**
   * Parse a live box under `scripts.buyLit`. A box with tokens, extra registers, ERG at or under
   * what it keeps, or producer bytes that do not reserialize exactly is refused, since no batch this
   * client builds could pay it.
   */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[BuyLitBox] = Try {
    require(input.contract == scripts.buyLit && input.tokens.isEmpty && input.registers.size == 1,
      "Invalid LD2_BuyLit box")
    require(input.value > LD2Settlement.BuyLitKeepErg, "LD2_BuyLit box holds nothing to sell")
    val producerBytes = input.parseCollReg[Byte](0)
    val box = BuyLitBox(input, producerBytes)
    require(java.util.Arrays.equals(box.producer.propBytes, producerBytes), "LD2_BuyLit producer script does not reserialize")
    box
  }

  /** The box a batch makes for `producer`: `count` times the effective buy-LIT parameter, no token. */
  def made(scripts: LD2Scripts.Compiled, producer: Contract, count: Long, params: LD2Settlement.Params): UTXO = {
    val unit = params.effectiveBuyLitErg
    require(count > 0L && unit > 0L, "Cannot build an LD2_BuyLit box when buy-LIT is disabled or count is zero")
    UTXO(scripts.buyLit, Math.multiplyExact(count, unit), Seq.empty,
      Seq(ErgoValue.of(Colls.fromArray(producer.propBytes), scalaByteType)))
  }

  /** Boxes grouped by producer, groups and members in input order: each group's head coordinates. */
  def groups(boxes: Seq[BuyLitBox]): Vector[Vector[BuyLitBox]] = {
    val order = boxes.map(_.producerHex).distinct
    order.map(key => boxes.filter(_.producerHex == key).toVector).toVector
  }

  /**
   * Is a group's LIT at the batch's uniform rate, `owed` for `groupErg`, within `buyLitLimitBps` of
   * the best previous-block ERG/LIT quote for that ERG, as the logic requires?
   */
  def withinLimit(params: LD2Settlement.Params, ergLit: Seq[LD2Settlement.Entry], groupErg: BigInt, owed: BigInt): Boolean = {
    val best = ergLit.map(_.quote(groupErg, sellsX = true)).foldLeft(BigInt(0))(_ max _)
    owed * 10000 >= best * (10000 - params.buyLitLimitBps)
  }
}
