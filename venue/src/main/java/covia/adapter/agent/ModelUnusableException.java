package covia.adapter.agent;

/**
 * The model a cycle's config sets up cannot be used: its LLM operation or
 * the provider a model operation names does not resolve, or a model call
 * fails with the setup's fault (a refused key, a missing model, an invalid
 * setting) or because the provider cannot be reached. Every cycle on that
 * config would fail the same way. Whose problem that is depends on whose
 * config chose the model: the agent's, which suspends the agent, or a
 * session's own, which fails only that session's work (AGENT_LOOP.md §3.4).
 */
@SuppressWarnings("serial")
public class ModelUnusableException extends CannotContinueException {

	public ModelUnusableException(String message, Throwable cause) {
		super(message, cause);
	}

	/** The first one in {@code t}'s cause chain, or null. */
	public static ModelUnusableException find(Throwable t) {
		for (; t != null; t = t.getCause()) {
			if (t instanceof ModelUnusableException m) return m;
		}
		return null;
	}
}
