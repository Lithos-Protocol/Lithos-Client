package transactions.emissions

import configs.EmissionConfig
import lfsm.{CollateralParams, EmissionSchedule, LFSMHelpers, RollupProtocol}
import mutations.{NodeWallet, NotEnoughInputsException}
import node.MutationConversions._
import node.NodeApi
import node.model.{IndexedBox, MempoolOptions, NodeBox, NodeTransaction, Paging, SortDirection}
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.appkit.{Address, BlockchainContext, ErgoType, ErgoValue, SignedTransaction}
import org.ergoplatform.sdk.ErgoId
import org.slf4j.{Logger, LoggerFactory}
import sigma.{Coll, Colls, SigmaProp}
import stratum.CollateralNotFoundException
import transactions.ProtocolContracts.{hex, lenderEntry}
import transactions.{CompiledContracts, ProtocolContracts}
import transactions.engine.wallet.{FundingAllocation, FundingSource}
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import scala.collection.JavaConverters._
import scala.collection.mutable
import scala.util.{Failure, Success, Try}

/** The emission box's state, read off its registers and tokens. */
case class EmissionState(currentBlock: Int,
                         lenderSet: Seq[Array[Byte]],
                         head: Long,
                         tail: Long,
                         nft: Token,
                         queueToken: Token,
                         collatToken: Token,
                         lit: Option[Token],
                         value: Long) {

  def backlog: Long = tail - head

  def litHeld: Long = lit.map(_.amount).getOrElse(0L)

  /** True while the active set is still filling, which decides whether an Activate needs a
   * proof-of-spend box to free a slot. */
  def bootstrapping: Boolean = lenderSet.size < EmissionSchedule.MAX_ACTIVE

  def holds(entry: Array[Byte]): Boolean = lenderSet.exists(_.sameElements(entry))
}

/** The emission config's registers: R4 permit params, R5 enforcer hash, R6 extension hash, R7
 * rollup holding hash. R5 and R6 hold hashed VALUE bytes while R7 holds hashed PROP bytes. */
case class ConfigState(permitParams: Seq[Long],
                       enforcerHash: Array[Byte],
                       extensionHash: Array[Byte],
                       rollupHash: Array[Byte]) {

  def permitAt(backlog: Long): Long = CollateralParams.permitAt(backlog, permitParams)
}

/**
 * The emission box as it will be when the next block is assembled, plus the unconfirmed transactions
 * that got it there. The ancestors matter because a transaction chaining off an unconfirmed parent
 * is only valid in a block that also carries the parent.
 */
case class EmissionTip(box: InputUTXO, ancestors: Seq[NodeTransaction])

/**
 * The confirmed emission box and the unconfirmed spends chained onto it, oldest first, ending at
 * `tip`. `complete` is false when the walk stopped before reaching a box nothing spends, at its depth
 * limit or on a node error, so `tip` may itself already be spent.
 */
case class EmissionChain(confirmed: InputUTXO, spends: Vector[NodeTransaction], tip: InputUTXO,
                         complete: Boolean) {
  /** Whether an unconfirmed spend exists or might: an unfinished walk cannot rule one out. */
  def pending: Boolean = spends.nonEmpty || !complete
}

/** One planned spend of the head of the queue. */
sealed trait QueueStep {
  def queueBox: InputUTXO
}

/** The head's lender already holds a slot, so the box can only be Cleared. */
case class ClearStep(queueBox: InputUTXO) extends QueueStep

/** The head becomes a collateral box, rotating out `retiring` once the active set is full. */
case class ActivateStep(queueBox: InputUTXO, retiring: Option[(InputUTXO, Int)]) extends QueueStep

/**
 * The queue and proof-of-spend boxes one pass reads, fetched once rather than per step. `unconfirmed`
 * holds queue boxes created by unconfirmed joins, which no index returns yet.
 */
case class QueueView(unconfirmed: Seq[NodeBox], confirmed: Seq[IndexedBox], proofs: Seq[IndexedBox])

/**
 * Activates at queue position `head` that this miner's own candidate first carried for block `since`.
 * The funded pass leaves them to the candidate for that block and takes them over from the next.
 */
case class QueueHold(head: Long, since: Int)

/**
 * What this miner's own block carries from the queue: the steps to build fee-less, the unconfirmed
 * spends those steps replace, whether the funded pass should take the head's Activates now, and the
 * hold to keep after this build.
 */
case class CandidateQueue(steps: Vector[QueueStep], supersedes: Set[String], driveFunded: Boolean,
                          hold: Option[QueueHold])

/** One join that reached the node, whatever the node then did with it. */
case class JoinAttempt(lender: Address, position: Long, permit: Long, txId: String, outcome: String,
                       priorityFee: Long = 0L) {
  def accepted: Boolean = outcome == transactions.engine.EngineBroadcast.Accepted

  /** What this position put up: the floor plus its whole priority fee. */
  def principal: Long = RollupProtocol.queuePrincipal(priorityFee)
}

/**
 * The result of one chain of joins. `stopped` carries the cause rather than its text, so a caller
 * can classify it — a wallet shortfall and a defect in this client are not the same failure.
 */
case class JoinRun(attempts: Vector[JoinAttempt], stopped: Option[Throwable]) {
  def accepted: Seq[String] = attempts.filter(_.accepted).map(_.txId)
}

/** One built emission transaction and which path produced it. */
case class EmissionSpend(tx: SignedTransaction,
                         kind: String,
                         reservations: Seq[FundingAllocation] = Seq.empty)

object EmissionSpend {
  final val Join = "join"
  final val Activate = "activate"
  final val Clear = "clear"
}

/**
 * The three emission spending paths - Join, Activate and Clear - and the lookups they need.
 *
 * Structured as [[transactions.rollups.RollupTransactions]] is: pure builders taking the boxes they
 * need and returning a signed transaction, with [[EmissionsCore]] owning the timers and the
 * broadcasting.
 *
 * Two build modes share the code. FUNDED adds a fee output and wallet inputs, for the mempool.
 * FEE-LESS has neither, for this miner's own block candidate; Activate and Clear are self-funding
 * because the queue box they consume carries 2.915 ERG. A Join is always funded - it is the
 * transaction that puts the principal up.
 */
class EmissionTransactions(prover: NodeWallet,
                           nodeApi: NodeApi,
                           config: EmissionConfig,
                           walletSource: FundingSource,
                           alive: () => Boolean = () => true,
                           joinGuard: Option[transactions.engine.EngineJoinGuard] = None,
                           unlockWallet: () => Boolean = () => true) {

  private val logger: Logger = LoggerFactory.getLogger("EmissionTransactions")

  /** Boxes already consumed in the mempool are no use to us, confirmed or not. */
  val liveOnly = MempoolOptions(includeUnconfirmed = false, excludeMempoolSpent = true)

  /** Everything live, mempool included - what a duplicate-key check has to see. */
  val withMempool = MempoolOptions.WithMempool

  def contracts(ctx: BlockchainContext): CompiledContracts = ProtocolContracts(ctx)

  /**
   * This client's own script, hex-encoded once.
   *
   * `Contract.ergoTreeHex` is a def that re-serialises the tree and hex-encodes it on every call, so
   * anything comparing against a fixed contract inside a filter has to hoist it or pay for a fresh
   * kilobyte-scale string per element.
   */
  private lazy val walletTree: String = prover.contract.ergoTreeHex

  // ══════════════════════════════════════════════════════════════════════════
  //  Reading live state
  // ══════════════════════════════════════════════════════════════════════════

  /** The emission box as the index reports it, from confirmed boxes alone or with the mempool's. */
  private def emissionBox(ctx: BlockchainContext, mempool: MempoolOptions): InputUTXO = {
    val nft = LFSMHelpers.getEmissionNft(ctx.getNetworkType)
    val guardTree = contracts(ctx).guard.ergoTreeHex
    nodeApi
      .unspentBoxesByTokenId(nft.toString, Paging.all(8), SortDirection.Desc, mempool)
      .getOrElse(Seq.empty[IndexedBox])
      .find(b => carriesOne(b, nft) && b.ergoTree == guardTree)
      .map(_.toInputUTXO(ctx))
      .getOrElse(throw new CollateralNotFoundException(
        s"no unspent emission box carrying $nft - is the node indexed, and has emission launched?"))
  }

  /**
   * The confirmed emission box and up to `maxDepth` unconfirmed spends chained onto it.
   *
   * `ConfirmedOnly` keeps the box even while the mempool spends it. Every emission spend recreates
   * the box under the guard, the only script it lives under, so one read of the mempool by that
   * script returns the whole chain; it is ordered here by which box each transaction spends.
   */
  def emissionChain(ctx: BlockchainContext, maxDepth: Int): EmissionChain = {
    followEmission(ctx, maxDepth, emissionBox(ctx, MempoolOptions.ConfirmedOnly))
  }

  private def followEmission(ctx: BlockchainContext, maxDepth: Int, confirmed: InputUTXO): EmissionChain = {
    val nft = LFSMHelpers.getEmissionNft(ctx.getNetworkType).toString
    if (maxDepth <= 0) EmissionChain(confirmed, Vector.empty, confirmed, complete = false)
    else {
      val page = Paging(0, maxDepth + 1)
      nodeApi.unconfirmedTransactionsByErgoTree(contracts(ctx).guard.ergoTreeHex, page) match {
        case Success(txs) =>
          // The node pages an unordered set, so a full page may have left out the next spend.
          val whole = txs.size < page.limit
          val bySpentBox = txs.flatMap(tx => tx.inputs.map(_.boxId -> tx)).toMap
          var tip = confirmed
          var chain = Vector.empty[NodeTransaction]
          var complete = false
          var walking = true
          while (walking && chain.size < maxDepth) {
            bySpentBox.get(tip.id.toString) match {
              case Some(tx) =>
                tx.outputs.find(o => o.assets.headOption.exists(_.tokenId == nft)) match {
                  case Some(next) =>
                    chain :+= tx
                    tip = next.toInputUTXO(ctx)
                  case None =>
                    // The emission contract makes this impossible, so stop rather than guess.
                    logger.warn(s"Mempool transaction ${tx.id} spends the emission box without recreating it")
                    walking = false
                }
              case None =>
                complete = whole
                walking = false
            }
          }
          EmissionChain(confirmed, chain, tip, complete)
        case Failure(ex) =>
          logger.warn(s"Could not read the emission box's unconfirmed spends: ${ex.getMessage}")
          EmissionChain(confirmed, Vector.empty, confirmed, complete = false)
      }
    }
  }

  /**
   * The emission box at the end of the mempool chain, and the unconfirmed spends that led there, for
   * transactions broadcast on top of other lenders' work. When the walk cannot finish, the index's
   * own tip is used with only the ancestors that were walked.
   */
  def emissionTip(ctx: BlockchainContext): EmissionTip = {
    val chain = emissionChain(ctx, config.maxChainDepth)
    if (chain.spends.nonEmpty)
      logger.info(s"Emission box is ${chain.spends.size} unconfirmed spend(s) ahead, tip ${chain.tip.id}")
    if (chain.complete) EmissionTip(chain.tip, chain.spends)
    else EmissionTip(emissionBox(ctx, withMempool), chain.spends)
  }

  /**
   * The emission config, a data input on every emission spend. Confirmed only - data inputs are
   * resolved against the UTXO set, so an unconfirmed successor is not addressable.
   */
  def configBox(ctx: BlockchainContext): InputUTXO =
    nodeApi
      .unspentBoxesByTokenId(LFSMHelpers.getEmConfigNft(ctx.getNetworkType).toString, Paging.all(8), SortDirection.Desc,
        MempoolOptions.ConfirmedOnly)
      .getOrElse(Seq.empty[IndexedBox])
      .find(b => carriesOne(b, LFSMHelpers.getEmConfigNft(ctx.getNetworkType)) && b.box.additionalRegisters.ordered.size >= 4)
      .map(_.toInputUTXO(ctx))
      .getOrElse(throw new CollateralNotFoundException(
        s"no unspent emission config box carrying ${LFSMHelpers.getEmConfigNft(ctx.getNetworkType)}"))

  def readEmission(box: InputUTXO): EmissionState = EmissionState(
    currentBlock = box.parseReg[Int](0),
    lenderSet = box.parseReg[Coll[Coll[Byte]]](1).toArray.map(_.toArray).toSeq,
    head = box.parseReg[Long](2),
    tail = box.parseReg[Long](3),
    nft = box.tokens.head,
    queueToken = box.tokens(1),
    collatToken = box.tokens(2),
    lit = box.tokens.lift(3),
    value = box.value
  )

  def readConfig(box: InputUTXO): ConfigState = ConfigState(
    permitParams = box.parseReg[Coll[Long]](0).toArray.toSeq,
    enforcerHash = box.parseReg[Coll[Byte]](1).toArray,
    extensionHash = box.parseReg[Coll[Byte]](2).toArray,
    rollupHash = box.parseReg[Coll[Byte]](3).toArray
  )

  /**
   * The queue and proof-of-spend boxes a pass reads, with `mempool` deciding whether boxes the
   * mempool already spends are kept. Queue boxes the `ancestors` created and did not spend come
   * from those transactions, since no index holds them yet.
   */
  def queueView(ctx: BlockchainContext, ancestors: Seq[NodeTransaction], mempool: MempoolOptions): QueueView = {
    val queueTok = LFSMHelpers.getQueueToken(ctx.getNetworkType).toString
    val gateTree = contracts(ctx).gate.ergoTreeHex
    val spentInChain: Set[String] = ancestors.flatMap(_.inputs.map(_.boxId)).toSet
    val unconfirmed = ancestors.flatMap(_.outputs)
      .filter(o => !spentInChain.contains(o.boxId) &&
        o.assets.headOption.exists(a => a.tokenId == queueTok && a.amount == 1L) &&
        o.ergoTree == gateTree)
    QueueView(unconfirmed, queueBoxes(ctx, mempool), proofOfSpendBoxes(ctx, mempool))
  }

  /**
   * The queue box at `position`, looked for among unconfirmed joins' outputs first - during a join
   * burst the head is often a box that has not been confirmed yet - and then in the index's page.
   */
  def queueBoxAt(ctx: BlockchainContext, view: QueueView, position: Long): Option[InputUTXO] =
    view.unconfirmed.find(o => queuePosition(o.registerValues).contains(position)).map(_.toInputUTXO(ctx))
      .orElse(view.confirmed.find(b => queuePosition(b.box.registerValues).contains(position))
        .map(_.toInputUTXO(ctx)))

  /**
   * The spends that advance the queue from `start`, up to `limit`: a head whose lender already holds
   * a slot is Cleared, anything else is Activated. The active set is tracked step by step, so a
   * duplicate that an earlier Activate in the same run created is Cleared rather than Activated.
   */
  def planQueue(ctx: BlockchainContext,
                start: InputUTXO,
                view: QueueView,
                blockHeight: Int,
                limit: Int): Vector[QueueStep] = {
    val st = readEmission(start)
    var lenderSet = st.lenderSet
    var head = st.head
    var steps = Vector.empty[QueueStep]
    val usedProofs = mutable.Set.empty[String]
    var stop = false

    while (!stop && steps.size < limit) {
      if (head >= st.tail) {
        if (steps.isEmpty) logger.info(s"Collateral queue is empty at head $head - nothing to spend")
        stop = true
      } else queueBoxAt(ctx, view, head) match {
        case None =>
          if (steps.isEmpty) logger.warn(s"No queue box found at head $head")
          stop = true

        case Some(queueIn) =>
          Try(lenderEntry(queueIn.registers(1).getValue.asInstanceOf[SigmaProp])).toOption match {
            case None =>
              logger.warn(s"Queue box ${queueIn.id} has no readable lender key - stopping")
              stop = true

            case Some(entry) if lenderSet.exists(_.sameElements(entry)) =>
              steps :+= ClearStep(queueIn)
              head += 1

            case Some(entry) if lenderSet.size < EmissionSchedule.MAX_ACTIVE =>
              steps :+= ActivateStep(queueIn, None)
              lenderSet :+= entry
              head += 1

            case Some(entry) =>
              findProofOfSpend(ctx, view.proofs, lenderSet, blockHeight, usedProofs.toSet) match {
                case Some(retiring @ (proof, idx)) =>
                  usedProofs += proof.id.toString
                  steps :+= ActivateStep(queueIn, Some(retiring))
                  lenderSet = lenderSet.updated(idx, entry)
                  head += 1
                case None =>
//                  logger.debug(s"Active set is full at ${lenderSet.size} and no proof-of-spend box " +
//                    s"usable at height ${blockHeight - 1} frees a slot - cannot activate")
                  stop = true
              }
          }
      }
    }
    steps
  }

  /**
   * A proof-of-spend box that frees a slot in the active set, with the index it frees.
   *
   * A retirement is valid from the block AFTER the one that minted it (`creationInfo._1 < HEIGHT`),
   * but the transaction signs against the CURRENT height, `blockHeight - 1`. A box minted by the
   * block just found therefore passes a landing-height filter yet fails signing with "Script reduced
   * to false", poisoning every pass until the next block - so it is excluded here and picked up on
   * a later pass instead.
   *
   * The emission contract demands `creationInfo._1 < HEIGHT`, so a retirement produced by this
   * block is unusable. That is deliberate: it stops a miner spending a collateral box, activating
   * the same lender's next queue box on the retirement, and spending that too in one block.
   */
  def findProofOfSpend(ctx: BlockchainContext,
                       proofs: Seq[IndexedBox],
                       lenderSet: Seq[Array[Byte]],
                       blockHeight: Int,
                       exclude: Set[String] = Set.empty[String]): Option[(InputUTXO, Int)] = {
    val candidates = proofs.filterNot(b => exclude.contains(b.boxId))
    val (mintedThisBlock, usable) = candidates.partition(_.box.creationHeight >= blockHeight - 1)
//    if (mintedThisBlock.nonEmpty && usable.isEmpty)
//      logger.info(s"${mintedThisBlock.size} proof-of-spend box(es) only validate from block " +
//        s"$blockHeight - waiting rather than building an Activate that cannot sign")
    usable
      .flatMap { b =>
        retiringKey(b).flatMap { r =>
          lenderSet.indexWhere(_.sameElements(r)) match {
            case -1 => None
            case idx => Some((b.toInputUTXO(ctx), idx))
          }
        }
      }
      .headOption
  }

  /**
   * Every lender key already spoken for: in the active set, sitting in the queue, on a live
   * collateral box, or named by a proof of spend that has not been consumed yet.
   *
   * The mempool is included deliberately. The active set holds distinct KEYS, so a queue box under
   * a key already in the set can only be Cleared, which forfeits its principal and permit to
   * whoever clears it. Missing an unconfirmed join of our own would cost 2.915 ERG, not a fee.
   */
  def takenLenderKeys(ctx: BlockchainContext, tip: EmissionTip): Set[String] = {
    val anchor = state.synchronization.CompleteMempool.anchor(nodeApi)
    val gate = contracts(ctx).gate.ergoTreeHex
    val keys = mutable.Set.empty[String]

    keys ++= readEmission(tip.box).lenderSet.map(hex)

    // Unconfirmed joins chained onto the emission box are in no index yet, so they come from the
    // chain we walked.
    keys ++= tip.ancestors.flatMap(_.outputs)
      .filter(o => o.ergoTree == gate &&
        o.assets.headOption.exists(_.tokenId == LFSMHelpers.getQueueToken(ctx.getNetworkType).toString))
      .flatMap(o => Try(lenderEntry(o.registerValues(1).getValue.asInstanceOf[SigmaProp])).toOption)
      .map(hex)

    // Paged rather than capped at queueScanLimit: our most recent joins sit at the TAIL, which is
    // exactly what a single ascending page would drop. Only the keys are kept - the queue runs to
    // thousands of boxes and holding them all is the difference between kilobytes and tens of MB.
    scanByToken(ctx, LFSMHelpers.getQueueToken(ctx.getNetworkType), withMempool) { page =>
      keys ++= page
        .filter(b => carriesOne(b, LFSMHelpers.getQueueToken(ctx.getNetworkType)) && b.ergoTree == gate)
        .map(b => hex(lenderKeyOf(b).getOrElse(throw new IllegalStateException("invalid queued lender key"))))
    }

    // One scan covers both box types the collateral token identifies: live collateral boxes are not
    // at the gate, proof-of-spend boxes are.
    scanByToken(ctx, LFSMHelpers.getCollatToken(ctx.getNetworkType), withMempool) { page =>
      val carrying = page.filter(carriesOne(_, LFSMHelpers.getCollatToken(ctx.getNetworkType)))
      keys ++= carrying.filter(_.ergoTree != gate)
        .map(b => hex(lenderKeyOf(b).getOrElse(throw new IllegalStateException("invalid collateral lender key"))))
      // Include proof of spend boxes with less than 50 confirmations, since a block re-org
      // could accidentally cause you to post to a lender-key which may no-longer be spent
      // after the re-org
      keys ++= carrying.filter(c => c.ergoTree == gate && ctx.getHeight - c.inclusionHeight <= 50)
        .map(b => hex(retiringKey(b).getOrElse(throw new IllegalStateException("invalid retiring lender key"))))
    }

    require(keys.forall(_.length == 64) && state.synchronization.CompleteMempool.anchor(nodeApi) == anchor,
      "lender exclusion chain anchor changed or a key was invalid")
    keys.toSet
  }

  /** Every P2PK address the node's wallet controls, which is this miner's supply of lender keys. */
  def walletAddresses(ctx: BlockchainContext): Seq[Address] =
    nodeApi.walletAddresses()
      .getOrElse(throw new CollateralNotFoundException(
        "could not read the node wallet's addresses - is the wallet unlocked and the api key right?"))
      .flatMap(a => Try(Address.create(a)).toOption)

  /**
   * Up to `count` wallet addresses that no live box already uses, deriving new EIP-3 keys through
   * the node when the existing ones are all spoken for.
   *
   * Derivation goes through the node's wallet, not appkit, so the node knows the key - every one of
   * these addresses eventually receives a 3 ERG coinbase. The appkit prover holds EIP-3 index 0
   * only and cannot sign for them; `FundingSource` filters them out.
   */
  def freeLenderKeys(ctx: BlockchainContext, taken: Set[String], count: Int): Seq[Address] = {
    var mine = walletAddresses(ctx)
    var free = mine.filterNot(a => taken.contains(hex(lenderEntry(a))))
    // The node derives only while its wallet is unlocked, so it is unlocked first when keys are short.
    var deriving = free.size >= count || mine.size >= config.maxLenderKeys || unlockWallet()

    while (deriving && free.size < count && mine.size < config.maxLenderKeys) {
      deriveOne() match {
        case Some(address) =>
          mine = mine :+ address
          if (!taken.contains(hex(lenderEntry(address)))) free = free :+ address
        case None => deriving = false
      }
    }

    if (free.size < count && mine.size >= config.maxLenderKeys)
      logger.info(s"Wallet is at the ${config.maxLenderKeys}-key lending budget; " +
        s"${free.size} of $count requested keys are free")

    free.take(count)
  }

  /** One more EIP-3 key from the node's wallet, or None when the node refuses. */
  private def deriveOne(): Option[Address] =
    nodeApi.deriveNextKey().flatMap(d => Try(d.derivationPath -> Address.create(d.address))) match {
      case Success((path, address)) =>
        logger.info(s"Derived lender key $path -> $address")
        Some(address)
      case Failure(ex) =>
        logger.warn(s"Could not derive another lender key: ${ex.getMessage}")
        None
    }

  /**
   * Derive node keys until the wallet holds `maxLenderKeys`, so a quote counts them as free rather
   * than leaving them to be derived by the join. True once the wallet holds them all.
   */
  def provisionLenderKeys(ctx: BlockchainContext): Boolean = {
    val held = walletAddresses(ctx).size
    val wanted = config.maxLenderKeys - held
    wanted <= 0 || (unlockWallet() && {
      val derived = Iterator.continually(deriveOne()).take(wanted).takeWhile(_.isDefined).size
      logger.info(s"Derived $derived lender key(s): the node wallet holds ${held + derived} of " +
        s"emission.maxLenderKeys (${config.maxLenderKeys})")
      derived == wanted
    })
  }

  // ══════════════════════════════════════════════════════════════════════════
  //  The three spending paths
  // ══════════════════════════════════════════════════════════════════════════

  /**
   * Join - a lender locks their principal and permit into the tail of the queue.
   *
   * The lender key is fixed here in R5 and Activate only carries it through, so callers must source
   * the address from [[freeLenderKeys]]: a key already in the active set produces a box that can
   * only be Cleared, forfeiting 2.915 ERG. Always funded, since it puts the principal up.
   *
   * `priorityFee` is the ERG the lender adds above the floor, so the box posts
   * `PRINCIPAL_FLOOR + priorityFee`. The contract pays a fifth of it to whichever miner spends the
   * resulting collateral box and adds the rest to the pool; the lender names only the total. Zero
   * posts at the floor, which is what this client did before bidding existed.
   */
  def genJoin(ctx: BlockchainContext,
              em: InputUTXO,
              cfg: InputUTXO,
              lender: Address,
              funding: Seq[InputUTXO],
              priorityFee: Long = 0L): SignedTransaction = {
    val c = contracts(ctx)
    val st = readEmission(em)
    val permit = readConfig(cfg).permitAt(st.backlog)
    val litId = st.lit.map(_.id).getOrElse(LFSMHelpers.getLitId(ctx.getNetworkType))

    val emIn = withEmissionVars(ctx, em, 0.toByte,
      lenderGE = Some(ErgoValue.of(lender.getPublicKeyGE)))

    val emOut = em.toUTXO
      .removeToken(st.queueToken.id, 1L)
      .withReg(3, ErgoValue.of(st.tail + 1L))

    val principal = RollupProtocol.queuePrincipal(priorityFee)

    val queueOut = UTXO(c.gate, principal,
      Seq(Token(st.queueToken.id, 1L)) ++
        (if (permit > 0) Seq(Token(litId, permit)) else Seq.empty[Token]),
      Seq(
        ErgoValue.of(RollupProtocol.feeChannel(priorityFee)),           // R4 feeValue
        ErgoValue.of(Contract.fromAddress(lender).sigmaBoolean.get),    // R5 lenderPk
        ErgoValue.of(CollateralParams.EXTENSION_FLAG),                  // R6 extensionFlag
        ErgoValue.of(st.tail)))                                         // R7 queue position

    logger.info(s"Join at position ${st.tail} (backlog ${st.backlog}): " +
      s"$principal nanoERG principal, $permit LIT permit, " +
      s"${if (priorityFee > 0) s"$priorityFee nanoERG priority fee " +
        s"(${RollupProtocol.finderShare(priorityFee)} to the finder), " else "no priority fee, "}lender $lender")

    prover.sign(TxBuilder(ctx)
      .setInputs((emIn +: funding): _*)
      .setDataInputs(cfg)
      .setOutputs(emOut, queueOut, UTXO.feeBox(config.txFee))
      .buildTx(0, prover.p2pk))
  }

  /**
   * Activate - the head of the queue becomes a live collateral box carrying this block's emission.
   *
   * `retiring` is the proof-of-spend box freeing a slot and the index it frees: empty while the
   * active set is filling, present once it is full. Its value folds into the collateral box, which
   * `collatBox.value >= queueIn.value` allows, so the transaction balances at zero change. Empty
   * `feeOutput` and `funding` therefore gives the fee-less form for this miner's own block.
   */
  def genActivate(ctx: BlockchainContext,
                  em: InputUTXO,
                  cfg: InputUTXO,
                  queueIn: InputUTXO,
                  retiring: Option[(InputUTXO, Int)],
                  funding: Seq[InputUTXO],
                  feeOutput: Option[UTXO]): SignedTransaction = {
    val c = contracts(ctx)
    val st = readEmission(em)
    val rollupHash = readConfig(cfg).rollupHash

    val bootstrapping = retiring.isEmpty
    val lenderProp = queueIn.registers(1).getValue.asInstanceOf[SigmaProp]
    val newEntry = lenderEntry(lenderProp)
    val queuePermit = queueIn.tokens.lift(1).map(_.amount).getOrElse(0L)
    val (emitted, pub, split) = EmissionSchedule.emissionAt(st.currentBlock, st.litHeld)
    val litId = st.lit.map(_.id)
      .orElse(queueIn.tokens.lift(1).map(_.id))
      .getOrElse(LFSMHelpers.getLitId(ctx.getNetworkType))

    val nextSet = retiring match {
      case Some((_, idx)) => st.lenderSet.updated(idx, newEntry)
      case None => st.lenderSet :+ newEntry
    }

    // The queue token comes back from the spent queue box. The collateral token only leaves while
    // the set is filling - once full, the proof-of-spend box returns one at the same time.
    val nextTokens =
      Seq(st.nft,
        st.queueToken.copy(amount = st.queueToken.amount + 1L),
        st.collatToken.copy(amount = if (bootstrapping) st.collatToken.amount - 1L else st.collatToken.amount)) ++
        (if (st.litHeld - emitted > 0) Seq(Token(litId, st.litHeld - emitted)) else Seq.empty[Token])

    val emOut = em.toUTXO
      .setTokens(nextTokens: _*)
      .setRegs(
        ErgoValue.of(st.currentBlock + 1),
        lenderSetValue(nextSet),
        ErgoValue.of(st.head + 1L),
        ErgoValue.of(st.tail))

    val collatOut = UTXO(c.collateral, queueIn.value + retiring.map(_._1.value).getOrElse(0L),
      Seq(Token(st.collatToken.id, 1L)) ++
        (if (emitted + queuePermit > 0) Seq(Token(litId, emitted + queuePermit)) else Seq.empty[Token]),
      Seq(
        queueIn.registers.head,                 // R4 feeValue, carried through
        queueIn.registers(1),                   // R5 lenderPk, carried through
        litRewardsValue(pub, split),            // R6 this block's split
        queueIn.registers(2),                   // R7 extensionFlag, carried through
        bytesValue(rollupHash)))                // R8 stamped from the config's R7

    val emIn = withEmissionVars(ctx, em, 1.toByte, slotIdx = retiring.map(_._2))
    val inputs = Seq(emIn, queueIn) ++ retiring.map(_._1).toSeq ++ funding

    logger.info(s"Activate at queue position ${st.head}: emits $emitted LIT " +
      s"(pool $pub, founders ${split.map(_._2).sum}), " +
      s"${if (bootstrapping) "bootstrapping" else s"rotating slot ${retiring.get._2}"}" +
      s"${if (feeOutput.isEmpty) ", fee-less" else ""}")

    prover.sign(TxBuilder(ctx)
      .setInputs(inputs: _*)
      .setDataInputs(cfg)
      .setOutputs((Seq(emOut, collatOut) ++ feeOutput.toSeq): _*)
      .buildTx(0, prover.p2pk))
  }

  /**
   * Clear - drop a head queue box whose lender already holds a slot in the active set.
   *
   * Strict FCFS has no skip, so one duplicate key would otherwise hold the entire queue still.
   * Permissionless and nobody is obliged to do it, which is why the client drives it. The box is
   * not refunded: its principal and permit fall to whoever builds this transaction, which is both
   * the incentive to build it and why a lender must never re-use a live key.
   */
  def genClear(ctx: BlockchainContext,
               em: InputUTXO,
               cfg: InputUTXO,
               queueIn: InputUTXO,
               funding: Seq[InputUTXO],
               feeOutput: Option[UTXO]): SignedTransaction = {
    val st = readEmission(em)

    // Nothing is emitted and the set does not move; only the queue token comes back and the head
    // advances. Token count has to stay identical, which is why the LIT entry is carried as-is.
    val nextTokens =
      Seq(st.nft, st.queueToken.copy(amount = st.queueToken.amount + 1L), st.collatToken) ++ st.lit.toSeq

    val emOut = em.toUTXO
      .setTokens(nextTokens: _*)
      .setRegs(
        ErgoValue.of(st.currentBlock),
        lenderSetValue(st.lenderSet),
        ErgoValue.of(st.head + 1L),
        ErgoValue.of(st.tail))

    val emIn = withEmissionVars(ctx, em, 2.toByte)

    logger.info(s"Clear at queue position ${st.head}: its lender already holds a slot, recovering " +
      s"${queueIn.value} nanoERG and ${queueIn.tokens.lift(1).map(_.amount).getOrElse(0L)} LIT" +
      s"${if (feeOutput.isEmpty) ", fee-less" else ""}")

    prover.sign(TxBuilder(ctx)
      .setInputs((Seq(emIn, queueIn) ++ funding): _*)
      .setDataInputs(cfg)
      .setOutputs((Seq(emOut) ++ feeOutput.toSeq): _*)
      .buildTx(0, prover.p2pk))
  }

  // ══════════════════════════════════════════════════════════════════════════
  //  Drivers
  // ══════════════════════════════════════════════════════════════════════════

  /**
   * Sign `steps` in order, each respending the previous one's emission successor, so one pass can
   * unstick a run of duplicates and still mint a collateral box behind them.
   *
   * @param funded true pays a fee and can be broadcast; false is the fee-less form for this
   *               miner's own block, which needs no wallet input at all.
   */
  def buildQueueSpends(ctx: BlockchainContext,
                       start: InputUTXO,
                       cfg: InputUTXO,
                       steps: Seq[QueueStep],
                       funded: Boolean): Seq[EmissionSpend] = {
    val funding = new FundingSource
    var em = start
    var built = Vector.empty[EmissionSpend]
    var completed = false

    def fee: Option[UTXO] = if (funded) Some(UTXO.feeBox(config.txFee)) else None

    /**
     * A Clear takes the head queue box's whole principal and gives nothing back, so it funds its own
     * fee out of that and leaves the rest as change - which is the forfeit. Drawing a wallet box as
     * well added an input for nothing and held a reservation against `RollupCore`, which
     * draws from the same wallet.
     *
     * The guard is the change floor rather than the fee, because a remainder below it is folded into
     * the fee output and the queue box's LIT permit would then have nowhere to go.
     */
    def clearInputs(queueIn: InputUTXO): Seq[InputUTXO] =
      if (funded && queueIn.value - config.txFee < UTXO.MIN_CHANGE) funding.takeOrNone(config.txFee * 2)
      else Seq.empty

    try {
      steps.foreach {
        case ClearStep(queueIn) =>
          // The head box's lender loses its whole principal and permit to this client: the key
          // already holds a slot, and the contract refunds nothing.
          val sTx = genClear(ctx, em, cfg, queueIn, clearInputs(queueIn), fee)
          em = chainOn(sTx, funding, holdWalletChange = funded).emission
          built :+= EmissionSpend(sTx, EmissionSpend.Clear, funding.transferPending())

        case ActivateStep(queueIn, retiring) =>
          // The collateral box carries the queue box's whole principal straight back out, so a
          // funded Activate has nothing of its own to pay the fee with.
          val extra = if (funded) funding.take(config.txFee * 2) else Seq.empty[InputUTXO]
          val sTx = genActivate(ctx, em, cfg, queueIn, retiring, extra, fee)
          em = chainOn(sTx, funding, holdWalletChange = funded).emission
          built :+= EmissionSpend(sTx, EmissionSpend.Activate, funding.transferPending())
      }
      // After the loop, not inside it. Set per iteration, one bad spend part way through a run left
      // the earlier iterations' inputs reserved even though the throw means the caller never gets
      // the sequence and nothing is broadcast at all.
      completed = true
    } finally
      // Funded spends are broadcast by the caller the moment this returns, so their inputs stay
      // reserved - but only if we got there: an exception discards everything built. Nothing is
      // confirmed sent either way, so no change goes back.
      {
        if (!completed) built.flatMap(_.reservations).foreach(_.release())
        funding.finish(returnChange = false)
      }

    built
  }

  /**
   * A funded pass for the mempool, chained onto the unconfirmed tip so it never competes with other
   * lenders' spends there. Without `activates` it stops at the first Activate, which this miner's own
   * candidate is holding for the block.
   */
  def fundedQueueSpends(ctx: BlockchainContext, blockHeight: Int, limit: Int,
                        activates: Boolean = true): Seq[EmissionSpend] = {
    val tip = emissionTip(ctx)
    val planned = planQueue(ctx, tip.box, queueView(ctx, tip.ancestors, liveOnly), blockHeight, limit)
    val steps = if (activates) planned else planned.takeWhile(_.isInstanceOf[ClearStep])
    if (steps.size < planned.size)
      logger.info(s"Leaving ${planned.size - steps.size} Activate(s) at the queue head to this miner's " +
        s"own candidate for block $blockHeight")
    if (steps.isEmpty) Seq.empty[EmissionSpend]
    else buildQueueSpends(ctx, tip.box, configBox(ctx), steps, funded = true)
  }

  /**
   * The fee-less queue spends for this miner's own block, planned from CONFIRMED state so the block
   * never depends on a transaction it does not carry. [[EmissionTransactions.chooseCandidate]] decides
   * what happens to unconfirmed emission spends.
   */
  def candidateQueueSpends(ctx: BlockchainContext,
                           blockHeight: Int,
                           limit: Int,
                           hold: Option[QueueHold] = None,
                           fundedOwns: Boolean = false,
                           tracked: Option[transactions.batching.tracking.CandidateTracker.Protocol] = None): (CandidateQueue, Seq[EmissionSpend]) = {
    // At least one step even when broadcasts follow none: this path must know whether a spend exists.
    val depth = math.max(1, config.maxChainDepth)
    val chain = tracked.fold(emissionChain(ctx, depth))(s => followEmission(ctx, depth, s.emission.toInputUTXO(ctx)))
    val view = tracked.fold(queueView(ctx, Seq.empty, MempoolOptions.ConfirmedOnly)) { s =>
      val needed = math.min(limit.toLong, s.tail - s.head).toInt
      val head = s.head
      val confirmed = if (needed <= s.window.size && (0 until needed).forall(i => s.queue.contains(head + i))) s.window
        else s.window ++ queueBoxes(ctx, MempoolOptions.ConfirmedOnly).filter { b =>
          queuePosition(b.box.registerValues).exists(p => !s.queue.contains(p) && s.positions.get(p).contains(b.boxId))
        }
      QueueView(Seq.empty, confirmed, s.proofs.values.toVector.sortBy(b => (b.inclusionHeight, b.boxId)))
    }
    val steps = planQueue(ctx, chain.confirmed, view, blockHeight, limit)
    val confirmedHead = readEmission(chain.confirmed).head
    val headAdvanced = readEmission(chain.tip).head > confirmedHead
    val choice = EmissionTransactions.chooseCandidate(steps, chain.pending, chain.spends.map(_.id),
      headAdvanced, config.candidateActivates, confirmedHead, blockHeight, hold, fundedOwns)

    if (choice.supersedes.nonEmpty)
      logger.info(s"Replacing ${choice.supersedes.size} unconfirmed emission spend(s) in this block's " +
        s"candidate with ${choice.steps.size} of its own, since the queue walk reaches a Clear")
    else if (chain.pending && steps.nonEmpty && choice.steps.isEmpty)
      logger.debug(s"Leaving ${steps.size} queue spend(s) to the mempool: the emission box has " +
        s"${chain.spends.size} unconfirmed spend(s) and no Clear is in reach")

    val spends =
      if (choice.steps.isEmpty) Seq.empty[EmissionSpend]
      else buildQueueSpends(ctx, chain.confirmed, tracked.fold(configBox(ctx))(_.config.toInputUTXO(ctx)),
        choice.steps, funded = false)
    (choice, spends)
  }

  /**
   * Run one chain of joins over `keys`, one position per key, and report every attempt that reached
   * the node. Used by both the timer pass and the API, which differ only in how they choose keys,
   * when they stop for permit cost, and what they report.
   *
   * Each join spends the previous one's emission successor and its change, so the run stops at the
   * first failure: everything after it would be built against state that does not exist.
   *
   * @param permitWithinBudget consulted before each attempt, so a run stops cleanly rather than
   *                           sending a position that costs more permit than the caller allows
   * @param priorityFee        the priority fee every position in this run posts, in nanoERG
   */
  def runJoins(ctx: BlockchainContext, tip: EmissionTip, cfgBox: InputUTXO, cs: ConfigState,
               keys: Seq[Address], operation: String, guard: transactions.engine.EngineJoinGuard,
               permitWithinBudget: Long => Boolean = _ => true,
               priorityFee: Long = 0L): JoinRun = {
    val funding = new FundingSource
    val litId = readEmission(tip.box).lit.map(_.id).getOrElse(LFSMHelpers.getLitId(ctx.getNetworkType))
    var em = tip.box
    var attempts = Vector.empty[JoinAttempt]
    var remaining = keys
    var stopped = Option.empty[Throwable]
    var withinBudget = true

    try {
      while (remaining.nonEmpty && stopped.isEmpty && withinBudget) {
        val lender = remaining.head
        remaining = remaining.tail
        val state = readEmission(em)
        val permit = cs.permitAt(state.backlog)
        val position = state.tail
        if (!permitWithinBudget(permit)) withinBudget = false
        else {
          val lenderKey = hex(lenderEntry(lender))
          Try { guard.withKey(lenderKey) { lease =>
            // Rechecked against the successor this attempt actually spends: the exclusion set was
            // read before the run, and an earlier join in it has moved the queue since.
            require(!takenLenderKeys(ctx, EmissionTip(em, Seq.empty)).contains(lenderKey),
              "lender key became unavailable")
            val inputs = funding.take(RollupProtocol.queuePrincipal(priorityFee) + config.txFee * 2,
              if (permit > 0) Some(Token(litId, permit)) else None)
            val sTx = genJoin(ctx, em, cfgBox, lender, inputs, priorityFee)
            // Hold signable change before crossing the node boundary. A mempool-aware wallet
            // refresh may expose it immediately after acceptance, before this thread can chain
            // the next join, so post-send reservation is too late.
            val chained = chainOn(sTx, funding)
            val result = guard.send(lenderKey, lease, sTx, funding.pendingReservations,
              operation + em.id.toString, alive)
            // Recorded before the outcome is enforced: a position that reached the node has spent
            // principal and must be reported whether or not it was accepted.
            attempts :+= JoinAttempt(lender, position, permit, result.txId, result.outcome, priorityFee)
            val txId = result.requireAccepted()
            funding.clearPending()
            chained.walletChange.foreach(funding.markAccepted)
            em = chained.emission
            txId
          }}.failed.foreach(ex => stopped = Some(ex))
        }
      }
    } finally
      // Every chained box came from a join the node accepted, so its change is real.
      funding.finish(returnChange = attempts.exists(_.accepted))

    JoinRun(attempts, stopped)
  }

  /**
   * Put this miner's own funds into the collateral queue, and broadcast the result. Always broadcast,
   * because a join that only went into this miner's own candidate would mostly never land.
   *
   * Bounded on three configured axes: how many boxes may be live at once, how many to add per pass,
   * and the most to pay in permit for one of them. Every position posts `emission.priorityFeeNanoErgs`
   * as its bid for priority, which is 0 by default and so posts at the floor.
   *
   * @return the ids of the transactions sent
   */
  def selfCollateralize(ctx: BlockchainContext, broadcast: transactions.engine.EngineBroadcast): Seq[String] = {
    if (!config.autoCollateralize) return Seq.empty[String]

    val tip = emissionTip(ctx)
    val cfg = configBox(ctx)
    val cs = readConfig(cfg)
    val guard = joinGuard.getOrElse(throw new IllegalStateException("join execution requires engine key ownership"))
    val taken = takenLenderKeys(ctx, tip) ++ guard.exclusions()

    val mine = walletAddresses(ctx)
    val ourLive = mine.count(a => taken.contains(hex(lenderEntry(a))))
    val room = config.maxOwnCollateral - ourLive

    logger.info(s"Self-collateralization: ${mine.size} wallet key(s), $ourLive already committed, " +
      s"budget ${config.maxOwnCollateral}, ${taken.size} key(s) taken protocol-wide" +
      (if (config.priorityFeeNanoErgs > 0)
        s", bidding ${config.priorityFeeNanoErgs} nanoERG per position" else ""))

    // Every pass, not once at startup: the bid is what each position locks up, and a config reload
    // can raise it under a miner who set it while block fees were high.
    if (config.priorityFeeNanoErgs > RollupProtocol.breakEvenPriorityFee)
      logger.warn(s"emission.priorityFeeNanoErgs is ${config.priorityFeeNanoErgs} nanoERG, above the " +
        s"${RollupProtocol.breakEvenPriorityFee} break-even: each position locks " +
        s"${RollupProtocol.queuePrincipal(config.priorityFeeNanoErgs)} nanoERG and the 3 ERG coinbase " +
        s"returns ${-RollupProtocol.netAtCoinbase(config.priorityFeeNanoErgs)} nanoERG less than that. " +
        "The rest has to come from the fees of the block each box is mined against")

    if (room <= 0) {
      logger.info(s"Already holding $ourLive collateral position(s) - nothing to add")
      Seq.empty[String]
    } else {
      val wanted = math.min(room, config.maxJoinsPerRun)
      val keys = freeLenderKeys(ctx, taken, wanted)
      if (keys.isEmpty) {
        logger.info("No free lender keys available - raise maxLenderKeys to dedicate more addresses")
        Seq.empty[String]
      } else {
        val run = runJoins(ctx, tip, cfg, cs, keys, "join:", guard, permit => {
          val affordable = permit <= config.maxPermitPerJoin
          if (!affordable)
            logger.info(s"Permit has reached $permit LIT, past the ${config.maxPermitPerJoin} budget " +
              "- stopping this pass")
          affordable
        }, config.priorityFeeNanoErgs)
        run.attempts.filter(_.accepted).foreach(a => logger.info(s"Sent join ${a.txId} for lender ${a.lender}"))
        run.stopped.foreach {
          case ex @ (_: NotEnoughInputsException | _: transactions.engine.wallet.FundingExpiredException) =>
            logger.warn(s"Stopping self-collateralization after ${run.accepted.size} join(s): ${ex.getMessage}")
          case ex => logger.error(s"Join failed, stopping: ${ex.getMessage}", ex)
        }
        run.accepted
      }
    }
  }

  // ══════════════════════════════════════════════════════════════════════════
  //  Funding
  // ══════════════════════════════════════════════════════════════════════════

  /**
   * One run's view of the wallet.
   *
   * Everything drawn from the shared [[FundingSource]] is reserved there, so nothing else can select
   * the same box. Change produced inside the run is spent first, since the wallet cannot know about
   * it until it confirms.
   */
  class FundingSource {
    private case class ChainedInput(box: InputUTXO, reservation: FundingAllocation)

    private var chained: Vector[ChainedInput] = Vector.empty
    private var reserved: Vector[FundingAllocation] = Vector.empty
    private var pending: Vector[FundingAllocation] = Vector.empty
    private var used = Set.empty[String]
    private var accepted = Set.empty[String]

    /**
     * Chain change back in and reserve it at the actor immediately. The handle follows the box into
     * whichever later spend consumes it; until then, even a refresh which discovers it cannot hand
     * it to DEX or rollup selection.
     */
    def push(box: InputUTXO): Unit = {
      val reservation = walletSource.reserveKnown(Seq(box))
      reserved :+= reservation
      chained = ChainedInput(box, reservation) +: chained
    }

    /** Record that a provisional chained output's parent was accepted by the node. */
    def markAccepted(box: InputUTXO): Unit =
      if (chained.exists(_.box.id == box.id)) accepted += box.id.toString

    def take(value: Long, token: Option[Token] = None): Seq[InputUTXO] = {
      val availableChain = chained.filterNot(entry => used.contains(entry.box.id.toString))
      val fromChain = drawFrom(availableChain.map(_.box), value, token)
      val fromChainIds = fromChain.map(_.id.toString).toSet
      pending ++= availableChain
        .filter(entry => fromChainIds.contains(entry.box.id.toString))
        .map(_.reservation)
      val ergShort = math.max(0L, value - fromChain.map(_.value).sum)
      // The REMAINDER, not the original amount: chained change can carry LIT, and asking the wallet
      // for the full permit again would over-collect or fail when it holds only the difference.
      val tokenShort = token.flatMap { t =>
        val have = fromChain.flatMap(_.tokens).filter(_.id == t.id).map(_.amount).sum
        if (have >= t.amount) None else Some(Token(t.id, t.amount - have))
      }

      val fromWallet =
        if (ergShort == 0 && tokenShort.isEmpty) Seq.empty[InputUTXO]
        else {
          val reservation = walletSource.reserve(ergShort, tokenShort.toSeq)
          reserved :+= reservation
          pending :+= reservation
          reservation.inputs
        }

      val picked = fromChain ++ fromWallet
      used ++= picked.map(_.id.toString)
      if (picked.isEmpty && value > 0)
        throw new NotEnoughInputsException(s"no wallet inputs available for $value nanoERG")
      picked
    }

    /** For transactions already funded by their own inputs, which only want the change. */
    def takeOrNone(value: Long): Seq[InputUTXO] =
      Try(take(value)).getOrElse(Seq.empty[InputUTXO])

    /**
     * End of run. The two halves are decided separately and neither implies the other.
     *
     * `keepReservations` must hold whenever the built transactions will be broadcast, even if the
     * broadcast has not happened yet - releasing first would let something else pick the same box.
     * `returnChange` is stricter: it may only be set once the parent transactions are known to have
     * reached the node, since handing back change from a transaction that never lands would seed
     * the wallet with a box the chain has never seen.
     */
    def pendingReservations: Seq[FundingAllocation] = pending

    def clearPending(): Unit = pending = Vector.empty

    /** Hand ownership of the latest build's reservations to its EmissionSpend. */
    def transferPending(): Seq[FundingAllocation] = {
      val transferred = pending
      val transferredIds = transferred.map(_.reservationId).toSet
      reserved = reserved.filterNot(allocation => transferredIds.contains(allocation.reservationId))
      pending = Vector.empty
      transferred
    }

    def finish(returnChange: Boolean): Unit = {
      // Open local reservations are abandoned. Committed/uncertain handles ignore release.
      reserved.foreach(_.release())
      if (returnChange) {
        val leftover = chained
          .filter(entry => accepted.contains(entry.box.id.toString) && !used.contains(entry.box.id.toString))
          .map(_.box)
        if (leftover.nonEmpty) walletSource.giveBack(leftover)
      }
    }

    /**
     * Token-carrying boxes first, then largest first, so a permit needs as few inputs as possible.
     * A box is only taken if it moves one of the two requirements - otherwise an unmet token demand
     * would drag in every ERG-only box on the way past.
     */
    private def drawFrom(from: Seq[InputUTXO], value: Long, token: Option[Token]): Seq[InputUTXO] = {
      val needed = token.map(_.amount).getOrElse(0L)
      val tokenId = token.map(_.id.toString)
      val ordered = from.sortBy { b =>
        val carries = tokenId.exists(id => b.tokens.exists(_.id.toString == id))
        (if (carries) 0 else 1, -b.value)
      }
      var erg = 0L
      var tokens = 0L
      var picked = Vector.empty[InputUTXO]
      val it = ordered.iterator
      while (it.hasNext && (erg < value || tokens < needed)) {
        val box = it.next()
        val boxTokens = tokenId.map(id => box.tokens.find(_.id.toString == id).map(_.amount).getOrElse(0L))
        if (erg < value || boxTokens.exists(_ > 0)) {
          picked :+= box
          erg += box.value
          tokens += boxTokens.getOrElse(0L)
        }
      }
      picked
    }
  }

  /** Respend a just-built transaction's emission successor, and feed its change back to funding. */
  case class ChainResult(emission: InputUTXO, walletChange: Option[InputUTXO])

  def chainOn(sTx: SignedTransaction,
              funding: FundingSource,
              holdWalletChange: Boolean = true): ChainResult = {
    val outputs = sTx.getOutputsToSpend.asScala.toSeq.map(InputUTXO(_))
    val change = outputs.drop(1).find(_.contract.ergoTreeHex == walletTree)
    if (holdWalletChange) change.foreach(funding.push)
    ChainResult(outputs.head, change)
  }

  // ══════════════════════════════════════════════════════════════════════════
  //  Box lookups and register shapes
  // ══════════════════════════════════════════════════════════════════════════

  /** The head of the queue is the OLDEST unspent queue box, so one ascending page always holds it. */
  def queueBoxes(ctx: BlockchainContext, mempool: MempoolOptions): Seq[IndexedBox] = {
    val gateTree = contracts(ctx).gate.ergoTreeHex
    nodeApi
      .unspentBoxesByTokenId(LFSMHelpers.getQueueToken(ctx.getNetworkType).toString, Paging.all(config.queueScanLimit),
        SortDirection.Asc, mempool)
      .getOrElse(Seq.empty[IndexedBox])
      .filter(b => carriesOne(b, LFSMHelpers.getQueueToken(ctx.getNetworkType)) && b.ergoTree == gateTree)
  }

  def proofOfSpendBoxes(ctx: BlockchainContext, mempool: MempoolOptions): Seq[IndexedBox] = {
    val gateTree = contracts(ctx).gate.ergoTreeHex
    nodeApi
      .unspentBoxesByTokenId(LFSMHelpers.getCollatToken(ctx.getNetworkType).toString, Paging.all(config.queueScanLimit),
        SortDirection.Asc, mempool)
      .getOrElse(Seq.empty[IndexedBox])
      .filter(b => carriesOne(b, LFSMHelpers.getCollatToken(ctx.getNetworkType)) &&
        b.ergoTree == gateTree &&
        b.box.additionalRegisters.ordered.size == 1)
  }

  /**
   * Every unspent box carrying `tokenId`, one page at a time to exhaustion.
   *
   * Only for the duplicate-key check, where a partial answer is worse than none. Pages are handed to
   * `consume` and dropped rather than accumulated, because the queue can run to thousands of boxes
   * and the callers only want a few bytes out of each. The hot paths stay capped.
   */
  def scanByToken(ctx: BlockchainContext, tokenId: ErgoId, mempool: MempoolOptions)
                 (consume: Seq[IndexedBox] => Unit): Unit = {
    var seen = 0
    var paging = Paging(0, EmissionTransactions.ScanPageSize)
    var exhausted = false
    val started = System.nanoTime()
    while (!exhausted && seen < EmissionTransactions.MaxScannedBoxes) {
      require(System.nanoTime() - started < state.synchronization.CompleteMempool.MaxWalkNanos,
        "lender exclusion scan exceeded its deadline")
      nodeApi.unspentBoxesByTokenId(tokenId.toString, paging, SortDirection.Asc, mempool) match {
        case Success(page) =>
          require(page.size <= paging.limit, "lender exclusion page exceeded its limit")
          consume(page)
          seen += page.size
          exhausted = page.size < paging.limit
          paging = paging.next
        case Failure(ex) =>
          throw new IllegalStateException(s"Incomplete lender exclusion scan for $tokenId", ex)
      }
    }
    require(exhausted, "lender exclusion scan reached its resource ceiling")
  }

  /** R5 of a queue or collateral box, as the hashed prop bytes the active set is keyed by. */
  def lenderKeyOf(b: IndexedBox): Option[Array[Byte]] =
    Try(lenderEntry(b.box.registerValues(1).getValue.asInstanceOf[SigmaProp])).toOption

  /** R4 of a proof-of-spend box: the identity it retires. */
  def retiringKey(b: IndexedBox): Option[Array[Byte]] =
    Try(b.box.registerValues.head.getValue.asInstanceOf[Coll[Byte]].toArray).toOption

  def queuePosition(regs: Seq[ErgoValue[_]]): Option[Long] =
    if (regs.size >= 4) Try(regs(3).getValue.asInstanceOf[Long]).toOption else None

  def carriesOne(b: IndexedBox, tokenId: ErgoId): Boolean =
    b.assets.headOption.exists(a => a.tokenId == tokenId.toString && a.amount == 1L)

  /**
   * The context extension every emission spend carries, attached in the ONLY order that survives
   * the trip to the node.
   *
   * The extension is part of `messageToSign` and its serializer walks the map in iteration order.
   * Signing uses a Scala `Map` (insertion order at four entries or fewer); sending copies into a
   * `java.util.HashMap` keyed by the decimal id, and the JSON is written in that hash order. So
   * attaching in written order signs one byte string and asks the node to verify another. Attaching
   * in the HashMap's own order makes both agree. Pinned by `ContextExtensionOrderSpec`.
   */
  private def withEmissionVars(ctx: BlockchainContext,
                               em: InputUTXO,
                               op: Byte,
                               slotIdx: Option[Int] = None,
                               lenderGE: Option[ErgoValue[_]] = None): InputUTXO = {
    val c = contracts(ctx)
    val vars: Seq[(Byte, ErgoValue[_])] =
      Seq[(Byte, ErgoValue[_])](
        0.toByte -> ErgoValue.of(op),
        64.toByte -> bytesValue(c.emission.valueBytes),
        65.toByte -> bytesValue(c.enforcer.valueBytes)) ++
        slotIdx.map(i => 1.toByte -> ErgoValue.of(i)).toSeq ++
        lenderGE.map(ge => 2.toByte -> ge).toSeq

    val probe = new java.util.HashMap[String, String](vars.size)
    vars.foreach { case (id, _) => probe.put(id.toString, "") }
    val wireOrder = probe.keySet().asScala.toSeq.map(_.toByte)

    wireOrder.foldLeft(em)((acc, id) => acc.withCtxVar(id, vars.find(_._1 == id).get._2))
  }

  private def bytesValue(bytes: Array[Byte]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(bytes), scalaByteType)

  private def lenderSetValue(entries: Seq[Array[Byte]]): ErgoValue[_] =
    ErgoValue.of(Colls.fromArray(entries.map(e => Colls.fromArray(e)).toArray),
      ErgoType.collType(scalaByteType))

  private def litRewardsValue(pub: Long, founderSplit: Seq[(Array[Byte], Long)]): ErgoValue[_] = {
    val entries: Array[(Coll[Byte], Long)] =
      founderSplit.map { case (key, amount) => (Colls.fromArray(key), amount) }.toArray
    ErgoValue.pairOf(
      ErgoValue.of(pub),
      ErgoValue.of(Colls.fromArray(entries),
        ErgoType.pairType(ErgoType.collType(scalaByteType), scalaLongType)))
  }
}

object EmissionTransactions {

  /** Page size for the exhaustive scans behind the duplicate-key check. */
  private[transactions] final val ScanPageSize = 500

  /** Hard ceiling on those scans, so a pathological queue cannot stall a pass indefinitely. */
  private[transactions] final val MaxScannedBoxes = 10000

  /**
   * What this miner's own block does with a queue walk planned from confirmed state.
   *
   * A Clear in reach takes the whole walk and replaces every pending emission spend, since it pays
   * this miner the forfeited box and nothing else can move a duplicate; any Activates in that walk
   * are held for the block, so the funded pass sends only Clears. A pending spend leaves the queue
   * to the mempool, asking for the funded pass when the chain is joins alone. Otherwise the
   * candidate holds the head's Activates, up to `activateCap`, for the first block it carries them
   * in, and hands them to the funded pass if the same head is still there a block later.
   *
   * @param fundedOwns a funded pass is broadcasting Activates, or this block's were handed over
   */
  def chooseCandidate(steps: Vector[QueueStep],
                      pending: Boolean,
                      pendingIds: Seq[String],
                      headAdvanced: Boolean,
                      activateCap: Int,
                      confirmedHead: Long,
                      blockHeight: Int,
                      hold: Option[QueueHold],
                      fundedOwns: Boolean): CandidateQueue = {
    def none(driveFunded: Boolean) = CandidateQueue(Vector.empty, Set.empty, driveFunded, hold)
    if (steps.exists(_.isInstanceOf[ClearStep]))
      CandidateQueue(steps, pendingIds.toSet, driveFunded = false,
        if (steps.exists(_.isInstanceOf[ActivateStep])) Some(QueueHold(confirmedHead, blockHeight)) else hold)
    else if (pending) none(driveFunded = steps.nonEmpty && !headAdvanced)
    else if (fundedOwns) none(driveFunded = false)
    else if (hold.exists(h => h.head == confirmedHead && h.since < blockHeight)) none(driveFunded = steps.nonEmpty)
    else {
      val carried = steps.take(activateCap)
      if (carried.isEmpty) none(driveFunded = false)
      else CandidateQueue(carried, Set.empty, driveFunded = false,
        Some(hold.filter(_.head == confirmedHead).getOrElse(QueueHold(confirmedHead, blockHeight))))
    }
  }
}
