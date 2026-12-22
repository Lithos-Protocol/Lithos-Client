package transactions.batching.lithosdex

import lithosdex.v2.{LD2CandidateContext, LD2FeeAuctions, LD2RollupFees, LD2Scripts, LD2Settlement}
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.{MempoolOptions, NodeBox, Paging, SortDirection}
import org.ergoplatform.appkit.{Address, BlockchainContext, Parameters}
import stratum.CollateralData
import transactions.batching.Batcher
import transactions.batching.arb.{ArbPool, ArbPoolKind, ArbSwap}
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.{CandidateBudget, CandidateBundle, CapitalEntry, CapitalOrigin}
import work.lithos.mutations.{Contract, InputUTXO, TxBuilder, UTXO}

import scala.collection.JavaConverters._
import scala.concurrent.duration.Deadline
import scala.util.Try

/**
 * Reads bounded confirmed `LD2_RollupFeeBox` inputs and consolidates them inside a Lithos candidate
 * via Op 1 (`Merge`) so `CandidateTopUp` can sweep them cleanly into Holding. Also handles
 * in-candidate fee-auction resale through ErgoDEX/V1 ERG pools (for auctions too small for a V2
 * batch or tokens unlisted on V2) and floor-auction burning. Fee boxes hold ERG only: the rollup's
 * tokens leave each settlement batch in fee auctions.
 */
private[transactions] object LD2FeeCollection {
  final val Kind = "lithosdex-v2-fees"
  final val ResaleKind = "lithosdex-v2-auction-resale"
  final val SweepKind = "lithosdex-v2-auction-sweep"
  private val MaxSweptAuctions = 16
  private val MaxResoldPerTx = LD2ExternalOrders.MaxAuctionsPerBatch
  private val ScanPerDirection = 32
  private val MaxInputs = 16

  /** Counts page attempts, including a failed last read. The target is 32 eligible boxes per direction. */
  final case class ReadMetrics(direction: SortDirection, pages: Int, kept: Int, elapsedNanos: Long,
                               failed: Boolean, capped: Boolean) {
    def complete: Boolean = !failed && !capped
    def summary: String = {
      val status = if (failed) "failed" else if (capped) "capped" else "complete"
      s"${direction.value}=$status pages=$pages kept=$kept elapsedUs=${elapsedNanos / 1000L}"
    }
  }
  final case class ScanResult(items: Vector[InputUTXO], reads: Vector[ReadMetrics])

  /**
   * Read from both ends of the index so old fee boxes are collected under ongoing order flow, keeping
   * [[ScanPerDirection]] boxes `keep` accepts from each end. Anyone can make boxes under either script,
   * and some of them can never be spent, so the read passes over those rather than stopping at a
   * fixed window of them, up to the batcher's ceiling.
   */
  private def confirmed(api: NodeApi, ctx: BlockchainContext, guard: Contract,
                        keep: InputUTXO => Boolean, reads: Option[LD2CandidateReads],
                        recoverable: Boolean, rawFilter: NodeBox => Boolean): ScanResult = {
    val guardHex = guard.ergoTreeHex
    val kept = Vector.newBuilder[InputUTXO]
    val metrics = Vector(SortDirection.Asc, SortDirection.Desc).map { direction =>
      val started = System.nanoTime()
      var pages = 0
      var count = 0
      var offset = 0
      var exhausted = false
      val attempt = Try {
        val read = reads.map(r => if (recoverable) r.recoverable(guardHex, direction)
          else r.byTree(guardHex, direction)).getOrElse(
          utils.PagedScan.byTree(api, guardHex, direction, MempoolOptions(excludeMempoolSpent = true)))
        while (!exhausted && count < ScanPerDirection && offset < Batcher.MaxScannedPerTemplate) {
          pages += 1
          val page = read(Paging(offset, utils.PagedScan.PageSize)).get
          page.iterator.takeWhile(_ => count < ScanPerDirection).foreach { indexed =>
            val raw = indexed.box
            if (raw.creationHeight <= ctx.getHeight && rawFilter(raw)) {
              LD2ScanSupport.toInputWithContract(raw, guard, guardHex, raw.additionalRegisters.ordered, ctx)
                .filter(box => box.contract == guard && keep(box))
                .foreach { box => kept += box; count += 1 }
            }
          }
          exhausted = page.size < utils.PagedScan.PageSize
          offset += page.size
        }
      }
      val capped = attempt.isSuccess && !exhausted && count < ScanPerDirection
      ReadMetrics(direction, pages, count, System.nanoTime() - started, attempt.isFailure, capped)
    }
    val items = kept.result().groupBy(_.id).values.map(_.head).toVector
      .sortBy(box => (box.input.getCreationHeight, box.id.toString))
    ScanResult(items, metrics)
  }

  /** ERG-only rollup fee boxes: one holding a token can never be spent. */
  def confirmedFeeBoxes(api: NodeApi, ctx: BlockchainContext, scripts: LD2Scripts.Compiled,
                        reads: Option[LD2CandidateReads] = None): Vector[InputUTXO] =
    scanFeeBoxes(api, ctx, scripts, reads).items

  def scanFeeBoxes(api: NodeApi, ctx: BlockchainContext, scripts: LD2Scripts.Compiled,
                   reads: Option[LD2CandidateReads] = None): ScanResult =
    confirmed(api, ctx, scripts.rollupFeeBox, _.tokens.isEmpty, reads, recoverable = false, rawFilter = _.assets.isEmpty)

  /**
   * Fee auctions on one of the two schedules a settlement pins. Anyone can make an auction box with
   * other terms, which may never reach a price anyone pays; one on a pinned schedule reaches its floor
   * within 250 blocks and is swept.
   */
  def confirmedAuctions(api: NodeApi, ctx: BlockchainContext, scripts: LD2Scripts.Compiled,
                        reads: Option[LD2CandidateReads] = None): Vector[InputUTXO] =
    scanAuctions(api, ctx, scripts, reads).items

  def scanAuctions(api: NodeApi, ctx: BlockchainContext, scripts: LD2Scripts.Compiled,
                   reads: Option[LD2CandidateReads] = None): ScanResult =
    confirmed(api, ctx, scripts.feeAuction, box => LD2FeeAuctions.parse(box, scripts).toOption.exists { a =>
      val schedule = (a.terms(2), a.terms(3))
      schedule == ((LD2Settlement.FastHalvingBlocks, LD2Settlement.FastMaxHalvings)) ||
        schedule == ((LD2Settlement.SlowHalvingBlocks, LD2Settlement.SlowMaxHalvings))
    }, reads, recoverable = true, rawFilter = b => b.assets.size == 1 && b.additionalRegisters.ordered.nonEmpty)

  /**
   * Merge the unspent confirmed ERG-only fee boxes into one ERG-only successor so `CandidateTopUp`
   * sweeps them in a single slot. It spends only boxes this candidate made, so a lone confirmed box
   * goes through a merge of its own. Newly issued ERG-only fee boxes from this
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
    if (native.isEmpty || !deadline.hasTimeLeft()) None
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

  /**
   * Buy confirmed fee auctions past `startHeight` that were not taken by a V2 settlement batch and
   * resell their token in the same transaction through a tracked ErgoDEX or V1 ERG pool, using zero
   * wallet capital. Each transaction puts the pool at 0, the auctions at 1..k, the rollup fee box
   * payout at output 1, and any ERG profit >= `MinFee` at output 2 (`profitTo`); smaller nonnegative
   * profit folds directly into the rollup fee box payout.
   */
  def buildAuctionResales(parent: BlockchainContext,
                          wallet: NodeWallet,
                          genesis: CollateralData,
                          config: InputUTXO,
                          scripts: LD2Scripts.Compiled,
                          confirmedAuctions: Vector[InputUTXO],
                          resalePools: Vector[(ArbPool, NodeBox)],
                          profitTo: Contract,
                          basis: Seq[CandidateBundle],
                          slots: Int,
                          budget: CandidateBudget,
                          deadline: Deadline,
                          minProfit: Long = 0L): Option[CandidateBundle] = {
    if (slots <= 0 || confirmedAuctions.isEmpty || resalePools.isEmpty || !deadline.hasTimeLeft()) return None
    val height = parent.getHeight + 1
    var spent  = basis.iterator.flatMap(_.members.iterator).flatMap(_.inputIds).toSet + genesis.collateralId
    val eligiblePools = resalePools.filter { case (pool, box) =>
      !spent(box.boxId) && pool.x.isErg &&
        (pool.kind == ArbPoolKind.ErgoDexNative || pool.kind == ArbPoolKind.LithosDexNative)
    }
    if (eligiblePools.isEmpty) return None

    val auctionsByToken = confirmedAuctions.iterator
      .filterNot(box => spent(box.id.toString))
      .flatMap(box => LD2FeeAuctions.parse(box, scripts).toOption)
      .flatMap(a => a.priceAt(height).map(p => (a, p)))
      .toVector
      .groupBy(_._1.token.id.toString.toLowerCase)

    val upcoming = LD2CandidateContext.upcoming(parent, Address.create(genesis.lenderAddress).getPublicKeyGE)
    var remaining = budget
    var members   = Vector.empty[CandidateTx]
    var capital   = Vector.empty[CapitalEntry]

    auctionsByToken.toVector.sortBy(_._1).foreach { case (tokenHex, group) =>
      if (members.size < slots && deadline.hasTimeLeft()) {
        val sorted = group.filterNot { case (a, _) => spent(a.input.id.toString) }
          .sortBy { case (a, price) => (price.toDouble / math.max(1L, a.token.amount).toDouble, a.input.id.toString) }
          .take(MaxResoldPerTx)
        val matchingPools = eligiblePools.filter { case (p, b) =>
          !spent(b.boxId) && p.y.tokenId.exists(_.equalsIgnoreCase(tokenHex))
        }
        val bestOption = matchingPools.flatMap { case (pool, poolBox) =>
          var acc = Vector.empty[LD2FeeAuctions.Auction]
          var totalTok = 0L
          var totalPrice = 0L
          var best: Option[(ArbPool, NodeBox, ArbSwap, Vector[LD2FeeAuctions.Auction], Long)] = None
          sorted.foreach { case (a, price) =>
            for {
              pl <- Some(price).filter(_.isValidLong).map(_.toLong)
              nt <- Try(Math.addExact(totalTok, a.token.amount)).toOption
              np <- Try(Math.addExact(totalPrice, pl)).toOption
            } {
              acc :+= a
              totalTok = nt
              totalPrice = np
              pool.swap(totalTok, xIn = false).foreach { swap =>
                val profit = swap.amountOut - totalPrice
                if (profit >= minProfit && best.forall(_._5 < profit))
                  best = Some((pool, poolBox, swap, acc, profit))
              }
            }
          }
          best
        }.sortBy { case (p, _, _, _, profit) => (-profit, p.nft) }.headOption

        bestOption.foreach { case (pool, poolBox, swap, selected, profit) =>
          Try {
            val poolIn = poolBox.toInputUTXO(upcoming)
            require(poolIn.id.toString == poolBox.boxId, s"Resale pool box ${poolBox.boxId} did not read back")
            val auctionIns = LD2FeeAuctions.buyInputs(selected, payoutIdx = 1, firstInputIdx = 1)
            val poolOut    = pool.successor(poolIn, swap.after).setCreationHeight(height)
            val basePayout = LD2FeeAuctions.payout(scripts, selected, height).setCreationHeight(height)
            val (payoutOut, profitOutOpt) =
              if (profit >= Parameters.MinFee) (basePayout, Some(UTXO(profitTo, profit).setCreationHeight(height)))
              else (basePayout.copy(value = Math.addExact(basePayout.value, profit)), None)
            val outs = Seq(poolOut, payoutOut) ++ profitOutOpt.toSeq
            val unsigned = TxBuilder(upcoming)
              .setInputs((pool.input(poolIn) +: auctionIns): _*)
              .setOutputs(outs: _*)
              .buildTx(0L, wallet.p2pk)
            val signed = Batcher.withNodeMinimums(upcoming, wallet.sign(unsigned))
            val member = CandidateTx.signed(signed, ResaleKind)
            require(deadline.hasTimeLeft() && member.sizeBytes <= remaining.maxBytes && member.cost <= remaining.maxCost,
              "Resale transaction exceeds remaining candidate budget")
            val feeEntries = CapitalOrigin.rollupFees(signed, scripts.rollupFeeBox, config)
            val profitEntry = profitOutOpt.map { _ =>
              CapitalEntry(CapitalOrigin.Arbitrage, InputUTXO(signed.getOutputsToSpend.get(2)), member.id)
            }
            (member, feeEntries ++ profitEntry.toSeq)
          }.toOption.foreach { case (member, caps) =>
            members :+= member
            capital ++= caps
            spent ++= member.inputIds
            remaining = remaining.less(member.sizeBytes.toLong, member.cost)
          }
        }
      }
    }

    if (members.isEmpty) None else Some(CandidateBundle(members, Seq.empty, capital))
  }

  /**
   * Buy fee auctions at their floor inside a Lithos candidate, at no fee, burning what they hold:
   * every nanoERG the auctions hold returns to the rollup in one fee box `CandidateTopUp` settles.
   * At the floor no one bought the token through every halving. LIT auctions are left to buyers.
   */
  def buildFloorSweep(parent: BlockchainContext,
                      wallet: NodeWallet,
                      genesis: CollateralData,
                      config: InputUTXO,
                      scripts: LD2Scripts.Compiled,
                      confirmedAuctions: Vector[InputUTXO],
                      basis: Seq[CandidateBundle],
                      budget: CandidateBudget,
                      deadline: Deadline): Option[CandidateBundle] = {
    val height = parent.getHeight + 1
    val spent  = basis.iterator.flatMap(_.members.iterator).flatMap(_.inputIds).toSet + genesis.collateralId
    val atFloor = confirmedAuctions.iterator
      .filterNot(box => spent(box.id.toString))
      .flatMap(box => LD2FeeAuctions.parse(box, scripts).toOption)
      .filter(auction => auction.atFloor(height) && auction.token.id != scripts.protocol.litId)
      .take(MaxSweptAuctions).toVector
    if (atFloor.isEmpty || !deadline.hasTimeLeft()) None
    else Try {
      val upcoming = LD2CandidateContext.upcoming(parent, Address.create(genesis.lenderAddress).getPublicKeyGE)
      val unsigned = TxBuilder(upcoming)
        .setInputs(LD2FeeAuctions.buyInputs(atFloor, payoutIdx = 0): _*)
        .setOutputs(LD2FeeAuctions.payout(scripts, atFloor, height).setCreationHeight(height))
        .buildTx(0L, wallet.p2pk, LD2FeeAuctions.mergeTokens(atFloor.map(_.token)))
      val signed = Batcher.withNodeMinimums(upcoming, wallet.sign(unsigned))
      val member = CandidateTx.signed(signed, SweepKind)
      CandidateBundle(Vector(member), Seq.empty, CapitalOrigin.rollupFees(signed, scripts.rollupFeeBox, config))
    }.toOption.filter { bundle =>
      val member = bundle.members.head
      deadline.hasTimeLeft() && member.sizeBytes <= budget.maxBytes && member.cost <= budget.maxCost
    }
  }
}
