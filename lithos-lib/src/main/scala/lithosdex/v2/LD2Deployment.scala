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
  final val SETTLEMENT_NFT_TESTNET: String      = "d3e61b443c3245ef7f48c07257d5faee153c841f19a17aee04b94155834e11d2"
  final val HUB_POOL_NFT_TESTNET: String        = "e902bd55638d2b9506f0dffd9b6429563210b388fce089722edf8a10d53270b0"
  final val HUB_VAULT_NFT_TESTNET: String       = "106aa96249bef8df43970f7e3c0c84b171ad868028d6b5fe592bf1733135c555"
  final val HUB_PROVISION_TOKEN_TESTNET: String = "1d4e9133dd4c21869e153a0b5f04b5bb6f283c6bb5e12ed44619039b3cb97c8e"

  // -- Mainnet deployment IDs -------------------------------------------------------------------
  final val SETTLEMENT_NFT_MAINNET: String      = "43937511e1f9c534f8bd717a9e5c531f9942096a7b62cb647e82a11874ae07c9"
  final val HUB_POOL_NFT_MAINNET: String        = "f4ecf0a08e12605a42251ed47ee377c052a620cce544a14939d86ce3d0c63479"
  final val HUB_VAULT_NFT_MAINNET: String       = "6dd3b99fa1bc7f813e46dbd054a8cbb3cca21b2997bff6a6f268ea6c938d057b"
  final val HUB_PROVISION_TOKEN_MAINNET: String = "e454b3cbde7da19824ad9013ba659a03b6baa878815b1d4da1da193a35661867"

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
