package net.enilink.platform.web.rest

import com.google.inject.Guice
import net.enilink.komma.core.{BlankNode, IGraph, KommaModule, LinkedHashGraph, Statement, URI, URIs}
import net.enilink.komma.model.{IModelSet, IModelSetFactory, MODELS, ModelPlugin, ModelSetModule}
import net.enilink.platform.core.security.{ISecureEntity, SecureEntitySupport, SecureModelSetSupport, SecurityUtil}
import net.enilink.platform.lift.util.Globals
import net.enilink.platform.security.auth.AuthModule
import net.enilink.vocab.acl.WEBACL
import net.enilink.vocab.foaf.FOAF
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.Full
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, CurrentReq, InMemoryResponse, Req}
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.rio.{RDFFormat, Rio}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterEach, BeforeEach, Test}

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

/**
 * Tests for the list of models at GET /models.
 */
class ModelsListRestTest {
  val alice: URI = SecurityUtil.usernameToUri("alice")
  val bob: URI = SecurityUtil.usernameToUri("bob")
  val carl: URI = SecurityUtil.usernameToUri("carl")
  val anonymous: URI = Globals.UNKNOWN_USER.getURI

  val baseUrl = "http://foo.com/models"
  val privateModel: URI = URIs.createURI("http://example.org/a-private")
  val sharedModel: URI = URIs.createURI("http://example.org/b-shared")
  val publicModel: URI = URIs.createURI("http://example.org/c-public")

  val LDP = "http://www.w3.org/ns/ldp#"
  val vf: SimpleValueFactory = SimpleValueFactory.getInstance

  var modelSet: IModelSet = uninitialized

  @BeforeEach
  def setup(): Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    module.includeModule(new AuthModule())
    module.addBehaviour(classOf[SecureModelSetSupport])
    module.addConcept(classOf[ISecureEntity])
    module.addBehaviour(classOf[SecureEntitySupport])
    val factory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])

    val config: IGraph = new LinkedHashGraph
    val msUri = URIs.createURI("test:secureModelSet")
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET)
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"))
    config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false)
    modelSet = factory.createModelSet(msUri, config)

    List(publicModel, sharedModel, privateModel).foreach(modelSet.createModel(_).setLoaded(true))
    val em = modelSet.getMetaDataManager
    // like ModelSetManager, required for public access by acl:agentClass foaf:Agent
    em.add(new Statement(SecurityUtil.UNKNOWN_USER, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT))
    // registered users are agents, too
    List(alice, bob, carl).foreach(u => em.add(new Statement(u, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT)))
    List(privateModel, sharedModel, publicModel).foreach(m => em.add(new Statement(m, WEBACL.PROPERTY_OWNER, alice)))
    // carl may read the shared model
    val carlAuth = new BlankNode
    em.add(java.util.List.of(new Statement(carlAuth, WEBACL.PROPERTY_ACCESSTO, sharedModel),
      new Statement(carlAuth, WEBACL.PROPERTY_AGENT, carl),
      new Statement(carlAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)))
    // everybody may read the public model
    val publicAuth = new BlankNode
    em.add(java.util.List.of(new Statement(publicAuth, WEBACL.PROPERTY_ACCESSTO, publicModel),
      new Statement(publicAuth, WEBACL.PROPERTY_AGENTCLASS, FOAF.TYPE_AGENT),
      new Statement(publicAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)))
  }

  @AfterEach
  def tearDown(): Unit = {
    modelSet.getUnitOfWork.end()
    modelSet.dispose()
  }

  def toReq(url: String, accept: Option[String]): Req = {
    val httpReq = new MockHttpServletRequest(url) {
      method = "GET"
      headers = accept.map(a => Map("Accept" -> List(a))).getOrElse(Map.empty)
    }
    Req(new HTTPRequestServlet(httpReq, null), Nil, System.nanoTime)
  }

  def withContext[T](user: URI)(f: => T): T =
    Globals.contextModelSet.doWith(Full(modelSet)) {
      Globals.contextUser.doWith(user)(f)
    }

  def request(user: URI, url: String = baseUrl, accept: Option[String] = Some("text/turtle")): BasicResponse = {
    val req = toReq(url, accept)
    withContext(user) {
      MockModelsRest(req)().map(_.toResponse).openOrThrowException("No response")
    }
  }

  /** Tests if the REST service handles the request at all, else it is left to the sitemap (models.html). */
  def handled(url: String, accept: String): Boolean = {
    val req = toReq(url, Some(accept))
    withContext(alice)(CurrentReq.doWith(req)(MockModelsRest.isDefinedAt(req)))
  }

  def bodyOf(response: BasicResponse): String = response match {
    case r: InMemoryResponse => new String(r.data, StandardCharsets.UTF_8)
    case other => fail(s"Unexpected response $other")
  }

  def header(response: BasicResponse, name: String): Option[String] =
    response.headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }

  def parse(response: BasicResponse, format: RDFFormat = RDFFormat.TURTLE): Model = {
    assertEquals(200, response.code, bodyOf(response))
    Rio.parse(new ByteArrayInputStream(bodyOf(response).getBytes(StandardCharsets.UTF_8)), baseUrl, format)
  }

  def iri(uri: URI) = vf.createIRI(uri.toString)

  /** The models of the container in the response. */
  def contained(model: Model, container: String = baseUrl): List[URI] =
    model.filter(vf.createIRI(container), vf.createIRI(LDP + "contains"), null).objects.asScala
      .map(v => URIs.createURI(v.stringValue)).toList.sortBy(_.toString)

  @Test
  def ownerSeesAllModels(): Unit = {
    val response = request(alice)
    assertTrue(header(response, "Content-Type").exists(_.startsWith("text/turtle")))
    val model = parse(response)
    assertTrue(model.contains(vf.createIRI(baseUrl), RDF4J_TYPE, vf.createIRI(LDP + "BasicContainer")))
    assertTrue(model.contains(iri(privateModel), RDF4J_TYPE, iri(MODELS.TYPE_MODEL)))
    assertEquals(List(privateModel, sharedModel, publicModel), contained(model))
    assertTrue(bodyOf(response).contains("ldp:contains"), bodyOf(response))
  }

  val RDF4J_TYPE = vf.createIRI(RDF.PROPERTY_TYPE.toString)

  @Test
  def otherUsersDontSeePrivateModels(): Unit = {
    assertEquals(List(sharedModel, publicModel), contained(parse(request(carl))))
    val bobsModel = parse(request(bob))
    assertEquals(List(publicModel), contained(bobsModel))
    // unreadable models don't appear at all
    assertFalse(bodyOf(request(bob)).contains(privateModel.toString))
  }

  @Test
  def anonymousSeesPublicModels(): Unit = {
    assertEquals(List(publicModel), contained(parse(request(anonymous))))
  }

  @Test
  def indexAndVocabPaths(): Unit = {
    assertEquals(List(privateModel, sharedModel, publicModel),
      contained(parse(request(alice, baseUrl + "/index")), baseUrl + "/index"))
    assertEquals(List(publicModel),
      contained(parse(request(bob, "http://foo.com/vocab")), "http://foo.com/vocab"))
  }

  @Test
  def htmlIsLeftToThePage(): Unit = {
    assertFalse(handled(baseUrl, "text/html,application/xhtml+xml,*/*;q=0.8"))
    assertFalse(handled(baseUrl + "/index", "text/html"))
    assertTrue(handled(baseUrl, "text/turtle"))
    // the type parameter takes precedence over the Accept header
    assertTrue(handled(baseUrl + "?type=text/turtle", "text/html"))
  }

  @Test
  def contentNegotiation(): Unit = {
    // Turtle by default
    assertTrue(header(request(alice, accept = None), "Content-Type").exists(_.startsWith("text/turtle")))
    assertTrue(header(request(alice, accept = Some("*/*")), "Content-Type").exists(_.startsWith("text/turtle")))

    val jsonLd = request(carl, accept = Some("application/ld+json"))
    assertTrue(header(jsonLd, "Content-Type").exists(_.startsWith("application/ld+json")))
    assertEquals(List(sharedModel, publicModel), contained(parse(jsonLd, RDFFormat.JSONLD)))

    val byType = request(carl, baseUrl + "?type=application/ld%2Bjson", accept = Some("text/html"))
    assertTrue(header(byType, "Content-Type").exists(_.startsWith("application/ld+json")))

    assertEquals(415, request(alice, accept = Some("application/x-unknown")).code)
  }

  @Test
  def accessModes(): Unit = {
    val mode = vf.createIRI(WEBACL.PROPERTY_MODE.toString)
    def modes(model: Model, m: URI) = model.filter(iri(m), mode, null).objects.asScala.map(_.stringValue).toSet

    assertTrue(parse(request(carl)).filter(null, mode, null).isEmpty)

    val carlModes = parse(request(carl, baseUrl + "?modes"))
    assertEquals(Set(WEBACL.MODE_READ.toString), modes(carlModes, sharedModel))
    assertEquals(Set(WEBACL.MODE_READ.toString), modes(carlModes, publicModel))

    val aliceModes = parse(request(alice, baseUrl + "?modes"))
    assertEquals(Set(WEBACL.MODE_READ, WEBACL.MODE_WRITE, WEBACL.MODE_APPEND, WEBACL.MODE_CONTROL).map(_.toString),
      modes(aliceModes, privateModel))
  }

  @Test
  def paging(): Unit = {
    val first = request(alice, baseUrl + "?limit=2")
    assertEquals(List(privateModel, sharedModel), contained(parse(first)))
    val next = header(first, "Link").toList.flatMap(_.split(", ")).find(_.endsWith("rel=\"next\""))
    assertEquals(Some(s"""<$baseUrl?limit=2&offset=2>; rel="next""""), next)

    val last = request(alice, baseUrl + "?limit=2&offset=2")
    assertEquals(List(publicModel), contained(parse(last)))
    assertFalse(header(last, "Link").exists(_.contains("rel=\"next\"")), header(last, "Link").toString)
    assertTrue(header(last, "Link").exists(_.contains(s"<${LDP}BasicContainer>; rel=\"type\"")))

    assertEquals(List(sharedModel, publicModel), contained(parse(request(alice, baseUrl + "?offset=1"))))
    assertEquals(Nil, contained(parse(request(alice, baseUrl + "?offset=10"))))

    assertEquals(400, request(alice, baseUrl + "?limit=-1").code)
    assertEquals(400, request(alice, baseUrl + "?offset=abc").code)
  }

  @Test
  def search(): Unit = {
    assertEquals(List(sharedModel), contained(parse(request(alice, baseUrl + "?q=SHARED"))))
    assertEquals(List(publicModel), contained(parse(request(carl, baseUrl + "?q=c-"))))
    // bob can't find the private model
    assertEquals(Nil, contained(parse(request(bob, baseUrl + "?q=private"))))
    assertEquals(List(privateModel, sharedModel, publicModel), contained(parse(request(alice, baseUrl + "?q=example.org"))))
  }
}
