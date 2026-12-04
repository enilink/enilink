package net.enilink.platform.ldp

import net.enilink.komma.core.{URI, URIs}
import net.enilink.platform.core.blobs.FileStore

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{FileAlreadyExistsException, FileSystemException, Files, Path, Paths}
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Proofs that a file was attached to a model by [[FilesLdpService]].
 *
 * Users who can write a model can add any statement to it, for example with SPARQL. Without a proof
 * they could attach a blob whose key they know but whose content they never uploaded, and then download
 * it through their model. A proof is an HMAC over the model IRI and the key, made with a server secret,
 * so it can't be forged, and a proof copied from another model is invalid.
 *
 * The secret is read from the file given by the system property `net.enilink.files.secret`, or from
 * `attachment-secret` in the root of the file store. It is created on first use. The secret must be
 * backed up together with the file store and shared by all servers that use the store: if it changes,
 * all existing attachments become invalid.
 *
 * Since a proof is bound to the model IRI, attachments are lost if a model is copied or renamed.
 */
object AttachmentProof {
  val PROPERTY: URI = URIs.createURI("http://enilink.net/vocab/files#attachmentProof")

  val SECRET_PROPERTY = "net.enilink.files.secret"
  val SECRET_FILE = "attachment-secret"

  private val ALGORITHM = "HmacSHA256"
  private val SCHEME = "hmac-sha256:"
  private val SECRET_BYTES = 32

  private val secrets = new ConcurrentHashMap[Path, Array[Byte]]()

  /** The proof that the blob with the given key is attached to the model. */
  def create(store: FileStore, model: URI, key: String): String =
    SCHEME + Base64.getUrlEncoder.withoutPadding.encodeToString(mac(store, model, key))

  /** Tests if the proof is valid for the blob with the given key in the model. */
  def verify(store: FileStore, model: URI, key: String, proof: String): Boolean =
    proof != null && proof.startsWith(SCHEME) && {
      val decoded = try Base64.getUrlDecoder.decode(proof.substring(SCHEME.length)) catch {
        case _: IllegalArgumentException => Array.emptyByteArray
      }
      MessageDigest.isEqual(decoded, mac(store, model, key))
    }

  private def mac(store: FileStore, model: URI, key: String): Array[Byte] = {
    val mac = Mac.getInstance(ALGORITHM)
    mac.init(new SecretKeySpec(secret(store), ALGORITHM))
    // IRIs and keys contain no line breaks, so the message is unambiguous
    mac.doFinal(s"enilink-attachment\n$model\n$key".getBytes(StandardCharsets.UTF_8))
  }

  private[ldp] def secretFile(store: FileStore): Path =
    Option(System.getProperty(SECRET_PROPERTY)).filter(_.nonEmpty).map(Paths.get(_))
      .getOrElse(store.getRoot.resolve(SECRET_FILE)).toAbsolutePath.normalize

  private def secret(store: FileStore): Array[Byte] = secrets.computeIfAbsent(secretFile(store), loadOrCreate)

  private def loadOrCreate(file: Path): Array[Byte] = {
    if (!Files.exists(file)) create(file)
    val secret = Base64.getDecoder.decode(Files.readString(file, StandardCharsets.US_ASCII).trim)
    if (secret.length < SECRET_BYTES) {
      throw new IllegalStateException(s"The secret in $file is too short, it needs at least $SECRET_BYTES bytes.")
    }
    secret
  }

  /**
   * Writes a new secret to a temporary file and publishes it with a hard link, which fails if another
   * process created the secret in the meantime.
   */
  private def create(file: Path): Unit = {
    val dir = file.getParent
    Files.createDirectories(dir)
    val temp = try Files.createTempFile(dir, SECRET_FILE, ".tmp",
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) catch {
      case _: UnsupportedOperationException => Files.createTempFile(dir, SECRET_FILE, ".tmp")
    }
    try {
      val bytes = new Array[Byte](SECRET_BYTES)
      new SecureRandom().nextBytes(bytes)
      Files.writeString(temp, Base64.getEncoder.encodeToString(bytes) + "\n", StandardCharsets.US_ASCII)
      try Files.createLink(file, temp) catch {
        case _: FileAlreadyExistsException => // created by someone else
        // file systems without hard links may also report a FileSystemException, e.g. FAT
        case _: UnsupportedOperationException | _: FileSystemException =>
          try Files.move(temp, file) catch {
            case _: FileAlreadyExistsException =>
          }
      }
    } finally Files.deleteIfExists(temp)
  }
}
