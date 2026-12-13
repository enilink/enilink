package net.enilink.platform.core.security;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.enilink.commons.iterator.IExtendedIterator;
import net.enilink.komma.core.BlankNode;
import net.enilink.komma.core.IEntityManager;
import net.enilink.komma.core.IGraph;
import net.enilink.komma.core.ILiteral;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.IReferenceable;
import net.enilink.komma.core.IStatement;
import net.enilink.komma.core.ITransaction;
import net.enilink.komma.core.KommaException;
import net.enilink.komma.core.LinkedHashGraph;
import net.enilink.komma.core.Statement;
import net.enilink.komma.core.URI;
import net.enilink.komma.model.IModelSet;
import net.enilink.vocab.acl.ENILINKACL;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.rdf.RDF;
import net.enilink.vocab.rdfs.RDFS;

/**
 * The ACL document of a model, similar to an ACL resource of the Solid Web
 * Access Control specification.
 * <p>
 * The document consists of
 * <ul>
 * <li>the owner statement <code>&lt;model&gt; acl:owner &lt;agent&gt;</code> and</li>
 * <li>all authorizations that grant access to the model by
 * <code>acl:accessTo &lt;model&gt;</code>.</li>
 * </ul>
 * The authorizations are stored in the meta data graph of the model set which
 * is shared by all models. Authorizations that also grant access to other
 * resources are therefore only shown with <code>acl:accessTo &lt;model&gt;</code>
 * and replacing the document keeps their grants for the other resources.
 * Authorizations given by <code>acl:accessToClass</code> are not part of the
 * document.
 */
public class ModelAcl {
	/**
	 * Signals that an ACL document can't be stored.
	 */
	public static class ModelAclException extends KommaException {
		private static final long serialVersionUID = 1L;

		public enum Reason {
			/** The document is malformed or contains unsupported statements. */
			INVALID,
			/** The agent isn't allowed to make the requested change. */
			FORBIDDEN,
			/** The change would remove the agent's own control access. */
			CONFLICT
		}

		private final Reason reason;

		public ModelAclException(Reason reason, String message) {
			super(message);
			this.reason = reason;
		}

		public Reason getReason() {
			return reason;
		}
	}

	/**
	 * The access modes that may be granted for models.
	 */
	public static final Set<URI> MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(WEBACL.MODE_READ,
			WEBACL.MODE_WRITE, WEBACL.MODE_APPEND, WEBACL.MODE_CONTROL, ENILINKACL.MODE_WRITERESTRICTED)));

	/**
	 * The properties that authorizations within an ACL document may use.
	 */
	public static final Set<URI> AUTHORIZATION_PROPERTIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
			RDF.PROPERTY_TYPE, WEBACL.PROPERTY_ACCESSTO, WEBACL.PROPERTY_AGENT, WEBACL.PROPERTY_AGENTCLASS,
			WEBACL.PROPERTY_MODE, RDFS.PROPERTY_LABEL, RDFS.PROPERTY_COMMENT)));

	protected final IModelSet modelSet;
	protected final IReference model;

	public ModelAcl(IModelSet modelSet, IReference model) {
		this.modelSet = modelSet;
		this.model = plain(model);
	}

	protected IEntityManager em() {
		return modelSet.getMetaDataManager();
	}

	/**
	 * Returns a plain reference without entity behaviour that is suitable for
	 * comparisons and graphs.
	 */
	protected static IReference plain(IReference ref) {
		if (ref instanceof IReferenceable) {
			IReference reference = ((IReferenceable) ref).getReference();
			if (reference != null) {
				ref = reference;
			}
		}
		return ref.getURI() != null ? ref.getURI() : ref;
	}

	protected static Object plain(Object value) {
		return value instanceof IReference ? plain((IReference) value) : value;
	}

	protected List<IStatement> match(IReference s, IReference p, Object o) {
		List<IStatement> result = new ArrayList<>();
		try (IExtendedIterator<IStatement> it = em().match(s, p, o)) {
			while (it.hasNext()) {
				IStatement stmt = it.next();
				if (!stmt.isInferred()) {
					result.add(new Statement(plain(stmt.getSubject()), plain(stmt.getPredicate()),
							plain(stmt.getObject())));
				}
			}
		}
		return result;
	}

	/**
	 * Returns the current owner of the model or <code>null</code>.
	 */
	public IReference getOwner() {
		return match(model, WEBACL.PROPERTY_OWNER, null).stream().map(s -> (IReference) s.getObject()).findFirst()
				.orElse(null);
	}

	/**
	 * Returns the authorizations that grant access to the model by
	 * <code>acl:accessTo</code>.
	 */
	protected Set<IReference> authorizations() {
		Set<IReference> auths = new HashSet<>();
		for (IStatement stmt : match(null, WEBACL.PROPERTY_ACCESSTO, model)) {
			auths.add(stmt.getSubject());
		}
		return auths;
	}

	/**
	 * Returns the ACL document of the model.
	 * <p>
	 * Blank node authorizations get new blank node identifiers.
	 */
	public IGraph read() {
		IGraph graph = new LinkedHashGraph();
		IReference owner = getOwner();
		if (owner != null) {
			graph.add(new Statement(model, WEBACL.PROPERTY_OWNER, owner));
		}
		for (IReference auth : authorizations()) {
			IReference subject = auth.getURI() != null ? auth : new BlankNode();
			for (IStatement stmt : match(auth, null, null)) {
				IReference p = stmt.getPredicate();
				if (WEBACL.PROPERTY_ACCESSTOCLASS.equals(p)
						|| WEBACL.PROPERTY_ACCESSTO.equals(p) && !model.equals(stmt.getObject())) {
					// hide grants for other resources
					continue;
				}
				graph.add(new Statement(subject, p, stmt.getObject()));
			}
		}
		return graph;
	}

	/**
	 * Checks an ACL document and returns its authorizations grouped by
	 * subject.
	 */
	protected Map<IReference, List<IStatement>> validate(IGraph acl) {
		Map<IReference, List<IStatement>> auths = new LinkedHashMap<>();
		for (IStatement stmt : acl) {
			IReference s = plain(stmt.getSubject());
			IReference p = plain(stmt.getPredicate());
			if (s.equals(model)) {
				if (!WEBACL.PROPERTY_OWNER.equals(p)) {
					throw invalid("Unsupported statement about the model: " + p);
				}
				continue;
			}
			if (!AUTHORIZATION_PROPERTIES.contains(p)) {
				throw invalid("Unsupported property " + p + " of authorization " + s);
			}
			Object o = plain(stmt.getObject());
			if (RDF.PROPERTY_TYPE.equals(p)) {
				if (!WEBACL.TYPE_AUTHORIZATION.equals(o)) {
					throw invalid("Unsupported type " + o + " of authorization " + s);
				}
			} else if (WEBACL.PROPERTY_ACCESSTO.equals(p)) {
				if (!model.equals(o)) {
					throw invalid("Authorization " + s + " must only grant access to " + model + " but not to " + o);
				}
			} else if (WEBACL.PROPERTY_MODE.equals(p)) {
				if (!MODES.contains(o)) {
					throw invalid("Unsupported access mode " + o + " of authorization " + s);
				}
			} else if (WEBACL.PROPERTY_AGENT.equals(p) || WEBACL.PROPERTY_AGENTCLASS.equals(p)) {
				if (!(o instanceof IReference) || ((IReference) o).getURI() == null) {
					throw invalid("The value of " + p + " must be an IRI: " + o);
				}
			} else if (!(o instanceof ILiteral)) {
				throw invalid("The value of " + p + " must be a literal: " + o);
			}
			auths.computeIfAbsent(s, k -> new ArrayList<>()).add(new Statement(s, p, o));
		}
		for (Map.Entry<IReference, List<IStatement>> auth : auths.entrySet()) {
			Set<IReference> properties = new HashSet<>();
			auth.getValue().forEach(stmt -> properties.add(stmt.getPredicate()));
			if (!properties.contains(WEBACL.PROPERTY_ACCESSTO)) {
				throw invalid("Authorization " + auth.getKey() + " has no acl:accessTo <" + model + ">");
			}
			if (!properties.contains(WEBACL.PROPERTY_MODE)) {
				throw invalid("Authorization " + auth.getKey() + " has no acl:mode");
			}
			if (!properties.contains(WEBACL.PROPERTY_AGENT) && !properties.contains(WEBACL.PROPERTY_AGENTCLASS)) {
				throw invalid("Authorization " + auth.getKey() + " has neither acl:agent nor acl:agentClass");
			}
		}
		return auths;
	}

	protected IReference owner(IGraph acl) {
		Set<Object> owners = new HashSet<>();
		for (IStatement stmt : acl.filter(null, WEBACL.PROPERTY_OWNER, null)) {
			if (model.equals(plain(stmt.getSubject()))) {
				owners.add(plain(stmt.getObject()));
			}
		}
		if (owners.size() > 1) {
			throw invalid("The model can only have one owner");
		}
		if (owners.isEmpty()) {
			return null;
		}
		Object owner = owners.iterator().next();
		if (!(owner instanceof IReference) || ((IReference) owner).getURI() == null) {
			throw invalid("The owner must be an IRI: " + owner);
		}
		return (IReference) owner;
	}

	protected static ModelAclException invalid(String message) {
		return new ModelAclException(ModelAclException.Reason.INVALID, message);
	}

	/**
	 * Replaces the ACL document of the model.
	 * <p>
	 * The authorizations of the document replace all authorizations that
	 * currently grant access to the model by <code>acl:accessTo</code>. Each
	 * authorization is stored as a new blank node, as an IRI could refer to an
	 * existing authorization for other resources.
	 * <p>
	 * The owner is only changed if the document contains a different owner.
	 * Only the current owner may change it.
	 * <p>
	 * The change is rejected if <code>agents</code> would lose control access
	 * without changing the owner. This prevents agents from locking themselves
	 * out accidentally.
	 *
	 * @param acl
	 *            The new ACL document
	 * @param agents
	 *            The agents of the current user, see
	 *            {@link SecurityUtil#getAgents()}
	 * @throws ModelAclException
	 *             if the document is invalid or the change isn't allowed
	 */
	public void replace(IGraph acl, Collection<? extends IReference> agents) {
		Map<IReference, List<IStatement>> newAuths = validate(acl);
		IReference newOwner = owner(acl);
		IReference currentOwner = getOwner();
		boolean changeOwner = newOwner != null && !newOwner.equals(currentOwner);
		if (changeOwner && (currentOwner == null || !agents.contains(currentOwner))) {
			throw new ModelAclException(ModelAclException.Reason.FORBIDDEN,
					"Only the owner of " + model + " may change its owner");
		}

		IEntityManager em = em();
		ITransaction tx = em.getTransaction();
		boolean ownTx = !tx.isActive();
		if (ownTx) {
			tx.begin();
		}
		// the changes are recorded to undo them within a transaction of the
		// caller that can't simply be rolled back
		List<IStatement> removed = new ArrayList<>();
		List<IStatement> added = new ArrayList<>();
		try {
			removed.addAll(removeAuthorizations());
			for (List<IStatement> stmts : newAuths.values()) {
				IReference auth = new BlankNode();
				List<IStatement> add = new ArrayList<>();
				add.add(new Statement(auth, RDF.PROPERTY_TYPE, WEBACL.TYPE_AUTHORIZATION));
				for (IStatement stmt : stmts) {
					if (!RDF.PROPERTY_TYPE.equals(stmt.getPredicate())) {
						add.add(new Statement(auth, stmt.getPredicate(), stmt.getObject()));
					}
				}
				em.add(add);
				added.addAll(add);
			}
			if (changeOwner) {
				List<IStatement> owners = match(model, WEBACL.PROPERTY_OWNER, null);
				em.remove(owners);
				removed.addAll(owners);
				Statement owner = new Statement(model, WEBACL.PROPERTY_OWNER, newOwner);
				em.add(Collections.singleton(owner));
				added.add(owner);
			} else if (!agents.isEmpty() && !hasControl(agents)) {
				throw new ModelAclException(ModelAclException.Reason.CONFLICT,
						"The change would remove your control access to " + model);
			}
			if (ownTx) {
				tx.commit();
			}
		} catch (RuntimeException e) {
			if (ownTx) {
				if (tx.isActive()) {
					tx.rollback();
				}
			} else {
				undo(removed, added, e);
			}
			throw e;
		}
	}

	/**
	 * Reverts the changes of {@link #replace(IGraph, Collection)} within a
	 * transaction of the caller. If this fails, the caller's transaction is
	 * marked for rollback so that the changes can't be committed.
	 */
	protected void undo(List<IStatement> removed, List<IStatement> added, RuntimeException cause) {
		IEntityManager em = em();
		try {
			em.remove(added);
			em.add(removed);
		} catch (RuntimeException e) {
			cause.addSuppressed(e);
			ITransaction tx = em.getTransaction();
			if (tx.isActive()) {
				tx.setRollbackOnly();
			}
		}
	}

	/**
	 * Removes all authorizations that grant access to the model by
	 * <code>acl:accessTo</code>. The owner is kept.
	 *
	 * @param agents
	 *            The agents of the current user, see
	 *            {@link SecurityUtil#getAgents()}
	 */
	public void clear(Collection<? extends IReference> agents) {
		replace(new LinkedHashGraph(), agents);
	}

	/**
	 * Removes the authorizations of the model. Authorizations that also grant
	 * access to other resources are kept but lose their grant for the model.
	 *
	 * @return The removed statements
	 */
	protected List<IStatement> removeAuthorizations() {
		IEntityManager em = em();
		List<IStatement> removed = new ArrayList<>();
		for (IReference auth : authorizations()) {
			List<IStatement> stmts = match(auth, null, null);
			boolean shared = stmts.stream()
					.anyMatch(stmt -> WEBACL.PROPERTY_ACCESSTOCLASS.equals(stmt.getPredicate())
							|| WEBACL.PROPERTY_ACCESSTO.equals(stmt.getPredicate())
									&& !model.equals(stmt.getObject()));
			if (shared) {
				Statement accessTo = new Statement(auth, WEBACL.PROPERTY_ACCESSTO, model);
				em.remove(Collections.singleton(accessTo));
				removed.add(accessTo);
			} else {
				em.remove(stmts);
				removed.addAll(stmts);
			}
		}
		return removed;
	}

	/**
	 * Tests if one of the agents has control access to the model by evaluating
	 * the meta data directly, i.e. without any caches.
	 */
	protected boolean hasControl(Collection<? extends IReference> agents) {
		for (IReference agent : agents) {
			if (SecurityUtil.SYSTEM_USER.equals(agent)) {
				return true;
			}
			try (IExtendedIterator<IReference> modes = em().createQuery(SecurityUtil.QUERY_ACLMODE, false)
					.setParameter("target", model).setParameter("agent", agent)
					.setParameter("mode", WEBACL.MODE_CONTROL).evaluateRestricted(IReference.class)) {
				if (modes.hasNext()) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Returns the Solid access modes (read, write, append, control) that the
	 * agents have for a model of a secure model set.
	 */
	public static Set<String> accessModes(ISecureModelSet modelSet, IReference model,
			Collection<? extends IReference> agents) {
		Set<String> modes = new LinkedHashSet<>();
		if (SecurityUtil.isReadableBy(modelSet, model, agents)) {
			modes.add("read");
		}
		IReference writeMode = SecurityUtil.writeModeFor(modelSet, model, agents);
		if (WEBACL.MODE_CONTROL.equals(writeMode) || WEBACL.MODE_WRITE.equals(writeMode)) {
			modes.add("write");
			modes.add("append");
		} else if (WEBACL.MODE_APPEND.equals(writeMode)) {
			modes.add("append");
		}
		if (WEBACL.MODE_CONTROL.equals(writeMode)) {
			modes.add("control");
		}
		return modes;
	}

	/**
	 * Tests if one of the agents may read and change the ACL of a model.
	 */
	public static boolean isControlledBy(ISecureModelSet modelSet, IReference model,
			Collection<? extends IReference> agents) {
		return WEBACL.MODE_CONTROL.equals(SecurityUtil.writeModeFor(modelSet, model, agents));
	}
}
