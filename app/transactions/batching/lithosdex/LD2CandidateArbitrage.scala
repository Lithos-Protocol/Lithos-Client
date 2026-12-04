package transactions.batching.lithosdex

import lithosdex.v2.{LD2Arbitrage, LD2Swaps}
import org.ergoplatform.appkit.SignedTransaction
import transactions.candidate.{CandidateBudget, CandidateBundle}
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage}

import scala.annotation.tailrec
import scala.concurrent.duration.Deadline
import scala.util.Try

/** Protected closes are candidate-only. The caller supplies authenticated, parent-scoped boxes and funding. */
object LD2CandidateArbitrage {
  final val Kind = "lithosdex-v2-arb-close"

  /**
   * Try one atomic close at a time, shrinking the route if its cost, bytes or signing fail. None leaves the
   * legacy candidate untouched. Call from a candidate worker so even a failed signature has no mailbox cost.
   */
  def fit(lots: Vector[LD2Arbitrage.Lot], selectUntil: Deadline, buildUntil: Deadline, budget: CandidateBudget,
          parents: Seq[String] = Seq.empty)(sign: Vector[LD2Arbitrage.Lot] => SignedTransaction): Option[CandidateBundle] = {
    @tailrec def attempt(selected: Vector[LD2Arbitrage.Lot]): Option[CandidateBundle] = {
      if (selected.isEmpty || !selectUntil.hasTimeLeft() || !buildUntil.hasTimeLeft()) None
      else Try(CandidateTx.signed(sign(selected), Kind)).toOption match {
        case Some(tx) if buildUntil.hasTimeLeft() && tx.sizeBytes <= budget.maxBytes && tx.cost <= budget.maxCost =>
          Some(CandidateBundle(Vector(tx), parents.distinct.map(ChainFromPackage)))
        case _ => attempt(selected.take(selected.size / 2))
      }
    }
    attempt(lots.sortBy(_.position.input.tokens.head.id.toString).take(8))
  }

  /** Attach proofs in the same order in which each pool reads its key. */
  def proveOpening(parent: String, positions: Vector[LD2Swaps.Pool], proofs: LD2ParentProofs,
                   beacon: Int, config: Int, holding: Int): Option[Vector[LD2Swaps.GenesisProof]] = {
    val prepared = positions.map(p => proofs.ready(parent, Seq(p.input.id.toString)))
    if (positions.isEmpty || positions.size > 8 || prepared.exists(_.isEmpty)) None
    else Some(prepared.flatten.map(LD2Swaps.GenesisProof(_, beacon, config, holding)))
  }
}
