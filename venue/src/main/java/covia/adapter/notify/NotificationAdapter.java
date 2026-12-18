package covia.adapter.notify;

import static covia.adapter.notify.NotificationStore.*;
import static covia.api.Fields.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.grid.Principals;
import covia.venue.AdapterState;
import covia.venue.AgentEvents;
import covia.venue.RequestContext;
import covia.venue.VenueState;
import covia.venue.migration.MigrationStep;

/** Shared event history with an independent active index for each reader. */
public final class NotificationAdapter extends AAdapter {
	public static final String ADAPTER = "notify";
	private static final List<String> OPS = List.of("publish", "subscribe", "unsubscribe", "subscriptions",
		"poll", "get", "digest", "markRead", "archive", "history", "prune");
	private static final AString INSTANCE = Strings.intern("instance");
	private static final AString ACTOR = Strings.intern("actor");
	private static final AString OCCURRED = Strings.intern("occurredAt");
	private static final AString AFTER = Strings.intern("after");
	private static final AString BEFORE = Strings.intern("before");
	private static final AString IDS = Strings.intern("ids");
	private static final AString VIEW = Strings.intern("view");
	private static final AString UNREAD = Strings.intern("unread");
	private static final AString SELF = Strings.intern("self");
	private static final AString STAGED = Strings.intern("staged");
	private static final AString DIGEST = Strings.intern("digest");
	private static final AString OVERFLOW = Strings.intern("overflow");
	private static final AString FEED = Strings.intern("x/notify/feed");
	private static final AString INBOX = Strings.intern("x/notify/inbox");
	private static final AString CLIENT = Strings.intern("x/notify/client");
	private static final Set<AString> EVENT_FIELDS = Set.of(NAME, TYPE, DESCRIPTION, KEY, DATA, OCCURRED, ACTOR);
	private static final int MAX_PAGE = 100;
	private static final int MAX_BYTES = 65536;
	private static final String DENIED = "No access to this notification source or target";
	private static final String BAD_EVENT = "Expected name, type and optional description, key, data and occurredAt";
	private static final String BAD_SOURCE = "Expected a source with principal and optional instance";
	private static final String BAD_TARGET = "Choose self or the presenting token as target";
	private static final String BAD_ID = "A notification id is 32 lowercase hexadecimal digits";
	private static final String BAD_IDS = "Supply 1 to 100 notification ids";
	private static final String BAD_LIMIT = "limit must be an integer from 1 to 100";
	private static final String BAD_TYPES = "types must be a nonempty array of event kinds";
	private static final String BAD_SESSION = "Digest delivery needs a session of the subscribing agent";
	private static final String NO_EVENT = "No accessible notification for this id";

	@Override public String getName() { return ADAPTER; }
	@Override public String getDescription() { return "Durable notifications, subscriptions and independent read state."; }

	@Override protected void installAssets() {
		for (String op : OPS) {
			String path = "markRead".equals(op) ? "mark-read" : op;
			installAsset("notify/" + path, "/adapters/notify/" + op + ".json");
		}
	}

	@Override public List<MigrationStep> stateSteps() {
		return List.of(state -> {
			if (!(state instanceof AMap<?, ?> map) || !map.isEmpty()) throw new IllegalStateException("Unknown notify state");
			return EMPTY;
		});
	}

	private static AString text(ACell value, int max, String error) {
		if (!(value instanceof AString s) || s.count() > max || s.toString().isBlank()) throw new InvalidInputException(error);
		return s;
	}

	private static Blob id(ACell value) {
		if (!(value instanceof AString s) || s.count() != 32) throw new InvalidInputException(BAD_ID);
		Blob result = Blob.fromHex(s.toString());
		if (result == null || !hex(result).equals(s)) throw new InvalidInputException(BAD_ID);
		return result;
	}

	private static int limit(AMap<AString, ACell> in) {
		if (in.get(LIMIT) == null) return 20;
		if (!(in.get(LIMIT) instanceof CVMLong n) || n.longValue() < 1 || n.longValue() > MAX_PAGE)
			throw new InvalidInputException(BAD_LIMIT);
		return (int) n.longValue();
	}

	private static AMap<AString, ACell> source(ACell value) {
		if (!(value instanceof AMap<?, ?> m) || m.count() != (m.get(INSTANCE) == null ? 1 : 2))
			throw new InvalidInputException(BAD_SOURCE);
		text(m.get(PRINCIPAL), 512, BAD_SOURCE);
		if (m.get(INSTANCE) != null) text(m.get(INSTANCE), 256, BAD_SOURCE);
		return RT.ensureMap(value);
	}

	private static AMap<AString, ACell> event(AMap<AString, ACell> fields, AMap<AString, ACell> source) {
		for (ACell field : fields.keySet()) if (!EVENT_FIELDS.contains(field)) throw new InvalidInputException(BAD_EVENT);
		text(fields.get(NAME), 256, BAD_EVENT);
		text(fields.get(TYPE), 128, BAD_EVENT);
		if (fields.get(KEY) != null) text(fields.get(KEY), 256, BAD_EVENT);
		if (fields.get(DESCRIPTION) != null) text(fields.get(DESCRIPTION), 4096, BAD_EVENT);
		if (fields.get(ACTOR) != null) text(fields.get(ACTOR), 512, BAD_EVENT);
		if (fields.get(OCCURRED) != null && !(fields.get(OCCURRED) instanceof CVMLong))
			throw new InvalidInputException(BAD_EVENT);
		if (Cells.storageSize(fields) > MAX_BYTES) throw new InvalidInputException("Notification exceeds 64 KiB");
		return fields.assoc(SOURCE, source);
	}

	private static AMap<AString, ACell> target(RequestContext ctx, ACell selector) {
		AMap<AString, ACell> t = Maps.of(PRINCIPAL, ctx.getAuthorityDID());
		if (ctx.getTokens().isEmpty()) {
			if (selector == null || SELF.equals(selector)) return t;
		} else {
			if (SELF.equals(selector)) return t;
			if (TOKEN.equals(selector) && ctx.getTokens().count() == 1) return t.assoc(TOKEN, ctx.getTokens().get(0));
		}
		throw new InvalidInputException(BAD_TARGET);
	}

	private static AString resource(ACell target) {
		return RT.getIn(target, TOKEN) == null ? INBOX : CLIENT;
	}

	private RequestContext reader(ACell target) {
		AMap<AString, ACell> token = RT.ensureMap(RT.getIn(target, TOKEN));
		AString principal = RT.ensureString(RT.getIn(target, PRINCIPAL));
		RequestContext ctx = token == null ? engine.context(Principals.userOf(principal), principal) : engine.tokenContext(token);
		if (!principal.equals(ctx.getAuthorityDID())) throw new AuthException(DENIED);
		return ctx;
	}

	private NotificationSource provider(AMap<AString, ACell> source) {
		String path = AAdapter.path(engine, RT.ensureString(source.get(PRINCIPAL)));
		if (path == null) return null;
		String name = path.split("/", 3)[1];
		return engine.getAdapter(name) instanceof NotificationSource p && engine.adapterFailure(name) == null ? p : null;
	}

	private boolean readable(RequestContext ctx, AMap<AString, ACell> source) {
		if (ctx.getUserDID().equals(source.get(PRINCIPAL)) && source.get(INSTANCE) == null)
			return engine.authorityCovers(ctx, FEED, Abilities.NOTIFY_READ);
		NotificationSource p = provider(source);
		return p != null && p.mayReadNotifications(ctx, source);
	}

	private boolean eligible(ACell target, AMap<AString, ACell> source) {
		try {
			RequestContext ctx = reader(target);
			return engine.authorityCovers(ctx, resource(target), Abilities.NOTIFY_READ) && readable(ctx, source);
		} catch (AuthException noLongerStanding) {
			return false;
		}
	}

	/**
	 * Trusted adapter entry point. Join the publisher's venue transaction.
	 * The publisher authorises any direct recipients and vouches for actor.
	 * A source with a reusable name should supply a stable instance id.
	 */
	public Blob publish(VenueState draft, AAdapter publisher, String path, AString instance,
			AMap<AString, ACell> fields, Set<AString> direct) {
		AString did = path == null ? publisher.principal() : publisher.principal(path);
		AMap<AString, ACell> src = Maps.of(PRINCIPAL, did);
		if (instance != null) src = src.assoc(INSTANCE, instance);
		if (provider(source(src)) != publisher) throw new AuthException(DENIED);
		AVector<ACell> targets = Vectors.empty();
		for (AString principal : direct) {
			ACell t = Maps.of(PRINCIPAL, principal);
			if (!eligible(t, src)) throw new AuthException(DENIED);
			targets = targets.conj(t);
		}
		return append(adapterState().inVenue(draft), src, fields, targets);
	}

	private Blob append(AdapterState state, AMap<AString, ACell> src, AMap<AString, ACell> fields, AVector<ACell> direct) {
		NotificationStore store = new NotificationStore(state.get());
		Blob result = store.publish(event(fields, src), direct, t -> eligible(t, src), engine.currentTimestamp().longValue());
		store.save(state);
		return result;
	}

	private <T> T write(RequestContext ctx, Function<NotificationStore, T> action) {
		return adapterState(ctx.getUserDID()).withDefault(EMPTY).transact(draft -> {
			NotificationStore store = new NotificationStore(draft.get());
			T result = action.apply(store);
			store.save(draft);
			return result;
		});
	}

	@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		try {
			if (!ctx.isAuthenticated() || ctx.getUserDID() == null || engine.isPublicPrincipal(ctx.getAuthorityDID()))
				throw new AuthException(DENIED);
			AMap<AString, ACell> in = input == null ? Maps.empty() : RT.ensureMap(input);
			if (in == null) throw new InvalidInputException("Expected a notification request object");
			return CompletableFuture.completedFuture(invoke(ctx, getSubOperation(meta), in));
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private ACell invoke(RequestContext ctx, String op, AMap<AString, ACell> in) {
		if ("prune".equals(op)) {
			engine.requireVenueAuthority(ctx, "adapters", Abilities.ADMIN_ADAPTER_MANAGE);
			if (!(in.get(BEFORE) instanceof CVMLong before)) throw new InvalidInputException("before must be epoch milliseconds");
			return write(ctx, store -> store.prune(before.longValue(), after(in), limit(in), this::deletedToken));
		}
		if ("publish".equals(op)) {
			// A private account feed for local use. No caller-selected identity or direct delivery.
			if (!ctx.getUserDID().equals(ctx.getAuthorityDID()) || in.containsKey(ACTOR)) throw new AuthException(DENIED);
			engine.requireAuthority(ctx, FEED, Abilities.NOTIFY_PUBLISH);
			AMap<AString, ACell> src = Maps.of(PRINCIPAL, ctx.getUserDID());
			Blob result = adapterState(ctx.getUserDID()).withDefault(EMPTY).transact(d -> append(d, src, in, Vectors.empty()));
			return Maps.of(ID, hex(result), SOURCE, src);
		}
		if ("history".equals(op) || ("get".equals(op) && in.containsKey(SOURCE))) {
			AMap<AString, ACell> src = source(in.get(SOURCE));
			if (!readable(ctx, src)) throw new AuthException(DENIED);
			NotificationSource p = provider(src);
			if (p == null) {
				if (!ctx.getUserDID().equals(ctx.getAuthorityDID())) throw new AuthException(DENIED);
				engine.requireAuthority(ctx, FEED, Abilities.NOTIFY_PUBLISH);
			} else if (!p.mayInspectRecipients(ctx, src)) throw new AuthException(DENIED);
			NotificationStore history = new NotificationStore(adapterState(ctx.getUserDID()).get());
			if ("get".equals(op)) {
				Blob id = id(in.get(ID));
				if (!history.history(src).containsKey(id)) throw new NotFoundException(NO_EVENT, hex(id).toString());
				return history.event(id).assoc(RECIPIENTS, history.recipients(id));
			}
			return page(history, ctx, in, null, src);
		}
		AMap<AString, ACell> t = target(ctx, in.get(TARGET));
		engine.requireAuthority(ctx, resource(t), Abilities.NOTIFY_READ);
		if ("subscribe".equals(op) || "unsubscribe".equals(op)) {
			engine.requireAuthority(ctx, resource(t), Abilities.NOTIFY_SUBSCRIBE);
			AMap<AString, ACell> src = source(in.get(SOURCE));
			ACell options = "subscribe".equals(op) ? options(ctx, in) : null;
			return write(ctx, store -> {
				if (options != null && !readable(ctx, src)) throw new AuthException(DENIED);
				store.subscribe(src, t, options);
				return Maps.of(SOURCE, src);
			});
		}
		if ("archive".equals(op) || "markRead".equals(op)) {
			engine.requireAuthority(ctx, resource(t), Abilities.NOTIFY_UPDATE);
			return change(ctx, t, in, "archive".equals(op));
		}
		NotificationStore store = new NotificationStore(adapterState(ctx.getUserDID()).get());
		return switch (op) {
			case "subscriptions" -> {
				AVector<ACell> items = Vectors.empty();
				for (var row : store.subscriptions().entrySet()) {
					ACell sub = RT.getIn(row.getValue(), t);
					if (sub != null && readable(ctx, source(row.getKey()))) items = items.conj(map(sub).assoc(SOURCE, row.getKey()));
				}
				yield Maps.of(ITEMS, items);
			}
			case "poll" -> page(store, ctx, in, t, null);
			case "digest" -> digest(store, ctx, t);
			case "get" -> {
				Blob id = id(in.get(ID));
				AMap<AString, ACell> event = store.event(id);
				if (event == null || RT.getIn(store.historyRecipients(id), t) == null || !readable(ctx, source(event.get(SOURCE))))
					throw new NotFoundException(NO_EVENT, hex(id).toString());
				yield delivery(event, t, store.active(t).get(id));
			}
			default -> throw new InvalidInputException("Unknown notification operation");
		};
	}

	private boolean deletedToken(ACell t) {
		ACell ref = RT.getIn(t, TOKEN);
		if (ref == null || engine.tokens() == null) return false;
		return !RT.getIn(ref, ID).equals(engine.tokens().token(RT.ensureString(RT.getIn(ref, OWNER)),
			RT.ensureString(RT.getIn(ref, NAME))).id());
	}

	private static ACell options(RequestContext ctx, AMap<AString, ACell> in) {
		AMap<AString, ACell> opts = Maps.empty();
		if (in.get(TYPES) != null) {
			AVector<ACell> types = RT.ensureVector(in.get(TYPES));
			if (types == null || types.isEmpty() || types.count() > MAX_PAGE) throw new InvalidInputException(BAD_TYPES);
			for (ACell type : types) text(type, 128, BAD_TYPES);
			opts = opts.assoc(TYPES, types);
		}
		if (CVMBool.TRUE.equals(in.get(DIGEST))) {
			if (ctx.getSessionId() == null || ctx.getAgentId() == null || !ctx.getTokens().isEmpty() || !ctx.getAuthorityDID().equals(
					Principals.agentDID(ctx.getUserDID(), ctx.getAgentId())))
				throw new InvalidInputException(BAD_SESSION);
			opts = opts.assoc(SESSION_ID, ctx.getSessionId());
		}
		return opts;
	}

	private static Blob after(AMap<AString, ACell> in) {
		return in.get(AFTER) == null ? null : id(in.get(AFTER));
	}

	private static ACell delivery(AMap<AString, ACell> event, ACell target, ACell entry) {
		AMap<ACell, ACell> fields = map(entry).assoc(TARGET, publicTarget(target)).assoc(ACTIVE, CVMBool.create(entry != null));
		return event.assoc(DELIVERY, fields);
	}

	/** A cursor may name only a visible entry. Revocations must not leak ids or counts. */
	private ACell page(NotificationStore store, RequestContext ctx, AMap<AString, ACell> in, ACell t, ACell history) {
		Index<Blob, ACell> rows = history == null ? store.active(t) : store.history(history);
		long start = NotificationStore.start(rows, after(in));
		int size = limit(in);
		boolean unread = UNREAD.equals(in.get(VIEW));
		if (in.get(VIEW) != null && !unread && !ACTIVE.equals(in.get(VIEW))) throw new InvalidInputException("Unknown poll view");
		AVector<ACell> items = Vectors.empty();
		Blob last = null;
		for (long i = start; i < rows.count(); i++) {
			var entry = rows.entryAt(i);
			Blob id = entry.getKey();
			AMap<AString, ACell> event = store.event(id).dissoc(DATA);
			if (history == null && ((unread && RT.getIn(entry.getValue(), READ_AT) != null)
					|| !readable(ctx, source(event.get(SOURCE))))) continue;
			if (items.count() == size) return Maps.of(ITEMS, items, NEXT, hex(last));
			items = items.conj(history == null ? delivery(event, t, entry.getValue())
				: event.assoc(RECIPIENTS, store.recipients(id)));
			last = id;
		}
		return Maps.of(ITEMS, items);
	}

	private ACell digest(NotificationStore store, RequestContext ctx, ACell target) {
		if (ctx.getExecutionScope().agentId() != null && !ctx.getAuthorityDID().equals(
				Principals.agentDID(ctx.getExecutionScope().ownerDID(), ctx.getExecutionScope().agentId())))
			throw new AuthException(DENIED);
		var active = store.active(target);
		AMap<ACell, ACell> seen = Maps.empty();
		AVector<ACell> items = Vectors.empty();
		boolean more = false;
		for (long i = 0; i < active.count(); i++) {
			var row = active.entryAt(i);
			if (RT.getIn(row.getValue(), READ_AT) != null) continue;
			AMap<AString, ACell> event = store.event(row.getKey());
			var src = source(event.get(SOURCE));
			if (seen.containsKey(src)) continue;
			if (Principals.isAgentDID(ctx.getAuthorityDID()) && (ctx.getSessionId() == null ||
					!ctx.getSessionId().equals(RT.getIn(store.subscriptions(), src, target, SESSION_ID)))) continue;
			if (!readable(ctx, src)) continue;
			var item = Maps.of(SOURCE, src, ID, event.get(ID), NAME, event.get(NAME));
			AVector<ACell> next = items.conj(item);
			if (items.count() == 4 || convex.core.util.JSON.printPretty(next).count() > 960) {
				more = true;
				break;
			}
			seen = seen.assoc(src, CVMBool.TRUE);
			items = next;
		}
		return Maps.of(ITEMS, items, OVERFLOW, more);
	}

	private record Change(ACell target, List<Blob> ids, boolean archive, CVMLong time) {}

	// A cycle and its parallel tool calls share one live handle. Never keep
	// the handle (or its RequestContext) in the value. Abandoned cycles expire.
	private final WeakHashMap<AgentEvents.Cycle, List<Change>> pending = new WeakHashMap<>();

	private ACell change(RequestContext ctx, ACell target, AMap<AString, ACell> in, boolean archive) {
		if (!(in.get(IDS) instanceof AVector<?> values) || values.isEmpty() || values.count() > MAX_PAGE)
			throw new InvalidInputException(BAD_IDS);
		List<Blob> ids = new ArrayList<>();
		for (ACell value : values) ids.add(id(value));
		Change change = new Change(target, ids, archive, engine.currentTimestamp());
		if (ctx.getClaim() != null || ctx.getCycle() != null) {
			if (ctx.getClaim() == null || ctx.getCycle() == null || ctx.getAgentId() == null || !ctx.getTokens().isEmpty()
					|| !ctx.getAuthorityDID().equals(Principals.agentDID(ctx.getExecutionScope().ownerDID(),
						ctx.getExecutionScope().agentId()))) throw new AuthException(DENIED);
			synchronized (pending) {
				pending.computeIfAbsent(ctx.getCycle(), ignored -> new ArrayList<>()).add(change);
			}
			return Maps.of(STAGED, true);
		}
		if (Principals.isAgentDID(ctx.getAuthorityDID()) && ctx.getTokens().isEmpty()) throw new AuthException(DENIED);
		return write(ctx, store -> {
			apply(store, ctx, change);
			return Maps.of(STAGED, false);
		});
	}

	private void apply(NotificationStore store, RequestContext ctx, Change change) {
		for (Blob id : change.ids()) {
			if (!store.active(change.target()).containsKey(id)) continue;
			if (readable(ctx, source(store.event(id).get(SOURCE))))
				store.change(change.target(), id, change.archive(), change.time());
		}
	}

	/** Snapshot once outside the retryable merge. Apply only while the claim stands. */
	public Consumer<VenueState> finishCycle(AgentEvents.Cycle cycle) {
		synchronized (pending) {
			List<Change> changes = pending.remove(cycle);
			return changes == null ? null : draft -> commitCycle(draft, changes);
		}
	}

	private void commitCycle(VenueState draft, List<Change> changes) {
		AdapterState state = adapterState().inVenue(draft);
		NotificationStore store = new NotificationStore(state.get());
		for (Change c : changes) {
			try {
				RequestContext ctx = reader(c.target());
				engine.requireAuthority(ctx, resource(c.target()), Abilities.NOTIFY_READ);
				engine.requireAuthority(ctx, resource(c.target()), Abilities.NOTIFY_UPDATE);
				apply(store, ctx, c);
			} catch (AuthException revoked) {
				// An access change leaves outstanding work intact.
			}
		}
		store.save(state);
	}

	@Override public void deleteUserState(AString did, AdapterState state) {
		remove(state, t -> did.equals(Principals.userOf(RT.ensureString(RT.getIn(t, PRINCIPAL)))));
	}

	@Override public void deleteAgentState(AString did, AdapterState state) {
		remove(state, t -> did.equals(RT.getIn(t, PRINCIPAL)));
	}

	private static void remove(AdapterState state, java.util.function.Predicate<ACell> predicate) {
		if (state.get() == null) return;
		NotificationStore store = new NotificationStore(state.get());
		store.removeTargets(predicate);
		store.save(state);
	}
}
