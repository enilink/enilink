package net.enilink.platform.security.oidc;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

public class OidcTokenValidatorTest {
	static final String ISSUER = "https://login.example.org/tenant/v2.0";
	static final String AUDIENCE = "api://linkedfactory-pod";

	static RSAKey key;
	static RSAKey otherKey;

	@BeforeClass
	public static void generateKeys() throws Exception {
		key = new RSAKeyGenerator(2048).keyID("key-1").generate();
		otherKey = new RSAKeyGenerator(2048).keyID("key-2").generate();
	}

	static OidcTokenValidator validator(String groupsClaim) {
		return new OidcTokenValidator(new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())), ISSUER, AUDIENCE,
				"oid", groupsClaim);
	}

	static JWTClaimsSet.Builder claims() {
		return new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).claim("oid", "alice-oid")
				.claim("roles", List.of("Partner.A.Read", "Partner.A.Write"))
				.expirationTime(Date.from(Instant.now().plusSeconds(600)));
	}

	static String sign(RSAKey signingKey, JWTClaimsSet claims) throws Exception {
		SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID())
				.type(JOSEObjectType.JWT).build(), claims);
		jwt.sign(new RSASSASigner(signingKey));
		return jwt.serialize();
	}

	static void assertRejected(String token) {
		try {
			validator("roles").validate(token);
			Assert.fail("Token must be rejected");
		} catch (OidcTokenValidator.InvalidTokenException expected) {
		}
	}

	@Test
	public void testValidToken() throws Exception {
		Instant exp = Instant.now().plusSeconds(600);
		OidcTokenValidator.Result result = validator("roles")
				.validate(sign(key, claims().expirationTime(Date.from(exp)).build()));
		Assert.assertEquals("alice-oid", result.user());
		Assert.assertEquals(List.of("Partner.A.Read", "Partner.A.Write"), result.groups());
		Assert.assertEquals(exp.getEpochSecond(), result.expiresAt().getEpochSecond());
	}

	@Test
	public void testRfc9068AccessTokenType() throws Exception {
		SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
				.type(new JOSEObjectType("at+jwt")).build(), claims().build());
		jwt.sign(new RSASSASigner(key));
		Assert.assertEquals("alice-oid", validator("roles").validate(jwt.serialize()).user());
	}

	@Test
	public void testNestedGroupsClaim() throws Exception {
		String token = sign(key, claims().claim("realm_access", Map.of("roles", List.of("reader"))).build());
		Assert.assertEquals(List.of("reader"), validator("realm_access.roles").validate(token).groups());
	}

	@Test
	public void testMissingGroupsClaimMeansNoGroups() throws Exception {
		Assert.assertEquals(List.of(), validator("groups").validate(sign(key, claims().build())).groups());
	}

	@Test
	public void testExpiredToken() throws Exception {
		assertRejected(sign(key, claims().expirationTime(Date.from(Instant.now().minusSeconds(3600))).build()));
	}

	@Test
	public void testWrongAudience() throws Exception {
		assertRejected(sign(key, claims().audience("api://other").build()));
	}

	@Test
	public void testWrongIssuer() throws Exception {
		assertRejected(sign(key, claims().issuer("https://evil.example.org").build()));
	}

	@Test
	public void testUnknownKey() throws Exception {
		assertRejected(sign(otherKey, claims().build()));
	}

	@Test
	public void testMissingUserClaim() throws Exception {
		assertRejected(sign(key, claims().claim("oid", null).build()));
	}

	@Test
	public void testHmacSignatureIsRejected() throws Exception {
		SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims().build());
		jwt.sign(new MACSigner(new byte[32]));
		assertRejected(jwt.serialize());
	}

	@Test
	public void testGarbage() {
		assertRejected("not-a-jwt");
	}
}
