package net.enilink.platform.ldp

import net.enilink.komma.core.{IReference, IStatement, IValue, Statement}
import net.enilink.komma.model.IModel
import net.enilink.platform.core.security.{ISecureModelSet, SecurityUtil}
import net.enilink.platform.lift.util.Globals
import net.liftweb.http.Req

import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/**
 * Helpers for LDP endpoints that expose existing models: ACL checks and resource descriptions.
 */
trait ModelLdpSupport {
  self: LDPHelper =>

  /** Same check as [[net.enilink.platform.lift.util.NotAllowedModel]], for the user and their groups. */
  protected def canRead(m: IModel): Boolean = m.getModelSet match {
    case sms: ISecureModelSet => SecurityUtil.isReadableBy(sms, m.getURI, contextAgents)
    case _ => true
  }

  /**
   * Tests if the current user, directly or through one of their groups, may change the model in any way
   * (write mode is not `null`).
   */
  protected def canWrite(m: IModel): Boolean = m.getModelSet match {
    case sms: ISecureModelSet => SecurityUtil.writeModeFor(sms, m.getURI, contextAgents) != null
    case _ => true
  }

  /** The current user and their groups. */
  private def contextAgents = SecurityUtil.getAgents(Globals.contextUser.vend.getURI)

  /** Concise bounded description: asserted triples of the resource and, recursively, of its blank nodes. */
  protected def describe(model: IModel, resource: IReference): List[IStatement] = {
    val manager = model.getManager
    val seen = mutable.Set[IReference]()
    val result = ListBuffer[IStatement]()

    def visit(subject: IReference): Unit = if (seen.add(subject)) {
      manager.matchAsserted(subject, null, null).toList.asScala.foreach { stmt =>
        val obj = stmt.getObject match {
          case v: IValue => v
          case other => manager.toValue(other) // literals may be mapped to Java objects
        }
        result += new Statement(stmt.getSubject, stmt.getPredicate, obj)
        obj match {
          case ref: IReference if ref.getURI == null => visit(ref)
          case _ =>
        }
      }
    }

    visit(resource)
    result.toList
  }

  protected def includeContainment(req: Req): Boolean = {
    val prefs: Int = ReqBodyHelper.preference(req.header(PREFER).openOr(null)).asScala.head._1
    (prefs & PreferenceHelper.INCLUDE_CONTAINMENT) != 0
  }
}
