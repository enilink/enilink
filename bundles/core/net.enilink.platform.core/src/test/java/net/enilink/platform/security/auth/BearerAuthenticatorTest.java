package net.enilink.platform.security.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.login.LoginException;

import org.junit.Assert;
import org.junit.Test;

import net.enilink.platform.security.callbacks.BearerTokenCallback;

public class BearerAuthenticatorTest {
	static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");

	/**
	 * Mutable clock to let cached entries expire.
	 */
	static class TestClock extends Clock {
		Instant now = NOW;

		@Override
		public ZoneOffset getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(java.time.ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	final AtomicInteger logins = new AtomicInteger();
	final TestClock clock = new TestClock();

	/**
	 * Accepts the token "valid" and reports the given expiry.
	 */
	BearerAuthenticator.Login loginExpiringAt(Instant expiresAt) {
		return handler -> {
			logins.incrementAndGet();
			BearerTokenCallback callback = new BearerTokenCallback();
			try {
				handler.handle(new Callback[] { callback });
			} catch (Exception e) {
				throw new LoginException(e.getMessage());
			}
			if (!"valid".equals(callback.getToken())) {
				throw new LoginException("invalid token");
			}
			callback.setExpiresAt(expiresAt);
			return new Subject();
		};
	}

	BearerAuthenticator authenticator(BearerAuthenticator.Login login) {
		return new BearerAuthenticator(login, Duration.ofMinutes(5), 2, clock);
	}

	@Test
	public void testCachedUntilTokenExpires() throws LoginException {
		BearerAuthenticator auth = authenticator(loginExpiringAt(NOW.plusSeconds(60)));
		Subject first = auth.authenticate("valid");
		Assert.assertTrue(first.isReadOnly());
		Assert.assertSame(first, auth.authenticate("valid"));
		Assert.assertEquals(1, logins.get());

		clock.now = NOW.plusSeconds(60);
		auth.authenticate("valid");
		Assert.assertEquals("The expired token must be checked again.", 2, logins.get());
	}

	@Test
	public void testCacheTimeIsLimited() throws LoginException {
		BearerAuthenticator auth = authenticator(loginExpiringAt(NOW.plus(Duration.ofHours(1))));
		auth.authenticate("valid");
		clock.now = NOW.plus(Duration.ofMinutes(5));
		auth.authenticate("valid");
		Assert.assertEquals(2, logins.get());
	}

	@Test
	public void testNotCachedWithoutExpiry() throws LoginException {
		BearerAuthenticator auth = authenticator(loginExpiringAt(null));
		auth.authenticate("valid");
		auth.authenticate("valid");
		Assert.assertEquals(2, logins.get());
	}

	@Test(expected = LoginException.class)
	public void testInvalidToken() throws LoginException {
		authenticator(loginExpiringAt(NOW.plusSeconds(60))).authenticate("forged");
	}

	@Test
	public void testCacheSizeIsLimited() throws LoginException {
		BearerAuthenticator.Login acceptAll = handler -> {
			BearerTokenCallback callback = new BearerTokenCallback();
			try {
				handler.handle(new Callback[] { callback });
			} catch (Exception e) {
				throw new LoginException(e.getMessage());
			}
			callback.setExpiresAt(NOW.plusSeconds(60));
			return new Subject();
		};
		BearerAuthenticator auth = authenticator(acceptAll);
		for (int i = 0; i < 10; i++) {
			auth.authenticate("token-" + i);
		}
		Assert.assertTrue(auth.cacheSize() <= 2);
	}
}
