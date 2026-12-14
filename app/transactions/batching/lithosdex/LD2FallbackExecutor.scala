package transactions.batching.lithosdex

import akka.actor.ActorRef
import akka.pattern.ask
import akka.util.Timeout
import api.LDPoolIndex
import configs.{LD2FallbackExecutorConfig, NodeContext}
import lithosdex.v2._
import mutations.NodeWallet
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, Parameters, SignedTransaction}
import org.slf4j.LoggerFactory
import play.api.Configuration
import transactions.batching.{Batcher, PublicRetryBackoff}
import state.synchronization.CompleteMempool
import transactions.engine.{EngineBroadcast, PublicTxRetry}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{InputUTXO, UTXO}

import javax.inject.{Inject, Named, Singleton}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Pure planning and signing for LithosDex V2 public-fallback order execution (mode 3).
 *
 * Public swaps placed as `LD2_Order` boxes (and protected orders past their `fallbackHeight`) are
 * filled in normal blocks through up to [[LD2Routes.MaxPools]] authenticated V2 pools using
 * `LD2Orders.publicFallbackRouted` and `LD2PublicGate`. When `order.terms.publicExecFeeErg >=
 * Parameters.MinFee + UTXO.MIN_CHANGE` (the default `0.003 ERG` public fee), execution requires
 * zero wallet funding inputs and pays `publicExecFeeErg - MinFee` directly to the executor's wallet.
 */
object LD2FallbackExecutor {

  final val Kind = "ld2-order-fallback"

  /** One executable fallback plan: the order, its routed V2 pool legs, input direction, and expected executor reward. */
  final case class Plan(order: LD2Orders.Order,
                        legs: Vector[LD2Routes.Leg],
                        xIn: Boolean,
                        outputAmount: Long,
                        rewardNanoErg: Long) {
    def poolBoxIds: Set[String] = legs.map(_.pool.input.id.toString).toSet
  }

  /**
   * Plan public-fallback execution for `order` against `pools` at `executionHeight`.
   *
   * Requires `fallbackHeight > 0`, `fallbackHeight <= executionHeight < expiryHeight`,
   * `publicExecFeeErg - MinFee >= minRevenueNanoErg`, and an executable V2 route clearing `minOut`.
   */
  def plan(order: LD2Orders.Order,
           pools: Vector[LD2Swaps.Pool],
           executionHeight: Int,
           minRevenueNanoErg: Long): Option[Plan] = {
    val terms = order.terms
    val reward = terms.publicExecFeeErg - Parameters.MinFee
    if (terms.fallbackHeight <= 0 || executionHeight < terms.fallbackHeight ||
        executionHeight >= terms.expiryHeight || reward < minRevenueNanoErg) {
      return None
    }
    def matches(p: LD2Swaps.Pool): Boolean =
      (p.tokenX == terms.tokenIn && Some(p.tokenY) == terms.tokenOut) ||
      (Some(p.tokenY) == terms.tokenIn && p.tokenX == terms.tokenOut)

    val matching = pools.filter(matches)
    if (matching.isEmpty) return None
    val refX = matching.head.tokenX
    val refY = matching.head.tokenY
    val aligned = matching.filter(p => p.tokenX == refX && p.tokenY == refY)
      .sortBy(p => (-(if (p.tokenX == terms.tokenIn) p.reserves.realY else p.reserves.realX), p.id.toString))
      .take(LD2Routes.MaxPools)
    val xIn = refX == terms.tokenIn

    LD2Routes.select(aligned, terms.amountIn, xIn).flatMap { legs =>
      val out = LD2Routes.total(legs)
      if (out.isValidLong && out.toLong >= terms.minOut)
        Some(Plan(order, legs, xIn, out.toLong, reward))
      else None
    }
  }

  /**
   * Sign a planned fallback execution against `gate` on an upcoming non-Lithos block context.
   * Uses `funding` only when `plan.rewardNanoErg < UTXO.MIN_CHANGE`.
   */
  def sign(ctx: BlockchainContext,
           wallet: NodeWallet,
           planned: Plan,
           gate: LD2PublicGate,
           funding: Seq[InputUTXO]): Try[SignedTransaction] = Try {
    val upcoming = LD2CandidateContext.admission(ctx)
    val unsigned = LD2Orders.publicFallbackRouted(
      upcoming, planned.order, planned.legs, planned.xIn, gate, funding, wallet.p2pk
    ).get
    Batcher.withNodeMinimums(upcoming, wallet.sign(unsigned))
  }
}

/**
 * Background public-fallback executor for LithosDex V2 orders, scheduled on the DEX worker
 * dispatcher by `LD2Maintenance` when `lithosdex-v2.fallbackExecutor.enabled = true`.
 *
 * Rebuilds automatically whenever pool state moves or a Lithos block evicts a previous broadcast:
 * orders still unspent and not spent by a live mempool transaction are re-priced against the
 * current pool boxes and broadcast again.
 */
@Singleton
class LD2FallbackExecutor @Inject()(node: NodeContext,
                                    config: Configuration,
                                    index: LDPoolIndex,
                                    @Named("transaction-engine") walletRef: ActorRef) {

  private val log        = LoggerFactory.getLogger(getClass)
  private val settings   = LD2FallbackExecutorConfig(config)
  private val skipped    = new PublicRetryBackoff(settings.maxSkipped, settings.skipTtlMs)
  private val scanCursor = new java.util.concurrent.atomic.AtomicInteger(0)

  private val scriptsOpt = Try(LD2ArbSource.configuredScripts(config, node.getNetwork)).toOption.flatten
  private val hubIdsOpt  = Try(LD2ArbSource.configuredHubIds(config, node.getNetwork)).toOption.flatten

  /** Execute one bounded fallback pass. Returns number of accepted broadcasts. */
  def runPass()(implicit ec: ExecutionContext): Int = {
    val scripts = scriptsOpt.getOrElse(return 0)
    if (!settings.enabled) return 0
    val api = node.getNodeApi

    node.getClient.execute { ctx =>
      val upcoming = LD2CandidateContext.admission(ctx)
      val executionHeight = upcoming.getHeight
      val parentHeader = LD2CandidateContext.parentId(ctx)
      val orderTree = scripts.order.ergoTreeHex

      def parseCandidate(box: NodeBox, excluded: Set[String]): Option[LD2Orders.Order] = {
        if (excluded(box.boxId)) None
        else {
          val regs = box.additionalRegisters.ordered
          if (!LD2ScanSupport.prefilterFallbackOrder(box, orderTree, regs, executionHeight, settings.minRevenueNanoErg)) None
          else LD2ScanSupport.toInputWithContract(box, scripts.order, orderTree, regs, upcoming)
            .flatMap(LD2Orders.parse(_, scripts).toOption)
            .filter(o => o.terms.fallbackHeight > 0 && executionHeight >= o.terms.fallbackHeight &&
              executionHeight < o.terms.expiryHeight &&
              o.terms.publicExecFeeErg - Parameters.MinFee >= settings.minRevenueNanoErg &&
              LD2ArbSource.payoutMeetsMinimum(upcoming, o, publicFill = true))
        }
      }

      // Peek the latest mempool view (zero HTTP) before forcing a full refresh walk so idle 5s ticks
      // add no mempool load when neither confirmed nor unconfirmed fallback orders exist.
      val latestOpt = Try(scala.concurrent.Await.result(
        (walletRef ? CompleteMempool.Latest)(Timeout(2.seconds)).mapTo[CompleteMempool.Observation], 2.seconds
      )).toOption.flatMap(_.snapshot)
      val latestSpent = latestOpt.fold(Set.empty[String])(_.spent)
      val hasPendingOrder = latestOpt.exists(_.transactions.exists(_.body.outputs.exists(out =>
        !latestSpent(out.boxId) && parseCandidate(out, latestSpent).isDefined)))

      val sameParent: () => Boolean = () =>
        Try(Option(api.info()).flatMap(_.toOption)).toOption.flatten
          .forall(_.bestFullHeaderId.forall(_ == parentHeader))

      // Scan confirmed orders page-by-page (retaining earlier pages on a transient fault) with a
      // rotating older window so spam at the head cannot bury live fallback orders.
      val (confirmedCandidates, scanMetrics) = LD2ScanSupport.scanResilient(
        "fallback-order", tracked = false,
        utils.PagedScan.byTree(api, orderTree, SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)),
        sameParent, 4.seconds.fromNow, cursor = scanCursor, maxTotalBoxes = Batcher.MaxScannedPerTemplate
      ) { box =>
        parseCandidate(box, latestSpent) match {
          case Some(order) => LD2ScanSupport.Accepted(order, cacheHit = false)
          case None        => LD2ScanSupport.Rejected(cacheHit = false)
        }
      }
      if (scanMetrics.incompletePages > 0)
        log.warn(s"V2 fallback order scan had ${scanMetrics.incompletePages} incomplete page(s); retained ${confirmedCandidates.size} candidate(s)")

      if (confirmedCandidates.isEmpty && !hasPendingOrder) return 0

      val singleton = index.v2Singleton(upcoming, scripts) match {
        case Success(Some(s)) => s
        case Success(None) =>
          log.warn("V2 fallback executor skipped: live settlement singleton is absent")
          return 0
        case Failure(ex) =>
          log.warn(s"V2 fallback executor could not load settlement singleton: ${ex.getMessage}")
          return 0
      }
      val emission = api.unspentBoxesByTokenId(scripts.protocol.emissionNft.toString, Paging(0, 2),
        SortDirection.Desc, MempoolOptions.ConfirmedOnly) match {
        case Success(boxes) if boxes.nonEmpty => boxes.head.box.toInputUTXO(upcoming)
        case Success(_) =>
          log.warn("V2 fallback executor skipped: live emission box is absent")
          return 0
        case Failure(ex) =>
          log.warn(s"V2 fallback executor could not load emission box: ${ex.getMessage}")
          return 0
      }
      val gate = LD2PublicGate.load(api, upcoming, emission, singleton.input, scripts.protocol.gate.ergoTreeHex) match {
        case Success(g) => g
        case Failure(ex) =>
          log.warn(s"V2 fallback executor could not load public gate: ${ex.getMessage}")
          return 0
      }

      val canonicalHub = hubIdsOpt.flatMap(index.v2Hub(upcoming, scripts, _).get).toVector
      val discoveredFR = index.v2FullRanges(upcoming, scripts).get._1
      val discoveredCL = index.v2Positions(upcoming, scripts).get._1
      val allPools = (canonicalHub ++ discoveredFR ++ discoveredCL)
        .foldLeft(Vector.empty[LD2Swaps.Pool])((acc, p) => if (acc.exists(_.id == p.id)) acc else acc :+ p)
      if (allPools.isEmpty) return 0

      // Authorize spending against a fresh complete mempool snapshot and include unconfirmed order
      // outputs so order-backed public swaps chain into the first normal block.
      val observed = CompleteMempool.observe(walletRef, api, 40.seconds, "public fallback")
      val snapshot = observed.snapshot.get
      require(snapshot.anchor == parentHeader, "Fallback parent changed")
      val unavailable = snapshot.spent ++ PublicTxRetry.heldInputs(walletRef)
      val liveConfirmed = confirmedCandidates.filterNot(o => unavailable(o.input.id.toString))
      val confirmedIds = liveConfirmed.iterator.map(_.input.id.toString).toSet
      val unconfirmedCandidates = snapshot.transactions.iterator
        .flatMap(_.body.outputs.iterator)
        .filter(out => !confirmedIds(out.boxId))
        .flatMap(parseCandidate(_, unavailable))
        .toVector
      val candidates = (liveConfirmed ++ unconfirmedCandidates)
        .foldLeft(Vector.empty[LD2Orders.Order]) { (acc, o) =>
          if (acc.exists(_.input.id == o.input.id)) acc else acc :+ o
        }
        .sortBy(o => (o.terms.expiryHeight, -o.terms.publicExecFeeErg, o.input.id.toString))
      if (candidates.isEmpty) return 0

      val gateIds = gate.dataInputs.map(_.id.toString)
      val broadcaster   = new EngineBroadcast(walletRef, api)
      val fundingHelper = EngineFunding(walletRef, EngineFunding.askTimeout(config), ec)
      var usedPoolBoxes = unavailable
      var sent = 0
      var attempts = 0
      val limit = settings.maxPerPass.max(0).min(32)
      val deadline = 8.seconds.fromNow

      candidates.iterator.takeWhile(_ => sent < limit && attempts < 2 * limit &&
        observed.fresh && deadline.hasTimeLeft()).foreach { order =>
        if (!unavailable(order.input.id.toString)) {
          val livePools = allPools.filterNot(p => usedPoolBoxes(p.input.id.toString))
          def key(p: LD2FallbackExecutor.Plan): String =
            (order.input.id.toString +: (p.poolBoxIds.toVector.sorted ++ gateIds)).mkString("/")
          LD2FallbackExecutor.plan(order, livePools, executionHeight, settings.minRevenueNanoErg)
            .filterNot(p => skipped.blocked(key(p))).foreach { planned =>
            attempts += 1
            val needsFunding = planned.rewardNanoErg < UTXO.MIN_CHANGE
            val allocation = if (needsFunding) Some(fundingHelper.reserve(UTXO.MIN_CHANGE, Seq.empty)) else None
            val result = try {
              val signed = LD2FallbackExecutor.sign(ctx, node.getNodeWallet, planned, gate,
                allocation.fold(Seq.empty[InputUTXO])(_.inputs)).get
              val retry = allocation.map(_ => PublicTxRetry.Window(order.terms.fallbackHeight, order.terms.expiryHeight))
              Success(broadcaster.send(signed, allocation.toSeq, LD2FallbackExecutor.Kind,
                () => deadline.hasTimeLeft(), Some(observed), retry))
            } catch {
              case scala.util.control.NonFatal(ex) =>
                allocation.foreach(_.release())
                Failure(ex)
            }
            result match {
              case Success(r) if r.outcome == EngineBroadcast.Accepted =>
                sent += 1
                usedPoolBoxes ++= planned.poolBoxIds
                log.info(s"Broadcast V2 order public fallback ${r.txId} for order ${order.input.id} " +
                  s"(reward ${planned.rewardNanoErg} nanoERG, ${planned.legs.size} leg(s))")
              case Success(r) =>
                if (r.outcome == EngineBroadcast.Uncertain) usedPoolBoxes ++= planned.poolBoxIds
                else skipped.failed(key(planned))
                log.warn(s"V2 order fallback for ${order.input.id} was ${r.outcome}: ${r.reason.getOrElse("no reason")}")
              case Failure(ex) =>
                if (observed.fresh && deadline.hasTimeLeft()) skipped.failed(key(planned))
                log.warn(s"V2 order fallback for ${order.input.id} skipped: ${ex.getMessage}")
            }
          }
        }
      }
      sent
    }
  }

}
