package transactions.batching.sigmafi.zc

import lithosdex.LDHelpers
import lithosdex.v2.{LD2PublicGate, LD2Scripts, LD2Settlement, LD2Swaps}
import mutations.NodeWallet
import node.MutationConversions._
import node.model.{NodeAsset, NodeBox, NodeInput, NodeSpendingProof, NodeTransaction}
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.scalaapi.scalaByteType
import org.ergoplatform.appkit.{BlockchainContext, ErgoType, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import sigma.Colls
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import state.synchronization.CompleteMempool
import state.synchronization.CompleteMempool.MempoolTx
import support.{FakeNodeContext, LDNodeFixtures}
import transactions.batching.arb._
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.tracking.ScriptedChain
import transactions.candidate.BlockTxMessages.Supersede
import transactions.candidate.CandidateBundle
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.collection.JavaConverters._
import scala.io.Source
import scala.concurrent.duration._
import scala.util.{Success, Try}

/**
 * ZC collateral bought with what it sells for, `[venues, ZC box] -> [venue, gain, venues, ZC outputs, ...]`, signed offline against
 * the pinned ZC contracts, the ErgoDEX and LithosDex V2 pool contracts and the SigmaUSD bank's: that no box of this wallet's pays,
 * at sizes no stake would cover; the sales that follow; which pools may share a transaction; and what the mempool leaves of them.
 */
class ZcDirectSaleSpec extends AnyFlatSpec with Matchers with MockitoSugar with LoneElement {

  import ArbFixtures.{Erg => _, id => arbId, _}
  import ZcFixtures.{Erg => _, _}
  import ZcPricing.ShareCount

  private val Erg = 1000000000L
  private val MinBox = ZcBoxes.MinBox
  private val Fee = Parameters.MinFee
  private val SigUsd = ZcContracts.SigUsdId
  private val TokenA = "aa" * 32
  private val TokenB = "bb" * 32
  private val Unpriced = "cc" * 32

  private val (nodeContext, _, wallet) = FakeNodeContext(mock[node.NodeApi], numAddresses = 1)
  private val client = nodeContext.getClient
  /** Whoever a purchase owes: a lot's seller, a loan's borrower. */
  private val owed: Contract = Contract.fromErgoContract(NodeWallet(FakeNodeContext.proverWith(FakeNodeContext.offlineClient(), 2)).addresses(1).toErgoContract)
  private val owedHash: String = Hex.toHexString(owed.hashedPropBytes)

  private var seq = 300
  private def nextId(): ErgoId = { seq += 1; ErgoId.create(f"$seq%064x") }
  private def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  private def boxOf(ctx: BlockchainContext, u: UTXO): NodeBox = {
    val in = u.toInput(ctx, nextId(), 0)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  }
  private def input(ctx: BlockchainContext, b: NodeBox): InputUTXO = {
    val in = SigmaFiBoxes.input(b, ctx).get
    in.id.toString shouldBe b.boxId
    in
  }
  private def bookOf(h: Int, boxes: NodeBox*): ZcBook =
    ZcBook.seeded(h, "00" * 32, boxes.flatMap(b => ZcBoxes.read(b).map(ZcEntry(_, h - 5))), Seq.empty, cut = false)
  private def out(tx: ZcBatchTx, i: Int): NodeBox = ZcBatchTransactions.nodeBoxOf(tx.signed.getOutputsToSpend.get(i), tx.txId, i)
  private def outs(tx: ZcBatchTx): Vector[NodeBox] = tx.signed.getOutputsToSpend.asScala.indices.map(out(tx, _)).toVector
  private def spentBy(tx: ZcBatchTx): Vector[String] = tx.signed.getSignedInputs.asScala.map(_.getId.toString).toVector

  // ─── what is for sale ────────────────────────────────────────────────────

  private def lot(ctx: BlockchainContext, h: Int, market: ZcMarket, price: Long, value: Long, tokens: Token*): NodeBox =
    boxOf(ctx, UTXO(ZcContracts.script(ZcKind.LotAuction, Some(market)).contract, value, tokens,
      Seq(bytes(owedHash), longs(price, price, h - 10L, h + 100L, h + 500L, 2000000L)), Some(h - 10)))

  /** A defaulted loan of `market` holding `erg` and `tokens`, 60 blocks into its sale: 150% of the repayment buys all of it. */
  private def defaulted(ctx: BlockchainContext, h: Int, market: ZcMarket, repayment: Long, erg: Long, tokens: Token*): NodeBox = {
    val own = market.tokenId.fold(erg)(id => tokens.filter(_.id.toString == id).map(_.amount).sum)
    boxOf(ctx, UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, erg, tok(f"${seq + 5000}%064x", 2L) +: tokens,
      Seq(bytes("b0" * 32), byte(1)) ++ ZcSaleFixtures.saleRegisters(market, repayment, 30000L, h - 60L, ZcSalePricing.Whole, own, owedHash), Some(h - 20)))
  }

  /** What such a sale left a series of a loan repaying `face`: `erg` and `tokens`, 60 blocks into the pool's own auction, at its floor. */
  private def auctioned(ctx: BlockchainContext, h: Int, market: ZcMarket, face: Long, erg: Long, tokens: Token*): NodeBox =
    boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SeriesSlot, Some(market)).contract, 2 * MinBox + 2000000L + erg, tok("ad" * 32, 1L) +: tokens,
      Seq(ZcSaleFixtures.counted(ZcSalePricing.Whole), ZcSaleFixtures.counted(if (market.tokenId.isEmpty) erg else 0L), bytes(""),
        bytes("be" * 32 + owedHash + ZcSeries.standardRules(market).settlement),
        longs(face, face * 9 / 10, 2000000L, 2000000L, 11000L, 8000L, 60L, 90L, 90L, h - 60L, 0L, 50000000L, face * 11 / 10, 0L), byte(1)),
      Some(h - 20)))

  /** A Dutch share vault at its floor auction, owed `repayment` of `currency`: 80% of that at most. */
  private def vault(ctx: BlockchainContext, h: Int, currency: String, repayment: Long, value: Long, tokens: Token*): NodeBox =
    boxOf(ctx, UTXO(ZcContracts.script(ZcKind.DutchAuctionVault, None).contract, value, tok("55" * 32, ShareCount + 1L) +: tokens,
      Seq(bytes("66" * 32), longs(ShareCount, ShareCount, 5000000L), byte(1), longs(repayment, 11000L, 8000L, 60L, 180L, Long.MaxValue, h - 100L,
        ZcSalePricing.Whole, if (currency.isEmpty) value else 0L), bytes(currency)), Some(h - 100)))

  // ─── venues ────────────────────────────────────────────────────────────

  private def dex(ctx: BlockchainContext, n: Int, token: String, erg: Long, amount: Long): ArbPoolEntry =
    entry(ctx, nativePool(ctx, arbId(n), token, erg, amount))
  /** 1,000 of TokenA a ERG, and 200 cents a ERG, deep enough for hundreds of ERG. */
  private def poolA(ctx: BlockchainContext): ArbPoolEntry = dex(ctx, 1, TokenA, 100000 * Erg, 100000000L)
  private def poolUsd(ctx: BlockchainContext): ArbPoolEntry = dex(ctx, 2, SigUsd, 100000 * Erg, 20000000L)

  private lazy val bankDoc = {
    val source = Source.fromResource("arb/sigmausd-bank.json")
    try new com.google.gson.JsonParser().parse(source.mkString).getAsJsonObject finally source.close()
  }
  private lazy val bankBox: NodeBox = NodeCodecs.box(bankDoc.getAsJsonObject("bank"))
  private lazy val bankOracle: NodeBox = NodeCodecs.box(bankDoc.getAsJsonObject("oracle"))
  private lazy val bank: Seq[ArbPoolEntry] = SigmaUsdArbPool.read(bankBox, bankOracle).map(ArbPoolEntry(_, bankBox))

  private lazy val ld2 = LD2Scripts(nodeContext.getNetwork, LD2Scripts.Protocol.forNetwork(nodeContext.getNetwork, ErgoId.create("71" * 32)))
  private def zero = ErgoValue.of(java.math.BigInteger.ZERO)
  private def byteColls(values: Seq[Array[Byte]]) = ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))

  /** A V2 position of `x`, ERG when empty, against `y`, at its public tier for a block none of `lenders` mines. */
  private def v2(ctx: BlockchainContext, n: Int, x: String, xAmount: Long, y: String, yAmount: Long, h: Int): ArbPoolEntry = {
    val (id, rent) = (ErgoId.create(f"51$n%062x"), 2 * Erg)
    val held = Seq(Token(id, 2L)) ++ (if (x.isEmpty) Nil else Seq(tok(x, xAmount))) :+ tok(y, yAmount)
    val b = LDNodeFixtures.nodeBox(ctx, UTXO(ld2.cl.guard, rent + (if (x.isEmpty) xAmount else 0L), held,
      Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L), ErgoValue.pairOf(ErgoValue.of(BigInt(xAmount).bigInteger), ErgoValue.of(BigInt(yAmount).bigInteger)),
        longs(0L, 0L, rent), byteColls(Seq(Hex.decode(x), Hex.decode(y))))), 0, f"a2$n%062x")
    val emission = LDNodeFixtures.nodeBox(ctx, UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), Erg,
      Seq(Token(ld2.protocol.emissionNft, 1L), tok("c9" * 32, 1000L)),
      Seq(ErgoValue.of(7), byteColls(Seq.empty), ErgoValue.of(0L), ErgoValue.of(0L))), 0, "c1" * 32).toInputUTXO(ctx)
    val singleton = LDNodeFixtures.nodeBox(ctx, UTXO(ld2.settlement, Erg, Seq(tok("71" * 32, 1L)),
      Seq(longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(ld2.poolTypes), ErgoValue.of(Colls.fromArray(ld2.settlementOpHashes), scalaByteType),
        ErgoValue.pairOf(ErgoValue.of(0), ErgoValue.of(Colls.fromArray(LD2Settlement.stateHash(Seq.empty)), scalaByteType)),
        bytes("00" * 32))), 0, "c2" * 32).toInputUTXO(ctx)
    ArbPoolEntry(LithosDexV2ArbPool(LD2Swaps.position(b.toInputUTXO(ctx), ld2, id).get, LD2PublicGate(emission, singleton, Vector.empty), h), b)
  }

  /** A V2 position paying out at most 100 ERG, on the curve of a pool of 10,000 at 1,000 of TokenA an ERG. For pricing alone. */
  private def concentrated(ctx: BlockchainContext, n: Int, h: Int): ArbPoolEntry = {
    val flat = v2(ctx, n, "", 100 * Erg, TokenA, 100000L, h)
    val p = flat.pool.asInstanceOf[LithosDexV2ArbPool]
    ArbPoolEntry(p.copy(reserves = p.reserves.copy(virtualX = BigInt(9900 * Erg), virtualY = BigInt(9900000L))), flat.box)
  }

  // ─── one purchase ────────────────────────────────────────────────────────

  private def best(h: Int, target: NodeBox, pools: Seq[ArbPoolEntry], minGain: Long = MinBox): Option[ZcArbPlan] =
    ZcDirectSale.best(bookOf(h - 1, target), Seq.empty, pools.map(p => p.nft -> p.pool).toMap, _ => Some(owed), h, minGain, 100000L, Set.empty).map(_._1)

  /** `target`'s purchase through `pools`, signed as a broadcast, with what every one of them has to show. */
  private def buy(ctx: BlockchainContext, h: Int, target: NodeBox, pools: Seq[ArbPoolEntry], fee: Long = Fee,
                  resell: Set[String] = Set.empty): (ZcArbPlan, ZcDirectSale.Bought) = {
    val plan = best(h, target, pools, MinBox + fee).getOrElse(fail("nothing to buy"))
    val bought = ZcDirectSale.sign(ctx, wallet, plan, nft => input(ctx, pools.find(_.nft == nft).get.box), input(ctx, target), wallet.contract,
      fee, h, MinBox, resell)
    val swaps = ZcDirectSale.swapsOf(plan).get
    // The venues and the collateral, and no box of anyone else's
    spentBy(bought.tx) shouldBe swaps.map(w => pools.find(_.nft == w.pool.nft).get.box.boxId) :+ target.boxId
    val gain = out(bought.tx, 1)
    (gain.ergoTree, gain.assets, gain.value) shouldBe ((wallet.contract.ergoTreeHex, Seq.empty, bought.tx.fees - fee))
    swaps.zipWithIndex.foreach { case (w, i) =>
      val pool = pools.find(_.nft == w.pool.nft).get
      pool.read(ctx, out(bought.tx, ZcDirectSale.successorAt(i))) shouldBe defined
    }
    val known = (target +: pools.map(_.box)).map(b => b.boxId -> b).toMap
    // Only mainnet's V2 deployment is counted, which these pools are not of
    if (!swaps.exists(_.pool.kind == ArbPoolKind.LithosDexV2)) counted(bought.tx, known) shouldBe Vector((target.boxId, bought.tx.fees, fee, true))
    plan -> bought
  }
  private def counted(tx: ZcBatchTx, spent: Map[String, NodeBox]): Vector[(String, Long, Long, Boolean)] =
    _root_.stats.ZcCounted.arbs(tx, spent.get, wallet.contract.ergoTreeHex)

  private def loan(tx: ZcBatchTx, at: Int): ZcSettlement = ZcBoxes.read(out(tx, at)).get.asInstanceOf[ZcSettlement]
  private def slot(tx: ZcBatchTx, at: Int): ZcSeriesSlot = ZcBoxes.read(out(tx, at)).get.asInstanceOf[ZcSeriesSlot]

  "A defaulted loan of 500 ERG" should "be bought for the ERG its token sells for, with no box of this wallet's" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.Erg, 500 * Erg, Erg, tok(TokenA, 900000L), tok(Unpriced, 1L))
    val (plan, bought) = buy(ctx, h, target, Seq(poolA(ctx), poolUsd(ctx)))
    // What ends the sale and no more, though all of the lot would pay
    plan.ergCost shouldBe 549 * Erg + MinBox
    loan(bought.tx, 2).box.value shouldBe 550 * Erg
    loan(bought.tx, 2).sale shouldBe None
    val taken = plan.part.get.takes.loneElement.amount
    taken shouldBe (900000L * 549 / 749) +- 1L
    (out(bought.tx, 3).ergoTree, out(bought.tx, 3).assets) shouldBe ((owed.ergoTreeHex, Seq(NodeAsset(TokenA, 900000L - taken), NodeAsset(Unpriced, 1L))))
    outs(bought.tx).last.ergoTree shouldBe Contract.FEE.ergoTreeHex
    (bought.spare, bought.left) shouldBe ((None, None))
  }

  "A defaulted loan in SigUSD or LIT" should "be bought with the ERG it holds" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val lit = ZcMarket.Lit.tokenId.get
    Seq(ZcMarket.SigUsd -> poolUsd(ctx), ZcMarket.Lit -> dex(ctx, 3, lit, 100000 * Erg, 20000000L)).foreach { case (m, pool) => withClue(s"$m: ") {
      // Repays 100,000 units, 500 ERG, and sells for 150,000 of them
      val target = defaulted(ctx, h, m, 100000L, 900 * Erg)
      val (plan, bought) = buy(ctx, h, target, Seq(pool))
      plan.acquireSwaps.head.amountIn should be > 550 * Erg
      loan(bought.tx, 2).proceeds shouldBe Seq(NodeAsset(m.tokenId.get, 110000L))
      (out(bought.tx, 3).ergoTree, out(bought.tx, 3).assets) shouldBe ((owed.ergoTreeHex, Seq.empty))
      out(bought.tx, 3).value shouldBe (900 * Erg * 40 / 150) +- 2 * MinBox
    }}
  }

  "A pool's lot" should "be bought the same way in both markets, all of it, and nothing go to the borrower" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    Seq((ZcMarket.Erg, 500 * Erg, 0L, Seq(tok(TokenA, 900000L)), poolA(ctx)), (ZcMarket.SigUsd, 100000L, 900 * Erg, Seq.empty, poolUsd(ctx)))
      .foreach { case (m, face, erg, tokens, pool) => withClue(s"$m: ") {
        val target = auctioned(ctx, h, m, face, erg, tokens: _*)
        val (_, bought) = buy(ctx, h, target, Seq(pool))
        val next = slot(bought.tx, 2)
        (next.ready, ZcSeriesMath.held(next)) shouldBe ((true, BigInt(face * 8 / 10)))
        outs(bought.tx).map(_.ergoTree) should not contain owed.ergoTreeHex
      }}
  }

  "Direct lending's auctions" should "be bought the same way: share vaults and lots, in ERG and SigUSD" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = Seq(tok(TokenA, 900000L))
    def state(b: NodeBox) = ZcBoxes.read(b).get.asInstanceOf[ZcShareVault]
    val inErg = buy(ctx, h, vault(ctx, h, "", 600 * Erg, 3000000L, a: _*), Seq(poolA(ctx)))._2
    state(out(inErg.tx, 2)).state shouldBe Some(2.toByte)
    // What it held in ERG already comes off what is asked for the rest, at every price alike
    out(inErg.tx, 2).value shouldBe 3000000L + ZcPricing.ceilDiv((BigInt(660 * Erg) - 3000000L) * 8, 11).toLong
    val inUsd = buy(ctx, h, vault(ctx, h, SigUsd, 100000L, 900 * Erg), Seq(poolUsd(ctx)))._2
    state(out(inUsd.tx, 2)).box.assets.last shouldBe NodeAsset(SigUsd, 80000L)

    val lotErg = buy(ctx, h, lot(ctx, h, ZcMarket.Erg, 500 * Erg, 3000000L, a: _*), Seq(poolA(ctx)))._2
    (out(lotErg.tx, 2).ergoTree, out(lotErg.tx, 2).value) shouldBe ((owed.ergoTreeHex, 500 * Erg + 3000000L))
    val lotUsd = buy(ctx, h, lot(ctx, h, ZcMarket.SigUsd, 100000L, 900 * Erg, tok(Unpriced, 1L)), Seq(poolUsd(ctx)))._2
    out(lotUsd.tx, 2).assets shouldBe Seq(NodeAsset(SigUsd, 100000L))
    // What nobody prices comes to the wallet in a box of its own
    val kept = out(lotUsd.tx, 3)
    (kept.ergoTree, kept.assets) shouldBe ((wallet.contract.ergoTreeHex, Seq(NodeAsset(Unpriced, 1L))))
  }

  "A sale order" should "be bought in part, past any stake, its continuation after its payout" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // Half of what a pool pays at first, for more than it can take at that price
    val ask = boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract, 3000000L, Seq(tok(TokenA, 200000000L)),
      Seq(bytes(owedHash), longs(500000L, 1L, 1000L, h + 500L)), Some(h - 5)))
    val (plan, bought) = buy(ctx, h, ask, Seq(poolA(ctx)))
    plan.target.asInstanceOf[ZcSaleOrderTarget].full shouldBe false
    plan.ergCost should be > 1000 * Erg
    ZcBoxes.read(out(bought.tx, 3)).get.asInstanceOf[ZcAsk].predecessor shouldBe Some(ask.boxId)
  }

  // ─── the bank ────────────────────────────────────────────────────────────

  "The SigmaUSD bank" should "pay for an ERG loan's SigUSD where it pays more than a pool, reading its receipt off the gain" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val rate = bank.head.pool.asInstanceOf[SigmaUsdArbPool].bank.scPrice
    val cheap = dex(ctx, 4, SigUsd, rate * 10000000L * 9 / 10, 10000000L)
    val target = defaulted(ctx, h, ZcMarket.Erg, rate * 100000L * 5 / 10, MinBox, tok(SigUsd, 100000L))
    val (plan, bought) = buy(ctx, h, target, bank :+ cheap)
    ZcDirectSale.swapsOf(plan).get.loneElement.pool.kind shouldBe ArbPoolKind.SigmaUsdBank
    plan.allSwaps.head.amountIn shouldBe 73334L +- 1L
    out(bought.tx, 1).registerValues.map(_.getValue) shouldBe Seq(-plan.allSwaps.head.amountIn, -plan.allSwaps.head.amountOut)
    // A pool that pays more is taken instead
    val dear = dex(ctx, 5, SigUsd, rate * 10000000L * 11 / 10, 10000000L)
    ZcDirectSale.swapsOf(buy(ctx, h, target, bank :+ dear)._1).get.loneElement.pool.nft shouldBe dear.nft
    // Its oracle about to move, or itself being spent by two at once, it is left out
    def tips(spent: MempoolTx*) = ZcDirectSale.tips(ctx, bank.map(e => e.nft -> e).toMap, snapshotOf(spent: _*), Set.empty, bankBox.creationHeight).size
    tips() shouldBe 2
    tips(mempoolTx(1, Seq(bankOracle.boxId))) shouldBe 0
    tips(mempoolTx(1, Seq(bankBox.boxId)), mempoolTx(2, Seq(bankBox.boxId))) shouldBe 0
  }

  // ─── what else the collateral held ─────────────────────────────────────────

  "Collateral of several tokens" should "be paid for by one of them, the rest sold by transactions on top" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (a, b) = (poolA(ctx), dex(ctx, 6, TokenB, 100000 * Erg, 100000000L))
    val target = defaulted(ctx, h, ZcMarket.Erg, 300 * Erg, MinBox, tok(TokenA, 600000L), tok(TokenB, 50000L), tok(Unpriced, 7L))
    val pools = Seq(a, b)
    val plan = best(h, target, pools, MinBox + Fee).get
    ZcDirectSale.swapsOf(plan).get.loneElement.pool.nft shouldBe a.nft
    val moved = ArbPool.moved(pools.map(p => p.nft -> p.pool).toMap, plan.allSwaps.head.after)
    val sales = ZcDirectSale.resale(plan.valuation.unpriced, moved, 6, 3 * Fee)
    sales.tokens shouldBe Set(TokenB)
    val (_, bought) = buy(ctx, h, target, pools, resell = sales.tokens)
    val spare = bought.spare.get
    spare.tokens.map(t => t.id.toString -> t.amount) shouldBe plan.part.get.takes.filter(_.tokenId == TokenB).map(t => t.tokenId -> t.amount)
    // What nobody buys is not taken, and goes back to the borrower
    plan.part.get.takes.map(_.tokenId) shouldBe Seq(TokenA, TokenB)
    out(bought.tx, 3).assets.last shouldBe NodeAsset(Unpriced, 7L)
    val later = ZcDirectSale.signResale(ctx, wallet, spare, sales.swaps, nft => input(ctx, pools.find(_.nft == nft).get.box), wallet.contract, Fee, h).loneElement
    spentBy(later) shouldBe Vector(b.box.boxId, spare.id.toString)
    later.feeBox.get.value shouldBe spare.value + sales.swaps.head.amountOut - Fee
    // Not worth its fees, nothing is sold; and with no room for a box of its own it stays with the rest
    ZcDirectSale.resale(Seq(NodeAsset(TokenB, 1L)), moved, 6, 3 * Fee).swaps shouldBe empty
    ZcDirectSale.resale(plan.valuation.unpriced, moved, 0, 3 * Fee).swaps shouldBe empty
  }

  it should "be sold through two pools only when that pays for two transactions" in client.execute { ctx =>
    // TokenB reaches ERG through TokenA alone, at 1,000 a ERG
    val pools = Seq(poolA(ctx), entry(ctx, tokenPool(ctx, arbId(8), TokenB, TokenA, 100000000L, 100000000L))).map(p => p.nft -> p.pool).toMap
    def sale(amount: Long) = ZcDirectSale.resale(Seq(NodeAsset(TokenB, amount)), pools, 6, 100000000L)
    sale(250L).swaps should have size 2
    sale(150L).swaps shouldBe empty
  }

  it should "be sold through two pools by broadcasts, each of which pays its own miner fee" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // TokenA pays for the purchase, and TokenB reaches ERG through TokenC alone
    val TokenC = "dd" * 32
    val pools = Seq(poolA(ctx), dex(ctx, 6, TokenC, 100000 * Erg, 100000000L), entry(ctx, tokenPool(ctx, arbId(8), TokenB, TokenC, 100000000L, 100000000L)))
    val target = defaulted(ctx, h, ZcMarket.Erg, 300 * Erg, MinBox, tok(TokenA, 600000L), tok(TokenB, 50000L))
    val plan = best(h, target, pools.take(1) ++ pools.drop(1), MinBox + Fee).get
    val moved = plan.allSwaps.foldLeft(pools.map(p => p.nft -> p.pool).toMap)((s, w) => ArbPool.moved(s, w.after))
    val sales = ZcDirectSale.resale(plan.valuation.unpriced, moved, 6, 3 * Fee)
    (sales.tokens, sales.swaps.size, sales.upfront(Fee), sales.upfront(0L)) shouldBe ((Set(TokenB), 2, Fee, 0L))
    val bought = ZcDirectSale.sign(ctx, wallet, plan, nft => input(ctx, pools.find(_.nft == nft).get.box), input(ctx, target), wallet.contract, Fee, h, MinBox,
      sales.tokens, sales.upfront(Fee))
    val spare = bought.spare.get
    spare.value shouldBe MinBox + Fee
    val later = ZcDirectSale.signResale(ctx, wallet, spare, sales.swaps, nft => input(ctx, pools.find(_.nft == nft).get.box), wallet.contract, Fee, h)
    // All of it comes to the wallet as ERG, what the first sale was given for its fee included
    later should have size 2
    (later.last.feeBox.get.value, later.last.feeBox.get.tokens) shouldBe ((spare.value + sales.swaps.last.amountOut - 2 * Fee, Seq.empty))
  }


  it should "be swapped straight for the token owed where a pool trades the two, and what is left sold after" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val direct = entry(ctx, tokenPool(ctx, arbId(7), TokenA, SigUsd, 100000000L, 20000000L))
    val a = poolA(ctx)
    val target = defaulted(ctx, h, ZcMarket.SigUsd, 100000L, Erg, tok(TokenA, 900000L))
    val (plan, bought) = buy(ctx, h, target, Seq(direct, a), resell = Set(TokenA))
    val swap = ZcDirectSale.swapsOf(plan).get.loneElement
    (swap.pool.nft, swap.assetIn.tokenId) shouldBe ((direct.nft, Some(TokenA)))
    loan(bought.tx, 2).proceeds shouldBe Seq(NodeAsset(SigUsd, 110000L))
    bought.spare.get.tokens.map(_.amount) shouldBe Seq(plan.part.get.takes.loneElement.amount - swap.amountIn)
    // The stake path cannot do this, and is never handed it
    ZcCollateralArb.bestPlan(bookOf(h - 1, target), Seq.empty, Map(direct.nft -> direct.pool), _ => Some(owed), h, 15 * Erg, MinBox, 6, 100000L,
      Set.empty) shouldBe None
  }

  // ─── LithosDex V2 ──────────────────────────────────────────────────────────

  "A LithosDex V2 pool" should "pay for a purchase alone" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = v2(ctx, 1, "", 10000 * Erg, TokenA, 10000000L, h)
    buy(ctx, h, defaulted(ctx, h, ZcMarket.Erg, 50 * Erg, MinBox, tok(TokenA, 100000L)), Seq(a))
    val usd = v2(ctx, 2, "", 10000 * Erg, SigUsd, 2000000L, h)
    val (plan, bought) = buy(ctx, h, defaulted(ctx, h, ZcMarket.SigUsd, 10000L, 100 * Erg), Seq(usd))
    plan.acquireSwaps.last.amountOut should be >= plan.target.priceInMarket
    loan(bought.tx, 2).proceeds shouldBe Seq(NodeAsset(SigUsd, 11000L))
  }

  it should "stand beside another pool, so a token pays a SigUSD loan in one transaction" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.SigUsd, 10000L, MinBox * 2, tok(TokenA, 120000L))
    val (a, usd) = (v2(ctx, 1, "", 10000 * Erg, TokenA, 10000000L, h), v2(ctx, 2, "", 10000 * Erg, SigUsd, 2000000L, h))
    // Two pools that both need the first place cannot
    best(h, target, Seq(poolA(ctx), poolUsd(ctx))) shouldBe None
    Seq(Seq(a, poolUsd(ctx)), Seq(poolA(ctx), usd), Seq(a, usd)).foreach { pools =>
      val (plan, bought) = buy(ctx, h, target, pools)
      ZcDirectSale.swapsOf(plan).get should have size 2
      loan(bought.tx, 3).proceeds shouldBe Seq(NodeAsset(SigUsd, 11000L))
      out(bought.tx, 4).ergoTree shouldBe owed.ergoTreeHex
    }
    // Nor does it matter that a dearer V2 pool has to stand in for the cheaper of the two
    Seq(a, usd).foreach(p => ZcDirectSale.swapsOf(buy(ctx, h, target, Seq(poolA(ctx), poolUsd(ctx), p))._1).get.map(_.pool.nft) should contain(p.nft))
    // Nor does a V2 pool of no use here let them
    best(h, target, Seq(poolA(ctx), poolUsd(ctx), v2(ctx, 3, "", 10000 * Erg, TokenB, 10000000L, h))) shouldBe None
    // The bank reads data input 0, which is where V2 pools read theirs
    val plan = buy(ctx, h, target, Seq(a, usd))._1
    val redeem = bank.find(_.nft.endsWith("sigusd")).get.pool.swap(100L, xIn = false).get
    ZcDirectSale.swapsOf(plan.copy(acquireSwaps = Vector(redeem))) shouldBe None
  }

  // ─── MewFinance ────────────────────────────────────────────────────────────

  private val Meow = ZcMarket.Meow.tokenId.get
  private val Hns = ZcMarket.Hns.tokenId.get
  /** 100 of MEOW's units an ERG, and two of HNS's to one of them. */
  private def meow(ctx: BlockchainContext): ArbPoolEntry = entry(ctx, mewPool(ctx, arbId(31), Meow, 100000 * Erg, 10000000L))
  private def hns(ctx: BlockchainContext): ArbPoolEntry = entry(ctx, mewTokenPool(ctx, arbId(32), Meow, Hns, 10000000L, 20000000L))

  "MewFinance pools" should "pay for MEOW and HNS collateral and loans in one transaction, with any one pool that must stand first" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (m, n, a, usd) = (meow(ctx), hns(ctx), poolA(ctx), poolUsd(ctx))
    // Each about 10 ERG owed against 17 held, and the pools its purchase takes, whichever must stand first ahead
    Seq[(String, NodeBox, Seq[ArbPoolEntry])](
      ("ERG against MEOW", defaulted(ctx, h, ZcMarket.Erg, 10 * Erg, MinBox, tok(Meow, 1700L)), Seq(m)),
      ("ERG against HNS", defaulted(ctx, h, ZcMarket.Erg, 10 * Erg, MinBox, tok(Hns, 3400L)), Seq(n, m)),
      ("MEOW against ERG", defaulted(ctx, h, ZcMarket.Meow, 1000L, 17 * Erg), Seq(m)),
      ("MEOW against a token", defaulted(ctx, h, ZcMarket.Meow, 1000L, 2 * MinBox, tok(TokenA, 17000L)), Seq(a, m)),
      ("a token's loan against MEOW", defaulted(ctx, h, ZcMarket.SigUsd, 2000L, 2 * MinBox, tok(Meow, 1700L)), Seq(usd, m)),
      ("HNS against ERG", defaulted(ctx, h, ZcMarket.Hns, 2000L, 17 * Erg), Seq(m, n)),
      ("HNS against a token", defaulted(ctx, h, ZcMarket.Hns, 2000L, 2 * MinBox, tok(TokenA, 17000L)), Seq(a, m, n)),
      ("a token's loan against HNS", defaulted(ctx, h, ZcMarket.SigUsd, 2000L, 2 * MinBox, tok(Hns, 3400L)), Seq(usd, n, m))
    ).foreach { case (what, target, through) => withClue(s"$what: ") {
      val (plan, bought) = buy(ctx, h, target, Seq(m, n, a, usd))
      ZcDirectSale.swapsOf(plan).get.map(_.pool.nft) shouldBe through.map(_.nft)
      val market = ZcBoxes.read(target).get.asInstanceOf[ZcSettlement].sale.get.market
      val paid = loan(bought.tx, 1 + through.size)
      market.tokenId.fold(paid.box.value shouldBe 11 * Erg)(id =>
        paid.proceeds shouldBe Seq(NodeAsset(id, if (market == ZcMarket.Meow) 1100L else 2200L)))
      bought.spare shouldBe None
      // So the wallet never has to pay for one
      funded(h, target, Seq(m, n, a, usd)) shouldBe None
    }}
  }

  it should "swap one straight for the other, where going through ERG would take the same pool twice" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.Hns, 2000L, 5 * MinBox, tok(Meow, 1700L))
    val swaps = ZcDirectSale.swapsOf(buy(ctx, h, target, Seq(meow(ctx), hns(ctx)), resell = Set(Meow))._1).get
    // What the swap leaves of MEOW goes for ERG beside it
    swaps.map(s => (s.pool.nft, s.assetIn.tokenId, s.assetOut.tokenId)) shouldBe
      Vector((arbId(32), Some(Meow), Some(Hns)), (arbId(31), Some(Meow), None))
  }

  it should "stand beside the bank, which reads its oracle first" in client.execute { ctx =>
    val h = bankBox.creationHeight + 1
    val rate = bank.head.pool.asInstanceOf[SigmaUsdArbPool].bank.scPrice
    // 100 SigUSD of collateral for a MEOW loan of half that
    val target = defaulted(ctx, h, ZcMarket.Meow, rate * 10000L / 2 / 10000000L, 2 * MinBox, tok(SigUsd, 10000L))
    val (plan, _) = buy(ctx, h, target, bank :+ meow(ctx))
    ZcDirectSale.swapsOf(plan).get.map(_.pool.kind) shouldBe Vector(ArbPoolKind.SigmaUsdBank, ArbPoolKind.MewNative)
  }

  it should "trade in this miner's own blocks, which V2 pools do not" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.Meow, 1000L, 2 * MinBox, tok(TokenA, 17000L))
    val bundle = cycles(ctx, h, Seq(target), Seq(meow(ctx), poolA(ctx))).loneElement
    bundle.members.loneElement.inputIds.toSet shouldBe Set(meow(ctx).box.boxId, poolA(ctx).box.boxId, target.boxId)
  }

  it should "leave the stake a purchase of three pools that must each stand first" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // HNS is sold only for TokenB here, and both of their pools and TokenA's are ErgoDEX's
    val pools = Seq(poolA(ctx), dex(ctx, 6, TokenB, 100000 * Erg, 10000000L), entry(ctx, tokenPool(ctx, arbId(35), TokenB, Hns, 10000000L, 20000000L)))
    val target = defaulted(ctx, h, ZcMarket.Hns, 1000L, 2 * MinBox, tok(TokenA, 9000L))
    best(h, target, pools) shouldBe None
    val bundle = cycles(ctx, h, Seq(target), pools, stake = Some(arbStakeBox(ctx, wallet, 12 * Erg))).loneElement
    bundle.members should have size 4
    bundle.members.foreach(_.kind shouldBe ArbKind.ZcArb)
  }

  it should "still be used when the collateral would sell for a little more through two pools that cannot stand together" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.Meow, 1000L, 2 * MinBox, tok(TokenA, 17000L))
    // TokenA to TokenB to ERG pays 5% over TokenA to ERG
    val better = Seq(dex(ctx, 6, TokenB, 100000 * Erg, 100000000L), entry(ctx, tokenPool(ctx, arbId(36), TokenA, TokenB, 100000000L, 105000000L)))
    ZcDirectSale.swapsOf(best(h, target, Seq(meow(ctx), poolA(ctx)) ++ better).get).get.map(_.pool.nft) shouldBe Vector(arbId(1), arbId(31))
  }

  it should "be found behind any number of emptier ones" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val target = defaulted(ctx, h, ZcMarket.Erg, 10 * Erg, MinBox, tok(Hns, 3400L))
    val dust = (1 to 60).map(i => entry(ctx, mewTokenPool(ctx, arbId(100 + i), Hns, f"d$i%063x", 5L, 5L)))
    ZcDirectSale.swapsOf(best(h, target, dust ++ Seq(hns(ctx), meow(ctx))).get).get should have size 2
  }

  "A token bought through another" should "cost less than the dearer single swap, and never go through the ERG pool of its own pair twice" in client.execute { ctx =>
    val (m, n, own) = (meow(ctx), hns(ctx), dex(ctx, 33, Hns, 190 * Erg, 38000L))
    val idx = ZcPoolIndex.of(Seq(m, n, own).map(p => p.nft -> p.pool).toMap)
    val Vector((one, _), (two, left)) = idx.acquisitions(Hns, 5000L, 2)
    // One that stands beside another pool is never one to spend the wallet's ERG on
    Seq(m, n, own).map(p => ZcFundedPurchase.isVenue(p.pool)) shouldBe Seq(false, false, true)
    (one.swaps.map(_.pool.nft), two.swaps.map(_.pool.nft)) shouldBe ((Vector(own.nft), Vector(m.nft, n.nft)))
    two.amountIn should be < one.amountIn
    two.swaps.head.amountOut shouldBe two.swaps.last.amountIn
    two.swaps.last.amountOut shouldBe 5000L
    left.pools(n.nft) shouldBe two.swaps.last.after
    idx.acquisitions(Hns, 5000L, 1).map(_._1) shouldBe Vector(one)
    // For a little of it the single swap is as good, and only it is worth trying
    val near = dex(ctx, 34, Hns, 100000 * Erg, 20000000L)
    ZcPoolIndex.of(Seq(m, n, near).map(p => p.nft -> p.pool).toMap).acquisitions(Hns, 100L, 2) should have size 1
  }

  // ─── one bad box ───────────────────────────────────────────────────────────

  "A box whose pricing throws" should "cost only itself, and only auctions a series could have are read" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (a, bad, good) = (poolA(ctx), defaulted(ctx, h, ZcMarket.Erg, 500 * Erg, Erg, tok(TokenA, 900000L)), defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L)))
    def script(r: ZcRecord): Option[Contract] = if (r.boxId == bad.boxId) throw new ArithmeticException("BigInteger divide by zero") else Some(owed)
    val states = Map(a.nft -> a.pool)
    ZcDirectSale.best(bookOf(h - 1, bad, good), Seq.empty, states, script, h, MinBox, 100000L, Set.empty).get._1.target.boxId shouldBe good.boxId
    // While its price is estimated too, before anything of it is evaluated
    val slot = ZcBoxes.read(auctioned(ctx, h, ZcMarket.Erg, 5 * Erg, 0L, tok(TokenA, 9000L))).get.asInstanceOf[ZcSeriesSlot]
    val impossible = slot.copy(terms = slot.terms.updated(6, 0L))
    val book = ZcBook.seeded(h - 1, "00" * 32, Seq(ZcEntry(impossible, h - 5), ZcEntry(ZcBoxes.read(good).get, h - 5)), Seq.empty, cut = false)
    ZcDirectSale.best(book, Seq.empty, states, _ => Some(owed), h, MinBox, 100000L, Set.empty).get._1.target.boxId shouldBe good.boxId
    // Opening, floor, halving, expiry and fallback, at the edges the mint takes and one past each
    def possible(t: Long*) = ZcSeriesMath.auctionPossible(t(0), t(1), t(2), t(3), t(4))
    Seq(Seq(1000000L, 1000000L, 1L, 1L, 1L), Seq(0L, 0L, 1L, 179L, 1L), Seq(11000L, 8000L, 60L, 90L, 90L)).foreach(possible(_: _*) shouldBe true)
    Seq(Seq(1000001L, 0L, 1L, 1L, 1L), Seq(5L, 6L, 1L, 1L, 1L), Seq(5L, -1L, 1L, 1L, 1L), Seq(5L, 1L, 0L, 1L, 1L), Seq(5L, 1L, 2L, 1L, 1L),
      Seq(5L, 1L, 1L, 1L, 0L), Seq(5L, 1L, 1L, 180L, 1L), Seq(5L, 1L, 1L, Long.MaxValue, 1L)).foreach(possible(_: _*) shouldBe false)
  }

  // ─── what the mempool leaves ─────────────────────────────────────────────

  private def mempoolTx(n: Int, in: Seq[String], made: NodeBox*): MempoolTx =
    MempoolTx(f"e$n%063x", NodeTransaction(f"e$n%063x", in.map(NodeInput(_, NodeSpendingProof.empty)), Seq.empty, made), 100)
  private def snapshotOf(txs: MempoolTx*): CompleteMempool.Snapshot = CompleteMempool.Snapshot("00" * 32, txs.map(_.id).toSet,
    txs.flatMap(_.body.inputs.map(_.boxId)).toSet, 0L, transactions = txs.toVector)

  "Venues" should "stand at the newest box an uncontested chain leaves them" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = poolA(ctx)
    val chain = (1 to 9).map(i => nativePool(ctx, arbId(1), TokenA, (100000 + i) * Erg, 100000000L))
    def linked(n: Int) = (a.box +: chain).sliding(2).take(n).zipWithIndex.map { case (Seq(from, to), i) =>
      mempoolTx(i + 1, Seq(from.boxId, f"f$i%063x"), to) }.toSeq
    def at(txs: Seq[MempoolTx], excluded: Set[String] = Set.empty, depth: Int = ZcDirectSale.MaxTipDepth) =
      ZcDirectSale.tips(ctx, Map(a.nft -> a), snapshotOf(txs: _*), excluded, h, depth).values.map(_.box.boxId).toSeq
    at(Nil) shouldBe Seq(a.box.boxId)
    at(linked(2)) shouldBe Seq(chain(1).boxId)
    at(linked(8)) shouldBe Seq(chain(7).boxId)
    at(linked(9)) shouldBe empty
    at(linked(1), depth = 0) shouldBe empty
    at(linked(2), excluded = Set(chain(1).boxId)) shouldBe empty
    at(linked(2), excluded = Set(a.box.boxId)) shouldBe Seq(chain(1).boxId)
    // Someone else spends the pool's box too, or a box its spender needs
    at(linked(1) :+ mempoolTx(7, Seq(a.box.boxId), chain(3))) shouldBe empty
    at(linked(1) :+ mempoolTx(7, Seq(f"f${0}%063x"))) shouldBe empty
    // A box the next block could not spend yet
    at(Seq(mempoolTx(1, Seq(a.box.boxId), chain.head.copy(creationHeight = h + 1)))) shouldBe empty
    // A purchase builds on it, and the next on what that leaves
    val tip = ZcDirectSale.tips(ctx, Map(a.nft -> a), snapshotOf(linked(2): _*), Set.empty, h)
    val (plan, bought) = buy(ctx, h, defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L)), tip.values.toSeq)
    val next = ZcDirectSale.moved(ctx, tip, plan.allSwaps.head, bought.tx, 0)
    next(a.nft).box.boxId shouldBe out(bought.tx, 0).boxId
    buy(ctx, h, defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L)), next.values.toSeq)
  }

  "Collateral someone is buying from a wallet" should "be left to them, and what only batchers move should not" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (a, target) = (poolA(ctx), defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L)))
    val book = bookOf(h - 1, target)
    def taken(txs: MempoolTx*) = ZcDirectSale.taken(book, snapshotOf(txs: _*), Set(a.box.boxId))
    taken() shouldBe empty
    taken(mempoolTx(1, Seq(target.boxId, "ab" * 32))) shouldBe Set(target.boxId)
    taken(mempoolTx(1, Seq(a.box.boxId, target.boxId))) shouldBe empty
    taken(mempoolTx(1, Seq(a.box.boxId, target.boxId)), mempoolTx(2, Seq(target.boxId, "ab" * 32))) shouldBe Set(target.boxId)
    taken(mempoolTx(1, Seq(a.box.boxId, "ab" * 32))) shouldBe empty
    // Through a box the mempool made at a pool's script, or a V2 pool's that no tracker follows
    val next = nativePool(ctx, arbId(1), TokenA, 100001 * Erg, 100000000L)
    val v = v2(ctx, 1, "", 10000 * Erg, TokenA, 10000000L, h).box
    var asked = Seq.empty[String]
    def told(txs: MempoolTx*) = ZcDirectSale.taken(book, snapshotOf(txs: _*), Set(a.box.boxId), Set(a.box.ergoTree, v.ergoTree),
      ids => { asked = ids; Seq(v, arbStakeBox(ctx, wallet, Erg)).map(b => b.boxId -> b).toMap })
    val swap = mempoolTx(1, Seq(a.box.boxId, "ab" * 32), next)
    told(swap, mempoolTx(2, Seq(next.boxId, target.boxId))) shouldBe empty
    asked shouldBe empty
    told(mempoolTx(1, Seq(v.boxId, target.boxId))) shouldBe empty
    asked shouldBe Seq(v.boxId)
    // A wallet's box beside them, read or not, still makes it a wallet's
    told(mempoolTx(1, Seq(v.boxId, target.boxId, arbStakeBox(ctx, wallet, Erg).boxId))) shouldBe Set(target.boxId)
    told(swap, mempoolTx(2, Seq(next.boxId, target.boxId, "cd" * 32))) shouldBe Set(target.boxId)
  }

  "V2 pools" should "be read only while something could be bought" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    def due(b: NodeBox*) = ZcDirectSale.forSale(bookOf(h - 1, b: _*), Iterator(poolA(ctx).pool), h.toLong)
    due() shouldBe false
    due(defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))) shouldBe true
    due(defaulted(ctx, h + 61, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))) shouldBe false
    due(auctioned(ctx, h, ZcMarket.Erg, 5 * Erg, 0L, tok(TokenA, 9000L))) shouldBe true
    due(vault(ctx, h, "", 5 * Erg, 3000000L, tok(TokenA, 9000L))) shouldBe true
    due(lot(ctx, h, ZcMarket.Erg, 5 * Erg, 3000000L, tok(TokenA, 9000L))) shouldBe true
    def ask(token: String) = saleOrder("ab" * 32, token, 500L)
    due(ask(TokenA)) shouldBe true
    due(ask(Unpriced)) shouldBe false
  }

  // ─── this miner's blocks ───────────────────────────────────────────────────

  private def cycles(ctx: BlockchainContext, h: Int, targets: Seq[NodeBox], pools: Seq[ArbPoolEntry], basis: ArbBasis = ArbBasis.Empty,
                     stake: Option[NodeBox] = None, pending: ArbPending = ArbPending.Empty, slots: Int = 20, left: Set[String] = Set.empty,
                     refused: String => Unit = _ => ()): Vector[CandidateBundle] = {
    val chain = new ScriptedChain
    // Whoever is owed, disclosed by the transaction that made each box
    org.mockito.Mockito.when(chain.api.indexedTransactionById(org.mockito.ArgumentMatchers.anyString())).thenAnswer(
      (call: org.mockito.invocation.InvocationOnMock) => {
        val id = call.getArgument[String](0)
        Success(Some(node.model.IndexedTransaction(id, Seq.empty, Seq.empty, targets.filter(_.transactionId == id).map(b =>
          node.model.IndexedBox(b.copy(ergoTree = owed.ergoTreeHex), "", h - 10, 1L)), h - 10, 1, "", 0L, 0, 0L, 100)))
      })
    val tracker = new ZcTracker(() => chain.api, scala.concurrent.ExecutionContext.global, configs.ZcConfig.Default)
    val zc = ArbCycles.ZcArbContext(bookOf(h - 1, targets: _*), new ZcResolver(() => chain.api, tracker), maxTxs = 60, maxCost = 10 * Erg,
      minProfit = MinBox, minLegProceeds = 100000L, refused = left, onRefuse = refused)
    ArbCycles.build(ctx, wallet, ArbDiscovery.index(h - 1, pools).copy(parsed = pools.map(p => p.nft -> p).toMap), basis, stake, Seq.empty, MinBox, h,
      slots, maxIn = 10 * Erg, minProfit = MinBox, profitTo = wallet.contract, selectUntil = Deadline.now + 30.seconds,
      buildUntil = Deadline.now + 30.seconds, reserve = _ => true, zc = Some(zc), pending = pending)
  }

  "A block" should "buy collateral with no stake, each purchase and later sale on the pools the ones before it left" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (a, b) = (poolA(ctx), dex(ctx, 6, TokenB, 100000 * Erg, 100000000L))
    val both = defaulted(ctx, h, ZcMarket.Erg, 300 * Erg, MinBox, tok(TokenA, 600000L), tok(TokenB, 50000L))
    val other = auctioned(ctx, h, ZcMarket.Erg, 200 * Erg, 0L, tok(TokenA, 400000L))
    val bundles = cycles(ctx, h, Seq(both, other), Seq(a, b))
    bundles should have size 2
    bundles.flatMap(_.members).foreach(_.kind shouldBe ArbKind.ZcDirect)
    val sold = bundles.find(_.members.exists(_.inputIds.contains(both.boxId))).get
    sold.members should have size 2
    sold.capital should have size 2
    // TokenA's pool is moved by both purchases, one after the other
    val spends = bundles.flatMap(_.members).flatMap(_.inputIds)
    spends.distinct should have size spends.size.toLong
    bundles(1).packageParents should contain(bundles.head.members.head.id)
    // All that the collateral was worth reaches the rollup, in ERG alone
    sold.capital.foreach(_.tokens shouldBe empty)
    sold.capital.map(_.value).sum should be > 40 * Erg
  }

  it should "leave the stake to what needs it, and buy nothing twice" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = poolA(ctx)
    val target = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    val stake = arbStakeBox(ctx, wallet, 12 * Erg)
    val bundle = cycles(ctx, h, Seq(target), Seq(a), stake = Some(stake)).loneElement
    bundle.members.flatMap(_.inputIds) should not contain stake.boxId
    cycles(ctx, h, Seq(target), Seq(a), left = Set(target.boxId)) shouldBe empty
    cycles(ctx, h, Seq(target), Seq(a), slots = 0) shouldBe empty
  }

  it should "sell only what it has room for, and leave out collateral it cannot sign for" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (a, b) = (poolA(ctx), dex(ctx, 6, TokenB, 100000 * Erg, 100000000L))
    val both = defaulted(ctx, h, ZcMarket.Erg, 300 * Erg, MinBox, tok(TokenA, 600000L), tok(TokenB, 50000L))
    cycles(ctx, h, Seq(both), Seq(a, b), slots = 1).loneElement.members should have size 1
    var refused = Vector.empty[String]
    val broken = both.copy(boxId = "ee" * 32)
    cycles(ctx, h, Seq(broken), Seq(a, b), refused = refused :+= _) shouldBe empty
    refused shouldBe Vector(broken.boxId)
  }

  it should "go through a pool or the bank as a V2 settlement leaves it, and never through one it spent for good" in client.execute { ctx =>
    val h = bankBox.creationHeight + 1
    val rate = bank.head.pool.asInstanceOf[SigmaUsdArbPool].bank.scPrice
    val target = defaulted(ctx, h, ZcMarket.Erg, rate * 100000L * 5 / 10, MinBox, tok(SigUsd, 100000L))
    // A settlement redeemed 5,000 cents at the bank first
    val side = bank.find(_.nft.endsWith("sigusd")).get
    val redeemed = side.pool.swap(5000L, xIn = false).get
    val next = boxOf(ctx, side.pool.successor(input(ctx, bankBox), redeemed.after).setCreationHeight(h))
    val settled = ArbBasis(Set(bankBox.boxId), Vector(ArbBasis.Created("a1" * 32, next)), Set("a1" * 32))
    val bundle = cycles(ctx, h, Seq(target), bank, settled).loneElement
    bundle.members.loneElement.inputIds.toSet shouldBe Set(next.boxId, target.boxId)
    bundle.packageParents.toSet shouldBe Set("a1" * 32)
    cycles(ctx, h, Seq(target), bank, settled.copy(created = Vector.empty)) shouldBe empty
    // The same for a DEX pool
    val pool = dex(ctx, 4, SigUsd, rate * 10000000L, 10000000L)
    val moved = nativePool(ctx, arbId(4), SigUsd, rate * 10000000L + Erg, 10000000L)
    val after = ArbBasis(Set(pool.box.boxId), Vector(ArbBasis.Created("a2" * 32, moved)), Set("a2" * 32))
    cycles(ctx, h, Seq(target), Seq(pool), after).loneElement.members.head.inputIds should contain(moved.boxId)
    cycles(ctx, h, Seq(target), Seq(pool), after.copy(created = Vector.empty)) shouldBe empty
  }

  it should "displace another batcher's purchase of the same collateral" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = poolA(ctx)
    val target = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    val theirs = "e7" * 32
    cycles(ctx, h, Seq(target), Seq(a), pending = ArbPending.Empty.copy(spenders = Map(target.boxId -> Vector(theirs))))
      .loneElement.interactions should contain(Supersede(Set(theirs)))
    // Which the view of the mempool names for collateral as it does for pools
    ArbPending.of(snapshotOf(mempoolTx(1, Seq(target.boxId))), 1L, Map.empty, _ => Map.empty).competitors(Seq(target.boxId)) should have size 1
  }

  it should "use no V2 pool" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val v = v2(ctx, 1, "", 10000 * Erg, TokenA, 10000000L, h)
    cycles(ctx, h, Seq(defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))), Seq(v)) shouldBe empty
  }

  // ─── boxes made to be in the way ─────────────────────────────────────────

  private val Junk = "de" * 32
  private def junkPool(ctx: BlockchainContext, erg: Long): ArbPoolEntry = dex(ctx, 77, Junk, erg, 1000000L)
  private def states(pools: ArbPoolEntry*): Map[String, ArbPool] = pools.map(p => p.nft -> p.pool).toMap

  "Sale orders of a token whose pool their maker owns" should "hide no collateral, however many there are" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    // Each worth all of the pool at its first price, half of it when sold, and asked at 60%
    val asks = (1 to 300).map(_ => boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract, MinBox, Seq(tok(Junk, 1000000L)),
      Seq(bytes(owedHash), longs(60 * Erg, 1000000L, 1000000L, h + 500L)), Some(h - 5))))
    val pools = Seq(poolA(ctx), junkPool(ctx, 100 * Erg))
    ZcDirectSale.best(bookOf(h - 1, honest +: asks: _*), Seq.empty, states(pools: _*), _ => Some(owed), h, MinBox, 100000L, Set.empty).get._1.target.boxId shouldBe honest.boxId
    cycles(ctx, h, honest +: asks, pools).loneElement.members.loneElement.inputIds should contain(honest.boxId)
  }

  "Collateral that prices well and cannot be bought" should "go behind the rest at the next search" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    // Worth far more than the honest loan, to a seller nobody disclosed
    val lots = (1 to 450).map(_ => lot(ctx, h, ZcMarket.Erg, Erg, MinBox * 2, tok(Junk, 500000L)))
    val hidden = lots.map(_.boxId).toSet
    val tried = new ZcTried
    def next() = ZcDirectSale.best(bookOf(h - 1, honest +: lots: _*), Seq.empty, states(poolA(ctx), junkPool(ctx, 100 * Erg)),
      r => if (hidden(r.boxId)) None else Some(owed), h, MinBox, 100000L, Set.empty, tried = Some(tried)).map(_._1.target.boxId)
    Seq.fill(3)(next()) shouldBe Seq(None, None, Some(honest.boxId))
    // Known to be worth something, it keeps its place
    next() shouldBe Some(honest.boxId)
  }

  "Collateral listing a token twice" should "use up none of a block's failures, as nothing this client signs with takes it" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    val twice = (1 to ZcCollateralArb.MaxUnbuildablePerBuild).map { _ =>
      val b = defaulted(ctx, h, ZcMarket.Erg, Erg, MinBox, tok(Junk, 1000000L))
      b.copy(assets = b.assets.init ++ Seq.fill(2)(b.assets.last.copy(amount = 500000L)))
    }
    var refused = Vector.empty[String]
    cycles(ctx, h, honest +: twice, Seq(poolA(ctx), junkPool(ctx, 200 * Erg)), refused = refused :+= _).loneElement.members.loneElement
      .inputIds should contain(honest.boxId)
    refused shouldBe empty
  }

  "A slow set of pools" should "leave the others their share of a search's time" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // Bought only where a MewFinance pool stands beside an ErgoDEX one, which is not the first set tried
    val honest = defaulted(ctx, h, ZcMarket.Meow, 1000L, 2 * MinBox, tok(TokenA, 17000L))
    val lots = (1 to 150).map(_ => lot(ctx, h, ZcMarket.Erg, Erg / 100, MinBox * 2, tok(Junk, 20000L)))
    val slow = lots.map(_.boxId).toSet
    val found = ZcDirectSale.search(bookOf(h - 1, honest +: lots: _*), Seq.empty, states(poolA(ctx), meow(ctx), junkPool(ctx, 10 * Erg)),
      r => if (slow(r.boxId)) { Thread.sleep(40L); None } else Some(owed), h, MinBox, 100000L, Set.empty, deadline = Some(Deadline.now + 3.seconds))
    found.best.map(_._1.target.boxId) shouldBe Some(honest.boxId)
    found.cut shouldBe true
    // Pools that sell only what someone invented are no reason to search again
    ZcDirectSale.search(bookOf(h - 1, honest), Seq.empty, states(poolA(ctx), meow(ctx)), _ => Some(owed), h, MinBox, 100000L, Set.empty,
      deadline = Some(Deadline.now + 30.seconds)).cut shouldBe false
  }

  "Estimates" should "never be under what a sale pays or over what a purchase costs, and be close to both" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val r = new scala.util.Random(7)
    val pools = bank ++ Seq(poolA(ctx), dex(ctx, 41, SigUsd, 3000 * Erg, 600000L), meow(ctx), hns(ctx), v2(ctx, 1, "", 700 * Erg, TokenA, 700000L, h),
      entry(ctx, tokenPool(ctx, arbId(42), TokenB, TokenA, 90000L, 40000000L)))
    val idx = ZcPoolIndex.of(states(pools: _*))
    val e = new ZcEstimate(idx)
    var (sold, bought) = (0, 0)
    (1 to 1500).foreach { _ =>
      val id = Vector(TokenA, TokenB, SigUsd, Meow, Hns)(r.nextInt(5))
      // No more SigUSD than there is, which the bank would refuse to redeem
      val n = 200L + (r.nextLong() & Long.MaxValue) % (1L << (9 + r.nextInt(if (id == SigUsd) 7 else 18)))
      val two = r.nextBoolean()
      idx.priceDefault(id, n, if (two) 2 else 1, 1L).foreach { case (l, _) => sold += 1
        withClue(s"$n of $id for ${l.ergOut}: ") { e.sale(id, n, two) should (be >= l.ergOut.toDouble and be <= l.ergOut * 1.03 + 10000000.0) } }
      idx.acquireToken(id, n, 2).foreach { case (a, _) => bought += 1
        withClue(s"$n of $id costing ${a.amountIn}: ") { e.cost(id, n) should (be <= a.amountIn.toDouble and be >= a.amountIn * 0.97 - 10000000.0) } }
    }
    (sold, bought) should (be > ((900, 900)))
    // The best size at a fixed price each, against trying every one
    val (unit, most) = (500000.0, (1L to 60000L by 50L).map(n => idx.priceDefault(TokenA, n * 1000L, 1, 1L).fold(0L)(_._1.ergOut) - n * 1000L * 500000.0).max)
    e.gain(TokenA, unit, 1L, 60000000L, two = false) should (be >= most and be <= most * 1.05)
  }

  it should "leave out nothing that pricing the box itself would buy, in one transaction or on the stake" in client.execute { ctx =>
    val h = bankBox.creationHeight + 1
    val r = new scala.util.Random(11)
    val pools = states(bank ++ Seq(dex(ctx, 1, TokenA, 1000 * Erg, 1000000L), dex(ctx, 2, SigUsd, 3000 * Erg, 600000L), dex(ctx, 33, Hns, 190 * Erg, 38000L), meow(ctx), hns(ctx),
      v2(ctx, 1, "", 700 * Erg, TokenA, 700000L, h), concentrated(ctx, 3, h), entry(ctx, tokenPool(ctx, arbId(42), TokenB, TokenA, 90000L, 400000L)),
      entry(ctx, tokenPool(ctx, arbId(43), TokenA, SigUsd, 900000L, 180000L))): _*)
    val idx = Some(ZcPoolIndex.of(pools))
    // Units of each to an ERG, about what the pools say
    val rates = Seq(TokenA -> 1000L, TokenB -> 220L, SigUsd -> 200L, Meow -> 100L, Hns -> 200L)
    val seller: ZcRecord => Option[Contract] = _ => Some(owed)
    var bought = 0
    (1 to 1200).foreach { i =>
      val market = Seq(ZcMarket.Erg, ZcMarket.Erg, ZcMarket.SigUsd, ZcMarket.Meow, ZcMarket.Hns)(r.nextInt(5))
      val worth = 0.03 + math.pow(r.nextDouble(), 3) * 300
      val held = r.shuffle(rates.filterNot { case (id, _) => market.tokenId.contains(id) }).take(1 + r.nextInt(3))
      val tokens = held.map { case (id, rate) => tok(id, math.max(1L, (worth * rate / held.size).toLong)) }
      // What is asked, from a bargain to a little too much
      val asked = worth * (0.3 + r.nextDouble() * 0.75)
      val price = math.max(1L, (asked * market.tokenId.fold(Erg)(rates.toMap)).toLong)
      val erg = 2 * MinBox + (if (market.tokenId.isDefined && r.nextBoolean()) (worth * Erg / 3).toLong else 0L)
      val box = r.nextInt(5) match {
        case 0 if market.hasOracle => lot(ctx, h, market, price, erg, tokens: _*)
        case 1 => defaulted(ctx, h, market, math.max(1L, (price / 1.65).toLong), erg, tokens: _*)
        case 2 if market.hasOracle => auctioned(ctx, h, market, math.max(1L, price / 2), erg, tokens: _*)
        case 3 => vault(ctx, h, market.tokenId.getOrElse(""), price, erg, tokens: _*)
        case _ => boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(market)).contract, MinBox, Seq(tokens.head),
          Seq(bytes(owedHash), longs(price, tokens.head.amount * held.size, 1L + r.nextInt(tokens.head.amount.min(1000L).toInt), h + 500L)), Some(h - 5)))
      }
      val rec = ZcBoxes.read(box).get
      Seq((2, ZcDirectSale.AnyCost, true), (5, ZcDirectSale.AnyCost, true), (8, 1000 * Erg, false)).foreach { case (legs, most, direct) => withClue(s"$i, $legs legs, $rec: ") {
        val admit: ZcArbPlan => Boolean = p => !direct || ZcDirectSale.swapsOf(p).isDefined
        val alone = (rec match {
          case l: ZcLot => ZcCollateralArb.evaluateLot(l, pools, seller, h, most, legs, 100000L, ZcAssetPricer.Default, idx)
          case a: ZcAsk => ZcCollateralArb.evaluateSaleOrder(a, pools, seller, h, most, legs, 100000L, ZcAssetPricer.Default, idx)
          case other => ZcPartSale.of(other).flatMap(ZcCollateralArb.evaluatePart(_, pools, seller, h,
            ZcBuying(most, legs, 100000L, MinBox, direct = direct, fits = admit), poolIdx = idx))
        }).filter(p => p.netProfit >= MinBox && p.legs <= legs && admit(p))
        val found = ZcCollateralArb.bestPlan(bookOf(h - 1, box), Seq.empty, pools, seller, h, most, MinBox, legs, 100000L, Set.empty, admit = admit, direct = direct,
          fits = admit)
        found.map(_._1.netProfit) shouldBe alone.map(_.netProfit)
        if (alone.isDefined) bought += 1
      } }
    }
    bought should be > 1000
  }

  /** An order for all of `Junk` holding just what its own bytes need, so that what a purchase in part leaves needs more. */
  private def tight(ctx: BlockchainContext, h: Int): NodeBox = {
    def at(pad: Int) = UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract, MinBox, Seq(tok(Junk, 1000000L)),
      Seq(bytes(owedHash), longs(60 * Erg, 1000000L, 1000L, h + 500L), bytes(""), bytes("00" * pad)), Some(h - 5)).toInput(ctx, nextId(), 0)
    val in = at(1000 + (MinBox / 360).toInt - at(1000).input.getBytes.length - 2)
    in.input.getBytes.length * 360L should (be <= MinBox and be > MinBox - 10 * 360L)
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  }

  "Orders holding only what their own bytes need" should "be bought in part, what is left holding its own minimum" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (order, pool) = (tight(ctx, h), junkPool(ctx, 200 * Erg))
    val (plan, bought) = buy(ctx, h, order, Seq(pool))
    val sold = plan.target.asInstanceOf[ZcSaleOrderTarget]
    sold.full shouldBe false
    val left = out(bought.tx, 3)
    ZcBoxes.read(left).get.asInstanceOf[ZcAsk].predecessor shouldBe Some(order.boxId)
    // Raised by about the 35 bytes it grows, which the purchase was priced with
    left.value - MinBox should (be > 30 * 360L and be < 45 * 360L)
    bought.tx.fees shouldBe plan.netProfit
    // On the stake too, which has to come back whole
    val stake = input(ctx, arbStakeBox(ctx, wallet, 100 * Erg))
    val onStake = ZcCollateralArb.bestPlan(bookOf(h - 1, order), Seq.empty, states(pool), _ => Some(owed), h, 90 * Erg, MinBox, 6, 100000L, Set.empty).get._1
    onStake.target.asInstanceOf[ZcSaleOrderTarget].full shouldBe false
    ZcSaleFixtures.staked(ctx, wallet, onStake, _ => input(ctx, pool.box), stake, h, wallet.contract).profit.value shouldBe onStake.netProfit
    // None use up a block's failures, however many there are
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    var refused = Vector.empty[String]
    val bundles = cycles(ctx, h, honest +: (1 to 16).map(_ => tight(ctx, h)), Seq(poolA(ctx), pool), refused = refused :+= _)
    bundles.flatMap(_.members).flatMap(_.inputIds) should contain(honest.boxId)
    refused shouldBe empty
  }

  "Collateral that cannot be signed for" should "cost a build the pool that made it look good, and no other" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // Boxes that do not hash to the ids they are listed under
    def broken(market: ZcMarket, repayment: Long) = (1 to 12).map(i =>
      defaulted(ctx, h, market, repayment, 2 * MinBox, tok(Junk, 1000000L), tok(TokenA, 1L)).copy(boxId = f"ee$i%062x"))
    var refused = Vector.empty[String]
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    cycles(ctx, h, honest +: broken(ZcMarket.Erg, Erg), Seq(poolA(ctx), junkPool(ctx, 200 * Erg)), refused = refused :+= _).loneElement
      .members.loneElement.inputIds should contain(honest.boxId)
    refused should have size 2
    // The same on the stake, where both go through the pool of what they owe
    val (stake, two) = (arbStakeBox(ctx, wallet, 12 * Erg), defaulted(ctx, h, ZcMarket.SigUsd, 1000L, 2 * MinBox, tok(TokenA, 12000L)))
    refused = Vector.empty
    val bundle = cycles(ctx, h, two +: broken(ZcMarket.SigUsd, 100L), Seq(poolA(ctx), poolUsd(ctx), junkPool(ctx, 200 * Erg)), stake = Some(stake),
      refused = refused :+= _).loneElement
    bundle.members.flatMap(_.inputIds) should contain allOf (two.boxId, stake.boxId)
    refused should have size 2
  }

  "A slot no series could have" should "not be read with another count of its token, nor bought before its auction starts" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val genuine = auctioned(ctx, h, ZcMarket.Erg, 5 * Erg, 0L, tok(TokenA, 9000L))
    ZcBoxes.read(genuine) shouldBe defined
    ZcBoxes.read(genuine.copy(assets = genuine.assets.updated(0, genuine.assets.head.copy(amount = 2L)))) shouldBe None
    // Holding a bond's unit, the slot token is second
    val holding = genuine.copy(assets = Seq(NodeAsset("ab" * 32, 1L), genuine.assets.head),
      additionalRegisters = node.model.NodeRegisters(genuine.additionalRegisters.values.updated("R9", byte(0).toHex)))
    ZcBoxes.read(holding) shouldBe defined
    ZcBoxes.read(holding.copy(assets = holding.assets.updated(1, holding.assets(1).copy(amount = 3L)))) shouldBe None
    val slot = ZcBoxes.read(genuine).get.asInstanceOf[ZcSeriesSlot]
    def at(start: Long) = {
      val book = ZcBook.seeded(h - 1, "00" * 32, Seq(ZcEntry(slot.copy(terms = slot.terms.updated(9, start).updated(0, Erg)), h - 5)), Seq.empty, cut = false)
      (ZcDirectSale.best(book, Seq.empty, states(poolA(ctx)), _ => Some(owed), h, MinBox, 100000L, Set.empty).isDefined,
        ZcDirectSale.forSale(book, Iterator.empty, h.toLong))
    }
    at(h.toLong) shouldBe ((true, true))
    at(h + 1L) shouldBe ((false, false))
  }

  "A share vault" should "be read exactly when its contract could sell what it holds, whatever its shares in circulation" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val (most, pool) = (1000000000L, poolA(ctx))
    def vaultOf(shares: Long, circulating: Long, currency: String, kind: ZcKind = ZcKind.DutchAuctionVault, state: Byte = 1): NodeBox =
      boxOf(ctx, UTXO(ZcContracts.script(kind, None).contract, 3 * MinBox, Seq(tok("55" * 32, shares + 1L), tok(TokenA, 9000L)),
        Seq(bytes("66" * 32), longs(shares, circulating, 5000000L), byte(state)) ++ (if (kind == ZcKind.FractionalVault) Nil
          else Seq(longs(5 * Erg, 11000L, 8000L, 60L, 180L, Long.MaxValue, h - 100L, ZcSalePricing.Whole, if (currency.isEmpty) 3 * MinBox else 0L), bytes(currency))), Some(h - 100)))
    // As a reader without these checks would have it, signed against the contract
    def sells(b: NodeBox, shares: Long, circulating: Long, currency: String): Boolean = Try {
      val v = ZcBoxes.read(vaultOf(ShareCount, ShareCount, "")).get.asInstanceOf[ZcShareVault]
        .copy(box = b, shares = shares, outstanding = circulating, currency = Some(Hex.decode(currency)))
      val plan = ZcCollateralArb.evaluatePart(ZcPartSale.of(v).get, states(pool), _ => Some(owed), h, ZcBuying(ZcDirectSale.AnyCost, 2, 100000L, MinBox)).get
      ZcDirectSale.sign(ctx, wallet, plan, _ => input(ctx, pool.box), input(ctx, b), wallet.contract, 0L, h, MinBox)
    }.isSuccess
    Seq[(Long, Long, String, Boolean)]((ShareCount, ShareCount, "", true), (ShareCount, 1L, "", true), (1L, 1L, "", true), (most, most, "", true), (most, 1L, "", true),
      (ShareCount, 0L, "", false), (ShareCount, -1L, "", false), (ShareCount, ShareCount + 1L, "", false), (most + 1L, 1L, "", false), (0L, 0L, "", false),
      (ShareCount, ShareCount, "abcdef", false)).foreach { case (shares, circulating, currency, good) => withClue(s"$circulating of $shares in '$currency': ") {
      val b = vaultOf(shares, circulating, currency)
      (ZcBoxes.read(b).isDefined, sells(b, shares, circulating, currency)) shouldBe ((good, good))
      // The plain vault's contract takes the same counts, and names no currency
      if (currency.isEmpty) ZcBoxes.read(vaultOf(shares, circulating, "", ZcKind.FractionalVault)).isDefined shouldBe good
    } }
    // At every stage, in ERG and in a token
    for (state <- 0 to 4; currency <- Seq("", SigUsd)) ZcBoxes.read(vaultOf(ShareCount, 1L, currency, state = state.toByte)) shouldBe defined
  }

  "A large order" should "be bought in the part a pool with little to pay out takes" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val pools = states(concentrated(ctx, 1, h), dex(ctx, 1, TokenA, 10 * Erg, 40000L))
    Seq(200000L, 1000000L, 5000000L).foreach { n => withClue(s"$n: ") {
      val order = boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract, MinBox, Seq(tok(TokenA, n)),
        Seq(bytes(owedHash), longs(500000L, 1L, 1000L, h + 500L)), Some(h - 5)))
      val plan = ZcDirectSale.best(bookOf(h - 1, order), Seq.empty, pools, _ => Some(owed), h, MinBox, 100000L, Set.empty).get._1
      plan.netProfit should be > 49 * Erg
    } }
  }

  "Collateral only a later set of pools buys" should "get its turn there, whatever the sets before it found" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val markets = Seq(ZcMarket.SigUsd, ZcMarket.Hns, ZcMarket.Meow, ZcMarket.Lit).sortBy(_.tokenId.get)
    val lastId = markets.last.tokenId.get
    // The cheapest pools for each side cannot stand together, so only the sets of the last market pair one with the V2 pool
    val honest = defaulted(ctx, h, markets.last, 1000L, MinBox * 2, tok(TokenA, 12000L))
    val others = markets.init.map(m => defaulted(ctx, h, m, 1000L, MinBox, tok(Unpriced, 5L)))
    val pools = states(Seq(poolA(ctx), v2(ctx, 2, "", 10000 * Erg, lastId, 2000000L, h), dex(ctx, 60, lastId, 100000 * Erg, 20000000L),
      entry(ctx, mewPool(ctx, arbId(77), Junk, 100 * Erg, 1000000L))) ++
      markets.init.zipWithIndex.map { case (m, i) => dex(ctx, 61 + i, m.tokenId.get, 190 * Erg, 38000L) }: _*)
    val lots = (1 to 12).map(_ => lot(ctx, h, ZcMarket.Erg, Erg, MinBox * 2, tok(Junk, 500000L)))
    val slow = lots.map(_.boxId).toSet
    def spin(): Unit = { val end = System.nanoTime() + 20000000L; while (System.nanoTime() < end) {} }
    val tried = new ZcTried
    def next(junk: Seq[NodeBox]) = ZcDirectSale.search(bookOf(h - 1, (honest +: others) ++ junk: _*), Seq.empty, pools,
      r => if (slow(r.boxId)) { spin(); None } else Some(owed), h, MinBox, 100000L, Set.empty, deadline = Some(Deadline.now + 450.millis), tried = Some(tried))
    next(Nil).best.map(_._1.target.boxId) shouldBe Some(honest.boxId)
    // Each set prices one box at least, and what it priced for nothing goes behind the rest there
    Iterator.continually(next(lots)).take(2 * lots.size).exists(_.best.exists(_._1.target.boxId == honest.boxId)) shouldBe true
  }

  "A box whose pricing was cut short" should "keep its place, unless it had all of the time" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    // The dearer first
    val (first, second) = (lot(ctx, h, ZcMarket.Erg, Erg, MinBox * 2, tok(Junk, 500000L)), lot(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox * 2, tok(Junk, 500000L)))
    def priced(slow: NodeBox): Vector[(String, Boolean)] = {
      var told = Vector.empty[(String, Boolean)]
      ZcCollateralArb.bestPlan(bookOf(h - 1, first, second), Seq.empty, states(junkPool(ctx, 100 * Erg)),
        r => { if (r.boxId == slow.boxId) Thread.sleep(1500L); None }, h, ZcDirectSale.AnyCost, MinBox, 2, 100000L, Set.empty,
        deadline = Some(Deadline.now + 1.second), direct = true, priced = (id, useful) => told :+= id -> useful)
      told
    }
    priced(second) shouldBe Vector(first.boxId -> false)
    priced(first) shouldBe Vector(first.boxId -> false)
  }

  "Purchases with the wallet's ERG" should "reach collateral behind any number of worthless boxes, and none a look cut short left open" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val honest = defaulted(ctx, h, ZcMarket.SigUsd, 1000L, MinBox * 2, tok(TokenA, 12000L))
    val lots = (1 to 450).map(_ => lot(ctx, h, ZcMarket.Erg, Erg, MinBox * 2, tok(Junk, 500000L)))
    val hidden = lots.map(_.boxId).toSet
    val (pools, tried) = (states(poolA(ctx), poolUsd(ctx), junkPool(ctx, 100 * Erg)), new ZcTried)
    def next() = ZcFundedPurchase.best(bookOf(h - 1, honest +: lots: _*), pools, pools, r => if (hidden(r.boxId)) None else Some(owed), h, arb, 100000L, Fee,
      Set.empty, tried = tried).map(_.target)
    Seq.fill(3)(next()) shouldBe Seq(None, None, Some(honest.boxId))
    // Whether one transaction could hold it is asked first, and only a full answer counts
    def after(look: ZcDirectSale.Search) = ZcFundedPurchase.find(bookOf(h - 1, honest), pools, _ => Some(owed), h, arb, 100000L, Fee, Set.empty, None,
      new ZcTried)(_ => look).map(_.target)
    after(ZcDirectSale.Search(None, cut = false)) shouldBe Some(honest.boxId)
    after(ZcDirectSale.Search(None, cut = true)) shouldBe None
  }

  "A search that fails" should "leave the block its cycles" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val honest = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    val pools = Seq(poolA(ctx), dex(ctx, 70, TokenA, 90000 * Erg, 100000000L))
    val failing = new Set[String] {
      override def contains(id: String): Boolean = throw new IllegalStateException("in the test")
      override def +(id: String): Set[String] = this
      override def -(id: String): Set[String] = this
      override def iterator: Iterator[String] = throw new IllegalStateException("in the test")
    }
    cycles(ctx, h, Seq(honest), pools, stake = Some(arbStakeBox(ctx, wallet, 12 * Erg)), left = failing).flatMap(_.members).map(_.kind).distinct shouldBe Seq(ArbKind.ErgoDexCycle)
  }

  // ─── bought with the wallet's ERG ────────────────────────────────────────

  private val arb = configs.ZcCollateralArbConfig.Default.copy(maxErgIn = 25 * Erg)
  private def funded(h: Int, target: NodeBox, pools: Seq[ArbPoolEntry], settings: configs.ZcCollateralArbConfig = arb,
                     others: Seq[ArbPoolEntry] = Seq.empty): Option[ZcFundedPurchase.Plan] = {
    def states(ps: Seq[ArbPoolEntry]) = ps.map(p => p.nft -> p.pool).toMap
    ZcFundedPurchase.best(bookOf(h - 1, target), states(pools), states(pools ++ others), _ => Some(owed), h, settings, 100000L, Fee, Set.empty)
  }
  private def walletBox(ctx: BlockchainContext, erg: Long, tokens: Token*): InputUTXO = UTXO(wallet.contract, erg, tokens).toInput(ctx, nextId(), 0)

  /** `target`'s purchase and the sale after it, signed as broadcasts, with what every such pair has to show. */
  private def pair(ctx: BlockchainContext, h: Int, target: NodeBox, pools: Seq[ArbPoolEntry]): (ZcFundedPurchase.Bought, ZcBatchTx) = {
    val plan = funded(h, target, pools).getOrElse(fail("nothing to buy"))
    def pool(nft: String) = pools.find(_.nft == nft).get
    val paying = Seq(walletBox(ctx, 20 * Erg, tok(TokenB, 5L), tok(plan.buy.assetOut.tokenId.get, 3L)), walletBox(ctx, 10 * Erg))
    val bought = ZcFundedPurchase.sign(ctx, wallet, plan, input(ctx, pool(plan.buy.pool.nft).box), input(ctx, target), paying, Fee, h)
    val c = bought.collateral
    spentBy(bought.tx) shouldBe Vector(pool(plan.buy.pool.nft).box.boxId, target.boxId) ++ paying.map(_.id.toString)
    val change = out(bought.tx, 1)
    (change.ergoTree, change.value) shouldBe ((wallet.contract.ergoTreeHex, 30 * Erg - c.spent))
    change.assets.map(a => a.tokenId -> a.amount).toMap shouldBe Map(TokenB -> 5L, plan.buy.assetOut.tokenId.get -> 3L)
    c.spent should be <= plan.spent(Fee)
    (c.source, c.tokenId, c.amount, c.fee) shouldBe ((target.boxId, TokenA, plan.sell.amountIn, Fee))
    val exit = pool(plan.sell.pool.nft)
    val sale = ZcFundedPurchase.signSale(ctx, wallet, c, input(ctx, c.box), plan.sell, input(ctx, exit.box), Fee, h)
    spentBy(sale) shouldBe Vector(exit.box.boxId, c.box.boxId)
    val back = out(sale, 1)
    (back.ergoTree, back.assets, back.value) shouldBe ((wallet.contract.ergoTreeHex, Seq.empty, sale.fees))
    val net = back.value - c.spent
    ZcFundedPurchase.allowed(net, c.spent, arb) shouldBe true
    net should be >= plan.arb.netProfit - 2 * Fee
    // The two together count once, for all they made
    val known = (Seq(target, c.box) ++ pools.map(_.box) ++ paying.map(p => ZcBatchTransactions.nodeBoxOf(p.input, p.input.getTransactionId, 0)))
      .map(b => b.boxId -> b).toMap
    counted(bought.tx, known) shouldBe empty
    counted(sale, known) shouldBe Vector((target.boxId, net + 2 * Fee, 2 * Fee, true))
    bought -> sale
  }

  /** What is for sale in SigUSD against TokenA alone, worth about 12 ERG for 5 to 9. */
  private def tokenBacked(ctx: BlockchainContext, h: Int): Seq[(String, NodeBox)] = Seq(
    "a defaulted loan" -> defaulted(ctx, h, ZcMarket.SigUsd, 1000L, MinBox, tok(TokenA, 12000L)),
    "a share vault" -> vault(ctx, h, SigUsd, 1500L, 3000000L, tok(TokenA, 12000L), tok(Unpriced, 4L)),
    "a lot" -> lot(ctx, h, ZcMarket.SigUsd, 1500L, 3000000L, tok(TokenA, 12000L)),
    "a pool's lot" -> auctioned(ctx, h, ZcMarket.SigUsd, 800L, 0L, tok(TokenA, 12000L)),
    "a sale order" -> boxOf(ctx, UTXO(ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.SigUsd)).contract, 3000000L, Seq(tok(TokenA, 12000L)),
      Seq(bytes(owedHash), longs(1L, 8L, 1000L, h + 500L)), Some(h - 5))))

  "Token collateral of a token loan" should "be bought through one pool with the wallet's ERG and sold through another" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val lit = ZcMarket.Lit.tokenId.get
    tokenBacked(ctx, h).foreach { case (what, target) => withClue(s"$what: ") {
      best(h, target, Seq(poolA(ctx), poolUsd(ctx))) shouldBe None
      pair(ctx, h, target, Seq(poolA(ctx), poolUsd(ctx)))
    }}
    val inLit = defaulted(ctx, h, ZcMarket.Lit, 1000L, MinBox, tok(TokenA, 12000L))
    loan(pair(ctx, h, inLit, Seq(poolA(ctx), dex(ctx, 3, lit, 100000 * Erg, 20000000L)))._1.tx, 2).proceeds shouldBe Seq(NodeAsset(lit, 1100L))
  }

  it should "be paid for with SigUSD the bank mints, its receipt the change" in client.execute { ctx =>
    val h = bankBox.creationHeight + 1
    val rate = bank.head.pool.asInstanceOf[SigmaUsdArbPool].bank.scPrice
    val target = lot(ctx, h, ZcMarket.SigUsd, 100L, 3000000L, tok(TokenA, rate * 200L / 1000000L))
    val plan = funded(h, target, bank :+ poolA(ctx))
    if (plan.isEmpty) bank.find(_.nft.endsWith("sigusd")).get.pool.swapFor(100L, xIn = true) shouldBe None
    else out(pair(ctx, h, target, bank :+ poolA(ctx))._1.tx, 1).registerValues.map(_.getValue) shouldBe Seq(100L, plan.get.buy.poolErgDelta)
  }

  it should "be left alone under the least return, past the most ERG, and with purchases from the wallet off" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val pools = Seq(poolA(ctx), poolUsd(ctx))
    val target = tokenBacked(ctx, h).head._2
    val plan = funded(h, target, pools).get
    val (net, spent) = (plan.arb.netProfit - 2 * Fee, plan.spent(Fee))
    val pct = (BigInt(net) * 100 / spent).toInt
    funded(h, target, pools, arb.copy(minReturnPercent = pct)) shouldBe defined
    funded(h, target, pools, arb.copy(minReturnPercent = pct + 1)) shouldBe None
    funded(h, target, pools, arb.copy(maxErgIn = spent)) shouldBe defined
    // A nanoERG under what all of it takes, a smaller part of it does
    funded(h, target, pools, arb.copy(maxErgIn = spent - 1L)).map(_.spent(Fee)).get should be < spent
    funded(h, target, pools, arb.copy(minProfitNanoErg = net)) shouldBe defined
    funded(h, target, pools, arb.copy(minProfitNanoErg = net + 1L)) shouldBe None
    funded(h, target, pools, arb.copy(maxErgIn = 0L)) shouldBe None
    // 10% of the ERG spent, to the nanoERG
    ZcFundedPurchase.allowed(Erg, 10 * Erg, arb) shouldBe true
    ZcFundedPurchase.allowed(Erg - 1L, 10 * Erg, arb) shouldBe false
    configs.ZcCollateralArbConfig.Default.maxErgIn shouldBe 0L
    // A fine return on next to nothing is not worth sending
    ZcFundedPurchase.allowed(arb.minProfitNanoErg, arb.minProfitNanoErg, arb) shouldBe true
    ZcFundedPurchase.allowed(arb.minProfitNanoErg - 1L, arb.minProfitNanoErg, arb) shouldBe false
  }

  it should "wait for the pool one transaction could use, even while that pool is busy" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val pools = Seq(poolA(ctx), poolUsd(ctx))
    val target = defaulted(ctx, h, ZcMarket.SigUsd, 1000L, Erg, tok(TokenA, 12000L))
    funded(h, target, pools) shouldBe defined
    val direct = entry(ctx, tokenPool(ctx, arbId(7), TokenA, SigUsd, 100000000L, 20000000L))
    val public = v2(ctx, 2, "", 10000 * Erg, SigUsd, 2000000L, h)
    Seq(direct, public).foreach { p =>
      best(h, target, pools :+ p) shouldBe defined
      funded(h, target, pools :+ p) shouldBe None
      funded(h, target, pools, others = Seq(p)) shouldBe None
    }
    // An ERG loan never needs it
    funded(h, defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 12000L)), pools) shouldBe None
  }

  "Collateral waiting to be sold" should "be told from any other box of the wallet's, and priced at the pools' prices now" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val c = pair(ctx, h, tokenBacked(ctx, h).head._2, Seq(poolA(ctx), poolUsd(ctx)))._1.collateral
    ZcFundedPurchase.held(c.box) shouldBe Some(c)
    ZcFundedPurchase.held(boxOf(ctx, UTXO(wallet.contract, Erg, Seq(tok(TokenA, 5L))))) shouldBe None
    // A SigmaUSD receipt carries two numbers of its own
    ZcFundedPurchase.held(boxOf(ctx, UTXO(wallet.contract, Erg, Seq(tok(SigUsd, 5L)), Seq(ErgoValue.of(5L), ErgoValue.of(7L))))) shouldBe None
    def resale(perErg: Long) = ZcFundedPurchase.resale(c, Seq(dex(ctx, 1, TokenA, 100000 * Erg, perErg * 100000L)).map(p => p.nft -> p.pool).toMap, Fee)
    resale(1000L).get._2 should be > 0L
    resale(3000L).get._2 should be < 0L
    ZcFundedPurchase.resale(c, Map.empty, Fee) shouldBe None
  }

  // ─── refusals ────────────────────────────────────────────────────────────

  "A purchase" should "not be made for less than the least gain, through a pool that moved, or past the tokens a box holds" in client.execute { ctx =>
    val h = ctx.getHeight + 1
    val a = poolA(ctx)
    val target = defaulted(ctx, h, ZcMarket.Erg, 5 * Erg, MinBox, tok(TokenA, 9000L))
    val plan = best(h, target, Seq(a)).get
    val gain = plan.netProfit
    best(h, target, Seq(a), gain) shouldBe defined
    best(h, target, Seq(a), gain + 1L) shouldBe None
    def signed(venue: NodeBox = a.box, fee: Long = 0L, least: Long = MinBox) =
      Try(ZcDirectSale.sign(ctx, wallet, plan, _ => input(ctx, venue), input(ctx, target), wallet.contract, fee, h, least))
    signed().get.tx.fees shouldBe gain
    signed(least = gain).isSuccess shouldBe true
    signed(least = gain + 1L).isFailure shouldBe true
    signed(fee = Fee, least = gain).isFailure shouldBe true
    signed(venue = nativePool(ctx, arbId(1), TokenA, 100001 * Erg, 100000000L)).isFailure shouldBe true
    val junk = (1 to ZcDirectSale.MaxSpareTokens).map(i => tok(f"dd$i%062x", 1L))
    best(h, lot(ctx, h, ZcMarket.Erg, 5 * Erg, 3000000L, tok(TokenA, 9000L) +: junk: _*), Seq(a)) shouldBe None
    best(h, lot(ctx, h, ZcMarket.Erg, 5 * Erg, 3000000L, tok(TokenA, 9000L) +: junk.tail: _*), Seq(a)) shouldBe defined
  }

  "ZcOwnArbs" should "hold a sent arb's boxes until an observation after it no longer holds its transaction" in {
    var now = 0L
    val own = new ZcOwnArbs(() => now)
    own.note(Seq("a", "b"), "tx1")
    own.boxes shouldBe Set("a", "b")
    own.prune(Set("tx1"), now + 60000000000L)
    own.boxes shouldBe Set("a", "b")
    // An observation that finished within a walk of the send may have started before it
    own.prune(Set.empty, now + 1000000000L)
    own.boxes shouldBe Set("a", "b")
    own.prune(Set.empty, now + 60000000000L)
    own.boxes shouldBe empty
    own.note(Seq("c"), "tx2")
    now += ZcOwnArbs.TtlNanos
    own.boxes shouldBe empty
  }

  "ZcRefreshGuard" should "let a write chain off a refresh only when both its fee rates are below the refresh's" in {
    val now = 100L * 1000000000L
    val refresh = ZcRefresh(node.model.NodeTransaction("ab" * 32, Seq.empty, Seq.empty, Seq.empty), None, 1100000L,
      Some(788), Some(30000L), now - 20L * 1000000000L)
    ZcRefreshGuard.refusal(Fee, 800L, 40000L, refresh, now) shouldBe None
    ZcRefreshGuard.refusal(Fee, 600L, 40000L, refresh, now).get should include("per byte")
    ZcRefreshGuard.refusal(Fee, 800L, 20000L, refresh, now).get should include("per cost")
    ZcRefreshGuard.refusal(Fee, 800L, 40000L, refresh.copy(firstSeen = now - 5L * 1000000000L), now).get should
      include("10 s")
    ZcRefreshGuard.refusal(Fee, 800L, 40000L, refresh.copy(cost = None), now).get should include("no cost")
    ZcRefreshGuard.refusal(Fee, 800L, 40000L, refresh.copy(size = None), now).get should include("no size")
    ZcRefreshGuard.refusal(Fee - 1L, 800L, 40000L, refresh, now).get should include("minimum")
    // Equal weights tie, and a tie may put ours first: refused
    ZcRefreshGuard.refusal(1100000L, 788L, 40000L, refresh, now).get should include("per byte")
  }
}
