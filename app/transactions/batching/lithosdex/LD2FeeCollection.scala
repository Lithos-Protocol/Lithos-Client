package transactions.batching.lithosdex

import com.google.gson.JsonParser
import lithosdex.LDLiquidityPool
import lithosdex.v2.{LD2Arbitrage, LD2CandidateContext, LD2RollupFees, LD2Routes, LD2Swaps}
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.{MempoolOptions, Paging, SortDirection}
import node.rest.NodeCodecs
import org.ergoplatform.appkit.{Address, BlockchainContext}
import org.ergoplatform.sdk.ErgoId
import stratum.CollateralData
import transactions.batching.Batcher
import transactions.candidate.BlockTxMessages.{CandidateTx, ChainFromPackage}
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO}

import scala.concurrent.duration.Deadline
import scala.util.Try

/** Prepares bounded confirmed fee inputs and converts or consolidates them inside a Lithos candidate. */
private[lithosdex] object LD2FeeCollection {
  final val Kind = "lithosdex-v2-fees"
  private val ScanPerDirection = 32
  private val MaxInputs = 16

  /** Read from both ends of the index so old receipts can be collected under ongoing order flow. */
  def confirmed(api: NodeApi, ctx: BlockchainContext, guard: Contract, tokenY: ErgoId): Vector[InputUTXO] =
    Vector(SortDirection.Asc, SortDirection.Desc).flatMap { direction =>
      Try(api.unspentBoxesByErgoTree(guard.ergoTreeHex, Paging(0, ScanPerDirection), direction,
        MempoolOptions(excludeMempoolSpent = true)).get).toOption.toVector.flatten.take(ScanPerDirection)
        .flatMap { indexed =>
          Try(indexed.box.toInputUTXO(ctx)).toOption.filter(box => box.id.toString == indexed.boxId &&
            box.contract == guard && box.input.getCreationHeight <= ctx.getHeight &&
            box.tokens.size <= 1 && box.tokens.forall(_.id == tokenY))
        }
    }.groupBy(_.id).values.map(_.head).toVector
      .sortBy(box => (box.input.getCreationHeight, box.id.toString))

  /**
   * Prefer a profitable LIT conversion. A pure ERG merge lets old receipts join the usual top-up
   * even when this block has no V2 fills. Newly issued ERG-only receipts already reach it directly.
   */
  def build(parent: BlockchainContext,
            wallet: NodeWallet,
            genesis: CollateralData,
            config: InputUTXO,
            guard: Contract,
            tokenY: ErgoId,
            confirmedFees: Vector[InputUTXO],
            legacy: Option[InputUTXO],
            positions: Vector[LD2Swaps.Pool],
            basis: Seq[CandidateBundle],
            budget: CandidateBudget,
            minimumNanoErg: Long,
            deadline: Deadline): Option[CandidateBundle] = {
    val members = basis.flatMap(_.members)
    val spent = members.iterator.flatMap(_.inputIds).toSet + genesis.collateralId
    val issued = basis.iterator.flatMap(_.capital).filter(entry =>
      entry.rollupConfig.nonEmpty && entry.box.contract == guard && entry.tokens.exists(_.id == tokenY))
      .map(entry => entry.box -> Some(entry.parentTxId)).toVector
    val native = confirmedFees.filter(box => box.tokens.isEmpty && !spent(box.id.toString)).take(MaxInputs)
    val tokens = (issued ++ confirmedFees.filter(_.tokens.nonEmpty).map(_ -> None))
      .filterNot(entry => spent(entry._1.id.toString)).groupBy(_._1.id).values.map(_.head)
      .toVector.sortBy(entry => (entry._1.input.getCreationHeight, entry._1.id.toString)).take(MaxInputs)
    if ((native.isEmpty && tokens.isEmpty) || !deadline.hasTimeLeft()) None
    else for {
      beacon <- genesis.beaconOutput
      holding <- genesis.holdingOutput
      work <- {
        val upcoming = LD2CandidateContext.upcoming(parent, Address.create(genesis.lenderAddress).getPublicKeyGE)
        val data = Seq(beacon, config, holding)
        val total = tokens.foldLeft(BigInt(0)) { case (sum, (box, _)) => sum + box.tokens.head.amount }
        val converted = if (total > 0 && total.isValidLong) {
          val v1 = legacy.flatMap(venue => latest(venue, members, upcoming))
          val v2 = positions.flatMap { pool =>
            if (!spent(pool.input.id.toString)) Some(pool -> Option.empty[String])
            else latest(pool.input, members, upcoming).flatMap { case (box, parent) => pool.follow(box).toOption.map(_ -> parent) }
          }.filter { case (pool, _) => pool.publicReadyAt(upcoming.getHeight) }
          val usable = v2.map(_._1)
          val creators = (v1 ++ v2.map { case (pool, parent) => pool.input -> parent })
            .collect { case (box, Some(txId)) => box.id -> txId }.toMap
          val routes = pricedRoutes(v1.map(_._1), usable, total.toLong, upcoming.getHeight, deadline)
          routes.iterator.takeWhile(_ => deadline.hasTimeLeft()).flatMap { legs =>
            if (legs.map(plan => BigInt(plan.outputAmount)).sum < math.max(1L, minimumNanoErg)) None
            else {
              val parents = tokens.flatMap(_._2) ++ legs.flatMap(leg => creators.get(leg.input.id))
              val feeInputs = tokens.map(_._1) ++ native.take(MaxInputs - tokens.size)
              sign(upcoming, wallet, feeInputs, legs, data, parents, guard, config, budget, deadline)
            }
          }.take(1).toVector.headOption
        } else None
        converted.orElse {
          if (native.isEmpty || !deadline.hasTimeLeft()) None
          else sign(upcoming, wallet, native, Vector.empty, data, Vector.empty, guard, config, budget, deadline)
        }
      }
    } yield work
  }

  /** Follow a pool's same-script successors through the candidate, with the transaction that creates the last one. */
  private def latest(initial: InputUTXO, members: Seq[CandidateTx], ctx: BlockchainContext)
  : Option[(InputUTXO, Option[String])] = {
    val identity = initial.tokens.head
    members.foldLeft(Option(initial -> Option.empty[String])) { (current, tx) =>
      current.flatMap { case (pool, parent) =>
        if (!tx.inputIds(pool.id.toString)) Some(pool -> parent)
        else Try {
          val body = NodeCodecs.transaction(new JsonParser().parse(tx.json).getAsJsonObject)
          val successor = body.outputs.find(_.assets.headOption.exists(asset =>
            asset.tokenId == identity.id.toString && asset.amount == identity.amount)).get.toInputUTXO(ctx)
          require(successor.contract == initial.contract, "Candidate did not recreate the pool")
          successor -> Some(tx.id)
        }.toOption
      }
    }
  }

  /** Compare single venues with bounded mixed splits using the existing V2 allocator and V1 quote. */
  private def pricedRoutes(legacy: Option[InputUTXO],
                           positions: Vector[LD2Swaps.Pool],
                           amount: Long,
                           height: Int,
                           deadline: Deadline): Vector[Vector[LD2Swaps.Plan]] = {
    val ranked = positions.sortBy(pool => (-pool.quote(amount, xIn = false).fold(0L)(_.amountOut),
      pool.input.id.toString))
    val splits = if (legacy.isEmpty) Vector(0L) else
      (Vector(0L, amount) ++ (1L to 3L).map(step => (BigInt(amount) * step / 4L).toLong)).distinct
    splits.iterator.takeWhile(_ => deadline.hasTimeLeft()).flatMap { toLegacy =>
      val legacyLeg = if (toLegacy == 0L) Some(Vector.empty)
        else legacy.flatMap(box => Try(Vector(LD2Arbitrage.legacySwap(box, toLegacy, ergIn = false))).toOption)
      legacyLeg.flatMap { prefix =>
        val remaining = amount - toLegacy
        if (remaining == 0L) Some(prefix)
        else LD2Routes.select(ranked.take(LD2Routes.MaxPools - prefix.size), remaining, xIn = false)
          .flatMap { legs =>
            Try(prefix ++ legs.zipWithIndex.map { case (leg, index) =>
              leg.pool.publicSwap(height, leg.in, xIn = false, leg.out, prefix.size + index).get
            }).toOption
          }
      }
    }.filter(_.nonEmpty).toVector.sortBy(route => (-route.map(plan => BigInt(plan.outputAmount)).sum, route.size))
  }

  private def sign(ctx: BlockchainContext,
                   wallet: NodeWallet,
                   inputs: Vector[InputUTXO],
                   legs: Vector[LD2Swaps.Plan],
                   data: Seq[InputUTXO],
                   parents: Seq[String],
                   guard: Contract,
                   config: InputUTXO,
                   limits: CandidateBudget,
                   deadline: Deadline): Option[CandidateBundle] = Try {
    val tx = LD2RollupFees.convert(ctx, inputs, legs.map(leg => leg.input -> leg.successor), data, wallet.p2pk)
    val signed = Batcher.withNodeMinimums(ctx, wallet.sign(tx))
    val member = CandidateTx.signed(signed, Kind)
    CandidateBundle(Vector(member), parents.distinct.map(ChainFromPackage), CapitalOrigin.rollupFees(signed, guard, config))
  }.toOption.filter { bundle =>
    val member = bundle.members.head
    deadline.hasTimeLeft() && member.sizeBytes <= limits.maxBytes && member.cost <= limits.maxCost
  }
}
