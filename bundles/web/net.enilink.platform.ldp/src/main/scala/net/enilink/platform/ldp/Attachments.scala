package net.enilink.platform.ldp

import net.enilink.komma.core.*
import net.enilink.komma.model.{IModel, IModelSet}
import net.enilink.platform.core.security.{ISecureModelSet, SecurityUtil}
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.acl.{ENILINKACL, WEBACL}
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.xmlschema.XMLSCHEMA
import net.liftweb.common.{Box, Empty}
import net.liftweb.util.Helpers.tryo

import java.time.Instant
import javax.security.auth.Subject
import scala.jdk.CollectionConverters.*

/**
 * Records of the files attached to a model.
 *
 * Access to stored content is granted through the ACLs of a model that the content is attached to, never through
 * the content itself, since identical content is stored only once and may be shared by models with different ACLs.
 * Each attachment is recorded in the model itself:
 * {{{
 * <blobs:sha256-…> a ldp:NonRDFSource ;
 *     files:attachedTo <model> ;
 *     dcterms:format "image/png" ; dcterms:title "diagram.png" ; dcterms:extent 48213 ;
 *     dcterms:created "…"^^xsd:dateTime ; dcterms:creator <user> ;
 *     files:attachmentProof "hmac-sha256:…" .
 * }}}
 *
 * Content must be uploaded (or verified against a client-computed key) before it is attached, so knowing a key is
 * not enough to gain access to the content. Since users who can write a model may also add such records by other
 * means, e.g. with SPARQL, only records with a valid [[AttachmentProof]] count as attachments.
 *
 * A record is kept as long as its blob is attached to the model itself, e.g. through `/files?model=…`, which is
 * recorded with `files:attachedTo`, or a statement of the model refers to the blob, like the `dcterms:identifier` of
 * resources whose content it is. The link points from the blob to the model, so that attaching a file only changes
 * statements about the blob.
 *
 * In WriteRestricted mode, users may only change resources that they have an ACL for, which nobody has for the blob
 * of new content. So a new record is written as the system user if the current user may write the model in that
 * mode, and the user becomes its owner with `<blob> acl:owner <user>`, which lets them replace and detach the file
 * later on. Records of others are still changed only with the user's own rights.
 */
object Attachments {
  val DCTERMS_EXTENT: URI = DCTERMS.DCTERMS.appendSegment("extent")
  val DCTERMS_CREATOR: URI = DCTERMS.DCTERMS.appendSegment("creator")

  /** Links a file to a model that it was attached to itself and not only as the content of a resource. */
  val PROPERTY_ATTACHED_TO: URI = URIs.createURI("http://enilink.net/vocab/files#attachedTo")

  /** Attachment properties that are replaced when a file is attached again. */
  private val replacedProperties = List(DCTERMS.DCTERMS_PROPERTY_FORMAT, DCTERMS.DCTERMS_PROPERTY_TITLE, DCTERMS_EXTENT)

  /** Properties of an attachment record, which are replaced if the record has no valid proof. */
  private val recordProperties = replacedProperties ++
    List(DCTERMS.DCTERMS_PROPERTY_CREATED, DCTERMS_CREATOR, AttachmentProof.PROPERTY, PROPERTY_ATTACHED_TO)

  /** The properties of an invalid record, which a user may replace with a new record as the system user. */
  private val invalidRecordProperties: Set[IReference] = (RDF.PROPERTY_TYPE :: recordProperties).toSet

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

  /** Same check as `NotAllowedModel` of the lift module, for the user and their groups. */
  private def isReadable(modelSet: IModelSet, uri: URI): Boolean = modelSet match {
    case sms: ISecureModelSet => SecurityUtil.isReadableBy(sms, uri, SecurityUtil.getAgents(Globals.contextUser.vend.getURI))
    case _ => true
  }

  /**
   * Records an attachment in the model, with a proof that it was made after the content was uploaded. A record
   * without a valid proof is replaced. The changes are made as the current user and are therefore subject to the
   * model's ACLs, except for new records in WriteRestricted mode (see above). Callers should run this in a
   * transaction. A missing file name is replaced with the key.
   *
   * @param directly `true` if the file is attached to the model itself, which is recorded with a `files:attachedTo`
   *                 link to the model, `false` if it is only the content of a resource that refers to it
   * @param updateMetadata `false` to keep the title and format of a record that exists already, e.g. if the content
   *                 is attached as that of a resource that has its own title and format
   * @return `true` if the file was newly attached, `false` if only its metadata was updated
   */
  def attach(model: IModel, key: String, contentType: String, fileName: String, size: Long,
             directly: Boolean, updateMetadata: Boolean = true): Boolean = {
    val blob = blobUri(key).openOrThrowException("keys returned by the file store are valid")
    val manager = model.getManager
    // everything is decided before changing anything, since in restricted write modes changes are only applied
    // on commit and the manager would still return removed statements
    val existing = isAttached(model, blob)
    val invalidRecord = !existing && manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)
    // a new record is written as the system user if nothing but an invalid record is known about the blob, so that
    // records of others, like their ACLs or ownership, are still only changed with the user's own rights
    val asSystem = !existing && isWriteRestricted(model) &&
      manager.matchAsserted(blob, null, null).toList.asScala.forall(s => invalidRecordProperties.contains(s.getPredicate))
    val removed =
      if (existing) (if (updateMetadata) replacedProperties.map(p => new StatementPattern(blob, p, null)) else Nil)
      else if (invalidRecord) new StatementPattern(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE) ::
        recordProperties.map(p => new StatementPattern(blob, p, null))
      else Nil
    val metadata = if (existing && !updateMetadata) Nil else List(
      new Statement(blob, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal(contentType)),
      new Statement(blob, DCTERMS.DCTERMS_PROPERTY_TITLE, new Literal(Option(fileName).getOrElse(key))),
      new Statement(blob, DCTERMS_EXTENT, new Literal(size.toString, XMLSCHEMA.TYPE_LONG)))
    val stmts = metadata ++
      (if (existing) Nil else List(
        new Statement(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(blob, DCTERMS.DCTERMS_PROPERTY_CREATED, new Literal(Instant.now.toString, XMLSCHEMA.TYPE_DATETIME)),
        new Statement(blob, AttachmentProof.PROPERTY,
          new Literal(AttachmentProof.create(Globals.fileStore.vend, model.getURI, key)))) ++
        Option(Globals.contextUser.vend).filter(_ != Globals.UNKNOWN_USER)
          .map(user => new Statement(blob, DCTERMS_CREATOR, user)).toList) ++
      (if (directly && !(existing && manager.hasMatchAsserted(blob, PROPERTY_ATTACHED_TO, model.getURI)))
        List(new Statement(blob, PROPERTY_ATTACHED_TO, model.getURI)) else Nil)
    if (asSystem) {
      val owner = new Statement(blob, WEBACL.PROPERTY_OWNER, SecurityUtil.getUser)
      Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () => {
        if (removed.nonEmpty) manager.remove(removed.asJava)
        manager.add((owner :: stmts).asJava)
      })
    } else {
      if (removed.nonEmpty) manager.remove(removed.asJava)
      if (stmts.nonEmpty) manager.add(stmts.asJava)
    }
    !existing
  }

  /** Tests if the current user, who must be known, may write the model only in WriteRestricted mode. */
  private[ldp] def isWriteRestricted(model: IModel): Boolean = model.getModelSet match {
    case sms: ISecureModelSet => SecurityUtil.getUser != SecurityUtil.UNKNOWN_USER &&
      SecurityUtil.writeModeFor(sms, model.getURI, SecurityUtil.getAgents) == ENILINKACL.MODE_WRITERESTRICTED
    case _ => false
  }

  /**
   * Removes the `files:attachedTo` link of a file to the model, and its record if no resource of the model refers
   * to the file as its content anymore. The content stays in the file store, since other models may refer to it.
   * Callers should run this in a transaction.
   */
  def detach(model: IModel, key: String): Unit = {
    val blob = blobUri(key).openOrThrowException("only attached keys are detached")
    // decided before removing anything, since in restricted write modes changes are only applied on commit
    if (isReferenced(model, blob, _ => false))
      model.getManager.remove(List(new StatementPattern(blob, PROPERTY_ATTACHED_TO, model.getURI)).asJava)
    else model.getManager.remove(List(new StatementPattern(blob, null, null)).asJava)
  }

  /** The blobs that a resource refers to as its content with `dcterms:identifier`. */
  def contentOf(model: IModel, resource: IReference): List[IReference] =
    model.getManager.matchAsserted(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, null).toList.asScala.toList
      .map(_.getObject).collect { case r: IReference if keyOf(r).isDefined => r }.distinct

  /**
   * Removes the attachment records of those blobs that will neither be attached to the model itself nor be referred
   * to by any statement of the model, except ACLs for them, once the statements matched by `removed` are gone. The
   * files can't be accessed through this model afterwards.
   *
   * Call this before making the changes that `removed` describes, in the same transaction: in restricted write modes
   * changes are only applied on commit, so the removed statements would otherwise still count as references.
   *
   * In WriteRestricted mode, the records are removed as the system user, since they may belong to others: a record
   * that nothing refers to anymore would otherwise still grant access to the content. Whether the changes that
   * `removed` describes are allowed is still checked with the user's own rights on commit.
   *
   * @param removed tests if a statement of the model is removed in this transaction
   */
  def detachUnreferenced(model: IModel, blobs: Iterable[IReference], removed: IStatement => Boolean): Unit = {
    val manager = model.getManager
    val unreferenced = blobs.toList.distinct.filter { blob =>
      keyOf(blob).isDefined && manager.hasMatchAsserted(blob, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE) &&
        !manager.hasMatchAsserted(blob, PROPERTY_ATTACHED_TO, model.getURI) && !isReferenced(model, blob, removed)
    }
    if (unreferenced.nonEmpty) {
      val records = unreferenced.map(blob => new StatementPattern(blob, null, null)).asJava
      if (isWriteRestricted(model)) Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () => manager.remove(records))
      else manager.remove(records)
    }
  }

  /** Tests if a statement of the model that is not removed refers to the blob, apart from ACLs for it. */
  private def isReferenced(model: IModel, blob: IReference, removed: IStatement => Boolean): Boolean =
    model.getManager.matchAsserted(null, null, blob).toList.asScala
      .exists(s => s.getPredicate != WEBACL.PROPERTY_ACCESSTO && !removed(s))
}
