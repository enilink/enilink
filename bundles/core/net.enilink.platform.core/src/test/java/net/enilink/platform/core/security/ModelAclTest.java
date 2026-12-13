package net.enilink.platform.core.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.inject.Guice;

import net.enilink.komma.core.BlankNode;
import net.enilink.komma.core.IEntityManager;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.ITransaction;
import net.enilink.komma.core.KommaModule;
import net.enilink.komma.core.LinkedHashGraph;
import net.enilink.komma.core.Literal;
import net.enilink.komma.core.Statement;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.komma.model.IModel;
import net.enilink.komma.model.IModelSet;
import net.enilink.komma.model.IModelSetFactory;
import net.enilink.komma.model.MODELS;
import net.enilink.komma.model.ModelPlugin;
import net.enilink.komma.model.ModelSetModule;
import net.enilink.platform.core.security.ModelAcl.ModelAclException;
import net.enilink.platform.security.auth.AuthModule;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.foaf.FOAF;
import net.enilink.vocab.rdf.RDF;
import net.enilink.vocab.rdfs.RDFS;

public class ModelAclTest {
	final static URI alice = SecurityUtil.usernameToUri("alice");
	final static URI bob = SecurityUtil.usernameToUri("bob");
	final static URI carl = SecurityUtil.usernameToUri("carl");
	final static URI sharedAuth = URIs.createURI("urn:auth:shared");

	final BlankNode bobAuth = new BlankNode();

	IModelSet modelSet;
	IModel model1, model2;

	@Before
	public void beforeTest() {
		KommaModule module = ModelPlugin.createModelSetModule(getClass().getClassLoader());
		module.includeModule(new AuthModule());
		module.addBehaviour(SecureModelSetSupport.class);
		module.addConcept(ISecureEntity.class);
		module.addBehaviour(SecureEntitySupport.class);

		IModelSetFactory factory = Guice.createInjector(new ModelSetModule(module))
				.getInstance(IModelSetFactory.class);
		IGraph config = new LinkedHashGraph();
		URI msUri = URIs.createURI("test:modelSet");
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET);
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"));
		config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"), false);
		modelSet = factory.createModelSet(msUri, config);

		model1 = modelSet.createModel(URIs.createURI("http://enilink.net/test/model1"));
		model2 = modelSet.createModel(URIs.createURI("http://enilink.net/test/model2"));

		IEntityManager em = modelSet.getMetaDataManager();
		em.add(new Statement(model1.getURI(), WEBACL.PROPERTY_OWNER, alice));
		// bob controls model1
		em.add(Arrays.asList(new Statement(bobAuth, WEBACL.PROPERTY_ACCESSTO, model1.getURI()),
				new Statement(bobAuth, WEBACL.PROPERTY_AGENT, bob),
				new Statement(bobAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_CONTROL)));
		// carl may read model1 and model2 by a shared authorization
		em.add(Arrays.asList(new Statement(sharedAuth, WEBACL.PROPERTY_ACCESSTO, model1.getURI()),
				new Statement(sharedAuth, WEBACL.PROPERTY_ACCESSTO, model2.getURI()),
				new Statement(sharedAuth, WEBACL.PROPERTY_AGENT, carl),
				new Statement(sharedAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ)));
	}

	@After
	public void afterTest() {
		modelSet.dispose();
	}

	ModelAcl acl(IModel model) {
		return new ModelAcl(modelSet, model.getURI());
	}

	ISecureModelSet secure() {
		return (ISecureModelSet) modelSet;
	}

	IGraph grant(IReference model, IReference agent, IReference... modes) {
		IGraph graph = new LinkedHashGraph();
		BlankNode auth = new BlankNode();
		graph.add(auth, RDF.PROPERTY_TYPE, WEBACL.TYPE_AUTHORIZATION);
		graph.add(auth, WEBACL.PROPERTY_ACCESSTO, model);
		graph.add(auth, WEBACL.PROPERTY_AGENT, agent);
		for (IReference mode : modes) {
			graph.add(auth, WEBACL.PROPERTY_MODE, mode);
		}
		return graph;
	}

	void expect(ModelAclException.Reason reason, Runnable r) {
		try {
			r.run();
			fail("Expected " + reason);
		} catch (ModelAclException e) {
			assertEquals(e.getMessage(), reason, e.getReason());
		}
	}

	@Test
	public void readShowsOwnerAndOnlyGrantsForTheModel() {
		IGraph graph = acl(model1).read();
		assertTrue(graph.contains(model1.getURI(), WEBACL.PROPERTY_OWNER, alice));
		assertTrue(graph.contains(null, WEBACL.PROPERTY_AGENT, bob));
		assertTrue(graph.contains(sharedAuth, WEBACL.PROPERTY_AGENT, carl));
		// the grant of the shared authorization for model2 is hidden
		assertFalse(graph.contains(null, WEBACL.PROPERTY_ACCESSTO, model2.getURI()));
		// internal blank node identifiers are not revealed
		assertFalse(graph.contains(bobAuth, null, null));
	}

	@Test
	public void replaceKeepsSharedGrantsForOtherModels() {
		acl(model1).replace(grant(model1.getURI(), carl, WEBACL.MODE_WRITE), List.of(alice));

		assertFalse(SecurityUtil.isReadableBy(secure(), model1.getURI(), List.of(bob)));
		assertEquals(WEBACL.MODE_WRITE, secure().writeModeFor(model1.getURI(), carl));
		// carl may still read model2
		assertTrue(secure().isReadableBy(model2.getURI(), carl));
		assertEquals(1, acl(model2).read().filter(null, WEBACL.PROPERTY_AGENT, carl).size());
	}

	@Test
	public void namedAuthorizationsAreStoredAsNewNodes() {
		IGraph graph = new LinkedHashGraph();
		graph.add(sharedAuth, WEBACL.PROPERTY_ACCESSTO, model1.getURI());
		graph.add(sharedAuth, WEBACL.PROPERTY_AGENT, bob);
		graph.add(sharedAuth, WEBACL.PROPERTY_MODE, WEBACL.MODE_CONTROL);
		graph.add(sharedAuth, RDFS.PROPERTY_LABEL, new Literal("bob"));
		acl(model1).replace(graph, List.of(bob));

		// bob must not gain any access to model2 through the existing shared authorization
		assertNull(secure().writeModeFor(model2.getURI(), bob));
		assertFalse(secure().isReadableBy(model2.getURI(), bob));
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), bob));
	}

	@Test
	public void invalidDocumentsAreRejected() {
		ModelAcl acl = acl(model1);
		// access to another model
		expect(ModelAclException.Reason.INVALID,
				() -> acl.replace(grant(model2.getURI(), bob, WEBACL.MODE_READ), List.of(alice)));
		// unsupported mode
		expect(ModelAclException.Reason.INVALID,
				() -> acl.replace(grant(model1.getURI(), bob, URIs.createURI("urn:mode")), List.of(alice)));
		// missing mode
		expect(ModelAclException.Reason.INVALID, () -> acl.replace(grant(model1.getURI(), bob), List.of(alice)));
		// access to classes
		IGraph classGrant = grant(model1.getURI(), bob, WEBACL.MODE_READ);
		classGrant.add(classGrant.subjects().iterator().next(), WEBACL.PROPERTY_ACCESSTOCLASS, FOAF.TYPE_AGENT);
		expect(ModelAclException.Reason.INVALID, () -> acl.replace(classGrant, List.of(alice)));
		// other statements about the model
		IGraph modelData = new LinkedHashGraph();
		modelData.add(model1.getURI(), RDFS.PROPERTY_LABEL, new Literal("x"));
		expect(ModelAclException.Reason.INVALID, () -> acl.replace(modelData, List.of(alice)));

		// nothing has changed
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), bob));
	}

	@Test
	public void onlyTheOwnerMayChangeTheOwner() {
		// fill caches with the access modes of the current owner
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), alice));
		assertTrue(secure().isReadableBy(model1.getURI(), alice));
		IGraph graph = acl(model1).read();
		graph.remove(model1.getURI(), WEBACL.PROPERTY_OWNER, alice);
		graph.add(model1.getURI(), WEBACL.PROPERTY_OWNER, bob);
		expect(ModelAclException.Reason.FORBIDDEN, () -> acl(model1).replace(graph, List.of(bob)));
		assertEquals(alice, acl(model1).getOwner());

		acl(model1).replace(graph, List.of(alice));
		assertEquals(bob, acl(model1).getOwner());
		// the owner change is effective, alice gave away her control access
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), bob));
		assertFalse(secure().isReadableBy(model1.getURI(), alice));
	}

	@Test
	public void omittedOwnerIsKept() {
		acl(model1).clear(List.of(alice));
		assertEquals(alice, acl(model1).getOwner());
		assertEquals(1, acl(model1).read().size());
		assertFalse(secure().isReadableBy(model1.getURI(), bob));
	}

	@Test
	public void agentsCanNotRemoveTheirOwnControlAccess() {
		expect(ModelAclException.Reason.CONFLICT,
				() -> acl(model1).replace(grant(model1.getURI(), bob, WEBACL.MODE_READ), List.of(bob)));
		// the change has been rolled back
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), bob));
		assertTrue(secure().isReadableBy(model1.getURI(), carl));
	}

	@Test
	public void rejectedChangesAreRevertedWithinTransactionsOfTheCaller() {
		ITransaction tx = modelSet.getMetaDataManager().getTransaction();
		tx.begin();
		try {
			expect(ModelAclException.Reason.CONFLICT,
					() -> acl(model1).replace(grant(model1.getURI(), bob, WEBACL.MODE_READ), List.of(bob)));
			tx.commit();
		} finally {
			if (tx.isActive()) {
				tx.rollback();
			}
		}
		// the rejected change has not been committed
		assertEquals(WEBACL.MODE_CONTROL, secure().writeModeFor(model1.getURI(), bob));
		assertTrue(secure().isReadableBy(model1.getURI(), carl));
		assertTrue(secure().isReadableBy(model2.getURI(), carl));
		IGraph graph = acl(model1).read();
		assertEquals(1, graph.filter(null, WEBACL.PROPERTY_AGENT, bob).size());
		assertEquals(1, graph.filter(null, WEBACL.PROPERTY_MODE, WEBACL.MODE_READ).size());
	}

	@Test
	public void accessModes() {
		assertEquals(Set.of("read", "write", "append", "control"),
				ModelAcl.accessModes(secure(), model1.getURI(), List.of(bob)));
		assertEquals(Set.of("read"), ModelAcl.accessModes(secure(), model1.getURI(), List.of(carl)));
		assertEquals(Collections.emptySet(),
				ModelAcl.accessModes(secure(), model1.getURI(), List.of(SecurityUtil.UNKNOWN_USER)));
		assertTrue(ModelAcl.isControlledBy(secure(), model1.getURI(), List.of(carl, bob)));
		assertFalse(ModelAcl.isControlledBy(secure(), model1.getURI(), List.of(carl)));
	}
}
