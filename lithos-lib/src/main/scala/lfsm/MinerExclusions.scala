package lfsm

import org.ergoplatform.appkit.NetworkType

/**
 * The client's copy of the Lithos-block detection exclusion list: blake2b256 of each excluded
 * coinbase proposition (`proveDlog` of a large mining pool's key), hex-encoded, exactly as the
 * LithosDex V2 settlement singleton's R5 lists them.
 *
 * A block whose miner key is listed never reads as a Lithos block, so a collateral box whose lender
 * key is listed gives up its block's settlement. Collateral selection reads this copy to steer
 * around such boxes. It ships with the client and must match the singleton's list; nothing is read
 * from chain.
 */
object MinerExclusions {

  /** Mainnet. Fixed when the settlement singleton is minted, and changed only with its vote. */
  final val Mainnet: Set[String] = Set.empty

  /** Testnet. */
  final val Testnet: Set[String] = Set.empty

  def forNetwork(network: NetworkType): Set[String] =
    if (network == NetworkType.MAINNET) Mainnet else Testnet
}
