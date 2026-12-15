package transactions.engine

import transactions.engine.ExecutionSchedule.Lane
import transactions.rollups.TransactionMessages.RollupTxStub

/**
 * Work the engine can rebuild against newer state. Nothing here is persisted: an intent's `key` only
 * coalesces concurrent requests, and whether the work is still needed after a restart is decided by
 * rereading contract state, not by a stored record.
 */
sealed trait EngineIntent {
  /** Stable identity for this unit of work. Two intents sharing a key are the same request. */
  def key: String
  def lane: String = Lane.Optional
}

object EngineIntent {
  /** A one-off API request, so its key is per-request and never rediscovered after a restart. */
  final case class Dex(request: DexIntent,
                       requestId: String = java.util.UUID.randomUUID().toString) extends EngineIntent {
    def key: String = "dex:" + requestId
  }

  /** A one-off difficulty forward request, keyed per request like [[Dex]]. */
  final case class Forwards(request: ForwardsIntent,
                            requestId: String = java.util.UUID.randomUUID().toString) extends EngineIntent {
    def key: String = "forwards:" + requestId
  }

  /** A one-off SigmaFi request, keyed per request like [[Dex]]. */
  final case class SigmaFi(request: SigmaFiIntent,
                           requestId: String = java.util.UUID.randomUUID().toString) extends EngineIntent {
    def key: String = "sigmafi:" + requestId
  }

  /** A one-off SigmaFi ZC request, keyed per request like [[Dex]]. */
  final case class Zc(request: ZcIntent, requestId: String = java.util.UUID.randomUUID().toString) extends EngineIntent {
    def key: String = "sigmafi-zc:" + requestId
  }

  final case class Rollups(stubs: Vector[RollupTxStub]) extends EngineIntent {
    override val lane = Lane.Critical

    /**
     * Hashed over the sorted stub identities so a batch requested twice coalesces regardless of the
     * order the stubs arrived in.
     */
    def key: String = "rollups:" + org.bouncycastle.util.encoders.Hex.toHexString(
      scorex.crypto.hash.Blake2b256(stubs
        .map(stub => s"${stub.rollupBlockId}:${stub.txType}:${stub.currentPeriod}:" +
          s"${stub.fpInfo.map(i => s"${org.bouncycastle.util.encoders.Hex.toHexString(i._1)}:${i._2}")}")
        .sorted.mkString("|").getBytes(java.nio.charset.StandardCharsets.UTF_8)))
  }

  final case class Join(request: api.models.CollateralJoinExecuteRequest,
                        requestId: String = java.util.UUID.randomUUID().toString) extends EngineIntent {
    def key: String = "join:" + requestId
  }

  case object Queue extends EngineIntent { val key = "emission-queue" }
  case object Collateralize extends EngineIntent { val key = "self-collateralize" }
  /**
   * Keyed by kind alone, so a second request coalesces onto the first rather than building a second
   * spend of the same box. A waiter compares the score it gets back with the one it asked for.
   */
  final case class Register(diff: String) extends EngineIntent { def key: String = "register-miner" }
  final case class Commit(diff: String) extends EngineIntent { def key: String = "difficulty-commitment" }
  case object Consolidate extends EngineIntent { val key = "consolidation" }
  /**
   * One consolidation an API caller asked for, towards `target` boxes. In the optional lane with the
   * periodic pass, so the two never run at once; a second request while one runs gets its answer.
   */
  final case class ConsolidateRequest(target: Int) extends EngineIntent { val key = "consolidation-request" }
  /** Split the wallet into seed boxes after this miner's first registration confirms. */
  case object Seed extends EngineIntent { val key = "seed" }
  /** Send the arb stake from the wallet to the arb address, when none is there. */
  case object ArbReserve extends EngineIntent { val key = "arb-reserve" }
  /** Stop arb and send everything at the arb address back to the first address. Answered with what was sent, if anything. */
  case object ArbReclaim extends EngineIntent { val key = "arb-reclaim" }
}
