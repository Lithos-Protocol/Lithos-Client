package transactions.batching.lithosdex

import api.LDPoolIndex
import configs.NodeContext
import lithosdex.v2.{LD2Deployment, LD2PublicGate, LD2Scripts, LD2Swaps}
import org.ergoplatform.appkit.{BlockchainContext, NetworkType}
import org.slf4j.LoggerFactory
import play.api.Configuration
import transactions.batching.arb.{ArbPoolEntry, LithosDexV2ArbPool}

import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap
import scala.util.Try

/**
 * LithosDex V2 pools at their public tier, for a broadcast: every proven full-range pool and position, with the data inputs
 * that show a block is not a Lithos one. Lithos blocks refuse these swaps and settle V2 through [[LD2ArbSource]] instead.
 */
@Singleton
class LD2PublicPools @Inject()(node: NodeContext, config: Configuration, index: LDPoolIndex) {

  private val log = LoggerFactory.getLogger(getClass)
  private val scripts = Try(LD2ArbSource.configuredScripts(config, node.getNetwork)).toOption.flatten
  private val hubIds = Try(LD2ArbSource.configuredHubIds(config, node.getNetwork)).toOption.flatten

  /** The pools `wanted` keeps, by NFT, for a swap in the block at `height`. Empty when V2 is off or cannot be read. */
  def at(ctx: BlockchainContext, height: Int, wanted: LD2Swaps.Pool => Boolean = _ => true): Map[String, ArbPoolEntry] =
    scripts.fold(Map.empty[String, ArbPoolEntry]) { s =>
      Try {
        val api = node.getNodeApi
        val hub = hubIds.flatMap(index.v2Hub(ctx, s, _).get).toVector
        val pools = (hub ++ index.v2FullRanges(ctx, s).get._1 ++ index.v2Positions(ctx, s).get._1)
          .groupBy(_.id.toString).values.map(_.head).filter(wanted).toVector
        if (pools.isEmpty) Map.empty[String, ArbPoolEntry]
        else {
          val singleton = index.v2Singleton(ctx, s).get.getOrElse(throw new IllegalStateException("no settlement singleton"))
          val emission = index.v2Emission(ctx, s).get.getOrElse(throw new IllegalStateException("no emission box"))
          val gate = LD2PublicGate.load(api, ctx, emission, singleton.input, s.protocol.gate.ergoTreeHex).get
          val boxes = api.boxesWithPoolByIds(pools.map(_.input.id.toString).distinct).get.map(b => b.boxId -> b).toMap
          pools.flatMap(p => boxes.get(p.input.id.toString).map(b => p.id.toString -> ArbPoolEntry(LithosDexV2ArbPool(p, gate, height), b))).toMap
        }
      }.recover { case ex =>
        log.warn(s"Public V2 pools are unavailable: ${ex.getMessage}")
        Map.empty[String, ArbPoolEntry]
      }.get
    }
}

object LD2PublicPools {
  private val byNetwork = TrieMap.empty[NetworkType, Set[String]]

  /** The two trees every LithosDex V2 pool and position of `network`'s deployment sits at. */
  def trees(network: NetworkType): Set[String] = byNetwork.getOrElseUpdate(network,
    LD2Deployment.settlementNft(network).fold(Set.empty[String]) { nft =>
      val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, nft))
      Set(scripts.fullRange.guard.ergoTreeHex, scripts.cl.guard.ergoTreeHex)
    })
}
