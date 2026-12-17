package transactions.batching.lithosdex

import com.github.benmanes.caffeine.cache.{Cache, Caffeine, Weigher}
import lithosdex.v2.{LD2BuyLits, LD2Chains, LD2Orders, LD2Scripts, LD2Settlement, LD2Streams}
import node.model.{IndexedBox, NodeBox, Paging}
import org.ergoplatform.appkit.{BlockchainContext, ErgoType, ErgoValue, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.LoggerFactory
import scorex.crypto.hash.Blake2b256
import sigma.Coll
import transactions.batching.Batcher
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

import java.io.{ByteArrayOutputStream, DataOutputStream}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ArrayBlockingQueue, CompletableFuture, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import scala.concurrent.duration.Deadline
import scala.util.{Failure, Success, Try}

/**
 * Shared box-scanning helpers for V2 candidate preparation and fallback execution:
 * cheap raw `NodeBox` pre-filtering, shared contract conversion, per-script bounded LRU
 * parse caches, resilient page-by-page scanning with single same-parent retry, bounded
 * rotating older-offset coverage, and explicit scan telemetry.
 */
private[transactions] object LD2ScanSupport {

  private val logger = LoggerFactory.getLogger(getClass)

  final val DefaultNewestWindow: Int    = 1600
  final val DefaultMaxRotatingOffset: Int = 20000
  final val DefaultNegativeTtlMs: Long  = 30000L
  final val DefaultMaxPositiveEntries: Int = 2048
  final val DefaultMaxNegativeEntries: Int = 4096
  final val DefaultMaxPositiveBytes: Long  = 4L * 1024L * 1024L
  final val DefaultMaxNegativeBytes: Long  = 512L * 1024L

  /** Per-script scan counters captured during one preparation pass. */
  final case class ScriptMetrics(kind: String,
                                 tracked: Boolean,
                                 pagesRead: Int,
                                 boxesScanned: Int,
                                 kept: Int,
                                 incompletePages: Int,
                                 capExhausted: Boolean,
                                 droppedEligible: Int,
                                 parseRejected: Int,
                                 revalidated: Int,
                                 recovered: Int,
                                 cacheHits: Int,
                                 cacheMisses: Int,
                                 olderWindowOffset: Int)

  /** End-to-end telemetry for one candidate preparation pass. */
  final case class PreparationMetrics(parentHeaderId: String,
                                      trackedProtocol: Boolean,
                                      trackedMarket: Boolean,
                                      venuesCount: Int,
                                      venuesMs: Long,
                                      proofMs: Long,
                                      ordersAndFeesMs: Long,
                                      totalMs: Long,
                                      scripts: Vector[ScriptMetrics],
                                      feeReads: Vector[LD2FeeCollection.ReadMetrics],
                                      auctionReads: Vector[LD2FeeCollection.ReadMetrics]) {
    def incompletePages: Int = scripts.map(_.incompletePages).sum + feeReads.count(_.failed) + auctionReads.count(_.failed)
    def capExhausted: Int    = scripts.count(_.capExhausted) + feeReads.count(_.capped) + auctionReads.count(_.capped)
    def droppedEligible: Int = scripts.map(_.droppedEligible).sum
    def parseRejected: Int   = scripts.map(_.parseRejected).sum
    def revalidated: Int     = scripts.map(_.revalidated).sum
    def recovered: Int       = scripts.map(_.recovered).sum
    def cacheHits: Int       = scripts.map(_.cacheHits).sum
    def cacheMisses: Int     = scripts.map(_.cacheMisses).sum
  }

  /** Immutable cache verdict returned by per-box parsers. */
  sealed trait ParseVerdict[+A] {
    def cacheHit: Boolean
  }
  final case class Accepted[A](value: A, cacheHit: Boolean) extends ParseVerdict[A]
  final case class Rejected(cacheHit: Boolean) extends ParseVerdict[Nothing]

  /** Parsed confirmed fill together with height-independent payout bounds for `LD2Orders.Order`. */
  final case class CachedFill(fill: LD2Orders.Fill, staticPayout: Option[(Int, Long)]) {
    def estimatedBytes: Int = 512 + fill.input.bytes.length
  }

  /** Content-addressed key binding `boxId`, script digest, and every immutable `NodeBox` field. */
  final class BoxFingerprint private (val boxId: String, private val digest: Array[Byte], val approxBytes: Int) {
    private val hash: Int = 31 * boxId.hashCode + java.util.Arrays.hashCode(digest)
    override def hashCode(): Int = hash
    override def equals(other: Any): Boolean = other match {
      case that: BoxFingerprint =>
        this.hash == that.hash && this.boxId == that.boxId && java.util.Arrays.equals(this.digest, that.digest)
      case _ => false
    }
  }

  object BoxFingerprint {
    private final class Buffer(size: Int) extends ByteArrayOutputStream(size) {
      def resultBytes: Array[Byte] = if (count == buf.length) buf else toByteArray
    }

    def of(box: NodeBox, treeDigest: Array[Byte], orderedRegs: Seq[String]): BoxFingerprint = {
      val digest = Blake2b256.hash(encoded(box, treeDigest, orderedRegs))
      new BoxFingerprint(box.boxId, digest, 96 + box.boxId.length * 2)
    }

    private[lithosdex] def encoded(box: NodeBox, treeDigest: Array[Byte], orderedRegs: Seq[String]): Array[Byte] = {
      // Hex fields are ASCII. Allow the stream to grow for other UTF-8 input and bound the initial allocation.
      val expected = treeDigest.length + 32L + box.boxId.length + box.transactionId.length +
        box.assets.iterator.map(a => 12L + a.tokenId.length).sum + orderedRegs.iterator.map(r => 4L + r.length).sum
      val baos = new Buffer(math.min(expected, 16L * 1024).toInt)
      val out  = new DataOutputStream(baos)
      def writeStr(s: String): Unit = {
        val bytes = s.getBytes(StandardCharsets.UTF_8)
        out.writeInt(bytes.length)
        out.write(bytes)
      }
      out.write(treeDigest)
      writeStr(box.boxId)
      writeStr(box.transactionId)
      out.writeInt(box.index)
      out.writeInt(box.creationHeight)
      out.writeLong(box.value)
      out.writeInt(box.assets.size)
      box.assets.foreach { a =>
        writeStr(a.tokenId)
        out.writeLong(a.amount)
      }
      out.writeInt(orderedRegs.size)
      orderedRegs.foreach(writeStr)
      out.flush()
      baos.resultBytes
    }
  }

  /**
   * Per-script size- and count-bounded LRU cache of immutable confirmed-box parse verdicts.
   * Positive entries store immutable parsed values; negative entries carry a short TTL so
   * permanently malformed boxes are not re-deserialized across consecutive tips.
   */
  final class ParseCache[A <: AnyRef](maxPositiveEntries: Int = DefaultMaxPositiveEntries,
                            maxPositiveBytes: Long = DefaultMaxPositiveBytes,
                            maxNegativeEntries: Int = DefaultMaxNegativeEntries,
                            maxNegativeBytes: Long = DefaultMaxNegativeBytes,
                            negativeTtlMs: Long = DefaultNegativeTtlMs,
                            weighValue: A => Int = (_: A) => 512) {
    private val minPositiveWeight: Int = math.max(1, (maxPositiveBytes / math.max(1, maxPositiveEntries)).toInt)
    private val minNegativeWeight: Int = math.max(1, (maxNegativeBytes / math.max(1, maxNegativeEntries)).toInt)

    private val positive: Cache[BoxFingerprint, A] = Caffeine.newBuilder()
      .maximumWeight(maxPositiveBytes)
      .weigher(new Weigher[BoxFingerprint, A] {
        override def weigh(k: BoxFingerprint, v: A): Int =
          math.max(minPositiveWeight, k.approxBytes + math.max(64, weighValue(v)))
      })
      .build[BoxFingerprint, A]()

    private val negative: Cache[BoxFingerprint, java.lang.Boolean] = Caffeine.newBuilder()
      .maximumWeight(maxNegativeBytes)
      .expireAfterWrite(negativeTtlMs, TimeUnit.MILLISECONDS)
      .weigher(new Weigher[BoxFingerprint, java.lang.Boolean] {
        override def weigh(k: BoxFingerprint, v: java.lang.Boolean): Int =
          math.max(minNegativeWeight, k.approxBytes + 16)
      })
      .build[BoxFingerprint, java.lang.Boolean]()

    def getPositive(key: BoxFingerprint): Option[A] = Option(positive.getIfPresent(key))
    def isNegative(key: BoxFingerprint): Boolean    = negative.getIfPresent(key) != null
    def putPositive(key: BoxFingerprint, value: A): Unit = positive.put(key, value)
    def putNegative(key: BoxFingerprint): Unit      = negative.put(key, java.lang.Boolean.TRUE)
    def estimatedPositiveSize: Long = positive.estimatedSize()
    def estimatedNegativeSize: Long = negative.estimatedSize()
  }

  /** Convert `box` to an `InputUTXO` reusing a pre-decoded `Contract` instead of re-parsing `ErgoTree`. */
  def toInputWithContract(box: NodeBox,
                          contract: Contract,
                          expectedTreeHex: String,
                          orderedRegs: Seq[String],
                          ctx: BlockchainContext): Option[InputUTXO] = {
    if (!box.ergoTree.equalsIgnoreCase(expectedTreeHex)) None
    else Try {
      val tokens = box.assets.map(a => Token(ErgoId.create(a.tokenId), a.amount))
      val regs   = orderedRegs.map(ErgoValue.fromHex)
      UTXO(contract, box.value, tokens, regs, Some(box.creationHeight))
        .toInput(ctx, ErgoId.create(box.transactionId), box.index.toShort)
    }.toOption.filter(_.id.toString == box.boxId)
  }

  /** Decode a `Coll[Long]` register from raw hex without constructing an Appkit box. */
  def decodeLongColl(hex: String): Option[Array[Long]] =
    if (hex.isEmpty) None
    else Try {
      val ev = ErgoValue.fromHex(hex)
      if (ev.getType == ErgoType.collType(ErgoType.longType()))
        Some(ev.getValue.asInstanceOf[Coll[Long]].toArray)
      else None
    }.toOption.flatten

  /** Cheap raw pre-filter for `LD2_Order` before full deserialization; exact with `LD2Orders.parse` + expiry. */
  def prefilterOrder(box: NodeBox,
                     orderHex: String,
                     orderedRegs: Seq[String],
                     minExpiryExclusive: Int): Boolean =
    box.ergoTree.equalsIgnoreCase(orderHex) &&
      box.value >= Parameters.MinFee &&
      orderedRegs.size == 5 &&
      decodeLongColl(orderedRegs(2)).exists { t =>
        t.length == 8 && t(0) > 0L && t(1) > 0L &&
          t(7) <= Int.MaxValue.toLong && t(7) > minExpiryExclusive.toLong
      }

  /** Cheap raw pre-filter for public fallback `LD2_Order` execution at `executionHeight`. */
  def prefilterFallbackOrder(box: NodeBox,
                             orderHex: String,
                             orderedRegs: Seq[String],
                             executionHeight: Int,
                             minRevenueNanoErg: Long): Boolean =
    box.ergoTree.equalsIgnoreCase(orderHex) &&
      box.value >= Parameters.MinFee &&
      orderedRegs.size == 5 &&
      decodeLongColl(orderedRegs(2)).exists { t =>
        t.length == 8 && t(0) > 0L && t(1) > 0L &&
          t(6) > 0L && t(6) <= executionHeight.toLong &&
          t(7) <= Int.MaxValue.toLong && executionHeight.toLong < t(7) &&
          t(5) - Parameters.MinFee >= minRevenueNanoErg
      }

  /** Cheap raw pre-filter for `LD2_StreamOrder` (both 9-long streams and 10-long limit orders). */
  def prefilterStream(box: NodeBox,
                      streamHex: String,
                      orderedRegs: Seq[String],
                      minExpiryExclusive: Int): Boolean =
    box.ergoTree.equalsIgnoreCase(streamHex) &&
      box.value >= LD2Streams.PayoutBoxErg &&
      (orderedRegs.size == 5 || orderedRegs.size == 6) &&
      decodeLongColl(orderedRegs(2)).exists { t =>
        (t.length == 9 || t.length == 10) && t(0) > 0L && t(1) > 0L &&
          t(8) <= Int.MaxValue.toLong && t(8) > minExpiryExclusive.toLong
      }

  /** Cheap raw pre-filter for `LD2_ChainOrder`. */
  def prefilterChain(box: NodeBox,
                     chainHex: String,
                     orderedRegs: Seq[String],
                     minExpiryExclusive: Int): Boolean =
    box.ergoTree.equalsIgnoreCase(chainHex) &&
      box.value >= LD2Chains.PayoutBoxErg + LD2Chains.SurplusBoxErg &&
      orderedRegs.size == 6 &&
      decodeLongColl(orderedRegs(2)).exists { t =>
        t.length == 8 && t(0) > 0L &&
          t(7) <= Int.MaxValue.toLong && t(7) > minExpiryExclusive.toLong
      }

  /** Cheap raw pre-filter for `LD2_ChainSurplus`. */
  def prefilterSurplus(box: NodeBox, surplusHex: String, orderedRegs: Seq[String]): Boolean =
    box.ergoTree.equalsIgnoreCase(surplusHex) &&
      box.value >= LD2Chains.SurplusBoxErg &&
      orderedRegs.size == 4

  /** Cheap raw pre-filter for `LD2_BuyLit`. */
  def prefilterBuyLit(box: NodeBox, buyLitHex: String, orderedRegs: Seq[String]): Boolean =
    box.ergoTree.equalsIgnoreCase(buyLitHex) &&
      box.assets.isEmpty &&
      box.value > LD2Settlement.BuyLitKeepErg &&
      orderedRegs.size == 1

  /**
   * Read confirmed boxes page by page with a bounded single same-parent retry on transient page
   * failure, retaining individually validated items from earlier pages if a later page fails.
   *
   * When a script saturates `newestBudget`, the remaining per-tip budget scans a bounded rotating
   * older-offset window starting at `cursor` (advancing across preparations) so spam boxes at the
   * head cannot permanently bury older live boxes.
   */
  def scanResilient[A](kind: String,
                       tracked: Boolean,
                       read: Paging => Try[Seq[IndexedBox]],
                       sameParent: () => Boolean,
                       deadline: Deadline,
                       cursor: AtomicInteger,
                       maxTotalBoxes: Int = Batcher.MaxScannedPerTemplate,
                       newestBudget: Int = DefaultNewestWindow,
                       maxRotatingOffset: Int = DefaultMaxRotatingOffset)
                      (parse: NodeBox => ParseVerdict[A]): (Vector[A], ScriptMetrics) = {
    val pageSize       = utils.PagedScan.PageSize
    val cappedNewest   = math.min(newestBudget, maxTotalBoxes)
    val found          = Vector.newBuilder[A]
    val seenIds        = scala.collection.mutable.HashSet.empty[String]
    var pagesRead      = 0
    var boxesScanned   = 0
    var kept           = 0
    var incomplete     = 0
    var parseRejected  = 0
    var revalidated    = 0
    var recovered      = 0
    var cacheHits      = 0
    var cacheMisses    = 0
    var capExhausted   = false
    var olderStartUsed = 0

    def fetchPage(offset: Int, limit: Int): Option[Seq[IndexedBox]] = {
      def attempt(): Try[Seq[IndexedBox]] =
        Option(read(Paging(offset, limit))).getOrElse(Failure(new IllegalStateException(s"Null page at offset $offset")))

      pagesRead += 1
      attempt() match {
        case Success(items) => Some(items)
        case Failure(firstEx) =>
          if (sameParent() && deadline.hasTimeLeft()) {
            revalidated += 1
            pagesRead += 1
            attempt() match {
              case Success(items) =>
                recovered += 1
                Some(items)
              case Failure(retryEx) =>
                incomplete += 1
                logger.warn(s"V2 $kind page at offset $offset failed after retry: ${retryEx.getMessage}")
                None
            }
          } else {
            incomplete += 1
            logger.warn(s"V2 $kind page at offset $offset failed: ${firstEx.getMessage}")
            None
          }
      }
    }

    // A box whose parse throws is passed over on its own; the scan and the rest of preparation go on.
    def verdict(box: NodeBox): ParseVerdict[A] = Try(parse(box)) match {
      case Success(v) => v
      case Failure(ex) =>
        logger.info(s"V2 $kind box ${box.boxId} passed over: ${ex.getMessage}")
        Rejected(cacheHit = false)
    }

    def ingest(items: Seq[IndexedBox]): Unit = items.foreach { indexed =>
      if (seenIds.add(indexed.boxId)) {
        boxesScanned += 1
        verdict(indexed.box) match {
          case Accepted(v, hit) =>
            found += v
            kept += 1
            if (hit) cacheHits += 1 else cacheMisses += 1
          case Rejected(hit) =>
            parseRejected += 1
            if (hit) cacheHits += 1 else cacheMisses += 1
        }
      }
    }

    // Phase 1: Always scan the newest pages first so fresh orders never wait.
    var offset    = 0
    var exhausted = false
    var failed    = false
    while (!exhausted && !failed && offset < cappedNewest && deadline.hasTimeLeft()) {
      val limit = math.min(pageSize, cappedNewest - offset)
      fetchPage(offset, limit) match {
        case Some(page) =>
          ingest(page)
          exhausted = page.size < limit
          offset += page.size
        case None =>
          failed = true
      }
    }

    if (!failed && !exhausted && !deadline.hasTimeLeft()) {
      incomplete += 1
      logger.warn(s"V2 $kind scan hit deadline after $offset boxes")
    } else if (exhausted) {
      cursor.set(cappedNewest)
    } else if (!failed && offset < maxTotalBoxes) {
      // Phase 2: Saturated script — use the remaining per-tip budget on a rotating older-offset window.
      val olderBudget = maxTotalBoxes - offset
      val rawCursor   = cursor.get()
      val startOffset =
        if (rawCursor < cappedNewest || rawCursor >= maxRotatingOffset) cappedNewest
        else rawCursor
      olderStartUsed = startOffset

      var olderOffset    = startOffset
      var olderRead      = 0
      var olderExhausted = false
      var olderFailed    = false
      while (!olderExhausted && !olderFailed && olderRead < olderBudget && deadline.hasTimeLeft()) {
        val limit = math.min(pageSize, olderBudget - olderRead)
        fetchPage(olderOffset, limit) match {
          case Some(page) =>
            ingest(page)
            olderExhausted = page.size < limit
            olderRead += page.size
            olderOffset += page.size
          case None =>
            olderFailed = true
        }
      }

      if (olderFailed) {
        cursor.set(cappedNewest)
        capExhausted = true
      } else if (!olderExhausted && !deadline.hasTimeLeft()) {
        incomplete += 1
        capExhausted = true
      } else if (olderExhausted) {
        cursor.set(cappedNewest)
        capExhausted = startOffset > cappedNewest
      } else {
        capExhausted = true
        val nextCursor = if (olderOffset >= maxRotatingOffset) cappedNewest else olderOffset
        cursor.set(nextCursor)
        logger.warn(s"V2 $kind scan stopped after $maxTotalBoxes boxes (older window $startOffset..${olderOffset - 1}); " +
          s"next tip resumes at offset $nextCursor")
      }
    } else if (!failed && !exhausted) {
      capExhausted = true
      logger.warn(s"V2 $kind scan stopped after $maxTotalBoxes boxes; older ones were not read this block")
    }

    val metrics = ScriptMetrics(
      kind = kind,
      tracked = tracked,
      pagesRead = pagesRead,
      boxesScanned = boxesScanned,
      kept = kept,
      incompletePages = incomplete,
      capExhausted = capExhausted,
      droppedEligible = 0,
      parseRejected = parseRejected,
      revalidated = revalidated,
      recovered = recovered,
      cacheHits = cacheHits,
      cacheMisses = cacheMisses,
      olderWindowOffset = olderStartUsed
    )
    (found.result(), metrics)
  }

  /**
   * Read a complete venue/reference script without returning partial sets on page failure:
   * retries a transient page failure once on the same parent, and fails loudly if the scan
   * still cannot complete.
   */
  def scanComplete[A](kind: String,
                      read: Paging => Try[Seq[IndexedBox]],
                      sameParent: () => Boolean,
                      deadline: Deadline,
                      maxBoxes: Int = Batcher.MaxScannedPerTemplate)
                     (parse: NodeBox => Option[A]): Try[(Vector[A], Int, Int)] = Try {
    val pageSize = utils.PagedScan.PageSize
    val found    = Vector.newBuilder[A]
    var offset   = 0
    var exhausted = false
    var revalidated = 0
    var recovered   = 0
    var rejected    = 0
    var firstRejection: Option[String] = None
    while (!exhausted && offset < maxBoxes && deadline.hasTimeLeft()) {
      def attempt(): Try[Seq[IndexedBox]] =
        Option(read(Paging(offset, pageSize))).getOrElse(Failure(new IllegalStateException(s"Null page at offset $offset")))

      val page = attempt() match {
        case Success(p) => p
        case Failure(ex) if sameParent() && deadline.hasTimeLeft() =>
          revalidated += 1
          attempt() match {
            case Success(p) =>
              recovered += 1
              p
            case Failure(retryEx) =>
              throw new IllegalStateException(s"V2 $kind scan failed at offset $offset after retry: ${retryEx.getMessage}", retryEx)
          }
        case Failure(ex) =>
          throw new IllegalStateException(s"V2 $kind scan failed at offset $offset: ${ex.getMessage}", ex)
      }
      // A box whose parse throws is skipped alone, so one malformed record cannot sink the scan.
      page.foreach { indexed =>
        Try(parse(indexed.box)) match {
          case Success(parsed) => parsed.foreach(found += _)
          case Failure(ex) =>
            rejected += 1
            if (firstRejection.isEmpty) firstRejection = Some(s"${indexed.box.boxId}: ${ex.getMessage}")
        }
      }
      exhausted = page.size < pageSize
      offset += page.size
    }
    if (rejected > 0)
      logger.warn(s"V2 $kind scan skipped $rejected box(es) whose parse threw, first ${firstRejection.getOrElse("")}")
    if (!exhausted && !deadline.hasTimeLeft())
      throw new IllegalStateException(s"V2 $kind scan hit deadline after $offset boxes")
    if (!exhausted)
      logger.warn(s"V2 $kind scan stopped after $offset boxes; older ones were not read this block")
    (found.result(), revalidated, recovered)
  }

  // Bounded daemon pool isolated from arb-io-dispatcher so independent per-script confirmed scans
  // overlap I/O and CPU without risking dispatcher starvation or thread leaks.
  private val workerSeq = new AtomicInteger(1)
  private val scanExecutor: ThreadPoolExecutor = {
    val exec = new ThreadPoolExecutor(
      4,
      4,
      30L,
      TimeUnit.SECONDS,
      new ArrayBlockingQueue[Runnable](32),
      new ThreadFactory {
        override def newThread(r: Runnable): Thread = {
          val t = new Thread(r, s"ld2-scan-worker-${workerSeq.getAndIncrement()}")
          t.setDaemon(true)
          t
        }
      },
      new ThreadPoolExecutor.CallerRunsPolicy()
    )
    exec.allowCoreThreadTimeOut(true)
    exec
  }

  /** Run independent read-only scan tasks across the bounded scan pool, executing the first inline. */
  def runParallel[A](tasks: Vector[() => A]): Vector[A] =
    if (tasks.isEmpty) Vector.empty
    else if (tasks.size == 1) Vector(tasks.head())
    else {
      val futures = tasks.tail.map { task =>
        CompletableFuture.supplyAsync(new java.util.function.Supplier[A] {
          override def get(): A = task()
        }, scanExecutor)
      }
      val headResult = try tasks.head() catch {
        case ex: Throwable =>
          futures.foreach(_.cancel(false))
          throw ex
      }
      headResult +: futures.map(_.join())
    }
}
