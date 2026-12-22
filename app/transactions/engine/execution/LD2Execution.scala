package transactions.engine.execution

import akka.actor.{ActorRef, ActorSystem}
import api.LDPoolIndex
import api.LithosApiErrors._
import configs.NodeContext
import lithosdex.v2._
import lithosdex.{LDGenesisBuilder, LDHelpers}
import node.MutationConversions._
import node.NodeError
import node.model.{IndexedBox, IndexedTransaction, MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json._
import transactions.batching.lithosdex.{LD2ArbSource, LD2MewPools, LD2VenueRoster, LDBoxes, LDDeployments}
import transactions.engine.{EngineBroadcast, PublicTxRetry}
import transactions.engine.wallet.{EngineFunding, FundingAllocation}
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import javax.inject.{Inject, Named, Singleton}
import scala.collection.JavaConverters._
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/**
 * Execution layer backing the opt-in `/dex/v2` HTTP routes and scheduled V2 maintenance passes
 * under [[LD2Scripts]].
 *
 * Shares the wallet reservation actor (`transaction-engine`) and DEX mutation serialization lock
 * (`DexAPIExecution.mutating`) with V1 routes. All reads and writes evaluate against the upcoming
 * block height (`parentHeight + 1`) via [[LD2CandidateContext.upcoming]].
 */
@Singleton
class LD2Execution @Inject()(node: NodeContext,
                             index: LDPoolIndex,
                             config: Configuration,
                             system: ActorSystem,
                             @Named("transaction-engine") engine: ActorRef) {

  private val minerFee: Long = Parameters.MinFee
  // Order defaults: a public executor's fee, the drop bound, and the margin a quoted LIT fee keeps
  // over the tier's least value, so it still clears if LIT falls before the order settles.
  private val DefaultPublicExecFeeErg: Long       = 3000000L
  private val DefaultPublicOrderExpiryBlocks: Int = 720
  private val DefaultMaxDropBps: Long             = 200L
  private val LitFeeCushionBps: Long              = 400L
  /** Slippage a suggested order minimum allows below the best executable quote, when the caller names none. */
  private val DefaultSlippageBps: Long            = 50L
  // Below this input value a chain's fixed execution fees usually outweigh what its route gains.
  private val SmallChainErg: Long                 = 20L * Parameters.OneErg
  // A stream's chunks: each is one input and two outputs of some batch, so more only adds rent.
  private val MaxStreamChunks: Int                = 720
  /** Fills a limit order is split into when its caller names no minimum fill. */
  private val DefaultLimitFills: Long             = 10L
  /** Blocks a limit order rests before it expires when its caller names no expiry: 30 days. */
  private val DefaultLimitExpiryBlocks: Int       = 21600
  private val MaxProvisionRenewalReads: Int       = 32
  private val MaxAdvancedCreationsPerPass: Int    = 4
  // Creation boxes that could not be signed through their stages, read past on later passes.
  private val MaxUnadvanceable: Int               = 1024
  private val unadvanceable = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
  private val CreationStepNames: Vector[String]   = Vector(
    "request", "stage-0-pool-nft", "stage-1-vault-nft", "stage-2-provision-token", "stage-3-create"
  )

  private val logger         = LoggerFactory.getLogger(getClass)
  private lazy val wallet    = node.getNodeWallet
  private lazy val funding   = EngineFunding(engine, EngineFunding.askTimeout(config), system.dispatcher)
  private lazy val scriptsOpt: Option[LD2Scripts.Compiled] = LD2ArbSource.configuredScripts(config, node.getNetwork)
  private lazy val hubIdsOpt: Option[LD2Scripts.FullRangeIds] = LD2ArbSource.configuredHubIds(config, node.getNetwork)
  private lazy val listV1Hub: Boolean =
    config.getOptional[Boolean]("lithosdex-v2.settlement.listV1Hub").getOrElse(LD2ArbSource.DefaultListV1Hub)
  private lazy val configuredPools = new LD2VenueRoster.ConfiguredPools(LD2ArbSource.configuredLegacyVenues(config))

  private def nodeApi = node.getNodeApi

  private def requireScripts: LD2Scripts.Compiled =
    scriptsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 settlement deployment is configured"))

  private def requireHubIds: LD2Scripts.FullRangeIds =
    hubIdsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 hub is configured"))

  private def clientEnabled: Boolean = configs.LD2ClientConfig(config).enabled

  private def requireClientEnabled(): Unit =
    if (!clientEnabled) {
      throw LithosNotFound("LithosDex V2 client routes are disabled")
    }

  // ── Discovery & read endpoints ─────────────────────────────────────────────────────────────────

  /**
   * `GET /dex/v2/pools`: list the authenticated V2 hub (if configured), genesis-proven full-range
   * pools such as LIT/X, and bounded CL positions.
   */
  def pools(): JsObject = withUpcomingContext { ctx =>
    val scripts                           = requireScripts
    val (discoveredFullRange, frTruncated) = index.v2FullRanges(ctx, scripts).get
    val (discoveredPositions, truncated)  = index.v2Positions(ctx, scripts).get
    val canonicalHub                      = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val allUniquePools                    = deduplicateByPoolId(canonicalHub ++ discoveredFullRange ++ discoveredPositions)

    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "truncated"       -> (truncated || frTruncated),
      "pools"           -> allUniquePools.map(serializePoolView)
    )
  }

  /** `GET /dex/v2/pools/:poolId`: fetch one authenticated V2 full-range pool or CL position by identity token ID. */
  def pool(poolId: String): JsObject = withUpcomingContext { ctx =>
    serializePoolView(fetchAuthenticatedPool(ctx, requireScripts, poolId))
  }

  /**
   * `GET /dex/v2/hub/provisions/:boxId`: a full-range provision's shares, principal and accrued fees,
   * on the hub or any genesis-proven full-range pool, found by the provision token its box holds.
   */
  def provision(boxId: String): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    val id      = parseHexId(boxId).toString
    val box = nodeApi.indexedBoxById(id).get.filterNot(_.isSpent).map(_.box)
      .orElse(nodeApi.unconfirmedOutputByBoxId(id).get)
      .getOrElse(throw LithosNotFound(s"No live V2 provision $id"))
    fullRangePools(ctx, scripts).collectFirst {
      case (pool, ids) if box.assets.exists(_.tokenId.equalsIgnoreCase(ids.provisionToken.toString)) =>
        provisionJson(pool, fetchAuthenticatedProvision(ctx, scripts, ids, id), ctx.getHeight)
    }.getOrElse(throw LithosNotFound(s"No live V2 provision $id"))
  }

  // ── Public swap quoting & atomic execution ─────────────────────────────────────────────────────

  /** `POST /dex/v2/swap/check` (`send = false`) and `POST /dex/v2/swap` (`send = true`). */
  def swap(body: JsObject, send: Boolean): JsObject = {
    def runSwap(ctx: BlockchainContext): JsObject = {
      val scripts          = requireScripts
      val amountIn         = requirePositiveLong(body, "amountIn")
      val tokenInOpt       = parseAssetOpt(requireField[String](body, "tokenIn"))
      val defaultLit       = scripts.protocol.litId
      val tokenOutOpt      = optionalField[String](body, "tokenOut").map(parseAssetOpt)
        .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
      require(tokenInOpt != tokenOutOpt, "tokenIn and tokenOut must differ")

      val requestedPoolIds = optionalField[Vector[String]](body, "poolIds").getOrElse(Vector.empty)
      require(requestedPoolIds.size <= LD2Routes.MaxPools, s"Select up to ${LD2Routes.MaxPools} pools")

      def matchesPair(pool: LD2Swaps.Pool): Boolean =
        (pool.tokenX == tokenInOpt && Some(pool.tokenY) == tokenOutOpt) ||
        (Some(pool.tokenY) == tokenInOpt && pool.tokenX == tokenOutOpt)

      val candidatePools =
        if (requestedPoolIds.nonEmpty) {
          deduplicateByPoolId(requestedPoolIds.map(fetchAuthenticatedPool(ctx, scripts, _))).filter(matchesPair)
        } else {
          val (discoveredPositions, _) = index.v2Positions(ctx, scripts).get
          val (discoveredFullRange, _) = index.v2FullRanges(ctx, scripts).get
          val canonicalHub = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).filter(matchesPair).toVector
          val hubIds = canonicalHub.map(_.id).toSet
          val matchingOthers = deduplicateByPoolId((discoveredFullRange ++ discoveredPositions)
            .filter(p => matchesPair(p) && !hubIds(p.id)))
            .sortBy(p => (-(if (p.tokenX == tokenInOpt) p.reserves.realY else p.reserves.realX), p.id.toString))
            .take(LD2Routes.MaxPools - canonicalHub.size)
          canonicalHub ++ matchingOthers
        }

      require(candidatePools.nonEmpty, "No authenticated V2 pools match the requested pair")
      val refX = candidatePools.head.tokenX
      val refY = candidatePools.head.tokenY
      val alignedPools = candidatePools.filter(p => p.tokenX == refX && p.tokenY == refY)
      val xIn = refX == tokenInOpt

      val selectedLegs = LD2Routes.select(alignedPools, amountIn, xIn)
        .getOrElse(throw LithosUnprocessable("The selected positions have no executable public quote"))
      val totalOutput = LD2Routes.total(selectedLegs).toLong

      val defaultExpiryHeight = ctx.getHeight + DefaultPublicOrderExpiryBlocks
      val publicExecFeeErg    = optionalField[String](body, "publicExecFeeErg")
        .map(parseRawLong(_, "publicExecFeeErg")).getOrElse(DefaultPublicExecFeeErg)
      val tradedLegs = selectedLegs.filter(_.in > 0L)
      val feeIn      = tradedLegs.map(l => BigInt(l.in) * (10000L - l.pool.publicFeeNum)).sum
      val effBps     = if (amountIn > 0L) (feeIn / amountIn).toLong else 0L
      // Impact against the best pool's spot price, the fee taken out first
      val bestSpot = alignedPools.map { p =>
        val sx = BigDecimal(p.reserves.realX) + BigDecimal(p.reserves.virtualX)
        val sy = BigDecimal(p.reserves.realY) + BigDecimal(p.reserves.virtualY)
        if (sx <= 0 || sy <= 0) BigDecimal(0) else if (xIn) sy / sx else sx / sy
      }.max
      val grossAtSpot = BigDecimal(amountIn) * bestSpot * (10000 - effBps) / 10000
      val impact =
        if (grossAtSpot <= 0) 0L
        else ((grossAtSpot - totalOutput) * 10000 / grossAtSpot).max(0).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong
      val quoteJson = Json.obj(
        "amountIn"            -> amountIn.toString,
        "amountOut"           -> totalOutput.toString,
        "tokenIn"             -> formatAsset(tokenInOpt),
        "tokenOut"            -> formatAsset(tokenOutOpt),
        "publicExecFeeErg"    -> publicExecFeeErg.toString,
        "defaultExpiryHeight" -> defaultExpiryHeight,
        "effectiveFeeBps"     -> effBps,
        "poolFeeAmountIn"     -> (feeIn / 10000).toString,
        "priceImpactBps"      -> impact,
        "legs"                -> selectedLegs.map { leg =>
          Json.obj(
            "poolId"          -> leg.pool.id.toString,
            "poolBoxId"       -> leg.pool.input.id.toString,
            "kind"            -> (if (leg.pool.isCL) "CL" else if (hubIdsOpt.exists(_.poolNft == leg.pool.id)) "hub" else "full-range"),
            "amountIn"        -> leg.in.toString,
            "amountOut"       -> leg.out.toString,
            "shareBps"        -> (BigInt(leg.in) * 10000 / amountIn).toLong,
            "publicFeeBps"    -> (10000L - leg.pool.publicFeeNum),
            "protectedFeeBps" -> (10000L - leg.pool.protectedFeeNum)
          )
        }
      )

      if (!send) {
        quoteJson
      } else {
        val minOutput = requirePositiveLong(body, "minOutput")
        if (totalOutput < minOutput) {
          throw LithosUnprocessable("The V2 quote is below minOutput")
        }

        // Public swaps default to order boxes so fallback executors rebuild them across Lithos blocks.
        // Callers can still request a direct Op 0 swap with `direct: true` or legacy `expectedPoolBoxIds`.
        val directSwap = optionalField[Boolean](body, "direct").getOrElse(
          !optionalField[Boolean](body, "asOrder").contains(true) &&
          optionalField[Vector[String]](body, "expectedPoolBoxIds").isDefined
        )

        if (!directSwap) {
          val expiryHeight = optionalField[Int](body, "expiryHeight").getOrElse(defaultExpiryHeight)
          require(expiryHeight > ctx.getHeight, "Order expiry must be after the execution height")
          val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
            throw LithosBadRequest("Wallet contract cannot sign order cancellation")
          )
          val terms = LD2Orders.Terms(
            tokenIn = tokenInOpt,
            tokenOut = tokenOutOpt,
            amountIn = amountIn,
            minOut = minOutput,
            maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps),
            lithosExecFeeErg = 0L,
            publicExecFeeErg = publicExecFeeErg,
            lithosExecFeeLit = 0L,
            fallbackHeight = ctx.getHeight,
            expiryHeight = expiryHeight,
            venues = selectedLegs.map(_.pool.id)
          )
          val orderBox = LD2Orders.fund(scripts, wallet.contract, cancelProp, terms)
          val orderPlan = LD2Custody.Plan(Math.addExact(orderBox.value, minerFee), orderBox.tokens, inputs =>
            TxBuilder(ctx).setInputs(inputs: _*).setOutputs(orderBox, UTXO.feeBox(minerFee)).buildTx(0L, wallet.p2pk)
          )
          val result = quoteJson ++ Json.obj(
            "mode"           -> "order",
            "fallbackHeight" -> terms.fallbackHeight,
            "expiryHeight"   -> terms.expiryHeight
          ) ++ reserveSignAndBroadcast(orderPlan, "public-swap-order", Vector("orderBoxId"),
            Some(PublicTxRetry.Window(until = terms.expiryHeight)))
          journalPlacement(result, "orderBoxId", boxId =>
            orderEntry(boxId, "public", terms, totalOutput, (result \ "txId").as[String], ctx.getHeight))
          if ((result \ "outcome").asOpt[String].contains(EngineBroadcast.Accepted)) {
            engine ! state.synchronization.CompleteMempool.Refresh
            system.eventStream.publish(PublicTxRetry.Recheck)
          }
          result
        } else {
          val expectedBoxIdsRaw = requireField[Vector[String]](body, "expectedPoolBoxIds")
          require(expectedBoxIdsRaw.size <= LD2Routes.MaxPools, "The V2 route contains too many expected boxes")

          val expectedBoxIds = expectedBoxIdsRaw.map(parseHexId(_).toString)
          val actualBoxIds   = selectedLegs.map(_.pool.input.id.toString)
          if (expectedBoxIds != actualBoxIds) {
            throw LithosStateChanged("The V2 route changed. Refresh the quote and retry")
          }

          val gate = loadPublicGate(ctx, scripts)
          val requiredErg = tokenInOpt match {
            case None => Math.addExact(amountIn, 2L * minerFee)
            case Some(_) =>
              if (tokenOutOpt.isEmpty) minerFee + math.max(minerFee - totalOutput, 0L)
              else 2L * minerFee
          }
          val requiredTokens = tokenInOpt.map(Token(_, amountIn)).toSeq
          val swapPlan = LD2Custody.Plan(
            erg = requiredErg,
            tokens = requiredTokens,
            build = fundingInputs => LD2Routes.build(
              ctx, selectedLegs, xIn, fundingInputs, gate, wallet.p2pk
            )
          )

          quoteJson ++ Json.obj("mode" -> "direct") ++ reserveSignAndBroadcast(swapPlan, "swap",
            retry = Some(PublicTxRetry.Window()))
        }
      }
    }

    if (send) withMutationLock("swap")(runSwap) else withUpcomingContext(runSwap)
  }

  // ── Customer orders ──────────────────────────────────────────────────────────────────────────

  /** Fund a wallet-owned `LD2_Order` naming one or more venues on the pair. */
  def placeOrder(body: JsObject): JsObject = withMutationLock("place order") { ctx =>
    val scripts    = requireScripts
    val defaultLit = scripts.protocol.litId
    val tokenInOpt = parseAssetOpt(requireField[String](body, "tokenIn"))
    val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
      .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
    lazy val singletonOpt = index.v2Singleton(ctx, scripts).get
    lazy val liveV1Hub    = v1Hub(ctx, scripts, singletonOpt)
    val venues     = optionalField[Vector[String]](body, "venues")
      .orElse(optionalField[String](body, "poolId").map(Vector(_)))
      .map(_.map(parseHexId))
      .getOrElse(defaultVenues(ctx, scripts, tokenInOpt, tokenOutOpt, liveV1Hub))
    // A protected order fills only in a Lithos block's settlement unless it names a fallback height;
    // a normal one is public from the current height and never settles.
    val isProtected    = optionalField[Boolean](body, "protected").getOrElse(false)
    val fallbackHeight = optionalField[Int](body, "publicFallbackHeight")
      .getOrElse(if (isProtected) 0 else ctx.getHeight)
    // A protected order pays one of two Lithos fee tiers: ERG only, or less ERG plus LIT worth at
    // least the tier's value at the listed ERG/LIT midpoint.
    val paysLit = optionalField[String](body, "feeTier").getOrElse("erg") match {
      case "erg" => false
      case "lit" => true
      case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
    }
    if (paysLit && !isProtected) throw LithosBadRequest("Only a protected order pays a Lithos fee in LIT")
    if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
      throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
    }
    lazy val params = singletonOpt.map(_.params).getOrElse(
      throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
    lazy val ergLit = ergLitEntries(ctx, scripts, liveV1Hub)
    val lithosExecFeeErg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
      .getOrElse(if (!isProtected) 0L else if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
    val lithosExecFeeLit =
      if (!paysLit) 0L
      else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
        LD2Settlement.litFeeQuote(params, ergLit, defaultLit.getBytes, LitFeeCushionBps).getOrElse(
          throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))
    val publicExecFeeErg = optionalField[String](body, "publicExecFeeErg")
      .fold(if (fallbackHeight > 0) DefaultPublicExecFeeErg else 0L)(parseRawLong(_, "publicExecFeeErg"))
    val maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps)

    val terms = LD2Orders.Terms(
      tokenIn = tokenInOpt,
      tokenOut = tokenOutOpt,
      amountIn = requirePositiveLong(body, "amountIn"),
      minOut = requirePositiveLong(body, "minOutput"),
      maxDropBps = maxDropBps,
      lithosExecFeeErg = lithosExecFeeErg,
      publicExecFeeErg = publicExecFeeErg,
      lithosExecFeeLit = lithosExecFeeLit,
      fallbackHeight = fallbackHeight,
      expiryHeight = requireField[Int](body, "expiryHeight"),
      venues = venues
    )
    if (isProtected && !terms.feeTierMet(params, if (paysLit) ergLit else Seq.empty, defaultLit)) {
      throw LithosBadRequest(
        if (paysLit) s"The LIT tier needs at least ${params.minLitTierErg} nanoERG and LIT worth ${params.minLitFeeValueErg} nanoERG"
        else s"A protected order needs a Lithos execution fee of at least ${params.minLithosFeeErg} nanoERG")
    }
    require(terms.expiryHeight > ctx.getHeight, "Order expiry must be after the execution height")

    val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
      throw LithosBadRequest("Wallet contract cannot sign order cancellation")
    )
    val orderBox = LD2Orders.fund(scripts, wallet.contract, cancelProp, terms)
    val plan = LD2Custody.Plan(Math.addExact(orderBox.value, minerFee), orderBox.tokens, inputs =>
      TxBuilder(ctx).setInputs(inputs: _*).setOutputs(orderBox, UTXO.feeBox(minerFee)).buildTx(0L, wallet.p2pk)
    )

    val result = reserveSignAndBroadcast(plan, "place-order", Vector("orderBoxId"),
      Some(PublicTxRetry.Window(until = terms.expiryHeight))) ++ Json.obj(
      "lithosExecFeeErg" -> lithosExecFeeErg.toString,
      "lithosExecFeeLit" -> lithosExecFeeLit.toString,
      "venues"           -> venues.map(_.toString)
    )
    journalPlacement(result, "orderBoxId", boxId => orderEntry(boxId, if (isProtected) "protected" else "public",
      terms, optionalField[String](body, "expectedOut").flatMap(v => Try(v.toLong).toOption).getOrElse(0L),
      (result \ "txId").as[String], ctx.getHeight))
    if (fallbackHeight > 0 && (result \ "outcome").asOpt[String].contains(EngineBroadcast.Accepted)) {
      engine ! state.synchronization.CompleteMempool.Refresh
      system.eventStream.publish(PublicTxRetry.Recheck)
    }
    result
  }

  private def orderEntry(boxId: String, mode: String, terms: LD2Orders.Terms, expectedOut: Long, txId: String,
                         height: Int, companion: Option[String] = None): LD2OrderJournal.Entry =
    LD2OrderJournal.Entry(
      rootId = boxId, kind = "order", mode = mode, tokenIn = formatAsset(terms.tokenIn),
      tokenOut = formatAsset(terms.tokenOut), amountIn = terms.amountIn, minOutput = terms.minOut,
      expectedOut = expectedOut, placementTxId = txId, placedHeight = height, expiryHeight = terms.expiryHeight,
      fallbackHeight = terms.fallbackHeight, feeTier = if (terms.lithosExecFeeLit > 0L) "lit" else "erg",
      lithosExecFeeErg = terms.lithosExecFeeErg, lithosExecFeeLit = terms.lithosExecFeeLit,
      publicExecFeeErg = terms.publicExecFeeErg, venues = terms.venues.map(_.toString), currentBoxId = boxId,
      companionOrderId = companion)

  /**
   * `POST /dex/v2/streams/check` (`send = false`) and `POST /dex/v2/streams` (`send = true`): plan,
   * and with `send` fund, a wallet-owned `LD2_StreamOrder` selling `amountIn` in equal chunks, one
   * per Lithos settlement fill. Defaults: 24 chunks, one block between fills, the pair's
   * full-range pools as venues, the ERG-only fee tier per chunk.
   */
  def placeStream(body: JsObject, send: Boolean): JsObject = {
    def run(ctx: BlockchainContext): JsObject = {
      val scripts    = requireScripts
      val defaultLit = scripts.protocol.litId
      val tokenInOpt = parseAssetOpt(requireField[String](body, "tokenIn"))
      val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
        .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
      if (tokenInOpt == tokenOutOpt) throw LithosBadRequest("tokenIn and tokenOut must differ")
      lazy val singletonOpt = index.v2Singleton(ctx, scripts).get
      lazy val live = planningVenues(ctx, scripts, singletonOpt)
      lazy val params = singletonOpt.map(_.params).getOrElse(
        throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
      lazy val ergLit = LD2Settlement.ergLitEntries(live.map(_.entry), defaultLit.getBytes)

      val chunks   = optionalField[Int](body, "chunks").getOrElse(LD2Streams.DefaultChunks)
      val interval = optionalField[Int](body, "minInterval").getOrElse(LD2Streams.DefaultMinInterval)
      if (chunks < 1 || chunks > MaxStreamChunks) throw LithosBadRequest(s"chunks must be between 1 and $MaxStreamChunks")
      if (interval < 1) throw LithosBadRequest("minInterval must be at least 1")
      val amountIn = requirePositiveLong(body, "amountIn")
      val chunkIn  = amountIn / chunks
      if (chunkIn <= 0L) throw LithosBadRequest("amountIn is smaller than one raw unit per chunk")
      val minOutput   = requirePositiveLong(body, "minOutput")
      val chunkMinOut = math.max(1L, (minOutput + chunks - 1) / chunks)
      val startHeight = optionalField[Int](body, "startHeight").getOrElse(ctx.getHeight)
      if (startHeight < ctx.getHeight) throw LithosBadRequest("startHeight is in the past")
      val expiryHeight = optionalField[Int](body, "expiryHeight").getOrElse(
        startHeight + math.max(DefaultPublicOrderExpiryBlocks, chunks * math.max(interval, 6) * 5))
      if (expiryHeight <= startHeight) throw LithosBadRequest("Stream expiry must be after its start height")

      val paysLit = optionalField[String](body, "feeTier").getOrElse("erg") match {
        case "erg" => false
        case "lit" => true
        case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
      }
      if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
        throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
      }
      val lithosExecFeeErg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
        .getOrElse(if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
      val lithosExecFeeLit =
        if (!paysLit) 0L
        else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
          LD2Settlement.litFeeQuote(params, ergLit, defaultLit.getBytes, LitFeeCushionBps).getOrElse(
            throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))
      val requested = optionalField[Vector[String]](body, "venues").map(_.map(parseHexId))
      val venues = requested.getOrElse(stableReferences(live, tokenInOpt, tokenOutOpt).getOrElse(
        throw LithosBadRequest("No full-range pool on this pair. Name the order's venues")))

      val terms = Try(LD2Streams.Terms(
        tokenIn = tokenInOpt,
        tokenOut = tokenOutOpt,
        chunkIn = chunkIn,
        chunkMinOut = chunkMinOut,
        maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps),
        lithosExecFeeErg = lithosExecFeeErg,
        lithosExecFeeLit = lithosExecFeeLit,
        chunksLeft = chunks,
        nextFillHeight = startHeight,
        minInterval = interval,
        expiryHeight = expiryHeight,
        venues = venues
      )).recover { case ex: IllegalArgumentException => throw LithosBadRequest(ex.getMessage) }.get
      if (!terms.chunkTerms.feeTierMet(params, ergLit, defaultLit)) {
        throw LithosBadRequest(
          if (paysLit) s"The LIT tier needs at least ${params.minLitTierErg} nanoERG and LIT worth ${params.minLitFeeValueErg} nanoERG per chunk"
          else s"A stream needs a Lithos execution fee of at least ${params.minLithosFeeErg} nanoERG per chunk")
      }
      if (tokenOutOpt.isEmpty && chunkMinOut < LD2Streams.PayoutBoxErg) {
        throw LithosBadRequest(s"Buying ERG, each chunk's minimum output must be at least ${LD2Streams.PayoutBoxErg} nanoERG")
      }

      val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
        throw LithosBadRequest("Wallet contract cannot sign stream cancellation"))
      val streamBox = LD2Streams.fund(scripts, wallet.contract, cancelProp, terms)
      val totalIn = Math.multiplyExact(chunkIn, chunks.toLong)
      def quoteOf(amount: Long): Option[DirectQuote] = singletonOpt.flatMap(s =>
        directQuote(live, s, tokenInOpt, tokenOutOpt, amount, requested))
      // Every chunk only gets today's price if the pools refill in between. Selling it all at once counts the
      // stream's own price impact: about what it buys if nobody else trades.
      val chunkQuote = quoteOf(chunkIn)
      val refilledOut = chunkQuote.map(q => BigInt(q.amountOut) * chunks)
      val atOnceOut = for (most <- refilledOut; q <- if (chunks == 1) chunkQuote else quoteOf(totalIn))
        yield most.min(BigInt(q.amountOut))
      val quoteJson = chunkQuote.fold(Json.obj(
        "estimatedChunkOut" -> JsNull, "estimatedTotalOut" -> JsNull, "estimatedOutAtOnce" -> JsNull,
        "priceImpactBps" -> JsNull, "effectiveFeeBps" -> JsNull, "legs" -> Json.arr())) { q =>
        Json.obj(
          "estimatedChunkOut" -> q.amountOut.toString,
          "estimatedTotalOut" -> refilledOut.map(_.toString),
          "estimatedOutAtOnce" -> atOnceOut.map(_.toString),
          "priceImpactBps"    -> q.priceImpactBps,
          "effectiveFeeBps"   -> q.effectiveFeeBps,
          "legs"              -> legsJson(q.legs, chunkIn))
      }
      val summary = quoteJson ++ Json.obj(
        "executionHeight"  -> ctx.getHeight,
        "chunks"           -> chunks,
        "chunkIn"          -> chunkIn.toString,
        "chunkMinOut"      -> chunkMinOut.toString,
        "amountIn"         -> totalIn.toString,
        "minInterval"      -> interval,
        "startHeight"      -> startHeight,
        "expiryHeight"     -> expiryHeight,
        "maxDropBps"       -> terms.maxDropBps,
        "lithosExecFeeErg" -> lithosExecFeeErg.toString,
        "lithosExecFeeLit" -> lithosExecFeeLit.toString,
        "streamValue"      -> streamBox.value.toString,
        "venues"           -> venues.map(_.toString)
      )
      if (!send) summary
      else {
        val plan = LD2Custody.Plan(Math.addExact(streamBox.value, minerFee), streamBox.tokens, inputs =>
          TxBuilder(ctx).setInputs(inputs: _*).setOutputs(streamBox, UTXO.feeBox(minerFee)).buildTx(0L, wallet.p2pk))
        val result = reserveSignAndBroadcast(plan, "place-stream", Vector("streamBoxId")) ++ summary
        journalPlacement(result, "streamBoxId", boxId => LD2OrderJournal.Entry(
          rootId = boxId, kind = "stream", mode = "protected", tokenIn = formatAsset(tokenInOpt),
          tokenOut = formatAsset(tokenOutOpt), amountIn = totalIn,
          minOutput = Math.multiplyExact(chunkMinOut, chunks.toLong),
          expectedOut = atOnceOut.orElse(refilledOut).filter(_.isValidLong).fold(0L)(_.toLong),
          placementTxId = (result \ "txId").as[String], placedHeight = ctx.getHeight, expiryHeight = expiryHeight,
          fallbackHeight = 0, feeTier = if (paysLit) "lit" else "erg", lithosExecFeeErg = lithosExecFeeErg,
          lithosExecFeeLit = lithosExecFeeLit, publicExecFeeErg = 0L, venues = venues.map(_.toString),
          chunksTotal = chunks, currentBoxId = boxId))
        result
      }
    }
    if (send) withMutationLock("stream")(run) else withUpcomingContext(run)
  }

  /**
   * `POST /dex/v2/limits/check` (`send = false`) and `POST /dex/v2/limits` (`send = true`): plan, and
   * with `send` fund, a wallet-owned limit order under `LD2_StreamOrder` selling `amountIn` for at
   * least `minOutput`, in Lithos settlement fills of any size at that rate or better. Defaults: a
   * minimum fill of a tenth, one block between fills, 30 days to expiry, the pair's full-range
   * pools as venues, the ERG-only fee tier per fill.
   */
  def placeLimit(body: JsObject, send: Boolean): JsObject = {
    def run(ctx: BlockchainContext): JsObject = {
      val scripts    = requireScripts
      val defaultLit = scripts.protocol.litId
      val tokenInOpt = parseAssetOpt(requireField[String](body, "tokenIn"))
      val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
        .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
      if (tokenInOpt == tokenOutOpt) throw LithosBadRequest("tokenIn and tokenOut must differ")
      lazy val singletonOpt = index.v2Singleton(ctx, scripts).get
      lazy val live = planningVenues(ctx, scripts, singletonOpt)
      lazy val params = singletonOpt.map(_.params).getOrElse(
        throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
      lazy val ergLit = LD2Settlement.ergLitEntries(live.map(_.entry), defaultLit.getBytes)

      val amountIn  = requirePositiveLong(body, "amountIn")
      val minOutput = requirePositiveLong(body, "minOutput")
      val minFill = optionalField[String](body, "minFill").map(parseRawLong(_, "minFill"))
        .getOrElse(math.max(1L, (amountIn + DefaultLimitFills - 1L) / DefaultLimitFills))
      if (minFill <= 0L || minFill > amountIn) throw LithosBadRequest("minFill must be between 1 and amountIn")
      val interval = optionalField[Int](body, "minInterval").getOrElse(LD2Streams.DefaultMinInterval)
      if (interval < 1) throw LithosBadRequest("minInterval must be at least 1")
      val startHeight = optionalField[Int](body, "startHeight").getOrElse(ctx.getHeight)
      if (startHeight < ctx.getHeight) throw LithosBadRequest("startHeight is in the past")
      val expiryHeight = optionalField[Int](body, "expiryHeight").getOrElse(startHeight + DefaultLimitExpiryBlocks)
      if (expiryHeight <= startHeight) throw LithosBadRequest("Limit order expiry must be after its start height")

      val paysLit = optionalField[String](body, "feeTier").getOrElse("erg") match {
        case "erg" => false
        case "lit" => true
        case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
      }
      if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
        throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
      }
      val lithosExecFeeErg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
        .getOrElse(if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
      val lithosExecFeeLit =
        if (!paysLit) 0L
        else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
          LD2Settlement.litFeeQuote(params, ergLit, defaultLit.getBytes, LitFeeCushionBps).getOrElse(
            throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))
      val requested = optionalField[Vector[String]](body, "venues").map(_.map(parseHexId))
      val venues = requested.getOrElse(stableReferences(live, tokenInOpt, tokenOutOpt).getOrElse(
        throw LithosBadRequest("No full-range pool on this pair. Name the order's venues")))

      val terms = Try(LD2Streams.LimitTerms(
        tokenIn = tokenInOpt,
        tokenOut = tokenOutOpt,
        left = amountIn,
        limitOut = minOutput,
        limitIn = amountIn,
        minFill = minFill,
        maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps),
        lithosExecFeeErg = lithosExecFeeErg,
        lithosExecFeeLit = lithosExecFeeLit,
        nextFillHeight = startHeight,
        minInterval = interval,
        expiryHeight = expiryHeight,
        venues = venues
      )).recover { case ex: IllegalArgumentException => throw LithosBadRequest(ex.getMessage) }.get
      if (!terms.fillTerms(minFill).feeTierMet(params, ergLit, defaultLit)) {
        throw LithosBadRequest(
          if (paysLit) s"The LIT tier needs at least ${params.minLitTierErg} nanoERG and LIT worth ${params.minLitFeeValueErg} nanoERG per fill"
          else s"A limit order needs a Lithos execution fee of at least ${params.minLithosFeeErg} nanoERG per fill")
      }
      if (tokenOutOpt.isEmpty && terms.minOutFor(minFill) < LD2Streams.PayoutBoxErg) {
        throw LithosBadRequest(s"Buying ERG, a minimum fill must buy at least ${LD2Streams.PayoutBoxErg} nanoERG")
      }

      val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
        throw LithosBadRequest("Wallet contract cannot sign limit order cancellation"))
      val limitBox = LD2Streams.fundLimit(scripts, wallet.contract, cancelProp, terms)
      // The whole amount at today's reserves: where the market stands against the limit.
      val quote = singletonOpt.flatMap(s => directQuote(live, s, tokenInOpt, tokenOutOpt, amountIn, requested))
      val quoteJson = quote.fold(Json.obj("estimatedOut" -> JsNull, "fillsNow" -> JsNull, "priceImpactBps" -> JsNull,
        "effectiveFeeBps" -> JsNull, "legs" -> Json.arr())) { q =>
        Json.obj(
          "estimatedOut"    -> q.amountOut.toString,
          "fillsNow"        -> (q.amountOut >= minOutput),
          "priceImpactBps"  -> q.priceImpactBps,
          "effectiveFeeBps" -> q.effectiveFeeBps,
          "legs"            -> legsJson(q.legs, amountIn))
      }
      val summary = quoteJson ++ Json.obj(
        "executionHeight"  -> ctx.getHeight,
        "amountIn"         -> amountIn.toString,
        "minOutput"        -> minOutput.toString,
        "minFill"          -> minFill.toString,
        "maxFills"         -> terms.fillsMax,
        "minInterval"      -> interval,
        "startHeight"      -> startHeight,
        "expiryHeight"     -> expiryHeight,
        "maxDropBps"       -> terms.maxDropBps,
        "lithosExecFeeErg" -> lithosExecFeeErg.toString,
        "lithosExecFeeLit" -> lithosExecFeeLit.toString,
        "limitValue"       -> limitBox.value.toString,
        "venues"           -> venues.map(_.toString)
      )
      if (!send) summary
      else {
        val plan = LD2Custody.Plan(Math.addExact(limitBox.value, minerFee), limitBox.tokens, inputs =>
          TxBuilder(ctx).setInputs(inputs: _*).setOutputs(limitBox, UTXO.feeBox(minerFee)).buildTx(0L, wallet.p2pk))
        val result = reserveSignAndBroadcast(plan, "place-limit", Vector("limitBoxId")) ++ summary
        journalPlacement(result, "limitBoxId", boxId => LD2OrderJournal.Entry(
          rootId = boxId, kind = "limit", mode = "protected", tokenIn = formatAsset(tokenInOpt),
          tokenOut = formatAsset(tokenOutOpt), amountIn = amountIn, minOutput = minOutput,
          expectedOut = quote.fold(0L)(_.amountOut), placementTxId = (result \ "txId").as[String],
          placedHeight = ctx.getHeight, expiryHeight = expiryHeight, fallbackHeight = 0,
          feeTier = if (paysLit) "lit" else "erg", lithosExecFeeErg = lithosExecFeeErg,
          lithosExecFeeLit = lithosExecFeeLit, publicExecFeeErg = 0L, venues = venues.map(_.toString),
          currentBoxId = boxId))
        result
      }
    }
    if (send) withMutationLock("limit")(run) else withUpcomingContext(run)
  }

  /**
   * `POST /dex/v2/chains/check` (`send = false`) and `POST /dex/v2/chains` (`send = true`): plan,
   * and with `send` fund, a wallet-owned `LD2_ChainOrder` (and when a direct/chain split at equal
   * marginal price beats either alone, a companion protected `LD2_Order` signed in its own
   * transaction). Intermediate arrival minimums are derived from `minOutput` unless supplied
   * explicitly via `stepMins`.
   */
  def placeChain(body: JsObject, send: Boolean): JsObject = {
    def run(ctx: BlockchainContext): JsObject = {
      val scripts    = requireScripts
      val defaultLit = scripts.protocol.litId
      val tokenInOpt = parseAssetOpt(requireField[String](body, "tokenIn"))
      val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
        .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
      if (tokenInOpt == tokenOutOpt) throw LithosBadRequest("tokenIn and tokenOut must differ")

      val amountIn  = requirePositiveLong(body, "amountIn")
      val minOutput = requirePositiveLong(body, "minOutput")
      val maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps)
      if (maxDropBps < 0L || maxDropBps > 10000L) throw LithosBadRequest("maxDropBps must be between 0 and 10000")

      val expiryHeight = optionalField[Int](body, "expiryHeight").getOrElse(ctx.getHeight + DefaultPublicOrderExpiryBlocks)
      if (expiryHeight <= ctx.getHeight) throw LithosBadRequest("Chain expiry must be after the execution height")

      val explicitPathOpt: Option[Vector[Option[ErgoId]]] = optionalField[Vector[String]](body, "path").map { raw =>
        val assets = raw.map(parseAssetOpt)
        if (assets.size < LD2Chains.MinHops + 1 || assets.size > LD2Chains.MaxHops + 1)
          throw LithosBadRequest(s"path must contain ${LD2Chains.MinHops + 1} to ${LD2Chains.MaxHops + 1} assets")
        if (assets.distinct.size != assets.size) throw LithosBadRequest("path assets must be distinct")
        if (assets.head != tokenInOpt || assets.last != tokenOutOpt)
          throw LithosBadRequest("path must start at tokenIn and end at tokenOut")
        assets
      }
      val explicitStepMinsOpt: Option[Vector[Long]] = optionalField[Vector[String]](body, "stepMins").map { raw =>
        val pathAssets = explicitPathOpt.getOrElse(throw LithosBadRequest("stepMins requires an explicit path"))
        val mins = raw.map(parseRawLong(_, "stepMins"))
        if (mins.size != pathAssets.size) throw LithosBadRequest("stepMins length must match path length")
        if (mins.exists(_ <= 0L)) throw LithosBadRequest("stepMins must all be positive")
        if (mins.head != amountIn || mins.last != minOutput)
          throw LithosBadRequest("stepMins must start at amountIn and end at minOutput")
        mins
      }
      val splitDirect = optionalField[Boolean](body, "splitDirect").getOrElse(true) && explicitPathOpt.isEmpty

      val paysLit = optionalField[String](body, "feeTier").getOrElse("erg") match {
        case "erg" => false
        case "lit" => true
        case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
      }
      if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
        throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
      }

      val singleton = index.v2Singleton(ctx, scripts).get.getOrElse(
        throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
      val params = singleton.params
      val liveVenues = planningVenues(ctx, scripts, Some(singleton))
      val entries    = liveVenues.map(_.entry)
      val ergLit     = LD2Settlement.ergLitEntries(entries, defaultLit.getBytes)

      val lithosExecFeeErg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
        .getOrElse(if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
      val lithosExecFeeLit =
        if (!paysLit) 0L
        else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
          LD2Settlement.litFeeQuote(params, ergLit, defaultLit.getBytes, LitFeeCushionBps).getOrElse(
            throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))

      val explicitVenuesOpt = optionalField[Vector[String]](body, "venues").map(_.map(parseHexId))
      if (explicitVenuesOpt.exists(_.isEmpty)) throw LithosBadRequest("venues cannot be empty")

      if (lithosExecFeeErg < 0L || lithosExecFeeLit < 0L)
        throw LithosBadRequest("Execution fees must be nonnegative")

      val values = LD2ChainPlanner.ergValues(entries)
      val fees = for {
        outValue <- values.get(tokenOutOpt).filter(_ > 0)
        litValue <- if (lithosExecFeeLit == 0L) Some(BigDecimal(0)) else values.get(Some(defaultLit)).filter(_ > 0)
      } yield {
        val tierNanoErg = BigDecimal(lithosExecFeeErg) + BigDecimal(lithosExecFeeLit) * litValue
        LD2ChainPlanner.RouteFees(tierNanoErg, minerFee, outValue)
      }
      // Keep the execution-only quote's per-tier rounding for existing consumers.
      val tierValueOut = fees.fold(0L)(_.costOut(1L, 0).min(BigInt(Long.MaxValue / 8)).toLong)

      val opened = LD2ChainPlanner.afterOpeningArbs(params, liveVenues)
      val splitPlan = LD2ChainPlanner.planWithFees(
        params = params,
        entries = opened.map(_.entry),
        liveVenues = opened,
        tokenIn = tokenInOpt,
        tokenOut = tokenOutOpt,
        amountIn = amountIn,
        minOutput = minOutput,
        splitDirect = splitDirect,
        explicitPath = explicitPathOpt,
        explicitStepMins = explicitStepMinsOpt,
        fees = fees
      ).getOrElse(throw LithosUnprocessable("No executable route found between tokenIn and tokenOut"))

      val chainTermsOpt = splitPlan.chain.map { cp =>
        val chosenVenues = explicitVenuesOpt.getOrElse(cp.namedVenues)
        Try(LD2Chains.Terms(
          path = cp.path,
          maxDropBps = maxDropBps,
          lithosExecFeeErg = lithosExecFeeErg,
          lithosExecFeeLit = lithosExecFeeLit,
          expiryHeight = expiryHeight,
          venues = chosenVenues
        )).recover { case ex: IllegalArgumentException => throw LithosBadRequest(ex.getMessage) }.get
      }
      chainTermsOpt.foreach { t =>
        if (!t.hopOrderTerms(t.originalAmountIn, t.hops - 1).feeTierMet(params, ergLit, defaultLit)) {
          throw LithosBadRequest(
            if (paysLit) s"The LIT tier needs at least ${params.minLitTierErg} nanoERG and LIT worth ${params.minLitFeeValueErg} nanoERG per tier"
            else s"A chained order needs a Lithos execution fee of at least ${params.minLithosFeeErg} nanoERG per tier")
        }
      }

      val directTermsOpt =
        if (splitPlan.directAmountIn <= 0L) None
        else Some(LD2Orders.Terms(
          tokenIn = tokenInOpt,
          tokenOut = tokenOutOpt,
          amountIn = splitPlan.directAmountIn,
          minOut = splitPlan.directMinOut,
          maxDropBps = maxDropBps,
          lithosExecFeeErg = lithosExecFeeErg,
          publicExecFeeErg = 0L,
          fallbackHeight = 0,
          expiryHeight = expiryHeight,
          venues = splitPlan.directVenues,
          lithosExecFeeLit = lithosExecFeeLit
        ))

      val directJson: JsValue = directTermsOpt.fold[JsValue](JsNull) { dt =>
        val orderErg = Math.addExact(dt.principalErg, Math.addExact(dt.maxExecFeeErg, Parameters.MinFee))
        Json.obj(
          "amountIn"    -> dt.amountIn.toString,
          "expectedOut" -> splitPlan.directExpectedOut.toString,
          "minOutput"   -> dt.minOut.toString,
          "orderValue"  -> orderErg.toString,
          "venues"      -> dt.venues.map(_.toString)
        )
      }
      val chainJson: JsValue = (splitPlan.chain, chainTermsOpt) match {
        case (Some(cp), Some(ct)) =>
          Json.obj(
            "amountIn"          -> ct.originalAmountIn.toString,
            "expectedFinalNet"  -> cp.expectedFinalNet.toString,
            "minOutput"         -> ct.minOut.toString,
            "v2ShareBps"        -> cp.v2ShareBps,
            "effectiveTargetBps" -> cp.routingFeeBps,
            "routingCost"       -> cp.routingCost.toString,
            "estimatedFeeTiers" -> cp.feeTiers,
            "fundedFeeTiers"    -> ct.hops,
            "requiredErg"       -> ct.requiredErg().toString,
            "path"              -> ct.path.map(s => Json.obj("asset" -> formatAsset(s.asset), "minAmount" -> s.minAmount.toString)),
            "hops"              -> cp.hops.map(h => Json.obj(
              "tokenIn"       -> formatAsset(h.tokenIn),
              "tokenOut"      -> formatAsset(h.tokenOut),
              "amountIn"      -> h.amountIn.toString,
              "amountOut"     -> h.amountOut.toString,
              "holdback"      -> h.holdback.toString,
              "forwardAmount" -> h.forwardAmount.toString,
              "legacy"        -> h.legacy,
              "venuesUsed"    -> h.venuesUsed.map(_.toString)
            )),
            "expectedExcess"    -> cp.expectedExcess.map { case (a, amt) =>
              Json.obj("asset" -> formatAsset(a), "amount" -> amt.toString)
            },
            "venues"            -> ct.venues.map(_.toString)
          )
        case _ => JsNull
      }

      // What the trader would get without Lithos: one swap in one pool, or two one after the other.
      val bestDirect   = LD2ChainPlanner.bestPublicSwap(liveVenues, tokenInOpt, tokenOutOpt, amountIn)
      val manualSwaps  = LD2ChainPlanner.manualTwoSwap(entries, liveVenues, tokenInOpt, tokenOutOpt, amountIn)
      val executionOut = BigInt(splitPlan.feeTiers) * tierValueOut
      val lithosNetOut = BigInt(splitPlan.totalExpectedOut) - executionOut
      val placementFee = Math.multiplyExact(minerFee, splitPlan.placements.toLong)
      val walletNetOut = fees.map(f => BigInt(splitPlan.totalExpectedOut) - f.costOut(splitPlan.feeTiers, splitPlan.placements))
      val feeDragBps   = if (splitPlan.totalExpectedOut > 0L) executionOut * 10000 / splitPlan.totalExpectedOut else BigInt(0)
      val tradeErg     = values.get(tokenInOpt).map(_ * amountIn)
      val warnings: Vector[String] =
        if (fees.isEmpty) Vector("No listed price for fee conversion. Routes are compared before execution and placement fees.")
        else if (splitPlan.chainAmountIn <= 0L) Vector.empty
        else Vector(
          tradeErg.filter(_ < SmallChainErg).map(_ =>
            s"Execution fees take about $feeDragBps bps of a trade this small. Under " +
              s"${SmallChainErg / Parameters.OneErg} ERG, swapping directly or in two steps often pays more."),
          manualSwaps.filter(m => BigInt(m._1) >= lithosNetOut).map(_ =>
            "Two separate swaps currently pay at least as much after fees, but nothing protects the price between them.")
        ).flatten

      val summary = Json.obj(
        "executionHeight"  -> ctx.getHeight,
        "mode"             -> splitPlan.mode,
        "tokenIn"          -> formatAsset(tokenInOpt),
        "tokenOut"         -> formatAsset(tokenOutOpt),
        "amountIn"         -> amountIn.toString,
        "minOutput"        -> minOutput.toString,
        "totalExpectedOut" -> splitPlan.totalExpectedOut.toString,
        "directOnlyOut"    -> splitPlan.directOnlyOut.toString,
        "chainOnlyOut"     -> splitPlan.chainOnlyOut.toString,
        "lithosNetOut"     -> lithosNetOut.toString,
        "placementCount"   -> splitPlan.placements,
        "placementFeeNanoErg" -> placementFee.toString,
        "walletNetOut"     -> walletNetOut.map(_.toString),
        "bestDirectOut"    -> bestDirect.map(_._1.toString),
        "manualTwoSwapOut" -> manualSwaps.map(_._1.toString),
        "manualTwoSwapVia" -> manualSwaps.map(m => formatAsset(m._2)),
        "feeTiers"         -> splitPlan.feeTiers,
        "feeDragBps"       -> feeDragBps.toLong,
        "warnings"         -> warnings,
        "maxDropBps"       -> maxDropBps,
        "expiryHeight"     -> expiryHeight,
        "lithosExecFeeErg" -> lithosExecFeeErg.toString,
        "lithosExecFeeLit" -> lithosExecFeeLit.toString,
        "tierValueOut"     -> tierValueOut.toString,
        "direct"           -> directJson,
        "chain"            -> chainJson
      )
      def chainEntry(boxId: String, txId: String, companion: Option[String]): LD2OrderJournal.Entry = {
        val ct = chainTermsOpt.get
        LD2OrderJournal.Entry(
          rootId = boxId, kind = "chain", mode = "protected", tokenIn = formatAsset(tokenInOpt),
          tokenOut = formatAsset(tokenOutOpt), amountIn = ct.originalAmountIn, minOutput = ct.minOut,
          expectedOut = splitPlan.chain.fold(0L)(_.expectedFinalNet), placementTxId = txId,
          placedHeight = ctx.getHeight, expiryHeight = expiryHeight, fallbackHeight = 0,
          feeTier = if (paysLit) "lit" else "erg", lithosExecFeeErg = lithosExecFeeErg,
          lithosExecFeeLit = lithosExecFeeLit, publicExecFeeErg = 0L, venues = ct.venues.map(_.toString),
          totalHops = ct.hops, path = ct.path.map(s => formatAsset(s.asset)), currentBoxId = boxId,
          companionOrderId = companion)
      }

      if (!send) {
        summary
      } else {
        if (splitPlan.mode == "direct-only") {
          throw LithosUnprocessable("The direct pair beats all multi-hop routes; place a direct order via /dex/v2/orders or set splitDirect=false")
        }
        if (splitPlan.totalExpectedOut < minOutput) {
          throw LithosUnprocessable("The planned route quote is below minOutput")
        }
        val ct = chainTermsOpt.getOrElse(throw LithosUnprocessable("No chained route available"))
        val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
          throw LithosBadRequest("Wallet contract cannot sign chain cancellation"))
        val chainBox = LD2Chains.fund(scripts, wallet.contract, cancelProp, ct)

        if (splitPlan.mode == "chain-only") {
          val plan = LD2Custody.Plan(Math.addExact(chainBox.value, minerFee), chainBox.tokens, inputs =>
            TxBuilder(ctx).setInputs(inputs: _*).setOutputs(chainBox, UTXO.feeBox(minerFee)).buildTx(0L, wallet.p2pk))
          val result = reserveSignAndBroadcast(plan, "place-chain", Vector("chainBoxId")) ++ summary
          journalPlacement(result, "chainBoxId", chainEntry(_, (result \ "txId").as[String], None))
          result
        } else {
          // Both transactions sign before broadcast. The direct order spends the chain placement's change.
          val dt = directTermsOpt.get
          val directBox = LD2Orders.fund(scripts, wallet.contract, cancelProp, dt)
          val totalErg = Math.addExact(
            Math.addExact(chainBox.value, directBox.value),
            Math.addExact(placementFee, UTXO.MIN_CHANGE)
          )
          val mergedTokens = (chainBox.tokens ++ directBox.tokens)
            .groupBy(_.id)
            .map { case (id, ts) => Token(id, ts.map(_.amount).reduce((a, b) => Math.addExact(a, b))) }
            .toSeq
          val allocation = funding.reserve(totalErg, mergedTokens)
          val (signedChainTx, signedDirectTx, chainBoxId, directBoxId) = try {
            val uChain = TxBuilder(ctx)
              .setInputs(allocation.inputs: _*)
              .setOutputs(chainBox, UTXO.feeBox(minerFee))
              .buildTx(0L, wallet.p2pk)
            val sChain = wallet.sign(uChain)
            val changeForDirect = sChain.getOutputsToSpend.asScala.drop(2).map(InputUTXO(_)).toVector
            require(changeForDirect.nonEmpty, "Chain funding transaction produced no change output for direct split")
            val uDirect = TxBuilder(ctx)
              .setInputs(changeForDirect: _*)
              .setOutputs(directBox, UTXO.feeBox(minerFee))
              .buildTx(0L, wallet.p2pk)
            val sDirect = wallet.sign(uDirect)
            (sChain, sDirect, sChain.getOutputsToSpend.get(0).getId.toString, sDirect.getOutputsToSpend.get(0).getId.toString)
          } catch {
            case NonFatal(ex) =>
              allocation.release()
              throw ex
          }
          val broadcaster = new EngineBroadcast(engine, nodeApi)
          val r1 = broadcaster.send(signedChainTx, Seq(allocation), "dex-v2:place-chain", () => true)
          val directResult =
            if (r1.outcome != EngineBroadcast.Accepted) {
              val dTxId = transactions.candidate.BlockTxMessages.CandidateTx.txId(signedDirectTx)
              Json.obj("txId" -> dTxId, "outcome" -> DexPoolCreation.Unsent,
                "reason" -> "chained order placement was not accepted", "orderBoxId" -> directBoxId)
            } else {
              val r2 = broadcaster.send(signedDirectTx, Seq.empty, "dex-v2:place-chain-direct", () => true)
              Json.obj("txId" -> r2.txId, "outcome" -> r2.outcome, "reason" -> r2.reason, "orderBoxId" -> directBoxId)
            }
          val overallOutcome =
            if (r1.outcome != EngineBroadcast.Accepted) r1.outcome
            else (directResult \ "outcome").as[String]
          val overallReason = r1.reason.orElse((directResult \ "reason").asOpt[String])
          val directSent = Some((directResult \ "outcome").as[String])
            .exists(o => o != DexPoolCreation.Unsent && o != EngineBroadcast.Rejected)
          val result = summary ++ Json.obj(
            "txId"        -> r1.txId,
            "outcome"     -> overallOutcome,
            "chainOutcome" -> r1.outcome,
            "reason"      -> overallReason,
            "chainBoxId"  -> chainBoxId,
            "directOrder" -> directResult
          )
          journalPlacement(Json.obj("chainBoxId" -> chainBoxId, "outcome" -> r1.outcome), "chainBoxId",
            chainEntry(_, r1.txId, if (directSent) Some(directBoxId) else None))
          journalPlacement(directResult, "orderBoxId", boxId => orderEntry(boxId, "protected", dt,
            splitPlan.directExpectedOut, (directResult \ "txId").as[String], ctx.getHeight, Some(chainBoxId)))
          result
        }
      }
    }
    if (send) withMutationLock("chain")(run) else withUpcomingContext(run)
  }

  /** Cancel, return a fully expired order, stream, or chain, or execute an order's opted-in public fallback. */
  def finishOrder(rawId: String, operation: String): JsObject = withMutationLock(s"order $operation") { ctx =>
    val scripts = requireScripts
    val id      = parseHexId(rawId).toString
    if (nodeApi.unconfirmedInputByBoxId(id).get.nonEmpty) {
      throw LithosStateChanged("The V2 order already has an unconfirmed spend")
    }
    val input = nodeApi.indexedBoxById(id).get.filterNot(_.isSpent).map(_.box)
      .orElse(nodeApi.unconfirmedOutputByBoxId(id).get)
      .map(_.toInputUTXO(ctx))
      .filter(in => in.contract == scripts.order || in.contract == scripts.streamOrder || in.contract == scripts.chainOrder)
      .getOrElse(throw LithosNotFound(s"No live V2 order $id"))

    if (input.contract == scripts.chainOrder) operation match {
      case "cancel" =>
        // A chain past hop 0 pays the exit fee; the plan reserves it in case the box cannot.
        val exitFee = if (LD2Chains.exitsFree(input)) 0L else LD2Settlement.ChainExitFeeErg
        val plan = LD2Custody.Plan(Math.addExact(minerFee, exitFee), Seq.empty,
          inputs => LD2Chains.cancel(ctx, scripts, input, wallet.contract, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "chain-cancel", Vector("payoutBoxId"))
      case "expire" =>
        val chain = LD2Chains.parse(input, scripts).get
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Chains.expire(ctx, scripts, chain, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "chain-expire", Vector("payoutBoxId"))
      case "fallback" => throw LithosBadRequest("A chained order has no public fallback")
      case _ => throw LithosNotFound(s"Unknown V2 order operation $operation")
    } else if (input.contract == scripts.streamOrder) operation match {
      case "cancel" =>
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Streams.cancel(ctx, input, wallet.contract, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "stream-cancel", Vector("payoutBoxId"))
      case "expire" =>
        val order = LD2Streams.parseAny(input, scripts).get
        val plan = LD2Custody.Plan(minerFee, Seq.empty, inputs => LD2Streams.expireAny(ctx, order, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "stream-expire", Vector("payoutBoxId"))
      case "fallback" => throw LithosBadRequest("A stream or limit order has no public fallback")
      case _ => throw LithosNotFound(s"Unknown V2 order operation $operation")
    } else operation match {
      case "cancel" =>
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Orders.cancel(ctx, input, wallet.contract, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "order-cancel", Vector("payoutBoxId"))

      case "expire" =>
        val order = LD2Orders.parse(input, scripts).get
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Orders.expire(ctx, order, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "order-expire", Vector("payoutBoxId"))

      case "fallback" =>
        val order = LD2Orders.parse(input, scripts).get
        val matchingPools = order.terms.venues.iterator.flatMap(vid =>
          Try(fetchAuthenticatedPool(ctx, scripts, vid.toString)).toOption
        ).filter(p =>
          (p.tokenX == order.terms.tokenIn && Some(p.tokenY) == order.terms.tokenOut) ||
          (Some(p.tokenY) == order.terms.tokenIn && p.tokenX == order.terms.tokenOut)
        ).toVector
        if (matchingPools.isEmpty) {
          throw LithosNotFound("No authenticated V2 pool found among the order's venues")
        }
        val refX = matchingPools.head.tokenX
        val refY = matchingPools.head.tokenY
        val aligned = deduplicateByPoolId(matchingPools.filter(p => p.tokenX == refX && p.tokenY == refY))
          .sortBy(p => (-(if (p.tokenX == order.terms.tokenIn) p.reserves.realY else p.reserves.realX), p.id.toString))
          .take(LD2Routes.MaxPools)
        val xIn = refX == order.terms.tokenIn
        val legs = LD2Routes.select(aligned, order.terms.amountIn, xIn)
          .filter(ls => LD2Routes.total(ls) >= BigInt(order.terms.minOut))
          .getOrElse(throw LithosUnprocessable("No authenticated V2 route clears the order's minOut"))
        val gate = loadPublicGate(ctx, scripts)
        val deficit = math.max(0L, minerFee - order.terms.publicExecFeeErg)
        val needErg =
          if (order.terms.publicExecFeeErg >= Math.addExact(minerFee, UTXO.MIN_CHANGE)) 0L
          else Math.addExact(deficit, UTXO.MIN_CHANGE)
        val plan = LD2Custody.Plan(needErg, Seq.empty, inputs =>
          LD2Orders.publicFallbackRouted(ctx, order, legs, xIn, gate, inputs, wallet.p2pk).get
        )
        val outNames =
          if (legs.size == 1) Vector("poolBoxId", "payoutBoxId")
          else legs.indices.map(i => s"poolBoxId_$i").toVector :+ "payoutBoxId"
        val res = reserveSignAndBroadcast(plan, "order-fallback", outNames,
          Some(PublicTxRetry.Window(order.terms.fallbackHeight, order.terms.expiryHeight)))
        if (legs.size == 1) res
        else {
          val ids = legs.indices.map(i => (res \ s"poolBoxId_$i").as[String])
          val cleaned = legs.indices.foldLeft(res)((obj, i) => obj - s"poolBoxId_$i")
          cleaned ++ Json.obj("poolBoxId" -> ids.head, "poolBoxIds" -> ids)
        }

      case _ => throw LithosNotFound(s"Unknown V2 order operation $operation")
    }
  }

  // ── Hub custody operations ─────────────────────────────────────────────────────────────────────

  /**
   * Execute a full-range custody operation, including pool, vault and provision renewal, on the pool
   * `poolId` names: the hub when it names none.
   */
  def hubOperation(operation: String, body: JsObject): JsObject = withMutationLock(operation) { ctx =>
    val scripts = requireScripts
    val ids     = optionalField[String](body, "poolId").fold(requireHubIds) { id =>
      fetchAuthenticatedPool(ctx, scripts, id).fullRangeIds.getOrElse(
        throw LithosBadRequest(s"$id is a CL position, not a full-range pool"))
    }
    val poolScripts = scripts.fullRangePool(ids)
    val change  = wallet.p2pk

    def loadExpectedHub(): LD2Swaps.Pool = {
      val liveHub = fetchAuthenticatedPool(ctx, scripts, ids.poolNft.toString)
      verifyExpectedBoxId(liveHub.input, body, "expectedPoolBoxId")
      liveHub
    }

    def loadAuthenticatedVault(): InputUTXO =
      index.v2Vault(ctx, scripts, ids).get.getOrElse(
        throw LithosUnavailable("The authenticated V2 vault is unavailable")
      )

    def loadTargetProvision(): LD2Custody.Provision =
      fetchAuthenticatedProvision(ctx, scripts, ids, requireField[String](body, "provisionBoxId"))

    // Redeeming the pool's last provision deletes the pool and its vault, so it leaves no pool box.
    var closesPool = false
    val custodyPlan = operation match {
      case "deposit" =>
        val livePool = loadExpectedHub()
        val shares   = requirePositiveLong(body, "shares")
        refuseZeroReturn(livePool, shares)
        LD2Custody.deposit(ctx, livePool, shares, change)
      case "resize" =>
        val livePool = loadExpectedHub()
        val target   = loadTargetProvision()
        val shares   = requirePositiveLong(body, "shares")
        if (shares > target.shares) refuseZeroReturn(livePool, shares - target.shares)
        LD2Custody.resize(ctx, livePool, loadAuthenticatedVault(), target, shares, change)
      case "claim" =>
        LD2Custody.claim(ctx, poolScripts, ids, loadAuthenticatedVault(), loadTargetProvision(), change)
      case "redeem" =>
        val livePool = loadExpectedHub()
        closesPool = LD2Custody.isLastProvision(livePool)
        if (closesPool) LD2Custody.closePool(ctx, livePool, loadAuthenticatedVault(), loadTargetProvision(), change)
        else LD2Custody.redeem(ctx, livePool, loadTargetProvision(), change)
      case "flush" =>
        LD2Custody.flush(ctx, loadExpectedHub(), loadAuthenticatedVault(), change)
      case "refresh" =>
        LD2Custody.refresh(ctx, loadExpectedHub(), change)
      case "refresh-vault" =>
        LD2Custody.refreshVault(ctx, loadAuthenticatedVault(), change)
      case "refresh-provision" =>
        LD2Custody.refreshProvision(ctx, poolScripts, loadTargetProvision(), change)
      case _ =>
        throw LithosNotFound(s"Unknown V2 hub operation $operation")
    }

    val namedOutputs = operation match {
      case "deposit"           => Vector("poolBoxId", "provisionBoxId", "ownerBoxId")
      case "resize"            => Vector("poolBoxId", "ownerBoxId", "provisionBoxId", "vaultBoxId")
      case "claim"             => Vector("ownerBoxId", "vaultBoxId", "provisionBoxId")
      case "redeem" if closesPool => Vector("payoutBoxId", "ownerBoxId")
      case "redeem"            => Vector("poolBoxId", "payoutBoxId", "ownerBoxId")
      case "flush"             => Vector("poolBoxId", "vaultBoxId")
      case "refresh"           => Vector("poolBoxId")
      case "refresh-vault"     => Vector("vaultBoxId")
      case "refresh-provision" => Vector("provisionBoxId")
      case _                   => Vector.empty
    }

    val sent = reserveSignAndBroadcast(custodyPlan, s"hub-$operation", namedOutputs)
    if (operation == "redeem") sent ++ Json.obj("closesPool" -> closesPool) else sent
  }

  // ── CL position mint & admin operations ────────────────────────────────────────────────────────

  /** `POST /dex/v2/positions/:positionId/:operation`: execute `resize`, `configure`, `sweep`, `exit`, or `refresh`. */
  def positionOperation(positionId: String, operation: String, body: JsObject): JsObject =
    withMutationLock(operation) { ctx =>
      val scripts      = requireScripts
      val livePosition = fetchAuthenticatedPosition(ctx, scripts, parseHexId(positionId))
      verifyExpectedBoxId(livePosition.input, body, "expectedPoolBoxId")

      val change = wallet.p2pk
      val custodyPlan = operation match {
        case "resize" =>
          LD2Custody.resizePosition(ctx, livePosition, requireBigInt(body, "virtualX"), change)
        case "configure" =>
          val newFees = requirePolicy(body, "fees", 3)
          LD2Custody.reconfigurePosition(
            ctx, livePosition, requireBigInt(body, "virtualX"), requireBigInt(body, "virtualY"), newFees, change
          )
        case "sweep" =>
          LD2Custody.sweepPosition(ctx, livePosition, change)
        case "exit" =>
          LD2Custody.exitPosition(ctx, livePosition, change)
        case "refresh" =>
          LD2Custody.refresh(ctx, livePosition, change)
        case _ =>
          throw LithosNotFound(s"Unknown V2 position operation $operation")
      }

      val namedOutputs = operation match {
        case "refresh" => Vector("poolBoxId")
        case "exit"    => Vector("ownerBoxId", "payoutBoxId")
        case "sweep"   => Vector("ownerBoxId", "poolBoxId", "payoutBoxId")
        case _         => Vector("ownerBoxId", "poolBoxId")
      }
      reserveSignAndBroadcast(custodyPlan, s"position-$operation", namedOutputs)
    }

  /** `POST /dex/v2/positions/mint`: create a funded `LD2_PositionMint` request box owned by this wallet. */
  def fundMint(body: JsObject): JsObject = withMutationLock("fund mint") { ctx =>
    val scripts = requireScripts
    val tokenX  = optionalField[String](body, "tokenX").flatMap(parseAssetOpt)
    val tokenY  = optionalField[String](body, "tokenY").map(parseHexId).getOrElse(scripts.protocol.litId)
    val reserves = LD2SwapMath.Reserves(
      realX = requireNonNegativeLong(body, "realX"),
      realY = requireNonNegativeLong(body, "realY"),
      virtualX = requireBigInt(body, "virtualX"),
      virtualY = requireBigInt(body, "virtualY")
    )
    val policy =
      if (body.value.contains("policy")) requirePolicy(body, "policy", 5)
      else LD2Genesis.DefaultClPolicy
    val seed   = LD2Genesis.CLSeed(tokenX, tokenY, reserves, requirePositiveLong(body, "rentBuffer"), policy)

    val description = requireField[String](body, "description")
    val name        = requireField[String](body, "name")
    val ownerScript = wallet.contract
    val requestBox  = LD2Genesis.clRequest(scripts, seed, ownerScript, ownerScript.sigmaBoolean.get, name, description)

    val mintFundingPlan = LD2Custody.Plan(
      erg = Math.addExact(requestBox.value, minerFee),
      tokens = requestBox.tokens,
      build = fundingInputs => TxBuilder(ctx).setInputs(fundingInputs: _*).setOutputs(requestBox).buildTx(minerFee, wallet.p2pk)
    )

    reserveSignAndBroadcast(mintFundingPlan, "fund-mint", outputNames = Vector("requestBoxId"))
  }

  /**
   * `POST /dex/v2/positions/mint/:requestId/execute` (`refund = false`) or
   * `POST /dex/v2/positions/mint/:requestId/refund` (`refund = true`).
   */
  def finishMint(requestId: String, refund: Boolean): JsObject =
    withMutationLock(if (refund) "refund mint" else "mint") { ctx =>
      val scripts      = requireScripts
      val requestBoxId = parseHexId(requestId).toString
      if (nodeApi.unconfirmedInputByBoxId(requestBoxId).get.nonEmpty) {
        throw LithosStateChanged("The V2 mint request already has an unconfirmed spend")
      }

      val requestBox = nodeApi.indexedBoxById(requestBoxId).get
        .filterNot(_.isSpent)
        .map(_.box)
        .orElse(nodeApi.unconfirmedOutputByBoxId(requestBoxId).get)
        .map(_.toInputUTXO(ctx))
        .filter(_.contract == scripts.positionMint)
        .getOrElse(throw LithosNotFound(s"No live V2 mint request $requestBoxId"))

      val custodyPlan =
        if (refund) {
          val refundContract = LD2Genesis.clRefundContract(scripts, requestBox)
          require(wallet.signableTrees(refundContract.ergoTreeHex), "The mint refund key does not belong to this wallet")
          LD2Custody.Plan(minerFee, Seq.empty, fundingInputs =>
            TxBuilder(ctx)
              .setInputs((requestBox.withCtxVar(0, ErgoValue.of(1.toByte)) +: fundingInputs): _*)
              .setOutputs(UTXO(refundContract, requestBox.value, requestBox.tokens))
              .buildTx(minerFee, wallet.p2pk)
          )
        } else {
          val mintTerms = LD2Genesis.clTerms(scripts, requestBox)
          val ownerNftValue = LDGenesisBuilder.nftBox(mintTerms.owner, requestBox.id, mintTerms.name, mintTerms.description).value
          LD2Custody.Plan(Math.addExact(ownerNftValue, minerFee), Seq.empty, fundingInputs =>
            LD2Genesis.clMint(
              ctx, scripts, requestBox, fundingInputs,
              mintTerms.seed, mintTerms.owner, mintTerms.name, mintTerms.description, wallet.p2pk
            )
          )
        }

      if (refund) {
        reserveSignAndBroadcast(custodyPlan, "refund-mint")
      } else {
        reserveSignAndBroadcast(custodyPlan, "mint", Vector("ownerBoxId", "poolBoxId")) ++
          Json.obj("positionId" -> requestBoxId)
      }
    }

  // ── Scheduled wallet maintenance pass ──────────────────────────────────────────────────────────

  /**
   * Perform at most one maintenance transaction: either a threshold-triggered hub fee flush, or
   * (when `refresh = true`) a bounty-funded rent renewal of the oldest eligible hub/CL pool or
   * wallet-funded renewal of an aged vault.
   */
  def maintain(minPendingX: Option[Long], minPendingY: Option[Long], refresh: Boolean): Option[JsObject] =
    if (!clientEnabled || scriptsOpt.isEmpty) None
    else withMutationLock("maintenance", waitMs = if (refresh) 15000L else 0L) { ctx =>
      scriptsOpt.flatMap { scripts =>
        val liveHubOpt = hubIdsOpt.flatMap(ids => index.v2Hub(ctx, scripts, ids).get.map(ids -> _))
        val flushCandidate = liveHubOpt.filter { case (_, hubPool) =>
          minPendingX.exists(hubPool.balances(0) >= _) || minPendingY.exists(hubPool.balances(1) >= _)
        }

        flushCandidate.map { case (ids, hubPool) =>
          val vaultBox = index.v2Vault(ctx, scripts, ids).get.getOrElse(
            throw LithosUnavailable("The V2 vault moved during maintenance")
          )
          reserveSignAndBroadcast(LD2Custody.flush(ctx, hubPool, vaultBox, wallet.p2pk), "scheduled-flush")
        }.orElse {
          if (!refresh) {
            None
          } else {
            val hubEntries = liveHubOpt.toVector.map(_._2)
            val clEntries  = index.v2PositionsForRefresh(ctx, scripts).get

            (hubEntries ++ clEntries)
              .filter { pool =>
                pool.balances(2) - pool.minRent >= minerFee &&
                ctx.getHeight.toLong - pool.input.input.getCreationHeight > LD2Custody.RefreshAge
              }
              .sortBy(_.input.input.getCreationHeight)
              .headOption
              .map(oldest => reserveSignAndBroadcast(LD2Custody.refresh(ctx, oldest, wallet.p2pk), "scheduled-refresh"))
              .orElse {
                hubIdsOpt.flatMap(index.v2Vault(ctx, scripts, _).get)
                  .filter(v => ctx.getHeight.toLong - v.input.getCreationHeight > LD2Custody.RefreshAge)
                  .map(vault => reserveSignAndBroadcast(LD2Custody.refreshVault(ctx, vault, wallet.p2pk), "scheduled-refresh-vault"))
              }
          }
        }
      }
    }

  /** Renew at most one aged provision whose bearer NFT is held by this wallet. */
  def maintainProvisions(): Option[JsObject] =
    if (!clientEnabled || scriptsOpt.isEmpty || hubIdsOpt.isEmpty) None
    else withMutationLock("provision maintenance") { ctx =>
    for {
      scripts <- scriptsOpt
      ids     <- hubIdsOpt
      poolScripts = scripts.fullRangePool(ids)
      outcome <- {
        val confirmedAndUnspent = MempoolOptions(excludeMempoolSpent = true)
        val oldest = nodeApi.unspentBoxesByTokenId(ids.provisionToken.toString, Paging(0, MaxProvisionRenewalReads),
          SortDirection.Asc, confirmedAndUnspent).get
        val eligible = oldest.iterator
          .filter(entry => ctx.getHeight.toLong - entry.box.creationHeight > LD2Custody.ProvisionRefreshAge)
          .flatMap(entry => Try(LD2Custody.provision(entry.box.toInputUTXO(ctx), poolScripts, ids)).toOption)
          .find { prov =>
            nodeApi.unspentBoxesByTokenId(prov.ownerId.toString, Paging(0, 2), SortDirection.Desc,
              confirmedAndUnspent).toOption.exists(_.exists { entry =>
              wallet.signableTrees(entry.ergoTree) &&
                entry.assets.exists(asset => asset.tokenId == prov.ownerId.toString && asset.amount == 1L)
            })
          }
        eligible.map { prov =>
          val plan = LD2Custody.refreshProvision(ctx, poolScripts, prov, wallet.p2pk)
          reserveSignAndBroadcast(plan, "scheduled-refresh-provision", Vector("provisionBoxId"))
        }
      }
    } yield outcome
  }

  // ── Full-range pool creation & permissionless advancement ──────────────────────────────────────

  /**
   * `POST /dex/v2/pools/create/check` (`send = false`) and `POST /dex/v2/pools/create` (`send = true`).
   *
   * Canonicalizes the pair, builds and signs all 5 transactions (`request` + 4 `LD2_FullRangeCreate`
   * stages) before broadcasting any, verifies the created pool and first provision read back cleanly,
   * and broadcasts sequentially stopping on the first refusal.
   */
  def createPool(body: JsObject, send: Boolean): JsObject = {
    def runCreate(ctx: BlockchainContext): JsObject = {
      val scripts = requireScripts
      val rawX    = parseAssetOpt(requireField[String](body, "tokenX"))
      val rawY    = parseAssetOpt(requireField[String](body, "tokenY"))
      require(rawX != rawY, "tokenX and tokenY must differ")
      val rawAmountX = requirePositiveLong(body, "amountX")
      val rawAmountY = requirePositiveLong(body, "amountY")

      // Canonicalize pair ordering: ERG is always X; on token pairs X has the lower signed BigInt.
      val (canonXBytes, _) = LD2SettlementBuilder.canonicalPair(rawX, rawY)
      val xMatchesCanon = rawX.fold(LD2Settlement.ErgId)(_.getBytes).sameElements(canonXBytes)
      val (tokenX, tokenY, amountX, amountY) =
        if (xMatchesCanon) (rawX, rawY.getOrElse(throw LithosBadRequest("tokenY cannot be ERG")), rawAmountX, rawAmountY)
        else (rawY, rawX.getOrElse(throw LithosBadRequest("tokenX and tokenY cannot both be ERG")), rawAmountY, rawAmountX)

      val rentBuffer = optionalField[String](body, "rentBuffer").map(parseRawLong(_, "rentBuffer"))
        .getOrElse(LDHelpers.MIN_RENT)
      require(rentBuffer >= LDHelpers.MIN_RENT, s"rentBuffer must be at least ${LDHelpers.MIN_RENT}")

      val policy: Vector[Long] =
        if (body.value.contains("policy")) requirePolicy(body, "policy", 4)
        else {
          val prot     = optionalField[Long](body, "protectedFeeNum").getOrElse(LD2Genesis.DefaultFullRangePolicy(1))
          val pubPaid  = optionalField[Long](body, "publicPaidOutBps").getOrElse(LD2Genesis.DefaultFullRangePolicy(2))
          val protPaid = optionalField[Long](body, "protectedPaidOutBps").getOrElse(LD2Genesis.DefaultFullRangePolicy(3))
          LD2Genesis.fullRangePolicy(protectedFeeNum = prot, publicPaidOutBps = pubPaid, protectedPaidOutBps = protPaid)
        }

      val seed = LD2Genesis.FullRangeSeed(tokenX, tokenY, amountX, amountY, rentBuffer, policy)
      val requestBox = LD2Genesis.fullRangeRequest(scripts, seed, wallet.contract)
      val creationValue = requestBox.value
      val networkFee = Math.multiplyExact(5L, minerFee)

      val existingSamePair = Try(index.v2FullRanges(ctx, scripts).get._1).getOrElse(Vector.empty)
        .filter(p => p.tokenX == tokenX && p.tokenY == tokenY)
        .map(p => s"V2 full-range pool ${p.id} already trades this pair")
      val rawUnitsPerErgOpt =
        if (tokenX.isEmpty && amountX > 0L) Some(BigInt(amountY) * Parameters.OneErg / BigInt(amountX))
        else None
      val coarsePrecision = rawUnitsPerErgOpt.exists(_ < CoarsePrecisionRawUnitsPerErg)
      val warnings = existingSamePair ++ (
        if (coarsePrecision)
          Seq(s"tokenY has fewer than $CoarsePrecisionRawUnitsPerErg raw units per ERG at the starting price; small swaps will suffer coarse rounding")
        else Seq.empty
      )

      val quoteJson = Json.obj(
        "tokenX"               -> formatAsset(tokenX),
        "tokenY"               -> tokenY.toString,
        "tokenXMeta"           -> assetMeta(tokenX),
        "tokenYMeta"           -> assetMeta(Some(tokenY)),
        "amountX"              -> amountX.toString,
        "amountY"              -> amountY.toString,
        "rawUnitsPerX"         -> rawUnitsPerErgOpt.map(_.toString),
        "coarsePrecision"      -> coarsePrecision,
        "rentBuffer"           -> rentBuffer.toString,
        "policy"               -> policy.map(_.toString),
        "creationValueNanoErg" -> creationValue.toString,
        "networkFeeNanoErg"    -> networkFee.toString,
        "warnings"             -> warnings
      )

      if (!send) {
        quoteJson
      } else {
        if (!optionalField[Boolean](body, "acknowledgeLocked").contains(true)) {
          throw LithosBadRequest("A new pool's vault and locked supply cannot be taken back: set 'acknowledgeLocked' to true")
        }
        val allocation = funding.reserve(Math.addExact(creationValue, minerFee), requestBox.tokens)

        val signedChain = try {
          val unsignedReq = TxBuilder(ctx)
            .setInputs(allocation.inputs: _*)
            .setOutputs(requestBox, UTXO.feeBox(minerFee))
            .buildTx(0L, wallet.p2pk)
          val signedReq = wallet.sign(unsignedReq)
          val requestOut = InputUTXO(signedReq.getOutputsToSpend.get(0))
          val stageTxs = LD2Genesis.fullRangeCreation(ctx, scripts, requestOut, wallet.p2pk).map(wallet.sign)
          require(stageTxs.size == 4, s"Expected 4 creation stages, got ${stageTxs.size}")

          // Verify final pool and first provision read back cleanly before broadcasting anything.
          val finalOuts = stageTxs.last.getOutputsToSpend
          val createdPool = LD2Swaps.fullRange(InputUTXO(finalOuts.get(0)), scripts).get
          val ids = createdPool.fullRangeIds.getOrElse(throw new IllegalStateException("Created pool missing full-range IDs"))
          val createdVault = InputUTXO(finalOuts.get(1))
          val createdProv = LD2Custody.provision(InputUTXO(finalOuts.get(2)), scripts.fullRangePool(ids), ids)
          val createdOwner = InputUTXO(finalOuts.get(3))
          require(createdVault.tokens.headOption.exists(_.id == ids.vaultNft), "Created vault box missing vault NFT")
          require(createdOwner.contract == wallet.contract && createdOwner.tokens.headOption.exists(_.id == createdProv.ownerId),
            "Created owner NFT box does not match creator wallet or provision owner")

          (signedReq +: stageTxs.toVector, ids, createdProv.ownerId, createdProv.box.id)
        } catch {
          case NonFatal(ex) =>
            allocation.release()
            throw ex
        }

        val (allTxs, ids, ownerNft, provBoxId) = signedChain
        val broadcaster = new EngineBroadcast(engine, nodeApi)
        var stopped = false
        val steps = allTxs.zipWithIndex.map { case (tx, i) =>
          val stepName = CreationStepNames(i)
          val txId = transactions.candidate.BlockTxMessages.CandidateTx.txId(tx)
          val allocations = if (i == 0) Seq(allocation) else Seq.empty
          if (stopped) {
            allocations.foreach(_.release())
            Json.obj("step" -> stepName, "txId" -> txId, "outcome" -> DexPoolCreation.Unsent,
              "reason" -> "an earlier creation transaction was not accepted")
          } else Try(broadcaster.send(tx, allocations, s"dex-v2:create:$stepName", () => true)) match {
            case Success(r) =>
              stopped = r.outcome != EngineBroadcast.Accepted
              Json.obj("step" -> stepName, "txId" -> r.txId, "outcome" -> r.outcome, "reason" -> r.reason)
            case Failure(ex) if i == 0 =>
              throw ex
            case Failure(ex) =>
              stopped = true
              Json.obj("step" -> stepName, "txId" -> txId, "outcome" -> DexPoolCreation.Unsent,
                "reason" -> Option(ex.getMessage))
          }
        }
        val overall = steps.find(s => (s \ "outcome").as[String] != EngineBroadcast.Accepted)
          .map(s => (s \ "outcome").as[String]).getOrElse(EngineBroadcast.Accepted)

        quoteJson ++ Json.obj(
          "outcome"        -> overall,
          "poolNft"        -> ids.poolNft.toString,
          "vaultNft"       -> ids.vaultNft.toString,
          "provisionToken" -> ids.provisionToken.toString,
          "ownerNft"       -> ownerNft.toString,
          "provisionBoxId" -> provBoxId.toString,
          "steps"          -> steps
        )
      }
    }

    if (send) withMutationLock("create pool")(runCreate) else withUpcomingContext(runCreate)
  }

  /**
   * Permissionlessly advance stranded `LD2_FullRangeCreate` boxes (stage 0..3) through their
   * remaining creation stages using zero wallet ERG (each stage pays its fee from the stage box).
   */
  def advanceCreations(): Option[JsObject] =
    if (!clientEnabled || scriptsOpt.isEmpty) None
    else withMutationLock("advance creations") { ctx =>
      scriptsOpt.flatMap { scripts =>
        val pending = index.v2PendingCreations(ctx, scripts, MaxAdvancedCreationsPerPass, unadvanceable.contains).get
        if (pending.isEmpty) None
        else {
          val broadcaster = new EngineBroadcast(engine, nodeApi)
          val results = pending.flatMap { box =>
            // Set once only the box itself can be at fault: a box whose provenance is refuted, or whose
            // stages cannot be signed, never advances, since nothing about it changes. A provenance read
            // that fails or is pending is retried on a later pass.
            var boxAtFault = false
            val advanced = Try {
              val startStage = Try(box.parseCollReg[Long](3).headOption.map(_.toInt).getOrElse(-1)).getOrElse(-1)
              if (startStage >= 1) {
                val poolNft = box.tokens.headOption.map(_.id)
                  .getOrElse { boxAtFault = true; throw new IllegalArgumentException(s"Creation box ${box.id} missing pool NFT") }
                val provenance = LDDeployments.classifyV2FullRangeCreation(nodeApi, poolNft, scripts).get
                boxAtFault = provenance == LDDeployments.Provenance.Refuted
                require(provenance == LDDeployments.Provenance.Proven,
                  s"Creation box ${box.id} has no confirmed stage-0 creation for pool NFT $poolNft")
              }
              boxAtFault = true
              require(startStage >= 0 && startStage <= 3, s"Creation box ${box.id} has invalid stage $startStage")
              val stages = (startStage until 4).foldLeft((Vector.empty[org.ergoplatform.appkit.SignedTransaction], box)) {
                case ((built, current), _) =>
                  val signed = wallet.sign(LD2Genesis.creationStage(ctx, scripts, current, wallet.p2pk))
                  val next = InputUTXO(signed.getOutputsToSpend.get(0))
                  (built :+ signed, next)
              }._1
              boxAtFault = false
              var stopped = false
              val outcomes = stages.map { tx =>
                val txId = transactions.candidate.BlockTxMessages.CandidateTx.txId(tx)
                if (stopped) Json.obj("txId" -> txId, "outcome" -> DexPoolCreation.Unsent)
                else {
                  val res = broadcaster.send(tx, Seq.empty, "dex-v2:advance-creation", () => true)
                  stopped = res.outcome != EngineBroadcast.Accepted
                  Json.obj("txId" -> res.txId, "outcome" -> res.outcome, "reason" -> res.reason)
                }
              }
              Json.obj("boxId" -> box.id.toString, "stages" -> outcomes)
            }
            advanced.failed.foreach { ex =>
              if (boxAtFault) {
                if (unadvanceable.size >= MaxUnadvanceable) unadvanceable.clear()
                unadvanceable.add(box.id.toString)
              }
              logger.debug(s"Creation box ${box.id} cannot advance: ${ex.getMessage}")
            }
            advanced.toOption
          }
          if (results.isEmpty) None else Some(Json.obj("advanced" -> results))
        }
      }
    }

  // ── Status, quotes and wallet views ────────────────────────────────────────────────────────────

  /**
   * `GET /dex/v2/status`: the deployment's identity, the live singleton's parameters and today's LIT
   * fee quote. `params` is null while the singleton cannot be read; nothing protected can fill then.
   */
  def status(): JsObject = withUpcomingContext { ctx =>
    val scripts      = requireScripts
    val lit          = scripts.protocol.litId
    val singletonOpt = index.v2Singleton(ctx, scripts).get
    val liveV1Hub    = v1Hub(ctx, scripts, singletonOpt)
    val ergLit       = ergLitEntries(ctx, scripts, liveV1Hub)
    val litPrice     = singletonOpt.flatMap(s => LD2Settlement.litPrice(s.params, ergLit, lit.getBytes))
    val litQuote     = singletonOpt.flatMap(s => LD2Settlement.litFeeQuote(s.params, ergLit, lit.getBytes, LitFeeCushionBps))
    Json.obj(
      "enabled"           -> true,
      "executionHeight"   -> ctx.getHeight,
      "singletonBoxId"    -> singletonOpt.map(_.input.id.toString),
      "hubPoolId"         -> hubIdsOpt.map(_.poolNft.toString),
      "litTokenId"        -> lit.toString,
      "v1HubPoolId"       -> liveV1Hub.map(_.input.tokens.head.id.toString),
      "params"            -> singletonOpt.fold[JsValue](JsNull)(s => paramsJson(s.params)),
      // Raw LIT per raw nanoERG at the listed ERG/LIT midpoint, as the LIT fee prices it
      "litPerErgMidpoint" -> litPrice.map { case (refY, refX) =>
        (BigDecimal(refY) / BigDecimal(refX)).setScale(9, BigDecimal.RoundingMode.HALF_EVEN).toString },
      "litTierQuoteLit"   -> litQuote.map(_.toString),
      "presets"           -> presetsJson
    )
  }

  private def presetsJson: JsObject = Json.obj(
    "cl" -> LD2Genesis.ClPresets.map { p =>
      Json.obj(
        "id"               -> p.id,
        "name"             -> p.name,
        "publicFeeBps"     -> p.publicFeeBps,
        "protectedFeeBps"  -> p.protectedFeeBps,
        "paidOutBps"       -> p.paidOutBps,
        "compoundShareBps" -> p.compoundShareBps,
        "offsetRange"      -> p.offsetRange,
        "default"          -> p.isDefault,
        "guidance"         -> p.guidance,
        "policy"           -> p.policy.map(_.toString)
      )
    },
    "fullRange" -> LD2Genesis.FullRangePresets.map { p =>
      Json.obj(
        "id"                  -> p.id,
        "name"                -> p.name,
        "publicFeeBps"        -> p.publicFeeBps,
        "protectedFeeBps"     -> p.protectedFeeBps,
        "publicPaidOutBps"    -> p.publicPaidOutBps,
        "protectedPaidOutBps" -> p.protectedPaidOutBps,
        "default"             -> p.isDefault,
        "guidance"            -> p.guidance,
        "policy"              -> p.policy.map(_.toString)
      )
    }
  )

  private def paramsJson(p: LD2Settlement.Params): JsObject = Json.obj(
    "minLithosFeeErg"   -> p.minLithosFeeErg.toString,
    "minLitTierErg"     -> p.minLitTierErg.toString,
    "minLitFeeValueErg" -> p.minLitFeeValueErg.toString,
    "buyLitUnitErg"     -> p.effectiveBuyLitErg.toString,
    "minLitDepthErg"    -> p.minLitDepthErg.toString,
    "litFeeCushionBps"  -> LitFeeCushionBps,
    "publicExecFeeErg"  -> DefaultPublicExecFeeErg.toString,
    "defaultExpiryBlocks" -> DefaultPublicOrderExpiryBlocks,
    "defaultMaxDropBps" -> DefaultMaxDropBps,
    // The CoW split is held in tenths of a basis point
    "cowFeeBps"         -> BigDecimal(p.cowLpTenthBps + p.cowRollupTenthBps) / 10,
    "cowLpFeeBps"       -> BigDecimal(p.cowLpTenthBps) / 10,
    "cowRollupFeeBps"   -> BigDecimal(p.cowRollupTenthBps) / 10,
    "routedTraderBps"   -> (10000L - p.routedLpBps - p.routedRollupBps),
    "routedRollupBps"   -> p.routedRollupBps,
    "routedLpBps"       -> p.routedLpBps,
    "chainLegacyTargetBps" -> p.chainLegacyTargetBps,
    "chainAllV2TargetBps"  -> p.chainAllV2TargetBps,
    "arbRebateBps"      -> p.rebateBps,
    "chainExitFeeErg"   -> LD2Settlement.ChainExitFeeErg.toString,
    "minRentNanoErg"    -> LDHelpers.MIN_RENT.toString,
    "maxStreamChunks"   -> MaxStreamChunks
  )

  /** The Lithos fees an order of `feeTier` pays: `(ERG, raw LIT)`, from the body when it names them. */
  private def lithosFees(body: JsObject,
                         params: LD2Settlement.Params,
                         ergLit: => Seq[LD2Settlement.Entry],
                         lit: ErgoId,
                         paysLit: Boolean): (Long, Long) = {
    if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
      throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
    }
    val erg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
      .getOrElse(if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
    val litFee =
      if (!paysLit) 0L
      else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
        LD2Settlement.litFeeQuote(params, ergLit, lit.getBytes, LitFeeCushionBps).getOrElse(
          throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))
    (erg, litFee)
  }

  private def feeTierOf(body: JsObject): Boolean = optionalField[String](body, "feeTier").getOrElse("erg") match {
    case "erg" => false
    case "lit" => true
    case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
  }

  /**
   * One direct settlement order's quote on its pair: the expected output, the legs its residual
   * takes, the venues it names, and its fee and impact. `None` when no listed venue can fill it.
   */
  private final case class DirectQuote(amountOut: Long, legs: Vector[LD2SettlementBuilder.PlannedLeg],
                                       venues: Vector[ErgoId], effectiveFeeBps: Long, poolFeeAmountIn: Long,
                                       priceImpactBps: Long)

  // Default R5 references must survive withdrawal of a CL position used by today's route.
  private def stableReferences(live: Vector[LD2SettlementBuilder.Venue],
                               tokenIn: Option[ErgoId],
                               tokenOut: Option[ErgoId]): Option[Vector[ErgoId]] = {
    val (x, y) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val ids = live.filter(_.entry.onPair(x, y)).collect {
      case v: LD2SettlementBuilder.V2Venue if v.pool.isFullRange => v.pool.id
      case v: LD2SettlementBuilder.V1HubVenue => v.pool.poolNFT
    }
    Option(ids).filter(_.nonEmpty)
  }

  private def directQuote(liveVenues: Vector[LD2SettlementBuilder.Venue],
                          singleton: LD2SettlementBuilder.Singleton,
                          tokenIn: Option[ErgoId],
                          tokenOut: Option[ErgoId],
                          amountIn: Long,
                          namedVenues: Option[Vector[ErgoId]]): Option[DirectQuote] = {
    val params     = singleton.params
    val (px, py)   = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val opened     = LD2ChainPlanner.afterOpeningArbs(params, liveVenues.filter(_.entry.onPair(px, py)))
    val entries    = opened.map(_.entry)
    val named      = namedVenues.orElse(stableReferences(liveVenues, tokenIn, tokenOut))
    // Only an explicit selection restricts the preview. Every listed rival still binds best execution.
    val allowed    = namedVenues.fold(opened) { ids =>
      val selected = ids.map(_.toString).toSet
      opened.filter(v => selected(v.idHex))
    }
    LD2ChainPlanner.directLegs(params, entries, allowed, tokenIn, tokenOut, amountIn).map { case (owed, legs) =>
      val traded  = legs.filter(_.amountIn > 0L)
      val inTotal = BigInt(traded.map(_.amountIn).sum)
      val feeIn   = traded.map(l => BigInt(l.amountIn) * (10000L - l.venue.entry.feeNum)).sum
      val effBps  = if (inTotal > 0) (feeIn / inTotal).toLong else 0L
      val venues  = named.getOrElse(traded.map(l => new ErgoId(l.venue.entry.id)).distinct)
      DirectQuote(owed, legs, venues, effBps, (feeIn / 10000).toLong,
        impactBps(params, entries, tokenIn, tokenOut, amountIn, owed, effBps))
    }
  }

  /**
   * How far `amountOut` falls short of `amountIn` at the pair's midpoint, net of `feeBps`: the price
   * impact alone. The midpoint is the CoW one when the pair has a priced venue, else its reserves.
   */
  private def impactBps(params: LD2Settlement.Params,
                        entries: Seq[LD2Settlement.Entry],
                        tokenIn: Option[ErgoId],
                        tokenOut: Option[ErgoId],
                        amountIn: Long,
                        amountOut: Long,
                        feeBps: Long): Long = {
    val (px, py) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val sellsX   = LD2Settlement.canon(tokenIn).sameElements(px)
    val onPair   = entries.filter(_.onPair(px, py))
    val (cowY, cowX) = LD2Settlement.midpoint(params, onPair)
    val (refY, refX) =
      if (cowX > 0 && cowY > 0) (BigDecimal(cowY), BigDecimal(cowX))
      else (onPair.map(e => BigDecimal(e.curY) + BigDecimal(e.virtualY)).sum,
        onPair.map(e => BigDecimal(e.curX) + BigDecimal(e.virtualX)).sum)
    if (refX <= 0 || refY <= 0) 0L
    else {
      val spotOut = if (sellsX) BigDecimal(amountIn) * refY / refX else BigDecimal(amountIn) * refX / refY
      val gross   = spotOut * (10000 - feeBps) / 10000
      if (gross <= 0) 0L else ((gross - amountOut) * 10000 / gross).max(0).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong
    }
  }

  private def venueKind(venue: LD2SettlementBuilder.Venue): String = venue match {
    case v: LD2SettlementBuilder.V2Venue =>
      if (v.pool.isCL) "CL" else if (hubIdsOpt.exists(_.poolNft == v.pool.id)) "hub" else "full-range"
    case _: LD2SettlementBuilder.V1HubVenue => "v1-hub"
    case l: LD2SettlementBuilder.LegacyVenue if l.kind == LD2Settlement.KindMewT2T => "mew"
    case _                                  => "legacy"
  }

  private def legsJson(legs: Vector[LD2SettlementBuilder.PlannedLeg], amountIn: Long): Vector[JsObject] =
    legs.filter(_.amountIn > 0L).map { leg =>
      val publicBps: JsValue = leg.venue match {
        case v: LD2SettlementBuilder.V2Venue => JsNumber(10000L - v.pool.publicFeeNum)
        case _                               => JsNull
      }
      Json.obj(
        "poolId"          -> leg.venue.idHex,
        "poolBoxId"       -> leg.venue.input.id.toString,
        "kind"            -> venueKind(leg.venue),
        "amountIn"        -> leg.amountIn.toString,
        "amountOut"       -> leg.amountOut.toString,
        "shareBps"        -> (BigInt(leg.amountIn) * 10000 / BigInt(amountIn)).toLong,
        "protectedFeeBps" -> (10000L - leg.venue.entry.feeNum),
        "publicFeeBps"    -> publicBps
      )
    }

  /**
   * `POST /dex/v2/orders/check`: quote one order without signing. A protected order is quoted as a
   * settlement fills it, across every listed venue on its pair at the protected fee; a public one as
   * `POST /dex/v2/swap/check` quotes it.
   */
  def checkOrder(body: JsObject): JsObject = withUpcomingContext { ctx =>
    val scripts     = requireScripts
    val lit         = scripts.protocol.litId
    val tokenInOpt  = parseAssetOpt(requireField[String](body, "tokenIn"))
    val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
      .getOrElse(if (tokenInOpt.isEmpty) Some(lit) else None)
    if (tokenInOpt == tokenOutOpt) throw LithosBadRequest("tokenIn and tokenOut must differ")
    val amountIn    = requirePositiveLong(body, "amountIn")
    val isProtected = optionalField[Boolean](body, "protected").getOrElse(true)
    val fallback    = optionalField[Int](body, "publicFallbackHeight").getOrElse(0)
    val named = optionalField[Vector[String]](body, "venues")
      .orElse(optionalField[Vector[String]](body, "poolIds")).filter(_.nonEmpty).map(_.map(parseHexId))

    if (!isProtected) {
      val quote = swap(body - "protected" - "venues" ++ named.fold(Json.obj())(v => Json.obj("poolIds" -> v.map(_.toString))),
        send = false)
      quote ++ Json.obj("executionHeight" -> ctx.getHeight, "lithosExecFeeErg" -> "0", "lithosExecFeeLit" -> "0",
        "venues" -> (quote \ "legs").as[Vector[JsObject]].map(l => (l \ "poolId").as[String]))
    } else {
      val singleton = index.v2Singleton(ctx, scripts).get.getOrElse(
        throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
      lazy val live    = planningVenues(ctx, scripts, Some(singleton))
      lazy val ergLit  = LD2Settlement.ergLitEntries(live.map(_.entry), lit.getBytes)
      val paysLit      = feeTierOf(body)
      val (ergFee, litFee) = lithosFees(body, singleton.params, ergLit, lit, paysLit)
      val quote = directQuote(live, singleton, tokenInOpt, tokenOutOpt, amountIn, named)
        .getOrElse(throw LithosUnprocessable("No listed venue on this pair can fill the order"))
      // Each output-0 venue on the pair quoted alone at full size: the listed set admits only the best start
      val entries      = live.map(_.entry)
      val alternatives = LD2ChainPlanner.directAlternatives(singleton.params, live, tokenInOpt, tokenOutOpt, amountIn)
      val bestAlt      = alternatives.filter(_.amountOut > quote.amountOut).sortBy(a => (-a.amountOut, a.slotZero.map(_.idHex)))
        .headOption
      val bestOut      = bestAlt.fold(quote.amountOut)(_.amountOut)
      val slippageBps  = optionalField[Long](body, "slippageBps").getOrElse(DefaultSlippageBps)
      if (slippageBps < 0L || slippageBps > 10000L) throw LithosBadRequest("slippageBps must be between 0 and 10000")
      val entered      = optionalField[String](body, "minOutput").map(parseRawLong(_, "minOutput"))
      val suggestedMin = LD2ChainPlanner.suggestedMinOutput(bestOut, slippageBps, entered)
      val warnings =
        (if (quote.amountOut >= suggestedMin) Vector.empty
        else Vector(s"Through the listed venues this order fills ${quote.amountOut}, under the suggested minimum $suggestedMin" +
          bestAlt.flatMap(_.slotZero).fold("")(v => s" from ${v.idHex}, which returns $bestOut at this size") +
          ". With that minimum the order waits for a settlement that can meet it")) ++
        (if (fallback <= 0) Vector.empty
        else Vector("From its fallback height any executor may fill this order at minOutput: public fills are held to that " +
          "minimum only, not to the protected quote tolerance"))
      Json.obj(
        "executionHeight"     -> ctx.getHeight,
        "tokenIn"             -> formatAsset(tokenInOpt),
        "tokenOut"            -> formatAsset(tokenOutOpt),
        "amountIn"            -> amountIn.toString,
        "amountOut"           -> quote.amountOut.toString,
        "priceImpactBps"      -> quote.priceImpactBps,
        "effectiveFeeBps"     -> quote.effectiveFeeBps,
        "poolFeeAmountIn"     -> quote.poolFeeAmountIn.toString,
        "lithosExecFeeErg"    -> ergFee.toString,
        "lithosExecFeeLit"    -> litFee.toString,
        "publicExecFeeErg"    -> (if (fallback > 0) DefaultPublicExecFeeErg else 0L).toString,
        "defaultExpiryHeight" -> (ctx.getHeight + DefaultPublicOrderExpiryBlocks),
        "venues"              -> quote.venues.map(_.toString),
        "legs"                -> legsJson(quote.legs, amountIn),
        "alternatives"        -> alternatives.map { a =>
          Json.obj(
            "slotZeroVenue"  -> a.slotZero.map(_.idHex),
            "kind"           -> a.slotZero.map(venueKind),
            "amountOut"      -> a.amountOut.toString,
            "priceImpactBps" -> impactBps(singleton.params, entries, tokenInOpt, tokenOutOpt, amountIn, a.amountOut,
              legsFeeBps(a.legs)),
            "legs"           -> legsJson(a.legs, amountIn)
          )
        },
        "bestExecutableOut"   -> bestOut.toString,
        "slippageBps"         -> slippageBps,
        "suggestedMinOutput"  -> suggestedMin.toString,
        "warnings"            -> warnings
      )
    }
  }

  /** Input-weighted protected fee of `legs`, in basis points. */
  private def legsFeeBps(legs: Vector[LD2SettlementBuilder.PlannedLeg]): Long = {
    val traded = legs.filter(_.amountIn > 0L)
    val in     = BigInt(traded.map(_.amountIn).sum)
    if (in <= 0) 0L else (traded.map(l => BigInt(l.amountIn) * (10000L - l.venue.entry.feeNum)).sum / in).toLong
  }

  // ── Other markets on a pair ──

  /** Pools one market answer lists at most, deepest first. */
  private val MaxMarketPools: Int = 16
  /** Mew pools as of one block, since every pair's answer at that block reads the same scan. */
  private val mewScan = new java.util.concurrent.atomic.AtomicReference(
    Option.empty[(Int, Vector[LD2SettlementBuilder.LegacyVenue], Boolean)])

  /**
   * `GET /dex/v2/market`: every ErgoDEX AMM pool and Mew token/token pool trading `tokenA` against `tokenB`,
   * deepest first, to price a pair that no V2 pool holds.
   *
   * ErgoDEX pools come from the pool tracker, which follows the node's tip and reads no pool box per request.
   * Mew pools come from one scan of their tree per block; Mew lists token/token pools only. A pool's `price` is
   * its mid price before fees, `tokenB` per `tokenA` in display units. Its `depthErg` values both sides at the mid
   * price of the deepest ErgoDEX ERG pool of a side's token, and is null when neither side has one. Anyone can
   * make a pool at any price, so weigh a price by its depth.
   */
  def market(tokenA: String, tokenB: String): JsObject = withUpcomingContext { ctx =>
    val a = parseAssetOpt(tokenA)
    val b = parseAssetOpt(tokenB)
    if (a == b) throw LithosBadRequest("tokenA and tokenB must differ")
    val tracked = index.trackedPools()
    val ergoDex = tracked.fold(Vector.empty[transactions.batching.ergodex.ErgoDexPool])(t => LD2Market.ergoDexPools(t.pools))
    val (mew, mewCut) =
      if (a.isEmpty || b.isEmpty) (Vector.empty[LD2SettlementBuilder.LegacyVenue], false)
      else {
        val height = ctx.getHeight
        mewScan.get.collect { case (h, v, c) if h == height => (v, c) }.getOrElse {
          val (found, cut) = LD2MewPools.scan(nodeApi, ctx).get
          val venues = found.map(_._1)
          mewScan.set(Some((height, venues, cut)))
          (venues, cut)
        }
      }
    val pools = LD2Market.list(a.map(_.toString), b.map(_.toString), decimalsOf(a), decimalsOf(b), ergoDex, mew,
      MaxMarketPools)
    Json.obj(
      "tokenA"        -> formatAsset(a),
      "tokenB"        -> formatAsset(b),
      "tokenAMeta"    -> assetMeta(a),
      "tokenBMeta"    -> assetMeta(b),
      "ergoDexHeight" -> tracked.map(_.height),
      "complete"      -> (tracked.exists(!_.cut) && !mewCut),
      "pools"         -> pools.map(p => Json.obj(
        "source"   -> p.source,
        "kind"     -> p.kind,
        "poolId"   -> p.poolId,
        "boxId"    -> p.boxId,
        "reserveA" -> p.reserveA.toString,
        "reserveB" -> p.reserveB.toString,
        "feeBps"   -> p.feeBps,
        "price"    -> p.price.map(_.round(new java.math.MathContext(12)).bigDecimal.stripTrailingZeros.toPlainString),
        "depthErg" -> p.depthErg.map(_.toString)))
    )
  }

  // ── This wallet's orders ──

  private val journal = new LD2OrderJournal()
  // A spend followed per entry per listing, and per listing in all: the rest wait for the next one.
  private val MaxFollowsPerEntry: Int = 8
  private val MaxFollowsPerList: Int  = 48

  /** Records a placement this client broadcast, so its end can be reported once its box is spent. */
  private def journalPlacement(result: JsObject, boxField: String, entry: String => LD2OrderJournal.Entry): Unit =
    for {
      boxId   <- (result \ boxField).asOpt[String]
      outcome <- (result \ "outcome").asOpt[String] if outcome != DexPoolCreation.Unsent && outcome != EngineBroadcast.Rejected
    } journal.record(entry(boxId))

  /**
   * `GET /dex/v2/orders`: this wallet's live orders, streams and chained orders, read from chain and
   * mempool, then those this client placed since it started and that have since ended.
   */
  def listOrders(statusFilter: String, limit: Int): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    if (statusFilter != "open" && statusFilter != "all") throw LithosBadRequest("status must be open or all")
    if (limit < 1 || limit > 200) throw LithosBadRequest("limit must be between 1 and 200")
    val height = ctx.getHeight
    val owners = wallet.signableTrees.map(_.toLowerCase(java.util.Locale.ROOT))

    def owned(tree: String): Vector[IndexedBox] = {
      val found = Vector.newBuilder[IndexedBox]
      utils.PagedScan(transactions.batching.Batcher.MaxScannedPerTemplate)(
        utils.PagedScan.byTree(nodeApi, tree, SortDirection.Desc, MempoolOptions.WithMempool)) { indexed =>
        if (recipientTree(indexed.box).exists(owners)) found += indexed
      }
      found.result()
    }

    // Followed before the boxes are read, so a part-filled order's output covers the fills its box shows.
    followJournal(ctx, scripts)
    val live = Vector(scripts.order, scripts.streamOrder, scripts.chainOrder).flatMap(c => owned(c.ergoTreeHex))
      .flatMap(indexed => Try(liveOrderJson(ctx, scripts, indexed, height)).toOption)
    val liveRoots = live.map(_._1).toSet
    val ended = if (statusFilter == "open") Vector.empty else
      journal.all.filter(e => LD2OrderJournal.finished(e.status) && !liveRoots(e.rootId)).map(journalJson)
    Json.obj(
      "executionHeight" -> height,
      "orders"          -> (live.map(_._2) ++ ended).take(limit)
    )
  }

  /** R4 of an order, stream or chain box: its recipient's ErgoTree as hex. */
  private def recipientTree(box: NodeBox): Option[String] =
    box.additionalRegisters.get(4).flatMap(hex => Try {
      val bytes = ErgoValue.fromHex(hex).getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      org.bouncycastle.util.encoders.Hex.toHexString(bytes)
    }.toOption)

  /** A live box as `(rootId, json)`, merged with what the journal knows of its placement. */
  private def liveOrderJson(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, indexed: IndexedBox,
                            height: Int): (String, JsObject) = {
    val input    = indexed.box.toInputUTXO(ctx)
    val boxId    = input.id.toString
    val unconfirmed = indexed.inclusionHeight <= 0
    def base(root: String, kind: String, terms: LD2Orders.Terms): (LD2OrderJournal.Entry, JsObject) = {
      val known = journal.get(root)
      val entry = known.getOrElse(LD2OrderJournal.Entry(
        rootId = root, kind = kind, mode = if (terms.fallbackHeight > 0 && terms.lithosExecFeeErg == 0L) "public" else "protected",
        tokenIn = formatAsset(terms.tokenIn), tokenOut = formatAsset(terms.tokenOut), amountIn = terms.amountIn,
        minOutput = terms.minOut, expectedOut = 0L, placementTxId = indexed.box.transactionId, placedHeight = indexed.inclusionHeight,
        expiryHeight = terms.expiryHeight, fallbackHeight = terms.fallbackHeight,
        feeTier = if (terms.lithosExecFeeLit > 0L) "lit" else "erg", lithosExecFeeErg = terms.lithosExecFeeErg,
        lithosExecFeeLit = terms.lithosExecFeeLit, publicExecFeeErg = terms.publicExecFeeErg,
        venues = terms.venues.map(_.toString), currentBoxId = boxId))
      // Output is known only for a journaled order, and only once the journal has reached this box
      val journaled = if (known.exists(_.currentBoxId == boxId)) journalJson(entry)
        else journalJson(entry) - "filledAmountOut"
      (entry, journaled ++ Json.obj("orderId" -> boxId, "creationHeight" -> indexed.box.creationHeight))
    }
    if (input.contract == scripts.order) {
      val order = LD2Orders.parse(input, scripts).get
      val (_, json) = base(boxId, "order", order.terms)
      boxId -> (json ++ Json.obj("status" -> (if (unconfirmed) LD2OrderJournal.Pending else LD2OrderJournal.Open)))
    } else if (input.contract == scripts.streamOrder && LD2Streams.parseLimit(input, scripts).isSuccess) {
      val limit  = LD2Streams.parseLimit(input, scripts).get
      val root   = new ErgoId(limit.origin).toString
      val (entry, json) = base(root, "limit", limit.terms)
      val total  = math.max(entry.amountIn, limit.limit.left)
      root -> (json ++ Json.obj(
        "status"         -> (if (unconfirmed && root == boxId) LD2OrderJournal.Pending
                             else if (limit.limit.left < total) LD2OrderJournal.Filling else LD2OrderJournal.Open),
        "amountIn"       -> total.toString,
        "minOutput"      -> limit.limit.minOutBig(total).toString,
        "amountLeft"     -> limit.limit.left.toString,
        "minFill"        -> limit.limit.minFill.toString,
        "minInterval"    -> limit.limit.minInterval,
        "nextFillHeight" -> limit.limit.nextFillHeight,
        "expiryHeight"   -> limit.limit.expiryHeight))
    } else if (input.contract == scripts.streamOrder) {
      val stream = LD2Streams.parse(input, scripts).get
      val root   = new ErgoId(stream.origin).toString
      val (entry, json) = base(root, "stream", stream.terms)
      val total  = math.max(entry.chunksTotal, stream.stream.chunksLeft)
      root -> (json ++ Json.obj(
        "status"         -> (if (unconfirmed && root == boxId) LD2OrderJournal.Pending
                             else if (stream.stream.chunksLeft < total) LD2OrderJournal.Filling else LD2OrderJournal.Open),
        "amountIn"       -> Math.multiplyExact(stream.stream.chunkIn, total.toLong).toString,
        "minOutput"      -> Math.multiplyExact(stream.stream.chunkMinOut, total.toLong).toString,
        "chunksTotal"    -> total,
        "chunksLeft"     -> stream.stream.chunksLeft,
        "chunkIn"        -> stream.stream.chunkIn.toString,
        "chunkMinOut"    -> stream.stream.chunkMinOut.toString,
        "minInterval"    -> stream.stream.minInterval,
        "nextFillHeight" -> stream.stream.nextFillHeight,
        "expiryHeight"   -> stream.stream.expiryHeight))
    } else {
      val chain = LD2Chains.parse(input, scripts).get
      val root  = new ErgoId(chain.origin).toString
      val (entry, json) = base(root, "chain", chain.terms)
      root -> (json ++ Json.obj(
        "status"         -> (if (unconfirmed && root == boxId) LD2OrderJournal.Pending
                             else if (chain.hop > 0) LD2OrderJournal.Filling else LD2OrderJournal.Open),
        "tokenIn"        -> formatAsset(chain.chain.tokenIn),
        "tokenOut"       -> formatAsset(chain.chain.tokenOut),
        "amountIn"       -> chain.chain.originalAmountIn.toString,
        "minOutput"      -> chain.chain.minOut.toString,
        "expiryHeight"   -> chain.chain.expiryHeight,
        "currentHop"     -> chain.hop,
        "totalHops"      -> chain.chain.hops,
        "path"           -> chain.chain.path.map(s => formatAsset(s.asset)),
        "exitFeeApplies" -> !LD2Chains.exitsFree(input),
        "exitFeeErg"     -> (if (LD2Chains.exitsFree(input)) 0L else LD2Settlement.ChainExitFeeErg).toString,
        "companionOrderId" -> entry.companionOrderId))
    }
  }

  private def journalJson(e: LD2OrderJournal.Entry): JsObject = Json.obj(
    "orderId"          -> e.currentBoxId,
    "rootOrderId"      -> e.rootId,
    "orderKind"        -> e.kind,
    "mode"             -> e.mode,
    "status"           -> e.status,
    "tokenIn"          -> e.tokenIn,
    "tokenOut"         -> e.tokenOut,
    "amountIn"         -> e.amountIn.toString,
    "minOutput"        -> e.minOutput.toString,
    "expectedOut"      -> e.expectedOut.toString,
    "filledAmountOut"  -> e.filledAmountOut.toString,
    "placementTxId"    -> e.placementTxId,
    "fillTxId"         -> e.fillTxId,
    "creationHeight"   -> e.placedHeight,
    "expiryHeight"     -> e.expiryHeight,
    "fallbackHeight"   -> e.fallbackHeight,
    "feeTier"          -> e.feeTier,
    "lithosExecFeeErg" -> e.lithosExecFeeErg.toString,
    "lithosExecFeeLit" -> e.lithosExecFeeLit.toString,
    "publicExecFeeErg" -> e.publicExecFeeErg.toString,
    "venues"           -> e.venues
  ) ++ (if (e.kind == "stream") Json.obj("chunksTotal" -> e.chunksTotal,
    "chunksLeft" -> math.max(0, e.chunksTotal - e.stepsDone)) else Json.obj()) ++
    (if (e.kind == "chain") Json.obj("currentHop" -> e.stepsDone, "totalHops" -> e.totalHops, "path" -> e.path,
      "companionOrderId" -> e.companionOrderId) else Json.obj())

  /**
   * Follows each unfinished journal entry from its newest known box, one spend at a time: a spend
   * that leaves a successor under the same script moves it on; one that leaves none ends it, as the
   * mode byte it was spent with says. Reads stop at the per-listing budget; the rest wait.
   */
  private def followJournal(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Unit = {
    var budget = MaxFollowsPerList
    journal.all.filterNot(e => LD2OrderJournal.finished(e.status)).foreach { start =>
      var entry = start
      var steps = 0
      var moving = true
      while (moving && steps < MaxFollowsPerEntry && budget > 0) {
        budget -= 1
        steps += 1
        val spent = Try(nodeApi.indexedBoxById(entry.currentBoxId).get).toOption.flatten
        spent.flatMap(b => b.spentTransactionId.map(b -> _)) match {
          case None =>
            moving = false
            if (spent.exists(_.inclusionHeight > 0) && entry.status == LD2OrderJournal.Pending)
              entry = entry.copy(status = LD2OrderJournal.Open)
          case Some((box, txId)) =>
            Try(nodeApi.indexedTransactionById(txId).get).toOption.flatten match {
              case None => moving = false
              case Some(tx) =>
                val mode = box.spendingProof.flatMap(_.extension.get("0")).flatMap(hex =>
                  Try(ErgoValue.fromHex(hex).getValue.asInstanceOf[java.lang.Byte].byteValue).toOption)
                // An order's payout carries its own ID; a stream's, limit order's or chain's, the first box's.
                val payout = tx.outputs.find(o => tagOf(o.box).exists(t => t == entry.currentBoxId || t == entry.rootId))
                val paid = payout.map(o => if (entry.tokenOut == "ERG") o.value
                  else o.assets.filter(_.tokenId.equalsIgnoreCase(entry.tokenOut)).map(_.amount).sum).getOrElse(0L)
                val successor = tx.outputs.find(o => o.ergoTree.equalsIgnoreCase(box.ergoTree) &&
                  originOf(o.box).contains(entry.rootId))
                successor match {
                  case Some(next) =>
                    entry = entry.copy(currentBoxId = next.boxId, status = LD2OrderJournal.Filling,
                      filledAmountOut = entry.filledAmountOut + paid, stepsDone = entry.stepsDone + 1, fillTxId = Some(txId))
                  case None =>
                    moving = false
                    val settled = mode.contains(LD2Orders.ModeSettle) || mode.contains(LD2Orders.ModeFallback)
                    entry = entry.copy(
                      status = if (settled) LD2OrderJournal.Filled
                        else if (mode.contains(LD2Orders.ModeExpire)) LD2OrderJournal.Expired
                        else LD2OrderJournal.Cancelled,
                      filledAmountOut = entry.filledAmountOut +
                        (if (settled) math.max(0L, paid - ownFundsPaidBack(ctx, scripts, entry, box, tx, mode)) else 0L),
                      stepsDone = entry.stepsDone + (if (settled) 1 else 0),
                      fillTxId = Some(txId))
                }
            }
        }
      }
      if (entry != start) journal.update(entry)
    }
  }

  /**
   * How much of a finishing order or chain's payout in `tokenOut` was already its own: box ERG and
   * unused fees come back in the same box as what it bought. A stream or limit fill pays only output.
   */
  private def ownFundsPaidBack(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, entry: LD2OrderJournal.Entry,
                               box: IndexedBox, tx: IndexedTransaction, mode: Option[Byte]): Long = Try {
    entry.kind match {
      case "order" =>
        LD2Orders.parse(box.box.toInputUTXO(ctx), scripts).get.ownFundsInPayout(mode.contains(LD2Orders.ModeFallback))
      case "chain" =>
        // An ErgoDEX pool or V1 hub leg takes input 0, ahead of the singleton.
        val legacyLeg = box.spendingProof.flatMap(_.extension.get("1")).exists(hex =>
          ErgoValue.fromHex(hex).getValue.asInstanceOf[Int] > 0)
        val surplusMade = tx.outputs.exists(o => o.ergoTree.equalsIgnoreCase(scripts.chainSurplus.ergoTreeHex) &&
          LD2Chains.parseSurplus(o.box.toInputUTXO(ctx), scripts).toOption
            .exists(s => new ErgoId(s.origin).toString == entry.rootId))
        LD2Chains.parse(box.box.toInputUTXO(ctx), scripts).get.ownFundsInPayout(legacyLeg, surplusMade)
      case _ => 0L
    }
  }.getOrElse(0L)

  /** R4 of a payout box: the 32-byte ID of the box it pays out. */
  private def tagOf(box: NodeBox): Option[String] =
    box.additionalRegisters.get(4).flatMap(hex => Try {
      val bytes = ErgoValue.fromHex(hex).getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      require(bytes.length == 32)
      org.bouncycastle.util.encoders.Hex.toHexString(bytes)
    }.toOption)

  /** R9 of a stream or chain successor: the origin box ID it carries. */
  private def originOf(box: NodeBox): Option[String] =
    box.additionalRegisters.get(9).flatMap(hex => Try {
      ErgoValue.fromHex(hex).getValue match {
        case c: sigma.Coll[_] if c.length == 32 =>
          org.bouncycastle.util.encoders.Hex.toHexString(c.asInstanceOf[sigma.Coll[Byte]].toArray)
        case _ => throw new IllegalArgumentException("not an origin")
      }
    }.toOption)

  // ── This wallet's liquidity ──

  /** The hub and every genesis-proven full-range pool, each with its identities. */
  private def fullRangePools(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Vector[(LD2Swaps.Pool, LD2Scripts.FullRangeIds)] = {
    val hub = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (others, _) = index.v2FullRanges(ctx, scripts).get
    deduplicateByPoolId(hub ++ others).flatMap(p => p.fullRangeIds.map(p -> _))
  }

  /** The full-range pool a hub operation names with `poolId`, the hub when it names none. */
  private def targetFullRange(ctx: BlockchainContext, scripts: LD2Scripts.Compiled,
                              body: JsObject): (LD2Swaps.Pool, LD2Scripts.FullRangeIds) = {
    val pool = optionalField[String](body, "poolId") match {
      case Some(id) => fetchAuthenticatedPool(ctx, scripts, id)
      case None     => fetchAuthenticatedPool(ctx, scripts, requireHubIds.poolNft.toString)
    }
    pool -> pool.fullRangeIds.getOrElse(throw LithosBadRequest(s"${pool.id} is a CL position, not a full-range pool"))
  }

  /** Raw units of `id` across every entry of `box`. */
  private def tokenAmount(box: InputUTXO, id: ErgoId): Long =
    box.tokens.foldLeft(0L)((sum, t) => if (t.id == id) Math.addExact(sum, t.amount) else sum)

  private def provisionJson(pool: LD2Swaps.Pool, prov: LD2Custody.Provision, height: Int): JsObject = {
    val (accX, accY, supply) = pool.hubAccounting
    val current   = prov.x <= accX && prov.y <= accY
    val (feeX, feeY) = if (current) prov.feesThrough(accX, accY) else (0L, 0L)
    Json.obj(
      "provisionBoxId"    -> prov.box.id.toString,
      "poolId"            -> pool.id.toString,
      "ownerId"           -> prov.ownerId.toString,
      "tokenX"            -> formatAsset(pool.tokenX),
      "tokenY"            -> pool.tokenY.toString,
      "shares"            -> prov.shares.toString,
      "totalSupply"       -> supply.toString,
      "shareBps"          -> (BigInt(prov.shares) * 10000 / supply).toLong,
      "amountX"           -> (BigInt(pool.reserves.realX) * prov.shares / supply).toString,
      "amountY"           -> (BigInt(pool.reserves.realY) * prov.shares / supply).toString,
      "accruedX"          -> feeX.toString,
      "accruedY"          -> feeY.toString,
      // Its share of fees the pool holds until the next flush moves them to the vault
      "pendingX"          -> (BigInt(pool.balances(0)) * prov.shares / supply).toString,
      "pendingY"          -> (BigInt(pool.balances(1)) * prov.shares / supply).toString,
      "checkpointCurrent" -> (prov.x == accX && prov.y == accY),
      // Redeeming the last provision deletes the pool and its vault, paying out all they hold
      "closesPool"        -> LD2Custody.isLastProvision(pool),
      "creationHeight"    -> prov.box.input.getCreationHeight,
      "refreshEligible"   -> (height.toLong - prov.box.input.getCreationHeight > LD2Custody.ProvisionRefreshAge)
    )
  }

  /** Every live provision of `pool`, its pool box left out. */
  private def poolProvisions(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, pool: LD2Swaps.Pool,
                             ids: LD2Scripts.FullRangeIds)(keep: LD2Custody.Provision => Boolean): Vector[LD2Custody.Provision] = {
    val poolScripts = scripts.fullRangePool(ids)
    val guard = poolScripts.provisionGuard.ergoTreeHex
    val found = Vector.newBuilder[LD2Custody.Provision]
    val exhausted = utils.PagedScan(transactions.batching.Batcher.MaxScannedPerTemplate)(paging =>
      nodeApi.unspentBoxesByTokenId(ids.provisionToken.toString, paging, SortDirection.Desc, MempoolOptions.WithMempool)) {
      indexed =>
        if (indexed.box.ergoTree.equalsIgnoreCase(guard))
          Try(LD2Custody.provision(indexed.box.toInputUTXO(ctx), poolScripts, ids)).toOption.filter(keep).foreach(found += _)
    }
    if (!exhausted) throw new LDBoxes.IndexTruncatedException(
      s"pool ${pool.id} has more provisions than one scan reads, so this answer would be partial")
    found.result()
  }

  /** `GET /dex/v2/hub/provisions`: every full-range provision whose owner NFT this wallet holds. */
  def hubProvisions(poolId: Option[String]): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    val held    = LDBoxes.walletTokenIds(nodeApi).map(_.toLowerCase(java.util.Locale.ROOT))
    val pools   = fullRangePools(ctx, scripts).filter { case (p, _) => poolId.forall(id => parseHexId(id) == p.id) }
    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "provisions" -> pools.flatMap { case (pool, ids) =>
        poolProvisions(ctx, scripts, pool, ids)(p => held(p.ownerId.toString.toLowerCase(java.util.Locale.ROOT)))
          .map(provisionJson(pool, _, ctx.getHeight))
      }
    )
  }

  /**
   * `POST /dex/v2/hub/:operation/check`: what `deposit`, `resize`, `redeem`, `claim` or `flush` would
   * move on the full-range pool `poolId` names, the hub by default, without signing.
   */
  def checkHubOperation(operation: String, body: JsObject): JsObject = withUpcomingContext { ctx =>
    val scripts       = requireScripts
    val (pool, ids)   = targetFullRange(ctx, scripts, body)
    val (accX, accY, supply) = pool.hubAccounting
    def target(): LD2Custody.Provision =
      fetchAuthenticatedProvision(ctx, scripts, ids, requireField[String](body, "provisionBoxId"))
    // ERG the payout takes when this redeem closes the pool, which pays out every box it deletes.
    var closePayoutErg = Option.empty[Long]
    // Shares a deposit or a growing resize adds, whose immediate redemption the check quotes
    var added = Option.empty[(Long, Long)]
    val (shares, dX, dY, feeX, feeY, warnings): (Long, Long, Long, Long, Long, Vector[String]) = operation match {
      case "redeem" if LD2Custody.isLastProvision(pool) =>
        val p     = target()
        val vault = index.v2Vault(ctx, scripts, ids).get.getOrElse(
          throw LithosUnavailable("The authenticated V2 vault is unavailable"))
        val (erg, _, _) = LD2Custody.closeAmounts(pool, vault, p)
        closePayoutErg = Some(erg)
        // The pool's whole X and Y leave it; the vault's, fees no provision claimed, count as accrued
        val poolX  = pool.tokenX.fold(pool.reserves.realX + pool.balances(0))(id => tokenAmount(pool.input, id))
        val vaultX = pool.tokenX.fold(vault.value)(id => tokenAmount(vault, id))
        (p.shares, -poolX, -tokenAmount(pool.input, pool.tokenY), vaultX, tokenAmount(vault, pool.tokenY),
          Vector("This is the pool's last provision: redeeming it deletes the pool and its vault and pays out everything they hold"))
      case "deposit" =>
        val s = requirePositiveLong(body, "shares")
        val (x, y) = LD2Custody.shareAmounts(pool, s)
        added = Some((s, 0L))
        (s, x, y, 0L, 0L, Vector.empty)
      case "resize" =>
        val p = target()
        val s = requirePositiveLong(body, "shares")
        if (s == p.shares) throw LithosBadRequest("A resize must change the provision's size")
        val (x, y) = LD2Custody.shareAmounts(pool, s - p.shares)
        val (fx, fy) = p.feesThrough(accX, accY)
        if (s > p.shares) added = Some((s - p.shares, p.shares))
        (s, x, y, fx, fy, Vector.empty)
      case "redeem" =>
        val p = target()
        val (x, y) = LD2Custody.shareAmounts(pool, -p.shares)
        val unclaimed = p.x != accX || p.y != accY
        (p.shares, x, y, 0L, 0L,
          if (unclaimed) Vector("Flush and claim this provision's fees first: a redeem needs a current checkpoint") else Vector.empty)
      case "claim" =>
        val p = target()
        val (fx, fy) = p.feesThrough(accX, accY)
        (p.shares, 0L, 0L, fx, fy,
          if (fx == 0L && fy == 0L) Vector("Nothing has accrued since this provision's checkpoint") else Vector.empty)
      case "flush" =>
        // The pending fees leave the pool for the vault
        (0L, -pool.balances(0), -pool.balances(1), 0L, 0L,
          if (pool.balances(0) == 0L && pool.balances(1) == 0L) Vector("The pool holds no pending fees") else Vector.empty)
      case _ => throw LithosNotFound(s"Unknown V2 hub check $operation")
    }
    val protection = added.fold(Json.obj()) { case (extra, held) =>
      depositProtection(pool, extra, held, optionalField[String](body, "budgetX").map(parseRawLong(_, "budgetX")),
        optionalField[String](body, "budgetY").map(parseRawLong(_, "budgetY")))
    }
    val protectionWarnings = (protection \ "warnings").asOpt[Vector[String]].getOrElse(Vector.empty)
    Json.obj(
      "operation"       -> operation,
      "executionHeight" -> ctx.getHeight,
      "poolId"          -> pool.id.toString,
      "poolBoxId"       -> pool.input.id.toString,
      "vaultNft"        -> ids.vaultNft.toString,
      "shares"          -> shares.toString,
      "totalSupply"     -> supply.toString,
      // Signed: positive amounts enter the pool, negative ones leave it
      "amountX"         -> math.abs(dX).toString,
      "amountY"         -> math.abs(dY).toString,
      "signedAmountX"   -> dX.toString,
      "signedAmountY"   -> dY.toString,
      "accruedX"        -> feeX.toString,
      "accruedY"        -> feeY.toString,
      "minerFeeNanoErg" -> minerFee.toString,
      "warnings"        -> (warnings ++ protectionWarnings)
    ) ++ (protection - "warnings") ++ (if (operation == "redeem") Json.obj("closesPool" -> closePayoutErg.isDefined) else Json.obj()) ++
      closePayoutErg.fold(Json.obj())(erg => Json.obj("payoutNanoErg" -> erg.toString))
  }

  /**
   * What redeeming `extra` newly added shares at once would return per side, a share count within the budget
   * that loses less, and warnings. `held` is a resized provision's shares before the resize: a suggested count
   * is reported as the provision's new total, like the request's `shares`.
   */
  private def depositProtection(pool: LD2Swaps.Pool, extra: Long, held: Long,
                                budgetX: Option[Long], budgetY: Option[Long]): JsObject = {
    val (_, _, supply) = pool.hubAccounting
    val rt     = LD2Custody.roundTrip(pool, extra)
    val better = LD2Custody.betterDepositShares(pool.reserves.realX, pool.reserves.realY, supply, extra, budgetX, budgetY)
    def warning(side: String, paid: Long, back: Long, bps: Long): Option[String] =
      if (paid > 0L && back == 0L)
        Some(s"Redeemed at once, these shares would return none of the $paid raw $side they pay in: the client refuses them")
      else if (bps >= LD2Custody.MaterialLossBps)
        Some(f"Redeemed at once, these shares would return ${paid - back} raw $side less than they pay in (${bps / 100.0}%.2f%%)")
      else None
    Json.obj(
      "roundTrip"       -> roundTripJson(rt),
      "materialLossBps" -> LD2Custody.MaterialLossBps.toString,
      "warnings"        -> (warning("X", rt.paidX, rt.returnX, rt.lossBpsX).toVector ++
        warning("Y", rt.paidY, rt.returnY, rt.lossBpsY))
    ) ++ better.fold(Json.obj())(n => Json.obj(
      "suggestedShares"    -> Math.addExact(held, n).toString,
      "suggestedRoundTrip" -> roundTripJson(LD2Custody.roundTrip(pool, n))))
  }

  private def roundTripJson(rt: LD2Custody.RoundTrip): JsObject = Json.obj(
    "shares"     -> rt.shares.toString,
    "paidX"      -> rt.paidX.toString,
    "paidY"      -> rt.paidY.toString,
    "returnX"    -> rt.returnX.toString,
    "returnY"    -> rt.returnY.toString,
    "lossX"      -> rt.lossX.toString,
    "lossY"      -> rt.lossY.toString,
    "lossBpsX"   -> rt.lossBpsX.toString,
    "lossBpsY"   -> rt.lossBpsY.toString,
    "zeroReturn" -> rt.zeroReturn,
    "material"   -> rt.material
  )

  /** Refuses adding `shares` to `pool` when redeeming them at once would return nothing of a side they pay in. */
  private def refuseZeroReturn(pool: LD2Swaps.Pool, shares: Long): Unit =
    if (LD2Custody.roundTrip(pool, shares).zeroReturn) throw LithosUnprocessable(LD2Custody.ZeroReturnRefusal)

  // ── This wallet's CL positions ──

  /** Below 1,000 raw tokenY units per ERG, small swaps suffer coarse integer rounding. */
  private val CoarsePrecisionRawUnitsPerErg: Long = 1000L
  private val RangeEdgeApproachingBps: Long       = 500L

  private final class ClEntryBaseline(val realX: Long, val realY: Long, val virtualX: BigInt, val virtualY: BigInt, val entryHeight: Int) {
    def entryPrice(scale: BigDecimal): Double = {
      val sx = BigDecimal(realX) + BigDecimal(virtualX)
      val sy = BigDecimal(realY) + BigDecimal(virtualY)
      if (sx <= 0) 0.0 else ((sy / sx) * scale).toDouble
    }
  }

  private val clEntryCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
    .maximumSize(512L)
    .build[String, ClEntryBaseline]()

  /** Recover a CL position's mint-time reserves from its immutable `LD2_PositionMint` box (`boxId == positionId`). */
  private def clEntryBaseline(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, pool: LD2Swaps.Pool): Option[ClEntryBaseline] = {
    val key = pool.id.toString
    Option(clEntryCache.getIfPresent(key)).orElse {
      val loaded = Try(Option(nodeApi.indexedBoxById(key)).flatMap(_.toOption).flatten).toOption.flatten.flatMap { indexed =>
        if (!indexed.box.ergoTree.equalsIgnoreCase(scripts.positionMint.ergoTreeHex)) None
        else Try {
          val terms = LD2Genesis.clTerms(scripts, indexed.box.toInputUTXO(ctx))
          val r = terms.seed.reserves
          new ClEntryBaseline(r.realX, r.realY, r.virtualX, r.virtualY, indexed.inclusionHeight)
        }.toOption
      }
      loaded.foreach(clEntryCache.put(key, _))
      loaded
    }
  }

  private def positionJson(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, pool: LD2Swaps.Pool, height: Int): JsObject = {
    val r  = pool.reserves
    val sx = BigDecimal(r.realX) + BigDecimal(r.virtualX)
    val sy = BigDecimal(r.realY) + BigDecimal(r.virtualY)
    val k  = sx * sy
    // Raw Y per raw X: at the lower edge Y runs out (sy = virtualY), at the upper X does (sx = virtualX)
    val scale = BigDecimal(10).pow(decimalsOf(pool.tokenX) - decimalsOf(Some(pool.tokenY)))
    def display(raw: BigDecimal): Double = (raw * scale).toDouble
    val minPrice = display(BigDecimal(r.virtualY).pow(2) / k)
    val maxPrice = display(k / BigDecimal(r.virtualX).pow(2))
    val curPrice = display(sy / sx)
    val span = maxPrice - minPrice
    val rangePositionPct =
      if (span <= 0.0) 50.0
      else BigDecimal(math.max(0.0, math.min(100.0, (curPrice - minPrice) / span * 100.0)))
        .setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble
    val distLowerBps =
      if (curPrice <= 0.0 || r.realY <= 0L) 0L
      else math.max(0L, math.round((curPrice - minPrice) / curPrice * 10000.0))
    val distUpperBps =
      if (curPrice <= 0.0 || r.realX <= 0L) 0L
      else math.max(0L, math.round((maxPrice - curPrice) / curPrice * 10000.0))
    val edgeStatus =
      if (r.realY <= 0L) "out-of-range-lower"
      else if (r.realX <= 0L) "out-of-range-upper"
      else if (distLowerBps <= RangeEdgeApproachingBps) "approaching-lower"
      else if (distUpperBps <= RangeEdgeApproachingBps) "approaching-upper"
      else "in-range"

    val entryOpt = clEntryBaseline(ctx, scripts, pool)
    val (vsHoldX, vsHoldBps) = entryOpt match {
      case Some(base) if sy > 0 =>
        val xPerY = sx / sy
        val curValX  = BigDecimal(r.realX) + BigDecimal(pool.balances(0)) +
          (BigDecimal(r.realY) + BigDecimal(pool.balances(1))) * xPerY
        val holdValX = BigDecimal(base.realX) + BigDecimal(base.realY) * xPerY
        val diffX    = (curValX - holdValX).setScale(0, BigDecimal.RoundingMode.HALF_UP).toBigInt
        val bps      = if (holdValX > 0) Some(((curValX - holdValX) * 10000 / holdValX)
          .setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong) else None
        (Some(diffX.toString), bps)
      case _ => (None, None)
    }

    Json.obj(
      "positionId"         -> pool.id.toString,
      "poolBoxId"          -> pool.input.id.toString,
      "tokenX"             -> formatAsset(pool.tokenX),
      "tokenY"             -> pool.tokenY.toString,
      "tokenXMeta"         -> assetMeta(pool.tokenX),
      "tokenYMeta"         -> assetMeta(Some(pool.tokenY)),
      "realX"              -> r.realX.toString,
      "realY"              -> r.realY.toString,
      "virtualX"           -> r.virtualX.toString,
      "virtualY"           -> r.virtualY.toString,
      "pendingX"           -> pool.balances(0).toString,
      "pendingY"           -> pool.balances(1).toString,
      "rentBuffer"         -> pool.balances(2).toString,
      "policy"             -> pool.policy.map(_.toString),
      "creationHeight"     -> pool.input.input.getCreationHeight,
      "refreshEligible"    -> (height.toLong - pool.input.input.getCreationHeight > LD2Custody.RefreshAge),
      "inRange"            -> (r.realX > 0L && r.realY > 0L),
      "minPrice"           -> minPrice,
      "maxPrice"           -> maxPrice,
      "currentPrice"       -> curPrice,
      "rangePositionPct"   -> rangePositionPct,
      "distanceToLowerBps" -> distLowerBps,
      "distanceToUpperBps" -> distUpperBps,
      "rangeEdgeStatus"    -> edgeStatus,
      "entryRealX"         -> entryOpt.map(_.realX.toString),
      "entryRealY"         -> entryOpt.map(_.realY.toString),
      "entryPrice"         -> entryOpt.map(_.entryPrice(scale)),
      "entryHeight"        -> entryOpt.map(_.entryHeight),
      "valueVsHoldX"       -> vsHoldX,
      "valueVsHoldBps"     -> vsHoldBps
    )
  }

  private def mintJson(request: InputUTXO, terms: LD2Genesis.CLTerms): JsObject = Json.obj(
    "requestBoxId"   -> request.id.toString,
    "tokenX"         -> formatAsset(terms.seed.tokenX),
    "tokenY"         -> terms.seed.tokenY.toString,
    "realX"          -> terms.seed.reserves.realX.toString,
    "realY"          -> terms.seed.reserves.realY.toString,
    "virtualX"       -> terms.seed.reserves.virtualX.toString,
    "virtualY"       -> terms.seed.reserves.virtualY.toString,
    "rentBuffer"     -> terms.seed.rentBuffer.toString,
    "policy"         -> terms.seed.policy.map(_.toString),
    "name"           -> terms.name,
    "description"    -> terms.description,
    "creationHeight" -> request.input.getCreationHeight
  )

  /** `GET /dex/v2/positions`: this wallet's CL positions, by the owner unit it holds, and its pending mints. */
  def positions(poolId: Option[String]): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    val held    = LDBoxes.walletTokenIds(nodeApi).map(_.toLowerCase(java.util.Locale.ROOT))
    val owners  = wallet.signableTrees.map(_.toLowerCase(java.util.Locale.ROOT))
    val ownedIds = Vector.newBuilder[String]
    utils.PagedScan(transactions.batching.Batcher.MaxScannedPerTemplate)(
      utils.PagedScan.byTree(nodeApi, scripts.cl.guard.ergoTreeHex, SortDirection.Desc, MempoolOptions.WithMempool)) { indexed =>
      LDDeployments.v2PositionIdentity(indexed.box, scripts).filter(held).foreach(ownedIds += _)
    }
    val positions = ownedIds.result().distinct.flatMap(id => index.v2Position(ctx, ErgoId.create(id), scripts).get)
      .filter(p => poolId.forall(id => parseHexId(id) == p.id || (p.tokenX.map(_.toString).contains(id.toLowerCase) ||
        p.tokenY.toString == id.toLowerCase)))
    val mints = Vector.newBuilder[JsObject]
    utils.PagedScan(transactions.batching.Batcher.MaxScannedPerTemplate)(
      utils.PagedScan.byTree(nodeApi, scripts.positionMint.ergoTreeHex, SortDirection.Desc, MempoolOptions.WithMempool)) { indexed =>
      Try {
        val request = indexed.box.toInputUTXO(ctx)
        val terms = LD2Genesis.clTerms(scripts, request)
        if (owners(terms.owner.ergoTreeHex.toLowerCase(java.util.Locale.ROOT))) mints += mintJson(request, terms)
      }
    }
    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "positions"       -> positions.map(positionJson(ctx, scripts, _, ctx.getHeight)),
      "pendingMints"    -> mints.result()
    )
  }

  /**
   * `GET /dex/v2/positions/lookup/:id`: a full-range provision by its box or owner NFT, a CL position
   * by its ID or box, or a pending mint by its request box. Public chain state only.
   */
  def lookupPosition(rawId: String): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    val id      = parseHexId(rawId)
    val idHex   = id.toString
    def answer(kind: String, provision: JsValue = JsNull, position: JsValue = JsNull, mint: JsValue = JsNull) =
      Json.obj("kind" -> kind, "provision" -> provision, "position" -> position, "pendingMint" -> mint)

    index.v2Position(ctx, id, scripts).get.map(p => answer("cl-position", position = positionJson(ctx, scripts, p, ctx.getHeight)))
      .orElse {
        val box = nodeApi.indexedBoxById(idHex).get.filterNot(_.isSpent).map(_.box)
          .orElse(nodeApi.unconfirmedOutputByBoxId(idHex).get)
        box.flatMap { b =>
          if (b.ergoTree.equalsIgnoreCase(scripts.cl.guard.ergoTreeHex))
            LDDeployments.v2PositionIdentity(b, scripts).flatMap(pid => index.v2Position(ctx, ErgoId.create(pid), scripts).get)
              .map(p => answer("cl-position", position = positionJson(ctx, scripts, p, ctx.getHeight)))
          else if (b.ergoTree.equalsIgnoreCase(scripts.positionMint.ergoTreeHex)) Try {
            val request = b.toInputUTXO(ctx)
            answer("pending-mint", mint = mintJson(request, LD2Genesis.clTerms(scripts, request)))
          }.toOption
          else fullRangePools(ctx, scripts).collectFirst {
            case (pool, ids) if b.assets.exists(_.tokenId.equalsIgnoreCase(ids.provisionToken.toString)) &&
              b.ergoTree.equalsIgnoreCase(scripts.fullRangePool(ids).provisionGuard.ergoTreeHex) =>
              answer("provision", provision = provisionJson(pool,
                LD2Custody.provision(b.toInputUTXO(ctx), scripts.fullRangePool(ids), ids), ctx.getHeight))
          }
        }
      }
      .orElse {
        // An owner NFT names its provision only from inside it, so each pool's provisions are read
        fullRangePools(ctx, scripts).iterator.flatMap { case (pool, ids) =>
          poolProvisions(ctx, scripts, pool, ids)(_.ownerId == id).headOption.map(p =>
            answer("provision", provision = provisionJson(pool, p, ctx.getHeight)))
        }.toSeq.headOption
      }
      .getOrElse(throw LithosNotFound(s"No live V2 provision, CL position or mint request matches $idHex"))
  }

  // ── Rollup fee auctions ──

  /** ERG per raw unit of each asset the listed venues reach, for valuing auctioned tokens. */
  private def listedErgValues(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Map[Option[ErgoId], BigDecimal] =
    index.v2Singleton(ctx, scripts).get.fold(Map[Option[ErgoId], BigDecimal](None -> BigDecimal(1))) { s =>
      LD2ChainPlanner.ergValues(planningVenues(ctx, scripts, Some(s)).map(_.entry))
    }

  private def auctionJson(a: LD2FeeAuctions.Auction, height: Int, values: Map[Option[ErgoId], BigDecimal]): JsObject = {
    val price  = a.priceAt(height)
    val cost   = a.costAt(height)
    val market = values.get(Some(a.token.id)).map(v => (v * a.token.amount).setScale(0, BigDecimal.RoundingMode.FLOOR).toBigInt)
    val halving = a.terms(2)
    val maxHalvings = a.terms(3)
    val elapsed = math.max(0L, height.toLong - a.startHeight)
    Json.obj(
      "boxId"              -> a.input.id.toString,
      "tokenId"            -> a.token.id.toString,
      "tokenAmount"        -> a.token.amount.toString,
      "boxNanoErg"         -> a.input.value.toString,
      "openingNanoErg"     -> a.opening.toString,
      "startHeight"        -> a.startHeight,
      "halvingBlocks"      -> halving,
      "maxHalvings"        -> maxHalvings,
      "currentPriceNanoErg" -> price.map(_.toString),
      "totalCostNanoErg"   -> cost.map(_.toString),
      "marketValueNanoErg" -> market.map(_.toString),
      "discountBps"        -> (for (m <- market if m > 0; c <- cost) yield ((m - c) * 10000 / m).toLong),
      "atFloor"            -> a.atFloor(height),
      "buyableNow"         -> price.isDefined,
      "nextHalvingHeight"  -> (a.startHeight + (elapsed / halving + 1) * halving),
      "floorHeight"        -> (a.startHeight + halving * maxHalvings)
    )
  }

  /** `GET /dex/v2/auctions`: live rollup fee auctions on the schedules settlements pin. */
  def auctions(): JsObject = withUpcomingContext { ctx =>
    val scripts = requireScripts
    val values  = listedErgValues(ctx, scripts)
    val live = transactions.batching.lithosdex.LD2FeeCollection.confirmedAuctions(nodeApi, ctx, scripts)
      .flatMap(LD2FeeAuctions.parse(_, scripts).toOption)
    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "auctions"        -> live.map(auctionJson(_, ctx.getHeight, values))
    )
  }

  /**
   * `POST /dex/v2/auctions/buy/check` (`send = false`) and `POST /dex/v2/auctions/buy` (`send = true`):
   * buy the named auctions in one transaction, paying their price into the rollup's fee box and taking
   * their tokens. With `send`, `maxCostNanoErg` bounds what they may cost at the height it signs at.
   */
  def buyAuctions(body: JsObject, send: Boolean): JsObject = {
    def run(ctx: BlockchainContext): JsObject = {
      val scripts = requireScripts
      val ids = requireField[Vector[String]](body, "boxIds").map(parseHexId(_).toString).distinct
      if (ids.isEmpty || ids.size > LD2ExternalAuctionLimit) throw LithosBadRequest(s"Name 1 to $LD2ExternalAuctionLimit auctions")
      val chosen = ids.map { id =>
        if (nodeApi.unconfirmedInputByBoxId(id).get.nonEmpty) throw LithosStateChanged(s"Auction $id already has an unconfirmed spend")
        nodeApi.indexedBoxById(id).get.filterNot(_.isSpent).map(_.box.toInputUTXO(ctx))
          .flatMap(LD2FeeAuctions.parse(_, scripts).toOption)
          .getOrElse(throw LithosNotFound(s"No live fee auction $id"))
      }
      val height = ctx.getHeight
      val prices = chosen.map(a => a.priceAt(height).getOrElse(
        throw LithosUnprocessable(s"Auction ${a.input.id} opens to buyers at height ${a.startHeight + 1}")))
      val totalPrice = prices.sum
      val totalBox   = chosen.map(a => BigInt(a.input.value)).sum
      val tokens     = LD2FeeAuctions.mergeTokens(chosen.map(_.token))
      val summary = Json.obj(
        "executionHeight"   -> height,
        "boxIds"            -> ids,
        "totalPriceNanoErg" -> totalPrice.toString,
        "totalBoxErg"       -> totalBox.toString,
        "totalCostNanoErg"  -> (totalPrice + totalBox).toString,
        "minerFeeNanoErg"   -> minerFee.toString,
        // Each auction's own ERG covers its part of the payout; the wallet adds the price, the fee and the token box
        "totalPayNanoErg"   -> (totalPrice + minerFee + Parameters.MinFee).toString,
        "tokensReceived"    -> tokens.map(t => Json.obj("tokenId" -> t.id.toString, "amount" -> t.amount.toString)),
        "warnings"          -> chosen.filter(_.atFloor(height)).map(a => s"Auction ${a.input.id} is at its floor")
      )
      if (!send) summary
      else {
        val maxCost = parseRawLong(requireField[String](body, "maxCostNanoErg"), "maxCostNanoErg")
        if (totalPrice + totalBox > maxCost) throw LithosStateChanged("The auctions now cost more than maxCostNanoErg")
        val plan = LD2Custody.Plan((totalPrice + minerFee + Parameters.MinFee).toLong, Seq.empty, funding =>
          LD2FeeAuctions.buy(ctx, scripts, chosen, funding, wallet.p2pk, minerFee))
        summary ++ reserveSignAndBroadcast(plan, "auction-buy", Vector("payoutBoxId"),
          Some(PublicTxRetry.Window(from = ctx.getHeight)))
      }
    }
    if (send) withMutationLock("auction buy")(run) else withUpcomingContext(run)
  }

  private val LD2ExternalAuctionLimit: Int = 16

  // ── Token display facts ──

  private val tokenMetaCache = new java.util.concurrent.ConcurrentHashMap[String, JsObject]()
  private lazy val verifiedTokens = configs.VerifiedRegistry.forNetwork(node.getNetwork)

  /** A token's ticker, name, decimals and whether the shipped list names it. Read once per token. */
  private def tokenMeta(id: ErgoId): JsObject = {
    val key = id.toString
    Option(tokenMetaCache.get(key)).getOrElse {
      val listed = verifiedTokens.token(key)
      val minted = if (listed.isDefined) None else Try(nodeApi.tokenById(key).get).toOption.flatten
      val meta = Json.obj(
        "tokenId"  -> key,
        "ticker"   -> listed.map(_.ticker).orElse(minted.map(_.name).filter(_.nonEmpty)),
        "name"     -> listed.map(_.name).orElse(minted.map(_.name).filter(_.nonEmpty)),
        "decimals" -> listed.map(_.decimals).orElse(minted.map(_.decimals)),
        "verified" -> listed.isDefined)
      if ((listed.isDefined || minted.isDefined) && tokenMetaCache.size < 4096) tokenMetaCache.put(key, meta)
      meta
    }
  }

  private def decimalsOf(asset: Option[ErgoId]): Int =
    asset.fold(9)(id => (tokenMeta(id) \ "decimals").asOpt[Int].getOrElse(0))

  // ── Internal lookups, wallet submission & JSON validation helpers ──────────────────────────────

  /** The data inputs a public swap or fallback proves its block with: emission, singleton and queue window. */
  private def loadPublicGate(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): LD2PublicGate = {
    val emission = index.v2Emission(ctx, scripts).get.getOrElse(
      throw LithosUnavailable("The live Lithos emission box is unavailable")
    )
    val singleton = index.v2Singleton(ctx, scripts).get.getOrElse(
      throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable")
    )
    LD2PublicGate.load(nodeApi, ctx, emission, singleton.input, scripts.protocol.gate.ergoTreeHex).recover { case ex =>
      throw LithosUnavailable(s"The collateral queue window is unavailable: ${ex.getMessage}")
    }.get
  }

  private def fetchAuthenticatedPool(ctx: BlockchainContext,
                                     scripts: LD2Scripts.Compiled,
                                     poolIdHex: String): LD2Swaps.Pool = {
    val targetId = parseHexId(poolIdHex)
    hubIdsOpt
      .filter(_.poolNft == targetId)
      .fold(
        index.v2FullRange(ctx, targetId, scripts).get.getOrElse(fetchAuthenticatedPosition(ctx, scripts, targetId))
      ) { ids =>
        index.v2Hub(ctx, scripts, ids).get.getOrElse(throw LithosNotFound(s"No authenticated V2 hub $targetId"))
      }
  }

  /**
   * The venues an order names when its caller names none: every authenticated full-range pool on
   * its pair, which stay for good, and on ERG/LIT the V1 hub while the settlement lists it. CL
   * positions are named only on request, since their owners can withdraw them, and an order naming
   * a venue the block did not list cannot fill.
   */
  private def defaultVenues(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            tokenIn: Option[ErgoId],
                            tokenOut: Option[ErgoId],
                            liveV1Hub: => Option[LD2SettlementBuilder.V1HubVenue]): Vector[ErgoId] = {
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val onPair = deduplicateByPoolId(canonicalHub ++ fullRange).filter { pool =>
      (pool.tokenX == tokenIn && Some(pool.tokenY) == tokenOut) ||
      (Some(pool.tokenY) == tokenIn && pool.tokenX == tokenOut)
    }
    val lit = scripts.protocol.litId
    val ergLitPair = (tokenIn.isEmpty && tokenOut.contains(lit)) || (tokenIn.contains(lit) && tokenOut.isEmpty)
    val named = onPair.map(_.id) ++ (if (ergLitPair) liveV1Hub.map(_.input.tokens.head.id).toVector else Vector.empty)
    if (named.isEmpty) throw LithosBadRequest("No full-range pool on this pair. Name the order's venues")
    named
  }

  /**
   * The venues a settlement would list now: live V2 pools, the V1 hub, configured ErgoDEX pools and
   * Mew pools, through the same choice and cap as the batcher's, so an order never names a venue
   * that blocks leave out. Without a singleton only the V2 pools are known.
   */
  private def planningVenues(ctx: BlockchainContext,
                             scripts: LD2Scripts.Compiled,
                             singletonOpt: Option[LD2SettlementBuilder.Singleton]): Vector[LD2SettlementBuilder.Venue] = {
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val (positions, _) = index.v2Positions(ctx, scripts).get
    val fullRanges = deduplicateByPoolId(canonicalHub ++ fullRange).map(LD2SettlementBuilder.V2Venue(_))
    val prices     = LD2ArbSource.ergPricesOf(fullRanges.map(_.pool))
    val (hubs, otherRanges) = fullRanges.partition(v => hubIdsOpt.exists(_.poolNft == v.pool.id))
    val v1Venue    = v1Hub(ctx, scripts, singletonOpt)
    val hubListed  = listV1Hub && singletonOpt.exists(LD2Settlement.KindV1Hub < _.venueTypes.size)
    val legList = singletonOpt.toVector.flatMap { singleton =>
      configuredPools.load(
        if (hubListed) Some(LD2SettlementBuilder.canonicalPair(None, Some(scripts.protocol.litId))) else None
      ) { (nft, kind) =>
        Try {
          val matches = nodeApi.unspentBoxesByTokenId(nft.toString, Paging(0, 2),
            SortDirection.Desc, MempoolOptions.ConfirmedOnly).get
          require(matches.size == 1, s"Expected one confirmed box for legacy venue $nft")
          val in = matches.head.box.toInputUTXO(ctx)
          require(kind >= 2 && kind < singleton.venueTypes.size &&
            in.contract.hashedPropBytes.sameElements(singleton.venueTypes(kind)),
            s"Legacy venue $nft script does not match singleton R6($kind)")
          LD2SettlementBuilder.LegacyVenue.parse(in, kind).get
        }
      }
    }
    val mewList = singletonOpt.toVector.flatMap { singleton =>
      transactions.batching.lithosdex.LD2MewPools.discover(nodeApi, ctx, singleton, verifiedTokens)
        .recover { case ex =>
          logger.warn(s"Mew pool lookup failed: ${ex.getMessage}")
          Vector.empty
        }.get.map(_._1)
    }
    LD2VenueRoster.select(
      params = singletonOpt.fold(LD2Settlement.Params())(_.params),
      hub = hubs.headOption,
      v1Hub = v1Venue,
      fullRanges = LD2VenueRoster.rankFullRanges(otherRanges, prices)(_.pool),
      mewPools = mewList,
      configured = legList,
      positions = LD2VenueRoster.rankPositions(positions, prices)(identity).map(LD2SettlementBuilder.V2Venue(_))
    )
  }

  /** Include authenticated CL depth in the ERG/LIT fee midpoint, as settlement does. */
  private def ergLitEntries(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            liveV1Hub: => Option[LD2SettlementBuilder.V1HubVenue]): Seq[LD2Settlement.Entry] = {
    val lit            = scripts.protocol.litId
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val (positions, _) = index.v2Positions(ctx, scripts).get
    val v2 = deduplicateByPoolId(canonicalHub ++ fullRange ++ positions)
      .filter(p => p.tokenX.isEmpty && p.tokenY == lit).map(_.toEntry)
    v2 ++ liveV1Hub.map(_.entry).toSeq
  }

  /** The V1 ERG/LIT hub, when configured to be listed and the live singleton's venue types name its script. */
  private def v1Hub(ctx: BlockchainContext,
                    scripts: LD2Scripts.Compiled,
                    singletonOpt: Option[LD2SettlementBuilder.Singleton]): Option[LD2SettlementBuilder.V1HubVenue] =
    if (!listV1Hub) None
    else singletonOpt.flatMap(_.venueTypes.lift(LD2Settlement.KindV1Hub)).flatMap { expectedHash =>
      try {
        val box = LDBoxes.poolBox(ctx, nodeApi)
        if (!expectedHash.sameElements(box.contract.hashedPropBytes)) {
          logger.warn("V1 ERG/LIT hub script hash does not match singleton R6(4); omitting V1 hub")
          None
        } else {
          LD2SettlementBuilder.V1HubVenue.parse(box, scripts.protocol.litId) match {
            case Success(venue) => Some(venue)
            case Failure(ex) =>
              logger.warn(s"V1 ERG/LIT hub failed to parse: ${ex.getMessage}")
              None
          }
        }
      } catch {
        case ex: LDBoxes.NoSuchBoxException =>
          logger.debug(s"V1 ERG/LIT hub absent: ${ex.getMessage}")
          None
        case ex: LDBoxes.IndexUnavailableException =>
          logger.warn(s"V1 ERG/LIT hub lookup unavailable: ${ex.getMessage}")
          throw LithosUnavailable(ex.getMessage)
        case ex: NodeError =>
          logger.warn(s"V1 ERG/LIT hub lookup failed: ${ex.getMessage}")
          throw ex
      }
    }

  private def fetchAuthenticatedPosition(ctx: BlockchainContext,
                                         scripts: LD2Scripts.Compiled,
                                         positionId: ErgoId): LD2Swaps.Pool =
    index.v2Position(ctx, positionId, scripts).get.getOrElse(
      throw LithosNotFound(s"No authenticated V2 position $positionId")
    )

  private def fetchAuthenticatedProvision(ctx: BlockchainContext,
                                          scripts: LD2Scripts.Compiled,
                                          ids: LD2Scripts.FullRangeIds,
                                          rawBoxId: String): LD2Custody.Provision = {
    val poolScripts = scripts.fullRangePool(ids)
    val boxId = parseHexId(rawBoxId).toString
    val rawProvision = LDBoxes.provisionById(
      ctx, nodeApi, boxId, poolScripts.provisionGuard.ergoTreeHex, ids.provisionToken.toString
    )
    LD2Custody.provision(rawProvision.box, poolScripts, ids)
  }

  private def verifyExpectedBoxId(inputBox: InputUTXO, body: JsObject, fieldName: String): Unit =
    if (parseHexId(requireField[String](body, fieldName)) != inputBox.id) {
      throw LithosStateChanged(
        "The V2 pool changed. Refresh its state and retry",
        poolBoxId = Some(inputBox.id.toString)
      )
    }

  private def reserveSignAndBroadcast(plan: LD2Custody.Plan,
                                      operationName: String,
                                      outputNames: Vector[String] = Vector.empty,
                                      retry: Option[PublicTxRetry.Window] = None): JsObject = {
    var allocations = Vector.empty[FundingAllocation]
    val signedTx = try {
      plan.owner.foreach(ownerNftId => allocations :+= funding.reserve(0L, Seq(Token(ownerNftId, 1L))))
      if (plan.erg > 0L || plan.tokens.nonEmpty) {
        allocations :+= funding.reserve(plan.erg, plan.tokens)
      }
      wallet.sign(plan.build(allocations.flatMap(_.inputs)))
    } catch {
      case NonFatal(ex) =>
        allocations.foreach(_.release())
        throw ex
    }

    val broadcastOutcome = new EngineBroadcast(engine, nodeApi).send(
      signedTx, allocations, s"dex-v2:$operationName", () => true, retry = retry
    )
    val namedOutputFields = outputNames.zipWithIndex.map { case (fieldName, outIdx) =>
      fieldName -> JsString(signedTx.getOutputsToSpend.get(outIdx).getId.toString)
    }

    Json.obj(
      "txId"    -> broadcastOutcome.txId,
      "outcome" -> broadcastOutcome.outcome,
      "reason"  -> broadcastOutcome.reason
    ) ++ JsObject(namedOutputFields)
  }

  private def withUpcomingContext[A](run: BlockchainContext => A): A = {
    requireClientEnabled()
    try node.getClient.execute(parentCtx => run(LD2CandidateContext.admission(parentCtx)))
    catch { case ex: NodeError => throw LithosUnavailable(ex.getMessage) }
  }

  private def withMutationLock[A](operationName: String, waitMs: Long = 15000L)(run: BlockchainContext => A): A =
    DexAPIExecution.mutating(s"this V2 $operationName", waitMs)(withUpcomingContext(run))

  private def deduplicateByPoolId(pools: Vector[LD2Swaps.Pool]): Vector[LD2Swaps.Pool] =
    pools.groupBy(_.id.toString).toVector.sortBy(_._1).map(_._2.head)

  private def assetMeta(asset: Option[ErgoId]): JsObject = asset.fold(Json.obj(
    "tokenId" -> "ERG", "ticker" -> "ERG", "name" -> "Ergo", "decimals" -> 9, "verified" -> true))(tokenMeta)

  private def serializePoolView(pool: LD2Swaps.Pool): JsObject = {
    val sx = BigInt(pool.reserves.realX) + pool.reserves.virtualX
    val sy = BigInt(pool.reserves.realY) + pool.reserves.virtualY
    val rawUnitsPerErgOpt =
      if (pool.tokenX.isEmpty && sx > 0) Some(sy * Parameters.OneErg / sx)
      else None
    Json.obj(
      "poolId"          -> pool.id.toString,
      "poolBoxId"       -> pool.input.id.toString,
      "kind"            -> (if (pool.isCL) "CL" else "full-range"),
      "isHub"           -> hubIdsOpt.exists(_.poolNft == pool.id),
      "liveSupply"      -> (if (pool.isCL) JsNull else JsString(pool.hubAccounting._3.toString)),
      "tokenXMeta"      -> assetMeta(pool.tokenX),
      "tokenYMeta"      -> assetMeta(Some(pool.tokenY)),
      "rawUnitsPerX"    -> rawUnitsPerErgOpt.map(_.toString),
      "coarsePrecision" -> rawUnitsPerErgOpt.exists(_ < CoarsePrecisionRawUnitsPerErg),
      "realX"           -> pool.reserves.realX.toString,
      "realY"           -> pool.reserves.realY.toString,
      "virtualX"        -> pool.reserves.virtualX.toString,
      "virtualY"        -> pool.reserves.virtualY.toString,
      "pendingX"        -> pool.balances(0).toString,
      "pendingY"        -> pool.balances(1).toString,
      "rentBuffer"      -> pool.balances(2).toString,
      "tokenX"          -> formatAsset(pool.tokenX),
      "tokenY"          -> pool.tokenY.toString,
      "policy"          -> pool.policy.map(_.toString),
      "creationHeight"  -> pool.input.input.getCreationHeight
    )
  }

  private def parseAssetOpt(raw: String): Option[ErgoId] =
    if (raw.equalsIgnoreCase("ERG")) None else Some(parseHexId(raw))

  private def formatAsset(asset: Option[ErgoId]): String =
    asset.fold("ERG")(_.toString)

  private def parseHexId(rawHex: String): ErgoId = {
    require(rawHex.matches("[0-9a-fA-F]{64}"), "Expected a 32-byte hexadecimal ID")
    ErgoId.create(rawHex)
  }

  private def requireField[A: Reads](body: JsObject, key: String): A =
    (body \ key).asOpt[A].getOrElse(throw LithosBadRequest(s"Missing or invalid $key"))

  private def optionalField[A: Reads](body: JsObject, key: String): Option[A] =
    body.value.get(key).map(_ => requireField[A](body, key))

  private def parseRawLong(rawValue: String, key: String): Long =
    Try(rawValue.toLong).getOrElse(throw LithosBadRequest(s"$key must fit a signed 64-bit raw amount"))

  private def requireNonNegativeLong(body: JsObject, key: String): Long = {
    val parsed = parseRawLong(requireField[String](body, key), key)
    require(parsed >= 0L, s"$key must be nonnegative")
    parsed
  }

  private def requirePositiveLong(body: JsObject, key: String): Long = {
    val parsed = requireNonNegativeLong(body, key)
    require(parsed > 0L, s"$key must be positive")
    parsed
  }

  private def requireBigInt(body: JsObject, key: String): BigInt = {
    val rawDigits = requireField[String](body, key)
    require(rawDigits.nonEmpty && rawDigits.length <= 40 && rawDigits.forall(c => c >= '0' && c <= '9'), s"Invalid $key")
    BigInt(rawDigits)
  }

  private def requirePolicy(body: JsObject, key: String, size: Int): Vector[Long] = {
    val fields = requireField[JsArray](body, key)
    require(fields.value.size == size, s"$key must contain $size fields")
    fields.value.iterator.map {
      case JsString(rawValue) => parseRawLong(rawValue, key)
      case _                  => throw LithosBadRequest(s"$key requires raw amounts as strings")
    }.toVector
  }
}
