package transactions.batching.lithosdex

import akka.actor.{Actor, ActorSystem, Props}
import akka.testkit.TestKit
import api.LDPoolIndex
import api.LithosApiErrors.{LithosBadRequest, LithosUnavailable, LithosUnprocessable}
import com.google.gson.JsonParser
import configs.{CandidateConfig, LD2AuctionBuyerConfig, LithosDexBatchingConfig}
import contracts.specs.emission.EmissionSpecBase
import ergodexcl.ErgoDexClContracts
import lfsm.LFSMHelpers
import lithosdex.LDGenesisBuilder.{N2TSeed, T2TSeed}
import lithosdex.contracts.{LDContracts, LDT2TContracts}
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.v2._
import lithosdex.{LDGenesisBuilder, LDHelpers, LDLiquidityPool, LDT2TLiquidityPool}
import mining.CandidateTxBuilder
import node.MutationConversions._
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import play.api.libs.json.{JsNull, Json}
import sigma.Colls
import sigmafi.zc.{ZcContracts, ZcKind, ZcMarket}
import sigmausd.SigmaUsdContracts
import state.synchronization.CompleteMempool
import support.{FakeNodeContext, LDNodeFixtures, MachinaFixtures}
import transactions.ProtocolContracts
import transactions.batching.arb._
import transactions.batching.ergodex.MachinaOrder
import transactions.batching.sigmafi.zc._
import transactions.candidate.BlockTxMessages._
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidateCapital, CandidateTopUp, CapitalOrigin}
import transactions.engine.execution.LD2Execution
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{Contract, InputUTXO, Mutator, Token, TxBuilder, UTXO}

import java.math.BigInteger
import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.io.Source
import scala.util.Success

/**
 * Step 2 integration and contract-signing tests:
 *  - all six external order sources (LD2_FeeAuction, SigmaFi LotAuction, Machina Limit, SigmaUSD bank,
 *    ErgoDEX CL position, V1 LIT/X pool) planned via [[LD2ExternalOrders]] and signed against the real
 *    compiled `LD2_SettlementLogic` beside a customer `LD2_Order` and a V2 pool
 *  - in-candidate fee-auction resale ([[LD2FeeCollection.buildAuctionResales]])
 *  - broadcast mempool auction buyer ([[LD2AuctionMempoolArb]]) over V1 and V2 Op 0 pools
 *  - public fallback executor ([[LD2FallbackExecutor]]) with multi-pool routed fallback
 *  - API-level [[LD2Execution]] tests: `placeOrder`, order-backed `swap`, `createPool`, `advanceCreations`
 *  - post-arb V1 [[LithosDexBatcher]] chaining onto a post-settlement V1 hub successor via `ChainFromPackage`
 */
class LD2Step2Spec extends TestKit(ActorSystem("LD2Step2Spec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private val erg  = Parameters.OneErg
  private val rent = 2L * erg
  private val zero = ErgoValue.of(BigInteger.ZERO)

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))

  private def withHeight[A](node: configs.NodeContext, targetHeight: Int)(run: BlockchainContext => A): A =
    node.getClient.execute { parent =>
      val impl = parent.asInstanceOf[org.ergoplatform.appkit.impl.BlockchainContextImpl]
      val cached = new BlockchainDataSource {
        override def getParameters(): BlockchainParameters = impl.getParameters
        override def getLastBlockHeaders(count: Int, onlyFullHeaders: Boolean): java.util.List[BlockHeader] = impl.getHeaders
        override def getBoxById(id: String, inPool: Boolean, spent: Boolean): InputBox = impl.getDataSource.getBoxById(id, inPool, spent)
        override def sendTransaction(tx: SignedTransaction): String = impl.getDataSource.sendTransaction(tx)
        override def getUnspentBoxesFor(address: Address, offset: Int, limit: Int): java.util.List[InputBox] =
          impl.getDataSource.getUnspentBoxesFor(address, offset, limit)
        override def getUnconfirmedUnspentBoxesFor(address: Address, offset: Int, limit: Int): java.util.List[InputBox] =
          impl.getDataSource.getUnconfirmedUnspentBoxesFor(address, offset, limit)
        override def getUnconfirmedTransactions(offset: Int, limit: Int): java.util.List[Transaction] =
          impl.getDataSource.getUnconfirmedTransactions(offset, limit)
      }
      val wrapped = new org.ergoplatform.appkit.impl.BlockchainContextImpl(cached, parent.getNetworkType) {
        override def getHeight: Int = targetHeight
      }
      run(wrapped)
    }

  private def makeFullRange(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            ids: LD2Scripts.FullRangeIds,
                            realX: Long,
                            realY: Long,
                            txTag: String,
                            idx: Int = 0): LD2Swaps.Pool = {
    val frScripts = scripts.fullRangePool(ids)
    val xBytes = ids.tokenX.fold(Array.emptyByteArray)(_.getBytes)
    val value  = if (ids.tokenX.isEmpty) realX + rent else rent
    val tokens = Seq(Token(ids.poolNft, 1L)) ++ ids.tokenX.map(Token(_, realX)).toSeq ++
      Seq(Token(ids.tokenY, realY), Token(ids.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L))
    val box = UTXO(scripts.fullRange.guard, value, tokens, Seq(
      longs(LD2Genesis.DefaultFullRangePolicy: _*),
      ErgoValue.pairOf(zero, zero),
      longs(0L, 0L, rent),
      byteColls(Seq(xBytes, ids.tokenY.getBytes, ids.vaultNft.getBytes, ids.provisionToken.getBytes,
        frScripts.provisionGuard.hashedPropBytes)),
      ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)
    ))
    LD2Swaps.fullRange(inputAt(box, ctx, idx, txTag * 32), scripts).get
  }

  private def makeGuardAndState(ctx: BlockchainContext,
                                scripts: LD2Scripts.Compiled,
                                producer: mutations.NodeWallet,
                                venues: Vector[LD2SettlementBuilder.Venue],
                                height: Int,
                                singTag: String,
                                poolTypes: Option[Vector[Array[Byte]]] = None): (LD2SettlementBuilder.GuardData, LD2SettlementBuilder.ChainState, LD2CandidateContext.Child) = {
    val lenderKey = lender(ctx)
    val rawChild = LD2CandidateContext.child(ctx, height, lenderKey.getAddress.getPublicKeyGE)
    val cctx =
      if (rawChild.context.getHeight >= height - 1) rawChild.context
      else {
        val impl = rawChild.context.asInstanceOf[org.ergoplatform.appkit.impl.BlockchainContextImpl]
        new org.ergoplatform.appkit.impl.BlockchainContextImpl(impl.getDataSource, impl.getNetworkType) {
          override def getHeight: Int = height
        }
      }
    val child = LD2CandidateContext.Child(cctx, rawChild.preHeader)
    val protocol = ProtocolContracts(cctx)
    val gate = scripts.protocol.gate
    val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(cctx), erg,
      Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
      Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
      cctx, 0, "e1" * 32)
    val beacon = inputAt(UTXO(gate, erg, Seq(Token(scripts.protocol.collateralToken, 1L))).setCreationHeight(height), cctx, 1, "e2" * 32)
    val cfg = inputAt(UTXO(gate, erg, Seq(Token(scripts.protocol.configNft, 1L)),
      Seq.fill(3)(ErgoValue.of(0L)) :+ bytes(protocol.holding.hashedPropBytes)), cctx, 0, "e3" * 32)
    val holding = inputAt(UTXO(protocol.holding, erg, registers = Seq.fill(3)(ErgoValue.of(0L)) ++
      Seq(longs(height, height, 0L), bytes(producer.contract.hashedPropBytes))).setCreationHeight(height - 1), cctx, 0, "e2" * 32)
    val entries = venues.map(_.entry)
    val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(scripts.protocol.settlementNft, 1L)), Seq(
      longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(poolTypes.getOrElse(scripts.poolTypes)),
      bytes(scripts.settlementOpHashes),
      ErgoValue.pairOf(ErgoValue.of(height), bytes(LD2Settlement.stateHash(entries))),
      bytes(Array.fill[Byte](32)(0)))), cctx, 0, singTag * 32)
    val sing = LD2SettlementBuilder.Singleton.parse(singIn, scripts).get
    val state = LD2SettlementBuilder.ChainState(sing, entries, venues.map(v => v.idHex -> v).toMap, Vector.empty)
    (LD2SettlementBuilder.GuardData(emIn, beacon, cfg, holding), state, child)
  }

  private def customerOrder(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            trader: ErgoProver,
                            tokenIn: Option[ErgoId],
                            tokenOut: Option[ErgoId],
                            amountIn: Long,
                            height: Int,
                            venueIds: Vector[ErgoId],
                            tag: String,
                            minOut: Long = 1L): LD2Orders.Order = {
    val terms = LD2Orders.Terms(tokenIn, tokenOut, amountIn, minOut, 1000L,
      LD2Settlement.Params().minLithosFeeErg, 0L, 0, height + 50, venueIds)
    val box = LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, terms)
    LD2Orders.parse(inputAt(box, ctx, 0, tag * 32), scripts).get
  }

  // ── 1. All 6 external order sources signed beside a customer order and a V2 pool ───────────────

  "LD2ExternalOrders" should "plan and sign a real LD2_FeeAuction beside a customer order and V2 hub" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("71" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("41" * 32), ErgoId.create("42" * 32),
        ErgoId.create("43" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "a1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "a2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val ord = customerOrder(child.context, scripts, lender(ctx), None, Some(litId), 5L * erg, height, Vector(hubIds.poolNft), "a3")

      // A confirmed 4 LIT auction (~2 ERG market value) discounted to ~0.5 ERG after 2 halvings.
      val aucBox = inputAt(LD2FeeAuctions.output(scripts, Token(litId, 4L * erg),
        Seq(2L * erg, height - 30L, 15L, 4L), Parameters.MinFee), child.context, 0, "a4" * 32)
      val auction = LD2FeeAuctions.parse(aucBox, scripts).get
      val snap = LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction))

      val ext = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        snap, Set.empty, height, producer.contract).get
      ext.source shouldBe "fee-auction"
      ext.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "a5" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext.order)).get
      val signed = producer.sign(built.tx)
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (aucBox.id.toString, ord.input.id.toString)
    }
  }

  it should "pass over an external order that would push a customer order below its floor" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("7a" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("4d" * 32), ErgoId.create("4e" * 32),
        ErgoId.create("4f" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "f1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "f2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      // The auction sells LIT into the batch, the same side as these orders.
      val aucBox = inputAt(LD2FeeAuctions.output(scripts, Token(litId, 4L * erg),
        Seq(2L * erg, height - 30L, 15L, 4L), Parameters.MinFee), child.context, 0, "f3" * 32)
      val snap = LD2ExternalOrders.Snapshot(feeAuctions = Vector(LD2FeeAuctions.parse(aucBox, scripts).get))
      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "f4" * 32)

      def sellingLit(minOut: Long) =
        customerOrder(child.context, scripts, lender(ctx), Some(litId), None, 10L * erg, height, Vector(hubIds.poolNft), "f5", minOut)
      val alone = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(sellingLit(1L)),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader)).get
      val owedAlone = alone.plan.owedFor(BigInt(10L * erg), sellsX = false).toLong

      LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(sellingLit(1L)), Seq.empty,
        snap, Set.empty, height, producer.contract).map(_.source) shouldBe Some("fee-auction")
      // At exactly its own batch's rate the order has no room for more LIT sold beside it.
      val tight = sellingLit(owedAlone)
      producer.sign(LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(tight),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader)).get.tx)
      LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(tight), Seq.empty,
        snap, Set.empty, height, producer.contract) shouldBe None
    }
  }

  it should "plan and sign a real SigmaFi LotAuction beside a customer order and V2 hub" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("72" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32),
        ErgoId.create("46" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "b1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "b2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val ord = customerOrder(child.context, scripts, lender(ctx), None, Some(litId), 5L * erg, height, Vector(hubIds.poolNft), "b3")

      // Real SigmaFi LotAuction selling 4 LIT (~2 ERG value) at a discounted price of 0.5 ERG.
      val sellerContract = contractOf(lender(ctx))
      val sellerHash = Hex.toHexString(sellerContract.hashedPropBytes)
      val lotUtxo = ZcUserTransactions.lotBox(ZcMarket.Erg, Seq(Token(litId, 4L * erg)), ZcBoxes.MinBox,
        Seq(erg, erg / 2L, height - 20L, height - 5L, height + 100L, Parameters.MinFee), sellerHash)
      val lotNodeBox = LDNodeFixtures.nodeBox(child.context, lotUtxo, 0, "b4" * 32)
      val lotRecord = ZcBoxes.read(lotNodeBox).get
      val book = ZcBook.seeded(height - 1, "00" * 32, Seq(ZcEntry(lotRecord, height - 20)), Seq.empty, cut = false)
      val snap = LD2ExternalOrders.Snapshot(zcBook = Some(book), zcScripts = Map(lotNodeBox.boxId -> sellerContract))

      val ext = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        snap, Set.empty, height, producer.contract).get
      ext.source shouldBe "sigmafi-lot"
      ext.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "b5" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext.order)).get
      val signed = producer.sign(built.tx)
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (lotNodeBox.boxId, ord.input.id.toString)
    }
  }

  it should "buy a share vault's lot beside a customer order, whole or the part of it that pays most" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("72" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32), ErgoId.create("46" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "b1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "b2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val ord = customerOrder(child.context, scripts, lender(ctx), None, Some(litId), 5L * erg, height, Vector(hubIds.poolNft), "b3")
      val sales = new ZcSaleWorld(child.context, producer, height, Some(producer.contract))
      // LIT at half an ERG in the hub. The lots ask 80% of the repayment: 4 LIT for 0.8 ERG, and 4,000 LIT for 1,200 ERG
      Seq((4L * erg, erg, true), (4000L * erg, 1500L * erg, false)).foreach { case (lit, repayment, whole) => withClue(s"$lit for $repayment: ") {
        val sale = sales.shares(ZcMarket.Erg, repayment, ZcBoxes.MinBox, Seq(litId.toString -> lit), since = 60L)
        val book = ZcBook.seeded(height - 1, "00" * 32, Seq(ZcEntry(sale.record, height - 20)), Seq.empty, cut = false)
        val ext = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty, LD2ExternalOrders.Snapshot(zcBook = Some(book)),
          Set.empty, height, producer.contract).get
        ext.source shouldBe "sigmafi-vault"
        ext.netProfitNanoErg should be > 0L
        val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
          Seq(inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "b5" * 32)), producer.p2pk, height, preHeader = Some(child.preHeader),
          external = Some(ext.order)).get
        val signed = producer.sign(built.tx)
        signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (sale.record.boxId, ord.input.id.toString)
        val next = signed.getOutputsToSpend.asScala.zipWithIndex.flatMap { case (o, i) => ZcBoxes.read(ZcBatchTransactions.nodeBoxOf(o, "00" * 32, i)) }
          .collect { case v: ZcShareVault => v }.head
        (next.state, ZcPartSale.of(next).isDefined) shouldBe ((Some((if (whole) 2 else 1).toByte), !whole))
      }}
    }
  }

  it should "plan and sign real Machina Limit orders (ask and bid) beside a customer order and V2 pool" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("73" * 32)))
    withHeight(node, 1949999) { ctx =>
      val height = ctx.getHeight + 1
      // Real mainnet Machina limit sell order: 5,000 units of token at ask 45,233 nanoERG (~0.226 ERG total).
      val sellBox = MachinaFixtures.limitSellOrder
      val sellOrder = MachinaOrder.parse(sellBox).get
      val tokId = ErgoId.create(sellOrder.tokenId)
      // V2 pool pricing tokId at 200,000 nanoERG/unit (well above Machina's 45,233 ask -> ~0.75 ERG profit).
      val poolIds = LD2Scripts.FullRangeIds(ErgoId.create("47" * 32), ErgoId.create("48" * 32),
        ErgoId.create("49" * 32), None, tokId)
      val v2Pool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, poolIds, 200L * erg, 1000000L, "c1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(v2Pool), height, "c2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(tokId))
      val ord = customerOrder(child.context, scripts, lender(ctx), None, Some(tokId), 2L * erg, height, Vector(poolIds.poolNft), "c3")

      val snapSell = LD2ExternalOrders.Snapshot(machina = Vector(sellOrder))
      val extSell = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        snapSell, Set.empty, height, producer.contract).get
      extSell.source shouldBe "machina-ask"
      extSell.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "c4" * 32)
      val builtSell = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(extSell.order)).get
      val signedSell = producer.sign(builtSell.tx)
      signedSell.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (sellBox.boxId, ord.input.id.toString)

      // Also real mainnet Machina limit buy order (buying tokens at bid 35,000 nanoERG/unit):
      // V2 pool pricing tokId cheaply at 10,000 nanoERG/unit -> Machina bid pays 35,000 -> net ERG surplus!
      val buyBox = MachinaFixtures.limitBuys.order
      val buyOrder = MachinaOrder.parse(buyBox).get
      val buyTokId = ErgoId.create(buyOrder.tokenId)
      val buyPoolIds = LD2Scripts.FullRangeIds(ErgoId.create("4a" * 32), ErgoId.create("4b" * 32),
        ErgoId.create("4c" * 32), None, buyTokId)
      val buyPool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, buyPoolIds, 100L * erg, 10000000L, "c5"))
      val (guardB, stateB, childB) = makeGuardAndState(ctx, scripts, producer, Vector(buyPool), height, "c6")
      val pairB = LD2SettlementBuilder.canonicalPair(None, Some(buyTokId))
      val ordB = customerOrder(childB.context, scripts, lender(ctx), Some(buyTokId), None, 1000L, height, Vector(buyPoolIds.poolNft), "c7")

      val extBuy = LD2ExternalOrders.best(childB.context, scripts, stateB, pairB, Seq(ordB), Seq.empty,
        LD2ExternalOrders.Snapshot(machina = Vector(buyOrder)), Set.empty, height, producer.contract).get
      extBuy.source shouldBe "machina-bid"
      extBuy.netProfitNanoErg should be > 0L

      val builtBuy = LD2SettlementBuilder.buildBatch(childB.context, scripts, stateB, guardB, pairB, Seq(ordB),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(childB.preHeader), external = Some(extBuy.order)).get
      val signedBuy = producer.sign(builtBuy.tx)
      signedBuy.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (buyBox.boxId, ordB.input.id.toString)
    }
  }

  it should "plan and sign the real SigmaUSD bank (slot-0 + oracle dataInput 0) beside a customer order and V2 pool" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("74" * 32)))
    val doc = {
      val s = Source.fromResource("arb/sigmausd-bank.json")
      try new JsonParser().parse(s.mkString).getAsJsonObject finally s.close()
    }
    val bankBox = NodeCodecs.box(doc.getAsJsonObject("bank"))
    val oracleBox = NodeCodecs.box(doc.getAsJsonObject("oracle"))
    val sigUsdSide = SigmaUsdArbPool.read(bankBox, oracleBox).find(_.sc).get
    val sigUsdId = ErgoId.create(SigmaUsdContracts.SigUsd)

    withHeight(node, 1949999) { ctx =>
      val height = ctx.getHeight + 1
      // Bank redeems SigUSD at ~oracle rate; put V2 pool much cheaper (more SigUSD per ERG) so buying SigUSD
      // from V2 and redeeming at the bank yields strong ERG profit!
      val bankErgPerCent = sigUsdSide.bank.scPrice
      val poolSigUsd = (500L * erg / (bankErgPerCent / 2L)) // 2x more SigUSD per ERG than bank
      val poolIds = LD2Scripts.FullRangeIds(ErgoId.create("4d" * 32), ErgoId.create("4e" * 32),
        ErgoId.create("4f" * 32), None, sigUsdId)
      val v2Pool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, poolIds, 500L * erg, poolSigUsd, "d1"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(v2Pool), height, "d2")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(sigUsdId))
      val ord = customerOrder(child.context, scripts, lender(ctx), Some(sigUsdId), None, 2000L, height, Vector(poolIds.poolNft), "d3")

      val snap = LD2ExternalOrders.Snapshot(sigmaUsd = Vector(sigUsdSide -> bankBox))
      val ext = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        snap, Set.empty, height, producer.contract).get
      ext.source shouldBe "sigmausd-redeem"
      ext.order.headInputs shouldBe true
      ext.order.prependDataInputs should have size 1
      ext.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 20L * erg), child.context, 0, "d4" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext.order)).get
      val signed = producer.sign(built.tx)
      // Bank is INPUTS(0) / OUTPUTS(0), receipt is OUTPUTS(1), singleton is INPUTS(1) / OUTPUTS(2).
      signed.getSignedInputs.get(0).getId.toString shouldBe bankBox.boxId
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain(ord.input.id.toString)
    }
  }

  it should "plan and sign a real ErgoDEX CL position (ClConfig appended dataInput) beside a customer order and V2 pool" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("75" * 32)))
    withHeight(node, 1949999) { ctx =>
      val height = ctx.getHeight + 1
      val clBox = ClFixtures.ergRsv
      val clPool = ErgoDexClArbPool.read(clBox, ClFixtures.config(ctx)).get
      val rsvId = ErgoId.create(clPool.y.tokenId.get)
      // Price V2 pool well above CL's ERG-per-SigRSV so buying SigRSV in CL and selling into V2 nets ERG!
      val clMarginalYPerErg = clPool.marginal(xIn = true)
      val v2Y = math.max(1000L, (500.0 * erg.toDouble * (clMarginalYPerErg * 0.5)).toLong)
      val poolIds = LD2Scripts.FullRangeIds(ErgoId.create("50" * 32), ErgoId.create("51" * 32),
        ErgoId.create("52" * 32), None, rsvId)
      val v2Pool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, poolIds, 500L * erg, v2Y, "e4"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(v2Pool), height, "e5")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(rsvId))
      val ord = customerOrder(child.context, scripts, lender(ctx), None, Some(rsvId), 2L * erg, height, Vector(poolIds.poolNft), "e6")

      val snap = LD2ExternalOrders.Snapshot(ergoDexCl = Vector(clPool -> clBox))
      val ext = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        snap, Set.empty, height, producer.contract).get
      ext.source shouldBe "ergodex-cl"
      ext.order.appendDataInputs should have size 1
      ext.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 20L * erg), child.context, 0, "e7" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext.order)).get
      val signed = producer.sign(built.tx)
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (clBox.boxId, ord.input.id.toString)
    }
  }

  it should "plan and sign a real V1 LIT/X pool (slot-0) beside a customer order and V2 LIT/X pool" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("76" * 32)))
    val litId = scripts.protocol.litId
    val tokenX = ErgoId.create("99" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      // Listed ERG/LIT hub so LIT surplus is valued in ERG against params.minLithosFeeErg.
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("53" * 32), ErgoId.create("54" * 32),
        ErgoId.create("55" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "f1"))
      // V2 LIT/X pool at 1 LIT = 2 X (100 LIT, 200 X).
      val (cX, cY) = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenX))
      val litIsCanonX = cX.sameElements(litId.getBytes)
      val v2Ids = LD2Scripts.FullRangeIds(ErgoId.create("56" * 32), ErgoId.create("57" * 32),
        ErgoId.create("58" * 32), Some(new ErgoId(cX)), new ErgoId(cY))
      val (v2RealX, v2RealY) = if (litIsCanonX) (100L * erg, 200L * erg) else (200L * erg, 100L * erg)
      val v2LitX = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, v2Ids, v2RealX, v2RealY, "f2"))
      val venues = Vector(hub, v2LitX).sortBy(_.idHex)
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, venues, height, "f3")

      // Real V1 LIT/X pool priced off-market at 1 LIT = 4 X (50 LIT, 200 X) -> V1 sells cheap X for LIT!
      val t2tContracts = LDT2TContracts(ErgoId.create("61" * 32), ErgoId.create("62" * 32), ErgoId.create("63" * 32))
      val t2tUtxo = LDGenesisBuilder.t2tPool(t2tContracts, T2TSeed(litId, tokenX, 50L * erg, 200L * erg))
      val t2tNodeBox = LDNodeFixtures.nodeBox(child.context, t2tUtxo, 0, "f4" * 32)
      val t2tPool = LithosDexT2TArbPool(t2tNodeBox.toInputUTXO(child.context), t2tContracts)

      val pairLitX = (cX, cY)
      val ord = customerOrder(child.context, scripts, lender(ctx), Some(litId), Some(tokenX), 2L * erg, height, Vector(v2Ids.poolNft), "f5")
      val snap = LD2ExternalOrders.Snapshot(v1T2T = Vector(t2tPool -> t2tNodeBox))
      val ext = LD2ExternalOrders.best(child.context, scripts, state, pairLitX, Seq(ord), Seq.empty,
        snap, Set.empty, height, producer.contract).get
      ext.source shouldBe "v1-lit-t2t"
      ext.order.headInputs shouldBe true
      ext.netProfitNanoErg should be > 0L

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "f6" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pairLitX, Seq(ord),
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext.order)).get
      val signed = producer.sign(built.tx)
      signed.getSignedInputs.get(0).getId.toString shouldBe t2tNodeBox.boxId
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain(ord.input.id.toString)
    }
  }

  // ── 1b. External order profit to LPs and the rollup ───────────────────────────────────────────

  private val extFee = LD2Settlement.Params().minLithosFeeErg

  private def stand(ctx: BlockchainContext, body: String): Contract =
    Contract.fromErgoScript(ctx.getNetworkType, ConstantsBuilder.empty(), body, Seq.empty[Mutator])

  /** Kinds 0 to 5, with stand-ins for ErgoDEX, the V1 hub and Mew, so a legacy venue can be listed. */
  private def allVenueTypes(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Vector[Array[Byte]] =
    scripts.poolTypes ++ Seq(2, 3, 4, 5).map(h => stand(ctx, s"{ sigmaProp(HEIGHT > $h) }").hashedPropBytes)

  private def dexN2T(ctx: BlockchainContext, token: ErgoId, ergRes: Long, tokRes: Long, nft: ErgoId,
                     tag: String): LD2SettlementBuilder.LegacyVenue = {
    val box = UTXO(stand(ctx, "{ sigmaProp(HEIGHT > 2) }"), ergRes,
      Seq(Token(nft, 1L), Token(ErgoId.create("89" * 32), 1000L), Token(token, tokRes)), Seq(ErgoValue.of(997)))
    LD2SettlementBuilder.LegacyVenue.parse(inputAt(box, ctx, 0, tag * 32), LD2Settlement.KindErgoDexN2T).get
  }

  /** A fee auction selling `amount` of `token` for exactly `price` at `height`: one halving into a one-block halving period. */
  private def flatAuction(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, token: ErgoId, amount: Long,
                          price: Long, height: Int, tag: String): LD2FeeAuctions.Auction = {
    val auction = LD2FeeAuctions.parse(inputAt(LD2FeeAuctions.output(scripts, Token(token, amount),
      Seq(2L * price, height - 1L, 1L, 4L), Parameters.MinFee), ctx, 0, tag * 32), scripts).get
    auction.priceAt(height) shouldBe Some(BigInt(price))
    auction
  }

  /** A SigmaFi lot selling `amount` of `token` for a flat `price`: its box ID, book and seller scripts. */
  private def flatLot(ctx: BlockchainContext, seller: ErgoProver, token: ErgoId, amount: Long, price: Long,
                      height: Int, tag: String): (String, ZcBook, Map[String, Contract]) = {
    val sellerContract = contractOf(seller)
    val lotUtxo = ZcUserTransactions.lotBox(ZcMarket.Erg, Seq(Token(token, amount)), ZcBoxes.MinBox,
      Seq(price, price, height - 20L, height - 5L, height + 100L, Parameters.MinFee),
      Hex.toHexString(sellerContract.hashedPropBytes))
    val nodeBox = LDNodeFixtures.nodeBox(ctx, lotUtxo, 0, tag * 32)
    val book = ZcBook.seeded(height - 1, "00" * 32, Seq(ZcEntry(ZcBoxes.read(nodeBox).get, height - 20)), Seq.empty, cut = false)
    (nodeBox.boxId, book, Map(nodeBox.boxId -> sellerContract))
  }

  private def valueHolding(tx: UnsignedTransaction, nft: ErgoId): Long =
    tx.getOutputs.asScala.find(_.getTokens.asScala.exists(_.getId == nft)).get.getValue

  private def valueUnder(tx: UnsignedTransaction, contract: Contract): Long =
    tx.getOutputs.asScala.filter(_.getErgoTree.bytes.sameElements(contract.ergoTree.bytes)).map(_.getValue).sum

  private def tokensUnder(tx: UnsignedTransaction, contract: Contract, token: ErgoId): Long =
    tx.getOutputs.asScala.filter(_.getErgoTree.bytes.sameElements(contract.ergoTree.bytes))
      .flatMap(_.getTokens.asScala).filter(_.getId == token).map(_.getValue).sum

  /** The settlement op the singleton input ran under. */
  private def opOf(signed: SignedTransaction): Byte =
    signed.getSignedInputs.asScala.map(_.getContextVars.asScala)
      .find(vars => vars.contains(63.toByte) && vars.contains(64.toByte)).get(63.toByte).getValue.asInstanceOf[Byte]

  /**
   * Build `ext` and the same order keeping all it is owed: the second pays no profit, so the gap between
   * them is the profit's split. Returns the built batch, the plain-built twin, the profit and its LP share.
   */
  private def withAndWithoutProfit(build: LD2SettlementBuilder.ExternalOrder => LD2SettlementBuilder.BuiltBatch,
                                   ext: LD2SettlementBuilder.ExternalOrder)
  : (LD2SettlementBuilder.BuiltBatch, LD2SettlementBuilder.BuiltBatch, BigInt, BigInt) = {
    val built = build(ext)
    val owed = if (ext.extY > 0L) built.plan.owedFor(BigInt(ext.extY), sellsX = false)
               else built.plan.owedFor(BigInt(ext.extX), sellsX = true)
    val kept = build(ext.copy(keep = owed.toLong))
    val profit = owed - ext.keep
    (built, kept, profit, profit * LD2Settlement.Params().rebateBps / 10000)
  }

  "An external order's profit" should "pay the V2 leg that moved its LP share and the rollup the rest" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a1" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("b1" * 32), ErgoId.create("b2" * 32), ErgoId.create("b3" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "b4"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "b5")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val auction = flatAuction(child.context, scripts, litId, 4L * erg, erg / 2L, height, "b6")

      val cand = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction)), Set.empty, height, producer.contract).get
      cand.source shouldBe "fee-auction"
      cand.order.keep shouldBe erg / 2L + extFee

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "b7" * 32)
      def build(ext: LD2SettlementBuilder.ExternalOrder) = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard,
        pair, Seq.empty, Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext)).get
      val (built, kept, profit, lpShare) = withAndWithoutProfit(build, cand.order)
      profit shouldBe BigInt(cand.netProfitNanoErg)
      lpShare should be > BigInt(0)
      BigInt(valueHolding(built.tx, hubIds.poolNft) - valueHolding(kept.tx, hubIds.poolNft)) shouldBe lpShare
      BigInt(valueUnder(built.tx, scripts.rollupFeeBox) - valueUnder(kept.tx, scripts.rollupFeeBox)) shouldBe profit - lpShare
      BigInt(valueUnder(kept.tx, producer.contract) - valueUnder(built.tx, producer.contract)) shouldBe profit

      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain(auction.input.id.toString)
    }
  }

  it should "go to the rollup in full when only an ErgoDEX leg moved" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a2" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val dexNft = ErgoId.create("c1" * 32)
      val dex = dexN2T(ctx, litId, 500L * erg, 1000L * erg, dexNft, "c2")
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(dex), height, "c3",
        poolTypes = Some(allVenueTypes(ctx, scripts)))
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val auction = flatAuction(child.context, scripts, litId, 4L * erg, erg / 2L, height, "c4")

      val cand = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction)), Set.empty, height, producer.contract).get
      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "c5" * 32)
      def build(ext: LD2SettlementBuilder.ExternalOrder) = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard,
        pair, Seq.empty, Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext)).get
      val (built, kept, profit, _) = withAndWithoutProfit(build, cand.order)
      built.plan.legs.map(_.entry.kind) shouldBe Seq(LD2Settlement.KindErgoDexN2T)
      profit should be > BigInt(0)
      valueHolding(built.tx, dexNft) shouldBe valueHolding(kept.tx, dexNft)
      BigInt(valueUnder(built.tx, scripts.rollupFeeBox) - valueUnder(kept.tx, scripts.rollupFeeBox)) shouldBe profit

      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
    }
  }

  it should "split by X moved over routed V2 legs beside customer orders, whose routed split still applies" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a3" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val idsA = LD2Scripts.FullRangeIds(ErgoId.create("d1" * 32), ErgoId.create("d2" * 32), ErgoId.create("d3" * 32), None, litId)
      val idsB = LD2Scripts.FullRangeIds(ErgoId.create("d4" * 32), ErgoId.create("d5" * 32), ErgoId.create("d6" * 32), None, litId)
      val poolA = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, idsA, 500L * erg, 1000L * erg, "d7"))
      val poolB = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, idsB, 300L * erg, 600L * erg, "d8", idx = 1))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(poolA, poolB).sortBy(_.idHex), height, "d9")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val trader = lender(ctx)
      val ord = customerOrder(child.context, scripts, trader, Some(litId), None, 40L * erg, height, Vector(idsA.poolNft), "da")
      val auction = flatAuction(child.context, scripts, litId, 4L * erg, erg / 2L, height, "db")

      val cand = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq(ord), Seq.empty,
        LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction)), Set.empty, height, producer.contract).get
      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "dc" * 32)
      def build(ext: LD2SettlementBuilder.ExternalOrder) = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard,
        pair, Seq(ord), Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(ext)).get
      val (built, kept, profit, lpShare) = withAndWithoutProfit(build, cand.order)

      // The customer's routed split is untouched: same plan, same payout.
      built.plan.lpRouted should be > BigInt(0)
      built.plan.legs.count(_.entry.isV2) shouldBe 2
      Seq(built.plan, kept.plan).map(p => (p.lpRouted, p.rollRouted, p.traderRouted, p.owedToYSellers)).distinct should have size 1
      valueUnder(built.tx, contractOf(trader)) shouldBe valueUnder(kept.tx, contractOf(trader))

      val moved = built.plan.legs.map(_.movedX).sum
      val shares = built.plan.legs.map(l => new ErgoId(l.entry.id) -> lpShare * l.movedX / moved).toMap
      shares.values.foreach(_ should be > BigInt(0))
      Seq(idsA.poolNft, idsB.poolNft).foreach { nft =>
        BigInt(valueHolding(built.tx, nft) - valueHolding(kept.tx, nft)) shouldBe shares(nft)
      }
      BigInt(valueUnder(built.tx, scripts.rollupFeeBox) - valueUnder(kept.tx, scripts.rollupFeeBox)) shouldBe
        profit - shares.values.sum

      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (auction.input.id.toString, ord.input.id.toString)
    }
  }

  it should "leave the producer's ERG whole with a V1 LIT/X source, paying the fee in LIT" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a4" * 32)))
    val litId = scripts.protocol.litId
    val tokenX = ErgoId.create("99" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("e1" * 32), ErgoId.create("e2" * 32), ErgoId.create("e3" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "e4"))
      val (cX, cY) = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenX))
      val litIsCanonX = cX.sameElements(litId.getBytes)
      val v2Ids = LD2Scripts.FullRangeIds(ErgoId.create("e5" * 32), ErgoId.create("e6" * 32), ErgoId.create("e7" * 32),
        Some(new ErgoId(cX)), new ErgoId(cY))
      val (v2RealX, v2RealY) = if (litIsCanonX) (100L * erg, 200L * erg) else (200L * erg, 100L * erg)
      val v2LitX = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, v2Ids, v2RealX, v2RealY, "e8"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub, v2LitX).sortBy(_.idHex), height, "e9")

      val t2tContracts = LDT2TContracts(ErgoId.create("61" * 32), ErgoId.create("62" * 32), ErgoId.create("63" * 32))
      val t2tNodeBox = LDNodeFixtures.nodeBox(child.context,
        LDGenesisBuilder.t2tPool(t2tContracts, T2TSeed(litId, tokenX, 50L * erg, 200L * erg)), 0, "ea" * 32)
      val t2tPool = LithosDexT2TArbPool(t2tNodeBox.toInputUTXO(child.context), t2tContracts)
      val cand = LD2ExternalOrders.best(child.context, scripts, state, (cX, cY), Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(v1T2T = Vector(t2tPool -> t2tNodeBox)), Set.empty, height, producer.contract).get
      cand.source shouldBe "v1-lit-t2t"

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "eb" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, (cX, cY), Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(cand.order)).get
      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.get(0).getId.toString shouldBe t2tNodeBox.boxId

      // The producer pays the 0.022 ERG fee (0.012 to the rollup, 0.010 to its LD2_BuyLit box) and keeps LIT worth it.
      val (refY, refX) = LD2Settlement.litPrice(state.singleton.params, state.entries, litId.getBytes).get
      val ergSpent = prodIn.value - valueUnder(built.tx, producer.contract)
      ergSpent shouldBe extFee
      val litKept = tokensUnder(built.tx, producer.contract, litId)
      litKept shouldBe ((BigInt(extFee) * refY + refX - 1) / refX).toLong
      (BigInt(litKept) * refX / refY) should be >= BigInt(ergSpent - 1L)
      // The rest of the LIT profit goes half to the V2 LIT/X leg, half to a LIT fee auction.
      tokensUnder(built.tx, scripts.feeAuction, litId) should be > 0L
    }
  }

  "External order admission" should "refuse a source whose profit does not cover the fee and bundle two that together do" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a5" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("f1" * 32), ErgoId.create("f2" * 32), ErgoId.create("f3" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "f4"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "f5")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))

      // Each source alone earns 0.6 of the fee before it; together about 1.2.
      val unit = erg
      val owedAlone = hub.previewSwap(unit, sellsX = false).get._1
      val price = owedAlone - extFee * 6L / 10L
      val auction = flatAuction(child.context, scripts, litId, unit, price, height, "f6")
      val (lotId, book, sellers) = flatLot(child.context, lender(ctx), litId, unit, price, height, "f7")
      def best(snap: LD2ExternalOrders.Snapshot) =
        LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty, snap, Set.empty, height, producer.contract)

      best(LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction))) shouldBe None
      best(LD2ExternalOrders.Snapshot(zcBook = Some(book), zcScripts = sellers)) shouldBe None
      val dearer = flatAuction(child.context, scripts, litId, unit, owedAlone - extFee * 12L / 10L, height, "f8")
      best(LD2ExternalOrders.Snapshot(feeAuctions = Vector(dearer))) shouldBe defined

      val cand = best(LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction), zcBook = Some(book), zcScripts = sellers)).get
      cand.source shouldBe "fee-auction+sigmafi-lot"
      cand.spentBoxIds shouldBe Set(auction.input.id.toString, lotId)
      cand.order.extY shouldBe 2L * unit
      cand.order.keep shouldBe 2L * price + extFee

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "f9" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(cand.order)).get
      val profit = built.plan.owedFor(BigInt(2L * unit), sellsX = false) - cand.order.keep
      profit shouldBe BigInt(cand.netProfitNanoErg)
      profit should (be > BigInt(0) and be < BigInt(extFee * 6L / 10L))
      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain allOf (auction.input.id.toString, lotId)
    }
  }

  it should "bundle a slot-0 SigmaUSD mint with a fee auction, the bank leading" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a6" * 32)))
    val doc = {
      val s = Source.fromResource("arb/sigmausd-bank.json")
      try new JsonParser().parse(s.mkString).getAsJsonObject finally s.close()
    }
    val bankBox = NodeCodecs.box(doc.getAsJsonObject("bank"))
    val oracleBox = NodeCodecs.box(doc.getAsJsonObject("oracle"))
    val side = SigmaUsdArbPool.read(bankBox, oracleBox).find(_.marginal(xIn = true) > 0.0).get
    val coinId = ErgoId.create(side.y.tokenId.get)

    withHeight(node, 1949999) { ctx =>
      val height = ctx.getHeight + 1
      // A V2 pool paying twice the bank's mint price for the coin.
      val poolCoins = math.max(1000L, (500.0 * erg.toDouble * side.marginal(xIn = true) / 2.0).toLong)
      val poolIds = LD2Scripts.FullRangeIds(ErgoId.create("b1" * 32), ErgoId.create("b2" * 32),
        ErgoId.create("b3" * 32), None, coinId)
      val v2Pool = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, poolIds, 500L * erg, poolCoins, "aa"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(v2Pool), height, "ab")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(coinId))
      val coins = math.max(1L, poolCoins / 1000L)
      val owedAlone = v2Pool.previewSwap(coins, sellsX = false).get._1
      val auction = flatAuction(child.context, scripts, coinId, coins, owedAlone / 4L, height, "ac")

      val snap = LD2ExternalOrders.Snapshot(feeAuctions = Vector(auction), sigmaUsd = Vector(side -> bankBox))
      val cand = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
        snap, Set.empty, height, producer.contract).get
      cand.source shouldBe "sigmausd-mint+fee-auction"
      cand.spentBoxIds shouldBe Set(bankBox.boxId, auction.input.id.toString)
      cand.order.headInputs shouldBe true
      cand.order.prependDataInputs should have size 1

      val prodIn = inputAt(UTXO(producer.contract, 20L * erg), child.context, 0, "ad" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(cand.order)).get
      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.get(0).getId.toString shouldBe bankBox.boxId
      signed.getSignedInputs.asScala.map(_.getId.toString) should contain(auction.input.id.toString)
    }
  }

  it should "cap a bundle at MaxSourcesPerOrder, measuring bytes and cost per source" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a8" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("c9" * 32), ErgoId.create("ca" * 32), ErgoId.create("cb" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "cc"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "cd")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))

      // Five SigmaFi lots of 1 LIT, each clearing twice the fee alone, the first the cheapest.
      val owedAlone = hub.previewSwap(erg, sellsX = false).get._1
      val lots = (0 until 5).map(i => flatLot(child.context, lender(ctx), litId, erg,
        owedAlone - 2L * extFee - i * Parameters.MinFee, height, f"d$i%x"))
      def snapOf(n: Int) = {
        val take = lots.take(n)
        val book = ZcBook.seeded(height - 1, "00" * 32, take.flatMap(_._2.boxes.values.toSeq), Seq.empty, cut = false)
        LD2ExternalOrders.Snapshot(zcBook = Some(book), zcScripts = take.map(_._3).reduce(_ ++ _))
      }
      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "ce" * 32)
      val measured = (1 to 5).map { n =>
        val cand = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
          snapOf(n), Set.empty, height, producer.contract).get
        val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq.empty,
          Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(cand.order)).get
        val signed = producer.sign(built.tx)
        val bytes = CandidateTx.signedSize(signed).toLong
        val cost = signed.getCost.toLong
        println(f"[MEASURE] external order, $n%d lots offered: sources=${cand.spentBoxIds.size}%d | bytes=$bytes%6d | cost=$cost%7d")
        (cand.spentBoxIds.size, bytes, cost)
      }
      measured.map(_._1) shouldBe Seq(1, 2, 3, 4, 4)
      measured.map(_._1).max shouldBe LD2ExternalOrders.MaxSourcesPerOrder
      // Each further lot adds about 120 bytes and 2,900 cost to a ~15 KB, ~53,000-cost batch, and four stay
      // inside a tenth of the block on both dimensions.
      val (_, bytes1, cost1) = measured.head
      val (_, bytes4, cost4) = measured(3)
      (bytes4 - bytes1) / 3L should be < 200L
      (cost4 - cost1) / 3L should be < 4000L
      val limits = child.context.getDataSource.getParameters
      bytes4 should be < limits.getMaxBlockSize.toLong / 10L
      cost4 should be < limits.getMaxBlockCost.toLong / 10L
    }
  }

  it should "leave a second slot-0 source out of the bundle" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a7" * 32)))
    val litId = scripts.protocol.litId
    val tokenX = ErgoId.create("99" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("b8" * 32), ErgoId.create("b9" * 32), ErgoId.create("ba" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "bb"))
      val (cX, cY) = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenX))
      val litIsCanonX = cX.sameElements(litId.getBytes)
      val v2Ids = LD2Scripts.FullRangeIds(ErgoId.create("bc" * 32), ErgoId.create("bd" * 32), ErgoId.create("be" * 32),
        Some(new ErgoId(cX)), new ErgoId(cY))
      val (v2RealX, v2RealY) = if (litIsCanonX) (100L * erg, 200L * erg) else (200L * erg, 100L * erg)
      val v2LitX = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, v2Ids, v2RealX, v2RealY, "bf"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub, v2LitX).sortBy(_.idHex), height, "c0")

      def v1(ids: Seq[String], lit: Long, x: Long, tag: String) = {
        val contracts = LDT2TContracts(ErgoId.create(ids(0) * 32), ErgoId.create(ids(1) * 32), ErgoId.create(ids(2) * 32))
        val box = LDNodeFixtures.nodeBox(child.context, LDGenesisBuilder.t2tPool(contracts, T2TSeed(litId, tokenX, lit, x)), 0, tag * 32)
        LithosDexT2TArbPool(box.toInputUTXO(child.context), contracts) -> box
      }
      val first = v1(Seq("64", "65", "66"), 50L * erg, 200L * erg, "c6")
      val second = v1(Seq("67", "68", "69"), 60L * erg, 220L * erg, "c7")
      def best(pools: Vector[(LithosDexT2TArbPool, NodeBox)]) = LD2ExternalOrders.best(child.context, scripts, state, (cX, cY),
        Seq.empty, Seq.empty, LD2ExternalOrders.Snapshot(v1T2T = pools), Set.empty, height, producer.contract)
      best(Vector(first)) shouldBe defined
      best(Vector(second)) shouldBe defined

      val cand = best(Vector(first, second)).get
      cand.source shouldBe "v1-lit-t2t"
      cand.spentBoxIds should have size 1
      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "c8" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, (cX, cY), Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(cand.order)).get
      val signed = producer.sign(built.tx)
      opOf(signed) shouldBe LD2Scripts.SubOpPlain
      signed.getSignedInputs.get(0).getId.toString shouldBe cand.spentBoxIds.head
    }
  }

  // ── 2. In-candidate & mempool fee auction buyers ──────────────────────────────────────────────

  "LD2FeeCollection.buildMerge" should "carry a lone confirmed fee box into the block's Holding" in {
    val (node, api, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("77" * 32)))
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      def merged(fees: Vector[InputUTXO]) = LD2FeeCollection.buildMerge(ctx, producer, genesis, cfgIn, scripts.rollupFeeBox,
        fees, Seq.empty, CandidateBudget(262144L, 2000000L), 10.seconds.fromNow)

      val lone = inputAt(LD2RollupFees.output(scripts.rollupFeeBox, 7543804L), ctx, 0, "d9" * 32)
      val bundle = merged(Vector(lone)).get
      bundle.members.map(_.kind) shouldBe Vector(LD2FeeCollection.Kind)
      bundle.members.head.inputIds shouldBe Set(lone.id.toString)
      bundle.capital.map(_.box.value) shouldBe Vector(lone.value)

      val capital = CandidateCapital(height, bundle.capital.toVector)
      val topUp = CandidateTopUp.build(ctx, producer, genesis, capital, height).get
      topUp.inputIds should contain(bundle.capital.head.box.id.toString)

      merged(Vector.empty) shouldBe None
    }
  }

  "LD2FeeCollection.buildAuctionResales" should "buy and resell sub-batch fee auctions through a V1 ERG pool with zero wallet capital" in {
    val (node, api, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("77" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))

      val v1Contracts = LDContracts(node.getNetwork)
      val v1Utxo = LDGenesisBuilder.n2tPool(v1Contracts, N2TSeed(litId, 100L * erg, 200L * erg))
      val v1NodeBox = LDNodeFixtures.nodeBox(ctx, v1Utxo, 0, "d6" * 32)
      val v1Pool = LithosDexArbPool(v1NodeBox.toInputUTXO(ctx), v1Contracts)

      // Two small auctions holding 0.02 LIT each (~0.01 ERG value each, below V2's 0.022 ERG external fee),
      // discounted to ~0.0025 ERG each -> combined resale nets ~0.015 ERG profit!
      val a1 = inputAt(LD2FeeAuctions.output(scripts, Token(litId, 20000000L), Seq(10000000L, height - 30L, 15L, 4L), Parameters.MinFee), ctx, 0, "d7" * 32)
      val a2 = inputAt(LD2FeeAuctions.output(scripts, Token(litId, 20000000L), Seq(10000000L, height - 30L, 15L, 4L), Parameters.MinFee), ctx, 1, "d8" * 32)

      val bundleOpt = LD2FeeCollection.buildAuctionResales(ctx, producer, genesis, cfgIn, scripts,
        Vector(a1, a2), Vector(v1Pool -> v1NodeBox), producer.contract, Seq.empty, slots = 2,
        CandidateBudget(262144L, 2000000L), 10.seconds.fromNow)
      bundleOpt shouldBe defined
      val bundle = bundleOpt.get
      bundle.members should have size 1
      bundle.members.head.kind shouldBe LD2FeeCollection.ResaleKind
      bundle.members.head.inputIds shouldBe Set(v1NodeBox.boxId, a1.id.toString, a2.id.toString)
      bundle.capital.exists(_.origin.isInstanceOf[CapitalOrigin.RollupFee]) shouldBe true
      bundle.capital.exists(_.origin == CapitalOrigin.Arbitrage) shouldBe true
    }
  }

  "LD2AuctionMempoolArb" should "plan, sign, and verify single-tx broadcasts through V1 and V2 public pools and enforce return floor" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("78" * 32)))
    val litId = scripts.protocol.litId
    val cfg = LD2AuctionBuyerConfig.Default.copy(enabled = true, minProfitNanoErg = Parameters.MinFee, minReturnPercent = 10)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val v1Contracts = LDContracts(node.getNetwork)
      val v1NodeBox = LDNodeFixtures.nodeBox(ctx, LDGenesisBuilder.n2tPool(v1Contracts, N2TSeed(litId, 100L * erg, 200L * erg)), 0, "d9" * 32)
      val v1Pool = LithosDexArbPool(v1NodeBox.toInputUTXO(ctx), v1Contracts)

      val aucBox = inputAt(LD2FeeAuctions.output(scripts, Token(litId, 400000000L), Seq(100000000L, height - 30L, 15L, 4L), Parameters.MinFee), ctx, 0, "da" * 32)
      val auction = LD2FeeAuctions.parse(aucBox, scripts).get

      val plan = LD2AuctionMempoolArb.best(Seq(auction), Map(v1Pool.nft -> v1Pool), Map(v1Pool.nft -> v1NodeBox), height, cfg, Set.empty).get
      val other = LD2FeeAuctions.parse(inputAt(aucBox.toUTXO, ctx, 0, "ea" * 32), scripts).get
      def group(excluded: Set[String]) = LD2AuctionMempoolArb.best(Seq(auction, other),
        Map(v1Pool.nft -> v1Pool), Map(v1Pool.nft -> v1NodeBox), height, cfg, excluded).get
      group(Set.empty).auctionIds.toSet shouldBe Set(aucBox.id.toString, other.input.id.toString)
      group(Set(other.input.id.toString)).auctionIds shouldBe plan.auctionIds
      plan.net should be > Parameters.MinFee
      val signed = LD2AuctionMempoolArb.sign(ctx, producer, scripts, plan, v1NodeBox.toInputUTXO(ctx), Seq.empty, cfg)
      LD2AuctionMempoolArb.checked(signed, plan, scripts, Seq.empty, producer.contract, cfg).isRight shouldBe true

      // Impossibly high return threshold refuses the same auction cleanly.
      val strict = cfg.copy(minReturnPercent = 9999)
      LD2AuctionMempoolArb.best(Seq(auction), Map(v1Pool.nft -> v1Pool), Map(v1Pool.nft -> v1NodeBox), height, strict, Set.empty) shouldBe None

      // Also resells through a V2 full-range pool via Op 0 + LD2PublicGate!
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("59" * 32), ErgoId.create("5a" * 32),
        ErgoId.create("5b" * 32), None, litId)
      val v2Hub = makeFullRange(ctx, scripts, hubIds, 100L * erg, 200L * erg, "db")
      val v2NodeBox = LDNodeFixtures.nodeBox(ctx, v2Hub.input.toUTXO, 0, "db" * 32)
      val v2HubFresh = LD2Swaps.fullRange(v2NodeBox.toInputUTXO(ctx), scripts).get
      val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(scripts.protocol.settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "dc" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(producer.contract.hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
        ctx, 0, "dd" * 32)
      val gate = LD2PublicGate(emIn, singIn, Vector.empty)
      val v2ArbPool = LithosDexV2ArbPool(v2HubFresh, gate, height)

      val v2Plan = LD2AuctionMempoolArb.best(Seq(auction), Map(v2ArbPool.nft -> v2ArbPool), Map(v2ArbPool.nft -> v2NodeBox), height, cfg, Set.empty).get
      val v2Signed = LD2AuctionMempoolArb.sign(ctx, producer, scripts, v2Plan, v2NodeBox.toInputUTXO(ctx), Seq.empty, cfg)
      LD2AuctionMempoolArb.checked(v2Signed, v2Plan, scripts, Seq.empty, producer.contract, cfg).isRight shouldBe true
    }
  }

  "PublicRetryBackoff" should "back off one route, admit new inputs or a smaller group and evict oldest failures" in {
    var now = 0L
    val cache = new transactions.batching.PublicRetryBackoff(2, 120000L, () => now)
    cache.failed("a/b/pool/gate")
    now += 10.seconds.toNanos
    cache.blocked("a/b/pool/gate") shouldBe true
    cache.blocked("a/b/successor/gate") shouldBe false
    cache.blocked("a/pool/gate") shouldBe false
    cache.blocked("a/b/pool/replacement") shouldBe false
    cache.failed("other")
    cache.failed("latest")
    cache.blocked("a/b/pool/gate") shouldBe false
    now += 120.seconds.toNanos
    cache.blocked("latest") shouldBe false
  }

  // ── 3. Public fallback executor ───────────────────────────────────────────────────────────────

  "LD2FallbackExecutor" should "plan and sign a multi-pool routed fallback with zero wallet capital and enforce gates" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("79" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("5c" * 32), ErgoId.create("5d" * 32),
        ErgoId.create("5e" * 32), None, litId)
      val hub = makeFullRange(ctx, scripts, hubIds, 100L * erg, 200L * erg, "e8")
      val clId = ErgoId.create("5f" * 32)
      val clBox = UTXO(scripts.cl.guard, 30L * erg + rent, Seq(Token(clId, 2L), Token(litId, 60L * erg)),
        Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(90L * erg).bigInteger), ErgoValue.of(BigInt(180L * erg).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, litId.getBytes))))
      val cl = LD2Swaps.position(inputAt(clBox, ctx, 0, "e9" * 32), scripts, clId).get

      val trader = lender(ctx)
      val publicTerms = LD2Orders.Terms(None, Some(litId), 6L * erg, 1L, 500L, 0L, 3000000L,
        fallbackHeight = height, expiryHeight = height + 100, venues = Vector(hubIds.poolNft, clId))
      val ord = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, publicTerms),
        ctx, 0, "ea" * 32), scripts).get

      val planned = LD2FallbackExecutor.plan(ord, Vector(hub, cl), height, minRevenueNanoErg = Parameters.MinFee).get
      planned.legs.size shouldBe 2
      planned.rewardNanoErg shouldBe 2000000L

      val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(scripts.protocol.settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "eb" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(producer.contract.hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
        ctx, 0, "ec" * 32)
      val gate = LD2PublicGate(emIn, singIn, Vector.empty)

      // The executor is also a live lender. Only the block's miner key belongs in the gate.
      val restricted = LD2CandidateContext.upcoming(ctx, producer.p2pk.getPublicKeyGE)
      val blocked = LD2Orders.publicFallbackRouted(restricted, ord, planned.legs, planned.xIn,
        gate, Seq.empty, producer.p2pk).get
      intercept[sigma.exceptions.InterpreterException](producer.sign(blocked))
      val signed = LD2FallbackExecutor.sign(ctx, producer, planned, gate, Seq.empty).get
      signed.getId shouldBe blocked.getId
      signed.getSignedInputs should have size 3 // hub + CL + order, ZERO wallet inputs!
      signed.getOutputsToSpend.asScala.exists(o =>
        InputUTXO(o).contract == producer.contract && o.getValue == 2000000L) shouldBe true

      // Height & revenue gating
      LD2FallbackExecutor.plan(ord, Vector(hub, cl), height - 1, Parameters.MinFee) shouldBe None
      LD2FallbackExecutor.plan(ord, Vector(hub, cl), height + 100, Parameters.MinFee) shouldBe None
      LD2FallbackExecutor.plan(ord, Vector(hub, cl), height, 3000000L) shouldBe None

      def protectedOrder(fallback: Int): LD2Orders.Order = {
        val terms = publicTerms.copy(lithosExecFeeErg = LD2Settlement.Params().minLithosFeeErg,
          fallbackHeight = fallback)
        LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean,
          terms), ctx, 0, "ed" * 32), scripts).get
      }
      LD2FallbackExecutor.plan(protectedOrder(0), Vector(hub, cl), height, Parameters.MinFee) shouldBe None
      val eligible = LD2FallbackExecutor.plan(protectedOrder(height), Vector(hub, cl), height, Parameters.MinFee).get
      val filled = LD2FallbackExecutor.sign(ctx, producer, eligible, gate, Seq.empty).get
      filled.getOutputsToSpend.get(2).getValue shouldBe
        eligible.order.input.value - publicTerms.amountIn - publicTerms.publicExecFeeErg
    }
  }

  // ── 4. API-level LD2Execution tests (placeOrder, order-backed swap, createPool, advanceCreations) ─

  "Protected routing" should "quote and sign with competitive CL without pinning it to the order" in {
    val (node, api, producer) = FakeNodeContext(numAddresses = 1)
    val lit = LFSMHelpers.getLitId(node.getNetwork)
    val ids = LD2Scripts.FullRangeIds(ErgoId.create("64" * 32), ErgoId.create("65" * 32),
      ErgoId.create("66" * 32), None, lit)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "batching.arb.lithosdexV2.settlementNft" -> ("7a" * 32),
      "batching.arb.lithosdexV2.poolNft" -> ids.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> ids.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> ids.provisionToken.toString))
    val scripts = LD2ArbSource.configuredScripts(config, node.getNetwork).get
    val index = mock[LDPoolIndex]
    val exec = new LD2Execution(node, index, config, system, system.deadLetters)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hub = makeFullRange(ctx, scripts, ids, 5813390049049L, 99284021975752L, "a1")
      val id = ErgoId.create("54" * 32)
      val box = UTXO(scripts.cl.guard, 500L * erg + rent, Seq(Token(id, 2L), Token(lit, 8971683322224L)),
        Seq(longs(9500L, 9970L, 15L, LDHelpers.MIN_RENT, 0L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(20257080739768L).bigInteger), ErgoValue.of(BigInt(345528262996821L).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, lit.getBytes))))
      val cl = LD2Swaps.position(inputAt(box, ctx, 0, "a2" * 32), scripts, id).get
      val venues = Vector(hub, cl).map(LD2SettlementBuilder.V2Venue(_))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, venues, height, "a3")
      when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(state.singleton)))
      when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(Some(hub)))
      when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
      when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector(cl) -> false))
      when(api.unspentBoxesByErgoTree(any[String], any[Paging], any[SortDirection], any[MempoolOptions]))
        .thenReturn(Success(Seq.empty[IndexedBox]))
      val req = Json.obj("tokenIn" -> "ERG", "amountIn" -> (10L * erg).toString, "minOutput" -> "1", "feeTier" -> "lit")
      val q = exec.checkOrder(req)
      val expected = cl.quote(10L * erg, xIn = true, settle = true).get.amountOut
      (q \ "amountOut").as[String] shouldBe expected.toString
      (q \ "venues").as[Vector[String]] shouldBe Vector(ids.poolNft.toString)
      (q \ "legs" \ 0 \ "kind").as[String] shouldBe "CL"
      val chain = exec.placeChain(req, send = false)
      (chain \ "mode").as[String] shouldBe "direct-only"
      (chain \ "direct" \ "expectedOut").as[String] shouldBe expected.toString
      (chain \ "direct" \ "venues") shouldBe (q \ "venues")
      an[LithosUnprocessable] should be thrownBy exec.checkOrder(req ++ Json.obj("venues" -> Vector(ids.poolNft.toString)))
      val reverse = exec.checkOrder(req ++ Json.obj("tokenIn" -> lit.toString, "tokenOut" -> "ERG",
        "amountIn" -> (1700L * erg).toString))
      (reverse \ "amountOut").as[String].toLong should be > 0L
      val clOnly = Vector(venues.last.entry)
      val tooMuch = venues.last.maxInput(sellsX = true) + 1L
      LD2ChainPlanner.quoteDirect(state.singleton.params, clOnly, Vector(venues.last), None, Some(lit), tooMuch) shouldBe None
      LD2ChainPlanner.quoteDirect(state.singleton.params, clOnly, Vector.empty, None, Some(lit), erg).isDefined shouldBe true
      val fee = LD2Settlement.litFeeQuote(state.singleton.params, state.entries, lit.getBytes, 400L).get
      (q \ "lithosExecFeeLit").as[String] shouldBe fee.toString
      (exec.status() \ "litTierQuoteLit").as[String] shouldBe fee.toString
      val stream = exec.placeStream(req ++ Json.obj("chunks" -> 2, "amountIn" -> (20L * erg).toString), send = false)
      (stream \ "estimatedChunkOut").as[String] shouldBe expected.toString
      (stream \ "estimatedTotalOut").as[String] shouldBe (2L * expected).toString
      // At once, the stream pays for its own price impact
      val atOnce = (exec.checkOrder(req ++ Json.obj("amountIn" -> (20L * erg).toString)) \ "amountOut").as[String]
      (stream \ "estimatedOutAtOnce").as[String] shouldBe atOnce
      atOnce.toLong should be < 2L * expected
      val single = exec.placeStream(req ++ Json.obj("chunks" -> 1), send = false)
      (single \ "estimatedOutAtOnce").as[String] shouldBe expected.toString

      // 24 chunks taken one after another from pools nobody refills come to what selling at once quotes
      val chunk  = 20L * erg
      val walked = (1 to 24).foldLeft((venues: Vector[LD2SettlementBuilder.Venue], 0L)) { case ((now, sum), _) =>
        val (out, legs) = LD2ChainPlanner.directLegs(state.singleton.params, now.map(_.entry), now, None, Some(lit), chunk).get
        (now.map(v => legs.find(_.venue.idHex == v.idHex).filter(_.amountIn > 0L)
          .fold(v)(l => v.afterSwap(l.amountIn, sellsX = true).get)), sum + out)
      }._2
      val long = exec.placeStream(req ++ Json.obj("chunks" -> 24, "amountIn" -> (24L * chunk).toString), send = false)
      val longAtOnce = (long \ "estimatedOutAtOnce").as[String].toLong
      longAtOnce shouldBe walked +- walked / 200L
      longAtOnce should be < (long \ "estimatedTotalOut").as[String].toLong * 99L / 100L

      // Chunks of a few raw units each round down, so the stream never quotes more at once than chunk by chunk
      val dust = exec.placeStream(req ++ Json.obj("tokenIn" -> lit.toString, "tokenOut" -> "ERG", "chunks" -> 24,
        "amountIn" -> (24L * 35L).toString, "minOutput" -> (24L * Parameters.MinFee).toString), send = false)
      (dust \ "estimatedOutAtOnce").as[String] shouldBe (dust \ "estimatedTotalOut").as[String]

      // A position that can fill each chunk but not the whole amount leaves the figure out
      val most = venues.last.maxInput(sellsX = true)
      when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(None))
      val tooLong = exec.placeStream(req ++ Json.obj("chunks" -> 4, "amountIn" -> (2L * most).toString,
        "venues" -> Vector(id.toString)), send = false)
      (tooLong \ "estimatedChunkOut").as[String].toLong should be > 0L
      (tooLong \ "estimatedOutAtOnce").toOption shouldBe Some(JsNull)
      when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(Some(hub)))
      (exec.placeLimit(req, send = false) \ "estimatedOut").as[String] shouldBe expected.toString
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(lit))
      val hubOut = hub.quote(10L * erg, xIn = true, settle = true).get.amountOut
      val references = (q \ "venues").as[Vector[String]].map(ErgoId.create)
      val order = customerOrder(child.context, scripts, lender(ctx), None, Some(lit), 10L * erg, height,
        references, "a4", hubOut)
      val funding = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "a5" * 32)
      val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq(order),
        Seq(funding), producer.p2pk, height, preHeader = Some(child.preHeader)).get
      built.plan.traderRouted shouldBe BigInt(expected)
      producer.sign(built.tx).getSignedInputs.asScala.map(_.getId.toString) should contain (cl.input.id.toString)

      // The same order can still clear if the position disappears and the hub meets its minimum.
      when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
      (exec.checkOrder(req) \ "amountOut").as[String] shouldBe hubOut.toString
      val (nextGuard, withoutCL, next) = makeGuardAndState(ctx, scripts, producer, venues.take(1), height, "a6")
      val rerouted = LD2SettlementBuilder.buildBatch(next.context, scripts, withoutCL, nextGuard, pair, Seq(order),
        Seq(funding), producer.p2pk, height, preHeader = Some(next.preHeader)).get
      rerouted.plan.traderRouted shouldBe BigInt(hubOut)
      producer.sign(rerouted.tx).getSignedInputs.asScala.map(_.getId.toString) should contain (hub.input.id.toString)

      // A CL position out of the hub's band: the quote is what the order gets once the block's arb has run.
      val farBox = UTXO(scripts.cl.guard, 500L * erg + rent, Seq(Token(id, 2L), Token(lit, 8971683322224L)),
        Seq(longs(9500L, 9970L, 15L, LDHelpers.MIN_RENT, 0L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(20257080739768L).bigInteger), ErgoValue.of(BigInt(338528262996821L).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, lit.getBytes))))
      val far = LD2Swaps.position(inputAt(farBox, ctx, 0, "a7" * 32), scripts, id).get
      when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector(far) -> false))
      val farVenues = Vector(hub, far).map(LD2SettlementBuilder.V2Venue(_))
      val (farGuard, opening, farChild) = makeGuardAndState(ctx, scripts, producer, farVenues, height, "a8")
      val arb = LD2SettlementBuilder.planArbitrage(opening.singleton.params, farVenues.map(_.entry), farVenues).get
      val arbFunding = inputAt(UTXO(producer.contract, 5L * erg), farChild.context, 0, "a9" * 32)
      val arbBatch = LD2SettlementBuilder.buildBatch(farChild.context, scripts, opening, farGuard, pair, Seq.empty,
        Seq(arbFunding), producer.p2pk, height, explicitLegs = Some(arb), preHeader = Some(farChild.preHeader)).get
      val afterArb = opening.advance(producer.sign(arbBatch.tx), scripts, arbBatch.updatedEntries, arbBatch.directionsAfter).get
      for ((amount, tag) <- Seq((10L * erg, "b1"), (1700L * erg, "b2"))) withClue(s"selling $amount raw LIT: ") {
        val sell   = Json.obj("tokenIn" -> lit.toString, "tokenOut" -> "ERG", "amountIn" -> amount.toString)
        val quoted = (exec.checkOrder(sell) \ "amountOut").as[String].toLong
        (exec.placeStream(sell ++ Json.obj("chunks" -> 1, "minOutput" -> Parameters.MinFee.toString), send = false) \
          "estimatedChunkOut").as[String].toLong shouldBe quoted
        (exec.placeChain(sell ++ Json.obj("minOutput" -> "1"), send = false) \ "direct" \ "expectedOut").as[String].toLong shouldBe quoted
        val sellOrder = customerOrder(farChild.context, scripts, lender(ctx), Some(lit), None, amount, height, references, tag)
        val filled = LD2SettlementBuilder.buildBatch(farChild.context, scripts, afterArb, farGuard, pair, Seq(sellOrder),
          Seq(funding), producer.p2pk, height, preHeader = Some(farChild.preHeader)).get
        producer.sign(filled.tx)
        // The arb's LP rebate compounds into the pools, which the quote leaves out
        filled.plan.traderRouted.toLong shouldBe quoted +- math.max(2L, quoted / 100000L)
      }
    }
  }

  it should "compare the split with V1 alone and refine the three-pool allocation" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("71" * 32)))
    val lit = scripts.protocol.litId
    node.getClient.execute { ctx =>
      def route(x: Long, y: Long, vx: Long, vy: Long, amount: Long) = {
        val pools = Vector(("21", "22", "23"), ("31", "32", "33")).map { case (a, b, c) =>
          val ids = LD2Scripts.FullRangeIds(ErgoId.create(a * 32), ErgoId.create(b * 32), ErgoId.create(c * 32), None, lit)
          LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, ids, x, y, a))
        }
        val v1Box = LDGenesisBuilder.n2tPool(LDContracts(node.getNetwork), N2TSeed(lit, vx, vy))
        val v1 = LD2SettlementBuilder.V1HubVenue.parse(inputAt(v1Box, ctx, 0, "fb" * 32), lit).get
        val live = pools :+ v1
        val params = LD2Settlement.Params()
        val entries = live.map(_.entry)
        val plan = LD2ChainPlanner.directLegs(params, entries, live, None, Some(lit), amount).get
        LD2SettlementBuilder.noGap(params, entries, plan._2) shouldBe true
        val height = ctx.getHeight + 1
        val types = scripts.poolTypes ++ Vector.fill(2)(Array.fill[Byte](32)(0)) :+ v1.input.contract.hashedPropBytes
        val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, live, height, "b3", Some(types))
        val order = customerOrder(child.context, scripts, lender(ctx), None, Some(lit), amount, height,
          entries.map(e => new ErgoId(e.id)), "b4", plan._1)
        val funding = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "b5" * 32)
        val built = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard,
          LD2SettlementBuilder.canonicalPair(None, Some(lit)), Seq(order), Seq(funding), producer.p2pk, height,
          preHeader = Some(child.preHeader)).get
        producer.sign(built.tx)
        plan
      }
      val small = route(5813385369680L, 99284101652515L, 49202489216051L, 839042149201341L, 49000000L)
      small._1 shouldBe 833082772L
      small._2.map(_.amountIn) shouldBe Vector(48999999L, 1L)
      val large = route(5771453587448L, 99996557549071L, 48996288587143L, 842557305363816L, 100L * erg)
      large._1 shouldBe 1713652232842L
      large._2.map(_.amountIn).sum shouldBe 100L * erg
    }
  }

  "LD2Execution" should "validate placeOrder tiers, default public swaps to orders, and pre-sign 5-tx pool creation" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val settlementNft = ErgoId.create("7a" * 32)
    val litId = LFSMHelpers.getLitId(node.getNetwork)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("64" * 32), ErgoId.create("65" * 32),
      ErgoId.create("66" * 32), None, litId)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, node.getNetwork).get

    val (hubPool, singBox, fundBox) = node.getClient.execute { ctx =>
      val h = makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "f7")
      val s = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "f8" * 32)
      val f = inputAt(UTXO(wallet.contract, 200L * erg, Seq(Token(litId, 500L * erg))), ctx, 0, "f9" * 32)
      (h, s, f)
    }

    val index = mock[LDPoolIndex]
    val liveSingleton = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds]))
      .thenReturn(Success(Some(hubPool)))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(index.v2Positions(any[BlockchainContext], any[LD2Scripts.Compiled]))
      .thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))

    val sentTxs = scala.collection.mutable.ArrayBuffer.empty[String]
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(123413).copy(bestFullHeaderId = Some("00" * 32))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      val body = inv.getArgument[String](0)
      val id = NodeCodecs.transaction(new JsonParser().parse(body).getAsJsonObject).id
      sentTxs += body
      Success(id)
    }

    val engineProbe = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case s: SelectInputs => sender() ! WalletInputs(Seq(fundBox), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case CompleteMempool.Refresh | CompleteMempool.Latest =>
          sender() ! CompleteMempool.Observation(
            revision = 1L,
            snapshot = Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())),
            failure = None
          )
        case _ => ()
      }
    }))

    val exec = new LD2Execution(node, index, config, system, engineProbe)
    val tip = node.getClient.execute(_.getHeight) + 1

    // 1. placeOrder: ERG tier, LIT tier, normal public order, bad fee 400, missing singleton 503
    val ergTier = exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> true, "feeTier" -> "erg", "expiryHeight" -> (tip + 50)
    ))
    (ergTier \ "outcome").as[String] shouldBe "accepted"
    (ergTier \ "lithosExecFeeErg").as[String] shouldBe LD2Settlement.Params().minLithosFeeErg.toString
    (ergTier \ "lithosExecFeeLit").as[String] shouldBe "0"

    val litTier = exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> true, "feeTier" -> "lit", "expiryHeight" -> (tip + 50)
    ))
    (litTier \ "outcome").as[String] shouldBe "accepted"
    (litTier \ "lithosExecFeeErg").as[String] shouldBe LD2Settlement.Params().minLitTierErg.toString
    (litTier \ "lithosExecFeeLit").as[String].toLong should be > 0L

    val publicOrd = exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> false, "expiryHeight" -> (tip + 50)
    ))
    (publicOrd \ "outcome").as[String] shouldBe "accepted"
    (publicOrd \ "lithosExecFeeErg").as[String] shouldBe "0"
    (publicOrd \ "orderBoxId").asOpt[String] shouldBe defined

    a[LithosBadRequest] should be thrownBy exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> true, "feeTier" -> "erg", "lithosExecFeeErg" -> "1000000", "expiryHeight" -> (tip + 50)
    ))

    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(None))
    a[LithosUnavailable] should be thrownBy exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> true, "feeTier" -> "erg", "expiryHeight" -> (tip + 50)
    ))
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))

    // 2. Order-backed public swap default on POST /dex/v2/swap
    val swapRes = exec.swap(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> erg.toString, "minOutput" -> "1"
    ), send = true)
    (swapRes \ "mode").as[String] shouldBe "order"
    (swapRes \ "outcome").as[String] shouldBe "accepted"
    (swapRes \ "orderBoxId").asOpt[String] shouldBe defined

    // 3. Full-range creation quote, acknowledgeLocked guard, 5-tx pre-signed execution, and advanceCreations
    val createQuote = exec.createPool(Json.obj(
      "tokenX" -> "ERG", "tokenY" -> litId.toString,
      "amountX" -> (20L * erg).toString, "amountY" -> (40L * erg).toString
    ), send = false)
    (createQuote \ "networkFeeNanoErg").as[String] shouldBe (5L * Parameters.MinFee).toString

    a[LithosBadRequest] should be thrownBy exec.createPool(Json.obj(
      "tokenX" -> "ERG", "tokenY" -> litId.toString,
      "amountX" -> (20L * erg).toString, "amountY" -> (40L * erg).toString
    ), send = true)

    val beforeCount = sentTxs.size
    val created = exec.createPool(Json.obj(
      "tokenX" -> "ERG", "tokenY" -> litId.toString,
      "amountX" -> (20L * erg).toString, "amountY" -> (40L * erg).toString,
      "acknowledgeLocked" -> true
    ), send = true)
    (created \ "outcome").as[String] shouldBe "accepted"
    (created \ "steps").as[Seq[play.api.libs.json.JsObject]] should have size 5
    (sentTxs.size - beforeCount) shouldBe 5

    // Permissionless advancement of a stranded stage-1 creation box (3 remaining stages, zero wallet inputs).
    val (strandedStage1, reqNodeBox, stage0TxId) = node.getClient.execute { ctx =>
      val seed = LD2Genesis.FullRangeSeed(None, litId, 10L * erg, 20L * erg, rent)
      val reqUtxo = LD2Genesis.fullRangeRequest(scripts, seed, wallet.contract)
      val req = inputAt(reqUtxo, ctx, 0, "fa" * 32)
      val reqBox = LDNodeFixtures.nodeBox(ctx, reqUtxo, 0, "fa" * 32)
      val txs = LD2Genesis.fullRangeCreation(ctx, scripts, req, wallet.p2pk)
      val stage1 = InputUTXO(txs.head.getOutputs.get(0).convertToInputWith(txs.head.getId, 0))
      (stage1, reqBox, txs.head.getId)
    }
    val reqIndexed = IndexedBox(reqNodeBox, "", reqNodeBox.creationHeight, 1L, spentTransactionId = Some(stage0TxId))
    val stage0IndexedTx = IndexedTransaction(stage0TxId, Seq(reqIndexed), Seq.empty, Seq.empty,
      reqNodeBox.creationHeight, 10, "ff" * 32, 0L, 0, 1L, 100)
    when(api.indexedBoxById(reqNodeBox.boxId)).thenReturn(Success(Some(reqIndexed)))
    when(api.indexedTransactionById(stage0TxId)).thenReturn(Success(Some(stage0IndexedTx)))

    when(index.v2PendingCreations(any[BlockchainContext], any[LD2Scripts.Compiled], any[Int], any[Function1[String, Boolean]]()))
      .thenReturn(Success(Vector(strandedStage1)))
    val beforeAdv = sentTxs.size
    val adv = exec.advanceCreations()
    adv shouldBe defined
    (sentTxs.size - beforeAdv) shouldBe 3

    // A forged stage-3 box carrying unknown IDs and no stage-0 provenance must be skipped WITHOUT
    // populating scripts.fullRangeCache (audit A2).
    val forgedPoolNft = ErgoId.create("bb" * 32)
    val forgedStage3 = node.getClient.execute { ctx =>
      val forged = UTXO(scripts.fullRangeCreate, 20L * erg,
        Seq(Token(forgedPoolNft, 1L), Token(ErgoId.create("bc" * 32), 1L),
          Token(ErgoId.create("bd" * 32), LDHelpers.PROV_TOKEN_SUPPLY), Token(litId, 20L * erg)),
        Seq(bytes(Array.emptyByteArray), bytes(Array.emptyByteArray), bytes(Array.emptyByteArray),
          longs(Seq(3L, 10L * erg, 20L * erg) ++ LD2Genesis.fullRangePolicy(): _*),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes, wallet.contract.propBytes))))
      inputAt(forged, ctx, 0, "be" * 32)
    }
    when(api.indexedBoxById(forgedPoolNft.toString)).thenReturn(Success(None))
    when(index.v2PendingCreations(any[BlockchainContext], any[LD2Scripts.Compiled], any[Int], any[Function1[String, Boolean]]()))
      .thenReturn(Success(Vector(forgedStage3)))
    val cacheBeforeForged = scripts.cachedFullRangePoolCount
    exec.advanceCreations() shouldBe None
    scripts.cachedFullRangePoolCount shouldBe cacheBeforeForged
  }

  // ── 5. Post-arb V1 LithosDexBatcher chaining ──────────────────────────────────────────────────

  "LithosDexBatcher" should "chain V1 orders onto the post-settlement V1 hub successor on RequestPostArbTxs" in {
    import akka.pattern.ask
    import akka.util.Timeout
    import scala.concurrent.Await

    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val contracts = LDContracts(node.getNetwork)
    val litId = LDHelpers.getTokenY(node.getNetwork)

    val (settledTx, pool0Node, vaultNode, swapOrderBox) = node.getClient.execute { ctx =>
      val pool0 = LDGenesisBuilder.n2tPool(contracts, N2TSeed(litId, 100L * erg, 200L * erg))
      val pool0In = inputAt(pool0, ctx, 0, "fb" * 32)
      val pool0Box = LDNodeFixtures.nodeBox(ctx, pool0, 0, "fb" * 32)
      val vaultBox = LDNodeFixtures.vaultBox(ctx, balanceX = LDHelpers.VAULT_MIN)
      val parsed0 = LDLiquidityPool(pool0In)
      val quote = parsed0.simSwap(2L * erg, ergIn = true)
      val after = parsed0.afterSwap(quote)
      val nextPoolUtxo = LithosDexTransactions.poolUTXO(contracts, parsed0, after)
      val fund = inputAt(UTXO(wallet.contract, 5L * erg), ctx, 1, "fc" * 32)
      val unsigned = TxBuilder(ctx)
        .setInputs(LithosDexTransactions.poolInput(pool0In, LDHelpers.POOL_SWAP), fund)
        .setOutputs(nextPoolUtxo)
        .buildTx(0L, wallet.p2pk)
      val signed = wallet.sign(unsigned)

      // A confirmed V1 swap order selling 1 ERG for LIT with a 0.005 ERG batcher fee.
      val terms = lithosdex.contracts.LDOrderTerms(
        wallet.p2pk.getPublicKey, LDHelpers.getPoolNFT(node.getNetwork), 5000000L, Parameters.MinFee
      )
      val orderUtxo = UTXO(
        lithosdex.contracts.LDOrderContracts.swapSell(terms, 1L * erg, 1L),
        1L * erg + 5000000L + Parameters.MinFee
      )
      val orderNode = LDNodeFixtures.nodeBox(ctx, orderUtxo, 0, "fd" * 32)
      (signed, pool0Box, vaultBox, orderNode)
    }

    val orderTemplate = lithosdex.contracts.LDOrderContracts.template(LithosDexOrder.parse(swapOrderBox).get.kind).templateHash
    val poolNft = LDHelpers.getPoolNFT(node.getNetwork).toString
    val vaultNft = LDHelpers.getVaultNFT(node.getNetwork).toString
    when(api.unspentBoxesByTemplateHash(any[String], any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      if (inv.getArgument[String](0) == orderTemplate) Success(Seq(IndexedBox(swapOrderBox, "", 100, 1L)))
      else Success(Seq.empty[IndexedBox])
    }
    when(api.unspentBoxesByTokenId(any[String], any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case `poolNft`  => Success(Seq(IndexedBox(pool0Node, "", 100, 2L)))
        case `vaultNft` => Success(Seq(IndexedBox(vaultNode, "", 100, 3L)))
        case _          => Success(Seq.empty[IndexedBox])
      }
    }
    when(api.unspentBoxesByErgoTree(any[String], any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.boxesWithPoolByIds(any[Seq[String]])).thenAnswer { inv =>
      val wanted = inv.getArgument[Seq[String]](0).toSet
      Success(Seq(swapOrderBox, pool0Node, vaultNode).filter(b => wanted.contains(b.boxId)))
    }

    val settlementTxId = CandidateTx.txId(settledTx)
    val settlementBundle = CandidateBundle(Vector(CandidateTx.signed(settledTx, LD2ArbSource.SettlementKind)))
    val height = node.getClient.execute(_.getHeight) + 1

    val mempoolActor = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case _ =>
          sender() ! CompleteMempool.Observation(
            revision = 1L,
            snapshot = Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())),
            failure = None
          )
      }
    }))

    val batcher = system.actorOf(Props(new LithosDexBatcher(
      node, LithosDexBatchingConfig.Default.copy(autoFlush = false), servesCandidates = true,
      mempoolActor, useTrueProp = false, buildBudgetMs = 5000L, poolTracking = None
    )))

    implicit val timeout: Timeout = Timeout(10.seconds)
    var reply: BlockTxsReady = null
    awaitAssert({
      reply = Await.result((batcher ? RequestPostArbTxs(height, limit = 4, refresh = false, basis = Seq(settlementBundle))).mapTo[BlockTxsReady], 10.seconds)
      reply.bundles should have size 1
    }, 15.seconds, 200.millis)
    val v1Bundle = reply.bundles.head
    v1Bundle.packageParents should contain(settlementTxId)
    val settledPoolOutId = settledTx.getOutputsToSpend.get(0).getId.toString
    v1Bundle.members.head.inputIds should contain allOf (settledPoolOutId, swapOrderBox.boxId)
    system.stop(batcher)
    system.stop(mempoolActor)
  }

  // ── 6. Audit regression tests (A1, A4, A5, A6, A7, A10, A12 & multi-batch LIT-fee chaining) ──

  "LD2ExternalOrders (A1/A6/A7)" should "price LIT surplus with (refY, refX) at 1 ERG = 100 LIT and honor Deadline" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("81" * 32)))
    val litId = scripts.protocol.litId
    val tokenX = ErgoId.create("9a" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      // Asymmetric ERG/LIT hub: 1 ERG = 100 LIT (refY = 100 * refX).
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("82" * 32), ErgoId.create("83" * 32),
        ErgoId.create("84" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 50000L * erg, "e1"))
      val (cX, cY) = LD2SettlementBuilder.canonicalPair(Some(litId), Some(tokenX))
      val litIsCanonX = cX.sameElements(litId.getBytes)
      val v2Ids = LD2Scripts.FullRangeIds(ErgoId.create("85" * 32), ErgoId.create("86" * 32),
        ErgoId.create("87" * 32), Some(new ErgoId(cX)), new ErgoId(cY))
      // V2 LIT/X pool: 100 LIT / 100 X (1 LIT = 1 X).
      val v2LitX = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, v2Ids, 100L * erg, 100L * erg, "e2"))
      val venues = Vector(hub, v2LitX).sortBy(_.idHex)
      val (_, state, child) = makeGuardAndState(ctx, scripts, producer, venues, height, "e3")
      val pairLitX = (cX, cY)

      // Mildly off-market V1 LIT/X pool (100 LIT / 106 X): max LIT surplus is ~0.5 LIT (~0.005 ERG < 0.022 ERG fee).
      // Under the old inverted (refX, refY) bug this was overvalued by 10,000x as ~50 ERG and falsely accepted.
      val t2tContracts = LDT2TContracts(ErgoId.create("88" * 32), ErgoId.create("89" * 32), ErgoId.create("8a" * 32))
      val thinBox = LDNodeFixtures.nodeBox(child.context,
        LDGenesisBuilder.t2tPool(t2tContracts, T2TSeed(litId, tokenX, 100L * erg, 106L * erg)), 0, "e4" * 32)
      val thinPool = LithosDexT2TArbPool(thinBox.toInputUTXO(child.context), t2tContracts)
      LD2ExternalOrders.best(child.context, scripts, state, pairLitX, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(v1T2T = Vector(thinPool -> thinBox)), Set.empty, height, producer.contract) shouldBe None

      // Strongly off-market V1 LIT/X pool (50 LIT / 200 X): true surplus is ~10-15 LIT (~0.10-0.15 ERG), clearing 0.022 ERG.
      // Also exercises A7 unimodality (tiny sizes sit below fee break-even while larger optimum is profitable).
      val deepBox = LDNodeFixtures.nodeBox(child.context,
        LDGenesisBuilder.t2tPool(t2tContracts, T2TSeed(litId, tokenX, 50L * erg, 200L * erg)), 0, "e5" * 32)
      val deepPool = LithosDexT2TArbPool(deepBox.toInputUTXO(child.context), t2tContracts)
      val found = LD2ExternalOrders.best(child.context, scripts, state, pairLitX, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(v1T2T = Vector(deepPool -> deepBox)), Set.empty, height, producer.contract).get
      found.source shouldBe "v1-lit-t2t"
      found.netProfitNanoErg should be > 0L
      // At 1 ERG = 100 LIT, ~15 LIT gross surplus is ~0.15 ERG (well under 0.5 ERG; old bug reported > 1000 ERG).
      found.netProfitNanoErg should be < (erg / 2L)

      // Expired Deadline returns None immediately without evaluating candidates (A6).
      LD2ExternalOrders.best(child.context, scripts, state, pairLitX, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(v1T2T = Vector(deepPool -> deepBox)), Set.empty, height, producer.contract,
        deadline = (-1).seconds.fromNow) shouldBe None
    }
  }

  "LD2ExternalOrders (SigmaFi vault & partial ask)" should "plan and sign a DutchAuctionVault and partial-fill SaleOrder" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("8b" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("8c" * 32), ErgoId.create("8d" * 32),
        ErgoId.create("8e" * 32), None, litId)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 50L * erg, 50000L, "e6"))
      val (guard, state, child) = makeGuardAndState(ctx, scripts, producer, Vector(hub), height, "e7")
      val pair = LD2SettlementBuilder.canonicalPair(None, Some(litId))
      val prodIn = inputAt(UTXO(producer.contract, 10L * erg), child.context, 0, "e8" * 32)

      // 1. Real SigmaFi DutchAuctionVault (floor auction): 5,000 LIT (~4.5 ERG value) at a floor of 1.6 ERG.
      val shareCount = ZcPricing.ShareCount
      val vaultUtxo = UTXO(
        ZcContracts.script(ZcKind.DutchAuctionVault, None).contract,
        3000000L,
        Seq(Token(ErgoId.create("55" * 32), shareCount + 1L), Token(litId, 5000L)),
        Seq(
          bytes(Hex.decode("66" * 32)),
          longs(shareCount, shareCount, 5000000L),
          ErgoValue.of(1.toByte),
          longs(2L * erg, 11000L, 8000L, 60L, 180L, 100L, height.toLong - 100L, ZcSalePricing.Whole, 3000000L),
          bytes(Array.emptyByteArray)
        ),
        Some(height - 100)
      )
      val vaultNodeBox = LDNodeFixtures.nodeBox(child.context, vaultUtxo, 0, "e9" * 32)
      val vaultRecord = ZcBoxes.read(vaultNodeBox).get
      val vaultBook = ZcBook.seeded(height - 1, "00" * 32, Seq(ZcEntry(vaultRecord, height - 100)), Seq.empty, cut = false)
      val vaultExt = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(zcBook = Some(vaultBook)), Set.empty, height, producer.contract).get
      vaultExt.source shouldBe "sigmafi-vault"
      val builtVault = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(vaultExt.order)).get
      val signedVault = producer.sign(builtVault.tx)
      signedVault.getSignedInputs.asScala.map(_.getId.toString) should contain(vaultNodeBox.boxId)

      // 2. Real SigmaFi SaleOrder (ZcAsk) too large for a full fill (200,000 LIT at 500,000 nanoERG/unit = 100 ERG
      //    against a 50 ERG pool), so ternary search chooses a profitable PARTIAL fill emitting a continuation box!
      val sellerContract = contractOf(lender(ctx))
      val askUtxo = UTXO(
        ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract,
        3000000L,
        Seq(Token(litId, 200000L)),
        Seq(bytes(sellerContract.hashedPropBytes), longs(500000000L, 1000L, 1000L, height.toLong + 500L)),
        Some(height - 5)
      )
      val askNodeBox = LDNodeFixtures.nodeBox(child.context, askUtxo, 0, "ea" * 32)
      val askRecord = ZcBoxes.read(askNodeBox).get
      val askBook = ZcBook.seeded(height - 1, "00" * 32, Seq(ZcEntry(askRecord, height - 5)), Seq.empty, cut = false)
      val askExt = LD2ExternalOrders.best(child.context, scripts, state, pair, Seq.empty, Seq.empty,
        LD2ExternalOrders.Snapshot(zcBook = Some(askBook), zcScripts = Map(askNodeBox.boxId -> sellerContract)),
        Set.empty, height, producer.contract).get
      askExt.source shouldBe "sigmafi-ask"
      askExt.order.extY should be > 0L
      askExt.order.extY should be < 200000L
      val builtAsk = LD2SettlementBuilder.buildBatch(child.context, scripts, state, guard, pair, Seq.empty,
        Seq(prodIn), producer.p2pk, height, preHeader = Some(child.preHeader), external = Some(askExt.order)).get
      val signedAsk = producer.sign(builtAsk.tx)
      signedAsk.getSignedInputs.asScala.map(_.getId.toString) should contain(askNodeBox.boxId)
      signedAsk.getOutputsToSpend.asScala.exists(o =>
        InputUTXO(o).contract == ZcContracts.script(ZcKind.SaleOrder, Some(ZcMarket.Erg)).contract &&
        o.getTokens.asScala.headOption.exists(_.getValue.longValue == 200000L - askExt.order.extY)
      ) shouldBe true
    }
  }

  "LD2FeeAuctions & LD2FeeCollection (A4/A12)" should "merge duplicate token IDs across floor sweeps and standalone buys and reject spam terms" in {
    val (node, api, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("8f" * 32)))
    val junkTok = ErgoId.create("9b" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))

      // Two expired floor auctions holding the SAME token ID.
      val a1Box = inputAt(LD2FeeAuctions.output(scripts, Token(junkTok, 10000L),
        Seq(erg, height - 200L, 10L, 4L), Parameters.MinFee), ctx, 0, "c1" * 32)
      val a2Box = inputAt(LD2FeeAuctions.output(scripts, Token(junkTok, 15000L),
        Seq(erg, height - 200L, 10L, 4L), Parameters.MinFee), ctx, 1, "c2" * 32)

      // 1. Floor sweep merges duplicate burn tokens instead of crashing in Appkit.
      val swept = LD2FeeCollection.buildFloorSweep(ctx, producer, genesis, cfgIn, scripts,
        Vector(a1Box, a2Box), Seq.empty, CandidateBudget(262144L, 2000000L), 10.seconds.fromNow)
      swept shouldBe defined
      swept.get.members.head.inputIds should contain allOf (a1Box.id.toString, a2Box.id.toString)

      // 2. Standalone LD2FeeAuctions.buy merges duplicate tokens for both burn = false and burn = true.
      val a1 = LD2FeeAuctions.parse(a1Box, scripts).get
      val a2 = LD2FeeAuctions.parse(a2Box, scripts).get
      val fund = inputAt(UTXO(producer.contract, 2L * erg), ctx, 0, "c3" * 32)
      val upcoming = LD2CandidateContext.upcoming(ctx, producer.p2pk.getPublicKeyGE)
      val boughtKeep = producer.sign(LD2FeeAuctions.buy(upcoming, scripts, Seq(a1, a2), Seq(fund),
        producer.p2pk, Parameters.MinFee, burn = false))
      boughtKeep.getOutputsToSpend.get(1).getTokens.asScala.map(t => (t.getId, t.getValue.longValue)) shouldBe
        Seq((junkTok, 25000L))
      val boughtBurn = producer.sign(LD2FeeAuctions.buy(upcoming, scripts, Seq(a1, a2), Seq(fund),
        producer.p2pk, Parameters.MinFee, burn = true))
      boughtBurn.getSignedInputs should have size 3

      // 3. A12: spam auction terms rejected by parse, and auctionPrice uses BigInt without / by zero.
      val hugeHalving = inputAt(LD2FeeAuctions.output(scripts, Token(junkTok, 10L),
        Seq(erg, height - 10L, 1L << 62, 4L), Parameters.MinFee), ctx, 0, "c4" * 32)
      val negStart = inputAt(LD2FeeAuctions.output(scripts, Token(junkTok, 10L),
        Seq(erg, -5L, 15L, 4L), Parameters.MinFee), ctx, 0, "c5" * 32)
      LD2FeeAuctions.parse(hugeHalving, scripts).isFailure shouldBe true
      LD2FeeAuctions.parse(negStart, scripts).isFailure shouldBe true
      // BigInt arithmetic avoids 2 * (1L << 62) Long overflow -> / by zero; exact floor of 1e9 * (2^63 - 100) / 2^63.
      LD2Settlement.auctionPrice(Seq(erg, 100L, 1L << 62, 4L), 200) shouldBe Some(BigInt(999999999L))
    }
  }

  "Multi-batch LIT-fee settlement" should "chain Batch 2 onto Batch 1's LIT-bearing producer change box" in {
    val (node, _, producer) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("90" * 32)))
    val litId = scripts.protocol.litId
    val tokB = ErgoId.create("9c" * 32)
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("91" * 32), ErgoId.create("92" * 32),
        ErgoId.create("93" * 32), None, litId)
      val pair2Ids = LD2Scripts.FullRangeIds(ErgoId.create("94" * 32), ErgoId.create("95" * 32),
        ErgoId.create("96" * 32), None, tokB)
      val hub = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, hubIds, 500L * erg, 1000L * erg, "c6"))
      val p2  = LD2SettlementBuilder.V2Venue(makeFullRange(ctx, scripts, pair2Ids, 200L * erg, 200L * erg, "c7"))
      val venues = Vector(hub, p2).sortBy(_.idHex)
      val (guard, state0, child) = makeGuardAndState(ctx, scripts, producer, venues, height, "c8")

      val params = state0.singleton.params
      val litFee = LD2Settlement.litFeeQuote(params, state0.entries, litId.getBytes, 400L).get
      val trader = lender(ctx)
      val litOrderTerms = LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 1000L,
        lithosExecFeeErg = params.minLitTierErg, publicExecFeeErg = 0L,
        fallbackHeight = 0, expiryHeight = height + 50, venues = Vector(hubIds.poolNft),
        lithosExecFeeLit = litFee)
      val ord1 = LD2Orders.parse(inputAt(LD2Orders.fund(scripts, contractOf(trader), trader.getAddress.getSigmaBoolean, litOrderTerms),
        child.context, 0, "c9" * 32), scripts).get
      val ord2 = customerOrder(child.context, scripts, trader, None, Some(tokB), 2L * erg, height, Vector(pair2Ids.poolNft), "ca")

      val prodIn = inputAt(UTXO(producer.contract, 5L * erg), child.context, 0, "cb" * 32)
      val b1 = LD2SettlementBuilder.buildBatch(child.context, scripts, state0, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(litId)), Seq(ord1), Seq(prodIn), producer.p2pk, height,
        preHeader = Some(child.preHeader)).get
      val signed1 = producer.sign(b1.tx)
      val change1 = signed1.getOutputsToSpend.asScala.iterator.drop(1).map(InputUTXO(_))
        .filter(o => o.contract == producer.contract && o.registers.isEmpty && o.tokens.forall(_.id == litId)).toVector
      change1 should have size 1
      change1.head.tokens.map(_.id) should contain(litId)

      val state1 = state0.advance(signed1, scripts, b1.updatedEntries, b1.directionsAfter).get
      val b2 = LD2SettlementBuilder.buildBatch(child.context, scripts, state1, guard,
        LD2SettlementBuilder.canonicalPair(None, Some(tokB)), Seq(ord2), change1, producer.p2pk, height,
        preHeader = Some(child.preHeader)).get
      val signed2 = producer.sign(b2.tx)
      signed2.getSignedInputs.asScala.map(_.getId.toString) should contain(change1.head.id.toString)
    }
  }

  "LD2Execution (A5)" should "route multi-pool finishOrder fallback with sub-minimum change headroom and build placeOrder with sub-minimum change" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val settlementNft = ErgoId.create("a1" * 32)
    val litId = LFSMHelpers.getLitId(node.getNetwork)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("a2" * 32), ErgoId.create("a3" * 32),
      ErgoId.create("a4" * 32), None, litId)
    val clId = ErgoId.create("a5" * 32)
    val config = Configuration.from(Map(
      "lithosdex-v2.client.enabled" -> true,
      "lithosdex-v2.settlement.listV1Hub" -> false,
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(config, node.getNetwork).get

    val (hubPool, clPool, singBox, emBox, fallbackOrderBox, exactOrderValue) = node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val h = makeFullRange(ctx, scripts, hubIds, 100L * erg, 200L * erg, "cc")
      val clUtxo = UTXO(scripts.cl.guard, 30L * erg + rent, Seq(Token(clId, 2L), Token(litId, 60L * erg)),
        Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(90L * erg).bigInteger), ErgoValue.of(BigInt(180L * erg).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, litId.getBytes))))
      val c = LD2Swaps.position(inputAt(clUtxo, ctx, 0, "cd" * 32), scripts, clId).get
      val s = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(height - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "ce" * 32)
      val em = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lender(ctx)).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))),
        ctx, 0, "cf" * 32)
      // publicExecFeeErg = 1,500,000 sits in (MinFee, MinFee + MinChange) which previously threw in TxBuilder!
      val fbTerms = LD2Orders.Terms(None, Some(litId), 6L * erg, 1L, 500L, 0L, 1500000L,
        fallbackHeight = height, expiryHeight = height + 100, venues = Vector(hubIds.poolNft, clId))
      val fbUtxo = LD2Orders.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get, fbTerms)
      val fbNode = LDNodeFixtures.nodeBox(ctx, fbUtxo, 0, "d0" * 32)
      val placeVal = 2L * erg + LD2Settlement.Params().minLithosFeeErg + Parameters.MinFee
      (h, c, s, em, fbNode, placeVal)
    }

    val index = mock[LDPoolIndex]
    val liveSingleton = LD2SettlementBuilder.Singleton.parse(singBox, scripts).get
    when(index.v2Singleton(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(liveSingleton)))
    when(index.v2Emission(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Some(emBox)))
    when(index.v2Hub(any[BlockchainContext], any[LD2Scripts.Compiled], any[LD2Scripts.FullRangeIds])).thenReturn(Success(Some(hubPool)))
    when(index.v2FullRange(any[BlockchainContext], any[ErgoId], any[LD2Scripts.Compiled])).thenReturn(Success(None))
    when(index.v2FullRanges(any[BlockchainContext], any[LD2Scripts.Compiled])).thenReturn(Success(Vector.empty[LD2Swaps.Pool] -> false))
    when(index.v2Position(any[BlockchainContext], any[ErgoId], any[LD2Scripts.Compiled])).thenReturn(Success(Some(clPool)))
    when(api.unconfirmedInputByBoxId(fallbackOrderBox.boxId)).thenReturn(Success(None))
    when(api.indexedBoxById(fallbackOrderBox.boxId)).thenReturn(Success(Some(IndexedBox(fallbackOrderBox, "", 100, 1L))))
    when(api.unspentBoxesByErgoTree(any[String], any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Success(Seq.empty[IndexedBox]))
    when(api.info()).thenReturn(Success(support.ChainFixtures.infoAt(123413).copy(bestFullHeaderId = Some("00" * 32))))
    when(api.sendTransaction(any[String])).thenAnswer { inv =>
      val body = inv.getArgument[String](0)
      Success(NodeCodecs.transaction(new JsonParser().parse(body).getAsJsonObject).id)
    }

    // Wallet returns a box leaving 500,000 nanoERG (sub-minimum change!) on placeOrder, and 1,000,000 on fallback.
    val (subMinFund, minChangeFund) = node.getClient.execute { ctx =>
      (inputAt(UTXO(wallet.contract, exactOrderValue + Parameters.MinFee + 500000L), ctx, 0, "d1" * 32),
       inputAt(UTXO(wallet.contract, UTXO.MIN_CHANGE), ctx, 0, "d2" * 32))
    }
    var useSubMin = false
    val engineProbe = system.actorOf(Props(new Actor {
      override def receive: Receive = {
        case s: SelectInputs => sender() ! WalletInputs(Seq(if (useSubMin) subMinFund else minChangeFund), s.reservationId)
        case _: PinEngineInputs => sender() ! true
        case CompleteMempool.Refresh | CompleteMempool.Latest =>
          sender() ! CompleteMempool.Observation(1L, Some(CompleteMempool.Snapshot("00" * 32, Set.empty, Set.empty, System.nanoTime())), None)
        case _ => ()
      }
    }))

    val exec = new LD2Execution(node, index, config, system, engineProbe)
    val fbRes = exec.finishOrder(fallbackOrderBox.boxId, "fallback")
    (fbRes \ "outcome").as[String] shouldBe "accepted"
    (fbRes \ "poolBoxIds").as[Seq[String]] should have size 2
    (fbRes \ "payoutBoxId").asOpt[String] shouldBe defined

    useSubMin = true
    val tip = node.getClient.execute(_.getHeight) + 1
    val placeRes = exec.placeOrder(Json.obj(
      "tokenIn" -> "ERG", "amountIn" -> (2L * erg).toString, "minOutput" -> "1",
      "protected" -> true, "feeTier" -> "erg", "expiryHeight" -> (tip + 50)
    ))
    (placeRes \ "outcome").as[String] shouldBe "accepted"
  }

  "LD2Orders & LD2ArbSource (A10)" should "reject non-canonical recipient bytes and oversized recipient payouts under BoxMinimum" in {
    import sigma.ast.{BoolToSigmaProp, ByteArrayConstant, ErgoTree, GT, IntConstant, SizeOf}

    val (node, _, wallet) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("a6" * 32)))
    val litId = scripts.protocol.litId
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val terms = LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 500L,
        LD2Settlement.Params().minLithosFeeErg, 3000000L, height, height + 50, Vector(ErgoId.create("a7" * 32)))
      val valid = LD2Orders.fund(scripts, wallet.contract, wallet.contract.sigmaBoolean.get, terms)

      // 1. Non-canonical R4 bytes (trailing byte) must be rejected by LD2Orders.parse.
      val badRecip = valid.copy(registers = bytes(wallet.contract.propBytes :+ 0.toByte) +: valid.registers.tail)
      LD2Orders.parse(inputAt(badRecip, ctx, 0, "d3" * 32), scripts).isFailure shouldBe true

      // 2. Valid ~3020-byte recipient script funded with only 1,000,000 nanoERG refund fails BoxMinimum (3020*360 > 1M).
      val bigTree = ErgoTree.fromProposition(ErgoTree.defaultHeaderWithVersion(1),
        BoolToSigmaProp(GT(SizeOf(ByteArrayConstant(Array.fill[Byte](3000)(1))), IntConstant(0))))
      val bigOrderUtxo = LD2Orders.fund(scripts, Contract(bigTree), wallet.contract.sigmaBoolean.get, terms,
        refundErg = Parameters.MinFee)
      val parsedBig = LD2Orders.parse(inputAt(bigOrderUtxo, ctx, 0, "d4" * 32), scripts).get
      LD2ArbSource.payoutMeetsMinimum(ctx, parsedBig, publicFill = false) shouldBe false
      val pubOnlyBig = LD2Orders.fund(scripts, Contract(bigTree), wallet.contract.sigmaBoolean.get,
        terms.copy(lithosExecFeeErg = 0L), refundErg = Parameters.MinFee)
      val parsedPubBig = LD2Orders.parse(inputAt(pubOnlyBig, ctx, 0, "d6" * 32), scripts).get
      LD2ArbSource.payoutMeetsMinimum(ctx, parsedPubBig, publicFill = true) shouldBe false

      val parsedNormal = LD2Orders.parse(inputAt(valid, ctx, 0, "d5" * 32), scripts).get
      LD2ArbSource.payoutMeetsMinimum(ctx, parsedNormal, publicFill = false) shouldBe true
      LD2ArbSource.payoutMeetsMinimum(ctx, parsedNormal, publicFill = true) shouldBe true
    }
  }
}
