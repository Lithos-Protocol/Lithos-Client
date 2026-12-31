package transactions.engine.execution

import api.LithosApiErrors.{LithosStateChanged, LithosUnprocessable}
import api.zc.{ZcDrafts, ZcSigUsd}
import configs.ZcConfig
import node.model.{IndexedBox, IndexedTransaction, NodeAsset, NodeBox, NodeRegisters, WalletBalances}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{doAnswer, when}
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import play.api.libs.json.{JsObject, Json}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import state.synchronization.CompleteMempool
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.Batcher
import transactions.batching.sigmafi.zc._
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.engine.wallet.EngineFunding
import work.lithos.mutations.{Token, UTXO}

import scala.collection.JavaConverters._
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.Success

/**
 * The write layer over a tracker seeded with real boxes: a check quotes what this wallet pays and receives, a refusal
 * comes back as a quote listing it and as 422 on a send, and a send refuses a box a fresh mempool shows spent, or a
 * quote that moved past the body's limits, before anything is reserved or signed.
 */
class ZcWriteExecutionSpec extends AnyFlatSpec with Matchers with Eventually with org.scalatest.LoneElement {

  import transactions.batching.sigmafi.zc.ZcFixtures.{Erg => _, _}

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(20, Millis))

  private val Erg = 1000000000L

  private final case class World(exec: ZcWriteExecution, order: NodeBox, bond: NodeBox, asset: String, node: configs.NodeContext, tracker: ZcTracker,
                                 resolver: ZcResolver)

  private def nodeOf(signed: SignedTransaction, i: Int): NodeBox = {
    val b = signed.getOutputsToSpend.get(i)
    NodeBox(b.getId.toString, CandidateTx.txId(signed), b.getValue, i, b.getCreationHeight, Hex.toHexString(b.getErgoTree.bytes),
      b.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
      NodeRegisters(b.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
  }

  /** A posted order of this wallet's and a live maturity-rule bond, both real boxes the tracker holds. */
  private def world(orderSpentInMempool: Boolean = false, bondSpentInMempool: Boolean = false,
                    walletHoldsUnit: Boolean = false, bondMatured: Boolean = false,
                    bondOwnedByMe: Boolean = true,
                    capability: Seq[String] => Set[String] = _ => Set.empty,
                    more: Seq[NodeBox] = Seq.empty, minted: Map[String, IndexedBox] = Map.empty,
                    units: Option[(String, Long)] = None,
                    sells: ZcBondTerms => Option[Boolean] = _ => Some(true),
                    sigUsd: Option[ZcSigUsd] = None): World = {
    val c = new ScriptedChain
    val (ctx0, _, wallet) = FakeNodeContext(c.api)
    val ownHash = Hex.toHexString(wallet.contract.hashedPropBytes)
    val borrowerHash = if (bondOwnedByMe) ownHash else "bb" * 32
    val (order, bond, authBox, asset) = ctx0.getClient.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight
      val body = Json.obj("market" -> "ERG", "pricing" -> "fixed", "principal" -> "1000000000", "repayment" -> "1100000000",
        "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
        "collateral" -> Json.obj("nanoErg" -> "3000000000"), "rule" -> Json.obj("kind" -> "maturity"))
      val draft = ZcDrafts.orderOf(body, h.toLong)
      val funding = UTXO(wallet.contract, 4 * Erg).toInput(ctx, ErgoId.create("f0" * 32), 0)
      val posted = Batcher.withNodeMinimums(ctx, wallet.sign(ZcUserTransactions.post(ctx, wallet,
        ZcUserTransactions.orderBox(draft, ownHash, h), wallet.contract).build(Seq(funding))))
      val asset = "d1" * 32
      val maturity = if (bondMatured) h - 1L else h + 1000L
      val terms = Seq(2 * Erg, Erg, 2 * Erg, maturity, h.toLong, 5000000L, 0L)
      val live = UTXO(ZcContracts.script(ZcKind.Bond, Some(ZcMarket.Erg)).contract, 3 * Erg, Seq(Token(ErgoId.create(asset), 2L)),
        Seq(bytes(asset), bytes(borrowerHash), longs(terms: _*), tokens(), bytes(expr(ZcExpression.AuctionLiquidation)),
          longs(50000000L, h - 100L, maturity)), Some(h - 100)).toInput(ctx, ErgoId.create("f1" * 32), 0)
      val b = live.input
      val bondBox = NodeBox(b.getId.toString, "f1" * 32, b.getValue, 0, b.getCreationHeight, Hex.toHexString(b.getErgoTree.bytes),
        Seq(NodeAsset(asset, 2L)), NodeRegisters(b.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
      val authIn = UTXO(wallet.contract, ZcBoxes.MinBox, if (walletHoldsUnit) Seq(Token(ErgoId.create(asset), 1L)) else Seq.empty)
        .toInput(ctx, ErgoId.create("f2" * 32), 0).input
      val auth = NodeBox(authIn.getId.toString, "f2" * 32, authIn.getValue, 0, authIn.getCreationHeight,
        Hex.toHexString(authIn.getErgoTree.bytes),
        authIn.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)), NodeRegisters.empty)
      (nodeOf(posted, 0), bondBox, auth, asset)
    }
    val h = ctx0.getClient.execute(_.getHeight)
    c.extend(h - 40, h)
    c.indexed = h
    c.scans((Seq(order, bond, authBox) ++ more).map(b => LDNodeFixtures.indexed(b, h - 10)): _*)
    doAnswer(inv => Success(minted.get(inv.getArgument[String](0)))).when(c.api).indexedBoxById(anyString())
    val trees = more.map(b => b.transactionId -> b).toMap
    doAnswer(inv => Success(trees.get(inv.getArgument[String](0)).map(b => IndexedTransaction(b.transactionId, Seq.empty, Seq.empty,
      (wallet.signableTrees.toSeq :+ stranger.ergoTreeHex).map(t => IndexedBox(b.copy(ergoTree = t), "", h - 10, 1L)), h - 10, 1, "", 0L, 0, 0L, 100))))
      .when(c.api).indexedTransactionById(anyString())
    val boxes = (Seq(order, bond, authBox) ++ more).map(b => b.boxId -> b).toMap
    when(c.api.boxesWithPoolByIds(any[Seq[String]])).thenAnswer(inv =>
      Success(inv.getArgument[Seq[String]](0).flatMap(boxes.get)))
    when(c.api.walletBalancesWithUnconfirmed()).thenReturn(Success(WalletBalances(h, 5 * Erg,
      (if (walletHoldsUnit) Seq(NodeAsset(asset, 1L)) else Seq.empty) ++ units.map { case (id, n) => NodeAsset(id, n) })))
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.map(_.book.height) shouldBe Some(h))
    val r = new ZcResolver(() => c.api, t)
    val exec = new ZcWriteExecution(ctx0, EngineFunding(null, 1.second, ExecutionContext.global), t, r,
      capability = capability, sells = (_, b) => sells(b), sigUsd = _ => sigUsd) {
      override protected def mempoolSnapshot(): CompleteMempool.Snapshot = {
        val spentInMempool = (if (orderSpentInMempool) Seq(order.boxId) else Seq.empty[String]) ++
          (if (bondSpentInMempool) Seq(bond.boxId) else Seq.empty[String])
        val txs = spentInMempool.map(id => CompleteMempool.MempoolTx("ab" * 32, nodeTx("ab" * 32, Seq(id), Seq.empty), 100))
        CompleteMempool.Snapshot(c.headerId(h), txs.map(_.id).toSet, spentInMempool.toSet, System.currentTimeMillis(),
          transactions = txs.toVector)
      }
    }
    World(exec, order, bond, asset, ctx0, t, r)
  }

  "A borrow order" should "refuse an unwrapped LithosDex provision NFT as collateral, fail closed on lookup error, and allow a wrapped receipt" in {
    val rawLpNft = "11" * 32
    val wrappedReceipt = "22" * 32
    val w = world(capability = ids => ids.filter(_ == rawLpNft).toSet)
    val h = w.order.creationHeight
    def orderBody(tokenId: String) = Json.obj("market" -> "ERG", "pricing" -> "fixed", "principal" -> "1000000000",
      "repayment" -> "1100000000", "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
      "collateral" -> Json.obj("nanoErg" -> "3000000000", "tokens" -> Seq(Json.obj("tokenId" -> tokenId, "amount" -> "1"))),
      "rule" -> Json.obj("kind" -> "maturity"))

    val refusedQuote = w.exec.createOrder(orderBody(rawLpNft), send = false)
    (refusedQuote \ "refusals").as[Seq[String]].head should include("capability token")
    an[LithosUnprocessable] should be thrownBy w.exec.createOrder(orderBody(rawLpNft), send = true)

    val wrappedQuote = w.exec.createOrder(orderBody(wrappedReceipt), send = false)
    (wrappedQuote \ "refusals").as[Seq[String]] shouldBe empty

    val failingCap = world(capability = _ => throw api.LithosApiErrors.LithosUnavailable("pool index incomplete"))
    an[api.LithosApiErrors.LithosUnavailable] should be thrownBy failingCap.exec.createOrder(orderBody(rawLpNft), send = true)
  }

  /** An ERG series past its cutoff holding one good loan and one liquidated, an ask of its units, and the write layer over them. */
  private def pooled(proven: Boolean = true, terms: Vector[Long] => Vector[Long] = identity)
                    (f: (ZcWriteExecution, ZcSeriesWorld, NodeBox) => Unit): Unit = {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      val w = new ZcSeriesWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ZcMarket.Erg, ctx.getHeight - 20, terms)
      val Seq(good, lost) = Seq("81", "11").map(b => w.loan(b * 32))
      val ask = w.ask(20 * Erg)
      val boxes = Seq(w.pool(Seq(good, lost)), ask, good.slot, good.bond, w.pulled(lost), w.oracle(ctx.getHeight - 3))
      f(world(more = boxes, minted = if (proven) Map(w.units -> w.spent(w.minting)) else Map.empty).exec, w, ask)
    }
  }
  private def notes(j: JsObject, field: String): Seq[String] = (j \ field).as[Seq[String]]

  "An offer check" should "name the unit rule it posts, by default and unless told not to" in {
    val exec = world().exec
    val body = Json.obj("market" -> "ERG", "capital" -> "10000000000", "minYieldBps" -> 500, "floorBps" -> 13000)
    val terms = (exec.createOffer(body, send = false) \ "terms").as[JsObject]
    ((terms \ "pooledUnits").as[Boolean], (terms \ "unitRuleHash").as[String]) shouldBe ((true, expr(ZcExpression.SeriesUnitClaim)))
    val none = (exec.createOffer(body ++ Json.obj("pooledUnits" -> false), send = false) \ "terms").as[JsObject]
    ((none \ "pooledUnits").as[Boolean], (none \ "unitRuleHash").asOpt[String]) shouldBe ((false, None))
    // A pool may renew, and the offer's longest term is what bounds the stay
    def renews(more: JsObject) = notes(exec.createOffer(body ++ more, send = false), "warnings").filter(_.contains("may renew"))
    renews(Json.obj("maxBlocks" -> 50000)).loneElement should include("longest term of 50000 blocks")
    renews(Json.obj("pooledUnits" -> false)) shouldBe empty
  }

  "An ask of pooled units" should "be posted with what they claim, and refused when no series mint made their pool" in {
    def body(w: ZcSeriesWorld) = Json.obj("tokenId" -> w.units, "units" -> "1000000000", "pricing" -> Json.obj("kind" -> "fixed", "price" -> "900000000"))
    pooled() { (exec, w, _) =>
      val quote = exec.createAsk(body(w), send = false)
      notes(quote, "refusals") shouldBe empty
      (quote \ "terms" \ "contract").as[String] shouldBe "SaleOrder"
      (quote \ "terms" \ "series" \ "loans" \ "counted").as[Int] shouldBe 1
      notes(quote, "warnings").loneElement should include("1 of the series' 2 loans count as nothing here: it was liquidated")
    }
    // An auction that holds at its floor for a block less than offers ask
    pooled(terms = _.updated(19, 89L)) { (exec, w, _) =>
      notes(exec.createAsk(body(w), send = false), "warnings").mkString should include("no lend offer buys units of this series, only a person can")
    }
    pooled(proven = false) { (exec, w, _) =>
      (the[api.LithosApiErrors.LithosBadRequest] thrownBy exec.createAsk(body(w), send = false)).reason should include("claims nothing")
    }
  }

  it should "be bought with what they repay and when, and refused when unproven" in {
    pooled() { (exec, w, ask) =>
      val quote = exec.buyAsk(ask.boxId, Json.obj("units" -> (w.supply / 2).toString), send = false)
      notes(quote, "refusals") shouldBe empty
      (quote \ "terms" \ "price").as[String] shouldBe (10 * Erg).toString
      val half = w.repays(Seq(w.loan("81" * 32))) / 2
      (quote \ "terms" \ "series" \ "repays" \ "units").as[String] shouldBe half.toString
      notes(quote, "warnings").mkString should (include(s"redeemed from the pool from height ${w.maturity}") and not include "claims nothing")
      (quote \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String]) should contain(w.units)
    }
    pooled(proven = false) { (exec, _, ask) =>
      notes(exec.buyAsk(ask.boxId, Json.obj(), send = false), "refusals").loneElement should include("origin is unverified")
    }
  }

  "A fill check" should "quote the bond it creates and the unit this wallet receives, signing nothing" in {
    val w = world()
    val quote = w.exec.fillOrder(w.order.boxId, Json.obj(), send = false)
    (quote \ "refusals").as[Seq[String]] shouldBe empty
    (quote \ "creates").as[Seq[JsObject]].map(c => (c \ "role").as[String]) should contain("bond")
    (quote \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String]) should contain(w.order.boxId)
    (quote \ "terms" \ "assetId").as[String] shouldBe w.order.boxId
    (quote \ "terms" \ "principal").as[String] shouldBe "1000000000"
    (quote \ "fees").as[Seq[JsObject]].map(f => (f \ "name").as[String]) should contain("liquidationReserve")
  }

  "An offer check" should "quote an offer of 20 points delivering shares, refusing nothing" in {
    val w = world()
    val body = Json.obj("market" -> "ERG", "capital" -> Erg.toString, "minYieldBps" -> 500,
      "floorBps" -> 13000, "curve" -> (1 to 20).map(i => Json.obj("bps" -> (800 + i), "blocks" -> (10000 * i))),
      "delivery" -> Json.obj("kind" -> "selective", "openingBps" -> 10000, "floorBps" -> 9000))
    (w.exec.createOffer(body, send = false) \ "refusals").as[Seq[String]] shouldBe empty
  }

  it should "warn of a 0 bps least auction floor, and of a batcher fee a fifth of the capital" in {
    val w = world()
    val body = Json.obj("market" -> "ERG", "capital" -> "20000000", "minYieldBps" -> 500, "floorBps" -> 13000,
      "shareBounds" -> Json.obj("floorBps" -> 0, "maxExpiry" -> 3000))
    val warnings = (w.exec.createOffer(body, send = false) \ "warnings").as[Seq[String]]
    warnings.exists(_.contains("never auction")) shouldBe true
    warnings.exists(_.contains("a fifth of the capital")) shouldBe true
  }

  "A SigUSD lot check" should "warn that its refund fee goes to its buyer" in {
    val w = world()
    val body = Json.obj("market" -> "SigUSD", "nanoErg" -> "100000000", "opening" -> "2000", "floor" -> "1000",
      "end" -> (w.order.creationHeight + 1000))
    val warnings = (w.exec.createLot(body, send = false) \ "warnings").as[Seq[String]]
    warnings.exists(_.contains("refund fee goes to the lot's buyer")) shouldBe true
  }

  /** Sales of ERG loans' collateral at `h`, for a write layer that holds their boxes. */
  private def sales[A](f: (ZcSaleWorld, Long) => A): A = {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext => f(new ZcSaleWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ctx.getHeight, Some(stranger)),
      ctx.getHeight.toLong) }
  }
  /** A borrower none of whose keys this wallet holds, whom the transactions that made the boxes disclose. */
  private lazy val stranger = ZcContracts.script(ZcKind.WrapVault, None).contract
  private val Lot = "77" * 32
  private val Nft = "78" * 32

  "Collateral on sale" should "be quoted at its price now: by default what ends the sale, or the part a body names" in sales { (w, h) =>
    // Repays 2 ERG and holds 1 of its own, so all of the lot costs 2 ERG after 60 blocks, and 1.2 of them end the sale
    val s = w.loan(ZcMarket.Erg, 2 * Erg, Erg, Seq(Lot -> 1000L, Nft -> 1L), since = 60L, asset = "a1" * 32)
    val exec = world(more = Seq(s.record.box)).exec
    def quote(body: JsObject = Json.obj(), id: String = "a1" * 32) = exec.buyCollateral(id, body, send = false)
    def terms(q: JsObject) = {
      notes(q, "refusals") shouldBe empty
      ((q \ "terms" \ "price").as[String].toLong, (q \ "terms" \ "ends").as[Boolean], (q \ "terms" \ "leftAfter").as[Long])
    }
    val needed = quote()
    terms(needed) shouldBe ((12 * Erg / 10, true, 400000000L))
    (needed \ "terms" \ "debt").as[String] shouldBe (22 * Erg / 10).toString
    (needed \ "terms" \ "toLender" \ "nanoErg").as[String] shouldBe (22 * Erg / 10).toString
    (needed \ "terms" \ "toBorrower" \ "tokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe
      Seq(Lot -> "400", Nft -> "1")
    (needed \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe Seq(Lot -> "600")
    // The borrower's box takes 0.001 ERG more
    (needed \ "paysNanoErgs").as[String] shouldBe (12 * Erg / 10 + ZcBoxes.MinBox + ZcUserTransactions.TxFee).toString
    // The vault's successor may be 15 blocks old at most, one of them the block it lands in
    (needed \ "validThrough").as[Long] shouldBe h + 14L
    notes(needed, "warnings").mkString should (include(s"falls until height ${h + 32L}") and include("anyone may buy first") and include("An NFT comes only with everything left"))

    terms(quote(Json.obj("shareBps" -> 2500))) shouldBe ((Erg / 2, false, 750000000L))
    terms(quote(Json.obj("pay" -> (Erg / 10).toString))) shouldBe ((Erg / 10, false, 950000000L))
    val all = quote(Json.obj("all" -> true))
    terms(all) shouldBe ((2 * Erg, true, 0L))
    (all \ "terms" \ "toBorrower" \ "nanoErg").as[String] shouldBe (8 * Erg / 10).toString
    Seq(Json.obj("all" -> true, "pay" -> "5"), Json.obj("shareBps" -> 0), Json.obj("shareBps" -> 10001), Json.obj("pay" -> "0"), Json.obj("all" -> 1))
      .foreach(b => an[api.LithosApiErrors.LithosBadRequest] should be thrownBy quote(b))
    notes(quote(Json.obj("pay" -> "5")), "refusals").loneElement should include("at least 0.01% of the lot")
    an[api.LithosApiErrors.LithosNotFound] should be thrownBy quote(id = "dd" * 32)
  }

  it should "not be sold to whoever would get nothing for their money, unless the rest comes back to them" in sales { (w, h) =>
    val mine = Hex.toHexString(FakeNodeContext(new ScriptedChain().api)._3.contract.hashedPropBytes)
    def vault(asset: String, borrower: String) = {
      val s = w.loan(ZcMarket.Erg, 2 * Erg, Erg, Seq(Nft -> 1L), since = 60L, asset = asset).record.box
      w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, s.value, s.assets.map(a => w.tok(a.tokenId, a.amount)),
        Seq(bytes("b0" * 32), byte(1)) ++ ZcSaleFixtures.saleRegisters(ZcMarket.Erg, 2 * Erg, 30000L, h - 60L, ZcSalePricing.Whole, Erg, borrower))))
    }
    val exec = world(more = Seq(vault("a1" * 32, w.borrowerHash), vault("a2" * 32, mine))).exec
    def quote(asset: String, body: JsObject = Json.obj()) = exec.buyCollateral(asset, body, send = false)
    notes(quote("a1" * 32), "refusals").loneElement should include("takes nothing. Set all")
    notes(quote("a1" * 32, Json.obj("all" -> true)), "refusals") shouldBe empty
    val back = quote("a2" * 32)
    notes(back, "refusals") shouldBe empty
    notes(back, "warnings").mkString should include("this wallet borrowed this loan")
    (back \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String]) shouldBe Seq(Nft)
    // Someone who only asks for a quote is not told whose loan it is
    notes(exec.buyCollateral("a2" * 32, Json.obj(), send = false, includeOwn = false), "refusals").loneElement should include("takes nothing")
  }

  it should "be found by the bond, and say what else can be done where nothing is for sale" in sales { (w, h) =>
    val bonds = new ZcSeriesWorld(w.ctx, mutations.NodeWallet(FakeNodeContext.proverWith(FakeNodeContext.offlineClient(), 3)), ZcMarket.Erg, h.toInt - 20)
    /** A bond repaying 2 ERG that matured `since` blocks ago, holding `erg`, its 0.05 ERG reserve and a token. */
    def matured(asset: String, since: Long, erg: Long = Erg / 2) = bonds.seeded(UTXO(bonds.script(ZcKind.Bond), erg + 50000000L,
      Seq(bonds.tok(asset, 2L), bonds.tok(Lot, 9L)), Seq(bytes(asset), bytes(bonds.sellerHash), longs(2 * Erg, Erg, 2 * Erg, h - since, h - since - 900L, 5000000L, 0L),
        tokens(), bytes(expr(ZcExpression.AuctionLiquidation)), longs(50000000L, h - since - 1000L, h - since))))
    val plain = w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, 3 * Erg, Seq(w.tok("a6" * 32, 2L)), Seq(bytes("b0" * 32), byte(1)))))
    val odd = w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, 3 * Erg, Seq(w.tok("a7" * 32, 2L)),
      Seq(bytes("b0" * 32), byte(1), bytes("cd" * 32)))))
    val exec = world(more = Seq(matured("a1" * 32, 5L), matured("a2" * 32, 5L, 3 * Erg), matured("a3" * 32, -5L), plain, odd)).exec
    def refused(asset: String) = exec.buyCollateral(asset, Json.obj(), send = false)
    Seq("a1" -> "is not on sale yet", "a2" -> "needs no buyer").foreach { case (a, why) =>
      notes(refused(a * 32), "refusals").loneElement should include(why)
      notes(refused(a * 32), "requires") shouldBe Seq("liquidate")
    }
    notes(refused("a3" * 32), "refusals").loneElement should include("matures at height")
    notes(refused("a6" * 32), "refusals").loneElement should include("the sale is over")
    notes(refused("a7" * 32), "refusals").loneElement should include("a rule this client does not know")

    // Starting the sale is worth the fee reserve, and says when the price will be down to the debt
    val started = exec.liquidate("a1" * 32, Json.obj(), send = false)
    notes(started, "refusals") shouldBe empty
    ((started \ "terms" \ "startsSale").as[Boolean], (started \ "terms" \ "saleStartBps").as[Long], (started \ "terms" \ "saleDownAt").as[Long]) shouldBe
      ((true, 30000L, h + 92L))
    (started \ "receivesNanoErgs").as[String] shouldBe (50000000L - ZcUserTransactions.TxFee).toString
    (started \ "validThrough").as[Long] shouldBe h + 7L
    val split = exec.liquidate("a2" * 32, Json.obj(), send = false)
    ((split \ "terms" \ "startsSale").as[Boolean], (split \ "terms" \ "toLender" \ "nanoErg").as[String]) shouldBe ((false, (22 * Erg / 10).toString))
  }

  "A claim on a loan on sale" should "wait until its price is down to the debt, and then take what there is" in sales { (w, h) =>
    def claim(since: Long) = {
      val s = w.loan(ZcMarket.Erg, 2 * Erg, 15 * Erg / 10, Seq(Lot -> 10L), since, own = Some(Erg), left = 500000000L, asset = "a1" * 32)
      val unit = order("a1" * 32).copy(ergoTree = tree(ZcKind.Order))
      world(more = Seq(s.record.box), minted = Map("a1" * 32 -> LDNodeFixtures.indexed(unit, h.toInt - 200).copy(spentTransactionId = Some("fa" * 32))),
        units = Some("a1" * 32 -> 1L)).exec.claim("a1" * 32, Json.obj(), send = false)
    }
    val early = claim(91L)
    notes(early, "refusals").loneElement should (include("1.5 ERG of the 2.2 ERG owed is raised") and include(s"from height ${h + 1L}"))
    notes(early, "requires") shouldBe Seq("collateralSale")
    val open = claim(92L)
    notes(open, "refusals") shouldBe empty
    (open \ "terms" \ "endsSale").as[Boolean] shouldBe true
    (open \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe Seq(Lot -> "10")
    notes(open, "warnings").loneElement should include("this ends its sale")
  }

  "A claim on a loan of clients up to 1.1.1" should "need its unit, and no proof of an order this client does not know" in sales { (w, h) =>
    val asset = "a1" * 32
    // What its R6 holds means nothing to that vault, so nothing there is for sale
    val vault = w.nodeOf(w.seeded(UTXO(ZcContracts.earlierVault.contract, 3 * Erg, Seq(w.tok(asset, 2L), w.tok(Lot, 9L)),
      Seq(bytes("b0" * 32), byte(1)) ++ ZcSaleFixtures.saleRegisters(ZcMarket.Erg, 2 * Erg, 30000L, h - 5L, ZcSalePricing.Whole, 0L, w.borrowerHash))))
    val quote = world(more = Seq(vault), units = Some(asset -> 1L)).exec.claim(asset, Json.obj(), send = false)
    notes(quote, "refusals") shouldBe empty
    ((quote \ "terms" \ "endsSale").as[Boolean], (quote \ "receivesNanoErgs").as[String]) shouldBe ((false, (3 * Erg - ZcUserTransactions.TxFee).toString))
    (quote \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe Seq(Lot -> "9")
    notes(world(more = Seq(vault)).exec.claim(asset, Json.obj(), send = false), "refusals").loneElement should include("does not hold bond unit")
    // The same unit without an order behind it proves nothing for a vault of this client's own
    val now = w.nodeOf(w.seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, 3 * Erg, Seq(w.tok(asset, 2L)), Seq(bytes("b0" * 32), byte(1)))))
    notes(world(more = Seq(now), units = Some(asset -> 1L)).exec.claim(asset, Json.obj(), send = false), "refusals").loneElement should include("is not a proven bond unit")
  }

  "A share vault's lot" should "be sold in parts, and found by its shares" in sales { (w, h) =>
    val s = w.shares(ZcMarket.Erg, 2 * Erg, Erg, Seq(Lot -> 1000L), since = 60L)
    val exec = world(more = Seq(s.record.box)).exec
    // 1.2 ERG short of 110%, at 80 of those 110
    val price = ZcPricing.ceilDiv(BigInt(12 * Erg / 10) * 8, 11).toLong
    Seq(s.record.boxId, s.record.shareId).foreach { id =>
      val all = exec.buyVault(id, Json.obj(), send = false)
      notes(all, "refusals") shouldBe empty
      ((all \ "terms" \ "pays").as[String], (all \ "terms" \ "vaultHoldsAfter").as[String]) shouldBe ((price.toString, (Erg + price).toString))
    }
    val half = exec.buyVault(s.record.boxId, Json.obj("shareBps" -> 5000), send = false)
    ((half \ "terms" \ "leftAfter").as[Long], (half \ "terms" \ "ends").as[Boolean]) shouldBe ((500000000L, false))
    val excess = w.shares(ZcMarket.Erg, 2 * Erg, 2 * Erg, Seq(Lot -> 5L), since = 179L, state = 4, thin = 100L)
    notes(world(more = Seq(excess.record.box)).exec.buyVault(excess.record.boxId, Json.obj(), send = false), "refusals").loneElement should include("the auction ends")
  }

  private var lastSlot = Option.empty[ZcSeriesSlot]
  /** A series still taking deposits, with a loan at auction when `lost`, over the write layer. */
  private def series(lost: Boolean = false, held: Long = 0L, left: Int = 500, terms: Vector[Long] => Vector[Long] = identity,
                     slotToken: Option[String] = None)
                    (f: (ZcWriteExecution, ZcSeriesWorld) => Unit): Unit = {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      val w = new ZcSeriesWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ZcMarket.Erg, ctx.getHeight - 20,
        t => terms(t.updated(6, ctx.getHeight.toLong + left)))
      val loan = w.loan("11" * 32)
      val cash = w.pulled(loan)
      val slot = w.seeded(UTXO(w.script(ZcKind.SeriesSlot), cash.value, Seq(w.tok(slotToken.getOrElse(w.marker), 1L), w.tok("77" * 32, 5L)),
        (4 to 9).map(i => org.ergoplatform.appkit.ErgoValue.fromHex(cash.additionalRegisters.get(i).get).asInstanceOf[org.ergoplatform.appkit.ErgoValue[_]])
          .updated(0, ZcSaleFixtures.counted(ZcSalePricing.Whole)).updated(1, ZcSaleFixtures.counted(1000000L))
          .updated(4, longs(ZcBoxes.read(cash).collect { case s: ZcSeriesSlot => s }.get.terms.updated(9, ctx.getHeight - 60L): _*))))
      lastSlot = ZcBoxes.read(slot).collect { case s: ZcSeriesSlot => s }
      f(world(more = Seq(w.pool(if (lost) Seq(loan) else Nil), w.oracle(ctx.getHeight - 3)) ++ (if (lost) Seq(slot) else Nil),
        minted = Map(w.units -> w.spent(w.minting)), units = if (held > 0L) Some(w.units -> held) else None).exec, w)
    }
  }

  "A series deposit" should "quote the units it buys, and be refused past the cutoff or beside an unswept default" in {
    val body = Json.obj("amount" -> (3 * Erg).toString)
    series() { (exec, w) =>
      val quote = exec.depositSeries(w.units, body, send = false)
      notes(quote, "refusals") shouldBe empty
      // Nothing lent yet: a nanoERG buys a unit
      (quote \ "terms" \ "units").as[String] shouldBe (3 * Erg).toString
      (quote \ "paysNanoErgs").as[String] shouldBe (3 * Erg + ZcUserTransactions.TxFee).toString
      (quote \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe Seq(w.units -> (3 * Erg).toString)
      a[LithosStateChanged] should be thrownBy exec.depositSeries(w.units, body ++ Json.obj("minimumUnits" -> (3 * Erg + 1L).toString), send = false)

      val queued = exec.depositSeries(w.units, body ++ Json.obj("queue" -> true), send = false)
      (queued \ "terms" \ "minimumUnits").as[String] shouldBe (3 * Erg * 95L / 100L).toString
      // Any batcher may fill it before a loss is swept, so it rests an hour, and two at most
      val h = w.ctx.getHeight.toLong
      def until(expiry: Long): JsObject = exec.depositSeries(w.units, body ++ Json.obj("queue" -> true, "expiry" -> expiry), send = false)
      (queued \ "terms" \ "expiry").as[Long] shouldBe h + 30L
      (until(h + 60L) \ "terms" \ "expiry").as[Long] shouldBe h + 60L
      (the[api.LithosApiErrors.LithosBadRequest] thrownBy until(h + 61L)).reason should include("at most 60 blocks")
      (queued \ "paysNanoErgs").as[String] shouldBe (3 * Erg + 5000000L + ZcBoxes.MinBox + ZcUserTransactions.TxFee).toString
      an[api.LithosApiErrors.LithosBadRequest] should be thrownBy exec.depositSeries(w.units, body ++ Json.obj("queue" -> true, "expiry" -> (w.terms(6) + 1L)), send = false)
      an[api.LithosApiErrors.LithosNotFound] should be thrownBy exec.depositSeries("dd" * 32, body, send = false)
    }
    series(left = 20) { (exec, w) =>
      val near = exec.depositSeries(w.units, body ++ Json.obj("queue" -> true), send = false)
      (near \ "terms" \ "expiry").as[Long] shouldBe w.terms(6)
      (the[api.LithosApiErrors.LithosBadRequest] thrownBy exec.depositSeries(w.units, body ++ Json.obj("queue" -> true, "expiry" -> (w.terms(6) + 1L)),
        send = false)).reason should include("deposit cutoff")
    }
    series(left = 1) { (exec, w) => notes(exec.depositSeries(w.units, body, send = false), "refusals").loneElement should include("stopped taking deposits") }
    series(lost = true) { (exec, w) =>
      val refused = exec.depositSeries(w.units, body, send = false)
      notes(refused, "refusals").loneElement should include("could pay for a loss")
      notes(refused, "requires") shouldBe Seq("sweep")
      notes(exec.depositSeries(w.units, body ++ Json.obj("allowUnswept" -> true), send = false), "warnings").mkString should include("could pay for a loss")
    }
    // A pool that renews says how long it can hold the money
    series(terms = _.updated(27, 25000L).updated(28, 720L)) { (exec, w) =>
      notes(exec.depositSeries(w.units, body, send = false), "warnings").mkString should (include("the series renews") and include("another cycle of 25000 blocks"))
    }
  }

  "A series redemption" should "wait for maturity unless this wallet holds every unit, and name what leaving early gives up" in {
    series(held = Erg) { (exec, w) =>
      notes(exec.redeemSeries(w.units, Json.obj(), send = false), "refusals").loneElement should include("pays out from its maturity")
      val queued = exec.redeemSeries(w.units, Json.obj("queue" -> true, "units" -> "500"), send = false)
      ((queued \ "terms" \ "units").as[String], (queued \ "terms" \ "expiry").as[Long]) shouldBe (("500", w.maturity + 5040L))
      an[api.LithosApiErrors.LithosBadRequest] should be thrownBy exec.redeemSeries(w.units, Json.obj("queue" -> true, "early" -> true), send = false)
      an[api.LithosApiErrors.LithosBadRequest] should be thrownBy exec.redeemSeries(w.units, Json.obj("units" -> (Erg + 1L).toString), send = false)
    }
    series(held = 20 * Erg) { (exec, w) =>
      val quote = exec.redeemSeries(w.units, Json.obj(), send = false)
      notes(quote, "refusals") shouldBe empty
      (quote \ "terms" \ "closes").as[Boolean] shouldBe true
      (quote \ "receivesNanoErgs").as[String] shouldBe (20 * Erg + ZcBoxes.MinBox - ZcUserTransactions.TxFee).toString
    }
    series() { (exec, w) => notes(exec.redeemSeries(w.units, Json.obj(), send = false), "refusals").loneElement should include("holds no units") }
    series(lost = true, held = 20 * Erg) { (exec, w) =>
      notes(exec.redeemSeries(w.units, Json.obj(), send = false), "refusals").loneElement should include("pays out from its maturity") }
  }

  "A series position" should "be quoted at its auction's price, and refused when no standard pool owns it" in {
    series(lost = true) { (exec, w) =>
      val slot = lastSlot.get
      val quote = exec.buyPosition(slot.boxId, Json.obj(), send = false)
      notes(quote, "refusals") shouldBe empty
      val price = ZcSeriesMath.price(slot, w.ctx.getHeight)
      ((quote \ "terms" \ "price").as[String], (quote \ "terms" \ "leftAfter").as[Long]) shouldBe ((price.toString, 0L))
      (quote \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String]) shouldBe Seq("77" * 32)
      val part = exec.buyPosition(slot.boxId, Json.obj("shareBps" -> 4000), send = false)
      ((part \ "terms" \ "price").as[String].toLong, (part \ "receivesTokens" \ 0 \ "amount").as[String]) shouldBe
        ((ZcPricing.ceilDiv(price * 4, 10).toLong, "2"))
      // A tenth of five units is none
      notes(exec.buyPosition(slot.boxId, Json.obj("shareBps" -> 1000), send = false), "refusals").loneElement should include("takes nothing")
    }
    series(lost = true, slotToken = Some("ee" * 32)) { (exec, _) =>
      notes(exec.buyPosition(lastSlot.get.boxId, Json.obj(), send = false), "refusals").loneElement should include("does not carry the slot token")
    }
  }

  "A loan in a token no oracle prices" should "come with what its borrower and its lender must know" in {
    val w = world()
    val h = w.order.creationHeight
    val body = Json.obj("market" -> "LIT", "pricing" -> "fixed", "principal" -> "1000000000", "repayment" -> "1100000000",
      "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
      "collateral" -> Json.obj("nanoErg" -> "3000000000"), "rule" -> Json.obj("kind" -> "maturity"))
    val said = notes(w.exec.createOrder(body, send = false), "warnings").mkString(" ")
    said should (include("you must hold LIT again before maturity") and include("nothing if no buyer comes") and include("able to unlock it"))
    notes(w.exec.createOrder(body ++ Json.obj("market" -> "ERG"), send = false), "warnings").mkString should not include "you must hold"
  }

  "Collateral its pools would not take" should "be named to whoever pledges it and whoever lends against it" in {
    def said(sells: Option[Boolean]): Seq[Seq[String]] = {
      var asked = Vector.empty[ZcBondTerms]
      val w = world(sells = b => { asked :+= b; sells })
      val h = w.order.creationHeight
      val body = Json.obj("market" -> "RSN", "pricing" -> "fixed", "principal" -> "1000", "repayment" -> "1100",
        "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
        "collateral" -> Json.obj("nanoErg" -> "3000000000"), "rule" -> Json.obj("kind" -> "maturity"))
      val quotes = Seq(w.exec.createOrder(body, send = false), w.exec.fillOrder(w.order.boxId, Json.obj(), send = false))
      quotes.foreach(notes(_, "refusals") shouldBe empty)
      asked.map(b => (b.market, b.repayment, b.collateralErg)) shouldBe Vector((ZcMarket.Rsn, 1100L, 3 * Erg), (ZcMarket.Erg, 1100000000L, 3 * Erg))
      quotes.map(notes(_, "warnings").filter(_.contains("sell at auction")))
    }
    said(Some(false)) shouldBe Seq.fill(2)(Seq("This collateral may not sell at auction"))
    said(None) shouldBe Seq.fill(2)(Seq("Could not check whether this collateral would sell at auction"))
    said(Some(true)) shouldBe Seq.fill(2)(Nil)
  }

  "A SigUSD bank that cannot pay what it owes" should "keep new ERG loans off SigUSD, on a check and before a send, and only those" in {
    // At 0.5 ERG a dollar, 1,000 SigUSD take 500 ERG
    def at(percent: Long) = Some(ZcSigUsd(poolErg = 1000 * Erg, poolCents = 200000L, bank = Some((500 * Erg * percent / 100, 100000L))))
    val oracle = box(id(77), party(99), Erg, Seq(ZcContracts.OracleNft -> 1L), regs(long(500000000L), int(1)))
    def exec(percent: Long) = world(more = Seq(oracle), sigUsd = at(percent)).exec
    val h = world().order.creationHeight
    def loan(market: String, onSigUsd: Boolean) = Json.obj("market" -> market, "pricing" -> "fixed", "principal" -> "1000", "repayment" -> "1100",
      "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true), "rule" -> Json.obj("kind" -> "maturity"),
      "collateral" -> Json.obj("nanoErg" -> "20000000", "tokens" -> (if (onSigUsd) Json.arr(Json.obj("tokenId" -> ZcContracts.SigUsdId, "amount" -> "500"))
        else Json.arr(Json.obj("tokenId" -> Lot, "amount" -> "500")))))
    val (short, barely, fine) = (exec(99), exec(110), exec(120))
    notes(short.createOrder(loan("ERG", onSigUsd = true), send = false), "refusals").loneElement should include("the SigmaUSD bank holds 99%")
    (the[LithosUnprocessable] thrownBy short.refuseUnbacked(loan("ERG", onSigUsd = true))).reason should include("the SigmaUSD bank holds 99%")
    noException should be thrownBy { short.refuseUnbacked(loan("ERG", onSigUsd = false)); short.refuseUnbacked(loan("LIT", onSigUsd = true)) }
    notes(short.createOrder(loan("ERG", onSigUsd = false), send = false), "refusals") shouldBe empty
    val warned = barely.createOrder(loan("ERG", onSigUsd = true), send = false)
    (notes(warned, "refusals"), notes(warned, "warnings").count(_.contains("holds only 110%"))) shouldBe ((Seq.empty, 1))
    noException should be thrownBy barely.refuseUnbacked(loan("ERG", onSigUsd = true))
    notes(fine.createOrder(loan("ERG", onSigUsd = true), send = false), "warnings").mkString should not include "SigmaUSD bank"
    // Nothing is known of the bank, so nothing is refused
    noException should be thrownBy world().exec.refuseUnbacked(loan("ERG", onSigUsd = true))

    // The engine, which reads no pools, never sees one refused
    implicit val system: akka.actor.ActorSystem = akka.actor.ActorSystem("zc-unbacked")
    try {
      val engine = akka.testkit.TestProbe()
      val w = world(more = Seq(oracle))
      val writes = new api.zc.ZcWrites(w.node, engine.ref, w.tracker, w.resolver, play.api.Configuration.empty, system, (_: Seq[String]) => Set.empty[String],
        (_, _) => Some(true), _ => at(99))
      (the[LithosUnprocessable] thrownBy writes.createOrder(Some(loan("ERG", onSigUsd = true)), send = true)).reason should include("the SigmaUSD bank holds 99%")
      engine.expectNoMessage(200.millis)
    } finally akka.testkit.TestKit.shutdownActorSystem(system)
  }

  "A sale at maturity" should "start at twice what the collateral is worth, from 300% to 600%, unless the borrower says" in {
    val oracle = box(id(77), party(99), Erg, Seq(ZcContracts.OracleNft -> 1L), regs(long(500000000L), int(1)))
    val (priced, blind) = (world(more = Seq(oracle)).exec, world().exec)
    val h = world().order.creationHeight
    /** An ERG loan repaying 1.1 ERG on `cents` of SigUSD, at 0.5 ERG a dollar, and 0.02 ERG. */
    def order(exec: ZcWriteExecution, cents: Long, more: JsObject = Json.obj()) = {
      val quote = exec.createOrder(Json.obj("market" -> "ERG", "pricing" -> "fixed", "principal" -> "1000000000", "repayment" -> "1100000000",
        "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true), "rule" -> Json.obj("kind" -> "maturity"),
        "collateral" -> Json.obj("nanoErg" -> "20000000", "tokens" -> Json.arr(Json.obj("tokenId" -> ZcContracts.SigUsdId, "amount" -> cents.toString)))) ++ more, send = false)
      notes(quote, "refusals") shouldBe empty
      (quote \ "terms" \ "saleStartBps").as[Long] -> notes(quote, "warnings").filter(_.contains("one buyer may take"))
    }
    order(priced, 500L) shouldBe ((2L * 22909L, Nil))
    order(priced, 300L) shouldBe ((30000L, Nil))
    val (most, said) = order(priced, 2000L)
    (most, said.loneElement) should be ((60000L, "your collateral is worth 910.9% of the repayment, and a sale at maturity starts at 600%: one buyer may take all of it at that price"))
    order(priced, 500L, Json.obj("auctionOpeningBps" -> 50000)) shouldBe ((50000L, Nil))
    order(priced, 1000L, Json.obj("auctionOpeningBps" -> 30000))._2.loneElement should include("starts at 300%")
    // Without a price it stays at 300%, and says to raise it
    val (start, advice) = order(blind, 500L)
    (start, advice.loneElement) should be ((30000L, "if your collateral is worth over 150% of the repayment, raise auctionOpeningBps, now 30000: one buyer may take all of it at that price"))
    order(blind, 500L, Json.obj("auctionOpeningBps" -> 45000)) shouldBe ((45000L, Nil))
  }

  "An order's own ratio" should "be 500% at most, and named with the price an early sale starts at" in {
    val exec = world(more = Seq(box(id(77), party(99), Erg, Seq(ZcContracts.OracleNft -> 1L), regs(long(500000000L), int(1))))).exec
    val h = world().order.creationHeight
    def order(ratio: Long, extra: Seq[(String, String)] = Nil) = exec.createOrder(Json.obj("market" -> "ERG", "pricing" -> "fixed", "principal" -> "1000000000",
      "repayment" -> "1100000000", "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
      "rule" -> Json.obj("kind" -> "oracle", "ratioBps" -> ratio), "collateral" -> Json.obj("nanoErg" -> "20000000",
        "tokens" -> (Seq(ZcContracts.SigUsdId -> "5000") ++ extra).map { case (t, n) => Json.obj("tokenId" -> t, "amount" -> n) })), send = false)
    def early(q: JsObject): Long = (q \ "terms" \ "earlySaleStartBps").as[Long]
    Seq(15000L -> 18000L, 50000L -> 60000L).foreach { case (ratio, start) => early(order(ratio)) shouldBe start }
    (the[api.LithosApiErrors.LithosBadRequest] thrownBy order(50001L)).reason should include("at most 50000")
    val unpriced = order(15000L, Seq(Lot -> "5", Nft -> "1"))
    early(unpriced) shouldBe 30000L
    notes(unpriced, "warnings").mkString should (include("unpriced tokens don't count toward your ratio") and include("an NFT sells only as a whole"))
  }

  "A SigUSD series owed more than its market can bring in" should "warn whoever deposits, and stop no one" in {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      def warned(floor: Long, cents: Option[Long]): Seq[String] = {
        val w = new ZcSeriesWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ZcMarket.SigUsd, ctx.getHeight - 20,
          _.updated(6, ctx.getHeight + 500L).updated(5, floor))
        // One loan of $110
        val loan = w.loan("11" * 32)
        val quote = world(more = Seq(w.pool(Seq(loan)), loan.slot, loan.bond, w.oracle(ctx.getHeight - 3)), minted = Map(w.units -> w.spent(w.minting)),
          sigUsd = cents.map(ZcSigUsd(1000 * Erg, _))).exec.depositSeries(w.units, Json.obj("amount" -> "6000"), send = false)
        notes(quote, "refusals") shouldBe empty
        notes(quote, "warnings").filter(n => n.contains("today's market") || n.contains("holds enough SigUSD"))
      }
      // 30% of what the largest pool holds, and 45% with collateral of 150% or more
      Seq(13000L -> 36667L, 15000L -> 24445L).foreach { case (floor, enough) =>
        warned(floor, Some(enough)) shouldBe empty
        warned(floor, Some(enough - 2L)).loneElement should include("the series is owed 110 SigUSD")
      }
      warned(13000L, None).loneElement should include("Could not check")
    }
  }

  "Token collateral of a token loan" should "come with a suggestion of 0.02 ERG beside it, which never stops the request" in {
    val w = world()
    val h = w.order.creationHeight
    def said(market: String, erg: String, tokens: Boolean = true): Seq[String] = {
      val quote = w.exec.createOrder(Json.obj("market" -> market, "pricing" -> "fixed", "principal" -> "1000", "repayment" -> "1100",
        "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true), "rule" -> Json.obj("kind" -> "maturity"),
        "collateral" -> (Json.obj("nanoErg" -> erg) ++ (if (tokens) Json.obj("tokens" -> Json.arr(Json.obj("tokenId" -> Lot, "amount" -> "500"))) else Json.obj()))),
        send = false)
      notes(quote, "refusals") shouldBe empty
      notes(quote, "warnings").filter(_.contains("beside token collateral"))
    }
    Seq("RSN", "SigUSD").foreach { m =>
      said(m, "19999999").loneElement should include("at least 0.02 ERG")
      said(m, "20000000") shouldBe empty
      said(m, "19999999", tokens = false) shouldBe empty
    }
    said("ERG", "1000000") shouldBe empty
  }

  "Shares of a token loan" should "warn when their vault can auction the collateral again, and only there" in {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      val w = new ZcSeriesWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ZcMarket.Erg, ctx.getHeight - 20)
      val h = ctx.getHeight.toLong
      def order(m: ZcMarket) = w.seeded(UTXO(ZcContracts.script(ZcKind.Order, Some(m)).contract, 5000000L + ZcBoxes.MinBox, Seq(w.tok("77" * 32, 9L)),
        Seq(longs(2000L, 1000L, 2000L, h + 50000L, h + 5000L, 5000000L, 0L), tokens(m.tokenId.map(_ -> 1L).toSeq: _*), bytes("bb" * 32),
          bytes(expr(ZcExpression.AuctionLiquidation)))))
      Seq(ZcMarket.Lit, ZcMarket.Erg).foreach { m => withClue(s"$m: ") {
        val bond = order(m)
        val exec = world(minted = Map(bond.boxId -> w.spent(bond))).exec
        def split(vault: String, contract: String): Seq[String] = {
          val quote = exec.fractionalize(bond.boxId, Json.obj("vault" -> vault, "openingBps" -> 10000, "floorBps" -> 9000), send = false)
          (quote \ "terms" \ "contract").as[String] shouldBe contract
          (quote \ "refusals").as[Seq[String]] shouldBe empty
          notes(quote, "warnings").filter(_ == "Auctions on token loans may not clear effectively")
        }
        val shown = if (m == ZcMarket.Erg) 0 else 1
        split("dutch", "DutchAuctionMint") should have size shown
        split("selective", "DutchAuctionMint") should have size shown
        split("plain", "FractionalMint") shouldBe empty
      }}
    }
  }

  "A refused write" should "answer its refusals on the check and 422 on the send" in {
    val w = world()
    val quote = w.exec.liquidate(w.asset, Json.obj(), send = false)
    (quote \ "refusals").as[Seq[String]].head should include("matures at height")
    an[LithosUnprocessable] should be thrownBy w.exec.liquidate(w.asset, Json.obj(), send = true)
  }

  "An extinguish check" should "quote burning the unit and returning collateral plus fee reserve, including after maturity" in {
    val w = world(walletHoldsUnit = true)
    val quote = w.exec.extinguish(w.asset, Json.obj(), send = false)
    (quote \ "refusals").as[Seq[String]] shouldBe empty
    (quote \ "warnings").as[Seq[String]] shouldBe empty
    (quote \ "paysNanoErgs").as[String] shouldBe "0"
    (quote \ "receivesNanoErgs").as[String] shouldBe (w.bond.value - ZcUserTransactions.TxFee).toString
    (quote \ "paysTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String] -> (t \ "amount").as[String]) shouldBe
      Seq(w.asset -> "1")
    (quote \ "creates").as[Seq[JsObject]] shouldBe empty
    (quote \ "terms" \ "assetId").as[String] shouldBe w.asset
    (quote \ "terms" \ "returns" \ "nanoErg").as[String] shouldBe (w.bond.value - ZcUserTransactions.TxFee).toString

    val due = world(walletHoldsUnit = true, bondMatured = true)
    val dueQuote = due.exec.extinguish(due.asset, Json.obj(), send = false)
    (dueQuote \ "refusals").as[Seq[String]] shouldBe empty
    (dueQuote \ "warnings").as[Seq[String]].head should include("races any liquidation")
  }

  it should "refuse when this wallet is not the borrower or does not hold the circulating unit" in {
    val noUnit = world(walletHoldsUnit = false)
    (noUnit.exec.extinguish(noUnit.asset, Json.obj(), send = false) \ "refusals").as[Seq[String]].head should
      include("does not hold bond unit")
    an[LithosUnprocessable] should be thrownBy noUnit.exec.extinguish(noUnit.asset, Json.obj(), send = true)

    val otherBorrower = world(walletHoldsUnit = true, bondOwnedByMe = false)
    (otherBorrower.exec.extinguish(otherBorrower.asset, Json.obj(), send = false) \ "refusals").as[Seq[String]].head should
      include("only the borrower may extinguish")
    an[LithosUnprocessable] should be thrownBy otherBorrower.exec.extinguish(otherBorrower.asset, Json.obj(), send = true)
  }

  "A send" should "refuse a box a fresh mempool observation shows spent, with 409" in {
    val spent = world(orderSpentInMempool = true)
    val e = the[LithosStateChanged] thrownBy spent.exec.fillOrder(spent.order.boxId, Json.obj(), send = true)
    e.reason should include("already spent by unconfirmed transaction")

    val spentBond = world(bondSpentInMempool = true, walletHoldsUnit = true)
    val e2 = the[LithosStateChanged] thrownBy spentBond.exec.extinguish(spentBond.asset, Json.obj(), send = true)
    e2.reason should include("already spent by unconfirmed transaction")
  }

  it should "refuse a quote that moved past the body's limits, with 409, before reserving anything" in {
    val w = world()
    val e = the[LithosStateChanged] thrownBy w.exec.fillOrder(w.order.boxId, Json.obj("limits" -> Json.obj("maxPay" -> "1")),
      send = true)
    e.reason should include("over the 1 the request allows")
  }

  it should "enforce ERG limits on SigUSD bond liquidation and ERG recollateralization, and SigUSD limits on SigUSD claim" in {
    val c = new ScriptedChain
    val (ctx0, _, wallet) = FakeNodeContext(c.api)
    val ownHash = Hex.toHexString(wallet.contract.hashedPropBytes)
    val sigAsset = "d9" * 32
    val settledAsset = "da" * 32
    val (sigBond, settledBox, originOrder, authBox, h) = ctx0.getClient.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight
      // Its collateral goes on sale
      val maturity = h - 1L
      val sigId = ErgoId.create(ZcContracts.SigUsdId)
      val terms = Seq(1000L, 0L, ZcBoxes.MinBox, maturity, h.toLong, 5000000L, 0L)
      val bondIn = UTXO(ZcContracts.script(ZcKind.Bond, Some(ZcMarket.SigUsd)).contract, 3 * Erg,
        Seq(Token(ErgoId.create(sigAsset), 2L)),
        Seq(bytes(sigAsset), bytes(ownHash), longs(terms: _*), tokens(ZcContracts.SigUsdId -> 900L),
          bytes(expr(ZcExpression.AuctionLiquidation)), longs(500000L, maturity - 100L, maturity)), Some(h - 100))
        .toInput(ctx, ErgoId.create("f5" * 32), 0).input
      val bondNode = NodeBox(bondIn.getId.toString, "f5" * 32, bondIn.getValue, 0, bondIn.getCreationHeight,
        Hex.toHexString(bondIn.getErgoTree.bytes),
        bondIn.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
        NodeRegisters(bondIn.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
      val ordDraft = ZcDrafts.orderOf(Json.obj("market" -> "SigUSD", "pricing" -> "fixed", "principal" -> "900",
        "repayment" -> "1000", "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
        "collateral" -> Json.obj("nanoErg" -> "3000000000"), "rule" -> Json.obj("kind" -> "maturity")), h.toLong)
      val ordIn = ZcUserTransactions.orderBox(ordDraft, ownHash, h - 100).toInput(ctx, ErgoId.create("f6" * 32), 0).input
      val ordNode = NodeBox(settledAsset, "f6" * 32, ordIn.getValue, 0, ordIn.getCreationHeight,
        Hex.toHexString(ordIn.getErgoTree.bytes),
        ordIn.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
        NodeRegisters(ordIn.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
      val settleIn = UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, ZcBoxes.MinBox,
        Seq(Token(ErgoId.create(settledAsset), 2L), Token(sigId, 1000L)),
        Seq(bytes("f7" * 32), org.ergoplatform.appkit.ErgoValue.of(0.toByte)), Some(h - 10))
        .toInput(ctx, ErgoId.create("f8" * 32), 0).input
      val settleNode = NodeBox(settleIn.getId.toString, "f8" * 32, settleIn.getValue, 0, settleIn.getCreationHeight,
        Hex.toHexString(settleIn.getErgoTree.bytes),
        settleIn.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
        NodeRegisters(settleIn.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
      val authIn = UTXO(wallet.contract, ZcBoxes.MinBox).toInput(ctx, ErgoId.create("f9" * 32), 0).input
      val authNode = NodeBox(authIn.getId.toString, "f9" * 32, authIn.getValue, 0, authIn.getCreationHeight,
        Hex.toHexString(authIn.getErgoTree.bytes), Seq.empty, NodeRegisters.empty)
      (bondNode, settleNode, ordNode, authNode, h)
    }
    c.extend(h - 40, h)
    c.indexed = h
    c.scans(Seq(sigBond, settledBox, authBox).map(b => LDNodeFixtures.indexed(b, h - 10)): _*)
    val boxes = Seq(sigBond, settledBox, authBox).map(b => b.boxId -> b).toMap
    when(c.api.boxesWithPoolByIds(any[Seq[String]])).thenAnswer(inv =>
      Success(inv.getArgument[Seq[String]](0).flatMap(boxes.get)))
    when(c.api.indexedBoxById(settledAsset)).thenReturn(
      Success(Some(LDNodeFixtures.indexed(originOrder, h - 100).copy(spentTransactionId = Some("fa" * 32)))))
    when(c.api.walletBalancesWithUnconfirmed()).thenReturn(Success(WalletBalances(h, 5 * Erg, Seq(NodeAsset(settledAsset, 1L)))))
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.map(_.book.height) shouldBe Some(h))
    val r = new ZcResolver(() => c.api, t)
    val exec = new ZcWriteExecution(ctx0, EngineFunding(null, 1.second, ExecutionContext.global), t, r) {
      override protected def mempoolSnapshot(): CompleteMempool.Snapshot =
        CompleteMempool.Snapshot(c.headerId(h), Set.empty, Set.empty, System.nanoTime())
    }
    // Liquidate on a SigUSD bond with feeReserve (0.0005 ERG) < TxFee (0.001 ERG) pays 500,000 nanoERG: maxPay=100,000 must refuse!
    val liqErr = the[LithosStateChanged] thrownBy exec.liquidate(sigAsset, Json.obj("limits" -> Json.obj("maxPay" -> "100000")), send = true)
    liqErr.reason should include("over the 100000")

    // Claim on a repaid SigUSD settlement receives 1000 SigUSD: minReceive=1001 must refuse in SigUSD units (not 0 ERG)!
    val claimErr = the[LithosStateChanged] thrownBy exec.claim(settledAsset, Json.obj("limits" -> Json.obj("minReceive" -> "1001")), send = true)
    claimErr.reason should include("receives 1000, under the 1001")
  }

  /**
   * An oracle-rule bond far under its ratio, a confirmed oracle box too old for it, and, when `refresh` is set, one
   * pending refresh whose new box is fresh. The engine is `engine`, so a held write's reschedule reaches it.
   */
  private def oracleWorld(refresh: Option[(Option[Int], Option[Long])], engine: akka.actor.ActorRef)
  : (ZcWriteExecution, ZcTracker, ZcResolver, String, String) = {
    val c = new ScriptedChain
    val (ctx0, _, wallet) = FakeNodeContext(c.api)
    val asset = "d3" * 32
    def nodeOf(in: work.lithos.mutations.InputUTXO, txId: String): NodeBox = {
      val b = in.input
      NodeBox(b.getId.toString, txId, b.getValue, 0, b.getCreationHeight, Hex.toHexString(b.getErgoTree.bytes),
        b.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
        NodeRegisters(b.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
    }
    val (bond, stale, fresh, h) = ctx0.getClient.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight
      // Worth less than its debt, so a liquidation owes the undisclosed borrower nothing
      val terms = Seq(3 * Erg, Erg, 3 * Erg, h + 1000L, h - 100L, 5000000L, 0L, 1000000L, 60L)
      val bond = UTXO(ZcContracts.script(ZcKind.Bond, Some(ZcMarket.Erg)).contract, 3 * Erg, Seq(Token(ErgoId.create(asset), 2L)),
        Seq(bytes(asset), bytes("bb" * 32), longs(terms: _*), tokens(), bytes(expr(ZcExpression.OracleLiquidation)),
          longs(50000000L, h - 100L, h + 1000L)), Some(h - 100)).toInput(ctx, ErgoId.create("e1" * 32), 0)
      def oracle(made: Int, txId: String) = UTXO(work.lithos.mutations.Contract.SIGMA_TRUE, ZcBoxes.MinBox,
        Seq(Token(ErgoId.create(ZcContracts.OracleNft), 1L)),
        Seq(org.ergoplatform.appkit.ErgoValue.of(465116279L), org.ergoplatform.appkit.ErgoValue.of(1)), Some(made))
        .toInput(ctx, ErgoId.create(txId), 0)
      (nodeOf(bond, "e1" * 32), nodeOf(oracle(h - 200, "e2" * 32), "e2" * 32), nodeOf(oracle(h, "e3" * 32), "e3" * 32), h)
    }
    c.extend(h - 250, h)
    c.indexed = h
    c.scans(LDNodeFixtures.indexed(bond, h - 100), LDNodeFixtures.indexed(stale, h - 200))
    val boxes = Seq(bond, stale, fresh).map(b => b.boxId -> b).toMap
    when(c.api.boxesWithPoolByIds(any[Seq[String]])).thenAnswer(inv =>
      Success(inv.getArgument[Seq[String]](0).flatMap(boxes.get)))
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.map(_.book.height) shouldBe Some(h))
    val txs = refresh.toVector.map { case (size, cost) =>
      val body = node.model.NodeTransaction("e4" * 32, Seq(node.model.NodeInput(stale.boxId, node.model.NodeSpendingProof.empty)),
        Seq.empty, Seq(fresh), size, cost)
      CompleteMempool.MempoolTx(body.id, body, 800)
    }
    val snapshot = CompleteMempool.Snapshot(c.headerId(h), txs.map(_.id).toSet, txs.flatMap(_.body.inputs.map(_.boxId)).toSet,
      System.nanoTime(), transactions = txs)
    t.observe(CompleteMempool.Observation(1L, Some(snapshot), None))
    if (refresh.isDefined) eventually(t.view.flatMap(_.pendingOracle).map(_.box.boxId) shouldBe Some(fresh.boxId))
    val r = new ZcResolver(() => c.api, t)
    val exec = new ZcWriteExecution(ctx0, EngineFunding(engine, 1.second, ExecutionContext.global), t, r) {
      override protected def mempoolSnapshot(): CompleteMempool.Snapshot = snapshot
    }
    (exec, t, r, asset, fresh.boxId)
  }

  "A write reading the oracle" should "price at a single pending refresh's box, and hold its send while miners could reach it first" in {
    implicit val system: akka.actor.ActorSystem = akka.actor.ActorSystem("zc-held-write")
    try {
      val engine = akka.testkit.TestProbe()
      val (confirmedOnly, _, _, asset, _) = oracleWorld(None, engine.ref)
      (confirmedOnly.liquidate(asset, Json.obj(), send = false) \ "refusals").as[Seq[String]].head should include("older than")

      // The node reports no cost for the refresh, so nothing can show miners reach it first
      val (exec, tracker, resolver, asset2, freshId) = oracleWorld(Some(Some(788) -> None), engine.ref)
      val quote = exec.liquidate(asset2, Json.obj(), send = false)
      (quote \ "refusals").as[Seq[String]] shouldBe empty
      (quote \ "warnings").as[Seq[String]].exists(_.contains("refreshing")) shouldBe true
      val held = the[ZcHeld] thrownBy exec.liquidate(asset2, Json.obj(), send = true)
      held.reason should (include(freshId) and include("no cost"))

      val before = System.currentTimeMillis()
      val answer = transactions.engine.ZcIntent.Write("liquidate", Some(asset2), Json.obj(), tracker, resolver).execute(exec)
      (answer \ "outcome").as[String] shouldBe "held"
      val again = engine.expectMsgType[transactions.engine.TransactionEngine.Schedule](5.seconds)
      again.notBeforeMillis should be >= (before + transactions.engine.ZcIntent.RetryMs)
      again.expiresAtMillis should be <= (System.currentTimeMillis() + transactions.engine.ZcIntent.HoldMs)
      again.intent match {
        case transactions.engine.EngineIntent.Zc(w: transactions.engine.ZcIntent.Write, _) => w.heldUntil shouldBe defined
        case other => fail(s"rescheduled $other")
      }
      // Past its hold, a held write is refused rather than rescheduled
      an[ZcRefusal] should be thrownBy transactions.engine.ZcIntent.Write("liquidate", Some(asset2), Json.obj(), tracker,
        resolver, heldUntil = Some(System.currentTimeMillis())).execute(exec)
    } finally akka.testkit.TestKit.shutdownActorSystem(system)
  }

  "Unauthenticated write checks" should "never consult walletHashes or walletTrees when quoting an order owned by this wallet" in {
    // 1. Undisclosed order owned by this wallet: unauthenticated check must refuse script disclosure rather than
    //    succeeding via walletHashes, whereas an authenticated check resolves it from walletHashes.
    val w = world()
    val anonUndisclosed = w.exec.fillOrder(w.order.boxId, Json.obj(), send = false, includeOwn = false)
    (anonUndisclosed \ "refusals").as[Seq[String]].mkString(" ") should include("does not disclose its borrower's script")
    val authedUndisclosed = w.exec.fillOrder(w.order.boxId, Json.obj(), send = false, includeOwn = true)
    (authedUndisclosed \ "refusals").as[Seq[String]] shouldBe empty

    // 2. Disclosed order owned by this wallet: unauthenticated check must keep the borrower's `principal` output
    //    in `creates` and quote the full principal in `paysNanoErgs` instead of treating it as a self-output.
    val c = new ScriptedChain
    val (ctx0, _, wallet) = FakeNodeContext(c.api)
    val ownHash = Hex.toHexString(wallet.contract.hashedPropBytes)
    val (order, fundingInputBox) = ctx0.getClient.execute { ctx: BlockchainContext =>
      val h = ctx.getHeight
      val body = Json.obj("market" -> "ERG", "pricing" -> "fixed", "principal" -> "1000000000", "repayment" -> "1100000000",
        "timing" -> Json.obj("mode" -> "fixed", "maturity" -> (h + 50000), "exact" -> true),
        "collateral" -> Json.obj("nanoErg" -> "3000000000"), "rule" -> Json.obj("kind" -> "maturity"))
      val draft = ZcDrafts.orderOf(body, h.toLong)
      val funding = UTXO(wallet.contract, 4 * Erg).toInput(ctx, ErgoId.create("f0" * 32), 0)
      val posted = Batcher.withNodeMinimums(ctx, wallet.sign(ZcUserTransactions.post(ctx, wallet,
        ZcUserTransactions.orderBox(draft, ownHash, h), wallet.contract).build(Seq(funding))))
      val fIn = funding.input
      val fBox = NodeBox(fIn.getId.toString, "f0" * 32, fIn.getValue, 0, fIn.getCreationHeight,
        Hex.toHexString(fIn.getErgoTree.bytes), Seq.empty, NodeRegisters.empty)
      (nodeOf(posted, 0), fBox)
    }
    val h = ctx0.getClient.execute(_.getHeight)
    c.extend(h - 40, h)
    c.indexed = h
    c.scans(LDNodeFixtures.indexed(order, h - 10))
    when(c.api.boxesWithPoolByIds(any[Seq[String]])).thenReturn(Success(Seq(order)))
    when(c.api.indexedTransactionById(order.transactionId)).thenReturn(Success(Some(
      node.model.IndexedTransaction(order.transactionId,
        Seq(LDNodeFixtures.indexed(fundingInputBox, h - 10)),
        Seq.empty, Seq(LDNodeFixtures.indexed(order, h - 10)), h - 10, 10, c.headerId(h - 10), 0L, 0, 1L, 100))))
    val t = new ZcTracker(() => c.api, ExecutionContext.global, ZcConfig(enabled = true, 1000), retryMs = 20L)
    t.poke()
    eventually(t.view.map(_.book.height) shouldBe Some(h))
    val r = new ZcResolver(() => c.api, t)
    val exec = new ZcWriteExecution(ctx0, EngineFunding(null, 1.second, ExecutionContext.global), t, r)

    val anonDisclosed = exec.fillOrder(order.boxId, Json.obj(), send = false, includeOwn = false)
    (anonDisclosed \ "refusals").as[Seq[String]] shouldBe empty
    val anonRoles = (anonDisclosed \ "creates").as[Seq[JsObject]].map(o => (o \ "role").as[String])
    anonRoles should contain("principal")
    (anonDisclosed \ "paysNanoErgs").as[String].toLong should be >= Erg
    (anonDisclosed \ "receivesTokens").as[Seq[JsObject]].map(t => (t \ "tokenId").as[String]) should contain(order.boxId)

    val authedDisclosed = exec.fillOrder(order.boxId, Json.obj(), send = false, includeOwn = true)
    val authedRoles = (authedDisclosed \ "creates").as[Seq[JsObject]].map(o => (o \ "role").as[String])
    authedRoles should not contain ("principal")
    (authedDisclosed \ "paysNanoErgs").as[String].toLong should be < Erg
  }

  "Adding collateral" should "refuse a 31st token, and take more of what a full bond holds" in {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      val (h, asset, sigUsd) = (ctx.getHeight, "d7" * 32, ZcMarket.SigUsd.tokenId.get)
      val held = (1 to 30).map(i => Token(ErgoId.create(f"$i%064x"), 10L))
      val live = UTXO(ZcContracts.script(ZcKind.Bond, Some(ZcMarket.SigUsd)).contract, 3 * Erg, Token(ErgoId.create(asset), 2L) +: held,
        Seq(bytes(asset), bytes("bb" * 32), longs(700L, 0L, 0L, h + 1000L, h.toLong, 5000000L, 0L), tokens(sigUsd -> 600L),
          bytes(expr(ZcExpression.AuctionLiquidation)), longs(50000000L, h - 100L, h + 1000L)), Some(h - 100)).toInput(ctx, ErgoId.create("f7" * 32), 0)
      val b = live.input
      val box = NodeBox(b.getId.toString, "f7" * 32, b.getValue, 0, b.getCreationHeight, Hex.toHexString(b.getErgoTree.bytes),
        b.getTokens.asScala.map(t => NodeAsset(t.getId.toString, t.getValue)),
        NodeRegisters(b.getRegisters.asScala.zipWithIndex.map { case (v, k) => s"R${k + 4}" -> v.toHex }.toMap))
      val exec = world(more = Seq(box)).exec
      def adding(id: String) = notes(exec.recollateralize(asset, Json.obj("tokens" -> Seq(Json.obj("tokenId" -> id, "amount" -> "5"))),
        send = false), "refusals").loneElement
      adding(sigUsd) should include("already holds 30 collateral tokens")
      // Not a 31st token: only the borrower's own check is left
      adding(held.head.id.toString) should include("only the borrower")
    }
  }

  "A series deposit" should "refuse losing more than 1% to unit rounding (SF-02)" in {
    val client = FakeNodeContext.offlineClient()
    client.execute { ctx: BlockchainContext =>
      val sw = new ZcSeriesWorld(ctx, mutations.NodeWallet(FakeNodeContext.proverWith(client, 3)), ZcMarket.Erg, ctx.getHeight + 5000)
      val base = sw.pool(Seq.empty)
      // Keep 20 ERG cash in the pool, but drop circulating units to 1 raw unit (as a zero-withdrawal burn would leave).
      val inflated = base.copy(assets = base.assets.head.copy(amount = ZcSeries.Issued - 1L) +: base.assets.tail)
      val exec = world(more = Seq(inflated, sw.oracle(ctx.getHeight - 3)), minted = Map(sw.units -> sw.spent(sw.minting))).exec
      // 30 ERG into a 20 ERG / 1-unit pool buys 1 unit (33% rounding loss > 1%).
      notes(exec.depositSeries(sw.units, Json.obj("amount" -> (30L * Erg).toString), send = false), "refusals").loneElement should include("unit rounding")
      notes(exec.depositSeries(sw.units, Json.obj("amount" -> (30L * Erg).toString, "queue" -> true), send = false), "refusals").loneElement should include("unit rounding")
    }
  }
}
