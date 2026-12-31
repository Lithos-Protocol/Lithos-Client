package api.zc

import api.LithosApiErrors.{LithosBadRequest, LithosNotFound, LithosUnavailable}
import node.NodeApi
import node.model.NodeAsset
import org.ergoplatform.appkit.{Address, NetworkType}
import play.api.libs.json._
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import transactions.batching.sigmafi.zc.ZcPricing._
import transactions.batching.sigmafi.zc.ZcRules._
import transactions.batching.sigmafi.zc._

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{ConcurrentHashMap, Executors}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** The rate book's filters, as `asks`, `offers`, `curves` and `orderbook` take them. */
final case class ZcFilters(coverage: Long = 15000L, kind: String = "all", matchable: Boolean = true, grid: Boolean = false) {
  require(Set("all", "new", "resale", "shares", "units").contains(kind), s"kind must be all, new, resale, shares or units, not $kind")
  require(coverage >= 0L, "coverage cannot be negative")
}

/**
 * The `/sigmafi/zc` reads, each answered from one tracker snapshot. Nothing here waits on the tracker's thread: a read
 * takes the published view as it is. What the tracker cannot know (an origin it did not see minted, a script it did
 * not see disclosed, a chain's first box) is looked up through the [[ZcResolver]], at most [[ZcReads.ReadsPerRequest]]
 * node reads a request; past that, a record says "not looked up yet" rather than wait. Curves, order books and batch
 * simulations are cached by snapshot and filters.
 *
 * @param walletHashes the hashes of the trees this node's wallet signs for, for `mine` and the portfolio
 * @param walletBalance this wallet's confirmed and pending nanoERG and tokens, for the portfolio
 */
class ZcReads(tracker: ZcTracker, resolver: ZcResolver, node: () => NodeApi, walletHashes: () => Set[String],
                    walletBalance: () => (Long, Seq[NodeAsset]), network: NetworkType = NetworkType.MAINNET,
                    readsPerRequest: Int = ZcReads.ReadsPerRequest, warmReads: Int = ZcReads.WarmReads,
                    warmer: Option[ExecutionContext] = Some(ZcReads.ownThread()), history: Option[ZcHistory] = None) {

  import ZcReads._

  /** One snapshot and what was derived from it; replaced when the tracker's revision or the resolver's cache moves. */
  private final class Snap(val view: ZcView, val generation: Long) {
    val book: ZcMarketBook = ZcMarketBook.of(view)
    val matcher = new ZcMatcher(book, resolver.knownOrigin, excluded = resolver.passedOver)
    private val runs = new ConcurrentHashMap[ZcMarket, ZcBatchRun]()
    def run(m: ZcMarket): ZcBatchRun = runs.computeIfAbsent(m, mm => matcher.batch(mm))
    val derived = new Lru[String, JsObject](CacheEntries)
    val pricedAsks = new Lru[(ZcMarket, Set[String]), Vector[AskRow]](16)
    val pricedOffers = new Lru[ZcMarket, Vector[(ZcOpen[ZcOffer], ZcStanding)]](8)
  }

  private val current = new AtomicReference[Option[Snap]](None)
  private val snapLock = new Object
  private val warming = new AtomicBoolean(false)

  /** The snapshot for the tracker's current view, built once per revision. 503 before the first seed. */
  private def snap(): Snap = {
    if (!tracker.enabled) throw LithosUnavailable("ZC tracking is off (sigmafi.zc.enabled)")
    val view = tracker.view.getOrElse(throw LithosUnavailable("ZC tracking has not finished its first scan"))
    val gen = resolver.generation
    def matches(s: Snap): Boolean =
      s.view.revision == view.revision && s.view.book.headerId == view.book.headerId && s.generation == gen
    current.get() match {
      case Some(s) if matches(s) => s
      case _ =>
        var built: Option[Snap] = None
        val result = snapLock.synchronized {
          current.get() match {
            case Some(s) if matches(s) => s
            case _ =>
              val s = new Snap(view, gen)
              current.set(Some(s))
              built = Some(s)
              s
          }
        }
        built.foreach(warm)
        result
    }
  }

  /** The revision a caller polls: 304 when it already has it. */
  def revision: Option[Long] = if (tracker.enabled) tracker.view.map(_.revision) else None

  /** What one request may look up, and what it found, so a page's records agree with each other. */
  private final class Lookups(s: Snap, presetHashes: Option[Set[String]] = None,
                              val budget: ZcBudget = new ZcBudget(readsPerRequest)) {
    private val origins = mutable.Map.empty[String, Option[ZcOrigin]]
    private val chains = mutable.Map.empty[String, Option[(String, Long)]]
    private lazy val mine: Set[String] = presetHashes.getOrElse(Try(walletHashes()).getOrElse(Set.empty))
    def origin(t: String): Option[ZcOrigin] = origins.getOrElseUpdate(t, resolver.origin(t, budget))
    def chain(r: ZcRecord): Option[(String, Long)] = chains.getOrElseUpdate(r.boxId, resolver.chainRoot(r, budget))
    def disclosed(r: ZcRecord): Option[Boolean] = resolver.knownDisclosed(r).orElse {
      val pending = s.view.book.entry(r.boxId).isEmpty
      resolver.script(r, pending, budget).map(_ => true).orElse(resolver.knownDisclosed(r))
    }
    val known: ZcKnown = ZcKnown(origin, disclosed, h => mine.contains(h), chain)
    /** A matcher that also sees what this request looked up. */
    lazy val matcher = new ZcMatcher(s.book, t => origin(t), excluded = resolver.passedOver)
    lazy val json = new ZcJson(matcher, known)
    lazy val series = new ZcSeriesJson(matcher, known)
  }

  /**
   * Looks up, in the background, the origins and scripts the open book still lacks, at most `warmReads` reads a
   * snapshot, so curves and matches cover boxes the tracker seeded. One pass at a time, on its own thread.
   */
  private def warm(s: Snap): Unit = warmer.foreach { ec =>
    if (warming.compareAndSet(false, true)) Future {
      try {
        val budget = new ZcBudget(warmReads)
        val tokens = s.book.pools.keysIterator ++ s.book.asks.iterator.map(_.record.token.tokenId) ++ s.book.shareVaults.valuesIterator
          .flatMap(v => Iterator(v.record.shareId, v.record.bondAsset)) ++ s.book.bonds.keysIterator
        tokens.takeWhile(_ => budget.remaining > 0).foreach(t => resolver.origin(t, budget))
        val named = (s.book.orders.iterator ++ s.book.asks.iterator ++ s.book.offers.iterator).filter(o =>
          resolver.knownDisclosed(o.record).isEmpty)
        named.takeWhile(_ => budget.remaining > 0).foreach(o => resolver.script(o.record, o.pending, budget))
      } finally warming.set(false)
    }(ec)
  }

  private def market(name: String): ZcMarket =
    ZcMarket.named(name).getOrElse(throw LithosBadRequest(s"unknown market $name: ${ZcMarket.all.mkString(", ")}"))

  /** The market `name`, which must have lend offers. */
  private def offerMarket(name: String): ZcMarket = {
    val m = market(name)
    if (!m.hasOracle) throw LithosBadRequest(s"$m has no lend offers: no oracle prices it, so its loans are found through asks alone")
    m
  }

  /**
   * What a call across markets leaves out unless it is asked for every market: the boxes of the markets no oracle
   * prices, counted by market, so a reader that knows only ERG and SigUSD never takes one for the other, and the series.
   */
  private final class Hidden(all: Boolean) {
    private val counts = mutable.LinkedHashMap.empty[String, Int]
    /** Whether something of market `m` belongs in the answer, counting it when it does not. */
    def shows(m: Option[ZcMarket]): Boolean = m.filterNot(x => all || x.hasOracle) match {
      case None => true
      case Some(x) => note(x.name); false
    }
    /** Whether a series pool, or an ask of its units, belongs in the answer, counting it as `series` when it does not. */
    def showsSeries(): Boolean = all || { note("series"); false }
    private def note(name: String): Unit = counts(name) = counts.getOrElse(name, 0) + 1
    def json: JsObject = if (all) Json.obj() else Json.obj("hiddenMarkets" -> JsObject(counts.toSeq.map { case (m, n) => m -> JsNumber(n) }))
  }

  /** The market of the bond behind `asset`: its live bond's, or once it has settled that of its sale or its origin. */
  private def bondMarket(s: Snap, l: Lookups, asset: String): Option[ZcMarket] =
    s.book.bonds.get(asset).map(_.record.market).orElse(s.book.settlements.get(asset).flatMap(_.record.sale).map(_.market))
      .orElse(l.origin(asset).flatMap(_.market))

  /** The market a share vault's bond repays in. */
  private def vaultMarket(s: Snap, l: Lookups, v: ZcShareVault): Option[ZcMarket] =
    if (v.dutch) ZcMarket.of(vaultCurrency(v)) else bondMarket(s, l, v.bondAsset)

  /** The market `r` belongs to: its script's, or for one every market shares, its bond's. */
  private def marketOf(s: Snap, l: Lookups, r: ZcRecord): Option[ZcMarket] = r match {
    case a: ZcAsk => Some(listedIn(s, l, a))
    case v: ZcSettlement => bondMarket(s, l, v.asset)
    case v: ZcShareVault => vaultMarket(s, l, v)
    case q: ZcShareRequest => q.dutch.orElse(bondMarket(s, l, q.bondAsset))
    case other => other.script.market
  }

  /** Whether `r` is an ask selling units of a proven series pool. */
  private def sellsUnits(l: Lookups, r: ZcRecord): Boolean = r match {
    case a: ZcAsk => l.matcher.unitPool(a.token.tokenId).isDefined
    case _ => false
  }

  /** Whether `r` is a box of a series pool itself. */
  private def ofSeries(r: ZcRecord): Boolean = r match {
    case _: ZcSeriesRequest | _: ZcSeriesPool | _: ZcSeriesSlot | _: ZcSeriesIntent | _: ZcSeriesProtected => true
    case _ => false
  }

  private def withAt(s: Snap, body: JsObject): JsObject = ZcJson.at(s.book) ++ body

  // ─── 1. info ───────────────────────────────────────────────────────────────

  def info(): JsObject = {
    val s = snap()
    val o = s.book.currentOracle
    def marketJson(m: ZcMarket): JsObject = {
      val contracts = ZcContracts.scripts.filter(c => ZcKind.standard.contains(c.kind) && c.market.forall(_ == m)).map { c =>
        c.kind.name -> Json.obj("treeHash" -> c.treeHash, "templateHash" -> c.templateHash,
          "address" -> Try(Address.fromErgoTree(c.contract.ergoTree, network).toString).toOption)
      }
      val exprs = ZcContracts.expressions.filter(e => ZcExpression.standard.contains(e.expression) &&
        e.market.forall(_ == m) && (m.hasOracle || e.expression != ZcExpression.OracleLiquidation)).map(e => e.expression.name -> JsString(e.hash))
      Json.obj("market" -> m.name, "tokenId" -> m.tokenId, "decimals" -> m.decimals, "hasOracle" -> m.hasOracle,
        "contracts" -> JsObject(contracts), "expressions" -> JsObject(exprs))
    }
    withAt(s, Json.obj(
      "network" -> (if (network == NetworkType.MAINNET) "mainnet" else "testnet"), "profile" -> "zcs1",
      "pinnedCommit" -> ZcContracts.PinnedCommit, "deployed" -> s.view.book.boxes.nonEmpty,
      "oracle" -> o.map(or => Json.obj("feed" -> "erg-usd", "boxId" -> or.box.boxId, "nanoErgPerUsd" -> or.price.toString,
        "usdPerErg" -> usdPerErg(BigInt(or.price)), "updatedHeight" -> or.box.creationHeight,
        "age" -> (s.book.height - or.box.creationHeight), "pending" -> s.book.oraclePending,
        "refreshPending" -> s.book.refreshPending)),
      "markets" -> ZcMarket.withOracle.map(marketJson), "tokenMarkets" -> ZcMarket.tokenMarkets.map(marketJson),
      "defaults" -> Defaults))
  }

  // ─── 2, 3. asks and offers ─────────────────────────────────────────────────

  /** The market an ask is listed in: its bond's, when no oracle prices that, whatever currency the ask is paid in. */
  private def listedIn(s: Snap, l: Lookups, a: ZcAsk): ZcMarket =
    if (!a.market.hasOracle) a.market
    else l.matcher.claimOf(a.token.tokenId).toOption.flatMap(c => s.book.bonds.get(c._1)).map(_.record.market)
      .filterNot(_.hasOracle).getOrElse(a.market)

  private def computeAskRows(l: Lookups, s: Snap, m: ZcMarket): Vector[AskRow] = {
    val j = l.json
    val orders = s.book.orders.filter(_.record.market == m).map { o =>
      val q = j.orderQuote(o.record)
      val window = orderWindow(o.record).exists { case (lo, hi) =>
        gridBetween(s.book.height + lo, s.book.height + hi).nonEmpty }
      AskRow(o, q.map(_._2), q.map(_._3), q.flatMap(x => (x._1 \ "cost").asOpt[String]).map(BigInt(_))
        .getOrElse(BigInt(0)), j.defaultProspect(o.record).flatMap(j.coverBps), "new", j.standing(o.record),
        (o.record.mode == 0L && o.record.terms(3) % Grid == 0L) || window, l.known.mine(o.record.borrowerHash))
    }
    val (units, claims) = s.book.asks.filter(a => listedIn(s, l, a.record) == m).partition(a => sellsUnits(l, a.record))
    val pooled = units.map { a =>
      val q = j.unitQuote(a.record)
      AskRow(a, q.flatMap(_._2), q.map(_._3), q.flatMap(x => (x._1 \ "cost").asOpt[String]).map(BigInt(_)).getOrElse(BigInt(0)),
        None, "units", j.standing(a.record), l.matcher.unitPool(a.record.token.tokenId).exists(_.terms.maturity % Grid == 0L), false)
    }
    val asks = claims.map { a =>
      val claim = l.matcher.claimOf(a.record.token.tokenId).toOption
      val bond = claim.flatMap(c => s.book.bonds.get(c._1)).map(_.record)
      val q = j.askQuote(a.record, bond, claim.map(_._2).getOrElse(1L))
      AskRow(a, q.flatMap(_._2), q.map(_._3), q.flatMap(x => (x._1 \ "cost").asOpt[String]).map(BigInt(_))
        .getOrElse(BigInt(0)), bond.map(ZcBondTerms.of).flatMap(j.coverBps),
        if (claim.exists(_._2 > 1L)) "shares" else "resale", j.standing(a.record), bond.exists(_.maturity % Grid == 0L),
        bond.exists(b => l.known.mine(b.borrowerHash)))
    }
    orders ++ asks ++ pooled
  }

  /**
   * Priced ask rows for `m` at snapshot `s`, cached on `s` once all origins and disclosures fit within the request's
   * read budget (coalescing concurrent misses). When the budget is exhausted mid-scan, the partial pass is returned
   * uncached so later requests continue resolving remaining boxes.
   */
  private def cachedAskRows(s: Snap, m: ZcMarket, hashes: Set[String], budget: ZcBudget): Vector[AskRow] =
    s.pricedAsks.getIf((m, hashes), () => {
      val l = new Lookups(s, Some(hashes), budget)
      val rows = computeAskRows(l, s, m)
      (rows, l.budget.remaining > 0)
    })

  /** Priced offer rows for `m` at snapshot `s`, cached on `s` under the same budget rule as [[cachedAskRows]]. */
  private def cachedOfferRows(s: Snap, m: ZcMarket, budget: ZcBudget): Vector[(ZcOpen[ZcOffer], ZcStanding)] =
    s.pricedOffers.getIf(m, () => {
      val l = new Lookups(s, Some(Set.empty), budget)
      val rows = s.book.offers.filter(_.record.market == m).map(o => o -> l.json.standing(o.record))
      (rows, l.budget.remaining > 0)
    })

  private def renderAsk(l: Lookups)(r: AskRow): JsObject = r.open.record match {
    case _: ZcOrder => l.json.orderJson(r.open.asInstanceOf[ZcOpen[ZcOrder]])
    case _: ZcAsk => l.json.askJson(r.open.asInstanceOf[ZcOpen[ZcAsk]])
    case other => throw new IllegalStateException(s"unexpected ask row ${other.getClass.getSimpleName}")
  }

  private def keep(r: AskRow, f: ZcFilters, from: Option[Long], to: Option[Long]): Boolean =
    (!f.matchable || r.standing.ok) && r.cover.forall(_ >= f.coverage) && (!f.grid || r.grid) &&
      (f.kind match {
        case "all" => true
        case "new" => r.kind == "new"
        case "resale" => r.kind == "resale" || r.kind == "shares"
        case kind => r.kind == kind
      }) && from.forall(x => r.blocksLeft.exists(_ >= x)) && to.forall(x => r.blocksLeft.exists(_ <= x))

  private def ownHashes(includeOwn: Boolean): Set[String] =
    if (includeOwn) Try(walletHashes()).getOrElse(Set.empty) else Set.empty

  /** Asks of pooled units are listed with `all` alone; without it the answer counts them as `hiddenUnits`. */
  def asks(marketName: String, f: ZcFilters, from: Option[Long], to: Option[Long], sort: Option[String],
           cursor: Option[String], limit: Option[Int], includeOwn: Boolean = true, all: Boolean = false): JsObject = {
    if (f.kind == "units" && !all) throw LithosBadRequest("kind units needs markets=all")
    val s = snap()
    val m = market(marketName)
    val hashes = ownHashes(includeOwn)
    val budget = new ZcBudget(readsPerRequest)
    val (units, others) = cachedAskRows(s, m, hashes, budget).filter(keep(_, f, from, to)).partition(_.kind == "units")
    val rows = if (all) others ++ units else others
    val sorted = sort.getOrElse("apr") match {
      case "apr" => rows.sortBy(r => (-r.yieldBps.getOrElse(Long.MinValue + 1), r.open.boxId))
      case "maturity" => rows.sortBy(r => (r.blocksLeft.getOrElse(Long.MaxValue), r.open.boxId))
      case "size" => rows.sortBy(r => (-r.cost, r.open.boxId))
      case other => throw LithosBadRequest(s"sort must be apr, maturity or size, not $other")
    }
    val renderLookups = new Lookups(s, Some(hashes), budget)
    withAt(s, paged(sorted, cursor, limit, (r: AskRow) => r.open.pending)(renderAsk(renderLookups)) ++
      (if (all) Json.obj() else Json.obj("hiddenUnits" -> units.size)))
  }

  /** The ask rows a curve or an order book reads: those on one loan, never pooled units. */
  private def loanAskRows(s: Snap, m: ZcMarket, hashes: Set[String], budget: ZcBudget): Vector[AskRow] =
    cachedAskRows(s, m, hashes, budget).filter(_.kind != "units")

  def offers(marketName: String, f: ZcFilters, from: Option[Long], to: Option[Long], sort: Option[String],
             cursor: Option[String], limit: Option[Int], includeOwn: Boolean = true): JsObject = {
    val s = snap()
    val m = offerMarket(marketName)
    val hashes = ownHashes(includeOwn)
    val budget = new ZcBudget(readsPerRequest)
    val rows = cachedOfferRows(s, m, budget).filter { case (o, st) =>
      val r = o.record
      (!f.matchable || st.ok) && floorBps(r) <= f.coverage && (f.kind != "shares" || buysShares(r)) &&
        (f.kind != "units" || pooledUnits(r).contains(true)) &&
        from.forall(x => maxBlocks(r) >= x) && to.forall(x => minBlocks(r) <= x)
    }.map(_._1)
    val sorted = sort.getOrElse("apr") match {
      case "apr" => rows.sortBy(o => (o.record.terms(0), o.boxId))
      case "maturity" => rows.sortBy(o => (minBlocks(o.record), o.boxId))
      case "size" => rows.sortBy(o => (-o.record.capital, o.boxId))
      case other => throw LithosBadRequest(s"sort must be apr, maturity or size, not $other")
    }
    val renderLookups = new Lookups(s, Some(hashes), budget)
    withAt(s, paged(sorted, cursor, limit, (o: ZcOpen[ZcOffer]) => o.pending)(renderLookups.json.offerJson))
  }

  /**
   * A page of `rows`. Pending rows are not ranked by anything a spammer pays for, so a page carries at most
   * [[MaxPendingRows]] of them and says how many it left out.
   */
  private def paged[A](rows: Vector[A], cursor: Option[String], limit: Option[Int], pending: A => Boolean)
                      (render: A => JsObject): JsObject = {
    val from = cursor.map(c => Try(c.toInt).filter(_ >= 0).getOrElse(throw LithosBadRequest("cursor must be a number"))).getOrElse(0)
    val size = limit.getOrElse(DefaultPage)
    if (size < 1 || size > MaxPage) throw LithosBadRequest(s"limit must be 1 to $MaxPage")
    var pendingSeen = 0
    val (kept, leftOut) = rows.partition { r => !pending(r) || { pendingSeen += 1; pendingSeen <= MaxPendingRows } }
    val page = kept.slice(from, from + size)
    Json.obj("items" -> page.map(render), "total" -> kept.size,
      "next" -> (if (from + size < kept.size) Some((from + size).toString) else None),
      "pendingLeftOut" -> leftOut.size)
  }

  // ─── 4. curves ─────────────────────────────────────────────────────────────

  def curves(marketName: String, f: ZcFilters, includeOwn: Boolean = true): JsObject = {
    val s = snap()
    val m = offerMarket(marketName)
    val hashes = ownHashes(includeOwn)
    val wf = hashes.hashCode
    s.derived.get(s"curves:$m:$f:$includeOwn:$wf", () => {
      val budget = new ZcBudget(readsPerRequest)
      val offers = cachedOfferRows(s, m, budget)
      val matchableOffers = offers.filter { case (o, st) => st.ok && floorBps(o.record) <= f.coverage }
      val bidders = (if (f.matchable) matchableOffers else offers.filter(x => floorBps(x._1.record) <= f.coverage))
        .map(_._1.record).sortBy(o => (o.terms(0), o.boxId)).take(MaxCurveOffers)
      val samples = (Iterator.iterate(0L)(_ + SampleStep).takeWhile(_ <= BlocksPerYear) ++
        bidders.iterator.flatMap(o => Iterator(minBlocks(o), maxBlocks(o)) ++ o.curve.iterator.map(_._2)))
        .filter(d => d >= 0L && d <= BlocksPerYear).toVector.distinct.sorted.take(MaxSamples)
      val bidLine = samples.map { d =>
        val best = bidders.iterator.filter(o => d >= minBlocks(o) && d <= maxBlocks(o))
          .map(o => o -> offerCurve(o).bpsAt(d)).foldLeft(Option.empty[(ZcOffer, Long)]) { (b, x) =>
            if (b.forall(y => x._2 < y._2)) Some(x) else b }
        Json.obj("blocks" -> d, "bps" -> best.map(_._2), "offerId" -> best.map(_._1.boxId))
      }
      val rows = loanAskRows(s, m, hashes, budget)
      val shown = rows.filter(keep(_, f, None, None)).filter(_.yieldBps.isDefined).sortBy(r => (-r.yieldBps.get, r.open.boxId))
      val dots = shown.take(MaxDots)
      val askLine = dots.groupBy(r => r.blocksLeft.getOrElse(0L) / Grid).toVector.sortBy(_._1).map { case (_, rs) =>
        val best = rs.maxBy(r => (r.yieldBps.get, r.open.boxId))
        Json.obj("blocks" -> best.blocksLeft, "bps" -> best.yieldBps, "askId" -> best.open.boxId)
      }.sortBy(j => (j \ "blocks").as[Long])
      val windows = s.book.orders.filter(o => o.record.market == m && window(o.record)).take(MaxDots).flatMap { o =>
        for { c <- borrowCurve(o.record); (lo, hi) <- orderWindow(o.record) } yield Json.obj("askId" -> o.boxId,
          "minBlocks" -> lo, "maxBlocks" -> hi, "capBps" -> c.maxBps,
          "points" -> c.points.map { case (y, d) => Json.obj("blocks" -> d, "bps" -> y) })
      }
      val matchableAsks = rows.filter(r => r.standing.ok && r.cover.forall(_ >= f.coverage))
      withAt(s, Json.obj("filters" -> filtersJson(f), "domain" -> Seq(0L, BlocksPerYear), "bidLine" -> bidLine,
        "askLine" -> askLine, "askDots" -> dots.map(r => Json.obj("askId" -> r.open.boxId, "kind" -> r.kind, "blocks" -> r.blocksLeft,
          "bps" -> r.yieldBps, "ok" -> r.standing.ok, "pending" -> r.open.pending, "borrowedByMe" -> r.borrowedByMe)),
        "windows" -> windows,
        "totals" -> Json.obj(
          "asks" -> Json.obj("matchable" -> matchableAsks.size, "count" -> rows.size, "cost" -> matchableAsks.map(_.cost).sum.toString),
          "offers" -> Json.obj("matchable" -> matchableOffers.size, "count" -> offers.size,
            "capital" -> matchableOffers.map(x => BigInt(x._1.record.capital)).sum.toString),
          "searched" -> Json.obj("asks" -> dots.size, "offers" -> bidders.size))))
    })
  }

  private def filtersJson(f: ZcFilters): JsObject =
    Json.obj("coverage" -> f.coverage, "kind" -> f.kind, "matchable" -> f.matchable, "grid" -> f.grid)

  // ─── 5. orderbook ──────────────────────────────────────────────────────────

  /**
   * The order book over blocks-left range [lo, hi], read at one anchor maturity: `to` in up-to mode, `around` in
   * around mode, `hi` for the whole book. A bid and an ask are only ever compared at the same maturity: each ask
   * carries the best bid at its own maturity (`bidAtBps`) and the gap to it (`spreadBps`), and the top-of-book
   * spread is the tightest of those gaps, with the maturity it occurs at. Asks and bids that share no maturity in
   * range give no spread rather than one made up across maturities. Each bid row reads its offer at the anchor,
   * with its lowest and highest yield in range beside it.
   */
  def orderbook(marketName: String, f: ZcFilters, to: Option[Long], around: Option[Long], band: Option[Long],
                includeOwn: Boolean = true): JsObject = {
    val s = snap()
    val m = offerMarket(marketName)
    val (lo, hi, anchor) = (to, around) match {
      case (Some(t), None) if t >= 720L => (720L, t, t)
      case (None, Some(a)) if a > 0L =>
        band.foreach(b => if (b < 0L) throw LithosBadRequest("band cannot be negative"))
        val b = band.getOrElse(math.max(720L, a / 10L))
        val hi = (BigInt(a) + b).min(BigInt(Long.MaxValue)).toLong
        (math.max(1L, a - b), hi, a)
      case (None, None) => (720L, BlocksPerYear, BlocksPerYear)
      case _ => throw LithosBadRequest("give either to (at least 720) or around, not both")
    }
    val hashes = ownHashes(includeOwn)
    val wf = hashes.hashCode
    s.derived.get(s"book:$m:$f:$lo:$hi:$anchor:$includeOwn:$wf", () => {
      val budget = new ZcBudget(readsPerRequest)
      val h = s.book.height.toLong
      val allBidders = cachedOfferRows(s, m, budget)
        .filter { case (o, st) => (!f.matchable || st.ok) && floorBps(o.record) <= f.coverage &&
          maxBlocks(o.record) >= lo && minBlocks(o.record) <= hi }
        .map { case (o, st) => (o, st, offerCurve(o.record)) }
      val bidders = allBidders.sortBy { case (o, _, _) => (o.record.terms(0), o.boxId) }.take(MaxCurveOffers)
      // Precompute/memoize best bid per distinct maturity so window spreads never rescan all bidders repeatedly.
      val bidCache = mutable.HashMap.empty[Long, Option[Long]]
      def bidAt(d: Long): Option[Long] = bidCache.getOrElseUpdate(d, bidders.iterator.collect {
        case (o, _, c) if d >= minBlocks(o.record) && d <= maxBlocks(o.record) => c.bpsAt(d)
      }.reduceOption(_ min _))
      val bidBlocks = bidders.iterator.flatMap { case (o, _, _) =>
        Iterator(minBlocks(o.record), maxBlocks(o.record)) ++ o.record.curve.iterator.map(_._2)
      }.filter(d => d >= lo && d <= hi).toVector.distinct.sorted.take(MaxSamples)
      bidBlocks.foreach(bidAt)

      val rows = loanAskRows(s, m, hashes, budget).filter(keep(_, f, None, None))
      val (windowRows, plainRows) = rows.partition(r => r.open.record match {
        case o: ZcOrder => window(o)
        case _ => false
      })
      val topWindows = windowRows.flatMap { r =>
        val o = r.open.record.asInstanceOf[ZcOrder]
        bestWindowQuote(o, h, lo, hi).map(q => (r, o, q))
      }.sortBy { case (r, _, (_, bps, _)) => (-bps, r.open.boxId) }.take(MaxDots)
      val pricedWindows = topWindows.map { case (r, o, (blocks, bps, cost)) =>
        val gap = bestWindowSpread(o, h, lo, hi, bidAt, bidBlocks)
        (Json.obj("boxId" -> r.open.boxId, "kind" -> r.kind, "bps" -> bps, "size" -> cost.toString, "blocks" -> blocks,
          "window" -> true, "ok" -> r.standing.ok, "reason" -> r.standing.reasons.headOption,
          "borrowedByMe" -> r.borrowedByMe, "bidAtBps" -> gap.map(_.bid), "spreadBps" -> gap.map(_.gap)), gap)
      }
      val pricedPlain = plainRows.flatMap { r =>
        r.blocksLeft.filter(b => b >= lo && b <= hi).map { b =>
          val bid = bidAt(b)
          val gap = for (x <- bid; y <- r.yieldBps) yield Gap(b, x, y)
          (Json.obj("boxId" -> r.open.boxId, "kind" -> r.kind, "bps" -> r.yieldBps, "size" -> r.cost.toString,
            "blocks" -> b, "window" -> false, "ok" -> r.standing.ok, "reason" -> r.standing.reasons.headOption,
            "borrowedByMe" -> r.borrowedByMe, "bidAtBps" -> bid, "spreadBps" -> gap.map(_.gap)), gap)
        }
      }
      val priced = pricedWindows ++ pricedPlain
      val asks = priced.map(_._1)
        .sortBy(j => (-(j \ "bps").asOpt[Long].getOrElse(Long.MinValue + 1), (j \ "boxId").as[String])).take(MaxBookRows)
      val tightest = priced.flatMap(_._2).sortBy(_.rank).headOption

      val bids = allBidders.map { case (o, st, c) =>
        val r = o.record
        val (a, b) = (math.max(lo, minBlocks(r)), math.min(hi, maxBlocks(r)))
        val ys = (Seq(a, b) ++ r.curve.map(_._2).filter(d => d >= a && d <= b)).map(c.bpsAt)
        val atY = c.bpsAt(math.min(b, math.max(a, anchor)))
        (atY, Json.obj("boxId" -> o.boxId, "bps" -> atY, "minBps" -> ys.min, "maxBps" -> ys.max,
          "size" -> r.capital.toString, "range" -> Seq(a, b), "ok" -> st.ok, "reason" -> st.reasons.headOption))
      }.sortBy { case (y, j) => (y, (j \ "boxId").as[String]) }.take(MaxBookRows).map(_._2)

      val anchorBid = bidAt(anchor)
      val bestAsk = asks.flatMap(j => (j \ "bps").asOpt[Long]).reduceOption(_ max _)
      val bestBid = anchorBid.orElse(bids.map(j => (j \ "bps").as[Long]).reduceOption(_ min _))
      withAt(s, Json.obj("filters" -> filtersJson(f), "range" -> Json.obj("from" -> lo, "to" -> hi),
        "anchorBlocks" -> anchor, "anchorBidBps" -> anchorBid, "asks" -> asks, "bids" -> bids,
        "bestAskBps" -> bestAsk, "bestBidBps" -> bestBid, "spreadBps" -> tightest.map(_.gap),
        "spreadBlocks" -> tightest.map(_.blocks), "spreadBidBps" -> tightest.map(_.bid),
        "spreadAskBps" -> tightest.map(_.ask)))
    })
  }

  /**
   * A window order's tightest same-maturity gap to the bid curve in blocks-left range [lo, hi]: the maturity where
   * the best bid most nearly meets (or falls under) what the order pays. Searches the window's ends, its curve's
   * breakpoints, the eligible offers' bounds and breakpoints (`bidBlocks`) and the grid.
   */
  private def bestWindowSpread(o: ZcOrder, h: Long, lo: Long, hi: Long, bidAt: Long => Option[Long],
                               bidBlocks: Seq[Long]): Option[Gap] =
    for {
      (wlo, whi) <- orderWindow(o)
      c <- borrowCurve(o)
      at = h + 1L
      from = math.max(h + wlo, at + lo)
      until = math.min(h + whi, at + hi)
      if from <= until
      best <- (Seq(from, until) ++ c.breakpoints.map(at + _) ++ bidBlocks.map(at + _) ++ gridBetween(from, until))
        .filter(x => x >= from && x <= until).distinct
        .flatMap { mat =>
          val blocks = mat - at
          for {
            bid <- bidAt(blocks)
            p <- resolvePrincipal(o, h, mat).toOption
            y <- ZcPricing.yieldBps(BigInt(o.repayment), BigInt(p), blocks)
          } yield Gap(blocks, bid, y)
        }.sortBy(_.rank).headOption
    } yield best

  /** A window order's best maturity in blocks-left range [lo, hi] for whoever fills it: the highest yield it pays. */
  private def bestWindowQuote(o: ZcOrder, h: Long, lo: Long, hi: Long): Option[(Long, Long, BigInt)] =
    for {
      (wlo, whi) <- orderWindow(o)
      c <- borrowCurve(o)
      at = h + 1L
      from = math.max(h + wlo, at + lo)
      until = math.min(h + whi, at + hi)
      if from <= until
      best <- (Seq(from, until) ++ c.breakpoints.map(at + _) ++ gridBetween(from, until)).filter(x => x >= from && x <= until)
        .distinct.flatMap(mat => resolvePrincipal(o, h, mat).toOption.map(p =>
          (mat - at, ZcPricing.yieldBps(BigInt(o.repayment), BigInt(p), mat - at).getOrElse(0L), BigInt(p))))
        .sortBy(x => (-x._2, x._1)).headOption
    } yield best

  // ─── 6. matches ────────────────────────────────────────────────────────────

  def matches(id: String, includeOwn: Boolean = true): JsObject = {
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val rec = s.view.record(id).getOrElse(throw LithosNotFound(s"$id is not an open ZC box"))
    rec._1 match {
      case o: ZcOffer =>
        val state = ZcOfferState.of(o)
        val sources = l.matcher.sources(o.market).take(ZcMatcher.MaxSources)
        val buys = l.matcher.candidates(state, sources)
        val run = s.run(o.market)
        val taken = run.taken.getOrElse(o.boxId, Vector.empty)
        val spent = taken.map(t => BigInt(t.price)).sum
        withAt(s, Json.obj("type" -> "offer", "offerId" -> o.boxId,
          "buys" -> buys.take(MaxMatchRows).map(mt => matchJson(s, l, mt, sourceKey = "askId")),
          "next" -> Json.obj("taken" -> taken.map(_.sourceId), "spent" -> spent.toString,
            "avgYieldBps" -> weightedYield(taken), "rounds" -> run.rounds),
          "searched" -> searchedJson(run.searched, sources.size)))
      case o: ZcOrder => askMatches(s, l, id, o.market, Right(ZcOrderSource(ZcOpen(o, rec._2))))
      case a: ZcAsk => askMatches(s, l, id, a.market, l.matcher.source(ZcOpen(a, rec._2)))
      case _ => throw LithosNotFound(s"$id is not an open offer, order or ask")
    }
  }

  /** The offers that would take an order or ask now, and which one zcs1's matching order gives it to. */
  private def askMatches(s: Snap, l: Lookups, id: String, market: ZcMarket, source: Either[String, ZcSource]): JsObject = {
    val offers = l.matcher.offerStates(market).take(ZcMatcher.MaxOffers)
    val takers = source.toOption.toVector.flatMap(src => offers.flatMap(st => l.matcher.evaluate(st, src).toOption))
    val run = s.run(market)
    withAt(s, Json.obj("type" -> "ask", "askId" -> id, "notMatchable" -> source.left.toOption,
      "offers" -> takers.take(MaxMatchRows).map(mt => Json.obj("offerId" -> mt.offerId, "units" -> mt.units.toString,
        "cost" -> mt.cost.toString, "yieldBps" -> mt.yieldBps, "requiredBps" -> mt.requiredBps)),
      "first" -> run.takenBy.get(id).map(_.offerId),
      "searched" -> searchedJson(run.searched, offers.size)))
  }

  private def borrowedAsset(s: Snap, l: Lookups, tokenId: String): Option[String] =
    s.book.bonds.get(tokenId)
      .orElse(s.book.shareVaults.get(tokenId).flatMap(v => s.book.bonds.get(v.record.bondAsset)))
      .filter(b => l.known.mine(b.record.borrowerHash))
      .map(_.record.asset)

  private def matchJson(s: Snap, l: Lookups, mt: ZcMatch, sourceKey: String): JsObject = {
    val rec = s.view.record(mt.sourceId).map(_._1)
    val coverNow = s.book.currentOracle.flatMap { or =>
      rec.flatMap {
        case o: ZcOrder => resolvePrincipal(o, s.book.height, mt.maturity).toOption
          .flatMap(p => cover(ZcBondTerms.prospect(o, s.book.height, mt.maturity, p), or.price))
        case a: ZcAsk => s.book.bonds.values.find(b => b.record.asset == a.token.tokenId || a.pricedAsset.contains(b.record.asset))
          .flatMap(b => cover(ZcBondTerms.of(b.record), or.price))
        case _ => None
      }.map(ratioBps)
    }
    val borrowed = rec.exists {
      case o: ZcOrder => l.known.mine(o.borrowerHash)
      case a: ZcAsk => borrowedAsset(s, l, a.token.tokenId).isDefined
      case _ => false
    }
    Json.obj(sourceKey -> mt.sourceId, "units" -> mt.units.toString, "cost" -> mt.cost.toString, "face" -> mt.face.toString,
      "yieldBps" -> mt.yieldBps, "requiredBps" -> mt.requiredBps, "maturity" -> mt.maturity, "coverBps" -> coverNow,
      "borrowedByMe" -> borrowed) ++ (if (rec.exists(sellsUnits(l, _))) Json.obj("kind" -> "units") else Json.obj())
  }

  private def weightedYield(ms: Seq[ZcMatch]): Option[Long] = {
    val total = ms.map(_.cost).sum
    if (total <= 0) None else Some((ms.map(mt => mt.cost * mt.yieldBps).sum / total).toLong)
  }

  private def searchedJson(sr: ZcSearched, here: Int): JsObject =
    Json.obj("offers" -> sr.offers, "offersSearched" -> sr.offersSearched, "sources" -> sr.sources,
      "sourcesSearched" -> sr.sourcesSearched, "candidates" -> here)

  // ─── 7. simulate ───────────────────────────────────────────────────────────

  /** What a draft would do against the book now. The draft joins a copy of the book, never the tracker's. */
  def simulate(body: JsValue): JsObject = {
    val s = snap()
    val l = new Lookups(s, Some(Set.empty))
    s.derived.get("sim:" + ZcDrafts.hash(body), () => withAt(s, ZcDrafts.simulate(body, l.matcher, l.json)))
  }

  // ─── 9. auctions ───────────────────────────────────────────────────────────

  def auctions(marketName: Option[String], includeOwn: Boolean = true, all: Boolean = false): JsObject = {
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val hidden = new Hidden(all)
    val m = marketName.map(market)
    val h = s.book.height.toLong
    val lots = s.book.lots.filter(o => m.forall(_ == o.record.market)).take(MaxPage).map { o =>
      val lot = o.record
      val Seq(opening, floor, start, end, expiry, refund) = lot.terms.take(6)
      val valid = lotValid(lot)
      val price = if (!valid) None else Some(BigInt(lotPrice(lot, h)))
      val borrowedBondIds = lot.box.assets.flatMap(a => borrowedAsset(s, l, a.tokenId)).distinct
      Json.obj("boxId" -> lot.boxId, "chainId" -> lot.boxId, "pending" -> o.pending, "mine" -> l.known.mine(lot.sellerHash),
        "borrowedByMe" -> borrowedBondIds.nonEmpty, "borrowedBondIds" -> borrowedBondIds,
        "sellerHash" -> lot.sellerHash, "market" -> lot.market.name, "items" -> l.json.tokens(lot.box.assets),
        "nanoErg" -> lot.box.value.toString, "opening" -> opening.toString, "floor" -> floor.toString, "start" -> start,
        "end" -> end, "expiry" -> expiry, "refundFeeNanoErg" -> refund.toString, "priceNow" -> price.map(_.toString),
        "valid" -> valid,
        "phase" -> (if (h + 1L >= expiry) "expired" else if (h < start) "before" else if (h < end) "falling" else "floor"))
    }
    val vaults = s.book.shareVaults.values.toVector.flatMap { o =>
      val v = o.record
      ZcPartSale.of(v).collect { case a: ZcVaultAuction if m.forall(_ == a.market) && (m.isDefined || hidden.shows(Some(a.market))) => o -> a }
    }.sortBy(_._1.boxId).take(MaxPage).map { case (o, a) =>
      val v = o.record
      // `length` is the blocks the price takes to halve
      val Seq(repayment, opening, floor, length, expiry, threshold, began) = v.auction.take(7)
      val price = a.all(h).map(p => BigInt(p.pay))
      val quote = if (excessAuction(v)) {
          val open = price.filter(_ => h + 1L < claimableFrom(v))
          Json.obj("priceRaw" -> open.map(_.toString), "done" -> open.isEmpty)
        } else {
          val target = price.map(_ + a.held)
          Json.obj("targetRaw" -> target.map(_.toString), "payRaw" -> price.map(_.toString),
            "bps" -> target.map(_ * 10000 / math.max(1L, repayment)), "done" -> (h >= claimableFrom(v)))
        }
      Json.obj("boxId" -> v.boxId, "shareTokenId" -> v.shareId, "bondId" -> v.bondAsset, "market" -> a.market.name,
        "type" -> (if (threshold == Long.MaxValue) "dutch" else "selective"), "state" -> v.state.map(_.toInt),
        "repayment" -> repayment.toString, "openingBps" -> opening, "floorBps" -> floor, "length" -> length,
        "expiry" -> expiry, "auctionStart" -> began, "currencyHeld" -> a.held.toString, "items" -> l.json.tokens(a.lot),
        "quote" -> quote, "sale" -> l.json.saleJson(a), "pending" -> o.pending)
    }
    // Defaulted loans' collateral, on sale out of the lenders' vaults. Anyone can make such a vault, so those of proven bonds come first
    val bonds = s.book.settlements.values.toVector.flatMap(o => o.record.sale.map(o -> _)).filter { case (_, t) =>
      m.forall(_ == t.market) && (m.isDefined || hidden.shows(Some(t.market))) }
      .sortBy { case (o, t) => (resolver.knownOrigin(o.record.asset).isEmpty, t.downAt, o.boxId) }.take(MaxPage)
      .flatMap { case (o, _) => l.json.bondJson(o.record.asset) }
    // Loans whose collateral anyone may put on sale now, for the fee reserve they carry. Nothing of them can be bought before that
    val due = s.book.bonds.values.toVector.filter(o => m.forall(_ == o.record.market) && l.json.startsSale(ZcBondTerms.of(o.record)) &&
      (m.isDefined || hidden.shows(Some(o.record.market))))
      .sortBy(o => (resolver.knownOrigin(o.record.asset).isEmpty, o.record.maturity, o.boxId)).take(MaxPage).flatMap(o => l.json.bondJson(o.record.asset))
    // A series' defaulted loans, whose slots anyone but their own pool's could imitate: only those of a proven pool are listed
    val positions = s.book.slots.values.flatten.toVector.filter(o => o.record.auctioning && m.forall(_ == o.record.market) &&
      ownPool(l, o.record).isDefined)
      .filter(_ => hidden.showsSeries()).sortBy(_.boxId).take(MaxPage).map(o => l.series.position(o.record) ++ Json.obj("pending" -> o.pending))
    withAt(s, Json.obj("lots" -> lots, "vaults" -> vaults, "bonds" -> bonds, "due" -> due) ++
      (if (all) Json.obj("positions" -> positions) else Json.obj()) ++ hidden.json)
  }

  // ─── series ────────────────────────────────────────────────────────────────

  /** The proven pool that owns `slot`. */
  private def ownPool(l: Lookups, slot: ZcSeriesSlot): Option[ZcSeriesPool] =
    l.matcher.unitPool(slot.unitId).filter(p => p.slotToken == slot.marker.tokenId)

  /**
   * GET /sigmafi/zc/series: every open series whose units a standard mint made, those worth most first. `unverified` counts the
   * pool boxes left out because their mint was not found, or not looked up yet.
   */
  def series(marketName: Option[String], cursor: Option[String], limit: Option[Int], includeOwn: Boolean = true): JsObject = {
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val m = marketName.map(offerMarket)
    val (proven, rest) = s.book.pools.values.toVector.filter(p => m.forall(_ == p.record.market))
      .partition(p => l.matcher.unprovenUnits(p.record).isEmpty)
    val price = s.book.currentOracle.fold(BigInt(0))(o => BigInt(o.price))
    def worth(p: ZcSeriesPool): BigInt = ZcSeriesMath.value(p, s.book.height) * (if (p.market.tokenId.isEmpty) BigInt(100) else price)
    withAt(s, paged(proven.sortBy(p => (-worth(p.record), p.record.unitId)), cursor, limit, (p: ZcOpen[ZcSeriesPool]) => p.pending)(
      l.series.record(_, detail = false)) ++ Json.obj("unverified" -> rest.size))
  }

  /** GET /sigmafi/zc/series/:id: one series by its unit token id, with every loan and resting order. */
  def seriesById(id0: String, includeOwn: Boolean = true): JsObject = {
    val id = hexId(id0)
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val pool = s.book.pools.getOrElse(id, throw LithosNotFound(s"no open series has units $id"))
    l.matcher.unprovenUnits(pool.record).foreach(why => throw LithosNotFound(why))
    withAt(s, Json.obj("series" -> l.series.record(pool, detail = true)))
  }

  // ─── 10. lookup ────────────────────────────────────────────────────────────

  def lookup(id0: String, includeOwn: Boolean = true, all: Boolean = false): JsObject = {
    val id = hexId(id0)
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val held = s.view.record(id).map(_._1).orElse(s.view.book.entry(id).map(_.record))
    if (held.exists(ofSeries) || s.book.pools.contains(id)) {
      if (!all) throw LithosNotFound(s"$id is part of a series pool: ask with markets=all")
      return seriesLookup(s, l, id, held)
    }
    if (!all && held.exists(sellsUnits(l, _)))
      throw LithosNotFound(s"$id sells units of a series pool: ask with markets=all")
    if (!all) s.view.record(id).map(_._1).orElse(s.view.book.entry(id).map(_.record))
      .fold(if (s.book.shareVaults.contains(id)) vaultMarket(s, l, s.book.shareVaults(id).record) else bondMarket(s, l, id))(marketOf(s, l, _))
      .filterNot(_.hasOracle)
      .foreach(m => throw LithosNotFound(s"$id is in the $m market, which no oracle prices: ask with markets=all"))
    def recordJson(r: ZcRecord, pending: Boolean): (String, JsObject) = r match {
      case o: ZcOrder => "order" -> l.json.orderJson(ZcOpen(o, pending))
      case a: ZcAsk => "ask" -> l.json.askJson(ZcOpen(a, pending))
      case o: ZcOffer => "offer" -> l.json.offerJson(ZcOpen(o, pending))
      case b: ZcBond => "bond" -> l.json.bondJson(b.asset).getOrElse(Json.obj("assetId" -> b.asset))
      case v: ZcSettlement => "bond" -> l.json.bondJson(v.asset).getOrElse(Json.obj("assetId" -> v.asset))
      case v: ZcShareVault => "shares" -> l.json.sharesJson(v.shareId).getOrElse(Json.obj("tokenId" -> v.shareId))
      case lot: ZcLot => "lot" -> Json.obj("boxId" -> lot.boxId)
      case r: ZcShareRequest => "mintRequest" -> Json.obj("boxId" -> r.boxId, "bondId" -> r.bondAsset,
        "terms" -> r.terms.map(_.toString), "mine" -> l.known.mine(r.ownerHash))
      case r: ZcWrapRequest => "wrapRequest" -> Json.obj("boxId" -> r.boxId, "token" -> r.wrapped.tokenId,
        "amount" -> r.wrapped.amount.toString, "mintFeeNanoErg" -> r.mintFee.toString, "mine" -> l.known.mine(r.ownerHash))
      case v: ZcWrapVault => "wrap" -> wrapJson(v)
      case r => throw LithosNotFound(s"${r.boxId} is part of a series pool")
    }
    def answer(kind: String, record: JsObject, current: Option[String], spentBy: Option[String],
               successor: Option[String], note: Option[String] = None): JsObject =
      withAt(s, Json.obj("type" -> kind, "record" -> record, "current" -> current, "spentBy" -> spentBy,
        "successorId" -> successor, "note" -> note))
    s.view.record(id) match {
      case Some((r, pending)) =>
        val (kind, json) = recordJson(r, pending)
        answer(kind, json, Some(r.boxId), s.view.spentBy(id), None)
      case None =>
        s.view.spentBy(id).flatMap(txId => s.view.book.entry(id).map(_ -> txId)) match {
          case Some((entry, spentTx)) =>
            val (kind, json) = recordJson(entry.record, pending = false)
            val pendingSucc = s.view.mempool.flatMap(_.pending.values.find { p =>
              p.txId == spentTx && (p.record match {
                case o: ZcOffer => o.predecessor.contains(id)
                case a: ZcAsk => a.predecessor.contains(id)
                case _ => false
              })
            }).map(_.record.boxId)
            answer(kind, json, pendingSucc, Some(spentTx), pendingSucc)
          case None =>
            if (s.book.bonds.contains(id) || s.book.settlements.contains(id))
              answer("bond", l.json.bondJson(id).get, s.book.bonds.get(id).orElse(s.book.settlements.get(id)).map(_.boxId), None, None)
            else if (s.book.shareVaults.contains(id))
              answer("shares", l.json.sharesJson(id).get, s.book.shareVaults.get(id).map(_.boxId), None, None)
            else if (s.book.wrapVaults.contains(id))
              answer("wrap", wrapJson(s.book.wrapVaults(id).record), s.book.wrapVaults.get(id).map(_.boxId), None, None)
            else followSpent(s, l, id, all, answer)
        }
    }
  }

  /** The box or units `id` of a series pool, as a lookup answers any other. */
  private def seriesLookup(s: Snap, l: Lookups, id: String, held: Option[ZcRecord]): JsObject = {
    def proven(p: ZcSeriesPool): JsObject = {
      l.matcher.unprovenUnits(p).foreach(why => throw LithosNotFound(why))
      l.series.record(ZcOpen(p, s.view.record(p.boxId).exists(_._2)), detail = true)
    }
    val (kind, record, current) = held match {
      case None => ("series", proven(s.book.pools(id).record), Some(s.book.pools(id).boxId))
      case Some(p: ZcSeriesPool) => ("series", proven(p), Some(p.boxId))
      case Some(x: ZcSeriesSlot) =>
        if (ownPool(l, x).isEmpty) throw LithosNotFound(s"$id does not carry the slot token of an open standard series")
        ("position", l.series.position(x), Some(id))
      case Some(i: ZcSeriesIntent) => ("seriesOrder", l.series.order(ZcOpen(i, s.view.record(id).exists(_._2))), Some(id))
      case Some(r) => ("seriesRequest", Json.obj("boxId" -> r.boxId, "contract" -> r.script.kind.name, "market" -> r.script.market.map(_.name),
        "mine" -> r.namedHash.exists(l.known.mine)), Some(id))
    }
    withAt(s, Json.obj("type" -> kind, "record" -> record, "current" -> current.filter(s.view.record(_).isDefined), "spentBy" -> s.view.spentBy(id),
      "successorId" -> JsNull, "note" -> JsNull))
  }

  /**
   * An id the book does not hold: read from the index, and when spent, followed forward through the transactions
   * that spent it to the box that continues it, at most [[MaxLookupHops]] hops within the request's reads.
   */
  private def followSpent(s: Snap, l: Lookups, id: String, all: Boolean,
                          answer: (String, JsObject, Option[String], Option[String], Option[String], Option[String]) => JsObject): JsObject = {
    val first = if (!l.budget.take()) throw LithosUnavailable("the lookup ran out of node reads")
      else Try(node().indexedBoxById(id).get).getOrElse(throw LithosUnavailable("the node's index could not be read"))
    val found = first.getOrElse(throw LithosNotFound(s"$id is not a ZC box, bond asset, share or receipt"))
    val record = ZcBoxes.read(found.box).getOrElse(throw LithosNotFound(s"$id is not a ZC box"))
    // A purchase of part of a sale makes a new box, which the bond's asset, the share token or the loan's terms still name
    val moved: Option[(String, JsObject, String)] = record match {
      case b: ZcBond => s.book.settlements.get(b.asset).flatMap(o => l.json.bondJson(b.asset).map(j => ("bond", j, o.boxId)))
      case v: ZcSettlement => s.book.settlements.get(v.asset).flatMap(o => l.json.bondJson(v.asset).map(j => ("bond", j, o.boxId)))
      case v: ZcShareVault => s.book.shareVaults.get(v.shareId).flatMap(o => l.json.sharesJson(v.shareId).map(j => ("shares", j, o.boxId)))
      case x: ZcSeriesSlot if all => s.book.positionAfter(x).filter(o => ownPool(l, o.record).isDefined)
        .map(o => ("position", l.series.position(o.record), o.boxId))
      case _ => None
    }
    if (found.spentTransactionId.isDefined) moved.foreach { case (kind, json, now) =>
      return answer(kind, json, Some(now), found.spentTransactionId, Some(now), Some("moved to a new box")) }
    if (ofSeries(record)) throw LithosNotFound(s"$id was part of a series pool and is spent, which lookups do not follow")
    val kind = record match {
      case _: ZcOrder => "order"; case _: ZcAsk => "ask"; case _: ZcOffer => "offer"; case _: ZcBond => "bond"
      case _: ZcLot => "lot"; case _: ZcShareRequest => "mintRequest"; case _: ZcWrapRequest => "wrapRequest"; case _ => "vault"
    }
    val base = Json.obj("boxId" -> id, "contract" -> record.script.kind.name, "txId" -> found.box.transactionId,
      "created" -> found.inclusionHeight, "spentTx" -> found.spentTransactionId)
    record match {
      case o: ZcOrder if found.spentTransactionId.isDefined && (s.book.bonds.contains(o.boxId) || s.book.settlements.contains(o.boxId)) =>
        answer("bond", l.json.bondJson(o.boxId).get, None, found.spentTransactionId, None, Some("filled"))
      case _ if found.spentTransactionId.isEmpty =>
        answer(kind, base, None, None, None, Some("unspent, but past the tracker's cap"))
      case _ =>
        var hops = 0
        var at = id
        var spending = found.spentTransactionId
        var successor = Option.empty[String]
        var current = Option.empty[String]
        while (spending.isDefined && hops < MaxLookupHops && l.budget.take()) {
          hops += 1
          val next = Try(node().indexedTransactionById(spending.get).get).toOption.flatten.flatMap { tx =>
            tx.outputs.find(o => ZcBoxes.read(o.box).exists {
              case x: ZcOffer => x.predecessor.contains(at)
              case x: ZcAsk => x.predecessor.contains(at)
              case _ => false
            })
          }
          next match {
            case Some(out) =>
              successor = successor.orElse(Some(out.boxId))
              at = out.boxId
              if (s.view.record(at).isDefined) { current = Some(at); spending = None }
              else spending = out.spentTransactionId
            case None => spending = None
          }
        }
        val note = if (current.isDefined) None else if (successor.isEmpty) Some("spent without a continuation: filled whole, " +
          "cancelled or refunded") else Some("the chain continues past what this lookup followed")
        answer(kind, base ++ current.flatMap(c => s.view.record(c)).map { case (r, p) => Json.obj("current" -> (r match {
          case o: ZcOffer => l.json.offerJson(ZcOpen(o, p)); case a: ZcAsk => l.json.askJson(ZcOpen(a, p))
          case other => Json.obj("boxId" -> other.boxId) })) }.getOrElse(Json.obj()), current, found.spentTransactionId,
          successor, note)
    }
  }

  private def wrapJson(v: ZcWrapVault): JsObject =
    Json.obj("receiptId" -> v.receiptId, "token" -> v.wrapped.tokenId, "amount" -> v.wrapped.amount.toString,
      "vaultBoxId" -> v.boxId, "state" -> "wrapped", "refreshFrom" -> (v.box.creationHeight + RefreshAge + 1L))

  // ─── 11. search ────────────────────────────────────────────────────────────

  def search(q0: String, includeOwn: Boolean = true, all: Boolean = false): JsObject = {
    val q = q0.trim.toLowerCase
    if (q.length < 6 || !q.forall(c => Character.digit(c, 16) >= 0)) throw LithosBadRequest("q needs at least 6 hex characters")
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val hits = mutable.LinkedHashMap.empty[String, JsObject]
    val hidden = new Hidden(all)
    def hit(id: String, kind: String, mk: Option[ZcMarket], title: String, status: => Option[String], y: => Option[Long],
            borrowed: => Boolean = false, of: => Option[ZcMarket] = None, units: => Boolean = false): Unit =
      if (hits.size < MaxSearchHits && id.startsWith(q) && !hits.contains(id) &&
        (if (units) hidden.showsSeries() else hidden.shows(mk.orElse(of))))
        hits(id) = Json.obj("id" -> id, "type" -> kind, "market" -> mk.map(_.name), "title" -> title, "status" -> status,
          "yieldBps" -> y, "borrowedByMe" -> borrowed)
    s.book.bonds.foreach { case (asset, b) => hit(asset, "bond", Some(b.record.market), "Bond", Some("live"), None,
      l.known.mine(b.record.borrowerHash)) }
    s.book.settlements.foreach { case (asset, v) => hit(asset, "bond", None, "Bond", Some(if (!v.record.liquidated) "repaid"
      else if (v.record.sale.isDefined) "onSale" else "liquidated"), None, of = bondMarket(s, l, asset)) }
    s.book.shareVaults.foreach { case (t, v) => hit(t, "shares", None, "Shares", None, None, borrowedAsset(s, l, t).isDefined,
      of = vaultMarket(s, l, v.record)) }
    s.book.wrapVaults.keys.foreach(t => hit(t, "wrap", None, "Wrap receipt", None, None))
    s.book.orders.foreach(o => hit(o.boxId, "order", Some(o.record.market), "Borrow order",
      Some(l.json.standing(o.record).status), l.json.orderQuote(o.record).map(_._2), l.known.mine(o.record.borrowerHash)))
    s.book.asks.filter(_.boxId.startsWith(q)).foreach(a => hit(a.boxId, "ask", Some(listedIn(s, l, a.record)), "Ask", Some(l.json.standing(a.record).status), None,
      borrowedAsset(s, l, a.record.token.tokenId).isDefined, units = sellsUnits(l, a.record)))
    s.book.offers.foreach(o => hit(o.boxId, "offer", Some(o.record.market), "Lend offer",
      Some(l.json.standing(o.record).status), Some(o.record.terms(0))))
    s.book.lots.foreach(o => hit(o.boxId, "lot", Some(o.record.market), "Lot auction", None, None,
      o.record.box.assets.exists(a => borrowedAsset(s, l, a.tokenId).isDefined)))
    s.book.pools.filterKeys(_.startsWith(q)).foreach { case (t, p) => if (l.matcher.unitPool(t).isDefined)
      hit(t, "series", Some(p.record.market), "Series pool", None, None, units = true) }
    withAt(s, Json.obj("q" -> q, "hits" -> hits.values.toSeq) ++ hidden.json)
  }

  // ─── 12. assets ────────────────────────────────────────────────────────────

  def assets(tokenIds: Seq[String], includeOwn: Boolean = true, all: Boolean = false): JsObject = {
    if (tokenIds.size > MaxAssets) throw LithosBadRequest(s"at most $MaxAssets token ids")
    val s = snap()
    val l = new Lookups(s, Some(ownHashes(includeOwn)))
    val hidden = new Hidden(all)
    withAt(s, Json.obj("tokens" -> tokensOf(l, s, tokenIds.map(hexId).distinct, hidden)) ++ hidden.json)
  }

  /**
   * TokenInfo for each id, read from chain proofs, never from names. Names come from the index within the budget, and
   * `flags` holds `name` for a proven token not named as zcs1 names its kind. A claim in a market left out of the
   * answer is a plain token there, with `hidden` naming the market and what the token is.
   */
  private def tokensOf(l: Lookups, s: Snap, ids: Seq[String], hidden: Hidden): JsObject = JsObject(ids.map { id =>
    val origin = l.origin(id)
    val info = if (l.budget.take()) Try(node().tokenById(id).get).toOption.flatten else None
    val mintedExists = s.book.bonds.contains(id) || s.book.settlements.contains(id) ||
      s.book.shareVaults.contains(id) || s.book.wrapVaults.contains(id) || s.book.pools.contains(id) || info.isDefined
    val claimed = if (!mintedExists) None else origin.flatMap(o => if (o.market.isDefined) o.market
      else o.held.flatMap(h => bondMarket(s, l, h.tokenId)))
    val proven = if (!mintedExists) "token" else origin.map(_.kind) match {
      case Some(ZcKind.Order) | Some(ZcKind.PricedOrder) => "bondUnit"
      case Some(ZcKind.FractionalMint) | Some(ZcKind.DutchAuctionMint) => "shares"
      case Some(ZcKind.WrapMint) => "wrapReceipt"
      case _ => "token"
    }
    // Units of an open series its mint proves. A series that ended leaves none, so nothing else is one
    val units = l.matcher.unitPool(id)
    val left = if (units.isDefined) units.map(_.market).filter(_ => !hidden.showsSeries()) else claimed.filter(_ => !hidden.shows(claimed))
    val proof = if (units.isDefined) "seriesUnit" else proven
    val kind = if (left.isDefined) "token" else proof
    id -> (Json.obj("id" -> id, "name" -> info.map(_.name), "decimals" -> info.map(_.decimals),
      "verified" -> (kind != "token"), "kind" -> kind,
      "flags" -> (for (o <- origin.toSeq if kind != "token"; t <- info
        if !ZcMetadata.standardName(o.kind, id, o.held.map(_.tokenId), t.name)) yield "name"),
      "bond" -> (if (kind == "bondUnit") l.json.bondJson(id) else None),
      "shares" -> (if (kind == "shares") l.json.sharesJson(id) else None),
      "wrap" -> (if (kind == "wrapReceipt") s.book.wrapVaults.get(id).map(v => wrapJson(v.record))
        .orElse(origin.flatMap(_.held).map(t => Json.obj("token" -> t.tokenId, "amount" -> t.amount.toString,
          "state" -> "requested"))) else None),
      "provision" -> JsNull, "displayPrice" -> JsNull) ++
      (if (kind == "seriesUnit") Json.obj("series" -> l.series.record(s.book.pools(id), detail = false)) else Json.obj()) ++
      left.fold(Json.obj())(m => Json.obj("hidden" -> Json.obj("market" -> m.name, "kind" -> proof))))
  })

  // ─── 13. portfolio ─────────────────────────────────────────────────────────

  def portfolio(all: Boolean = false): JsObject = {
    val s = snap()
    val l = new Lookups(s)
    val hidden = new Hidden(all)
    val hashes = Try(walletHashes()).getOrElse(throw LithosUnavailable("the node wallet is not readable"))
    val (nanoErg, held) = Try(walletBalance()).getOrElse(throw LithosUnavailable("the node wallet's balance is not readable"))
    val h = s.book.height.toLong
    val ledger = history.map(hs => Try(hs.ledger()).getOrElse(ZcLedger(Map.empty, Map.empty, "unavailable")))
    val lending = held.flatMap { t =>
      val origin = l.origin(t.tokenId)
      val cost = ledger.flatMap(_.costs.get(t.tokenId))
      origin.map(_.kind) match {
        case Some(ZcKind.Order) | Some(ZcKind.PricedOrder) if hidden.shows(bondMarket(s, l, t.tokenId)) =>
          Some(position(s, l, hashes, t, t.tokenId, 1L, None, cost))
        case Some(ZcKind.FractionalMint) | Some(ZcKind.DutchAuctionMint) =>
          s.book.shareVaults.get(t.tokenId).filter(v => hidden.shows(vaultMarket(s, l, v.record))).map(v => position(s, l, hashes, t, v.record.bondAsset, v.record.shares, Some(v.record), cost))
        // A loan made by clients up to 1.1.1: its order proves nothing here, and its vault still pays out
        case None if s.book.settlements.get(t.tokenId).exists(_.record.script.earlier) => Some(position(s, l, hashes, t, t.tokenId, 1L, None, cost))
        case _ => None
      }
    }
    val unrealized = lending.flatMap(p => for {
      m <- (p \ "bond" \ "market").asOpt[String]
      pnl <- (p \ "mark" \ "pnl").asOpt[String]
    } yield m -> BigInt(pnl)).groupBy(_._1).map { case (m, xs) => m -> xs.map(_._2).sum.toString }
    val borrowing = s.book.bonds.values.toVector.filter(b => hashes.contains(b.record.borrowerHash))
      .filter(b => hidden.shows(Some(b.record.market))).sortBy(_.record.maturity)
      .map { b =>
        val r = b.record
        val due = h >= r.maturity || confirmedBelow(s, ZcBondTerms.of(r))
        val holdsUnit = held.exists(t => t.tokenId == r.asset && t.amount >= 1L)
        Json.obj("bond" -> l.json.bondJson(r.asset), "status" -> (if (due) "liquidatable" else "live"),
          "holdsUnit" -> holdsUnit,
          "actions" -> Seq(
            action("repay", h + 1L < r.maturity, if (h + 1L >= r.maturity) Some("the bond has reached maturity") else None),
            action("recollateralize", h + 1L < r.maturity && h >= r.box.creationHeight + RecollateralizeWait,
              Some(if (h + 1L >= r.maturity) "the bond has reached maturity" else s"opens at #${r.box.creationHeight + RecollateralizeWait}")),
            action("extinguish", holdsUnit, Some("buy or hold the circulating bond unit first")),
            action("buyCollateral", enabled = false, Some("the collateral is not on sale"))))
      }
    // This wallet's own defaulted loans. Buying what ends the sale brings all the collateral back
    val borrowedOnSale = s.book.settlements.values.toVector.flatMap(o => o.record.sale.map(o -> _)).filter { case (_, t) => hashes.contains(t.borrowerHash) }
      .filter { case (_, t) => hidden.shows(Some(t.market)) }.sortBy { case (o, t) => (t.downAt, o.boxId) }.take(MaxPage)
      .flatMap { case (o, t) => l.json.bondJson(o.record.asset).map(j => Json.obj("bond" -> j, "status" -> "onSale", "actions" -> Seq(
        action("buyCollateral", ZcLoanSale(o.record, t).open(h), Some("the collateral is not on sale"))))) }
    val named = s.book.view.open.filter { case (r, _) => r.namedHash.exists(hashes.contains) }
      .filter { case (r, _) => !listsOpen(r) || (if (sellsUnits(l, r) || ofSeries(r)) hidden.showsSeries() else hidden.shows(marketOf(s, l, r))) }.toVector
    // This wallet's units of open series, at what they are worth now, which counts every loan in full
    val seriesHeld = held.flatMap(t => l.matcher.unitPool(t.tokenId).filter(_ => hidden.showsSeries()).map { p =>
      val worth = ZcSeriesMath.worth(p, t.amount, h)
      val paid = ledger.flatMap(_.costs.get(t.tokenId)).filter(c => c.units >= t.amount && c.units > 0L).map(c => c.paid * t.amount / c.units)
      Json.obj("series" -> l.series.record(s.book.pools(t.tokenId), detail = false), "units" -> t.amount.toString, "worth" -> worth.toString,
        "pnl" -> paid.map(c => (worth - c).toString), "actions" -> Seq(
          action("redeem", h >= p.terms.maturity, Some(s"redemptions open at height ${p.terms.maturity}")),
          action("sell", h + 1L < p.terms.maturity, Some("the series has matured: redeem the units"))))
    })
    def openOf[A](pick: PartialFunction[(ZcRecord, Boolean), JsObject]): Seq[JsObject] = named.collect(pick)
    val open = Json.obj(
      "orders" -> openOf { case (o: ZcOrder, p) => l.json.orderJson(ZcOpen(o, p)) },
      "asks" -> openOf { case (a: ZcAsk, p) => l.json.askJson(ZcOpen(a, p)) },
      "offers" -> openOf { case (o: ZcOffer, p) => l.json.offerJson(ZcOpen(o, p)) },
      "lots" -> openOf { case (o: ZcLot, p) => Json.obj("boxId" -> o.boxId, "pending" -> p) },
      "mintRequests" -> openOf { case (o: ZcShareRequest, p) => Json.obj("boxId" -> o.boxId, "bondId" -> o.bondAsset, "pending" -> p) },
      "wrapRequests" -> openOf { case (o: ZcWrapRequest, p) => Json.obj("boxId" -> o.boxId, "token" -> o.wrapped.tokenId, "pending" -> p) }) ++
      (if (all) Json.obj("seriesOrders" -> openOf { case (o: ZcSeriesIntent, p) => l.series.order(ZcOpen(o, p)) }) else Json.obj())
    val wraps = held.flatMap(t => s.book.wrapVaults.get(t.tokenId).map(v => wrapJson(v.record) ++ Json.obj("inWallet" -> true)))
    val attention = borrowedOnSale.size + borrowing.count(j => (j \ "status").as[String] != "live" ||
      (j \ "bond" \ "maturity").asOpt[Long].exists(_ - h <= AttentionBlocks) ||
      (j \ "bond" \ "coverBps").asOpt[Long].exists(_ < AttentionCoverBps))
    withAt(s, Json.obj(
      "wallet" -> Json.obj("nanoErg" -> nanoErg.toString, "tokens" -> held.map(t => Json.obj("tokenId" -> t.tokenId,
        "amount" -> t.amount.toString, "kind" -> l.origin(t.tokenId).filter(o => all || heldMarket(s, l, o).forall(_.hasOracle))
          .fold("token")(o => kindName(o.kind))))),
      "lending" -> lending, "borrowing" -> borrowing, "borrowedOnSale" -> borrowedOnSale, "open" -> open, "wraps" -> wraps,
      "attention" -> Json.obj("borrowing" -> attention),
      "unrealized" -> unrealized,
      "realized" -> ledger.fold(Map.empty[String, String])(_.realized.collect {
        case (m, v) if all || ZcMarket.named(m).forall(_.hasOracle) => m -> v.toString }),
      "history" -> ledger.fold("off")(_.status)) ++ (if (all) Json.obj("series" -> seriesHeld) else Json.obj()) ++ hidden.json)
  }

  /** Whether the portfolio's open boxes list `r`. */
  private def listsOpen(r: ZcRecord): Boolean = r match {
    case _: ZcOrder | _: ZcAsk | _: ZcOffer | _: ZcLot | _: ZcShareRequest | _: ZcWrapRequest | _: ZcSeriesIntent => true
    case _ => false
  }

  private def heldMarket(s: Snap, l: Lookups, o: ZcOrigin): Option[ZcMarket] =
    o.market.orElse(if (o.kind == ZcKind.FractionalMint) o.held.flatMap(h => bondMarket(s, l, h.tokenId)) else None)

  /** What `b`'s rule allows in a transaction sent now. */
  private def due(s: Snap, b: ZcBond): Either[String, ZcLiquidation] =
    liquidationFor(ZcBondTerms.of(b), s.book.height, s.book.height + 1L, s.book.oracle).map(_._1)


  /**
   * GET /sigmafi/zc/activity: this wallet's ZC events, newest first, `limit` a page. The first page leads with what the
   * mempool holds: boxes naming this wallet that are unconfirmed, and confirmed ones an unconfirmed transaction spends.
   */
  def activity(cursor: Option[String], limit: Option[Int], all: Boolean = false): JsObject = {
    val hs = history.getOrElse(throw LithosUnavailable("wallet history is not available"))
    val s = snap()
    val hashes = Try(walletHashes()).getOrElse(throw LithosUnavailable("the node wallet is not readable"))
    val size = limit.getOrElse(DefaultPage)
    if (size < 1 || size > MaxPage) throw LithosBadRequest(s"limit must be 1 to $MaxPage")
    val offset = cursor.map(c => Try(c.toInt).toOption.filter(_ >= 0)
      .getOrElse(throw LithosBadRequest("cursor must be the next value of an earlier page"))).getOrElse(0)
    val hidden = new Hidden(all)
    def shows(r: ZcRecord): Boolean = if (ofSeries(r)) hidden.showsSeries() else hidden.shows(r.script.market)
    def pendingJson(txId: String, kind: String, r: ZcRecord): JsObject = Json.obj("id" -> s"$txId:${r.boxId}",
      "height" -> JsNull, "txId" -> txId, "type" -> kind, "status" -> "pending",
      "refs" -> Json.obj("boxId" -> r.boxId, "contract" -> r.script.kind.name), "amounts" -> Json.obj())
    val pending = if (offset > 0) Seq.empty else s.view.mempool.toSeq.flatMap { mp =>
      mp.pending.values.toSeq.filter(p => p.record.namedHash.exists(hashes) && shows(p.record))
        .sortBy(_.record.boxId).map(p => pendingJson(p.txId, "posted", p.record)) ++
        hashes.toSeq.flatMap(s.view.book.namedBy).sortBy(_.boxId)
          .flatMap(e => mp.spentBy.get(e.boxId).filter(_ => shows(e.record))
            .map(tx => pendingJson(tx, "spending", e.record)))
    }
    val confirmed = hs.all().filter(e => if (e.refs.contains("seriesId")) hidden.showsSeries() else hidden.shows(e.market))
    val page = confirmed.slice(offset, offset + size)
    withAt(s, Json.obj("status" -> hs.status, "items" -> (pending ++ page.map(e => ZcHistory.json(e, "confirmed"))),
      "next" -> (if (offset + size < confirmed.size) Some((offset + size).toString) else None)) ++ hidden.json)
  }

  private def kindName(k: ZcKind): String = k match {
    case ZcKind.Order | ZcKind.PricedOrder => "bondUnit"
    case ZcKind.WrapMint => "wrapReceipt"
    case ZcKind.SeriesMint => "token"
    case _ => "shares"
  }

  private def confirmedBelow(s: Snap, b: ZcBondTerms): Boolean =
    s.book.currentOracle.exists(o => fresh(o, b.payload.lift(1).getOrElse(0L), s.book.height) && belowOwnRatio(b, o.price))

  private def action(name: String, enabled: Boolean, reason: Option[String]): JsObject =
    Json.obj("name" -> name, "enabled" -> enabled, "reason" -> (if (enabled) None else reason))

  /**
   * One lending position: `units` of a token that is `whole` units of bond `asset`, marked at the best bid for the
   * maturity left (basis `bid`), at its accrued value when no bid prices it (`accrual`), or at its settlement.
   */
  private def position(s: Snap, l: Lookups, hashes: Set[String], t: NodeAsset, asset: String, whole: Long,
                       vault: Option[ZcShareVault], cost: Option[ZcCost]): JsObject = {
    // the cost of the units held, when history recorded at least as many
    val paid = cost.filter(c => c.units >= t.amount && c.units > 0L).map(c => c.paid * t.amount / c.units)
    def pnl(value: BigInt): JsValue = paid.fold[JsValue](JsNull)(p => JsString((value - p).toString))
    val h = s.book.height.toLong
    val live = s.book.bonds.get(asset).map(_.record)
    val settled = s.book.settlements.get(asset).map(_.record)
    val borrowedByMe = live.exists(b => hashes.contains(b.borrowerHash))
    val canUnfrac = vault.exists(v => v.holding && t.amount >= v.outstanding)
    val status = (live, settled, vault) match {
      case (Some(b), _, _) if h >= b.maturity => "maturedUnpaid"
      case (Some(_), _, _) => "live"
      // The loan's own sale comes before anyone who holds a claim collects
      case (None, Some(st), v) if v.forall(_.holding) && !st.collectable(h) => "onSale"
      case (None, Some(_), Some(v)) if v.holding => "pullNeeded"
      case (None, _, Some(v)) if auctionOpen(v) && h < claimableFrom(v) => "auction"
      case (None, Some(st), None) => if (!st.liquidated) "repaid" else if (st.state == ZcVaultState.Plain) "liquidated" else "atDebt"
      case _ => "claimable"
    }
    val sale = settled.filter(_ => vault.forall(_.holding)).flatMap(st => st.sale.map(ZcLoanSale(st, _)))
    val mark = live.map { b =>
      val left = b.maturity - (h + 1L)
      val entryTerm = cost.map(c => b.maturity - c.height).filter(_ > 0L).getOrElse(left)
      val face = BigInt(b.repayment) * t.amount / whole
      val cover = l.json.coverBps(ZcBondTerms.of(b))
      val bid = s.book.offers.iterator.map(_.record).filter(o => o.market == b.market && left >= minBlocks(o) &&
        left <= maxBlocks(o) && cover.forall(_ >= floorBps(o)) && height(o, h) &&
        (whole == 1L || buysShares(o)) && l.json.standing(o).ok)
        .map(o => offerCurve(o).bpsAt(left)).filter(_ >= 0L)
        .reduceOption(_ min _)
      bid match {
        case Some(bps) if left > 0L && Year + BigInt(bps) * left > 0 =>
          val value = face * Year / (Year + BigInt(bps) * left)
          Json.obj("basis" -> "bid", "bidBps" -> bps, "value" -> value.toString, "atMaturity" -> face.toString,
            "pnl" -> pnl(value), "entryBps" -> paid.flatMap(p => yieldBps(face, p, entryTerm)))
        case _ =>
          val span = math.max(b.maturity - b.start, 1L)
          val principal = BigInt(if (b.market.tokenId.isEmpty) b.terms(1) else b.principalTokens.headOption.fold(0L)(_.amount)) *
            t.amount / whole
          val accrued = principal + (face - principal) * math.min(math.max(h - b.start, 0L), span) / span
          Json.obj("basis" -> "accrual", "value" -> accrued.toString, "atMaturity" -> face.toString, "pnl" -> pnl(accrued),
            "entryBps" -> paid.flatMap(p => yieldBps(face, p, entryTerm)))
      }
    }.orElse(settled.map { st =>
      val m = st.sale.map(_.market).orElse(l.origin(asset).flatMap(_.market))
        .orElse(st.proceeds.flatMap(t => ZcMarket.of(Some(t.tokenId))).headOption).getOrElse(ZcMarket.Erg)
      def held(id: String) = BigInt(st.proceeds.filter(_.tokenId == id).map(_.amount).sum)
      val sigUsd = held(ZcContracts.SigUsdId)
      // Its own currency, and a default's SigUSD or ERG beside it at the oracle price, past the box minimum it keeps
      val beside = s.book.currentOracle.map(_.price).filter(p => p > 0L && m.hasOracle).fold(BigInt(0))(p =>
        if (m.tokenId.isEmpty) sigUsd * p / 100 else (BigInt(st.box.value) - ZcBoxes.MinBox).max(BigInt(0)) * 100 / p)
      // A sale raises the debt for the lender and no more
      val all = m.tokenId.fold(BigInt(st.box.value))(held) + beside
      val value = st.sale.fold(all)(s => all.min(BigInt(s.debt))) * t.amount / whole
      Json.obj("basis" -> "settled", "nanoErg" -> st.box.value.toString, "tokens" -> l.json.tokens(st.proceeds),
        "value" -> value.toString, "pnl" -> pnl(value))
    })
    Json.obj("tokenId" -> t.tokenId, "kind" -> (if (whole > 1L) "shares" else "bondUnit"), "units" -> t.amount.toString,
      "borrowedByMe" -> borrowedByMe,
      "bond" -> l.json.bondJson(asset), "shares" -> vault.flatMap(v => l.json.sharesJson(v.shareId)), "status" -> status,
      "cost" -> (for (c <- cost; p <- paid) yield Json.obj("paid" -> p.toString, "height" -> c.height, "txId" -> c.txId,
        "viaOffer" -> c.viaOffer)),
      "mark" -> mark,
      "actions" -> Seq(
        action("sell", live.isDefined, Some("the bond is not live")),
        action("claim", Set("claimable", "repaid", "liquidated", "atDebt")(status) || canUnfrac, Some(settled.filter(_ => status == "onSale")
          .flatMap(_.collectableFrom).fold("not settled")(from => s"the collateral is on sale; it can be collected from height $from at the latest"))),
        action("pull", status == "pullNeeded", Some(if (status == "onSale") "the collateral is on sale" else "nothing to pull")),
        action("liquidate", live.exists(b => due(s, b).isRight), Some("not due")),
        action("buyCollateral", sale.exists(_.open(h)), Some("the collateral is not on sale")),
        action("extinguish", borrowedByMe && whole == 1L && live.isDefined, Some(
          if (!borrowedByMe) "not your borrowed bond"
          else if (whole > 1L) "final-claim all shares first to recover the bond unit"
          else "the bond is not live"))))
  }

  private def height(o: ZcOffer, h: Long): Boolean = h + 1L < o.expiry

  private def hexId(id: String): String = {
    val x = id.trim.toLowerCase
    if (x.length != 64 || !x.forall(c => Character.digit(c, 16) >= 0)) throw LithosBadRequest(s"$id is not a 64-character hex id")
    x
  }
}

object ZcReads {

  /** One ask row: its record, and what sorting and filtering read from it. Immutable so it can be cached per snapshot. */
  private[zc] final case class AskRow(open: ZcOpen[_ <: ZcRecord], yieldBps: Option[Long],
                                      blocksLeft: Option[Long], cost: BigInt, cover: Option[Long], kind: String,
                                      standing: ZcStanding, grid: Boolean, borrowedByMe: Boolean)

  /**
   * A bid and an ask read at the same maturity, `blocks` left: `gap` is bid minus ask, so zero or less means the ask
   * pays at least what the bid curve asks there. Ranked tightest first, then the higher ask, then the shorter maturity.
   */
  private[zc] final case class Gap(blocks: Long, bid: Long, ask: Long) {
    def gap: Long = bid - ask
    def rank: (Long, Long, Long) = (gap, -ask, blocks)
  }

  /** Node reads one request may make for origins, scripts, chains and names. */
  final val ReadsPerRequest = 16

  /** Node reads a background pass makes per snapshot to fill in what the tracker did not see. */
  final val WarmReads = 64

  final val DefaultPage = 50
  final val MaxPage = 200
  final val MaxPendingRows = 50
  final val MaxCurveOffers = 200
  final val MaxDots = 500
  final val MaxBookRows = 100
  final val MaxMatchRows = 50
  final val MaxSamples = 400
  final val SampleStep = 1800L
  final val MaxSearchHits = 20
  final val MaxAssets = 50
  final val MaxLookupHops = 8
  final val CacheEntries = 256
  final val AttentionBlocks = 2160L
  final val AttentionCoverBps = 12500L

  /** The fee of an order resting for a series, and how long past maturity a redemption rests, when the request names none. */
  final val SeriesOrderFee = 5000000L
  final val SeriesOrderBlocks = 5040L
  /**
   * Blocks a deposit resting for a series lives when the request names no expiry, about an hour, and the most it may. Any batcher
   * may fill it before a loss is swept, at a price that still counts the loan in full.
   */
  final val SeriesDepositBlocks = 30L
  final val MaxSeriesDepositBlocks = 60L

  /** The zcs1 defaults table, so the UI hardcodes none of it. */
  val Defaults: JsObject = Json.obj(
    "minerFeeNanoErg" -> "1000000", "gridBlocks" -> Grid, "blocksPerYear" -> BlocksPerYear,
    "orderExpiryBlocks" -> 5040, "orderExpiryFeeNanoErg" -> "5000000", "orderOracleAge" -> 60, "offerOracleAge" -> 30,
    "offerMinBlocks" -> 1, "offerMaxBlocks" -> BlocksPerYear, "offerExpiryBlocks" -> 5040, "askExpiryBlocks" -> 5040,
    "batcherFeeNanoErg" -> "5000000", "tokenOfferMinFillBps" -> 100, "tokenOfferRewardBudgetNanoErg" -> "200000000",
    "reserveNanoErg" -> "50000000", "mintFeeNanoErg" -> "5000000", "pullFeeNanoErg" -> "5000000",
    "seriesOrderFeeNanoErg" -> SeriesOrderFee.toString, "seriesOrderExpiryBlocks" -> SeriesOrderBlocks,
    "seriesDepositExpiryBlocks" -> SeriesDepositBlocks, "seriesDepositMaxExpiryBlocks" -> MaxSeriesDepositBlocks,
    "askRefundFeeNanoErg" -> "2000000", "tokenOfferErgFundingNanoErg" -> "500000000", "askMinFill" -> "1",
    "offerMinPrice" -> "1", "fillGuard" -> "on at the order's own ratio", "saleGuardOracleAge" -> 30,
    "shareCount" -> ShareCount.toString, "shareDecimals" -> 6, "shareVault" -> "selective", "selectiveThreshold" -> "100",
    "auctionOpeningBps" -> ZcDrafts.DefaultAuctionOpening, "auctionFloorBps" -> ZcDrafts.DefaultAuctionFloor,
    "auctionLength" -> ZcDrafts.DefaultAuctionLength, "auctionExpiry" -> ZcDrafts.DefaultAuctionExpiry,
    "offerMaxAuctionExpiry" -> 0, "lotFallBlocks" -> 720,
    "lotHoldBlocks" -> 2160, "lotRefundFeeNanoErg" -> "2000000", "wrapMintFeeNanoErg" -> "5000000",
    "wrapRefreshReserveNanoErg" -> "30000000", "refreshAgeBlocks" -> RefreshAge, "refreshBountyNanoErg" -> RefreshBounty.toString,
    "quoteBlocks" -> QuoteBlocks, "minBatchingFeeNanoErg" -> MinBatchingFee.toString,
    "defaultChargeBps" -> ChargeBps, "reserveLimitBps" -> ReserveLimitBps, "saleStartBps" -> ZcSalePricing.MinStart,
    "saleMaxStartBps" -> ZcSalePricing.MaxStart, "saleHalvingBlocks" -> ZcSalePricing.Halving,
    "saleSmallestPart" -> ZcSalePricing.SmallestPart, "saleWhole" -> ZcSalePricing.Whole, "maxRatioBps" -> MaxRatioBps,
    "sigUsdSuggestedRatioBps" -> SigUsdComfortBps,
    "tokenCollateralSuggestedNanoErg" -> transactions.engine.execution.ZcWriteExecution.SuggestedErg.toString,
    "maxCollateralTokens" -> ZcSizing.MaxCollateralTokens)

  /** The reads' own daemon thread for background lookups, so a slow node never holds a request or an actor. */
  def ownThread(): ExecutionContext = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor { (r: Runnable) =>
    val t = new Thread(r, "zc-reads")
    t.setDaemon(true)
    t
  })
}

/** A bounded least-recently-used cache, coalescing concurrent misses per key. */
final class Lru[K, V](max: Int) {
  private val map = new java.util.LinkedHashMap[K, V](16, 0.75f, true) {
    override def removeEldestEntry(e: java.util.Map.Entry[K, V]): Boolean = size() > max
  }
  private val inFlight = new ConcurrentHashMap[K, java.util.concurrent.CompletableFuture[V]]()

  def get(key: K, compute: () => V): V = getIf(key, () => (compute(), true))

  /** Computes `key`, coalescing concurrent misses, and stores the result only when `compute()` flags it cacheable. */
  def getIf(key: K, compute: () => (V, Boolean)): V = {
    val hit = map.synchronized(Option(map.get(key)))
    hit.getOrElse {
      val mine = new java.util.concurrent.CompletableFuture[V]()
      val existing = inFlight.putIfAbsent(key, mine)
      if (existing != null) {
        try existing.get()
        catch {
          case e: java.util.concurrent.ExecutionException if e.getCause != null => throw e.getCause
        }
      } else {
        try {
          val recheck = map.synchronized(Option(map.get(key)))
          val v = recheck.getOrElse {
            val (computed, cacheable) = compute()
            if (cacheable) map.synchronized(map.put(key, computed))
            computed
          }
          mine.complete(v)
          v
        } catch {
          case ex: Throwable =>
            mine.completeExceptionally(ex)
            throw ex
        } finally inFlight.remove(key, mine)
      }
    }
  }
  def size: Int = map.synchronized(map.size())
}
