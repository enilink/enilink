package net.enilink.platform.ldp

import net.enilink.komma.core.*
import net.enilink.komma.model.IModel
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.lift.rest.FileService
import net.enilink.platform.lift.rest.FileService.{FileMeta, ProblemException, Upload}
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.xmlschema.XMLSCHEMA
import net.liftweb.common.{Box, Empty, Full, Loggable}
import net.liftweb.http.*
import net.liftweb.util.Helpers.{tryo, urlEncode}
import org.json4s.JArray

import java.time.Instant
import scala.jdk.CollectionConverters.*

/**
 * Files attached to models, exposed as one LDP basic container per model.
 *
 * {{{
 * OPTIONS          /files[/{key}]           allowed methods
 * GET, HEAD        /files?model=M           container listing the files attached to M (read access to M)
 * POST             /files?model=M           store raw body or multipart parts and attach them to M (write access to M)
 * GET, HEAD        /files/{key}?model=M     content of a file attached to M (read access to M)
 * }}}
 *
 * Every request except OPTIONS needs the `model` parameter: access to a file is granted through the
 * ACLs of a model that references it, never through the file itself, since identical content is stored
 * only once and may be shared by models with different ACLs. Models that can't be read are reported as
 * missing, like files that aren't attached to the model.
 *
 * Each attachment is recorded in the model itself:
 * {{{
 * <blobs:sha256-…> a ldp:NonRDFSource ;
 *     dcterms:format "image/png" ; dcterms:title "diagram.png" ; dcterms:extent 48213 ;
 *     dcterms:created "…"^^xsd:dateTime ; dcterms:creator <user> .
 * }}}
 *
 * Content is always uploaded (or verified against a client-computed key) before it is attached,
 * so knowing a key is not enough to gain access to the content.
 */
object FilesLdpService extends LDPHelper with ModelLdpSupport with Loggable {
  val PREFIX = "files"

  val CONTAINER_ALLOW = "OPTIONS, HEAD, GET, POST"
  val FILE_ALLOW = "OPTIONS, HEAD, GET"

  val DCTERMS_EXTENT: URI = DCTERMS.DCTERMS.appendSegment("extent")
  val DCTERMS_CREATOR: URI = DCTERMS.DCTERMS.appendSegment("creator")

  /** Attachment properties that are replaced when a file is attached again. */
  private val replacedProperties = List(DCTERMS.DCTERMS_PROPERTY_FORMAT, DCTERMS.DCTERMS_PROPERTY_TITLE, DCTERMS_EXTENT)

  private def isContainerPath(path: List[String]): Boolean = path match {
    case PREFIX :: Nil | PREFIX :: "index" :: Nil => true
    case _ => false
  }

  private object FilePath {
    def unapply(path: List[String]): Option[String] = path match {
      case PREFIX :: key :: Nil if key != "index" => Some(key)
      case _ => None
    }
  }

  serve {
    case req@Req(path, _, _) if isContainerPath(path) => () => Full(container(req))
    case req@Req(FilePath(key), _, _) => () => Full(file(key, req))
  }

  // ---- container ----

  protected def container(req: Req): LiftResponse = FileService.handleErrors {
    val t = req.requestType
    if (t.options_?) options(CONTAINER_ALLOW, acceptPost = true)
    else if (t.head_? || t.get_?) withModel(req, write = false)(listing(req, _))
    else if (t.post_?) FileService.requireUploadPermission(withModel(req, write = true)(post(req, _)))
    else methodNotAllowed(CONTAINER_ALLOW)
  }

  protected def listing(req: Req, model: IModel): LiftResponse = {
    val self = containerUrl(req, model.getURI)
    val content = new ContainerContent(Nil, self.toString)
    content += new Statement(self, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)
    content.describe(self, model.getURI)
    if (includeContainment(req)) {
      attachments(model).foreach { blob =>
        val member = fileUrl(req, blob.getURI.opaquePart, model.getURI)
        content += new Statement(self, LDP.PROPERTY_CONTAINS, member)
        content += new Statement(member, FOAF_PRIMARY_TOPIC, blob)
        content ++= describe(model, blob)
      }
    }
    content.addRelType(LDP.TYPE_BASICCONTAINER)
    val response = generateResponse(tjSel(req).openOr(TurtleSelect), content, req)
    withHeaders(response, CONTAINER_ALLOW, acceptPost = true)
  }

  /**
   * Stores the raw body or all multipart parts and attaches them to the model.
   * Responds with `201 Created` if at least one file was newly attached, else with `200 OK`.
   */
  protected def post(req: Req, model: IModel): LiftResponse = {
    val uploads = FileService.storeUploads(req)
    val attached = uploads.map(u => attach(model, u))
    val urls = uploads.map(u => fileUrl(req, u.key, model.getURI).toString)
    val location = urls match {
      case single :: Nil => List("Location" -> single)
      case _ => Nil
    }
    JsonResponse(JArray(uploads.zip(urls).map { case (u, url) => u.toJson(url) }),
      location ::: FileService.responseHeaders, FileService.responseCookies,
      if (attached.contains(true)) 201 else 200)
  }

  // ---- files ----

  protected def file(key: String, req: Req): LiftResponse = FileService.handleErrors {
    val t = req.requestType
    if (t.options_?) options(FILE_ALLOW)
    else if (t.head_? || t.get_?) withModel(req, write = false) { model =>
      attachment(model, key) match {
        case Some(meta) =>
          val links = linkHeader(List(LDP.TYPE_NONRDFSOURCE, LDP.TYPE_RESOURCE).sortBy(_.toString))
          val up = s"""<${containerUrl(req, model.getURI)}>; rel="up""""
          FileService.serveFile(key, req, t.head_?, meta, extraHeaders = addLink(links, up))
        case None => FileService.notFound(key)
      }
    }
    else methodNotAllowed(FILE_ALLOW)
  }

  // ---- attachments ----

  /** The blobs attached to the model, sorted by key. */
  protected def attachments(model: IModel): List[IReference] =
    model.getManager.matchAsserted(null, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE).toList.asScala.toList
      .map(_.getSubject)
      .filter(s => s.getURI != null && s.getURI.scheme == "blobs")
      .distinct.sortBy(_.toString)

  /** Metadata of a blob if it is attached to the model. */
  protected def attachment(model: IModel, key: String): Option[FileMeta] =
    blobUri(key).filter(b => model.getManager.hasMatchAsserted(b, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)).map { blob =>
      val stmts = describe(model, blob)

      def literal(p: URI) = stmts.find(_.getPredicate == p).map(_.getObject).collect {
        case l: ILiteral => l.getLabel
        case s: String => s
      }

      FileMeta(literal(DCTERMS.DCTERMS_PROPERTY_FORMAT).orNull, literal(DCTERMS.DCTERMS_PROPERTY_TITLE).orNull)
    }

  /**
   * Records an attachment in the model. The changes are made as the current user and are therefore
   * subject to the model's ACLs.
   *
   * @return `true` if the file was newly attached, `false` if only its metadata was updated
   */
  protected def attach(model: IModel, upload: Upload): Boolean = {
    val blob = blobUri(upload.key).openOrThrowException("keys returned by the file store are valid")
    val manager = model.getManager
    val existing = manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)
    val tx = manager.getTransaction
    try {
      tx.begin()
      if (existing) manager.remove(replacedProperties.map(p => new StatementPattern(blob, p, null)).asJava)
      val stmts = List(
        new Statement(blob, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal(upload.contentType)),
        new Statement(blob, DCTERMS.DCTERMS_PROPERTY_TITLE, new Literal(upload.fileName)),
        new Statement(blob, DCTERMS_EXTENT, new Literal(upload.size.toString, XMLSCHEMA.TYPE_LONG))) ++
        (if (existing) Nil else List(
          new Statement(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
          new Statement(blob, DCTERMS.DCTERMS_PROPERTY_CREATED, new Literal(Instant.now.toString, XMLSCHEMA.TYPE_DATETIME))) ++
          Option(Globals.contextUser.vend).filter(_ != Globals.UNKNOWN_USER)
            .map(user => new Statement(blob, DCTERMS_CREATOR, user)).toList)
      manager.add(stmts.asJava)
      tx.commit()
    } catch {
      case e: KommaException =>
        if (tx.isActive) tx.rollback()
        logger.debug(s"Attaching ${upload.key} to ${model.getURI} failed", e)
        throw new ProblemException(403, "Forbidden", s"You may not attach files to model ${model.getURI}.")
      case e: Throwable =>
        if (tx.isActive) tx.rollback()
        throw e
    }
    !existing
  }

  // ---- helpers ----

  /**
   * Resolves the model given by the `model` parameter and checks the current user's access to it.
   *
   * Logged-in users get `404 Not Found` for models they can't read, which avoids leaking their existence,
   * and `403 Forbidden` for readable models they can't change. Anonymous users get `401 Unauthorized`
   * in both cases, whether the model exists or not, since logging in may help.
   */
  protected def withModel(req: Req, write: Boolean)(f: IModel => LiftResponse): LiftResponse =
    req.param("model").filter(_.nonEmpty).toOption match {
      case None =>
        FileService.problem(400, "Missing model", "Files are accessed through a model: add the parameter model=<model IRI>.")
      case Some(param) => tryo(URIs.createURI(param)).filter(!_.isRelative).toOption match {
        case None => FileService.problem(400, "Invalid model", s"Not an absolute IRI: $param")
        case Some(modelUri) =>
          val model = Globals.contextModelSet.vend
            .flatMap(ms => Box.legacyNullTest(tryo(ms.getModel(modelUri, false)).openOr(null)))
            .filter(canRead)
          model.toOption match {
            case None if FileService.isAnonymous =>
              FileService.unauthorized(s"Log in to access model $modelUri.")
            case None => FileService.problem(404, "Not found", s"Model $modelUri not found.")
            case Some(m) if write && !canWrite(m) =>
              if (FileService.isAnonymous) FileService.unauthorized(s"Log in to change model $modelUri.")
              else FileService.problem(403, "Forbidden", s"You may not change model $modelUri.")
            case Some(m) => f(m)
          }
      }
    }

  protected def blobUri(key: String): Box[URI] =
    if (FileStore.isValidKey(key)) tryo(URIs.createURI("blobs:" + key))
    else Empty

  protected def containerUrl(req: Req, model: URI): URI =
    URIs.createURI(s"${req.hostAndPath}/$PREFIX?model=${urlEncode(model.toString)}")

  protected def fileUrl(req: Req, key: String, model: URI): URI =
    URIs.createURI(s"${req.hostAndPath}/$PREFIX/$key?model=${urlEncode(model.toString)}")

  protected def options(allow: String, acceptPost: Boolean = false): LiftResponse =
    InMemoryResponse(Array(), allowHeaders(allow, acceptPost) ::: FileService.responseHeaders, FileService.responseCookies, 204)

  protected def methodNotAllowed(allow: String): LiftResponse =
    FileService.problem(405, "Method not allowed", s"Allowed methods: $allow") match {
      case r: InMemoryResponse => r.copy(headers = ("Allow" -> allow) :: r.headers)
      case other => other
    }

  private def allowHeaders(allow: String, acceptPost: Boolean): List[(String, String)] =
    ("Allow" -> allow) :: (if (acceptPost) List("Accept-Post" -> "*/*") else Nil)

  /** Replaces the generic LDP method headers with the ones supported here and adds the CORS headers. */
  private def withHeaders(response: LiftResponse, allow: String, acceptPost: Boolean): LiftResponse = {
    def fix(headers: List[(String, String)]) = allowHeaders(allow, acceptPost) ::: headers.filterNot {
      case (name, _) => Set("allow", "accept-post", "accept-patch").contains(name.toLowerCase)
    } ::: FileService.CORS_HEADERS

    response match {
      case m: InMemoryResponse => m.copy(headers = fix(m.headers))
      case h: HeadResponse => new HeadResponse(h.size, fix(h.headers), h.cookies, h.code)
      case other => other
    }
  }
}
