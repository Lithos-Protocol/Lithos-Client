package transactions.batching.mew

import node.model.{NodeAsset, NodeBox, NodeRegisters}
import org.ergoplatform.appkit.ErgoValue
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import support.FakeNodeContext
import transactions.batching.arb.ArbFixtures

/** What reads as a MewFinance pool, and the trades its contract leaves room for. */
class MewPoolSpec extends AnyFlatSpec with Matchers {
  import ArbFixtures._

  private val (node, _, _) = FakeNodeContext(numAddresses = 1)
  private val native: NodeBox = node.getClient.execute(mewPool(_, id(1), id(2), 100 * Erg, 5000L))
  private val token: NodeBox = node.getClient.execute(mewTokenPool(_, id(3), id(4), id(5), 7000L, 9000L))
  private def fee(value: ErgoValue[_]): NodeRegisters = NodeRegisters(Map("R4" -> value.toHex))

  "A MewFinance pool" should "be read at either contract, X its ERG or its third token" in {
    val (n, t) = (MewPool.parse(native).get, MewPool.parse(token).get)
    (n.nft, n.xId, n.yId, n.x, n.y, n.feeNum, n.boxId) shouldBe ((id(1), None, id(2), 100 * Erg, 5000L, 9900, native.boxId))
    (t.nft, t.xId, t.yId, t.x, t.y) shouldBe ((id(3), Some(id(4)), id(5), 7000L, 9000L))
  }

  it should "be nothing else: another contract, other tokens, or a fee its contract refuses" in {
    Seq(native.copy(ergoTree = token.ergoTree), native.copy(assets = native.assets.updated(0, NodeAsset(id(1), 2L))),
      native.copy(assets = native.assets :+ NodeAsset(id(9), 1L)), native.copy(assets = native.assets.updated(2, native.assets(1))),
      native.copy(value = MewContracts.MinReserveErg), native.copy(ergoTree = "00"), native.copy(assets = Nil),
      native.copy(additionalRegisters = NodeRegisters.empty), native.copy(additionalRegisters = fee(ErgoValue.of(10001))),
      native.copy(additionalRegisters = fee(ErgoValue.of(0))), native.copy(additionalRegisters = fee(ErgoValue.of(9900L)))
    ).foreach(MewPool.parse(_) shouldBe None)
    MewPool.parse(native.copy(additionalRegisters = fee(ErgoValue.of(10000)))).map(_.feeNum) shouldBe Some(10000)
  }

  "A trade" should "leave an ERG pool over 0.01 ERG, and some of every token" in {
    val (n, t) = (MewPool.parse(native).get, MewPool.parse(token).get)
    n.traded(10L, n.x - MewContracts.MinReserveErg - 1L, xIn = false).map(_.x) shouldBe Some(MewContracts.MinReserveErg + 1L)
    n.traded(10L, n.x - MewContracts.MinReserveErg, xIn = false) shouldBe None
    n.traded(10L, n.y, xIn = true) shouldBe None
    t.traded(10L, t.x - 1L, xIn = false).map(_.x) shouldBe Some(1L)
    t.traded(10L, t.x, xIn = false) shouldBe None
    t.traded(Long.MaxValue, 1L, xIn = true) shouldBe None
  }
}
