package net.enilink.platform.lift.rest

import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.core.blobs.FileStore.{DigestMismatchException, SizeLimitExceededException}
import net.enilink.platform.lift.util.{Globals, ModelAccess}
import net.liftweb.common.{Box, Failure, Full, Loggable}
import net.liftweb.http._
import net.liftweb.http.provider.HTTPCookie
import net.liftweb.util.LiftFlowOfControlException
import org.json4s._

import java.io.{ByteArrayInputStream, FilterInputStream, InputStream}
import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets
import java.nio.file.NoSuchFileException
import java.util.{Base64, HexFormat}
import scala.util.Using
import scala.util.control.NonFatal

/**
 * HTTP building blocks for the content-addressed [[FileStore]]: downloads with
 * ETag/If-None-Match and Range/If-Range, uploads of raw bodies (verified with
 * `Content-Digest` or a client-computed key) and multipart parts, and RFC 9457
 * problem responses.
 *
 * This object registers no routes itself. Files are served per model by
 * `net.enilink.platform.ldp.FilesLdpService` under `/files?model=...`, which
 * checks the model's ACLs before using these helpers.
 *
 * Keys look like `sha256-<64 lowercase hex chars>`. Legacy `sha1-` keys can
 * still be downloaded.
 *
 * System properties:
 *  - `net.enilink.filestore.maxSize`: maximum upload size in bytes
 *    (default: `LiftRules.maxMimeFileSize`)
 *  - `net.enilink.filestore.allowAnonymousUpload`: `true` to allow uploads
 *    without login (default: `false`)
 */
object FileService extends CorsHelper with Loggable {
  /**
   * Blobs may be fetched from other origins but cookies are never sent along
   * (`*` together with credentials is rejected by browsers anyway). Clients
   * may authenticate with bearer tokens in the `Authorization` header.
   */
  override val CORS_HEADERS: List[(String, String)] = List(
    "Access-Control-Allow-Origin" -> "*",
    "Access-Control-Allow-Methods" -> "GET, HEAD, POST, PUT, DELETE, OPTIONS",
    "Access-Control-Allow-Headers" -> "Accept, Authorization, Content-Type, Content-Digest, Slug, Prefer, Range, If-Range, If-Match, If-None-Match",
    "Access-Control-Expose-Headers" -> "ETag, Link, WWW-Authenticate, Location, Content-Location, Allow, Accept-Post, Content-Range, Content-Disposition, Repr-Digest, Accept-Ranges")

  /** Media types that are displayed inline by default, everything else is served as attachment. */
  val InlineTypes: Set[String] = Set(
    "image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "image/bmp",
    "audio/mpeg", "audio/ogg", "audio/wav", "audio/webm", "audio/flac",
    "video/mp4", "video/webm", "video/ogg",
    "text/plain")

  /** Restricts what a served document may do if it is opened directly in a browser. */
  val ContentSecurityPolicy = "sandbox; default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'"

  def maxUploadSize: Long = Option(System.getProperty("net.enilink.filestore.maxSize"))
    .flatMap(_.trim.toLongOption).getOrElse(LiftRules.maxMimeFileSize)

  def anonymousUploadsAllowed: Boolean = java.lang.Boolean.getBoolean("net.enilink.filestore.allowAnonymousUpload")

  /**
   * Simple response without content.
   */
  class HeadResponse(size: Long, headers: List[(String, String)], cookies: List[HTTPCookie], code: Int)
    extends OutputStreamResponse({
      _.close
    }, size: Long, headers: List[(String, String)], cookies: List[HTTPCookie], code: Int) {
  }


  /** Description of a stored upload. */
  case class Upload(key: String, size: Long, contentType: String, fileName: String) {
    def toJson(url: String): JValue = JObject(List[JField](
      "id" -> JString(key),
      "type" -> JString(contentType),
      "size" -> JInt(BigInt(size)),
      "name" -> JString(fileName),
      "url" -> JString(url)) ++
      Option(FileStore.httpDigestOf(key)).map(d => JField("digest", JString(d))).toList)
  }

  /** Media type and file name under which a blob is served. */
  case class FileMeta(contentType: String, fileName: String)

  /**
   * Content is immutable for a given key, but access to it may be revoked.
   * Caches have to revalidate, which is cheap thanks to the ETag.
   */
  val RevalidateCacheControl = "private, no-cache"

  // ---------------------------------------------------------------- download

  /**
   * Sends the content of a blob. Callers are responsible for access control.
   *
   * @param meta media type and file name, e.g. as recorded by the model that references the blob
   * @param cacheControl the Cache-Control header value
   * @param extraHeaders additional headers, e.g. Link headers
   */
  def serveFile(key: String, req: Req, head: Boolean, meta: FileMeta,
                cacheControl: String = RevalidateCacheControl,
                extraHeaders: List[(String, String)] = Nil): LiftResponse = handleErrors {
    if (!FileStore.isValidKey(key)) notFound(key)
    else {
      val fileStore = Globals.fileStore.vend
      val size = fileStore.size(key) // throws NoSuchFileException
      val etag = "\"" + key + "\""
      val cacheHeaders = List("ETag" -> etag, "Cache-Control" -> cacheControl) ::: extraHeaders

      if (req.header("If-None-Match").exists(matchesETag(_, etag))) {
        InMemoryResponse(Array(), cacheHeaders ::: responseHeaders, responseCookies, 304)
      } else {
        val contentType = safeContentType(meta.contentType)
        val fileName = req.param("name").toOption.flatMap(cleanFileName)
          .orElse(Option(meta.fileName).flatMap(cleanFileName))
          .getOrElse(key)
        val disposition = if (req.param("download").isEmpty && InlineTypes.contains(baseType(contentType))) "inline" else "attachment"
        val headers = cacheHeaders ::: List(
          "Content-Type" -> contentType,
          "Content-Disposition" -> contentDisposition(disposition, fileName),
          "Accept-Ranges" -> "bytes",
          "X-Content-Type-Options" -> "nosniff",
          "Content-Security-Policy" -> ContentSecurityPolicy) :::
          Option(FileStore.httpDigestOf(key)).map("Repr-Digest" -> _).toList :::
          responseHeaders

        // a Range is only honored if If-Range is absent or still matches
        val range = if (head || req.header("If-Range").exists(_.trim != etag)) None
        else req.header("Range").toOption.flatMap(parseRange(_, size))

        range match {
          case Some(Left(_)) =>
            InMemoryResponse(Array(), ("Content-Range" -> s"bytes */$size") :: headers, responseCookies, 416)
          case Some(Right((start, end))) =>
            val length = end - start + 1
            val in = fileStore.openStream(key)
            try in.skipNBytes(start) catch {
              case e: Exception => in.close(); throw e
            }
            StreamingResponse(new BoundedInputStream(in, length), () => in.close(), length,
              ("Content-Range" -> s"bytes $start-$end/$size") :: headers, responseCookies, 206)
          case None if head =>
            new HeadResponse(size, headers, responseCookies, 200)
          case None =>
            val in = fileStore.openStream(key)
            StreamingResponse(in, () => in.close(), size, headers, responseCookies, 200)
        }
      }
    }
  }

  // ------------------------------------------------------------------ upload

  /**
   * Stores all files of a multipart/form-data request or the raw request body.
   * The raw body is described by the `Content-Type` and `Slug` headers and may
   * be verified with a `Content-Digest` header (RFC 9530).
   *
   * @throws ProblemException if the request contains no file
   */
  def storeUploads(req: Req): List[Upload] = {
    val fileStore = Globals.fileStore.vend
    val uploads: Box[List[Upload]] = if (req.uploadedFiles.nonEmpty) {
      // browsers send an empty part for file inputs without a selection
      Full(req.uploadedFiles.filterNot(fp => fp.length == 0 && cleanFileName(fp.fileName).isEmpty)
        .map(fp => storeParam(fileStore, fp)))
    } else {
      val contentType = req.contentType.openOr("application/octet-stream")
      val fileName = req.header("Slug").toOption.flatMap(s => cleanFileName(decodeSlug(s))).getOrElse("unknown")
      val expectedKey = expectedKeyFromDigest(req.header("Content-Digest"))
      withBody(req) { in =>
        val key = fileStore.store(in, expectedKey.orNull, maxUploadSize)
        List(Upload(key, fileStore.size(key), contentType, fileName))
      }
    }
    uploads match {
      case Full(list) if list.nonEmpty => list
      case Failure(msg, _, _) => throw new ProblemException(400, "Invalid request", msg)
      case _ => throw new ProblemException(400, "No content", "The request contains no file.")
    }
  }

  /**
   * Stores the raw request body under the key the client computed. The content
   * is verified before it becomes visible. The body is read and verified even if
   * the key already exists, so that a client can't claim content it doesn't have.
   *
   * @return the upload and whether the content existed before
   * @throws ProblemException if the key or the request is invalid
   */
  def putBody(key: String, req: Req): (Upload, Boolean) = {
    val fileStore = Globals.fileStore.vend
    if (!FileStore.isValidKey(key)) {
      throw new ProblemException(400, "Invalid key", s"Keys must look like ${fileStore.getAlgorithm.prefix}-<hex digest>.")
    } else if (FileStore.algorithmOf(key) != fileStore.getAlgorithm) {
      throw new ProblemException(400, "Unsupported algorithm", s"New content must be addressed with ${fileStore.getAlgorithm.prefix} keys.")
    } else if (req.uploadedFiles.nonEmpty || req.contentType.exists(_.toLowerCase.startsWith("application/x-www-form-urlencoded"))) {
      throw new ProblemException(415, "Unsupported content", "Send the file as raw request body.")
    }
    val contentType = req.contentType.openOr("application/octet-stream")
    val fileName = req.header("Slug").toOption.flatMap(s => cleanFileName(decodeSlug(s))).getOrElse(key)
    val existed = fileStore.exists(key)
    val stored: Box[Unit] = withBody(req) { in =>
      fileStore.store(in, key, maxUploadSize)
      ()
    }
    stored match {
      case Full(_) => (Upload(key, fileStore.size(key), contentType, fileName), existed)
      case Failure(msg, _, _) => throw new ProblemException(400, "Invalid request", msg)
      case _ => throw new ProblemException(400, "No content", "The request has no body.")
    }
  }

  /**
   * Stores the raw request body under the file name given by the caller. The body may be verified with a
   * `Content-Digest` header (RFC 9530).
   *
   * @throws ProblemException if the request is a multipart or form request or has no body
   */
  def storeBody(req: Req, fileName: String): Upload = {
    val fileStore = Globals.fileStore.vend
    if (req.uploadedFiles.nonEmpty || req.contentType.exists(_.toLowerCase.startsWith("application/x-www-form-urlencoded"))) {
      throw new ProblemException(415, "Unsupported content", "Send the file as raw request body.")
    }
    val contentType = req.contentType.openOr("application/octet-stream")
    val expectedKey = expectedKeyFromDigest(req.header("Content-Digest"))
    withBody(req) { in =>
      val key = fileStore.store(in, expectedKey.orNull, maxUploadSize)
      Upload(key, fileStore.size(key), contentType, fileName)
    } match {
      case Full(upload) => upload
      case Failure(msg, _, _) => throw new ProblemException(400, "Invalid request", msg)
      case _ => throw new ProblemException(400, "No content", "The request has no body.")
    }
  }

  /**
   * Stores a file from a multipart request. Lift already enforces
   * `LiftRules.maxMimeFileSize` for these.
   */
  def storeParam(fileStore: FileStore, fp: FileParamHolder): Upload = {
    val key = fp match {
      case onDisk: OnDiskFileParamHolder => fileStore.store(onDisk.localPath, true)
      case other => Using.resource(other.fileStream)(in => fileStore.store(in, null, maxUploadSize))
    }
    Upload(key, fileStore.size(key), Option(fp.mimeType).getOrElse("application/octet-stream"),
      cleanFileName(fp.fileName).getOrElse("unknown"))
  }

  /** Runs `f` with the request body, preferring the unbuffered stream. */
  def withBody[A](req: Req)(f: InputStream => A): Box[A] =
    req.rawInputStream match {
      case Full(in) => Full(Using.resource(in)(f))
      case _ => req.body.map(data => f(new ByteArrayInputStream(data)))
    }

  def requireUploadPermission(f: => LiftResponse): LiftResponse =
    if (!anonymousUploadsAllowed && ModelAccess.isAnonymous) unauthorized("You need to be logged in to upload files.")
    else f

  /**
   * Rejects changes that a browser may have sent from another site along with the user's session cookie or cached
   * Basic credentials (cross-site request forgery): forms can post files to any site without a CORS preflight. A
   * request is accepted if it carries a bearer token, which other sites can't make a browser send, or if its
   * `Origin` (or else `Referer`) header names this host. Requests without both headers don't come from browsers,
   * which send `Origin` with every cross-site POST.
   */
  def requireSameOrigin(req: Req)(f: => LiftResponse): LiftResponse =
    if (isCrossSite(req)) problem(403, "Forbidden", "Requests from other sites must authenticate with a bearer token.")
    else f

  private[platform] def isCrossSite(req: Req): Boolean =
    !req.header("Authorization").exists(_.regionMatches(true, 0, "Bearer ", 0, 7)) && {
      req.header("Origin").toOption.orElse(req.header("Referer").toOption).exists { source =>
        // an opaque origin ("null") has no authority and is never accepted
        val authority = scala.util.Try(new java.net.URI(source.trim)).toOption
          .flatMap(u => Option(u.getRawAuthority)).map(_.toLowerCase)
        val hosts = (req.header("X-Forwarded-Host").toList.flatMap(_.split(",")) ++ req.header("Host").toList)
          .map(_.trim.toLowerCase)
        !authority.exists(hosts.contains)
      }
    }

  /** A `401 Unauthorized` problem response with an authentication challenge. */
  def unauthorized(detail: String): LiftResponse = problem(401, "Authentication required", detail) match {
    case r: InMemoryResponse => r.copy(headers = ModelAccess.AuthenticateChallenge :: r.headers)
    case other => other
  }

  // ------------------------------------------------------------------ errors

  def handleErrors(f: => LiftResponse): LiftResponse = try f catch {
    case e: LiftFlowOfControlException => throw e
    case e: ProblemException => problem(e.status, e.title, e.getMessage)
    case e: DigestMismatchException => problem(422, "Digest mismatch", e.getMessage)
    case e: SizeLimitExceededException =>
      problem(413, "Content too large", s"Files may not be larger than ${e.getMaxSize} bytes.")
    case _: NoSuchFileException => problem(404, "Not found", "File does not exist.")
    case e: InvalidRequestException => problem(400, "Invalid request", e.getMessage)
    case NonFatal(e) =>
      logger.error("File request failed", e)
      problem(500, "Internal error", "The file could not be processed.")
  }

  def notFound(key: String): LiftResponse = problem(404, "Not found", "File does not exist.")

  /** An RFC 9457 problem details response. */
  def problem(status: Int, title: String, detail: String): LiftResponse = {
    val json = JObject(List[JField](
      "type" -> JString("about:blank"),
      "title" -> JString(title),
      "status" -> JInt(BigInt(status)),
      "detail" -> JString(detail)))
    val bytes = JsonResponse.jsonPrinter(json).getBytes(StandardCharsets.UTF_8)
    InMemoryResponse(bytes, ("Content-Type" -> "application/problem+json") :: responseHeaders, responseCookies, status)
  }

  // ----------------------------------------------------------------- helpers

  /** Tests an If-None-Match header against a strong ETag (weak comparison). */
  private[platform] def matchesETag(header: String, etag: String): Boolean =
    header.split(",").iterator.map(_.trim.stripPrefix("W/")).exists(t => t == "*" || t == etag)

  /**
   * Parses a single `bytes` range (RFC 9110). Returns `None` if the header
   * should be ignored, `Some(Left(()))` if it is unsatisfiable or else the
   * inclusive start and end offsets.
   */
  private[platform] def parseRange(header: String, size: Long): Option[Either[Unit, (Long, Long)]] = {
    val spec = header.trim
    if (!spec.toLowerCase.startsWith("bytes=")) None
    else {
      val ranges = spec.substring(6).split(",").map(_.trim).filter(_.nonEmpty)
      if (ranges.length != 1) None // multiple ranges are not supported, serve everything
      else {
        val r = ranges(0)
        val dash = r.indexOf('-')
        if (dash < 0) None
        else {
          val first = r.substring(0, dash).trim
          val last = r.substring(dash + 1).trim
          (first.toLongOption, last.toLongOption) match {
            case _ if first.exists(!_.isDigit) || last.exists(!_.isDigit) => None
            case (None, Some(suffix)) => // last n bytes
              if (suffix == 0 || size == 0) Some(Left(()))
              else Some(Right((math.max(0L, size - suffix), size - 1)))
            case (Some(start), None) if first.nonEmpty && last.isEmpty =>
              if (start >= size) Some(Left(())) else Some(Right((start, size - 1)))
            case (Some(start), Some(end)) =>
              if (end < start) None
              else if (start >= size) Some(Left(()))
              else Some(Right((start, math.min(end, size - 1))))
            case _ => None
          }
        }
      }
    }
  }

  private val MediaTypePattern = "^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+(\\s*;[^\\r\\n]*)?$".r

  /** Returns the media type if it is well-formed or else `application/octet-stream`. */
  private[platform] def safeContentType(contentType: String): String = Option(contentType).map(_.trim) match {
    case Some(t) if MediaTypePattern.matches(t) => t
    case _ => "application/octet-stream"
  }

  private[platform] def baseType(contentType: String): String = contentType.split(";")(0).trim.toLowerCase

  /** Reduces a client supplied name to a plain file name without path or control characters. */
  private[platform] def cleanFileName(name: String): Option[String] = Option(name)
    .map(n => n.substring(math.max(n.lastIndexOf('/'), n.lastIndexOf('\\')) + 1))
    .map(_.filterNot(c => Character.isISOControl(c)).trim.take(255))
    .filter(n => n.nonEmpty && n != "." && n != "..")

  /** Slug headers are percent-encoded UTF-8 (RFC 5023). */
  private[platform] def decodeSlug(slug: String): String =
    try URLDecoder.decode(slug.replace("+", "%2B"), StandardCharsets.UTF_8)
    catch {
      case _: IllegalArgumentException => slug
    }

  /** Builds a Content-Disposition value with an ASCII fallback and an RFC 8187 encoded name. */
  private[platform] def contentDisposition(disposition: String, fileName: String): String = {
    val fallback = fileName.map(c => if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\' && c != '%') c else '_')
    val encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A")
    s"""$disposition; filename="$fallback"; filename*=UTF-8''$encoded"""
  }

  /**
   * Maps a `sha-256` entry of a `Content-Digest` header to the expected key.
   * Other algorithms are ignored.
   */
  private[platform] def expectedKeyFromDigest(header: Box[String]): Option[String] = header.toOption.flatMap { h =>
    h.split(",").iterator.map(_.trim).collectFirst {
      case entry if entry.toLowerCase.startsWith("sha-256=") =>
        val value = entry.substring("sha-256=".length).trim.stripPrefix(":").stripSuffix(":")
        val digest = try Base64.getDecoder.decode(value) catch {
          case _: IllegalArgumentException => throw new InvalidRequestException("Malformed Content-Digest header.")
        }
        if (digest.length != 32) throw new InvalidRequestException("Malformed Content-Digest header.")
        "sha256-" + HexFormat.of().formatHex(digest)
    }
  }

  /** Signals a client error whose message can be shown to the client. */
  class InvalidRequestException(message: String) extends RuntimeException(message)

  /** Aborts a request with the given problem response (see [[handleErrors]]). */
  class ProblemException(val status: Int, val title: String, detail: String) extends RuntimeException(detail)

  /** Limits the number of bytes that can be read from a stream. */
  private class BoundedInputStream(source: InputStream, limit: Long) extends FilterInputStream(source) {
    private var remaining = limit

    override def read(): Int =
      if (remaining <= 0) -1
      else {
        val b = super.read()
        if (b >= 0) remaining -= 1
        b
      }

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if (remaining <= 0) -1
      else {
        val n = super.read(b, off, math.min(len.toLong, remaining).toInt)
        if (n > 0) remaining -= n
        n
      }

    override def available(): Int = math.min(super.available().toLong, remaining).toInt
  }
}
