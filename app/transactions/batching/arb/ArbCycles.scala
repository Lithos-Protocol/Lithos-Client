package transactions.batching.arb

import mutations.NodeWallet
import node.MutationConversions._
import node.model.NodeBox
import org.ergoplatform.appkit.{BlockchainContext, SignedTransaction}
import org.slf4j.{Logger, LoggerFactory}
import transactions.batching.ergodex.{MachinaFill, MachinaKind, MachinaOrder}
import transactions.batching.sigmafi.SigmaFiBoxes
import transactions.batching.sigmafi.zc.{ZcAssetPricer, ZcBatchTransactions, ZcBatchTx, ZcBook, ZcBoxes, ZcCollateralArb, ZcDirectSale, ZcDoubted,
  ZcRecord, ZcResolver, ZcSeriesRefill, ZcSeriesTransactions, ZcTried}
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromMempool, ChainFromPackage, IncludeExisting, Supersede}
import transactions.candidate.{CandidateBundle, CapitalEntry, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO}

import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Builds this miner's arb work for one block. Each pool is taken at the last successor the DEX batchers'
 * bundles leave, or, when they leave it alone, where its pending swaps leave it (carried ahead of the first
 * bundle through it) or at its confirmed box, and never where a batcher spent its box without leaving one. ERG/token Machina orders handed over by the ErgoDEX batcher are filled first, needing no
 * stake, so a cycle through the same pool is priced on what the fills left. SigUSD series pools short of ERG then buy it
 * through an ERG pool, needing no stake either, and SigmaFi collateral for sale is bought with what the same pools and the
 * SigmaUSD bank pay for it. Token/token grids then run on the stake,
 * each a fill and the sale of its gap for ERG, and cycles after them, best first on the same stake: each
 * returns the stake whole to the script it came from, which the next cycle spends, and sends its profit to an
 * output the holding top-up folds into the pool. Every carry between legs sits at that script too, so no wallet
 * box is spent or created.
 *
 * Nothing here is broadcast, and nothing reads the node.
 */
object ArbCycles {

  private val logger: Logger = LoggerFactory.getLogger("ArbCycles")

  /**
   * Most legs through ErgoDEX CL positions and LithosDex V2 pools one build takes. Both carry the script they run and
   * cost more to check than any other leg, so with every other slot at the dearest other leg the arb source's cost
   * budget still holds.
   */
  final val MaxCostlyLegs = 16

  /** Most series pools one build sells ERG to, those short of most first. */
  final val MaxRefills = 10

  private val CostlyKinds: Set[ArbPoolKind] = Set(ArbPoolKind.ErgoDexCl, ArbPoolKind.LithosDexV2)

  /**
   * Where a pool stands for this build: the box holding its state, and the transaction outside the cycle being
   * built that created it, which that cycle names as a package parent. None for a confirmed box. `carry` is a
   * chain the first bundle through the pool carries ahead of its own members, ending in `createdBy`: pending
   * transactions, or a close built on the package transaction `carryParent`.
   */
  private final case class At(box: Either[NodeBox, InputUTXO], createdBy: Option[String],
                              carry: Vector[CandidateTx] = Vector.empty, carryParent: Option[String] = None)

  /**
   * A no-trade close that returns a LithosDex V2 pool to public trading: the pool box it creates, and the transaction
   * already in the package it spends. It enters the block only with the first bundle through that pool.
   */
  final case class Reopening(close: CandidateTx, parentTxId: String, pool: NodeBox)

  /**
   * A bundle of `own` through pools standing at `places`: the chains those pools carry go first, pending ones
   * declared as chained from the mempool; every other transaction outside the bundle that created a pool box it
   * spends is a package parent; and every pending transaction spending one of its inputs is declared superseded.
   */
  private def bundleOf(own: Vector[CandidateTx], places: Seq[At], extraParents: Seq[String], pending: ArbPending,
                       capital: Seq[CapitalEntry]): CandidateBundle = {
    val carried = places.flatMap(_.carry).groupBy(_.id).values.map(_.head).toVector
      .sortBy(tx => places.iterator.flatMap(_.carry).indexWhere(_.id == tx.id))
    val carriedIds = carried.map(_.id).toSet
    val ownIds = own.map(_.id).toSet
    val parents = (places.flatMap(p => if (p.carry.isEmpty) p.createdBy else p.carryParent) ++ extraParents).distinct
      .filterNot(id => ownIds.contains(id) || carriedIds.contains(id))
    val displaced = pending.competitors(own.flatMap(_.inputIds)) -- carriedIds -- ownIds
    CandidateBundle(carried ++ own,
      carried.filter(_.kind == CandidateTx.MempoolAncestor)
        .flatMap(tx => Seq(ChainFromMempool(tx.id), IncludeExisting(tx.id))) ++ parents.map(ChainFromPackage) ++
        (if (displaced.isEmpty) Seq.empty else Seq(Supersede(displaced))),
      capital)
  }

  /**
   * Optional SigmaFi ZC collateral arbitrage parameters for one build: the confirmed book, resolver, the most transactions and ms
   * to spend on it, the most ERG one purchase takes from the stake (0 for all of it), its least profit in nanoERG and in percent of
   * what defaulted collateral costs, refused box ids, and pluggable asset pricer. `heldSeries` turns on the sale of ERG to SigUSD
   * series pools short of it, and names the pool boxes left alone for whoever is moving them. `tried` and `triedOnStake` keep
   * what earlier builds priced for nothing, with no stake and on it. `onCut` is told when the time ran out first, so that there may be more
   * to buy.
   */
  final case class ZcArbContext(book: ZcBook, resolver: ZcResolver, maxTxs: Int, maxCost: Long, minProfit: Long,
                                minLegProceeds: Long, refused: Set[String] = Set.empty,
                                onRefuse: String => Unit = _ => (), pricer: ZcAssetPricer = ZcAssetPricer.Default,
                                heldSeries: Option[Set[String]] = None, tried: ZcTried = new ZcTried,
                                triedOnStake: ZcTried = new ZcTried, percent: Int = 0,
                                budgetMs: Long = 60000L, onCut: () => Unit = () => ())

  /**
   * One bundle per ERG/token Machina fill, then one per sale of ERG to a series pool, then one per token/token grid, ZC collateral arb and pool cycle in the
   * order they spend the stake.
   *
   * @param stake       the arb stake, as last found unspent, at a script this wallet signs for; None builds
   *                    ERG/token fills only
   * @param machina     orders to fill: ERG/token ones routed through the pool they name, token/token grids through
   *                    whichever pools pay most
   * @param minFill     the least ERG an ERG/token fill must leave; at least what its takings output needs
   * @param maxIn       the most ERG one cycle puts in
   * @param minProfit   the least profit a cycle or a grid's sale must leave; at least what an output of its own needs
   * @param profitTo    the contract each fill's takings and each cycle's profit output carries
   * @param selectUntil when pricing stops taking new cycles
   * @param buildUntil  when signing stops; a fill or cycle not signed by then is not offered
   * @param reserve     notes a cycle's stake output as the next stake, and says whether it did. A cycle whose
   *                    output is not noted is not offered, and no later cycle is built on it
   * @param refuse      told each order whose fill, or grid cycle, priced but could not be signed
   * @param zc          when present, also evaluates and arbitrages ZC lots, Dutch vaults and AMM-priced sale orders
   * @param pending     pending pool spends: a pool the batchers left alone stands where its carried chain leaves it,
   *                    and that chain goes ahead of the first bundle through it
   * @param reopening   the close that lets cycles through a V2 pool the basis leaves in a protected session
   * @param stakeParent the basis transaction that created `stake`, when the stake is not confirmed but left
   *                    by one, which the first cycle names as its package parent; see [[stakeStart]]
   */
  def build(ctx: BlockchainContext, wallet: NodeWallet, index: ArbIndex, basis: ArbBasis, stake: Option[NodeBox],
            machina: Seq[MachinaOrder], minFill: Long, blockHeight: Int, slots: Int, maxIn: Long, minProfit: Long,
            profitTo: Contract, selectUntil: Deadline, buildUntil: Deadline,
            reserve: String => Boolean, refuse: String => Unit = _ => (),
            zc: Option[ZcArbContext] = None, pending: ArbPending = ArbPending.Empty,
            reopening: Option[Reopening] = None, stakeParent: Option[String] = None): Vector[CandidateBundle] = {
    val (grids, fills) = machina.partition(_.kind == MachinaKind.TokenGrid)
    val fillPools = fills.map(_.poolNft).toSet
    // A token/token grid may go through any pool trading its base token; ZC collateral arb may sell through any
    // qualifying AMM pool in `index.parsed`, even one not on a multi-pool DEX cycle.
    val gridBases = grids.map(MachinaFill.baseOf).toSet
    val held = if (zc.isDefined) index.pools ++ index.parsed
      else index.pools ++ index.parsed.filter { case (nft, entry) =>
        fillPools.contains(nft) || gridBases.exists(entry.pool.trades)
      }
    val (initial, places) = standing(ctx, held, basis, pending, reopening)
    var states = initial
    var at = places
    var bundles = Vector.empty[CandidateBundle]

    // Best gap first, each priced again on the pool the fills before it left
    val ranked = fills.groupBy(_.boxId).values.map(_.head).toVector
      .filterNot(order => basis.spent.contains(order.boxId))
      .flatMap(order => states.get(order.poolNft).flatMap(MachinaFill.best(order, _)).map(order -> _.gap))
      .sortBy { case (order, gap) => (-gap, order.boxId) }
    ranked.foreach { case (order, _) =>
      if (bundles.map(_.members.size).sum + 1 + at(order.poolNft).carry.size <= slots && !buildUntil.isOverdue()) {
        // A pool box that does not read back is the pool's fault, so only a fill that fails to sign is refused
        val built = Try(input(ctx, at(order.poolNft))).map { poolBox =>
          MachinaFill.best(order, states(order.poolNft).withBox(poolBox.id.toString)).filter(_.gap >= minFill)
            .map(fill => fill ->
              Try(MachinaFill.build(ctx, wallet, fill, poolBox, MachinaFill.Takings.ToBox(profitTo), blockHeight)))
        }
        built match {
          case Failure(ex) =>
            logger.warn(s"Pool ${order.poolNft.take(12)} does not read back for block $blockHeight; Machina order " +
              s"${order.boxId} is not filled through it: ${ex.getMessage}")
          case Success(Some((_, Failure(ex)))) =>
            logger.warn(s"Could not fill Machina order ${order.boxId} through pool ${order.poolNft.take(12)} for " +
              s"block $blockHeight, leaving it out for a while: ${ex.getMessage}")
            refuse(order.boxId)
          case Success(Some((fill, Success(tx)))) =>
            val id = CandidateTx.txId(tx)
            bundles :+= bundleOf(Vector(CandidateTx.signed(tx, ArbKind.MachinaFill)), Seq(at(order.poolNft)), Nil,
              pending, Seq(CapitalEntry(CapitalOrigin.ExecutorReward, InputUTXO(tx.getOutputsToSpend.get(2)), id)))
            val successor = InputUTXO(tx.getOutputsToSpend.get(0))
            states = ArbPool.moved(states, fill.swap.after.withBox(successor.id.toString))
            ArbPool.keys(fill.swap.after).foreach(k => at += k -> At(Right(successor), Some(id)))
          case Success(None) => ()
        }
      }
    }
    if (bundles.nonEmpty)
      logger.info(s"Arb fills ${bundles.size} Machina order(s) for block $blockHeight through LithosDex, " +
        s"${bundles.flatMap(_.capital.map(_.value)).sum} nanoERG")

    for (z <- zc; held <- z.heldSeries; (oracle, oracleTx) <- ZcSeriesRefill.oracleAt(z.book, basis)) {
      // A pending chain that already moves a series pool is carried whole or not at all, so its pool is left to it
      val pendingSpends = at.valuesIterator.flatMap(_.carry).flatMap(_.inputIds).toSet
      ZcSeriesRefill.standing(z.book, basis, z.resolver, held ++ z.refused ++ pendingSpends, blockHeight.toLong)
        .take(MaxRefills).foreach { case (series, seriesTx) =>
        val free = slots - bundles.map(_.members.size).sum - 1
        val venues = states.collect { case (nft, p) if !p.legOnly && at(nft).carry.size <= free => p }
        if (free >= 0 && !buildUntil.isOverdue())
          ZcSeriesRefill.best(series, oracle, venues, blockHeight.toLong, blockHeight.toLong, ArbStage.MinProfitOutput).foreach { refill =>
            val nft = refill.swap.pool.nft
            Try {
              def read(box: NodeBox): InputUTXO = SigmaFiBoxes.input(box, ctx).filter(_.id.toString == box.boxId)
                .getOrElse(throw new IllegalStateException(s"box ${box.boxId} does not read back"))
              ZcBatchTransactions.signSeries(ctx, wallet, ZcSeriesTransactions.refill(refill, read(series.box), input(ctx, at(nft)),
                read(oracle.box)), profitTo, 0L, blockHeight, ZcBatchTransactions.KindSeriesRefill)
            } match {
              case Failure(ex) =>
                logger.warn(s"Could not sell ERG to series ${series.unitId} through pool ${nft.take(12)} for block " +
                  s"$blockHeight, leaving it out for a while: ${ex.getMessage}")
                z.onRefuse(series.boxId)
              case Success(tx) =>
                bundles :+= bundleOf(Vector(CandidateTx.signed(tx.signed, tx.kind)), Seq(at(nft)), seriesTx.toSeq ++ oracleTx,
                  pending, tx.feeBox.toSeq.map(CapitalEntry(CapitalOrigin.ExecutorReward, _, tx.txId)))
                val successor = InputUTXO(tx.signed.getOutputsToSpend.get(0))
                states = ArbPool.moved(states, refill.swap.after.withBox(successor.id.toString))
                ArbPool.keys(refill.swap.after).foreach(k => at += k -> At(Right(successor), Some(tx.txId)))
                logger.info(s"Arb sells ${refill.added} nanoERG to series ${series.unitId} for block $blockHeight, " +
                  s"${refill.gain} nanoERG gained")
            }
          }
      }
    }

    // SigmaFi collateral bought with what it sells for, each purchase with the sales of whatever else it held. One that took a part of a lot
    // leaves the rest in a box of its own, which the next may buy from
    var bought = Set.empty[String]
    var created = if (zc.isEmpty) Vector.empty else basis.created.flatMap(c => ZcBoxes.read(c.box).map(c.txId -> _))
    var spentOnZc = 0
    val zcUntil = zc.fold(buildUntil)(z => Seq(Deadline.now + z.budgetMs.milliseconds, buildUntil).min)
    for (z <- zc if z.maxTxs > 0) {
      val pendingSpends = at.valuesIterator.flatMap(_.carry).flatMap(_.inputIds).toSet
      val budget = new transactions.batching.sigmafi.zc.ZcBudget(ZcCollateralArb.MaxResolverReads)
      def script(r: ZcRecord): Option[Contract] =
        z.resolver.script(r, pending = false, budget).flatMap(SigmaFiBoxes.parse).map(Contract(_))
      val until = Seq(Deadline.now + (selectUntil.timeLeft / 2).max(Duration.Zero), zcUntil).min
      var (failed, going) = (0, true)
      val doubted = new ZcDoubted
      while (going && spentOnZc < z.maxTxs && failed < ZcCollateralArb.MaxUnbuildablePerBuild && !until.isOverdue()) {
        val free = math.min(slots - bundles.map(_.members.size).sum, z.maxTxs - spentOnZc) - 1
        val venues = if (free < 0) Map.empty[String, ArbPool]
          else doubted.trusted(states).filter { case (nft, p) => !p.legOnly && at(nft).carry.size <= free }
        Try(ZcDirectSale.best(z.book, created, venues, script, blockHeight, z.minProfit, z.minLegProceeds,
          basis.spent ++ z.refused ++ pendingSpends ++ bought, deadline = Some(until), tried = Some(z.tried), percent = z.percent)) match {
          // Machina fills, refills and cycles do not depend on it
          case Failure(ex) =>
            going = false
            logger.warn(s"Could not search SigmaFi collateral for block $blockHeight, buying none with no stake: $ex")
          case Success(None) => going = false
          case Success(Some((plan, madeBy))) =>
            val target = plan.target.boxId
            bought += target
            val swaps = ZcDirectSale.swapsOf(plan).get
            Try {
              val moved = swaps.foldLeft(states)((s, w) => ArbPool.moved(s, w.after))
              val used = swaps.flatMap(w => ArbPool.keys(w.after)).toSet
              // A pool with pending swaps to carry could only be moved after them, so later sales go through the others
              val sales = ZcDirectSale.resale(plan.valuation.unpriced, moved.filter { case (nft, _) => used(nft) || at(nft).carry.isEmpty },
                free - swaps.flatMap(w => at(w.pool.nft).carry.map(_.id)).distinct.size, z.minLegProceeds)
              val box = SigmaFiBoxes.input(plan.target.box, ctx).getOrElse(throw new IllegalStateException(s"box $target does not read back"))
              val sold = ZcDirectSale.sign(ctx, wallet, plan, nft => input(ctx, at(nft)), box, profitTo, 0L, blockHeight, z.minProfit, sales.tokens)
              val outs = sold.tx.signed.getOutputsToSpend
              val successors = swaps.zipWithIndex.flatMap { case (w, i) =>
                val next = InputUTXO(outs.get(ZcDirectSale.successorAt(i)))
                ArbPool.keys(w.after).map(_ -> next)
              }.toMap
              // The collateral is paid for either way, so a sale that cannot be signed leaves its tokens to the wallet
              val later = sold.spare.toVector.flatMap(spare => Try(ZcDirectSale.signResale(ctx, wallet, spare, sales.swaps,
                nft => successors.getOrElse(nft, input(ctx, at(nft))), profitTo, 0L, blockHeight)) match {
                case Success(txs) => txs.zip(sales.swaps)
                case Failure(ex) =>
                  logger.warn(s"Could not sell what the purchase of $target left for block $blockHeight, keeping it: ${ex.getMessage}")
                  Vector.empty
              })
              (sold, successors, later)
            } match {
              case Failure(ex) =>
                failed += 1
                doubted.failed(plan)
                logger.warn(s"Could not buy collateral $target for block $blockHeight, leaving it out for a while: ${ex.getMessage}")
                z.onRefuse(target)
              case Success((sold, successors, later)) =>
                val tx = sold.tx
                created ++= sold.left.map(tx.txId -> _)
                val txs: Vector[ZcBatchTx] = tx +: later.map(_._1)
                spentOnZc += txs.size
                val through = (swaps ++ later.map(_._2)).map(w => at(w.pool.nft)).distinct
                bundles :+= bundleOf(txs.map(t => CandidateTx.signed(t.signed, t.kind)), through, madeBy.toSeq, pending,
                  txs.flatMap(t => t.feeBox.map(CapitalEntry(CapitalOrigin.Arbitrage, _, t.txId))))
                swaps.foreach { w =>
                  val next = successors(w.pool.nft)
                  states = ArbPool.moved(states, w.after.withBox(next.id.toString))
                  ArbPool.keys(w.after).foreach(k => at += k -> At(Right(next), Some(tx.txId)))
                }
                later.foreach { case (t, w) =>
                  val next = InputUTXO(t.signed.getOutputsToSpend.get(0))
                  states = ArbPool.moved(states, w.after.withBox(next.id.toString))
                  ArbPool.keys(w.after).foreach(k => at += k -> At(Right(next), Some(t.txId)))
                }
                logger.info(s"Arb buys ${if (sold.left.isDefined) "part of the " else ""}collateral $target for block $blockHeight through " +
                  s"${swaps.map(_.pool.kind.label).mkString(", ")} with no stake, ${txs.map(_.fees).sum} nanoERG gained")
            }
        }
      }
      if (until.isOverdue()) z.onCut()
    }

    bundles ++ stake.toVector.flatMap(box =>
      cycles(ctx, wallet, index, basis, box, grids, states, at, blockHeight, slots - bundles.map(_.members.size).sum,
        maxIn, minProfit,
        profitTo, selectUntil, buildUntil, reserve, refuse,
        zc.map(z => z.copy(refused = z.refused ++ bought, maxTxs = z.maxTxs - spentOnZc)), created, zcUntil, pending, stakeParent))
  }

  /**
   * Where cycles start on `stake`, the stake confirmed at the parent: the stake itself while the basis leaves it
   * unspent, else the one usable box at the stake's script that the transaction spending the stake created and
   * none spent, with that transaction. The settlement chain splits its producer input off the stake this way, and
   * may sweep its change to the stake's script in a later transaction, which is not the successor. None when the
   * basis spent the stake and left no single usable successor, which ends the stake's use in this block.
   */
  def stakeStart(basis: ArbBasis, stake: NodeBox): Option[(NodeBox, Option[String])] =
    if (!basis.spent.contains(stake.boxId)) Some(stake -> None)
    else basis.created.filter(c => ArbStake.usable(c.box, stake.ergoTree) &&
      basis.spentBy.get(stake.boxId).forall(_ == c.txId)) match {
      case Seq(only) => Some(only.box -> Some(only.txId))
      case _ => None
    }

  /**
   * Cycles on `stake`, from the pool states and boxes `states` and `places` hold, in the order they spend it: the
   * token/token `grids` first, then ZC collateral arbitrage when enabled, until `zcUntil` and on what `created` names beside the book,
   * then the pool cycles priced on what they left.
   */
  private def cycles(ctx: BlockchainContext, wallet: NodeWallet, index: ArbIndex, basis: ArbBasis, stake: NodeBox,
                     grids: Seq[MachinaOrder], initial: Map[String, ArbPool], places: Map[String, At],
                     blockHeight: Int, slots: Int, maxIn: Long, minProfit: Long, profitTo: Contract,
                     selectUntil: Deadline, buildUntil: Deadline, reserve: String => Boolean,
                     refuse: String => Unit, zc: Option[ZcArbContext], created: Vector[(String, ZcRecord)], zcUntil: Deadline,
                     pending: ArbPending, stakeParent: Option[String]): Vector[CandidateBundle] = {
    val stakeInput = stake.toInputUTXO(ctx)
    if (basis.spent.contains(stake.boxId) || stakeInput.id.toString != stake.boxId) {
      logger.warn(s"The arb stake ${stake.boxId} is spent by a batcher's bundle or does not read back; no arb " +
        s"for block $blockHeight")
      Vector.empty
    } else {
      var states = initial
      var at = places
      var carry = stakeInput
      var carryCreatedBy = stakeParent
      var bundles = Vector.empty[CandidateBundle]
      var stopped = false
      var costlyLegs = 0
      def used: Int = bundles.map(_.members.size).sum
      // What a bundle through `pools` adds to the package besides its own transactions: the chains they carry
      def carriedBy(pools: Seq[String]): Int = pools.flatMap(at(_).carry.map(_.id)).distinct.size

      // Marks a signed cycle's pools and stake as moved, and offers it as `kind`; false when its stake output is not noted
      def take(legs: Vector[SignedTransaction], pools: Vector[String], kind: String): Boolean = {
        val stakeOut = InputUTXO(legs.last.getOutputsToSpend.get(1))
        if (!reserve(stakeOut.id.toString)) {
          logger.warn(s"${stakeOut.id} could not be noted as the next arb stake; no further cycles for " +
            s"block $blockHeight")
          stopped = true
          false
        } else {
          val ids = legs.map(CandidateTx.txId)
          val profit = InputUTXO(legs.last.getOutputsToSpend.get(2))
          bundles :+= bundleOf(legs.map(CandidateTx.signed(_, kind)), pools.distinct.map(at), carryCreatedBy.toSeq,
            pending, Seq(CapitalEntry(CapitalOrigin.Arbitrage, profit, ids.last)))
          pools.zip(legs).zip(ids).foreach { case ((nft, leg), id) =>
            val place = At(Right(InputUTXO(leg.getOutputsToSpend.get(0))), Some(id))
            states.get(nft).fold(Seq(nft))(ArbPool.keys).foreach(k => at += k -> place)
          }
          carry = stakeOut
          carryCreatedBy = Some(ids.last)
          true
        }
      }

      val rankedGrids = grids.groupBy(_.boxId).values.map(_.head).toVector
        .filterNot(order => basis.spent.contains(order.boxId))
        .flatMap(order => ArbMachina.gridCycle(order, states.values).map(order -> _.profit))
        .sortBy { case (order, profit) => (-profit, order.boxId) }
      rankedGrids.foreach { case (order, _) =>
        if (!stopped && used + 2 <= slots && !buildUntil.isOverdue())
          ArbMachina.gridCycle(order, states.values).filter(_.profit >= minProfit).foreach { cycle =>
            val pools = Vector(cycle.fill.swap.pool.nft, cycle.sale.pool.nft)
            if (used + 2 + carriedBy(pools) <= slots) gridSigned(ctx, wallet, cycle, at, carry, blockHeight, profitTo) match {
              case Failure(ex) =>
                logger.warn(s"Could not fill Machina order ${order.boxId} through pool ${pools.head.take(12)} and " +
                  s"sell its gap for block $blockHeight, leaving it out for a while: ${ex.getMessage}")
                refuse(order.boxId)
              case Success(legs) =>
                if (take(legs, pools, ArbKind.Grid)) {
                  states = ArbPool.moved(states,
                    cycle.fill.swap.after.withBox(InputUTXO(legs.head.getOutputsToSpend.get(0)).id.toString))
                  states = ArbPool.moved(states,
                    cycle.sale.after.withBox(InputUTXO(legs(1).getOutputsToSpend.get(0)).id.toString))
                }
            }
          }
      }

      // SigmaFi ZC collateral arbitrage on the same stake and live pool states
      zc.foreach { z =>
        if (!stopped && z.maxTxs > 0 && used < slots && !selectUntil.isOverdue() && !zcUntil.isOverdue()) {
          // Left out: a pool with a chain to carry, since ZC bundles name only package parents, and pools whose
          // spends the ZC builders do not write
          val carrying = at.collect { case (nft, p) if p.carry.nonEmpty => nft }.toSet ++
            states.collect { case (nft, p) if p.legOnly => nft }
          val rawPlaces = at.collect { case (nft, p) if p.carry.isEmpty => nft -> (p.box -> p.createdBy) }
          var reserveFailed = false
          // Half of what selection has left, so that however much is for sale the cycles get their turn
          val limits = ZcCollateralArb.StakeLimits(math.min(slots - used, z.maxTxs), maxIn, math.min(maxIn, z.maxCost), z.minProfit, z.percent,
            z.minLegProceeds, Deadline.now + (selectUntil.timeLeft / 2).max(Duration.Zero), zcUntil)
          val built =
            Try(ZcCollateralArb.buildAll(ctx, wallet, z.book, z.resolver, basis, created, states -- carrying, rawPlaces, carry, carryCreatedBy,
              blockHeight, limits, profitTo, id => { val ok = reserve(id); if (!ok) reserveFailed = true; ok }, z.refused, z.onRefuse,
              z.pricer, z.triedOnStake)) match {
              case Success(done) => done
              // The cycles do not depend on it. What it reserved is noted against the same stake, so the next output takes its place
              case Failure(ex) =>
                logger.warn(s"Could not search SigmaFi collateral on the stake for block $blockHeight, buying none: $ex")
                ZcCollateralArb.OnStake(Vector.empty, carry, carryCreatedBy, states -- carrying, rawPlaces)
            }
          bundles ++= built.bundles
          carry = built.carry
          carryCreatedBy = built.carryParent
          states = (built.states -- carrying) ++ states.filter { case (nft, _) => carrying.contains(nft) }
          at = built.places.filterNot { case (nft, _) => carrying.contains(nft) }
            .map { case (nft, (box, parent)) => nft -> At(box, parent) } ++
            at.filter { case (nft, _) => carrying.contains(nft) }
          if (reserveFailed) stopped = true
          if (limits.selectUntil.isOverdue()) z.onCut()
        }
        if (zcUntil.isOverdue()) z.onCut()
      }

      val failedPools = scala.collection.mutable.HashSet.empty[String]
      ArbSearch.select(index.routes, states, maxIn, minProfit, slots - used, selectUntil) { cycle =>
        val costly = cycle.swaps.count(swap => CostlyKinds(swap.pool.kind))
        val pools = cycle.route.hops.map(_.nft)
        if (stopped || buildUntil.isOverdue()) { stopped = true; false }
        else if (costlyLegs + costly > MaxCostlyLegs) false
        else if (cycle.route.pools.exists(failedPools.contains)) false
        else if (used + cycle.legs + carriedBy(pools) > slots) false
        else signed(ctx, wallet, cycle, at, carry, blockHeight, profitTo) match {
          case Failure(ex: PoolLegFailed) =>
            failedPools += ex.nft
            logger.warn(s"Could not build arb cycle ${cycle.route.key} for block $blockHeight (pool ${ex.nft.take(12)} " +
              s"failed and is skipped for this build), dropping it whole: ${ex.getMessage}")
            false
          case Failure(ex) =>
            failedPools ++= cycle.route.pools
            logger.warn(s"Could not build arb cycle ${cycle.route.key} for block $blockHeight, dropping it whole: " +
              ex.getMessage)
            false
          case Success(legs) =>
            val taken = take(legs, pools, ArbKind.cycle(cycle.swaps.map(_.pool)))
            if (taken) costlyLegs += costly
            taken
        }
      }
      bundles
    }
  }

  /**
   * The state and box of every pool `pools` names, for this build. A box the basis creates that reads as one of
   * them is that pool's latest state; a pool with no such box keeps its confirmed box, unless the basis spent it,
   * or stands where its pending chain leaves it when that chain spends nothing the basis spends and its tip reads
   * as the pool. A pool two basis boxes claim is left out, since only one can be its state. The pool `reopening`
   * closes stands where that close leaves it, as long as the basis holds its parent and nothing else it needs is spent.
   */
  private def standing(ctx: BlockchainContext, pools: Map[String, ArbPoolEntry], basis: ArbBasis,
                       pending: ArbPending, reopening: Option[Reopening]): (Map[String, ArbPool], Map[String, At]) = {
    def carried(entry: ArbPoolEntry): Option[(ArbPool, At)] = pending.chains.get(entry.pool.holder)
      .filter(c => c.confirmedId == entry.box.boxId &&
        !c.members.exists(tx => !basis.txIds.contains(tx.id) && tx.inputIds.exists(basis.spent.contains)))
      .flatMap(c => entry.read(ctx, c.tip).map(state => state -> At(Left(c.tip), Some(c.tipTx), c.members)))
    // By the NFT of the box, which the SigmaUSD bank holds third and under which both of its sides are listed
    val byHolder = pools.values.toVector.groupBy(_.pool.holder)
    val successors = basis.created.flatMap { c =>
      c.box.assets.map(_.tokenId).distinct.flatMap(byHolder.getOrElse(_, Vector.empty))
        .flatMap(entry => entry.read(ctx, c.box).map(state => entry.nft -> (state, At(Left(c.box), Some(c.txId)))))
    }.groupBy(_._1).collect { case (nft, Seq(only)) => nft -> only._2 }
    val confirmed = pools.collect {
      case (nft, entry) if !successors.contains(nft) && !basis.spent.contains(entry.box.boxId) &&
        !basis.created.exists(_.box.assets.headOption.exists(_.tokenId == nft)) =>
        nft -> carried(entry).getOrElse(entry.pool -> At(Left(entry.box), None))
    }
    val reopened = reopening.filter(r => basis.txIds.contains(r.parentTxId) && !r.close.inputIds.exists(basis.spent.contains))
      .flatMap(r => r.pool.assets.headOption.flatMap(a => pools.get(a.tokenId))
        .filterNot(entry => successors.contains(entry.nft) || confirmed.contains(entry.nft))
        .flatMap(entry => entry.read(ctx, r.pool).map(state =>
          entry.nft -> (state, At(Left(r.pool), Some(r.close.id), Vector(r.close), Some(r.parentTxId))))))
    val all = successors ++ confirmed ++ reopened
    all.map { case (nft, (state, _)) => nft -> state } -> all.map { case (nft, (_, place)) => nft -> place }
  }

  /** The box `place` names as an input, a confirmed one only when it reads back as its own id. */
  private def input(ctx: BlockchainContext, place: At): InputUTXO = place.box.fold(box => {
    val input = box.toInputUTXO(ctx)
    require(input.id.toString == box.boxId, s"pool box ${box.boxId} reads back as ${input.id}")
    input
  }, identity)

  /**
   * A token/token grid's two legs signed in order: the fill through its token/token pool, carrying `stake` through
   * with the gap added, then the sale of the gap through the ERG pool, which returns the stake's ERG to its script
   * and the sale's ERG to `profitTo`. Fails when a pool box does not read back as the state it was priced on.
   */
  private def gridSigned(ctx: BlockchainContext, wallet: NodeWallet, cycle: ArbMachina.GridCycle, at: Map[String, At],
                         stake: InputUTXO, blockHeight: Int, profitTo: Contract): Try[Vector[SignedTransaction]] = Try {
    val poolBox = input(ctx, at(cycle.fill.swap.pool.nft))
    val fill = MachinaFill.build(ctx, wallet, cycle.fill, poolBox, MachinaFill.Takings.IntoCarry(stake), blockHeight)
    val carry = InputUTXO(fill.getOutputsToSpend.get(1))
    val ergBox = input(ctx, at(cycle.sale.pool.nft))
    val sale = cycle.sale.pool.withBox(ergBox.id.toString).swap(cycle.sale.amountIn, xIn = false)
      .filter(_.amountOut == cycle.sale.amountOut)
      .getOrElse(throw new IllegalStateException(s"pool ${cycle.sale.pool.nft} no longer pays for the gap as priced"))
    val leg = ArbLeg.build(ctx, wallet, sale, ergBox, Seq(carry), stake.contract, blockHeight,
      profit = Some(profitTo -> sale.amountOut))
    val back = InputUTXO(leg.getOutputsToSpend.get(1))
    require(back.value == stake.value && back.tokens.isEmpty && back.contract.ergoTreeHex == stake.contract.ergoTreeHex,
      s"the sale returns ${back.value} nanoERG and ${back.tokens.size} token(s) where the stake was ${stake.value}")
    Vector(fill, leg)
  }

  private final class PoolLegFailed(val nft: String, cause: Throwable)
    extends RuntimeException(cause.getMessage, cause)

  /**
   * `cycle`'s legs signed in order, each pool at the box `at` names and the carry passing from leg to leg at
   * the stake's own script; the last leg returns the carry's ERG less the profit to that script as the next
   * stake, and the profit to `profitTo`. Fails when a pool box does not read back as the state the cycle was
   * priced on.
   */
  private def signed(ctx: BlockchainContext, wallet: NodeWallet, cycle: ArbCycle, at: Map[String, At],
                     stake: InputUTXO, blockHeight: Int, profitTo: Contract): Try[Vector[SignedTransaction]] = Try {
    var carry = stake
    cycle.route.hops.zip(cycle.swaps).zipWithIndex.map { case ((hop, planned), i) =>
      val leg = try {
        val poolBox = input(ctx, at(hop.nft))
        val swap = planned.pool.withBox(poolBox.id.toString).swap(planned.amountIn, planned.xIn)
          .filter(_.amountOut == planned.amountOut)
          .getOrElse(throw new IllegalStateException(s"pool ${hop.nft} no longer fills leg ${i + 1} as priced"))
        val last = i == cycle.legs - 1
        val built = ArbLeg.build(ctx, wallet, swap, poolBox, Seq(carry), stake.contract, blockHeight,
          profit = if (last) Some(profitTo -> cycle.profit) else None)
        carry = InputUTXO(built.getOutputsToSpend.get(1))
        if (last) require(carry.value == stake.value && carry.tokens.isEmpty &&
          carry.contract.ergoTreeHex == stake.contract.ergoTreeHex,
          s"the last leg returns ${carry.value} nanoERG and ${carry.tokens.size} token(s) where the stake was ${stake.value}")
        built
      } catch {
        case scala.util.control.NonFatal(ex) => throw new PoolLegFailed(hop.nft, ex)
      }
      leg
    }
  }
}
