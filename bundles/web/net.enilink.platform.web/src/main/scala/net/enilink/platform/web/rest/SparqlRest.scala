package net.enilink.platform.web.rest

import net.enilink.komma.core.*
import net.enilink.komma.model.{IModelSet, ModelUtil}
import net.enilink.komma.rdf4j.RDF4JValueConverter
import net.enilink.platform.core.security.AccessDeniedException
import net.enilink.platform.lift.rest.CorsHelper
import net.enilink.platform.lift.util.{Globals, ModelAccess, NotAllowedModel}
import net.liftweb.common.{Box, Full, Loggable}
import net.liftweb.http.rest.RestHelper
import net.liftweb.http.{ContentType, InMemoryResponse, LiftResponse, OutputStreamResponse, Req, S}
import net.liftweb.util.Helpers.tryo
import org.eclipse.rdf4j.common.exception.RDF4JException
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.query.resultio.{QueryResultFormat, QueryResultIO, QueryResultWriter}
import org.eclipse.rdf4j.query.{MalformedQueryException, QueryEvaluationException, QueryInterruptedException}
import org.eclipse.rdf4j.rio.{RDFFormat, Rio, WriterConfig}
import org.eclipse.rdf4j.rio.helpers.BasicWriterSettings

import scala.jdk.OptionConverters.*
import java.io.{ByteArrayOutputStream, OutputStream}
import scala.jdk.CollectionConverters.*

class SparqlRest extends RestHelper with CorsHelper with Loggable {

  import net.enilink.platform.web.rest.Util.*

  val converter = new RDF4JValueConverter(SimpleValueFactory.getInstance)

  def configure(writer: QueryResultWriter): Unit = {
    val config = new WriterConfig
    config.useDefaults
    // there is a incompatibility between the Jackson version included in eniLINK and the Jackson version that is required by RDF4J
    // RDF4J expects the class com.fasterxml.jackson.core.util.DefaultPrettyPrinter.Lf2SpacesIndenter to be public
    config.set(BasicWriterSettings.PRETTY_PRINT, java.lang.Boolean.FALSE)
    writer.setWriterConfig(config)
  }

  /**
   * Handle SPARQL queries against a model set where a model is NOT specified.
   */
  def sparqlQuery(queryStr: String, readableGraphs: URI, resultMimeType: String): Box[LiftResponse] = {
    Globals.contextModelSet.vend.map { ms =>
      val dmFactory = ms.asInstanceOf[IModelSet.Internal].getDataManagerFactory
      val dm = dmFactory.get
      try {
        val defaultGraphs = S.params("default-graph-uri").flatMap { uriStr => tryo(URIs.createURI(uriStr)) }
        val namedGraphs = S.params("named-graph-uri").flatMap { uriStr => tryo(URIs.createURI(uriStr)) }

        dm.createQuery(queryStr, null, true, defaultGraphs *)

        BadRequestResponse()
      } finally {
        dm.close()
      }
    }
  }

  private def toMimeType(ct: ContentType) = ct.theType + '/' + ct.subtype

  /**
   * Handle SPARQL queries against a model.
   */
  def queryModel(queryStr: String, modelUri: URI, req: Req): Box[LiftResponse] = {
    getModel(modelUri).dmap(Full(accessResponse(ModelAccess.missing(req, Globals.contextModelSet.vend.toOption), modelUri)): Box[LiftResponse]) {
      case model@NotAllowedModel(_) => Full(accessResponse(ModelAccess.denial(req), model.getURI))
      case model =>
        try {
          val em = model.getManager
          val query = em.createQuery(queryStr)
          // ensure that resources are not instantiated as KOMMA entities
          if ("(?i)(construct\\s*[{]|describe\\s*[?$])".r.findFirstIn(queryStr).isDefined) {
            query.restrictResultType(null.asInstanceOf[String], classOf[IStatement])
          } else {
            query.restrictResultType(null.asInstanceOf[String], classOf[IValue])
          }

          query.evaluate match {
            case r: ITupleResult[_] =>
              val writerFormat: Option[QueryResultFormat] = if (req.weightedAccept.isEmpty || req.acceptsStarStar) {
                QueryResultIO.getWriterFormatForMIMEType("application/sparql-results+json").toScala
              } else {
                req.weightedAccept.map(ct => QueryResultIO.getWriterFormatForMIMEType(toMimeType(ct)))
                  .find(_.isPresent).map(_.get())
              }

              writerFormat match {
                case Some(format) =>
                  val resultMimeType = format.getDefaultMIMEType
                  // start unit of work here to avoid closing by loan wrapper
                  val ms = model.getModelSet
                  val uow = ms.getUnitOfWork
                  uow.begin()
                  val func = (out: OutputStream) => {
                    try {
                      val format = QueryResultIO.getWriterFormatForMIMEType(resultMimeType).get()
                      val writer = QueryResultIO.createTupleWriter(format, out)
                      configure(writer)
                      writer.startQueryResult(r.getBindingNames)

                      try {
                        r.iterator.asScala.foreach {
                          case bindings: IBindings[_] =>
                            val bindingSet = converter.toRdf4j(bindings)
                            writer.handleSolution(bindingSet)
                          case value: IValue =>
                            // select with only one variable like "select ?s where { ?s ?p ?o }" for which KOMMA returns direct object instances
                            val values = java.util.List.of(value)
                            val bindings: IBindings[IValue] = new IBindings[IValue] {
                              override def get(key: String): IValue = value

                              override def getKeys: java.util.List[String] = r.getBindingNames

                              override def iterator: java.util.Iterator[IValue] = values.iterator.asInstanceOf[java.util.Iterator[IValue]]
                            }
                            writer.handleSolution(converter.toRdf4j(bindings))
                        }
                      } finally {
                        r.close()
                      }

                      writer.endQueryResult()
                    } finally {
                      uow.end()
                    }
                  }

                  Full(OutputStreamResponse(func, -1,
                    ("Content-Type", resultMimeType + "; charset=utf-8") :: responseHeaders,
                    responseCookies, 200))
                case _ =>
                  Full(plainTextResponse(406, "UNSUPPORTED_ACCEPT: The requested result format is not supported."))
              }
            case r: IGraphResult =>
              val writerFormat: Option[RDFFormat] = if (req.weightedAccept.isEmpty || req.acceptsStarStar) {
                Rio.getWriterFormatForMIMEType("text/turtle").toScala
              } else {
                req.weightedAccept.map(ct => Rio.getWriterFormatForMIMEType(toMimeType(ct)))
                  .find(_.isPresent).map(_.get())
              }
              writerFormat match {
                case Some(format) =>
                  val resultMimeType = format.getDefaultMIMEType
                  val ms = model.getModelSet
                  val uow = ms.getUnitOfWork
                  uow.begin()
                  val func = (out: OutputStream) => {
                    try {
                      val writer = ModelUtil.writeData(out, model.getURI.toString, resultMimeType, "UTF-8")
                      writer.visitBegin
                      try {
                        r.iterator.asScala.foreach { stmt => writer.visitStatement(stmt) }
                      } finally {
                        r.close()
                      }
                      writer.visitEnd
                    } finally {
                      uow.end()
                    }
                  }: Unit

                  Full(OutputStreamResponse(func, -1,
                    ("Content-Type", resultMimeType + "; charset=utf-8") :: responseHeaders,
                    responseCookies, 200))
                case _ =>
                  Full(plainTextResponse(406, "UNSUPPORTED_ACCEPT: The requested result format is not supported."))
              }
            case r: IBooleanResult =>
              val writerFormat: Option[QueryResultFormat] = if (req.weightedAccept.isEmpty || req.acceptsStarStar) {
                QueryResultIO.getBooleanParserFormatForMIMEType("application/sparql-results+json").toScala
              } else {
                req.weightedAccept.map(ct => QueryResultIO.getBooleanParserFormatForMIMEType(toMimeType(ct)))
                  .find(_.isPresent).map(_.get())
              }
              writerFormat match {
                case Some(format) =>
                  val resultMimeType = format.getDefaultMIMEType
                  val baos = new ByteArrayOutputStream
                  val writer = QueryResultIO.createBooleanWriter(format, baos)
                  configure(writer)

                  try {
                    val result = r.asBoolean
                    writer.handleBoolean(result)
                  } finally {
                    r.close()
                  }

                  val data = baos.toByteArray
                  Full(InMemoryResponse(data, ("Content-Length", data.length.toString) ::
                    ("Content-Type", resultMimeType + "; charset=utf-8") :: responseHeaders, responseCookies, 200))
                case _ =>
                  Full(plainTextResponse(406, "UNSUPPORTED_ACCEPT: The requested result format is not supported."))
              }
            case r =>
              logger.warn("Unexpected SPARQL query result type: " + r.getClass.getName)
              r.close()
              // unexpected, should not happen
              Full(BadRequestResponse())
          }
        } catch {
          case e: Exception => Full(toResponse(e))
        }
    }
  }

  /**
   * Handle SPARQL updates against a model.
   */
  def updateModel(queryStr: String, modelUri: URI, req: Req): Box[LiftResponse] = {
    getModel(modelUri).dmap(Full(accessResponse(ModelAccess.missing(req, Globals.contextModelSet.vend.toOption), modelUri)): Box[LiftResponse]) {
      case model@NotAllowedModel(_) => Full(accessResponse(ModelAccess.denial(req), model.getURI))
      case model =>
        val em = model.getManager
        try {
          val update = em.createUpdate(queryStr, model.getURI.toString, true)
          update.execute()
          Full(OkResponse())
        } catch {
          case e: Exception => Full(toResponse(e))
        }
    }
  }

  /**
   * Append the exception's message to a base text, null-safe.
   */
  private def withDetail(base: String, t: Throwable): String =
    Option(t.getMessage).filter(_.nonEmpty).map(m => s"$base $m").getOrElse(base)

  /**
   * Convert known exception to appropriate HTTP response.
   */
  def toResponse(e: Exception): LiftResponse = {
    // find first cause that is instanceof of RDF4JException
    var cause: Throwable = e
    while (cause.getCause != null && !cause.isInstanceOf[RDF4JException]) {
      cause = cause.getCause
    }

    cause match {
      case ade: AccessDeniedException =>
        plainTextResponse(403, "FORBIDDEN: " + ade.getMessage)
      case mqe: MalformedQueryException =>
        plainTextResponse(400, "MALFORMED_QUERY: " + mqe.getMessage)
      case qie: QueryInterruptedException =>
        plainTextResponse(503, withDetail("QUERY_TIMEOUT: Query execution exceeded the time limit.", qie))
      case qee: QueryEvaluationException =>
        plainTextResponse(500, withDetail("QUERY_EVALUATION_ERROR: Query evaluation failed.", qee))
      case rdf: RDF4JException =>
        plainTextResponse(500, withDetail("INTERNAL_ERROR: Internal server error.", rdf))
      case _ =>
        plainTextResponse(500, "INTERNAL_ERROR: Internal server error.")
    }
  }

  /** Answers requests for missing or unreadable models in the error format of this service. */
  private def accessResponse(denial: ModelAccess.Denial, modelUri: URI): LiftResponse = denial match {
    case ModelAccess.Denial.Unauthorized =>
      plainTextResponse(401, "UNAUTHORIZED: Log in to access model " + modelUri + ".", List(ModelAccess.AuthenticateChallenge))
    case ModelAccess.Denial.NotFound => plainTextResponse(404, "MODEL_NOT_FOUND: No model found for the given identifier.")
    case ModelAccess.Denial.Forbidden => plainTextResponse(403, "FORBIDDEN: You don't have permissions to access " + modelUri + ".")
    case other => ModelAccess.response(other, modelUri, responseHeaders)
  }

  private def plainTextResponse(status: Int, message: String, headers: List[(String, String)] = Nil): LiftResponse = {
    InMemoryResponse(message.getBytes("UTF-8"), "Content-Type" -> "text/plain; charset=utf-8" :: headers ::: responseHeaders, responseCookies, status)
  }

  private def withModelUri(f: URI => Box[LiftResponse]): Box[LiftResponse] = {
    S.param("model").filter(_.nonEmpty) match {
      case Full(modelName) =>
        // try/catch is scoped to URI parsing only; f(uri) runs outside it
        val uriOpt = try {
          val uri = URIs.createURI(modelName)
          if (uri.isRelative) None else Some(uri)
        } catch {
          case _: Exception => None
        }
        uriOpt match {
          case Some(uri) => f(uri)
          case None => Full(plainTextResponse(404, "MODEL_NOT_FOUND: No model found for the given identifier."))
        }
      case _ => Full(plainTextResponse(400, "MISSING_MODEL: The required parameter 'model' is missing."))
    }
  }

  serve("sparql" :: Nil prefix {
    case Nil Options _ => OkResponse()
    case Nil Get req =>
      S.param("query").filter(_.nonEmpty) match {
        case Full(query) =>
          withModelUri { modelUri =>
            queryModel(query, modelUri, req)
          }
        case _ => Full(plainTextResponse(400, "MISSING_QUERY: The required parameter 'query' is missing."))
      }

    // Both 'query' and 'update' present: ambiguous request shape / Conflicting Parameters
    case Nil Post req if S.param("query").isDefined && S.param("update").isDefined =>
      Full(plainTextResponse(400, "CONFLICTING_PARAMETERS: 'query' and 'update' cannot be combined in the same request."))

    case Nil Post req if S.param("query").isDefined =>
      S.param("query").filter(_.nonEmpty) match {
        case Full(q) =>
          withModelUri { modelUri =>
            queryModel(q, modelUri, req)
          }
        case _ => Full(plainTextResponse(400, "MISSING_QUERY: The required parameter 'query' is missing."))
      }

    case Nil Post req if req.contentType.exists(_ == "application/sparql-query") =>
      req.body.filter(_.nonEmpty) match {
        case Full(queryData) =>
          withModelUri { modelUri =>
            queryModel(new String(queryData, "UTF-8"), modelUri, req)
          }
        case _ => Full(plainTextResponse(400, "MISSING_QUERY: The request body is empty. Expected a SPARQL query."))
      }

    case Nil Post req if S.param("update").isDefined =>
      S.param("update").filter(_.nonEmpty) match {
        case Full(u) =>
          withModelUri { modelUri =>
            updateModel(u, modelUri, req)
          }
        case _ => Full(plainTextResponse(400, "MISSING_UPDATE: The required parameter 'update' is missing."))
      }

    case Nil Post req if req.contentType.exists(_ == "application/sparql-update") =>
      req.body.filter(_.nonEmpty) match {
        case Full(updateData) =>
          withModelUri { modelUri =>
            updateModel(new String(updateData, "UTF-8"), modelUri, req)
          }
        case _ => Full(plainTextResponse(400, "MISSING_UPDATE: The request body is empty. Expected a SPARQL update."))
      }

    // Fallback: no recognized parameter or content type.
    case Nil Post _ => Full(plainTextResponse(400, "INVALID_QUERY_REQUEST: The query request structure is invalid."))
  })
}