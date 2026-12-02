package lfsm

import lfsm.states.PlasmaDictionary
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{Address, ErgoValue, NetworkType}
import org.ergoplatform.appkit.scalaapi.scalaByteType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scorex.crypto.hash.Blake2b256
import sigma.Colls
import sigma.ast.ErgoTree
import sigma.data.{CAND, SigmaBoolean}
import storage.{InMemoryKeyValueStore, KeyValueMutation}
import support.{FakeNodeContext, SyncFixtures}
import work.lithos.mutations.Contract

class MinerPropositionSpec extends AnyFlatSpec with Matchers {

  private def distinctContracts(count: Int): Seq[Contract] = {
    val (_, _, wallet) = FakeNodeContext(numAddresses = count)
    (0 until count).map(i => Contract.fromAddress(wallet.prover.getEip3Addresses.get(i)))
  }

  "MinerProposition" should "extract and round-trip a P2PK proposition from CTX_SIGNER bytes" in {
    val contract = distinctContracts(1).head

    val extracted = MinerProposition.extract(contract.valueBytes, contract.hashedPropBytes)
    extracted shouldBe defined
    extracted.get should contain theSameElementsInOrderAs contract.propBytes

    val fromHex = MinerProposition.extractFromContextHex(
      ErgoValue.of(Colls.fromArray(contract.valueBytes), scalaByteType).toHex,
      contract.hashedPropBytes)
    fromHex shouldBe defined
    fromHex.get should contain theSameElementsInOrderAs contract.propBytes

    val rebuilt = MinerProposition.toContract(extracted.get, contract.hashedPropBytes)
    rebuilt shouldBe defined
    rebuilt.get.ergoTreeHex shouldEqual contract.ergoTreeHex
  }

  it should "extract and round-trip a compound SigmaBoolean proposition (CAND of two keys)" in {
    val contracts = distinctContracts(2)
    val dlogs: Seq[SigmaBoolean] = contracts.map(_.sigmaBoolean.get)
    val compound = Contract(ErgoTree.fromProposition(CAND(dlogs)))

    val extracted = MinerProposition.extract(compound.valueBytes, compound.hashedPropBytes)
    extracted shouldBe defined
    extracted.get should contain theSameElementsInOrderAs compound.propBytes
    MinerProposition.toContract(extracted.get, compound.hashedPropBytes).map(_.ergoTreeHex) shouldEqual
      Some(compound.ergoTreeHex)
  }

  it should "reject hash mismatches, non-SigmaProp values, non-constant scripts, and oversized inputs" in {
    val contracts = distinctContracts(2)
    val first = contracts.head
    val second = contracts(1)

    MinerProposition.extract(first.valueBytes, second.hashedPropBytes) shouldBe None
    MinerProposition.extract(first.valueBytes, Array.fill[Byte](16)(1)) shouldBe None
    MinerProposition.extract(Array.emptyByteArray, first.hashedPropBytes) shouldBe None
    MinerProposition.extract(Array.fill[Byte](MinerProposition.MaxPropBytes + 1)(1),
      first.hashedPropBytes) shouldBe None

    // Valid serialized ErgoValue, but Long rather than Coll[Byte] / SSigmaProp
    MinerProposition.extractFromContextHex(ErgoValue.of(42L).toHex, first.hashedPropBytes) shouldBe None
    // Malformed bytes
    MinerProposition.extract(Array[Byte](0x7f, 0x01, 0x02), first.hashedPropBytes) shouldBe None
    // Non-constant script (HEIGHT > 0)
    val nonConst = Contract.fromErgoScript(NetworkType.MAINNET,
      new org.ergoplatform.appkit.Constants(), "sigmaProp(HEIGHT > 0)", Seq.empty)
    MinerProposition.extract(nonConst.valueBytes, nonConst.hashedPropBytes) shouldBe None
    MinerProposition.toContract(nonConst.propBytes, nonConst.hashedPropBytes) shouldBe None
  }

  "MDDatabase" should "store, batch-store, verify, and track backfill state for miner propositions" in {
    val store = new InMemoryKeyValueStore
    val db = new MDDatabase(store)
    val contracts = distinctContracts(4)

    db.isMinerPropsBackfilled shouldBe false
    db.getMinerProposition(contracts.head.hashedPropBytes) shouldBe None

    db.putMinerProposition(contracts.head.hashedPropBytes, contracts.head.propBytes) shouldBe true
    // Hash mismatch must be refused
    db.putMinerProposition(contracts(1).hashedPropBytes, contracts.head.propBytes) shouldBe false
    db.getMinerProposition(contracts.head.hashedPropBytes).map(Hex.toHexString) shouldEqual
      Some(contracts.head.ergoTreeHex)

    // Batch write ignores invalid entries while persisting valid ones
    val batch = Map(
      contracts(1).hashedPropBytesHex -> contracts(1).propBytes,
      contracts(2).hashedPropBytesHex -> contracts(2).propBytes,
      contracts(3).hashedPropBytesHex -> contracts.head.propBytes, // mismatch
      "not-hex" -> contracts.head.propBytes
    )
    db.putMinerPropositions(batch) shouldBe true
    db.getMinerProposition(contracts(1).hashedPropBytes).map(Hex.toHexString) shouldEqual
      Some(contracts(1).ergoTreeHex)
    db.getMinerProposition(contracts(2).hashedPropBytes).map(Hex.toHexString) shouldEqual
      Some(contracts(2).ergoTreeHex)
    db.getMinerProposition(contracts(3).hashedPropBytes) shouldBe None

    // Corrupted bytes on disk are rejected on read
    val corruptKey = "miner-prop/".getBytes("UTF-8") ++ contracts(1).hashedPropBytes
    store.write(Seq(KeyValueMutation.Put(corruptKey, contracts(2).propBytes))) shouldBe Right(())
    db.getMinerProposition(contracts(1).hashedPropBytes) shouldBe None

    db.markMinerPropsBackfilled() shouldBe true
    db.isMinerPropsBackfilled shouldBe true
  }

  "PlasmaDictionary.foreachEntry" should "visit every user key-value entry without infinity sentinels" in {
    val entries = SyncFixtures.plasmaEntries(25, 24)
    val dict = PlasmaDictionary.empty()
    dict.insert(entries: _*)

    val visited = scala.collection.mutable.Map.empty[String, Array[Byte]]
    dict.foreachEntry { (k, v) =>
      visited += Hex.toHexString(k) -> v
      // Mutate returned copies to verify defensive copying
      k(0) = (k(0) ^ 0xff).toByte
      v(0) = (v(0) ^ 0xff).toByte
    }

    visited.size shouldEqual entries.size
    // Second read sees unmodified bytes
    val reread = scala.collection.mutable.Map.empty[String, Array[Byte]]
    dict.foreachEntry { (k, v) => reread += Hex.toHexString(k) -> v }
    entries.foreach { case (k, v) =>
      reread(Hex.toHexString(k)) should contain theSameElementsInOrderAs v
    }
  }
}
