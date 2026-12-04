package transactions.batching.lithosdex

import akka.actor.{Actor, ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import com.google.gson.{JsonArray, JsonObject, JsonParser}
import configs.{CandidateConfig, NodeContext}
import contracts.specs.emission.EmissionSpecBase
import lfsm.LFSMHelpers
import lithosdex.{LDGenesisBuilder, LDHelpers}
import lithosdex.contracts.LDContracts
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Custody, LD2Genesis, LD2Orders, LD2Swaps}
import mining.{BlockPackage, CandidateTxBuilder}
import node.NodeApi
import node.model._
import node.rest.NodeCodecs
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.scalaLongType
import org.ergoplatform.sdk.ErgoId
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import sigma.Colls
import state.synchronization.CompleteMempool
import support.FakeNodeContext
import transactions.ProtocolContracts
import transactions.candidate.{CandidateBudget, CandidateBundle, CandidateCapital, CandidateTopUp}
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.engine.wallet.EngineWalletMessages._
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.io.Source
import scala.util.Success

class LD2ArbSourceSpec extends TestKit(ActorSystem("LD2ArbSourceSpec"))
  with AnyFlatSpecLike with EmissionSpecBase with MockitoSugar with BeforeAndAfterAll {
  private implicit val worker: scala.concurrent.ExecutionContext = system.dispatcher
  private val budget = CandidateBudget(10000L, 100000L)

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  "The V2 candidate source" should "sign a close using node proof bytes and the production genesis outputs" in {
    val (node, api, producer) = FakeNodeContext()
    node.getClient.execute { ctx =>
      val height = ctx.getHeight + 1
      val protocol = ProtocolContracts(ctx)
      val (emitted, public, split) = emissionAt(0, litSupply)
      val collateral = inputAt(collateralUTXO(ctx, lender(ctx), lit = emitted + LFSMHelpers.PERMIT_FLOOR, pub = public,
        founderSplit = split, rollupHash = protocol.holding.hashedPropBytes, contract = protocol.collateral), ctx, 0)
      val genesis = new CandidateTxBuilder(producer, api, CandidateConfig.Default).buildGenesis(ctx, collateral, height)
      genesis.beaconOutput.get.input.getCreationHeight shouldBe height
      genesis.holdingOutput.get.input.getCreationHeight shouldBe ctx.getHeight

      val network = ctx.getNetworkType
      val tokenY = LDHelpers.getTokenY(network)
      val legacy = LDContracts(LDHelpers.getPoolNFT(network), LDHelpers.getVaultNFT(network),
        LDHelpers.getProvToken(network), network)
      val deployment = LD2Contracts.HubDeployment(ErgoId.create("41" * 32), ErgoId.create("42" * 32),
        ErgoId.create("43" * 32))
      val settings = Configuration.from(Map(
        "batching.arb.lithosdexV2.poolNft" -> deployment.poolNft.toString,
        "batching.arb.lithosdexV2.vaultNft" -> deployment.vaultNft.toString,
        "batching.arb.lithosdexV2.provisionToken" -> deployment.provisionToken.toString
      ))
      val cfg = LD2ArbSource.configuredProtection(settings, network)
      val hub = LD2ArbSource.configuredHub(settings, node).get
      val defaultHub = new LD2Contracts.Hub(deployment.poolNft, deployment.vaultNft, deployment.provisionToken, tokenY, network)
      defaultHub.pool.guard shouldBe hub.pool.guard
      val cl = new LD2Contracts.CL(tokenY, network, Some(cfg))
      val poolSeed = LD2Genesis.HubSeed(100L * Parameters.OneErg, 200L * Parameters.OneErg, 2L * Parameters.OneErg)
      val zero = ErgoValue.of(java.math.BigInteger.ZERO)
      val pendingErg = Parameters.MinFee
      val accErg = ErgoValue.of((LDHelpers.SCALE * pendingErg / LDHelpers.GENESIS_SUPPLY).bigInteger)
      val pool = inputAt(UTXO(hub.pool.guard, poolSeed.realX + poolSeed.rentBuffer + pendingErg,
        Seq(Token(hub.poolNft, 1L), Token(tokenY, poolSeed.realY), Token(hub.provisionToken, 100L)),
        Seq(ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY), longColl(poolSeed.policy: _*),
          longColl(pendingErg, 0L, poolSeed.rentBuffer), ErgoValue.pairOf(accErg, zero),
          ErgoValue.pairOf(longColl(0L, 0L, 0L), bytesValue(Array.emptyByteArray)))), ctx, 1)
      val venue = inputAt(LDGenesisBuilder.n2tPool(legacy, LDGenesisBuilder.N2TSeed(
        tokenY, 500L * Parameters.OneErg, 500L * Parameters.OneErg)), ctx, 2)
      val vault = inputAt(UTXO(hub.feeVault, LDHelpers.VAULT_MIN, Seq(Token(hub.vaultNft, 1L)), Seq(zero, zero)), ctx, 3)
      val config = configInput(ctx, configBox(ctx, enforcerScript(ctx), protocol.holding.hashedPropBytes))
      val producerInput = inputAt(UTXO(producer.contract, Parameters.OneErg), ctx, 4)
      val customerFunding = inputAt(UTXO(producer.contract, 6L * Parameters.OneErg), ctx, 5)

      val bands = Seq(1, 4).zipWithIndex.map { case (price, index) =>
        val erg = 50L * Parameters.OneErg
        val lit = price * erg
        val positionId = ErgoId.create(f"${0x51 + index}%02x" * 32)
        inputAt(UTXO(cl.pool.guard, erg + poolSeed.rentBuffer, Seq(Token(positionId, 2L), Token(tokenY, lit)),
          Seq(longColl(9955L, 9955L, 15L, 7500L, 6000L, LDHelpers.MIN_RENT),
            ErgoValue.pairOf(ErgoValue.of(BigInt(erg).bigInteger), ErgoValue.of(BigInt(lit).bigInteger)),
            longColl(0L, 0L, poolSeed.rentBuffer), longColl(0L, 0L, 0L), bytesValue(Array.emptyByteArray))), ctx, 10 + index)
      }
      val orderScript = LD2Orders.contract(network, tokenY)
      val parentPool = LD2Swaps.hub(pool, hub).get
      val orderWallet = contractOf(lender(ctx))
      def customer(index: Int, bid: Long, sellsErg: Boolean): InputUTXO = {
        val amount = Parameters.OneErg * (if (sellsErg) 1L else 2L)
        val terms = LD2Orders.Terms(sellsErg, amount, 1L, Parameters.MinFee, bid * Parameters.MinFee,
          openerOnly = false, 0, height + 5)
        inputAt(LD2Orders.fund(orderScript, parentPool, orderWallet, terms), ctx, index)
      }
      val highBid = customer(6, 9L, sellsErg = true)
      val opposite = customer(7, 2L, sellsErg = false)
      val nextBid = customer(8, 6L, sellsErg = true)
      val states = (Seq(pool, venue, vault, config, collateral, producerInput, customerFunding, highBid, opposite,
        nextBid) ++ bands)
        .sortBy(_.id.toString)
      // The node seeds a test UTXO store in box ID order. Use the identical insertion order for its proofs.
      val tree = treeWith(states.map(box => box.id.getBytes -> box.bytes))
      val nodeInfo = new JsonParser().parse(resource("response_NodeInfo_v6.json")).getAsJsonObject
      val headers = new JsonParser().parse(resource("response_LastHeaders_v6.json")).getAsJsonArray
      val header = headers.iterator().asScala.map(_.getAsJsonObject).find(_.get("height").getAsInt == ctx.getHeight).get
      LD2CandidateContext.parentId(ctx) shouldBe header.get("id").getAsString
      header.addProperty("stateRoot", Hex.toHexString(tree.digest))
      def client() = new FileMockedErgoClient(Seq(nodeInfo.toString, headers.toString).asJava, Seq.empty[String].asJava, true)
      val parent = client().execute[String](ctx => LD2CandidateContext.parentId(ctx))
      header.addProperty("id", parent)
      val status = NodeCodecs.info(nodeInfo).copy(bestFullHeaderId = Some(parent))
      when(api.info()).thenReturn(Success(status))
      (pool +: bands).foreach { box =>
        val proof = tree.lookUp(box.id.getBytes).proof.ergoValue.getValue.asInstanceOf[sigma.Coll[Byte]].toArray
        when(api.boxesBinaryProof(Seq(box.id.toString))).thenReturn(Success(
          Some(BoxesBinaryProof(Seq.empty, Hex.toHexString(proof), Hex.toHexString(tree.digest)))))
      }
      Seq(hub.poolNft -> pool, hub.vaultNft -> vault, legacy.poolNFT -> venue, cfg.configNft -> config).foreach {
        case (nft, box) => when(api.unspentBoxesByTokenId(nft.toString, Paging(0, 2), SortDirection.Desc,
          MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq(indexed(box))))
      }
      val wrapped = mock[NodeContext]
      when(wrapped.getNetwork).thenReturn(network)
      when(wrapped.getClient).thenReturn(client())
      when(wrapped.getNodeApi).thenReturn(api)
      when(wrapped.getNodeWallet).thenReturn(producer)
      val funding = TestProbe()
      val source = new LD2ArbSource(wrapped, funding.ref, hub, legacy, cfg.configNft, budget, 2L * Parameters.MinFee)
      when(api.info()).thenReturn(Success(status), Success(status.copy(bestFullHeaderId = Some("01" * 32))))
      Await.result(source.prepare(parent), 10.seconds)
      source.build(parent, height, genesis, Seq.empty, 1.second.fromNow) shouldBe None
      funding.expectNoMessage(100.millis)
      when(api.info()).thenReturn(Success(status))
      Await.result(source.prepare(parent), 10.seconds)

      val conflicting = CandidateBundle(Vector(CandidateTx("competing-legacy-swap", "{}", "swap", Set(venue.id.toString))))
      source.build(parent, height, genesis, Seq(conflicting), 4.seconds.fromNow) shouldBe None
      source.build("01" * 32, height + 1, genesis, Seq.empty, 4.seconds.fromNow) shouldBe None
      val started = System.nanoTime()
      val attempt = scala.concurrent.Future(source.build(parent, height, genesis, Seq.empty, 10.seconds.fromNow))
      val selection = funding.expectMsgType[SelectInputs]
      selection.confirmedOnly shouldBe true
      selection.requiredTree shouldBe Some(producer.contract.ergoTreeHex)
      funding.reply(WalletInputs(Seq(producerInput), selection.reservationId))
      funding.expectMsg(HoldReservationForCandidate(selection.reservationId))
      funding.reply(ReservationHeldForCandidate(selection.reservationId, accepted = true))
      val signed = Await.result(attempt, 10.seconds).get.members.head
      val collectMs = (System.nanoTime() - started) / 1000000L
      val decoded = NodeCodecs.transaction(new JsonParser().parse(signed.json).getAsJsonObject)
      decoded.inputs.map(_.boxId) shouldBe Seq(venue.id.toString, pool.id.toString, producerInput.id.toString)
      decoded.dataInputs.map(_.boxId) shouldBe Seq(genesis.beaconOutput.get.id.toString, config.id.toString,
        genesis.holdingOutput.get.id.toString)
      val pkg = BlockPackage(height, genesis, CandidateBundle.select(Seq(CandidateBundle(Vector(signed))), 1, budget),
        parentId = parent)
      pkg.allTxs shouldBe Seq(genesis.txJSON, signed.json)
      CandidateBundle.select(Seq(conflicting, CandidateBundle(Vector(signed))), 2, budget).map(_.id) shouldBe
        Vector(conflicting.members.head.id)
      source.build(parent, height, genesis, Seq.empty, 4.seconds.fromNow).get.members.head.id shouldBe signed.id
      source.build(parent, height + 1, genesis, Seq.empty, 4.seconds.fromNow) shouldBe None
      source.build(parent, height, genesis, Seq(conflicting), 4.seconds.fromNow) shouldBe None
      status.parameters.maxBlockCost.toLong should be > signed.cost
      status.parameters.maxBlockSize should be > signed.sizeBytes
      info(s"protected close: ${signed.sizeBytes} bytes, ${signed.cost} evaluator cost, ${collectMs} ms including fixture wallet replies")

      when(api.unspentBoxesByErgoTree(orderScript.ergoTreeHex, Paging(0, 64), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq(nextBid, opposite, highBid).map(indexed)))
      val customerSource = new LD2ArbSource(wrapped, funding.ref, hub, legacy, cfg.configNft,
        CandidateBudget(64000L, 500000L), 2L * Parameters.MinFee, customerOrdersEnabled = true)
      Await.result(customerSource.prepare(parent), 10.seconds)
      val customerAttempt = scala.concurrent.Future(
        customerSource.build(parent, height, genesis, Seq(conflicting), 10.seconds.fromNow, maxTransactions = 2)
      )
      val customerSelection = funding.expectMsgType[SelectInputs]
      funding.reply(WalletInputs(Seq(producerInput), customerSelection.reservationId))
      funding.expectMsg(HoldReservationForCandidate(customerSelection.reservationId))
      funding.reply(ReservationHeldForCandidate(customerSelection.reservationId, accepted = true))
      val customerBundle = Await.result(customerAttempt, 10.seconds).get
      customerBundle.members.map(_.kind) shouldBe Vector.fill(2)(LD2ArbSource.CustomerKind)
      customerBundle.members.head.inputIds shouldBe Set(pool.id, highBid.id, opposite.id, producerInput.id).map(_.toString)
      customerBundle.members(1).inputIds should contain(nextBid.id.toString)
      val continuation = NodeCodecs.transaction(new JsonParser().parse(customerBundle.members(1).json).getAsJsonObject)
      continuation.dataInputs.map(_.boxId) should contain(pool.id.toString)
      val customerBytes = customerBundle.members.map(_.sizeBytes).sum
      val customerCost = customerBundle.members.map(_.cost).sum
      info(s"customer open and continuation: $customerBytes bytes, $customerCost evaluator cost")

      val issued = customerBundle.capital
      issued.size shouldBe 2
      val feeGuard = LD2Contracts.rollupFee(network, cfg)
      all(issued.map(_.box.contract)) shouldBe feeGuard
      val tokenReceipt = issued.find(_.tokens.nonEmpty).get
      val converted = customerSource.buildFees(parent, height, genesis, Seq.empty, Seq(customerBundle),
        1, 10.seconds.fromNow).get
      val conversionTx = converted.members.head
      conversionTx.inputIds shouldBe Set(venue.id.toString, tokenReceipt.outputId)
      converted.packageParents shouldBe Seq(tokenReceipt.parentTxId)
      val proceeds = converted.capital.head
      proceeds.tokens shouldBe empty
      proceeds.value should be > tokenReceipt.value
      val nativeReceipts = issued.filter(_.tokens.isEmpty).toVector :+ proceeds
      val topUp = CandidateTopUp.build(ctx, producer, genesis, CandidateCapital(height, nativeReceipts), height).get
      topUp.inputIds shouldBe nativeReceipts.map(_.outputId).toSet + genesis.holdingOutput.get.id.toString
      val topped = NodeCodecs.transaction(new JsonParser().parse(topUp.json).getAsJsonObject)
      topped.outputs.size shouldBe 1
      topped.outputs.head.value shouldBe genesis.holdingOutput.get.value + nativeReceipts.map(_.value).sum
      info(s"fee conversion and top-up: ${conversionTx.sizeBytes + topUp.sizeBytes} bytes, " +
        s"${conversionTx.cost + topUp.cost} evaluator cost")

      // The group candidate can be prepared and signed while the legacy venue is absent.
      when(api.unspentBoxesByTokenId(legacy.poolNFT.toString, Paging(0, 2), SortDirection.Desc,
        MempoolOptions.ConfirmedOnly)).thenReturn(Success(Seq.empty))
      when(api.unspentBoxesByErgoTree(cl.pool.guard.ergoTreeHex, Paging(0, 64), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(bands.map(indexed)))
      bands.zipWithIndex.foreach { case (band, index) =>
        val positionId = band.tokens.head.id.toString
        val mintTxId = f"${0x61 + index}%02x" * 32
        val position = indexed(band)
        val request = position.copy(box = position.box.copy(boxId = positionId, ergoTree = cl.mint.ergoTreeHex),
          spentTransactionId = Some(mintTxId))
        val ownerBox = position.copy(box = position.box.copy(assets = Seq(NodeAsset(positionId, 1L))))
        val mint = IndexedTransaction(mintTxId, Seq(request), Seq.empty, Seq(ownerBox, position),
          ctx.getHeight, 1, parent, 0L, 0, 0L, 0)
        when(api.indexedBoxById(positionId)).thenReturn(Success(Some(request)))
        when(api.indexedTransactionById(mintTxId)).thenReturn(Success(Some(mint)))
      }
      val groupSource = LD2ArbSource.configured(settings, wrapped, funding.ref, CandidateBudget(128000L, 500000L)).get
      Await.result(groupSource.prepare(parent), 15.seconds)
      val v2Conversion = groupSource.buildFees(parent, height, genesis, Seq.empty, Seq(customerBundle),
        1, 10.seconds.fromNow).get
      v2Conversion.members.head.inputIds should contain(tokenReceipt.outputId)
      v2Conversion.members.head.inputIds.intersect(bands.map(_.id.toString).toSet).size should be >= 1
      v2Conversion.capital.head.tokens shouldBe empty
      LD2FeeCollection.build(ctx, producer, genesis, config, feeGuard, tokenY, Vector.empty, Some(venue),
        Vector.empty, Seq(customerBundle), CandidateBudget(64000L, 300000L), Long.MaxValue, 10.seconds.fromNow) shouldBe None
      val groupAttempt = scala.concurrent.Future(groupSource.build(parent, height, genesis, Seq.empty, 10.seconds.fromNow))
      val groupFunding = funding.expectMsgType[SelectInputs]
      funding.reply(WalletInputs(Seq(producerInput), groupFunding.reservationId))
      funding.expectMsg(HoldReservationForCandidate(groupFunding.reservationId))
      funding.reply(ReservationHeldForCandidate(groupFunding.reservationId, accepted = true))
      val groupClose = Await.result(groupAttempt, 10.seconds).get.members.head
      groupClose.inputIds shouldBe (Seq(producerInput, pool) ++ bands).map(_.id.toString).toSet
      info(s"wrapped V2-only group close: ${groupClose.sizeBytes} bytes, ${groupClose.cost} evaluator cost")

      val hubAlreadySpent = CandidateBundle(Vector(CandidateTx("using-hub", "{}", "swap", Set(pool.id.toString))))
      val clAttempt = scala.concurrent.Future(groupSource.build(parent, height, genesis, Seq(hubAlreadySpent), 10.seconds.fromNow))
      val clFunding = funding.expectMsgType[SelectInputs]
      funding.reply(WalletInputs(Seq(producerInput), clFunding.reservationId))
      funding.expectMsg(HoldReservationForCandidate(clFunding.reservationId))
      funding.reply(ReservationHeldForCandidate(clFunding.reservationId, accepted = true))
      val clClose = Await.result(clAttempt, 10.seconds).get.members.head
      clClose.inputIds shouldBe (producerInput +: bands).map(_.id.toString).toSet

      val target = bands.head
      val position = LD2Swaps.position(target, cl, target.tokens.head.id).get
      val clOrderScript = LD2Orders.contract(network, tokenY, concentrated = true)
      val nextCtx = LD2CandidateContext.upcoming(ctx, producer.p2pk.getPublicKeyGE)
      val deposit = producer.sign(TxBuilder(nextCtx).setInputs(customerFunding)
        .setOutputs(UTXO(producer.contract, 3L * Parameters.OneErg)).buildTx(Parameters.MinFee, producer.p2pk))
      val depositOutputs = deposit.getOutputsToSpend.asScala.map(InputUTXO(_))
      val positionTerms = LD2Orders.Terms(sellsErg = true, Parameters.OneErg, 1L, Parameters.MinFee,
        12L * Parameters.MinFee, openerOnly = false, 0, height + 5)
      val placement = producer.sign(TxBuilder(nextCtx).setInputs(depositOutputs.head).setDataInputs(depositOutputs.last)
        .setOutputs(LD2Orders.fund(clOrderScript, position, orderWallet, positionTerms))
        .buildTx(Parameters.MinFee, producer.p2pk))
      def mempoolTx(signed: SignedTransaction): CompleteMempool.MempoolTx = {
        val tx = CandidateTx.signed(signed, "fixture")
        val body = NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject)
          .copy(size = Some(tx.sizeBytes), cost = Some(tx.cost))
        CompleteMempool.MempoolTx(tx.id, body, tx.sizeBytes)
      }
      val ancestors = Vector(mempoolTx(placement), mempoolTx(deposit))
      val observed = CompleteMempool.Snapshot(parent, ancestors.map(_.id).toSet,
        ancestors.flatMap(_.body.inputs.map(_.boxId)).toSet, System.nanoTime(), transactions = ancestors)
      val combinedSettings = Configuration.from(Map("lithosdex-v2.customerOrders.candidate.enabled" -> true))
        .withFallback(settings)
      when(api.unspentBoxesByErgoTree(clOrderScript.ergoTreeHex, Paging(0, 64), SortDirection.Desc,
        MempoolOptions(excludeMempoolSpent = true))).thenReturn(Success(Seq.empty))
      val holds = new AtomicInteger
      val orderFunding = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case request: SelectInputs => sender() ! WalletInputs(Seq(producerInput), request.reservationId)
          case HoldReservationForCandidate(id) =>
            holds.incrementAndGet()
            sender() ! ReservationHeldForCandidate(id, accepted = true)
          case _: ReleaseInputs => ()
        }
      }))
      val combined = LD2ArbSource.configured(combinedSettings, wrapped, orderFunding,
        CandidateBudget(128000L, 500000L)).get
      Await.result(combined.prepare(parent), 10.seconds)

      def collectOrders(observation: CompleteMempool.Observation, limit: Int): CandidateBundle =
        combined.build(parent, height, genesis, Seq.empty, 10.seconds.fromNow, limit, Some(observation)).get
      val ready = CompleteMempool.Observation(1L, Some(observed), None)
      collectOrders(ready, limit = 2).members.head.inputIds should contain(pool.id.toString)
      val candidate = collectOrders(ready.copy(revision = 2L), limit = 3)
      candidate.members.take(2).map(_.id) shouldBe ancestors.reverse.map(_.id)
      candidate.members.last.inputIds should contain(target.id.toString)
      candidate.members.last.inputIds should contain(ancestors.head.body.outputs.head.boxId)
      candidate.carriesItsParents shouldBe true
      val conflicted = observed.copy(conflicts = Map(customerFunding.id.toString -> Set(ancestors.last.id, "competing")))
      collectOrders(ready.copy(revision = 3L, snapshot = Some(conflicted)), limit = 3)
        .members.head.inputIds should contain(pool.id.toString)
      collectOrders(ready.copy(revision = 4L, snapshot = Some(observed.copy(anchor = "02" * 32))), limit = 3)
        .members.head.inputIds should contain(pool.id.toString)
      holds.get shouldBe 1

      sys.props.get("lithosdex.v2.nodeFixture").foreach { path =>
        val depositBody = ancestors.last.body
        val unrelated = Vector.tabulate(CompleteMempool.MaxTransactions - ancestors.size) { index =>
          val id = f"${index + 1}%064x"
          val body = depositBody.copy(id = id, outputs = depositBody.outputs.map { box =>
            box.copy(boxId = f"${(index + 1L) * 256 + box.index}%064x", transactionId = id)
          })
          CompleteMempool.MempoolTx(id, body, ancestors.last.sizeBytes)
        }
        val allocation = ManagementFactory.getThreadMXBean match {
          case bean: com.sun.management.ThreadMXBean if bean.isThreadAllocatedMemoryEnabled =>
            () => bean.getThreadAllocatedBytes(Thread.currentThread().getId)
          case _ => () => 0L
        }
        val churnSamples = (0 until 15).map { round =>
          val base = if (round % 2 == 0) observed else conflicted
          val dense = base.copy(ids = base.ids ++ unrelated.map(_.id),
            transactions = unrelated ++ ancestors, observedAt = System.nanoTime())
          val before = allocation()
          val started = System.nanoTime()
          val built = collectOrders(ready.copy(revision = round.toLong + 5L, snapshot = Some(dense)), limit = 3)
          val elapsed = (System.nanoTime() - started) / 1e6
          val bytes = allocation() - before
          if (round % 2 == 0) built.members.last.inputIds should contain(target.id.toString)
          else built.members.head.inputIds should contain(pool.id.toString)
          (elapsed, bytes)
        }.drop(1)
        val timings = churnSamples.map(_._1).sorted
        val bytes = churnSamples.map(_._2).sorted
        info(f"4096-member mempool churn, ${timings.size} warm builds: p50=${timings(timings.size / 2)}%.2f ms, " +
          f"max=${timings.last}%.2f ms, max worker allocation=${bytes.last}%d bytes")
        holds.get shouldBe 1
        val flush = CandidateTx.signed(producer.sign(LD2Custody.candidateFlush(nextCtx, hub, parentPool, vault,
          producer.p2pk)), LD2CandidateFlush.Kind)
        val fixture = new JsonObject
        fixture.addProperty("minerPk", genesis.pk)
        fixture.addProperty("parentHeight", ctx.getHeight)
        fixture.add("headers", headers)
        fixture.add("parameters", nodeInfo.getAsJsonObject("parameters"))
        val boxes = new JsonArray
        states.foreach(box => boxes.add(Hex.toHexString(box.bytes)))
        fixture.add("parentBoxes", boxes)
        val txs = new JsonObject
        Seq("genesis" -> genesis.txJSON, "opening" -> customerBundle.members.head.json,
          "continuation" -> customerBundle.members(1).json, "flush" -> flush.json,
          "v1Close" -> signed.json, "v2GroupClose" -> groupClose.json,
          "clOnlyClose" -> clClose.json, "rollupConversion" -> conversionTx.json, "rollupTopUp" -> topUp.json,
          "v2RollupConversion" -> v2Conversion.members.head.json,
          "fundOrder" -> candidate.members(0).json,
          "placeOrder" -> candidate.members(1).json, "unconfirmedClFill" -> candidate.members(2).json)
          .foreach { case (name, json) => txs.add(name, new JsonParser().parse(json)) }
        fixture.add("transactions", txs)
        Files.write(Paths.get(path), fixture.toString.getBytes(StandardCharsets.UTF_8))
      }
      system.stop(orderFunding)
    }
  }

  private def indexed(box: InputUTXO): IndexedBox = {
    val source = box.input
    val model = NodeBox(box.id.toString, source.getTransactionId, box.value, source.getTransactionIndex,
      source.getCreationHeight, box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
      NodeRegisters.fromOrdered(box.registers.map(_.toHex)))
    IndexedBox(model, "", source.getCreationHeight, 0L)
  }

  private def longColl(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)

  private def resource(name: String): String = {
    val src = Source.fromResource(s"mockwebserver/node_responses/$name")
    try src.mkString finally src.close()
  }
}
