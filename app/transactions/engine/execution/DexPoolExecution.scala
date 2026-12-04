package transactions.engine.execution

import api.LithosApiErrors.{LithosBadRequest, LithosNotFound, LithosStateChanged, LithosUnavailable, LithosUnprocessable}
import api.models._
import api.{IndexedPool, LDPoolIndex}
import configs.{LithosDexOrdersConfig, NodeContext}
import lithosdex.contracts.{LDContracts, LDT2TContracts}
import lithosdex.states.{LDFeeValue, LDT2TFeeValue}
import lithosdex.v2.{LD2Contracts, LD2Swaps}
import lithosdex.{LDHelpers, LDLiquidityPool, LDT2TLiquidityPool}
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.MempoolOptions
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.ergoplatform.sdk.ErgoId
import state.synchronization.CompleteMempool
import transactions.batching.lithosdex._
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.{EngineFunding, FundingAllocation, WalletInventory}
import work.lithos.mutations.{Eip27Adjustment, InputUTXO, Token}

import scala.util.Try
import scala.util.control.NonFatal

/**
 * Orders on any LithosDex pool, ERG/token or token/token, for the `/dex/pools/{poolNft}/orders` routes. The
 * pool comes from [[LDPoolIndex]], which says which deployment it is and whether its genesis is sound; its
 * box, vault and provisions are read live for every quote.
 *
 * A quote is given for any pool. A swap or deposit is refused on a pool whose genesis has problems, which can
 * be drained, and on an unverified pool needs the caller's acknowledgement. A redeem is open on every pool, so
 * liquidity can always leave. A redeem that claims spends the pool's vault, so it takes the one LithosDex
 * mutation lock every vault spend takes.
 *
 * @param heldPlacements placements the LithosDex batcher carried into candidates, which the node may no longer hold
 */
class DexPoolExecution(nodeContext: NodeContext, walletSelector: EngineFunding, index: LDPoolIndex,
                       orderDefaults: LithosDexOrdersConfig = LithosDexOrdersConfig.Default,
                       alive: () => Boolean = () => true,
                       heldPlacements: () => Seq[CompleteMempool.MempoolTx] = () => Seq.empty) {
  import DexPoolExecution.{Fees, Live, LiveN2T, LiveT2T, exact, positive}

  private def nodeApi: NodeApi = nodeContext.getNodeApi
  private def wallet: NodeWallet = nodeContext.getNodeWallet

  /** The same wait as the canonical pool's mutations. */
  protected def mutationWaitMs: Long = 15000L

  // ── swap ──────────────────────────────────────────────────────────────────

  /** Execute a single-pool direct public swap against an authenticated LithosDex V2 hub. */
  def swapV2Hub(deployment: LD2Contracts.Hub, request: LDPoolDirectSwapRequest): LDPoolDirectResult =
    executeV2DirectSwap(deployment.poolNft, request)(ctx => index.v2Hub(ctx, deployment).get)

  /** Execute a single-pool direct public swap against a mint-proven LithosDex V2 CL position. */
  def swapV2Position(positionId: ErgoId, deployment: LD2Contracts.CL, request: LDPoolDirectSwapRequest): LDPoolDirectResult =
    executeV2DirectSwap(positionId, request)(ctx => index.v2Position(ctx, positionId, deployment).get)

  private def executeV2DirectSwap(poolId: ErgoId, request: LDPoolDirectSwapRequest)
                                 (loadPool: BlockchainContext => Option[LD2Swaps.Pool]): LDPoolDirectResult =
    DexAPIExecution.mutating("this V2 swap", mutationWaitMs) {
      nodeContext.getClient.execute { ctx =>
        val pool = loadPool(ctx).getOrElse(throw LithosNotFound(s"no authenticated LithosDex V2 pool with id $poolId"))
        expectBox("pool", request.expectedPoolBoxId, pool.input, box => LithosStateChanged(_, poolBoxId = Some(box)))

        val amountIn   = positive("amountIn", request.amountIn)
        val minOutput  = positive("minOutput", request.minOutput)
        val isErgIn    = request.tokenIn.equalsIgnoreCase("ERG")
        if (!isErgIn && !request.tokenIn.equalsIgnoreCase(pool.tokenY.toString)) {
          throw LithosBadRequest(s"'tokenIn' must be ERG or ${pool.tokenY}")
        }

        val quote = pool.quote(amountIn, isErgIn).filter(_.amountOut >= minOutput).getOrElse(
          throw LithosUnprocessable("the current V2 quote is below the minimum payout")
        )
        if (pool.session.head >= ctx.getHeight) {
          throw LithosUnprocessable("the V2 pool already opened a protected session")
        }

        val neededErg    = if (isErgIn) Math.addExact(amountIn, 2L * Parameters.MinFee) else 2L * Parameters.MinFee
        val neededTokens = if (isErgIn) Seq.empty else Seq(Token(pool.tokenY, amountIn))

        require(alive(), "engine attempt was superseded")
        val fundingAllocation = walletSelector.reserve(neededErg, neededTokens)
        val signedTx = try {
          val unsignedTx = LD2Swaps.direct(ctx, pool, amountIn, isErgIn, minOutput, fundingAllocation.inputs, wallet.p2pk, wallet.p2pk).get
          require(alive(), "engine attempt was superseded before signing")
          wallet.sign(unsignedTx)
        } catch {
          case NonFatal(ex) =>
            fundingAllocation.release()
            throw ex
        }

        val broadcastResult = new EngineBroadcast(walletSelector.walletRef, nodeApi)
          .send(signedTx, Seq(fundingAllocation), s"dex-v2:$poolId", alive)
        LDPoolDirectResult(broadcastResult.outcome, broadcastResult.txId, poolId.toString, "SWAP", LDAmounts(amountIn), LDAmounts(quote.amountOut))
      }
    }

  def checkSwap(poolNft: String, request: LDPoolSwapRequest): LDPoolSwapQuote = withPool(poolNft) { (ctx, live) =>
    swapQuote(live, request.tokenIn, positive("amountIn", request.amountIn), orderFees(request.executorFee,
      request.maxMinerFee))
  }

  def placeSwap(poolNft: String, request: LDPoolSwapExecuteRequest): LDPoolOrderPlaced = withPool(poolNft) { (ctx, live) =>
    tradable(live.indexed, request.acknowledgeUnverified.contains(true))
    val amountIn = positive("amountIn", request.amountIn)
    // A zero floor fills at whatever price the pool offers when the order executes
    val minOutput = positive("minOutput", request.minOutput)
    val fees = orderFees(request.executorFee, request.maxMinerFee)
    val plan = live match {
      case n: LiveN2T => exact(LDOrderTransactions.swap(ctx, wallet, n.pool, amountIn, ergIn(n, request.tokenIn),
        minOutput, fees.executorFee, fees.maxMinerFee))
      case t: LiveT2T => LDOrderTransactions.t2tSwap(ctx, wallet, t.pool, sideOf(t, request.tokenIn), amountIn,
        minOutput, fees.executorFee, fees.maxMinerFee)
    }
    placed(ctx, live, "SWAP", plan)
  }

  private def swapQuote(live: Live, tokenIn: String, amountIn: Long, fees: Fees): LDPoolSwapQuote = live match {
    case n: LiveN2T =>
      val sellsErg = ergIn(n, tokenIn)
      val q = n.pool.simSwap(amountIn, sellsErg)
      val least = if (q.amountOut <= 0) None else n.pool.simSwapForOutput(q.amountOut, sellsErg).map(_.amountIn)
      LDPoolSwapQuote(n.indexed.nft, tokenIn, if (sellsErg) n.pool.tokenY.toString else "ERG", LDAmounts(amountIn),
        LDAmounts(q.amountOut), least.map(LDAmounts(_)),
        LDAmounts(if (sellsErg) q.amountOut else q.amountOut - fees.executorFee),
        q.isExecutable, LDAmounts(fees.executorFee), LDAmounts(fees.maxMinerFee),
        LDAmounts(exact(LDOrderTransactions.swapValue(amountIn, sellsErg, fees.executorFee))),
        if (sellsErg) Seq.empty else Seq(LDTokenAmount(n.pool.tokenY.toString, LDAmounts(amountIn))),
        LDAmounts(LDOrderTransactions.RETURNED), LDAmounts(LithosDexTransactions.TX_FEE), q.priceImpact,
        LDAmounts(q.protocolFee), LDAmounts(q.ammFee))
    case t: LiveT2T =>
      val sold = sideOf(t, tokenIn)
      val xIn = sold == t.pool.tokenX
      val q = t.pool.simSwap(amountIn, xIn)
      val least = if (q.amountOut <= 0) None else t.pool.simSwapForOutput(q.amountOut, xIn).map(_.amountIn)
      LDPoolSwapQuote(t.indexed.nft, sold.toString, (if (xIn) t.pool.tokenY else t.pool.tokenX).toString,
        LDAmounts(amountIn), LDAmounts(q.amountOut), least.map(LDAmounts(_)), LDAmounts(q.amountOut), q.isExecutable,
        LDAmounts(fees.executorFee), LDAmounts(fees.maxMinerFee),
        LDAmounts(exact(LDOrderTransactions.t2tOrderValue(fees.executorFee))),
        Seq(LDTokenAmount(sold.toString, LDAmounts(amountIn))),
        LDAmounts(LDOrderTransactions.RETURNED), LDAmounts(LithosDexTransactions.TX_FEE), q.priceImpact,
        LDAmounts(q.protocolFee), LDAmounts(q.ammFee))
  }

  // ── deposit ───────────────────────────────────────────────────────────────

  def checkDeposit(poolNft: String, request: LDPoolDepositRequest): LDPoolDepositQuote = withPool(poolNft) { (_, live) =>
    val amountX = positive("amountX", request.amountX)
    val amountY = positive("amountY", request.amountY)
    val fees = orderFees(request.executorFee, request.maxMinerFee)
    val (shares, takenX, takenY, excessX, excessY, supply) = live match {
      case n: LiveN2T =>
        val s = LithosDexExecution.depositSplit(n.pool, amountX, amountY)
        (s.shares, s.takenX, s.takenY, s.excessX, s.excessY, n.pool.supply)
      case t: LiveT2T =>
        val s = LDT2TExecution.depositSplit(t.pool, amountX, amountY)
        (s.shares, s.takenX, s.takenY, s.excessX, s.excessY, t.pool.supply)
    }
    val issued = shares.max(0)
    val (ergNeeded, tokens) = live match {
      case n: LiveN2T => (exact(LDOrderTransactions.depositValue(amountX, fees.executorFee)),
        Seq(LDTokenAmount(n.pool.tokenY.toString, LDAmounts(amountY))))
      case t: LiveT2T => (exact(LDOrderTransactions.t2tDepositValue(fees.executorFee)),
        Seq(LDTokenAmount(t.pool.tokenX.toString, LDAmounts(amountX)), LDTokenAmount(t.pool.tokenY.toString, LDAmounts(amountY))))
    }
    LDPoolDepositQuote(live.indexed.nft, LDAmounts(issued), LDAmounts(takenX), LDAmounts(takenY), LDAmounts(excessX),
      LDAmounts(excessY), if (issued <= 0) 0.0 else issued.toDouble / (BigInt(supply) + issued).toDouble,
      LDAmounts(LDHelpers.PROVISION_MIN), LDAmounts(fees.executorFee), LDAmounts(fees.maxMinerFee), LDAmounts(ergNeeded),
      tokens, LDAmounts(LDOrderTransactions.RETURNED), LDAmounts(LithosDexTransactions.TX_FEE))
  }

  def placeDeposit(poolNft: String, request: LDPoolDepositExecuteRequest): LDPoolOrderPlaced = withPool(poolNft) { (ctx, live) =>
    tradable(live.indexed, request.acknowledgeUnverified.contains(true))
    val amountX = positive("amountX", request.amountX)
    val amountY = positive("amountY", request.amountY)
    // The only protection a deposit order has against a pool moved earlier in the same block
    val minShares = positive("minShares", request.minShares)
    val fees = orderFees(request.executorFee, request.maxMinerFee)
    val plan = live match {
      case n: LiveN2T =>
        if (!n.pool.canDeposit) throw LithosUnprocessable("the pool has no provision tokens left, so no deposit can fill")
        exact(LDOrderTransactions.deposit(ctx, wallet, n.pool, amountX, amountY, minShares, fees.executorFee, fees.maxMinerFee))
      case t: LiveT2T =>
        if (!t.pool.canDeposit) throw LithosUnprocessable("the pool has no provision tokens left, so no deposit can fill")
        LDOrderTransactions.t2tDeposit(ctx, wallet, t.pool, amountX, amountY, minShares, fees.executorFee, fees.maxMinerFee)
    }
    placed(ctx, live, "DEPOSIT", plan)
  }

  // ── redeem ────────────────────────────────────────────────────────────────

  def checkRedeem(poolNft: String, request: LDPoolRedeemRequest): LDPoolRedeemQuote = withPool(poolNft) { (ctx, live) =>
    val fees = orderFees(request.executorFee, request.maxMinerFee)
    val prov = provision(ctx, live, request.provisionBoxId)
    val (amountX, amountY, within) = redeemShare(live, prov)
    val (claimX, claimY) = claimable(ctx, live, prov)
    val (ergBack, ergNeeded) = live match {
      // An ERG/token order pays its fee out of the reserves it releases
      case _: LiveN2T => (BigInt(prov.value) + LDOrderTransactions.RETURNED - fees.executorFee, LDOrderTransactions.RETURNED)
      case _: LiveT2T => (BigInt(prov.value) + LDOrderTransactions.RETURNED, LDOrderTransactions.t2tOrderValue(fees.executorFee))
    }
    LDPoolRedeemQuote(live.indexed.nft, prov.boxId, LDAmounts(prov.shares), LDAmounts(amountX), LDAmounts(amountY),
      LDAmounts(claimX), LDAmounts(claimY), LDAmounts(prov.value), LDAmounts(ergBack), within,
      LDAmounts(fees.executorFee), LDAmounts(fees.maxMinerFee), LDAmounts(ergNeeded),
      LDAmounts(LithosDexTransactions.TX_FEE))
  }

  /** Open on every pool, whatever its genesis: a provider must always be able to take their liquidity out. */
  def placeRedeem(poolNft: String, request: LDPoolRedeemRequest): LDPoolOrderPlaced =
    DexAPIExecution.mutating("this redeem order", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        val fees = orderFees(request.executorFee, request.maxMinerFee)
        val prov = provision(ctx, live, request.provisionBoxId)
        val (_, _, within) = redeemShare(live, prov)
        if (!within) throw LithosUnprocessable(
          s"closing provision ${prov.boxId} would take supply under ${LDHelpers.MIN_SUPPLY}, which the pool refuses")
        val vaultBox = vault(ctx, live)
        val plan = live match {
          case n: LiveN2T =>
            val v = LDFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
            val claim = v.canClaim(prov.entryX, prov.entryY)
            val (owedX, owedY) = v.owed(prov.shares, prov.entryX, prov.entryY)
            // Placing without the claim would forfeit these fees, so a vault that cannot pay them refuses the order
            if (claim && (v.payableX < owedX || v.payableY < owedY)) throw LithosUnprocessable(
              s"the vault can pay ${v.payableX} and ${v.payableY} of the $owedX and $owedY provision ${prov.boxId} is owed")
            LDOrderTransactions.redeem(ctx, wallet, n.contracts, n.pool, prov, if (claim) Some(vaultBox) else None,
              fees.executorFee, fees.maxMinerFee)
          case t: LiveT2T =>
            val v = LDT2TFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
            val claim = v.canClaim(prov.entryX, prov.entryY)
            val (owedX, owedY) = v.owed(prov.shares, prov.entryX, prov.entryY)
            if (claim && (v.payableX < owedX || v.payableY < owedY)) throw LithosUnprocessable(
              s"the vault can pay ${v.payableX} and ${v.payableY} of the $owedX and $owedY provision ${prov.boxId} is owed")
            LDOrderTransactions.t2tRedeem(ctx, wallet, t.contracts, t.pool, prov, if (claim) Some(vaultBox) else None,
              fees.executorFee, fees.maxMinerFee)
        }
        placed(ctx, live, "REDEEM", plan)
      }
    }

  // ── direct spends ─────────────────────────────────────────────────────────

  def checkDirectSwap(poolNft: String, request: LDPoolSwapRequest): LDPoolDirectSwapQuote = withPool(poolNft) { (_, live) =>
    directSwapQuote(live, request.tokenIn, positive("amountIn", request.amountIn))
  }

  private def directSwapQuote(live: Live, tokenIn: String, amountIn: Long): LDPoolDirectSwapQuote = {
    val fee = LDAmounts(LithosDexTransactions.TX_FEE)
    live match {
      case n: LiveN2T =>
        val sellsErg = ergIn(n, tokenIn)
        val q = n.pool.simSwap(amountIn, sellsErg)
        val least = if (q.amountOut <= 0) None else n.pool.simSwapForOutput(q.amountOut, sellsErg).map(_.amountIn)
        val (in, out) = if (sellsErg) ("ERG", n.pool.tokenY.toString) else (n.pool.tokenY.toString, "ERG")
        LDPoolDirectSwapQuote(n.indexed.nft, in, out, LDAmounts(amountIn), LDAmounts(q.amountOut), least.map(LDAmounts(_)),
          q.isExecutable, q.priceImpact, LDAmounts(q.protocolFee), LDAmounts(q.ammFee), fee, n.box.id.toString)
      case t: LiveT2T =>
        val xIn = sideOf(t, tokenIn) == t.pool.tokenX
        val q = t.pool.simSwap(amountIn, xIn)
        val least = if (q.amountOut <= 0) None else t.pool.simSwapForOutput(q.amountOut, xIn).map(_.amountIn)
        val (in, out) = if (xIn) (t.pool.tokenX, t.pool.tokenY) else (t.pool.tokenY, t.pool.tokenX)
        LDPoolDirectSwapQuote(t.indexed.nft, in.toString, out.toString, LDAmounts(amountIn), LDAmounts(q.amountOut),
          least.map(LDAmounts(_)), q.isExecutable, q.priceImpact, LDAmounts(q.protocolFee), LDAmounts(q.ammFee), fee,
          t.box.id.toString)
    }
  }

  /** Spends the pool now, the network fee paid from this wallet. Gated like a swap order. */
  def swap(poolNft: String, request: LDPoolDirectSwapRequest): LDPoolDirectResult =
    DexAPIExecution.mutating("this swap", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        tradable(live.indexed, request.acknowledgeUnverified.contains(true))
        expectBox("pool", request.expectedPoolBoxId, live.box, id => LithosStateChanged(_, poolBoxId = Some(id)))
        val amountIn = positive("amountIn", request.amountIn)
        // A zero floor would accept whatever the pool returns
        val minOutput = positive("minOutput", request.minOutput)
        val q = directSwapQuote(live, request.tokenIn, amountIn)
        if (!q.executable) throw LithosUnprocessable(s"the pool cannot fill a swap of $amountIn at its current depth")
        if (BigInt(q.amountOut) < minOutput) throw LithosUnprocessable(
          s"the pool now returns ${q.amountOut}, below the $minOutput floor")
        val (sent, out) = live match {
          case n: LiveN2T =>
            val built = fund(LithosDexTransactions.swap(ctx, wallet, n.contracts, n.box, amountIn, ergIn(n, request.tokenIn),
              minOutput), (_: LDSwapTx) => ())
            (send(built), built.value.quote.amountOut)
          case t: LiveT2T =>
            val built = fund(LithosDexTransactions.t2tSwap(ctx, wallet, t.contracts, t.box, amountIn,
              sideOf(t, request.tokenIn) == t.pool.tokenX, minOutput), (_: LDT2TSwapTx) => ())
            (send(built), built.value.quote.amountOut)
        }
        LDPoolDirectResult(sent.outcome, sent.txId, live.indexed.nft, "SWAP", LDAmounts(amountIn), LDAmounts(out))
      }
    }

  def checkDirectDeposit(poolNft: String, request: LDPoolDepositRequest): LDPoolDirectDepositQuote =
    withPool(poolNft) { (_, live) =>
      directDepositQuote(live, positive("amountX", request.amountX), positive("amountY", request.amountY))
    }

  /** The most shares the offered amounts buy, what the pool takes for them, and what stays in the wallet. */
  private def directDepositQuote(live: Live, amountX: Long, amountY: Long): LDPoolDirectDepositQuote = {
    val (shares, takenX, takenY, share, ergX) = live match {
      case n: LiveN2T =>
        val q = n.pool.simDeposit(amountX, amountY)
        (q.shares, q.amountX, q.amountY, q.shareOfSupply, q.amountX)
      case t: LiveT2T =>
        val q = t.pool.simDeposit(amountX, amountY)
        (q.shares, q.amountX, q.amountY, q.shareOfSupply, 0L)
    }
    val ergNeeded = ergX + LDHelpers.PROVISION_MIN + LithosDexTransactions.OWNER_BOX_VALUE + LithosDexTransactions.TX_FEE
    LDPoolDirectDepositQuote(live.indexed.nft, LDAmounts(shares), LDAmounts(takenX), LDAmounts(takenY),
      LDAmounts(amountX - takenX), LDAmounts(amountY - takenY), share, LDAmounts(LDHelpers.PROVISION_MIN),
      LDAmounts(ergNeeded), LDAmounts(LithosDexTransactions.TX_FEE), live.box.id.toString)
  }

  /** Opens a provision now for the most shares the offer buys, refused below `minShares`. Gated like a deposit order. */
  def deposit(poolNft: String, request: LDPoolDirectDepositRequest): LDPoolDirectResult =
    DexAPIExecution.mutating("this deposit", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        tradable(live.indexed, request.acknowledgeUnverified.contains(true))
        expectBox("pool", request.expectedPoolBoxId, live.box, id => LithosStateChanged(_, poolBoxId = Some(id)))
        val minShares = positive("minShares", request.minShares)
        val canDeposit = live match { case n: LiveN2T => n.pool.canDeposit; case t: LiveT2T => t.pool.canDeposit }
        if (!canDeposit) throw LithosUnprocessable("the pool has no provision tokens left, so it takes no deposit")
        val q = directDepositQuote(live, positive("amountX", request.amountX), positive("amountY", request.amountY))
        val shares = BigInt(q.shares).toLong
        if (shares <= 0) throw LithosUnprocessable("the offer is too small to buy a single share")
        if (shares < minShares) throw LithosUnprocessable(s"the pool now issues $shares shares, below the $minShares floor")
        val (sent, ownerNft, provisionBox) = live match {
          case n: LiveN2T =>
            val built = fund(LithosDexTransactions.deposit(ctx, wallet, n.contracts, n.box, shares), (_: LDDepositTx) => ())
            (send(built), built.value.ownerNFT, built.value.provisionBoxId)
          case t: LiveT2T =>
            val built = fund(LithosDexTransactions.t2tDeposit(ctx, wallet, t.contracts, t.box, shares), (_: LDT2TDepositTx) => ())
            (send(built), built.value.ownerNFT, built.value.provisionBoxId)
        }
        LDPoolDirectResult(sent.outcome, sent.txId, live.indexed.nft, "DEPOSIT", q.takenX, q.takenY, Some(q.shares),
          Some(ownerNft.toString), Some(provisionBox))
      }
    }

  def checkDirectRedeem(poolNft: String, request: LDPoolRedeemRequest): LDPoolDirectRedeemQuote =
    withPool(poolNft) { (ctx, live) =>
      val prov = provision(ctx, live, request.provisionBoxId)
      directRedeemQuote(ctx, live, prov)
    }

  private def directRedeemQuote(ctx: BlockchainContext, live: Live, prov: LDBoxes.Provision): LDPoolDirectRedeemQuote = {
    val (amountX, amountY, within) = redeemShare(live, prov)
    // Settled but unclaimed fees die with the provision box; a direct redemption claims nothing first
    val (owedX, owedY) = claimable(ctx, live, prov)
    LDPoolDirectRedeemQuote(live.indexed.nft, prov.boxId, LDAmounts(prov.shares), LDAmounts(amountX), LDAmounts(amountY),
      LDAmounts(prov.value), LDAmounts(owedX.max(0L)), LDAmounts(owedY.max(0L)), within,
      LDAmounts(LithosDexTransactions.TX_FEE), live.box.id.toString)
  }

  /**
   * Closes one of this wallet's provisions now. Open on every pool, as redeem orders are. Forfeits any fees the vault
   * owes the provision, so it needs `acknowledgeUnclaimedFees` when there are some.
   */
  def redeem(poolNft: String, request: LDPoolDirectRedeemRequest): LDPoolDirectResult =
    DexAPIExecution.mutating("this redemption", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        expectBox("pool", request.expectedPoolBoxId, live.box, id => LithosStateChanged(_, poolBoxId = Some(id)))
        val prov = provision(ctx, live, request.provisionBoxId)
        val q = directRedeemQuote(ctx, live, prov)
        if (!q.withinMinSupply) throw LithosUnprocessable(
          s"closing provision ${prov.boxId} would take supply under ${LDHelpers.MIN_SUPPLY}, which the pool refuses")
        if ((BigInt(q.unclaimedX) > 0 || BigInt(q.unclaimedY) > 0) && !request.acknowledgeUnclaimedFees.contains(true))
          throw LithosBadRequest(s"provision ${prov.boxId} is owed ${q.unclaimedX} and ${q.unclaimedY} in fees, which " +
            "redeeming it destroys: claim them first, or set 'acknowledgeUnclaimedFees' to true")
        val sent = send(live match {
          case n: LiveN2T => fund(LithosDexTransactions.redeem(ctx, wallet, n.contracts, n.box, prov), (_: LDRedeemTx) => ())
          case t: LiveT2T => fund(LithosDexTransactions.t2tRedeem(ctx, wallet, t.contracts, t.box, prov), (_: LDRedeemTx) => ())
        })
        LDPoolDirectResult(sent.outcome, sent.txId, live.indexed.nft, "REDEEM", q.amountX, q.amountY, Some(q.shares))
      }
    }

  private def redeemShare(live: Live, prov: LDBoxes.Provision): (Long, Long, Boolean) = live match {
    case n: LiveN2T => val q = n.pool.simRedeem(prov.shares); (q.amountX, q.amountY, q.withinMinSupply)
    case t: LiveT2T => val q = t.pool.simRedeem(prov.shares); (q.amountX, q.amountY, q.withinMinSupply)
  }

  /** What the vault owes `prov` now, which a redeem placement claims; nothing when it accepts no claim. */
  private def claimable(ctx: BlockchainContext, live: Live, prov: LDBoxes.Provision): (Long, Long) = {
    val box = vault(ctx, live)
    live match {
      case _: LiveN2T =>
        val v = LDFeeValue.fromBox(box, 0, ctx.getHeight)
        if (v.canClaim(prov.entryX, prov.entryY)) v.owed(prov.shares, prov.entryX, prov.entryY) else (0L, 0L)
      case _: LiveT2T =>
        val v = LDT2TFeeValue.fromBox(box, 0, ctx.getHeight)
        if (v.canClaim(prov.entryX, prov.entryY)) v.owed(prov.shares, prov.entryX, prov.entryY) else (0L, 0L)
    }
  }

  // ── this wallet's orders ──────────────────────────────────────────────────

  /** This wallet's orders on the pool, confirmed and unconfirmed, each with whether it would fill now. */
  def listOrders(poolNft: String): LDOrderList = withPool(poolNft) { (ctx, live) =>
    val owners = wallet.signableTrees
    live match {
      case n: LiveN2T =>
        val owned = LDOrderBook.ownedOn(nodeApi, LDOrderBook.Family.ErgToken, n.indexed.nft, owners, mempoolSnapshot(),
          heldPlacements())
        val provisions = LDOrderViews.redeemProvisions(ctx, nodeApi, n.contracts.provisionGuard.ergoTreeHex,
          n.contracts.provToken.toString, owned.map(_.order).collect { case r: LithosDexOrder.Redeem => r.ownerNft }.toSet)
        LDOrderList(owned.map(LDOrderViews.ergToken(ctx, _, n.pool, provisions)))
      case t: LiveT2T =>
        val owned = LDOrderBook.ownedOn(nodeApi, LDOrderBook.Family.TokenToken, t.indexed.nft, owners, mempoolSnapshot(),
          heldPlacements())
        val provisions = LDOrderViews.redeemProvisions(ctx, nodeApi, t.contracts.provisionGuard.ergoTreeHex,
          t.contracts.provToken.toString, owned.map(_.order).collect { case r: LDT2TOrder.Redeem => r.ownerNft }.toSet)
        LDOrderList(owned.map(LDOrderViews.tokenToken(ctx, _, t.pool, provisions)))
    }
  }

  // ── this wallet's provisions ──────────────────────────────────────────────

  /**
   * This wallet's provisions on the pool: those whose ownership NFT it holds, and those whose NFT waits in one of its
   * redeem orders there. Only the pool's own guard is scanned, and a box is decoded only when its R6 names one of
   * those NFTs. Never partial: a scan cut short at its ceiling refuses to answer.
   */
  def listProvisions(poolNft: String): LDProvisionList = withPool(poolNft) { (ctx, live) =>
    val inOrders = LDOrderBook.redeemOrdersOn(nodeApi, live.indexed.nft, wallet.signableTrees,
      tokenToken = live.isInstanceOf[LiveT2T])
    val owners = LDBoxes.walletTokenIds(nodeApi) ++ inOrders.keySet
    def owned(guard: String, provToken: String): Seq[LDBoxes.Provision] = {
      val (found, complete) = LDBoxes.provisionsOwnedBy(ctx, nodeApi, guard, provToken, owners, MempoolOptions.WithMempool)
      if (!complete) throw new LDBoxes.IndexTruncatedException(
        s"pool ${live.indexed.nft} has more provisions than one scan reads, so this answer would be partial")
      found
    }
    val vaultBox = vault(ctx, live)
    val described = live match {
      case n: LiveN2T =>
        val v = LDFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
        owned(n.contracts.provisionGuard.ergoTreeHex, n.contracts.provToken.toString).map(p => LDOrderViews.provision(p,
          n.pool.feesAccrued(p.shares, p.entryX, p.entryY), v.owed(p.shares, p.entryX, p.entryY),
          v.canClaim(p.entryX, p.entryY), n.pool.shareOfSupply(p.shares)))
      case t: LiveT2T =>
        val v = LDT2TFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
        owned(t.contracts.provisionGuard.ergoTreeHex, t.contracts.provToken.toString).map(p => LDOrderViews.provision(p,
          t.pool.feesAccrued(p.shares, p.entryX, p.entryY), v.owed(p.shares, p.entryX, p.entryY),
          v.canClaim(p.entryX, p.entryY), t.pool.shareOfSupply(p.shares)))
    }
    // A provision whose NFT waits in a redeem order cannot be claimed until that order fills or is cancelled
    LDProvisionList(described.map { p =>
      val order = inOrders.get(p.ownerNFT)
      p.copy(canClaim = p.canClaim && order.isEmpty, redeemOrderBoxId = order)
    })
  }

  // ── provision NFTs ────────────────────────────────────────────────────────

  /**
   * Which of `tokenIds` own, or owned, a provision: each with its pool, how it was minted, and the provision now.
   * A deposit's NFT takes the id of the pool box the deposit spent, so one indexed box read rules out most tokens;
   * a pool creator's NFT is minted apart and is named by the pool's genesis, which the index already holds. The
   * rest are grouped by pool, whose guard is scanned once for all of them. Public reads cache settled answers for
   * the canonical tip `(height, headerId)` they were read at; how an NFT was minted never changes and is kept
   * separately in `nftMints`. When `requireFresh` is true (used by signing guards), the snapshot must match the
   * node's current canonical tip and `nftAnswers` is bypassed so mempool deposits or dropped redemptions since an
   * earlier lookup at the same tip are always observed live. Any token whose ownership cannot be verified (truncated
   * index, unreadable pool genesis, or failed metadata read) fails closed with [[LithosUnavailable]] and is never
   * cached as a negative answer.
   */
  def lookupNfts(tokenIds: Seq[String], requireFresh: Boolean = false): Map[String, DexPoolExecution.NftFound] = {
    val ids = tokenIds.map(_.toLowerCase).distinct
    if (ids.size > DexPoolExecution.MaxNftLookups) throw LithosBadRequest(
      s"at most ${DexPoolExecution.MaxNftLookups} token ids per request, got ${ids.size}")
    ids.find(!_.matches("[0-9a-f]{64}")).foreach(id => throw LithosBadRequest(s"'$id' is not a 64-character token id"))
    val snapshot = if (requireFresh) index.freshSnapshot() else index.snapshot()
    if (snapshot.status != "ready") throw LithosUnavailable("the pool index is still building; retry shortly")
    val tipKey = (snapshot.height, snapshot.headerId)
    // Signing guards (`requireFresh`) always recheck live mempool ownership and never reuse tip-scoped `nftAnswers`,
    // since pending deposits or dropped redemptions change live ownership without advancing `(height, headerId)`.
    val cached =
      if (requireFresh) Map.empty[String, Option[DexPoolExecution.NftFound]]
      else Option(nftAnswers.get()).filter(_._1 == tipKey).map(_._2).getOrElse(Map.empty)
    val todo = ids.filterNot(cached.contains)
    val read = if (todo.isEmpty) Map.empty[String, (DexPoolExecution.NftVerdict, Boolean)]
      else readNfts(todo, snapshot, requireFresh)
    val unknown = read.collect { case (id, (DexPoolExecution.NftVerdict.Unknown(reason), _)) => id -> reason }
    val verified = read.collect {
      case (id, (DexPoolExecution.NftVerdict.Found(nft), true)) => id -> Some(nft)
      case (id, (DexPoolExecution.NftVerdict.NotNft, true)) => id -> None
    }
    if (!requireFresh && verified.nonEmpty) nftAnswers.updateAndGet { held =>
      val base = Option(held).filter(_._1 == tipKey).map(_._2).getOrElse(Map.empty)
      if (base.size + verified.size > DexPoolExecution.MaxCachedNftAnswers) held else (tipKey, base ++ verified)
    }
    if (unknown.nonEmpty) {
      val reason = unknown.values.head
      throw LithosUnavailable(s"$reason, so ${unknown.size} token(s) cannot be ruled out as provision NFTs " +
        s"(${unknown.keys.take(3).mkString(", ")}); retry once complete")
    }
    ids.flatMap(id => cached.get(id).orElse(verified.get(id)).flatten.orElse(read.get(id).collect {
      case (DexPoolExecution.NftVerdict.Found(nft), _) => nft
    }).map(id -> _)).toMap
  }

  /** Verified answers for the `(height, headerId)` snapshot they were read against, by token id. None is verified "no NFT". */
  private val nftAnswers =
    new java.util.concurrent.atomic.AtomicReference[((Int, String), Map[String, Option[DexPoolExecution.NftFound]])]()
  /** How each NFT was minted, by token id; None when its box is a pool's but no deposit made it an owner. */
  private val nftMints = new java.util.concurrent.ConcurrentHashMap[String, Option[DexPoolExecution.NftMint]]()

  private def readNfts(ids: Seq[String], snapshot: api.PoolIndexSnapshot,
                       requireFresh: Boolean): Map[String, (DexPoolExecution.NftVerdict, Boolean)] = {
    import DexPoolExecution.{NftFound, NftLive, NftMint, NftVerdict}
    val pools = snapshot.pools
    val byNft = pools.map(p => p.nft -> p).toMap
    val atGenesis = pools.flatMap(p => p.genesisProvisions.map(g => g.owner -> (p, g))).toMap
    def treeOf(p: IndexedPool) = p.n2t.map(_.liquidityPool.ergoTreeHex).orElse(p.t2t.map(_.liquidityPool.ergoTreeHex))
    def matchPool(box: node.model.NodeBox): Option[IndexedPool] = for {
      first <- box.assets.headOption
      pool <- byNft.get(first.tokenId) if treeOf(pool).contains(box.ergoTree)
    } yield pool
    def matchPoolBox(id: String, box: node.model.NodeBox): Option[IndexedPool] =
      if (box.boxId == id) matchPool(box) else None
    var unindexedBoxes = Set.empty[String]
    var unconfirmedPoolBoxes = Set.empty[String]
    var mempoolError = Option.empty[String]
    def checkUnconfirmed(id: String): Option[IndexedPool] = {
      val fromInput = Option(nodeApi.unconfirmedInputByBoxId(id)) match {
        case Some(scala.util.Success(Some(tx))) =>
          if (tx.inputs.headOption.exists(_.boxId == id)) tx.outputs.flatMap(matchPool).headOption else None
        case Some(scala.util.Success(None)) | None => None
        case Some(scala.util.Failure(ex)) =>
          if (mempoolError.isEmpty)
            mempoolError = Some(s"could not read unconfirmed box $id from the node (${ex.getMessage})")
          None
      }
      fromInput.orElse(Option(nodeApi.unconfirmedOutputByBoxId(id)) match {
        case Some(scala.util.Success(Some(box))) => matchPoolBox(id, box)
        case Some(scala.util.Success(None)) | None => None
        case Some(scala.util.Failure(ex)) =>
          if (mempoolError.isEmpty)
            mempoolError = Some(s"could not read unconfirmed box $id from the node (${ex.getMessage})")
          None
      })
    }
    // Each id's pool, and the pool box its deposit spent when genesis did not mint it
    val resolved = ids.flatMap { id =>
      atGenesis.get(id).map { case (pool, _) => (id, pool, Option.empty[node.model.IndexedBox]) }.orElse {
        val box = nodeApi.indexedBoxById(id).getOrElse(throw LithosUnavailable(s"could not read box $id from the node"))
        box match {
          case Some(b) => matchPoolBox(id, b.box).map(pool => (id, pool, Some(b)))
          case None =>
            checkUnconfirmed(id) match {
              case Some(pool) =>
                unconfirmedPoolBoxes += id
                Some((id, pool, Option.empty[node.model.IndexedBox]))
              case None =>
                unindexedBoxes += id
                None
            }
        }
      }
    }
    // A creator's NFT whose pool genesis the index could not read: the NFT's own description names its pool. That
    // is only where to look; a provision under that pool's guard naming the token is the proof, as for any other.
    val unresolved = ids.filterNot(id => resolved.exists(_._1 == id))
    val unresolvedSet = unresolved.toSet
    val (hinted, knownTokens, metadataError) = if (unresolved.isEmpty) (Seq.empty, Set.empty[String], Option.empty[String])
    else Option(nodeApi.tokensByIds(unresolved)) match {
      case Some(scala.util.Success(infos)) =>
        val known = infos.map(_.id.toLowerCase).toSet
        val matched = infos.flatMap { t =>
          val tid = t.id.toLowerCase
          DexPoolExecution.PoolNamed.findFirstMatchIn(Option(t.description).getOrElse("")).map(_.group(1))
            .flatMap(byNft.get).filter(_ => unresolvedSet.contains(tid))
            .map(pool => (tid, pool, Option.empty[node.model.IndexedBox]))
        }
        (matched, known, None)
      case Some(scala.util.Failure(ex)) =>
        (Seq.empty, Set.empty[String], Some(s"could not read token metadata from the node (${ex.getMessage})"))
      case None =>
        (Seq.empty, Set.empty[String], Some("could not read token metadata from the node"))
    }
    val candidates = resolved ++ hinted
    val found = candidates.groupBy(_._2.nft).flatMap { case (nft, group) =>
      withIndexedPool(group.head._2) { (ctx, live) =>
        val (guard, provToken) = live match {
          case n: LiveN2T => (n.contracts.provisionGuard.ergoTreeHex, n.contracts.provToken.toString)
          case t: LiveT2T => (t.contracts.provisionGuard.ergoTreeHex, t.contracts.provToken.toString)
        }
        val (owned, complete) = LDBoxes.provisionsOwnedBy(ctx, nodeApi, guard, provToken, group.map(_._1).toSet,
          MempoolOptions.WithMempool)
        if (!complete) throw new LDBoxes.IndexTruncatedException(
          s"pool $nft has more provisions than one scan reads, so this answer would be partial")
        val byOwner = owned.map(p => p.ownerNFT.toString -> p).toMap
        lazy val vaultBox = vault(ctx, live)
        group.map { case (id, _, mintedFrom) =>
          val mint = mintedFrom match {
            case None => atGenesis.get(id).map { case (_, g) =>
              NftMint(g.height, g.shares, g.amountX, g.amountY, BigInt(0), BigInt(0), genesis = true) }
            case Some(poolBox) => mintOf(ctx, id, poolBox, live, guard, provToken)
          }
          val now = byOwner.get(id).map { p =>
            val (described, x, y) = live match {
              case n: LiveN2T =>
                val v = LDFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
                val q = n.pool.simRedeem(p.shares)
                (LDOrderViews.provision(p, n.pool.feesAccrued(p.shares, p.entryX, p.entryY), v.owed(p.shares, p.entryX,
                  p.entryY), v.canClaim(p.entryX, p.entryY), n.pool.shareOfSupply(p.shares)), q.amountX, q.amountY)
              case t: LiveT2T =>
                val v = LDT2TFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
                val q = t.pool.simRedeem(p.shares)
                (LDOrderViews.provision(p, t.pool.feesAccrued(p.shares, p.entryX, p.entryY), v.owed(p.shares, p.entryX,
                  p.entryY), v.canClaim(p.entryX, p.entryY), t.pool.shareOfSupply(p.shares)), q.amountX, q.amountY)
            }
            // Only a claim or a resize moves the entries, and each recreates the box, so its height is that spend's
            val claimed = mint.filter(m => m.entryX != p.entryX || m.entryY != p.entryY).map(_ => p.createdHeight)
            val bounty = live match {
              case _: LiveT2T => Some(p.value - LDHelpers.t2tRefreshMinValue(p.value))
              case _ => None
            }
            NftLive(described, x, y, claimed, bounty, p.createdHeight + LDHelpers.REFRESH_AGE + 1)
          }
          // A token no provision names, and no deposit or genesis made an owner, only looks like an NFT
          id -> (if (now.isEmpty && mint.isEmpty) None else Some(NftFound(live.indexed, mint, now)))
        }.toMap
      }
    }
    val unspentPoolBoxes = resolved.collect { case (id, _, Some(b)) if b.spentTransactionId.isEmpty => id }.toSet
    val unknownReason: Option[String] =
      if (snapshot.truncated) Some("the pool index may be missing pools")
      else if (snapshot.genesisIncomplete) Some("the pool index could not read every pool's genesis provisions")
      else metadataError.orElse(mempoolError)
    ids.map { id =>
      val result: (NftVerdict, Boolean) = found.get(id).flatten match {
        case Some(nft) => (NftVerdict.Found(nft), !unconfirmedPoolBoxes.contains(id) && !unspentPoolBoxes.contains(id))
        case None if unknownReason.isDefined => (NftVerdict.Unknown(unknownReason.get), false)
        case None if unconfirmedPoolBoxes.contains(id) =>
          if (requireFresh) (NftVerdict.Unknown("token was minted from an unconfirmed pool box"), false)
          else (NftVerdict.NotNft, false)
        case None if unspentPoolBoxes.contains(id) =>
          // An unspent confirmed pool box may be spent by a pending deposit before the next block, so never cache NotNft
          (NftVerdict.NotNft, false)
        case None if unindexedBoxes.contains(id) && !knownTokens.contains(id) =>
          if (requireFresh) (NftVerdict.Unknown("token is not yet indexed by the node (unconfirmed or indexer lagging)"), false)
          else (NftVerdict.NotNft, false)
        case None => (NftVerdict.NotNft, true)
      }
      id -> result
    }.toMap
  }

  /**
   * How the deposit that spent `poolBox` minted `id`, kept once read: the transaction's provision at output 1 must
   * sit at the pool's guard with its provision token and name `id`. What the depositor put in is how much the pool
   * grew. None when the box was spent some other way, so `id` was never an owner.
   */
  private def mintOf(ctx: BlockchainContext, id: String, poolBox: node.model.IndexedBox, live: Live, guard: String,
                     provToken: String): Option[DexPoolExecution.NftMint] =
    Option(nftMints.get(id)).getOrElse {
      val deposit = poolBox.spentTransactionId.flatMap(txId => nodeApi.indexedTransactionById(txId)
        .getOrElse(throw LithosUnavailable(s"could not read transaction $txId from the node")))
      val mint = for {
        tx <- deposit
        after <- tx.outputs.headOption
        made <- tx.outputs.lift(1)
        if made.box.ergoTree.equalsIgnoreCase(guard) && made.box.assets.exists(_.tokenId == provToken)
        p <- Try(LDBoxes.readProvision(made.box.toInputUTXO(ctx))).toOption if p.ownerNFT.toString == id
      } yield {
        val (before, grown) = (poolBox.box.toInputUTXO(ctx), after.box.toInputUTXO(ctx))
        val (x, y) = live match {
          case _: LiveN2T => (LDLiquidityPool(grown).reservesX - LDLiquidityPool(before).reservesX,
            LDLiquidityPool(grown).reservesY - LDLiquidityPool(before).reservesY)
          case _: LiveT2T => (LDT2TLiquidityPool(grown).reservesX - LDT2TLiquidityPool(before).reservesX,
            LDT2TLiquidityPool(grown).reservesY - LDT2TLiquidityPool(before).reservesY)
        }
        DexPoolExecution.NftMint(tx.inclusionHeight, p.shares, x, y, p.entryX, p.entryY, genesis = false)
      }
      // Kept only once the box is spent: an unspent pool box may yet be spent by the deposit that mints it
      if (deposit.isDefined && nftMints.size < DexPoolExecution.MaxCachedNftAnswers) nftMints.put(id, mint)
      mint
    }

  /** One provision on the pool, by box id, checked to be under the pool's own guard with its provision token. */
  def provisionOf(poolNft: String, boxId: String): LDBoxes.Provision =
    withPool(poolNft)((ctx, live) => provision(ctx, live, boxId))

  // ── flush and claim ───────────────────────────────────────────────────────

  /** What a flush of the pool would move into its vault now. */
  def checkFlush(poolNft: String): LDFlushCheck = withPool(poolNft) { (ctx, live) =>
    val box = vault(ctx, live)
    val (pending, acc, canFlush) = live match {
      case n: LiveN2T => ((n.pool.pendingX, n.pool.pendingY), (n.pool.accX, n.pool.accY), n.pool.canFlush)
      case t: LiveT2T => ((t.pool.pendingX, t.pool.pendingY), (t.pool.accX, t.pool.accY), t.pool.canFlush)
    }
    val (vaultAcc, balance) = live match {
      case _: LiveN2T => val v = LDFeeValue.fromBox(box, 0, ctx.getHeight); ((v.accX, v.accY), (v.balanceX, v.balanceY))
      case _: LiveT2T => val v = LDT2TFeeValue.fromBox(box, 0, ctx.getHeight); ((v.accX, v.accY), (v.balanceX, v.balanceY))
    }
    LDFlushCheck(LDAmounts(pending._1), LDAmounts(pending._2), canFlush, LDAmounts(acc._1), LDAmounts(acc._2),
      LDAmounts(vaultAcc._1), LDAmounts(vaultAcc._2), LDAmounts(balance._1 + pending._1), LDAmounts(balance._2 + pending._2),
      lastFlushHeight = None, currentHeight = ctx.getHeight)
  }

  /**
   * Moves the pool's pending fees into its vault, the network fee paid from this wallet. Open on every pool: it only
   * moves fees already owed to that pool's providers into the box that pays them. Spends the vault, so it takes the
   * LithosDex mutation lock.
   */
  def flush(poolNft: String, request: LDFlushRequest): LDFlushResult =
    DexAPIExecution.mutating("this flush", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        expectBox("pool", request.expectedPoolBoxId, live.box, id => LithosStateChanged(_, poolBoxId = Some(id)))
        val vaultBox = vault(ctx, live)
        expectBox("vault", request.expectedVaultBoxId, vaultBox, id => LithosStateChanged(_, vaultBoxId = Some(id)))
        val canFlush = live match { case n: LiveN2T => n.pool.canFlush; case t: LiveT2T => t.pool.canFlush }
        if (!canFlush) throw LithosBadRequest(
          "nothing is pending: the pool refuses a flush that moves nothing. Fees accrue on swaps.")
        val built = fund(live match {
          case n: LiveN2T => LithosDexTransactions.flush(ctx, wallet, n.contracts, n.box, vaultBox)
          case t: LiveT2T => LithosDexTransactions.t2tFlush(ctx, wallet, t.contracts, t.box, vaultBox)
        }, (_: LDFlushTx) => ())
        val sent = send(built)
        LDFlushResult(LDAmounts(built.value.flushedX), LDAmounts(built.value.flushedY), sent.txId, outcome = sent.outcome)
      }
    }

  /**
   * Settles one of this wallet's provisions on the pool against its vault. Needs the provision's owner NFT in the
   * wallet, and a vault flushed since the provision last claimed. Open on every pool, as redeems are.
   */
  def claim(poolNft: String, boxId: String, request: LDClaimRequest): LDClaimResult =
    DexAPIExecution.mutating("this claim", mutationWaitMs) {
      withPool(poolNft) { (ctx, live) =>
        val minX = LDAmounts.parseLong("minAmountX", request.minAmountX)
        val minY = LDAmounts.parseLong("minAmountY", request.minAmountY)
        val vaultBox = vault(ctx, live)
        expectBox("vault", request.expectedVaultBoxId, vaultBox, id => LithosStateChanged(_, vaultBoxId = Some(id)))
        val prov = provision(ctx, live, boxId)
        request.expectedProvisionBoxId.filter(_ != prov.boxId).foreach(stale => throw LithosStateChanged(
          s"provision $stale has been spent; its successor is ${prov.boxId}", provisionBoxId = Some(prov.boxId)))
        val (canClaim, owed) = live match {
          case _: LiveN2T => val v = LDFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
            (v.canClaim(prov.entryX, prov.entryY), v.owed(prov.shares, prov.entryX, prov.entryY))
          case _: LiveT2T => val v = LDT2TFeeValue.fromBox(vaultBox, 0, ctx.getHeight)
            (v.canClaim(prov.entryX, prov.entryY), v.owed(prov.shares, prov.entryX, prov.entryY))
        }
        if (!canClaim) throw LithosBadRequest(s"provision $boxId has nothing to settle: its entry is level with the " +
          "vault's accumulator. Flush the pool first, or wait for one.")
        minX.filter(_ > owed._1).foreach(m => throw LithosUnprocessable(s"the claim pays ${owed._1} of X, below minAmountX $m"))
        minY.filter(_ > owed._2).foreach(m => throw LithosUnprocessable(s"the claim pays ${owed._2} of Y, below minAmountY $m"))
        val built = fund(live match {
          case n: LiveN2T => LithosDexTransactions.claim(ctx, wallet, n.contracts, vaultBox, Seq(prov))
          case t: LiveT2T => LithosDexTransactions.t2tClaim(ctx, wallet, t.contracts, vaultBox, prov)
        }, (_: LDClaimTx) => ())
        // The vault sits at input 0 and the provision at 1, so output 1 is the provision's successor
        val successor = built.value.tx.getOutputsToSpend.get(1).getId.toString
        val sent = send(built)
        LDClaimResult(LDAmounts(built.value.claimedX), LDAmounts(built.value.claimedY), successor, sent.txId,
          outcome = sent.outcome)
      }
    }

  /** Refuses a request quoted against a box that has since moved, naming the box that replaced it. */
  private def expectBox(what: String, expected: Option[String], box: InputUTXO,
                        changed: String => String => LithosStateChanged): Unit =
    expected.filter(_ != box.id.toString).foreach { stale =>
      throw changed(box.id.toString)(s"the $what has moved: quoted against $stale, now ${box.id}")
    }

  /** A complete, fresh mempool observation, which order statuses are read from. */
  protected def mempoolSnapshot(): CompleteMempool.Snapshot = LDOrderViews.mempoolSnapshot(walletSelector.walletRef)

  // ── the pool ──────────────────────────────────────────────────────────────

  private def withPool[A](poolNft: String)(f: (BlockchainContext, Live) => A): A = {
    val snapshot = index.snapshot()
    val indexed = snapshot.pools.find(_.nft.equalsIgnoreCase(poolNft)).getOrElse {
      if (snapshot.status != "ready") throw LithosUnavailable("the pool index is still building; retry shortly")
      throw LithosNotFound(s"no LithosDex pool with NFT $poolNft")
    }
    withIndexedPool(indexed)(f)
  }

  private def withIndexedPool[A](indexed: IndexedPool)(f: (BlockchainContext, Live) => A): A =
    nodeContext.getClient.execute { ctx =>
      val live = (indexed.n2t, indexed.t2t) match {
        case (Some(c), _) =>
          LiveN2T(indexed, c, LDBoxes.singletonBox(ctx, nodeApi, c.poolNFT, c.liquidityPool.ergoTreeHex, "liquidity pool"))
        case (_, Some(c)) =>
          LiveT2T(indexed, c, LDBoxes.singletonBox(ctx, nodeApi, c.poolNFT, c.liquidityPool.ergoTreeHex, "liquidity pool"))
        case _ => throw new IllegalStateException(s"pool ${indexed.nft} was indexed without a deployment")
      }
      f(ctx, live)
    }

  private def vault(ctx: BlockchainContext, live: Live) = live match {
    case n: LiveN2T => LDBoxes.singletonBox(ctx, nodeApi, n.contracts.vaultNFT, n.contracts.feeVault.ergoTreeHex, "fee vault")
    case t: LiveT2T => LDBoxes.singletonBox(ctx, nodeApi, t.contracts.vaultNFT, t.contracts.feeVault.ergoTreeHex, "fee vault")
  }

  private def provision(ctx: BlockchainContext, live: Live, boxId: String): LDBoxes.Provision = live match {
    case n: LiveN2T => LDBoxes.provisionById(ctx, nodeApi, boxId, n.contracts.provisionGuard.ergoTreeHex,
      n.contracts.provToken.toString)
    case t: LiveT2T => LDBoxes.provisionById(ctx, nodeApi, boxId, t.contracts.provisionGuard.ergoTreeHex,
      t.contracts.provToken.toString)
  }

  /**
   * Whether a swap or deposit may go into `pool`. A verified pool always may. An unverified one needs its genesis
   * sound, checked now if no index rebuild has checked it yet, and the caller's acknowledgement that it trades
   * with a pool nobody vetted. A pool whose genesis has problems can be drained, so no new funds go into it.
   */
  private def tradable(pool: IndexedPool, acknowledged: Boolean): Unit =
    if (!pool.verified) index.genesisNow(pool) match {
      case None => throw LithosUnavailable(s"pool ${pool.nft}'s genesis could not be read from the node; retry shortly")
      case Some(v) if v.problems.nonEmpty => throw LithosUnprocessable(
        s"pool ${pool.nft} can be drained, so no order is placed on it: ${v.problems.mkString("; ")}")
      case _ if !acknowledged => throw LithosBadRequest(
        s"pool ${pool.nft} is not on the verified list: set 'acknowledgeUnverified' to true to trade with it")
      case _ => ()
    }

  private def ergIn(live: LiveN2T, tokenIn: String): Boolean =
    if (tokenIn.equalsIgnoreCase("ERG")) true
    else if (tokenIn.equalsIgnoreCase(live.pool.tokenY.toString)) false
    else throw LithosBadRequest(s"'tokenIn' must be ERG or ${live.pool.tokenY}, the pool's two sides; got $tokenIn")

  private def sideOf(live: LiveT2T, tokenIn: String): ErgoId =
    Seq(live.pool.tokenX, live.pool.tokenY).find(_.toString.equalsIgnoreCase(tokenIn)).getOrElse(
      throw LithosBadRequest(s"'tokenIn' must be ${live.pool.tokenX} or ${live.pool.tokenY}, the pool's two tokens; got $tokenIn"))

  // ── placement ─────────────────────────────────────────────────────────────

  /**
   * Signs a placement, refusing before the send an order box that does not read back as this wallet's order
   * on this pool: no executor would find it, and its funds would wait for a cancel.
   */
  private def placed(ctx: BlockchainContext, live: Live, kind: String, plan: DexPlan[LDOrderTx]): LDPoolOrderPlaced = {
    val owners = wallet.signableTrees
    val built = fund(plan, (tx: LDOrderTx) => {
      val box = WalletInventory.nodeBox(tx.order)
      val reads = live match {
        case _: LiveN2T => LithosDexOrder.parse(box).exists(o => o.poolNft == live.indexed.nft &&
          owners.contains(o.terms.redeemerTree))
        case _: LiveT2T => LDT2TOrder.parse(box).exists(o => o.poolNft == live.indexed.nft &&
          owners.contains(o.terms.redeemerTree))
      }
      if (!reads) throw new IllegalStateException(
        s"the order box ${tx.order.id} does not read back as this wallet's order on pool ${live.indexed.nft}")
    })
    val result = send(built)
    val redeem = kind == "REDEEM"
    LDPoolOrderPlaced(result.outcome, result.txId, live.indexed.nft, kind, built.value.order.id.toString,
      if (redeem) Some(LDAmounts(built.value.claimedX)) else None,
      if (redeem) Some(LDAmounts(built.value.claimedY)) else None,
      built.value.provisionSuccessor)
  }

  private final case class Funded[A <: LDFundedTx](value: A, reservation: Option[FundingAllocation])

  /** Sends a signed transaction through the engine, which holds its reservation until the outcome is known. */
  private def send(built: Funded[_ <: LDFundedTx]) = {
    val operation = "dex:" + transactions.candidate.BlockTxMessages.CandidateTx.txId(built.value.tx)
    new EngineBroadcast(walletSelector.walletRef, nodeApi)
      .send(built.value.tx, built.reservation.toSeq, operation, alive)
  }

  /** Reserves what `plan` needs, builds, signs and checks it, releasing the reservation if any step throws. */
  private def fund[A <: LDFundedTx](plan: DexPlan[A], verify: A => Unit): Funded[A] = {
    require(alive(), "engine attempt was superseded")
    val reservation =
      if (plan.value == 0L && plan.tokens.isEmpty) None else Some(walletSelector.reserve(plan.value, plan.tokens))
    try {
      val unsigned = plan.build(reservation.map(_.inputs).getOrElse(Seq.empty))
      Eip27Adjustment.validate(unsigned.tx, nodeContext.getNetwork)
      require(alive(), "engine attempt was superseded before signing")
      val described = unsigned.describe(wallet.sign(unsigned.tx))
      verify(described)
      Funded(described, reservation)
    } catch {
      case NonFatal(ex) => reservation.foreach(_.release()); throw ex
    }
  }

  private def orderFees(executorFee: Option[String], maxMinerFee: Option[String]): Fees =
    DexPoolExecution.orderFees(orderDefaults, executorFee, maxMinerFee)
}

/** Request fields every `/dex/pools` placement reads the same way. */
object DexPoolExecution {

  /** A pool the index lists, with its box read live. */
  private sealed trait Live { def indexed: IndexedPool; def box: InputUTXO }
  private final case class LiveN2T(indexed: IndexedPool, contracts: LDContracts, box: InputUTXO) extends Live {
    val pool: LDLiquidityPool = LDLiquidityPool(box)
  }
  private final case class LiveT2T(indexed: IndexedPool, contracts: LDT2TContracts, box: InputUTXO) extends Live {
    val pool: LDT2TLiquidityPool = LDT2TLiquidityPool(box)
  }

  private[execution] case class Fees(executorFee: Long, maxMinerFee: Long)

  /** Token ids one provision NFT lookup checks; each costs one indexed box read. */
  final val MaxNftLookups = 100

  /** Most NFT answers held for one tip, and most mints held for the process. Past either, answers are not kept. */
  final val MaxCachedNftAnswers = 4096

  /** A pool NFT where a provision NFT's description names its pool, in either form this client writes. */
  private[execution] val PoolNamed = """pool\W{1,4}([0-9a-f]{64})""".r

  /**
   * How a provision's NFT was minted: by a deposit, or by the pool's genesis for its creator.
   *
   * @param amountX what the depositor put in on the X side, ERG for an ERG/token pool; for a genesis, the reserve
   * @param entryX  the entry the provision started from, which only a claim or a resize moves
   */
  final case class NftMint(height: Int, shares: Long, amountX: Long, amountY: Long, entryX: BigInt, entryY: BigInt,
                           genesis: Boolean)

  /**
   * The provision an NFT owns now, and its share of the reserves. `lastClaimedHeight` is None while the entries are
   * still the ones it was minted with. `refreshBounty` is what a refresh may take from a token/token provision now;
   * `refreshableHeight` the first block anyone may refresh it, for either kind.
   */
  final case class NftLive(provision: LDProvision, amountX: Long, amountY: Long, lastClaimedHeight: Option[Int],
                           refreshBounty: Option[Long], refreshableHeight: Int)

  /** A token that owns a provision (`live`), or owned one since redeemed (`live` None, `mint` known). */
  final case class NftFound(pool: IndexedPool, mint: Option[NftMint], live: Option[NftLive])

  /** Explicit outcome of checking one token id so missing evidence is never confused with a verified negative. */
  sealed trait NftVerdict
  object NftVerdict {
    final case class Found(nft: NftFound) extends NftVerdict
    case object NotNft extends NftVerdict
    final case class Unknown(reason: String) extends NftVerdict
  }

  /** Fees a request names, or the configured defaults, refused unless the cap sits under the fee. */
  private[execution] def orderFees(defaults: LithosDexOrdersConfig, executorFee: Option[String],
                                   maxMinerFee: Option[String]): Fees = {
    val fee = LDAmounts.parseLong("executorFee", executorFee).getOrElse(defaults.executorFeeNanoErg)
    val cap = LDAmounts.parseLong("maxMinerFee", maxMinerFee).getOrElse(defaults.maxMinerFeeNanoErg)
    if (cap < 0) throw LithosBadRequest(s"'maxMinerFee' cannot be negative, got $cap")
    if (cap >= fee) throw LithosBadRequest(
      s"'maxMinerFee' ($cap) must be below 'executorFee' ($fee); omitted fields come from lithosdex.orders")
    Fees(fee, cap)
  }

  private[execution] def positive(field: String, raw: String): Long = {
    val value = LDAmounts.parseLong(field, raw)
    if (value > 0) value else throw LithosBadRequest(s"'$field' must be positive, got $value")
  }

  /** A request whose amounts overflow a 64-bit total is refused rather than failing as a defect. */
  private[execution] def exact[A](build: => A): A =
    try build catch {
      case _: ArithmeticException => throw LithosBadRequest("the amounts in this request overflow a 64-bit total")
    }
}
