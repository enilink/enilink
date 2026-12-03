package net.enilink.platform.core.blobs;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.google.common.util.concurrent.Striped;

/**
 * A content-addressed file store that keeps blobs in a directory layout
 * comparable to GIT's objects folder.
 * <p>
 * Keys have the form <code>&lt;algorithm&gt;-&lt;lowercase hex digest&gt;</code>,
 * e.g. <code>sha256-9f86d0…</code>. New content is hashed with
 * {@link Algorithm#SHA256} by default. Keys of all supported algorithms can be
 * read, so content stored under legacy <code>sha1-</code> keys stays
 * accessible.
 * <p>
 * Content is hashed while it is written to a temporary file inside the store
 * root and then published to its final location with an atomic move.
 * <p>
 * Because identical content is stored only once, a blob may be referenced by
 * several resources. Callers should therefore not {@link #delete(String)} a
 * blob just because one reference to it went away.
 * <p>
 * Mutations are coordinated per key within this JVM; atomic moves are used
 * where supported. Separate processes are not coordinated.
 */
public class FileStore {
	/**
	 * Hash algorithms supported for keys.
	 */
	public enum Algorithm {
		/** Legacy algorithm, only kept for reading existing keys. */
		SHA1("sha1", "SHA-1", 40, null),
		/** Default algorithm for new content. */
		SHA256("sha256", "SHA-256", 64, "sha-256");

		private final String prefix;
		private final String jcaName;
		private final int hexLength;
		private final String httpName;

		Algorithm(String prefix, String jcaName, int hexLength, String httpName) {
			this.prefix = prefix;
			this.jcaName = jcaName;
			this.hexLength = hexLength;
			this.httpName = httpName;
		}

		/** The key prefix, e.g. <code>sha256</code>. */
		public String prefix() {
			return prefix;
		}

		/**
		 * The algorithm name used by HTTP digest fields (RFC 9530), e.g.
		 * <code>sha-256</code>, or <code>null</code> if the algorithm is not
		 * registered for use with them.
		 */
		public String httpName() {
			return httpName;
		}

		MessageDigest newDigest() {
			try {
				return MessageDigest.getInstance(jcaName);
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(jcaName + " is not available", e);
			}
		}

		static Algorithm forPrefix(String prefix) {
			for (Algorithm a : values()) {
				if (a.prefix.equals(prefix)) {
					return a;
				}
			}
			return null;
		}
	}

	/**
	 * Thrown if stored content does not match the key that was expected by the
	 * caller.
	 */
	public static class DigestMismatchException extends IOException {
		private static final long serialVersionUID = 1L;
		private final String expectedKey;
		private final String actualKey;

		public DigestMismatchException(String expectedKey, String actualKey) {
			super("Content digest mismatch: expected " + expectedKey
					+ " but content hashes to " + actualKey);
			this.expectedKey = expectedKey;
			this.actualKey = actualKey;
		}

		public String getExpectedKey() {
			return expectedKey;
		}

		public String getActualKey() {
			return actualKey;
		}
	}

	/**
	 * Thrown if content exceeds the maximum size passed to
	 * {@link #store(InputStream, String, long)}.
	 */
	public static class SizeLimitExceededException extends IOException {
		private static final long serialVersionUID = 1L;
		private final long maxSize;

		public SizeLimitExceededException(long maxSize) {
			super("Content exceeds the maximum size of " + maxSize + " bytes");
			this.maxSize = maxSize;
		}

		public long getMaxSize() {
			return maxSize;
		}
	}

	private static final int DIR_LEVELS = 3;
	private static final String TEMP_PREFIX = "incoming-";
	private static final Striped<Lock> KEY_LOCKS = Striped.lock(64);
	private static final Striped<Lock> DIRECTORY_LOCKS = Striped.lock(64);
	private static final Pattern KEY_PATTERN = Pattern
			.compile("([a-z0-9]+)-([0-9a-f]+)");
	private static final HexFormat HEX = HexFormat.of();

	protected final Path root;
	protected final Algorithm algorithm;

	/**
	 * Creates a store that hashes new content with {@link Algorithm#SHA256}.
	 */
	public FileStore(Path root) {
		this(root, Algorithm.SHA256);
	}

	/**
	 * Creates a store that hashes new content with the given algorithm.
	 */
	public FileStore(Path root, Algorithm algorithm) {
		this.root = Objects.requireNonNull(root);
		this.algorithm = Objects.requireNonNull(algorithm);
	}

	/**
	 * The root directory of this store.
	 */
	public Path getRoot() {
		return root;
	}

	/**
	 * The algorithm used for hashing new content.
	 */
	public Algorithm getAlgorithm() {
		return algorithm;
	}

	/**
	 * Tests if <code>key</code> is a syntactically valid key of a supported
	 * algorithm.
	 */
	public static boolean isValidKey(String key) {
		return key != null && parseKey(key) != null;
	}

	/**
	 * Returns the algorithm of a key.
	 *
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	public static Algorithm algorithmOf(String key) {
		return requireKey(key).algorithm;
	}

	/**
	 * Returns the raw digest bytes encoded in a key.
	 *
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	public static byte[] digestOf(String key) {
		return HEX.parseHex(requireKey(key).hex);
	}

	/**
	 * Returns the value of an RFC 9530 <code>Repr-Digest</code> or
	 * <code>Content-Digest</code> field for the content denoted by
	 * <code>key</code> (e.g. <code>sha-256=:base64:</code>), or
	 * <code>null</code> if the key's algorithm cannot be expressed in these
	 * fields.
	 */
	public static String httpDigestOf(String key) {
		ParsedKey parsed = requireKey(key);
		if (parsed.algorithm.httpName == null) {
			return null;
		}
		return parsed.algorithm.httpName + "=:"
				+ Base64.getEncoder().encodeToString(HEX.parseHex(parsed.hex))
				+ ":";
	}

	/**
	 * Converts raw digest bytes to a key.
	 */
	public static String keyOf(Algorithm algorithm, byte[] digest) {
		return algorithm.prefix + "-" + HEX.formatHex(digest);
	}

	private record ParsedKey(Algorithm algorithm, String hex) {
	}

	private static ParsedKey parseKey(String key) {
		Matcher m = KEY_PATTERN.matcher(key);
		if (!m.matches()) {
			return null;
		}
		Algorithm a = Algorithm.forPrefix(m.group(1));
		if (a == null || m.group(2).length() != a.hexLength) {
			return null;
		}
		return new ParsedKey(a, m.group(2));
	}

	private static ParsedKey requireKey(String key) {
		ParsedKey parsed = key == null ? null : parseKey(key);
		if (parsed == null) {
			throw new IllegalArgumentException("Invalid key: " + key);
		}
		return parsed;
	}

	/**
	 * Deletes the file associated with the given <code>key</code>.
	 * <p>
	 * Note that identical content is stored only once and may therefore be
	 * referenced from several places.
	 *
	 * @param key
	 *            Key of the file.
	 * @return <code>true</code> if deletion was successful, else
	 *         <code>false</code>.
	 */
	public boolean delete(String key) throws IOException {
		Lock keyLock = keyLock(key);
		keyLock.lock();
		try {
			Path path = pathForKey(key);
			if (Files.isRegularFile(path) && Files.deleteIfExists(path)) {
				Files.deleteIfExists(metaDataPath(path));
				Lock directoryLock = directoryLock();
				directoryLock.lock();
				try {
					for (int i = 0; i < DIR_LEVELS; i++) {
						path = path.getParent();
						boolean nonempty;
						try (DirectoryStream<?> ds = Files.newDirectoryStream(path)) {
							nonempty = ds.iterator().hasNext();
						}
						if (nonempty) {
							break;
						}
						Files.deleteIfExists(path);
					}
				} finally {
					directoryLock.unlock();
				}
				return true;
			}
			return false;
		} finally {
			keyLock.unlock();
		}
	}

	/**
	 * Test if file with <code>key</code> exists in this store.
	 *
	 * @param key
	 *            Key of the file.
	 * @return <code>true</code> if file exists, else <code>false</code>.
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	public boolean exists(String key) {
		return Files.isRegularFile(pathForKey(key));
	}

	/**
	 * Lists the keys of all blobs in this store. Can be used, e.g., to find
	 * blobs that are no longer referenced.
	 * <p>
	 * The returned stream must be closed.
	 */
	public Stream<String> keys() throws IOException {
		if (!Files.isDirectory(root)) {
			return Stream.empty();
		}
		return Files.walk(root, DIR_LEVELS + 1)
				.filter(Files::isRegularFile)
				.map(p -> p.getFileName().toString())
				.filter(FileStore::isValidKey);
	}

	/**
	 * Return a properties object for the file associated with the given
	 * <code>key</code>.
	 *
	 * @param key
	 *            Key of the file.
	 * @return A properties object which is empty if no metadata exists.
	 */
	public Properties getProperties(String key) {
		Path metaPath = metaDataPath(pathForKey(key));
		Properties properties = new Properties();
		if (Files.exists(metaPath)) {
			try (InputStream in = new BufferedInputStream(
					Files.newInputStream(metaPath))) {
				properties.load(in);
			} catch (IOException e) {
				// ignore
			}
		}
		return properties;
	}

	/**
	 * Returns the path of the properties file with metadata about the given
	 * file denoted by <code>path</code>.
	 *
	 * @param path
	 *            The path which should be described with metadata.
	 * @return The path of a properties file.
	 */
	protected Path metaDataPath(Path path) {
		return path.resolveSibling(path.getFileName().toString()
				+ ".properties");
	}

	/**
	 * Open an input stream for the file associated with the given
	 * <code>key</code>.
	 *
	 * @param key
	 *            Key of the file.
	 * @return An input stream for the file.
	 * @throws java.nio.file.NoSuchFileException
	 *             if the file does not exist
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	public InputStream openStream(String key) throws IOException {
		return new BufferedInputStream(Files.newInputStream(pathForKey(key)));
	}

	/**
	 * Returns a path object for storing contents associated with the given
	 * <code>key</code>.
	 *
	 * @param key
	 *            The key for some content.
	 * @return A file object for storing the content.
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	protected Path pathForKey(String key) {
		ParsedKey parsed = requireKey(key);
		// split key into 3 folders and one file name
		Path dir = root.resolve(parsed.algorithm.prefix);
		for (int i = 0; i < DIR_LEVELS - 1; i++) {
			int start = i * 2;
			dir = dir.resolve(parsed.hex.substring(start, start + 2));
		}
		return dir.resolve(key);
	}

	/**
	 * Store metadata for an object denoted by <code>key</code>.
	 * <p>
	 * Values that already exist are kept, because the same content may have been
	 * stored before by someone else. Metadata that describes a particular upload
	 * (like its file name) should be kept by the referencing resource.
	 *
	 * @param key
	 *            The key of a stored object.
	 * @param properties
	 *            Metadata for a stored object.
	 * @throws IOException
	 *             If metadata could not be stored to a file.
	 */
	public void setProperties(String key, Properties properties)
			throws IOException {
		Lock keyLock = keyLock(key);
		keyLock.lock();
		try {
			Path metaPath = metaDataPath(pathForKey(key));
			Properties merged = new Properties();
			merged.putAll(properties);
			// Preserve existing properties when keys overlap.
			merged.putAll(getProperties(key));
			if (merged.equals(getProperties(key))) {
				return;
			}
			Path temp = createTempFile();
			try {
				try (OutputStream out = new BufferedOutputStream(
						Files.newOutputStream(temp))) {
					merged.store(out, "");
				}
				createParentDirectories(metaPath);
				publish(temp, metaPath);
			} finally {
				Files.deleteIfExists(temp);
			}
		} finally {
			keyLock.unlock();
		}
	}

	/**
	 * Return the size of the file associated with the given <code>key</code>.
	 *
	 * @param key
	 *            Key of the file.
	 * @return The size of the file.
	 * @throws java.nio.file.NoSuchFileException
	 *             if the file does not exist
	 * @throws IllegalArgumentException
	 *             if the key is invalid
	 */
	public long size(String key) throws IOException {
		return Files.size(pathForKey(key));
	}

	/**
	 * Stores a data array.
	 *
	 * @param data
	 *            The data that should be stored.
	 * @return A key for the stored file.
	 */
	public String store(byte[] data) throws IOException {
		return store(new ByteArrayInputStream(data));
	}

	/**
	 * Stores the contents of a stream. The stream is read to its end but not
	 * closed.
	 *
	 * @param in
	 *            The stream whose contents should be stored.
	 * @return A key for the stored file.
	 */
	public String store(InputStream in) throws IOException {
		return store(in, null, -1);
	}

	/**
	 * Stores the contents of a stream and verifies that it matches the expected
	 * key. The stream is read to its end (or until <code>maxSize</code> is
	 * exceeded) but not closed.
	 *
	 * @param in
	 *            The stream whose contents should be stored.
	 * @param expectedKey
	 *            The key the content is expected to have or <code>null</code>.
	 *            The content is hashed with the algorithm of this key.
	 * @param maxSize
	 *            The maximum number of bytes to accept or a negative number for
	 *            no limit.
	 * @return A key for the stored file.
	 * @throws DigestMismatchException
	 *             if the content does not match <code>expectedKey</code>; nothing
	 *             is stored in this case
	 * @throws SizeLimitExceededException
	 *             if the content is larger than <code>maxSize</code>; nothing is
	 *             stored in this case
	 */
	public String store(InputStream in, String expectedKey, long maxSize)
			throws IOException {
		Algorithm a = expectedKey == null ? algorithm : algorithmOf(expectedKey);
		Path temp = createTempFile();
		try {
			MessageDigest digest = a.newDigest();
			try (OutputStream out = new DigestOutputStream(
					Files.newOutputStream(temp), digest)) {
				byte[] buffer = new byte[64 * 1024];
				long total = 0;
				int n;
				while ((n = in.read(buffer)) != -1) {
					total += n;
					if (maxSize >= 0 && total > maxSize) {
						throw new SizeLimitExceededException(maxSize);
					}
					out.write(buffer, 0, n);
				}
			}
			String key = keyOf(a, digest.digest());
			if (expectedKey != null && !expectedKey.equals(key)) {
				throw new DigestMismatchException(expectedKey, key);
			}
			publishContent(temp, key);
			return key;
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/**
	 * Stores the contents of a file.
	 *
	 * @param file
	 *            The file whose contents should be stored.
	 * @param move
	 *            <code>true</code> if original file should be moved, else
	 *            <code>false</code>.
	 * @return A key for the stored file.
	 */
	public String store(Path file, boolean move) throws IOException {
		if (move && Files.getFileStore(file).equals(fileStoreOfRoot())) {
			// same file system: hash in place and move without copying
			String key = computeKey(file);
			publishContent(file, key);
			// the file was moved or is a duplicate of existing content
			Files.deleteIfExists(file);
			return key;
		}
		String key;
		try (InputStream in = Files.newInputStream(file)) {
			key = store(in);
		}
		if (move) {
			Files.delete(file);
		}
		return key;
	}

	/**
	 * Computes the key of a file's contents with this store's algorithm.
	 */
	public String computeKey(Path file) throws IOException {
		MessageDigest digest = algorithm.newDigest();
		try (InputStream in = Files.newInputStream(file)) {
			byte[] buffer = new byte[64 * 1024];
			int n;
			while ((n = in.read(buffer)) != -1) {
				digest.update(buffer, 0, n);
			}
		}
		return keyOf(algorithm, digest.digest());
	}

	/**
	 * Moves <code>source</code> to the location for <code>key</code> unless
	 * content for the key already exists. If it exists, the content is checked
	 * for consistency and <code>source</code> is left in place.
	 */
	private void publishContent(Path source, String key) throws IOException {
		Lock keyLock = keyLock(key);
		keyLock.lock();
		try {
			Path target = pathForKey(key);
			if (Files.exists(target)) {
				verifyDuplicate(source, target, key);
				return;
			}
			createParentDirectories(target);
			publish(source, target);
		} finally {
			keyLock.unlock();
		}
	}

	/**
	 * Checks that new content with the same key as existing content is really
	 * identical. Sizes are always compared; for weak algorithms the bytes are
	 * compared as well.
	 */
	private void verifyDuplicate(Path source, Path existing, String key)
			throws IOException {
		boolean same = Files.size(source) == Files.size(existing);
		if (same && algorithmOf(key) == Algorithm.SHA1) {
			same = Files.mismatch(source, existing) == -1L;
		}
		if (!same) {
			throw new IOException("Hash collision detected for key " + key
					+ ": existing content differs from new content");
		}
	}

	private java.nio.file.FileStore fileStoreOfRoot() throws IOException {
		Lock lock = directoryLock();
		lock.lock();
		try {
			Files.createDirectories(root);
		} finally {
			lock.unlock();
		}
		return Files.getFileStore(root);
	}

	private Lock keyLock(String key) {
		return KEY_LOCKS.get(rootKey() + "\0" + key);
	}

	private Lock directoryLock() {
		return DIRECTORY_LOCKS.get(rootKey());
	}

	private String rootKey() {
		return root.toAbsolutePath().normalize().toString();
	}

	private void createParentDirectories(Path target) throws IOException {
		Lock lock = directoryLock();
		lock.lock();
		try {
			Files.createDirectories(target.getParent());
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Creates a temporary file directly in the store root so that it can be
	 * moved atomically to its final location.
	 */
	private Path createTempFile() throws IOException {
		Lock lock = directoryLock();
		lock.lock();
		try {
			Files.createDirectories(root);
			return Files.createTempFile(root, TEMP_PREFIX, ".tmp");
		} finally {
			lock.unlock();
		}
	}

	private void publish(Path temp, Path target) throws IOException {
		try {
			Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			try {
				Files.move(temp, target);
			} catch (FileAlreadyExistsException alreadyExists) {
				if (!Files.exists(target)) {
					throw alreadyExists;
				}
			}
		}
	}
}
