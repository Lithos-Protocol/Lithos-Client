package sigmafi.zc

import org.bouncycastle.util.encoders.Hex
import scorex.crypto.hash.Blake2b256
import sigma.VersionContext
import sigma.ast.ErgoTree
import work.lithos.mutations.Contract

import java.nio.charset.StandardCharsets.UTF_8

/**
 * A repayment asset. Every per-market contract compiles it in, so each market has its own tree of each one.
 *
 * Only ERG and SigUSD have a price oracle, and with it every contract. The others have the bond, the fixed order, the
 * fixed-price ask and the Dutch share mint alone. Nothing may value them: whatever measures collateral or a reserve
 * asks `hasOracle` first, and never takes "not ERG" for SigUSD.
 */
sealed abstract class ZcMarket(val name: String, val tokenId: Option[String], val decimals: Int, val hasOracle: Boolean) {
  override def toString: String = name
}

object ZcMarket {
  case object Erg extends ZcMarket("ERG", None, 9, hasOracle = true)
  case object SigUsd extends ZcMarket("SigUSD", Some(ZcContracts.SigUsdId), 2, hasOracle = true)

  /** A market with no oracle. Its name and decimals are the token's own, from the box that issued it. */
  sealed abstract class TokenMarket(name: String, id: String, decimals: Int)
    extends ZcMarket(name, Some(id), decimals, hasOracle = false)
  case object Rsn extends TokenMarket("RSN", "8b08cdd5449a9592a9e79711d7d79249d7a03c535d17efaee83e216e80a44c4b", 3)
  case object Lit extends TokenMarket("LIT", "c1980d829988229516430a47a5eca376060b6ce859616db0936e78ab25cb6de7", 9)
  case object Cypx extends TokenMarket("CYPX", "01dce8a5632d19799950ff90bca3b5d0ca3ebfa8aaafd06f0cc6dd1e97150e7f", 4)
  case object SigRsv extends TokenMarket("SigRSV", "003bd19d0187117f130b62e1bcab0939929ff5c7709f843c5c4dd158949285d0", 0)
  case object RsBtc extends TokenMarket("rsBTC", "7a51950e5f548549ec1aa63ffdc38279505b11e7e803d01bcf8347e0123c88b0", 8)
  case object RsFiro extends TokenMarket("rsFIRO", "581d7df25808881b2b8b9b4e03e2f637c46a94f74a69a5da36434125bacb4e08", 8)
  case object RsAda extends TokenMarket("rsADA", "e023c5f382b6e96fbd878f6811aac73345489032157ad5affb84aefd4956c297", 6)
  case object Hns extends TokenMarket("HNS", "edaa0362f492cbb7c284a76d1bab12ff3468061e00b73db4a3f2cebc5aec77b3", 6)
  /** The token issued again after the 2026 breach, not the older MEW. */
  case object Meow extends TokenMarket("MEOW", "d4f0192622b440afc09711aa0545eacd04d78ad3f8a063523f451e10d3d0e6ef", 2)
  case object Quacks extends TokenMarket("QUACKS", "089990451bb430f05a85f4ef3bcb6ebf852b3d6ee68d86d78658b9ccef20074f", 6)

  /** The markets with a price oracle: the only ones with lend offers, series, guards, yields and the oracle rule's early path. */
  val withOracle: Seq[ZcMarket] = Seq(Erg, SigUsd)

  /** The ten markets without one. */
  val tokenMarkets: Seq[ZcMarket] = Seq(Rsn, Lit, Cypx, SigRsv, RsBtc, RsFiro, RsAda, Hns, Meow, Quacks)

  /** Every market the pinned set compiles. */
  val all: Seq[ZcMarket] = withOracle ++ tokenMarkets

  def named(name: String): Option[ZcMarket] = all.find(_.name.equalsIgnoreCase(name))

  /** The market repaid in `tokenId`, None being ERG. A token of no market is None. */
  def of(tokenId: Option[String]): Option[ZcMarket] = all.find(_.tokenId == tokenId)
}

/**
 * A ZC box contract, by its name in the pins. `perMarket` ones have one tree in each market that has them; the rest have
 * one tree for every market.
 */
sealed abstract class ZcKind(val name: String, val perMarket: Boolean) {
  override def toString: String = name
}

object ZcKind {
  case object BondVault extends ZcKind("BondVault", false)
  case object FractionalVault extends ZcKind("FractionalVault", false)
  case object FractionalMint extends ZcKind("FractionalMint", false)
  case object DutchAuctionVault extends ZcKind("DutchAuctionVault", false)
  case object WrapVault extends ZcKind("WrapVault", false)
  case object WrapMint extends ZcKind("WrapMint", false)
  case object Bond extends ZcKind("Bond", true)
  case object Order extends ZcKind("Order", true)
  case object PricedOrder extends ZcKind("PricedOrder", true)
  case object LendOffer extends ZcKind("LendOffer", true)
  case object SaleOrder extends ZcKind("SaleOrder", true)
  case object PricedAsk extends ZcKind("PricedAsk", true)
  case object DutchAuctionMint extends ZcKind("DutchAuctionMint", true)
  case object LotAuction extends ZcKind("LotAuction", true)

  /** A series waiting to be minted. */
  case object SeriesMint extends ZcKind("PoolMint", true)
  case object SeriesPool extends ZcKind("PoolGuard", true)
  /** One loan in a series' custody. */
  case object SeriesSlot extends ZcKind("BondSlot", true)
  /** A resting deposit or redemption. */
  case object SeriesIntent extends ZcKind("PoolIntent", true)
  /** A protected deposit, which only a block builder's proof fills. */
  case object SeriesProtected extends ZcKind("LithosOrder", true)

  /** The standard's box contracts, then the series pools'. */
  val standard: Seq[ZcKind] = Seq(BondVault, FractionalVault, FractionalMint, DutchAuctionVault, WrapVault, WrapMint,
    Bond, Order, PricedOrder, LendOffer, SaleOrder, PricedAsk, DutchAuctionMint, LotAuction)
  val series: Seq[ZcKind] = Seq(SeriesMint, SeriesPool, SeriesSlot, SeriesIntent, SeriesProtected)
  val all: Seq[ZcKind] = standard ++ series

  def named(name: String): Option[ZcKind] = all.find(_.name == name)
}

/**
 * An expression a host box runs from a context variable. A box commits to blake2b256 of its bytes, never to a
 * tree, so nothing is ever locked under one.
 */
sealed abstract class ZcExpression(val name: String, val perMarket: Boolean) {
  override def toString: String = name
}

object ZcExpression {
  /** Sells a defaulted loan's collateral out of its lender's vault, which names it only while it sells. */
  case object VaultSale extends ZcExpression("VaultSale", false)
  case object AuctionLiquidation extends ZcExpression("AuctionLiquidation", false)
  case object OracleLiquidation extends ZcExpression("ERG_SigUSD_Liquidation", false)
  case object CollateralPolicy extends ZcExpression("ERG_SigUSD_CollateralPolicy", true)
  case object FillGuard extends ZcExpression("ERG_SigUSD_FillGuard", true)
  case object YieldOrderPricing extends ZcExpression("YieldOrder_Pricing", true)
  case object YieldAskPricing extends ZcExpression("YieldAsk_Pricing", true)
  case object GuardedYieldPricing extends ZcExpression("ERG_SigUSD_GuardedYield_Pricing", true)
  case object CurveOrderPricing extends ZcExpression("CurveOrder_Pricing", true)

  /** A series pool's operations, one of which every spend of a pool runs, then its default pricing and settlement rules. */
  case object SeriesFillPrimary extends ZcExpression("FillPrimary", true)
  case object SeriesBuySecondary extends ZcExpression("BuySecondary", true)
  case object SeriesDepositRedeem extends ZcExpression("DepositRedeem", true)
  case object SeriesSweepSlots extends ZcExpression("SweepSlots", true)
  case object SeriesRefresh extends ZcExpression("Refresh", true)
  case object SeriesRefillErg extends ZcExpression("RefillErg", true)
  /** Opens a renewing pool's withdrawal window, then starts its next cycle. */
  case object SeriesRenew extends ZcExpression("Renew", true)
  case object SeriesCurvePricing extends ZcExpression("CurvePricing", true)
  case object SeriesAuctionSettlement extends ZcExpression("AuctionSettlement", true)
  /** The unit rule a lend offer names to buy units of a series on those defaults, run in place of its collateral policy. */
  case object SeriesUnitClaim extends ZcExpression("UnitClaim", true)

  val standard: Seq[ZcExpression] = Seq(VaultSale, AuctionLiquidation, OracleLiquidation, CollateralPolicy, FillGuard,
    YieldOrderPricing, YieldAskPricing, GuardedYieldPricing, CurveOrderPricing)
  val series: Seq[ZcExpression] = Seq(SeriesFillPrimary, SeriesBuySecondary, SeriesDepositRedeem, SeriesSweepSlots,
    SeriesRefresh, SeriesRefillErg, SeriesRenew, SeriesCurvePricing, SeriesAuctionSettlement, SeriesUnitClaim)
  val all: Seq[ZcExpression] = standard ++ series

  def named(name: String): Option[ZcExpression] = all.find(_.name == name)
}

/**
 * One pinned box contract: its kind, its market (None when shared) and its tree. `earlier` marks one this client reads and
 * spends, but makes no box under.
 */
final case class ZcScript(kind: ZcKind, market: Option[ZcMarket], contract: Contract, earlier: Boolean = false) {
  val ergoTreeHex: String = contract.ergoTreeHex
  /** What another contract pins, and what a box's script-hash register holds for a script. */
  val treeHash: String = Hex.toHexString(Blake2b256.hash(contract.propBytes))
  /** The node index's template hash: every market of one kind shares it. */
  val templateHash: String = Hex.toHexString(Blake2b256.hash(contract.ergoTree.template))
  def label: String = market.fold(kind.name)(m => s"${kind.name} $m")
}

/** One pinned expression: `bytes` go in the spender's context variable, `hash` is what a host box commits to. */
final case class ZcExpr(expression: ZcExpression, market: Option[ZcMarket], bytes: Array[Byte]) {
  val hash: String = Hex.toHexString(Blake2b256.hash(bytes))
  def label: String = market.fold(expression.name)(m => s"${expression.name} $m")
}

/**
 * The SigmaFi ZC Standard and its series pools, from trees pinned at Sigma-Finance-V2 [[PinnedCommit]] and never
 * compiled here. To repin, copy that repository's two `contracts.tsv` files over [[Resource]] and [[SeriesResource]] and
 * change [[PinnedCommit]]. Terms are registers and markets are constants, so every box contract of one market is one
 * exact tree, and a box is recognised by an exact match of its whole tree. `ZcContractsSpec` holds every hash to the
 * published reference.
 */
object ZcContracts {

  /** Copy of `src/main/resources/zc-standard/contracts.tsv`. */
  final val Resource = "sigmafi/zc/contracts.tsv"
  /** Copy of `src/main/resources/zc-series/contracts.tsv`. */
  final val SeriesResource = "sigmafi/zc/series-contracts.tsv"
  final val PinnedCommit = "1d42206"

  /** The SigUSD token: the SigUSD market's repayment asset. */
  final val SigUsdId = "03faf2cb329f2e90d6d23b58d91bbb6c046aa143261cc21f52fbe2824bfcbf04"

  /** The mainnet USD oracle pool v2 NFT, compiled into every oracle rule, policy and guard. */
  final val OracleNft = "6a2b821b5727e85beb5e78b4efb9f0250d59cd48481d2ded2c23e91ba1d07c66"

  private final case class Line(name: String, market: Option[ZcMarket], tree: ErgoTree)

  private def tree(hex: String): ErgoTree =
    VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
      ErgoTree.fromHex(hex)
    }

  private def parseLines(resource: String): Seq[Line] = {
    val in = Option(getClass.getClassLoader.getResourceAsStream(resource))
      .getOrElse(throw new IllegalStateException(s"missing classpath resource $resource"))
    val text = try new String(in.readAllBytes(), UTF_8) finally in.close()
    text.replace("\r\n", "\n").split("\n").toSeq.filter(l => l.nonEmpty && !l.startsWith("#")).map { line =>
      line.split("\t") match {
        case Array(name, market, hex) =>
          val m = if (market == "-") None
            else Some(ZcMarket.named(market).getOrElse(throw new IllegalStateException(s"unknown ZC market $market")))
          Line(name, m, tree(hex))
        case _ => throw new IllegalStateException(s"malformed ZC pin line: ${line.take(80)}")
      }
    }
  }

  private lazy val lines: Seq[Line] = {
    val all = parseLines(Resource) ++ parseLines(SeriesResource)
    require(all.forall(l => ZcKind.named(l.name).isDefined || ZcExpression.named(l.name).isDefined),
      "the ZC pins name a script this client does not know")
    all
  }

  /** Every pinned box contract: six shared, eight in each market with an oracle, four in each other, then the series'. */
  lazy val scripts: Seq[ZcScript] = lines.flatMap(l => ZcKind.named(l.name).map(k => ZcScript(k, l.market, Contract(l.tree))))

  /**
   * The bond vault of clients up to 1.1.1, where every loan they made settles. It sells nothing, so whoever holds the unit
   * collects at any time.
   */
  lazy val earlierVault: ZcScript = ZcScript(ZcKind.BondVault, None, Contract(tree(EarlierVaultTree)), earlier = true)

  private final val EarlierVaultTree =
    "1bed020d0400040001000580dac4090580897a0580897a04c0944004d00f05000500050005000500d804d601e30904d602db6308a7d6" +
    "03b27202730000d6048c72030195e67201d801d605e4720195ec8f72057301927205b1a5d17302d805d606b2a5720500d6078cc77206" +
    "01d608c1a7d6099972087303d60a958f7208730472087305d1edededededededed8f8cc7a70199a3730691720799a37307907207a393" +
    "c27206c2a792c1720695917209720a7209720a93db63087206720293e4c67206040ee4c6a7040e93e4c672060502e4c6a70502efe6c6" +
    "7206060ed1ed91dad901050eb0a47308d9010741639a8c720701b0db63088c7207027309d90109414d0ed802d60b8c720902d60c8c72" +
    "090195938c720b0172059a720c8c720b02720c0172048c72030293dad901050eb0a5730ad9010741639a8c720701b0db63088c720702" +
    "730bd90109414d0ed802d60b8c720902d60c8c72090195938c720b0172059a720c8c720b02720c017204730c"

  /** Every pinned expression: three shared, then those of each market with an oracle. */
  lazy val expressions: Seq[ZcExpr] = lines.flatMap { l =>
    ZcExpression.named(l.name).map(e => ZcExpr(e, l.market, Contract(l.tree).valueBytes))
  }

  private lazy val byTree: Map[String, ZcScript] = {
    val all = (scripts :+ earlierVault).map(s => s.ergoTreeHex -> s)
    require(all.map(_._1).distinct.size == all.size, "two ZC pins share a tree")
    all.toMap
  }

  private lazy val byKind: Map[(ZcKind, Option[ZcMarket]), ZcScript] = scripts.map(s => (s.kind, s.market) -> s).toMap
  private lazy val byExpression: Map[(ZcExpression, Option[ZcMarket]), ZcExpr] =
    expressions.map(e => (e.expression, e.market) -> e).toMap

  /** The tree lengths of every box contract, so most boxes are turned away before any hashing. */
  private lazy val lengths: Set[Int] = byTree.keySet.map(_.length)

  private lazy val byExpressionHash: Map[String, ZcExpr] = expressions.map(e => e.hash -> e).toMap

  /** The box contract `ergoTreeHex` is, when it is exactly one of the pinned trees. */
  def classify(ergoTreeHex: String): Option[ZcScript] =
    if (!lengths.contains(ergoTreeHex.length)) None
    else byTree.get(ergoTreeHex).orElse(byTree.get(ergoTreeHex.toLowerCase))

  private def absent(what: String, market: Option[ZcMarket]): Nothing = throw new NoSuchElementException(market match {
    case Some(m) if !m.hasOracle => s"$m has no price oracle, so its market has no $what"
    case m => s"no pinned ZC $what for ${m.getOrElse("all markets")}"
  })

  /** The pinned `kind` of `market`, or the shared one. Throws for a contract the market does not have. */
  def script(kind: ZcKind, market: Option[ZcMarket]): ZcScript =
    byKind.getOrElse((kind, if (kind.perMarket) market else None), absent(kind.name, market))

  /** The pinned expression of `market`, or the shared one. Throws for an expression the market does not have. */
  def expression(e: ZcExpression, market: Option[ZcMarket]): ZcExpr =
    byExpression.getOrElse((e, if (e.perMarket) market else None), absent(e.name, market))

  /** The pinned expression whose bytes hash to `hashHex`. */
  def expressionByHash(hashHex: String): Option[ZcExpr] = byExpressionHash.get(hashHex.toLowerCase)

  /**
   * Each contract's template hash with its kind. Every market of one kind shares the template, so a scan by template
   * takes one read per kind, and each box found is then told apart by its exact tree. The bond vault has two.
   */
  lazy val templates: Seq[(ZcKind, String)] = ZcKind.all.map(k => k -> scripts.find(_.kind == k).get.templateHash) :+
    (ZcKind.BondVault -> earlierVault.templateHash)
}
