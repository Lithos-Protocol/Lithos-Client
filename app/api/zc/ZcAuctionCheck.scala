package api.zc

import api.LDPoolIndex
import configs.{ArbConfig, BatchingConfig, CandidateSourceConfig, LithosDexBatchingConfig, NodeContext, SigmaFiBatchingConfig}
import node.model.{NodeAsset, NodeBox, NodeRegisters}
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.slf4j.LoggerFactory
import play.api.Configuration
import sigmafi.zc.{ZcContracts, ZcKind}
import transactions.batching.arb.{ArbDiscovery, ArbIndex, ArbPool, ArbPoolEntry}
import transactions.batching.lithosdex.{LD2PublicPools, LDDeployments}
import transactions.batching.sigmafi.zc._
import transactions.batching.tracking.{PoolDeployment, TrackedPools}

import java.util.concurrent.atomic.AtomicReference
import javax.inject.{Inject, Singleton}
import scala.util.{Failure, Success, Try}

/**
 * Whether batchers could buy a loan's collateral if it defaulted: whether [[ZcDirectSale]] would, in one transaction through the
 * pools as they stand, at the lowest price the loan's maturity auction reaches. False for collateral no pool trades, a trade that needs
 * two pools which cannot share a transaction, and collateral that its pools would not pay the debt for.
 */
@Singleton
class ZcAuctionCheck(node: NodeContext, tracked: () => Option[TrackedPools], v2: BlockchainContext => Map[String, ArbPoolEntry],
                     ergoDex: BatchingConfig, denied: Set[String], minGain: Long, minLegProceeds: Long) {

  @Inject def this(node: NodeContext, pools: LDPoolIndex, publicPools: LD2PublicPools, config: Configuration) =
    this(node, () => pools.trackedPools(), ctx => publicPools.at(ctx, ctx.getHeight + 1), BatchingConfig(config, CandidateSourceConfig.ErgoDex),
      BatchingConfig(config, CandidateSourceConfig.ErgoDex).deniedPools ++ LithosDexBatchingConfig(config).batching.deniedPools,
      Math.addExact(SigmaFiBatchingConfig(config).collateralArb.minProfitNanoErg, Parameters.MinFee), ArbConfig(config).zcMinLegProceedsNanoErg)

  private val logger = LoggerFactory.getLogger("ZcAuctionCheck")
  private val index = new AtomicReference[Option[ArbIndex]](None)
  /** The V2 pools read last, by the block they were read at. */
  private val public = new AtomicReference[(String, Map[String, ArbPool])]("" -> Map.empty)

  /** Whether the collateral of `bond` would sell, true when its rule never puts it up for sale. None when the pools cannot be read. */
  def sells(ctx: BlockchainContext, bond: ZcBondTerms): Option[Boolean] =
    ZcRules.liquidationOf(bond, lastBlock(bond), None) match {
      case Right(_: ZcOnSale) => Try(pools(ctx).map { case (header, here) =>
        def bought(venues: Map[String, ArbPool]): Boolean = ZcDirectSale.best(ZcAuctionCheck.NoBook, Seq("" -> ZcAuctionCheck.live(bond)), venues,
          _ => Some(node.getNodeWallet.contract), lastBlock(bond).toInt, minGain, minLegProceeds, Set.empty).isDefined
        // V2 pools cost the node several reads, so they are asked only where the others do not settle it
        bought(here) || { val more = publicAt(ctx, header); more.nonEmpty && bought(here ++ more) }
      }) match {
        case Success(answer) => answer
        case Failure(ex) =>
          logger.warn(s"Could not check whether collateral would sell: ${ex.getMessage}")
          None
      }
      case _ => Some(true)
    }

  private def lastBlock(bond: ZcBondTerms): Long = bond.maturity + ZcPricing.AuctionBlocks - 1L

  private def publicAt(ctx: BlockchainContext, header: String): Map[String, ArbPool] = {
    val held = public.get
    if (held._1 == header) held._2
    else {
      val read = v2(ctx).collect { case (nft, e) if !denied.contains(nft.toLowerCase) => nft -> e.pool }
      public.set(header -> read)
      read
    }
  }

  /** Every pool the client tracks, with the block they are of. */
  private def pools(ctx: BlockchainContext): Option[(String, Map[String, ArbPool])] = tracked().map { state =>
    // One build reads only a few LithosDex vaults for the first time, so it is repeated while that finds more
    def build(left: Int): ArbIndex = {
      val before = index.get
      val next = ArbDiscovery.index(ctx, state, before, ergoDex, denied, {
        case PoolDeployment.LithosDexNative(c) => LDDeployments.vaultStands(node.getNodeApi, c)
        case PoolDeployment.LithosDexToken(c) => LDDeployments.vaultStands(node.getNodeApi, c)
        case _ => true
      })
      index.set(Some(next))
      def seen(i: ArbIndex) = i.vaults.size + i.missingVaults.size
      if (left > 0 && seen(next) > before.fold(0)(seen)) build(left - 1) else next
    }
    val found = index.get.filter(_.headerId == state.headerId).getOrElse(build(ZcAuctionCheck.MaxVaultRounds))
    found.headerId -> found.parsed.map { case (nft, e) => nft -> e.pool }
  }
}

object ZcAuctionCheck {

  /** Most times the pools are read again for LithosDex vaults not seen before. */
  final val MaxVaultRounds = 8

  /** What a quote says when the pools would not take the collateral, and when they could not be read. */
  final val MayNotSell = "This collateral may not sell at auction"
  final val Unchecked = "Could not check whether this collateral would sell at auction"

  private val NoBook: ZcBook = ZcBook.seeded(0, "", Seq.empty, Seq.empty, cut = false)

  /** `bond` as the live box a fill would make, for pricing alone: no such box exists. */
  private def live(bond: ZcBondTerms): ZcBond = {
    val unit = NodeAsset("00" * 32, 2L)
    val box = NodeBox("00" * 32, "00" * 32, Math.addExact(bond.collateralErg, bond.feeReserve), 0, bond.start.toInt, "",
      unit +: bond.collateral, NodeRegisters.empty)
    ZcBond(box, ZcContracts.script(ZcKind.Bond, Some(bond.market)), bond.market,
      Vector(bond.repayment, bond.principalErg, 0L, bond.maturity, bond.start, 0L, 0L) ++ bond.payload, Seq.empty, "", bond.liqHash,
      bond.feeReserve, bond.start, bond.maturity)
  }
}
