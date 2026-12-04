package lithosdex.v2

import lithosdex.contracts.LDContracts
import lithosdex.{LDHelpers, LDLiquidityPool}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Atomic protected-session close builder (`LD2_ArbClose`, Op 3) against one authenticated legacy
 * V1 LithosDex ERG/LIT venue.
 *
 * The legacy V1 pool occupies input 0 and output 0; one to eight V2 positions (hub and/or CL)
 * sorted lexicographically by position token ID occupy slots `1 .. N`. Proceeds are apportioned
 * across members using exact cumulative-prefix flooring, each member's LP rebate is credited into
 * its pending fees in the proceeds asset, and the producer pays only the native miner fee (deducted
 * once from ERG proceeds when selling LIT, or sponsored directly by the producer when selling ERG).
 */
object LD2Arbitrage {

  /** One V2 position lot participating in an atomic close (with `genesis` set on `OpenArb` closes). */
  final case class Lot(position: LD2Swaps.Pool,
                       quantity: Long,
                       genesis: Option[LD2Swaps.GenesisProof] = None)

  /** Unsigned atomic close transaction along with the producer's verified net reward amount and asset flag. */
  final case class Built(tx: UnsignedTransaction, minerReward: Long, ergReward: Boolean)

  private val MaxLotsPerClose: Int = 8

  /**
   * Assemble an unsigned `ArbAndClose` / `OpenArb` transaction for `lots` against the legacy V1 `venue`.
   *
   * @param ctx       child-height Appkit context aligned to the confirmed parent state root
   * @param preHeader explicit child pre-header at `height`
   * @param height    candidate block height being closed
   * @param venue     authenticated V1 LithosDex ERG/LIT pool input (must occupy slot 0)
   * @param deployment expected V1 deployment contracts for `venue`
   * @param lots      1..8 distinct V2 positions and positive raw lot sizes in the sold asset
   * @param soldLit   true when V2 positions sell LIT for ERG proceeds; false when selling ERG for LIT
   * @param data      genesis data inputs `[beacon, emissionConfig, holding]` when opening via `OpenArb`
   * @param funding   confirmed wallet inputs including at least one input at `producer`'s script
   * @param producer  designated producer script authorizing the close and receiving `minerReward`
   * @param change    change address for leftover funding ERG/tokens
   */
  def build(ctx: BlockchainContext,
            preHeader: PreHeader,
            height: Int,
            venue: InputUTXO,
            deployment: LDContracts,
            lots: Seq[Lot],
            soldLit: Boolean,
            data: Seq[InputUTXO],
            funding: Seq[InputUTXO],
            producer: Contract,
            change: Address): Try[Built] = Try {
    require(
      lots.nonEmpty && lots.size <= MaxLotsPerClose && lots.forall(_.quantity > 0L),
      "Select one to eight nonempty position lots"
    )
    require(
      venue.contract == deployment.liquidityPool &&
      venue.tokens.size == 3 &&
      venue.tokens.head == Token(deployment.poolNFT, 1L) &&
      venue.tokens(2).id == deployment.provToken,
      "Venue must match the authenticated LithosDex deployment"
    )
    require(funding.exists(_.contract == producer), "A producer-owned input must authorize the close")

    // Canonical lexicographical ordering by 32-byte position token ID fixes remainder unit attribution.
    val orderedLots = lots.toVector.sortBy(_.position.input.tokens.head.id.toString)
    require(
      orderedLots.map(_.position.input.tokens.head.id).distinct.size == orderedLots.size,
      "Duplicate position identity"
    )

    val legacyVenue = LDLiquidityPool(venue)
    require(orderedLots.forall(_.position.tokenY == legacyVenue.tokenY), "Venue and positions must trade the same asset")

    // Price the combined lot once against the V1 venue so depth is never double-counted across members.
    val totalLotQuantity = orderedLots.foldLeft(0L)((sum, lot) => Math.addExact(sum, lot.quantity))
    val venueSwap        = legacyVenue.simSwap(totalLotQuantity, ergIn = !soldLit)
    require(venueSwap.isExecutable && venueSwap.amountOut > 0L, "Venue cannot supply proceeds")

    val venueAfterState = legacyVenue.afterSwap(venueSwap)
    val venueSuccessorBox = venue.toUTXO
      .setValue(Math.addExact(venueAfterState.reservesX, venueAfterState.pendingX))
      .setTokens(
        venue.tokens(0),
        Token(legacyVenue.tokenY, Math.addExact(venueAfterState.reservesY, venueAfterState.pendingY)),
        venue.tokens(2)
      )
      .withRegNum(6, ErgoValue.of(Colls.fromArray(Array(venueAfterState.pendingX, venueAfterState.pendingY)), scalaLongType))
      .withRegNum(7, ErgoValue.of(venueAfterState.accX.bigInteger))
      .withRegNum(8, ErgoValue.of(venueAfterState.accY.bigInteger))

    // Deduct the native miner fee once when proceeds are ERG; for LIT proceeds the producer sponsors ERG separately.
    val memberSlotPairs = orderedLots.indices.map(idx => (idx + 1, idx + 1)).toVector
    val netProceeds     = BigInt(venueSwap.amountOut) - (if (soldLit) Parameters.MinFee else 0L)

    var cumulativeLot   = 0L
    var totalMinerReward = 0L
    val settledMembers = orderedLots.map { lot =>
      val prevCumulative = cumulativeLot
      cumulativeLot += lot.quantity

      // Cumulative-prefix difference ensures integer allocations sum exactly to netProceeds.
      val apportionedProceeds =
        (netProceeds * cumulativeLot / totalLotQuantity - netProceeds * prevCumulative / totalLotQuantity).toLong
      val requiredBaseProceeds = lot.position.reserves
        .swapFor(lot.quantity, xIn = soldLit, feeNum = lot.position.policy(1), externalFeeBps = 0L)
        .getOrElse(throw new IllegalArgumentException("Position cannot sell its lot"))
        .amountIn

      val memberSurplus = apportionedProceeds - requiredBaseProceeds
      require(memberSurplus >= 0L, "Venue proceeds cannot cover each position's base curve payout")

      // Floor producer share so rounding dust favors the LP rebate.
      val minerShare =
        (BigInt(memberSurplus) * (LDHelpers.FEE_DENOM - lot.position.rebateBps) / LDHelpers.FEE_DENOM).toLong
      val lpRebate = memberSurplus - minerShare

      totalMinerReward = Math.addExact(totalMinerReward, minerShare)
      (lot, requiredBaseProceeds, lpRebate)
    }

    // Output layout: [0: venueSuccessor, 1..N: closedPositions, (N+1): optionalMinerPayout, feeBox, optionalChange].
    val minerPayoutOutIdx = orderedLots.size + 1
    val minerFeeOutIdx    = if (totalMinerReward > 0L) minerPayoutOutIdx + 1 else minerPayoutOutIdx

    val closePlans = settledMembers.zipWithIndex.map { case ((lot, baseProceeds, lpRebate), memberIdx) =>
      lot.position.close(
        height = height,
        producer = producer,
        successor = memberIdx + 1,
        members = memberSlotPairs,
        payout = minerPayoutOutIdx,
        lot = lot.quantity,
        ergProceeds = soldLit,
        base = baseProceeds,
        rebate = lpRebate,
        genesis = lot.genesis,
        feeOutput = minerFeeOutIdx
      ).get
    }

    val minerPayoutOutputs =
      if (totalMinerReward == 0L) {
        Seq.empty
      } else {
        val payoutErg    = if (soldLit) math.max(Parameters.MinFee, totalMinerReward) else Parameters.MinFee
        val payoutTokens = if (soldLit) Seq.empty else Seq(Token(legacyVenue.tokenY, totalMinerReward))
        val venueTagReg  = ErgoValue.of(Colls.fromArray(venue.id.getBytes), scalaByteType)
        Seq(UTXO(producer, payoutErg, payoutTokens, Seq(venueTagReg)))
      }

    val legacyVenueInput = venue.withCtxVar(0.toByte, ErgoValue.of(LDHelpers.POOL_SWAP))
    val allInputs        = (legacyVenueInput +: closePlans.map(_.input)) ++ funding
    val allOutputs       = (venueSuccessorBox +: closePlans.map(_.successor)) ++ minerPayoutOutputs

    val unsignedTx = TxBuilder(ctx)
      .setInputs(allInputs: _*)
      .setOutputs(allOutputs: _*)
      .setDataInputs(data: _*)
      .setPreHeader(preHeader)
      .buildTx(Parameters.MinFee, change)

    Built(unsignedTx, totalMinerReward, soldLit)
  }
}
