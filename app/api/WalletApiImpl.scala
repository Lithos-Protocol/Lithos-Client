package api

import akka.actor.ActorRef
import akka.pattern.ask
import akka.util.Timeout
import api.models._
import configs.{NodeContext, VerifiedRegistry}
import transactions.engine.wallet.EngineWalletMessages._

import javax.inject.{Inject, Named, Singleton}
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.language.postfixOps
import scala.reflect.ClassTag
import scala.util.Try

/**
 * Balances, coinbase rewards and the verified token list. Balances and rewards do blocking node IO
 * and wallet asks, so they run off the request pool; the verified list is read once per process.
 */
@Singleton
class WalletApiImpl(nodeContext: NodeContext,
                    walletManager: ActorRef,
                    arbStakes: transactions.batching.arb.ArbStake,
                    walletConfig: configs.WalletConfig = configs.WalletConfig.Default) extends WalletApi {

  @Inject def this(nodeContext: NodeContext,
                   @Named("transaction-engine") walletManager: ActorRef,
                   arbStakes: transactions.batching.arb.ArbStake,
                   config: play.api.Configuration) =
    this(nodeContext, walletManager, arbStakes, configs.WalletConfig(config))

  /** Ask timeout for the fast wallet replies; the claim covers a multi-broadcast sweep. */
  private val QuickAsk = Timeout(5 seconds)
  private val ClaimAsk = Timeout(180 seconds)

  protected lazy val registry: VerifiedRegistry = VerifiedRegistry.forNetwork(nodeContext.getNetwork)

  /** @inheritdoc */
  override def getWalletBalances: WalletBalances = {
    val nodeApi = nodeContext.getNodeApi
    val balances = nodeApi.walletBalances().getOrElse(
      throw LithosApiErrors.LithosUnavailable("could not read wallet balances: is the node wallet unlocked?"))

    // One lookup for the unverified tokens at once, and none when every token is verified. The index's
    // names and decimals are cosmetic, so a node without it still returns the balances.
    val unlisted = balances.assets.map(_.tokenId).filterNot(id => registry.token(id).isDefined)
    val info =
      if (unlisted.isEmpty) Map.empty[String, node.model.TokenInfo]
      else Try(nodeApi.tokensByIds(unlisted).getOrElse(Seq.empty))
        .getOrElse(Seq.empty)
        .map(t => t.id -> t).toMap

    // Spendable means unreserved plain wallet boxes, the figure a join quote's `affordNow` is decided
    // against. The node's total also counts boxes a transaction in flight already owns.
    val spendable = askWallet[SpendableBalance](GetSpendableBalance, QuickAsk)
    val reservations = askWallet[Reservations](GetReservations, QuickAsk)

    WalletBalances(
      primaryAddress = nodeContext.getNodeWallet.p2pk.toString,
      nanoErgs = spendable.nanoErgs.toString,
      reservedBoxes = reservations.boxes,
      reservedNanoErgs = reservations.nanoErgs.toString,
      tokens = balances.assets.map { a =>
        registry.token(a.tokenId) match {
          case Some(v) =>
            WalletToken(a.tokenId, Some(v.name), Some(v.ticker), Some(v.decimals), a.amount.toString, verified = true)
          case None =>
            val t = info.get(a.tokenId)
            WalletToken(a.tokenId, t.map(_.name), None, t.map(_.decimals), a.amount.toString, verified = false)
        }
      })
  }

  /** @inheritdoc */
  override def getRewardSummary: WalletRewardSummary = {
    val rewards = askWallet[RewardSummary](GetUnlockedRewards, QuickAsk)
    WalletRewardSummary(rewards.lockedBoxes, rewards.unlockedBoxes,
      rewards.lockedNanoErgs.toString, rewards.unlockedNanoErgs.toString,
      rewards.blocksUntilFirstUnlock)
  }

  /** @inheritdoc */
  override def claimUnlockedRewards: WalletRewardClaimResult = {
    val summary = askWallet[RewardSummary](GetUnlockedRewards, QuickAsk)
    if (summary.unlockedBoxes == 0)
      throw new WalletApi.NothingToClaim("no unlocked reward boxes to claim")

    Await.result((walletManager ? ClaimUnlockedRewards)(ClaimAsk), ClaimAsk.duration) match {
      case RewardsClaimed(chunks) if chunks.isEmpty =>
        // The pre-check above passed, so another caller is holding the leases right now.
        throw new WalletApi.NothingToClaim("another claim is already sweeping these boxes - try again shortly")
      case RewardsClaimed(chunks) =>
        WalletRewardClaimResult(
          claims = chunks.map(c => WalletRewardClaimedChunk(c.txId, c.boxes, c.nanoErgs.toString, c.outcome)),
          claimedNanoErgs = chunks.filter(_.outcome == "accepted").map(c => BigInt(c.nanoErgs)).sum.toString)
      // The sweep raised before finishing; the reason is the one thing the caller needs.
      case RewardClaimFailed(reason) =>
        throw LithosApiErrors.LithosUnprocessable(s"the reward sweep could not complete: $reason")
      case other =>
        throw new IllegalStateException(s"the wallet answered a claim with ${other.getClass.getSimpleName}")
    }
  }

  /** @inheritdoc */
  override def getVerifiedTokens: VerifiedTokenList =
    VerifiedTokenList(registry.tokens.map(v => VerifiedTokenInfo(v.tokenId, v.name, v.ticker, v.decimals)))

  /** @inheritdoc */
  override def getArbStake: WalletArbStake = {
    val there = atArbAddress(node.model.MempoolOptions.ConfirmedOnly)
    WalletArbStake(
      address = arbStakes.address,
      enabled = arbStakes.target > 0L,
      paused = arbStakes.paused,
      targetNanoErgs = arbStakes.target.toString,
      stakeNanoErgs = arbStakes.shown(there).map(_.value).getOrElse(0L).toString,
      boxes = there.size,
      nanoErgs = there.map(box => BigInt(box.value)).sum.toString)
  }

  /** @inheritdoc */
  override def resumeArbStake: WalletArbStake = {
    import transactions.engine.TransactionEngine
    if (arbStakes.target <= 0L)
      throw LithosApiErrors.LithosUnprocessable("arb is off in this client's configuration (batching.arb.enabled)")
    if (arbStakes.paused) {
      // A box the mempool spends is the reclaim's: resumed before it confirms, a block of ours would undo it
      val unspent = atArbAddress(node.model.MempoolOptions.WithMempool).map(_.boxId).toSet
      val spending = atArbAddress(node.model.MempoolOptions.ConfirmedOnly).count(box => !unspent.contains(box.boxId))
      if (spending > 0)
        throw LithosApiErrors.LithosUnprocessable(s"a pending transaction still spends $spending box(es) at the arb " +
          "address; resume once it confirms")
      Await.result((walletManager ? TransactionEngine.ResumeArb)(QuickAsk), QuickAsk.duration) match {
        case _: TransactionEngine.ArbResumed => ()
        case deferred: TransactionEngine.Deferred =>
          throw LithosApiErrors.LithosUnavailable(s"arb was not resumed: ${deferred.reason}")
        case other =>
          throw new IllegalStateException(s"the engine answered a resume with ${other.getClass.getSimpleName}")
      }
    }
    getArbStake
  }

  private def atArbAddress(mempool: node.model.MempoolOptions): Vector[node.model.NodeBox] =
    arbStakes.boxes(mempool).getOrElse(
      throw LithosApiErrors.LithosUnavailable("could not read the arb address: is the node's extra index on?"))

  /** @inheritdoc */
  override def reclaimArbStake: WalletArbReclaimResult = {
    import transactions.engine.execution.ArbReserveExecution.Reclaimed
    import transactions.engine.{EngineBroadcast, EngineIntent, TransactionEngine}
    // Run by the engine, in the lane the reserve runs in, so the two can never be in flight together
    Await.result((walletManager ? TransactionEngine.Submit(EngineIntent.ArbReclaim))(ClaimAsk), ClaimAsk.duration) match {
      case None => throw new WalletApi.NothingToClaim("no confirmed box at the arb address to reclaim")
      case Some(sent: Reclaimed) if sent.outcome == EngineBroadcast.Rejected =>
        throw LithosApiErrors.LithosUnprocessable("the node refused the reclaim" +
          sent.reason.map(": " + _).getOrElse("") + ". Arb stays off until it is resumed; try again shortly")
      case Some(sent: Reclaimed) =>
        WalletArbReclaimResult(sent.txId, sent.boxes, sent.nanoErgs.toString, sent.outcome, sent.left)
      case deferred: TransactionEngine.Deferred =>
        throw LithosApiErrors.LithosUnavailable(s"the reclaim was not started: ${deferred.reason}")
      case other =>
        throw new IllegalStateException(s"the engine answered a reclaim with ${other.getClass.getSimpleName}")
    }
  }

  /** A requested consolidation's wait: the engine's deadline for queued work, and the sends after it. */
  private val ConsolidateAsk = Timeout(330 seconds)

  /** Reads only, so it runs here rather than in the engine's queue. */
  private lazy val consolidation = new transactions.engine.execution.ConsolidationExecution(
    nodeContext, nodeContext.getNodeApi, walletManager, walletConfig)(scala.concurrent.ExecutionContext.global)

  private def targetOf(request: WalletConsolidationRequest): Int = {
    val target = request.targetUtxos.getOrElse(walletConfig.seed.targetUtxos)
    if (target < 1) throw LithosApiErrors.LithosBadRequest("targetUtxos must be at least 1")
    target
  }

  private def checkOf(preview: transactions.engine.execution.ConsolidationExecution.Preview): WalletConsolidationCheck =
    WalletConsolidationCheck(
      outcome = preview.status.outcome,
      targetUtxos = preview.status.target,
      boxesNow = preview.status.total,
      eligibleBoxes = preview.status.eligible,
      boxesMerged = preview.inputs,
      boxesCreated = preview.outputs,
      boxesAfter = preview.after,
      nanoErgs = preview.nanoErgs.toString,
      tokens = preview.tokens.map { t =>
        val id = t.id.toString
        registry.token(id) match {
          case Some(v) => WalletToken(id, Some(v.name), Some(v.ticker), Some(v.decimals), t.amount.toString, verified = true)
          case None => WalletToken(id, None, None, None, t.amount.toString, verified = false)
        }
      },
      minerFeeNanoErgs = preview.fee.toString,
      reemissionNanoErgs = preview.burn.toString,
      blocksUntilRent = preview.status.blocksUntilRent)

  /** @inheritdoc */
  override def checkConsolidation(request: WalletConsolidationRequest): WalletConsolidationCheck = {
    val target = targetOf(request)
    checkOf(try consolidation.preview(target) catch {
      case e: IllegalArgumentException => throw LithosApiErrors.LithosUnprocessable(e.getMessage)
    })
  }

  /** @inheritdoc */
  override def consolidate(request: WalletConsolidationRequest): WalletConsolidationResult = {
    import transactions.engine.execution.ConsolidationExecution._
    import transactions.engine.{EngineBroadcast, EngineIntent, TransactionEngine}
    val target = targetOf(request)
    val answer = try Await.result((walletManager ? TransactionEngine.Submit(EngineIntent.ConsolidateRequest(target)))(
      ConsolidateAsk), ConsolidateAsk.duration) catch {
      case e: IllegalArgumentException => throw LithosApiErrors.LithosUnprocessable(e.getMessage)
    }
    answer match {
      case Requested(_, _, OutcomeAwaitingReconciliation) =>
        throw LithosApiErrors.LithosUnavailable("an earlier consolidation is not confirmed yet; try again once it is")
      case Requested(preview, None, _) =>
        throw LithosApiErrors.LithosUnprocessable(s"nothing to consolidate: the wallet holds ${preview.status.total} " +
          s"box(es), ${preview.status.eligible} of them spendable now, against a target of $target")
      case Requested(_, Some(txId), EngineBroadcast.Rejected) =>
        throw LithosApiErrors.LithosUnprocessable(s"the node refused consolidation $txId; try again shortly")
      case Requested(preview, Some(txId), outcome) =>
        WalletConsolidationResult(txId, outcome, checkOf(preview))
      case deferred: TransactionEngine.Deferred =>
        throw LithosApiErrors.LithosUnavailable(s"the consolidation was not started: ${deferred.reason}")
      case other =>
        throw new IllegalStateException(s"the engine answered a consolidation with ${other.getClass.getSimpleName}")
    }
  }

  /**
   * Ask the wallet actor and check the reply's type instead of casting it. A dead wallet times out and a
   * busy one is late, so a reply of the wrong type is a defect here, reported as one.
   */
  private def askWallet[T](msg: Any, timeout: Timeout)(implicit tag: ClassTag[T]): T =
    Await.result((walletManager ? msg)(timeout), timeout.duration) match {
      case reply if tag.runtimeClass.isInstance(reply) => reply.asInstanceOf[T]
      case other => throw new IllegalStateException(
        s"the wallet answered $msg with ${other.getClass.getSimpleName}, not ${tag.runtimeClass.getSimpleName}")
    }
}
