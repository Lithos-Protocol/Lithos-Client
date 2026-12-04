package transactions.batching.arb

import node.MutationConversions._
import node.model.{NodeBox, NodeTransaction}
import node.rest.NodeCodecs
import org.ergoplatform.appkit.BlockchainContext
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import support.LDNodeFixtures
import transactions.batching.ergodex.ErgoDexExecution
import transactions.candidate.BlockTxMessages.CandidateTx
import transactions.candidate.{CandidateBundle, CapitalOrigin}
import work.lithos.mutations.UTXO

import scala.concurrent.duration._

/**
 * Cycles built for one block and signed against the real pool contracts: every leg of every cycle here passed
 * its pool's script, so a cycle that builds is one that contract accepts. These pin the bundle each cycle
 * becomes, the stake returned whole, the profit's output, which pool box each leg spends when the batchers
 * have moved it, and the package parents a cycle has to name.
 */
class ArbCyclesSpec extends AnyFlatSpec with Matchers with MockitoSugar {
  import ArbFixtures._

  private val (nodeContext, _, wallet) = support.FakeNodeContext(mock[node.NodeApi], numAddresses = 1)
  private val height = 1908201
  private val stakeValue = 10 * Erg + ArbLeg.MinCarryValue

  private def build(ctx: BlockchainContext, index: ArbIndex, stake: NodeBox, basis: ArbBasis = ArbBasis.Empty,
                    slots: Int = 8, reserve: String => Boolean = _ => true): Vector[CandidateBundle] =
    ArbCycles.build(ctx, wallet, index, basis, Some(stake), Seq.empty, 1000000L, height, slots,
      stake.value - ArbLeg.MinCarryValue, 1000000L, wallet.contract, Deadline.now + 1.minute, Deadline.now + 1.minute,
      reserve)

  private def decoded(tx: CandidateTx): NodeTransaction =
    NodeCodecs.transaction(new com.google.gson.JsonParser().parse(tx.json).getAsJsonObject)

  private def legs(bundle: CandidateBundle): Vector[NodeTransaction] = bundle.members.map(decoded)

  /**
   * Every input a bundle spends that a transaction outside it created, among the basis and the bundles before
   * it, is named as a package parent; otherwise admission could keep the cycle and drop what it spends.
   */
  private def parentsDeclared(bundles: Seq[CandidateBundle], basis: Seq[CandidateBundle] = Seq.empty): Unit = {
    var creators = basis.flatMap(_.members).flatMap(tx => scala.util.Try(decoded(tx)).toOption.toSeq)
      .flatMap(tx => tx.outputs.map(_.boxId -> tx.id)).toMap
    bundles.foreach { bundle =>
      val own = bundle.members.map(_.id).toSet
      val outside = bundle.members.flatMap(_.inputIds).flatMap(creators.get).filterNot(own.contains).toSet
      bundle.packageParents.toSet shouldBe outside
      creators ++= legs(bundle).flatMap(tx => tx.outputs.map(_.boxId -> tx.id))
    }
  }

  /**
   * The shape every cycle bundle has, whatever its pools: checked field by field off the signed bodies.
   *
   * @param kind      what every leg is named in the block package: a cycle through any LithosDex pool is apart
   * @param stakeTree the script the stake came from, where every carry and the returned stake must sit
   */
  private def checkCycle(bundle: CandidateBundle, stakeIn: String, poolBoxes: Seq[String], kind: String,
                         stakeTree: String = wallet.contract.ergoTreeHex): Unit = {
    val txs = legs(bundle)
    txs.size shouldBe poolBoxes.size
    bundle.members.map(_.kind) shouldBe Vector.fill(txs.size)(kind)
    txs.zip(poolBoxes).foreach { case (tx, pool) => tx.inputs.head.boxId shouldBe pool }
    txs.head.inputs.map(_.boxId).tail shouldBe Seq(stakeIn)
    txs.sliding(2).foreach {
      case Seq(a, b) => b.inputs(1).boxId shouldBe a.outputs(1).boxId
      case _ => ()
    }
    txs.foreach(_.outputs(1).ergoTree shouldBe stakeTree)
    val last = txs.last
    last.outputs.size shouldBe 3
    last.outputs(1).value shouldBe stakeValue
    last.outputs(1).assets shouldBe empty
    val profit = last.outputs(2)
    profit.ergoTree shouldBe wallet.contract.ergoTreeHex
    profit.value should be >= 1000000L
    bundle.capital.map(c => (c.origin, c.outputId, c.value, c.parentTxId)) shouldBe
      Seq((CapitalOrigin.Arbitrage, profit.boxId, profit.value, last.id))
    // Fee-less: no leg has a fee output, and every nanoERG of profit came out of the pools the cycle went through
    txs.init.foreach(_.outputs.size shouldBe 2)
    txs.map(tx => tx.outputs.head.value).sum - poolValues(txs) shouldBe -profit.value
  }

  /** What each leg's pool held before it, read from the inputs' boxes as this spec built them. */
  private var spentValues = Map.empty[String, Long]
  private def remember(boxes: NodeBox*): Unit = spentValues ++= boxes.map(b => b.boxId -> b.value)
  private def poolValues(txs: Seq[NodeTransaction]): Long = txs.map { tx =>
    val id = tx.inputs.head.boxId
    spentValues.getOrElse(id, txs.flatMap(_.outputs).find(_.boxId == id).map(_.value)
      .getOrElse(fail(s"no value known for pool box $id")))
  }.sum

  private def pair(ctx: BlockchainContext, token: Int = 101, nfts: (Int, Int) = (1, 2)): (NodeBox, NodeBox) = {
    val cheap = nativePool(ctx, id(nfts._1), id(token), 1000 * Erg, 1000000000000L)
    val dear = nativePool(ctx, id(nfts._2), id(token), 1100 * Erg, 1000000000000L)
    remember(cheap, dear)
    cheap -> dear
  }

  "A pair" should "buy where the token is cheap and sell where it is dear, in one bundle signed against both pools" in {
    nodeContext.getClient.execute { ctx =>
      val (cheap, dear) = pair(ctx)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val bundles = build(ctx, index(ctx, Seq(cheap, dear)), stake, slots = 2)
      bundles.size shouldBe 1
      checkCycle(bundles.head, stake.boxId, Seq(cheap.boxId, dear.boxId), ArbKind.ErgoDexCycle)
      bundles.head.packageParents shouldBe empty
    }
  }

  "A cycle started from the arb address" should "keep every carry and the returned stake there, signed by the wallet's key, with the profit apart" in {
    nodeContext.getClient.execute { ctx =>
      val canonical = canonicalPool(ctx, 100000 * Erg, 10000000000000L)
      val rsn = nativePool(ctx, id(3), Rsn, 2000 * Erg, 10000L)
      remember(canonical, litRsnPool, rsn)
      val stake = arbStakeBox(ctx, wallet, stakeValue)
      val arbTree = stakeContract(wallet).ergoTreeHex
      stake.ergoTree shouldBe arbTree
      arbTree should not be wallet.contract.ergoTreeHex
      val bundles = build(ctx, index(ctx, Seq(canonical, litRsnPool, rsn)), stake, slots = 3)
      bundles.size shouldBe 1
      // Three legs, so two carries hold tokens on the way; each is at the arb address, never at the wallet's
      checkCycle(bundles.head, stake.boxId, Seq(canonical.boxId, litRsnPool.boxId, rsn.boxId), ArbKind.LithosDexCycle,
        arbTree)
      val txs = legs(bundles.head)
      txs.init.foreach(_.outputs(1).assets should not be empty)
      txs.flatMap(_.outputs).filter(_.ergoTree == wallet.contract.ergoTreeHex).map(_.boxId) shouldBe
        Seq(txs.last.outputs(2).boxId)
    }
  }

  "Two cycles from the arb address" should "run on one stake, the second spending the box the first returned there" in {
    nodeContext.getClient.execute { ctx =>
      val (p1, p2) = pair(ctx, 101, (1, 2))
      val (q1, q2) = pair(ctx, 102, (11, 12))
      val stake = arbStakeBox(ctx, wallet, stakeValue)
      val arbTree = stakeContract(wallet).ergoTreeHex
      val bundles = build(ctx, index(ctx, Seq(p1, p2, q1, q2)), stake, slots = 4)
      bundles.size shouldBe 2
      val first = legs(bundles.head)
      checkCycle(bundles.head, stake.boxId, first.map(_.inputs.head.boxId), ArbKind.ErgoDexCycle, arbTree)
      checkCycle(bundles(1), first.last.outputs(1).boxId, legs(bundles(1)).map(_.inputs.head.boxId), ArbKind.ErgoDexCycle,
        arbTree)
      parentsDeclared(bundles)
    }
  }

  "A triangle through the LIT hub" should "sign through ERG:LIT, the LIT/RSN token pool and an ErgoDEX RSN pool" in {
    nodeContext.getClient.execute { ctx =>
      val canonical = canonicalPool(ctx, 100000 * Erg, 10000000000000L)
      val rsn = nativePool(ctx, id(3), Rsn, 2000 * Erg, 10000L)
      remember(canonical, litRsnPool, rsn)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val idx = index(ctx, Seq(canonical, litRsnPool, rsn))
      idx.routes.map(_.hops.size).distinct shouldBe Vector(3)
      val bundles = build(ctx, idx, stake, slots = 3)
      bundles.size shouldBe 1
      checkCycle(bundles.head, stake.boxId, Seq(canonical.boxId, litRsnPool.boxId, rsn.boxId), ArbKind.LithosDexCycle)
    }
  }

  "A four-leg cycle" should "sign through all four pool kinds" in {
    nodeContext.getClient.execute { ctx =>
      val a = nativePool(ctx, id(4), id(104), 1000 * Erg, 1000000000000L)
      val aRsn = tokenPool(ctx, id(5), id(104), Rsn, 10000000000000L, 100000L)
      val canonical = canonicalPool(ctx, 100000 * Erg, 10000000000000L)
      remember(a, aRsn, canonical, litRsnPool)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val idx = index(ctx, Seq(a, aRsn, litRsnPool, canonical))
      idx.routes.map(_.hops.size).distinct shouldBe Vector(4)
      idx.pools.values.map(_.pool.kind).toSet shouldBe Set(ArbPoolKind.ErgoDexNative, ArbPoolKind.ErgoDexToken,
        ArbPoolKind.LithosDexNative, ArbPoolKind.LithosDexToken)
      val bundles = build(ctx, idx, stake, slots = 4)
      bundles.size shouldBe 1
      checkCycle(bundles.head, stake.boxId, Seq(a.boxId, aRsn.boxId, litRsnPool.boxId, canonical.boxId),
        ArbKind.LithosDexCycle)
    }
  }

  "A cycle's kind" should "be arb through ErgoDEX pools of either shape, and arb-lithosdex with any LithosDex pool" in {
    nodeContext.getClient.execute { ctx =>
      val native = entry(ctx, nativePool(ctx, id(4), id(104), 1000 * Erg, 1000000000000L)).pool
      val token = entry(ctx, tokenPool(ctx, id(5), id(104), Rsn, 10000000000000L, 100000L)).pool
      val ld = entry(ctx, canonicalPool(ctx, 100000 * Erg, 10000000000000L)).pool
      val ldToken = entry(ctx, litRsnPool).pool
      Seq(native, token, ld, ldToken).map(_.kind) shouldBe Seq(ArbPoolKind.ErgoDexNative, ArbPoolKind.ErgoDexToken,
        ArbPoolKind.LithosDexNative, ArbPoolKind.LithosDexToken)
      ArbKind.cycle(Seq(native, token)) shouldBe ArbKind.ErgoDexCycle
      ArbKind.cycle(Seq(native, ld)) shouldBe ArbKind.LithosDexCycle
      ArbKind.cycle(Seq(token, ldToken, native)) shouldBe ArbKind.LithosDexCycle
      // The block package and the web panel read these exact strings
      Seq(ArbKind.ErgoDexCycle, ArbKind.LithosDexCycle, ArbKind.MachinaFill, ArbKind.Grid) shouldBe
        Seq("arb", "arb-lithosdex", "arb-machina", "arb-grid")
    }
  }

  "A LithosDex ERG pool at its 0.01 ERG floor" should "never be priced into a cycle that takes ERG out of it" in {
    nodeContext.getClient.execute { ctx =>
      val (ergoDexBbc, lithosDexBbc) = bbcPools
      val ld = entry(ctx, lithosDexBbc).pool
      ld.kind shouldBe ArbPoolKind.LithosDexNative
      lithosDexBbc.value shouldBe lithosdex.LDHelpers.MIN_RENT + 1
      ld.swap(1000000000L, xIn = false) shouldBe None
      ld.quote(1000000000L, xIn = false) shouldBe 0L
      // ERG in only raises the box, so that side still trades
      ld.swap(Erg / 100, xIn = true) should not be empty
      // Live on mainnet, the stage priced this pair and the pool's contract refused its second leg every round
      val idx = index(ctx, Seq(ergoDexBbc, lithosDexBbc))
      val pair = idx.routes.find(r => r.hops == Vector(ArbHop(ergoDexBbc.assets.head.tokenId, xIn = true),
        ArbHop(lithosDexBbc.assets.head.tokenId, xIn = false))).get
      ArbSearch.best(pair, states(idx), 10 * Erg) shouldBe None
      var offered = 0
      ArbSearch.select(idx.routes, states(idx), 10 * Erg, 1000000L, 8, Deadline.now + 1.minute) { _ =>
        offered += 1
        true
      }
      offered shouldBe 0
    }
  }

  it should "take out as much ERG as leaves the box over the floor, and the contract refuses one unit more" in {
    nodeContext.getClient.execute { ctx =>
      // 2,000,000 nanoERG of room over the floor
      val box = canonicalPool(ctx, lithosdex.LDHelpers.MIN_RENT + 2000000L, 10000000000000L)
      val pool = entry(ctx, box).pool.asInstanceOf[LithosDexArbPool]
      def out(in: Long): Long = pool.state.simSwap(in, ergIn = false).amountOut
      // The least LIT whose swap would take the box to the floor or under it
      var (lo, hi) = (1L, 10000000000000L)
      while (lo < hi) { val mid = lo + (hi - lo) / 2; if (out(mid) >= 2000000L) hi = mid else lo = mid + 1 }
      val over = lo
      pool.swap(over, xIn = false) shouldBe None
      val edge = pool.swap(over - 1, xIn = false).get
      edge.after.asInstanceOf[LithosDexArbPool].state.boxValue should be > lithosdex.LDHelpers.MIN_RENT

      def carry(lit: Long) = LDNodeFixtures.nodeBox(ctx, UTXO(wallet.contract, Erg,
        Seq(work.lithos.mutations.Token(org.ergoplatform.sdk.ErgoId.create(Lit), lit))), 0, id(902)).toInputUTXO(ctx)
      val input = box.toInputUTXO(ctx)
      ArbLeg.build(ctx, wallet, edge, input, Seq(carry(over - 1)), wallet.contract, height) should not be null
      // Built past the check, so the pool's own contract is what refuses it
      val q = pool.state.simSwap(over, ergIn = false)
      val crossing = ArbSwap(pool, over, xIn = false, q.amountOut, pool.copy(state = pool.state.afterSwap(q)))
      val refused = scala.util.Try(ArbLeg.build(ctx, wallet, crossing, input, Seq(carry(over)), wallet.contract, height))
      refused.isFailure shouldBe true
      refused.failed.get.getMessage should include("Script reduced to false")
    }
  }

  "The shipped arb budget" should "hold a leg of the costliest kind in every slot" in {
    nodeContext.getClient.execute { ctx =>
      val a = nativePool(ctx, id(4), id(104), 1000 * Erg, 1000000000000L)
      val aRsn = tokenPool(ctx, id(5), id(104), Rsn, 10000000000000L, 100000L)
      val canonical = canonicalPool(ctx, 100000 * Erg, 10000000000000L)
      // From the arb address, as the stage builds: its script costs more to check than a plain key's
      val bundle = build(ctx, index(ctx, Seq(a, aRsn, litRsnPool, canonical)), arbStakeBox(ctx, wallet, stakeValue),
        slots = 4).head
      val limits = configs.CandidateConfig.Default.limitsFor(configs.CandidateSourceConfig.Arb)
      // One leg through each pool kind, so the dearest of the four bounds any leg
      bundle.members.size shouldBe 4
      info(s"dearest cycle leg: cost ${bundle.members.map(_.cost).max}, ${bundle.members.map(_.sizeBytes).max} bytes")
      limits.maxTxs.toLong * bundle.members.map(_.cost).max should be <= limits.maxCost
      limits.maxTxs.toLong * bundle.members.map(_.sizeBytes.toLong).max should be <= limits.maxBytes
    }
  }

  it should "hold a Machina fill through LithosDex, and a token/token grid's legs, in every slot" in {
    import support.MachinaFixtures._
    nodeContext.getClient.execute { ctx =>
      val limits = configs.CandidateConfig.Default.limitsFor(configs.CandidateSourceConfig.Arb)
      def held(what: String, members: Seq[CandidateTx]): Unit = withClue(what) {
        members should not be empty
        info(s"$what: cost ${members.map(_.cost).max}, ${members.map(_.sizeBytes).max} bytes")
        limits.maxTxs.toLong * members.map(_.cost).max should be <= limits.maxCost
        limits.maxTxs.toLong * members.map(_.sizeBytes.toLong).max should be <= limits.maxBytes
      }
      // A selling limit order through the LithosDex ERG/FAKU pool, priced so it leaves a gap
      val order = transactions.batching.ergodex.MachinaOrder.parse(limitSellOrder).get
      val ld = lithosDexFakuPoolAt(ctx, order.ask.get * 1.5)
      val ldEntry = entry(ctx, ld)
      val fill = ArbCycles.build(ctx, wallet, ArbDiscovery.index(height - 1, Seq(ldEntry)).copy(parsed =
        Map(ldEntry.nft -> ldEntry)), ArbBasis.Empty,
        None, Seq(order.routedThrough(ld.assets.head.tokenId)), 1000000L, height, 8, 0L, 1000000L, wallet.contract,
        Deadline.now + 1.minute, Deadline.now + 1.minute, _ => true)
      held("Machina fill through LithosDex", fill.flatMap(_.members))
      // The open grid, funded so its child can exist, through the FAKU token pool and sold through FAKU's ERG pool
      val gridBox = tokenGridOrder.copy(value = 1000000L)
      val grid = transactions.batching.ergodex.MachinaOrder.parseTokenGrid(
        gridBox.copy(boxId = gridBox.toInputUTXO(ctx).id.toString)).get
      val pools = Seq(fakuCigPool, fakuErgoDexPool).map(entry(ctx, _))
      val stake = arbStakeBox(ctx, wallet, stakeValue)
      val legs = ArbCycles.build(ctx, wallet, ArbDiscovery.index(height - 1, pools).copy(parsed =
        pools.map(e => e.nft -> e).toMap), ArbBasis.Empty, Some(stake), Seq(grid), 1000000L, height, 8,
        stake.value - ArbLeg.MinCarryValue, 1000000L, wallet.contract, Deadline.now + 1.minute,
        Deadline.now + 1.minute, _ => true)
      legs.flatMap(_.members).map(_.kind) shouldBe Vector(ArbKind.Grid, ArbKind.Grid)
      held("token/token grid legs", legs.flatMap(_.members))
    }
  }

  it should "hold its share of ErgoDEX CL legs, which carry the swap script, with every other slot at a grid leg" in {
    import support.MachinaFixtures._
    nodeContext.getClient.execute { ctx =>
      val limits = configs.CandidateConfig.Default.limitsFor(configs.CandidateSourceConfig.Arb)
      // The token/token grid's legs, the dearest legs but CL ones
      val gridBox = tokenGridOrder.copy(value = 1000000L)
      val grid = transactions.batching.ergodex.MachinaOrder.parseTokenGrid(
        gridBox.copy(boxId = gridBox.toInputUTXO(ctx).id.toString)).get
      val gridPools = Seq(fakuCigPool, fakuErgoDexPool).map(entry(ctx, _))
      val gridStake = arbStakeBox(ctx, wallet, stakeValue)
      val gridCost = ArbCycles.build(ctx, wallet, ArbDiscovery.index(height - 1, gridPools).copy(parsed =
        gridPools.map(e => e.nft -> e).toMap), ArbBasis.Empty, Some(gridStake), Seq(grid), 1000000L, height, 8,
        gridStake.value - ArbLeg.MinCarryValue, 1000000L, wallet.contract, Deadline.now + 1.minute,
        Deadline.now + 1.minute, _ => true).flatMap(_.members).map(_.cost).max
      val box = ClFixtures.ergRsv
      val cl = ErgoDexClArbPool.read(box, ClFixtures.config(ctx)).get
      val rsv = 100000000L
      val pool = nativePool(ctx, id(330), cl.y.tokenId.get, (rsv / cl.marginal(xIn = true) * 1.2).toLong, rsv)
      val stake = arbStakeBox(ctx, wallet, stakeValue)
      val clLegs = ArbCycles.build(ctx, wallet, ArbDiscovery.index(height - 1, Seq(entry(ctx, pool),
        ArbPoolEntry(cl, box))), ArbBasis.Empty, Some(stake), Seq.empty, 1000000L, height, 8,
        stake.value - ArbLeg.MinCarryValue, 1000000L, wallet.contract, Deadline.now + 1.minute,
        Deadline.now + 1.minute, _ => true).flatMap(_.members).filter(_.inputIds.contains(box.boxId))
      clLegs.size shouldBe 1
      info(s"CL leg: cost ${clLegs.head.cost}, ${clLegs.head.sizeBytes} bytes; grid leg $gridCost")
      clLegs.head.cost should be > gridCost
      (limits.maxTxs - ArbCycles.MaxCostlyLegs).toLong * gridCost + ArbCycles.MaxCostlyLegs.toLong * clLegs.head.cost should be <=
        limits.maxCost
      limits.maxTxs.toLong * clLegs.head.sizeBytes.toLong should be <= limits.maxBytes
    }
  }

  "Two cycles" should "run on one stake, the second spending the stake the first returned" in {
    nodeContext.getClient.execute { ctx =>
      val (p1, p2) = pair(ctx, 101, (1, 2))
      val (q1, q2) = pair(ctx, 102, (11, 12))
      val stake = stakeBox(ctx, wallet, stakeValue)
      val reserved = Vector.newBuilder[String]
      val bundles = build(ctx, index(ctx, Seq(p1, p2, q1, q2)), stake, slots = 4, reserve = { id => reserved += id; true })
      bundles.size shouldBe 2
      val first = legs(bundles.head)
      checkCycle(bundles.head, stake.boxId, first.map(_.inputs.head.boxId), ArbKind.ErgoDexCycle)
      checkCycle(bundles(1), first.last.outputs(1).boxId, legs(bundles(1)).map(_.inputs.head.boxId), ArbKind.ErgoDexCycle)
      bundles.map(legs(_).last.outputs(1).boxId) shouldBe reserved.result()
      bundles(1).packageParents shouldBe Seq(bundles.head.members.last.id)
      parentsDeclared(bundles)
      CandidateBundle.admit(bundles, 8)._1.size shouldBe 2
      CandidateBundle.admit(bundles.tail, 8)._1 shouldBe empty
    }
  }

  "Cycles sharing a pool" should "spend the box the earlier cycle left, at the state it left" in {
    nodeContext.getClient.execute { ctx =>
      val (cheap, dear) = pair(ctx)
      val dear2 = nativePool(ctx, id(7), id(101), 1080 * Erg, 1000000000000L)
      remember(dear2)
      val stake = stakeBox(ctx, wallet, 100 * Erg + ArbLeg.MinCarryValue)
      val bundles = ArbCycles.build(ctx, wallet, index(ctx, Seq(cheap, dear, dear2)), ArbBasis.Empty, Some(stake),
        Seq.empty, 1000000L, height, 4, 100 * Erg, 1000000L, wallet.contract, Deadline.now + 1.minute,
        Deadline.now + 1.minute, _ => true)
      bundles.size shouldBe 2
      val firstOuts = legs(bundles.head).flatMap(_.outputs).map(_.boxId).toSet
      val shared = legs(bundles(1)).map(_.inputs.head.boxId).filter(firstOuts.contains)
      shared should not be empty
      Seq(cheap, dear, dear2).map(_.boxId).foreach { confirmed =>
        bundles.flatMap(_.members).count(_.inputIds.contains(confirmed)) should be <= 1
      }
      parentsDeclared(bundles)
    }
  }

  /** A batcher's run that swaps `amount` nanoERG into `pool` for its token, signed as the ErgoDEX batcher would sign one. */
  private def batcherRun(ctx: BlockchainContext, pool: NodeBox, amount: Long): CandidateBundle = {
    val state = entry(ctx, pool).pool
    val swap = state.swap(amount, xIn = true).get
    val funding = LDNodeFixtures.nodeBox(ctx, UTXO(wallet.contract, amount + 5 * Erg), 0, id(901)).toInputUTXO(ctx)
    val tx = ArbLeg.build(ctx, wallet, swap, pool.toInputUTXO(ctx), Seq(funding), wallet.contract, height)
    CandidateBundle(Vector(CandidateTx.signed(tx, ErgoDexExecution.Kind)))
  }

  "A cycle through a pool a batcher ran" should "build on the batcher's last successor and name its run as a parent" in {
    nodeContext.getClient.execute { ctx =>
      val (cheap, dear) = pair(ctx)
      val run = batcherRun(ctx, cheap, 2 * Erg)
      val successor = decoded(run.members.head).outputs.head
      remember(successor)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val bundles = build(ctx, index(ctx, Seq(cheap, dear)), stake, ArbBasis.of(Seq(run)), slots = 2)
      bundles.size shouldBe 1
      checkCycle(bundles.head, stake.boxId, Seq(successor.boxId, dear.boxId), ArbKind.ErgoDexCycle)
      bundles.flatMap(_.members).flatMap(_.inputIds) should not contain cheap.boxId
      bundles.head.packageParents shouldBe Seq(run.members.head.id)
      parentsDeclared(bundles, Seq(run))
      CandidateBundle.admit(run +: bundles, 8)._1.size shouldBe 2
      CandidateBundle.admit(bundles, 8)._1 shouldBe empty
      CandidateBundle.admit(bundles, 8, packageTxs = Set(run.members.head.id))._1.size shouldBe 1
    }
  }

  it should "leave a pool alone when a batcher spent its box and left no successor that reads" in {
    nodeContext.getClient.execute { ctx =>
      val (cheap, dear) = pair(ctx)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val opaque = CandidateBundle(Vector(CandidateTx("ee" * 32, "{}", "lithosdex-batch", Set(dear.boxId))))
      build(ctx, index(ctx, Seq(cheap, dear)), stake, ArbBasis.of(Seq(opaque)), slots = 2) shouldBe empty
      build(ctx, index(ctx, Seq(cheap, dear)), stake, slots = 2).size shouldBe 1
    }
  }

  "No cycle" should "be built on a stake a batcher's bundle spends" in {
    nodeContext.getClient.execute { ctx =>
      val (cheap, dear) = pair(ctx)
      val stake = stakeBox(ctx, wallet, stakeValue)
      val opaque = CandidateBundle(Vector(CandidateTx("ee" * 32, "{}", "ergodex-batch", Set(stake.boxId))))
      build(ctx, index(ctx, Seq(cheap, dear)), stake, ArbBasis.of(Seq(opaque)), slots = 2) shouldBe empty
    }
  }

  it should "be offered when the wallet will not hold its stake output, nor any built on it" in {
    nodeContext.getClient.execute { ctx =>
      val (p1, p2) = pair(ctx, 101, (1, 2))
      val (q1, q2) = pair(ctx, 102, (11, 12))
      val stake = stakeBox(ctx, wallet, stakeValue)
      val idx = index(ctx, Seq(p1, p2, q1, q2))
      build(ctx, idx, stake, slots = 4, reserve = _ => false) shouldBe empty
      var asked = 0
      val firstOnly = build(ctx, idx, stake, slots = 4, reserve = { _ => asked += 1; asked == 1 })
      firstOnly.size shouldBe 1
      asked shouldBe 2
    }
  }
}
