package transactions.engine.execution

/**
 * The V2 orders, streams and chains this client placed since it started, so `GET /dex/v2/orders` can
 * say how each one ended once its box leaves the unspent set: filled, cancelled or expired. In memory
 * only. A restart forgets finished entries; live ones are found again on chain, so nothing is lost
 * that a wallet needs to act on.
 */
final class LD2OrderJournal(capacity: Int = LD2OrderJournal.Capacity) {
  import LD2OrderJournal._

  // Insertion order is placement order; the oldest entry goes first once the journal is full.
  private val entries = new java.util.LinkedHashMap[String, Entry]()

  def record(entry: Entry): Unit = synchronized {
    entries.remove(entry.rootId)
    entries.put(entry.rootId, entry)
    while (entries.size > capacity) entries.remove(entries.keySet.iterator.next())
  }

  /** Newest first. */
  def all: Vector[Entry] = synchronized {
    val out = Vector.newBuilder[Entry]
    entries.values.forEach(e => out += e)
    out.result().reverse
  }

  def get(rootId: String): Option[Entry] = synchronized(Option(entries.get(rootId)))

  /** Replaces an entry that is still recorded; one the journal has dropped stays dropped. */
  def update(entry: Entry): Unit = synchronized {
    if (entries.containsKey(entry.rootId)) entries.put(entry.rootId, entry)
  }
}

object LD2OrderJournal {
  final val Capacity = 200

  final val Pending   = "pending"
  final val Open      = "open"
  final val Filling   = "filling"
  final val Filled    = "filled"
  final val Cancelled = "cancelled"
  final val Expired   = "expired"

  def finished(status: String): Boolean = status == Filled || status == Cancelled || status == Expired

  /**
   * One placement and what is known of it since.
   *
   * @param rootId          the first box's ID: a stream or chain keeps it as its origin
   * @param currentBoxId    the newest box known to carry it, followed one spend at a time
   * @param filledAmountOut raw output paid out so far, summed over the spends followed
   * @param stepsDone       chunks filled for a stream, hops settled for a chain
   */
  final case class Entry(rootId: String,
                         kind: String,
                         mode: String,
                         tokenIn: String,
                         tokenOut: String,
                         amountIn: Long,
                         minOutput: Long,
                         expectedOut: Long,
                         placementTxId: String,
                         placedHeight: Int,
                         expiryHeight: Int,
                         fallbackHeight: Int,
                         feeTier: String,
                         lithosExecFeeErg: Long,
                         lithosExecFeeLit: Long,
                         publicExecFeeErg: Long,
                         venues: Seq[String],
                         chunksTotal: Int = 0,
                         totalHops: Int = 0,
                         path: Seq[String] = Seq.empty,
                         currentBoxId: String,
                         status: String = Pending,
                         filledAmountOut: Long = 0L,
                         fillTxId: Option[String] = None,
                         stepsDone: Int = 0,
                         companionOrderId: Option[String] = None)
}
