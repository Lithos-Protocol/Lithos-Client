package controllers

import akka.actor.ActorSystem
import api.ApiHelper
import api.LithosApiErrors.{LithosBadRequest, LithosNotFound, LithosStateChanged, LithosUnavailable, LithosUnprocessable}
import api.zc.{ZcFilters, ZcHistory, ZcReads, ZcWrites}
import configs.{Contexts, NodeContext}
import org.bouncycastle.util.encoders.Hex
import play.api.Configuration
import play.api.libs.json._
import play.api.mvc._
import scorex.crypto.hash.Blake2b256
import stats.ZcFills
import transactions.batching.sigmafi.zc.{ZcResolver, ZcTracker}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.{ConcurrentHashMap, Semaphore}
import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.util.{Failure, Success, Try}

/**
 * The `/sigmafi/zc` reads. Every read is open except the portfolio, which names this wallet's funds. A read sent with
 * `ifRevision` equal to the tracker's revision answers 304 at once, so the UI's polls cost nothing between changes.
 * Reads run on the dex pool: they may make a few bounded node reads. Write checks and `simulate` can run the matcher
 * over the whole book, so at most [[ZcApiController.MaxPreviews]] of them run or wait at once, counted before they are
 * queued; `simulate` is also rate-limited per caller.
 */
@Singleton
class ZcApiController @Inject()(cc: ControllerComponents, tracker: ZcTracker, resolver: ZcResolver,
                                nodeContext: NodeContext, config: Configuration, system: ActorSystem, fillIndex: ZcFills,
                                writes: ZcWrites, history: ZcHistory)
  extends AbstractController(cc) {

  private val dexContext = new Contexts(system).dexContext

  @volatile private var cachedWalletHashes: Option[(Set[String], Set[String])] = None

  private def signableHashes(): Set[String] = {
    val trees = nodeContext.getNodeWallet.signableTrees
    cachedWalletHashes match {
      case Some((cachedTrees, hashes)) if cachedTrees == trees => hashes
      case _ =>
        val hashes = trees.map(t => Hex.toHexString(Blake2b256.hash(Hex.decode(t))))
        cachedWalletHashes = Some(trees -> hashes)
        hashes
    }
  }

  protected lazy val reads: ZcReads = new ZcReads(tracker, resolver, () => nodeContext.getNodeApi,
    () => signableHashes(),
    () => nodeContext.getNodeApi.walletBalances().map(b => (b.balance, b.assets)).get,
    nodeContext.getNetwork, history = Some(history))

  private def offPool(result: => Result): Future[Result] = Future(result)(dexContext)

  /** `result` on the dex pool under a preview slot, taken before it is queued; 429 when none is free. */
  private def preview(authed: Boolean)(result: => Result): Future[Result] =
    admit(if (authed) authedPreviews else publicPreviews,
      s"at most ${ZcApiController.MaxPreviews} quotes and simulations run or wait at once; retry shortly")(result)

  /** Open write check: authenticated callers use `authedPreviews`; unauthenticated callers are per-IP rate-limited on `publicPreviews`. */
  private def openCheck(request: RequestHeader)(result: Boolean => Result): Future[Result] =
    if (isAuthenticated(request)) preview(authed = true)(result(true))
    else if (!checkLimiter.take(request.remoteAddress))
      Future.successful(TooManyRequests(ApiHelper.makeError(429, "Too many requests",
        s"at most ${ZcApiController.CheckBurst} checks at once, then ${ZcApiController.CheckPerSecond} a second")))
    else preview(authed = false)(result(false))

  /** Expensive public read (`asks`, `offers`, `curves`, `orderbook`, `matches`, `fills`) bounded before queuing onto `dexContext`. */
  private def heavyRead(ifRevision: Option[Long])(answer: Boolean => JsValue): Action[AnyContent] = Action.async { request =>
    if (ifRevision.exists(r => reads.revision.contains(r))) Future.successful(NotModified)
    else {
      val authed = isAuthenticated(request)
      admit(heavyReads, s"at most ${ZcApiController.MaxHeavyReads} market-book, curve or fill reads run or wait at once; retry shortly")(
        respond(answer(authed)))
    }
  }

  private def admit(slots: Semaphore, busyMessage: String)(result: => Result): Future[Result] =
    if (!slots.tryAcquire()) Future.successful(TooManyRequests(ApiHelper.makeError(429, "Too many requests", busyMessage)))
    else Try(Future(try result finally slots.release())(dexContext)) match {
      case Success(running) => running
      case Failure(ex) => slots.release(); Future.failed(ex)
    }

  private def read(ifRevision: Option[Long])(answer: Boolean => JsValue): Action[AnyContent] = Action.async { request =>
    if (ifRevision.exists(r => reads.revision.contains(r))) Future.successful(NotModified)
    else {
      val authed = isAuthenticated(request)
      offPool(respond(answer(authed)))
    }
  }

  private def filters(coverage: Option[Long], kind: Option[String], matchable: Option[Boolean], grid: Option[Boolean]): ZcFilters =
    ZcFilters(coverage.getOrElse(15000L), kind.getOrElse("all"), matchable.getOrElse(true), grid.getOrElse(false))

  /** GET /sigmafi/zc/info */
  def info(ifRevision: Option[Long]): Action[AnyContent] = read(ifRevision)(_ => reads.info())

  /** GET /sigmafi/zc/markets/:market/asks */
  def asks(market: String, coverage: Option[Long], kind: Option[String], matchable: Option[Boolean], grid: Option[Boolean],
           from: Option[Long], to: Option[Long], sort: Option[String], cursor: Option[String], limit: Option[Int],
           markets: Option[String], ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.asks(market, filters(coverage, kind, matchable, grid), from, to, sort, cursor, limit,
      includeOwn = authed, all = everyMarket(markets)))

  /** GET /sigmafi/zc/markets/:market/offers */
  def offers(market: String, coverage: Option[Long], kind: Option[String], matchable: Option[Boolean], grid: Option[Boolean],
             from: Option[Long], to: Option[Long], sort: Option[String], cursor: Option[String], limit: Option[Int],
             ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.offers(market, filters(coverage, kind, matchable, grid), from, to, sort, cursor, limit, includeOwn = authed))

  /** GET /sigmafi/zc/markets/:market/curves */
  def curves(market: String, coverage: Option[Long], kind: Option[String], matchable: Option[Boolean], grid: Option[Boolean],
             ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.curves(market, filters(coverage, kind, matchable, grid), includeOwn = authed))

  /** GET /sigmafi/zc/markets/:market/orderbook */
  def orderbook(market: String, coverage: Option[Long], kind: Option[String], matchable: Option[Boolean], grid: Option[Boolean],
                to: Option[Long], around: Option[Long], band: Option[Long], ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.orderbook(market, filters(coverage, kind, matchable, grid), to, around, band, includeOwn = authed))

  /** GET /sigmafi/zc/matches/:id */
  def matches(id: String, ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.matches(id.trim.toLowerCase, includeOwn = authed))

  /**
   * GET /sigmafi/zc/markets/:market/fills. From the fill history, not the tracker, so it carries the history's own
   * `status`; `ifRevision` does not apply.
   */
  def fills(market: String, fromHeight: Option[Int], kind: Option[String], via: Option[String], cursor: Option[String],
            limit: Option[Int]): Action[AnyContent] = heavyRead(None) { _ =>
    val m = sigmafi.zc.ZcMarket.named(market).getOrElse(throw LithosBadRequest(
      s"unknown market $market: ${sigmafi.zc.ZcMarket.all.mkString(", ")}"))
    val size = limit.getOrElse(ZcReads.DefaultPage)
    if (size < 1 || size > ZcReads.MaxPage) throw LithosBadRequest(s"limit must be 1 to ${ZcReads.MaxPage}")
    kind.foreach(k => if (!Set("new", "resale", "shares").contains(k)) throw LithosBadRequest("kind must be new, resale or shares"))
    via.foreach(v => if (!Set("offer", "wallet", "series").contains(v)) throw LithosBadRequest("via must be offer, wallet or series"))
    val page = fillIndex.fills(m, fromHeight.getOrElse(0), kind, via, cursor, size)
    Json.obj("status" -> page.status, "observedAt" -> page.observedAt, "indexedTo" -> page.indexedTo,
      "items" -> page.fills, "next" -> page.next)
  }

  /** `markets=all` on a read across markets: the markets no oracle prices and the series too, which it leaves out otherwise. */
  private def everyMarket(markets: Option[String]): Boolean = markets.map(_.toLowerCase) match {
    case None => false
    case Some("all") => true
    case Some(other) => throw LithosBadRequest(s"markets must be all, not $other")
  }

  /** GET /sigmafi/zc/auctions */
  def auctions(market: Option[String], markets: Option[String], ifRevision: Option[Long]): Action[AnyContent] =
    read(ifRevision)(authed => reads.auctions(market, includeOwn = authed, all = everyMarket(markets)))

  /** GET /sigmafi/zc/lookup/:id */
  def lookup(id: String, markets: Option[String], ifRevision: Option[Long]): Action[AnyContent] =
    read(ifRevision)(authed => reads.lookup(id, includeOwn = authed, all = everyMarket(markets)))

  /** GET /sigmafi/zc/search */
  def search(q: String, markets: Option[String], ifRevision: Option[Long]): Action[AnyContent] =
    read(ifRevision)(authed => reads.search(q, includeOwn = authed, all = everyMarket(markets)))

  /** POST /sigmafi/zc/assets */
  def assets(markets: Option[String]): Action[AnyContent] = Action.async { request =>
    val authed = isAuthenticated(request)
    offPool(respond {
      val ids = request.body.asJson.flatMap(j => (j \ "tokenIds").asOpt[Seq[String]])
        .getOrElse(throw LithosBadRequest("the body needs tokenIds, a list of up to 50 token ids"))
      reads.assets(ids, includeOwn = authed, all = everyMarket(markets))
    })
  }

  /** POST /sigmafi/zc/simulate */
  def simulate(ifRevision: Option[Long]): Action[AnyContent] = Action.async { request =>
    if (ifRevision.exists(r => reads.revision.contains(r))) Future.successful(NotModified)
    else if (isAuthenticated(request))
      preview(authed = true)(respond(reads.simulate(request.body.asJson.getOrElse(Json.obj()))))
    else if (!limiter.take(request.remoteAddress))
      Future.successful(TooManyRequests(ApiHelper.makeError(429, "Too many requests",
        s"at most ${ZcApiController.SimulateBurst} simulations at once, then ${ZcApiController.SimulatePerSecond} a second")))
    else preview(authed = false)(respond(reads.simulate(request.body.asJson.getOrElse(Json.obj()))))
  }

  // ── writes: wallet-independent checks are open under a rate-limited public preview slot; wallet-reading checks and sends need the key ──

  def checkCreateOrder(): Action[AnyContent] = Action.async { r => openCheck(r)(_ => respond(writes.createOrder(r.body.asJson, send = false))) }
  def createOrder(): Action[AnyContent] = withApiKey(Action.async { r => offPool(respond(writes.createOrder(r.body.asJson, send = true))) })
  def checkCreateOffer(): Action[AnyContent] = Action.async { r => openCheck(r)(_ => respond(writes.createOffer(r.body.asJson, send = false))) }
  def createOffer(): Action[AnyContent] = withApiKey(Action.async { r => offPool(respond(writes.createOffer(r.body.asJson, send = true))) })
  def checkCreateAsk(): Action[AnyContent] = Action.async { r => openCheck(r)(_ => respond(writes.createAsk(r.body.asJson, send = false))) }
  def createAsk(): Action[AnyContent] = withApiKey(Action.async { r => offPool(respond(writes.createAsk(r.body.asJson, send = true))) })
  // Keyed: the check verifies ownership and reads this wallet's authorizing box
  def checkCancel(boxId: String): Action[AnyContent] =
    withApiKey(Action.async { _ => preview(authed = true)(respond(writes.cancel(boxId, send = false))) })
  def cancel(boxId: String): Action[AnyContent] =
    withApiKey(Action.async { _ => offPool(respond(writes.cancel(boxId, send = true))) })

  /** One of the other writes: its check open under a public preview slot (or keyed under authedPreviews), its send keyed. */
  private def zc(action: String, id: Option[String], send: Boolean, keyedCheck: Boolean = false): Action[AnyContent] =
    if (send) withApiKey(Action.async { r => offPool(respond(writes.write(action, id, r.body.asJson, send = true))) })
    else if (keyedCheck) withApiKey(Action.async { r => preview(authed = true)(respond(writes.write(action, id, r.body.asJson, send = false, includeOwn = true))) })
    else Action.async { r => openCheck(r)(authed => respond(writes.write(action, id, r.body.asJson, send = false, includeOwn = authed))) }

  def checkCreateLot(): Action[AnyContent] = zc("createLot", None, send = false)
  def createLot(): Action[AnyContent] = zc("createLot", None, send = true)
  def checkBuyLot(boxId: String): Action[AnyContent] = zc("buyLot", Some(boxId), send = false)
  def buyLot(boxId: String): Action[AnyContent] = zc("buyLot", Some(boxId), send = true)
  def checkFillOrder(boxId: String): Action[AnyContent] = zc("fillOrder", Some(boxId), send = false)
  def fillOrder(boxId: String): Action[AnyContent] = zc("fillOrder", Some(boxId), send = true)
  def checkBuyAsk(boxId: String): Action[AnyContent] = zc("buyAsk", Some(boxId), send = false)
  def buyAsk(boxId: String): Action[AnyContent] = zc("buyAsk", Some(boxId), send = true)
  def checkBuyVault(boxId: String): Action[AnyContent] = zc("buyVault", Some(boxId), send = false)
  def buyVault(boxId: String): Action[AnyContent] = zc("buyVault", Some(boxId), send = true)
  def checkPull(boxId: String): Action[AnyContent] = zc("pull", Some(boxId), send = false)
  def pull(boxId: String): Action[AnyContent] = zc("pull", Some(boxId), send = true)
  def checkFractionalize(assetId: String): Action[AnyContent] = zc("fractionalize", Some(assetId), send = false)
  def fractionalize(assetId: String): Action[AnyContent] = zc("fractionalize", Some(assetId), send = true)
  // Keyed: checks borrower ownership / wallet authorizing boxes
  def checkRepay(assetId: String): Action[AnyContent] = zc("repay", Some(assetId), send = false, keyedCheck = true)
  def repay(assetId: String): Action[AnyContent] = zc("repay", Some(assetId), send = true)
  def checkRecollateralize(assetId: String): Action[AnyContent] = zc("recollateralize", Some(assetId), send = false, keyedCheck = true)
  def recollateralize(assetId: String): Action[AnyContent] = zc("recollateralize", Some(assetId), send = true)
  def checkLiquidate(assetId: String): Action[AnyContent] = zc("liquidate", Some(assetId), send = false)
  def liquidate(assetId: String): Action[AnyContent] = zc("liquidate", Some(assetId), send = true)
  def checkBuyCollateral(assetId: String): Action[AnyContent] = zc("buyCollateral", Some(assetId), send = false)
  def buyCollateral(assetId: String): Action[AnyContent] = zc("buyCollateral", Some(assetId), send = true)
  // Keyed: checks borrower ownership and whether this wallet holds the bond unit / shares
  def checkExtinguish(assetId: String): Action[AnyContent] = zc("extinguish", Some(assetId), send = false, keyedCheck = true)
  def extinguish(assetId: String): Action[AnyContent] = zc("extinguish", Some(assetId), send = true)
  // Keyed: the check reads how many shares (or bond units) this wallet holds
  def checkClaim(tokenId: String): Action[AnyContent] = zc("claim", Some(tokenId), send = false, keyedCheck = true)
  def claim(tokenId: String): Action[AnyContent] = zc("claim", Some(tokenId), send = true)
  // Keyed: the check reads how much of the token this wallet holds
  def checkCreateWrap(): Action[AnyContent] = zc("createWrap", None, send = false, keyedCheck = true)
  def createWrap(): Action[AnyContent] = zc("createWrap", None, send = true)
  // Keyed: the check reads whether this wallet holds the wrap receipt
  def checkUnwrap(receiptId: String): Action[AnyContent] = zc("unwrap", Some(receiptId), send = false, keyedCheck = true)
  def unwrap(receiptId: String): Action[AnyContent] = zc("unwrap", Some(receiptId), send = true)
  def checkMint(boxId: String): Action[AnyContent] = zc("mint", Some(boxId), send = false)
  def mint(boxId: String): Action[AnyContent] = zc("mint", Some(boxId), send = true)

  def checkDepositSeries(seriesId: String): Action[AnyContent] = zc("depositSeries", Some(seriesId), send = false)
  def depositSeries(seriesId: String): Action[AnyContent] = zc("depositSeries", Some(seriesId), send = true)
  // Keyed: the check reads how many units this wallet holds
  def checkRedeemSeries(seriesId: String): Action[AnyContent] = zc("redeemSeries", Some(seriesId), send = false, keyedCheck = true)
  def redeemSeries(seriesId: String): Action[AnyContent] = zc("redeemSeries", Some(seriesId), send = true)
  def checkBuyPosition(boxId: String): Action[AnyContent] = zc("buyPosition", Some(boxId), send = false)
  def buyPosition(boxId: String): Action[AnyContent] = zc("buyPosition", Some(boxId), send = true)

  /** GET /sigmafi/zc/series */
  def series(market: Option[String], cursor: Option[String], limit: Option[Int], ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.series(market, cursor, limit, includeOwn = authed))

  /** GET /sigmafi/zc/series/:id */
  def seriesById(id: String, ifRevision: Option[Long]): Action[AnyContent] =
    heavyRead(ifRevision)(authed => reads.seriesById(id, includeOwn = authed))

  /** GET /sigmafi/zc/portfolio */
  def portfolio(markets: Option[String], ifRevision: Option[Long]): Action[AnyContent] =
    withApiKey(read(ifRevision)(_ => reads.portfolio(all = everyMarket(markets))))

  /** GET /sigmafi/zc/activity. Not keyed to `ifRevision`: confirmed history moves with the wallet, not the market. */
  def activity(cursor: Option[String], limit: Option[Int], markets: Option[String]): Action[AnyContent] =
    withApiKey(read(None)(_ => reads.activity(cursor, limit, all = everyMarket(markets))))

  // ── plumbing ─────────────────────────────────────────────────────────────

  private val publicPreviews = new Semaphore(ZcApiController.MaxPreviews)
  private val authedPreviews = new Semaphore(ZcApiController.MaxPreviews)
  private val heavyReads = new Semaphore(ZcApiController.MaxHeavyReads)
  private val limiter = new ZcApiController.Buckets(ZcApiController.SimulateBurst, ZcApiController.SimulatePerSecond)
  private val checkLimiter = new ZcApiController.Buckets(ZcApiController.CheckBurst, ZcApiController.CheckPerSecond)

  /** 400 the request is wrong; 404 nothing by that id; 503 tracking is off or not seeded, or the node failed a read. */
  private def respond(result: => JsValue): Result =
    Try(result) match {
      case Success(value) => Ok(value)
      case Failure(e: LithosBadRequest) => BadRequest(ApiHelper.makeError(400, "Bad request", e.getMessage))
      case Failure(e: IllegalArgumentException) => BadRequest(ApiHelper.makeError(400, "Bad request", e.getMessage))
      case Failure(e: LithosNotFound) => NotFound(ApiHelper.makeError(404, "Not found", e.getMessage))
      case Failure(e: LithosStateChanged) => Conflict(ApiHelper.makeError(409, "State changed", e.getMessage))
      case Failure(e: LithosUnprocessable) => UnprocessableEntity(ApiHelper.makeError(422, "Cannot be executed", e.getMessage))
      case Failure(e: mutations.NotEnoughInputsException) =>
        UnprocessableEntity(ApiHelper.makeError(422, "Cannot be executed", e.getMessage))
      case Failure(e: LithosUnavailable) => ServiceUnavailable(ApiHelper.makeError(503, "Unavailable", e.getMessage))
      case Failure(e) => InternalServerError(ApiHelper.makeError(500, "Internal error occurred", e.getMessage))
    }

  /** Read once at construction and normalized to lowercase, matching ConfigValidation's case-insensitive hex check. */
  private val apiKeyHash: String = config.get[String]("lithos.apiKeyHash").trim.toLowerCase(java.util.Locale.ROOT)

  private def isAuthenticated(request: RequestHeader): Boolean =
    request.headers.get("api_key").exists(key =>
      MessageDigest.isEqual(Hex.toHexString(Blake2b256.hash(key)).getBytes(StandardCharsets.UTF_8),
        apiKeyHash.getBytes(StandardCharsets.UTF_8)))

  private def withApiKey[A](action: Action[A]) = Action.async(action.parser) { request =>
    if (isAuthenticated(request)) action(request)
    else Future.successful(Forbidden(ApiHelper.makeError(403, "Forbidden request",
      "Could not authenticate request with given api key")))
  }
}

object ZcApiController {

  /** Simulations one caller may start at once, then per second: one costs about 1.5 s at the matcher's caps. */
  final val SimulateBurst = 5
  final val SimulatePerSecond = 1

  /** Unauthenticated `/check` quotes one caller may start at once, then per second. */
  final val CheckBurst = 10
  final val CheckPerSecond = 2

  /** Write checks and simulations running or queued at once, per pool (public vs authenticated). */
  final val MaxPreviews = 4

  /** Expensive public reads (`asks`, `offers`, `curves`, `orderbook`, `matches`, `fills`) running or queued at once, across every caller. */
  final val MaxHeavyReads = 4

  /** Most callers tracked; past it the table is cleared, which only forgives a burst. */
  final val MaxCallers = 10000

  /** A token bucket per caller. */
  final class Buckets(burst: Int, perSecond: Int) {
    private val buckets = new ConcurrentHashMap[String, (Double, Long)]()
    def take(caller: String): Boolean = {
      if (buckets.size > MaxCallers) buckets.clear()
      val now = System.nanoTime()
      var granted = false
      buckets.compute(caller, (_, old) => {
        val (tokens, at) = Option(old).getOrElse((burst.toDouble, now))
        val refilled = math.min(burst.toDouble, tokens + (now - at) / 1e9 * perSecond)
        granted = refilled >= 1.0
        (if (granted) refilled - 1.0 else refilled, now)
      })
      granted
    }
  }
}
