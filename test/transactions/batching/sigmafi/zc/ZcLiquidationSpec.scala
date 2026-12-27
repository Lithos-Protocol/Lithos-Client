package transactions.batching.sigmafi.zc

import configs.{SigmaFiBatchingConfig, ZcConfig}
import mutations.NodeWallet
import node.NodeApi
import node.model.{IndexedBox, IndexedTransaction, NodeAsset, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import org.mockito.Mockito.when
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import support.FakeNodeContext
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.CandidateBudget
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.concurrent.ExecutionContext
import scala.io.Source
import scala.util.{Success, Try}

/**
 * What a default pays, held to two references: the reference CLI's own answers, and the pinned contracts, which sign
 * each settlement here and refuse it one block outside the heights it is allowed at. Then what the batcher does with it.
 */
class ZcLiquidationSpec extends AnyFlatSpec with Matchers {

  import ZcFixtures.{Erg => _, _}
  import ZcPricing.{AuctionBlocks, debtOf}

  private val Erg = 1000000000L
  private val MinBox = ZcBoxes.MinBox
  private val Reserve = 50000000L
  private val Usd = ZcContracts.SigUsdId
  private val (x, y) = ("7e" * 32, "7f" * 32)

  private val client = FakeNodeContext.offlineClient()
  private val wallet = NodeWallet(FakeNodeContext.proverWith(client, 3))
  private val feeTo: Contract = wallet.contract
  private val borrower: Contract = Contract.fromErgoContract(wallet.addresses(1).toErgoContract)

  private var seq = 9000
  private def seeded(ctx: BlockchainContext, u: UTXO): InputUTXO = { seq += 1; u.toInput(ctx, ErgoId.create(f"$seq%064x"), 0) }
  private def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def nodeOf(in: InputUTXO): NodeBox =
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)

  /** A live bond of `market` holding `erg` and `collateral`, with its fee reserve on top. */
  private def bond(ctx: BlockchainContext, market: ZcMarket, repayment: Long, erg: Long, collateral: Seq[(String, Long)],
                   maturity: Long, rule: ZcExpression = ZcExpression.AuctionLiquidation, payload: Seq[Long] = Seq.empty,
                   to: Contract = borrower, reserve: Long = Reserve): (ZcBond, InputUTXO) = {
    val asset = f"${seq}%064x".replace("0000", "a5a5")
    val terms = Seq(repayment, if (market == ZcMarket.Erg) Erg else 0L, repayment, maturity, maturity - 900L, 5000000L, 0L) ++ payload
    val in = seeded(ctx, UTXO(ZcContracts.script(ZcKind.Bond, Some(market)).contract, erg + reserve,
      tok(asset, 2L) +: collateral.map(t => tok(t._1, t._2)),
      Seq(bytes(asset), bytes(Hex.toHexString(to.hashedPropBytes)), longs(terms: _*),
        tokens(market.tokenId.map(_ -> 1L).toSeq: _*), bytes(expr(rule, market)),
        longs(reserve, maturity - 1000L, maturity)), Some((maturity - 1000L).toInt)))
    ZcBoxes.read(nodeOf(in)).get.asInstanceOf[ZcBond] -> in
  }

  private def oracleBox(ctx: BlockchainContext, price: Long, created: Int): InputUTXO =
    seeded(ctx, UTXO(Contract.SIGMA_TRUE, MinBox, Seq(tok(ZcContracts.OracleNft, 1L)),
      Seq(ErgoValue.of(price), ErgoValue.of(1)), Some(created)))

  private def piece(ctx: BlockchainContext, b: (ZcBond, InputUTXO), s: ZcSettleNow, oracle: Option[InputUTXO] = None,
                    to: Contract = borrower): ZcPiece =
    ZcBatchTransactions.liquidationPiece(ctx, b._1, b._2, s, Some(to), oracle)

  /** The contract's verdict on settling `b` as `s` in the block at `height`. */
  private def signs(ctx: BlockchainContext, b: (ZcBond, InputUTXO), s: ZcSettleNow, height: Long,
                    oracle: Option[InputUTXO] = None): Boolean =
    Try(ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, s, oracle)), feeTo, 0L, height.toInt)).isSuccess

  private def whole(b: ZcBond) = ZcSettleNow(b.collateralErg, b.collateral, None, whole = true, b.maturity)

  // ─── the reference CLI ─────────────────────────────────────────────────────

  "liquidationOf" should "answer what the reference CLI answers" in {
    def assets(s: String) = if (s.isEmpty) Seq.empty else s.split(",").toSeq.map { t =>
      val Array(id, n) = t.split(":"); NodeAsset(id, n.toLong) }
    val source = Source.fromResource("sigmafi/zc-liquidations.tsv")
    val cases = try source.getLines().filterNot(_.startsWith("#")).toVector finally source.close()
    cases should have size 748
    cases.foreach { line =>
      val Array(market, rule, payload, repayment, erg, ts, start, maturity, height, price, expected) = line.split("\t", -1)
      val m = ZcMarket.named(market).get
      val b = ZcBondTerms(m, repayment.toLong, 1L, payload.split(",").filter(_.nonEmpty).map(_.toLong).toIndexedSeq,
        expr(if (rule == "oracle") ZcExpression.OracleLiquidation else ZcExpression.AuctionLiquidation, m), erg.toLong,
        assets(ts), start.toLong, maturity.toLong)
      def show(l: Seq[NodeAsset]) = l.map(t => s"${t.tokenId}:${t.amount}").mkString(",")
      withClue(line + ": ") {
        (ZcRules.liquidationOf(b, height.toLong, if (price == "-") None else Some(price.toLong)) match {
          case Left(_) => "none"
          case Right(ZcOnSale(p, d, e)) => s"sale;$p;$d;$e"
          case Right(ZcSettleNow(v, p, back, w, _)) =>
            s"settle;$v;${show(p)};${back.fold("-") { case (e, t) => s"$e/${show(t)}" }};$w"
        }) shouldBe expected
      }
    }
  }

  // ─── the contracts ─────────────────────────────────────────────────────────

  private val markets = Seq[(ZcMarket, Long)](ZcMarket.Erg -> (2 * Erg + 1L), ZcMarket.SigUsd -> 10001L,
    ZcMarket.Lit -> 1234567891011L, ZcMarket.SigRsv -> 33333L)
  private val M = 1900000L

  /** Collateral of `amount` of the loan's own currency and `others`, with a box minimum of nanoERG in a token market. */
  private def holding(m: ZcMarket, amount: Long, others: (String, Long)*): (Long, Seq[(String, Long)]) =
    m.tokenId.fold((amount, others.toSeq))(id => (2 * MinBox, (id -> amount) +: others.toSeq))

  "A bond that holds its debt in the loan's own currency" should "split from maturity, and not a block before" in
    client.execute { ctx: BlockchainContext =>
      markets.foreach { case (m, repayment) => withClue(s"$m: ") {
        val owed = debtOf(repayment).toLong
        val (erg, ts) = holding(m, owed + 5L * MinBox, x -> 3L)
        val b = bond(ctx, m, repayment, erg, ts, M)
        ZcRules.liquidationOf(ZcBondTerms.of(b._1), M - 1L, None).isLeft shouldBe true
        val s = settling(b._1, M)
        s.whole shouldBe false
        s.back shouldBe defined
        Seq(M, M + 1L, M + AuctionBlocks + 5L).foreach(h => signs(ctx, b, settling(b._1, h), h) shouldBe true)
        signs(ctx, b, s, M - 1L) shouldBe false
        // The lender may not be given everything while the borrower is owed the rest
        signs(ctx, b, whole(b._1), M) shouldBe false
        val packed = ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, s)), feeTo, 0L, M.toInt)
        packed.fees shouldBe Reserve
        val vault = packed.signed.getOutputsToSpend.get(0)
        if (m == ZcMarket.Erg) vault.getValue shouldBe owed
        else vault.getTokens.get(1).getValue shouldBe owed
      }}
    }

  "A bond holding too little of the currency and nothing else" should "go whole to the lender at maturity" in
    client.execute { ctx: BlockchainContext =>
      markets.foreach { case (m, repayment) => withClue(s"$m: ") {
        val short = debtOf(repayment).toLong - 1L
        // A token loan ignores up to 0.001 ERG beside its currency
        val b = bond(ctx, m, repayment, if (m == ZcMarket.Erg) short else MinBox, m.tokenId.map(_ -> short).toSeq, M)
        settling(b._1, M).whole shouldBe true
        signs(ctx, b, settling(b._1, M), M) shouldBe true
        signs(ctx, b, whole(b._1), M - 1L) shouldBe false
        if (m != ZcMarket.Erg) {
          val more = bond(ctx, m, repayment, MinBox + 1L, m.tokenId.map(_ -> short).toSeq, M)
          ZcRules.liquidationOf(ZcBondTerms.of(more._1), M, None).toOption.get shouldBe a[ZcOnSale]
          signs(ctx, more, whole(more._1), M) shouldBe false
        }
      }}
    }

  "Collateral up for sale" should "wait 1,440 blocks for a buyer before it goes whole to the lender" in
    client.execute { ctx: BlockchainContext =>
      markets.foreach { case (m, repayment) => withClue(s"$m: ") {
        val b = bond(ctx, m, repayment, 5L * MinBox, Seq(x -> 7L), M)
        Seq(M, M + 1L, M + AuctionBlocks - 1L).foreach { h =>
          ZcRules.liquidationOf(ZcBondTerms.of(b._1), h, None).toOption.get shouldBe a[ZcOnSale]
          signs(ctx, b, whole(b._1), h) shouldBe false
        }
        val end = settling(b._1, M + AuctionBlocks)
        end shouldBe whole(b._1).copy(from = M + AuctionBlocks)
        signs(ctx, b, end, M + AuctionBlocks) shouldBe true
        signs(ctx, b, end, M + AuctionBlocks + 100L) shouldBe true
      }}
    }

  "An early liquidation" should "split at the oracle price, in ERG, in SigUSD, or in both" in
    client.execute { ctx: BlockchainContext =>
      val price = 500000000L // 0.5 ERG a dollar
      val h = M - 100L
      val oracle = oracleBox(ctx, price, h.toInt - 5)
      Seq[(ZcMarket, Long, Long, Seq[(String, Long)])](
        (ZcMarket.Erg, 2 * Erg, 27 * Erg / 10, Seq(x -> 4L)),
        (ZcMarket.Erg, 2 * Erg, 2L * MinBox, Seq(Usd -> 560L, x -> 4L)),
        (ZcMarket.Erg, 2 * Erg, Erg, Seq(Usd -> 380L)),
        (ZcMarket.SigUsd, 1000L, 27 * Erg / 5, Seq.empty),
        (ZcMarket.SigUsd, 1000L, 2L * MinBox, Seq(Usd -> 1400L)),
        (ZcMarket.SigUsd, 1000L, 3 * Erg, Seq(Usd -> 700L, x -> 4L))
      ).foreach { case (m, repayment, erg, ts) => withClue(s"$m $erg $ts: ") {
        val b = bond(ctx, m, repayment, erg, ts, M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))
        val facts = ZcBondTerms.of(b._1)
        val read = ZcBoxes.oracle(nodeOf(oracle))
        val (s: ZcSettleNow, reads) = ZcRules.liquidationFor(facts, h, h, read).toOption.get
        reads shouldBe read
        s.whole shouldBe false
        s.back shouldBe defined
        signs(ctx, b, s, h, Some(oracle)) shouldBe true
        // The borrower cannot be shorted by a nanoERG or a token
        val short = s.back.map { case (e, t) => if (e > MinBox) (e - 1L) -> t else e -> t.map(a => a.copy(amount = a.amount - 1L)) }
        signs(ctx, b, s.copy(back = short), h, Some(oracle)) shouldBe false
        // The auction takes over at maturity: only a bond holding its debt in its own currency still splits, and an
        // early split is not offered to land there
        val own = m.tokenId.fold(erg)(id => ts.toMap.getOrElse(id, 0L))
        signs(ctx, b, s, M, Some(oracleBox(ctx, price, M.toInt - 5))) shouldBe (own >= debtOf(repayment).toLong)
        ZcRules.liquidationFor(facts, M - 1L, M, read.map(o => o.copy(box = o.box.copy(creationHeight = M.toInt - 5)))).isLeft shouldBe true
      }}
      // Worth less than the debt: all of it to the lender, unpriced tokens too
      val under = bond(ctx, ZcMarket.Erg, 2 * Erg, Erg, Seq(x -> 4L), M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))
      settling(under._1, h, Some(price)).whole shouldBe true
      signs(ctx, under, settling(under._1, h, Some(price)), h, Some(oracle)) shouldBe true
    }

  "The oracle rule" should "wait for maturity in a token market, and with terms that can never fire" in
    client.execute { ctx: BlockchainContext =>
      val oracle = oracleBox(ctx, 500000000L, M.toInt - 105)
      val h = M - 100L
      val cases = Seq(bond(ctx, ZcMarket.Lit, 1000L, 5L * MinBox, Seq(ZcMarket.Lit.tokenId.get -> 2000L), M,
          ZcExpression.OracleLiquidation, Seq(1000000L, 60L)),
        bond(ctx, ZcMarket.Erg, Erg, 2 * Erg, Seq.empty, M, ZcExpression.OracleLiquidation, Seq(0L, 60L)),
        bond(ctx, ZcMarket.Erg, Erg, 2 * Erg, Seq.empty, M, ZcExpression.OracleLiquidation, Seq(1000000L, 100001L)))
      cases.foreach { b =>
        val facts = ZcBondTerms.of(b._1)
        ZcRules.ownRatio(facts) shouldBe None
        ZcRules.liquidationFor(facts, h, h, ZcBoxes.oracle(nodeOf(oracle))).isLeft shouldBe true
        signs(ctx, b, settling(b._1, M), h, Some(oracle)) shouldBe false
        signs(ctx, b, settling(b._1, M), M) shouldBe true
      }
    }

  "A borrower with the longest script allowed" should "get 30 collateral tokens back in one box" in
    client.execute { ctx: BlockchainContext =>
      val script = ZcContracts.script(ZcKind.Bond, Some(ZcMarket.Erg)).contract
      script.propBytes.length shouldBe ZcRules.longestBorrower(ZcMarket.Erg)
      val ts = (1 to 30).map(i => f"cc$i%062x" -> Long.MaxValue / 2)
      val b = bond(ctx, ZcMarket.Erg, 2 * Erg, 22 * Erg / 10, ts, M, to = script)
      val packed = ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, settling(b._1, M), to = script)), feeTo, 0L, M.toInt)
      packed.signed.getOutputsToSpend.get(1).getTokens should have size 30
    }

  // ─── the batcher ───────────────────────────────────────────────────────────

  private def disclose(api: NodeApi, box: NodeBox, tree: Option[String]): Unit =
    when(api.indexedTransactionById(box.transactionId)).thenReturn(Success(Some(IndexedTransaction(box.transactionId, Seq.empty,
      Seq.empty, tree.map(t => IndexedBox(box.copy(ergoTree = t), "", 100, 1L)).toSeq, 100, 1, "", 0L, 0, 0L, 100))))

  /** What a build at `height` settles, for this miner's block or as a broadcast waiting `wait` blocks. */
  private def built(ctx: BlockchainContext, height: Long, oracle: Option[NodeBox], bonds: Seq[NodeBox], wait: Option[Int] = None,
                    undisclosed: Set[String] = Set.empty): ZcBatchBuild = {
    val chain = new ScriptedChain
    val resolver = new ZcResolver(() => chain.api, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
    bonds.foreach(b => disclose(chain.api, b, if (undisclosed(b.boxId)) None else Some(borrower.ergoTreeHex)))
    val book = ZcBook.seeded(height.toInt - 1, "00" * 32, bonds.map(b => ZcEntry(ZcBoxes.read(b).get, 100)),
      oracle.map(_ -> (height.toInt - 5)).toSeq, cut = false)
    ZcBatchPlanner.build(ctx, wallet, book, resolver, SigmaFiBatchingConfig.Default, height.toInt,
      minerFee = if (wait.isDefined) 1000000L else 0L, feeTo = feeTo, slots = 10, allowance = CandidateBudget.Unbounded,
      deadline = None, broadcastWait = wait)
  }
  private def settled(b: ZcBatchBuild): Set[String] = b.txs.flatMap(_._1.spentIds).toSet

  "The batcher" should "settle twenty bonds at once, some paying the borrower, and drop only the one that cannot be" in
    client.execute { ctx: BlockchainContext =>
      val good = (1 to 19).map { i =>
        val m = markets(i % 4)
        val owed = debtOf(m._2).toLong
        if (i % 2 == 0) bond(ctx, m._1, m._2, 5L * MinBox, Seq(x -> i.toLong), M - AuctionBlocks)
        else { val (erg, ts) = holding(m._1, owed + 5L * MinBox); bond(ctx, m._1, m._2, erg, ts, M) }
      }
      // Its rule wants the index at variable 2 to hold the borrower's own script, and this one's is another's
      val bad = bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M, to = Contract.SIGMA_TRUE)
      val run = built(ctx, M, None, (good :+ bad).map(b => nodeOf(b._2)), undisclosed = Set(bad._1.boxId))
      settled(run) shouldBe good.map(_._1.boxId).toSet
      run.txs should have size 1

      val pieces = good.map(b => piece(ctx, b, settling(b._1, M))) :+ piece(ctx, bad, settling(bad._1, M), to = Contract.SIGMA_TRUE)
      pieces.map(_.outputs.size).toSet shouldBe Set(1, 2)
      ZcBatchTransactions.pack(ctx, wallet, pieces, feeTo, 0L, M.toInt).fees shouldBe 20L * Reserve
    }

  it should "leave collateral that is for sale to buyers, and count its wait from the end of the sale" in
    client.execute { ctx: BlockchainContext =>
      val sale = nodeOf(bond(ctx, ZcMarket.Lit, 1000L, 5L * MinBox, Seq(x -> 7L), M)._2)
      val split = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M)._2)
      settled(built(ctx, M, None, Seq(sale, split))) shouldBe Set(split.boxId)
      settled(built(ctx, M + AuctionBlocks - 1L, None, Seq(sale))) shouldBe empty
      settled(built(ctx, M + AuctionBlocks, None, Seq(sale))) shouldBe Set(sale.boxId)
      // A broadcast signed at h lands at h + 1, and waits 10 blocks from the height each was first allowed at
      def broadcast(h: Long) = settled(built(ctx, h, None, Seq(sale, split), wait = Some(10)))
      broadcast(M + 8L) shouldBe empty
      broadcast(M + 9L) shouldBe Set(split.boxId)
      broadcast(M + AuctionBlocks + 8L) shouldBe Set(split.boxId)
      broadcast(M + AuctionBlocks + 9L) shouldBe Set(split.boxId, sale.boxId)
    }

  it should "broadcast an early split only while it can still land before maturity" in
    client.execute { ctx: BlockchainContext =>
      val b = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 27 * Erg / 10, Seq.empty, M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))._2)
      val oracle = Some(nodeOf(oracleBox(ctx, 500000000L, M.toInt - 30)))
      settled(built(ctx, M - 2L, oracle, Seq(b), wait = Some(0))) shouldBe Set(b.boxId)
      settled(built(ctx, M - 1L, oracle, Seq(b), wait = Some(0))) shouldBe empty
      settled(built(ctx, M - 1L, oracle, Seq(b))) shouldBe Set(b.boxId)
    }

  it should "send a bond whose borrower is not disclosed only whole, where the rule allows that" in
    client.execute { ctx: BlockchainContext =>
      val split = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M)._2)
      val short = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, Erg, Seq.empty, M)._2)
      settled(built(ctx, M, None, Seq(split, short), undisclosed = Set(split.boxId, short.boxId))) shouldBe Set(short.boxId)
    }

  it should "serve the 0.005 ERG reserve a series may set" in
    client.execute { ctx: BlockchainContext =>
      def of(reserve: Long) = nodeOf(bond(ctx, ZcMarket.Erg, Erg / 5, Erg, Seq.empty, M, reserve = reserve)._2)
      val (least, under) = (of(5000000L), of(4999999L))
      settled(built(ctx, M, None, Seq(least, under))) shouldBe Set(least.boxId)
    }

  it should "look up the borrowers of the next bonds to mature first, before they are due" in
    client.execute { ctx: BlockchainContext =>
      val chain = new ScriptedChain
      val resolver = new ZcResolver(() => chain.api, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default))
      val bonds = Seq(300L, 100L, 200L).map(d => bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M + d)._1)
      // Each names another borrower, so each takes its own read
      val named = bonds.zipWithIndex.map { case (b, i) => b.copy(borrowerHash = hashOf(party(60 + i))) }
      named.zipWithIndex.foreach { case (b, i) => disclose(chain.api, b.box, Some(party(60 + i))) }
      val book = ZcBook.seeded(M.toInt, "00" * 32, named.map(ZcEntry(_, 100)), Seq.empty, cut = false)
      ZcBatchPlanner.warmCaches(book, ctx, resolver, SigmaFiBatchingConfig.Default, M, new ZcBudget(2))
      named.map(b => resolver.knownDisclosed(b)) shouldBe Seq(None, Some(true), Some(true))
      ZcBatchPlanner.warmCaches(book, ctx, resolver, SigmaFiBatchingConfig.Default, M, new ZcBudget(2))
      named.map(b => resolver.knownDisclosed(b)) shouldBe Seq.fill(3)(Some(true))
    }
}
