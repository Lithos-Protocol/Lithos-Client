package lithosdex.v2

import lithosdex.{LDHelpers, LDLiquidityPool}
import lithosdex.contracts.LDContracts
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/** Build the atomic close against one authenticated legacy LithosDex venue. The producer pays only the fee. */
object LD2Arbitrage {
  final case class Lot(position: LD2Swaps.Pool, quantity: Long, genesis: Option[LD2Swaps.GenesisProof] = None)
  final case class Built(tx: UnsignedTransaction, minerReward: Long, ergReward: Boolean)

  def build(ctx: BlockchainContext, preHeader: PreHeader, height: Int, venue: InputUTXO, deployment: LDContracts,
            lots: Seq[Lot], soldLit: Boolean, data: Seq[InputUTXO], funding: Seq[InputUTXO],
            producer: Contract, change: Address): Try[Built] = Try {
    require(lots.nonEmpty && lots.size <= 8 && lots.forall(_.quantity > 0L), "Select one to eight nonempty position lots")
    require(venue.contract == deployment.liquidityPool && venue.tokens.size == 3 &&
      venue.tokens.head == Token(deployment.poolNFT, 1L) && venue.tokens(2).id == deployment.provToken,
      "Venue must match the authenticated LithosDex deployment")
    require(funding.exists(_.contract == producer), "A producer-owned input must authorize the close")
    val ordered = lots.toVector.sortBy(_.position.input.tokens.head.id.toString)
    require(ordered.map(_.position.input.tokens.head.id).distinct.size == ordered.size, "Duplicate position identity")
    val legacy = LDLiquidityPool(venue)
    require(ordered.forall(_.position.tokenY == legacy.tokenY), "Venue and positions must trade the same asset")
    val quantity = ordered.foldLeft(0L)((sum, lot) => Math.addExact(sum, lot.quantity))
    val swap = legacy.simSwap(quantity, ergIn = !soldLit)
    require(swap.isExecutable && swap.amountOut > 0L, "Venue cannot supply proceeds")
    val venueAfter = legacy.afterSwap(swap)
    val venueOutput = venue.toUTXO.setValue(Math.addExact(venueAfter.reservesX, venueAfter.pendingX))
      .setTokens(venue.tokens(0), Token(legacy.tokenY, Math.addExact(venueAfter.reservesY, venueAfter.pendingY)), venue.tokens(2))
      .withRegNum(6, ErgoValue.of(Colls.fromArray(Array(venueAfter.pendingX, venueAfter.pendingY)), scalaLongType))
      .withRegNum(7, ErgoValue.of(venueAfter.accX.bigInteger)).withRegNum(8, ErgoValue.of(venueAfter.accY.bigInteger))
    val indices = ordered.indices.map(i => (i + 1, i + 1)).toVector
    val proceeds = BigInt(swap.amountOut) - (if (soldLit) Parameters.MinFee else 0L)
    var prefix = 0L
    var minerTotal = 0L
    val allocatedLots = ordered.map { lot =>
      val prev = prefix
      prefix += lot.quantity
      val allocated = (proceeds * prefix / quantity - proceeds * prev / quantity).toLong
      val base = lot.position.reserves.swapFor(lot.quantity, soldLit, lot.position.policy(1), 0L)
        .getOrElse(throw new IllegalArgumentException("Position cannot sell its lot")).amountIn
      val surplus = allocated - base
      require(surplus >= 0L, "Venue proceeds cannot cover each position's base curve payout")
      val miner = (BigInt(surplus) * (LDHelpers.FEE_DENOM - lot.position.rebateBps) / LDHelpers.FEE_DENOM).toLong
      minerTotal = Math.addExact(minerTotal, miner)
      (lot, base, surplus - miner)
    }
    val payoutIndex = ordered.size + 1
    val feeIndex = if (minerTotal > 0) payoutIndex + 1 else payoutIndex
    val plans = allocatedLots.zipWithIndex.map { case ((lot, base, rebate), i) =>
      lot.position.close(height, producer, i + 1, indices, payoutIndex,
        lot.quantity, soldLit, base, rebate, lot.genesis, feeOutput = feeIndex).get
    }
    val minerPayout = if (minerTotal == 0L) Seq.empty else {
      val value = if (soldLit) math.max(Parameters.MinFee, minerTotal) else Parameters.MinFee
      val tokens = if (soldLit) Seq.empty else Seq(Token(legacy.tokenY, minerTotal))
      Seq(UTXO(producer, value, tokens, Seq(ErgoValue.of(Colls.fromArray(venue.id.getBytes), scalaByteType))))
    }
    val legacyInput = venue.withCtxVar(0.toByte, ErgoValue.of(LDHelpers.POOL_SWAP))
    val inputs = (legacyInput +: plans.map(_.input)) ++ funding
    val outputs = (venueOutput +: plans.map(_.successor)) ++ minerPayout
    val tx = TxBuilder(ctx).setInputs(inputs: _*).setOutputs(outputs: _*).setDataInputs(data: _*).setPreHeader(preHeader)
      .buildTx(Parameters.MinFee, change)
    Built(tx, minerTotal, soldLit)
  }
}
