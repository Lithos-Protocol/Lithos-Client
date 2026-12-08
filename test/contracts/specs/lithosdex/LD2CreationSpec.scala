package contracts.specs.lithosdex

import lithosdex.{LDGenesisBuilder, LDHelpers}
import lithosdex.v2.LD2Genesis.FullRangeSeed
import lithosdex.v2.{LD2Genesis, LD2Scripts}
import org.ergoplatform.appkit._
import org.ergoplatform.appkit.scalaapi._
import org.ergoplatform.sdk.ErgoId
import org.scalatest.propspec.AnyPropSpec
import sigma.Colls
import work.lithos.mutations.{Contract, InputUTXO, Token, TxBuilder, UTXO}

import java.math.BigInteger
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.JavaConverters._

/** LD2_FullRangeCreate: a request and four stages, each minting one token, that end in a pool. */
class LD2CreationSpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val fee = LD2Genesis.CreationStageFee

  private def ergLit(realX: Long = 100L * erg, policy: Seq[Long] = LD2Genesis.DefaultFullRangePolicy): FullRangeSeed =
    FullRangeSeed(None, litId, realX, 200L * erg, Rent, policy)

  /** A creation box at input 0 of a transaction `tag`, as the request or a stage before it made it. */
  private def creationBox(ctx: BlockchainContext, box: UTXO, tag: String = "c0"): InputUTXO =
    inputAt(box, ctx, 0, tag * 32)

  private def creator(ctx: BlockchainContext): ErgoProver = proverWith(ctx, BigInteger.valueOf(7007L))
  /** Any key advances a stage: none signs for the box. */
  private def advancer(ctx: BlockchainContext): ErgoProver = proverWith(ctx, BigInteger.valueOf(8008L))

  /** `box` advanced with `outputs` and anything extra beside it, the stage fee as the transaction's. */
  private def stage(ctx: BlockchainContext, box: InputUTXO, outputs: Seq[UTXO], extra: Seq[InputUTXO] = Seq.empty,
                    txFee: Long = fee): UnsignedTransaction =
    TxBuilder(ctx).setInputs(LD2Genesis.creationInput(v2(ctx), box) +: extra: _*).setOutputs(outputs: _*)
      .buildTx(txFee, advancer(ctx).getAddress)

  /** The request and each stage box before stage 3, as the chain leaves them. */
  private def chain(ctx: BlockchainContext, request: UTXO): Seq[InputUTXO] = {
    val txs = LD2Genesis.fullRangeCreation(ctx, v2(ctx), creationBox(ctx, request), advancer(ctx).getAddress)
    creationBox(ctx, request) +: txs.init.map(tx => InputUTXO(tx.getOutputs.get(0).convertToInputWith(tx.getId, 0)))
  }

  private def outputsOf(ctx: BlockchainContext, box: InputUTXO): Seq[UTXO] = LD2Genesis.creationOutputs(v2(ctx), box)

  private def raw(ctx: BlockchainContext, terms: Seq[Long], ids: Seq[Array[Byte]], tokens: Seq[Token], value: Long): UTXO =
    UTXO(v2(ctx).fullRangeCreate, value, tokens, Seq(bytes(Array.emptyByteArray), bytes(Array.emptyByteArray),
      bytes(Array.emptyByteArray), longs(terms: _*), byteColls(ids)))

  property("A request becomes a pool in four stages, each minting one token, advanced by any key") {
    withCtx { ctx =>
      val owner = contractOf(creator(ctx))
      val request = LD2Genesis.fullRangeRequest(v2(ctx), ergLit(), owner)
      val txs = LD2Genesis.fullRangeCreation(ctx, v2(ctx), creationBox(ctx, request), advancer(ctx).getAddress)
      txs.zipWithIndex.foreach { case (tx, i) =>
        val signed = accepts(advancer(ctx), tx)
        println(f"[MEASURE] creation stage $i | bytes=${signed.toBytes.length}%6d | cost=${signed.getCost}%7d")
      }

      val requestId = creationBox(ctx, request).id
      val last = txs.last.getOutputs.asScala.zipWithIndex.map { case (out, i) => InputUTXO(out.convertToInputWith(txs.last.getId, i.toShort)) }
      val Seq(pool, vault, provision, ownerBox) = last.take(4)
      val (poolId, vaultId, provId) = (pool.tokens.head.id, vault.tokens.head.id, pool.tokens(2).id)
      assert(poolId == requestId, "the pool NFT's ID is the request's box ID")
      val ids = LD2Scripts.FullRangeIds(poolId, vaultId, provId, None, litId)
      val scripts = v2(ctx).fullRangePool(ids)
      assert(pool.contract == v2(ctx).fullRange.guard && vault.contract == scripts.vault &&
        provision.contract == scripts.provisionGuard && ownerBox.contract == owner)
      assert(pool.tokens == Seq(Token(poolId, 1L), Token(litId, 200L * erg), Token(provId, LDHelpers.PROV_TOKEN_SUPPLY - 1L)))
      assert(pool.value == 100L * erg + Rent && provision.tokens == Seq(Token(provId, 1L)))
      assert(ownerBox.tokens.head.id == chain(ctx, request).last.id, "the owner NFT takes stage 3's box ID")
      // Each stage box carries the name of the token minted into it.
      chain(ctx, request).tail.zipWithIndex.foreach { case (box, i) =>
        assert(new String(box.parseCollReg[Byte](0), UTF_8) == LD2Genesis.CreationNames(i * 2))
      }
    }
  }

  property("A token/token pool is created the same way, in canonical order") {
    withCtx { ctx =>
      val owner = contractOf(creator(ctx))
      val (low, high) = if (BigInt(litId.getBytes) < BigInt(tokenA.getBytes)) (litId, tokenA) else (tokenA, litId)
      val seed = FullRangeSeed(Some(low), high, 50L * erg, 80L * erg, Rent, LD2Genesis.DefaultFullRangePolicy)
      val txs = LD2Genesis.fullRangeCreation(ctx, v2(ctx), creationBox(ctx, LD2Genesis.fullRangeRequest(v2(ctx), seed, owner)),
        advancer(ctx).getAddress)
      txs.foreach(tx => accepts(advancer(ctx), tx))
      val pool = InputUTXO(txs.last.getOutputs.get(0).convertToInputWith(txs.last.getId, 0))
      assert(pool.value == Rent && pool.tokens(1) == Token(low, 50L * erg))
      // The same pair the other way round stops at the request.
      val flipped = raw(ctx, Seq(0L, 80L * erg, 50L * erg) ++ LD2Genesis.DefaultFullRangePolicy,
        Seq(high.getBytes, low.getBytes, owner.propBytes), Seq(Token(high, 80L * erg), Token(low, 50L * erg)),
        LD2Genesis.creationValue(seed))
      val box = creationBox(ctx, flipped)
      rejectsAtSigning(advancer(ctx), stage(ctx, box, outputsOf(ctx, box)))
    }
  }

  property("The request's first spend checks the fees, the reserves held and the ERG every later stage needs") {
    withCtx { ctx =>
      val owner = contractOf(creator(ctx))
      def firstStage(terms: Seq[Long], tokens: Seq[Token] = Seq(Token(litId, 200L * erg)),
                     value: Long = LD2Genesis.creationValue(ergLit())): UnsignedTransaction = {
        val box = creationBox(ctx, raw(ctx, terms, Seq(Array.emptyByteArray, litId.getBytes, owner.propBytes), tokens, value))
        stage(ctx, box, outputsOf(ctx, box))
      }
      val base = Seq(0L, 100L * erg, 200L * erg)
      accepts(advancer(ctx), firstStage(base ++ Seq(9900L, 9955L, 20L, 15L)))
      // The CL bounds: public fee 0.10% to 5%, protected up to the public, each paid-out part within its fee.
      accepts(advancer(ctx), firstStage(base ++ Seq(9500L, 10000L, 500L, 0L)))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ Seq(9499L, 9955L, 20L, 15L)))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ Seq(9991L, 9995L, 9L, 5L)))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ Seq(9900L, 9899L, 20L, 15L)))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ Seq(9900L, 9955L, 101L, 15L)))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ Seq(9900L, 9955L, 20L, 46L)))
      // The reserves exactly: one raw unit off, or a token beside them.
      rejectsAtSigning(advancer(ctx), firstStage(base ++ LD2Genesis.DefaultFullRangePolicy, Seq(Token(litId, 200L * erg - 1))))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ LD2Genesis.DefaultFullRangePolicy,
        Seq(Token(litId, 200L * erg), Token(tokenA, 1L))))
      // 1 nanoERG short of the X reserve, the minimum rent and every later box and fee.
      val least = 100L * erg + LDHelpers.MIN_RENT + LDHelpers.VAULT_MIN + LDHelpers.PROVISION_MIN +
        LDGenesisBuilder.NFT_BOX_VALUE + 4L * fee
      accepts(advancer(ctx), firstStage(base ++ LD2Genesis.DefaultFullRangePolicy, value = least))
      rejectsAtSigning(advancer(ctx), firstStage(base ++ LD2Genesis.DefaultFullRangePolicy, value = least - 1))
      // No reserve at all.
      rejectsAtSigning(advancer(ctx), firstStage(Seq(0L, 0L, 200L * erg) ++ LD2Genesis.DefaultFullRangePolicy))
    }
  }

  property("Each stage mints exactly its token into the next stage box, which keeps the terms and pays one fee") {
    withCtx { ctx =>
      val owner = contractOf(creator(ctx))
      val boxes = chain(ctx, LD2Genesis.fullRangeRequest(v2(ctx), ergLit(), owner))
      def next(outs: Seq[UTXO])(change: UTXO => UTXO): Seq[UTXO] = change(outs.head) +: outs.tail
      boxes.take(3).foreach { box =>
        val outs = outputsOf(ctx, box)
        val minted = outs.head.tokens.find(_.id == box.id).get
        val wrongAmount = if (minted.amount == 1L) 2L else minted.amount - 1L
        accepts(advancer(ctx), stage(ctx, box, outs))
        // A second mint elsewhere: the token would not be the pool's alone.
        rejectsAtSigning(advancer(ctx), stage(ctx, box, outs :+ UTXO(contractOf(advancer(ctx)), erg, Seq(Token(box.id, 1L))),
          extra = Seq(inputAt(UTXO(contractOf(advancer(ctx)), 2L * erg), ctx, 1, "c9" * 32))))
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o =>
          o.copy(tokens = o.tokens.map(t => if (t.id == box.id) Token(t.id, wrongAmount) else t)))))
        // The advancer keeping 1 nanoERG more than the fee.
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(value = o.value - 1)), txFee = fee + 1))
        // Terms, creator or token name changed.
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(registers = o.registers.updated(4,
          byteColls(Seq(Array.emptyByteArray, litId.getBytes, contractOf(advancer(ctx)).propBytes)))))))
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(registers = o.registers.updated(0,
          bytes("LithosDex V2".getBytes(UTF_8)))))))
        // Under another script.
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(contract = contractOf(advancer(ctx))))))
        // Extra R9 on the next stage box, of matching or mismatched type.
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(registers = o.registers :+ bytes(Array[Byte](1))))))
        rejectsAtSigning(advancer(ctx), stage(ctx, box, next(outs)(o => o.copy(registers = o.registers :+ ErgoValue.of(7L)))))
      }
      // A stage-0 request created with a stray R9 still advances cleanly into a stage-1 box without R9.
      val dirtyReq = LD2Genesis.fullRangeRequest(v2(ctx), ergLit(), owner)
      val dirtyBox = creationBox(ctx, dirtyReq.copy(registers = dirtyReq.registers :+ ErgoValue.of(9L)), tag = "c8")
      accepts(advancer(ctx), stage(ctx, dirtyBox, outputsOf(ctx, dirtyBox)))
    }
  }

  property("The last stage creates the pool, its vault and first provision under their own scripts, and the owner NFT") {
    withCtx { ctx =>
      val owner = contractOf(creator(ctx))
      val box = chain(ctx, LD2Genesis.fullRangeRequest(v2(ctx), ergLit(), owner)).last
      val outs = outputsOf(ctx, box)
      def at(i: Int)(change: UTXO => UTXO): Seq[UTXO] = outs.updated(i, change(outs(i)))
      accepts(advancer(ctx), stage(ctx, box, outs))
      val other = contractOf(advancer(ctx))
      // The vault or first provision under the advancer's key, the owner NFT sent to it.
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(1)(_.copy(contract = other))))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(2)(_.copy(contract = other))))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(3)(_.copy(contract = other))))
      // A provision guard pinning another pool's logic, and the pool naming it.
      val elsewhere = v2(ctx).fullRangePool(LD2Scripts.FullRangeIds(poolNft, vaultNft, provToken, None, litId))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(2)(_.copy(contract = elsewhere.provisionGuard))))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(0)(p => p.copy(registers = p.registers.updated(3,
        byteColls(Seq(Array.emptyByteArray, litId.getBytes, box.tokens(1).id.getBytes, box.tokens(2).id.getBytes,
          elsewhere.provisionGuard.hashedPropBytes)))))))
      // The pool 1 nanoERG short, its fees changed, or the provision claiming one share more.
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(0)(p => p.copy(value = p.value - 1)), txFee = fee + 1))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(0)(p => p.copy(registers = p.registers.updated(0,
        longs(9500L, 9955L, 20L, 15L))))))
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(2)(p => p.copy(registers = p.registers.updated(3,
        ErgoValue.of(LDHelpers.GENESIS_SUPPLY - LDHelpers.MIN_SUPPLY + 1L))))))
      // The vault starting with a checkpoint above zero.
      rejectsAtSigning(advancer(ctx), stage(ctx, box, at(1)(v => v.copy(registers = Seq(ErgoValue.of(BigInteger.ONE),
        ErgoValue.of(BigInteger.ZERO))))))
      // Extra unread registers on any stage-3 output (pool R9, vault R6, provision R8, owner R7),
      // tested with both Coll[Byte] and another type; an R8 on provOut would otherwise lock the LP.
      for {
        outIdx <- 0 to 3
        extraReg <- Seq(bytes(Array[Byte](1)), ErgoValue.of(7L))
      } {
        rejectsAtSigning(advancer(ctx), stage(ctx, box, at(outIdx)(o => o.copy(registers = o.registers :+ extraReg))))
      }
    }
  }

  property("The per-pool scripts the client derives are the ones the creation logic rebuilds") {
    withCtx { ctx =>
      val ids = LD2Scripts.FullRangeIds(poolNft, vaultNft, provToken, None, litId)
      val scripts = v2(ctx).fullRangePool(ids)
      // The vault keeps its template's shape, and the guard pins the provision logic the client
      // compiles for these identities, which fullRangePool already requires equal to the splice.
      assert(scripts.vault.ergoTree.template.sameElements(v2(ctx).vaultTemplate.template.ergoTree.template))
      assert(scripts.provisionGuard.ergoTree.constants.exists(c =>
        c.value.asInstanceOf[Any] == Colls.fromArray(scripts.provisionLogic.hashedValueBytes)))
      val sizes = Seq("fullRangeCreate" -> v2(ctx).fullRangeCreate.propBytes.length,
        "fullRangeCreateLogic (value bytes)" -> v2(ctx).fullRangeCreateLogic.valueBytes.length)
      sizes.foreach { case (name, size) => println(f"[MEASURE] $name%-36s | bytes=$size%6d") }
      assert(v2(ctx).fullRangeCreate.propBytes.length <= 4096)
    }
  }
}
