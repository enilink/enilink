package net.enilink.platform.web.rest

import com.google.inject.Guice
import net.enilink.komma.core.{IUnitOfWork, KommaModule, Statement, URI, URIs}
import net.enilink.komma.model.*
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.lift.util.Globals
import net.liftweb.common.{Box, Full}
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{BasicResponse, InMemoryResponse, LiftResponse, OutputStreamResponse, Req}
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test}
import org.junit.jupiter.api.Assertions.*
import org.eclipse.rdf4j.query.{MalformedQueryException, QueryEvaluationException, QueryInterruptedException}
import org.mockito.ArgumentMatchers.{any as mAny, eq as mEq}
import org.mockito.Mockito

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import jakarta.servlet.http.HttpServletRequest

import scala.compiletime.uninitialized

/**
 * Companion object of unit tests for the /sparql endpoint
 */
object SparqlRestTest {
  var modelSet: IModelSet = uninitialized
  val testModel: URI = MODELS.NAMESPACE_URI.appendFragment("test-model")

  @BeforeAll
  def setup() : Unit = {
    val module: KommaModule = ModelPlugin.createModelSetModule(classOf[ModelPlugin].getClassLoader)
    val factory: IModelSetFactory = Guice.createInjector(new ModelSetModule(module)).getInstance(classOf[IModelSetFactory])
    modelSet = factory.createModelSet(MODELS.NAMESPACE_URI.appendFragment("MemoryModelSet"))
    Globals.contextModelSet.default.set(Full(modelSet))
    // create a test model and add some data
    val model = modelSet.createModel(testModel)
    val em = model.getManager
    em.add(new Statement(URIs.createURI("t:s"), URIs.createURI("t:p"), URIs.createURI("t:o")))
  }

  @AfterAll
  def tearDown() : Unit = {
    modelSet.getUnitOfWork.end()
    modelSet.dispose()
    modelSet = null
  }
}

/**
 * Unit tests for the /sparql endpoint
 */
class SparqlRestTest {
  def sparqlRest(req : Req): () => Box[LiftResponse] = {
    MockSparqlRest(req)
  }
  val baseUrl = "http://foo.com/sparql"

  def toReq(httpRequest: HttpServletRequest): Req = {
    Req(new HTTPRequestServlet(httpRequest, null), Nil, System.nanoTime)
  }

  @Test
  def selectQuery(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }", "model" -> SparqlRestTest.testModel.toString)
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("t:s"))
    assertTrue(body.contains("t:p"))
    assertTrue(body.contains("t:o"))
  }

  @Test
  def queryWithoutModel(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }")
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MISSING_MODEL: The required parameter 'model' is missing.")
  }

  @Test
  def postQueryWithoutModel(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }")
      contentType = "application/x-www-form-urlencoded"
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MISSING_MODEL: The required parameter 'model' is missing.")
  }

  @Test
  def queryWithoutQueryParameter(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("model" -> SparqlRestTest.testModel.toString)
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MISSING_QUERY: The required parameter 'query' is missing.")
  }

  @Test
  def malformedQueryUsesPlainTextEnvelope(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List(
        "query" -> "SELECT WHERE { ?s ?p ?o }",
        "model" -> SparqlRestTest.testModel.toString
      )
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MALFORMED_QUERY:")
  }

  @Test
  def postSparqlQueryWithEmptyBodyReturnsMissingQuery(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("model" -> SparqlRestTest.testModel.toString)
      contentType = "application/sparql-query"
      body = Array.emptyByteArray
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MISSING_QUERY: The request body is empty. Expected a SPARQL query.")
  }

  @Test
  def postSparqlUpdateWithEmptyBodyReturnsMissingUpdate(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("model" -> SparqlRestTest.testModel.toString)
      contentType = "application/sparql-update"
      body = Array.emptyByteArray
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "MISSING_UPDATE: The request body is empty. Expected a SPARQL update.")
  }

  @Test
  def postWithoutQueryOrUpdateIsRejected(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("model" -> SparqlRestTest.testModel.toString)
      contentType = "application/x-www-form-urlencoded"
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "INVALID_QUERY_REQUEST: The query request structure is invalid.")
  }

  @Test
  def unsupportedPostContentTypeIsRejected(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("model" -> SparqlRestTest.testModel.toString)
      contentType = "text/plain"
      body = "SELECT ?s WHERE { ?s ?p ?o }".getBytes(StandardCharsets.UTF_8)
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "INVALID_QUERY_REQUEST: The query request structure is invalid.")
  }

  @Test
  def conflictingQueryAndUpdateShapeIsRejected(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List(
        "query" -> "SELECT ?s WHERE { ?s ?p ?o }",
        "update" -> "INSERT DATA { <t:s3> <t:p3> <t:o3> }",
        "model" -> SparqlRestTest.testModel.toString
      )
      contentType = "application/x-www-form-urlencoded"
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 400, "CONFLICTING_PARAMETERS:")
  }

  @Test
  def invalidModelUriReturnsModelNotFound(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List(
        "query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }",
        "model" -> "not a valid uri"
      )
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 404, "MODEL_NOT_FOUND: No model found for the given identifier.")
  }

  @Test
  def unknownModelReturnsNotFound(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List(
        "query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }",
        "model" -> MODELS.NAMESPACE_URI.appendFragment("missing-model").toString
      )
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 404, "MODEL_NOT_FOUND: No model found for the given identifier.")
  }

  @Test
  def unsupportedAcceptHeaderReturnsExplicitError(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List(
        "query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }",
        "model" -> SparqlRestTest.testModel.toString
      )
      headers = Map("Accept" -> List("application/x-unsupported-result"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertPlainTextError(response, 406, "UNSUPPORTED_ACCEPT: The requested result format is not supported.")
  }

  @Test
  def interruptedQueryMapsToQueryTimeoutEnvelope(): Unit = {
    val response = new SparqlRest().toResponse(new Exception(new QueryInterruptedException("timed out")))
    assertPlainTextError(Some(response.toResponse), 503, "QUERY_TIMEOUT: Query execution exceeded the time limit.")
    // underlying message should be appended
    val body = responseToString(response.toResponse.asInstanceOf[BasicResponse])
    assertTrue(body.contains("timed out"), s"Expected underlying message in body, got: $body")
  }

  @Test
  def evaluationFailureMapsToQueryEvaluationEnvelope(): Unit = {
    val response = new SparqlRest().toResponse(new Exception(new QueryEvaluationException("evaluation failed")))
    // assert the stable prefix, then the detail separately (robust to RDF4J wording changes)
    assertPlainTextError(Some(response.toResponse), 500, "QUERY_EVALUATION_ERROR: Query evaluation failed.")
    val body = responseToString(response.toResponse.asInstanceOf[BasicResponse])
    assertTrue(body.contains("evaluation failed"), s"Expected underlying message in body, got: $body")
  }

  @Test
  def nonRdf4jFailureMapsToInternalErrorEnvelope(): Unit = {
    val response = new SparqlRest().toResponse(new RuntimeException("boom"))
    assertPlainTextError(Some(response.toResponse), 500, "INTERNAL_ERROR: Internal server error.")
    // unknown exception details must NOT be leaked
    val body = responseToString(response.toResponse.asInstanceOf[BasicResponse])
    assertFalse(body.contains("boom"), s"Unknown exception message should not be leaked, got: $body")
  }

  @Test
  def malformedQueryInNestedCauseStillMapsToMalformedEnvelope(): Unit = {
    val response = new SparqlRest().toResponse(new RuntimeException("outer", new MalformedQueryException("syntax")))
    assertPlainTextError(Some(response.toResponse), 400, "MALFORMED_QUERY:")
  }

  /** Runs a query against a model that exists in a secure model set but can't be read. */
  def queryUnreadableModel(user: URI): Box[BasicResponse] = {
    val forbiddenModelUri = MODELS.NAMESPACE_URI.appendFragment("forbidden-model")
    val secureModelSet = Mockito.mock(classOf[ISecureModelSet])
    val model = Mockito.mock(classOf[IModel])

    Mockito.when(secureModelSet.getModel(mEq(forbiddenModelUri), mEq(false))).thenReturn(model)
    Mockito.when(model.getURI).thenReturn(forbiddenModelUri)
    Mockito.when(model.getModelSet).thenReturn(secureModelSet)
    Mockito.when(secureModelSet.isReadableBy(mAny(), mAny())).thenReturn(false)
    val uow = Mockito.mock(classOf[IUnitOfWork])
    Mockito.when(secureModelSet.getUnitOfWork).thenReturn(uow)

    Globals.contextModelSet.default.set(Full(secureModelSet))
    try {
      val req = new MockHttpServletRequest(baseUrl) {
        method = "GET"
        parameters = List("query" -> "SELECT ?s WHERE { ?s ?p ?o }", "model" -> forbiddenModelUri.toString)
        headers = Map("Accept" -> List("application/sparql-results+json"))
      }
      Globals.contextUser.doWith(user) {
        sparqlRest(toReq(req))().map(_.toResponse)
      }
    } finally {
      Globals.contextModelSet.default.set(Full(SparqlRestTest.modelSet))
    }
  }

  @Test
  def unreadableModelAsksAnonymousUsersToLogIn(): Unit = {
    val response = queryUnreadableModel(Globals.UNKNOWN_USER)
    assertPlainTextError(response, 401, "UNAUTHORIZED:")
    assertEquals(List("Basic realm=\"enilink\""),
      response.toList.flatMap(_.headers).collect { case ("WWW-Authenticate", v) => v })
  }

  @Test
  def unreadableModelIsNotFoundForLoggedInUsers(): Unit = {
    val response = queryUnreadableModel(URIs.createURI("enilink:user:alice"))
    assertPlainTextError(response, 404, "MODEL_NOT_FOUND:")
  }

  @Test
  def constructQuery(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("query" -> "CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }", "model" -> SparqlRestTest.testModel.toString)
      headers = Map("Accept" -> List("text/turtle"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("t:s"))
    assertTrue(body.contains("t:p"))
    assertTrue(body.contains("t:o"))
  }

  @Test
  def askQuery(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("query" -> "ASK WHERE { ?s ?p ?o }", "model" -> SparqlRestTest.testModel.toString)
      headers = Map("Accept" -> List("application/sparql-results+xml"))
    }
    val response = sparqlRest(toReq(req))().map(_.toResponse)
    assertEquals(200, response.map(_.code).getOrElse(-1))
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.contains("true"))
  }

  @Test
  def updateQuery(): Unit = {
    val req = new MockHttpServletRequest(baseUrl) {
      method = "POST"
      parameters = List("update" -> "INSERT DATA { <t:s2> <t:p2> <t:o2> }", "model" -> SparqlRestTest.testModel.toString)
      contentType = "application/x-www-form-urlencoded"
    }
    assertEquals(200, sparqlRest(toReq(req))().map(_.toResponse.code).getOrElse(-1))
    // verify data was inserted
    val selectReq = new MockHttpServletRequest(baseUrl) {
      method = "GET"
      parameters = List("query" -> "SELECT ?s ?p ?o WHERE { ?s ?p ?o }", "model" -> SparqlRestTest.testModel.toString)
      headers = Map("Accept" -> List("application/sparql-results+json"))
    }
    val body = sparqlRest(toReq(selectReq))().map(_.toResponse).map(responseToString).getOrElse("")
    assertTrue(body.contains("t:s2"))
    assertTrue(body.contains("t:p2"))
    assertTrue(body.contains("t:o2"))
  }

  @Test
  def addingAndRemovingOwlImportsUpdatesQueryResults(): Unit = {
    val modelA = "http://example.org/graphs/import-test-a"
    val modelB = "http://example.org/graphs/import-test-b"
    val parentModel = "http://example.org/graphs/import-test-parent"
    val imports = "http://www.w3.org/2002/07/owl#imports"

    List(modelA, modelB, parentModel).foreach { uri =>
      SparqlRestTest.modelSet.createModel(URIs.createURI(uri))
    }

    def update(modelUri: String, sparql: String): Unit = {
      val req = new MockHttpServletRequest(baseUrl) {
        method = "POST"
        parameters = List("update" -> sparql, "model" -> modelUri)
        contentType = "application/x-www-form-urlencoded"
      }
      val response = sparqlRest(toReq(req))().map(_.toResponse)
      assertEquals(200, response.map(_.code).getOrElse(-1), response.map(responseToString).getOrElse(""))
    }

    def assertParentItems(expectedItems: Set[String]): Unit = {
      val req = new MockHttpServletRequest(baseUrl) {
        method = "POST"
        parameters = List(
          "query" -> "SELECT ?s ?o WHERE { VALUES ?s { <urn:item-a> <urn:item-b> <urn:item-parent> } ?s <urn:p> ?o }",
          "model" -> parentModel
        )
        contentType = "application/x-www-form-urlencoded"
        headers = Map("Accept" -> List("application/sparql-results+json"))
      }
      val response = sparqlRest(toReq(req))().map(_.toResponse)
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

    update(modelA, """INSERT DATA { <urn:item-a> <urn:p> "value-from-a" }""")
    update(modelB, """INSERT DATA { <urn:item-b> <urn:p> "value-from-b" }""")
    update(parentModel, """INSERT DATA { <urn:item-parent> <urn:p> "value-from-parent" }""")
    assertParentItems(Set("parent"))

    update(parentModel, s"INSERT DATA { <$parentModel> <$imports> <$modelA> . <$parentModel> <$imports> <$modelB> }")
    assertParentItems(Set("a", "b", "parent"))

    update(parentModel, s"DELETE DATA { <$parentModel> <$imports> <$modelA> }")
    assertParentItems(Set("b", "parent"))

    update(parentModel, s"DELETE DATA { <$parentModel> <$imports> <$modelB> }")
    assertParentItems(Set("parent"))

    update(parentModel, s"INSERT DATA { <$parentModel> <$imports> <$modelA> }")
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

  def assertPlainTextError(response: Option[BasicResponse], expectedCode: Int, expectedPrefix: String): Unit = {
    assertEquals(expectedCode, response.map(_.code).getOrElse(-1))
    val contentType = response
      .flatMap(_.headers.find(_._1.equalsIgnoreCase("Content-Type")).map(_._2))
      .getOrElse("")
    assertTrue(contentType.toLowerCase.startsWith("text/plain"), s"Expected text/plain content type but got: '$contentType'")
    val body = response.map(responseToString).getOrElse("")
    assertTrue(body.startsWith(expectedPrefix), s"Expected prefix '$expectedPrefix' but got: $body")
  }
}
