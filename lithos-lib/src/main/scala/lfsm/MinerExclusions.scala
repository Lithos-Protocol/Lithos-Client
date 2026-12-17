package lfsm

import org.ergoplatform.appkit.NetworkType

/**
 * The client's copy of the Lithos-block detection exclusion list: blake2b256 of each excluded
 * coinbase proposition (`proveDlog` of a large mining pool's or solo miner's key), hex-encoded,
 * exactly as the LithosDex V2 settlement singleton's R5 lists them.
 *
 * A block whose miner key is listed never reads as a Lithos block, so a collateral box whose lender
 * key is listed gives up its block's settlement. Collateral selection reads this copy to steer
 * around such boxes. It ships with the client and must match the singleton's list; nothing is read
 * from chain.
 */
object MinerExclusions {

  /**
   * Mainnet excluded keys as P2PK addresses, in R5's order. The singleton launch reads these;
   * collateral selection reads their hashes in [[Mainnet]], so nothing is parsed while building blocks.
   */
  final val MainnetAddresses: Seq[String] = Seq(
    "9fQYeMEXvSfmL2iUfsDDJ88SVtuPuvTZiB5aR19nKeCKSACVmgx", // 2Miners
    "9gLHUWsNSjEi957E23ChviPKGnD76DoMuNg5ykjrvrvTBZTo5qv", // HeroMiners
    "9gt6gUHYWFS9u448GyP5eqvCTk3eRHcdcC4JcReJxKFmviztSEV", // large solo miner
    "9fbZfAeTPGsrb6KYgAzq7uLA8U9JfgH5qutSWStJcbKdVy3v7Dr", // 2Miners solo
    "9h63FtUFfabZgkcnuQEKgMQtLggmL28NwGkTECRpNu1ruWTwpCZ", // CruxPool
    "9gsbKAia1ARpA2zyotMzrWnJvmfuqcPemue5pfbm87Mnt5h1Tmm", // Kryptex
    "9eZ8u92tKiXZrojwjsHcdkPgQEDhpRSfcUZ2LnGrBe7qtyeUNJ8"  // WoolyPooly
  )

  /** Mainnet entries, one per address above. Fixed when the settlement singleton is minted, and changed only with its vote. */
  final val Mainnet: Set[String] = Set(
    "275d0d73faceae8743486a0e5d2353096122030af42cfe4e36c3319bf4c562b1", // 2Miners
    "6ee833134aad7bf09615c2f60703f909c62414992e813acee075bd9d9fcce978", // HeroMiners
    "c9fa9ad1dd34c70f695fd3cff7eecbaec0f53c62eb84da8e0057b889ec24d1af", // large solo miner
    "ca70986e1ccddda2d09dbcfcfff643a123c05643b1b8ca7f517c68302e9e23f7", // 2Miners solo
    "8036b5b21db30e6f86230538a4a348feff5f092fe483b42471ecab7e784bae44", // CruxPool
    "6c6c491b8d1d38ae562fa740eedcd59eb18812b6d1128069df6fd2508e09ef7c", // Kryptex
    "bddbc2d28502319a39ec8bf4fe31bd8aee63eea905be50e4580ac136ea5bf406"  // WoolyPooly
  )

  /** Testnet excluded keys as P2PK addresses, and their entries in [[Testnet]]. */
  final val TestnetAddresses: Seq[String] = Seq.empty

  /** Testnet. */
  final val Testnet: Set[String] = Set.empty

  def forNetwork(network: NetworkType): Set[String] =
    if (network == NetworkType.MAINNET) Mainnet else Testnet

  def addressesFor(network: NetworkType): Seq[String] =
    if (network == NetworkType.MAINNET) MainnetAddresses else TestnetAddresses
}
