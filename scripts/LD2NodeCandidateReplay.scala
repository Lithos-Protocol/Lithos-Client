package org.ergoplatform.nodeView.state

import com.sun.management.ThreadMXBean
import com.typesafe.config.ConfigFactory
import io.circe.parser.parse
import org.ergoplatform.ErgoBox
import org.ergoplatform.mining.CandidateGenerator
import org.ergoplatform.modifiers.history.header.Header
import org.ergoplatform.modifiers.mempool.ErgoTransaction
import org.ergoplatform.settings.{ErgoSettingsReader, ErgoValidationSettingsUpdate, Parameters}
import org.ergoplatform.settings.Parameters._
import scorex.util.encode.Base16
import sigma.data.ProveDlog
import sigma.serialization.SigmaSerializer

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/**
 * Replays the signed LD2ArbSourceSpec fixture against an Ergo node assembly in its own JVM.
 * It runs the node's JSON decoder, candidate collector, fee collection and block UTXO application
 * on disposable state. All inputs come from the fixture and no daemon, network or wallet is used.
 * Export the fixture with `-Dlithosdex.v2.nodeFixture=<output.json>` and `Test / fork := false`.
 * Compile this file with Scala 2.12 and the Ergo node assembly as its classpath, then invoke main.
 */
object LD2NodeCandidateReplay {
  private final case class Case(name: String, supplied: Seq[String], admitted: Seq[String], rejected: Seq[String])

  def main(args: Array[String]): Unit = {
    require(args.length == 2, "Usage: LD2NodeCandidateReplay <fixture.json> <empty-state-directory>")
    val fixture = parse(new String(Files.readAllBytes(Paths.get(args(0))), UTF_8)).fold(throw _, identity).hcursor
    val scratch = Paths.get(args(1))
    Files.createDirectories(scratch)
    val config = ConfigFactory.parseString("scorex.logging.level = WARN")
      .withFallback(ConfigFactory.parseResources("mainnet.conf"))
      .withFallback(ConfigFactory.defaultApplication())
      .withFallback(ConfigFactory.defaultReference())
      .resolve()
    val settings = ErgoSettingsReader.fromConfig(config)
    val parentHeight = fixture.get[Int]("parentHeight").fold(throw _, identity)
    val headers = fixture.get[Vector[Header]]("headers").fold(throw _, identity)
      .filter(_.height <= parentHeight).sortBy(-_.height)
    val parent = headers.head
    val paramJson = fixture.downField("parameters")
    val fields = Seq(
      StorageFeeFactorIncrease -> "storageFeeFactor",
      MinValuePerByteIncrease -> "minValuePerByte",
      MaxBlockSizeIncrease -> "maxBlockSize",
      MaxBlockCostIncrease -> "maxBlockCost",
      BlockVersion -> "blockVersion",
      TokenAccessCostIncrease -> "tokenAccessCost",
      InputCostIncrease -> "inputCost",
      DataInputCostIncrease -> "dataInputCost",
      OutputCostIncrease -> "outputCost"
    )
    val params = Parameters(paramJson.get[Int]("height").fold(throw _, identity),
      fields.map { case (key, name) => key -> paramJson.get[Int](name).fold(throw _, identity) }.toMap,
      ErgoValidationSettingsUpdate.empty)
    val publicKey = fixture.get[String]("minerPk").fold(throw _, identity)
    val miner = ProveDlog(ErgoTransaction.ecPointDecoder.decodeJson(io.circe.Json.fromString(publicKey))
      .fold(throw _, identity))
    val parentBoxes = fixture.get[Vector[String]]("parentBoxes").fold(throw _, identity)
      .map(bytes => ErgoBox.sigmaSerializer.parse(SigmaSerializer.startReader(Base16.decode(bytes).get)))
    val txJson = fixture.get[Map[String, io.circe.Json]]("transactions").fold(throw _, identity)
    val txs = txJson.map { case (name, json) =>
      val tx = ErgoTransaction.transactionDecoder.decodeJson(json).fold(throw _, identity)
      require(tx.id == json.hcursor.get[String]("id").fold(throw _, identity), s"$name changed ID in the node decoder")
      name -> tx
    }
    val baselineCases = Seq(
      Case("customer-opening", Seq("opening"), Seq("opening"), Seq.empty),
      Case("customer-chain", Seq("opening", "continuation"), Seq("opening", "continuation"), Seq.empty),
      Case("omitted-opening", Seq("continuation"), Seq.empty, Seq("continuation")),
      Case("reversed-chain", Seq("continuation", "opening"), Seq("opening"), Seq("continuation")),
      Case("fee-flush", Seq("flush"), Seq("flush"), Seq.empty),
      Case("rollup-fees", Seq("opening", "continuation", "rollupConversion", "rollupTopUp"),
        Seq("opening", "continuation", "rollupConversion", "rollupTopUp"), Seq.empty),
      Case("deferred-top-up", Seq("opening", "continuation", "rollupConversion"),
        Seq("opening", "continuation", "rollupConversion"), Seq.empty),
      Case("rollup-conversion-through-cl", Seq("opening", "continuation", "v2RollupConversion"),
        Seq("opening", "continuation", "v2RollupConversion"), Seq.empty),
      Case("missing-fee-conversion", Seq("opening", "continuation", "rollupTopUp"),
        Seq("opening", "continuation"), Seq("rollupTopUp")),
      Case("single-lot-v1-close", Seq("v1Close"), Seq("v1Close"), Seq.empty),
      Case("v2-group-close", Seq("v2GroupClose"), Seq("v2GroupClose"), Seq.empty),
      Case("flush-conflict", Seq("opening", "flush", "continuation"), Seq("opening", "continuation"), Seq("flush")),
      Case("independent-cl-close", Seq("flush", "clOnlyClose"), Seq("flush", "clOnlyClose"), Seq.empty),
      Case("unconfirmed-cl-order", Seq("fundOrder", "placeOrder", "unconfirmedClFill"),
        Seq("fundOrder", "placeOrder", "unconfirmedClFill"), Seq.empty),
      Case("missing-order-ancestry", Seq("placeOrder", "unconfirmedClFill"), Seq.empty,
        Seq("placeOrder", "unconfirmedClFill"))
    )
    val publicCustomers = Seq("publicOpening", "publicContinuation1", "publicContinuation2", "publicContinuation3")
    val closeCases = Seq(
      Case("active-v1-close", Seq("opening", "continuation", "activeV1Close"),
        Seq("opening", "continuation", "activeV1Close"), Seq.empty),
      Case("close-without-continuation", Seq("opening", "activeV1Close"), Seq("opening"), Seq("activeV1Close")),
      Case("ordinary-arb-after-close", Seq("opening", "continuation", "activeV1Close", "bridgeFirst", "bridgeSecond"),
        Seq("opening", "continuation", "activeV1Close", "bridgeFirst", "bridgeSecond"), Seq.empty),
      Case("miner-arb-after-no-trade-close", Seq("opening", "continuation", "reopenClose", "hubCycleFirst", "hubCycleSecond"),
        Seq("opening", "continuation", "reopenClose", "hubCycleFirst", "hubCycleSecond"), Seq.empty),
      Case("miner-arb-without-close", Seq("opening", "continuation", "hubCycleFirst", "hubCycleSecond"),
        Seq("opening", "continuation"), Seq("hubCycleFirst", "hubCycleSecond")),
      Case("fee-conversion-on-closed-hub", Seq("opening", "continuation", "activeV1Close", "closedHubConversion"),
        Seq("opening", "continuation", "activeV1Close", "closedHubConversion"), Seq.empty),
      Case("active-cl-group-close", Seq("fundOrder", "placeOrder", "unconfirmedClFill", "activeGroupClose"),
        Seq("fundOrder", "placeOrder", "unconfirmedClFill", "activeGroupClose"), Seq.empty),
      Case("public-fill-after-no-trade-close", publicCustomers ++ Seq("noTradeClose", "publicFallback"),
        publicCustomers ++ Seq("noTradeClose", "publicFallback"), Seq.empty),
      Case("public-fill-without-close", publicCustomers :+ "publicFallback", publicCustomers, Seq("publicFallback"))
    ).filter(scenario => scenario.supplied.forall(txs.contains))
    val cases = baselineCases ++ closeCases
    val holder = new BoxHolder(BoxHolder(parentBoxes).boxes) {
      override def sortedBoxes: Set[ErgoBox] =
        scala.collection.immutable.TreeSet.empty[ErgoBox](Ordering.by(box => Base16.encode(box.id))) ++ parentBoxes
    }
    val allocation = ManagementFactory.getThreadMXBean match {
      case bean: ThreadMXBean if bean.isThreadAllocatedMemoryEnabled =>
        () => bean.getThreadAllocatedBytes(Thread.currentThread().getId)
      case _ => () => 0L
    }
    val runtime = Runtime.getRuntime
    var peakUsedHeap = 0L
    val timings = Vector.newBuilder[(Double, Long)]
    val repetitions = 8
    for {
      round <- 0 until repetitions
      scenario <- cases
    } {
      val dir = Files.createTempDirectory(scratch, "candidate-")
      val seeded = UtxoState.fromBoxHolder(holder, None, dir.toFile, settings, params)
      val initial = seeded.stateContext
      val parentContext = new ErgoStateContext(headers, None, initial.genesisStateDigest, params,
        initial.validationSettings, initial.votingData)(settings.chainSettings)
      // The synthetic store starts at height zero. The collector also reads the parent's height
      // from stateContext when creating the fee reward, so install the fixture parent there.
      val state = new UtxoState(seeded.persistentProver, seeded.version, seeded.store, settings) {
        override def stateContext: ErgoStateContext = parentContext
      }
      try {
        require(state.rootDigest.sameElements(parent.stateRoot), "Fixture parent root differs from node UTXO root")
        val upcoming = parentContext.upcoming(miner.value, parent.timestamp + 1, parent.nBits,
          Array[Byte](0, 0, 0), ErgoValidationSettingsUpdate.empty, params.blockVersion)
        val supplied = (Seq("genesis") ++ scenario.supplied).map(txs)
        val admitted = (Seq("genesis") ++ scenario.admitted).map(txs)
        val allocatedBefore = allocation()
        val start = System.nanoTime()
        val (collected, invalid) = CandidateGenerator.collectTxs(miner, params.maxBlockCost, params.maxBlockSize,
          state, upcoming, supplied)
        val elapsed = (System.nanoTime() - start) / 1e6
        val allocated = allocation() - allocatedBefore
        peakUsedHeap = math.max(peakUsedHeap, runtime.totalMemory() - runtime.freeMemory())
        require(collected.map(_.id).filter(supplied.map(_.id).toSet) == admitted.map(_.id),
          s"${scenario.name} admitted ${collected.map(_.id)} but expected ${admitted.map(_.id)}")
        require(invalid == scenario.rejected.map(txs).map(_.id), s"${scenario.name} rejected $invalid")
        val digest = state.proofsForTransactions(collected).get._2
        state.applyTransactions(collected, parent.id, digest, upcoming).get
        if (round == 0) {
          println(s"PASS ${scenario.name} admitted=${scenario.admitted.mkString(",")} rejected=${scenario.rejected.mkString(",")}")
        } else {
          timings += ((elapsed, allocated))
        }
      } finally {
        state.closeStorage()
      }
    }
    val samples = timings.result()
    val elapsed = samples.map(_._1).sorted
    val allocated = samples.map(_._2).sorted
    val p95 = math.ceil(samples.size * 0.95).toInt - 1
    println(f"Candidate collection: ${samples.size} warm samples, p50=${elapsed(samples.size / 2)}%.2f ms, " +
      f"p95=${elapsed(p95)}%.2f ms, max=${elapsed.last}%.2f ms")
    println(s"Thread allocation: p95=${allocated(p95)} bytes, max=${allocated.last} bytes. Peak sampled JVM heap: $peakUsedHeap bytes.")
  }
}
