package stats

import arbitrage.contracts.ArbStakeContract
import configs.VerifiedRegistry
import forwards.DFHelpers
import forwards.contracts.DFContracts
import node.model.{NodeAsset, NodeBox, NodeRegisters}
import org.bouncycastle.util.encoders.Hex
import ergodexcl.ErgoDexClContracts
import org.ergoplatform.appkit.{ErgoType, ErgoValue, NetworkType}
import sigmausd.SigmaUsdContracts
import scorex.crypto.hash.Blake2b256
import state.messages.{BlockInfo, BlockTx, TxOutput}
import sigmafi.zc.{ZcContracts, ZcExpression}
import transactions.batching.ergodex.{ErgoDexContracts, ErgoDexExecution, ErgoDexOrder, ErgoDexPool, MachinaOrder}
import transactions.batching.forwards.DFBoxes
import transactions.batching.lithosdex.{DexContracts, LD2PublicPools, LDDeployments, LDT2TOrder, LithosDexOrder}
import transactions.batching.mew.MewContracts
import transactions.batching.sigmafi.zc._
import work.lithos.mutations.Contract

import scala.collection.concurrent.TrieMap
import scala.util.Try

/** Recognizes the executed pool/order/output layout. Carried executor boxes are never counted again. */
private[stats] object BatchingStatistics {
  def poolProtocol(input: TxOutput, network: NetworkType): Option[String] = {
    if (input.ergoTree == ErgoDexContracts.NativePoolErgoTree || input.ergoTree == ErgoDexContracts.TokenPoolErgoTree)
      Some("ergodex")
    else if (lithosDexPool(input, network) || lithosDexT2TPool(input)) Some("lithosdex")
    else None
  }

  private def publicPoolTrees(network: NetworkType): Set[String] = LD2PublicPools.trees(network)

  /** The pool contract's template as hex, which every LithosDex deployment's pool tree ends with. */
  private val poolTemplates = TrieMap.empty[NetworkType, String]

  /** The token/token pool's template as hex. Every token/token deployment shares it, whatever its ids. */
  private lazy val t2tPoolTemplate: String = {
    val any = DexContracts(NetworkType.MAINNET).poolNFT
    Hex.toHexString(lithosdex.contracts.LDT2TContracts(any, any, any).liquidityPool.ergoTree.template)
  }

  /**
   * Any LithosDex deployment's pool, ERG:LIT included: a box whose contracts, built from its own ids,
   * reproduce its tree. The template suffix is checked first, so most boxes cost no build at all.
   */
  private def lithosDexPool(box: TxOutput, network: NetworkType): Boolean =
    box.ergoTree.endsWith(poolTemplates.getOrElseUpdate(network,
      Hex.toHexString(DexContracts(network).liquidityPool.ergoTree.template))) &&
      LDDeployments.verify(network, box.ergoTree, assetsOf(box)).isDefined

  /** Any token/token LithosDex deployment's pool, by the same test. */
  private def lithosDexT2TPool(box: TxOutput): Boolean =
    box.ergoTree.endsWith(t2tPoolTemplate) && LDDeployments.verifyT2T(box.ergoTree, assetsOf(box)).isDefined

  /** The network's forwards deployment, or None while it has no accumulator. Built once per network. */
  private val forwardsDeployments = TrieMap.empty[NetworkType, Option[DFContracts]]

  private def forwardsDeployment(network: NetworkType): Option[DFContracts] =
    forwardsDeployments.getOrElseUpdate(network,
      DFHelpers.getAccNFT(network).flatMap(nft => Try(DFContracts(nft, DFHelpers.getLitId(network))).toOption))

  def transactionFee(tx: BlockTx): BigInt = tx.outputs.filter(_.ergoTree == Contract.FEE.ergoTreeHex)
    .map(out => BigInt(out.value)).sum

  private def assetsOf(out: TxOutput): Seq[(String, Long)] = out.assets.map(t => t.id.toString -> t.amount)

  private def box(out: TxOutput): NodeBox = NodeBox(out.id, out.txId, out.value, out.index,
    out.creationHeight, out.ergoTree, out.assets.map(t => NodeAsset(t.id.toString, t.amount)),
    NodeRegisters(out.registers.zipWithIndex.map { case (value, index) => s"R${index + 4}" -> value }.toMap))

  /**
   * Tokens the executor kept: those in outputs outside `protocolOutputs` (fee outputs aside, which go to the
   * block's lender) less those its own inputs, outside `protocolInputs`, brought. Only gains count, so a carried
   * takings box nets out. Verified tokens are named; the rest are counted. Nothing when an input is unresolved.
   */
  private def takings(tx: BlockTx, inputs: Seq[Option[TxOutput]], protocolInputs: Set[Int],
                      protocolOutputs: Set[Int], registry: VerifiedRegistry): (Seq[TokenAmount], Int) = {
    val own = inputs.indices.filterNot(protocolInputs)
    if (own.exists(i => inputs(i).isEmpty)) return (Seq.empty, 0)
    val net = scala.collection.mutable.LinkedHashMap.empty[String, BigInt]
    def move(out: TxOutput, sign: Int): Unit = out.assets.foreach { t =>
      val id = t.id.toString
      net.update(id, net.getOrElse(id, BigInt(0)) + sign * BigInt(t.amount))
    }
    tx.outputs.zipWithIndex.foreach { case (out, i) =>
      if (!protocolOutputs(i) && out.ergoTree != Contract.FEE.ergoTreeHex) move(out, 1)
    }
    own.foreach(i => move(inputs(i).get, -1))
    val gains = net.filter(_._2 > 0).toSeq
    val (verified, other) = gains.partition { case (id, _) => registry.token(id).isDefined }
    (verified.map { case (id, amount) => TokenAmount(id, amount.toString) }, other.size)
  }

  /** `minerTree` is this client's own script; an execution whose takings went to it is this client's. */
  def read(block: BlockInfo, tx: BlockTx, network: NetworkType, minerTree: String): Vector[BatchingFee] =
    read(block, tx, network, minerTree, forwardsDeployment(network), VerifiedRegistry.forNetwork(network))

  /** The same, against a given forwards deployment and verified list. */
  def read(block: BlockInfo, tx: BlockTx, network: NetworkType, minerTree: String,
           forwardsContracts: Option[DFContracts], registry: VerifiedRegistry): Vector[BatchingFee] = {
    val inputs = tx.inputs.map(in => block.inputBox(in.id))
    val liquidated = sigmaFi(tx, inputs, minerTree)
    if (liquidated.nonEmpty) return liquidated
    val zc = sigmaFiZc(tx, inputs, minerTree)
    if (zc.nonEmpty) return zc
    val refill = zcRefill(tx, inputs, network, minerTree)
    if (refill.nonEmpty) return refill
    if (inputs.size < 2 || inputs.head.isEmpty || tx.outputs.size < 2) return Vector.empty
    forwardsContracts.flatMap(forwards(tx, inputs, _, registry, minerTree))
      .getOrElse(executions(tx, inputs, network, registry, minerTree))
  }

  /**
   * A spend of the forwards accumulator, recording an epoch, settling a position, or both. None when input 0 is
   * not the accumulator. What the builder kept is everything outside the accumulator's successor and the
   * position's payouts, less what its own inputs brought: 5 LIT a recording and a settlement's rewards.
   * A spend that kept nothing, such as a top-up of the accumulator, is no work and gives an empty result.
   */
  private def forwards(tx: BlockTx, inputs: Seq[Option[TxOutput]], contracts: DFContracts,
                       registry: VerifiedRegistry, minerTree: String): Option[Vector[BatchingFee]] = {
    val acc = inputs.head.get
    val next = tx.outputs.head
    def holdsAcc(out: TxOutput) = out.ergoTree.equalsIgnoreCase(contracts.accumulator.ergoTreeHex) &&
      out.assets.headOption.exists(t => t.id == contracts.accNFT && t.amount == 1L)
    if (!holdsAcc(acc) || !holdsAcc(next)) None
    else Some {
      val position = inputs(1).flatMap(p => DFBoxes.position(box(p), contracts).map(p -> _))
      val payoutTrees = position.toSeq.flatMap { case (_, p) => Seq(p.long.ergoTreeHex, p.short.ergoTreeHex) }.toSet
      val payouts = tx.outputs.indices.drop(1).filter(i => payoutTrees(tx.outputs(i).ergoTree)).toSet
      val protocolIn = Set(0) ++ position.map(_ => 1)
      val gross = BigInt(acc.value) + position.map(p => BigInt(p._1.value)).getOrElse(BigInt(0)) -
        next.value - payouts.toSeq.map(i => BigInt(tx.outputs(i).value)).sum
      val (tokens, otherTokens) = takings(tx, inputs, protocolIn, payouts + 0, registry)
      val local = tx.outputs.indices.drop(1).exists(i => !payouts(i) && tx.outputs(i).ergoTree == minerTree)
      if (gross < 0 || (gross == 0 && tokens.isEmpty && otherTokens == 0)) Vector.empty
      else Vector(BatchingFee(tx.id, position.fold(acc.id)(_._1.id), "forwards", gross.toString,
        transactionFee(tx).toString, local, tokens, otherTokens))
    }
  }

  /** The protocol name SigmaFi liquidations are recorded under. */
  final val SigmaFiProtocol = "sigmafi"

  /**
   * Standard maturity liquidations only: a custom expression may convert collateral, so the difference in
   * ERG values does not measure its revenue. Match the expression, collateral, tags and singleton burn before
   * attributing the bounded ERG difference as a fee. The miner fee is split across the records,
   * so totals count it once and a broadcast batch's every record shows a fee, as a fee-less one in a Lithos
   * block is what marks this miner's own candidate work.
   */
  private def sigmaFi(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Vector[BatchingFee] = {
    val contracts = sigmafi.contracts.SigmaFiContracts
    val vault = contracts.vault.ergoTreeHex
    def maturityExpression(hex: String): Boolean =
      Try(org.ergoplatform.appkit.ErgoValue.fromHex(hex).getValue).toOption.exists {
        case bytes: sigma.Coll[Byte @unchecked] =>
          Try(bytes.toArray.sameElements(contracts.MaturityLiquidation.bytes)).getOrElse(false)
        case _ => false
      }
    val settled = inputs.indices.toVector.flatMap { i =>
      for {
        in <- inputs(i)
        if !tx.inputs(i).spendingProof.exists(_.ext.contains("127"))
        if tx.inputs(i).spendingProof.flatMap(_.ext.get("0")).exists(maturityExpression)
        bond <- transactions.batching.sigmafi.SigmaFiBoxes.bond(box(in))
        if bond.liquidation.contains(contracts.MaturityLiquidation)
        outputIndex <- tx.inputs(i).spendingProof.flatMap(_.ext.get("1")).flatMap { hex =>
          Try(org.ergoplatform.appkit.ErgoValue.fromHex(hex)).toOption
            .filter(_.getType == org.ergoplatform.appkit.ErgoType.integerType())
            .map(_.getValue.asInstanceOf[Integer].intValue).filter(_ >= 0)
        }
        out <- tx.outputs.lift(outputIndex) if out.ergoTree.equalsIgnoreCase(vault)
        settlement <- transactions.batching.sigmafi.SigmaFiBoxes.vault(box(out))
        if settlement.bondId.contains(bond.boxId) && settlement.asset == bond.asset &&
          settlement.box.assets == bond.collateral && settlement.settlementPath.contains(1.toByte)
        if !tx.outputs.exists(_.assets.exists(_.id == bond.asset))
        gross = BigInt(in.value) - out.value if gross >= 0 && gross <= bond.batchingFee
      } yield (outputIndex, bond.boxId, gross)
    }
    if (settled.isEmpty) Vector.empty
    else {
      val vaults = settled.map(_._1).toSet
      val local = tx.outputs.zipWithIndex.exists { case (out, i) => !vaults(i) && out.ergoTree == minerTree }
      val fee = transactionFee(tx)
      val (share, remainder) = (fee / settled.size, fee % settled.size)
      settled.zipWithIndex.map { case ((_, bondId, gross), k) =>
        val paid = share + (if (k < remainder) 1 else 0)
        BatchingFee(tx.id, bondId, SigmaFiProtocol, gross.toString, paid.toString, local)
      }
    }
  }

  private val BytesType = ErgoType.collType(ErgoType.byteType())

  private def notRented(tx: BlockTx, inputIndex: Int): Boolean =
    !tx.inputs(inputIndex).spendingProof.exists(_.ext.contains("127"))

  private def extInt(tx: BlockTx, inputIndex: Int, key: String): Option[Int] =
    tx.inputs(inputIndex).spendingProof.flatMap(_.ext.get(key)).flatMap { hex =>
      Try(ErgoValue.fromHex(hex)).toOption
        .filter(_.getType == ErgoType.integerType())
        .map(_.getValue.asInstanceOf[Integer].intValue)
    }

  private def extBytes(tx: BlockTx, inputIndex: Int, key: String): Option[Array[Byte]] =
    tx.inputs(inputIndex).spendingProof.flatMap(_.ext.get(key)).flatMap { hex =>
      Try(ErgoValue.fromHex(hex)).toOption.filter(_.getType == BytesType).map(_.getValue).collect {
        case c: sigma.Coll[Byte @unchecked] => c.toArray
      }
    }

  private def r4Id(out: TxOutput): Option[String] =
    out.registers.headOption.flatMap[ErgoValue[_]](h => Try(ErgoValue.fromHex(h)).toOption)
      .filter(_.getType == BytesType).map(_.getValue).collect {
        case c: sigma.Coll[Byte @unchecked] if c.length == 32 => Hex.toHexString(c.toArray)
      }

  private def treeHash(ergoTreeHex: String): Option[String] =
    Try(Hex.toHexString(Blake2b256.hash(Hex.decode(ergoTreeHex)))).toOption

  /**
   * SigmaFi V2 ZC Standard batching transactions recorded under `"sigmafi"`: offer matches against orders and asks,
   * standalone share/wrap mints and vault pulls, and packed liquidations, expiry refunds and paid refreshes
   * (including wrap vault refreshes). Miner fees on packed transactions are split across records so totals count
   * the fee once.
   */
  private def sigmaFiZc(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Vector[BatchingFee] = {
    if (inputs.isEmpty || tx.outputs.size < 2) return Vector.empty
    zcOfferMatch(tx, inputs, minerTree)
      .orElse(zcStandalone(tx, inputs, minerTree))
      .orElse(zcSeries(tx, inputs, minerTree))
      .getOrElse(zcPacked(tx, inputs, minerTree))
  }

  /**
   * One step of a series pool's work, a mint of one, or the refund of a protected deposit, by a sender who added no box of
   * their own. What the inputs hold over the outputs the contracts require is the fee, and never more than the step pays: a
   * holder's own deposit or redemption brings a wallet box, and a lot's buyer pays for it, so neither counts.
   */
  private def zcSeries(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Option[Vector[BatchingFee]] = {
    val boxes = inputs.flatten
    val records = boxes.flatMap(b => ZcBoxes.read(box(b)))
    if (records.size != inputs.size || !inputs.indices.forall(notRented(tx, _))) return None
    val step: Option[(String, BigInt)] = records match {
      case Seq(r: ZcSeriesRequest) => Some(r.boxId -> BigInt(r.mintFee))
      case Seq(o: ZcSeriesProtected) => Some(o.boxId -> BigInt(o.refundFee))
      case Seq(s: ZcSeriesSlot) if extInt(tx, 0, "9").isDefined => Some(s.boxId -> BigInt(ZcPricing.RefreshBounty))
      // A lot with no tokens that nobody bought, taken for nothing
      case Seq(s: ZcSeriesSlot) if s.auctioning && ZcSeriesMath.lot(s).isEmpty => Some(s.boxId -> (BigInt(s.box.value) - s.sweepFee - ZcBoxes.MinBox))
      case Seq(s: ZcSeriesSlot, v: ZcSettlement) if s.asset.contains(v.asset) => Some(s.boxId -> BigInt(s.pullFee))
      case _ => records.collect { case p: ZcSeriesPool => p } match {
        case Seq(p) => (records.filterNot(_ eq p) match {
          case Seq() => Some(BigInt(math.max(p.terms.sweepFee, ZcPricing.RefreshBounty)))
          case Seq(_: ZcOrder) => Some(BigInt(p.terms.fillFee))
          case Seq(a: ZcAsk) => Some(BigInt(p.terms.fillFee) + a.box.value)
          case rest =>
            val fees = rest.map {
              case i: ZcSeriesIntent => Some(BigInt(i.fee))
              case s: ZcSeriesSlot => Some(BigInt(s.sweepFee) + (if (s.holding) s.pullFee else 0L))
              case _: ZcSettlement => Some(BigInt(0))
              case _ => None
            }
            if (fees.contains(None)) None else Some(fees.flatten.sum)
        }).map(p.boxId -> _)
        case _ => None
      }
    }
    val ids = boxes.map(_.id).toSet
    val mints = records.headOption.exists(_.isInstanceOf[ZcSeriesRequest])
    // Every box a step must make is a contract's, names the box it pays for in R4, or is a new series' first units
    val required = tx.outputs.indices.filter(i => ZcContracts.classify(tx.outputs(i).ergoTree).isDefined ||
      r4Id(tx.outputs(i)).exists(ids) || (mints && i == 0)).toSet
    val gross = boxes.map(b => BigInt(b.value)).sum - required.toSeq.map(i => BigInt(tx.outputs(i).value)).sum
    val fee = transactionFee(tx)
    step.filter { case (_, most) => gross > 0 && gross <= most && fee <= gross }.map { case (id, _) =>
      val local = tx.outputs.zipWithIndex.exists { case (o, i) => !required(i) && o.ergoTree == minerTree }
      Vector(BatchingFee(tx.id, id, SigmaFiProtocol, gross.toString, fee.toString, local))
    }
  }

  /**
   * ERG sold to a SigUSD series against a swap in the same transaction, `[ERG pool, series pool] -> [ERG pool, series pool,
   * gain, miner fee?]`. The fee is what the swap paid over what the series got.
   */
  private def zcRefill(tx: BlockTx, inputs: Seq[Option[TxOutput]], network: NetworkType, minerTree: String): Vector[BatchingFee] =
    if (inputs.size != 2 || tx.outputs.size < 3 || !inputs.indices.forall(notRented(tx, _))) Vector.empty
    else (for {
      venue <- inputs.head
      in <- inputs(1)
      before <- ZcBoxes.read(box(in)).collect { case p: ZcSeriesPool => p }
      after <- ZcBoxes.read(box(tx.outputs(1))).collect { case p: ZcSeriesPool => p }
      if ZcSeriesRefill.sold(before, after) && poolProtocol(venue, network).isDefined
      next = tx.outputs.head
      if next.ergoTree == venue.ergoTree && next.assets.headOption.map(_.id) == venue.assets.headOption.map(_.id)
      gross = BigInt(venue.value) + in.value - next.value - tx.outputs(1).value
      fee = transactionFee(tx)
      if gross > 0 && fee <= gross
    } yield BatchingFee(tx.id, before.boxId, SigmaFiProtocol, gross.toString, fee.toString,
      tx.outputs.drop(2).exists(_.ergoTree == minerTree))).toVector

  private def zcOfferMatch(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Option[Vector[BatchingFee]] = {
    if (inputs.size < 2 || !notRented(tx, 0) || !notRented(tx, 1)) return None
    for {
      in0 <- inputs.head
      in1 <- inputs(1)
      rec0 <- ZcBoxes.read(box(in0))
      offer <- ZcBoxes.read(box(in1)).collect { case o: ZcOffer => o }
      fee = transactionFee(tx)
      result <- rec0 match {
        case order: ZcOrder if order.market == offer.market && extInt(tx, 1, "0").contains(3) && tx.outputs.size >= 5 =>
          val (out0, out1, out2, out3) = (tx.outputs(0), tx.outputs(1), tx.outputs(2), tx.outputs(3))
          for {
            bond <- ZcBoxes.read(box(out1)).collect { case b: ZcBond => b }
            if bond.asset == order.boxId && bond.market == order.market
            if out0.assets.exists(t => t.id.toString == order.boxId && t.amount == 1L)
            if r4Id(out2).contains(order.boxId) && treeHash(out2.ergoTree).contains(order.borrowerHash)
            rest <- ZcBoxes.read(box(out3)).collect { case o: ZcOffer => o }
            if rest.market == offer.market && rest.predecessor.contains(offer.boxId)
            principal = if (order.market.tokenId.isEmpty) bond.terms(1) else bond.principalTokens.headOption.fold(0L)(_.amount)
            gross = BigInt(in0.value) + in1.value - out0.value - out1.value - out2.value - out3.value
            maxGross = BigInt(ZcRules.fillFee(ZcOfferState.of(offer), principal))
            if gross > 0 && gross <= maxGross && fee <= gross
          } yield {
            val local = tx.outputs.zipWithIndex.exists { case (o, i) => i >= 4 && o.ergoTree == minerTree }
            Vector(BatchingFee(tx.id, order.boxId, SigmaFiProtocol, gross.toString, fee.toString, local))
          }

        case ask: ZcAsk if ask.market == offer.market && extInt(tx, 1, "0").contains(2) && tx.outputs.size >= 4 =>
          val (out0, out1, out2) = (tx.outputs(0), tx.outputs(1), tx.outputs(2))
          for {
            (tagId, units) <- ZcBoxes.payoutTag(box(out0))
            if tagId == ask.boxId && units >= 1L && units <= ask.token.amount
            if treeHash(out0.ergoTree).contains(ask.sellerHash)
            if out1.assets.exists(t => t.id.toString == ask.token.tokenId && t.amount == units)
            rest <- ZcBoxes.read(box(out2)).collect { case o: ZcOffer => o }
            if rest.market == offer.market && rest.predecessor.contains(offer.boxId)
            partial = units < ask.token.amount
            if !partial || tx.outputs.lift(3).flatMap(o => ZcBoxes.read(box(o))).exists {
              case a: ZcAsk => a.box.ergoTree == ask.box.ergoTree && a.predecessor.contains(ask.boxId) &&
                a.token.tokenId == ask.token.tokenId && a.token.amount == ask.token.amount - units
              case _ => false
            }
            protoCount = if (partial) 4 else 3
            if tx.outputs.size > protoCount
            paid = ask.market.tokenId.fold(out0.value)(id => out0.assets.filter(_.id.toString == id).map(_.amount).sum)
            gross = BigInt(in0.value) + in1.value - tx.outputs.take(protoCount).map(o => BigInt(o.value)).sum
            maxGross = BigInt(ZcRules.fillFee(ZcOfferState.of(offer), paid)) + (if (partial) BigInt(0) else BigInt(in0.value))
            if gross > 0 && gross <= maxGross && fee <= gross
          } yield {
            val local = tx.outputs.zipWithIndex.exists { case (o, i) => i >= protoCount && o.ergoTree == minerTree }
            Vector(BatchingFee(tx.id, ask.boxId, SigmaFiProtocol, gross.toString, fee.toString, local))
          }

        case _ => None
      }
    } yield result
  }

  private def zcStandalone(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Option[Vector[BatchingFee]] = {
    if (!notRented(tx, 0)) return None
    val fee = transactionFee(tx)
    inputs.head.flatMap(in0 => ZcBoxes.read(box(in0)).flatMap {
      case req: ZcShareRequest if req.terms.size >= 3 && tx.outputs.size >= 3 =>
        val (out0, out1) = (tx.outputs(0), tx.outputs(1))
        val (n, mintFee) = (req.terms(0), req.terms(2))
        for {
          v <- ZcBoxes.read(box(out1)).collect { case s: ZcShareVault => s }
          if treeHash(out0.ergoTree).contains(req.ownerHash)
          if out0.assets.exists(t => t.id.toString == req.shareId && t.amount == n)
          if v.shareId == req.shareId && v.bondAsset == req.bondAsset && v.shares == n && v.dutch == req.dutch.isDefined
          gross = BigInt(in0.value) - out0.value - out1.value
          if gross > 0 && gross <= mintFee && fee <= gross
        } yield {
          val local = tx.outputs.zipWithIndex.exists { case (o, i) => i >= 2 && o.ergoTree == minerTree }
          Vector(BatchingFee(tx.id, req.boxId, SigmaFiProtocol, gross.toString, fee.toString, local))
        }

      case v: ZcShareVault if v.holding && inputs.size >= 2 && notRented(tx, 1) =>
        for {
          in1 <- inputs(1)
          s <- ZcBoxes.read(box(in1)).collect { case s: ZcSettlement => s } if s.asset == v.bondAsset
          outIdx <- extInt(tx, 0, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          next <- ZcBoxes.read(box(out)).collect { case sv: ZcShareVault => sv }
          if next.box.ergoTree == v.box.ergoTree && next.shareId == v.shareId && next.bondAsset == v.bondAsset &&
            !next.holding && next.shares == v.shares && next.outstanding == v.outstanding
          if !tx.outputs.exists(_.assets.exists(_.id.toString == v.bondAsset))
          gross = BigInt(in0.value) + in1.value - out.value
          if gross > 0 && gross <= v.pullFee && fee <= gross
        } yield {
          val local = tx.outputs.zipWithIndex.exists { case (o, i) => i != outIdx && o.ergoTree == minerTree }
          Vector(BatchingFee(tx.id, v.boxId, SigmaFiProtocol, gross.toString, fee.toString, local))
        }

      case req: ZcWrapRequest if inputs.size == 1 && tx.outputs.size >= 3 =>
        val (out0, out1) = (tx.outputs(0), tx.outputs(1))
        for {
          v <- ZcBoxes.read(box(out1)).collect { case w: ZcWrapVault => w }
          if treeHash(out0.ergoTree).contains(req.ownerHash)
          if out0.assets.exists(t => t.id.toString == req.receiptId && t.amount == 1L)
          if v.receiptId == req.receiptId && v.wrapped == req.wrapped
          gross = BigInt(in0.value) - out0.value - out1.value
          if gross > 0 && gross <= req.mintFee && fee <= gross
        } yield {
          val local = tx.outputs.zipWithIndex.exists { case (o, i) => i >= 2 && o.ergoTree == minerTree }
          Vector(BatchingFee(tx.id, req.boxId, SigmaFiProtocol, gross.toString, fee.toString, local))
        }

      case _ => None
    })
  }

  private def zcPacked(tx: BlockTx, inputs: Seq[Option[TxOutput]], minerTree: String): Vector[BatchingFee] = {
    def refreshPiece(in: TxOutput, i: Int): Option[(Seq[Int], String, BigInt)] = for {
      outIdx <- extInt(tx, i, "9").filter(_ >= 0)
      out <- tx.outputs.lift(outIdx)
      if out.ergoTree == in.ergoTree && out.assets == in.assets && out.registers == in.registers &&
        out.creationHeight > in.creationHeight
      gross = BigInt(in.value) - out.value
      if gross > 0 && gross <= ZcPricing.RefreshBounty
    } yield (Seq(outIdx), in.id, gross)

    def tokenTotals(boxes: Seq[TxOutput]): Map[String, BigInt] =
      boxes.flatMap(_.assets).groupBy(_.id.toString).map { case (id, ts) => id -> ts.map(t => BigInt(t.amount)).sum }

    var lotBoxes = Set.empty[Int]
    val pieces = inputs.indices.toVector.flatMap { i =>
      if (!notRented(tx, i)) None
      else inputs(i).flatMap(in => ZcBoxes.read(box(in)).flatMap {
        case b: ZcBond =>
          val liq = for {
            expected <- ZcRules.ruleBytes(b.liqHash)
            if extBytes(tx, i, "0").exists(_.sameElements(expected))
            outIdx <- extInt(tx, i, "1").filter(_ >= 0)
            out <- tx.outputs.lift(outIdx)
            s <- ZcBoxes.read(box(out)).collect { case s: ZcSettlement => s }
            if s.liquidated && s.bondBoxId == b.boxId && s.asset == b.asset
            // A split pays the borrower at variable 2. Vault and borrower together hold all the collateral: when they do
            // not, someone bought it, which is no batching fee.
            back = extInt(tx, i, "2").filter(at => at >= 0 && at != outIdx).flatMap(at => tx.outputs.lift(at).map(at -> _))
            if back.forall { case (_, o) => r4Id(o).contains(b.boxId) && treeHash(o.ergoTree).contains(b.borrowerHash) }
            paid = out +: back.map(_._2).toSeq
            if tokenTotals(paid) == tokenTotals(Seq(in))
            gross = BigInt(in.value) - paid.map(o => BigInt(o.value)).sum
            if gross > 0 && gross <= b.feeReserve
          } yield (outIdx +: back.map(_._1).toSeq, b.boxId, gross)
          liq.orElse(refreshPiece(in, i))

        case _: ZcSettlement | _: ZcShareVault | _: ZcWrapVault =>
          refreshPiece(in, i)

        case o: ZcOrder => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          if out.assets == in.assets && r4Id(out).contains(o.boxId) && treeHash(out.ergoTree).contains(o.borrowerHash)
          gross = BigInt(in.value) - out.value
          if gross > 0 && gross <= o.expiryFee
        } yield (Seq(outIdx), o.boxId, gross)

        case o: ZcSeriesIntent => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          if out.assets == in.assets && r4Id(out).contains(o.boxId) && treeHash(out.ergoTree).contains(o.ownerHash)
          gross = BigInt(in.value) - out.value
          if gross > 0 && gross <= o.fee
        } yield (Seq(outIdx), o.boxId, gross)

        case o: ZcOffer => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          if out.assets == in.assets && r4Id(out).contains(o.boxId) && treeHash(out.ergoTree).contains(o.ownerHash)
          gross = BigInt(in.value) - out.value
          if gross > 0 && gross <= ZcRules.batcherFee(o)
        } yield (Seq(outIdx), o.boxId, gross)

        case a: ZcAsk => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          if out.assets == in.assets && out.registers.size == 1 && r4Id(out).contains(a.boxId) &&
            treeHash(out.ergoTree).contains(a.sellerHash) && out.value >= ZcBoxes.MinBox
          gross = BigInt(in.value) - out.value
          if gross > 0
        } yield (Seq(outIdx), a.boxId, gross)

        case l: ZcLot => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          out <- tx.outputs.lift(outIdx)
          if out.assets == in.assets && r4Id(out).contains(l.boxId) && treeHash(out.ergoTree).contains(l.sellerHash)
          gross = BigInt(in.value) - out.value
          if gross > 0 && gross <= ZcRules.lotRefundFee(l)
        } yield (Seq(outIdx), l.boxId, gross)

        // What nobody bought of a series' lot, taken for nothing. The box for its tokens can cost more than the ERG beside them
        case s: ZcSeriesSlot if s.auctioning && ZcSeriesMath.lot(s).nonEmpty => for {
          outIdx <- extInt(tx, i, "0").filter(_ >= 0)
          next <- tx.outputs.lift(outIdx).flatMap(o => ZcBoxes.read(box(o))).collect { case n: ZcSeriesSlot => n }
          if next.ready && next.marker == s.marker && ZcSeriesMath.held(next) == ZcSeriesMath.held(s)
          at <- tx.outputs.indices.find(k => !lotBoxes(k) && box(tx.outputs(k)).assets == ZcSeriesMath.lot(s))
        } yield {
          lotBoxes += at
          (Seq(outIdx, at), s.boxId, BigInt(in.value) - next.box.value - tx.outputs(at).value)
        }

        case _ => None
      })
    }

    if (pieces.isEmpty || pieces.flatMap(_._1).distinct.size != pieces.map(_._1.size).sum) Vector.empty
    else {
      val totalGross = pieces.map(_._3).sum
      val fee = transactionFee(tx)
      if (fee > totalGross || totalGross <= 0) Vector.empty
      else {
        // What a piece cost comes off those that paid most
        val (paying, costing) = pieces.partition(_._3 > 0)
        val (_, paid) = paying.sortBy(-_._3).foldLeft((-costing.map(_._3).sum, Map.empty[String, BigInt])) { case ((left, all), (_, boxId, gross)) =>
          val off = left.min(gross)
          (left - off, all + (boxId -> (gross - off))) }
        val records = paying.map(_._2).filter(id => paid(id) > 0)
        val protoOuts = pieces.flatMap(_._1).toSet
        val local = tx.outputs.zipWithIndex.exists { case (out, i) => !protoOuts(i) && out.ergoTree == minerTree }
        val (share, remainder) = (fee / records.size, fee % records.size)
        records.zipWithIndex.map { case (boxId, k) =>
          BatchingFee(tx.id, boxId, SigmaFiProtocol, paid(boxId).toString, (share + (if (k < remainder) 1 else 0)).toString, local)
        }
      }
    }
  }

  /** One arb cycle in a block: its record, and the ids of its legs in the order they spend the carry. */
  final case class ArbCycle(fee: BatchingFee, legs: Seq[String])

  /**
   * One fee-less leg of an arb chain:
   * - a DEX pool swap (`[pool, carry] -> [poolNext, carryOut, profit?]`), the pool an ErgoDEX or LithosDex pool, the
   *   SigmaUSD bank, or an ErgoDEX CL position, whose leg ends with the protocol fee outputs its context variable 3 names
   * - a token/token grid fill (`[pool, carry, gridOrder] -> [poolNext, carryOut, gridChild]`)
   * - a SigmaFi ZC collateral purchase (`[zcTarget, carry] -> protoOutputs ++ sweepOut? ++ [carryOut] ++ profitOut?`)
   * Anything else in the transaction, a fee output included, makes it no leg.
   */
  private final case class ArbLegTx(tx: BlockTx, carryIn: TxOutput, refId: String,
                                    carryIndex: Int = 1, profitIndex: Option[Int] = None,
                                    sweep: Option[TxOutput] = None, isZc: Boolean = false, goesOn: Boolean = false) {
    def carryOut: TxOutput = tx.outputs(carryIndex)
    def profit: Option[TxOutput] = profitIndex.flatMap(tx.outputs.lift)
  }

  private def arbLeg(block: BlockInfo, tx: BlockTx, network: NetworkType): Option[ArbLegTx] =
    poolArbLeg(block, tx, network).orElse(zcArbLeg(block, tx))

  private def poolArbLeg(block: BlockInfo, tx: BlockTx, network: NetworkType): Option[ArbLegTx] = {
    val swaps = tx.inputs.size == 2 && tx.outputs.size >= 2 && tx.outputs.size <= 4
    val fillsGrid = tx.inputs.size == 3 && tx.outputs.size == 3
    if ((!swaps && !fillsGrid) || tx.outputs.exists(_.ergoTree == Contract.FEE.ergoTreeHex)) None
    else for {
      pool <- block.inputBox(tx.inputs.head.id)
      carry <- block.inputBox(tx.inputs(1).id)
      (nft, at) <- arbPoolNft(pool, network)
      next = tx.outputs.head
      if next.ergoTree == pool.ergoTree && next.assets.lift(at).exists(t => t.id.toString == nft && t.amount == 1L)
      if tx.outputs(1).ergoTree != pool.ergoTree
      fees <- if (pool.ergoTree.equalsIgnoreCase(ErgoDexClContracts.PositionErgoTree) && !fillsGrid) clFeeOutputs(tx)
        else Some(Set.empty[Int])
      rest = (2 until tx.outputs.size).filterNot(fees.contains)
      if rest.size <= 1 && rest.forall(_ == 2) && fees.forall(i => tx.outputs(i).ergoTree != tx.outputs(1).ergoTree)
      if !fillsGrid || block.inputBox(tx.inputs(2).id).exists(order =>
        tx.outputs(2).ergoTree == order.ergoTree && MachinaOrder.parseTokenGrid(box(order)).isDefined)
    } yield ArbLegTx(tx, carry, nft, carryIndex = 1,
      profitIndex = if (fillsGrid) None else rest.headOption)
  }

  /**
   * The NFT that names a pool an arb leg may swap through, and where the box holds it: the first token at one unit for
   * ErgoDEX, LithosDex and MewFinance pools and CL positions, the third for the SigmaUSD bank.
   */
  private def arbPoolNft(pool: TxOutput, network: NetworkType): Option[(String, Int)] =
    if (pool.ergoTree.equalsIgnoreCase(SigmaUsdContracts.BankErgoTree))
      pool.assets.lift(2).filter(t => t.id.toString == SigmaUsdContracts.BankNft && t.amount == 1L).map(_ => SigmaUsdContracts.BankNft -> 2)
    else if (poolProtocol(pool, network).isDefined || pool.ergoTree.equalsIgnoreCase(ErgoDexClContracts.PositionErgoTree) ||
      pool.ergoTree == MewContracts.NativePoolErgoTree || pool.ergoTree == MewContracts.TokenPoolErgoTree)
      pool.assets.headOption.filter(_.amount == 1L).map(_.id.toString -> 0)
    else None

  /** The protocol fee outputs a CL position's leg names in its context variable 3, all after the carry; None when unreadable. */
  private def clFeeOutputs(tx: BlockTx): Option[Set[Int]] = Try {
    val hex = tx.inputs.head.spendingProof.flatMap(_.ext.get("3")).get
    val value = ErgoValue.fromHex(hex)
    require(value.getType == ErgoType.collType(ErgoType.integerType()))
    value.getValue.asInstanceOf[sigma.Coll[Int]].toArray.toSet[Int]
  }.toOption.filter(_.forall(i => i >= 2 && i < tx.outputs.size))

  private def zcArbLeg(block: BlockInfo, tx: BlockTx): Option[ArbLegTx] = {
    if (tx.inputs.size != 2 || tx.outputs.size < 2 || tx.outputs.size > 5 ||
      tx.outputs.exists(_.ergoTree == Contract.FEE.ergoTreeHex)) return None
    for {
      zcBox <- block.inputBox(tx.inputs.head.id)
      carry <- block.inputBox(tx.inputs(1).id)
      rec <- ZcBoxes.read(box(zcBox))
      protoCount <- zcArbProtoCount(rec, zcBox, tx)
      tail = tx.outputs.drop(protoCount)
      (sweep, carryIdx, profitIdx) <- tail.size match {
        case 1 => Some((None, protoCount, None))
        case 2 =>
          if (tail.head.assets.nonEmpty && tail.head.value == ZcBoxes.MinBox)
            Some((Some(tail.head), protoCount + 1, None))
          else if (tail.head.assets.isEmpty && tail(1).assets.isEmpty && tail(1).value > 0L)
            Some((None, protoCount, Some(protoCount + 1)))
          else None
        case 3 =>
          if (tail.head.assets.nonEmpty && tail.head.value == ZcBoxes.MinBox &&
            tail(1).assets.isEmpty && tail(2).assets.isEmpty && tail(2).value > 0L)
            Some((Some(tail.head), protoCount + 1, Some(protoCount + 2)))
          else None
        case _ => None
      }
      carryOut = tx.outputs(carryIdx)
      if carryOut.ergoTree == carry.ergoTree && carryOut.ergoTree != zcBox.ergoTree
    } yield ArbLegTx(tx, carry, rec.boxId, carryIndex = carryIdx, profitIndex = profitIdx, sweep = sweep, isZc = true,
      goesOn = tx.outputs.headOption.exists(onSale))
  }

  /** Whether `out` still sells what a default left, as a purchase of part of it leaves its box. */
  private def onSale(out: TxOutput): Boolean = ZcBoxes.read(box(out)).flatMap(ZcPartSale.of).isDefined

  private def zcArbProtoCount(rec: ZcRecord, zcBox: TxOutput, tx: BlockTx): Option[Int] = rec match {
    case l: ZcLot =>
      tx.outputs.headOption.filter { payout =>
        r4Id(payout).contains(l.boxId) && treeHash(payout.ergoTree).contains(l.sellerHash) &&
          (l.market.tokenId match {
            case None => payout.assets.isEmpty && payout.value > zcBox.value
            case Some(cur) => payout.value >= ZcBoxes.MinBox &&
              payout.assets.exists(t => t.id.toString == cur && t.amount > 0L)
          })
      }.map(_ => 1)

    case v: ZcShareVault if ZcRules.auctionOpen(v) =>
      tx.outputs.headOption.flatMap(o => ZcBoxes.read(box(o))).collect {
        case next: ZcShareVault if next.box.ergoTree == v.box.ergoTree && next.shareId == v.shareId &&
          next.bondAsset == v.bondAsset && (next.state.contains(2.toByte) || (ZcRules.auctionOpen(next) && next.auction(7) < v.auction(7))) => 1
      }

    // A defaulted loan's collateral bought: the lender's vault, still selling or holding the debt, then what the borrower gets back
    case v: ZcSettlement if v.sale.isDefined =>
      val terms = v.sale.get
      tx.outputs.headOption.flatMap(o => ZcBoxes.read(box(o))).collect {
        case next: ZcSettlement if next.liquidated && next.bondBoxId == v.bondBoxId && next.asset == v.asset &&
          next.sale.fold(BigInt(terms.market.tokenId.fold(next.box.value)(id => next.proceeds.filter(_.tokenId == id).map(_.amount).sum)) >= terms.debt)(
            _.left < terms.left) =>
          if (tx.outputs.lift(1).exists(o => r4Id(o).contains(v.boxId) && treeHash(o.ergoTree).contains(terms.borrowerHash))) 2 else 1
      }

    // A series' lot bought: its slot, still selling or cash for a sweep
    case s: ZcSeriesSlot if s.auctioning && (ZcSeriesMath.lot(s).nonEmpty || s.market.tokenId.isDefined) =>
      tx.outputs.headOption.flatMap(o => ZcBoxes.read(box(o))).collect {
        case next: ZcSeriesSlot if (next.ready || (next.auctioning && next.left < s.left)) && next.box.ergoTree == s.box.ergoTree &&
          next.marker == s.marker && next.unitId == s.unitId => 1
      }

    case a: ZcAsk if !a.priced =>
      for {
        payout <- tx.outputs.headOption
        (tagId, units) <- ZcBoxes.payoutTag(box(payout))
        if tagId == a.boxId && units >= 1L && units <= a.token.amount && treeHash(payout.ergoTree).contains(a.sellerHash)
        count <- if (units == a.token.amount) Some(1)
          else tx.outputs.lift(1).flatMap(o => ZcBoxes.read(box(o))).collect {
            case rest: ZcAsk if rest.box.ergoTree == a.box.ergoTree && rest.predecessor.contains(a.boxId) &&
              rest.token.tokenId == a.token.tokenId && rest.token.amount == a.token.amount - units => 2
          }
      } yield count

    case _ => None
  }

  /**
   * Arb cycles this block carries, in any block: chains of legs where each spends the carry the one before handed
   * on, ending at a leg that splits off profit. A cycle starts from an ERG-only box at a plain key or at a key's
   * arb stake script, passes the carry at one tree throughout, and returns the start's ERG whole to that tree,
   * with no tokens, beside an ERG-only profit output at that tree, at the stake's owner's plain key, or at `true`,
   * where the holding top-up can take it. Any unpriced-token sweep box on a ZC purchase leg must hold tokens plus
   * `MinBox` at `tree` or `owner`. The next cycle may start from the returned box. Gross is the profit; `local`
   * means the carry was this client's: at `minerTree` or at its key's arb stake script.
   */
  def arbCycles(block: BlockInfo, network: NetworkType, minerTree: String): Vector[ArbCycle] = {
    val legs = block.txs.flatMap(arbLeg(block, _, network)).toVector
    val byCarryIn = legs.map(l => l.carryIn.id -> l).toMap
    val handedOn = legs.map(_.carryOut.id).toSet
    legs.filterNot(l => handedOn(l.carryIn.id)).flatMap { start =>
      // A chain of legs is a path through distinct transactions, so it ends within as many steps as there are legs
      val chain = Iterator.iterate(Option(start))(_.flatMap(l => byCarryIn.get(l.carryOut.id)))
        .take(legs.size).takeWhile(_.isDefined).map(_.get).toVector
      cycles(chain, minerTree)
    } ++ block.txs.flatMap(tx => zcBroadcastArb(block, tx, network, minerTree).orElse(zcDirectSale(block, tx, network, minerTree))
      .orElse(zcFundedSale(block, tx, network, minerTree)))
  }

  /**
   * A ZC collateral arb broadcast as one transaction: `[pool, ZC box, funding...] -> [pool successor, the ZC box's
   * outputs, wallet, miner fee]`, every funding input and the wallet output at one script. Gross is what the wallet
   * output holds over the funding, and the fee recorded is the miner fee, which no in-block arb pays.
   */
  private def zcBroadcastArb(block: BlockInfo, tx: BlockTx, network: NetworkType, minerTree: String): Option[ArbCycle] =
    if (tx.inputs.size < 3 || tx.outputs.size < 4) None
    else for {
      pool <- block.inputBox(tx.inputs.head.id)
      zcBox <- block.inputBox(tx.inputs(1).id)
      funding = tx.inputs.drop(2).flatMap(in => block.inputBox(in.id))
      if funding.size == tx.inputs.size - 2
      wallet = funding.head.ergoTree
      if funding.forall(_.ergoTree == wallet) && poolProtocol(pool, network).isDefined
      nft <- pool.assets.headOption.filter(_.amount == 1L).map(_.id.toString)
      next = tx.outputs.head
      if next.ergoTree == pool.ergoTree && next.assets.headOption.exists(t => t.id.toString == nft && t.amount == 1L)
      fee = tx.outputs.last
      out = tx.outputs(tx.outputs.size - 2)
      if fee.ergoTree == Contract.FEE.ergoTreeHex && out.ergoTree == wallet && wallet != pool.ergoTree
      rec <- ZcBoxes.read(box(zcBox))
      protoCount <- zcArbProtoCount(rec, zcBox, tx.copy(outputs = tx.outputs.slice(1, tx.outputs.size - 2)))
      if protoCount == tx.outputs.size - 3
      net = BigInt(out.value) - funding.map(b => BigInt(b.value)).sum
      gross = net + BigInt(fee.value)
      if net > 0 && gross.isValidLong
    } yield ArbCycle(BatchingFee(tx.id, rec.boxId, ArbProtocol, gross.toString, fee.value.toString,
      local = wallet == minerTree), Seq(tx.id))

  /**
   * ZC collateral bought with what it sells for, in this miner's block or broadcast: `[venues, ZC box] -> [venue successor, gain,
   * other venues' successors, the ZC box's outputs, tokens kept?, miner fee?]`. Every venue is a pool or the SigmaUSD bank, and
   * nothing else pays in. Gross is the gain and the miner fee it paid. Later sales of tokens kept are not counted.
   */
  private def zcDirectSale(block: BlockInfo, tx: BlockTx, network: NetworkType, minerTree: String): Option[ArbCycle] = {
    val fee = tx.outputs.lastOption.filter(_.ergoTree == Contract.FEE.ergoTreeHex)
    val outs = if (fee.isDefined) tx.outputs.init else tx.outputs
    val inputs = tx.inputs.flatMap(in => block.inputBox(in.id))
    if (inputs.size != tx.inputs.size || inputs.size < 2 || inputs.size > 1 + ZcDirectSale.MaxSwaps || outs.size < inputs.size + 1) None
    else {
      val (venues, zcBox) = (inputs.init, inputs.last)
      val moved = venues.zipWithIndex.forall { case (pool, i) =>
        val next = outs(ZcDirectSale.successorAt(i))
        directVenue(pool, network).exists { case (nft, at) => next.ergoTree == pool.ergoTree && next.assets.lift(at).exists(_.id.toString == nft) }
      }
      val (gain, rest) = (outs(1), outs.drop(1 + venues.size))
      for {
        rec <- ZcBoxes.read(box(zcBox)) if moved && gain.assets.isEmpty && ZcContracts.classify(gain.ergoTree).isEmpty
        count <- zcArbProtoCount(rec, zcBox, tx.copy(outputs = rest))
        if rest.drop(count).size <= 2 && rest.drop(count).forall(_.assets.nonEmpty)
        gross = BigInt(gain.value) + fee.fold(0L)(_.value) if gross.isValidLong
      } yield ArbCycle(BatchingFee(tx.id, rec.boxId, ArbProtocol, gross.toString, fee.fold(0L)(_.value).toString,
        local = gain.ergoTree == minerTree, part = rest.headOption.exists(onSale)), Seq(tx.id))
    }
  }

  /**
   * The sale of ZC collateral a wallet bought in an earlier transaction: `[pool, collateral] -> [pool successor, wallet, miner fee]`. The
   * collateral's box records what the purchase spent, so gross is what the two transactions made and the miner fees of both.
   */
  private def zcFundedSale(block: BlockInfo, tx: BlockTx, network: NetworkType, minerTree: String): Option[ArbCycle] =
    if (tx.inputs.size != 2 || tx.outputs.size != 3) None
    else for {
      pool <- block.inputBox(tx.inputs.head.id)
      waiting <- block.inputBox(tx.inputs(1).id)
      held <- ZcFundedPurchase.held(box(waiting))
      (nft, at) <- directVenue(pool, network)
      Seq(next, wallet, fee) = tx.outputs
      if next.ergoTree == pool.ergoTree && next.assets.lift(at).exists(_.id.toString == nft)
      if wallet.ergoTree == waiting.ergoTree && wallet.assets.isEmpty && fee.ergoTree == Contract.FEE.ergoTreeHex
      net = BigInt(wallet.value) - held.spent if net > 0
      fees = BigInt(held.fee) + fee.value if (net + fees).isValidLong
    } yield ArbCycle(BatchingFee(tx.id, held.source, ArbProtocol, (net + fees).toString, fees.toString,
      local = wallet.ergoTree == minerTree), Seq(tx.id))

  /** The NFT of a pool a direct purchase may go through, and where its box holds it. A V2 position holds two of its token. */
  private def directVenue(pool: TxOutput, network: NetworkType): Option[(String, Int)] =
    if (publicPoolTrees(network)(pool.ergoTree)) pool.assets.headOption.map(_.id.toString -> 0)
    else arbPoolNft(pool, network).filter(_ => !pool.ergoTree.equalsIgnoreCase(ErgoDexClContracts.PositionErgoTree))

  /**
   * `chain` cut after each leg with a profit output, keeping each piece that has the whole shape of a cycle. Purchases of ZC collateral
   * that went round on the stake, and paid out together at the end, count one by one.
   */
  private def cycles(chain: Vector[ArbLegTx], minerTree: String): Vector[ArbCycle] = {
    val ends = chain.indices.filter(i => chain(i).profit.isDefined)
    ends.zip(-1 +: ends).flatMap { case (end, before) =>
      val piece = chain.slice(before + 1, end + 1)
      val first = piece.head.carryIn
      val returned = piece.last.carryOut
      val tree = returned.ergoTree
      val profit = piece.last.profit.get
      val owner = ArbStakeContract.ownerP2PK(first.ergoTree)
      val sweepsOk = piece.forall(_.sweep.forall(s =>
        s.assets.nonEmpty && s.value == ZcBoxes.MinBox && (s.ergoTree == tree || owner.contains(s.ergoTree))))
      val validLen = piece.size >= 2 || (piece.size == 1 && piece.head.isZc)
      val shaped = validLen && first.assets.isEmpty && (isP2PK(first.ergoTree) || owner.isDefined) &&
        piece.forall(_.carryOut.ergoTree == tree) && sweepsOk && returned.assets.isEmpty && returned.value == first.value &&
        profit.assets.isEmpty && profit.value > 0L &&
        (profit.ergoTree == tree || owner.contains(profit.ergoTree) ||
          profit.ergoTree == Contract.SIGMA_TRUE.ergoTreeHex)
      if (!shaped) Vector.empty
      else rounds(piece).map { case (legs, gross) =>
        ArbCycle(BatchingFee(legs.last.tx.id, legs.head.refId, ArbProtocol, gross.toString, "0",
          local = tree == minerTree || owner.contains(minerTree), part = legs.exists(_.goesOn)), legs.map(_.tx.id))
      }
    }.toVector
  }

  /**
   * The purchases of ZC collateral in `piece`, each with what the carry earned by it, or all of `piece` with its profit when it holds
   * no more than one. A round is over once the carry holds no token.
   */
  private def rounds(piece: Vector[ArbLegTx]): Vector[(Vector[ArbLegTx], BigInt)] = {
    val profit = BigInt(piece.last.profit.get.value)
    val ends = piece.indices.filter(i => piece(i).carryOut.assets.isEmpty)
    val each = ends.zip(-1 +: ends).map { case (end, before) =>
      val legs = piece.slice(before + 1, end + 1)
      legs -> (BigInt(legs.last.carryOut.value) - legs.head.carryIn.value + (if (end == piece.size - 1) profit else BigInt(0)))
    }.toVector
    if (each.size > 1 && each.forall { case (legs, gross) => legs.count(_.isZc) == 1 && gross > 0 }) each else Vector(piece -> profit)
  }

  /** The protocol name arb cycles are recorded under. */
  final val ArbProtocol = "arb"

  /** A P2PK tree: header 0x00, then a constant sigma proposition holding one 33-byte group element. */
  private def isP2PK(tree: String): Boolean = tree.length == 72 && tree.startsWith("0008cd")

  private def executions(tx: BlockTx, inputs: Seq[Option[TxOutput]], network: NetworkType, registry: VerifiedRegistry,
                         minerTree: String): Vector[BatchingFee] = {
    val pool = inputs.head.get
    val next = tx.outputs.head
    val nft = pool.assets.headOption.filter(_.amount == 1L).map(_.id.toString)
    if (nft.isEmpty || next.ergoTree != pool.ergoTree ||
      !next.assets.headOption.exists(t => nft.contains(t.id.toString) && t.amount == 1L)) return Vector.empty

    /*
     * The order sits at input `orderIndex` and its owner's output at `rewardIndex`. A redemption spends a
     * provision at input 1 and a deposit creates one at output 1; both belong to the protocol, not the executor.
     */
    def result(orderIndex: Int, owner: String, rewardIndex: Int, provisionIn: Boolean, provisionOut: Boolean,
               protocol: String, expected: Option[Long]): Vector[BatchingFee] = {
      val order = inputs(orderIndex).get
      tx.outputs.lift(rewardIndex).filter(_.ergoTree == owner).toVector.flatMap { reward =>
        val provisionInValue = if (provisionIn) inputs(1).map(p => BigInt(p.value)) else Some(BigInt(0))
        val provisionOutValue = if (provisionOut) tx.outputs.lift(1).map(p => BigInt(p.value)) else Some(BigInt(0))
        provisionInValue.zip(provisionOutValue).toVector.flatMap { case (provIn, provOut) =>
          // Conservation across the pool, order, provision and designated owner output measures the
          // amount left for execution, independently of any takings carried from earlier transactions.
          val gross = BigInt(pool.value) + order.value + provIn - next.value - provOut - reward.value
          val fee = transactionFee(tx)
          // Past the pool and the owner's reward, the takings box is what the executor keeps. The reward
          // is skipped so filling this client's own order is not mistaken for executing it.
          val local = tx.outputs.zipWithIndex.exists { case (out, i) => i != 0 && i != rewardIndex && out.ergoTree == minerTree }
          if (gross < 0 || expected.exists(BigInt(_) != gross) || fee > gross) Vector.empty
          else {
            val protocolIn = Set(0, orderIndex) ++ (if (provisionIn) Set(1) else Set.empty)
            val protocolOut = Set(0, rewardIndex) ++ (if (provisionOut) Set(1) else Set.empty)
            val (tokens, otherTokens) = takings(tx, inputs, protocolIn, protocolOut, registry)
            Vector(BatchingFee(tx.id, order.id, protocol, gross.toString, fee.toString, local, tokens, otherTokens))
          }
        }
      }
    }
    // A Machina fill through an ERG pool of `token`: the gap is what the pool and the order's child leave between
    // them. Its child is the order recreated or its owner paid out, at output 1. Counted as ErgoDEX work through
    // either DEX's pools, since the order is ErgoDEX's batcher's to route.
    def machina(token: String): Vector[BatchingFee] = inputs(1).toVector.flatMap { input =>
      MachinaOrder.parse(box(input)).filter(_.tokenId == token).toVector.flatMap { order =>
        tx.outputs.lift(1).map(_.ergoTree)
          .filter(tree => tree == input.ergoTree || tree == Hex.toHexString(order.ownerPropBytes))
          .toVector.flatMap(child => result(1, child, 1, provisionIn = false, provisionOut = false, "ergodex", None))
      }
    }
    ErgoDexPool.parse(box(pool)) match {
      case Some(before) =>
        inputs(1).toVector.flatMap { input =>
          val ergoDex = ErgoDexOrder.parse(box(input)).filter(o => nft.contains(o.poolNft)).toVector.flatMap { order =>
            ErgoDexExecution.movement(order, before).toVector.flatMap { case (quote, after) =>
              val actual = ErgoDexPool.parse(box(next))
              if (!actual.exists(p => p.copy(boxId = after.boxId) == after) || quote < order.minQuoteAmount) Vector.empty
              else result(1, Hex.toHexString(order.redeemerPropBytes), 1, provisionIn = false, provisionOut = false,
                "ergodex", Some(order.dexFee(quote)))
            }
          }
          if (ergoDex.nonEmpty) ergoDex else machina(before.yId)
        }
      case None if lithosDexPool(pool, network) =>
        val orders = Vector(1, 2).flatMap { at =>
          inputs.lift(at).flatten.toVector.flatMap { input =>
            LithosDexOrder.parse(box(input)).filter(o => nft.contains(o.poolNft)).toVector.flatMap {
              case order: LithosDexOrder.Deposit if at == 1 && tx.outputs.size > 2 =>
                result(1, order.terms.redeemerTree, 2, provisionIn = false, provisionOut = true, "lithosdex",
                  Some(order.terms.executorFee))
              case order: LithosDexOrder.Redeem if at == 2 && inputs(1).isDefined =>
                result(2, order.terms.redeemerTree, 1, provisionIn = true, provisionOut = false, "lithosdex",
                  Some(order.terms.executorFee))
              case order @ (_: LithosDexOrder.SwapSell | _: LithosDexOrder.SwapBuy) if at == 1 =>
                result(1, order.terms.redeemerTree, 1, provisionIn = false, provisionOut = false, "lithosdex",
                  Some(order.terms.executorFee))
              case _ => Vector.empty
            }
          }
        }
        // An ERG pool's token is its second token
        if (orders.nonEmpty) orders else pool.assets.lift(1).toVector.flatMap(t => machina(t.id.toString))
      // A token/token pool's orders take the same positions as an ERG/token pool's, and pay the same ERG fee.
      case None if lithosDexT2TPool(pool) =>
        Vector(1, 2).flatMap { at =>
          inputs.lift(at).flatten.toVector.flatMap { input =>
            LDT2TOrder.parse(box(input)).filter(o => nft.contains(o.poolNft)).toVector.flatMap {
              case order: LDT2TOrder.Deposit if at == 1 && tx.outputs.size > 2 =>
                result(1, order.terms.redeemerTree, 2, provisionIn = false, provisionOut = true, "lithosdex",
                  Some(order.terms.executorFee))
              case order: LDT2TOrder.Redeem if at == 2 && inputs(1).isDefined =>
                result(2, order.terms.redeemerTree, 1, provisionIn = true, provisionOut = false, "lithosdex",
                  Some(order.terms.executorFee))
              case order: LDT2TOrder.Swap if at == 1 =>
                result(1, order.terms.redeemerTree, 1, provisionIn = false, provisionOut = false, "lithosdex",
                  Some(order.terms.executorFee))
              case _ => Vector.empty
            }
          }
        }
      case _ => Vector.empty
    }
  }
}
