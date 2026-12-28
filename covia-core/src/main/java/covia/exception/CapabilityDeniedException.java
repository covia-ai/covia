package covia.exception;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import covia.api.Fields;

/**
 * A request's authority does not cover what it tried to do. The message says
 * so for a reader; the capability it lacked and the authority refused are kept
 * for callers that diagnose or act on the denial.
 */
@SuppressWarnings("serial")
public class CapabilityDeniedException extends AuthException {

	/** The {@code errorCode} of a use no grant of the request covers. */
	public static final String CODE = "capability:denied";

	private final AString resource;
	private final AString ability;
	private final AString authority;

	public CapabilityDeniedException(String message, AString resource, AString ability, AString authority) {
		super(message);
		this.resource = resource;
		this.ability = ability;
		this.authority = authority;
	}

	/** The same refusal in other words, for a caller that may not repeat all of this message or adds to it. */
	public CapabilityDeniedException withMessage(String message) {
		return new CapabilityDeniedException(message, resource, ability, authority);
	}

	/** The resource required (a capability's {@code with}), as the request resolved it; null if the check named none. */
	public AString getResource() {
		return resource;
	}

	/** The ability required (a capability's {@code can}); null if the check named none. */
	public AString getAbility() {
		return ability;
	}

	/** The DID of the authority refused; null for a request with no identity. */
	public AString getAuthority() {
		return authority;
	}

	@Override
	public String failureCode() {
		return CODE;
	}

	/** {@code {resource, ability}}, each present when the check named it. */
	@Override
	public AMap<AString, ACell> failureInfo() {
		AMap<AString, ACell> info = Maps.empty();
		if (resource != null) info = info.assoc(Fields.RESOURCE, resource);
		if (ability != null) info = info.assoc(Fields.ABILITY, ability);
		return info;
	}
}
