package net.enilink.platform.security.modules;

import javax.security.auth.spi.LoginModule;

import org.osgi.service.component.annotations.Component;

@Component(property = LoginModuleFactory.NAME + "=usermap")
public class UserMapLoginModuleFactory implements LoginModuleFactory {
	@Override
	public LoginModule create() {
		return new UserMapLoginModule();
	}
}
