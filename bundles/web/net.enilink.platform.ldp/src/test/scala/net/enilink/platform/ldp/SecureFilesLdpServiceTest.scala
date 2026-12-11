package net.enilink.platform.ldp

import com.google.inject.Guice
import net.enilink.komma.core.*
import net.enilink.komma.model.*
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.core.security.{ISecureEntity, SecureEntitySupport, SecureModelSetSupport, SecurityUtil}
import net.enilink.platform.lift.util.Globals
import net.enilink.platform.security.auth.AuthModule
import net.enilink.vocab.acl.{Authorization, ENILINKACL, WEBACL}
import net.enilink.vocab.foaf.Agent
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.rdfs.Resource
import net.liftweb.common.{Box, Full}
import net.liftweb.http.*
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.util.Helpers.urlEncode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import javax.security.auth.Subject
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

object SecureFilesLdpServiceTest {
  var modelSet: IModelSet = uninitialized
  var storeDir: Path = uninitialized

  val modelUri: URI = URIs.createURI("http://example.org/models/secure-files")
  val alice: URI = SecurityUtil.usernameToUri("alice") // read
  val bob: URI = SecurityUtil.usernameToUri("bob") // read and write
  val carl: URI = SecurityUtil.usernameToUri("carl") // no access
  val dave: URI = SecurityUtil.usernameToUri("dave") // read and write restricted to resources with own ACLs
  val erin: URI = SecurityUtil.usernameToUri("erin") // read and write as member of the editors group
  val editors: URI = URIs.createURI("enilink:group:editors")

  @BeforeAll
  def setup(): Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    module.includeModule(new AuthModule())
    module.addBehaviour(classOf[SecureModelSetSupport])
    module.addConcept(classOf[ISecureEntity])
    module.addBehaviour(classOf[SecureEntitySupport])
    val factory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])

    val config = new LinkedHashGraph()
    val msUri = URIs.createURI("test:secureFilesModelSet")
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET)
    config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"))
    config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false)
    modelSet = factory.createModelSet(msUri, config)
    Globals.contextModelSet.default.set(Full(modelSet))
    storeDir = Files.createTempDirectory("secure-files-ldp-test")
    Globals.fileStore.default.set(new FileStore(storeDir))

    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      modelSet.createModel(modelUri).setLoaded(true)
      val em = modelSet.getMetaDataManager
      createAcl(em, alice, modelUri, WEBACL.MODE_READ)
      createAcl(em, bob, modelUri, WEBACL.MODE_READ)
      createAcl(em, bob, modelUri, WEBACL.MODE_WRITE)
      createAcl(em, dave, modelUri, WEBACL.MODE_READ)
      createAcl(em, dave, modelUri, ENILINKACL.MODE_WRITERESTRICTED)
      createAcl(em, editors, modelUri, WEBACL.MODE_READ)
      createAcl(em, editors, modelUri, WEBACL.MODE_WRITE)
    } finally {
      uow.end()
    }
  }

  def createAcl(em: IEntityManager, agent: IReference, target: IReference, mode: IReference): Unit = {
    val auth = em.create(classOf[Authorization])
    auth.setAclAccessTo(em.find(target, classOf[Resource]))
    auth.setAclAgent(em.find(agent, classOf[Agent]))
    auth.getAclMode.add(em.find(mode, classOf[net.enilink.vocab.rdfs.Class]))
  }

  @AfterAll
  def tearDown(): Unit = {
    modelSet.dispose()
    modelSet = null
    Files.walk(storeDir).sorted(Comparator.reverseOrder()).forEach(p => Files.delete(p))
  }
}

/**
 * Tests that access to files follows the ACLs of the model they are attached to.
 */
class SecureFilesLdpServiceTest {
  import SecureFilesLdpServiceTest.*

  val baseUrl = "http://foo.com/files"

  /** Runs a request as the given user, like the lift module does for authenticated requests. */
  def request(user: URI, httpMethod: String, url: String, data: String = null, model: URI = modelUri,
              accept: String = null, groups: List[URI] = Nil,
              extraHeaders: Map[String, List[String]] = Map.empty): Box[BasicResponse] = {
    val params = List("model" -> model.toString)
    val httpRequest = new MockHttpServletRequest(url) {
      method = httpMethod
      parameters = params
      headers = Map("Slug" -> List("file.txt")) ++ Option(accept).map("Accept" -> List(_)) ++ extraHeaders
      if (data != null) {
        body = data.getBytes(StandardCharsets.UTF_8)
        contentType = "text/plain"
      }

      override def getQueryString(): String = params.map { case (k, v) => s"$k=${urlEncode(v)}" }.mkString("&")
    }
    val req = Req(new HTTPRequestServlet(httpRequest, null), Nil, System.nanoTime)
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.subjectForUser(user, groups.asJava), () =>
        CurrentReq.doWith(req) {
          Globals.contextUser.doWith(user) {
            FilesLdpService(req)().map(_.toResponse)
          }
        })
    } finally {
      uow.end()
    }
  }

  def code(resp: Box[BasicResponse]): Int = resp.map(_.code).getOrElse(-1)

  def location(resp: Box[BasicResponse]): String =
    resp.toList.flatMap(_.headers).collectFirst { case ("Location", v) => v }.getOrElse(fail("No Location header"))

  def drain(resp: Box[BasicResponse]): Unit = resp.foreach {
    case StreamingResponse(in, onEnd, _, _, _, _) => try in.readAllBytes() finally onEnd()
    case _ =>
  }

  @Test
  def writersCanAttachAndReadersCanDownload(): Unit = {
    val upload = request(bob, "POST", baseUrl, "shared with readers")
    assertEquals(201, code(upload))
    val fileUrl = location(upload).takeWhile(_ != '?')

    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)
  }

  @Test
  def readersCannotAttach(): Unit = {
    val resp = request(alice, "POST", baseUrl, "not allowed")
    assertEquals(403, code(resp))
  }

  @Test
  def othersDontSeeModelOrFiles(): Unit = {
    val fileUrl = location(request(bob, "POST", baseUrl, "private")).takeWhile(_ != '?')
    // the model is reported as missing, not as forbidden
    assertEquals(404, code(request(carl, "GET", baseUrl)))
    assertEquals(404, code(request(carl, "GET", fileUrl)))
    assertEquals(404, code(request(carl, "POST", baseUrl, "attach")))
  }

  @Test
  def anonymousUsersAreAskedToLogIn(): Unit = {
    val fileUrl = location(request(bob, "POST", baseUrl, "login required")).takeWhile(_ != '?')
    for (resp <- List(
      request(Globals.UNKNOWN_USER, "GET", baseUrl),
      request(Globals.UNKNOWN_USER, "HEAD", fileUrl),
      request(Globals.UNKNOWN_USER, "GET", fileUrl),
      request(Globals.UNKNOWN_USER, "POST", baseUrl, "attach"))) {
      assertEquals(401, code(resp))
      assertEquals(List("Basic realm=\"enilink\""),
        resp.toList.flatMap(_.headers).collect { case ("WWW-Authenticate", v) => v })
    }
  }

  @Test
  def missingModelsAreHiddenFromAnonymousUsers(): Unit = {
    val missing = URIs.createURI("http://example.org/models/missing")
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "GET", baseUrl, model = missing)))
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "GET", baseUrl + "/sha256-" + "0" * 64, model = missing)))
    assertEquals(404, code(request(carl, "GET", baseUrl, model = missing)))
  }

  @Test
  def browsersAreRedirectedToTheLoginPage(): Unit = {
    val fileUrl = location(request(bob, "POST", baseUrl, "for browsers")).takeWhile(_ != '?')
    val resp = request(Globals.UNKNOWN_USER, "GET", fileUrl, accept = "text/html,*/*;q=0.8")
    assertEquals(302, code(resp))
    val target = resp.toList.flatMap(_.headers).collectFirst { case ("Location", v) => v }.getOrElse(fail("No Location header"))
    assertTrue(target.contains("login?redirect="), target)
    assertTrue(target.contains(urlEncode(fileUrl + "?model=")), target)
    // other requests get 401
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "HEAD", fileUrl, accept = "text/html")))
  }

  @Test
  def onlyWritersCanPutAndDelete(): Unit = {
    val data = "put by writers"
    val key = "sha256-" + java.util.HexFormat.of().formatHex(
      java.security.MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)))
    val fileUrl = baseUrl + "/" + key

    assertEquals(403, code(request(alice, "PUT", fileUrl, data)))
    assertEquals(404, code(request(carl, "PUT", fileUrl, data)))
    assertEquals(201, code(request(bob, "PUT", fileUrl, data)))

    assertEquals(403, code(request(alice, "DELETE", fileUrl)))
    assertEquals(404, code(request(carl, "DELETE", fileUrl)))
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "DELETE", fileUrl)))
    assertEquals(204, code(request(bob, "DELETE", fileUrl)))
    assertEquals(404, code(request(alice, "GET", fileUrl)))
  }

  @Test
  def writersCannotAttachKnownKeysWithSparql(): Unit = {
    // content that bob may not read, e.g. attached to a model he can't access
    val key = Globals.fileStore.vend.store("not for bob".getBytes(StandardCharsets.UTF_8))
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.subjectForUser(bob), () =>
        modelSet.getModel(modelUri, false).getManager.createUpdate(
          s"""INSERT DATA { <blobs:$key> a <${LDP.TYPE_NONRDFSOURCE}> ;
             |  <${AttachmentProof.PROPERTY}> "hmac-sha256:forged" }""".stripMargin,
          modelUri.toString, false).execute())
    } finally {
      uow.end()
    }
    assertEquals(404, code(request(bob, "GET", baseUrl + "/" + key)))
  }

  def keyOf(data: String): String = "sha256-" + java.util.HexFormat.of().formatHex(
    java.security.MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)))

  /** The current statements about a resource of the model. */
  def statementsAbout(resource: IReference): List[IStatement] = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () =>
        modelSet.getModel(modelUri, false).getManager.matchAsserted(resource, null, null).toList)
        .toArray(Array.empty[IStatement]).toList
    } finally {
      uow.end()
    }
  }

  @Test
  def restrictedWritersOwnTheFilesTheyAttach(): Unit = {
    val upload = request(dave, "POST", baseUrl, "attached by dave")
    assertEquals(201, code(upload))
    val fileUrl = location(upload).takeWhile(_ != '?')
    val blob = URIs.createURI("blobs:" + fileUrl.substring(fileUrl.lastIndexOf('/') + 1))
    assertTrue(statementsAbout(blob).exists(s => s.getPredicate == WEBACL.PROPERTY_OWNER && s.getObject == dave))

    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)

    // as the owner, dave may replace and detach the file later on
    assertEquals(200, code(request(dave, "PUT", fileUrl, "attached by dave")))
    assertEquals(204, code(request(dave, "DELETE", fileUrl)))
    assertEquals(404, code(request(alice, "GET", fileUrl)))
    assertEquals(Nil, statementsAbout(blob))
  }

  @Test
  def restrictedWritersCannotChangeFilesOfOthers(): Unit = {
    val data = "attached by bob"
    val fileUrl = baseUrl + "/" + keyOf(data)
    assertEquals(201, code(request(bob, "PUT", fileUrl, data)))
    assertFalse(statementsAbout(URIs.createURI("blobs:" + keyOf(data))).exists(_.getPredicate == WEBACL.PROPERTY_OWNER))
    assertEquals(403, code(request(dave, "PUT", fileUrl, data)))
    assertEquals(403, code(request(dave, "DELETE", fileUrl)))
    assertEquals(200, code(request(bob, "HEAD", fileUrl)))
  }

  @Test
  def readersCannotAttachThroughTheSystemUser(): Unit = {
    // only users with a write mode for the model get the record written for them
    assertEquals(403, code(request(alice, "PUT", baseUrl + "/" + keyOf("by alice"), "by alice")))
  }

  @Test
  def aclsForBlobsDontKeepThemAttached(): Unit = {
    val data = "blob acl for dave"
    val key = keyOf(data)
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () =>
        createAcl(modelSet.getModel(modelUri, false).getManager, dave, URIs.createURI("blobs:" + key), WEBACL.MODE_WRITE))
    } finally {
      uow.end()
    }
    // dave may write the blob through the ACL, which doesn't keep it attached after it was detached
    val fileUrl = baseUrl + "/" + key
    assertEquals(201, code(request(dave, "PUT", fileUrl, data)))
    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)
    assertEquals(204, code(request(dave, "DELETE", fileUrl)))
    assertEquals(404, code(request(alice, "GET", fileUrl)))
  }

  @Test
  def groupMembersCanAttachAndDownload(): Unit = {
    val upload = request(erin, "POST", baseUrl, "attached by a group member", groups = List(editors))
    assertEquals(201, code(upload))
    val download = request(erin, "GET", location(upload).takeWhile(_ != '?'), groups = List(editors))
    assertEquals(200, code(download))
    drain(download)
    // without the group, erin has no access at all
    assertEquals(404, code(request(erin, "POST", baseUrl, "attached without the group")))
  }

  @Test
  def crossSiteChangesNeedABearerToken(): Unit = {
    val host = Map("Host" -> List("foo.com"))
    def from(origin: String) = host + ("Origin" -> List(origin))
    assertEquals(403, code(request(bob, "POST", baseUrl, "cross-site", extraHeaders = from("http://evil.example"))))
    assertEquals(403, code(request(bob, "POST", baseUrl, "cross-site", extraHeaders = from("null"))))
    assertEquals(403, code(request(bob, "POST", baseUrl, "cross-site",
      extraHeaders = host + ("Referer" -> List("http://evil.example/form.html")))))
    // Basic credentials are sent along by browsers, too
    assertEquals(403, code(request(bob, "POST", baseUrl, "cross-site",
      extraHeaders = from("http://evil.example") + ("Authorization" -> List("Basic Ym9iOnNlY3JldA==")))))
    val data = "cross-site with bearer token"
    assertEquals(403, code(request(bob, "DELETE", baseUrl + "/" + keyOf(data), extraHeaders = from("http://evil.example"))))

    assertEquals(201, code(request(bob, "POST", baseUrl, "same site", extraHeaders = from("http://foo.com"))))
    assertEquals(201, code(request(bob, "PUT", baseUrl + "/" + keyOf(data), data,
      extraHeaders = from("http://evil.example") + ("Authorization" -> List("Bearer token")))))
  }

  @Test
  def restrictedWritersReplaceInvalidRecords(): Unit = {
    val data = "record forged by bob"
    val key = keyOf(data)
    Globals.fileStore.vend.store(data.getBytes(StandardCharsets.UTF_8))
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.subjectForUser(bob), () =>
        modelSet.getModel(modelUri, false).getManager.add(
          new Statement(URIs.createURI("blobs:" + key), RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)))
    } finally {
      uow.end()
    }
    assertEquals(201, code(request(dave, "PUT", baseUrl + "/" + key, data)))
    assertTrue(statementsAbout(URIs.createURI("blobs:" + key))
      .exists(s => s.getPredicate == WEBACL.PROPERTY_OWNER && s.getObject == dave))
  }

  /** Runs `f` as the user in a transaction of the model. */
  def changeAs[A](user: URI)(f: IModel => A): A = {
    val uow = modelSet.getUnitOfWork
    uow.begin()
    try {
      Subject.callAs(SecurityUtil.subjectForUser(user), () => Globals.contextUser.doWith(user) {
        val model = modelSet.getModel(modelUri, false)
        val tx = model.getManager.getTransaction
        tx.begin()
        try {
          val result = f(model)
          tx.commit()
          result
        } finally if (tx.isActive) tx.rollback()
      })
    } finally {
      uow.end()
    }
  }

  @Test
  def contentOfRemovedResourcesIsDetachedInRestrictedMode(): Unit = {
    val key = Globals.fileStore.vend.store("content of a resource of dave".getBytes(StandardCharsets.UTF_8))
    val blob = URIs.createURI("blobs:" + key)
    val resource = modelUri.appendLocalPart("resource-of-dave")
    // removing the resource also removes its ACLs, which needs control access
    changeAs(SecurityUtil.SYSTEM_USER) { m =>
      createAcl(m.getManager, dave, resource, WEBACL.MODE_WRITE)
      createAcl(m.getManager, dave, resource, WEBACL.MODE_CONTROL)
    }
    changeAs(dave) { m =>
      // without a file name, the key is used
      Attachments.attach(m, key, "text/plain", null, 29, directly = false)
      m.getManager.add(new Statement(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, blob))
    }
    assertTrue(statementsAbout(blob).exists(s => s.getPredicate == DCTERMS.DCTERMS_PROPERTY_TITLE &&
      s.getObject.asInstanceOf[ILiteral].getLabel == key))

    // changes of dave are only applied on commit
    changeAs(dave) { m =>
      Attachments.detachUnreferenced(m, Attachments.contentOf(m, resource), _.getSubject == resource)
      m.getManager.removeRecursive(resource, true)
    }
    assertEquals(Nil, statementsAbout(blob))
  }

  @Test
  def namedFilesFollowModelAcls(): Unit = {
    val fileUrl = baseUrl + "/secure%20name.txt"
    assertEquals(403, code(request(alice, "PUT", fileUrl, "by alice")))
    assertEquals(404, code(request(carl, "PUT", fileUrl, "by carl")))
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "PUT", fileUrl, "anonymous")))
    assertEquals(201, code(request(bob, "PUT", fileUrl, "by bob")))

    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)
    assertEquals(404, code(request(carl, "GET", fileUrl)))
    assertEquals(401, code(request(Globals.UNKNOWN_USER, "GET", fileUrl)))

    assertEquals(403, code(request(alice, "DELETE", fileUrl)))
    assertEquals(204, code(request(bob, "DELETE", fileUrl)))
    assertEquals(404, code(request(alice, "GET", fileUrl)))
  }

  @Test
  def crossSiteChangesOfNamedFilesNeedABearerToken(): Unit = {
    val evil = Map("Host" -> List("foo.com"), "Origin" -> List("http://evil.example"))
    val fileUrl = baseUrl + "/cross-site.txt"
    assertEquals(403, code(request(bob, "PUT", fileUrl, "cross-site", extraHeaders = evil)))
    assertEquals(201, code(request(bob, "PUT", fileUrl, "cross-site",
      extraHeaders = evil + ("Authorization" -> List("Bearer token")))))
    assertEquals(403, code(request(bob, "DELETE", fileUrl, extraHeaders = evil)))
    assertEquals(200, code(request(bob, "HEAD", fileUrl)))
    assertEquals(204, code(request(bob, "DELETE", fileUrl,
      extraHeaders = Map("Host" -> List("foo.com"), "Origin" -> List("http://foo.com")))))
  }

  @Test
  def restrictedWritersOwnTheNamedFilesTheyCreate(): Unit = {
    val fileUrl = baseUrl + "/by%20dave.txt"
    assertEquals(201, code(request(dave, "PUT", fileUrl, "dave v1")))
    val resource = NamedFiles.iri(modelUri, "by dave.txt")
    assertTrue(statementsAbout(resource).exists(s => s.getPredicate == WEBACL.PROPERTY_OWNER && s.getObject == dave))
    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)

    // as the owner, dave may replace and delete the named file
    assertEquals(200, code(request(dave, "PUT", fileUrl, "dave v2")))
    assertEquals(404, code(request(alice, "GET", baseUrl + "/" + keyOf("dave v1"))))
    assertEquals(204, code(request(dave, "DELETE", fileUrl)))
    assertEquals(404, code(request(alice, "GET", fileUrl)))
    assertEquals(Nil, statementsAbout(resource))
    assertEquals(Nil, statementsAbout(URIs.createURI("blobs:" + keyOf("dave v2"))))
  }

  @Test
  def restrictedWritersCannotChangeNamedFilesOfOthers(): Unit = {
    val fileUrl = baseUrl + "/by%20bob.txt"
    assertEquals(201, code(request(bob, "PUT", fileUrl, "named by bob")))
    assertEquals(403, code(request(dave, "PUT", fileUrl, "replaced by dave")))
    assertEquals(403, code(request(dave, "DELETE", fileUrl)))
    val download = request(alice, "GET", fileUrl)
    assertEquals(200, code(download))
    drain(download)
  }

  @Test
  def restrictedWritersDetachContentThatOthersAttached(): Unit = {
    // dave's named files share content whose records bob wrote
    for ((suffix, change) <- List("put" -> true, "delete" -> false)) {
      val shared = s"shared with bob for $suffix"
      val bobsUrl = baseUrl + s"/bob-$suffix.txt"
      val davesUrl = baseUrl + s"/dave-$suffix.txt"
      assertEquals(201, code(request(bob, "PUT", bobsUrl, shared)))
      assertEquals(201, code(request(dave, "PUT", davesUrl, shared)))
      assertFalse(statementsAbout(URIs.createURI("blobs:" + keyOf(shared))).exists(_.getPredicate == WEBACL.PROPERTY_OWNER))
      assertEquals(204, code(request(bob, "DELETE", bobsUrl)))
      // still referred to by dave's named file
      val stillAttached = request(alice, "GET", baseUrl + "/" + keyOf(shared))
      assertEquals(200, code(stillAttached))
      drain(stillAttached)

      if (change) assertEquals(200, code(request(dave, "PUT", davesUrl, s"dave only for $suffix")))
      else assertEquals(204, code(request(dave, "DELETE", davesUrl)))
      assertEquals(404, code(request(alice, "GET", baseUrl + "/" + keyOf(shared))))
      assertEquals(Nil, statementsAbout(URIs.createURI("blobs:" + keyOf(shared))))
    }
  }
}
