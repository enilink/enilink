package net.enilink.platform.ldp

import net.enilink.komma.core.*
import net.enilink.komma.model.IModel
import net.enilink.platform.core.blobs.FileStore
import net.enilink.platform.core.security.SecurityUtil
import net.enilink.platform.lift.util.Globals
import net.enilink.vocab.acl.WEBACL
import net.enilink.vocab.rdf.RDF
import net.enilink.vocab.xmlschema.XMLSCHEMA

import java.io.ByteArrayOutputStream
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.ByteBuffer
import java.text.Normalizer
import java.time.Instant
import javax.security.auth.Subject
import scala.jdk.CollectionConverters.*

/**
 * Files with a name that is unique within a model and whose content may change, see `docs/named-files.md`.
 *
 * A named file is a resource of the model that points to an attachment (see [[Attachments]]):
 * {{{
 * <{M}#files/restart.txt> a ldp:NonRDFSource ;
 *     dcterms:title "restart.txt" ; dcterms:format "text/plain" ;
 *     dcterms:identifier <blobs:sha256-…> ;
 *     dcterms:created "…"^^xsd:dateTime ; dcterms:modified "…"^^xsd:dateTime ; dcterms:creator <user> .
 * }}}
 *
 * Users who can write the model may change this resource by other means, e.g. with SPARQL. Only content with a
 * valid attachment proof in the model is regarded as the content of a named file.
 *
 * The title and format belong to the named file, not to its content, which may be shared with other named files
 * or resources and keeps the metadata it was first attached with.
 *
 * In WriteRestricted mode, users may only change resources that they have an ACL for, which nobody has for a new
 * named file. So a new named file is written as the system user if the current user may write the model in that
 * mode, and the user becomes its owner with `<file> acl:owner <user>`, like for attachments.
 */
object NamedFiles {
  val DCTERMS_MODIFIED: URI = DCTERMS.DCTERMS.appendSegment("modified")

  private val FRAGMENT_PREFIX = "files/"
  private val MAX_LENGTH = 255

  /** A named file of a model with its current content, if that is attached to the model. */
  case class NamedFile(name: String, resource: URI, content: Option[URI], contentType: Option[String]) {
    def key: Option[String] = content.flatMap(Attachments.keyOf)
  }

  /**
   * Decodes and validates a raw, percent-encoded path segment.
   *
   * @return the name, normalized to NFC, or an error message
   */
  def parseName(rawSegment: String): Either[String, String] =
    decode(rawSegment).toRight("The name is not valid percent-encoded UTF-8.").flatMap { decoded =>
      val name = Normalizer.normalize(decoded, Normalizer.Form.NFC)
      if (name.isEmpty || name.length > MAX_LENGTH) Left(s"Names must have 1 to $MAX_LENGTH characters.")
      else if (name.exists(c => c == '/' || c == '\\' || Character.isISOControl(c)))
        Left("Names may not contain slashes, backslashes or control characters.")
      else if (name == "." || name == ".." || name == "index") Left(s"'$name' is not allowed as name.")
      else if (FileStore.isValidKey(name)) Left("Names may not look like keys of the file store.")
      else Right(name)
    }

  /** Percent-encodes a name for URLs and IRIs: all characters except `A-Z a-z 0-9 - . _ ~` are encoded. */
  def encode(name: String): String = {
    val sb = new StringBuilder
    for (b <- name.getBytes(StandardCharsets.UTF_8)) {
      val c = (b & 0xff).toChar
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "-._~".indexOf(c) >= 0) sb += c
      else sb ++= f"%%${b & 0xff}%02X"
    }
    sb.toString
  }

  /** Decodes percent-encoded UTF-8. Unlike form decoding, `+` stays a `+`. */
  def decode(s: String): Option[String] = {
    val out = new ByteArrayOutputStream
    var i = 0
    var valid = true
    while (valid && i < s.length) {
      val c = s.charAt(i)
      if (c == '%') {
        val hex = if (i + 3 <= s.length) s.substring(i + 1, i + 3) else ""
        if (hex.length == 2 && hex.forall(Character.digit(_, 16) >= 0)) {
          out.write(Integer.parseInt(hex, 16))
          i += 3
        } else valid = false
      } else {
        out.writeBytes(c.toString.getBytes(StandardCharsets.UTF_8))
        i += 1
      }
    }
    if (!valid) None
    else try {
      Some(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out.toByteArray)).toString)
    } catch {
      case _: CharacterCodingException => None
    }
  }

  /** The IRI of a named file: `{M}#files/{encoded name}`, where a fragment of the model IRI is dropped first. */
  def iri(model: URI, name: String): URI = URIs.createURI(base(model) + encode(name))

  private def base(model: URI): String = model.trimFragment().toString + "#" + FRAGMENT_PREFIX

  /** The name of a named file's IRI, if it is one of the model. */
  def nameOf(model: URI, resource: IReference): Option[String] =
    Option(resource).flatMap(r => Option(r.getURI)).map(_.toString).filter(_.startsWith(base(model)))
      .flatMap(s => decode(s.substring(base(model).length))).filter(n => parseName(encode(n)) == Right(n))

  /** Tests if the named file exists in the model, regardless of whether its content is attached. */
  def exists(model: IModel, name: String): Boolean =
    model.getManager.hasMatchAsserted(iri(model.getURI, name), RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE)

  /**
   * The named file with its current content. The content is only regarded if it is attached to the model, so that
   * pointers written by other means can't grant access to foreign content.
   */
  def get(model: IModel, name: String): Option[NamedFile] =
    if (!exists(model, name)) None
    else {
      val resource = iri(model.getURI, name)
      val content = Attachments.contentOf(model, resource).filter(Attachments.isAttached(model, _))
        .flatMap(c => Option(c.getURI)).sortBy(_.toString).headOption
      val contentType = model.getManager.matchAsserted(resource, DCTERMS.DCTERMS_PROPERTY_FORMAT, null).toList
        .asScala.map(_.getObject).collectFirst { case l: ILiteral => l.getLabel }
      Some(NamedFile(name, resource, content, contentType))
    }

  /** The named files of the model, sorted by name. */
  def list(model: IModel): List[NamedFile] =
    model.getManager.matchAsserted(null, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE).toList.asScala.toList
      .flatMap(stmt => nameOf(model.getURI, stmt.getSubject)).distinct.sorted
      .flatMap(get(model, _))

  /**
   * Attaches the content to the model and points the named file at it, creating the named file if needed. The
   * previous content is detached if nothing else in the model refers to it and it isn't attached to the model itself
   * with `files:attachedTo`. Callers should run this in a transaction.
   *
   * @return `true` if the named file was created, `false` if it was replaced
   */
  def put(model: IModel, name: String, key: String, contentType: String, size: Long): Boolean = {
    val manager = model.getManager
    val resource = iri(model.getURI, name)
    val created = !exists(model, name)
    val blob = Attachments.blobUri(key).openOrThrowException("keys returned by the file store are valid")
    // decided before changing anything, since in restricted write modes changes are only applied on commit
    val asSystem = created && Attachments.isWriteRestricted(model) && !manager.hasMatchAsserted(resource, null, null)
    // the content is attached through the named file's dcterms:identifier, not to the model itself, so that it is
    // detached again once no named file or other resource refers to it; the metadata of content that is attached
    // already is kept, since it may be shared
    Attachments.attach(model, key, contentType, name, size, directly = false, updateMetadata = false)
    val previous = Attachments.contentOf(model, resource).filter(_ != blob)
    // decided before the changes, since in restricted write modes they are only applied on commit
    Attachments.detachUnreferenced(model, previous,
      s => s.getSubject == resource && s.getPredicate == DCTERMS.DCTERMS_PROPERTY_IDENTIFIER)
    val now = new Literal(Instant.now.toString, XMLSCHEMA.TYPE_DATETIME)
    val stmts = List(
      new Statement(resource, DCTERMS.DCTERMS_PROPERTY_TITLE, new Literal(name)),
      new Statement(resource, DCTERMS.DCTERMS_PROPERTY_FORMAT, new Literal(contentType)),
      new Statement(resource, DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, blob),
      new Statement(resource, DCTERMS_MODIFIED, now)) ++
      (if (created) List(
        new Statement(resource, RDF.PROPERTY_TYPE, LDP.TYPE_NONRDFSOURCE),
        new Statement(resource, DCTERMS.DCTERMS_PROPERTY_CREATED, now)) ++
        Option(Globals.contextUser.vend).filter(_ != Globals.UNKNOWN_USER)
          .map(user => new Statement(resource, Attachments.DCTERMS_CREATOR, user)).toList
      else Nil)
    if (asSystem) {
      val owner = new Statement(resource, WEBACL.PROPERTY_OWNER, SecurityUtil.getUser)
      Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () => manager.add((owner :: stmts).asJava))
    } else {
      manager.remove(List(DCTERMS.DCTERMS_PROPERTY_IDENTIFIER, DCTERMS.DCTERMS_PROPERTY_TITLE,
        DCTERMS.DCTERMS_PROPERTY_FORMAT, DCTERMS_MODIFIED).map(p => new StatementPattern(resource, p, null)).asJava)
      manager.add(stmts.asJava)
    }
    created
  }

  /**
   * Removes the named file. Its content is detached if nothing else in the model refers to it and it isn't attached
   * to the model itself with `files:attachedTo`. Callers should run this in a transaction.
   */
  def delete(model: IModel, name: String): Unit = {
    val resource = iri(model.getURI, name)
    // decided before the removal, since in restricted write modes changes are only applied on commit
    Attachments.detachUnreferenced(model, Attachments.contentOf(model, resource), _.getSubject == resource)
    model.getManager.remove(List(new StatementPattern(resource, null, null)).asJava)
  }
}
