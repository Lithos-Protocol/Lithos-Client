package stats

import akka.actor.ActorSystem
import api.LDPoolIndex
import configs.{Contexts, NodeContext}
import lithosdex.v2.{LD2Scripts, LD2Swaps}
import node.MutationConversions._
import node.NodeApi
import node.model.{IndexedBox, Paging}
import org.ergoplatform.appkit.BlockchainContext
import play.api.Configuration
import transactions.batching.lithosdex.{LD2ArbSource, LDBoxes}

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{ConcurrentHashMap, TimeUnit, TimeoutException}
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Try}

/** Reads every V2 pool the stats keep, one after another. A pool whose read fails costs that pool alone. */
trait V2StatsSource {
  def readAll(): Map[String, Try[V2PoolStats]]
}

object NodeV2StatsSource {
  /** The hub and the deepest full-range pools, then the deepest CL positions. */
  final val MaxPools: Int = 32
  final val PageSize: Int = 200
  final val ActivityLimit: Int = 50
  private final val MaxFacts: Int = 8192
  private final val MaxTimes: Int = 4096
  // Two minutes a block: a point whose header was not read yet is placed from the tip's
  private final val BlockMs: Long = 120000L
}

/**
 * Reads each V2 pool's lineage from the node's token index under the V1 rules: newest first, at
 * most `historyPages` pages, stopping at the state before the longest range, each pool within the
 * refresh budget. A lineage read in full before is extended from its newest box. Kept in memory
 * only: a restart reads again, and nothing is written to the stats database.
 */
@Singleton
class NodeV2StatsSource @Inject()(node: NodeContext, index: LDPoolIndex, config: Configuration,
                                  cache: StatsCache) extends V2StatsSource {
  import NodeV2StatsSource._
  private val settings = cache.settings.dex
  private lazy val scriptsOpt = LD2ArbSource.configuredScripts(config, node.getNetwork)
  private lazy val hubIdsOpt  = LD2ArbSource.configuredHubIds(config, node.getNetwork)
  private def enabled: Boolean = configs.LD2ClientConfig(config).enabled

  private val lineages = new ConcurrentHashMap[String, (Vector[V2PoolState], Boolean)]()
  private val facts    = new ConcurrentHashMap[String, V2TxFacts]()
  private val times    = scala.collection.concurrent.TrieMap.empty[Int, Long]
  private val decimals = scala.collection.concurrent.TrieMap.empty[String, Int]

  override def readAll(): Map[String, Try[V2PoolStats]] =
    if (!enabled) Map.empty
    else scriptsOpt.fold(Map.empty[String, Try[V2PoolStats]]) { scripts =>
      node.getClient.execute { ctx =>
        val api = node.getNodeApi
        val indexed = api.indexedHeight().get
        val tip = indexed.indexedHeight
        require(tip == indexed.fullHeight, "node index has not caught up to the full chain")
        val pools = targets(ctx, scripts)
        val stamp = timestamps(api, tip)
        pools.map(p => p.id.toString -> Try(read(ctx, api, scripts, p, tip, stamp))).toMap
      }
    }

  private def targets(ctx: BlockchainContext, scripts: LD2Scripts.Compiled): Vector[LD2Swaps.Pool] = {
    def depth(p: LD2Swaps.Pool): BigInt = BigInt(p.reserves.realX) * BigInt(p.reserves.realY)
    val hub = hubIdsOpt.flatMap(index.v2Hub(ctx, scripts, _).get).toVector
    val (full, _) = index.v2FullRanges(ctx, scripts).get
    val (cl, _)   = index.v2Positions(ctx, scripts).get
    val ordered = hub ++ full.sortBy(p => -depth(p)) ++ cl.sortBy(p => -depth(p))
    ordered.foldLeft(Vector.empty[LD2Swaps.Pool])((acc, p) => if (acc.exists(_.id == p.id)) acc else acc :+ p)
      .take(MaxPools)
  }

  /**
   * Every chart's point heights are multiples of its bucket, the same for every pool, so headers are
   * read once a pass and kept. One not read yet is placed from the tip at two minutes a block.
   */
  private def timestamps(api: NodeApi, tip: Int): Int => Option[Long] = {
    val wanted = (V2PoolHistory.Ranges.values.flatMap { case (blocks, bucket) =>
      val last = (tip / bucket) * bucket
      (0 until blocks / bucket).map(k => last - k * bucket)
    } ++ Seq(tip)).filter(_ > 0).toVector.distinct.filterNot(times.contains).sortBy(h => -h)
      .take(settings.timestampLookups)
    if (times.size > MaxTimes) {
      val floor = tip - V2PoolHistory.LongestRange - 1
      times.keys.filter(_ < floor).foreach(times.remove)
    }
    LDBoxes.timestampsAt(api, wanted).foreach { case (h, t) => times.put(h, t) }
    val tipTime = times.get(tip)
    h => times.get(h).orElse(tipTime.map(t => t - (tip - h).toLong * BlockMs))
  }

  private def read(ctx: BlockchainContext, api: NodeApi, scripts: LD2Scripts.Compiled, pool: LD2Swaps.Pool,
                   tip: Int, stamp: Int => Option[Long]): V2PoolStats = {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.refreshBudgetMs)
    def inBudget(): Unit = if (System.nanoTime() - deadline >= 0) throw new TimeoutException("V2 pool stats budget exceeded")
    val poolId = pool.id.toString
    val cl     = pool.isCL
    val tree   = (if (cl) scripts.cl.guard else scripts.fullRange.guard).ergoTreeHex
    val lo     = math.max(0, tip - V2PoolHistory.LongestRange)
    val (states, complete) = lineage(ctx, api, scripts, poolId, tree, lo, inBudget _)
    require(states.nonEmpty, s"no indexed history for V2 pool $poolId")
    lineages.put(poolId, states -> complete)

    val moves  = V2PoolHistory.transitions(states, cl)
    val tokenX = pool.tokenX.fold("ERG")(_.toString)
    val tokenY = pool.tokenY.toString
    val decX   = pool.tokenX.fold(9)(id => decimalsOf(api, id.toString))
    val decY   = decimalsOf(api, tokenY)
    val shown  = moves.takeRight(ActivityLimit)
    shown.foreach { m => if (!facts.containsKey(m.txId)) { inBudget(); txFacts(api, scripts, m.txId).foreach(facts.put(m.txId, _)) } }
    if (facts.size > MaxFacts) facts.clear()
    val prices = V2PoolHistory.Ranges.keys.map(r =>
      r -> V2PoolHistory.series(poolId, r, states, moves, tip, complete, decX, decY, stamp)).toMap
    val (vol, fees, swaps, partial) = V2PoolHistory.day(states, moves, tip, complete)
    V2PoolStats(poolId, tip, lo, complete, decX, decY, prices,
      V2PoolHistory.activity(shown, tokenX, tokenY, ActivityLimit, id => Option(facts.get(id))), vol, fees, swaps, partial,
      V2PoolHistory.timeInRangePct(states, tip, cl))
  }

  /**
   * The pool's states from the window's predecessor to its newest confirmed box. A lineage read in
   * full last pass is extended from the box it ended on; one that was not is read again.
   */
  private def lineage(ctx: BlockchainContext, api: NodeApi, scripts: LD2Scripts.Compiled, poolId: String,
                      tree: String, lo: Int, inBudget: () => Unit): (Vector[V2PoolState], Boolean) = {
    val prior = Option(lineages.get(poolId)).filter(_._2).map(_._1)
    val known = prior.fold(Map.empty[String, Long])(_.map(s => s.boxId -> s.globalIndex).toMap)
    var loaded = Vector.empty[V2PoolState]
    var pages = 0
    var exhausted = false
    var joinedAt: Option[Long] = None
    var previousIndex = Long.MaxValue
    while (pages < settings.historyPages && !exhausted && joinedAt.isEmpty && !loaded.exists(_.height < lo)) {
      inBudget()
      val page = api.boxesByTokenId(poolId, Paging(pages * PageSize, PageSize)).get
      require(page.items.size <= PageSize, "pool history page exceeded its requested size")
      page.items.iterator.takeWhile(_ => joinedAt.isEmpty).foreach { box =>
        require(box.globalIndex < previousIndex, "pool history order changed during paging")
        previousIndex = box.globalIndex
        if (known.contains(box.boxId)) joinedAt = Some(box.globalIndex)
        else if (box.ergoTree.equalsIgnoreCase(tree)) loaded :+= state(ctx, scripts, box)
      }
      exhausted = page.items.size < PageSize
      pages += 1
    }
    val fresh = loaded.sortBy(s => (s.height, s.globalIndex))
    joinedAt match {
      case Some(at) => (trim(prior.get.filter(_.globalIndex <= at) ++ fresh, lo), true)
      case None =>
        val before = fresh.filter(_.height < lo).lastOption
        (before.toVector ++ fresh.filter(_.height >= lo), exhausted || before.isDefined)
    }
  }

  /** The window and the one state before it, no more than a full read would hold. */
  private def trim(states: Vector[V2PoolState], lo: Int): Vector[V2PoolState] = {
    val before = states.filter(_.height < lo).lastOption
    (before.toVector ++ states.filter(_.height >= lo)).takeRight(settings.historyPages * PageSize)
  }

  private def state(ctx: BlockchainContext, scripts: LD2Scripts.Compiled, box: IndexedBox): V2PoolState = {
    val pool = LD2Swaps.parse(box.toInputUTXO(ctx), scripts).get
    val r = pool.reserves
    V2PoolState(box.inclusionHeight, box.globalIndex, box.boxId, box.box.transactionId,
      r.realX, r.realY, r.virtualX, r.virtualY, pool.balances(0), pool.balances(1),
      if (pool.isCL) 0L else pool.hubAccounting._3,
      if (pool.isCL) 0L else pool.input.tokens.last.amount,
      pool.policy)
  }

  /**
   * What a transaction's inputs say about how it reached the pool. Inside a settlement: a chained
   * order, a stream, a protected order, or none at all, an arbitrage. Outside one: a public order's
   * fill, or a direct spend.
   */
  private def txFacts(api: NodeApi, scripts: LD2Scripts.Compiled, txId: String): Option[V2TxFacts] =
    api.indexedTransactionById(txId).toOption.flatten.map { tx =>
      val settlementNft = scripts.protocol.settlementNft.toString
      def under(tree: String) = tx.inputs.filter(_.ergoTree.equalsIgnoreCase(tree))
      val settled = tx.inputs.exists(_.assets.exists(_.tokenId.equalsIgnoreCase(settlementNft)))
      val chains  = under(scripts.chainOrder.ergoTreeHex)
      val streams = under(scripts.streamOrder.ergoTreeHex)
      val orders  = under(scripts.order.ergoTreeHex)
      val customers = chains ++ streams ++ orders
      val via =
        if (settled) {
          if (chains.nonEmpty) "CHAIN" else if (streams.nonEmpty) "STREAM" else if (orders.nonEmpty) "PROTECTED" else "ARB"
        } else if (customers.nonEmpty) "PUBLIC_ORDER" else "DIRECT"
      V2TxFacts(via, if (customers.size == 1) Some(customers.head.boxId) else None, tx.timestamp)
    }

  private def decimalsOf(api: NodeApi, tokenId: String): Int =
    decimals.getOrElse(tokenId, {
      val d = api.tokenById(tokenId).get.map(_.decimals).getOrElse(0)
      require(d >= 0 && d <= 255, "invalid token decimals")
      decimals.put(tokenId, d)
      d
    })
}

object V2PoolStatsRefresh {
  final case class Flight(owner: UUID, startedAt: Long, startedNanos: Long,
                          result: Future[Map[String, Try[V2PoolStats]]])
}

/** One read slot for every V2 pool, on the stats read dispatcher, as the verified V1 pools have. */
@Singleton
class V2PoolStatsRefresh(source: V2StatsSource, worker: ExecutionContext) {
  @Inject def this(source: V2StatsSource, system: ActorSystem) =
    this(source, system.dispatchers.lookup(Contexts.key(Contexts.StatsRead)))
  import V2PoolStatsRefresh._
  private val active = new AtomicReference[Flight]()

  def busy: Boolean = active.get() != null

  def start(owner: UUID): Boolean = {
    val promise = Promise[Map[String, Try[V2PoolStats]]]()
    val flight = Flight(owner, System.currentTimeMillis(), System.nanoTime(), promise.future)
    if (!active.compareAndSet(null, flight)) false
    else {
      Try(worker.execute(new Runnable {
        override def run(): Unit = promise.complete(Try(source.readAll()))
      })).failed.foreach(ex => promise.tryComplete(Failure(ex)))
      true
    }
  }

  def takeCompleted(): Option[(Flight, Try[Map[String, Try[V2PoolStats]]])] = Option(active.get()).flatMap { flight =>
    flight.result.value.flatMap { result =>
      if (active.compareAndSet(flight, null)) Some(flight -> result) else None
    }
  }
}
