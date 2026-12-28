package covia.exception;

import convex.core.data.AString;

/**
 * A rule on a resource refused a use that the request's authority covers.
 * It is a capability denial, but no other grant or ability lifts it: code
 * that tries a second way in after a denial must let this one through.
 */
@SuppressWarnings("serial")
public class RuleRefusedException extends CapabilityDeniedException {

	/** The {@code errorCode} of a use a rule on the resource refused. */
	public static final String CODE = "capability:refused-by-rule";

	public RuleRefusedException(String message, AString resource, AString ability, AString authority) {
		super(message, resource, ability, authority);
	}

	@Override
	public RuleRefusedException withMessage(String message) {
		return new RuleRefusedException(message, getResource(), getAbility(), getAuthority());
	}

	@Override
	public String failureCode() {
		return CODE;
	}
}
