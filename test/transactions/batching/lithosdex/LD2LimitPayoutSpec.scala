package transactions.batching.lithosdex

import contracts.specs.lithosdex.LD2SettlementSpecBase
import contracts.specs.lithosdex.LD2SettlementSpecBase._
import lithosdex.v2.LD2Settlement.Params
import lithosdex.v2.LD2Streams
import org.ergoplatform.appkit.{BlockchainContext, Parameters}
import org.ergoplatform.sdk.ErgoId
import org.scalatest.matchers.should.Matchers
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.Token

/** The payout check that decides whether the settlement source offers a limit order at all. */
class LD2LimitPayoutSpec extends AnyPropSpec with LD2SettlementSpecBase with Matchers {

  private val erg = Parameters.OneErg

  private def limitSelling(ctx: BlockchainContext, token: ErgoId, feeErg: Long, feeLit: Long): LD2Streams.LimitOrder = {
    val trader = proverWith(ctx, otherSecret)
    val terms = LD2Streams.LimitTerms(Some(token), None, 100L * erg, 40L * erg, 100L * erg, 10L * erg, 1000L, feeErg, feeLit,
      ctx.getHeight, 1, ctx.getHeight + 500, Vector(poolNft))
    LD2Streams.parseLimit(inputAt(LD2Streams.fundLimit(v2(ctx), contractOf(trader), trader.getAddress.getSigmaBoolean, terms),
      ctx, 0, "c1" * 32), v2(ctx)).get
  }

  property("A limit selling LIT or another token fits its payout, set to sell all it has left") {
    withCtx { ctx =>
      for (token <- Seq(litId, tokenA); (feeErg, feeLit) <- Seq((Params().minLithosFeeErg, 0L), (Params().minLitTierErg, erg))) {
        withClue(s"$token paying $feeErg nanoERG and $feeLit raw LIT: ") {
          val order = limitSelling(ctx, token, feeErg, feeLit)
          order.lastFill shouldBe true
          LD2ArbSource.settledPayoutFits(ctx, order, why => fail(why)) shouldBe true
        }
      }
    }
  }

  property("A payout check that throws refuses the order and says why") {
    withCtx { ctx =>
      val order = limitSelling(ctx, litId, Params().minLithosFeeErg, 0L)
      // Holds less LIT than it is set to sell
      val short = order.copy(input = inputAt(order.input.toUTXO.copy(tokens = Seq(Token(litId, 1L)), value = 1L), ctx, 0, "c2" * 32))
      var heard = Vector.empty[String]
      LD2ArbSource.settledPayoutFits(ctx, short, why => heard :+= why) shouldBe false
      heard should have size 1
    }
  }
}
