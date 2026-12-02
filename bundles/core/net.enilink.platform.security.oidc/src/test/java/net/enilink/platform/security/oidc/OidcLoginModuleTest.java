package net.enilink.platform.security.oidc;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.LoginException;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

import net.enilink.komma.core.URIs;
import net.enilink.platform.security.auth.EnilinkGroupPrincipal;
import net.enilink.platform.security.auth.EnilinkPrincipal;
import net.enilink.platform.security.callbacks.BearerTokenCallback;

public class OidcLoginModuleTest {
	static final Map<String, String> OPTIONS = Map.of("jwksUrl", "https://login.example.org/keys", "issuer",
			OidcTokenValidatorTest.ISSUER, "audience", OidcTokenValidatorTest.AUDIENCE, "userClaim", "oid",
			"groupsClaim", "roles");

	@BeforeClass
	public static void generateKeys() throws Exception {
		OidcTokenValidatorTest.generateKeys();
	}

	/**
	 * Uses local keys instead of fetching them from the JWKS URL.
	 */
	static class TestLoginModule extends OidcLoginModule {
		@Override
		OidcTokenValidator validator() {
			return OidcTokenValidatorTest.validator("roles");
		}
	}

	BearerTokenCallback lastCallback;

	Subject login(String token, Map<String, String> options) throws LoginException {
		Subject subject = new Subject();
		CallbackHandler handler = callbacks -> {
			for (Callback callback : callbacks) {
				lastCallback = (BearerTokenCallback) callback;
				lastCallback.setToken(token);
			}
		};
		OidcLoginModule module = new TestLoginModule();
		module.initialize(subject, handler, Map.of(), options);
		module.login();
		module.commit();
		return subject;
	}

	@Test
	public void testPrincipalsFromToken() throws Exception {
		Instant exp = Instant.now().plusSeconds(600);
		String token = OidcTokenValidatorTest.sign(OidcTokenValidatorTest.key,
				OidcTokenValidatorTest.claims().expirationTime(java.util.Date.from(exp)).build());
		Subject subject = login(token, OPTIONS);

		Assert.assertEquals(Set.of(new EnilinkPrincipal(URIs.createURI("enilink:user:alice-oid"))),
				subject.getPrincipals(EnilinkPrincipal.class));
		Assert.assertEquals(Set.of(new EnilinkGroupPrincipal(URIs.createURI("enilink:group:Partner.A.Read")),
						new EnilinkGroupPrincipal(URIs.createURI("enilink:group:Partner.A.Write"))),
				subject.getPrincipals(EnilinkGroupPrincipal.class));
		Assert.assertEquals(exp.getEpochSecond(), lastCallback.getExpiresAt().getEpochSecond());
	}

	@Test
	public void testGroupMapping() throws Exception {
		Map<String, String> options = new java.util.HashMap<>(OPTIONS);
		options.put("groupMapping", "Partner.A.Read = enilink:group:partner-a-readers");
		Subject subject = login(OidcTokenValidatorTest.sign(OidcTokenValidatorTest.key,
				OidcTokenValidatorTest.claims().build()), options);
		Assert.assertEquals(Set.of(new EnilinkGroupPrincipal(URIs.createURI("enilink:group:partner-a-readers")),
						new EnilinkGroupPrincipal(URIs.createURI("enilink:group:Partner.A.Write"))),
				subject.getPrincipals(EnilinkGroupPrincipal.class));
	}

	@Test
	public void testLinkAccounts() throws Exception {
		Map<String, String> options = new java.util.HashMap<>(OPTIONS);
		options.put("linkAccounts", "true");
		Subject subject = login(OidcTokenValidatorTest.sign(OidcTokenValidatorTest.key,
				OidcTokenValidatorTest.claims().build()), options);
		Assert.assertTrue(subject.getPrincipals(EnilinkPrincipal.class).isEmpty());
		Assert.assertEquals(Set.of(new OidcUserPrincipal("alice-oid")),
				subject.getPrincipals(OidcUserPrincipal.class));
	}

	@Test(expected = LoginException.class)
	public void testInvalidToken() throws Exception {
		login("not-a-jwt", OPTIONS);
	}

	@Test(expected = LoginException.class)
	public void testMissingOption() throws Exception {
		OidcLoginModule module = new OidcLoginModule();
		module.initialize(new Subject(), callbacks -> ((BearerTokenCallback) callbacks[0]).setToken("x"), Map.of(),
				Map.of("issuer", "https://login.example.org"));
		module.login();
	}

	@Test(expected = LoginException.class)
	public void testJwksUrlMustUseHttps() throws Exception {
		Map<String, String> options = new java.util.HashMap<>(OPTIONS);
		options.put("jwksUrl", "http://login.example.org/keys");
		OidcLoginModule module = new OidcLoginModule();
		module.initialize(new Subject(), callbacks -> ((BearerTokenCallback) callbacks[0]).setToken("x"), Map.of(),
				options);
		module.login();
	}
}
