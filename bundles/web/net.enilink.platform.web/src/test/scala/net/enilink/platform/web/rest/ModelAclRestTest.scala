package net.enilink.platform.web.rest

import com.google.inject.Guice
import net.enilink.komma.core.{BlankNode, IGraph, KommaModule, LinkedHashGraph, Statement, URI, URIs}
import net.enilink.komma.model.{IModelSet, IModelSetFactory, MODELS, ModelPlugin, ModelSetModule}
import net.enilink.platform.core.security.{ISecureEntity, ISecureModelSet, SecureEntitySupport, SecureModelSetSupport, SecurityUtil}
import net.enilink.platform.lift.util.Globals
import net.enilink.platform.security.auth.AuthModule
import net.enilink.vocab.acl.WEBACL
import net.enilink.vocab.foaf.FOAF
import net.enilink.vocab.rdf.RDF
import net.liftweb.common.Full
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, InMemoryResponse, OutputStreamResponse, Req}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterEach, BeforeEach, Test}

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import scala.compiletime.uninitialized

/**
 * Tests for the ACL resources of models.
 */
class ModelAclRestTest {
  val alice: URI = SecurityUtil.usernameToUri("alice")
  val bob: URI = SecurityUtil.usernameToUri("bob")
  val carl: URI = SecurityUtil.usernameToUri("carl")

  val baseUrl = "http://foo.com/models"
  val modelUri: URI = URIs.createURI(baseUrl + "/acl-test")
  val modelUrl: String = baseUrl + "?model=" + java.net.URLEncoder.encode(modelUri.toString, "UTF-8")
  val aclUrl: String = modelUrl + "&acl"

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

    modelSet.createModel(modelUri).setLoaded(true)
    val em = modelSet.getMetaDataManager
    // like ModelSetManager, required for public access by acl:agentClass foaf:Agent
    em.add(new Statement(SecurityUtil.UNKNOWN_USER, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT))
    em.add(new Statement(modelUri, WEBACL.PROPERTY_OWNER, alice))
    // carl may read the model
    val auth = new BlankNode
    em.add(java.util.List.of(new Statement(auth, WEBACL.PROPERTY_ACCESSTO, modelUri),
      new Statement(auth, WEBACL.PROPERTY_AGENT, carl),
      new Statement(auth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)))
    // the unit of work stays active for direct checks of the model set
  }

  @AfterEach
  def tearDown(): Unit = {
    modelSet.getUnitOfWork.end()
    modelSet.dispose()
  }

  def request(user: URI, httpMethod: String, url: String = aclUrl,
              accept: String = "text/turtle", content: Option[(String, String)] = None): BasicResponse = {
    val httpReq = new MockHttpServletRequest(url) {
      method = httpMethod
      headers = Map("Accept" -> List(accept))
      content.foreach { case (data, contentType) => body_=(data, contentType) }
    }
    val req = Req(new HTTPRequestServlet(httpReq, null), Nil, System.nanoTime)
    Globals.contextModelSet.doWith(Full(modelSet)) {
      Globals.contextUser.doWith(user) {
        MockModelsRest(req)().map(_.toResponse).openOrThrowException("No response")
      }
    }
  }

  def bodyOf(response: BasicResponse): String = response match {
    case r: InMemoryResponse => new String(r.data, StandardCharsets.UTF_8)
    case r: OutputStreamResponse =>
      val out = new ByteArrayOutputStream
      r.out(out)
      out.toString(StandardCharsets.UTF_8)
    case other => fail(s"Unexpected response $other")
  }

  def header(response: BasicResponse, name: String): Option[String] =
    response.headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }

  def secure: ISecureModelSet = modelSet.asInstanceOf[ISecureModelSet]

  def turtle(s: String): Option[(String, String)] = Some((
    s"""@prefix acl: <${WEBACL.NAMESPACE}> .
       |$s""".stripMargin, "text/turtle"))

  @Test
  def ownerReadsAcl(): Unit = {
    val response = request(alice, "GET")
    assertEquals(200, response.code)
    assertTrue(header(response, "Content-Type").exists(_.startsWith("text/turtle")))
    val body = bodyOf(response)
    assertTrue(body.contains("acl:owner"), body)
    assertTrue(body.contains("enilink:user:carl"), body)
    assertTrue(body.contains("acl:Read"), body)
    assertEquals(Some(s"""<$aclUrl>; rel="acl""""), header(response, "Link"))
  }

  @Test
  def aclRequiresAbsoluteModelIri(): Unit = {
    val response = request(alice, "GET", accept = "application/ld+json")
    assertEquals(200, response.code)
    assertTrue(bodyOf(response).contains("enilink:user:carl"))
    // models can't be addressed by paths or relative IRIs
    assertEquals(404, request(alice, "GET", baseUrl + "/acl-test?acl").code)
    assertEquals(400, request(alice, "GET", baseUrl + "?model=acl-test&acl").code)
    assertEquals(400, request(alice, "PUT", baseUrl + "?acl", content = turtle("")).code)
  }

  @Test
  def accessToAclRequiresControl(): Unit = {
    // carl may read the model but not its ACL
    assertEquals(403, request(carl, "GET").code)
    assertEquals(403, request(carl, "PUT", content = turtle(s"[] acl:accessTo <> ; acl:agent <$carl> ; acl:mode acl:Control .")).code)
    assertEquals(403, request(carl, "DELETE").code)
    // bob can't read the model, so it looks missing
    assertEquals(404, request(bob, "GET").code)
    // anonymous users are asked to log in
    assertEquals(401, request(Globals.UNKNOWN_USER.getURI, "GET").code)
    assertEquals(404, request(alice, "GET", baseUrl + "?model=" + java.net.URLEncoder.encode("http://foo.com/models/missing", "UTF-8") + "&acl").code)
  }

  @Test
  def modelResponsesAnnounceAcl(): Unit = {
    val response = request(carl, "GET", modelUrl)
    assertEquals(200, response.code)
    assertEquals(Some(s"""<$aclUrl>; rel="acl""""), header(response, "Link"))
    assertEquals(Some("""user="read", public="""""), header(response, "WAC-Allow"))
    assertEquals(Some("""user="read write append control", public="""""),
      header(request(alice, "GET", modelUrl), "WAC-Allow"))
  }

  @Test
  def putReplacesAuthorizations(): Unit = {
    val put = request(alice, "PUT", content = turtle(
      s"""<#public> acl:accessTo <> ; acl:agentClass <http://xmlns.com/foaf/0.1/Agent> ; acl:mode acl:Read .
         |<#bob> a acl:Authorization ; acl:accessTo <> ; acl:agent <$bob> ; acl:mode acl:Write, acl:Control .""".stripMargin))
    assertEquals(200, put.code, bodyOf(put))

    assertEquals(WEBACL.MODE_CONTROL, secure.writeModeFor(modelUri, bob))
    assertNull(secure.writeModeFor(modelUri, carl))
    assertTrue(secure.isReadableBy(modelUri, SecurityUtil.UNKNOWN_USER))
    // bob may now read the ACL
    assertEquals(200, request(bob, "GET").code)
  }

  @Test
  def invalidAclIsRejected(): Unit = {
    val otherModel = request(alice, "PUT", content = turtle(
      s"[] acl:accessTo <http://foo.com/models/other> ; acl:agent <$bob> ; acl:mode acl:Read ."))
    assertEquals(400, otherModel.code)
    assertEquals(400, request(alice, "PUT", content = turtle("this is not turtle")).code)
    assertEquals(415, request(alice, "PUT", content = Some(("x", "application/x-unknown"))).code)
    // nothing has changed
    assertTrue(secure.isReadableBy(modelUri, carl))
  }

  @Test
  def ownerChanges(): Unit = {
    // grant control to bob
    assertEquals(200, request(alice, "PUT", content = turtle(
      s"[] acl:accessTo <> ; acl:agent <$bob> ; acl:mode acl:Control .")).code)
    // bob can't take ownership
    assertEquals(403, request(bob, "PUT", content = turtle(s"<> acl:owner <$bob> .")).code)
    // bob can't remove his own control access
    assertEquals(409, request(bob, "DELETE").code)
    // alice can transfer ownership
    assertEquals(200, request(alice, "PUT", content = turtle(s"<> acl:owner <$carl> .")).code)
    assertEquals(WEBACL.MODE_CONTROL, secure.writeModeFor(modelUri, carl))
    assertNull(secure.writeModeFor(modelUri, alice))
  }

  @Test
  def deleteKeepsOwner(): Unit = {
    assertEquals(200, request(alice, "DELETE").code)
    assertFalse(secure.isReadableBy(modelUri, carl))
    assertEquals(WEBACL.MODE_CONTROL, secure.writeModeFor(modelUri, alice))
  }

  @Test
  def postIsNotAllowed(): Unit = {
    assertEquals(405, request(alice, "POST", content = turtle("")).code)
  }
}
