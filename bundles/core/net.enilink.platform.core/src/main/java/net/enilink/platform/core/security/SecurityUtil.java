package net.enilink.platform.core.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import javax.security.auth.Subject;

import net.enilink.komma.core.IEntityManager;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.komma.em.concepts.IResource;
import net.enilink.komma.model.IModel;
import net.enilink.komma.model.IModelSet;
import net.enilink.platform.security.auth.EnilinkGroupPrincipal;
import net.enilink.platform.security.auth.EnilinkPrincipal;
import net.enilink.vocab.acl.ENILINKACL;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.foaf.FOAF;
import net.enilink.vocab.foaf.Group;

import org.eclipse.core.runtime.QualifiedName;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;

/**
 * Helper class to get current user from the execution context.
 */
public class SecurityUtil {
	public static final URI UNKNOWN_USER = usernameToUri("anonymous");

	public static final URI SYSTEM_USER = usernameToUri("system");

	public static final URI USERS_MODEL = URIs.createURI("enilink:model:users");

	public static final URI ADMINISTRATORS_GROUP = URIs.createURI("enilink:group:Administrators");

	public static final Subject SYSTEM_USER_SUBJECT = subjectForUser(SYSTEM_USER);

	public static final String QUERY_ACLMODE = "prefix acl: <" + WEBACL.NAMESPACE + "> prefix foaf: <" + FOAF.NAMESPACE
			+ "> " + "select ?mode where { " //
			+ "{ ?target acl:owner ?agent . bind (acl:Control as ?mode) } union {"
			+ "{ ?acl acl:accessTo ?target } union { ?target a [ rdfs:subClassOf* ?class ] . ?acl acl:accessToClass ?class } . "
			+ "{ ?acl acl:agent [ foaf:member* ?agent ] } union { ?agent a [ rdfs:subClassOf* ?agentClass ] . ?acl acl:agentClass ?agentClass } . "
			+ "?acl acl:mode ?mode }" + //
			"}";

	/**
	 * Asks if an authorization grants <code>?agent</code> read access to
	 * <code>?modelClass</code> or one of its super classes, i.e. to all models
	 * whether they exist or not. Like {@link #isReadableBy}, the modes
	 * <code>acl:Control</code> and <code>enilink:WriteRestricted</code> include
	 * read access.
	 */
	public static final String QUERY_READ_ALL_MODELS = "prefix acl: <" + WEBACL.NAMESPACE + "> prefix foaf: <"
			+ FOAF.NAMESPACE + "> prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> " //
			+ "ask where { " //
			+ "?modelClass rdfs:subClassOf* ?class . ?acl acl:accessToClass ?class . "
			+ "{ ?acl acl:agent [ foaf:member* ?agent ] } union { ?agent a [ rdfs:subClassOf* ?agentClass ] . ?acl acl:agentClass ?agentClass } . "
			+ "?acl acl:mode ?mode . filter (?mode in (acl:Read, acl:Control, <" + ENILINKACL.MODE_WRITERESTRICTED + ">)) "
			+ "}";

	public static final String QUERY_MEMBER = "prefix foaf: <" + FOAF.NAMESPACE
			+ "> ask where { ?group foaf:member* ?agent }";

	private static final QualifiedName JOB_USER = new QualifiedName(
			"net.enilink.platform.core.security", "user");

	private static final QualifiedName JOB_AGENTS = new QualifiedName(
			"net.enilink.platform.core.security", "agents");

	static {
		// change listener to propagate access control contexts for jobs
		Job.getJobManager().addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void scheduled(IJobChangeEvent event) {
				// attach context of current thread to job
				event.getJob().setProperty(JOB_USER, getUser());
				event.getJob().setProperty(JOB_AGENTS, getAgents());
			}
		});
	}

	/**
	 * Create a subject for the given user URI.
	 *
	 * @param user The user's URI.
	 * @return A subject for the given user
	 */
	public static Subject subjectForUser(URI user) {
		return new Subject(true,
				Collections.singleton(new EnilinkPrincipal(user)),
				Collections.emptySet(), Collections.emptySet());
	}

	public static Subject subjectForUser(URI user, Collection<URI> groups) {
		Set<java.security.Principal> principals = new HashSet<>();
		principals.add(new EnilinkPrincipal(user));
		for (URI group : groups) {
			principals.add(new EnilinkGroupPrincipal(group));
		}
		return new Subject(true, principals, Collections.emptySet(),
				Collections.emptySet());
	}

	/**
	 * Returns a default URI for the given user name.
	 *
	 * @param username The user name
	 * @return A URI for the user
	 */
	public static URI usernameToUri(String username) {
		return URIs.createURI("enilink:user:" + username);
	}

	/**
	 * Returns a user name for the given user URI.
	 *
	 * @param uri The user URI
	 * @return The user name
	 */
	public static String uriToUsername(URI uri) {
		String uriStr = uri.toString();
		return uriStr.replaceFirst("enilink:user:", "");
	}

	/**
	 * Returns the current user.
	 * <p>
	 * If the current user is unknown then {@link SecurityUtil#UNKNOWN_USER} is
	 * returned.
	 *
	 * @return The id of the current user or {@link SecurityUtil#UNKNOWN_USER}.
	 */
	public static URI getUser() {
		// try to get subject with context of current running job
		Job job = Job.getJobManager().currentJob();
		if (job != null) {
			URI user = (URI) job.getProperty(JOB_USER);
			if (user != null) {
				return user;
			}
		}
		Subject s = Subject.current();
		if (s != null) {
			Set<EnilinkPrincipal> principals = s.getPrincipals(EnilinkPrincipal.class);
			if (!principals.isEmpty()) {
				return principals.iterator().next().getId();
			}
		}
		return UNKNOWN_USER;
	}

	/**
	 * Returns the current user followed by the groups of all
	 * {@link EnilinkGroupPrincipal}s of the current subject. Access control
	 * grants the union of the rights of these agents.
	 */
	@SuppressWarnings("unchecked")
	public static List<URI> getAgents() {
		Job job = Job.getJobManager().currentJob();
		if (job != null) {
			List<URI> agents = (List<URI>) job.getProperty(JOB_AGENTS);
			if (agents != null) {
				return agents;
			}
		}
		List<URI> agents = new ArrayList<>();
		agents.add(getUser());
		Subject s = Subject.current();
		if (s != null) {
			s.getPrincipals(EnilinkGroupPrincipal.class).forEach(g -> agents.add(g.getId()));
		}
		return Collections.unmodifiableList(agents);
	}

	/**
	 * Returns {@link #getAgents()} if <code>user</code> is the current user,
	 * else only <code>user</code> since the groups of other users are unknown.
	 */
	public static List<URI> getAgents(URI user) {
		return user.equals(getUser()) ? getAgents() : Collections.singletonList(user);
	}

	public static boolean isReadableBy(ISecureModelSet modelSet, IReference model,
	                                   Collection<? extends IReference> agents) {
		// checks each agent on its own, as ISecureModelSet caches the results
		// per agent
		return agents.stream().anyMatch(agent -> modelSet.isReadableBy(model, agent));
	}

	/**
	 * Tests if one of the <code>agents</code> may read every model of
	 * <code>modelSet</code>, including models that don't exist yet.
	 *
	 * @see ISecureModelSet#isEveryModelReadableBy(IReference)
	 */
	public static boolean isEveryModelReadableBy(ISecureModelSet modelSet, Collection<? extends IReference> agents) {
		// checks each agent on its own, as ISecureModelSet caches the results
		// per agent
		return agents.stream().anyMatch(modelSet::isEveryModelReadableBy);
	}

	/**
	 * Tests if one of the <code>agents</code> may read a model of
	 * <code>modelSet</code>. Models of a model set that is not an
	 * {@link ISecureModelSet} are always readable.
	 *
	 * @see #readableModels(IModelSet, Collection)
	 */
	public static boolean isReadable(IModelSet modelSet, IReference model, Collection<? extends IReference> agents) {
		return !(modelSet instanceof ISecureModelSet sms) || isReadableBy(sms, model, agents);
	}

	/**
	 * Returns the models of <code>modelSet</code> that one of the
	 * <code>agents</code> may read, sorted by their URIs. Each model is checked
	 * with {@link #isReadable(IModelSet, IReference, Collection)} against its own
	 * model set, so all models are returned if the model set is not an
	 * {@link ISecureModelSet}.
	 * <p>
	 * This is the common read check for listings of models, so that models
	 * which an agent can't read are left out everywhere.
	 */
	public static List<IModel> readableModels(IModelSet modelSet, Collection<? extends IReference> agents) {
		return modelSet.getModels().stream()
				.filter(m -> isReadable(m.getModelSet(), m.getURI(), agents))
				.sorted(Comparator.comparing(m -> m.getURI().toString()))
				.collect(Collectors.toList());
	}

	/**
	 * Returns the strongest write mode of all <code>agents</code> or
	 * <code>null</code> if none of them may write.
	 */
	public static IReference writeModeFor(ISecureModelSet modelSet, IReference model,
	                                      Collection<? extends IReference> agents) {
		IReference strongest = null;
		for (IReference agent : agents) {
			IReference mode = modelSet.writeModeFor(model, agent);
			if (writeModeRank(mode) > writeModeRank(strongest)) {
				strongest = mode;
			}
		}
		return strongest;
	}

	private static int writeModeRank(IReference mode) {
		if (WEBACL.MODE_CONTROL.equals(mode)) {
			return 4;
		} else if (WEBACL.MODE_WRITE.equals(mode)) {
			return 3;
		} else if (ENILINKACL.MODE_WRITERESTRICTED.equals(mode)) {
			return 2;
		} else if (WEBACL.MODE_APPEND.equals(mode)) {
			return 1;
		}
		return 0;
	}

	/**
	 * Determines if the current user has the requested type within the given
	 * entity manager.
	 *
	 * @param em   The entity manager that contains the data about the current
	 *             user
	 * @param type The type that should be looked up
	 * @return <code>true</code> if the current user has the given
	 * <code>type</code>, else <code>false</code>
	 */
	public static boolean hasType(IEntityManager em, IReference type) {
		return em.find(getUser(), IResource.class).getRdfTypes().contains(type);
	}

	/**
	 * Determines if the current user is member of a group within the given
	 * entity manager.
	 *
	 * @param em    The entity manager that contains the data about the current
	 *              user
	 * @param group The group that should be looked up
	 * @return <code>true</code> if the current user is member of the given
	 * <code>group</code>, else <code>false</code>
	 */
	public static boolean isMemberOf(IEntityManager em, IReference group) {
		if (getAgents().contains(group)) {
			// membership from the current subject, e.g. a role of a token
			return true;
		}
		URI user = getUser();
		return em.find(group, Group.class).getFoafMember().contains(user) || em.createQuery(QUERY_MEMBER)
				.setParameter("agent", user).setParameter("group", group).getBooleanResult();
	}
}
