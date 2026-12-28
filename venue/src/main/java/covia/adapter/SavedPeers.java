package covia.adapter;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import convex.auth.ucan.UCAN;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import convex.p2p.P2PBookmarks;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.lattice.Covia;
import covia.venue.AdapterState;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.VenueState;

/**
 * One acting principal's private references. The account owns the lifetime
 * of all its principals' slots. Only the authority selects a slot within it.
 * Obtain through {@link P2PAdapter#savedPeers(RequestContext)}.
 */
public final class SavedPeers {
	private static final AString SAVED = Strings.intern("saved");
	private static final String RESOURCE = "/x/p2p";
	static final String BAD_DID = "Expected a canonical Ed25519 did:key for the node";
	static final String BAD_NAME = "Use a plain peer name of at most 64 characters, or an empty string to clear it";
	static final String BAD_FIELDS = "Supply only the fields of this saved peer operation. The caller selects the directory";
	static final String WRONG_VENUE = "The saved peer directory belongs to a different venue";

	private final Engine engine;
	private final RequestContext ctx;
	private final AdapterState state;
	private final AString resource;
	private final AForkableCursor<ACell> slot;
	private final P2PBookmarks bookmarks;

	SavedPeers(Engine engine, RequestContext ctx, AdapterState state) {
		this.engine = engine;
		this.ctx = ctx;
		this.state = state;
		resource = ctx.getUserDID().append(RESOURCE);
		slot = slot(state, ctx.getUserDID(), ctx.getAuthorityDID());
		bookmarks = P2PBookmarks.bind(slot);
	}

	private static AForkableCursor<ACell> slot(AdapterState state, AString account, AString principal) {
		return Covia.entry(Covia.entry(Covia.entry(state.cursor(), Config.USERS), account), principal);
	}

	/** Bind to a draft of the same venue for the duration of its transaction. */
	public SavedPeers inVenue(VenueState draft) {
		if (draft.getContext() != state.getContext()) throw new InvalidInputException(WRONG_VENUE);
		return new SavedPeers(engine, ctx, state.inVenue(draft));
	}

	/** Opaque immutable value for local change detection, null for an absent directory. */
	public ACell value() {
		engine.requireAuthority(ctx, resource, Abilities.P2P_SAVED_READ);
		return slot.getOrDefault(null);
	}

	/** Immutable snapshot keyed by node DID. An empty label follows the advertised name. */
	public Map<String, String> list() {
		engine.requireAuthority(ctx, resource, Abilities.P2P_SAVED_READ);
		Map<String, String> result = new HashMap<>();
		bookmarks.list().forEach((key, name) -> result.put(UCAN.toDIDKey(key).toString(), name.toString()));
		return Map.copyOf(result);
	}

	/** Save a node, replacing its local name. Null or blank clears the name. */
	public void save(String did, String name) {
		engine.requireAuthority(ctx, resource, Abilities.P2P_SAVED_SAVE);
		bookmarks.save(nodeKey(did), label(name));
	}

	/** Remove the node and its label. Returns whether the node was saved. */
	public boolean forget(String did) {
		engine.requireAuthority(ctx, resource, Abilities.P2P_SAVED_FORGET);
		return bookmarks.forget(nodeKey(did));
	}

	private static AccountKey nodeKey(String did) {
		if (did == null || did.length() > 128) throw new InvalidInputException(BAD_DID);
		AString text = Strings.create(did);
		AccountKey key = UCAN.fromDIDKey(text);
		if (key == null || !text.equals(UCAN.toDIDKey(key))) throw new InvalidInputException(BAD_DID);
		return key;
	}

	private static AString label(String name) {
		if (name == null) return null;
		String text = name.strip();
		if (text.isEmpty()) return null;
		if (!isPlain(text)) throw new InvalidInputException(BAD_NAME);
		return Strings.create(text);
	}

	/** Whether {@code text} may be shown as a node's name: at most 64 characters, one line, nothing invisible. */
	static boolean isPlain(String text) {
		return text.codePointCount(0, text.length()) <= 64 && !text.regionMatches(true, 0, "<html>", 0, 6)
			&& text.codePoints().noneMatch(SavedPeers::isUnseen);
	}

	private static boolean isUnseen(int c) {
		return switch (Character.getType(c)) {
			case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
			default -> false;
		};
	}

	ACell invoke(String op, ACell input) {
		AMap<ACell, ACell> args = input == null ? Maps.empty() : RT.ensureMap(input);
		if (args == null) throw new InvalidInputException(BAD_FIELDS);
		if ("saved".equals(op)) {
			if (!args.isEmpty()) throw new InvalidInputException(BAD_FIELDS);
			AVector<ACell> entries = Vectors.empty();
			for (var item : new TreeMap<>(list()).entrySet()) {
				String name = item.getValue();
				entries = entries.conj(name.isEmpty() ? Maps.of(Fields.DID, item.getKey())
					: Maps.of(Fields.DID, item.getKey(), Fields.NAME, name));
			}
			return Maps.of(P2PAdapter.K_PEERS, entries);
		}
		if (!(args.get(Fields.DID) instanceof AString did)) throw new InvalidInputException(BAD_DID);
		if ("forget".equals(op)) {
			if (args.count() != 1) throw new InvalidInputException(BAD_FIELDS);
			return Maps.of(Fields.REMOVED, forget(did.toString()));
		}
		if (args.count() != (args.containsKey(Fields.NAME) ? 2 : 1)) throw new InvalidInputException(BAD_FIELDS);
		ACell name = args.get(Fields.NAME);
		if (name != null && !(name instanceof AString)) throw new InvalidInputException(BAD_NAME);
		save(did.toString(), name == null ? null : name.toString());
		return Maps.of(SAVED, true);
	}
}
