package net.enilink.platform.core.security;

import net.enilink.komma.core.KommaException;

/**
 * Thrown if the current user lacks the rights for an operation, so that
 * callers can answer with 403 instead of an internal error.
 */
public class AccessDeniedException extends KommaException {
	private static final long serialVersionUID = 1L;

	public AccessDeniedException(String message) {
		super(message);
	}
}
