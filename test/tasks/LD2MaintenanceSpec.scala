package tasks

import akka.actor.{ActorSystem, CoordinatedShutdown}
import akka.testkit.{ExplicitlyTriggeredScheduler, TestKit}
import com.typesafe.config.ConfigFactory
import org.mockito.Mockito.{never, timeout, verify, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.Configuration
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
}
