package net.enilink.platform.lift.rest

import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.core.blobs.FileStore.{DigestMismatchException, SizeLimitExceededException}
import net.enilink.platform.lift.util.Globals
import net.liftweb.common.{Box, Failure, Full, Loggable}
import net.liftweb.http._
import net.liftweb.http.provider.HTTPCookie
import net.liftweb.http.rest.RestHelper
import net.liftweb.util.LiftFlowOfControlException
import org.json4s._

import java.io.{ByteArrayInputStream, FilterInputStream, InputStream}
import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets
import java.nio.file.NoSuchFileException
import java.util.{Base64, HexFormat, Properties}
import scala.util.Using
import scala.util.control.NonFatal

/**
 * HTTP interface of the content-addressed [[FileStore]].
 *
 * {{{
 * GET  /files/{key}   download (supports ETag/If-None-Match, Range/If-Range)
 * HEAD /files/{key}   check existence and get metadata
 * PUT  /files/{key}   upload raw body whose SHA-256 the client computed itself
 * POST /files         upload multipart/form-data parts or a raw body
 * }}}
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
object FileService extends RestHelper with CorsHelper with Loggable {
  /**
   * Blobs may be fetched from other origins but cookies are never sent along
   * (`*` together with credentials is rejected by browsers anyway).
   */
  override val CORS_HEADERS: List[(String, String)] = List(
    "Access-Control-Allow-Origin" -> "*",
    "Access-Control-Allow-Methods" -> "GET, HEAD, POST, PUT, OPTIONS",
    "Access-Control-Allow-Headers" -> "Content-Type, Content-Digest, Slug, Range, If-Range, If-None-Match",
    "Access-Control-Expose-Headers" -> "ETag, Location, Content-Range, Content-Disposition, Repr-Digest, Accept-Ranges")

  /** Content is immutable for a given key, so it can be cached forever. */
  val ImmutableCacheControl = "private, max-age=31536000, immutable"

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

  /**
   * Extractor for an HTTP HEAD request.
   */
  protected object Head {
    def unapply(r: Req): Option[(List[String], Req)] = if (r.requestType.head_?) Some(r.path.partPath -> r) else None
  }

  serve("files" :: Nil prefix {
    case Nil Options _ => OkResponse()
    case _ :: Nil Options _ => OkResponse()
    case Nil Post req => requireUploadPermission(saveAndRespond(req))
    case key :: Nil Put req => requireUploadPermission(putFile(key, req))
    case key :: Nil Get req => serveFile(key, req)
    case Head(key :: Nil, req) => serveFile(key, req, head = true)
  })

  /** Description of a stored upload. */
  case class Upload(key: String, size: Long, contentType: String, fileName: String) {
    def toJson: JValue = JObject(List[JField](
      "id" -> JString(key),
      "type" -> JString(contentType),
      "size" -> JInt(BigInt(size)),
      "name" -> JString(fileName),
      "url" -> JString(fileUrl(key))) ++
      Option(FileStore.httpDigestOf(key)).map(d => JField("digest", JString(d))).toList)
  }

  def fileUrl(key: String): String = S.contextPath + "/files/" + key

  // ---------------------------------------------------------------- download

  def serveFile(key: String, req: Req, head: Boolean = false): LiftResponse = handleErrors {
    if (!FileStore.isValidKey(key)) notFound(key)
    else {
      val fileStore = Globals.fileStore.vend
      val size = fileStore.size(key) // throws NoSuchFileException
      val props = fileStore.getProperties(key)
      val etag = "\"" + key + "\""
      val cacheHeaders = List("ETag" -> etag, "Cache-Control" -> ImmutableCacheControl)

      if (req.header("If-None-Match").exists(matchesETag(_, etag))) {
        InMemoryResponse(Array(), cacheHeaders ::: responseHeaders, responseCookies, 304)
      } else {
        val contentType = safeContentType(props.getProperty("contentType"))
        val fileName = req.param("name").toOption.flatMap(cleanFileName)
          .orElse(Option(props.getProperty("fileName")).flatMap(cleanFileName))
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
   * Responds with `201 Created` and a JSON array describing the stored files.
   */
  def saveAndRespond(req: Req): LiftResponse = handleErrors {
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
        List(describe(fileStore, key, contentType, fileName))
      }
    }
    uploads match {
      case Full(list) if list.nonEmpty =>
        val location = list match {
          case single :: Nil => List("Location" -> fileUrl(single.key))
          case _ => Nil
        }
        JsonResponse(JArray(list.map(_.toJson)), location ::: responseHeaders, responseCookies, 201)
      case Failure(msg, _, _) => problem(400, "Invalid request", msg)
      case _ => problem(400, "No content", "The request contains no file.")
    }
  }

  /**
   * Stores the raw request body under the key the client computed. The content
   * is verified before it becomes visible. If the key already exists, the body
   * is not read.
   *
   * Responds with `201 Created` for new content and `200 OK` if the content
   * already existed.
   */
  def putFile(key: String, req: Req): LiftResponse = handleErrors {
    val fileStore = Globals.fileStore.vend
    if (!FileStore.isValidKey(key)) {
      problem(400, "Invalid key", s"Keys must look like ${fileStore.getAlgorithm.prefix}-<hex digest>.")
    } else if (FileStore.algorithmOf(key) != fileStore.getAlgorithm) {
      problem(400, "Unsupported algorithm", s"New content must be addressed with ${fileStore.getAlgorithm.prefix} keys.")
    } else if (req.uploadedFiles.nonEmpty || req.contentType.exists(_.toLowerCase.startsWith("application/x-www-form-urlencoded"))) {
      problem(415, "Unsupported content", "Send the file as raw request body.")
    } else {
      val contentType = req.contentType.openOr("application/octet-stream")
      val fileName = req.header("Slug").toOption.flatMap(s => cleanFileName(decodeSlug(s))).getOrElse(key)
      val existed = fileStore.exists(key)
      val stored: Box[Unit] = if (existed) Full(())
      else withBody(req) { in =>
        fileStore.store(in, key, maxUploadSize)
        ()
      }
      stored match {
        case Full(_) =>
          val upload = describe(fileStore, key, contentType, fileName)
          JsonResponse(upload.toJson, ("Location" -> fileUrl(key)) :: responseHeaders, responseCookies,
            if (existed) 200 else 201)
        case Failure(msg, _, _) => problem(400, "Invalid request", msg)
        case _ => problem(400, "No content", "The request has no body.")
      }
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
    describe(fileStore, key, fp.mimeType, cleanFileName(fp.fileName).getOrElse("unknown"))
  }

  /**
   * Records default metadata for a blob and returns a description of the upload.
   * Existing metadata is kept since identical content may have been uploaded before.
   */
  protected def describe(fileStore: FileStore, key: String, contentType: String, fileName: String): Upload = {
    val props = new Properties
    props.setProperty("contentType", Option(contentType).getOrElse("application/octet-stream"))
    props.setProperty("fileName", fileName)
    fileStore.setProperties(key, props)
    Upload(key, fileStore.size(key), props.getProperty("contentType"), fileName)
  }

  /** Runs `f` with the request body, preferring the unbuffered stream. */
  protected def withBody[A](req: Req)(f: InputStream => A): Box[A] =
    req.rawInputStream match {
      case Full(in) => Full(Using.resource(in)(f))
      case _ => req.body.map(data => f(new ByteArrayInputStream(data)))
    }

  protected def requireUploadPermission(f: => LiftResponse): LiftResponse =
    if (!anonymousUploadsAllowed && Globals.contextUser.vend == Globals.UNKNOWN_USER)
      problem(401, "Authentication required", "You need to be logged in to upload files.")
    else f

  // ------------------------------------------------------------------ errors

  protected def handleErrors(f: => LiftResponse): LiftResponse = try f catch {
    case e: LiftFlowOfControlException => throw e
    case e: DigestMismatchException => problem(422, "Digest mismatch", e.getMessage)
    case e: SizeLimitExceededException =>
      problem(413, "Content too large", s"Files may not be larger than ${e.getMaxSize} bytes.")
    case _: NoSuchFileException => problem(404, "Not found", "File does not exist.")
    case e: InvalidRequestException => problem(400, "Invalid request", e.getMessage)
    case NonFatal(e) =>
      logger.error("File request failed", e)
      problem(500, "Internal error", "The file could not be processed.")
  }

  protected def notFound(key: String): LiftResponse = problem(404, "Not found", "File does not exist.")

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
  private[rest] def matchesETag(header: String, etag: String): Boolean =
    header.split(",").iterator.map(_.trim.stripPrefix("W/")).exists(t => t == "*" || t == etag)

  /**
   * Parses a single `bytes` range (RFC 9110). Returns `None` if the header
   * should be ignored, `Some(Left(()))` if it is unsatisfiable or else the
   * inclusive start and end offsets.
   */
  private[rest] def parseRange(header: String, size: Long): Option[Either[Unit, (Long, Long)]] = {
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
  private[rest] def safeContentType(contentType: String): String = Option(contentType).map(_.trim) match {
    case Some(t) if MediaTypePattern.matches(t) => t
    case _ => "application/octet-stream"
  }

  private[rest] def baseType(contentType: String): String = contentType.split(";")(0).trim.toLowerCase

  /** Reduces a client supplied name to a plain file name without path or control characters. */
  private[rest] def cleanFileName(name: String): Option[String] = Option(name)
    .map(n => n.substring(math.max(n.lastIndexOf('/'), n.lastIndexOf('\\')) + 1))
    .map(_.filterNot(c => Character.isISOControl(c)).trim.take(255))
    .filter(n => n.nonEmpty && n != "." && n != "..")

  /** Slug headers are percent-encoded UTF-8 (RFC 5023). */
  private[rest] def decodeSlug(slug: String): String =
    try URLDecoder.decode(slug.replace("+", "%2B"), StandardCharsets.UTF_8)
    catch {
      case _: IllegalArgumentException => slug
    }

  /** Builds a Content-Disposition value with an ASCII fallback and an RFC 8187 encoded name. */
  private[rest] def contentDisposition(disposition: String, fileName: String): String = {
    val fallback = fileName.map(c => if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\' && c != '%') c else '_')
    val encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A")
    s"""$disposition; filename="$fallback"; filename*=UTF-8''$encoded"""
  }

  /**
   * Maps a `sha-256` entry of a `Content-Digest` header to the expected key.
   * Other algorithms are ignored.
   */
  private[rest] def expectedKeyFromDigest(header: Box[String]): Option[String] = header.toOption.flatMap { h =>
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
