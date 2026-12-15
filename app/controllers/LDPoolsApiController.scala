package controllers

import akka.actor.ActorSystem
import api.LithosApiErrors._
import api.models._
import api.openapitools.OpenApiExceptions
import api.{ApiHelper, LDPoolIndex, LDPoolsApi}
import configs.NodeContext
import lithosdex.LDHelpers
import stats.{DexStatsData, DexStatsSnapshot, DexStatsView, NodeV2StatsSource, StatsCache, V2PoolHistory, V2PoolStats}
import stats.V2PoolStats._
import configs.Contexts
import mutations.NotEnoughInputsException
import org.bouncycastle.util.encoders.Hex
import play.api.Configuration
import play.api.libs.json._
import play.api.mvc._
import scorex.crypto.hash.Blake2b256
import transactions.batching.lithosdex.LDBoxes
import transactions.engine.execution.LD2Execution
import transactions.engine.wallet.FundingExpiredException

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.util.{Failure, Success, Try}

/**
 * The `/dex/pools` endpoints. Every action reads the node or the wallet, so each runs on the dex pool
 * rather than Play's request threads. Placements need the api key; reads and quotes do not.
 */
@Singleton
class LDPoolsApiController @Inject()(cc: ControllerComponents, api: LDPoolsApi, config: Configuration,
                                     system: ActorSystem, statsCache: StatsCache, index: LDPoolIndex,
                                     nodeContext: NodeContext, v2: LD2Execution) extends AbstractController(cc) {

  private val dexContext = new Contexts(system).dexContext

  private def offPool(result: => Result): Future[Result] = Future(result)(dexContext)

  // ── LithosDex V2 endpoints (controlled by lithosdex-v2.client.enabled) ──

  /** GET /dex/v2/pools */
  def listV2Pools(): Action[AnyContent] = Action.async { _ =>
    offPool(respond {
      val listed = v2.pools()
      listed ++ Json.obj("pools" -> (listed \ "pools").as[Vector[JsObject]].map(withV2Stats))
    })
  }

  /** GET /dex/v2/pools/:poolId */
  def getV2Pool(poolId: String): Action[AnyContent] = Action.async { _ =>
    offPool(respond(withV2Stats(v2.pool(poolId))))
  }

  /** A pool's 24-hour volume, fees, realized volatility, and CL in-range share from the stats collector. */
  private def withV2Stats(pool: JsObject): JsObject =
    Option(statsCache.v2PoolStats((pool \ "poolId").as[String])).getOrElse(Left("unavailable")) match {
      case Right((s, status)) => pool ++ Json.obj(
        "volume24hX"       -> s.volume24hX.toString,
        "fees24hX"         -> s.fees24hX.toString,
        "swaps24h"         -> s.swaps24h,
        "volatility24h"    -> s.prices.get("1D").flatMap(_.realizedVolatility),
        "volatility24hBps" -> s.prices.get("1D").flatMap(_.volatilityBps),
        "volatility7d"     -> s.prices.get("1W").flatMap(_.realizedVolatility),
        "volatility7dBps"  -> s.prices.get("1W").flatMap(_.volatilityBps),
        "timeInRangePct"   -> s.timeInRangePct,
        "stats"            -> Json.obj("status" -> status, "sourceHeight" -> s.height, "partial" -> s.partial24h))
      case Left(status) => pool ++ Json.obj(
        "volume24hX" -> JsNull, "fees24hX" -> JsNull, "swaps24h" -> JsNull,
        "volatility24h" -> JsNull, "volatility24hBps" -> JsNull,
        "volatility7d" -> JsNull, "volatility7dBps" -> JsNull, "timeInRangePct" -> JsNull,
        "stats" -> Json.obj("status" -> status))
    }

  /** GET /dex/v2/pools/:poolId/price/history */
  def getV2PoolPriceHistory(poolId: String, range: Option[String]): Action[AnyContent] = Action { _ =>
    v2Graph(poolId) { s =>
      val name = V2PoolHistory.rangeName(range).getOrElse(throw LithosBadRequest(
        s"range must be one of ${V2PoolHistory.Ranges.keys.toVector.sorted.mkString(", ")}"))
      Json.toJson(s.prices(name)).as[JsObject]
    }
  }

  /** GET /dex/v2/pools/:poolId/activity/recent */
  def getV2PoolRecentActivity(poolId: String, limit: Option[Int]): Action[AnyContent] = Action { _ =>
    v2Graph(poolId) { s =>
      val count = limit.getOrElse(25)
      if (count <= 0) throw LithosBadRequest("'limit' must be positive")
      Json.obj("poolId" -> s.poolId, "executionHeight" -> s.height,
        "activity" -> s.activity.take(math.min(count, NodeV2StatsSource.ActivityLimit)))
    }
  }

  /**
   * V2 charts and activity come from the stats collector, which reads the hub and the deepest V2 pools
   * in the background, in memory only. A pool it does not read has none: 404.
   */
  private def v2Graph(poolId: String)(select: V2PoolStats => JsObject): Result = {
    val result =
      if (!poolId.matches("[0-9a-fA-F]{64}")) BadRequest(ApiHelper.makeError(400, "Bad request", "poolId must be 64 hex characters"))
      else statsCache.v2PoolStats(poolId) match {
        case Right((s, status)) => respond(select(s) ++ Json.obj(
          "stats" -> Json.obj("status" -> status, "sourceHeight" -> s.height, "complete" -> s.complete)))
        case Left("not-collected") => NotFound(ApiHelper.makeError(404, "Not kept",
          s"statistics are collected for the hub and the ${NodeV2StatsSource.MaxPools} deepest V2 pools, and $poolId is not one"))
        case Left("disabled") => NotFound(ApiHelper.makeError(404, "Not kept", "DEX statistics are disabled on this client"))
        case Left(status) => ServiceUnavailable(ApiHelper.makeError(503, "DEX statistics unavailable",
          s"V2 pool statistics are $status")).withHeaders("Retry-After" -> "5")
      }
    result.withHeaders("Cache-Control" -> "no-store")
  }

  /** POST /dex/v2/pools/create/check */
  def quoteV2PoolCreate(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.createPool(body[JsObject](request), send = false)))
  }

  /** POST /dex/v2/pools/create */
  def executeV2PoolCreate(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.createPool(body[JsObject](request), send = true)))
    }
  }

  /** GET /dex/v2/hub/provisions/:boxId */
  def getV2Provision(boxId: String): Action[AnyContent] = Action.async { _ =>
    offPool(respond(v2.provision(boxId)))
  }

  /** POST /dex/v2/swap/check */
  def quoteV2Swap(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.swap(body[JsObject](request), send = false)))
  }

  /** POST /dex/v2/swap */
  def executeV2Swap(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.swap(body[JsObject](request), send = true)))
    }
  }

  /** Fund a V2 customer order using the local wallet. */
  def placeV2Order(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.placeOrder(body[JsObject](request))))
    }
  }

  /** POST /dex/v2/streams/check: open, since it signs nothing and reads only public chain state */
  def quoteV2Stream(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.placeStream(body[JsObject](request), send = false)))
  }

  /** GET /dex/v2/status */
  def getV2Status(): Action[AnyContent] = Action.async { _ =>
    offPool(respond(v2.status() ++ lithosBlockRate()))
  }

  /**
   * How often a Lithos block comes, over the mining collector's recent window: the share of blocks,
   * mean gap between them, and fallback-height guidance scaled to current wait times.
   */
  private def lithosBlockRate(): JsObject = {
    val reading = for {
      snap   <- Option(statsCache.snapshot())
      mining <- Option(snap.mining)
      to     <- mining.sourceHeight
      from   <- mining.recentFromHeight
      if to >= from && (mining.status == "ready" || mining.status == "stale")
    } yield (to - from + 1, mining.blocks.count(_.height >= from))
    val avgWaitOpt = reading.collect { case (window, count) if count > 0 =>
      (BigDecimal(window) / count).setScale(1, BigDecimal.RoundingMode.HALF_UP)
    }
    val recFallback = recommendedFallbackBlocks(avgWaitOpt.map(_.toDouble))
    reading.fold(Json.obj(
      "lithosBlockShare"            -> JsNull,
      "avgLithosWaitBlocks"         -> JsNull,
      "lithosBlockWindow"           -> JsNull,
      "recommendedFallbackBlocks"   -> recFallback,
      "smallSwapPublicThresholdErg" -> "5000000000"
    )) {
      case (window, count) => Json.obj(
        "lithosBlockShare"            -> (BigDecimal(count) / window).setScale(4, BigDecimal.RoundingMode.HALF_UP),
        "avgLithosWaitBlocks"         -> avgWaitOpt.fold[JsValue](JsNull)(JsNumber),
        "lithosBlockWindow"           -> window,
        "recommendedFallbackBlocks"   -> recFallback,
        "smallSwapPublicThresholdErg" -> "5000000000"
      )
    }
  }

  /** Scale default public-fallback delay to ~3x the recent mean Lithos block wait, clamped to [10, 120] blocks. */
  private def recommendedFallbackBlocks(avgWait: Option[Double]): Int =
    avgWait.fold(30)(w => math.min(120, math.max(10, math.ceil(w * 3.0).toInt)))

  private def enrichClPosition(pos: JsObject): JsObject = {
    val pct = (pos \ "positionId").asOpt[String]
      .flatMap(id => Option(statsCache.v2PoolStats(id)).flatMap(_.toOption))
      .flatMap(_._1.timeInRangePct)
    pos ++ Json.obj("timeInRangePct" -> pct)
  }

  /** GET /dex/v2/market: ErgoDEX and Mew pools on one pair, deepest first. Open, like the quotes. */
  def getV2Market(tokenA: String, tokenB: String): Action[AnyContent] = Action.async { _ =>
    offPool(respond(v2.market(tokenA, tokenB)))
  }

  /** POST /dex/v2/orders/check */
  def quoteV2Order(): Action[AnyContent] = Action.async { request =>
    offPool(respond {
      val quoted = v2.checkOrder(body[JsObject](request))
      val rate = lithosBlockRate()
      val recBlocks = (rate \ "recommendedFallbackBlocks").as[Int]
      val recHeight: JsValue = (quoted \ "executionHeight").asOpt[Int]
        .fold[JsValue](JsNull)(h => JsNumber(h + recBlocks))
      quoted ++ Json.obj(
        "recommendedFallbackBlocks"       -> recBlocks,
        "recommendedPublicFallbackHeight" -> recHeight,
        "avgLithosWaitBlocks"             -> (rate \ "avgLithosWaitBlocks").getOrElse(JsNull)
      )
    })
  }

  /** GET /dex/v2/orders: this wallet's orders, streams and chained orders */
  def listV2Orders(status: Option[String], limit: Option[Int]): Action[AnyContent] = withApiKey {
    Action.async(_ => offPool(respond(v2.listOrders(status.getOrElse("all"), limit.getOrElse(50)))))
  }

  /** GET /dex/v2/hub/provisions: this wallet's full-range provisions */
  def listV2Provisions(poolId: Option[String]): Action[AnyContent] = withApiKey {
    Action.async(_ => offPool(respond(v2.hubProvisions(poolId))))
  }

  /** POST /dex/v2/hub/:operation/check */
  def quoteV2Hub(operation: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.checkHubOperation(operation, body[JsObject](request))))
  }

  /** GET /dex/v2/positions: this wallet's CL positions and pending mints */
  def listV2Positions(poolId: Option[String]): Action[AnyContent] = withApiKey {
    Action.async(_ => offPool(respond {
      val listed = v2.positions(poolId)
      (listed \ "positions").asOpt[Vector[JsObject]] match {
        case Some(ps) => listed ++ Json.obj("positions" -> ps.map(enrichClPosition))
        case None     => listed
      }
    }))
  }

  /** GET /dex/v2/positions/lookup/:id: open, since every figure it returns is public chain state */
  def lookupV2Position(id: String): Action[AnyContent] = Action.async { _ =>
    offPool(respond {
      val looked = v2.lookupPosition(id)
      (looked \ "position").asOpt[JsObject] match {
        case Some(pos) => looked ++ Json.obj("position" -> enrichClPosition(pos))
        case None      => looked
      }
    })
  }

  /** GET /dex/v2/auctions */
  def listV2Auctions(): Action[AnyContent] = Action.async { _ =>
    offPool(respond(v2.auctions()))
  }

  /** POST /dex/v2/auctions/buy/check */
  def quoteV2AuctionBuy(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.buyAuctions(body[JsObject](request), send = false)))
  }

  /** POST /dex/v2/auctions/buy */
  def buyV2Auctions(): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(v2.buyAuctions(body[JsObject](request), send = true))))
  }

  /** POST /dex/v2/streams */
  def placeV2Stream(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.placeStream(body[JsObject](request), send = true)))
    }
  }

  /** POST /dex/v2/limits/check: open, since it signs nothing and reads only public chain state */
  def quoteV2Limit(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.placeLimit(body[JsObject](request), send = false)))
  }

  /** POST /dex/v2/limits */
  def placeV2Limit(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.placeLimit(body[JsObject](request), send = true)))
    }
  }

  /** POST /dex/v2/chains/check */
  def quoteV2Chain(): Action[AnyContent] = Action.async { request =>
    offPool(respond(v2.placeChain(body[JsObject](request), send = false)))
  }

  /** POST /dex/v2/chains */
  def placeV2Chain(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.placeChain(body[JsObject](request), send = true)))
    }
  }

  /** Cancel, expire, or publicly execute a funded V2 order; cancel or expire a stream or chained order. */
  def finishV2Order(orderId: String, operation: String): Action[AnyContent] = withApiKey {
    Action.async { _ =>
      offPool(respond(v2.finishOrder(orderId, operation)))
    }
  }

  /** POST /dex/v2/hub/:operation */
  def executeV2Hub(operation: String): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.hubOperation(operation, body[JsObject](request))))
    }
  }

  /** POST /dex/v2/positions/:positionId/:operation */
  def executeV2Position(positionId: String, operation: String): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.positionOperation(positionId, operation, body[JsObject](request))))
    }
  }

  /** POST /dex/v2/positions/mint */
  def fundV2Mint(): Action[AnyContent] = withApiKey {
    Action.async { request =>
      offPool(respond(v2.fundMint(body[JsObject](request))))
    }
  }

  /** POST /dex/v2/positions/mint/:requestId/execute */
  def finishV2Mint(requestId: String): Action[AnyContent] = withApiKey {
    Action.async { _ =>
      offPool(respond(v2.finishMint(requestId, refund = false)))
    }
  }

  /** POST /dex/v2/positions/mint/:requestId/refund */
  def refundV2Mint(requestId: String): Action[AnyContent] = withApiKey {
    Action.async { _ =>
      offPool(respond(v2.finishMint(requestId, refund = true)))
    }
  }

  private lazy val canonicalNft = LDHelpers.getPoolNFT(nodeContext.getNetwork).toString

  // ── graphs, verified pools only ──────────────────────────────────────────

  /** GET /dex/pools/:poolNft/price/history */
  def getPoolPriceHistory(poolNft: String, range: Option[String], bucket: Option[Int]): Action[AnyContent] =
    Action { _ => graph(poolNft)(_.price(range, bucket)) }

  /** GET /dex/pools/:poolNft/fees/history */
  def getPoolFeeHistory(poolNft: String, from: Option[Int], to: Option[Int], bucket: Option[Int]): Action[AnyContent] =
    Action { _ => graph(poolNft)(_.fees(from, to, bucket)) }

  /** GET /dex/pools/:poolNft/activity/recent */
  def getPoolRecentActivity(poolNft: String, limit: Option[Int]): Action[AnyContent] =
    Action { _ => graph(poolNft)(_.activity(limit)) }

  /** GET /dex/pools/:poolNft/provisions/:boxId/fees/history: the provision's own box is read from the node. */
  def getPoolProvisionFeeHistory(poolNft: String, boxId: String, from: Option[Int], to: Option[Int],
                                 bucket: Option[Int]): Action[AnyContent] = Action.async { _ =>
    offPool(graph(poolNft) { data =>
      val (shares, entryX, entryY) = api.provisionTerms(poolNft, boxId)
      data.provisionFees(boxId, shares, entryX, entryY, from, to, bucket)
    })
  }

  /**
   * Graphs come from the stats collector, which reads ERG:LIT and the other verified pools in the background, each
   * other verified pool from the height it joined the list. An unverified pool has none: 404.
   */
  private def graph[A: Writes](poolNft: String)(select: DexStatsData => A): Result = {
    val nft = poolNft.toLowerCase
    lazy val pools = index.snapshot()
    val snapshot =
      if (nft == canonicalNft) Right(statsCache.dexSnapshot())
      else if (pools.status != "ready") Left(ServiceUnavailable(ApiHelper.makeError(503, "Node unavailable",
        "the pool index is still building; retry shortly")).withHeaders("Retry-After" -> "5"))
      else if (!pools.pools.exists(p => p.nft == nft && p.verified)) Left(NotFound(ApiHelper.makeError(404, "Not kept",
        s"graphs and history are collected for verified pools only, and $poolNft is not one")))
      else Right(statsCache.verifiedDexSnapshot(nft).getOrElse(DexStatsSnapshot(DexStatsView("loading"), None)))
    val result = snapshot.fold(identity, s => s.data match {
      case Some(data) => respond {
        val fields = Json.toJson(select(data)).as[JsObject] ++ Json.obj("stats" -> s.view)
        if (s.view.status == "stale") fields + ("partial" -> JsBoolean(true)) else fields
      }
      case None => ServiceUnavailable(ApiHelper.makeError(503, "DEX statistics unavailable",
        s"Background collection is ${s.view.status}; no graph snapshot is available")
        .as[JsObject] ++ Json.obj("stats" -> s.view)).withHeaders("Retry-After" -> "5")
    })
    result.withHeaders("Cache-Control" -> "no-store")
  }

  /** GET /dex/pools */
  def listPools(): Action[AnyContent] = Action.async { _ => offPool(respond(api.listPools)) }

  /** GET /dex/pools/:poolNft */
  def getPool(poolNft: String): Action[AnyContent] = Action.async { _ => offPool(respond(api.getPool(poolNft))) }

  /** POST /dex/pools/create/check */
  def checkCreatePool(): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkCreatePool(body[LDPoolCreateRequest](request))))
  }

  /** POST /dex/pools/create */
  def createPool(): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.createPool(body[LDPoolCreateExecuteRequest](request)))))
  }

  /** GET /dex/pools/:poolNft/orders */
  def listPoolOrders(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(_ => offPool(respond(api.listPoolOrders(poolNft))))
  }

  /** POST /dex/provisions/nft: open, since every figure it returns is public chain state */
  def lookupNfts(): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.lookupNfts(body[LDNftLookupRequest](request))))
  }

  /** GET /dex/pools/:poolNft/provisions */
  def listPoolProvisions(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(_ => offPool(respond(api.listPoolProvisions(poolNft))))
  }

  /** POST /dex/pools/:poolNft/provisions/:boxId/claim */
  def claimPoolProvision(poolNft: String, boxId: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.claimPoolProvision(poolNft, boxId,
      optionalBody[LDClaimRequest](request, LDClaimRequest())))))
  }

  /** POST /dex/pools/:poolNft/flush/check */
  def checkPoolFlush(poolNft: String): Action[AnyContent] = Action.async { _ =>
    offPool(respond(api.checkPoolFlush(poolNft)))
  }

  /** POST /dex/pools/:poolNft/flush */
  def flushPool(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.flushPool(poolNft,
      optionalBody[LDFlushRequest](request, LDFlushRequest.Empty)))))
  }

  /** POST /dex/pools/:poolNft/orders/swap/check */
  def checkSwapOrder(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkSwapOrder(poolNft, body[LDPoolSwapRequest](request))))
  }

  /** POST /dex/pools/:poolNft/orders/swap */
  def placeSwapOrder(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.placeSwapOrder(poolNft, body[LDPoolSwapExecuteRequest](request)))))
  }

  /** POST /dex/pools/:poolNft/orders/deposit/check */
  def checkDepositOrder(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkDepositOrder(poolNft, body[LDPoolDepositRequest](request))))
  }

  /** POST /dex/pools/:poolNft/orders/deposit */
  def placeDepositOrder(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.placeDepositOrder(poolNft, body[LDPoolDepositExecuteRequest](request)))))
  }

  /** POST /dex/pools/:poolNft/orders/redeem/check */
  def checkRedeemOrder(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkRedeemOrder(poolNft, body[LDPoolRedeemRequest](request))))
  }

  /** POST /dex/pools/:poolNft/orders/redeem */
  def placeRedeemOrder(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.placeRedeemOrder(poolNft, body[LDPoolRedeemRequest](request)))))
  }

  /** POST /dex/pools/:poolNft/swap/check */
  def checkDirectSwap(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkDirectSwap(poolNft, body[LDPoolSwapRequest](request))))
  }

  /** POST /dex/pools/:poolNft/swap */
  def directSwap(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.directSwap(poolNft, body[LDPoolDirectSwapRequest](request)))))
  }

  /** POST /dex/pools/:poolNft/deposit/check */
  def checkDirectDeposit(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkDirectDeposit(poolNft, body[LDPoolDepositRequest](request))))
  }

  /** POST /dex/pools/:poolNft/deposit */
  def directDeposit(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.directDeposit(poolNft, body[LDPoolDirectDepositRequest](request)))))
  }

  /** POST /dex/pools/:poolNft/redeem/check */
  def checkDirectRedeem(poolNft: String): Action[AnyContent] = Action.async { request =>
    offPool(respond(api.checkDirectRedeem(poolNft, body[LDPoolRedeemRequest](request))))
  }

  /** POST /dex/pools/:poolNft/redeem */
  def directRedeem(poolNft: String): Action[AnyContent] = withApiKey {
    Action.async(request => offPool(respond(api.directRedeem(poolNft, body[LDPoolDirectRedeemRequest](request)))))
  }

  /** The JSON body as `A`, or `empty` when the request has no body: every field of these requests is optional. */
  private def optionalBody[A](request: Request[AnyContent], empty: A)(implicit reads: Reads[A]): A =
    if (request.body.asJson.isEmpty) empty else body[A](request)

  /** The JSON body as `A`, or a 400 naming what is wrong with it. Decoded inside `respond`. */
  private def body[A](request: Request[AnyContent])(implicit reads: Reads[A]): A =
    request.body.asJson match {
      case None => throw new OpenApiExceptions.MissingRequiredParameterException("body", "request")
      case Some(json) => json.validate[A] match {
        case JsSuccess(value, _) => value
        case JsError(errors) => throw LithosBadRequest(s"request body is not valid: " + errors.map {
          case (path, messages) => s"${path.toJsonString} ${messages.flatMap(_.messages).mkString(", ")}"
        }.mkString("; "))
      }
    }

  /**
   * The `/dex` mapping: 400 the request is wrong; 409 a box moved, so re-quote and resend; 422 the request is
   * fine and the pool or wallet cannot do it; 404 the pool or box is not there; 503 the node, index or wallet
   * did not answer. Only a defect in this client reaches 500.
   */
  private def respond[A](result: => A)(implicit writes: Writes[A]): Result =
    Try(result) match {
      case Success(value) => Ok(Json.toJson(value))
      case Failure(e: LithosBadRequest) => BadRequest(ApiHelper.makeError(400, "Bad request", e.getMessage))
      case Failure(e: OpenApiExceptions.MissingRequiredParameterException) =>
        BadRequest(ApiHelper.makeError(400, "Bad request", e.getMessage))
      case Failure(e: LithosStateChanged) => Conflict(Json.toJson(LDStateChangedResponse(e)))
      case Failure(e: LithosUnprocessable) =>
        UnprocessableEntity(ApiHelper.makeError(422, "Cannot be executed", e.getMessage))
      case Failure(e: LithosNotFound) => NotFound(ApiHelper.makeError(404, "Not found", e.getMessage))
      case Failure(e: LDBoxes.NoSuchBoxException) => NotFound(ApiHelper.makeError(404, "Not found", e.getMessage))
      case Failure(e: LDBoxes.BoxBeingSpentException) =>
        Conflict(Json.toJson(LDStateChangedResponse(LithosStateChanged(e.getMessage))))
      case Failure(e: FundingExpiredException) =>
        Conflict(Json.toJson(LDStateChangedResponse(LithosStateChanged(e.getMessage))))
      case Failure(e: NotEnoughInputsException) =>
        UnprocessableEntity(ApiHelper.makeError(422, "Cannot be executed", e.getMessage))
      case Failure(e: LithosUnavailable) => ServiceUnavailable(ApiHelper.makeError(503, "Node unavailable", e.getMessage))
      case Failure(e: LDBoxes.IndexUnavailableException) =>
        ServiceUnavailable(ApiHelper.makeError(503, "Node unavailable", e.getMessage))
      case Failure(e: LDBoxes.IndexTruncatedException) =>
        ServiceUnavailable(ApiHelper.makeError(503, "Answer would be partial", e.getMessage))
      case Failure(e: java.util.concurrent.TimeoutException) =>
        ServiceUnavailable(ApiHelper.makeError(503, "Wallet busy", e.getMessage))
      case Failure(e: IllegalArgumentException) => BadRequest(ApiHelper.makeError(400, "Bad request", e.getMessage))
      case Failure(e) => InternalServerError(ApiHelper.makeError(500, "Internal error occurred", e.getMessage))
    }

  // Read once at construction: `config.get` throws when the key is absent
  private val apiKeyHash: String = config.get[String]("lithos.apiKeyHash").trim.toLowerCase(java.util.Locale.ROOT)

  private def withApiKey[A](action: Action[A]) = Action.async(action.parser) { request =>
    request.headers
      .get("api_key")
      .collect {
        case key if MessageDigest.isEqual(
          Hex.toHexString(Blake2b256.hash(key)).getBytes(StandardCharsets.UTF_8),
          apiKeyHash.getBytes(StandardCharsets.UTF_8)) => action(request)
      }
      .getOrElse(Future.successful(Forbidden(
        ApiHelper.makeError(403, "Forbidden request", "Could not authenticate request with given api key"))))
  }
}
