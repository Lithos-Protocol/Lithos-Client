package transactions.engine.execution

import akka.actor.{ActorRef, ActorSystem}
import api.LDPoolIndex
import api.LithosApiErrors._
import configs.NodeContext
import lithosdex.v2._
import lithosdex.{LDGenesisBuilder, LDHelpers}
import node.MutationConversions._
import node.NodeError
import node.model.{MempoolOptions, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json._
import transactions.batching.lithosdex.{LD2ArbSource, LDBoxes, LDDeployments}
import transactions.engine.EngineBroadcast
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
  // A stream's chunks: each is one input and two outputs of some batch, so more only adds rent.
  private val MaxStreamChunks: Int                = 720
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
  private lazy val legacyVenues: Vector[(ErgoId, Byte)] = LD2ArbSource.configuredLegacyVenues(config)

  private def nodeApi = node.getNodeApi

  private def requireScripts: LD2Scripts.Compiled =
    scriptsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 settlement deployment is configured"))

  private def requireHubIds: LD2Scripts.FullRangeIds =
    hubIdsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 hub is configured"))

  private def requireClientEnabled(): Unit =
    if (!config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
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

  /** `GET /dex/v2/hub/provisions/:boxId`: read a V2 hub provision's shares, principal, and accrued fees. */
  def provision(boxId: String): JsObject = withUpcomingContext { ctx =>
    val scripts                  = requireScripts
    val ids                      = requireHubIds
    val prov                     = fetchAuthenticatedProvision(ctx, scripts, ids, boxId)
    val liveHub                  = fetchAuthenticatedPool(ctx, scripts, ids.poolNft.toString)
    val (accX, accY, supply)     = liveHub.hubAccounting
    val (accruedX, accruedY)     = prov.feesThrough(accX, accY)

    Json.obj(
      "provisionBoxId"    -> prov.box.id.toString,
      "ownerId"           -> prov.ownerId.toString,
      "shares"            -> prov.shares.toString,
      "amountX"           -> (BigInt(liveHub.reserves.realX) * prov.shares / supply).toString,
      "amountY"           -> (BigInt(liveHub.reserves.realY) * prov.shares / supply).toString,
      "accruedX"          -> accruedX.toString,
      "accruedY"          -> accruedY.toString,
      "checkpointCurrent" -> (prov.x == accX && prov.y == accY)
    )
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
      val quoteJson = Json.obj(
        "amountIn"            -> amountIn.toString,
        "amountOut"           -> totalOutput.toString,
        "tokenIn"             -> formatAsset(tokenInOpt),
        "tokenOut"            -> formatAsset(tokenOutOpt),
        "publicExecFeeErg"    -> publicExecFeeErg.toString,
        "defaultExpiryHeight" -> defaultExpiryHeight,
        "legs"                -> selectedLegs.map { leg =>
          Json.obj(
            "poolId"    -> leg.pool.id.toString,
            "poolBoxId" -> leg.pool.input.id.toString,
            "amountIn"  -> leg.in.toString,
            "amountOut" -> leg.out.toString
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
          quoteJson ++ Json.obj(
            "mode"           -> "order",
            "fallbackHeight" -> terms.fallbackHeight,
            "expiryHeight"   -> terms.expiryHeight
          ) ++ reserveSignAndBroadcast(orderPlan, "public-swap-order", Vector("orderBoxId"))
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

          quoteJson ++ Json.obj("mode" -> "direct") ++ reserveSignAndBroadcast(swapPlan, "swap")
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
    if (isProtected && !terms.feeTierMet(params, ergLit, defaultLit)) {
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

    reserveSignAndBroadcast(plan, "place-order", Vector("orderBoxId")) ++ Json.obj(
      "lithosExecFeeErg" -> lithosExecFeeErg.toString,
      "lithosExecFeeLit" -> lithosExecFeeLit.toString,
      "venues"           -> venues.map(_.toString)
    )
  }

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
      lazy val liveV1Hub    = v1Hub(ctx, scripts, singletonOpt)
      lazy val params = singletonOpt.map(_.params).getOrElse(
        throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
      lazy val ergLit = ergLitEntries(ctx, scripts, liveV1Hub)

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
      val venues = optionalField[Vector[String]](body, "venues").map(_.map(parseHexId))
        .getOrElse(defaultVenues(ctx, scripts, tokenInOpt, tokenOutOpt, liveV1Hub))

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
      val summary = Json.obj(
        "executionHeight"  -> ctx.getHeight,
        "chunks"           -> chunks,
        "chunkIn"          -> chunkIn.toString,
        "chunkMinOut"      -> chunkMinOut.toString,
        "amountIn"         -> Math.multiplyExact(chunkIn, chunks.toLong).toString,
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
        reserveSignAndBroadcast(plan, "place-stream", Vector("streamBoxId")) ++ summary
      }
    }
    if (send) withMutationLock("stream")(run) else withUpcomingContext(run)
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

      val splitPlan = LD2ChainPlanner.plan(
        params = params,
        entries = entries,
        liveVenues = liveVenues,
        tokenIn = tokenInOpt,
        tokenOut = tokenOutOpt,
        amountIn = amountIn,
        minOutput = minOutput,
        splitDirect = splitDirect,
        explicitPath = explicitPathOpt,
        explicitStepMins = explicitStepMinsOpt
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
            "routeSaving"       -> cp.routeSaving.toString,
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
        "maxDropBps"       -> maxDropBps,
        "expiryHeight"     -> expiryHeight,
        "lithosExecFeeErg" -> lithosExecFeeErg.toString,
        "lithosExecFeeLit" -> lithosExecFeeLit.toString,
        "direct"           -> directJson,
        "chain"            -> chainJson
      )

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
          reserveSignAndBroadcast(plan, "place-chain", Vector("chainBoxId")) ++ summary
        } else {
          // Equal-marginal-price split: sign the chain box and direct order box in separate transactions,
          // chaining Tx 2 off Tx 1's wallet change so a single wallet UTXO can fund both atomically.
          val dt = directTermsOpt.get
          val directBox = LD2Orders.fund(scripts, wallet.contract, cancelProp, dt)
          val totalErg = Math.addExact(
            Math.addExact(chainBox.value, directBox.value),
            Math.addExact(Math.multiplyExact(2L, minerFee), UTXO.MIN_CHANGE)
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
          summary ++ Json.obj(
            "txId"        -> r1.txId,
            "outcome"     -> overallOutcome,
            "reason"      -> overallReason,
            "chainBoxId"  -> chainBoxId,
            "directOrder" -> directResult
          )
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
        val stream = LD2Streams.parse(input, scripts).get
        val plan = LD2Custody.Plan(minerFee, Seq.empty, inputs => LD2Streams.expire(ctx, stream, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "stream-expire", Vector("payoutBoxId"))
      case "fallback" => throw LithosBadRequest("A stream has no public fallback")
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
        val res = reserveSignAndBroadcast(plan, "order-fallback", outNames)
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

  /** Execute a full-range hub custody operation, including pool, vault and provision renewal. */
  def hubOperation(operation: String, body: JsObject): JsObject = withMutationLock(operation) { ctx =>
    val scripts = requireScripts
    val ids     = requireHubIds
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

    val custodyPlan = operation match {
      case "deposit" =>
        LD2Custody.deposit(ctx, loadExpectedHub(), requirePositiveLong(body, "shares"), change)
      case "resize" =>
        LD2Custody.resize(ctx, loadExpectedHub(), loadAuthenticatedVault(),
          loadTargetProvision(), requirePositiveLong(body, "shares"), change)
      case "claim" =>
        LD2Custody.claim(ctx, poolScripts, ids, loadAuthenticatedVault(), loadTargetProvision(), change)
      case "redeem" =>
        LD2Custody.redeem(ctx, loadExpectedHub(), loadTargetProvision(), change)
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
      case "redeem"            => Vector("poolBoxId", "payoutBoxId", "ownerBoxId")
      case "flush"             => Vector("poolBoxId", "vaultBoxId")
      case "refresh"           => Vector("poolBoxId")
      case "refresh-vault"     => Vector("vaultBoxId")
      case "refresh-provision" => Vector("provisionBoxId")
      case _                   => Vector.empty
    }

    reserveSignAndBroadcast(custodyPlan, s"hub-$operation", namedOutputs)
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
    val policy = requirePolicy(body, "policy", 5)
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
    withMutationLock("maintenance", waitMs = if (refresh) 15000L else 0L) { ctx =>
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
  def maintainProvisions(): Option[JsObject] = withMutationLock("provision maintenance") { ctx =>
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
      val warnings = existingSamePair ++ (
        if (tokenX.isEmpty && BigInt(amountX) * LDHelpers.MIN_SUPPLY / LDHelpers.GENESIS_SUPPLY <= LDHelpers.MIN_RENT)
          Seq(s"initial ERG reserve leaves locked supply near ${LDHelpers.MIN_RENT} nanoERG minimum rent")
        else Seq.empty
      )

      val quoteJson = Json.obj(
        "tokenX"               -> formatAsset(tokenX),
        "tokenY"               -> tokenY.toString,
        "amountX"              -> amountX.toString,
        "amountY"              -> amountY.toString,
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
  def advanceCreations(): Option[JsObject] = withMutationLock("advance creations") { ctx =>
    val scripts = requireScripts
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

  /** Live V2 pools, V1 hub, and configured legacy ErgoDEX venues used by the chain route planner. */
  private def planningVenues(ctx: BlockchainContext,
                             scripts: LD2Scripts.Compiled,
                             singletonOpt: Option[LD2SettlementBuilder.Singleton]): Vector[LD2SettlementBuilder.Venue] = {
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val (positions, _) = index.v2Positions(ctx, scripts).get
    val v2List = deduplicateByPoolId(canonicalHub ++ fullRange ++ positions).map(LD2SettlementBuilder.V2Venue(_))
    val v1List = v1Hub(ctx, scripts, singletonOpt).toVector
    val legList = singletonOpt.toVector.flatMap { singleton =>
      legacyVenues.flatMap { case (nft, kind) =>
        Try {
          val matches = nodeApi.unspentBoxesByTokenId(nft.toString, Paging(0, 2),
            SortDirection.Desc, MempoolOptions.ConfirmedOnly).get
          require(matches.size == 1, s"Expected one confirmed box for legacy venue $nft")
          val in = matches.head.box.toInputUTXO(ctx)
          require(kind >= 2 && kind < singleton.venueTypes.size &&
            in.contract.hashedPropBytes.sameElements(singleton.venueTypes(kind)),
            s"Legacy venue $nft script does not match singleton R6($kind)")
          LD2SettlementBuilder.LegacyVenue.parse(in, kind).get
        }.toOption
      }
    }
    (v2List ++ v1List ++ legList)
      .foldLeft(Vector.empty[LD2SettlementBuilder.Venue])((acc, v) => if (acc.exists(_.idHex == v.idHex)) acc else acc :+ v)
  }

  /** The ERG/LIT venues a settlement lists whose midpoint prices a LIT fee: full-range V2 pools and the V1 hub. */
  private def ergLitEntries(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            liveV1Hub: => Option[LD2SettlementBuilder.V1HubVenue]): Seq[LD2Settlement.Entry] = {
    val lit            = scripts.protocol.litId
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val v2 = deduplicateByPoolId(canonicalHub ++ fullRange).filter(p => p.tokenX.isEmpty && p.tokenY == lit).map(_.toEntry)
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
                                      outputNames: Vector[String] = Vector.empty): JsObject = {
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
      signedTx, allocations, s"dex-v2:$operationName", () => true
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
    try node.getClient.execute(parentCtx => run(LD2CandidateContext.upcoming(parentCtx, wallet.p2pk.getPublicKeyGE)))
    catch { case ex: NodeError => throw LithosUnavailable(ex.getMessage) }
  }

  private def withMutationLock[A](operationName: String, waitMs: Long = 15000L)(run: BlockchainContext => A): A =
    DexAPIExecution.mutating(s"this V2 $operationName", waitMs)(withUpcomingContext(run))

  private def deduplicateByPoolId(pools: Vector[LD2Swaps.Pool]): Vector[LD2Swaps.Pool] =
    pools.groupBy(_.id.toString).toVector.sortBy(_._1).map(_._2.head)

  private def serializePoolView(pool: LD2Swaps.Pool): JsObject =
    Json.obj(
      "poolId"         -> pool.id.toString,
      "poolBoxId"      -> pool.input.id.toString,
      "kind"           -> (if (pool.isCL) "CL" else "full-range"),
      "realX"          -> pool.reserves.realX.toString,
      "realY"          -> pool.reserves.realY.toString,
      "virtualX"       -> pool.reserves.virtualX.toString,
      "virtualY"       -> pool.reserves.virtualY.toString,
      "pendingX"       -> pool.balances(0).toString,
      "pendingY"       -> pool.balances(1).toString,
      "rentBuffer"     -> pool.balances(2).toString,
      "tokenX"         -> formatAsset(pool.tokenX),
      "tokenY"         -> pool.tokenY.toString,
      "policy"         -> pool.policy.map(_.toString),
      "creationHeight" -> pool.input.input.getCreationHeight
    )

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
