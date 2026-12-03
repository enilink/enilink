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
    assertEquals(400, code(put("not-a-key", "x")))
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
}
