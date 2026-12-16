package lithosdex.v2

import lithosdex.LDHelpers
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.sdk.ErgoId

/**
 * Shipped per-network LithosDex V2 deployment identities, parallel to `LFSMHelpers` and `LDHelpers`.
 *
 * Empty strings indicate that no V2 deployment has been shipped for that network yet; callers treat
 * absent IDs as inactive unless `batching.arb.lithosdexV2.*` overrides them in configuration.
 */
object LD2Deployment {

  // -- Testnet deployment IDs ------------
  final val SETTLEMENT_NFT_TESTNET: String      = "e2fa02b721d3241d031268d0252b2ab9f7b2be4578185dffb28a56a3266a89cb"
  final val HUB_POOL_NFT_TESTNET: String        = "8aa498ee32d7680d95e2eb81e5fd3233432cb5a58805e6f20daa1f6f65de7513"
  final val HUB_VAULT_NFT_TESTNET: String       = "ba3c05c7f7d23b30ec5f7d3d3e208bcc8a2be5c54ff7061beb8becb3bd5518a4"
  final val HUB_PROVISION_TOKEN_TESTNET: String = "dc964bf258e07b78f4eb2c2c1848200a33c8886f920671c96b090c7962cf6b3c"

  // -- Mainnet deployment IDs -------------------------------------------------------------------
  final val SETTLEMENT_NFT_MAINNET: String      = "5cfadd8a09a53c556d61b2a9ccd13ab5079056c52c6dce5e497f15175a97c2d9"
  final val HUB_POOL_NFT_MAINNET: String        = "b46443d8483517c523df17b31283f4f48816a1550f2a0e1574370bd784b097ee"
  final val HUB_VAULT_NFT_MAINNET: String       = "dcaef15a234d2fbfb094bd0491578b97addf5c0a22c6650ca33cd346b03f8c4c"
  final val HUB_PROVISION_TOKEN_MAINNET: String = "a628cf1183f4046ba31823d5ff24ab9b80ba2a91a32436ad43eeb94af51a61d5"

  /** Shipped settlement singleton NFT for `network`, or `None` until that network is deployed. */
  def settlementNft(network: NetworkType): Option[ErgoId] =
    parseId(network match {
      case NetworkType.MAINNET => SETTLEMENT_NFT_MAINNET
      case NetworkType.TESTNET => SETTLEMENT_NFT_TESTNET
    })

  /**
   * Shipped canonical ERG/LIT hub full-range IDs for `network`, or `None` until all three hub IDs
   * are populated for that network. Refuses a partially populated triplet.
   */
  def hubIds(network: NetworkType): Option[LD2Scripts.FullRangeIds] = {
    val (poolRaw, vaultRaw, provRaw) = network match {
      case NetworkType.MAINNET => (HUB_POOL_NFT_MAINNET, HUB_VAULT_NFT_MAINNET, HUB_PROVISION_TOKEN_MAINNET)
      case NetworkType.TESTNET => (HUB_POOL_NFT_TESTNET, HUB_VAULT_NFT_TESTNET, HUB_PROVISION_TOKEN_TESTNET)
    }
    (parseId(poolRaw), parseId(vaultRaw), parseId(provRaw)) match {
      case (Some(pool), Some(vault), Some(prov)) =>
        Some(LD2Scripts.FullRangeIds(pool, vault, prov, tokenX = None, tokenY = LDHelpers.getTokenY(network)))
      case (None, None, None) => None
      case _ =>
        throw new IllegalStateException(s"Partial LithosDex V2 hub deployment constants on $network")
    }
  }

  private def parseId(raw: String): Option[ErgoId] = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) None
    else {
      require(trimmed.matches("(?i)[0-9a-f]{64}"), s"Malformed LithosDex V2 deployment ID: $trimmed")
      Some(ErgoId.create(trimmed))
    }
  }
}
