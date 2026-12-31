package transactions.batching.sigmafi.zc

import node.model.{NodeAsset, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{ErgoType, ErgoValue}
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket, ZcScript}

import scala.util.Try

/** A ZC box this client read: its contract, and the script hash it names for an owner, borrower or seller. */
sealed trait ZcRecord {
  def box: NodeBox
  def script: ZcScript
  def boxId: String = box.boxId
  /** The party the box names by script hash, which zcs1 script disclosure covers. */
  def namedHash: Option[String]
  /** The hash of the script a spend of the box may have to pay: the party it names, or the borrower behind a series' loan. */
  def scriptHash: Option[String] = namedHash
}

/**
 * An `Order` or `PricedOrder`. `terms` is R4: 0 repayment, 1 principal nanoERG, 2 repayment ERG floor, 3 maturity
 * height, duration or (window) least duration, 4 expiry height, 5 expiry fee, 6 mode (0 fixed, 1 from the fill,
 * 2 window), 7 on a payload only the liquidation rule reads. `guardHash` is the optional fill guard; a priced
 * order's `pricingHash` and R9 `pricingTerms` price its principal, whose stored amounts are then floors. `policies`
 * is how many entries a priced order's R8 holds; its shell fills only with exactly two.
 */
final case class ZcOrder(box: NodeBox, script: ZcScript, market: ZcMarket, terms: IndexedSeq[Long],
                         principalTokens: Seq[NodeAsset], borrowerHash: String, liqHash: String,
                         guardHash: Option[String], pricingHash: Option[String], pricingTerms: IndexedSeq[Long],
                         policies: Int = 0)
  extends ZcRecord {
  def namedHash: Option[String] = Some(borrowerHash)
  def priced: Boolean = script.kind == ZcKind.PricedOrder
  def repayment: Long = terms(0)
  def principalErg: Long = terms(1)
  def expiry: Long = terms(4)
  def expiryFee: Long = terms(5)
  def mode: Long = terms(6)
  def payload: IndexedSeq[Long] = terms.drop(7)
  /** The principal in the market's unit: nanoERG, or the one principal token's amount. */
  def principal: Long = if (market.tokenId.isEmpty) principalErg else principalTokens.headOption.fold(0L)(_.amount)
}

/** A live bond: holds its asset's two locked units first, then the collateral. R9 is (fee reserve, start, maturity). */
final case class ZcBond(box: NodeBox, script: ZcScript, market: ZcMarket, terms: IndexedSeq[Long],
                        principalTokens: Seq[NodeAsset], borrowerHash: String, liqHash: String, feeReserve: Long,
                        start: Long, maturity: Long) extends ZcRecord {
  def namedHash: Option[String] = Some(borrowerHash)
  def asset: String = box.assets.head.tokenId
  def repayment: Long = terms(0)
  def collateral: Seq[NodeAsset] = box.assets.drop(1)
  def collateralErg: Long = box.value - feeReserve
}

/**
 * A `BondVault` holding a settlement: the asset's two units, then the proceeds. R4 names the bond box that settled. After a
 * default it may first sell what it holds, which `state` says.
 */
final case class ZcSettlement(box: NodeBox, script: ZcScript, bondBoxId: String, liquidated: Boolean,
                              state: ZcVaultState = ZcVaultState.Plain) extends ZcRecord {
  /** The borrower does not own the box, so it is no party's: only what a sale leaves may have to be paid. */
  def namedHash: Option[String] = None
  override def scriptHash: Option[String] = sale.map(_.borrowerHash)
  def asset: String = box.assets.head.tokenId
  def proceeds: Seq[NodeAsset] = box.assets.drop(1)
  /** The sale it runs, by the rule and on terms this client can price. */
  def sale: Option[ZcSaleTerms] = state match { case ZcVaultState.Selling(terms) => Some(terms); case _ => None }
  /** The first height whoever holds the unit collects without the sale rule, whatever that says. */
  def lastResort: Long = box.creationHeight.toLong + ZcSalePricing.LastResort + 1L
  /** The first height whoever holds the unit may collect, or None when that is at once. */
  def collectableFrom: Option[Long] = state match {
    case ZcVaultState.Plain => None
    case ZcVaultState.Selling(terms) => Some(math.min(terms.downAt, lastResort))
    case ZcVaultState.Unknown => Some(lastResort)
  }
  def collectable(height: Long): Boolean = collectableFrom.forall(height >= _)
  /** The registers a successor keeps: R4 the bond box and R5 whether it was liquidated. Anything after is dropped. */
  def schemaRegisters: Int = 2
}

/**
 * A `LendOffer`. `terms` is R5: 0 least yield, 1 and 2 least and most blocks to maturity, 3 batcher fee, 4 new-bond
 * fee reserve, 5 collateral floor, 6 expiry, 7 least price, 8 oracle age, 9 least auction floor, 10 most auction
 * expiry; a token offer adds 11 original capital, 12 ERG budget, 13 least fill, 14 reward budget; then the curve.
 * R6 is `policyHash`, the hash of the unit rule by which the offer buys units of series pools (`unitRule`, None when it
 * buys none), and in a continuation the offer box a fill continued this one from (`predecessor`).
 */
final case class ZcOffer(box: NodeBox, script: ZcScript, market: ZcMarket, ownerHash: String, terms: IndexedSeq[Long],
                         policyHash: String, unitRule: Option[String], predecessor: Option[String],
                         fractional: IndexedSeq[Long], metadata: Seq[Array[Byte]], mintHash: Array[Byte]) extends ZcRecord {
  def namedHash: Option[String] = Some(ownerHash)
  def expiry: Long = terms(6)
  /** The least nanoERG the offer's continuation may hold after a fill. */
  lazy val restLeast: Long = ZcSizing.offerRestLeast(box)
  /** Capital in the market's unit: the box's nanoERG, or its repayment token. */
  def capital: Long = market.tokenId.fold(box.value)(id => box.assets.filter(_.tokenId == id).map(_.amount).sum)
  /** The yield curve's (yield bps, blocks left) points, after the market's fixed terms. */
  def curve: Seq[(Long, Long)] = terms.drop(ZcBoxes.offerBase(market)).grouped(2).collect { case Seq(y, d) => y -> d }.toSeq
}

/**
 * A `SaleOrder` or a `PricedAsk`, selling its one token. `terms` is R5: price numerator and denominator (a priced
 * ask's floor), least fill, expiry; a priced ask adds N and its pricing payload. `predecessor` is the ask a partial
 * fill continued this one from: a sale order's R6, a priced ask's R8.
 */
final case class ZcAsk(box: NodeBox, script: ZcScript, market: ZcMarket, sellerHash: String, terms: IndexedSeq[Long],
                       pricingHash: Option[String], pricedAsset: Option[String], predecessor: Option[String])
  extends ZcRecord {
  def namedHash: Option[String] = Some(sellerHash)
  def priced: Boolean = script.kind == ZcKind.PricedAsk
  def token: NodeAsset = box.assets.head
  def expiry: Long = terms(3)
}

/** A `LotAuction`: everything in the box, sold whole. R5 is (opening, floor, start, end, expiry, refund fee). */
final case class ZcLot(box: NodeBox, script: ZcScript, market: ZcMarket, sellerHash: String, terms: IndexedSeq[Long])
  extends ZcRecord {
  def namedHash: Option[String] = Some(sellerHash)
  def expiry: Long = terms(4)
}

/**
 * A share mint request holding one bond unit: a `FractionalMint`, or a market's `DutchAuctionMint` (`dutch`). R8 is
 * (N, pull fee, mint fee), then a Dutch request's auction terms. Its own id becomes the share token's.
 */
final case class ZcShareRequest(box: NodeBox, script: ZcScript, dutch: Option[ZcMarket], ownerHash: String,
                                deliveryTag: Option[String], terms: IndexedSeq[Long], metadata: Seq[Array[Byte]])
  extends ZcRecord {
  def namedHash: Option[String] = Some(ownerHash)
  def bondAsset: String = box.assets.head.tokenId
  def shareId: String = box.boxId
}

/**
 * A `FractionalVault` or `DutchAuctionVault`, holding its shares' N+1 reserve first. `state` is a Dutch vault's
 * R6: 0 repaid, 1 floor auction, 2 sold or nothing to sell, 3 paid in kind, 4 excess auction. `auction` is its R7: 0 the
 * repayment, 1 and 2 the opening and the floor in bps, 3 the blocks for the price to halve, 4 the expiry, 5 the in-kind threshold, 6 the
 * start, and once an auction opened 7 what is left in billionths and 8 the currency held then.
 */
final case class ZcShareVault(box: NodeBox, script: ZcScript, dutch: Boolean, bondAsset: String, shares: Long,
                              outstanding: Long, pullFee: Long, state: Option[Byte], auction: IndexedSeq[Long],
                              currency: Option[Array[Byte]]) extends ZcRecord {
  def namedHash: Option[String] = None
  def shareId: String = box.assets.head.tokenId
  /** Whether the bond unit is still inside, so the vault has not been pulled. */
  def holding: Boolean = box.assets.drop(1).exists(_.tokenId == bondAsset)
  /**
   * The registers a successor keeps: R4–R8 for a Dutch vault, R4–R5 for a plain one holding its bond unit, R4–R6 once
   * pulled. A later register is anyone's to add on a permissionless spend, and a refresh requires it gone.
   */
  def schemaRegisters: Int = if (dutch) 5 else if (holding) 2 else 3
}

/** A `WrapMint` request: one token waiting to be wrapped. Its own id becomes the receipt's. */
final case class ZcWrapRequest(box: NodeBox, script: ZcScript, ownerHash: String, mintFee: Long,
                               metadata: Seq[Array[Byte]]) extends ZcRecord {
  def namedHash: Option[String] = Some(ownerHash)
  def receiptId: String = box.boxId
  def wrapped: NodeAsset = box.assets.head
}

/** A `WrapVault`: the receipt's two locked units, then the wrapped token. */
final case class ZcWrapVault(box: NodeBox, script: ZcScript) extends ZcRecord {
  def namedHash: Option[String] = None
  def receiptId: String = box.assets.head.tokenId
  def wrapped: NodeAsset = box.assets(1)
}

/** The hashes of the three expressions a series chooses at its mint. */
final case class ZcSeriesRules(policy: String, pricing: String, settlement: String)

/**
 * A series' terms, R5 of its pool: 1 the shortest loan and 2 the maturity, 6 the deposit cutoff, 25 the ERG a SigUSD
 * pool keeps and 26 the premium it pays for more, 27 the blocks of a cycle (0 for a series that closes). Its loans are
 * bought at a least reserve (4) and collateral floor (5), on an oracle of at most an age (8). What a defaulted loan's own sale
 * left is auctioned from 16 down to 17, both in bps of the repayment, halving every 18 blocks, holds until 19, then reaches nothing over 20.
 */
final case class ZcSeriesTerms(values: IndexedSeq[Long]) {
  def baseBps: Long = values(0)
  def minBlocks: Long = values(1)
  def maturity: Long = values(2)
  /** What a loan pays whoever makes it. */
  def fillFee: Long = values(3)
  def reserve: Long = values(4)
  def floorBps: Long = values(5)
  def cutoff: Long = values(6)
  def minLoan: Long = values(7)
  def oracleAge: Long = values(8)
  def kinkBps: Long = values(9)
  def kinkRateBps: Long = values(10)
  def fullRateBps: Long = values(11)
  /** The most of the pool that may be lent, in bps. */
  def capBps: Long = values(12)
  def minDeposit: Long = values(13)
  def pullFee: Long = values(14)
  /** What a sweep pays, and what whoever opens a renewing pool's withdrawal window may keep. */
  def sweepFee: Long = values(15)
  def auctionOpeningBps: Long = values(16)
  def auctionFloorBps: Long = values(17)
  /** The blocks the auction's price takes to halve. */
  def auctionHalving: Long = values(18)
  /** The blocks after which its floor ends. */
  def auctionExpiry: Long = values(19)
  def auctionFallback: Long = values(20)
  def maxTokens: Long = values(21)
  /** The first lending height, or 0 to lend at once. */
  def lendFrom: Long = values(22)
  def loanCharge: Long = values(23)
  def liquidationChargeBps: Long = values(24)
  def cycle: Long = values(27)
  /** The least blocks holders have to leave between cycles. */
  def window: Long = values(28)
  /** The height an open withdrawal window ends at, or 0 while the series runs. */
  def windowEnd: Long = values(29)
  /** Blocks from the deposit cutoff to maturity, the same in every cycle. */
  def gap: Long = maturity - cutoff
  /** The most blocks a cycle can hold the money of someone who missed the window before it. */
  def longestLock: Long = cycle + gap + window
  /** Parameters only the series' own rules read. The standard rules use none. */
  def extra: IndexedSeq[Long] = values.drop(ZcSeriesTerms.Count)
  def ergTarget: Long = values(25)
  def refillPremiumBps: Long = values(26)
  def renews: Boolean = cycle > 0L
  /** The terms without the dates a renewal moves, which a renewed pool no longer shares with its mint request. */
  def undated: IndexedSeq[Long] = ZcSeriesTerms.Dates.foldLeft(values)((v, i) => v.updated(i, 0L))
}

object ZcSeriesTerms {
  final val Count = 30
  /** With the most parameters a series' own rules may add. */
  final val Most = 38
  private val Dates = Seq(2, 6, 22, 29)
}

/**
 * A series waiting to be minted, whose own id becomes its units'. Holds the series' slot tokens first. `ergReserve` is the
 * ERG a SigUSD pool starts with, and `metadata` what the units are named.
 */
final case class ZcSeriesRequest(box: NodeBox, script: ZcScript, market: ZcMarket, creatorHash: String,
                                 terms: ZcSeriesTerms, rules: ZcSeriesRules, mintFee: Long, ergReserve: Long,
                                 metadata: Seq[Array[Byte]]) extends ZcRecord {
  def namedHash: Option[String] = Some(creatorHash)
  def slotToken: NodeAsset = box.assets.head
  /** The capital the creator starts the pool with. */
  def seed: BigInt = if (market.tokenId.isEmpty) BigInt(box.value) - mintFee - 2L * ZcBoxes.MinBox else BigInt(box.assets(1).amount)
}

/**
 * A series pool: the units not in circulation, the slot tokens, then its currency. `state` is R4: the count of its open
 * loans, then their repayments, prices, slopes and reserves in all. Anyone can make a box under the pool script, so it
 * proves nothing until [[ZcSeries.originRefusal]] finds the mint of its units.
 */
final case class ZcSeriesPool(box: NodeBox, script: ZcScript, market: ZcMarket, state: IndexedSeq[Long],
                              terms: ZcSeriesTerms, rules: ZcSeriesRules) extends ZcRecord {
  def namedHash: Option[String] = None
  def unitId: String = box.assets.head.tokenId
  def slotToken: String = box.assets(1).tokenId
  /** The units not in circulation, which the pool holds. */
  def held: Long = box.assets.head.amount
  /** Units in circulation. */
  def supply: Long = ZcSeries.Issued - held
  def loans: Long = state(0)
  def face: Long = state(1)
  /** What its open loans were bought for in all. */
  def principal: Long = state(2)
  def slope: Long = state(3)
  def reserves: Long = state(4)
  def empty: Boolean = loans == 0L
  private def erg: Boolean = market.tokenId.isEmpty
  /** What it holds of its currency now. */
  def cash: Long = if (erg) box.value - ZcBoxes.MinBox else box.assets.lift(2).fold(0L)(_.amount)
  /** A SigUSD pool's own ERG, which pays for its loans' boxes, reserves and fees. */
  def ergHeld: Long = if (erg) 0L else box.value - ZcBoxes.MinBox
}

/**
 * One loan in a series' custody. `state` is R9: 0 while it is `holding` the bond unit, which is first with the slot token
 * after it; once pulled, with the slot token first, 1 while its collateral is at auction and 2 once it is cash for a sweep.
 * `terms` is R8: 0 the repayment, 1 the price paid, 4 to 8 the auction's opening, floor, halving, expiry and fallback, 9 its
 * start, 10 the slope, 11 the reserve counted, 12 what a default owes the series. `settlement` is the hash of the rule that prices what
 * a default left. At auction `left` is what is unsold in billionths, and `heldAtStart` the currency it held when that opened.
 */
final case class ZcSeriesSlot(box: NodeBox, script: ZcScript, market: ZcMarket, unitId: String, borrowerHash: String,
                              settlement: String, terms: IndexedSeq[Long], state: Byte, left: Long = 0L, heldAtStart: Long = 0L)
  extends ZcRecord {
  /** The borrower does not own the box, so it is no party's. Whoever pulls the loan discloses their script again. */
  def namedHash: Option[String] = None
  override def scriptHash: Option[String] = Some(borrowerHash)
  def holding: Boolean = state == 0
  def auctioning: Boolean = state == 1
  def ready: Boolean = state == 2
  /** The bond it holds a unit of, before its pull. */
  def asset: Option[String] = if (holding) box.assets.headOption.map(_.tokenId) else None
  def marker: NodeAsset = box.assets(if (holding) 1 else 0)
  def face: Long = terms(0)
  def price: Long = terms(1)
  def pullFee: Long = terms(2)
  def sweepFee: Long = terms(3)
  def start: Long = terms(9)
  def slope: Long = terms(10)
  def reserve: Long = terms(11)
  def owed: Long = terms(12)
}

/**
 * A resting order for a series pool. `terms` is R6: 0 the action (0 deposits, 1 redeems once every loan is swept, 2 redeems
 * from maturity whatever is left), 1 the least it accepts, in units or in the pool's currency, 2 its batcher's fee, 3 its expiry.
 */
final case class ZcSeriesIntent(box: NodeBox, script: ZcScript, market: ZcMarket, ownerHash: String, unitId: String,
                                terms: IndexedSeq[Long]) extends ZcRecord {
  def namedHash: Option[String] = Some(ownerHash)
  def deposit: Boolean = terms(0) == 0L
  /** Whether it redeems even while loans are not swept, giving them up. */
  def early: Boolean = terms(0) == 2L
  def minimum: Long = terms(1)
  def fee: Long = terms(2)
  def expiry: Long = terms(3)
  /** Capital to lend, or units to redeem. */
  def amount: Long = if (deposit && market.tokenId.isEmpty) box.value - fee - ZcBoxes.MinBox else box.assets.head.amount
}

/**
 * A deposit only a Lithos block fills, beside a proof that every loan was live one block before. This client reads it to
 * return it once expired, and does not fill it. `terms` is R6: least units, fill fee, refund fee, expiry.
 */
final case class ZcSeriesProtected(box: NodeBox, script: ZcScript, market: ZcMarket, ownerHash: String, unitId: String,
                                   terms: IndexedSeq[Long]) extends ZcRecord {
  def namedHash: Option[String] = Some(ownerHash)
  def refundFee: Long = terms(2)
  def expiry: Long = terms(3)
}

/** The USD oracle pool box: R4 the price in nanoERG per USD, R5 its epoch. */
final case class ZcOracle(box: NodeBox, price: Long, epoch: Int)

/**
 * Reads ZC boxes from node JSON. A box qualifies by its exact tree first, then every register at the type its
 * contract writes, with the sizes and tokens the CLI's reader requires. Anyone can create a box under these
 * scripts with any registers, so a box that fails any check is not a ZC box to this client.
 */
object ZcBoxes {

  private val BytesType = ErgoType.collType(ErgoType.byteType())
  private val LongsType = ErgoType.collType(ErgoType.longType())
  private val TokensType = ErgoType.collType(ErgoType.pairType(BytesType, ErgoType.longType()))
  private val BytesListType = ErgoType.collType(BytesType)

  /** Where a lend offer's curve starts in R5: after 11 fixed terms for ERG, 15 for a token. */
  def offerBase(m: ZcMarket): Int = if (m.tokenId.isEmpty) 11 else 15

  final val MaxCurvePoints = 20

  /** The least nanoERG every box holding tokens or registers keeps. */
  final val MinBox = 1000000L

  /** `box` read as the ZC box its tree names, or None when its tree is not one or any register fails. */
  def read(box: NodeBox): Option[ZcRecord] = ZcContracts.classify(box.ergoTree).flatMap(read(box, _))

  /**
   * `box` read as `script`, whose tree the caller already matched. The record keeps the pinned tree string in
   * place of the box's own copy, so every box of a contract shares one.
   */
  def read(found: NodeBox, script: ZcScript): Option[ZcRecord] = Try {
    val box = found.copy(ergoTree = script.ergoTreeHex)
    script.kind match {
      case ZcKind.Order | ZcKind.PricedOrder => order(box, script)
      case ZcKind.Bond => bond(box, script)
      case ZcKind.BondVault => settlement(box, script)
      case ZcKind.LendOffer => offer(box, script)
      case ZcKind.SaleOrder | ZcKind.PricedAsk => ask(box, script)
      case ZcKind.LotAuction => lot(box, script)
      case ZcKind.FractionalMint | ZcKind.DutchAuctionMint => shareRequest(box, script)
      case ZcKind.FractionalVault | ZcKind.DutchAuctionVault => shareVault(box, script)
      case ZcKind.WrapMint => wrapRequest(box, script)
      case ZcKind.WrapVault => wrapVault(box, script)
      case ZcKind.SeriesMint => seriesRequest(box, script)
      case ZcKind.SeriesPool => seriesPool(box, script)
      case ZcKind.SeriesSlot => seriesSlot(box, script)
      case ZcKind.SeriesIntent => seriesIntent(box, script)
      case ZcKind.SeriesProtected => seriesProtected(box, script)
    }
  }.toOption.flatten

  /** `box` as the USD oracle pool box, when it holds the pool NFT once and its price and epoch read. */
  def oracle(box: NodeBox): Option[ZcOracle] = Try {
    if (!box.assets.exists(a => a.tokenId == ZcContracts.OracleNft && a.amount == 1L)) None
    else for {
      price <- long(box, 4) if price > 0L
      epoch <- int(box, 5) if epoch >= 0
    } yield ZcOracle(box, price, epoch)
  }.toOption.flatten

  /** Whether `box` carries the oracle pool NFT at all, before any parse. */
  def holdsOracleNft(box: NodeBox): Boolean = box.assets.exists(_.tokenId == ZcContracts.OracleNft)

  private def market(script: ZcScript): Option[ZcMarket] = script.market

  /** A priced order's R8 and R9 read as leniently as the CLI does: an unknown pricing hash is flagged later, not here. */
  private def order(box: NodeBox, script: ZcScript): Option[ZcOrder] = {
    val priced = script.kind == ZcKind.PricedOrder
    for {
      m <- market(script)
      terms <- longs(box, 4) if terms.length >= 7 && terms.length <= 64
      principal <- tokens(box, 5)
      borrower <- bytes(box, 6) if borrower.length == 32
      liq <- bytes(box, 7) if liq.length == 32
    } yield {
      val policies = if (priced) bytesList(box, 8).getOrElse(Seq.empty) else Seq.empty
      val guard = if (priced) policies.lift(1).filter(_.nonEmpty) else bytes(box, 8)
      val pricing = if (priced) Some(policies.headOption.getOrElse(Array.emptyByteArray)) else None
      val pricingTerms = if (priced) longs(box, 9).getOrElse(IndexedSeq.empty[Long]) else IndexedSeq.empty[Long]
      ZcOrder(box, script, m, terms, principal, hex(borrower), hex(liq), guard.map(hex), pricing.map(hex), pricingTerms,
        policies.size)
    }
  }

  private def bond(box: NodeBox, script: ZcScript): Option[ZcBond] = for {
    m <- market(script)
    first <- box.assets.headOption if first.amount == 2L
    origin <- bytes(box, 4) if hex(origin) == first.tokenId
    borrower <- bytes(box, 5) if borrower.length == 32
    terms <- longs(box, 6) if terms.length >= 7 && terms.length <= 64
    principal <- tokens(box, 7)
    liq <- bytes(box, 8) if liq.length == 32
    lender <- longs(box, 9) if lender.length == 3 && lender(0) >= 0L && lender(0) <= box.value - MinBox
  } yield ZcBond(box, script, m, terms, principal, hex(borrower), hex(liq), lender(0), lender(1), lender(2))

  /** R6 means something only after a default: a repayment may carry anything there, and the earlier vault never sells. */
  private def settlement(box: NodeBox, script: ZcScript): Option[ZcSettlement] = for {
    first <- box.assets.headOption if first.amount == 2L
    bondId <- bytes(box, 4) if bondId.length == 32
    path <- byte(box, 5) if path == 0.toByte || path == 1.toByte
  } yield ZcSettlement(box, script, hex(bondId), path == 1.toByte,
    if (script.earlier || path == 0.toByte || box.additionalRegisters.get(6).isEmpty) ZcVaultState.Plain
    else saleTerms(box).fold[ZcVaultState](ZcVaultState.Unknown)(ZcVaultState.Selling(_)))

  /** The sale a bond vault runs, when it is by the pinned rule and on terms that rule can price. */
  private def saleTerms(box: NodeBox): Option[ZcSaleTerms] = for {
    rule <- bytes(box, 6) if hex(rule) == saleRuleHash
    terms <- longs(box, 7) if terms.length == 5
    owner <- bytes(box, 8) if owner.length == 32 || owner.length == 64
    m <- ZcMarket.of(Some(owner.drop(32)).filter(_.nonEmpty).map(hex))
    if terms(0) > 0L && ZcPricing.debtOf(terms(0)).isValidLong && terms(1) >= 0L && terms(1) <= ZcSalePricing.MaxStart &&
      terms(2) >= 0L && terms(3) > 0L && terms(3) <= ZcSalePricing.Whole && terms(4) >= 0L && ZcPricing.debtOf(terms(0)) > terms(4)
  } yield ZcSaleTerms(m, terms(0), terms(1), terms(2), terms(3), terms(4), hex(owner.take(32)))

  private lazy val saleRuleHash: String = ZcContracts.expression(ZcExpression.VaultSale, None).hash

  /** Whether `box` holds only assets valid for a `LendOffer` of market `m`: none for ERG, at most the market token for token offers. */
  def offerAssetsValid(box: NodeBox, m: ZcMarket): Boolean = m.tokenId match {
    case None => box.assets.isEmpty
    case Some(id) => box.assets.size <= 1 && box.assets.forall(_.tokenId == id)
  }

  private def offer(box: NodeBox, script: ZcScript): Option[ZcOffer] = for {
    m <- market(script)
    if offerAssetsValid(box, m)
    owner <- bytes(box, 4) if owner.length == 32
    terms <- longs(box, 5) if offerTermsShape(m, terms.length)
    rules <- bytes(box, 6).map(hex) if rules.length == 128 || rules.length == 192
    fractional <- longs(box, 7)
    metadata <- bytesList(box, 8)
    mint <- bytes(box, 9)
  } yield ZcOffer(box, script, m, hex(owner), terms, rules.take(64), Some(rules.slice(64, 128)).filter(_ != NoUnits),
    Some(rules.drop(128)).filter(_.nonEmpty), fractional, metadata, mint)

  /** What stands for a unit rule in the R6 of an offer that buys no units. */
  private final val NoUnits = "00" * 32

  /** The 64 bytes, in hex, every R6 of an offer starts with: its policy's hash, then its unit rule's or zeros. */
  def offerRules(policyHash: String, unitRule: Option[String]): String = policyHash + unitRule.getOrElse(NoUnits)

  private def offerTermsShape(m: ZcMarket, size: Int): Boolean = {
    val base = offerBase(m)
    size >= base && size <= base + 2 * MaxCurvePoints && (size - base) % 2 == 0
  }

  private def ask(box: NodeBox, script: ZcScript): Option[ZcAsk] = {
    val priced = script.kind == ZcKind.PricedAsk
    for {
      m <- market(script)
      if box.assets.size == 1
      seller <- bytes(box, 4) if seller.length == 32
      terms <- longs(box, 5) if (if (priced) terms.length >= 5 && terms.length <= 64 else terms.length == 4)
      if terms(0) > 0L && terms(1) > 0L
      pricing <- if (priced) bytes(box, 6).map(Some(_)) else Some(None)
      asset <- if (priced) bytes(box, 7).filter(_.length == 32).map(Some(_)) else Some(None)
      predecessor = bytes(box, if (priced) 8 else 6).filter(_.length == 32)
    } yield ZcAsk(box, script, m, hex(seller), terms, pricing.map(hex), asset.map(hex), predecessor.map(hex))
  }

  private def lot(box: NodeBox, script: ZcScript): Option[ZcLot] = for {
    m <- market(script)
    seller <- bytes(box, 4) if seller.length == 32
    terms <- longs(box, 5) if terms.length == 6
  } yield ZcLot(box, script, m, hex(seller), terms)

  private def shareRequest(box: NodeBox, script: ZcScript): Option[ZcShareRequest] = {
    val dutch = if (script.kind == ZcKind.DutchAuctionMint) script.market else None
    for {
      first <- box.assets.headOption if box.assets.size == 1 && first.amount == 1L
      ownerRecord <- bytes(box, 7) if ownerRecord.length == 32 || ownerRecord.length == 64
      terms <- longs(box, 8) if terms.length == (if (dutch.isDefined) 8 else 3)
      metadata <- bytesList(box, 9) if metadata.size == 3
    } yield ZcShareRequest(box, script, dutch, hex(ownerRecord.take(32)),
      Some(ownerRecord.drop(32)).filter(_.length == 32).map(hex), terms, metadata)
  }

  /** The terms a Dutch vault's R7 holds: before a pull, and once that opened an auction, which adds what is left and what it held. */
  final val FixedAuction = 7
  final val OpenAuction = 9

  /** The most shares a bond is split into, by both share mints and both vaults. */
  private final val MaxShares = 1000000000L

  private def shareVault(box: NodeBox, script: ZcScript): Option[ZcShareVault] = {
    val dutch = script.kind == ZcKind.DutchAuctionVault
    for {
      first <- box.assets.headOption
      asset <- bytes(box, 4) if asset.length == 32
      // Both vaults' contracts refuse any other counts on every path. The last claim leaves no vault, so one always has a share out
      supply <- longs(box, 5) if supply.length == 3 && supply(0) >= 1L && supply(0) <= MaxShares && first.amount == supply(0) + 1L &&
        supply(1) >= 1L && supply(1) <= supply(0)
      auction <- if (dutch) longs(box, 7).filter(a => a.length == FixedAuction || a.length == OpenAuction) else Some(IndexedSeq.empty[Long])
      // Nobody can pay in a currency that is neither ERG, which is empty, nor a token's id
      currency <- if (dutch) bytes(box, 8).filter(c => c.isEmpty || c.length == 32).map(Some(_)) else Some(None)
    } yield ZcShareVault(box, script, dutch, hex(asset), supply(0), supply(1), supply(2), byte(box, 6), auction,
      currency)
  }

  private def wrapRequest(box: NodeBox, script: ZcScript): Option[ZcWrapRequest] =
    if (box.assets.size != 1) None
    else for {
      owner <- bytes(box, 4) if owner.length == 32
      fee <- long(box, 5)
      metadata <- bytesList(box, 6) if metadata.size == 3
    } yield ZcWrapRequest(box, script, hex(owner), fee, metadata)

  private def wrapVault(box: NodeBox, script: ZcScript): Option[ZcWrapVault] =
    if (box.assets.size != 2 || box.assets.head.amount != 2L || box.additionalRegisters.values.nonEmpty) None
    else Some(ZcWrapVault(box, script))

  /** R7 names the creator, then the three rules; R8 is the mint fee and the pool's own ERG, then the terms. */
  private def seriesRequest(box: NodeBox, script: ZcScript): Option[ZcSeriesRequest] = for {
    m <- market(script)
    hashes <- bytes(box, 7).map(hex) if hashes.length == 256
    config <- longs(box, 8) if seriesTermsShape(config.length - 2)
    metadata <- bytesList(box, 9) if metadata.size == 3
    if box.assets.size == (if (m.tokenId.isEmpty) 1 else 2) && box.assets.head.amount == Long.MaxValue
    if m.tokenId.forall(_ == box.assets(1).tokenId)
  } yield ZcSeriesRequest(box, script, m, hashes.take(64), ZcSeriesTerms(config.drop(2)),
    ZcSeriesRules(hashes.slice(64, 128), hashes.slice(128, 192), hashes.drop(192)), config(0), config(1), metadata)

  /**
   * R6 is what the pool trusts: its policy, slot script, intent script, pricing and settlement. One that names another
   * slot or intent script than the pins is not read. Its units always keep the majority, which no other box can hold.
   */
  private def seriesPool(box: NodeBox, script: ZcScript): Option[ZcSeriesPool] = for {
    m <- market(script)
    if box.assets.size == 2 || (box.assets.size == 3 && m.tokenId.contains(box.assets(2).tokenId))
    if box.assets.head.amount > ZcSeries.MaxUnits && box.assets.head.amount < ZcSeries.Issued
    state <- longs(box, 4) if state.length == 5
    terms <- longs(box, 5) if seriesTermsShape(terms.length)
    pins <- bytes(box, 6).map(hex) if pins.length == 320
    if pins.slice(64, 128) == ZcContracts.script(ZcKind.SeriesSlot, Some(m)).treeHash &&
      pins.slice(128, 192) == ZcContracts.script(ZcKind.SeriesIntent, Some(m)).treeHash
  } yield ZcSeriesPool(box, script, m, state, ZcSeriesTerms(terms),
    ZcSeriesRules(pins.take(64), pins.slice(192, 256), pins.drop(256)))

  private def seriesTermsShape(size: Int): Boolean = size >= ZcSeriesTerms.Count && size <= ZcSeriesTerms.Most

  /**
   * R7 names the series, the borrower and the settlement rule; R9 is 0 while the slot holds its bond unit. R4 and R5 count its lot
   * only while that is at auction, each as 8 bytes.
   */
  private def seriesSlot(box: NodeBox, script: ZcScript): Option[ZcSeriesSlot] = for {
    m <- market(script)
    ids <- bytes(box, 7).map(hex) if ids.length == 192
    terms <- longs(box, 8) if terms.length >= SlotTerms && terms.length <= SlotTerms + ZcSeriesTerms.Most - ZcSeriesTerms.Count &&
      ZcSeriesMath.auctionPossible(terms(4), terms(5), terms(6), terms(7), terms(8))
    state <- byte(box, 9) if state >= 0 && state <= 2
    if box.assets.size >= (if (state == 0) 2 else 1)
    // The slot's contract takes one slot token and no other count, whichever way it is spent
    if box.assets(if (state == 0) 1 else 0).amount == 1L
  } yield {
    def counted(r: Int): Long = if (state != 1) 0L
      else bytes(box, r).filter(_.length == 8).fold(0L)(b => java.nio.ByteBuffer.wrap(b).getLong)
    ZcSeriesSlot(box, script, m, ids.take(64), ids.slice(64, 128), ids.drop(128), terms, state, counted(4), counted(5))
  }

  private final val SlotTerms = 14

  /** A resting order its own script and the pool's would both take: its tokens, fee and minimum as its action needs them. */
  private def seriesIntent(box: NodeBox, script: ZcScript): Option[ZcSeriesIntent] = for {
    m <- market(script)
    owner <- bytes(box, 4).map(hex) if owner.length == 64
    unit <- bytes(box, 5).map(hex) if unit.length == 64
    terms <- longs(box, 6) if terms.length == 4 && terms(0) >= 0L && terms(0) <= 2L
    if terms(1) >= (if (terms(0) == 2L) 1L else 0L) && terms(2) >= ZcPricing.MinBatchingFee && terms(2) <= box.value - MinBox
    if (if (terms(0) != 0L) box.assets.size == 1 && box.assets.head.tokenId == unit
        else if (m.tokenId.isEmpty) box.assets.isEmpty && terms(2) < box.value - MinBox
        else box.assets.size == 1 && m.tokenId.contains(box.assets.head.tokenId))
  } yield ZcSeriesIntent(box, script, m, owner, unit, terms)

  private def seriesProtected(box: NodeBox, script: ZcScript): Option[ZcSeriesProtected] = for {
    m <- market(script)
    owner <- bytes(box, 4).map(hex) if owner.length == 64
    ids <- bytes(box, 5).map(hex) if ids.length == 128
    terms <- longs(box, 6) if terms.length == 4
    if m.tokenId.fold(box.assets.isEmpty)(id => box.assets.size == 1 && box.assets.head.tokenId == id)
  } yield ZcSeriesProtected(box, script, m, owner, ids.take(64), terms)

  // ─── registers ───────────────────────────────────────────────────────────

  private def hex(b: Array[Byte]): String = Hex.toHexString(b)

  /** The value of register `index`, when it decodes as `tpe`. */
  private def register(box: NodeBox, index: Int, tpe: ErgoType[_]): Option[Any] =
    box.additionalRegisters.get(index)
      .flatMap[ErgoValue[_]](h => Try(ErgoValue.fromHex(h)).toOption)
      .filter(_.getType == tpe)
      .map(_.getValue)

  private def bytes(box: NodeBox, index: Int): Option[Array[Byte]] =
    register(box, index, BytesType).collect { case c: sigma.Coll[Byte @unchecked] => c.toArray }

  private def longs(box: NodeBox, index: Int): Option[IndexedSeq[Long]] =
    register(box, index, LongsType).collect { case c: sigma.Coll[Long @unchecked] => wrapped(c.toArray) }

  /** An unboxed view of `a`: eight bytes a term, where a `Vector[Long]` boxes each one. */
  private def wrapped(a: Array[Long]): IndexedSeq[Long] = a

  private def long(box: NodeBox, index: Int): Option[Long] =
    register(box, index, ErgoType.longType()).collect { case l: java.lang.Long => l.longValue }

  private def int(box: NodeBox, index: Int): Option[Int] =
    register(box, index, ErgoType.integerType()).collect { case i: java.lang.Integer => i.intValue }

  private def byte(box: NodeBox, index: Int): Option[Byte] =
    register(box, index, ErgoType.byteType()).collect { case b: java.lang.Byte => b.byteValue }

  private def tokens(box: NodeBox, index: Int): Option[Seq[NodeAsset]] =
    register(box, index, TokensType).collect {
      case c: sigma.Coll[(sigma.Coll[Byte], Long) @unchecked] => c.toArray.toSeq
    }.filter(_.forall { case (id, n) => id.length == 32 && n > 0L })
      .map(_.map { case (id, n) => NodeAsset(Hex.toHexString(id.toArray), n) })

  private def bytesList(box: NodeBox, index: Int): Option[Seq[Array[Byte]]] =
    register(box, index, BytesListType).collect {
      case c: sigma.Coll[sigma.Coll[Byte] @unchecked] => c.toArray.toSeq.map(_.toArray)
    }

  /**
   * An ask's payout tag: R4 the 32-byte id of the ask it pays for, R5 the units bought. The ask contracts require
   * both on the box paying the seller, so a purchase is found from its outputs alone.
   */
  def payoutTag(box: NodeBox): Option[(String, Long)] = Try {
    for {
      askId <- bytes(box, 4) if askId.length == 32
      units <- long(box, 5) if units > 0L
    } yield hex(askId) -> units
  }.toOption.flatten

  /** The trees a `Coll[Coll[Byte]]` context-variable value lists, bounded before hex encoding. */
  def disclosedTrees(serialized: String): Seq[String] =
    Try(ErgoValue.fromHex(serialized)).toOption.filter(_.getType == BytesListType).map(_.getValue).toSeq.flatMap {
      case c: sigma.Coll[sigma.Coll[Byte] @unchecked] =>
        c.toArray.take(ZcResolver.MaxDisclosedPerVar).toSeq.map(t => Hex.toHexString(t.toArray))
      case _ => Seq.empty
    }
}
