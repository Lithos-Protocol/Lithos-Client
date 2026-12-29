package transactions.batching.mew

import lithosdex.v2.LD2Scripts
import node.model.NodeBox
import pricing.SwapCurve

import scala.util.Try

/**
 * MewFinance's two pool contracts, ERG/token and token/token. Each is one tree with no per-pool constants and no network bytes,
 * so it serves every pool on both networks. A pool holds [pool NFT, LP minted at Long.MaxValue, X?, Y], X being its ERG when
 * left out, and R4 is an Int fee over 10,000. Its successor is the output its context variable 0 names, so several of them, and
 * a pool that has to stand first, fit one transaction.
 */
object MewContracts {
  final val NativePoolErgoTree: String =
    "19e103150400040204020404040405feffffffffffffffff0105feffffffffffffffff0106022710040004060500040004a0" +
    "9c010500050005000580dac40904a00b040004000402d819d601b2a5e4e3000400d602e4c6a70404d603db63087201d604db" +
    "6308a7d605b27204730000d606b27203730100d607b27204730200d608b27203730300d609b27204730400d60a9973058c72" +
    "0702d60b999973068c720602720ad60cc17201d60dc1a7d60e99720c720dd60f8c720902d6107e720f06d6117e720e06d612" +
    "998c720802720fd6137e721206d6147e720d06d6157307d6167e720b06d6177e720a06d6189c72117217d6199c72137217d1" +
    "ededededededededed93c27201c2a793e4c672010404720293b272037308007205938c7206018c720701938c7208018c7209" +
    "0193b1720373099593720b730aeded917202730b907202730cd801d61a7e7202069591720e730d929c9c72107211721a9cf0" +
    "72139a9c721472159c7211721a929c9c72147213721a9cf072119a9c721072159c7213721a95ed91720e730e917212730f90" +
    "7216a19d721872149d72197210ed9272189c721672149272199c7216721091720c7310928cc772010199a3731193b1b5a4d9" +
    "011a63d801d61cdb6308721aed91b1721c7312938cb2721c731300018c7205017314"

  final val TokenPoolErgoTree: String = LD2Scripts.MewT2TPoolTreeHex

  /** The least ERG an ERG/token pool's contract leaves in its successor is one more than this. */
  final val MinReserveErg: Long = 10000000L
}

/** A pool's balances: `x` is its ERG when `xId` is None, else its X token. */
final case class MewPool(nft: String, lpId: String, xId: Option[String], yId: String, x: Long, y: Long, lp: Long,
                         feeNum: Int, boxId: String) {

  def curve: SwapCurve = SwapCurve.Mew(feeNum)

  /** This pool with `amountIn` of X, or of Y, traded for `amountOut` of the other, or None when its contract would refuse that. */
  def traded(amountIn: Long, amountOut: Long, xIn: Boolean): Option[MewPool] = Try {
    if (xIn) copy(x = Math.addExact(x, amountIn), y = y - amountOut) else copy(x = x - amountOut, y = Math.addExact(y, amountIn))
  }.toOption.filter(next => amountIn > 0L && amountOut > 0L && next.y > 0L &&
    next.x > (if (xId.isEmpty) MewContracts.MinReserveErg else 0L))
}

object MewPool {

  /** The pool `box` holds, when it is at one of the two contracts with that contract's tokens and fee. */
  def parse(box: NodeBox): Option[MewPool] = {
    val native = box.ergoTree == MewContracts.NativePoolErgoTree
    val ids = box.assets.map(_.tokenId)
    if (!native && box.ergoTree != MewContracts.TokenPoolErgoTree || box.assets.size != (if (native) 3 else 4) ||
      ids.distinct.size != ids.size || box.assets.head.amount != 1L || box.assets.exists(_.amount <= 0L)) None
    else {
      val (nft, lp, y) = (box.assets.head, box.assets(1), box.assets.last)
      val x = if (native) None else Some(box.assets(2))
      feeOf(box).map(fee => MewPool(nft.tokenId, lp.tokenId, x.map(_.tokenId), y.tokenId, x.fold(box.value)(_.amount), y.amount,
        lp.amount, fee, box.boxId)).filter(p => p.xId.isDefined || p.x > MewContracts.MinReserveErg)
    }
  }

  private def feeOf(box: NodeBox): Option[Int] = box.additionalRegisters.get(4).flatMap(hex =>
    Try(org.ergoplatform.appkit.ErgoValue.fromHex(hex).getValue).toOption.collect { case i: java.lang.Integer => i.intValue() })
    .filter(fee => fee > 0 && fee <= SwapCurve.MewFeeDenominator)
}
