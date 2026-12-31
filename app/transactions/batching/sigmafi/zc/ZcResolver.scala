package transactions.batching.sigmafi.zc

import configs.NodeContext
import node.NodeApi
import node.model.{IndexedBox, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.BlockchainContext
import scorex.crypto.hash.Blake2b256
import transactions.batching.sigmafi.SigmaFiBoxes

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import javax.inject.{Inject, Singleton}
import scala.util.Try

/** How many node reads one request may still make. Shared by every lookup the request runs. */
final class ZcBudget(reads: Int) {
  private val left = new AtomicInteger(reads)
  def take(): Boolean = left.getAndUpdate(n => if (n > 0) n - 1 else 0) > 0
  def remaining: Int = left.get()
}

object ZcBudget {
  def none: ZcBudget = new ZcBudget(0)
}

/**
 * What the tracker cannot know about a box it did not see made: the mint behind a bond asset, share or receipt it
 * seeded (`origin`), the script behind a party hash (`script`), and the first box of an offer's or ask's chain
 * (`chainRoot`). Each comes from the node's index, at most one read per call against the caller's [[ZcBudget]], and is
 * kept: an origin or a chain once its block is [[Settled]] deep, a script for good. A lookup that finds nothing is
 * kept too, for [[RetryBlocks]] blocks, so repeated requests for a spammer's box cost one read per window.
 *
 * Every map is bounded: past its cap an entry is dropped at random, which costs at most one more read later.
 */
@Singleton
final class ZcResolver(api: () => NodeApi, tracker: ZcTracker, maxEntries: Int = ZcResolver.MaxEntries,
                       maxScriptChars: Long = ZcResolver.MaxScriptChars) {

  @Inject def this(nodeContext: NodeContext, tracker: ZcTracker) = this(() => nodeContext.getNodeApi, tracker)

  import ZcResolver._

  private val origins = new ConcurrentHashMap[String, ZcOrigin]()
  /** Origins younger than [[Settled]] blocks, tagged with the book block `(height, headerId)` they were read at. */
  private val unsettledOrigins = new ConcurrentHashMap[String, (Int, String, ZcOrigin)]()
  private val scripts = new ConcurrentHashMap[String, String]()
  private val scriptChars = new AtomicLong(0L)
  private val scriptLock = new Object
  /** Serialized ErgoBox bytes verified against their box id, for offer ask-origin/share-mint and Dutch-mint proofs. */
  private val serialized = new ConcurrentHashMap[String, Array[Byte]]()
  private val serializedBytes = new AtomicLong(0L)
  private val bytesLock = new Object
  /** Settled bond repayment by bond box id; serialized bytes share the bounded `serialized` cache. */
  private val settledBonds = new ConcurrentHashMap[String, java.lang.Long]()
  /** A box's chain root, and an ERG offer chain's first capital. */
  private val roots = new ConcurrentHashMap[String, (String, Long)]()
  /** What was looked up and not found, to the height it may be tried again. */
  private val missing = new ConcurrentHashMap[String, Int]()
  /** Node reads made, for specs and the audit's cost figures. */
  val reads = new AtomicLong(0L)
  private val learned = new AtomicLong(0L)

  /** Moves whenever an origin or a script is newly kept, so anything derived from the cache knows to rebuild. */
  def generation: Long = learned.get()

  private def height: Int = tracker.view.map(_.book.height).getOrElse(0)

  private def tried(key: String): Boolean = Option(missing.get(key)).exists(_ > height)

  private def miss(key: String, blocks: Int = RetryBlocks): Unit = {
    val h = height
    val wasTried = Option(missing.get(key)).exists(_ > h)
    bound(missing)
    missing.put(key, h + blocks)
    if (!wasTried && (key.startsWith("s:") || key.startsWith("b:"))) learned.incrementAndGet()
  }

  private def bound[K, V](m: ConcurrentHashMap[K, V]): Unit = if (m.size >= maxEntries) {
    val it = m.keySet().iterator()
    var drop = maxEntries / 8 + 1
    while (it.hasNext && drop > 0) { it.next(); it.remove(); drop -= 1 }
  }

  /** One node read against `budget`; a failed or refused read is None, never an exception. */
  private def read[A](budget: ZcBudget)(f: NodeApi => Try[A]): Option[A] =
    if (!budget.take()) None
    else {
      reads.incrementAndGet()
      Try(f(api())).toOption.flatMap(r => Option(r)).flatMap(_.toOption)
    }

  // ─── origins ───────────────────────────────────────────────────────────────

  /** The mint of `token` from the tracker or the cache, with no read. */
  def knownOrigin(token: String): Option[ZcOrigin] =
    tracker.view.flatMap(_.origin(token))
      .orElse(Option(origins.get(token)))
      .orElse {
        Option(unsettledOrigins.get(token)).flatMap { case entry @ (atHeight, atHeaderId, o) =>
          if (tracker.view.exists(_.book.idAt(atHeight).contains(atHeaderId))) Some(o)
          else { unsettledOrigins.remove(token, entry); None }
        }
      }

  /** Whether the mint of `token` was looked up lately and not found. */
  def unproven(token: String): Boolean = tried("o:" + token)

  /**
   * The mint of `token`: the box whose id it is, spent under an `Order`, `PricedOrder`, share mint request or
   * `WrapMint`. Anyone can mint a token by another path only with another id, so a spent minter box of that id is the
   * proof. None when unproven, or when the budget is spent first.
   */
  def origin(token: String, budget: ZcBudget): Option[ZcOrigin] =
    knownOrigin(token).orElse {
      val key = "o:" + token
      if (tried(key)) None
      else {
        // Snapshot the canonical tip BEFORE querying the node index so a concurrent reorg during the HTTP read
        // can never tag an orphaned branch's origin with the replacement branch's canonical header.
        val viewBefore = tracker.view
        read(budget)(_.indexedBoxById(token)) match {
          case None => None
          case Some(found) => found.flatMap(minted) match {
            case Some(o) =>
              val settled = o.height.exists { oh =>
                viewBefore.exists(vb => vb.book.height - oh >= Settled &&
                  tracker.view.exists(_.book.idAt(vb.book.height).contains(vb.book.headerId)))
              }
              if (settled) {
                bound(origins)
                unsettledOrigins.remove(token)
                if (origins.put(token, o) == null) learned.incrementAndGet()
              } else {
                for {
                  vb <- viewBefore
                  va <- tracker.view
                  if va.book.height == vb.book.height && va.book.headerId == vb.book.headerId &&
                    o.height.exists(_ <= vb.book.height)
                } {
                  bound(unsettledOrigins)
                  if (unsettledOrigins.put(token, (vb.book.height, vb.book.headerId, o)) == null)
                    learned.incrementAndGet()
                }
              }
              Some(o)
            case None =>
              // Unspent, it may be spent by a mint still in the mempool, which the next block can prove
              miss(key, if (found.exists(_.spentTransactionId.isEmpty)) 1 else RetryBlocks)
              None
          }
        }
      }
    }

  /** Box `boxId` as the tracker holds it, confirmed or made in the mempool, with no read. */
  private def tracked(boxId: String): Option[NodeBox] = tracker.view.flatMap(v =>
    v.book.entry(boxId).map(_.record.box).orElse(v.mempool.flatMap(_.read.get(boxId)).map(_.record.box)))

  // ─── scripts ───────────────────────────────────────────────────────────────

  /** The script behind `hash` from the tracker or the cache, with no read. */
  def knownScript(hash: String): Option[String] = tracker.script(hash).orElse(Option(scripts.get(hash)))

  /**
   * Whether `record`'s named script is disclosed, from what is already known: Some(true) found, Some(false) its
   * creating transaction was read and does not carry it, None not looked up. A box naming no script discloses nothing
   * it needs to.
   */
  def knownDisclosed(record: ZcRecord): Option[Boolean] = record.scriptHash match {
    case None => Some(true)
    case Some(h) if knownScript(h).isDefined => Some(true)
    case Some(_) if tried("s:" + record.boxId) => Some(false)
    case _ => None
  }

  /**
   * Whether a matcher leaves `record` out, from what is already known: its script is undisclosed or too long for the boxes
   * a match pays it in, or an ask's token has no proof to show. It then keeps no counterparty from a box that can be served.
   */
  def passedOver(record: ZcRecord): Boolean = knownDisclosed(record).contains(false) ||
    record.scriptHash.flatMap(knownScript).exists(t => ZcSizing.unserved(record, t.length / 2)) || (record match {
      case a: ZcAsk => tried("b:" + a.token.tokenId)
      case _ => false
    })

  /**
   * The script `record` names by hash: from the box's creating transaction (variable 64 on any input, then every
   * input and output tree), for a bond or a vault on sale, also the fill that minted its asset, which paid the borrower, and for a series' slot,
   * also those of the slots it came from. None when none discloses it: zcs1 batchers then skip the box.
   */
  def script(record: ZcRecord, pending: Boolean, budget: ZcBudget): Option[String] =
    record.scriptHash.flatMap { hash =>
      knownScript(hash).orElse {
        val key = "s:" + record.boxId
        if (tried(key)) None
        else carried(record.box.transactionId, pending, budget).flatMap { fromBox =>
          val fromFill = record match {
            case b: ZcBond if !fromBox.contains(hash) =>
              knownOrigin(b.asset).flatMap(o => carried(o.txId, o.height.isEmpty, budget))
            case s: ZcSeriesSlot if !fromBox.contains(hash) && !pending => slotHistory(s, hash, budget)
            // A vault on sale moves with every purchase, and not every buyer discloses the borrower again
            case s: ZcSettlement if !fromBox.contains(hash) => origin(s.asset, budget) match {
              case Some(o) => carried(o.txId, o.height.isEmpty, budget)
              case None => if (tried("o:" + s.asset)) Some(Map.empty[String, String]) else None
            }
            case _ => Some(Map.empty[String, String])
          }
          val found = fromBox.get(hash).orElse(fromFill.flatMap(_.get(hash)))
          found.foreach(tree => remember(Map(hash -> tree)))
          // Only a confirmed lookup that read everything it needed proves the script undisclosed
          if (!pending && found.isEmpty && fromFill.isDefined) miss(key)
          found
        }
      }
    }

  /**
   * The borrower's script behind `slot`, by hash, from the transactions that made the slots it came from, or the fill that
   * minted the bond one of them held. Empty when none carries it, and None when a read was refused before that was known.
   */
  private def slotHistory(slot: ZcSeriesSlot, hash: String, budget: ZcBudget): Option[Map[String, String]] = {
    def viaFill(s: ZcSeriesSlot): Option[Map[String, String]] = s.asset match {
      case None => Some(Map.empty)
      case Some(asset) => origin(asset, budget) match {
        case Some(o) => carried(o.txId, o.height.isEmpty, budget)
        case None => if (tried("o:" + asset)) Some(Map.empty) else None
      }
    }
    def along(s: ZcSeriesSlot, hops: Int): Option[Map[String, String]] = viaFill(s).flatMap { found =>
      if (found.contains(hash) || hops == 0) Some(found)
      else read(budget)(_.indexedTransactionById(s.box.transactionId)).flatten.flatMap { tx =>
        tx.inputs.flatMap(i => ZcBoxes.read(i.box)).collectFirst { case p: ZcSeriesSlot if p.marker == s.marker => p } match {
          case None => Some(Map.empty[String, String])
          case Some(before) => carried(before.box.transactionId, pending = false, budget)
            .flatMap(c => if (c.contains(hash)) Some(c) else along(before, hops - 1))
        }
      }
    }
    along(slot, MaxSlotHops)
  }

  /**
   * The scripts a transaction carries, by hash: None when the node could not be asked OR does not have the
   * transaction (e.g. a mempool tx that just confirmed, or an indexed tx not yet flushed), so a transient miss
   * never poisons the negative cache.
   *
   * Pending mempool transactions are fetched at most once per `txId` (their Var(64) disclosures and output trees are
   * immutable for a given `txId`), remembered into `scripts`, and marked under a separate `"pt:"` key so repeated
   * outputs or repeated `/asks`/`/offers` reads never re-fetch the same mempool tx, while confirmed lookups still
   * read `indexedTransactionById` (which includes input trees) once the transaction confirms.
   */
  private def carried(txId: String, pending: Boolean, budget: ZcBudget): Option[Map[String, String]] = {
    val pendingKey = "pt:" + txId
    if (pending && tried(pendingKey)) Some(Map.empty)
    else {
      val answered: Option[(Seq[Map[String, String]], Seq[String], Set[String])] =
        if (pending) read(budget)(_.unconfirmedTransactionById(txId)).flatten.map { tx =>
          val needed = tx.outputs.flatMap(b => ZcBoxes.read(b)).flatMap(_.scriptHash).toSet
          (tx.inputs.map(_.spendingProof.extension), tx.outputs.map(_.ergoTree), needed)
        }
        else read(budget)(_.indexedTransactionById(txId)).flatten
          .map(tx => (tx.inputs.flatMap(_.spendingProof.map(_.extension)),
            (tx.inputs ++ tx.outputs).map(_.box.ergoTree), Set.empty[String]))
      answered.map { case (exts, trees, pendingNeeded) =>
        val disclosed = exts.flatMap(_.get(ZcTx.DisclosureVar).toSeq.flatMap(ZcBoxes.disclosedTrees))
        val found = (disclosed ++ trees)
          .filter(_.length <= ZcTx.MaxScriptChars)
          .flatMap(t => Try(Hex.toHexString(Blake2b256.hash(Hex.decode(t)))).toOption.map(_ -> t.toLowerCase)).toMap
        if (pending) {
          // Cache every script named by a ZC box this pending tx creates before marking pt:txId tried,
          // so multi-output pending txs (e.g. partial offer fill creating offer continuation + bond) resolve all boxes.
          remember(found.filter { case (h, _) => pendingNeeded.contains(h) })
          miss(pendingKey)
        }
        found
      }
    }
  }

  /** Keeps `found`, scripts by their own hashes, read from a transaction the caller holds. */
  def learn(found: Map[String, String]): Unit = remember(found)

  /** Keeps `found`, first dropping scripts no tracked box names when it would not fit, then everything if still full. */
  private def remember(found: Map[String, String]): Unit = if (found.nonEmpty) scriptLock.synchronized {
    found.foreach { case (h, t) =>
      if (!scripts.containsKey(h)) {
        if (scriptChars.get() + t.length > maxScriptChars) {
          val named = tracker.book.map(_.byParty).getOrElse(Map.empty)
          val it = scripts.entrySet().iterator()
          while (it.hasNext) {
            val e = it.next()
            if (!named.contains(e.getKey)) { it.remove(); scriptChars.addAndGet(-e.getValue.length.toLong) }
          }
          if (scriptChars.get() + t.length > maxScriptChars) { scripts.clear(); scriptChars.set(0L) }
        }
        if (scripts.putIfAbsent(h, t) == null) {
          scriptChars.addAndGet(t.length.toLong)
          learned.incrementAndGet()
        }
      }
    }
  }

  // ─── serialized box bytes ──────────────────────────────────────────────────

  /** Serialized bytes of `boxId` from the cache, with no read. */
  def knownBoxBytes(boxId: String): Option[Array[Byte]] = Option(serialized.get(boxId))

  /**
   * Serialized ErgoBox bytes of `boxId` (an order minting a bond asset or a share mint request), verified so
   * `blake2b256(bytes) == boxId`. Cached under `maxScriptChars` bytes; a box not found is negative-cached. One whose
   * mint is still in the mempool is taken from the tracker, and not cached.
   */
  def boxBytes(boxId: String, ctx: BlockchainContext, budget: ZcBudget): Option[Array[Byte]] =
    knownBoxBytes(boxId).orElse {
      val key = "b:" + boxId
      if (tracker.view.flatMap(_.origin(boxId)).exists(_.height.isEmpty)) tracked(boxId).flatMap(verifiedBytes(_, ctx))
      else if (tried(key)) None
      else read(budget)(_.indexedBoxById(boxId)) match {
        case None => None
        case Some(found) =>
          val verified = found.filter(_.spentTransactionId.isDefined).filter(_.box.boxId == boxId).flatMap(b => verifiedBytes(b.box, ctx))
          verified match {
            case Some(bs) => rememberBytes(boxId, bs); Some(bs)
            case None => miss(key, if (found.exists(_.spentTransactionId.isEmpty)) 1 else RetryBlocks); None
          }
      }
    }

  /** `box`'s bytes, when they hash to its id. */
  private def verifiedBytes(box: NodeBox, ctx: BlockchainContext): Option[Array[Byte]] =
    SigmaFiBoxes.input(box, ctx).map(_.bytes).filter(bs => Hex.toHexString(Blake2b256.hash(bs)) == box.boxId)

  /** Repayment and verified serialized bytes of a settled bond box, for Dutch share mints on settled bonds. */
  def settledBond(bondBoxId: String, ctx: BlockchainContext, budget: ZcBudget): Option[(Long, Array[Byte])] =
    (for {
      rep <- Option(settledBonds.get(bondBoxId))
      bs <- Option(serialized.get(bondBoxId))
    } yield rep.longValue -> bs).orElse {
      val key = "sb:" + bondBoxId
      if (tried(key)) None
      else read(budget)(_.indexedBoxById(bondBoxId)) match {
        case None => None
        case Some(found) =>
          val resolved = for {
            box <- found.map(_.box).orElse(tracked(bondBoxId)) if box.boxId == bondBoxId
            repayment <- ZcBoxes.read(box).collect { case bond: ZcBond => bond.repayment }
            bytes <- verifiedBytes(box, ctx)
          } yield repayment -> bytes
          resolved match {
            case Some((repayment, bytes)) =>
              bound(settledBonds)
              if (settledBonds.putIfAbsent(bondBoxId, java.lang.Long.valueOf(repayment)) == null)
                learned.incrementAndGet()
              rememberBytes(bondBoxId, bytes)
              Some(repayment -> bytes)
            case None => miss(key); None
          }
      }
    }

  private def rememberBytes(boxId: String, bs: Array[Byte]): Unit = bytesLock.synchronized {
    if (!serialized.containsKey(boxId)) {
      if (serializedBytes.get() + bs.length > maxScriptChars) {
        val it = serialized.entrySet().iterator()
        var drop = math.max(1, serialized.size / 4)
        while (it.hasNext && drop > 0) {
          val e = it.next()
          it.remove()
          serializedBytes.addAndGet(-e.getValue.length.toLong)
          drop -= 1
        }
        if (serializedBytes.get() + bs.length > maxScriptChars) { serialized.clear(); serializedBytes.set(0L) }
      }
      if (serialized.putIfAbsent(boxId, bs) == null) {
        serializedBytes.addAndGet(bs.length.toLong)
        learned.incrementAndGet()
      }
    }
  }

  // ─── chains ────────────────────────────────────────────────────────────────

  /**
   * The first box of the chain `record` continues, and that box's nanoERG (an ERG offer's original capital), walking
   * predecessors back through the index. None when the walk runs out of budget or meets a box it cannot read.
   */
  def chainRoot(record: ZcRecord, budget: ZcBudget): Option[(String, Long)] = {
    var at: ZcRecord = record
    var path = List.empty[String]
    var answer: Option[(String, Long)] = None
    var done = false
    var steps = 0
    while (!done) {
      Option(roots.get(at.boxId)) match {
        case Some(root) => answer = Some(root); done = true
        case None => predecessor(at) match {
          case None =>
            answer = Some(at.boxId -> at.box.value)
            done = true
          case Some(prev) if steps < MaxChainSteps =>
            val missKey = "c:" + at.boxId
            if (tried(missKey)) done = true
            else {
              path = at.boxId :: path
              steps += 1
              read(budget)(_.indexedBoxById(prev)) match {
                case None => done = true
                case Some(foundOpt) =>
                  val linked = foundOpt.filter(_.spentTransactionId.contains(at.box.transactionId))
                    .flatMap(b => ZcBoxes.read(b.box))
                    .filter(r => r.script == at.script && r.namedHash == at.namedHash)
                  linked match {
                    case Some(r) => at = r
                    case None => miss(missKey); done = true
                  }
              }
            }
          case Some(_) => done = true
        }
      }
    }
    answer.foreach { root =>
      bound(roots)
      (at.boxId :: path).foreach(id => roots.put(id, root))
    }
    answer
  }

  private def predecessor(r: ZcRecord): Option[String] = r match {
    case o: ZcOffer => o.predecessor
    case a: ZcAsk => a.predecessor
    case _ => None
  }
}

object ZcResolver {

  /** Blocks deep before an origin is kept for good: a fork can still undo a mint shallower than this. */
  final val Settled = 30
  /**
   * Cap on trees unpacked from a single Var(64) disclosure vector to bound hashing/memory per tx.
   * Must stay >= [[ZcBatchTransactions.PackLimit]] (20) so full packed bond-refresh transactions are not truncated.
   */
  final val MaxDisclosedPerVar = 32

  /** Blocks before a lookup that found nothing is tried again. */
  final val RetryBlocks = 30

  final val MaxEntries = 50000
  final val MaxScriptChars = 8000000L

  /** Slots walked back for a borrower's script: a purchase, a pull and refreshes. */
  final val MaxSlotHops = 4

  /** Predecessors walked per chain lookup; a longer chain resumes from the cache on the next request. */
  final val MaxChainSteps = 64

  /**
   * The origin `found` proves: spent, under a minting contract. A share request's record carries its terms and the
   * unit it held; a wrap request's, the token it wrapped. A box spent at the storage-rent age or later proves
   * nothing: the node lets anyone spend one without running its script.
   */
  private[zc] def minted(found: IndexedBox): Option[ZcOrigin] =
    found.spentTransactionId.flatMap { tx =>
      ZcBoxes.read(found.box).filter(ZcBook.isMinter)
        .filter(r => found.spendingHeight.forall(h => ZcPricing.underRentAge(r.box.creationHeight.toLong, h.toLong)))
        .map(r => ZcOrigin.of(r, tx, found.spendingHeight))
    }
}
