package transactions.batching.lithosdex

import akka.actor.ActorRef
import api.LDPoolIndex
import configs.{BatchingConfig, CandidateSourceConfig, LD2AuctionBuyerConfig, LithosDexBatchingConfig, NodeContext}
import lithosdex.v2._
import mutations.NodeWallet
import node.MutationConversions._
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, Parameters, SignedTransaction}
import org.slf4j.LoggerFactory
import play.api.Configuration
import transactions.batching.{Batcher, PublicRetryBackoff}
import transactions.batching.arb._
import transactions.batching.tracking.{PoolDeployment, PoolTracker}
import transactions.candidate.BlockTxMessages.CandidateTx
import state.synchronization.CompleteMempool
import transactions.engine.{EngineBroadcast, PublicTxRetry}
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.util.concurrent.atomic.AtomicReference
import javax.inject.{Inject, Named, Singleton}
import scala.collection.JavaConverters._
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * One broadcast fee-auction arbitrage plan: one or more confirmed `LD2_FeeAuction` boxes of the
 * same token bought together and resold in the same transaction through `swap.pool` (ErgoDEX ERG,
 * V1 LithosDex ERG, or V2 public Op 0 ERG pool).
 */
final case class LD2AuctionMempoolPlan(auctions: Vector[LD2FeeAuctions.Auction],
                                       swap: ArbSwap,
                                       poolBox: NodeBox,
                                       totalPrice: Long,
                                       height: Int) {
  def paid: Long = Math.addExact(totalPrice, LD2AuctionMempoolArb.TxFee)
  def net: Long  = swap.amountOut - totalPrice - LD2AuctionMempoolArb.TxFee
  def auctionIds: Vector[String] = auctions.map(_.input.id.toString)
}

/**
 * Broadcast fee-auction buyer in one transaction:
 * `[pool, auction_0, ..., auction_{k-1}, funding...] -> [pool successor, rollupFeeBox payout, wallet, miner fee]`.
 *
 * Modeled on `ZcMempoolArb`, with its own return threshold (`LD2AuctionBuyerConfig.minReturnPercent`),
 * zero-capital execution when `net >= UTXO.MIN_CHANGE`, and support for public resale through
 * ErgoDEX ERG pools, V1 LithosDex ERG pools, and V2 public-tier Op 0 ERG pools (`LD2PublicGate`).
 */
object LD2AuctionMempoolArb {

  final val TxFee: Long = Parameters.MinFee

  /** Pool kinds whose single-tx public swap takes tokens and pays ERG at index 0. */
  def sellsForErg(pool: ArbPool): Boolean =
    pool.x.isErg && (pool.kind == ArbPoolKind.ErgoDexNative ||
      pool.kind == ArbPoolKind.LithosDexNative ||
      pool.kind == ArbPoolKind.LithosDexV2)

  /** `net` is at least `percent` of `paid`, exactly; paying nothing out passes on `net` alone. */
  def returns(net: Long, paid: Long, percent: Int): Boolean =
    paid <= 0L || BigInt(net) * 100 >= BigInt(paid) * percent

  /**
   * Select the highest-profit one-transaction auction purchase across `auctions` and `pools` at
   * `height`, skipping boxes in `excluded`, clearing `settings`.
   */
  def best(auctions: Seq[LD2FeeAuctions.Auction],
           pools: Map[String, ArbPool],
           poolBoxes: Map[String, NodeBox],
           height: Int,
           settings: LD2AuctionBuyerConfig,
           excluded: Set[String]): Option[LD2AuctionMempoolPlan] = {
    if (settings.maxErgIn <= TxFee || auctions.isEmpty || pools.isEmpty) return None
    val usablePools = pools.filter { case (nft, p) =>
      sellsForErg(p) && poolBoxes.get(nft).exists(b => b.boxId == p.boxId && !excluded(b.boxId))
    }
    if (usablePools.isEmpty) return None

    val byToken = auctions.iterator
      .filterNot(a => excluded(a.input.id.toString))
      .flatMap(a => a.priceAt(height).map(p => (a, p)))
      .toVector
      .groupBy(_._1.token.id.toString.toLowerCase)

    val plans = byToken.toVector.flatMap { case (tokenHex, group) =>
      val sorted = group
        .sortBy { case (a, price) => (price.toDouble / math.max(1L, a.token.amount).toDouble, a.input.id.toString) }
        .take(settings.maxAuctionsPerTx)
      val matchingPools = usablePools.values.filter(_.y.tokenId.exists(_.equalsIgnoreCase(tokenHex))).toVector
      matchingPools.flatMap { pool =>
        poolBoxes.get(pool.nft).flatMap { poolBox =>
          var acc = Vector.empty[LD2FeeAuctions.Auction]
          var totalTok = 0L
          var totalPrice = 0L
          var bestPlan: Option[LD2AuctionMempoolPlan] = None
          sorted.foreach { case (a, price) =>
            for {
              pl <- Some(price).filter(_.isValidLong).map(_.toLong)
              nt <- Try(Math.addExact(totalTok, a.token.amount)).toOption
              np <- Try(Math.addExact(totalPrice, pl)).toOption
              paid <- Try(Math.addExact(np, TxFee)).toOption if paid <= settings.maxErgIn
            } {
              acc :+= a
              totalTok = nt
              totalPrice = np
              pool.swap(totalTok, xIn = false).foreach { swap =>
                val candidate = LD2AuctionMempoolPlan(acc, swap, poolBox, totalPrice, height)
                if (candidate.net >= settings.minProfitNanoErg &&
                    returns(candidate.net, candidate.paid, settings.minReturnPercent) &&
                    bestPlan.forall(prev => candidate.net > prev.net)) {
                  bestPlan = Some(candidate)
                }
              }
            }
          }
          bestPlan
        }
      }
    }

    plans.sortBy(p => (-p.net, p.auctions.size, p.swap.pool.nft)).headOption
  }

  /**
   * Sign `planned` against `poolBox` and optional wallet `funding` (empty when `planned.net >= MIN_CHANGE`).
   * Re-verifies pool pricing and enforces [[checked]] before returning.
   */
  def sign(ctx: BlockchainContext,
           wallet: NodeWallet,
           scripts: LD2Scripts.Compiled,
           planned: LD2AuctionMempoolPlan,
           poolBox: InputUTXO,
           funding: Seq[InputUTXO],
           settings: LD2AuctionBuyerConfig): SignedTransaction = {
    require(poolBox.id.toString == planned.poolBox.boxId,
      s"Pool box ${planned.poolBox.boxId} reads back as ${poolBox.id}")
    val planSwap = planned.swap
    val swap = planSwap.pool.withBox(poolBox.id.toString).swap(planSwap.amountIn, planSwap.xIn)
      .filter(_.amountOut == planSwap.amountOut)
      .getOrElse(throw new IllegalStateException(s"Pool ${planSwap.pool.nft} no longer pays as priced"))
    val auctionIns = LD2FeeAuctions.buyInputs(planned.auctions, payoutIdx = 1, firstInputIdx = 1)
    val inputs     = (swap.pool.legInput(poolBox, swap, Seq.empty) +: auctionIns) ++ funding
    val height     = math.max(planned.height, TxBuilder.newestInput(inputs))
    val signingCtx = LD2CandidateContext.admission(ctx)
    require(height == signingCtx.getHeight && height == planned.height, "Auction plan is for a different block")
    val poolOut    = swap.pool.legSuccessor(poolBox, swap).setCreationHeight(height)
    val payoutOut  = LD2FeeAuctions.payout(scripts, planned.auctions, height).setCreationHeight(height)

    val ergIn     = inputs.map(_.value).foldLeft(0L)(Math.addExact)
    val ergFixed  = Math.addExact(Math.addExact(poolOut.value, payoutOut.value), TxFee)
    val walletErg = Math.subtractExact(ergIn, ergFixed)
    require(walletErg >= UTXO.MIN_CHANGE, s"Wallet output $walletErg nanoERG is below minimum box value")
    val fundingTokens = tally(funding.flatMap(_.tokens)).toVector.sortBy(_._1)
      .map { case (id, amt) => Token(org.ergoplatform.sdk.ErgoId.create(id), amt) }
    val walletOut = UTXO(wallet.contract, walletErg, fundingTokens).setCreationHeight(height)

    val unsigned = TxBuilder(signingCtx)
      .setInputs(inputs: _*)
      .setDataInputs(swap.pool.dataInputs(signingCtx): _*)
      .setOutputs(poolOut, payoutOut, walletOut, UTXO.feeBox(TxFee).setCreationHeight(height))
      .buildTx(0L, wallet.p2pk)
    val signed = Batcher.withNodeMinimums(signingCtx, wallet.sign(unsigned))
    checked(signed, planned, scripts, funding, wallet.contract, settings)
      .fold(reason => throw new IllegalStateException(reason), _ => signed)
  }

  /**
   * Strict post-signing verification of a broadcast fee-auction purchase: exact 4-output layout,
   * ERG-only `LD2_RollupFeeBox` payout at output 1, wallet output at output 2 with only funding
   * tokens, `TxFee` last, and net gain meeting both `minProfitNanoErg` and `minReturnPercent`.
   */
  def checked(signed: SignedTransaction,
              planned: LD2AuctionMempoolPlan,
              scripts: LD2Scripts.Compiled,
              funding: Seq[InputUTXO],
              wallet: Contract,
              settings: LD2AuctionBuyerConfig): Either[String, (Long, Long)] = {
    val outs = signed.getOutputsToSpend.asScala.toVector
    if (outs.size != 4) Left(s"Expected 4 outputs on fee-auction broadcast, got ${outs.size}")
    else {
      val fundingIn     = funding.map(_.value).foldLeft(0L)(Math.addExact)
      val fundingTokens = tally(funding.flatMap(_.tokens))
      val auctionErg    = planned.auctions.map(_.input.value).foldLeft(0L)(Math.addExact)
      val payoutOut     = outs(1)
      val walletOut     = outs(2)
      val feeOut        = outs(3)
      val paid          = Math.addExact(payoutOut.getValue - auctionErg, feeOut.getValue)
      val net           = walletOut.getValue - fundingIn
      val walletTokens  = walletOut.getTokens.asScala.map(t => t.getId.toString -> t.getValue.longValue).toMap

      if (InputUTXO(payoutOut).contract.ergoTreeHex != scripts.rollupFeeBox.ergoTreeHex || !payoutOut.getTokens.isEmpty)
        Left("Output 1 is not an ERG-only LD2_RollupFeeBox payout")
      else if (InputUTXO(walletOut).contract.ergoTreeHex != wallet.ergoTreeHex)
        Left("Output 2 is not at this wallet")
      else if (walletTokens != fundingTokens)
        Left("Wallet output carries unexpected tokens")
      else if (InputUTXO(feeOut).contract.ergoTreeHex != Contract.FEE.ergoTreeHex || feeOut.getValue != TxFee)
        Left("Output 3 is not the 0.001 ERG miner fee")
      else if (net < settings.minProfitNanoErg)
        Left(s"Signed auction buy nets $net nanoERG, under ${settings.minProfitNanoErg}")
      else if (!returns(net, paid, settings.minReturnPercent))
        Left(s"Signed auction buy nets $net on $paid paid out, under ${settings.minReturnPercent}%")
      else if (paid > settings.maxErgIn)
        Left(s"Signed auction buy pays out $paid, over maxErgIn ${settings.maxErgIn}")
      else Right(net -> paid)
    }
  }

  private def tally(ts: Seq[Token]): Map[String, Long] =
    ts.groupBy(_.id.toString).map { case (id, all) => id -> all.map(_.amount).foldLeft(0L)(Math.addExact) }

  final val Kind = "ld2-auction-broadcast"
  def txId(signed: SignedTransaction): String = CandidateTx.txId(signed)
}

/**
 * Background runner for [[LD2AuctionMempoolArb]], scheduled on the DEX worker dispatcher by
 * `LD2Maintenance` when `lithosdex-v2.auctionBuyer.enabled = true`.
 */
@Singleton
class LD2AuctionBuyer @Inject()(node: NodeContext,
                                config: Configuration,
                                index: LDPoolIndex,
                                poolTracker: PoolTracker,
                                @Named("transaction-engine") walletRef: ActorRef) {

  private val log      = LoggerFactory.getLogger(getClass)
  private val settings = LD2AuctionBuyerConfig(config)
  private val ergoDex  = BatchingConfig(config, CandidateSourceConfig.ErgoDex)
  private val denied   = ergoDex.deniedPools ++ LithosDexBatchingConfig(config).batching.deniedPools
  private val arbIndex = new AtomicReference[Option[ArbIndex]](None)
  private val refused  = new PublicRetryBackoff(512, 120000L)

  private val scriptsOpt = Try(LD2ArbSource.configuredScripts(config, node.getNetwork)).toOption.flatten
  private val hubIdsOpt  = Try(LD2ArbSource.configuredHubIds(config, node.getNetwork)).toOption.flatten

  /** Execute one bounded mempool auction-buying pass. Returns number of accepted broadcasts. */
  def runPass()(implicit ec: ExecutionContext): Int = {
    val scripts = scriptsOpt.getOrElse(return 0)
    if (!settings.enabled || settings.maxErgIn <= LD2AuctionMempoolArb.TxFee) return 0
    val api = node.getNodeApi

    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val rawAuctions = LD2FeeCollection.confirmedAuctions(api, ctx, scripts)
      val parsed = rawAuctions.flatMap(LD2FeeAuctions.parse(_, scripts).toOption)
        .filter(_.priceAt(height).isDefined)
      if (parsed.isEmpty) return 0
      val parent = LD2CandidateContext.parentId(ctx)

      // Gather ErgoDEX + V1 ERG pools from PoolTracker, plus authenticated V2 ERG pools via LDPoolIndex.
      val poolsMap = scala.collection.mutable.HashMap.empty[String, ArbPool]
      val boxesMap = scala.collection.mutable.HashMap.empty[String, NodeBox]

      poolTracker.latest.filter(_.headerId.equalsIgnoreCase(parent)).foreach { tracked =>
        Try {
          val next = ArbDiscovery.index(ctx, tracked, arbIndex.get, ergoDex, denied, {
            case PoolDeployment.LithosDexNative(c) => LDDeployments.vaultStands(api, c)
            case PoolDeployment.LithosDexToken(c)  => LDDeployments.vaultStands(api, c)
            case _ => true
          })
          arbIndex.set(Some(next))
          next.parsed.foreach { case (nft, entry) =>
            if (LD2AuctionMempoolArb.sellsForErg(entry.pool)) {
              poolsMap.put(nft, entry.pool)
              boxesMap.put(nft, entry.box)
            }
          }
        }.failed.foreach(ex => log.warn(s"V2 auction buyer could not read tracked pools: ${ex.getMessage}"))
      }

      // Also include V2 full-range & CL ERG pools matching the live auction tokens in one batched lookup.
      val wantedTokens = parsed.iterator.map(_.token.id.toString.toLowerCase).toSet
      Try {
        val singleton = index.v2Singleton(ctx, scripts).get.getOrElse(throw new IllegalStateException("no singleton"))
        val emission = api.unspentBoxesByTokenId(scripts.protocol.emissionNft.toString, Paging(0, 2),
          SortDirection.Desc, MempoolOptions.ConfirmedOnly).get.headOption
          .getOrElse(throw new IllegalStateException("no emission box")).box.toInputUTXO(ctx)
        val gate = LD2PublicGate.load(api, ctx, emission, singleton.input, scripts.protocol.gate.ergoTreeHex).get
        val hub  = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
        val frs  = index.v2FullRanges(ctx, scripts).get._1
        val cls  = index.v2Positions(ctx, scripts).get._1
        val relevant = (hub ++ frs ++ cls).filter(p =>
          p.xIsErg && wantedTokens(p.tokenY.toString.toLowerCase) && !poolsMap.contains(p.id.toString)
        )
        if (relevant.nonEmpty) {
          val fetched = api.boxesWithPoolByIds(relevant.map(_.input.id.toString).distinct).get
            .map(b => b.boxId -> b).toMap
          relevant.foreach { p =>
            val id = p.id.toString
            if (!poolsMap.contains(id)) {
              fetched.get(p.input.id.toString).foreach { nodeBox =>
                poolsMap.put(id, LithosDexV2ArbPool(p, gate, height))
                boxesMap.put(id, nodeBox)
              }
            }
          }
        }
      }.failed.foreach(ex => log.warn(s"V2 public pools unavailable for auction buyer: ${ex.getMessage}"))

      val observed = CompleteMempool.observe(walletRef, api, 40.seconds, "fee auction")
      val snapshot = observed.snapshot.get
      require(snapshot.anchor == parent, "Fee auction parent changed")
      var skip = snapshot.spent ++ PublicTxRetry.heldInputs(walletRef)
      val broadcaster = new EngineBroadcast(walletRef, api)
      val fundingHelper = EngineFunding(walletRef, EngineFunding.askTimeout(config), ec)
      var sent = 0
      var attempts = 0
      var going = true
      val limit = settings.maxPerPass.max(0).min(32)
      val deadline = 8.seconds.fromNow

      while (going && sent < limit && attempts < limit * 2 && observed.fresh && deadline.hasTimeLeft()) {
        LD2AuctionMempoolArb.best(parsed, poolsMap.toMap, boxesMap.toMap, height, settings, skip) match {
          case None => going = false
          case Some(planned) =>
            attempts += 1
            skip ++= planned.auctionIds
            poolsMap.remove(planned.swap.pool.nft)
            val key = (planned.auctionIds.sorted ++ Seq(planned.poolBox.boxId, planned.totalPrice.toString) ++
              planned.swap.pool.dataInputs(ctx).map(_.id.toString)).mkString("/")
            if (!refused.blocked(key)) {
              val needsFunding = planned.net < UTXO.MIN_CHANGE
              val allocation = if (needsFunding) Some(fundingHelper.reserve(UTXO.MIN_CHANGE, Seq.empty)) else None
              val result = try {
                val poolIn = planned.poolBox.toInputUTXO(ctx)
                val signed = LD2AuctionMempoolArb.sign(ctx, node.getNodeWallet, scripts, planned, poolIn,
                  allocation.fold(Seq.empty[InputUTXO])(_.inputs), settings)
                val outcome = broadcaster.send(signed, allocation.toSeq, LD2AuctionMempoolArb.Kind,
                  () => deadline.hasTimeLeft(), Some(observed), allocation.map(_ => PublicTxRetry.Window(from = height)))
                Success(outcome)
              } catch {
                case scala.util.control.NonFatal(ex) =>
                  allocation.foreach(_.release())
                  Failure(ex)
              }
              result match {
                case Success(r) if r.outcome == EngineBroadcast.Accepted =>
                  sent += 1
                  log.info(s"Broadcast V2 fee-auction buy ${r.txId} (${planned.auctions.size} auction(s), " +
                    s"net ${planned.net} nanoERG on ${planned.paid} paid)")
                case Success(r) =>
                  if (r.outcome == EngineBroadcast.Rejected) refused.failed(key)
                  log.warn(s"V2 fee-auction buy was ${r.outcome}: ${r.reason.getOrElse("no reason")}")
                case Failure(ex) =>
                  if (observed.fresh && deadline.hasTimeLeft()) refused.failed(key)
                  log.warn(s"V2 fee-auction buy skipped: ${ex.getMessage}")
              }
            }
        }
      }
      sent
    }
  }

}
