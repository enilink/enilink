package net.enilink.platform.security.callbacks;

import java.time.Instant;

import javax.security.auth.callback.Callback;

/**
 * Asks for the bearer token of a request (RFC 6750).
 * <p>
 * A login module that validates the token sets its expiry on this callback.
 * The resulting subject may then be reused for further requests with the same
 * token until that time.
 */
public class BearerTokenCallback implements Callback {
	private String token;

	private Instant expiresAt;

	public String getToken() {
		return token;
	}

	public void setToken(String token) {
		this.token = token;
	}

	public Instant getExpiresAt() {
		return expiresAt;
	}

	public void setExpiresAt(Instant expiresAt) {
		this.expiresAt = expiresAt;
	}
}
