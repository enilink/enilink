package net.enilink.platform.ldp

import net.enilink.komma.core.URIs
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Unit tests for names and IRIs of named files.
 */
class NamedFilesTest {
  @Test
  def namesAreDecodedAndNormalized(): Unit = {
    assertEquals(Right("restart.txt"), NamedFiles.parseName("restart.txt"))
    assertEquals(Right("Bericht über Q3.pdf"), NamedFiles.parseName("Bericht%20%C3%BCber%20Q3.pdf"))
    // decomposed and composed forms are the same name
    assertEquals(Right("über.txt"), NamedFiles.parseName("u%CC%88ber.txt"))
    // unlike in forms, + is a plus sign
    assertEquals(Right("a+b.txt"), NamedFiles.parseName("a+b.txt"))
    assertEquals(Right("index.html"), NamedFiles.parseName("index.html"))
  }

  @Test
  def invalidNamesAreRejected(): Unit = {
    for (raw <- List("", "a%2Fb", "a%5Cb", "a%00b", ".", "..", "%2E%2E", "index", "%FF", "50%", "%zz",
      "sha256-" + "0" * 64, "sha1-" + "0" * 40, "x" * 256)) {
      assertTrue(NamedFiles.parseName(raw).isLeft, raw)
    }
    // a name that only resembles a key is fine
    assertEquals(Right("sha256-abc"), NamedFiles.parseName("sha256-abc"))
  }

  @Test
  def namesAreEncodedForUrlsAndIris(): Unit = {
    assertEquals("Bericht%20%C3%BCber%20Q3.pdf", NamedFiles.encode("Bericht über Q3.pdf"))
    assertEquals("a%2Bb~c_d-e.f", NamedFiles.encode("a+b~c_d-e.f"))
    for (name <- List("restart.txt", "Bericht über Q3.pdf", "a+b #?&.txt", "日本語.txt")) {
      assertEquals(Right(name), NamedFiles.parseName(NamedFiles.encode(name)), name)
    }
  }

  @Test
  def irisUseAFragmentOfTheModel(): Unit = {
    val model = URIs.createURI("http://example.org/models/m")
    assertEquals(URIs.createURI("http://example.org/models/m#files/restart.txt"), NamedFiles.iri(model, "restart.txt"))
    assertEquals(URIs.createURI("http://example.org/models/m#files/a%20b.txt"), NamedFiles.iri(model, "a b.txt"))
    // a fragment of the model IRI is dropped
    val vocabulary = URIs.createURI("http://example.org/onto#")
    assertEquals(URIs.createURI("http://example.org/onto#files/restart.txt"), NamedFiles.iri(vocabulary, "restart.txt"))
  }

  @Test
  def namesAreReadFromIris(): Unit = {
    val model = URIs.createURI("http://example.org/models/m")
    assertEquals(Some("a b.txt"), NamedFiles.nameOf(model, NamedFiles.iri(model, "a b.txt")))
    assertEquals(None, NamedFiles.nameOf(model, URIs.createURI("http://example.org/models/m#Person")))
    assertEquals(None, NamedFiles.nameOf(model, URIs.createURI("http://example.org/models/other#files/x.txt")))
    assertEquals(None, NamedFiles.nameOf(model, URIs.createURI("http://example.org/models/m#files/a%2Fb")))
  }
}
