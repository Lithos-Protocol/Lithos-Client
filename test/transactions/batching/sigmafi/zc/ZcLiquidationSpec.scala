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
  import ZcPricing.debtOf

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

  private def piece(ctx: BlockchainContext, b: (ZcBond, InputUTXO), s: ZcLiquidation, height: Long, oracle: Option[InputUTXO] = None,
                    to: Contract = borrower): ZcPiece =
    ZcBatchTransactions.liquidationPiece(ctx, b._1, b._2, s, Some(to), oracle, height.toInt)

  /** The contract's verdict on settling `b` as `s` in the block at `height`, `change` making something else of its outputs. */
  private def signs(ctx: BlockchainContext, b: (ZcBond, InputUTXO), s: ZcLiquidation, height: Long, oracle: Option[InputUTXO] = None,
                    change: Seq[UTXO] => Seq[UTXO] = identity): Boolean = Try {
    val p = piece(ctx, b, s, height, oracle)
    ZcBatchTransactions.pack(ctx, wallet, Seq(p.copy(outputs = change(p.outputs))), feeTo, 0L, height.toInt)
  }.isSuccess

  private def whole(b: ZcBond) = ZcSettleNow(b.collateralErg, b.collateral, None, whole = true, b.maturity)
  private def does(b: ZcBond, height: Long, price: Option[Long] = None): ZcLiquidation =
    ZcRules.liquidationOf(ZcBondTerms.of(b), height, price).toOption.get

  // ─── the reference CLI ─────────────────────────────────────────────────────

  "liquidationOf" should "answer what the reference CLI answers" in {
    def assets(s: String) = if (s.isEmpty) Seq.empty else s.split(",").toSeq.map { t =>
      val Array(id, n) = t.split(":"); NodeAsset(id, n.toLong) }
    val source = Source.fromResource("sigmafi/zc-liquidations.tsv")
    val cases = try source.getLines().filterNot(_.startsWith("#")).toVector finally source.close()
    cases should have size 985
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
          case Right(ZcStartSale(at, _)) => s"sale;$at"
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
        Seq(M, M + 1L, M + 5000L).foreach(h => signs(ctx, b, settling(b._1, h), h) shouldBe true)
        signs(ctx, b, s, M - 1L) shouldBe false
        // The lender may not be given everything while the borrower is owed the rest
        signs(ctx, b, whole(b._1), M) shouldBe false
        // Nor does a vault that holds the debt sell anything
        signs(ctx, b, ZcStartSale(30000L, M), M) shouldBe false
        val packed = ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, s, M)), feeTo, 0L, M.toInt)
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
          does(more._1, M) shouldBe ZcStartSale(30000L, M)
          signs(ctx, more, whole(more._1), M) shouldBe false
        }
      }}
    }

  "Collateral that needs a buyer" should "go on sale from the lender's vault at maturity, on exactly its rule's terms" in
    client.execute { ctx: BlockchainContext =>
      markets.foreach { case (m, repayment) => withClue(s"$m: ") {
        val (_, own) = holding(m, repayment / 3, x -> 7L)
        val b = bond(ctx, m, repayment, if (m == ZcMarket.Erg) repayment / 3 else 5L * MinBox, own, M, payload = Seq(45000L))
        val s = ZcStartSale(45000L, M)
        Seq(M, M + 1L, M + 5000L).foreach { h => does(b._1, h) shouldBe s; signs(ctx, b, s, h) shouldBe true }
        signs(ctx, b, s, M - 1L) shouldBe false
        signs(ctx, b, whole(b._1), M) shouldBe false
        // Whoever starts the sale keeps the fee reserve, and every term but the height is the bond's
        val packed = ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, s, M)), feeTo, 0L, M.toInt)
        packed.fees shouldBe Reserve
        val vault = ZcBoxes.read(ZcBatchTransactions.nodeBoxOf(packed.signed.getOutputsToSpend.get(0), packed.txId, 0)).get.asInstanceOf[ZcSettlement]
        vault.sale shouldBe Some(ZcSaleTerms(m, repayment, 45000L, M, ZcSalePricing.Whole, repayment / 3, b._1.borrowerHash))
        (vault.bondBoxId, vault.box.value, vault.proceeds) shouldBe ((b._1.boxId, b._1.collateralErg, b._1.collateral))
        def sells(repays: Long = repayment, start: Long = 45000L, began: Long = M, left: Long = ZcSalePricing.Whole, held: Long = repayment / 3,
                  to: String = b._1.borrowerHash, rule: Option[String] = None, stamp: Long = M): Boolean =
          signs(ctx, b, s, M, change = out => out.map { o =>
            val regs = ZcSaleFixtures.saleRegisters(m, repays, start, began, left, held, to)
            o.setRegs(o.registers.take(2) ++ rule.fold(regs)(r => bytes(r) +: regs.tail): _*).setCreationHeight(stamp.toInt) })
        sells() shouldBe true
        // The height may trail inclusion by 8 blocks, and the vault's stamp by 15
        (sells(began = M - 8L), sells(began = M - 9L), sells(began = M + 1L)) shouldBe ((true, false, false))
        (sells(stamp = M - 15L), sells(stamp = M - 16L)) shouldBe ((true, false))
        Seq(sells(repays = repayment - 1L), sells(start = 44999L), sells(left = ZcSalePricing.Whole - 1L), sells(held = repayment / 3 + 1L),
          sells(to = "ab" * 32), sells(rule = Some("ab" * 32))) shouldBe Seq.fill(6)(false)
        signs(ctx, b, s, M, change = _.map(o => o.setRegs(o.registers.take(2): _*))) shouldBe false
      }}
    }

  it should "sell early from 1.2 times the ratio, once a fresh oracle has it under that" in
    client.execute { ctx: BlockchainContext =>
      val price = 500000000L // 0.5 ERG a dollar
      val h = M - 100L
      val oracle = oracleBox(ctx, price, h.toInt - 5)
      val read = ZcBoxes.oracle(nodeOf(oracle))
      Seq[(ZcMarket, Long, Long, Seq[(String, Long)], Long, Long)](
        (ZcMarket.Erg, 2 * Erg, 2L * MinBox, Seq(Usd -> 560L), 15000L, 18000L),
        (ZcMarket.Erg, 2 * Erg, Erg, Seq(Usd -> 380L), 15000L, 18000L),
        // A token the oracle cannot price may be worth more, so 300% is the least there, and 600% the most anywhere
        (ZcMarket.Erg, 2 * Erg, 2L * MinBox, Seq(Usd -> 560L, x -> 4L), 15000L, 30000L),
        (ZcMarket.Erg, 2 * Erg, 2L * MinBox, Seq(Usd -> 560L, x -> 4L), 26000L, 31200L),
        (ZcMarket.SigUsd, 1000L, 7 * Erg, Seq.empty, 15000L, 18000L),
        (ZcMarket.SigUsd, 1000L, 5 * Erg, Seq(Usd -> 300L), 52000L, 60000L)
      ).foreach { case (m, repayment, erg, ts, ratio, start) => withClue(s"$m $erg $ts: ") {
        val b = bond(ctx, m, repayment, erg, ts, M, ZcExpression.OracleLiquidation, Seq(ratio, 60L))
        val facts = ZcBondTerms.of(b._1)
        ZcRules.liquidationFor(facts, h, h, read) shouldBe Right(ZcStartSale(start, facts.start) -> read)
        signs(ctx, b, ZcStartSale(start, 0L), h, Some(oracle)) shouldBe true
        signs(ctx, b, ZcStartSale(start - 1L, 0L), h, Some(oracle)) shouldBe false
        signs(ctx, b, whole(b._1), h, Some(oracle)) shouldBe false
        // At maturity the start is the borrower's own, and an early one is not offered to land there
        signs(ctx, b, ZcStartSale(start, 0L), M, Some(oracleBox(ctx, price, M.toInt - 5))) shouldBe (start == 30000L)
        ZcRules.liquidationFor(facts, M - 1L, M, read.map(o => o.copy(box = o.box.copy(creationHeight = M.toInt - 5)))).isLeft shouldBe true
        // Over the ratio nothing happens yet
        val rich = bond(ctx, m, repayment, erg * 20, ts.map(t => t._1 -> t._2 * 20), M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))
        ZcRules.liquidationFor(ZcBondTerms.of(rich._1), h, h, read).isLeft shouldBe true
        signs(ctx, rich, ZcStartSale(18000L, 0L), h, Some(oracle)) shouldBe false
      }}
    }

  it should "be divided at once, early too, when it holds the debt in the loan's own currency" in
    client.execute { ctx: BlockchainContext =>
      val h = M - 100L
      val oracle = oracleBox(ctx, 500000000L, h.toInt - 5)
      Seq[(ZcMarket, Long, Long, Seq[(String, Long)])]((ZcMarket.Erg, 2 * Erg, 27 * Erg / 10, Seq(x -> 4L)),
        (ZcMarket.SigUsd, 1000L, 2L * MinBox, Seq(Usd -> 1400L))).foreach { case (m, repayment, erg, ts) => withClue(s"$m: ") {
        val b = bond(ctx, m, repayment, erg, ts, M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))
        val s = settling(b._1, h, Some(500000000L))
        (s.whole, s.back.isDefined) shouldBe ((false, true))
        signs(ctx, b, s, h, Some(oracle)) shouldBe true
        // The borrower cannot be shorted by a nanoERG or a token
        val short = s.back.map { case (e, t) => if (e > MinBox) (e - 1L) -> t else e -> t.map(a => a.copy(amount = a.amount - 1L)) }
        signs(ctx, b, s.copy(back = short), h, Some(oracle)) shouldBe false
      }}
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
      val packed = ZcBatchTransactions.pack(ctx, wallet, Seq(piece(ctx, b, settling(b._1, M), M, to = script)), feeTo, 0L, M.toInt)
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

  "The batcher" should "start sales and settle twenty bonds at once, some paying the borrower, and drop only the one that cannot be" in
    client.execute { ctx: BlockchainContext =>
      val good = (1 to 19).map { i =>
        val m = markets(i % 4)
        val owed = debtOf(m._2).toLong
        if (i % 2 == 0) bond(ctx, m._1, m._2, 5L * MinBox, Seq(x -> i.toLong), M)
        else { val (erg, ts) = holding(m._1, owed + 5L * MinBox); bond(ctx, m._1, m._2, erg, ts, M) }
      }
      // Its rule wants the index at variable 2 to hold the borrower's own script, and this one's is another's
      val bad = bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M, to = Contract.SIGMA_TRUE)
      val run = built(ctx, M, None, (good :+ bad).map(b => nodeOf(b._2)), undisclosed = Set(bad._1.boxId))
      settled(run) shouldBe good.map(_._1.boxId).toSet
      run.txs should have size 1

      val pieces = good.map(b => piece(ctx, b, does(b._1, M), M)) :+ piece(ctx, bad, settling(bad._1, M), M, to = Contract.SIGMA_TRUE)
      pieces.map(_.outputs.size).toSet shouldBe Set(1, 2)
      ZcBatchTransactions.pack(ctx, wallet, pieces, feeTo, 0L, M.toInt).fees shouldBe 20L * Reserve
    }

  it should "start a sale at maturity as it settles a split, and count its wait from there" in
    client.execute { ctx: BlockchainContext =>
      val sale = nodeOf(bond(ctx, ZcMarket.Lit, 1000L, 5L * MinBox, Seq(x -> 7L), M)._2)
      val split = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M)._2)
      settled(built(ctx, M - 1L, None, Seq(sale, split))) shouldBe empty
      settled(built(ctx, M, None, Seq(sale, split))) shouldBe Set(sale.boxId, split.boxId)
      // A broadcast signed at h lands at h + 1, and waits 10 blocks from the height each was first allowed at
      def broadcast(h: Long) = settled(built(ctx, h, None, Seq(sale, split), wait = Some(10)))
      broadcast(M + 8L) shouldBe empty
      broadcast(M + 9L) shouldBe Set(sale.boxId, split.boxId)
    }

  it should "broadcast an early liquidation only while it can still land before maturity" in
    client.execute { ctx: BlockchainContext =>
      val b = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 27 * Erg / 10, Seq.empty, M, ZcExpression.OracleLiquidation, Seq(15000L, 60L))._2)
      val oracle = Some(nodeOf(oracleBox(ctx, 500000000L, M.toInt - 30)))
      settled(built(ctx, M - 2L, oracle, Seq(b), wait = Some(0))) shouldBe Set(b.boxId)
      settled(built(ctx, M - 1L, oracle, Seq(b), wait = Some(0))) shouldBe empty
      settled(built(ctx, M - 1L, oracle, Seq(b))) shouldBe Set(b.boxId)
    }

  it should "leave a sale or a split alone until its borrower is disclosed, and send whole what owes them nothing" in
    client.execute { ctx: BlockchainContext =>
      val split = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, 3 * Erg, Seq.empty, M)._2)
      val short = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, Erg, Seq.empty, M)._2)
      val sale = nodeOf(bond(ctx, ZcMarket.Erg, 2 * Erg, Erg, Seq(x -> 7L), M)._2)
      val all = Seq(split, short, sale)
      settled(built(ctx, M, None, all, undisclosed = all.map(_.boxId).toSet)) shouldBe Set(short.boxId)
      settled(built(ctx, M, None, all)) shouldBe all.map(_.boxId).toSet
    }

  it should "serve the 0.005 ERG reserve a series may set" in
    client.execute { ctx: BlockchainContext =>
      def of(reserve: Long) = nodeOf(bond(ctx, ZcMarket.Erg, Erg / 5, Erg, Seq.empty, M, reserve = reserve)._2)
      val (least, under) = (of(5000000L), of(4999999L))
      settled(built(ctx, M, None, Seq(least, under))) shouldBe Set(least.boxId)
    }

  it should "find the borrower of a loan on sale in the fill that made it, when the last buyer did not name them" in
    client.execute { ctx: BlockchainContext =>
      val w = new ZcSaleWorld(ctx, wallet, ctx.getHeight)
      val sale = w.loan(ZcMarket.Erg, 2 * Erg, Erg, Seq(x -> 10L), since = 60L).record
      def found(fill: Option[String]): Option[String] = {
        val chain = new ScriptedChain
        val made = order(sale.asset).copy(transactionId = "f0" * 32)
        disclose(chain.api, sale.box, None)
        disclose(chain.api, made.copy(transactionId = "fa" * 32), fill)
        when(chain.api.indexedBoxById(sale.asset)).thenReturn(Success(Some(IndexedBox(made, "", 100, 1L, Some("fa" * 32), Some(110)))))
        new ZcResolver(() => chain.api, new ZcTracker(() => chain.api, ExecutionContext.global, ZcConfig.Default)).script(sale, pending = false, new ZcBudget(8))
      }
      found(Some(w.borrower.ergoTreeHex)) shouldBe Some(w.borrower.ergoTreeHex)
      found(None) shouldBe None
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
