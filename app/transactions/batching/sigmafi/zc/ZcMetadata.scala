package transactions.batching.sigmafi.zc

import sigmafi.zc.{ZcKind, ZcMarket}

/**
 * zcs1 token metadata: the EIP-4 name, description and decimals of bond units, shares and wrap receipts, built only
 * from chain data so every client writes the same bytes. Descriptions are compact JSON in a fixed key order. Display
 * only: nothing is ever verified from them.
 */
object ZcMetadata {

  final val Version = "1"
  final val ShareDecimals = "6"
  final val BondDecimals = "0"
  final val Verify = "Verify on chain."

  /**
   * Every token of one kind has the same name, but a series' units: theirs ends in the series' code. What sets two others
   * apart is the description and the token id.
   */
  final val BondName = "ZC Bond Unit"
  final val ShareName = "ZC Bond Shares"
  final val WrapName = "SigmaFi Wrap Receipt"
  final val SeriesName = "ZC Pool Series"

  /**
   * A series' code: the start of its slot token's id, which only its pool and slots hold. The unit's own id is the hash of
   * the mint request that holds the name, so no name can carry it.
   */
  def seriesCode(slotToken: String): String = id6(slotToken).toUpperCase
  def seriesName(slotToken: String): String = s"$SeriesName #${seriesCode(slotToken)}"

  /** Units of series minted until 30 December 2026 keep one of these. The last carries the code too, after a colon. */
  private val oldSeriesName = "ZC Pooled Bond Series|ZCS-Series-(ERG|SigUSD)-[0-9]+"
  private def colonSeriesName(slotToken: String): String = s"$SeriesName: ${seriesCode(slotToken)}"

  type Field = (String, String)

  /** What a bond's metadata is built from. `rule` is from [[ruleFields]]. */
  final case class BondFacts(market: ZcMarket, asset: String, principal: Long, repayment: Long, start: Long,
                             maturity: Long, rule: Seq[Field])

  /** A share auction's terms: opening and floor bps, the blocks its price takes to halve and its expiry, and the in-kind threshold. */
  final case class Auction(openingBps: Long, floorBps: Long, length: Long, expiry: Long, threshold: Long) {
    def selective: Boolean = threshold != Long.MaxValue
  }

  /** A raw amount in the market's unit: no trailing zeros, no trailing point, no separators. */
  def number(raw: Long, m: ZcMarket): String = plain(BigDecimal(raw) / BigDecimal(10).pow(m.decimals))

  /** Basis points as a percentage: 9000 is "90", 9050 is "90.5". */
  def percent(bps: Long): String = plain(BigDecimal(bps) / 100)

  private def plain(d: BigDecimal): String = d.bigDecimal.stripTrailingZeros.toPlainString

  def id6(id: String): String = id.take(6).toLowerCase

  def str(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  def json(fields: Seq[Field]): String = fields.map { case (k, v) => s"${str(k)}:$v" }.mkString("{", ",", "}")

  /** The fields naming a liquidation rule. */
  def ruleFields(rule: ZcRule, payload: Seq[Long], liqHash: String): Seq[Field] = rule match {
    case ZcRule.Maturity => Seq("rule" -> str("maturity"))
    case ZcRule.Oracle if payload.nonEmpty => Seq("rule" -> str("oracle"), "ratio" -> percent(payload.head))
    case _ => Seq("rule" -> str("other"), "ruleHash" -> str(liqHash.take(8)))
  }

  private def terms(f: BondFacts): Seq[Field] = Seq(
    "principal" -> number(f.principal, f.market), "repayment" -> number(f.repayment, f.market),
    "start" -> f.start.toString, "maturity" -> f.maturity.toString) ++ f.rule

  /** A bond unit's (name, description, decimals). */
  def bond(f: BondFacts): Seq[String] = Seq(
    BondName,
    json(Seq("zcs" -> Version, "type" -> str("bond unit"), "market" -> str(f.market.name)) ++ terms(f) ++
      Seq("note" -> str(Verify))),
    BondDecimals)

  /** Shares' (name, description, decimals), naming the bond only when the writer knows it. */
  def shares(m: ZcMarket, auction: Option[Auction], bond: Option[BondFacts]): Seq[String] = {
    val whole = plain(BigDecimal(ZcPricing.ShareCount) / BigDecimal(10).pow(ShareDecimals.toInt))
    val kind = auction.fold("shares")(a => if (a.selective) "selective shares" else "auction shares")
    val head = Seq("zcs" -> Version, "type" -> str(kind), "shares" -> whole)
    val what = bond.fold(Seq("market" -> str(m.name), "via" -> str("lend offer")))(b =>
      Seq("bond" -> str(id6(b.asset)), "market" -> str(m.name)) ++ terms(b))
    val sale = auction.toSeq.map(a => "auction" ->
      json(Seq("from" -> percent(a.openingBps), "to" -> percent(a.floorBps), "blocks" -> a.length.toString,
        "expiry" -> a.expiry.toString) ++ (if (a.selective) Seq("threshold" -> a.threshold.toString) else Seq.empty)))
    Seq(ShareName, json(head ++ what ++ sale ++ Seq("note" -> str(Verify))),
      ShareDecimals)
  }

  /** A wrap receipt's (name, description, decimals). */
  def receipt(wrapped: String, amount: Long): Seq[String] = Seq(
    WrapName,
    json(Seq("zcs" -> Version, "type" -> str("wrap receipt"), "token" -> str(wrapped), "amount" -> amount.toString,
      "note" -> str(Verify))),
    "0")

  /**
   * Whether `name` is one zcs1 gives token `id`, minted by a `minter` box that held `held` (a share's bond asset, a
   * receipt's wrapped token, a series' slot token): the name it writes now, or one that tokens made before it keep. It says nothing of
   * where a token came from, since anyone can mint one with any name.
   */
  def standardName(minter: ZcKind, id: String, held: Option[String], name: String): Boolean = minter match {
    case ZcKind.Order | ZcKind.PricedOrder => name == BondName || name == s"ZCS-Bond-Unit-${id6(id)}"
    case ZcKind.FractionalMint | ZcKind.DutchAuctionMint => standardShareName(name) ||
      held.exists(bond => name == s"ZCS-Bond-Shares-${id6(bond)}")
    case ZcKind.WrapMint => name == WrapName || held.exists(token => name == s"ZCS-Wrap-${id6(token)}")
    case ZcKind.SeriesMint => name.matches(oldSeriesName) || held.exists(slot => name == seriesName(slot) || name == colonSeriesName(slot))
    case _ => false
  }

  /** Whether `name` is one zcs1 gives shares whose bond is not known yet, as a lend offer's delivery. */
  def standardShareName(name: String): Boolean = name == ShareName || name == "ZCS-Bond-Shares"
}
