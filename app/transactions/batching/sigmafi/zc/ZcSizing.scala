package transactions.batching.sigmafi.zc

import node.model.NodeBox
import org.ergoplatform.appkit.BlockchainContext
import sigmafi.zc.ZcMarket
import utils.BoxMinimum
import work.lithos.mutations.UTXO

/**
 * The size rules for the ZC boxes this client makes: the node's ([[BoxMinimum]]), with `ZcBoxes.MinBox` as a floor. ZC
 * contracts take `next.value >= …`, so a builder raises a box to its own minimum instead of leaving it at `MinBox`,
 * which covers only boxes up to 2,777 bytes.
 */
object ZcSizing {

  /** The largest box the node accepts, in bytes. */
  final val MaxBoxBytes: Int = BoxMinimum.MaxBoxBytes

  /** Mainnet's nanoERG per byte, for pre-filters that run without a node context. Builders read the node's own. */
  final val DefaultPerByte = 360L

  /**
   * The most distinct collateral tokens a bond may carry. A liquidated bond pulled into a Dutch vault, whose tree is
   * 2.2 KB, passes 4,096 bytes at about 44, and its shares could then never be partly claimed.
   */
  final val MaxCollateralTokens = 30

  /**
   * The most collateral tokens an order this client writes may list. The borrower of a token loan may add its currency as
   * collateral later, so an order that does not hold it leaves it a place: over the cap no lend offer takes the bond.
   */
  def maxOrderTokens(m: ZcMarket, collateral: Seq[String]): Int =
    if (m.tokenId.exists(id => !collateral.contains(id))) MaxCollateralTokens - 1 else MaxCollateralTokens

  /** An offer continuation's R6: its policy hash, unit rule hash and predecessor id, 32 bytes each, with type and length. */
  private final val OfferRestR6Bytes = 98

  def perByte(ctx: BlockchainContext): Long = BoxMinimum.perByte(ctx)

  def bytes(ctx: BlockchainContext, u: UTXO): Int = BoxMinimum.bytes(ctx, u)

  /** `u` at `value`, raised to `MinBox` and to the node's minimum for its size; refused past [[MaxBoxBytes]]. */
  def sized(ctx: BlockchainContext, u: UTXO, value: Long): UTXO =
    BoxMinimum.sized(ctx, u, math.max(value, ZcBoxes.MinBox))

  /** The least `u` may hold. */
  def least(ctx: BlockchainContext, u: UTXO): Long = sized(ctx, u, ZcBoxes.MinBox).value

  /** Why the node would refuse `u` at the value it holds, or a ZC contract would when that is under `floor`, or None. */
  def refusal(ctx: BlockchainContext, u: UTXO, floor: Long = ZcBoxes.MinBox): Option[String] = {
    val size = bytes(ctx, u)
    val need = math.max(floor, Math.multiplyExact(size.toLong, perByte(ctx)))
    if (size > MaxBoxBytes) Some(s"$size bytes, over the node's $MaxBoxBytes-byte limit")
    else if (u.value < need) Some(s"${u.value} nanoERG, under the $need its $size bytes need")
    else None
  }

  /** Serialized bytes of a box read from the node, counted from its JSON fields. */
  def bytes(box: NodeBox): Int =
    vlq(box.value) + box.ergoTree.length / 2 + vlq(box.creationHeight.toLong) + 1 +
      box.assets.map(a => 32 + vlq(a.amount)).sum + 1 +
      box.additionalRegisters.values.values.map(_.length / 2).sum + BoxMinimum.RefBytes

  /**
   * The least an offer's continuation may hold, at [[DefaultPerByte]]: the offer's own box with R6 grown to its
   * predecessor form. Its value and remaining capital only shrink, so this never undercounts.
   */
  def offerRestLeast(box: NodeBox): Long = {
    val r6 = box.additionalRegisters.get(6).fold(0)(_.length / 2)
    math.max(ZcBoxes.MinBox, (bytes(box) - r6 + OfferRestR6Bytes).toLong * DefaultPerByte)
  }

  /** The least the successor of `box` may hold when it has no more in it, at [[DefaultPerByte]]. Its height and count may take a few bytes more. */
  def restLeast(box: NodeBox): Long = (bytes(box) + CountBytes).toLong * DefaultPerByte

  private final val CountBytes = 12

  /**
   * What a sale order's continuation has to hold, at [[DefaultPerByte]]: at least the order's own nanoERG, and its minimum with R6 naming
   * the order it continues. None when it would be larger than the node takes, so that only the whole order can be bought.
   */
  def askRest(box: NodeBox): Option[Long] = {
    // Its height is today's, and its value may take a byte more
    val size = bytes(box) - box.additionalRegisters.get(6).fold(0)(_.length / 2) + IdBytes - vlq(box.creationHeight.toLong) + HeightBytes + 2
    if (size > MaxBoxBytes) None else Some(math.max(box.value, size.toLong * DefaultPerByte))
  }

  /**
   * Whether a box of `nanoErg` at a script of `script` bytes, holding `amounts` of that many tokens and `registers` bytes
   * of registers, would be one the node takes at [[DefaultPerByte]].
   */
  def pays(script: Int, nanoErg: Long, amounts: Seq[Long], registers: Int): Boolean = {
    val size = vlq(nanoErg) + script + HeightBytes + 1 + amounts.map(a => 32 + vlq(a)).sum + 1 + registers + BoxMinimum.RefBytes
    size <= MaxBoxBytes && nanoErg >= size.toLong * DefaultPerByte
  }

  /** A creation height of today, and a register holding one box id. */
  private final val HeightBytes = 3
  private final val IdBytes = 34

  /** Whether a sale of `units` tagged with its ask can pay its seller, whose script is `script` bytes, `price` of `m`. */
  def paysSeller(m: ZcMarket, script: Int, price: Long): Boolean =
    // R4 the ask's id, R5 the units in at least a type and a byte
    if (m.tokenId.isEmpty) pays(script, math.max(price, ZcBoxes.MinBox), Seq.empty, IdBytes + 2)
    else pays(script, ZcBoxes.MinBox, Seq(price), IdBytes + 2)

  /**
   * Whether no match can serve `r`, whose named script is `script` bytes: its borrower could not be paid by a liquidation, its
   * seller by any price it asks, or its owner sent a unit. A lower bound on each box's size, so a builder may still refuse
   * one this lets by.
   */
  def unserved(r: ZcRecord, script: Int): Boolean = r match {
    case o: ZcOrder => ZcRules.borrowerRefusal(o.market, script).isDefined
    case a: ZcAsk =>
      // A priced ask's floor says nothing of the most it can be paid
      val most = if (a.priced) BigInt(Long.MaxValue) else ZcRules.fixedPrice(a, a.token.amount)
      !paysSeller(a.market, script, most.min(BigInt(Long.MaxValue)).max(BigInt(1)).toLong)
    // Three empty registers, then the offer's id. An offer that delivers into shares sends its owner none of its bond units
    case o: ZcOffer => !ZcRules.delivers(o) && !pays(script, ZcBoxes.MinBox, Seq(1L), 6 + IdBytes)
    case _ => false
  }

  private def vlq(n: Long): Int = {
    var rest = n >>> 7
    var size = 1
    while (rest != 0L) { rest >>>= 7; size += 1 }
    size
  }
}
