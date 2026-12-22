package transactions.batching.lithosdex

/**
 * Runs a log line once for each `state` a `key` is in, so work repeated for every candidate says a thing
 * once. Remembers the `max` keys added last.
 */
private[transactions] final class LogOnce(max: Int) {
  private val seen = new java.util.LinkedHashMap[String, Any] {
    override def removeEldestEntry(eldest: java.util.Map.Entry[String, Any]): Boolean = size() > max
  }

  def apply(key: String, state: Any)(log: => Unit): Unit = {
    val changed = seen.synchronized(seen.put(key, state) != state)
    if (changed) log
  }
}
