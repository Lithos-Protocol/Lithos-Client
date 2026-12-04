package transactions.engine.execution

import akka.actor.{ActorRef, ActorSystem}
import api.LDPoolIndex
import api.LithosApiErrors._
import configs.NodeContext
import lithosdex.v2.{LD2CandidateContext, LD2Contracts, LD2Custody, LD2Genesis, LD2Orders, LD2Routes, LD2SwapMath, LD2Swaps}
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
 * Execution layer backing the opt-in `/dex/v2` HTTP routes and scheduled V2 maintenance passes.
 *
 * Shares the wallet reservation actor (`transaction-engine`) and DEX mutation serialization lock
 * (`DexAPIExecution.mutating`) with V1 routes. All reads and writes evaluate against the upcoming
 * block height (`parentHeight + 1`) via [[LD2CandidateContext.upcoming]] so confirmed protected
 * closes never delay the next public swap.
 */
@Singleton
class LD2Execution @Inject()(node: NodeContext,
                             index: LDPoolIndex,
                             config: Configuration,
                             system: ActorSystem,
                             @Named("transaction-engine") engine: ActorRef) {

  private val minerFee: Long = Parameters.MinFee
  private val MaxProvisionRenewalReads: Int = 32

  private lazy val wallet  = node.getNodeWallet
  private lazy val funding = EngineFunding(engine, EngineFunding.askTimeout(config), system.dispatcher)
  private lazy val hubContractsOpt: Option[LD2Contracts.Hub] = LD2ArbSource.configuredHub(config, node)
  private lazy val clContracts: LD2Contracts.CL = new LD2Contracts.CL(
    tokenY = LDHelpers.getTokenY(node.getNetwork),
    network = node.getNetwork,
    protection = Some(LD2ArbSource.configuredProtection(config, node.getNetwork))
  )

  private def nodeApi = node.getNodeApi

  private def requireHubContracts: LD2Contracts.Hub =
    hubContractsOpt.getOrElse(throw LithosNotFound("No LithosDex V2 hub is configured"))

  private def requireClientEnabled(): Unit =
    if (!config.getOptional[Boolean]("lithosdex-v2.client.enabled").contains(true)) {
      throw LithosNotFound("LithosDex V2 client routes are disabled")
    }

  // ── Discovery & read endpoints ─────────────────────────────────────────────────────────────────

  /** `GET /dex/v2/pools`: list the authenticated V2 hub (if configured) and bounded CL positions. */
  def pools(): JsObject = withUpcomingContext { ctx =>
    val (discoveredPositions, truncated) = index.v2Positions(ctx, clContracts).get
    val canonicalHub                     = hubContractsOpt.flatMap(index.v2Hub(ctx, _).get).toVector
    val allUniquePools                   = deduplicateByPoolId(canonicalHub ++ discoveredPositions)

    Json.obj(
      "executionHeight" -> ctx.getHeight,
      "truncated"       -> truncated,
      "pools"           -> allUniquePools.map(serializePoolView(ctx, _))
    )
  }

  /** `GET /dex/v2/pools/:poolId`: fetch one authenticated V2 hub or CL position by identity token ID. */
  def pool(poolId: String): JsObject = withUpcomingContext { ctx =>
    serializePoolView(ctx, fetchAuthenticatedPool(ctx, poolId))
  }

  /** `GET /dex/v2/hub/provisions/:boxId`: read a V2 hub provision's shares, principal, and accrued fees. */
  def provision(boxId: String): JsObject = withUpcomingContext { ctx =>
    val contracts              = requireHubContracts
    val prov                   = fetchAuthenticatedProvision(ctx, contracts, boxId)
    val liveHub                = fetchAuthenticatedPool(ctx, contracts.poolNft.toString)
    val (accErg, accLit, supply) = liveHub.hubAccounting
    val (accruedErg, accruedLit) = prov.feesThrough(accErg, accLit)

    Json.obj(
      "provisionBoxId"    -> prov.box.id.toString,
      "ownerId"           -> prov.ownerId.toString,
      "shares"            -> prov.shares.toString,
      "amountX"           -> (BigInt(liveHub.reserves.realX) * prov.shares / supply).toString,
      "amountY"           -> (BigInt(liveHub.reserves.realY) * prov.shares / supply).toString,
      "accruedX"          -> accruedErg.toString,
      "accruedY"          -> accruedLit.toString,
      "checkpointCurrent" -> (prov.x == accErg && prov.y == accLit)
    )
  }

  // ── Public swap quoting & atomic execution ─────────────────────────────────────────────────────

  /** `POST /dex/v2/swap/check` (`send = false`) and `POST /dex/v2/swap` (`send = true`). */
  def swap(body: JsObject, send: Boolean): JsObject = {
    def runSwap(ctx: BlockchainContext): JsObject = {
      val amountIn      = requirePositiveLong(body, "amountIn")
      val tokenInRaw    = requireField[String](body, "tokenIn")
      val tokenY        = clContracts.tokenY
      val isErgIn       = tokenInRaw.equalsIgnoreCase("ERG")
      require(isErgIn || tokenInRaw.equalsIgnoreCase(tokenY.toString), s"tokenIn must be ERG or $tokenY")

      val requestedPoolIds = optionalField[Vector[String]](body, "poolIds").getOrElse(Vector.empty)
      require(requestedPoolIds.size <= LD2Routes.MaxPools, s"Select up to ${LD2Routes.MaxPools} pools")

      val candidatePools =
        if (requestedPoolIds.nonEmpty) {
          deduplicateByPoolId(requestedPoolIds.map(fetchAuthenticatedPool(ctx, _)))
        } else {
          val (discoveredPositions, _) = index.v2Positions(ctx, clContracts).get
          val canonicalHub = hubContractsOpt
            .flatMap(index.v2Hub(ctx, _).get)
            .filter(_.publicReadyAt(ctx.getHeight))
            .toVector

          def outputDepth(pool: LD2Swaps.Pool): Long =
            if (isErgIn) pool.reserves.realY else pool.reserves.realX

          val publicPositions = discoveredPositions.filter(_.publicReadyAt(ctx.getHeight))
          val topPositions = deduplicateByPoolId(publicPositions)
            .sortBy(p => (-outputDepth(p), p.input.tokens.head.id.toString))
            .take(LD2Routes.MaxPools - canonicalHub.size)

          canonicalHub ++ topPositions
        }

      val publicCandidates = candidatePools.filter(_.publicReadyAt(ctx.getHeight))
      val selectedLegs = LD2Routes.select(publicCandidates, amountIn, isErgIn)
        .getOrElse(throw LithosUnprocessable("The selected positions have no executable public quote"))
      val totalOutput = LD2Routes.total(selectedLegs).toLong

      val quoteJson = Json.obj(
        "amountIn"  -> amountIn.toString,
        "amountOut" -> totalOutput.toString,
        "tokenIn"   -> (if (isErgIn) "ERG" else tokenY.toString),
        "tokenOut"  -> (if (isErgIn) tokenY.toString else "ERG"),
        "legs"      -> selectedLegs.map { leg =>
          Json.obj(
            "poolId"    -> leg.pool.input.tokens.head.id.toString,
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

        // ERG-in needs amountIn + payout min box + tx fee; LIT-in only tops up payout min box if output < fee.
        val requiredErg    = if (isErgIn) Math.addExact(amountIn, 2L * minerFee) else minerFee + math.max(minerFee - totalOutput, 0L)
        val requiredTokens = if (isErgIn) Seq.empty else Seq(Token(tokenY, amountIn))
        val swapPlan = LD2Custody.Plan(
          erg = requiredErg,
          tokens = requiredTokens,
          build = fundingInputs => LD2Routes.build(ctx, selectedLegs, isErgIn, fundingInputs, wallet.p2pk)
        )

        quoteJson ++ reserveSignAndBroadcast(swapPlan, "swap")
      }
    }

    if (send) withMutationLock("swap")(runSwap) else withUpcomingContext(runSwap)
  }

  // ── Customer orders ──────────────────────────────────────────────────────────────────────────

  /** Fund a wallet-owned order targeting one authenticated V2 pool. */
  def placeOrder(body: JsObject): JsObject = withMutationLock("place order") { ctx =>
    val pool = fetchAuthenticatedPool(ctx, requireField[String](body, "poolId"))
    val sellsErg = requireField[String](body, "tokenIn") match {
      case "ERG" => true
      case token if token.equalsIgnoreCase(pool.tokenY.toString) => false
      case _ => throw LithosBadRequest(s"tokenIn must be ERG or ${pool.tokenY}")
    }
    val terms = LD2Orders.Terms(
      sellsErg, requirePositiveLong(body, "amountIn"), requirePositiveLong(body, "minOutput"),
      optionalField[String](body, "executionFee").fold(minerFee)(parseRawLong(_, "executionFee")),
      optionalField[String](body, "firstFee").fold(0L)(parseRawLong(_, "firstFee")),
      optionalField[Boolean](body, "openerOnly").getOrElse(false),
      optionalField[Int](body, "publicFallbackHeight").getOrElse(0),
      requireField[Int](body, "expiryHeight")
    )
    require(terms.expiryHeight > ctx.getHeight, "Order expiry must be after the execution height")
    val script = LD2Orders.contract(node.getNetwork, pool.tokenY, concentrated = pool.input.tokens.head.amount == 2L)
    val orderBox = LD2Orders.fund(script, pool, wallet.contract, terms)
    val plan = LD2Custody.Plan(Math.addExact(orderBox.value, minerFee), orderBox.tokens, inputs =>
      TxBuilder(ctx).setInputs(inputs: _*).setOutputs(orderBox).buildTx(minerFee, wallet.p2pk)
    )

    reserveSignAndBroadcast(plan, "place-order", Vector("orderBoxId"))
  }

  /** Cancel, return a fully expired order, or execute its opted-in public fallback. */
  def finishOrder(rawId: String, operation: String): JsObject = withMutationLock(s"order $operation") { ctx =>
    val id = parseHexId(rawId).toString
    if (nodeApi.unconfirmedInputByBoxId(id).get.nonEmpty) {
      throw LithosStateChanged("The V2 order already has an unconfirmed spend")
    }
    val input = nodeApi.indexedBoxById(id).get.filterNot(_.isSpent).map(_.box)
      .orElse(nodeApi.unconfirmedOutputByBoxId(id).get)
      .map(_.toInputUTXO(ctx))
      .getOrElse(throw LithosNotFound(s"No live V2 order $id"))
    val tokenY = LDHelpers.getTokenY(node.getNetwork)
    val hubOrder = LD2Orders.contract(node.getNetwork, tokenY)
    val script = if (input.contract == hubOrder) hubOrder else LD2Orders.contract(node.getNetwork, tokenY, concentrated = true)
    val order = LD2Orders.parse(input, script, tokenY).get

    operation match {
      case "cancel" | "expire" =>
        val plan = LD2Custody.Plan(minerFee, Seq.empty,
          inputs => LD2Orders.refund(ctx, order, expire = operation == "expire", inputs, wallet.p2pk))
        reserveSignAndBroadcast(plan, s"order-$operation", Vector("payoutBoxId"))
      case "fallback" =>
        val pool = fetchAuthenticatedPool(ctx, order.target.toString)
        val plan = LD2Custody.Plan(math.max(0L, minerFee - order.terms.executionFee), Seq.empty, inputs =>
          LD2Orders.fill(ctx, pool, Vector(order), wallet.contract, wallet.p2pk, inputs, None, None, Seq.empty).get
        )
        reserveSignAndBroadcast(plan, "order-fallback", Vector("poolBoxId", "payoutBoxId"))
      case _ => throw LithosNotFound(s"Unknown V2 order operation $operation")
    }
  }

  // ── Hub custody operations ─────────────────────────────────────────────────────────────────────

  /** Execute a hub custody operation, including pool and provision renewal. */
  def hubOperation(operation: String, body: JsObject): JsObject = withMutationLock(operation) { ctx =>
    val contracts = requireHubContracts
    val change    = wallet.p2pk

    def loadExpectedIdleHub(): LD2Swaps.Pool = {
      val liveHub = fetchAuthenticatedPool(ctx, contracts.poolNft.toString)
      verifyExpectedBoxId(liveHub.input, body, "expectedPoolBoxId")
      requireIdleSession(ctx, liveHub)
      liveHub
    }

    def loadAuthenticatedVault(): InputUTXO =
      index.v2Vault(ctx, contracts).get.getOrElse(
        throw LithosUnavailable("The authenticated V2 vault is unavailable")
      )

    def loadTargetProvision(): LD2Custody.Provision =
      fetchAuthenticatedProvision(ctx, contracts, requireField[String](body, "provisionBoxId"))

    val custodyPlan = operation match {
      case "deposit" =>
        LD2Custody.deposit(ctx, contracts, loadExpectedIdleHub(), requirePositiveLong(body, "shares"), change)
      case "resize" =>
        LD2Custody.resize(
          ctx, contracts, loadExpectedIdleHub(), loadAuthenticatedVault(),
          loadTargetProvision(), requirePositiveLong(body, "shares"), change
        )
      case "claim" =>
        LD2Custody.claim(ctx, contracts, loadAuthenticatedVault(), loadTargetProvision(), change)
      case "redeem" =>
        LD2Custody.redeem(ctx, contracts, loadExpectedIdleHub(), loadTargetProvision(), change)
      case "flush" =>
        LD2Custody.flush(ctx, contracts, loadExpectedIdleHub(), loadAuthenticatedVault(), change)
      case "refresh" =>
        LD2Custody.refresh(ctx, contracts.pool, loadExpectedIdleHub(), LDHelpers.MIN_RENT, change)
      case "refresh-provision" =>
        LD2Custody.refreshProvision(ctx, contracts, loadTargetProvision(), change)
      case _ =>
        throw LithosNotFound(s"Unknown V2 hub operation $operation")
    }

    // Named output box IDs returned in the response so callers can chain dependent wallet operations.
    val namedOutputs = operation match {
      case "deposit" => Vector("poolBoxId", "provisionBoxId", "ownerBoxId")
      case "resize"  => Vector("poolBoxId", "ownerBoxId", "provisionBoxId", "vaultBoxId")
      case "claim"   => Vector("ownerBoxId", "vaultBoxId", "provisionBoxId")
      case "redeem"  => Vector("poolBoxId", "payoutBoxId", "ownerBoxId")
      case "flush"   => Vector("poolBoxId", "vaultBoxId")
      case "refresh" => Vector("poolBoxId")
      case "refresh-provision" => Vector("provisionBoxId")
      case _ => Vector.empty
    }

    reserveSignAndBroadcast(custodyPlan, s"hub-$operation", namedOutputs)
  }

  // ── CL position mint & admin operations ────────────────────────────────────────────────────────

  /** `POST /dex/v2/positions/:positionId/:operation`: execute `resize`, `configure`, `sweep`, `exit`, or `refresh`. */
  def positionOperation(positionId: String, operation: String, body: JsObject): JsObject =
    withMutationLock(operation) { ctx =>
      val livePosition = fetchAuthenticatedPosition(ctx, parseHexId(positionId))
      verifyExpectedBoxId(livePosition.input, body, "expectedPoolBoxId")
      requireIdleSession(ctx, livePosition)

      val change = wallet.p2pk
      val custodyPlan = operation match {
        case "resize" =>
          LD2Custody.resizePosition(ctx, clContracts, livePosition, requireBigInt(body, "virtualX"), change)
        case "configure" =>
          val newFees = requirePolicy(body, "fees", 5)
          LD2Custody.reconfigurePosition(
            ctx, clContracts, livePosition,
            requireBigInt(body, "virtualX"), requireBigInt(body, "virtualY"), newFees, change
          )
        case "sweep" =>
          LD2Custody.sweepPosition(ctx, clContracts, livePosition, change)
        case "exit" =>
          LD2Custody.exitPosition(ctx, clContracts, livePosition, change)
        case "refresh" =>
          LD2Custody.refresh(ctx, clContracts.pool, livePosition, livePosition.policy(5), change)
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

  /** `POST /dex/v2/positions/mint`: create a funded `LD2_CLMint` request box owned by this wallet. */
  def fundMint(body: JsObject): JsObject = withMutationLock("fund mint") { ctx =>
    val reserves = LD2SwapMath.Reserves(
      realX = requireNonNegativeLong(body, "realX"),
      realY = requireNonNegativeLong(body, "realY"),
      virtualX = requireBigInt(body, "virtualX"),
      virtualY = requireBigInt(body, "virtualY")
    )
    val policy = requirePolicy(body, "policy", 6)
    val seed   = LD2Genesis.CLSeed(reserves, requirePositiveLong(body, "rentBuffer"), policy)

    val description  = requireField[String](body, "description")
    val name         = requireField[String](body, "name")
    val ownerScript  = wallet.contract
    val requestBox   = LD2Genesis.clRequest(clContracts, seed, ownerScript, ownerScript.sigmaBoolean.get, name, description)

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
      val requestBoxId = parseHexId(requestId).toString
      if (nodeApi.unconfirmedInputByBoxId(requestBoxId).get.nonEmpty) {
        throw LithosStateChanged("The V2 mint request already has an unconfirmed spend")
      }

      val requestBox = nodeApi.indexedBoxById(requestBoxId).get
        .filterNot(_.isSpent)
        .map(_.box)
        .orElse(nodeApi.unconfirmedOutputByBoxId(requestBoxId).get)
        .map(_.toInputUTXO(ctx))
        .filter(_.contract == clContracts.mint)
        .getOrElse(throw LithosNotFound(s"No live V2 mint request $requestBoxId"))

      val custodyPlan =
        if (refund) {
          val refundContract = LD2Genesis.clRefundContract(clContracts, requestBox)
          require(wallet.signableTrees(refundContract.ergoTreeHex), "The mint refund key does not belong to this wallet")
          LD2Custody.Plan(minerFee, Seq.empty, fundingInputs =>
            TxBuilder(ctx)
              .setInputs((requestBox.withCtxVar(0, ErgoValue.of(1.toByte)) +: fundingInputs): _*)
              .setOutputs(UTXO(refundContract, requestBox.value, requestBox.tokens))
              .buildTx(minerFee, wallet.p2pk)
          )
        } else {
          val mintTerms = LD2Genesis.clTerms(clContracts, requestBox)
          val ownerNftValue = LDGenesisBuilder.nftBox(mintTerms.owner, requestBox.id, mintTerms.name, mintTerms.description).value
          LD2Custody.Plan(Math.addExact(ownerNftValue, minerFee), Seq.empty, fundingInputs =>
            LD2Genesis.clMint(
              ctx, clContracts, requestBox, fundingInputs,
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
   * (when `refresh = true`) a bounty-funded rent renewal of the oldest eligible idle hub/CL pool.
   */
  def maintain(minPendingX: Option[Long], minPendingY: Option[Long], refresh: Boolean): Option[JsObject] =
    // A daily refresh can wait for a flush that starts at the same time; periodic flushes skip immediately if busy.
    withMutationLock("maintenance", waitMs = if (refresh) 15000L else 0L) { ctx =>
      val liveHubOpt = hubContractsOpt.flatMap(hub => index.v2Hub(ctx, hub).get.map(hub -> _))
      val flushCandidate = liveHubOpt.filter { case (_, hubPool) =>
        hubPool.session.head < ctx.getHeight &&
        (minPendingX.exists(hubPool.balances(0) >= _) || minPendingY.exists(hubPool.balances(1) >= _))
      }

      flushCandidate.map { case (hub, hubPool) =>
        val vaultBox = index.v2Vault(ctx, hub).get.getOrElse(
          throw LithosUnavailable("The V2 vault moved during maintenance")
        )
        reserveSignAndBroadcast(LD2Custody.flush(ctx, hub, hubPool, vaultBox, wallet.p2pk), "scheduled-flush")
      }.orElse {
        if (!refresh) {
          None
        } else {
          val hubEntries = liveHubOpt.toVector.map { case (hub, hubPool) => (hubPool, hub.pool, LDHelpers.MIN_RENT) }
          val clEntries  = index.v2PositionsForRefresh(ctx, clContracts).get.map(pos => (pos, clContracts.pool, pos.policy(5)))

          // The rent buffer covers the fee. The builder leaves sub-minimum change in the buffer.
          (hubEntries ++ clEntries)
            .filter { case (pool, _, minRentFloor) =>
              pool.session.head < ctx.getHeight &&
              pool.balances(2) - minRentFloor >= minerFee &&
              ctx.getHeight.toLong - pool.input.input.getCreationHeight > LD2Custody.RefreshAge
            }
            .sortBy(_._1.input.input.getCreationHeight)
            .headOption
            .map { case (oldestPool, scripts, minRentFloor) =>
              reserveSignAndBroadcast(LD2Custody.refresh(ctx, scripts, oldestPool, minRentFloor, wallet.p2pk), "scheduled-refresh")
            }
        }
      }
    }

  /** Renew at most one aged provision whose bearer NFT is held by this wallet. */
  def maintainProvisions(): Option[JsObject] = withMutationLock("provision maintenance") { ctx =>
    hubContractsOpt.flatMap { hub =>
      val confirmedAndUnspent = MempoolOptions(excludeMempoolSpent = true)
      val oldest = nodeApi.unspentBoxesByTokenId(hub.provisionToken.toString, Paging(0, MaxProvisionRenewalReads),
        SortDirection.Asc, confirmedAndUnspent).get
      val eligible = oldest.iterator
        .filter(entry => ctx.getHeight.toLong - entry.box.creationHeight > LD2Custody.ProvisionRefreshAge)
        .flatMap(entry => Try(LD2Custody.provision(entry.box.toInputUTXO(ctx), hub)).toOption)
        .find { provision =>
          nodeApi.unspentBoxesByTokenId(provision.ownerId.toString, Paging(0, 2), SortDirection.Desc,
            confirmedAndUnspent).toOption.exists(_.exists { entry =>
            wallet.signableTrees(entry.ergoTree) &&
              entry.assets.exists(asset => asset.tokenId == provision.ownerId.toString && asset.amount == 1L)
          })
        }
      eligible.map { provision =>
        val plan = LD2Custody.refreshProvision(ctx, hub, provision, wallet.p2pk)
        reserveSignAndBroadcast(plan, "scheduled-refresh-provision", Vector("provisionBoxId"))
      }
    }
  }

  // ── Internal lookups, wallet submission & JSON validation helpers ──────────────────────────────

  private def fetchAuthenticatedPool(ctx: BlockchainContext, poolIdHex: String): LD2Swaps.Pool = {
    val targetId = parseHexId(poolIdHex)
    hubContractsOpt
      .filter(_.poolNft == targetId)
      .fold(fetchAuthenticatedPosition(ctx, targetId)) { hub =>
        index.v2Hub(ctx, hub).get.getOrElse(throw LithosNotFound(s"No authenticated V2 hub $targetId"))
      }
  }

  private def fetchAuthenticatedPosition(ctx: BlockchainContext, positionId: ErgoId): LD2Swaps.Pool =
    index.v2Position(ctx, positionId, clContracts).get.getOrElse(
      throw LithosNotFound(s"No authenticated V2 position $positionId")
    )

  private def fetchAuthenticatedProvision(ctx: BlockchainContext,
                                          contracts: LD2Contracts.Hub,
                                          rawBoxId: String): LD2Custody.Provision = {
    val boxId = parseHexId(rawBoxId).toString
    val rawProvision = LDBoxes.provisionById(
      ctx, nodeApi, boxId, contracts.provision.ergoTreeHex, contracts.provisionToken.toString
    )
    LD2Custody.provision(rawProvision.box, contracts)
  }

  private def requireIdleSession(ctx: BlockchainContext, pool: LD2Swaps.Pool): Unit =
    if (pool.session.head >= ctx.getHeight) {
      throw LithosUnprocessable("The V2 position has a protected session at this height")
    }

  private def verifyExpectedBoxId(inputBox: InputUTXO, body: JsObject, fieldName: String): Unit =
    if (parseHexId(requireField[String](body, fieldName)) != inputBox.id) {
      throw LithosStateChanged(
        "The V2 pool changed. Refresh its state and retry",
        poolBoxId = Some(inputBox.id.toString)
      )
    }

  /**
   * Reserve any required bearer owner NFT box and ERG/token funding boxes, sign the assembled
   * transaction, broadcast it via [[EngineBroadcast]], and attach any named output box IDs.
   */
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
    pools.groupBy(_.input.tokens.head.id.toString).toVector.sortBy(_._1).map(_._2.head)

  private def serializePoolView(ctx: BlockchainContext, pool: LD2Swaps.Pool): JsObject =
    Json.obj(
      "poolId"         -> pool.input.tokens.head.id.toString,
      "poolBoxId"      -> pool.input.id.toString,
      "kind"           -> (if (pool.input.tokens.head.amount == 2L) "CL" else "hub"),
      "realX"          -> pool.reserves.realX.toString,
      "realY"          -> pool.reserves.realY.toString,
      "virtualX"       -> pool.reserves.virtualX.toString,
      "virtualY"       -> pool.reserves.virtualY.toString,
      "pendingX"       -> pool.balances(0).toString,
      "pendingY"       -> pool.balances(1).toString,
      "rentBuffer"     -> pool.balances(2).toString,
      "tokenY"         -> pool.tokenY.toString,
      "policy"         -> pool.policy.map(_.toString),
      "publicReady"    -> pool.publicReadyAt(ctx.getHeight),
      "creationHeight" -> pool.input.input.getCreationHeight
    )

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
