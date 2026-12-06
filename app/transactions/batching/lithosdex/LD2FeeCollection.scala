package transactions.batching.lithosdex

import lithosdex.v2.{LD2CandidateContext, LD2RollupFees}
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.{MempoolOptions, Paging, SortDirection}
import org.ergoplatform.appkit.{Address, BlockchainContext}
import stratum.CollateralData
import transactions.batching.Batcher
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO}

import scala.concurrent.duration.Deadline
import scala.util.Try

/**
 * Reads bounded confirmed `LD2_RollupFeeBox` inputs and consolidates ERG-only fee boxes inside a
 * Lithos candidate via Op 1 (`Merge`) so `CandidateTopUp` can sweep them cleanly into Holding.
 *
 * Token-bearing fee boxes are released and sold inside settlement batches (Op 2 `Release`) by
 * [[LD2ArbSource]] rather than converted separately.
 */
private[lithosdex] object LD2FeeCollection {
  final val Kind = "lithosdex-v2-fees"
  private val ScanPerDirection = 32
  private val MaxInputs = 16

  /** Read from both ends of the index so old fee boxes are collected under ongoing order flow. */
  def confirmed(api: NodeApi, ctx: BlockchainContext, guard: Contract): Vector[InputUTXO] =
    Vector(SortDirection.Asc, SortDirection.Desc).flatMap { direction =>
      Try(api.unspentBoxesByErgoTree(guard.ergoTreeHex, Paging(0, ScanPerDirection), direction,
        MempoolOptions(excludeMempoolSpent = true)).get).toOption.toVector.flatten.take(ScanPerDirection)
        .flatMap { indexed =>
          Try(indexed.box.toInputUTXO(ctx)).toOption.filter(box =>
            box.id.toString == indexed.boxId &&
            box.contract == guard &&
            box.input.getCreationHeight <= ctx.getHeight
          )
        }
    }.groupBy(_.id).values.map(_.head).toVector
      .sortBy(box => (box.input.getCreationHeight, box.id.toString))

  /**
   * Merge two or more unspent confirmed ERG-only fee boxes into one ERG-only successor so
   * `CandidateTopUp` sweeps them in a single slot. Newly issued ERG-only fee boxes from this
   * block's settlement batches already flow directly into `CandidateTopUp` via `CapitalOrigin`.
   */
  def buildMerge(parent: BlockchainContext,
                 wallet: NodeWallet,
                 genesis: CollateralData,
                 config: InputUTXO,
                 guard: Contract,
                 confirmedFees: Vector[InputUTXO],
                 basis: Seq[CandidateBundle],
                 budget: CandidateBudget,
                 deadline: Deadline): Option[CandidateBundle] = {
    val members = basis.flatMap(_.members)
    val spent   = members.iterator.flatMap(_.inputIds).toSet + genesis.collateralId
    val native  = confirmedFees.filter(box => box.tokens.isEmpty && !spent(box.id.toString)).take(MaxInputs)
    if (native.size < 2 || !deadline.hasTimeLeft()) None
    else for {
      beacon  <- genesis.beaconOutput
      holding <- genesis.holdingOutput
      bundle  <- Try {
        val upcoming = LD2CandidateContext.upcoming(parent, Address.create(genesis.lenderAddress).getPublicKeyGE)
        val unsigned = LD2RollupFees.merge(upcoming, native, beacon, config, holding, wallet.p2pk)
        val signed   = Batcher.withNodeMinimums(upcoming, wallet.sign(unsigned))
        val member   = CandidateTx.signed(signed, Kind)
        CandidateBundle(Vector(member), Seq.empty, CapitalOrigin.rollupFees(signed, guard, config))
      }.toOption.filter { bundle =>
        val member = bundle.members.head
        deadline.hasTimeLeft() && member.sizeBytes <= budget.maxBytes && member.cost <= budget.maxCost
      }
    } yield bundle
  }
}
