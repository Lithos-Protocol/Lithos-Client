package transactions.engine.execution

import akka.actor.{ActorRef, ActorSystem}
import api.LDPoolIndex
import api.LithosApiErrors._
import configs.NodeContext
import lithosdex.v2._
import lithosdex.{LDGenesisBuilder, LDHelpers}
import node.MutationConversions._
import node.NodeError
import node.model.{MempoolOptions, Paging, SortDirection}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import play.api.Configuration
import play.api.libs.json._
import transactions.batching.lithosdex.{LD2ArbSource, LDBoxes}
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.{EngineFunding, FundingAllocation}
import work.lithos.mutations.{InputUTXO, Token, TxBuilder, UTXO}

import javax.inject.{Inject, Named, Singleton}
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Execution layer backing the opt-in `/dex/v2` HTTP routes and scheduled V2 maintenance passes
 * under [[LD2Scripts]].
 *
 * Shares the wallet reservation actor (`transaction-engine`) and DEX mutation serialization lock
 * (`DexAPIExecution.mutating`) with V1 routes. All reads and writes evaluate against the upcoming
 * block height (`parentHeight + 1`) via [[LD2CandidateContext.upcoming]].
 */
@Singleton
class LD2Execution @Inject()(node: NodeContext,
                             index: LDPoolIndex,
                             config: Configuration,
                             system: ActorSystem,
                             @Named("transaction-engine") engine: ActorRef) {

  private val minerFee: Long = Parameters.MinFee
  // Order defaults: a public executor's fee, the drop bound, and the margin a quoted LIT fee keeps
  // over the tier's least value, so it still clears if LIT falls before the order settles.
  private val DefaultPublicExecFeeErg: Long = 3000000L
  private val DefaultMaxDropBps: Long       = 200L
  private val LitFeeCushionBps: Long        = 400L
  private val MaxProvisionRenewalReads: Int = 32

  private lazy val wallet    = node.getNodeWallet
  private lazy val funding   = EngineFunding(engine, EngineFunding.askTimeout(config), system.dispatcher)
  private lazy val scriptsOpt: Option[LD2Scripts.Compiled] = LD2ArbSource.configuredScripts(config, node.getNetwork)
  private lazy val hubIdsOpt: Option[LD2Scripts.FullRangeIds] = LD2ArbSource.configuredHubIds(config, node.getNetwork)
  private lazy val listV1Hub: Boolean = config.getOptional[Boolean]("lithosdex-v2.settlement.listV1Hub").contains(true)

  private def nodeApi = node.getNodeApi

  private def requireScripts: LD2Scripts.Compiled =
    scriptsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 settlement deployment is configured"))

  private def requireHubIds: LD2Scripts.FullRangeIds =
    hubIdsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 hub is configured"))

  private def requireClientEnabled(): Unit =
    if (!config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
      throw LithosNotFound("LithosDex V2 client routes are disabled")
    }

  // ── Discovery & read endpoints ─────────────────────────────────────────────────────────────────

  /**
   * `GET /dex/v2/pools`: list the authenticated V2 hub (if configured), genesis-proven full-range
   * pools such as LIT/X, and bounded CL positions.
   */
  def pools(): JsObject = withUpcomingContext { ctx =>
    val scripts                           = requireScripts
    val (discoveredFullRange, frTruncated) = index.v2FullRanges(ctx, scripts).get
    val (discoveredPositions, truncated)  = index.v2Positions(ctx, scripts).get
    val canonicalHub                      = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val allUniquePools                    = deduplicateByPoolId(canonicalHub ++ discoveredFullRange ++ discoveredPositions)

    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "truncated"       -> (truncated || frTruncated),
      "pools"           -> allUniquePools.map(serializePoolView)
    )
  }

  /** `GET /dex/v2/pools/:poolId`: fetch one authenticated V2 full-range pool or CL position by identity token ID. */
  def pool(poolId: String): JsObject = withUpcomingContext { ctx =>
    serializePoolView(fetchAuthenticatedPool(ctx, requireScripts, poolId))
  }

  /** `GET /dex/v2/hub/provisions/:boxId`: read a V2 hub provision's shares, principal, and accrued fees. */
  def provision(boxId: String): JsObject = withUpcomingContext { ctx =>
    val scripts                  = requireScripts
    val ids                      = requireHubIds
    val prov                     = fetchAuthenticatedProvision(ctx, scripts, ids, boxId)
    val liveHub                  = fetchAuthenticatedPool(ctx, scripts, ids.poolNft.toString)
    val (accX, accY, supply)     = liveHub.hubAccounting
    val (accruedX, accruedY)     = prov.feesThrough(accX, accY)

    Json.obj(
      "provisionBoxId"    -> prov.box.id.toString,
      "ownerId"           -> prov.ownerId.toString,
      "shares"            -> prov.shares.toString,
      "amountX"           -> (BigInt(liveHub.reserves.realX) * prov.shares / supply).toString,
      "amountY"           -> (BigInt(liveHub.reserves.realY) * prov.shares / supply).toString,
      "accruedX"          -> accruedX.toString,
      "accruedY"          -> accruedY.toString,
      "checkpointCurrent" -> (prov.x == accX && prov.y == accY)
    )
  }

  // ── Public swap quoting & atomic execution ─────────────────────────────────────────────────────

  /** `POST /dex/v2/swap/check` (`send = false`) and `POST /dex/v2/swap` (`send = true`). */
  def swap(body: JsObject, send: Boolean): JsObject = {
    def runSwap(ctx: BlockchainContext): JsObject = {
      val scripts          = requireScripts
      val amountIn         = requirePositiveLong(body, "amountIn")
      val tokenInOpt       = parseAssetOpt(requireField[String](body, "tokenIn"))
      val defaultLit       = scripts.protocol.litId
      val tokenOutOpt      = optionalField[String](body, "tokenOut").map(parseAssetOpt)
        .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
      require(tokenInOpt != tokenOutOpt, "tokenIn and tokenOut must differ")

      val requestedPoolIds = optionalField[Vector[String]](body, "poolIds").getOrElse(Vector.empty)
      require(requestedPoolIds.size <= LD2Routes.MaxPools, s"Select up to ${LD2Routes.MaxPools} pools")

      def matchesPair(pool: LD2Swaps.Pool): Boolean =
        (pool.tokenX == tokenInOpt && Some(pool.tokenY) == tokenOutOpt) ||
        (Some(pool.tokenY) == tokenInOpt && pool.tokenX == tokenOutOpt)

      val candidatePools =
        if (requestedPoolIds.nonEmpty) {
          deduplicateByPoolId(requestedPoolIds.map(fetchAuthenticatedPool(ctx, scripts, _))).filter(matchesPair)
        } else {
          val (discoveredPositions, _) = index.v2Positions(ctx, scripts).get
          val (discoveredFullRange, _) = index.v2FullRanges(ctx, scripts).get
          val canonicalHub = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).filter(matchesPair).toVector
          val hubIds = canonicalHub.map(_.id).toSet
          val matchingOthers = deduplicateByPoolId((discoveredFullRange ++ discoveredPositions)
            .filter(p => matchesPair(p) && !hubIds(p.id)))
            .sortBy(p => (-(if (p.tokenX == tokenInOpt) p.reserves.realY else p.reserves.realX), p.id.toString))
            .take(LD2Routes.MaxPools - canonicalHub.size)
          canonicalHub ++ matchingOthers
        }

      require(candidatePools.nonEmpty, "No authenticated V2 pools match the requested pair")
      val refX = candidatePools.head.tokenX
      val refY = candidatePools.head.tokenY
      val alignedPools = candidatePools.filter(p => p.tokenX == refX && p.tokenY == refY)
      val xIn = refX == tokenInOpt

      val selectedLegs = LD2Routes.select(alignedPools, amountIn, xIn)
        .getOrElse(throw LithosUnprocessable("The selected positions have no executable public quote"))
      val totalOutput = LD2Routes.total(selectedLegs).toLong

      val quoteJson = Json.obj(
        "amountIn"  -> amountIn.toString,
        "amountOut" -> totalOutput.toString,
        "tokenIn"   -> formatAsset(tokenInOpt),
        "tokenOut"  -> formatAsset(tokenOutOpt),
        "legs"      -> selectedLegs.map { leg =>
          Json.obj(
            "poolId"    -> leg.pool.id.toString,
            "poolBoxId" -> leg.pool.input.id.toString,
            "amountIn"  -> leg.in.toString,
            "amountOut" -> leg.out.toString
          )
        }
      )

      if (!send) {
        quoteJson
      } else {
        val expectedBoxIdsRaw = requireField[Vector[String]](body, "expectedPoolBoxIds")
        require(expectedBoxIdsRaw.size <= LD2Routes.MaxPools, "The V2 route contains too many expected boxes")

        val expectedBoxIds = expectedBoxIdsRaw.map(parseHexId(_).toString)
        val actualBoxIds   = selectedLegs.map(_.pool.input.id.toString)
        if (expectedBoxIds != actualBoxIds) {
          throw LithosStateChanged("The V2 route changed. Refresh the quote and retry")
        }

        if (totalOutput < requirePositiveLong(body, "minOutput")) {
          throw LithosUnprocessable("The V2 quote is below minOutput")
        }

        val gate = loadPublicGate(ctx, scripts)
        val requiredErg = tokenInOpt match {
          case None => Math.addExact(amountIn, 2L * minerFee)
          case Some(_) =>
            if (tokenOutOpt.isEmpty) minerFee + math.max(minerFee - totalOutput, 0L)
            else 2L * minerFee
        }
        val requiredTokens = tokenInOpt.map(Token(_, amountIn)).toSeq
        val swapPlan = LD2Custody.Plan(
          erg = requiredErg,
          tokens = requiredTokens,
          build = fundingInputs => LD2Routes.build(
            ctx, selectedLegs, xIn, fundingInputs, gate, wallet.p2pk
          )
        )

        quoteJson ++ reserveSignAndBroadcast(swapPlan, "swap")
      }
    }

    if (send) withMutationLock("swap")(runSwap) else withUpcomingContext(runSwap)
  }

  // ── Customer orders ──────────────────────────────────────────────────────────────────────────

  /** Fund a wallet-owned `LD2_Order` naming one or more venues on the pair. */
  def placeOrder(body: JsObject): JsObject = withMutationLock("place order") { ctx =>
    val scripts    = requireScripts
    val defaultLit = scripts.protocol.litId
    val tokenInOpt = parseAssetOpt(requireField[String](body, "tokenIn"))
    val tokenOutOpt = optionalField[String](body, "tokenOut").map(parseAssetOpt)
      .getOrElse(if (tokenInOpt.isEmpty) Some(defaultLit) else None)
    val venues     = optionalField[Vector[String]](body, "venues")
      .orElse(optionalField[String](body, "poolId").map(Vector(_)))
      .map(_.map(parseHexId))
      .getOrElse(defaultVenues(ctx, scripts, tokenInOpt, tokenOutOpt))
    // A protected order fills only in a Lithos block's settlement unless it names a fallback height;
    // a normal one is public from the current height and never settles.
    val isProtected    = optionalField[Boolean](body, "protected").getOrElse(false)
    val fallbackHeight = optionalField[Int](body, "publicFallbackHeight")
      .getOrElse(if (isProtected) 0 else ctx.getHeight)
    // A protected order pays one of two Lithos fee tiers: ERG only, or less ERG plus LIT worth at
    // least the tier's value at the listed ERG/LIT midpoint.
    val paysLit = optionalField[String](body, "feeTier").getOrElse("erg") match {
      case "erg" => false
      case "lit" => true
      case other => throw LithosBadRequest(s"Unknown fee tier $other: use erg or lit")
    }
    if (paysLit && !isProtected) throw LithosBadRequest("Only a protected order pays a Lithos fee in LIT")
    if (!paysLit && optionalField[String](body, "lithosExecFeeLit").isDefined) {
      throw LithosBadRequest("lithosExecFeeLit needs feeTier lit")
    }
    lazy val params = index.v2Singleton(ctx, scripts).get.map(_.params).getOrElse(
      throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable"))
    lazy val ergLit = ergLitEntries(ctx, scripts)
    val lithosExecFeeErg = optionalField[String](body, "lithosExecFeeErg").map(parseRawLong(_, "lithosExecFeeErg"))
      .getOrElse(if (!isProtected) 0L else if (paysLit) params.minLitTierErg else params.minLithosFeeErg)
    val lithosExecFeeLit =
      if (!paysLit) 0L
      else optionalField[String](body, "lithosExecFeeLit").map(parseRawLong(_, "lithosExecFeeLit")).getOrElse(
        LD2Settlement.litFeeQuote(params, ergLit, defaultLit.getBytes, LitFeeCushionBps).getOrElse(
          throw LithosUnavailable("The listed ERG/LIT venues are too shallow to price a LIT fee")))
    val publicExecFeeErg = optionalField[String](body, "publicExecFeeErg")
      .fold(if (fallbackHeight > 0) DefaultPublicExecFeeErg else 0L)(parseRawLong(_, "publicExecFeeErg"))
    val maxDropBps = optionalField[Long](body, "maxDropBps").getOrElse(DefaultMaxDropBps)

    val terms = LD2Orders.Terms(
      tokenIn = tokenInOpt,
      tokenOut = tokenOutOpt,
      amountIn = requirePositiveLong(body, "amountIn"),
      minOut = requirePositiveLong(body, "minOutput"),
      maxDropBps = maxDropBps,
      lithosExecFeeErg = lithosExecFeeErg,
      publicExecFeeErg = publicExecFeeErg,
      lithosExecFeeLit = lithosExecFeeLit,
      fallbackHeight = fallbackHeight,
      expiryHeight = requireField[Int](body, "expiryHeight"),
      venues = venues
    )
    if (isProtected && !terms.feeTierMet(params, ergLit, defaultLit)) {
      throw LithosBadRequest(
        if (paysLit) s"The LIT tier needs at least ${params.minLitTierErg} nanoERG and LIT worth ${params.minLitFeeValueErg} nanoERG"
        else s"A protected order needs a Lithos execution fee of at least ${params.minLithosFeeErg} nanoERG")
    }
    require(terms.expiryHeight > ctx.getHeight, "Order expiry must be after the execution height")

    val cancelProp = wallet.contract.sigmaBoolean.getOrElse(
      throw LithosBadRequest("Wallet contract cannot sign order cancellation")
    )
    val orderBox = LD2Orders.fund(scripts, wallet.contract, cancelProp, terms)
    val plan = LD2Custody.Plan(Math.addExact(orderBox.value, minerFee), orderBox.tokens, inputs =>
      TxBuilder(ctx).setInputs(inputs: _*).setOutputs(orderBox).buildTx(minerFee, wallet.p2pk)
    )

    reserveSignAndBroadcast(plan, "place-order", Vector("orderBoxId")) ++ Json.obj(
      "lithosExecFeeErg" -> lithosExecFeeErg.toString,
      "lithosExecFeeLit" -> lithosExecFeeLit.toString,
      "venues"           -> venues.map(_.toString)
    )
  }

  /** Cancel, return a fully expired order, or execute its opted-in public fallback. */
  def finishOrder(rawId: String, operation: String): JsObject = withMutationLock(s"order $operation") { ctx =>
    val scripts = requireScripts
    val id      = parseHexId(rawId).toString
    if (nodeApi.unconfirmedInputByBoxId(id).get.nonEmpty) {
      throw LithosStateChanged("The V2 order already has an unconfirmed spend")
    }
    val input = nodeApi.indexedBoxById(id).get.filterNot(_.isSpent).map(_.box)
      .orElse(nodeApi.unconfirmedOutputByBoxId(id).get)
      .map(_.toInputUTXO(ctx))
      .filter(_.contract == scripts.order)
      .getOrElse(throw LithosNotFound(s"No live V2 order $id"))

    operation match {
      case "cancel" =>
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Orders.cancel(ctx, input, wallet.contract, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "order-cancel", Vector("payoutBoxId"))

      case "expire" =>
        val order = LD2Orders.parse(input, scripts).get
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Orders.expire(ctx, order, inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, "order-expire", Vector("payoutBoxId"))

      case "fallback" =>
        val order = LD2Orders.parse(input, scripts).get
        val pool  = order.terms.venues.iterator.flatMap(vid =>
          Try(fetchAuthenticatedPool(ctx, scripts, vid.toString)).toOption
        ).find(p =>
          (p.tokenX == order.terms.tokenIn && Some(p.tokenY) == order.terms.tokenOut) ||
          (Some(p.tokenY) == order.terms.tokenIn && p.tokenX == order.terms.tokenOut)
        ).getOrElse(throw LithosNotFound("No authenticated V2 pool found among the order's venues"))
        val gate = loadPublicGate(ctx, scripts)
        val plan = LD2Custody.Plan(math.max(0L, minerFee - order.terms.publicExecFeeErg), Seq.empty, inputs =>
          LD2Orders.publicFallback(ctx, order, pool, gate, inputs, wallet.p2pk).get
        )
        reserveSignAndBroadcast(plan, "order-fallback", Vector("poolBoxId", "payoutBoxId"))

      case _ => throw LithosNotFound(s"Unknown V2 order operation $operation")
    }
  }

  // ── Hub custody operations ─────────────────────────────────────────────────────────────────────

  /** Execute a full-range hub custody operation, including pool, vault and provision renewal. */
  def hubOperation(operation: String, body: JsObject): JsObject = withMutationLock(operation) { ctx =>
    val scripts = requireScripts
    val ids     = requireHubIds
    val poolScripts = scripts.fullRangePool(ids)
    val change  = wallet.p2pk

    def loadExpectedHub(): LD2Swaps.Pool = {
      val liveHub = fetchAuthenticatedPool(ctx, scripts, ids.poolNft.toString)
      verifyExpectedBoxId(liveHub.input, body, "expectedPoolBoxId")
      liveHub
    }

    def loadAuthenticatedVault(): InputUTXO =
      index.v2Vault(ctx, scripts, ids).get.getOrElse(
        throw LithosUnavailable("The authenticated V2 vault is unavailable")
      )

    def loadTargetProvision(): LD2Custody.Provision =
      fetchAuthenticatedProvision(ctx, scripts, ids, requireField[String](body, "provisionBoxId"))

    val custodyPlan = operation match {
      case "deposit" =>
        LD2Custody.deposit(ctx, loadExpectedHub(), requirePositiveLong(body, "shares"), change)
      case "resize" =>
        LD2Custody.resize(ctx, loadExpectedHub(), loadAuthenticatedVault(),
          loadTargetProvision(), requirePositiveLong(body, "shares"), change)
      case "claim" =>
        LD2Custody.claim(ctx, poolScripts, ids, loadAuthenticatedVault(), loadTargetProvision(), change)
      case "redeem" =>
        LD2Custody.redeem(ctx, loadExpectedHub(), loadTargetProvision(), change)
      case "flush" =>
        LD2Custody.flush(ctx, loadExpectedHub(), loadAuthenticatedVault(), change)
      case "refresh" =>
        LD2Custody.refresh(ctx, loadExpectedHub(), change)
      case "refresh-vault" =>
        LD2Custody.refreshVault(ctx, loadAuthenticatedVault(), change)
      case "refresh-provision" =>
        LD2Custody.refreshProvision(ctx, poolScripts, loadTargetProvision(), change)
      case _ =>
        throw LithosNotFound(s"Unknown V2 hub operation $operation")
    }

    val namedOutputs = operation match {
      case "deposit"           => Vector("poolBoxId", "provisionBoxId", "ownerBoxId")
      case "resize"            => Vector("poolBoxId", "ownerBoxId", "provisionBoxId", "vaultBoxId")
      case "claim"             => Vector("ownerBoxId", "vaultBoxId", "provisionBoxId")
      case "redeem"            => Vector("poolBoxId", "payoutBoxId", "ownerBoxId")
      case "flush"             => Vector("poolBoxId", "vaultBoxId")
      case "refresh"           => Vector("poolBoxId")
      case "refresh-vault"     => Vector("vaultBoxId")
      case "refresh-provision" => Vector("provisionBoxId")
      case _                   => Vector.empty
    }

    reserveSignAndBroadcast(custodyPlan, s"hub-$operation", namedOutputs)
  }

  // ── CL position mint & admin operations ────────────────────────────────────────────────────────

  /** `POST /dex/v2/positions/:positionId/:operation`: execute `resize`, `configure`, `sweep`, `exit`, or `refresh`. */
  def positionOperation(positionId: String, operation: String, body: JsObject): JsObject =
    withMutationLock(operation) { ctx =>
      val scripts      = requireScripts
      val livePosition = fetchAuthenticatedPosition(ctx, scripts, parseHexId(positionId))
      verifyExpectedBoxId(livePosition.input, body, "expectedPoolBoxId")

      val change = wallet.p2pk
      val custodyPlan = operation match {
        case "resize" =>
          LD2Custody.resizePosition(ctx, livePosition, requireBigInt(body, "virtualX"), change)
        case "configure" =>
          val newFees = requirePolicy(body, "fees", 3)
          LD2Custody.reconfigurePosition(
            ctx, livePosition, requireBigInt(body, "virtualX"), requireBigInt(body, "virtualY"), newFees, change
          )
        case "sweep" =>
          LD2Custody.sweepPosition(ctx, livePosition, change)
        case "exit" =>
          LD2Custody.exitPosition(ctx, livePosition, change)
        case "refresh" =>
          LD2Custody.refresh(ctx, livePosition, change)
        case _ =>
          throw LithosNotFound(s"Unknown V2 position operation $operation")
      }

      val namedOutputs = operation match {
        case "refresh" => Vector("poolBoxId")
        case "exit"    => Vector("ownerBoxId", "payoutBoxId")
        case "sweep"   => Vector("ownerBoxId", "poolBoxId", "payoutBoxId")
        case _         => Vector("ownerBoxId", "poolBoxId")
      }
      reserveSignAndBroadcast(custodyPlan, s"position-$operation", namedOutputs)
    }

  /** `POST /dex/v2/positions/mint`: create a funded `LD2_PositionMint` request box owned by this wallet. */
  def fundMint(body: JsObject): JsObject = withMutationLock("fund mint") { ctx =>
    val scripts = requireScripts
    val tokenX  = optionalField[String](body, "tokenX").flatMap(parseAssetOpt)
    val tokenY  = optionalField[String](body, "tokenY").map(parseHexId).getOrElse(scripts.protocol.litId)
    val reserves = LD2SwapMath.Reserves(
      realX = requireNonNegativeLong(body, "realX"),
      realY = requireNonNegativeLong(body, "realY"),
      virtualX = requireBigInt(body, "virtualX"),
      virtualY = requireBigInt(body, "virtualY")
    )
    val policy = requirePolicy(body, "policy", 5)
    val seed   = LD2Genesis.CLSeed(tokenX, tokenY, reserves, requirePositiveLong(body, "rentBuffer"), policy)

    val description = requireField[String](body, "description")
    val name        = requireField[String](body, "name")
    val ownerScript = wallet.contract
    val requestBox  = LD2Genesis.clRequest(scripts, seed, ownerScript, ownerScript.sigmaBoolean.get, name, description)

    val mintFundingPlan = LD2Custody.Plan(
      erg = Math.addExact(requestBox.value, minerFee),
      tokens = requestBox.tokens,
      build = fundingInputs => TxBuilder(ctx).setInputs(fundingInputs: _*).setOutputs(requestBox).buildTx(minerFee, wallet.p2pk)
    )

    reserveSignAndBroadcast(mintFundingPlan, "fund-mint", outputNames = Vector("requestBoxId"))
  }

  /**
   * `POST /dex/v2/positions/mint/:requestId/execute` (`refund = false`) or
   * `POST /dex/v2/positions/mint/:requestId/refund` (`refund = true`).
   */
  def finishMint(requestId: String, refund: Boolean): JsObject =
    withMutationLock(if (refund) "refund mint" else "mint") { ctx =>
      val scripts      = requireScripts
      val requestBoxId = parseHexId(requestId).toString
      if (nodeApi.unconfirmedInputByBoxId(requestBoxId).get.nonEmpty) {
        throw LithosStateChanged("The V2 mint request already has an unconfirmed spend")
      }

      val requestBox = nodeApi.indexedBoxById(requestBoxId).get
        .filterNot(_.isSpent)
        .map(_.box)
        .orElse(nodeApi.unconfirmedOutputByBoxId(requestBoxId).get)
        .map(_.toInputUTXO(ctx))
        .filter(_.contract == scripts.positionMint)
        .getOrElse(throw LithosNotFound(s"No live V2 mint request $requestBoxId"))

      val custodyPlan =
        if (refund) {
          val refundContract = LD2Genesis.clRefundContract(scripts, requestBox)
          require(wallet.signableTrees(refundContract.ergoTreeHex), "The mint refund key does not belong to this wallet")
          LD2Custody.Plan(minerFee, Seq.empty, fundingInputs =>
            TxBuilder(ctx)
              .setInputs((requestBox.withCtxVar(0, ErgoValue.of(1.toByte)) +: fundingInputs): _*)
              .setOutputs(UTXO(refundContract, requestBox.value, requestBox.tokens))
              .buildTx(minerFee, wallet.p2pk)
          )
        } else {
          val mintTerms = LD2Genesis.clTerms(scripts, requestBox)
          val ownerNftValue = LDGenesisBuilder.nftBox(mintTerms.owner, requestBox.id, mintTerms.name, mintTerms.description).value
          LD2Custody.Plan(Math.addExact(ownerNftValue, minerFee), Seq.empty, fundingInputs =>
            LD2Genesis.clMint(
              ctx, scripts, requestBox, fundingInputs,
              mintTerms.seed, mintTerms.owner, mintTerms.name, mintTerms.description, wallet.p2pk
            )
          )
        }

      if (refund) {
        reserveSignAndBroadcast(custodyPlan, "refund-mint")
      } else {
        reserveSignAndBroadcast(custodyPlan, "mint", Vector("ownerBoxId", "poolBoxId")) ++
          Json.obj("positionId" -> requestBoxId)
      }
    }

  // ── Scheduled wallet maintenance pass ──────────────────────────────────────────────────────────

  /**
   * Perform at most one maintenance transaction: either a threshold-triggered hub fee flush, or
   * (when `refresh = true`) a bounty-funded rent renewal of the oldest eligible hub/CL pool or
   * wallet-funded renewal of an aged vault.
   */
  def maintain(minPendingX: Option[Long], minPendingY: Option[Long], refresh: Boolean): Option[JsObject] =
    withMutationLock("maintenance", waitMs = if (refresh) 15000L else 0L) { ctx =>
      scriptsOpt.flatMap { scripts =>
        val liveHubOpt = hubIdsOpt.flatMap(ids => index.v2Hub(ctx, scripts, ids).get.map(ids -> _))
        val flushCandidate = liveHubOpt.filter { case (_, hubPool) =>
          minPendingX.exists(hubPool.balances(0) >= _) || minPendingY.exists(hubPool.balances(1) >= _)
        }

        flushCandidate.map { case (ids, hubPool) =>
          val vaultBox = index.v2Vault(ctx, scripts, ids).get.getOrElse(
            throw LithosUnavailable("The V2 vault moved during maintenance")
          )
          reserveSignAndBroadcast(LD2Custody.flush(ctx, hubPool, vaultBox, wallet.p2pk), "scheduled-flush")
        }.orElse {
          if (!refresh) {
            None
          } else {
            val hubEntries = liveHubOpt.toVector.map(_._2)
            val clEntries  = index.v2PositionsForRefresh(ctx, scripts).get

            (hubEntries ++ clEntries)
              .filter { pool =>
                pool.balances(2) - pool.minRent >= minerFee &&
                ctx.getHeight.toLong - pool.input.input.getCreationHeight > LD2Custody.RefreshAge
              }
              .sortBy(_.input.input.getCreationHeight)
              .headOption
              .map(oldest => reserveSignAndBroadcast(LD2Custody.refresh(ctx, oldest, wallet.p2pk), "scheduled-refresh"))
              .orElse {
                hubIdsOpt.flatMap(index.v2Vault(ctx, scripts, _).get)
                  .filter(v => ctx.getHeight.toLong - v.input.getCreationHeight > LD2Custody.RefreshAge)
                  .map(vault => reserveSignAndBroadcast(LD2Custody.refreshVault(ctx, vault, wallet.p2pk), "scheduled-refresh-vault"))
              }
          }
        }
      }
    }

  /** Renew at most one aged provision whose bearer NFT is held by this wallet. */
  def maintainProvisions(): Option[JsObject] = withMutationLock("provision maintenance") { ctx =>
    for {
      scripts <- scriptsOpt
      ids     <- hubIdsOpt
      poolScripts = scripts.fullRangePool(ids)
      outcome <- {
        val confirmedAndUnspent = MempoolOptions(excludeMempoolSpent = true)
        val oldest = nodeApi.unspentBoxesByTokenId(ids.provisionToken.toString, Paging(0, MaxProvisionRenewalReads),
          SortDirection.Asc, confirmedAndUnspent).get
        val eligible = oldest.iterator
          .filter(entry => ctx.getHeight.toLong - entry.box.creationHeight > LD2Custody.ProvisionRefreshAge)
          .flatMap(entry => Try(LD2Custody.provision(entry.box.toInputUTXO(ctx), poolScripts, ids)).toOption)
          .find { prov =>
            nodeApi.unspentBoxesByTokenId(prov.ownerId.toString, Paging(0, 2), SortDirection.Desc,
              confirmedAndUnspent).toOption.exists(_.exists { entry =>
              wallet.signableTrees(entry.ergoTree) &&
                entry.assets.exists(asset => asset.tokenId == prov.ownerId.toString && asset.amount == 1L)
            })
          }
        eligible.map { prov =>
          val plan = LD2Custody.refreshProvision(ctx, poolScripts, prov, wallet.p2pk)
          reserveSignAndBroadcast(plan, "scheduled-refresh-provision", Vector("provisionBoxId"))
        }
      }
    } yield outcome
  }

  // ── Internal lookups, wallet submission & JSON validation helpers ──────────────────────────────

  /** The data inputs a public swap or fallback proves its block with: emission, singleton and queue window. */
  private def loadPublicGate(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): LD2PublicGate = {
    val emission = index.v2Emission(ctx, scripts).get.getOrElse(
      throw LithosUnavailable("The live Lithos emission box is unavailable")
    )
    val singleton = index.v2Singleton(ctx, scripts).get.getOrElse(
      throw LithosUnavailable("The live LithosDex V2 settlement singleton is unavailable")
    )
    LD2PublicGate.load(nodeApi, ctx, emission, singleton.input, scripts.protocol.gate.ergoTreeHex).recover { case ex =>
      throw LithosUnavailable(s"The collateral queue window is unavailable: ${ex.getMessage}")
    }.get
  }

  private def fetchAuthenticatedPool(ctx: BlockchainContext,
                                     scripts: LD2Scripts.Compiled,
                                     poolIdHex: String): LD2Swaps.Pool = {
    val targetId = parseHexId(poolIdHex)
    hubIdsOpt
      .filter(_.poolNft == targetId)
      .fold(
        index.v2FullRange(ctx, targetId, scripts).get.getOrElse(fetchAuthenticatedPosition(ctx, scripts, targetId))
      ) { ids =>
        index.v2Hub(ctx, scripts, ids).get.getOrElse(throw LithosNotFound(s"No authenticated V2 hub $targetId"))
      }
  }

  /**
   * The venues an order names when its caller names none: every authenticated full-range pool on
   * its pair, which stay for good, and on ERG/LIT the V1 hub while the settlement lists it. CL
   * positions are named only on request, since their owners can withdraw them, and an order naming
   * a venue the block did not list cannot fill.
   */
  private def defaultVenues(ctx: BlockchainContext,
                            scripts: LD2Scripts.Compiled,
                            tokenIn: Option[ErgoId],
                            tokenOut: Option[ErgoId]): Vector[ErgoId] = {
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val onPair = deduplicateByPoolId(canonicalHub ++ fullRange).filter { pool =>
      (pool.tokenX == tokenIn && Some(pool.tokenY) == tokenOut) ||
      (Some(pool.tokenY) == tokenIn && pool.tokenX == tokenOut)
    }
    val lit = scripts.protocol.litId
    val ergLitPair = (tokenIn.isEmpty && tokenOut.contains(lit)) || (tokenIn.contains(lit) && tokenOut.isEmpty)
    val named = onPair.map(_.id) ++ (if (ergLitPair) v1Hub(ctx, scripts).map(_.input.tokens.head.id).toVector else Vector.empty)
    if (named.isEmpty) throw LithosBadRequest("No full-range pool on this pair. Name the order's venues")
    named
  }

  /** The ERG/LIT venues a settlement lists whose midpoint prices a LIT fee: full-range V2 pools and the V1 hub. */
  private def ergLitEntries(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Seq[LD2Settlement.Entry] = {
    val lit            = scripts.protocol.litId
    val canonicalHub   = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (fullRange, _) = index.v2FullRanges(ctx, scripts).get
    val v2 = deduplicateByPoolId(canonicalHub ++ fullRange).filter(p => p.tokenX.isEmpty && p.tokenY == lit).map(_.toEntry)
    v2 ++ v1Hub(ctx, scripts).map(_.entry).toSeq
  }

  /** The V1 ERG/LIT hub, when configured to be listed and the live singleton's venue types name its script. */
  private def v1Hub(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Option[LD2SettlementBuilder.V1HubVenue] =
    if (!listV1Hub) None
    else Try {
      val box   = LDBoxes.poolBox(ctx, nodeApi)
      val types = index.v2Singleton(ctx, scripts).get.map(_.venueTypes).getOrElse(Seq.empty)
      require(types.lift(LD2Settlement.KindV1Hub).exists(_.sameElements(box.contract.hashedPropBytes)))
      LD2SettlementBuilder.V1HubVenue.parse(box, scripts.protocol.litId).get
    }.toOption

  private def fetchAuthenticatedPosition(ctx: BlockchainContext,
                                         scripts: LD2Scripts.Compiled,
                                         positionId: ErgoId): LD2Swaps.Pool =
    index.v2Position(ctx, positionId, scripts).get.getOrElse(
      throw LithosNotFound(s"No authenticated V2 position $positionId")
    )

  private def fetchAuthenticatedProvision(ctx: BlockchainContext,
                                          scripts: LD2Scripts.Compiled,
                                          ids: LD2Scripts.FullRangeIds,
                                          rawBoxId: String): LD2Custody.Provision = {
    val poolScripts = scripts.fullRangePool(ids)
    val boxId = parseHexId(rawBoxId).toString
    val rawProvision = LDBoxes.provisionById(
      ctx, nodeApi, boxId, poolScripts.provisionGuard.ergoTreeHex, ids.provisionToken.toString
    )
    LD2Custody.provision(rawProvision.box, poolScripts, ids)
  }

  private def verifyExpectedBoxId(inputBox: InputUTXO, body: JsObject, fieldName: String): Unit =
    if (parseHexId(requireField[String](body, fieldName)) != inputBox.id) {
      throw LithosStateChanged(
        "The V2 pool changed. Refresh its state and retry",
        poolBoxId = Some(inputBox.id.toString)
      )
    }

  private def reserveSignAndBroadcast(plan: LD2Custody.Plan,
                                      operationName: String,
                                      outputNames: Vector[String] = Vector.empty): JsObject = {
    var allocations = Vector.empty[FundingAllocation]
    val signedTx = try {
      plan.owner.foreach(ownerNftId => allocations :+= funding.reserve(0L, Seq(Token(ownerNftId, 1L))))
      if (plan.erg > 0L || plan.tokens.nonEmpty) {
        allocations :+= funding.reserve(plan.erg, plan.tokens)
      }
      wallet.sign(plan.build(allocations.flatMap(_.inputs)))
    } catch {
      case NonFatal(ex) =>
        allocations.foreach(_.release())
        throw ex
    }

    val broadcastOutcome = new EngineBroadcast(engine, nodeApi).send(
      signedTx, allocations, s"dex-v2:$operationName", () => true
    )
    val namedOutputFields = outputNames.zipWithIndex.map { case (fieldName, outIdx) =>
      fieldName -> JsString(signedTx.getOutputsToSpend.get(outIdx).getId.toString)
    }

    Json.obj(
      "txId"    -> broadcastOutcome.txId,
      "outcome" -> broadcastOutcome.outcome,
      "reason"  -> broadcastOutcome.reason
    ) ++ JsObject(namedOutputFields)
  }

  private def withUpcomingContext[A](run: BlockchainContext => A): A = {
    requireClientEnabled()
    try node.getClient.execute(parentCtx => run(LD2CandidateContext.upcoming(parentCtx, wallet.p2pk.getPublicKeyGE)))
    catch { case ex: NodeError => throw LithosUnavailable(ex.getMessage) }
  }

  private def withMutationLock[A](operationName: String, waitMs: Long = 15000L)(run: BlockchainContext => A): A =
    DexAPIExecution.mutating(s"this V2 $operationName", waitMs)(withUpcomingContext(run))

  private def deduplicateByPoolId(pools: Vector[LD2Swaps.Pool]): Vector[LD2Swaps.Pool] =
    pools.groupBy(_.id.toString).toVector.sortBy(_._1).map(_._2.head)

  private def serializePoolView(pool: LD2Swaps.Pool): JsObject =
    Json.obj(
      "poolId"         -> pool.id.toString,
      "poolBoxId"      -> pool.input.id.toString,
      "kind"           -> (if (pool.isCL) "CL" else "full-range"),
      "realX"          -> pool.reserves.realX.toString,
      "realY"          -> pool.reserves.realY.toString,
      "virtualX"       -> pool.reserves.virtualX.toString,
      "virtualY"       -> pool.reserves.virtualY.toString,
      "pendingX"       -> pool.balances(0).toString,
      "pendingY"       -> pool.balances(1).toString,
      "rentBuffer"     -> pool.balances(2).toString,
      "tokenX"         -> formatAsset(pool.tokenX),
      "tokenY"         -> pool.tokenY.toString,
      "policy"         -> pool.policy.map(_.toString),
      "creationHeight" -> pool.input.input.getCreationHeight
    )

  private def parseAssetOpt(raw: String): Option[ErgoId] =
    if (raw.equalsIgnoreCase("ERG")) None else Some(parseHexId(raw))

  private def formatAsset(asset: Option[ErgoId]): String =
    asset.fold("ERG")(_.toString)

  private def parseHexId(rawHex: String): ErgoId = {
    require(rawHex.matches("[0-9a-fA-F]{64}"), "Expected a 32-byte hexadecimal ID")
    ErgoId.create(rawHex)
  }

  private def requireField[A: Reads](body: JsObject, key: String): A =
    (body \ key).asOpt[A].getOrElse(throw LithosBadRequest(s"Missing or invalid $key"))

  private def optionalField[A: Reads](body: JsObject, key: String): Option[A] =
    body.value.get(key).map(_ => requireField[A](body, key))

  private def parseRawLong(rawValue: String, key: String): Long =
    Try(rawValue.toLong).getOrElse(throw LithosBadRequest(s"$key must fit a signed 64-bit raw amount"))

  private def requireNonNegativeLong(body: JsObject, key: String): Long = {
    val parsed = parseRawLong(requireField[String](body, key), key)
    require(parsed >= 0L, s"$key must be nonnegative")
    parsed
  }

  private def requirePositiveLong(body: JsObject, key: String): Long = {
    val parsed = requireNonNegativeLong(body, key)
    require(parsed > 0L, s"$key must be positive")
    parsed
  }

  private def requireBigInt(body: JsObject, key: String): BigInt = {
    val rawDigits = requireField[String](body, key)
    require(rawDigits.nonEmpty && rawDigits.length <= 40 && rawDigits.forall(c => c >= '0' && c <= '9'), s"Invalid $key")
    BigInt(rawDigits)
  }

  private def requirePolicy(body: JsObject, key: String, size: Int): Vector[Long] = {
    val fields = requireField[JsArray](body, key)
    require(fields.value.size == size, s"$key must contain $size fields")
    fields.value.iterator.map {
      case JsString(rawValue) => parseRawLong(rawValue, key)
      case _                  => throw LithosBadRequest(s"$key requires raw amounts as strings")
    }.toVector
  }
}
