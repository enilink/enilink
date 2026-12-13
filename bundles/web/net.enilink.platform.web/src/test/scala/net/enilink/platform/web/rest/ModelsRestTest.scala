package net.enilink.platform.web.rest

import com.google.inject.{AbstractModule, Guice}
import com.google.inject.util.Modules
import net.enilink.komma.core.{IUnitOfWork, KommaModule}
import net.enilink.komma.model.*
import net.enilink.platform.lift.util.Globals
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, CurrentReq, InMemoryResponse, LiftResponse, OutputStreamResponse, Req}
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}
import org.junit.jupiter.api.Assertions.*
import org.json4s.*
import org.json4s.native.JsonMethods.parse

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import jakarta.servlet.http.HttpServletRequest
import net.enilink.komma.em.util.UnitOfWork

import java.util.stream.{Collectors, Stream}
import scala.compiletime.uninitialized

/**
 * Companion object of unit tests for the /models endpoint
 */
object ModelsRestTest {
  val log = org.slf4j.LoggerFactory.getLogger(getClass)
  var modelSet : IModelSet = uninitialized

  @BeforeAll
  def setup() : Unit = {
    // create configuration and a model set factory
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    val guiceModule = new ModelSetModule(module)
    val factory: IModelSetFactory = Guice.createInjector(guiceModule).getInstance(classOf[IModelSetFactory])

    // create a model set with an in-memory repository
    modelSet = factory.createModelSet(MODELS.NAMESPACE_URI.appendFragment("MemoryModelSet"))
    Globals.contextModelSet.default.set(Full(modelSet))
  }

  @AfterAll
  def tearDown() : Unit = {
    modelSet.getUnitOfWork.end()
    modelSet.dispose()
    modelSet = null
  }
}

/**
 * Unit tests for the /models endpoint
 */
class ModelsRestTest {
  def modelsRest(req : Req): () => Box[LiftResponse] = {
    MockModelsRest(req)
  }
  val baseUrl = "http://foo.com/models"

  /** The URL of a model with the given IRI. */
  def modelUrl(model: String): String = baseUrl + "?model=" + java.net.URLEncoder.encode(model, "UTF-8")

  def toReq(httpRequest: HttpServletRequest): Req = {
    Req(new HTTPRequestServlet(httpRequest, null), Nil, System.nanoTime)
  }

  @Test
  def mimeTypeToPairStripsCharset(): Unit = {
    assertEquals(Full(("text", "turtle")), MockModelsRest.mimeTypeToPair("text/turtle; charset=utf-8"))
  }

  @Test
  def optionsRequest(): Unit = {
    // support options request
    val req = new MockHttpServletRequest(baseUrl) {
      method = "OPTIONS"
    }
    assertEquals(200, modelsRest(toReq(req))().map(_.toResponse.code).getOrElse(-1))
  }

  @Test
  def postAndGetRequest(): Unit = {
    // support post request
    val postReq = new MockHttpServletRequest(modelUrl(baseUrl + "/test-model")) {
      method = "POST"
      body_=("<t:s> <t:p> <t:o> .", "text/turtle")
    }
    assertEquals(200, modelsRest(toReq(postReq))().map(_.toResponse.code).getOrElse(-1))

    // support get request
    val getReq = new MockHttpServletRequest(modelUrl(baseUrl + "/test-model")) {
      method = "GET"
      headers = (("Accept", "text/turtle" :: Nil) :: Nil).toMap
    }
    val response = modelsRest(toReq(getReq))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("<t:s> <t:p> <t:o>"))
  }

  @Test
  def postAndGetJsonLD(): Unit = {
    val postReq = new MockHttpServletRequest(modelUrl(baseUrl + "/test-model")) {
      method = "POST"
      body_=("""{"@id": "t:s",  "t:p": {"@id": "t:o"}}""", "application/ld+json")
    }
    assertEquals(200, modelsRest(toReq(postReq))().map(_.toResponse.code).getOrElse(-1))

    // support get request
    val getReq = new MockHttpServletRequest(modelUrl(baseUrl + "/test-model")) {
      method = "GET"
      headers = (("Accept", "application/ld+json" :: Nil) :: Nil).toMap
    }
    val response = modelsRest(toReq(getReq))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.matches(".*\"@id\":\\s*\"t:s\".*"))
  }

  @Test
  def invalidPostRequestToBase(): Unit = {
    // reject invalid post request to /models
    val postReqToBase = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      body_=("<t:s> <t:p> <t:o> .", "text/turtle")
    }
    val response = modelsRest(toReq(postReqToBase))().map(_.toResponse)
    assertEquals(400, response.map(_.code).getOrElse(-1))
  }

  @Test
  def modelsAreOnlyAddressedByAbsoluteIris(): Unit = {
    def code(url: String, requestMethod: String): Int = {
      val req = toReq(new MockHttpServletRequest(url) {
        method = requestMethod
        headers = Map("Accept" -> List("text/turtle"))
        if (requestMethod != "GET") body_=("<t:s> <t:p> <t:o> .", "text/turtle")
      })
      if (CurrentReq.doWith(req)(MockModelsRest.isDefinedAt(req))) modelsRest(req)().map(_.toResponse.code).getOrElse(-1) else -1
    }
    // paths below /models don't name models
    for (m <- List("GET", "PUT", "POST", "DELETE")) {
      assertEquals(404, code(baseUrl + "/relative-model", m), m)
    }
    // relative IRIs are rejected
    for (m <- List("GET", "PUT", "POST", "DELETE")) {
      assertEquals(400, code(baseUrl + "?model=relative-model", m), m)
    }
    // the endpoint /vocab doesn't exist anymore
    assertEquals(-1, code("http://foo.com/vocab?model=" + java.net.URLEncoder.encode(baseUrl + "/x", "UTF-8"), "GET"))
  }

  @Test
  def postRequestInvalidData(): Unit = {
    // reject post request with invalid data
    val invalidPostReq = new MockHttpServletRequest(modelUrl(baseUrl + "/test-model-invalid-data")) {
      method = "POST"
      body_=("<t:s> _invalid_ <t:p> <t:o> .", "text/turtle")
    }
    val response = modelsRest(toReq(invalidPostReq))().map(_.toResponse)
    assertEquals(400, response.map(_.code).getOrElse(-1))
  }

  @Test
  def putCreateNonExistingModel(): Unit = {
    val modelName = "put-model-create"
    val putReq = new MockHttpServletRequest(modelUrl(baseUrl + s"/$modelName")) {
      method = "PUT"
      body_=("<t:s> <t:p> <t:o> .", "text/turtle")
    }
    // Should create the model and return 200
    assertEquals(200, modelsRest(toReq(putReq))().map(_.toResponse.code).getOrElse(-1))

    // Verify model exists by GET
    val getReq = new MockHttpServletRequest(modelUrl(baseUrl + s"/$modelName")) {
      method = "GET"
      headers = (("Accept", "text/turtle" :: Nil) :: Nil).toMap
    }
    val response = modelsRest(toReq(getReq))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("<t:s> <t:p> <t:o>"))
  }

  @Test
  def putOverwriteExistingModel(): Unit = {
    val modelName = "put-model-overwrite"
    // First, create the model with initial data
    val putReq1 = new MockHttpServletRequest(modelUrl(baseUrl + s"/$modelName")) {
      method = "PUT"
      body_=("<t:s> <t:p> <t:o1> .", "text/turtle")
    }
    assertEquals(200, modelsRest(toReq(putReq1))().map(_.toResponse.code).getOrElse(-1))

    // Overwrite the model with new data
    val putReq2 = new MockHttpServletRequest(modelUrl(baseUrl + s"/$modelName")) {
      method = "PUT"
      body_=("<t:s> <t:p> <t:o2> .", "text/turtle")
    }
    assertEquals(200, modelsRest(toReq(putReq2))().map(_.toResponse.code).getOrElse(-1))

    // Verify model exists by GET
    val getReq = new MockHttpServletRequest(modelUrl(baseUrl + s"/$modelName")) {
      method = "GET"
      headers = (("Accept", "text/turtle" :: Nil) :: Nil).toMap
    }
    val response =  modelsRest(toReq(getReq))().map(_.toResponse)

    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("<t:s> <t:p> <t:o2>"))
    assertFalse(body.contains("<t:s> <t:p> <t:o1>"))
  }

  @Test
  def addingAndRemovingOwlImportsUpdatesQueryResults(): Unit = {
    val modelA = baseUrl + "/import-test-a"
    val modelB = baseUrl + "/import-test-b"
    val parentModel = baseUrl + "/import-test-parent"
    val imports = "http://www.w3.org/2002/07/owl#imports"
    val parentData = """<urn:item-parent> <urn:p> "value-from-parent" ."""
    val importA = s"<$parentModel> <$imports> <$modelA> ."
    val importB = s"<$parentModel> <$imports> <$modelB> ."

    def upload(modelUri: String, requestMethod: String, data: String): Unit = {
      val req = new MockHttpServletRequest(modelUrl(modelUri)) {
        method = requestMethod
        body_=(data, "text/turtle")
      }
      val response = modelsRest(toReq(req))().map(_.toResponse)
      assertEquals(200, response.map(_.code).getOrElse(-1), response.map(responseToString).getOrElse(""))
    }

    def assertParentItems(expectedItems: Set[String]): Unit = {
      val req = new MockHttpServletRequest("http://foo.com/sparql") {
        method = "GET"
        parameters = List(
          "query" -> "SELECT ?s ?o WHERE { VALUES ?s { <urn:item-a> <urn:item-b> <urn:item-parent> } ?s <urn:p> ?o }",
          "model" -> parentModel
        )
        headers = Map("Accept" -> List("application/sparql-results+json"))
      }
      val response = MockSparqlRest(toReq(req))().map(_.toResponse)
      val body = response.map(responseToString).getOrElse("")
      assertEquals(200, response.map(_.code).getOrElse(-1), body)
      val bindings = (parse(body) \ "results" \ "bindings").children
      val actual = bindings.map { binding =>
        (binding \ "s" \ "value", binding \ "o" \ "value")
      }
      val expected = expectedItems.map { item =>
        (JString(s"urn:item-$item"), JString(s"value-from-$item"))
      }
      assertEquals(expected.size, actual.size, body)
      assertEquals(expected, actual.toSet, body)
    }

    upload(modelA, "POST", """<urn:item-a> <urn:p> "value-from-a" .""")
    upload(modelB, "PUT", """<urn:item-b> <urn:p> "value-from-b" .""")
    upload(parentModel, "POST", parentData)
    assertParentItems(Set("parent"))

    upload(parentModel, "POST", importA)
    assertParentItems(Set("a", "parent"))

    upload(parentModel, "PUT", s"$parentData\n$importA\n$importB")
    assertParentItems(Set("a", "b", "parent"))

    upload(parentModel, "PUT", s"$parentData\n$importB")
    assertParentItems(Set("b", "parent"))

    upload(parentModel, "PUT", parentData)
    assertParentItems(Set("parent"))

    upload(parentModel, "POST", importA)
    assertParentItems(Set("a", "parent"))
  }

  def responseToString(resp: BasicResponse): String = {
    resp match {
      case InMemoryResponse(data, _, _, _) =>
        new String(data, StandardCharsets.UTF_8)
      case r: OutputStreamResponse =>
        val rStream = new ByteArrayOutputStream()
        r.out(rStream)
        rStream.toString()
      case _ => fail("Unexpected response type"); ""
    }
  }
}
