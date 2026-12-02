package net.enilink.platform.core.security;

import net.enilink.composition.mapping.PropertyAttribute;
import net.enilink.composition.properties.PropertySet;
import net.enilink.composition.properties.komma.KommaPropertySet;
import net.enilink.composition.properties.komma.KommaPropertySetFactory;
import net.enilink.komma.core.IQuery;
import net.enilink.komma.core.IReference;
import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.komma.model.MODELS;
import net.enilink.vocab.acl.ENILINKACL;
import net.enilink.vocab.acl.WEBACL;
import net.enilink.vocab.foaf.FOAF;
import net.enilink.vocab.rdfs.RDFS;

import java.util.List;

/**
 * A Factory that can be used to create secure property sets. These property
 * sets consider ACLs when retrieving property values.
 */
public class SecurePropertySetFactory extends KommaPropertySetFactory {
	@Override
	public <E> PropertySet<E> createPropertySet(Object bean, String uri, Class<E> elementType, PropertyAttribute... attributes) {
		if (bean instanceof ISecureModelSet
				&& uri.equals(MODELS.PROPERTY_MODEL.toString())) {
			URI predicate = URIs.createURI(uri);
			URI rdfValueType = null;
			for (PropertyAttribute attribute : attributes) {
				if (PropertyAttribute.TYPE.equals(attribute.getName())) {
					rdfValueType = URIs.createURI(attribute.getValue());
				}
			}

			PropertySet<E> propertySet = new KommaPropertySet<E>(
					(IReference) bean, predicate, elementType, rdfValueType) {
				@Override
				protected IQuery<?> createElementsQuery(String query,
				                                        String filterPattern, int limit) {
					List<URI> agents = SecurityUtil.getAgents();
					IQuery<?> elementsQuery = super.createElementsQuery(
							readableModelsQuery(agents.size()), filterPattern, limit);
					for (int i = 0; i < agents.size(); i++) {
						elementsQuery.setParameter("agent" + i, agents.get(i));
					}
					return elementsQuery;
				}

				@Override
				protected void setCache(List<E> cache) {
					// do not cache the values
				}
			};
			injector.injectMembers(propertySet);
			return propertySet;
		}
		return super.createPropertySet(bean, uri, elementType, attributes);
	}

	/**
	 * Selects the models that one of the agents <code>?agent0</code> ...
	 * <code>?agentN</code> may read. Must grant the same modes as
	 * {@link SecureModelSetSupport#isReadableBy(IReference, IReference)} and
	 * resolve groups and classes like {@link SecurityUtil#QUERY_ACLMODE}.
	 */
	static String readableModelsQuery(int agentCount) {
		StringBuilder sb = new StringBuilder("prefix acl: <" + WEBACL.NAMESPACE + "> prefix foaf: <"
				+ FOAF.NAMESPACE + "> prefix rdfs: <" + RDFS.NAMESPACE + "> "
				+ "select distinct ?o where { ?s ?p ?o . ");
		for (int i = 0; i < agentCount; i++) {
			if (i > 0) {
				sb.append(" union ");
			}
			String agent = "?agent" + i, acl = "?acl" + i, mode = "?mode" + i;
			sb.append("{ { ?o acl:owner ").append(agent).append(" } union { ")
					.append("{ ").append(acl).append(" acl:accessTo ?o } union { ?o a [ rdfs:subClassOf* ?class").append(i)
					.append(" ] . ").append(acl).append(" acl:accessToClass ?class").append(i).append(" } . ")
					.append("{ ").append(acl).append(" acl:agent [ foaf:member* ").append(agent).append(" ] } union { ")
					.append(agent).append(" a [ rdfs:subClassOf* ?agentClass").append(i).append(" ] . ")
					.append(acl).append(" acl:agentClass ?agentClass").append(i).append(" } . ")
					.append(acl).append(" acl:mode ").append(mode).append(" . filter (").append(mode)
					.append(" in (acl:Read, acl:Control, <").append(ENILINKACL.MODE_WRITERESTRICTED).append(">)) } }");
		}
		return sb.append(" }").toString();
	}
}
