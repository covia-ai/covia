package covia.adapter.notify;

import static covia.adapter.notify.NotificationStore.*;
import static covia.api.Fields.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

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
import covia.adapter.Waits;
import covia.adapter.callable.CallableAdapter;
import covia.api.Abilities;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.grid.Principals;
import covia.venue.AdapterState;
import covia.venue.AgentEvents;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.VenueState;
import covia.venue.migration.MigrationStep;
import covia.utils.SettingPaths;

/** Shared event history with an independent active index for each reader. */
public final class NotificationAdapter extends AAdapter implements AutoCloseable {
	public static final String ADAPTER = "notify";
	private static final List<String> OPS = List.of("publish", "send", "withdraw", "subscribe", "unsubscribe",
		"subscriptions", "poll", "wait", "get", "digest", "markRead", "archive", "history", "prune");
	/** The field of a source that tells one use of a reusable name from the next. */
	public static final AString INSTANCE = Strings.intern("instance");
	/** The most bytes of a notification's name; {@link #fitName} cuts a longer one. */
	public static final int MAX_NAME = 256;
	private static final AString ELLIPSIS = Strings.intern("…");
	/** Setting: the most unread notifications one agent may have waiting with its owner. */
	static final AString K_MAX_UNREAD = Strings.intern("maxUnread");
	static final long DEFAULT_MAX_UNREAD = 20;
	/** The event field naming the principal whose action caused it, which the publisher vouches for. */
	public static final AString ACTOR = Strings.intern("actor");
	/** The event field, true, of news that is delivered and listed but ends nobody's wait. Only a publishing adapter sets it. */
	public static final AString QUIET = Strings.intern("quiet");
	private static final AString OCCURRED = Strings.intern("occurredAt");
	private static final AString AFTER = Strings.intern("after");
	private static final AString BEFORE = Strings.intern("before");
	private static final AString IDS = Strings.intern("ids");
	private static final AString VIEW = Strings.intern("view");
	private static final AString UNREAD = Strings.intern("unread");
	private static final AString SELF = Strings.intern("self");
	private static final AString STAGED = Strings.intern("staged");
	private static final AString DIGEST = Strings.intern("digest");
	private static final AString REPLACE = Strings.intern("replace");
	private static final AString WITHDRAWN = Strings.intern("withdrawn");
	private static final AString OVERFLOW = Strings.intern("overflow");
	private static final AString FEED = Strings.intern("x/notify/feed");
	private static final AString INBOX = Strings.intern("x/notify/inbox");
	private static final AString CLIENT = Strings.intern("x/notify/client");
	private static final Set<AString> EVENT_FIELDS = Set.of(NAME, TYPE, DESCRIPTION, KEY, DATA, OCCURRED, ACTOR, CALLED_THROUGH, QUIET);
	private static final int MAX_PAGE = 100;
	private static final int MAX_BYTES = 65536;
	private static final String DENIED = "No access to this notification source or target";
	private static final String BAD_EVENT = "Expected name, type and optional description, key, data and occurredAt";
	private static final String BAD_KEY = "Give the key the notification was sent with";
	private static final String REPLACE_NEEDS_KEY = "replace needs the key of the notification to replace";
	/** Refusal of one more notification from an agent whose owner has not read the last {@code %d}. */
	public static final String TOO_MANY_UNREAD = "Your owner has not read your last %d notifications, the most you may have waiting. "
		+ "Withdraw or replace one that no longer matters, or say more in fewer";
	/** Refusal of a {@code maxUnread} setting. */
	public static final String BAD_MAX_UNREAD = "adapters.notify.maxUnread must be a positive integer";
	private static final String BAD_SOURCE = "Expected a source with principal and optional instance";
	private static final String BAD_TARGET = "Choose self or the presenting token as target";
	private static final String BAD_ID = "A notification id is 32 lowercase hexadecimal digits";
	private static final String BAD_IDS = "Supply 1 to 100 notification ids";
	private static final String BAD_LIMIT = "limit must be an integer from 1 to 100";
	private static final String BAD_TYPES = "types must be a nonempty array of event kinds";
	private static final String BAD_SESSION = "Digest delivery needs a session of the subscribing agent";
	private static final String BAD_VIEW = "Unknown poll view";
	private static final String NO_EVENT = "No accessible notification for this id";
	private static final String STOPPED = "Notifications are stopped";

	private final Waits waits = new Waits(STOPPED);
	private volatile long maxUnread = DEFAULT_MAX_UNREAD;

	/** The adapter {@code publisher} tells people through, or null when either of them is not running here. */
	public static NotificationAdapter runningFor(Engine engine, AAdapter publisher) {
		return engine.getAdapter(ADAPTER) instanceof NotificationAdapter adapter
			&& engine.adapterFailure(ADAPTER) == null
			&& engine.adapterFailure(publisher.getName()) == null ? adapter : null;
	}

	@Override public String getName() { return ADAPTER; }
	@Override public String getDescription() { return "Durable notifications, subscriptions and independent read state."; }

	@Override public void configure(AMap<AString, ACell> config, boolean strict) {
		long limit = DEFAULT_MAX_UNREAD;
		if (config != null) {
			if (strict) {
				String unknown = SettingPaths.unknown("adapters.notify", config, List.of(K_MAX_UNREAD));
				if (unknown != null) throw new ConfigurationException(unknown);
			}
			ACell given = config.get(K_MAX_UNREAD);
			if (given != null) {
				if (!(given instanceof CVMLong n) || n.longValue() < 1) throw new ConfigurationException(BAD_MAX_UNREAD);
				limit = n.longValue();
			}
		}
		maxUnread = limit;
	}

	@Override public AMap<AString, ACell> publicConfig() { return publicConfig(K_MAX_UNREAD.toString()); }

	@Override protected void installAssets() {
		installSkill("agents/notifications", "/skills/notifications.json");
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

	/** An identity: as long as the venue lets it be, since a notification only repeats who somebody already is here. */
	private static void identity(ACell value, String error) {
		if (!(value instanceof AString s) || s.toString().isBlank()) throw new InvalidInputException(error);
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
		identity(m.get(PRINCIPAL), BAD_SOURCE);
		if (m.get(INSTANCE) != null) identity(m.get(INSTANCE), BAD_SOURCE);
		return RT.ensureMap(value);
	}

	private static AMap<AString, ACell> event(AMap<AString, ACell> fields, AMap<AString, ACell> source) {
		for (ACell field : fields.keySet()) if (!EVENT_FIELDS.contains(field)) throw new InvalidInputException(BAD_EVENT);
		text(fields.get(NAME), MAX_NAME, BAD_EVENT);
		text(fields.get(TYPE), 128, BAD_EVENT);
		if (fields.get(KEY) != null) text(fields.get(KEY), 256, BAD_EVENT);
		if (fields.get(DESCRIPTION) != null) text(fields.get(DESCRIPTION), 4096, BAD_EVENT);
		if (fields.get(ACTOR) != null) identity(fields.get(ACTOR), BAD_EVENT);
		if (fields.get(OCCURRED) != null && !(fields.get(OCCURRED) instanceof CVMLong))
			throw new InvalidInputException(BAD_EVENT);
		if (fields.get(QUIET) != null && !(fields.get(QUIET) instanceof CVMBool)) throw new InvalidInputException(BAD_EVENT);
		if (Cells.storageSize(fields.dissoc(ACTOR).dissoc(CALLED_THROUGH)) > MAX_BYTES) throw new InvalidInputException("Notification exceeds 64 KiB");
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

	/**
	 * The resource of a feed in {@code account}, the account's own or one of its
	 * agents', which lies beneath it; null for any other source.
	 */
	private static AString feed(AString account, AMap<AString, ACell> source) {
		AString principal = RT.ensureString(source.get(PRINCIPAL));
		if (source.get(INSTANCE) != null || !account.equals(Principals.userOf(principal))) return null;
		if (account.equals(principal)) return FEED;
		return Principals.isAgentDID(principal) ? Strings.create(FEED + "/g/" + Principals.agentIdOf(principal)) : null;
	}

	private boolean readable(RequestContext ctx, AMap<AString, ACell> source) {
		AString feed = feed(ctx.getUserDID(), source);
		if (feed != null) return engine.authorityCovers(ctx, feed, Abilities.NOTIFY_READ);
		NotificationSource p = provider(source);
		return p != null && p.mayReadNotifications(ctx, source);
	}

	/** Asked inside the publisher's transaction, so it runs no gate: a source that a gate guards is not followed. */
	private boolean eligible(ACell target, AMap<AString, ACell> source) {
		try {
			RequestContext ctx = reader(target).withoutGates();
			return engine.authorityCovers(ctx, resource(target), Abilities.NOTIFY_READ) && readable(ctx, source);
		} catch (AuthException noLongerStanding) {
			return false;
		}
	}

	/**
	 * Whether {@code principal} may have notifications of this source delivered:
	 * it has an inbox it may read, and the publisher lets it read the source.
	 * {@link #publish} refuses a direct recipient that may not.
	 */
	public boolean mayReceive(AString principal, AAdapter publisher, String path, AString instance) {
		return eligible(recipient(principal), sourceOf(publisher, path, instance));
	}

	/** The target a direct recipient names: a principal by its DID, or one access token by its reference. */
	private AMap<AString, ACell> recipient(ACell direct) {
		if (direct instanceof AString principal) return Maps.of(PRINCIPAL, principal);
		AMap<AString, ACell> token = RT.ensureMap(direct);
		return Maps.of(PRINCIPAL, engine.tokenContext(token).getAuthorityDID(), TOKEN, token);
	}

	/**
	 * Trusted adapter entry point. Join the publisher's venue transaction.
	 * The publisher authorises any direct recipients and vouches for actor.
	 * A source with a reusable name should supply a stable instance id. A
	 * source that belongs to one account gives that account's DID as its
	 * instance, and goes when the account is deleted.
	 *
	 * @param direct whom to tell besides the source's followers: each a
	 *               principal's DID, or an access token's reference for that
	 *               token alone
	 */
	public Blob publish(VenueState draft, AAdapter publisher, String path, AString instance,
			AMap<AString, ACell> fields, Set<? extends ACell> direct) {
		return publish(draft, publisher, path, instance, fields, direct, false);
	}

	/**
	 * As {@link #publish(VenueState, AAdapter, String, AString, AMap, Set)}.
	 *
	 * @param replace whether different content under the event's key takes the
	 *                place of what the publisher sent there, which is withdrawn
	 */
	public Blob publish(VenueState draft, AAdapter publisher, String path, AString instance,
			AMap<AString, ACell> fields, Set<? extends ACell> direct, boolean replace) {
		AMap<AString, ACell> src = sourceOf(publisher, path, instance);
		AVector<ACell> targets = Vectors.empty();
		for (ACell named : direct) {
			ACell t = recipient(named);
			if (!eligible(t, src)) throw new AuthException(DENIED);
			targets = targets.conj(t);
		}
		AdapterState state = adapterState().inVenue(draft);
		NotificationStore store = new NotificationStore(state.get());
		Blob result = append(store, src, fields, targets, replace);
		store.save(state);
		return result;
	}

	/**
	 * Tells a source's followers of something {@code by} did, in the
	 * publisher's venue transaction. {@code by} is not told of its own act.
	 * Several tools may act as one principal, so each is known by its access
	 * token. Nothing is recorded when there is nobody to tell, so this suits a
	 * source that keeps a history of its own.
	 *
	 * @return the notification's id, or null when there is nobody to tell
	 */
	public Blob tellFollowers(VenueState draft, AAdapter publisher, String path, AString instance,
			AMap<AString, ACell> fields, RequestContext by) {
		AMap<AString, ACell> src = sourceOf(publisher, path, instance);
		AdapterState state = adapterState().inVenue(draft);
		if (state.get() == null) return null;
		NotificationStore store = new NotificationStore(state.get());
		AVector<ACell> targets = store.followers(src, fields.get(TYPE), t -> !isSelf(t, by) && eligible(t, src));
		if (targets.isEmpty()) return null;
		Blob result = store.publish(event(fields, src), targets, false, engine.currentTimestamp().longValue());
		store.save(state);
		return result;
	}

	/** Whether {@code target} is the requester: its access token, or its principal when nothing narrows it. */
	private static boolean isSelf(ACell target, RequestContext ctx) {
		if (!ctx.getAuthorityDID().equals(RT.getIn(target, PRINCIPAL))) return false;
		ACell token = RT.getIn(target, TOKEN);
		return token == null ? !ctx.isNarrowed() : ctx.getTokens().contains(token);
	}

	/** Removes a source that is no more, with what it sent and who followed it, in the publisher's venue transaction. */
	public void forget(VenueState draft, AAdapter publisher, String path, AString instance) {
		AdapterState state = adapterState().inVenue(draft);
		if (state.get() == null) return;
		NotificationStore store = new NotificationStore(state.get());
		store.removeSources(sourceOf(publisher, path, instance)::equals);
		store.save(state);
	}

	/**
	 * Takes back what {@code publisher} sent under {@code key}, in its venue
	 * transaction: no recipient has it outstanding any more, and the key is
	 * free again. History keeps it.
	 *
	 * @return the withdrawn notification's id, or null when there is none under the key
	 */
	public Blob withdraw(VenueState draft, AAdapter publisher, String path, AString instance, AString key) {
		AMap<AString, ACell> src = sourceOf(publisher, path, instance);
		AdapterState state = adapterState().inVenue(draft);
		if (state.get() == null) return null;
		NotificationStore store = new NotificationStore(state.get());
		Blob result = store.withdraw(src, key, engine.currentTimestamp().longValue());
		if (result != null) store.save(state);
		return result;
	}

	private AMap<AString, ACell> sourceOf(AAdapter publisher, String path, AString instance) {
		AMap<AString, ACell> src = Maps.of(PRINCIPAL, path == null ? publisher.principal() : publisher.principal(path));
		if (instance != null) src = src.assoc(INSTANCE, instance);
		if (provider(source(src)) != publisher) throw new AuthException(DENIED);
		return src;
	}

	private Blob append(NotificationStore store, AMap<AString, ACell> src, AMap<AString, ACell> fields, AVector<ACell> direct, boolean replace) {
		AMap<AString, ACell> event = event(fields, src);
		AVector<ACell> targets = direct.concat(store.followers(src, event.get(TYPE), t -> eligible(t, src)));
		return store.publish(event, targets, replace, engine.currentTimestamp().longValue());
	}

	/** {@code text} as a notification's name: within {@link #MAX_NAME} bytes, a longer one cut and ended with an ellipsis. */
	public static AString fitName(AString text) {
		if (text.count() <= MAX_NAME) return text;
		byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
		int end = MAX_NAME - (int) ELLIPSIS.count();
		while ((bytes[end] & 0xC0) == 0x80) end--; // never inside a character
		return Strings.create(new String(bytes, 0, end, StandardCharsets.UTF_8) + ELLIPSIS);
	}

	/**
	 * What {@code principal} has outstanding, oldest first, each as
	 * {@code notify:poll} gives it with its {@code data}. A read for code in the
	 * venue's own process that shows a principal their notifications: it checks
	 * what the principal may read, as every delivery is checked, and records no job.
	 */
	public AVector<ACell> outstanding(AString principal) {
		AMap<AString, ACell> target = Maps.of(PRINCIPAL, principal);
		RequestContext ctx = reader(target);
		engine.requireAuthority(ctx, INBOX, Abilities.NOTIFY_READ);
		NotificationStore store = new NotificationStore(adapterState(ctx.getUserDID()).get());
		Index<Blob, ACell> rows = store.active(target);
		AVector<ACell> items = Vectors.empty();
		for (long i = 0; i < rows.count(); i++) {
			var row = rows.entryAt(i);
			AMap<AString, ACell> event = store.event(row.getKey());
			if (readable(ctx, source(event.get(SOURCE)))) items = items.conj(delivery(event, target, row.getValue()));
		}
		return items;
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
			String op = getSubOperation(meta);
			return "wait".equals(op) ? await(ctx, in) : CompletableFuture.completedFuture(invoke(ctx, op, in));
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
			AMap<AString, ACell> src = ownFeed(ctx);
			Blob result = write(ctx, store -> append(store, src, fields(ctx, in), Vectors.empty(), replaces(in)));
			return Maps.of(ID, hex(result), SOURCE, src);
		}
		if ("send".equals(op)) return send(ctx, in);
		if ("withdraw".equals(op)) {
			AMap<AString, ACell> src = ownFeed(ctx);
			AString key = text(in.get(KEY), 256, BAD_KEY);
			Blob id = write(ctx, store -> store.withdraw(src, key, engine.currentTimestamp().longValue()));
			AMap<AString, ACell> result = Maps.of(WITHDRAWN, CVMBool.create(id != null));
			return id == null ? result : result.assoc(ID, hex(id));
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
			return page(history, ctx, Query.of(in), null, src);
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
			case "poll" -> page(store, ctx, Query.of(in), t, null);
			case "digest" -> digest(store, ctx, t);
			case "get" -> {
				Blob id = id(in.get(ID));
				AMap<AString, ACell> event = store.event(id);
				if (event == null || !store.sentTo(id).containsKey(t) || !readable(ctx, source(event.get(SOURCE))))
					throw new NotFoundException(NO_EVENT, hex(id).toString());
				yield delivery(event, t, store.active(t).get(id));
			}
			default -> throw new InvalidInputException("Unknown notification operation");
		};
	}

	/**
	 * Tells the caller's own user: an agent its owner, a person themselves. As
	 * with a question put to them ({@code hitl:request}), an agent needs no
	 * right to tell its owner something, and it says who it is by who it is.
	 */
	private ACell send(RequestContext ctx, AMap<AString, ACell> in) {
		if (in.containsKey(ACTOR)) throw new AuthException(DENIED);
		AMap<AString, ACell> src = ownFeed(ctx);
		AString owner = ctx.getUserDID();
		AVector<ACell> to = Vectors.of(Maps.of(PRINCIPAL, owner));
		long limit = owner.equals(src.get(PRINCIPAL)) ? Long.MAX_VALUE : maxUnread;
		Blob result = write(ctx, store -> {
			Blob id = append(store, src, fields(ctx, in), to, replaces(in));
			if (store.unread(to.get(0), src) > limit) throw new InvalidStateException(TOO_MANY_UNREAD.formatted(limit));
			return id;
		});
		return Maps.of(ID, hex(result), SOURCE, src);
	}

	/**
	 * The feed the caller sends as: its own principal's, in the account it acts
	 * in. An agent of the account sends as itself with no further right; the
	 * account's own feed needs {@code notify/publish}, so a narrowed request
	 * speaks for the person only when they allowed it.
	 */
	private AMap<AString, ACell> ownFeed(RequestContext ctx) {
		AMap<AString, ACell> src = Maps.of(PRINCIPAL, ctx.getAuthorityDID());
		AString feed = feed(ctx.getUserDID(), src);
		if (feed == null) throw new AuthException(DENIED);
		if (FEED.equals(feed) || !ctx.getTokens().isEmpty()) engine.requireAuthority(ctx, feed, Abilities.NOTIFY_PUBLISH);
		return src;
	}

	/**
	 * An event's fields as given, without the request to replace another, and
	 * naming the callables' calls {@code ctx} came through, since its source is
	 * then the callable's issuer. No caller may say that itself.
	 */
	private static AMap<AString, ACell> fields(RequestContext ctx, AMap<AString, ACell> in) {
		if (in.containsKey(CALLED_THROUGH) || in.containsKey(QUIET)) throw new InvalidInputException(BAD_EVENT);
		AVector<ACell> calledThrough = CallableAdapter.calledThrough(ctx);
		AMap<AString, ACell> fields = in.dissoc(REPLACE);
		return (calledThrough == null) ? fields : fields.assoc(CALLED_THROUGH, calledThrough);
	}

	private static boolean replaces(AMap<AString, ACell> in) {
		if (!CVMBool.TRUE.equals(in.get(REPLACE))) return false;
		if (in.get(KEY) == null) throw new InvalidInputException(REPLACE_NEEDS_KEY);
		return true;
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

	/** The part of a list a request asks for. */
	private record Query(Blob after, int limit, boolean unread) {
		static Query of(AMap<AString, ACell> in) {
			ACell view = in.get(VIEW);
			if (view != null && !UNREAD.equals(view) && !ACTIVE.equals(view)) throw new InvalidInputException(BAD_VIEW);
			return new Query(NotificationAdapter.after(in), NotificationAdapter.limit(in), UNREAD.equals(view));
		}
	}

	/** Answers as a poll does once something worth waking for is outstanding, or with nothing when time runs out. */
	private CompletableFuture<ACell> await(RequestContext ctx, AMap<AString, ACell> in) {
		AMap<AString, ACell> t = target(ctx, in.get(TARGET));
		Query query = Query.of(in);
		AdapterState state = adapterState(ctx.getUserDID());
		return waits.await(Waits.timeout(in), wake -> adapterState().cursor().path(ACTIVE, t).watch((a, b) -> wake.run()), timedOut -> {
			engine.requireAuthority(ctx, resource(t), Abilities.NOTIFY_READ);
			NotificationStore store = new NotificationStore(state.get());
			AVector<ACell> items = wakes(store, ctx, query, t) ? RT.ensureVector(RT.getIn(page(store, ctx, query, t, null), ITEMS)) : Vectors.empty();
			if (items.isEmpty() && !timedOut) return null;
			ACell next = items.isEmpty() ? in.get(AFTER) : RT.getIn(items, items.count() - 1, ID);
			return next == null ? Maps.of(ITEMS, items) : Maps.of(ITEMS, items, NEXT, next);
		});
	}

	/** Whether anything from where {@code query} starts is readable and not quiet, however far beyond its limit. */
	private boolean wakes(NotificationStore store, RequestContext ctx, Query query, ACell t) {
		Index<Blob, ACell> rows = store.active(t);
		for (long i = NotificationStore.start(rows, query.after()); i < rows.count(); i++) {
			var entry = rows.entryAt(i);
			AMap<AString, ACell> event = store.event(entry.getKey());
			if (!CVMBool.TRUE.equals(event.get(QUIET)) && shown(ctx, event, entry.getValue(), query.unread())) return true;
		}
		return false;
	}

	/** Whether a poll shows {@code ctx} this active entry. */
	private boolean shown(RequestContext ctx, AMap<AString, ACell> event, ACell entry, boolean unread) {
		return !(unread && RT.getIn(entry, READ_AT) != null) && readable(ctx, source(event.get(SOURCE)));
	}

	/** A cursor may name only a visible entry. Revocations must not leak ids or counts. */
	private ACell page(NotificationStore store, RequestContext ctx, Query query, ACell t, ACell history) {
		Index<Blob, ACell> rows = history == null ? store.active(t) : store.history(history);
		long start = NotificationStore.start(rows, query.after());
		AVector<ACell> items = Vectors.empty();
		Blob last = null;
		for (long i = start; i < rows.count(); i++) {
			var entry = rows.entryAt(i);
			Blob id = entry.getKey();
			AMap<AString, ACell> event = store.event(id).dissoc(DATA);
			if (history == null && !shown(ctx, event, entry.getValue(), query.unread())) continue;
			if (items.count() == query.limit()) return Maps.of(ITEMS, items, NEXT, hex(last));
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

	@Override public void start() { waits.start(); }
	@Override public void stop() { waits.stop(); }
	@Override public void close() { stop(); }

	/** A deleted account goes with what it and its agents received and sent, and what was published for it alone. */
	@Override public void deleteUserState(AString did, AdapterState state) {
		if (state.get() == null) return;
		Predicate<ACell> theirs = t -> did.equals(Principals.userOf(RT.ensureString(RT.getIn(t, PRINCIPAL))));
		NotificationStore store = new NotificationStore(state.get());
		store.removeTargets(theirs);
		store.removeSources(theirs.or(source -> did.equals(RT.getIn(source, INSTANCE))));
		store.save(state);
	}

	/** A deleted agent goes with what it received. What it told its owner stays, and its keys are free for an agent of the same name. */
	@Override public void deleteAgentState(AString did, AdapterState state) {
		if (state.get() == null) return;
		Predicate<ACell> its = t -> did.equals(RT.getIn(t, PRINCIPAL));
		NotificationStore store = new NotificationStore(state.get());
		store.removeTargets(its);
		store.forgetSources(its);
		store.save(state);
	}
}
