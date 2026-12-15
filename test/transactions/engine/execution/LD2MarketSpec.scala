package transactions.engine.execution

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import transactions.batching.ergodex.ErgoDexPool
import transactions.batching.tracking.{PoolDeployment, TrackedBox}

/** The ErgoDEX pools `GET /dex/v2/market` lists on a pair, and how it prices and orders them. */
class LD2MarketSpec extends AnyFlatSpec with Matchers {

  private val t = "a1" * 32
  private val u = "b2" * 32
  private val orphan = "c3" * 32
  private val Erg = 1000000000L

  private def native(nft: String, erg: Long, y: String, amount: Long, feeNum: Int = 997): ErgoDexPool =
    ErgoDexPool(nft, "1p" + nft.drop(2), y, erg, amount, 1L, feeNum, "b0" + nft.drop(2))
  private def tokens(nft: String, x: String, amountX: Long, y: String, amountY: Long): ErgoDexPool =
    ErgoDexPool(nft, "1p" + nft.drop(2), y, amountX, amountY, 1L, 998, "b0" + nft.drop(2), xId = Some(x), ergValue = Erg)

  // T at 2 ERG per unit deep and 4 ERG per unit shallow; U at 0.5 ERG per unit
  private val deepT = native("01" * 32, 1000 * Erg, t, 500)
  private val shallowT = native("02" * 32, 40 * Erg, t, 10, feeNum = 990)
  private val deepU = native("03" * 32, 300 * Erg, u, 600)
  private val tu = tokens("04" * 32, t, 50, u, 200)
  private val orphanPool = tokens("05" * 32, orphan, 7, "d4" * 32, 9)
  private val all = Seq(shallowT, deepU, tu, deepT, orphanPool)

  "The market on ERG and a token" should "list the token's ERG pools deepest first, priced in display units" in {
    val listed = LD2Market.list(None, Some(t), 9, 0, all, Seq.empty, 16)
    listed.map(_.poolId) shouldBe Seq(deepT.nft, shallowT.nft)
    val deep = listed.head
    deep.source shouldBe "ergodex"
    deep.kind shouldBe "ergodex-n2t"
    deep.boxId shouldBe deepT.boxId
    deep.reserveA shouldBe 1000 * Erg
    deep.reserveB shouldBe 500
    // 500 T for 1000 ERG: 0.5 T per ERG
    deep.price.map(_.toDouble) shouldBe Some(0.5)
    deep.depthErg shouldBe Some(BigInt(2000 * Erg))
    deep.feeBps shouldBe 30L
    listed(1).feeBps shouldBe 100L
  }

  it should "swap the sides when the token is asked for first, valuing depth at the deepest pool's price" in {
    val listed = LD2Market.list(Some(t), None, 0, 9, all, Seq.empty, 16)
    listed.map(_.poolId) shouldBe Seq(deepT.nft, shallowT.nft)
    listed.head.reserveA shouldBe 500
    listed.head.price.map(_.toDouble) shouldBe Some(2.0)
    // The shallow pool's 10 T at the deep pool's 2 ERG, on both sides
    listed(1).depthErg shouldBe Some(BigInt(40 * Erg))
  }

  "The market on two tokens" should "list their token pool, valued through the first token's ERG pool" in {
    val listed = LD2Market.list(Some(u), Some(t), 0, 0, all, Seq.empty, 16)
    listed.loneElement.poolId shouldBe tu.nft
    listed.head.kind shouldBe "ergodex-t2t"
    listed.head.reserveA shouldBe 200
    listed.head.reserveB shouldBe 50
    listed.head.price.map(_.toDouble) shouldBe Some(0.25)
    // 200 U at 0.5 ERG, twice
    listed.head.depthErg shouldBe Some(BigInt(200 * Erg))
  }

  it should "leave depth unknown when neither token has an ERG pool" in {
    LD2Market.list(Some(orphan), Some("d4" * 32), 0, 0, all, Seq.empty, 16).loneElement.depthErg shouldBe None
  }

  it should "list at most the number asked for, and refuse a pair of one token" in {
    LD2Market.list(None, Some(t), 9, 0, all, Seq.empty, 1).map(_.poolId) shouldBe Seq(deepT.nft)
    an[IllegalArgumentException] should be thrownBy LD2Market.list(Some(t), Some(t), 0, 0, all, Seq.empty, 16)
  }

  "The tracker's pools" should "yield ErgoDEX pools of either shape and nothing else" in {
    val box = support.ErgoDexFixtures.poolBox
    val tracked = Iterator(
      TrackedBox(box, 1, PoolDeployment.ErgoDexNative),
      TrackedBox(box.copy(boxId = "ee" * 32), 1, PoolDeployment.ErgoDexCl))
    LD2Market.ergoDexPools(tracked).map(_.nft) shouldBe Seq(box.assets.head.tokenId)
  }

  private implicit class Lone[A](xs: Seq[A]) {
    def loneElement: A = { xs should have size 1; xs.head }
  }
}
