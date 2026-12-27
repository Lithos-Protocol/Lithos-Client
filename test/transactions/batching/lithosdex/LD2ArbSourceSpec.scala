package transactions.batching.lithosdex

import akka.actor.{Actor, ActorSystem, Props}
import akka.testkit.TestKit
import com.google.gson.JsonParser
import configs.CandidateConfig
import contracts.specs.emission.EmissionSpecBase
import lfsm.LFSMHelpers
import lithosdex.{LDGenesisBuilder, LDHelpers}
import lithosdex.v2._
import lithosdex.v2.LD2SwapMath.Reserves
import mining.CandidateTxBuilder
import node.MutationConversions._
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import sigma.Colls
import state.synchronization.CompleteMempool
import support.FakeNodeContext
import transactions.ProtocolContracts
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.{CandidateBudget, CandidateCapital, CandidateTopUp}
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{Contract, InputUTXO, MainnetEip27Constants, TxBuilder, Token, UTXO}

import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.io.Source
import scala.util.Success

/**
 * End-to-end tests of the settlement-chain [[LD2ArbSource]] and [[LD2FeeCollection]]:
 *  - initialization with combined AVL+ parent UTXO proof + production genesis
 *  - confirmed and unconfirmed mempool orders (with placement ancestors) settled via CoW + equal-margin routing
 *  - rollup fee-box token sales inside settlement batches + ERG-only fee merge + Holding top-up
 *  - pure cross-venue arbitrage when no orders exist, and clean idle skipping
 */
class LD2ArbSourceSpec extends TestKit(ActorSystem("LD2ArbSourceSpec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {
  private implicit val worker: scala.concurrent.ExecutionContext = system.dispatcher
  private val budget = CandidateBudget(491520L, 3000000L)

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  "The V2 settlement candidate source" should "build init + batch with orders, mempool ancestors, rollup token sales and Holding top-up" in {
    val (node, api, producer) = FakeNodeContext()
    when(api.unconfirmedTransactions(Paging(0, 33))).thenReturn(scala.util.Failure(new RuntimeException("unavailable")))
    val network = node.getNetwork
    val tokenY = LDHelpers.getTokenY(network)
    val settlementNft = ErgoId.create("71" * 32)
    val hubIds = LD2Scripts.FullRangeIds(
      poolNft = ErgoId.create("41" * 32),
      vaultNft = ErgoId.create("42" * 32),
      provisionToken = ErgoId.create("43" * 32),
      tokenX = None,
      tokenY = tokenY
    )
    val settings = Configuration.from(Map(
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(settings, network).get
    val hubScripts = scripts.fullRangePool(hubIds)
    val rent = 2L * Parameters.OneErg
    val erg = Parameters.OneErg
    val zero = ErgoValue.of(java.math.BigInteger.ZERO)
    val clId = ErgoId.create("51" * 32)
    val mintTxId = "59" * 32

    // Build confirmed boxes first on default context so we can commit them to a real AVL+ UTXO root.
    val (hubBox, clBox, clOwnerBox, clReqBox, singBox, emBox, cfgBox, feeTokenBox, feeErg1, feeErg2,
      confirmedOrderBox, producerBox, traderFundBox, tree) = node.getClient.execute { ctx =>
      val protocol = ProtocolContracts(ctx)
      val lenderKey = lender(ctx)
      val hubUtxo = UTXO(scripts.fullRange.guard, 500L * erg + rent,
        Seq(Token(hubIds.poolNft, 1L), Token(tokenY, 1000L * erg), Token(hubIds.provisionToken, 100L)),
        Seq(longs(LD2Genesis.DefaultFullRangePolicy: _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
          byteColls(Seq(Array.emptyByteArray, tokenY.getBytes, hubIds.vaultNft.getBytes,
            hubIds.provisionToken.getBytes, hubScripts.provisionGuard.hashedPropBytes)),
          ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)))
      val clUtxo = UTXO(scripts.cl.guard, 80L * erg + rent, Seq(Token(clId, 2L), Token(tokenY, 160L * erg)),
        Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(240L * erg).bigInteger), ErgoValue.of(BigInt(480L * erg).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, tokenY.getBytes))))
      val clOwner = LDGenesisBuilder.nftBox(producer.contract, clId, "CL", "Spec position")
      val hubIn = inputAt(hubUtxo, ctx, 1, "a1" * 32)
      val clIn  = inputAt(clUtxo, ctx, 1, mintTxId)
      val clOwnerIn = inputAt(clOwner, ctx, 0, mintTxId)
      val clReq = toIndexed(clIn).copy(
        box = toIndexed(clIn).box.copy(boxId = clId.toString, ergoTree = scripts.positionMint.ergoTreeHex),
        spentTransactionId = Some(mintTxId)
      )
      val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "a2" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg, Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))), ctx, 0, "a3" * 32)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      val feeTok = inputAt(LD2RollupFees.output(scripts.rollupFeeBox, erg), ctx, 2, "a4" * 32)
      val feeE1  = inputAt(LD2RollupFees.output(scripts.rollupFeeBox, erg), ctx, 3, "a5" * 32)
      val feeE2  = inputAt(LD2RollupFees.output(scripts.rollupFeeBox, erg), ctx, 4, "a6" * 32)
      val ordBox = inputAt(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
        LD2Orders.Terms(None, Some(tokenY), 10L * erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0, ctx.getHeight + 50,
          Vector(hubIds.poolNft, clId))), ctx, 5, "a7" * 32)
      val prodIn = inputAt(UTXO(producer.contract, 8L * erg), ctx, 6, "a8" * 32)
      val tFund  = inputAt(UTXO(contractOf(lenderKey), 5L * erg, Seq(Token(tokenY, 20L * erg))), ctx, 7, "a9" * 32)

      val t = treeWith(Seq(hubIn, clIn).map(in => in.id.getBytes -> in.bytes))
      (hubIn, clIn, clOwnerIn, clReq, singIn, emIn, cfgIn, feeTok, feeE1, feeE2, ordBox, prodIn, tFund, t)
    }

    val digest = tree.digest
    val rootedClient = clientWithRoot(digest)
    val rootedNode = mock[configs.NodeContext]
    when(rootedNode.candidateTracker).thenReturn(None)
    when(rootedNode.getClient).thenReturn(rootedClient)
    when(rootedNode.getNodeApi).thenReturn(api)
    when(rootedNode.getNodeWallet).thenReturn(producer)
    when(rootedNode.getNetwork).thenReturn(network)

    rootedClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val parent = LD2CandidateContext.parentId(ctx)
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)

      val vaultIn = inputAt(UTXO(hubScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(hubIds.vaultNft, 1L)),
        Seq(zero, zero)), ctx, 0, "aa" * 32)
      val mintTx = IndexedTransaction(mintTxId, Seq(clReqBox), Seq.empty,
        Seq(toIndexed(clOwnerBox), toIndexed(clBox)), clBox.input.getCreationHeight, 100, "ff" * 32, 0L, 0, 0L, 100)

      def stubConfirmedSingleton(nft: ErgoId, box: InputUTXO): Unit =
        when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(toIndexed(box))))

      stubConfirmedSingleton(settlementNft, singBox)
      stubConfirmedSingleton(scripts.protocol.emissionNft, emBox)
      stubConfirmedSingleton(scripts.protocol.configNft, cfgBox)
      stubConfirmedSingleton(hubIds.poolNft, hubBox)
      stubConfirmedSingleton(hubIds.vaultNft, vaultIn)

      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(clBox))))
      // The full-range scan finds only the configured hub, which keeps its own path.
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(hubBox))))
      when(api.indexedBoxById(clId.toString)).thenReturn(Success(Some(clReqBox)))
      when(api.indexedTransactionById(mintTxId)).thenReturn(Success(Some(mintTx)))

      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)))
        .thenReturn(Success(Seq(toIndexed(confirmedOrderBox))))

      val feeList = Seq(toIndexed(feeTokenBox), toIndexed(feeErg1), toIndexed(feeErg2))
      when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(feeList))
      when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(feeList))
      // A fee auction of a token no one bought, at its floor: the candidate sweeps it and burns the token.
      val floorAuction = inputAt(LD2FeeAuctions.output(scripts, Token(ErgoId.create("d1" * 32), 5L),
        Seq(erg, height - 100L, 15L, 4L), Parameters.MinFee), ctx, 0, "ab" * 32)
      Seq(SortDirection.Asc, SortDirection.Desc).foreach { direction =>
        when(api.unspentBoxesByErgoTree(scripts.feeAuction.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), direction,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(floorAuction))))
      }

      // Another producer's LD2_BuyLit box from an earlier block: the ERG/LIT batch settles it too.
      val otherBuyLit = inputAt(LD2BuyLits.made(scripts, contractOf(lender(ctx)), 1L, LD2Settlement.Params()), ctx, 0, "ac" * 32)
      when(api.unspentBoxesByErgoTree(scripts.buyLit.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(otherBuyLit))))

      val orderedVenues = Vector(hubBox, clBox).sortBy(_.tokens.head.id.toString)
      val proofBytes = tree.lookUp(orderedVenues.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      val proofHex = Hex.toHexString(proofBytes)
      when(api.boxesBinaryProof(orderedVenues.map(_.id.toString)))
        .thenReturn(Success(Some(BoxesBinaryProof(Seq.empty, proofHex, Hex.toHexString(digest)))))

      val status = mock[NodeInfo]
      when(status.bestFullHeaderId).thenReturn(Some(parent))
      when(api.info()).thenReturn(Success(status))
      val verification = new LD2ParentProofs(api)
      val moved = orderedVenues.updated(0, producerBox)
      val absent = tree.lookUp(moved.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      when(api.boxesBinaryProof(moved.map(_.id.toString)))
        .thenReturn(Success(Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(absent), Hex.toHexString(digest)))))
      verification.membership(parent, digest, moved).isFailure shouldBe true
      verification.ready(parent, moved.map(_.id.toString)) shouldBe None
      verification.membership(parent, digest, orderedVenues).get.toVector shouldBe proofBytes.toVector

      // Also build an unconfirmed mempool sell-LIT order to exercise mempool ancestor carrying + CoW!
      val lenderKey = lender(ctx)
      val placeUnconfirmed = TxBuilder(ctx)
        .setInputs(traderFundBox)
        .setOutputs(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
          LD2Orders.Terms(Some(tokenY), None, 6L * erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0, height + 50,
            Vector(hubIds.poolNft))))
        .buildTx(Parameters.MinFee, lenderKey.getAddress)
      val signedPlace = lenderKey.sign(placeUnconfirmed)
      val placeNodeTx = NodeCodecs.transaction(new JsonParser().parse(signedPlace.toJson(false)).getAsJsonObject)
      val observation = CompleteMempool.Observation(
        revision = 1L,
        snapshot = Some(CompleteMempool.Snapshot(
          anchor = parent,
          ids = Set(placeNodeTx.id),
          spent = Set(traderFundBox.id.toString),
          observedAt = System.nanoTime(),
          transactions = Vector(CompleteMempool.MempoolTx(placeNodeTx.id, placeNodeTx, 512))
        )),
        failure = None
      )

      val walletActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case s: SelectInputs =>
            sender() ! WalletInputs(Seq(producerBox), s.reservationId)
          case h: HoldReservationForCandidate =>
            sender() ! ReservationHeldForCandidate(h.reservationId, accepted = true)
          case _: ReleaseInputs => ()
        }
      }))

      val source = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq(toIndexed(confirmedOrderBox))))
      Seq(SortDirection.Asc, SortDirection.Desc).foreach { direction =>
        when(api.unspentBoxesByErgoTree(scripts.feeAuction.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), direction,
          MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq(toIndexed(floorAuction))))
      }
      Await.result(source.prepare(parent, () => Some(Set(floorAuction.id.toString))), 10.seconds)

      val bundles = source.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 8, observation = Some(observation))
      bundles should have size 1
      val settlementBundle = bundles.head
      // Expect: [init, mempoolOrderAncestor, settlementBatch]
      settlementBundle.members.map(_.kind) shouldBe
        Vector(LD2ArbSource.SettlementKind, CandidateTx.MempoolAncestor, LD2ArbSource.SettlementKind)
      // The rollup's ERG fee box enters CandidateCapital; its LIT leaves in a fee auction.
      settlementBundle.capital should not be empty
      settlementBundle.members(2).inputIds should contain(otherBuyLit.id.toString)

      // Merge the two remaining confirmed ERG-only fee boxes via buildFees
      val pendingFees = source.buildFees(parent, height, genesis, Seq.empty, bundles, slots = 2, 10.seconds.fromNow)
      pendingFees.toVector.flatMap(_.members).map(_.kind) should not contain LD2FeeCollection.SweepKind
      val mergeOpt = source.buildFees(parent, height, genesis, Seq.empty, bundles, slots = 2, 10.seconds.fromNow,
        observation = Some(observation))
      mergeOpt shouldBe defined
      val mergeBundle = mergeOpt.get
      mergeBundle.members.map(_.kind) shouldBe Vector(LD2FeeCollection.Kind, LD2FeeCollection.SweepKind)
      mergeBundle.members(1).inputIds should contain(floorAuction.id.toString)

      // Sweep both the settlement's ERG fee output and the merged ERG fee box into Holding via CandidateTopUp!
      val capital = CandidateCapital(height, (bundles ++ Seq(mergeBundle)).flatMap(_.capital))
      val topUp = CandidateTopUp.build(ctx, producer, genesis, capital, height)
      topUp shouldBe defined
      topUp.get.kind shouldBe CandidateTopUp.Kind

      // Replay with an independent lagging index. Only the block contains the live singleton,
      // hub and order. Removing the indexed singleton proves that preparation used the tracker.
      val chain = new transactions.batching.tracking.ScriptedChain
      val tip = ctx.getHeight
      chain.extend(tip - 1, tip)
      chain.indexed = tip - 1
      val header = chain.header(tip).copy(id = parent)
      when(chain.api.chainSlice(Some(tip - 2), Some(tip))).thenReturn(
        Success(Seq(chain.header(tip - 1), header)))
      val trackedEmission = support.CollateralNodeFixtures.emissionBox(ctx,
        lenderSet = Seq(contractOf(lenderKey).hashedPropBytes))
      val original = Seq(toIndexed(singBox), toIndexed(hubBox)).map(b =>
        b.copy(box = b.box.copy(boxId = b.boxId.reverse), inclusionHeight = tip - 10))
      chain.scans((original ++ Seq(toIndexed(vaultIn), toIndexed(cfgBox), toIndexed(clBox),
        support.CollateralNodeFixtures.indexed(trackedEmission)).map(_.copy(inclusionHeight = tip - 10))): _*)
      val replacement = transactions.batching.tracking.TrackerFixtures.tx("replacement", original.map(_.boxId),
        Seq(singBox, hubBox, confirmedOrderBox, otherBuyLit).map(b => toIndexed(b).box))
      when(chain.api.blockTransactions(parent)).thenReturn(Success(Some(NodeBlockTransactions(parent, Seq(replacement), 0))))
      val trackerNode = mock[configs.NodeContext]
      when(trackerNode.getNetwork).thenReturn(network)
      when(trackerNode.getNodeApi).thenReturn(chain.api)
      val tracker = new transactions.batching.tracking.CandidateTracker(trackerNode, settings)
      tracker.follow(tip, parent, true, worker, worker)
      tracker.at(tip, parent, 10.seconds) shouldBe defined
      tracker.marketAt(tip, parent, 10.seconds).get.pins(settlementNft.toString).boxId shouldBe singBox.id.toString
      when(rootedNode.candidateTracker).thenReturn(Some(tracker))
      when(api.unspentBoxesByTokenId(settlementNft.toString, Paging(0, 2), SortDirection.Desc,
        MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq.empty))
      val trackedSource = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(trackedSource.prepare(parent, () => Some(Set(confirmedOrderBox.id.toString))), 10.seconds)
      trackedSource.ready(parent) shouldBe true
      val hidden = trackedSource.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow)
      hidden.flatMap(_.members).flatMap(_.inputIds) should not contain confirmedOrderBox.id.toString
      val cleared = CompleteMempool.Observation(2L,
        Some(CompleteMempool.Snapshot(parent, Set.empty, Set.empty, System.nanoTime())), None)
      val trackedBundle = trackedSource.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        observation = Some(cleared))
      trackedBundle.flatMap(_.members).flatMap(_.inputIds) should contain (confirmedOrderBox.id.toString)
      trackedBundle.flatMap(_.members).count(_.kind == LD2ArbSource.SettlementKind) should be >= 2
      when(rootedNode.candidateTracker).thenReturn(None)
      stubConfirmedSingleton(settlementNft, singBox)

      // A box anyone made under LD2_BuyLit, ahead of the real one, for a producer of its own, whose group
      // no batch can pay: on mainnet, for one, a producer script of about 3 KB, whose payout needs more
      // than the 0.001 ERG its one member funds. The wallet stands in for that here, refusing any
      // transaction that spends the box. The batch still settles the real box in the same block, and
      // the junk box is set aside.
      val junkBuyLit = inputAt(LD2BuyLits.made(scripts, contractOf(proverWith(ctx, java.math.BigInteger.valueOf(5151L))), 1L,
        LD2Settlement.Params()), ctx, 0, "ad" * 32)
      when(api.unspentBoxesByErgoTree(scripts.buyLit.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(junkBuyLit), toIndexed(otherBuyLit))))
      val refusing = org.mockito.Mockito.spy(producer)
      org.mockito.Mockito.doAnswer(new org.mockito.stubbing.Answer[SignedTransaction] {
        override def answer(call: org.mockito.invocation.InvocationOnMock): SignedTransaction = {
          val tx = call.getArgument[UnsignedTransaction](0)
          if (tx.getInputs.asScala.exists(_.getId.toString == junkBuyLit.id.toString))
            throw new IllegalStateException("this LD2_BuyLit group cannot be paid")
          call.callRealMethod().asInstanceOf[SignedTransaction]
        }
      }).when(refusing).sign(org.mockito.ArgumentMatchers.any[UnsignedTransaction])
      when(rootedNode.getNodeWallet).thenReturn(refusing)
      val junkFirst = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(junkFirst.prepare(parent), 10.seconds)
      val withJunk = junkFirst.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 8, observation = Some(observation))
      when(rootedNode.getNodeWallet).thenReturn(producer)
      withJunk should have size 1
      withJunk.head.members.exists(_.inputIds.contains(otherBuyLit.id.toString)) shouldBe true
      withJunk.head.members.exists(_.inputIds.contains(junkBuyLit.id.toString)) shouldBe false

      // Idle check: if no orders, no token fees and no arb exist, build returns empty
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      when(api.unspentBoxesByErgoTree(scripts.buyLit.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Asc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      val idleSource = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(idleSource.prepare(parent), 10.seconds)
      idleSource.build(parent, height, genesis, Seq.empty, 10.seconds.fromNow) shouldBe empty
    }
  }

  it should "close an opening gap with an order-less arb batch before the pair's orders" in
    withOpeningGap() { run =>
      val bundles = run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8)
      bundles should have size 1

      // [init, arb, order batch]: the arb spends no order, the next batch spends the order.
      val members = bundles.head.members
      members.map(_.kind) shouldBe Vector.fill(3)(LD2ArbSource.SettlementKind)
      members(1).inputIds should not contain run.orderBox.id.toString
      members(2).inputIds should contain(run.orderBox.id.toString)
      members(1).inputIds should contain allOf (run.hubBox.id.toString, run.clBox.id.toString)
    }

  it should "leave out an LD2_BuyLit box the candidate made without passing it over in later builds" in {
    var signs = false
    withOpeningGap(secondPair = true, refuseBuyLits = () => !signs) { run =>
      // Each mempool revision builds anew, from the same boxes
      def members(revision: Long): Seq[CandidateTx] = {
        val mempool = CompleteMempool.Snapshot(run.parent, Set.empty, Set.empty, System.nanoTime())
        run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 8,
          observation = Some(CompleteMempool.Observation(revision, Some(mempool), None))).flatMap(_.members)
      }
      def spendsBuyLit(txs: Seq[CandidateTx]): Boolean = {
        val made = txs.flatMap(tx => NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject).outputs)
          .filter(_.ergoTree == run.buyLitHex).map(_.boxId).toSet
        made should not be empty
        txs.exists(_.inputIds.exists(made))
      }

      // [init, token batch, LIT batch]: the token batch makes the box, and the LIT batch runs without it.
      val without = members(1L)
      without should have size 3
      without.last.inputIds should contain(run.orderBox.id.toString)
      spendsBuyLit(without) shouldBe false

      signs = true
      spendsBuyLit(members(2L)) shouldBe true
    }
  }

  it should "split the producer input off the arb stake, folding in a top-up, and ask the wallet for nothing" in
    withOpeningGap(stakeValues = Seq(10L * Parameters.OneErg, 2L * Parameters.OneErg)) { run =>
      val Seq(stake, topUp) = run.stakes
      var noted = Vector.empty[String]
      val funding = LD2ArbSource.StakeFunding(toIndexed(stake).box, Vector(toIndexed(topUp).box),
        id => { noted :+= id; true })
      val bundles = run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 8, stake = Some(funding))
      bundles should have size 1

      // [split, init, arb, order batch, sweep], all settlement transactions offered as one bundle
      val members = bundles.head.members
      members.map(_.kind) shouldBe Vector.fill(5)(LD2ArbSource.SettlementKind)
      members.head.inputIds shouldBe Set(stake.id.toString, topUp.id.toString)
      val split = NodeCodecs.transaction(new JsonParser().parse(members.head.json).getAsJsonObject)
      val Seq(producerOut, successor) = split.outputs
      producerOut.ergoTree shouldBe run.producer.contract.ergoTreeHex
      successor.ergoTree shouldBe stake.contract.ergoTreeHex
      producerOut.value + successor.value shouldBe 12L * Parameters.OneErg
      // The initialization spends the split's producer output, never a wallet box
      members(1).inputIds should contain(producerOut.boxId)
      members.flatMap(_.inputIds) should not contain run.producerBox.id.toString
      noted shouldBe Vector(successor.boxId)
      run.selections.get shouldBe 0

      // The sweep spends the last batch's producer change, sends its ERG back to the arb address and any LIT
      // to the producer, and nothing in the block spends what it makes
      def decoded(tx: CandidateTx) = NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject)
      val lastBatch = decoded(members(3))
      val change = lastBatch.outputs.drop(1).filter(_.ergoTree == run.producer.contract.ergoTreeHex)
      change should not be empty
      val sweep = decoded(members.last)
      sweep.inputs.map(_.boxId).toSet shouldBe change.map(_.boxId).toSet
      val (toStake, toProducer) = sweep.outputs.partition(_.ergoTree == stake.contract.ergoTreeHex)
      toStake should have size 1
      toStake.head.assets shouldBe empty
      toProducer.foreach(_.ergoTree shouldBe run.producer.contract.ergoTreeHex)
      (toStake ++ toProducer) shouldBe sweep.outputs
      sweep.outputs.map(_.value).sum shouldBe change.map(_.value).sum
      def tokensOf(boxes: Seq[NodeBox]): Map[String, Long] =
        boxes.flatMap(_.assets).groupBy(_.tokenId).map { case (id, held) => id -> held.map(_.amount).sum }
      tokensOf(sweep.outputs) shouldBe tokensOf(change)
      members.dropRight(1).flatMap(_.inputIds).toSet.intersect(sweep.outputs.map(_.boxId).toSet) shouldBe empty
      // Cycles in the same block still start from the split's successor, not from the swept box
      transactions.batching.arb.ArbCycles.stakeStart(transactions.batching.arb.ArbBasis.of(bundles), toIndexed(stake).box)
        .map(_._1.boxId) shouldBe Some(successor.boxId)
    }

  it should "fund the producer input from the wallet, avoiding boxes already spent, when the stake cannot" in
    withOpeningGap(stakeValues = Seq(ArbStakeFloor)) { run =>
      val funding = LD2ArbSource.StakeFunding(toIndexed(run.stakes.head).box, Vector.empty, _ => true)
      val bundles = run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 8, stake = Some(funding))
      bundles should have size 1
      val members = bundles.head.members
      members should have size 3
      members.head.inputIds should contain(run.producerBox.id.toString)
      members.flatMap(_.inputIds) should not contain run.stakes.head.id.toString
      run.selections.get shouldBe 1
      // The candidate's own spends go to the wallet as boxes to pass over
      run.avoided.get should contain(run.genesis.collateralId)
    }

  it should "split the producer input off a wallet box that holds tokens, and give every token back" in {
    val held = Seq(Token(ErgoId.create("e1" * 32), 7L), Token(ErgoId.create("e2" * 32), 1L))
    withOpeningGap(walletTokens = held) { run =>
      def build(revision: Long, slots: Int = 8): Seq[CandidateTx] = {
        val mempool = CompleteMempool.Snapshot(run.parent, Set.empty, Set.empty, System.nanoTime())
        run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = slots,
          observation = Some(CompleteMempool.Observation(revision, Some(mempool), None))).flatMap(_.members)
      }
      def decoded(tx: CandidateTx) = NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject)

      // [split, init, arb, order batch]
      val members = build(1L)
      members.map(_.kind) shouldBe Vector.fill(4)(LD2ArbSource.SettlementKind)
      members.head.inputIds shouldBe Set(run.producerBox.id.toString)
      val split = decoded(members.head)
      split.outputs should have size 2
      val Seq(producerOut, kept) = split.outputs
      split.outputs.map(_.ergoTree).distinct shouldBe Seq(run.producer.contract.ergoTreeHex)
      producerOut.assets shouldBe empty
      kept.assets.map(a => a.tokenId -> a.amount) shouldBe held.map(t => t.id.toString -> t.amount)
      producerOut.value + kept.value shouldBe run.producerBox.value

      // The initialization spends the split's ERG, and nothing in the block spends the box the tokens are in
      members(1).inputIds should contain(producerOut.boxId)
      members.last.inputIds should contain(run.orderBox.id.toString)
      members.flatMap(_.inputIds) should not contain kept.boxId

      // A later build of the same block splits the box it already holds, without asking the wallet again
      val again = build(2L)
      again.head.inputIds shouldBe Set(run.producerBox.id.toString)
      again should have size 4
      run.selections.get shouldBe 1

      // With no room for the split beside the initialization and a batch, the chain is left out
      build(3L, slots = 2) shouldBe empty
    }
  }

  it should "never fund a chain from a box that holds re-emission tokens" in withOpeningGap() { run =>
    run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow) should have size 1
    run.avoidedTokens.get shouldBe Set(MainnetEip27Constants.TokenId)
  }

  it should "leave out limit orders whose minimum outgrows a Long and settle the order beside them, on fresh and cached reads" in
    withOpeningGap(outsized = true) { run =>
      Seq("fresh", "cached").foreach { read =>
        withClue(s"$read read: ") {
          if (read == "cached") {
            run.source.forgetPrepared()
            Await.result(run.source.prepare(run.parent), 10.seconds)
            run.source.ready(run.parent) shouldBe true
          }
          val bundles = run.source.build(run.parent, run.height, run.genesis, Seq.empty, 15.seconds.fromNow,
            maxTransactions = 8)
          bundles should have size 1
          val spent = bundles.head.members.flatMap(_.inputIds)
          spent should contain(run.orderBox.id.toString)
          spent should contain noneOf (run.limitBoxes.head.id.toString, run.limitBoxes(1).id.toString)
        }
      }
    }

  // ERG/LIT orders of one block at mainnet's scale: 229.956 LIT per ERG, with 9 decimals on both sides.
  private sealed trait Waiting { def sellsErg: Boolean; def amount: Long; def minOut: Long }
  private final case class Swap(sellsErg: Boolean, amount: Long, minOut: Long) extends Waiting
  private final case class Twap(sellsErg: Boolean, amount: Long, minOut: Long) extends Waiting
  private final case class Limit(sellsErg: Boolean, amount: Long, minOut: Long, minFill: Long) extends Waiting

  private val LitSwaps = Seq(Swap(sellsErg = false, 3000000000000L, 12888928144L), Swap(sellsErg = false, 3000000000000L, 12889125816L))
  private val ErgLimits = Seq(Limit(sellsErg = true, 50000000000L, 13000000000000L, 5000000000L),
    Limit(sellsErg = true, 20000000000L, 5000000000000L, 2000000000L), Limit(sellsErg = true, 10000000000L, 2400000000000L, 1000000000L))
  private val LitLimits = Seq(Limit(sellsErg = false, 4650000000000L, 22142857143L, 465000000000L),
    Limit(sellsErg = false, 2350000000000L, 10681818182L, 235000000000L), Limit(sellsErg = false, 11700000000000L, 58500000000L, 2925000000000L))
  private val AwayTwaps = Seq(Twap(sellsErg = false, 50000000000L, 227270000L), Twap(sellsErg = true, 104166666L, 24999999840L))

  /** Which of `book`'s orders the block settles, in order, and how many settlement transactions it holds. */
  private def settled(book: Seq[Waiting])(check: (Seq[Boolean], Int) => Unit): Unit =
    withOpeningGap(book = book) { run =>
      val members = run.source.build(run.parent, run.height, run.genesis, Seq.empty, 30.seconds.fromNow, maxTransactions = 8)
        .flatMap(_.members)
      val spent = members.flatMap(_.inputIds).toSet
      check(run.bookBoxes.map(b => spent(b.id.toString)), members.size)
    }

  it should "settle LIT swaps beside larger ERG limits resting away from the price" in
    // The ten ERG/LIT orders of mainnet height 1,945,156, and the seven the source offered then, where the ERG
    // limits outweighed the swaps
    Seq(LitLimits, Seq.empty).foreach { litLimits =>
      val book = LitSwaps ++ AwayTwaps ++ ErgLimits ++ litLimits
      settled(book) { (spent, _) => spent shouldBe Seq(true, true) ++ Seq.fill(book.size - 2)(false) }
    }

  it should "settle ERG swaps beside larger LIT limits resting away from the price" in
    settled(Seq(Swap(sellsErg = true, 13000000000L, 2960000000000L), Swap(sellsErg = true, 13000000000L, 2960000000000L)) ++ LitLimits) {
      (spent, _) => spent shouldBe Seq(true, true, false, false, false)
    }

  it should "cross a limit no venue quotes but the midpoint meets with a swap on the other side" in
    // 229.15 LIT per ERG: above what a venue gives 5 ERG after its fee, under the midpoint's 229.27 after the CoW fee
    settled(Seq(LitSwaps.head, Limit(sellsErg = true, 5000000000L, 1145750000000L, 5000000000L))) { (spent, _) =>
      spent shouldBe Seq(true, true)
    }

  it should "settle swaps beside a larger swap on the other side whose minimum nothing reaches" in
    settled(LitSwaps ++ Seq(Swap(sellsErg = true, 50000000000L, 13000000000000L), Swap(sellsErg = true, 1000000000L, 260000000000L))) {
      (spent, _) => spent shouldBe Seq(true, true, false, false)
    }

  it should "never reverse a routed batch: orders on the other side wait once one is in the block" in
    // The 1 ERG swap routes towards ERG, so the LIT swaps stay out though the 50 ERG swap never fills
    settled(LitSwaps ++ Seq(Swap(sellsErg = true, 50000000000L, 13000000000000L), Swap(sellsErg = true, 1000000000L, 200000000000L))) {
      (spent, _) => spent shouldBe Seq(false, false, false, true)
    }

  /** A stake at the floor a stake must keep, which cannot also give up a producer input. */
  private val ArbStakeFloor = transactions.batching.arb.ArbStake.MinStakeNanoErg

  /**
   * The opening-gap scenario: the hub prices LIT at 2 per ERG and a CL position at 2.375, one order
   * waits on the pair, and the wallet answers every selection with one 8 ERG producer box. `stakeValues`
   * are boxes at the producer's arb stake script.
   */
  private final case class GapRun(source: LD2ArbSource, parent: String, height: Int,
                                  genesis: stratum.CollateralData, producer: mutations.NodeWallet,
                                  producerBox: InputUTXO, orderBox: InputUTXO, hubBox: InputUTXO, clBox: InputUTXO,
                                  stakes: Seq[InputUTXO],
                                  selections: java.util.concurrent.atomic.AtomicInteger,
                                  avoided: java.util.concurrent.atomic.AtomicReference[Set[String]],
                                  avoidedTokens: java.util.concurrent.atomic.AtomicReference[Set[String]],
                                  limitBoxes: Seq[InputUTXO], buyLitHex: String, bookBoxes: Seq[InputUTXO])

  /**
   * Two confirmed limit orders selling LIT at Long.MaxValue nanoERG per raw unit. The first's full
   * minimum, 2 x Long.MaxValue, is larger than a Long, but a one-unit fill's is not. No fill of the
   * second fits: every fill but the whole sells at least 5 units, at Long.MaxValue / 2 each.
   */
  private def outsizedLimits(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, tokenY: ErgoId,
                             venue: ErgoId): Seq[InputUTXO] = {
    val owner = lender(ctx)
    val params = LD2Settlement.Params()
    def limit(left: Long, limitIn: Long, minFill: Long, tag: String) =
      inputAt(LD2Streams.fundLimit(scripts, contractOf(owner), owner.getAddress.getSigmaBoolean,
        LD2Streams.LimitTerms(Some(tokenY), None, left, Long.MaxValue, limitIn, minFill, 1000L,
          params.minLithosFeeErg, 0L, 0, 1, ctx.getHeight + 50, Vector(venue))), ctx, 0, tag * 32)
    Seq(limit(2L, 1L, 1L, "c1"), limit(10L, 2L, 5L, "c2"))
  }

  // With `secondPair`, no gap, and an ERG/token pool with an order on it. The wallet refuses to sign a transaction that
  // spends an LD2_BuyLit box while `refuseBuyLits` holds. Its producer box holds `walletTokens`. With a `book`, the hub has
  // about 2,020 ERG of depth and the position 4,050, at 229.956 LIT per ERG, and its orders wait instead of the one.
  private def withOpeningGap(stakeValues: Seq[Long] = Seq.empty, outsized: Boolean = false, secondPair: Boolean = false,
                             refuseBuyLits: () => Boolean = () => false,
                             walletTokens: Seq[Token] = Seq.empty, book: Seq[Waiting] = Seq.empty)(check: GapRun => Unit): Unit = {
    val (node, api, producer) = FakeNodeContext()
    when(api.unconfirmedTransactions(Paging(0, 33))).thenReturn(scala.util.Failure(new RuntimeException("unavailable")))
    val network = node.getNetwork
    val tokenY = LDHelpers.getTokenY(network)
    val settlementNft = ErgoId.create("72" * 32)
    val hubIds = LD2Scripts.FullRangeIds(ErgoId.create("44" * 32), ErgoId.create("45" * 32),
      ErgoId.create("46" * 32), None, tokenY)
    val settings = Configuration.from(Map(
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString
    ))
    val scripts = LD2ArbSource.configuredScripts(settings, network).get
    val hubScripts = scripts.fullRangePool(hubIds)
    val rent = 2L * Parameters.OneErg
    val erg = Parameters.OneErg
    val zero = ErgoValue.of(java.math.BigInteger.ZERO)
    val clId = ErgoId.create("52" * 32)
    val mintTxId = "5a" * 32
    val token2 = ErgoId.create("d7" * 32)
    val pool2Ids = LD2Scripts.FullRangeIds(ErgoId.create("47" * 32), ErgoId.create("48" * 32),
      ErgoId.create("49" * 32), None, token2)

    // The hub prices LIT at 2 per ERG and the CL position at 2.375, far outside the band.
    val (hubBox, clBox, clOwnerBox, clReqBox, singBox, emBox, cfgBox, orderBox, producerBox, tree, pool2Box, order2Box) =
      node.getClient.execute { ctx =>
        val protocol = ProtocolContracts(ctx)
        val lenderKey = lender(ctx)
        val (hubErg, hubLit) = if (book.nonEmpty) (2022963760532L, 465191722632226L) else (500L * erg, 1000L * erg)
        def rangeUtxo(ids: LD2Scripts.FullRangeIds) = UTXO(scripts.fullRange.guard, hubErg + rent,
          Seq(Token(ids.poolNft, 1L), Token(ids.tokenY, hubLit), Token(ids.provisionToken, 100L)),
          Seq(longs(LD2Genesis.DefaultFullRangePolicy: _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
            byteColls(Seq(Array.emptyByteArray, ids.tokenY.getBytes, ids.vaultNft.getBytes,
              ids.provisionToken.getBytes, scripts.fullRangePool(ids).provisionGuard.hashedPropBytes)),
            ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)))
        val hubUtxo = rangeUtxo(hubIds)
        val clUtxo = if (book.nonEmpty) UTXO(scripts.cl.guard, hubErg / 2 + rent, Seq(Token(clId, 2L), Token(tokenY, hubLit / 2)),
          Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
            ErgoValue.pairOf(ErgoValue.of(BigInt(hubErg / 2 * 3).bigInteger), ErgoValue.of(BigInt(hubLit / 2 * 3).bigInteger)),
            longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, tokenY.getBytes))))
        else UTXO(scripts.cl.guard, 80L * erg + rent, Seq(Token(clId, 2L), Token(tokenY, 160L * erg)),
          Seq(longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
            ErgoValue.pairOf(ErgoValue.of(BigInt(240L * erg).bigInteger),
              ErgoValue.of(BigInt((if (secondPair) 480L else 600L) * erg).bigInteger)),
            longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, tokenY.getBytes))))
        val clOwner = LDGenesisBuilder.nftBox(producer.contract, clId, "CL", "Spec position")
        val hubIn = inputAt(hubUtxo, ctx, 1, "b1" * 32)
        val clIn  = inputAt(clUtxo, ctx, 1, mintTxId)
        val clOwnerIn = inputAt(clOwner, ctx, 0, mintTxId)
        val clReq = toIndexed(clIn).copy(
          box = toIndexed(clIn).box.copy(boxId = clId.toString, ergoTree = scripts.positionMint.ergoTreeHex),
          spentTransactionId = Some(mintTxId)
        )
        val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
          longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(scripts.poolTypes),
          bytes(scripts.settlementOpHashes),
          ErgoValue.pairOf(ErgoValue.of(ctx.getHeight - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
          bytes(Array.fill[Byte](32)(0)))), ctx, 0, "b2" * 32)
        val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg, Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
          Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))), ctx, 0, "b3" * 32)
        val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
        val ordBox = inputAt(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
          LD2Orders.Terms(None, Some(tokenY), 10L * erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0, ctx.getHeight + 50,
            Vector(hubIds.poolNft, clId))), ctx, 5, "b4" * 32)
        val prodIn = inputAt(UTXO(producer.contract, 8L * erg, walletTokens), ctx, 6, "b5" * 32)
        val pool2In = inputAt(rangeUtxo(pool2Ids), ctx, 1, "b8" * 32)
        val ord2Box = inputAt(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
          LD2Orders.Terms(None, Some(token2), 10L * erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0, ctx.getHeight + 50,
            Vector(pool2Ids.poolNft))), ctx, 5, "b9" * 32)
        val t = treeWith((Seq(hubIn, clIn) ++ Seq(pool2In).filter(_ => secondPair)).map(in => in.id.getBytes -> in.bytes))
        (hubIn, clIn, clOwnerIn, clReq, singIn, emIn, cfgIn, ordBox, prodIn, t, pool2In, ord2Box)
      }

    val digest = tree.digest
    val rootedClient = clientWithRoot(digest)
    val rootedNode = mock[configs.NodeContext]
    when(rootedNode.candidateTracker).thenReturn(None)
    when(rootedNode.getClient).thenReturn(rootedClient)
    when(rootedNode.getNodeApi).thenReturn(api)
    val wallet = org.mockito.Mockito.spy(producer)
    org.mockito.Mockito.doAnswer(new org.mockito.stubbing.Answer[SignedTransaction] {
      override def answer(call: org.mockito.invocation.InvocationOnMock): SignedTransaction = {
        val tx = call.getArgument[UnsignedTransaction](0)
        if (refuseBuyLits() && tx.getInputs.asScala.exists(InputUTXO(_).contract.ergoTreeHex == scripts.buyLit.ergoTreeHex))
          throw new IllegalStateException("no batch may spend this LD2_BuyLit box")
        call.callRealMethod().asInstanceOf[SignedTransaction]
      }
    }).when(wallet).sign(org.mockito.ArgumentMatchers.any[UnsignedTransaction])
    when(rootedNode.getNodeWallet).thenReturn(wallet)
    when(rootedNode.getNetwork).thenReturn(network)

    rootedClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val parent = LD2CandidateContext.parentId(ctx)
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val vaultIn = inputAt(UTXO(hubScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(hubIds.vaultNft, 1L)),
        Seq(zero, zero)), ctx, 0, "b6" * 32)
      val mintTx = IndexedTransaction(mintTxId, Seq(clReqBox), Seq.empty,
        Seq(toIndexed(clOwnerBox), toIndexed(clBox)), clBox.input.getCreationHeight, 100, "ff" * 32, 0L, 0, 0L, 100)

      def stubConfirmedSingleton(nft: ErgoId, box: InputUTXO): Unit =
        when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(toIndexed(box))))
      stubConfirmedSingleton(settlementNft, singBox)
      stubConfirmedSingleton(scripts.protocol.emissionNft, emBox)
      stubConfirmedSingleton(scripts.protocol.configNft, cfgBox)
      stubConfirmedSingleton(hubIds.poolNft, hubBox)
      stubConfirmedSingleton(hubIds.vaultNft, vaultIn)
      stubConfirmedSingleton(pool2Ids.vaultNft, inputAt(UTXO(scripts.fullRangePool(pool2Ids).vault, LDHelpers.VAULT_MIN,
        Seq(Token(pool2Ids.vaultNft, 1L)), Seq(zero, zero)), ctx, 0, "ba" * 32))
      // The pool's creation request at stage 0, spent in a confirmed transaction
      val request2 = toIndexed(inputAt(UTXO(scripts.fullRangeCreate, erg, Seq.empty, Seq(ErgoValue.of(0), ErgoValue.of(0),
        ErgoValue.of(0), longs(0L))), ctx, 0, "bb" * 32))
      when(api.indexedBoxById(pool2Ids.poolNft.toString)).thenReturn(Success(Some(request2.copy(
        box = request2.box.copy(boxId = pool2Ids.poolNft.toString), spentTransactionId = Some("bc" * 32)))))
      when(api.indexedTransactionById("bc" * 32)).thenReturn(Success(Some(
        IndexedTransaction("bc" * 32, Seq.empty, Seq.empty, Seq.empty, 1, 100, "ff" * 32, 0L, 0, 0L, 100))))
      val pools  = Vector(hubBox) ++ Vector(pool2Box).filter(_ => secondPair)
      val bookBoxes = book.zipWithIndex.map { case (o, i) =>
        val owner = lender(ctx)
        val (in, out) = if (o.sellsErg) (None, Some(tokenY)) else (Some(tokenY), None)
        val (fee, venues, expiry) = (LD2Settlement.Params().minLithosFeeErg, Vector(hubIds.poolNft, clId), ctx.getHeight + 500)
        val (to, cancel) = (contractOf(owner), owner.getAddress.getSigmaBoolean)
        val box = o match {
          case s: Swap => LD2Orders.fund(scripts, to, cancel, LD2Orders.Terms(in, out, s.amount, s.minOut, 200L, fee, 0L, 0, expiry, venues))
          case t: Twap => LD2Streams.fund(scripts, to, cancel,
            LD2Streams.Terms(in, out, t.amount, t.minOut, 200L, fee, 0L, 48, 0, 5, expiry, venues))
          case l: Limit => LD2Streams.fundLimit(scripts, to, cancel,
            LD2Streams.LimitTerms(in, out, l.amount, l.minOut, l.amount, l.minFill, 200L, fee, 0L, 0, 1, expiry, venues))
        }
        inputAt(box, ctx, i, "e0" * 32)
      }
      val (bookSwaps, bookStreams) = bookBoxes.partition(_.contract == scripts.order)
      val orders = if (book.nonEmpty) bookSwaps.toVector else Vector(orderBox) ++ Vector(order2Box).filter(_ => secondPair)
      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(clBox))))
      // The full-range scan also finds the configured hub, which keeps its own path.
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(pools.map(toIndexed)))
      when(api.indexedBoxById(clId.toString)).thenReturn(Success(Some(clReqBox)))
      when(api.indexedTransactionById(mintTxId)).thenReturn(Success(Some(mintTx)))
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(orders.map(toIndexed)))
      Seq(SortDirection.Asc, SortDirection.Desc).foreach { direction =>
        when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), direction,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      }
      val orderedVenues = (pools :+ clBox).sortBy(_.tokens.head.id.toString)
      val proofBytes = tree.lookUp(orderedVenues.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      when(api.boxesBinaryProof(orderedVenues.map(_.id.toString)))
        .thenReturn(Success(Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(proofBytes), Hex.toHexString(digest)))))
      val status = mock[NodeInfo]
      when(status.bestFullHeaderId).thenReturn(Some(parent))
      when(api.info()).thenReturn(Success(status))

      val selections = new java.util.concurrent.atomic.AtomicInteger(0)
      val avoided = new java.util.concurrent.atomic.AtomicReference(Set.empty[String])
      val avoidedTokens = new java.util.concurrent.atomic.AtomicReference(Set.empty[String])
      val walletActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case s: SelectInputs =>
            selections.incrementAndGet()
            avoided.set(s.avoidIds)
            avoidedTokens.set(s.avoidTokens)
            sender() ! WalletInputs(Seq(producerBox), s.reservationId)
          case h: HoldReservationForCandidate => sender() ! ReservationHeldForCandidate(h.reservationId, accepted = true)
          case _: ReleaseInputs => ()
        }
      }))

      val stakeContract = arbitrage.contracts.ArbStakeContract.forKey(producer.p2pk.getPublicKey)
      val stakes = stakeValues.zipWithIndex.map { case (value, i) =>
        inputAt(UTXO(stakeContract, value), ctx, i, "b7" * 32)
      }

      val limits = if (outsized) outsizedLimits(ctx, scripts, tokenY, hubIds.poolNft) else bookStreams
      when(api.unspentBoxesByErgoTree(scripts.streamOrder.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(limits.map(toIndexed)))

      val source = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(source.prepare(parent), 10.seconds)
      check(GapRun(source, parent, height, genesis, producer, producerBox, orderBox, hubBox, clBox, stakes,
        selections, avoided, avoidedTokens, limits, scripts.buyLit.ergoTreeHex, bookBoxes))
    }
  }

  it should "list the V1 hub over a configured ErgoDEX pool on ERG/LIT, clear same-direction orders through it, preserve page-1 orders on page-2 failure, and respect budgetOverride" in {
    val (node, api, producer) = FakeNodeContext()
    when(api.unconfirmedTransactions(Paging(0, 33))).thenReturn(scala.util.Failure(new RuntimeException("unavailable")))
    val network = node.getNetwork
    val litId = LDHelpers.getTokenY(network)
    val settlementNft = ErgoId.create("71" * 32)
    val hubIds = LD2Scripts.FullRangeIds(
      poolNft = ErgoId.create("41" * 32),
      vaultNft = ErgoId.create("42" * 32),
      provisionToken = ErgoId.create("43" * 32),
      tokenX = None,
      tokenY = litId
    )
    val ergoDexNft = ErgoId.create("82" * 32)
    val settings = Configuration.from(Map(
      "batching.arb.lithosdexV2.settlementNft" -> settlementNft.toString,
      "batching.arb.lithosdexV2.poolNft" -> hubIds.poolNft.toString,
      "batching.arb.lithosdexV2.vaultNft" -> hubIds.vaultNft.toString,
      "batching.arb.lithosdexV2.provisionToken" -> hubIds.provisionToken.toString,
      "lithosdex-v2.settlement.listV1Hub" -> true,
      "lithosdex-v2.settlement.legacyVenues" -> Seq(s"$ergoDexNft:2")
    ))
    val scripts = LD2ArbSource.configuredScripts(settings, network).get
    val hubScripts = scripts.fullRangePool(hubIds)
    val rent = 2L * Parameters.OneErg
    val erg = Parameters.OneErg
    val litPerErg = 18L
    val zero = ErgoValue.of(java.math.BigInteger.ZERO)
    val clId = ErgoId.create("51" * 32)
    val mintTxId = "59" * 32

    val (hubBox, clBox, clOwnerBox, clReqBox, v1Box, ergoDexBox, singBox, emBox, cfgBox,
      orders, prodIn, tree) = node.getClient.execute { ctx =>
      val protocol = ProtocolContracts(ctx)
      val lenderKey = lender(ctx)
      val legN2t = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 2) }", Seq.empty[work.lithos.mutations.Mutator])
      val legT2t = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 3) }", Seq.empty[work.lithos.mutations.Mutator])
      val v1Contract = Contract.fromErgoScript(network, ConstantsBuilder.empty(), "{ sigmaProp(HEIGHT > 4) }", Seq.empty[work.lithos.mutations.Mutator])
      val vTypes = scripts.poolTypes ++ Vector(legN2t.hashedPropBytes, legT2t.hashedPropBytes, v1Contract.hashedPropBytes)

      val hubUtxo = UTXO(scripts.fullRange.guard, 539L * erg + rent,
        Seq(Token(hubIds.poolNft, 1L), Token(litId, 539L * litPerErg * erg), Token(hubIds.provisionToken, 100L)),
        Seq(longs(LD2Genesis.DefaultFullRangePolicy: _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
          byteColls(Seq(Array.emptyByteArray, litId.getBytes, hubIds.vaultNft.getBytes,
            hubIds.provisionToken.getBytes, hubScripts.provisionGuard.hashedPropBytes)),
          ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY)))
      val clUtxo = UTXO(scripts.cl.guard, 77L * erg + rent, Seq(Token(clId, 2L), Token(litId, 77L * litPerErg * erg)),
        Seq(longs(9700L, 9980L, 15L, LDHelpers.MIN_RENT, 5000L),
          ErgoValue.pairOf(ErgoValue.of(BigInt(5L * 77L * erg).bigInteger), ErgoValue.of(BigInt(5L * 77L * litPerErg * erg).bigInteger)),
          longs(0L, 0L, rent), byteColls(Seq(Array.emptyByteArray, litId.getBytes))))
      val clOwner = LDGenesisBuilder.nftBox(producer.contract, clId, "CL", "Seq position")
      val hubIn = inputAt(hubUtxo, ctx, 1, "e1" * 32)
      val clIn  = inputAt(clUtxo, ctx, 1, mintTxId)
      val clOwnerIn = inputAt(clOwner, ctx, 0, mintTxId)
      val clReq = toIndexed(clIn).copy(
        box = toIndexed(clIn).box.copy(boxId = clId.toString, ergoTree = scripts.positionMint.ergoTreeHex),
        spentTransactionId = Some(mintTxId)
      )
      val v1In = inputAt(UTXO(v1Contract, 849L * erg,
        Seq(Token(LDHelpers.getPoolNFT(network), 1L), Token(litId, 849L * litPerErg * erg), Token(ErgoId.create("84" * 32), 1000L)),
        Seq(ErgoValue.of(1000L), longs(9985L, 15L, 15L), longs(0L, 0L), zero, zero)), ctx, 0, "e2" * 32)
      val dexIn = inputAt(UTXO(legN2t, 246L * erg,
        Seq(Token(ergoDexNft, 1L), Token(ErgoId.create("85" * 32), 1000L), Token(litId, 246L * litPerErg * erg)),
        Seq(ErgoValue.of(996))), ctx, 0, "e3" * 32)
      val singIn = inputAt(UTXO(scripts.settlement, erg, Seq(Token(settlementNft, 1L)), Seq(
        longs(LD2Settlement.Params().toSeq: _*), byteColls(Seq.empty), byteColls(vTypes),
        bytes(scripts.settlementOpHashes),
        ErgoValue.pairOf(ErgoValue.of(ctx.getHeight - 1), bytes(LD2Settlement.stateHash(Seq.empty))),
        bytes(Array.fill[Byte](32)(0)))), ctx, 0, "e4" * 32)
      val emIn = inputAt(UTXO(lfsm.ScriptGenerator.mkSigTrue(ctx), erg,
        Seq(Token(scripts.protocol.emissionNft, 1L), Token(ErgoId.create("c9" * 32), 1000L)),
        Seq(ErgoValue.of(7), byteColls(Seq(contractOf(lenderKey).hashedPropBytes)), ErgoValue.of(0L), ErgoValue.of(0L))), ctx, 0, "e5" * 32)
      val cfgIn = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      // 8 same-direction 2 ERG orders. Beside an untraded ErgoDEX pool a batch of them would stop at about
      // 3.9 ERG, where the V2 pools leave its price band. With the V1 hub alone on the pair one batch takes all 16 ERG.
      val ords = (0 until 8).map { j =>
        inputAt(LD2Orders.fund(scripts, contractOf(lenderKey), lenderKey.getAddress.getSigmaBoolean,
          LD2Orders.Terms(None, Some(litId), 2L * erg, 1L, 1000L, LD2Settlement.Params().minLithosFeeErg, 0L, 0,
            ctx.getHeight + 50, Vector(hubIds.poolNft))), ctx, j, "e6" * 32)
      }.toVector
      val pIn = inputAt(UTXO(producer.contract, 20L * erg), ctx, 0, "e7" * 32)
      val allVenues = Vector(hubIn, clIn, v1In, dexIn)
      val t = treeWith(allVenues.map(in => in.id.getBytes -> in.bytes))
      (hubIn, clIn, clOwnerIn, clReq, v1In, dexIn, singIn, emIn, cfgIn, ords, pIn, t)
    }

    val digest = tree.digest
    val rootedClient = clientWithRoot(digest)
    val rootedNode = mock[configs.NodeContext]
    when(rootedNode.candidateTracker).thenReturn(None)
    when(rootedNode.getClient).thenReturn(rootedClient)
    when(rootedNode.getNodeApi).thenReturn(api)
    when(rootedNode.getNodeWallet).thenReturn(producer)
    when(rootedNode.getNetwork).thenReturn(network)

    rootedClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val parent = LD2CandidateContext.parentId(ctx)
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      val vaultIn = inputAt(UTXO(hubScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(hubIds.vaultNft, 1L)),
        Seq(zero, zero)), ctx, 0, "e8" * 32)
      val mintTx = IndexedTransaction(mintTxId, Seq(clReqBox), Seq.empty,
        Seq(toIndexed(clOwnerBox), toIndexed(clBox)), clBox.input.getCreationHeight, 100, "ff" * 32, 0L, 0, 0L, 100)

      def stubConfirmedSingleton(nft: ErgoId, box: InputUTXO): Unit =
        when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(toIndexed(box))))
      stubConfirmedSingleton(settlementNft, singBox)
      stubConfirmedSingleton(scripts.protocol.emissionNft, emBox)
      stubConfirmedSingleton(scripts.protocol.configNft, cfgBox)
      stubConfirmedSingleton(hubIds.poolNft, hubBox)
      stubConfirmedSingleton(hubIds.vaultNft, vaultIn)
      stubConfirmedSingleton(ergoDexNft, ergoDexBox)
      stubConfirmedSingleton(LDHelpers.getPoolNFT(network), v1Box)
      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(clBox))))
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(toIndexed(hubBox))))
      when(api.indexedBoxById(clId.toString)).thenReturn(Success(Some(clReqBox)))
      when(api.indexedTransactionById(mintTxId)).thenReturn(Success(Some(mintTx)))
      Seq(scripts.streamOrder, scripts.chainOrder, scripts.chainSurplus, scripts.buyLit, scripts.feeAuction).foreach { c =>
        Seq(SortDirection.Asc, SortDirection.Desc).foreach { dir =>
          when(api.unspentBoxesByErgoTree(c.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), dir,
            MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
        }
      }

      // Page 0 has 100 boxes (3 live orders + 97 junk); page 1 fails permanently -> page 0 orders survive!
      val junk = UTXO(scripts.order, Parameters.MinFee)
      val page0 = orders.map(toIndexed) ++ Vector.tabulate(utils.PagedScan.PageSize - orders.size)(i =>
        toIndexed(inputAt(junk, ctx, i, "e9" * 32)))
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(page0))
      when(api.unspentBoxesByErgoTree(scripts.order.ergoTreeHex, Paging(utils.PagedScan.PageSize, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions(excludeMempoolSpent = true)))
        .thenReturn(scala.util.Failure(new RuntimeException("transient page 1 fault")))

      Seq(SortDirection.Asc, SortDirection.Desc).foreach { direction =>
        when(api.unspentBoxesByErgoTree(scripts.rollupFeeBox.ergoTreeHex, Paging(0, utils.PagedScan.PageSize), direction,
          MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      }
      // The proof covers the venues listed, which leave out the ErgoDEX pool.
      val orderedVenues = Vector(hubBox, clBox, v1Box).sortBy(_.tokens.head.id.toString)
      val proofBytes = tree.lookUp(orderedVenues.map(_.id.getBytes): _*).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
      when(api.boxesBinaryProof(orderedVenues.map(_.id.toString)))
        .thenReturn(Success(Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(proofBytes), Hex.toHexString(digest)))))
      val status = mock[NodeInfo]
      when(status.bestFullHeaderId).thenReturn(Some(parent))
      when(api.info()).thenReturn(Success(status))

      val walletActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case s: SelectInputs => sender() ! WalletInputs(Seq(prodIn), s.reservationId)
          case h: HoldReservationForCandidate => sender() ! ReservationHeldForCandidate(h.reservationId, accepted = true)
          case _: ReleaseInputs => ()
        }
      }))

      val source = LD2ArbSource.configured(settings, rootedNode, walletActor, budget).get
      Await.result(source.prepare(parent), 10.seconds)

      // Page-1 failure was surfaced via telemetry AND all 3 page-0 orders survived!
      val prepMetrics = source.lastPreparationMetrics.get
      prepMetrics.feeReads.map(_.pages) shouldBe Vector(1, 1)
      prepMetrics.auctionReads.map(_.pages) shouldBe Vector(1, 1)
      (prepMetrics.feeReads ++ prepMetrics.auctionReads).forall(_.complete) shouldBe true
      prepMetrics.incompletePages shouldBe 1
      prepMetrics.revalidated should be >= 1

      val bundles = source.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow, maxTransactions = 10)
      bundles should have size 1
      val members = bundles.head.members
      def filledBy(chain: Seq[CandidateTx]): Int = {
        val spent = chain.flatMap(_.inputIds).toSet
        orders.count(o => spent(o.id.toString))
      }
      members(1).inputIds should contain(v1Box.id.toString)
      members.flatMap(_.inputIds) should not contain ergoDexBox.id.toString
      filledBy(members.take(2)) shouldBe orders.size

      // Tight budgetOverride sizes the settlement chain to fit inside the override instead of exceeding it.
      val tightCap = members.take(2).map(_.sizeBytes.toLong).sum - 1L
      val tightBundles = source.build(parent, height, genesis, Seq.empty, 15.seconds.fromNow,
        maxTransactions = 10, budgetOverride = Some(CandidateBudget(tightCap, budget.maxCost)))
      tightBundles should have size 1
      tightBundles.head.members.map(_.sizeBytes.toLong).sum should be <= tightCap
      filledBy(tightBundles.head.members) should (be >= 1 and be < orders.size)
    }
  }

  private def clientWithRoot(digest: Array[Byte]): ErgoClient = {
    def read(name: String): String = {
      val s = Source.fromResource("mockwebserver/node_responses/" + name)
      try s.mkString finally s.close()
    }
    val headers  = new JsonParser().parse(read("response_LastHeaders_v6.json")).getAsJsonArray
    val nodeInfo = read("response_NodeInfo_v6.json")
    val height   = new JsonParser().parse(nodeInfo).getAsJsonObject.get("fullHeight").getAsInt
    val tip      = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == height).get
    tip.addProperty("stateRoot", Hex.toHexString(digest))
    new FileMockedErgoClient(Seq(nodeInfo, headers.toString).asJava, Seq.empty[String].asJava, true)
  }

  private def toIndexed(box: InputUTXO): IndexedBox = {
    val input = box.input
    IndexedBox(NodeBox(box.id.toString, input.getTransactionId, box.value, input.getTransactionIndex,
      input.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex))), "", input.getCreationHeight, 0L)
  }

  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def bytes(values: Array[Byte]) = ErgoValue.of(Colls.fromArray(values), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
