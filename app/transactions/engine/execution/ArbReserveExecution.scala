package transactions.engine.execution

import akka.actor.ActorRef
import akka.pattern.ask
import akka.util.Timeout
import configs.NodeContext
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.MempoolOptions
import org.ergoplatform.appkit.{BlockchainContext, NetworkType, UnsignedTransaction}
import transactions.batching.arb.ArbStake
import transactions.engine.EngineBroadcast
import transactions.engine.wallet.{EngineFunding, EngineWalletMessages, EngineWalletState}
import work.lithos.mutations.{Contract, Eip27Adjustment, InputUTXO, MainnetEip27Constants, Token, TxBuilder, UTXO}

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

object ArbReserveExecution {

  /**
   * What one reserve attempt concluded. `walletValue` is the wallet's spendable nanoERG when it was read, and
   * `stake` the box size the attempt aimed for.
   */
  final case class Status(outcome: String, walletValue: Long, stake: Long, txId: Option[String] = None)

  /** The confirmed boxes at the arb address hold enough of the stake, so nothing is sent until the next check. */
  final val OutcomeHeld = "held"
  /** Sending would leave the wallet's spendable ERG under the stake. */
  final val OutcomeShort = "short"
  /** A box that could serve as stake or top-up is in the mempool on its way there, so nothing is sent yet. */
  final val OutcomePending = "pending"
  /** A reclaim paused arb, so none is sent until arb is resumed or the client restarts. */
  final val OutcomePaused = "paused"
  /** The arb address holds no stake, and this attempt may only top one up. */
  final val OutcomeEmpty = "empty"

  /**
   * A stake below this share of `stakeNanoErg` is topped back up to it. Each of this miner's blocks with a V2
   * settlement takes the chain's producer input from the stake, so the stake shrinks a little at a time; the
   * slack keeps one top-up, and its fee, for many such blocks.
   */
  final val RefillBelowBps: Long = 9000L

  /** What a reclaim sent: `boxes` holding `nanoErgs` back to the first address, with `left` boxes still there. */
  final case class Reclaimed(txId: String, boxes: Int, nanoErgs: Long, outcome: String, reason: Option[String],
                             left: Int)

  /** Fee on the reserve and on the reclaim. */
  final val Fee: Long = EngineWalletState.MaintenanceFee

  /** How much of the wallet must stay outside the stake: as much again as the stake itself. */
  final val ReserveMultiple: Int = 2

  /** ERG selected beyond the stake and fee, so the reserve's change always clears a box's minimum. */
  final val ChangeFloor: Long = 10L * UTXO.MIN_CHANGE

  final val RequestTimeout: FiniteDuration = 40.seconds

  /** The reserve: `inputs` to one box of exactly `stake` at `stakeTo`, the fee, and the change to the first address. */
  def reserveTx(ctx: BlockchainContext, wallet: NodeWallet, inputs: Seq[InputUTXO], stakeTo: Contract, stake: Long,
                fee: Long): UnsignedTransaction = {
    val total = inputs.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
    require(stake > 0L && total - stake - fee >= UTXO.MIN_CHANGE,
      s"an arb reserve of $stake nanoERG needs inputs covering it, the fee and a change box, got $total")
    TxBuilder(ctx).setInputs(inputs: _*).setOutputs(UTXO(stakeTo, stake)).buildTx(fee, wallet.p2pk)
  }

  /**
   * The reclaim: every one of `inputs`, tokens included, to one box at the first address, less the fee. On mainnet
   * re-emission tokens are left out of that box and their nanoERG withheld, since the builder burns them and
   * pays that amount to the re-emission contract.
   */
  def reclaimTx(ctx: BlockchainContext, wallet: NodeWallet, inputs: Seq[InputUTXO], fee: Long,
                network: NetworkType): UnsignedTransaction = {
    val gross = inputs.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
    val obligation = Eip27Adjustment.obligation(inputs, network)
    val payout = Math.subtractExact(Math.subtractExact(gross, obligation), fee)
    require(inputs.nonEmpty && payout >= UTXO.MIN_CHANGE, s"$gross nanoERG at the arb address cannot pay the $fee fee")
    val tokens = inputs.flatMap(_.tokens)
      .filterNot(token => obligation > 0L && token.id.toString == MainnetEip27Constants.TokenId)
      .groupBy(_.id).toSeq.map { case (id, held) =>
        Token(id, held.foldLeft(0L)((sum, token) => Math.addExact(sum, token.amount)))
      }
    TxBuilder(ctx).setInputs(inputs: _*)
      .setOutputs(UTXO(wallet.contract, payout, tokens), UTXO.feeBox(fee))
      .buildTx(0, wallet.p2pk)
  }
}

/**
 * Moves the arb stake between the wallet and the arb address. The reserve sends one box of the stake's size
 * there, funded by an ordinary wallet selection, when the address holds none, and tops a stake that has fallen
 * under [[ArbReserveExecution.RefillBelowBps]] of its size back up with a second box, which the next block of
 * this miner's to spend the stake folds into it. The reclaim sends everything at the address back to the first
 * address. All of it keeps the ERG under this wallet's own key: only the fees leave.
 */
private[engine] class ArbReserveExecution(node: NodeContext, api: NodeApi, owner: ActorRef, stakes: ArbStake,
                          limits: configs.WalletConfig = configs.WalletConfig.Default,
                          requestTimeout: FiniteDuration = ArbReserveExecution.RequestTimeout)
                         (implicit ec: ExecutionContext) {
  import ArbReserveExecution._

  private val logger: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger("ArbReserveExecution")
  private implicit val timeout: Timeout = Timeout(requestTimeout)

  /**
   * Keeps the stake at the arb address. With no usable box there it sends a whole stake, when `create` allows;
   * with boxes there holding under [[RefillBelowBps]] of the stake between them it sends the shortfall. Either
   * way nothing is sent while a box is on its way there, after a reclaim, or when the wallet would keep less than
   * a stake's worth. The boxes found are noted so the next stake check folds them in. A failed read throws, so
   * nothing is sent on a guess.
   */
  def execute(alive: () => Boolean, create: Boolean = true): Status = {
    val stake = stakes.target
    require(stake > 0L, "arb is not active")
    if (stakes.paused) Status(OutcomePaused, 0L, stake)
    else {
      val known = stakes.known().get
      val atAddress = stakes.boxes().get
      val there = (known.toVector ++ atAddress.filter(ArbStake.usable(_, stakes.tree)))
        .groupBy(_.boxId).values.map(_.head).toVector
      // Swept producer change too, which is under a stake's size: the next split folds all of it in
      stakes.noteExtras(there ++ atAddress)
      val held = there.foldLeft(BigInt(0))((sum, box) => sum + box.value)
      val refill = there.nonEmpty
      if (refill && held * 10000 >= BigInt(stake) * RefillBelowBps) Status(OutcomeHeld, 0L, stake)
      else if (!refill && !create) Status(OutcomeEmpty, 0L, stake)
      else {
        // A top-up is never under a stake's minimum, so the stake check takes it rather than passing it as dust
        val amount = if (refill) (BigInt(stake) - held).max(BigInt(ArbStake.MinStakeNanoErg)).toLong else stake
        // Only a box that could serve as stake or top-up is on its way; dust sent there is not
        val confirmed = (there ++ atAddress).map(_.boxId).toSet
        val incoming = stakes.boxes(MempoolOptions.WithMempool).get
          .exists(box => ArbStake.usable(box, stakes.tree) && !confirmed.contains(box.boxId))
        if (incoming) Status(OutcomePending, 0L, amount)
        else {
          val spendable = Await.result((owner ? EngineWalletMessages.GetSpendableBalance)
            .mapTo[EngineWalletMessages.SpendableBalance], requestTimeout).nanoErgs
          // The wallet keeps a stake's worth outside the arb address: twice the stake for a whole one
          if (BigInt(spendable) < BigInt(amount) + BigInt(stake) * (ReserveMultiple - 1))
            Status(OutcomeShort, spendable, amount)
          else send(alive, amount, spendable, if (refill) "arb-refill" else "arb-reserve")
        }
      }
    }
  }

  /** One box of `amount` from the wallet to the arb address, noted for the next stake check once it is accepted. */
  private def send(alive: () => Boolean, amount: Long, spendable: Long, operation: String): Status = {
    require(alive(), "arb reserve attempt expired")
    val wallet = node.getNodeWallet
    val allocation = EngineFunding(owner, limits.reservationTimeoutMs.milliseconds, ec)
      .reserve(Math.addExact(Math.addExact(amount, Fee), ChangeFloor), Seq.empty)
    // Released however the send ends; a broadcast input stays owned until reconciliation resolves it
    try node.getClient.execute { ctx =>
      val unsigned = reserveTx(ctx, wallet, allocation.inputs, stakes.contract, amount, Fee)
      require(alive() && !stakes.paused, "arb reserve attempt expired")
      val signed = wallet.sign(unsigned)
      val result = new EngineBroadcast(owner, api, requestTimeout).send(signed, Seq(allocation), operation, alive)
      if (result.outcome == EngineBroadcast.Accepted)
        stakes.noteExtra(InputUTXO(signed.getOutputsToSpend.get(0)).id.toString)
      logger.info(s"Sent transaction ${result.txId} moving $amount nanoERG from ${allocation.inputs.size} wallet " +
        s"box(es) to the arb address ${stakes.address} ($operation): ${result.outcome}")
      Status(result.outcome, spendable, amount, Some(result.txId))
    } finally allocation.release()
  }

  /**
   * Pauses arb until it is resumed and sends the confirmed boxes at the arb address, largest first up
   * to `wallet.max-inputs`, back to the first address. None when the address holds nothing confirmed, which
   * leaves arb running. A block of this miner's found meanwhile can spend the stake first; the node then refuses
   * this transaction, and the stake's successor is still at the address for another reclaim.
   */
  def reclaim(alive: () => Boolean): Option[Reclaimed] = {
    val wasPaused = stakes.paused
    stakes.pause()
    val wallet = node.getNodeWallet
    val sent = try node.getClient.execute { ctx =>
      val there = stakes.boxes().get.sortBy(-_.value)
      val taken = there.take(math.min(limits.maxInputs, EngineBroadcast.MaxSignedInputs))
      if (taken.isEmpty) None
      else {
        val inputs = taken.map(_.toInputUTXO(ctx))
        require(inputs.map(_.id.toString) == taken.map(_.boxId) &&
          inputs.forall(_.contract.ergoTreeHex == stakes.tree), "a box at the arb address did not read back as itself")
        val unsigned = reclaimTx(ctx, wallet, inputs, Fee, node.getNetwork)
        require(alive(), "arb reclaim expired")
        val result = new EngineBroadcast(owner, api, requestTimeout)
          .send(wallet.sign(unsigned), Seq.empty, "arb-reclaim", alive)
        val value = inputs.foldLeft(0L)((sum, box) => Math.addExact(sum, box.value))
        logger.info(s"Sent transaction ${result.txId} returning ${inputs.size} box(es) holding $value nanoERG from " +
          s"the arb address ${stakes.address} to the wallet: ${result.outcome}. Arb is off until it is resumed or " +
          "this client restarts")
        Some(Reclaimed(result.txId, inputs.size, value, result.outcome, result.reason, there.size - taken.size))
      }
    } catch {
      // Nothing was sent, so a stake that was running keeps running
      case scala.util.control.NonFatal(ex) =>
        if (!wasPaused) stakes.resume()
        throw ex
    }
    if (sent.isEmpty && !wasPaused) stakes.resume()
    sent
  }
}
