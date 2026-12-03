package net.enilink.platform.ldp

import net.liftweb.http.LiftRules

/**
 * Registers the generic read-only LDP view under /ldp/ and the model-scoped files under /files.
 */
class LiftModule {
  def boot(): Unit = {
    LiftRules.dispatch.append(GenericLdpService)
    // unreadable models are answered by the NotAllowedModel check of the lift module before;
    // FilesLdpService also checks write access and models outside the context model set
    LiftRules.dispatch.append(FilesLdpService)
  }
}
