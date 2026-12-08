package net.enilink.platform.core.jaas;

import java.util.HashMap;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import net.enilink.platform.security.modules.LoginModuleFactory;

/**
 * Forwards to a login module of another bundle or of the JDK. JAAS loads login
 * modules with a single class loader, which does not see these classes.
 * <p>
 * {@link LoginConfiguration} puts the module's name and factory into the
 * options. Without a factory the login fails with a message that names the
 * module.
 */
public class DelegatingLoginModule implements LoginModule {
	static final String MODULE = DelegatingLoginModule.class.getName() + ".module";

	static final String FACTORY = DelegatingLoginModule.class.getName() + ".factory";

	private LoginModule delegate;

	private String error;

	@Override
	public void initialize(Subject subject, CallbackHandler callbackHandler, Map<String, ?> sharedState,
			Map<String, ?> options) {
		Map<String, Object> moduleOptions = new HashMap<>(options);
		Object module = moduleOptions.remove(MODULE);
		if (!(moduleOptions.remove(FACTORY) instanceof LoginModuleFactory factory)) {
			error = "Login module " + module + " is not available.";
			return;
		}
		try {
			delegate = factory.create();
		} catch (RuntimeException e) {
			error = "Login module " + module + " cannot be created: " + e.getMessage();
			return;
		}
		delegate.initialize(subject, callbackHandler, sharedState, moduleOptions);
	}

	@Override
	public boolean login() throws LoginException {
		if (delegate == null) {
			throw new LoginException(error);
		}
		return delegate.login();
	}

	// JAAS also calls the following methods if login() failed, e.g. for optional modules

	@Override
	public boolean commit() throws LoginException {
		return delegate != null && delegate.commit();
	}

	@Override
	public boolean abort() throws LoginException {
		return delegate != null && delegate.abort();
	}

	@Override
	public boolean logout() throws LoginException {
		return delegate != null && delegate.logout();
	}
}
