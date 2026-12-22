package lithosdex.v2

import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaIntType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import sigma.data.SigmaBoolean
import sigma.serialization.ErgoTreeSerializer
import sigma.{Coll, Colls}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.util.Try

/**
 * Builders, parsers, and holdback estimator for chained orders under `LD2_ChainOrder`
 * (`LD2Scripts.Compiled.chainOrder`) and their surplus release boxes under `LD2_ChainSurplus`
 * (`LD2Scripts.Compiled.chainSurplus`).
 *
 * A chain carries a trader-signed path of 2 to 4 hops (3 to 5 distinct assets) with a minimum on
 * arrival for each asset. Each hop joins its pair's settlement batch as an [[LD2Orders.Fill]];
 * non-last hops leave a continuation box carrying the forward balance, earlier holdbacks, and the
 * appended [[LD2Settlement.HopRecord]]. The last hop settles the whole route's saving over the
 * best direct quote, pays the trader's final payout, delivers earlier V2 pool dues through
 * deposit-only legs when live, and parks any remaining earlier dues plus the rollup's top-up in an
 * `LD2_ChainSurplus` box.
 */
object LD2Chains {

  /** Mode codes passed in `CTX(0)` of `LD2_ChainOrder`. */
  final val ModeSettle: Byte = 0
  final val ModeCancel: Byte = 1
  final val ModeExpire: Byte = 2

  final val MinHops: Int = 2
  final val MaxHops: Int = 4

  /** Minimum ERG reserved for the final payout box and for an optional surplus box. */
  final val PayoutBoxErg: Long  = 1000000L
  final val SurplusBoxErg: Long = LD2Settlement.SurplusBoxErg

  /**
   * Default holdback policy: hold back 99.9% of hop k's V2 pools' top-up, re-estimated up to
   * [[HoldbackRounds]] times since holding back changes what later hops carry. The 0.1% keeps an
   * estimate error from returning intermediate change to the trader; the trader's minimum caps it.
   */
  final val HoldbackDiscountBps: Long = 9990L
  final val HoldbackRounds: Int       = 4

  /** The holdback aimed at for an estimated top-up of `owed`. */
  def aimHoldback(owed: BigInt): BigInt = (owed * HoldbackDiscountBps / 10000L).max(BigInt(0))

  /** Maximum V2 pool weight on a fully-routed hop: `10000 bps * 10000`. */
  private val FullRoutedWeight: Long = 100000000L
  private val SyntheticPoolId: Array[Byte] = Array.fill[Byte](32)(0)

  /** One asset step on a chain's path: `None` for ERG, `Some(id)` for a token, and its minimum on arrival. */
  final case class Step(asset: Option[ErgoId], minAmount: Long) {
    require(minAmount > 0L, "Each path step's minimum amount must be positive")
    def assetBytes: Array[Byte] = asset.fold(Array.emptyByteArray)(_.getBytes)
    def canonBytes: Array[Byte] = LD2Settlement.canon(asset)
  }

  /**
   * Trader-signed terms of a chained order. `path` holds 3 to 5 distinct steps:
   * `path.head` is `(tokenIn, originalAmountIn)` and `path.last` is `(tokenOut, minOut)`.
   * Fees (`lithosExecFeeErg`, `lithosExecFeeLit`) are per execution fee tier; a fresh chain funds
   * `hops` tiers (the maximum the route can need), and unused tiers return in the final payout.
   */
  final case class Terms(path: Vector[Step],
                         maxDropBps: Long,
                         lithosExecFeeErg: Long,
                         lithosExecFeeLit: Long,
                         expiryHeight: Int,
                         venues: Vector[ErgoId]) {
    def hops: Int = path.size - 1
    require(hops >= MinHops && hops <= MaxHops, s"A chain must have $MinHops to $MaxHops hops (got $hops)")
    require(path.map(_.asset).distinct.size == path.size, "Chain path assets must be distinct")
    require(maxDropBps >= 0L && maxDropBps <= 10000L, "maxDropBps must be between 0 and 10000")
    require(lithosExecFeeErg >= 0L && lithosExecFeeLit >= 0L, "Execution fees must be nonnegative")
    require(expiryHeight > 0, "Chain expiry height must be positive")
    require(venues.nonEmpty, "A chain must name at least one venue")

    def originalAmountIn: Long = path.head.minAmount
    def minOut: Long           = path.last.minAmount
    def tokenIn: Option[ErgoId]  = path.head.asset
    def tokenOut: Option[ErgoId] = path.last.asset
    def paysLit: Boolean         = lithosExecFeeLit > 0L
    def totalFeeErg: Long        = Math.multiplyExact(hops.toLong, lithosExecFeeErg)
    def totalFeeLit: Long        = Math.multiplyExact(hops.toLong, lithosExecFeeLit)
    def pathCanonBytes: Vector[Array[Byte]] = path.map(_.canonBytes)

    /** Pair `(tokenIn, tokenOut)` traded at `hop`. */
    def hopPair(hop: Int): (Option[ErgoId], Option[ErgoId]) = (path(hop).asset, path(hop + 1).asset)

    /** Reserve ERG beyond path holdings: every hop's ERG fee tier, payout box value, and 0.001 ERG for a surplus box. */
    def requiredReserveErg(payoutBoxErg: Long = PayoutBoxErg): Long = {
      require(payoutBoxErg >= PayoutBoxErg, s"payoutBoxErg must be at least $PayoutBoxErg")
      Math.addExact(Math.addExact(totalFeeErg, payoutBoxErg), SurplusBoxErg)
    }

    /**
     * Reserve a fresh chain is funded with: [[requiredReserveErg]], and at least enough that a box
     * past hop 0 can pay the exit fee from its own ERG and still return the payout box on expiry.
     */
    def fundedReserveErg(payoutBoxErg: Long = PayoutBoxErg): Long =
      math.max(requiredReserveErg(payoutBoxErg),
        Math.addExact(Math.addExact(LD2Settlement.ChainExitFeeErg, payoutBoxErg), SurplusBoxErg))

    /** Total ERG required to fund a fresh chain box. */
    def requiredErg(payoutBoxErg: Long = PayoutBoxErg): Long =
      Math.addExact(if (tokenIn.isEmpty) originalAmountIn else 0L, fundedReserveErg(payoutBoxErg))

    /** R6 register array at `hop` when selling `amountIn`. */
    def r6Fields(amountIn: Long, hop: Int): Array[Long] =
      Array(amountIn, path(hop + 1).minAmount, maxDropBps, lithosExecFeeErg, lithosExecFeeLit,
        originalAmountIn, hop.toLong, expiryHeight.toLong)

    /** Hop `hop` viewed as an [[LD2Orders.Terms]] for shared batch pricing and limit checks. */
    def hopOrderTerms(amountIn: Long, hop: Int): LD2Orders.Terms =
      LD2Orders.Terms(
        tokenIn = path(hop).asset,
        tokenOut = path(hop + 1).asset,
        amountIn = amountIn,
        minOut = path(hop + 1).minAmount,
        maxDropBps = maxDropBps,
        lithosExecFeeErg = lithosExecFeeErg,
        publicExecFeeErg = 0L,
        fallbackHeight = 0,
        expiryHeight = expiryHeight,
        venues = venues,
        lithosExecFeeLit = lithosExecFeeLit
      )

    /** Path amounts held at `hop` when selling `forward` with `records` finished earlier hops. */
    def carriedAmounts(hop: Int, forward: Long, records: Vector[LD2Settlement.HopRecord]): Vector[Long] =
      path.indices.map { j =>
        val held = if (j >= 1 && j <= hop) records(j - 1).holdback else 0L
        Math.addExact(if (j == hop) forward else 0L, held)
      }.toVector

    /** ERG among the path amounts held at `hop`. */
    def ergOnPath(hop: Int, forward: Long, records: Vector[LD2Settlement.HopRecord]): Long = {
      val amounts = carriedAmounts(hop, forward, records)
      path.indices.foldLeft(0L) { (sum, j) =>
        if (path(j).asset.isEmpty) Math.addExact(sum, amounts(j)) else sum
      }
    }

    /** Exact token list held by a chain box at `hop`, merging LIT fees if LIT is on the path. */
    def heldTokens(hop: Int, forward: Long, records: Vector[LD2Settlement.HopRecord], litId: ErgoId): Vector[Token] = {
      val amounts = carriedAmounts(hop, forward, records)
      val byId    = scala.collection.mutable.LinkedHashMap.empty[ErgoId, Long]
      path.indices.foreach { j =>
        path(j).asset.foreach { id =>
          val cur = amounts(j)
          if (cur > 0L) byId.put(id, Math.addExact(byId.getOrElse(id, 0L), cur))
        }
      }
      if (totalFeeLit > 0L) {
        byId.put(litId, Math.addExact(byId.getOrElse(litId, 0L), totalFeeLit))
      }
      byId.iterator.collect { case (id, amt) if amt > 0L => Token(id, amt) }.toVector
    }
  }

  /**
   * A parsed live `LD2_ChainOrder` box at hop `hop`. Implements [[LD2Orders.Fill]] so it enters
   * its hop's settlement batch beside regular orders and stream chunks.
   */
  final case class Chain(input: InputUTXO,
                         recipient: Contract,
                         cancelReg: ErgoValue[_],
                         chain: Terms,
                         amountIn: Long,
                         hop: Int,
                         origin: Array[Byte],
                         records: Vector[LD2Settlement.HopRecord],
                         reserveErg: Long,
                         litId: ErgoId) extends LD2Orders.Fill {

    override lazy val terms: LD2Orders.Terms = chain.hopOrderTerms(amountIn, hop)

    def lastHop: Boolean = hop == chain.hops - 1

    /** Canonical `(tokenX, tokenY)` of the direct pair `(tokenIn, tokenOut)`. */
    def directPair: (Array[Byte], Array[Byte]) =
      LD2SettlementBuilder.canonicalPair(chain.tokenIn, chain.tokenOut)

    /**
     * Only the last hop checks the Lithos fee tier in `LD2_SettlementLogic`; earlier hops pay no
     * execution fee.
     */
    override def settles(params: LD2Settlement.Params, listed: Seq[LD2Settlement.Entry]): Boolean =
      !lastHop || terms.feeTierMet(params, listed, litId)

    /** Bind a non-last hop input (mode 0) pointing at `singletonIdx` and its continuation at `continuationOutIdx`. */
    def settleHop(singletonIdx: Int, continuationOutIdx: Int): InputUTXO = {
      require(!lastHop, "Use settleLastHop for a chain's final hop")
      input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(3.toByte, ErgoValue.of(continuationOutIdx))
    }

    /** Bind a last-hop input (mode 0) pointing at `singletonIdx`, `payoutOutIdx`, and optional `surplusOutIdx` (-1 for none). */
    def settleLastHop(singletonIdx: Int, payoutOutIdx: Int, surplusOutIdx: Int): InputUTXO = {
      require(lastHop, "Use settleHop for a chain's non-last hop")
      val base = input
        .withCtxVar(0.toByte, ErgoValue.of(ModeSettle))
        .withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
        .withCtxVar(2.toByte, ErgoValue.of(payoutOutIdx))
      if (surplusOutIdx >= 0) base.withCtxVar(4.toByte, ErgoValue.of(surplusOutIdx))
      else base
    }

    override def settleFill(singletonIdx: Int, payoutOutIdx: Int, carryOutIdx: Int): InputUTXO =
      if (lastHop) settleLastHop(singletonIdx, payoutOutIdx, surplusOutIdx = -1)
      else settleHop(singletonIdx, carryOutIdx)

    /**
     * Worst-case final payout box at minimum output (every tier charged and a surplus box created),
     * used to verify that `recipient`'s script satisfies the node's box-minimum rule.
     */
    override def settledPayout(bought: Long): UTXO = {
      val minBack = Math.subtractExact(Math.subtractExact(reserveErg, chain.totalFeeErg), SurplusBoxErg)
      val ergOut  = if (chain.tokenOut.isEmpty) Math.addExact(minBack, bought) else minBack
      val toks    = chain.tokenOut.map(id => Token(id, bought)).toSeq
      UTXO(recipient, ergOut, toks, Seq(bytes(origin)))
    }

    /**
     * Build the continuation `LD2_ChainOrder` box after a non-last hop gained `hopOut` units of
     * `path(hop + 1)`, holding back `holdback` for this hop's V2 pools and carrying `hopOut - holdback`
     * forward. Preserves `reserveErg` unchanged and sets `creationHeight = height`.
     */
    def continuation(hopOut: Long, holdback: Long, record: LD2Settlement.HopRecord, height: Int): UTXO = {
      require(!lastHop, "Cannot build a continuation from a chain's last hop")
      require(holdback >= 0L, s"Holdback must be nonnegative, got $holdback")
      val nextForward = Math.subtractExact(hopOut, holdback)
      require(nextForward >= chain.path(hop + 1).minAmount,
        s"Chain forward amount $nextForward falls below step ${hop + 1} minimum ${chain.path(hop + 1).minAmount}")
      require(record.amountOut == hopOut && record.holdback == holdback,
        "Continuation record must match hopOut and holdback")
      val nextHop     = hop + 1
      val nextRecords = records :+ record
      val ergOut      = Math.addExact(reserveErg, chain.ergOnPath(nextHop, nextForward, nextRecords))
      val tokensOut   = chain.heldTokens(nextHop, nextForward, nextRecords, litId)
      chainBox(
        contract = input.contract,
        recipient = recipient,
        cancelReg = cancelReg,
        terms = chain,
        amountIn = nextForward,
        hop = nextHop,
        origin = origin,
        records = nextRecords,
        value = ergOut,
        tokens = tokensOut
      ).setCreationHeight(height)
    }

    /**
     * Build the final payout box to `recipient`, tagged with `origin` in R4:
     * `settlement.finalNet` of the final asset, every earlier holdback's excess in kind,
     * unused LIT fee tiers, and the remaining reserve ERG less charged ERG tiers and any surplus box.
     */
    def finalPayout(settlement: LD2Settlement.RouteSettlement, surplusMade: Boolean): UTXO = {
      require(lastHop, "Final payout applies only at the chain's last hop")
      require(settlement.finalNet >= BigInt(chain.minOut),
        s"Chain finalNet ${settlement.finalNet} falls below minOut ${chain.minOut}")

      var ergSum = BigInt(0)
      val tokMap = scala.collection.mutable.LinkedHashMap.empty[ErgoId, BigInt]
      def addAsset(asset: Option[ErgoId], amount: BigInt): Unit = if (amount != 0) asset match {
        case None     => ergSum += amount
        case Some(id) => tokMap.put(id, tokMap.getOrElse(id, BigInt(0)) + amount)
      }

      addAsset(chain.tokenOut, settlement.finalNet)
      settlement.heldSplits.foreach { hs =>
        if (hs.excess > 0) addAsset(chain.path(hs.hopIndex + 1).asset, hs.excess)
      }
      val unusedLit = BigInt(chain.hops.toLong - settlement.tiers) * chain.lithosExecFeeLit
      if (unusedLit > 0) addAsset(Some(litId), unusedLit)

      val returnedErg = BigInt(reserveErg) - BigInt(settlement.tiers) * chain.lithosExecFeeErg -
        (if (surplusMade) BigInt(SurplusBoxErg) else BigInt(0))
      require(returnedErg >= 0, s"Chain reserve ERG $reserveErg cannot cover ${settlement.tiers} tiers and surplus=$surplusMade")
      addAsset(None, returnedErg)

      require(ergSum.isValidLong && ergSum.toLong >= Parameters.MinFee,
        s"Chain final payout ERG $ergSum falls below minimum box value")
      val tokens = tokMap.iterator.collect { case (id, amt) if amt > 0 =>
        require(amt.isValidLong, s"Chain payout token $id overflows Long: $amt")
        Token(id, amt.toLong)
      }.toVector
      UTXO(recipient, ergSum.toLong, tokens, Seq(bytes(origin)))
    }

    /**
     * Raw `tokenOut` in [[finalPayout]]'s box beyond the output bought: buying ERG, the reserve left
     * after the charged tiers and any surplus box; buying LIT, the unused LIT fees. `lastLegacy`
     * says whether the last hop routed through an ErgoDEX pool or V1 hub.
     */
    def ownFundsInPayout(lastLegacy: Boolean, surplusMade: Boolean): Long = {
      val tiers = math.max(1L, records.count(_.legacy) + (if (lastLegacy) 1L else 0L))
      chain.tokenOut match {
        case None => Math.subtractExact(Math.subtractExact(reserveErg, Math.multiplyExact(tiers, chain.lithosExecFeeErg)),
          if (surplusMade) SurplusBoxErg else 0L)
        case Some(id) if id == litId => Math.multiplyExact(chain.hops - tiers, chain.lithosExecFeeLit)
        case _ => 0L
      }
    }

    /**
     * True when the chain names no venue on the direct pair while at least one venue is listed on
     * it. Such a chain has no direct-pair `maxDropBps` limit and is skipped by the default producer.
     */
    def missingDirectLimit(entries: Seq[LD2Settlement.Entry]): Boolean = {
      val (dx, dy) = directPair
      val directListed = entries.filter(_.onPair(dx, dy))
      if (directListed.isEmpty) false
      else {
        val named = chain.venues.map(_.toString).toSet
        !directListed.exists(e => named(new ErgoId(e.id).toString))
      }
    }
  }

  /** One unreleased V2 pool share stored inside an `LD2_ChainSurplus` box. */
  final case class SurplusShare(poolId: ErgoId, asset: Array[Byte], amount: Long) {
    require(asset.length == 32, "Surplus share asset must be 32 canonical bytes (32 zero bytes for ERG)")
    require(amount >= 0L, "Surplus share amount must be nonnegative")
    def poolIdBytes: Array[Byte] = poolId.getBytes
    def isErg: Boolean = asset.sameElements(LD2Settlement.ErgId)
  }

  /** Result of releasing a [[Surplus]] box in a batch whose leg pool IDs are `legPoolIds` at `height`. */
  final case class SurplusRelease(surplus: Surplus,
                                  timedOut: Boolean,
                                  deliveredDues: Vector[(Array[Byte], Array[Byte], BigInt)],
                                  keptShares: Vector[SurplusShare],
                                  rollupOut: Vector[(Array[Byte], BigInt)],
                                  successor: Option[UTXO])

  /** A parsed live `LD2_ChainSurplus` box. */
  final case class Surplus(input: InputUTXO,
                           shares: Vector[SurplusShare],
                           rollupAsset: Array[Byte],
                           rollupAmount: Long,
                           origin: Array[Byte],
                           lastHopHeight: Int) {
    // In Long: a box anyone made can hold a height near Int.MaxValue, where the Int sum would wrap
    // and read as timed out, while the contract's exact arithmetic throws on the same sum.
    def isTimedOut(height: Int): Boolean = height.toLong >= lastHopHeight.toLong + LD2Settlement.SurplusTimeoutBlocks

    /** True when spending this box in a batch with `legPoolIds` at `height` releases at least one share or completes it. */
    def actionable(legPoolIds: Set[String], height: Int): Boolean =
      isTimedOut(height) || shares.isEmpty || shares.exists(s => legPoolIds(s.poolId.toString))

    /** Compute dues, successor (if any pools remain), and rollup release matching `LD2_SettlementLogic`. */
    def planRelease(scripts: LD2Scripts.Compiled, legPoolIds: Set[String], height: Int): SurplusRelease = {
      val timedOut  = isTimedOut(height)
      val delivered = shares.filter(s => legPoolIds(s.poolId.toString))
      val kept      = if (timedOut) Vector.empty else shares.filterNot(s => legPoolIds(s.poolId.toString))
      val deliveredDues = delivered.map(s => (s.poolIdBytes, s.asset, BigInt(s.amount)))
      val timedOutRoll =
        if (!timedOut) Vector.empty
        else shares.filterNot(s => legPoolIds(s.poolId.toString)).map(s => (s.asset, BigInt(s.amount)))
      val rollOut = timedOutRoll ++ (if (kept.isEmpty) Vector((rollupAsset, BigInt(rollupAmount))) else Vector.empty)
      val succ =
        if (kept.isEmpty) None
        else Some(surplusBox(scripts, kept, rollupAsset, rollupAmount, origin, lastHopHeight).setCreationHeight(height))
      SurplusRelease(this, timedOut, deliveredDues, kept, rollOut, succ)
    }

    /** Bind this surplus box as an input beside singleton `singletonIdx` and optional `successorOutIdx` (-1 for none). */
    def spendInput(singletonIdx: Int, successorOutIdx: Int): InputUTXO = {
      val base = input.withCtxVar(1.toByte, ErgoValue.of(singletonIdx))
      if (successorOutIdx >= 0) base.withCtxVar(3.toByte, ErgoValue.of(successorOutIdx))
      else base
    }
  }

  // ── Holdback estimator ────────────────────────────────────────────────────────────────────────

  /**
   * Default holdback estimate at non-last hop `k`:
   *  1. Simulate remaining hops `k + 1 .. hops - 1` at current single-venue quotes, with each hop's V2
   *     share estimated by [[estimateV2Share]], and run [[LD2Settlement.settleRoute]] against
   *     `entries` to estimate the top-up owed to hop `k`'s V2 pools.
   *  2. Aim at [[aimHoldback]] of that top-up, re-estimated with the holdback in place up to
   *     [[HoldbackRounds]] times, capped so `hopOut - holdback >= path(k + 1).minAmount`.
   *  3. Halve until the estimated final net still clears `minOut`. A holdback barely moves the final
   *     net, since a short one is charged to the final payout as a gap.
   */
  def estimateHoldback(chain: Chain,
                       hopOut: Long,
                       hopRecordZero: LD2Settlement.HopRecord,
                       params: LD2Settlement.Params,
                       entries: Seq[LD2Settlement.Entry]): Long = {
    if (chain.lastHop || hopRecordZero.pools.isEmpty) return 0L
    val k            = chain.hop
    val hops         = chain.chain.hops
    val maxByNextMin = hopOut - chain.chain.path(k + 1).minAmount
    if (maxByNextMin <= 0L) return 0L

    val pathAssets = chain.chain.pathCanonBytes

    def simulate(carryAmount: Long, heldBack: Long): Option[LD2Settlement.RouteSettlement] = {
      var cur = BigInt(carryAmount)
      val restBuilder = Vector.newBuilder[LD2Settlement.HopRecord]
      var m = k + 1
      while (m < hops) {
        val fromId = pathAssets(m)
        val toId   = pathAssets(m + 1)
        val fromX  = LD2Settlement.canonical(fromId, toId)
        val (px, py) = if (fromX) (fromId, toId) else (toId, fromId)
        val onHop  = entries.filter(_.onPair(px, py))
        val quoted = onHop.map(e => e -> e.quoteNow(cur, fromX))
        val bestQ  = quoted.map(_._2).foldLeft(BigInt(0))(_ max _)
        if (bestQ <= 0 || !bestQ.isValidLong || !cur.isValidLong) return None
        val (v2Share, hasLeg) = estimateV2Share(onHop, cur, fromX)
        val weight = (v2Share * FullRoutedWeight).toLong
        val pools  = if (weight > 0L) Vector(LD2Settlement.HopPool(SyntheticPoolId, 0L, weight)) else Vector.empty
        restBuilder += LD2Settlement.HopRecord(10000L, hasLeg, cur.toLong, bestQ.toLong, 0L, 0L, pools)
        cur = bestQ
        m += 1
      }
      val rest = restBuilder.result()
      val recK = hopRecordZero.copy(amountOut = hopOut, holdback = heldBack)
      val prior = chain.records ++ (recK +: rest.init)
      Some(LD2Settlement.settleRoute(params, entries, pathAssets, prior, rest.last))
    }

    def aimedAt(settled: LD2Settlement.RouteSettlement): Long =
      aimHoldback(settled.heldSplits(k).owed).min(BigInt(maxByNextMin)).toLong

    val baseline = simulate(hopOut, 0L).getOrElse(return 0L)
    var candidate = aimedAt(baseline)
    var rounds = 1
    var settledAt = false
    while (!settledAt && candidate > 0L && rounds < HoldbackRounds) {
      val next = simulate(hopOut - candidate, candidate).map(aimedAt).getOrElse(0L)
      settledAt = next == candidate
      candidate = next
      rounds += 1
    }
    if (candidate <= 0L) return 0L

    val minOut = BigInt(chain.chain.minOut)
    var tries = 0
    while (candidate > 0L && tries < 8) {
      if (simulate(hopOut - candidate, candidate).exists(_.finalNet >= minOut)) return candidate
      candidate /= 2L
      tries += 1
    }
    0L
  }

  /**
   * Estimate how a residual of `amountIn` splits over a pair's venues when every leg ends at the same
   * marginal rate: the part of the X moved by V2 pools (0 to 1), and whether a one-per-transaction
   * venue takes any of it. Only the best such venue can be a leg. In floating point, for estimates.
   */
  private[v2] def estimateV2Share(onPair: Seq[LD2Settlement.Entry], amountIn: BigInt, sellsX: Boolean): (Double, Boolean) = {
    val usable = onPair.filter(e => e.usable(sellsX) && e.feeNum > 0L)
    val (onePerTx, others) = usable.partition(_.onePerTx)
    val slotZero = if (onePerTx.isEmpty) None else Some(onePerTx.maxBy(_.quoteNow(amountIn, sellsX)))
    val legs     = (others ++ slotZero).toVector
    val amount   = amountIn.toDouble
    if (legs.isEmpty || amount <= 0.0) return (0.0, false)

    final case class Curve(entry: LD2Settlement.Entry) {
      private val x = entry.curX.toDouble + entry.virtualX.toDouble
      private val y = entry.curY.toDouble + entry.virtualY.toDouble
      private val fee     = entry.feeNum / 10000.0
      private val (rIn, rOut) = if (sellsX) (x, y) else (y, x)
      private val realOut = (if (sellsX) entry.curY else entry.curX).toDouble
      private val depth   = math.sqrt(fee * rIn * rOut)
      // A CL position stops at the input that takes its last real output.
      private val cap     = if (rOut > realOut) rIn * realOut / (fee * (rOut - realOut)) else Double.MaxValue
      /** Input at which the marginal rate has fallen to `1 / level²`. */
      def input(level: Double): Double = math.min(cap, math.max(0.0, (level * depth - rIn) / fee))
      def output(in: Double): Double = rOut * fee * in / (rIn + fee * in)
    }
    val curves = legs.map(Curve)
    def total(level: Double): Double = curves.map(_.input(level)).sum

    var high  = 1.0
    var tries = 0
    while (total(high) < amount && tries < 200) { high *= 2.0; tries += 1 }
    while (total(high / 2.0) >= amount && tries < 400) { high /= 2.0; tries += 1 }
    var low  = high / 2.0
    var step = 0
    while (step < 40) {
      val mid = (low + high) / 2.0
      if (total(mid) < amount) low = mid else high = mid
      step += 1
    }
    val movedX = curves.map { c => val in = c.input(high); c.entry -> (if (sellsX) in else c.output(in)) }
    val all    = movedX.map(_._2).sum
    if (!(all > 0.0)) (0.0, false)
    else {
      val share = movedX.collect { case (e, x) if e.isV2 => x }.sum / all
      (math.max(0.0, math.min(1.0, share)), movedX.exists { case (e, x) => e.onePerTx && x > 0.0 })
    }
  }

  // ── Box builders & parsers ────────────────────────────────────────────────────────────────────

  /**
   * Build a funded, cancellable fresh `LD2_ChainOrder` box: the input amount, every hop's execution
   * fee tier, `payoutBoxErg` for the final payout, `SurplusBoxErg` (0.001 ERG) for an optional
   * surplus box, plus any `extraErg`.
   */
  def fund(scripts: LD2Scripts.Compiled,
           recipient: Contract,
           cancelProp: SigmaBoolean,
           terms: Terms,
           payoutBoxErg: Long = PayoutBoxErg,
           extraErg: Long = 0L): UTXO = {
    require(extraErg >= 0L, "Extra ERG must be nonnegative")
    val value  = Math.addExact(terms.requiredErg(payoutBoxErg), extraErg)
    val tokens = terms.heldTokens(0, terms.originalAmountIn, Vector.empty, scripts.protocol.litId)
    chainBox(
      contract = scripts.chainOrder,
      recipient = recipient,
      cancelReg = ErgoValue.of(cancelProp),
      terms = terms,
      amountIn = terms.originalAmountIn,
      hop = 0,
      origin = Array.emptyByteArray,
      records = Vector.empty,
      value = value,
      tokens = tokens
    )
  }

  /** Build an `LD2_ChainSurplus` box carrying `shares` and `(rollupAsset, rollupAmount)` plus 0.001 ERG. */
  def surplusBox(scripts: LD2Scripts.Compiled,
                 shares: Vector[SurplusShare],
                 rollupAsset: Array[Byte],
                 rollupAmount: Long,
                 origin: Array[Byte],
                 lastHopHeight: Int): UTXO = {
    require(rollupAsset.length == 32 && rollupAmount >= 0L, "Invalid surplus rollup share")
    require(origin.length == 32 && lastHopHeight >= 0, "Invalid surplus origin or height")

    var ergTotal = BigInt(SurplusBoxErg)
    val tokMap   = scala.collection.mutable.LinkedHashMap.empty[ErgoId, BigInt]
    def addShare(asset: Array[Byte], amount: Long): Unit = if (amount > 0L) {
      if (asset.sameElements(LD2Settlement.ErgId)) ergTotal += amount
      else {
        val id = new ErgoId(asset)
        tokMap.put(id, tokMap.getOrElse(id, BigInt(0)) + amount)
      }
    }
    shares.foreach(s => addShare(s.asset, s.amount))
    addShare(rollupAsset, rollupAmount)

    require(ergTotal.isValidLong, s"Surplus box ERG overflows Long: $ergTotal")
    val tokens = tokMap.iterator.collect { case (id, amt) if amt > 0 =>
      require(amt.isValidLong, s"Surplus token $id overflows Long: $amt")
      Token(id, amt.toLong)
    }.toVector

    val idsReg    = byteColls(shares.map(_.poolIdBytes))
    val sharesReg = ErgoValue.of(
      Colls.fromArray(shares.map(s => (Colls.fromArray(s.asset), s.amount)).toArray),
      ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType)
    )
    val rollReg = ErgoValue.pairOf(bytes(rollupAsset), ErgoValue.of(rollupAmount))
    val metaReg = ErgoValue.pairOf(bytes(origin), ErgoValue.of(lastHopHeight))

    UTXO(scripts.chainSurplus, ergTotal.toLong, tokens, Seq(idsReg, sharesReg, rollReg, metaReg))
  }

  /** Parse and validate a live `LD2_ChainOrder` box against `scripts.chainOrder`. */
  def parse(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Chain] = Try {
    require(input.contract == scripts.chainOrder && input.registers.size == 6, "Invalid V2 chained order")

    val recipientBytes = input.parseCollReg[Byte](0)
    val recipient      = Contract(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(recipientBytes))
    require(java.util.Arrays.equals(recipient.propBytes, recipientBytes), "Chain recipient script does not reserialize")

    val rawVenues = input.parseCollReg[Coll[Byte]](1).toVector.map(_.toArray)
    require(rawVenues.nonEmpty && rawVenues.forall(_.length == 32), "Invalid V2 chain venue list")
    val venues = rawVenues.map(new ErgoId(_))

    val rawTerms = input.parseCollReg[Long](2)
    require(rawTerms.size == 8, "Invalid V2 chain terms")
    val (rawIn, rawOut) = input.parseReg[(Coll[Byte], Coll[Byte])](3)
    val inArr  = rawIn.toArray
    val outArr = rawOut.toArray
    require((inArr.isEmpty || inArr.length == 32) && (outArr.isEmpty || outArr.length == 32), "Invalid V2 chain hop pair")
    require(input.registers(4).getValue.isInstanceOf[sigma.SigmaProp], "Chain R8 must be a SigmaProp")

    val r9 = input.parseReg[(Coll[(Coll[Byte], Long)], (Coll[Byte], (Coll[Coll[Long]], Coll[Coll[Coll[Byte]]])))](5)
    val rawPath = r9._1.toArray.toVector
    val path = rawPath.map { case (rawAsset, minAmt) =>
      val arr = rawAsset.toArray
      require(arr.isEmpty || arr.length == 32, "Invalid asset ID in chain path")
      Step(if (arr.isEmpty) None else Some(new ErgoId(arr)), minAmt)
    }

    val rawOrigin = r9._2._1.toArray
    val rawRecs   = r9._2._2._1.toArray.toVector.map(_.toArray.toVector)
    val rawPools  = r9._2._2._2.toArray.toVector.map(_.toArray.toVector.map(_.toArray))

    val terms = Terms(
      path = path,
      maxDropBps = rawTerms(2),
      lithosExecFeeErg = rawTerms(3),
      lithosExecFeeLit = rawTerms(4),
      expiryHeight = Math.toIntExact(rawTerms(7)),
      venues = venues
    )

    val amountIn = rawTerms(0)
    val hop      = Math.toIntExact(rawTerms(6))
    require(hop >= 0 && hop < terms.hops, s"Chain hop $hop out of range for ${terms.hops} hops")
    require(rawRecs.size == hop && rawPools.size == hop, "Chain records and pools must match hop index")
    require(amountIn > 0L && (hop > 0 || amountIn == terms.originalAmountIn), "Invalid chain amountIn")
    require(rawTerms(1) == terms.path(hop + 1).minAmount, "Chain R6(1) does not match path step minimum")
    require(rawTerms(5) == terms.originalAmountIn, "Chain R6(5) does not match path original amount")
    require(java.util.Arrays.equals(inArr, terms.path(hop).assetBytes) &&
      java.util.Arrays.equals(outArr, terms.path(hop + 1).assetBytes), "Chain R7 does not match path at current hop")

    val origin =
      if (rawOrigin.isEmpty) {
        require(hop == 0, "Continuation chain box must carry a 32-byte origin ID")
        input.id.getBytes
      } else {
        require(rawOrigin.length == 32, "Chain origin must be empty or 32 bytes")
        rawOrigin
      }
    val records = rawRecs.indices.map(i => LD2Settlement.HopRecord.fromRaw(rawRecs(i), rawPools(i))).toVector

    val litId = scripts.protocol.litId
    val held  = input.tokens.groupBy(_.id).map { case (id, ts) => id -> ts.map(t => BigInt(t.amount)).sum }
    val want  = terms.heldTokens(hop, amountIn, records, litId).map(t => t.id -> BigInt(t.amount)).toMap
    require(held == want, "Chain tokens do not match path holdings, holdbacks and LIT fees")

    val ergHeld    = terms.ergOnPath(hop, amountIn, records)
    val reserveErg = Math.subtractExact(input.value, ergHeld)
    require(reserveErg >= terms.requiredReserveErg(PayoutBoxErg),
      s"Chain reserve ERG $reserveErg is below required ${terms.requiredReserveErg(PayoutBoxErg)}")

    Chain(input, recipient, input.registers(4), terms, amountIn, hop, origin, records, reserveErg, litId)
  }

  /** Parse and validate a live `LD2_ChainSurplus` box against `scripts.chainSurplus`. */
  def parseSurplus(input: InputUTXO, scripts: LD2Scripts.Compiled): Try[Surplus] = Try {
    require(input.contract == scripts.chainSurplus && input.registers.size == 4, "Invalid V2 chain surplus box")
    val rawIds    = input.parseCollReg[Coll[Byte]](0).toVector.map(_.toArray)
    val rawShares = input.parseCollReg[(Coll[Byte], Long)](1).toVector
    val (rawRollAsset, rollAmt) = input.parseReg[(Coll[Byte], Long)](2)
    val (rawOrigin, lastHeight) = input.parseReg[(Coll[Byte], Int)](3)

    val rollAsset = rawRollAsset.toArray
    val origin    = rawOrigin.toArray
    require(rawIds.size == rawShares.size, "Surplus pool IDs and shares lengths differ")
    require(rollAsset.length == 32 && rollAmt >= 0L, "Invalid surplus rollup share")
    require(origin.length == 32 && lastHeight >= 0, "Invalid surplus origin or height")

    val shares = rawIds.indices.map { i =>
      require(rawIds(i).length == 32, "Surplus pool ID must be 32 bytes")
      val (assetColl, amt) = rawShares(i)
      SurplusShare(new ErgoId(rawIds(i)), assetColl.toArray, amt)
    }.toVector

    // Verify box actually holds every declared share plus SurplusBoxErg.
    var ergNeed = BigInt(SurplusBoxErg)
    val tokNeed = scala.collection.mutable.HashMap.empty[ErgoId, BigInt]
    def count(asset: Array[Byte], amt: Long): Unit =
      if (asset.sameElements(LD2Settlement.ErgId)) ergNeed += amt
      else if (amt > 0L) {
        val id = new ErgoId(asset)
        tokNeed.put(id, tokNeed.getOrElse(id, BigInt(0)) + amt)
      }
    shares.foreach(s => count(s.asset, s.amount))
    count(rollAsset, rollAmt)
    require(BigInt(input.value) >= ergNeed, s"Surplus box ERG ${input.value} < required $ergNeed")
    tokNeed.foreach { case (id, need) =>
      val held = input.tokens.filter(_.id == id).map(t => BigInt(t.amount)).sum
      require(held >= need, s"Surplus box token $id holds $held < required $need")
    }

    Surplus(input, shares, rollAsset, rollAmt, origin, lastHeight)
  }

  /**
   * True when leaving `chainInput` is free, as the contract reads it: no R6, or an R6 of longs whose
   * hop is 0. Every other box, one with a mistyped R6 included, pays [[LD2Settlement.ChainExitFeeErg]].
   */
  def exitsFree(chainInput: InputUTXO): Boolean =
    chainInput.registers.lift(2) match {
      case None => true
      case Some(r6) =>
        r6.getType == ErgoType.collType(ErgoType.longType()) &&
          r6.getValue.asInstanceOf[Coll[Long]].toArray.lift(6).getOrElse(0L) == 0L
    }

  /** The rollup fee box a box past hop 0 pays to leave, tagged with its ID. */
  def exitFeeBox(scripts: LD2Scripts.Compiled, chainInput: InputUTXO): UTXO =
    LD2RollupFees.output(scripts.rollupFeeBox, LD2Settlement.ChainExitFeeErg, Some(chainInput.id))

  /**
   * Owner cancellation (mode 1): returns every unit to `recipient`, tagged with the chain's origin.
   * Works on any `LD2_ChainOrder` box (fresh or mid-route, even malformed) whose R8 this wallet
   * signs. A box past hop 0 also pays the exit fee, from its own ERG where it can and from
   * `funding` otherwise.
   */
  def cancel(ctx: BlockchainContext,
             scripts: LD2Scripts.Compiled,
             chainInput: InputUTXO,
             recipient: Contract,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    val spent = chainInput.withCtxVar(0.toByte, ErgoValue.of(ModeCancel))
    val origin = Try {
      val r9 = chainInput.parseReg[(Coll[(Coll[Byte], Long)], (Coll[Byte], (Coll[Coll[Long]], Coll[Coll[Coll[Byte]]])))](5)
      val arr = r9._2._1.toArray
      if (arr.length == 32) arr else chainInput.id.getBytes
    }.getOrElse(chainInput.id.getBytes)
    val fee = if (exitsFree(chainInput)) Seq.empty else Seq(exitFeeBox(scripts, chainInput))
    val fromBox = fee.headOption.fold(0L)(f => math.min(f.value, math.max(0L, chainInput.value - Parameters.MinFee)))
    val payout = UTXO(recipient, chainInput.value - fromBox, chainInput.tokens, Seq(bytes(origin)))
    TxBuilder(ctx).setInputs((spent +: funding): _*)
      .setOutputs((payout +: fee :+ UTXO.feeBox(Parameters.MinFee)): _*).buildTx(0L, change)
  }

  /**
   * Permissionless full refund after `expiryHeight` (mode 2), fresh or mid-route. Caller funds miner
   * fee. A box past hop 0 pays the exit fee out of its own ERG.
   */
  def expire(ctx: BlockchainContext,
             scripts: LD2Scripts.Compiled,
             chain: Chain,
             funding: Seq[InputUTXO],
             change: Address): UnsignedTransaction = {
    require(ctx.getHeight >= chain.chain.expiryHeight, "The chained order has not expired")
    val spent = chain.input
      .withCtxVar(0.toByte, ErgoValue.of(ModeExpire))
      .withCtxVar(2.toByte, ErgoValue.of(0))
    val fee = if (chain.hop == 0) Seq.empty else Seq(exitFeeBox(scripts, chain.input))
    val payoutErg = Math.subtractExact(chain.input.value, fee.headOption.fold(0L)(_.value))
    require(payoutErg >= Parameters.MinFee, s"Chain ${chain.input.id} cannot pay the exit fee from its own ERG")
    val payout = UTXO(chain.recipient, payoutErg, chain.input.tokens, Seq(bytes(chain.origin)))
    TxBuilder(ctx).setInputs((spent +: funding): _*)
      .setOutputs((payout +: fee :+ UTXO.feeBox(Parameters.MinFee)): _*).buildTx(0L, change)
  }

  private def chainBox(contract: Contract,
                       recipient: Contract,
                       cancelReg: ErgoValue[_],
                       terms: Terms,
                       amountIn: Long,
                       hop: Int,
                       origin: Array[Byte],
                       records: Vector[LD2Settlement.HopRecord],
                       value: Long,
                       tokens: Seq[Token]): UTXO = {
    val hopInBytes  = terms.path(hop).assetBytes
    val hopOutBytes = terms.path(hop + 1).assetBytes
    UTXO(
      contract = contract,
      value = value,
      tokens = tokens,
      registers = Seq(
        bytes(recipient.propBytes),
        byteColls(terms.venues.map(_.getBytes)),
        ErgoValue.of(Colls.fromArray(terms.r6Fields(amountIn, hop)), scalaLongType),
        ErgoValue.pairOf(bytes(hopInBytes), bytes(hopOutBytes)),
        cancelReg,
        encodeR9(terms.path, origin, records)
      )
    )
  }

  private def encodeR9(path: Vector[Step], origin: Array[Byte], records: Vector[LD2Settlement.HopRecord]): ErgoValue[_] = {
    val pathType = ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType)
    val pathVal  = ErgoValue.of(
      Colls.fromArray(path.map(s => (Colls.fromArray(s.assetBytes), s.minAmount)).toArray),
      pathType
    )
    val originVal = bytes(origin)
    val recsVal   = ErgoValue.of(
      Colls.fromArray(records.map(r => Colls.fromArray(r.longs.toArray)).toArray),
      ErgoType.collType(scalaLongType)
    )
    val poolsVal = ErgoValue.of(
      Colls.fromArray(records.map(r => Colls.fromArray(r.poolIds.map(Colls.fromArray(_)).toArray)).toArray),
      ErgoType.collType(ErgoType.collType(scalaByteType))
    )
    ErgoValue.pairOf(pathVal, ErgoValue.pairOf(originVal, ErgoValue.pairOf(recsVal, poolsVal)))
  }

  private def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)
  private def byteColls(values: Seq[Array[Byte]]) =
    ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), ErgoType.collType(scalaByteType))
}
