package transactions.rollups

import akka.actor.{ActorSystem, Props}
import akka.testkit.{TestKit, TestProbe}
import contracts.specs.rollup.RollupSpecBase
import lfsm.states.{Rollup, RollupInfoState}
import lfsm.{LFSMHelpers, RollupProtocol}
import mutations.NodeWallet
import org.ergoplatform.appkit._
import org.ergoplatform.sdk.{ErgoId, JavaHelpers, SecretString}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.propspec.AnyPropSpec
import play.api.Configuration
import state.messages.RollupMessages.{CurrentRollup, CurrentRollupMetadata, GetCurrentRollupCritical, GetRollupMetadata}
import support.{FakeCache, FakeNodeContext}
import transactions.candidate.BlockTxMessages.{BlockTxsReady, CandidateTx, CandidateTxsDropped, ChainFromMempool, IncludeExisting, Supersede}
import transactions.candidate.CandidateBundle
import transactions.engine.execution.RollupExecution
import transactions.engine.wallet.EngineWalletMessages._
import transactions.rollups.TransactionMessages.RollupTxType.Payout
import transactions.rollups.TransactionMessages.{BuildBlockTxs, LatestRollup, RollupTxStub}
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}
import node.model.{NodeBox, NodeTransaction}
import org.mockito.Mockito.when
import play.api.libs.json.{JsArray, Json}
import state.synchronization.CompleteMempool
import scala.util.Success

import scala.concurrent.duration._

/**
 * Batched payouts (up to 128 miners in a single transaction) and UTXO-funded candidate change for
 * LIT flooring residue so zero nanoLIT is ever burned.
 */
class PayoutBatchSpec extends AnyPropSpec with RollupSpecBase with BeforeAndAfterAll {

  private implicit val system: ActorSystem = ActorSystem("payout-batch-spec")

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val litId = LFSMHelpers.LIT_ID_MAINNET
  private val otherTokenId = ErgoId.create("dd" * 32)
  private val nft = Token(ErgoId.create("cc" * 32), 1L)
  private val ergReward = 7000000000L
  private val litReward = 480000000000L

  private def walletWithAddresses(ctx: BlockchainContext, count: Int): (NodeWallet, Seq[Contract]) = {
    val phrase = "ozone drill grab fiber curtain grace pudding thank cruise elder eight picnic"
    val builder = ctx.newProverBuilder()
      .withMnemonic(SecretString.create(phrase), SecretString.empty(), false)
    (0 until count).foreach(builder.withEip3Secret)
    val prover = builder.build()
    val wallet = NodeWallet(prover)
    val contracts = (0 until count).map(i => Contract.fromAddress(prover.getEip3Addresses.get(i)))
    (wallet, contracts)
  }

  private def payoutBox(ctx: BlockchainContext,
                        claimants: Seq[(Contract, Long)],
                        totalErgReward: Long = ergReward,
                        totalLitReward: Long = litReward,
                        litHeldOverride: Option[Long] = None): (InputUTXO, Rollup) = {
    val totalScore = claimants.map(c => BigInt(c._2)).sum
    val totalBond = claimants.map(c => RollupProtocol.bondForScore(c._2)).sum
    val boxValue = totalErgReward + totalBond
    val litHeld = litHeldOverride.getOrElse(totalLitReward)
    val state = RollupInfoState.payout(totalErgReward, totalLitReward, totalBond)
    val tree = commitmentTree(claimants.map { case (c, score) =>
      c.hashedPropBytes -> nispBytes(score, realisticNispSize)
    })
    val tokens = Seq(nft) ++ (if (litHeld > 0) Seq(Token(litId, litHeld)) else Seq.empty[Token])
    val box = UTXO(payoutContract(ctx), boxValue, tokens, Seq(
      tree.ergoValue, ErgoValue.of(claimants.size), ErgoValue.of(totalScore.bigInteger),
      state.ergoValue)).toInput(ctx, ErgoId.create(dummyTxId), 0.toShort)
    val rollup = Rollup(tree, numMiners = claimants.size, totalScore = totalScore, state = state,
      value = boxValue, startHeight = ctx.getHeight - 800, hasMiner = true,
      blockId = "bb" * 32, utxoId = dummyTxId, payoutHeight = Some(ctx.getHeight - 5))
    (box, rollup)
  }

  private def outputs(tx: SignedTransaction): Seq[InputBox] =
    JavaHelpers.toIndexedSeq(tx.getOutputsToSpend)

  private def tokenAmount(box: InputBox, id: ErgoId): Long =
    JavaHelpers.toIndexedSeq(box.getTokens)
      .find(_.getId.toString == id.toString).map(_.getValue.toLong).getOrElse(0L)

  property("batched final fee-less payout of 30 miners with LIT residue funds change from a tokenless wallet UTXO without burning LIT") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 30)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 137L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)

      val plan = RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      plan.isFinal shouldBe true
      plan.recipients should have size 30
      plan.recipients.head.contract.ergoTreeHex shouldEqual wallet.contract.ergoTreeHex
      plan.litResidue should be > 0L
      plan.needsChangeOutput shouldBe true

      // Single 0.001 ERG confirmed wallet input, zero fee outputs (candidate block)
      val walletBox = UTXO(wallet.contract, UTXO.MIN_CHANGE)
        .toInput(ctx, ErgoId.create("ab" * 32), 0.toShort)
      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(walletBox), LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 128, planned = Some(plan))

      val outs = outputs(tx)
      outs should have size 31 // 30 miners + 1 change box

      plan.recipients.zip(outs.take(30)).foreach { case (recipient, out) =>
        out.getErgoTree.bytesHex shouldEqual recipient.contract.ergoTreeHex
        out.getValue.toLong shouldEqual recipient.ergAmount
        tokenAmount(out, litId) shouldEqual recipient.litAmount
      }

      val change = outs(30)
      change.getErgoTree.bytesHex shouldEqual wallet.contract.ergoTreeHex
      change.getValue.toLong shouldEqual UTXO.MIN_CHANGE + plan.ergDust
      tokenAmount(change, litId) shouldEqual plan.litResidue

      // Total LIT conserved exactly (zero burned!)
      outs.map(tokenAmount(_, litId)).sum shouldEqual litReward
      // Rollup NFT burned
      outs.map(tokenAmount(_, nft.id)).sum shouldEqual 0L
    }
  }

  property("batched final fee-less payout with LIT residue merges into a token-bearing wallet UTXO without burning LIT or losing tokens") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 10)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (700L + idx * 113L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)

      val plan = RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      plan.isFinal shouldBe true
      plan.litResidue should be > 0L

      val existingLit = 5000L
      val otherAmount = 42L
      val tokenBearingBox = UTXO(wallet.contract, 2L * UTXO.MIN_CHANGE,
        Seq(Token(litId, existingLit), Token(otherTokenId, otherAmount)))
        .toInput(ctx, ErgoId.create("ac" * 32), 0.toShort)

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(tokenBearingBox), LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 128, planned = Some(plan))

      val outs = outputs(tx)
      outs should have size 11 // 10 miners + 1 unified change box
      val change = outs(10)
      change.getErgoTree.bytesHex shouldEqual wallet.contract.ergoTreeHex
      change.getValue.toLong shouldEqual (2L * UTXO.MIN_CHANGE) + plan.ergDust
      tokenAmount(change, litId) shouldEqual existingLit + plan.litResidue
      tokenAmount(change, otherTokenId) shouldEqual otherAmount
      outs.map(tokenAmount(_, litId)).sum shouldEqual litReward + existingLit
    }
  }

  property("batched final fee-less payout with zero LIT residue needs no wallet UTXO and folds ERG dust into local miner") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 6)
      // Total score = 6 * 1000 = 6000 divides 480_000_000_000L evenly, while 7_000_000_007L % 6 == 5
      val claimants = contracts.map(c => c -> 1000L)
      val (in, rollup) = payoutBox(ctx, claimants, totalErgReward = 7000000007L, totalLitReward = litReward)
      val props = MinerPropositionSource.fromContracts(contracts)

      val plan = RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      plan.isFinal shouldBe true
      plan.litResidue shouldEqual 0L
      plan.ergDust shouldEqual 5L
      plan.needsChangeOutput shouldBe false

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq.empty, LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 128, planned = Some(plan))
      val outs = outputs(tx)
      outs should have size 6
      outs.head.getErgoTree.bytesHex shouldEqual wallet.contract.ergoTreeHex
      outs.head.getValue.toLong shouldEqual plan.recipients.head.ergAmount + 5L
    }
  }

  property("batched final payout scales cleanly to the 128-miner cap within byte and cost limits") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 128)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 17L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)

      val plan = RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      plan.isFinal shouldBe true
      plan.recipients should have size 128

      val walletBox = UTXO(wallet.contract, UTXO.MIN_CHANGE)
        .toInput(ctx, ErgoId.create("ad" * 32), 0.toShort)
      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(walletBox), LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 128, planned = Some(plan))

      tx.toBytes.length should be <= RollupTransactions.DefaultMaxPayoutTxBytes
      tx.getCost should be < 1000000
      outputs(tx).size shouldEqual (if (plan.litResidue > 0) 129 else 128)
      outputs(tx).map(tokenAmount(_, litId)).sum shouldEqual litReward
    }
  }

  property("partial batched payout skips miners without stored propositions and leaves them on the successor") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 10)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 53L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      // Only 7 of 10 propositions are known (local + 6 remotes)
      val known = contracts.take(7)
      val props = MinerPropositionSource.fromContracts(known.tail)

      val plan = RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      plan.isFinal shouldBe false
      plan.recipients should have size 7
      plan.unmatchedMiners shouldEqual 3
      plan.needsChangeOutput shouldBe false

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq.empty, LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 128, planned = Some(plan))

      val outs = outputs(tx)
      outs should have size 8 // 1 successor + 7 paid miners
      val successor = outs.head
      successor.getValue.toLong shouldEqual in.value - plan.amountToPay
      tokenAmount(successor, nft.id) shouldEqual 1L
      tokenAmount(successor, litId) shouldEqual litReward - plan.amountTokens

      val paidHashes = outs.tail.map(_.getErgoTree.bytesHex).toSet
      paidHashes shouldEqual known.map(_.ergoTreeHex).toSet
    }
  }

  property("batched payout adaptively shrinks when exceeding a tight cost or byte limit") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 20)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 29L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)
      val walletBox = UTXO(wallet.contract, UTXO.MIN_CHANGE)
        .toInput(ctx, ErgoId.create("ae" * 32), 0.toShort)

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(walletBox), LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 20, maxTxBytes = 2500)

      tx.toBytes.length should be <= 2500
      val outs = outputs(tx)
      // Partial spend: successor at 0, local miner at 1, plus trailing change box returning walletBox
      outs(1).getErgoTree.bytesHex shouldEqual wallet.contract.ergoTreeHex
      outs.last.getErgoTree.bytesHex shouldEqual wallet.contract.ergoTreeHex
      outs.last.getValue.toLong shouldEqual UTXO.MIN_CHANGE
    }
  }

  property("funded batched payout initial tx keeps child fee allocations intact after the fee box") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 6)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 71L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)

      val childFees = Seq(2000000L, 3000000L)
      val feeOuts = UTXO.feeBox(UTXO.MIN_FEE) +: childFees.map(v => UTXO(wallet.contract, v))
      val funding = UTXO(wallet.contract, 20000000L, Seq(Token(otherTokenId, 7L)))
        .toInput(ctx, ErgoId.create("af" * 32), 0.toShort)

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(funding), LatestRollup(in, rollup), feeOuts, props, maxBatchSize = 128)
      val outs = outputs(tx)
      val located = RollupExecution.walletOutputsAfterFee(outs.map(InputUTXO(_)), childFees.size)
      located.map(_.value) shouldEqual childFees
      // Change output carries the funding token + LIT residue without burning LIT
      outs.map(tokenAmount(_, litId)).sum shouldEqual litReward
      outs.map(tokenAmount(_, otherTokenId)).sum shouldEqual 7L
    }
  }

  property("RollupExecution reserves one confirmed wallet box for candidate LIT residue, reuses it on refresh, and reconciles on drop") {
    val (nodeCtx, _, wallet) = FakeNodeContext(numAddresses = 6)
    val contracts = (0 until 6).map(i => Contract.fromAddress(wallet.prover.getEip3Addresses.get(i)))
    val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 137L) }
    val (payInput, rollup, walletInput) = nodeCtx.getClient.execute { ctx =>
      val (in, r) = payoutBox(ctx, claimants)
      val wb = UTXO(wallet.contract, 2L * UTXO.MIN_CHANGE, Seq(Token(otherTokenId, 9L)))
        .toInput(ctx, ErgoId.create("b0" * 32), 0.toShort)
      (in, r, wb)
    }

    // Serve payInput when RollupExecution fetches the confirmed box by id via ctx.getBoxesById
    val mockCtx = nodeCtx.getClient
    val _ = mockCtx // confirm nodeCtx is live
    val sync = TestProbe()
    val mempool = TestProbe()
    val walletProbe = TestProbe()
    val caller = TestProbe()
    val dataBoxes = new DataBoxSource {
      override def getDataBoxToken: Option[ErgoId] = Some(ErgoId.create("11" * 32))
    }
    val props = MinerPropositionSource.fromContracts(contracts)
    val config = Configuration.from(Map(
      "state.disableTransforms" -> true,
      "stratum.candidate.sources.rollups.payoutMaxBatchSize" -> 128
    ))

    val harness = system.actorOf(Props(new RollupEngineHarness(
      config, nodeCtx, new FakeCache, dataBoxes, sync.ref, mempool.ref, walletProbe.ref, props)))

    val stub = RollupTxStub(rollup.blockId, None, Payout, payoutHeight = Some(100))
    val blockHeight = 950
    val projected = state.messages.MempoolMessages.MempoolRollupState(payInput, rollup)
    val projectedMeta = state.messages.MempoolMessages.MempoolRollupMetadata(payInput, rollup.metadata)

    // Initial candidate build for blockHeight
    caller.send(harness, BuildBlockTxs(blockHeight, Seq(stub), limit = 5))

    sync.expectMsgType[GetCurrentRollupCritical](10.seconds).blockId shouldEqual rollup.blockId
    sync.reply(CurrentRollup(rollup.utxoId, rollup, Some(projected)))

    // Must request an OPTIONAL confirmed single-box reservation of MIN_CHANGE (not critical!)
    val selectReq = walletProbe.expectMsgType[SelectInputs](10.seconds)
    selectReq.erg shouldEqual UTXO.MIN_CHANGE
    selectReq.single shouldBe true
    selectReq.confirmedOnly shouldBe true
    walletProbe.reply(WalletInputs(Seq(walletInput), selectReq.reservationId))

    val holdReq = walletProbe.expectMsgType[HoldReservationForCandidate](10.seconds)
    holdReq.reservationId shouldEqual selectReq.reservationId
    walletProbe.reply(ReservationHeldForCandidate(holdReq.reservationId, accepted = true))

    // Wait for lease registration and held bundle notifications (sent to walletManager = harness in prod;
    // in RollupEngineHarness, RollupExecution sends CandidateLeaseTaken and CandidateSubmissionHeld to walletProbe!)
    val leaseMsg = walletProbe.expectMsgType[RollupExecution.CandidateLeaseTaken](10.seconds)
    leaseMsg.blockHeight shouldEqual blockHeight
    leaseMsg.reservation shouldEqual selectReq.reservationId
    val heldMsg = walletProbe.expectMsgType[RollupExecution.CandidateSubmissionHeld](10.seconds)
    heldMsg.blockHeight shouldEqual blockHeight
    heldMsg.rollupId shouldEqual rollup.blockId

    val ready = caller.expectMsgType[BlockTxsReady](15.seconds)
    ready.bundles should have size 1
    ready.bundles.head.members should have size 1
    // Forward lease + held bundle to harness (simulating self-delivery in TransactionEngine)
    harness ! leaseMsg
    harness ! heldMsg

    // Mid-block refresh at the SAME blockHeight must reuse the held bundle without reserving another box
    caller.send(harness, BuildBlockTxs(blockHeight, Seq(stub), refresh = true, limit = 5))
    sync.expectMsgType[GetRollupMetadata](10.seconds).blockId shouldEqual rollup.blockId
    sync.reply(CurrentRollupMetadata(rollup.utxoId, rollup.metadata, Some(projectedMeta)))

    val refreshed = caller.expectMsgType[BlockTxsReady](15.seconds)
    refreshed.bundles shouldEqual ready.bundles
    walletProbe.expectNoMessage(300.millis)

    // Dropping the height marks the candidate lease uncertain
    harness ! CandidateTxsDropped(blockHeight)
    walletProbe.expectMsg(10.seconds, MarkReservationUncertain(selectReq.reservationId))
  }

  property("missing local miner throws StubInvalidException for both single and batched plans") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 3)
      // Only remote miners (indices 1 and 2) remain in the tree; local miner (index 0) is absent.
      val claimants = contracts.tail.map(c => c -> 1000L)
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)

      an[TransactionMessages.StubInvalidException] should be thrownBy {
        RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 1, Some(ctx))
      }
      an[TransactionMessages.StubInvalidException] should be thrownBy {
        RollupTransactions.planBatchPayout(wallet, in, LatestRollup(in, rollup), props, maxBatchSize = 128, Some(ctx))
      }
    }
  }

  property("batched payout at the 256-miner config ceiling recovers cleanly if script cost exceeds prover limit") {
    withCtx { ctx =>
      val (wallet, contracts) = walletWithAddresses(ctx, 256)
      val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 7L) }
      val (in, rollup) = payoutBox(ctx, claimants)
      val props = MinerPropositionSource.fromContracts(contracts)
      val walletBox = UTXO(wallet.contract, UTXO.MIN_CHANGE)
        .toInput(ctx, ErgoId.create("b1" * 32), 0.toShort)

      val tx = RollupTransactions.genBatchPayout(
        ctx, wallet, in, Seq(walletBox), LatestRollup(in, rollup), Seq.empty, props,
        maxBatchSize = 256)

      tx.toBytes.length should be <= RollupTransactions.DefaultMaxPayoutTxBytes
      tx.getCost should be <= 1000000
      val outs = outputs(tx)
      outs.exists(_.getErgoTree.bytesHex == wallet.contract.ergoTreeHex) shouldBe true
    }
  }

  property("RollupExecution falls back to a fee-less N-1 partial payout when no confirmed wallet box is free for LIT residue, and skips a sole claimant") {
    val (nodeCtx, _, wallet) = FakeNodeContext(numAddresses = 6)
    val contracts = (0 until 6).map(i => Contract.fromAddress(wallet.prover.getEip3Addresses.get(i)))
    val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 137L) }
    val (payInput, rollup) = nodeCtx.getClient.execute(ctx => payoutBox(ctx, claimants))

    val sync = TestProbe()
    val mempool = TestProbe()
    val walletProbe = TestProbe()
    val caller = TestProbe()
    val dataBoxes = new DataBoxSource {
      override def getDataBoxToken: Option[ErgoId] = Some(ErgoId.create("11" * 32))
    }
    val props = MinerPropositionSource.fromContracts(contracts)
    val config = Configuration.from(Map(
      "state.disableTransforms" -> true,
      "stratum.candidate.sources.rollups.payoutMaxBatchSize" -> 128
    ))
    val harness = system.actorOf(Props(new RollupEngineHarness(
      config, nodeCtx, new FakeCache, dataBoxes, sync.ref, mempool.ref, walletProbe.ref, props)))

    val stub = RollupTxStub(rollup.blockId, None, Payout, payoutHeight = Some(100))
    val blockHeight = 950
    val projected = state.messages.MempoolMessages.MempoolRollupState(payInput, rollup)

    caller.send(harness, BuildBlockTxs(blockHeight, Seq(stub), limit = 5))
    sync.expectMsgType[GetCurrentRollupCritical](10.seconds).blockId shouldEqual rollup.blockId
    sync.reply(CurrentRollup(rollup.utxoId, rollup, Some(projected)))

    // Simulate a wallet with all confirmed boxes tied up -> empty selection
    val selectReq = walletProbe.expectMsgType[SelectInputs](10.seconds)
    selectReq.erg shouldEqual UTXO.MIN_CHANGE
    selectReq.confirmedOnly shouldBe true
    walletProbe.reply(WalletInputs(Seq.empty, selectReq.reservationId))

    val ready = caller.expectMsgType[BlockTxsReady](15.seconds)
    ready.bundles should have size 1
    ready.bundles.head.members should have size 1
    val tx = ready.bundles.head.members.head
    // Built fee-less with no wallet input and no candidate lease (failed empty selection is released cleanly)
    tx.inputIds shouldEqual Set(payInput.id.toString)
    walletProbe.expectMsg(10.seconds, ReleaseInputs(selectReq.reservationId))
    walletProbe.expectNoMessage(300.millis)

    val outObjs = (Json.parse(tx.json) \ "outputs").as[JsArray].value
    outObjs should have size 6 // 1 payout successor (holding 1 deferred miner + LIT residue) + 5 paid miners
    val totalLitOut = outObjs.flatMap(o => (o \ "assets").as[JsArray].value)
      .filter(a => (a \ "tokenId").as[String] == litId.toString)
      .map(a => (a \ "amount").as[Long]).sum
    totalLitOut shouldEqual litReward

    // Sole remaining claimant with LIT residue cannot drop a remote miner, so it skips without burning LIT
    val (soleInput, soleRollup) = nodeCtx.getClient.execute { ctx =>
      val state = RollupInfoState.payout(ergReward, litReward, RollupProtocol.bondForScore(6L))
      val tree = commitmentTree(Seq(contracts.head.hashedPropBytes -> nispBytes(6L, realisticNispSize)))
      val scoreSum = BigInt(7L)
      val boxVal = LFSMHelpers.paymentFromScore(6L, scoreSum, ergReward) + RollupProtocol.bondForScore(6L)
      val heldLit = LFSMHelpers.paymentFromScore(6L, scoreSum, litReward) + 1L
      val box = UTXO(payoutContract(ctx), boxVal, Seq(nft, Token(litId, heldLit)), Seq(
        tree.ergoValue, ErgoValue.of(2), ErgoValue.of(scoreSum.bigInteger), state.ergoValue
      )).toInput(ctx, ErgoId.create("b2" * 32), 0.toShort)
      val r = Rollup(tree, numMiners = 2, totalScore = scoreSum, state = state,
        value = boxVal, startHeight = ctx.getHeight - 800, hasMiner = true,
        blockId = "bc" * 32, utxoId = box.id.toString, payoutHeight = Some(ctx.getHeight - 5))
      (box, r)
    }
    val soleStub = RollupTxStub(soleRollup.blockId, None, Payout, payoutHeight = Some(100))
    val soleProjected = state.messages.MempoolMessages.MempoolRollupState(soleInput, soleRollup)

    caller.send(harness, BuildBlockTxs(blockHeight + 1, Seq(soleStub), limit = 5))
    sync.expectMsgType[GetCurrentRollupCritical](10.seconds).blockId shouldEqual soleRollup.blockId
    sync.reply(CurrentRollup(soleRollup.utxoId, soleRollup, Some(soleProjected)))

    val soleSelect = walletProbe.expectMsgType[SelectInputs](10.seconds)
    walletProbe.reply(WalletInputs(Seq.empty, soleSelect.reservationId))
    walletProbe.expectMsg(10.seconds, ReleaseInputs(soleSelect.reservationId))

    val soleReady = caller.expectMsgType[BlockTxsReady](15.seconds)
    soleReady.bundles shouldBe empty
  }

  property("RollupExecution stops reusing a superseding candidate payout on refresh once the pending EvalTransform gains a mempool child") {
    val (nodeCtx, nodeApi, wallet) = FakeNodeContext(numAddresses = 6)
    val contracts = (0 until 6).map(i => Contract.fromAddress(wallet.prover.getEip3Addresses.get(i)))
    val claimants = contracts.zipWithIndex.map { case (c, idx) => c -> (1000L + idx * 137L) }
    val (payInput, payoutRollup) = nodeCtx.getClient.execute(ctx => payoutBox(ctx, claimants))

    val pendingEvalTxId = "e1" * 32
    val evalUtxoId = "e0" * 32
    val evalChangeBoxId = "e2" * 32
    val blockHeight = 950
    val evalRollup = payoutRollup.copy(
      state = RollupInfoState.evaluation(
        periodStart = (blockHeight - LFSMHelpers.EVAL_PERIOD - 5).toLong,
        genesisBlockHeight = payoutRollup.startHeight.toLong,
        totalBond = payoutRollup.state.totalBond),
      utxoId = evalUtxoId,
      payoutHeight = None)
    val pendingEvalTx = NodeTransaction(
      id = pendingEvalTxId,
      inputs = Seq.empty,
      dataInputs = Seq.empty,
      outputs = Seq(
        NodeBox(payInput.id.toString, pendingEvalTxId, payInput.value, 0, blockHeight - 1, payInput.contract.ergoTreeHex),
        NodeBox(evalChangeBoxId, pendingEvalTxId, UTXO.MIN_CHANGE, 1, blockHeight - 1, wallet.contract.ergoTreeHex)
      ),
      size = Some(400),
      cost = Some(10000L))
    when(nodeApi.unconfirmedTransactionById(pendingEvalTxId)).thenReturn(Success(Some(pendingEvalTx)))

    val sync = TestProbe()
    val mempool = TestProbe()
    val walletProbe = TestProbe()
    val caller = TestProbe()
    val dataBoxes = new DataBoxSource {
      override def getDataBoxToken: Option[ErgoId] = Some(ErgoId.create("11" * 32))
    }
    val props = MinerPropositionSource.fromContracts(contracts)
    val config = Configuration.from(Map(
      "state.disableTransforms" -> true,
      "stratum.candidate.sources.rollups.payoutMaxBatchSize" -> 128
    ))
    val harness = system.actorOf(Props(new RollupEngineHarness(
      config, nodeCtx, new FakeCache, dataBoxes, sync.ref, mempool.ref, walletProbe.ref, props)))

    val stub = RollupTxStub(payoutRollup.blockId, None, Payout, payoutHeight = Some(100))
    val projected = state.messages.MempoolMessages.MempoolRollupState(
      payInput, payoutRollup, ancestorIds = Seq(pendingEvalTxId))
    val projectedMeta = state.messages.MempoolMessages.MempoolRollupMetadata(
      payInput, payoutRollup.metadata, ancestorIds = Seq(pendingEvalTxId))

    // Seed a held superseding candidate bundle from the initial build at this height
    val heldSuperseding = CandidateBundle(
      Vector(
        CandidateTx("f1" * 32, "{}", CandidateTx.EvalTransform, Set(evalUtxoId), 300, 10000L, "f1" * 32),
        CandidateTx("f2" * 32, "{}", CandidateTx.Payout, Set("f3" * 32, "f4" * 32), 600, 20000L, "f2" * 32)
      ),
      Seq(Supersede(Set(pendingEvalTxId))))
    harness ! RollupExecution.CandidateSubmissionHeld(blockHeight, payoutRollup.blockId, heldSuperseding)

    // 1. Refresh while NO output of pendingEvalTx is spent -> held superseding bundle is reused
    caller.send(harness, BuildBlockTxs(blockHeight, Seq(stub), refresh = true, limit = 5))
    sync.expectMsgType[GetRollupMetadata](10.seconds).blockId shouldEqual payoutRollup.blockId
    sync.reply(CurrentRollupMetadata(evalUtxoId, evalRollup.metadata, Some(projectedMeta)))
    mempool.expectMsg(10.seconds, CompleteMempool.Refresh)
    mempool.reply(CompleteMempool.Observation(1L,
      Some(CompleteMempool.Snapshot("aa" * 32, Set.empty, Set.empty, System.nanoTime())), None))

    val reused = caller.expectMsgType[BlockTxsReady](15.seconds)
    reused.bundles shouldEqual Seq(heldSuperseding)
    walletProbe.expectNoMessage(300.millis)

    // 2. Now a mempool child spends pendingEvalTx's wallet-change output (evalChangeBoxId),
    // leaving the rollup box unspent so ancestorIds is still Seq(pendingEvalTxId).
    // The refresh must NOT reuse the superseding bundle and must instead carry pendingEvalTx.
    caller.send(harness, BuildBlockTxs(blockHeight, Seq(stub), refresh = true, limit = 5))
    sync.expectMsgType[GetRollupMetadata](10.seconds).blockId shouldEqual payoutRollup.blockId
    sync.reply(CurrentRollupMetadata(evalUtxoId, evalRollup.metadata, Some(projectedMeta)))
    // payoutShortcut checks mempool for children of pendingEvalTx
    mempool.expectMsg(10.seconds, CompleteMempool.Refresh)
    mempool.reply(CompleteMempool.Observation(2L,
      Some(CompleteMempool.Snapshot("aa" * 32, Set.empty, Set(evalChangeBoxId), System.nanoTime())), None))

    // Shortcut declines reuse -> falls through to dependentState -> rebuildTransform also sees the child
    sync.expectMsgType[GetCurrentRollupCritical](10.seconds).blockId shouldEqual payoutRollup.blockId
    sync.reply(CurrentRollup(evalUtxoId, evalRollup, Some(projected)))
    mempool.expectMsg(10.seconds, CompleteMempool.Refresh)
    mempool.reply(CompleteMempool.Observation(2L,
      Some(CompleteMempool.Snapshot("aa" * 32, Set.empty, Set(evalChangeBoxId), System.nanoTime())), None))

    // Even if the initial build still holds the wallet's only confirmed box, Fix 1 falls back to N-1 partial
    val selectReq = walletProbe.expectMsgType[SelectInputs](10.seconds)
    walletProbe.reply(WalletInputs(Seq.empty, selectReq.reservationId))

    val rebuilt = caller.expectMsgType[BlockTxsReady](15.seconds)
    rebuilt.bundles should have size 1
    val bundle = rebuilt.bundles.head
    bundle.interactions should contain(IncludeExisting(pendingEvalTxId))
    bundle.interactions should contain(ChainFromMempool(pendingEvalTxId))
    bundle.interactions.collect { case s: Supersede => s } shouldBe empty
    bundle.members.head.id shouldEqual pendingEvalTxId
    bundle.members.last.inputIds shouldEqual Set(payInput.id.toString)
  }
}
