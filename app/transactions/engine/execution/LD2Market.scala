package transactions.engine.execution

import lithosdex.v2.LD2SettlementBuilder
import transactions.batching.ergodex.ErgoDexPool
import transactions.batching.tracking.{PoolDeployment, TrackedBox}

/**
 * ErgoDEX AMM pools and Mew token/token pools on one pair, as `GET /dex/v2/market` lists them. Pure: the
 * caller reads the pools and token decimals.
 */
object LD2Market {

  /**
   * One pool on the pair, its sides named for the caller's `tokenA` and `tokenB`.
   *
   * @param feeBps   the pool's swap fee
   * @param price    mid price before fees, tokenB per tokenA in display units; None for an empty side
   * @param depthErg both sides in nanoERG at the mid price of the deepest ErgoDEX ERG pool of a side's token;
   *                 None when neither side is ERG or has such a pool
   */
  final case class Pool(source: String, kind: String, poolId: String, boxId: String, reserveA: Long, reserveB: Long,
                        feeBps: Long, price: Option[BigDecimal], depthErg: Option[BigInt])

  /** Every ErgoDEX AMM pool of either shape among the tracker's pools. */
  def ergoDexPools(tracked: Iterator[TrackedBox]): Vector[ErgoDexPool] =
    tracked.filter(t => t.deployment == PoolDeployment.ErgoDexNative || t.deployment == PoolDeployment.ErgoDexToken)
      .flatMap(t => ErgoDexPool.parse(t.box)).toVector

  /**
   * The pools trading `a` against `b`, None being ERG, deepest first: by ERG depth, then by `a` reserve, then id.
   *
   * @param ergoDex every ErgoDEX pool, not only this pair's: the ERG pools among them price each side
   * @param mew     Mew pools, already scanned; only this pair's are kept
   */
  def list(a: Option[String], b: Option[String], decimalsA: Int, decimalsB: Int,
           ergoDex: Seq[ErgoDexPool], mew: Seq[LD2SettlementBuilder.LegacyVenue], max: Int): Vector[Pool] = {
    require(a != b, "tokenA and tokenB must differ")
    // nanoERG per raw unit, from the deepest ErgoDEX ERG pool of the token
    def ergPrice(asset: Option[String]): Option[BigDecimal] = asset match {
      case None => Some(BigDecimal(1))
      case Some(id) => ergoDex.iterator.filter(p => p.xId.isEmpty && p.yId == id && p.reservesY > 0L)
        .reduceOption((p, q) => if (q.reservesX > p.reservesX) q else p)
        .map(p => BigDecimal(p.reservesX) / BigDecimal(p.reservesY))
    }
    lazy val priceA = ergPrice(a)
    lazy val priceB = ergPrice(b)

    def pool(source: String, kind: String, poolId: String, boxId: String,
             reserveA: Long, reserveB: Long, feeBps: Long): Pool = {
      val price =
        if (reserveA <= 0L) None
        else Some(BigDecimal(reserveB) / BigDecimal(reserveA) * BigDecimal(10).pow(decimalsA - decimalsB))
      val depth = priceA.map(_ * reserveA * 2).orElse(priceB.map(_ * reserveB * 2))
        .map(_.setScale(0, BigDecimal.RoundingMode.DOWN).toBigInt)
      Pool(source, kind, poolId, boxId, reserveA, reserveB, feeBps, price, depth)
    }

    val onPair = ergoDex.filter(p => Set(p.xId, Some(p.yId)) == Set(a, b)).map { p =>
      val aIsX = p.xId == a
      pool("ergodex", if (p.xId.isEmpty) "ergodex-n2t" else "ergodex-t2t", p.nft, p.boxId,
        if (aIsX) p.reservesX else p.reservesY, if (aIsX) p.reservesY else p.reservesX,
        (1000L - p.feeNum) * 10L)
    }
    val (canonicalX, canonicalY) = LD2SettlementBuilder.canonicalPair(
      a.map(org.ergoplatform.sdk.ErgoId.create), b.map(org.ergoplatform.sdk.ErgoId.create))
    val mewOnPair = if (a.isEmpty || b.isEmpty) Seq.empty else mew.filter(_.entry.onPair(canonicalX, canonicalY)).map { v =>
      val aIsX = a.exists(id => org.bouncycastle.util.encoders.Hex.toHexString(v.entry.tokenX) == id)
      pool("mew", "mew-t2t", v.idHex, v.input.id.toString,
        if (aIsX) v.entry.curX else v.entry.curY, if (aIsX) v.entry.curY else v.entry.curX,
        10000L - v.entry.feeNum)
    }
    (onPair ++ mewOnPair).toVector
      .sortBy(p => (-p.depthErg.getOrElse(BigInt(-1)), -p.reserveA, p.poolId))
      .take(max)
  }
}
