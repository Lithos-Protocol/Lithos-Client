package transactions.batching.lithosdex

import lithosdex.v2.{LD2Arbitrage, LD2Swaps}
import org.ergoplatform.appkit.SignedTransaction
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle}

import scala.annotation.tailrec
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

  private val MaxLotsPerClose: Int = 8

  /**
   * Attempt to sign one atomic close within the candidate byte, cost, and time budgets.
   *
   * Sorts lots canonically by position token ID, caps at 8 lots, and halves the lot prefix on any
   * signing or budget failure until either a smaller close fits or no lots remain. Returning `None`
   * leaves all legacy candidate work untouched. Must be invoked on an off-mailbox worker.
   */
  def fit(lots: Vector[LD2Arbitrage.Lot],
          selectUntil: Deadline,
          buildUntil: Deadline,
          budget: CandidateBudget,
          parents: Seq[String] = Seq.empty)
         (sign: Vector[LD2Arbitrage.Lot] => SignedTransaction): Option[CandidateBundle] = {
    @tailrec
    def attemptPrefix(selectedLots: Vector[LD2Arbitrage.Lot]): Option[CandidateBundle] = {
      if (selectedLots.isEmpty || !selectUntil.hasTimeLeft() || !buildUntil.hasTimeLeft()) {
        None
      } else {
        Try(CandidateTx.signed(sign(selectedLots), Kind)).toOption match {
          case Some(signedTx)
              if buildUntil.hasTimeLeft() &&
                 signedTx.sizeBytes <= budget.maxBytes &&
                 signedTx.cost <= budget.maxCost =>
            Some(CandidateBundle(Vector(signedTx), parents.distinct.map(ChainFromPackage)))
          case _ =>
            attemptPrefix(selectedLots.take(selectedLots.size / 2))
        }
      }
    }

    val canonicalLots = lots.sortBy(_.position.input.tokens.head.id.toString).take(MaxLotsPerClose)
    attemptPrefix(canonicalLots)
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
    if (positions.isEmpty || positions.size > MaxLotsPerClose || cachedProofs.exists(_.isEmpty)) {
      None
    } else {
      Some(cachedProofs.flatten.map(LD2Swaps.GenesisProof(_, beacon, config, holding)))
    }
  }
}
