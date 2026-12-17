package configs

import lfsm.MinerExclusions
import org.ergoplatform.appkit.{Address, NetworkType}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import transactions.ProtocolContracts

/**
 * The shipped exclusion list against its own addresses. Collateral selection reads the hex entries
 * and the singleton launch reads the addresses, so an entry that does not hash from its address puts
 * one list in R5 while the client steers around another.
 */
class MinerExclusionsSpec extends AnyFlatSpec with Matchers {

  private def entry(address: String): String =
    ProtocolContracts.hex(ProtocolContracts.lenderEntry(Address.create(address)))

  "MinerExclusions" should "list mainnet P2PK addresses only, each once" in {
    MinerExclusions.MainnetAddresses should not be empty
    MinerExclusions.MainnetAddresses.foreach { raw =>
      val address = Address.create(raw)
      withClue(raw) {
        address.isP2PK shouldBe true
        address.isMainnet shouldBe true
      }
    }
    MinerExclusions.MainnetAddresses.distinct.size shouldBe MinerExclusions.MainnetAddresses.size
  }

  it should "hold exactly each address's lender entry, on both networks" in {
    for (network <- Seq(NetworkType.MAINNET, NetworkType.TESTNET)) withClue(network) {
      val addresses = MinerExclusions.addressesFor(network)
      MinerExclusions.forNetwork(network) shouldBe addresses.map(entry).toSet
      MinerExclusions.forNetwork(network).size shouldBe addresses.size
    }
  }
}
