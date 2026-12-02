package net.enilink.platform.core.security;

import java.net.URL;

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
}
