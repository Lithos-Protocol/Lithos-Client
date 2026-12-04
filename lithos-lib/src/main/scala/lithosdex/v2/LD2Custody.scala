package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Unsigned wallet custody and maintenance transaction plans for authenticated LithosDex V2 boxes.
 *
 * Covers hub liquidity operations (`deposit`, `resize`, `redeem`, `flush`, `candidateFlush`, `claim`),
 * CL owner admin operations (`resizePosition`, `reconfigurePosition`, `sweepPosition`, `exitPosition`),
 * and permissionless pool rent renewal (`refresh`). All quantities use raw units (nanoERG / raw LIT).
 */
object LD2Custody {

  /** Minimum age in blocks (~2 years) before hub or CL pool rent renewal opens. */
  val RefreshAge: Int = 525600

  /** A V2 hub provision can be renewed after this many blocks. */
  val ProvisionRefreshAge: Int = 788400

  /** Maximum nanoERG bounty (0.01 ERG) that a permissionless pool refresh may draw from the rent buffer. */
  val MaxBounty: Long = 10000000L

  private val MinerFee: Long            = Parameters.MinFee
  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue).pow(2)

  /**
   * Funding requirement and deferred transaction assembler for one V2 wallet operation.
   *
   * @param erg    additional nanoERG required from wallet funding inputs (beyond any returned owner box)
   * @param tokens additional tokens required from wallet funding inputs
   * @param build  constructs the unsigned transaction given the reserved wallet inputs
   * @param owner  optional bearer owner NFT that must be reserved separately and returned unchanged
   */
  final case class Plan(erg: Long,
                        tokens: Seq[Token],
                        build: Seq[InputUTXO] => UnsignedTransaction,
                        owner: Option[ErgoId] = None)

  /**
   * Parsed V2 hub provision box.
   *
   * @param box     on-chain provision box under `LD_Provision_Guard`
   * @param ownerId 32-byte bearer owner NFT ID (R6)
   * @param shares  LP share count (R7)
   * @param x       last settled ERG accumulator checkpoint at 1e27 scale (R4)
   * @param y       last settled LIT accumulator checkpoint at 1e27 scale (R5)
   */
  final case class Provision(box: InputUTXO, ownerId: ErgoId, shares: Long, x: BigInt, y: BigInt) {

    /** Floored `(ergFee, litFee)` accrued between this provision's checkpoint and `(accX, accY)`. */
    def feesThrough(accX: BigInt, accY: BigInt): (Long, Long) = {
      require(x <= accX && y <= accY, "The vault has yet to flush through this provision's checkpoint")
      val owedErg = toNonNegativeLong(shares * (accX - x) / LDHelpers.SCALE)
      val owedLit = toNonNegativeLong(shares * (accY - y) / LDHelpers.SCALE)
      (owedErg, owedLit)
    }
  }

  /** Parse and validate a live V2 hub provision box against its compiled [[LD2Contracts.Hub]]. */
  def provision(box: InputUTXO, hub: LD2Contracts.Hub): Provision = {
    require(
      box.contract == hub.provision &&
      box.tokens == Seq(Token(hub.provisionToken, 1L)) &&
      box.registers.size == 4,
      "Invalid V2 provision"
    )
    val lpShares    = box.parseReg[Long](3)
    val entryAccErg = readBigIntReg(box, 0)
    val entryAccLit = readBigIntReg(box, 1)
    require(lpShares > 0L && entryAccErg >= 0 && entryAccLit >= 0, "Invalid V2 provision accounting")

    Provision(box, new ErgoId(box.parseCollReg[Byte](2)), lpShares, entryAccErg, entryAccLit)
  }

  // ── Hub liquidity & fee-vault operations ───────────────────────────────────────────────────────

  /**
   * Hub Op 4 sub-op 0 (Deposit): add proportional ERG & LIT, issue a new provision box, and mint
   * its bearer owner NFT from `funding.head.id` (input 0).
   *
   * Outputs: `[0: hubSuccessor, 1: newProvision, 2: ownerNftBox]`.
   */
  def deposit(ctx: BlockchainContext,
              hub: LD2Contracts.Hub,
              pool: LD2Swaps.Pool,
              shares: Long,
              change: Address): Plan = {
    val (accErg, accLit, _)              = pool.hubAccounting
    val (deltaErg, deltaLit, resizedBox) = adjustHubShares(hub, pool, shares)
    require(shares > 0L && pool.input.tokens(2).amount > 1L, "No provision units are available")

    val nextPoolBox   = resizedBox.removeToken(hub.provisionToken, 1L)
    val hubSpendInput = buildHubAdminInput(pool, hub, successorIdx = 0, subOp = 0, 6 -> 1, 8 -> 2)
    val ownerScript   = Contract.fromAddress(change)
    val requiredErg   = Math.addExact(deltaErg, LDHelpers.PROVISION_MIN + 2L * MinerFee)

    Plan(requiredErg, litTokens(hub.tokenY, deltaLit), funding => {
      // funding.head sits at INPUTS(0), establishing the unique minted owner NFT ID.
      val mintedOwnerId = funding.head.id
      val newProvisionBox = LDGenesisBuilder.genesisProvision(hub.provision, hub.provisionToken, mintedOwnerId)
        .withRegNum(4, encodeBigInt(accErg))
        .withRegNum(5, encodeBigInt(accLit))
        .withRegNum(7, ErgoValue.of(shares))
      val ownerNftBox = LDGenesisBuilder.nftBox(
        ownerScript,
        mintedOwnerId,
        "LithosDex V2 provision",
        "Owner unit for a hub provision"
      )

      buildWalletTx(ctx, funding :+ hubSpendInput, Seq(nextPoolBox, newProvisionBox, ownerNftBox), change)
    })
  }

  /**
   * Hub Op 4 sub-op 3 (Resize): atomically flush hub pending fees into the vault, pay accrued fees
   * on the old share count, resize the provision to `newShares`, and return the owner NFT.
   *
   * Inputs:  `[0: ownerBox, 1: hub, 2: provision, 3: vault, ...funding]`.
   * Outputs: `[0: hubSuccessor, 1: ownerReturn, 2: updatedProvision, 3: vaultSuccessor, 4: attributedPayout]`.
   */
  def resize(ctx: BlockchainContext,
             hub: LD2Contracts.Hub,
             pool: LD2Swaps.Pool,
             vault: InputUTXO,
             p: Provision,
             newShares: Long,
             change: Address): Plan = {
    require(newShares > 0L && newShares != p.shares, "A resize must change the positive provision size")

    val (accErg, accLit, _)               = pool.hubAccounting
    val (owedFeeErg, owedFeeLit)          = p.feesThrough(accErg, accLit)
    val (deltaErg, deltaLit, resizedPool) = adjustHubShares(hub, pool, newShares - p.shares)
    val (nextPoolBox, nextVaultBox)       = buildFlushOutputs(pool, resizedPool, vault, owedFeeErg, owedFeeLit)

    val hubSpendInput = buildHubAdminInput(
      pool, hub, successorIdx = 0, subOp = 3,
      3 -> 2, 4 -> 3, 5 -> 0, 6 -> 2, 7 -> 3, 8 -> 1, 9 -> 4
    )
    val provisionSpendInput = buildProvisionInput(p, hub, opCode = 3, 1 -> 1)
    val vaultSpendInput     = bindOpVars(vault, opCode = 1, 1 -> 1, 2 -> 3)
    val updatedProvisionBox = advanceProvisionCheckpoint(p, accErg, accLit).withRegNum(7, ErgoValue.of(newShares))

    planOwnedOperation(
      ownerNftId = p.ownerId,
      ergContribution = math.max(deltaErg, 0L),
      tokenContribution = litTokens(hub.tokenY, math.max(deltaLit, 0L)),
      extraPayoutTopUp = MinerFee
    ) { (ownerBox, extraFunding) =>
      val payoutErg = Math.addExact(owedFeeErg, math.max(-deltaErg, 0L))
      val payoutLit = Math.addExact(owedFeeLit, math.max(-deltaLit, 0L))
      val payoutBox = buildAttributedPayout(ownerBox, p.box.id, payoutErg, hub.tokenY, payoutLit)

      buildWalletTx(
        ctx = ctx,
        inputs = Seq(ownerBox, hubSpendInput, provisionSpendInput, vaultSpendInput) ++ extraFunding,
        outputs = Seq(nextPoolBox, ownerBox.toUTXO, updatedProvisionBox, nextVaultBox, payoutBox),
        change = change
      )
    }
  }

  /**
   * Hub Op 4 sub-op 1 (Redeem): withdraw a provision's entire share of reserves, return its
   * provision token to the hub, and burn the bearer owner NFT. Requires a current fee checkpoint.
   *
   * Inputs:  `[0: ownerBox, 1: hub, 2: provision, ...funding]`.
   * Outputs: `[0: hubSuccessor, 1: attributedPayout, 2: ownerBoxWithoutNft]`.
   */
  def redeem(ctx: BlockchainContext,
             hub: LD2Contracts.Hub,
             pool: LD2Swaps.Pool,
             p: Provision,
             change: Address): Plan = {
    val (accErg, accLit, _)               = pool.hubAccounting
    require(p.x == accErg && p.y == accLit, "Flush and claim the provision's accrued fees before redeeming")

    val (deltaErg, deltaLit, reducedPool) = adjustHubShares(hub, pool, -p.shares)
    val hubSpendInput       = buildHubAdminInput(pool, hub, successorIdx = 0, subOp = 1, 3 -> 2, 5 -> 0, 9 -> 1)
    val provisionSpendInput = buildProvisionInput(p, hub, opCode = 1, 1 -> 1)

    planOwnedOperation(p.ownerId, ergContribution = 0L, tokenContribution = Seq.empty, extraPayoutTopUp = 0L) {
      (ownerBox, extraFunding) =>
        val payoutBox   = buildAttributedPayout(ownerBox, p.box.id, Math.addExact(p.box.value, -deltaErg), hub.tokenY, -deltaLit)
        val nextPoolBox = reducedPool.addToken(Token(hub.provisionToken, 1L))
        val ownerReturn = ownerBox.toUTXO.removeToken(p.ownerId, 1L)

        buildWalletTx(
          ctx = ctx,
          inputs = Seq(ownerBox, hubSpendInput, provisionSpendInput) ++ extraFunding,
          outputs = Seq(nextPoolBox, payoutBox, ownerReturn),
          change = change,
          burn = Seq(Token(p.ownerId, 1L))
        )
    }
  }

  /** Hub Op 4 sub-op 2 (Flush): wallet-funded transaction moving hub pending fees into the fee vault. */
  def flush(ctx: BlockchainContext,
            hub: LD2Contracts.Hub,
            pool: LD2Swaps.Pool,
            vault: InputUTXO,
            change: Address): Plan =
    buildFlushPlan(ctx, hub, pool, vault, change, fee = MinerFee)

  /**
   * Fee-free candidate-only hub flush (Op 4 sub-op 2).
   *
   * Spends only `[hub, vault]` and outputs `[nextHub, nextVault]` with zero miner fee and no wallet
   * inputs, preserving exact combined ERG and LIT balances.
   */
  def candidateFlush(ctx: BlockchainContext,
                     hub: LD2Contracts.Hub,
                     pool: LD2Swaps.Pool,
                     vault: InputUTXO,
                     change: Address): UnsignedTransaction =
    buildFlushPlan(ctx, hub, pool, vault, change, fee = 0L).build(Seq.empty)

  private def buildFlushPlan(ctx: BlockchainContext,
                             hub: LD2Contracts.Hub,
                             pool: LD2Swaps.Pool,
                             vault: InputUTXO,
                             change: Address,
                             fee: Long): Plan = {
    require(pool.balances(0) > 0L || pool.balances(1) > 0L, "The V2 hub has no pending fees")

    val (nextPoolBox, nextVaultBox) = buildFlushOutputs(pool, pool.input.toUTXO, vault, feeErg = 0L, feeLit = 0L)
    val hubSpendInput               = buildHubAdminInput(pool, hub, successorIdx = 0, subOp = 2, 4 -> 1, 7 -> 1)
    val vaultSpendInput             = bindOpVars(vault, opCode = 1, 1 -> 0, 2 -> 1)

    Plan(fee, Seq.empty, funding =>
      TxBuilder(ctx)
        .setInputs((Seq(hubSpendInput, vaultSpendInput) ++ funding): _*)
        .setOutputs(nextPoolBox, nextVaultBox)
        .buildTx(fee, change)
    )
  }

  /**
   * Vault Op 0 / Provision Op 0 (Claim): settle one provision's accrued fees against the fee vault.
   *
   * Inputs:  `[0: ownerBox, 1: vault, 2: provision, ...funding]`.
   * Outputs: `[0: ownerReturn, 1: vaultSuccessor, 2: updatedProvision, 3: attributedPayout]`.
   */
  def claim(ctx: BlockchainContext,
            hub: LD2Contracts.Hub,
            vault: InputUTXO,
            p: Provision,
            change: Address): Plan = {
    val vaultAccErg = readBigIntReg(vault, 0)
    val vaultAccLit = readBigIntReg(vault, 1)
    require(p.x < vaultAccErg || p.y < vaultAccLit, "The vault has no newer fee checkpoint for this provision")

    val (owedFeeErg, owedFeeLit) = p.feesThrough(vaultAccErg, vaultAccLit)
    val nextVaultBox             = adjustBoxAssets(vault.toUTXO, hub.tokenY, -owedFeeErg, -owedFeeLit)
    require(nextVaultBox.value >= LDHelpers.VAULT_MIN, "The vault cannot pay this claim")

    val vaultSpendInput     = bindOpVars(vault, opCode = 0, 1 -> 2, 2 -> 1)
    val provisionSpendInput = buildProvisionInput(p, hub, opCode = 0, 1 -> 1, 2 -> 0, 3 -> 3, 4 -> 0)

    planOwnedOperation(
      ownerNftId = p.ownerId,
      ergContribution = 0L,
      tokenContribution = Seq.empty,
      extraPayoutTopUp = math.max(MinerFee - owedFeeErg, 0L)
    ) { (ownerBox, extraFunding) =>
      val payoutBox = buildAttributedPayout(ownerBox, p.box.id, owedFeeErg, hub.tokenY, owedFeeLit)
      val updatedProvision = advanceProvisionCheckpoint(p, vaultAccErg, vaultAccLit)

      buildWalletTx(
        ctx = ctx,
        inputs = Seq(ownerBox, vaultSpendInput, provisionSpendInput) ++ extraFunding,
        outputs = Seq(ownerBox.toUTXO, nextVaultBox, updatedProvision, payoutBox),
        change = change
      )
    }
  }

  // ── Concentrated-liquidity (CL) owner admin & pool refresh ─────────────────────────────────────

  /** CL Op 4 sub-op 0 (Resize): proportionally scale real reserves and virtualY using `virtualX / oldVirtualX`. */
  def resizePosition(ctx: BlockchainContext,
                     contracts: LD2Contracts.CL,
                     pool: LD2Swaps.Pool,
                     virtualX: BigInt,
                     change: Address): Plan = {
    val reserves = pool.reserves
    require(virtualX > 0 && virtualX <= MaxClVirtualOffset && virtualX != reserves.virtualX, "Invalid new X offset")

    val nextVirtualY = reserves.virtualY * virtualX / reserves.virtualX
    require(nextVirtualY > 0 && nextVirtualY <= MaxClVirtualOffset, "New Y offset is outside the allowed range")

    val nextRealErg = toNonNegativeLong(reserves.realX * virtualX / reserves.virtualX)
    val nextRealLit = toNonNegativeLong(reserves.realY * virtualX / reserves.virtualX)
    require(nextRealErg > 0L || nextRealLit > 0L, "A resized position must retain a tradable reserve")

    val deltaErg = nextRealErg - reserves.realX
    val deltaLit = nextRealLit - reserves.realY
    val nextPositionBox = adjustBoxAssets(pool.input.toUTXO, pool.tokenY, deltaErg, deltaLit)
      .withRegNum(5, ErgoValue.pairOf(encodeBigInt(virtualX), encodeBigInt(nextVirtualY)))

    buildClAdminPlan(ctx, contracts, pool, subOp = 0, Some(nextPositionBox), deltaErg, deltaLit, change)
  }

  /** CL Op 4 sub-op 2 (Reconfigure): update virtual offsets and R4(0..4) fees while keeping reserves and rent fixed. */
  def reconfigurePosition(ctx: BlockchainContext,
                          contracts: LD2Contracts.CL,
                          pool: LD2Swaps.Pool,
                          virtualX: BigInt,
                          virtualY: BigInt,
                          fees: Vector[Long],
                          change: Address): Plan = {
    require(
      virtualX > 0 && virtualX <= MaxClVirtualOffset && virtualY > 0 && virtualY <= MaxClVirtualOffset,
      "Invalid position offsets"
    )
    require(
      fees.size == 5 &&
      fees(0) >= 9500L && fees(0) <= 9990L &&
      fees(1) >= fees(0) && fees(1) <= 10000L &&
      fees(2) >= 0L && fees(2) <= 10000L - fees(1) &&
      fees.drop(3).forall(bps => bps >= 0L && bps <= 10000L),
      "Invalid position fee policy"
    )

    val nextPositionBox = pool.input.toUTXO
      .withRegNum(4, encodeLongColl((fees :+ pool.policy(5)): _*))
      .withRegNum(5, ErgoValue.pairOf(encodeBigInt(virtualX), encodeBigInt(virtualY)))

    buildClAdminPlan(ctx, contracts, pool, subOp = 2, Some(nextPositionBox), deltaErg = 0L, deltaLit = 0L, change)
  }

  /** CL Op 4 sub-op 1 (Sweep): withdraw all pending ERG and LIT fees into an attributed owner payout. */
  def sweepPosition(ctx: BlockchainContext,
                    contracts: LD2Contracts.CL,
                    pool: LD2Swaps.Pool,
                    change: Address): Plan = {
    val Vector(pendingErg, pendingLit, rentBuffer) = pool.balances
    require(pendingErg > 0 || pendingLit > 0, "The position has no pending fees")

    val nextPositionBox = adjustBoxAssets(pool.input.toUTXO, pool.tokenY, -pendingErg, -pendingLit)
      .withRegNum(6, encodeLongColl(0L, 0L, rentBuffer))

    buildClAdminPlan(ctx, contracts, pool, subOp = 1, Some(nextPositionBox), -pendingErg, -pendingLit, change)
  }

  /** CL Op 4 sub-op 3 (Extinguish): burn all 3 position units and return all ERG, LIT, pending fees, and rent. */
  def exitPosition(ctx: BlockchainContext,
                   contracts: LD2Contracts.CL,
                   pool: LD2Swaps.Pool,
                   change: Address): Plan =
    buildClAdminPlan(
      ctx = ctx,
      contracts = contracts,
      pool = pool,
      subOp = 3,
      nextPositionOpt = None,
      deltaErg = -pool.input.value,
      deltaLit = -tokenBalance(pool.input, pool.tokenY),
      change = change
    )

  /**
   * Hub or CL Op 5 (Refresh): permissionlessly renew a pool box older than [[RefreshAge]] blocks,
   * drawing up to [[MaxBounty]] from the R6(2) rent buffer above `minRent`.
   */
  def refresh(ctx: BlockchainContext,
              scripts: LD2Contracts.PoolScripts,
              pool: LD2Swaps.Pool,
              minRent: Long,
              change: Address): Plan = {
    require(ctx.getHeight.toLong - pool.input.input.getCreationHeight > RefreshAge, "The position is too recent to refresh")

    val Vector(pendingErg, pendingLit, rentBuffer) = pool.balances
    val availableBounty = math.min(rentBuffer - minRent, MaxBounty)
    require(availableBounty >= 0, "The position's rent buffer is below its floor")

    // Keep sub-minimum change in the pool's rent buffer so a self-funded refresh can balance exactly.
    val bountyNanoErg =
      if (availableBounty > MinerFee && availableBounty < MinerFee + UTXO.MIN_CHANGE) MinerFee
      else availableBounty

    val refreshInput = attachOpLogic(bindOpVars(pool.input, opCode = 5, 1 -> 0), scripts.refresh)
    val nextPoolBox  = pool.input.toUTXO
      .subValue(bountyNanoErg)
      .withRegNum(6, encodeLongColl(pendingErg, pendingLit, rentBuffer - bountyNanoErg))

    Plan(math.max(MinerFee - bountyNanoErg, 0L), Seq.empty, funding =>
      buildWalletTx(ctx, refreshInput +: funding, Seq(nextPoolBox), change)
    )
  }

  /** Renew the provision with a wallet-funded fee while preserving its value and all LP entitlements. */
  def refreshProvision(ctx: BlockchainContext,
                       hub: LD2Contracts.Hub,
                       provision: Provision,
                       change: Address): Plan = {
    require(
      ctx.getHeight.toLong - provision.box.input.getCreationHeight > ProvisionRefreshAge,
      "The provision is too recent to refresh"
    )
    val refreshInput = buildProvisionInput(provision, hub, opCode = 2, 1 -> 0)
    val successor    = provision.box.toUTXO.setCreationHeight(ctx.getHeight)

    Plan(MinerFee, Seq.empty, funding => buildWalletTx(ctx, refreshInput +: funding, Seq(successor), change))
  }

  // ── Internal builders & arithmetic helpers ─────────────────────────────────────────────────────

  /** Assemble a CL Op 4 admin plan with standard input/output slot bindings. */
  private def buildClAdminPlan(ctx: BlockchainContext,
                               contracts: LD2Contracts.CL,
                               pool: LD2Swaps.Pool,
                               subOp: Byte,
                               nextPositionOpt: Option[UTXO],
                               deltaErg: Long,
                               deltaLit: Long,
                               change: Address): Plan = {
    val positionId   = pool.input.tokens.head.id
    val isWithdrawal = deltaErg < 0 || deltaLit < 0
    val payoutTopUp  = if (isWithdrawal) math.max(MinerFee + math.min(deltaErg, 0L), 0L) else 0L
    val payoutOutIdx = if (nextPositionOpt.isDefined) 2 else 1

    val adminInput = attachOpLogic(
      bindOpVars(pool.input, opCode = 4, 1 -> 1, 3 -> 0, 4 -> 0, 5 -> payoutOutIdx)
        .withCtxVar(2, ErgoValue.of(subOp)),
      contracts.pool.admin
    )

    planOwnedOperation(
      ownerNftId = positionId,
      ergContribution = math.max(deltaErg, 0L),
      tokenContribution = litTokens(pool.tokenY, math.max(deltaLit, 0L)),
      extraPayoutTopUp = payoutTopUp
    ) { (ownerBox, extraFunding) =>
      val ownerReturnBox =
        if (nextPositionOpt.isDefined) ownerBox.toUTXO
        else ownerBox.toUTXO.removeToken(positionId, 1L)

      val payoutBoxes =
        if (isWithdrawal) Seq(buildAttributedPayout(ownerBox, pool.input.id, math.max(-deltaErg, 0L), pool.tokenY, math.max(-deltaLit, 0L)))
        else Seq.empty

      val burnedTokens =
        if (nextPositionOpt.isDefined) Seq.empty
        else Seq(Token(positionId, 3L))

      buildWalletTx(
        ctx = ctx,
        inputs = Seq(ownerBox, adminInput) ++ extraFunding,
        outputs = (ownerReturnBox +: nextPositionOpt.toSeq) ++ payoutBoxes,
        change = change,
        burn = burnedTokens
      )
    }
  }

  /**
   * Wrap an owner-authorized operation so the single owner NFT box is reserved and returned intact
   * to its original script, while miner fee and asset contributions come from separate wallet inputs.
   */
  private def planOwnedOperation(ownerNftId: ErgoId,
                                 ergContribution: Long,
                                 tokenContribution: Seq[Token],
                                 extraPayoutTopUp: Long)
                                (assemble: (InputUTXO, Seq[InputUTXO]) => UnsignedTransaction): Plan =
    Plan(
      erg = Math.addExact(Math.addExact(ergContribution, extraPayoutTopUp), MinerFee),
      tokens = tokenContribution,
      build = funding => {
        val ownerBox = funding.find(_.tokens.contains(Token(ownerNftId, 1L)))
          .getOrElse(throw new IllegalArgumentException("The wallet must supply the single owner unit"))
        // The entire owner box goes back to its original tree. Select fee and contribution separately.
        assemble(ownerBox, funding.filterNot(_.id == ownerBox.id))
      },
      owner = Some(ownerNftId)
    )

  /**
   * Compute proportional hub reserve changes for `deltaShares` (ceiled on deposits, floored on
   * withdrawals) and return `(deltaErg, deltaLit, updatedHubBox)`.
   */
  private def adjustHubShares(hub: LD2Contracts.Hub,
                              pool: LD2Swaps.Pool,
                              deltaShares: Long): (Long, Long, UTXO) = {
    val (_, _, currentSupply) = pool.hubAccounting
    val nextSupply            = Math.addExact(currentSupply, deltaShares)
    require(nextSupply >= LDHelpers.MIN_SUPPLY, "Resulting supply is below the hub minimum")

    def proportionalDelta(reserve: Long): Long = {
      val product = BigInt(reserve) * deltaShares
      // Ceiling for positive deposits; Scala BigInt `/` truncates toward zero (flooring withdrawals).
      val rounded = (product + (if (product > 0) currentSupply - 1L else 0L)) / currentSupply
      require(rounded.isValidLong, "Liquidity change is too large")
      rounded.toLong
    }

    val deltaErg = proportionalDelta(pool.reserves.realX)
    val deltaLit = proportionalDelta(pool.reserves.realY)
    val updatedHubBox = adjustBoxAssets(pool.input.toUTXO, hub.tokenY, deltaErg, deltaLit)
      .withRegNum(4, ErgoValue.of(LDHelpers.LOCKED_LP - nextSupply))

    (deltaErg, deltaLit, updatedHubBox)
  }

  /** Move hub R6 pending balances into the fee vault, deduct any settled resize fees, and advance vault checkpoints. */
  private def buildFlushOutputs(pool: LD2Swaps.Pool,
                                hubSuccessor: UTXO,
                                vault: InputUTXO,
                                feeErg: Long,
                                feeLit: Long): (UTXO, UTXO) = {
    val (accErg, accLit, _)                        = pool.hubAccounting
    val Vector(pendingErg, pendingLit, rentBuffer) = pool.balances

    val nextPoolBox = adjustBoxAssets(hubSuccessor, pool.tokenY, -pendingErg, -pendingLit)
      .withRegNum(6, encodeLongColl(0L, 0L, rentBuffer))
    val nextVaultBox = adjustBoxAssets(vault.toUTXO, pool.tokenY, pendingErg - feeErg, pendingLit - feeLit)
      .setRegs(encodeBigInt(accErg), encodeBigInt(accLit))

    require(nextVaultBox.value >= LDHelpers.VAULT_MIN, "The vault cannot pay the accrued fees")
    (nextPoolBox, nextVaultBox)
  }

  private def advanceProvisionCheckpoint(p: Provision, accErg: BigInt, accLit: BigInt): UTXO =
    p.box.toUTXO.withRegNum(4, encodeBigInt(accErg)).withRegNum(5, encodeBigInt(accLit))

  /** Build an attributed payout box at `ownerBox.contract` tagged with `tagBoxId` in R4. */
  private def buildAttributedPayout(ownerBox: InputUTXO,
                                    tagBoxId: ErgoId,
                                    ergAmount: Long,
                                    tokenY: ErgoId,
                                    litAmount: Long): UTXO =
    UTXO(ownerBox.contract, math.max(ergAmount, MinerFee), litTokens(tokenY, litAmount), Seq(encodeBytes(tagBoxId.getBytes)))

  private def adjustBoxAssets(box: UTXO, tokenY: ErgoId, deltaErg: Long, deltaLit: Long): UTXO = {
    val nextErg = Math.addExact(box.value, deltaErg)
    require(
      Math.addExact(box.tokens.find(_.id == tokenY).fold(0L)(_.amount), deltaLit) >= 0L,
      "Insufficient token balance"
    )
    val adjustedTokens =
      if (deltaLit > 0L) box.addToken(Token(tokenY, deltaLit))
      else box.removeToken(tokenY, -deltaLit)

    adjustedTokens.setValue(nextErg)
  }

  private def tokenBalance(box: InputUTXO, tokenId: ErgoId): Long =
    box.tokens.find(_.id == tokenId).fold(0L)(_.amount)

  private def litTokens(tokenId: ErgoId, amount: Long): Seq[Token] =
    if (amount == 0L) Seq.empty else Seq(Token(tokenId, amount))

  private def toNonNegativeLong(value: BigInt): Long = {
    require(value.isValidLong && value >= 0, "Amount exceeds the supported range")
    value.toLong
  }

  private def bindOpVars(box: InputUTXO, opCode: Byte, indexVars: (Int, Int)*): InputUTXO =
    indexVars.foldLeft(box.withCtxVar(0, ErgoValue.of(opCode))) {
      case (accBox, (varId, varValue)) => accBox.withCtxVar(varId.toByte, ErgoValue.of(varValue))
    }

  private def attachOpLogic(box: InputUTXO, logicContract: Contract): InputUTXO =
    box.withCtxVar(64, encodeBytes(logicContract.valueBytes))

  private def buildHubAdminInput(pool: LD2Swaps.Pool,
                                 hub: LD2Contracts.Hub,
                                 successorIdx: Int,
                                 subOp: Byte,
                                 indexVars: (Int, Int)*): InputUTXO =
    attachOpLogic(
      bindOpVars(pool.input, opCode = 4, ((1 -> successorIdx) +: indexVars): _*).withCtxVar(2, ErgoValue.of(subOp)),
      hub.pool.admin
    )

  private def buildProvisionInput(p: Provision,
                                  hub: LD2Contracts.Hub,
                                  opCode: Byte,
                                  indexVars: (Int, Int)*): InputUTXO =
    attachOpLogic(bindOpVars(p.box, opCode, indexVars: _*), hub.provisionLogic)

  private def readBigIntReg(box: InputUTXO, registerOffset: Int): BigInt =
    BigInt(box.parseReg[sigma.BigInt](registerOffset).toBytes.toArray)

  private def encodeBytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def encodeLongColl(values: Long*)   = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def encodeBigInt(value: BigInt)     = ErgoValue.of(value.bigInteger)

  private def buildWalletTx(ctx: BlockchainContext,
                            inputs: Seq[InputUTXO],
                            outputs: Seq[UTXO],
                            change: Address,
                            burn: Seq[Token] = Seq.empty): UnsignedTransaction =
    TxBuilder(ctx).setInputs(inputs: _*).setOutputs(outputs: _*).buildTx(MinerFee, change, burn)
}
