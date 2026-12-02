package net.enilink.platform.security.auth;

import java.security.Principal;

import net.enilink.komma.core.URI;

/**
 * Membership in an eniLINK group that is not stored as <code>foaf:member</code>
 * in the meta data, e.g. derived from the roles of an OAuth token.
 * <p>
 * Access control checks the Web ACL rules for the user and for each group
 * principal of the current subject.
 */
public final class EnilinkGroupPrincipal implements Principal, java.io.Serializable {
	private static final long serialVersionUID = -3527145268376516962L;

	private final URI id;

	public EnilinkGroupPrincipal(URI id) {
		if (id == null) {
			throw new NullPointerException("null id is illegal");
		}
		this.id = id;
	}

	@Override
	public boolean equals(Object object) {
		return this == object || object instanceof EnilinkGroupPrincipal
				&& id.equals(((EnilinkGroupPrincipal) object).id);
	}

	@Override
	public int hashCode() {
		return id.hashCode();
	}

	public URI getId() {
		return id;
	}

	@Override
	public String getName() {
		return id.localPart();
	}

	@Override
	public String toString() {
		return id.toString();
	}
}
