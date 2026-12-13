package net.enilink.platform.lift

import net.liftweb.common.Empty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.osgi.framework.Bundle

/**
 * Tests the order in which Lift-powered bundles are booted.
 */
class LiftLifecycleManagerTest {
  def bundle(name: String, id: Long): Bundle = {
    val b = Mockito.mock(classOf[Bundle])
    Mockito.when(b.getSymbolicName).thenReturn(name)
    Mockito.when(b.getBundleId).thenReturn(id)
    b
  }

  def config(startLevel: Int): LiftBundleConfig = LiftBundleConfig(Empty, Nil, Empty, startLevel)

  @Test
  def bundlesAreBootedByStartLevelAndThenBySymbolicName(): Unit = {
    val lift = bundle("net.enilink.platform.lift", 3)
    val web = bundle("net.enilink.platform.web", 1)
    val ldp = bundle("net.enilink.platform.ldp", 2)
    val early = bundle("z.early", 4)
    val bundles = Seq(web -> config(0), early -> config(-1), lift -> config(0), ldp -> config(0))

    val expected = Seq("z.early", "net.enilink.platform.ldp", "net.enilink.platform.lift", "net.enilink.platform.web")
    // the order doesn't depend on the order of the tracked bundles
    for (input <- bundles.permutations) {
      assertEquals(expected, LiftLifecycleManager.bootOrder(input).map(_._1.getSymbolicName), input.toString)
    }
  }
}
