package net.enilink.platform.web.rest

import net.enilink.komma.core.{IReference, KommaException, URI, URIs}
import net.enilink.komma.model.{IModel, ModelPlugin}
import net.enilink.platform.core.security.{AccessDeniedException, ISecureModelSet, SecurityUtil}
import net.enilink.platform.lift.rest.CorsHelper
import net.enilink.platform.lift.util.{Globals, ModelAccess, NotAllowedModel}
import net.enilink.vocab.acl.WEBACL
import net.liftweb.common.Box.{box2Option, option2Box}
import net.liftweb.common.{Box, Empty, Failure, Full}
import net.liftweb.http.rest.RestHelper
import net.liftweb.http.{ContentType, InMemoryResponse, LiftResponse, OutputStreamResponse, Req, S}
import org.eclipse.core.runtime.content.{IContentDescription, IContentType}
import org.eclipse.core.runtime.{Platform, QualifiedName}

import java.io.{IOException, InputStream, OutputStream}
import scala.jdk.CollectionConverters._
import scala.util.matching.Regex

class ModelsRest(val sparqlRest : Option[SparqlRest] = None) extends RestHelper with CorsHelper {

  import Util._

  /**
   * If the headers and the suffix say nothing about the
   * response type, should we default to Turtle.  By default,
   * no, override to change the behavior.
   */
  protected def defaultGetAsTurtle: Boolean = false

  /**
   * Retrieve all registered RDF content types (those with a special mimeType property) and store them in a map.
   */
  val mimeType: Regex = "^(.+)/(.+)$".r
  lazy val mimeTypeProp = new QualifiedName(ModelPlugin.PLUGIN_ID, "mimeType")
  // Platform.getContentTypeManager may be null if OSGi is not running
  lazy val rdfContentTypes: Map[(String, String), IContentType] = Option(Platform.getContentTypeManager).toList
    .flatMap(_.getAllContentTypes()).flatMap {
    contentType =>
      contentType.getDefaultDescription.getProperty(mimeTypeProp).asInstanceOf[String] match {
        case null => Nil
        case mimeType(superType, subType) => List((superType -> subType) -> contentType)
        case superType: String => List((superType -> "*") -> contentType)
      }
  }.toMap

  /**
   * Find best matching content type for the given requested types.
   */
  def matchType(requestedTypes: List[ContentType]): Option[((String, String), IContentType)] = {
    object FindContentType {
      // extractor for partial function below
      def unapply(ct: ContentType): Option[((String, String), IContentType)] = rdfContentTypes.find(e => ct.matches(e._1))
    }
    requestedTypes.collectFirst { case FindContentType(key, value) => (key, value) }
  }

  /**
   * Find best matching content type for the suffix of the request URI.
   */
  def matchTypeByExtension(extension: String): Option[((String, String), IContentType)] = {
    rdfContentTypes.find(_._2.getFileSpecs(IContentType.FILE_EXTENSION_SPEC).contains(extension))
  }

  def getResponseContentType(r: Req): Option[IContentType] = {
    // use list given by "type" parameter
    S.param("type").map(ContentType.parse).flatMap(matchType(_).map(_._2)) or {
      // use file extension or Accept header content negotiation
      val uri = getModelUri(r)
      if ((r.weightedAccept.isEmpty || r.acceptsStarStar) && uri.fileExtension == null && defaultGetAsTurtle) {
        Some(Platform.getContentTypeManager.getContentType("net.enilink.komma.contenttype.turtle"))
      } else {
        (if (uri.fileExtension != null) matchTypeByExtension(uri.fileExtension) else None) match {
          case Some((mimeType, cType)) if r.acceptsStarStar || r.weightedAccept.exists(_.matches(mimeType)) => Some(cType)
          case _ => matchType(r.weightedAccept).map(_._2)
        }
      }
    }
  }

  def mimeTypeToPair(mimeType: String): Box[(String, String)] = mimeType.takeWhile(_ != ';').trim.split("/") match {
    case Array(superType, subType) => Full((superType, subType))
    case _ => Failure("Invalid mime type: " + mimeType)
  }

  def getRequestContentType(r: Req): Box[IContentType] = {
    // use content-type given by "type" parameter
    S.param("type").flatMap(mimeTypeToPair).flatMap(typePair => rdfContentTypes.get(typePair)) or {
      // use Content-Type header
      r.contentType.flatMap(mimeTypeToPair).flatMap(typePair => rdfContentTypes.get(typePair)) or {
        // use file extension if available
        val uri = getModelUri(r)
        if (uri.fileExtension != null) matchTypeByExtension(uri.fileExtension).map(_._2) else None
      }
    }
  }

  lazy val hasWriter = new QualifiedName(ModelPlugin.PLUGIN_ID, "hasWriter")

  /**
   * Serialize and return RDF data according to the requested content type.
   */
  def serveRdf(r: Req, modelUri: URI): Box[LiftResponse] = {
    getModel(modelUri).dmap(Full(missing(r, modelUri)): Box[LiftResponse]) {
      case model@NotAllowedModel(_) => Full(denied(r, model.getURI))
      case model => getResponseContentType(r) map (_.getDefaultDescription) match {
        case Some(cd) if "true".equals(String.valueOf(cd.getProperty(hasWriter))) =>
          // start unit of work here to avoid closing by loan wrapper
          val uow = model.getModelSet.getUnitOfWork
          uow.begin()
          val func = (out: OutputStream) => {
            try {
              model.save(out, Map(IModel.OPTION_CONTENT_DESCRIPTION -> cd).asJava)
            } catch {
              case _: IOException => // nothing we can do here
            } finally {
              uow.end()
            }
          }

          val typeName = cd.getProperty(mimeTypeProp)
          Full(OutputStreamResponse(func, -1,
            ("Content-Type", typeName.toString  + "; charset=utf-8") :: responseHeaders,
            responseCookies, 200))
        case _ => Full(UnsupportedMediaTypeResponse())
      }
    }
  }

  /**
   * Write modes that allow adding statements to a model with [[IModel#load]].
   *
   * WriteRestricted is not included: KOMMA's `load` doesn't write through the
   * `SecureDataManager` (see komma/komma#55), so its checks per statement
   * wouldn't be applied.
   */
  val appendModes: Set[IReference] = Set(WEBACL.MODE_WRITE, WEBACL.MODE_CONTROL, WEBACL.MODE_APPEND)

  /** Write modes that allow replacing or deleting all statements of a model. */
  val modifyModes: Set[IReference] = Set(WEBACL.MODE_WRITE, WEBACL.MODE_CONTROL)

  /** Tests if the current user may write to the given model with one of the given modes. */
  def mayWrite(model: IModel, modes: Set[IReference]): Boolean = model.getModelSet match {
    case sms: ISecureModelSet =>
      val agents = SecurityUtil.getAgents(Globals.contextUser.vend.getURI)
      Option(SecurityUtil.writeModeFor(sms, model.getURI, agents)).exists(modes.contains)
    case _ => true // this is not a secure model set
  }

  def uploadRdf(r: Req, modelUri: URI, contentDescription: IContentDescription, in: InputStream,
                modes: Set[IReference] = appendModes): Box[LiftResponse] = {
    getOrCreateModel(modelUri) map {
      case NotAllowedModel(_) => denied(r, modelUri)
      case model if !mayWrite(model, modes) => forbidden(r, modelUri)
      case model =>
        try {
          model.load(in, Map(IModel.OPTION_CONTENT_DESCRIPTION -> contentDescription).asJava)
          OkResponse()
        } catch {
          case _: AccessDeniedException => forbidden(r, modelUri)
          case ke : KommaException => BadRequestResponse(ke.getMessage)
          // this is likely some problem that is not related to the data
          case _ : IOException => InternalServerErrorResponse()
        }
    }
  }

  def clearModel(r: Req, modelUri: URI): Box[LiftResponse] = {
    getModel(modelUri) map {
      case NotAllowedModel(_) => denied(r, modelUri)
      case model if !mayWrite(model, modifyModes) => forbidden(r, modelUri)
      case model =>
        try {
          // model exists, clear it
          model.getManager.clear()
          model.unloadManager()
          OkResponse()
        } catch {
          case _: AccessDeniedException => forbidden(r, modelUri)
        }
    } orElse Full(OkResponse()) // also return OK if model does not exist
  }

  def deleteModel(r: Req, modelUri: URI): Box[LiftResponse] = {
    getModel(modelUri).dmap(Full(missing(r, modelUri)): Box[LiftResponse]) {
      case model@NotAllowedModel(_) => Full(denied(r, model.getURI))
      case model if !mayWrite(model, modifyModes) => Full(forbidden(r, model.getURI))
      case model =>
        val modelSet = model.getModelSet
        val changeSupport = modelSet.getDataChangeSupport
        try {
          try {
            changeSupport.setEnabled(null, false)
            model.getManager.clear()
          } finally {
            changeSupport.setEnabled(null, true)
          }
          model.unload()
          modelSet.getModels.remove(model)
          modelSet.getMetaDataManager.remove(model)
          Full(OkResponse())
        } catch {
          case _: AccessDeniedException => Full(forbidden(r, model.getURI))
        }
    }
  }

  /** Response for a model that the current user may not read. */
  protected def denied(r: Req, modelUri: URI): LiftResponse =
    ModelAccess.response(ModelAccess.denial(r), modelUri, responseHeaders)

  /**
   * Response for a model that the current user may read but not change. Anonymous users are asked to log in.
   */
  protected def forbidden(r: Req, modelUri: URI): LiftResponse =
    if (ModelAccess.isAnonymous) ModelAccess.response(ModelAccess.Denial.Unauthorized, modelUri, responseHeaders)
    else InMemoryResponse(s"Changing the model $modelUri has been denied.".getBytes("UTF-8"),
      ("Content-Type" -> "text/plain; charset=utf-8") :: responseHeaders, responseCookies, 403)

  /** Response for a model that doesn't exist. */
  protected def missing(r: Req, modelUri: URI): LiftResponse =
    ModelAccess.response(ModelAccess.missing(r, Globals.contextModelSet.vend.toOption), modelUri, responseHeaders)

  def validModel(modelName: List[String]): Boolean = modelName.nonEmpty && modelName != List("index") || S.param("model").isDefined

  serve {
    case ("vocab" | "models") :: _ Options _ => OkResponse()
    case ("vocab" | "models") :: modelName Get req if validModel(modelName) =>
      S.param("query") match {
        case Full(sparql) => sparqlRest.flatMap(_.queryModel(sparql, getModelUri(req), req))
        case _ if getResponseContentType(req).isDefined => serveRdf(req, getModelUri(req))
        case _ => BadRequestResponse()
      }
    case ("vocab" | "models") :: modelName Put req =>
      if (validModel(modelName)) {
        clearModel(req, getModelUri(req)) match {
          case Full(OkResponse()) =>
            getRequestContentType(req) map (_.getDefaultDescription) match {
              case Full(cd) =>
                val inputStream = req.rawInputStream or {
                  req.uploadedFiles.headOption map (_.fileStream)
                }
                inputStream.flatMap { in =>
                  try {
                    uploadRdf(req, getModelUri(req), cd, in, modifyModes)
                  } finally {
                    in.close()
                  }
                }
              case _ => UnsupportedMediaTypeResponse()
            }
          case other => other
        }
      } else Full(BadRequestResponse("Invalid model"))
    case ("vocab" | "models") :: modelName Post req =>
      val response: Box[LiftResponse] = if (validModel(modelName)) {
        S.param("query") match {
          case Full(sparql) => sparqlRest.flatMap(_.queryModel(sparql, getModelUri(req), req))
          case _ =>
            req.rawInputStream match {
              case Full(in) =>
                // this is a standard request
                try {
                  getRequestContentType(req) match {
                    case Full(contentType) => uploadRdf(req, getModelUri(req), contentType.getDefaultDescription, in)
                    case _ => Full(UnsupportedMediaTypeResponse())
                  }
                } finally {
                  in.close()
                }
              case _ =>
                // this is a multipart/form-data request
                val modelUri = getModelUri(req)
                getOrCreateModel(modelUri) map {
                  case NotAllowedModel(_) => denied(req, modelUri)
                  case model if !mayWrite(model, appendModes) => forbidden(req, modelUri)
                  case model =>
                    // individually upload each file but stop at first error
                    req.uploadedFiles.foldLeft(Empty: Box[LiftResponse]) { case (prevErrorResponse, f) =>
                      // upload stops with first error
                      prevErrorResponse or {
                        // use Content-Type header
                        val contentTypeBox = mimeTypeToPair(f.mimeType).flatMap(rdfContentTypes.get) or {
                          // use file extension if available
                          val uri = URIs.createURI(f.fileName)
                          if (uri.fileExtension != null) matchTypeByExtension(uri.fileExtension).map(_._2) else Empty
                        }
                        contentTypeBox match {
                          case Full(contentType) =>
                            val in = f.fileStream
                            try {
                              model.load(in, Map(IModel.OPTION_CONTENT_DESCRIPTION -> contentType.getDefaultDescription).asJava)
                              Empty
                            } catch {
                              case _: AccessDeniedException => Full(forbidden(req, modelUri))
                              case _: IOException => Full(InternalServerErrorResponse())
                            } finally {
                              in.close()
                            }
                          case _ => Full(UnsupportedMediaTypeResponse())
                        }
                      }
                    } openOr OkResponse()
                }
            }
        }
      } else Full(BadRequestResponse("Invalid model"))
      response or Full(BadRequestResponse())
    case ("vocab" | "models") :: modelName Delete req =>
      if (validModel(modelName)) {
        deleteModel(req, getModelUri(req))
      } else Full(BadRequestResponse("Invalid model"))
  }
}