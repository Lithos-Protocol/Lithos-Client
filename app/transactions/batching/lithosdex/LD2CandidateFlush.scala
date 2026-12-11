package transactions.batching.lithosdex

import akka.actor.{Actor, ActorRef}
import configs.{BoundedWorker, CandidateSourceConfig, Contexts, NodeContext}
import lithosdex.v2.{LD2CandidateContext, LD2Custody, LD2Scripts, LD2Swaps}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import transactions.batching.Batcher
import transactions.candidate.BlockTxMessages._
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidatePreparation}

import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Opt-in candidate transaction source offering at most one fee-free flush of a configured V2
 * full-range pool (typically the canonical ERG/LIT hub).
 *
 * Runs independently of both the arb stage and wallet mempool maintenance. All node reads and
 * signing run off-mailbox on a single-slot [[BoundedWorker]]. `CandidateBuilder` admits this flush
 * only after all higher-priority sources (including arbitrage and holding top-up) have claimed
 * their inputs and byte/cost budget.
 */
final class LD2CandidateFlush(node: NodeContext,
                              scripts: LD2Scripts.Compiled,
                              hubIds: LD2Scripts.FullRangeIds,
                              limits: CandidateSourceConfig,
                              buildBudgetMs: Long) extends Actor {

  private val logger      = LoggerFactory.getLogger(getClass)
  private val worker      = new BoundedWorker(context.system.dispatchers.lookup(Contexts.key(Contexts.ArbIo)), capacity = 1)
  private val preparation = new CandidatePreparation(worker, self)

  /** Latest `(candidateHeight, parentHeaderId)` requested via [[PrepareBlockTxs]]. */
  private var targetBlock: Option[(Int, String)] = None

  override def receive: Receive = preparation.receive.orElse {
    case PrepareBlockTxs(height, limit, parentHeaderId) if limit > 0 && parentHeaderId.nonEmpty =>
      if (!targetBlock.contains((height, parentHeaderId))) {
        targetBlock = Some((height, parentHeaderId))
        preparation.drop(height)
        startPreparation(height, parentHeaderId, replyTo = None)
      }

    case PrepareBlockTxs(_, _, _) => ()

    case RequestBlockTxs(height, limit, refresh) =>
      val replyTo = sender()
      targetBlock match {
        case Some((`height`, parentHeaderId)) if limit > 0 =>
          preparation.preparedFor(height).filterNot(_ => refresh) match {
            case Some(readyBundles) => replyTo ! BlockTxsReady(height, readyBundles)
            case None               => startPreparation(height, parentHeaderId, Some(replyTo))
          }
        case _ =>
          replyTo ! BlockTxsReady(height, Seq.empty)
      }

    // A collateral-only rebuild (collateralOnly = true) leaves confirmed pool and vault boxes intact.
    case CandidateTxsDropped(height, false) =>
      targetBlock = targetBlock.filter(_._1 > height)
      preparation.drop(height)

    case CandidateTxsDropped(_, true) => ()
  }

  private def startPreparation(height: Int, parentHeaderId: String, replyTo: Option[ActorRef]): Unit = {
    val deadline = buildBudgetMs.milliseconds.fromNow
    preparation.start(height, replyTo) {
      Try(LD2CandidateFlush.build(node, scripts, hubIds, limits.budget, height, parentHeaderId, deadline)) match {
        case Success(bundleOpt) => bundleOpt.toSeq
        case Failure(ex) =>
          logger.warn(s"V2 candidate flush skipped at height $height: ${ex.getMessage}")
          Seq.empty
      }
    }
  }
}

object LD2CandidateFlush {

  /** Transaction kind tag assigned to candidate-only V2 full-range flushes. */
  final val Kind: String = "lithosdex-v2-flush"

  /** Both the build and collection windows use this cap for the optional flush. */
  final val MaxBuildMs: Int = 1000

  /**
   * Build one fee-free, two-input (`[pool, vault]`) candidate flush bundle if both boxes are
   * confirmed, authenticated, hold pending fees, are unspent in the mempool, and fit within `budget`.
   */
  private[lithosdex] def build(node: NodeContext,
                               scripts: LD2Scripts.Compiled,
                               hubIds: LD2Scripts.FullRangeIds,
                               budget: CandidateBudget,
                               height: Int,
                               parentId: String,
                               deadline: Deadline): Option[CandidateBundle] = {
    val nodeApi     = node.getNodeApi
    val poolScripts = scripts.fullRangePool(hubIds)

    lazy val market = node.candidateTracker.flatMap(_.marketAt(height - 1, parentId,
      deadline.timeLeft.min(150.millis)))
    def loadConfirmedSingleton(tokenId: ErgoId): Option[NodeBox] =
      if (deadline.isOverdue()) None
      else market.flatMap(_.pins.get(tokenId.toString)).map(_.box).orElse(nodeApi
        .unspentBoxesByTokenId(tokenId.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly)
        .get match {
        case Seq(indexedBox) if node.candidateTracker.isEmpty ||
            nodeApi.boxById(indexedBox.boxId).get.exists(_.boxId == indexedBox.boxId) => Some(indexedBox.box)
        case _               => None
      })

    node.getClient.execute { parentCtx =>
      val parentMatches = parentCtx.getHeight.toLong + 1L == height.toLong &&
        LD2CandidateContext.parentId(parentCtx) == parentId

      if (!parentMatches) {
        None
      } else {
        for {
          hubBox <- loadConfirmedSingleton(hubIds.poolNft).filter(LDDeployments.verifyV2FullRange(_, scripts, hubIds))
          liveHub = LD2Swaps.fullRange(hubBox.toInputUTXO(parentCtx), scripts).get
          if liveHub.balances(0) > 0L || liveHub.balances(1) > 0L

          vaultBox <- loadConfirmedSingleton(hubIds.vaultNft).filter(LDDeployments.verifyV2Vault(_, poolScripts, hubIds))
          if Seq(hubBox.boxId, vaultBox.boxId).forall { boxId =>
            deadline.hasTimeLeft() && nodeApi.unconfirmedInputByBoxId(boxId).get.isEmpty
          }
          if deadline.hasTimeLeft() && nodeApi.info().get.bestFullHeaderId.contains(parentId) && deadline.hasTimeLeft()

          nodeWallet  = node.getNodeWallet
          upcomingCtx = LD2CandidateContext.upcoming(parentCtx, nodeWallet.p2pk.getPublicKeyGE)
          unsignedTx  = LD2Custody.candidateFlush(upcomingCtx, liveHub, vaultBox.toInputUTXO(upcomingCtx), nodeWallet.p2pk)
          signedTx    = CandidateTx.signed(Batcher.withNodeMinimums(upcomingCtx, nodeWallet.sign(unsignedTx)), Kind)
          if deadline.hasTimeLeft() && signedTx.sizeBytes <= budget.maxBytes && signedTx.cost <= budget.maxCost
        } yield CandidateBundle(Vector(signedTx))
      }
    }
  }
}
