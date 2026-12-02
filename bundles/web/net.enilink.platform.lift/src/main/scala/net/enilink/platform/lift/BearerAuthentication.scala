package net.enilink.platform.lift

import net.enilink.platform.core.security.LoginUtil
import net.enilink.platform.security.auth.BearerAuthenticator
import net.liftweb.common.{Box, Empty, Failure, Full}
import net.liftweb.http.{InMemoryResponse, LiftResponse, Req, S, TransientRequestVar}

import javax.security.auth.Subject
import javax.security.auth.login.LoginException
import scala.jdk.OptionConverters._

/**
 * Login with bearer tokens (RFC 6750) via the JAAS configuration from
 * [[LoginUtil.getBearerJaasConfigName]].
 */
object BearerAuthentication {
  private val BearerPrefix = "Bearer "

  // created on first use since the configuration service is not available at boot
  private lazy val authenticator: Option[BearerAuthenticator] = LoginUtil.createBearerAuthenticator().toScala

  /**
   * The subject of the current request: Empty without a bearer token or if bearer tokens are not configured,
   * a Failure if the token was rejected. Evaluated once per request, although Lift may initialize a request
   * twice (stateless, then stateful).
   */
  private object result extends TransientRequestVar[Box[Subject]](authenticate(S.request))

  def subject: Box[Subject] = result.is

  private def authenticate(request: Box[Req]): Box[Subject] = for {
    auth <- Box(authenticator)
    req <- request
    header <- req.header("Authorization")
    if header.regionMatches(true, 0, BearerPrefix, 0, BearerPrefix.length)
    subject <- try {
      Full(auth.authenticate(header.substring(BearerPrefix.length).trim))
    } catch {
      case e: LoginException => Failure(Option(e.getMessage).getOrElse("invalid token"))
    }
  } yield subject

  /**
   * Matches requests with a rejected bearer token.
   */
  object Rejected {
    def unapply(req: Req): Option[LiftResponse] = subject match {
      case Failure(msg, _, _) => Some(unauthorized(msg))
      case _ => None
    }
  }

  private def unauthorized(description: String): LiftResponse = {
    val escaped = description.replaceAll("[\"\\\\\\r\\n]", " ")
    InMemoryResponse(Array(), List("WWW-Authenticate" ->
      s"""Bearer error="invalid_token", error_description="$escaped""""), Nil, 401)
  }
}
