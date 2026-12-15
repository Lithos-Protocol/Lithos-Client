package transactions.engine.execution

import akka.actor.ActorRef
import akka.pattern.ask
import akka.util.Timeout
import configs.NodeContext
import node.NodeApi
import node.MutationConversions._
import node.model._
import state.synchronization.CompleteMempool
import work.lithos.mutations.{Eip27Adjustment, InputUTXO, MainnetEip27Constants, Token, TxBuilder, UTXO}

import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import scala.util.Try
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.{EngineFunding, EngineWalletMessages, EngineWalletState, WalletInventory}
import transactions.rent.StorageRent

object ConsolidationExecution {

  /**
   * What one maintenance tick observed. `oldestExcluded` covers boxes consolidation may not touch
   * (reserved, unconfirmed, or a locked reward), so an ineligible box drifting towards storage rent stays
   * visible instead of silently ageing.
   */
  final case class Status(total: Long, target: Int, eligible: Long, oldestEligible: Option[Int],
                          blocksUntilRent: Option[Long], oldestExcluded: Option[Int],
                          targetUnreachable: Boolean, outcome: String)

  private[engine] final case class Selection(boxes: Vector[NodeBox], status: Status)

  /**
   * What one requested consolidation does: the boxes it merges, what they hold, and the wallet after it.
   *
   * @param inputs    boxes merged, zero when the outcome is not [[OutcomeEligible]]
   * @param nanoErgs  ERG of the merged boxes, before the fee
   * @param tokens    every token they hold, summed per id, all carried to the outputs
   * @param outputs   boxes the merge creates: one, plus one per further 50 token ids
   * @param fee       the miner fee
   * @param burn      ERG paid to the re-emission contract for the re-emission tokens burnt, on mainnet
   * @param after     wallet boxes once it confirms
   */
  final case class Preview(status: Status, inputs: Int, nanoErgs: Long, tokens: Seq[Token], outputs: Int,
                           fee: Long, burn: Long, after: Long)

  /** A requested consolidation: what it did, and its transaction when one was sent. */
  final case class Requested(preview: Preview, txId: Option[String], outcome: String)

  /**
   * How one batch's value and tokens are laid out across its outputs.
   *
   * Tokens are summed per id and cut into groups of at most [[MaxTokensPerBox]], one output each,
   * with a single plain output when the batch holds none. Re-emission tokens are left out entirely:
   * the build burns them and pays the proxy instead, so they are never carried and their obligation
   * is not available to spend.
   *
   * Fails rather than trimming. Dropping a token group to fit the value would leave those tokens
   * unaccounted for and the transaction would not balance, so a batch that cannot fund one minimum
   * output per group is cancelled and its boxes are picked up by a later pass.
   */
  private[engine] def outputPlan(inputs: Seq[InputUTXO], fee: Long,
                                    obligation: Long): Seq[(Seq[Token], Long)] = {
    val carried = inputs.flatMap(_.tokens)
      .filterNot(t => obligation > 0L && t.id.toString == MainnetEip27Constants.TokenId)
    // Ordered by id so the same batch always produces the same transaction.
    val merged: Seq[Token] = carried.groupBy(_.id.toString).toSeq.sortBy(_._1).map {
      case (_, held) => Token(held.head.id, held.foldLeft(0L)((n, t) => Math.addExact(n, t.amount)))
    }
    val groups: Seq[Seq[Token]] =
      if (merged.isEmpty) Vector(Seq.empty[Token]) else merged.grouped(MaxTokensPerBox).toVector
    val valueIn = inputs.foldLeft(0L)((sum, input) => Math.addExact(sum, input.value))
    val spendable = Math.subtractExact(Math.subtractExact(valueIn, fee), obligation)
    require(spendable >= Math.multiplyExact(groups.size.toLong, UTXO.MIN_CHANGE),
      s"consolidation of ${groups.size} output(s) cannot cover fee, obligation and minimum values")
    // The first output takes the remainder so the rest sit exactly at the minimum.
    val values = Math.subtractExact(spendable,
      Math.multiplyExact(groups.size.toLong - 1L, UTXO.MIN_CHANGE)) +:
      Seq.fill(groups.size - 1)(UTXO.MIN_CHANGE)
    groups.zip(values)
  }


  final val OutcomeEligible = "eligible"
  final val OutcomeNoWork = "no-work"
  final val OutcomeDisabled = "disabled"
  final val OutcomeNotObserved = "not-observed"
  final val OutcomeDeferred = "deferred"
  /** A previous consolidation still owns inputs, so starting another would chain unconfirmed spends. */
  final val OutcomeAwaitingReconciliation = "awaiting-reconciliation"

  /**
   * A pass's outcome from its sends' broadcast outcomes: the first that was not accepted, since the
   * pass is only as good as its transactions, else accepted.
   */
  def passOutcome(sent: Seq[String]): String =
    sent.find(_ != EngineBroadcast.Accepted).orElse(sent.headOption).getOrElse(OutcomeAwaitingReconciliation)

  /** Ceiling on one consolidation's signed size, well inside any supported node's block limit. */
  private final val MaxSignedBytes = 98304

  /**
   * Distinct token ids one consolidated output may carry.
   *
   * Deliberately far below the protocol's own ceiling. Boxes with very large token sets have caused
   * trouble before, around 255, so this leaves an order of magnitude of headroom. A batch holding
   * more than this many distinct ids is split across several outputs rather than refused.
   */
  private final val MaxTokensPerBox = 50

  /**
   * Checks that selected inputs still exist and have no mempool claimant.
   * The with-pool read retains claimed boxes, so both sets are needed.
   */
  private[engine] def unspendable(selected: Seq[String], live: Set[String],
                                  claimed: Set[String]): Option[String] =
    if (selected.isEmpty) None
    else if (!selected.forall(live.contains))
      Some("a selected input was spent while the wallet was being scanned")
    else if (selected.exists(claimed.contains))
      Some("a selected input is already claimed by an unconfirmed transaction")
    else None

  /**
   * Count every signable wallet box but retain only the oldest input-budget worth of candidates, so a
   * fragmented wallet costs a bounded amount of memory rather than a sorted copy of itself.
   *
   * Eligible means in a block and unowned. Mining rewards must also have passed their timelock. Token
   * boxes are included, with their assets preserved by the output plan.
   */
  private[engine] def select(api: NodeApi, trees: Set[String], excluded: Set[String],
                             height: Int, target: Int, minInputs: Int = 2,
                             limits: configs.WalletConfig = configs.WalletConfig.Default,
                             transactions: Int = 1, rewardTrees: Set[String] = Set.empty): Selection = {
    require(target > 0, "consolidation target must be positive")
    require(minInputs >= 2, "consolidation needs at least two inputs to remove a box")
    require(transactions >= 1, "a pass builds at least one consolidation")
    // Enough boxes for every transaction this pass may build; `execute` cuts them into batches.
    val ceiling = Math.multiplyExact(limits.maxInputs.toLong, transactions.toLong)
    var total, eligible = 0L
    var oldestExcluded = Option.empty[Int]
    var oldestEligible = Vector.empty[NodeBox]
    WalletInventory.walk(api, trees, rewardTrees, limits, rewardsOnly = false, p2pkOnly = false,
      includeRewards = rewardTrees.nonEmpty) { (box, reward, onchain) =>
      total = Math.addExact(total, 1L)
      val safe = onchain &&
        (!reward || height.toLong > box.creationHeight.toLong + mutations.NodeWallet.MINER_REWARD_DELAY) &&
        !excluded.contains(box.boxId) && box.creationHeight <= height
      if (safe) {
        eligible = Math.addExact(eligible, 1L)
        // Box id breaks height ties so the same wallet always yields the same selection.
        oldestEligible = (oldestEligible :+ box)
          .sortBy(candidate => (candidate.creationHeight, candidate.boxId))
          .take(ceiling.toInt)
      } else oldestExcluded = Some(oldestExcluded.fold(box.creationHeight)(math.min(_, box.creationHeight)))
      false
    }
    // Merging n inputs into one output removes n - 1 boxes, so overshooting the target by one input
    // is what lands exactly on it.
    // N transactions leave N outputs behind, so landing on the target needs N more inputs than one
    // transaction would.
    val wanted = math.min(ceiling, math.max(0L, total - target + transactions.toLong)).toInt
    val oldestHeight = oldestEligible.headOption.map(_.creationHeight)
    val blocksUntilRent = oldestHeight.map(created => math.max(0L,
      created.toLong + StorageRent.StoragePeriod - height))
    // Even consolidating every eligible box leaves one output behind, so the excluded boxes alone
    // can put the target out of reach.
    val unreachable = total > target && total - math.max(0L, eligible - 1) > target
    // A pass below the floor pays a fee to remove fewer boxes than it is worth, so it is no work
    // rather than a small win.
    val worthwhile = total > target && wanted >= minInputs
    Selection(if (worthwhile) oldestEligible.take(wanted) else Vector.empty,
      Status(total, target, eligible, oldestHeight, blocksUntilRent, oldestExcluded,
        unreachable, if (worthwhile) OutcomeEligible else OutcomeNoWork))
  }
}

/**
 * Optional wallet maintenance. It merges the oldest safe wallet boxes towards a configured total
 * UTXO count using the ordinary selection, signing, broadcast and reconciliation path, and never
 * runs while higher-priority work is queued.
 */
class ConsolidationExecution(node: NodeContext, api: NodeApi, owner: ActorRef,
                                             limits: configs.WalletConfig = configs.WalletConfig.Default)
                                            (implicit ec: ExecutionContext) {
  import ConsolidationExecution._
  import EngineWalletMessages._

  private val logger: org.slf4j.Logger =
    org.slf4j.LoggerFactory.getLogger("ConsolidationExecution")
  private implicit val timeout: Timeout = Timeout(limits.consolidation.requestTimeoutMs.milliseconds)

  private def observation(): CompleteMempool.Observation =
    CompleteMempool.observe(owner, api, timeout.duration, "consolidation")

  /**
   * Build, sign and send one batch. Every bound is checked per transaction rather than per pass,
   * because each is submitted on its own and a batch that breaches one must not stop the others.
   */
  private def inputsOf(ctx: org.ergoplatform.appkit.BlockchainContext, batch: Vector[NodeBox]): Vector[InputUTXO] =
    batch.map { box =>
      val input = box.toInputUTXO(ctx)
      require(input.id.toString == box.boxId && input.bytes.length <= limits.maxInputBytes,
        "consolidation input identity or byte budget is invalid")
      input
    }

  private def sendOne(ctx: org.ergoplatform.appkit.BlockchainContext,
                      batch: Vector[NodeBox], alive: () => Boolean): EngineBroadcast.Result = {
    val inputs = inputsOf(ctx, batch)
    val fee = EngineWalletState.MaintenanceFee
    val obligation = Eip27Adjustment.obligation(inputs, node.getNetwork)
    val plan = outputPlan(inputs, fee, obligation)
    val merged = plan.flatMap(_._1)
    val outputs = plan.map {
      case (tokens, value) => UTXO(node.getNodeWallet.contract, value, tokens)
    }
    val allocation = EngineFunding(owner, limits.reservationTimeoutMs.milliseconds, ec).reserveKnown(inputs)
    // Released however the send ends. Release only clears a reservation that never crossed the send
    // boundary; a broadcast transaction's inputs stay owned until reconciliation resolves them.
    try {
      val unsigned = TxBuilder(ctx).setInputs(inputs: _*)
        .setOutputs((outputs :+ UTXO.feeBox(fee)): _*)
        .buildTx(0, node.getNodeWallet.p2pk)
      require(alive(), "consolidation attempt expired")
      val signed = node.getNodeWallet.sign(unsigned)
      require(signed.getCost > 0 && signed.getCost <= ctx.getDataSource.getParameters.getMaxBlockCost,
        "consolidation exceeds transaction cost budget")
      val signedBytes = _root_.transactions.candidate.BlockTxMessages.CandidateTx.signedSize(signed)
      require(signedBytes <= math.min(MaxSignedBytes, ctx.getDataSource.getParameters.getMaxBlockSize),
        "consolidation exceeds transaction byte budget")
      val result = new EngineBroadcast(owner, api, timeout.duration).send(signed, Seq(allocation), "consolidation", alive)
      logger.info(s"Sent transaction ${result.txId} to consolidate ${inputs.size} wallet box(es) " +
        s"into ${outputs.size} holding ${merged.size} token id(s): ${result.outcome}")
      result
    } finally allocation.release()
  }

  /** Whether an earlier consolidation still owns inputs, which a new one must wait out. */
  private def settling(): Boolean =
    Await.result((owner ? GetEngineHolds).mapTo[EngineHolds], timeout.duration)
      .holds.exists(_.operation == "consolidation")

  /** The one batch a requested consolidation takes: the oldest eligible boxes, two at least, one transaction's worth. */
  private def chooseOne(ctx: org.ergoplatform.appkit.BlockchainContext, target: Int): (Status, Vector[NodeBox]) = {
    val observed = observation()
    val owned = Await.result((owner ? GetOwnedInputIds).mapTo[Set[String]], timeout.duration)
    val plan = select(api, node.getNodeWallet.signableTrees, owned ++ observed.snapshot.get.spent, ctx.getHeight,
      target, minInputs = 2, limits, transactions = 1, node.getNodeWallet.rewardTrees.keySet)
    val batch = plan.boxes.take(math.max(0, limits.maxOptionalInputs - owned.size))
    if (batch.size < 2) (plan.status.copy(outcome = OutcomeNoWork), Vector.empty) else (plan.status, batch)
  }

  private def previewOf(ctx: org.ergoplatform.appkit.BlockchainContext, status: Status,
                        batch: Vector[NodeBox]): Preview =
    if (batch.isEmpty) Preview(status, 0, 0L, Seq.empty, 0, 0L, 0L, status.total)
    else {
      val inputs = inputsOf(ctx, batch)
      val fee = EngineWalletState.MaintenanceFee
      val burn = Eip27Adjustment.obligation(inputs, node.getNetwork)
      val plan = outputPlan(inputs, fee, burn)
      Preview(status, inputs.size, inputs.foldLeft(0L)((sum, in) => Math.addExact(sum, in.value)),
        plan.flatMap(_._1), plan.size, fee, burn, status.total - inputs.size + plan.size)
    }

  /**
   * What [[request]] would send now, sending nothing. Moves the wallet towards `target` boxes in one
   * transaction of at most `wallet.max-inputs` boxes, the oldest first, whatever `wallet.consolidation` says.
   */
  def preview(target: Int): Preview = {
    require(target > 0, "targetUtxos must be positive")
    if (settling()) {
      val status = Status(0, target, 0, None, None, None, targetUnreachable = false, OutcomeAwaitingReconciliation)
      Preview(status, 0, 0L, Seq.empty, 0, 0L, 0L, 0L)
    } else node.getClient.execute { ctx =>
      val (status, batch) = chooseOne(ctx, target)
      previewOf(ctx, status, batch)
    }
  }

  /** One consolidation on request: the batch [[preview]] describes, signed and sent. */
  def request(target: Int, alive: () => Boolean): Requested = {
    require(target > 0, "targetUtxos must be positive")
    if (settling()) {
      val status = Status(0, target, 0, None, None, None, targetUnreachable = false, OutcomeAwaitingReconciliation)
      Requested(Preview(status, 0, 0L, Seq.empty, 0, 0L, 0L, 0L), None, OutcomeAwaitingReconciliation)
    } else node.getClient.execute { ctx =>
      val (status, batch) = chooseOne(ctx, target)
      val preview = previewOf(ctx, status, batch)
      if (batch.isEmpty) Requested(preview, None, status.outcome)
      else {
        require(alive(), "consolidation attempt expired")
        requireStillSpendable(batch.map(_.boxId))
        val sent = sendOne(ctx, batch, alive)
        Requested(preview, Some(sent.txId), sent.outcome)
      }
    }
  }

  /** Read back exactly the chosen boxes and refuse the pass if any is no longer spendable. */
  private def requireStillSpendable(selected: Seq[String]): Unit =
    if (selected.nonEmpty) {
      val live = api.boxesWithPoolByIds(selected).getOrElse(Seq.empty).map(_.boxId).toSet
      val problem = unspendable(selected, live, observation().snapshot.get.spent)
      require(problem.isEmpty, problem.getOrElse(""))
    }

  def execute(target: Int, alive: () => Boolean, minInputs: Int = 2, transactions: Int = 1): Status = {
    // One consolidation at a time. Chaining a second onto an unconfirmed first would build a run of
    // unconfirmed spends that a single rejection invalidates end to end.
    if (settling())
      return Status(0, target, 0, None, None, None, false, OutcomeAwaitingReconciliation)

    val observed = observation()
    val ownedInputIds = Await.result((owner ? GetOwnedInputIds).mapTo[Set[String]], timeout.duration)
    node.getClient.execute { ctx =>
      val plan = select(api, node.getNodeWallet.signableTrees,
        ownedInputIds ++ observed.snapshot.get.spent, ctx.getHeight, target, minInputs, limits,
        transactions, node.getNodeWallet.rewardTrees.keySet)
      require(alive(), "consolidation attempt expired")
      requireStillSpendable(plan.boxes.map(_.boxId))
      // Disjoint batches, each its own transaction. They are deliberately not chained: a rejection
      // then costs only its own batch rather than invalidating everything behind it. A trailing
      // batch of one box is dropped, since merging one box removes nothing.
      val cut = plan.boxes.grouped(limits.maxInputs).filter(_.size >= 2).toVector
      // Every batch's inputs stay owned until its send resolves, so the pass cannot ask for more
      // than optional work is allowed to hold at once. Capping is right rather than failing: the
      // batches that fit are still worth sending, and the rest are picked up next pass.
      val headroom = limits.maxOptionalInputs - ownedInputIds.size
      val affordable = cut.foldLeft((Vector.empty[Vector[NodeBox]], 0)) {
        case ((kept, held), batch) =>
          if (held + batch.size <= headroom) (kept :+ batch, held + batch.size) else (kept, held)
      }._1
      if (affordable.size < cut.size)
        logger.info(s"Consolidation capped at ${affordable.size} of ${cut.size} transaction(s): " +
          s"optional work may hold ${limits.maxOptionalInputs} inputs and " +
          s"${ownedInputIds.size} are already owned")
      if (affordable.isEmpty) plan.status.copy(outcome = OutcomeNoWork)
      else {
        // Per batch, so one that cannot be built or sent does not discard the ones already away.
        val outcomes = affordable.map(batch => Try(sendOne(ctx, batch, alive).outcome))
        outcomes.foreach(_.failed.foreach(ex =>
          logger.warn(s"One consolidation transaction failed: ${ex.getMessage}")))
        val sent = outcomes.flatMap(_.toOption)
        logger.info(s"Consolidation sent ${sent.size} of ${affordable.size} transaction(s) merging " +
          s"${affordable.map(_.size).sum} box(es)" +
          (if (sent.nonEmpty) s": ${sent.mkString(", ")}" else ""))
        plan.status.copy(outcome = passOutcome(sent))
      }
    }
  }
}
