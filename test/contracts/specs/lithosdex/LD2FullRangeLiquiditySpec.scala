package contracts.specs.lithosdex

import lithosdex.v2.LD2Scripts
import lithosdex.v2.LD2Scripts.OpAdmin
import lithosdex.v2.LD2SwapMath.Reserves
import org.ergoplatform.appkit._
import org.scalatest.propspec.AnyPropSpec
import work.lithos.mutations.{InputUTXO, Token, UTXO}

/** Deposit, flush, claim, redeem, resize and provision renewal on a full-range pool under the shared register layout. */
class LD2FullRangeLiquiditySpec extends AnyPropSpec with LD2SettlementSpecBase {
  import LD2SettlementSpecBase._

  private val erg = Parameters.OneErg
  private val provisionValue = 600000000L
  private val vaultFloor = 100000000L
  private val shares = 100000000L

  private def scriptsOf(ctx: BlockchainContext, pool: FullRange): LD2Scripts.FullRangeScripts = v2(ctx).fullRangePool(pool.ids)

  private case class Lp(ctx: BlockchainContext) {
    val key: ErgoProver = proverWith(ctx, funderSecret)
    def funding(value: Long, tokens: Seq[Token] = Seq.empty, index: Int = 0, txId: String = "73" * 32): InputUTXO =
      inputAt(UTXO(contractOf(key), value, tokens), ctx, index, txId)
  }

  private def liquidity(ctx: BlockchainContext, pool: FullRange, sub: Byte, index: Int, vars: (Int, Int)*): InputUTXO =
    vars.foldLeft(poolInput(ctx, pool.box(ctx), v2(ctx).fullRange, OpAdmin, index, 0)
      .withCtxVar(2.toByte, ErgoValue.of(sub))) { case (box, (key, value)) => box.withCtxVar(key.toByte, ErgoValue.of(value)) }

  private def provision(ctx: BlockchainContext, pool: FullRange, owner: Array[Byte], held: Long,
                        accX: BigInt, accY: BigInt): UTXO =
    UTXO(scriptsOf(ctx, pool).provisionGuard, provisionValue, Seq(Token(provToken, 1L)),
      Seq(number(accX), number(accY), bytes(owner), ErgoValue.of(held)))

  private def vault(ctx: BlockchainContext, pool: FullRange, value: Long, y: Long, accX: BigInt, accY: BigInt): UTXO =
    UTXO(scriptsOf(ctx, pool).vault, value, Seq(Token(vaultNft, 1L)) ++ (if (y > 0) Seq(Token(litId, y)) else Seq.empty),
      Seq(number(accX), number(accY)))

  private val base = FullRange(ErgLit, Reserves(100L * erg, 200L * erg, 0, 0), accX = BigInt(10).pow(20), accY = BigInt(10).pow(20))

  property("Deposit mints the owner NFT and a provision for the shares it adds in proportion") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val source = lp.funding(40L * erg, Seq(Token(litId, 40L * erg)))
      val ownerId = source.id.getBytes
      def deposit(addY: Long, held: Long) = {
        val next = base.copy(reserves = Reserves(110L * erg, 200L * erg + addY, 0, 0), supply = base.supply + shares,
          provisionSupply = base.provisionSupply - 1)
        val pool = liquidity(ctx, base, 0, 1, 6 -> 1, 8 -> 2)
        build(ctx, Seq(source, pool), Seq(next.box(ctx), provision(ctx, base, ownerId, held, base.accX, base.accY),
          UTXO(contractOf(lp.key), erg / 100, Seq(Token(source.id, 1L)))), lp.key.getAddress)
      }
      accepts(lp.key, deposit(20L * erg, shares))
      rejectsAtSigning(lp.key, deposit(20L * erg - 1, shares))
      rejectsAtSigning(lp.key, deposit(20L * erg, shares + 1))
    }
  }

  property("Flush moves both pending balances to the vault and advances its checkpoints") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val pending = base.copy(pendingX = 5000L, pendingY = 7000L)
      def flush(vaultY: Long) = {
        val pool = liquidity(ctx, pending, 2, 0, 4 -> 1, 7 -> 1)
        val vaultIn = inputAt(vault(ctx, base, vaultFloor, 0L, 0, 0), ctx, 1, "7f" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(1.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(2.toByte, ErgoValue.of(1))
        build(ctx, Seq(pool, vaultIn, lp.funding(erg, index = 2)),
          Seq(base.box(ctx), vault(ctx, base, vaultFloor + 5000L, vaultY, base.accX, base.accY)), lp.key.getAddress)
      }
      accepts(lp.key, flush(7000L))
      rejectsAtSigning(lp.key, flush(6999L))
    }
  }

  property("Claim pays a provision its accrued fees from the vault and moves its checkpoints") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val ownerId = Array.fill[Byte](32)(0x44)
      val entry = BigInt(10).pow(19)
      val owedX = shares * (base.accX - entry) / Scale
      val owedY = shares * (base.accY - entry) / Scale
      def claim(paidY: Long) = {
        val prov = inputAt(provision(ctx, base, ownerId, shares, entry, entry), ctx, 0, "80" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(1))
          .withCtxVar(2.toByte, ErgoValue.of(2)).withCtxVar(3.toByte, ErgoValue.of(2))
          .withCtxVar(4.toByte, ErgoValue.of(3))
          .withCtxVar(64.toByte, bytes(scriptsOf(ctx, base).provisionLogic.valueBytes))
        val vaultIn = inputAt(vault(ctx, base, 2L * erg, 50L * erg, base.accX, base.accY), ctx, 1, "7f" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(0.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(2.toByte, ErgoValue.of(1))
        val unit = lp.funding(erg, Seq(Token(org.ergoplatform.sdk.ErgoId.create("44" * 32), 1L)), 2, "81" * 32)
        build(ctx, Seq(prov, vaultIn, unit), Seq(
          provision(ctx, base, ownerId, shares, base.accX, base.accY),
          vault(ctx, base, 2L * erg - owedX.toLong, 50L * erg - owedY.toLong, base.accX, base.accY),
          UTXO(contractOf(lp.key), math.max(owedX.toLong, erg / 100), Seq(Token(litId, paidY)), Seq(bytes(prov.id.getBytes))),
          UTXO(contractOf(lp.key), erg / 100, Seq(Token(org.ergoplatform.sdk.ErgoId.create("44" * 32), 1L)))),
          lp.key.getAddress)
      }
      accepts(lp.key, claim(owedY.toLong))
      rejectsAtSigning(lp.key, claim(owedY.toLong - 1))
    }
  }

  property("Redeem burns the owner NFT, returns the provision token and pays out proportional reserves") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val ownerToken = org.ergoplatform.sdk.ErgoId.create("44" * 32)
      val pool = base.copy(supply = 11L * shares, provisionSupply = 999L)
      val outX = (BigInt(pool.reserves.realX) * shares / pool.supply).toLong
      val outY = (BigInt(pool.reserves.realY) * shares / pool.supply).toLong
      def redeem(paidY: Long) = {
        val next = pool.copy(reserves = Reserves(pool.reserves.realX - outX, pool.reserves.realY - outY, 0, 0),
          supply = pool.supply - shares, provisionSupply = 1000L)
        val poolIn = liquidity(ctx, pool, 1, 0, 3 -> 1, 5 -> 2, 9 -> 1)
        val prov = inputAt(provision(ctx, pool, ownerToken.getBytes, shares, pool.accX, pool.accY), ctx, 1, "80" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(1.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(64.toByte, bytes(scriptsOf(ctx, pool).provisionLogic.valueBytes))
        val unit = lp.funding(erg, Seq(Token(ownerToken, 1L)), 2, "81" * 32)
        build(ctx, Seq(poolIn, prov, unit), Seq(next.box(ctx),
          UTXO(contractOf(lp.key), provisionValue + outX, Seq(Token(litId, paidY)), Seq(bytes(prov.id.getBytes)))),
          lp.key.getAddress, burn = Seq(Token(ownerToken, 1L)))
      }
      accepts(lp.key, redeem(outY))
      rejectsAtSigning(lp.key, redeem(outY - 1))
    }
  }

  property("Resize flushes the pool, pays the old shares' fees and moves reserves with the new share count") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val ownerToken = org.ergoplatform.sdk.ErgoId.create("44" * 32)
      val entry = BigInt(10).pow(19)
      val pool = base.copy(pendingX = 5000L, pendingY = 7000L)
      val owedX = (shares * (pool.accX - entry) / Scale).toLong
      val owedY = (shares * (pool.accY - entry) / Scale).toLong
      // The pool holds 100 ERG and 200 LIT over 10 provisions' worth of shares.
      def resize(newShares: Long, recorded: Long, short: Long = 0L) = {
        val dX = 10L * erg * (newShares - shares) / shares
        val dY = 20L * erg * (newShares - shares) / shares
        val next = pool.copy(reserves = Reserves(pool.reserves.realX + dX, pool.reserves.realY + dY, 0, 0),
          supply = pool.supply + newShares - shares, pendingX = 0L, pendingY = 0L)
        val poolIn = liquidity(ctx, pool, 3, 0, 3 -> 1, 4 -> 2, 5 -> 3, 6 -> 1, 7 -> 2, 8 -> 3, 9 -> 4)
        val prov = inputAt(provision(ctx, pool, ownerToken.getBytes, shares, entry, entry), ctx, 1, "80" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(3.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(64.toByte, bytes(scriptsOf(ctx, pool).provisionLogic.valueBytes))
        val vaultIn = inputAt(vault(ctx, pool, 2L * erg, 50L * erg, 0, 0), ctx, 2, "7f" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(1.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(2.toByte, ErgoValue.of(2))
        val unit = lp.funding(40L * erg, Seq(Token(ownerToken, 1L), Token(litId, 40L * erg)), 3, "81" * 32)
        val outX = math.max(-dX, 0L)
        val outY = math.max(-dY, 0L)
        build(ctx, Seq(poolIn, prov, vaultIn, unit), Seq(
          next.box(ctx),
          provision(ctx, pool, ownerToken.getBytes, recorded, pool.accX, pool.accY),
          vault(ctx, pool, 2L * erg + 5000L - owedX, 50L * erg + 7000L - owedY, pool.accX, pool.accY),
          UTXO(contractOf(lp.key), erg / 100, Seq(Token(ownerToken, 1L))),
          UTXO(contractOf(lp.key), math.max(erg / 100, owedX + outX), Seq(Token(litId, owedY + outY - short)),
            Seq(bytes(prov.id.getBytes)))),
          lp.key.getAddress)
      }
      accepts(lp.key, resize(2L * shares, 2L * shares))
      accepts(lp.key, resize(shares / 2, shares / 2))
      rejectsAtSigning(lp.key, resize(2L * shares, 2L * shares + 1))
      rejectsAtSigning(lp.key, resize(shares / 2, shares / 2, short = 1L))
    }
  }

  property("Anyone can renew a provision after 788,400 blocks, keeping its shares and checkpoints") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      // HEIGHT pinned past the renewal age; the mocked chain is younger than that.
      val height = 1000000
      val ownerId = Array.fill[Byte](32)(0x44)
      val entry = BigInt(10).pow(19)
      def refresh(age: Int, held: Long) = {
        val prov = inputAt(provision(ctx, base, ownerId, shares, entry, entry).setCreationHeight(height - age), ctx, 0, "80" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(1.toByte, ErgoValue.of(0))
          .withCtxVar(64.toByte, bytes(scriptsOf(ctx, base).provisionLogic.valueBytes))
        buildAt(ctx, height, Seq(prov, lp.funding(erg, index = 1)),
          Seq(provision(ctx, base, ownerId, held, entry, entry).setCreationHeight(height)), lp.key.getAddress)
      }
      accepts(lp.key, refresh(788401, shares))
      rejectsAtSigning(lp.key, refresh(788400, shares))
      rejectsAtSigning(lp.key, refresh(788401, shares - 1))
    }
  }

  property("Anyone can renew a vault after 525,600 blocks, keeping its tokens, checkpoints and value") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val height = 1000000
      val accX = BigInt(10).pow(19)
      val accY = BigInt(10).pow(19) * 2
      val held = vault(ctx, base, 2L * erg, 50L * erg, accX, accY)
      def refresh(age: Int, next: UTXO) = {
        val vaultIn = inputAt(held.setCreationHeight(height - age), ctx, 0, "7f" * 32)
          .withCtxVar(0.toByte, ErgoValue.of(2.toByte)).withCtxVar(2.toByte, ErgoValue.of(0))
        buildAt(ctx, height, Seq(vaultIn, lp.funding(erg, index = 1)), Seq(next.setCreationHeight(height)), lp.key.getAddress)
      }
      accepts(lp.key, refresh(525601, held))
      rejectsAtSigning(lp.key, refresh(525600, held))
      rejectsAtSigning(lp.key, refresh(525601, vault(ctx, base, 2L * erg, 50L * erg, accX + 1, accY)))
      rejectsAtSigning(lp.key, refresh(525601, vault(ctx, base, 2L * erg - 1, 50L * erg, accX, accY)))
      rejectsAtSigning(lp.key, refresh(525601, vault(ctx, base, 2L * erg, 50L * erg - 1, accX, accY)))
    }
  }

  // A settlement leg declares its terms in CTX(4) as Coll[Long]; the liquidity op reads CTX(4) as an
  // Int index. The logic requires V2 legs to spend under Op 1, so this only records how a typed read
  // of a variable of another type behaves: it fails the spend rather than reading as absent.
  property("A liquidity op refuses a variable it reads that holds another type") {
    withCtx { ctx =>
      val lp = Lp(ctx)
      val source = lp.funding(40L * erg, Seq(Token(litId, 40L * erg)))
      def deposit(terms: Boolean) = {
        val next = base.copy(reserves = Reserves(110L * erg, 220L * erg, 0, 0), supply = base.supply + shares,
          provisionSupply = base.provisionSupply - 1)
        val pool = liquidity(ctx, base, 0, 1, 6 -> 1, 8 -> 2)
        val declared = if (terms) pool.withCtxVar(4.toByte, longs(1L, 0L, 0L, 0L, 0L)) else pool
        build(ctx, Seq(source, declared), Seq(next.box(ctx), provision(ctx, base, source.id.getBytes, shares, base.accX, base.accY),
          UTXO(contractOf(lp.key), erg / 100, Seq(Token(source.id, 1L)))), lp.key.getAddress)
      }
      accepts(lp.key, deposit(terms = false))
      rejectsAtSigning(lp.key, deposit(terms = true))
    }
  }
}
