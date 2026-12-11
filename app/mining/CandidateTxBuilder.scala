package mining

import configs.CandidateConfig
import lfsm.states.RollupInfoState
import lfsm.{CollateralParams, EmissionSchedule, LFSMHelpers, RollupProtocol}
import mutations.NodeWallet
import node.MutationConversions._
import node.NodeApi
import node.model.{IndexedBox, MempoolOptions, Paging, SortDirection}
import org.bouncycastle.util.encoders.Hex
import org.ergoplatform.appkit.impl.UnsignedTransactionImpl
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoValue}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.{Logger, LoggerFactory}
import sigma.ast.ErgoTree
import sigma.data.{AvlTreeFlags, CSigmaProp, ProveDlog}
import sigma.serialization.GroupElementSerializer
import sigma.{Coll, Colls, SigmaProp}
import stratum.{CollateralData, CollateralNotFoundException, InvalidSigmaBooleanException}
import transactions.ProtocolContracts
import transactions.ProtocolContracts.{hex, lenderEntry}
import utils.BoxMinimum
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}
import work.lithos.plasma.PlasmaParameters
import work.lithos.plasma.collections.PlasmaMap

import scala.util.{Failure, Success, Try}

/**
 * A live collateral box and the two facts that decide whether it is drawn next.
 *
 * The age comes from the indexer's confirmed inclusion height, never from the box's declared
 * creation height, which its builder chooses and could set to anything.
 */
final case class CollateralCandidate(input: InputUTXO, inclusionHeight: Int, finderFee: Long) {
  def id: String = input.id.toString

  def age(blockHeight: Int): Int = blockHeight - inclusionHeight

  /** Hex blake2b256 of the lender's proposition, as the emission box and the exclusion list hold it. */
  lazy val lenderEntry: Option[String] =
    Try(input.registers(1).getValue.asInstanceOf[SigmaProp]).toOption.map(prop => hex(ProtocolContracts.lenderEntry(prop)))
}

object CandidateTxBuilder {

  /** How many of the highest bids, and of the oldest boxes, the excluded-lender fallback draws from. */
  final val ExcludedFallbackDepth: Int = 10

  /**
   * The box this client draws. Under `highestFee`, a pick whose lender key is on the exclusion list
   * gives way to a random pick from the 10 highest bids on keys not excluded and the 10 oldest
   * boxes. A high bid on an excluded key then cannot take every block, and the box still spends in time.
   */
  def draw(candidates: Seq[CollateralCandidate], blockHeight: Int, clearanceAge: Int, strategy: String,
           excluded: CollateralCandidate => Boolean, random: scala.util.Random): CollateralCandidate = {
    val eligible = selectionPool(candidates, blockHeight, clearanceAge, strategy)
    val pick = eligible(random.nextInt(eligible.size))
    if (strategy == CandidateConfig.HighestFee && excluded(pick)) {
      val fallback = excludedFallback(candidates, excluded)
      fallback(random.nextInt(fallback.size))
    } else pick
  }

  /**
   * The 10 highest bids on keys not excluded and the 10 oldest boxes, each box once. Boxes on
   * excluded keys still clear by age, but high bids on them buy no share of the draws.
   */
  def excludedFallback(candidates: Seq[CollateralCandidate],
                       excluded: CollateralCandidate => Boolean): Seq[CollateralCandidate] = {
    val highest = candidates.filterNot(excluded)
      .sortBy(c => (-c.finderFee, c.inclusionHeight, c.id)).take(ExcludedFallbackDepth)
    val oldest  = candidates.sortBy(c => (c.inclusionHeight, -c.finderFee, c.id)).take(ExcludedFallbackDepth)
    highest ++ oldest.filterNot(old => highest.exists(_.id == old.id))
  }

  /** The pool from which the builder draws one box after filtering spent and skipped boxes. */
  def selectionPool(candidates: Seq[CollateralCandidate], blockHeight: Int,
                    clearanceAge: Int, strategy: String): Seq[CollateralCandidate] = strategy match {
    case CandidateConfig.HighestFee => bestCandidates(candidates, blockHeight, clearanceAge)
    case CandidateConfig.Random => candidates
    case other => throw new IllegalArgumentException(s"Unknown collateral strategy: $other")
  }

  /**
   * Boxes carrying the collateral token that a single load will read: `MAX_ACTIVE` live boxes, one
   * unrecycled retirement proof behind each, and the emission singleton.
   *
   * Counted in boxes rather than pages, so the batch size decides how many calls the scan costs and
   * never which boxes it reaches.
   */
  private[mining] final val MaxCollateralCarriers: Int = 2 * EmissionSchedule.MAX_ACTIVE + 1

  /**
   * Bids compare in whole 0.001 ERG steps of the priority fee, rounded down. Lenders outbid one
   * another by a few nanoERG, so an exact comparison often leaves a single box; within a step they tie.
   */
  final val BidStep: Long = 1000000L

  /** `BidStep` in finder's-share terms, so the comparison divides an R4 a lender chose and cannot overflow. */
  private val FinderShareStep: Long = BidStep / (1L + CollateralParams.POOL_MULTIPLE)

  private def bidStep(candidate: CollateralCandidate): Long = candidate.finderFee / FinderShareStep

  /**
   * The boxes that tie for best, for the caller to draw from at random. A box whose confirmed age has
   * reached `clearanceAge` stops competing on its bid: those boxes win outright, oldest first, so no
   * bid can hold a stale box out of the set indefinitely. Among the rest every box in the highest
   * `BidStep` ties whatever its age, so clients do not all draw the one box a lagging index still
   * shows as live.
   */
  def bestCandidates(candidates: Seq[CollateralCandidate], blockHeight: Int,
                     clearanceAge: Int = CandidateConfig.Default.clearanceAge): Seq[CollateralCandidate] = {
    val overdue = candidates.filter(_.age(blockHeight) >= clearanceAge)
    if (overdue.nonEmpty) {
      val oldest = overdue.map(_.inclusionHeight).min
      val sameAge = overdue.filter(_.inclusionHeight == oldest)
      val topBid = sameAge.map(bidStep).max
      sameAge.filter(bidStep(_) == topBid)
    } else if (candidates.isEmpty) Seq.empty[CollateralCandidate]
    else {
      val topBid = candidates.map(bidStep).max
      candidates.filter(bidStep(_) == topBid)
    }
  }
}

/**
 * The genesis transaction, and the collateral boxes it is built from.
 *
 * The only transaction the mining path builds itself, because it is the only one that must exist
 * before a candidate can be requested: it makes the block a Lithos block and its lender decides the
 * coinbase key. Everything else is built in `transactions` and offered as a `CandidateTx`.
 *
 * Nothing here fetches protocol state — the collateral box arrives pre-loaded from
 * [[CandidateBuilder]] and contracts are compiled once by [[transactions.ProtocolContracts]].
 */
class CandidateTxBuilder(prover: NodeWallet, nodeApi: NodeApi, config: CandidateConfig) {

  /** Protocol singletons are per network; the prover's own address is the network handle here. */
  private val network: org.ergoplatform.appkit.NetworkType = prover.p2pk.getNetworkType


  private val logger: Logger = LoggerFactory.getLogger("CandidateTxBuilder")

  /**
   * Every live collateral box, which after bootstrap is the whole active set (at most 100).
   *
   * Confirmed only: a collateral box can only be spent inside a block, since its coinbase must pay
   * the box's lender, so the mempool never holds a competing spend. Boxes are identified by the
   * collateral token rather than by address, because anyone may fund a box at the collateral
   * address but only the emission box mints that token.
   */
  def loadCollateral(ctx: BlockchainContext): Seq[CollateralCandidate] =
    parseCollateral(ctx, collateralCarriers(ProtocolContracts(ctx).collateral.ergoTreeHex))

  /** Apply the same deployment and fee checks to tracked and indexed collateral.
   * Unchanged box IDs reuse their parsed Appkit inputs across blocks. */
  def parseCollateral(ctx: BlockchainContext, carriers: Seq[IndexedBox],
                      previous: Seq[CollateralCandidate] = Seq.empty): Seq[CollateralCandidate] = {
    val cached = previous.iterator.map(b => b.id -> b).toMap
    val c = ProtocolContracts(ctx)
    // Hoisted out of the filters below. `Contract.ergoTreeHex` is a def that re-serialises the tree
    // and hex-encodes it on every call, and these run once per box across the whole active set.
    val gateTree = c.gate.ergoTreeHex
    val collateralTree = c.collateral.ergoTreeHex
    // Collateral-shaped but not necessarily under this build's script. Proof-of-spend boxes carry
    // the token too, and the gate-tree test is what keeps them out of the count below.
    val boxes = carriers
      .filter(b => collateralShaped(b) && b.ergoTree != gateTree)

    // A box under a different collateral script is unspendable here — its gate hash, LIT id or
    // holding hash are not the ones this client builds against. Only the emission box mints the
    // collateral token and it mints into one script, so this can only mean the compiled contract
    // has drifted from the deployed one, and every Lithos block is being missed until it is fixed.
    val usable = boxes.filter(usableCollateral(_, collateralTree))
    if (usable.size < boxes.size)
      logger.error(s"${boxes.size - usable.size} of ${boxes.size} collateral boxes are NOT under the " +
        s"collateral script this build compiles (${collateralTree.take(16)}...) and were " +
        "skipped. This should be impossible: check the injected constants against the deployment")

    // R8 names the rollup chain a box pays into, stamped from the emission config at activation. A
    // chain this build does not compile cannot be paid into, so its boxes never enter the set, and a
    // set with none left leaves the block to solo mining.
    val holdingR8 = RollupHashRegisterPrefix + hex(c.holding.hashedPropBytes)
    val known = usable.filter(_.box.additionalRegisters.get(8).exists(_.equalsIgnoreCase(holdingR8)))
    if (known.size < usable.size)
      logger.warn(s"${usable.size - known.size} of ${usable.size} collateral boxes pay into a rollup " +
        "chain this build does not compile and were skipped" +
        (if (known.isEmpty) ". None are left, so blocks are mined solo until this client is updated" else ""))

    // A box whose fee channel does not price is unusable rather than fatal: it is one lender's box,
    // and refusing to rank it leaves collateral mining running on every other box in the set.
    known.flatMap { box => cached.get(box.boxId).filter(_.inclusionHeight == box.inclusionHeight).orElse {
      Try {
        val input = box.toInputUTXO(ctx)
        CollateralCandidate(input, box.inclusionHeight, RollupProtocol.finderFee(input.parseReg[Long](0)))
      } match {
        case Success(candidate) => Some(candidate)
        case Failure(ex) =>
          logger.warn(s"Skipping collateral box ${box.boxId}: its fee channel does not price a " +
            s"finder fee (${ex.getMessage})")
          None
      }
    }}
  }

  /**
   * The block's genesis transaction: one input, no fee output, no extra inputs.
   *
   * Every byte is serialised into the collateral proof carried by every super-share, so it is kept
   * small, and every output is funded from the collateral box's own R4 fee channel rather than the
   * miner's wallet. Only valid in a block whose coinbase pays this box's lender, which is what the
   * returned [[CollateralData.pk]] is for.
   *
   * @param blockHeight `chainHeight + 1`. Pinned into the holding box's R7 and the proof-of-spend
   *                    box's creation height, both compared against `HEIGHT` by the collateral
   *                    contract, so a package built for the wrong height is rejected outright.
   */
  def buildGenesis(ctx: BlockchainContext, collat: InputUTXO, blockHeight: Int): CollateralData = {
    val c = ProtocolContracts(ctx)

    val feeValue = collat.parseReg[Long](0)
    val lenderProp = collat.registers(1).getValue.asInstanceOf[SigmaProp]
    val lenderBoolean = lenderProp match {
      case CSigmaProp(sigmaTree) => sigmaTree
      case _ => throw new InvalidSigmaBooleanException("Found invalid SigmaBoolean on collateral utxo")
    }
    val lenderAddress = Address.fromErgoTree(ErgoTree.fromSigmaBoolean(lenderBoolean), ctx.getNetworkType)
    val pkString = lenderBoolean match {
      case ProveDlog(value) => Hex.toHexString(GroupElementSerializer.toBytes(value))
      case _ => throw new InvalidSigmaBooleanException(
        "Collateral utxo R5 is not a proveDlog: its coinbase cannot be requested")
    }

    val rewards = collat.registers(2).getValue.asInstanceOf[(Long, Coll[(Coll[Byte], Long)])]
    val litBlockReward = rewards._1
    val founderSplit = rewards._2.toArray.map(p => (p._1.toArray, p._2)).toSeq
    val rollupHash = collat.parseReg[Coll[Byte]](4).toArray

    // LIT identity comes off the box rather than off a constant, so a box minted under a different
    // LIT id is carried faithfully instead of being rewritten into an id it never held.
    val litId = collat.tokens.lift(1).map(_.id).getOrElse(LFSMHelpers.getLitId(ctx.getNetworkType))
    val heldLIT = collat.tokens.lift(1).map(_.amount).getOrElse(0L)
    val privRewards = founderSplit.map(_._2).sum
    val permitChange = heldLIT - (litBlockReward + privRewards)
    val finderLIT = litBlockReward / EmissionSchedule.FINDER_DIVISOR
    val poolLIT = litBlockReward - finderLIT

    // The collateral contract compares this against the holding box's hashed prop bytes, so a
    // mismatch is a guaranteed rejection. Fail here instead, and the builder draws another box.
    if (!rollupHash.sameElements(c.holding.hashedPropBytes))
      throw new CollateralNotFoundException(s"collateral box ${collat.id} names rollup holding " +
        s"contract ${hex(rollupHash)}, which this build does not produce")

    // The holding box takes whatever these did not, so they are sized first. Founder boxes and the
    // permit return carry a contract-imposed 1e6 floor; the other two have a value of their own. Each
    // is then raised to the node's per-byte minimum, which the collateral contract's `>=` floors allow.
    // Their total must stay under `feeValue`, pinned by the enforcer at 0.005 ERG.
    val rate = minValuePerByte(ctx)
    def sized(u: UTXO): UTXO = BoxMinimum.sized(ctx, u, u.value, rate)
    val founderBoxes = founderSplit.map { case (hash, amount) =>
      val recipient = Seq(LFSMHelpers.FOUNDER_1, LFSMHelpers.FOUNDER_2, LFSMHelpers.FOUNDER_3)
        .find(_.hashedPropBytes.sameElements(hash))
        .getOrElse(throw new CollateralNotFoundException(
          s"collateral box ${collat.id} names an unknown founder ${hex(hash)}"))
      sized(UTXO(recipient, 1000000L, Seq(Token(litId, amount))))
    }
    val permitBox =
      if (permitChange > 0) Seq(sized(UTXO(Contract.fromAddress(lenderAddress), 1000000L,
        Seq(Token(litId, permitChange)))))
      else Seq.empty[UTXO]
    // A lender bidding for priority posts five times their offer: four go to the pool through the
    // holding box, and this one is the finder's, taken here rather than left to change so it lands
    // at this miner's own key instead of the lender's. Below the floor there is no box that can
    // legally carry it, so it stays with the pool.
    val finderFee = RollupProtocol.finderFee(feeValue)
    val finderTokens = if (finderLIT > 0) Seq(Token(litId, finderLIT)) else Seq.empty[Token]
    val finderFloor = sized(UTXO(prover.contract, FinderBoxValue, finderTokens)).value
    val finderValue =
      if (finderLIT > 0) finderFloor + finderFee
      else if (finderFee >= finderFloor) finderFee
      else 0L
    val finderBox =
      if (finderValue > 0) Seq(sized(UTXO(prover.contract, finderValue, finderTokens)))
      else Seq.empty[UTXO]
    val proofOfSpend = sized(UTXO(c.gate, 150000L, Seq(Token(collat.tokens.head.id, 1L)),
      Seq(bytesValue(lenderEntry(lenderProp))))
      .setCreationHeight(blockHeight))

    val trailing = founderBoxes ++ permitBox ++ finderBox ++ Seq(proofOfSpend)
    val holdingValue = collat.value - trailing.map(_.value).sum

    // `holdingBox.value >= SELF.value - feeValue` is what the collateral contract checks, so
    // overspending the fee channel is another guaranteed rejection.
    if (collat.value - holdingValue > feeValue)
      throw new CollateralNotFoundException(s"genesis outputs take ${collat.value - holdingValue} " +
        s"nanoERG of a $feeValue fee channel on collateral box ${collat.id}")

    val holdingBox = UTXO(c.holding, holdingValue,
      Seq(Token(collat.id, 1L)) ++
        (if (poolLIT > 0) Seq(Token(litId, poolLIT)) else Seq.empty[Token]),
      Seq(
        emptyTreeValue,                                   // R4 empty NISP tree
        ErgoValue.of(0),                                  // R5 miner count
        ErgoValue.of(BigInt(0).bigInteger),               // R6 total score
        // R7 period start, the rollup's own block, and an empty bond ledger. The collateral
        // contract pins all three against HEIGHT, so a package built for another height is refused.
        RollupInfoState.holding(blockHeight.toLong, blockHeight.toLong, 0L).ergoValue,
        // R8 the POOL's key, not the lender's — the lender is repaid by the coinbase, while R8 has
        // to be the identity this rollup's NISPs will be submitted under.
        bytesValue(prover.contract.hashedPropBytes)))

    val preHeader = ctx.createPreHeader()
      .height(blockHeight)
      .minerPk(lenderAddress.getPublicKeyGE)
      .build()

    // Change must be exactly zero: with no fee output, TxBuilder has nothing to fold a
    // below-minimum change into.
    val uTx = TxBuilder(ctx)
      .setInputs(collat)
      .setOutputs((holdingBox +: trailing): _*)
      .setPreHeader(preHeader)
      .buildTx(0, lenderAddress)

    val sTx = prover.sign(uTx)
    val utxBytes = uTx.asInstanceOf[UnsignedTransactionImpl].getTx.messageToSign

    // Measured here because this is where the signed form exists: genesis is charged against the
    // block's byte and cost limits like every other member of the package.
    val signedBytes = _root_.transactions.candidate.BlockTxMessages.CandidateTx.signedSize(sTx)
    // Output 0 is the holding box, carried so a same-height top-up can spend it without re-reading
    // the transaction it came from.
    CollateralData(_root_.transactions.candidate.BlockTxMessages.CandidateTx.txId(sTx),
      _root_.transactions.candidate.BlockTxMessages.CandidateTx.signedJson(sTx), pkString, utxBytes,
      collat.bytes, collat.id.toString, lenderAddress.toString, signedBytes, sTx.getCost.toLong,
      Some(InputUTXO(sTx.getOutputsToSpend.get(0))), RollupProtocol.priorityFeeOf(finderFee),
      if (finderValue > 0) finderFee else 0L, Some(InputUTXO(sTx.getOutputsToSpend.get(trailing.size))))
  }

  /**
   * Every box carrying the collateral token, paged to exhaustion.
   *
   * Stops early once the protocol's own cap of live boxes has been seen, since nothing after that can
   * outrank what is already held.
   */
  private def collateralCarriers(collateralTree: String): Seq[IndexedBox] = {
    val batch = config.collateralPoolSize
    val carriers = Seq.newBuilder[IndexedBox]
    var paging = Paging.all(batch)
    var live = 0
    var seen = 0
    var exhausted = false

    while (!exhausted && live < EmissionSchedule.MAX_ACTIVE &&
      seen < CandidateTxBuilder.MaxCollateralCarriers) {
      val page = nodeApi.unspentBoxesByTokenId(LFSMHelpers.getCollatToken(network).toString, paging,
        SortDirection.Asc, MempoolOptions.ConfirmedOnly) match {
        case Success(boxes) => boxes
        // Ranking an incomplete prefix silently picks a different lender's box. Failing the load
        // leaves the last complete set in place and the next refresh tries again.
        case Failure(ex) => throw new CollateralNotFoundException(
          s"collateral token page at offset ${paging.offset} failed, so the active set cannot be " +
            s"ranked: ${ex.getMessage}")
      }
      carriers ++= page
      live += page.count(usableCollateral(_, collateralTree))
      seen += page.size
      exhausted = page.size < batch
      paging = paging.next
    }

    // Reported rather than refused. More carriers than the protocol can produce means emission has
    // stopped recycling retirement proofs, and refusing here would stop collateral mining outright.
    if (!exhausted && live < EmissionSchedule.MAX_ACTIVE)
      logger.error(s"Stopped scanning collateral carriers at $seen boxes with only $live live " +
        "found; the ranking below is over an incomplete active set")

    carriers.result()
  }

  /** One collateral token and the five registers a live box carries; says nothing about the script. */
  private def collateralShaped(b: IndexedBox): Boolean =
    carriesOne(b, LFSMHelpers.getCollatToken(network)) && b.box.additionalRegisters.ordered.size >= 5

  /** The one test the ranked set is filtered by, so the scan's early exit counts what it will keep. */
  private def usableCollateral(b: IndexedBox, collateralTree: String): Boolean =
    b.ergoTree == collateralTree && collateralShaped(b)

  /** How the node serializes a 32-byte `Coll[Byte]` register ahead of its bytes: type 0x0e, length 0x20. */
  private val RollupHashRegisterPrefix = "0e20"

  /** What the finder's LIT box has always been worth, and the floor a bare fee box has to clear. */
  private val FinderBoxValue: Long = 100000L

  /** The node's nanoERG per byte, which every genesis output must clear. */
  protected def minValuePerByte(ctx: BlockchainContext): Long = BoxMinimum.perByte(ctx)

  private def carriesOne(b: IndexedBox, tokenId: ErgoId): Boolean =
    b.assets.headOption.exists(a => a.tokenId == tokenId.toString && a.amount == 1L)

  private def bytesValue(bytes: Array[Byte]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(bytes), scalaByteType)

  private def emptyTreeValue: ErgoValue[_] =
    PlasmaMap[Array[Byte], Array[Byte]](AvlTreeFlags.AllOperationsAllowed, PlasmaParameters.default).ergoValue
}
