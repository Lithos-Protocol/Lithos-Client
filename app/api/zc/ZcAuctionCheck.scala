package api.zc

import api.LDPoolIndex
import configs.{BatchingConfig, CandidateSourceConfig, LithosDexBatchingConfig, NodeContext}
import org.ergoplatform.appkit.BlockchainContext
import org.slf4j.LoggerFactory
import play.api.Configuration
import sigmafi.zc.ZcContracts
import transactions.batching.arb.{ArbAsset, ArbDiscovery, ArbIndex, ArbPool, ArbPoolEntry, SigmaUsdArbPool}
import transactions.batching.lithosdex.{LD2PublicPools, LDDeployments}
import transactions.batching.sigmafi.zc._
import transactions.batching.tracking.{PoolDeployment, TrackedPools}

import java.util.concurrent.atomic.AtomicReference
import javax.inject.{Inject, Singleton}
import scala.util.{Failure, Success, Try}

/**
 * What the market says of SigUSD, which every contract counts as $1: the ERG and the cents in its largest ERG pool, and the SigmaUSD
 * bank's reserve and the cents it owes, when the client tracks it.
 */
final case class ZcSigUsd(poolErg: Long, poolCents: Long, bank: Option[(Long, Long)] = None) {

  /** How far the pool prices SigUSD from an oracle's dollar of `rate` nanoERG, in basis points: 700 is 7% above. */
  def premiumBps(rate: Long): Option[Long] = if (poolCents <= 0L || rate <= 0L) None
    else Some((BigInt(poolErg) * 100 * 10000 / (BigInt(poolCents) * rate) - 10000).toLong)

  /** What the bank's ERG covers of the SigUSD it owes at `rate`, in basis points. */
  def bankBps(rate: Long): Option[Long] = bank.filter { case (_, owed) => owed > 0L && rate > 0L }.map { case (reserve, owed) =>
    (BigInt(reserve) * 100 * 10000 / (BigInt(owed) * rate)).min(BigInt(Long.MaxValue)).toLong }
}

/**
 * What the pools this client tracks say about a loan before anyone signs it: whether its collateral would sell if it defaulted
 * ([[ZcAuctionRule]]), and how SigUSD stands.
 */
@Singleton
class ZcAuctionCheck(node: NodeContext, tracked: () => Option[TrackedPools], v2: BlockchainContext => Map[String, ArbPoolEntry],
                     ergoDex: BatchingConfig, denied: Set[String]) {

  @Inject def this(node: NodeContext, pools: LDPoolIndex, publicPools: LD2PublicPools, config: Configuration) =
    this(node, () => pools.trackedPools(), ctx => publicPools.at(ctx, ctx.getHeight + 1), BatchingConfig(config, CandidateSourceConfig.ErgoDex),
      BatchingConfig(config, CandidateSourceConfig.ErgoDex).deniedPools ++ LithosDexBatchingConfig(config).batching.deniedPools)

  private val logger = LoggerFactory.getLogger("ZcAuctionCheck")
  private val index = new AtomicReference[Option[ArbIndex]](None)
  /** The V2 pools read last, by the block they were read at. */
  private val public = new AtomicReference[(String, Map[String, ArbPool])]("" -> Map.empty)

  /** Whether the collateral of `bond` would sell, true when a default puts nothing up for sale. None when the pools cannot be read. */
  def sells(ctx: BlockchainContext, bond: ZcBondTerms): Option[Boolean] =
    if (!ZcRules.needsBuyer(bond)) Some(true)
    else read("whether collateral would sell")(pools(ctx).map { case (header, here) =>
      // V2 pools cost the node several reads, so they are asked only where the others do not settle it
      new ZcAuctionRule(here.values).sells(bond) || {
        val more = publicAt(ctx, header)
        more.nonEmpty && new ZcAuctionRule(here.values ++ more.values).sells(bond)
      }
    })

  /** How SigUSD stands, or None when the pools cannot be read or none trades it for ERG. */
  def sigUsd(ctx: BlockchainContext): Option[ZcSigUsd] = read("how SigUSD stands")(pools(ctx).flatMap { case (_, here) =>
    val bank = here.valuesIterator.collectFirst { case b: SigmaUsdArbPool => (b.bank.reserve, b.bank.scCirc) }
    here.valuesIterator.filter(p => ZcDirectSale.isVenue(p) && p.x.isErg && p.y == ArbAsset.token(ZcContracts.SigUsdId) && !p.isInstanceOf[SigmaUsdArbPool])
      .map(p => (ZcCollateralArb.poolReserve(p, xSide = true).toLong, ZcCollateralArb.poolReserve(p, xSide = false).toLong))
      .reduceOption((a, b) => if (BigInt(b._1) * b._2 > BigInt(a._1) * a._2) b else a).map { case (erg, cents) => ZcSigUsd(erg, cents, bank) }
  })

  private def read[A](what: String)(f: => Option[A]): Option[A] = Try(f) match {
    case Success(answer) => answer
    case Failure(ex) =>
      logger.warn(s"Could not check $what: ${ex.getMessage}")
      None
  }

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
}
