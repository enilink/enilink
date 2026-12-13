package net.enilink.platform.ldp

import net.liftweb.http.LiftRules

/**
 * Registers the generic read-only LDP view under /ldp/ and the model-scoped files under /files.
 */
class LiftModule {
  def boot(): Unit = {
    LiftRules.dispatch.append(GenericLdpService)
    // FilesLdpService checks read and write access itself and answers in its own error format;
    // the generic ModelAccess.dispatch of the lift module is only appended after all modules have booted
    LiftRules.dispatch.append(FilesLdpService)
  }
}
