package transactions.batching.sigmafi.zc

import mutations.NodeWallet
import node.model.{IndexedBox, NodeBox}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import sigmafi.zc.{ZcContracts, ZcExpression, ZcKind, ZcMarket}
import work.lithos.mutations.{Contract, InputUTXO, Token, UTXO}

/** One loan of a series: the slot holding its unit, and its bond, under asset `asset`. */
final case class SeriesLoan(slot: NodeBox, bond: NodeBox, asset: String, face: Long, price: Long, slope: Long)

/**
 * A minted series pool in `market` with open loans, and offers, asks and orders around it, at the register layouts the
 * reference CLI writes. Every box has its real id, so a match built from them signs against the pinned contracts. `h` is
 * the height the deposits closed at; the series matures 20,000 blocks later. An ERG costs $2.
 */
final class ZcSeriesWorld(val ctx: BlockchainContext, wallet: NodeWallet, val market: ZcMarket, val h: Int,
                          change: Vector[Long] => Vector[Long] = identity) {

  import ZcFixtures._

  val erg: Boolean = market.tokenId.isEmpty
  val SigUsd: String = ZcContracts.SigUsdId
  val MinBox: Long = ZcBoxes.MinBox
  val Fee = 5000000L
  val Reserve = 50000000L
  val Rate = 500000000L
  val maturity: Int = h + 20000
  val seller: Contract = Contract.fromErgoContract(wallet.addresses(1).toErgoContract)
  val lender: Contract = Contract.fromErgoContract(wallet.addresses(2).toErgoContract)
  val sellerHash: String = Hex.toHexString(seller.hashedPropBytes)
  val lenderHash: String = Hex.toHexString(lender.hashedPropBytes)

  private var made = 0
  def seeded(u: UTXO, at: Int = h - 100): NodeBox = {
    made += 1
    nodeOf(u.setCreationHeight(at).toInput(ctx, ErgoId.create(f"$made%064x"), 0))
  }
  def nodeOf(in: InputUTXO): NodeBox =
    ZcBatchTransactions.nodeBoxOf(in.input, in.input.getTransactionId, in.input.getTransactionIndex)
  def tok(id: String, n: Long): Token = Token(ErgoId.create(id), n)
  def money(n: Long): Seq[Token] = if (erg || n == 0L) Nil else Seq(tok(SigUsd, n))
  def script(kind: ZcKind): Contract = ZcContracts.script(kind, Some(market)).contract

  /**
   * The series' terms, which `change` may alter; index 25 is the ERG a SigUSD pool keeps, which is 0 unless a spec asks for a
   * refill. A lend offer buys units of a pool on them.
   */
  val terms: Vector[Long] = change(Vector(400L, 30L, maturity.toLong, Fee, Reserve, 13000L, h.toLong, 1L, 30L, 8000L, 1000L, 5000L,
    9800L, 1L, 2000000L, 2000000L, 11000L, 8000L, 60L, 90L, 90L, 30L, 0L, if (erg) 100000L else 3L, 500L, 0L,
    if (erg) 0L else 200L, 0L, 0L, 0L))
  val marker: String = "ad" * 32
  val rules: ZcSeriesRules = ZcSeries.standardRules(market)
  val seed: Long = if (erg) 20 * Erg else 200000L
  val supply: Long = seed * (if (erg) 1L else 1000000L)

  def request(terms: Seq[Long] = terms, at: Int = h - 5000, tree: Contract = script(ZcKind.SeriesMint),
              rules: ZcSeriesRules = rules): NodeBox =
    seeded(UTXO(tree, if (erg) seed + 2 * MinBox + Fee else 500000000L, tok(marker, Long.MaxValue) +: money(seed),
      metadata.map(bytes) ++ Seq(bytes(sellerHash + rules.policy + rules.pricing + rules.settlement),
        longs(Seq(Fee, 0L) ++ terms: _*), bytesList(metadata: _*))), at)

  val minting: NodeBox = request()
  val units: String = minting.boxId

  val face: Long = if (erg) 1100000000L else 11000L
  private def debtInErg(face: Long): Long = if (erg) face else face * (Rate / 100L)

  /** A loan under asset `asset`, whose bond has a 150% ratio and holds twice its debt unless said otherwise. */
  def loan(asset: String, face: Long = face, ratio: Long = 15000L, cover: Long = 20000L, reserve: Long = Reserve, age: Long = 60L,
           series: String = units): SeriesLoan = {
    val price = face * 10 / 11
    val slope = (BigInt(face - price) * 1000000 / 10000).toLong
    val bond = seeded(UTXO(script(ZcKind.Bond), (BigInt(debtInErg(face)) * cover / 10000).toLong + reserve, Seq(tok(asset, 2L)),
      Seq(bytes(asset), bytes(sellerHash), longs(face, if (erg) price else 0L, if (erg) face else MinBox, maturity.toLong,
        maturity.toLong, Fee, 0L, ratio, age), tokens((if (erg) Nil else Seq(SigUsd -> price)): _*),
        bytes(expr(ZcExpression.OracleLiquidation)), longs(reserve, h.toLong - 1000L, maturity.toLong))))
    val slot = seeded(UTXO(script(ZcKind.SeriesSlot), 2 * MinBox + 4000000L, Seq(tok(asset, 1L), tok(marker, 1L)),
      slotRegisters(face, price, slope, reserve, 0, series)))
    SeriesLoan(slot, bond, asset, face, price, slope)
  }

  private def slotRegisters(face: Long, price: Long, slope: Long, reserve: Long, state: Byte, series: String): Seq[ErgoValue[_]] =
    Seq(bytes(""), bytes(""), bytes(""), bytes(series + sellerHash + rules.settlement),
      longs(face, price, 2000000L, 2000000L, 11000L, 8000L, 60L, 90L, 90L, 0L, slope, reserve, face * 21 / 20, 0L), byte(state))

  /** `l`'s slot once pulled: its collateral at auction, its slot token first. */
  def pulled(l: SeriesLoan): NodeBox = seeded(UTXO(script(ZcKind.SeriesSlot), 10 * Erg, Seq(tok(marker, 1L)),
    slotRegisters(l.face, l.price, l.slope, Reserve, 1, units)))

  /** `l`'s bond settled in the vault, repaid or `liquidated`. */
  def settled(l: SeriesLoan, liquidated: Boolean): NodeBox = seeded(UTXO(ZcContracts.script(ZcKind.BondVault, None).contract, Erg,
    Seq(tok(l.asset, 2L)), Seq(bytes(l.bond.boxId), byte(if (liquidated) 1 else 0))))

  /** The pool counting `ls`, holding `cash` of its currency. */
  def pool(ls: Seq[SeriesLoan], cash: Long = seed, nano: Long = 2 * Erg, series: String = units, terms: Seq[Long] = terms,
           slotToken: String = marker, at: Int = h - 100, tree: Contract = script(ZcKind.SeriesPool), rules: ZcSeriesRules = rules,
           count: Option[Long] = None, circulating: Long = supply): NodeBox =
    seeded(UTXO(tree, if (erg) cash + MinBox else nano,
      Seq(tok(series, ZcSeries.Issued - circulating), tok(slotToken, Long.MaxValue - ls.size)) ++ money(cash),
      Seq(longs(count.getOrElse(ls.size.toLong), ls.map(_.face).sum, ls.map(_.price).sum, ls.map(_.slope).sum, Reserve * ls.size), longs(terms: _*),
        bytes(rules.policy + ZcContracts.script(ZcKind.SeriesSlot, Some(market)).treeHash +
          ZcContracts.script(ZcKind.SeriesIntent, Some(market)).treeHash + rules.pricing + rules.settlement))), at)

  /** What the units repay when the loans `counted` do: the published sum, with nothing left to refill. */
  def repays(counted: Seq[SeriesLoan], cash: Long = seed): Long =
    cash + counted.map(l => l.face + (if (erg) Reserve + 2 * MinBox else 0L)).sum

  /** A sale order for `amount` units at `price` in all, filled from `minFill` units on. */
  def ask(price: Long, amount: Long = supply, minFill: Long = 1L, token: String = units, by: String = sellerHash): NodeBox =
    seeded(UTXO(script(ZcKind.SaleOrder), 3 * MinBox, Seq(tok(token, amount)), Seq(bytes(by),
      longs(price, amount, minFill, maturity.toLong + 5000L))))

  /**
   * A lend offer asking 2% a year at any term, and of each loan a floor of 130%, a 0.05 ERG reserve and a 30-block oracle.
   * With `delivers`, bond units it buys go into Selective shares.
   */
  def offer(capital: Long, rules: String = offerRules(market), floor: Long = 13000L, delivers: Boolean = false): NodeBox = {
    val (fractional, texts, mint) = if (!delivers) (Seq.empty[Long], Seq.empty[Array[Byte]], "")
      else (Seq(100000000L, Fee, Fee, 11000L, 8000L, 60L, 180L, 100L),
        ZcMetadata.shares(market, Some(ZcMetadata.Auction(11000L, 8000L, 60L, 180L, 100L)), None).map(_.getBytes("UTF-8")),
        ZcContracts.script(ZcKind.DutchAuctionMint, Some(market)).treeHash)
    val terms = Seq(200L, 1L, 262800L, Fee, Reserve, floor, maturity.toLong + 5000L, 1L, 30L, 0L, 0L) ++
      (if (erg) Nil else Seq(capital, 10 * Erg - MinBox - Fee, 100L, 1000000000L))
    seeded(UTXO(script(ZcKind.LendOffer), if (erg) capital else 10 * Erg, money(capital), Seq(bytes(lenderHash), longs(terms: _*),
      bytes(rules), longs(fractional: _*), ZcUserTransactions.bytesList(texts), bytes(mint))))
  }

  /** An order for `principal`, repaid with 20% on it over 50,000 blocks, on $400 of SigUSD. */
  def order(principal: Long): NodeBox = {
    val repayment = principal * 6 / 5
    seeded(UTXO(script(ZcKind.Order), Fee + MinBox, Seq(tok(SigUsd, 40000L)), Seq(longs(repayment, if (erg) principal else 0L,
      if (erg) repayment else MinBox, h.toLong + 50000L, h.toLong + 15000L, Fee, 0L, 15000L, 60L),
      tokens((if (erg) Nil else Seq(SigUsd -> principal)): _*), bytes(sellerHash), bytes(expr(ZcExpression.OracleLiquidation)))))
  }

  def oracle(at: Int, price: Long = Rate): NodeBox = seeded(UTXO(Contract.SIGMA_TRUE, MinBox, Seq(tok(ZcContracts.OracleNft, 1L)),
    Seq(ErgoValue.of(price), ErgoValue.of(1))), at)

  /** The mint request as the index has it, spent by the mint. */
  def spent(b: NodeBox): IndexedBox = IndexedBox(b, "", b.creationHeight + 1, 1L, Some("ab" * 32), Some(b.creationHeight + 10))

  /** The confirmed book at `height` holding `boxes`. */
  def book(height: Int, oracle: NodeBox, boxes: NodeBox*): ZcBook = ZcBook.seeded(height, "00" * 32,
    boxes.map(b => ZcEntry(ZcBoxes.read(b).getOrElse(throw new IllegalArgumentException(s"not a ZC box: ${b.boxId}")), h - 90)),
    Seq(oracle -> (height - 3)), cut = false)
}
