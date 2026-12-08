package net.enilink.platform.core.jaas;

import java.io.InputStream;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.AppConfigurationEntry.LoginModuleControlFlag;
import javax.security.auth.login.LoginContext;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import org.junit.Assert;
import org.junit.Test;

import com.sun.security.auth.UserPrincipal;
import com.sun.security.auth.module.LdapLoginModule;

import net.enilink.commons.util.Pair;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.IStatement;
import net.enilink.komma.core.LinkedHashGraph;
import net.enilink.komma.core.visitor.IDataVisitor;
import net.enilink.komma.model.ModelUtil;
import net.enilink.platform.security.modules.LoginModuleFactory;

public class LoginConfigurationTest {
	static final CallbackHandler NO_CALLBACKS = callbacks -> {
	};

	static class AcceptModule implements LoginModule {
		Subject subject;

		@Override
		public void initialize(Subject subject, CallbackHandler handler, Map<String, ?> sharedState,
				Map<String, ?> options) {
			this.subject = subject;
		}

		@Override
		public boolean login() {
			return true;
		}

		@Override
		public boolean commit() {
			subject.getPrincipals().add(new UserPrincipal("accepted"));
			return true;
		}

		@Override
		public boolean abort() {
			return true;
		}

		@Override
		public boolean logout() {
			return true;
		}
	}

	static class RejectModule implements LoginModule {
		String reason;

		@Override
		public void initialize(Subject subject, CallbackHandler handler, Map<String, ?> sharedState,
				Map<String, ?> options) {
			reason = (String) options.get("reason");
		}

		@Override
		public boolean login() throws LoginException {
			throw new LoginException(reason);
		}

		@Override
		public boolean commit() {
			return false;
		}

		@Override
		public boolean abort() {
			return true;
		}

		@Override
		public boolean logout() {
			return true;
		}
	}

	static final Map<String, LoginModuleFactory> FACTORIES = Map.of("accept", AcceptModule::new, "reject",
			RejectModule::new);

	static IGraph read(String resource) throws Exception {
		IGraph graph = new LinkedHashGraph();
		if (resource == null) {
			return graph;
		}
		try (InputStream in = LoginConfigurationTest.class.getClassLoader().getResourceAsStream(resource)) {
			ModelUtil.readData(in, "test:/" + resource, ModelUtil.mimeType(resource), new IDataVisitor<Void>() {
				@Override
				public Void visitBegin() {
					return null;
				}

				@Override
				public Void visitEnd() {
					return null;
				}

				@Override
				public Void visitStatement(IStatement stmt) {
					graph.add(stmt);
					return null;
				}
			});
		}
		return graph;
	}

	static LoginConfiguration configuration(String resource) throws Exception {
		return new LoginConfiguration(read(resource), name -> Optional.ofNullable(FACTORIES.get(name)));
	}

	@Test
	public void testEntriesKeepOrderFlagsAndOptions() throws Exception {
		AppConfigurationEntry[] entries = configuration("login-config.ttl").getAppConfigurationEntry("Stack");
		Assert.assertEquals(2, entries.length);

		Assert.assertEquals(DelegatingLoginModule.class.getName(), entries[0].getLoginModuleName());
		Assert.assertEquals(LoginModuleControlFlag.SUFFICIENT, entries[0].getControlFlag());
		Assert.assertEquals("reject", entries[0].getOptions().get(DelegatingLoginModule.MODULE));
		Assert.assertEquals("first module", entries[0].getOptions().get("reason"));

		Assert.assertEquals(LoginModuleControlFlag.REQUIRED, entries[1].getControlFlag());
		Assert.assertEquals("accept", entries[1].getOptions().get(DelegatingLoginModule.MODULE));
		Assert.assertSame(FACTORIES.get("accept"), entries[1].getOptions().get(DelegatingLoginModule.FACTORY));
		Assert.assertEquals("Typed literals are passed as strings", "true", entries[1].getOptions().get("enabled"));
		Assert.assertEquals("2", entries[1].getOptions().get("count"));
	}

	@Test
	public void testUnknownEntry() throws Exception {
		Assert.assertNull(configuration("login-config.ttl").getAppConfigurationEntry("Unknown"));
	}

	@Test
	public void testDefaultMethodWithoutConfiguration() throws Exception {
		LoginConfiguration configuration = configuration(null);
		Assert.assertEquals(List.of(new Pair<>("eniLINK", "eniLINK")), configuration.getLoginMethods());
		Assert.assertEquals(Optional.empty(), configuration.getBearerEntry());

		AppConfigurationEntry[] entries = configuration.getAppConfigurationEntry("eniLINK");
		Assert.assertEquals(1, entries.length);
		Assert.assertEquals("enilink", entries[0].getOptions().get(DelegatingLoginModule.MODULE));
		Assert.assertEquals("standalone", entries[0].getOptions().get("mode"));
	}

	@Test
	public void testLoginMethodsAndBearerEntry() throws Exception {
		LoginConfiguration configuration = configuration("login-config.ttl");
		Assert.assertEquals(List.of(new Pair<>("Always accept", "Accept"), new Pair<>("Stack", "Stack")),
				configuration.getLoginMethods());
		Assert.assertEquals(Optional.of("Bearer"), configuration.getBearerEntry());
	}

	@Test
	public void testSufficientModuleMayFail() throws Exception {
		LoginContext context = configuration("login-config.ttl").createContext("Stack", NO_CALLBACKS);
		context.login();
		Assert.assertEquals("accepted",
				context.getSubject().getPrincipals().stream().map(Principal::getName).findFirst().orElse(null));
	}

	@Test
	public void testMessageOfLoginModuleIsKept() throws Exception {
		LoginContext context = configuration("login-config.ttl").createContext("Reject", NO_CALLBACKS);
		try {
			context.login();
			Assert.fail("Login must fail");
		} catch (LoginException e) {
			Assert.assertEquals("rejected by test", e.getMessage());
		}
	}

	@Test
	public void testMissingModuleIsNamed() throws Exception {
		LoginContext context = configuration("login-config.ttl").createContext("Missing", NO_CALLBACKS);
		try {
			context.login();
			Assert.fail("Login must fail");
		} catch (LoginException e) {
			Assert.assertEquals("Login module no-such-module is not available.", e.getMessage());
		}
	}

	@Test
	public void testInvalidFlag() throws Exception {
		try {
			configuration("login-config.ttl").createContext("InvalidFlag", NO_CALLBACKS);
			Assert.fail("The flag must be rejected");
		} catch (LoginException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("mandatory"));
		}
	}

	@Test
	public void testExamples() throws Exception {
		LoginConfiguration configuration = configuration("config/login-examples.ttl");
		Assert.assertEquals(List.of(new Pair<>("eniLINK", "eniLINK"), new Pair<>("LDAP", "LDAP"),
				new Pair<>("Kerberos", "Kerberos")), configuration.getLoginMethods());
		Assert.assertEquals("The commented example must not enable bearer tokens.", Optional.empty(),
				configuration.getBearerEntry());
		for (String method : List.of("eniLINK", "LDAP", "Kerberos")) {
			for (AppConfigurationEntry entry : configuration.getAppConfigurationEntry(method)) {
				Object module = entry.getOptions().get(DelegatingLoginModule.MODULE);
				Assert.assertTrue(method + " uses an unknown module " + module, "enilink".equals(module)
						|| entry.getOptions().get(DelegatingLoginModule.FACTORY) != null);
			}
		}
	}

	@Test
	public void testJdkModuleByClassName() throws Exception {
		AppConfigurationEntry[] entries = configuration("login-config.ttl").getAppConfigurationEntry("LDAP");
		Object factory = entries[0].getOptions().get(DelegatingLoginModule.FACTORY);
		Assert.assertTrue(factory instanceof LoginModuleFactory);
		Assert.assertTrue(((LoginModuleFactory) factory).create() instanceof LdapLoginModule);
		Assert.assertEquals("ldaps://ldap.example.com:636/DC=example,DC=com",
				entries[0].getOptions().get("userProvider"));
	}
}
