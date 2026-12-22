package lithosdex.v2

import org.ergoplatform.sdk.ErgoId

import scala.collection.mutable

/**
 * Off-chain route planner for LithosDex V2 chained orders (`LD2_ChainOrder`).
 *
 * Given the listed venue set (full-range V2 pools, CL positions, the V1 ERG/LIT hub, and any
 * configured legacy ErgoDEX venues), finds simple 2-to-4-hop paths from `tokenIn` to `tokenOut`,
 * simulates each hop's batch settlement and the whole route's routing fee (`LD2Settlement.settleRoute`),
 * splits a trade between a direct order and a chained order at equal marginal price when both beat
 * either alone, and derives per-step arrival minimums consistent with `minOutput` so an over-holding
 * producer cannot stall a route within the trader's slippage tolerance.
 */
object LD2ChainPlanner {

  private final val MaxCandidatePaths: Int   = 64
  private final val MaxSplitPaths: Int       = 4
  private final val MinSplitLegBps: Long     = 100L // at least 1% of amountIn on each leg of a split
  // The direct/chain split is placed to 1 part in this many of the trade. Output is flat around the best
  // split, so what a finer search adds is this fraction squared.
  private final val SplitPrecision: Long     = 10000L
  private final val GoldenRatio: Double      = (math.sqrt(5.0) - 1.0) / 2.0
  private final val FullRoutedWeight: Long   = 100000000L
  private final val FallbackPoolId: Array[Byte] = Array.fill[Byte](32)(0)

  /** One simulated hop along a planned route. */
  final case class HopQuote(tokenIn: Option[ErgoId],
                            tokenOut: Option[ErgoId],
                            amountIn: Long,
                            amountOut: Long,
                            holdback: Long,
                            forwardAmount: Long,
                            legacy: Boolean,
                            venuesUsed: Vector[ErgoId])

  /**
   * Complete planned chained order for one path and input amount. `v2ShareBps` is how much of the
   * route V2 pools carry and `routingFeeBps` the fee rate it sets. `routingCost` is what routing
   * takes from the trader in raw `tokenOut`, per-hop shares of savings included.
   */
  final case class ChainPlan(path: Vector[LD2Chains.Step],
                             hops: Vector[HopQuote],
                             expectedFinalNet: Long,
                             expectedExcess: Vector[(Option[ErgoId], Long)],
                             v2ShareBps: Long,
                             routingFeeBps: BigDecimal,
                             routingCost: Long,
                             feeTiers: Long,
                             namedVenues: Vector[ErgoId]) {
    def amountIn: Long = path.head.minAmount
    def minOut: Long   = path.last.minAmount
  }

  /**
   * Combined wallet plan for a trade: either `"chain-only"`, `"split"` (direct `LD2_Order` +
   * `LD2_ChainOrder` at equal marginal price), or `"direct-only"` when no chain improves on the
   * direct pair.
   */
  final case class SplitPlan(mode: String,
                             tokenIn: Option[ErgoId],
                             tokenOut: Option[ErgoId],
                             totalAmountIn: Long,
                             directAmountIn: Long,
                             directExpectedOut: Long,
                             directMinOut: Long,
                             directVenues: Vector[ErgoId],
                             chainAmountIn: Long,
                             chain: Option[ChainPlan],
                             totalExpectedOut: Long,
                             directOnlyOut: Long,
                             chainOnlyOut: Long) {
    /** The wallet places a split in two transactions and either single order in one. */
    def placements: Int = if (directAmountIn > 0L && chainAmountIn > 0L) 2 else 1

    /** Execution fee tiers the plan pays: one for a direct order, and the chain's own. */
    def feeTiers: Long =
      (if (directAmountIn > 0L) 1L else 0L) + (if (chainAmountIn > 0L) chain.fold(0L)(_.feeTiers) else 0L)
  }

  /**
   * Find simple paths of 2 to `maxHops` hops (3 to `maxHops + 1` distinct assets) from `tokenIn`
   * to `tokenOut` across listed pairs with positive output liquidity, capped at [[MaxCandidatePaths]].
   */
  def findPaths(entries: Seq[LD2Settlement.Entry],
                tokenIn: Option[ErgoId],
                tokenOut: Option[ErgoId],
                maxHops: Int = LD2Chains.MaxHops): Vector[Vector[Option[ErgoId]]] = {
    if (tokenIn == tokenOut || maxHops < LD2Chains.MinHops) return Vector.empty
    val cappedMax = math.min(maxHops, LD2Chains.MaxHops)

    // Directed adjacency: asset -> neighbor assets that have at least one usable venue in that direction.
    val adj = mutable.LinkedHashMap.empty[Option[ErgoId], mutable.LinkedHashSet[Option[ErgoId]]]
    val edgeDepth = mutable.HashMap.empty[(Option[ErgoId], Option[ErgoId]), BigInt]
    entries.foreach { e =>
      val aX = fromCanon(e.tokenX)
      val aY = fromCanon(e.tokenY)
      if (e.usable(sellsX = true)) {
        adj.getOrElseUpdate(aX, mutable.LinkedHashSet.empty) += aY
        val k = (aX, aY)
        edgeDepth.put(k, edgeDepth.getOrElse(k, BigInt(0)) + BigInt(e.curY))
      }
      if (e.usable(sellsX = false)) {
        adj.getOrElseUpdate(aY, mutable.LinkedHashSet.empty) += aX
        val k = (aY, aX)
        edgeDepth.put(k, edgeDepth.getOrElse(k, BigInt(0)) + BigInt(e.curX))
      }
    }

    val found = Vector.newBuilder[Vector[Option[ErgoId]]]
    var count = 0

    def dfs(cur: Option[ErgoId], path: Vector[Option[ErgoId]], visited: Set[Option[ErgoId]]): Unit = {
      if (count >= MaxCandidatePaths) return
      val hops = path.size - 1
      if (hops >= cappedMax) return
      val neighbors = adj.getOrElse(cur, mutable.LinkedHashSet.empty).toVector
        .filterNot(visited)
        .sortBy { n =>
          // Prefer reaching target directly once >= 1 hop done, then ERG/LIT hubs, then deeper pools.
          val hit = if (n == tokenOut && hops >= 1) 0 else 1
          val hub = if (n.isEmpty) 0 else 1
          (hit, hub, -edgeDepth.getOrElse((cur, n), BigInt(0)), assetSortKey(n))
        }
      neighbors.foreach { next =>
        if (count < MaxCandidatePaths) {
          val nextPath = path :+ next
          if (next == tokenOut) {
            if (nextPath.size - 1 >= LD2Chains.MinHops) {
              found += nextPath
              count += 1
            }
          } else if (nextPath.size - 1 < cappedMax) {
            dfs(next, nextPath, visited + next)
          }
        }
      }
    }

    dfs(tokenIn, Vector(tokenIn), Set(tokenIn))
    found.result()
  }

  /**
   * Simulate a direct settlement order selling `amountIn` of `tokenIn` for `tokenOut`.
   * Returns `(expectedNetOut, usedVenueIds)`.
   */
  def quoteDirect(params: LD2Settlement.Params,
                  entries: Seq[LD2Settlement.Entry],
                  liveVenues: Seq[LD2SettlementBuilder.Venue],
                  tokenIn: Option[ErgoId],
                  tokenOut: Option[ErgoId],
                  amountIn: Long): Option[(Long, Vector[ErgoId])] = {
    if (amountIn <= 0L || tokenIn == tokenOut) return None
    val (px, py) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val sellsX   = LD2Settlement.canon(tokenIn).sameElements(px)
    val onPair   = entries.filter(_.onPair(px, py))
    if (onPair.isEmpty) return None
    val liveOnPair = liveVenues.filter(v => v.entry.onPair(px, py))

    simulateHop(params, onPair, liveOnPair, amountIn, sellsX).map { case (out, _, usedIds) => (out, usedIds) }
  }

  /**
   * The same direct settlement order as [[quoteDirect]], with the legs its residual takes, any
   * one-per-transaction leg first as a batch orders them. None when no live venue on the pair can take it.
   */
  def directLegs(params: LD2Settlement.Params,
                 entries: Seq[LD2Settlement.Entry],
                 liveVenues: Seq[LD2SettlementBuilder.Venue],
                 tokenIn: Option[ErgoId],
                 tokenOut: Option[ErgoId],
                 amountIn: Long): Option[(Long, Vector[LD2SettlementBuilder.PlannedLeg])] = {
    if (amountIn <= 0L || tokenIn == tokenOut) return None
    val (px, py) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val sellsX   = LD2Settlement.canon(tokenIn).sameElements(px)
    val onPair   = entries.filter(_.onPair(px, py))
    val live     = liveVenues.filter(_.entry.onPair(px, py))
    if (onPair.isEmpty || live.isEmpty) return None
    LD2SettlementBuilder.splitResidual(params, onPair, live, amountIn, sellsX).filter(_.nonEmpty).flatMap { legs =>
      val ordered = legs.filter(_.venue.onePerTx) ++ legs.filterNot(_.venue.onePerTx)
      val batch = LD2Settlement.batch(
        params, onPair,
        orderedX = if (sellsX) BigInt(amountIn) else BigInt(0),
        orderedY = if (sellsX) BigInt(0) else BigInt(amountIn),
        legs = ordered.map(_.toSettlementLeg)
      )
      val owed = batch.owedFor(BigInt(amountIn), sellsX)
      if (owed <= 0 || !owed.isValidLong) None else Some((owed.toLong, ordered))
    }
  }

  /**
   * `listed` as a block's orders find it. Before it fills the orders waiting on a pair, a settlement runs the arb
   * the pair can take, so an order on an out-of-band pair fills at the prices that arb leaves.
   */
  def afterOpeningArbs(params: LD2Settlement.Params,
                       listed: Vector[LD2SettlementBuilder.Venue]): Vector[LD2SettlementBuilder.Venue] = {
    val moved = listed.groupBy(v => (v.entry.tokenX.toVector, v.entry.tokenY.toVector)).values.flatMap { onPair =>
      val entries = onPair.map(_.entry)
      val outOfBand = entries.exists(a => entries.exists(b => LD2Settlement.bandAbove(a, b)))
      if (!outOfBand) Vector.empty
      else LD2SettlementBuilder.planArbitrage(params, entries, onPair).getOrElse(Vector.empty)
        .flatMap(leg => leg.venue.afterSwap(leg.amountIn, leg.sellsX))
    }.map(v => v.idHex -> v).toMap
    listed.map(v => moved.getOrElse(v.idHex, v))
  }

  /** A direct order's fill through the listed V2 venues and `slotZero`, the one output-0 venue it may trade. */
  final case class DirectAlternative(slotZero: Option[LD2SettlementBuilder.Venue], amountOut: Long,
                                     legs: Vector[LD2SettlementBuilder.PlannedLeg])

  /**
   * [[directLegs]] at full size with each output-0 venue on the pair listed alone beside every other venue, after
   * the arb that list opens with.
   * A batch trades at most one such venue, and among those listed the contract admits only the best starting
   * rate, so a shallow pool with the better start can stand in front of a deeper one that returns more.
   */
  def directAlternatives(params: LD2Settlement.Params,
                         liveVenues: Seq[LD2SettlementBuilder.Venue],
                         tokenIn: Option[ErgoId],
                         tokenOut: Option[ErgoId],
                         amountIn: Long): Vector[DirectAlternative] = {
    if (amountIn <= 0L || tokenIn == tokenOut) return Vector.empty
    val (px, py) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val slotZero = liveVenues.filter(v => v.onePerTx && v.entry.onPair(px, py)).toVector
    slotZero.flatMap { chosen =>
      val others = slotZero.filterNot(_.idHex == chosen.idHex).map(_.idHex)
      val listed = afterOpeningArbs(params, liveVenues.filter(v => v.entry.onPair(px, py) && !others.contains(v.idHex)).toVector)
      directLegs(params, listed.map(_.entry), listed, tokenIn, tokenOut, amountIn)
        .map { case (out, legs) => DirectAlternative(Some(chosen), out, legs) }
    }
  }

  /**
   * The absolute minimum to suggest for an order whose best executable quote is `best`: `best` less
   * `slippageBps`, rounded down, or the trader's `entered` minimum when that is higher. At least 1.
   */
  def suggestedMinOutput(best: Long, slippageBps: Long, entered: Option[Long]): Long = {
    require(slippageBps >= 0L && slippageBps <= 10000L, "slippageBps must be between 0 and 10000")
    val fromBest = (BigInt(best) * (10000L - slippageBps) / 10000).toLong
    math.max(1L, math.max(fromBest, entered.getOrElse(0L)))
  }

  /**
   * Simulate a chained order along `pathAssets` for `amountIn`, including the default producer's
   * low-biased holdback estimate, whole-route settlement (`LD2Settlement.settleRoute`),
   * per-step arrival minimums consistent with `minOut`, and default named venues.
   */
  def quoteChain(params: LD2Settlement.Params,
                 entries: Seq[LD2Settlement.Entry],
                 liveVenues: Seq[LD2SettlementBuilder.Venue],
                 pathAssets: Vector[Option[ErgoId]],
                 amountIn: Long,
                 minOut: Long = 1L,
                 explicitStepMins: Option[Vector[Long]] = None): Option[ChainPlan] = {
    val hops = pathAssets.size - 1
    if (amountIn <= 0L || minOut <= 0L || hops < LD2Chains.MinHops || hops > LD2Chains.MaxHops) return None
    if (pathAssets.distinct.size != pathAssets.size) return None
    val pathCanon = pathAssets.map(LD2Settlement.canon)

    // Pass 1: simulate with zero holdback to estimate baseline hop outputs and per-hop top-ups.
    type Pass = (Vector[HopQuote], Vector[LD2Settlement.HopRecord], LD2Settlement.RouteSettlement)
    def runPass(holdbacks: Vector[Long]): Option[Pass] = {
      var curIn = amountIn
      val quotesBuf = Vector.newBuilder[HopQuote]
      val recsBuf   = Vector.newBuilder[LD2Settlement.HopRecord]
      var h = 0
      while (h < hops) {
        val fromA = pathAssets(h)
        val toA   = pathAssets(h + 1)
        val (px, py) = LD2SettlementBuilder.canonicalPair(fromA, toA)
        val sellsX   = pathCanon(h).sameElements(px)
        val onPair   = entries.filter(_.onPair(px, py))
        val live     = liveVenues.filter(v => v.entry.onPair(px, py))
        val (hopOut, rawRec, usedIds) = simulateHop(params, onPair, live, curIn, sellsX).getOrElse(return None)
        val hb = if (h == hops - 1 || rawRec.pools.isEmpty) 0L else math.max(0L, math.min(holdbacks(h), hopOut - 1L))
        val fwd = hopOut - hb
        if (fwd <= 0L) return None
        quotesBuf += HopQuote(fromA, toA, curIn, hopOut, hb, fwd, rawRec.legacy, usedIds)
        recsBuf += rawRec.copy(holdback = hb)
        curIn = fwd
        h += 1
      }
      val recs = recsBuf.result()
      val settled = LD2Settlement.settleRoute(params, entries, pathCanon, recs.init, recs.last)
      Some((quotesBuf.result(), recs, settled))
    }

    val noHoldbacks = Vector.fill(hops)(0L)
    val baseline = runPass(noHoldbacks).getOrElse(return None)
    // Pass 2: the default producer's holdback on each non-last hop, re-estimated with the holdbacks in
    // place, then halved until the final net clears minOut, as LD2Chains.estimateHoldback does per hop.
    def aimedAt(settled: LD2Settlement.RouteSettlement): Vector[Long] = (0 until hops).map { h =>
      if (h == hops - 1) 0L
      else LD2Chains.aimHoldback(settled.heldSplits(h).owed).min(BigInt(Long.MaxValue)).toLong
    }.toVector
    var aimedHbs = aimedAt(baseline._3)
    var rounds = 1
    var converged = Option.empty[Pass]
    while (converged.isEmpty && aimedHbs.exists(_ > 0L) && rounds < LD2Chains.HoldbackRounds) {
      val quoted = runPass(aimedHbs)
      val next = quoted.map(pass => aimedAt(pass._3)).getOrElse(noHoldbacks)
      if (next == aimedHbs) converged = quoted
      aimedHbs = next
      rounds += 1
    }
    var held = Option.empty[Pass]
    var tries = 0
    while (held.isEmpty && aimedHbs.exists(_ > 0L) && tries < 8) {
      // A converged pass used exactly this vector. A halved vector needs a fresh simulation.
      held = converged.orElse(runPass(aimedHbs)).filter(_._3.finalNet >= minOut)
      converged = None
      aimedHbs = aimedHbs.map(_ / 2L)
      tries += 1
    }

    val (hopQuotes, _, settled) = held.getOrElse(baseline)

    if (settled.finalNet <= 0 || !settled.finalNet.isValidLong) return None
    val expFinalNet = settled.finalNet.toLong

    val steps: Vector[LD2Chains.Step] = explicitStepMins match {
      case Some(mins) if mins.size == pathAssets.size =>
        pathAssets.zip(mins).map { case (a, m) => LD2Chains.Step(a, m) }
      case _ =>
        pathAssets.indices.map { i =>
          val minAmt =
            if (i == 0) amountIn
            else if (i == hops) minOut
            else {
              val fwd = hopQuotes(i - 1).forwardAmount
              val scaled = BigInt(fwd) * BigInt(minOut) / BigInt(expFinalNet)
              scaled.max(BigInt(1)).min(BigInt(fwd)).toLong
            }
          LD2Chains.Step(pathAssets(i), minAmt)
        }.toVector
    }

    val excess: Vector[(Option[ErgoId], Long)] = settled.heldSplits.collect {
      case hs if hs.excess > 0 && hs.excess.isValidLong => (pathAssets(hs.hopIndex + 1), hs.excess.toLong)
    }

    val namedVenues = defaultNamedVenues(entries, pathAssets, hopQuotes)
    if (namedVenues.isEmpty) return None

    Some(ChainPlan(
      path = steps,
      hops = hopQuotes,
      expectedFinalNet = expFinalNet,
      expectedExcess = excess,
      v2ShareBps = settled.v2ShareBps.toLong,
      routingFeeBps = params.chainTargetBps(settled.v2ShareBps.toLong),
      routingCost = settled.routingCost.min(BigInt(Long.MaxValue)).toLong,
      feeTiers = settled.tiers,
      namedVenues = namedVenues
    ))
  }

  /** The most one venue alone pays for `amountIn` outside a settlement, and that venue. */
  def bestPublicSwap(liveVenues: Seq[LD2SettlementBuilder.Venue],
                     tokenIn: Option[ErgoId],
                     tokenOut: Option[ErgoId],
                     amountIn: Long): Option[(Long, ErgoId)] = {
    if (amountIn <= 0L || tokenIn == tokenOut) return None
    val (px, py) = LD2SettlementBuilder.canonicalPair(tokenIn, tokenOut)
    val sellsX   = LD2Settlement.canon(tokenIn).sameElements(px)
    val quotes = for {
      venue <- liveVenues if venue.entry.onPair(px, py) && amountIn <= venue.maxInput(sellsX)
      out   <- venue.publicQuote(amountIn, sellsX) if out > 0L
    } yield (out, new ErgoId(venue.entry.id))
    if (quotes.isEmpty) None else Some(quotes.sortBy { case (out, id) => (-out, id.toString) }.head)
  }

  /**
   * The most a trader gets by swapping twice themselves, each time in one venue outside a
   * settlement, and the asset held in between. Pool fees are in, network fees are not, and nothing
   * protects the trader between the two swaps.
   */
  def manualTwoSwap(entries: Seq[LD2Settlement.Entry],
                    liveVenues: Seq[LD2SettlementBuilder.Venue],
                    tokenIn: Option[ErgoId],
                    tokenOut: Option[ErgoId],
                    amountIn: Long): Option[(Long, Option[ErgoId])] = {
    val quotes = for {
      path      <- findPaths(entries, tokenIn, tokenOut, maxHops = 2)
      (mid, _)  <- bestPublicSwap(liveVenues, tokenIn, path(1), amountIn)
      (last, _) <- bestPublicSwap(liveVenues, path(1), tokenOut, mid)
    } yield (last, path(1))
    if (quotes.isEmpty) None else Some(quotes.sortBy { case (out, via) => (-out, assetSortKey(via)) }.head)
  }

  /**
   * ERG per raw unit of every asset reachable from ERG over `entries`, at the current reserves of
   * the deepest venue on each edge. Assets with no path from ERG are absent. Used to value fees and
   * holdings, never to settle anything.
   */
  def ergValues(entries: Seq[LD2Settlement.Entry]): Map[Option[ErgoId], BigDecimal] = {
    // Deepest venue per unordered pair, by the real reserve on each side.
    val deepest = entries.filter(e => e.curX > 0L && e.curY > 0L && e.virtualX >= 0L && e.virtualY >= 0L)
      .groupBy(e => (fromCanon(e.tokenX), fromCanon(e.tokenY)))
      .map { case (pair, es) => pair -> es.maxBy(e => (BigInt(e.curX) * BigInt(e.curY), new ErgoId(e.id).toString)) }
    val sortedPairs = deepest.toVector.sortBy { case ((x, y), _) => (assetSortKey(x), assetSortKey(y)) }
    val values = mutable.LinkedHashMap[Option[ErgoId], BigDecimal](None -> BigDecimal(1))
    var frontier = Vector[Option[ErgoId]](None)
    while (frontier.nonEmpty) {
      val next = Vector.newBuilder[Option[ErgoId]]
      frontier.foreach { asset =>
        val known = values(asset)
        sortedPairs.foreach { case ((x, y), e) =>
          // Spot price on the shifted curve: Y per X is (realY + virtualY) / (realX + virtualX).
          val sx = BigDecimal(e.curX) + BigDecimal(e.virtualX)
          val sy = BigDecimal(e.curY) + BigDecimal(e.virtualY)
          if (x == asset && !values.contains(y)) { values.put(y, known * sx / sy); next += y }
          else if (y == asset && !values.contains(x)) { values.put(x, known * sy / sx); next += x }
        }
      }
      frontier = next.result()
    }
    values.toMap
  }

  /** Value the complete fee in raw output units, rounding up once per plan. */
  final case class RouteFees(tierNanoErg: BigDecimal, placementNanoErg: Long, nanoErgPerOutput: BigDecimal) {
    require(tierNanoErg >= 0 && placementNanoErg >= 0L && nanoErgPerOutput > 0)

    def costOut(tiers: Long, placements: Int): BigInt = {
      val total = tierNanoErg * tiers + BigDecimal(placementNanoErg) * placements
      BigInt(total.bigDecimal.divide(nanoErgPerOutput.bigDecimal, 0, java.math.RoundingMode.CEILING).toBigInteger)
    }
  }

  /**
   * Plan a trade from `tokenIn` to `tokenOut` of size `amountIn` with total minimum `minOutput`.
   *
   * When `splitDirect` is true and both a direct pair and a 2–4 hop route exist, solves the
   * equal-marginal-price split `(directAmount, chainAmount)` maximizing `directOut(d) + chainOut(amountIn - d)`.
   *
   * Routes are compared net of Lithos execution fees: a direct order pays one tier, a chain its
   * `feeTiers`, and a split both. `tierValueOut` is one tier's value in raw `tokenOut`; at 0 the
   * comparison is gross, as before fees were weighed.
   */
  def plan(params: LD2Settlement.Params,
           entries: Seq[LD2Settlement.Entry],
           liveVenues: Seq[LD2SettlementBuilder.Venue],
           tokenIn: Option[ErgoId],
           tokenOut: Option[ErgoId],
           amountIn: Long,
           minOutput: Long,
           splitDirect: Boolean = true,
           explicitPath: Option[Vector[Option[ErgoId]]] = None,
           explicitStepMins: Option[Vector[Long]] = None,
           tierValueOut: Long = 0L): Option[SplitPlan] = {
    if (tierValueOut < 0L) return None
    val fees = if (tierValueOut == 0L) None else Some(RouteFees(BigDecimal(tierValueOut), 0L, BigDecimal(1)))
    planWithFees(params, entries, liveVenues, tokenIn, tokenOut, amountIn, minOutput,
      splitDirect, explicitPath, explicitStepMins, fees)
  }

  /** Wallet ranking includes one placement per order. Without a price, compare gross payouts. */
  def planWithFees(params: LD2Settlement.Params,
                   entries: Seq[LD2Settlement.Entry],
                   liveVenues: Seq[LD2SettlementBuilder.Venue],
                   tokenIn: Option[ErgoId],
                   tokenOut: Option[ErgoId],
                   amountIn: Long,
                   minOutput: Long,
                   splitDirect: Boolean,
                   explicitPath: Option[Vector[Option[ErgoId]]],
                   explicitStepMins: Option[Vector[Long]],
                   fees: Option[RouteFees]): Option[SplitPlan] = {
    if (amountIn <= 0L || minOutput <= 0L || tokenIn == tokenOut) return None
    def net(out: Long, tiers: Long, placements: Int = 1): BigInt =
      BigInt(out) - fees.fold(BigInt(0))(_.costOut(tiers, placements))

    val directOnlyOpt = quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, amountIn)
    val directOnlyOut = directOnlyOpt.map(_._1).getOrElse(0L)
    val directDefaultVenues = defaultPairVenues(entries, tokenIn, tokenOut, directOnlyOpt.map(_._2).getOrElse(Vector.empty))

    val candidates: Vector[Vector[Option[ErgoId]]] = explicitPath match {
      case Some(p) => Vector(p)
      case None    => findPaths(entries, tokenIn, tokenOut)
    }

    val quotedFull: Vector[(Vector[Option[ErgoId]], ChainPlan)] = candidates.flatMap { path =>
      quoteChain(params, entries, liveVenues, path, amountIn, minOutput, explicitStepMins).map(path -> _)
    }.sortBy { case (p, cp) => (-net(cp.expectedFinalNet, cp.feeTiers), p.size, p.map(assetSortKey).mkString(",")) }

    if (quotedFull.isEmpty) {
      return directOnlyOpt.map { case (dOut, _) =>
        SplitPlan(
          mode = "direct-only",
          tokenIn = tokenIn,
          tokenOut = tokenOut,
          totalAmountIn = amountIn,
          directAmountIn = amountIn,
          directExpectedOut = dOut,
          directMinOut = minOutput,
          directVenues = directDefaultVenues,
          chainAmountIn = 0L,
          chain = None,
          totalExpectedOut = dOut,
          directOnlyOut = dOut,
          chainOnlyOut = 0L
        )
      }
    }

    val (bestFullPath, bestFullChain) = quotedFull.head
    val chainOnlyOut = bestFullChain.expectedFinalNet

    // If caller supplied an explicit path or disabled direct splitting, return chain-only directly.
    if (!splitDirect || explicitPath.isDefined) {
      return Some(SplitPlan(
        mode = "chain-only",
        tokenIn = tokenIn,
        tokenOut = tokenOut,
        totalAmountIn = amountIn,
        directAmountIn = 0L,
        directExpectedOut = 0L,
        directMinOut = 0L,
        directVenues = Vector.empty,
        chainAmountIn = amountIn,
        chain = Some(bestFullChain),
        totalExpectedOut = chainOnlyOut,
        directOnlyOut = directOnlyOut,
        chainOnlyOut = chainOnlyOut
      ))
    }

    // Optimize directAmount `d in [minLeg, maxDirect]` at equal marginal price over the top paths.
    // Even when full `amountIn` fails direct execution (e.g., due to a multi-legacy noGap envelope),
    // a smaller direct slice `d <= maxDirect` can still clear directly alongside a multi-hop leg.
    val minLeg = math.max(1L, (BigInt(amountIn) * MinSplitLegBps / 10000L).toLong)
    final case class Split(directIn: Long, directOut: Long, total: Long, tiers: Long, path: Vector[Option[ErgoId]]) {
      def netOut: BigInt = net(total, tiers, placements = 2)
    }
    var bestSplit: Option[Split] = None

    if (amountIn >= 2L * minLeg) {
      val upperBound = amountIn - minLeg
      val maxDirect: Long =
        if (directOnlyOut > 0L) upperBound
        else if (quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, minLeg).isEmpty) 0L
        else if (quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, upperBound).isDefined) upperBound
        else {
          var dLo = minLeg
          var dHi = upperBound
          var probeSteps = 0
          while (dHi - dLo > 1L && probeSteps < 36) {
            val mid = dLo + (dHi - dLo) / 2L
            if (quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, mid).isDefined) dLo = mid
            else dHi = mid
            probeSteps += 1
          }
          dLo
        }

      if (maxDirect >= minLeg) {
        quotedFull.take(MaxSplitPaths).foreach { case (path, _) =>
          def evalSplit(d: Long): Option[Split] =
            for {
              (dOut, _) <- quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, d)
              chain     <- quoteChain(params, entries, liveVenues, path, amountIn - d, minOut = 1L)
              if dOut > 0L && chain.expectedFinalNet > 0L
            } yield Split(d, dOut, dOut + chain.expectedFinalNet, 1L + chain.feeTiers, path)
          def total(split: Option[Split]): Long = split.fold(0L)(_.total)

          // Golden-section search: each step keeps one of its two probes and quotes one more.
          var lo = minLeg
          var hi = maxDirect
          def inner(span: Long): Long = (span * GoldenRatio).toLong
          val width = math.max(8L, amountIn / SplitPrecision)
          var probed = Vector.empty[Option[Split]]
          if (hi - lo > width) {
            var d1 = hi - inner(hi - lo)
            var d2 = lo + inner(hi - lo)
            var s1 = evalSplit(d1)
            var s2 = evalSplit(d2)
            while (hi - lo > width) {
              if (total(s1) < total(s2)) {
                lo = d1; d1 = d2; s1 = s2
                d2 = lo + inner(hi - lo); s2 = evalSplit(d2)
              } else {
                hi = d2; d2 = d1; s2 = s1
                d1 = hi - inner(hi - lo); s1 = evalSplit(d1)
              }
            }
            probed = Vector(s1, s2)
          }
          val ends = if (hi - lo <= 8L) (lo to hi).toVector else Vector(lo, hi)
          // Paths can owe different numbers of tiers, so splits are compared by what the trader keeps.
          (probed ++ (ends :+ maxDirect).distinct.map(evalSplit)).flatten.foreach { split =>
            if (bestSplit.forall(_.netOut < split.netOut)) bestSplit = Some(split)
          }
        }
      }
    }

    val directWins = directOnlyOut > 0L && net(directOnlyOut, 1L) >= net(chainOnlyOut, bestFullChain.feeTiers)
    val bestSingle = if (directWins) net(directOnlyOut, 1L) else net(chainOnlyOut, bestFullChain.feeTiers)
    bestSplit match {
      case Some(split) if split.netOut > bestSingle =>
        val d    = split.directIn
        val dOut = split.directOut
        val cAmt = amountIn - d
        val dMin = math.max(1L, (BigInt(minOutput) * BigInt(dOut) / BigInt(split.total)).toLong)
        val cMin = math.max(1L, minOutput - dMin)
        quoteChain(params, entries, liveVenues, split.path, cAmt, cMin).map { splitChain =>
          val dVenues = defaultPairVenues(entries, tokenIn, tokenOut,
            quoteDirect(params, entries, liveVenues, tokenIn, tokenOut, d).map(_._2).getOrElse(Vector.empty))
          SplitPlan(
            mode = "split",
            tokenIn = tokenIn,
            tokenOut = tokenOut,
            totalAmountIn = amountIn,
            directAmountIn = d,
            directExpectedOut = dOut,
            directMinOut = dMin,
            directVenues = dVenues,
            chainAmountIn = cAmt,
            chain = Some(splitChain),
            totalExpectedOut = dOut + splitChain.expectedFinalNet,
            directOnlyOut = directOnlyOut,
            chainOnlyOut = chainOnlyOut
          )
        }.orElse(Some(fallbackSingle(tokenIn, tokenOut, amountIn, minOutput, directOnlyOut, directDefaultVenues, bestFullChain,
          chainWins = !directWins)))

      case _ =>
        Some(fallbackSingle(tokenIn, tokenOut, amountIn, minOutput, directOnlyOut, directDefaultVenues, bestFullChain,
          chainWins = !directWins))
    }
  }

  private def fallbackSingle(tokenIn: Option[ErgoId],
                             tokenOut: Option[ErgoId],
                             amountIn: Long,
                             minOutput: Long,
                             directOnlyOut: Long,
                             directVenues: Vector[ErgoId],
                             bestChain: ChainPlan,
                             chainWins: Boolean): SplitPlan =
    if (chainWins) {
      SplitPlan(
        mode = "chain-only",
        tokenIn = tokenIn,
        tokenOut = tokenOut,
        totalAmountIn = amountIn,
        directAmountIn = 0L,
        directExpectedOut = 0L,
        directMinOut = 0L,
        directVenues = Vector.empty,
        chainAmountIn = amountIn,
        chain = Some(bestChain),
        totalExpectedOut = bestChain.expectedFinalNet,
        directOnlyOut = directOnlyOut,
        chainOnlyOut = bestChain.expectedFinalNet
      )
    } else {
      SplitPlan(
        mode = "direct-only",
        tokenIn = tokenIn,
        tokenOut = tokenOut,
        totalAmountIn = amountIn,
        directAmountIn = amountIn,
        directExpectedOut = directOnlyOut,
        directMinOut = minOutput,
        directVenues = directVenues,
        chainAmountIn = 0L,
        chain = Some(bestChain),
        totalExpectedOut = directOnlyOut,
        directOnlyOut = directOnlyOut,
        chainOnlyOut = bestChain.expectedFinalNet
      )
    }

  /**
   * Simulate one hop on `onPair` using `LD2SettlementBuilder.splitResidual` when live venue boxes
   * exist, falling back to the best single `Entry.quoteNow` otherwise.
   */
  private def simulateHop(params: LD2Settlement.Params,
                          onPair: Seq[LD2Settlement.Entry],
                          liveOnPair: Seq[LD2SettlementBuilder.Venue],
                          amountIn: Long,
                          sellsX: Boolean): Option[(Long, LD2Settlement.HopRecord, Vector[ErgoId])] = {
    if (amountIn <= 0L || onPair.isEmpty) return None
    val plannedOpt =
      if (liveOnPair.nonEmpty) LD2SettlementBuilder.splitResidual(params, onPair, liveOnPair, amountIn, sellsX)
      else None

    plannedOpt match {
      case Some(legs) if legs.nonEmpty =>
        val legacyLegs = legs.filter(_.venue.onePerTx)
        val ordered    = legacyLegs ++ legs.filterNot(_.venue.onePerTx)
        val plan = LD2Settlement.batch(
          params, onPair,
          orderedX = if (sellsX) BigInt(amountIn) else BigInt(0),
          orderedY = if (sellsX) BigInt(0) else BigInt(amountIn),
          legs = ordered.map(_.toSettlementLeg)
        )
        val owed = plan.owedFor(BigInt(amountIn), sellsX)
        if (owed <= 0 || !owed.isValidLong) None
        else {
          val rec = plan.hopRecord(amountIn, sellsX, owed.toLong, holdback = 0L)
          val usedIds = ordered.map(l => new ErgoId(l.venue.entry.id))
          Some((owed.toLong, rec, usedIds))
        }

      // A capped CL quote or failed execution check must not turn into a synthetic fill.
      case _ if liveOnPair.nonEmpty => None
      case _ =>
        // Single-entry fallback (when only `Entry` snapshots are available).
        val bestOpt = onPair
          .filter(_.usable(sellsX))
          .map(e => e -> e.quoteNow(BigInt(amountIn), sellsX))
          .filter { case (_, out) => out > 0 && out.isValidLong }
          .sortBy { case (e, out) => (-out, new ErgoId(e.id).toString) }
          .headOption
        bestOpt.map { case (best, out) =>
          val pools =
            if (best.isV2) Vector(LD2Settlement.HopPool(best.id, 0L, FullRoutedWeight))
            else Vector.empty
          val rec = LD2Settlement.HopRecord(
            routedBps = 10000L,
            legacy = best.onePerTx,
            amountIn = amountIn,
            amountOut = out.toLong,
            rollupAdvance = 0L,
            holdback = 0L,
            pools = pools
          )
          (out.toLong, rec, Vector(new ErgoId(best.id)))
        }
    }
  }

  /**
   * Default permanent venues (`R5`) for a chain: all full-range V2 pools, V1 hub, and legacy
   * ErgoDEX pools across every hop pair and the direct pair, falling back to used CL positions
   * only on pairs with no permanent venue.
   */
  private def defaultNamedVenues(entries: Seq[LD2Settlement.Entry],
                                 pathAssets: Vector[Option[ErgoId]],
                                 hopQuotes: Vector[HopQuote]): Vector[ErgoId] = {
    val ids = mutable.LinkedHashSet.empty[ErgoId]
    // Direct pair first, so the chain always carries a direct-pair limit whenever one is listed.
    defaultPairVenues(entries, pathAssets.head, pathAssets.last, Vector.empty).foreach(ids += _)
    hopQuotes.foreach { hq =>
      defaultPairVenues(entries, hq.tokenIn, hq.tokenOut, hq.venuesUsed).foreach(ids += _)
    }
    ids.toVector
  }

  /** Permanent venues on `(a, b)`, falling back to `fallbackUsed` (e.g. CL positions) when none exist. */
  private def defaultPairVenues(entries: Seq[LD2Settlement.Entry],
                                a: Option[ErgoId],
                                b: Option[ErgoId],
                                fallbackUsed: Vector[ErgoId]): Vector[ErgoId] = {
    val (px, py) = LD2SettlementBuilder.canonicalPair(a, b)
    val onPair   = entries.filter(_.onPair(px, py))
    val permanent = onPair.filter(e => e.kind != LD2Settlement.KindCL).map(e => new ErgoId(e.id)).toVector
    if (permanent.nonEmpty) permanent.distinct
    else {
      val fromUsed = fallbackUsed.filter(id => onPair.exists(e => e.id.sameElements(id.getBytes)))
      if (fromUsed.nonEmpty) fromUsed.distinct
      else onPair.map(e => new ErgoId(e.id)).toVector.distinct
    }
  }

  private def fromCanon(id: Array[Byte]): Option[ErgoId] =
    if (id.sameElements(LD2Settlement.ErgId)) None else Some(new ErgoId(id))

  private def assetSortKey(a: Option[ErgoId]): String = a.fold("")(_.toString)
}
