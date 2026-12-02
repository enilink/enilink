package net.enilink.platform.core.security;

import com.google.inject.Guice;
import net.enilink.komma.core.IEntity;
import net.enilink.komma.core.IEntityManager;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.KommaModule;
import net.enilink.komma.core.LinkedHashGraph;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.komma.model.IModelSet;
import net.enilink.komma.model.IModelSetFactory;
import net.enilink.komma.model.MODELS;
import net.enilink.komma.model.ModelPlugin;
import net.enilink.komma.model.ModelSetModule;
import net.enilink.platform.security.auth.AccountHelper;
import net.enilink.platform.security.auth.AuthModule;
import net.enilink.platform.security.auth.EnilinkGroupPrincipal;
import net.enilink.vocab.rdf.RDF;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import javax.security.auth.Subject;
import java.security.Principal;
import java.util.List;

/**
 * Tests how external IDs derived from JAAS principals map subjects to users.
 * <p>
 * This mirrors what {@code EnilinkLoginModule} does with {@code autoRegister}:
 * the first login creates a user and links all external IDs of the subject,
 * later logins look the user up by these IDs.
 */
public class ExternalIdsTest {
	IModelSet modelSet;

	/**
	 * A principal that identifies a single user.
	 */
	static class TestUserPrincipal implements Principal {
		final String name;

		TestUserPrincipal(String name) {
			this.name = name;
		}

		@Override
		public String getName() {
			return name;
		}

		@Override
		public String toString() {
			return name;
		}
	}

	/**
	 * A principal for a role or group that several users share, like a role
	 * from an OIDC token or a group from LDAP.
	 */
	static class TestGroupPrincipal implements Principal {
		final String name;

		TestGroupPrincipal(String name) {
			this.name = name;
		}

		@Override
		public String getName() {
			return name;
		}

		@Override
		public String toString() {
			return name;
		}
	}

	@Before
	public void beforeTest() {
		KommaModule module = ModelPlugin.createModelSetModule(getClass().getClassLoader());
		module.includeModule(new AuthModule());

		IModelSetFactory factory = Guice.createInjector(new ModelSetModule(module))
				.getInstance(IModelSetFactory.class);
		IGraph config = new LinkedHashGraph();
		URI msUri = URIs.createURI("test:modelSet");
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET);
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"));
		config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false);
		modelSet = factory.createModelSet(msUri, config);
	}

	@After
	public void afterTest() {
		modelSet.dispose();
	}

	static Subject subject(Principal... principals) {
		Subject subject = new Subject();
		for (Principal p : principals) {
			subject.getPrincipals().add(p);
		}
		return subject;
	}

	static final String USER_PRINCIPAL_CLASS = TestUserPrincipal.class.getName();

	Subject alice = subject(new TestUserPrincipal("alice-oid"),
			new TestGroupPrincipal("Partner.A.Read"));
	Subject bob = subject(new TestUserPrincipal("bob-oid"),
			new TestGroupPrincipal("Partner.A.Read"));

	/**
	 * Without a user principal class, all principals are used as before,
	 * including shared groups.
	 */
	@Test
	public void testWithoutUserPrincipalClassAllPrincipalsAreUsed() {
		Assert.assertEquals(2, AccountHelper.getExternalIds(alice).size());
		Assert.assertEquals(2, AccountHelper.getExternalIds(alice, null).size());
	}

	@Test
	public void testEnilinkGroupPrincipalsAreNeverExternalIds() {
		Subject subject = subject(new TestUserPrincipal("alice-oid"),
				new EnilinkGroupPrincipal(URIs.createURI("enilink:group:partner-a")));
		Assert.assertEquals(1, AccountHelper.getExternalIds(subject).size());
	}

	/**
	 * Two users share a group principal. With the user principal class set, the
	 * second user must not be resolved to the account of the first user only
	 * because of the shared group.
	 */
	@Test
	public void testSharedGroupPrincipalDoesNotIdentifyUser() {
		IEntityManager em = modelSet.getMetaDataManager();

		// first login of alice: auto-register and link her external IDs
		List<URI> aliceIds = AccountHelper.getExternalIds(alice, USER_PRINCIPAL_CLASS);
		Assert.assertEquals(1, aliceIds.size());
		IEntity aliceUser = AccountHelper.createUser(em, "alice", null);
		AccountHelper.linkExternalIds(em, aliceUser, aliceIds);

		// alice is found again by her external IDs
		Assert.assertEquals(aliceUser, AccountHelper.findUser(em, aliceIds));

		// bob has no account yet and must not be logged in as alice
		IEntity bobUser = AccountHelper.findUser(em,
				AccountHelper.getExternalIds(bob, USER_PRINCIPAL_CLASS));
		Assert.assertNull("bob must not be resolved to alice's account via a shared group principal.",
				bobUser);
	}

	/**
	 * Accounts registered before the user principal class was set are linked
	 * with the IDs of all principals. They must still be found once the option
	 * is set.
	 */
	@Test
	public void testAccountsLinkedWithAllPrincipalsAreStillFound() {
		IEntityManager em = modelSet.getMetaDataManager();

		IEntity aliceUser = AccountHelper.createUser(em, "alice", null);
		AccountHelper.linkExternalIds(em, aliceUser, AccountHelper.getExternalIds(alice));

		Assert.assertEquals(aliceUser, AccountHelper.findUser(em,
				AccountHelper.getExternalIds(alice, USER_PRINCIPAL_CLASS)));
	}
}
