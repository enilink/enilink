package net.enilink.platform.core.jaas;

import net.enilink.komma.core.URI;
import net.enilink.komma.core.URIs;
import net.enilink.platform.core.ConfigVocabulary;

/**
 * Terms of the login configuration in config.ttl.
 */
public interface LoginVocabulary {
	String NAMESPACE = ConfigVocabulary.NAMESPACE;

	/**
	 * Options of a login module are properties in this namespace, the local name
	 * is the name of the option.
	 */
	String OPTION_NAMESPACE = NAMESPACE + "option/";

	URI LOGIN = URIs.createURI(NAMESPACE + "login");

	URI LOGIN_METHOD = URIs.createURI(NAMESPACE + "login.method");

	URI LOGIN_BEARER = URIs.createURI(NAMESPACE + "login.bearer");

	URI LOGIN_NAME = URIs.createURI(NAMESPACE + "login.name");

	URI LOGIN_MODULES = URIs.createURI(NAMESPACE + "login.modules");

	URI MODULE_NAME = URIs.createURI(NAMESPACE + "module.name");

	URI MODULE_FLAG = URIs.createURI(NAMESPACE + "module.flag");
}
