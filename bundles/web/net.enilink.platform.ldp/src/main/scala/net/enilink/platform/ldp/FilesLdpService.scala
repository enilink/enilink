package net.enilink.platform.ldp

import net.enilink.komma.core.*
import net.enilink.komma.model.IModel
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.core.security.AccessDeniedException
import net.enilink.platform.lift.rest.FileService
import net.enilink.platform.lift.rest.FileService.{FileMeta, ProblemException, Upload}
import net.enilink.platform.lift.util.{Globals, ModelAccess}
import net.enilink.platform.lift.util.ModelAccess.Denial
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.{Box, Full, Loggable}
import net.liftweb.http.*
import net.liftweb.util.Helpers.{tryo, urlEncode}
import org.json4s.JArray

import scala.jdk.CollectionConverters.*

/**
 * Files attached to models, exposed as one LDP basic container per model.
 *
 * {{{
 * OPTIONS          /files[/{key}]           allowed methods
 * GET, HEAD        /files?model=M           container listing the files attached to M (read access to M)
 * POST             /files?model=M           store raw body or multipart parts and attach them to M (write access to M)
 * GET, HEAD        /files/{key}?model=M     content of a file attached to M (read access to M)
 * PUT              /files/{key}?model=M     store the raw body under the client-computed key and attach it to M
 *                                           (write access to M)
 * DELETE           /files/{key}?model=M     remove the attachment from M, the content stays in the file store
 *                                           until it is cleaned up (write access to M)
 * GET, HEAD        /files/{name}?model=M    current content of a named file (read access to M)
 * PUT              /files/{name}?model=M    store the raw body, attach it to M and point the name at it
 *                                           (write access to M)
 * DELETE           /files/{name}?model=M    remove the named file (write access to M)
 * }}}
 *
 * A segment after `/files/` that is a valid key of the file store is a key, every other segment is the
 * percent-encoded name of a file, see [[NamedFiles]].
 *
 * Every request except OPTIONS needs the `model` parameter: access to a file is granted through the
 * ACLs of a model that references it, never through the file itself, since identical content is stored
 * only once and may be shared by models with different ACLs. Models that can't be read are reported as
 * missing, like files that aren't attached to the model.
 *
 * Attachments are recorded in the model itself, see [[Attachments]].
 */
object FilesLdpService extends LDPHelper with ModelLdpSupport with Loggable {
  val PREFIX = "files"

  val CONTAINER_ALLOW = "OPTIONS, HEAD, GET, POST"
  val FILE_ALLOW = "OPTIONS, HEAD, GET, PUT, DELETE"

  // the whole path is used since Lift's path drops the suffix of the last segment, e.g. ".txt"
  private def isContainerPath(req: Req): Boolean = req.path.wholePath match {
    case PREFIX :: Nil | PREFIX :: "index" :: Nil => true
    case _ => false
  }

  /** The key or the raw, still percent-encoded name of a file. */
  private object FilePath {
    def unapply(req: Req): Option[Either[String, String]] = req.path.wholePath match {
      case PREFIX :: segment :: Nil if segment != "index" =>
        if (FileStore.isValidKey(segment)) Some(Left(segment))
        // Lift decodes "+" as space and "%2F" as slash, so names are decoded from the raw URI
        else Some(Right(req.request.uri.substring(req.request.uri.lastIndexOf('/') + 1)))
      case _ => None
    }
  }

  serve {
    case req if isContainerPath(req) => () => Full(container(req))
    case req@FilePath(Left(key)) => () => Full(file(key, req))
    case req@FilePath(Right(rawName)) => () => Full(named(rawName, req))
  }

  // ---- container ----

  protected def container(req: Req): LiftResponse = FileService.handleErrors {
    val t = req.requestType
    if (t.options_?) options(CONTAINER_ALLOW, acceptPost = true)
    else if (t.head_? || t.get_?) withModel(req, write = false)(listing(req, _))
    else if (t.post_?) FileService.requireSameOrigin(req) {
      FileService.requireUploadPermission(withModel(req, write = true)(post(req, _)))
    }
    else methodNotAllowed(CONTAINER_ALLOW)
  }

  protected def listing(req: Req, model: IModel): LiftResponse = {
    val self = containerUrl(req, model.getURI)
    val content = new ContainerContent(Nil, self.toString)
    content += new Statement(self, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)
    content.describe(self, model.getURI)
    if (includeContainment(req)) {
      NamedFiles.list(model).foreach { f =>
        val member = namedUrl(req, f.name, model.getURI)
        content += new Statement(self, LDP.PROPERTY_CONTAINS, member)
        content += new Statement(member, FOAF_PRIMARY_TOPIC, f.resource)
        content ++= describe(model, f.resource)
      }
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
   * Stores the raw body or all multipart parts and attaches them to the model, all or none of them.
   * Responds with `201 Created` if at least one file was newly attached, else with `200 OK`.
   */
  protected def post(req: Req, model: IModel): LiftResponse = {
    val uploads = FileService.storeUploads(req)
    val attached = attach(model, uploads)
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
    else if (t.put_?) FileService.requireSameOrigin(req) {
      FileService.requireUploadPermission(withModel(req, write = true)(put(key, req, _)))
    }
    else if (t.delete_?) FileService.requireSameOrigin(req)(withModel(req, write = true)(delete(key, _)))
    else methodNotAllowed(FILE_ALLOW)
  }

  /**
   * Stores the raw body under the key that the client computed and attaches it to the model. The body is
   * verified even if the content already exists. Responds with `201 Created` if the file was newly attached
   * to the model, else with `200 OK`.
   */
  protected def put(key: String, req: Req, model: IModel): LiftResponse = {
    val (stored, _) = FileService.putBody(key, req)
    // without a Slug header, keep the name under which the file is already attached
    val upload = attachment(model, key).flatMap(m => Option(m.fileName)).filter(_ => req.header("Slug").isEmpty)
      .fold(stored)(name => stored.copy(fileName = name))
    val created = attach(model, upload)
    val url = fileUrl(req, key, model.getURI).toString
    JsonResponse(upload.toJson(url), ("Location" -> url) :: FileService.responseHeaders, FileService.responseCookies,
      if (created) 201 else 200)
  }

  /**
   * Removes the attachment from the model. Responds with `204 No Content` or `404` if it isn't attached. The file stays
   * accessible through the model while a resource of the model refers to it as its content.
   */
  protected def delete(key: String, model: IModel): LiftResponse =
    if (attachment(model, key).isEmpty) FileService.notFound(key)
    else {
      detach(model, key)
      InMemoryResponse(Array(), FileService.responseHeaders, FileService.responseCookies, 204)
    }

  // ---- named files ----

  protected def named(rawName: String, req: Req): LiftResponse = FileService.handleErrors {
    val t = req.requestType
    if (t.options_?) options(FILE_ALLOW)
    else if (!(t.head_? || t.get_? || t.put_? || t.delete_?)) methodNotAllowed(FILE_ALLOW)
    else NamedFiles.parseName(rawName) match {
      case Left(msg) => FileService.problem(400, "Invalid name", msg)
      case Right(name) =>
        if (t.head_? || t.get_?) withModel(req, write = false)(getNamed(name, req, _))
        else if (t.put_?) FileService.requireSameOrigin(req) {
          FileService.requireUploadPermission(withModel(req, write = true)(putNamed(name, req, _)))
        }
        else FileService.requireSameOrigin(req)(withModel(req, write = true)(deleteNamed(name, req, _)))
    }
  }

  /** Serves the current content of a named file, with its key as ETag and its key URL as Content-Location. */
  protected def getNamed(name: String, req: Req, model: IModel): LiftResponse =
    NamedFiles.get(model, name).flatMap(f => f.key.map(_ -> f)) match {
      case Some((key, file)) =>
        // the format of the named file takes precedence over that of its content, which may be shared
        val contentType = file.contentType.orElse(attachment(model, key).flatMap(m => Option(m.contentType))).orNull
        val meta = FileMeta(contentType, name)
        val links = linkHeader(List(LDP.TYPE_NONRDFSOURCE, LDP.TYPE_RESOURCE).sortBy(_.toString))
        val up = s"""<${containerUrl(req, model.getURI)}>; rel="up""""
        FileService.serveFile(key, req, req.requestType.head_?, meta,
          extraHeaders = addLink(links, up) :+ ("Content-Location" -> fileUrl(req, key, model.getURI).toString))
      case None => namedNotFound(name)
    }

  /**
   * Stores the raw body, attaches it to the model and points the name at it. Responds with `201 Created` if the
   * named file was created, else with `200 OK`.
   */
  protected def putNamed(name: String, req: Req, model: IModel): LiftResponse = {
    checkPreconditions(req, model, name)
    val upload = FileService.storeBody(req, name)
    val created = inTransaction(model, s"You may not change files of model ${model.getURI}.") {
      // checked again, since the file may have changed while the body was stored
      checkPreconditions(req, model, name)
      NamedFiles.put(model, name, upload.key, upload.contentType, upload.size)
    }
    val url = namedUrl(req, name, model.getURI).toString
    val headers = ("ETag" -> etag(upload.key)) :: ("Content-Location" -> fileUrl(req, upload.key, model.getURI).toString) ::
      (if (created) List("Location" -> url) else Nil) ::: FileService.responseHeaders
    JsonResponse(upload.toJson(url), headers, FileService.responseCookies, if (created) 201 else 200)
  }

  /** Removes a named file. Responds with `204 No Content` or `404` if it doesn't exist. */
  protected def deleteNamed(name: String, req: Req, model: IModel): LiftResponse =
    if (!NamedFiles.exists(model, name)) namedNotFound(name)
    else {
      inTransaction(model, s"You may not change files of model ${model.getURI}.") {
        checkPreconditions(req, model, name)
        NamedFiles.delete(model, name)
      }
      InMemoryResponse(Array(), FileService.responseHeaders, FileService.responseCookies, 204)
    }

  /**
   * Checks `If-Match` and `If-None-Match` (RFC 9110): `*` matches if the named file exists, other entity tags are
   * compared with the key of its current content, which has no entity tag if it isn't attached to the model.
   */
  private def checkPreconditions(req: Req, model: IModel, name: String): Unit = {
    val exists = NamedFiles.exists(model, name)
    val current = if (exists) NamedFiles.get(model, name).flatMap(_.key).map(etag) else None
    def tags(header: String) = header.split(",").iterator.map(_.trim).toList
    val ifMatch = req.header("If-Match").toOption.forall { h =>
      tags(h).exists(t => if (t == "*") exists else current.contains(t)) // strong comparison
    }
    val ifNoneMatch = req.header("If-None-Match").toOption.forall { h =>
      !tags(h).exists(t => if (t == "*") exists else current.contains(t.stripPrefix("W/"))) // weak comparison
    }
    if (!ifMatch || !ifNoneMatch) {
      throw new ProblemException(412, "Precondition failed",
        if (!exists) s"File '$name' doesn't exist."
        else current.fold(s"File '$name' has no content.")(c => s"File '$name' has the ETag $c."))
    }
  }

  private def etag(key: String) = "\"" + key + "\""

  private def namedNotFound(name: String): LiftResponse =
    FileService.problem(404, "Not found", s"File '$name' does not exist.")

  // ---- attachments ----

  /** The blobs attached to the model, sorted by key. */
  protected def attachments(model: IModel): List[URI] = Attachments.list(model)

  /** Metadata of a blob if it is attached to the model. */
  protected def attachment(model: IModel, key: String): Option[FileMeta] =
    blobUri(key).filter(Attachments.isAttached(model, _)).map { blob =>
      val stmts = describe(model, blob)

      def literal(p: URI) = stmts.find(_.getPredicate == p).map(_.getObject).collect {
        case l: ILiteral => l.getLabel
        case s: String => s
      }

      FileMeta(literal(DCTERMS.DCTERMS_PROPERTY_FORMAT).orNull, literal(DCTERMS.DCTERMS_PROPERTY_TITLE).orNull)
    }

  /**
   * Records an attachment in the model, see [[Attachments.attach]].
   *
   * @return `true` if the file was newly attached, `false` if only its metadata was updated
   */
  protected def attach(model: IModel, upload: Upload): Boolean = attach(model, List(upload)).head

  /**
   * Records the attachments of several uploads in one transaction, so that either all or none of them are attached.
   * Identical content is attached once, with the metadata of its first upload.
   *
   * @return for each upload, `true` if its file was newly attached
   */
  protected def attach(model: IModel, uploads: List[Upload]): List[Boolean] = {
    val created = inTransaction(model, s"You may not attach files to model ${model.getURI}.") {
      uploads.distinctBy(_.key).map { u =>
        u.key -> Attachments.attach(model, u.key, u.contentType, u.fileName, u.size, directly = true)
      }.toMap
    }
    uploads.map(u => created(u.key))
  }

  /** Removes the attachment from the model, see [[Attachments.detach]]. */
  protected def detach(model: IModel, key: String): Unit =
    inTransaction(model, s"You may not remove files from model ${model.getURI}.") {
      Attachments.detach(model, key)
    }

  /**
   * Runs `f` in a transaction of the model's manager. Changes rejected by the model's ACLs are reported as
   * `403 Forbidden` with the given message, other failures are passed on.
   */
  private def inTransaction[A](model: IModel, forbidden: String)(f: => A): A = {
    val tx = model.getManager.getTransaction
    try {
      tx.begin()
      val result = f
      tx.commit()
      result
    } catch {
      // checks of restricted write modes run on commit, which wraps their exceptions
      case e: Throwable if Iterator.iterate(e)(_.getCause).takeWhile(_ != null).exists(_.isInstanceOf[AccessDeniedException]) =>
        if (tx.isActive) tx.rollback()
        logger.debug(s"Changing ${model.getURI} was denied", e)
        throw new ProblemException(403, "Forbidden", forbidden)
      case e: Throwable =>
        if (tx.isActive) tx.rollback()
        throw e
    }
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
          val modelSet = Globals.contextModelSet.vend.toOption
          modelSet.flatMap(ms => Option(tryo(ms.getModel(modelUri, false)).openOr(null))) match {
            case None => denied(ModelAccess.missing(req, modelSet), modelUri)
            case Some(m) if !canRead(m) => denied(ModelAccess.denial(req), modelUri)
            case Some(m) if write && !canWrite(m) =>
              if (ModelAccess.isAnonymous) FileService.unauthorized(s"Log in to change model $modelUri.")
              else FileService.problem(403, "Forbidden", s"You may not change model $modelUri.")
            case Some(m) => f(m)
          }
      }
    }

  /** Answers like the lift module does for unreadable models, but with problem details. */
  protected def denied(denial: Denial, model: URI): LiftResponse = denial match {
    case Denial.LoginRedirect(_) => ModelAccess.response(denial, model, FileService.responseHeaders)
    case Denial.Unauthorized => FileService.unauthorized(s"Log in to access model $model.")
    case Denial.NotFound => FileService.problem(404, "Not found", s"Model $model not found.")
  }

  protected def blobUri(key: String): Box[URI] = Attachments.blobUri(key)

  protected def containerUrl(req: Req, model: URI): URI =
    URIs.createURI(s"${req.hostAndPath}/$PREFIX?model=${urlEncode(model.toString)}")

  protected def namedUrl(req: Req, name: String, model: URI): URI =
    URIs.createURI(s"${req.hostAndPath}/$PREFIX/${NamedFiles.encode(name)}?model=${urlEncode(model.toString)}")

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
