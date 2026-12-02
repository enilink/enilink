package net.enilink.platform.ldp

import com.google.inject.Guice
import net.enilink.komma.core.{IUnitOfWork, KommaModule, Literal, Statement, URI, URIs}
import net.enilink.komma.model.*
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.xmlschema.XMLSCHEMA
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, CurrentReq, InMemoryResponse, LiftResponse, OutputStreamResponse, Req}
import net.liftweb.util.Helpers.urlEncode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}
import org.mockito.ArgumentMatchers.{any as mAny, eq as mEq}
import org.mockito.Mockito

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import jakarta.servlet.http.HttpServletRequest
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

/**
 * Companion object of unit tests for the generic /ldp endpoint
 */
object GenericLdpServiceTest {
  var modelSet: IModelSet = uninitialized

  val modelUri: URI = URIs.createURI("http://example.org/models/ldp-test")
  val s1: URI = URIs.createURI("urn:s1")
  val s2: URI = URIs.createURI("urn:s2")
  val p: URI = URIs.createURI("urn:p")
  val q: URI = URIs.createURI("urn:q")
  val n: URI = URIs.createURI("urn:n")

  @BeforeAll
  def setup(): Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    val factory: IModelSetFactory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])
    modelSet = factory.createModelSet(MODELS.NAMESPACE_URI.appendFragment("MemoryModelSet"))
    Globals.contextModelSet.default.set(Full(modelSet))

    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      val model = modelSet.createModel(modelUri)
      model.setLoaded(true)
      val manager = model.getManager
      val bnode = manager.create()
      manager.add(List(
        new Statement(s1, p, "value"),
        new Statement(s1, n, new Literal("42", XMLSCHEMA.TYPE_INTEGER)),
        new Statement(s1, q, bnode),
        new Statement(bnode, p, "nested"),
        new Statement(s2, p, s1)
      ).asJava)
    } finally {
      uow.end()
    }
  }

  @AfterAll
  def tearDown(): Unit = {
    modelSet.dispose()
    modelSet = null
  }
}

/**
 * Unit tests for the generic read-only /ldp endpoint
 */
class GenericLdpServiceTest {
  import GenericLdpServiceTest.*

  val baseUrl = "http://foo.com/ldp/"
  val primaryTopic = "<http://xmlns.com/foaf/0.1/primaryTopic>"

  def describesLink(topic: URI) = s"""<$topic>; rel="describes""""

  def assertNoSameAs(body: String): Unit =
    assertFalse(body.contains("sameAs") || body.contains("http://www.w3.org/2002/07/owl#"), body)

  def toReq(httpRequest: HttpServletRequest): Req =
    Req(new HTTPRequestServlet(httpRequest, null), Nil, System.nanoTime)

  def call(httpRequest: HttpServletRequest): Box[BasicResponse] = {
    val req = toReq(httpRequest)
    val uow = Globals.contextModelSet.vend.map(_.getUnitOfWork)
    try {
      uow.foreach(_.begin())
      CurrentReq.doWith(req) {
        GenericLdpService(req)().map(_.toResponse)
      }
    } finally {
      uow.foreach(_.end())
    }
  }

  def get(params: List[(String, String)] = Nil, accept: String = "text/turtle",
          extraHeaders: Map[String, List[String]] = Map.empty): Box[BasicResponse] =
    call(new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = params
      headers = Map("Accept" -> List(accept)) ++ extraHeaders
    })

  def ldpUrl(params: (String, String)*): String =
    baseUrl + params.map { case (k, v) => s"$k=${urlEncode(v)}" }.mkString("?", "&", "")

  def header(resp: Box[BasicResponse], name: String): List[String] =
    resp.toList.flatMap(_.headers).collect { case (k, v) if k.equalsIgnoreCase(name) => v }

  /** Exactly one Content-Type header with the given media type. */
  def assertContentType(resp: Box[BasicResponse], mediaType: String): Unit = {
    val contentTypes = header(resp, "Content-Type")
    assertEquals(1, contentTypes.size, contentTypes.toString)
    assertTrue(contentTypes.head.startsWith(mediaType), contentTypes.toString)
  }

  /** Each type link is sent only once. */
  def assertDistinctTypeLinks(resp: Box[BasicResponse]): Unit = {
    val typeLinks = header(resp, "Link").flatMap(_.split(",\\s*")).filter(_.contains("rel=type"))
    assertTrue(typeLinks.nonEmpty)
    assertEquals(typeLinks.distinct, typeLinks)
  }

  def assertReadOnlyAllow(resp: Box[BasicResponse]): Unit = {
    assertEquals(List("OPTIONS, HEAD, GET"), header(resp, "Allow"))
    assertTrue(header(resp, "Accept-Post").isEmpty)
    assertTrue(header(resp, "Accept-Patch").isEmpty)
  }

  @Test
  def rootContainerListsModels(): Unit = {
    val resp = get()
    val body = resp.map(responseToString).getOrElse("")
    assertEquals(200, resp.map(_.code).getOrElse(-1), body)
    assertTrue(body.contains("ldp:BasicContainer"), body)
    assertTrue(body.contains("ldp:contains"), body)
    assertTrue(body.contains(ldpUrl("model" -> modelUri.toString)), body)
    assertTrue(header(resp, "Link").exists(_.contains(LDP.TYPE_BASICCONTAINER.toString)))
    assertContentType(resp, "text/turtle")
    assertDistinctTypeLinks(resp)
    // members are documents about the models
    assertTrue(body.contains(primaryTopic), body)
    assertTrue(body.contains(s"<$modelUri>"), body)
    assertNoSameAs(body)
    // the root container itself doesn't describe anything
    assertFalse(header(resp, "Link").exists(_.contains("rel=\"describes\"")))
    assertReadOnlyAllow(resp)
  }

  @Test
  def modelContainerListsIriSubjects(): Unit = {
    val resp = get(List("model" -> modelUri.toString))
    val body = resp.map(responseToString).getOrElse("")
    assertEquals(200, resp.map(_.code).getOrElse(-1), body)
    assertTrue(body.contains("ldp:BasicContainer"), body)
    for (s <- List(s1, s2)) {
      assertTrue(body.contains(ldpUrl("model" -> modelUri.toString, "resource" -> s.toString)), body)
    }
    // blank nodes are not addressable and must not be listed as members
    assertEquals(2, "resource=[^>]*".r.findAllIn(body).toSet.size, body)
    // the container and its members are linked to what they describe
    assertTrue(body.contains(primaryTopic), body)
    for (s <- List(modelUri, s1, s2)) assertTrue(body.contains(s"<$s>"), body)
    assertNoSameAs(body)
    assertTrue(header(resp, "Link").exists(_.contains(describesLink(modelUri))), header(resp, "Link").toString)
    // type links are kept in the same header
    assertTrue(header(resp, "Link").exists(_.contains(LDP.TYPE_BASICCONTAINER.toString)))
  }

  @Test
  def preferMinimalContainerOmitsContainment(): Unit = {
    val resp = get(List("model" -> modelUri.toString),
      extraHeaders = Map("Prefer" -> List(s"""return=representation; omit="${LDP.PREFERENCE_CONTAINMENT}"""")))
    val body = resp.map(responseToString).getOrElse("")
    assertEquals(200, resp.map(_.code).getOrElse(-1), body)
    assertTrue(body.contains("ldp:BasicContainer"), body)
    assertFalse(body.contains("ldp:contains"), body)
  }

  @Test
  def resourceIncludesBlankNodeClosure(): Unit = {
    val resp = get(List("model" -> modelUri.toString, "resource" -> s1.toString))
    val body = resp.map(responseToString).getOrElse("")
    assertEquals(200, resp.map(_.code).getOrElse(-1), body)
    assertTrue(body.contains("\"value\""), body)
    assertTrue(body.contains("42"), body)
    assertTrue(body.contains("\"nested\""), body)
    // triples of other resources are not included
    assertFalse(body.contains("<urn:s2>"), body)
    assertTrue(header(resp, "Link").exists(_.contains(LDP.TYPE_RDFSOURCE.toString)))
    assertTrue(header(resp, "Link").exists(_.contains(describesLink(s1))), header(resp, "Link").toString)
    assertContentType(resp, "text/turtle")
    assertDistinctTypeLinks(resp)
    assertTrue(header(resp, "ETag").nonEmpty)
    // the LDP resource is a document whose primary topic is the original resource
    val self = ldpUrl("model" -> modelUri.toString, "resource" -> s1.toString)
    assertTrue(body.contains(s"<$self>"), body)
    assertTrue(body.contains("ldp:RDFSource"), body)
    assertTrue(body.contains(primaryTopic), body)
    assertNoSameAs(body)
  }

  @Test
  def resourceAsJsonLd(): Unit = {
    val resp = get(List("model" -> modelUri.toString, "resource" -> s1.toString), accept = "application/ld+json")
    val body = resp.map(responseToString).getOrElse("")
    assertEquals(200, resp.map(_.code).getOrElse(-1), body)
    assertTrue(body.matches("(?s).*\"@id\"\\s*:\\s*\"urn:s1\".*"), body)
    assertContentType(resp, "application/ld+json")
  }

  @Test
  def headRequest(): Unit = {
    val resp = call(new MockHttpServletRequest(baseUrl) {
      method = "HEAD"
      parameters = List("model" -> modelUri.toString)
    })
    assertEquals(200, resp.map(_.code).getOrElse(-1))
    assertReadOnlyAllow(resp)
  }

  @Test
  def optionsRequest(): Unit = {
    val resp = call(new MockHttpServletRequest(baseUrl) {
      method = "OPTIONS"
    })
    assertEquals(200, resp.map(_.code).getOrElse(-1))
    assertReadOnlyAllow(resp)
  }

  @Test
  def writeRequestsAreRejected(): Unit = {
    for (m <- List("POST", "PUT", "PATCH", "DELETE")) {
      val resp = call(new MockHttpServletRequest(baseUrl) {
        method = m
        parameters = List("model" -> modelUri.toString)
        body_=("<urn:x> <urn:p> <urn:o> .", "text/turtle")
      })
      assertEquals(405, resp.map(_.code).getOrElse(-1), m)
      assertContentType(resp, "text/plain")
      assertReadOnlyAllow(resp)
    }
  }

  @Test
  def unknownModelOrResource(): Unit = {
    assertEquals(404, get(List("model" -> "http://example.org/models/unknown")).map(_.code).getOrElse(-1))
    assertEquals(404, get(List("model" -> modelUri.toString, "resource" -> "urn:unknown")).map(_.code).getOrElse(-1))
  }

  @Test
  def invalidParameters(): Unit = {
    assertEquals(400, get(List("model" -> "relative/iri")).map(_.code).getOrElse(-1))
    assertEquals(400, get(List("resource" -> s1.toString)).map(_.code).getOrElse(-1))
  }

  @Test
  def unreadableModelsAreHidden(): Unit = {
    val forbiddenUri = MODELS.NAMESPACE_URI.appendFragment("forbidden-model")
    val contextModelSet = Mockito.mock(classOf[IModelSet])
    val secureModelSet = Mockito.mock(classOf[ISecureModelSet])
    val model = Mockito.mock(classOf[IModel])

    Mockito.when(contextModelSet.getModel(mEq(forbiddenUri), mEq(false))).thenReturn(model)
    Mockito.when(contextModelSet.getModels).thenReturn(java.util.Set.of(model))
    Mockito.when(contextModelSet.getUnitOfWork).thenReturn(Mockito.mock(classOf[IUnitOfWork]))
    Mockito.when(model.getURI).thenReturn(forbiddenUri)
    Mockito.when(model.getModelSet).thenReturn(secureModelSet)
    Mockito.when(secureModelSet.isReadableBy(mAny(), mAny())).thenReturn(false)

    Globals.contextModelSet.default.set(Full(contextModelSet))
    try {
      val root = get()
      val body = root.map(responseToString).getOrElse("")
      assertEquals(200, root.map(_.code).getOrElse(-1), body)
      assertFalse(body.contains(urlEncode(forbiddenUri.toString)), body)

      assertEquals(404, get(List("model" -> forbiddenUri.toString)).map(_.code).getOrElse(-1))
      assertEquals(404, get(List("model" -> forbiddenUri.toString, "resource" -> s1.toString)).map(_.code).getOrElse(-1))
      Mockito.verify(model, Mockito.never()).getManager
    } finally {
      Globals.contextModelSet.default.set(Full(modelSet))
    }
  }

  def responseToString(resp: BasicResponse): String = resp match {
    case InMemoryResponse(data, _, _, _) => new String(data, StandardCharsets.UTF_8)
    case r: OutputStreamResponse =>
      val out = new ByteArrayOutputStream()
      r.out(out)
      out.toString(StandardCharsets.UTF_8)
    case _ => fail("Unexpected response type"); ""
  }
}

class MockHttpServletRequest(url: String) extends net.liftweb.mocks.MockHttpServletRequest(url) {
  import jakarta.servlet.{ReadListener, ServletInputStream}
  import java.io.{ByteArrayInputStream, InputStream}

  class MockServletInputStream(is: InputStream) extends ServletInputStream {
    def read(): Int = is.read()

    override def available(): Int = is.available()

    def isFinished: Boolean = is.available() == 0

    def isReady: Boolean = !isFinished

    def setReadListener(l: ReadListener): Unit = ()
  }

  override def getInputStream(): ServletInputStream = new MockServletInputStream(new ByteArrayInputStream(body))
}
