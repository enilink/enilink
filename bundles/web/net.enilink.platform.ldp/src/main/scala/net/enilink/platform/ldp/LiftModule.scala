package net.enilink.platform.ldp

import net.liftweb.http.LiftRules

/**
 * Registers the generic read-only LDP view under /ldp/ and the model-scoped files under /files.
 */
class LiftModule {
  def boot(): Unit = {
    LiftRules.dispatch.append(GenericLdpService)
    // prepended to run before the generic NotAllowedModel check of the lift module:
    // FilesLdpService checks model ACLs itself and reports unreadable models as missing
    LiftRules.dispatch.prepend(FilesLdpService)
  }
}
