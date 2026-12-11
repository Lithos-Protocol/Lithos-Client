package transactions.batching.tracking

import configs.NodeContext
import lfsm.LFSMHelpers
import lithosdex.LDHelpers
import lithosdex.v2.LD2Scripts
import node.NodeApi
import node.model._
import org.ergoplatform.appkit.ErgoValue
import org.slf4j.LoggerFactory
import play.api.Configuration
import state.synchronization.CanonicalBlockSource
import transactions.ProtocolContracts
import transactions.batching.lithosdex.LD2ArbSource

import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/**
 * Two independent, single-flight followers. Only mining sets the target. A slow scan of public
 * scripts cannot hold up collateral. Readers can only obtain a snapshot for their exact parent.
 * All scans, block reads, queue refills and script initialization run on the tracking dispatcher.
 */
final class CandidateTracker(node: NodeContext, config: Configuration) {
  import CandidateTracker._

  private lazy val core = {
    val n = node.getNetwork
    val c = ProtocolContracts.forNetwork(n)
    new CoreRules(LFSMHelpers.getEmissionNft(n).toString, LFSMHelpers.getEmConfigNft(n).toString,
      LFSMHelpers.getCollatToken(n).toString, LFSMHelpers.getQueueToken(n).toString,
      c.guard.ergoTreeHex, c.collateral.ergoTreeHex, c.gate.ergoTreeHex)
  }
  private lazy val dex = LD2ArbSource.configuredScripts(config, node.getNetwork).map { scripts =>
    val pins = LD2ArbSource.configuredHubIds(config, node.getNetwork).toVector.flatMap(h => Vector(h.poolNft, h.vaultNft)) ++
      Vector(scripts.protocol.settlementNft, LDHelpers.getPoolNFT(node.getNetwork)) ++
      LD2ArbSource.configuredLegacyVenues(config).take(32).map(_._1)
    new MarketRules(pins.map(_.toString).toSet, Set(scripts.fullRange.guard, scripts.cl.guard,
      scripts.order, scripts.streamOrder, scripts.chainOrder, scripts.chainSurplus, scripts.buyLit,
      scripts.rollupFeeBox, scripts.feeAuction).map(_.ergoTreeHex) + LD2Scripts.MewT2TPoolTreeHex)
  }

  private val protocol = new Lane[Protocol]("protocol", () => Some(core), () => node.getNodeApi)
  private val markets = new Lane[Market]("V2", () => dex, () => node.getNodeApi)

  def follow(height: Int, parent: String, includeV2: Boolean, io: ExecutionContext, done: ExecutionContext): Unit =
    if (height > 0 && parent.nonEmpty) {
      protocol.follow(height -> parent, io, done)
      if (includeV2) markets.follow(height -> parent, io, done)
    }

  def at(height: Int, parent: String, wait: FiniteDuration): Option[Protocol] = protocol.at(height -> parent, wait)
  def marketAt(height: Int, parent: String, wait: FiniteDuration): Option[Market] = markets.at(height -> parent, wait)

  /** Remember a standing vault only after its pool's provenance and vault script are verified.
   * Contention or a full quota merely leaves this vault on the normal lookup path. */
  def rememberVault(height: Int, parent: String, id: String, box: IndexedBox): Unit =
    markets.update(height -> parent) { market =>
      if (market.pins.size >= 68 || market.pins.contains(id)) market
      else market.copy(pins = market.pins.updated(id, box.copy(address = "")))
    }
}

object CandidateTracker {
  private val logger = LoggerFactory.getLogger("CandidateTracker")
  private type Tip = (Int, String)
  private[tracking] val MaxPositions = 4096
  private[tracking] val Window = 10
  private[tracking] val PerScript = 96
  private[tracking] val History = 2
  private val MaxReplay = 32
  private val Reseed = 720

  /** Queue entries outside the window retain only R7 and a box ID. */
  final case class Protocol(emission: IndexedBox, config: IndexedBox,
                            collateral: Map[String, IndexedBox], proofs: Map[String, IndexedBox],
                            positions: Map[Long, String], queue: Map[Long, IndexedBox], seek: Int = 0) {
    lazy val head: Long = number(emission.box, 6).get
    lazy val tail: Long = number(emission.box, 7).get
    def window: Vector[IndexedBox] = queue.toVector.sortBy(_._1).map(_._2)
  }

  /** Missing scripts went over quota or could not be read. Never serve a truncated page as complete. */
  final case class Market(pins: Map[String, IndexedBox], trees: Map[String, Vector[IndexedBox]])

  private[tracking] trait Rules[A] {
    def seed(api: NodeApi): A
    def step(state: A, height: Int, txs: Seq[NodeTransaction]): A
    def finish(api: NodeApi, state: A): A = state
    def recent(state: A): Iterator[IndexedBox]
  }

  private[tracking] final case class Version[A](height: Int, headerId: String, value: A, scanned: Int,
                                                previous: Vector[(Int, String, A)]) extends BlockKept[Version[A]] {
    def base: Int = previous.headOption.fold(height)(_._1)
    def idAt(h: Int): Option[String] = if (h == height) Some(headerId) else previous.find(_._1 == h).map(_._2)
    def rolledBackTo(h: Int): Option[Version[A]] =
      if (h == height) Some(this)
      else previous.find(_._1 == h).map { case (_, id, v) => Version(h, id, v, scanned, previous.takeWhile(_._1 < h)) }
    def next(h: Int, id: String, v: A): Version[A] =
      Version(h, id, v, scanned, (previous :+ ((height, headerId, value))).takeRight(History))
  }

  /** Seed against a stationary index, check recent inclusions against canonical block bodies and
   * replay to the requested parent. A fork outside retained history takes this same path. */
  private[tracking] def advance[A](api: NodeApi, rules: Rules[A], before: Option[Version[A]], target: Tip): Version[A] = {
    val source = new CanonicalBlockSource(api)
    val (height, id) = target
    def follow(start: Version[A]): Option[Version[A]] =
      if (start.height == height && start.headerId == id) Some(start)
      else BlockFollow.follow(source, start, height, id, MaxReplay) { (s, header) =>
        val txs = api.blockTransactions(header.id).get
          .filter(b => b.headerId.isEmpty || b.headerId == header.id).get.transactions
        s.next(header.height, header.id, rules.step(s.value, header.height, txs))
      }
    def seed(): Version[A] = {
      val h = api.indexedHeight().get.indexedHeight
      require(h <= height && height - h <= MaxReplay, s"index $h cannot seed $height")
      val base = source.headerAt(h).get.id
      val state = rules.seed(api)
      require(api.indexedHeight().get.indexedHeight == h && source.headerAt(h).get.id == base, "index moved during scan")
      rules.recent(state).filter(_.inclusionHeight > h - PoolTracker.ForkCheckDepth).toVector
        .groupBy(_.inclusionHeight).foreach { case (at, boxes) =>
          require(at <= h, "future inclusion")
          val outputs = api.blockTransactions(source.headerAt(at).get.id).get.get.transactions.iterator
            .flatMap(_.outputs.iterator.map(_.boxId)).toSet
          require(boxes.forall(b => outputs(b.boxId)), "index contains orphaned outputs")
        }
      follow(Version(h, base, state, h, Vector.empty)).get
    }
    val result = before.flatMap(follow).getOrElse(seed())
    result.copy(value = rules.finish(api, result.value))
  }

  private[tracking] final class Lane[A](label: String, rules: () => Option[Rules[A]], api: () => NodeApi) {
    private var current = Option.empty[Version[A]]
    private var target = Option.empty[Tip]
    private var running = Option.empty[Promise[Unit]]
    private var reconcileAt = 0

    def follow(tip: Tip, io: ExecutionContext, done: ExecutionContext): Unit = synchronized {
      target = Some(tip)
      if (running.isEmpty && !matches(tip)) start(tip, io, done, rescan = false)
    }

    def update(tip: Tip)(f: A => A): Unit = synchronized {
      if (running.isEmpty && target.contains(tip) && matches(tip))
        current = current.map(v => v.copy(value = f(v.value)))
    }

    private def matches(tip: Tip): Boolean = current.exists(v => v.height == tip._1 && v.headerId == tip._2)

    private def start(tip: Tip, io: ExecutionContext, done: ExecutionContext, rescan: Boolean): Unit = {
      val promise = Promise[Unit]()
      running = Some(promise)
      val before = if (rescan) None else current
      val work = Try(Future(rules().map(r => advance(api(), r, before, tip)))(io)).fold(Future.failed, identity)
      work.onComplete { result =>
        synchronized {
          running = None
          result match {
            case Success(Some(v)) =>
              if (!rescan || target.contains(tip)) current = Some(v)
              if (before.isEmpty) reconcileAt = tip._1 + Reseed
            case Failure(ex) =>
              logger.warn(s"$label tracking failed at $tip: ${ex.getMessage}")
              if (rescan) reconcileAt = tip._1 + 10
            case _ => ()
          }
          target.foreach { wanted =>
            if (wanted != tip && !matches(wanted)) start(wanted, io, done, rescan = false)
            else if (!rescan && matches(wanted) && wanted._1 >= reconcileAt)
              start(wanted, io, done, rescan = true)
          }
          promise.trySuccess(())
        }
      }(done)
    }

    /** Worker-only bounded wait. Never hold the publication lock during I/O or while waiting. */
    def at(tip: Tip, wait: FiniteDuration): Option[A] = {
      val until = wait.fromNow
      var pending = Option.empty[Future[Unit]]
      do {
        pending = synchronized {
          if (!target.contains(tip)) return None
          if (matches(tip)) return current.map(_.value)
          running.map(_.future)
        }
        if (until.hasTimeLeft()) pending.foreach(f => Try(Await.ready(f, until.timeLeft)))
      } while (pending.nonEmpty && until.hasTimeLeft())
      synchronized { if (target.contains(tip) && matches(tip)) current.map(_.value) else None }
    }
  }

  private def number(box: NodeBox, r: Int): Option[Long] =
    box.additionalRegisters.get(r).filter(_.length <= 22).flatMap(hex => Try(ErgoValue.fromHex(hex).getValue.asInstanceOf[Long]).toOption)

  private def token(api: NodeApi, id: String, count: Int, offset: Int = 0): Seq[IndexedBox] = {
    val page = api.unspentBoxesByTokenId(id, Paging(offset, count), SortDirection.Asc, MempoolOptions.ConfirmedOnly).get
    require(page.size <= count, "oversized token page")
    page
  }

  private def unique(api: NodeApi, id: String): IndexedBox = {
    val found = token(api, id, 2)
    require(found.size == 1 && found.head.assets.exists(a => a.tokenId == id && a.amount == 1L), s"missing or ambiguous NFT $id")
    found.head
  }

  private def indexed(b: NodeBox, h: Int): IndexedBox = IndexedBox(b, "", h, 0L)

  private[tracking] final class CoreRules(em: String, cfg: String, coll: String, q: String,
                                          guard: String, live: String, gate: String) extends Rules[Protocol] {
    private def one(b: IndexedBox, id: String): Boolean =
      b.assets.headOption.exists(a => a.tokenId == id && a.amount == 1)
    private def position(b: IndexedBox): Option[Long] =
      if (one(b, q) && b.ergoTree == gate) number(b.box, 7) else None
    private def compact(b: IndexedBox, tree: String): IndexedBox =
      b.copy(box = b.box.copy(ergoTree = tree), address = "")

    def recent(s: Protocol): Iterator[IndexedBox] =
      Iterator(s.emission, s.config) ++ s.collateral.valuesIterator ++ s.proofs.valuesIterator ++ s.queue.valuesIterator

    def seed(api: NodeApi): Protocol = {
      val emission = unique(api, em)
      val config = unique(api, cfg)
      val carriers = token(api, coll, 202)
      require(carriers.size < 202, "too many collateral carriers")
      var state = Protocol(emission, config, Map.empty, Map.empty, Map.empty, Map.empty)
      carriers.foreach(b => state = insert(state, b))
      // Never materialize the tail. A very long queue can degrade to a sparse bounded index.
      var offset = 0
      var more = state.head < state.tail
      while (more && offset < MaxPositions) {
        val page = token(api, q, 256, offset)
        page.foreach(b => state = insert(state, b))
        offset += page.size
        more = page.size == 256
      }
      checked(state)
    }

    private def insert(s: Protocol, b: IndexedBox): Protocol = {
      if (one(b, em)) s.copy(emission = b)
      else if (one(b, cfg)) s.copy(config = b)
      else if (one(b, coll) && b.ergoTree == live && b.box.additionalRegisters.ordered.size >= 5)
        s.copy(collateral = s.collateral.updated(b.boxId, compact(b, live)))
      else if (one(b, coll) && b.ergoTree == gate && b.box.additionalRegisters.ordered.size == 1)
        s.copy(proofs = s.proofs.updated(b.boxId, compact(b, gate)))
      else position(b).fold(s) { p =>
        if (p < s.head || p - s.head >= MaxPositions) s
        else s.copy(positions = s.positions.updated(p, b.boxId),
          queue = if (p - s.head < Window) s.queue.updated(p, compact(b, gate)) else s.queue)
      }
    }

    private def checked(s: Protocol): Protocol = {
      require(one(s.emission, em) && s.emission.ergoTree == guard && one(s.config, cfg) &&
        s.config.box.additionalRegisters.ordered.size >= 4, "invalid emission/config successor")
      require(s.head >= 0 && s.tail >= s.head && s.collateral.size <= 100 && s.proofs.size <= 100, "protocol bounds")
      s
    }

    def step(start: Protocol, height: Int, txs: Seq[NodeTransaction]): Protocol = {
      var s = start
      val spent = scala.collection.mutable.HashSet.empty[String]
      txs.foreach { tx =>
        tx.inputs.foreach { in =>
          val id = in.boxId
          spent += id
          if (s.collateral.contains(id)) s = s.copy(collateral = s.collateral - id)
          if (s.proofs.contains(id)) s = s.copy(proofs = s.proofs - id)
        }
        tx.outputs.foreach { b => if (b.assets.nonEmpty) s = insert(s, indexed(b, height)) }
      }
      require(!spent(s.emission.boxId) && !spent(s.config.boxId), "missing protocol successor")
      val head = s.head
      val tail = s.tail
      val removed = s.positions.iterator.collect {
        case (p, id) if p < head || p >= tail || spent(id) => p
      }.toVector
      checked(s.copy(positions = s.positions -- removed, queue = s.queue -- removed))
    }

    override def finish(api: NodeApi, state: Protocol): Protocol = {
      val head = state.head
      val size = math.min(Window.toLong, state.tail - head).toInt
      var s = state
      // A recreated head may be far beyond the oldest page. Seek one page per parent
      // on a gap, storing only hints. Even these IDs must pass the direct UTXO check below.
      if ((0 until size).exists(i => !s.positions.contains(head + i))) {
        Try(token(api, q, 256, s.seek)).foreach { page =>
          var ids = s.positions
          page.foreach { b => position(b).filter(p => p >= head && p < state.tail && p - head < MaxPositions)
            .foreach(p => if (!ids.contains(p)) ids = ids.updated(p, b.boxId)) }
          val next = if (page.size < 256 || s.seek > Int.MaxValue - 512) 0 else s.seek + 256
          s = s.copy(positions = ids, seek = next)
        }
      }
      (0 until size).foreach { i =>
        val p = head + i
        if (!s.queue.contains(p)) s.positions.get(p).foreach { id =>
          api.boxById(id).foreach { candidate =>
            candidate.filter(_.boxId == id).map(indexed(_, 0)).filter(b => position(b).contains(p)) match {
              case Some(b) => s = insert(s, b)
              case None => s = s.copy(positions = s.positions - p)
            }
          }
        }
      }
      s
    }
  }

  /** Script buckets are independent. Overflow disables only that bucket until reconciliation.
   * A shared tree string, per-script payload limit and two prior versions bound retained memory. */
  private[tracking] final class MarketRules(pins: Set[String], scripts: Set[String]) extends Rules[Market] {
    private val trees = scripts.iterator.map(t => t -> t).toMap
    private def weight(b: IndexedBox): Int =
      320 + b.assets.size * 160 + b.box.additionalRegisters.values.valuesIterator.map(_.length + 64).sum
    private def fits(page: Vector[IndexedBox]): Boolean =
      page.size <= PerScript && page.iterator.map(weight).sum <= 128 * 1024
    private def compact(b: IndexedBox, tree: String): IndexedBox =
      b.copy(box = b.box.copy(ergoTree = tree), address = "")
    def recent(s: Market): Iterator[IndexedBox] = s.pins.valuesIterator ++ s.trees.valuesIterator.flatten

    def seed(api: NodeApi): Market = {
      val nft = pins.toVector.flatMap(id => Try(unique(api, id)).toOption.map(id -> _)).toMap
      val pages = scripts.toVector.flatMap { tree =>
        api.unspentBoxesByErgoTree(tree, Paging(0, PerScript + 1), SortDirection.Asc, MempoolOptions.ConfirmedOnly)
          .toOption.filter(_.size <= PerScript).map(_.toVector).filter(fits)
          .filter(_.forall(_.ergoTree == tree)).map(page => tree -> page.map(compact(_, tree)))
      }.toMap
      Market(nft, pages)
    }

    def step(s: Market, height: Int, txs: Seq[NodeTransaction]): Market = {
      val spent = txs.iterator.flatMap(_.inputs.iterator.map(_.boxId)).toSet
      var nft = s.pins.filterNot(e => spent(e._2.boxId))
      var pages = s.trees.map { case (tree, page) => tree -> page.filterNot(b => spent(b.boxId)) }
      val additions = scala.collection.mutable.Map.empty[String, Vector[IndexedBox]]
      txs.foreach(_.outputs.foreach { b =>
        if (!spent(b.boxId)) {
          b.assets.foreach { a =>
            if (a.amount == 1L && s.pins.get(a.tokenId).exists(old => spent(old.boxId)))
              nft = nft.updated(a.tokenId, indexed(b, height))
          }
          trees.get(b.ergoTree).filter(pages.contains).foreach { tree =>
            val added = additions.getOrElse(tree, Vector.empty)
            if (added.size + pages(tree).size >= PerScript) pages -= tree
            else additions.update(tree, added :+ compact(indexed(b, height), tree))
          }
        }
      })
      additions.foreach { case (tree, newer) => pages.get(tree).foreach { old =>
        val next = old ++ newer
        if (fits(next)) pages = pages.updated(tree, next) else pages -= tree
      }}
      Market(nft, pages)
    }
  }
}
