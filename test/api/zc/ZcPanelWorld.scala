package api.zc

import configs.ZcConfig
import node.model._
import org.ergoplatform.appkit.NetworkType
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.doAnswer
import play.api.libs.json._
import sigmafi.zc.{ZcContracts, ZcKind, ZcMarket}
import support.LDNodeFixtures
import transactions.batching.sigmafi.zc._
import transactions.batching.tracking.ScriptedChain

import scala.concurrent.ExecutionContext
import scala.util.Success

/**
 * A market in ERG and SigUSD holding one of everything the web panel shows, and what each read it makes answers. The
 * answers of client 1.1.1 to the same market are kept in `sigmafi/zc-panel-1.1.1.json`.
 */
object ZcPanelWorld {

  import ZcFixtures._
  import ZcMarketFixtures._

  val Bond = id(30)
  private val sold = id(32)
  private val share = id(40)
  private val auctioned = id(45)
  private val wallet = Set(hashOf(party(1)))
  private val sig = ZcContracts.SigUsdId
  /** The terms the shares of 1.1.1's answers were made on. */
  private val OldAuction = Seq(10000L, 9000L, 720L, 2160L)

  private def tokenBoxes: Seq[NodeBox] = Seq(
    oracleOrder("c0ffee" + id(1).drop(6)),
    oracleOrder(id(2), repayment = 1080000000L, borrower = 4),
    box(id(3), tree(ZcKind.Order, ZcMarket.SigUsd), 9 * Erg, Seq.empty, regs(longs(1100L, 0L, 1000000L, 1749600L, H + 5000L, 5000000L,
      0L, 15000L, 60L), tokens(sig -> 1000L), bytes(hashOf(party(4))), bytes(expr(sigmafi.zc.ZcExpression.OracleLiquidation, ZcMarket.SigUsd)))),
    ergOffer(id(20)), ergOffer(id(21), value = 4 * Erg, shareBounds = Some((8000L, 3000L)), owner = 1),
    oracleBond(id(31), Bond),
    box(id(33), tree(ZcKind.BondVault), 2 * Erg, Seq(sold -> 2L), regs(bytes(id(34)), byte(0))),
    shareVault(id(41), share, Bond, auction = OldAuction), ask(id(42), share, 100000000L, 10L, 1L), ask(id(43), Bond, 1L, Erg, 1L),
    lot(id(44), Seq(Bond -> 1L)).copy(additionalRegisters = regs(bytes(hashOf(party(3))),
      longs(2 * Erg, Erg, H - 10L, H + 100L, H + 500L, 2000000L))),
    box(id(46), tree(ZcKind.DutchAuctionVault), 3 * Erg, Seq(auctioned -> 1001L, id(700) -> 50L), regs(bytes(id(47)),
      longs(1000L, 1000L, 5000000L), byte(1), longs(5 * Erg, 10000L, 9000L, 720L, 2160L, Long.MaxValue, H - 100L, ZcSalePricing.Whole, 3 * Erg),
      bytes(""))),
    wrapVault(id(48), id(49), id(701)))

  private def origins(token: String): Option[IndexedBox] = token match {
    case Bond => Some(IndexedBox(oracleOrder(Bond), "order", H - 1001, 1L, Some("aa" * 32), Some(H - 1000)))
    case `sold` => Some(IndexedBox(oracleOrder(sold), "order", H - 1001, 1L, Some("ac" * 32), Some(H - 1000)))
    case `share` => Some(IndexedBox(shareRequest(share, Bond, auction = OldAuction), "request", H - 901, 1L, Some("ab" * 32), Some(H - 900)))
    case _ => None
  }

  /** This wallet's fill of an order: it lent, and holds the unit. */
  private def fill: IndexedTransaction = {
    val (order1, height) = (id(50), H - 500)
    def indexed(b: NodeBox) = LDNodeFixtures.indexed(b, height)
    val outs = Seq(box(id(51), party(1), 1000000L, Seq(order1 -> 1L), NodeRegisters.empty), bond(id(52), order1, borrower = 6),
      box(id(53), party(6), Erg + 5000000L, Seq.empty, regs(bytes(order1))))
    IndexedTransaction(id(54), Seq(order(order1, borrower = 6), box(id(55), party(1), 5 * Erg, Seq.empty, NodeRegisters.empty)).map(indexed),
      Seq.empty, outs.zipWithIndex.map { case (b, i) => indexed(b.copy(transactionId = id(54), index = i)) }, height, 10, "ff" * 32, 0L, 0, 1L, 100)
  }

  /** A reader over that market and `more`, whose tokens `also` proves and `names` names, and whose wallet holds `held` beside. */
  def reads(more: Seq[NodeBox] = Seq.empty, also: Map[String, IndexedBox] = Map.empty, held: Seq[NodeAsset] = Seq.empty,
            names: Map[String, String] = Map.empty): ZcReads = {
    val c = new ScriptedChain
    c.extend(H - 40, H)
    c.indexed = H
    c.scans((tokenBoxes ++ more :+ oracle()).map(b => LDNodeFixtures.indexed(b, H - 10)): _*)
    doAnswer(inv => Success(also.get(inv.getArgument[String](0)).orElse(origins(inv.getArgument[String](0))))).when(c.api).indexedBoxById(anyString())
    doAnswer(inv => Success(if (inv.getArgument[String](0) == fill.id) Some(fill) else None)).when(c.api).indexedTransactionById(anyString())
    val filled = WalletTransaction(fill.id, Seq(NodeInput(id(55), NodeSpendingProof("", Map.empty))), Seq.empty,
      fill.outputs.map(_.box), fill.inclusionHeight, 500, Seq.empty)
    doAnswer(_ => Success(Seq(filled))).when(c.api).walletTransactions(any[Option[Int]], any[Option[Int]], any[Option[Int]],
      any[Option[Int]])
    doAnswer { inv =>
      val t = inv.getArgument[String](0)
      Success(names.get(t).map(TokenInfo(t, t, 1L, _, "", 0)))
    }.when(c.api).tokenById(anyString())
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    val until = System.currentTimeMillis() + 10000L
    while (!t.view.exists(_.book.height == H) && System.currentTimeMillis() < until) Thread.sleep(10L)
    val r = new ZcResolver(() => c.api, t)
    // Every origin known before the first answer, so no read budget decides what a call shows
    (Seq(Bond, sold, share, auctioned) ++ also.keys).foreach(r.origin(_, new ZcBudget(4)))
    new ZcReads(t, r, () => c.api, () => wallet, () => (5000000000L, Seq(NodeAsset(Bond, 1L), NodeAsset(share, 1000L),
      NodeAsset(sold, 1L), NodeAsset(id(702), 5L)) ++ held), NetworkType.MAINNET, warmer = None,
      history = Some(new ZcHistory(() => c.api, () => wallet, t, H - 1000)))
  }

  /** Every read the panel makes, as it makes it, by name. */
  def answers(z: ZcReads): Map[String, JsObject] = {
    val f = ZcFilters(coverage = 0L, matchable = false)
    val perMarket = Seq("ERG", "SigUSD").flatMap { m => Seq(
      s"asks $m" -> z.asks(m, f, None, None, None, None, None), s"offers $m" -> z.offers(m, f, None, None, None, None, None),
      s"curves $m" -> z.curves(m, f), s"orderbook $m" -> z.orderbook(m, f, Some(262800L), None, None)) }
    (perMarket ++ Seq("info" -> z.info(), "auctions" -> z.auctions(None), "auctions ERG" -> z.auctions(Some("ERG")),
      "matches offer" -> z.matches(id(20)), "matches order" -> z.matches(id(2)), "search" -> z.search("c0ffee"),
      "search zeros" -> z.search("000000"), "portfolio" -> z.portfolio(), "activity" -> z.activity(None, None),
      "assets" -> z.assets(Seq(Bond, share, sold, id(702))),
      "simulate" -> z.simulate(Json.obj("draft" -> Json.obj("type" -> "walletLend", "market" -> "ERG", "amount" -> "5000000000")))) ++
      Seq("order" -> id(2), "bond" -> Bond, "settled" -> sold, "shares" -> share, "ask" -> id(43), "offer" -> id(21), "wrap" -> id(49))
        .map { case (what, x) => s"lookup $what" -> z.lookup(x) }).toMap
  }
}
