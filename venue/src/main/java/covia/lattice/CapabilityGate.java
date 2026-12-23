package covia.lattice;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;

/**
 * Evaluates a capability gate (#216): a capability may carry {@code nb: {gate:
 * "v/ops/…"}} — a reference to an operation that decides, per use, whether the
 * capability applies. The gate op is told the use being authorised and the
 * request making it (UCAN.md §3.3, "Capability gates"), and the capability is
 * valid iff the gate op succeeds. Arbitrary policy logic without a policy
 * language: a gate can be a three-line checker, an orchestration, or a
 * lattice lookup — always an auditable, content-addressed operation.
 *
 * <p>Implementations are installed on the {@link covia.venue.RequestContext}
 * by the dispatch layer (JobManager — the one place that has the engine, the
 * operation reference and the invocation input together). A context without
 * an evaluator treats gated grants as unable to authorise (fail-closed);
 * ungated grants are unaffected.</p>
 */
@FunctionalInterface
public interface CapabilityGate {

	/**
	 * What a gate rules on: one use of a capability by one invocation.
	 *
	 * @param operation   the operation reference being invoked, as the caller
	 *                    supplied it (may be null for metadata-direct dispatch)
	 * @param input       the invocation input
	 * @param caller      the principal that acted, whether its grant or a proof
	 *                    it presented is being checked
	 * @param resource    the resource the check is on, in the form the check
	 *                    compares; null when the check names none
	 * @param ability     the ability the check is for; null when it names none
	 * @param destination where the use sends a value, or null when it sends none
	 */
	record Use(AString operation, ACell input, AString caller, AString resource, AString ability,
			AString destination) {}

	/**
	 * Evaluates a gate operation against the use being authorised.
	 *
	 * @param gateOp the gate operation reference from the capability's {@code nb.gate}
	 * @param args   the settings the capability gives its gate ({@code nb.args}), or null
	 * @param use    the use the gate rules on
	 * @return {@code null} when the gate passes; otherwise a denial detail
	 *         suitable for inclusion in the capability-denied message
	 */
	String evaluate(AString gateOp, AMap<AString, ACell> args, Use use);
}
