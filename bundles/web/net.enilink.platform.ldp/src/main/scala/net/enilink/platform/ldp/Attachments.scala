package net.enilink.platform.ldp

import net.enilink.komma.core.*
import net.enilink.komma.model.{IModel, IModelSet}
import net.enilink.platform.core.security.ISecureModelSet
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.xmlschema.XMLSCHEMA
import net.liftweb.common.{Box, Empty}
import net.liftweb.util.Helpers.tryo

import java.time.Instant
import scala.jdk.CollectionConverters.*

/**
 * Records of the files attached to a model.
 *
 * Access to stored content is granted through the ACLs of a model that the content is attached to, never through
 * the content itself, since identical content is stored only once and may be shared by models with different ACLs.
 * Each attachment is recorded in the model itself:
 * {{{
 * <model> files:attachment <blobs:sha256-…> .
 * <blobs:sha256-…> a ldp:NonRDFSource ;
 *     dcterms:format "image/png" ; dcterms:title "diagram.png" ; dcterms:extent 48213 ;
 *     dcterms:created "…"^^xsd:dateTime ; dcterms:creator <user> ;
 *     files:attachmentProof "hmac-sha256:…" .
 * }}}
 *
 * Content must be uploaded (or verified against a client-computed key) before it is attached, so knowing a key is
 * not enough to gain access to the content. Since users who can write a model may also add such records by other
 * means, e.g. with SPARQL, only records with a valid [[AttachmentProof]] count as attachments.
 *
 * A record is kept as long as a statement of the model refers to its blob: the `files:attachment` link of files that
 * were attached to the model itself, e.g. through `/files?model=…`, or the `dcterms:identifier` of resources whose
 * content it is.
 */
object Attachments {
  val DCTERMS_EXTENT: URI = DCTERMS.DCTERMS.appendSegment("extent")
  val DCTERMS_CREATOR: URI = DCTERMS.DCTERMS.appendSegment("creator")

  /** Links a model to a file that was attached to the model itself and not only as the content of a resource. */
  val PROPERTY_ATTACHMENT: URI = URIs.createURI("http://enilink.net/vocab/files#attachment")

  /** Attachment properties that are replaced when a file is attached again. */
  private val replacedProperties = List(DCTERMS.DCTERMS_PROPERTY_FORMAT, DCTERMS.DCTERMS_PROPERTY_TITLE, DCTERMS_EXTENT)

  /** Properties of an attachment record, which are replaced if the record has no valid proof. */
  private val recordProperties = replacedProperties ++
    List(DCTERMS.DCTERMS_PROPERTY_CREATED, DCTERMS_CREATOR, AttachmentProof.PROPERTY)

  /** The URI of the blob with the given key, if the key is valid. */
  def blobUri(key: String): Box[URI] =
    if (FileStore.isValidKey(key)) tryo(URIs.createURI("blobs:" + key))
    else Empty

  /** The key of a blob URI, if it is one. */
  def keyOf(blob: IReference): Option[String] =
    Option(blob).flatMap(b => Option(b.getURI)).filter(_.scheme == "blobs").map(_.opaquePart)
      .filter(FileStore.isValidKey)

  /** The blobs attached to the model, sorted by key. */
  def list(model: IModel): List[URI] =
    model.getManager.matchAsserted(null, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE).toList.asScala.toList
      .map(_.getSubject)
      .collect { case s if keyOf(s).isDefined => s.getURI }
      .distinct.filter(isAttached(model, _)).sortBy(_.toString)

  /**
   * Tests if the blob is attached to the model: the model must contain a record for it with a valid proof,
   * since records without one may have been written by other means than this service.
   */
  def isAttached(model: IModel, blob: IReference): Boolean = keyOf(blob).exists { key =>
    val manager = model.getManager
    manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE) &&
      manager.matchAsserted(blob, AttachmentProof.PROPERTY, null).toList.asScala.exists { stmt =>
        stmt.getObject match {
          case l: ILiteral => AttachmentProof.verify(Globals.fileStore.vend, model.getURI, key, l.getLabel)
          case _ => false
        }
      }
  }

  /**
   * The model through which a blob that is visible in `model` can be accessed. That is the model itself if the blob
   * is attached to it, otherwise the first of its imports (in the order of their IRIs) that the blob is attached to
   * and that the current user can read. Records of imported models are visible in the importing model, but their
   * proofs are bound to the imported model, so they only grant access through it.
   */
  def accessibleThrough(model: IModel, blob: IReference): Option[IModel] =
    if (isAttached(model, blob)) Some(model)
    else {
      val modelSet = model.getModelSet
      model.getImportsClosure.asScala.toList.filter(_ != model.getURI).sortBy(_.toString).iterator
        .filter(isReadable(modelSet, _))
        .flatMap(uri => Option(modelSet.getModel(uri, false)))
        .find(isAttached(_, blob))
    }

  /** Same check as `NotAllowedModel` of the lift module. */
  private def isReadable(modelSet: IModelSet, uri: URI): Boolean = modelSet match {
    case sms: ISecureModelSet => sms.isReadableBy(uri, Globals.contextUser.vend)
    case _ => true
  }

  /**
   * Records an attachment in the model, with a proof that it was made after the content was uploaded. A record
   * without a valid proof is replaced. The changes are made as the current user and are therefore subject to the
   * model's ACLs. Callers should run this in a transaction.
   *
   * @param directly `true` if the file is attached to the model itself, which is recorded with a `files:attachment`
   *                 link from the model, `false` if it is only the content of a resource that refers to it
   * @return `true` if the file was newly attached, `false` if only its metadata was updated
   */
  def attach(model: IModel, key: String, contentType: String, fileName: String, size: Long,
             directly: Boolean): Boolean = {
    val blob = blobUri(key).openOrThrowException("keys returned by the file store are valid")
    val manager = model.getManager
    val existing = isAttached(model, blob)
    if (existing) manager.remove(replacedProperties.map(p => new StatementPattern(blob, p, null)).asJava)
    else if (manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE))
      manager.remove((new StatementPattern(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE) ::
        recordProperties.map(p => new StatementPattern(blob, p, null))).asJava)
    val stmts = List(
      new Statement(blob, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal(contentType)),
      new Statement(blob, DCTERMS.DCTERMS_PROPERTY_TITLE, new Literal(fileName)),
      new Statement(blob, DCTERMS_EXTENT, new Literal(size.toString, XMLSCHEMA.TYPE_LONG))) ++
      (if (existing) Nil else List(
        new Statement(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(blob, DCTERMS.DCTERMS_PROPERTY_CREATED, new Literal(Instant.now.toString, XMLSCHEMA.TYPE_DATETIME)),
        new Statement(blob, AttachmentProof.PROPERTY,
          new Literal(AttachmentProof.create(Globals.fileStore.vend, model.getURI, key)))) ++
        Option(Globals.contextUser.vend).filter(_ != Globals.UNKNOWN_USER)
          .map(user => new Statement(blob, DCTERMS_CREATOR, user)).toList) ++
      (if (directly && !manager.hasMatchAsserted(model.getURI, PROPERTY_ATTACHMENT, blob))
        List(new Statement(model.getURI, PROPERTY_ATTACHMENT, blob)) else Nil)
    manager.add(stmts.asJava)
    !existing
  }

  /**
   * Removes the `files:attachment` link of a file from the model, and its record if no resource of the model refers
   * to the file as its content anymore. The content stays in the file store, since other models may refer to it.
   * Callers should run this in a transaction.
   */
  def detach(model: IModel, key: String): Unit = {
    val blob = blobUri(key).openOrThrowException("only attached keys are detached")
    model.getManager.remove(List(new StatementPattern(model.getURI, PROPERTY_ATTACHMENT, blob)).asJava)
    detachUnreferenced(model, List(blob))
  }

  /** The blobs that a resource refers to as its content with `dcterms:identifier`. */
  def contentOf(model: IModel, resource: IReference): List[IReference] =
    model.getManager.matchAsserted(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, null).toList.asScala.toList
      .map(_.getObject).collect { case r: IReference if keyOf(r).isDefined => r }.distinct

  /**
   * Removes the attachment records of those blobs that no statement of the model refers to anymore. The files
   * can't be accessed through this model afterwards. Callers should run this in a transaction.
   */
  def detachUnreferenced(model: IModel, blobs: Iterable[IReference]): Unit = {
    val manager = model.getManager
    for (blob <- blobs
         if keyOf(blob).isDefined && manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)
         && !manager.hasMatchAsserted(null, null, blob)) {
      manager.remove(List(new StatementPattern(blob, null, null)).asJava)
    }
  }
}
