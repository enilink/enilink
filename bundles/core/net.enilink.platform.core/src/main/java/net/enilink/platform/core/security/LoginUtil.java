package net.enilink.platform.core.security;

import net.enilink.commons.util.Pair;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.platform.core.Config;
import net.enilink.platform.core.UseService;
import net.enilink.platform.security.auth.BearerAuthenticator;
import net.enilink.vocab.rdfs.RDFS;
import org.eclipse.equinox.security.auth.ILoginContext;
import org.eclipse.equinox.security.auth.LoginContextFactory;
import org.osgi.framework.FrameworkUtil;

import javax.security.auth.login.Configuration;
import javax.security.auth.login.LoginException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.security.NoSuchAlgorithmException;
import java.security.URIParameter;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class LoginUtil {
	static URI configURI = URIs.createURI("plugin://net.enilink.platform.core/Login/");

	public static Boolean REQUIRE_LOGIN = "true".equalsIgnoreCase(System.getProperty("enilink.loginrequired"));

	static final String DEFAULT_BEARER_JAAS_CONFIG_NAME = "Bearer";

	static final Duration BEARER_MAX_CACHE_TIME = Duration.ofMinutes(5);

	static final int BEARER_MAX_CACHE_SIZE = 10000;

	public static URL getJaasConfigUrl() {
		return new UseService<Config, URL>(Config.class) {
			@Override
			protected URL withService(Config config) {
				return Optional.ofNullable(config.filter(configURI,
						configURI.appendLocalPart("jaasConfigUrl"), null).objectString()).map(url -> {
					try {
						return new java.net.URI(url).toURL();
					} catch (MalformedURLException | URISyntaxException e) {
						return null;
					}
				}).orElse(FrameworkUtil.getBundle(getClass()).getResource("/config/jaas.conf"));
			}
		}.getResult();
	}

	/**
	 * Name of the JAAS configuration for bearer tokens, from
	 * <code>Login/bearerJaasConfigName</code> in the configuration.
	 */
	public static String getBearerJaasConfigName() {
		return new UseService<Config, String>(Config.class) {
			@Override
			protected String withService(Config config) {
				return Optional.ofNullable(config.filter(configURI,
						configURI.appendLocalPart("bearerJaasConfigName"), null).objectString())
						.orElse(DEFAULT_BEARER_JAAS_CONFIG_NAME);
			}
		}.getResult();
	}

	/**
	 * Creates an authenticator for bearer tokens, or none if neither the JAAS
	 * file nor the JAAS configuration of the runtime has an entry for
	 * {@link #getBearerJaasConfigName()}. Then bearer tokens are ignored as
	 * before.
	 */
	public static Optional<BearerAuthenticator> createBearerAuthenticator() {
		String name = getBearerJaasConfigName();
		URL jaasConfigUrl = getJaasConfigUrl();
		if (!hasJaasConfigEntry(jaasConfigUrl, name)) {
			return Optional.empty();
		}
		return Optional.of(new BearerAuthenticator(handler -> {
			ILoginContext context = LoginContextFactory.createContext(name, jaasConfigUrl, handler);
			try {
				context.login();
			} catch (LoginException e) {
				throw reasonOf(e);
			}
			return context.getSubject();
		}, BEARER_MAX_CACHE_TIME, BEARER_MAX_CACHE_SIZE));
	}

	/**
	 * Karaf, for example, logs in with the entries of its own JAAS
	 * configuration and ignores the JAAS file.
	 */
	static boolean hasJaasConfigEntry(URL jaasConfigUrl, String name) {
		return readJaasConfig(jaasConfigUrl).getAppConfigurationEntry(name) != null
				|| activeJaasConfig().map(c -> c.getAppConfigurationEntry(name) != null).orElse(false);
	}

	private static Configuration readJaasConfig(URL jaasConfigUrl) {
		try {
			// parses the same file format as Equinox
			return Configuration.getInstance("JavaLoginConfig", new URIParameter(jaasConfigUrl.toURI()));
		} catch (NoSuchAlgorithmException | URISyntaxException e) {
			throw new IllegalStateException("Cannot read JAAS configuration " + jaasConfigUrl, e);
		}
	}

	private static Optional<Configuration> activeJaasConfig() {
		try {
			return Optional.of(Configuration.getConfiguration());
		} catch (SecurityException e) {
			// no JAAS configuration is installed
			return Optional.empty();
		}
	}

	/**
	 * Equinox replaces the message of the login modules, e.g. why a token was
	 * rejected, with a generic one and keeps the original as cause.
	 */
	static LoginException reasonOf(LoginException e) {
		return e.getCause() instanceof LoginException cause ? cause : e;
	}

	public static List<Pair<String, String>> getLoginMethods() {
		return new UseService<Config, List<Pair<String, String>>>(Config.class) {
			@Override
			protected List<Pair<String, String>> withService(Config config) {
				List<Pair<String, String>> methods = config.filter(configURI, configURI.appendLocalPart("loginModule"), null).objects().stream()
						.filter(v -> v instanceof IReference).flatMap(module -> {
							Optional<String> name = Optional.ofNullable(config.filter((IReference) module,
									configURI.appendLocalPart("jaasConfigName"), null).objectString());
							Optional<String> label = Optional.ofNullable(config.filter((IReference) module,
									RDFS.PROPERTY_LABEL, null).objectString());

							if (name.isPresent()) {
								return Stream.of(name.map(n -> new Pair<>(label.orElse(n), n)).get());
							} else {
								return Stream.empty();
							}
						}).collect(Collectors.toList());
				if (methods.isEmpty()) {
					return Arrays.asList(new Pair<>("eniLINK", "eniLINK"));
				} else {
					return methods;
				}
			}
		}.getResult();
	}
}
