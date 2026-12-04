package lithosdex.v2

import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

/** Unsigned wallet operations on authenticated V2 boxes. All quantities use raw units. */
object LD2Custody {
  val RefreshAge = 525600
  val MaxBounty = 10000000L
  private val Fee = Parameters.MinFee

  final case class Plan(erg: Long, tokens: Seq[Token],
                        build: Seq[InputUTXO] => UnsignedTransaction, owner: Option[ErgoId] = None)

  final case class Provision(box: InputUTXO, ownerId: ErgoId, shares: Long, x: BigInt, y: BigInt) {
    def feesThrough(accX: BigInt, accY: BigInt): (Long, Long) = {
      require(x <= accX && y <= accY, "The vault has yet to flush through this provision's checkpoint")
      (amount(shares * (accX - x) / LDHelpers.SCALE), amount(shares * (accY - y) / LDHelpers.SCALE))
    }
  }

  def provision(box: InputUTXO, hub: LD2Contracts.Hub): Provision = {
    require(box.contract == hub.provision && box.tokens == Seq(Token(hub.provisionToken, 1L)) &&
      box.registers.size == 4, "Invalid V2 provision")
    val shares = box.parseReg[Long](3)
    val x = number(box, 0)
    val y = number(box, 1)
    require(shares > 0L && x >= 0 && y >= 0, "Invalid V2 provision accounting")
    Provision(box, new ErgoId(box.parseCollReg[Byte](2)), shares, x, y)
  }

  def deposit(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool,
              shares: Long, change: Address): Plan = {
    val (accX, accY, _) = pool.hubAccounting
    val (deltaX, deltaY, next) = changeShares(hub, pool, shares)
    require(shares > 0L && pool.input.tokens(2).amount > 1L, "No provision units are available")
    val successor = next.removeToken(hub.provisionToken, 1L)
    val spend = hubInput(pool, hub, 0, 0, 6 -> 1, 8 -> 2)
    val owner = Contract.fromAddress(change)
    Plan(Math.addExact(deltaX, LDHelpers.PROVISION_MIN + 2L * Fee), lit(hub.tokenY, deltaY), funding => {
      val ownerId = funding.head.id
      val entry = LDGenesisBuilder.genesisProvision(hub.provision, hub.provisionToken, ownerId)
        .withRegNum(4, big(accX)).withRegNum(5, big(accY)).withRegNum(7, ErgoValue.of(shares))
      val unit = LDGenesisBuilder.nftBox(owner, ownerId, "LithosDex V2 provision", "Owner unit for a hub provision")
      build(ctx, funding :+ spend, Seq(successor, entry, unit), change)
    })
  }

  def resize(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool, vault: InputUTXO,
             p: Provision, newShares: Long, change: Address): Plan = {
    require(newShares > 0L && newShares != p.shares, "A resize must change the positive provision size")
    val (accX, accY, _) = pool.hubAccounting
    val (feeX, feeY) = p.feesThrough(accX, accY)
    val (deltaX, deltaY, resized) = changeShares(hub, pool, newShares - p.shares)
    val (nextPool, nextVault) = flushOutputs(pool, resized, vault, feeX, feeY)
    val spend = hubInput(pool, hub, 0, 3, 3 -> 2, 4 -> 3, 5 -> 0, 6 -> 2, 7 -> 3, 8 -> 1, 9 -> 4)
    val provisionIn = provisionInput(p, hub, 3, 1 -> 1)
    val vaultIn = op(vault, 1, 1 -> 1, 2 -> 3)
    val updated = checkpoint(p, accX, accY).withRegNum(7, ErgoValue.of(newShares))
    owned(p.ownerId, math.max(deltaX, 0L), lit(hub.tokenY, math.max(deltaY, 0L)), Fee) { (owner, rest) =>
      val paid = payout(owner, p.box.id, Math.addExact(feeX, math.max(-deltaX, 0L)),
        hub.tokenY, Math.addExact(feeY, math.max(-deltaY, 0L)))
      build(ctx, Seq(owner, spend, provisionIn, vaultIn) ++ rest,
        Seq(nextPool, owner.toUTXO, updated, nextVault, paid), change)
    }
  }

  def redeem(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool,
             p: Provision, change: Address): Plan = {
    val (accX, accY, _) = pool.hubAccounting
    require(p.x == accX && p.y == accY, "Flush and claim the provision's accrued fees before redeeming")
    val (deltaX, deltaY, next) = changeShares(hub, pool, -p.shares)
    val spend = hubInput(pool, hub, 0, 1, 3 -> 2, 5 -> 0, 9 -> 1)
    val provisionIn = provisionInput(p, hub, 1, 1 -> 1)
    owned(p.ownerId, 0L, Seq.empty, 0L) { (owner, rest) =>
      val paid = payout(owner, p.box.id, Math.addExact(p.box.value, -deltaX), hub.tokenY, -deltaY)
      val successor = next.addToken(Token(hub.provisionToken, 1L))
      val ownerReturn = owner.toUTXO.removeToken(p.ownerId, 1L)
      build(ctx, Seq(owner, spend, provisionIn) ++ rest, Seq(successor, paid, ownerReturn), change,
        Seq(Token(p.ownerId, 1L)))
    }
  }

  def flush(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool, vault: InputUTXO,
            change: Address): Plan =
    flushPlan(ctx, hub, pool, vault, change, Fee)

  /** Candidate-only flush. Both boxes preserve their combined value and no wallet input pays a fee. */
  def candidateFlush(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool, vault: InputUTXO,
                     change: Address): UnsignedTransaction =
    flushPlan(ctx, hub, pool, vault, change, 0L).build(Seq.empty)

  private def flushPlan(ctx: BlockchainContext, hub: LD2Contracts.Hub, pool: LD2Swaps.Pool, vault: InputUTXO,
                        change: Address, fee: Long): Plan = {
    require(pool.balances(0) > 0L || pool.balances(1) > 0L, "The V2 hub has no pending fees")
    val (nextPool, nextVault) = flushOutputs(pool, pool.input.toUTXO, vault, 0L, 0L)
    val spend = hubInput(pool, hub, 0, 2, 4 -> 1, 7 -> 1)
    Plan(fee, Seq.empty, funding =>
      TxBuilder(ctx).setInputs((Seq(spend, op(vault, 1, 1 -> 0, 2 -> 1)) ++ funding): _*)
        .setOutputs(nextPool, nextVault).buildTx(fee, change))
  }

  def claim(ctx: BlockchainContext, hub: LD2Contracts.Hub, vault: InputUTXO, p: Provision, change: Address): Plan = {
    val accX = number(vault, 0)
    val accY = number(vault, 1)
    require(p.x < accX || p.y < accY, "The vault has no newer fee checkpoint for this provision")
    val (feeX, feeY) = p.feesThrough(accX, accY)
    val nextVault = assets(vault.toUTXO, hub.tokenY, -feeX, -feeY)
    require(nextVault.value >= LDHelpers.VAULT_MIN, "The vault cannot pay this claim")
    val vaultIn = op(vault, 0, 1 -> 2, 2 -> 1)
    val provisionIn = provisionInput(p, hub, 0, 1 -> 1, 2 -> 0, 3 -> 3, 4 -> 0)
    owned(p.ownerId, 0L, Seq.empty, math.max(Fee - feeX, 0L)) { (owner, rest) =>
      val paid = payout(owner, p.box.id, feeX, hub.tokenY, feeY)
      build(ctx, Seq(owner, vaultIn, provisionIn) ++ rest,
        Seq(owner.toUTXO, nextVault, checkpoint(p, accX, accY), paid), change)
    }
  }

  def resizePosition(ctx: BlockchainContext, contracts: LD2Contracts.CL, pool: LD2Swaps.Pool,
                     virtualX: BigInt, change: Address): Plan = {
    val reserves = pool.reserves
    val max = BigInt(Long.MaxValue).pow(2)
    require(virtualX > 0 && virtualX <= max && virtualX != reserves.virtualX, "Invalid new X offset")
    val virtualY = reserves.virtualY * virtualX / reserves.virtualX
    require(virtualY > 0 && virtualY <= max, "New Y offset is outside the allowed range")
    val nextX = amount(reserves.realX * virtualX / reserves.virtualX)
    val nextY = amount(reserves.realY * virtualX / reserves.virtualX)
    require(nextX > 0L || nextY > 0L, "A resized position must retain a tradable reserve")
    val deltaX = nextX - reserves.realX
    val deltaY = nextY - reserves.realY
    val next = assets(pool.input.toUTXO, pool.tokenY, deltaX, deltaY)
      .withRegNum(5, ErgoValue.pairOf(big(virtualX), big(virtualY)))
    managePosition(ctx, contracts, pool, 0, Some(next), deltaX, deltaY, change)
  }

  def reconfigurePosition(ctx: BlockchainContext, contracts: LD2Contracts.CL, pool: LD2Swaps.Pool,
                          virtualX: BigInt, virtualY: BigInt, fees: Vector[Long], change: Address): Plan = {
    val max = BigInt(Long.MaxValue).pow(2)
    require(virtualX > 0 && virtualX <= max && virtualY > 0 && virtualY <= max, "Invalid position offsets")
    require(fees.size == 5 && fees(0) >= 9500L && fees(0) <= 9990L && fees(1) >= fees(0) && fees(1) <= 10000L &&
      fees(2) >= 0L && fees(2) <= 10000L - fees(1) && fees.drop(3).forall(bps => bps >= 0L && bps <= 10000L),
      "Invalid position fee policy")
    val next = pool.input.toUTXO.withRegNum(4, longs((fees :+ pool.policy(5)): _*))
      .withRegNum(5, ErgoValue.pairOf(big(virtualX), big(virtualY)))
    managePosition(ctx, contracts, pool, 2, Some(next), 0L, 0L, change)
  }

  def sweepPosition(ctx: BlockchainContext, contracts: LD2Contracts.CL, pool: LD2Swaps.Pool, change: Address): Plan = {
    val Vector(x, y, rent) = pool.balances
    require(x > 0 || y > 0, "The position has no pending fees")
    val next = assets(pool.input.toUTXO, pool.tokenY, -x, -y).withRegNum(6, longs(0L, 0L, rent))
    managePosition(ctx, contracts, pool, 1, Some(next), -x, -y, change)
  }

  def exitPosition(ctx: BlockchainContext, contracts: LD2Contracts.CL, pool: LD2Swaps.Pool, change: Address): Plan =
    managePosition(ctx, contracts, pool, 3, None, -pool.input.value, -tokenAmount(pool.input, pool.tokenY), change)

  def refresh(ctx: BlockchainContext, scripts: LD2Contracts.PoolScripts, pool: LD2Swaps.Pool, minRent: Long,
              change: Address): Plan = {
    require(ctx.getHeight.toLong - pool.input.input.getCreationHeight > RefreshAge, "The position is too recent to refresh")
    val Vector(x, y, rent) = pool.balances
    val bounty = math.min(rent - minRent, MaxBounty)
    require(bounty >= 0, "The position's rent buffer is below its floor")
    val spend = logic(op(pool.input, 5, 1 -> 0), scripts.refresh)
    val next = pool.input.toUTXO.subValue(bounty).withRegNum(6, longs(x, y, rent - bounty))
    Plan(math.max(Fee - bounty, 0L), Seq.empty, funding => build(ctx, spend +: funding, Seq(next), change))
  }

  private def managePosition(ctx: BlockchainContext, contracts: LD2Contracts.CL, pool: LD2Swaps.Pool, sub: Byte,
                             next: Option[UTXO], deltaX: Long, deltaY: Long, change: Address): Plan = {
    val id = pool.input.tokens.head.id
    val removal = deltaX < 0 || deltaY < 0
    val extra = if (removal) math.max(Fee + math.min(deltaX, 0L), 0L) else 0L
    val spend = logic(op(pool.input, 4, 1 -> 1, 3 -> 0, 4 -> 0, 5 -> (if (next.isDefined) 2 else 1))
      .withCtxVar(2, ErgoValue.of(sub)), contracts.pool.admin)
    owned(id, math.max(deltaX, 0L), lit(pool.tokenY, math.max(deltaY, 0L)), extra) { (owner, rest) =>
      val returned = if (next.isDefined) owner.toUTXO else owner.toUTXO.removeToken(id, 1L)
      val paid = if (removal) Seq(payout(owner, pool.input.id, math.max(-deltaX, 0L), pool.tokenY, math.max(-deltaY, 0L)))
      else Seq.empty
      val burn = if (next.isDefined) Seq.empty else Seq(Token(id, 3L))
      build(ctx, Seq(owner, spend) ++ rest, (returned +: next.toSeq) ++ paid, change, burn)
    }
  }

  private def owned(id: ErgoId, contribution: Long, tokens: Seq[Token], topUp: Long)
                   (assemble: (InputUTXO, Seq[InputUTXO]) => UnsignedTransaction): Plan =
    Plan(Math.addExact(Math.addExact(contribution, topUp), Fee), tokens, funding => {
      val owner = funding.find(_.tokens.contains(Token(id, 1L)))
        .getOrElse(throw new IllegalArgumentException("The wallet must supply the single owner unit"))
      // The entire owner box goes back to its original tree. Select fee and contribution separately.
      assemble(owner, funding.filterNot(_.id == owner.id))
    }, owner = Some(id))

  private def changeShares(hub: LD2Contracts.Hub, pool: LD2Swaps.Pool, delta: Long): (Long, Long, UTXO) = {
    val (_, _, supply) = pool.hubAccounting
    val newSupply = Math.addExact(supply, delta)
    require(newSupply >= LDHelpers.MIN_SUPPLY, "Resulting supply is below the hub minimum")
    def proportional(reserve: Long): Long = {
      val product = BigInt(reserve) * delta
      val rounded = (product + (if (product > 0) supply - 1L else 0L)) / supply
      require(rounded.isValidLong, "Liquidity change is too large")
      rounded.toLong
    }
    val deltaX = proportional(pool.reserves.realX)
    val deltaY = proportional(pool.reserves.realY)
    val next = assets(pool.input.toUTXO, hub.tokenY, deltaX, deltaY)
      .withRegNum(4, ErgoValue.of(LDHelpers.LOCKED_LP - newSupply))
    (deltaX, deltaY, next)
  }

  private def flushOutputs(pool: LD2Swaps.Pool, successor: UTXO, vault: InputUTXO,
                           feeX: Long, feeY: Long): (UTXO, UTXO) = {
    val (accX, accY, _) = pool.hubAccounting
    val Vector(x, y, rent) = pool.balances
    val nextPool = assets(successor, pool.tokenY, -x, -y).withRegNum(6, longs(0L, 0L, rent))
    val nextVault = assets(vault.toUTXO, pool.tokenY, x - feeX, y - feeY).setRegs(big(accX), big(accY))
    require(nextVault.value >= LDHelpers.VAULT_MIN, "The vault cannot pay the accrued fees")
    (nextPool, nextVault)
  }

  private def checkpoint(p: Provision, x: BigInt, y: BigInt): UTXO =
    p.box.toUTXO.withRegNum(4, big(x)).withRegNum(5, big(y))

  private def payout(owner: InputUTXO, tag: ErgoId, x: Long, token: ErgoId, y: Long): UTXO =
    UTXO(owner.contract, math.max(x, Fee), lit(token, y), Seq(bytes(tag.getBytes)))

  private def assets(box: UTXO, token: ErgoId, x: Long, y: Long): UTXO = {
    val value = Math.addExact(box.value, x)
    require(Math.addExact(box.tokens.find(_.id == token).fold(0L)(_.amount), y) >= 0L, "Insufficient token balance")
    val next = if (y > 0L) box.addToken(Token(token, y)) else box.removeToken(token, -y)
    next.setValue(value)
  }

  private def tokenAmount(box: InputUTXO, token: ErgoId): Long = box.tokens.find(_.id == token).fold(0L)(_.amount)
  private def lit(id: ErgoId, n: Long): Seq[Token] = if (n == 0L) Seq.empty else Seq(Token(id, n))
  private def amount(n: BigInt): Long = {
    require(n.isValidLong && n >= 0, "Amount exceeds the supported range")
    n.toLong
  }

  private def op(box: InputUTXO, code: Byte, vars: (Int, Int)*): InputUTXO =
    vars.foldLeft(box.withCtxVar(0, ErgoValue.of(code))) { case (in, (i, v)) => in.withCtxVar(i.toByte, ErgoValue.of(v)) }

  private def logic(box: InputUTXO, contract: Contract): InputUTXO =
    box.withCtxVar(64, bytes(contract.valueBytes))

  private def hubInput(pool: LD2Swaps.Pool, hub: LD2Contracts.Hub, next: Int, sub: Byte,
                       vars: (Int, Int)*): InputUTXO =
    logic(op(pool.input, 4, ((1 -> next) +: vars): _*).withCtxVar(2, ErgoValue.of(sub)), hub.pool.admin)

  private def provisionInput(p: Provision, hub: LD2Contracts.Hub, sub: Byte, vars: (Int, Int)*): InputUTXO =
    logic(op(p.box, sub, vars: _*), hub.provisionLogic)

  private def number(box: InputUTXO, index: Int): BigInt =
    BigInt(box.parseReg[sigma.BigInt](index).toBytes.toArray)

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
  private def big(value: BigInt) = ErgoValue.of(value.bigInteger)

  private def build(ctx: BlockchainContext, inputs: Seq[InputUTXO], outputs: Seq[UTXO], change: Address,
                    burn: Seq[Token] = Seq.empty): UnsignedTransaction =
    TxBuilder(ctx).setInputs(inputs: _*).setOutputs(outputs: _*).buildTx(Fee, change, burn)
}
