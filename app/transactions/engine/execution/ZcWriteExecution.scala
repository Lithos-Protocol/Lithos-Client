package transactions.engine.execution

import akka.pattern.ask
import akka.util.Timeout
import api.LithosApiErrors._
import api.zc.{ZcAuctionCheck, ZcDrafts, ZcJson, ZcKnown, ZcReads, ZcSeriesJson, ZcSigUsd}
import configs.NodeContext
import mutations.NodeWallet
import node.NodeApi
import node.model.{MempoolOptions, NodeAsset, NodeBox, Paging, SortDirection}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import play.api.libs.json._
import scorex.crypto.hash.Blake2b256
import sigma.ast.ErgoTree
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import state.synchronization.CompleteMempool
import transactions.batching.sigmafi.zc.ZcPricing._
import transactions.batching.sigmafi.zc.ZcUserTransactions.ZcSpend
import transactions.batching.sigmafi.zc._
import transactions.batching.sigmafi.{SFPlan, SigmaFiBoxes}
import transactions.batching.{Batcher, BatchingMempool}
import transactions.engine.{EngineBroadcast, PublicTxRetry, ZcIntent}
import transactions.engine.wallet.{EngineFunding, FundingAllocation}
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.concurrent.Await
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/** A write that cannot run now, with what must happen first (`requires`, e.g. `pull`). */
final class ZcRefusal(reason: String, val requires: Seq[String] = Seq.empty) extends LithosUnprocessable(reason)

/**
 * A signed write that reads an oracle box a pending refresh creates, which miners might reach before the refresh:
 * nothing was sent, and the write is tried again once the refresh can have confirmed.
 */
final class ZcHeld(val reason: String) extends RuntimeException(reason)

/**
 * The ZC writes this wallet makes. Each has a check that signs nothing and a send that runs on the transaction engine's
 * worker, which owns the wallet. Checks quote from the tracker's view; a send re-reads every box it spends or reads
 * from the node and refuses one a fresh mempool observation shows spent (409).
 *
 * A check that cannot run answers 200 with its `refusals`; the send answers 422 with them. A send body may carry
 * `limits: { maxPay, minReceive }`: for fills, buys, repays, recollateralizations and claims these are in the action's
 * market unit (nanoERG for ERG, fee included; raw units for SigUSD; nanoERG for actions with no market); for posts
 * (orders, offers, asks, lots, fractionalize and wraps) `maxPay` is always in nanoERG (box value plus miner fee). A
 * rebuilt transaction outside them is refused with 409, so a quote that moved between review and send is never signed
 * silently.
 *
 * @param alive      whether the engine still wants this attempt; once false, nothing is signed or sent
 * @param capability which of the given token ids are capability tokens (LithosDex provision NFTs), refused in orders and lots
 * @param sells      whether pools would buy a loan's collateral at its auction, None when they cannot be read. Asked by checks alone
 * @param sigUsd     how SigUSD stands in its pools and bank, None when that cannot be read. Asked by checks alone
 */
class ZcWriteExecution(nodeContext: NodeContext, walletSelector: EngineFunding, tracker: ZcTracker, resolver: ZcResolver,
                       alive: () => Boolean = () => true, capability: Seq[String] => Set[String] = _ => Set.empty,
                       sells: (BlockchainContext, ZcBondTerms) => Option[Boolean] = (_, _) => Some(true),
                       sigUsd: BlockchainContext => Option[ZcSigUsd] = _ => None) {

  import ZcWriteExecution._

  protected def executionNode: NodeApi = nodeContext.getNodeApi

  private val logger = org.slf4j.LoggerFactory.getLogger("ZcWriteExecution")

  private def wallet: NodeWallet = nodeContext.getNodeWallet

  /** Blake2b256 of each tree this wallet signs for, to its contract: what ZC boxes name their parties by. */
  private lazy val walletHashes: Map[String, Contract] = wallet.signableTrees.toSeq.map { hex =>
    Hex.toHexString(Blake2b256.hash(Hex.decode(hex))) -> Contract(ErgoTree.fromHex(hex))
  }.toMap

  private lazy val walletTrees: Set[String] = walletHashes.values.map(_.ergoTreeHex).toSet

  private def own: Contract = wallet.contract
  private def ownHash: String = Hex.toHexString(own.hashedPropBytes)

  private def view: ZcView = tracker.view.getOrElse(throw LithosUnavailable("ZC tracking has not finished its first scan"))

  private def matcher(v: ZcView): ZcMatcher = new ZcMatcher(ZcMarketBook.of(v), resolver.knownOrigin)

  private def withCtx[A](f: BlockchainContext => A): A = nodeContext.getClient.execute(ctx => f(ctx))

  private def refuse(reason: String, requires: Seq[String] = Seq.empty): Nothing = throw new ZcRefusal(reason, requires)

  /** A check's refusal answered as a quote listing it; a send's left to answer 422. */
  private def checked(action: String, send: Boolean)(body: => JsObject): JsObject =
    try body catch {
      case r: LithosUnprocessable if !send =>
        val requires = r match { case z: ZcRefusal => z.requires; case _ => Seq.empty }
        Json.obj("action" -> action, "at" -> Try(ZcJson.at(ZcMarketBook.of(view)).value("at")).toOption,
          "refusals" -> Seq(r.reason), "requires" -> requires, "warnings" -> JsArray())
    }

  // ─── posting ───────────────────────────────────────────────────────────────

  /** POST /sigmafi/zc/orders[/check]: an `Order` or a `PricedOrder` from the create-order body. */
  def createOrder(body: JsObject, send: Boolean): JsObject = checked("createOrder", send)(withCtx { ctx =>
    val h = ctx.getHeight
    val v = view
    val draft = ZcDrafts.orderOf(body, h.toLong, v.oracle.map(_.price))
    capability(draft.box.assets.filter(_.amount == 1L).map(_.tokenId)).headOption.foreach(id =>
      refuse(s"$id is a capability token (a LithosDex provision NFT): whoever spends a box holding it acts for its " +
        "position, and an order or bond can be spent beside it. Wrap it (POST /sigmafi/zc/wraps) and use the receipt"))
    val m = matcher(v)
    ZcRules.orderRefusal(draft, h.toLong).filterNot(_.contains("expired")).foreach(r => throw LithosBadRequest(r))
    val rule = ZcRules.rule(draft.liqHash)
    val ratio = if (rule == ZcRule.Oracle) draft.payload.headOption else None
    val guardRatio = ZcRules.fillRatio(draft)
    val prospect = ZcRules.orderMaturity(draft, h.toLong).flatMap(mat =>
      ZcRules.resolvePrincipal(draft, h.toLong, mat).map(p => ZcBondTerms.prospect(draft, h.toLong, mat, p))).toOption
    val loan = prospect.getOrElse(ZcBondTerms.prospect(draft, h.toLong, h + 1000L, draft.principal))
    val coverNow = for (o <- v.oracle; b <- prospect; c <- ZcRules.cover(b, o.price)) yield c
    val under = ratio.exists(r => coverNow.exists(c => !atLeast(c, r)))
    val allow = (body \ "allowLiquidatable").asOpt[Boolean].contains(true)
    if (under && guardRatio.isEmpty && !allow)
      refuse("at the confirmed oracle price the collateral is already under the order's own ratio: a fill " +
        "would start a bond anyone could liquidate at once: the collateral is sold for the repayment and 10%, and only the rest " +
        "comes back. Add collateral, keep the fill guard, or set allowLiquidatable")
    if (!send) unbacked(ctx, loan, v.oracle).foreach(why => refuse(why))
    val box = ZcUserTransactions.orderBox(draft, ownHash, h)
    ZcSizing.refusal(ctx, box).foreach(r => throw LithosBadRequest(s"the order box would be $r"))
    val warnings = (if (guardRatio.exists(g => coverNow.exists(c => !atLeast(c, g))))
      Seq("at the oracle price now the fill guard refuses every fill; the order waits until cover recovers") else Seq.empty) ++
      (draft.mode match {
        case 0L =>
          val lastFill = math.min(draft.expiry - 1L, draft.terms(3) - 2L)
          if (draft.terms(3) - lastFill >= (draft.terms(3) - h) / 2L) Seq.empty
          else Seq(s"a fill at height $lastFill leaves only ${draft.terms(3) - lastFill} blocks to repay")
        case _ => Seq.empty
      }) ++ borrowingNotes(draft.market) ++ startNotes(loan, coverNow.map(ratioBps), (body \ "auctionOpeningBps").toOption.exists(_ != JsNull)) ++
      collateralNotes(loan, ratio) ++ sigUsdNotes(ctx, loan, v.oracle, send) ++ auctionNotes(ctx, loan, send)
    val terms = Json.obj("contract" -> draft.script.kind.name, "treeHash" -> draft.script.treeHash,
      "liquidationHash" -> draft.liqHash, "pricingHash" -> draft.pricingHash, "guardHash" -> draft.guardHash,
      "requestedMaturity" -> (body \ "timing" \ "maturity").asOpt[Long],
      "maturity" -> (if (draft.mode == 0L) Some(draft.terms(3)) else None),
      "expiry" -> draft.expiry, "principal" -> draft.principal.toString, "repayment" -> draft.repayment.toString,
      "debt" -> debtOf(draft.repayment).toString, "saleStartBps" -> (if (ZcRules.needsBuyer(loan)) Some(ZcRules.saleStart(loan)) else None),
      "earlySaleStartBps" -> ratio.filter(_ => ZcRules.needsBuyer(loan)).map(ZcSalePricing.earlyStart(_, ZcRules.unpriced(loan.market, loan.collateral))),
      "coverBps" -> coverNow.map(ratioBps),
      "liquidatesAtUsdPerErg" -> ratio.flatMap(r => prospect.flatMap(b =>
        crossingPrice(b.market, b.collateralErg, b.collateral, b.repayment, r))).map(p => usdPerErg(p._1)),
      "guardStopsAtUsdPerErg" -> guardRatio.flatMap(g => prospect.flatMap(b =>
        crossingPrice(b.market, b.collateralErg, b.collateral, b.repayment, g))).map(p => usdPerErg(p._1)))
    post(ctx, "createOrder", "order", box, terms, warnings, body ++ Json.obj("type" -> "order"), m, send)
  })

  /** POST /sigmafi/zc/offers[/check]: a `LendOffer` from the create-offer body. */
  def createOffer(body: JsObject, send: Boolean): JsObject = checked("createOffer", send)(withCtx { ctx =>
    val h = ctx.getHeight
    val draft = ZcDrafts.offerOf(body, h.toLong)
    val box = ZcUserTransactions.offerBox(draft, ownHash)
    ZcSizing.refusal(ctx, box).foreach(r => throw LithosBadRequest(s"the offer box would be $r"))
    ZcSizing.refusal(ctx, ZcUserTransactions.offerAfterFirstFill(box, draft))
      .foreach(r => throw LithosBadRequest(s"after its first fill the offer box would be $r"))
    val warnings = (if (ZcRules.token(draft) && ZcRules.minFillBps(draft) > 100L)
      Seq("the least fill refuses small new loans") else Seq.empty) ++
      (if (!ZcRules.token(draft) && BigInt(ZcRules.batcherFee(draft)) * 5 >= BigInt(draft.capital))
        Seq("the batcher fee is at least a fifth of the capital, and an expiry refund pays it too") else Seq.empty) ++
      (if (draft.terms(10) > 0L && draft.terms(9) == 0L)
        Seq("a 0 bps least auction floor takes shares whose auction opens at 0 bps, which never auction") else Seq.empty) ++
      (if (ZcRules.pooledUnits(draft).contains(true)) Seq("the offer also buys units of series pools, which this wallet redeems from " +
        s"the pool from its maturity on. A pool may renew: miss its withdrawal window and they stay in for one more cycle, within the " +
        s"offer's longest term of ${ZcRules.maxBlocks(draft)} blocks") else Seq.empty)
    val terms = Json.obj("contract" -> "LendOffer", "policyHash" -> draft.policyHash, "unitRuleHash" -> draft.unitRule,
      "pooledUnits" -> ZcJson.pooledUnits(draft), "terms" -> draft.terms.map(_.toString),
      "funding" -> draft.box.value.toString)
    post(ctx, "createOffer", "offer", box, terms, warnings, body ++ Json.obj("type" -> "offer"), matcher(view), send)
  })

  /** What selling or buying `units` of `pool` needs to be told. */
  private def unitNotes(m: ZcMatcher, pool: ZcSeriesPool, units: Long, selling: Boolean): Seq[String] = {
    val (h, t) = (m.height, pool.terms)
    val lost = m.seriesOf(pool.unitId).flatMap(s => m.unitClaim(s._1, ZcLoanBounds.None)).fold(
      why => Seq(s"what the units repay cannot be worked out now: $why"),
      c => if (c.left.isEmpty) Seq.empty else Seq(s"${c.left.size} of the series' ${pool.loans} loans count as nothing here: " +
        c.left.map(_._2).distinct.mkString("; ")))
    lost ++ (if (h + 1L >= t.maturity) Seq("the series has matured: its units are redeemed from the pool")
      else if (selling && ZcSeries.termsRefusal(t).isDefined) Seq(s"no lend offer buys units of this series, only a person can: ${ZcSeries.termsRefusal(t).get}")
      else if (selling && h + 1L < t.cutoff) Seq(s"lend offers buy units only from the deposit cutoff, height ${t.cutoff}; until then a person can")
      else if (!selling) Seq(s"units are redeemed from the pool from height ${t.maturity}, once its loans are settled; a default can delay that by about half a day") ++
        (if (t.renews) Seq("the series renews: units not redeemed in its withdrawal window stay in for another cycle") else Seq.empty)
      else Seq.empty) ++
      (if (selling && units < ZcSeries.lot(pool)) Seq("these units claim less than one raw unit of the currency, which rounds to nothing") else Seq.empty)
  }

  /** POST /sigmafi/zc/asks[/check]: a `SaleOrder` or a `PricedAsk` selling a proven bond unit, shares, or units of a series. */
  def createAsk(body: JsObject, send: Boolean): JsObject = checked("createAsk", send)(withCtx { ctx =>
    val v = view
    val m = matcher(v)
    // A pool the tracker did not see minted is proven by one read, which `m` then knows
    (body \ "tokenId").asOpt[String].map(_.toLowerCase).filter(m.book.pools.contains).foreach(resolver.origin(_, newBudget()))
    val draft = ZcDrafts.askOf(body, m)
    val claim = m.claimOf(draft.token.tokenId).toOption
    val bond = claim.flatMap(c => m.book.bonds.get(c._1)).map(b => ZcBondTerms.of(b.record))
    if (bond.exists(b => v.oracle.exists(o => ZcRules.belowOwnRatio(b, o.price))))
      refuse("the bond is under its own ratio: liquidate it, which puts its collateral on sale for its holder, rather than sell it")
    val box = ZcUserTransactions.askBox(draft, ownHash)
    val pool = m.unitPool(draft.token.tokenId)
    val terms = Json.obj("contract" -> draft.script.kind.name, "tokenId" -> draft.token.tokenId,
      "units" -> draft.token.amount.toString, "bondId" -> claim.map(_._1), "unitsPerBond" -> claim.map(_._2.toString)) ++
      seriesOf(m, pool, draft.token.amount) ++ Json.obj(
      "pricingHash" -> draft.pricingHash, "terms" -> draft.terms.map(_.toString),
      "closingFeeNanoErg" -> draft.box.value.toString)
    // A full fill hands the box's own nanoERG to whoever fills it, so a fixed ERG ask at or under it sells for nothing net.
    val fixed = (body \ "pricing" \ "kind").asOpt[String].contains("fixed")
    val warnings = if (fixed && draft.market.tokenId.isEmpty &&
      ZcRules.fixedPrice(draft, draft.token.amount) <= draft.box.value)
      Seq(s"the whole ask is priced at or under the ${draft.box.value} nanoERG its own box holds, which goes to whoever " +
        "fills it: a buyer would pay nothing net") else Seq.empty
    post(ctx, "createAsk", "ask", box, terms, warnings ++ pool.toSeq.flatMap(unitNotes(m, _, draft.token.amount, selling = true)),
      body ++ Json.obj("type" -> "ask"), m, send)
  })

  private def seriesOf(m: ZcMatcher, pool: Option[ZcSeriesPool], units: Long): JsObject = pool.fold(Json.obj())(p =>
    Json.obj("series" -> new ZcJson(m, ZcKnown(resolver.knownOrigin, resolver.knownDisclosed, _ => false, _ => None)).seriesJson(p, units)))

  /**
   * POST /sigmafi/zc/lots[/check]: a lot auction selling a basket for the market's asset, falling from `opening` at
   * `start` to `floor` at `end`, held there until `expiry`. A capability token is refused: wrap it first.
   */
  def createLot(body: JsObject, send: Boolean): JsObject = checked("createLot", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val lot = ZcDrafts.lotOf(body, h)
    val items = lot.items
    val m = lot.market
    capability(items.filter(_.amount == 1L).map(_.tokenId)).headOption.foreach(id =>
      refuse(s"$id is a capability token (a LithosDex provision NFT): whoever spends a box holding it acts for its " +
        "position, and a lot's buyer spends it beside anything. Wrap it (POST /sigmafi/zc/wraps) and sell the receipt"))
    m.tokenId.foreach(id => if (items.exists(_.tokenId == id)) throw LithosBadRequest(s"a lot paid in $m cannot hold $m itself"))
    val box = ZcUserTransactions.lotBox(m, items.map(t => Token(ErgoId.create(t.tokenId), t.amount)), lot.erg, lot.terms,
      ownHash)
    ZcSizing.refusal(ctx, box).foreach(r => throw LithosBadRequest(s"the lot box would be $r"))
    val terms = Json.obj("contract" -> "LotAuction", "market" -> m.name, "opening" -> lot.terms(0).toString,
      "floor" -> lot.terms(1).toString, "start" -> lot.terms(2), "end" -> lot.terms(3), "expiry" -> lot.terms(4),
      "refundFeeNanoErg" -> lot.terms(5).toString)
    val warnings = if (m.tokenId.isDefined && lot.terms(5) > 0L)
      Seq(s"the ${lot.terms(5)} nanoERG refund fee goes to the lot's buyer with the rest of its nanoERG") else Seq.empty
    post(ctx, "createLot", "lot", box, terms, warnings, body, matcher(view), send, simulate = false)
  })

  /**
   * POST /sigmafi/zc/bonds/:assetId/fractionalize[/check]: a share mint request holding this wallet's bond unit, whose
   * box id becomes the share token's id once a batcher mints it.
   */
  def fractionalize(assetId: String, body: JsObject, send: Boolean): JsObject = checked("fractionalize", send)(withCtx { ctx =>
    val asset = hexId(assetId)
    val v = view
    val m = matcher(v)
    val budget = newBudget()
    val origin = resolver.origin(asset, budget).getOrElse(refuse(s"$asset was not minted by a standard order"))
    if (origin.kind != ZcKind.Order && origin.kind != ZcKind.PricedOrder) refuse(s"$asset is not a bond unit")
    val market = origin.market.getOrElse(refuse("the bond's market is unknown"))
    val req = ZcDrafts.shareRequestOf(body)
    val live = m.book.bonds.get(asset).map(_.record)
    if (req.auction.isDefined) {
      val held = live.map(_.collateral.size).orElse(m.book.settlements.get(asset).map(_.record.proceeds.size))
      held.filter(_ > ZcSizing.MaxCollateralTokens).foreach(n => refuse(s"the bond holds $n collateral tokens: over " +
        s"${ZcSizing.MaxCollateralTokens}, its Dutch vault could not take a liquidation's proceeds within the node's box " +
        "limit, and no share could be claimed in part. Split it into a plain vault (vault: plain)"))
    }
    val facts = live.map(b => ZcMetadata.BondFacts(market, asset, if (market.tokenId.isEmpty) b.terms(1)
      else b.principalTokens.headOption.fold(0L)(_.amount), b.repayment, b.start, b.maturity,
      ZcMetadata.ruleFields(ZcRules.rule(b.liqHash), b.terms.drop(7), b.liqHash)))
    val metadata = ZcMetadata.shares(market, req.auction, facts)
    val box = ZcUserTransactions.shareRequestBox(asset, market, req.terms, req.auction.isDefined, metadata, ownHash)
    val buyers = req.auction.map { a =>
      m.book.offers.count(o => o.record.market == market && ZcRules.buysShares(o.record) && h1(ctx) < o.record.expiry &&
        a.floorBps >= o.record.terms(9) && a.expiry <= o.record.terms(10))
    }
    val warnings = (if (req.auction.isEmpty) Seq("a plain fractional vault pays holders in kind after a liquidation, a token too " +
      "thin to split going to the last claimant; lend offers do not buy these shares") else Seq.empty) ++ ZcRules.sharesWarning(market, req.auction) ++
      (if (req.terms(0) != ShareCount) Seq(s"a nonstandard share count: zcs1 uses $ShareCount") else Seq.empty)
    val terms = Json.obj("contract" -> (if (req.auction.isDefined) "DutchAuctionMint" else "FractionalMint"), "bondId" -> asset, "market" -> market.name, "shares" -> req.terms(0).toString,
      "pullFeeNanoErg" -> req.terms(1).toString, "mintFeeNanoErg" -> req.terms(2).toString,
      "auction" -> req.auction.map(a => Json.obj("openingBps" -> a.openingBps, "floorBps" -> a.floorBps, "length" -> a.length,
        "expiry" -> a.expiry, "threshold" -> (if (a.threshold == Long.MaxValue) JsNull else JsNumber(a.threshold)))),
      "name" -> metadata.head, "offersBuying" -> buyers)
    post(ctx, "fractionalize", "mintRequest", box, terms, warnings, body, m, send, simulate = false,
      fees = Seq(fee("mint", req.terms(2), "locked"), fee("pull", req.terms(1), "locked")))
  })

  /** POST /sigmafi/zc/wraps[/check]: a wrap request for a token this wallet holds; a batcher mints its receipt. */
  def createWrap(body: JsObject, send: Boolean): JsObject = checked("createWrap", send)(withCtx { ctx =>
    val w = ZcDrafts.wrapOf(body)
    val held = walletHeld(w.tokenId)
    val amount = w.amount.getOrElse(held)
    if (held == 0L) refuse(s"this wallet holds no ${w.tokenId}")
    if (amount < 1L || amount > held) throw LithosBadRequest(s"wrap 1 to $held of ${w.tokenId}")
    val box = ZcUserTransactions.wrapRequestBox(w.tokenId, amount, w.mintFee, w.refreshReserve, ownHash)
    val terms = Json.obj("contract" -> "WrapMint", "tokenId" -> w.tokenId, "amount" -> amount.toString,
      "receiptName" -> ZcMetadata.receipt(w.tokenId, amount).head, "mintFeeNanoErg" -> w.mintFee.toString,
      "refreshReserveNanoErg" -> w.refreshReserve.toString, "refreshes" -> w.refreshReserve / RefreshBounty)
    post(ctx, "createWrap", "wrapRequest", box, terms, Seq.empty, body, matcher(view), send, simulate = false,
      fees = Seq(fee("mint", w.mintFee, "locked"), fee("wrapRefreshReserve", w.refreshReserve, "locked")))
  })

  /** The quote, or the send, of posting `box` from this wallet. */
  private def post(ctx: BlockchainContext, action: String, role: String, box: UTXO, terms: JsObject, warnings: Seq[String],
                   draft: JsObject, m: ZcMatcher, send: Boolean, simulate: Boolean = true,
                   fees: Seq[JsObject] = Seq.empty): JsObject = {
    val pays = Math.addExact(box.value, ZcUserTransactions.TxFee)
    val quote = Json.obj("action" -> action, "at" -> ZcJson.at(m.book).value("at"),
      "paysNanoErgs" -> pays.toString, "paysTokens" -> box.tokens.map(t => tokenJson(t.id.toString, t.amount)),
      "receivesNanoErgs" -> "0", "receivesTokens" -> JsArray(),
      "fees" -> (fee("miner", ZcUserTransactions.TxFee, "spent") +: fees),
      "creates" -> Seq(Json.obj("role" -> role, "contract" -> terms.value.get("contract"), "nanoErg" -> box.value.toString,
        "tokens" -> box.tokens.map(t => tokenJson(t.id.toString, t.amount)))),
      "terms" -> terms, "validFrom" -> ctx.getHeight, "matchesNow" -> (if (!simulate) None else Try(ZcDrafts.simulate(
        Json.obj("draft" -> draft), m, new ZcJson(m, ZcKnown(resolver.knownOrigin, resolver.knownDisclosed,
          _ => false, _ => None)))).toOption),
      "warnings" -> warnings, "refusals" -> JsArray())
    if (!send) quote
    else {
      limit(draft, pays, 0L)
      val (signed, sent) = fundAndSend(ctx, ZcUserTransactions.post(ctx, wallet, box, own))
      result(signed, sent, Some(outputId(signed, 0)), warnings)
    }
  }

  // ─── lending ───────────────────────────────────────────────────────────────

  /**
   * POST /sigmafi/zc/orders/:boxId/fill[/check]: this wallet lends, minting the bond asset to itself. A window order's
   * maturity is the body's `maturity`, else zcs1's default; `reserveNanoErg` funds the liquidation fee reserve.
   */
  def fillOrder(boxId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("fillOrder", send)(withCtx { ctx =>
    val ownAware = send || includeOwn
    val id = hexId(boxId)
    val h = ctx.getHeight.toLong
    val v = view
    val m = matcher(v)
    val box = read(id)
    val order = ZcBoxes.read(box).collect { case o: ZcOrder => o }.getOrElse(throw LithosNotFound(s"$id is not a ZC order"))
    val chosen = long(body, "maturity")
    ZcRules.orderRefusal(order, h, chosen).foreach(r => refuse(r))
    val reserve = long(body, "reserveNanoErg").getOrElse(DefaultReserve)
    if (reserve < MinReserve) throw LithosBadRequest(s"reserveNanoErg must be at least $MinReserve")
    if (chosen.isDefined && !ZcRules.window(order)) throw LithosBadRequest("only a window order lets the lender choose its maturity")
    val maturity = ZcRules.orderMaturity(order, h, chosen).fold(r => refuse(r), identity)
    val principal = ZcRules.resolvePrincipal(order, h, maturity).fold(r => refuse(r), identity)
    val filled = ZcUserTransactions.resolved(order, principal)
    val prospect = ZcBondTerms.prospect(order, h, maturity, principal, reserve)
    val oracle = if (order.guardHash.isEmpty) None else Some(oracleOf(v))
    ZcRules.guardRefusal(order, prospect, oracle, h).foreach(r => refuse(s"the order's fill guard refuses this fill: $r"))
    coverCheck(v, prospect, body, "the bond would start", "Wait for the price, or for the borrower to cancel")
    val snapshot = if (send) Some(fresh(Seq(id) ++ oracle.map(_.box.boxId))) else None
    val borrower = scriptOf(order, pending(v, id), "borrower", ownAware)
    ZcRules.borrowerRefusal(order.market, borrower.propBytes.length).foreach(r => refuse(r))
    val warnings = (if (v.oracle.exists(o => reserveOverLimit(order.market, reserve, order.repayment, o.price)))
      Seq("the fee reserve is worth more than 5% of the repayment. Whoever liquidates the bond keeps it, so it comes off the 10% charge " +
        "a default brings you, and lend offers and series do not buy such a bond") else Seq.empty) ++
      (if (order.market.hasOracle) Seq.empty else Seq("whoever liquidates the bond keeps your fee reserve, and nothing here can tell " +
        "whether it is worth much less than the 10% charge a default brings you")) ++ lendingNotes(prospect) ++
      sigUsdNotes(ctx, prospect, v.oracle, send)
    val auction = auctionNotes(ctx, prospect, send)
    val input = protocolInput(ctx, box)
    val spend = ZcUserTransactions.fillOrder(filled, input, borrower, own, h, maturity, reserve,
      oracle.map(o => dataInput(ctx, o.box.boxId)))
    val competing = m.offerStates(order.market).filter(s => m.evaluate(s, ZcOrderSource(ZcOpen(order, false))).isRight)
      .take(ZcMatcher.MaxOffers).map(_.boxId)
    val terms = Json.obj("assetId" -> id, "market" -> order.market.name, "principal" -> principal.toString,
      "repayment" -> order.repayment.toString, "start" -> h, "maturity" -> maturity,
      "yieldBps" -> yieldBps(BigInt(order.repayment), BigInt(principal), maturity - (h + 1L)),
      "coverBps" -> v.oracle.flatMap(o => ZcRules.cover(prospect, o.price)).map(ratioBps),
      "window" -> ZcRules.orderWindow(order).map { case (lo, hi) => Json.obj("from" -> (h + lo), "to" -> (h + hi)) },
      "feeReserveNanoErg" -> reserve.toString)
    val validThrough = if (order.priced) h + QuoteBlocks else math.min(order.expiry - 2L, maturity - 3L)
    execute(ctx, "fillOrder", Some(order.market), spend, Seq("unit", "bond", "principal"), terms,
      Seq(fee("liquidationReserve", reserve, "locked")), warnings ++ auction, competing, validThrough, body, send, snapshot,
      Seq.empty, Some(id), includeOwn = ownAware, selfOutputIndices = Set(0))
  })

  /**
   * POST /sigmafi/zc/asks/:boxId/buy[/check]: this wallet buys `units` (default all) of an ask. A token claims a bond
   * only once its origin, and for shares their mint, is proven; unproven shares are refused.
   */
  def buyAsk(boxId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("buyAsk", send)(withCtx { ctx =>
    val ownAware = send || includeOwn
    val id = hexId(boxId)
    val h = ctx.getHeight.toLong
    val v = view
    val budget = newBudget()
    val m = new ZcMatcher(ZcMarketBook.of(v), t => resolver.origin(t, budget))
    val box = read(id)
    val ask = ZcBoxes.read(box).collect { case a: ZcAsk => a }.getOrElse(throw LithosNotFound(s"$id is not a ZC ask"))
    val units = long(body, "units").getOrElse(ask.token.amount)
    ZcRules.fillRefusal(ask, units, h).foreach(r => refuse(r))
    val token = ask.token.tokenId
    val claim = m.claimOf(token)
    if (claim.isLeft && m.book.shareVaults.contains(token))
      refuse(s"$token sits in a share vault naming a bond, but no standard share mint minted it: anyone can make such " +
        "a vault, so it claims nothing")
    val named = m.book.pools.get(token).map(_.record)
    named.flatMap(m.unprovenUnits).foreach(r => refuse(r))
    named.filter(p => p.rules != ZcSeries.standardRules(p.market)).foreach(_ => refuse("the series runs rules this client does " +
      "not know, so it cannot say what its units claim"))
    val liveBond = claim.toOption.flatMap(c => m.book.bonds.get(c._1)).map(_.record)
    liveBond.flatMap(b => ZcRules.claimRefusal(ZcBondTerms.of(b))).foreach(r => refuse(r))
    if (m.book.shareVaults.get(token).exists(_.record.dutch))
      liveBond.map(_.collateral.size).filter(_ > ZcSizing.MaxCollateralTokens).foreach(n => refuse(s"the bond behind " +
        s"these shares holds $n collateral tokens: over ${ZcSizing.MaxCollateralTokens}, its Dutch vault could not take " +
        "a liquidation's proceeds within the node's box limit, and no share could be claimed in part"))
    if (ask.priced && !ZcRules.yieldAsk(ask)) refuse("the ask names a pricing expression this client does not know")
    val pricedBond = if (!ask.priced) None
      else Some(ask.pricedAsset.flatMap(a => m.book.bonds.get(a)).map(_.record)
        .getOrElse(refuse("the bond a yield ask prices is not live: it sells only while its bond is")))
    val price = ZcRules.askPrice(ask, units, pricedBond.map(ZcBondTerms.of), h).fold(r => refuse(r), identity)
    liveBond.foreach(b => coverCheck(v, ZcBondTerms.of(b), body, s"bond ${b.boxId} is",
      s"Liquidate it instead: that puts the collateral on sale for its holder, the seller"))
    val oracle = if (ZcRules.saleGuard(ask).isEmpty) None else Some(oracleOf(v))
    pricedBond.flatMap(b => ZcRules.saleGuardRefusal(ask, ZcBondTerms.of(b), oracle, h))
      .foreach(r => refuse(s"the ask's sale guard refuses this sale: $r"))
    val snapshot = if (send) Some(fresh(Seq(id) ++ pricedBond.map(_.boxId) ++ oracle.map(_.box.boxId))) else None
    val seller = scriptOf(ask, pending(v, id), "seller", ownAware)
    val spend = ZcUserTransactions.buyAsk(ask, protocolInput(ctx, box), seller, units, price,
      pricedBond.map(b => dataInput(ctx, b.boxId)), oracle.map(o => dataInput(ctx, o.box.boxId)))
    val warnings = named.fold(claim.swap.toOption.map(r => s"the token is not a proven bond unit or shares ($r): it claims nothing").toSeq)(
      unitNotes(m, _, units, selling = false)) ++ claim.toOption.flatMap(c => m.book.settlements.get(c._1)).map(_.record).filter(_.liquidated)
        .map(s => settledNote(s, h)).toSeq ++ liveBond.map(ZcBondTerms.of).toSeq.flatMap(b => lendingNotes(b) ++ sigUsdNotes(ctx, b, v.oracle, send) ++
        auctionNotes(ctx, b, send))
    val terms = Json.obj("tokenId" -> token, "units" -> units.toString, "price" -> price.toString, "market" -> ask.market.name,
      "bondId" -> claim.toOption.map(_._1), "unitsPerBond" -> claim.toOption.map(_._2.toString),
      "yieldBps" -> liveBond.filter(_.market == ask.market).flatMap(b => claim.toOption.flatMap(c => yieldBps(BigInt(b.repayment) * units / c._2,
        BigInt(price), b.maturity - (h + 1L))))) ++ seriesOf(m, named, units)
    val competing = m.source(ZcOpen(ask, false)).toOption.toSeq.flatMap(src =>
      m.offerStates(ask.market).filter(s => m.evaluate(s, src).isRight).take(ZcMatcher.MaxOffers).map(_.boxId))
    execute(ctx, "buyAsk", Some(ask.market), spend, Seq("payout", "continuation"), terms, Seq.empty, warnings, competing,
      if (ask.priced) h + QuoteBlocks else ask.expiry - 2L, body, send, snapshot, Seq.empty, None, includeOwn = ownAware)
  })

  /** POST /sigmafi/zc/lots/:boxId/buy[/check]: this wallet buys a lot whole at the current price. */
  def buyLot(boxId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("buyLot", send)(withCtx { ctx =>
    val ownAware = send || includeOwn
    val id = hexId(boxId)
    val h = ctx.getHeight.toLong
    val v = view
    val box = read(id)
    val lot = ZcBoxes.read(box).collect { case l: ZcLot => l }.getOrElse(throw LithosNotFound(s"$id is not a ZC lot"))
    if (!ZcRules.lotValid(lot)) refuse("the lot's terms are malformed, so only its seller can cancel it")
    lot.market.tokenId.filter(id => lot.box.assets.exists(_.tokenId == id)).foreach(id =>
      refuse(s"the lot holds $id, the currency it is paid in, which its contract cannot sell: only its seller can cancel it"))
    if (h + 1L >= lot.expiry) refuse(s"the lot expired at height ${lot.expiry}")
    val price = ZcRules.lotPrice(lot, h)
    val snapshot = if (send) Some(fresh(Seq(id))) else None
    val seller = scriptOf(lot, pending(v, id), "seller", ownAware)
    val spend = ZcUserTransactions.buyLot(lot, protocolInput(ctx, box), seller, price)
    val terms = Json.obj("price" -> price.toString, "market" -> lot.market.name,
      "items" -> lot.box.assets.map(a => tokenJson(a.tokenId, a.amount)),
      "nanoErg" -> (if (lot.market.tokenId.isEmpty) "0" else lot.box.value.toString))
    execute(ctx, "buyLot", Some(lot.market), spend, Seq("payout"), terms, Seq.empty, Seq.empty, Seq.empty, lot.expiry - 2L,
      body, send, snapshot, Seq.empty, None, includeOwn = ownAware)
  })

  // ─── borrowing ─────────────────────────────────────────────────────────────

  /**
   * POST /sigmafi/zc/bonds/:assetId/repay[/check]: repay before maturity. `fromCollateral` ("max" or a raw amount)
   * keeps that much of the repayment asset back from the collateral, which needs this wallet to be the borrower.
   */
  def repay(assetId: String, body: JsObject, send: Boolean): JsObject = checked("repay", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val (bond, box) = liveBond(v, assetId)
    if (h + 1L >= bond.maturity) refuse(s"the bond matures at height ${bond.maturity}: repayment is closed, liquidation is open")
    val most = ZcUserTransactions.repayableFromCollateral(bond)
    val kept = (body \ "fromCollateral").toOption.filterNot(_ == JsNull) match {
      case None => 0L
      case Some(JsString("max")) => most
      case Some(_) => long(body, "fromCollateral").getOrElse(0L)
    }
    if (kept < 0L || kept > most) throw LithosBadRequest(s"fromCollateral must be 0 to $most")
    val borrowerOwn = walletHashes.get(bond.borrowerHash)
    if (kept > 0L && borrowerOwn.isEmpty) refuse("only the borrower may repay from the collateral: it needs their box")
    val snapshot = if (send) Some(fresh(Seq(bond.boxId))) else None
    val auth = if (kept == 0L) None else Option(authorize(ctx, borrowerOwn.get, snapshot))
    try {
      val borrower = borrowerOwn.getOrElse(scriptOf(bond, pending(v, bond.boxId), "borrower"))
      val authInput = if (kept == 0L) None
        else Some(auth.map(_.inputs.head).getOrElse(UTXO(borrowerOwn.get, ZcBoxes.MinBox).toDummyInput(ctx)))
      val spend = ZcUserTransactions.repay(bond, protocolInput(ctx, box), borrower, kept, authInput)
      val warnings = if (bond.maturity - h <= 2L) Seq("two blocks or fewer remain: if the repayment lands at maturity it " +
        "fails, and the bond can be liquidated") else Seq.empty
      val terms = Json.obj("assetId" -> bond.asset, "bondBoxId" -> bond.boxId, "repayment" -> bond.repayment.toString,
        "fromCollateral" -> kept.toString, "maturity" -> bond.maturity, "market" -> bond.market.name,
        "collateralBack" -> Json.obj("nanoErg" -> spend.outputs(1).value.toString,
          "tokens" -> spend.outputs(1).tokens.map(t => tokenJson(t.id.toString, t.amount))))
      execute(ctx, "repay", Some(bond.market), spend, Seq("vault", "collateral"), terms,
        Seq(fee("liquidationReserve", bond.feeReserve, "refundable")), warnings, Seq.empty, bond.maturity - 2L, body, send,
        snapshot, auth.toSeq, None, ownInputs = authInput.toSeq)
    } catch { case NonFatal(ex) => auth.foreach(_.release()); throw ex }
  })

  /**
   * POST /sigmafi/zc/bonds/:assetId/recollateralize[/check]: add ERG, more of a token the bond holds, or a token bond's
   * repayment token, at most once per 60 blocks. Needs this wallet to be the borrower.
   */
  def recollateralize(assetId: String, body: JsObject, send: Boolean): JsObject = checked("recollateralize", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val (bond, box) = liveBond(v, assetId)
    val erg = long(body, "nanoErg").getOrElse(0L)
    val added = ZcDrafts.tokensOf(body \ "tokens")
    if (erg < 0L) throw LithosBadRequest("nanoErg cannot be negative")
    if (erg == 0L && added.isEmpty) throw LithosBadRequest("add something: nanoErg or tokens")
    if (added.map(_.tokenId).distinct.size != added.size) throw LithosBadRequest("list each token once")
    added.filterNot(t => bond.collateral.exists(_.tokenId == t.tokenId)).foreach { t =>
      if (!bond.market.tokenId.contains(t.tokenId))
        throw LithosBadRequest(s"the bond does not hold ${t.tokenId}: it takes only more of its own tokens, or its repayment token")
    }
    if ((bond.collateral.map(_.tokenId) ++ added.map(_.tokenId)).distinct.size > ZcSizing.MaxCollateralTokens)
      refuse(s"the bond already holds ${bond.collateral.size} collateral tokens, and no lend offer takes one with over " +
        s"${ZcSizing.MaxCollateralTokens}: add ERG, or more of a token it holds")
    if (h + 1L >= bond.maturity) refuse(s"the bond matures at height ${bond.maturity}: it can no longer take collateral")
    val from = bond.box.creationHeight.toLong + RecollateralizeWait
    if (h < from) refuse(s"the bond last moved at height ${bond.box.creationHeight}; it takes collateral again from height $from")
    val borrower = walletHashes.getOrElse(bond.borrowerHash, refuse("only the borrower may add collateral: it needs their box"))
    val snapshot = if (send) Some(fresh(Seq(bond.boxId))) else None
    val auth = if (send) authorize(ctx, borrower, snapshot) else { requireAuth(borrower); null }
    try {
      val authInput = Option(auth).map(_.inputs.head).getOrElse(UTXO(borrower, ZcBoxes.MinBox).toDummyInput(ctx))
      val spend = ZcUserTransactions.recollateralize(bond, protocolInput(ctx, box), authInput, erg,
        added.map(t => Token(ErgoId.create(t.tokenId), t.amount)), h.toInt)
      val after = spend.outputs.head
      val cover = v.oracle.flatMap(o => ZcRules.cover(ZcBondTerms.of(bond).copy(collateralErg = after.value - bond.feeReserve,
        collateral = after.tokens.drop(1).map(t => NodeAsset(t.id.toString, t.amount))), o.price)).map(ratioBps)
      val terms = Json.obj("assetId" -> bond.asset, "bondBoxId" -> bond.boxId, "addsNanoErg" -> erg.toString,
        "addsTokens" -> added.map(t => tokenJson(t.tokenId, t.amount)), "coverBpsAfter" -> cover,
        "nextFrom" -> (h + RecollateralizeWait))
      val limitMarket = if (bond.market.tokenId.exists(id => added.exists(_.tokenId == id))) Some(bond.market) else None
      execute(ctx, "recollateralize", limitMarket, spend, Seq("bond"), terms, Seq.empty, Seq.empty, Seq.empty,
        bond.maturity - 2L, body, send, snapshot, Option(auth).toSeq, None, ownInputs = Seq(authInput))
    } catch { case NonFatal(ex) => Option(auth).foreach(_.release()); throw ex }
  })

  /**
   * POST /sigmafi/zc/bonds/:assetId/liquidate[/check]: anyone, on any bond, from maturity on, or before it while the bond's cover is
   * under its own oracle ratio at a fresh enough oracle. This wallet keeps the fee reserve. The collateral goes on sale from the
   * lender's vault, or is divided at once when it needs no buyer.
   */
  def liquidate(assetId: String, body: JsObject, send: Boolean): JsObject = checked("liquidate", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val (bond, box) = liveBond(v, assetId)
    val matured = h >= bond.maturity
    val rule = ZcRules.rule(bond.liqHash)
    val facts = ZcBondTerms.of(bond)
    val early = !matured && ZcRules.earlyTerms(facts).isDefined
    val (does, oracle) = ZcRules.liquidationFor(facts, h, h + 1L, if (early) Some(oracleOf(v)) else None).fold(why => refuse(why), identity)
    val snapshot = if (send) Some(fresh(Seq(bond.boxId) ++ oracle.map(_.box.boxId))) else None
    // Only a part due at once has to be paid. A sale names the script, which whoever ends it finds in the bond's fill if not here
    val borrower = does match {
      case s: ZcSettleNow => s.back.map(_ => scriptOf(bond, pending(v, bond.boxId), "borrower"))
      case _: ZcStartSale => knownScript(bond, pending(v, bond.boxId))
    }
    val spend = ZcUserTransactions.liquidate(ctx, bond, protocolInput(ctx, box), does, borrower,
      oracle.map(o => dataInput(ctx, o.box.boxId)), h.toInt)
    val kept = bond.box.value - spend.outputs.map(_.value).sum
    val started = does match { case s: ZcStartSale => Some(s); case _ => None }
    val terms = Json.obj("assetId" -> bond.asset, "bondBoxId" -> bond.boxId, "rule" -> rule.name, "matured" -> matured,
      "feeReserveNanoErg" -> bond.feeReserve.toString,
      "coverBps" -> v.oracle.flatMap(o => ZcRules.cover(facts, o.price)).map(ratioBps),
      "whole" -> (does match { case s: ZcSettleNow => s.whole; case _ => false }), "debt" -> debtOf(bond.repayment).toString,
      "startsSale" -> started.isDefined, "saleStartBps" -> started.map(_.start),
      "saleDownAt" -> started.map(s => h + ZcSalePricing.blocksToDebt(bond.repayment, s.start)),
      "toLender" -> boxJson(spend.outputs.head, drop = 1), "toBorrower" -> spend.outputs.lift(1).map(boxJson(_, drop = 0)))
    // A sale has to land within 8 blocks of its start, and anything else within 15 of its stamp
    val validThrough = if (oracle.isDefined) h + 1L else h + (if (started.isDefined) SaleStartBlocks else ZcSalePricing.StampAge) - 1L
    execute(ctx, "liquidate", None, spend, Seq("vault", "borrower"), terms, Seq.empty,
      if (kept <= ZcUserTransactions.TxFee) Seq("the fee reserve does not cover the miner fee: this wallet pays the rest")
      else Seq.empty, Seq.empty, validThrough, body, send, snapshot, Seq.empty, None)
  })

  /**
   * POST /sigmafi/zc/bonds/:assetId/collateral/buy[/check]: buys part of a defaulted loan's collateral on sale, at its price now. The
   * body names a part, and by default it is what ends the sale: the lender's vault then holds the debt, and the borrower gets the rest
   * of the collateral. Anyone may buy, the borrower too.
   */
  def buyCollateral(assetId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("buyCollateral", send)(withCtx { ctx =>
    val ownAware = send || includeOwn
    val h = ctx.getHeight.toLong
    val v = view
    val (vault, box) = settledBond(v, assetId)
    val sale = vault.state match {
      case ZcVaultState.Selling(terms) => ZcLoanSale(vault, terms)
      case ZcVaultState.Unknown => refuse("the collateral is on sale by a rule this client does not know, so it cannot say what it costs")
      case ZcVaultState.Plain => refuse("nothing is for sale: " + (if (vault.liquidated) "the sale is over, or the collateral needed none" else "the loan was repaid"))
    }
    val part = sale.asked(h, ZcDrafts.takeOf(body)).fold(why => refuse(why), identity)
    // What the sale leaves comes back to a borrower who buys, so a purchase that takes nothing still pays for them
    val mine = ownAware && walletHashes.contains(sale.terms.borrowerHash)
    if (!mine && part.takes.isEmpty && part.takesErg <= 0L)
      refuse("nothing in the lot can be divided, so a purchase this small takes nothing. Set all to buy everything left")
    val snapshot = if (send) Some(fresh(Seq(vault.boxId))) else None
    val borrower = if (ZcPartTransactions.back(part).isDefined) Some(scriptOf(vault, pending(v, vault.boxId), "borrower", ownAware))
      else knownScript(vault, pending(v, vault.boxId), ownAware)
    val spend = ZcPartTransactions.spend(ctx, part, protocolInput(ctx, box), borrower, h.toInt)
    val terms = Json.obj("assetId" -> vault.asset, "vaultBoxId" -> vault.boxId) ++ partJson(part) ++ Json.obj("debt" -> sale.terms.debt.toString,
      "toLender" -> (if (part.ends) Some(boxJson(spend.outputs.head, drop = 1)) else None),
      "toBorrower" -> spend.outputs.lift(1).map(boxJson(_, drop = 0)))
    val warnings = Seq((if (h < sale.terms.downAt) s"the price falls until height ${sale.terms.downAt}, and " else "") + "anyone may buy first") ++ undivided(part) ++
      (if (mine) Seq("this wallet borrowed this loan: what the sale leaves over the debt comes back to it") else Seq.empty)
    execute(ctx, "buyCollateral", Some(sale.market), spend, Seq("vault", "borrower"), terms,
      Seq.empty, warnings, Seq.empty, sale.lastLanding(h) - 1L, body, send, snapshot, Seq.empty, None, includeOwn = ownAware)
  })

  /** What a purchase of `p` pays and takes, and what it leaves on sale. `left` counts the original lot in billionths. */
  private def partJson(p: ZcPart): JsObject = Json.obj("market" -> p.market.name, "price" -> p.pay.toString, "left" -> p.sale.left,
    "leftAfter" -> p.after, "ends" -> p.ends, "raisedAfter" -> p.raised.toString,
    "gets" -> Json.obj("nanoErg" -> p.takesErg.toString, "tokens" -> p.takes.map(t => tokenJson(t.tokenId, t.amount))))

  /** What to say of the things a purchase of `p` is too small to take any of. */
  private def undivided(p: ZcPart): Seq[String] = {
    val got = p.takes.map(_.tokenId).toSet
    val none = if (p.after == 0L) Seq.empty else p.sale.lot.map(_.tokenId).filterNot(got)
    if (none.isEmpty) Seq.empty
    else Seq(s"this purchase takes none of ${none.mkString(", ")}: it is too small to divide them. An NFT comes only with everything left, with all")
  }

  /**
   * POST /sigmafi/zc/bonds/:assetId/extinguish[/check]: closes a live bond directly by burning all three bond units
   * (the two locked in the bond plus the circulating unit this wallet holds). Needs this wallet to be the borrower,
   * works at any height, and sweeps collateral and the fee reserve straight to the borrower without BondVault.
   */
  def extinguish(assetId: String, body: JsObject, send: Boolean): JsObject = checked("extinguish", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val m = matcher(v)
    val (bond, box) = liveBond(v, assetId)
    val borrower = walletHashes.getOrElse(bond.borrowerHash, refuse("only the borrower may extinguish a bond: it needs their box"))
    if (walletHeld(bond.asset) < 1L) {
      val sharesHint = m.book.shareVaults.values.find(_.record.bondAsset == bond.asset)
        .filter(sv => walletHeld(sv.record.shareId) > 0L)
        .map(sv => s"; this wallet holds shares of ${sv.record.shareId} — final-claim all ${sv.record.outstanding} shares first to recover the bond unit")
        .getOrElse("")
      refuse(s"this wallet does not hold bond unit ${bond.asset}$sharesHint")
    }
    val snapshot = if (send) Some(fresh(Seq(bond.boxId))) else None
    val auth = if (send) authorize(ctx, borrower, snapshot, preferToken = Some(bond.asset)) else { requireAuth(borrower); null }
    try {
      val authInput = Option(auth).map(_.inputs.head)
        .getOrElse(UTXO(borrower, ZcBoxes.MinBox, Seq(Token(ErgoId.create(bond.asset), 1L))).toDummyInput(ctx))
      val spend = ZcUserTransactions.extinguish(bond, protocolInput(ctx, box), authInput, borrower)
      val warnings =
        if (h >= bond.maturity)
          Seq("the bond has reached maturity and can be liquidated by anyone: extinguishing races any liquidation")
        else if (v.oracle.exists(o => ZcRules.belowOwnRatio(ZcBondTerms.of(bond), o.price)))
          Seq("the bond is under its liquidation ratio and can be liquidated by anyone: extinguishing races any liquidation")
        else Seq.empty
      val returnedErg = math.max(0L, bond.box.value - ZcUserTransactions.TxFee)
      val terms = Json.obj("assetId" -> bond.asset, "bondBoxId" -> bond.boxId, "market" -> bond.market.name,
        "repayment" -> bond.repayment.toString, "feeReserveNanoErg" -> bond.feeReserve.toString,
        "returns" -> Json.obj("nanoErg" -> returnedErg.toString,
          "tokens" -> bond.collateral.map(a => tokenJson(a.tokenId, a.amount))))
      execute(ctx, "extinguish", None, spend, Seq.empty, terms, Seq.empty, warnings, Seq.empty, Long.MaxValue,
        body, send, snapshot, Option(auth).toSeq, None, ownInputs = Seq(authInput))
    } catch { case NonFatal(ex) => Option(auth).foreach(_.release()); throw ex }
  })

  /** What output `u` pays, leaving out its first `drop` tokens. */
  private def boxJson(u: UTXO, drop: Int): JsObject = Json.obj("nanoErg" -> u.value.toString,
    "tokens" -> u.tokens.drop(drop).map(t => tokenJson(t.id.toString, t.amount)))

  // ─── claims ────────────────────────────────────────────────────────────────

  /**
   * POST /sigmafi/zc/claims/:tokenId[/check]: claim a settled bond with its unit, burning all three, or with shares:
   * `units` of them (default all held). Holding every outstanding share is a final claim.
   */
  def claim(tokenId: String, body: JsObject, send: Boolean): JsObject = checked("claim", send)(withCtx { ctx =>
    val token = hexId(tokenId)
    val h = ctx.getHeight.toLong
    val v = view
    val m = matcher(v)
    def settlements = v.book.holding(token).flatMap(e => v.record(e.boxId)).collect { case (s: ZcSettlement, false) => s }
    // The orders of clients up to 1.1.1 are not pinned here, so nothing proves their bonds. Their vault gives all it holds to
    // whoever burns the unit, so claiming from it costs the unit alone
    val origin = resolver.origin(token, newBudget())
    val kind = origin.map(_.kind).getOrElse(if (settlements.exists(_.script.earlier)) ZcKind.Order
      else refuse(s"$token is not a proven bond unit or shares"))
    val market = origin.flatMap(_.market)
    kind match {
      case ZcKind.Order | ZcKind.PricedOrder =>
        if (m.book.bonds.contains(token)) refuse("the bond is live: it has not been repaid or liquidated yet")
        val settled = settlements
        if (settled.isEmpty) refuse("no confirmed settlement holds this bond's reserve yet")
        settled.find(!_.collectable(h)).foreach(s => refuse(onSaleText(s), Seq("collateralSale")))
        if (walletHeld(token) < 1L) refuse(s"this wallet does not hold bond unit $token")
        val snapshot = if (send) Some(fresh(settled.map(_.boxId))) else None
        val boxes = readAll(settled.map(_.boxId))
        val spend = ZcUserTransactions.claimUnit(token, settled.zip(boxes.map(b => protocolInput(ctx, b))), own, h)
        val sale = settled.flatMap(_.sale).headOption
        val terms = Json.obj("tokenId" -> token, "kind" -> "bondUnit", "final" -> true,
          "liquidated" -> settled.exists(_.liquidated), "settlements" -> settled.map(_.boxId),
          "endsSale" -> sale.isDefined,
          "payout" -> Json.obj("nanoErg" -> (settled.map(_.box.value).sum - ZcUserTransactions.TxFee).toString,
            "tokens" -> settled.flatMap(_.proceeds).map(a => tokenJson(a.tokenId, a.amount))))
        val warnings = sale.toSeq.map(t => s"nobody has bought all of the collateral yet: this ends its sale, and takes what it raised and what is left. " +
          s"A buyer would still pay up to ${amountText(debtOf(t.repayment), t.market)} in all")
        execute(ctx, "claim", market, spend, Seq.empty, terms, Seq.empty, warnings, Seq.empty, Long.MaxValue, body, send,
          snapshot, Seq.empty, None)
      case ZcKind.FractionalMint | ZcKind.DutchAuctionMint =>
        val vault = m.book.shareVaults.get(token).map(_.record).getOrElse(refuse(s"no share vault holds the reserve of $token"))
        m.claimOf(token).left.foreach(r => refuse(s"the shares are not proven: $r"))
        val held = walletHeld(token)
        if (held == 0L) refuse(s"this wallet holds none of $token")
        val asked = long(body, "units")
        val burned = asked.getOrElse(held)
        if (burned < 1L || burned > held) throw LithosBadRequest(s"claim 1 to $held shares")
        val finalClaim = burned >= vault.outstanding
        if (finalClaim && held < vault.outstanding) refuse(s"a final claim burns all ${vault.outstanding} outstanding shares")
        if (!finalClaim && vault.holding)
          refuse("the bond has not settled into the vault yet: it needs a pull first, or a final claim with every share",
            if (m.book.settlements.contains(vault.bondAsset)) Seq("pull") else Seq.empty)
        if (!finalClaim && ZcRules.auctionOpen(vault) && h < ZcRules.claimableFrom(vault))
          refuse(s"the vault's auction runs until height ${ZcRules.claimableFrom(vault)}; claims wait for it", Seq("auction"))
        val snapshot = if (send) Some(fresh(Seq(vault.boxId))) else None
        val spend = ZcUserTransactions.claimShares(ctx, vault, protocolInput(ctx, read(vault.boxId)), burned, own)
        val rounded = if (finalClaim) Seq.empty else vault.box.assets.drop(1)
          .filter(t => BigInt(t.amount) * burned / vault.outstanding == 0)
          .map(t => s"this claim takes none of ${t.tokenId} (${t.amount} held); claim at least " +
            s"${(BigInt(vault.outstanding) + t.amount - 1) / t.amount} shares to receive some")
        val terms = Json.obj("tokenId" -> token, "kind" -> "shares", "final" -> finalClaim, "units" -> burned.toString,
          "outstanding" -> vault.outstanding.toString, "vaultBoxId" -> vault.boxId,
          "payout" -> Json.obj("nanoErg" -> spend.outputs.head.value.toString,
            "tokens" -> spend.outputs.head.tokens.map(t => tokenJson(t.id.toString, t.amount))))
        val shareMarket = market
          .orElse(if (vault.dutch) ZcMarket.of(ZcRules.vaultCurrency(vault)) else None)
          .orElse(resolver.origin(vault.bondAsset, newBudget()).flatMap(_.market))
        execute(ctx, "claim", shareMarket, spend, Seq("payout", "vault"), terms, Seq.empty, rounded, Seq.empty, Long.MaxValue, body,
          send, snapshot, Seq.empty, None)
      case _ => refuse(s"$token is not a bond unit or shares")
    }
  })

  // ─── shares and auctions ───────────────────────────────────────────────────

  /**
   * POST /sigmafi/zc/mints/:boxId[/check]: anyone runs a pending share mint or wrap mint and keeps its fee less the
   * miner fee. A wrap mint is its transaction's only input.
   */
  def mint(boxId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("mint", send)(withCtx { ctx =>
    val ownAware = send || includeOwn
    val id = hexId(boxId)
    val v = view
    val box = read(id)
    ZcBoxes.read(box) match {
      case Some(req: ZcShareRequest) =>
        val Seq(n, pullFee, mintFee) = req.terms.take(3)
        if (n < 1L || n > 1000000000L || pullFee < MinBatchingFee || mintFee < MinBatchingFee ||
          BigInt(pullFee) + mintFee + 2L * ZcBoxes.MinBox > BigInt(box.value) ||
          (req.dutch.isDefined && !ZcRules.auctionTermsValid(req.terms)))
          refuse("the request's terms are outside what a mint can take, so only its owner can cancel it")
        val stateId = req.dutch.map(_ => v.book.stateOf(req.bondAsset).map(_.record)
          .getOrElse(refuse(s"no live bond or settlement holds the reserve of ${req.bondAsset}")))
        val snapshot = if (send) Some(fresh(Seq(id) ++ stateId.map(_.boxId))) else None
        val state = stateId.map {
          case b: ZcBond => (dataInput(ctx, b.boxId), b.repayment, None)
          case s: ZcSettlement =>
            val spent = Try(executionNode.indexedBoxById(s.bondBoxId)).toOption.flatMap(_.toOption).flatten
              .getOrElse(throw LithosUnavailable("the node's index has no record of the settled bond box"))
            val repayment = ZcBoxes.read(spent.box).collect { case b: ZcBond => b.repayment }
              .getOrElse(refuse("the settled bond box does not read as a bond"))
            val bytes = SigmaFiBoxes.input(spent.box, ctx).map(_.bytes)
              .getOrElse(throw LithosUnavailable("the settled bond box could not be rebuilt"))
            (dataInput(ctx, s.boxId), repayment, Some(bytes))
          case _ => refuse("the bond's reserve is in neither a bond nor a settlement")
        }
        val owner = scriptOf(req, pending(v, id), "share owner", ownAware)
        val spend = ZcUserTransactions.mintShares(req, protocolInput(ctx, box), owner, state)
        val terms = Json.obj("kind" -> "shares", "requestBoxId" -> id, "shareTokenId" -> req.shareId, "shares" -> n.toString,
          "bondId" -> req.bondAsset, "mintFeeNanoErg" -> mintFee.toString)
        execute(ctx, "mint", None, spend, Seq("shares", "vault"), terms, Seq(fee("mint", mintFee, "earned")), Seq.empty,
          Seq.empty, Long.MaxValue, body, send, snapshot, Seq.empty, None, includeOwn = ownAware)
      case Some(req: ZcWrapRequest) =>
        if (req.mintFee < MinBatchingFee || req.mintFee > box.value - 2L * ZcBoxes.MinBox)
          refuse("the request's mint fee leaves too little for the receipt and vault: only its owner can cancel it")
        if (req.mintFee - ZcUserTransactions.TxFee < 0L) refuse("the mint fee does not cover the miner fee")
        val snapshot = if (send) Some(fresh(Seq(id))) else None
        val owner = scriptOf(req, pending(v, id), "wrap owner", ownAware)
        val spend = ZcUserTransactions.mintWrap(req, protocolInput(ctx, box), owner)
        val terms = Json.obj("kind" -> "wrap", "requestBoxId" -> id, "receiptId" -> req.receiptId,
          "tokenId" -> req.wrapped.tokenId, "amount" -> req.wrapped.amount.toString, "mintFeeNanoErg" -> req.mintFee.toString)
        execute(ctx, "mint", None, spend, Seq("receipt", "vault"), terms, Seq(fee("mint", req.mintFee, "earned")), Seq.empty,
          Seq.empty, Long.MaxValue, body, send, snapshot, Seq.empty, None, includeOwn = ownAware)
      case _ => throw LithosNotFound(s"$id is not a share or wrap mint request")
    }
  })

  /** POST /sigmafi/zc/vaults/:boxId/pull[/check]: anyone pulls a settled bond into its share vault for the pull fee. */
  def pull(boxId: String, body: JsObject, send: Boolean): JsObject = checked("pull", send)(withCtx { ctx =>
    val id = hexId(boxId)
    val h = ctx.getHeight.toLong
    val v = view
    val box = read(id)
    val vault = ZcBoxes.read(box).collect { case s: ZcShareVault => s }.getOrElse(throw LithosNotFound(s"$id is not a share vault"))
    if (!vault.holding) refuse("the vault has already pulled its bond's settlement")
    if (vault.pullFee < 0L || vault.pullFee > box.value) refuse("the vault's pull fee is out of bounds")
    val source = v.book.stateOf(vault.bondAsset).map(_.record).collect { case s: ZcSettlement => s }
      .getOrElse(refuse(s"bond ${vault.bondAsset} has not been repaid or liquidated yet"))
    if (source.script.earlier) refuse("the bond settled into the vault of clients up to 1.1.1, which this share vault cannot collect from")
    if (!source.collectable(h)) refuse(onSaleText(source), Seq("collateralSale"))
    val snapshot = if (send) Some(fresh(Seq(id, source.boxId))) else None
    val spend = ZcUserTransactions.pull(ctx, vault, protocolInput(ctx, box), source, protocolInput(ctx, read(source.boxId)), h)
    val state = spend.outputs.head.registers.lift(2).map(_.getValue).collect { case b: java.lang.Byte => b.intValue }
    val terms = Json.obj("vaultBoxId" -> id, "bondId" -> vault.bondAsset, "settlementBoxId" -> source.boxId,
      "liquidated" -> source.liquidated, "state" -> (if (vault.dutch) state else None), "pullFeeNanoErg" -> vault.pullFee.toString,
      "endsSale" -> source.sale.isDefined)
    // An auction the pull opens has to land within 8 blocks of its start
    execute(ctx, "pull", None, spend, Seq("vault"), terms, Seq(fee("pull", vault.pullFee, "earned")), Seq.empty, Seq.empty,
      if (vault.dutch && source.liquidated) h + SaleStartBlocks - 1L else Long.MaxValue, body, send, snapshot, Seq.empty, None)
  })

  /**
   * POST /sigmafi/zc/vaults/:boxId/buy[/check]: buy from an open vault auction, by default all that is left. State 1 sells its lot in
   * parts. State 4 sells the items too thin to split alone, together.
   */
  def buyVault(boxId: String, body: JsObject, send: Boolean): JsObject = checked("buyVault", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val box = vaultNow(v, hexId(boxId))
    val vault = ZcBoxes.read(box).collect { case s: ZcShareVault => s }.getOrElse(throw LithosNotFound(s"${hexId(boxId)} is not a share vault"))
    if (!ZcRules.auctionOpen(vault)) refuse("the vault has no open auction")
    val excess = ZcRules.excessAuction(vault)
    if (excess && h + 1L >= ZcRules.claimableFrom(vault))
      refuse(s"the auction ends at height ${ZcRules.claimableFrom(vault)}: holders claim the lot in kind from then on")
    val market = ZcMarket.of(ZcRules.vaultCurrency(vault))
      .getOrElse(refuse("the vault's currency is not a market this client knows"))
    val sale = ZcVaultAuction(vault, market)
    val part = sale.asked(h, ZcDrafts.takeOf(body)).fold(why => refuse(why), identity)
    if (part.takes.isEmpty && part.takesErg <= 0L)
      refuse("nothing in the lot can be divided, so a purchase this small takes nothing. Set all to buy everything left")
    val snapshot = if (send) Some(fresh(Seq(vault.boxId))) else None
    val spend = ZcPartTransactions.spend(ctx, part, protocolInput(ctx, box), None, h.toInt)
    val terms = Json.obj("vaultBoxId" -> vault.boxId, "kind" -> (if (excess) "excess" else "floor"),
      "pays" -> part.pay.toString, "vaultHoldsAfter" -> part.raised.toString) ++ partJson(part)
    execute(ctx, "buyVault", Some(market), spend, Seq("vault"), terms, Seq.empty, undivided(part), Seq.empty,
      through(sale.lastLanding(h)), body, send, snapshot, Seq.empty, None)
  })

  /** Which `validThrough` a purchase that may land up to height `last` has. */
  private def through(last: Long): Long = if (last == Long.MaxValue) last else last - 1L

  /**
   * The share vault `id` names, by its box or its share token. Every purchase makes a new box, so one that is gone is followed by the
   * shares it held.
   */
  private def vaultNow(v: ZcView, id: String): NodeBox = {
    val book = ZcMarketBook.of(v)
    def current(share: String): Option[NodeBox] = book.shareVaults.get(share).map(o => read(o.boxId))
    current(id).getOrElse(executionNode.boxesWithPoolByIds(Seq(id)) match {
      case Success(found) if found.nonEmpty => found.head
      case Success(_) => spentRecord(id).collect { case s: ZcShareVault => s.shareId }.flatMap(current)
        .getOrElse(throw LithosNotFound(s"no unspent box has id $id"))
      case Failure(ex) => throw LithosUnavailable(s"could not read box $id from the node: ${ex.getMessage}", ex)
    })
  }

  /** The ZC box `id` was, by the node's index, when it is spent. */
  private def spentRecord(id: String): Option[ZcRecord] =
    Try(executionNode.indexedBoxById(id)).toOption.flatMap(r => Option(r)).flatMap(_.toOption).flatten.flatMap(b => ZcBoxes.read(b.box))

  /** POST /sigmafi/zc/wraps/:receiptId/unwrap[/check]: burn all three receipts and take the wrapped token back. */
  def unwrap(receiptId: String, body: JsObject, send: Boolean): JsObject = checked("unwrap", send)(withCtx { ctx =>
    val receipt = hexId(receiptId)
    val v = view
    val m = matcher(v)
    val vault = m.book.wrapVaults.get(receipt).map(_.record).getOrElse(refuse(s"no wrap vault holds the reserve of $receipt"))
    if (!resolver.origin(receipt, newBudget()).exists(_.kind == ZcKind.WrapMint)) refuse(s"$receipt is not a proven wrap receipt")
    if (walletHeld(receipt) < 1L) refuse(s"this wallet does not hold receipt $receipt")
    val snapshot = if (send) Some(fresh(Seq(vault.boxId))) else None
    val spend = ZcUserTransactions.unwrap(vault, protocolInput(ctx, read(vault.boxId)), own)
    val terms = Json.obj("receiptId" -> receipt, "vaultBoxId" -> vault.boxId, "tokenId" -> vault.wrapped.tokenId,
      "amount" -> vault.wrapped.amount.toString, "nanoErg" -> vault.box.value.toString)
    execute(ctx, "unwrap", None, spend, Seq.empty, terms, Seq.empty, Seq.empty, Seq.empty, Long.MaxValue, body, send,
      snapshot, Seq.empty, None)
  })

  // ─── series pools ──────────────────────────────────────────────────────────

  /** The open series with units `seriesId`, proven by its mint, as the node holds its pool now, and its loans. */
  private def seriesPool(v: ZcView, seriesId: String): (ZcSeriesPool, NodeBox, Vector[(ZcSeriesSlot, ZcLoanState)]) = {
    val id = hexId(seriesId)
    val book = ZcMarketBook.of(v)
    val known = book.pools.getOrElse(id, throw LithosNotFound(s"no open series has units $id")).record
    ZcSeries.originRefusal(known, resolver.origin(id, newBudget())).foreach(why => refuse(why))
    val box = read(known.boxId)
    val pool = ZcBoxes.read(box).collect { case p: ZcSeriesPool if p.unitId == id => p }.getOrElse(throw LithosNotFound(s"${known.boxId} is not a series pool"))
    if (!underRentAge(pool.box.creationHeight.toLong, v.book.height + AuthLandingBlocks))
      refuse("the pool box is about four years old, and must be refreshed before anything else uses it")
    (pool, box, ZcLoanState.all(book, pool))
  }

  private def riskNotes(m: ZcMatcher, pool: ZcSeriesPool, loans: Vector[(ZcSeriesSlot, ZcLoanState)]): Seq[String] =
    new ZcSeriesJson(m, ZcKnown(resolver.knownOrigin, resolver.knownDisclosed, _ => false, _ => None)).risks(pool, loans)

  /** When holders of a renewing series may leave, and what staying means. */
  private def stayNotes(t: ZcSeriesTerms): Seq[String] = if (!t.renews) Seq.empty else Seq(
    "the series renews: " + (if (t.windowEnd > 0L) s"withdrawals are open at least until height ${t.windowEnd}"
      else s"the next date to leave is height ${t.maturity}, and withdrawals stay open at least ${t.window} blocks once every loan is settled"),
    s"units not redeemed then stay in for another cycle of ${t.cycle} blocks; missing a window can hold them up to ${t.longestLock} blocks")

  private def restingFee(body: JsObject): Long = {
    val fee = long(body, "batcherFeeNanoErg").getOrElse(ZcReads.SeriesOrderFee)
    if (fee < MinBatchingFee) throw LithosBadRequest(s"batcherFeeNanoErg must be at least $MinBatchingFee")
    fee
  }
  private def restingExpiry(body: JsObject, h: Long, default: Long): Long = {
    val expiry = long(body, "expiry").getOrElse(default)
    if (expiry <= h + 1L) throw LithosBadRequest(s"the expiry $expiry is not above the current height $h")
    expiry
  }

  /**
   * POST /sigmafi/zc/series/:seriesId/deposit[/check]: lends `amount` through the series now, or with `queue` leaves it for a
   * batcher to deposit at the price then. The price counts a loan that ended at a loss in full until it is swept, so a deposit
   * beside one is refused unless the body sets `allowUnswept`.
   */
  def depositSeries(seriesId: String, body: JsObject, send: Boolean, includeOwn: Boolean = true): JsObject = checked("depositSeries", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val m = matcher(v)
    val (pool, box, loans) = seriesPool(v, seriesId)
    val t = pool.terms
    val amount = long(body, "amount").getOrElse(throw LithosBadRequest("name the amount to deposit"))
    if (pool.rules != ZcSeries.standardRules(pool.market))
      refuse("the series runs a rule this client does not know, so it cannot say what backs its loans or what they earn")
    if (h + 1L >= t.cutoff) refuse(s"the series stopped taking deposits at height ${t.cutoff}" +
      (if (t.renews) "; it takes them again once its next cycle starts" else ""))
    if (amount < t.minDeposit) throw LithosBadRequest(s"the series takes deposits of at least ${t.minDeposit}")
    ZcLoanState.depositDoubt(pool, loans).filterNot(_ => (body \ "allowUnswept").asOpt[Boolean].contains(true))
      .foreach(why => refuse(s"$why. Wait for the sweep, or set allowUnswept", Seq("sweep")))
    val asked = long(body, "minimumUnits")
    if (asked.exists(_ < 1L)) throw LithosBadRequest("minimumUnits must be at least 1")
    def unitsAt(height: Long): Long = ZcSeriesMath.unitsFor(pool, amount, height).filter(_ >= 1L)
      .getOrElse(refuse("the deposit is too small to buy a unit, or the series has no value left to buy into"))
    val notes = riskNotes(m, pool, loans) ++ depthNotes(ctx, pool, send) ++ stayNotes(t) ++
      Seq(s"units are redeemed from height ${t.maturity}: there is no earlier way out except selling them")
    val common = Json.obj("seriesId" -> pool.unitId, "market" -> pool.market.name, "amount" -> amount.toString, "maturity" -> t.maturity)
    if ((body \ "queue").asOpt[Boolean].contains(true)) {
      val fee0 = restingFee(body)
      val expiry = restingExpiry(body, h, math.min(h + ZcReads.SeriesDepositBlocks, t.cutoff))
      // Left past the cutoff, it could fill in a later cycle its owner did not choose
      if (expiry > t.cutoff) throw LithosBadRequest(s"a resting deposit must expire by the deposit cutoff, height ${t.cutoff}")
      if (expiry > h + ZcReads.MaxSeriesDepositBlocks) throw LithosBadRequest(s"a resting deposit may live at most ${ZcReads.MaxSeriesDepositBlocks} " +
        "blocks: any batcher may fill it before a loss is swept, at a price that still counts the loan in full")
      val units = unitsAt(h)
      if (ZcSeriesMath.depositRoundingLoss(pool, amount, math.min(expiry, t.cutoff)))
        refuse("this deposit would lose more than 1% to unit rounding because the series has too few units left per unit of value")
      // The book now at the latest fill, less five percent for loans that pay early
      val minimum = asked.getOrElse(math.max(1L, (BigInt(unitsAt(expiry)) * 95 / 100).toLong))
      // A SigUSD deposit also pays for its part of the pool's ERG, known only at the fill: half as much again, and the rest returns
      val nano = if (pool.market.tokenId.isEmpty) amount else (ZcSeriesMath.ergFor(pool, units) / 2 * 3).toLong + ZcBoxes.MinBox
      val order = ZcSeriesTransactions.restingOrder(pool, 0L, amount, nano, minimum, fee0, expiry, ownHash)
      post(ctx, "depositSeries", "seriesOrder", order, common ++ Json.obj("contract" -> "PoolIntent", "queued" -> true, "unitsNow" -> units.toString,
        "minimumUnits" -> minimum.toString, "expiry" -> expiry), notes, body, m, send, simulate = false, fees = Seq(fee("batcher", fee0, "locked")))
    } else {
      val quote = h + ZcSeriesMath.QuoteAhead
      val units = unitsAt(quote)
      if (ZcSeriesMath.depositRoundingLoss(pool, amount, quote))
        refuse("this deposit would lose more than 1% to unit rounding because the series has too few units left per unit of value")
      asked.filter(units < _).foreach(least => throw LithosStateChanged(s"the deposit now buys $units units, under the $least the request asks"))
      if (pool.supply > ZcSeries.MaxUnits - units) refuse("the series is full")
      val snapshot = if (send) Some(fresh(Seq(pool.boxId))) else None
      val spend = ZcSeriesTransactions.deposit(pool, protocolInput(ctx, box), amount, units, quote, own)
      execute(ctx, "depositSeries", Some(pool.market), spend, Seq("pool", "units"), common ++ Json.obj("queued" -> false, "units" -> units.toString,
        "ergBesideNanoErg" -> ZcSeriesMath.ergFor(pool, units).toString), Seq.empty, notes, Seq.empty, math.min(quote - 1L, t.cutoff - 2L), body, send,
        snapshot, Seq.empty, None, includeOwn = send || includeOwn, selfOutputIndices = Set(1))
    }
  })

  /**
   * POST /sigmafi/zc/series/:seriesId/redeem[/check]: returns `units` (default all held) for their part of what the pool holds
   * now, or with `queue` leaves them for a batcher to redeem from maturity on. While loans are not swept a redemption gives them
   * up, which needs `early`. Whoever holds every unit ends the series, at any height once no loan is out.
   */
  def redeemSeries(seriesId: String, body: JsObject, send: Boolean): JsObject = checked("redeemSeries", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val (pool, box, _) = seriesPool(v, seriesId)
    val t = pool.terms
    val held = walletHeld(pool.unitId)
    if (held < 1L) refuse(s"this wallet holds no units of ${pool.unitId}")
    val units = long(body, "units").getOrElse(held)
    if (units < 1L || units > held) throw LithosBadRequest(s"redeem 1 to $held units")
    val early = (body \ "early").asOpt[Boolean].contains(true)
    val asked = long(body, "minimum")
    if (asked.exists(_ < 0L)) throw LithosBadRequest("minimum cannot be negative")
    val common = Json.obj("seriesId" -> pool.unitId, "market" -> pool.market.name, "units" -> units.toString, "early" -> early)
    if ((body \ "queue").asOpt[Boolean].contains(true)) {
      val fee0 = restingFee(body)
      val expiry = restingExpiry(body, h, math.max(h, t.maturity) + ZcReads.SeriesOrderBlocks)
      if (expiry <= t.maturity) throw LithosBadRequest(s"the order would expire at $expiry, before redemptions open at height ${t.maturity}")
      if (early && !asked.exists(_ > 0L)) throw LithosBadRequest("an early redemption gives up loans not swept yet: name the least you accept in minimum")
      val order = ZcSeriesTransactions.restingOrder(pool, if (early) 2L else 1L, units, 0L, asked.getOrElse(0L), fee0, expiry, ownHash)
      post(ctx, "redeemSeries", "seriesOrder", order, common ++ Json.obj("contract" -> "PoolIntent", "queued" -> true,
        "minimum" -> asked.getOrElse(0L).toString, "expiry" -> expiry), Seq(if (early) "it redeems from maturity, even with loans still to be swept"
        else "it redeems from maturity, once every loan is swept"), body, matcher(v), send, simulate = false, fees = Seq(fee("batcher", fee0, "locked")))
    } else {
      val ends = pool.empty && units == pool.supply
      if (!ends && h < t.maturity) refuse(s"the series pays out from its maturity, height ${t.maturity}. Until then its units can be sold, or left to " +
        "redeem then with queue")
      if (!pool.empty && !early) refuse(s"${pool.loans} loans of ${pool.face} are not swept yet. Wait for the sweep, or set early to take the cash now " +
        "and give up those claims to the holders who stay", Seq("sweep"))
      if (!pool.empty && units >= pool.supply) refuse("someone must stay to own the loans not swept yet: redeem less than every unit")
      val (nano, tokens) = if (ends) (pool.box.value, pool.cash) else ZcSeriesMath.payout(pool, units)
      val paid = if (pool.market.tokenId.isEmpty) nano else tokens
      asked.filter(paid < _).foreach(least => throw LithosStateChanged(s"the units now pay $paid, under the $least the request asks"))
      val snapshot = if (send) Some(fresh(Seq(pool.boxId))) else None
      val in = protocolInput(ctx, box)
      val spend = if (ends) ZcSeriesTransactions.close(pool, in, own) else ZcSeriesTransactions.redeem(pool, in, units)
      val warnings = if (pool.empty) Seq.empty else Seq(s"this gives up about ${BigInt(pool.face) * units / pool.supply} of loans still to be swept")
      execute(ctx, "redeemSeries", Some(pool.market), spend, if (ends) Seq.empty else Seq("pool"), common ++ Json.obj("queued" -> false, "closes" -> ends,
        "payout" -> Json.obj("nanoErg" -> nano.toString, "tokens" -> pool.market.tokenId.filter(_ => tokens > 0L).toSeq.map(tokenJson(_, tokens)))),
        Seq.empty, warnings, Seq.empty, Long.MaxValue, body, send, snapshot, Seq.empty, None)
    }
  })

  /**
   * POST /sigmafi/zc/series/positions/:boxId/buy[/check]: buys from the collateral a series' defaulted loan left it, by default all of
   * it. Its price falls to nothing in the end.
   */
  def buyPosition(boxId: String, body: JsObject, send: Boolean): JsObject = checked("buyPosition", send)(withCtx { ctx =>
    val h = ctx.getHeight.toLong
    val v = view
    val box = positionNow(v, hexId(boxId))
    val slot = ZcBoxes.read(box).collect { case s: ZcSeriesSlot => s }.getOrElse(throw LithosNotFound(s"${hexId(boxId)} is not a series position"))
    val pool = ZcMarketBook.of(v).pools.get(slot.unitId).map(_.record).filter(p => p.slotToken == slot.marker.tokenId &&
      ZcSeries.originRefusal(p, resolver.origin(p.unitId, newBudget())).isEmpty)
    if (pool.isEmpty) refuse(s"${slot.boxId} does not carry the slot token of an open standard series")
    ZcSeriesMath.saleRefusal(slot, h).foreach(why => refuse(why))
    val sale = ZcSlotAuction(slot)
    val part = sale.asked(h, ZcDrafts.takeOf(body)).fold(why => refuse(why), identity)
    if (part.after > 0L && part.takes.isEmpty && part.takesErg <= 0L)
      refuse("nothing in the lot can be divided, so a purchase this small takes nothing. Set all to buy everything left")
    val snapshot = if (send) Some(fresh(Seq(slot.boxId))) else None
    val spend = ZcPartTransactions.spend(ctx, part, protocolInput(ctx, box), knownScript(slot, pending(v, slot.boxId)), h.toInt)
    val terms = Json.obj("positionBoxId" -> slot.boxId, "seriesId" -> slot.unitId) ++ partJson(part)
    val warnings = (if (part.pay == 0L) Seq("nobody bought this in time, so it is free now") else Seq("the price falls every block, and anyone may buy first")) ++
      undivided(part)
    execute(ctx, "buyPosition", Some(slot.market), spend, Seq("position"), terms, Seq.empty, warnings, Seq.empty, through(sale.lastLanding(h)), body, send,
      snapshot, Seq.empty, None)
  })

  /** The series position `id` names. One that is gone is followed to the only loan of its series on the same terms, if there is one. */
  private def positionNow(v: ZcView, id: String): NodeBox = executionNode.boxesWithPoolByIds(Seq(id)) match {
    case Success(found) if found.nonEmpty => found.head
    case Success(_) => spentRecord(id).collect { case s: ZcSeriesSlot => s }.flatMap(ZcMarketBook.of(v).positionAfter)
      .map(o => read(o.boxId)).getOrElse(throw LithosNotFound(s"no unspent box has id $id"))
    case Failure(ex) => throw LithosUnavailable(s"could not read box $id from the node: ${ex.getMessage}", ex)
  }

  // ─── cancelling ────────────────────────────────────────────────────────────

  /**
   * POST /sigmafi/zc/boxes/:boxId/cancel[/check], and series/orders/:boxId/cancel[/check]: any order, offer, ask, lot, share or
   * wrap request, or order resting for a series this wallet made, swept back with one of its own boxes at the creator's script, which the contracts take as the creator's consent.
   */
  def cancel(boxId: String, send: Boolean): JsObject = checked("cancel", send)(withCtx { ctx =>
    if (!boxId.matches("[0-9a-fA-F]{64}")) throw LithosBadRequest(s"'$boxId' is not a box id")
    val box = read(boxId)
    val record = ZcBoxes.read(box).getOrElse(throw LithosNotFound(s"box $boxId is not a ZC box"))
    val creatorHash = record match {
      case _: ZcOrder | _: ZcOffer | _: ZcAsk | _: ZcLot | _: ZcShareRequest | _: ZcWrapRequest | _: ZcSeriesIntent |
        _: ZcSeriesProtected => record.namedHash.get
      case _ => refuse(s"a ${record.script.kind} box has no cancel")
    }
    val creator = walletHashes.getOrElse(creatorHash, throw LithosNotFound(s"box $boxId was not made by this wallet"))
    val expired = record match {
      case o: ZcOrder => ctx.getHeight >= o.expiry
      case o: ZcOffer => ctx.getHeight >= o.expiry
      case a: ZcAsk => ctx.getHeight >= a.expiry
      case l: ZcLot => ctx.getHeight >= l.expiry
      case i: ZcSeriesIntent => ctx.getHeight >= i.expiry
      case o: ZcSeriesProtected => ctx.getHeight >= o.expiry
      case _ => false
    }
    val quote = Json.obj("action" -> "cancel", "boxId" -> boxId, "contract" -> record.script.kind.name,
      "paysNanoErgs" -> ZcUserTransactions.TxFee.toString, "receivesNanoErgs" -> (box.value - ZcUserTransactions.TxFee).toString,
      "receivesTokens" -> box.assets.map(a => tokenJson(a.tokenId, a.amount)),
      "fees" -> Seq(fee("miner", ZcUserTransactions.TxFee, "spent")),
      "warnings" -> (if (expired) Seq("the box is past its expiry: anyone may refund it first, keeping its fee") else Seq.empty[String]),
      "refusals" -> JsArray())
    if (!send) {
      requireAuth(creator)
      quote
    } else {
      val snapshot = mempoolSnapshot()
      BatchingMempool.spenders(snapshot).get(boxId).flatMap(_.headOption).foreach(tx =>
        throw LithosStateChanged(s"box $boxId is already spent by unconfirmed transaction ${tx.id}"))
      val auth = reserveAuth(ctx, creator, snapshot)
      try {
        val input = SigmaFiBoxes.input(box, ctx).getOrElse(throw LithosUnavailable(s"box $boxId could not be rebuilt"))
        val signed = sign(ctx, ZcUserTransactions.cancel(ctx, wallet, input, auth.inputs.head, creator))
        val sent = broadcast(signed, Seq(auth), Some(snapshot))
        result(signed, sent, Some(outputId(signed, 0)), Seq.empty)
      } catch { case NonFatal(ex) => auth.release(); throw ex }
    }
  })

  // ─── held writes ───────────────────────────────────────────────────────────

  /** Logs what became of a held write tried again, which no caller is waiting to hear. */
  def heldOutcome(action: String, result: scala.util.Try[JsObject]): Unit = result match {
    case Success(r) => logger.info(s"Held ZC $action: ${(r \ "outcome").asOpt[String].getOrElse("?")} " +
      s"${(r \ "txId").asOpt[String].getOrElse("")}")
    case Failure(_: ZcHeld) => ()
    case Failure(ex) => logger.warn(s"Held ZC $action was not sent: ${ex.getMessage}")
  }

  /** Puts `intent` back on the engine's queue from `notBefore` to `until` (ms), with no caller waiting on it. */
  def hold(intent: ZcIntent, notBefore: Long, until: Long): Unit = {
    logger.info(s"A ZC write waits for the oracle refresh it reads to confirm; trying again until $until")
    walletSelector.walletRef ! transactions.engine.TransactionEngine.Schedule(
      transactions.engine.EngineIntent.Zc(intent), notBefore, until)
  }

  // ─── what a loan's parties are told ────────────────────────────────────────

  private def amountText(raw: BigInt, m: ZcMarket): String = if (raw.isValidLong) s"${ZcMetadata.number(raw.toLong, m)} $m" else s"$raw raw $m"
  private def percentText(bps: Long): String = s"${ZcMetadata.percent(bps)}%"

  /** What a borrower of a token no oracle prices must be told. */
  private def borrowingNotes(m: ZcMarket): Seq[String] = if (m.hasOracle) Seq.empty else Seq(
    s"you must hold $m again before maturity to repay, and it may be costly or impossible to find",
    "if you do not repay, you get back only what the sale of your collateral leaves, and nothing if no buyer comes",
    s"if you lock the $m, for a permit for example, you must be able to unlock it before maturity")

  /**
   * What a borrower must know of the price their collateral's sale starts at, since one buyer may take everything at it. `worth` is the
   * collateral's at the oracle price, in bps of the repayment, and `chosen` whether they named a start price.
   */
  private def startNotes(loan: ZcBondTerms, worth: Option[Long], chosen: Boolean): Seq[String] = if (!ZcRules.needsBuyer(loan)) Seq.empty else {
    val start = ZcRules.saleStart(loan)
    worth match {
      case Some(w) if w > start => Seq(s"your collateral is worth ${percentText(w / 10L * 10L)} of the repayment, and a sale at maturity starts at " +
        s"${percentText(start)}: one buyer may take all of it at that price")
      case None if !chosen => Seq(s"if your collateral is worth over 150% of the repayment, raise auctionOpeningBps, now $start: one buyer may take " +
        "all of it at that price")
      case _ => Seq.empty
    }
  }

  /** What the tokens in a borrower's collateral mean for them if they do not repay. `ratio` is the loan's own, under the oracle rule. */
  private def collateralNotes(loan: ZcBondTerms, ratio: Option[Long]): Seq[String] = {
    val foreign = loan.collateral.filterNot(t => loan.market.tokenId.contains(t.tokenId))
    (if (loan.market.hasOracle && ZcRules.unpriced(loan.market, loan.collateral)) Seq("unpriced tokens don't count toward your ratio or sale price")
      else Seq.empty) ++
      (if (foreign.exists(_.amount == 1L)) Seq("an NFT sells only as a whole. You may get much less than it is worth") else Seq.empty) ++
      (if (loan.market.tokenId.isDefined && foreign.nonEmpty && loan.collateralErg < SuggestedErg && ZcRules.needsBuyer(loan))
        Seq(s"add at least ${ZcMetadata.number(SuggestedErg, ZcMarket.Erg)} ERG beside token collateral: with less, some buyers may pass it over " +
          "if you do not repay. It comes back when you do") else Seq.empty) ++
      (if (loan.market == ZcMarket.SigUsd && ratio.exists(_ < SigUsdComfortBps))
        Seq(s"SigUSD often trades above $$1, so a loan in it is better with a ratio of at least ${percentText(SigUsdComfortBps)}") else Seq.empty)
  }

  /** What whoever lends, or buys a claim on a loan, gets when it is not repaid. */
  private def lendingNotes(b: ZcBondTerms): Seq[String] =
    (if (!ZcRules.needsBuyer(b)) Seq.empty else Seq(s"if unpaid: ${amountText(debtOf(b.repayment), b.market)} from the sale of the collateral, or " +
      "what it raised and the collateral that is left")) ++
      (if (b.market.hasOracle) Seq.empty else Seq(
        "a fall in the collateral's price never triggers a liquidation: the collateral is your only protection",
        s"if nobody buys the collateral after a default, you get it instead of ${b.market}"))

  /** What a buyer of a claim on a defaulted loan gets. */
  private def settledNote(s: ZcSettlement, h: Long): String = "the loan was not repaid" + (s.state match {
    case ZcVaultState.Plain => ": the claim collects what is in the lender's vault"
    case _ if s.collectable(h) => ", and its collateral is on sale: the claim collects what it raised and what is left"
    case _ => ", and its collateral is on sale: the claim collects once that is over"
  })

  /** Why the collateral `s` sells cannot be collected yet. */
  private def onSaleText(s: ZcSettlement): String = s.sale.fold(
    s"the collateral is on sale by a rule this client does not know. It can be collected without it from height ${s.lastResort}")(t =>
    s"the collateral is on sale: ${amountText(ZcLoanSale(s, t).held.min(t.debt), t.market)} of the ${amountText(t.debt, t.market)} owed is raised. " +
      s"It can be collected once all is, or from height ${s.collectableFrom.getOrElse(0L)}, when the price is down to that")

  /** What SigUSD, which every contract counts as $1, means for a loan in it or on it. A send leaves it to its check. */
  private def sigUsdNotes(ctx: BlockchainContext, loan: ZcBondTerms, oracle: Option[ZcOracle], send: Boolean): Seq[String] =
    if (send || !(loan.market == ZcMarket.SigUsd || onSigUsd(loan))) Seq.empty
    else (for (s <- sigUsd(ctx); o <- oracle) yield {
      s.premiumBps(o.price).filter(p => math.abs(p) > PremiumShownBps).map(p => s"SigUSD is ${percentText(math.abs(p) / 10L * 10L)} " +
        s"${if (p > 0L) "above" else "below"} $$1 in its largest pool. The contracts count it as $$1").toSeq ++
        s.bankBps(o.price).filter(b => b < BankComfortBps && loan.market == ZcMarket.Erg).map(b => s"the SigmaUSD bank holds only " +
          s"${percentText(b / 10L * 10L)} of what its SigUSD claims. Under 100% SigUSD is worth less than the $$1 it counts as")
    }).getOrElse(Seq.empty)

  private def onSigUsd(loan: ZcBondTerms): Boolean = loan.collateral.exists(_.tokenId == ZcContracts.SigUsdId)

  /** Why no ERG loan is offered on SigUSD now: a bank that holds less than it owes cannot pay the $1 every contract counts it as. */
  private def unbacked(ctx: BlockchainContext, loan: ZcBondTerms, oracle: Option[ZcOracle]): Option[String] =
    if (loan.market != ZcMarket.Erg || !onSigUsd(loan)) None
    else for (s <- sigUsd(ctx); o <- oracle; b <- s.bankBps(o.price) if b < 10000L) yield s"the SigmaUSD bank holds ${percentText(b / 10L * 10L)} of what " +
      "its SigUSD claims, so SigUSD is worth less than the $1 every contract counts it as: no loan is offered against it now"

  /** Refuses the order of `body` for the reason [[unbacked]] gives. Asked before a send is queued, as the engine reads no pools. */
  def refuseUnbacked(body: JsObject): Unit = withCtx { ctx =>
    val oracle = view.oracle
    val h = ctx.getHeight.toLong
    val draft = ZcDrafts.orderOf(body, h, oracle.map(_.price))
    unbacked(ctx, ZcBondTerms.prospect(draft, h, h + 1000L, draft.principal), oracle).foreach(why => refuse(why))
  }

  /**
   * Whether a SigUSD series is owed more than its market can bring in: it is only ever paid in SigUSD, and in a large default much of
   * what is for sale is the borrower's own.
   */
  private def depthNotes(ctx: BlockchainContext, p: ZcSeriesPool, send: Boolean): Seq[String] =
    if (send || p.market.tokenId.isEmpty || p.face <= 0L) Seq.empty
    else sigUsd(ctx).fold(Seq("Could not check whether the market holds enough SigUSD for this series' loans")) { s =>
      val share = if (p.terms.floorBps >= SigUsdComfortBps) WideDepthBps else NarrowDepthBps
      val most = BigInt(s.poolCents) * share / 10000
      if (p.face <= most) Seq.empty
      else Seq(s"the series is owed ${amountText(p.face, p.market)}, over the ${amountText(most, p.market)} that today's market can bring in " +
        s"(${percentText(share)} of the SigUSD in its largest pool). If much of that defaults at once, the series may recover far less")
    }

  /** What to say when pools would not buy the collateral of `bond` after a default. A send leaves it to its check. */
  private def auctionNotes(ctx: BlockchainContext, bond: ZcBondTerms, send: Boolean): Seq[String] =
    if (send) Seq.empty else sells(ctx, bond) match {
      case Some(true) => Seq.empty
      case Some(false) => Seq(ZcAuctionCheck.MayNotSell)
      case None => Seq(ZcAuctionCheck.Unchecked)
    }

  // ─── one spend: quote, or sign and send ────────────────────────────────────

  /**
   * The quote of `spend`, or its send. `roles` names the outputs in order; when `includeOwn` is true (authenticated
   * checks and sends), outputs at this wallet's scripts are what it receives and the rest what it creates. On
   * unauthenticated checks (`includeOwn = false`), wallet trees are never consulted so counterparty ownership cannot be
   * inferred from `creates` or net flows; only `selfOutputIndices` count as caller-received outputs.
   */
  private def execute(ctx: BlockchainContext, action: String, market: Option[ZcMarket], spend: ZcSpend, roles: Seq[String],
                      terms: JsObject, fees: Seq[JsObject], warnings: Seq[String], competing: Seq[String], validThrough: Long,
                      body: JsObject, send: Boolean, snapshot: Option[CompleteMempool.Snapshot], held: Seq[FundingAllocation],
                      assetId: Option[String], ownInputs: Seq[InputUTXO] = Seq.empty,
                      includeOwn: Boolean = true, selfOutputIndices: Set[Int] = Set.empty): JsObject = {
    val ownAware = send || includeOwn
    val isOwnOut: (UTXO, Int) => Boolean =
      if (ownAware) (o, _) => walletTrees.contains(o.contract.ergoTreeHex)
      else (_, idx) => selfOutputIndices.contains(idx)
    val ownIds = (ownInputs ++ held.flatMap(_.inputs)).map(_.id.toString).toSet
    val outside = spend.inputs.filterNot(i => ownIds(i.id.toString))
    val (outs, toWallet) = if (spend.sweep.isDefined) (Seq.empty[UTXO], Seq.empty[UTXO])
      else {
        val (nonOwn, ownOuts) = spend.outputs.zipWithIndex.partition { case (o, idx) => !isOwnOut(o, idx) }
        (nonOwn.map(_._1), ownOuts.map(_._1))
      }
    val erg = outside.map(_.value).sum - outs.map(_.value).sum - ZcUserTransactions.TxFee
    val tally = (ts: Seq[Token]) => ts.groupBy(_.id.toString).map { case (k, v) => k -> v.map(_.amount).sum }
    val in = tally(outside.flatMap(_.tokens))
    val used = tally(outs.flatMap(_.tokens) ++ spend.burn)
    // A minted token is this wallet's only as far as its own outputs hold it
    val mintedHere = spend.minted.map(id => id -> tally(toWallet.flatMap(_.tokens)).getOrElse(id, 0L))
    val net = (((in.keySet ++ used.keySet) -- spend.minted).map(k => k -> (in.getOrElse(k, 0L) - used.getOrElse(k, 0L)))
      .toMap ++ mintedHere).filter(_._2 != 0L)
    def marketNet: Long = market.flatMap(_.tokenId).fold(erg)(id => net.getOrElse(id, 0L))
    val quote = Json.obj("action" -> action, "at" -> ZcJson.at(ZcMarketBook.of(view)).value("at"),
      "paysNanoErgs" -> math.max(0L, -erg).toString, "receivesNanoErgs" -> math.max(0L, erg).toString,
      "paysTokens" -> net.collect { case (id, n) if n < 0L => tokenJson(id, -n) }.toSeq,
      "receivesTokens" -> net.collect { case (id, n) if n > 0L => tokenJson(id, n) }.toSeq,
      "fees" -> (fee("miner", ZcUserTransactions.TxFee, "spent") +: fees),
      "creates" -> spend.outputs.zipAll(roles, null, "output").zipWithIndex
        .filter { case ((o, _), _) => o != null }
        .filterNot { case ((o, _), idx) => isOwnOut(o, idx) }.map { case ((o, role), _) =>
          Json.obj("role" -> role, "contract" -> ZcContracts.classify(o.contract.ergoTreeHex).map(_.kind.name),
            "nanoErg" -> o.value.toString, "tokens" -> o.tokens.map(t => tokenJson(t.id.toString, t.amount)))
        },
      "terms" -> terms, "validFrom" -> ctx.getHeight, "validThrough" -> (if (validThrough == Long.MaxValue) None else Some(validThrough)),
      "matchesNow" -> competing, "warnings" -> (warnings ++ refreshing(spend)), "refusals" -> JsArray())
    if (!send) quote
    else {
      limit(body, math.max(0L, -marketNet), math.max(0L, marketNet))
      val plan = ZcUserTransactions.plan(ctx, wallet, spend)
      val retry = if (FallingPrices(action))
        Some(PublicTxRetry.Window(h1(ctx), validThrough.min(Long.MaxValue - 2L) + 2L)) else None
      val (signed, sent) = sendPlan(ctx, plan, held, snapshot, retry)
      result(signed, sent, Some(outputId(signed, 0)), warnings, assetId)
    }
  }

  private def sendPlan(ctx: BlockchainContext, plan: SFPlan, held: Seq[FundingAllocation],
                       snapshot: Option[CompleteMempool.Snapshot],
                       retry: Option[PublicTxRetry.Window] = None): (SignedTransaction, EngineBroadcast.Result) = {
    stillRunning()
    if (ZcUserTransactions.selfFunded(plan)) {
      val signed = sign(ctx, plan.build(Seq.empty))
      guardRefresh(signed)
      (signed, broadcast(signed, held, snapshot, retry))
    } else {
      val reservation = walletSelector.reserveAvoiding(plan.value, plan.tokens, plan.avoidTokens)
      val signed = try {
        val s = sign(ctx, plan.build(reservation.inputs))
        guardRefresh(s)
        s
      } catch { case NonFatal(ex) => reservation.release(); throw ex }
      (signed, broadcast(signed, held :+ reservation, snapshot, retry))
    }
  }

  // ─── reads ─────────────────────────────────────────────────────────────────

  private def newBudget(): ZcBudget = new ZcBudget(ReadsPerWrite)

  private def h1(ctx: BlockchainContext): Long = ctx.getHeight.toLong + 1L

  private def hexId(id: String): String = {
    val x = id.trim.toLowerCase
    if (!x.matches("[0-9a-f]{64}")) throw LithosBadRequest(s"'$id' is not a 64-character hex id")
    x
  }

  private def long(body: JsValue, field: String): Option[Long] = (body \ field).toOption.filterNot(_ == JsNull).map {
    case JsString(s) => Try(s.trim.toLong).getOrElse(throw LithosBadRequest(s"$field must be an integer"))
    case JsNumber(n) if n.isValidLong => n.toLongExact
    case _ => throw LithosBadRequest(s"$field must be an integer")
  }

  private def pending(v: ZcView, boxId: String): Boolean = v.record(boxId).exists(_._2)

  /** The live bond of `assetId` the tracker holds, re-read from the node. */
  private def liveBond(v: ZcView, assetId: String): (ZcBond, NodeBox) = {
    val asset = hexId(assetId)
    val state = v.book.stateOf(asset).map(_.record).orElse(v.mempool.flatMap(_.pending.values.map(_.record)
      .find(r => r.box.assets.headOption.exists(a => a.tokenId == asset && a.amount == 2L))))
    state match {
      case Some(b: ZcBond) =>
        val box = read(b.boxId)
        val bond = ZcBoxes.read(box).collect { case x: ZcBond => x }.getOrElse(throw LithosNotFound(s"${b.boxId} is not a bond"))
        (bond, box)
      case Some(_: ZcSettlement) => refuse(s"bond $asset is settled")
      case _ => throw LithosNotFound(s"no live bond holds the reserve of $asset")
    }
  }

  /** The bond vault that holds the reserve of `id`, a bond's asset or a box its collateral was in, as the node holds it now. */
  private def settledBond(v: ZcView, id: String): (ZcSettlement, NodeBox) = {
    val given = hexId(id)
    val book = ZcMarketBook.of(v)
    def state(asset: String): Option[ZcRecord] = book.settlements.get(asset).orElse(book.bonds.get(asset)).map(_.record)
    // A purchase makes a new vault, so an old one is followed by the bond's asset
    def named: Option[String] = v.record(given).map(_._1).orElse(spentRecord(given)).collect { case s: ZcSettlement => s.asset; case b: ZcBond => b.asset }
    state(given).orElse(named.flatMap(state)) match {
      case Some(s: ZcSettlement) =>
        val box = read(s.boxId)
        ZcBoxes.read(box).collect { case x: ZcSettlement => x }.getOrElse(throw LithosNotFound(s"${s.boxId} is not a bond vault")) -> box
      case Some(b: ZcBond) =>
        val facts = ZcBondTerms.of(b)
        ZcRules.liquidationFor(facts, v.book.height.toLong, v.book.height + 1L, v.oracle) match {
          case Left(why) => refuse(s"nothing is for sale: $why")
          case Right((_: ZcStartSale, _)) => refuse(s"the collateral is not on sale yet: POST /sigmafi/zc/bonds/${b.asset}/liquidate starts the sale", Seq("liquidate"))
          case Right(_) => refuse(s"the collateral needs no buyer: POST /sigmafi/zc/bonds/${b.asset}/liquidate settles the bond", Seq("liquidate"))
        }
      case _ => throw LithosNotFound(s"nothing on sale is named by $given")
    }
  }

  /**
   * The oracle a trade reads: a single pending refresh's new box, priced at its rate, else the confirmed box. Refused
   * while competing refreshes spend the confirmed box, since only one of them can confirm.
   */
  private def oracleOf(v: ZcView): ZcOracle =
    if (v.refreshPending) refuse("competing refreshes of the oracle pool are pending: a transaction reading either one's " +
      "box fails if the other confirms. Try after the next block")
    else v.oracle.getOrElse(refuse("the node's index has no single USD oracle pool box"))

  /** A quote's warning when `spend` reads the box a pending oracle refresh creates. */
  private def refreshing(spend: ZcSpend): Seq[String] =
    view.pendingOracle.filter(o => spend.dataInputs.exists(_.id.toString == o.box.boxId)).map(o =>
      s"the oracle pool is refreshing: this is priced at its new rate, ${o.price} nanoERG per USD. Sent while the " +
        "refresh is pending only when miners must reach the refresh first; otherwise it is held and sent once the " +
        "refresh confirms").toSeq

  /**
   * Throws [[ZcHeld]] when `signed` reads the box a pending refresh creates and miners could reach it before that
   * refresh: see [[ZcRefreshGuard]].
   */
  private def guardRefresh(signed: SignedTransaction): Unit = {
    val read = signed.asInstanceOf[org.ergoplatform.appkit.impl.SignedTransactionImpl].getTx.dataInputs
      .map(d => Hex.toHexString(d.boxId)).toSet
    val v = view
    // A box some pending refresh creates, read once that refresh is no longer the only one, may never confirm
    v.mempool.toSeq.flatMap(_.refreshes).flatMap(_.successor).find(o => read.contains(o.box.boxId))
      .filterNot(o => v.pendingOracle.exists(_.box.boxId == o.box.boxId))
      .foreach(o => throw new ZcHeld(s"it reads oracle box ${o.box.boxId}, and competing refreshes are now pending"))
    v.refresh.filter(_.successor.exists(o => read.contains(o.box.boxId))).foreach { r =>
      val outs = signed.getOutputsToSpend
      val fee = (0 until outs.size).map(outs.get).filter(o => InputUTXO(o).contract.ergoTreeHex == Contract.FEE.ergoTreeHex)
        .map(_.getValue.longValue).sum
      ZcRefreshGuard.refusal(fee, _root_.transactions.candidate.BlockTxMessages.CandidateTx.signedSize(signed).toLong,
        signed.getCost.toLong, r, System.nanoTime()).foreach(reason => throw new ZcHeld(
        s"it reads oracle box ${r.successor.get.box.boxId}, which refresh ${r.txId} creates and is still pending: $reason"))
    }
  }

  /**
   * zcs1: nothing this wallet buys or fills may start below the bond's own oracle ratio, which anyone could liquidate at
   * once. Refused unless the body sets `allowLiquidatable`.
   */
  private def coverCheck(v: ZcView, bond: ZcBondTerms, body: JsObject, why: String, instead: String): Unit =
    v.oracle.foreach { o =>
      if (ZcRules.belowOwnRatio(bond, o.price) && !(body \ "allowLiquidatable").asOpt[Boolean].contains(true))
        refuse(s"$why at ${ZcRules.cover(bond, o.price).map(ratioBps).getOrElse(0L)} bps of its repayment, under its own ratio " +
          s"at the oracle price: anyone could liquidate it at once, which sells the collateral for the repayment and 10%. $instead, or set allowLiquidatable")
    }

  /** The script `record` names, from this wallet (only when `includeOwn` is true) or as the box discloses it. */
  private def scriptOf(record: ZcRecord, pending: Boolean, who: String, includeOwn: Boolean = true): Contract =
    knownScript(record, pending, includeOwn)
      .getOrElse(refuse(s"box ${record.boxId} does not disclose its $who's script (zcs1 script disclosure), so only the " +
        s"$who can act on it"))

  private def knownScript(record: ZcRecord, pending: Boolean, includeOwn: Boolean = true): Option[Contract] =
    record.scriptHash.flatMap(h => (if (includeOwn) walletHashes.get(h) else None)
      .orElse(resolver.script(record, pending, newBudget()).flatMap(SigmaFiBoxes.parse).map(Contract(_))))

  /** How much of `tokenId` this wallet holds, confirmed or pending. */
  private def walletHeld(tokenId: String): Long =
    executionNode.walletBalancesWithUnconfirmed() match {
      case Success(b) => b.assets.filter(_.tokenId == tokenId).map(_.amount).sum
      case Failure(ex) => throw LithosUnavailable(s"could not read this wallet's balance: ${ex.getMessage}", ex)
    }

  private def read(boxId: String): NodeBox = executionNode.boxesWithPoolByIds(Seq(boxId)) match {
    case Success(found) => found.find(_.boxId.equalsIgnoreCase(boxId)).getOrElse(throw LithosNotFound(s"no unspent box has id $boxId"))
    case Failure(ex) => throw LithosUnavailable(s"could not read box $boxId from the node: ${ex.getMessage}", ex)
  }

  private def readAll(ids: Seq[String]): Seq[NodeBox] = executionNode.boxesWithPoolByIds(ids) match {
    case Success(found) =>
      ids.map(id => found.find(_.boxId.equalsIgnoreCase(id)).getOrElse(throw LithosStateChanged(s"box $id is no longer unspent")))
    case Failure(ex) => throw LithosUnavailable(s"could not read boxes from the node: ${ex.getMessage}", ex)
  }

  private def protocolInput(ctx: BlockchainContext, box: NodeBox): InputUTXO =
    SigmaFiBoxes.input(box, ctx).getOrElse(throw LithosUnavailable(s"box ${box.boxId} could not be rebuilt"))

  private def dataInput(ctx: BlockchainContext, boxId: String): InputUTXO = protocolInput(ctx, read(boxId))

  // ─── authorizing boxes ─────────────────────────────────────────────────────

  private def authCandidates(creator: Contract, spent: Set[String], preferToken: Option[String] = None): Seq[NodeBox] =
    executionNode.unspentBoxesByErgoTree(creator.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
      MempoolOptions.ConfirmedOnly) match {
      case Success(boxes) => boxes.map(_.box).filterNot(b => spent(b.boxId)).filter(authorizes)
        .sortBy(b => (!preferToken.exists(t => b.assets.exists(_.tokenId == t)), b.value))
      case Failure(ex) => throw LithosUnavailable(s"could not read this wallet's boxes: ${ex.getMessage}", ex)
    }

  /**
   * Whether spending `b` proves its owner signed, in a block a few heights on: the contracts take no box of the
   * storage-rent age, which the node lets anyone spend without a signature.
   */
  private def authorizes(b: NodeBox): Boolean =
    underRentAge(b.creationHeight.toLong, view.book.height + AuthLandingBlocks)

  private def requireAuth(creator: Contract): Unit =
    if (authCandidates(creator, Set.empty).isEmpty) refuse(NoAuthBox)

  private def reserveAuth(ctx: BlockchainContext, creator: Contract, snapshot: CompleteMempool.Snapshot,
                          preferToken: Option[String] = None): FundingAllocation = {
    stillRunning()
    authCandidates(creator, snapshot.spent, preferToken).take(MaxAuthTries).iterator
      .flatMap(box => SigmaFiBoxes.input(box, ctx))
      .map(input => Try(walletSelector.reserveKnown(Seq(input))))
      .collectFirst { case Success(allocation) => allocation }
      .getOrElse(refuse("no box of this wallet at the creator's address is free to authorize the transaction"))
  }

  /** A box at `creator` to authorize a send; a check only confirms one exists. */
  private def authorize(ctx: BlockchainContext, creator: Contract, snapshot: Option[CompleteMempool.Snapshot],
                        preferToken: Option[String] = None): FundingAllocation =
    snapshot match {
      case Some(s) => reserveAuth(ctx, creator, s, preferToken)
      case None => requireAuth(creator); null
    }

  // ─── plumbing ──────────────────────────────────────────────────────────────

  /**
   * A fresh mempool observation, refusing with 409 when an unconfirmed transaction already spends any of `ids`: a send
   * never builds on a box the mempool is about to take.
   */
  private def fresh(ids: Seq[String]): CompleteMempool.Snapshot = {
    val snapshot = mempoolSnapshot()
    val spenders = BatchingMempool.spenders(snapshot)
    ids.foreach(id => spenders.get(id).flatMap(_.headOption).foreach(tx =>
      throw LithosStateChanged(s"box $id is already spent by unconfirmed transaction ${tx.id}")))
    snapshot
  }

  private def limit(body: JsObject, pays: Long, receives: Long): Unit = {
    def bound(field: String): Option[Long] = (body \ "limits" \ field).toOption.filterNot(_ == JsNull).map {
      case JsString(s) => Try(s.trim.toLong).getOrElse(throw LithosBadRequest(s"limits.$field must be an integer"))
      case JsNumber(n) if n.isValidLong => n.toLongExact
      case _ => throw LithosBadRequest(s"limits.$field must be an integer")
    }
    bound("maxPay").filter(pays > _).foreach(max =>
      throw LithosStateChanged(s"the transaction now pays $pays, over the $max the request allows"))
    bound("minReceive").filter(receives < _).foreach(min =>
      throw LithosStateChanged(s"the transaction now receives $receives, under the $min the request asks"))
  }

  private def result(signed: SignedTransaction, sent: EngineBroadcast.Result, boxId: Option[String],
                     warnings: Seq[String], assetId: Option[String] = None): JsObject =
    Json.obj("txId" -> sent.txId, "outcome" -> sent.outcome, "boxId" -> boxId, "assetId" -> assetId, "warnings" -> warnings)

  /** A complete, fresh mempool observation: anything that spends never builds on the tracker's overlay. */
  protected def mempoolSnapshot(): CompleteMempool.Snapshot = {
    val wait = Batcher.ObservationTimeout
    val observed = Try(Await.result((walletSelector.walletRef ? CompleteMempool.Refresh)(Timeout(wait))
      .mapTo[CompleteMempool.Observation], wait)).getOrElse(throw LithosUnavailable("no mempool observation arrived"))
    if (!observed.fresh) throw LithosUnavailable("no fresh mempool observation")
    observed.snapshot.get
  }

  private def fundAndSend(ctx: BlockchainContext, plan: SFPlan): (SignedTransaction, EngineBroadcast.Result) = {
    stillRunning()
    val reservation = walletSelector.reserveAvoiding(plan.value, plan.tokens, plan.avoidTokens)
    val signed = try sign(ctx, plan.build(reservation.inputs)) catch { case NonFatal(ex) => reservation.release(); throw ex }
    (signed, broadcast(signed, Seq(reservation)))
  }

  private def sign(ctx: BlockchainContext, unsigned: org.ergoplatform.appkit.UnsignedTransaction): SignedTransaction = {
    stillRunning()
    Batcher.withNodeMinimums(ctx, wallet.sign(unsigned))
  }

  private def broadcast(signed: SignedTransaction, funding: Seq[FundingAllocation],
                        snapshot: Option[CompleteMempool.Snapshot] = None,
                        retry: Option[PublicTxRetry.Window] = None): EngineBroadcast.Result =
    try new EngineBroadcast(walletSelector.walletRef, executionNode)
      .send(signed, funding, operation(signed), alive,
        observed = snapshot.map(s => CompleteMempool.Observation(0L, Some(s), None)).filter(_.fresh),
        retry = retry)
    catch { case _: IllegalArgumentException if !alive() => throw stopped }

  private def stillRunning(): Unit = if (!alive()) throw stopped
}

object ZcWriteExecution {

  private final val MaxAuthTries = 5

  /** Purchases at a price that only falls, so one sent now stays valid until the sale ends and may be sent again. */
  private val FallingPrices = Set("buyLot", "buyVault", "buyCollateral", "buyPosition")

  /** Node reads one write may make for origins and scripts. */
  final val ReadsPerWrite = 16

  /** zcs1's least and default liquidation fee reserve a wallet fill funds: 0.05 ERG. */
  final val DefaultReserve = 50000000L
  /** The least ERG worth putting beside token collateral of a token loan, so that whoever buys it is paid for their transaction. */
  final val SuggestedErg = 20000000L
  /** How far from $1 SigUSD has to be, and what the bank has to hold of what it owes, for a word on it. */
  private final val PremiumShownBps = 500L
  private final val BankComfortBps = 12000L
  /** The part of the largest pool's SigUSD a series can be owed without a warning: under 150% collateral, and from there on. */
  private final val NarrowDepthBps = 3000L
  private final val WideDepthBps = 4500L
  /** Blocks after its start a sale or an auction can still land. */
  private final val SaleStartBlocks = 8L
  /** The least a fill may set. A series sets no less, and this client liquidates bonds down to it by default. */
  final val MinReserve = 5000000L
  /** Blocks an authorizing box must stay under the storage-rent age for, so a send mined late still counts. */
  final val AuthLandingBlocks = 720L
  private final val NoAuthBox = "this wallet has no box at the creator's address under 1,051,200 blocks old, which this " +
    "transaction must spend: first send any amount to that address, from this wallet"

  def operation(signed: SignedTransaction): String =
    "sigmafi-zc:" + _root_.transactions.candidate.BlockTxMessages.CandidateTx.txId(signed)

  def stopped: LithosUnavailable = LithosUnavailable("the transaction engine stopped this request before sending it, " +
    "so nothing was sent")

  private def outputId(signed: SignedTransaction, index: Int): String = signed.getOutputsToSpend.get(index).getId.toString

  private def tokenJson(id: String, n: Long): JsObject = Json.obj("tokenId" -> id, "amount" -> n.toString)

  private def fee(name: String, nanoErg: Long, kind: String): JsObject =
    Json.obj("name" -> name, "nanoErg" -> nanoErg.toString, "kind" -> kind)
}
