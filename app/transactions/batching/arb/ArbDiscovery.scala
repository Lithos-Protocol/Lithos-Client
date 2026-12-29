package transactions.batching.arb

import configs.BatchingConfig
import node.MutationConversions._
import node.model.NodeBox
import org.ergoplatform.appkit.BlockchainContext
import transactions.batching.ergodex.ErgoDexPool
import transactions.batching.mew.MewPool
import transactions.batching.tracking.{PoolDeployment, TrackedBox, TrackedPools}
import utils.BoxMinimum

import scala.util.Try

/**
 * A pool as discovery read it: its state, and the confirmed box that holds it. `read` takes another box as this
 * pool's state only when it carries this pool's NFT first and sits at this pool's tree, so a box a batcher
 * created is recognised as the pool's successor and nothing else is.
 */
final case class ArbPoolEntry(pool: ArbPool, box: NodeBox) {
  def nft: String = pool.nft

  /** `candidate` as this pool's state, or None when it is not this pool's box or does not parse as one. */
  def read(ctx: BlockchainContext, candidate: NodeBox): Option[ArbPool] =
    if (!candidate.ergoTree.equalsIgnoreCase(box.ergoTree)) None
    else Try(pool match {
      case p: SigmaUsdArbPool =>
        if (candidate.assets.lift(2).exists(_.tokenId == p.holder))
          SigmaUsdArbPool.read(candidate, p.oracle).find(_.sc == p.sc)
        else None
      case _ if !candidate.assets.headOption.exists(_.tokenId == nft) => None
      case _: ErgoDexArbPool => ErgoDexPool.parse(candidate).map(ErgoDexArbPool)
      case _: MewArbPool => MewPool.parse(candidate).map(MewArbPool)
      case p: LithosDexArbPool => Some(LithosDexArbPool(candidate.toInputUTXO(ctx), p.contracts))
      case p: LithosDexT2TArbPool => Some(LithosDexT2TArbPool(candidate.toInputUTXO(ctx), p.contracts))
      case p: LithosDexV2ArbPool => p.at(candidate.toInputUTXO(ctx))
      case p: ErgoDexClArbPool => ErgoDexClArbPool.read(candidate, p.config)
    }).toOption.flatten.filter(_.boxId == candidate.boxId)
}

/**
 * What discovery found as of block `headerId` at `height`: every pool some route passes through, by NFT, and the
 * routes. Valid for blocks built on that block alone. `cut` says the route cap left some routes out, and
 * `positionsCut` that the CL position cap left some positions out. `parsed` holds every pool that qualified, routed
 * or not, and `vaults` the LithosDex vault NFTs read as standing, so the next block re-reads neither for a pool whose
 * box did not move.
 */
final case class ArbIndex(height: Int, pools: Map[String, ArbPoolEntry], routes: Vector[ArbRoute],
                          cut: Boolean = false, headerId: String = "",
                          parsed: Map[String, ArbPoolEntry] = Map.empty, vaults: Set[String] = Set.empty,
                          positionsCut: Boolean = false, missingVaults: Map[String, Long] = Map.empty)

/**
 * Builds arb's pool index from the tracked pools: ErgoDEX native and token pools less denied ones and those
 * whose box is older than `maxPoolAgeBlocks`, MewFinance pools, which no route passes through, LithosDex pools of both kinds whose vault stands, ErgoDEX CL positions
 * under the tracked config box while it lists the pinned swap script, and both sides of the SigmaUSD bank priced at the
 * tracked oracle box. CL positions and the bank are read again every time, since their config and oracle move without
 * them. LithosDex V2 pools come from the protected source, which authenticates them. Nothing is scanned; the only node
 * reads are a LithosDex vault seen for the first time.
 */
object ArbDiscovery {

  /** Most routes held; past it the longest are left out, and discovery says so. */
  final val MaxRoutes = 20000

  /**
   * Most CL positions read; past it those holding the least ERG are left out, and discovery says so. Anyone can open a
   * position, so this bounds what a flood of them costs each build.
   */
  final val MaxPositions = 64

  /** Most vaults read for the first time in one build; a pool whose vault waits is left out until a later one. */
  final val MaxVaultReads = 4

  /** How long a LithosDex vault confirmed missing/invalid is skipped before being checked again. */
  final val MissingVaultTtlMs: Long = 600000L

  /** Bound on remembered missing vaults so spam cannot grow the negative cache without limit. */
  final val MaxMissingVaults: Int = 2048

  /**
   * The index for blocks built on `tracked`. A pool whose box `previous` parsed keeps that state, and the routes
   * are enumerated again only when the set of pools changed. `vaultStands` reads whether a LithosDex
   * deployment's vault stands; an answer of true is kept, a confirmed false is cached for [[MissingVaultTtlMs]],
   * and a failed read leaves that pool out this time without caching.
   *
   * @param v2      authenticated LithosDex V2 pools to add, as of `tracked`'s block
   * @param rebated the pools a protected V2 close settles between, paying their LPs. A route of two such pools is left
   *                to that close
   */
  def index(ctx: BlockchainContext, tracked: TrackedPools, previous: Option[ArbIndex], ergoDex: BatchingConfig,
            denied: Set[String], vaultStands: PoolDeployment => Boolean,
            nowMs: Long = System.currentTimeMillis(), v2: Seq[ArbPoolEntry] = Seq.empty,
            rebated: Set[String] = Set.empty): ArbIndex = {
    val known = previous.map(_.parsed).getOrElse(Map.empty[String, ArbPoolEntry])
    var vaults = previous.map(_.vaults).getOrElse(Set.empty[String])
    var missingVaults = previous.map(_.missingVaults.filter(_._2 > nowMs)).getOrElse(Map.empty[String, Long])
    var vaultReads = 0

    // A vault already read as standing costs nothing; a confirmed missing one waits out its TTL;
    // a new one is read while this build has reads left, with transient RPC failures left uncached.
    def standing(deployment: PoolDeployment): Boolean = vaultOf(deployment).forall { vault =>
      if (vaults.contains(vault)) true
      else if (missingVaults.get(vault).exists(_ > nowMs)) false
      else if (vaultReads >= MaxVaultReads) false
      else {
        vaultReads += 1
        Try(vaultStands(deployment)) match {
          case scala.util.Success(true) =>
            vaults += vault
            missingVaults -= vault
            true
          case scala.util.Success(false) =>
            if (missingVaults.size >= MaxMissingVaults) {
              missingVaults = missingVaults.toVector.sortBy(_._2).drop(missingVaults.size - MaxMissingVaults + 1).toMap
            }
            missingVaults += vault -> (nowMs + MissingVaultTtlMs)
            false
          case scala.util.Failure(_) => false
        }
      }
    }

    // Prioritize higher-ERG boxes so low-value fake pool dust cannot consume vault reads ahead of real pools.
    val qualifying = tracked.pools.filter { t =>
      !denied.contains(t.nft.toLowerCase) && (t.deployment match {
        case PoolDeployment.ErgoDexNative | PoolDeployment.ErgoDexToken =>
          tracked.height - t.inclusionHeight <= ergoDex.maxPoolAgeBlocks
        case PoolDeployment.SigmaUsdOracle | PoolDeployment.ErgoDexClConfig => false
        case _ => true
      })
    }.toVector.sortBy(t => (-t.box.value, t.nft))
    val oracle = tracked.pools.find(_.deployment == PoolDeployment.SigmaUsdOracle).map(_.box)
    val (positions, others) = qualifying.partition(_.deployment == PoolDeployment.ErgoDexCl)
    val kept = positions.sortBy(t => (-t.box.value, t.nft)).take(MaxPositions)
    lazy val config = tracked.pools.find(_.deployment == PoolDeployment.ErgoDexClConfig)
      .flatMap(t => ClConfig.read(ctx, t.box, BoxMinimum.perByte(ctx)))
    val parsed = (others.flatMap { t =>
      if (t.deployment == PoolDeployment.SigmaUsdBank)
        oracle.toSeq.flatMap(o => SigmaUsdArbPool.read(t.box, o)).map(ArbPoolEntry(_, t.box))
      else known.get(t.nft).filter(_.box.boxId == t.boxId).orElse(if (!standing(t.deployment)) None else entry(ctx, t)).toSeq
    } ++ kept.flatMap(t => config.flatMap(c => ErgoDexClArbPool.read(t.box, c)).map(ArbPoolEntry(_, t.box))) ++
      v2.filterNot(e => denied.contains(e.nft.toLowerCase)))
      .map(e => e.nft -> e).toMap
    val positionsCut = positions.size > kept.size

    previous.filter(p => p.parsed.keySet == parsed.keySet) match {
      case Some(p) =>
        ArbIndex(tracked.height, p.pools.keysIterator.map(nft => nft -> parsed(nft)).toMap, p.routes, p.cut,
          tracked.headerId, parsed, vaults, positionsCut, missingVaults)
      case None =>
        routed(tracked.height, parsed.values.toSeq, rebated)
          .copy(headerId = tracked.headerId, parsed = parsed, vaults = vaults, positionsCut = positionsCut,
            missingVaults = missingVaults)
    }
  }

  /** `pools` reduced to those some route passes through, with the routes. An NFT two pools claim is left out. */
  def index(height: Int, pools: Seq[ArbPoolEntry]): ArbIndex = routed(height, pools, Set.empty)

  /** The index of `pools` without the two-leg routes between `rebated` ones. */
  private def routed(height: Int, pools: Seq[ArbPoolEntry], rebated: Set[String]): ArbIndex = {
    val distinct = pools.groupBy(_.nft).collect { case (_, Seq(only)) => only }.toVector.sortBy(e => (e.pool.kind.label, e.nft))
    val (found, cut) = ArbRoutes.enumerate(distinct.map(_.pool).filter(_.cycled), MaxRoutes)
    val routes = if (rebated.isEmpty) found else found.filterNot(r => r.hops.size == 2 && r.pools.subsetOf(rebated))
    val used = routes.iterator.flatMap(_.pools).toSet
    ArbIndex(height, distinct.filter(e => used.contains(e.nft)).map(e => e.nft -> e).toMap, routes, cut)
  }

  /** The pool a tracked box holds, or None when its box does not read as one. */
  private def entry(ctx: BlockchainContext, tracked: TrackedBox): Option[ArbPoolEntry] = Try {
    val box = tracked.box
    val pool: Option[ArbPool] = tracked.deployment match {
      case PoolDeployment.ErgoDexNative | PoolDeployment.ErgoDexToken => ErgoDexPool.parse(box).map(ErgoDexArbPool)
      case PoolDeployment.Mew => MewPool.parse(box).map(MewArbPool)
      case PoolDeployment.LithosDexNative(c) => Some(LithosDexArbPool(box.toInputUTXO(ctx), c))
      case PoolDeployment.LithosDexToken(c) => Some(LithosDexT2TArbPool(box.toInputUTXO(ctx), c))
      case PoolDeployment.ErgoDexCl | PoolDeployment.ErgoDexClConfig | PoolDeployment.SigmaUsdBank |
           PoolDeployment.SigmaUsdOracle => None
    }
    pool.filter(_.boxId == box.boxId).map(ArbPoolEntry(_, box))
  }.toOption.flatten

  private def vaultOf(deployment: PoolDeployment): Option[String] = deployment match {
    case PoolDeployment.LithosDexNative(c) => Some(c.vaultNFT.toString)
    case PoolDeployment.LithosDexToken(c) => Some(c.vaultNFT.toString)
    case _ => None
  }
}
