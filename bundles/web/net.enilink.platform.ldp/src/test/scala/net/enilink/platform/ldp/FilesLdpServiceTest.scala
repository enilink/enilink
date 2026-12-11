package net.enilink.platform.ldp

import com.google.inject.Guice
import net.enilink.komma.core.{ILiteral, KommaModule, Literal, Statement, URI, URIs}
import net.enilink.komma.model.*
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.*
import net.liftweb.util.Helpers.urlEncode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Comparator
import jakarta.servlet.http.HttpServletRequest
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

object FilesLdpServiceTest {
  var modelSet: IModelSet = uninitialized
  var storeDir: Path = uninitialized

  val modelUri: URI = URIs.createURI("http://example.org/models/files-test")
  val otherModelUri: URI = URIs.createURI("http://example.org/models/files-other")
  val alice: URI = URIs.createURI("urn:user:alice")

  @BeforeAll
  def setup(): Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    val factory: IModelSetFactory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])
    modelSet = factory.createModelSet(MODELS.NAMESPACE_URI.appendFragment("MemoryModelSet"))
    Globals.contextModelSet.default.set(Full(modelSet))
    storeDir = Files.createTempDirectory("files-ldp-test")
    Globals.fileStore.default.set(new FileStore(storeDir))

    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      for (uri <- List(modelUri, otherModelUri)) modelSet.createModel(uri).setLoaded(true)
    } finally {
      uow.end()
    }
  }

  @AfterAll
  def tearDown(): Unit = {
    modelSet.dispose()
    modelSet = null
    Files.walk(storeDir).sorted(Comparator.reverseOrder()).forEach(p => Files.delete(p))
  }
}

/**
 * Unit tests for the model-scoped /files endpoint.
 */
class FilesLdpServiceTest {
  import FilesLdpServiceTest.*

  val baseUrl = "http://foo.com/files"

  def call(httpRequest: HttpServletRequest, user: URI = alice): Box[BasicResponse] = {
    val req = Req(new HTTPRequestServlet(httpRequest, null), Nil, System.nanoTime)
    val uow = Globals.contextModelSet.vend.map(_.getUnitOfWork)
    try {
      uow.foreach(_.begin())
      CurrentReq.doWith(req) {
        Globals.contextUser.doWith(user) {
          FilesLdpService(req)().map(_.toResponse)
        }
      }
    } finally {
      uow.foreach(_.end())
    }
  }

  def request(httpMethod: String, url: String, params: List[(String, String)], hdrs: Map[String, List[String]] = Map.empty,
              data: Array[Byte] = Array.emptyByteArray, ct: String = null, user: URI = alice): Box[BasicResponse] =
    call(new MockHttpServletRequest(url) {
      method = httpMethod
      parameters = params

      // the Lift mock only has a query string for GET, servlet containers have one for all methods
      override def getQueryString(): String =
        if (params.isEmpty) null else params.map { case (k, v) => s"$k=${urlEncode(v)}" }.mkString("&")
      headers = hdrs
      body = data
      if (ct != null) contentType = ct
    }, user)

  def model(m: URI = modelUri) = List("model" -> m.toString)

  def post(data: String, fileName: String = "hello.txt", m: URI = modelUri, user: URI = alice): Box[BasicResponse] =
    request("POST", baseUrl, model(m), Map("Slug" -> List(fileName)), data.getBytes(StandardCharsets.UTF_8),
      "text/plain", user)

  def code(resp: Box[BasicResponse]): Int = resp.map(_.code).getOrElse(-1)

  def header(resp: Box[BasicResponse], name: String): List[String] =
    resp.toList.flatMap(_.headers).collect { case (k, v) if k.equalsIgnoreCase(name) => v }

  def text(resp: Box[BasicResponse]): String = resp.map {
    case InMemoryResponse(data, _, _, _) => new String(data, StandardCharsets.UTF_8)
    case StreamingResponse(in, onEnd, _, _, _, _) =>
      try new String(in.readAllBytes(), StandardCharsets.UTF_8) finally onEnd()
    case r: OutputStreamResponse =>
      val out = new ByteArrayOutputStream()
      r.out(out)
      out.toString(StandardCharsets.UTF_8)
    case other => fail(s"Unexpected response $other"); ""
  }.getOrElse("")

  /** Key of the file at a Location URL. */
  def keyOf(location: String): String = location.stripPrefix(baseUrl + "/").takeWhile(_ != '?')

  def attached(key: String, m: URI = modelUri): Boolean = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try modelSet.getModel(m, false).getManager.hasMatchAsserted(URIs.createURI("blobs:" + key),
      RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)
    finally uow.end()
  }

  @Test
  def requestsWithoutModelAreRejected(): Unit = {
    for (resp <- List(
      request("GET", baseUrl, Nil),
      request("POST", baseUrl, Nil, data = "x".getBytes, ct = "text/plain"),
      request("GET", baseUrl + "/sha256-" + "0" * 64, Nil))) {
      assertEquals(400, code(resp), text(resp))
      assertEquals(List("application/problem+json"), header(resp, "Content-Type"))
    }
  }

  @Test
  def unknownModelIsNotFound(): Unit = {
    val resp = request("GET", baseUrl, model(URIs.createURI("http://example.org/models/missing")))
    assertEquals(404, code(resp), text(resp))
  }

  @Test
  def unknownModelIsNotFoundForAnonymousUsersWithoutAcls(): Unit = {
    // without ACLs anonymous users can read every model, so nothing is hidden by asking them to log in
    val missing = model(URIs.createURI("http://example.org/models/missing"))
    for (url <- List(baseUrl, baseUrl + "/sha256-" + "0" * 64)) {
      val resp = request("GET", url, missing, user = Globals.UNKNOWN_USER)
      assertEquals(404, code(resp), text(resp))
      assertEquals(List("application/problem+json"), header(resp, "Content-Type"))
    }
  }

  @Test
  def optionsWorksWithoutModel(): Unit = {
    val resp = request("OPTIONS", baseUrl, Nil)
    assertEquals(204, code(resp))
    assertEquals(List(FilesLdpService.CONTAINER_ALLOW), header(resp, "Allow"))
    assertEquals(List("*/*"), header(resp, "Accept-Post"))
  }

  @Test
  def postStoresAndAttachesFile(): Unit = {
    val resp = post("hello world")
    assertEquals(201, code(resp), text(resp))
    val location = header(resp, "Location").head
    assertTrue(location.startsWith(baseUrl + "/sha256-"), location)
    assertTrue(location.endsWith("?model=" + urlEncode(modelUri.toString)), location)
    val key = keyOf(location)
    assertTrue(attached(key))
    assertFalse(attached(key, otherModelUri))
    assertTrue(text(resp).contains(key), text(resp))
  }

  @Test
  def postingSameContentAgainUpdatesAttachment(): Unit = {
    val first = post("same content", "a.txt")
    assertEquals(201, code(first), text(first))
    val again = post("same content", "b.txt")
    assertEquals(200, code(again), text(again))
    val key = keyOf(header(again, "Location").head)
    val download = request("GET", baseUrl + "/" + key, model())
    assertTrue(header(download, "Content-Disposition").exists(_.contains("b.txt")), header(download, "Content-Disposition").toString)
  }

  @Test
  def anonymousUploadsAreRejected(): Unit = {
    val resp = post("anonymous", user = Globals.UNKNOWN_USER)
    assertEquals(401, code(resp), text(resp))
    assertEquals(List("Basic realm=\"enilink\""), header(resp, "WWW-Authenticate"))
  }

  @Test
  def downloadUsesMetadataOfModel(): Unit = {
    val key = keyOf(header(post("download me", "note.txt"), "Location").head)
    val resp = request("GET", baseUrl + "/" + key, model())
    val content = text(resp) // streamed, can be read only once
    assertEquals(200, code(resp), content)
    assertEquals("download me", content)
    assertTrue(header(resp, "Content-Type").exists(_.startsWith("text/plain")), header(resp, "Content-Type").toString)
    assertTrue(header(resp, "Content-Disposition").exists(_.contains("note.txt")))
    assertEquals(List("\"" + key + "\""), header(resp, "ETag"))
    assertEquals(List("private, no-cache"), header(resp, "Cache-Control"))
    val links = header(resp, "Link").mkString(", ")
    assertTrue(links.contains(LDP.TYPE_NONRDFSOURCE.toString), links)
    assertTrue(links.contains("rel=\"up\""), links)
  }

  @Test
  def notModifiedAfterAccessCheck(): Unit = {
    val key = keyOf(header(post("cached"), "Location").head)
    val resp = request("GET", baseUrl + "/" + key, model(), Map("If-None-Match" -> List("\"" + key + "\"")))
    assertEquals(304, code(resp))
    // other models don't grant access, even if the client knows the ETag
    val other = request("GET", baseUrl + "/" + key, model(otherModelUri), Map("If-None-Match" -> List("\"" + key + "\"")))
    assertEquals(404, code(other))
  }

  @Test
  def fileIsNotServedThroughModelsThatDontReferenceIt(): Unit = {
    val key = keyOf(header(post("secret"), "Location").head)
    val resp = request("GET", baseUrl + "/" + key, model(otherModelUri))
    assertEquals(404, code(resp), text(resp))
    assertFalse(text(resp).contains("secret"))
  }

  @Test
  def headSendsNoBody(): Unit = {
    val key = keyOf(header(post("head content"), "Location").head)
    val resp = request("HEAD", baseUrl + "/" + key, model())
    assertEquals(200, code(resp))
    assertEquals("", text(resp))
  }

  @Test
  def containerListsAttachedFiles(): Unit = {
    val key = keyOf(header(post("listed", "listed.txt"), "Location").head)
    val resp = request("GET", baseUrl, model(), Map("Accept" -> List("text/turtle")))
    val content = text(resp)
    assertEquals(200, code(resp), content)
    assertTrue(content.contains("ldp:BasicContainer"), content)
    assertTrue(content.contains("ldp:contains"), content)
    assertTrue(content.contains(s"$baseUrl/$key?model="), content)
    assertTrue(content.contains(s"blobs:$key"), content)
    assertTrue(content.contains("listed.txt"), content)
    assertEquals(List(FilesLdpService.CONTAINER_ALLOW), header(resp, "Allow"))
    assertTrue(header(resp, "Accept-Patch").isEmpty)
    assertTrue(header(resp, "Link").exists(_.contains(LDP.TYPE_BASICCONTAINER.toString)))
  }

  @Test
  def unsupportedMethodsAreRejected(): Unit = {
    val resp = request("DELETE", baseUrl, model())
    assertEquals(405, code(resp))
    assertEquals(List(FilesLdpService.CONTAINER_ALLOW), header(resp, "Allow"))
  }

  /** The key the file store computes for the given content. */
  def sha256Key(data: String): String =
    "sha256-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)))

  def put(key: String, data: String, m: URI = modelUri, slug: Option[String] = Some("put.txt"),
          user: URI = alice): Box[BasicResponse] =
    request("PUT", baseUrl + "/" + key, model(m), slug.map(s => Map("Slug" -> List(s))).getOrElse(Map.empty),
      data.getBytes(StandardCharsets.UTF_8), "text/plain", user)

  @Test
  def putStoresVerifiedContentAndAttachesIt(): Unit = {
    val key = sha256Key("put content")
    val first = put(key, "put content")
    assertEquals(201, code(first), text(first))
    assertEquals(List(s"$baseUrl/$key?model=${urlEncode(modelUri.toString)}"), header(first, "Location"))
    assertTrue(attached(key))
    // PUT is idempotent
    val again = put(key, "put content")
    assertEquals(200, code(again), text(again))
  }

  @Test
  def putKeepsNameWithoutSlug(): Unit = {
    val key = sha256Key("named content")
    assertEquals(201, code(put(key, "named content", slug = Some("named.txt"))))
    assertEquals(200, code(put(key, "named content", slug = None)))
    val download = request("GET", baseUrl + "/" + key, model())
    assertTrue(header(download, "Content-Disposition").exists(_.contains("named.txt")),
      header(download, "Content-Disposition").toString)
  }

  @Test
  def putRejectsContentThatDoesntMatchKey(): Unit = {
    val key = sha256Key("expected")
    val resp = put(key, "something else")
    assertEquals(422, code(resp), text(resp))
    assertFalse(attached(key))
  }

  @Test
  def knowingKeyDoesntAllowAttachingExistingContent(): Unit = {
    // the content is attached to one model ...
    val key = keyOf(header(post("confidential", m = otherModelUri), "Location").head)
    // ... and can't be attached to another one without sending it
    val resp = put(key, "")
    assertEquals(422, code(resp), text(resp))
    assertFalse(attached(key))
    assertEquals(404, code(request("GET", baseUrl + "/" + key, model())))
  }

  @Test
  def putRejectsInvalidKeys(): Unit = {
    // segments that aren't keys are names of files, see the tests for named files
    assertEquals(400, code(put("sha1-" + "0" * 40, "x")))
  }

  @Test
  def deleteRemovesAttachmentButKeepsContent(): Unit = {
    val key = keyOf(header(post("to be removed"), "Location").head)
    val resp = request("DELETE", baseUrl + "/" + key, model())
    assertEquals(204, code(resp), text(resp))
    assertFalse(attached(key))
    assertEquals(404, code(request("GET", baseUrl + "/" + key, model())))
    assertFalse(text(request("GET", baseUrl, model())).contains(key))
    // other models may still refer to the content
    assertTrue(Globals.fileStore.vend.exists(key))
  }

  @Test
  def deleteOfUnattachedFileIsNotFound(): Unit = {
    val key = keyOf(header(post("only in other model", m = otherModelUri), "Location").head)
    assertEquals(404, code(request("DELETE", baseUrl + "/" + key, model())))
    assertTrue(attached(key, otherModelUri))
  }

  @Test
  def fileAllowsPutAndDelete(): Unit = {
    val resp = request("OPTIONS", baseUrl + "/" + sha256Key("x"), Nil)
    assertEquals(List(FilesLdpService.FILE_ALLOW), header(resp, "Allow"))
    assertEquals(405, code(request("POST", baseUrl + "/" + sha256Key("x"), model(), data = "x".getBytes, ct = "text/plain")))
  }

  /** Writes statements to a model directly, like a user with write access could do with SPARQL. */
  def write(m: URI, stmts: Statement*): Unit = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try modelSet.getModel(m, false).getManager.add(stmts.asJava)
    finally uow.end()
  }

  def proofOf(key: String, m: URI): String = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try modelSet.getModel(m, false).getManager
      .matchAsserted(URIs.createURI("blobs:" + key), AttachmentProof.PROPERTY, null).toList.asScala
      .map(_.getObject.asInstanceOf[ILiteral].getLabel).toList
    finally uow.end()
  }.headOption.getOrElse(fail(s"No proof for $key in $m"))

  def forge(key: String, m: URI, proof: Option[String]): Unit = {
    val blob = URIs.createURI("blobs:" + key)
    write(m, (List(
      new Statement(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
      new Statement(blob, DCTERMS.DCTERMS_PROPERTY_TITLE, new Literal("forged.txt"))) ++
      proof.map(p => new Statement(blob, AttachmentProof.PROPERTY, new Literal(p))))*)
  }

  @Test
  def attachmentsHaveAProof(): Unit = {
    val key = keyOf(header(post("with proof"), "Location").head)
    assertTrue(AttachmentProof.verify(Globals.fileStore.vend, modelUri, key, proofOf(key, modelUri)))
    assertTrue(Files.isRegularFile(storeDir.resolve(AttachmentProof.SECRET_FILE)))
  }

  @Test
  def recordsWithoutProofDontGrantAccess(): Unit = {
    // the content is attached to another model ...
    val key = keyOf(header(post("forged without proof", m = otherModelUri), "Location").head)
    // ... and a user who knows the key writes an attachment record into a model they can change
    forge(key, modelUri, None)
    assertEquals(404, code(request("GET", baseUrl + "/" + key, model())))
    assertEquals(404, code(request("DELETE", baseUrl + "/" + key, model())))
    assertFalse(text(request("GET", baseUrl, model())).contains(key))
  }

  @Test
  def proofsOfOtherModelsAreInvalid(): Unit = {
    val key = keyOf(header(post("forged with copied proof", m = otherModelUri), "Location").head)
    forge(key, modelUri, Some(proofOf(key, otherModelUri)))
    assertEquals(404, code(request("GET", baseUrl + "/" + key, model())))
    forge(key, modelUri, Some("hmac-sha256:invalid"))
    assertEquals(404, code(request("GET", baseUrl + "/" + key, model())))
  }

  @Test
  def uploadReplacesRecordWithoutProof(): Unit = {
    val key = sha256Key("uploaded after forgery")
    forge(key, modelUri, Some("hmac-sha256:invalid"))
    val resp = put(key, "uploaded after forgery", slug = Some("real.txt"))
    assertEquals(201, code(resp), text(resp))
    val download = request("GET", baseUrl + "/" + key, model())
    assertEquals("uploaded after forgery", text(download))
    assertEquals(200, code(download))
    assertTrue(header(download, "Content-Disposition").exists(_.contains("real.txt")),
      header(download, "Content-Disposition").toString)
    assertTrue(AttachmentProof.verify(Globals.fileStore.vend, modelUri, key, proofOf(key, modelUri)))
  }

  // ---- named files ----

  def putNamed(rawName: String, data: String, hdrs: Map[String, List[String]] = Map.empty, m: URI = modelUri,
               user: URI = alice, ct: String = "text/plain"): Box[BasicResponse] =
    request("PUT", baseUrl + "/" + rawName, model(m), hdrs, data.getBytes(StandardCharsets.UTF_8), ct, user)

  def getNamed(rawName: String, hdrs: Map[String, List[String]] = Map.empty, m: URI = modelUri,
               user: URI = alice): Box[BasicResponse] =
    request("GET", baseUrl + "/" + rawName, model(m), hdrs, user = user)

  def namedUrl(rawName: String, m: URI = modelUri) = s"$baseUrl/$rawName?model=${urlEncode(m.toString)}"

  def keyUrl(key: String, m: URI = modelUri) = s"$baseUrl/$key?model=${urlEncode(m.toString)}"

  def quoted(key: String) = "\"" + key + "\""

  @Test
  def putCreatesAndReplacesNamedFile(): Unit = {
    val v1 = sha256Key("restart v1")
    val created = putNamed("restart.txt", "restart v1")
    assertEquals(201, code(created), text(created))
    assertEquals(List(namedUrl("restart.txt")), header(created, "Location"))
    assertEquals(List(quoted(v1)), header(created, "ETag"))
    assertEquals(List(keyUrl(v1)), header(created, "Content-Location"))

    val first = getNamed("restart.txt")
    assertEquals("restart v1", text(first))
    assertEquals(200, code(first))
    assertEquals(List(quoted(v1)), header(first, "ETag"))
    assertEquals(List(keyUrl(v1)), header(first, "Content-Location"))
    assertTrue(header(first, "Content-Disposition").exists(_.contains("restart.txt")), header(first, "Content-Disposition").toString)
    assertTrue(header(first, "Content-Type").exists(_.startsWith("text/plain")), header(first, "Content-Type").toString)

    val v2 = sha256Key("restart v2")
    val replaced = putNamed("restart.txt", "restart v2")
    assertEquals(200, code(replaced), text(replaced))
    assertTrue(header(replaced, "Location").isEmpty)
    assertEquals(List(quoted(v2)), header(replaced, "ETag"))
    assertEquals("restart v2", text(getNamed("restart.txt")))

    // the previous content isn't referred to anymore
    assertFalse(attached(v1))
    assertEquals(404, code(request("GET", baseUrl + "/" + v1, model())))
    assertTrue(attached(v2))
    assertEquals(304, code(getNamed("restart.txt", Map("If-None-Match" -> List(quoted(v2))))))
  }

  @Test
  def previousContentStaysAttachedIfReferredToOtherwise(): Unit = {
    val shared = sha256Key("shared by names")
    assertEquals(201, code(putNamed("first.txt", "shared by names")))
    assertEquals(201, code(putNamed("second.txt", "shared by names")))
    assertEquals(200, code(putNamed("first.txt", "first only")))
    assertTrue(attached(shared))
    assertEquals("shared by names", text(getNamed("second.txt")))
    val key = request("GET", baseUrl + "/" + shared, model())
    assertEquals("shared by names", text(key))
  }

  @Test
  def filesAttachedDirectlyStayAttachedWhenNamedFilesChange(): Unit = {
    val uploaded = post("uploaded on its own", "own.txt")
    assertEquals(201, code(uploaded), text(uploaded))
    val key = keyOf(header(uploaded, "Location").head)

    // a named file shares the content, then gets other content and is finally deleted
    assertEquals(201, code(putNamed("shares.txt", "uploaded on its own")))
    assertEquals(200, code(putNamed("shares.txt", "other content")))
    assertTrue(attached(key))
    assertEquals("uploaded on its own", text(request("GET", baseUrl + "/" + key, model())))

    assertEquals(200, code(putNamed("shares.txt", "uploaded on its own")))
    assertEquals(204, code(request("DELETE", baseUrl + "/shares.txt", model())))
    assertTrue(attached(key))
    assertEquals("uploaded on its own", text(request("GET", baseUrl + "/" + key, model())))
  }

  @Test
  def namedFilesKeepMetadataOfSharedContent(): Unit = {
    val data = "shared metadata"
    val uploaded = request("POST", baseUrl, model(), Map("Slug" -> List("report.pdf")),
      data.getBytes(StandardCharsets.UTF_8), "application/pdf")
    assertEquals(201, code(uploaded), text(uploaded))
    val key = keyOf(header(uploaded, "Location").head)
    assertEquals(201, code(putNamed("copy.bin", data, ct = "application/octet-stream")))

    val byKey = request("GET", baseUrl + "/" + key, model())
    assertEquals(data, text(byKey))
    assertTrue(header(byKey, "Content-Type").exists(_.startsWith("application/pdf")), header(byKey, "Content-Type").toString)
    assertTrue(header(byKey, "Content-Disposition").exists(_.contains("report.pdf")), header(byKey, "Content-Disposition").toString)

    val byName = getNamed("copy.bin")
    assertEquals(data, text(byName))
    assertTrue(header(byName, "Content-Type").exists(_.startsWith("application/octet-stream")), header(byName, "Content-Type").toString)
    assertTrue(header(byName, "Content-Disposition").exists(_.contains("copy.bin")), header(byName, "Content-Disposition").toString)
  }

  @Test
  def starPreconditionsRegardNamesWithoutAttachedContent(): Unit = {
    val name = "unattached.txt"
    val resource = NamedFiles.iri(modelUri, name)
    val foreign = sha256Key("never attached")
    write(modelUri,
      new Statement(resource, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
      new Statement(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, URIs.createURI("blobs:" + foreign)))
    assertEquals(404, code(getNamed(name)))
    // the name exists, although its content isn't served
    assertEquals(412, code(putNamed(name, "x", Map("If-None-Match" -> List("*")))))
    assertEquals(412, code(putNamed(name, "x", Map("If-Match" -> List(quoted(foreign))))))
    assertEquals(200, code(putNamed(name, "now attached", Map("If-Match" -> List("*")))))
    assertEquals("now attached", text(getNamed(name)))
  }

  @Test
  def conditionalPuts(): Unit = {
    val key = sha256Key("conditional v1")
    assertEquals(412, code(putNamed("conditional.txt", "x", Map("If-Match" -> List("*")))))
    assertEquals(201, code(putNamed("conditional.txt", "conditional v1", Map("If-None-Match" -> List("*")))))
    assertEquals(412, code(putNamed("conditional.txt", "x", Map("If-None-Match" -> List("*")))))
    assertEquals(412, code(putNamed("conditional.txt", "x", Map("If-Match" -> List(quoted(sha256Key("other")))))))
    assertEquals(200, code(putNamed("conditional.txt", "conditional v2", Map("If-Match" -> List(quoted(key))))))
    assertEquals("conditional v2", text(getNamed("conditional.txt")))
    // a failed precondition doesn't change the file
    assertEquals(412, code(putNamed("conditional.txt", "x", Map("If-Match" -> List(quoted(key))))))
    assertEquals("conditional v2", text(getNamed("conditional.txt")))
  }

  @Test
  def contentDigestIsVerified(): Unit = {
    val wrong = java.util.Base64.getEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest("other".getBytes))
    val resp = putNamed("digest.txt", "digest content", Map("Content-Digest" -> List(s"sha-256=:$wrong:")))
    assertEquals(422, code(resp), text(resp))
    assertEquals(404, code(getNamed("digest.txt")))
  }

  @Test
  def deleteRemovesNamedFile(): Unit = {
    val key = sha256Key("delete me by name")
    assertEquals(201, code(putNamed("delete-me.txt", "delete me by name")))
    assertEquals(412, code(request("DELETE", baseUrl + "/delete-me.txt", model(), Map("If-Match" -> List(quoted("x"))))))
    assertEquals(204, code(request("DELETE", baseUrl + "/delete-me.txt", model())))
    assertEquals(404, code(getNamed("delete-me.txt")))
    assertEquals(404, code(request("DELETE", baseUrl + "/delete-me.txt", model())))
    assertFalse(attached(key))
    assertTrue(Globals.fileStore.vend.exists(key))
  }

  @Test
  def namesWithSpecialCharacters(): Unit = {
    val raw = "Bericht%20%C3%BCber%20Q3.pdf"
    val resp = putNamed(raw, "report", ct = "application/pdf")
    assertEquals(201, code(resp), text(resp))
    assertEquals(List(namedUrl(raw)), header(resp, "Location"))
    // the decomposed form addresses the same file
    val download = getNamed("Bericht%20u%CC%88ber%20Q3.pdf")
    assertEquals("report", text(download))
    assertTrue(header(download, "Content-Disposition").exists(_.contains("filename*=UTF-8''Bericht%20%C3%BCber%20Q3.pdf")),
      header(download, "Content-Disposition").toString)
    // + is a plus sign, not a space
    assertEquals(201, code(putNamed("a+b.txt", "plus")))
    assertEquals(404, code(getNamed("a%20b.txt")))
    assertEquals("plus", text(getNamed("a%2Bb.txt")))
  }

  @Test
  def invalidNamesAreRejected(): Unit = {
    for (raw <- List("a%2Fb", "%2E%2E", "%FF")) {
      val resp = putNamed(raw, "x")
      assertEquals(400, code(resp), raw + ": " + text(resp))
      assertEquals(List("application/problem+json"), header(resp, "Content-Type"))
    }
    assertEquals(405, code(request("POST", baseUrl + "/posted.txt", model(), data = "x".getBytes, ct = "text/plain")))
  }

  @Test
  def namedFilesNeedAttachedContent(): Unit = {
    // content attached to another model, and a named file that refers to it, written by other means
    val key = keyOf(header(post("foreign for names", m = otherModelUri), "Location").head)
    val resource = NamedFiles.iri(modelUri, "forged.txt")
    write(modelUri,
      new Statement(resource, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
      new Statement(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, URIs.createURI("blobs:" + key)))
    val resp = getNamed("forged.txt")
    assertEquals(404, code(resp), text(resp))
    assertFalse(text(resp).contains("foreign for names"))
  }

  @Test
  def containerListsNamedFiles(): Unit = {
    val key = sha256Key("listed by name")
    assertEquals(201, code(putNamed("listed%20name.txt", "listed by name")))
    val content = text(request("GET", baseUrl, model(), Map("Accept" -> List("text/turtle"))))
    assertTrue(content.contains(s"<$baseUrl/listed%20name.txt?model="), content)
    assertTrue(content.contains("#files/listed%20name.txt>"), content)
    assertTrue(content.contains(s"blobs:$key"), content)
  }

  @Test
  def multipartBodiesAreRejectedForNames(): Unit = {
    val resp = putNamed("form.txt", "a=b", ct = "application/x-www-form-urlencoded")
    assertEquals(415, code(resp), text(resp))
  }
}
