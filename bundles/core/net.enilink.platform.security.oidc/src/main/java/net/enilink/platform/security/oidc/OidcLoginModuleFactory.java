package net.enilink.platform.security.oidc;

import javax.security.auth.spi.LoginModule;

import org.osgi.service.component.annotations.Component;

import net.enilink.platform.security.modules.LoginModuleFactory;

@Component(property = LoginModuleFactory.NAME + "=oidc")
public class OidcLoginModuleFactory implements LoginModuleFactory {
	@Override
	public LoginModule create() {
		return new OidcLoginModule();
	}
}
