package net.enilink.platform.core.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Test;

import com.google.inject.Guice;

import net.enilink.komma.core.BlankNode;
import net.enilink.komma.core.IEntityManager;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.KommaModule;
import net.enilink.komma.core.LinkedHashGraph;
import net.enilink.komma.core.Statement;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.komma.model.IModel;
import net.enilink.komma.model.IModelSet;
import net.enilink.komma.model.IModelSetFactory;
import net.enilink.komma.model.MODELS;
import net.enilink.komma.model.ModelPlugin;
import net.enilink.komma.model.ModelSetModule;
import net.enilink.platform.security.auth.AuthModule;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.foaf.FOAF;
import net.enilink.vocab.rdf.RDF;

/**
 * Tests for {@link SecurityUtil#readableModels}.
 */
public class ReadableModelsTest {
	final static URI alice = SecurityUtil.usernameToUri("alice");
	final static URI bob = SecurityUtil.usernameToUri("bob");
	final static URI group = URIs.createURI("enilink:group:readers");

	// created in reverse order to test the sorting
	final static URI publicModel = URIs.createURI("http://enilink.net/test/c-public");
	final static URI groupModel = URIs.createURI("http://enilink.net/test/b-group");
	final static URI privateModel = URIs.createURI("http://enilink.net/test/a-private");

	IModelSet modelSet;

	IModelSet createModelSet(boolean secure) {
		KommaModule module = ModelPlugin.createModelSetModule(getClass().getClassLoader());
		if (secure) {
			module.includeModule(new AuthModule());
			module.addBehaviour(SecureModelSetSupport.class);
			module.addConcept(ISecureEntity.class);
			module.addBehaviour(SecureEntitySupport.class);
		}
		IModelSetFactory factory = Guice.createInjector(new ModelSetModule(module))
				.getInstance(IModelSetFactory.class);
		IGraph config = new LinkedHashGraph();
		URI msUri = URIs.createURI("test:modelSet");
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET);
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"));
		config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false);
		IModelSet ms = factory.createModelSet(msUri, config);

		ms.createModel(publicModel);
		ms.createModel(groupModel);
		ms.createModel(privateModel);

		IEntityManager em = ms.getMetaDataManager();
		// like ModelSetManager, required for public access by acl:agentClass foaf:Agent
		em.add(new Statement(SecurityUtil.UNKNOWN_USER, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT));
		// registered users are agents, too
		em.add(new Statement(alice, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT));
		em.add(new Statement(bob, RDF.PROPERTY_TYPE, FOAF.TYPE_AGENT));
		em.add(new Statement(privateModel, WEBACL.PROPERTY_OWNER, alice));
		em.add(new Statement(groupModel, WEBACL.PROPERTY_OWNER, alice));
		em.add(new Statement(publicModel, WEBACL.PROPERTY_OWNER, alice));
		BlankNode groupAuth = new BlankNode();
		em.add(Arrays.asList(new Statement(groupAuth, WEBACL.PROPERTY_ACCESSTO, groupModel),
				new Statement(groupAuth, WEBACL.PROPERTY_AGENT, group),
				new Statement(groupAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)));
		BlankNode publicAuth = new BlankNode();
		em.add(Arrays.asList(new Statement(publicAuth, WEBACL.PROPERTY_ACCESSTO, publicModel),
				new Statement(publicAuth, WEBACL.PROPERTY_AGENTCLASS, FOAF.TYPE_AGENT),
				new Statement(publicAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)));
		return ms;
	}

	@After
	public void afterTest() {
		if (modelSet != null) {
			modelSet.dispose();
		}
	}

	List<URI> readable(URI... agents) {
		return SecurityUtil.readableModels(modelSet, Arrays.asList(agents)).stream().map(IModel::getURI)
				.collect(Collectors.toList());
	}

	@Test
	public void ownerReadsAll() {
		modelSet = createModelSet(true);
		assertEquals(Arrays.asList(privateModel, groupModel, publicModel), readable(alice));
	}

	@Test
	public void otherUserReadsPublicAndGroupModels() {
		modelSet = createModelSet(true);
		assertEquals(Collections.singletonList(publicModel), readable(bob));
		// bob with the group as an additional agent
		assertEquals(Arrays.asList(groupModel, publicModel), readable(bob, group));
	}

	@Test
	public void anonymousReadsPublicModels() {
		modelSet = createModelSet(true);
		assertEquals(Collections.singletonList(publicModel), readable(SecurityUtil.UNKNOWN_USER));
		assertEquals(Collections.emptyList(), readable());
	}

	void grantModelClass(IReference agentProperty, IReference agent, IReference modelClass, IReference mode) {
		BlankNode auth = new BlankNode();
		modelSet.getMetaDataManager().add(Arrays.asList(new Statement(auth, WEBACL.PROPERTY_ACCESSTOCLASS, modelClass),
				new Statement(auth, agentProperty, agent), new Statement(auth, WEBACL.PROPERTY_MODE, mode)));
	}

	@Test
	public void everyModelIsReadableOnlyWithAccessToTheModelClass() {
		modelSet = createModelSet(true);
		ISecureModelSet sms = (ISecureModelSet) modelSet;
		// access to single models isn't access to every model, not even for the owner
		assertFalse(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(SecurityUtil.UNKNOWN_USER)));
		assertFalse(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(alice)));
		assertTrue(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(SecurityUtil.SYSTEM_USER)));
	}

	@Test
	public void everyModelIsReadableByMembersOfAGroupWithAccessToTheModelClass() {
		modelSet = createModelSet(true);
		// like the configurations group-admin.ttl and acl-anonymous-all.ttl
		URI admins = URIs.createURI("enilink:group:Administrators");
		modelSet.getMetaDataManager().add(new Statement(admins, FOAF.PROPERTY_MEMBER, SecurityUtil.UNKNOWN_USER));
		grantModelClass(WEBACL.PROPERTY_AGENT, admins, MODELS.TYPE_MODEL, WEBACL.MODE_CONTROL);
		ISecureModelSet sms = (ISecureModelSet) modelSet;
		assertTrue(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(SecurityUtil.UNKNOWN_USER)));
		assertFalse(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(bob)));
		assertTrue(SecurityUtil.isEveryModelReadableBy(sms, Arrays.asList(bob, admins)));
	}

	@Test
	public void everyModelIsReadableByAnAgentClassWithReadAccessToTheModelClass() {
		modelSet = createModelSet(true);
		grantModelClass(WEBACL.PROPERTY_AGENTCLASS, FOAF.TYPE_AGENT, MODELS.TYPE_MODEL, WEBACL.MODE_READ);
		assertTrue(((ISecureModelSet) modelSet).isEveryModelReadableBy(SecurityUtil.UNKNOWN_USER));
		assertTrue(((ISecureModelSet) modelSet).isEveryModelReadableBy(bob));
	}

	@Test
	public void everyModelIsNotReadableWithoutReadMode() {
		modelSet = createModelSet(true);
		grantModelClass(WEBACL.PROPERTY_AGENTCLASS, FOAF.TYPE_AGENT, MODELS.TYPE_MODEL, WEBACL.MODE_APPEND);
		// access to another class of models
		grantModelClass(WEBACL.PROPERTY_AGENT, bob, MODELS.NAMESPACE_URI.appendLocalPart("OtherModel"),
				WEBACL.MODE_READ);
		assertFalse(((ISecureModelSet) modelSet).isEveryModelReadableBy(SecurityUtil.UNKNOWN_USER));
		assertFalse(((ISecureModelSet) modelSet).isEveryModelReadableBy(bob));
	}

	@Test
	public void nonSecureModelSetReturnsAll() {
		modelSet = createModelSet(false);
		assertEquals(Arrays.asList(privateModel, groupModel, publicModel), readable(SecurityUtil.UNKNOWN_USER));
	}
}
