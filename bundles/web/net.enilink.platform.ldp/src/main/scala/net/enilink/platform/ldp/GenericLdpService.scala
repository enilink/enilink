package net.enilink.platform.ldp

import net.enilink.komma.core._
import net.enilink.komma.model.{IModel, IModelSet}
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.{Box, Empty, Failure, Full}
import net.liftweb.http.{LiftResponse, PlainTextResponse, Req}
import net.liftweb.util.Helpers.{tryo, urlEncode}

import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

/**
 * Read-only Linked Data Platform view on arbitrary models.
 *
 * LDP structure is synthesized on the fly, the models don't need to contain any ldp:* triples:
 *
 *  - `GET /ldp/` – basic container that contains all models readable by the current user
 *  - `GET /ldp/?model=M` – basic container for model M that contains all IRI subjects of M
 *  - `GET /ldp/?model=M&resource=R` – RDF source with the triples of R (incl. blank node closure)
 *
 * Model and resource IRIs are passed as query parameters, as arbitrary IRIs (URNs, fragments, foreign
 * hosts) can't be mapped reliably onto path segments (encoded slashes are rejected by many servlet
 * containers and Lift strips "extensions" from the last segment).
 *
 * Original IRIs are kept as they are. The LDP resources are documents about them: each LDP resource is linked
 * to the model or resource it describes via `foaf:primaryTopic` (as in the LDP spec's indirect container examples
 * and Solid WebID profiles) and the `Link: <...>; rel="describes"` header (RFC 6892). `owl:sameAs` is not used
 * because it would make the documents and the described resources identical.
 */
object GenericLdpService extends LDPHelper {
  val PREFIX = "ldp"

  /** Maximum number of members listed for a model container. TODO: support LDP paging. */
  val MAX_MEMBERS = 1000

  private val READ_ONLY_ALLOW = "OPTIONS, HEAD, GET"

  val FOAF_PRIMARY_TOPIC: URI = URIs.createURI("http://xmlns.com/foaf/0.1/primaryTopic")

  /** Content of an LDP resource that describes the given topic (a model or a resource). */
  class TopicContent(statements: List[IStatement], baseURI: String, val topic: URI)
    extends ContainerContent(statements, baseURI)

  private def isLdpPath(path: List[String]): Boolean = path match {
    case PREFIX :: Nil | PREFIX :: "index" :: Nil => true
    case _ => false
  }

  serveTj {
    case Options(path, _) if isLdpPath(path) => Full(new OptionNoContent)
    case Head(path, req) if isLdpPath(path) => read(req)
    case Get(path, req) if isLdpPath(path) => read(req)
    case req@Req(path, _, _) if isLdpPath(path) =>
      Full(FailedResponse(405, s"${req.requestType.method} is not supported, this endpoint is read-only", Nil))
  }

  /** Restrict the advertised methods to the read-only subset and link to the described topic. */
  override protected def generateResponse[T](s: TurtleJsonLdSelect, t: T, r: Req): LiftResponse = {
    def describes(headers: List[(String, String)]) = t match {
      case c: TopicContent => addLink(headers, s"""<${c.topic}>; rel="describes"""")
      case _ => headers
    }

    def readOnly(headers: List[(String, String)]) = ("Allow", READ_ONLY_ALLOW) :: describes(headers.filterNot {
      case (name, _) => Set("allow", "accept-post", "accept-patch").contains(name.toLowerCase)
    })

    super.generateResponse(s, t, r) match {
      case p: PlainTextResponse => p.copy(headers = readOnly(p.headers))
      case h: HeadResponse => new HeadResponse(h.size, readOnly(h.headers), h.cookies, h.code)
      case other => other
    }
  }

  protected def read(req: Req): Box[Convertible] = {
    val param = (name: String) => req.param(name).filter(_.nonEmpty)
    val response = (param("model"), param("resource")) match {
      case (Empty, Empty) => rootContainer(req)
      case (Full(m), Empty) => withModel(m)(modelContainer(req, _))
      case (Full(m), Full(r)) => withModel(m)(model => withUri(r)(resource(req, model, _)))
      case _ => Full(FailedResponse(400, "Parameter 'resource' requires parameter 'model'.", Nil))
    }
    response match {
      case f: Failure => Full(FailedResponse(500, f.msg, Nil))
      case other => other
    }
  }

  // ---- containers and resources ----

  protected def rootContainer(req: Req): Box[Convertible] = Globals.contextModelSet.vend.map { ms =>
    val self = ldpUrl(req)
    val content = new ContainerContent(Nil, self.toString)
    content += new Statement(self, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)
    if (includeContainment(req)) {
      readableModels(ms).foreach { m =>
        val member = ldpUrl(req, Some(m.getURI))
        content += new Statement(self, LDP.PROPERTY_CONTAINS, member)
        content += new Statement(member, FOAF_PRIMARY_TOPIC, m.getURI)
      }
    }
    content.addRelType(LDP.TYPE_BASICCONTAINER)
    content
  }

  protected def modelContainer(req: Req, model: IModel): Box[Convertible] = {
    val self = ldpUrl(req, Some(model.getURI))
    val content = new TopicContent(Nil, ldpUrl(req).toString, model.getURI)
    content += new Statement(self, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)
    content += new Statement(self, FOAF_PRIMARY_TOPIC, model.getURI)
    if (includeContainment(req)) {
      subjects(model).foreach { s =>
        val member = ldpUrl(req, Some(model.getURI), Some(s.getURI))
        content += new Statement(self, LDP.PROPERTY_CONTAINS, member)
        content += new Statement(member, FOAF_PRIMARY_TOPIC, s)
      }
    }
    content.addRelType(LDP.TYPE_BASICCONTAINER)
    Full(content)
  }

  protected def resource(req: Req, model: IModel, resourceUri: URI): Box[Convertible] = {
    val statements = describe(model, resourceUri)
    if (statements.isEmpty) Full(FailedResponse(404, s"Resource $resourceUri not found in model ${model.getURI}.", Nil))
    else {
      val self = ldpUrl(req, Some(model.getURI), Some(resourceUri))
      val content = new TopicContent(statements, model.getURI.toString, resourceUri)
      content += new Statement(self, RDF.PROPERTY_TYPE, LDP.TYPE_RDFSOURCE)
      content += new Statement(self, FOAF_PRIMARY_TOPIC, resourceUri)
      content.addRelType(LDP.TYPE_RDFSOURCE)
      Full(content)
    }
  }

  // ---- helpers ----

  /**
   * Resolve a model and ensure that the current user may read it.
   * Unreadable models are reported as missing to avoid leaking their existence (the root container hides them too).
   */
  protected def withModel(modelParam: String)(f: IModel => Box[Convertible]): Box[Convertible] =
    withUri(modelParam) { modelUri =>
      Globals.contextModelSet.vend.flatMap { ms =>
        Box.legacyNullTest(tryo(ms.getModel(modelUri, false)).openOr(null))
          .filter(canRead) match {
          case Full(m) => f(m)
          case _ => Full(FailedResponse(404, s"Model $modelUri not found.", Nil))
        }
      }
    }

  protected def withUri(s: String)(f: URI => Box[Convertible]): Box[Convertible] =
    tryo(URIs.createURI(s)).filter(!_.isRelative) match {
      case Full(uri) => f(uri)
      case _ => Full(FailedResponse(400, s"Invalid absolute IRI: $s", Nil))
    }

  /** Same check as [[net.enilink.platform.lift.util.NotAllowedModel]]. */
  protected def canRead(m: IModel): Boolean = m.getModelSet match {
    case sms: ISecureModelSet => sms.isReadableBy(m.getURI, Globals.contextUser.vend)
    case _ => true
  }

  protected def readableModels(ms: IModelSet): List[IModel] =
    ms.getModels.asScala.toList.filter(canRead).sortBy(_.getURI.toString)

  /** All IRI subjects of the given model, limited to [[MAX_MEMBERS]]. */
  protected def subjects(model: IModel): List[IReference] = {
    val query = model.getManager.createQuery(
      s"SELECT DISTINCT ?s WHERE { ?s ?p ?o FILTER isIRI(?s) } LIMIT $MAX_MEMBERS", false)
    query.evaluateRestricted(classOf[IReference]).toList.asScala.toList.sortBy(_.toString)
  }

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

  /** Append a link to an existing Link header or add a new one. */
  protected def addLink(headers: List[(String, String)], link: String): List[(String, String)] =
    if (headers.exists(_._1.equalsIgnoreCase("Link"))) headers.map {
      case (name, value) if name.equalsIgnoreCase("Link") => (name, s"$value, $link")
      case other => other
    } else headers :+ ("Link" -> link)

  protected def ldpUrl(req: Req, model: Option[URI] = None, resource: Option[URI] = None): URI = {
    val base = s"${req.hostAndPath}/$PREFIX/"
    val params = model.map("model" -> _.toString).toList ++ resource.map("resource" -> _.toString)
    URIs.createURI(
      if (params.isEmpty) base
      else params.map { case (k, v) => s"$k=${urlEncode(v)}" }.mkString(base + "?", "&", ""))
  }
}
