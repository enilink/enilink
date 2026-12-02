package net.enilink.platform.ldp

import net.liftweb.http.LiftRules

/**
 * Registers the generic read-only LDP view under /ldp/.
 */
class LiftModule {
  def boot(): Unit = {
    LiftRules.dispatch.append(GenericLdpService)
  }
}
