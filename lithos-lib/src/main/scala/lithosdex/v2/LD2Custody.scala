package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/**
 * Unsigned wallet custody and maintenance transaction plans for authenticated LithosDex V2 boxes
 * under [[LD2Scripts]].
 *
 * Covers full-range liquidity operations (`deposit`, `resize`, `redeem`, `closePool`, `flush`,
 * `candidateFlush`, `claim`, `refreshVault`, `refreshProvision`), CL owner admin operations (`resizePosition`,
 * `reconfigurePosition`, `sweepPosition`, `exitPosition`), and permissionless pool rent renewal
 * (`refresh`). Supports both ERG/token and token/token pairs uniformly.
 */
object LD2Custody {

  /** Minimum age in blocks (~2 years) before pool or vault rent renewal opens. */
  val RefreshAge: Int = 525600

  /** Minimum age in blocks (~3 years) before a full-range provision can be renewed. */
  val ProvisionRefreshAge: Int = 788400

  /** Maximum nanoERG bounty (0.01 ERG) that a permissionless pool refresh may draw from the rent buffer. */
  val MaxBounty: Long = 10000000L

  private val MinerFee: Long             = Parameters.MinFee
  private val MaxClVirtualOffset: BigInt = BigInt(Long.MaxValue)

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
   * Parsed V2 full-range provision box.
   *
   * @param box     on-chain provision box under `LD_Provision_Guard`
   * @param ownerId 32-byte bearer owner NFT ID (R6)
   * @param shares  LP share count (R7)
   * @param x       last settled X accumulator checkpoint at 1e27 scale (R4)
   * @param y       last settled Y accumulator checkpoint at 1e27 scale (R5)
   */
  final case class Provision(box: InputUTXO, ownerId: ErgoId, shares: Long, x: BigInt, y: BigInt) {

    /** Floored `(feeX, feeY)` accrued between this provision's checkpoint and `(accX, accY)`. */
    def feesThrough(accX: BigInt, accY: BigInt): (Long, Long) = {
      require(x <= accX && y <= accY, "The vault has yet to flush through this provision's checkpoint")
      val owedX = toNonNegativeLong(shares * (accX - x) / LDHelpers.SCALE)
      val owedY = toNonNegativeLong(shares * (accY - y) / LDHelpers.SCALE)
      (owedX, owedY)
    }
  }

  /** Parse and validate a live V2 full-range provision box against its per-pool scripts. */
  def provision(box: InputUTXO,
                scripts: LD2Scripts.FullRangeScripts,
                ids: LD2Scripts.FullRangeIds): Provision = {
    require(
      box.contract == scripts.provisionGuard &&
      box.tokens == Seq(Token(ids.provisionToken, 1L)) &&
      box.registers.size == 4,
      "Invalid V2 provision"
    )
    val lpShares  = box.parseReg[Long](3)
    val entryAccX = readBigIntReg(box, 0)
    val entryAccY = readBigIntReg(box, 1)
    require(lpShares > 0L && entryAccX >= 0 && entryAccY >= 0, "Invalid V2 provision accounting")

    Provision(box, new ErgoId(box.parseCollReg[Byte](2)), lpShares, entryAccX, entryAccY)
  }

  // ── Full-range liquidity & fee-vault operations (Op 2: LD2_FRLiquidity) ────────────────────────

  /**
   * Full-range Op 2 sub-op 0 (Deposit): add proportional X and Y, issue a new provision box, and
   * mint its bearer owner NFT from `funding.head.id` (input 0).
   *
   * Outputs: `[0: poolSuccessor, 1: newProvision, 2: ownerNftBox]`.
   */
  def deposit(ctx: BlockchainContext,
              pool: LD2Swaps.Pool,
              shares: Long,
              change: Address): Plan = {
    val ids                              = requireFullRangeIds(pool)
    val poolScripts                      = pool.scripts.fullRangePool(ids)
    val (accX, accY, _)                  = pool.hubAccounting
    val (deltaX, deltaY, resizedPoolBox) = adjustFullRangeShares(pool, shares, provDelta = -1L)
    require(shares > 0L && pool.input.tokens.last.amount > 1L, "No provision units are available")
    require(!roundTrip(pool, shares).zeroReturn, ZeroReturnRefusal)

    val poolSpendInput = buildFullRangeAdminInput(pool, successorIdx = 0, subOp = 0, 6 -> 1, 8 -> 2)
    val ownerScript    = Contract.fromAddress(change)
    val ergNeeded      = Math.addExact(if (pool.xIsErg) deltaX else 0L, LDHelpers.PROVISION_MIN + 2L * MinerFee)
    val tokensNeeded   = pairTokens(pool.tokenX, deltaX, pool.tokenY, deltaY)

    Plan(ergNeeded, tokensNeeded, funding => {
      val mintedOwnerId = funding.head.id
      val newProvisionBox = LDGenesisBuilder.genesisProvision(poolScripts.provisionGuard, ids.provisionToken, mintedOwnerId)
        .withRegNum(4, encodeBigInt(accX))
        .withRegNum(5, encodeBigInt(accY))
        .withRegNum(7, ErgoValue.of(shares))
      val ownerNftBox = LDGenesisBuilder.nftBox(
        ownerScript,
        mintedOwnerId,
        "LithosDex V2 provision",
        "Owner unit for a full-range provision"
      )

      buildWalletTx(ctx, funding :+ poolSpendInput, Seq(resizedPoolBox, newProvisionBox, ownerNftBox), change)
    })
  }

  /**
   * Full-range Op 2 sub-op 3 (Resize): atomically flush pending fees into the vault, pay accrued
   * fees on the old share count, resize the provision to `newShares`, and return the owner NFT.
   *
   * Inputs:  `[0: ownerBox, 1: pool, 2: provision, 3: vault, ...funding]`.
   * Outputs: `[0: poolSuccessor, 1: ownerReturn, 2: updatedProvision, 3: vaultSuccessor, 4: attributedPayout]`.
   */
  def resize(ctx: BlockchainContext,
             pool: LD2Swaps.Pool,
             vault: InputUTXO,
             p: Provision,
             newShares: Long,
             change: Address): Plan = {
    require(newShares > 0L && newShares != p.shares, "A resize must change the positive provision size")
    require(newShares < p.shares || !roundTrip(pool, newShares - p.shares).zeroReturn, ZeroReturnRefusal)

    val ids                               = requireFullRangeIds(pool)
    val poolScripts                       = pool.scripts.fullRangePool(ids)
    val (accX, accY, _)                   = pool.hubAccounting
    val (owedFeeX, owedFeeY)              = p.feesThrough(accX, accY)
    val (deltaX, deltaY, resizedPoolBox)  = adjustFullRangeShares(pool, newShares - p.shares, provDelta = 0L)
    val (nextPoolBox, nextVaultBox)       = buildFlushOutputs(pool, resizedPoolBox, vault, owedFeeX, owedFeeY)

    val poolSpendInput = buildFullRangeAdminInput(
      pool, successorIdx = 0, subOp = 3,
      3 -> 2, 4 -> 3, 5 -> 0, 6 -> 2, 7 -> 3, 8 -> 1, 9 -> 4
    )
    val provisionSpendInput = buildProvisionInput(p, poolScripts, opCode = 3, 1 -> 1)
    val vaultSpendInput     = bindOpVars(vault, opCode = 1, 1 -> 1, 2 -> 3)
    val updatedProvisionBox = advanceProvisionCheckpoint(p, accX, accY).withRegNum(7, ErgoValue.of(newShares))

    val ergContribution   = if (pool.xIsErg) math.max(deltaX, 0L) else 0L
    val tokenContribution = pairTokens(pool.tokenX, math.max(deltaX, 0L), pool.tokenY, math.max(deltaY, 0L))

    planOwnedOperation(
      ownerNftId = p.ownerId,
      ergContribution = ergContribution,
      tokenContribution = tokenContribution,
      extraPayoutTopUp = MinerFee
    ) { (ownerBox, extraFunding) =>
      val payoutX = Math.addExact(owedFeeX, math.max(-deltaX, 0L))
      val payoutY = Math.addExact(owedFeeY, math.max(-deltaY, 0L))
      val payoutBox = buildAttributedPayout(ownerBox, p.box.id, pool.tokenX, payoutX, pool.tokenY, payoutY, baseErg = 0L)

      buildWalletTx(
        ctx = ctx,
        inputs = Seq(ownerBox, poolSpendInput, provisionSpendInput, vaultSpendInput) ++ extraFunding,
        outputs = Seq(nextPoolBox, ownerBox.toUTXO, updatedProvisionBox, nextVaultBox, payoutBox),
        change = change
      )
    }
  }

  /**
   * Full-range Op 2 sub-op 1 (Redeem): withdraw a provision's entire share of reserves, return its
   * provision token to the pool, and burn the bearer owner NFT. Requires a current fee checkpoint.
   *
   * Inputs:  `[0: ownerBox, 1: pool, 2: provision, ...funding]`.
   * Outputs: `[0: poolSuccessor, 1: attributedPayout, 2: ownerBoxWithoutNft]`.
   */
  def redeem(ctx: BlockchainContext,
             pool: LD2Swaps.Pool,
             p: Provision,
             change: Address): Plan = {
    val ids             = requireFullRangeIds(pool)
    val poolScripts     = pool.scripts.fullRangePool(ids)
    val (accX, accY, _) = pool.hubAccounting
    require(!isLastProvision(pool), "This is the pool's last provision: redeeming it closes the pool")
    require(p.x == accX && p.y == accY, "Flush and claim the provision's accrued fees before redeeming")

    val (deltaX, deltaY, nextPoolBox) = adjustFullRangeShares(pool, -p.shares, provDelta = 1L)
    val poolSpendInput      = buildFullRangeAdminInput(pool, successorIdx = 0, subOp = 1, 3 -> 2, 5 -> 0, 9 -> 1)
    val provisionSpendInput = buildProvisionInput(p, poolScripts, opCode = 1, 1 -> 1)

    planOwnedOperation(p.ownerId, ergContribution = 0L, tokenContribution = Seq.empty, extraPayoutTopUp = 0L) {
      (ownerBox, extraFunding) =>
        val payoutBox = buildAttributedPayout(
          ownerBox, p.box.id, pool.tokenX, -deltaX, pool.tokenY, -deltaY, baseErg = p.box.value
        )
        val ownerReturn = ownerBox.toUTXO.removeToken(p.ownerId, 1L)

        buildWalletTx(
          ctx = ctx,
          inputs = Seq(ownerBox, poolSpendInput, provisionSpendInput) ++ extraFunding,
          outputs = Seq(nextPoolBox, payoutBox, ownerReturn),
          change = change,
          burn = Seq(Token(p.ownerId, 1L))
        )
    }
  }

  /** True when `pool` holds every provision token but one, so redeeming that provision deletes it. */
  def isLastProvision(pool: LD2Swaps.Pool): Boolean =
    pool.isFullRange && pool.input.tokens.lastOption.exists(_.amount == LDHelpers.PROV_TOKEN_SUPPLY - 1L)

  /**
   * `(nanoErg, x, y)` closing `pool` pays its last provision's owner: everything the pool, its vault
   * and the provision hold. `x` is 0 when X is ERG, since the ERG then counts it.
   */
  def closeAmounts(pool: LD2Swaps.Pool, vault: InputUTXO, p: Provision): (Long, Long, Long) = {
    val erg = Math.addExact(Math.addExact(p.box.value, pool.input.value), vault.value)
    val x   = pool.tokenX.fold(0L)(id => Math.addExact(tokenBalance(pool.input, id), tokenBalance(vault, id)))
    val y   = Math.addExact(tokenBalance(pool.input, pool.tokenY), tokenBalance(vault, pool.tokenY))
    (erg, x, y)
  }

  /**
   * Full-range Op 2 sub-op 1 on the pool's last provision: delete the pool and close its vault and
   * the provision. The pool NFT, vault NFT, every provision token and the owner NFT burn, and the
   * payout takes everything the three boxes hold, unflushed and unclaimed fees and the rent buffer
   * included, so no checkpoint needs to be current.
   *
   * Inputs:  `[0: ownerBox, 1: pool, 2: provision, 3: vault, ...funding]`.
   * Outputs: `[0: attributedPayout, 1: ownerBoxWithoutNft]`.
   */
  def closePool(ctx: BlockchainContext,
                pool: LD2Swaps.Pool,
                vault: InputUTXO,
                p: Provision,
                change: Address): Plan = {
    val ids         = requireFullRangeIds(pool)
    val poolScripts = pool.scripts.fullRangePool(ids)
    require(isLastProvision(pool), "Only the pool's last provision closes it")
    require(vault.tokens.headOption.contains(Token(ids.vaultNft, 1L)), "Expected the pool's own vault")

    val (ergOut, xOut, yOut) = closeAmounts(pool, vault, p)
    // No CTX(1): a deletion has no pool successor.
    val poolSpendInput = attachOpLogic(
      bindOpVars(pool.input, opCode = LD2Scripts.OpAdmin, 3 -> 2, 4 -> 3, 5 -> 0, 9 -> 0)
        .withCtxVar(2, ErgoValue.of(1.toByte)),
      pool.ops.admin
    )
    val provisionSpendInput = buildProvisionInput(p, poolScripts, opCode = 1, 1 -> 1)
    val vaultSpendInput     = bindOpVars(vault, opCode = 3, 1 -> 1)
    val burned = Seq(Token(ids.poolNft, 1L), Token(ids.vaultNft, 1L),
      Token(ids.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY), Token(p.ownerId, 1L))

    planOwnedOperation(p.ownerId, ergContribution = 0L, tokenContribution = Seq.empty, extraPayoutTopUp = 0L) {
      (ownerBox, extraFunding) =>
        val payoutBox   = buildAttributedPayout(ownerBox, p.box.id, pool.tokenX, xOut, pool.tokenY, yOut, baseErg = ergOut)
        val ownerReturn = ownerBox.toUTXO.removeToken(p.ownerId, 1L)

        buildWalletTx(
          ctx = ctx,
          inputs = Seq(ownerBox, poolSpendInput, provisionSpendInput, vaultSpendInput) ++ extraFunding,
          outputs = Seq(payoutBox, ownerReturn),
          change = change,
          burn = burned
        )
    }
  }

  /** Full-range Op 2 sub-op 2 (Flush): wallet-funded transaction moving pending fees into the vault. */
  def flush(ctx: BlockchainContext,
            pool: LD2Swaps.Pool,
            vault: InputUTXO,
            change: Address): Plan =
    buildFlushPlan(ctx, pool, vault, change, fee = MinerFee)

  /**
   * Fee-free candidate-only full-range flush (Op 2 sub-op 2).
   *
   * Spends only `[pool, vault]` and outputs `[nextPool, nextVault]` with zero miner fee and no
   * wallet inputs, preserving exact combined asset balances.
   */
  def candidateFlush(ctx: BlockchainContext,
                     pool: LD2Swaps.Pool,
                     vault: InputUTXO,
                     change: Address): UnsignedTransaction =
    buildFlushPlan(ctx, pool, vault, change, fee = 0L).build(Seq.empty)

  private def buildFlushPlan(ctx: BlockchainContext,
                             pool: LD2Swaps.Pool,
                             vault: InputUTXO,
                             change: Address,
                             fee: Long): Plan = {
    require(pool.isFullRange, "Only full-range pools have a fee vault to flush")
    require(pool.balances(0) > 0L || pool.balances(1) > 0L, "The V2 pool has no pending fees")

    val (nextPoolBox, nextVaultBox) = buildFlushOutputs(pool, pool.input.toUTXO, vault, feeX = 0L, feeY = 0L)
    val poolSpendInput              = buildFullRangeAdminInput(pool, successorIdx = 0, subOp = 2, 4 -> 1, 7 -> 1)
    val vaultSpendInput             = bindOpVars(vault, opCode = 1, 1 -> 0, 2 -> 1)

    Plan(fee, Seq.empty, funding =>
      TxBuilder(ctx)
        .setInputs((Seq(poolSpendInput, vaultSpendInput) ++ funding): _*)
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
            scripts: LD2Scripts.FullRangeScripts,
            ids: LD2Scripts.FullRangeIds,
            vault: InputUTXO,
            p: Provision,
            change: Address): Plan = {
    val vaultAccX = readBigIntReg(vault, 0)
    val vaultAccY = readBigIntReg(vault, 1)
    require(p.x < vaultAccX || p.y < vaultAccY, "The vault has no newer fee checkpoint for this provision")

    val (owedFeeX, owedFeeY) = p.feesThrough(vaultAccX, vaultAccY)
    val nextVaultBox         = adjustVaultAssets(vault.toUTXO, ids.tokenX, ids.tokenY, -owedFeeX, -owedFeeY)
    require(nextVaultBox.value >= LDHelpers.VAULT_MIN, "The vault cannot pay this claim")

    val vaultSpendInput     = bindOpVars(vault, opCode = 0, 1 -> 2, 2 -> 1)
    val provisionSpendInput = buildProvisionInput(p, scripts, opCode = 0, 1 -> 1, 2 -> 0, 3 -> 3, 4 -> 0)
    val payoutTopUp         = if (ids.tokenX.isEmpty) math.max(MinerFee - owedFeeX, 0L) else MinerFee

    planOwnedOperation(
      ownerNftId = p.ownerId,
      ergContribution = 0L,
      tokenContribution = Seq.empty,
      extraPayoutTopUp = payoutTopUp
    ) { (ownerBox, extraFunding) =>
      val payoutBox = buildAttributedPayout(ownerBox, p.box.id, ids.tokenX, owedFeeX, ids.tokenY, owedFeeY, baseErg = 0L)
      val updatedProvision = advanceProvisionCheckpoint(p, vaultAccX, vaultAccY)

      buildWalletTx(
        ctx = ctx,
        inputs = Seq(ownerBox, vaultSpendInput, provisionSpendInput) ++ extraFunding,
        outputs = Seq(ownerBox.toUTXO, nextVaultBox, updatedProvision, payoutBox),
        change = change
      )
    }
  }

  /**
   * Vault Op 2 (Refresh): permissionlessly renew a vault box older than [[RefreshAge]] blocks.
   * Pays no bounty; the caller funds the miner fee.
   */
  def refreshVault(ctx: BlockchainContext,
                   vault: InputUTXO,
                   change: Address): Plan = {
    require(ctx.getHeight.toLong - vault.input.getCreationHeight > RefreshAge, "The vault is too recent to refresh")
    val refreshInput = bindOpVars(vault, opCode = 2, 2 -> 0)
    val successor    = vault.toUTXO.setCreationHeight(ctx.getHeight)
    Plan(MinerFee, Seq.empty, funding => buildWalletTx(ctx, refreshInput +: funding, Seq(successor), change))
  }

  /** Provision Op 2 (Refresh): renew a provision older than [[ProvisionRefreshAge]] blocks. */
  def refreshProvision(ctx: BlockchainContext,
                       scripts: LD2Scripts.FullRangeScripts,
                       provision: Provision,
                       change: Address): Plan = {
    require(
      ctx.getHeight.toLong - provision.box.input.getCreationHeight > ProvisionRefreshAge,
      "The provision is too recent to refresh"
    )
    val refreshInput = buildProvisionInput(provision, scripts, opCode = 2, 1 -> 0)
    val successor    = provision.box.toUTXO.setCreationHeight(ctx.getHeight)

    Plan(MinerFee, Seq.empty, funding => buildWalletTx(ctx, refreshInput +: funding, Seq(successor), change))
  }

  // ── Concentrated-liquidity (CL) owner admin (Op 2: LD2_CLAdmin) & pool refresh (Op 3) ──────────

  /** CL Op 2 sub-op 0 (Resize): proportionally scale real reserves and virtualY using `virtualX / oldVirtualX`. */
  def resizePosition(ctx: BlockchainContext,
                     pool: LD2Swaps.Pool,
                     virtualX: BigInt,
                     change: Address): Plan = {
    require(pool.isCL, "Only CL positions support resizePosition")
    val reserves = pool.reserves
    require(virtualX > 0 && virtualX <= MaxClVirtualOffset && virtualX != reserves.virtualX, "Invalid new X offset")

    val nextVirtualY = reserves.virtualY * virtualX / reserves.virtualX
    require(nextVirtualY > 0 && nextVirtualY <= MaxClVirtualOffset, "New Y offset is outside the allowed range")

    val nextRealX = toNonNegativeLong(reserves.realX * virtualX / reserves.virtualX)
    val nextRealY = toNonNegativeLong(reserves.realY * virtualX / reserves.virtualX)
    require(nextRealX > 0L || nextRealY > 0L, "A resized position must retain a tradable reserve")

    val deltaX = nextRealX - reserves.realX
    val deltaY = nextRealY - reserves.realY
    val nextPositionBox = pool.buildSuccessor(
      LD2SwapMath.Reserves(nextRealX, nextRealY, virtualX, nextVirtualY),
      pendingXUp = 0L,
      pendingYUp = 0L
    ).withRegNum(5, ErgoValue.pairOf(encodeBigInt(virtualX), encodeBigInt(nextVirtualY)))

    buildClAdminPlan(ctx, pool, subOp = 0, Some(nextPositionBox), deltaX, deltaY, change)
  }

  /**
   * CL Op 2 sub-op 2 (Reconfigure): update virtual offsets and R4(0..2) fees
   * `[publicFeeNum, protectedFeeNum, paidOutBps]`, keeping `minRentReserve` and `compoundShareBps` fixed.
   */
  def reconfigurePosition(ctx: BlockchainContext,
                          pool: LD2Swaps.Pool,
                          virtualX: BigInt,
                          virtualY: BigInt,
                          fees: Vector[Long],
                          change: Address): Plan = {
    require(pool.isCL, "Only CL positions support reconfigurePosition")
    require(
      virtualX > 0 && virtualX <= MaxClVirtualOffset && virtualY > 0 && virtualY <= MaxClVirtualOffset,
      "Invalid position offsets"
    )
    require(
      fees.size == 3 &&
      fees(0) >= 9500L && fees(0) <= 9990L &&
      fees(1) >= fees(0) && fees(1) <= 10000L &&
      fees(2) >= 0L && fees(2) <= 10000L - fees(1),
      "Invalid position fee policy"
    )

    val nextPolicy = fees ++ pool.policy.drop(3)
    val nextPositionBox = pool.input.toUTXO
      .withRegNum(4, encodeLongColl(nextPolicy: _*))
      .withRegNum(5, ErgoValue.pairOf(encodeBigInt(virtualX), encodeBigInt(virtualY)))

    buildClAdminPlan(ctx, pool, subOp = 2, Some(nextPositionBox), deltaX = 0L, deltaY = 0L, change)
  }

  /** CL Op 2 sub-op 1 (Sweep): withdraw all pending X and Y fees into an attributed owner payout. */
  def sweepPosition(ctx: BlockchainContext,
                    pool: LD2Swaps.Pool,
                    change: Address): Plan = {
    require(pool.isCL, "Only CL positions support sweepPosition")
    val Vector(pendingX, pendingY, _) = pool.balances
    require(pendingX > 0L || pendingY > 0L, "The position has no pending fees")

    val nextPositionBox = pool.buildSuccessor(pool.reserves, pendingXUp = -pendingX, pendingYUp = -pendingY)
    buildClAdminPlan(ctx, pool, subOp = 1, Some(nextPositionBox), -pendingX, -pendingY, change)
  }

  /** CL Op 2 sub-op 3 (Extinguish): burn all 3 position units and return all ERG, tokens and rent. */
  def exitPosition(ctx: BlockchainContext,
                   pool: LD2Swaps.Pool,
                   change: Address): Plan = {
    require(pool.isCL, "Only CL positions support exitPosition")
    val heldX = if (pool.xIsErg) pool.input.value else tokenBalance(pool.input, pool.tokenX.get)
    val heldY = tokenBalance(pool.input, pool.tokenY)
    buildClAdminPlan(
      ctx = ctx,
      pool = pool,
      subOp = 3,
      nextPositionOpt = None,
      deltaX = -heldX,
      deltaY = -heldY,
      change = change
    )
  }

  /**
   * Full-range or CL Op 3 (Refresh): permissionlessly renew a pool box older than [[RefreshAge]]
   * blocks, drawing up to [[MaxBounty]] from the R6(2) rent buffer above `pool.minRent`.
   */
  def refresh(ctx: BlockchainContext,
              pool: LD2Swaps.Pool,
              change: Address): Plan = {
    require(ctx.getHeight.toLong - pool.input.input.getCreationHeight > RefreshAge, "The position is too recent to refresh")

    val Vector(pendingX, pendingY, rentBuffer) = pool.balances
    val availableBounty = math.min(rentBuffer - pool.minRent, MaxBounty)
    require(availableBounty >= 0L, "The position's rent buffer is below its floor")

    // Keep sub-minimum change in the pool's rent buffer so a self-funded refresh can balance exactly.
    val bountyNanoErg =
      if (availableBounty > MinerFee && availableBounty < MinerFee + UTXO.MIN_CHANGE) MinerFee
      else availableBounty

    val refreshInput = attachOpLogic(bindOpVars(pool.input, opCode = LD2Scripts.OpRefresh, 1 -> 0), pool.ops.refresh)
    val nextPoolBox  = pool.input.toUTXO
      .subValue(bountyNanoErg)
      .withRegNum(6, encodeLongColl(pendingX, pendingY, rentBuffer - bountyNanoErg))
      .setCreationHeight(ctx.getHeight)

    Plan(math.max(MinerFee - bountyNanoErg, 0L), Seq.empty, funding =>
      buildWalletTx(ctx, refreshInput +: funding, Seq(nextPoolBox), change)
    )
  }

  // ── Internal builders & arithmetic helpers ─────────────────────────────────────────────────────

  /** Assemble a CL Op 2 admin plan with standard input/output slot bindings. */
  private def buildClAdminPlan(ctx: BlockchainContext,
                               pool: LD2Swaps.Pool,
                               subOp: Byte,
                               nextPositionOpt: Option[UTXO],
                               deltaX: Long,
                               deltaY: Long,
                               change: Address): Plan = {
    val positionId   = pool.id
    val isExit       = nextPositionOpt.isEmpty
    val isWithdrawal = deltaX < 0L || deltaY < 0L || isExit
    val payoutBaseErg = if (isExit && !pool.xIsErg) pool.input.value else 0L
    val payoutErgOut  = if (pool.xIsErg) math.max(-deltaX, 0L) else payoutBaseErg
    val payoutTopUp   = if (isWithdrawal) math.max(MinerFee - payoutErgOut, 0L) else 0L
    val payoutOutIdx  = if (nextPositionOpt.isDefined) 2 else 1

    val adminInput = attachOpLogic(
      bindOpVars(pool.input, opCode = LD2Scripts.OpAdmin, 1 -> 1, 3 -> 0, 4 -> 0, 5 -> payoutOutIdx)
        .withCtxVar(2, ErgoValue.of(subOp)),
      pool.ops.admin
    )

    val ergContribution   = if (pool.xIsErg) math.max(deltaX, 0L) else 0L
    val tokenContribution = pairTokens(pool.tokenX, math.max(deltaX, 0L), pool.tokenY, math.max(deltaY, 0L))

    planOwnedOperation(
      ownerNftId = positionId,
      ergContribution = ergContribution,
      tokenContribution = tokenContribution,
      extraPayoutTopUp = payoutTopUp
    ) { (ownerBox, extraFunding) =>
      val ownerReturnBox =
        if (nextPositionOpt.isDefined) ownerBox.toUTXO
        else ownerBox.toUTXO.removeToken(positionId, 1L)

      val payoutBoxes =
        if (isWithdrawal) {
          Seq(buildAttributedPayout(
            ownerBox, pool.input.id, pool.tokenX, math.max(-deltaX, 0L), pool.tokenY, math.max(-deltaY, 0L),
            baseErg = payoutBaseErg
          ))
        } else Seq.empty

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
        assemble(ownerBox, funding.filterNot(_.id == ownerBox.id))
      },
      owner = Some(ownerNftId)
    )

  /**
   * Raw `(X, Y)` that changing a full-range pool's supply by `deltaShares` moves, as deposit, resize
   * and redeem compute it: positive amounts enter the reserves, negative ones leave.
   */
  def shareAmounts(pool: LD2Swaps.Pool, deltaShares: Long): (Long, Long) = {
    val (deltaX, deltaY, _) = adjustFullRangeShares(pool, deltaShares, provDelta = 0L)
    (deltaX, deltaY)
  }

  /** A round trip losing this many basis points or more of what a side pays is material, and quotes warn. */
  final val MaterialLossBps: Long = 10L

  /** Why deposits and resizes refuse a share count that would return nothing of a side it pays. */
  final val ZeroReturnRefusal: String =
    "Redeemed at once, these shares would return none of an asset they pay in: add more shares"

  /**
   * A deposit of `shares` and their redemption at once, at the reserves and supply the deposit leaves, with no
   * trade or fee between. Deposits round each side up and redemptions round down, so a side whose amount does
   * not divide exactly gets one raw unit less back than it paid.
   */
  final case class RoundTrip(shares: Long, paidX: Long, paidY: Long, returnX: Long, returnY: Long) {
    def lossX: Long = paidX - returnX
    def lossY: Long = paidY - returnY

    /** Each side's loss in basis points of what it paid, rounded up; 0 for a side that pays nothing. */
    def lossBpsX: Long = lossBps(lossX, paidX)
    def lossBpsY: Long = lossBps(lossY, paidY)

    /** A side that pays something and would get nothing back. */
    def zeroReturn: Boolean = (paidX > 0L && returnX == 0L) || (paidY > 0L && returnY == 0L)

    def material: Boolean = math.max(lossBpsX, lossBpsY) >= MaterialLossBps
  }

  /** [[RoundTrip]] for `shares` added to a pool holding `realX` and `realY` with live `supply`. */
  def roundTrip(realX: Long, realY: Long, supply: Long, shares: Long): RoundTrip = {
    require(shares > 0L && supply > 0L && realX >= 0L && realY >= 0L, "Invalid deposit round trip")
    val paidX = proportional(realX, shares, supply)
    val paidY = proportional(realY, shares, supply)
    val after = Math.addExact(supply, shares)
    RoundTrip(shares, paidX, paidY,
      -proportional(Math.addExact(realX, paidX), -shares, after),
      -proportional(Math.addExact(realY, paidY), -shares, after))
  }

  /** [[roundTrip]] on `pool`'s real reserves and live supply. */
  def roundTrip(pool: LD2Swaps.Pool, shares: Long): RoundTrip = {
    val (_, _, supply) = pool.hubAccounting
    roundTrip(pool.reserves.realX, pool.reserves.realY, supply, shares)
  }

  /**
   * A share count whose round trip returns something on each paying side and loses under [[MaterialLossBps]],
   * paying at most `budgetX` and `budgetY` (no cap when absent): the largest exact count up to `shares`, which
   * loses nothing, or the least count above `shares` that clears the threshold, whichever is closer. `None`
   * when `shares` already qualifies or neither fits.
   */
  def betterDepositShares(realX: Long, realY: Long, supply: Long, shares: Long,
                          budgetX: Option[Long], budgetY: Option[Long]): Option[Long] = {
    def acceptable(rt: RoundTrip): Boolean = !rt.zeroReturn && !rt.material
    def affordable(rt: RoundTrip): Boolean =
      budgetX.forall(rt.paidX <= _) && budgetY.forall(rt.paidY <= _)
    if (acceptable(roundTrip(realX, realY, supply, shares))) None
    else {
      val sides   = Seq(realX, realY).filter(_ > 0L).map(BigInt(_))
      val s       = BigInt(supply)
      val maxAdd  = BigInt(LDHelpers.LOCKED_LP) - s
      // Every side divides exactly at multiples of this step
      val step    = sides.map(r => s / s.gcd(r)).foldLeft(BigInt(1))((a, b) => a / a.gcd(b) * b)
      val below   = Some((BigInt(shares) / step) * step).filter(_ > 0)
      // One raw unit lost stays under the threshold once a side pays this much
      val minPaid = (BigInt(10000) + MaterialLossBps - 2) / (MaterialLossBps - 1)
      val above   = Some(sides.map(r => (minPaid - 1) * s / r + 1).foldLeft(BigInt(shares) + 1)(_ max _))
      Seq(below, above).flatten.filter(c => c <= maxAdd && c.isValidLong).map(_.toLong)
        .map(c => roundTrip(realX, realY, supply, c))
        .filter(rt => acceptable(rt) && affordable(rt))
        .sortBy(rt => (BigInt(rt.shares) - shares).abs)
        .headOption.map(_.shares)
    }
  }

  private def lossBps(loss: Long, paid: Long): Long =
    if (paid <= 0L || loss <= 0L) 0L else ((BigInt(loss) * 10000 + paid - 1) / paid).toLong

  /**
   * `reserve × deltaShares / supply`, rounded up when shares are added and toward zero when they leave, so
   * deposits never underpay and withdrawals never overpay the other providers.
   */
  private def proportional(reserve: Long, deltaShares: Long, supply: Long): Long = {
    val product = BigInt(reserve) * deltaShares
    val rounded = (product + (if (product > 0) supply - 1L else 0L)) / supply
    require(rounded.isValidLong, "Liquidity change is too large")
    rounded.toLong
  }

  /**
   * Compute proportional full-range reserve changes for `deltaShares` (ceiled on deposits, floored
   * on withdrawals) and return `(deltaX, deltaY, updatedPoolBox)`.
   */
  private def adjustFullRangeShares(pool: LD2Swaps.Pool,
                                    deltaShares: Long,
                                    provDelta: Long): (Long, Long, UTXO) = {
    val (_, _, currentSupply) = pool.hubAccounting
    val nextSupply            = Math.addExact(currentSupply, deltaShares)
    require(nextSupply >= LDHelpers.MIN_SUPPLY, "Resulting supply is below the full-range minimum")

    val deltaX      = proportional(pool.reserves.realX, deltaShares, currentSupply)
    val deltaY      = proportional(pool.reserves.realY, deltaShares, currentSupply)
    val nextReserves = pool.reserves.copy(
      realX = Math.addExact(pool.reserves.realX, deltaX),
      realY = Math.addExact(pool.reserves.realY, deltaY)
    )
    require(nextReserves.realX > 0L && nextReserves.realY > 0L, "Full-range reserves must stay positive")

    val baseBox   = pool.buildSuccessor(nextReserves, pendingXUp = 0L, pendingYUp = 0L)
    val provToken = baseBox.tokens.last
    val nextProv  = Math.addExact(provToken.amount, provDelta)
    require(nextProv > 0L, "Pool provision supply must stay positive")
    val updatedBox = baseBox
      .copy(tokens = baseBox.tokens.dropRight(1) :+ Token(provToken.id, nextProv))
      .withRegNum(8, ErgoValue.of(LDHelpers.LOCKED_LP - nextSupply))

    (deltaX, deltaY, updatedBox)
  }

  /** Move full-range R6 pending balances into the vault, deduct settled resize fees, and advance checkpoints. */
  private def buildFlushOutputs(pool: LD2Swaps.Pool,
                                poolSuccessor: UTXO,
                                vault: InputUTXO,
                                feeX: Long,
                                feeY: Long): (UTXO, UTXO) = {
    val (accX, accY, _)                  = pool.hubAccounting
    val Vector(pendingX, pendingY, rent) = pool.balances
    val nextPoolBox = adjustPoolAssets(poolSuccessor, pool.tokenX, pool.tokenY, -pendingX, -pendingY)
      .withRegNum(6, encodeLongColl(0L, 0L, rent))
    val nextVaultBox = adjustVaultAssets(vault.toUTXO, pool.tokenX, pool.tokenY, pendingX - feeX, pendingY - feeY)
      .setRegs(encodeBigInt(accX), encodeBigInt(accY))

    require(nextVaultBox.value >= LDHelpers.VAULT_MIN, "The vault cannot pay the accrued fees")
    (nextPoolBox, nextVaultBox)
  }

  private def advanceProvisionCheckpoint(p: Provision, accX: BigInt, accY: BigInt): UTXO =
    p.box.toUTXO.withRegNum(4, encodeBigInt(accX)).withRegNum(5, encodeBigInt(accY))

  /** Build an attributed payout box at `ownerBox.contract` tagged with `tagBoxId` in R4. */
  private def buildAttributedPayout(ownerBox: InputUTXO,
                                    tagBoxId: ErgoId,
                                    tokenX: Option[ErgoId],
                                    amountX: Long,
                                    tokenY: ErgoId,
                                    amountY: Long,
                                    baseErg: Long): UTXO = {
    val ergTotal = if (tokenX.isEmpty) Math.addExact(baseErg, amountX) else baseErg
    val tokens   = pairTokens(tokenX, amountX, tokenY, amountY)
    UTXO(ownerBox.contract, math.max(ergTotal, MinerFee), tokens, Seq(encodeBytes(tagBoxId.getBytes)))
  }

  private def adjustPoolAssets(box: UTXO, tokenX: Option[ErgoId], tokenY: ErgoId, deltaX: Long, deltaY: Long): UTXO = {
    val nextValue = if (tokenX.isEmpty) Math.addExact(box.value, deltaX) else box.value
    val nextTokens = box.tokens.map { tok =>
      if (tokenX.contains(tok.id)) Token(tok.id, Math.addExact(tok.amount, deltaX))
      else if (tok.id == tokenY) Token(tok.id, Math.addExact(tok.amount, deltaY))
      else tok
    }
    require(nextTokens.forall(_.amount > 0L), "Full-range pool token balances must stay positive")
    box.copy(value = nextValue, tokens = nextTokens)
  }

  private def adjustVaultAssets(box: UTXO, tokenX: Option[ErgoId], tokenY: ErgoId, deltaX: Long, deltaY: Long): UTXO = {
    val nextValue = if (tokenX.isEmpty) Math.addExact(box.value, deltaX) else box.value
    val withX = tokenX.fold(box)(tid => adjustOptionalToken(box, tid, deltaX))
    val withY = adjustOptionalToken(withX, tokenY, deltaY)
    withY.setValue(nextValue)
  }

  private def adjustOptionalToken(box: UTXO, tokenId: ErgoId, delta: Long): UTXO = {
    val current = box.tokens.find(_.id == tokenId).fold(0L)(_.amount)
    val next    = Math.addExact(current, delta)
    require(next >= 0L, "Insufficient token balance")
    if (delta > 0L) box.addToken(Token(tokenId, delta))
    else if (delta < 0L) box.removeToken(tokenId, -delta)
    else box
  }

  private def pairTokens(tokenX: Option[ErgoId], amountX: Long, tokenY: ErgoId, amountY: Long): Seq[Token] =
    tokenX.filter(_ => amountX > 0L).map(Token(_, amountX)).toSeq ++
      (if (amountY > 0L) Seq(Token(tokenY, amountY)) else Seq.empty)

  private def requireFullRangeIds(pool: LD2Swaps.Pool): LD2Scripts.FullRangeIds =
    pool.fullRangeIds.getOrElse(throw new IllegalArgumentException("Expected a V2 full-range pool"))

  private def tokenBalance(box: InputUTXO, tokenId: ErgoId): Long =
    box.tokens.foldLeft(0L)((sum, t) => if (t.id == tokenId) Math.addExact(sum, t.amount) else sum)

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

  private def buildFullRangeAdminInput(pool: LD2Swaps.Pool,
                                       successorIdx: Int,
                                       subOp: Byte,
                                       indexVars: (Int, Int)*): InputUTXO =
    attachOpLogic(
      bindOpVars(pool.input, opCode = LD2Scripts.OpAdmin, ((1 -> successorIdx) +: indexVars): _*)
        .withCtxVar(2, ErgoValue.of(subOp)),
      pool.ops.admin
    )

  private def buildProvisionInput(p: Provision,
                                  scripts: LD2Scripts.FullRangeScripts,
                                  opCode: Byte,
                                  indexVars: (Int, Int)*): InputUTXO =
    attachOpLogic(bindOpVars(p.box, opCode, indexVars: _*), scripts.provisionLogic)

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
