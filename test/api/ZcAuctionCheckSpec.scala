package api

import api.zc.{ZcAuctionCheck, ZcSigUsd}
import configs.BatchingConfig
import node.model.{NodeAsset, NodeBox}
import org.ergoplatform.appkit.BlockchainContext
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.mock
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigmafi.zc.{ZcContracts, ZcExpression, ZcMarket}
import support.FakeNodeContext
import transactions.batching.arb.{ArbFixtures, ArbPoolEntry}
import transactions.batching.sigmafi.zc.ZcBondTerms
import transactions.batching.tracking.{TrackedPools, TrackerFixtures}

/** Whether a loan's collateral would find a buyer at its auction, from the pools the client tracks. */
class ZcAuctionCheckSpec extends AnyFlatSpec with Matchers {
  import ArbFixtures._

  private val (node, _, _) = FakeNodeContext(mock(classOf[_root_.node.NodeApi]), numAddresses = 1)
  private val SigUsd = ZcContracts.SigUsdId
  private val (rsn, meow, hns) = (ZcMarket.Rsn.tokenId.get, ZcMarket.Meow.tokenId.get, ZcMarket.Hns.tokenId.get)
  private val rule = ZcContracts.expression(ZcExpression.AuctionLiquidation, None).hash
  private val MinBox = 1000000L

  private def in[A](f: BlockchainContext => A): A = node.getClient.execute(ctx => f(ctx))
  private def pools(boxes: NodeBox*): Option[TrackedPools] =
    Some(TrackedPools.seeded(1000, "h" + boxes.map(_.boxId).mkString.hashCode, boxes.map(TrackerFixtures.shapes.read(_, 990).get), cut = false))
  private def check(tracked: Option[TrackedPools], v2: Map[String, ArbPoolEntry] = Map.empty, denied: Set[String] = Set.empty) =
    new ZcAuctionCheck(node, () => tracked, _ => v2, BatchingConfig.ErgoDexDefault, denied)
  private def loan(market: ZcMarket, repayment: Long, erg: Long, tokens: (String, Long)*): ZcBondTerms =
    ZcBondTerms(market, repayment, 0L, Vector.empty, rule, erg, tokens.map { case (id, n) => NodeAsset(id, n) }, 1000L, 5000L, 50000000L)

  /** 100 of each token's units an ERG, HNS two to a MEOW. */
  private lazy val (usdPool, rsnPool, meowPool, hnsPool) = in(ctx => (nativePool(ctx, id(1), SigUsd, 100000 * Erg, 10000000L),
    nativePool(ctx, id(2), rsn, 1000 * Erg, 100000L), mewPool(ctx, id(3), meow, 100000 * Erg, 10000000L),
    mewTokenPool(ctx, id(4), meow, hns, 10000000L, 20000000L)))
  private lazy val all = check(pools(usdPool, rsnPool, meowPool, hnsPool))
  private def sells(c: ZcAuctionCheck, loan: ZcBondTerms): Option[Boolean] = in(c.sells(_, loan))

  "Collateral" should "sell where one transaction pays the debt with it" in {
    sells(all, loan(ZcMarket.SigUsd, 1000L, 15 * Erg)) shouldBe Some(true)
    sells(all, loan(ZcMarket.Erg, 10 * Erg, MinBox, rsn -> 1500L)) shouldBe Some(true)
    sells(all, loan(ZcMarket.SigUsd, 1000L, 2 * MinBox, meow -> 1500L)) shouldBe Some(true)
    sells(all, loan(ZcMarket.Hns, 2000L, 2 * MinBox, rsn -> 1600L)) shouldBe Some(true)
  }

  it should "not sell where no pool trades it, two pools would have to stand first, or it is worth too little for its pool" in {
    sells(all, loan(ZcMarket.Erg, 10 * Erg, MinBox, "cc" * 32 -> 1L)) shouldBe Some(false)
    sells(all, loan(ZcMarket.SigUsd, 1000L, 2 * MinBox, rsn -> 1500L)) shouldBe Some(false)
    // Worth half as much again as is owed, but as much as the pool holds
    sells(all, loan(ZcMarket.Erg, 667 * Erg, MinBox, rsn -> 100000L)) shouldBe Some(false)
    // The debt is the repayment and 10%, and the pool keeps 1%
    sells(all, loan(ZcMarket.Erg, 10 * Erg, MinBox, meow -> 1110L)) shouldBe Some(false)
    sells(all, loan(ZcMarket.Erg, 10 * Erg, MinBox, meow -> 1115L)) shouldBe Some(true)
  }

  it should "sell where a dearer pool that stands anywhere has to replace the cheaper one" in {
    val dearer = in(mewPool(_, id(9), rsn, 900 * Erg, 100000L))
    sells(check(pools(usdPool, rsnPool, dearer)), loan(ZcMarket.SigUsd, 1000L, 2 * MinBox, rsn -> 1500L)) shouldBe Some(true)
  }

  it should "need no buyer when it already holds the debt" in {
    sells(check(pools()), loan(ZcMarket.Erg, 10 * Erg, 11 * Erg)) shouldBe Some(true)
    sells(check(pools()), loan(ZcMarket.Rsn, 1000L, 5 * MinBox, rsn -> 1100L)) shouldBe Some(true)
    sells(check(pools()), loan(ZcMarket.Rsn, 1000L, 5 * MinBox, rsn -> 1099L, meow -> 1L)) shouldBe Some(false)
  }

  it should "sell in parts through pools that cannot share a transaction, what the loan already holds of its currency counting" in {
    val Seq(a, b) = Seq(11, 12).map(n => in(nativePool(_, id(n), rsn, 1000 * Erg, 1000000000L)))
    // One pool pays 545 ERG for all of it, two pay 374 each for half
    def erg(boxes: NodeBox*)(repayment: Long, nano: Long = Erg / 100) =
      sells(check(pools(boxes: _*)), loan(ZcMarket.Erg, repayment * Erg, nano, rsn -> 1200000000L)).get
    Seq(erg(a)(490), erg(a)(500), erg(a, b)(500), erg(a, b)(675), erg(a, b)(690)) shouldBe Seq(true, false, true, true, false)
    // 100 ERG in the collateral are raised from the start
    Seq(erg(a, b)(760, 100 * Erg), erg(a, b)(780, 100 * Erg)) shouldBe Seq(true, false)
    // A loan in a token, on ERG alone: 1,200 ERG in one pool buy 545 units, in two 748
    val lit = ZcMarket.Lit.tokenId.get
    val Seq(c, d) = Seq(13, 14).map(n => in(nativePool(_, id(n), lit, 1000 * Erg, 1000000000L)))
    def inLit(boxes: NodeBox*)(repayment: Long) = sells(check(pools(boxes: _*)), loan(ZcMarket.Lit, repayment, 1200 * Erg)).get
    Seq(inLit(c)(490000000L), inLit(c)(600000000L), inLit(c, d)(600000000L), inLit(c, d)(690000000L)) shouldBe Seq(true, false, true, false)
    // Selling RSN and buying LIT each need a pool that stands first, so no part can do both without a stake
    sells(check(pools(a, c)), loan(ZcMarket.Lit, 1000000L, Erg / 100, rsn -> 1200000000L)) shouldBe Some(false)
  }

  "How SigUSD stands" should "come from its largest ERG pool, and say how far that is from a dollar" in {
    val small = in(nativePool(_, id(21), SigUsd, 10 * Erg, 100L))
    val s = in(check(pools(small, usdPool)).sigUsd(_)).get
    (s.poolErg, s.poolCents, s.bank) shouldBe ((100000 * Erg, 10000000L, None))
    // A cent costs 0.01 ERG there. At 1 ERG a dollar that is par
    Seq(Erg, Erg * 100 / 107, Erg * 100 / 93).map(s.premiumBps(_).get) shouldBe Seq(0L, 700L, -700L)
    in(check(None).sigUsd(_)) shouldBe None
    in(check(pools(rsnPool)).sigUsd(_)) shouldBe None
    ZcSigUsd(1L, 1L, Some((99 * Erg, 10000L))).bankBps(Erg) shouldBe Some(9900L)
  }

  "Collateral" should "be unknown while the pools cannot be read, and leave out denied ones" in {
    sells(check(None), loan(ZcMarket.SigUsd, 1000L, 15 * Erg)) shouldBe None
    sells(check(pools(usdPool), denied = Set(id(1))), loan(ZcMarket.SigUsd, 1000L, 15 * Erg)) shouldBe Some(false)
    val failing = new ZcAuctionCheck(node, () => pools(usdPool), _ => throw new RuntimeException("busy"), BatchingConfig.ErgoDexDefault, Set.empty)
    // V2 is only asked where the rest does not settle it
    sells(failing, loan(ZcMarket.SigUsd, 1000L, 15 * Erg)) shouldBe Some(true)
    sells(failing, loan(ZcMarket.SigUsd, 1000L, 2 * MinBox, rsn -> 1500L)) shouldBe None
  }
}
