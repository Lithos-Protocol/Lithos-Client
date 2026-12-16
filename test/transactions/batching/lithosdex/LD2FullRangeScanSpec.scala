package transactions.batching.lithosdex

import _root_.contracts.specs.lithosdex.LD2SettlementSpecBase
import lithosdex.v2.LD2Swaps
import lithosdex.v2.LD2SwapMath.Reserves
import node.MutationConversions._
import node.model.{IndexedBox, NodeAsset, NodeBox, NodeRegisters}
import org.ergoplatform.appkit.Parameters
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.InputUTXO

import scala.concurrent.duration._
import scala.util.Success

/** A malformed full-range pool record is refused on its own and never sinks the venue scan. */
class LD2FullRangeScanSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg

  private def toIndexed(box: InputUTXO): IndexedBox = {
    val in = box.input
    IndexedBox(
      NodeBox(box.id.toString, in.getTransactionId, box.value, in.getTransactionIndex, in.getCreationHeight,
        box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
        NodeRegisters.fromOrdered(box.registers.map(_.toHex))),
      "", in.getCreationHeight, 0L
    )
  }

  property("A full-range pool whose vault NFT repeats one of its tokens is refused alone, never the scan") {
    withCtx { ctx =>
      val reserves = Reserves(100L * erg, 200L * erg, 0, 0)
      val first  = FullRange(ErgLit, reserves)
      // Its vault NFT is the LIT it trades. The guard hash is given, since its scripts cannot be compiled.
      val bad    = FullRange(ErgLit, reserves, nft = ErgoId.create("68" * 32), vault = litId,
        provision = ErgoId.create("69" * 32), provisionGuardHash = Some(Array.fill[Byte](32)(1)))
      val second = FullRange(ErgLit, reserves, nft = ErgoId.create("6a" * 32), vault = ErgoId.create("6b" * 32),
        provision = ErgoId.create("6c" * 32))
      val inputs = Seq(first.box(ctx), bad.box(ctx), second.box(ctx)).zipWithIndex.map { case (box, i) =>
        inputAt(box, ctx, i, "e1" * 32)
      }
      val badId = inputs(1).id.toString

      LD2Swaps.fullRange(inputs(1), v2(ctx)).isFailure shouldBe true
      Seq(inputs(0), inputs(2)).foreach(in => LD2Swaps.fullRange(in, v2(ctx)).get.fullRangeIds shouldBe defined)

      val page = inputs.map(toIndexed).toVector
      def scan(parse: NodeBox => Option[String]) =
        LD2ScanSupport.scanComplete[String]("full-range pool", p => Success(page.slice(p.offset, p.offset + p.limit)),
          () => true, 5.seconds.fromNow)(parse)

      // The scan's own parse: pool, then its identities.
      val parsed = scan(box => LD2Swaps.fullRange(box.toInputUTXO(ctx), v2(ctx)).toOption
        .flatMap(_.fullRangeIds).map(_.poolNft.toString)).get._1
      parsed should contain theSameElementsAs Seq(first.nft.toString, second.nft.toString)

      // A parse that throws on one box, as a late identity check did, skips that box alone.
      val kept = scan(box => if (box.boxId == badId) throw new IllegalArgumentException("Full-range pool identities must be distinct")
        else Some(box.boxId)).get._1
      kept should contain theSameElementsAs Seq(inputs(0).id.toString, inputs(2).id.toString)
    }
  }
}
