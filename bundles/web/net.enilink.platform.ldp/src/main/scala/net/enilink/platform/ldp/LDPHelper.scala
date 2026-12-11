package net.enilink.platform.ldp

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Comparator

import javax.xml.datatype.XMLGregorianCalendar
import net.enilink.komma.core._
import net.enilink.komma.model.{IModel, ModelUtil}
import net.enilink.platform.ldp.config._
import net.enilink.platform.ldp.impl.OperationResponse
import net.enilink.platform.lift.rest.FileService
import net.enilink.platform.lift.util.Globals
import net.enilink.platform.web.rest.ModelsRest
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.rdfs.RDFS
import net.enilink.vocab.xmlschema.XMLSCHEMA
import net.liftweb.common.Box.option2Box
import net.liftweb.common.{Box, _}
import net.liftweb.http.provider.HTTPCookie
import net.liftweb.http.rest.RestHelper
import net.liftweb.http.{ContentType, InMemoryResponse, LiftResponse, NotFoundResponse, OutputStreamResponse, PlainTextResponse, Req}
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.rio.Rio

import scala.collection.mutable.ListBuffer
import scala.util.Using
import scala.jdk.CollectionConverters._

/**
 * Linked Data Platform (LDP) endpoint support.
 *
 * @see http://www.w3.org/TR/ldp/
 */
class LDPHelper extends RestHelper {

  val SLUG = "Slug"
  val LINK = "Link"
  val PREFER = "Prefer"
  val DEFAULT_NAME = "resource"

  //FIXME make this configurable as error pages
  val constrainedLink = """<https://www.w3.org/TR/ldp/>;rel="http://www.w3.org/ns/ldp#constrainedBy" """
  val constraintHeader: List[(String, String)] = ("Link", constrainedLink) :: Nil
  val MIME_TURTLE: (String, String) = ("text", "turtle")
  val MIME_JSONLD: (String, String) = ("application", "ld+json")
  val FOAF_PRIMARY_TOPIC: URI = URIs.createURI("http://xmlns.com/foaf/0.1/primaryTopic")
  //modification time threshold in ms. the resource considered remain the same if two modifications take place within this time window
  // FIXME add this parameter to configurations
  val TIME_SLOT = 60000

  var createNewFromPut = false // to know if the new created resource from POST or PUT

  // turtle/json-ld distinction is made by tjSel and using the Convertible in cvt below
  // FIXME: support LDP without extra prefix, on requests for plain resource URIs with no other match
  def register(path: String, uri: URI, config: BasicContainerHandler): Unit = {
    val handler: BasicContainerHandler = if (null != config) config else new BasicContainerHandler(path);
    serveTj {
      // use backticks to match on path's value
      case Options(`path` :: refs, req) => getOptions(refs, req)
      case Head(`path` :: refs, req) => getContent(refs, req, uri)
      case Get(`path` :: refs, req) => getContent(refs, req, uri)
      case Post(`path` :: refs, req) => createNewFromPut = false; createContent(refs, req, uri, handler, fromPut = false)
      case Patch(`path` :: refs, req) => updateContent(refs, req, uri, handler, partial = true)
      case Put(`path` :: refs, req) => updateContent(refs, req, uri, handler, partial = false)
      case Delete(`path` :: refs, req) => deleteContent(refs, req, uri, handler)
    }
  }

  trait Convertible {
    def toTurtle: Box[(Int, OutputStream, String, List[(String, String)])]

    def toJsonLd: Box[(Int, OutputStream, String, List[(String, String)])]
  }

  protected def getOptions(refs: List[String], req: Req): Box[Convertible] = {
    Full(new OptionNoContent)
  }

  class OptionNoContent extends Convertible {
    def noContent: Box[(Int, OutputStream, String, List[(String, String)])] =
      Full(0, new ByteArrayOutputStream, "", ("Allow" -> "OPTIONS, HEAD, GET, POST, PUT, PATCH") :: ("Accept-Post" -> "*/*") :: ("Accept-Patch" -> "text/ldpatch") :: Nil)

    override def toTurtle: Box[(Int, OutputStream, String, List[(String, String)])] = noContent

    override def toJsonLd: Box[(Int, OutputStream, String, List[(String, String)])] = noContent
  }

  class UpdateResponse(location: String, typ: URI) extends Convertible {
    def noContent: Box[(Int, OutputStream, String, List[(String, String)])] = {
      val relTypes = ListBuffer[IReference]() ++= List(typ)
      val header = if (location.nonEmpty)
        ("Location" -> location) :: linkHeader(relTypes.sortBy(_.toString))
      else linkHeader(relTypes.sortBy(_.toString))
      Full(0, new ByteArrayOutputStream, "", header)
    }

    override def toTurtle: Box[(Int, OutputStream, String, List[(String, String)])] = noContent

    override def toJsonLd: Box[(Int, OutputStream, String, List[(String, String)])] = noContent
  }

  case class FailedResponse(code: Int, msg: String, headers: List[(String, String)]) extends Convertible {
    override def toTurtle: Box[(Int, OutputStream, String, List[(String, String)])] = Failure(msg, Empty, Empty): Box[(Int, OutputStream, String, List[(String, String)])]

    override def toJsonLd: Box[(Int, OutputStream, String, List[(String, String)])] = Failure(msg, Empty, Empty): Box[(Int, OutputStream, String, List[(String, String)])]
  }

  def unrecognizedResource(resourceUri: String): Box[Convertible] = {
    val msg = s"not recognized as Resource: ${resourceUri}, try ${resourceUri}/ "
    Full(FailedResponse(404, msg, computeLinkHeader(LDP.TYPE_RDFSOURCE :: Nil)))
  }

  def updateRoot(req: Req, uri: URI, config: BasicContainerHandler, partial: Boolean): Box[Convertible] = {
    val typelinks = computeLinkHeader(LDP.TYPE_RESOURCE :: LDP.TYPE_BASICCONTAINER :: Nil)
    if (!config.isModifyable)
      Full(FailedResponse(428, "container configured not modifiable", typelinks))
    else findModel(uri).flatMap(m => {
      val manager = m.getManager
      if (manager.hasMatch(uri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
        if (partial) {
          patchUpdate(req, typelinks, uri, LDP.TYPE_BASICCONTAINER, m, config)
        } else {
          update(req, typelinks, uri, LDP.TYPE_BASICCONTAINER, m, config) match {
            case Full(opRes: OperationResponse) if !opRes.hasError => Full(new UpdateResponse(uri.toString, LDP.TYPE_BASICCONTAINER))
            case Full(opRes: OperationResponse) if opRes.hasError => Full(FailedResponse(opRes.code(), opRes.msg(), typelinks))
            case _ => Full(FailedResponse(OperationResponse.IF_MATCH_MISSING, "Missing If-Mach Header (avoid mid-air change ", typelinks))
          }
        }
      } else
        Full(FailedResponse(OperationResponse.PRECONDITION_FAILED, "root container should be Basic Container but found another type", typelinks))
    })
  }

  //confirm specifications to allow creating new resource with PUT for certain cases
  def computeResourceType(resourceUri: URI, req: Req): Box[(URI, List[(String, String)], IModel)] = {
    findModel(resourceUri).flatMap { m =>
      val manager = m.getManager
      var typelinks: List[(String, String)] = Nil
      var typ: URI = null
      if (manager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
        typelinks = computeLinkHeader(LDP.TYPE_RESOURCE :: LDP.TYPE_BASICCONTAINER :: Nil)
        typ = LDP.TYPE_BASICCONTAINER
      } else if (manager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_DIRECTCONTAINER)) {
        typelinks = computeLinkHeader(LDP.TYPE_RESOURCE :: LDP.TYPE_DIRECTCONTAINER :: Nil)
        typ = LDP.TYPE_DIRECTCONTAINER
      } else if (manager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_RDFSOURCE)) {
        typelinks = computeLinkHeader(LDP.TYPE_RDFSOURCE :: Nil)
        typ = LDP.TYPE_RDFSOURCE
      } else if (manager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)) {
        // FIXME: is configuration model here also needed ?
        typelinks = computeLinkHeader(LDP.TYPE_RESOURCE :: LDP.TYPE_NONRDFSOURCE :: Nil)
        typ = LDP.TYPE_NONRDFSOURCE
      }
      typ match {
        case null => Empty
        case _ => Full((typ, typelinks, m))
      }
    }
  }

  // HEAD or GET
  protected def getContent(refs: List[String], req: Req, uri: URI): Box[Convertible] = {
    val requestUri = URIs.createURI(req.request.url)
    val preferences = req.header(PREFER)
    val content: Box[ContainerContent] = refs match {
      case Nil => Empty
      case "index" :: Nil =>
        findModel(uri).flatMap { m =>
          if (m.getManager.hasMatch(uri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
            val content = getContainerContent(uri, classOf[LdpBasicContainer], m, preferences)
            if (uri != requestUri && !content.isEmpty) {
              content.describe(requestUri, uri)
            }
            Full(content)
          } else {
            Empty
          }
        }
      case path@_ =>
        try {
          val resourceUri = URIs.createURI(req.request.url.replace(req.hostAndPath + "/", uri.trimSegments(2).toString))
          // FIXME: assumption: resource is contained in model using the same URI
          findModel(resourceUri).flatMap { m =>
            var content: ContainerContent = null
            if (m.getManager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_DIRECTCONTAINER)) {
              content = getContainerContent(resourceUri, classOf[LdpDirectContainer], m, preferences)
            } else if (m.getManager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
              content = getContainerContent(resourceUri, classOf[LdpBasicContainer], m, preferences)
            } else if (m.getManager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_RDFSOURCE)) {
              content = getContainerContent(resourceUri, classOf[LdpRdfSource], m, preferences)
            } else if (m.getManager.hasMatch(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)) {
              content = getNoneRdfContent(m, resourceUri)
            }
            // the requested LDP resource is a document about the resource found under a different URI
            if (resourceUri != requestUri && content != null && !content.isEmpty) {
              content.describe(requestUri, resourceUri)
            }
            if (content == null || content.isEmpty) Empty
            else Full(content)
          }

        } catch {
          case e: Exception => {
            e.printStackTrace()
            Failure(e.getMessage, Some(e), Empty)
          }
        }
    }
    content match {
      case c@Full(content) => c
      case f@Failure(msg, _, _) => f ~> 500 // something happened, return a 500 status (lift defaults to 404 here)
      case _ => Empty ~> 404
    }
  }

  // PUT, Patch
  protected def updateContent(refs: List[String], req: Req, uri: URI, config: BasicContainerHandler, partial: Boolean): Box[Convertible] = {
    val response: Box[Convertible] = refs match {
      case Nil =>
        unrecognizedResource(req.uri)
      case "index" :: Nil =>
        updateRoot(req, uri, config, partial)
      case path@_ =>
        val resourceUri = URIs.createURI(req.request.url.replace(req.hostAndPath + "/", uri.trimSegments(2).toString))
        val handler = getHandler(path, config)
        if (!handler.isModifyable) {
          val typelinks = computeLinkHeader(handler.getAssignedTo :: Nil)
          Full(FailedResponse(OperationResponse.PRECONDITION_FAILED, "resource configured not modifiable", typelinks))
        }
        computeResourceType(resourceUri, req) match {
          case Full((typ, typeLinks, m)) => if (partial) {
            patchUpdate(req, typeLinks, resourceUri, typ, m, handler)
          } else {
            update(req, typeLinks, resourceUri, typ, m, handler) match {
              case Full(opRes: OperationResponse) if !opRes.hasError => Full(new UpdateResponse(resourceUri.toString, typ))
              case Full(opRes: OperationResponse) if opRes.hasError => println("operation resp err: " + opRes.msg()); Full(FailedResponse(opRes.code(), opRes.msg(), typeLinks))
              case _ => Full(FailedResponse(OperationResponse.IF_MATCH_MISSING, "missing If-Match header", typeLinks))
            }
          }
          //allow to create new Resource if not exist and uri is not reused
          case _ => req.body.flatMap { b =>
            val bdy = new String(b)
            if (!(bdy.contains("@base") && bdy.contains(resourceUri.toString))) {
              createNewFromPut = true
              createContent(refs, req, resourceUri, config, true)
            }
            else
              Full(FailedResponse(OperationResponse.IF_MATCH_MISSING, "missing If-Match header", constraintHeader))
          }
        }
    }
    response match {
      case c@Full(content) => c
      case f@Failure(msg, _, _) => f ~> 500
      case _ => Empty
    }
  }

  // DELETE
  protected def deleteContent(refs: List[String], req: Req, uri: URI, config: BasicContainerHandler): Box[Convertible] = {

    val response: Box[Convertible] = refs match {
      case Nil => Empty
      case "index" :: Nil =>
        // deleting root container means deleting it's contents only
        findModel(uri).flatMap { m =>
          if (m.getManager.hasMatch(uri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
            val c = m.getManager.find(uri, classOf[LdpBasicContainer])
            if (config.isDeletable) {
              c.contains(new java.util.HashSet)
              Full(new UpdateResponse("", LDP.TYPE_BASICCONTAINER))
            } else
              Full(FailedResponse(422, "container configured not deletable", ("Link", constrainedLink) :: Nil))
          } else {
            Full(FailedResponse(422, "root container should be of type Basic, but found another type", ("Link", constrainedLink) :: Nil))
          }

        }
      case path@_ => try {

        val requestedUri = URIs.createURI(req.request.url.replace(req.hostAndPath + "/", uri.trimSegments(2).toString))
        findModel(requestedUri).flatMap(m => {
          val manager = m.getManager
          val res = manager.findRestricted(requestedUri, classOf[LdpRdfSource])
          val handler = getHandler(path, config)
          // remove resource from it's container if exists
          val container = res.getContainer
          val resourceUri =
            if (requestedUri.toString.endsWith("/")) requestedUri.trimSegments(1) else requestedUri
          if (handler.isDeletable) {
            // the binary content of non-RDF resources is not deleted from the file store:
            // identical content is stored only once and may be referenced by other resources
            transactional(m) {
              // content that nothing else in the model refers to can't be accessed through the model anymore,
              // which is decided before the resource is removed
              Attachments.detachUnreferenced(m, Attachments.contentOf(m, requestedUri), _.getSubject == requestedUri)
              manager.removeRecursive(requestedUri, true)
            }
            if (res.getURI == requestedUri) new ModelsRest().deleteModel(null, requestedUri)
            val parent = parentUri(requestedUri)
            if (parent.isDefined)
              findModel(parent.get).foreach(m => m.getManager.removeRecursive(res.getURI, true))
            // binary resources created before they were added to their container have none
            Option(container).foreach(c => findModel(c.getURI).map(m => m.getManager.removeRecursive(resourceUri, true)))
            Full(new UpdateResponse("", LDP.TYPE_RESOURCE))
          } else
            Full(FailedResponse(422, "container configured not deletable", ("Link", constrainedLink) :: Nil))
        })
      } catch {
        case e: Exception => Failure(e.getMessage, Some(e), Empty)
      }
    }

    response match {
      case c@Full(content) => c
      case f@Failure(msg, _, _) => f ~> 400
      case _ => Empty
    }
  }

  /**
   * A URI for a new member of the container that isn't in use: the segment with a random suffix. LDP servers
   * should not reuse URIs, even those of deleted resources, which a counter or the plain segment can't ensure
   * since nothing is left of deleted resources.
   */
  protected def newMemberUri(container: URI, segment: String, m: IModel): URI =
    Iterator.continually {
      container.appendLocalPart(segment + "-" + f"${java.util.concurrent.ThreadLocalRandom.current.nextInt()}%08x")
    }.find(uri => !isInUse(uri, m)).get

  /** Tests if a URI is used as a resource in the model or as a model of the model set. */
  protected def isInUse(uri: URI, m: IModel): Boolean = {
    val manager = m.getManager
    manager.hasMatch(uri, null, null) || manager.hasMatch(null, null, uri) ||
      Option(m.getModelSet.getModel(uri, false)).isDefined
  }

  /**
   * Turns a name into a URI segment: accents are removed and all other characters except `A-Z a-z 0-9 - _ .`
   * are replaced with `-`.
   */
  protected def uriSegment(name: String): String =
    java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
      .replaceAll("[^A-Za-z0-9-_.]", "-")

  // POST
  protected def createContent(refs: List[String], req: Req, uri: URI, config: BasicContainerHandler, fromPut: Boolean): Box[Convertible] = {
    val defaultName = if (fromPut) {
      uri.localPart()
    } else {
      DEFAULT_NAME
    }

    // Slug headers are percent-encoded UTF-8 (RFC 5023)
    val slug = req.header(SLUG).toOption.map(FileService.decodeSlug)

    val segment = uriSegment(slug.getOrElse(defaultName))

    // the readable name of a binary resource, the URI only keeps the ASCII letters of it
    def requestedFileName = slug.flatMap(FileService.cleanFileName).getOrElse(segment)

    // the container that the new Resource will be added to it
    def requestedUri = if (fromPut) {
      uri.trimSegments(1).appendSegment("")
    } else {
      URIs.createURI(req.request.url.replace(req.hostAndPath + "/", uri.trimSegments(2).toString))
    }

    def createNoneRdfResource(binaryBody: Array[Byte], container: URI, resourceUri: URI, model: IModel, conf: RdfResourceHandler): Boolean = {
      Globals.fileStore.make.map { fs =>
        val mimeType = req.contentType.openOr("application/octet-stream")
        val fileName = requestedFileName
        val fsKey = fs.store(binaryBody)

        def addResource(resourceModel: IModel): Unit = {
          // the content may only be served through models that it is attached to
          Attachments.attach(resourceModel, fsKey, mimeType, fileName, binaryBody.length, directly = false)
          //add server-managed properties
          //FIXME use mapping
          resourceModel.getManager.add(List(
            new Statement(resourceUri, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
            new Statement(resourceUri, DCTERMS.DCTERMS_PROPERTY_CREATED, new Literal(Instant.now.toString, XMLSCHEMA.TYPE_DATETIME)),
            new Statement(resourceUri, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, URIs.createURI(s"""blobs:$fsKey""")),
            new Statement(resourceUri, DCTERMS.DCTERMS_PROPERTY_TITLE, fileName),
            new Statement(resourceUri, RDFS.PROPERTY_LABEL, fileName),
            new Statement(resourceUri, DCTERMS.DCTERMS_PROPERTY_FORMAT, mimeType)
          ).asJava)
        }

        // like RDF resources, the new resource is contained in the container it was posted to
        val containment = new Statement(container, LDP.PROPERTY_CONTAINS, resourceUri)
        if (!conf.isSeparateModel) {
          // one transaction, so that nothing is left behind if any change is denied
          transactional(model) {
            addResource(model)
            model.getManager.add(containment)
          }
        } else {
          // the containment is added first, so that the model is only created if the container may be changed
          transactional(model)(model.getManager.add(containment))
          val modelSet = model.getModelSet
          val resourceModel = modelSet.createModel(resourceUri)
          try {
            resourceModel.setLoaded(true)
            transactional(resourceModel)(addResource(resourceModel))
          } catch {
            case e: Throwable =>
              // undo the previous steps, the model is still empty
              try {
                resourceModel.unload()
                modelSet.getModels.remove(resourceModel)
                modelSet.getMetaDataManager.remove(resourceModel)
                transactional(model)(model.getManager.remove(containment))
              } catch {
                case undo: Throwable => e.addSuppressed(undo)
              }
              throw e
          }
        }
        true
      }.openOr(false)
    }

    def createRdfResource[C <: LdpContainer, RH <: RdfResourceHandler, CH <: ContainerHandler](container: C, m: IModel, resConf: RH, containerConf: CH): Box[Convertible] = {
      // PUT creates the resource under the requested URI, POST under a new one
      val resourceUri =
        if (fromPut) container.getURI.appendLocalPart(segment)
        else newMemberUri(container.getURI, segment, m)
      getBodyEntity(req, resourceUri.toString) match {
        case Left(rdf) =>
          val body = new ReqBodyHelper(rdf, resourceUri)
          val resourceType = ReqBodyHelper.resourceType(req.header(LINK).openOr(null))
          val result = container.createResource(m, resourceType, resConf, containerConf, body)
          if (!result.hasError) {
            Full(new UpdateResponse(resourceUri.toString, resourceType))
          } else {
            Full(FailedResponse(result.code(), result.msg(), constraintHeader))
          }
        case Right(Full(noneRdfContent)) if noneRdfContent.length > 0 =>
          if (createNoneRdfResource(noneRdfContent, container.getURI, resourceUri, m, resConf)) {
            Full(new UpdateResponse(resourceUri.toString, LDP.TYPE_NONRDFSOURCE))
          } else {
            Full(FailedResponse(500, "failed to create resource", constraintHeader))
          }
        case Right(_) =>
          Full(FailedResponse(400, "invalid request body", constraintHeader))
      }
    }

    val response: Box[Convertible] = refs match {
      //root container can only be  basic
      case Nil => Empty
      case "index" :: Nil => {
        //val constraintHeader =("Link", constrainedLink) :: Nil
        findModel(uri).flatMap(m =>
          if (config.isCreatable && m.getManager.hasMatch(uri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
            val handler = config.getContainsHandler
            val container = m.getManager.findRestricted(uri, classOf[LdpBasicContainer])
            createRdfResource(container, m, handler, config)
          } else Full(FailedResponse(412, "root container should be of type basic and configured to be creatable", constraintHeader)))
      }

      case path@_ => {
        findModel(requestedUri).flatMap(m => {
          if (m.getManager.hasMatch(requestedUri, RDF.PROPERTY_TYPE, LDP.TYPE_BASICCONTAINER)) {
            val bc = m.getManager.findRestricted(requestedUri, classOf[LdpBasicContainer])
            val conf = getHandler(path, config) match {
              case ch: ContainerHandler => ch
              case _ => new BasicContainerHandler("")
            }
            val handler = conf.getContainsHandler
            createRdfResource(bc, m, handler, conf)
          } else if (m.getManager.hasMatch(requestedUri, RDF.PROPERTY_TYPE, LDP.TYPE_DIRECTCONTAINER)) {
            //container handler
            val conf = getHandler(path, config) match {
              case dch: DirectContainerHandler => dch
              case _ => println("WARNING: using default DC handler because no container handler found for req=" + requestedUri); new DirectContainerHandler
            }
            //resource handler
            val handler = conf.getContainsHandler
            val c = m.getManager.findRestricted(requestedUri, classOf[LdpDirectContainer])
            createRdfResource(c, m, handler, conf)
          } // TODO add support for indirect containers
          //LDPR and LDPNR don't accept POST (only containers do )
          else {
            Full(new FailedResponse(412, "none container resource shouldn't accept POST request", constraintHeader))
          }
        })
      }
    }
    response match {
      case c@Full(content) => c
      case f@Failure(msg, _, _) => f
      case _ => Empty
    }
  }

  def getBodyEntity(req: Req, base: String): Either[Model, Box[Array[Byte]]] = {
    val rdfFormat = Rio.getParserFormatForMIMEType(
      req.request.contentType.openOr(MIME_TURTLE._1 + "/" + MIME_TURTLE._2))
    if (rdfFormat.isPresent)
      Left(Rio.parse(req.request.inputStream, base, rdfFormat.get))
    else
      Right(req.body)
  }

  def getHandler(path: List[String], config: Handler): Handler = {
    if (config == null) new RdfResourceHandler
    else if (path.isEmpty || path.tail.isEmpty) config
    else config match {
      case c: ContainerHandler => getHandler(path.tail, c.getContainsHandler)
      case r: RdfResourceHandler =>
        if (r.getDirectContainerHandler != null) getHandler(path.tail, r.getDirectContainerHandler)
        else new RdfResourceHandler
    }
  }

  def parentUri(requestedUri: URI): Option[URI] =
    if (requestedUri.segmentCount > 1 && requestedUri.toString.endsWith("/"))
      Some(requestedUri.trimSegments(2).appendSegment(""))
    else if (requestedUri.segmentCount > 0)
      Some(requestedUri.trimSegments(1).appendSegment(""))
    else None

  /**
   * Comparator for IStatements that orders according to S, P, O.
   */
  object StatementComparator extends Comparator[IStatement] {
    def compare(s1: IStatement, s2: IStatement): Int = {
      val sc = s1.getSubject.toString.compareTo(s2.getSubject.toString)
      val pc = s1.getPredicate.toString.compareTo(s2.getPredicate.toString)
      // weight for rdf:type, enforce it being up front
      val pw = if (s1.getPredicate == RDF.PROPERTY_TYPE || s2.getPredicate == RDF.PROPERTY_TYPE) 3 else 1
      val oc = s1.getObject.toString.compareTo(s2.getObject.toString)
      1000000 * sc + 1000 * pc * pw + oc
    }
  }

  /**
   * Return the model, if any, matching the longest part of the given URI.
   */
  protected def findModel(uri: URI): Box[IModel] = {
    var result: Box[IModel] = Empty
    var candidateUri = uri.trimFragment().appendSegment("")
    var done = false
    while (!done) {
      result = Globals.contextModelSet.vend.flatMap { ms =>
        // try to get the model from the model set
        try {
          Box.legacyNullTest(ms.getModel(candidateUri, false))
        } catch {
          case e: Exception => Empty
        }
      }
      if (!result.isEmpty)
        done = true
      else if (candidateUri.segmentCount() > 0) {
        // consider
        if (candidateUri.toString.endsWith("/"))
          candidateUri = candidateUri.trimSegments(1)
        else candidateUri = candidateUri.trimSegments(1).appendSegment("")
      } // FIXME: for URNs, segments and path-separators do not work, trim the trailing slash, if any
      else if (candidateUri.toString.endsWith("/"))
        candidateUri = URIs.createURI(candidateUri.toString.substring(0, candidateUri.toString.length() - 1))
      else
        done = true
    }
    result
  }

  def headerMatch(reqTag: String, requestUri: URI, typ: URI, m: IModel): Box[Boolean] = {
    if (null == reqTag || reqTag.isEmpty) Empty
    else {
      val content: ContainerContent = typ match {
        case LDP.TYPE_BASICCONTAINER => getContainerContent(requestUri, classOf[LdpBasicContainer], m, Empty)
        case LDP.TYPE_DIRECTCONTAINER => getContainerContent(requestUri, classOf[LdpDirectContainer], m, Empty)
        case LDP.TYPE_NONRDFSOURCE => getNoneRdfContent(m, requestUri)
        case _ => getContainerContent(requestUri, classOf[LdpRdfSource], m, Empty)
      }
      //FIXME create new Resource (LDP Server MAY allow the creation of new resources using HTTP PUT
      content.generate(MIME_TURTLE) match {
        case Full((size, _, _, _)) =>
          val sEtag = generateETag(size)
          val sEtags = sEtag.split("-")
          val cEtags = reqTag.split("-")
          if (cEtags.length != 2 || sEtags.length != 2) Full(false)
          else if (cEtags(0) == sEtags(0) || cEtags(1) == sEtags(1)) Full(true)
          else content.fileKey match {
            case Some(key) => Full(true)
            case _ => Full(false)
            //                  Globals.fileStore.make.map{fs =>
            //                  val s = fs.openStream(key).read()
            //                  if(s==cEtags(1)) true
            //                  else false
            //                }
          }
        case _ => Full(false)
      }
    }
  }

  def computeLinkHeader(links: List[URI]): List[(String, String)] = {
    val typeLink = linkHeader(links)
    ("Link", typeLink.head._2 + " ," + constrainedLink) :: Nil
  }

  def getResourceObject(manager: IEntityManager, resourceUri: URI, resourceType: URI): LdpRdfSource = {
    resourceType match {
      case LDP.TYPE_BASICCONTAINER => manager.findRestricted(resourceUri, classOf[LdpBasicContainer])
      case LDP.TYPE_DIRECTCONTAINER => manager.findRestricted(resourceUri, classOf[LdpDirectContainer])
      case LDP.TYPE_RDFSOURCE => manager.findRestricted(resourceUri, classOf[LdpRdfSource])
    }
  }

  def update(req: Req, typelinks: List[(String, String)], resourceUri: URI, resourceType: URI, m: IModel, config: Handler): Box[OperationResponse] = {
    headerMatch(req.header("If-Match").openOr(""), resourceUri, resourceType, m) match {
      case Full(true) =>
        getBodyEntity(req, resourceUri.toString) match {
          case Left(rdfBody) =>
            val body = new ReqBodyHelper(rdfBody, resourceUri)
            val manager = m.getManager
            val res = getResourceObject(manager, resourceUri, resourceType)
            Full(res.update(body, config))
          case Right(Full(bin)) =>
            val res = m.getManager.findRestricted(resourceUri, classOf[LdpNoneRdfSource])
            if (res.format() != req.contentType.openOr("application/octet-stream")) {
              Full(new OperationResponse(OperationResponse.PRECONDITION_FAILED, "RDF Resource can not be replaced with binary object"))
            }
            else {
              // resources that weren't created through LDP may have no title
              val fileName = Option(res.fileName()).getOrElse(uriSegment(resourceUri.localPart()))
              Globals.fileStore.make.map { fs => {
                // the previous content stays in the file store since it may be referenced by other resources
                val fk = fs.store(bin)
                val blob = URIs.createURI(s"""blobs:$fk""")
                val format = req.contentType.openOr("application/octet-stream")
                transactional(m) {
                  // like after DELETE, previous content that nothing else refers to isn't accessible anymore, which
                  // is decided before the content of the resource is replaced
                  Attachments.detachUnreferenced(m, Attachments.contentOf(m, resourceUri).filter(_ != blob),
                    s => s.getSubject == resourceUri && s.getPredicate == DCTERMS.DCTERMS_PROPERTY_IDENTIFIER)
                  // the content may only be served through models that it is attached to
                  Attachments.attach(m, fk, format, fileName, bin.length, directly = false)
                  res.fileName(fileName)
                  res.identifier(blob)
                  res.format(format)
                }
                new OperationResponse()
              }
              }
            }
          case Right(Empty) =>
            Full(new OperationResponse(OperationResponse.BAD_REQ, "Empty request body"))
          case Right(Failure(msg, _, _)) =>
            Full(new OperationResponse(OperationResponse.BAD_REQ, s"Failed to parse request body: $msg"))
        }
      case Full(false) => Full(new OperationResponse(OperationResponse.PRECONDITION_FAILED, "IF-MATCH Avoiding mid-air collisions"))
      case Failure(msg, _, _) => Full(new OperationResponse(OperationResponse.IF_MATCH_MISSING, msg))
      case _ => Empty
    }
  }

  def patchUpdate(req: Req, typelinks: List[(String, String)], resourceUri: URI, resourceType: URI, m: IModel, config: Handler): Box[Convertible] = {
    println("processing patchUpdate..")
    headerMatch(req.header("If-Match").openOr(""), resourceUri, resourceType, m) match {
      case Full(true) =>
        val in = req.request.inputStream
        val ldpach = ReqBodyHelper.parseLdPatch(in)
        val res = m.getManager.findRestricted(resourceUri, classOf[LdpRdfSource])
        val result = res.updatePartially(ldpach)
        if (!result.hasError) {
          println(result.msg())
          Full(new UpdateResponse(resourceUri.toString, resourceType))
        } else Full(FailedResponse(result.code(), result.msg(), typelinks))
      case Full(false) => Full(FailedResponse(412, "IF-MATCH Avoiding mid-air collisions ", typelinks))
      case Empty => Full(FailedResponse(428, "", typelinks))
      case Failure(msg, _, _) => Full(FailedResponse(428, msg, typelinks))
    }
  }

  /**
   * Helper class to output the statements in the requested MIME type.
   */
  class ContainerContent(statements: List[IStatement], baseURI: String) extends Convertible {

    val stmts: ListBuffer[IStatement] = ListBuffer[IStatement]() ++= statements.toList
    val relTypes: ListBuffer[IReference] = ListBuffer[IReference]() += LDP.TYPE_RESOURCE
    var preference: String = ""
    /** The resource described by this LDP resource if it is served under a different URI. */
    var topic: Option[URI] = None

    override def toTurtle: Box[(Int, OutputStream, String, List[(String, String)])] =
      if (relTypes.contains(LDP.TYPE_NONRDFSOURCE)) generateNoneRdf(MIME_TURTLE)
      else generate(MIME_TURTLE)

    override def toJsonLd: Box[(Int, OutputStream, String, List[(String, String)])] =
      if (relTypes.contains(LDP.TYPE_NONRDFSOURCE)) generateNoneRdf(MIME_JSONLD)
      else generate(MIME_JSONLD)

    def +=(st: IStatement): stmts.type = {
      stmts += st
    }

    def ++=(st: Iterable[IStatement]): stmts.type = {
      stmts ++= st
    }

    def ++=(st: java.util.Set[IStatement]): stmts.type = {
      stmts ++= st.asScala
    }

    def addRelType(relType: IReference): relTypes.type = {
      def add(t: IReference): Unit = if (!relTypes.contains(t)) relTypes += t

      if (relType != LDP.TYPE_NONRDFSOURCE) add(LDP.TYPE_RDFSOURCE)
      add(relType)
      relTypes
    }

    /**
     * Mark this LDP resource (the document) as being about the given topic, e.g. a model or a resource
     * whose IRI differs from the request URL. Uses foaf:primaryTopic and the "describes" link relation (RFC 6892)
     * instead of owl:sameAs, which would make the document and the described resource identical.
     */
    def describe(document: URI, topic: URI): Unit = {
      stmts += new Statement(document, FOAF_PRIMARY_TOPIC, topic)
      this.topic = Some(topic)
    }

    /** Link header with the LDP types and the described topic, if any. */
    def linkHeaders: List[(String, String)] = {
      val types = linkHeader(relTypes.sortBy(_.toString))
      topic.fold(types)(t => addLink(types, s"""<$t>; rel="describes""""))
    }

    def applyPreference(pref: String): Unit = {
      preference = pref
    }

    def isEmpty: Boolean = 0 == stmts.size

    /**
     * The key of the content of a non-RDF resource. It is only taken from `blobs:` URIs, since only those are
     * checked for an attachment to the model by [[getNoneRdfContent]].
     */
    def fileKey: Option[String] = stmts.filter(_.getPredicate == DCTERMS.DCTERMS_PROPERTY_IDENTIFIER)
      .map(_.getObject).collect { case r: IReference => r }.flatMap(Attachments.keyOf).sorted.headOption

    /** The file name of a non-RDF resource as recorded by the resource itself. */
    def fileName: Option[String] = stmts.find(_.getPredicate == DCTERMS.DCTERMS_PROPERTY_TITLE).map(_.getObject)
      .collect {
        case s: String => s
        case l: ILiteral => l.getLabel
      }.flatMap(FileService.cleanFileName)

    /**
     * Headers for the content of a non-RDF resource, like for files: only safe media types are shown inline,
     * everything else is downloaded under the resource's file name.
     */
    def binaryHeaders(contentType: String): List[(String, String)] = {
      val disposition = if (FileService.InlineTypes.contains(FileService.baseType(contentType))) "inline" else "attachment"
      fileName.orElse(fileKey).map(name => "Content-Disposition" -> FileService.contentDisposition(disposition, name)).toList :::
        List("X-Content-Type-Options" -> "nosniff", "Content-Security-Policy" -> FileService.ContentSecurityPolicy)
    }

    /** The media type of a non-RDF resource as recorded by the resource itself. */
    def mediaType: Option[String] = stmts.find(stmt => stmt.getPredicate == DCTERMS.DCTERMS_PROPERTY_FORMAT)
      .map(_.getObject).collect {
        case s: String => s
        case l: ILiteral => l.getLabel
      }

    def generateNoneRdf(rdfFormat: (String, String)): Box[(Int, OutputStream, String, List[(String, String)])] = {
      fileKey match {
        case Some(fKey) =>
          // prefer the format of the resource, fall back to the metadata of the stored content
          val contentType = mediaType.orElse(Globals.fileStore.make.toOption
            .flatMap(fs => Option(fs.getProperties(fKey).getProperty("contentType"))))
          contentType.map(_.split(";")(0).trim.split("/")) match {
            case Some(Array(major, minor)) => generate((major, minor))
            case _ => generate(rdfFormat)
          }
        case None => generate(rdfFormat)
      }
    }

    def generate(mimeTypePair: (String, String)): Box[(Int, OutputStream, String, List[(String, String)])] = {
      val mimeType = mimeTypePair._1 + "/" + mimeTypePair._2
      val output = new ByteArrayOutputStream
      if (mimeTypePair == MIME_TURTLE || mimeTypePair == MIME_JSONLD) {
        try {
          val dataVisitor = ModelUtil.writeData(output, baseURI, mimeType, "UTF-8")
          dataVisitor.visitBegin();
          dataVisitor.visitNamespace(new Namespace("ldp", LDP.NAMESPACE_URI))
          dataVisitor.visitNamespace(new Namespace("dcterms", URIs.createURI("http://purl.org/dc/terms/")))
          dataVisitor.visitNamespace(new Namespace("omm", URIs.createURI("http://www.w3.org/2005/Incubator/omm/elements/1.0/")))
          dataVisitor.visitNamespace(new Namespace("prov", URIs.createURI("http://www.w3.org/ns/prov#")))
          stmts.sorted(Ordering.comparatorToOrdering[IStatement](using StatementComparator)).foreach { stmt =>
            dataVisitor.visitStatement(convertStatement(stmt))
          }
          dataVisitor.visitEnd
          val headers = linkHeaders
          if (preference.nonEmpty) ("Preference-Applied", preference) :: headers
          Full((output.size, output, mimeType, headers))
        } catch {
          case e: Exception => e.printStackTrace(); Failure("Unable to generate " + mimeType + ": " + e.getMessage, Full(e), Empty)
        }
      }
      else fileKey match {
        case Some(key) =>
          Globals.fileStore.make.map { fs =>
            Using.resource(fs.openStream(key))(_.transferTo(output))
          }
          val contentType = FileService.safeContentType(mimeType)
          Full((output.size, output, contentType, linkHeaders ::: binaryHeaders(contentType)))
        case None => Failure("Unable to generate " + mimeType + ": the resource has no content")
      }
    }

    protected def convertStatement(stmt: IStatement): IStatement = {
      stmt.getObject match {
        case s: java.lang.String => new Statement(stmt.getSubject, stmt.getPredicate, new Literal(s), stmt.getContext)
        case cal: XMLGregorianCalendar => new Statement(stmt.getSubject, stmt.getPredicate, new Literal(cal.toString, XMLSCHEMA.TYPE_DATETIME), stmt.getContext)
        case _ => stmt
      }
    }

  }

  def getContainerContent[T <: LdpRdfSource](resourceUri: URI, clazz: Class[T], m: IModel, prefHeader: Box[String]): ContainerContent = {
    val content = new ContainerContent(Nil, m.getURI.toString)
    val c = m.getManager.find(resourceUri, clazz)
    val pref: (Integer, String) = ReqBodyHelper.preference(prefHeader.openOr(null)).asScala.toList(0)
    content ++= c.getTriples(pref._1).asScala
    content.addRelType(c.getRelType)
    content.applyPreference(pref._2)
    content
  }

  /**
   * The description of a non-RDF resource. It is empty if the resource refers to content that isn't attached to
   * the model, since users who can write the model could otherwise read any content whose key they know.
   */
  def getNoneRdfContent(m: IModel, resourceUri: URI): ContainerContent = {
    val content = new ContainerContent(Nil, m.getURI.toString)
    val stmts = m.getManager.`match`(resourceUri, null, null).toSet.asScala
    val blobs = stmts.filter(_.getPredicate == DCTERMS.DCTERMS_PROPERTY_IDENTIFIER).map(_.getObject).collect {
      case r: IReference if Attachments.keyOf(r).isDefined => r
    }
    if (blobs.forall(Attachments.isAttached(m, _))) {
      content ++= stmts
      content.addRelType(LDP.TYPE_NONRDFSOURCE)
    }
    content
  }

  /** Runs `f` in a transaction of the model's manager. */
  protected def transactional[A](m: IModel)(f: => A): A = {
    val tx = m.getManager.getTransaction
    tx.begin()
    try {
      val result = f
      tx.commit()
      result
    } catch {
      case e: Throwable =>
        if (tx.isActive) tx.rollback()
        throw e
    }
  }

  /** Append a link to an existing Link header or add a new one. */
  protected def addLink(headers: List[(String, String)], link: String): List[(String, String)] =
    if (headers.exists(_._1.equalsIgnoreCase("Link"))) headers.map {
      case (name, value) if name.equalsIgnoreCase("Link") => (name, s"$value, $link")
      case other => other
    } else headers :+ ("Link" -> link)

  /**
   * Generates the Link header from the list of types.
   */
  protected def linkHeader(types: Iterable[IReference]): List[(String, String)] = types match {
    case Nil => Nil
    case _ => ("Link", types.map(t => s"""<${t}>;rel=type""").mkString(", ")) :: Nil
  }

  /*FIXME weak validator if it is possible for the representation to be modified twice during
   *   TIME_SLOT and retrieved between those modifications.
   *   For now the resource considered as modified if the time window between tow modifications is greater than TIME_SLOT
   *   and result in changing it's size
   */
  protected def generateETag(size: Int): String = {
    val date = System.currentTimeMillis
    "W/\"" + java.lang.Long.toString(date - date % TIME_SLOT) + "-" + size + "\""
  }

  protected def generateResponse[T](s: TurtleJsonLdSelect, t: T, r: Req): LiftResponse = {
    t match {
      case c: Convertible => {
        // refactor Convertable's methods
        val output = s match {
          case TurtleSelect => c.toTurtle
          case JsonLdSelect => c.toJsonLd
          case DefaultSelect(preferredContentType) =>
            // fallback is also text/turtle
            println("WARN: preferred media type " + preferredContentType + " not supported, using default '" + MIME_TURTLE + "'...")
            c.toTurtle match {
              // FIXME: return it to the browser as text/plain so that it is displayed
              case Full((length, stream, contentType, types)) => Full((length, stream, "text/plain", types))
              case o@_ => o
            }
        }
        def bytes(stream: OutputStream): Array[Byte] = stream match {
          case b: ByteArrayOutputStream => b.toByteArray
          case _ => Array.emptyByteArray
        }

        val textPlain = ("Content-Type", "text/plain; charset=utf-8")
        // the body is sent as raw bytes to keep binary content of non-RDF sources intact
        // and to send exactly one Content-Type header (PlainTextResponse would add text/plain)
        val (status: Int, body: Array[Byte], headers: List[(String, String)]) = output match {
          case Full((length, stream, contentType, types)) => {
            if (r.requestType.post_? || (r.requestType.put_? && createNewFromPut)) {
              (201, bytes(stream), ("Accept-Post", "*/*") :: ("Accept-Patch" -> "text/ldpatch") :: types)
            } else {
              val contentTypeHeader = if (contentType.nonEmpty) List(("Content-Type", contentType)) else Nil
              (200, bytes(stream), contentTypeHeader ++ (("Accept-Post", "*/*") :: ("Accept-Patch" -> "text/ldpatch") :: ("ETag", generateETag(length)) :: types))
            }
          }
          case Failure(msg, _, _) =>
            c match {
              case FailedResponse(code, msg, links) => (code, msg.getBytes(StandardCharsets.UTF_8), textPlain :: links)
              case _ => (500, msg.getBytes(StandardCharsets.UTF_8), List(textPlain))
            }

          case Empty => (404, Array.emptyByteArray, Nil)
        }

        val allHeaders = ("Allow", "OPTIONS, HEAD, GET, POST, PUT, DELETE, PATCH") :: headers
        if (r.requestType.head_?) {
          new HeadResponse(body.length, allHeaders, Nil, status)
        } else {
          InMemoryResponse(body, ("Content-Length", body.length.toString) :: allHeaders, Nil, status)
        }
      }
      // ATTN: these next two cases don't actually end up here, lift handles them on its own
      case f@Failure(msg, _, _) => PlainTextResponse("Unable to complete request: " + msg, Nil, 500)
      case Empty => NotFoundResponse("")
    }
  }

  /**
   * Serve a request returning either Turtle or JSON-LD.
   *
   * @see RestHelper#serveJx[T](pf: PartialFunction[Req, BoxOrRaw[T]]): Unit
   */
  protected def serveTj[T](pf: PartialFunction[Req, BoxOrRaw[T]]): Unit = serveType(tjSel)(pf)(using cvt)

  /**
   * Generate the LiftResponse appropriate for the output format from the query result T.
   */
  implicit def cvt[T]: PartialFunction[(TurtleJsonLdSelect, T, Req), LiftResponse] = {
    case (s: TurtleJsonLdSelect, t: Convertible, r: Req) => generateResponse(s, t, r)
  }

  /**
   * Select turtle or json-ld output based on content type preferences.
   */
  implicit def tjSel(req: Req): Box[TurtleJsonLdSelect] = {
    val preferredContentType = req.weightedAccept.headOption.getOrElse(new ContentType(MIME_TURTLE._1, MIME_TURTLE._2, 0, Full(1.0), Nil))
    // default is text/turtle, which also wins when quality factor is equal
    // see LDP, section 4.3.2.1, Non-normative note for a description
    if (req.acceptsStarStar || preferredContentType.matches(MIME_TURTLE))
      Full(TurtleSelect)
    else if (preferredContentType.matches(MIME_JSONLD))
      Full(JsonLdSelect)
    else {
      Full(DefaultSelect(preferredContentType))
    }
  }

  /**
   * Simple response without content.
   */
  class HeadResponse(size: Long, headers: List[(String, String)], cookies: List[HTTPCookie], code: Int)
    extends OutputStreamResponse({
      _.close
    }, size: Long, headers: List[(String, String)], cookies: List[HTTPCookie], code: Int) {
  }

  /**
   * Extractor for an HTTP HEAD request.
   */
  protected object Head {
    def unapply(r: Req): Option[(List[String], Req)] = if (r.requestType.head_?) Some(r.path.partPath -> r) else None
  }

  /**
   * Selection of turtle or json-ld output formats.
   */
  sealed trait TurtleJsonLdSelect

  case object TurtleSelect extends TurtleJsonLdSelect

  case object JsonLdSelect extends TurtleJsonLdSelect

  case class DefaultSelect(preferred: ContentType) extends TurtleJsonLdSelect
}