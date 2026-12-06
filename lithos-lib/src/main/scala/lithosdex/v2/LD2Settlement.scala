package lithosdex.v2

import org.ergoplatform.appkit.impl.InputBoxImpl
import org.ergoplatform.sdk.ErgoId
import scorex.crypto.hash.Blake2b256
import work.lithos.mutations.InputUTXO

import java.nio.ByteBuffer

/**
 * Off-chain mirror of LD2_SettlementLogic: the venue list encoding, its hash, previous-block quotes
 * and a one-pair batch's amounts, with the contract's rounding. A builder plans with this and the
 * contract checks the same numbers.
 */
object LD2Settlement {

  /** ERG in a venue entry: 32 zero bytes. */
  val ErgId: Array[Byte] = Array.fill[Byte](32)(0)

  /** Venue kinds, as indices into the singleton's R6. */
  final val KindFullRange: Byte = 0
  final val KindCL: Byte        = 1
  final val KindErgoDexN2T: Byte = 2
  final val KindErgoDexT2T: Byte = 3

  final val EntrySize: Int = 185

  /** Settlement parameters as the singleton's R4 holds them. */
  final case class Params(rebateBps: Long = 5000L, routedLpBps: Long = 1500L, routedRollupBps: Long = 2000L,
                          cowLpTenthBps: Long = 150L, cowRollupTenthBps: Long = 150L, compoundBps: Long = 5000L,
                          rollupSellDropBps: Long = 100L, cowEligibleFeeBps: Long = 100L) {
    def toSeq: Seq[Long] = Seq(rebateBps, routedLpBps, routedRollupBps, cowLpTenthBps, cowRollupTenthBps,
      compoundBps, rollupSellDropBps, cowEligibleFeeBps)
  }

  /** One venue list entry. Token IDs use [[ErgId]] for ERG. */
  final case class Entry(id: Array[Byte], state: Array[Byte], tokenX: Array[Byte], tokenY: Array[Byte], kind: Byte,
                         feeNum: Long, prevX: Long, prevY: Long, virtualX: Long, virtualY: Long, curX: Long, curY: Long) {
    def bytes: Array[Byte] = {
      val buffer = ByteBuffer.allocate(EntrySize)
      buffer.put(id).put(state).put(tokenX).put(tokenY).put(kind)
      Seq(feeNum, prevX, prevY, virtualX, virtualY, curX, curY).foreach(value => buffer.putLong(value))
      buffer.array()
    }

    def onPair(x: Array[Byte], y: Array[Byte]): Boolean = tokenX.sameElements(x) && tokenY.sameElements(y)
    def isV2: Boolean = kind < 2
    def inRange: Boolean = curX > 0L && curY > 0L

    /** Exact-input quote at previous-block reserves, capped at the real output reserve. */
    def quote(amountIn: BigInt, sellsX: Boolean): BigInt = {
      val (shiftedIn, shiftedOut, realOut) =
        if (sellsX) (BigInt(prevX) + virtualX, BigInt(prevY) + virtualY, BigInt(prevY))
        else (BigInt(prevY) + virtualY, BigInt(prevX) + virtualX, BigInt(prevX))
      val denominator = shiftedIn * 10000 + amountIn * feeNum
      val curveOut = if (denominator > 0 && amountIn > 0) shiftedOut * amountIn * feeNum / denominator else BigInt(0)
      curveOut.min(realOut)
    }
  }

  object Entry {
    def parse(bytes: Array[Byte]): Entry = {
      require(bytes.length == EntrySize, s"A venue entry is $EntrySize bytes")
      val buffer = ByteBuffer.wrap(bytes)
      def take(n: Int): Array[Byte] = { val out = new Array[Byte](n); buffer.get(out); out }
      Entry(take(32), take(32), take(32), take(32), buffer.get(),
        buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong, buffer.getLong)
    }
  }

  /** The chained hash the singleton's R8 holds. */
  def listHash(entries: Seq[Entry]): Array[Byte] =
    entries.foldLeft(Blake2b256.hash(Array.emptyByteArray))((hash, entry) => Blake2b256.hash(hash ++ entry.bytes))

  /** blake2b256 of a box's bytes without its transaction reference: an entry's state field. */
  def stateOf(box: InputUTXO): Array[Byte] =
    Blake2b256.hash(box.input.asInstanceOf[InputBoxImpl].getErgoBox.bytesWithNoRef)

  def canon(tokenId: Option[ErgoId]): Array[Byte] = tokenId.fold(ErgId)(_.getBytes)

  /** A one-pair batch's amounts, as the contract derives them. */
  final case class Batch(totalX: BigInt, totalY: BigInt, crossX: BigInt, crossY: BigInt,
                         cowLpX: BigInt, cowLpY: BigInt, cowRollX: BigInt, cowRollY: BigInt,
                         residualX: BigInt, residualY: BigInt, direct: BigInt, routeOut: BigInt,
                         lpRouted: BigInt, rollRouted: BigInt, traderRouted: BigInt,
                         owedToXSellers: BigInt, owedToYSellers: BigInt) {

    def owedFor(amountIn: BigInt, sellsX: Boolean): BigInt =
      if (sellsX) (if (totalX > 0) amountIn * owedToXSellers / totalX else 0)
      else (if (totalY > 0) amountIn * owedToYSellers / totalY else 0)
  }

  /**
   * The CoW midpoint as (Y, X) sums: each listed venue's previous-block price weighted by its real
   * X reserve, venues out of range at the previous block skipped. Each venue's Y term rounds down.
   */
  def midpoint(onPair: Seq[Entry]): (BigInt, BigInt) = {
    val priced = onPair.filter(entry => entry.prevX > 0L && entry.prevY > 0L)
    val refY = priced.map { entry =>
      val shiftedX = BigInt(entry.prevX) + entry.virtualX
      if (shiftedX > 0) BigInt(entry.prevX) * (BigInt(entry.prevY) + entry.virtualY) / shiftedX else BigInt(0)
    }.sum
    (refY, priced.map(entry => BigInt(entry.prevX)).sum)
  }

  /**
   * Plan a batch whose venue legs move `netX` and `netY` into the venues (negative when paid out).
   * `onPair` is every listed venue on the pair; `v2OnRoute` is whether any V2 venue is among the legs.
   */
  def batch(params: Params, onPair: Seq[Entry], orderedX: BigInt, orderedY: BigInt,
            soldX: BigInt, soldY: BigInt, netY: BigInt, netX: BigInt, v2OnRoute: Boolean): Batch = {
    val totalX = orderedX + soldX
    val totalY = orderedY + soldY
    val (refY, refX) = midpoint(onPair)
    val xHeavy = totalX * refY >= totalY * refX
    val crossY = if (xHeavy) totalY else if (refX > 0) totalX * refY / refX else BigInt(0)
    val crossX = if (xHeavy) (if (refY > 0) totalY * refX / refY else BigInt(0)) else totalX
    val residualX = totalX - crossX
    val residualY = totalY - crossY
    val routeOut = if (residualX > 0) -netY else -netX
    val direct = onPair.map(e => if (residualX > 0) e.quote(residualX, sellsX = true) else e.quote(residualY, sellsX = false))
      .foldLeft(BigInt(0))(_ max _)
    val routed = residualX > 0 || residualY > 0
    val saving = if (routed && routeOut > direct) routeOut - direct else BigInt(0)
    val lpRouted = if (v2OnRoute) saving * params.routedLpBps / 10000 else BigInt(0)
    val rollRouted = saving * params.routedRollupBps / 10000 + (if (v2OnRoute) BigInt(0) else saving * params.routedLpBps / 10000)
    val traderRouted = if (routed) routeOut - lpRouted - rollRouted else BigInt(0)
    val cowLpX = crossX * params.cowLpTenthBps / 100000
    val cowLpY = crossY * params.cowLpTenthBps / 100000
    val cowRollX = crossX * params.cowRollupTenthBps / 100000
    val cowRollY = crossY * params.cowRollupTenthBps / 100000
    Batch(totalX, totalY, crossX, crossY, cowLpX, cowLpY, cowRollX, cowRollY, residualX, residualY, direct, routeOut,
      lpRouted, rollRouted, traderRouted,
      owedToXSellers = crossY - cowLpY - cowRollY + (if (residualX > 0) traderRouted else BigInt(0)),
      owedToYSellers = crossX - cowLpX - cowRollX + (if (residualY > 0) traderRouted else BigInt(0)))
  }
}
