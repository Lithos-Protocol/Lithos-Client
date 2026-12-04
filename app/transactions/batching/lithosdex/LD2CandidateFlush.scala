package transactions.batching.lithosdex

import akka.actor.{Actor, ActorRef}
import configs.{BoundedWorker, CandidateSourceConfig, Contexts, NodeContext}
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Custody, LD2Swaps}
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import transactions.batching.Batcher
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidatePreparation}
import transactions.candidate.BlockTxMessages._

import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/** Offers at most one confirmed-hub flush, independently of the wallet's maintenance scheduler. */
final class LD2CandidateFlush(node: NodeContext, hub: LD2Contracts.Hub, limits: CandidateSourceConfig,
                              buildBudgetMs: Long) extends Actor {
  private val logger = LoggerFactory.getLogger(getClass)
  private val worker = new BoundedWorker(context.system.dispatchers.lookup(Contexts.key(Contexts.ArbIo)), capacity = 1)
  private val preparation = new CandidatePreparation(worker, self)
  private var target = Option.empty[(Int, String)]

  override def receive: Receive = preparation.receive.orElse {
    case PrepareBlockTxs(height, limit, parent) if limit > 0 && parent.nonEmpty =>
      if (!target.contains((height, parent))) {
        target = Some((height, parent))
        preparation.drop(height)
        start(height, parent, None)
      }
    case PrepareBlockTxs(_, _, _) => ()
    case RequestBlockTxs(height, limit, refresh) =>
      val replyTo = sender()
      target match {
        case Some((`height`, parent)) if limit > 0 =>
          preparation.preparedFor(height).filterNot(_ => refresh) match {
            case Some(bundles) => replyTo ! BlockTxsReady(height, bundles)
            case None => start(height, parent, Some(replyTo))
          }
        case _ => replyTo ! BlockTxsReady(height, Seq.empty)
      }
    // A collateral-only rebuild leaves the confirmed hub and vault as they were.
    case CandidateTxsDropped(height, false) =>
      target = target.filter(_._1 > height)
      preparation.drop(height)
    case CandidateTxsDropped(_, true) => ()
  }

  private def start(height: Int, parent: String, replyTo: Option[ActorRef]): Unit = {
    val deadline = buildBudgetMs.milliseconds.fromNow
    preparation.start(height, replyTo) {
      Try(LD2CandidateFlush.build(node, hub, limits.budget, height, parent, deadline)) match {
        case Success(bundle) => bundle.toSeq
        case Failure(ex) =>
          logger.warn(s"V2 candidate flush skipped at height $height: ${ex.getMessage}")
          Seq.empty
      }
    }
  }
}

object LD2CandidateFlush {
  final val Kind = "lithosdex-v2-flush"

  private[lithosdex] def build(node: NodeContext, hub: LD2Contracts.Hub, budget: CandidateBudget, height: Int,
                               parentId: String, deadline: Deadline): Option[CandidateBundle] = {
    val api = node.getNodeApi
    def confirmed(id: ErgoId): Option[NodeBox] =
      if (deadline.isOverdue()) None
      else api.unspentBoxesByTokenId(id.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly).get match {
        case Seq(one) => Some(one.box)
        case _ => None
      }

    node.getClient.execute { parent =>
      if (parent.getHeight.toLong + 1L != height.toLong || LD2CandidateContext.parentId(parent) != parentId) None
      else for {
        box <- confirmed(hub.poolNft).filter(LDDeployments.verifyV2Hub(_, hub))
        pool = LD2Swaps.hub(box.toInputUTXO(parent), hub).get
        if pool.session.head < height && (pool.balances(0) > 0L || pool.balances(1) > 0L)
        vault <- confirmed(hub.vaultNft).filter(LDDeployments.verifyV2Vault(_, hub))
        if Seq(box.boxId, vault.boxId).forall(id => deadline.hasTimeLeft() && api.unconfirmedInputByBoxId(id).get.isEmpty)
        if deadline.hasTimeLeft() && api.info().get.bestFullHeaderId.contains(parentId) && deadline.hasTimeLeft()
        wallet = node.getNodeWallet
        child = LD2CandidateContext.upcoming(parent, wallet.p2pk.getPublicKeyGE)
        unsigned = LD2Custody.candidateFlush(child, hub, pool, vault.toInputUTXO(child), wallet.p2pk)
        tx = CandidateTx.signed(Batcher.withNodeMinimums(child, wallet.sign(unsigned)), Kind)
        if deadline.hasTimeLeft() && tx.sizeBytes <= budget.maxBytes && tx.cost <= budget.maxCost
      } yield CandidateBundle(Vector(tx))
    }
  }
}
