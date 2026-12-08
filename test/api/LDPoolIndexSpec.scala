package api

import akka.actor.ActorSystem
import akka.testkit.{TestKit, TestProbe}
import configs.VerifiedPool
import lithosdex.LDGenesisBuilder.{N2TSeed, T2TSeed}
import lithosdex.contracts.{LDContracts, LDT2TContracts}
import lithosdex.v2.{LD2Custody, LD2Genesis, LD2Scripts}
import lithosdex.{LDGenesisBuilder, LDHelpers, LDLiquidityPool}
import node.MutationConversions._
import node.NodeApi
import node.model._
import org.ergoplatform.appkit.{BlockchainContext, ErgoValue, NetworkType, Parameters}
import org.ergoplatform.appkit.scalaapi.{scalaByteType, scalaLongType}
import org.ergoplatform.sdk.ErgoId
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{spy, times, verify, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import sigma.Colls
import support.{ChainFixtures, FakeNodeContext, LDNodeFixtures}
import transactions.batching.lithosdex.DexContracts
import transactions.batching.tracking.{TrackedPools, TrackerFixtures}
import work.lithos.mutations.{Token, UTXO}

import scala.util.{Failure, Success}

/**
 * The pool index against a mocked node holding ERG:LIT, an unverified ERG/token pool and a token/token pool,
 * each as `LDGenesisBuilder` creates them: which pools it lists, how it marks them, what a genesis it cannot
 * check reports, and that a genesis is read once.
 */
class LDPoolIndexSpec extends TestKit(ActorSystem("ld-pool-index-spec")) with AnyFlatSpecLike with Matchers
  with BeforeAndAfterAll with MockitoSugar {

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val Tip = 200000
  private val lit = LDContracts(NetworkType.MAINNET)
  private val n2t = LDContracts(ErgoId.create("a1" * 32), ErgoId.create("a2" * 32), ErgoId.create("a3" * 32),
    NetworkType.MAINNET)
  private val t2t = LDT2TContracts(ErgoId.create("b1" * 32), ErgoId.create("b2" * 32), ErgoId.create("b3" * 32))
  private val tokenA = ErgoId.create("c1" * 32)
  private val tokenB = ErgoId.create("c2" * 32)
  private val n2tGenesisTx = "d1" * 32
  private val t2tGenesisTx = "d2" * 32
  private val litId = LDHelpers.getTokenY(NetworkType.MAINNET)

  /**
   * @param vaultApart     the ERG/token pool's vault was not created in its genesis transaction
   * @param provMintedMore the ERG/token pool's provision token was minted beyond what the pool holds
   * @param genesisFails   the node cannot answer the ERG/token pool's token lookups
   * @param forged         the token/token pool names another deployment's guard
   */
  private class Fixture(vaultApart: Boolean = false, provMintedMore: Boolean = false, genesisFails: Boolean = false,
                        forged: Boolean = false, creator: Option[String] = None) {
    val api: NodeApi = mock[NodeApi]
    val (nodeContext, _, _) = FakeNodeContext(api, numAddresses = 1)

    private def indexed(box: NodeBox, height: Int = 100) = IndexedBox(box, "", height, 1L)
    private def tx(id: String, outs: NodeBox*) =
      IndexedTransaction(id, Seq.empty, Seq.empty, outs.map(indexed(_)), 100, 10, "ff" * 32, 0L, 0, 1L, 100)

    val (litPool, litVault, n2tPool, n2tVault, t2tPool, t2tVault) = nodeContext.getClient.execute { ctx: BlockchainContext =>
      def zero = org.ergoplatform.appkit.ErgoValue.of(BigInt(0).bigInteger)
      val litPoolBox = LDNodeFixtures.nodeBox(ctx, UTXO(lit.liquidityPool, 30L * Parameters.OneErg,
        Seq(Token(lit.poolNFT, 1L), Token(litId, 3000000000L), Token(lit.provToken, LDHelpers.PROV_TOKEN_SUPPLY)),
        LDGenesisBuilder.poolRegisters(LDHelpers.GENESIS_FEE_PARAMS.toSeq)), index = 8, txId = "e1" * 32)
      val litVaultBox = LDNodeFixtures.nodeBox(ctx, UTXO(lit.feeVault, LDHelpers.VAULT_MIN, Seq(Token(lit.vaultNFT, 1L)),
        Seq(zero, zero)), index = 9, txId = "e2" * 32)
      val n2tSeed = N2TSeed(tokenA, 2L * Parameters.OneErg, 1000000L)
      val n2tPoolUtxo = LDGenesisBuilder.n2tPool(n2t, n2tSeed)
      val n2tPoolBox = LDNodeFixtures.nodeBox(ctx, n2tPoolUtxo, index = 0, txId = n2tGenesisTx)
      val n2tVaultBox = LDNodeFixtures.nodeBox(ctx, LDGenesisBuilder.n2tVault(n2t), index = 1,
        txId = if (vaultApart) "e3" * 32 else n2tGenesisTx)
      val t2tSeed = T2TSeed(tokenA, tokenB, 5000000L, 1000000L)
      val t2tPoolBox = {
        val genuine = LDNodeFixtures.nodeBox(ctx, LDGenesisBuilder.t2tPool(t2t, t2tSeed), index = 0, txId = t2tGenesisTx)
        if (!forged) genuine
        else genuine.copy(ergoTree = genuine.ergoTree.replace(t2t.provisionGuard.hashedPropBytesHex,
          DexContracts(ctx).provisionGuard.hashedPropBytesHex))
      }
      val t2tVaultBox = LDNodeFixtures.nodeBox(ctx, LDGenesisBuilder.t2tVault(t2t, t2tSeed), index = 1, txId = t2tGenesisTx)
      (litPoolBox, litVaultBox, n2tPoolBox, n2tVaultBox, t2tPoolBox, t2tVaultBox)
    }
    /** The creator's provision, as the client's own pool creation puts it in the genesis. */
    val creatorProvision: Option[NodeBox] = creator.map(owner => nodeContext.getClient.execute { ctx: BlockchainContext =>
      def zero = org.ergoplatform.appkit.ErgoValue.of(BigInt(0).bigInteger)
      LDNodeFixtures.nodeBox(ctx, UTXO(n2t.provisionGuard, LDHelpers.PROVISION_MIN, Seq(Token(n2t.provToken, 1L)),
        Seq(zero, zero, org.ergoplatform.appkit.ErgoValue.of(sigma.Colls.fromArray(ErgoId.create(owner).getBytes),
          org.ergoplatform.appkit.scalaapi.scalaByteType), org.ergoplatform.appkit.ErgoValue.of(999000000000L))),
        index = 2, txId = n2tGenesisTx)
    })

    /** The pools as the tracker holds them at the tip; a box its own ids do not reproduce is never tracked. */
    val tracked: TrackedPools = TrackedPools.seeded(Tip, "ab" * 32,
      Seq(litPool -> 90, n2tPool -> 150, t2tPool -> 160).flatMap { case (box, height) =>
        TrackerFixtures.shapes.read(box, height) }, cut = false)
    @volatile var followed = Vector.empty[(Int, String)]

    when(api.info()).thenReturn(Success(ChainFixtures.infoAt(Tip).copy(bestFullHeaderId = Some("ab" * 32))))
    when(api.indexedHeight()).thenReturn(Success(BlockchainIndexHeight(Tip, Tip)))
    when(api.unspentBoxesByTemplateHash(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenReturn(Failure(new IllegalStateException("the index scans no pool template")))
    when(api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer { inv =>
        inv.getArgument[String](0) match {
          case id if id == lit.vaultNFT.toString => Success(Seq(indexed(litVault)))
          case id if id == n2t.vaultNFT.toString => Success(Seq(indexed(n2tVault)))
          case id if id == t2t.vaultNFT.toString => Success(Seq(indexed(t2tVault)))
          case _ => Success(Seq.empty[IndexedBox])
        }
      }
    private def info(id: ErgoId, mintBox: String, emission: Long) =
      Some(TokenInfo(id.toString, mintBox, emission, "", "", 0))
    when(api.tokenById(anyString())).thenAnswer { inv =>
      val id = inv.getArgument[String](0)
      if (genesisFails && id.startsWith("a")) Failure(new RuntimeException("index unavailable"))
      else Success(id match {
        case i if i == lit.provToken.toString => info(lit.provToken, litPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY)
        case i if i == n2t.provToken.toString =>
          info(n2t.provToken, n2tPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY + (if (provMintedMore) 1L else 0L))
        case i if i == t2t.provToken.toString => info(t2t.provToken, t2tPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY)
        case i if Seq(n2t.poolNFT, n2t.vaultNFT, t2t.poolNFT, t2t.vaultNFT).exists(_.toString == i) =>
          Some(TokenInfo(i, "00" * 32, 1L, "", "", 0))
        case _ => None
      })
    }
    when(api.indexedBoxById(anyString())).thenAnswer { inv =>
      Success(Seq(litPool, n2tPool, t2tPool).find(_.boxId == inv.getArgument[String](0)).map(indexed(_)))
    }
    when(api.indexedTransactionById(anyString())).thenAnswer { inv =>
      Success(inv.getArgument[String](0) match {
        case id if id == litPool.transactionId => Some(tx(litPool.transactionId, litPool, litVault))
        case `n2tGenesisTx` => Some(if (vaultApart) tx(n2tGenesisTx, n2tPool)
          else tx(n2tGenesisTx, Seq(n2tPool, n2tVault) ++ creatorProvision: _*))
        case `t2tGenesisTx` => Some(tx(t2tGenesisTx, t2tPool, t2tVault))
        case _ => None
      })
    }
    when(api.tokensByIds(any[Seq[String]])).thenAnswer { inv =>
      Success(inv.getArgument[Seq[String]](0).map(id => TokenInfo(id, "00" * 32, 1L, s"name-${id.take(4)}", "", 3)))
    }

    val index = new LDPoolIndex(nodeContext, system.dispatcher, (h, id) => followed :+= (h -> id), () => Some(tracked))
    val pools: LDPoolsApiImpl = new LDPoolsApiImpl(nodeContext, index, TestProbe().ref, TestProbe().ref, Configuration.empty, system)
  }

  "V2 position discovery" should "skip malformed guard boxes, isolate provenance failures and find aged positions" in {
    val (node, api, wallet) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("71" * 32)))
    val index = new LDPoolIndex(node, system.dispatcher, (_, _) => (), () => None)
    node.getClient.execute { ctx =>
      def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
      def byteColls(values: Seq[Array[Byte]]) =
        ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), org.ergoplatform.appkit.ErgoType.collType(scalaByteType))
      def indexed(box: NodeBox) = IndexedBox(box, "", box.creationHeight, 0L)
      val positionId = "81" * 32
      val unreadId = "82" * 32
      val mintTxId = "83" * 32
      val positionTokens = Seq(Token(ErgoId.create(positionId), 2L), Token(litId, Parameters.OneErg))
      val value = 2L * Parameters.OneErg
      val registers = Seq(
        longs(9925L, 9970L, 10L, LDHelpers.MIN_RENT, 5000L),
        ErgoValue.pairOf(ErgoValue.of(BigInt(value).bigInteger), ErgoValue.of(BigInt(value).bigInteger)),
        longs(0L, 0L, Parameters.OneErg),
        byteColls(Seq(Array.emptyByteArray, litId.getBytes))
      )
      val pool = LDNodeFixtures.nodeBox(ctx, UTXO(scripts.cl.guard, value, positionTokens, registers)
        .setCreationHeight(1000), index = 1, txId = mintTxId)
      val owner = LDNodeFixtures.nodeBox(ctx, LDGenesisBuilder.nftBox(wallet.contract, ErgoId.create(positionId),
        "CL", "Discovery fixture"), index = 0, txId = mintTxId)
      val request = indexed(pool.copy(boxId = positionId, ergoTree = scripts.positionMint.ergoTreeHex))
        .copy(spentTransactionId = Some(mintTxId))
      val tx = IndexedTransaction(mintTxId, Seq(request), Seq.empty, Seq(indexed(owner), indexed(pool)),
        pool.creationHeight, 100, "ff" * 32, 0L, 0, 0L, 100)
      val unread = indexed(pool.copy(assets = Seq(NodeAsset(unreadId, 2L), NodeAsset(litId.toString, Parameters.OneErg))))
      val dust = Vector.fill(20)(indexed(pool.copy(assets = Seq.empty, additionalRegisters = NodeRegisters.empty)))

      val paging = Paging(0, utils.PagedScan.PageSize)
      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, paging, SortDirection.Desc,
        MempoolOptions.WithMempool)).thenReturn(Success(dust ++ Seq(unread, indexed(pool), indexed(pool))))
      when(api.unspentBoxesByErgoTree(scripts.cl.guard.ergoTreeHex, paging, SortDirection.Asc,
        MempoolOptions.WithMempool)).thenReturn(Success(Seq(indexed(pool)) ++ dust))
      when(api.indexedBoxById(unreadId)).thenReturn(Failure(new IllegalStateException("mint read unavailable")))
      when(api.indexedBoxById(positionId)).thenReturn(Success(Some(request)))
      when(api.indexedTransactionById(mintTxId)).thenReturn(Success(Some(tx)))

      val (positions, truncated) = index.v2Positions(ctx, scripts).get
      truncated shouldBe true
      positions.map(_.input.id.toString) shouldBe Vector(pool.boxId)
      val agedContext = spy(ctx)
      when(agedContext.getHeight).thenReturn(pool.creationHeight + LD2Custody.RefreshAge + 1)
      index.v2PositionsForRefresh(agedContext, scripts).get.map(_.input.id.toString) shouldBe Vector(pool.boxId)
      verify(api, times(1)).indexedBoxById(positionId)
      verify(api, times(1)).indexedTransactionById(mintTxId)
    }
  }

  "V2 full-range discovery" should "find a LIT/X pool the creation contract made, and refuse one whose NFT no request minted" in {
    val (node, api, _) = FakeNodeContext(numAddresses = 1)
    val scripts = LD2Scripts(node.getNetwork, LD2Scripts.Protocol.forNetwork(node.getNetwork, ErgoId.create("71" * 32)))
    val index = new LDPoolIndex(node, system.dispatcher, (_, _) => (), () => None)
    node.getClient.execute { ctx =>
      def longs(values: Long*) = ErgoValue.of(Colls.fromArray(values.toArray), scalaLongType)
      def byteColls(values: Seq[Array[Byte]]) =
        ErgoValue.of(Colls.fromArray(values.map(Colls.fromArray(_)).toArray), org.ergoplatform.appkit.ErgoType.collType(scalaByteType))
      def indexed(box: NodeBox) = IndexedBox(box, "", box.creationHeight, 0L)
      val zero = ErgoValue.of(java.math.BigInteger.ZERO)
      val tokenX = ErgoId.create("94" * 32)
      val rent = Parameters.OneErg

      def bytes(value: Array[Byte]) = ErgoValue.of(Colls.fromArray(value), scalaByteType)

      // A LIT/X pool, and the box its NFT's ID names: under the creation script at `stage`, spent in
      // a confirmed transaction. Only a stage-0 request mints a pool NFT.
      def created(poolNft: ErgoId, vaultNft: ErgoId, provId: String, txId: String, stage: Long) = {
        val ids = LD2Scripts.FullRangeIds(poolNft, vaultNft, ErgoId.create(provId), Some(litId), tokenX)
        val poolScripts = scripts.fullRangePool(ids)
        val pool = LDNodeFixtures.nodeBox(ctx, UTXO(scripts.fullRange.guard, rent,
          Seq(Token(poolNft, 1L), Token(litId, 500L * Parameters.OneErg), Token(tokenX, 2000L),
            Token(ids.provisionToken, LDHelpers.PROV_TOKEN_SUPPLY - 1L)),
          Seq(longs(LD2Genesis.fullRangePolicy(): _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
            byteColls(Seq(litId.getBytes, tokenX.getBytes, vaultNft.getBytes, ids.provisionToken.getBytes,
              poolScripts.provisionGuard.hashedPropBytes)),
            ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY))).setCreationHeight(1000), index = 0, txId = "c8" * 32)
        val vault = LDNodeFixtures.nodeBox(ctx, UTXO(poolScripts.vault, LDHelpers.VAULT_MIN, Seq(Token(vaultNft, 1L)),
          Seq(zero, zero)).setCreationHeight(1000), index = 1, txId = "c8" * 32)
        val requestBox = LDNodeFixtures.nodeBox(ctx, UTXO(scripts.fullRangeCreate, 20L * Parameters.OneErg,
          Seq(Token(litId, 500L * Parameters.OneErg), Token(tokenX, 2000L)),
          Seq(bytes(Array.emptyByteArray), bytes(Array.emptyByteArray), bytes(Array.emptyByteArray),
            longs(Seq(stage, 500L * Parameters.OneErg, 2000L) ++ LD2Genesis.fullRangePolicy(): _*),
            byteColls(Seq(litId.getBytes, tokenX.getBytes, scripts.fullRange.guard.propBytes)))).setCreationHeight(990),
          index = 0, txId = "c7" * 32)
        val request = indexed(requestBox.copy(boxId = poolNft.toString)).copy(spentTransactionId = Some(txId))
        val tx = IndexedTransaction(txId, Seq(request), Seq.empty, Seq(indexed(pool)), 1000, 100, "ff" * 32, 0L, 0, 0L, 100)
        when(api.indexedBoxById(poolNft.toString)).thenReturn(Success(Some(request)))
        when(api.indexedTransactionById(txId)).thenReturn(Success(Some(tx)))
        when(api.unspentBoxesByTokenId(vaultNft.toString, Paging(0, 2), SortDirection.Desc, MempoolOptions.ConfirmedOnly))
          .thenReturn(Success(Seq(indexed(vault))))
        when(api.unspentBoxesByTokenId(poolNft.toString, Paging(0, 3), SortDirection.Desc, MempoolOptions.WithMempool))
          .thenReturn(Success(Seq(indexed(pool))))
        pool
      }

      val sound  = created(ErgoId.create("91" * 32), ErgoId.create("92" * 32), "93" * 32, "95" * 32, stage = 0L)
      val forged = created(ErgoId.create("a1" * 32), ErgoId.create("a2" * 32), "a3" * 32, "a5" * 32, stage = 2L)
      // A spam box under scripts.fullRange.guard carrying never-seen IDs and no stage-0 request:
      // must be rejected BEFORE calling scripts.fullRangePool(ids) so fullRangeCache cannot be DoSed.
      val spamPoolNft  = ErgoId.create("b1" * 32)
      val spamVaultNft = ErgoId.create("b2" * 32)
      val spamProvTok  = ErgoId.create("b3" * 32)
      val spamBox = LDNodeFixtures.nodeBox(ctx, UTXO(scripts.fullRange.guard, rent,
        Seq(Token(spamPoolNft, 1L), Token(litId, 500L * Parameters.OneErg), Token(tokenX, 2000L),
          Token(spamProvTok, LDHelpers.PROV_TOKEN_SUPPLY - 1L)),
        Seq(longs(LD2Genesis.fullRangePolicy(): _*), ErgoValue.pairOf(zero, zero), longs(0L, 0L, rent),
          byteColls(Seq(litId.getBytes, tokenX.getBytes, spamVaultNft.getBytes, spamProvTok.getBytes,
            Array.fill[Byte](32)(7))),
          ErgoValue.of(LDHelpers.LOCKED_LP - LDHelpers.GENESIS_SUPPLY))).setCreationHeight(1000), index = 0, txId = "c9" * 32)
      when(api.indexedBoxById(spamPoolNft.toString)).thenReturn(Success(None))
      when(api.unspentBoxesByTokenId(spamPoolNft.toString, Paging(0, 3), SortDirection.Desc, MempoolOptions.WithMempool))
        .thenReturn(Success(Seq(indexed(spamBox))))
      when(api.unspentBoxesByErgoTree(scripts.fullRange.guard.ergoTreeHex, Paging(0, utils.PagedScan.PageSize),
        SortDirection.Desc, MempoolOptions.WithMempool)).thenReturn(Success(Seq(indexed(spamBox), indexed(sound), indexed(forged))))

      val cacheBefore = scripts.cachedFullRangePoolCount
      val (pools, truncated) = index.v2FullRanges(ctx, scripts).get
      scripts.cachedFullRangePoolCount shouldBe cacheBefore
      truncated shouldBe false
      pools.map(_.id.toString) shouldBe Vector("91" * 32)
      pools.head.tokenX shouldBe Some(litId)
      index.v2FullRange(ctx, ErgoId.create("91" * 32), scripts).get.map(_.input.id.toString) shouldBe Some(sound.boxId)
      index.v2FullRange(ctx, ErgoId.create("a1" * 32), scripts).get shouldBe None
      index.v2FullRange(ctx, spamPoolNft, scripts).get shouldBe None
      scripts.cachedFullRangePoolCount shouldBe cacheBefore
    }
  }

  "LD2Genesis.fullRangePolicy" should "put the public fee 0.55% above the protected fee, the hub's policy by default" in {
    LD2Genesis.fullRangePolicy() shouldBe LD2Genesis.DefaultFullRangePolicy
    LD2Genesis.fullRangePolicy(protectedFeeNum = 9970L) shouldBe Vector(9915L, 9970L, 20L, 15L)
    an[IllegalArgumentException] should be thrownBy LD2Genesis.fullRangePolicy(protectedFeeNum = 50L)
  }

  "The pool index" should "list ERG:LIT, an ERG/token pool and a token/token pool, verified first" in {
    val f = new Fixture()
    val s = f.index.refreshNow()
    s.status shouldBe "ready"
    s.height shouldBe Tip
    s.pools.map(_.nft) shouldBe Seq(lit.poolNFT.toString, t2t.poolNFT.toString, n2t.poolNFT.toString)
    s.pools.map(_.kind) shouldBe Seq(VerifiedPool.Kind.N2T, VerifiedPool.Kind.T2T, VerifiedPool.Kind.N2T)
    s.pools.map(_.verified) shouldBe Seq(true, false, false)
  }

  it should "leave a verified pool's genesis to the hand check, and find the builder's genesis sound" in {
    val s = new Fixture().index.refreshNow()
    s.pools.find(_.nft == lit.poolNFT.toString).get.genesis shouldBe None
    Seq(n2t.poolNFT, t2t.poolNFT).foreach { nft =>
      withClue(s"$nft: ")(s.pools.find(_.nft == nft.toString).get.genesis shouldBe Some(GenesisVerdict(Seq.empty, Seq.empty)))
    }
  }

  it should "report a genesis it cannot check as a problem, never as sound" in {
    val s = new Fixture(vaultApart = true).index.refreshNow()
    s.pools.find(_.nft == n2t.poolNFT.toString).get.genesis.get.problems shouldBe Seq(LDPoolIndex.CannotBeChecked)
  }

  it should "report provision tokens minted beyond the pool's holding" in {
    val s = new Fixture(provMintedMore = true).index.refreshNow()
    s.pools.find(_.nft == n2t.poolNFT.toString).get.genesis.get.problems.mkString should include("provision token")
  }

  it should "not list a pool whose tree its own ids do not reproduce" in {
    new Fixture(forged = true).index.refreshNow().pools.map(_.nft) should not contain t2t.poolNFT.toString
  }

  it should "read as truncated, not complete, while a pool's vault cannot be read, and list it once it can" in {
    val f = new Fixture()
    var vaultDown = true
    when(f.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions]))
      .thenAnswer { inv =>
        inv.getArgument[String](0) match {
          case id if id == t2t.vaultNFT.toString && vaultDown => Failure(new RuntimeException("node unavailable"))
          case id if id == lit.vaultNFT.toString => Success(Seq(IndexedBox(f.litVault, "", 100, 1L)))
          case id if id == n2t.vaultNFT.toString => Success(Seq(IndexedBox(f.n2tVault, "", 100, 1L)))
          case id if id == t2t.vaultNFT.toString => Success(Seq(IndexedBox(f.t2tVault, "", 100, 1L)))
          case _ => Success(Seq.empty[IndexedBox])
        }
      }
    val down = f.index.refreshNow()
    (down.truncated, down.pools.map(_.nft).contains(t2t.poolNFT.toString)) shouldBe ((true, false))
    vaultDown = false
    val up = f.index.refreshNow()
    (up.truncated, up.pools.map(_.nft).contains(t2t.poolNFT.toString)) shouldBe ((false, true))
  }

  it should "keep the provisions a genesis created, with their owners, for verified pools too" in {
    val owner = "a7" * 32
    val f = new Fixture(creator = Some(owner))
    val pool = f.index.refreshNow().pools.find(_.nft == n2t.poolNFT.toString).get
    val reserves = f.nodeContext.getClient.execute((ctx: BlockchainContext) => LDLiquidityPool(f.n2tPool.toInputUTXO(ctx)))
    pool.genesisProvisions shouldBe Seq(GenesisProvision(owner, 100, 999000000000L, reserves.reservesX, reserves.reservesY))
    withClue("the pool's other genesis outputs are not provisions: ") {
      new Fixture().index.refreshNow().pools.find(_.nft == n2t.poolNFT.toString).get.genesisProvisions shouldBe empty
    }
  }

  it should "read each genesis once, and retry one the node could not answer" in {
    val f = new Fixture()
    f.index.refreshNow().genesisIncomplete shouldBe false
    f.index.refreshNow().ownershipIncomplete shouldBe false
    verify(f.api, times(1)).indexedTransactionById(n2tGenesisTx)
    verify(f.api, times(1)).indexedTransactionById(t2tGenesisTx)

    val failing = new Fixture(genesisFails = true)
    val firstFail = failing.index.refreshNow()
    firstFail.pools.find(_.nft == n2t.poolNFT.toString).get.genesis shouldBe None
    firstFail.genesisIncomplete shouldBe true
    firstFail.ownershipIncomplete shouldBe true
    failing.index.refreshNow()
    verify(failing.api, times(2)).tokenById(n2t.provToken.toString)

    withClue("after three failed reads the index backs off instead of locking permanently, and recovers once backoff elapses: ") {
      var clock = 100000L
      @volatile var down = true
      val recoverable = new Fixture()
      when(recoverable.api.tokenById(anyString())).thenAnswer { inv =>
        val id = inv.getArgument[String](0)
        if (down && id.startsWith("a")) Failure(new RuntimeException("transient outage"))
        else Success(id match {
          case i if i == lit.provToken.toString => Some(TokenInfo(lit.provToken.toString, recoverable.litPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY, "", "", 0))
          case i if i == n2t.provToken.toString => Some(TokenInfo(n2t.provToken.toString, recoverable.n2tPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY, "", "", 0))
          case i if i == t2t.provToken.toString => Some(TokenInfo(t2t.provToken.toString, recoverable.t2tPool.boxId, LDHelpers.PROV_TOKEN_SUPPLY, "", "", 0))
          case i if Seq(n2t.poolNFT, n2t.vaultNFT, t2t.poolNFT, t2t.vaultNFT).exists(_.toString == i) =>
            Some(TokenInfo(i, "00" * 32, 1L, "", "", 0))
          case _ => None
        })
      }
      val idx = new LDPoolIndex(recoverable.nodeContext, system.dispatcher, (_, _) => (), () => Some(recoverable.tracked)) {
        override protected def nowMs(): Long = clock
      }
      val passes = (1 to 5).map(_ => idx.refreshNow())
      verify(recoverable.api, times(LDPoolIndex.MaxGenesisReads)).tokenById(n2t.provToken.toString)
      passes.last.pools.find(_.nft == n2t.poolNFT.toString).get.genesis.map(_.problems) shouldBe
        Some(Seq(LDPoolIndex.GenesisUnreadable))
      passes.last.genesisIncomplete shouldBe true
      // Once the node recovers and backoff elapses, the index heals cleanly
      down = false
      clock += LDPoolIndex.BackoffBaseMs + 1L
      val healed = idx.refreshNow()
      healed.genesisIncomplete shouldBe false
      healed.ownershipIncomplete shouldBe false
      healed.pools.find(_.nft == n2t.poolNFT.toString).get.genesis shouldBe Some(GenesisVerdict(Seq.empty, Seq.empty))
    }

    withClue("a cleanly read non-genesis pool box that fails to parse does not poison ownership completeness: ") {
      val badGenesis = new Fixture()
      // Corrupt the genesis box registers so LDGenesis.check throws a parse error while RPC succeeds
      val malformedBox = badGenesis.n2tPool.copy(additionalRegisters = NodeRegisters.empty)
      when(badGenesis.api.indexedBoxById(anyString())).thenAnswer { inv =>
        val id = inv.getArgument[String](0)
        Success(Seq(badGenesis.litPool, malformedBox, badGenesis.t2tPool).find(_.boxId == id)
          .map(IndexedBox(_, "", 100, 1L)))
      }
      val snap = badGenesis.index.refreshNow()
      snap.genesisIncomplete shouldBe false
      snap.ownershipIncomplete shouldBe false
      val badPool = snap.pools.find(_.nft == n2t.poolNFT.toString).get
      badPool.genesis.get.problems should not be empty
      badPool.genesisProvisions shouldBe empty
    }
  }

  it should "verify canonical tip freshness synchronously for freshSnapshot and fail closed when behind" in {
    val f = new Fixture()
    val header1 = "ab" * 32
    val header2 = "cd" * 32
    val trackedTip2 = TrackedPools.seeded(Tip + 1, header2,
      Seq(f.litPool -> 90, f.n2tPool -> 150, f.t2tPool -> 160).flatMap { case (box, height) =>
        TrackerFixtures.shapes.read(box, height) }, cut = false)
    @volatile var currentTracked: Option[TrackedPools] = Some(f.tracked)
    @volatile var awaited: Option[TrackedPools] = None
    val idx = new LDPoolIndex(f.nodeContext, system.dispatcher, (_, _) => (), () => currentTracked,
      (h, _) => awaited.filter(_.height == h))
    idx.refreshNow()
    idx.snapshot().headerId shouldBe header1

    // Node advances to Tip + 1 while tracker has not caught up yet -> must fail closed with LithosUnavailable
    when(f.api.info()).thenReturn(Success(ChainFixtures.infoAt(Tip + 1).copy(bestFullHeaderId = Some(header2))))
    a[LithosApiErrors.LithosUnavailable] should be thrownBy idx.freshSnapshot(scala.concurrent.duration.Duration.Zero)

    // Once awaitTracked delivers Tip + 1, freshSnapshot rebuilds synchronously at the canonical tip
    awaited = Some(trackedTip2)
    val fresh = idx.freshSnapshot(scala.concurrent.duration.Duration.Zero)
    fresh.height shouldBe (Tip + 1)
    fresh.headerId shouldBe header2
    idx.snapshot().height shouldBe (Tip + 1)
    idx.snapshot().headerId shouldBe header2

    // Same height but different canonical header (reorg) must also fail closed until tracker matches headerId
    val forkHeader = "ef" * 32
    when(f.api.info()).thenReturn(Success(ChainFixtures.infoAt(Tip + 1).copy(bestFullHeaderId = Some(forkHeader))))
    a[LithosApiErrors.LithosUnavailable] should be thrownBy idx.freshSnapshot(scala.concurrent.duration.Duration.Zero)
  }

  it should "rebuild from the tracker in the background, telling it the node's tip, with no scan of the node" in {
    val f = new Fixture()
    f.index.snapshot().status shouldBe "building"
    f.followed shouldBe Vector(Tip -> "ab" * 32)
    org.scalatest.concurrent.Eventually.eventually(org.scalatest.concurrent.Eventually.timeout(
      org.scalatest.time.Span(10, org.scalatest.time.Seconds))) {
      f.index.snapshot().pools.map(_.nft) should contain(n2t.poolNFT.toString)
    }
    f.index.snapshot().height shouldBe Tip
    verify(f.api, times(0)).unspentBoxesByTemplateHash(anyString(), any[Paging], any[SortDirection],
      any[MempoolOptions])
  }

  "The pool list" should "leave out the pools lithosdex.pools.hidden names, whose own routes still answer" in {
    val f = new Fixture()
    f.index.refreshNow()
    val hiding = new LDPoolsApiImpl(f.nodeContext, f.index, TestProbe().ref, TestProbe().ref, Configuration(
      com.typesafe.config.ConfigFactory.parseString(s"""lithosdex.pools.hidden = ["${t2t.poolNFT.toString.toUpperCase}"]""")),
      system)
    hiding.listPools.pools.map(_.poolNFT) should not contain t2t.poolNFT.toString
    hiding.listPools.pools.map(_.poolNFT) should contain(n2t.poolNFT.toString)
    hiding.getPool(t2t.poolNFT.toString).pool.poolNFT shouldBe t2t.poolNFT.toString
  }

  "The pools API" should "name ERG and verified tokens, and price Y per X at display decimals" in {
    val f = new Fixture()
    f.index.refreshNow()
    val list = f.pools.listPools
    val litSummary = list.pools.find(_.poolNFT == lit.poolNFT.toString).get
    litSummary.tokenX.tokenId shouldBe "ERG"
    litSummary.tokenY.ticker shouldBe Some("LIT")
    litSummary.tokenY.verified shouldBe true
    // 3 LIT (9 decimals) against 30 ERG
    litSummary.price.get shouldBe 0.1 +- 1e-12
    val t2tSummary = list.pools.find(_.poolNFT == t2t.poolNFT.toString).get
    t2tSummary.kind shouldBe "t2t"
    t2tSummary.tokenX.verified shouldBe false
    t2tSummary.genesisChecked shouldBe true
  }

  it should "give a pool's vault, and 404 for a pool it does not know" in {
    val f = new Fixture()
    f.index.refreshNow()
    f.pools.getPool(t2t.poolNFT.toString).vault.vaultNFT shouldBe t2t.vaultNFT.toString
    a[LithosApiErrors.LithosNotFound] should be thrownBy f.pools.getPool("99" * 32)
  }

  it should "keep verified pools when two index builds verify the same vault concurrently" in {
    val f = new Fixture()
    val barrier = new java.util.concurrent.CyclicBarrier(2)
    when(f.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case id if id == lit.vaultNFT.toString =>
          barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
          Success(Seq(IndexedBox(f.litVault, "", 100, 1L)))
        case id if id == n2t.vaultNFT.toString => Success(Seq(IndexedBox(f.n2tVault, "", 100, 1L)))
        case id if id == t2t.vaultNFT.toString => Success(Seq(IndexedBox(f.t2tVault, "", 100, 1L)))
        case _ => Success(Seq.empty[IndexedBox])
      }
    }
    val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      val f1 = pool.submit(new java.util.concurrent.Callable[PoolIndexSnapshot] {
        override def call(): PoolIndexSnapshot = f.index.build(f.tracked, signingCheck = false)
      })
      val f2 = pool.submit(new java.util.concurrent.Callable[PoolIndexSnapshot] {
        override def call(): PoolIndexSnapshot = f.index.build(f.tracked, signingCheck = true)
      })
      val s1 = f1.get(15, java.util.concurrent.TimeUnit.SECONDS)
      val s2 = f2.get(15, java.util.concurrent.TimeUnit.SECONDS)
      Seq(s1, s2).foreach { s =>
        s.pools.map(_.nft) should contain(lit.poolNFT.toString)
        s.truncated shouldBe false
        s.ownershipIncomplete shouldBe false
      }
    } finally pool.shutdownNow()
  }

  it should "treat an empty vault read as inconclusive while the node extraIndex lags the tip" in {
    val f = new Fixture()
    @volatile var vaultIndexed = false
    @volatile var indexedHeight = Tip - 1
    when(f.api.indexedHeight()).thenAnswer(_ => Success(BlockchainIndexHeight(indexedHeight, Tip)))
    when(f.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case id if id == lit.vaultNFT.toString => Success(Seq(IndexedBox(f.litVault, "", 100, 1L)))
        case id if id == n2t.vaultNFT.toString => Success(Seq(IndexedBox(f.n2tVault, "", 100, 1L)))
        case id if id == t2t.vaultNFT.toString =>
          Success(if (vaultIndexed) Seq(IndexedBox(f.t2tVault, "", Tip, 1L)) else Seq.empty[IndexedBox])
        case _ => Success(Seq.empty[IndexedBox])
      }
    }
    val lagging = f.index.refreshNow()
    lagging.truncated shouldBe true
    lagging.ownershipIncomplete shouldBe true
    lagging.pools.map(_.nft) should not contain t2t.poolNFT.toString

    // Once extraIndex reaches Tip and the vault is indexed, the pool appears and completeness recovers
    indexedHeight = Tip
    vaultIndexed = true
    val caughtUp = f.index.refreshNow()
    caughtUp.truncated shouldBe false
    caughtUp.ownershipIncomplete shouldBe false
    caughtUp.pools.map(_.nft) should contain(t2t.poolNFT.toString)
  }

  it should "not rebuild permanently capacity-truncated snapshots repeatedly, coalesce freshSnapshot builds, and prune departed pools" in {
    val f = new Fixture()
    val ergoDexOnlyCut = f.tracked.copy(cut = true, lithosDexCut = false)
    val cutState = f.tracked.copy(cut = true, lithosDexCut = true)
    val fullState = f.tracked.copy(cut = false, lithosDexCut = false)
    withClue("non-LithosDex pool truncation must not mark the LithosDex pool index truncated: ") {
      val nonLd = new LDPoolIndex(f.nodeContext, system.dispatcher, (_, _) => (), () => Some(ergoDexOnlyCut)).refreshNow()
      nonLd.truncated shouldBe false
      nonLd.ownershipIncomplete shouldBe false
    }
    @volatile var currentTracked: TrackedPools = cutState
    // Leaving t2t's vault empty while indexedHeight == Tip means each actual rebuild must re-check t2t.vaultNFT
    val t2tChecks = new java.util.concurrent.atomic.AtomicInteger(0)
    when(f.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case id if id == lit.vaultNFT.toString => Success(Seq(IndexedBox(f.litVault, "", 100, 1L)))
        case id if id == n2t.vaultNFT.toString => Success(Seq(IndexedBox(f.n2tVault, "", 100, 1L)))
        case id if id == t2t.vaultNFT.toString =>
          t2tChecks.incrementAndGet()
          Success(Seq.empty[IndexedBox])
        case _ => Success(Seq.empty[IndexedBox])
      }
    }
    val idx = new LDPoolIndex(f.nodeContext, system.dispatcher, (_, _) => (), () => Some(currentTracked))
    idx.snapshot()
    org.scalatest.concurrent.Eventually.eventually(org.scalatest.concurrent.Eventually.timeout(
      org.scalatest.time.Span(10, org.scalatest.time.Seconds))) {
      idx.snapshot().status shouldBe "ready"
    }
    idx.snapshot().truncated shouldBe true
    t2tChecks.get() shouldBe 1
    // Repeated snapshot() and freshSnapshot() calls at the same capacity-truncated state must not trigger rebuilds
    (1 to 5).foreach(_ => idx.snapshot().truncated shouldBe true)
    idx.freshSnapshot(scala.concurrent.duration.Duration.Zero).truncated shouldBe true
    Thread.sleep(100)
    t2tChecks.get() shouldBe 1

    // Once tracker state changes (no longer cut), snapshot() rebuilds and clears truncated
    currentTracked = fullState
    idx.snapshot()
    org.scalatest.concurrent.Eventually.eventually(org.scalatest.concurrent.Eventually.timeout(
      org.scalatest.time.Span(10, org.scalatest.time.Seconds))) {
      idx.snapshot().truncated shouldBe false
    }
    t2tChecks.get() shouldBe 2

    // Coalescing: two concurrent freshSnapshot() calls on the same state share one build
    val f2 = new Fixture()
    val entered = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    val n2tVaultReads = new java.util.concurrent.atomic.AtomicInteger(0)
    when(f2.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case id if id == lit.vaultNFT.toString => Success(Seq(IndexedBox(f2.litVault, "", 100, 1L)))
        case id if id == n2t.vaultNFT.toString =>
          n2tVaultReads.incrementAndGet()
          entered.countDown()
          release.await(10, java.util.concurrent.TimeUnit.SECONDS)
          Success(Seq(IndexedBox(f2.n2tVault, "", 100, 1L)))
        case id if id == t2t.vaultNFT.toString => Success(Seq(IndexedBox(f2.t2tVault, "", 100, 1L)))
        case _ => Success(Seq.empty[IndexedBox])
      }
    }
    val exec = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      val c1 = exec.submit(new java.util.concurrent.Callable[PoolIndexSnapshot] {
        override def call(): PoolIndexSnapshot = f2.index.freshSnapshot(scala.concurrent.duration.Duration.Zero)
      })
      entered.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      val c2 = exec.submit(new java.util.concurrent.Callable[PoolIndexSnapshot] {
        override def call(): PoolIndexSnapshot = f2.index.freshSnapshot(scala.concurrent.duration.Duration.Zero)
      })
      Thread.sleep(50)
      release.countDown()
      val r1 = c1.get(15, java.util.concurrent.TimeUnit.SECONDS)
      val r2 = c2.get(15, java.util.concurrent.TimeUnit.SECONDS)
      r1.pools.map(_.nft) should contain(n2t.poolNFT.toString)
      r2.pools.map(_.nft) should contain(n2t.poolNFT.toString)
      n2tVaultReads.get() shouldBe 1
    } finally exec.shutdownNow()

    // Departed pools are pruned from caches once a newer non-truncated snapshot drops them
    val f3 = new Fixture()
    val onlyLit = TrackedPools.seeded(Tip + 1, "cd" * 32,
      TrackerFixtures.shapes.read(f3.litPool, 90).toSeq, cut = false)
    val readded = TrackedPools.seeded(Tip + 2, "ef" * 32,
      Seq(f3.litPool -> 90, f3.t2tPool -> 160).flatMap { case (b, h) => TrackerFixtures.shapes.read(b, h) }, cut = false)
    @volatile var state3: TrackedPools = f3.tracked
    val t2tVaultCalls = new java.util.concurrent.atomic.AtomicInteger(0)
    when(f3.api.unspentBoxesByTokenId(anyString(), any[Paging], any[SortDirection], any[MempoolOptions])).thenAnswer { inv =>
      inv.getArgument[String](0) match {
        case id if id == lit.vaultNFT.toString => Success(Seq(IndexedBox(f3.litVault, "", 100, 1L)))
        case id if id == n2t.vaultNFT.toString => Success(Seq(IndexedBox(f3.n2tVault, "", 100, 1L)))
        case id if id == t2t.vaultNFT.toString =>
          t2tVaultCalls.incrementAndGet()
          Success(Seq(IndexedBox(f3.t2tVault, "", 100, 1L)))
        case _ => Success(Seq.empty[IndexedBox])
      }
    }
    val idx3 = new LDPoolIndex(f3.nodeContext, system.dispatcher, (_, _) => (), () => Some(state3))
    idx3.refreshNow()
    t2tVaultCalls.get() shouldBe 1
    state3 = onlyLit
    idx3.refreshNow().pools.map(_.nft) shouldBe Seq(lit.poolNFT.toString)
    // t2t was pruned from vaultsStanding when it departed, so re-adding it re-verifies its vault
    state3 = readded
    idx3.refreshNow().pools.map(_.nft) should contain(t2t.poolNFT.toString)
    t2tVaultCalls.get() shouldBe 2
  }
}
