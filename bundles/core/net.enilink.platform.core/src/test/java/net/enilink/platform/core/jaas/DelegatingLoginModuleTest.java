package net.enilink.platform.core.jaas;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import org.junit.Assert;
import org.junit.Test;

import net.enilink.platform.security.modules.LoginModuleFactory;

public class DelegatingLoginModuleTest {
	static class RecordingModule implements LoginModule {
		final List<String> calls = new ArrayList<>();
		Map<String, ?> options;

		@Override
		public void initialize(Subject subject, CallbackHandler handler, Map<String, ?> sharedState,
				Map<String, ?> options) {
			this.options = options;
			calls.add("initialize");
		}

		@Override
		public boolean login() {
			calls.add("login");
			return true;
		}

		@Override
		public boolean commit() {
			calls.add("commit");
			return true;
		}

		@Override
		public boolean abort() {
			calls.add("abort");
			return true;
		}

		@Override
		public boolean logout() {
			calls.add("logout");
			return true;
		}
	}

	static Map<String, Object> options(String module, LoginModuleFactory factory) {
		Map<String, Object> options = new HashMap<>();
		options.put("userMap", "[a:b]");
		options.put(DelegatingLoginModule.MODULE, module);
		if (factory != null) {
			options.put(DelegatingLoginModule.FACTORY, factory);
		}
		return options;
	}

	@Test
	public void testForwardsCallsAndRemovesInternalOptions() throws Exception {
		RecordingModule module = new RecordingModule();
		DelegatingLoginModule delegating = new DelegatingLoginModule();
		delegating.initialize(new Subject(), null, new HashMap<>(), options("recording", () -> module));
		Assert.assertTrue(delegating.login());
		Assert.assertTrue(delegating.commit());
		Assert.assertTrue(delegating.abort());
		Assert.assertTrue(delegating.logout());

		Assert.assertEquals(List.of("initialize", "login", "commit", "abort", "logout"), module.calls);
		Assert.assertEquals(Map.of("userMap", "[a:b]"), module.options);
	}

	@Test
	public void testWithoutFactoryOnlyLoginFails() throws Exception {
		DelegatingLoginModule delegating = new DelegatingLoginModule();
		delegating.initialize(new Subject(), null, new HashMap<>(), options("missing", null));
		try {
			delegating.login();
			Assert.fail("Login must fail");
		} catch (LoginException e) {
			Assert.assertEquals("Login module missing is not available.", e.getMessage());
		}
		Assert.assertFalse(delegating.commit());
		Assert.assertFalse(delegating.abort());
		Assert.assertFalse(delegating.logout());
	}

	@Test
	public void testFailingFactory() {
		DelegatingLoginModule delegating = new DelegatingLoginModule();
		delegating.initialize(new Subject(), null, new HashMap<>(), options("broken", () -> {
			throw new IllegalStateException("no database");
		}));
		try {
			delegating.login();
			Assert.fail("Login must fail");
		} catch (LoginException e) {
			Assert.assertEquals("Login module broken cannot be created: no database", e.getMessage());
		}
	}
}
