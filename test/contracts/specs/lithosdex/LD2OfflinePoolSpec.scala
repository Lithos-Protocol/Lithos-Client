package contracts.specs.lithosdex

import contracts.specs.harness.ContractSpecBase
import com.google.gson.{JsonArray, JsonParser}
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Custody, LD2Genesis, LD2Orders, LD2Routes, LD2Swaps}
import lithosdex.v2.LD2SwapMath.Reserves
import lithosdex.{LDGenesisBuilder, LDHelpers}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.collection.JavaConverters._
import scala.io.Source

class LD2OfflinePoolSpec extends AnyPropSpec with ContractSpecBase {
  private val lit = LithosDexSpecBase.tokenY
  private val erg = Parameters.OneErg
  private val rent = 2L * erg
  private val clPolicy = Seq(9925L, 9970L, 15L, 7500L, 6000L, 50000000L)
  private val hubPolicy = Seq(9955L, 9955L, 15L, 150L, 7500L, 6000L, 0L, 200L, 500L)
  private val hubSeed = LD2Genesis.HubSeed(100L * erg, 200L * erg, rent, hubPolicy)
  private val clSeed = LD2Genesis.CLSeed(Reserves(10L * erg, 20L * erg, 30L * erg, 60L * erg), rent, clPolicy)

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def longs(value: Long*) = ErgoValue.of(Colls.fromArray(value.toArray), scalaLongType)
  private def number(value: BigInt) = ErgoValue.of(value.bigInteger)
  private def output(tx: SignedTransaction, index: Int): InputUTXO = InputUTXO(tx.getOutputsToSpend.get(index))

  private def source(ctx: BlockchainContext, key: ErgoProver, index: Int = 20): InputUTXO =
    inputAt(UTXO(contractOf(key), 200L * erg, Seq(Token(lit, 500L * erg))), ctx, index)

  private def withRefreshHeight[A](run: BlockchainContext => A): A = {
    def json(name: String) = {
      val resource = Source.fromResource(s"mockwebserver/node_responses/$name")
      try new JsonParser().parse(resource.mkString) finally resource.close()
    }
    val info = json("response_NodeInfo_v6.json").getAsJsonObject
    val tip = info.get("fullHeight").getAsInt
    val refreshHeight = tip + LD2Custody.RefreshAge
    val headers = new JsonArray
    json("response_LastHeaders_v6.json").getAsJsonArray.iterator().asScala.map(_.getAsJsonObject)
      .filter(_.get("height").getAsInt <= tip).foreach { header =>
      if (header.get("height").getAsInt == tip) header.addProperty("height", Int.box(refreshHeight))
      headers.add(header)
    }
    info.addProperty("fullHeight", Int.box(refreshHeight))
    info.addProperty("headersHeight", Int.box(refreshHeight))
    new FileMockedErgoClient(Seq(info.toString, headers.toString).asJava, Seq.empty[String].asJava, true).execute(run(_))
  }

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

      val refundScript = contractOf(sponsor)
      val rawMetadata = ErgoValue.pairOf(bytes(Array(0xff.toByte)), bytes(Array(0xfe.toByte)))
      val distinctRefund = LD2Genesis.clRequest(cl, clSeed, tree, refundScript.sigmaBoolean.get, "CL", "Refund fixture")
        .withRegNum(8, rawMetadata)
      val distinctRequest = inputAt(distinctRefund, ctx, 2)
      LD2Genesis.clRefundContract(cl, distinctRequest) shouldBe refundScript
      val distinctCancel = build(ctx, Seq(vars(distinctRequest, 1)),
        Seq(UTXO(refundScript, distinctRequest.value - Parameters.MinFee, distinctRequest.tokens)), sponsor.getAddress)
      accepts(sponsor, distinctCancel)
      rejectsAtSigning(owner, distinctCancel)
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

  property("A CL customer order signs against the CL register layout and recovers its full public-fallback bid") {
    withCtx { ctx =>
      val trader = miner(ctx)
      val sponsor = proverWith(ctx, otherSecret)
      val recipient = contractOf(trader)
      val request = inputAt(LD2Genesis.clRequest(cl, clSeed, recipient, recipient.sigmaBoolean.get,
        "CL", "Order fixture"), ctx, 0)
      val mint = LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, sponsor)), clSeed,
        recipient, "CL", "Order fixture", sponsor.getAddress)
      val position = output(accepts(sponsor, mint), 1)
      val pool = LD2Swaps.position(position, cl, request.id).get
      val orderScript = LD2Orders.contract(ctx.getNetworkType, lit, concentrated = true)
      val fee = Parameters.MinFee
      val terms = LD2Orders.Terms(sellsErg = true, erg, 1L, fee, 9L * fee,
        openerOnly = false, ctx.getHeight, ctx.getHeight + 3)
      val orderInput = inputAt(LD2Orders.fund(orderScript, pool, recipient, terms), ctx, 2)
      val order = LD2Orders.parse(orderInput, orderScript, lit).get
      val fallback = LD2Orders.fill(ctx, pool, Vector(order), contractOf(sponsor), sponsor.getAddress,
        Seq.empty, None, None, Seq.empty).get
      val payout = output(accepts(sponsor, fallback), 1)
      payout.value shouldBe 10L * fee
      payout.tokens shouldBe Seq(Token(lit, pool.quote(erg, xIn = true).get.amountOut))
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

  property("Wallet hub builders sign deposit, swap, flush, claim, resize, and redeem in sequence") {
    withCtx { ctx =>
      val h = hub(ctx)
      val owner = h.user
      val change = owner.getAddress
      def pool(box: InputUTXO) = LD2Swaps.hub(box, h.contracts).get
      def p(box: InputUTXO) = LD2Custody.provision(box, h.contracts)
      def sign(plan: LD2Custody.Plan, at: Int, unit: Option[InputUTXO] = None): SignedTransaction =
        accepts(owner, plan.build(source(ctx, owner, at) +: unit.toSeq))

      val deposit = sign(LD2Custody.deposit(ctx, h.contracts, pool(h.pool), LDHelpers.GENESIS_SUPPLY / 100, change), 20)
      val deposited = pool(output(deposit, 0))
      val provision = p(output(deposit, 1))
      val ownerUnit = output(deposit, 2)
      val said = LD2Routes.select(Vector(deposited), erg, xIn = true).get
      val swap = accepts(owner, LD2Routes.build(ctx, said, xIn = true, Seq(source(ctx, owner, 21)), change))
      val traded = pool(output(swap, 0))
      val flushed = sign(LD2Custody.flush(ctx, h.contracts, traded, h.vault, change), 22)
      val claim = sign(LD2Custody.claim(ctx, h.contracts, output(flushed, 1), provision, change), 23, Some(ownerUnit))
      val claimed = p(output(claim, 2))
      val resized = sign(LD2Custody.resize(ctx, h.contracts, pool(output(flushed, 0)), output(claim, 1),
        claimed, claimed.shares / 2L, change), 24, Some(output(claim, 0)))
      val redeem = sign(LD2Custody.redeem(ctx, h.contracts, pool(output(resized, 0)), p(output(resized, 2)), change),
        25, Some(output(resized, 1)))
      redeem.getOutputsToSpend.asScala.flatMap(_.getTokens.asScala).map(_.getId) should not contain provision.ownerId
      pool(output(redeem, 0)).hubAccounting._3 shouldBe LDHelpers.GENESIS_SUPPLY
    }
  }

  property("The public wallet signer can spend a pool left Active in the latest block once the next one starts") {
    withCtx { parent =>
      val h = hub(parent)
      val owner = h.user
      val change = owner.getAddress
      val active = h.pool.toUTXO.withRegNum(8, ErgoValue.pairOf(
        longs(parent.getHeight.toLong, 1L, 0L), bytes(contractOf(owner).hashedPropBytes)))
      val pool = LD2Swaps.hub(inputAt(active, parent, 12), h.contracts).get
      pool.publicSwap(parent.getHeight, erg, xIn = true, 1L, 0).isFailure shouldBe true
      val child = LD2CandidateContext.upcoming(parent, change.getPublicKeyGE)
      val signed = accepts(owner, LD2Swaps.direct(child, pool, erg, xIn = true, 1L, Seq(source(parent, owner)),
        change, change).get)
      signed.getOutputsToSpend.asScala.map(_.getCreationHeight).toSet shouldBe Set(parent.getHeight + 1)
    }
  }

  property("Wallet CL builders recover mint terms, split a swap, and sign owner operations and a refresh") {
    withRefreshHeight { ctx =>
      val h = hub(ctx)
      val owner = h.user
      val change = owner.getAddress
      val tree = contractOf(owner)
      val request = inputAt(LD2Genesis.clRequest(cl, clSeed, tree, tree.sigmaBoolean.get,
        "CL fixture", "Initial band"), ctx, 5)
      val terms = LD2Genesis.clTerms(cl, request)
      terms.seed shouldBe clSeed
      terms.owner shouldBe tree
      val mint = accepts(owner, LD2Genesis.clMint(ctx, cl, request, Seq(source(ctx, owner, 21)),
        terms.seed, terms.owner, terms.name, terms.description, change))
      def pool(box: InputUTXO) = LD2Swaps.position(box, cl, request.id).get
      def sign(plan: LD2Custody.Plan, at: Int, unit: InputUTXO): SignedTransaction =
        accepts(owner, plan.build(Seq(source(ctx, owner, at), unit)))

      val configured = sign(LD2Custody.reconfigurePosition(ctx, cl, pool(output(mint, 1)),
        clSeed.reserves.virtualX, clSeed.reserves.virtualY, clPolicy.take(5).toVector, change), 22, output(mint, 0))
      val grown = sign(LD2Custody.resizePosition(ctx, cl, pool(output(configured, 1)), 60L * erg, change),
        23, output(configured, 0))
      val a = pool(output(grown, 1))
      val b = LD2Swaps.hub(h.pool, h.contracts).get
      val route = LD2Routes.select(Vector(a, b), 10L * erg, xIn = true).get
      route.map(_.pool.input.id).toSet shouldBe Set(a.input.id, b.input.id)
      val swap = accepts(owner, LD2Routes.build(ctx, route, xIn = true, Seq(source(ctx, owner, 24)), change))
      val swapped = output(swap, route.indexWhere(_.pool.input.id == a.input.id))
      val swept = sign(LD2Custody.sweepPosition(ctx, cl, pool(swapped), change), 25, output(grown, 0))
      val old = inputAt(output(swept, 1).toUTXO.setCreationHeight(1), ctx, 6)
      val renewed = LD2Custody.refresh(ctx, cl.pool, pool(old), clPolicy.last, change)
      renewed.erg shouldBe 0L
      val refreshed = accepts(owner, renewed.build(Seq.empty))
      pool(output(refreshed, 0)).reserves shouldBe pool(old).reserves
      val exited = sign(LD2Custody.exitPosition(ctx, cl, pool(output(refreshed, 0)), change), 26, output(swept, 0))
      exited.getOutputsToSpend.asScala.flatMap(_.getTokens.asScala).map(_.getId) should not contain request.id
    }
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

  property("A manual refresh leaves a sub-minimum bounty remainder in the rent buffer") {
    val (deployment, poolBox) = withCtx { ctx =>
      val h = hub(ctx)
      h.contracts -> h.pool.toUTXO
    }
    withRefreshHeight { ctx =>
      val owner = miner(ctx)
      val smallRent = LDHelpers.MIN_RENT + Parameters.MinFee + 1L
      val old = inputAt(poolBox.subValue(rent - smallRent).withRegNum(6, longs(0L, 0L, smallRent))
        .setCreationHeight(ctx.getHeight - LD2Custody.RefreshAge - 1), ctx, 0)
      val pool = LD2Swaps.hub(old, deployment).get
      val plan = LD2Custody.refresh(ctx, deployment.pool, pool, LDHelpers.MIN_RENT, owner.getAddress)
      plan.erg shouldBe 0L
      val signed = accepts(owner, plan.build(Seq.empty))
      signed.getOutputsToSpend.size shouldBe 2
      output(signed, 0).value shouldBe old.value - Parameters.MinFee
      output(signed, 0).parseCollReg[Long](2).toVector shouldBe Vector(0L, 0L, LDHelpers.MIN_RENT + 1L)
    }
  }

  property("A V2 hub provision can be renewed without its owner after three years") {
    withCtx { ctx =>
      val h = hub(ctx)
      val sponsor = proverWith(ctx, otherSecret)
      val createdAt = 1000
      val provision = h.provision.toUTXO.setCreationHeight(createdAt)
      val spend = vars(inputAt(provision, ctx, 7), 2, 1 -> 0)
        .withCtxVar(64.toByte, bytes(h.contracts.provisionLogic.valueBytes))
      val funding = source(ctx, sponsor, 27)
      val boundary = createdAt + 788400
      def renew(height: Int): UnsignedTransaction =
        buildAt(ctx, height, Seq(spend, funding), Seq(provision.setCreationHeight(height)), sponsor.getAddress)

      rejectsAtSigning(sponsor, renew(createdAt + 525601))
      rejectsAtSigning(sponsor, renew(boundary))
      val renewed = output(accepts(sponsor, renew(boundary + 1)), 0)
      renewed.registers shouldBe h.provision.registers
      renewed.tokens shouldBe h.provision.tokens
      renewed.value shouldBe h.provision.value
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
