package net.enilink.platform.ldp

import com.google.inject.Guice
import net.enilink.komma.core.{KommaModule, Statement, URI, URIs}
import net.enilink.komma.model.*
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, CurrentReq, InMemoryResponse, Req}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}

import java.nio.charset.StandardCharsets
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

/**
 * Companion object of unit tests for endpoints registered via [[LDPHelper.register]]
 */
object LDPHelperTest {
  var modelSet: IModelSet = uninitialized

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
}
