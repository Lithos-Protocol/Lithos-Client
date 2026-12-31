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
import sigmafi.zc.ZcMarket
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
 * Each source is sized alone against the live batch state (including any CoW crossing with
 * customer orders and `LD2_BuyLit` boxes), checked against the block's direction lock,
 * `bestExecution`, `noGap` and every order's floor. Sources selling the same side then join one external order that
 * pays one fee: best profit per unit sold first, while the combined profit after the fee rises,
 * at most one slot-0 source and [[MaxSourcesPerOrder]] in all.
 *
 * The producer keeps only what pays its fee: in ERG on an ERG pair, otherwise LIT worth it at the
 * ERG/LIT midpoint. A fee auction's box value comes from the rollup's part of that fee, so the producer
 * pays none. The rest is profit, which the
 * batch shares as an arb's surplus is shared: parameter 0 of it to the V2 legs that moved, by the
 * X each moved, and the rest to the rollup. An external order is admitted when that profit is at
 * least zero.
 */
object LD2ExternalOrders {

  /** Most fee auctions grouped into one settlement batch. */
  final val MaxAuctionsPerBatch: Int = 8

  /** Most SigmaFi or Machina candidates evaluated per pair so spam floods stay bounded. */
  final val MaxCandidatesPerSource: Int = 32

  /** Most sources joined into one external order. */
  final val MaxSourcesPerOrder: Int = 4

  /**
   * One priced external order ready to pass to [[LD2SettlementBuilder.buildBatch]]: its sources'
   * names joined by `+`, and its shared profit valued in nanoERG.
   */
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
   * A source settled at its share of what the external order is owed: what it takes of that share,
   * what its inputs bring of the sold currency beyond what it sells, and its inputs and outputs from
   * a first input, a first output and, for a source with a config data input, that input's index.
   */
  private final case class Settled(keep: Long, surplusIn: Long, place: (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO]))

  /**
   * One source of an external order, sized alone: it sells `sold` of canonical X when `sellsX`, else
   * of Y. `settle` prices it at a share of what the order is owed. A source that `takesAll` turns
   * every unit it is owed into the currency it sells, so its profit is what its inputs bring beyond
   * what it sells; any other takes a fixed amount and leaves the rest of its share as profit.
   */
  private final case class Source(name: String,
                                  sellsX: Boolean,
                                  sold: Long,
                                  takesAll: Boolean,
                                  headInputs: Boolean,
                                  prependData: Seq[InputUTXO],
                                  appendData: Seq[InputUTXO],
                                  boxIds: Set[String],
                                  settle: Long => Option[Settled])

  /**
   * The fee the producer recovers from an external order's profit, in canonical X when `inX`: the
   * ERG-only fee on an ERG pair, otherwise LIT worth it.
   */
  private final case class FeeTerms(inX: Boolean, amount: Long)

  /** Sources joined into one external order, and what that order keeps of what it is owed. */
  private final case class Bundle(sources: Vector[Source],
                                  settled: Vector[Settled],
                                  extX: Long,
                                  extY: Long,
                                  keep: Long,
                                  surplusIn: Long,
                                  profitErg: Long)

  /**
   * Select the most profitable external order for canonical `pair` in `state` beside `orders` and
   * `buyLits`, skipping any box in `claimed`.
   *
   * Returns `None` when no source's shared profit after the fee reaches `minProfitNanoErg` while
   * satisfying the batch direction lock, best-execution, and no-gap constraints.
   */
  def best(ctx: BlockchainContext,
           scripts: LD2Scripts.Compiled,
           state: LD2SettlementBuilder.ChainState,
           pair: (Array[Byte], Array[Byte]),
           orders: Seq[LD2Orders.Fill],
           buyLits: Seq[LD2BuyLits.BuyLitBox],
           snapshot: Snapshot,
           claimed: Set[String],
           height: Int,
           producer: Contract,
           requiredDirection: Option[Boolean] = None,
           minProfitNanoErg: Long = 0L,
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
    val fee = feeTerms(pair, params, litBytes, litPrice).getOrElse(return None)

    val eval = new BatchEvaluator(params, onPair, liveVenues, state.directions, tokenX, tokenY,
      baseX, baseY, requiredDirection, orders)

    val sources = Vector.newBuilder[Source]
    if (deadline.hasTimeLeft())
      sources ++= feeAuctionSources(scripts, pair, snapshot.feeAuctions, claimed, height, eval, deadline)
    if (deadline.hasTimeLeft())
      sources ++= sigmaFiSources(ctx, pair, snapshot.zcBook, snapshot.zcScripts, claimed, height, eval, deadline)
    if (deadline.hasTimeLeft())
      sources ++= machinaSources(ctx, pair, snapshot.machina, claimed, height, fee, litBytes, eval, deadline)
    if (deadline.hasTimeLeft())
      sources ++= sigmaUsdSources(ctx, pair, snapshot.sigmaUsd, claimed, height, producer, eval, deadline)
    if (deadline.hasTimeLeft())
      sources ++= ergoDexClSources(ctx, pair, snapshot.ergoDexCl, claimed, height, eval, deadline)
    if (deadline.hasTimeLeft())
      sources ++= v1T2TSources(ctx, pair, snapshot.v1T2T, claimed, height, litBytes, eval, deadline)

    // A profit in ERG counts as is, one in LIT at the ERG/LIT midpoint, one in any other token not at all.
    def ergValue(amount: BigInt, inX: Boolean): BigInt = {
      val currency = if (inX) tokenX else tokenY
      if (currency.sameElements(LD2Settlement.ErgId)) amount
      else if (currency.sameElements(litBytes)) litPrice.fold(BigInt(0)) { case (refY, refX) => amount * refX / refY }
      else BigInt(0)
    }
    val all = sources.result()
    val bundles = Seq(true, false).flatMap { sellsX =>
      bundleOf(eval, all.filter(_.sellsX == sellsX), fee, ergValue, deadline)
    }
    bundles.filter(_.profitErg >= minProfitNanoErg)
      .sortBy(b => (-b.profitErg, b.sources.map(_.name).mkString("+")))
      .headOption
      .map(toCandidate)
  }

  /** The fee an external order on `pair` recovers, or None on a pair holding neither ERG nor a priced LIT. */
  private def feeTerms(pair: (Array[Byte], Array[Byte]),
                       params: LD2Settlement.Params,
                       litBytes: Array[Byte],
                       litPrice: Option[(BigInt, BigInt)]): Option[FeeTerms] = {
    val (tokenX, tokenY) = pair
    if (tokenX.sameElements(LD2Settlement.ErgId)) Some(FeeTerms(inX = true, params.minLithosFeeErg))
    else if (!tokenX.sameElements(litBytes) && !tokenY.sameElements(litBytes)) None
    else litPrice.flatMap { case (refY, refX) =>
      // `litPrice` is `(refY, refX) = (LIT weight, ERG weight)`; rounded up so the producer is whole.
      val lit = (BigInt(params.minLithosFeeErg) * refY + refX - 1) / refX
      if (lit.isValidLong && lit > 0) Some(FeeTerms(inX = tokenX.sameElements(litBytes), lit.toLong)) else None
    }
  }

  /**
   * `sources`, all selling one side, priced together as one external order paying one fee. Each takes
   * the share of what the order is owed that its sale earns; integer rounding goes to a source that
   * takes all it is owed, else stays in the profit. None when a source cannot settle at its share, or
   * when either part of the profit, after the fee, falls below zero.
   */
  private def priced(eval: BatchEvaluator,
                     sources: Vector[Source],
                     fee: FeeTerms,
                     ergValue: (BigInt, Boolean) => BigInt): Option[Bundle] = {
    val sellsX = sources.head.sellsX
    val sold   = sources.map(s => BigInt(s.sold)).sum
    if (!sold.isValidLong) return None
    val headOnly = sources.exists(_.headInputs)
    val (extX, extY) = if (sellsX) (sold.toLong, 0L) else (0L, sold.toLong)
    eval.owed(extX, extY, headOnly).flatMap { case (owedX, owedY) =>
      val owed    = BigInt(if (sellsX) owedY else owedX)
      val shares0 = sources.map(s => owed * s.sold / sold)
      val allIdx  = sources.indexWhere(_.takesAll)
      val shares  = if (allIdx < 0) shares0 else shares0.updated(allIdx, shares0(allIdx) + owed - shares0.sum)
      val settledOpt = sources.zip(shares).map { case (s, share) => if (share.isValidLong) s.settle(share.toLong) else None }
      if (settledOpt.exists(_.isEmpty)) None
      else {
        val settled = settledOpt.flatten
        // The fee is owed currency when it is the currency the order does not sell.
        val feeOwed = fee.inX != sellsX
        val keep    = settled.map(s => BigInt(s.keep)).sum + (if (feeOwed) fee.amount else 0L)
        val surplus = settled.map(s => BigInt(s.surplusIn)).sum - (if (feeOwed) 0L else fee.amount)
        val profit  = ergValue(owed - keep, !sellsX) + ergValue(surplus, sellsX)
        if (owed < keep || surplus < 0 || !keep.isValidLong || !surplus.isValidLong || !profit.isValidLong) None
        else Some(Bundle(sources, settled, extX, extY, keep.toLong, surplus.toLong, profit.toLong))
      }
    }
  }

  /**
   * The most profitable external order from `sources`, all selling one side: ranked by profit per unit
   * sold alone, fee added back, and added best first while the combined profit after one fee rises.
   * At most one slot-0 source, no box twice, and [[MaxSourcesPerOrder]] sources.
   */
  private def bundleOf(eval: BatchEvaluator,
                       sources: Vector[Source],
                       fee: FeeTerms,
                       ergValue: (BigInt, Boolean) => BigInt,
                       deadline: Deadline): Option[Bundle] = {
    if (sources.isEmpty) return None
    // The fee is the same for any bundle, so profit before it ranks and grows bundles alike.
    val noFee  = fee.copy(amount = 0L)
    val ranked = sources.takeWhile(_ => deadline.hasTimeLeft()).flatMap { s =>
      priced(eval, Vector(s), noFee, ergValue).map(b => s -> (BigDecimal(b.profitErg) / BigDecimal(s.sold)))
    }.sortBy { case (s, perUnit) => (-perUnit, s.name, s.boxIds.toSeq.sorted.mkString) }.map(_._1)

    var chosen = Vector.empty[Source]
    var gross  = Long.MinValue
    var rising = true
    ranked.foreach { s =>
      val fits = chosen.size < MaxSourcesPerOrder && !(s.headInputs && chosen.exists(_.headInputs)) &&
        chosen.forall(c => c.boxIds.intersect(s.boxIds).isEmpty)
      if (rising && fits && deadline.hasTimeLeft()) {
        // A slot-0 source leads, as its inputs and outputs must sit at index 0.
        val trial = if (s.headInputs) s +: chosen else chosen :+ s
        priced(eval, trial, noFee, ergValue) match {
          case Some(b) if b.profitErg > gross => chosen = trial; gross = b.profitErg
          case _ => rising = false
        }
      }
    }
    if (chosen.isEmpty) None else priced(eval, chosen, fee, ergValue)
  }

  /** One external order laying out each source's inputs and outputs in turn, as `buildBatch` places it. */
  private def toCandidate(b: Bundle): Candidate = {
    def distinctById(boxes: Seq[InputUTXO]): Seq[InputUTXO] =
      boxes.foldLeft(Vector.empty[InputUTXO])((acc, in) => if (acc.exists(_.id == in.id)) acc else acc :+ in)
    val prepend = distinctById(b.sources.flatMap(_.prependData))
    val append  = distinctById(b.sources.flatMap(_.appendData))
    val layout: (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO]) = (firstIn, firstOut, firstData) =>
      b.sources.zip(b.settled).foldLeft((Vector.empty[InputUTXO], Vector.empty[UTXO])) { case ((ins, outs), (s, st)) =>
        val dataIdx = s.appendData.headOption.fold(-1)(d => firstData + append.indexWhere(_.id == d.id))
        val (sIns, sOuts) = st.place(firstIn + ins.size, firstOut + outs.size, dataIdx)
        (ins ++ sIns, outs ++ sOuts)
      }
    val ext = LD2SettlementBuilder.ExternalOrder(
      extX = b.extX,
      extY = b.extY,
      place = (firstIn, firstOut) => layout(firstIn, firstOut, -1),
      headInputs = b.sources.exists(_.headInputs),
      prependDataInputs = prepend,
      appendDataInputs = append,
      placeWithData = Some(layout),
      keep = b.keep,
      surplusIn = b.surplusIn
    )
    Candidate(b.sources.map(_.name).mkString("+"), ext, b.profitErg, b.sources.flatMap(_.boxIds).toSet)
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
                                     requiredDirection: Option[Boolean],
                                     orders: Seq[LD2Orders.Fill]) {
    // Venues a slot-0 external order can share a batch with: every one but ErgoDEX pools and the V1 hub.
    private val v2Venues = liveVenues.filterNot(_.onePerTx)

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
          if (headOnly && allLegs.exists(_.venue.onePerTx)) None
          else {
            val plan = LD2Settlement.batch(params, onPair, totalX, totalY, allLegs.map(_.toSettlementLeg))
            val updated = LD2SettlementBuilder.applyToEntries(onPair, allLegs)
            if (plan.oneWay && plan.validFlow && plan.bestExecution(updated) && plan.noGap(updated) && ordersKept(plan)) {
              val ox = if (extY > 0L) plan.owedFor(BigInt(extY), sellsX = false) else BigInt(0)
              val oy = if (extX > 0L) plan.owedFor(BigInt(extX), sellsX = true) else BigInt(0)
              if (ox.isValidLong && oy.isValidLong) Some((ox.toLong, oy.toLong)) else None
            } else None
          }
        }
      }
    }

    /**
     * Does every order beside the external one still get its floor: maxDropBps against its venues'
     * previous-block quotes, and its minOut, or a chain hop's step minimum? A chain's last hop is
     * checked only by the build.
     */
    private def ordersKept(plan: LD2Settlement.Batch): Boolean = orders.forall { order =>
      val sellsX = order.sellsCanonicalX
      val amount = BigInt(order.terms.amountIn)
      val owed   = plan.owedFor(amount, sellsX)
      val named  = order.terms.venues.map(_.toString).toSet
      val ref    = onPair.foldLeft(BigInt(0)) { (best, e) =>
        if (named(new ErgoId(e.id).toString)) best.max(e.quote(amount, sellsX)) else best
      }
      owed * 10000L >= ref * (10000L - order.terms.maxDropBps) && (order match {
        case c: LD2Chains.Chain => c.lastHop || owed >= BigInt(c.terms.minOut)
        case _                  => owed >= BigInt(order.terms.minOut)
      })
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

  private def feeAuctionSources(scripts: LD2Scripts.Compiled,
                                pair: (Array[Byte], Array[Byte]),
                                auctions: Vector[LD2FeeAuctions.Auction],
                                claimed: Set[String],
                                height: Int,
                                eval: BatchEvaluator,
                                deadline: Deadline): Vector[Source] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val yId = new ErgoId(tokenY)
    val matching = auctions.flatMap { a =>
      if (claimed(a.input.id.toString) || a.token.id != yId) None
      else a.priceAt(height).map(price => (a, price))
    }.sortBy { case (a, price) => (price.toDouble / math.max(1L, a.token.amount).toDouble, a.input.id.toString) }
      .take(MaxAuctionsPerBatch)

    if (matching.isEmpty) return Vector.empty

    // The prefix of cheapest auctions with the most profit before the fee.
    var bestPrefix: Option[(Vector[LD2FeeAuctions.Auction], Long, Long, Long)] = None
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
          val net = owedErg - totalPrice
          if (net > 0L && bestPrefix.forall(_._4 < net))
            bestPrefix = Some((acc, totalTokens, totalPrice, net))
        }
      }
    }

    bestPrefix.map { case (selected, extY, price, _) =>
      Source("fee-auction", sellsX = false, sold = extY, takesAll = false, headInputs = false, Seq.empty, Seq.empty,
        selected.map(_.input.id.toString).toSet,
        settle = owed => if (owed < price) None else Some(Settled(price, 0L, (firstIn, firstOut, _) => {
          val ins = LD2FeeAuctions.buyInputs(selected, payoutIdx = firstOut, firstInputIdx = firstIn)
          val out = LD2FeeAuctions.payout(scripts, selected, height).setCreationHeight(height)
          (ins, Seq(out))
        })))
    }.toVector
  }

  // ── 2. SigmaFi (LotAuction, DutchAuctionVault, SaleOrder) ──────────────────────────────────────

  private def sigmaFiSources(ctx: BlockchainContext,
                             pair: (Array[Byte], Array[Byte]),
                             bookOpt: Option[ZcBook],
                             scriptsByBox: Map[String, Contract],
                             claimed: Set[String],
                             height: Int,
                             eval: BatchEvaluator,
                             deadline: Deadline): Vector[Source] = {
    val (tokenX, tokenY) = pair
    if (!tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val book = bookOpt.getOrElse(return Vector.empty)
    val yHex = Hex.toHexString(tokenY)
    val h = height.toLong
    val out = Vector.newBuilder[Source]
    var evaluated = 0

    // A source paying `price` of what it is owed for `qty` of Y, through `place`.
    def fixed(name: String, boxId: String, qty: Long, price: Long)
             (place: (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO])): Source =
      Source(name, sellsX = false, sold = qty, takesAll = false, headInputs = false, Seq.empty, Seq.empty, Set(boxId),
        settle = owed => if (owed < price) None else Some(Settled(price, 0L, place)))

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
              if owedErg - price > 0L
              zcIn <- SigmaFiBoxes.input(lot.box, ctx).filter(_.id.toString == lot.boxId)
            } {
              out += fixed("sigmafi-lot", lot.boxId, qty, price) { (_, firstOut, _) =>
                val payout = UTXO(seller, Math.addExact(lot.box.value, price), Seq.empty,
                  Seq(bytes(lot.boxId))).setCreationHeight(height)
                (Seq(zcIn.withCtxVar(0.toByte, int(firstOut))), Seq(payout))
              }
            }
          }

        case vault: ZcShareVault if ZcRules.auctionOpen(vault) && ZcRules.vaultCurrency(vault).isEmpty =>
          val sale = ZcVaultAuction(vault, ZcMarket.Erg)
          if (sale.lot.size == 1 && sale.lot.head.tokenId.equalsIgnoreCase(yHex)) {
            evaluated += 1
            val amount = sale.lot.head.amount
            // The least part that takes `units`. The vault holds what it raised, so its price is all a purchase puts in
            def partFor(units: Long): Option[ZcPart] = (if (units >= amount) sale.all(h) else sale.part(h,
              ZcSalePricing.leastFor(amount, sale.left, units).max(ZcSalePricing.SmallestPart).min(sale.left)))
              .filter(p => p.pay > 0L && p.takes.nonEmpty && ZcPartTransactions.outputErg(p) == p.raised)
            def net(p: ZcPart): Option[Long] =
              eval.owed(extX = 0L, extY = p.takes.head.amount, headOnly = false).map { case (owedErg, _) => owedErg - p.pay }
            val whole = partFor(amount)
            val some = if (amount < 2L || !sale.divides(h) || !deadline.hasTimeLeft()) None
              else maximize(1L, amount - 1L, deadline)(u => partFor(u).flatMap(net).getOrElse(Long.MinValue)).flatMap { case (u, _) => partFor(u) }
            for {
              (part, _) <- (whole.toSeq ++ some).flatMap(p => net(p).map(p -> _)).filter(_._2 > 0L).sortBy(-_._2).headOption
              zcIn <- SigmaFiBoxes.input(vault.box, ctx).filter(_.id.toString == vault.boxId)
            } out += fixed("sigmafi-vault", vault.boxId, part.takes.head.amount, part.pay) { (_, firstOut, _) =>
              val (spent, outputs) = ZcPartTransactions.purchase(ctx, part, zcIn, None, firstOut, height)
              (Seq(spent), outputs.map(_.setCreationHeight(height)))
            }
          }

        case ask: ZcAsk if !ask.priced && ask.market.tokenId.isEmpty && h < ask.expiry &&
          ask.token.tokenId.equalsIgnoreCase(yHex) && ask.token.amount > 0L =>
          evaluated += 1
          scriptsByBox.get(ask.boxId).foreach { seller =>
            // Units bought, what the seller is paid, and what that costs net of the ask box's own ERG.
            def costOf(units: Long): Option[(Long, Long)] = {
              val rawPrice = ZcRules.fixedPrice(ask, units)
              if (rawPrice <= 0 || !rawPrice.isValidLong) None
              else {
                val paid = math.max(rawPrice.toLong, MinBox)
                // A full fill takes the ask box's own ERG; a partial fill keeps it on the continuation box.
                Some((paid, if (units >= ask.token.amount) paid - ask.box.value else paid))
              }
            }
            def evalAsk(units: Long): Option[Long] =
              costOf(units).flatMap { case (_, netCost) =>
                eval.owed(extX = 0L, extY = units, headOnly = false).map { case (owedErg, _) =>
                  owedErg - netCost
                }
              }
            val fullCandidate = evalAsk(ask.token.amount).map(net => (ask.token.amount, net))
            val minF = math.max(1L, ZcRules.minFill(ask))
            val partialCandidate =
              if (ask.token.amount <= minF || !deadline.hasTimeLeft()) None
              else maximize(minF, ask.token.amount - 1L, deadline)(u => evalAsk(u).getOrElse(Long.MinValue))
                .flatMap { case (u, _) => evalAsk(u).map(net => (u, net)) }
            val best = (fullCandidate.toSeq ++ partialCandidate).filter(_._2 > 0L).sortBy(-_._2).headOption
            for {
              (units, _) <- best
              (paid, netCost) <- costOf(units)
              zcIn <- SigmaFiBoxes.input(ask.box, ctx).filter(_.id.toString == ask.boxId)
            } {
              val left = ask.token.amount - units
              out += fixed("sigmafi-ask", ask.boxId, units, netCost) { (_, firstOut, _) =>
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
            }
          }

        case _ => ()
      }
    }
    out.result()
  }

  // ── 3. Machina Finance (Limit, Grid, TokenGrid) ────────────────────────────────────────────────

  private def machinaSources(ctx: BlockchainContext,
                             pair: (Array[Byte], Array[Byte]),
                             orders: Vector[MachinaOrder],
                             claimed: Set[String],
                             height: Int,
                             fee: FeeTerms,
                             litBytes: Array[Byte],
                             eval: BatchEvaluator,
                             deadline: Deadline): Vector[Source] = {
    if (!deadline.hasTimeLeft()) return Vector.empty
    val (tokenX, tokenY) = pair
    val xHex = Hex.toHexString(tokenX)
    val yHex = Hex.toHexString(tokenY)
    val ergHex = Hex.toHexString(LD2Settlement.ErgId)
    val litHex = Hex.toHexString(litBytes)

    val matching = orders.filterNot(o => claimed(o.boxId)).filter { o =>
      val baseHex = o.base.getOrElse(ergHex)
      val tokHex  = o.tokenId.toLowerCase
      (baseHex.equalsIgnoreCase(xHex) && tokHex.equalsIgnoreCase(yHex)) ||
      (baseHex.equalsIgnoreCase(yHex) && tokHex.equalsIgnoreCase(xHex))
    }.take(MaxCandidatesPerSource)

    matching.takeWhile(_ => deadline.hasTimeLeft()).flatMap { order =>
      val baseHex = order.base.getOrElse(ergHex)
      val baseIsX = baseHex.equalsIgnoreCase(xHex)
      // Only an order based in the currency the fee is recovered in, ERG or LIT, can pay it.
      val feeInBase = order.base.isEmpty || order.base.exists(_.equalsIgnoreCase(litHex))
      if (!feeInBase || fee.inX != baseIsX) Vector.empty
      else {
        val baseIsErg = order.base.isEmpty
        val orderInOpt = Try(order.boxAsInput(ctx)).toOption.filter(_.id.toString == order.boxId)
        orderInOpt.toVector.flatMap { orderIn =>
          val perSide = Vector.newBuilder[Source]

          // Side A: box sells its token for base at `order.ask`; the external order sells that token.
          if (deadline.hasTimeLeft()) order.ask.filter(price => order.tokens > 0L && price > 0L &&
            (if (baseIsX) eval.maxXPerY else eval.maxYPerX) > price.toDouble).foreach { price =>
            def evalAsk(tokens: Long): Option[Long] = {
              val paidBase = BigInt(tokens) * price
              if (!paidBase.isValidLong) None
              else {
                val owedOpt =
                  if (baseIsX) eval.owed(extX = 0L, extY = tokens, headOnly = false).map(_._1)
                  else eval.owed(extX = tokens, extY = 0L, headOnly = false).map(_._2)
                owedOpt.map(owedBase => owedBase - paidBase.toLong)
              }
            }
            maximize(1L, order.tokens, deadline)(t => evalAsk(t).getOrElse(Long.MinValue))
              .filter { case (t, _) => evalAsk(t).exists(_ > 0L) }
              .foreach { case (tokens, _) =>
                val paidBase = tokens * price
                val keptBase = Math.addExact(order.baseHeld, paidBase)
                val childTokens = order.tokens - tokens
                val toOwner = order.kind == MachinaKind.Limit && tokens == order.tokens
                val (childVal, childBase) = if (baseIsErg) (keptBase, 0L) else (order.box.value, keptBase)
                perSide += Source("machina-ask", sellsX = !baseIsX, sold = tokens, takesAll = false, headInputs = false,
                  Seq.empty, Seq.empty, Set(order.boxId),
                  settle = owed => if (owed < paidBase) None else Some(Settled(paidBase, 0L, (_, firstOut, _) => (
                    Seq(MachinaFill.input(orderIn, order, boxSells = true, firstOut)),
                    Seq(MachinaFill.child(orderIn, order, childVal, childTokens, toOwner, childBase).setCreationHeight(height))
                  ))))
              }
          }

          // Side B: box buys the token with base at `order.bid`. The external order sells `extBase` and
          // the box takes every token it is owed, releasing their price in base.
          if (deadline.hasTimeLeft()) order.bid.filter(price => price > 0L &&
            (if (baseIsX) eval.maxYPerX else eval.maxXPerY) * price.toDouble > 1.0).foreach { price =>
            val floor = if (baseIsErg) MachinaContracts.childFloor(order, price) else 1L
            val spendableBase = order.baseHeld - floor
            val maxTokens = spendableBase / price
            // What the box keeps and releases when it buys `bought` tokens.
            def buys(bought: Long): Option[(Long, Long)] = {
              val releasedBase = BigInt(bought) * price
              val keptBase = BigInt(order.baseHeld) - releasedBase
              if (bought < 1L || bought > maxTokens || !releasedBase.isValidLong || keptBase < floor ||
                Try(Math.addExact(order.tokens, bought)).isFailure) None
              else Some((keptBase.toLong, releasedBase.toLong))
            }
            if (maxTokens >= 1L) {
              def owedFor(extBase: Long): Option[Long] =
                if (baseIsX) eval.owed(extX = extBase, extY = 0L, headOnly = false).map(_._2)
                else eval.owed(extX = 0L, extY = extBase, headOnly = false).map(_._1)
              def evalBid(extBase: Long): Option[Long] =
                owedFor(extBase).flatMap(buys).map { case (_, released) => released - extBase }
              val maxExtBase = math.min(spendableBase, math.max(1L, maxTokens * price))
              maximize(1L, maxExtBase, deadline)(eb => evalBid(eb).getOrElse(Long.MinValue))
                .filter { case (eb, _) => evalBid(eb).exists(_ > 0L) }
                .foreach { case (extBase, _) =>
                  perSide += Source("machina-bid", sellsX = baseIsX, sold = extBase, takesAll = true, headInputs = false,
                    Seq.empty, Seq.empty, Set(order.boxId),
                    settle = bought => buys(bought).map { case (keptBase, released) =>
                      val childTokens = Math.addExact(order.tokens, bought)
                      val (childVal, childBase) = if (baseIsErg) (keptBase, 0L) else (order.box.value, keptBase)
                      Settled(bought, released - extBase, (_, firstOut, _) => (
                        Seq(MachinaFill.input(orderIn, order, boxSells = false, firstOut)),
                        Seq(MachinaFill.child(orderIn, order, childVal, childTokens, toOwner = false, childBase).setCreationHeight(height))
                      ))
                    }.filter(_.surplusIn >= 0L))
                }
            }
          }

          perSide.result()
        }
      }
    }
  }

  // ── 4. SigmaUSD bank (ERG/SigUSD and ERG/SigRSV, slot-0) ───────────────────────────────────────

  private def sigmaUsdSources(ctx: BlockchainContext,
                              pair: (Array[Byte], Array[Byte]),
                              banks: Vector[(SigmaUsdArbPool, NodeBox)],
                              claimed: Set[String],
                              height: Int,
                              producer: Contract,
                              eval: BatchEvaluator,
                              deadline: Deadline): Vector[Source] = {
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
        val found = Vector.newBuilder[Source]
        def place(swap: ArbSwap): (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO]) = (_, _, _) => {
          val bankOut = pool.successor(bankIn, swap.after).setCreationHeight(height)
          val receipt = UTXO(producer, Parameters.MinFee, Seq.empty, pool.carryRegisters(swap)).setCreationHeight(height)
          (Seq(pool.input(bankIn)), Seq(bankOut, receipt))
        }

        // Direction A: the bank mints coins for ERG; the external order sells them for ERG.
        if (deadline.hasTimeLeft() && pool.marginal(xIn = true) * eval.maxXPerY > 1.0) {
          val maxCoins = pool.bank.mintFor(pool.sc, math.min(pool.bank.reserve, Long.MaxValue / 4L))
            .map(_.circDelta).getOrElse(0L)
          def evalMint(coins: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swapFor(coins, xIn = true)
              (owedErg, _) <- eval.owed(extX = 0L, extY = coins, headOnly = true)
            } yield (swap, owedErg - swap.amountIn)

          maximize(1L, maxCoins, deadline)(c => evalMint(c).fold(Long.MinValue)(_._2))
            .flatMap { case (c, _) => evalMint(c).map(r => (c, r._1, r._2)) }
            .filter(_._3 > 0L)
            .foreach { case (coins, swap, _) =>
              found += Source("sigmausd-mint", sellsX = false, sold = coins, takesAll = false, headInputs = true,
                Seq(oracleIn), Seq.empty, Set(bankBox.boxId),
                settle = owed => if (owed < swap.amountIn) None else Some(Settled(swap.amountIn, 0L, place(swap))))
            }
        }

        // Direction B: the external order sells ERG for coins; the bank redeems every coin it is owed for ERG.
        if (deadline.hasTimeLeft() && pool.marginal(xIn = false) * eval.maxYPerX > 1.0) {
          val maxErg = math.min(pool.bank.reserve, Long.MaxValue / 4L)
          def evalRedeem(extErg: Long): Option[Long] =
            for {
              (_, owedCoins) <- eval.owed(extX = extErg, extY = 0L, headOnly = true) if owedCoins > 0L
              swap <- pool.swap(owedCoins, xIn = false)
            } yield swap.amountOut - extErg

          maximize(Parameters.MinFee, maxErg, deadline)(e => evalRedeem(e).getOrElse(Long.MinValue))
            .filter { case (e, _) => evalRedeem(e).exists(_ > 0L) }
            .foreach { case (extErg, _) =>
              found += Source("sigmausd-redeem", sellsX = true, sold = extErg, takesAll = true, headInputs = true,
                Seq(oracleIn), Seq.empty, Set(bankBox.boxId),
                settle = coins => pool.swap(coins, xIn = false).filter(_.amountOut >= extErg)
                  .map(swap => Settled(coins, swap.amountOut - extErg, place(swap))))
            }
        }

        found.result()
      }).getOrElse(Vector.empty)
    }
  }

  // ── 5. ErgoDEX CL positions (ErgoDexClArbPool, appends ClConfig data input) ────────────────────

  private def ergoDexClSources(ctx: BlockchainContext,
                               pair: (Array[Byte], Array[Byte]),
                               positions: Vector[(ErgoDexClArbPool, NodeBox)],
                               claimed: Set[String],
                               height: Int,
                               eval: BatchEvaluator,
                               deadline: Deadline): Vector[Source] = {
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
        val found = Vector.newBuilder[Source]
        def place(swap: ArbSwap): (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO]) = (firstIn, firstOut, cfgIdx) => {
          val fees = pool.feeOutputs(swap).map(_.setCreationHeight(height))
          val feesAt = fees.indices.map(_ + firstOut + 1)
          val clIn = bindClInput(posIn, firstIn, firstOut, feesAt, cfgIdx)
          val clOut = pool.successor(posIn, swap.after).setCreationHeight(height)
          (Seq(clIn), clOut +: fees)
        }

        // Direction A: the position takes ERG and gives Y; the external order sells that Y for ERG.
        if (deadline.hasTimeLeft() && pool.position.y > 0L && pool.marginal(xIn = true) * eval.maxXPerY > 1.0) {
          val maxErg = pool.swapFor(pool.position.y, xIn = true).map(_.amountIn)
            .getOrElse(math.max(1L, pool.position.x.min(Long.MaxValue / 4L) * 4L))
          def evalBuyY(clErgIn: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swap(clErgIn, xIn = true) if swap.amountOut > 0L
              (owedErg, _) <- eval.owed(extX = 0L, extY = swap.amountOut, headOnly = false)
            } yield (swap, owedErg - swap.amountIn - swap.feeBoxErg)

          maximize(1L, maxErg, deadline)(e => evalBuyY(e).fold(Long.MinValue)(_._2))
            .flatMap { case (e, _) => evalBuyY(e) }
            .filter(_._2 > 0L)
            .foreach { case (swap, _) =>
              val take = swap.amountIn + swap.feeBoxErg
              found += Source("ergodex-cl", sellsX = false, sold = swap.amountOut, takesAll = false, headInputs = false,
                Seq.empty, Seq(cfgIn), Set(posBox.boxId),
                settle = owed => if (owed < take) None else Some(Settled(take, 0L, place(swap))))
            }
        }

        // Direction B: the external order sells ERG for Y; the position takes every Y it is owed and gives ERG.
        if (deadline.hasTimeLeft() && pool.position.x > 0L && pool.marginal(xIn = false) * eval.maxYPerX > 1.0) {
          val maxErg = math.max(1L, pool.position.x.min(Long.MaxValue / 4L) * 4L)
          def evalSellErg(extErg: Long): Option[Long] =
            for {
              (_, owedY) <- eval.owed(extX = extErg, extY = 0L, headOnly = false) if owedY > 0L
              swap <- pool.swap(owedY, xIn = false) if swap.amountOut > 0L
            } yield swap.amountOut - extErg - swap.feeBoxErg

          maximize(1L, maxErg, deadline)(e => evalSellErg(e).getOrElse(Long.MinValue))
            .filter { case (e, _) => evalSellErg(e).exists(_ > 0L) }
            .foreach { case (extErg, _) =>
              found += Source("ergodex-cl", sellsX = true, sold = extErg, takesAll = true, headInputs = false,
                Seq.empty, Seq(cfgIn), Set(posBox.boxId),
                settle = owedY => pool.swap(owedY, xIn = false)
                  .filter(swap => swap.amountOut - swap.feeBoxErg >= extErg)
                  .map(swap => Settled(owedY, swap.amountOut - extErg - swap.feeBoxErg, place(swap))))
            }
        }

        found.result()
      }).getOrElse(Vector.empty)
    }
  }

  // ── 6. V1 LIT/X token/token pools (LithosDexT2TArbPool, slot-0) ────────────────────────────────

  private def v1T2TSources(ctx: BlockchainContext,
                           pair: (Array[Byte], Array[Byte]),
                           pools: Vector[(LithosDexT2TArbPool, NodeBox)],
                           claimed: Set[String],
                           height: Int,
                           litBytes: Array[Byte],
                           eval: BatchEvaluator,
                           deadline: Deadline): Vector[Source] = {
    val (tokenX, tokenY) = pair
    if (tokenX.sameElements(LD2Settlement.ErgId) || !deadline.hasTimeLeft()) return Vector.empty
    val litIsX = tokenX.sameElements(litBytes)
    val litIsY = tokenY.sameElements(litBytes)
    if (!litIsX && !litIsY) return Vector.empty
    val xHex = Hex.toHexString(tokenX)
    val yHex = Hex.toHexString(tokenY)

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
        val found = Vector.newBuilder[Source]
        def place(swap: ArbSwap): (Int, Int, Int) => (Seq[InputUTXO], Seq[UTXO]) = (_, _, _) =>
          (Seq(pool.input(poolIn)), Seq(pool.successor(poolIn, swap.after).setCreationHeight(height)))

        // Direction A: V1 takes LIT and gives the other token; the external order sells it for LIT.
        if (deadline.hasTimeLeft()) {
          def evalV1TakesLit(litIn: Long): Option[(ArbSwap, Long)] =
            for {
              swap <- pool.swap(litIn, xIn = v1LitIsX) if swap.amountOut > 0L
              owedLit <- (if (litIsX) eval.owed(0L, swap.amountOut, headOnly = true).map(_._1)
                          else eval.owed(swap.amountOut, 0L, headOnly = true).map(_._2))
            } yield (swap, owedLit - litIn)

          maximize(1L, maxLit, deadline)(l => evalV1TakesLit(l).fold(Long.MinValue)(_._2))
            .flatMap { case (l, _) => evalV1TakesLit(l).map(r => (l, r._1, r._2)) }
            .filter(_._3 > 0L)
            .foreach { case (litIn, swap, _) =>
              found += Source("v1-lit-t2t", sellsX = !litIsX, sold = swap.amountOut, takesAll = false, headInputs = true,
                Seq.empty, Seq.empty, Set(poolBox.boxId),
                settle = owed => if (owed < litIn) None else Some(Settled(litIn, 0L, place(swap))))
            }
        }

        // Direction B: the external order sells LIT for the other token; V1 takes every unit of it owed and gives LIT.
        if (deadline.hasTimeLeft()) {
          def evalV2TakesLit(litIn: Long): Option[Long] =
            for {
              owedOther <- (if (litIsX) eval.owed(litIn, 0L, headOnly = true).map(_._2)
                            else eval.owed(0L, litIn, headOnly = true).map(_._1))
              if owedOther > 0L
              swap <- pool.swap(owedOther, xIn = !v1LitIsX) if swap.amountOut > 0L
            } yield swap.amountOut - litIn

          maximize(1L, maxLit, deadline)(l => evalV2TakesLit(l).getOrElse(Long.MinValue))
            .filter { case (l, _) => evalV2TakesLit(l).exists(_ > 0L) }
            .foreach { case (litIn, _) =>
              found += Source("v1-lit-t2t", sellsX = litIsX, sold = litIn, takesAll = true, headInputs = true,
                Seq.empty, Seq.empty, Set(poolBox.boxId),
                settle = owedOther => pool.swap(owedOther, xIn = !v1LitIsX).filter(_.amountOut >= litIn)
                  .map(swap => Settled(owedOther, swap.amountOut - litIn, place(swap))))
            }
        }

        found.result()
      }
    }
  }
}
