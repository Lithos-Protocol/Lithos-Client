package transactions.rollups

import lfsm.MinerProposition
import org.bouncycastle.util.encoders.Hex
import utils.Globals
import work.lithos.mutations.Contract

/**
 * Resolves a miner's 32-byte `blake2b256(propositionBytes)` dictionary key to its verified
 * payout `Contract`.
 *
 * A one-method seam over `MDDatabase`, mirroring `DataBoxSource` so payout builders and tests
 * do not reach into the disk-backed singleton directly.
 */
trait MinerPropositionSource {
  def contractFor(minerHash: Array[Byte]): Option[Contract]
}

object MinerPropositionSource {
  /** The production source: verified propositions persisted in `Globals.mdDB`. */
  val Stored: MinerPropositionSource = new MinerPropositionSource {
    override def contractFor(minerHash: Array[Byte]): Option[Contract] =
      Globals.mdDB.getMinerProposition(minerHash).flatMap(MinerProposition.toContract(_, minerHash))
  }

  val Empty: MinerPropositionSource = new MinerPropositionSource {
    override def contractFor(minerHash: Array[Byte]): Option[Contract] = None
  }

  def fromContracts(contracts: Iterable[Contract]): MinerPropositionSource = {
    val byHex = contracts.map(c => c.hashedPropBytesHex -> c).toMap
    new MinerPropositionSource {
      override def contractFor(minerHash: Array[Byte]): Option[Contract] =
        if (minerHash == null || minerHash.length != 32) None
        else byHex.get(Hex.toHexString(minerHash))
          .filter(c => MinerProposition.matchesHash(c.propBytes, minerHash))
    }
  }
}
