package lfsm

import org.ergoplatform.appkit.ErgoValue
import scorex.crypto.hash.Blake2b256
import sigma.{Coll, VersionContext}
import sigma.ast.{ErgoTree, SSigmaProp, Value}
import sigma.serialization.{ErgoTreeSerializer, ValueSerializer}
import work.lithos.mutations.Contract

import scala.util.control.NonFatal

/**
 * Extracts and verifies a miner's payout proposition bytes from the serialized `SigmaProp`
 * context variable (`CTX_SIGNER`) carried by Miner Dictionary registrations and NISP submissions.
 *
 * Every proposition accepted here is cryptographically bound to its 32-byte dictionary key via
 * `blake2b256(propBytes) == minerHash`, matching the check enforced by `Payout.ergo`.
 */
object MinerProposition {

  /** Upper bound on accepted proposition size to prevent storage or transaction bloat. */
  final val MaxPropBytes: Int = 4096

  /**
   * Decodes `signerValueBytes` (raw `Contract.valueBytes` from `CTX_SIGNER`) into `ErgoTree`
   * proposition bytes and verifies that `blake2b256(propBytes)` equals `expectedHash`.
   *
   * Returns `None` on malformed bytes, non-constant `SigmaProp` trees, oversized propositions, or
   * hash mismatches.
   */
  def extract(signerValueBytes: Array[Byte], expectedHash: Array[Byte]): Option[Array[Byte]] = {
    if (expectedHash == null || expectedHash.length != 32 ||
      signerValueBytes == null || signerValueBytes.isEmpty ||
      signerValueBytes.length > MaxPropBytes) {
      None
    } else {
      try {
        VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
          val value = ValueSerializer.deserialize(signerValueBytes)
          if (value.tpe != SSigmaProp) None
          else {
            val tree = ErgoTree.fromProposition(value.asInstanceOf[Value[SSigmaProp.type]])
            if (tree.toSigmaBooleanOpt.isEmpty) None
            else {
              val propBytes = tree.bytes
              if (propBytes.length <= MaxPropBytes && matchesHash(propBytes, expectedHash))
                Some(propBytes)
              else None
            }
          }
        }
      } catch {
        case NonFatal(_) => None
      }
    }
  }

  /**
   * Decodes a hex-encoded `ErgoValue[Coll[Byte]]` from a transaction spending-proof extension
   * (`CTX_SIGNER`) and verifies it against `expectedHash`.
   */
  def extractFromContextHex(contextVarHex: String, expectedHash: Array[Byte]): Option[Array[Byte]] = {
    if (contextVarHex == null || contextVarHex.isEmpty) None
    else try {
      ErgoValue.fromHex(contextVarHex).getValue match {
        case coll: Coll[_] =>
          val raw = coll.asInstanceOf[Coll[Byte]].toArray
          extract(raw, expectedHash)
        case _ => None
      }
    } catch {
      case NonFatal(_) => None
    }
  }

  /**
   * Reconstructs a payout `Contract` from stored `propBytes`, re-verifying its `SigmaBoolean`
   * structure, canonical serialization, and hash before use.
   */
  def toContract(propBytes: Array[Byte], expectedHash: Array[Byte]): Option[Contract] = {
    if (propBytes == null || propBytes.isEmpty || propBytes.length > MaxPropBytes ||
      expectedHash == null || expectedHash.length != 32 ||
      !matchesHash(propBytes, expectedHash)) {
      None
    } else {
      try {
        VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
          val tree = ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(propBytes)
          if (tree.toSigmaBooleanOpt.isDefined && java.util.Arrays.equals(tree.bytes, propBytes))
            Some(Contract(tree))
          else None
        }
      } catch {
        case NonFatal(_) => None
      }
    }
  }

  def matchesHash(propBytes: Array[Byte], expectedHash: Array[Byte]): Boolean =
    propBytes != null && expectedHash != null && expectedHash.length == 32 &&
      java.util.Arrays.equals(Blake2b256.hash(propBytes), expectedHash)
}
