package transactions.batching.lithosdex

import ergodexcl.ErgoDexClContracts
import lithosdex.v2._
import node.MutationConversions._
import node.model.NodeBox
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaIntType}
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import sigma.Colls
import sigma.ast.ErgoTree
import transactions.batching.arb._
import transactions.batching.ergodex.{MachinaContracts, MachinaFill, MachinaKind, MachinaOrder}
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.sigmafi.zc._
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import scala.concurrent.duration._
import scala.util.Try

/**
 * Evaluates and constructs external orders (`CTX(11)` on `LD2_SettlementLogic`) from all six
 * zero-capital external sources for a V2 settlement batch:
 *
 *   1. Confirmed `LD2_FeeAuction` boxes (batched up to [[MaxAuctionsPerBatch]] per token)
 *   2. SigmaFi ZC `LotAuction`, `DutchAuctionVault` (floor/excess), and fixed-price `SaleOrder`
 *   3. Machina Finance `Limit`, `Grid`, and `TokenGrid` orders
 *   4. SigmaUSD bank mint/redeem (`ERG/SigUSD` and `ERG/SigRSV`, slot-0 with oracle at data input 0)
 *   5. ErgoDEX concentrated-liquidity (`ErgoDexClArbPool`) positions (appending `ClConfig` data input)
 *   6. LithosDex V1 `LIT/X` token/token pools (`LithosDexT2TArbPool`, slot-0)
 *
 * Every candidate is priced directly against the live batch state (including any CoW crossing with
 * customer orders and `LD2_BuyLit` boxes), checked against the block's direction lock, `bestExecution`
 * and `noGap`, and admitted only when its surplus clears the external-order fee
 * (`params.minLithosFeeErg`) plus `minProfitNanoErg`.
 */
object LD2ExternalOrders {

  /** Most fee auctions grouped into one settlement batch. */
  final val MaxAuctionsPerBatch: Int = 8

  /** Most SigmaFi or Machina candidates evaluated per pair so spam floods stay bounded. */
  final val MaxCandidatesPerSource: Int = 32

  /** One priced external order ready to pass to [[LD2SettlementBuilder.buildBatch]]. */
  final case class Candidate(source: String,
                             order: LD2SettlementBuilder.ExternalOrder,
                             netProfitNanoErg: Long,
                             spentBoxIds: Set[String])

  /** Pre-read external source snapshot captured in `LD2ArbSource.prepare` (off the mining path). */
  final case class Snapshot(feeAuctions: Vector[LD2FeeAuctions.Auction] = Vector.empty,
                            sigmaUsd: Vector[(SigmaUsdArbPool, NodeBox)] = Vector.empty,
                            ergoDexCl: Vector[(ErgoDexClArbPool, NodeBox)] = Vector.empty,
                            v1T2T: Vector[(LithosDexT2TArbPool, NodeBox)] = Vector.empty,
                            zcBook: Option[ZcBook] = None,
                            zcScripts: Map[String, Contract] = Map.empty,
                            machina: Vector[MachinaOrder] = Vector.empty) {
    def isEmpty: Boolean =
      feeAuctions.isEmpty && sigmaUsd.isEmpty && ergoDexCl.isEmpty && v1T2T.isEmpty &&
        zcBook.forall(_.boxes.isEmpty) && machina.isEmpty
  }

  private val ClSwapScriptBytes: Array[Byte] = Hex.decode(ErgoDexClContracts.SwapScript)
  private val MinBox: Long = ZcBoxes.MinBox

  private def bytes(hex: String): ErgoValue[_] = ErgoValue.of(Colls.fromArray(Hex.decode(hex)), scalaByteType)
  private def int(i: Int): ErgoValue[_] = ErgoValue.of(i)
  private def long(l: Long): ErgoValue[_] = ErgoValue.of(l)
  private def token(id: String, n: Long): Token = Token(ErgoId.create(id), n)

  /**
   * Select the highest-profit external order across all six sources for canonical `pair` in
   * `state` beside `orders` and `buyLits`, skipping any box in `claimed`.
   *
   * Returns `None` if no external order beats `params.minLithosFeeErg + minProfitNanoErg` while
   * satisfying the batch direction lock, best-execution, and no-gap constraints.
   */
  def best(ctx: BlockchainContext,
           scripts: LD2Scripts.Compiled,
           state: LD2SettlementBuilder.ChainState,
           pair: (Array[Byte], Array[Byte]),
           orders: Seq[LD2Orders.Order],
           buyLits: Seq[LD2BuyLits.BuyLitBox],
           snapshot: Snapshot,
           claimed: Set[String],
           height: Int,
           producer: Contract,
           requiredDirection: Option[Boolean] = None,
           minProfitNanoErg: Long = 1L,
           deadline: Deadline = 60.seconds.fromNow): Option[Candidate] = {
    if (snapshot.isEmpty || !deadline.hasTimeLeft()) return None
    val (tokenX, tokenY) = pair
    val onPair = state.entriesOnPair(tokenX, tokenY)
    val liveVenues = state.liveOnPair(tokenX, tokenY)
    if (onPair.isEmpty || liveVenues.isEmpty) return None

    val buyLitX = buyLits.map(b => BigInt(b.sells)).sum
    val baseX   = orders.filter(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum + buyLitX
    val baseY   = orders.filterNot(_.sellsCanonicalX).map(o => BigInt(o.terms.amountIn)).sum
    val params  = state.singleton.params
    val litBytes = scripts.protocol.litId.getBytes
    val litPrice = LD2Settlement.litPrice(params, state.entries, litBytes)

    val eval = new BatchEvaluator(params, onPair, liveVenues, state.directions, tokenX, tokenY,
      baseX, baseY, requiredDirection)

    val candidates = Vector.newBuilder[Candidate]
    if (deadline.hasTimeLeft())
      candidates ++= feeAuctionCandidates(scripts, pair, snapshot.feeAuctions, claimed, height, params, eval, minProfitNanoErg, deadline)
    if (deadline.hasTimeLeft())
      candidates ++= sigmaFiCandidates(ctx, pair, snapshot.zcBook, snapshot.zcScripts, claimed, height, params, eval, minProfitNanoErg, deadline)
    if (deadline.hasTimeLeft())
      candidates ++= machinaCandidates(ctx, pair, snapshot.machina, claimed, height, params, litBytes, litPrice, eval, minProfitNanoErg, deadline)
    if (deadline.hasTimeLeft())
      candidates ++= sigmaUsdCandidates(ctx, pair, snapshot.sigmaUsd, claimed, height, producer, params, eval, minProfitNanoErg, deadline)
    if (deadline.hasTimeLeft())
      candidates ++= ergoDexClCandidates(ctx, pair, snapshot.ergoDexCl, claimed, height, params, eval, minProfitNanoErg, deadline)
    if (deadline.hasTimeLeft())
      candidates ++= v1T2TCandidates(ctx, pair, snapshot.v1T2T, claimed, height, params, litBytes, litPrice, eval, minProfitNanoErg, deadline)

    candidates.result()
      .filter(_.netProfitNanoErg >= minProfitNanoErg)
      .sortBy(c => (-c.netProfitNanoErg, c.source))
      .headOption
  }

  /** Pairs from `listedPairs` that have at least one potentially relevant external source box. */
  def activePairs(listedPairs: Seq[(Array[Byte], Array[Byte])],
                  scripts: LD2Scripts.Compiled,
                  snapshot: Snapshot,
                  claimed: Set[String],
                  height: Int): Vector[(Array[Byte], Array[Byte])] = {
    if (snapshot.isEmpty) return Vector.empty
    val ergHex = Hex.toHexString(LD2Settlement.ErgId)
    val litHex = scripts.protocol.litId.toString
    val activeKeys = scala.collection.mutable.HashSet.empty[String]
    def keyOf(a: String, b: String): String = {
      val oa = if (a == ergHex) None else Some(ErgoId.create(a))
      val ob = if (b == ergHex) None else Some(ErgoId.create(b))
      val (cx, cy) = LD2SettlementBuilder.canonicalPair(oa, ob)
      Hex.toHexString(cx) + ":" + Hex.toHexString(cy)
    }

    snapshot.feeAuctions.foreach { a =>
      if (!claimed(a.input.id.toString) && a.priceAt(height).isDefined)
        activeKeys += keyOf(ergHex, a.token.id.toString)
    }
    snapshot.sigmaUsd.foreach { case (pool, box) =>
      if (!claimed(box.boxId)) pool.y.tokenId.foreach(tid => activeKeys += keyOf(ergHex, tid))
    }
    snapshot.ergoDexCl.foreach { case (pool, box) =>
      if (!claimed(box.boxId) && pool.x.isErg) pool.y.tokenId.foreach(tid => activeKeys += keyOf(ergHex, tid))
    }
    snapshot.v1T2T.foreach { case (pool, box) =>
      if (!claimed(box.boxId)) {
        for (ax <- pool.x.tokenId; ay <- pool.y.tokenId if ax == litHex || ay == litHex)
          activeKeys += keyOf(ax, ay)
      }
    }
    snapshot.machina.foreach { m =>
      if (!claimed(m.boxId)) activeKeys += keyOf(m.base.getOrElse(ergHex), m.tokenId)
    }
    snapshot.zcBook.foreach { book =>
      book.boxes.valuesIterator.filterNot(e => claimed(e.boxId)).foreach { e =>
        e.record match {
          case l: ZcLot if l.market.tokenId.isEmpty && l.box.assets.size == 1 =>
            activeKeys += keyOf(ergHex, l.box.assets.head.tokenId)
          case v: ZcShareVault if ZcRules.auctionOpen(v) && ZcRules.vaultCurrency(v).isEmpty =>
            v.box.assets.drop(1).foreach(t => activeKeys += keyOf(ergHex, t.tokenId))
          case a: ZcAsk if !a.priced && a.market.tokenId.isEmpty =>
            activeKeys += keyOf(ergHex, a.token.tokenId)
          case _ => ()
        }
      }
    }

    listedPairs.filter { case (cx, cy) =>
      activeKeys.contains(Hex.toHexString(cx) + ":" + Hex.toHexString(cy))
    }.toVector
  }

  // ── Exact batch-rate evaluator ─────────────────────────────────────────────────────────────────

  private final class BatchEvaluator(params: LD2Settlement.Params,
                                     onPair: Seq[LD2Settlement.Entry],
                                     liveVenues: Seq[LD2SettlementBuilder.Venue],
                                     directions: Seq[Array[Byte]],
                                     tokenX: Array[Byte],
                                     tokenY: Array[Byte],
                                     baseX: BigInt,
                                     baseY: BigInt,
                                     requiredDirection: Option[Boolean]) {
    private val v2Venues = liveVenues.filter(_.isV2)

    /**
     * Exact `(extOwedX, extOwedY)` that `LD2SettlementBuilder.buildBatch` will credit to an
     * external order selling `(extX, extY)` beside `(baseX, baseY)`, or `None` if routing,
     * direction lock, best-execution, or no-gap would refuse the batch.
     */
    def owed(extX: Long, extY: Long, headOnly: Boolean): Option[(Long, Long)] = {
      if ((extX <= 0L && extY <= 0L) || (extX > 0L && extY > 0L)) return None
      val totalX = baseX + extX
      val totalY = baseY + extY
      if (!LD2Settlement.validRef(params, onPair, totalX, totalY)) return None

      val probe = LD2Settlement.batch(params, onPair, totalX, totalY, Seq.empty)
      if (!probe.directionKept(tokenX, tokenY, directions)) return None
      if (!probe.dust && requiredDirection.exists(reqX =>
        (probe.residualX > 0 && !reqX) || (probe.residualY > 0 && reqX))) return None

      val routable = if (headOnly) v2Venues else liveVenues
      val legsOpt: Option[Vector[LD2SettlementBuilder.PlannedLeg]] =
        if (probe.dust) Some(Vector.empty)
        else if (probe.residualX > 0) {
          if (!probe.residualX.isValidLong) None
          else LD2SettlementBuilder.splitResidual(params, onPair, routable, probe.residualX.toLong, sellsX = true)
        } else if (probe.residualY > 0) {
          if (!probe.residualY.isValidLong) None
          else LD2SettlementBuilder.splitResidual(params, onPair, routable, probe.residualY.toLong, sellsX = false)
        } else Some(Vector.empty)

      legsOpt.flatMap { tradingLegs =>
        val tradingIds = tradingLegs.map(_.venue.idHex).toSet
        val liveById   = liveVenues.map(v => v.idHex -> v).toMap
        val majorExtras =
          if (probe.cowLpX == 0 && probe.cowLpY == 0) Some(Vector.empty[LD2SettlementBuilder.PlannedLeg])
          else {
            val missing = probe.majors.toVector.filterNot(e => tradingIds(new ErgoId(e.id).toString))
            if (missing.forall(e => liveById.contains(new ErgoId(e.id).toString)))
              Some(missing.map(e => LD2SettlementBuilder.PlannedLeg(liveById(new ErgoId(e.id).toString), sellsX = true, 0L, 0L)))
            else None
          }
        majorExtras.flatMap { extras =>
          val allLegs = tradingLegs ++ extras
          if (headOnly && allLegs.exists(!_.venue.isV2)) None
          else {
            val plan = LD2Settlement.batch(params, onPair, totalX, totalY, allLegs.map(_.toSettlementLeg))
            val updated = LD2SettlementBuilder.applyToEntries(onPair, allLegs)
            if (plan.oneWay && plan.validFlow && plan.bestExecution(updated) && plan.noGap(updated)) {
              val ox = if (extY > 0L) plan.owedFor(BigInt(extY), sellsX = false) else BigInt(0)
              val oy = if (extX > 0L) plan.owedFor(BigInt(extX), sellsX = true) else BigInt(0)
              if (ox.isValidLong && oy.isValidLong) Some((ox.toLong, oy.toLong)) else None
            } else None
          }
        }
      }
    }

    /** Rough upper-bound Y-per-X rate for fast pre-filtering before ternary search. */
    val maxYPerX: Double = onPair.map { e =>
      val sx = e.curX.toDouble + e.virtualX.toDouble
      val sy = e.curY.toDouble + e.virtualY.toDouble
      if (sx > 0.0 && e.curY > 0L) sy / sx else 0.0
    }.foldLeft(0.0)(math.max)

    /** Rough upper-bound X-per-Y rate for fast pre-filtering before ternary search. */
    val maxXPerY: Double = onPair.map { e =>
      val sx = e.curX.toDouble + e.virtualX.toDouble
      val sy = e.curY.toDouble + e.virtualY.toDouble
      if (sy > 0.0 && e.curX > 0L) sx / sy else 0.0
    }.foldLeft(0.0)(math.max)
  }

  /** Ternary search maximizing `score(size)` on `[loInit, hiInit]` within `deadline`, returning `(bestSize, bestScore)`. */
  private def maximize(loInit: Long, hiInit: Long, deadline: Deadline)(score: Long => Long): Option[(Long, Long)] = {
    if (loInit > hiInit || hiInit < 1L || !deadline.hasTimeLeft()) return None
    var lo = math.max(1L, loInit)
    var hi = hiInit
    var bestSize = -1L
    var bestScore = Long.MinValue
    def record(sz: Long, sc: Long): Long = {
      if (sc > bestScore) {
        bestScore = sc
        bestSize = sz
      }
      sc
    }
    while (hi - lo > 4L && deadline.hasTimeLeft()) {
      val third = (hi - lo) / 3L
      val m1 = lo + third
      val m2 = hi - third
      val s1 = record(m1, score(m1))
      if (deadline.hasTimeLeft()) {
        val s2 = record(m2, score(m2))
        if (s1 < s2) lo = m1 + 1L else hi = m2
      }
    }
    var s = lo
    while (s <= hi && deadline.hasTimeLeft()) {
      record(s, score(s))
      s += 1L
    }
    if (bestSize > 0L && bestScore > Long.MinValue) Some((bestSize, bestScore)) else None
  }

  // ── 1. LD2_FeeAuction ──────────────────────────────────────────────────────────────────────────

  private def feeAuctionCandidates(scripts: LD2Scripts.Compiled,
                                   pair: (Array[Byte], Array[Byte]),
                                   auctions: Vector[LD2FeeAuctions.Auction],
                                   claimed: Set[String],
                                   height: Int,
                                   params: LD2Settlement.Params,
                                   eval: BatchEvaluator,
                                   minProfit: Long,
                                   deadline: Deadline): Vector[Candidate] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val yId = new ErgoId(tokenY)
    val matching = auctions.flatMap { a =>
      if (claimed(a.input.id.toString) || a.token.id != yId) None
      else a.priceAt(height).map(price => (a, price))
    }.sortBy { case (a, price) => (price.toDouble / math.max(1L, a.token.amount).toDouble, a.input.id.toString) }
      .take(MaxAuctionsPerBatch)

    if (matching.isEmpty) return Vector.empty

    // Greedily pick the prefix of cheapest auctions maximizing net ERG profit after the external fee.
    var bestPrefix: Option[(Vector[LD2FeeAuctions.Auction], Long, Long)] = None
    var acc = Vector.empty[LD2FeeAuctions.Auction]
    var totalTokens = 0L
    var totalPrice = 0L
    matching.takeWhile(_ => deadline.hasTimeLeft()).foreach { case (a, price) =>
      val nextTokens = Try(Math.addExact(totalTokens, a.token.amount)).toOption
      val nextPrice  = Some(price).filter(_.isValidLong).flatMap(p => Try(Math.addExact(totalPrice, p.toLong)).toOption)
      for (t <- nextTokens; p <- nextPrice) {
        acc :+= a
        totalTokens = t
        totalPrice = p
        eval.owed(extX = 0L, extY = totalTokens, headOnly = false).foreach { case (owedErg, _) =>
          val net = owedErg - totalPrice - params.minLithosFeeErg
          if (net >= minProfit && bestPrefix.forall(_._3 < net))
            bestPrefix = Some((acc, totalTokens, net))
        }
      }
    }

    bestPrefix.map { case (selected, extY, net) =>
      val ext = LD2SettlementBuilder.ExternalOrder(
        extX = 0L,
        extY = extY,
        place = (firstIn, firstOut) => {
          val ins = LD2FeeAuctions.buyInputs(selected, payoutIdx = firstOut, firstInputIdx = firstIn)
          val out = LD2FeeAuctions.payout(scripts, selected, height).setCreationHeight(height)
          (ins, Seq(out))
        }
      )
      Candidate("fee-auction", ext, net, selected.map(_.input.id.toString).toSet)
    }.toVector
  }

  // ── 2. SigmaFi (LotAuction, DutchAuctionVault, SaleOrder) ──────────────────────────────────────

  private def sigmaFiCandidates(ctx: BlockchainContext,
                                pair: (Array[Byte], Array[Byte]),
                                bookOpt: Option[ZcBook],
                                scriptsByBox: Map[String, Contract],
                                claimed: Set[String],
                                height: Int,
                                params: LD2Settlement.Params,
                                eval: BatchEvaluator,
                                minProfit: Long,
                                deadline: Deadline): Vector[Candidate] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val book = bookOpt.getOrElse(return Vector.empty)
    val yHex = Hex.toHexString(tokenY)
    val h = height.toLong
    val out = Vector.newBuilder[Candidate]
    var evaluated = 0

    book.boxes.valuesIterator.filterNot(e => claimed(e.boxId)).takeWhile(_ => deadline.hasTimeLeft()).foreach { entry =>
      if (evaluated < MaxCandidatesPerSource) entry.record match {
        case lot: ZcLot if lot.market.tokenId.isEmpty && ZcRules.lotValid(lot) && h < lot.expiry &&
          lot.box.assets.size == 1 && lot.box.assets.head.tokenId.equalsIgnoreCase(yHex) =>
          evaluated += 1
          val price = ZcRules.lotPrice(lot, h)
          val qty = lot.box.assets.head.amount
          if (price > 0L && qty > 0L && Try(Math.addExact(lot.box.value, price)).isSuccess) {
            for {
              seller <- scriptsByBox.get(lot.boxId)
              (owedErg, _) <- eval.owed(extX = 0L, extY = qty, headOnly = false)
              net = owedErg - price - params.minLithosFeeErg
              if net >= minProfit
              zcIn <- SigmaFiBoxes.input(lot.box, ctx).filter(_.id.toString == lot.boxId)
            } {
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = 0L,
                extY = qty,
                place = (_, firstOut) => {
                  val payout = UTXO(seller, Math.addExact(lot.box.value, price), Seq.empty,
                    Seq(bytes(lot.boxId))).setCreationHeight(height)
                  (Seq(zcIn.withCtxVar(0.toByte, int(firstOut))), Seq(payout))
                }
              )
              out += Candidate("sigmafi-lot", ext, net, Set(lot.boxId))
            }
          }

        case vault: ZcShareVault if ZcRules.auctionOpen(vault) && ZcRules.vaultCurrency(vault).isEmpty =>
          val excess = ZcRules.excessAuction(vault)
          val threshold = ZcRules.threshold(vault)
          val soldAssets = vault.box.assets.drop(1).filter(t => !excess || t.amount < threshold)
          if (soldAssets.size == 1 && soldAssets.head.tokenId.equalsIgnoreCase(yHex)) {
            evaluated += 1
            val priceOpt =
              if (excess) {
                if (BigInt(h) >= BigInt(vault.auction(6)) + BigInt(vault.auction(3))) None
                else ZcRules.excessPrice(vault, h).filter(_ > 0L)
              } else {
                val before = ZcRules.currencyHeld(vault)
                ZcRules.lotTarget(vault, h).map(t => math.max(t, before) - before)
              }
            val qty = soldAssets.head.amount
            for {
              price <- priceOpt if price > 0L
              afterCurrency <- Try(Math.addExact(ZcRules.currencyHeld(vault), price)).toOption
              (owedErg, _) <- eval.owed(extX = 0L, extY = qty, headOnly = false)
              net = owedErg - price - params.minLithosFeeErg
              if net >= minProfit
              zcIn <- SigmaFiBoxes.input(vault.box, ctx).filter(_.id.toString == vault.boxId)
            } {
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = 0L,
                extY = qty,
                place = (_, firstOut) => {
                  val sold = ZcUserTransactions.soldVault(ctx, vault, zcIn, afterCurrency).setCreationHeight(height)
                  (Seq(zcIn.withCtxVar(0.toByte, int(firstOut))), Seq(sold))
                }
              )
              out += Candidate("sigmafi-vault", ext, net, Set(vault.boxId))
            }
          }

        case ask: ZcAsk if !ask.priced && ask.market.tokenId.isEmpty && h < ask.expiry &&
          ask.token.tokenId.equalsIgnoreCase(yHex) && ask.token.amount > 0L =>
          evaluated += 1
          scriptsByBox.get(ask.boxId).foreach { seller =>
            def evalAsk(units: Long): Option[(Long, Long)] = {
              val rawPrice = ZcRules.fixedPrice(ask, units)
              if (rawPrice <= 0 || !rawPrice.isValidLong) None
              else {
                val paid = math.max(rawPrice.toLong, MinBox)
                val full = units >= ask.token.amount
                // A full fill takes the ask box's own ERG; a partial fill keeps it on the continuation box.
                val netCost = if (full) paid - ask.box.value else paid
                eval.owed(extX = 0L, extY = units, headOnly = false).map { case (owedErg, _) =>
                  (paid, owedErg - netCost - params.minLithosFeeErg)
                }
              }
            }
            val fullCandidate = evalAsk(ask.token.amount).map { case (paid, net) => (ask.token.amount, paid, net) }
            val minF = math.max(1L, ZcRules.minFill(ask))
            val partialCandidate =
              if (ask.token.amount <= minF || !deadline.hasTimeLeft()) None
              else maximize(minF, ask.token.amount - 1L, deadline)(u => evalAsk(u).fold(Long.MinValue)(_._2))
                .flatMap { case (u, _) => evalAsk(u).map { case (paid, net) => (u, paid, net) } }
            val best = (fullCandidate.toSeq ++ partialCandidate).filter(_._3 >= minProfit).sortBy(-_._3).headOption
            for {
              (units, paid, net) <- best
              zcIn <- SigmaFiBoxes.input(ask.box, ctx).filter(_.id.toString == ask.boxId)
            } {
              val left = ask.token.amount - units
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = 0L,
                extY = units,
                place = (_, firstOut) => {
                  val tag = Seq(bytes(ask.boxId), long(units))
                  val payout = UTXO(seller, paid, Seq.empty, tag).setCreationHeight(height)
                  if (left <= 0L) (Seq(zcIn.withCtxVar(0.toByte, int(firstOut))), Seq(payout))
                  else {
                    val rest = UTXO(ask.script.contract, ask.box.value, Seq(token(ask.token.tokenId, left)), zcIn.registers)
                      .withRegNum(6, bytes(ask.boxId)).setCreationHeight(height)
                    val spent = zcIn.withCtxVar(0.toByte, int(firstOut)).withCtxVar(1.toByte, int(firstOut + 1))
                    (Seq(spent), Seq(payout, rest))
                  }
                }
              )
              out += Candidate("sigmafi-ask", ext, net, Set(ask.boxId))
            }
          }

        case _ => ()
      }
    }
    out.result()
  }

  // ── 3. Machina Finance (Limit, Grid, TokenGrid) ────────────────────────────────────────────────

  private def machinaCandidates(ctx: BlockchainContext,
                                pair: (Array[Byte], Array[Byte]),
                                orders: Vector[MachinaOrder],
                                claimed: Set[String],
                                height: Int,
                                params: LD2Settlement.Params,
                                litBytes: Array[Byte],
                                litPrice: Option[(BigInt, BigInt)],
                                eval: BatchEvaluator,
                                minProfit: Long,
                                deadline: Deadline): Vector[Candidate] = {
    if (!deadline.hasTimeLeft()) return Vector.empty
    val (tokenX, tokenY) = pair
    val xHex = Hex.toHexString(tokenX)
    val yHex = Hex.toHexString(tokenY)
    val ergHex = Hex.toHexString(LD2Settlement.ErgId)
    val litHex = Hex.toHexString(litBytes)

    // `litPrice` is `(refY, refX) = (LIT weight, ERG weight)`.
    def grossToNetErg(baseIsErg: Boolean, baseIsLit: Boolean, grossSurplusBase: Long): Option[Long] =
      if (grossSurplusBase <= 0L) None
      else if (baseIsErg) Some(grossSurplusBase - params.minLithosFeeErg)
      else if (baseIsLit) litPrice.flatMap { case (refY, refX) =>
        val erg = BigInt(grossSurplusBase) * refX / refY - params.minLithosFeeErg
        if (erg.isValidLong) Some(erg.toLong) else None
      }
      else None

    val matching = orders.filterNot(o => claimed(o.boxId)).filter { o =>
      val baseHex = o.base.getOrElse(ergHex)
      val tokHex  = o.tokenId.toLowerCase
      (baseHex.equalsIgnoreCase(xHex) && tokHex.equalsIgnoreCase(yHex)) ||
      (baseHex.equalsIgnoreCase(yHex) && tokHex.equalsIgnoreCase(xHex))
    }.take(MaxCandidatesPerSource)

    matching.takeWhile(_ => deadline.hasTimeLeft()).flatMap { order =>
      val baseHex   = order.base.getOrElse(ergHex)
      val baseIsX   = baseHex.equalsIgnoreCase(xHex)
      val baseIsErg = order.base.isEmpty
      val baseIsLit = order.base.exists(_.equalsIgnoreCase(litHex))
      val feeInBaseOpt: Option[Long] =
        if (baseIsErg) Some(params.minLithosFeeErg)
        else if (baseIsLit) litPrice.flatMap { case (refY, refX) =>
          val fee = (BigInt(params.minLithosFeeErg) * refY + refX - 1) / refX
          if (fee.isValidLong) Some(fee.toLong) else None
        }
        else None

      feeInBaseOpt.toVector.flatMap { feeBase =>
        val orderInOpt = Try(order.boxAsInput(ctx)).toOption.filter(_.id.toString == order.boxId)
        orderInOpt.toVector.flatMap { orderIn =>
          val perSide = Vector.newBuilder[Candidate]

          // Side A: box sells its token for base at `order.ask`.
          // Maximize signed gross surplus in base units so ternary search stays unimodal below fee break-even.
          if (deadline.hasTimeLeft()) order.ask.filter(price => order.tokens > 0L && price > 0L &&
            (if (baseIsX) eval.maxXPerY else eval.maxYPerX) > price.toDouble).foreach { price =>
            def evalAsk(tokens: Long): Option[(Long, Long, Long)] = {
              val paidBase = BigInt(tokens) * price
              val keptBase = BigInt(order.baseHeld) + paidBase
              if (!paidBase.isValidLong || !keptBase.isValidLong) None
              else {
                val owedOpt =
                  if (baseIsX) eval.owed(extX = 0L, extY = tokens, headOnly = false).map(_._1)
                  else eval.owed(extX = tokens, extY = 0L, headOnly = false).map(_._2)
                owedOpt.map(owedBase => (keptBase.toLong, owedBase - paidBase.toLong, tokens))
              }
            }
            maximize(1L, order.tokens, deadline)(t => evalAsk(t).fold(Long.MinValue)(_._2))
              .flatMap { case (t, _) => evalAsk(t) }
              .flatMap { case (keptBase, grossSurplus, tokens) =>
                grossToNetErg(baseIsErg, baseIsLit, grossSurplus).filter(_ >= minProfit).map(netErg => (keptBase, netErg, tokens))
              }.foreach { case (keptBase, netErg, tokens) =>
                val childTokens = order.tokens - tokens
                val toOwner = order.kind == MachinaKind.Limit && tokens == order.tokens
                val (childVal, childBase) = if (baseIsErg) (keptBase, 0L) else (order.box.value, keptBase)
                val (extX, extY) = if (baseIsX) (0L, tokens) else (tokens, 0L)
                val ext = LD2SettlementBuilder.ExternalOrder(
                  extX = extX,
                  extY = extY,
                  place = (_, firstOut) => (
                    Seq(MachinaFill.input(orderIn, order, boxSells = true, firstOut)),
                    Seq(MachinaFill.child(orderIn, order, childVal, childTokens, toOwner, childBase).setCreationHeight(height))
                  )
                )
                perSide += Candidate("machina-ask", ext, netErg, Set(order.boxId))
              }
          }

          // Side B: box buys token with base at `order.bid`. Size `extBase` sold into the batch
          // so the box takes ALL `boughtTokens = extOwedToken`, leaving pure base surplus and zero dust tokens.
          if (deadline.hasTimeLeft()) order.bid.filter(price => price > 0L &&
            (if (baseIsX) eval.maxYPerX else eval.maxXPerY) * price.toDouble > 1.0).foreach { price =>
            val floor = if (baseIsErg) MachinaContracts.childFloor(order, price) else 1L
            val spendableBase = order.baseHeld - floor
            val maxTokens = spendableBase / price
            if (maxTokens >= 1L && spendableBase > feeBase) {
              def evalBid(extBase: Long): Option[(Long, Long, Long)] = {
                val owedOpt =
                  if (baseIsX) eval.owed(extX = extBase, extY = 0L, headOnly = false).map(_._2)
                  else eval.owed(extX = 0L, extY = extBase, headOnly = false).map(_._1)
                owedOpt.filter(bought => bought >= 1L && bought <= maxTokens).flatMap { bought =>
                  val releasedBase = BigInt(bought) * price
                  val keptBase = BigInt(order.baseHeld) - releasedBase
                  val nextTok = Try(Math.addExact(order.tokens, bought)).toOption
                  if (!releasedBase.isValidLong || keptBase < floor || nextTok.isEmpty) None
                  else Some((keptBase.toLong, releasedBase.toLong - extBase, bought))
                }
              }
              val maxExtBase = math.min(spendableBase, math.max(1L, maxTokens * price))
              maximize(1L, maxExtBase, deadline)(eb => evalBid(eb).fold(Long.MinValue)(_._2))
                .flatMap { case (eb, _) => evalBid(eb).map(r => (eb, r._1, r._2, r._3)) }
                .flatMap { case (extBase, keptBase, grossSurplus, bought) =>
                  grossToNetErg(baseIsErg, baseIsLit, grossSurplus).filter(_ >= minProfit)
                    .map(netErg => (extBase, keptBase, netErg, bought))
                }.foreach { case (extBase, keptBase, netErg, bought) =>
                  val childTokens = Math.addExact(order.tokens, bought)
                  val (childVal, childBase) = if (baseIsErg) (keptBase, 0L) else (order.box.value, keptBase)
                  val (extX, extY) = if (baseIsX) (extBase, 0L) else (0L, extBase)
                  val ext = LD2SettlementBuilder.ExternalOrder(
                    extX = extX,
                    extY = extY,
                    place = (_, firstOut) => (
                      Seq(MachinaFill.input(orderIn, order, boxSells = false, firstOut)),
                      Seq(MachinaFill.child(orderIn, order, childVal, childTokens, toOwner = false, childBase).setCreationHeight(height))
                    )
                  )
                  perSide += Candidate("machina-bid", ext, netErg, Set(order.boxId))
                }
            }
          }

          perSide.result()
        }
      }
    }
  }

  // ── 4. SigmaUSD bank (ERG/SigUSD and ERG/SigRSV, slot-0) ───────────────────────────────────────

  private def sigmaUsdCandidates(ctx: BlockchainContext,
                                 pair: (Array[Byte], Array[Byte]),
                                 banks: Vector[(SigmaUsdArbPool, NodeBox)],
                                 claimed: Set[String],
                                 height: Int,
                                 producer: Contract,
                                 params: LD2Settlement.Params,
                                 eval: BatchEvaluator,
                                 minProfit: Long,
                                 deadline: Deadline): Vector[Candidate] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val yHex = Hex.toHexString(tokenY)
    val matching = banks.filter { case (pool, box) =>
      !claimed(box.boxId) && pool.y.tokenId.exists(_.equalsIgnoreCase(yHex))
    }

    matching.takeWhile(_ => deadline.hasTimeLeft()).flatMap { case (pool, bankBox) =>
      val bankInOpt   = Try(bankBox.toInputUTXO(ctx)).toOption.filter(_.id.toString == bankBox.boxId)
      val oracleInOpt = Try(pool.dataInputs(ctx)).toOption.filter(_.size == 1).map(_.head)
      (for (bankIn <- bankInOpt; oracleIn <- oracleInOpt) yield {
        val found = Vector.newBuilder[Candidate]

        // Direction A: bank mints coins for ERG -> external order sells minted coins into V2 batch for ERG.
        if (deadline.hasTimeLeft() && pool.marginal(xIn = true) * eval.maxXPerY > 1.0) {
          val maxCoins = pool.bank.mintFor(pool.sc, math.min(pool.bank.reserve, Long.MaxValue / 4L))
            .map(_.circDelta).getOrElse(0L)
          def evalMint(coins: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swapFor(coins, xIn = true)
              (owedErg, _) <- eval.owed(extX = 0L, extY = coins, headOnly = true)
              net = owedErg - swap.amountIn - params.minLithosFeeErg
            } yield (swap, net)

          maximize(1L, maxCoins, deadline)(c => evalMint(c).fold(Long.MinValue)(_._2))
            .flatMap { case (c, _) => evalMint(c).map(r => (c, r._1, r._2)) }
            .filter(_._3 >= minProfit)
            .foreach { case (coins, swap, net) =>
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = 0L,
                extY = coins,
                place = (_, _) => {
                  val bankOut = pool.successor(bankIn, swap.after).setCreationHeight(height)
                  val receipt = UTXO(producer, Parameters.MinFee, Seq.empty, pool.carryRegisters(swap))
                    .setCreationHeight(height)
                  (Seq(pool.input(bankIn)), Seq(bankOut, receipt))
                },
                headInputs = true,
                prependDataInputs = Seq(oracleIn)
              )
              found += Candidate("sigmausd-mint", ext, net, Set(bankBox.boxId))
            }
        }

        // Direction B: external order sells ERG into V2 batch for coins -> bank redeems ALL received coins for ERG.
        if (deadline.hasTimeLeft() && pool.marginal(xIn = false) * eval.maxYPerX > 1.0) {
          val maxErg = math.min(pool.bank.reserve, Long.MaxValue / 4L)
          def evalRedeem(extErg: Long): Option[(ArbSwap, Long)] =
            for {
              (_, owedCoins) <- eval.owed(extX = extErg, extY = 0L, headOnly = true) if owedCoins > 0L
              swap <- pool.swap(owedCoins, xIn = false)
              net = swap.amountOut - extErg - params.minLithosFeeErg
            } yield (swap, net)

          maximize(Parameters.MinFee, maxErg, deadline)(e => evalRedeem(e).fold(Long.MinValue)(_._2))
            .flatMap { case (e, _) => evalRedeem(e).map(r => (e, r._1, r._2)) }
            .filter(_._3 >= minProfit)
            .foreach { case (extErg, swap, net) =>
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = extErg,
                extY = 0L,
                place = (_, _) => {
                  val bankOut = pool.successor(bankIn, swap.after).setCreationHeight(height)
                  val receipt = UTXO(producer, Parameters.MinFee, Seq.empty, pool.carryRegisters(swap))
                    .setCreationHeight(height)
                  (Seq(pool.input(bankIn)), Seq(bankOut, receipt))
                },
                headInputs = true,
                prependDataInputs = Seq(oracleIn)
              )
              found += Candidate("sigmausd-redeem", ext, net, Set(bankBox.boxId))
            }
        }

        found.result()
      }).getOrElse(Vector.empty)
    }
  }

  // ── 5. ErgoDEX CL positions (ErgoDexClArbPool, appends ClConfig data input) ────────────────────

  private def ergoDexClCandidates(ctx: BlockchainContext,
                                  pair: (Array[Byte], Array[Byte]),
                                  positions: Vector[(ErgoDexClArbPool, NodeBox)],
                                  claimed: Set[String],
                                  height: Int,
                                  params: LD2Settlement.Params,
                                  eval: BatchEvaluator,
                                  minProfit: Long,
                                  deadline: Deadline): Vector[Candidate] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val yHex = Hex.toHexString(tokenY)
    val matching = positions.filter { case (pool, box) =>
      !claimed(box.boxId) && pool.x.isErg && pool.y.tokenId.exists(_.equalsIgnoreCase(yHex))
    }.take(MaxCandidatesPerSource)

    def bindClInput(boxIn: InputUTXO, inIdx: Int, outIdx: Int, feesAt: Seq[Int], configDataIdx: Int): InputUTXO =
      DexContracts.attachCtxVars(boxIn, Seq[(Byte, ErgoValue[_])](
        0.toByte -> ErgoValue.of(Colls.fromArray(Array(inIdx, inIdx)), scalaIntType),
        1.toByte -> ErgoValue.of(Colls.fromArray(ClSwapScriptBytes), scalaByteType),
        2.toByte -> ErgoValue.of(outIdx - inIdx),
        3.toByte -> ErgoValue.of(Colls.fromArray(feesAt.toArray), scalaIntType),
        4.toByte -> ErgoValue.of(configDataIdx)
      ))

    matching.takeWhile(_ => deadline.hasTimeLeft()).flatMap { case (pool, posBox) =>
      val posInOpt  = Try(posBox.toInputUTXO(ctx)).toOption.filter(_.id.toString == posBox.boxId)
      val cfgInOpt  = Try(pool.dataInputs(ctx)).toOption.filter(_.size == 1).map(_.head)
      (for (posIn <- posInOpt; cfgIn <- cfgInOpt) yield {
        val found = Vector.newBuilder[Candidate]

        // Direction A: CL takes ERG and outputs token Y -> external order sells Y into V2 batch for ERG.
        if (deadline.hasTimeLeft() && pool.position.y > 0L && pool.marginal(xIn = true) * eval.maxXPerY > 1.0) {
          val maxErg = pool.swapFor(pool.position.y, xIn = true).map(_.amountIn)
            .getOrElse(math.max(1L, pool.position.x.min(Long.MaxValue / 4L) * 4L))
          def evalBuyY(clErgIn: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swap(clErgIn, xIn = true) if swap.amountOut > 0L
              (owedErg, _) <- eval.owed(extX = 0L, extY = swap.amountOut, headOnly = false)
              net = owedErg - swap.amountIn - swap.feeBoxErg - params.minLithosFeeErg
            } yield (swap, net)

          maximize(1L, maxErg, deadline)(e => evalBuyY(e).fold(Long.MinValue)(_._2))
            .flatMap { case (e, _) => evalBuyY(e) }
            .filter(_._2 >= minProfit)
            .foreach { case (swap, net) =>
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = 0L,
                extY = swap.amountOut,
                place = (_, _) => (Seq.empty, Seq.empty),
                appendDataInputs = Seq(cfgIn),
                placeWithData = Some((firstIn, firstOut, cfgIdx) => {
                  val fees = pool.feeOutputs(swap).map(_.setCreationHeight(height))
                  val feesAt = fees.indices.map(_ + firstOut + 1)
                  val clIn = bindClInput(posIn, firstIn, firstOut, feesAt, cfgIdx)
                  val clOut = pool.successor(posIn, swap.after).setCreationHeight(height)
                  (Seq(clIn), clOut +: fees)
                })
              )
              found += Candidate("ergodex-cl", ext, net, Set(posBox.boxId))
            }
        }

        // Direction B: external order sells ERG into V2 batch for token Y -> CL takes ALL Y and outputs ERG.
        if (deadline.hasTimeLeft() && pool.position.x > 0L && pool.marginal(xIn = false) * eval.maxYPerX > 1.0) {
          val maxErg = math.max(1L, pool.position.x.min(Long.MaxValue / 4L) * 4L)
          def evalSellErg(extErg: Long): Option[(ArbSwap, Long)] =
            for {
              (_, owedY) <- eval.owed(extX = extErg, extY = 0L, headOnly = false) if owedY > 0L
              swap <- pool.swap(owedY, xIn = false) if swap.amountOut > 0L
              net = swap.amountOut - extErg - swap.feeBoxErg - params.minLithosFeeErg
            } yield (swap, net)

          maximize(1L, maxErg, deadline)(e => evalSellErg(e).fold(Long.MinValue)(_._2))
            .flatMap { case (e, _) => evalSellErg(e).map(r => (e, r._1, r._2)) }
            .filter(_._3 >= minProfit)
            .foreach { case (extErg, swap, net) =>
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = extErg,
                extY = 0L,
                place = (_, _) => (Seq.empty, Seq.empty),
                appendDataInputs = Seq(cfgIn),
                placeWithData = Some((firstIn, firstOut, cfgIdx) => {
                  val fees = pool.feeOutputs(swap).map(_.setCreationHeight(height))
                  val feesAt = fees.indices.map(_ + firstOut + 1)
                  val clIn = bindClInput(posIn, firstIn, firstOut, feesAt, cfgIdx)
                  val clOut = pool.successor(posIn, swap.after).setCreationHeight(height)
                  (Seq(clIn), clOut +: fees)
                })
              )
              found += Candidate("ergodex-cl", ext, net, Set(posBox.boxId))
            }
        }

        found.result()
      }).getOrElse(Vector.empty)
    }
  }

  // ── 6. V1 LIT/X token/token pools (LithosDexT2TArbPool, slot-0) ────────────────────────────────

  private def v1T2TCandidates(ctx: BlockchainContext,
                              pair: (Array[Byte], Array[Byte]),
                              pools: Vector[(LithosDexT2TArbPool, NodeBox)],
                              claimed: Set[String],
                              height: Int,
                              params: LD2Settlement.Params,
                              litBytes: Array[Byte],
                              litPrice: Option[(BigInt, BigInt)],
                              eval: BatchEvaluator,
                              minProfit: Long,
                              deadline: Deadline): Vector[Candidate] = {
    val (tokenX, tokenY) = pair
    if (tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    // `LD2Settlement.litPrice` returns `(refY, refX) = (LIT weight, ERG weight)`.
    val (refY, refX) = litPrice.getOrElse(return Vector.empty)
    val litIsX = tokenX.sameElements(litBytes)
    val litIsY = tokenY.sameElements(litBytes)
    if (!litIsX && !litIsY) return Vector.empty
    val xHex = Hex.toHexString(tokenX)
    val yHex = Hex.toHexString(tokenY)

    def litNetErg(surplusLit: Long): Option[Long] =
      if (surplusLit <= 0L) None
      else {
        val erg = BigInt(surplusLit) * refX / refY - params.minLithosFeeErg
        if (erg.isValidLong) Some(erg.toLong) else None
      }

    val matching = pools.filter { case (pool, box) =>
      !claimed(box.boxId) && {
        val px = pool.x.tokenId.getOrElse("")
        val py = pool.y.tokenId.getOrElse("")
        (px.equalsIgnoreCase(xHex) && py.equalsIgnoreCase(yHex)) ||
        (px.equalsIgnoreCase(yHex) && py.equalsIgnoreCase(xHex))
      }
    }

    matching.takeWhile(_ => deadline.hasTimeLeft()).flatMap { case (pool, poolBox) =>
      val poolInOpt = Try(poolBox.toInputUTXO(ctx)).toOption.filter(_.id.toString == poolBox.boxId)
      poolInOpt.toVector.flatMap { poolIn =>
        val v1LitIsX = pool.x.tokenId.exists(_.equalsIgnoreCase(Hex.toHexString(litBytes)))
        val litReserve = if (v1LitIsX) pool.state.reservesX else pool.state.reservesY
        val maxLit = math.max(1L, litReserve.min(Long.MaxValue / 4L) * 4L)
        val found = Vector.newBuilder[Candidate]

        // Direction A: V1 takes LIT and outputs other token -> external order sells other token into V2 batch for LIT.
        // Maximize signed `surplusLit` so ternary search remains unimodal across break-even.
        if (deadline.hasTimeLeft()) {
          def evalV1TakesLit(litIn: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swap(litIn, xIn = v1LitIsX) if swap.amountOut > 0L
              owedLit <- (if (litIsX) eval.owed(0L, swap.amountOut, headOnly = true).map(_._1)
                          else eval.owed(swap.amountOut, 0L, headOnly = true).map(_._2))
            } yield (swap, owedLit - litIn)

          maximize(1L, maxLit, deadline)(l => evalV1TakesLit(l).fold(Long.MinValue)(_._2))
            .flatMap { case (l, _) => evalV1TakesLit(l) }
            .flatMap { case (swap, surplusLit) => litNetErg(surplusLit).filter(_ >= minProfit).map(swap -> _) }
            .foreach { case (swap, netErg) =>
              val (extX, extY) = if (litIsX) (0L, swap.amountOut) else (swap.amountOut, 0L)
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = extX,
                extY = extY,
                place = (_, _) => (Seq(pool.input(poolIn)), Seq(pool.successor(poolIn, swap.after).setCreationHeight(height))),
                headInputs = true
              )
              found += Candidate("v1-lit-t2t", ext, netErg, Set(poolBox.boxId))
            }
        }

        // Direction B: external order sells LIT into V2 batch for other token -> V1 takes other token and outputs LIT.
        if (deadline.hasTimeLeft()) {
          def evalV2TakesLit(litIn: Long): Option[(ArbSwap, Long)] =
            for {
              owedOther <- (if (litIsX) eval.owed(litIn, 0L, headOnly = true).map(_._2)
                            else eval.owed(0L, litIn, headOnly = true).map(_._1))
              if owedOther > 0L
              swap <- pool.swap(owedOther, xIn = !v1LitIsX) if swap.amountOut > 0L
            } yield (swap, swap.amountOut - litIn)

          maximize(1L, maxLit, deadline)(l => evalV2TakesLit(l).fold(Long.MinValue)(_._2))
            .flatMap { case (l, _) => evalV2TakesLit(l).map(r => (l, r._1, r._2)) }
            .flatMap { case (litIn, swap, surplusLit) =>
              litNetErg(surplusLit).filter(_ >= minProfit).map(netErg => (litIn, swap, netErg))
            }
            .foreach { case (litIn, swap, netErg) =>
              val (extX, extY) = if (litIsX) (litIn, 0L) else (0L, litIn)
              val ext = LD2SettlementBuilder.ExternalOrder(
                extX = extX,
                extY = extY,
                place = (_, _) => (Seq(pool.input(poolIn)), Seq(pool.successor(poolIn, swap.after).setCreationHeight(height))),
                headInputs = true
              )
              found += Candidate("v1-lit-t2t", ext, netErg, Set(poolBox.boxId))
            }
        }

        found.result()
      }
    }
  }
}
