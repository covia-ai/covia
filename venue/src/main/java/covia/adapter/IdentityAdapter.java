package covia.adapter;

import java.util.concurrent.CompletableFuture;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.token.AccessToken;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.grid.Principals;
import covia.venue.AdapterState;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.User;

/** Owner-written guidance, read on demand only. See venue/docs/IDENTITY_NOTES.md. */
public final class IdentityAdapter extends AAdapter {
	private static final AString GET = Strings.intern("get");
	private static final AString SET = Strings.intern("set");
	private static final int MAX_BYTES = 8192;
	private static final String DENIED = "Identity notes require the owner directly or an authorised local agent reading them";
	private static final String OWNER_ONLY = "Only the owner acting directly may edit identity notes";
	private static final String DEFINITION = "Use the venue's identity operation with its privacy settings";
	private static final String TARGET = "Choose exactly one token name or local agentId";
	private static final String FINGERPRINT = "Supply the token fingerprint returned by identity/get";
	private static final String REPLACED = "The fingerprint does not match the current token";
	private static final String BAD_TEXT = "%s must be text of at most %d UTF-8 bytes";
	private static final String NO_TOKENS = "The token adapter is unavailable";
	private static final String UNKNOWN = "Unknown identity operation";
	private static final String INPUT = "Unexpected identity field for this operation";

	@Override public String getName() { return "identity"; }
	@Override public String getDescription() { return "Private owner guidance about named access tokens and agents."; }

	@Override protected void installAssets() {
		installAsset("identity/get", "/adapters/identity/get.json");
		installAsset("identity/set", "/adapters/identity/set.json");
	}

	@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		try {
			AString op = switch (getSubOperation(meta)) {
				case "get" -> GET;
				case "set" -> SET;
				default -> throw new UnsupportedException(UNKNOWN);
			};
			// Inline metadata cannot remove redaction or supply an output schema of its own.
			if (!getOperations().get(op).get(Fields.OPERATION).equals(meta.get(Fields.OPERATION)))
				throw new AuthException(DEFINITION);
			return CompletableFuture.completedFuture(notes(ctx, RT.ensureMap(input), SET.equals(op)));
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private ACell notes(RequestContext ctx, AMap<AString, ACell> in, boolean edit) {
		AString owner = ctx.getUserDID();
		if (owner == null || engine.isPublicPrincipal(owner) || ctx.isNarrowed()) throw new AuthException(DENIED);
		boolean direct = ctx.getExecutionScope().agentId() == null && engine.actsDirectlyAs(ctx, owner);
		if (edit && !direct) throw new AuthException(OWNER_ONLY);
		if (in == null || in.containsKey(Fields.TOKEN) == in.containsKey(Fields.AGENT_ID))
			throw new InvalidInputException(TARGET);
		boolean token = in.containsKey(Fields.TOKEN);
		for (ACell key : in.keySet()) {
			if (Fields.TOKEN.equals(key) || Fields.AGENT_ID.equals(key) || (token && Fields.FINGERPRINT.equals(key))) continue;
			if (!edit || !(Fields.DESCRIPTION.equals(key) || Fields.HANDLING_INSTRUCTIONS.equals(key)))
				throw new InvalidInputException(INPUT);
		}
		AString id = token ? TokenAdapter.requireName(Maps.of(Fields.NAME, in.get(Fields.TOKEN)))
			: RT.ensureString(in.get(Fields.AGENT_ID));
		if (!token && !AgentAdapter.validNewId(id)) throw new InvalidInputException(TARGET);
		if (!direct) requireReader(ctx, owner, Strings.create("x/identity/" + (token ? "token/" : "agent/") + id));
		AMap<AString, ACell> replacement = edit ? replacement(in) : null;
		return token ? tokenNotes(owner, id, in, replacement) : agentNotes(owner, id, replacement);
	}

	private void requireReader(RequestContext ctx, AString owner, AString resource) {
		AString reader = Engine.agentIdIn(owner, ctx.getAuthorityDID());
		if (reader == null || !reader.equals(ctx.getAgentId()) || ctx.getAuthentication() != null
				|| !engine.actsFor(ctx.getAuthorityDID(), owner)) throw new AuthException(DENIED);
		Agent agent = engine.getAgent(owner, reader);
		if (agent == null || agent.isStopped() || agent.definition() != null) throw new AuthException(DENIED);
		engine.requireAuthority(ctx, resource, Abilities.IDENTITY_READ);
	}

	private static AMap<AString, ACell> replacement(AMap<AString, ACell> in) {
		AMap<AString, ACell> notes = Maps.empty();
		for (AString key : new AString[] { Fields.DESCRIPTION, Fields.HANDLING_INSTRUCTIONS }) {
			if (!in.containsKey(key)) continue;
			AString value = RT.ensureString(in.get(key));
			if (value == null || value.count() > MAX_BYTES) throw new InvalidInputException(BAD_TEXT.formatted(key, MAX_BYTES));
			if (!value.isEmpty()) notes = notes.assoc(key, value);
		}
		return notes;
	}

	/** Store the notes on the private record so every token removal path retires them. */
	private ACell tokenNotes(AString owner, AString name, AMap<AString, ACell> in, AMap<AString, ACell> replacement) {
		if (!(engine.getAdapter(TokenAdapter.NAME) instanceof TokenAdapter adapter)) throw new InvalidStateException(NO_TOKENS);
		var store = adapter.tokensFor(owner);
		AccessToken token = store.token(owner, name).snapshot();
		if (token.record() == null) throw new NotFoundException(TokenAdapter.TOKEN_NOT_FOUND.formatted(name), name.toString());
		Hash fingerprint = token.reference().getHash();
		if (replacement != null || in.containsKey(Fields.FINGERPRINT)) {
			ACell supplied = in.get(Fields.FINGERPRINT);
			Hash expected = supplied instanceof Hash h ? h : supplied instanceof AString s ? Hash.parse(s) : null;
			if (expected == null) throw new InvalidInputException(FINGERPRINT);
			if (!fingerprint.equals(expected)) throw new ConflictException(REPLACED);
		}
		AMap<AString, ACell> result = Maps.of(Fields.OWNER, owner, Fields.TOKEN, name, Fields.ISSUER, token.issuer(),
			Fields.FINGERPRINT, Strings.create(fingerprint.toHexString()));
		if (replacement == null) return result.merge(map(token.record().get(Fields.IDENTITY_NOTES)));
		var changed = store.update(owner, name, record -> {
			if (!token.id().equals(record.get(Fields.ID))) throw new ConflictException(REPLACED);
			return replacement.isEmpty() ? record.dissoc(Fields.IDENTITY_NOTES) : record.assoc(Fields.IDENTITY_NOTES, replacement);
		});
		if (changed == null) throw new ConflictException(REPLACED);
		return result;
	}

	/** Agent notes stay outside the agent record, which is readable and can be forked. */
	private ACell agentNotes(AString owner, AString id, AMap<AString, ACell> replacement) {
		AdapterState state = adapterState(owner);
		return engine.getVenueState().transact(draft -> {
			User user = draft.users().user(owner);
			Agent agent = user == null ? null : user.agent(id);
			if (agent == null || agent.isTerminated())
				throw new NotFoundException(AgentAdapter.AGENT_NOT_FOUND.formatted(id), id.toString());
			AdapterState notes = state.inVenue(draft);
			AMap<AString, ACell> result = Maps.of(Fields.OWNER, owner, Fields.AGENT_ID, id);
			if (replacement == null) return result.merge(map(RT.getIn(notes.get(), owner, id)));
			put(notes, owner, id, replacement);
			return result;
		});
	}

	private static AMap<AString, ACell> map(ACell value) {
		return value == null ? Maps.empty() : RT.ensureMap(value);
	}

	private static void put(AdapterState state, AString owner, AString id, AMap<AString, ACell> notes) {
		var all = map(state.get());
		var mine = map(all.get(owner));
		mine = notes.isEmpty() ? mine.dissoc(id) : mine.assoc(id, notes);
		state.set(mine.isEmpty() ? all.dissoc(owner) : all.assoc(owner, mine));
	}

	@Override public void deleteAgentState(AString did, AdapterState state) {
		if (state.get() != null) put(state, Principals.userOf(did), Principals.agentIdOf(did), Maps.empty());
	}

	@Override public void deleteUserState(AString did, AdapterState state) {
		if (state.get() != null) state.set(map(state.get()).dissoc(did));
	}
}
