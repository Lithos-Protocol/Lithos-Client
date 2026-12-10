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
  final val SETTLEMENT_NFT_TESTNET: String      = "3cd7a34306d1c1afc01e3a2ba9cc0d5ee6ff4a16261da52df599640833415429"
  final val HUB_POOL_NFT_TESTNET: String        = ""
  final val HUB_VAULT_NFT_TESTNET: String       = ""
  final val HUB_PROVISION_TOKEN_TESTNET: String = ""

  // -- Mainnet deployment IDs (populated only at mainnet launch) ---------------------------------
  final val SETTLEMENT_NFT_MAINNET: String      = ""
  final val HUB_POOL_NFT_MAINNET: String        = ""
  final val HUB_VAULT_NFT_MAINNET: String       = ""
  final val HUB_PROVISION_TOKEN_MAINNET: String = ""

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
