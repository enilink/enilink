package net.enilink.platform.security.modules;

import javax.security.auth.spi.LoginModule;

/**
 * Provides a login module as OSGi service, so that the login configuration can
 * refer to it by the name in the service property {@link #NAME}.
 * <p>
 * A factory is needed because a login module keeps state for one login.
 */
public interface LoginModuleFactory {
	String NAME = "enilink.loginModule";

	LoginModule create();
}
