package net.enilink.platform.web.rest

import net.enilink.komma.core.{URI, URIs}
import net.enilink.komma.model.IModelSet
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.lift.util.{Globals, ModelAccess}
import net.enilink.platform.lift.util.ModelAccess.Denial
import net.liftweb.http.provider.servlet.HTTPRequestServlet
import net.liftweb.http.{InMemoryResponse, Req}
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito

/**
 * Tests how requests for unreadable or missing models are answered.
 */
class ModelAccessTest {
  val alice: URI = URIs.createURI("enilink:user:alice")
  val modelUri: URI = URIs.createURI("http://example.org/models/m")

  val browserAccept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

  def req(accept: String, httpMethod: String = "GET"): Req = {
    val r = new MockHttpServletRequest("http://foo.com/models?model=m") {
      method = httpMethod
      headers = Map("Accept" -> List(accept))
    }
    Req(new HTTPRequestServlet(r, null), Nil, System.nanoTime)
  }

  def as[T](user: URI)(f: => T): T = Globals.contextUser.doWith(user)(f)

  @Test
  def anonymousPageRequestsAreRedirectedToLogin(): Unit = {
    as(Globals.UNKNOWN_USER)(ModelAccess.denial(req(browserAccept))) match {
      case Denial.LoginRedirect(returnTo) =>
        assertTrue(returnTo.startsWith("http://foo.com"), returnTo)
        assertTrue(returnTo.contains("/models?model=m"), returnTo)
      case other => fail(s"Expected a login redirect but got $other")
    }
  }

  @Test
  def anonymousApiRequestsGet401(): Unit = {
    assertEquals(Denial.Unauthorized, as(Globals.UNKNOWN_USER)(ModelAccess.denial(req("application/json"))))
    // only GET requests can be redirected to the login page
    assertEquals(Denial.Unauthorized, as(Globals.UNKNOWN_USER)(ModelAccess.denial(req(browserAccept, "POST"))))
  }

  @Test
  def loggedInUsersGet404(): Unit = {
    for (accept <- List("application/json", "*/*", browserAccept)) {
      assertEquals(Denial.NotFound, as(alice)(ModelAccess.denial(req(accept))), accept)
    }
  }

  @Test
  def missingModelsLookUnreadableToAnonymousUsersOfSecureModelSets(): Unit = {
    val secure = Some(Mockito.mock(classOf[ISecureModelSet]))
    val plain = Some(Mockito.mock(classOf[IModelSet]))
    val api = req("application/json")
    assertEquals(Denial.Unauthorized, as(Globals.UNKNOWN_USER)(ModelAccess.missing(api, secure)))
    // logging in wouldn't help without ACLs
    assertEquals(Denial.NotFound, as(Globals.UNKNOWN_USER)(ModelAccess.missing(api, plain)))
    assertEquals(Denial.NotFound, as(alice)(ModelAccess.missing(api, secure)))
  }

  @Test
  def missingModelsAreNotFoundForAnonymousUsersWhoMayReadEveryModel(): Unit = {
    val sms = Mockito.mock(classOf[ISecureModelSet])
    Mockito.when(sms.isEveryModelReadableBy(Globals.UNKNOWN_USER)).thenReturn(true)
    // there is nothing to hide, so missing models are answered as such
    assertEquals(Denial.NotFound, as(Globals.UNKNOWN_USER)(ModelAccess.missing(req("application/json"), Some(sms))))
    assertEquals(Denial.NotFound, as(Globals.UNKNOWN_USER)(ModelAccess.missing(req(browserAccept), Some(sms))))
  }

  @Test
  def responsesHaveExpectedStatusAndChallenge(): Unit = {
    def check(denial: Denial, code: Int) = ModelAccess.response(denial, modelUri, List("X-Test" -> "1")) match {
      case r: InMemoryResponse =>
        assertEquals(code, r.code)
        assertTrue(r.headers.contains("X-Test" -> "1"))
        r
      case other => fail(s"Unexpected response $other")
    }

    assertTrue(check(Denial.Unauthorized, 401).headers.contains(ModelAccess.AuthenticateChallenge))
    assertFalse(check(Denial.NotFound, 404).headers.contains(ModelAccess.AuthenticateChallenge))
  }
}
