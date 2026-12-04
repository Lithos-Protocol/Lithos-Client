package transactions.batching.lithosdex

import akka.actor.ActorRef
import configs.NodeContext
import lfsm.LFSMHelpers
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2Contracts, LD2Swaps}
import lithosdex.{LDHelpers, LDLiquidityPool}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{Address, BlockchainContext, NetworkType, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import stratum.CollateralData
import transactions.candidate.{CandidateBudget, CandidateBundle}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.InputUTXO

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * Opt-in protected candidate arbitrage source for the canonical V2 ERG/LIT hub against the
 * authenticated legacy V1 ERG/LIT pool venue.
 *
 * Node I/O and AVL+ proof fetching happen asynchronously in [[prepare]] on the arb worker;
 * candidate collection in [[build]] only reads the latest matching prepared snapshot and skips
 * cleanly on stale state, input conflicts with ordinary bundles, or tight deadlines.
 */
final class LD2ArbSource private[lithosdex](node: NodeContext,
                                            walletRef: ActorRef,
                                            hub: LD2Contracts.Hub,
                                            legacy: LDContracts,
                                            configNft: ErgoId,
                                            budget: CandidateBudget,
                                            minMinerReward: Long) {

  private final case class PreparedSnapshot(parentHeaderId: String,
                                            context: BlockchainContext,
                                            hubPool: LD2Swaps.Pool,
                                            legacyVenue: InputUTXO,
                                            emissionConfig: InputUTXO)

  private val logger        = LoggerFactory.getLogger(getClass)
  private val parentProofs  = new LD2ParentProofs(node.getNodeApi)
  private val isPreparing   = new AtomicBoolean(false)

  @volatile private var preparedSnapshot: Option[PreparedSnapshot] = None
  private var cachedBundle: Option[(String, String, CandidateBundle)] = None

  /**
   * Prepare confirmed hub, venue, emission config, and parent UTXO proof for `parent` on `worker`.
   *
   * At most one preparation runs at a time; both the Appkit context header ID and the node tip
   * after proof retrieval must match `parent` before the snapshot is published.
   */
  def prepare(parent: String)(implicit worker: ExecutionContext): Future[Unit] = {
    val alreadyPrepared = preparedSnapshot.exists(_.parentHeaderId == parent)
    if (parent.nonEmpty && !alreadyPrepared && isPreparing.compareAndSet(false, true)) {
      Future {
        try {
          val nodeApi = node.getNodeApi

          def loadConfirmedSingleton(tokenId: ErgoId): NodeBox = {
            val matches = nodeApi
              .unspentBoxesByTokenId(tokenId.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly)
              .get
            require(matches.size == 1, s"Expected one confirmed ERG/LIT deployment box holding $tokenId")
            matches.head.box
          }

          Try(node.getClient.execute { parentCtx =>
            require(LD2CandidateContext.parentId(parentCtx) == parent, "Appkit loaded a different candidate parent")

            val hubBox = loadConfirmedSingleton(hub.poolNft)
            require(LDDeployments.verifyV2Hub(hubBox, hub), "V2 hub guard does not match the configured deployment")
            require(
              LDDeployments.checkVault(nodeApi, hub.vaultNft.toString, hub.feeVault.ergoTreeHex) == LDDeployments.VaultCheck.Standing,
              "V2 hub has no authenticated standing vault"
            )

            val liveHub = LD2Swaps.hub(hubBox.toInputUTXO(parentCtx), hub).get
            val venueBox = loadConfirmedSingleton(legacy.poolNFT).toInputUTXO(parentCtx)
            require(venueBox.contract == legacy.liquidityPool, "Legacy venue guard changed")

            val emissionConfigBox = loadConfirmedSingleton(configNft).toInputUTXO(parentCtx)
            parentProofs.fetch(parent, Seq(liveHub.input.id.toString)).get
            require(nodeApi.info().get.bestFullHeaderId.contains(parent), "Candidate parent changed during preparation")

            PreparedSnapshot(parent, parentCtx, liveHub, venueBox, emissionConfigBox)
          }) match {
            case Success(snapshot) => preparedSnapshot = Some(snapshot)
            case Failure(ex)       => logger.warn(s"V2 arbitrage preparation skipped at $parent: ${ex.getMessage}")
          }
        } finally {
          isPreparing.set(false)
        }
      }
    } else {
      Future.successful(())
    }
  }

  /**
   * Offer at most one protected `OpenArb` close bundle for `(parent, height, genesis)`.
   *
   * Ordinary DEX batcher and arb bundles take precedence: if `basis` already spends either the V2
   * hub or legacy venue input, this method returns `None` without touching the wallet.
   */
  def build(parent: String,
            height: Int,
            genesis: CollateralData,
            basis: Seq[CandidateBundle],
            until: Deadline)
           (implicit ec: ExecutionContext): Option[CandidateBundle] = {
    val spentInputIds = basis.iterator.flatMap(_.members.iterator.flatMap(_.inputIds)).toSet

    for {
      snapshot <- preparedSnapshot.filter { snap =>
        snap.parentHeaderId == parent &&
        snap.hubPool.session.head < height &&
        !spentInputIds(snap.hubPool.input.id.toString) &&
        !spentInputIds(snap.legacyVenue.id.toString)
      }
      beaconBox  <- genesis.beaconOutput
      holdingBox <- genesis.holdingOutput
      if until.hasTimeLeft()
      bundle <- cachedBundle.collect {
        case (`parent`, cachedGenesisTxId, existingBundle)
            if cachedGenesisTxId == genesis.txId &&
               !existingBundle.members.exists(_.inputIds.exists(spentInputIds)) =>
          existingBundle
      }.orElse {
        Try {
          val producerWallet = node.getNodeWallet
          val dataInputs     = Seq(beaconBox, snapshot.emissionConfig, holdingBox)
          val genesisProof   = LD2CandidateArbitrage
            .proveOpening(parent, Vector(snapshot.hubPool), parentProofs, beacon = 0, config = 1, holding = 2)
            .get
            .head

          val legacyPool = LDLiquidityPool(snapshot.legacyVenue)

          // Evaluate a bounded geometric grid of LIT lot sizes (`maxLot / 2^i`, i = 1..20)
          // to deterministically pick the highest miner reward >= minMinerReward.
          val maxLotLit = math.min(snapshot.hubPool.reserves.realY - 1L, legacyPool.reservesY)
          val profitableLots = (1 to 20).iterator
            .takeWhile(_ => until.hasTimeLeft())
            .map(shift => maxLotLit >> shift)
            .filter(_ > 0L)
            .flatMap { lotQuantity =>
              val netVenueErg = legacyPool.simSwap(lotQuantity, ergIn = false).amountOut - Parameters.MinFee
              snapshot.hubPool.reserves
                .swapFor(lotQuantity, xIn = true, feeNum = snapshot.hubPool.policy(1), externalFeeBps = 0L)
                .map { baseQuote =>
                  val surplusErg   = netVenueErg - baseQuote.amountIn
                  val minerShareErg = BigInt(surplusErg) * (LDHelpers.FEE_DENOM - snapshot.hubPool.rebateBps) / LDHelpers.FEE_DENOM
                  (lotQuantity, minerShareErg)
                }
            }
            .filter(_._2 >= minMinerReward)
            .toVector
            .sortBy { case (lotQuantity, minerProfit) => (-minerProfit, lotQuantity) }

          profitableLots.headOption.filter(_ => until.hasTimeLeft()).flatMap { case (selectedLotLit, _) =>
            val lenderPubKey  = Address.create(genesis.lenderAddress).getPublicKeyGE
            val childCtx      = LD2CandidateContext.child(snapshot.context, height, lenderPubKey)
            val fundingWindow = math.max(1L, until.timeLeft.toMillis).milliseconds
            val walletFunding = EngineFunding(walletRef, fundingWindow, ec)

            // Reserve a confirmed input at the exact producer script to satisfy on-chain co-spend authorization.
            val allocation = walletFunding.reserveCoveringConfirmed(
              Parameters.MinFee,
              Some(producerWallet.contract.ergoTreeHex)
            )
            try {
              require(
                !allocation.inputs.exists(box => spentInputIds(box.id.toString)),
                "The candidate already spends the producer input"
              )

              val selectedLot = Vector(LD2Arbitrage.Lot(snapshot.hubPool, selectedLotLit, Some(genesisProof)))
              val fittedBundle = LD2CandidateArbitrage.fit(selectedLot, until, until, budget) { lots =>
                val builtClose = LD2Arbitrage.build(
                  ctx = childCtx.context,
                  preHeader = childCtx.preHeader,
                  height = height,
                  venue = snapshot.legacyVenue,
                  deployment = legacy,
                  lots = lots,
                  soldLit = true,
                  data = dataInputs,
                  funding = allocation.inputs,
                  producer = producerWallet.contract,
                  change = producerWallet.p2pk
                ).get
                producerWallet.sign(builtClose.tx)
              }

              fittedBundle.filter(_ => until.hasTimeLeft()).flatMap { readyBundle =>
                allocation.holdForCandidate(until.timeLeft)
                cachedBundle = Some((parent, genesis.txId, readyBundle))
                Some(readyBundle).filter(_ => until.hasTimeLeft())
              }
            } finally {
              allocation.release()
            }
          }
        }.recover { case ex =>
          logger.warn(s"V2 arbitrage omitted at height $height: ${ex.getMessage}")
          None
        }.get
      }
    } yield bundle
  }
}

object LD2ArbSource {

  /** Instantiate the protected candidate source when `batching.arb.lithosdexV2` IDs are configured. */
  def configured(config: Configuration,
                 node: NodeContext,
                 wallet: ActorRef,
                 budget: CandidateBudget): Option[LD2ArbSource] =
    configuredHub(config, node).map { hubContracts =>
      val network = node.getNetwork
      new LD2ArbSource(
        node = node,
        walletRef = wallet,
        hub = hubContracts,
        legacy = legacyVenue(network),
        configNft = LFSMHelpers.getEmConfigNft(network),
        budget = budget,
        minMinerReward = 2L * Parameters.MinFee
      )
    }

  /** Compile the canonical V2 hub contract set from `batching.arb.lithosdexV2.{poolNft,vaultNft,provisionToken}`. */
  def configuredHub(config: Configuration, node: NodeContext): Option[LD2Contracts.Hub] =
    config.getOptional[String]("batching.arb.lithosdexV2.poolNft").map { poolNftHex =>
      val network = node.getNetwork
      new LD2Contracts.Hub(
        poolNft = ErgoId.create(poolNftHex),
        vaultNft = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.vaultNft")),
        provisionToken = ErgoId.create(config.get[String]("batching.arb.lithosdexV2.provisionToken")),
        tokenY = LDHelpers.getTokenY(network),
        network = network,
        protection = Some(protection(network))
      )
    }

  /** Standard Lithos emission-gate and legacy V1 ERG/LIT venue references for `network`. */
  def protection(network: NetworkType): LD2Contracts.ProtectedConfig = {
    val legacy       = legacyVenue(network)
    val emissionGate = lfsm.contracts.CollateralContract.mkEmissionGateContract(network)
    LD2Contracts.ProtectedConfig(
      configNft = LFSMHelpers.getEmConfigNft(network),
      collateralToken = LFSMHelpers.getCollatToken(network),
      gate = emissionGate,
      venueNft = legacy.poolNFT,
      venue = legacy.liquidityPool
    )
  }

  private def legacyVenue(network: NetworkType): LDContracts =
    LDContracts(
      LDHelpers.getPoolNFT(network),
      LDHelpers.getVaultNFT(network),
      LDHelpers.getProvToken(network),
      network
    )
}
