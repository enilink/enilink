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
import java.security.MessageDigest;
import java.util.Properties;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.util.concurrent.Striped;
import org.apache.commons.codec.binary.Hex;

/**
 * A simple file store that stores blobs in a directory layout comparable to
 * GIT's objects folder.
 * Mutations are coordinated per key within this JVM; atomic moves are used
 * where supported. Separate processes are not coordinated.
 */
public class FileStore {
	private static final int DIR_LEVELS = 3;
	private static final Striped<Lock> KEY_LOCKS = Striped.lock(64);
	private static final Striped<Lock> DIRECTORY_LOCKS = Striped.lock(64);
	private static final Pattern KEY_PATTERN = Pattern
			.compile("(md5|sha1|sha256)-([0-9a-f]{32,})");

	protected Path root;

	public FileStore(Path root) {
		this.root = root;
	}

	protected String computeKey(InputStream in, long length) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-1");
		try (in) {
			int n = 0;
			byte[] buffer = new byte[8192];
			while (n != -1) {
				n = in.read(buffer);
				if (n > 0) {
					digest.update(buffer, 0, n);
				}
			}
		}
		return "sha1" + "-" + String.valueOf(Hex.encodeHex(digest.digest()));
	}

	/**
	 * Deletes the file associated with the given <code>key</code>.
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
	 */
	public boolean exists(String key) {
		return Files.exists(pathForKey(key));
	}

	/**
	 * Return a properties object for the file associated with the given
	 * <code>key</code>.
	 * 
	 * @param key
	 *            Key of the file.
	 * @return A properties object or <code>null</code> if it does not exist.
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
	 * @return An input stream for the file or <code>null</code> if it does not
	 *         exist or an error has occurred.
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
	 */
	protected Path pathForKey(String key) {
		Matcher m = KEY_PATTERN.matcher(key);
		if (!m.matches()) {
			throw new IllegalArgumentException("Invalid key: " + key);
		}
		// split key into 3 folders and one file name
		Path dir = root.resolve(m.group(1));
		String hashSuffix = m.group(2);
		for (int i = 0; i < DIR_LEVELS - 1; i++) {
			int start = i * 2;
			dir = dir.resolve(hashSuffix.substring(start, start + 2));
		}
		return dir.resolve(key);
	}

	/**
	 * Store metadata for an object denoted by <code>key</code>.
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
			// Preserve existing properties when keys overlap.
			properties.putAll(getProperties(key));
			Path temp = createTempFile(metaPath);
			try {
				try (OutputStream out = new BufferedOutputStream(
						Files.newOutputStream(temp))) {
					properties.store(out, "");
				}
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
	 * @return The size of the file or <code>0</code> if it does not exists.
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
		String key;
		try {
			key = computeKey(new ByteArrayInputStream(data), data.length);
		} catch (Exception e) {
			throw new IOException("Unable to compute hash for data.", e);
		}
		Lock keyLock = keyLock(key);
		keyLock.lock();
		try {
			Path target = pathForKey(key);
			if (Files.exists(target)) {
				// assume that contents are identical
				return key;
			}
			Path temp = createTempFile(target);
			try {
				try (OutputStream os = Files.newOutputStream(temp)) {
					os.write(data, 0, data.length);
				}
				publish(temp, target);
			} finally {
				Files.deleteIfExists(temp);
			}
		} finally {
			keyLock.unlock();
		}
		return key;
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
		String key;
		try {
			key = computeKey(Files.newInputStream(file), Files.size(file));
		} catch (Exception e) {
			throw new IOException("Unable to compute hash for file: " + file, e);
		}
		Lock keyLock = keyLock(key);
		keyLock.lock();
		try {
			Path target = pathForKey(key);
			if (Files.exists(target)) {
				// assume that contents are identical
				return key;
			}
			if (move) {
				Lock directoryLock = directoryLock();
				directoryLock.lock();
				try {
					Files.createDirectories(target.getParent());
					if (Files.getFileStore(file).equals(
							Files.getFileStore(target.getParent()))) {
						try {
							Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
							return key;
						} catch (AtomicMoveNotSupportedException e) {
							// Fall back to a temporary copy and atomic publication.
						}
					}
				} finally {
					directoryLock.unlock();
				}
			}
			Path temp = createTempFile(target);
			try {
				Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING);
				publish(temp, target);
				if (move) {
					Files.delete(file);
				}
			} finally {
				Files.deleteIfExists(temp);
			}
		} finally {
			keyLock.unlock();
		}
		return key;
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

	private Path createTempFile(Path target) throws IOException {
		Lock lock = directoryLock();
		lock.lock();
		try {
			Files.createDirectories(target.getParent());
			return Files.createTempFile(target.getParent(),
					target.getFileName().toString() + ".", ".tmp");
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