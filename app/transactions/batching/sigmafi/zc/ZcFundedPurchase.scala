package transactions.batching.sigmafi.zc

import configs.ZcCollateralArbConfig
import mutations.NodeWallet
import node.MutationConversions._
import node.model.NodeBox
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.appkit.{BlockchainContext, ErgoType, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import sigma.{Coll, Colls}
import transactions.batching.Batcher
import transactions.batching.arb.{ArbAsset, ArbKind, ArbPool, ArbStage, ArbSwap}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.Deadline
import scala.util.Try

/**
 * Token collateral of a token loan, bought with this wallet's ERG and sold by the next transaction:
 *
 *  1. `[currency pool, ZC box, wallet boxes] -> [pool successor, change, ZC outputs, collateral, tokens kept?, miner fee]`
 *  2. `[collateral pool, collateral] -> [pool successor, wallet, miner fee]`
 *
 * It is for what [[ZcDirectSale]] cannot hold: both pools need input 0 and output 0, so they cannot share a transaction. The
 * first transaction lands whole or not at all. If the second drops, the wallet holds the collateral, bought for less than it
 * sold for, and it is sold at the pools' next price ([[resale]]). The collateral's box records what was spent on it.
 */
object ZcFundedPurchase {

  /** Most purchases passed over in one pass because one transaction could hold them. */
  final val MaxPassedOver = 16

  /** ERG asked of the wallet over what a purchase is expected to spend, for the change and the box sizes. */
  final val Cushion: Long = 10000000L

  private final val ChangeAt = 1
  private final val PaidAt = 2
  private final val Tag = "lithos-zc-collateral".getBytes(UTF_8)

  /** Whether a purchase or its sale may go through `pool`. One that stands beside another is [[ZcDirectSale]]'s. */
  def isVenue(pool: ArbPool): Boolean = ZcDirectSale.isVenue(pool) && !pool.composable

  /** Collateral bought, in a box of this wallet's: `spent` nanoERG in all, `fee` of it to the miner, for the ZC box `source`. */
  final case class Held(box: NodeBox, tokenId: String, amount: Long, spent: Long, fee: Long, source: String)

  private def registers(spent: Long, fee: Long, source: String): Seq[ErgoValue[_]] = Seq(
    ErgoValue.of(Colls.fromArray(Array(spent, fee)), scalaLongType), ErgoValue.of(Colls.fromArray(Hex.decode(source)), scalaByteType),
    ErgoValue.of(Colls.fromArray(Tag), scalaByteType))

  /** The collateral `box` holds when a purchase of this kind made it. */
  def held(box: NodeBox): Option[Held] = Try {
    val rs = box.registerValues
    if (rs.size != 3 || box.assets.size != 1 || rs.head.getType != ErgoType.collType(ErgoType.longType()) ||
      rs.tail.exists(_.getType != ErgoType.collType(ErgoType.byteType()))) None
    else {
      val Seq(spent, fee) = rs.head.getValue.asInstanceOf[Coll[Long]].toArray.toSeq
      val Seq(source, tag) = rs.tail.map(_.getValue.asInstanceOf[Coll[Byte]].toArray)
      if (!java.util.Arrays.equals(tag, Tag) || source.length != 32 || spent <= 0L || fee < 0L || fee > spent) None
      else Some(Held(box, box.assets.head.tokenId, box.assets.head.amount, spent, fee, Hex.toHexString(source)))
    }
  }.toOption.flatten

  /** Whether `net` nanoERG on `spent` is a return `settings` allow, within the most one purchase may spend. */
  def allowed(net: Long, spent: Long, settings: ZcCollateralArbConfig): Boolean =
    spent > 0L && spent <= settings.maxErgIn && net >= settings.minProfitNanoErg &&
      BigInt(net) * 100 >= BigInt(spent) * settings.minReturnPercent

  /** A purchase and its sale: `buy` gets the loan's token for ERG, and `sell` the collateral's ERG. */
  final case class Plan(arb: ZcArbPlan, buy: ArbSwap, sell: ArbSwap) {
    def target: String = arb.target.boxId
    /** What the purchase spends at most, with the box its collateral waits in. */
    def spent(minerFee: Long): Long =
      Seq(arb.ergCost, arb.valuation.sweepErgCost, ZcBoxes.MinBox, minerFee).foldLeft(0L)(Math.addExact)
  }

  private def planned(arb: ZcArbPlan): Option[Plan] = for {
    Vector(buy) <- Some(arb.acquireSwaps) if arb.target.market.tokenId.isDefined && buy.assetIn.isErg && isVenue(buy.pool)
    Vector(sell) <- Some(arb.valuation.liquidations.flatMap(_.swaps))
    if sell.assetOut.isErg && isVenue(sell.pool) && sell.pool.holder != buy.pool.holder &&
      arb.valuation.unpriced.size < ZcDirectSale.MaxSpareTokens
  } yield Plan(arb, buy, sell)

  /**
   * The best purchase on `book` at `height` through `venues` that `settings` allow. One that `all`, every pool there is whether
   * or not it is free now, could pay for in one transaction is passed over: it waits for [[ZcDirectSale]]. What `tried` knows
   * earlier searches priced for nothing is priced last.
   */
  def best(book: ZcBook, venues: Map[String, ArbPool], all: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract],
           height: Int, settings: ZcCollateralArbConfig, minLegProceeds: Long, minerFee: Long, excluded: Set[String],
           deadline: Option[Deadline] = None, tried: ZcTried = new ZcTried): Option[Plan] =
    find(book, venues, resolveScript, height, settings, minLegProceeds, minerFee, excluded, deadline, tried)(id =>
      ZcDirectSale.search(book, Seq.empty, all, resolveScript, height, minerFee, minLegProceeds, book.boxes.keySet.toSet - id, deadline))

  /** As [[best]], `alone` looking for a purchase of one box in one transaction. */
  private[zc] def find(book: ZcBook, venues: Map[String, ArbPool], resolveScript: ZcRecord => Option[Contract], height: Int,
                       settings: ZcCollateralArbConfig, minLegProceeds: Long, minerFee: Long, excluded: Set[String],
                       deadline: Option[Deadline], tried: ZcTried)(alone: String => ZcDirectSale.Search): Option[Plan] = {
    val usable = venues.filter { case (_, p) => isVenue(p) }
    val fees = Math.multiplyExact(2L, minerFee)
    def admit(arb: ZcArbPlan): Boolean = planned(arb).exists(p => allowed(arb.netProfit - fees, p.spent(minerFee), settings))
    def next(skip: Set[String], left: Int): Option[Plan] =
      if (left <= 0) None
      else {
        var worthless = Vector.empty[String]
        val found = ZcCollateralArb.bestPlan(book, Seq.empty, usable, resolveScript, height, settings.maxErgIn,
          math.max(Math.addExact(settings.minProfitNanoErg, fees), ArbStage.MinProfitOutput), slots = 3, minLegProceeds, skip,
          admit = admit, deadline = deadline, order = tried.order(_), priced = (id, paid) => if (!paid) worthless :+= id,
          percent = math.max(settings.minReturnPercent, settings.minProfitPercent), fits = arb => planned(arb).exists(_.spent(minerFee) <= settings.maxErgIn))
        tried.note(worthless)
        found.flatMap(p => planned(p._1)) match {
          case None => None
          case Some(p) => alone(p.target) match {
            case ZcDirectSale.Search(Some(_), _) => next(skip + p.target, left - 1)
            // A look cut short proves nothing
            case ZcDirectSale.Search(None, cut) => Some(p).filterNot(_ => cut || deadline.exists(_.isOverdue()))
          }
        }
      }
    if (settings.maxErgIn <= 0L || usable.size < 2) None else next(excluded, MaxPassedOver)
  }

  /** The first height the purchase of `target`, signed at `height`, would no longer be good at. */
  def until(target: ZcArbTarget, height: Int): Long = target match {
    case ZcLotTarget(lot, _, _) => lot.expiry
    case ZcSaleOrderTarget(ask, _, _, _) => ask.expiry
    case ZcPartTarget(part, _) => part.sale.lastLanding(height.toLong) match {
      case Long.MaxValue => Long.MaxValue
      case last => last + 1L
    }
  }

  /** A signed purchase and the collateral it leaves this wallet. */
  final case class Bought(tx: ZcBatchTx, collateral: Held)

  private def tally(ts: Seq[Token]): Map[String, Long] =
    ts.groupBy(_.id.toString).map { case (id, all) => id -> all.map(_.amount).foldLeft(0L)(Math.addExact) }

  /** Signs `plan`'s purchase against `venue` and `target` as they stand, `funding` paying and getting its own tokens back as change. */
  def sign(ctx: BlockchainContext, wallet: NodeWallet, plan: Plan, venue: InputUTXO, target: InputUTXO, funding: Seq[InputUTXO],
           minerFee: Long, height: Int): Bought = {
    require(funding.nonEmpty, "the purchase needs a wallet box")
    require(target.id.toString == plan.target, s"ZC box ${plan.target} reads back as ${target.id}")
    require(venue.id.toString == plan.buy.pool.boxId, s"swap priced against ${plan.buy.pool.boxId}, not ${venue.id}")
    val (venueIn, venueOut) = plan.buy.pool.placed(venue, plan.buy, 0)
      .getOrElse(throw new IllegalStateException(s"${plan.buy.pool.kind.label} ${plan.buy.pool.nft} cannot stand first"))
    val stamp = math.max(height, TxBuilder.newestInput(Seq(venueIn, target) ++ funding))
    val (targetIn, paid, named) = ZcCollateralArb.purchase(ctx, plan.arb.target, target, PaidAt, stamp)
    val inputs = Seq(venueIn, targetIn) ++ funding

    val (has, uses, own) = (tally(inputs.flatMap(_.tokens)), tally((venueOut +: paid).flatMap(_.tokens)), tally(funding.flatMap(_.tokens)))
    val left = (has.keySet ++ uses.keySet).toVector.sorted.flatMap { id =>
      val n = has.getOrElse(id, 0L) - uses.getOrElse(id, 0L) - own.getOrElse(id, 0L)
      require(n >= 0L, s"the purchase lacks ${-n} of $id")
      if (n > 0L) Some(Token(ErgoId.create(id), n)) else None
    }
    val (sold, kept) = left.partition(t => plan.sell.assetIn == ArbAsset.token(t.id.toString))
    require(sold.map(_.amount) == Seq(plan.sell.amountIn), s"the purchase leaves ${sold.map(_.amount).mkString} to sell, not ${plan.sell.amountIn}")
    require(kept.size < ZcDirectSale.MaxSpareTokens, s"the purchase leaves ${kept.size + 1} tokens, over ${ZcDirectSale.MaxSpareTokens}")
    def sized(ts: Seq[Token], regs: Seq[ErgoValue[_]]): UTXO =
      ZcSizing.sized(ctx, UTXO(wallet.contract, ZcBoxes.MinBox, ts, regs), ZcBoxes.MinBox)
    val rest = if (kept.isEmpty) Seq.empty else Seq(sized(kept, Seq.empty))
    // Sized for the longest amount its register could hold, as its own value is part of that amount
    val waits = sized(sold, registers(Long.MaxValue, minerFee, plan.target)).value
    val out = (Seq(venueOut) ++ paid ++ rest).map(_.value).foldLeft(Math.addExact(waits, minerFee))(Math.addExact)
    val spent = Math.subtractExact(out, Math.addExact(venueIn.value, targetIn.value))
    require(spent > 0L, "the purchase spends nothing of the wallet's")
    val collateral = UTXO(wallet.contract, waits, sold, registers(spent, minerFee, plan.target))
    val change = UTXO(wallet.contract, Math.subtractExact(funding.map(_.value).foldLeft(0L)(Math.addExact), spent),
      own.toVector.sortBy(_._1).map { case (id, n) => Token(ErgoId.create(id), n) }, plan.buy.pool.carryRegisters(plan.buy))
    require(change.value >= ZcSizing.least(ctx, change), s"the wallet's boxes leave ${change.value} nanoERG of change")

    val outputs = ((Seq(venueOut, change) ++ paid :+ collateral) ++ rest).map(_.setCreationHeight(stamp))
    ZcBatchTransactions.payable(ctx, outputs)
    val unsigned = TxBuilder(ctx).setInputs(ZcUserTransactions.disclosedAll(inputs, outputs, named): _*).setDataInputs(plan.buy.pool.dataInputs(ctx): _*).setOutputs(outputs: _*)
      .setPreHeader(ctx.createPreHeader().height(stamp).build()).buildTx(minerFee, wallet.p2pk)
    val signed = Batcher.withNodeMinimums(ctx, wallet.sign(unsigned))
    val made = signed.getOutputsToSpend
    require(made.size == outputs.size + 1, s"the purchase made ${made.size} outputs: no other change is allowed")
    val back = InputUTXO(made.get(ChangeAt))
    require(back.value == change.value && tally(back.tokens) == own && back.contract.ergoTreeHex == wallet.contract.ergoTreeHex,
      s"the change holds ${back.value} nanoERG and ${back.tokens.size} token(s), expected ${change.value} and ${own.size}")
    val tx = ZcBatchTx(signed, ArbKind.ZcDirect, inputs.map(_.id.toString).toSet, None, 0L)
    val at = PaidAt + paid.size
    val box = held(ZcBatchTransactions.nodeBoxOf(made.get(at), tx.txId, at)).filter(h => h.spent == spent && h.amount == plan.sell.amountIn)
      .getOrElse(throw new IllegalStateException("the collateral's box does not read back"))
    Bought(tx, box)
  }

  /** The swap paying most for `h` on `venues`, and the nanoERG it nets over what was spent, below zero for a loss. */
  def resale(h: Held, venues: Map[String, ArbPool], minerFee: Long): Option[(ArbSwap, Long)] =
    ZcAssetPricer.Default.price(h.tokenId, h.amount, venues.filter { case (_, p) => isVenue(p) }, 1, 1L).flatMap { case (sale, _) =>
      sale.swaps.headOption.map(s => s -> (s.amountOut + h.box.value - minerFee - h.spent)) }

  /** Signs the sale of `h` by `swap` on `pool`, all its ERG to this wallet. */
  def signSale(ctx: BlockchainContext, wallet: NodeWallet, h: Held, collateral: InputUTXO, swap: ArbSwap, pool: InputUTXO,
               minerFee: Long, height: Int): ZcBatchTx =
    ZcDirectSale.signResale(ctx, wallet, collateral, Vector(swap), _ => pool, wallet.contract, minerFee, height).head
}
