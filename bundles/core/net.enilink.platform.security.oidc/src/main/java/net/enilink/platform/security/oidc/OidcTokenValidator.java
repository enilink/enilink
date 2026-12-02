package net.enilink.platform.security.oidc;

import java.net.URL;
import java.text.ParseException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

/**
 * Validates OAuth 2.0 access tokens in JWT format that an OpenID Connect
 * provider issued, e.g. Microsoft Entra ID or Keycloak.
 * <p>
 * Only asymmetric signatures (RSA, EC) are accepted, since a shared HMAC
 * secret would let anyone who knows it issue tokens. <code>nbf</code> and
 * <code>exp</code> are checked with the default clock skew of Nimbus.
 */
public class OidcTokenValidator {
	public record Result(String user, List<String> groups, Instant expiresAt) {
	}

	public static class InvalidTokenException extends Exception {
		private static final long serialVersionUID = 1L;

		public InvalidTokenException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private final ConfigurableJWTProcessor<SecurityContext> processor;
	private final String userClaim;
	private final String groupsClaim;

	/**
	 * @param groupsClaim name of the claim with the user's roles or groups;
	 *                    dots address nested claims, e.g.
	 *                    <code>realm_access.roles</code> for Keycloak
	 */
	public OidcTokenValidator(JWKSource<SecurityContext> keys, String issuer, String audience,
	                          String userClaim, String groupsClaim) {
		Set<JWSAlgorithm> algorithms = new HashSet<>(JWSAlgorithm.Family.RSA);
		algorithms.addAll(JWSAlgorithm.Family.EC);
		DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
		// at+jwt: access tokens according to RFC 9068, null: no type header
		processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(new HashSet<>(Arrays.asList(
				JOSEObjectType.JWT, new JOSEObjectType("at+jwt"), null))));
		processor.setJWSKeySelector(new JWSVerificationKeySelector<>(algorithms, keys));
		// Nimbus probes these sets with contains(null), which Set.of() rejects
		processor.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(new HashSet<>(List.of(audience)),
				new JWTClaimsSet.Builder().issuer(issuer).build(), new HashSet<>(List.of(userClaim, "exp")), null));
		this.processor = processor;
		this.userClaim = userClaim;
		this.groupsClaim = groupsClaim;
	}

	/**
	 * Fetches the keys from <code>jwksUrl</code> and caches them; unknown key
	 * IDs trigger a refetch, so key rotation works without a restart.
	 */
	public static OidcTokenValidator forJwksUrl(URL jwksUrl, String issuer, String audience,
	                                            String userClaim, String groupsClaim) {
		if (!"https".equalsIgnoreCase(jwksUrl.getProtocol())) {
			throw new IllegalArgumentException("The JWKS URL must use https: " + jwksUrl);
		}
		JWKSource<SecurityContext> keys = JWKSourceBuilder.create(jwksUrl).retrying(true).build();
		return new OidcTokenValidator(keys, issuer, audience, userClaim, groupsClaim);
	}

	public Result validate(String token) throws InvalidTokenException {
		JWTClaimsSet claims;
		try {
			claims = processor.process(token, null);
		} catch (ParseException | BadJOSEException | JOSEException e) {
			throw new InvalidTokenException(e.getMessage(), e);
		}
		try {
			return new Result(claims.getStringClaim(userClaim), groups(claims),
					claims.getExpirationTime().toInstant());
		} catch (ParseException e) {
			throw new InvalidTokenException("Claim " + userClaim + " is not a string", e);
		}
	}

	private List<String> groups(JWTClaimsSet claims) {
		Object value = claims.getClaim(groupsClaim);
		if (value == null && groupsClaim.contains(".")) {
			value = claims.getClaims();
			for (String part : groupsClaim.split("\\.")) {
				value = value instanceof Map<?, ?> map ? map.get(part) : null;
			}
		}
		if (value instanceof Collection<?> values) {
			return values.stream().filter(v -> v != null).map(Object::toString)
					.map(String::trim).filter(v -> !v.isEmpty()).toList();
		}
		if (value instanceof String string) {
			// e.g. the space separated "scp" claim
			return List.of(string.trim().split("[\\s,]+")).stream().filter(v -> !v.isEmpty()).toList();
		}
		return List.of();
	}
}
