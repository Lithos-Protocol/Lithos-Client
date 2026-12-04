package mining

import mining.MiningMessages.CandidateIdentity
import node.model.{MerkleLevel, NodeMerkleProof}
import org.json.JSONObject
import transactions.candidate.CandidateTopUp
import transactions.candidate.BlockTxMessages.CandidateTx

import java.util.UUID

/**
 * What the node returned for one candidate request, kept with the identity it was requested under.
 *
 * The node supplies proofs for the transactions that were requested, not an inventory of the block
 * it built. It selects a remainder this client never sees, so `knownBytes` and `knownCost` describe
 * the supplied package only and no count of proofs can establish that nothing else is present.
 */
final case class CandidateMaterialized(identity: CandidateIdentity,
                                       attempt: UUID,
                                       workMessage: String,
                                       proofs: Seq[NodeMerkleProof],
                                       included: Set[String],
                                       unproven: Set[String],
                                       unprovenInclusions: Set[String],
                                       knownBytes: Long,
                                       knownCost: Long) {

  /** Whether every requested transaction was matched to a proof leaf. */
  def fullyProven: Boolean = unproven.isEmpty

  /** Whether the requested inclusions that require a retry were matched. */
  def inclusionProven: Boolean = unprovenInclusions.isEmpty
}

object CandidateMaterialized {

  /**
   * Read the returned proofs and work out which requested transactions they account for.
   *
   * A leaf is the digest a block's transaction tree carries for a transaction, which is its id, and
   * that is what the builders record on each `CandidateTx`. A member with no recorded leaf can
   * never be matched and is reported unproven rather than treated as absent.
   *
   * Correspondence is computed here and acted on by the caller; [[requireCorrespondence]] says
   * whether a mismatch rejects the candidate.
   */
  def apply(identity: CandidateIdentity, attempt: UUID, workMessage: String,
            proof: JSONObject, requested: Seq[CandidateTx],
            atomicGroups: Seq[Set[String]] = Seq.empty): CandidateMaterialized = {
    val proofs = parseProofs(proof)
    val leaves = proofs.map(_.leaf.toLowerCase).toSet
    val (proven, missing) = requested.partition(tx =>
      tx.leaf.nonEmpty && leaves.contains(tx.leaf.toLowerCase))
    val provenIds = proven.map(_.id).toSet
    val missingIds = missing.map(_.id).toSet
    // A multi-leg stake-bearing arb/grid/ZC-arb bundle included only in part would leave ArbStake stranded
    // (or economically drained into an illiquid token) even when no top-up covers the closing leg.
    val partialAtomic = atomicGroups.flatMap { group =>
      if (group.exists(provenIds.contains) && group.exists(missingIds.contains)) group.intersect(missingIds)
      else Set.empty[String]
    }.toSet
    val fallbackPartialArb =
      if (atomicGroups.nonEmpty) Set.empty[String]
      else {
        val stakeKinds = transactions.batching.arb.ArbKind.StakeBearing
        val stakeMissing = missing.filter(tx => stakeKinds.contains(tx.kind)).map(_.id).toSet
        if (stakeMissing.nonEmpty && proven.exists(tx => stakeKinds.contains(tx.kind))) stakeMissing
        else Set.empty[String]
      }
    val unprovenInclusions = missing.filter(tx => RetryWhenOmitted.contains(tx.kind)).map(_.id).toSet ++
      partialAtomic ++ fallbackPartialArb
    CandidateMaterialized(identity, attempt, workMessage, proofs,
      provenIds, missingIds, unprovenInclusions,
      requested.map(_.sizeBytes.toLong).sum, requested.map(_.cost).sum)
  }

  /**
   * The members the rest of the package hangs off.
   *
   * The genesis creates the holding box, and the top-up folds every unspent candidate output into
   * it, so a block proving the top-up has to carry both the genesis and whatever produced the
   * outputs it spends. An extra that is unproven on its own is a transaction the node chose not to
   * take; these two unproven mean the package did not land.
   */
  // An omitted public fallback can take its paired no-trade close out on the bounded same-height retry.
  private val RetryWhenOmitted: Set[String] = Set(CandidateTx.Genesis, CandidateTopUp.Kind,
    transactions.batching.lithosdex.LD2CandidateArbitrage.Kind, transactions.batching.lithosdex.LD2ArbSource.PublicFallbackKind)

  /**
   * Every entry of `proof.txProofs`, in response order, with `leaf` and `levels` preserved as
   * returned. Evidence about transactions this client did not request is kept rather than filtered:
   * it is not membership of the requested package, but it is still what the node said.
   */
  private def parseProofs(proof: JSONObject): Seq[NodeMerkleProof] = {
    val entries = proof.getJSONArray("txProofs")
    (0 until entries.length()).map { index =>
      val entry = entries.getJSONObject(index)
      val levels = entry.getJSONArray("levels")
      NodeMerkleProof(entry.getString("leaf"),
        (0 until levels.length()).map(level => MerkleLevel.fromEncoded(levels.getString(level))))
    }
  }

  /**
   * Whether unproven correspondence should reject an augmented candidate.
   *
   * On: a proof that does not account for the load-bearing members is taken at face value, so the
   * extras are dropped and the package is mined as genesis. This was off while the supported node
   * could answer with proofs that did not correspond to what it was given (ergoplatform/ergo#2463).
   */
  final val requireCorrespondence: Boolean = true
}
