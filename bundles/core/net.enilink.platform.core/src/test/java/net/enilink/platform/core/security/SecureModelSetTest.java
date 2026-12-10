/*******************************************************************************
 * Copyright (c) 2009, 2010 Fraunhofer IWU and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Fraunhofer IWU - initial API and implementation
 *******************************************************************************/
package net.enilink.platform.core.security;

import com.google.inject.Guice;
import net.enilink.komma.core.*;
import net.enilink.komma.model.*;
import net.enilink.platform.security.auth.AuthModule;
import net.enilink.vocab.acl.Authorization;
import net.enilink.vocab.acl.ENILINKACL;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.foaf.Agent;
import net.enilink.vocab.owl.Class;
import net.enilink.vocab.owl.OWL;
import net.enilink.vocab.owl.OwlProperty;
import net.enilink.vocab.owl.Restriction;
import net.enilink.vocab.rdf.RDF;
import net.enilink.vocab.rdfs.RDFS;
import net.enilink.vocab.rdfs.Resource;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import javax.security.auth.Subject;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionException;

public class SecureModelSetTest {
	final static URI alice = SecurityUtil.usernameToUri("alice");
	final static URI bob = SecurityUtil.usernameToUri("bob");
	final static URI carl = SecurityUtil.usernameToUri("carl");

	IModelSet modelSet;

	IModel model1, model2;

	@Before
	public void beforeTest() {
		KommaModule module = ModelPlugin.createModelSetModule(getClass()
				.getClassLoader());
		// add authentication classes
		module.includeModule(new AuthModule());

		// add security classes
		module.addBehaviour(SecureModelSetSupport.class);
		module.addConcept(ISecureEntity.class);
		module.addBehaviour(SecureEntitySupport.class);

		IModelSetFactory factory = Guice.createInjector(
				new ModelSetModule(module)).getInstance(IModelSetFactory.class);
		IGraph config = new LinkedHashGraph();
		URI msUri = URIs.createURI("test:modelSet");
		config.add(msUri, RDF.PROPERTY_TYPE, MODELS.TYPE_MODELSET);
		config.add(msUri, RDF.PROPERTY_TYPE,
				MODELS.NAMESPACE_URI.appendLocalPart("MemoryModelSet"));
		config.add(msUri, MODELS.NAMESPACE_URI.appendLocalPart("inference"),
				false);

		modelSet = factory.createModelSet(msUri, config);

		model1 = modelSet.createModel(URIs
				.createURI("http://enilink.net/test/model1"));
		model2 = modelSet.createModel(URIs
				.createURI("http://enilink.net/test/model2"));
		createAcl(modelSet.getMetaDataManager(), alice, model1.getURI(),
				WEBACL.MODE_READ);
		createAcl(modelSet.getMetaDataManager(), alice, model2.getURI(),
				WEBACL.MODE_WRITE);
		createAcl(modelSet.getMetaDataManager(), bob, model1.getURI(),
				WEBACL.MODE_WRITE);
		createAcl(modelSet.getMetaDataManager(), bob, model1.getURI(),
				WEBACL.MODE_READ);
		createAcl(modelSet.getMetaDataManager(), carl, model1.getURI(),
				ENILINKACL.MODE_WRITERESTRICTED);
		createAcl(modelSet.getMetaDataManager(), carl, model2.getURI(),
				WEBACL.MODE_WRITE);
	}

	@After
	public void afterTest() {
		modelSet.dispose();
	}

	protected void addData(IModel model) {
		IEntityManager em = model.getManager();
		try {
			em.getTransaction().begin();

			URI name = URIs.createURI("class:"
					+ BlankNode.generateId().substring(2));
			Class c = em.createNamed(name, Class.class);
			c.setRdfsLabel(name.toString());
			Restriction r = em.create(Restriction.class);
			r.setOwlOnProperty(em.find(RDFS.PROPERTY_LABEL, OwlProperty.class));
			r.setOwlMaxCardinality(BigInteger.valueOf(1));
			c.getRdfsSubClassOf().add(r);

			// add an owner statement for the class
			em.add(new Statement(c, WEBACL.PROPERTY_OWNER, SecurityUtil
					.getUser()));

			em.getTransaction().commit();
		} catch (Exception e) {
			if (em.getTransaction().isActive()) {
				em.getTransaction().rollback();
			}
			throw e;
		}
	}

	protected void exceptionExpected() {
		Assert.fail("Security exception expected.");
	}

	@Test
	public void testModelAcls() {
		try {
			// adding data without user should fail
			addData(model1);
			exceptionExpected();
		} catch (KommaException ignored) {
		}

		try {
			// adding data as alice to model1 should also fail
			Subject.callAs(SecurityUtil.subjectForUser(alice),
					() -> {
						addData(model1);
						return null;
					});
			exceptionExpected();
		} catch (CompletionException ignored) {
		}

		// adding data as alice to model2 should work
		Subject.callAs(SecurityUtil.subjectForUser(alice),
				() -> {
					addData(model2);
					return null;
				});

		// adding data as bob to model1 should work
		Subject.callAs(SecurityUtil.subjectForUser(bob),
				() -> {
					addData(model1);
					return null;
				});

		Assert.assertFalse("The model " + model1
				+ " should not be readable by " + bob, model1.getManager()
				.hasMatch(null, WEBACL.PROPERTY_OWNER, bob));
		Subject.callAs(SecurityUtil.subjectForUser(alice),
				() -> {
					Assert.assertTrue(
							"The model " + model1
									+ " should be readable by " + alice,
							model1.getManager().hasMatch(null,
									WEBACL.PROPERTY_OWNER, bob));
					return null;
				});
	}

	@Test
	public void testLocalAcls() {
		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					// adding data as carl to model2 should work
					addData(model2);
					// adding data as carl to model1 should fail
					try {
						addData(model1);
						exceptionExpected();
					} catch (KommaException ignored) {
					}
					return null;
				});

		final URI carlsClass = URIs.createURI("resource:carls-class");
		final URI carlsRestriction = URIs
				.createURI("resource:carls-restriction");
		final Authorization[] restrictionAcl = {null};
		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT,
				() -> {
					model1.getManager()
							.createNamed(carlsClass, Class.class);
					// carl may write the carlsClass resource
					createAcl(model1.getManager(), carl, carlsClass,
							WEBACL.MODE_WRITE);

					model1.getManager().createNamed(carlsRestriction,
							Restriction.class);
					// carl may write any restriction resource
					restrictionAcl[0] = createAclForClass(
							model1.getManager(), carl,
							OWL.TYPE_RESTRICTION, WEBACL.MODE_WRITE);
					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					model1.getManager().add(
							new Statement(carlsClass, RDFS.PROPERTY_LABEL,
									"Carl's class"));
					Assert.assertTrue(model1.getManager()
							.hasMatch(carlsClass, RDFS.PROPERTY_LABEL,
									"Carl's class"));

					model1.getManager().add(
							new Statement(carlsRestriction,
									RDFS.PROPERTY_LABEL,
									"Carl's restriction"));
					Assert.assertTrue(model1.getManager().hasMatch(
							carlsRestriction, RDFS.PROPERTY_LABEL,
							"Carl's restriction"));

					try {
						// adding an arbitrary resource should fail
						model1.getManager()
								.add(new Statement(
										URIs.createURI("resource:someResource"),
										RDFS.PROPERTY_LABEL,
										"Some resource"));
						exceptionExpected();
					} catch (KommaException ignored) {
					}
					return null;
				});

		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT,
				() -> {
					// remove carl's write access to restrictions
					model1.getManager().removeRecursive(restrictionAcl[0],
							true);
					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					IEntityManager em = model1.getManager();
					try {
						// adding an addition label to carlsRestriction
						// should fail
						em.add(new Statement(carlsRestriction,
								RDFS.PROPERTY_LABEL,
								"Other label for Carl's restriction"));
						exceptionExpected();
					} catch (KommaException ignored) {
					}

					// adding a new restriction to carlsClass should work
					// since only blank nodes are newly created
					try {
						em.getTransaction().begin();

						Restriction r = em.create(Restriction.class);
						r.setOwlOnProperty(em.find(RDFS.PROPERTY_LABEL,
								OwlProperty.class));
						r.setOwlMaxCardinality(BigInteger.valueOf(1));
						em.find(carlsClass, Class.class)
								.getRdfsSubClassOf().add(r);

						em.getTransaction().commit();
					} catch (Exception e) {
						if (em.getTransaction().isActive()) {
							em.getTransaction().rollback();
						}
						throw e;
					}

					// creating a detached restriction should fail
					try {
						em.getTransaction().begin();

						Restriction r = em.create(Restriction.class);
						r.setOwlOnProperty(em.find(RDFS.PROPERTY_LABEL,
								OwlProperty.class));
						r.setOwlMaxCardinality(BigInteger.valueOf(1));

						em.getTransaction().commit();
						exceptionExpected();
					} catch (Exception e) {
						em.getTransaction().rollback();
					}

					// creating a detached restriction outside of a
					// transaction should also fail
					try {
						em.create(Restriction.class);
						exceptionExpected();
					} catch (Exception ignored) {
					}

					return null;
				});

	}

	@Test
	public void testLocalAclsOfOtherAgentsDoNotApply() {
		final URI alicesClass = URIs.createURI("resource:alices-class");
		final URI bobsOwnedClass = URIs.createURI("resource:bobs-owned-class");
		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT,
				() -> {
					IEntityManager em = model1.getManager();
					// only alice may write this resource
					em.createNamed(alicesClass, Class.class);
					createAcl(em, alice, alicesClass, WEBACL.MODE_WRITE);
					// bob owns this resource
					em.createNamed(bobsOwnedClass, Class.class);
					em.add(new Statement(bobsOwnedClass, WEBACL.PROPERTY_OWNER,
							bob));
					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					IEntityManager em = model1.getManager();
					// carl has only WriteRestricted on model1 and no ACL for
					// alicesClass, so this should fail
					try {
						em.add(new Statement(alicesClass, RDFS.PROPERTY_LABEL,
								"Changed by carl"));
						Assert.fail("carl must not write a resource that only alice may write.");
					} catch (KommaException ignored) {
					}
					// carl is not the owner of bobsOwnedClass, so this should
					// fail as well
					try {
						em.add(new Statement(bobsOwnedClass,
								RDFS.PROPERTY_LABEL, "Changed by carl"));
						Assert.fail("carl must not write a resource owned by bob.");
					} catch (KommaException ignored) {
					}
					return null;
				});
	}

	List<IReference> addList(IEntityManager em, IReference subject,
	                         IReference property) {
		List<IReference> items = new ArrayList<>();
		IReference list = em.createReference();
		items.add(list);
		em.add(new Statement(subject, property, list));
		for (int i = 0; i < 5; i++) {
			IReference next = em.createReference();
			items.add(next);
			em.add(new Statement(list, RDF.PROPERTY_FIRST, URIs
					.createURI("some:value-" + i)));
			em.add(new Statement(list, RDF.PROPERTY_REST, next));
			list = next;
		}
		return items;
	}

	@Test
	public void testLocalAclsWithSharedBNodes() {
		final URI bobsClass = URIs.createURI("resource:bobs-class");
		final URI carlsClass = URIs.createURI("resource:carls-class");
		final List<IReference> bobsList = new ArrayList<>();
		final List<IReference> carlsList = new ArrayList<>();
		Subject.callAs(SecurityUtil.subjectForUser(bob),
				() -> {
					IEntityManager em = model1.getManager();

					// create Bob's class
					em.createNamed(bobsClass, Class.class);
					bobsList.addAll(addList(em, bobsClass,
							URIs.createURI("some:prop")));

					// create Carl's class
					em.createNamed(carlsClass, Class.class);
					// carl may write the carlsClass resource
					createAcl(model1.getManager(), carl, carlsClass,
							WEBACL.MODE_WRITE);

					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					IEntityManager em = model1.getManager();

					// add a list of items to Carl's class
					carlsList.addAll(addList(em, carlsClass,
							URIs.createURI("some:prop")));

					// appending an item of bob should fail
					IReference lastItem = carlsList.getLast();
					IReference bobsItem = bobsList.get(3);
					try {
						em.add(new Statement(lastItem, RDF.PROPERTY_REST,
								bobsItem));
						exceptionExpected();
					} catch (Exception ignored) {
					}

					// deleting an item of bob should fail
					try {
						em.remove(bobsItem);
						exceptionExpected();
					} catch (Exception ignored) {
					}
					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(bob),
				() -> {
					// carl may write the bobsClass resource
					createAcl(model1.getManager(), carl, bobsClass,
							WEBACL.MODE_WRITE);
					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					IEntityManager em = model1.getManager();
					// appending an item of bob should work now, since ACLs
					// have been added by bob
					IReference lastItem = carlsList.getLast();
					IReference bobsItem = bobsList.get(3);
					em.add(new Statement(lastItem, RDF.PROPERTY_REST,
							bobsItem));

					// deleting an item of bob should work now
					em.remove(bobsItem);
					return null;
				});
	}

	@Test
	public void testControlAcls() {
		final URI bobsClass = URIs.createURI("resource:bobs-class");
		final URI carlsClass = URIs.createURI("resource:carls-class");
		Subject.callAs(SecurityUtil.subjectForUser(bob),
				() -> {
					IEntityManager em = model1.getManager();

					// create Bob's class
					em.createNamed(bobsClass, Class.class);

					// create Carl's class
					em.createNamed(carlsClass, Class.class);
					// carl may control the carlsClass resource
					createAcl(model1.getManager(), carl, carlsClass,
							WEBACL.MODE_CONTROL);

					return null;
				});

		Subject.callAs(SecurityUtil.subjectForUser(carl),
				() -> {
					IEntityManager em = model1.getManager();

					// add ACL to bobsClass should fail
					try {
						em.getTransaction().begin();
						createAcl(em, alice, bobsClass, WEBACL.MODE_WRITE);
						em.getTransaction().commit();
						exceptionExpected();
					} catch (Exception e) {
						// ignore
					} finally {
						if (em.getTransaction().isActive()) {
							em.getTransaction().rollback();
						}
					}

					// add ACL to carlsClass should work
					try {
						em.getTransaction().begin();
						createAcl(em, alice, carlsClass, WEBACL.MODE_WRITE);
						em.getTransaction().commit();
					} finally {
						if (em.getTransaction().isActive()) {
							em.getTransaction().rollback();
						}
					}
					return null;
				});
	}

	final static URI dave = SecurityUtil.usernameToUri("dave");
	final static URI partnerA = URIs.createURI("enilink:group:partner-a");

	boolean canRead(Subject subject, IModel model, URI resource) {
		return Subject.callAs(subject, () -> {
			try {
				return model.getManager().hasMatch(resource, RDFS.PROPERTY_LABEL, null);
			} catch (KommaException e) {
				return false;
			}
		});
	}

	boolean canWrite(Subject subject, IModel model, URI resource) {
		return Subject.callAs(subject, () -> {
			try {
				model.getManager().add(new Statement(resource, RDFS.PROPERTY_LABEL, "written"));
				return true;
			} catch (KommaException e) {
				return false;
			}
		});
	}

	@Test
	public void testGroupPrincipalGrantsModelAccess() {
		IModel model3 = modelSet.createModel(URIs.createURI("http://enilink.net/test/model3"));
		IModel model4 = modelSet.createModel(URIs.createURI("http://enilink.net/test/model4"));
		URI resource = URIs.createURI("resource:partner-a-data");
		createAcl(modelSet.getMetaDataManager(), partnerA, model3.getURI(), WEBACL.MODE_READ);
		createAcl(modelSet.getMetaDataManager(), partnerA, model4.getURI(), WEBACL.MODE_WRITE);
		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () -> {
			model3.getManager().add(new Statement(resource, RDFS.PROPERTY_LABEL, "Partner A"));
			return null;
		});

		Subject daveInPartnerA = SecurityUtil.subjectForUser(dave, List.of(partnerA));
		Subject daveAlone = SecurityUtil.subjectForUser(dave);

		Assert.assertTrue(canRead(daveInPartnerA, model3, resource));
		Assert.assertFalse(canRead(daveAlone, model3, resource));

		Assert.assertTrue(canWrite(daveInPartnerA, model4, resource));
		Assert.assertFalse(canWrite(daveAlone, model4, resource));
		Assert.assertFalse("Read access of the group must not grant write access.",
				canWrite(daveInPartnerA, model3, resource));
	}

	@Test
	public void testGroupPrincipalGrantsResourceAccessInWriteRestrictedModel() {
		URI partnerAsClass = URIs.createURI("resource:partner-a-class");
		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () -> {
			IEntityManager em = model1.getManager();
			em.createNamed(partnerAsClass, Class.class);
			createAcl(em, partnerA, partnerAsClass, WEBACL.MODE_WRITE);
			return null;
		});

		// carl has only WriteRestricted on model1
		Assert.assertTrue(canWrite(SecurityUtil.subjectForUser(carl, List.of(partnerA)), model1, partnerAsClass));
		Assert.assertFalse(canWrite(SecurityUtil.subjectForUser(carl), model1, partnerAsClass));
	}

	boolean canUpdate(Subject subject, IModel model) {
		return Subject.callAs(subject, () -> {
			try {
				model.getManager().createUpdate(
						"INSERT DATA { <urn:test:updated> <http://www.w3.org/2000/01/rdf-schema#label> \"updated\" }",
						model.getURI().toString(), false).execute();
				return true;
			} catch (AccessDeniedException e) {
				return false;
			}
		});
	}

	@Test
	public void testSparqlUpdateRequiresFullWriteAccess() {
		// bob: Read and Write on model1
		Assert.assertTrue(canUpdate(SecurityUtil.subjectForUser(bob), model1));
		// alice: only Read on model1
		Assert.assertFalse(canUpdate(SecurityUtil.subjectForUser(alice), model1));
		// carl: WriteRestricted on model1 is checked per statement, not for SPARQL updates
		Assert.assertFalse(canUpdate(SecurityUtil.subjectForUser(carl), model1));
		// write access via a group
		createAcl(modelSet.getMetaDataManager(), partnerA, model1.getURI(), WEBACL.MODE_WRITE);
		Assert.assertTrue(canUpdate(SecurityUtil.subjectForUser(dave, List.of(partnerA)), model1));
	}

	@Test
	public void testStrongestModeOfAllAgentsWins() {
		// carl has WriteRestricted on model1, the group gets Write
		createAcl(modelSet.getMetaDataManager(), partnerA, model1.getURI(), WEBACL.MODE_WRITE);
		Assert.assertEquals(WEBACL.MODE_WRITE, SecurityUtil.writeModeFor((ISecureModelSet) modelSet,
				model1.getURI(), List.of(carl, partnerA)));
		Assert.assertEquals(ENILINKACL.MODE_WRITERESTRICTED, SecurityUtil.writeModeFor((ISecureModelSet) modelSet,
				model1.getURI(), List.of(carl)));
	}

	Authorization createAclForClass(IEntityManager em, IReference agent,
	                                IReference targetClass, IReference mode) {
		Authorization auth = em.create(Authorization.class);
		auth.setAclAccessToClass(em.find(targetClass, Class.class));
		auth.setAclAgent(em.find(agent, Agent.class));
		auth.getAclMode()
				.add(em.find(mode, net.enilink.vocab.rdfs.Class.class));
		return auth;
	}

	/**
	 * Loads the given Turtle data into a model as the given user.
	 */
	protected void load(URI user, IModel model, String turtle) {
		Subject.callAs(SecurityUtil.subjectForUser(user), () -> {
			model.load(new ByteArrayInputStream(turtle.getBytes(StandardCharsets.UTF_8)),
					Collections.singletonMap(IModel.OPTION_MIME_TYPE, "text/turtle"));
			return null;
		});
	}

	protected boolean contains(IModel model, URI subject) {
		return Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT,
				() -> model.getManager().hasMatch(subject, null, null));
	}

	protected void assertLoadDenied(URI user, IModel model, String turtle) {
		try {
			load(user, model, turtle);
			exceptionExpected();
		} catch (CompletionException e) {
			Assert.assertTrue(String.valueOf(e.getCause()),
					e.getCause() instanceof AccessDeniedException);
		}
	}

	@Test
	public void testLoadChecksModelAcls() {
		URI s = URIs.createURI("urn:load-test");
		String turtle = "<urn:load-test> <urn:p> \"v\" .";

		// alice may only read model1
		assertLoadDenied(alice, model1, turtle);
		Assert.assertFalse(contains(model1, s));

		// alice may write model2
		load(alice, model2, turtle);
		Assert.assertTrue(contains(model2, s));
	}

	@Test
	public void testLoadChecksResourceAclsInRestrictedMode() {
		URI carlsResource = URIs.createURI("urn:carls-resource");
		Subject.callAs(SecurityUtil.SYSTEM_USER_SUBJECT, () -> {
			// carl may write carlsResource in model1
			createAcl(model1.getManager(), carl, carlsResource, WEBACL.MODE_WRITE);
			return null;
		});

		// carl has only restricted write access to model1
		load(carl, model1, "<urn:carls-resource> <urn:p> \"v\" .");
		Assert.assertTrue(contains(model1, carlsResource));

		URI other = URIs.createURI("urn:other-resource");
		assertLoadDenied(carl, model1, "<urn:other-resource> <urn:p> \"v\" .");
		Assert.assertFalse(contains(model1, other));
	}

	Authorization createAcl(IEntityManager em, IReference agent,
	                        IReference target, IReference mode) {
		Authorization auth = em.create(Authorization.class);
		auth.setAclAccessTo(em.find(target, Resource.class));
		auth.setAclAgent(em.find(agent, Agent.class));
		auth.getAclMode()
				.add(em.find(mode, net.enilink.vocab.rdfs.Class.class));
		return auth;
	}
}