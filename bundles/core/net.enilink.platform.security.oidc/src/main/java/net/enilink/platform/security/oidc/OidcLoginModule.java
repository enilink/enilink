package net.enilink.platform.security.oidc;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.auth.login.FailedLoginException;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import net.enilink.komma.core.URIs;
import net.enilink.platform.security.auth.EnilinkGroupPrincipal;
import net.enilink.platform.security.auth.EnilinkPrincipal;
import net.enilink.platform.security.callbacks.BearerTokenCallback;

/**
 * Login with OAuth 2.0 bearer tokens of an OpenID Connect provider.
 * <ul>
 * Options:
 * <li>jwksUrl, issuer, audience: required, see {@link OidcTokenValidator}
 * <li>userClaim: claim that identifies the user; default "sub" (use "oid" for
 * Entra ID, since "sub" differs per application there)
 * <li>userUriPrefix: default "enilink:user:"
 * <li>groupsClaim: claim with the user's roles or groups; default "groups"
 * <li>groupUriPrefix: default "enilink:group:"; a role becomes the group
 * prefix + role
 * <li>groupMapping: "role=group URI, ..." for roles whose group does not
 * follow the prefix convention
 * <li>linkAccounts: "true" to add an {@link OidcUserPrincipal} instead of the
 * {@link EnilinkPrincipal}, so that a stacked <code>EnilinkLoginModule</code>
 * links the user to an eniLINK account
 * </ul>
 * <p>
 * Example: <blockquote><code><pre>
 * Bearer {
 *   org.eclipse.equinox.security.auth.module.ExtensionLoginModule required
 *     extensionId="net.enilink.platform.security.oidc.OidcLoginModule"
 *     jwksUrl="https://login.microsoftonline.com/&lt;tenant&gt;/discovery/v2.0/keys"
 *     issuer="https://login.microsoftonline.com/&lt;tenant&gt;/v2.0"
 *     audience="api://linkedfactory-pod"
 *     userClaim="oid"
 *     groupsClaim="roles";
 * };</pre></code></blockquote>
 */
public class OidcLoginModule implements LoginModule {
	// login modules are created for each login, validators keep the fetched keys
	private static final Map<List<String>, OidcTokenValidator> VALIDATORS = new ConcurrentHashMap<>();

	private Subject subject;
	private CallbackHandler callbackHandler;
	private Map<String, ?> options;

	private final List<Principal> principals = new ArrayList<>();

	@Override
	public void initialize(Subject subject, CallbackHandler callbackHandler, Map<String, ?> sharedState,
	                       Map<String, ?> options) {
		this.subject = subject;
		this.callbackHandler = callbackHandler;
		this.options = options;
	}

	@Override
	public boolean login() throws LoginException {
		BearerTokenCallback tokenCallback = new BearerTokenCallback();
		try {
			callbackHandler.handle(new Callback[] { tokenCallback });
		} catch (IOException | UnsupportedCallbackException e) {
			throw new LoginException("No bearer token available: " + e.getMessage());
		}
		if (tokenCallback.getToken() == null) {
			throw new FailedLoginException("No bearer token");
		}

		OidcTokenValidator.Result result;
		try {
			result = validator().validate(tokenCallback.getToken());
		} catch (OidcTokenValidator.InvalidTokenException e) {
			throw new FailedLoginException(e.getMessage());
		}
		tokenCallback.setExpiresAt(result.expiresAt());

		principals.clear();
		if (Boolean.parseBoolean(option("linkAccounts", "false"))) {
			principals.add(new OidcUserPrincipal(result.user()));
		} else {
			principals.add(new EnilinkPrincipal(uri(option("userUriPrefix", "enilink:user:"), result.user())));
		}
		Map<String, String> groupMapping = groupMapping();
		String groupUriPrefix = option("groupUriPrefix", "enilink:group:");
		for (String group : result.groups()) {
			String mapped = groupMapping.get(group);
			principals.add(new EnilinkGroupPrincipal(mapped != null ? URIs.createURI(mapped)
					: uri(groupUriPrefix, group)));
		}
		return true;
	}

	OidcTokenValidator validator() throws LoginException {
		String jwksUrl = requiredOption("jwksUrl");
		String issuer = requiredOption("issuer");
		String audience = requiredOption("audience");
		String userClaim = option("userClaim", "sub");
		String groupsClaim = option("groupsClaim", "groups");
		try {
			return VALIDATORS.computeIfAbsent(List.of(jwksUrl, issuer, audience, userClaim, groupsClaim),
					key -> {
						try {
							return OidcTokenValidator.forJwksUrl(URI.create(jwksUrl).toURL(), issuer, audience,
									userClaim, groupsClaim);
						} catch (MalformedURLException e) {
							throw new IllegalArgumentException("Invalid jwksUrl: " + jwksUrl, e);
						}
					});
		} catch (IllegalArgumentException e) {
			throw new LoginException(e.getMessage());
		}
	}

	private Map<String, String> groupMapping() {
		Map<String, String> mapping = new HashMap<>();
		for (String entry : option("groupMapping", "").split(",")) {
			String[] roleAndGroup = entry.split("=", 2);
			if (roleAndGroup.length == 2) {
				mapping.put(roleAndGroup[0].trim(), roleAndGroup[1].trim());
			}
		}
		return mapping;
	}

	private static net.enilink.komma.core.URI uri(String prefix, String value) {
		return URIs.createURI(prefix + URIs.encodeOpaquePart(value, false));
	}

	private String option(String name, String defaultValue) {
		Object value = options.get(name);
		return value != null ? value.toString() : defaultValue;
	}

	private String requiredOption(String name) throws LoginException {
		String value = option(name, null);
		if (value == null || value.isBlank()) {
			throw new LoginException("Option " + name + " of " + getClass().getSimpleName() + " is missing");
		}
		return value;
	}

	@Override
	public boolean commit() {
		subject.getPrincipals().addAll(principals);
		return true;
	}

	@Override
	public boolean abort() {
		principals.clear();
		return true;
	}

	@Override
	public boolean logout() {
		subject.getPrincipals().removeAll(principals);
		principals.clear();
		return true;
	}
}
