package transactions.batching.lithosdex

import lithosdex.v2.{LD2Arbitrage, LD2Swaps}
import org.ergoplatform.appkit.SignedTransaction
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO}

import scala.concurrent.duration.Deadline
import scala.util.Try

/**
 * Candidate-only helper utilities for fitting and witnessing LithosDex V2 protected arbitrage closes.
 *
 * Protected closes are never broadcast to the mempool; they execute inside a candidate block whose
 * genesis transaction supplies the current-height beacon and holding box as data inputs.
 */
object LD2CandidateArbitrage {

  /** Transaction kind tag used by `CandidateBuilder` and `CandidateMaterialized` for omitted-close retries. */
  final val Kind: String = "lithosdex-v2-arb-close"

  /**
   * Attempt to sign one atomic close within the candidate byte, cost, and time budgets.
   *
   * Selects the first position in canonical token ID order and tries that lot alone.
   * Call from an off-mailbox worker so signing cannot delay the mining actor.
   */
  def fit(lots: Vector[LD2Arbitrage.Lot],
          selectUntil: Deadline,
          buildUntil: Deadline,
          budget: CandidateBudget,
          parents: Seq[String] = Seq.empty,
          rollupFee: Option[(Contract, InputUTXO)] = None)
         (sign: Vector[LD2Arbitrage.Lot] => SignedTransaction): Option[CandidateBundle] = {
    val selected = lots.sortBy(_.position.input.tokens.head.id.toString).take(1)
    if (selected.isEmpty || !selectUntil.hasTimeLeft() || !buildUntil.hasTimeLeft()) {
      None
    } else {
      Try {
        val signed = sign(selected)
        val tx = CandidateTx.signed(signed, Kind)
        val receipts = rollupFee.toVector.flatMap { case (guard, config) => CapitalOrigin.rollupFees(signed, guard, config) }
        CandidateBundle(Vector(tx), parents.distinct.map(ChainFromPackage), receipts)
      }.toOption.filter { bundle =>
        val tx = bundle.members.head
        buildUntil.hasTimeLeft() && tx.sizeBytes <= budget.maxBytes && tx.cost <= budget.maxCost
      }
    }
  }

  /**
   * Look up pre-fetched parent UTXO proofs for every position in `positions` and attach the shared
   * genesis data-input indices `(beacon, config, holding)`. Returns `None` if any proof is missing.
   */
  def proveOpening(parent: String,
                   positions: Vector[LD2Swaps.Pool],
                   proofs: LD2ParentProofs,
                   beacon: Int,
                   config: Int,
                   holding: Int): Option[Vector[LD2Swaps.GenesisProof]] = {
    val cachedProofs = positions.map(pool => proofs.ready(parent, Seq(pool.input.id.toString)))
    if (positions.size != 1 || cachedProofs.exists(_.isEmpty)) {
      None
    } else {
      Some(cachedProofs.flatten.map(LD2Swaps.GenesisProof(_, beacon, config, holding)))
    }
  }
}
