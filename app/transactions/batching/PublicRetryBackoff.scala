package transactions.batching

import scala.collection.mutable

/**
 * Refusals belong to a particular route, never to the order or auction alone. A replacement
 * pool, gate, group or price gets an immediate attempt. Each worker owns a separate bounded
 * cache and serializes its passes. Eviction only permits a fresh, fully checked attempt.
 */
private[batching] final class PublicRetryBackoff(limit: Int, ttlMs: Long,
                                                 now: () => Long = () => System.nanoTime()) {
  private val failures = mutable.LinkedHashMap.empty[String, Long]
  private val capacity = limit.max(0).min(2048)

  def blocked(key: String): Boolean =
    failures.get(key).exists(at => (now() - at) / 1000000L < ttlMs)

  def failed(key: String): Unit = if (capacity > 0 && ttlMs > 0L) {
    failures.remove(key)
    failures.put(key, now())
    while (failures.size > capacity) failures.remove(failures.head._1)
  }
}
