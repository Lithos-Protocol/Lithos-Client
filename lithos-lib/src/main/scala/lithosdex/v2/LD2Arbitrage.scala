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
 * The V1 venue occupies slot 0 and the single V2 position occupies slot 1. All net venue
 * proceeds settle against that position. Its LP rebate enters pending fees in the proceeds
 * asset. The complementary surplus goes to rollup fee custody.
 */
object LD2Arbitrage {

  /** One V2 position lot participating in an atomic close (with `genesis` set on `OpenArb` closes). */
  final case class Lot(position: LD2Swaps.Pool,
                       quantity: Long,
                       genesis: Option[LD2Swaps.GenesisProof] = None)

  /** Unsigned atomic close transaction along with the producer's verified net reward amount and asset flag. */
  final case class Built(tx: UnsignedTransaction, minerReward: Long, ergReward: Boolean)

  /** Exact-output lot in a V2-only settlement. A LIT seller receives ERG. */
  final case class GroupLot(position: LD2Swaps.Pool,
                            soldLit: Boolean,
                            quantity: Long,
                            genesis: Option[LD2Swaps.GenesisProof] = None)

  /** Signed transaction inputs are planned in the same order as these settled lots. */
  final case class GroupLeg(lot: GroupLot, base: Long, priorBase: Long, rebate: Long, producerReward: Long)

  final case class GroupQuote(legs: Vector[GroupLeg], totals: Vector[Long], rewardErg: Long, rewardLit: Long)

  /** Quote exact curve proceeds and attribute each surplus unit to pools receiving that asset. */
  def quoteGroup(lots: Vector[GroupLot]): Try[GroupQuote] = Try {
    require(lots.size >= 2 && lots.size <= LD2Contracts.MaxGroupMembers, "Invalid V2 settlement group size")
    require(lots.map(_.position.input.id).distinct.size == lots.size, "A position can supply one lot")
    require(lots.map(_.position.tokenY).distinct.size == 1, "Group positions must trade the same pair")
    val familyPins = lots.map(_.position.groupPins.drop(6 * 32))
    require(familyPins.distinct.size == 1, "Pools are outside the same settlement group")

    val curves = lots.map { lot =>
      require(lot.quantity > 0L && lot.position.rebateBps >= 0L && lot.position.rebateBps <= LDHelpers.FEE_DENOM,
        "Invalid group lot or rebate")
      val base = lot.position.reserves.swapFor(lot.quantity, xIn = lot.soldLit,
        feeNum = lot.position.policy(1), externalFeeBps = 0L)
        .getOrElse(throw new IllegalArgumentException("Position cannot sell the lot")).amountIn
      lot -> base
    }
    val (litSales, ergSales) = curves.partition(_._1.soldLit)
    require(litSales.nonEmpty && ergSales.nonEmpty, "Group requires opposing pool lots")
    val baseErg = litSales.foldLeft(BigInt(0)) { case (sum, (_, base)) => sum + base }
    val baseLit = ergSales.foldLeft(BigInt(0)) { case (sum, (_, base)) => sum + base }
    val surplusErg = ergSales.foldLeft(-baseErg) { case (sum, (lot, _)) => sum + lot.quantity }
    val surplusLit = litSales.foldLeft(-baseLit) { case (sum, (lot, _)) => sum + lot.quantity }
    require(surplusErg >= 0 && surplusLit >= 0 && (surplusErg > 0 || surplusLit > 0),
      "Group proceeds do not cover both curves and a surplus")
    val totals = Vector(baseErg, baseLit, surplusErg, surplusLit).map { amount =>
      require(amount.isValidLong, "Group accounting exceeds a raw asset amount")
      amount.toLong
    }

    var priorErg = 0L
    var priorLit = 0L
    var rewardErg = 0L
    var rewardLit = 0L
    val settled = curves.map { case (lot, base) =>
      val prior = if (lot.soldLit) priorErg else priorLit
      val total = if (lot.soldLit) baseErg else baseLit
      val available = if (lot.soldLit) surplusErg else surplusLit
      val next = prior + base
      val share = available * next / total - available * prior / total
      val reward = (share * (LDHelpers.FEE_DENOM - lot.position.rebateBps) / LDHelpers.FEE_DENOM).toLong
      if (lot.soldLit) {
        priorErg = next
        rewardErg += reward
      } else {
        priorLit = next
        rewardLit += reward
      }
      GroupLeg(lot, base, prior, share.toLong - reward, reward)
    }
    GroupQuote(settled, totals, rewardErg, rewardLit)
  }

  /**
   * Build a zero-inventory, fee-less close across V2 pools for candidate execution.
   * Funding precedes pool inputs and the reward may precede pool outputs, so a venue or a
   * reserved pool slot is unnecessary. Every pool successor is selected by its own witness.
   */
  def buildGroup(ctx: BlockchainContext,
                 preHeader: PreHeader,
                 height: Int,
                 lots: Vector[GroupLot],
                 data: Seq[InputUTXO],
                 funding: Seq[InputUTXO],
                 producer: Contract,
                 change: Address): Try[UnsignedTransaction] = Try {
    val quote = quoteGroup(lots).get
    val producerInput = funding.indexWhere(_.contract == producer)
    require(producerInput >= 0, "A producer input must authorize the group")
    val coordinator = funding.size
    val pool = lots.head.position
    val reward = LD2RollupFees.receipt(pool.rollupFee, pool.input.id, quote.rewardErg, pool.tokenY, quote.rewardLit)
    val roster = quote.legs.indices.map(index => (funding.size + index, reward.size + index)).toVector
    val closePlans = quote.legs.zipWithIndex.map { case (leg, index) =>
      val lot = leg.lot
      val terms = Vector(if (lot.soldLit) 1L else 0L, lot.quantity, leg.base, lot.position.rebateBps, leg.priorBase)
      val isCoordinator = index == 0
      val witness = LD2Swaps.GroupWitness(coordinator, index, terms,
        if (isCoordinator) Some(quote.totals) else None, producerInput)
      lot.position.close(height, producer, roster(index)._2, if (isCoordinator) roster else Vector.empty,
        payout = 0, lot.quantity, lot.soldLit, leg.base, leg.rebate, lot.genesis, group = Some(witness)).get
    }

    TxBuilder(ctx)
      .setInputs((funding ++ closePlans.map(_.input)): _*)
      .setOutputs((reward ++ closePlans.map(_.successor)): _*)
      .setDataInputs(data: _*)
      .setPreHeader(preHeader)
      .buildTx(0L, change)
  }

  /**
   * Assemble an unsigned `ArbAndClose` / `OpenArb` transaction for `lots` against the legacy V1 `venue`.
   *
   * @param ctx       child-height Appkit context aligned to the confirmed parent state root
   * @param preHeader explicit child pre-header at `height`
   * @param height    candidate block height being closed
   * @param venue     authenticated V1 LithosDex ERG/LIT pool input (must occupy slot 0)
   * @param deployment expected V1 deployment contracts for `venue`
   * @param lots      one V2 position with a positive raw lot size in the sold asset
   * @param soldLit   true when V2 positions sell LIT for ERG proceeds; false when selling ERG for LIT
   * @param data      genesis data inputs `[beacon, emissionConfig, holding]` when opening via `OpenArb`
   * @param funding   confirmed wallet inputs including at least one input at `producer`'s script
   * @param producer  designated producer script authorizing the close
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
    require(lots.size == 1 && lots.head.quantity > 0L, "Select exactly one nonempty position lot")
    require(
      venue.contract == deployment.liquidityPool &&
      venue.tokens.size == 3 &&
      venue.tokens.head == Token(deployment.poolNFT, 1L) &&
      venue.tokens(2).id == deployment.provToken,
      "Venue must match the authenticated LithosDex deployment"
    )
    require(funding.exists(_.contract == producer), "A producer-owned input must authorize the close")

    val lot = lots.head
    val legacyVenue = LDLiquidityPool(venue)
    require(lot.position.tokenY == legacyVenue.tokenY, "Venue and position must trade the same asset")
    val venuePlan = legacySwap(venue, lot.quantity, ergIn = !soldLit)
    val netProceeds = venuePlan.outputAmount
    val baseProceeds = lot.position.reserves
      .swapFor(lot.quantity, xIn = soldLit, feeNum = lot.position.policy(1), externalFeeBps = 0L)
      .getOrElse(throw new IllegalArgumentException("Position cannot sell its lot"))
      .amountIn
    val surplus = netProceeds - baseProceeds
    require(surplus >= 0L, "Venue proceeds cannot cover the position's base curve payout")

    val totalMinerReward = (BigInt(surplus) * (LDHelpers.FEE_DENOM - lot.position.rebateBps) / LDHelpers.FEE_DENOM).toLong
    val lpRebate = surplus - totalMinerReward

    // Output layout: [venue, closed position, optional rollup receipt, optional wallet change].
    val minerPayoutOutIdx = 2
    val closePlan = lot.position.close(
      height = height,
      producer = producer,
      successor = 1,
      members = Vector(1 -> 1),
      payout = minerPayoutOutIdx,
      lot = lot.quantity,
      ergProceeds = soldLit,
      base = baseProceeds,
      rebate = lpRebate,
      genesis = lot.genesis
    ).get

    val receipt = LD2RollupFees.receipt(lot.position.rollupFee, venue.id, if (soldLit) totalMinerReward else 0L,
      legacyVenue.tokenY, if (soldLit) 0L else totalMinerReward)
    val allInputs = Seq(venuePlan.input, closePlan.input) ++ funding
    val allOutputs = Seq(venuePlan.successor, closePlan.successor) ++ receipt

    val unsignedTx = TxBuilder(ctx)
      .setInputs(allInputs: _*)
      .setOutputs(allOutputs: _*)
      .setDataInputs(data: _*)
      .setPreHeader(preHeader)
      .buildTx(0L, change)

    Built(unsignedTx, totalMinerReward, soldLit)
  }

  /** Prepare an authenticated V1 swap occupying input and output 0 in a composed transaction. */
  def legacySwap(venue: InputUTXO, amountIn: Long, ergIn: Boolean): LD2Swaps.Plan = {
    val legacy = LDLiquidityPool(venue)
    val quote = legacy.simSwap(amountIn, ergIn)
    require(quote.isExecutable && quote.amountOut > 0L, "Venue cannot supply proceeds")
    val state = legacy.afterSwap(quote)
    val output = venue.toUTXO
      .setValue(Math.addExact(state.reservesX, state.pendingX))
      .setTokens(venue.tokens(0), Token(legacy.tokenY, Math.addExact(state.reservesY, state.pendingY)), venue.tokens(2))
      .withRegNum(6, ErgoValue.of(Colls.fromArray(Array(state.pendingX, state.pendingY)), scalaLongType))
      .withRegNum(7, ErgoValue.of(state.accX.bigInteger))
      .withRegNum(8, ErgoValue.of(state.accY.bigInteger))
    LD2Swaps.Plan(venue.withCtxVar(0.toByte, ErgoValue.of(LDHelpers.POOL_SWAP)), output, quote.amountOut)
  }
}
