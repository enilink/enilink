package net.enilink.platform.core.jaas;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;

import net.enilink.platform.core.Config;
import net.enilink.platform.security.modules.LoginModuleFactory;

/**
 * Provides the login configuration from config.ttl together with the login
 * modules that are registered as {@link LoginModuleFactory}.
 * <p>
 * Immediate, since a configuration is used after the service has been
 * released, and a delayed component would then unbind the factories.
 */
@Component(service = LoginService.class, immediate = true)
public class LoginService {
	private Config config;

	private final Map<String, LoginModuleFactory> factories = new ConcurrentHashMap<>();

	@Reference
	void setConfig(Config config) {
		this.config = config;
	}

	@Reference(cardinality = ReferenceCardinality.MULTIPLE, policy = ReferencePolicy.DYNAMIC)
	void addFactory(LoginModuleFactory factory, Map<String, Object> properties) {
		Object name = properties.get(LoginModuleFactory.NAME);
		if (name != null) {
			factories.put(name.toString(), factory);
		}
	}

	void removeFactory(LoginModuleFactory factory) {
		factories.values().removeIf(f -> f == factory);
	}

	public LoginConfiguration getConfiguration() {
		return new LoginConfiguration(config, name -> Optional.ofNullable(factories.get(name)));
	}
}
