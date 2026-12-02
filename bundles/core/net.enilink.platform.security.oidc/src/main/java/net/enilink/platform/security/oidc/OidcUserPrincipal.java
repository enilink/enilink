package net.enilink.platform.security.oidc;

import java.security.Principal;
import java.util.Objects;

/**
 * The user of a token, added instead of an
 * {@link net.enilink.platform.security.auth.EnilinkPrincipal} if the token
 * users are linked to eniLINK accounts by a stacked
 * <code>EnilinkLoginModule</code>.
 */
public final class OidcUserPrincipal implements Principal, java.io.Serializable {
	private static final long serialVersionUID = 1L;

	private final String name;

	public OidcUserPrincipal(String name) {
		this.name = Objects.requireNonNull(name);
	}

	@Override
	public String getName() {
		return name;
	}

	@Override
	public boolean equals(Object object) {
		return this == object || object instanceof OidcUserPrincipal
				&& name.equals(((OidcUserPrincipal) object).name);
	}

	@Override
	public int hashCode() {
		return name.hashCode();
	}

	/**
	 * Used for the external ID of the linked account.
	 */
	@Override
	public String toString() {
		return name;
	}
}
