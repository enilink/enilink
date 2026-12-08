package net.enilink.platform.core.security;

import net.enilink.commons.util.Pair;
import net.enilink.platform.core.UseService;
import net.enilink.platform.core.jaas.LoginConfiguration;
import net.enilink.platform.core.jaas.LoginService;
import net.enilink.platform.security.auth.BearerAuthenticator;

import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.LoginContext;
import javax.security.auth.login.LoginException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

public class LoginUtil {
	public static Boolean REQUIRE_LOGIN = "true".equalsIgnoreCase(System.getProperty("enilink.loginrequired"));

	static final Duration BEARER_MAX_CACHE_TIME = Duration.ofMinutes(5);

	static final int BEARER_MAX_CACHE_SIZE = 10000;

	private static Optional<LoginConfiguration> getConfiguration() {
		return Optional.ofNullable(new UseService<LoginService, LoginConfiguration>(LoginService.class) {
			@Override
			protected LoginConfiguration withService(LoginService service) {
				return service.getConfiguration();
			}
		}.getResult());
	}

	/**
	 * Creates a login context for an entry of the login configuration, e.g. a
	 * login method.
	 */
	public static LoginContext createLoginContext(String name, CallbackHandler handler) throws LoginException {
		LoginConfiguration configuration = getConfiguration()
				.orElseThrow(() -> new LoginException("The login service is not available."));
		return configuration.createContext(name, handler);
	}

	/**
	 * Creates an authenticator for bearer tokens, or none if the login
	 * configuration has no entry for them. Then bearer tokens are ignored.
	 */
	public static Optional<BearerAuthenticator> createBearerAuthenticator() {
		return getConfiguration().flatMap(LoginConfiguration::getBearerEntry)
				.map(name -> new BearerAuthenticator(handler -> {
					LoginContext context = createLoginContext(name, handler);
					context.login();
					return context.getSubject();
				}, BEARER_MAX_CACHE_TIME, BEARER_MAX_CACHE_SIZE));
	}

	/**
	 * Returns label and name of the login methods.
	 */
	public static List<Pair<String, String>> getLoginMethods() {
		return getConfiguration().map(LoginConfiguration::getLoginMethods).orElse(
				List.of(new Pair<>(LoginConfiguration.DEFAULT_METHOD, LoginConfiguration.DEFAULT_METHOD)));
	}
}
