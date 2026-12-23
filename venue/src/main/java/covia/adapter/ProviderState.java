package covia.adapter;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;

/**
 * What a provider wants back with a reply on later calls, sealed as the
 * {@code providerState} of the stored message (AGENT_CONTEXT.md §1.1): whose it
 * is, and blocks that only that provider's {@link ChatProvider} reads. It goes
 * back to the provider and model that gave it and to no other.
 */
final class ProviderState {

	private static final AString K_BLOCKS = Strings.intern("blocks");

	private ProviderState() {}

	/** The state of a reply, or null when its provider wants nothing back. */
	static AMap<AString, ACell> capture(ChatProvider provider, String model, ChatResponse response) {
		if (provider == null || model == null) return null;
		AVector<ACell> blocks = provider.continuation(response);
		if (blocks == null) return null;
		return Maps.of(
			Fields.PROVIDER, Strings.create(provider.name),
			Fields.MODEL, Strings.create(model),
			K_BLOCKS, blocks);
	}

	/**
	 * {@code message} with its state restored. Missing, malformed or another
	 * provider's or model's state leaves {@code message} itself.
	 */
	static AiMessage restore(ChatProvider provider, String model, ACell state, AiMessage message) {
		if (provider == null || model == null || !(state instanceof AMap<?, ?>)) return message;
		AString storedProvider = RT.ensureString(RT.getIn(state, Fields.PROVIDER));
		AString storedModel = RT.ensureString(RT.getIn(state, Fields.MODEL));
		AVector<ACell> blocks = RT.ensureVector(RT.getIn(state, K_BLOCKS));
		if (storedProvider == null || storedModel == null || blocks == null
				|| !provider.name.equals(storedProvider.toString()) || !model.equals(storedModel.toString())) {
			return message;
		}
		return provider.resume(blocks, message);
	}
}
