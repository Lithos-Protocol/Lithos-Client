package transactions.engine.execution

import akka.actor.{ActorRef, ActorSystem}
import api.LDPoolIndex
import api.LithosApiErrors._
import configs.NodeContext
import lithosdex.{LDGenesisBuilder, LDHelpers}
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Custody, LD2Genesis, LD2Routes, LD2SwapMath, LD2Swaps}
import node.MutationConversions._
import node.NodeError
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import play.api.Configuration
import play.api.libs.json._
import transactions.batching.lithosdex.{LD2ArbSource, LDBoxes}
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.{EngineFunding, FundingAllocation}
import work.lithos.mutations.{InputUTXO, Token, TxBuilder}

import javax.inject.{Inject, Named, Singleton}
import scala.util.Try

/** The opt-in V2 HTTP flows share the wallet and DEX mutation lock with V1. */
@Singleton
class LD2Execution @Inject()(node: NodeContext, index: LDPoolIndex, config: Configuration, system: ActorSystem,
                             @Named("transaction-engine") engine: ActorRef) {
  private val fee = Parameters.MinFee
  private lazy val wallet = node.getNodeWallet
  private lazy val funding = EngineFunding(engine, EngineFunding.askTimeout(config), system.dispatcher)
  private lazy val hub = LD2ArbSource.configuredHub(config, node)
  private lazy val cl = new LD2Contracts.CL(LDHelpers.getTokenY(node.getNetwork), node.getNetwork,
    Some(LD2ArbSource.protection(node.getNetwork)))

  private def nodeApi = node.getNodeApi
  private def hubContracts = hub.getOrElse(throw LithosNotFound("No LithosDex V2 hub is configured"))
  private def enabled(): Unit =
    if (!config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true))
      throw LithosNotFound("LithosDex V2 client routes are disabled")

  def pools(): JsObject = read { ctx =>
    val (positions, truncated) = index.v2Positions(ctx, cl).get
    val canonical = hub.flatMap(index.v2Hub(ctx, _).get).toVector
    Json.obj("executionHeight" -> ctx.getHeight, "truncated" -> truncated,
      "pools" -> unique(canonical ++ positions).map(view(ctx, _)))
  }

  def pool(poolId: String): JsObject = read(ctx => view(ctx, live(ctx, poolId)))

  def provision(boxId: String): JsObject = read { ctx =>
    val contracts = hubContracts
    val p = readProvision(ctx, contracts, boxId)
    val hub = live(ctx, contracts.poolNft.toString)
    val (accX, accY, supply) = hub.hubAccounting
    val (feesX, feesY) = p.feesThrough(accX, accY)
    Json.obj("provisionBoxId" -> p.box.id.toString, "ownerId" -> p.ownerId.toString, "shares" -> p.shares.toString,
      "amountX" -> (BigInt(hub.reserves.realX) * p.shares / supply).toString,
      "amountY" -> (BigInt(hub.reserves.realY) * p.shares / supply).toString,
      "accruedX" -> feesX.toString, "accruedY" -> feesY.toString, "checkpointCurrent" -> (p.x == accX && p.y == accY))
  }

  def swap(body: JsObject, send: Boolean): JsObject = {
    def run(ctx: BlockchainContext): JsObject = {
      val amount = positive(body, "amountIn")
      val input = required[String](body, "tokenIn")
      val tokenY = cl.tokenY
      val xIn = input.equalsIgnoreCase("ERG")
      require(xIn || input.equalsIgnoreCase(tokenY.toString), s"tokenIn must be ERG or $tokenY")
      val ids = optional[Vector[String]](body, "poolIds").getOrElse(Vector.empty)
      require(ids.size <= LD2Routes.MaxPools, s"Select up to ${LD2Routes.MaxPools} pools")
      val positions = if (ids.nonEmpty) unique(ids.map(live(ctx, _))) else {
        val (discovered, _) = index.v2Positions(ctx, cl).get
        val canonical = hub.flatMap(index.v2Hub(ctx, _).get).filter(_.session.head < ctx.getHeight).toVector
        def depth(p: LD2Swaps.Pool): Long = if (xIn) p.reserves.realY else p.reserves.realX
        val eligible = discovered.filter(_.session.head < ctx.getHeight)
        canonical ++ unique(eligible).sortBy(p => (-depth(p), p.input.tokens.head.id.toString))
          .take(LD2Routes.MaxPools - canonical.size)
      }
      val legs = LD2Routes.select(positions.filter(_.session.head < ctx.getHeight), amount, xIn)
        .getOrElse(throw LithosUnprocessable("The selected positions have no executable public quote"))
      val output = LD2Routes.total(legs).toLong
      val quoted = Json.obj("amountIn" -> amount.toString, "amountOut" -> output.toString,
        "tokenIn" -> (if (xIn) "ERG" else tokenY.toString), "tokenOut" -> (if (xIn) tokenY.toString else "ERG"),
        "legs" -> legs.map(l => Json.obj("poolId" -> l.pool.input.tokens.head.id.toString,
          "poolBoxId" -> l.pool.input.id.toString, "amountIn" -> l.in.toString, "amountOut" -> l.out.toString)))
      if (!send) quoted
      else {
        val expectedBoxes = required[Vector[String]](body, "expectedPoolBoxIds")
        require(expectedBoxes.size <= LD2Routes.MaxPools, "The V2 route contains too many expected boxes")
        val expected = expectedBoxes.map(id(_).toString)
        val actual = legs.map(_.pool.input.id.toString)
        if (expected != actual) throw LithosStateChanged("The V2 route changed. Refresh the quote and retry")
        if (output < positive(body, "minOutput")) throw LithosUnprocessable("The V2 quote is below minOutput")
        val plan = LD2Custody.Plan(if (xIn) Math.addExact(amount, 2L * fee) else fee + math.max(fee - output, 0L),
          if (xIn) Seq.empty else Seq(Token(tokenY, amount)),
          inputs => LD2Routes.build(ctx, legs, xIn, inputs, wallet.p2pk))
        quoted ++ submit(plan, "swap")
      }
    }
    if (send) mutate("swap")(run) else read(run)
  }

  def hubOperation(operation: String, body: JsObject): JsObject = mutate(operation) { ctx =>
    val contracts = hubContracts
    val change = wallet.p2pk
    def pool = {
      val p = live(ctx, contracts.poolNft.toString)
      checkBox(p.input, body, "expectedPoolBoxId")
      idle(ctx, p)
      p
    }
    def vault = index.v2Vault(ctx, contracts).get.getOrElse(throw LithosUnavailable("The authenticated V2 vault is unavailable"))
    def provision = readProvision(ctx, contracts, required[String](body, "provisionBoxId"))
    val plan = operation match {
      case "deposit" => LD2Custody.deposit(ctx, contracts, pool, positive(body, "shares"), change)
      case "resize" => LD2Custody.resize(ctx, contracts, pool, vault, provision, positive(body, "shares"), change)
      case "claim" => LD2Custody.claim(ctx, contracts, vault, provision, change)
      case "redeem" => LD2Custody.redeem(ctx, contracts, pool, provision, change)
      case "flush" => LD2Custody.flush(ctx, contracts, pool, vault, change)
      case "refresh" => LD2Custody.refresh(ctx, contracts.pool, pool, LDHelpers.MIN_RENT, change)
      case _ => throw LithosNotFound(s"Unknown V2 hub operation $operation")
    }
    val outputs = operation match {
      case "deposit" => Vector("poolBoxId", "provisionBoxId", "ownerBoxId")
      case "resize" => Vector("poolBoxId", "ownerBoxId", "provisionBoxId", "vaultBoxId")
      case "claim" => Vector("ownerBoxId", "vaultBoxId", "provisionBoxId")
      case _ => Vector.empty
    }
    submit(plan, s"hub-$operation", outputs)
  }

  def positionOperation(positionId: String, operation: String, body: JsObject): JsObject = mutate(operation) { ctx =>
    val p = livePosition(ctx, id(positionId))
    checkBox(p.input, body, "expectedPoolBoxId")
    idle(ctx, p)
    val change = wallet.p2pk
    val plan = operation match {
      case "resize" => LD2Custody.resizePosition(ctx, cl, p, big(body, "virtualX"), change)
      case "configure" => LD2Custody.reconfigurePosition(ctx, cl, p, big(body, "virtualX"), big(body, "virtualY"),
        required[Vector[String]](body, "fees").map(rawLong(_, "fees")), change)
      case "sweep" => LD2Custody.sweepPosition(ctx, cl, p, change)
      case "exit" => LD2Custody.exitPosition(ctx, cl, p, change)
      case "refresh" => LD2Custody.refresh(ctx, cl.pool, p, p.policy(5), change)
      case _ => throw LithosNotFound(s"Unknown V2 position operation $operation")
    }
    submit(plan, s"position-$operation")
  }

  def fundMint(body: JsObject): JsObject = mutate("fund mint") { ctx =>
    val seed = LD2Genesis.CLSeed(LD2SwapMath.Reserves(nonnegative(body, "realX"), nonnegative(body, "realY"),
      big(body, "virtualX"), big(body, "virtualY")), positive(body, "rentBuffer"),
      required[Vector[String]](body, "policy").map(rawLong(_, "policy")))
    val desc = required[String](body, "description")
    val name = required[String](body, "name")
    val owner = wallet.contract
    val request = LD2Genesis.clRequest(cl, seed, owner, owner.sigmaBoolean.get, name, desc)
    val plan = LD2Custody.Plan(Math.addExact(request.value, fee), request.tokens, inputs =>
      TxBuilder(ctx).setInputs(inputs: _*).setOutputs(request).buildTx(fee, wallet.p2pk))
    submit(plan, "fund-mint", outputNames = Vector("requestBoxId"))
  }

  def finishMint(requestId: String, refund: Boolean): JsObject = mutate(if (refund) "refund mint" else "mint") { ctx =>
    val boxId = id(requestId).toString
    if (nodeApi.unconfirmedInputByBoxId(boxId).get.nonEmpty)
      throw LithosStateChanged("The V2 mint request already has an unconfirmed spend")
    val box = nodeApi.indexedBoxById(boxId).get.filterNot(_.isSpent).map(_.box)
      .orElse(nodeApi.unconfirmedOutputByBoxId(boxId).get)
      .map(_.toInputUTXO(ctx)).filter(_.contract == cl.mint)
      .getOrElse(throw LithosNotFound(s"No live V2 mint request $boxId"))
    val terms = LD2Genesis.clTerms(cl, box)
    val plan = if (refund) {
      require(wallet.signableTrees(terms.owner.ergoTreeHex), "The mint request does not belong to this wallet")
      LD2Custody.Plan(fee, Seq.empty, inputs => TxBuilder(ctx)
        .setInputs((box.withCtxVar(0, ErgoValue.of(1.toByte)) +: inputs): _*)
        .setOutputs(work.lithos.mutations.UTXO(terms.owner, box.value, box.tokens)).buildTx(fee, wallet.p2pk))
    } else {
      val ownerCost = LDGenesisBuilder.nftBox(terms.owner, box.id, terms.name, terms.description).value
      LD2Custody.Plan(Math.addExact(ownerCost, fee), Seq.empty, inputs =>
        LD2Genesis.clMint(ctx, cl, box, inputs, terms.seed, terms.owner, terms.name, terms.description, wallet.p2pk))
    }
    if (refund) submit(plan, "refund-mint")
    else submit(plan, "mint", Vector("ownerBoxId", "poolBoxId")) ++ Json.obj("positionId" -> boxId)
  }

  def maintain(minPendingX: Option[Long], minPendingY: Option[Long], refresh: Boolean): Option[JsObject] =
    // A daily refresh can wait for a flush that starts at the same time.
    mutate("maintenance", waitMs = if (refresh) 15000L else 0L) { ctx =>
      val canonical = hub.flatMap(h => index.v2Hub(ctx, h).get.map(h -> _))
      val flush = canonical.filter { case (_, p) =>
        p.session.head < ctx.getHeight && (minPendingX.exists(p.balances(0) >= _) || minPendingY.exists(p.balances(1) >= _))
      }
      flush.map { case (h, p) =>
        val vault = index.v2Vault(ctx, h).get.getOrElse(throw LithosUnavailable("The V2 vault moved during maintenance"))
        submit(LD2Custody.flush(ctx, h, p, vault, wallet.p2pk), "scheduled-flush")
      }.orElse {
        if (!refresh) None
        else {
          val hubPool = canonical.toVector.map { case (h, p) => (p, h.pool, LDHelpers.MIN_RENT) }
          val positions = index.v2Positions(ctx, cl).get._1.map(p => (p, cl.pool, p.policy(5)))
          (hubPool ++ positions).filter { case (p, _, floor) =>
            p.session.head < ctx.getHeight && p.balances(2) - floor >= fee + work.lithos.mutations.UTXO.MIN_CHANGE &&
              ctx.getHeight.toLong - p.input.input.getCreationHeight > LD2Custody.RefreshAge
          }.sortBy(_._1.input.input.getCreationHeight).headOption.map { case (p, scripts, floor) =>
            submit(LD2Custody.refresh(ctx, scripts, p, floor, wallet.p2pk), "scheduled-refresh")
          }
        }
      }
    }

  private def live(ctx: BlockchainContext, poolId: String): LD2Swaps.Pool = {
    val pool = id(poolId)
    hub.filter(_.poolNft == pool).fold(livePosition(ctx, pool))(h => index.v2Hub(ctx, h).get
      .getOrElse(throw LithosNotFound(s"No authenticated V2 hub $pool")))
  }

  private def livePosition(ctx: BlockchainContext, pool: ErgoId): LD2Swaps.Pool =
    index.v2Position(ctx, pool, cl).get.getOrElse(throw LithosNotFound(s"No authenticated V2 position $pool"))

  private def readProvision(ctx: BlockchainContext, contracts: LD2Contracts.Hub, rawId: String): LD2Custody.Provision = {
    val boxId = id(rawId).toString
    val p = LDBoxes.provisionById(ctx, nodeApi, boxId, contracts.provision.ergoTreeHex, contracts.provisionToken.toString)
    LD2Custody.provision(p.box, contracts)
  }

  private def idle(ctx: BlockchainContext, pool: LD2Swaps.Pool): Unit =
    if (pool.session.head >= ctx.getHeight) throw LithosUnprocessable("The V2 position has a protected session at this height")

  private def checkBox(in: InputUTXO, body: JsObject, name: String): Unit =
    if (id(required[String](body, name)) != in.id)
      throw LithosStateChanged("The V2 pool changed. Refresh its state and retry", poolBoxId = Some(in.id.toString))

  private def submit(plan: LD2Custody.Plan, operation: String, outputNames: Vector[String] = Vector.empty): JsObject = {
    var allocations = Vector.empty[FundingAllocation]
    val signed = try {
      plan.owner.foreach(owner => allocations :+= funding.reserve(0L, Seq(Token(owner, 1L))))
      if (plan.erg > 0L || plan.tokens.nonEmpty)
        allocations :+= funding.reserve(plan.erg, plan.tokens)
      wallet.sign(plan.build(allocations.flatMap(_.inputs)))
    } catch {
      case scala.util.control.NonFatal(ex) =>
        allocations.foreach(_.release())
        throw ex
    }
    val result = new EngineBroadcast(engine, nodeApi).send(signed, allocations, s"dex-v2:$operation", () => true)
    val outputs = outputNames.zipWithIndex.map { case (name, i) =>
      name -> JsString(signed.getOutputsToSpend.get(i).getId.toString)
    }
    Json.obj("txId" -> result.txId, "outcome" -> result.outcome, "reason" -> result.reason) ++ JsObject(outputs)
  }

  private def read[A](run: BlockchainContext => A): A = {
    enabled()
    try node.getClient.execute(parent => run(LD2CandidateContext.upcoming(parent, wallet.p2pk.getPublicKeyGE)))
    catch { case ex: NodeError => throw LithosUnavailable(ex.getMessage) }
  }

  private def mutate[A](operation: String, waitMs: Long = 15000L)(run: BlockchainContext => A): A =
    DexAPIExecution.mutating(s"this V2 $operation", waitMs)(read(run))

  private def unique(pools: Vector[LD2Swaps.Pool]): Vector[LD2Swaps.Pool] =
    pools.groupBy(_.input.tokens.head.id.toString).toVector.sortBy(_._1).map(_._2.head)

  private def view(ctx: BlockchainContext, p: LD2Swaps.Pool): JsObject =
    Json.obj("poolId" -> p.input.tokens.head.id.toString, "poolBoxId" -> p.input.id.toString,
      "kind" -> (if (p.input.tokens.head.amount == 2L) "CL" else "hub"),
      "realX" -> p.reserves.realX.toString, "realY" -> p.reserves.realY.toString,
      "virtualX" -> p.reserves.virtualX.toString, "virtualY" -> p.reserves.virtualY.toString,
      "pendingX" -> p.balances(0).toString, "pendingY" -> p.balances(1).toString, "rentBuffer" -> p.balances(2).toString,
      "tokenY" -> p.tokenY.toString, "policy" -> p.policy.map(_.toString), "publicReady" -> (p.session.head < ctx.getHeight),
      "creationHeight" -> p.input.input.getCreationHeight)

  private def id(value: String): ErgoId = {
    require(value.matches("[0-9a-fA-F]{64}"), "Expected a 32-byte hexadecimal ID")
    ErgoId.create(value)
  }

  private def required[A: Reads](body: JsObject, key: String): A =
    (body \ key).asOpt[A].getOrElse(throw LithosBadRequest(s"Missing or invalid $key"))

  private def optional[A: Reads](body: JsObject, key: String): Option[A] =
    body.value.get(key).map(_ => required[A](body, key))

  private def rawLong(value: String, key: String): Long =
    Try(value.toLong).getOrElse(throw LithosBadRequest(s"$key must fit a signed 64-bit raw amount"))

  private def nonnegative(body: JsObject, key: String): Long = {
    val n = rawLong(required[String](body, key), key)
    require(n >= 0L, s"$key must be nonnegative")
    n
  }

  private def positive(body: JsObject, key: String): Long = {
    val n = nonnegative(body, key)
    require(n > 0L, s"$key must be positive")
    n
  }

  private def big(body: JsObject, key: String): BigInt = {
    val raw = required[String](body, key)
    require(raw.length <= 40 && raw.forall(_.isDigit), s"Invalid $key")
    BigInt(raw)
  }
}
