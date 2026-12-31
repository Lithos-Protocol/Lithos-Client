package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import node.model.{NodeAsset, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.scalaapi.scalaByteType
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import sigma.Colls
import sigma.ast.ErgoTree
import sigmafi.zc.ZcMarket
import transactions.batching.Batcher
import transactions.batching.arb._
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage}
import transactions.candidate.{CandidateBundle, CapitalEntry, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.concurrent.duration.{Deadline, Duration}
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/** What ZC box a collateral arb bundle purchases, and its contract-exact purchase terms. */
sealed trait ZcArbTarget {
  def boxId: String
  def box: NodeBox
  def market: ZcMarket
  def priceInMarket: Long
}

final case class ZcLotTarget(lot: ZcLot, seller: Contract, priceInMarket: Long) extends ZcArbTarget {
  def boxId: String = lot.boxId
  def box: NodeBox = lot.box
  def market: ZcMarket = lot.market
}

final case class ZcSaleOrderTarget(ask: ZcAsk, seller: Contract, units: Long, priceInMarket: Long) extends ZcArbTarget {
  def boxId: String = ask.boxId
  def box: NodeBox = ask.box
  def market: ZcMarket = ask.market
  def full: Boolean = units >= ask.token.amount
}

/** Part of collateral on sale, or all of it. `borrower` is paid what a purchase that ends a loan's sale leaves over. */
final case class ZcPartTarget(part: ZcPart, borrower: Option[Contract]) extends ZcArbTarget {
  def boxId: String = part.sale.record.boxId
  def box: NodeBox = part.sale.record.box
  def market: ZcMarket = part.market
  def priceInMarket: Long = part.pay
}

/**
 * A priced, confirmed-profit ZC collateral arbitrage plan:
 * - `acquireSwaps` (`ERG -> SigUSD`), the swaps that buy the token the ZC target is paid in, none when it is paid in ERG
 * - the ZC purchase itself (`target`)
 * - `valuation`: exact AMM liquidation plan(s) for priced tokens + any unpriced tokens swept to the wallet
 * - `netProfit`: strictly guaranteed ERG profit after purchase cost and any unpriced-token sweep minimum
 */
final case class ZcArbPlan(target: ZcArbTarget, acquireSwaps: Vector[ArbSwap], valuation: ZcBasketValuation,
                           ergCost: Long, netProfit: Long, poolsAfter: Map[String, ArbPool]) {
  def legs: Int = acquireSwaps.size + 1 + valuation.liquidationLegs
  def allSwaps: Vector[ArbSwap] = acquireSwaps ++ valuation.liquidations.flatMap(_.swaps)
  /** The purchase, when it is one of collateral sold in parts. */
  def part: Option[ZcPart] = target match { case ZcPartTarget(p, _) => Some(p); case _ => None }
}

/**
 * Evaluates and atomically executes arbitrage across SigmaFi ZC collateral contracts on this miner's own block
 * (never broadcast):
 * - `LotAuction` (`ZcLot`, ERG and SigUSD markets)
 * - `SaleOrder` (`ZcAsk`, non-priced fixed-price asks selling AMM-priced tokens, ERG and SigUSD markets)
 * - `BondVault` (`ZcSettlement` on sale, a defaulted loan's collateral, in ERG and any market whose currency a pool sells)
 * - `DutchAuctionVault` (`ZcShareVault`, state 1 floor and state 4 excess) and `BondSlot` (`ZcSeriesSlot`), what such a sale left
 *
 * The last two sell in parts ([[ZcPartSale]]), so one lot can take many rounds. The rounds of one block follow each other on the
 * `ArbStake` box, each with what the ones before it earned. The last returns the exact stake value with zero tokens to
 * `stake.contract` and emits the profit of all of them to `profitTo`, re-verified on the signed outputs before offering. Unpriced (0-value)
 * tokens a purchase cannot leave go to the miner's wallet, for `MinBox` off its profit.
 */
object ZcCollateralArb {

  private val logger = LoggerFactory.getLogger("ZcCollateralArb")

  /** Most ZC auction/ask boxes evaluated per block build, protecting the candidate path against spam floods. */
  final val MaxEvaluatedTargets = 200
  /** Most resolver reads per arb build when looking up seller scripts not yet in the tracker. */
  final val MaxResolverReads = 32
  /** Most transactions in one round on the stake (acquire + purchase + up to 6 liquidation legs). */
  final val MaxLegsPerRound = 8
  /** Most unbuildable/failing targets tolerated per block build so spam never starves DEX cycles. */
  final val MaxUnbuildablePerBuild = 8

  private final val MinBox: Long = ZcBoxes.MinBox

  /** Boxes whose pricing threw and was logged, so that one is not logged again at every search. */
  private val reported = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap[String, java.lang.Boolean] {
    override def removeEldestEntry(e: java.util.Map.Entry[String, java.lang.Boolean]): Boolean = size > 1024
  })

  /** `f` for the box `boxId`, or None when it throws: anyone can make a box, and one that cannot be priced may only cost itself. */
  private[zc] def contained[A](boxId: String)(f: => Option[A]): Option[A] = try f catch {
    case NonFatal(ex) =>
      if (reported.put(boxId, true) == null) logger.warn(s"Could not price ZC box $boxId, leaving it out: $ex")
      None
  }

  /** A lot's payout names the lot in R4. */
  private final val LotTagBytes = 34

  private def bytes(hex: String): ErgoValue[_] = ErgoValue.of(Colls.fromArray(Hex.decode(hex)), scalaByteType)
  private def int(i: Int): ErgoValue[_] = ErgoValue.of(i)
  private def long(l: Long): ErgoValue[_] = ErgoValue.of(l)
  private def token(id: String, n: Long): Token = Token(ErgoId.create(id), n)

  private def contractOf(treeHex: String): Option[Contract] = Try {
    sigma.VersionContext.withVersions(sigma.VersionContext.V6SoftForkVersion, sigma.VersionContext.V6SoftForkVersion) {
      Contract(ErgoTree.fromHex(treeHex))
    }
  }.toOption

  /** What `p` holds of its X side, or of Y: the most a swap could take of it. */
  def poolReserve(p: ArbPool, xSide: Boolean): Double = p match {
    case e: ErgoDexArbPool => math.max(0L, if (xSide) e.state.reservesX else e.state.reservesY).toDouble
    case l: LithosDexArbPool => math.max(0L, if (xSide) l.state.reservesX else l.state.reservesY).toDouble
    case t: LithosDexT2TArbPool => math.max(0L, if (xSide) t.state.reservesX else t.state.reservesY).toDouble
    case v: LithosDexV2ArbPool => math.max(0L, if (xSide) v.reserves.realX else v.reserves.realY).toDouble
    case c: ErgoDexClArbPool => math.max(0L, if (xSide) c.position.x else c.position.y).toDouble
    case m: MewArbPool => (if (xSide) m.state.x else m.state.y).toDouble
    case b: SigmaUsdArbPool => math.max(0L, if (xSide) b.bank.reserve else if (b.sc) b.bank.scTokens else b.bank.rcTokens).toDouble
  }

  /**
   * Finds the single most profitable ZC collateral arb opportunity on `book` (excluding `spentBoxes`) given current
   * `pools`, `maxErgIn`, `minProfit` and remaining `slots`, among the plans `admit` takes. Pure apart from bounded
   * script cache reads. `direct` plans for [[ZcDirectSale]], where a token of the collateral may itself be swapped for the currency
   * owed; the stake path cannot carry that out. Boxes with a higher `order` are priced after every one with a lower, and `priced` is told
   * each box priced and whether anything admitted came of it. A purchase of defaulted collateral has to earn `percent` on every nanoERG
   * spent as well. `fits` says which plans the pools can carry out at any size, so that a part is sized among those alone, and `traded` which
   * tokens anything buys, these `pools` or others.
   */
  def bestPlan(book: ZcBook, createdInBasis: Seq[(String, ZcRecord)], pools: Map[String, ArbPool],
               resolveScript: ZcRecord => Option[Contract], blockHeight: Int, maxErgIn: Long, minProfit: Long,
               slots: Int, minLegProceeds: Long, spentBoxes: Set[String],
               pricer: ZcAssetPricer = ZcAssetPricer.Default,
               admit: ZcArbPlan => Boolean = _ => true,
               deadline: Option[Deadline] = None, direct: Boolean = false, order: String => Long = _ => 0L,
               priced: (String, Boolean) => Unit = (_, _) => (), percent: Int = 0, fits: ZcArbPlan => Boolean = _ => true,
               traded: Option[String => Boolean] = None): Option[(ZcArbPlan, Option[String])] = {
    if (slots < 1 || maxErgIn < MinBox || minProfit < ArbStage.MinProfitOutput || deadline.exists(_.isOverdue())) None
    else {
      val h = blockHeight.toLong
      val poolIdx: Option[ZcPoolIndex] = if (pricer eq ZcAssetPricer.Default) Some(ZcPoolIndex.of(pools)) else None
      // What the curves say each box is worth, so that only those that may pay are priced, and the best first
      val estimate: Option[ZcEstimate] = poolIdx.map(new ZcEstimate(_))
      val legCap = math.min(MaxLegsPerRound, slots)
      val buying = ZcBuying(maxErgIn, legCap, minLegProceeds, minProfit, percent, direct, fits, traded, deadline)

      def cost(e: ZcEstimate, market: ZcMarket, amount: BigInt): Double =
        if (amount <= 0) 0.0 else if (!amount.isValidLong) Double.PositiveInfinity
        else market.tokenId.fold(amount.toDouble)(e.cost(_, amount.toLong))

      // The most `tokens` sell for in the swaps a purchase has left once `owed` of a token was bought
      def worth(e: ZcEstimate, tokens: Seq[NodeAsset], market: ZcMarket, owed: BigInt): Double = {
        val left = math.min(ZcCollateralPricing.MaxLiquidationLegs, legCap - 1 - (if (market.tokenId.isDefined && owed > 0) 1 else 0))
        if (left <= 0) 0.0
        else tokens.map(t => e.sale(t.tokenId, t.amount, two = left > 1)).filter(_ > 0.0).sorted(Ordering[Double].reverse).take(left).sum
      }

      // Everything in a box but the currency owed, `erg` of it nanoERG
      def sale(e: ZcEstimate, erg: Double, tokens: Seq[NodeAsset], market: ZcMarket, owed: BigInt): Option[Double] =
        Some(erg + worth(e, tokens, market, owed) - cost(e, market, owed)).filter(_ > 0.0)

      def scoreCandidate(r: ZcRecord): Option[Double] = r match {
        // The SDK this client signs with takes no box listing a token twice, however well it prices
        case _ if ZcRules.repeatsToken(r.box.assets) => None
        case l: ZcLot if ZcRules.lotValid(l) && h < l.expiry =>
          estimate.fold(Option(l.box.value.toDouble)) { e =>
            val p = ZcRules.lotPrice(l, h)
            if (p <= 0L) None
            else sale(e, if (l.market.tokenId.isDefined) math.max(0L, l.box.value - MinBox).toDouble else 0.0, l.box.assets, l.market, p)
          }
        case a: ZcAsk if !a.priced && h < a.expiry && a.token.amount > 0L &&
          a.terms.size >= 2 && a.terms(0) > 0L && a.terms(1) > 0L =>
          estimate.fold(Option(a.box.value.toDouble)) { e =>
            val (id, n, least) = (a.token.tokenId, a.token.amount, math.max(1L, ZcRules.minFill(a)))
            val token = a.market.tokenId.isDefined
            // The payout's box minimum comes on top of a token price, and is the least of an ERG one
            def owed(units: Long): Double = {
              val price = ZcRules.fixedPrice(a, units)
              if (token) cost(e, a.market, price) + MinBox else math.max(price.toDouble, MinBox.toDouble)
            }
            val all = worth(e, Seq(a.token), a.market, 1)
            val whole = a.box.value.toDouble + all - owed(n)
            val rest = ZcSizing.askRest(a.box)
            val part = if (least >= n || all <= 0.0 || rest.isEmpty) 0.0 else {
              val unit = a.terms(0).toDouble / a.terms(1).toDouble * a.market.tokenId.fold(1.0)(e.unit)
              math.min(e.gain(id, unit, least, n, two = legCap > (if (token) 3 else 2)), all - owed(least))
            }
            Some(math.max(whole, part)).filter(_ > 0.0)
          }
        case _ => ZcPartSale.of(r).filter(_.open(h)).flatMap(s =>
          estimate.fold(Option(s.record.box.value.toDouble))(ZcPartBuyer.estimate(s, h, _, direct, legCap)))
      }

      val candidates = Vector.newBuilder[(ZcRecord, Option[String], Double)]
      book.boxes.valuesIterator.filterNot(e => spentBoxes.contains(e.boxId)).foreach { e =>
        contained(e.boxId)(scoreCandidate(e.record)).foreach(s => candidates += ((e.record, None, s)))
      }
      createdInBasis.foreach { case (txId, r) =>
        if (!spentBoxes.contains(r.boxId)) contained(r.boxId)(scoreCandidate(r)).foreach(s => candidates += ((r, Some(txId), s)))
      }

      // What earlier searches found worthless goes last, then the highest estimate first, for at most MaxEvaluatedTargets boxes
      var best: Option[(ZcArbPlan, Option[String])] = None
      def consider(plan: ZcArbPlan, parentTx: Option[String]): Boolean = {
        val useful = plan.netProfit >= minProfit && plan.legs <= legCap && admit(plan)
        if (useful) {
          val beats = best.forall { case (prev, _) =>
            plan.netProfit > prev.netProfit || (plan.netProfit == prev.netProfit &&
              (plan.legs < prev.legs || (plan.legs == prev.legs && plan.target.boxId < prev.target.boxId)))
          }
          if (beats) best = Some(plan -> parentTx)
        }
        useful
      }

      val ranked = candidates.result().map { case (rec, by, score) => (rec, by, (order(rec.boxId), -score, rec.boxId)) }.sortBy(_._3)
        .iterator.take(MaxEvaluatedTargets)
      var first = true
      while (ranked.hasNext && !deadline.exists(_.isOverdue())) {
        val (rec, parentTx, _) = ranked.next()
        val evaluated = contained(rec.boxId)(rec match {
          case l: ZcLot => evaluateLot(l, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer, poolIdx)
          case a: ZcAsk => evaluateSaleOrder(a, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer,
            poolIdx, deadline)
          case r => ZcPartSale.of(r).flatMap(evaluatePart(_, pools, resolveScript, h, buying, pricer, poolIdx))
        })
        val useful = evaluated.exists(consider(_, parentTx))
        // One cut short was not found worthless, unless it had all of the time there was, as it would have again
        if (useful || first || !deadline.exists(_.isOverdue())) priced(rec.boxId, useful)
        first = false
      }
      best
    }
  }

  /**
   * What [[ZcPoolIndex.acquisitions]] finds, each with the pools it leaves; a pricer of its own buys through one pool alone. One
   * step that buys nothing when `amount` is 0.
   */
  private def acquisitions(tokenId: String, amount: Long, pools: Map[String, ArbPool], poolIdx: Option[ZcPoolIndex],
                           maxLegs: Int): Vector[(Vector[ArbSwap], Map[String, ArbPool], Option[ZcPoolIndex])] =
    if (amount == 0L) Vector((Vector.empty, pools, poolIdx))
    else if (maxLegs < 1) Vector.empty
    else poolIdx match {
      case Some(idx) => idx.acquisitions(tokenId, amount, maxLegs).map { case (a, ni) => (a.swaps, ni.pools, Some(ni)) }
      case None => ZcCollateralPricing.acquireToken(tokenId, amount, pools).map { case (s, np) => (Vector(s), np, None) }.toVector
    }

  /** The plan of `plans` that nets most, the first of equals. */
  private def mostOf(plans: Seq[ZcArbPlan]): Option[ZcArbPlan] =
    plans.reduceLeftOption((a, b) => if (b.netProfit > a.netProfit) b else a)

  /** Evaluates a `LotAuction` box at `height` (ERG or SigUSD market). */
  def evaluateLot(lot: ZcLot, pools: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract],
                  height: Long, maxErgIn: Long, maxLegs: Int, minLegProceeds: Long,
                  pricer: ZcAssetPricer, poolIdx: Option[ZcPoolIndex] = None): Option[ZcArbPlan] = {
    if (!ZcRules.lotValid(lot) || height >= lot.expiry) return None
    // Contract refuses a token-market lot that holds its own payment currency.
    if (lot.market.tokenId.exists(id => lot.box.assets.exists(_.tokenId == id))) return None
    val price = ZcRules.lotPrice(lot, height)
    if (price <= 0L) return None

    lot.market.tokenId match {
      case None =>
        if (price > maxErgIn || maxLegs < 2 || Try(Math.addExact(lot.box.value, price)).isFailure) None
        else {
          val valn = ZcCollateralPricing.evaluateBasket(0L, lot.box.assets, pools, pricer,
            math.min(ZcCollateralPricing.MaxLiquidationLegs, maxLegs - 1), minLegProceeds, poolIdx)
          val net = valn.totalErgOut - price - valn.sweepErgCost
          if (net <= 0L || Try(Math.addExact(price, valn.sweepErgCost)).getOrElse(Long.MaxValue) > maxErgIn) None
          else resolveScript(lot).filter(s => ZcSizing.pays(s.propBytes.length, lot.box.value + price, Seq.empty, LotTagBytes)).map(seller =>
            ZcArbPlan(ZcLotTarget(lot, seller, price), Vector.empty, valn, price, net, valn.poolsAfter))
        }

      case Some(currencyId) =>
        if (maxLegs < 2 || lot.box.value < MinBox) None
        else mostOf(acquisitions(currencyId, price, pools, poolIdx, maxLegs - 1).flatMap { case (acq, afterAcq, afterIdx) =>
          val acqCost = acq.head.amountIn
          if (acqCost > maxErgIn) None
          else {
            val ergFromLot = lot.box.value - MinBox
            val valn = ZcCollateralPricing.evaluateBasket(ergFromLot, lot.box.assets, afterAcq, pricer,
              math.min(ZcCollateralPricing.MaxLiquidationLegs, maxLegs - 1 - acq.size), minLegProceeds, afterIdx)
            val afterPurchaseDraw = Try(Math.addExact(acqCost, valn.sweepErgCost - ergFromLot)).getOrElse(Long.MaxValue)
            val peakErg = math.max(acqCost, afterPurchaseDraw)
            val net = valn.totalErgOut - acqCost - valn.sweepErgCost
            if (net <= 0L || peakErg > maxErgIn) None
            else resolveScript(lot).filter(s => ZcSizing.pays(s.propBytes.length, MinBox, Seq(price), LotTagBytes)).map(seller =>
              ZcArbPlan(ZcLotTarget(lot, seller, price), acq, valn, acqCost, net, valn.poolsAfter))
          }
        })
    }
  }

  /**
   * The part of `sale`'s collateral at `height` that earns most, in the way `buying` allows. It is what ends a loan's sale, or all that is
   * left of another lot, when that pays; else as much as these pools take at a profit.
   */
  def evaluatePart(sale: ZcPartSale, pools: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract], height: Long, buying: ZcBuying,
                   pricer: ZcAssetPricer = ZcAssetPricer.Default, poolIdx: Option[ZcPoolIndex] = None): Option[ZcArbPlan] =
    if (!sale.open(height) || buying.maxLegs < 1) None
    else new ZcPartBuyer(sale, height, poolIdx.getOrElse(ZcPoolIndex.of(pools)), buying, pricer, resolveScript(sale.record)).best

  /**
   * Evaluates a non-priced `SaleOrder` selling an AMM-priced token. Checks both full fill (which also recovers
   * `ask.box.value` ERG) and optimal partial fill (ternary search over `[minFill, amount - 1]`).
   */
  def evaluateSaleOrder(ask: ZcAsk, pools: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract],
                        height: Long, maxErgIn: Long, maxLegs: Int, minLegProceeds: Long,
                        pricer: ZcAssetPricer, poolIdx: Option[ZcPoolIndex] = None,
                        deadline: Option[Deadline] = None): Option[ZcArbPlan] = {
    if (ask.priced || height >= ask.expiry || ask.token.amount < 1L || maxLegs < 2 || deadline.exists(_.isOverdue()))
      return None
    val tokenId = ask.token.tokenId
    // What the order's continuation has to hold over the order itself, or None when none can be made
    val topUp = ZcSizing.askRest(ask.box).map(_ - ask.box.value)
    // Fast-path reject: unpriced tokens (bond units, shares, wraps for now) return None in O(1) with zero reads.
    val quick = poolIdx match {
      case Some(idx) => idx.priceDefault(tokenId, ask.token.amount, math.min(2, maxLegs - 1), minLegProceeds).map(_._1)
      case None => pricer.price(tokenId, ask.token.amount, pools, math.min(2, maxLegs - 1), minLegProceeds).map(_._1)
    }
    if (quick.isEmpty) return None

    // Selling what is bought takes a leg after the purchase's own
    def acquire(currencyId: String, amount: Long) =
      if (amount <= 0L) None else acquisitions(currencyId, amount, pools, poolIdx, maxLegs - 2).lastOption

    def tryUnits(units: Long): Option[(Long, Vector[ArbSwap], ZcBasketValuation, Long)] = {
      if (units < 1L || units > ask.token.amount) return None
      val full = units == ask.token.amount
      if (!full && (units < ZcRules.minFill(ask) || topUp.isEmpty)) return None
      val priceBig = ZcRules.fixedPrice(ask, units)
      if (priceBig <= 0 || !priceBig.isValidLong) return None
      val rawPrice = priceBig.toLong
      // The order's own nanoERG when bought whole, else what its continuation takes on top
      val recoveredAskErg = if (full) ask.box.value else -topUp.get

      ask.market.tokenId match {
        case None =>
          val paidErg = math.max(rawPrice, MinBox)
          // Peak ERG needed before the sale completes: paidErg - recoveredAskErg
          val netErgOutFromCarry = paidErg - recoveredAskErg
          if (netErgOutFromCarry > maxErgIn || maxLegs < 2) None
          else {
            val valn = ZcCollateralPricing.evaluateBasket(0L, Seq(NodeAsset(tokenId, units)), pools, pricer,
              math.min(2, maxLegs - 1), minLegProceeds, poolIdx)
            if (valn.liquidations.isEmpty ||
              Try(Math.addExact(netErgOutFromCarry, valn.sweepErgCost)).getOrElse(Long.MaxValue) > maxErgIn) None
            else {
              val net = valn.totalErgOut - netErgOutFromCarry - valn.sweepErgCost
              if (net > 0L) Some((rawPrice, Vector.empty, valn, net)) else None
            }
          }

        case Some(currencyId) =>
          if (maxLegs < 3) None
          else {
            acquire(currencyId, rawPrice).flatMap { case (acq, afterAcq, afterIdx) =>
              val acqCost = acq.head.amountIn
              if (acqCost > maxErgIn) None
              else {
                val ergCost = acqCost + MinBox - recoveredAskErg
                val valn = ZcCollateralPricing.evaluateBasket(0L, Seq(NodeAsset(tokenId, units)), afterAcq, pricer,
                  math.min(2, maxLegs - 1 - acq.size), minLegProceeds, afterIdx)
                val afterPurchaseDraw = Try(Math.addExact(ergCost, valn.sweepErgCost)).getOrElse(Long.MaxValue)
                val peakErg = math.max(acqCost, afterPurchaseDraw)
                if (valn.liquidations.isEmpty || peakErg > maxErgIn) None
                else {
                  val net = valn.totalErgOut - ergCost - valn.sweepErgCost
                  if (net > 0L) Some((rawPrice, acq, valn, net)) else None
                }
              }
            }
          }
      }
    }

    // Check full fill, plus ternary search over affordable partial fills when allowed and amount > minFill
    var bestUnits: Option[(Long, Long, Vector[ArbSwap], ZcBasketValuation, Long)] =
      tryUnits(ask.token.amount).map { case (p, acq, v, net) => (ask.token.amount, p, acq, v, net) }

    val minF = math.max(1L, ZcRules.minFill(ask))
    if (ask.token.amount > minF && topUp.isDefined && !deadline.exists(_.isOverdue())) {
      def affordable(u: Long): Boolean = {
        val pBig = ZcRules.fixedPrice(ask, u)
        if (pBig <= 0 || !pBig.isValidLong) false
        else ask.market.tokenId match {
          case None => BigInt(math.max(pBig.toLong, MinBox)) + topUp.get <= maxErgIn
          case Some(currencyId) =>
            maxLegs >= 3 && acquire(currencyId, pBig.toLong).exists { case (acq, _, _) =>
              BigInt(acq.head.amountIn) + MinBox + topUp.get <= maxErgIn
            }
        }
      }

      if (affordable(minF)) {
        // Bound the upper search endpoint directly to the largest affordable partial fill so the search never plateaus
        // on unaffordable sizes.
        var hi = if (affordable(ask.token.amount - 1L)) ask.token.amount - 1L else {
          var a = minF
          var b = ask.token.amount - 1L
          while (a < b && !deadline.exists(_.isOverdue())) {
            val mid = a + (b - a + 1L) / 2L
            if (affordable(mid)) a = mid else b = mid - 1L
          }
          a
        }
        var lo = minF
        // Use exact signed profit (including negative net for tiny fills) so the objective is strictly unimodal over [lo, hi].
        def signedNet(u: Long): Long = {
          val pBig = ZcRules.fixedPrice(ask, u)
          if (pBig <= 0 || !pBig.isValidLong) Long.MinValue
          else {
            val rawPrice = pBig.toLong
            ask.market.tokenId match {
              case None =>
                val paidErg = math.max(rawPrice, MinBox)
                val valn = ZcCollateralPricing.evaluateBasket(0L, Seq(NodeAsset(tokenId, u)), pools, pricer,
                  math.min(2, maxLegs - 1), 0L, poolIdx)
                valn.totalErgOut - paidErg - topUp.get - valn.sweepErgCost
              case Some(currencyId) =>
                acquire(currencyId, rawPrice).fold(Long.MinValue) { case (acq, afterAcq, afterIdx) =>
                  val valn = ZcCollateralPricing.evaluateBasket(0L, Seq(NodeAsset(tokenId, u)), afterAcq, pricer,
                    math.min(2, maxLegs - 1 - acq.size), 0L, afterIdx)
                  valn.totalErgOut - (acq.head.amountIn + MinBox) - topUp.get - valn.sweepErgCost
                }
            }
          }
        }
        while (hi - lo > 2L && !deadline.exists(_.isOverdue())) {
          val third = (hi - lo) / 3L
          val (m1, m2) = (lo + third, hi - third)
          if (signedNet(m1) < signedNet(m2)) lo = m1 + 1L else hi = m2
        }
        if (hi - lo <= 2L) {
          var u = lo
          while (u <= hi && !deadline.exists(_.isOverdue())) {
            tryUnits(u).foreach { case (p, acq, v, net) =>
              if (bestUnits.forall(b => net > b._5)) bestUnits = Some((u, p, acq, v, net))
            }
            u += 1L
          }
        }
      }
    }

    bestUnits.flatMap { case (units, rawPrice, acq, valn, net) =>
      val ergCost = valn.totalErgOut - net - valn.sweepErgCost
      resolveScript(ask).filter(s => ZcSizing.paysSeller(ask.market, s.propBytes.length, rawPrice)).map(seller =>
        ZcArbPlan(ZcSaleOrderTarget(ask, seller, units, rawPrice), acq, valn, ergCost, net, valn.poolsAfter))
    }
  }

  /**
   * One purchase signed on the stake: its transactions in order, the pools they moved, and what follows it. `carry` is the stake with
   * all that was earned on it so far. `left` is what the purchase leaves on sale, with the transaction that made it. `closed` signs the
   * last transaction again so that it returns `stake` nanoERG and pays the rest out as profit.
   */
  private[zc] final case class Round(plan: ZcArbPlan, legs: Vector[SignedTransaction], moved: Vector[(ArbSwap, InputUTXO, String)],
                                     carry: InputUTXO, left: Option[(String, ZcRecord)], closed: Long => Try[Closed]) {
    def ids: Vector[String] = legs.map(CandidateTx.txId)
  }

  /** The end of a chain of rounds: its last transaction, the stake it returns and the profit of them all. */
  private[zc] final case class Closed(last: SignedTransaction, stake: InputUTXO, profit: InputUTXO)

  /**
   * Signs one round of `plan` on `carry`, whose script takes everything back:
   * 1. The swaps that buy the token owed (`ERG -> SigUSD`), if any
   * 2. The ZC purchase, sweeping any unpriced tokens to `wallet.contract`
   * 3. Each AMM liquidation swap (`Token -> ERG`, or 2-hop `Token -> Mid -> ERG`)
   *
   * Fails when a pool no longer trades as priced, or the round does not earn what was planned.
   */
  private[zc] def sign(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan, poolBoxOf: String => InputUTXO, start: InputUTXO,
                       blockHeight: Int, profitTo: Contract, minProfit: Long): Try[Round] = Try {
    val home = start.contract
    var carry = start
    var legs = Vector.empty[SignedTransaction]
    var moved = Vector.empty[(ArbSwap, InputUTXO, String)]
    var localPools = Map.empty[String, InputUTXO]
    def poolBox(nft: String): InputUTXO = localPools.getOrElse(nft, poolBoxOf(nft))
    /** Signs the last transaction for `stake` nanoERG back and the rest as profit. */
    var ending: Long => (SignedTransaction, Int) = (_: Long) => throw new IllegalStateException("the round has no transaction")

    def trade(planned: ArbSwap, repriced: ArbPool => Option[ArbSwap], fault: String): Unit = {
      val box = poolBox(planned.pool.nft)
      val swap = repriced(planned.pool.withBox(box.id.toString)).filter(s => s.amountIn == planned.amountIn && s.amountOut == planned.amountOut)
        .getOrElse(throw new IllegalStateException(s"pool ${planned.pool.nft} no longer $fault"))
      val from = carry
      def signed(profit: Option[Long]) = ArbLeg.build(ctx, wallet, swap, box, Seq(from), home, blockHeight, profit = profit.map(profitTo -> _))
      val tx = signed(None)
      val next = InputUTXO(tx.getOutputsToSpend.get(0))
      ArbPool.keys(swap.after).foreach(k => localPools += k -> next)
      moved :+= ((swap, next, CandidateTx.txId(tx)))
      carry = InputUTXO(tx.getOutputsToSpend.get(1))
      val held = carry.value
      ending = stake => signed(Some(Math.subtractExact(held, stake))) -> 1
      legs :+= tx
    }

    plan.acquireSwaps.foreach(p => trade(p, _.swapFor(p.amountOut, p.xIn), "sells its token as priced"))

    val zcInput = SigmaFiBoxes.input(plan.target.box, ctx).filter(_.id.toString == plan.target.boxId)
      .getOrElse(throw new IllegalStateException(s"ZC target box ${plan.target.boxId} does not read back"))
    val purchase = buildPurchaseLeg(ctx, wallet, plan, zcInput, carry, blockHeight, profitTo)
    val (bought, carryAt) = purchase(None)
    val txId = CandidateTx.txId(bought)
    val left = plan.part.filter(p => p.after > 0L && !p.ends).flatMap(_ =>
      ZcBoxes.read(ZcBatchTransactions.nodeBoxOf(bought.getOutputsToSpend.get(0), txId, 0)).map(txId -> _))
    carry = InputUTXO(bought.getOutputsToSpend.get(carryAt))
    val afterPurchase = carry.value
    ending = stake => purchase(Some(Math.subtractExact(afterPurchase, stake)))
    legs :+= bought

    plan.valuation.liquidations.flatMap(_.swaps).foreach(p => trade(p, _.swap(p.amountIn, p.xIn), "liquidates its token as priced"))

    val earned = Math.subtractExact(carry.value, start.value)
    require(carry.tokens.isEmpty && carry.contract.ergoTreeHex == home.ergoTreeHex && earned >= minProfit,
      s"the round returns ${carry.value} nanoERG and ${carry.tokens.size} token(s) on ${start.value}, under the floor of $minProfit")
    val end = ending
    Round(plan, legs, moved, carry, left, stake => Try {
      val (tx, at) = end(stake)
      val (back, profit) = (InputUTXO(tx.getOutputsToSpend.get(at)), InputUTXO(tx.getOutputsToSpend.get(at + 1)))
      require(back.value == stake && back.tokens.isEmpty && back.contract.ergoTreeHex == home.ergoTreeHex,
        s"ZC arb returned ${back.value} nanoERG and ${back.tokens.size} token(s) where stake was $stake")
      require(profit.value >= minProfit && profit.tokens.isEmpty && profit.contract.ergoTreeHex == profitTo.ergoTreeHex,
        s"ZC arb profit ${profit.value} is below floor $minProfit")
      Closed(tx, back, profit)
    })
  }

  /**
   * The box of `target` as its purchase at `height` spends it, the outputs that purchase requires, from output `at` on, and the scripts
   * they name by hash.
   */
  private[zc] def purchase(ctx: BlockchainContext, target: ZcArbTarget, in: InputUTXO, at: Int, height: Int): (InputUTXO, Seq[UTXO], Seq[Contract]) =
    target match {
      case ZcLotTarget(lot, seller, price) =>
        val tag = Seq(bytes(lot.boxId))
        (in.withCtxVar(0.toByte, int(at)), Seq(lot.market.tokenId match {
          case None => UTXO(seller, Math.addExact(lot.box.value, price), Seq.empty, tag)
          case Some(id) => UTXO(seller, MinBox, Seq(token(id, price)), tag)
        }), Seq.empty)
      case ZcSaleOrderTarget(ask, seller, units, price) =>
        val tag = Seq(bytes(ask.boxId), long(units))
        val payout = ask.market.tokenId match {
          case None => UTXO(seller, math.max(price, MinBox), Seq.empty, tag)
          case Some(id) => UTXO(seller, MinBox, Seq(token(id, price)), tag)
        }
        val left = ask.token.amount - units
        val rest = if (left <= 0L) None
          else Some(UTXO(ask.script.contract, ZcSizing.askRest(ask.box).getOrElse(ask.box.value), Seq(token(ask.token.tokenId, left)), in.registers)
            .withRegNum(6, bytes(ask.boxId)))
        (rest.foldLeft(in.withCtxVar(0.toByte, int(at)))((b, _) => b.withCtxVar(1.toByte, int(at + 1))), payout +: rest.toSeq, Seq.empty)
      case ZcPartTarget(part, borrower) =>
        val (spent, outputs) = ZcPartTransactions.purchase(ctx, part, in, borrower, at, height)
        (spent, outputs, ZcPartTransactions.named(part, borrower))
    }

  /**
   * The ZC purchase spending `[zcInput, carry]`, to be signed with that many nanoERG of its carry split off as profit, or none. With it
   * comes the index of its carry output, which a profit output follows.
   */
  private def buildPurchaseLeg(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan, zcInput: InputUTXO, carry: InputUTXO,
                               blockHeight: Int, profitTo: Contract): Option[Long] => (SignedTransaction, Int) = {
    val height = math.max(blockHeight, TxBuilder.newestInput(Seq(zcInput, carry)))
    val (spentZc, protoOutputs, named) = purchase(ctx, plan.target, zcInput, 0, height)
    val inErg = Math.addExact(zcInput.value, carry.value)
    val protoErg = protoOutputs.map(_.value).foldLeft(0L)(Math.addExact)

    // Compute exact token balance remaining after protocol outputs
    val inTokens = (zcInput.tokens ++ carry.tokens).groupBy(_.id.toString).map { case (id, ts) => id -> ts.map(_.amount).sum }
    val outTokens = protoOutputs.flatMap(_.tokens).groupBy(_.id.toString).map { case (id, ts) => id -> ts.map(_.amount).sum }
    val netTokens = (inTokens.keySet ++ outTokens.keySet).flatMap { id =>
      val diff = inTokens.getOrElse(id, 0L) - outTokens.getOrElse(id, 0L)
      require(diff >= 0L, s"ZC purchase leg lacks ${-diff} of token $id")
      if (diff > 0L) Some(id -> diff) else None
    }.toMap

    val liquidatedTokens = plan.valuation.liquidations.map(l => l.tokenId -> l.amount).toMap
    val sweepTokens = netTokens.flatMap { case (id, amt) =>
      val keep = liquidatedTokens.getOrElse(id, 0L)
      require(amt >= keep, s"ZC purchase leg expected $keep of $id to liquidate but holds $amt")
      val extra = amt - keep
      if (extra > 0L) Some(token(id, extra)) else None
    }.toVector
    val carryTokens = plan.valuation.liquidations.map(l => token(l.tokenId, l.amount))

    val sweepOut = if (sweepTokens.isEmpty) None
      else Some(ZcSizing.sized(ctx, UTXO(wallet.contract, MinBox, sweepTokens), MinBox).setCreationHeight(height))
    val carryErg = inErg - protoErg - sweepOut.fold(0L)(_.value)
    val carryIndex = protoOutputs.size + (if (sweepOut.isDefined) 1 else 0)

    split => {
      val kept = carryErg - split.getOrElse(0L)
      require(split.forall(_ > 0L) && kept >= ArbLeg.MinCarryValue,
        s"ZC purchase carry holds $kept nanoERG, under floor ${ArbLeg.MinCarryValue}")
      val outputs = protoOutputs.map(o => if (o.creationHeight.isEmpty) o.setCreationHeight(height) else o) ++ sweepOut.toSeq ++
        Seq(UTXO(carry.contract, kept, carryTokens).setCreationHeight(height)) ++
        split.map(p => UTXO(profitTo, p).setCreationHeight(height)).toSeq
      val unsigned = TxBuilder(ctx)
        .setInputs(ZcUserTransactions.disclosedAll(Seq(spentZc, carry), outputs, named): _*)
        .setOutputs(outputs: _*)
        .setPreHeader(ctx.createPreHeader().height(blockHeight).build())
        .buildTx(0L, wallet.p2pk)
      Batcher.withNodeMinimums(ctx, wallet.sign(unsigned)) -> carryIndex
    }
  }

  /** What one block's purchases on the stake left: the bundles, the stake's last box with its creator, and the pools as they stand. */
  final case class OnStake(bundles: Vector[CandidateBundle], carry: InputUTXO, carryParent: Option[String], states: Map[String, ArbPool],
                           places: Map[String, (Either[NodeBox, InputUTXO], Option[String])])

  /** What bounds one block's purchases on the stake: transactions, time, and the most one round may have out, 0 for all of the stake. */
  final case class StakeLimits(slots: Int, maxErgIn: Long, maxCost: Long, minProfit: Long, percent: Int, minLegProceeds: Long,
                               selectUntil: Deadline, buildUntil: Deadline)

  /**
   * Buys ZC collateral on `stake` in rounds, each starting from what the one before returned, so the stake and what it earned go round until
   * nothing pays or a limit is reached. Every round is signed on the outputs of the last, and is a bundle of its own: one that cannot be
   * built leaves those before it as they are. The final round returns the stake whole and pays out what all of them earned. `created` are
   * ZC boxes this block already made, with the transaction each came from.
   */
  def buildAll(ctx: BlockchainContext, wallet: NodeWallet, book: ZcBook, resolver: ZcResolver, basis: ArbBasis, created: Vector[(String, ZcRecord)],
               initialStates: Map[String, ArbPool], initialPlaces: Map[String, (Either[NodeBox, InputUTXO], Option[String])],
               initialCarry: InputUTXO, initialCarryParent: Option[String], blockHeight: Int, limits: StakeLimits, profitTo: Contract,
               reserve: String => Boolean, refused: Set[String], onRefuse: String => Unit,
               pricer: ZcAssetPricer = ZcAssetPricer.Default, tried: ZcTried = new ZcTried): OnStake = {
    val readBudget = new ZcBudget(MaxResolverReads)
    val resolveScript: ZcRecord => Option[Contract] =
      r => resolver.script(r, pending = false, readBudget).flatMap(contractOf)
    val stake = initialCarry.value

    /** Everything one more round starts from. */
    case class At(states: Map[String, ArbPool], places: Map[String, (Either[NodeBox, InputUTXO], Option[String])], carry: InputUTXO,
                  carryParent: Option[String], open: Vector[(String, ZcRecord)])
    var at = At(initialStates, initialPlaces, initialCarry, initialCarryParent, created)
    // Each round with what it started from
    var rounds = Vector.empty[(At, Round)]
    var spentZc = basis.spent ++ refused
    var used = 0
    var unbuildable = 0
    var going = true
    val pools = new ZcDoubted

    def poolInput(from: At)(nft: String): InputUTXO = from.places(nft)._1.fold(box => {
      val in = SigmaFiBoxes.input(box, ctx).getOrElse(throw new IllegalStateException(s"pool box ${box.boxId} invalid"))
      require(in.id.toString == box.boxId, s"pool box ${box.boxId} reads back as ${in.id}")
      in
    }, identity)

    /** The pools of `from` once `moved` have traded. A box holding several pool states (the bank's two sides) moves them all. */
    def after(from: At, moved: Seq[(ArbSwap, InputUTXO, String)]): At = moved.foldLeft(from) { case (a, (swap, box, txId)) =>
      a.copy(states = ArbPool.moved(a.states, swap.after.withBox(box.id.toString)),
        places = ArbPool.keys(swap.after).foldLeft(a.places)((all, k) => all + (k -> (Right(box) -> Some(txId)))))
    }

    def bundleOf(from: At, plan: ZcArbPlan, legs: Vector[SignedTransaction], capital: Seq[CapitalEntry]): CandidateBundle = {
      val ids = legs.map(CandidateTx.txId)
      val poolParents = plan.allSwaps.map(_.pool.nft).distinct.flatMap(nft => from.places.get(nft).flatMap(_._2))
      val zcParent = from.open.collectFirst { case (tx, r) if r.boxId == plan.target.boxId => tx }
      CandidateBundle(legs.map(CandidateTx.signed(_, ArbKind.ZcArb)),
        (poolParents ++ zcParent ++ from.carryParent).distinct.filterNot(ids.contains).map(ChainFromPackage), capital)
    }

    val planUntil = Seq(limits.selectUntil, limits.buildUntil).min
    while (going && used < limits.slots && unbuildable < MaxUnbuildablePerBuild && !planUntil.isOverdue()) {
      // What the rounds so far earned goes round with the stake
      val cap = if (limits.maxCost > 0L) limits.maxCost else Math.addExact(limits.maxErgIn, at.carry.value - stake)
      var worthless = Vector.empty[String]
      val found = bestPlan(book, at.open, pools.trusted(at.states), resolveScript, blockHeight, math.min(cap, at.carry.value - ArbLeg.MinCarryValue),
        limits.minProfit, limits.slots - used, limits.minLegProceeds, spentZc, pricer, deadline = Some(planUntil), order = tried.order(_),
        priced = (id, useful) => if (!useful) worthless :+= id, percent = limits.percent)
      tried.note(worthless)
      found match {
        case None => going = false
        case Some(_) if limits.buildUntil.isOverdue() => going = false
        case Some((plan, _)) => sign(ctx, wallet, plan, poolInput(at), at.carry, blockHeight, profitTo, limits.minProfit) match {
          case Failure(ex) =>
            logger.warn(s"Could not build ZC collateral arb for ${plan.target.boxId} at $blockHeight, skipping: ${ex.getMessage}")
            spentZc += plan.target.boxId
            onRefuse(plan.target.boxId)
            pools.failed(plan)
            unbuildable += 1
          case Success(round) if !reserve(round.carry.id.toString) =>
            logger.warn(s"${round.carry.id} could not be noted as the next arb stake; stopping ZC arb for $blockHeight")
            going = false
          case Success(round) =>
            rounds :+= (at -> round)
            at = after(at, round.moved).copy(carry = round.carry, carryParent = Some(round.ids.last),
              open = at.open.filterNot(_._2.boxId == plan.target.boxId) ++ round.left)
            spentZc += plan.target.boxId
            used += round.legs.size
        }
      }
    }

    /**
     * `done`'s bundles, the last of them returning the stake whole. A round whose end cannot be signed is given up with its boxes, and all
     * of them when the stake they return cannot be noted.
     */
    def closed(done: Vector[(At, Round)]): OnStake = done.lastOption match {
      case None => OnStake(Vector.empty, initialCarry, initialCarryParent, initialStates, initialPlaces)
      case Some((from, round)) => round.closed(stake) match {
        case Success(end) if !reserve(end.stake.id.toString) =>
          logger.warn(s"${end.stake.id} could not be noted as the next arb stake; buying no ZC collateral on it for $blockHeight")
          closed(Vector.empty)
        case Failure(ex) =>
          logger.warn(s"Could not end ZC collateral arb for ${round.plan.target.boxId} at $blockHeight, leaving that round out: ${ex.getMessage}")
          closed(done.init)
        case Success(end) =>
          val legs = round.legs.init :+ end.last
          val lastId = CandidateTx.txId(end.last)
          // The transaction that pays out is another than the one it stands for, and so is the box of a pool it moves
          val moved = round.moved.map { case (swap, box, txId) =>
            if (txId == round.ids.last) (swap, InputUTXO(end.last.getOutputsToSpend.get(0)), lastId) else (swap, box, txId) }
          val bundles = done.init.map { case (a, r) => bundleOf(a, r.plan, r.legs, Seq.empty) } :+
            bundleOf(from, round.plan, legs, Seq(CapitalEntry(CapitalOrigin.Arbitrage, end.profit, lastId)))
          val stands = after(from, moved)
          logger.info(s"Arb buys ZC collateral in ${done.size} round(s) on the stake for block $blockHeight, ${end.profit.value} nanoERG profit")
          OnStake(bundles, end.stake, Some(lastId), stands.states, stands.places)
      }
    }
    closed(rounds)
  }
}

/**
 * The pools a build or a broadcast pass stops using because purchases through them could not be signed or were refused. The collateral may be at fault the first time, but
 * a second failure gives up the pool that made it look worth buying, the one its dearest token is sold at first. So collateral only its
 * maker's own pool pays for cannot use up the failures one allows, nor take with it the other pools its purchase went through.
 */
private[batching] final class ZcDoubted {
  private var once = Set.empty[String]
  private var given = Set.empty[String]

  def failed(plan: ZcArbPlan): Unit = {
    val sale = plan.valuation.liquidations.sortBy(-_.ergOut).headOption.flatMap(_.swaps.headOption)
    sale.orElse(plan.acquireSwaps.headOption).map(_.pool.holder).foreach(pool => if (once(pool)) given += pool else once += pool)
  }

  /** `pools` without those given up. */
  def trusted(pools: Map[String, ArbPool]): Map[String, ArbPool] =
    if (given.isEmpty) pools else pools.filterNot { case (_, p) => given(p.holder) }
}
