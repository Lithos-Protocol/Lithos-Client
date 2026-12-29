package transactions.rollups

import evaluation.{CommitmentSource, Evaluator}
import lfsm.states.RollupInfoState
import lfsm.{LFSMHelpers, LFSMPhase, RollupProtocol}
import mutations.{BoxLoader, NodeWallet}
import nisp.{NISP, NispCommitment, ResolvedNisps}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.scalaByteType
import sigma.Colls
import sigma.data.CBigInt
import transactions.ProtocolContracts
import transactions.batching.lithosdex.DexContracts
import transactions.rollups.TransactionMessages.{LatestRollup, StubInvalidException}
import utils.Globals
import utils.Helpers.{evalContract, holdingLogicContract, payoutContract}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

object RollupTransactions {

  /** Holding op 0: submit a NISP. Op 1 is both the transform and the in-block top-up. */
  private val SubmitOp: Byte = 0
  private val TransformOp: Byte = 1

  /** The guard runs the rules out of variable 64 after checking their hash, so every spend sends them. */
  private def logicVar(ctx: BlockchainContext): ContextVar =
    ContextVar.of(64.toByte, ErgoValue.of(Colls.fromArray(holdingLogicContract(ctx).valueBytes), scalaByteType))

  /** R7 of a rollup box, read under the phase its script puts it in. */
  private def stateOf(box: InputUTXO, phase: LFSMPhase): RollupInfoState =
    RollupInfoState.fromErgoValue(box.registers(3), phase)

  /** The height a rollup's NISPs must prove work against, which is the block it was created in. */
  def genesisBlockHeight(holdingInput: InputUTXO): Int =
    stateOf(holdingInput, LFSMPhase.HOLDING).genesisBlockHeight.toInt

  /** The refundable ERG a submission of this score has to add to the holding box. */
  def submissionBond(score: Long): Long = RollupProtocol.bondForScore(score)

  /**
   * Signing context for the block a transaction executes in. Left unset, signing evaluates HEIGHT
   * at the tip, one below where the node validates it, so a spend at either edge of its period
   * reduces to false or passes here and is refused there.
   */
  private def executingAt(ctx: BlockchainContext, blockHeight: Int): PreHeader =
    ctx.createPreHeader().height(blockHeight).build()

  /** @param blockHeight the block this executes in; Holding_Logic checks HEIGHT against its period */
  def genNISPSubmission(ctx: BlockchainContext,
                        wallet: NodeWallet,
                        holdingInput: InputUTXO,
                        walletInputs: Seq[InputUTXO],
                        latestState: LatestRollup,
                        feeOutputs: Seq[UTXO],
                        nisp: NISP,
                        score: Long,
                        blockHeight: Int
                       ): SignedTransaction = {
    // A submission recreates the box under its own script rather than a freshly compiled one, which
    // is what `validUTXO` compares. Only the two phase transitions below compile a target contract,
    // because only they move the box to a different one.
    val holding = holdingInput.contract

    val otherInputs = walletInputs
    val tree = latestState.rollup.dictionary
    val copiedTree = tree.copy()

    val payload = nisp.serialize
    val entry = NispCommitment.fromPayload(payload)
    require(entry.score == score, "Submission score does not match its serialized payload")
    val insert = copiedTree.insert(wallet.contract.hashedPropBytes -> entry.bytes)

    val inputWithContext = holdingInput.setCtxVars(
      ContextVar.of(0.toByte, ErgoValue.of(Colls.fromArray(wallet.contract.valueBytes), scalaByteType)),
      ContextVar.of(
        1.toByte,
        ErgoValue.pairOf(
          ErgoValue.of(Colls.fromArray(wallet.contract.hashedPropBytes), scalaByteType),
          ErgoValue.of(payload))
      ),
      ContextVar.of(2.toByte, insert.proof.ergoValue),
      ContextVar.of(3.toByte, ErgoValue.of(SubmitOp)),
      logicVar(ctx)
    )

    val lastMiners = holdingInput.registers(1).getValue.asInstanceOf[Int]
    val lastScore = holdingInput.registers(2).getValue.asInstanceOf[CBigInt].wrappedValue
    val state = stateOf(holdingInput, LFSMPhase.HOLDING)

    // The bond is funded out of the wallet inputs and enters rollup custody, so the box value and
    // the ledger both rise by it. It comes back at payout, or goes to a prover who disproves this
    // entry, and the contract refuses any other figure.
    val bond = RollupProtocol.bondForScore(score)

    val output = UTXO(holding, holdingInput.value + bond, holdingInput.tokens,
      registers = holdingInput.registers
        .updated(0, copiedTree.ergoValue)
        .updated(1, ErgoValue.of(lastMiners + 1))
        .updated(2, ErgoValue.of((score + BigInt(lastScore)).bigInteger))
        .updated(3, state.withBond(RollupProtocol.collectBond(state.totalBond, bond)).ergoValue))

    val totalOutputs = Seq(output) ++ feeOutputs
    val uTx = TxBuilder(ctx)
      .setInputs((Seq(inputWithContext) ++ otherInputs): _*)
      .setOutputs(totalOutputs: _*)
      .setPreHeader(executingAt(ctx, blockHeight))
      .buildTx(0, wallet.p2pk)
    wallet.sign(uTx)
  }

  def genHoldingTransform(ctx: BlockchainContext,
                          wallet: NodeWallet,
                          holdingInput: InputUTXO,
                          walletInputs: Seq[InputUTXO],
                          feeOutputs: Seq[UTXO],
                          blockHeight: Int): SignedTransaction = {
    val eval = evalContract(ctx)

    val otherInputs = walletInputs
    val state = stateOf(holdingInput, LFSMPhase.HOLDING)
    // Only the period start moves. The rollup's own block and the bond ledger carry through, the
    // latter because evaluation is where the bonds are slashed or handed on to payout.
    //
    // The period is the block this lands in, not the tip it was built on. Evaluation demands it a
    // full period past the last one, so a transform offered at the first height that clears the
    // bound would otherwise write a period one block short and be refused.
    val nextState = RollupInfoState.evaluation(
      blockHeight.toLong, state.genesisBlockHeight, state.totalBond)

    // R4 to R7 only. R8 names the block's finder and R9 is free for extensions; no later phase reads
    // either, and a fraud proof takes R8 from the genesis transaction rather than from a live box.
    val output = UTXO(eval, holdingInput.value, holdingInput.tokens,
      registers = holdingInput.registers.take(4).updated(3, nextState.ergoValue))
    // Attach context vars like this until SigmaMap impl in sigma state
    val holdingLogic = logicVar(ctx)
    val inputWithContext = DexContracts.attachCtxVars (holdingInput,
      Seq((3.toByte, ErgoValue.of(TransformOp)),
        (holdingLogic.getId, holdingLogic.getValue)), useWireOrder = true)

    val totalOutputs = Seq(output) ++ feeOutputs
    val uTx = TxBuilder(ctx)
      .setInputs((Seq(inputWithContext) ++ otherInputs): _*)
      .setOutputs(totalOutputs: _*)
      .setPreHeader(executingAt(ctx, blockHeight))
      .buildTx(0, wallet.p2pk)
    wallet.sign(uTx)
  }

  /**
   * What a top-up can add to a holding box, and the tokens it has to hand back.
   *
   * `added` is what is left of the revenue inputs once the fee and the residue output are paid for.
   * The contract needs it strictly positive, so a plan holding zero or less is not buildable.
   */
  final case class TopUpPlan(added: Long, residue: Seq[Token]) {
    def isViable: Boolean = added > 0
  }

  /** Tokens summed per id, since one id may arrive on several boxes. */
  private[transactions] def mergeTokens(tokens: Seq[Token]): Seq[Token] =
    tokens.foldLeft(Vector.empty[Token]) { (merged, token) =>
      val idx = merged.indexWhere(_.id.toString == token.id.toString)
      if (idx < 0) merged :+ token else merged.updated(idx, merged(idx) + token.amount)
    }

  def planTopUp(revenueInputs: Seq[InputUTXO], feeOutputs: Seq[UTXO]): TopUpPlan = {
    val residue = mergeTokens(revenueInputs.flatMap(_.tokens))
    // Holding conserves its own token vector exactly, so revenue tokens need an output of their own
    // and that output needs the minimum ERG a box can hold.
    val residueCost = if (residue.isEmpty) 0L else UTXO.MIN_CHANGE
    TopUpPlan(revenueInputs.map(_.value).sum - feeOutputs.map(_.value).sum - residueCost, residue)
  }

  /**
   * Holding op 1 inside the rollup's own block: raise the box's ERG and change nothing else.
   *
   * Tokens, all four registers and the script carry through untouched, so the box the block's
   * genesis created is the box that ends the block, only larger. The contract allows this only while
   * HEIGHT equals the rollup's own block height, which is what makes it a candidate-only spend.
   *
   * Holding is input 0 and output 0 because the contract identifies it by position. Any tokens the
   * revenue inputs carried leave to the miner's own wallet.
   *
   * @param blockHeight the block being mined, which is one past the context's tip. It is what the
   *                    contract compares against, so it is pinned into a pre-header rather than
   *                    left to the height signing would otherwise assume.
   */
  def genHoldingTopUp(ctx: BlockchainContext,
                      wallet: NodeWallet,
                      holdingInput: InputUTXO,
                      revenueInputs: Seq[InputUTXO],
                      feeOutputs: Seq[UTXO],
                      blockHeight: Int,
                      dataInputs: Seq[InputUTXO] = Seq.empty): SignedTransaction = {
    val state = stateOf(holdingInput, LFSMPhase.HOLDING)
    require(blockHeight.toLong == state.genesisBlockHeight,
      s"a holding top-up is only valid in the rollup's own block (${state.genesisBlockHeight}), " +
        s"not $blockHeight")

    val plan = planTopUp(revenueInputs, feeOutputs)
    require(plan.isViable,
      s"holding top-up adds ${plan.added}, and the contract requires the value to increase")

    // The box's own script, not a freshly compiled one. The contract compares its proposition bytes
    // against the successor's, so a build whose constants have drifted from the deployed guard would
    // put the successor under a different script and reduce the spend to false.
    //
    // Every output is stamped with the block being mined rather than left to the context's tip.
    // Consensus refuses an output created below the newest input, and revenue earned in this same
    // block already carries the block's own height.
    val output = UTXO(holdingInput.contract, holdingInput.value + plan.added, holdingInput.tokens,
      registers = holdingInput.registers).setCreationHeight(blockHeight)
    val residueOutput = if (plan.residue.isEmpty) Seq.empty[UTXO]
      else Seq(UTXO(wallet.contract, UTXO.MIN_CHANGE, plan.residue).setCreationHeight(blockHeight))

    // In the order appkit writes them to JSON, which is the order the node rebuilds; the candidate
    // body carries that JSON unchanged, so signing in any other order gives the node another tx.
    val holdingLogic = logicVar(ctx)
    val inputWithContext = DexContracts.attachCtxVars(holdingInput,
      Seq((3.toByte, ErgoValue.of(TransformOp)),
        (holdingLogic.getId, holdingLogic.getValue)), useWireOrder = true)

    val uTx = TxBuilder(ctx)
      .setInputs((Seq(inputWithContext) ++ revenueInputs): _*)
      .setDataInputs(dataInputs: _*)
      .setOutputs((Seq(output) ++ residueOutput ++ feeOutputs): _*)
      .setPreHeader(ctx.createPreHeader().height(blockHeight).build())
      .buildTx(0, wallet.p2pk)
    wallet.sign(uTx)
  }

  /** @param blockHeight the block this executes in; Evaluation only transforms once its period is over */
  def genEvalTransform(ctx: BlockchainContext,
                       wallet: NodeWallet,
                       evalInput: InputUTXO,
                       walletInputs: Seq[InputUTXO],
                       feeOutputs: Seq[UTXO],
                       blockHeight: Int): SignedTransaction = {
    val payout = payoutContract(ctx)

    val otherInputs = walletInputs
    val state = stateOf(evalInput, LFSMPhase.EVAL)
    // R7 stops holding heights here. Slot 0 becomes the distributable ERG, which is the box less the
    // bonds it owes back, and slot 1 becomes the LIT held rather than the rollup's block.
    val litHeld = RollupProtocol.litToken(evalInput.tokens).map(_.amount).getOrElse(0L)
    val nextState = RollupInfoState.payout(
      RollupProtocol.distributableReward(evalInput.value, state.totalBond), litHeld, state.totalBond)

    val output = UTXO(payout, evalInput.value, evalInput.tokens,
      registers = evalInput.registers.updated(3, nextState.ergoValue))
    val totalOutputs = Seq(output) ++ feeOutputs
    val uTx = TxBuilder(ctx)
      .setInputs((Seq(evalInput) ++ otherInputs): _*)
      .setOutputs(totalOutputs: _*)
      .setPreHeader(executingAt(ctx, blockHeight))
      .buildTx(0, wallet.p2pk)
    wallet.sign(uTx)
  }

  /** One resolved recipient in a batched payout transaction. */
  final case class PayoutRecipient(minerHash: Array[Byte],
                                   contract: Contract,
                                   score: Long,
                                   ergAmount: Long,
                                   bondRefund: Long,
                                   litAmount: Long)

  /**
   * What paying a batch of miners out of this rollup will need, decided before anything is built.
   *
   * `isFinal` is the spend that empties the box, and the one carrying the LIT residue left by
   * flooring every share against the original R7 snapshot.
   */
  final case class PayoutPlan(isFinal: Boolean,
                              amountToPay: Long,
                              amountTokens: Long,
                              litResidue: Long,
                              recipients: Vector[PayoutRecipient] = Vector.empty,
                              totalBondRefund: Long = 0L,
                              ergDust: Long = 0L,
                              unmatchedMiners: Int = 0) {
    def needsChangeOutput: Boolean = isFinal && litResidue > 0
  }

  /**
   * The remainder below which a payout cannot recreate its box, so it spends it instead. A successor
   * holding less than this is not a legal output.
   */
  private final val MinSuccessorValue: Long = UTXO.MIN_CHANGE

  /** Target serialized transaction byte cap when auto-shrinking a batched payout (below Ergo's 98,304 B cap). */
  final val DefaultMaxPayoutTxBytes: Int = 90000

  def planPayout(wallet: NodeWallet,
                 payInput: InputUTXO,
                 latestState: LatestRollup): PayoutPlan =
    planBatchPayout(wallet, payInput, latestState, MinerPropositionSource.Empty, maxBatchSize = 1)

  /**
   * Materializes remaining `(minerHash, score)` entries from the rollup dictionary, resolves known
   * miner propositions, and plans a payout batch of up to `maxBatchSize` miners with the local miner
   * placed first and remote miners sorted lexicographically by hash.
   */
  def planBatchPayout(wallet: NodeWallet,
                      payInput: InputUTXO,
                      latestState: LatestRollup,
                      propositions: MinerPropositionSource,
                      maxBatchSize: Int = configs.RollupSourceConfig.DefaultPayoutMaxBatchSize,
                      ctx: Option[BlockchainContext] = None): PayoutPlan = {
    require(maxBatchSize >= 1, s"maxBatchSize must be >= 1, got $maxBatchSize")
    val totalScore = payInput.registers(2).getValue.asInstanceOf[CBigInt].wrappedValue
    val state = stateOf(payInput, LFSMPhase.PAYOUT)
    val litHeldOpt = RollupProtocol.litToken(payInput.tokens)
    val litHeld = litHeldOpt.map(_.amount).getOrElse(0L)
    val localHash = wallet.contract.hashedPropBytes

    val rateOpt = ctx.map(utils.BoxMinimum.perByte)
    def fitsBoxMinimum(r: PayoutRecipient): Boolean = (ctx, rateOpt) match {
      case (Some(blockchainCtx), Some(rate)) =>
        val toks = if (litHeldOpt.isDefined && r.litAmount > 0)
          Seq(Token(litHeldOpt.get.id, r.litAmount)) else Seq.empty
        try {
          val size = utils.BoxMinimum.bytes(blockchainCtx, UTXO(r.contract, r.ergAmount, toks))
          size <= utils.BoxMinimum.MaxBoxBytes && Math.multiplyExact(size.toLong, rate) <= r.ergAmount
        } catch {
          case scala.util.control.NonFatal(_) => false
        }
      case _ => true
    }

    def toRecipient(key: Array[Byte], entryBytes: Array[Byte], contract: Contract): PayoutRecipient = {
      val score = NispCommitment.decode(entryBytes).score
      val bondRefund = RollupProtocol.bondForScore(score)
      val ergAmount =
        LFSMHelpers.paymentFromScore(score, totalScore, state.totalErgReward) + bondRefund
      val litAmount = LFSMHelpers.paymentFromScore(score, totalScore, state.totalLitReward)
      PayoutRecipient(key, contract, score, ergAmount, bondRefund, litAmount)
    }

    var localRecipient = Option.empty[PayoutRecipient]
    val remoteRecipients = Vector.newBuilder[PayoutRecipient]
    var unmatched = 0

    if (maxBatchSize == 1) {
      val lookUp = latestState.rollup.dictionary.copy().lookUp(localHash)
      lookUp.response.headOption.flatMap(_.tryOp.toOption.flatten).foreach { entryBytes =>
        localRecipient = Some(toRecipient(localHash.clone(), entryBytes, wallet.contract))
      }
    } else {
      latestState.rollup.dictionary.foreachEntry { (key, entryBytes) =>
        if (java.util.Arrays.equals(key, localHash)) {
          localRecipient = Some(toRecipient(key, entryBytes, wallet.contract))
        } else {
          propositions.contractFor(key) match {
            case Some(contract) =>
              val candidate = toRecipient(key, entryBytes, contract)
              if (fitsBoxMinimum(candidate)) remoteRecipients += candidate
              else unmatched += 1
            case None =>
              unmatched += 1
          }
        }
      }
    }

    val local = localRecipient.getOrElse(
      throw StubInvalidException("local miner is absent from the payout dictionary"))
    val sortedRemotes = remoteRecipients.result().sortWith((a, b) =>
      storage.KeyValueStore.compareUnsigned(a.minerHash, b.minerHash) < 0)
    val selected = (local +: sortedRemotes).take(maxBatchSize)
    val deferred = unmatched + math.max(0, 1 + sortedRemotes.size - selected.size)

    buildPayoutPlan(payInput, state, litHeld, selected, deferred)
  }

  /**
   * Re-plans a prefix of `plan.recipients` (always keeping the local miner at index 0) so a
   * candidate final payout with LIT residue can fall back to a fee-less partial payout when no
   * confirmed wallet box is available to carry the residual LIT.
   */
  private[transactions] def truncatePayoutPlan(payInput: InputUTXO,
                                               plan: PayoutPlan,
                                               maxRecipients: Int): PayoutPlan = {
    require(maxRecipients >= 1 && maxRecipients <= plan.recipients.size,
      s"maxRecipients must be in 1..${plan.recipients.size}, got $maxRecipients")
    if (maxRecipients == plan.recipients.size) plan
    else {
      val state = stateOf(payInput, LFSMPhase.PAYOUT)
      val litHeld = RollupProtocol.litToken(payInput.tokens).map(_.amount).getOrElse(0L)
      buildPayoutPlan(payInput, state, litHeld, plan.recipients.take(maxRecipients),
        plan.unmatchedMiners + (plan.recipients.size - maxRecipients))
    }
  }

  private def buildPayoutPlan(payInput: InputUTXO,
                              state: RollupInfoState,
                              litHeld: Long,
                              selected: Vector[PayoutRecipient],
                              remainingInTree: Int): PayoutPlan = {
    val totalErg = selected.foldLeft(0L)((sum, r) => Math.addExact(sum, r.ergAmount))
    val totalTokens = selected.foldLeft(0L)((sum, r) => Math.addExact(sum, r.litAmount))
    val totalBondRefund = selected.foldLeft(0L)((sum, r) => Math.addExact(sum, r.bondRefund))
    val remainder = payInput.value - totalErg
    val isFinal = !(totalErg < payInput.value && remainder > MinSuccessorValue)
    val ergDust = if (isFinal) math.max(0L, remainder) else 0L
    val residue = if (isFinal) math.max(0L, litHeld - totalTokens) else 0L
    PayoutPlan(
      isFinal = isFinal,
      amountToPay = totalErg,
      amountTokens = totalTokens,
      litResidue = residue,
      recipients = selected,
      totalBondRefund = totalBondRefund,
      ergDust = ergDust,
      unmatchedMiners = remainingInTree)
  }

  def genPayout(ctx: BlockchainContext,
                wallet: NodeWallet,
                payInput: InputUTXO,
                walletInputs: Seq[InputUTXO],
                latestState: LatestRollup,
                feeOutputs: Seq[UTXO]): SignedTransaction =
    genBatchPayout(ctx, wallet, payInput, walletInputs, latestState, feeOutputs,
      MinerPropositionSource.Empty, maxBatchSize = 1)

  /**
   * Builds and signs a payout transaction covering up to `maxBatchSize` resolved miners from the
   * rollup dictionary. If the signed transaction exceeds `maxTxBytes` or `maxTxCost`, the batch
   * size is adaptively halved down to 1 (always keeping the local miner at index 0).
   */
  def genBatchPayout(ctx: BlockchainContext,
                     wallet: NodeWallet,
                     payInput: InputUTXO,
                     walletInputs: Seq[InputUTXO],
                     latestState: LatestRollup,
                     feeOutputs: Seq[UTXO],
                     propositions: MinerPropositionSource,
                     maxBatchSize: Int = configs.RollupSourceConfig.DefaultPayoutMaxBatchSize,
                     maxTxBytes: Int = DefaultMaxPayoutTxBytes,
                     maxTxCost: Long = Long.MaxValue,
                     planned: Option[PayoutPlan] = None): SignedTransaction = {
    val fullPlan = planned.getOrElse(
      planBatchPayout(wallet, payInput, latestState, propositions, maxBatchSize, Some(ctx)))
    val state = stateOf(payInput, LFSMPhase.PAYOUT)
    val litHeld = RollupProtocol.litToken(payInput.tokens).map(_.amount).getOrElse(0L)

    def isCostLimitFailure(ex: Throwable): Boolean = {
      var cur = ex
      while (cur != null) {
        if (cur.isInstanceOf[sigma.exceptions.CostLimitException] ||
          (cur.isInstanceOf[sigma.exceptions.InterpreterException] &&
            Option(cur.getMessage).exists(_.toLowerCase(java.util.Locale.ROOT).contains("cost")))) {
          return true
        }
        cur = cur.getCause
      }
      false
    }

    @scala.annotation.tailrec
    def buildWithinLimits(limit: Int): SignedTransaction = {
      val plan =
        if (limit >= fullPlan.recipients.size) fullPlan
        else buildPayoutPlan(payInput, state, litHeld, fullPlan.recipients.take(limit),
          fullPlan.unmatchedMiners + (fullPlan.recipients.size - limit))
      scala.util.Try(buildPayoutTx(ctx, wallet, payInput, walletInputs, latestState, feeOutputs, plan)) match {
        case scala.util.Success(signed) =>
          val sizeBytes = signed.toBytes.length
          val txCost = signed.getCost.toLong
          if ((sizeBytes <= maxTxBytes && txCost <= maxTxCost) || limit <= 1) signed
          else buildWithinLimits(math.max(1, limit / 2))
        case scala.util.Failure(ex) if limit > 1 && isCostLimitFailure(ex) =>
          buildWithinLimits(math.max(1, limit / 2))
        case scala.util.Failure(ex) =>
          throw ex
      }
    }

    buildWithinLimits(fullPlan.recipients.size)
  }

  private def buildPayoutTx(ctx: BlockchainContext,
                            wallet: NodeWallet,
                            payInput: InputUTXO,
                            walletInputs: Seq[InputUTXO],
                            latestState: LatestRollup,
                            feeOutputs: Seq[UTXO],
                            plan: PayoutPlan): SignedTransaction = {
    val payout = payoutContract(ctx)
    val otherInputs = walletInputs
    val copiedTree = latestState.rollup.dictionary.copy()
    val keys = plan.recipients.map(_.minerHash)

    val lookUp = copiedTree.lookUp(keys: _*)
    val delete = copiedTree.delete(keys: _*)
    require(lookUp.response.size == keys.size && lookUp.response.forall(_.tryOp.toOption.flatten.isDefined),
      "batched payout lookup did not resolve every planned recipient")

    val state = stateOf(payInput, LFSMPhase.PAYOUT)
    val nftToken = RollupProtocol.rollupNFT(payInput.tokens)
    val litHeld = RollupProtocol.litToken(payInput.tokens)

    val inputWithContext = payInput.setCtxVars(
      ContextVar.of(0.toByte,
        ErgoValue.of(keys.map(k => Colls.fromArray(k)).toArray, ErgoType.collType(scalaByteType))),
      ContextVar.of(1.toByte, lookUp.proof.ergoValue),
      ContextVar.of(2.toByte, delete.proof.ergoValue)
    )

    def tokensFor(r: PayoutRecipient): Seq[Token] =
      if (litHeld.isDefined && r.litAmount > 0) Seq(Token(litHeld.get.id, r.litAmount))
      else Seq.empty[Token]

    if (!plan.isFinal) {
      // Path 2: partial payout. The NFT stays with the successor; only the LIT paid out leaves it.
      val nextTokens = Seq(nftToken) ++
        litHeld.filter(_.amount > plan.amountTokens).map(_ - plan.amountTokens).toSeq
      val nextState = state.withBond(RollupProtocol.releaseBond(state.totalBond, plan.totalBondRefund))
      val successor = UTXO(payout, payInput.value - plan.amountToPay, nextTokens,
        registers = payInput.registers)
        .withReg(0, copiedTree.ergoValue)
        .withReg(3, nextState.ergoValue)
      val minerOutputs = plan.recipients.map(r => UTXO(r.contract, r.ergAmount, tokensFor(r)))
      val totalOutputs = Seq(successor) ++ minerOutputs ++ feeOutputs
      val uTx = TxBuilder(ctx)
        .setInputs((Seq(inputWithContext) ++ otherInputs): _*)
        .setOutputs(totalOutputs: _*)
        .buildTx(0, wallet.p2pk)
      wallet.sign(uTx)
    } else {
      // Path 3: final spend. Only the rollup NFT is burned; any LIT flooring residue is never
      // burned and must leave in an ERG-bearing output to this wallet (funded by a wallet input).
      val walletSum = otherInputs.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
      val feeSum = feeOutputs.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
      val ergDust = payInput.value - plan.amountToPay
      val extraErg = walletSum + ergDust - feeSum
      val walletHasTokens = otherInputs.exists(_.tokens.nonEmpty)

      if (plan.litResidue > 0 && extraErg < UTXO.MIN_CHANGE) {
        throw new IllegalArgumentException(
          s"final payout leaves ${plan.litResidue} LIT, which needs an ERG-bearing change output " +
            s"of at least ${UTXO.MIN_CHANGE} nanoERG (available: $extraErg)")
      }

      // Emit an explicit residue output only for the exact tokenless 2*MIN_FEE funded shape (where
      // sub-minimum ERG dust folds cleanly into the fee box); in all other cases (including
      // wallet-funded fee-less candidates and token-bearing wallet inputs) let TxBuilder emit one
      // unified change box carrying remaining ERG, any wallet tokens, and the LIT residue.
      val useExplicitResidue =
        plan.litResidue > 0 && feeOutputs.nonEmpty && !walletHasTokens &&
          walletSum - feeSum == UTXO.MIN_CHANGE && ergDust < UTXO.MIN_CHANGE
      val residueOutput =
        if (useExplicitResidue)
          litHeld.map(t => UTXO(wallet.contract, UTXO.MIN_CHANGE, Seq(Token(t.id, plan.litResidue)))).toSeq
        else Seq.empty[UTXO]

      // TxBuilder folds a below-minimum remainder into the fee output; with no fee output and no
      // wallet input there is nothing to fold into. Payout.ergo checks miner ERG with `>=` on Path 3
      // for this reason, so the remainder goes to the first miner output (the local miner).
      val feelessNoWallet = feeOutputs.isEmpty && otherInputs.isEmpty
      val minerOutputs = plan.recipients.zipWithIndex.map { case (r, idx) =>
        val value = if (idx == 0 && feelessNoWallet && ergDust > 0 && plan.litResidue == 0)
          r.ergAmount + ergDust
        else r.ergAmount
        UTXO(r.contract, value, tokensFor(r))
      }

      val totalOutputs = minerOutputs ++ residueOutput ++ feeOutputs
      val uTx = TxBuilder(ctx)
        .setInputs((Seq(inputWithContext) ++ otherInputs): _*)
        .setOutputs(totalOutputs: _*)
        // The box is consumed here, so its NFT has nowhere left to go and the contract requires
        // that no output carries it.
        .buildTx(0, wallet.p2pk, Seq(nftToken))
      wallet.sign(uTx)
    }
  }

  /**
   * Slash one miner out of a rollup's evaluation box, using the fraud proof `RollupEvaluator`
   * already found for them.
   *
   * The proof is re-run rather than cached, because it is only valid against the exact tree state
   * it was built on. That re-run is also the check that the fraud is still there: `evaluateFor`
   * returns None when the proof no longer reduces to true, which fails the attempt as a stale stub.
   *
   * @param miner             hashed prop bytes of the miner to slash
   * @param fpContractHashHex which fraud proof contract to use, as found during evaluation
   * @param commitment        Miner Dictionary state, needed only when the chosen proof is
   *                          `FP_NonMatchingCommitment`. Absent makes that rebuild fail rather than
   *                          emit a transaction whose data inputs the contract would index past
   */
  def genFraudProofTransform(ctx: BlockchainContext,
                       wallet: NodeWallet,
                       evalInput: InputUTXO,
                       walletInputs: Seq[InputUTXO],
                       latestState: LatestRollup,
                       feeOutputs: Seq[UTXO],
                       miner: Array[Byte],
                       fpContractHashHex: String,
                       commitment: Option[CommitmentSource] = None,
                       resolved: Option[ResolvedNisps] = None): SignedTransaction = {

    // Compiled once for the JVM's life. This runs inside `attemptTx`, which retries up to five
    // times, so compiling the nine proofs per attempt was 45 compilations for one slash.
    val fpSet = ProtocolContracts(ctx).fraudProofs
    val fpControl = LFSMHelpers.getFPControlBox(ctx, Globals.getNodeConfig.getNodeApi)
    val evaluator = Evaluator(ctx, wallet, evalInput, latestState.rollup, Seq.empty,
      fpControl, new BoxLoader(ctx, Globals.getNodeConfig.getNodeApi), fpSet,
      commitment = commitment, resolved = resolved)
    evaluator.evaluateFor(miner, fpContractHashHex, walletInputs, feeOutputs).getOrElse(throw StubInvalidException(
      s"Fraud proof $fpContractHashHex no longer finds fraud by miner ${Hex.toHexString(miner)}"))
  }
}
