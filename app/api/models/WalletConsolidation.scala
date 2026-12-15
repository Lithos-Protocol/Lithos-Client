package api.models

import play.api.libs.json._

/**
 * Optional body of both consolidation routes.
 *
 * @param targetUtxos wallet boxes to aim for; `wallet.seed.target-utxos` when absent, so the boxes the
 *                    client spends in parallel are kept
 */
case class WalletConsolidationRequest(targetUtxos: Option[Int])

object WalletConsolidationRequest {
  implicit lazy val jsonFormat: Format[WalletConsolidationRequest] = Json.format[WalletConsolidationRequest]
}

/**
 * What one consolidation merges, and the wallet after it. One transaction of at most `wallet.max-inputs`
 * boxes, the oldest first, all to the first address; a wallet further over its target needs another.
 *
 * @param outcome            `eligible` when there is something to merge, `no-work` when the wallet is at or
 *                           under its target or fewer than two boxes can be spent, `awaiting-reconciliation`
 *                           while an earlier consolidation is unconfirmed
 * @param boxesNow           the wallet's boxes, those it cannot merge included
 * @param eligibleBoxes      confirmed boxes no transaction in flight owns, unlocked rewards included
 * @param boxesMerged        inputs of the transaction
 * @param boxesCreated       its wallet outputs: one, plus one per further 50 token ids
 * @param boxesAfter         the wallet's boxes once it confirms
 * @param nanoErgs           ERG of the merged boxes, before the fee
 * @param tokens             every token they hold, summed per id, all moved to the new boxes
 * @param minerFeeNanoErgs   the miner fee
 * @param reemissionNanoErgs ERG paid for re-emission tokens burnt, mainnet only
 * @param blocksUntilRent    blocks before the oldest eligible box owes storage rent
 */
case class WalletConsolidationCheck(outcome: String,
                                    targetUtxos: Int,
                                    boxesNow: Long,
                                    eligibleBoxes: Long,
                                    boxesMerged: Int,
                                    boxesCreated: Int,
                                    boxesAfter: Long,
                                    nanoErgs: String,
                                    tokens: Seq[WalletToken],
                                    minerFeeNanoErgs: String,
                                    reemissionNanoErgs: String,
                                    blocksUntilRent: Option[Long])

object WalletConsolidationCheck {
  implicit lazy val jsonFormat: Format[WalletConsolidationCheck] = Json.format[WalletConsolidationCheck]
}

/**
 * A consolidation sent.
 *
 * @param outcome `accepted`, or `uncertain` when the node's answer was lost
 * @param check   what it merged
 */
case class WalletConsolidationResult(txId: String, outcome: String, check: WalletConsolidationCheck)

object WalletConsolidationResult {
  implicit lazy val jsonFormat: Format[WalletConsolidationResult] = Json.format[WalletConsolidationResult]
}
