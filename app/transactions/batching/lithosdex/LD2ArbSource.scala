package transactions.batching.lithosdex

import akka.actor.ActorRef
import configs.NodeContext
import lfsm.LFSMHelpers
import lithosdex.{LDHelpers, LDLiquidityPool}
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2Contracts, LD2Swaps}
import node.MutationConversions._
import node.model.{MempoolOptions, Paging, SortDirection}
import org.ergoplatform.appkit.{Address, BlockchainContext, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import stratum.CollateralData
import transactions.candidate.{CandidateBudget, CandidateBundle}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.InputUTXO

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/** Opt-in candidate path for the canonical ERG/LIT hub and the authenticated V1 ERG/LIT venue. */
final class LD2ArbSource private[lithosdex](node: NodeContext, walletRef: ActorRef, hub: LD2Contracts.Hub, legacy: LDContracts,
                                 configNft: ErgoId, budget: CandidateBudget, minMinerReward: Long) {
  private final case class Prepared(parent: String, context: BlockchainContext, position: LD2Swaps.Pool,
                                    venue: InputUTXO, emissionConfig: InputUTXO)
  private val logger = LoggerFactory.getLogger(getClass)
  private val proofs = new LD2ParentProofs(node.getNodeApi)
  private val preparing = new AtomicBoolean(false)
  @volatile private var ready: Option[Prepared] = None
  private var cached: Option[(String, String, CandidateBundle)] = None

  /** This is the worker's preparation path. Collection reads only the latest matching snapshot. */
  def prepare(parent: String)(implicit worker: ExecutionContext): Future[Unit] = {
    if (parent.nonEmpty && !ready.exists(_.parent == parent) && preparing.compareAndSet(false, true)) Future {
      try {
        val api = node.getNodeApi
        def confirmed(id: ErgoId) = {
          val found = api.unspentBoxesByTokenId(id.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly).get
          require(found.size == 1, s"Expected one confirmed ERG/LIT deployment box holding $id")
          found.head.box
        }
        Try(node.getClient.execute { ctx =>
          require(LD2CandidateContext.parentId(ctx) == parent, "Appkit loaded a different candidate parent")
          val box = confirmed(hub.poolNft)
          require(LDDeployments.verifyV2Hub(box, hub), "V2 hub guard does not match the configured deployment")
          require(LDDeployments.checkVault(api, hub.vaultNft.toString, hub.feeVault.ergoTreeHex) == LDDeployments.VaultCheck.Standing,
            "V2 hub has no authenticated standing vault")
          val live = LD2Swaps.hub(box.toInputUTXO(ctx), hub).get
          val venue = confirmed(legacy.poolNFT).toInputUTXO(ctx)
          require(venue.contract == legacy.liquidityPool, "Legacy venue guard changed")
          val config = confirmed(configNft).toInputUTXO(ctx)
          proofs.fetch(parent, Seq(live.input.id.toString)).get
          require(api.info().get.bestFullHeaderId.contains(parent), "Candidate parent changed during preparation")
          Prepared(parent, ctx, live, venue, config)
        }) match {
          case Success(snapshot) => ready = Some(snapshot)
          case Failure(ex) => logger.warn(s"V2 arbitrage preparation skipped at $parent: ${ex.getMessage}")
        }
      } finally preparing.set(false)
    } else Future.successful(())
  }

  /** Offer one protected close. If another admitted DEX transaction spent either parent, leave it in place. */
  def build(parent: String, height: Int, genesis: CollateralData, basis: Seq[CandidateBundle], until: Deadline)
           (implicit ec: ExecutionContext): Option[CandidateBundle] = {
    val spent = basis.iterator.flatMap(_.members.iterator.flatMap(_.inputIds)).toSet
    for {
      state <- ready.filter(r => r.parent == parent && r.position.session.head < height &&
        !spent(r.position.input.id.toString) && !spent(r.venue.id.toString))
      beacon <- genesis.beaconOutput
      holding <- genesis.holdingOutput
      if until.hasTimeLeft()
      result <- cached.collect {
        case (`parent`, id, bundle) if id == genesis.txId && !bundle.members.exists(_.inputIds.exists(spent)) => bundle
      }.orElse {
        Try {
          val producer = node.getNodeWallet
          val data = Seq(beacon, state.emissionConfig, holding)
          val genesisProof = LD2CandidateArbitrage.proveOpening(parent, Vector(state.position), proofs, 0, 1, 2).get.head
          val venue = LDLiquidityPool(state.venue)
          // Geometric lot sizes choose a bounded, deterministic improvement over the hub's exact base cost.
          val maxLot = math.min(state.position.reserves.realY - 1L, venue.reservesY)
          val offers = (1 to 20).iterator.takeWhile(_ => until.hasTimeLeft()).map(i => maxLot >> i).filter(_ > 0L)
            .flatMap { quantity =>
              val net = venue.simSwap(quantity, ergIn = false).amountOut - Parameters.MinFee
              state.position.reserves.swapFor(quantity, xIn = true, state.position.policy(1), 0L).map { base =>
                val surplus = net - base.amountIn
                val miner = BigInt(surplus) * (LDHelpers.FEE_DENOM - state.position.rebateBps) / LDHelpers.FEE_DENOM
                (quantity, miner)
              }
            }.filter(_._2 >= minMinerReward).toVector.sortBy { case (q, profit) => (-profit, q) }
          offers.headOption.filter(_ => until.hasTimeLeft()).flatMap { case (quantity, _) =>
            val child = LD2CandidateContext.child(state.context, height, Address.create(genesis.lenderAddress).getPublicKeyGE)
            val wallet = EngineFunding(walletRef, math.max(1L, until.timeLeft.toMillis).milliseconds, ec)
            val allocation = wallet.reserveCoveringConfirmed(Parameters.MinFee, Some(producer.contract.ergoTreeHex))
            try {
              require(!allocation.inputs.exists(box => spent(box.id.toString)), "The candidate already spends the producer input")
              val selected = Vector(LD2Arbitrage.Lot(state.position, quantity, Some(genesisProof)))
              val built = LD2CandidateArbitrage.fit(selected, until, until, budget) { lots =>
                val tx = LD2Arbitrage.build(child.context, child.preHeader, height, state.venue, legacy, lots,
                  soldLit = true, data, allocation.inputs, producer.contract, producer.p2pk).get
                producer.sign(tx.tx)
              }
              built.filter(_ => until.hasTimeLeft()).flatMap { bundle =>
                allocation.holdForCandidate(until.timeLeft)
                cached = Some((parent, genesis.txId, bundle))
                Some(bundle).filter(_ => until.hasTimeLeft())
              }
            } finally allocation.release()
          }
        }.recover { case ex =>
          logger.warn(s"V2 arbitrage omitted at height $height: ${ex.getMessage}")
          None
        }.get
      }
    } yield result
  }
}

object LD2ArbSource {
  /** Without deployment IDs the existing mining paths have no V2 source or extra node work. */
  def configured(config: Configuration, node: NodeContext, wallet: ActorRef, budget: CandidateBudget): Option[LD2ArbSource] =
    configuredHub(config, node).map { hub =>
      val network = node.getNetwork
      new LD2ArbSource(node, wallet, hub, legacyVenue(network), LFSMHelpers.getEmConfigNft(network),
        budget, 2L * Parameters.MinFee)
    }

  def configuredHub(config: Configuration, node: NodeContext): Option[LD2Contracts.Hub] =
    config.getOptional[String]("batching.arb.lithosdexV2.poolNft").map { poolId =>
      val network = node.getNetwork
      new LD2Contracts.Hub(ErgoId.create(poolId), ErgoId.create(config.get[String]("batching.arb.lithosdexV2.vaultNft")),
        ErgoId.create(config.get[String]("batching.arb.lithosdexV2.provisionToken")), LDHelpers.getTokenY(network),
        network, Some(protection(network)))
    }

  def protection(network: org.ergoplatform.appkit.NetworkType): LD2Contracts.ProtectedConfig = {
    val legacy = legacyVenue(network)
    val gate = lfsm.contracts.CollateralContract.mkEmissionGateContract(network)
    LD2Contracts.ProtectedConfig(LFSMHelpers.getEmConfigNft(network), LFSMHelpers.getCollatToken(network),
      gate, legacy.poolNFT, legacy.liquidityPool)
  }

  private def legacyVenue(network: org.ergoplatform.appkit.NetworkType): LDContracts =
    LDContracts(LDHelpers.getPoolNFT(network), LDHelpers.getVaultNFT(network), LDHelpers.getProvToken(network), network)
}
