package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import org.ergoplatform.appkit.BlockchainContext
import org.slf4j.LoggerFactory
import sigmafi.zc.{ZcContracts, ZcKind}
import state.synchronization.CompleteMempool
import transactions.batching.BatchingMempool
import transactions.batching.sigmafi.SigmaFiBoxes
import work.lithos.mutations.{Contract, InputUTXO}

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

/** Where one loan of a series stands, from the state box of its bond. */
sealed trait ZcLoanState
object ZcLoanState {
  final case class Live(bond: ZcBond) extends ZcLoanState
  /** Settled into the bond vault and not collected yet. */
  final case class Settled(settlement: ZcSettlement) extends ZcLoanState
  case object Auction extends ZcLoanState
  case object Cash extends ZcLoanState
  /** Its bond is in none of the places this client reads. */
  case object Unknown extends ZcLoanState

  /** What `slot`'s loan is, given its bond's state box in `book`. */
  def of(book: ZcMarketBook, slot: ZcSeriesSlot): ZcLoanState = slot.asset match {
    case None => if (slot.ready) Cash else Auction
    case Some(asset) => book.bonds.get(asset).map(b => Live(b.record): ZcLoanState)
      .orElse(book.settlements.get(asset).map(s => Settled(s.record))).getOrElse(Unknown)
  }

  /** Whether the loan may have ended in a loss the pool's price does not show until it is swept. */
  def doubtful(s: ZcLoanState): Boolean = s match {
    case Live(_) => false
    case Settled(v) => v.liquidated
    case _ => true
  }

  /** Every slot of `pool` in `book`, with its loan's state. */
  def all(book: ZcMarketBook, pool: ZcSeriesPool): Vector[(ZcSeriesSlot, ZcLoanState)] =
    book.slots.getOrElse(pool.slotToken, Vector.empty).map(_.record)
      .filter(s => s.unitId == pool.unitId && s.marker.amount == 1L).map(s => s -> of(book, s))

  /** Why a deposit into `pool` could pay for a loss now, or None: a loan that ended in a liquidation, or is not to be found. */
  def depositDoubt(pool: ZcSeriesPool, loans: Seq[(ZcSeriesSlot, ZcLoanState)]): Option[String] = {
    val off = loans.count(l => doubtful(l._2)) + math.max(0L, pool.loans - loans.size)
    if (off == 0L) None
    else Some(s"$off of the series' ${pool.loans} loans ended in a liquidation, or cannot be read, and are not swept yet: the price " +
      "still counts them in full, so a deposit now could pay for a loss")
  }

  /** How many live loans hold less collateral than they repay at oracle price `price`, though the pool's price counts them in full. */
  def short(loans: Seq[(ZcSeriesSlot, ZcLoanState)], price: Option[Long]): Int = price.fold(0)(p => loans.count {
    case (_, Live(b)) => ZcRules.cover(ZcBondTerms.of(b), p).exists { case (held, debt) => held < debt }
    case _ => false
  })
}

/**
 * What series pools pay a batcher for, planned and signed for one build. A pool box moves with every operation, so each pool's
 * work is one chain, in the order that helps its holders: collect the loans that ended, fill the orders resting for it, renew
 * it, then lend, and refresh what is old. A pool is worked only once the mint of its units is proven, and lends or takes
 * deposits only on the standard rules.
 */
final class ZcSeriesPlanner(ctx: BlockchainContext, wallet: NodeWallet, book: ZcMarketBook, resolver: ZcResolver, budget: ZcBudget,
                            settings: ZcSeriesPlanner.Settings, build: ZcSeriesPlanner.Build) {

  import ZcLoanState._
  import ZcSeriesMath._
  import ZcSeriesPlanner._
  import build._

  private val h = height.toLong
  /** The last height a transaction built now may run at and still be checked: a broadcast may wait a few blocks. */
  private val last = if (minerFee == 0L) h else h + ZcPricing.QuoteBlocks
  /** How far ahead a deposit is quoted: this miner's block runs at its own height. */
  private val quote = if (minerFee == 0L) h else h + QuoteAhead
  /** The height the pricing rules quote from, whose next block is where the transaction lands. */
  private val ruleHeight = if (minerFee == 0L) h - 1L else h

  private var built = 0
  /** Signed transactions the build had no room for. [[MaxUnplaced]] of them end the plan, as each took time to sign. */
  private var unplaced = 0
  /** The sizes of the loans among them. Room only shrinks, so no loan at least as large fits later in this plan. */
  private var tooLarge = List.empty[Bulk]
  private def going: Boolean = built < settings.maxTxs && unplaced < MaxUnplaced && canContinue()

  private def input(r: ZcRecord): Option[InputUTXO] = made.get(r.boxId).map(_._1)
    .orElse(SigmaFiBoxes.input(r.box, ctx).filter(_.id.toString == r.boxId))
  private def script(r: ZcRecord): Option[Contract] = resolver.script(r, pending = false, budget).flatMap(SigmaFiBoxes.parse).map(Contract(_))

  /** Boxes this plan made that later work spends, with the transaction each came from. */
  private val made = mutable.HashMap.empty[String, (InputUTXO, String)]

  /** The height work on `ids` was first open to anyone, for boxes the book holds. */
  private def since(ids: String*): Long = ids.flatMap(id => book.view.book.entry(id)).map(_.height.toLong).foldLeft(0L)(math.max)

  private def free(r: ZcRecord): Boolean = !claimed(r.boxId)

  /**
   * Signs `spend` and records it, noting its outputs `kept` for the work that builds on them. `blame` are the boxes left out
   * for a while when it cannot be signed.
   */
  private def attempt(kind: String, blame: => Set[String], least: Long = minAct)(spend: => ZcUserTransactions.ZcSpend): Option[ZcBatchTx] =
    if (!going) None
    else Try {
      val s = spend
      val pays = ZcSeriesTransactions.reward(s)
      if (pays < least) None else Some(s -> ZcBatchTransactions.signSeries(ctx, wallet, s, feeTo, minerFee, height, kind))
    } match {
      case Success(None) => None
      case Success(Some((s, tx))) =>
        val parents = (s.inputs ++ s.dataInputs).flatMap(i => made.get(i.id.toString)).map(_._2).distinct
        if (!record(tx, parents)) { unplaced += 1; None }
        else {
          built += 1
          s.outputs.indices.foreach { i =>
            val out = tx.signed.getOutputsToSpend.get(i)
            made += out.getId.toString -> (InputUTXO(out) -> tx.txId)
          }
          Some(tx)
        }
      case Failure(ex) =>
        if (!ex.isInstanceOf[ZcBatchTransactions.UnpayableOutput]) onFailure()
        fail(blame)
        logger.warn(s"Could not build $kind for ${blame.mkString(",")} at $height: ${ex.getMessage}")
        None
    }

  /** Output `i` of `tx`, read as the ZC box it is. */
  private def output(tx: ZcBatchTx, i: Int): Option[ZcRecord] =
    ZcBoxes.read(ZcBatchTransactions.nodeBoxOf(tx.signed.getOutputsToSpend.get(i), tx.txId, i))

  def run(): Unit = {
    mints()
    refunds()
    book.pools.values.map(_.record).filter(worked).toVector.sortBy(p => (-rank(p), p.unitId)).take(settings.maxTracked)
      .foreach(p => if (going) new Pool(p).run())
  }

  /** Pools go by what they are worth in nanoERG, so that those made to crowd out others need as much capital. */
  private def rank(p: ZcSeriesPool): BigInt = {
    val raw = BigInt(p.cash) + p.face
    if (p.market.tokenId.isEmpty) raw else raw * book.oracle.fold(0L)(_.price) / 100
  }

  private def worked(p: ZcSeriesPool): Boolean = free(p) && !leftAlone(p.boxId) &&
    ZcPricing.underRentAge(p.box.creationHeight.toLong, last) && ZcSeries.originRefusal(p, resolver.origin(p.unitId, budget)).isEmpty

  /** The first [[MaxRequests]] of `rs` whose party's script is found, so boxes that disclose none keep no place from the rest. */
  private def disclosed[A <: ZcRecord](rs: Vector[A]): Iterator[(A, Contract)] =
    rs.iterator.filterNot(resolver.knownDisclosed(_).contains(false)).takeWhile(_ => going).flatMap(r => script(r).map(r -> _)).take(MaxRequests)

  private def mints(): Unit = disclosed(book.seriesRequests.map(_.record).filter(r => free(r) && r.mintFee >= minAct &&
    waitCleared(since(r.boxId)) && ZcPricing.underRentAge(r.box.creationHeight.toLong, last) && mintRefusal(r, h).isEmpty &&
    mintRefusal(r, last).isEmpty).sortBy(r => (-r.mintFee, r.boxId))).foreach { case (r, creator) =>
      input(r).foreach(in => attempt(ZcBatchTransactions.KindSeriesMint, Set(r.boxId))(ZcSeriesTransactions.mint(r, in, creator)))
    }

  /** Expired protected deposits. Each refund must sit at its order's own input index, so each goes by itself. */
  private def refunds(): Unit = disclosed(book.protectedOrders.map(_.record).filter(o => free(o) && h >= o.expiry && o.refundFee >= minAct &&
    o.refundFee <= o.box.value - ZcBoxes.MinBox && waitCleared(o.expiry)).sortBy(o => (-o.refundFee, o.boxId))).foreach { case (o, owner) =>
      input(o).foreach(in => attempt(ZcBatchTransactions.KindSeriesRefund, Set(o.boxId))(ZcSeriesTransactions.refundProtected(o, in, owner)))
    }

  /** One pool and its loans as this plan's work leaves them. */
  private final class Pool(start: ZcSeriesPool) {
    private var pool = start
    private var loans = ZcLoanState.all(book, start)
    private var over = false
    private val orders = book.seriesOrders.map(_.record).filter(i => i.unitId == start.unitId && i.market == start.market)
      .sortBy(i => (-i.fee, i.boxId))
    private val known = start.rules == ZcSeries.standardRules(start.market)

    private def in: InputUTXO = input(pool).getOrElse(throw new IllegalStateException(s"pool box ${pool.boxId} does not read back"))

    /** Runs one pool operation and moves on to its successor at output `at`. */
    private def move(kind: String, at: => Int, blame: => Set[String] = Set(pool.boxId))(spend: => ZcUserTransactions.ZcSpend): Boolean =
      !over && attempt(kind, blame)(spend).exists { tx =>
        output(tx, at) match {
          case Some(next: ZcSeriesPool) => pool = next
          case _ => over = true
        }
        true
      }

    def run(): Unit = {
      collect()
      sweep()
      fill()
      if (renew()) { renew(); fill() }
      lend()
      refresh()
    }

    // ─── loans that ended ──────────────────────────────────────────────────

    private def replace(slot: ZcSeriesSlot, tx: ZcBatchTx): Unit = output(tx, 0) match {
      case Some(next: ZcSeriesSlot) => loans = loans.map(l => if (l._1.boxId == slot.boxId) next -> ZcLoanState.of(book, next) else l)
      case _ => loans = loans.filterNot(_._1.boxId == slot.boxId)
    }

    /** Pulls every liquidated loan into its slot, once its own sale is over or its price is down to the debt, and clears lots nobody bought. */
    private def collect(): Unit = {
      loans.foreach {
        case (s, Settled(v)) if v.liquidated && v.collectable(h) && free(s) && free(v) && s.pullFee >= minAct &&
          waitCleared(math.max(since(s.boxId, v.boxId), v.collectableFrom.getOrElse(0L))) &&
          ZcPricing.underRentAge(s.box.creationHeight.toLong, last) && (knownSettlement(s) || !isCash(s.market, v.box.value, v.proceeds) ||
          h - v.box.creationHeight > LastResortBlocks) =>
          for (a <- input(s); b <- input(v)) attempt(ZcBatchTransactions.KindSeriesPull, Set(s.boxId))(
            ZcSeriesTransactions.pull(s, a, v, b, script(s), height)).foreach(replace(s, _))
        case _ => ()
      }
      // A lot of nothing but ERG or cash is free in the end. Taking it can pay nothing, so only this miner's own block carries
      // that, and its sweep then pays: left alone it would hold up the pool's renewal. A lot with tokens needs a box for them.
      loans.foreach {
        case (s, Auction) if free(s) && lot(s).isEmpty =>
          for (part <- ZcPartSale.of(s).flatMap(_.last(h)) if part.pay == 0L; a <- input(s))
            attempt(ZcBatchTransactions.KindSeriesClear, Set(s.boxId), least = if (minerFee == 0L) 0L else minAct)(
              ZcPartTransactions.spend(ctx, part, a, script(s), height)).foreach(replace(s, _))
        case _ => ()
      }
    }

    private def finished(l: (ZcSeriesSlot, ZcLoanState)): Option[ZcFinishedLoan] = l match {
      case (s, _) if !free(s) || !ZcPricing.underRentAge(s.box.creationHeight.toLong, last) => None
      case (s, Cash) if waitCleared(since(s.boxId)) => input(s).map(ZcFinishedLoan(s, _, None))
      case (s, Settled(v)) if !v.liquidated && free(v) && v.proceeds.map(_.tokenId) == s.market.tokenId.toSeq &&
        waitCleared(since(s.boxId, v.boxId)) => for (a <- input(s); b <- input(v)) yield ZcFinishedLoan(s, a, Some(v -> b))
      case _ => None
    }

    private def sweep(): Unit = {
      /** Sweeps `batch`, or the halves of one that fails, so a slot that cannot be swept keeps no other from it. */
      def go(batch: Vector[ZcFinishedLoan]): Unit = if (batch.nonEmpty && going && !over) {
        val ids = batch.map(_.slot.boxId).toSet
        val before = pool.boxId
        var refused = false
        move(ZcBatchTransactions.KindSeriesSweep, 0, blame = { refused = true; if (batch.size == 1) ids else Set.empty })(
          ZcSeriesTransactions.sweep(pool, in, batch))
        if (pool.boxId != before) loans = loans.filterNot(l => ids(l._1.boxId))
        else if (refused && batch.size > 1) { val (a, b) = batch.splitAt(batch.size / 2); go(a); go(b) }
      }
      loans.flatMap(finished(_)).grouped(BatchLimit).foreach(go)
    }

    // ─── resting orders ────────────────────────────────────────────────────

    /** Whether no loan may hide a loss, one whose bond this block takes or whose collateral is worth less than it repays included. */
    private def clean: Boolean = ZcLoanState.depositDoubt(pool, loans).isEmpty &&
      ZcLoanState.short(loans, book.currentOracle.map(_.price)) == 0 && loans.forall {
      case (_, Live(b)) => free(b)
      case _ => true
    }

    /**
     * Whether `i` pays its owner what they ask now, by its numbers alone. An order is ranked by a fee it pays only once filled,
     * so one that asks the impossible costs this check and never takes a place from one that can be filled.
     */
    private def payable(i: ZcSeriesIntent): Boolean = exact(
      if (i.deposit) unitsFor(pool, i.amount, quote).exists(_ >= i.minimum)
      else { val (nano, tokens) = payout(pool, i.amount); (if (pool.market.tokenId.isEmpty) nano else tokens) >= i.minimum }).contains(true)

    private def ready(i: ZcSeriesIntent, waits: Boolean): Option[(ZcSeriesFill, InputUTXO)] =
      if (!free(i) || resolver.passedOver(i) || (waits && !waitCleared(math.max(since(i.boxId), if (i.deposit) 0L else pool.terms.maturity))) ||
        ZcSeriesTransactions.fillRefusal(pool, i, h, last).isDefined || (i.deposit && !known) || !payable(i)) None
      else for {
        owner <- script(i)
        a <- input(i)
        f <- exact(ZcSeriesTransactions.fillOf(ctx, pool, i, owner, h, last, quote)).flatMap(_.toOption)
      } yield f -> a

    /** The best-paying orders of one kind that fill together now. */
    private def batch(waits: Boolean, limit: Int): Vector[(ZcSeriesFill, InputUTXO)] = {
      val deposits = h < pool.terms.maturity
      var units = 0L
      val picked = Vector.newBuilder[(ZcSeriesFill, InputUTXO)]
      var n = 0
      if (!deposits || clean) orders.iterator.filter(_.deposit == deposits).takeWhile(_ => n < limit && going).foreach { i =>
        ready(i, waits).foreach { case (f, a) =>
          // Someone must stay to own the loans not swept yet, and a pool never has more than its most units out
          val fits = if (deposits) f.units <= ZcSeries.MaxUnits - pool.supply - units
            else pool.empty || BigInt(units) + f.units < pool.supply
          if (fits) { units += f.units; n += 1; picked += f -> a }
        }
      }
      picked.result()
    }

    private def fill(): Unit = {
      var more = true
      while (more && going && !over) {
        val fills = batch(waits = true, BatchLimit)
        more = fills.nonEmpty && fillAll(fills)
      }
    }

    /** Fills `fills` in one transaction, or one at a time when that fails, leaving out those that fail alone. */
    private def fillAll(fills: Vector[(ZcSeriesFill, InputUTXO)]): Boolean = {
      val ids = fills.map(_._1.intent.boxId)
      val closes = !fills.head._1.intent.deposit && pool.empty && fills.map(_._1.units).sum == pool.supply
      var refused = false
      def one(f: Vector[(ZcSeriesFill, InputUTXO)], blame: => Set[String]): Boolean =
        if (closes && f.size == fills.size) {
          val ended = attempt(ZcBatchTransactions.KindSeriesFill, blame)(ZcSeriesTransactions.fillOrders(pool, in, f, quote)).isDefined
          if (ended) over = true
          ended
        } else move(ZcBatchTransactions.KindSeriesFill, f.size, blame)(ZcSeriesTransactions.fillOrders(pool, in, f, quote))
      if (one(fills, { refused = true; if (ids.size == 1) ids.toSet else Set.empty })) true
      else if (!refused || ids.size == 1) refused
      else ids.count { id =>
        // Each is priced again on the pool the one before it left
        orders.find(_.boxId == id).flatMap(ready(_, waits = true)).exists(f => fillAll(Vector(f)))
      } > 0
    }

    // ─── cycles ────────────────────────────────────────────────────────────

    /**
     * Opens the withdrawal window or starts the next cycle, once due. The contract cannot see resting redemptions, so no cycle
     * starts past one that can be filled, or one whose owner's script was not looked up yet.
     */
    private def renew(): Boolean = {
      def waiting: Boolean = orders.exists(i => !i.deposit && free(i) && ZcSeriesTransactions.fillRefusal(pool, i, h, last).isEmpty &&
        (resolver.knownDisclosed(i).isEmpty || ready(i, waits = false).isDefined))
      if (over || !going || renewalRefusal(pool, h).isDefined || !waitCleared(math.max(pool.terms.maturity, pool.terms.windowEnd))) false
      else if (pool.terms.windowEnd != 0L && waiting) false
      else move(ZcBatchTransactions.KindSeriesRenew, 0)(ZcSeriesTransactions.renew(pool, in, h, quote - h))
    }

    // ─── lending ───────────────────────────────────────────────────────────

    /** A loan the pool could make now: what it pays over the pool's own minimum, how large it is, and how it is made. */
    private case class Loan(gain: BigInt, id: String, bulk: Bulk, build: () => ZcUserTransactions.ZcSpend, at: Int)

    private def lend(): Unit = for (o <- oracle; oIn <- oracleIn if known && pool.terms.fillFee >= minAct) {
      var more = true
      val tried = mutable.HashSet.empty[String]
      while (more && going && !over && h < pool.terms.maturity) {
        // Every loan moves the rate, so the next is chosen on the pool the last one left
        (fromOrders(o, oIn) ++ fromAsks(o, oIn)).filterNot(l => tried(l.id) || tooLarge.exists(l.bulk.covers)).sortBy(l => (-l.gain, l.id)).headOption match {
          case None => more = false
          case Some(l) =>
            tried += l.id
            val before = unplaced
            move(ZcBatchTransactions.KindSeriesLend, l.at, blame = Set(l.id))(l.build())
            if (unplaced > before) tooLarge ::= l.bulk
        }
      }
    }

    private def gain(face: Long, price: Long, primary: Boolean, rate: Long): BigInt = BigInt(face) - minimumFace(pool, price, h, primary, rate)

    private def fromOrders(o: ZcOracle, oIn: InputUTXO): Vector[Loan] = {
      val m = pool.terms.maturity
      book.orders.iterator.map(_.record).filter(r => r.market == pool.market && free(r) && !resolver.passedOver(r) &&
        waitCleared(math.max(since(r.boxId), pool.terms.lendFrom))).flatMap { r =>
        val chosen = if (ZcRules.window(r)) Some(m) else None
        for {
          at <- ZcRules.orderMaturity(r, h, chosen).toOption if at == m && ZcRules.orderRefusal(r, h, chosen).isEmpty &&
            ZcRules.orderAgeRefusal(Some(r.box.creationHeight), last).isEmpty
          principal <- ZcRules.resolvePrincipal(r, ruleHeight, m).toOption
          order = ZcUserTransactions.resolved(r, principal)
          bond = ZcBondTerms.prospect(order, h, m, principal, pool.terms.reserve)
          if purchaseRefusal(pool, bond, principal, order.principalErg, primary = true, Some(o), h, last).isEmpty
          if ZcRules.guardRefusal(r, bond, Some(o), last - 1L).isEmpty
          borrower <- script(r) if ZcRules.borrowerRefusal(r.market, borrower.propBytes.length).isEmpty
          a <- input(r)
        } yield Loan(gain(order.repayment, principal, primary = true, o.price), r.boxId,
          Bulk(primary = true, r.box.assets.size, borrower.propBytes.length, a.bytes.length),
          () => ZcSeriesTransactions.lendToOrder(pool, in, order, a, borrower, height, o, oIn), 3)
      }.take(MaxLoansWeighed).toVector
    }

    private def fromAsks(o: ZcOracle, oIn: InputUTXO): Vector[Loan] =
      book.asks.iterator.map(_.record).filter(a => a.market == pool.market && a.token.amount == 1L && free(a) && !resolver.passedOver(a) &&
        waitCleared(math.max(since(a.boxId), pool.terms.lendFrom)) && book.bonds.get(a.token.tokenId).exists(b =>
          b.record.maturity == pool.terms.maturity && free(b.record))).flatMap { a =>
        val bond = book.bonds(a.token.tokenId).record
        val terms = ZcBondTerms.of(bond)
        for {
          origin <- resolver.origin(bond.asset, budget)
          if (origin.kind == ZcKind.Order || origin.kind == ZcKind.PricedOrder) && ZcRules.orderAgeRefusal(origin.created, last).isEmpty
          if ZcRules.fillRefusal(a, 1L, last).isEmpty && (!a.priced || a.pricedAsset.contains(bond.asset))
          asked <- ZcRules.askPrice(a, 1L, Some(terms), ruleHeight).toOption
          price = if (pool.market.tokenId.isEmpty) math.max(asked, ZcBoxes.MinBox) else asked
          if purchaseRefusal(pool, terms, price, ZcBoxes.MinBox, primary = false, Some(o), h, last).isEmpty
          if ZcRules.saleGuardRefusal(a, terms, Some(o), last - 1L).isEmpty
          seller <- script(a)
          borrower <- script(bond)
          minted <- resolver.boxBytes(bond.asset, ctx, budget)
          askIn <- input(a)
          bondIn <- input(bond)
        } yield Loan(gain(bond.repayment, price, primary = false, o.price), a.boxId,
          Bulk(primary = false, bond.collateral.size, seller.propBytes.length + borrower.propBytes.length,
            askIn.bytes.length + bondIn.bytes.length + minted.length),
          () => ZcSeriesTransactions.lendToAsk(pool, in, a, askIn, seller, bond, bondIn, price, minted, borrower, height, o, oIn), 2)
      }.take(MaxLoansWeighed).toVector

    // ─── refreshes ─────────────────────────────────────────────────────────

    private def refresh(): Unit = {
      def old(r: ZcRecord): Boolean = ZcBatchTransactions.refreshable(r.box.creationHeight.toLong, h) &&
        waitCleared(r.box.creationHeight.toLong + ZcPricing.RefreshAge + 1L)
      loans.foreach { case (s, _) => if (going && free(s) && old(s)) for (borrower <- script(s); a <- input(s))
        attempt(ZcBatchTransactions.KindSeriesRefresh, Set(s.boxId))(ZcSeriesTransactions.refreshSlot(ctx, s, a, borrower, height)) }
      if (going && !over && old(pool)) move(ZcBatchTransactions.KindSeriesRefresh, 0)(ZcSeriesTransactions.refreshPool(ctx, pool, in, height))
    }
  }
}

object ZcSeriesPlanner {

  private val logger = LoggerFactory.getLogger("ZcSeriesPlanner")

  /** Mint requests and protected refunds one build looks at, best paying first. */
  final val MaxRequests = 16
  /** Most scripts one warm pass looks up for series work. */
  final val MaxWarmed = 200
  /** Most mempool transactions followed from one pool box. */
  final val MaxFollowed = 64
  /** Signed transactions that did not fit, after which a plan stops. */
  final val MaxUnplaced = 16

  /** What the size of a loan's transaction grows with: its collateral tokens, the scripts it pays, and the boxes it is made from. */
  private final case class Bulk(primary: Boolean, tokens: Int, scripts: Int, boxes: Int) {
    /** Whether this is at least as large as `o` in every part. */
    def covers(o: Bulk): Boolean = primary == o.primary && tokens >= o.tokens && scripts >= o.scripts && boxes >= o.boxes
  }

  /** Loans weighed against each other each time a pool lends. */
  final val MaxLoansWeighed = 200

  /** @param maxTxs most transactions one build spends on series, @param maxTracked most pools it works, the largest first */
  final case class Settings(maxTxs: Int, maxTracked: Int)

  /**
   * The build a plan is part of.
   *
   * @param height        the height it signs at: the block's own for a candidate, the tip for a broadcast
   * @param minerFee      0 for this miner's own block
   * @param minAct        the least an operation must pay
   * @param oracle        the oracle a loan reads, with its box, when it can be read
   * @param claimed       whether other work of the build takes a box, or it is left out
   * @param leftAlone     whether a pool box is not to be moved: a broadcast already reads it, or its owner's transaction does
   * @param waitCleared   whether work open since a height may be sent now
   * @param record        keeps a transaction and its parents, or refuses one that does not fit
   */
  final case class Build(height: Int, minerFee: Long, feeTo: Contract, minAct: Long, oracle: Option[ZcOracle], oracleIn: Option[InputUTXO],
                         claimed: String => Boolean, leftAlone: String => Boolean, waitCleared: Long => Boolean,
                         canContinue: () => Boolean, record: (ZcBatchTx, Seq[String]) => Boolean, onFailure: () => Unit,
                         fail: Set[String] => Unit)

  /**
   * Looks up what series work needs and the tracker did not see: the mints of pools, and the scripts resting orders, mint
   * requests and slots pay.
   */
  def warm(book: ZcMarketBook, resolver: ZcResolver, budget: ZcBudget, settings: Settings): Unit = {
    book.pools.keysIterator.filter(t => resolver.knownOrigin(t).isEmpty && !resolver.unproven(t)).take(settings.maxTracked).foreach(resolver.origin(_, budget))
    val named = book.seriesRequests.iterator.map(_.record) ++ book.seriesOrders.iterator.map(_.record) ++
      book.protectedOrders.iterator.map(_.record) ++ book.slots.valuesIterator.flatten.map(_.record)
    named.filter(r => resolver.knownDisclosed(r).isEmpty).take(MaxWarmed).foreach(resolver.script(_, pending = false, budget))
  }

  /**
   * The pool boxes of `book` that a person is moving themself: a mempool transaction spending one, or one of the pools it
   * leaves, also spends a box no ZC contract holds, as a direct deposit or redemption does. Batchers' own work is anyone's to
   * run and to replace in a block, but replacing this would undo what its owner signed for. A sale of ERG to a pool counts as
   * batchers' work, whatever box pays for it: it is open to anyone, and one replaced costs its sender nothing.
   */
  def movedByHand(book: ZcBook, spenders: BatchingMempool.Spenders, creators: Map[String, CompleteMempool.MempoolTx]): Set[String] = {
    def contracts(boxId: String): Boolean = book.boxes.contains(boxId) ||
      creators.get(boxId).flatMap(_.body.outputs.find(_.boxId == boxId)).exists(b => ZcContracts.classify(b.ergoTree).isDefined)
    book.boxes.valuesIterator.map(_.record).collect { case p: ZcSeriesPool if spenders.contains(p.boxId) => p }.filter { p =>
      var next = List(p)
      var left = MaxFollowed
      var byHand = false
      while (!byHand && next.nonEmpty && left > 0) {
        val moves = next.flatMap(from => spenders.getOrElse(from.boxId, Vector.empty).map { tx =>
          (from, tx, tx.body.outputs.find(_.assets.headOption.exists(_.tokenId == p.unitId)).flatMap(ZcBoxes.read(_))
            .collect { case to: ZcSeriesPool => to })
        }).take(left)
        left -= moves.size
        byHand = moves.exists { case (from, tx, to) =>
          !to.exists(ZcSeriesRefill.sold(from, _)) && tx.body.inputs.exists(in => !contracts(in.boxId)) }
        next = moves.flatMap(_._3)
      }
      byHand
    }.map(_.boxId).toSet
  }
}
