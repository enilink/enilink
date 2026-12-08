package net.enilink.platform.core.jaas;

import javax.security.auth.spi.LoginModule;

import org.osgi.service.component.annotations.Component;

import net.enilink.platform.security.modules.LoginModuleFactory;

@Component(property = LoginModuleFactory.NAME + "=enilink")
public class EnilinkLoginModuleFactory implements LoginModuleFactory {
	@Override
	public LoginModule create() {
		return new EnilinkLoginModule();
	}
}
