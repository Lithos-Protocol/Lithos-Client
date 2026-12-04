package contracts.specs.lithosdex

import contracts.specs.harness.ContractSpecBase
import lithosdex.v2.{LD2Contracts, LD2Genesis}
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

class LD2OfflinePoolSpec extends AnyPropSpec with ContractSpecBase {
  private val lit = LithosDexSpecBase.tokenY
  private val erg = Parameters.OneErg
  private val rent = 2L * erg
  private val clPolicy = Seq(9925L, 9970L, 15L, 7500L, 6000L, 50000000L)
  private val hubPolicy = Seq(9955L, 9955L, 15L, 5000L, 7500L, 6000L, 0L, 200L, 500L)
  private val hubSeed = LD2Genesis.HubSeed(100L * erg, 200L * erg, rent, hubPolicy)
  private val clSeed = LD2Genesis.CLSeed(Reserves(10L * erg, 20L * erg, 30L * erg, 60L * erg), rent, clPolicy)

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def longs(value: Long*) = ErgoValue.of(Colls.fromArray(value.toArray), scalaLongType)
  private def number(value: BigInt) = ErgoValue.of(value.bigInteger)
  private def output(tx: SignedTransaction, index: Int): InputUTXO = InputUTXO(tx.getOutputsToSpend.get(index))

  private def source(ctx: BlockchainContext, key: ErgoProver, index: Int = 20): InputUTXO =
    inputAt(UTXO(contractOf(key), 200L * erg, Seq(Token(lit, 500L * erg))), ctx, index)

  private def vars(input: InputUTXO, op: Int, indices: (Int, Int)*): InputUTXO =
    indices.foldLeft(input.withCtxVar(0.toByte, ErgoValue.of(op.toByte))) { case (box, (key, value)) =>
      box.withCtxVar(key.toByte, ErgoValue.of(value))
    }

  private def admin(input: InputUTXO, logic: Contract, successor: Int, sub: Int, indices: (Int, Int)*): InputUTXO =
    indices.foldLeft(vars(input, 4, 1 -> successor).withCtxVar(2.toByte, ErgoValue.of(sub.toByte))) {
      case (box, (key, value)) => box.withCtxVar(key.toByte, ErgoValue.of(value))
    }.withCtxVar(64.toByte, bytes(logic.valueBytes))

  private def payout(prover: ErgoProver, tag: ErgoId, value: Long, litAmount: Long = 0L): UTXO =
    UTXO(contractOf(prover), math.max(Parameters.MinFee, value),
      if (litAmount == 0L) Seq.empty else Seq(Token(lit, litAmount)), Seq(bytes(tag.getBytes)))

  private lazy val cl = new LD2Contracts.CL(lit, NetworkType.MAINNET)

  property("CL mint issues two locked units and one owner unit with committed metadata, with an owner refund path") {
    withCtx { ctx =>
      val owner = miner(ctx)
      val sponsor = proverWith(ctx, otherSecret)
      val tree = contractOf(owner)
      val requestBox = LD2Genesis.clRequest(cl, clSeed, tree, tree.sigmaBoolean.get, "ERG/LIT CL", "Wide position")
      val request = inputAt(requestBox, ctx, 0)
      val good = accepts(sponsor, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, sponsor)), clSeed,
        tree, "ERG/LIT CL", "Wide position", sponsor.getAddress))
      output(good, 0).tokens shouldBe Seq(Token(request.id, 1L))
      output(good, 1).tokens.head shouldBe Token(request.id, 2L)
      rejectsAtSigning(sponsor, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, sponsor)), clSeed,
        tree, "Wrong metadata", "Wide position", sponsor.getAddress))
      rejectsAtSigning(sponsor, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, sponsor)), clSeed,
        contractOf(sponsor), "ERG/LIT CL", "Wide position", sponsor.getAddress))

      val canceled = build(ctx, Seq(vars(request, 1)), Seq(UTXO(tree, request.value - Parameters.MinFee, request.tokens)), owner.getAddress)
      accepts(owner, canceled)
      rejectsAtSigning(sponsor, canceled)
    }
  }

  property("CL admin keeps the owner unit at its script and supports resize, policy change, fee sweep and extinguish") {
    withCtx { ctx =>
      val owner = miner(ctx)
      val tree = contractOf(owner)
      val request = inputAt(LD2Genesis.clRequest(cl, clSeed, tree, tree.sigmaBoolean.get, "CL", "Test"), ctx, 0)
      val minted = accepts(owner, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, owner)), clSeed,
        tree, "CL", "Test", owner.getAddress))
      val initial = output(minted, 1)
      val unit = output(minted, 0)
      val grown = initial.toUTXO.addValue(10L * erg).addToken(Token(lit, 20L * erg))
        .withRegNum(5, ErgoValue.pairOf(number(60L * erg), number(120L * erg)))
      val grow = admin(initial, cl.pool.admin, 1, 0, 3 -> 0, 4 -> 0)
      val grownTx = accepts(owner, build(ctx, Seq(unit, grow, source(ctx, owner)), Seq(unit.toUTXO, grown), owner.getAddress))
      rejectsAtSigning(owner, build(ctx, Seq(unit, grow, source(ctx, owner)),
        Seq(unit.toUTXO.setContract(contractOf(proverWith(ctx, otherSecret))), grown), owner.getAddress))

      val concentrated = output(grownTx, 1)
      val unit2 = output(grownTx, 0)
      val newPolicy = clPolicy.updated(0, 9900L)
      val reconfigured = concentrated.toUTXO.withRegNum(4, longs(newPolicy: _*))
        .withRegNum(5, ErgoValue.pairOf(number(50L * erg), number(80L * erg)))
      val newTx = accepts(owner, build(ctx, Seq(unit2, admin(concentrated, cl.pool.admin, 1, 2, 3 -> 0, 4 -> 0), source(ctx, owner)),
        Seq(unit2.toUTXO, reconfigured), owner.getAddress))

      val position = output(newTx, 1)
      val trade = Reserves(20L * erg, 40L * erg, 50L * erg, 80L * erg).swap(erg, xIn = true, newPolicy(0), newPolicy(2)).get
      val traded = position.toUTXO.addValue(erg).removeToken(lit, trade.amountOut)
        .withRegNum(6, longs(trade.feeX, trade.feeY, rent))
      val swap = vars(position, 0, 1 -> 0).withCtxVar(64.toByte, bytes(cl.pool.publicSwap.valueBytes))
      val swapped = output(accepts(owner, build(ctx, Seq(swap, source(ctx, owner)), Seq(traded), owner.getAddress)), 0)
      val unit3 = output(newTx, 0)
      val swept = traded.subValue(trade.feeX).removeToken(lit, trade.feeY).withRegNum(6, longs(0L, 0L, rent))
      val sweep = admin(swapped, cl.pool.admin, 1, 1, 3 -> 0, 4 -> 0, 5 -> 2)
      val sweepOut = payout(owner, swapped.id, trade.feeX, trade.feeY)
      val sweptTx = accepts(owner, build(ctx, Seq(unit3, sweep, source(ctx, owner)), Seq(unit3.toUTXO, swept, sweepOut), owner.getAddress))
      rejectsAtSigning(owner, build(ctx, Seq(unit3, sweep, source(ctx, owner)),
        Seq(unit3.toUTXO, swept, sweepOut.withRegNum(4, bytes(initial.id.getBytes))), owner.getAddress))

      val exitPosition = output(sweptTx, 1)
      val exit = admin(exitPosition, cl.pool.admin, 0, 3, 3 -> 0, 5 -> 0)
      val cash = payout(owner, exitPosition.id, exitPosition.value, exitPosition.tokens(1).amount)
      accepts(owner, build(ctx, Seq(output(sweptTx, 0), exit, source(ctx, owner)), Seq(cash), owner.getAddress,
        burn = Seq(Token(request.id, 3L))))
      rejectsAtSigning(owner, build(ctx, Seq(output(sweptTx, 0), exit, source(ctx, owner)), Seq(cash), owner.getAddress,
        burn = Seq(Token(request.id, 2L))))
    }
  }

  private case class Hub(ctx: BlockchainContext, user: ErgoProver, genesis: SignedTransaction, contracts: LD2Contracts.Hub) {
    def pool: InputUTXO = output(genesis, 0)
    def vault: InputUTXO = output(genesis, 1)
    def provision: InputUTXO = output(genesis, 2)
    def unit: InputUTXO = output(genesis, 3)
  }

  private def hub(ctx: BlockchainContext): Hub = {
    val user = miner(ctx)
    val tree = contractOf(user)
    val nfts = (0 until 3).map { n =>
      val funding = source(ctx, user, 10 + n)
      val tx = LDGenesisBuilder.mintNft(ctx, Seq(funding), tree, s"Hub token $n", "Fixture token", user.getAddress)
      output(accepts(user, tx), 0)
    }
    val (tx, contracts) = LD2Genesis.hub(ctx, nfts(0), nfts(1), nfts(2), Seq(source(ctx, user)), lit, tree, hubSeed, user.getAddress)
    Hub(ctx, user, accepts(user, tx), contracts)
  }

  property("Hub public swap flushes both assets and checkpoints a provision claim with the vault outside slot 0") {
    withCtx { ctx =>
      val h = hub(ctx)
      val user = h.user
      val quote = Reserves(hubSeed.realX, hubSeed.realY, 0, 0).swap(erg, xIn = true, hubPolicy(0), hubPolicy(2)).get
      val accX = LDHelpers.SCALE * quote.feeX / LDHelpers.GENESIS_SUPPLY
      val accY = LDHelpers.SCALE * quote.feeY / LDHelpers.GENESIS_SUPPLY
      val pool = h.pool.toUTXO.addValue(erg).removeToken(lit, quote.amountOut)
        .withRegNum(6, longs(quote.feeX, quote.feeY, rent)).withRegNum(7, ErgoValue.pairOf(number(accX), number(accY)))
      val swapIn = vars(h.pool, 0, 1 -> 0).withCtxVar(64.toByte, bytes(h.contracts.pool.publicSwap.valueBytes))
      val swapped = output(accepts(user, build(ctx, Seq(source(ctx, user), swapIn), Seq(pool), user.getAddress)), 0)
      val flush = admin(swapped, h.contracts.pool.admin, 1, 2, 4 -> 2, 7 -> 0)
      val vaultIn = vars(h.vault, 1, 1 -> 1, 2 -> 0)
      val newPool = pool.subValue(quote.feeX).removeToken(lit, quote.feeY).withRegNum(6, longs(0L, 0L, rent))
      val newVault = h.vault.toUTXO.addValue(quote.feeX).addToken(Token(lit, quote.feeY)).setRegs(number(accX), number(accY))
      val flushInputs = Seq(source(ctx, user), flush, vaultIn)
      val flushed = accepts(user, build(ctx, flushInputs, Seq(newVault, newPool), user.getAddress))
      rejectsAtSigning(user, build(ctx, flushInputs, Seq(newVault.subValue(1), newPool), user.getAddress))

      val vault = output(flushed, 0)
      val feeX = (accX * LDGenesisBuilder.GENESIS_PROVISION_SHARES / LDHelpers.SCALE).toLong
      val feeY = (accY * LDGenesisBuilder.GENESIS_PROVISION_SHARES / LDHelpers.SCALE).toLong
      val claim = vars(h.provision, 0, 1 -> 1, 2 -> 3, 3 -> 3, 4 -> 0)
        .withCtxVar(64.toByte, bytes(h.contracts.provisionLogic.valueBytes))
      val claimVault = vars(vault, 0, 1 -> 2, 2 -> 1)
      val claimedVault = newVault.subValue(feeX).removeToken(lit, feeY)
      val updatedProvision = h.provision.toUTXO.withRegNum(4, number(accX)).withRegNum(5, number(accY))
      val feePayout = payout(user, h.provision.id, feeX, feeY)
      val claimInputs = Seq(source(ctx, user), claimVault, claim, h.unit)
      accepts(user, build(ctx, claimInputs, Seq(h.unit.toUTXO, claimedVault, updatedProvision, feePayout), user.getAddress))
      rejectsAtSigning(user, build(ctx, claimInputs, Seq(h.unit.toUTXO, claimedVault, updatedProvision,
        feePayout.withRegNum(4, bytes(h.pool.id.getBytes))), user.getAddress))
    }
  }

  property("Refresh takes its bounty from rent, preserving LP reserves and pending fees") {
    withCtx { ctx =>
      val h = hub(ctx)
      val height = 600000
      val original = h.pool.toUTXO.setCreationHeight(1000)
      val old = inputAt(original, ctx, 0)
      val refresh = vars(old, 5, 1 -> 0).withCtxVar(64.toByte, bytes(h.contracts.pool.refresh.valueBytes))
      val next = original.setCreationHeight(height).subValue(10000000L).withRegNum(6, longs(0L, 0L, rent - 10000000L))
      accepts(h.user, buildAt(ctx, height, Seq(refresh), Seq(next), h.user.getAddress))
      rejectsAtSigning(h.user, buildAt(ctx, height, Seq(refresh), Seq(next.withRegNum(6, longs(0L, 0L, rent))), h.user.getAddress))
      rejectsAtSigning(h.user, buildAt(ctx, height, Seq(refresh), Seq(next.setCreationHeight(height - 1000)), h.user.getAddress))

      val owner = contractOf(h.user)
      val request = inputAt(LD2Genesis.clRequest(cl, clSeed, owner, owner.sigmaBoolean.get, "CL", "Rent fixture"), ctx, 5)
      val minted = accepts(h.user, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, h.user)), clSeed,
        owner, "CL", "Rent fixture", h.user.getAddress))
      val clOld = output(minted, 1).toUTXO.setCreationHeight(1000)
      val clIn = vars(inputAt(clOld, ctx, 6), 5, 1 -> 0).withCtxVar(64.toByte, bytes(cl.pool.refresh.valueBytes))
      val renewed = clOld.setCreationHeight(height).subValue(10000000L).withRegNum(6, longs(0L, 0L, rent - 10000000L))
      accepts(h.user, buildAt(ctx, height, Seq(clIn), Seq(renewed), h.user.getAddress))
      rejectsAtSigning(h.user, buildAt(ctx, height, Seq(clIn), Seq(renewed.withRegNum(6, longs(1L, 0L, rent - 10000000L))), h.user.getAddress))
    }
  }

  property("Hub deposit, resize and redeem conserve provision units and pay the attributed owner") {
    withCtx { ctx =>
      val h = hub(ctx)
      val user = h.user
      val funding = source(ctx, user)
      val depositedShares = LDHelpers.GENESIS_SUPPLY
      val depositedPool = h.pool.toUTXO.addValue(hubSeed.realX).addToken(Token(lit, hubSeed.realY))
        .removeToken(h.contracts.provisionToken, 1L)
        .withRegNum(4, ErgoValue.of(LDHelpers.LOCKED_LP - 2L * depositedShares))
      val provision = LDGenesisBuilder.genesisProvision(h.contracts.provision, h.contracts.provisionToken, funding.id)
        .withRegNum(7, ErgoValue.of(depositedShares))
      val unit = LDGenesisBuilder.nftBox(contractOf(user), funding.id, "LP provision", "Owner unit")
      val deposit = admin(h.pool, h.contracts.pool.admin, 1, 0, 6 -> 0, 8 -> 2)
      val deposited = accepts(user, build(ctx, Seq(funding, deposit), Seq(provision, depositedPool, unit), user.getAddress))

      val p = output(deposited, 0)
      val pool = output(deposited, 1)
      val ownerUnit = output(deposited, 2)
      val removedShares = depositedShares / 10
      val removedX = hubSeed.realX / 10
      val removedY = hubSeed.realY / 10
      val smallerPool = depositedPool.subValue(removedX).removeToken(lit, removedY)
        .withRegNum(4, ErgoValue.of(LDHelpers.LOCKED_LP - 2L * depositedShares + removedShares))
      val smallerProvision = provision.withRegNum(7, ErgoValue.of(depositedShares - removedShares))
      val resize = admin(pool, h.contracts.pool.admin, 1, 3, 3 -> 0, 4 -> 2, 5 -> 3, 6 -> 0, 7 -> 2, 8 -> 3, 9 -> 4)
      val resizeProv = vars(p, 3, 1 -> 1).withCtxVar(64.toByte, bytes(h.contracts.provisionLogic.valueBytes))
      val vault = vars(h.vault, 1, 1 -> 1, 2 -> 2)
      val withdrawal = payout(user, p.id, removedX, removedY)
      val resizeInputs = Seq(resizeProv, resize, vault, ownerUnit, source(ctx, user, 21))
      val resized = accepts(user, build(ctx, resizeInputs,
        Seq(smallerProvision, smallerPool, h.vault.toUTXO, unit, withdrawal), user.getAddress))
      rejectsAtSigning(user, build(ctx, resizeInputs,
        Seq(smallerProvision, smallerPool, h.vault.toUTXO, unit, withdrawal.subValue(1)), user.getAddress))

      val exitProvision = output(resized, 0)
      val redeem = admin(output(resized, 1), h.contracts.pool.admin, 0, 1, 3 -> 0, 5 -> 2, 9 -> 1)
      val redeemProv = vars(exitProvision, 1, 1 -> 1).withCtxVar(64.toByte, bytes(h.contracts.provisionLogic.valueBytes))
      val redeemOut = payout(user, exitProvision.id, hubSeed.realX - removedX + exitProvision.value, hubSeed.realY - removedY)
      accepts(user, build(ctx, Seq(redeemProv, redeem, output(resized, 3), source(ctx, user, 22)),
        Seq(h.pool.toUTXO, redeemOut), user.getAddress, burn = Seq(Token(funding.id, 1L))))
    }
  }
}
