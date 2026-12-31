package transactions.batching.sigmafi.zc

import lithosdex.v2.LD2CandidateContext
import mutations.NodeWallet
import node.model.{NodeAsset, NodeBox}
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.ergoplatform.sdk.ErgoId
import sigmafi.zc.ZcMarket
import state.synchronization.CompleteMempool
import transactions.batching.{Batcher, BatchingMempool}
import transactions.batching.arb.{ArbAsset, ArbKind, ArbLeg, ArbPool, ArbPoolEntry, ArbPoolKind, ArbStage, ArbSwap}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.concurrent.duration.Deadline

/**
 * ZC collateral bought with what it sells for, in one transaction:
 * `[venues, ZC box] -> [venue successor, gain, other venues' successors, ZC outputs, spare tokens?, miner fee?]`.
 *
 * The venues buy the collateral for the ERG or the token the purchase costs, so no wallet or stake box takes part and nothing but
 * their depth bounds its size. ErgoDEX and LithosDex V1 pools and the SigmaUSD bank all stand at input 0 and output 0, which
 * leaves room for one of them. LithosDex V2 and MewFinance pools name their own place, so any number may stand beside it. A Lithos
 * block refuses a V2 pool's public swap, so only broadcasts use those; MewFinance pools trade in every block. The bank reads its
 * receipt at output 1, which the gain is, and its oracle at data input 0, where V2 pools have theirs, so those two never share a
 * transaction.
 *
 * Defaulted collateral is bought in the part that pays now ([[ZcPartBuyer]]). What is left goes on being sold by the box the purchase made, so
 * the next one, through other pools or at a lower price, builds on that ([[Bought.left]]).
 *
 * What the collateral held beside what paid for it is sold by later transactions, each on the one before ([[resale]]).
 * A purchase that needs two pools which both have to stand first stays with [[ZcCollateralArb]], on the arb stake.
 */
object ZcDirectSale {

  /** Most ERG a purchase may cost: more than there will ever be, as no box of ours pays it. */
  final val AnyCost: Long = 100000000L * Parameters.OneErg

  /** Most tokens left beside one purchase. */
  final val MaxSpareTokens = ZcSizing.MaxCollateralTokens

  /** Most swaps in one purchase. */
  final val MaxSwaps = 4

  /** Most later sales of what one purchase left. */
  final val MaxResales = 6

  /** Most pending transactions followed from a venue's box to its newest one. */
  final val MaxTipDepth = 8

  /** Most purchases one broadcast pass sends. */
  final val MaxPerPass = 4

  /** The output index of the gain. */
  private final val GainAt = 1

  private def anywhere(pool: ArbPool): Boolean = pool.composable
  private def isV2(pool: ArbPool): Boolean = pool.kind == ArbPoolKind.LithosDexV2

  /** Whether `pool` can pay for a purchase. */
  def isVenue(pool: ArbPool): Boolean = pool.kind != ArbPoolKind.ErgoDexCl

  /** Whether `pool` is a constant-product pool that buys its token for ERG at input 0 and output 0 of any transaction. */
  def sellsForErg(pool: ArbPool): Boolean =
    pool.x.isErg && (pool.kind == ArbPoolKind.ErgoDexNative || pool.kind == ArbPoolKind.LithosDexNative)

  /** The swaps that pay for `plan` when one transaction can hold them all, the one that has to stand first ahead. */
  def swapsOf(plan: ZcArbPlan): Option[Vector[ArbSwap]] = {
    val (free, fixed) = plan.allSwaps.partition(s => anywhere(s.pool))
    val swaps = fixed ++ free
    val bank = fixed.exists(_.pool.kind == ArbPoolKind.SigmaUsdBank)
    if (swaps.nonEmpty && swaps.size <= MaxSwaps && fixed.size <= 1 && !(bank && free.exists(s => isV2(s.pool))) && swaps.forall(s => isVenue(s.pool)) &&
      swaps.map(_.pool.holder).distinct.size == swaps.size && plan.valuation.unpriced.size < MaxSpareTokens) Some(swaps)
    else None
  }

  /**
   * The best purchase on `book` at `height` that `venues` pay for whole in one transaction, leaving at least `minGain`, with
   * the package transaction that made its box when `created` lists one. A purchase through pools that stand anywhere has to beat one
   * without. Buying the token owed and selling the collateral both take the route that pays most, which may need two pools that
   * cannot stand together, so each side is also tried on the others alone, and the sale in one swap. Only plans `admit` takes count.
   * With `tried`, what earlier searches priced for nothing is priced last. Defaulted collateral has to earn `percent` on what it costs.
   */
  def best(book: ZcBook, created: Seq[(String, ZcRecord)], venues: Map[String, ArbPool],
           resolveScript: ZcRecord => Option[Contract], height: Int, minGain: Long, minLegProceeds: Long, excluded: Set[String],
           deadline: Option[Deadline] = None, tried: Option[ZcTried] = None, admit: ZcArbPlan => Boolean = _ => true,
           percent: Int = 0): Option[(ZcArbPlan, Option[String])] =
    search(book, created, venues, resolveScript, height, minGain, minLegProceeds, excluded, deadline, tried, admit, percent).best

  /** What a search found, and whether time ran out on any part of it, so that there may be more or better. */
  final case class Search(best: Option[(ZcArbPlan, Option[String])], cut: Boolean)

  /** As [[best]], each set of pools having its share of the time left, so that a slow one leaves the others theirs. */
  def search(book: ZcBook, created: Seq[(String, ZcRecord)], venues: Map[String, ArbPool],
             resolveScript: ZcRecord => Option[Contract], height: Int, minGain: Long, minLegProceeds: Long, excluded: Set[String],
             deadline: Option[Deadline] = None, tried: Option[ZcTried] = None, admit: ZcArbPlan => Boolean = _ => true,
             percent: Int = 0): Search = {
    val usable = venues.filter { case (_, p) => isVenue(p) }
    // A token some pool buys is taken along with a part and sold later, though the pools a purchase goes through may not be those
    lazy val everywhere = ZcPoolIndex.of(usable)
    def traded(id: String): Boolean = everywhere.hasRoute(id) || everywhere.t2tByAsset.contains(ArbAsset.token(id))
    val (free, fixed) = usable.partition { case (_, p) => anywhere(p) }
    // Each with the number `tried` knows it by, which stays the same whatever else is for sale
    val beside = if (free.isEmpty) Seq.empty else Seq(free -> 1, usable -> 2) ++ currencies(book, created, height.toLong).flatMap { id =>
      val (buys, sells) = fixed.partition { case (_, p) => p.x.isErg && p.y == ArbAsset.token(id) }
      val at = 3 + 3 * ZcMarket.all.indexWhere(_.tokenId.contains(id))
      Seq((free ++ buys) -> at, (free ++ sells) -> (at + 1), (free ++ sells.filter(_._2.x.isErg)) -> (at + 2))
    }
    // Sets of the same pools are one
    val sets = ((fixed, 1, 0) +: beside.map { case (pools, at) => (pools, MaxSwaps, at) }).foldLeft(Vector.empty[(Map[String, ArbPool], Int, Int)])((all, next) =>
      if (next._1.isEmpty || all.exists(s => s._2 == next._2 && s._1.keySet == next._1.keySet)) all else all :+ next)
    var cut = deadline.exists(_.isOverdue())
    val plans = sets.zipWithIndex.flatMap { case ((pools, swaps, set), i) =>
      var worthless = Vector.empty[String]
      val until = deadline.map(d => Deadline.now + d.timeLeft / math.min(sets.size - i, if (i < FirstSets) 2 * FirstSets else sets.size))
      val plan = ZcCollateralArb.bestPlan(book, created, pools, resolveScript, height, AnyCost, math.max(minGain, ArbStage.MinProfitOutput),
        slots = 1 + swaps, minLegProceeds, excluded, admit = p => swapsOf(p).isDefined && admit(p), deadline = until, direct = true,
        order = id => tried.fold(0L)(_.order(id, set)), priced = (id, paid) => if (!paid) worthless :+= id, percent = percent,
        fits = p => swapsOf(p).isDefined, traded = Some(traded))
      tried.foreach(_.note(worthless, set))
      cut ||= until.exists(_.isOverdue())
      plan
    }
    Search(plans.reduceLeftOption((a, b) => if (b._1.netProfit > a._1.netProfit) b else a), cut)
  }

  /** The sets of pools a search tries first, which get the larger shares of its time: every pool there is, by where it may stand. */
  private final val FirstSets = 3

  /** Whether `r` can be for sale at `height`, going by its dates and state alone. */
  private def open(r: ZcRecord, height: Long): Boolean = r match {
    case l: ZcLot => height < l.expiry
    case a: ZcAsk => !a.priced && height < a.expiry
    case _ => ZcPartSale.of(r).exists(_.open(height))
  }

  /** The tokens that what `book` and `created` have for sale at `height` is paid in: those of markets, as nothing else is bought. */
  private def currencies(book: ZcBook, created: Seq[(String, ZcRecord)], height: Long): Vector[String] =
    (book.boxes.valuesIterator.map(_.record) ++ created.iterator.map(_._2)).filter(open(_, height)).flatMap {
      case l: ZcLot => l.market.tokenId
      case a: ZcAsk => a.market.tokenId
      case r => ZcPartSale.of(r).flatMap(_.market.tokenId)
    }.toSet.toVector.sorted

  /**
   * A signed purchase, the box at this wallet holding what of the collateral is to be sold after it, and the ZC box that goes on selling
   * when it took only a part.
   */
  final case class Bought(tx: ZcBatchTx, spare: Option[InputUTXO], left: Option[ZcRecord] = None)

  /**
   * Signs `plan` against its venues' boxes, by NFT, and `target` as they stand, for `height`, `gainTo` taking what is left over
   * `minerFee`. Tokens in `resell` go to a box of their own when the gain can pay for it. Fails when a venue no longer pays as
   * priced, or less than `minGain` is left. That box also holds `upfront` nanoERG for the fees its sales pay before they bring any.
   */
  def sign(ctx: BlockchainContext, wallet: NodeWallet, plan: ZcArbPlan, venueOf: String => InputUTXO, target: InputUTXO,
           gainTo: Contract, minerFee: Long, height: Int, minGain: Long, resell: Set[String] = Set.empty, upfront: Long = 0L): Bought = {
    val planned = swapsOf(plan).getOrElse(throw new IllegalArgumentException("one transaction cannot hold the purchase's swaps"))
    require(target.id.toString == plan.target.boxId, s"ZC box ${plan.target.boxId} reads back as ${target.id}")
    val signing = if (planned.exists(s => isV2(s.pool))) LD2CandidateContext.admission(ctx) else ctx
    val venues = planned.zipWithIndex.map { case (swap, i) =>
      val box = venueOf(swap.pool.nft)
      require(box.id.toString == swap.pool.boxId, s"swap priced against ${swap.pool.boxId}, not ${box.id}")
      swap.pool.placed(box, swap, successorAt(i))
        .getOrElse(throw new IllegalStateException(s"${swap.pool.kind.label} ${swap.pool.nft} cannot stand at output ${successorAt(i)}"))
    }
    val stamp = math.max(height, TxBuilder.newestInput(venues.map(_._1) :+ target))
    val paidAt = GainAt + planned.size
    val (targetIn, paid, named) = ZcCollateralArb.purchase(ctx, plan.target, target, paidAt, stamp)
    val inputs = venues.map(_._1) :+ targetIn
    val others = venues.tail.map(_._2) ++ paid

    def tally(ts: Seq[Token]): Map[String, Long] =
      ts.groupBy(_.id.toString).map { case (id, all) => id -> all.map(_.amount).foldLeft(0L)(Math.addExact) }
    val (held, used) = (tally(inputs.flatMap(_.tokens)), tally((venues.head._2 +: others).flatMap(_.tokens)))
    val spare = (held.keySet ++ used.keySet).toVector.sorted.flatMap { id =>
      val n = held.getOrElse(id, 0L) - used.getOrElse(id, 0L)
      require(n >= 0L, s"the purchase lacks ${-n} of $id")
      if (n > 0L) Some(Token(ErgoId.create(id), n)) else None
    }
    require(spare.size <= MaxSpareTokens, s"the purchase leaves ${spare.size} tokens, over $MaxSpareTokens")

    def kept(ts: Seq[Token]): UTXO = ZcSizing.sized(ctx, UTXO(wallet.contract, ZcBoxes.MinBox, ts), ZcBoxes.MinBox)
    val before = Math.subtractExact(inputs.map(_.value).foldLeft(0L)(Math.addExact),
      (venues.head._2 +: others).map(_.value).foldLeft(0L)(Math.addExact))
    val least = Math.addExact(math.max(minGain, ZcBoxes.MinBox), minerFee)
    val (sold, unpriced) = spare.partition(t => resell(t.id.toString))
    val apart = Seq(sold).filter(_.nonEmpty).map(kept(_).addValue(upfront)) ++ Seq(unpriced).filter(_.nonEmpty).map(kept)
    val together = if (spare.isEmpty) Seq.empty else Seq(kept(spare))
    val split = sold.nonEmpty && before - apart.map(_.value).sum >= least
    val spares = if (split) apart else together
    val reward = Math.subtractExact(before, spares.map(_.value).sum)
    require(reward >= least, s"the purchase leaves $reward nanoERG, under $least with its miner fee")
    val gain = reward - minerFee

    val outputs = ((venues.head._2 +: UTXO(gainTo, gain, Seq.empty, planned.head.pool.carryRegisters(planned.head)) +: others) ++ spares)
      .map(_.setCreationHeight(stamp))
    ZcBatchTransactions.payable(ctx, outputs)
    // Every V2 pool reads the same boxes, at the same places
    val read = planned.flatMap(_.pool.dataInputs(signing)).foldLeft(Vector.empty[InputUTXO])((all, b) =>
      if (all.exists(_.id == b.id)) all else all :+ b)
    val builder = TxBuilder(signing).setInputs(ZcUserTransactions.disclosedAll(inputs, outputs, named): _*)
      .setDataInputs(read: _*).setOutputs(outputs: _*)
    val unsigned = (if (signing eq ctx) builder.setPreHeader(ctx.createPreHeader().height(stamp).build()) else {
      require(stamp == signing.getHeight, s"a public V2 swap is for block ${signing.getHeight}, not $stamp")
      builder
    }).buildTx(minerFee, wallet.p2pk)
    val signed = Batcher.withNodeMinimums(signing, wallet.sign(unsigned))
    val made = signed.getOutputsToSpend
    require(made.size == outputs.size + (if (minerFee > 0L) 1 else 0), s"the purchase made ${made.size} outputs: no change is allowed")
    val gainBox = InputUTXO(made.get(GainAt))
    require(gainBox.value == gain && gainBox.tokens.isEmpty && gainBox.contract.ergoTreeHex == gainTo.ergoTreeHex,
      s"the gain holds ${gainBox.value} nanoERG and ${gainBox.tokens.size} token(s), expected $gain")
    val tx = ZcBatchTx(signed, ArbKind.ZcDirect, inputs.map(_.id.toString).toSet, Some(gainBox), reward)
    Bought(tx, if (split) Some(InputUTXO(made.get(outputs.size - spares.size))) else None,
      plan.part.filter(p => p.after > 0L && !p.ends).flatMap(_ => ZcBoxes.read(ZcBatchTransactions.nodeBoxOf(made.get(paidAt), tx.txId, paidAt))))
  }

  /** Sales of tokens a purchase leaves: the swaps in order, the last of each token's paying ERG, and the tokens they sell whole. */
  final case class Resale(swaps: Vector[ArbSwap], tokens: Set[String]) {
    /** What the sales before the first that pays ERG take, at `minerFee` each: the box they start from holds no more than its minimum. */
    def upfront(minerFee: Long): Long = Math.multiplyExact(minerFee, swaps.takeWhile(!_.assetOut.isErg).size.toLong)
  }

  /** How `spare` is best sold on `pools`, in at most `legs` swaps that each token's sale pays `minProceeds` a leg for. */
  def resale(spare: Seq[NodeAsset], pools: Map[String, ArbPool], legs: Int, minProceeds: Long): Resale = {
    val most = math.min(legs, MaxResales)
    val usable = pools.filter { case (_, p) => !p.legOnly && isVenue(p) }
    if (most < 1 || spare.isEmpty || usable.isEmpty) Resale(Vector.empty, Set.empty)
    else {
      def priced(ts: Seq[NodeAsset]) = ZcCollateralPricing.evaluateBasket(0L, ts, usable, ZcAssetPricer.Default, most, minProceeds).liquidations
      def pays(l: ZcAssetLiquidation) = l.ergOut >= minProceeds * l.legs
      // Each is priced on the pools the ones before it leave, so leaving one out prices the rest again
      val first = priced(spare)
      val sold = if (first.forall(pays)) first else priced(spare.filter(t => first.exists(l => l.tokenId == t.tokenId && pays(l))))
      if (sold.forall(pays)) Resale(sold.flatMap(_.swaps), sold.map(_.tokenId).toSet) else Resale(Vector.empty, Set.empty)
    }
  }

  /**
   * Signs `sales` of the tokens in `spare`, a box of this wallet's, each on the one before and paying `minerFee` from what it
   * holds. All the ERG goes to `gainTo` with the last. Fails when a pool no longer pays as priced.
   */
  def signResale(ctx: BlockchainContext, wallet: NodeWallet, spare: InputUTXO, sales: Vector[ArbSwap], poolOf: String => InputUTXO,
                 gainTo: Contract, minerFee: Long, height: Int): Vector[ZcBatchTx] = {
    var carry = spare
    var moved = Map.empty[String, InputUTXO]
    sales.zipWithIndex.map { case (planned, i) =>
      val last = i == sales.size - 1
      val pool = moved.getOrElse(planned.pool.nft, poolOf(planned.pool.nft))
      val swap = planned.pool.withBox(pool.id.toString).swap(planned.amountIn, planned.xIn).filter(_.amountOut == planned.amountOut)
        .getOrElse(throw new IllegalStateException(s"${planned.pool.nft} no longer trades as priced"))
      val tx = ArbLeg.build(ctx, wallet, swap, pool, Seq(carry), if (last) gainTo else wallet.contract, height, minerFee)
      val spent = Set(pool.id.toString, carry.id.toString)
      ArbPool.keys(swap.after).foreach(k => moved += k -> InputUTXO(tx.getOutputsToSpend.get(0)))
      carry = InputUTXO(tx.getOutputsToSpend.get(1))
      if (last) require(carry.tokens.isEmpty, s"the last sale still holds ${carry.tokens.size} token(s)")
      ZcBatchTx(tx, ArbKind.ZcDirect, spent, if (last) Some(carry) else None, if (last) carry.value else 0L)
    }
  }

  /** Whether anything on `book` might be bought at `height`, before any pool is read for it: `tracked` tells an ask that trades. */
  def forSale(book: ZcBook, tracked: => Iterator[ArbPool], height: Long): Boolean = {
    lazy val traded = tracked.flatMap(p => p.x.tokenId.toSeq ++ p.y.tokenId).toSet
    book.boxes.valuesIterator.map(_.record).filter(open(_, height)).exists {
      case a: ZcAsk => traded(a.token.tokenId.toLowerCase)
      case _ => true
    }
  }

  /**
   * The venues of `parsed` as the mempool leaves them at `height`. One that pending transactions move stands at the newest box
   * they make, when each box in between has one spender nothing competes with. One whose spends compete, that a longer chain moves, or whose
   * newest box is in `excluded` is left out, and so is the bank while its oracle's box is being spent.
   */
  def tips(ctx: BlockchainContext, parsed: Map[String, ArbPoolEntry], snapshot: CompleteMempool.Snapshot, excluded: Set[String],
           height: Int, depth: Int = MaxTipDepth): Map[String, ArbPoolEntry] = {
    val spenders = BatchingMempool.spenders(snapshot)
    def alone(tx: CompleteMempool.MempoolTx): Boolean =
      tx.body.inputs.forall(in => spenders.getOrElse(in.boxId, Vector.empty).forall(_.id == tx.id))
    def follow(at: ArbPoolEntry, left: Int): Option[ArbPoolEntry] = spenders.getOrElse(at.box.boxId, Vector.empty) match {
      case claims if claims.isEmpty => Some(at)
      case Vector(only) if left > 0 && alone(only) =>
        only.body.outputs.flatMap(o => at.read(ctx, o).map(ArbPoolEntry(_, o))).toList match {
          case List(next) => follow(next, left - 1)
          case _ => None
        }
      case _ => None
    }
    parsed.valuesIterator.filter(e => isVenue(e.pool)).flatMap(follow(_, depth)).filter { e =>
      !excluded(e.box.boxId) && e.box.creationHeight <= height && !snapshot.spent.exists(e.pool.reads.contains)
    }.map(e => e.nft -> e).toMap
  }

  /** Where the successor of the `i`th of [[swapsOf]]'s venues stands in a purchase's outputs. */
  def successorAt(i: Int): Int = if (i == 0) 0 else GainAt + i

  /** `venues` once output `at` of `tx` has moved the one `swap` went through, which the next purchase may build on. */
  def moved(ctx: BlockchainContext, venues: Map[String, ArbPoolEntry], swap: ArbSwap, tx: ZcBatchTx, at: Int): Map[String, ArbPoolEntry] = {
    val next: NodeBox = ZcBatchTransactions.nodeBoxOf(tx.signed.getOutputsToSpend.get(at), tx.txId, at)
    ArbPool.keys(swap.after).foldLeft(venues)((all, key) => all.get(key).fold(all)(e =>
      e.read(ctx, next).fold(all - key)(state => all.updated(key, ArbPoolEntry(state, next)))))
  }

  /**
   * The ZC boxes `snapshot` already spends that are left to whoever is spending them: all but those only batchers move, whose
   * transactions spend nothing but contracts' boxes. A borrower buying back, or anyone paying from a wallet, keeps their purchase.
   * `poolTrees` are the scripts of pools, confirmed or not, tracked or not, and `read` finds the confirmed boxes it cannot tell otherwise,
   * at most [[MaxTakenReads]]. One it does not find counts as a wallet's.
   */
  def taken(book: ZcBook, snapshot: CompleteMempool.Snapshot, venueBoxes: Set[String], poolTrees: => Set[String] = Set.empty,
            read: Seq[String] => Map[String, NodeBox] = _ => Map.empty): Set[String] = {
    val creators = BatchingMempool.creators(snapshot)
    val buying = BatchingMempool.spenders(snapshot).filter { case (id, _) => book.boxes.contains(id) }
    if (buying.isEmpty) Set.empty
    else {
      lazy val trees = poolTrees
      def contract(b: NodeBox): Boolean = ZcBoxes.read(b).isDefined || trees(b.ergoTree.toLowerCase)
      def known(id: String): Option[Boolean] = if (book.boxes.contains(id) || venueBoxes(id)) Some(true)
        else creators.get(id).flatMap(_.body.outputs.find(_.boxId == id)).map(contract)
      val unknown = buying.valuesIterator.flatten.flatMap(_.body.inputs.map(_.boxId)).filter(known(_).isEmpty).toVector.distinct.take(MaxTakenReads)
      val confirmed = if (unknown.isEmpty) Map.empty[String, NodeBox] else read(unknown)
      def contracts(id: String): Boolean = known(id).getOrElse(confirmed.get(id).exists(contract))
      buying.collect { case (id, claims) if !claims.forall(_.body.inputs.forall(in => contracts(in.boxId))) => id }.toSet
    }
  }

  /** Most confirmed boxes read to tell a batcher's purchase from a wallet's. */
  final val MaxTakenReads = 64
}

/**
 * The boxes this client's own broadcast purchases and refills spend while they are believed pending: ZC box or pool box id,
 * to the transaction and when it was sent (`System.nanoTime`). The in-block path leaves these boxes alone, so a block
 * of this miner's carries the broadcast instead of displacing it. Bounded to [[ZcOwnArbs.MaxHeld]] boxes; an entry
 * leaves when an observation taken after it no longer holds its transaction, or after [[ZcOwnArbs.TtlNanos]].
 */
final class ZcOwnArbs(now: () => Long = () => System.nanoTime()) {

  import ZcOwnArbs._

  private val held = new java.util.concurrent.atomic.AtomicReference(Map.empty[String, (String, Long)])

  def note(boxIds: Seq[String], txId: String): Unit = {
    val at = now()
    held.updateAndGet { m =>
      val live = m.filter { case (_, (_, sent)) => at - sent < TtlNanos } ++ boxIds.map(_ -> (txId -> at))
      if (live.size <= MaxHeld) live else live.toVector.sortBy(-_._2._2).take(MaxHeld).toMap
    }
  }

  /** Every box a pending broadcast of this client's spends. */
  def boxes: Set[String] = {
    val at = now()
    held.get.collect { case (id, (_, sent)) if at - sent < TtlNanos => id }.toSet
  }

  /** Drops what an observation finished at `observedAt` (nanoTime) no longer holds, sent well before it began. */
  def prune(ids: Set[String], observedAt: Long): Unit =
    held.updateAndGet(_.filter { case (_, (tx, sent)) =>
      ids.contains(tx) || sent > observedAt - state.synchronization.CompleteMempool.MaxWalkNanos
    })
}

object ZcOwnArbs {
  final val MaxHeld = 256
  /** About fifteen blocks: past it a transaction still pending is no longer counted on. */
  final val TtlNanos: Long = 30L * 60L * 1000000000L
}
