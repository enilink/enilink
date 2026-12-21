package net.enilink.platform.ldp

import net.enilink.komma.core.URIs
import net.enilink.platform.core.blobs.FileStore
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.{Files, Path}

class AttachmentProofTest {
  val model = URIs.createURI("http://example.org/models/m")
  val other = URIs.createURI("http://example.org/models/other")
  val key = "sha256-" + "a" * 64
  val otherKey = "sha256-" + "b" * 64

  @Test
  def proofIsBoundToModelAndKey(@TempDir dir: Path): Unit = {
    val store = new FileStore(dir)
    val proof = AttachmentProof.create(store, model, key)
    assertTrue(proof.startsWith("hmac-sha256:"), proof)
    assertTrue(AttachmentProof.verify(store, model, key, proof))
    assertFalse(AttachmentProof.verify(store, other, key, proof))
    assertFalse(AttachmentProof.verify(store, model, otherKey, proof))
    // change the first character of the HMAC, since the decoder ignores the unused low bits of the last one
    val scheme = "hmac-sha256:"
    val hmac = proof.substring(scheme.length)
    val changed = scheme + (if (hmac.head == 'A') "B" else "A") + hmac.tail
    assertFalse(AttachmentProof.verify(store, model, key, changed))
    assertFalse(AttachmentProof.verify(store, model, key, "hmac-sha256:%%%"))
    assertFalse(AttachmentProof.verify(store, model, key, null))
  }

  @Test
  def secretIsCreatedOnceAndPrivate(@TempDir dir: Path): Unit = {
    val store = new FileStore(dir)
    val proof = AttachmentProof.create(store, model, key)
    val file = dir.resolve(AttachmentProof.SECRET_FILE)
    assertTrue(Files.isRegularFile(file))
    assertEquals(proof, AttachmentProof.create(store, model, key))
    assertEquals(1L, Files.list(dir).count(), "no temporary files are left")
    if (dir.getFileSystem.supportedFileAttributeViews.contains("posix")) {
      assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }
  }

  @Test
  def storesWithOtherSecretsRejectProofs(@TempDir a: Path, @TempDir b: Path): Unit = {
    val proof = AttachmentProof.create(new FileStore(a), model, key)
    assertFalse(AttachmentProof.verify(new FileStore(b), model, key, proof))
  }
}
