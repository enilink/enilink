package net.enilink.platform.security.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.auth.login.LoginException;

import net.enilink.platform.security.callbacks.BearerTokenCallback;

/**
 * Authenticates bearer tokens with a JAAS login and caches the resulting
 * subjects.
 * <p>
 * The cache avoids running the login modules for every request. A subject is
 * kept until the expiry that the login modules reported via
 * {@link BearerTokenCallback#setExpiresAt(Instant)}, but at most for
 * <code>maxCacheTime</code>. The limit bounds how long a change, e.g. a
 * blocked account in a stacked {@link javax.security.auth.spi.LoginModule},
 * may go unnoticed. Without a reported expiry nothing is cached.
 * <p>
 * The cache is keyed by a hash of the token, so no usable tokens are kept in
 * memory.
 */
public class BearerAuthenticator {
	/**
	 * Runs the JAAS login, e.g. via a {@link javax.security.auth.login.LoginContext}.
	 */
	@FunctionalInterface
	public interface Login {
		Subject login(CallbackHandler handler) throws LoginException;
	}

	record Entry(Subject subject, Instant validUntil) {
	}

	private final Login login;
	private final Duration maxCacheTime;
	private final int maxCacheSize;
	private final Clock clock;

	private final Map<String, Entry> cache = new ConcurrentHashMap<>();

	public BearerAuthenticator(Login login, Duration maxCacheTime, int maxCacheSize) {
		this(login, maxCacheTime, maxCacheSize, Clock.systemUTC());
	}

	BearerAuthenticator(Login login, Duration maxCacheTime, int maxCacheSize, Clock clock) {
		this.login = login;
		this.maxCacheTime = maxCacheTime;
		this.maxCacheSize = maxCacheSize;
		this.clock = clock;
	}

	/**
	 * Returns a read-only subject for the given token.
	 *
	 * @throws LoginException if the login modules reject the token
	 */
	public Subject authenticate(String token) throws LoginException {
		Instant now = clock.instant();
		String key = hash(token);
		Entry entry = cache.get(key);
		if (entry != null && now.isBefore(entry.validUntil())) {
			return entry.subject();
		}

		List<BearerTokenCallback> tokenCallbacks = new ArrayList<>();
		Subject subject = login.login(callbacks -> {
			for (Callback callback : callbacks) {
				if (callback instanceof BearerTokenCallback tokenCallback) {
					tokenCallback.setToken(token);
					tokenCallbacks.add(tokenCallback);
				} else {
					throw new UnsupportedCallbackException(callback);
				}
			}
		});
		subject.setReadOnly();

		Instant expiresAt = tokenCallbacks.stream().map(BearerTokenCallback::getExpiresAt)
				.filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
		if (expiresAt != null) {
			Instant validUntil = earliest(expiresAt, now.plus(maxCacheTime));
			if (now.isBefore(validUntil)) {
				put(key, new Entry(subject, validUntil), now);
			}
		}
		return subject;
	}

	private void put(String key, Entry entry, Instant now) {
		if (cache.size() >= maxCacheSize) {
			cache.values().removeIf(e -> !now.isBefore(e.validUntil()));
			if (cache.size() >= maxCacheSize) {
				cache.clear();
			}
		}
		cache.put(key, entry);
	}

	int cacheSize() {
		return cache.size();
	}

	private static Instant earliest(Instant a, Instant b) {
		return a.isBefore(b) ? a : b;
	}

	private static String hash(String token) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
