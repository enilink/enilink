package net.enilink.platform.web.rest

import com.google.inject.Guice
import net.enilink.komma.core.*
import net.enilink.komma.model.*
import net.enilink.platform.core.security.{ISecureEntity, SecureEntitySupport, SecureModelSetSupport, SecurityUtil}
import net.enilink.platform.lift.util.Globals
import net.enilink.platform.security.auth.AuthModule
import net.enilink.vocab.acl.{Authorization, ENILINKACL, WEBACL}
import net.enilink.vocab.foaf.Agent
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.rdfs.Resource
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{LiftResponse, Req}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}

import javax.security.auth.Subject
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

object SecureModelsRestTest {
  var modelSet: IModelSet = uninitialized
  var previousModelSet: Globals.contextModelSet.default.ValueType = uninitialized

  @BeforeAll
  def setup(): Unit = {
    val module = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    module.includeModule(new AuthModule())
    module.addBehaviour(classOf[SecureModelSetSupport])
    module.addConcept(classOf[ISecureEntity])
    module.addBehaviour(classOf[SecureEntitySupport])

    val factory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])
    val config = new LinkedHashGraph()
    val msUri = URIs.createURI("test:secureModelSet")
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET)
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"))
    config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false)
    modelSet = factory.createModelSet(msUri, config)

    previousModelSet = Globals.contextModelSet.default.get
    Globals.contextModelSet.default.set(Full(modelSet))
  }

  @AfterAll
  def tearDown(): Unit = {
    Globals.contextModelSet.default.set(previousModelSet)
    modelSet.dispose()
    modelSet = null
  }
}

/**
 * Tests that the /models endpoint enforces the write permissions of a secure model set.
 */
class SecureModelsRestTest {
  import SecureModelsRestTest.modelSet

  val reader: URI = SecurityUtil.usernameToUri("reader")
  val appender: URI = SecurityUtil.usernameToUri("appender")
  val writer: URI = SecurityUtil.usernameToUri("writer")
  val restricted: URI = SecurityUtil.usernameToUri("restricted")
  val stranger: URI = SecurityUtil.usernameToUri("stranger")

  val existing = new Statement(URIs.createURI("urn:x"), URIs.createURI("urn:p"), new Literal("x"))
  val uploaded = new Statement(URIs.createURI("urn:y"), URIs.createURI("urn:p"), new Literal("y"))
  val uploadedTurtle = """<urn:y> <urn:p> "y" ."""

  /**
   * Creates a model with one statement that `reader` may read, `appender` may append to, `writer` may write and
   * `restricted` may write in WriteRestricted mode.
   */
  def createModel(name: String): URI = {
    val uri = URIs.createURI("http://foo.com/models/" + name)
    modelSet.createModel(uri)
    val em = modelSet.getMetaDataManager
    createAcl(em, reader, uri, WEBACL.MODE_READ)
    createAcl(em, appender, uri, WEBACL.MODE_READ)
    createAcl(em, appender, uri, WEBACL.MODE_APPEND)
    createAcl(em, writer, uri, WEBACL.MODE_READ)
    createAcl(em, writer, uri, WEBACL.MODE_WRITE)
    createAcl(em, restricted, uri, ENILINKACL.MODE_WRITERESTRICTED)
    withDataManager(_.add(List(existing).asJava, uri))
    uri
  }

  def createAcl(em: IEntityManager, agent: IReference, target: IReference, mode: IReference): Unit = {
    val auth = em.create(classOf[Authorization])
    auth.setAclAccessTo(em.find(target, classOf[Resource]))
    auth.setAclAgent(em.find(agent, classOf[Agent]))
    auth.getAclMode.add(em.find(mode, classOf[net.enilink.vocab.rdfs.Class]))
  }

  /** Accesses the data without access checks. */
  def withDataManager[T](f: net.enilink.komma.dm.IDataManager => T): T = {
    val dm = modelSet.asInstanceOf[IModelSet.Internal].getDataManagerFactory.get()
    try f(dm) finally dm.close()
  }

  def contains(model: URI, stmt: IStatement): Boolean =
    withDataManager(_.hasMatch(stmt.getSubject, stmt.getPredicate, stmt.getObject.asInstanceOf[IValue], false, model))

  def modelExists(model: URI): Boolean = modelSet.getModel(model, false) != null

  def request(user: URI, httpMethod: String, model: URI, data: Option[String] = None): Box[LiftResponse] = {
    // the model is addressed by the request URL
    val req = new MockHttpServletRequest("http://foo.com/models?model=" + java.net.URLEncoder.encode(model.toString, "UTF-8")) {
      method = httpMethod
      data.foreach(d => body_=(d, "text/turtle"))
    }
    val liftReq = Req(new HTTPRequestServlet(req, null), Nil, System.nanoTime)
    val call = () => Globals.contextUser.doWith(user)(MockModelsRest(liftReq)())
    if (user == Globals.UNKNOWN_USER) call()
    else Subject.callAs(SecurityUtil.subjectForUser(user), () => call())
  }

  def status(response: Box[LiftResponse]): Int = response.map(_.toResponse.code).openOr(-1)

  def body(response: Box[LiftResponse]): String = response.map(_.toResponse).map {
    case r: net.liftweb.http.InMemoryResponse => new String(r.data, "UTF-8")
    case other => other.toString
  }.openOr("")

  @Test
  def readerCannotPost(): Unit = {
    val model = createModel("reader-post")
    assertEquals(403, status(request(reader, "POST", model, Some(uploadedTurtle))))
    assertFalse(contains(model, uploaded))
  }

  @Test
  def readerCannotPut(): Unit = {
    val model = createModel("reader-put")
    assertEquals(403, status(request(reader, "PUT", model, Some(uploadedTurtle))))
    assertTrue(contains(model, existing))
    assertFalse(contains(model, uploaded))
  }

  @Test
  def readerCannotDelete(): Unit = {
    val model = createModel("reader-delete")
    assertEquals(403, status(request(reader, "DELETE", model)))
    assertTrue(modelExists(model))
    assertTrue(contains(model, existing))
  }

  @Test
  def anonymousUsersAreAskedToLogIn(): Unit = {
    val model = createModel("anonymous-post")
    // anonymous users may not read the model
    assertEquals(401, status(request(Globals.UNKNOWN_USER, "POST", model, Some(uploadedTurtle))))
    assertFalse(contains(model, uploaded))
  }

  @Test
  def unreadableModelIsNotFound(): Unit = {
    val model = createModel("stranger-post")
    assertEquals(404, status(request(stranger, "POST", model, Some(uploadedTurtle))))
    assertFalse(contains(model, uploaded))
  }

  @Test
  def appenderCanPostButNotReplaceOrDelete(): Unit = {
    val model = createModel("appender")
    assertEquals(200, status(request(appender, "POST", model, Some(uploadedTurtle))))
    assertTrue(contains(model, uploaded))

    assertEquals(403, status(request(appender, "PUT", model, Some("<urn:z> <urn:p> \"z\" ."))))
    assertTrue(contains(model, existing))

    assertEquals(403, status(request(appender, "DELETE", model)))
    assertTrue(modelExists(model))
  }

  @Test
  def writerCanPostPutAndDelete(): Unit = {
    val model = createModel("writer")
    assertEquals(200, status(request(writer, "POST", model, Some(uploadedTurtle))))
    assertTrue(contains(model, uploaded))

    assertEquals(200, status(request(writer, "PUT", model, Some(uploadedTurtle))))
    assertFalse(contains(model, existing))
    assertTrue(contains(model, uploaded))

    assertEquals(200, status(request(writer, "DELETE", model)))
    assertFalse(contains(model, uploaded))
  }

  @Test
  def restrictedWriterCanPostOnlyAboutWritableResources(): Unit = {
    val model = createModel("restricted")
    // restricted may write the resource of the uploaded statement
    Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () =>
      createAcl(modelSet.getModel(model, false).getManager, restricted, uploaded.getSubject, WEBACL.MODE_WRITE))

    assertEquals(200, status(request(restricted, "POST", model, Some(uploadedTurtle))))
    assertTrue(contains(model, uploaded))

    // the existing resource has no ACL for restricted
    val denied = new Statement(existing.getSubject, existing.getPredicate, new Literal("z"))
    assertEquals(403, status(request(restricted, "POST", model, Some("""<urn:x> <urn:p> "z" ."""))))
    assertFalse(contains(model, denied))
  }

  @Test
  def ownerOfNewModelCanPut(): Unit = {
    val model = URIs.createURI("http://foo.com/models/new-by-writer")
    val response = request(writer, "PUT", model, Some(uploadedTurtle))
    assertEquals(200, status(response), body(response))
    assertTrue(contains(model, uploaded))
  }
}
