package transactions.batching.sigmafi.zc

import api.zc.{ZcDrafts, ZcJson, ZcKnown}
import api.LithosApiErrors.LithosBadRequest
import mutations.NodeWallet
import node.model.{NodeAsset, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.{JsObject, Json}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import support.FakeNodeContext
import transactions.batching.Batcher
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.sigmafi.zc.ZcUserTransactions.ZcSpend
import transactions.candidate.BlockTxMessages.CandidateTx
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

/**
 * Loans in markets no oracle prices, signed against the pinned contracts: LIT with 9 decimals and SigRSV with none.
 * Then what those markets refuse, and the settlement rules every token market shares with SigUSD.
 */
class ZcTokenMarketSpec extends AnyFlatSpec with Matchers {

  import ZcFixtures.{Erg => _, _}
  import ZcPricing.{ShareCount, SpareLotErg, debtOf}

  private val Erg = 1000000000L
  private val MinBox = ZcBoxes.MinBox
  private val Reserve = 50000000L
  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 2))
  private val me: Contract = wallet.contract
  private val ownHash = Hex.toHexString(me.hashedPropBytes)
  private val X = "7e" * 32

  private var seq = 7000
  private def seeded(ctx: BlockchainContext, u: UTXO): InputUTXO = { seq += 1; u.toInput(ctx, ErgoId.create(f"$seq%064x"), 0) }
  private def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def funds(ctx: BlockchainContext, erg: Long, ts: Token*): InputUTXO = seeded(ctx, UTXO(me, erg, ts))
  private def nodeOf(in: InputUTXO): NodeBox =
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  private def out(tx: SignedTransaction, i: Int): NodeBox =
    ZcBatchTransactions.nodeBoxOf(tx.getOutputsToSpend.get(i), CandidateTx.txId(tx), i)
  private def input(ctx: BlockchainContext, b: NodeBox): InputUTXO = SigmaFiBoxes.input(b, ctx).get
  private def read[A](b: NodeBox): A = ZcBoxes.read(b).getOrElse(fail(s"box ${b.boxId} does not read as ZC")).asInstanceOf[A]

  private def sign(ctx: BlockchainContext, spend: ZcSpend, funding: InputUTXO*): SignedTransaction = {
    val plan = ZcUserTransactions.plan(ctx, wallet, spend)
    Batcher.withNodeMinimums(ctx, wallet.sign(plan.build(if (ZcUserTransactions.selfFunded(plan)) Seq.empty else funding)))
  }
  private def posted(ctx: BlockchainContext, box: UTXO, funding: InputUTXO*): NodeBox =
    out(Batcher.withNodeMinimums(ctx, wallet.sign(ZcUserTransactions.post(ctx, wallet, box, me).build(funding))), 0)

  private def orderBody(m: ZcMarket, principal: Long, repayment: Long, maturity: Long, more: JsObject = Json.obj()): JsObject =
    Json.obj("market" -> m.name, "pricing" -> "fixed", "principal" -> principal.toString, "repayment" -> repayment.toString,
      "timing" -> Json.obj("mode" -> "fixed", "maturity" -> maturity, "exact" -> true),
      "collateral" -> Json.obj("nanoErg" -> (2 * Erg).toString, "tokens" -> Json.arr(Json.obj("tokenId" -> X, "amount" -> "500"))),
      "rule" -> Json.obj("kind" -> "maturity")) ++ more

  /** A posted order of `m` and this wallet's fill of it. */
  private def filled(ctx: BlockchainContext, m: ZcMarket, principal: Long, repayment: Long,
                     more: JsObject = Json.obj()): (SignedTransaction, ZcBond) = {
    val h = ctx.getHeight
    val draft = ZcDrafts.orderOf(orderBody(m, principal, repayment, h + 50000L, more), h.toLong)
    val order = read[ZcOrder](posted(ctx, ZcUserTransactions.orderBox(draft, ownHash, h), funds(ctx, 3 * Erg, tok(X, 500L))))
    ZcRules.orderRefusal(order, h) shouldBe None
    val fill = sign(ctx, ZcUserTransactions.fillOrder(order, input(ctx, order.box), me, me, h, order.terms(3), Reserve, None),
      funds(ctx, 2 * Erg, m.tokenId.map(tok(_, principal)).toSeq: _*))
    fill -> read[ZcBond](out(fill, 1))
  }

  /** `b` as if made long enough ago to mature at `maturity`. */
  private def maturing(ctx: BlockchainContext, b: ZcBond, maturity: Long): (ZcBond, InputUTXO) = {
    val h = ctx.getHeight
    val in = seeded(ctx, UTXO(b.script.contract, b.box.value, b.box.assets.map(a => tok(a.tokenId, a.amount)),
      Seq(bytes(b.asset), bytes(b.borrowerHash), longs(b.terms: _*), tokens(b.principalTokens.map(t => t.tokenId -> t.amount): _*),
        bytes(b.liqHash), longs(b.feeReserve, maturity - 1000L, maturity)), Some(h - 5000)))
    read[ZcBond](nodeOf(in)) -> in
  }

  private val loans = Seq((ZcMarket.Lit, 100L * Erg, 110L * Erg + 1L, "110.000000001"), (ZcMarket.SigRsv, 1000L, 1101L, "1101"))

  "A loan in a token market" should "fill, trade, split into shares, repay and default like any other" in
    client.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight.toLong
      loans.foreach { case (m, principal, repayment, shown) => withClue(s"$m: ") {
        val id = m.tokenId.get
        val (fill, b) = filled(ctx, m, principal, repayment, Json.obj("auctionOpeningBps" -> 50000))
        b.market shouldBe m
        b.terms.drop(7) shouldBe Seq(50000L)
        // The unit is described in the token's own name and decimals
        val description = new String(Hex.decode(out(fill, 0).additionalRegisters.get(5).get).drop(3), "UTF-8")
        description should include(s""""market":"${m.name}"""")
        description should include(s""""repayment":$shown,""")

        // Resold for the loan's own token, and for ERG
        val asked = (principal, ZcMarket.Erg -> 3L * Erg)
        Seq(m -> asked._1, asked._2).foreach { case (paid, price) =>
          val ask = read[ZcAsk](posted(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(paid)).contract, 3000000L,
            Seq(tok(b.asset, 1L)), Seq(bytes(ownHash), longs(price, 1L, 1L, h + 100L))), funds(ctx, Erg, tok(b.asset, 1L))))
          val bought = sign(ctx, ZcUserTransactions.buyAsk(ask, input(ctx, ask.box), me, 1L,
            ZcRules.askPrice(ask, 1L, None, h).toOption.get, None, None), funds(ctx, 5 * Erg, tok(id, principal)))
          if (paid == m) out(bought, 0).assets shouldBe Seq(NodeAsset(id, principal)) else out(bought, 0).value shouldBe 3 * Erg
        }

        // Repaid in the same token, whatever it is worth now
        val repaid = sign(ctx, ZcUserTransactions.repay(b, input(ctx, b.box), me, 0L, None), funds(ctx, 2 * Erg, tok(id, repayment)))
        read[ZcSettlement](out(repaid, 0)).proceeds shouldBe Seq(NodeAsset(id, repayment))

        // Selective shares, whose vault auctions for the loan's own token
        val shareDraft = ZcDrafts.shareRequestOf(Json.obj("vault" -> "selective"))
        val req = read[ZcShareRequest](posted(ctx, ZcUserTransactions.shareRequestBox(b.asset, m, shareDraft.terms, auction = true,
          ZcMetadata.shares(m, shareDraft.auction, None), ownHash), funds(ctx, Erg, tok(b.asset, 1L))))
        req.dutch shouldBe Some(m)
        val vault = read[ZcShareVault](out(sign(ctx, ZcUserTransactions.mintShares(req, input(ctx, req.box), me,
          Some((input(ctx, b.box), b.repayment, None)))), 1))
        ZcRules.vaultCurrency(vault) shouldBe Some(id)

        // Defaulted: for sale from five times the repayment, and once that is down to the debt the shares may collect it
        val (due, dueIn) = maturing(ctx, b, h - 1L)
        val does = ZcRules.liquidationOf(ZcBondTerms.of(due), h, None).toOption.get
        does shouldBe ZcStartSale(50000L, h - 1L)
        val started = read[ZcSettlement](out(sign(ctx, ZcUserTransactions.liquidate(ctx, due, dueIn, does, Some(me), None, h.toInt), funds(ctx, Erg)), 0))
        (started.proceeds, started.sale.get.debt, started.collectableFrom) shouldBe
          ((Seq(NodeAsset(X, 500L)), debtOf(repayment).toLong, Some(h + ZcSalePricing.blocksToDebt(repayment, 50000L))))
        val settlement = new ZcSaleWorld(ctx, wallet, h.toInt).loan(m, repayment, started.box.value, Seq(X -> 500L),
          since = ZcSalePricing.blocksToDebt(repayment, 50000L), start = 50000L, asset = b.asset).record
        val pulled = read[ZcShareVault](out(sign(ctx, ZcUserTransactions.pull(ctx, vault, input(ctx, vault.box), settlement,
          input(ctx, settlement.box), h)), 0))
        // The ERG beside the token is thin only under 100 nanoERG, and 500 units of it are not
        pulled.state shouldBe Some(2.toByte)
        read[ZcShareVault](out(sign(ctx, ZcUserTransactions.claimShares(ctx, pulled, input(ctx, pulled.box), ShareCount / 2, me),
          funds(ctx, Erg, tok(req.shareId, ShareCount)), funds(ctx, Erg)), 1)).outstanding shouldBe ShareCount / 2
      }}
    }

  "A token market" should "refuse what needs an oracle, by name, before anything is built" in {
    val h = 1700000L
    def refused(body: JsObject): String = the[LithosBadRequest] thrownBy ZcDrafts.orderOf(body, h) match { case e => e.reason }
    val body = orderBody(ZcMarket.Lit, 1000L, 1100L, h + 50000L)
    refused(body ++ Json.obj("rule" -> Json.obj("kind" -> "oracle", "ratioBps" -> 15000))) should include("no oracle prices LIT")
    refused(body ++ Json.obj("fillGuard" -> Json.obj("ratioBps" -> 15000))) should include("no fill guard")
    refused(body ++ Json.obj("pricing" -> "yield", "yield" -> Json.obj("startBps" -> 800))) should include("fixed repayment")
    refused(body ++ Json.obj("auctionOpeningBps" -> 29999)) should include("30000 to 60000")
    refused(body ++ Json.obj("auctionOpeningBps" -> 60001)) should include("30000 to 60000")
    // No guard by default either, as there is elsewhere
    ZcDrafts.orderOf(body, h).guardHash shouldBe None
    (the[LithosBadRequest] thrownBy ZcDrafts.offerOf(Json.obj("market" -> "LIT", "capital" -> "1000"), h)).reason should include("no lend offers")
    (the[LithosBadRequest] thrownBy ZcDrafts.lotOf(Json.obj("market" -> "LIT"), h)).reason should include("no lot auctions")
  }

  it should "leave its oracle-rule orders unfilled, and price nothing it holds" in {
    val o = ZcBoxes.read(box(id(1), tree(ZcKind.Order, ZcMarket.Lit), 2 * Erg, Seq.empty,
      regs(longs(1100L, 0L, MinBox, 1750000L, 1720000L, 5000000L, 0L, 15000L, 60L), tokens(ZcMarket.Lit.tokenId.get -> 1000L),
        bytes(ownHash), bytes(expr(ZcExpression.OracleLiquidation))))).get.asInstanceOf[ZcOrder]
    ZcRules.orderRefusal(o, 1700000L).get should include("no oracle prices LIT")
    ZcRules.cover(ZcBondTerms.prospect(o, 1700000L, 1750000L, 1000L), 500000000L) shouldBe None
  }

  "An order's auction opening" should "sit after the fill guard's ratio on the oracle rule, 0 standing for no guard" in {
    val h = 1700000L
    def payload(more: JsObject) = ZcDrafts.orderOf(orderBody(ZcMarket.Erg, Erg, 11 * Erg / 10, h + 50000L) ++
      Json.obj("rule" -> Json.obj("kind" -> "oracle", "ratioBps" -> 15000)) ++ more, h)
    payload(Json.obj()).payload shouldBe Seq(15000L, 60L, 15000L)
    val guarded = payload(Json.obj("auctionOpeningBps" -> 40000))
    guarded.payload shouldBe Seq(15000L, 60L, 15000L, 40000L)
    guarded.guardHash shouldBe defined
    val open = payload(Json.obj("auctionOpeningBps" -> 40000, "fillGuard" -> play.api.libs.json.JsNull))
    open.payload shouldBe Seq(15000L, 60L, 0L, 40000L)
    open.guardHash shouldBe None
    ZcRules.saleStart(ZcBondTerms.prospect(open, h, h + 50000L, Erg)) shouldBe 40000L
  }

  // ─── settlements beside ERG ────────────────────────────────────────────────

  "Pulling a defaulted token bond" should "open no auction for the little ERG a sale leaves beside its currency" in
    client.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight.toLong
      Seq(ZcMarket.SigUsd, ZcMarket.Lit).foreach { m => withClue(s"$m: ") {
        val id = m.tokenId.get
        val asset = f"${seq + 77}%064x"
        def vault() = {
          val share = f"${seq + 99}%064x"
          read[ZcShareVault](nodeOf(seeded(ctx, UTXO(ZcContracts.script(ZcKind.DutchAuctionVault, None).contract, 2 * MinBox + 5000000L,
            Seq(tok(share, ShareCount + 1L), tok(asset, 1L)), Seq(bytes(asset), longs(ShareCount, ShareCount, 5000000L), byte(0),
              longs(1000L, 11000L, 8000L, 60L, 180L, Long.MaxValue, 0L), bytes(id)))))) }
        def settlement(erg: Long) = read[ZcSettlement](nodeOf(seeded(ctx, UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, erg,
          Seq(tok(asset, 2L), tok(id, 1050L)), Seq(bytes("66" * 32), byte(1))))))
        def pull(erg: Long) = {
          val (v, s) = (vault(), settlement(erg))
          read[ZcShareVault](out(sign(ctx, ZcUserTransactions.pull(ctx, v, input(ctx, v.box), s, input(ctx, s.box), h)), 0))
        }
        // A sale leaves 0.001 ERG. Up to 0.01 ERG is no lot, though this vault auctions every lot it has
        Seq(MinBox, SpareLotErg).foreach(erg => pull(erg).state shouldBe Some(2.toByte))
        pull(SpareLotErg + 1L).state shouldBe Some(4.toByte)
      }}
    }

  // ─── the borrower's script ─────────────────────────────────────────────────

  "A borrower's script" should "be no longer than the bond's own, as the order's contract has it" in
    client.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight
      Seq(ZcMarket.Erg, ZcMarket.Lit).foreach { m => withClue(s"$m: ") {
        val longest = ZcRules.longestBorrower(m)
        longest shouldBe (if (m == ZcMarket.Erg) 1545 else 1577)
        // The bond's own script is exactly the longest; the other is the first of these past it
        val own = ZcContracts.script(ZcKind.Bond, Some(m)).contract
        val over = Iterator.from(longest - 60).take(80).map(n => Contract.fromErgoContract(ctx.compileContract(
          org.ergoplatform.appkit.ConstantsBuilder.empty(), s"""{ sigmaProp(fromBase16("${"01" * n}")(HEIGHT % 1) == 1) }""")))
          .find(_.propBytes.length > longest).get
        over.propBytes.length should be <= longest + 3
        def fill(borrower: Contract) = {
          val draft = ZcDrafts.orderOf(orderBody(m, 1000000L, 2000000L, h + 50000L), h.toLong)
          val order = read[ZcOrder](nodeOf(seeded(ctx, ZcUserTransactions.orderBox(draft, Hex.toHexString(borrower.hashedPropBytes), h))))
          sign(ctx, ZcUserTransactions.fillOrder(order, input(ctx, order.box), borrower, me, h, order.terms(3), Reserve, None),
            funds(ctx, 2 * Erg, m.tokenId.map(tok(_, 1000000L)).toSeq: _*))
        }
        ZcRules.borrowerRefusal(m, longest) shouldBe None
        noException should be thrownBy fill(own)
        ZcRules.borrowerRefusal(m, longest + 1) shouldBe defined
        an[Exception] should be thrownBy fill(over)
      }}
    }

  // ─── the book ──────────────────────────────────────────────────────────────

  "A full book" should "keep every market's orders, however little this client can value them" in {
    def order(n: Int, m: ZcMarket, erg: Long) = ZcEntry(ZcBoxes.read(box(id(n), tree(ZcKind.Order, m), erg, Seq.empty,
      regs(longs(1100L, 0L, MinBox, 1750000L, 1720000L, 5000000L, 0L), tokens(m.tokenId.map(_ -> 1000L).toSeq: _*),
        bytes(hashOf(party(n))), bytes(expr(ZcExpression.AuctionLiquidation))))).get, 100)
    val cap = 130 // ten a group
    val rich = (1 to cap).map(n => order(n, ZcMarket.Erg, 10 * Erg + n))
    val lit = (1 to 12).map(n => order(1000 + n, ZcMarket.Lit, 2 * MinBox + n))
    val start = ZcBook.seeded(1700000, blockId(1700000), rich, Seq.empty, cut = false)
    def grown(book: ZcBook, from: Int, boxes: Seq[ZcEntry]) = book.applied(from + 1, blockId(from + 1), blockId(from),
      boxes.map(e => zcTx(e.boxId.reverse, Seq.empty, Seq(e.record.box))), cap, _ => true)._1
    val mixed = grown(start, 1700000, lit)
    mixed.boxes should have size cap
    // LIT has its even share, the two past it do not outrank ERG's, and ERG gave up its poorest
    mixed.boxes.valuesIterator.count(_.record.script.market.contains(ZcMarket.Lit)) shouldBe 10
    rich.take(10).map(_.boxId).filter(mixed.boxes.contains) shouldBe empty
    mixed.cut shouldBe true
    // More rich ERG boxes replace only other ERG boxes
    val more = grown(mixed, 1700001, (1 to 60).map(n => order(2000 + n, ZcMarket.Erg, 20 * Erg + n)))
    more.boxes.valuesIterator.count(_.record.script.market.contains(ZcMarket.Lit)) shouldBe 10
    more.boxes.valuesIterator.count(_.value > 20 * Erg) shouldBe 60
    // A fork back to before them gives the evicted ones back
    more.rolledBackTo(1700000).get.boxes.keySet shouldBe start.boxes.keySet
  }
}
