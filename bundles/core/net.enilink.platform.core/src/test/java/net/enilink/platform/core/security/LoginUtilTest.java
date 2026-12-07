package net.enilink.platform.core.security;

import java.net.URL;
import java.util.Map;

import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.FailedLoginException;
import javax.security.auth.login.LoginException;

import org.junit.Assert;
import org.junit.Test;

public class LoginUtilTest {
	@Test
	public void testBearerIsDisabledInDefaultJaasConfig() {
		URL jaasConfig = getClass().getResource("/config/jaas.conf");
		Assert.assertTrue(LoginUtil.hasJaasConfigEntry(jaasConfig, "eniLINK"));
		Assert.assertFalse("The commented example must not enable bearer tokens.",
				LoginUtil.hasJaasConfigEntry(jaasConfig, LoginUtil.DEFAULT_BEARER_JAAS_CONFIG_NAME));
	}

	@Test
	public void testBearerIsEnabledByTheJaasConfigOfTheRuntime() {
		URL jaasConfig = getClass().getResource("/config/jaas.conf");
		Configuration previous = activeConfigOrNull();
		Configuration.setConfiguration(new Configuration() {
			@Override
			public AppConfigurationEntry[] getAppConfigurationEntry(String name) {
				return LoginUtil.DEFAULT_BEARER_JAAS_CONFIG_NAME.equals(name)
						? new AppConfigurationEntry[] { new AppConfigurationEntry("BearerModule",
								AppConfigurationEntry.LoginModuleControlFlag.REQUIRED, Map.of()) }
						: null;
			}
		});
		try {
			Assert.assertTrue(LoginUtil.hasJaasConfigEntry(jaasConfig, LoginUtil.DEFAULT_BEARER_JAAS_CONFIG_NAME));
		} finally {
			Configuration.setConfiguration(previous);
		}
	}

	@Test
	public void testReasonOfKeepsTheMessageOfTheLoginModule() {
		LoginException reason = new FailedLoginException("Wrong audience");
		LoginException generic = new LoginException("Failed to log in.");
		generic.initCause(reason);
		Assert.assertSame(reason, LoginUtil.reasonOf(generic));

		LoginException withoutCause = new LoginException("No bearer token");
		Assert.assertSame(withoutCause, LoginUtil.reasonOf(withoutCause));
	}

	private static Configuration activeConfigOrNull() {
		try {
			return Configuration.getConfiguration();
		} catch (SecurityException e) {
			return null;
		}
	}
}
