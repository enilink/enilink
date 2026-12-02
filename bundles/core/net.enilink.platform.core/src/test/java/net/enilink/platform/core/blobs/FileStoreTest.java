package net.enilink.platform.core.blobs;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import net.enilink.platform.core.blobs.FileStore;
import net.enilink.platform.core.blobs.FileStore.Algorithm;

import org.junit.Assert;
import org.junit.Test;

public class FileStoreTest {
	// SHA-256 and SHA-1 of "abc"
	static final String ABC_SHA256 = "sha256-ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
	static final String ABC_SHA1 = "sha1-a9993e364706816aba3e25717850c26c9cd0d89d";

	static byte[] abc() {
		return "abc".getBytes(StandardCharsets.US_ASCII);
	}

	static byte[] read(FileStore store, String key) throws IOException {
		try (InputStream in = store.openStream(key)) {
			return in.readAllBytes();
		}
	}

	static void deleteRecursively(Path root) throws IOException {
		if (Files.exists(root)) {
			try (Stream<Path> paths = Files.walk(root)) {
				for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
					Files.delete(p);
				}
			}
		}
	}

	static void assertEmpty(Path root) throws IOException {
		try (DirectoryStream<?> ds = Files.newDirectoryStream(root)) {
			Assert.assertFalse("Store directory should be empty.", ds.iterator().hasNext());
		}
	}

	@Test
	public void concurrentStoreTest() throws Exception {
		final Path root = Files.createTempDirectory("filestore-concurrent-test");
		final byte[] data = "shared blob".getBytes(Charset.forName("UTF-8"));
		ExecutorService executor = Executors.newFixedThreadPool(8);
		try {
			List<Future<String>> futures = new ArrayList<>();
			for (int i = 0; i < 32; i++) {
				futures.add(executor.submit(() -> new FileStore(root).store(data)));
			}
			String key = futures.get(0).get();
			for (Future<String> future : futures) {
				Assert.assertEquals(key, future.get());
			}
			try (DataInputStream in = new DataInputStream(
					new FileStore(root).openStream(key))) {
				byte[] stored = new byte[data.length];
				in.readFully(stored);
				Assert.assertArrayEquals(data, stored);
			}
			Assert.assertTrue(new FileStore(root).delete(key));
			assertEmpty(root);
		} finally {
			executor.shutdownNow();
			deleteRecursively(root);
		}
	}

	@Test
	public void simpleStoreTest() throws IOException {
		final Path root = Files.createTempDirectory("filestore-test");
		FileStore store = new FileStore(root);
		SecureRandom random = new SecureRandom();
		Charset charset = Charset.forName("UTF-8");

		List<String> keys = new ArrayList<>();
		for (int i = 0; i < 0xFF; i++) {
			byte[] origData = new BigInteger(2048, random).toString(16)
					.getBytes(charset);
			String key = store.store(origData);
			keys.add(key);
			try (DataInputStream in = new DataInputStream(store.openStream(key))) {
				byte[] data = new byte[origData.length];
				in.readFully(data);
				Assert.assertArrayEquals(origData, data);
			}
		}
		try (Stream<String> listed = store.keys()) {
			Assert.assertEquals(keys.stream().collect(Collectors.toSet()),
					listed.collect(Collectors.toSet()));
		}
		for (String key : keys) {
			// delete all files from the store
			store.delete(key);
		}
		assertEmpty(root);
		Files.delete(root);
	}

	@Test
	public void usesSha256ByDefault() throws IOException {
		Path root = Files.createTempDirectory("filestore-sha256");
		try {
			FileStore store = new FileStore(root);
			Assert.assertEquals(Algorithm.SHA256, store.getAlgorithm());
			Assert.assertEquals(ABC_SHA256, store.store(abc()));
			Assert.assertTrue(Files.isRegularFile(root.resolve("sha256")
					.resolve("ba").resolve("78").resolve(ABC_SHA256)));
			Assert.assertEquals(3, store.size(ABC_SHA256));
			// no temporary files are left behind in the root
			try (Stream<Path> files = Files.list(root)) {
				Assert.assertEquals(List.of(root.resolve("sha256")), files.toList());
			}
		} finally {
			deleteRecursively(root);
		}
	}

	@Test
	public void legacySha1KeysStayReadable() throws IOException {
		Path root = Files.createTempDirectory("filestore-sha1");
		try {
			Assert.assertEquals(ABC_SHA1, new FileStore(root, Algorithm.SHA1).store(abc()));
			FileStore store = new FileStore(root);
			Assert.assertTrue(store.exists(ABC_SHA1));
			Assert.assertArrayEquals(abc(), read(store, ABC_SHA1));
			// storing the same content again yields a SHA-256 key
			Assert.assertEquals(ABC_SHA256, store.store(abc()));
		} finally {
			deleteRecursively(root);
		}
	}

	@Test
	public void validatesKeys() {
		Assert.assertTrue(FileStore.isValidKey(ABC_SHA256));
		Assert.assertTrue(FileStore.isValidKey(ABC_SHA1));
		Assert.assertFalse(FileStore.isValidKey(null));
		Assert.assertFalse(FileStore.isValidKey("md5-900150983cd24fb0d6963f7d28e17f72"));
		// wrong length for algorithm
		Assert.assertFalse(FileStore.isValidKey("sha256-a9993e364706816aba3e25717850c26c9cd0d89d"));
		Assert.assertFalse(FileStore.isValidKey("sha1-ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
		Assert.assertFalse(FileStore.isValidKey(ABC_SHA256.toUpperCase()));
		Assert.assertFalse(FileStore.isValidKey("../" + ABC_SHA256));
		Assert.assertFalse(FileStore.isValidKey(ABC_SHA256 + ".properties"));
	}

	@Test(expected = IllegalArgumentException.class)
	public void rejectsInvalidKeysOnRead() throws IOException {
		new FileStore(Path.of("unused")).openStream("sha256-1234");
	}

	@Test
	public void httpDigest() {
		Assert.assertEquals("sha-256=:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=:",
				FileStore.httpDigestOf(ABC_SHA256));
		Assert.assertNull(FileStore.httpDigestOf(ABC_SHA1));
		Assert.assertEquals(ABC_SHA256,
				FileStore.keyOf(Algorithm.SHA256, FileStore.digestOf(ABC_SHA256)));
	}

	@Test
	public void verifiesExpectedKey() throws IOException {
		Path root = Files.createTempDirectory("filestore-expected");
		try {
			FileStore store = new FileStore(root);
			Assert.assertEquals(ABC_SHA256,
					store.store(new ByteArrayInputStream(abc()), ABC_SHA256, -1));
			try {
				store.store(new ByteArrayInputStream("abd".getBytes(StandardCharsets.US_ASCII)),
						ABC_SHA256.replace("ad", "ae"), -1);
				Assert.fail("Expected digest mismatch");
			} catch (FileStore.DigestMismatchException e) {
				Assert.assertNotEquals(e.getExpectedKey(), e.getActualKey());
			}
			// only the first blob was stored
			try (Stream<String> keys = store.keys()) {
				Assert.assertEquals(List.of(ABC_SHA256), keys.toList());
			}
		} finally {
			deleteRecursively(root);
		}
	}

	@Test
	public void enforcesSizeLimit() throws IOException {
		Path root = Files.createTempDirectory("filestore-limit");
		try {
			FileStore store = new FileStore(root);
			try {
				store.store(new ByteArrayInputStream(new byte[1001]), null, 1000);
				Assert.fail("Expected size limit to be enforced");
			} catch (FileStore.SizeLimitExceededException e) {
				Assert.assertEquals(1000, e.getMaxSize());
			}
			assertEmpty(root);
			store.store(new ByteArrayInputStream(new byte[1000]), null, 1000);
		} finally {
			deleteRecursively(root);
		}
	}

	@Test
	public void storesFilesByMoveAndCopy() throws IOException {
		Path root = Files.createTempDirectory("filestore-files");
		try {
			FileStore store = new FileStore(root);
			Path source = root.resolveSibling(root.getFileName() + "-upload");
			Files.write(source, abc());
			try {
				Assert.assertEquals(ABC_SHA256, store.store(source, false));
				Assert.assertTrue(Files.exists(source));
				Assert.assertEquals(ABC_SHA256, store.store(source, true));
				Assert.assertFalse(Files.exists(source));
				Assert.assertArrayEquals(abc(), read(store, ABC_SHA256));
			} finally {
				Files.deleteIfExists(source);
			}
		} finally {
			deleteRecursively(root);
		}
	}

	@Test
	public void keepsExistingProperties() throws IOException {
		Path root = Files.createTempDirectory("filestore-props");
		try {
			FileStore store = new FileStore(root);
			String key = store.store(abc());
			Properties first = new Properties();
			first.setProperty("fileName", "first.txt");
			store.setProperties(key, first);
			Properties second = new Properties();
			second.setProperty("fileName", "second.txt");
			second.setProperty("contentType", "text/plain");
			store.setProperties(key, second);
			Properties stored = store.getProperties(key);
			Assert.assertEquals("first.txt", stored.getProperty("fileName"));
			Assert.assertEquals("text/plain", stored.getProperty("contentType"));
		} finally {
			deleteRecursively(root);
		}
	}

	@Test(expected = NoSuchFileException.class)
	public void missingFileThrows() throws IOException {
		Path root = Files.createTempDirectory("filestore-missing");
		try {
			new FileStore(root).size(ABC_SHA256);
		} finally {
			deleteRecursively(root);
		}
	}
}
