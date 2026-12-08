package net.enilink.platform.core.jaas;

import static net.enilink.platform.core.jaas.LoginVocabulary.LOGIN;
import static net.enilink.platform.core.jaas.LoginVocabulary.LOGIN_BEARER;
import static net.enilink.platform.core.jaas.LoginVocabulary.LOGIN_METHOD;
import static net.enilink.platform.core.jaas.LoginVocabulary.LOGIN_MODULES;
import static net.enilink.platform.core.jaas.LoginVocabulary.LOGIN_NAME;
import static net.enilink.platform.core.jaas.LoginVocabulary.MODULE_FLAG;
import static net.enilink.platform.core.jaas.LoginVocabulary.MODULE_NAME;
import static net.enilink.platform.core.jaas.LoginVocabulary.OPTION_NAMESPACE;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.AppConfigurationEntry.LoginModuleControlFlag;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.LoginContext;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import net.enilink.commons.util.Pair;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.ILiteral;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.IStatement;
import net.enilink.platform.security.modules.LoginModuleFactory;
import net.enilink.vocab.rdf.RDF;
import net.enilink.vocab.rdfs.RDFS;

/**
 * JAAS configuration from the login configuration in config.ttl, see
 * {@link LoginVocabulary}.
 * <p>
 * Every entry uses {@link DelegatingLoginModule}. A module name is looked up
 * with <code>factories</code> first and then as class of a JDK login module,
 * e.g. <code>com.sun.security.auth.module.LdapLoginModule</code>.
 * <p>
 * Option values are passed as strings, since JDK login modules expect that.
 */
public class LoginConfiguration extends Configuration {
	/**
	 * Login method that is available without a login configuration.
	 */
	public static final String DEFAULT_METHOD = "eniLINK";

	private final IGraph config;

	private final Function<String, Optional<LoginModuleFactory>> factories;

	public LoginConfiguration(IGraph config, Function<String, Optional<LoginModuleFactory>> factories) {
		this.config = config;
		this.factories = factories;
	}

	/**
	 * Creates a login context for the entry with the given name.
	 * <p>
	 * The JVM-wide JAAS configuration is neither used nor changed, since runtimes
	 * like Karaf manage it themselves.
	 */
	public LoginContext createContext(String name, CallbackHandler handler) throws LoginException {
		Thread thread = Thread.currentThread();
		ClassLoader contextClassLoader = thread.getContextClassLoader();
		// the login context loads the modules with the current context class loader
		thread.setContextClassLoader(DelegatingLoginModule.class.getClassLoader());
		try {
			return new LoginContext(name, null, handler, this);
		} catch (IllegalArgumentException e) {
			throw new LoginException("Invalid login configuration " + name + ": " + e.getMessage());
		} finally {
			thread.setContextClassLoader(contextClassLoader);
		}
	}

	/**
	 * Returns label and name of the login methods for browser and workbench.
	 */
	public List<Pair<String, String>> getLoginMethods() {
		List<Pair<String, String>> methods = new ArrayList<>();
		for (Object method : config.filter(LOGIN, LOGIN_METHOD, null).objects()) {
			if (method instanceof IReference reference) {
				name(reference).ifPresent(name -> methods.add(new Pair<>(
						Optional.ofNullable(config.filter(reference, RDFS.PROPERTY_LABEL, null).objectString())
								.orElse(name), name)));
			}
		}
		return methods.isEmpty() ? List.of(new Pair<>(DEFAULT_METHOD, DEFAULT_METHOD)) : methods;
	}

	/**
	 * Returns the name of the entry for bearer tokens. Without one, bearer tokens
	 * are ignored.
	 */
	public Optional<String> getBearerEntry() {
		return config.filter(LOGIN, LOGIN_BEARER, null).objects().stream()
				.filter(IReference.class::isInstance).map(IReference.class::cast)
				.findFirst().flatMap(this::name);
	}

	@Override
	public AppConfigurationEntry[] getAppConfigurationEntry(String name) {
		Optional<IReference> entry = config.filter(null, LOGIN_NAME, null).stream()
				.filter(stmt -> stmt.getObject() instanceof ILiteral literal && name.equals(literal.getLabel()))
				.map(IStatement::getSubject).findFirst();
		if (entry.isEmpty()) {
			return DEFAULT_METHOD.equals(name)
					? new AppConfigurationEntry[] { entry("enilink", LoginModuleControlFlag.REQUIRED,
							new HashMap<>(Map.of("mode", "standalone"))) }
					: null;
		}
		return modules(name, entry.get()).stream().map(this::entry).toArray(AppConfigurationEntry[]::new);
	}

	private Optional<String> name(IReference entry) {
		return Optional.ofNullable(config.filter(entry, LOGIN_NAME, null).objectString());
	}

	private List<IReference> modules(String name, IReference entry) {
		List<IReference> modules = new ArrayList<>();
		Set<Object> seen = new HashSet<>();
		Object list = config.filter(entry, LOGIN_MODULES, null).objectValue();
		while (list instanceof IReference node && !RDF.NIL.equals(node) && seen.add(node)) {
			if (!(config.filter(node, RDF.PROPERTY_FIRST, null).objectValue() instanceof IReference module)) {
				throw new IllegalArgumentException("the modules of entry " + name + " must be resources");
			}
			modules.add(module);
			list = config.filter(node, RDF.PROPERTY_REST, null).objectValue();
		}
		if (modules.isEmpty()) {
			throw new IllegalArgumentException("entry " + name + " has no login modules");
		}
		return modules;
	}

	private AppConfigurationEntry entry(IReference module) {
		String name = config.filter(module, MODULE_NAME, null).objectString();
		if (name == null) {
			throw new IllegalArgumentException("a login module has no " + MODULE_NAME);
		}
		Map<String, Object> options = new HashMap<>();
		for (IStatement stmt : config.filter(module, null, null)) {
			String predicate = String.valueOf(stmt.getPredicate().getURI());
			if (predicate.startsWith(OPTION_NAMESPACE)) {
				Object value = stmt.getObject();
				options.put(predicate.substring(OPTION_NAMESPACE.length()),
						value instanceof ILiteral literal ? literal.getLabel()
								: value instanceof IReference reference && reference.getURI() != null
										? reference.getURI().toString()
										: String.valueOf(value));
			}
		}
		return entry(name, flag(config.filter(module, MODULE_FLAG, null).objectString()), options);
	}

	private AppConfigurationEntry entry(String module, LoginModuleControlFlag flag, Map<String, Object> options) {
		options.put(DelegatingLoginModule.MODULE, module);
		factories.apply(module).or(() -> jdkModule(module))
				.ifPresent(factory -> options.put(DelegatingLoginModule.FACTORY, factory));
		return new AppConfigurationEntry(DelegatingLoginModule.class.getName(), flag, options);
	}

	private static LoginModuleControlFlag flag(String flag) {
		if (flag == null) {
			return LoginModuleControlFlag.REQUIRED;
		}
		return switch (flag) {
		case "required" -> LoginModuleControlFlag.REQUIRED;
		case "requisite" -> LoginModuleControlFlag.REQUISITE;
		case "sufficient" -> LoginModuleControlFlag.SUFFICIENT;
		case "optional" -> LoginModuleControlFlag.OPTIONAL;
		default -> throw new IllegalArgumentException("unknown " + MODULE_FLAG + " " + flag);
		};
	}

	static Optional<LoginModuleFactory> jdkModule(String className) {
		Class<? extends LoginModule> type;
		try {
			type = Class.forName(className, false, ClassLoader.getSystemClassLoader()).asSubclass(LoginModule.class);
		} catch (ClassNotFoundException | ClassCastException e) {
			return Optional.empty();
		}
		return Optional.of(() -> {
			try {
				return type.getConstructor().newInstance();
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
		});
	}
}
