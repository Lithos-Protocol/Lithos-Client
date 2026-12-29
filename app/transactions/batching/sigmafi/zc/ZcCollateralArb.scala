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

final case class ZcVaultTarget(vault: ZcShareVault, market: ZcMarket, priceInMarket: Long,
                               afterCurrency: Long) extends ZcArbTarget {
  def boxId: String = vault.boxId
  def box: NodeBox = vault.box
}

final case class ZcSaleOrderTarget(ask: ZcAsk, seller: Contract, units: Long, priceInMarket: Long) extends ZcArbTarget {
  def boxId: String = ask.boxId
  def box: NodeBox = ask.box
  def market: ZcMarket = ask.market
  def full: Boolean = units >= ask.token.amount
}

/**
 * A matured bond's collateral, bought whole at `sale`'s price: the lender's vault gets the debt and `borrower` the rest.
 * The buyer gets the fee reserve too, and any of the loan's currency among the collateral pays part of the price.
 */
final case class ZcBondTarget(bond: ZcBond, borrower: Option[Contract], sale: ZcOnSale) extends ZcArbTarget {
  def boxId: String = bond.boxId
  def box: NodeBox = bond.box
  def market: ZcMarket = bond.market
  def priceInMarket: Long = sale.price
}

/**
 * The collateral a series is auctioning after a default, bought whole: the series keeps `kept` of its currency and `borrower`
 * gets `surplus`. What the slot already holds of the currency pays part of that, and the slot's spare nanoERG in a SigUSD
 * series is the buyer's.
 */
final case class ZcSlotTarget(slot: ZcSeriesSlot, borrower: Option[Contract], kept: Long, surplus: Long) extends ZcArbTarget {
  def boxId: String = slot.boxId
  def box: NodeBox = slot.box
  def market: ZcMarket = slot.market
  def priceInMarket: Long = kept + surplus
  /** The slot as a purchase spends it, and the outputs it requires from output `at` on. */
  def purchase(ctx: BlockchainContext, in: InputUTXO, at: Int): (InputUTXO, Seq[UTXO]) = {
    val spend = ZcSeriesTransactions.settleLot(ctx, slot, in, kept, surplus, borrower, at)
    (spend.inputs.head, spend.outputs)
  }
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
}

/**
 * Evaluates and atomically executes arbitrage across SigmaFi ZC collateral contracts on this miner's own block
 * (never broadcast):
 * - `LotAuction` (`ZcLot`, ERG and SigUSD markets)
 * - `DutchAuctionVault` (`ZcShareVault`, state 1 floor and state 4 excess, ERG and SigUSD markets)
 * - `SaleOrder` (`ZcAsk`, non-priced fixed-price asks selling AMM-priced tokens, ERG and SigUSD markets)
 * - `Bond` (`ZcBond`, matured collateral for sale, in ERG and any market whose currency a pool sells)
 * - `BondSlot` (`ZcSeriesSlot`, the collateral of a series' defaulted loan at auction, ERG and SigUSD markets)
 *
 * Every bundle starts from the `ArbStake` box, returns the exact stake value with zero tokens to `stake.contract`,
 * sweeps any unpriced (0-value) tokens to the miner's wallet (deducting `MinBox` from profit up front), and emits
 * `profit >= minProfit` to `profitTo` — re-verified on the actual signed outputs before offering.
 */
object ZcCollateralArb {

  private val logger = LoggerFactory.getLogger("ZcCollateralArb")

  /** Most ZC auction/ask boxes evaluated per block build, protecting the candidate path against spam floods. */
  final val MaxEvaluatedTargets = 200
  /** Most resolver reads per arb build when looking up seller scripts not yet in the tracker. */
  final val MaxResolverReads = 32
  /** Most transactions in one ZC arb bundle (acquire + purchase + up to 6 liquidation legs). */
  final val MaxLegsPerBundle = 8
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

  /** Available ERG liquidity on an ERG-paired pool, upper-bounding proceeds from selling its token. */
  private def poolErgLiquidity(p: ArbPool): Double = p match {
    case e: ErgoDexArbPool if e.x.isErg => math.max(0L, e.state.reservesX - e.state.minReservesX).toDouble
    case l: LithosDexArbPool => math.max(0L, l.state.reservesX).toDouble
    case c: ErgoDexClArbPool if c.x.isErg => math.max(0L, c.position.x).toDouble
    case b: SigmaUsdArbPool => math.max(0L, b.bank.reserve).toDouble
    case v: LithosDexV2ArbPool if v.x.isErg => math.max(0L, v.reserves.realX).toDouble
    case m: MewArbPool if m.x.isErg => m.state.x.toDouble
    case _ => 0.0
  }

  /** Raw reserve on side X or Y of `p`, used to cap 2-hop T2T liquidity estimates. */
  private[zc] def poolReserve(p: ArbPool, xSide: Boolean): Double = p match {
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
   * owed; the stake path cannot carry that out.
   */
  def bestPlan(book: ZcBook, createdInBasis: Seq[(String, ZcRecord)], pools: Map[String, ArbPool],
               resolveScript: ZcRecord => Option[Contract], blockHeight: Int, maxErgIn: Long, minProfit: Long,
               slots: Int, minLegProceeds: Long, spentBoxes: Set[String],
               pricer: ZcAssetPricer = ZcAssetPricer.Default,
               admit: ZcArbPlan => Boolean = _ => true,
               deadline: Option[Deadline] = None, direct: Boolean = false): Option[(ZcArbPlan, Option[String])] = {
    if (slots < 1 || maxErgIn < MinBox || minProfit < ArbStage.MinProfitOutput || deadline.exists(_.isOverdue())) None
    else {
      val h = blockHeight.toLong
      val poolIdx: Option[ZcPoolIndex] = if (pricer eq ZcAssetPricer.Default) Some(ZcPoolIndex.of(pools)) else None
      // O(|pools|) upper-bound sell spot map, liquidity-depth cap, and lower-bound buy cost map for the shipped AMM
      // pricer: filters unpriced/underwater boxes in O(1) and caps each token's estimated proceeds by actual ERG depth.
      val spotRates: Option[(Map[String, Double], Map[String, Double], Map[String, Double])] =
        if (pricer eq ZcAssetPricer.Default) {
          val direct = scala.collection.mutable.HashMap.empty[String, Double]
          val directDepth = scala.collection.mutable.HashMap.empty[String, Double].withDefaultValue(0.0)
          val minAcquire = scala.collection.mutable.HashMap.empty[String, Double]
          pools.valuesIterator.filter(_.x.isErg).foreach { p =>
            p.y.tokenId.foreach { id =>
              val sellRate = p.marginal(xIn = false)
              if (sellRate > direct.getOrElse(id, 0.0)) direct.update(id, sellRate)
              val ergLiq = poolErgLiquidity(p)
              if (ergLiq > 0.0) directDepth.update(id, directDepth(id) + ergLiq)
              val buySlope = p.marginal(xIn = true)
              if (buySlope > 0.0) {
                val ergPerToken = 1.0 / buySlope
                if (ergPerToken < minAcquire.getOrElse(id, Double.PositiveInfinity)) minAcquire.update(id, ergPerToken)
              }
            }
          }
          val combined = scala.collection.mutable.HashMap.empty[String, Double] ++= direct
          val acquire = scala.collection.mutable.HashMap.empty[String, Double] ++= minAcquire
          def through(id: String, mid: String, midPerToken: Double): Unit =
            minAcquire.get(mid).map(_ * midPerToken).filter(_ < acquire.getOrElse(id, Double.PositiveInfinity)).foreach(acquire.update(id, _))
          val twoHopCap = scala.collection.mutable.HashMap.empty[String, scala.collection.mutable.HashMap[String, Double]]
          def addTwoHopCap(tok: String, mid: String, capErg: Double, midDepth: Double): Unit = if (capErg > 0.0 && midDepth > 0.0) {
            val byMid = twoHopCap.getOrElseUpdate(tok, scala.collection.mutable.HashMap.empty[String, Double])
            val prev = byMid.getOrElse(mid, 0.0)
            byMid.update(mid, math.min(midDepth, prev + capErg))
          }
          pools.valuesIterator.filter(!_.x.isErg).foreach { p =>
            for (xId <- p.x.tokenId; yId <- p.y.tokenId) {
              val (yPerX, xPerY) = (p.marginal(xIn = true), p.marginal(xIn = false))
              if (yPerX > 0.0) through(yId, xId, 1.0 / yPerX)
              if (xPerY > 0.0) through(xId, yId, 1.0 / xPerY)
              direct.get(yId).foreach { mid =>
                val r = p.marginal(xIn = true) * mid
                if (r > combined.getOrElse(xId, 0.0)) combined.update(xId, r)
                val midDepth = directDepth(yId)
                addTwoHopCap(xId, yId, math.min(poolReserve(p, xSide = false) * mid, midDepth), midDepth)
              }
              direct.get(xId).foreach { mid =>
                val r = p.marginal(xIn = false) * mid
                if (r > combined.getOrElse(yId, 0.0)) combined.update(yId, r)
                val midDepth = directDepth(xId)
                addTwoHopCap(yId, xId, math.min(poolReserve(p, xSide = true) * mid, midDepth), midDepth)
              }
            }
          }
          val ergDepth = combined.keysIterator.map { id =>
            val twoHop = twoHopCap.get(id).map(_.valuesIterator.sum).getOrElse(0.0)
            id -> (directDepth(id) + twoHop)
          }.toMap
          Some((combined.toMap, ergDepth, acquire.toMap))
        } else None

      def costLower(market: ZcMarket, priceInMarket: Long, minAcquire: Map[String, Double]): Double =
        if (priceInMarket <= 0L) 0.0
        else market.tokenId match {
          case None => priceInMarket.toDouble
          case Some(curId) =>
            minAcquire.get(curId.toLowerCase).filter(_ > 0.0)
              .map(r => priceInMarket.toDouble * r).getOrElse(Double.PositiveInfinity)
        }

      // With `direct`, what is owed may come from a token the box holds, at a cost only the evaluation works out
      def owedLower(market: ZcMarket, short: Long, held: Seq[NodeAsset], minAcquire: Map[String, Double]): Double =
        if (direct && short > 0L && market.tokenId.exists(id => poolIdx.exists(_.trades(id, held)))) 0.0
        else costLower(market, short, minAcquire)

      def scoreCandidate(r: ZcRecord): Option[Double] = r match {
        case l: ZcLot if ZcRules.lotValid(l) && h < l.expiry =>
          spotRates match {
            case Some((spot, depth, minAcquire)) =>
              val p = ZcRules.lotPrice(l, h)
              if (p <= 0L) None
              else {
                val ergVal = if (l.market.tokenId.isDefined) math.max(0L, l.box.value - MinBox).toDouble else 0.0
                var tokVal = 0.0
                var hasPriced = false
                l.box.assets.foreach { t =>
                  val tid = t.tokenId.toLowerCase
                  spot.get(tid).foreach { rate =>
                    val cap = depth.getOrElse(tid, 0.0)
                    if (t.amount > 0L && rate > 0.0 && cap > 0.0) {
                      hasPriced = true
                      tokVal += math.min(t.amount.toDouble * rate, cap)
                    }
                  }
                }
                val est = (ergVal + tokVal) - costLower(l.market, p, minAcquire)
                if ((hasPriced || ergVal > 0.0) && est > 0.0) Some(est) else None
              }
            case None => Some(l.box.value.toDouble)
          }
        case v: ZcShareVault if ZcRules.auctionOpen(v) =>
          spotRates match {
            case Some((spot, depth, minAcquire)) =>
              val cur = ZcRules.vaultCurrency(v)
              ZcMarket.of(cur).flatMap { market =>
                val excess = ZcRules.excessAuction(v)
                val priceOpt: Option[Long] = if (excess) {
                  if (BigInt(h) >= BigInt(v.auction(6)) + BigInt(v.auction(3))) None
                  else ZcRules.excessPrice(v, h).filter(_ > 0L)
                } else {
                  val before = ZcRules.currencyHeld(v)
                  ZcRules.lotTarget(v, h).map(t => math.max(t, before) - before)
                }
                priceOpt.flatMap { price =>
                  val threshold = ZcRules.threshold(v)
                  val ergVal = if (cur.isDefined && !ZcRules.saleKeepsErg(v)) math.max(0L, v.box.value - MinBox).toDouble else 0.0
                  var tokVal = 0.0
                  var hasPriced = false
                  v.box.assets.drop(1).foreach { t =>
                    if (!cur.contains(t.tokenId) && (!excess || t.amount < threshold)) {
                      val tid = t.tokenId.toLowerCase
                      spot.get(tid).foreach { rate =>
                        val cap = depth.getOrElse(tid, 0.0)
                        if (t.amount > 0L && rate > 0.0 && cap > 0.0) {
                          hasPriced = true
                          tokVal += math.min(t.amount.toDouble * rate, cap)
                        }
                      }
                    }
                  }
                  val est = (ergVal + tokVal) - costLower(market, price, minAcquire)
                  if ((hasPriced || ergVal > 0.0) && est > 0.0) Some(est) else None
                }
              }
            case None => Some(v.box.value.toDouble)
          }
        case a: ZcAsk if !a.priced && h < a.expiry && a.token.amount > 0L &&
          a.terms.size >= 2 && a.terms(0) > 0L && a.terms(1) > 0L =>
          spotRates match {
            case Some((spot, depth, minAcquire)) =>
              val tid = a.token.tokenId.toLowerCase
              spot.get(tid).filter(_ > 0.0).flatMap { rate =>
                val cap = depth.getOrElse(tid, 0.0)
                val curUnitCost = a.market.tokenId match {
                  case None => 1.0
                  case Some(curId) => minAcquire.getOrElse(curId.toLowerCase, Double.PositiveInfinity)
                }
                if (curUnitCost.isInfinite || cap <= 0.0) None
                else {
                  val maxProceeds = math.min(a.token.amount.toDouble * rate, cap)
                  val fullRawPrice = ZcRules.fixedPrice(a, a.token.amount).toDouble
                  val fullCost = if (a.market.tokenId.isEmpty) math.max(fullRawPrice, MinBox.toDouble)
                    else fullRawPrice * curUnitCost + MinBox.toDouble
                  val fullEst = a.box.value.toDouble + maxProceeds - fullCost
                  val askUnitCost = (a.terms(0).toDouble / a.terms(1).toDouble) * curUnitCost
                  val partialEst = if (rate > askUnitCost) maxProceeds * (1.0 - askUnitCost / rate)
                    else Double.NegativeInfinity
                  val est = math.max(fullEst, partialEst)
                  if (est > 0.0) Some(est) else None
                }
              }
            case None => Some(a.box.value.toDouble)
          }
        case b: ZcBond if h >= b.maturity && h < b.maturity + ZcPricing.AuctionBlocks =>
          onSale(b, h).flatMap { sale =>
            val own = b.collateral.filter(t => b.market.tokenId.contains(t.tokenId)).map(t => BigInt(t.amount)).sum
            spotRates match {
              case Some((spot, depth, minAcquire)) =>
                val tokVal = b.collateral.filterNot(t => b.market.tokenId.contains(t.tokenId)).map { t =>
                  val tid = t.tokenId.toLowerCase
                  spot.get(tid).fold(0.0)(rate => math.min(t.amount.toDouble * rate, depth.getOrElse(tid, 0.0)))
                }.sum
                val est = b.box.value.toDouble + tokVal - owedLower(b.market, (BigInt(sale.price) - own).toLong, b.collateral, minAcquire)
                if (est > 0.0) Some(est) else None
              case None => Some(b.box.value.toDouble)
            }
          }
        case s: ZcSeriesSlot if s.auctioning && !ZcSeriesMath.cashLot(s) =>
          slotSale(s, h).flatMap { case (kept, surplus) =>
            spotRates match {
              case Some((spot, depth, minAcquire)) =>
                val tokVal = ZcSeriesMath.lot(s).map { t =>
                  val tid = t.tokenId.toLowerCase
                  spot.get(tid).fold(0.0)(rate => math.min(t.amount.toDouble * rate, depth.getOrElse(tid, 0.0)))
                }.sum
                val spare = if (s.market.tokenId.isEmpty) 0.0 else s.box.value.toDouble
                val est = spare + tokVal - owedLower(s.market, (BigInt(kept) + surplus - ZcSeriesMath.held(s)).toLong,
                  ZcSeriesMath.lot(s), minAcquire)
                if (est > 0.0) Some(est) else None
              case None => Some(s.box.value.toDouble)
            }
          }
        case _ => None
      }

      val candidates = Vector.newBuilder[(ZcRecord, Option[String], Double)]
      book.boxes.valuesIterator.filterNot(e => spentBoxes.contains(e.boxId)).foreach { e =>
        contained(e.boxId)(scoreCandidate(e.record)).foreach(s => candidates += ((e.record, None, s)))
      }
      createdInBasis.foreach { case (txId, r) =>
        if (!spentBoxes.contains(r.boxId)) contained(r.boxId)(scoreCandidate(r)).foreach(s => candidates += ((r, Some(txId), s)))
      }

      // Rank highest estimated gross ERG first and evaluate at most MaxEvaluatedTargets boxes.
      val legCap = math.min(MaxLegsPerBundle, slots)
      var best: Option[(ZcArbPlan, Option[String])] = None
      def consider(plan: ZcArbPlan, parentTx: Option[String]): Unit =
        if (plan.netProfit >= minProfit && plan.legs <= legCap && admit(plan)) {
          val beats = best.forall { case (prev, _) =>
            plan.netProfit > prev.netProfit || (plan.netProfit == prev.netProfit &&
              (plan.legs < prev.legs || (plan.legs == prev.legs && plan.target.boxId < prev.target.boxId)))
          }
          if (beats) best = Some(plan -> parentTx)
        }

      val ranked = candidates.result().sortBy { case (rec, _, score) => (-score, rec.boxId) }
        .iterator.take(MaxEvaluatedTargets)
      while (ranked.hasNext && !deadline.exists(_.isOverdue())) {
        val (rec, parentTx, _) = ranked.next()
        val evaluated = contained(rec.boxId)(rec match {
          case l: ZcLot => evaluateLot(l, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer, poolIdx)
          case v: ZcShareVault => evaluateVault(v, pools, h, maxErgIn, legCap, minLegProceeds, pricer, poolIdx)
          case a: ZcAsk => evaluateSaleOrder(a, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer,
            poolIdx, deadline)
          case b: ZcBond => evaluateBond(b, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer, poolIdx, direct, admit)
          case s: ZcSeriesSlot => evaluateSlot(s, pools, resolveScript, h, maxErgIn, legCap, minLegProceeds, pricer, poolIdx, direct, admit)
          case _ => None
        })
        evaluated.foreach(consider(_, parentTx))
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

  /** `b`'s maturity auction at `height`, when its collateral is for sale. */
  private def onSale(b: ZcBond, height: Long): Option[ZcOnSale] =
    ZcRules.liquidationOf(ZcBondTerms.of(b), height, None).toOption.collect { case s: ZcOnSale => s }

  /**
   * Evaluates buying matured `b`'s collateral at `height`: the price in the loan's currency, less what of it the
   * collateral holds, against everything else it holds and its fee reserve. Each output takes at least a box minimum.
   */
  def evaluateBond(b: ZcBond, pools: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract], height: Long,
                   maxErgIn: Long, maxLegs: Int, minLegProceeds: Long, pricer: ZcAssetPricer,
                   poolIdx: Option[ZcPoolIndex] = None, direct: Boolean = false,
                   admit: ZcArbPlan => Boolean = _ => true): Option[ZcArbPlan] = onSale(b, height).flatMap { sale =>
    val back = ZcUserTransactions.saleBack(b.market, sale)
    val others = b.collateral.filterNot(t => b.market.tokenId.contains(t.tokenId))
    // nanoERG the vault's and the borrower's outputs take, and the loan's token still to be found
    val (ergOut, short) = b.market.tokenId match {
      case None => ((if (back) BigInt(sale.debt).max(ZcBoxes.MinBox) + sale.due else BigInt(sale.price).max(ZcBoxes.MinBox)), BigInt(0))
      case Some(id) => (BigInt(if (back) 2L * MinBox else MinBox),
        BigInt(sale.price) - b.collateral.filter(_.tokenId == id).map(t => BigInt(t.amount)).sum)
    }
    evaluateSale(b.box, b.market, ergOut, short, others, pools, maxErgIn, maxLegs, minLegProceeds, pricer, poolIdx, direct, admit)(
      (if (back) resolveScript(b).map(Some(_)) else Some(None)).map(ZcBondTarget(b, _, sale)))
  }

  /** What buying `s`'s lot at `height` leaves with the series and its borrower, when it is for sale. */
  private def slotSale(s: ZcSeriesSlot, height: Long): Option[(Long, Long)] = ZcSeriesMath.sale(s, height).toOption
    .filter { case (kept, surplus) => (BigInt(kept) + surplus).isValidLong }

  /** Evaluates buying the collateral a series is auctioning in `s` at `height`, as [[evaluateBond]] does a bond's. */
  def evaluateSlot(s: ZcSeriesSlot, pools: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract], height: Long,
                   maxErgIn: Long, maxLegs: Int, minLegProceeds: Long, pricer: ZcAssetPricer,
                   poolIdx: Option[ZcPoolIndex] = None, direct: Boolean = false,
                   admit: ZcArbPlan => Boolean = _ => true): Option[ZcArbPlan] =
    if (ZcSeriesMath.cashLot(s)) None
    else slotSale(s, height).flatMap { case (kept, surplus) =>
      val (ergOut, short) = if (s.market.tokenId.isEmpty) (BigInt(ZcSeriesMath.base(s)) + kept + surplus, BigInt(0))
        else (BigInt(MinBox) + s.sweepFee + (if (surplus > 0L) MinBox else 0L), BigInt(kept) + surplus - ZcSeriesMath.held(s))
      evaluateSale(s.box, s.market, ergOut, short, ZcSeriesMath.lot(s), pools, maxErgIn, maxLegs, minLegProceeds, pricer, poolIdx, direct, admit)(
        (if (surplus > 0L) resolveScript(s).map(Some(_)) else Some(None)).map(ZcSlotTarget(s, _, kept, surplus)))
    }

  /**
   * Evaluates buying everything in `box` but the currency of `market` it holds: its outputs take `ergOut` nanoERG, `short` of
   * the currency has to be found, and `others` are the buyer's to sell. `target` is made only for a sale that pays. When `direct`,
   * one of `others` may be swapped straight for the currency, where buying it with ERG leaves nothing `admit` takes.
   */
  private def evaluateSale(box: NodeBox, market: ZcMarket, ergOut: BigInt, short: BigInt, others: Seq[NodeAsset], pools: Map[String, ArbPool],
                           maxErgIn: Long, maxLegs: Int, minLegProceeds: Long, pricer: ZcAssetPricer, poolIdx: Option[ZcPoolIndex],
                           direct: Boolean, admit: ZcArbPlan => Boolean)
                          (target: => Option[ZcArbTarget]): Option[ZcArbPlan] = {
    val acquired =
      if (short <= 0) Vector((Vector.empty[ArbSwap], pools, poolIdx))
      else if (!short.isValidLong) Vector.empty
      else acquisitions(market.tokenId.get, short.toLong, pools, poolIdx, maxLegs - 1)
    // What the box's own ERG leaves once its outputs are paid is the gain, and the rest of the token is sold afterwards
    val swapped = for {
      idx <- poolIdx if direct && short > 0 && short.isValidLong
      spare = BigInt(box.value) - ergOut if spare > 0 && spare.isValidLong
      (swap, next) <- idx.acquireWith(market.tokenId.get, short.toLong, others)
      left = others.map(t => if (swap.assetIn.tokenId.contains(t.tokenId.toLowerCase)) t.copy(amount = t.amount - swap.amountIn) else t)
      valn = ZcCollateralPricing.evaluateBasket(spare.toLong, left, next.pools, pricer, 0, minLegProceeds, Some(next))
      net = spare - valn.sweepErgCost if net > 0
    } yield (swap, valn, net.toLong)
    val bought = acquired.flatMap { case (acq, afterAcq, afterIdx) =>
      val acqCost = acq.headOption.fold(0L)(_.amountIn)
      val legs = 1 + acq.size
      // What the box's own nanoERG leaves after the outputs, or what the buyer adds to them
      val left = BigInt(box.value) - ergOut
      if (acqCost > maxErgIn || maxLegs < legs || !left.isValidLong) None
      else {
        val (gained, added) = (left.max(0).toLong, (-left).max(0).toLong)
        val valn = ZcCollateralPricing.evaluateBasket(gained, others, afterAcq, pricer,
          math.min(ZcCollateralPricing.MaxLiquidationLegs, maxLegs - legs), minLegProceeds, afterIdx)
        val cost = Try(Math.addExact(acqCost, added)).getOrElse(Long.MaxValue)
        val peak = math.max(acqCost, Try(Math.addExact(cost, valn.sweepErgCost - gained)).getOrElse(Long.MaxValue))
        val net = BigInt(valn.totalErgOut) - cost - valn.sweepErgCost
        if (net <= 0 || peak > maxErgIn) None
        else Some((acq, valn, cost, net.toLong))
      }
    }
    // A venue taking the token leaves only the box's ERG as gain, so it is second to any that pays for the purchase in ERG
    lazy val sold = target
    def plan(acq: Vector[ArbSwap], valn: ZcBasketValuation, cost: Long, net: Long): Option[ZcArbPlan] =
      sold.map(ZcArbPlan(_, acq, valn, cost, net, valn.poolsAfter)).filter(admit)
    mostOf(bought.flatMap { case (acq, valn, cost, net) => plan(acq, valn, cost, net) })
      .orElse(swapped.flatMap { case (swap, valn, net) => plan(Vector(swap), valn, 0L, net) })
  }

  /** Evaluates a `DutchAuctionVault` box with an open floor (state 1) or excess (state 4) auction at `height`. */
  def evaluateVault(v: ZcShareVault, pools: Map[String, ArbPool], height: Long, maxErgIn: Long, maxLegs: Int,
                    minLegProceeds: Long, pricer: ZcAssetPricer, poolIdx: Option[ZcPoolIndex] = None): Option[ZcArbPlan] = {
    if (!ZcRules.auctionOpen(v) || v.auction(3) < 1L) return None
    val currency = ZcRules.vaultCurrency(v)
    val market = ZcMarket.of(currency).getOrElse(return None)
    val before = ZcRules.currencyHeld(v)
    val excess = ZcRules.excessAuction(v)
    val (after, price) = if (excess) {
      if (BigInt(height) >= BigInt(v.auction(6)) + BigInt(v.auction(3))) return None
      val p = ZcRules.excessPrice(v, height).getOrElse(return None)
      if (p <= 0L) return None
      (Try(Math.addExact(before, p)).getOrElse(return None), p)
    } else {
      val target = ZcRules.lotTarget(v, height).getOrElse(return None)
      val aft = math.max(target, before)
      (aft, aft - before)
    }
    if ((currency.isEmpty && after < MinBox) || (currency.isDefined && after <= 0L)) return None

    val threshold = ZcRules.threshold(v)
    val lotTokens = v.box.assets.drop(1).filter { t =>
      !currency.contains(t.tokenId) && (!excess || t.amount < threshold)
    }
    val keepsErg = ZcRules.saleKeepsErg(v)
    if (currency.isDefined && !keepsErg && v.box.value < MinBox) return None
    val lotErg = if (currency.isEmpty || keepsErg) 0L else v.box.value - MinBox
    if (lotTokens.isEmpty && lotErg <= 0L) return None

    currency match {
      case None =>
        if (price > maxErgIn || maxLegs < 1) None
        else {
          val valn = ZcCollateralPricing.evaluateBasket(0L, lotTokens, pools, pricer,
            math.min(ZcCollateralPricing.MaxLiquidationLegs, maxLegs - 1), minLegProceeds, poolIdx)
          val net = valn.totalErgOut - price - valn.sweepErgCost
          if (net <= 0L || Try(Math.addExact(price, valn.sweepErgCost)).getOrElse(Long.MaxValue) > maxErgIn) None
          else Some(ZcArbPlan(ZcVaultTarget(v, market, price, after), Vector.empty, valn, price, net, valn.poolsAfter))
        }

      case Some(currencyId) =>
        mostOf(acquisitions(currencyId, price, pools, poolIdx, maxLegs - 1).flatMap { case (acq, afterAcq, afterIdx) =>
          val acqCost = acq.headOption.fold(0L)(_.amountIn)
          val baseLegs = 1 + acq.size
          if (acqCost > maxErgIn || maxLegs < baseLegs) None
          else {
            val valn = ZcCollateralPricing.evaluateBasket(lotErg, lotTokens, afterAcq, pricer,
              math.min(ZcCollateralPricing.MaxLiquidationLegs, maxLegs - baseLegs), minLegProceeds, afterIdx)
            // On saleKeepsErg (or MinBox-value) vaults, sweeping unpriced tokens draws MinBox from carry in addition to acqCost.
            val afterPurchaseDraw = Try(Math.addExact(acqCost, valn.sweepErgCost - lotErg)).getOrElse(Long.MaxValue)
            val peakErg = math.max(acqCost, afterPurchaseDraw)
            val net = valn.totalErgOut - acqCost - valn.sweepErgCost
            if (net <= 0L || peakErg > maxErgIn) None
            else Some(ZcArbPlan(ZcVaultTarget(v, market, price, after), acq, valn, acqCost, net, valn.poolsAfter))
          }
        })
    }
  }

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
      if (!full && units < ZcRules.minFill(ask)) return None
      val priceBig = ZcRules.fixedPrice(ask, units)
      if (priceBig <= 0 || !priceBig.isValidLong) return None
      val rawPrice = priceBig.toLong
      val recoveredAskErg = if (full) ask.box.value else 0L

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
    if (ask.token.amount > minF && !deadline.exists(_.isOverdue())) {
      def affordable(u: Long): Boolean = {
        val pBig = ZcRules.fixedPrice(ask, u)
        if (pBig <= 0 || !pBig.isValidLong) false
        else ask.market.tokenId match {
          case None => math.max(pBig.toLong, MinBox) <= maxErgIn
          case Some(currencyId) =>
            maxLegs >= 3 && acquire(currencyId, pBig.toLong).exists { case (acq, _, _) =>
              acq.head.amountIn <= maxErgIn && Try(Math.addExact(acq.head.amountIn, MinBox)).getOrElse(Long.MaxValue) <= maxErgIn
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
                valn.totalErgOut - paidErg - valn.sweepErgCost
              case Some(currencyId) =>
                acquire(currencyId, rawPrice).fold(Long.MinValue) { case (acq, afterAcq, afterIdx) =>
                  val valn = ZcCollateralPricing.evaluateBasket(0L, Seq(NodeAsset(tokenId, u)), afterAcq, pricer,
                    math.min(2, maxLegs - 1 - acq.size), 0L, afterIdx)
                  valn.totalErgOut - (acq.head.amountIn + MinBox) - valn.sweepErgCost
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
   * Signs the entire atomic transaction chain for `plan` starting from `stake`:
   * 1. The swaps that buy the token owed (`ERG -> SigUSD`), if any
   * 2. ZC purchase (`LotAuction`, `DutchAuctionVault` or `SaleOrder`), sweeping any unpriced tokens to `wallet.contract`
   * 3. Each AMM liquidation swap (`Token -> ERG`, or 2-hop `Token -> Mid -> ERG`), the final leg returning the exact
   *    `stake` box (zero tokens, `stake.value` ERG) and emitting `profit >= minProfit` to `profitTo`.
   *
   * Strictly verifies the final signed outputs (`stake` intact and `profit >= minProfit`) before returning.
   */
  def sign(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan,
           poolBoxOf: String => InputUTXO, stake: InputUTXO, blockHeight: Int,
           profitTo: Contract, minProfit: Long): Try[(Vector[SignedTransaction], Vector[(String, InputUTXO, String)], InputUTXO, InputUTXO)] = Try {
    var carry = stake
    val legs = Vector.newBuilder[SignedTransaction]
    val movedPools = Vector.newBuilder[(String, InputUTXO, String)]
    var localPools = Map.empty[String, InputUTXO]
    def curPoolBox(nft: String): InputUTXO = localPools.getOrElse(nft, poolBoxOf(nft))
    val allSwaps = plan.valuation.liquidations.flatMap(_.swaps)

    // 1. The token owed, bought in one leg or two
    plan.acquireSwaps.foreach { planned =>
      val poolBox = curPoolBox(planned.pool.nft)
      val swap = planned.pool.withBox(poolBox.id.toString).swapFor(planned.amountOut, planned.xIn)
        .filter(_.amountIn == planned.amountIn)
        .getOrElse(throw new IllegalStateException(s"pool ${planned.pool.nft} no longer sells its token as priced"))
      val tx = ArbLeg.build(ctx, wallet, swap, poolBox, Seq(carry), stake.contract, blockHeight)
      val id = CandidateTx.txId(tx)
      val succ = InputUTXO(tx.getOutputsToSpend.get(0))
      ArbPool.keys(swap.after).foreach(k => localPools += k -> succ)
      movedPools += ((planned.pool.nft, succ, id))
      carry = InputUTXO(tx.getOutputsToSpend.get(1))
      legs += tx
    }

    // 2. ZC purchase leg (if no liquidation swaps follow, this leg ALSO splits off the profit!)
    val isFinalOnPurchase = allSwaps.isEmpty
    val zcInput = SigmaFiBoxes.input(plan.target.box, ctx)
      .filter(_.id.toString == plan.target.boxId)
      .getOrElse(throw new IllegalStateException(s"ZC target box ${plan.target.boxId} does not read back"))
    val (purchaseTx, nextCarry, directProfit, actualProfit) = buildPurchaseLeg(ctx, wallet, plan, zcInput, carry, stake,
      blockHeight, profitTo, isFinalOnPurchase, minProfit)
    legs += purchaseTx
    carry = nextCarry

    // 3. AMM liquidation legs (selling each priced token into ERG)
    var profitBox = directProfit
    allSwaps.zipWithIndex.foreach { case (planned, i) =>
      val last = i == allSwaps.size - 1
      val poolBox = curPoolBox(planned.pool.nft)
      val swap = planned.pool.withBox(poolBox.id.toString).swap(planned.amountIn, planned.xIn)
        .filter(_.amountOut == planned.amountOut)
        .getOrElse(throw new IllegalStateException(s"pool ${planned.pool.nft} no longer liquidates token as priced"))
      val tx = ArbLeg.build(ctx, wallet, swap, poolBox, Seq(carry), stake.contract, blockHeight,
        profit = if (last) Some(profitTo -> actualProfit) else None)
      val id = CandidateTx.txId(tx)
      val succ = InputUTXO(tx.getOutputsToSpend.get(0))
      ArbPool.keys(swap.after).foreach(k => localPools += k -> succ)
      movedPools += ((planned.pool.nft, succ, id))
      carry = InputUTXO(tx.getOutputsToSpend.get(1))
      if (last) profitBox = Some(InputUTXO(tx.getOutputsToSpend.get(2)))
      legs += tx
    }

    // 4. Hard post-signing profit & stake-preservation invariant (NEVER bypassed!)
    val profit = profitBox.getOrElse(throw new IllegalStateException("ZC arb produced no profit output"))
    require(carry.value == stake.value && carry.tokens.isEmpty &&
      carry.contract.ergoTreeHex == stake.contract.ergoTreeHex,
      s"ZC arb returned ${carry.value} nanoERG and ${carry.tokens.size} token(s) where stake was ${stake.value}")
    require(profit.value >= minProfit && profit.tokens.isEmpty &&
      profit.contract.ergoTreeHex == profitTo.ergoTreeHex,
      s"ZC arb profit ${profit.value} is below floor $minProfit")

    (legs.result(), movedPools.result(), carry, profit)
  }

  /** The box of `target` as its purchase spends it, and the outputs that purchase requires, from output `at` on. */
  private[zc] def purchase(ctx: BlockchainContext, target: ZcArbTarget, in: InputUTXO, at: Int): (InputUTXO, Seq[UTXO]) = target match {
    case ZcLotTarget(lot, seller, price) =>
      val tag = Seq(bytes(lot.boxId))
      (in.withCtxVar(0.toByte, int(at)), Seq(lot.market.tokenId match {
        case None => UTXO(seller, Math.addExact(lot.box.value, price), Seq.empty, tag)
        case Some(id) => UTXO(seller, MinBox, Seq(token(id, price)), tag)
      }))
    case ZcVaultTarget(v, _, _, after) =>
      (in.withCtxVar(0.toByte, int(at)), Seq(ZcUserTransactions.soldVault(ctx, v, in, after)))
    case ZcSaleOrderTarget(ask, seller, units, price) =>
      val tag = Seq(bytes(ask.boxId), long(units))
      val payout = ask.market.tokenId match {
        case None => UTXO(seller, math.max(price, MinBox), Seq.empty, tag)
        case Some(id) => UTXO(seller, MinBox, Seq(token(id, price)), tag)
      }
      val left = ask.token.amount - units
      val rest = if (left <= 0L) None
        else Some(UTXO(ask.script.contract, ask.box.value, Seq(token(ask.token.tokenId, left)), in.registers)
          .withRegNum(6, bytes(ask.boxId)))
      (rest.foldLeft(in.withCtxVar(0.toByte, int(at)))((b, _) => b.withCtxVar(1.toByte, int(at + 1))), payout +: rest.toSeq)
    case t: ZcBondTarget => ZcUserTransactions.collateralPurchase(ctx, t.bond, in, t.sale, t.borrower, at)
    case t: ZcSlotTarget => t.purchase(ctx, in, at)
  }

  /** Builds and signs the ZC purchase transaction spending `[zcInput, carry]`. */
  private def buildPurchaseLeg(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan, zcInput: InputUTXO,
                               carry: InputUTXO, stake: InputUTXO, blockHeight: Int, profitTo: Contract,
                               emitProfitNow: Boolean, minProfit: Long): (SignedTransaction, InputUTXO, Option[InputUTXO], Long) = {
    val (spentZc, protoOutputs) = purchase(ctx, plan.target, zcInput, 0)

    val inputs = Seq(spentZc, carry)
    val height = math.max(blockHeight, TxBuilder.newestInput(inputs))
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
    val sweepErg = sweepOut.fold(0L)(_.value)
    val actualProfit = Math.addExact(plan.netProfit, plan.valuation.sweepErgCost - sweepErg)
    require(actualProfit >= minProfit,
      s"ZC arb profit $actualProfit after exact sweep box sizing ($sweepErg) is below floor $minProfit")
    val splitProfit = if (emitProfitNow) actualProfit else 0L
    val carryErg = inErg - protoErg - sweepErg - splitProfit
    require(carryErg >= ArbLeg.MinCarryValue,
      s"ZC purchase carry holds $carryErg nanoERG, under floor ${ArbLeg.MinCarryValue}")

    val carryIndex = protoOutputs.size + (if (sweepOut.isDefined) 1 else 0)
    val carryOut = UTXO(stake.contract, carryErg, carryTokens).setCreationHeight(height)
    val profitOut = if (!emitProfitNow) None else Some(UTXO(profitTo, splitProfit).setCreationHeight(height))
    val allOutputs = protoOutputs.map(_.setCreationHeight(height)) ++ sweepOut.toSeq ++ Seq(carryOut) ++ profitOut.toSeq

    val unsigned = TxBuilder(ctx)
      .setInputs(inputs: _*)
      .setOutputs(allOutputs: _*)
      .setPreHeader(ctx.createPreHeader().height(blockHeight).build())
      .buildTx(0L, wallet.p2pk)
    val signed = Batcher.withNodeMinimums(ctx, wallet.sign(unsigned))
    val signedCarry = InputUTXO(signed.getOutputsToSpend.get(carryIndex))
    val signedProfit = profitOut.map(_ => InputUTXO(signed.getOutputsToSpend.get(carryIndex + 1)))
    (signed, signedCarry, signedProfit, actualProfit)
  }

  /**
   * Builds up to `maxBundles` confirmed-profit ZC collateral arb bundles on `stake`, returning the bundles plus the
   * updated `carry`, `carryCreatedBy`, `states` and `places` so DEX cycles continue seamlessly on the same stake!
   */
  def buildAll(ctx: BlockchainContext, wallet: NodeWallet, book: ZcBook, resolver: ZcResolver, basis: ArbBasis,
               initialStates: Map[String, ArbPool], initialPlaces: Map[String, (Either[NodeBox, InputUTXO], Option[String])],
               initialCarry: InputUTXO, initialCarryParent: Option[String],
               stake: InputUTXO, blockHeight: Int, slots: Int, maxBundles: Int, maxErgIn: Long, minProfit: Long,
               minLegProceeds: Long, profitTo: Contract, selectUntil: Deadline, buildUntil: Deadline,
               reserve: String => Boolean, refused: Set[String], onRefuse: String => Unit,
               pricer: ZcAssetPricer = ZcAssetPricer.Default)
  : (Vector[CandidateBundle], InputUTXO, Option[String], Map[String, ArbPool], Map[String, (Either[NodeBox, InputUTXO], Option[String])]) = {
    val readBudget = new ZcBudget(MaxResolverReads)
    val resolveScript: ZcRecord => Option[Contract] =
      r => resolver.script(r, pending = false, readBudget).flatMap(contractOf)
    // Also inspect newly created ZC boxes in `basis.created` (e.g., a DutchAuctionVault just pulled by ZcBatcher!).
    val createdZc: Vector[(String, ZcRecord)] = basis.created.flatMap(c => ZcBoxes.read(c.box).map(c.txId -> _))

    var states = initialStates
    var places = initialPlaces
    var carry = initialCarry
    var carryParent = initialCarryParent
    var spentZc = basis.spent ++ refused
    var bundles = Vector.empty[CandidateBundle]
    var usedSlots = 0
    var unbuildable = 0
    var stopped = false
    // Bound ZC arb to half the remaining selection window so a spam wave never starves DEX cycles.
    val zcDeadline = Deadline.now + (selectUntil.timeLeft / 2).max(Duration.Zero)

    def poolInput(nft: String): InputUTXO = places(nft)._1.fold(box => {
      val in = SigmaFiBoxes.input(box, ctx).getOrElse(throw new IllegalStateException(s"pool box ${box.boxId} invalid"))
      require(in.id.toString == box.boxId, s"pool box ${box.boxId} reads back as ${in.id}")
      in
    }, identity)

    val planDeadline = if (zcDeadline < buildUntil) zcDeadline else buildUntil

    while (!stopped && bundles.size < maxBundles && usedSlots < slots && unbuildable < MaxUnbuildablePerBuild &&
      !planDeadline.isOverdue()) {
      bestPlan(book, createdZc, states, resolveScript, blockHeight, maxErgIn, minProfit, slots - usedSlots,
        minLegProceeds, spentZc, pricer, deadline = Some(planDeadline)) match {
        case None => stopped = true
        case Some((plan, zcParent)) =>
          if (buildUntil.isOverdue()) {
            stopped = true
          } else sign(ctx, wallet, plan, poolInput, carry, blockHeight, profitTo, minProfit) match {
            case Failure(ex) =>
              logger.warn(s"Could not build ZC collateral arb for ${plan.target.boxId} at $blockHeight, skipping: ${ex.getMessage}")
              spentZc += plan.target.boxId
              onRefuse(plan.target.boxId)
              unbuildable += 1
            case Success((legs, movedPools, nextCarry, profitOut)) =>
              if (!reserve(nextCarry.id.toString)) {
                logger.warn(s"${nextCarry.id} could not be noted as the next arb stake; stopping ZC arb for $blockHeight")
                stopped = true
              } else {
                val ids = legs.map(CandidateTx.txId)
                val poolParents = plan.allSwaps.map(_.pool.nft).distinct.flatMap(nft => places.get(nft).flatMap(_._2))
                val parents = (poolParents ++ zcParent ++ carryParent).distinct.filterNot(ids.contains)
                bundles :+= CandidateBundle(legs.map(CandidateTx.signed(_, ArbKind.ZcArb)),
                  parents.map(ChainFromPackage),
                  Seq(CapitalEntry(CapitalOrigin.Arbitrage, profitOut, ids.last)))
                // A box holding several pool states (the bank's two sides) moves them all
                plan.allSwaps.zip(movedPools).foreach { case (s, (_, box, txId)) =>
                  ArbPool.keys(s.after).foreach(k => places += k -> (Right(box) -> Some(txId)))
                  states = ArbPool.moved(states, s.after.withBox(box.id.toString))
                }
                spentZc += plan.target.boxId
                carry = nextCarry
                carryParent = Some(ids.last)
                usedSlots += legs.size
              }
          }
      }
    }
    if (bundles.nonEmpty)
      logger.info(s"Arb offers ${bundles.size} ZC collateral arb bundle(s) for block $blockHeight, " +
        s"${bundles.flatMap(_.capital.map(_.value)).sum} nanoERG profit")

    (bundles, carry, carryParent, states, places)
  }
}
