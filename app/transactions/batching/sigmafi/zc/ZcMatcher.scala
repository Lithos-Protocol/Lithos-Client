package transactions.batching.sigmafi.zc

import sigmafi.zc.{ZcKind, ZcMarket}

/** An open box and whether its creating transaction is still in the mempool. */
final case class ZcOpen[A <: ZcRecord](record: A, pending: Boolean) {
  def boxId: String = record.boxId
}

/**
 * One tracker snapshot sorted for the market reads: every open box by kind, the state box of each bond asset, share,
 * receipt and series unit, each series' slots by its slot token, the orders resting for series, and the oracle. `currentOracle` is the box a trade
 * reads: the one pending refresh's successor (`oraclePending`), else the confirmed box. `oracle` is the same, but None while competing refreshes spend the
 * confirmed box (`refreshPending`), since nothing can tell which of them will confirm.
 */
final case class ZcMarketBook(view: ZcView, orders: Vector[ZcOpen[ZcOrder]], asks: Vector[ZcOpen[ZcAsk]],
                              offers: Vector[ZcOpen[ZcOffer]], lots: Vector[ZcOpen[ZcLot]],
                              shareRequests: Vector[ZcOpen[ZcShareRequest]], wrapRequests: Vector[ZcOpen[ZcWrapRequest]],
                              bonds: Map[String, ZcOpen[ZcBond]], settlements: Map[String, ZcOpen[ZcSettlement]],
                              shareVaults: Map[String, ZcOpen[ZcShareVault]], wrapVaults: Map[String, ZcOpen[ZcWrapVault]],
                              pools: Map[String, ZcOpen[ZcSeriesPool]],
                              slots: Map[String, Vector[ZcOpen[ZcSeriesSlot]]],
                              seriesRequests: Vector[ZcOpen[ZcSeriesRequest]], seriesOrders: Vector[ZcOpen[ZcSeriesIntent]],
                              protectedOrders: Vector[ZcOpen[ZcSeriesProtected]]) {
  /**
   * Where the loan `was` held is now, when `was` is spent: the only position of its series on the same terms. A purchase of part of
   * its collateral makes a new box and changes nothing else about it.
   */
  def positionAfter(was: ZcSeriesSlot): Option[ZcOpen[ZcSeriesSlot]] = slots.getOrElse(was.marker.tokenId, Vector.empty)
    .filter(o => o.record.terms == was.terms && o.record.borrowerHash == was.borrowerHash && o.record.unitId == was.unitId) match {
      case Vector(only) => Some(only)
      case _ => None
    }

  def height: Int = view.book.height
  def revision: Long = view.revision
  def currentOracle: Option[ZcOracle] = view.oracle
  def oraclePending: Boolean = view.pendingOracle.isDefined
  def refreshPending: Boolean = view.refreshPending
  def oracle: Option[ZcOracle] = if (refreshPending) None else currentOracle
}

object ZcMarketBook {

  /** `view` sorted once. A token two boxes claim as its state box has none, as in the book. */
  def of(view: ZcView): ZcMarketBook = {
    val orders = Vector.newBuilder[ZcOpen[ZcOrder]]
    val asks = Vector.newBuilder[ZcOpen[ZcAsk]]
    val offers = Vector.newBuilder[ZcOpen[ZcOffer]]
    val lots = Vector.newBuilder[ZcOpen[ZcLot]]
    val shareRequests = Vector.newBuilder[ZcOpen[ZcShareRequest]]
    val wrapRequests = Vector.newBuilder[ZcOpen[ZcWrapRequest]]
    val slots = Vector.newBuilder[ZcOpen[ZcSeriesSlot]]
    val seriesRequests = Vector.newBuilder[ZcOpen[ZcSeriesRequest]]
    val seriesOrders = Vector.newBuilder[ZcOpen[ZcSeriesIntent]]
    val protectedOrders = Vector.newBuilder[ZcOpen[ZcSeriesProtected]]
    val states = Vector.newBuilder[(String, ZcOpen[ZcRecord])]
    view.open.foreach { case (record, pending) =>
      record match {
        case r: ZcOrder => orders += ZcOpen(r, pending)
        case r: ZcAsk => asks += ZcOpen(r, pending)
        case r: ZcOffer => offers += ZcOpen(r, pending)
        case r: ZcLot => lots += ZcOpen(r, pending)
        case r: ZcShareRequest => shareRequests += ZcOpen(r, pending)
        case r: ZcWrapRequest => wrapRequests += ZcOpen(r, pending)
        case r: ZcSeriesSlot => slots += ZcOpen(r, pending)
        case r: ZcSeriesRequest => seriesRequests += ZcOpen(r, pending)
        case r: ZcSeriesIntent => seriesOrders += ZcOpen(r, pending)
        case r: ZcSeriesProtected => protectedOrders += ZcOpen(r, pending)
        case r if ZcBook.StateKinds.contains(r.script.kind) =>
          r.box.assets.headOption.foreach(t => states += t.tokenId -> ZcOpen(r, pending))
        case _ =>
      }
    }
    val single = states.result().groupBy(_._1).collect { case (t, Seq((_, one))) => t -> one }
    def only[A <: ZcRecord](pick: PartialFunction[ZcRecord, A]): Map[String, ZcOpen[A]] =
      single.collect { case (t, o) if pick.isDefinedAt(o.record) => t -> ZcOpen(pick(o.record), o.pending) }
    def byId[A <: ZcRecord](b: scala.collection.mutable.Builder[ZcOpen[A], Vector[ZcOpen[A]]]): Vector[ZcOpen[A]] =
      b.result().sortBy(_.boxId)
    ZcMarketBook(view, byId(orders), byId(asks), byId(offers), byId(lots), byId(shareRequests), byId(wrapRequests),
      only { case b: ZcBond => b }, only { case s: ZcSettlement => s }, only { case v: ZcShareVault => v },
      only { case v: ZcWrapVault => v }, only { case p: ZcSeriesPool => p }, slots.result().groupBy(_.record.marker.tokenId),
      byId(seriesRequests), byId(seriesOrders), byId(protectedOrders))
  }
}

/**
 * Something an offer can buy: a borrow order, which becomes a new bond, or an ask selling a bond unit or shares of
 * one. An ask is a source only once its token is proven a claim on a live bond (`asset`, `whole` units make one).
 */
sealed trait ZcSource {
  def open: ZcOpen[_ <: ZcRecord]
  def boxId: String = open.boxId
  def pending: Boolean = open.pending
  def market: ZcMarket
}

final case class ZcOrderSource(open: ZcOpen[ZcOrder]) extends ZcSource {
  def order: ZcOrder = open.record
  def market: ZcMarket = order.market
}

/** `mint` is the share mint request's record when the ask sells shares. */
final case class ZcAskSource(open: ZcOpen[ZcAsk], asset: String, whole: Long, bond: ZcOpen[ZcBond],
                             mint: Option[ZcOrigin]) extends ZcSource {
  def ask: ZcAsk = open.record
  def market: ZcMarket = ask.market
  def shares: Boolean = whole > 1L
  /** An offer buys one bond unit, or a share ask whole when it can pay for all of it. */
  def units: Long = if (shares) ask.token.amount else 1L
}

/**
 * An ask selling units of a series pool its mint proves, at a fixed price. What the units repay depends on the offer,
 * which decides the loans it counts.
 */
final case class ZcUnitSource(open: ZcOpen[ZcAsk], series: ZcSeriesState, minted: Option[Int]) extends ZcSource {
  def ask: ZcAsk = open.record
  def market: ZcMarket = ask.market
}

/** One purchase: what an offer pays for a source, and the yields that rank and bound it. `maturity` is the bond's. */
final case class ZcMatch(offerId: String, sourceId: String, units: Long, price: Long, cost: BigInt, face: BigInt,
                         maturity: Long, blocksLeft: Long, yieldBps: Long, requiredBps: Long, rank: BigInt, fee: Long,
                         ergOut: Long)

/** What a batch simulation found over several rounds: each offer's purchases in order, and who took each source. */
final case class ZcBatchRun(rounds: Int, taken: Map[String, Vector[ZcMatch]], takenBy: Map[String, ZcMatch],
                            searched: ZcSearched)

/** How much of the book a computation looked at: the matchable boxes, and the ones it searched within its caps. */
final case class ZcSearched(offers: Int, offersSearched: Int, sources: Int, sourcesSearched: Int)

/**
 * zcs1's matching over one market book, pure and deterministic. Offers go by most remaining batcher reward, then box
 * id; each takes the source giving it the highest yield `(R / P - 1) × 262,800 / D`, ties to the lower box id; a source
 * goes to one offer a round. Priced orders and yield asks are priced at the most they ask over the next three blocks,
 * window orders at zcs1's maturity rule. Nothing reads the node: `origin` answers from the tracker and the API's cache,
 * and a token it cannot prove is no source.
 *
 * Units of a series pool are a source like the others, ranked by what the offer's unit rule proves they repay. A pool and
 * its slots are read once for all offers, and each slot belongs to one pool, so the loans read are bounded by the book.
 *
 * Only a market with an oracle has lend offers, so the others are never matched.
 *
 * Work is bounded: per market, at most `maxOffers` offers and `maxSources` sources are searched, each list taken in its
 * own priority order after the checks that need no offer, so a box failing those costs nothing past its own check.
 * `lateBlocks` is how many blocks after the next a fill may land and still be checked: 0 for this miner's own block, whose
 * scripts also run at the next height, where a broadcast's first run at this one, to be signed. `spent` names boxes
 * another transaction already takes, which a purchase of pooled units may not read. A purchase paying under `leastFee` is
 * none, so an offer the caller would not run for its fee keeps no source from another.
 */
final class ZcMatcher(val book: ZcMarketBook, origin: String => Option[ZcOrigin],
                      maxOffers: Int = ZcMatcher.MaxOffers, maxSources: Int = ZcMatcher.MaxSources,
                      excluded: ZcRecord => Boolean = _ => false, lateBlocks: Long = 0L,
                      spent: String => Boolean = _ => false, leastFee: Long = ZcMatcher.MinerFee + 1L) {

  import ZcRules._

  val height: Long = book.height.toLong
  private val oracle = book.oracle

  /** The bond asset and units per bond a token is a proven claim on: a bond unit, or shares of a proven mint. */
  def claimOf(token: String): Either[String, (String, Long, Option[ZcOrigin])] =
    origin(token) match {
      case Some(o) if o.kind == ZcKind.Order || o.kind == ZcKind.PricedOrder => Right((token, 1L, None))
      case Some(o) if o.kind == ZcKind.FractionalMint || o.kind == ZcKind.DutchAuctionMint =>
        val vault = book.shareVaults.get(token).map(_.record)
        (vault, o.held) match {
          case (Some(v), Some(unit)) if unit.tokenId == v.bondAsset && o.terms.headOption.contains(v.shares) &&
            v.dutch == (o.kind == ZcKind.DutchAuctionMint) && (!v.dutch || currencyMatches(v, o)) =>
            origin(v.bondAsset) match {
              case Some(b) if b.kind == ZcKind.Order || b.kind == ZcKind.PricedOrder => Right((v.bondAsset, v.shares, Some(o)))
              case Some(_) => Left("the shares' bond asset was not minted by a standard order")
              case None => Left("the shares' bond asset is unverified")
            }
          case (None, _) => Left("no share vault holds this token's reserve")
          case _ => Left("the shares' vault does not match their mint request")
        }
      case Some(o) if o.kind == ZcKind.SeriesMint => Left("the token is a unit of a series pool, a claim on no one bond")
      case Some(_) => Left("the token was not minted as a bond unit or shares")
      case None => Left("the token's origin is unverified")
    }

  /** A Dutch vault's R8 names its currency: empty for ERG, the token id otherwise; its mint request's market must agree. */
  private def currencyMatches(v: ZcShareVault, mint: ZcOrigin): Boolean = {
    val currency = v.currency.filter(_.length == 32).map(org.bouncycastle.util.encoders.Hex.toHexString)
    mint.market.exists(_.tokenId == currency)
  }

  /**
   * Whether an ask of `a` may sell a claim on a bond of `bond`: for the bond's own currency, or a claim on a loan no
   * oracle prices for ERG or SigUSD, the currencies its holder can more easily find a buyer in.
   */
  private def paidIn(a: ZcMarket, bond: ZcMarket): Boolean = a == bond || (a.hasOracle && !bond.hasOracle)

  /** The ask as a source, or why it is not one. */
  def askSource(a: ZcOpen[ZcAsk]): Either[String, ZcAskSource] =
    claimOf(a.record.token.tokenId).flatMap { case (asset, whole, mint) =>
      book.bonds.get(asset) match {
        case None => Left("the bond is not live")
        case Some(bond) if excluded(bond.record) => Left("the bond is excluded")
        case Some(bond) if !paidIn(a.record.market, bond.record.market) => Left("the ask is paid in another market than its bond")
        case Some(_) if a.record.priced && !a.record.pricedAsset.contains(asset) => Left("the ask prices another bond")
        case Some(bond) => Right(ZcAskSource(a, asset, whole, bond, mint))
      }
    }

  // ─── units of series pools ─────────────────────────────────────────────────

  private val series = scala.collection.concurrent.TrieMap.empty[String, Either[String, (ZcSeriesState, Option[Int])]]
  private val claims = scala.collection.concurrent.TrieMap.empty[(String, ZcLoanBounds), Either[String, ZcUnitClaim]]

  /**
   * The proven pool whose units `token` is, with all its loans, and the height its mint request was made at, or why there
   * is none. Nothing is planned on a pool or a slot being spent; a bond being spent leaves its loan uncounted.
   */
  def seriesOf(token: String): Either[String, (ZcSeriesState, Option[Int])] = series.getOrElseUpdate(token,
    book.pools.get(token).map(_.record).toRight("no series pool holds this token's reserve").flatMap { pool =>
      val from = origin(token)
      lazy val slots = book.slots.getOrElse(pool.slotToken, Vector.empty).map(_.record)
        .filter(s => s.unitId == token && s.marker.amount == 1L)
      ZcSeries.originRefusal(pool, from)
        .orElse(if (spent(pool.boxId) || slots.exists(s => spent(s.boxId))) Some("the pool is being spent") else None)
        .orElse(ZcSeries.slotsRefusal(pool, slots))
        .toLeft(ZcSeriesState(pool, slots.map(loanOf)) -> from.flatMap(_.created))
    })

  /** The pool whose units `token` is, once its mint is proven, whatever its loans or its time. */
  def unitPool(token: String): Option[ZcSeriesPool] = book.pools.get(token).map(_.record).filter(unprovenUnits(_).isEmpty)

  /** Why the units of `pool` prove nothing, or None. */
  def unprovenUnits(pool: ZcSeriesPool): Option[String] = ZcSeries.originRefusal(pool, origin(pool.unitId))

  private def loanOf(slot: ZcSeriesSlot): ZcSeriesLoan = slot.asset match {
    case None => ZcSeriesLoan(slot, None, "it was liquidated and is not swept yet")
    case Some(asset) => (book.bonds.get(asset).map(_.record), book.settlements.get(asset).map(_.record)) match {
      case (Some(b), _) if spent(b.boxId) => ZcSeriesLoan(slot, None, "its bond is being spent")
      case (Some(b), _) => ZcSeriesLoan(slot, Some(b), "")
      case (_, Some(v)) => ZcSeriesLoan(slot, None, if (v.liquidated) "it was liquidated and is not swept yet" else "it was repaid and is not swept yet")
      case _ => ZcSeriesLoan(slot, None, "its bond cannot be read")
    }
  }

  /** What the units of `state` repay for an offer asking `bounds` of each loan. */
  def unitClaim(state: ZcSeriesState, bounds: ZcLoanBounds): Either[String, ZcUnitClaim] =
    claims.getOrElseUpdate((state.pool.boxId, bounds), ZcSeries.claim(state, bounds, oracle, height))

  /** The first height a script may run at: a broadcast is signed at this one, and this miner's block is the next. */
  private val firstRun: Long = if (lateBlocks > 0L) height else height + 1L

  /** Why no offer can buy units of `u`'s series now, whatever the offer, or None: its rules, its terms, its time or its age. */
  def unitTimeRefusal(u: ZcUnitSource): Option[String] =
    if (u.series.pool.rules != ZcSeries.standardRules(u.market)) Some("the series does not run on the standard rules")
    else ZcSeries.termsRefusal(u.series.pool.terms)
      .orElse(ZcSeries.timeRefusal(u.series.pool, u.minted, firstRun, height + 1L + lateBlocks))

  /** The ask as a source of units of a proven series, or why it is not one. */
  def unitSource(a: ZcOpen[ZcAsk]): Either[String, ZcUnitSource] = seriesOf(a.record.token.tokenId).flatMap { case (state, minted) =>
    if (a.record.priced) Left("units of a series sell at a fixed price only")
    else if (a.record.market != state.pool.market) Left("the ask is paid in another market than its series")
    else Right(ZcUnitSource(a, state, minted))
  }

  /** The ask as a source: units of a series, or a claim on one bond. */
  def source(a: ZcOpen[ZcAsk]): Either[String, ZcSource] =
    if (book.pools.contains(a.record.token.tokenId)) unitSource(a) else askSource(a)

  /** The boxes a purchase of `source` reads or spends beside the ask, the offer and the oracle. */
  def reads(source: ZcSource): Set[String] = source match {
    case a: ZcAskSource => Set(a.bond.boxId)
    case u: ZcUnitSource => u.series.reads
    case _: ZcOrderSource => Set.empty
  }

  // ─── what an offer pays for a source ───────────────────────────────────────

  /**
   * The purchase offer `s` would make of `source` now, or why it would not. `ignoreYield` skips only the offer's yield
   * test, for the lines of what an offer could buy, or which offers could fund an order, apart from price.
   */
  def evaluate(s: ZcOfferState, source: ZcSource, ignoreYield: Boolean = false): Either[String, ZcMatch] =
    if (s.market != source.market) Left("another market")
    else source match {
      case o: ZcOrderSource => evaluateOrder(s, o.order, ignoreYield)
      case a: ZcAskSource => evaluateAsk(s, a, ignoreYield)
      case u: ZcUnitSource => evaluateUnits(s, u, ignoreYield)
    }

  /**
   * O(1) maturity-independent compatibility check for `(s, order)` before invoking [[windowMaturity]]: rejects
   * incompatible policy, capital floor, Dutch token count, liquidation rule, oracle freshness, collateral cover and
   * fill guard without computing breakpoints or running ternary searches.
   */
  private def orderPrecheckRefusal(s: ZcOfferState, order: ZcOrder): Option[String] = {
    val o = s.offer
    val at = height + 1L
    if (at >= o.expiry) Some(s"the offer expired at ${o.expiry}")
    else if (!policyValid(o)) Some("the offer names an unknown collateral policy")
    else if (feeReserve(o) < 0L || !deliveryValid(o)) Some("the offer's reserve or delivery terms are invalid")
    else if (minBlocks(o) < 1L || maxBlocks(o) < minBlocks(o)) Some("the offer's maturity bounds are invalid")
    else if (o.market != order.market) Some(s"the offer lends ${o.market}, the bond repays ${order.market}")
    else if (s.capital < order.principal) Some("the offer's capital is short")
    else if (order.box.assets.size > ZcSizing.MaxCollateralTokens)
      Some(s"the bond holds ${order.box.assets.size} collateral tokens, over the ${ZcSizing.MaxCollateralTokens} the offer's policy takes")
    else if (rule(order.liqHash) != ZcRule.Oracle) Some("the bond's rule is not the oracle rule")
    else if (order.payload.size < 2 || order.payload(0) < floorBps(o) || order.payload(1) < maxAge(o) ||
      order.payload(1) > ZcPricing.MaxOracleAge) Some("the bond's ratio or oracle age is under the offer's")
    else oracle match {
      case None => Some("no usable oracle")
      case Some(or) if !fresh(or, maxAge(o), height) => Some(s"the oracle is older than the offer's ${maxAge(o)} blocks")
      case Some(or) =>
        val prospect = ZcBondTerms.prospect(order, height, at, order.principal)
        if (!cover(prospect, or.price).exists(ZcPricing.atLeast(_, floorBps(o)))) Some("the collateral is under the offer's floor")
        else if (belowOwnRatio(prospect, or.price)) Some("the bond is under its own ratio: liquidate it instead")
        else guardRefusal(order, prospect, oracle, height)
    }
  }

  private def evaluateOrder(s: ZcOfferState, order: ZcOrder, ignoreYield: Boolean): Either[String, ZcMatch] = {
    for {
      _ <- orderAgeRefusal(Some(order.box.creationHeight), height + 1L + lateBlocks).toLeft(())
      _ <- if (window(order)) orderPrecheckRefusal(s, order).toLeft(()) else Right(())
      m <- if (window(order)) windowMaturity(s, order, oracle, height, ignoreYield, lateBlocks)
        .toRight("no maturity in the window suits the offer")
      else orderMaturity(order, height)
      principal <- resolvePrincipal(order, height, m)
      bond = ZcBondTerms.prospect(order, height, m, principal, feeReserve(s.offer))
      _ <- offerRefusal(s, bond, principal, 1L, 1L, oracle, height, primary = true, ignoreYield = ignoreYield,
        late = lateBlocks).toLeft(())
      _ <- guardRefusal(order, bond, oracle, height).toLeft(())
      fee = fillFee(s, principal)
      ergOutBig = BigInt(fee) + deliveryErgBig(s.offer, shares = false) + BigInt(feeReserve(s.offer)) + BigInt(bond.principalErg)
      ergOut <- if (ergOutBig >= 0 && ergOutBig.isValidLong) Right(ergOutBig.toLong) else Left("the fill's ERG requirement overflows")
      matched <- purchase(s, order.boxId, 1L, 1L, principal, order.repayment, m, fee, ergOut)
    } yield matched
  }

  /** The whole ask, or for shares an offer cannot pay for whole, the most units of it the offer can. */
  private def evaluateAsk(s: ZcOfferState, a: ZcAskSource, ignoreYield: Boolean): Either[String, ZcMatch] = {
    val whole = evaluateAskUnits(s, a, a.units, ignoreYield)
    val bond = Some(ZcBondTerms.of(a.bond.record))
    if (whole.isRight || !a.shares || affordable(s, a.ask, bond, a.units)) whole
    else mostAffordable(s, a.ask, bond).fold(whole)(units => evaluateAskUnits(s, a, units, ignoreYield))
  }

  /** The whole ask, or the most units of it the offer can pay for. */
  private def evaluateUnits(s: ZcOfferState, u: ZcUnitSource, ignoreYield: Boolean): Either[String, ZcMatch] = for {
    _ <- unitRuleRefusal(s.offer).orElse(unitTimeRefusal(u)).orElse(ZcSeries.offerRefusal(u.series.pool.terms, s.offer, firstRun)).toLeft(())
    claim <- unitClaim(u.series, ZcLoanBounds.of(s.offer))
    all = u.ask.token.amount
    whole = evaluateUnitCount(s, u, claim, all, ignoreYield)
    matched <- if (whole.isRight || affordable(s, u.ask, None, all)) whole
      else mostAffordable(s, u.ask, None).fold(whole)(evaluateUnitCount(s, u, claim, _, ignoreYield))
  } yield matched

  private def evaluateUnitCount(s: ZcOfferState, u: ZcUnitSource, claim: ZcUnitClaim, units: Long,
                                ignoreYield: Boolean): Either[String, ZcMatch] = for {
    _ <- fillRefusal(u.ask, units, height).toLeft(())
    quoted <- askPrice(u.ask, units, None, height)
    price = if (!token(s.offer)) math.max(quoted, ZcBoxes.MinBox) else quoted
    _ <- unitRefusal(s, claim, price, units, oracle, height, ignoreYield, lateBlocks).toLeft(())
    fee = fillFee(s, price)
    ergOut = BigInt(fee) + ZcBoxes.MinBox + (if (token(s.offer)) ZcBoxes.MinBox else price)
    matched <- if (!ergOut.isValidLong) Left("the fill's ERG requirement overflows")
      else purchase(s, u.boxId, units, claim.pool.supply, price, claim.repayment, claim.maturity, fee, ergOut.toLong)
  } yield matched

  private def evaluateAskUnits(s: ZcOfferState, a: ZcAskSource, units: Long,
                               ignoreYield: Boolean): Either[String, ZcMatch] = {
    val bond = ZcBondTerms.of(a.bond.record)
    for {
      _ <- fillRefusal(a.ask, units, height).toLeft(())
      _ <- orderAgeRefusal(origin(a.asset).flatMap(_.created), height + 1L + lateBlocks).toLeft(())
      _ <- (if (a.shares) a.mint.toRight("the shares' mint is unknown").flatMap(m => shareRefusal(s.offer, m).toLeft(()))
        else Right(()))
      quoted <- askPrice(a.ask, units, Some(bond), height)
      price = if (!token(s.offer)) math.max(quoted, ZcBoxes.MinBox) else quoted
      _ <- offerRefusal(s, bond, price, units, a.whole, oracle, height, shares = a.shares, ignoreYield = ignoreYield,
        late = lateBlocks).toLeft(())
      _ <- saleGuardRefusal(a.ask, bond, oracle, height).toLeft(())
      fee = fillFee(s, price)
      ergOutBig = BigInt(fee) + deliveryErgBig(s.offer, a.shares) + BigInt(if (token(s.offer)) ZcBoxes.MinBox else price)
      ergOut <- if (ergOutBig >= 0 && ergOutBig.isValidLong) Right(ergOutBig.toLong) else Left("the fill's ERG requirement overflows")
      matched <- purchase(s, a.boxId, units, a.whole, price, bond.repayment, bond.maturity, fee, ergOut)
    } yield matched
  }

  /**
   * Whether `s` can pay for `units` of a share or series unit ask and keep its box minimum, and a token offer its capital
   * and refund reserve. The price only rises with the units, so this holds for every count under one it holds for.
   */
  private def affordable(s: ZcOfferState, ask: ZcAsk, bond: Option[ZcBondTerms], units: Long): Boolean =
    askPrice(ask, units, bond, height).toOption.exists { quoted =>
      val price = if (!token(s.offer)) math.max(quoted, ZcBoxes.MinBox) else quoted
      val ergOut = BigInt(fillFee(s, price)) + deliveryErgBig(s.offer, shares = true) +
        BigInt(if (token(s.offer)) ZcBoxes.MinBox else price)
      if (token(s.offer)) price <= s.capital &&
        BigInt(s.value) - ergOut >= BigInt(ZcBoxes.MinBox) + batcherFee(s.offer) &&
        BigInt(s.value) - ergOut >= BigInt(s.offer.restLeast)
      else BigInt(s.value) - ergOut >= BigInt(s.offer.restLeast)
    }

  /** The most units of `ask` from its least fill that `s` can afford, by bisection; None when not even that. */
  private def mostAffordable(s: ZcOfferState, ask: ZcAsk, bond: Option[ZcBondTerms]): Option[Long] = {
    var lo = math.max(1L, minFill(ask))
    var hi = ask.token.amount - 1L
    var best = Option.empty[Long]
    while (lo <= hi) {
      val mid = lo + (hi - lo) / 2L
      if (affordable(s, ask, bond, mid)) { best = Some(mid); lo = mid + 1L } else hi = mid - 1L
    }
    best
  }

  /**
   * The purchase of `units` of `whole` of a bond repaying `repayment` for `price`, ranked as zcs1 ranks it: the face
   * `R × units` against the cost `(price + an ERG offer's fee) × whole`. The offer's continuation must keep a box
   * minimum after `ergOut` leaves it, or the transaction cannot be built.
   */
  private def purchase(s: ZcOfferState, sourceId: String, units: Long, whole: Long, price: Long, repayment: Long,
                       maturity: Long, fee: Long, ergOut: Long): Either[String, ZcMatch] =
    if (fee <= ZcMatcher.MinerFee) Left("the batcher reward does not cover a miner fee")
    else if (fee < leastFee) Left(s"the batcher reward is under $leastFee")
    else if (ergOut < 0L || BigInt(s.value) - BigInt(ergOut) < BigInt(s.offer.restLeast))
      Left("the offer cannot keep a box minimum after this fill")
    else {
      val c = cost(s, price)
      val face = BigInt(repayment) * units
      val left = maturity - (height + 1L)
      Right(ZcMatch(s.boxId, sourceId, units, price, c, face / whole, maturity, left,
        ZcPricing.yieldBps(face, c * whole, left).getOrElse(0L), offerCurve(s.offer).bpsAt(left),
        ZcPricing.rankYield(face, c * whole, left), fee, ergOut))
    }

  // ─── the book's matchable sides ────────────────────────────────────────────

  /** Offers a batcher would run now: unexpired, valid policy/curve/budgets, funded for at least one fill, by priority. */
  def offerStates(market: ZcMarket): Vector[ZcOfferState] =
    book.offers.iterator.filter { op =>
      val o = op.record
      val s = ZcOfferState.of(o)
      o.market == market && ZcBoxes.offerAssetsValid(o.box, o.market) && height + 1L < o.expiry && !excluded(o) &&
        policyValid(o) && offerCurve(o).ordered && o.terms(0) >= 0L &&
        minBlocks(o) >= 1L && maxBlocks(o) >= minBlocks(o) &&
        feeReserve(o) >= 0L && deliveryValid(o) && batcherFee(o) >= ZcPricing.MinBatchingFee &&
        (if (!token(o)) {
          val minDelivery = deliveryErgBig(o, shares = buysShares(o))
          BigInt(s.value) > BigInt(batcherFee(o)) + BigInt(ZcBoxes.MinBox) + minDelivery
        } else {
          originalCapital(s) > 0L && s.capital > 0L && s.capital <= originalCapital(s) &&
            spendBudget(o) > 0L && rewardBudget(o) > 0L && rewardBudget(o) < spendBudget(o) &&
            minFillBps(o) >= 100L && minFillBps(o) <= 10000L &&
            BigInt(s.value) >= BigInt(ZcBoxes.MinBox) + BigInt(batcherFee(o)) + BigInt(ZcPricing.MinBatchingFee)
        })
    }.map(o => ZcOfferState.of(o.record)).filter(s => fillFee(s, s.capital) > ZcMatcher.MinerFee)
      .toVector.sortBy(s => (-fillFee(s, s.capital), s.boxId))

  /**
   * Sources a batcher could serve now, before any offer's own test, best own yield first. `excluded` drops boxes known
   * to break script disclosure, which zcs1 batchers skip. Only oracle-rule orders/bonds qualify because lend offers
   * match only oracle-rule bonds.
   */
  def sources(market: ZcMarket): Vector[ZcSource] = {
    val orders = book.orders.iterator.filter { o =>
      o.record.market == market && !excluded(o.record) &&
        rule(o.record.liqHash) == ZcRule.Oracle &&
        orderRefusal(o.record, height).isEmpty
    }.map(ZcOrderSource)
    val asks = book.asks.iterator.filter(a => a.record.market == market && height + 1L < a.record.expiry && !excluded(a.record))
      .flatMap(a => source(a).toOption)
      .filter {
        case a: ZcAskSource => a.bond.record.market == market && rule(a.bond.record.liqHash) == ZcRule.Oracle &&
          !oracle.exists(or => belowOwnRatio(ZcBondTerms.of(a.bond.record), or.price))
        case u: ZcUnitSource => unitTimeRefusal(u).isEmpty
        case _ => false
      }
    (orders ++ asks).map(s => s -> ownYield(s)).toVector.sortBy { case (s, y) => (-y, s.boxId) }.map(_._1)
  }

  /** A source's own asking yield at its default maturity, for ordering the search; unpriceable ones go last. */
  def ownYield(source: ZcSource): BigInt = source match {
    case o: ZcOrderSource =>
      (for {
        m <- orderMaturity(o.order, height)
        p <- resolvePrincipal(o.order, height, m)
      } yield ZcPricing.rankYield(BigInt(o.order.repayment), BigInt(p), m - (height + 1L))).getOrElse(BigInt(Long.MinValue))
    case a: ZcAskSource =>
      val bond = ZcBondTerms.of(a.bond.record)
      askPrice(a.ask, a.units, Some(bond), height).toOption
        .map(p => ZcPricing.rankYield(BigInt(bond.repayment) * a.units, BigInt(p) * a.whole, bond.maturity - (height + 1L)))
        .getOrElse(BigInt(Long.MinValue))
    case u: ZcUnitSource =>
      (for {
        claim <- unitClaim(u.series, ZcLoanBounds.None)
        p <- askPrice(u.ask, u.ask.token.amount, None, height)
      } yield ZcPricing.rankYield(BigInt(claim.repayment) * u.ask.token.amount, BigInt(p) * claim.pool.supply,
        claim.maturity - (height + 1L))).getOrElse(BigInt(Long.MinValue))
  }

  /** Every purchase `s` would make now from `sources`, best for it first. */
  def candidates(s: ZcOfferState, from: Seq[ZcSource]): Vector[ZcMatch] =
    from.iterator.flatMap(src => evaluate(s, src).toOption).toVector.sortBy(m => (-m.rank, m.sourceId))

  /**
   * Up to `rounds` zcs1 batch rounds over `market`: each offer in priority order takes its best untaken source, then
   * continues with what is left for the next round. Stops at the first round taking nothing or once `deadline` passes.
   */
  def batch(market: ZcMarket, rounds: Int = ZcMatcher.Rounds, extraOffers: Seq[ZcOfferState] = Seq.empty,
            extraSources: Seq[ZcSource] = Seq.empty,
            deadline: Option[scala.concurrent.duration.Deadline] = None): ZcBatchRun = {
    val allOffers = (offerStates(market) ++ extraOffers.filter(_.market == market))
      .sortBy(s => (-fillFee(s, s.capital), s.boxId))
    val base = sources(market)
    val extra = extraSources.filter(_.market == market)
    val allSources = if (extra.isEmpty) base
      else (base ++ extra).map(s => s -> ownYield(s)).sortBy { case (s, y) => (-y, s.boxId) }.map(_._1)
    val searchedOffers = allOffers.take(maxOffers)
    val searchedSources = allSources.take(maxSources)
    var states = searchedOffers
    var open = searchedSources
    var taken = Map.empty[String, Vector[ZcMatch]]
    var takenBy = Map.empty[String, ZcMatch]
    var round = 0
    var progress = true
    def overdue: Boolean = deadline.exists(_.isOverdue())
    while (progress && round < rounds && !overdue) {
      round += 1
      progress = false
      val used = scala.collection.mutable.HashSet.empty[String]
      states = states.map { s =>
        if (overdue) s
        else {
          var best = Option.empty[ZcMatch]
          val it = open.iterator
          while (it.hasNext && !overdue) {
            val src = it.next()
            if (!used.contains(src.boxId)) {
              evaluate(s, src).foreach { m =>
                if (best.forall(x => m.rank > x.rank || (m.rank == x.rank && m.sourceId < x.sourceId))) best = Some(m)
              }
            }
          }
          best match {
            case Some(m) =>
              used += m.sourceId
              taken = taken.updated(s.boxId, taken.getOrElse(s.boxId, Vector.empty) :+ m)
              takenBy += m.sourceId -> m
              progress = true
              // An ERG offer's capital is its box: everything that left it, not only the price
              val value = s.value - m.ergOut
              s.copy(capital = if (token(s.offer)) s.capital - m.price else value, value = value)
            case None => s
          }
        }
      }
      open = open.filterNot(src => used.contains(src.boxId))
    }
    ZcBatchRun(round, taken, takenBy, ZcSearched(allOffers.size, searchedOffers.size, allSources.size, searchedSources.size))
  }
}

object ZcMatcher {
  /** The miner fee zcs1 batchers pay: work must earn more than this to run alone. */
  final val MinerFee = 1000000L

  /** Offers and sources searched per market, each in its own priority order. */
  final val MaxOffers = 200
  final val MaxSources = 1000

  /** Batch rounds a simulation runs: an offer can take one source a round. */
  final val Rounds = 10
}
