package transactions.batching.lithosdex

import contracts.specs.emission.EmissionSpecBase
import lithosdex.LDHelpers
import lithosdex.v2._
import node.MutationConversions._
import node.model._
import org.ergoplatform.appkit.{ErgoValue, Parameters}
import org.ergoplatform.appkit.scalaapi.scalaLongType
import org.ergoplatform.sdk.ErgoId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sigma.Colls
import support.FakeNodeContext
import work.lithos.mutations.{InputUTXO, Token, UTXO}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.util.{Failure, Success}

class LD2ScanSupportSpec extends AnyFlatSpec with Matchers with EmissionSpecBase {

  private def toIndexed(box: InputUTXO): IndexedBox = {
    val in = box.input
    IndexedBox(
      NodeBox(box.id.toString, in.getTransactionId, box.value, in.getTransactionIndex, in.getCreationHeight,
        box.contract.ergoTreeHex, box.tokens.map(t => NodeAsset(t.id.toString, t.amount)),
        NodeRegisters.fromOrdered(box.registers.map(_.toHex))),
      "", in.getCreationHeight, 0L
    )
  }

  private def referenceBytes(box: NodeBox, digest: Array[Byte], regs: Seq[String]): Array[Byte] = {
    val bytes = new java.io.ByteArrayOutputStream()
    val out = new java.io.DataOutputStream(bytes)
    def field(s: String): Unit = {
      val raw = s.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      out.writeInt(raw.length)
      out.write(raw)
    }
    out.write(digest)
    field(box.boxId)
    field(box.transactionId)
    out.writeInt(box.index)
    out.writeInt(box.creationHeight)
    out.writeLong(box.value)
    out.writeInt(box.assets.size)
    box.assets.foreach { a => field(a.tokenId); out.writeLong(a.amount) }
    out.writeInt(regs.size)
    regs.foreach(field)
    bytes.toByteArray
  }

  "LD2ScanSupport raw pre-filters" should "match full parse + expiry equivalence across valid, malformed, wrong-ID and expired boxes" in {
    val (node, _, _) = FakeNodeContext()
    val network = node.getNetwork
    val tokenY = LDHelpers.getTokenY(network)
    val tokenZ = ErgoId.create("88" * 32)
    val settlementNft = ErgoId.create("71" * 32)
    val scripts = LD2Scripts(network, LD2Scripts.Protocol.forNetwork(network, settlementNft))
    val venueId = ErgoId.create("41" * 32)
    val erg = Parameters.OneErg

    node.getClient.execute { ctx =>
      val key = lender(ctx)
      val recipient = contractOf(key)
      val cancel = key.getAddress.getSigmaBoolean
      val height = ctx.getHeight
      val minExpiry = height + 1

      val validOrder = inputAt(LD2Orders.fund(scripts, recipient, cancel,
        LD2Orders.Terms(None, Some(tokenY), erg, 100L, 500L, LD2Settlement.Params().minLithosFeeErg,
          0L, 0, minExpiry + 5, Vector(venueId))), ctx, 0, "10" * 32)
      val boundaryExpiredOrder = inputAt(LD2Orders.fund(scripts, recipient, cancel,
        LD2Orders.Terms(None, Some(tokenY), erg, 100L, 500L, LD2Settlement.Params().minLithosFeeErg,
          0L, 0, minExpiry, Vector(venueId))), ctx, 1, "10" * 32)
      val emptyOrder = inputAt(UTXO(scripts.order, Parameters.MinFee), ctx, 2, "10" * 32)
      val badR6Order = toIndexed(validOrder).box.copy(
        additionalRegisters = toIndexed(validOrder).box.additionalRegisters.copy(
          values = toIndexed(validOrder).box.additionalRegisters.values.updated("R6", ErgoValue.of(42L).toHex)
        )
      )
      val gappedRegsOrder = toIndexed(validOrder).box.copy(
        additionalRegisters = NodeRegisters(toIndexed(validOrder).box.additionalRegisters.values - "R4")
      )
      val wrongTreeOrder = toIndexed(validOrder).box.copy(ergoTree = scripts.buyLit.ergoTreeHex)
      val idMismatchOrder = toIndexed(validOrder).box.copy(boxId = "ff" * 32)

      val orderCases = Vector(
        toIndexed(validOrder).box,
        toIndexed(boundaryExpiredOrder).box,
        toIndexed(emptyOrder).box,
        badR6Order,
        gappedRegsOrder,
        wrongTreeOrder,
        idMismatchOrder
      )

      orderCases.foreach { box =>
        val fullOk = scala.util.Try(box.toInputUTXO(ctx)).filter(_.id.toString == box.boxId)
          .flatMap(LD2Orders.parse(_, scripts)).toOption
          .exists(_.terms.expiryHeight > minExpiry)
        val preOk = LD2ScanSupport.prefilterOrder(box, scripts.order.ergoTreeHex, box.additionalRegisters.ordered, minExpiry)
        // Prefilter must never reject any box that full parse + expiry accepts (zero false negatives).
        if (fullOk) preOk shouldBe true
        // Prefilter + shared-contract conversion + parse must match full path exactly on every case.
        val fastOk = preOk && LD2ScanSupport.toInputWithContract(
          box, scripts.order, scripts.order.ergoTreeHex, box.additionalRegisters.ordered, ctx
        ).flatMap(LD2Orders.parse(_, scripts).toOption).exists(_.terms.expiryHeight > minExpiry)
        fastOk shouldBe fullOk
      }
      // Specifically confirm cheap rejections skip full parse on empty, expired, bad R6, gapped registers, wrong tree.
      LD2ScanSupport.prefilterOrder(toIndexed(emptyOrder).box, scripts.order.ergoTreeHex, toIndexed(emptyOrder).box.additionalRegisters.ordered, minExpiry) shouldBe false
      LD2ScanSupport.prefilterOrder(toIndexed(boundaryExpiredOrder).box, scripts.order.ergoTreeHex, toIndexed(boundaryExpiredOrder).box.additionalRegisters.ordered, minExpiry) shouldBe false
      LD2ScanSupport.prefilterOrder(badR6Order, scripts.order.ergoTreeHex, badR6Order.additionalRegisters.ordered, minExpiry) shouldBe false
      LD2ScanSupport.prefilterOrder(gappedRegsOrder, scripts.order.ergoTreeHex, gappedRegsOrder.additionalRegisters.ordered, minExpiry) shouldBe false
      LD2ScanSupport.prefilterOrder(wrongTreeOrder, scripts.order.ergoTreeHex, wrongTreeOrder.additionalRegisters.ordered, minExpiry) shouldBe false

      // Streams & limit orders (9-long and 10-long R6)
      val validStream = inputAt(LD2Streams.fund(scripts, recipient, cancel,
        LD2Streams.Terms(None, Some(tokenY), erg, 100L, 500L, LD2Settlement.Params().minLithosFeeErg, 0L,
          3, height, 1, minExpiry + 20, Vector(venueId))), ctx, 0, "11" * 32)
      val expiredStream = inputAt(LD2Streams.fund(scripts, recipient, cancel,
        LD2Streams.Terms(None, Some(tokenY), erg, 100L, 500L, LD2Settlement.Params().minLithosFeeErg, 0L,
          2, height - 1, 1, minExpiry, Vector(venueId))), ctx, 1, "11" * 32)
      val validLimit = inputAt(LD2Streams.fundLimit(scripts, recipient, cancel,
        LD2Streams.LimitTerms(None, Some(tokenY), 3L * erg, 6L * erg, 3L * erg, erg, 500L,
          LD2Settlement.Params().minLithosFeeErg, 0L, height, 1, minExpiry + 20, Vector(venueId))), ctx, 2, "11" * 32)
      Vector(validStream, expiredStream, validLimit).map(toIndexed(_).box).foreach { box =>
        val fullOk = scala.util.Try(box.toInputUTXO(ctx)).filter(_.id.toString == box.boxId)
          .flatMap(LD2Streams.parseAny(_, scripts)).toOption
          .exists(_.terms.expiryHeight > minExpiry)
        val preOk = LD2ScanSupport.prefilterStream(box, scripts.streamOrder.ergoTreeHex, box.additionalRegisters.ordered, minExpiry)
        if (fullOk) preOk shouldBe true
        val fastOk = preOk && LD2ScanSupport.toInputWithContract(
          box, scripts.streamOrder, scripts.streamOrder.ergoTreeHex, box.additionalRegisters.ordered, ctx
        ).flatMap(LD2Streams.parseAny(_, scripts).toOption).exists(_.terms.expiryHeight > minExpiry)
        fastOk shouldBe fullOk
      }
      LD2ScanSupport.prefilterStream(toIndexed(expiredStream).box, scripts.streamOrder.ergoTreeHex,
        toIndexed(expiredStream).box.additionalRegisters.ordered, minExpiry) shouldBe false

      // Chained order
      val validChain = inputAt(LD2Chains.fund(scripts, recipient, cancel,
        LD2Chains.Terms(Vector(LD2Chains.Step(None, 2L * erg), LD2Chains.Step(Some(tokenY), erg), LD2Chains.Step(Some(tokenZ), erg)),
          500L, LD2Settlement.Params().minLithosFeeErg, 0L, minExpiry + 20, Vector(venueId))), ctx, 0, "12" * 32)
      val expiredChain = inputAt(LD2Chains.fund(scripts, recipient, cancel,
        LD2Chains.Terms(Vector(LD2Chains.Step(None, 2L * erg), LD2Chains.Step(Some(tokenY), erg), LD2Chains.Step(Some(tokenZ), erg)),
          500L, LD2Settlement.Params().minLithosFeeErg, 0L, minExpiry, Vector(venueId))), ctx, 1, "12" * 32)
      LD2ScanSupport.prefilterChain(toIndexed(validChain).box, scripts.chainOrder.ergoTreeHex,
        toIndexed(validChain).box.additionalRegisters.ordered, minExpiry) shouldBe true
      LD2ScanSupport.prefilterChain(toIndexed(expiredChain).box, scripts.chainOrder.ergoTreeHex,
        toIndexed(expiredChain).box.additionalRegisters.ordered, minExpiry) shouldBe false

      // BuyLit
      val validBuyLit = inputAt(LD2BuyLits.made(scripts, recipient, 1L, LD2Settlement.Params()), ctx, 0, "13" * 32)
      val surplus = inputAt(LD2Chains.surplusBox(scripts,
        Vector(LD2Chains.SurplusShare(venueId, tokenY.getBytes, 100L)), tokenZ.getBytes, 5L,
        validChain.id.getBytes, height), ctx, 0, "14" * 32)
      Vector(validOrder, validStream, validLimit, validChain, validBuyLit, surplus).foreach { input =>
        val box = toIndexed(input).box
        val digest = input.contract.hashedPropBytes
        val fields = box.additionalRegisters.ordered
        val encoded = LD2ScanSupport.BoxFingerprint.encoded(box, digest, fields)
        encoded.toVector shouldBe referenceBytes(box, digest, fields).toVector
        // A non-ASCII field grows beyond the initial estimate and must leave no trailing capacity.
        val expanded = fields :+ "\u00e9"
        LD2ScanSupport.BoxFingerprint.encoded(box, digest, expanded).toVector shouldBe
          referenceBytes(box, digest, expanded).toVector
      }
      val dustBuyLit = inputAt(UTXO(scripts.buyLit, LD2Settlement.BuyLitKeepErg, Seq.empty, validBuyLit.registers), ctx, 1, "13" * 32)
      val tokenBuyLit = inputAt(UTXO(scripts.buyLit, validBuyLit.value, Seq(Token(tokenY, 1L)), validBuyLit.registers), ctx, 2, "13" * 32)
      LD2ScanSupport.prefilterBuyLit(toIndexed(validBuyLit).box, scripts.buyLit.ergoTreeHex, toIndexed(validBuyLit).box.additionalRegisters.ordered) shouldBe true
      LD2ScanSupport.prefilterBuyLit(toIndexed(dustBuyLit).box, scripts.buyLit.ergoTreeHex, toIndexed(dustBuyLit).box.additionalRegisters.ordered) shouldBe false
      LD2ScanSupport.prefilterBuyLit(toIndexed(tokenBuyLit).box, scripts.buyLit.ergoTreeHex, toIndexed(tokenBuyLit).box.additionalRegisters.ordered) shouldBe false
    }
  }

  "LD2ScanSupport.ParseCache" should "bind verdicts to full box content, enforce size/count bounds, and expire negative entries" in {
    val treeHash = Array.fill[Byte](32)(7)
    val baseBox = NodeBox("aa" * 32, "bb" * 32, 2000000L, 0, 100, "0008cd", Seq.empty,
      NodeRegisters.fromOrdered(Seq(ErgoValue.of(Colls.fromArray(Array(1L, 2L)), scalaLongType).toHex)))
    val tamperedBox = baseBox.copy(value = 2000001L)

    val fp1 = LD2ScanSupport.BoxFingerprint.of(baseBox, treeHash, baseBox.additionalRegisters.ordered)
    val fp2 = LD2ScanSupport.BoxFingerprint.of(tamperedBox, treeHash, tamperedBox.additionalRegisters.ordered)
    fp1 should not equal fp2

    val cache = new LD2ScanSupport.ParseCache[String](
      maxPositiveEntries = 8,
      maxPositiveBytes = 8L * 1024L,
      maxNegativeEntries = 8,
      maxNegativeBytes = 8L * 1024L,
      negativeTtlMs = 40L
    )
    cache.putPositive(fp1, "ok")
    cache.getPositive(fp1) shouldBe Some("ok")
    cache.getPositive(fp2) shouldBe None

    cache.putNegative(fp2)
    cache.isNegative(fp2) shouldBe true
    Thread.sleep(70L)
    cache.isNegative(fp2) shouldBe false

    // Count/weight bound eviction under flood
    (0 until 64).foreach { i =>
      val b = baseBox.copy(boxId = f"$i%064x", index = i)
      val fp = LD2ScanSupport.BoxFingerprint.of(b, treeHash, b.additionalRegisters.ordered)
      cache.putPositive(fp, s"v-$i")
    }
    // The cache evicts on a background thread, shortly after the writes
    val settled = System.nanoTime() + 5000000000L
    while (cache.estimatedPositiveSize > 16L && System.nanoTime() < settled) Thread.sleep(5L)
    cache.estimatedPositiveSize should be <= 16L
  }

  "LD2ScanSupport.scanResilient" should "recover transient page failures on single retry, retain page-1 orders on permanent failure, and sweep beyond cap via rotating cursor" in {
    def fakeBox(i: Int, valid: Boolean): IndexedBox = IndexedBox(
      NodeBox(f"$i%064x", "11" * 32, if (valid) 2000000L else 1000000L, i, 100, "00", Seq.empty, NodeRegisters.empty),
      "", 100, i.toLong
    )

    // 1. Transient page-2 failure recovers on single same-parent retry
    val p0 = Vector.tabulate(200)(i => fakeBox(i, valid = i < 3))
    val p1 = Vector.tabulate(50)(i => fakeBox(200 + i, valid = i < 2))
    val attempts = new AtomicInteger(0)
    val (recoveredItems, recMetrics) = LD2ScanSupport.scanResilient[String](
      kind = "order",
      tracked = false,
      read = p =>
        if (p.offset == 0) Success(p0)
        else if (p.offset == 200 && attempts.getAndIncrement() == 0) Failure(new java.io.IOException("transient"))
        else Success(p1),
      sameParent = () => true,
      deadline = 5.seconds.fromNow,
      cursor = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
    )(b => if (b.value > 1000000L) LD2ScanSupport.Accepted(b.boxId, cacheHit = false) else LD2ScanSupport.Rejected(cacheHit = false))

    recoveredItems should have size 5
    recMetrics.revalidated shouldBe 1
    recMetrics.recovered shouldBe 1
    recMetrics.incompletePages shouldBe 0
    recMetrics.parseRejected shouldBe 245

    // 2. Permanent page-2 failure retains page-1 orders and increments incompletePages
    val (retainedItems, failMetrics) = LD2ScanSupport.scanResilient[String](
      kind = "order",
      tracked = false,
      read = p => if (p.offset == 0) Success(p0) else Failure(new java.io.IOException("down")),
      sameParent = () => true,
      deadline = 5.seconds.fromNow,
      cursor = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)
    )(b => if (b.value > 1000000L) LD2ScanSupport.Accepted(b.boxId, cacheHit = false) else LD2ScanSupport.Rejected(cacheHit = false))

    retainedItems should have size 3
    failMetrics.revalidated shouldBe 1
    failMetrics.recovered shouldBe 0
    failMetrics.incompletePages shouldBe 1

    // 3. scanComplete never returns partial venue sets on permanent failure
    val venueFail = LD2ScanSupport.scanComplete[String](
      kind = "full-range pool",
      read = p => if (p.offset == 0) Success(p0) else Failure(new java.io.IOException("down")),
      sameParent = () => true,
      deadline = 5.seconds.fromNow
    )(b => if (b.value > 1000000L) Some(b.boxId) else None)
    venueFail.isFailure shouldBe true

    // 4. Rotating older-offset window surfaces live orders buried beyond 2,000 junk boxes across passes
    val junk = Vector.tabulate(2000)(i => fakeBox(i, valid = false))
    val buried = Vector.tabulate(5)(i => fakeBox(2000 + i, valid = true))
    val fullBook = junk ++ buried
    val cursor = new AtomicInteger(LD2ScanSupport.DefaultNewestWindow)

    val (pass1, m1) = LD2ScanSupport.scanResilient[String](
      kind = "order", tracked = false,
      read = p => Success(fullBook.slice(p.offset, p.offset + p.limit)),
      sameParent = () => true, deadline = 5.seconds.fromNow, cursor = cursor
    )(b => if (b.value > 1000000L) LD2ScanSupport.Accepted(b.boxId, cacheHit = false) else LD2ScanSupport.Rejected(cacheHit = false))

    pass1 shouldBe empty
    m1.capExhausted shouldBe true
    m1.boxesScanned shouldBe 2000
    cursor.get() shouldBe 2000

    val (pass2, m2) = LD2ScanSupport.scanResilient[String](
      kind = "order", tracked = false,
      read = p => Success(fullBook.slice(p.offset, p.offset + p.limit)),
      sameParent = () => true, deadline = 5.seconds.fromNow, cursor = cursor
    )(b => if (b.value > 1000000L) LD2ScanSupport.Accepted(b.boxId, cacheHit = false) else LD2ScanSupport.Rejected(cacheHit = false))

    pass2 should have size 5
    pass2.toSet shouldBe buried.map(_.boxId).toSet
    m2.olderWindowOffset shouldBe 2000
    cursor.get() shouldBe LD2ScanSupport.DefaultNewestWindow
  }
}
