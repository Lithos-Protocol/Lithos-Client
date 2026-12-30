package transactions.batching.sigmafi.zc

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcKind, ZcMarket}

import java.nio.charset.StandardCharsets.UTF_8

/**
 * The bytes of every token this client mints, against the "Names" and "Descriptions" of Sigma-Finance-V2's
 * `docs/ZC_STANDARD_OFFCHAIN.md` at the pinned commit. Each client writes the same ones, and a token keeps its name
 * for good, so the literals here are copied from that document and never from this client's constants.
 */
class ZcMetadataSpec extends AnyFlatSpec with Matchers {

  import ZcMetadata._

  private val asset = "3fa2c1" + "ab" * 29
  private val other = "a123d4" + "cd" * 29
  private val facts = BondFacts(ZcMarket.SigUsd, asset, 10000L, 10550L, 1712000L, 1749600L,
    Seq("rule" -> "\"oracle\"", "ratio" -> "150"))
  private val terms = """"principal":100,"repayment":105.5,"start":1712000,"maturity":1749600,"rule":"oracle","ratio":150"""
  private val dutch = Auction(10000L, 9000L, 720L, 2160L, Long.MaxValue)
  private val selective = dutch.copy(threshold = 100L)

  private def hex(s: String): String = Hex.toHexString(s.getBytes(UTF_8))

  "A new token's name" should "be the standard's, byte for byte" in {
    hex(bond(facts).head) shouldBe "5a4320426f6e6420556e6974" // ZC Bond Unit
    for (auction <- Seq(None, Some(dutch), Some(selective)); known <- Seq(None, Some(facts)))
      hex(shares(ZcMarket.SigUsd, auction, known).head) shouldBe "5a4320426f6e6420536861726573" // ZC Bond Shares
    hex(receipt(other, 1L).head) shouldBe "5369676d61466920577261702052656365697074" // SigmaFi Wrap Receipt
  }

  "Descriptions and decimals" should "be the standard's, byte for byte" in {
    bond(facts).tail shouldBe Seq(s"""{"zcs":1,"type":"bond unit","market":"SigUSD",$terms,"note":"Verify on chain."}""", "0")
    bond(BondFacts(ZcMarket.Erg, asset, 100000000L, 110000000L, 1915530L, 1922400L, Seq("rule" -> "\"maturity\""))).tail shouldBe
      Seq("""{"zcs":1,"type":"bond unit","market":"ERG","principal":0.1,"repayment":0.11,"start":1915530,"maturity":1922400,"rule":"maturity","note":"Verify on chain."}""", "0")
    shares(ZcMarket.SigUsd, None, Some(facts)).tail shouldBe
      Seq(s"""{"zcs":1,"type":"shares","shares":100,"bond":"3fa2c1","market":"SigUSD",$terms,"note":"Verify on chain."}""", "6")
    shares(ZcMarket.SigUsd, Some(dutch), Some(facts)).tail shouldBe
      Seq(s"""{"zcs":1,"type":"auction shares","shares":100,"bond":"3fa2c1","market":"SigUSD",$terms,"auction":{"from":100,"to":90,"blocks":720,"expiry":2160},"note":"Verify on chain."}""", "6")
    shares(ZcMarket.SigUsd, Some(selective), Some(facts)).tail shouldBe
      Seq(s"""{"zcs":1,"type":"selective shares","shares":100,"bond":"3fa2c1","market":"SigUSD",$terms,"auction":{"from":100,"to":90,"blocks":720,"expiry":2160,"threshold":100},"note":"Verify on chain."}""", "6")
    shares(ZcMarket.SigUsd, None, None).tail shouldBe
      Seq("""{"zcs":1,"type":"shares","shares":100,"market":"SigUSD","via":"lend offer","note":"Verify on chain."}""", "6")
    shares(ZcMarket.Erg, Some(selective), None).tail shouldBe
      Seq("""{"zcs":1,"type":"selective shares","shares":100,"market":"ERG","via":"lend offer","auction":{"from":100,"to":90,"blocks":720,"expiry":2160,"threshold":100},"note":"Verify on chain."}""", "6")
    receipt(other, 7L).tail shouldBe
      Seq(s"""{"zcs":1,"type":"wrap receipt","token":"$other","amount":7,"note":"Verify on chain."}""", "0")
  }

  private val orders = Seq(ZcKind.Order, ZcKind.PricedOrder)
  private val mints = Seq(ZcKind.FractionalMint, ZcKind.DutchAuctionMint)

  "A name read" should "be standard when it is the new one or the token's own old one" in {
    orders.foreach { k => Seq("ZC Bond Unit", "ZCS-Bond-Unit-3fa2c1").foreach(n => standardName(k, asset, None, n) shouldBe true) }
    mints.foreach { k => Seq("ZC Bond Shares", "ZCS-Bond-Shares", "ZCS-Bond-Shares-3fa2c1")
      .foreach(n => standardName(k, other, Some(asset), n) shouldBe true) }
    Seq("SigmaFi Wrap Receipt", "ZCS-Wrap-a123d4").foreach(n => standardName(ZcKind.WrapMint, asset, Some(other), n) shouldBe true)
    Seq("ZC Bond Shares", "ZCS-Bond-Shares").foreach(standardShareName(_) shouldBe true)
    // A series' units carry the start of its slot token's id, not of their own
    seriesName(asset) shouldBe "ZC Pool Series #3FA2C1"
    Seq("ZC Pool Series #3FA2C1", "ZC Pool Series: 3FA2C1", "ZC Pooled Bond Series", "ZCS-Series-ERG-1944900", "ZCS-Series-SigUSD-1944900")
      .foreach(n => standardName(ZcKind.SeriesMint, other, Some(asset), n) shouldBe true)
  }

  it should "be nonstandard otherwise: another token's old name, another kind's, or one a character off" in {
    orders.foreach { k => Seq("ZCS-Bond-Unit-a123d4", "ZCS-Bond-Unit-3FA2C1", "ZCS-Bond-Unit", "ZC Bond Shares", "ZC Bond Units", "zc bond unit",
      " ZC Bond Unit", "").foreach(n => withClue(s"'$n': ")(standardName(k, asset, None, n) shouldBe false)) }
    // A share's old name holds its bond's id, not its own
    mints.foreach { k => Seq("ZCS-Bond-Shares-a123d4", "ZCS-Bond-Shares-", "ZC Bond Unit", "ZC Pooled Bond Series", "ZC Bond Share")
      .foreach(n => withClue(s"'$n': ")(standardName(k, other, Some(asset), n) shouldBe false)) }
    Seq("ZCS-Wrap-3fa2c1", "ZCS-Wrap", "ZC Wrap Receipt", "ZC Bond Unit")
      .foreach(n => withClue(s"'$n': ")(standardName(ZcKind.WrapMint, asset, Some(other), n) shouldBe false))
    Seq("ZC Pool Series #A123D4", "ZC Pool Series: A123D4", "ZC Pool Series #3fa2c1", "ZC Pool Series", "ZC Pool Series 3FA2C1", "ZC Pool Series #3FA2C1 ", "ZC Pooled Bond Series Slot", "ZC Bond Series", "ZCS-Series-LIT-1")
      .foreach(n => withClue(s"'$n': ")(standardName(ZcKind.SeriesMint, other, Some(asset), n) shouldBe false))
    // An offer never knows its bond, so no bond's id can stand in its shares' name
    Seq("ZCS-Bond-Shares-3fa2c1", "ZC Bond Unit", "").foreach(standardShareName(_) shouldBe false)
  }
}
