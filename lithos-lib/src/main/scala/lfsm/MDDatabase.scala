package lfsm

import lfsm.MDDatabase.{DATA_BOX_TOKEN, MD_DIR, MINER_PROPS_BACKFILLED, MINER_PROP_PREFIX, SCHEMA_VERSION, Schema}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.sdk.ErgoId
import scorex.crypto.hash.Blake2b256
import storage.{KeyValueMutation, KeyValueStore}

import java.nio.charset.StandardCharsets
import java.nio.file.Paths

class MDDatabase(private val kvstore: KeyValueStore) {

  def this() = this(KeyValueStore.openOrThrow(KeyValueStore.DefaultBackend, Paths.get(MD_DIR)))

  def getAll: Seq[(Array[Byte], Array[Byte])] =
    KeyValueStore.orThrow(kvstore.scanPrefix(Array.emptyByteArray))

  def size: Int = getAll.size

  def getDataBoxToken: Option[ErgoId] =
    KeyValueStore.orThrow(kvstore.get(DATA_BOX_TOKEN)).map(value => ErgoId.create(Hex.toHexString(value)))

  def setDataBoxToken(tokenId: ErgoId): Boolean =
    kvstore.put(DATA_BOX_TOKEN, tokenId.getBytes).isRight

  def delDataBoxToken: Boolean =
    kvstore.delete(DATA_BOX_TOKEN).isRight

  /**
   * Stores a verified `minerHash -> propBytes` preimage used to build batched payouts.
   * Rejects entries that exceed [[MinerProposition.MaxPropBytes]] or do not hash to `minerHash`.
   */
  def putMinerProposition(minerHash: Array[Byte], propBytes: Array[Byte]): Boolean = {
    if (minerHash == null || minerHash.length != 32 ||
      propBytes == null || propBytes.isEmpty || propBytes.length > MinerProposition.MaxPropBytes ||
      !MinerProposition.matchesHash(propBytes, minerHash)) {
      false
    } else {
      kvstore.put(MDDatabase.minerPropKey(minerHash), propBytes).isRight
    }
  }

  /**
   * Persists a batch of verified hex-keyed `minerHash -> propBytes` entries atomically.
   * Malformed or hash-mismatched entries are ignored rather than corrupting storage.
   */
  def putMinerPropositions(propositions: Map[String, Array[Byte]]): Boolean = {
    val mutations = propositions.iterator.flatMap { case (hashHex, propBytes) =>
      val hashOpt =
        try Some(Hex.decode(hashHex))
        catch { case _: Throwable => None }
      hashOpt.filter(hash =>
        hash.length == 32 &&
          propBytes != null && propBytes.nonEmpty && propBytes.length <= MinerProposition.MaxPropBytes &&
          MinerProposition.matchesHash(propBytes, hash)
      ).map(hash => KeyValueMutation.Put(MDDatabase.minerPropKey(hash), propBytes))
    }.toVector
    if (mutations.isEmpty) true
    else kvstore.write(mutations).isRight
  }

  /** Reads a stored proposition by its 32-byte `blake2b256(propBytes)` key, re-verifying the hash. */
  def getMinerProposition(minerHash: Array[Byte]): Option[Array[Byte]] = {
    if (minerHash == null || minerHash.length != 32) None
    else KeyValueStore.orThrow(kvstore.get(MDDatabase.minerPropKey(minerHash)))
      .filter(propBytes =>
        propBytes.nonEmpty && propBytes.length <= MinerProposition.MaxPropBytes &&
          MinerProposition.matchesHash(propBytes, minerHash))
  }

  def isMinerPropsBackfilled: Boolean =
    KeyValueStore.orThrow(kvstore.get(MINER_PROPS_BACKFILLED)).isDefined

  def markMinerPropsBackfilled(): Boolean =
    kvstore.put(MINER_PROPS_BACKFILLED, Array[Byte](1)).isRight

  def getSchemaVersion: Option[Int] =
    KeyValueStore.orThrow(kvstore.get(SCHEMA_VERSION))
      .filter(_.length == 4)
      .map(bytes => scorex.utils.Ints.fromByteArray(bytes))

  def setSchemaVersion(version: Int): Boolean =
    kvstore.put(SCHEMA_VERSION, scorex.utils.Ints.toByteArray(version)).isRight

  /** Every key, so a version this build cannot read leaves nothing behind. */
  def clearAll(): Boolean =
    getAll.map(entry => kvstore.delete(entry._1).isRight).forall(identity)

  /**
   * Clears the store and stamps it when the stored schema is below this build's or absent, and
   * stamps only if the clear completed. Nothing kept here is authoritative, so dropping it costs
   * only the republish that refills it.
   *
   * @return whether anything was cleared
   */
  def migrate(): Boolean = {
    if (getSchemaVersion.exists(_ >= Schema)) false
    else if (!clearAll()) false
    else {
      setSchemaVersion(Schema)
      true
    }
  }

  def close(): Unit = KeyValueStore.orThrow(kvstore.close())
}

object MDDatabase {
  private final val MD_DIR = ".lithos/md"
  private final val DATA_BOX_TOKEN = Blake2b256.hash("DATA_BOX_TOKEN")
  private final val SCHEMA_VERSION = Blake2b256.hash("SCHEMA_VERSION")
  private final val MINER_PROPS_BACKFILLED = Blake2b256.hash("MINER_PROPS_BACKFILLED")
  private final val MINER_PROP_PREFIX = "miner-prop/".getBytes(StandardCharsets.UTF_8)

  private def minerPropKey(minerHash: Array[Byte]): Array[Byte] = {
    val key = new Array[Byte](MINER_PROP_PREFIX.length + minerHash.length)
    System.arraycopy(MINER_PROP_PREFIX, 0, key, 0, MINER_PROP_PREFIX.length)
    System.arraycopy(minerHash, 0, key, MINER_PROP_PREFIX.length, minerHash.length)
    key
  }

  /** Bump whenever a key's meaning or encoding changes or when the MinerDictionary is reset
   *  Anything below it is discarded, not read. */
  final val Schema: Int = 3
}
