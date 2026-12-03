package net.enilink.platform.lift.util

import net.enilink.komma.core.URI
import net.enilink.komma.model.IModelSet
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.lift.sitemap.Menus
import net.liftweb.http.{InMemoryResponse, LiftResponse, RedirectResponse, Req, S}
import net.liftweb.util.Helpers.urlEncode

/**
 * How requests for models that the current user may not read are answered.
 *
 *  - Anonymous users are asked to log in: page requests are redirected to the login page, other requests get
 *    `401 Unauthorized` with a challenge for the HTTP Basic authentication of the lift module.
 *  - Logged-in users get `404 Not Found` for API requests, so that the existence of models isn't revealed, and
 *    `403 Forbidden` for page requests, which tells someone following a link that they lack permissions.
 *
 * For anonymous users, missing models in a secure model set are answered like unreadable ones. Otherwise the
 * response would reveal which models exist.
 */
object ModelAccess {
  enum Denial {
    /** Redirect to the login page, which returns to the absolute URL `returnTo` afterwards. */
    case LoginRedirect(returnTo: String)
    /** `401 Unauthorized` with an authentication challenge. */
    case Unauthorized
    /** `404 Not Found`, the model is treated as missing. */
    case NotFound
    /** `403 Forbidden`. */
    case Forbidden
  }

  /** Challenge for the HTTP Basic authentication supported by the lift module. */
  val AuthenticateChallenge: (String, String) = "WWW-Authenticate" -> "Basic realm=\"enilink\""

  /** Tests if the current request has no authenticated user. */
  def isAnonymous: Boolean = Globals.contextUser.vend == Globals.UNKNOWN_USER

  /** Tests if the client prefers an HTML page, e.g. a browser navigating to a URL. */
  def prefersHtml(req: Req): Boolean =
    req.weightedAccept.headOption.exists(ct => ct.theType == "text" && ct.subtype == "html")

  /** How to answer a request for a model that exists but can't be read by the current user. */
  def denial(req: Req): Denial =
    if (isAnonymous) {
      if (prefersHtml(req) && req.get_?) Denial.LoginRedirect(req.hostAndPath + req.uri + req.request.queryString.map("?" + _).openOr(""))
      else Denial.Unauthorized
    } else if (prefersHtml(req)) Denial.Forbidden
    else Denial.NotFound

  /**
   * How to answer a request for a model that doesn't exist. Anonymous users of a secure model set get the same
   * answer as for unreadable models, everybody else gets `404 Not Found`.
   */
  def missing(req: Req, modelSet: Option[IModelSet]): Denial = modelSet match {
    case Some(_: ISecureModelSet) if isAnonymous => denial(req)
    case _ => Denial.NotFound
  }

  /** URL of the login page that returns to the given absolute URL of this application afterwards. */
  def loginUrl(returnTo: String): String =
    S.contextPath + Menus.calcHref("/login") + "?redirect=" + urlEncode(returnTo)

  /**
   * A plain text response for the given denial.
   *
   * @param headers additional headers, e.g. for CORS
   */
  def response(denial: Denial, model: URI, headers: List[(String, String)] = Nil): LiftResponse = {
    def text(code: Int, msg: String, extra: List[(String, String)] = Nil) =
      InMemoryResponse(msg.getBytes("UTF-8"),
        ("Content-Type" -> "text/plain; charset=utf-8") :: extra ::: headers, Nil, code)

    denial match {
      case Denial.LoginRedirect(returnTo) => RedirectResponse(loginUrl(returnTo))
      case Denial.Unauthorized => text(401, s"Log in to access model $model.", List(AuthenticateChallenge))
      case Denial.NotFound => text(404, s"Model $model not found.")
      case Denial.Forbidden => text(403, s"You don't have permissions to access $model.")
    }
  }
}
