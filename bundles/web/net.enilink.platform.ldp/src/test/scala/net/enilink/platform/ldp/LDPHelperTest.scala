package net.enilink.platform.ldp

import com.google.inject.Guice
import net.enilink.komma.core.{KommaModule, Literal, Statement, URI, URIs}
import net.enilink.komma.model.*
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, CurrentReq, InMemoryResponse, Req}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

/**
 * Companion object of unit tests for endpoints registered via [[LDPHelper.register]]
 */
object LDPHelperTest {
  var modelSet: IModelSet = uninitialized
  var storeDir: Path = uninitialized

  /** Root container whose IRIs differ from the request URLs (http://foo.com/rdf/...). */
  val containerUri: URI = URIs.createURI("http://example.org/rdf/")
  val resourceUri: URI = containerUri.appendLocalPart("res1")
  val p: URI = URIs.createURI("urn:p")

  object TestLdp extends LDPHelper {
    register("rdf", containerUri, null)
  }

  @BeforeAll
  def setup(): Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    module.includeModule(new LdpModule)
    val factory: IModelSetFactory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])
    modelSet = factory.createModelSet(MODELS.NAMESPACE_URI.appendFragment("MemoryModelSet"))
    Globals.contextModelSet.default.set(Full(modelSet))
    storeDir = Files.createTempDirectory("ldp-helper-test")
    Globals.fileStore.default.set(new FileStore(storeDir))

    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      val model = modelSet.createModel(containerUri)
      model.setLoaded(true)
      model.getManager.add(List(
        new Statement(containerUri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER),
        new Statement(containerUri, LDP.PROPERTY_CONTAINS, resourceUri),
        new Statement(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_RDFSOURCE),
        new Statement(resourceUri, p, "value")
      ).asJava)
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
 * Unit tests for endpoints registered via [[LDPHelper.register]]
 */
class LDPHelperTest {
  import LDPHelperTest.*

  val primaryTopic = "<http://xmlns.com/foaf/0.1/primaryTopic>"

  def get(url: String): Box[BasicResponse] = {
    val req = Req(new HTTPRequestServlet(new MockHttpServletRequest(url) {
      method = "GET"
      headers = Map("Accept" -> List("text/turtle"))
    }, null), Nil, System.nanoTime)
    val uow = modelSet.getUnitOfWork
    try {
      uow.begin()
      CurrentReq.doWith(req)(TestLdp(req)().map(_.toResponse))
    } finally {
      uow.end()
    }
  }

  def header(resp: Box[BasicResponse], name: String): List[String] =
    resp.toList.flatMap(_.headers).collect { case (k, v) if k.equalsIgnoreCase(name) => v }

  def body(resp: Box[BasicResponse]): String = resp match {
    case Full(InMemoryResponse(data, _, _, _)) => new String(data, StandardCharsets.UTF_8)
    case other => fail(s"Unexpected response: $other"); ""
  }

  def assertDescribes(requestUrl: String, topic: URI): Unit = {
    val resp = get(requestUrl)
    val text = body(resp)
    assertEquals(200, resp.map(_.code).getOrElse(-1), text)
    // the LDP resource at the request URL is a document about the resource with the original IRI
    assertTrue(text.contains(s"<$requestUrl> $primaryTopic <$topic>"), text)
    assertFalse(text.contains("sameAs") || text.contains("http://www.w3.org/2002/07/owl#"), text)
    val links = header(resp, "Link")
    assertTrue(links.exists(_.contains(s"""<$topic>; rel="describes"""")), links.toString)
    assertTrue(links.exists(_.contains("rel=type")), links.toString)
  }

  @Test
  def rootContainerDescribesContainerIri(): Unit = {
    assertDescribes("http://foo.com/rdf/", containerUri)
  }

  @Test
  def resourceDescribesResourceIri(): Unit = {
    assertDescribes("http://foo.com/rdf/res1", resourceUri)
    assertTrue(body(get("http://foo.com/rdf/res1")).contains("\"value\""))
  }

  /**
   * A user who can write the container's model, but never uploaded the content, must not be able to read it
   * by adding a binary resource that refers to its key.
   */
  @Test
  def binaryResourceWithKnownKeyDoesntServeForeignContent(): Unit = {
    // content that was uploaded elsewhere, e.g. attached to another model
    val key = Globals.fileStore.vend.store("foreign content".getBytes(StandardCharsets.UTF_8))
    val forged = containerUri.appendLocalPart("forged")
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      modelSet.getModel(containerUri, false).getManager.add(List(
        new Statement(containerUri, LDP.PROPERTY_CONTAINS, forged),
        new Statement(forged, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(forged, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, URIs.createURI("blobs:" + key)),
        new Statement(forged, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal("text/plain"))
      ).asJava)
    } finally {
      uow.end()
    }

    val resp = get("http://foo.com/rdf/forged")
    val text = resp match {
      case Full(InMemoryResponse(data, _, _, _)) => new String(data, StandardCharsets.UTF_8)
      case _ => ""
    }
    assertFalse(text.contains("foreign content"), "content of a foreign blob was served")
    assertEquals(404, resp.map(_.code).getOrElse(-1), text)
  }

  /**
   * The key of the content must only be taken from `blobs:` URIs: an identifier with another scheme whose last
   * segment looks like a key must not serve the content either, also not next to an attached blob.
   */
  @Test
  def binaryResourceWithKeyInOtherUriDoesntServeForeignContent(): Unit = {
    val key = Globals.fileStore.vend.store("other foreign content".getBytes(StandardCharsets.UTF_8))
    val ownKey = Globals.fileStore.vend.store("own content".getBytes(StandardCharsets.UTF_8))
    val disguised = URIs.createURI("http://attacker.example/" + key)
    val onlyDisguised = containerUri.appendLocalPart("disguised")
    val mixed = containerUri.appendLocalPart("mixed")
    val literal = containerUri.appendLocalPart("literal")
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      val model = modelSet.getModel(containerUri, false)
      val tx = model.getManager.getTransaction
      tx.begin()
      Attachments.attach(model, ownKey, "text/plain", "own.txt", 11, directly = false)
      tx.commit()
      model.getManager.add(List(
        new Statement(containerUri, LDP.PROPERTY_CONTAINS, onlyDisguised),
        new Statement(onlyDisguised, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(onlyDisguised, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, disguised),
        new Statement(onlyDisguised, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal("text/plain")),
        new Statement(containerUri, LDP.PROPERTY_CONTAINS, mixed),
        new Statement(mixed, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(mixed, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, URIs.createURI("blobs:" + ownKey)),
        new Statement(mixed, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, disguised),
        new Statement(mixed, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal("text/plain")),
        // a literal as identifier must not cause an error
        new Statement(containerUri, LDP.PROPERTY_CONTAINS, literal),
        new Statement(literal, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(literal, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, new Literal(key)),
        new Statement(literal, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal("text/plain"))
      ).asJava)
    } finally {
      uow.end()
    }

    val responses = List("disguised", "mixed", "literal").map(name => name -> get("http://foo.com/rdf/" + name))
    val leaked = responses.collect { case (name, Full(InMemoryResponse(data, _, _, _)))
      if new String(data, StandardCharsets.UTF_8).contains("other foreign content") => name
    }
    assertEquals(Nil, leaked, "content of a foreign blob was served")
    // the attached content of the resource is served
    assertEquals("own content", body(responses(1)._2))
    assertTrue(responses(2)._2.map(_.code).exists(_ < 500), responses(2)._2.toString)
  }

  def send(httpMethod: String, url: String, data: String, hdrs: Map[String, List[String]] = Map.empty,
           // text/plain would be parsed as N-Triples
           ct: String = "application/octet-stream", helper: LDPHelper = TestLdp): Box[BasicResponse] = {
    val bytes = data.getBytes(StandardCharsets.UTF_8)
    val req = Req(new HTTPRequestServlet(new MockHttpServletRequest(url) {
      method = httpMethod
      headers = hdrs
      this.body = bytes
      contentType = ct
    }, null), Nil, System.nanoTime)
    val uow = modelSet.getUnitOfWork
    try {
      uow.begin()
      CurrentReq.doWith(req)(helper(req)().map(_.toResponse))
    } finally {
      uow.end()
    }
  }

  def attachedKeys(m: URI): List[String] = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try Attachments.list(modelSet.getModel(m, false)).map(_.opaquePart)
    finally uow.end()
  }

  @Test
  def postedBinaryResourceIsAttachedAndServed(): Unit = {
    val resp = send("POST", "http://foo.com/rdf/", "posted content", Map("Slug" -> List("posted.txt")))
    assertEquals(201, resp.map(_.code).getOrElse(-1), resp.toString)
    val location = header(resp, "Location").head
    val key = Globals.fileStore.vend.store("posted content".getBytes(StandardCharsets.UTF_8))
    assertTrue(attachedKeys(containerUri).contains(key))
    val requestUrl = location.replace(containerUri.toString, "http://foo.com/rdf/")
    val download = get(requestUrl)
    assertEquals(200, download.map(_.code).getOrElse(-1), download.toString)
    assertEquals("posted content", body(download))
    // the resource is contained in the container it was posted to
    assertTrue(body(get("http://foo.com/rdf/")).contains(s"<$location>"), body(get("http://foo.com/rdf/")))
  }

  @Test
  def putReplacesBinaryContent(): Unit = {
    val location = header(send("POST", "http://foo.com/rdf/", "old content", Map("Slug" -> List("replaced.txt"))),
      "Location").head
    val requestUrl = location.replace(containerUri.toString, "http://foo.com/rdf/")
    val etag = header(get(requestUrl), "ETag").head
    val resp = send("PUT", requestUrl, "new content", Map("If-Match" -> List(etag)))
    assertTrue(resp.map(_.code).exists(c => c >= 200 && c < 300), resp.toString)
    val key = Globals.fileStore.vend.store("new content".getBytes(StandardCharsets.UTF_8))
    assertTrue(attachedKeys(containerUri).contains(key))
    assertEquals("new content", body(get(requestUrl)))
    // like after DELETE, the previous content isn't attached anymore
    val oldKey = Globals.fileStore.vend.store("old content".getBytes(StandardCharsets.UTF_8))
    assertFalse(attachedKeys(containerUri).contains(oldKey))
  }

  def postBinary(data: String, name: String): String = {
    val resp = send("POST", "http://foo.com/rdf/", data, Map("Slug" -> List(name)))
    assertEquals(201, resp.map(_.code).getOrElse(-1), resp.toString)
    header(resp, "Location").head.replace(containerUri.toString, "http://foo.com/rdf/")
  }

  def delete(url: String): Box[BasicResponse] = {
    val req = Req(new HTTPRequestServlet(new MockHttpServletRequest(url) {
      method = "DELETE"
    }, null), Nil, System.nanoTime)
    val uow = modelSet.getUnitOfWork
    try {
      uow.begin()
      CurrentReq.doWith(req)(TestLdp(req)().map(_.toResponse))
    } finally {
      uow.end()
    }
  }

  @Test
  def deletingBinaryResourceDetachesItsContent(): Unit = {
    val url = postBinary("deleted with its resource", "deleted.txt")
    val key = Globals.fileStore.vend.store("deleted with its resource".getBytes(StandardCharsets.UTF_8))
    assertTrue(attachedKeys(containerUri).contains(key))
    val resp = delete(url)
    assertTrue(resp.map(_.code).exists(c => c >= 200 && c < 300), resp.toString)
    assertFalse(attachedKeys(containerUri).contains(key))
    // other models may still refer to the content
    assertTrue(Globals.fileStore.vend.exists(key))
  }

  @Test
  def deletingBinaryResourceKeepsContentReferredToOtherwise(): Unit = {
    val first = postBinary("shared by two resources", "first.txt")
    val second = postBinary("shared by two resources", "second.txt")
    val key = Globals.fileStore.vend.store("shared by two resources".getBytes(StandardCharsets.UTF_8))
    val resp = delete(first)
    assertTrue(resp.map(_.code).exists(c => c >= 200 && c < 300), resp.toString)
    assertTrue(attachedKeys(containerUri).contains(key))
    assertEquals("shared by two resources", body(get(second)))
    delete(second)
    assertFalse(attachedKeys(containerUri).contains(key))
  }

  /** Files attached to the model itself, e.g. through `/files?model=…`, stay attached if a resource with the same content is deleted. */
  @Test
  def deletingBinaryResourceKeepsDirectAttachment(): Unit = {
    val data = "attached directly and as content"
    val key = Globals.fileStore.vend.store(data.getBytes(StandardCharsets.UTF_8))
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      val model = modelSet.getModel(containerUri, false)
      val tx = model.getManager.getTransaction
      tx.begin()
      Attachments.attach(model, key, "text/plain", "direct.txt", data.length, directly = true)
      tx.commit()
    } finally {
      uow.end()
    }
    val url = postBinary(data, "content.txt")
    val resp = delete(url)
    assertTrue(resp.map(_.code).exists(c => c >= 200 && c < 300), resp.toString)
    assertTrue(attachedKeys(containerUri).contains(key))
  }

  /**
   * Files attached to an imported model can only be accessed through that model, since their proofs are bound to it.
   * `accessibleThrough` finds it, e.g. for the download URLs of the `Files` snippet.
   */
  @Test
  def filesOfImportedModelsAreAccessibleThroughThem(): Unit = {
    val importing = URIs.createURI("urn:test:importing")
    val imported = URIs.createURI("urn:test:imported")
    val ownKey = Globals.fileStore.vend.store("in the importing model".getBytes(StandardCharsets.UTF_8))
    val importedKey = Globals.fileStore.vend.store("in the imported model".getBytes(StandardCharsets.UTF_8))
    val unattachedKey = Globals.fileStore.vend.store("attached nowhere".getBytes(StandardCharsets.UTF_8))
    def blob(key: String) = URIs.createURI("blobs:" + key)
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      def attachTo(model: IModel, key: String): Unit = {
        val tx = model.getManager.getTransaction
        tx.begin()
        Attachments.attach(model, key, "text/plain", key, 1, directly = true)
        tx.commit()
      }
      val b = modelSet.createModel(imported)
      b.setLoaded(true)
      attachTo(b, importedKey)
      val a = modelSet.createModel(importing)
      a.setLoaded(true)
      a.addImport(imported, "imported")
      attachTo(a, ownKey)

      assertFalse(Attachments.isAttached(a, blob(importedKey)))
      assertEquals(Some(imported), Attachments.accessibleThrough(a, blob(importedKey)).map(_.getURI))
      assertEquals(Some(importing), Attachments.accessibleThrough(a, blob(ownKey)).map(_.getURI))
      assertEquals(None, Attachments.accessibleThrough(a, blob(unattachedKey)))
      // imports don't work the other way round
      assertEquals(None, Attachments.accessibleThrough(b, blob(ownKey)))
    } finally {
      uow.end()
    }
  }

  /** Removing a file attached to the model itself keeps it while a resource refers to it as its content. */
  @Test
  def detachingKeepsContentOfResource(): Unit = {
    val data = "content and attached directly"
    val key = Globals.fileStore.vend.store(data.getBytes(StandardCharsets.UTF_8))
    val url = postBinary(data, "content.txt")
    def inModel(f: IModel => Unit): Unit = {
      val uow = modelSet.getUnitOfWork
      uow.begin()
      try {
        val model = modelSet.getModel(containerUri, false)
        val tx = model.getManager.getTransaction
        tx.begin()
        f(model)
        tx.commit()
      } finally {
        uow.end()
      }
    }
    inModel(Attachments.attach(_, key, "text/plain", "direct.txt", data.length, directly = true))
    inModel(Attachments.detach(_, key))
    assertTrue(attachedKeys(containerUri).contains(key))
    assertEquals(data, body(get(url)))
    // the record is removed together with the last reference
    delete(url)
    assertFalse(attachedKeys(containerUri).contains(key))
  }

  @Test
  def slugIsDecodedForTitleAndUri(): Unit = {
    val resp = send("POST", "http://foo.com/rdf/", "slug content", Map("Slug" -> List("Bericht%20%C3%BCber%20Q3.pdf")))
    assertEquals(201, resp.map(_.code).getOrElse(-1), resp.toString)
    val location = header(resp, "Location").head
    // the URI keeps the ASCII letters of the name
    assertTrue(location.matches(".*/Bericht-uber-Q3\\.pdf-[0-9a-f]{8}"), location)
    val download = get(location.replace(containerUri.toString, "http://foo.com/rdf/"))
    assertEquals("slug content", body(download))
    // the download keeps the original name
    val disposition = header(download, "Content-Disposition").mkString
    assertTrue(disposition.startsWith("attachment;"), disposition)
    assertTrue(disposition.contains("filename*=UTF-8''Bericht%20%C3%BCber%20Q3.pdf"), disposition)
    assertEquals(List("application/octet-stream"), header(download, "Content-Type"))
    assertEquals(List("nosniff"), header(download, "X-Content-Type-Options"))
    assertTrue(header(download, "Content-Security-Policy").exists(_.startsWith("sandbox")))
  }

  @Test
  def safeMediaTypesAreShownInline(): Unit = {
    val resp = send("POST", "http://foo.com/rdf/", "not really a png", Map("Slug" -> List("image.png")), ct = "image/png")
    assertEquals(201, resp.map(_.code).getOrElse(-1), resp.toString)
    val download = get(header(resp, "Location").head.replace(containerUri.toString, "http://foo.com/rdf/"))
    assertEquals(List("image/png"), header(download, "Content-Type"))
    assertEquals(List("""inline; filename="image.png"; filename*=UTF-8''image.png"""), header(download, "Content-Disposition"))
  }

  @Test
  def slugWithoutSpecialCharactersIsKept(): Unit = {
    val resp = send("POST", "http://foo.com/rdf/", "plain slug", Map("Slug" -> List("plain_name-1.txt")))
    assertTrue(header(resp, "Location").head.matches(".*/plain_name-1\\.txt-[0-9a-f]{8}"), header(resp, "Location").toString)
  }

  /** A new instance of the endpoint, like after a restart of the server. */
  def restartedLdp(): LDPHelper = new LDPHelper {
    register("rdf", containerUri, null)
  }

  @Test
  def postAfterRestartDoesntReuseUris(): Unit = {
    val before = send("POST", "http://foo.com/rdf/", "before restart", Map("Slug" -> List("restart.txt")),
      helper = restartedLdp())
    assertEquals(201, before.map(_.code).getOrElse(-1), before.toString)
    val first = header(before, "Location").head

    val after = send("POST", "http://foo.com/rdf/", "after restart", Map("Slug" -> List("restart.txt")),
      helper = restartedLdp())
    assertEquals(201, after.map(_.code).getOrElse(-1), after.toString)
    val second = header(after, "Location").head

    assertNotEquals(first, second, "a new resource got the URI of an existing one")
    assertEquals("before restart", body(get(first.replace(containerUri.toString, "http://foo.com/rdf/"))))
  }

  @Test
  def putCreatesBinaryResourceUnderRequestedUri(): Unit = {
    val resp = send("PUT", "http://foo.com/rdf/exact-name.bin", "put content")
    assertEquals(201, resp.map(_.code).getOrElse(-1), resp.toString)
    assertEquals(List(containerUri.appendLocalPart("exact-name.bin").toString), header(resp, "Location"))
    val download = get("http://foo.com/rdf/exact-name.bin")
    assertEquals("put content", body(download))
    assertTrue(header(download, "Content-Disposition").exists(_.contains("exact-name.bin")),
      header(download, "Content-Disposition").toString)
  }
}
