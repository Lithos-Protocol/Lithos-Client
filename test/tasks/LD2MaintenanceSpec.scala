package tasks

import akka.actor.{ActorSystem, CoordinatedShutdown, Props}
import akka.testkit.{ExplicitlyTriggeredScheduler, TestActorRef, TestKit, TestProbe}
import com.typesafe.config.ConfigFactory
import org.mockito.Mockito.{never, timeout, verify, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
import transactions.engine.PublicTxRetry
import transactions.engine.execution.LD2Execution

import scala.concurrent.duration._

class LD2MaintenanceSpec extends TestKit(ActorSystem("LD2MaintenanceSpec",
  ConfigFactory.parseString("""akka.scheduler.implementation = "akka.testkit.ExplicitlyTriggeredScheduler"""")
    .withFallback(ConfigFactory.load())))
  with AnyFlatSpecLike with BeforeAndAfterAll with MockitoSugar {

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  "V2 maintenance" should "check refresh daily even when fee flushes run every ten minutes" in {
    val config = Configuration(ConfigFactory.parseString("""
      lithosdex-v2.client.enabled = true
      lithosdex-v2.maintenance {
        interval = 10 minutes
        minPendingNanoErg = 1
        refresh = true
        refreshProvisions = false
        advanceCreations = false
      }
    """).withFallback(system.settings.config))
    val dex = mock[LD2Execution]
    when(dex.maintain(Some(1L), None, refresh = false)).thenReturn(None)
    when(dex.maintain(None, None, refresh = true)).thenReturn(None)
    new LD2Maintenance(system, CoordinatedShutdown(system), config, dex)
    val timer = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

    timer.timePasses(10.minutes)
    verify(dex, timeout(1000)).maintain(Some(1L), None, refresh = false)
    timer.timePasses(23.hours + 49.minutes)
    verify(dex, never()).maintain(None, None, refresh = true)

    timer.timePasses(1.minute)
    verify(dex, timeout(1000)).maintain(None, None, refresh = true)
  }

  it should "schedule advanceCreations and refreshProvisions by default, leaving wallet flushes and refresh off" in {
    val config = Configuration(system.settings.config)
    val dex = mock[LD2Execution]
    when(dex.advanceCreations()).thenReturn(None)
    when(dex.maintainProvisions()).thenReturn(None)
    new LD2Maintenance(system, CoordinatedShutdown(system), config, dex)
    val timer = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

    timer.timePasses(5.minutes)
    verify(dex, timeout(1000)).advanceCreations()
    verify(dex, never()).maintain(None, None, refresh = true)
    verify(dex, never()).maintainProvisions()

    timer.timePasses(23.hours + 55.minutes)
    verify(dex, timeout(1000)).maintainProvisions()
    verify(dex, never()).maintain(None, None, refresh = true)
  }

  it should "schedule no client maintenance passes when lithosdex-v2.client.enabled is false" in {
    val config = Configuration(ConfigFactory.parseString("""
      lithosdex-v2.client.enabled = false
      lithosdex-v2.maintenance {
        interval = 5 minutes
        minPendingNanoErg = 1
        refresh = true
        refreshProvisions = true
        advanceCreations = true
      }
    """).withFallback(system.settings.config))
    val dex = mock[LD2Execution]
    new LD2Maintenance(system, CoordinatedShutdown(system), config, dex)
    val timer = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

    timer.timePasses(25.hours)
    verify(dex, never()).advanceCreations()
    verify(dex, never()).maintainProvisions()
    verify(dex, never()).maintain(Some(1L), None, refresh = false)
    verify(dex, never()).maintain(None, None, refresh = true)
  }

  it should "run fallback checks every five seconds, auction checks every ten seconds, and coalesce revisions during an active pass" in {
    val cfg = Configuration(system.settings.config)
    assert(configs.LD2FallbackExecutorConfig(cfg).interval == 5.seconds)
    assert(configs.LD2AuctionBuyerConfig(cfg).interval == 10.seconds)
    val timer = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
    val events = TestProbe()
    val release = new java.util.concurrent.CountDownLatch(1)
    val worker = TestActorRef[LD2Maintenance.PublicWorker](Props(new LD2Maintenance.PublicWorker(
      "test", PublicTxRetry.Interval, () => {
        events.ref ! "pass"
        release.await(5L, java.util.concurrent.TimeUnit.SECONDS)
        0
      })))
    try {
      timer.timePasses(1.second)
      events.expectMsg("pass")
      (1 to 20).foreach(_ => worker ! PublicTxRetry.Recheck)
      events.expectNoMessage(100.millis)
      release.countDown()
      events.expectMsg("pass")
      timer.timePasses(9.seconds)
      events.expectNoMessage(100.millis)
      timer.timePasses(1.second)
      events.expectMsg("pass")
    } finally {
      release.countDown()
      system.stop(worker)
    }
  }
}
