package covia.adapter;

import static covia.adapter.RoomHistory.hex;
import static convex.auth.ucan.Capability.CRUD_READ;
import static covia.api.Abilities.ADMIN_SOCIAL_ROOM;
import static covia.api.Abilities.SOCIAL_PUBLIC_ROOM_POST;
import static covia.api.Abilities.SOCIAL_PUBLIC_ROOM_READ;
import static covia.api.Abilities.SOCIAL_ROOM_CREATE;
import static covia.api.Abilities.SOCIAL_ROOM_POST;
import static covia.api.Fields.*;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

import convex.auth.did.DIDKeyAuthorizer;
import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.p2p.SocialDirectory;
import convex.social.PublicRooms;
import convex.social.Room;
import convex.social.RoomLattice;
import convex.social.RoomManager;
import convex.social.Rooms;
import convex.social.SignedSocialEvent;
import convex.social.Social;
import convex.social.SocialEvent;
import covia.adapter.callable.CallableAdapter;
import covia.adapter.notify.NotificationAdapter;
import covia.adapter.notify.NotificationSource;
import covia.adapter.token.AccessToken;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.grid.Principals;
import covia.lattice.Covia;
import covia.venue.AdapterState;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.VenueState;
import covia.venue.migration.MigrationStep;

/** Local signed conversations and separately authorised public Social.
 * See docs/adapters/SOCIAL.md. */
public final class SocialAdapter extends AAdapter implements AutoCloseable, NotificationSource {
	public static final String NAME = "social";
	public static final String VIEW_PATH = "x/social/room";
	public static final String PUBLIC_ROOM_PATH = "x/social/public/room";
	private static final AString ROOT = Strings.intern(VIEW_PATH);
	private static final AString READ = Strings.intern("read");
	private static final AString POST = Strings.intern("post");
	static final AString LEGACY = Strings.intern("legacy");
	private static final int ID_LENGTH = SignedSocialEvent.ID_BYTES * 2;
	private static final String NO_PRINCIPAL = "Room operations require a principal";
	private static final String NOT_FOUND = "No room with ID %s";
	private static final String NOT_OWNER = "Only the owner of room %s moderates it";
	private static final String CHANGED = "Room ownership or public rights changed during this request";
	private static final String UNKNOWN = "Unknown social operation: ";
	private static final String INVALID_ID = "%s must be a 48-digit lowercase hexadecimal event ID ending in 0000";
	private static final String UNKNOWN_STATE = "Unrecognised version 0 social room state";
	private static final String NOT_SIGNER = "The venue key cannot sign room posts for this author";
	private static final String DIRECT_USER = "Public Social requires a direct hosted user of this venue";
	private static final String DIRECT_AGENT = "Public Social requires a live agent acting as itself for a hosted user";
	private static final String DIRECTORY_AUTH = "Public directory lookup requires an authenticated principal";
	private static final String BAD_PEER = "peer must be a node's canonical did:key";
	private static final String NO_LISTING = "No public directory available for %s";
	private static final int MAX_FOLLOWS = 16;
	private static final int MAX_DID_BYTES = 256;
	private static final String EXACT_GRANT = "The agent needs an explicit %s grant on %s";
	private static final String FEED_REPLY = "A feed reply requires both a valid event ID and the original author's DID";
	private static final String FEED_TEXT = "A public feed post requires nonblank text of at most " + SocialEvent.MAX_TEXT_BYTES + " UTF-8 bytes";
	private static final String INVALID_STRING = "%s must be a nonblank string of at most %d UTF-8 bytes";
	private static final String INVALID_DESCRIPTION = "description must be a string of at most 4000 UTF-8 bytes";
	private static final String INVALID_NUMBER = "%s must be an integer from %d to %d";
	private static final String INVALID_PUBLIC = "public must be an array of distinct read or post rights";
	private static final String BAD_REPLY = "replyTo must identify an existing post in this room";
	private static final String REUSED = "requestId was already used for a different post";
	private static final String REJECTED = "Social could not admit this actor or post";
	private static final String STOPPED = "Social adapter is stopped";
	/** The notification that a room has a new post. */
	public static final AString ROOM_POST = Strings.intern("room.post");
	private static final String NEW_POST = "New post in %s";
	/** How many posts in a row by agents and tools may end a follower's wait. Later ones are quiet until a person posts. */
	static final int AUTOMATED_WAKES = 6;
	/** A room's count of posts since a person last posted. Absent for none. */
	private static final AString AUTOMATED = Strings.intern("automated");

	@Override public String getName() { return NAME; }
	@Override public String getDescription() {
		return "Local collaboration rooms, public P2P directories and agent access to explicitly granted public rooms.";
	}

	/** Keep the complete old collection and its policy together. Never interpret
	 * a legacy signature, ID or retry key as a signed Social event. */
	static final class ArchiveLegacyRooms implements MigrationStep {
		@Override public ACell apply(ACell state) {
			if (!(state instanceof AMap<?, ?> map)) throw new IllegalStateException(UNKNOWN_STATE);
			if (map.isEmpty()) return state;
			if (map.count() != 2 || !(map.get(ROOMS) instanceof Index<?, ?>)
					|| !(map.get(ROOM) instanceof AMap<?, ?>)) throw new IllegalStateException(UNKNOWN_STATE);
			return Maps.of(LEGACY, state);
		}

		/** Erasure uses the old local policy only. Archived managers remain opaque. */
		static void deleteOwner(AString did, AdapterState state) {
			AMap<AString, ACell> archive = RT.ensureMap(RT.getIn(state.get(), LEGACY));
			if (archive == null) return;
			AMap<AString, ACell> local = RT.ensureMap(archive.get(ROOM));
			Index<Blob, ACell> managers = RT.ensureIndex(archive.get(ROOMS));
			for (var entry : local.entrySet()) {
				if (!did.equals(RT.getIn(entry.getValue(), PRINCIPAL))) continue;
				local = local.dissoc(entry.getKey());
				managers = managers.dissoc(Blob.fromHex(entry.getKey().toString()));
			}
			Covia.entry(state.cursor(), LEGACY).set(archive.assoc(ROOM, local).assoc(ROOMS, managers));
		}
	}

	@Override public List<MigrationStep> stateSteps() { return List.of(new ArchiveLegacyRooms()); }

	/** Trusted desktop access to this venue's shared public node. Never expose
	 * the returned handle to an operation, remote client or sandbox. */
	public SocialPeer publicPeer(RequestContext ctx) {
		String denial = engine.inPersonDenial(ctx);
		if (denial != null) throw new AuthException(denial);
		AString did = ctx.getUserDID();
		if (ctx.isNarrowed() || ctx.getCaps() != null || ctx.getExecutionScope().agentId() != null
				|| ctx.getJob() != null || !hostedUser(engine, did)) throw new AuthException(DIRECT_USER);
		var p2p = publicNetwork();
		var node = p2p.node();
		if (node == null) throw new UnavailableException(P2PAdapter.NOT_JOINED);
		return new SocialPeer(this, adapterState(did), p2p, node, did);
	}

	static boolean hostedUser(Engine engine, AString did) {
		return did != null && !Principals.isAgentDID(did) && !engine.isPublicPrincipal(did)
			&& Social.isOwnerDID(did) && DIDKeyAuthorizer.CONVEX.safeAuthorises(did, engine.getAccountKey())
			&& !did.equals(convex.auth.did.DID.forKey(engine.getAccountKey()))
			&& engine.getVenueState().users().user(did) != null;
	}

	private P2PAdapter publicNetwork() {
		if (engine.getAdapter(NAME) != this) throw new UnavailableException(STOPPED);
		var p2p = engine.findAdapter(P2PAdapter.class);
		if (p2p == null) throw new UnavailableException(P2PAdapter.NOT_JOINED);
		return p2p;
	}

	private Agent publicAgent(RequestContext ctx) {
		if (ctx == null || ctx.isNarrowed() || ctx.getCaller() != null) throw new AuthException(DIRECT_AGENT);
		engine.requireStanding(ctx);
		var owner = ctx.getUserDID();
		var actor = ctx.getAuthorityDID();
		var agent = Engine.agentIdIn(owner, actor);
		if (agent == null || !agent.equals(ctx.getAgentId()) || !hostedUser(engine, owner) || !Social.isOwnerDID(actor)
				|| !DIDKeyAuthorizer.CONVEX.safeAuthorises(actor, engine.getAccountKey())) throw new AuthException(DIRECT_AGENT);
		Agent live = engine.getAgent(owner, agent);
		if (live == null) throw new AuthException(DIRECT_AGENT);
		return live;
	}

	/** Trusted embedding boundary. The caller must first authorise public
	 * publishing for this agent. Only its own feed can be edited here. */
	public Blob postPublicAsAgent(RequestContext ctx, String text, Blob replyTo, AString replyAuthor) {
		publicAgent(ctx);
		var actor = ctx.getAuthorityDID();
		if (text == null || text.isBlank() || Strings.create(text).count() > SocialEvent.MAX_TEXT_BYTES) {
			throw new InvalidInputException(FEED_TEXT);
		}
		if (replyTo == null ? replyAuthor != null : !SignedSocialEvent.validID(replyTo)
				|| replyAuthor == null || !Social.isOwnerDID(replyAuthor)) throw new InvalidInputException(FEED_REPLY);

		var p2p = publicNetwork();
		var node = p2p.node();
		Blob id;
		// Serialise temporary signer registration with other posts and node replacement.
		synchronized (p2p) {
			if (node == null || node != p2p.node()) throw new UnavailableException(P2PAdapter.NOT_JOINED);
			try {
				var feed = node.social(actor, engine.getKeyPair()).user(actor).feed();
				id = replyTo == null ? feed.post(text) : feed.reply(text, replyTo, replyAuthor);
			} catch (IllegalArgumentException e) {
				throw new InvalidInputException(REJECTED, e);
			} finally {
				node.releaseSocial(actor);
			}
		}
		p2p.syncSocial(node);
		return id;
	}

	@Override protected void installAssets() {
		installAsset("social/public/directory", "/adapters/social/public/directory.json");
		for (String op : List.of("create", "list", "post", "read", "wait", "update", "delete")) {
			installAsset("social/room/" + op, "/adapters/social/room/" + op + ".json");
		}
		for (String op : List.of("read", "post", "wait")) {
			installAsset("social/public/room/" + op, "/adapters/social/public/room/" + op + ".json");
		}
	}

	@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		try {
			String op = getSubOperation(meta);
			if ("public/directory".equals(op)) return CompletableFuture.completedFuture(directory(ctx, input));
			AdapterState state = state(ctx);
			if ("room/list".equals(op)) {
				return CompletableFuture.completedFuture(Maps.of(ROOMS, summaries(ctx, state).values()));
			}
			if ("room/create".equals(op)) return CompletableFuture.completedFuture(create(ctx, state, input));
			AString id = string(input, ROOM, ID_LENGTH, true);
			Blob key = eventID(id, ROOM);
			if (op.startsWith("public/room/")) return publicRoom(ctx, op, id, key, input);
			if ("room/wait".equals(op)) return await(ctx, state, id, input);
			ACell result = switch (op) {
				case "room/read" -> {
					var history = readable(ctx, state, id);
					yield history.read(ctx, string(input, OBSERVATION, 128, false), postID(input, BEFORE), limit(input))
						.assoc(SOURCE, source(id, history.local()));
				}
				case "room/post" -> post(ctx, state, id, input);
				case "room/update", "room/delete" -> moderate(ctx, state, id, input, op.equals("room/delete"));
				default -> throw new InvalidInputException(UNKNOWN + op);
			};
			return CompletableFuture.completedFuture(result);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/** Read the native public snapshot only. The operation never dials,
	 * pins, follows or grants authority over the people it finds. */
	private ACell directory(RequestContext ctx, ACell input) {
		if (ctx == null || ctx.isAnonymous() || engine.isPublicPrincipal(ctx.getUserDID())
				|| engine.isPublicPrincipal(ctx.getOrigin())) throw new AuthException(DIRECTORY_AUTH);
		engine.requireStanding(ctx);
		engine.requireVenueAuthority(ctx, P2PAdapter.RESOURCE, Abilities.P2P_READ);
		var did = string(input, PEER, MAX_DID_BYTES, true);
		var key = UCAN.fromDIDKey(did);
		if (key == null || !did.equals(UCAN.toDIDKey(key))) throw new InvalidInputException(BAD_PEER);
		var directory = publicNetwork().directory();
		if (directory == null) throw new UnavailableException(P2PAdapter.NOT_JOINED);
		var listing = directory.lookup(key);
		if (listing == null) throw new NotFoundException(NO_LISTING.formatted(did), did.toString());
		return directoryView(listing);
	}

	static ACell directoryView(SocialDirectory.Listing listing) {
		AVector<ACell> members = Vectors.empty();
		for (var member : listing.members()) {
			if (members.count() == SocialDirectory.MAX_MEMBERS) break;
			if (member.did().count() <= MAX_DID_BYTES) members = members.conj(directoryEntry(member));
		}
		var node = directoryEntry(listing.node());
		if (!node.containsKey(Fields.NAME) && listing.identity() != null) {
			var name = P2PAdapter.plain(listing.identity().name());
			if (name != null) node = node.assoc(Fields.NAME, name);
		}
		return Maps.of(NODE, node, MEMBERS, members,
			MORE, CVMBool.of(members.count() < listing.members().size()));
	}

	private static AMap<AString, ACell> directoryEntry(SocialDirectory.Entry entry) {
		AVector<AString> follows = Vectors.empty();
		for (AString did : entry.follows()) {
			if (follows.count() == MAX_FOLLOWS) break;
			if (did.count() <= MAX_DID_BYTES) follows = follows.conj(did);
		}
		AMap<AString, ACell> result = Maps.of(DID, entry.did(), FOLLOWS, follows,
			MORE, CVMBool.of(follows.count() < entry.follows().size()));
		var name = P2PAdapter.plain(entry.name());
		return name == null ? result : result.assoc(Fields.NAME, name);
	}

	/** The actual agent must name this particular room and action in its own
	 * configuration. A parent path, unrestricted controller or proof cannot opt it in. */
	private Agent requirePublicRoom(RequestContext ctx, AString id, AString ability) {
		var live = publicAgent(ctx);
		AString path = Strings.create(PUBLIC_ROOM_PATH + "/" + id);
		var caps = RT.ensureVector(RT.getIn(live.getConfig(), CAPS));
		if (caps == null || !caps.contains(Capability.create(path, ability))) {
			throw new AuthException(EXACT_GRANT.formatted(ability, path));
		}
		engine.requireAuthority(ctx, path, ability);
		return live;
	}

	private CompletableFuture<ACell> publicRoom(RequestContext ctx, String op, AString id, Blob key, ACell input) {
		boolean post = op.equals("public/room/post");
		var agent = requirePublicRoom(ctx, id, post ? SOCIAL_PUBLIC_ROOM_POST : SOCIAL_PUBLIC_ROOM_READ);
		var p2p = publicNetwork();
		var node = p2p.node();
		var history = p2p.publicHistory(node);
		var actor = ctx.getAuthorityDID();
		Room room = SocialPeer.joined(node, key);
		if (post) {
			var text = string(input, TEXT, Room.MAX_TEXT_BYTES, true);
			Blob reply = postID(input, REPLY_TO);
			var made = SocialPeer.post(room, actor, engine.getKeyPair(), text.toString(), reply);
			p2p.syncSocial(node);
			return CompletableFuture.completedFuture(RoomHistory.post(made, null));
		}
		boolean wait = op.equals("public/room/wait");
		var token = string(input, OBSERVATION, 128, wait);
		int limit = limit(input);
		if (!wait) {
			if (!op.equals("public/room/read")) throw new InvalidInputException(UNKNOWN + op);
			return CompletableFuture.completedFuture(history.read(actor, id, room.snapshot(), token, postID(input, BEFORE), limit));
		}
		return waits.await(Waits.timeout(input), wake -> {
			var stop = history.onStop(wake);
			var events = node.getCursor().path(Keywords.APP, PublicRooms.KEY, key).watch((a, b) -> wake.run());
			var rights = agent.cursor().path(Agent.KEY_CONFIG).watch((a, b) -> wake.run());
			return () -> { rights.close(); events.close(); stop.close(); };
		}, timedOut -> {
			requirePublicRoom(ctx, id, SOCIAL_PUBLIC_ROOM_READ);
			p2p.publicHistory(node);
			var latest = SocialPeer.joined(node, key).snapshot();
			return history.changes(actor, id, latest, token, limit, timedOut);
		});
	}

	private AdapterState state(RequestContext ctx) {
		if (ctx == null || ctx.isAnonymous()) throw new AuthException(NO_PRINCIPAL);
		engine.requireStanding(ctx);
		return adapterState(ctx.getUserDID()).withDefault(Maps.empty());
	}

	/** Changes rooms in one venue transaction, which what is told of the change joins. */
	private ACell transact(AdapterState state, BiFunction<VenueState, AdapterState, ACell> change) {
		return engine.getVenueState().transact(venue -> change.apply(venue, state.inVenue(venue).withDefault(Maps.empty())));
	}

	// Both the Social collection and private local policy belong to one atomic root.
	// Rebinding shares Convex's incremental text-post counters across fixed reads
	// and drafts. Only the request's generation-checked cursor supplies data.
	private final Rooms collection = new Rooms(Cursors.absent());

	private Rooms rooms(AdapterState state) {
		return collection.rebind(Covia.entry(state.cursor(), ROOMS));
	}

	private static AMap<AString, ACell> policies(AdapterState state) {
		return RT.ensureHashMap(RT.getIn(state.get(), ROOM));
	}

	private static AMap<AString, ACell> policy(AdapterState state, AString id) {
		AMap<AString, ACell> data = RT.ensureMap(policies(state).get(id));
		if (data == null) throw new NotFoundException(NOT_FOUND.formatted(id), id.toString());
		return data;
	}

	private static void save(AdapterState draft, AString id, AMap<AString, ACell> data) {
		AMap<AString, ACell> all = policies(draft);
		Covia.entry(draft.cursor(), ROOM).set(data == null ? all.dissoc(id) : all.assoc(id, data));
	}

	/** Never run capability gates inside a retryable transaction. Check that the
	 * exact policy they authorised still applies, preserving intervening posts. */
	private static AMap<AString, ACell> checked(AdapterState draft, AString id, AMap<AString, ACell> seen) {
		var now = policy(draft, id);
		if (!now.get(OWNER).equals(seen.get(OWNER)) || !now.get(PUBLIC).equals(seen.get(PUBLIC))) {
			throw new ConflictException(CHANGED);
		}
		return now;
	}

	private static AString resource(AString id, AMap<AString, ACell> data) {
		return Strings.create(data.get(PRINCIPAL) + "/" + VIEW_PATH + "/" + id);
	}

	private boolean admitted(RequestContext ctx, AMap<AString, ACell> data, AString path, AString ability) {
		AVector<ACell> rights = RT.ensureVector(data.get(PUBLIC));
		return rights.contains(ability.equals(CRUD_READ) ? READ : POST) && engine.admissionCovers(ctx, path, ability);
	}

	private void require(RequestContext ctx, AMap<AString, ACell> data, AString id, AString ability) {
		AString path = resource(id, data);
		if (admitted(ctx, data, path, ability)) engine.requireRules(ctx, path, ability, null);
		else engine.requireLocalAccess(ctx, path, ability);
	}

	private static AVector<ACell> rights(ACell input) {
		ACell value = RT.getIn(input, PUBLIC);
		if (value == null) return null;
		AVector<ACell> rights = RT.ensureVector(value);
		if (rights == null || rights.count() > 2) throw new InvalidInputException(INVALID_PUBLIC);
		for (ACell right : rights) {
			if (!READ.equals(right) && !POST.equals(right)) throw new InvalidInputException(INVALID_PUBLIC);
		}
		if (rights.count() == 2 && rights.get(0).equals(rights.get(1))) throw new InvalidInputException(INVALID_PUBLIC);
		return rights;
	}

	private void requireOpened(RequestContext ctx, AString path, AVector<ACell> rights) {
		if (rights == null) return;
		if (rights.contains(READ)) engine.requireAuthority(ctx, path, CRUD_READ);
		if (rights.contains(POST)) engine.requireAuthority(ctx, path, SOCIAL_ROOM_POST);
	}

	private ACell create(RequestContext ctx, AdapterState state, ACell input) {
		engine.requireAuthority(ctx, ROOT, SOCIAL_ROOM_CREATE);
		AString name = string(input, Fields.NAME, 256, true);
		AString description = string(input, DESCRIPTION, 4000, false);
		var rights = rights(input);
		requireOpened(ctx, ROOT, rights);
		var genesis = RoomLattice.createGenesis(engine.getKeyPair(), name.toString());
		AMap<AString, ACell> data = Maps.of(OWNER, ctx.getAuthorityDID(), PRINCIPAL, ctx.getUserDID(),
			CREATED, engine.currentTimestamp(), PUBLIC, rights == null ? Vectors.empty() : rights, HISTORY, Vectors.empty());
		return state.transact(draft -> {
			var manager = rooms(draft).join(genesis);
			if (description != null) manager.room().updateMetadata(m -> m.assoc(Keywords.DESCRIPTION, description));
			AString id = hex(manager.roomID());
			save(draft, id, data);
			return summary(id, manager.room(), data);
		});
	}

	private ACell moderate(RequestContext ctx, AdapterState state, AString id, ACell input, boolean delete) {
		var seen = policy(state, id);
		if (!ctx.getAuthorityDID().equals(seen.get(OWNER))) throw new AuthException(NOT_OWNER.formatted(id));
		AString path = resource(id, seen);
		engine.requireAuthority(ctx, path, ADMIN_SOCIAL_ROOM);
		var rights = rights(input);
		requireOpened(ctx, path, rights);
		AString name = string(input, Fields.NAME, 256, false);
		AString description = string(input, DESCRIPTION, 4000, false);
		return transact(state, (venue, draft) -> {
			var data = checked(draft, id, seen);
			if (delete) {
				rooms(draft).leave(Blob.fromHex(id.toString()));
				save(draft, id, null);
				var notifications = NotificationAdapter.runningFor(engine, this);
				if (notifications != null) notifications.forget(venue, this, sourcePath(id), RT.ensureString(data.get(PRINCIPAL)));
				return Maps.of(ROOM, id, DELETED, true);
			}
			Room room = rooms(draft).get(Blob.fromHex(id.toString())).room();
			if (name != null) room.updateMetadata(m -> m.assoc(Keywords.NAME, name));
			if (description != null) room.updateMetadata(m -> m.assoc(Keywords.DESCRIPTION, description));
			if (rights != null) {
				data = data.assoc(PUBLIC, rights);
				save(draft, id, data);
			}
			return summary(id, room, data);
		});
	}

	private ACell summary(AString id, Room room, AMap<AString, ACell> data) {
		return Maps.of(ROOM, id, Fields.NAME, room.name(), OWNER, data.get(OWNER), CREATED, data.get(CREATED),
			DESCRIPTION, room.metadata().get(Keywords.DESCRIPTION, Strings.EMPTY), PUBLIC, data.get(PUBLIC), COUNT, room.count())
			.assoc(SOURCE, source(id, data));
	}

	private static String sourcePath(AString id) { return ROOM + "/" + id; }

	/** What a reader subscribes to, to be told of this room's posts. It goes with the owning account. */
	private ACell source(AString id, AMap<AString, ACell> data) {
		return Maps.of(PRINCIPAL, principal(sourcePath(id)), NotificationAdapter.INSTANCE, data.get(PRINCIPAL));
	}

	/** Whoever may read a room may be told of its posts. */
	@Override public boolean mayReadNotifications(RequestContext reader, AMap<AString, ACell> source) {
		String path = AAdapter.path(engine, RT.ensureString(source.get(PRINCIPAL)));
		if (path == null || !path.startsWith(VIEW_PATH + "/")) return false;
		AString id = Strings.create(path.substring(VIEW_PATH.length() + 1));
		AMap<AString, ACell> data = RT.ensureMap(policies(adapterState()).get(id));
		if (data == null || !source(id, data).equals(source)) return false;
		AString room = resource(id, data);
		return admitted(reader, data, room, CRUD_READ) ? engine.ruleDenial(reader, room, CRUD_READ, null) == null
			: engine.authorityCovers(reader, room, CRUD_READ);
	}

	/** Tells the room's followers of a post, in the transaction that admits it. Its text stays in the room. */
	private void tell(VenueState venue, RequestContext ctx, AString id, Room room, AMap<AString, ACell> data, AMap<AString, ACell> post) {
		var notifications = NotificationAdapter.runningFor(engine, this);
		if (notifications == null) return;
		AMap<AString, ACell> about = Maps.of(ROOM, id, POST, post.get(ID));
		for (AString field : List.of(REPLY_TO, VIA, FINGERPRINT)) {
			if (post.containsKey(field)) about = about.assoc(field, post.get(field));
		}
		AMap<AString, ACell> fields = Maps.of(TYPE, ROOM_POST, KEY, post.get(ID), NotificationAdapter.ACTOR, post.get(FROM), DATA, about,
			Fields.NAME, NotificationAdapter.fitName(Strings.create(NEW_POST.formatted(room.name()))));
		if (automated(data) > AUTOMATED_WAKES) fields = fields.assoc(NotificationAdapter.QUIET, CVMBool.TRUE);
		var calledThrough = CallableAdapter.calledThrough(ctx);
		if (calledThrough != null) fields = fields.assoc(CALLED_THROUGH, calledThrough);
		notifications.tellFollowers(venue, this, sourcePath(id), RT.ensureString(data.get(PRINCIPAL)), fields, ctx);
	}

	private static long automated(AMap<AString, ACell> data) {
		return data.get(AUTOMATED) instanceof CVMLong n ? n.longValue() : 0;
	}

	private AMap<AString, ACell> summaries(RequestContext ctx, AdapterState state) {
		AdapterState fixed = state.rebind(state.cursor().snapshot());
		Rooms rooms = rooms(fixed);
		AMap<AString, ACell> shown = Maps.empty();
		for (var entry : policies(fixed).entrySet()) {
			AString id = entry.getKey();
			AMap<AString, ACell> data = RT.ensureMap(entry.getValue());
			try {
				require(ctx, data, id, CRUD_READ);
			} catch (AuthException denied) {
				continue;
			}
			shown = shown.assoc(id, summary(id, rooms.get(Blob.fromHex(id.toString())).room(), data));
		}
		return shown;
	}

	@Override public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		return Cursors.immutable(Maps.of(ROOM, summaries(ctx, state(ctx))));
	}

	private RoomHistory readable(RequestContext ctx, AdapterState state, AString id) {
		engine.requireStanding(ctx);
		AdapterState fixed = state.rebind(state.cursor().snapshot());
		var data = policy(fixed, id);
		require(ctx, data, id, CRUD_READ);
		return new RoomHistory(id, rooms(fixed).get(Blob.fromHex(id.toString())).room(), data);
	}

	/** Authorised in-process snapshot, keyed by binary post ID. No read position is allocated. */
	public Index<Blob, ACell> posts(RequestContext ctx, AString room) {
		if (engine.getAdapter(NAME) != this) throw new UnavailableException(STOPPED);
		eventID(room, ROOM);
		return readable(ctx, state(ctx), room).posts();
	}

	private ACell post(RequestContext ctx, AdapterState state, AString id, ACell input) {
		AString text = string(input, TEXT, Room.MAX_TEXT_BYTES, true);
		Blob reply = postID(input, REPLY_TO);
		AString request = string(input, REQUEST_ID, 128, false);
		var seen = policy(state, id);
		require(ctx, seen, id, SOCIAL_ROOM_POST);
		AString actor = ctx.getAuthorityDID();
		if (!DIDKeyAuthorizer.CONVEX.safeAuthorises(actor, engine.getAccountKey())) throw new AuthException(NOT_SIGNER);
		var tokens = ctx.getTokens();
		var route = tokens.isEmpty() ? null : AccessToken.mark(RT.ensureMap(tokens.get(tokens.count() - 1)));
		var key = request == null ? null : Vectors.of(actor, tokens, ctx.getCallable(), request).getHash();
		boolean inPerson = engine.actsDirectlyAs(ctx, actor);
		return transact(state, (venue, draft) -> {
			var data = checked(draft, id, seen);
			var manager = rooms(draft).get(Blob.fromHex(id.toString()));
			Room room = manager.room();
			if (key != null && RT.getIn(data, REQUEST, key) instanceof Blob previous) {
				Room.Post p = room.get(previous);
				if (!text.equals(p.text()) || !java.util.Objects.equals(reply, p.replyTo())) throw new ConflictException(REUSED);
				return RoomHistory.post(p, route);
			}
			if (reply != null && room.get(reply) == null) throw new InvalidInputException(BAD_REPLY);
			data = data.assoc(HISTORY, RoomHistory.retaining(data, room.value()));
			Blob post = sign(manager, actor, text, reply);
			if (key != null) data = data.assoc(REQUEST, RT.ensureHashMap(data.get(REQUEST)).assoc(key, post));
			if (route != null) data = data.assoc(ROUTE, RT.ensureHashMap(data.get(ROUTE)).assoc(post, route));
			data = inPerson ? data.dissoc(AUTOMATED) : data.assoc(AUTOMATED, CVMLong.create(automated(data) + 1));
			save(draft, id, data);
			var made = RoomHistory.post(room.get(post), route);
			tell(venue, ctx, id, room, data, made);
			return made;
		});
	}

	/** Exactly one request's delegation in the private draft. Never leave a
	 * standing grant for an agent, a visitor or a token's issuer. */
	private Blob sign(RoomManager manager, AString actor, AString text, Blob reply) {
		var key = engine.getKeyPair();
		try {
			boolean granted = manager.writers().contains(actor);
			if (!granted) manager.setWriter(actor, true);
			Blob id = manager.room().post(actor, key::signData, text.toString(), reply);
			if (!granted) manager.setWriter(actor, false);
			return id;
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(REJECTED, e);
		}
	}

	private final Waits waits = new Waits(STOPPED);

	int pendingWaits() { return waits.pending(); }

	private CompletableFuture<ACell> await(RequestContext ctx, AdapterState state, AString id, ACell input) {
		AString token = string(input, OBSERVATION, 128, true);
		int limit = limit(input);
		return waits.await(Waits.timeout(input), wake -> adapterState().cursor().path(ROOM, id).watch((a, b) -> wake.run()),
			timedOut -> readable(ctx, state, id).changes(ctx, token, limit, timedOut));
	}

	@Override public void start() { waits.start(); }
	@Override public void stop() { waits.stop(); }
	@Override public void close() { stop(); }

	@Override public void deleteUserState(AString did, AdapterState state) {
		ArchiveLegacyRooms.deleteOwner(did, state);
		for (var entry : policies(state).entrySet()) {
			if (did.equals(RT.getIn(entry.getValue(), PRINCIPAL))) {
				rooms(state).leave(Blob.fromHex(entry.getKey().toString()));
				save(state, entry.getKey(), null);
			}
		}
	}

	@Override public void deleteAgentState(AString agentDID, AdapterState state) {
		for (var entry : policies(state).entrySet()) {
			AMap<AString, ACell> data = RT.ensureMap(entry.getValue());
			if (agentDID.equals(data.get(OWNER))) save(state, entry.getKey(), data.assoc(OWNER, data.get(PRINCIPAL)));
		}
	}

	private static Blob eventID(AString id, AString field) {
		Blob key = id != null && id.count() == ID_LENGTH ? Blob.fromHex(id.toString()) : null;
		if (!SignedSocialEvent.validID(key) || !hex(key).equals(id)) {
			throw new InvalidInputException(INVALID_ID.formatted(field));
		}
		return key;
	}

	private static Blob postID(ACell input, AString field) {
		AString id = string(input, field, ID_LENGTH, false);
		return id == null ? null : eventID(id, field);
	}

	private static AString string(ACell input, AString field, int max, boolean required) {
		ACell value = RT.getIn(input, field);
		if (value == null && !required) return null;
		if (value instanceof AString s && s.count() <= max && (field.equals(DESCRIPTION) || !s.isBlank())) return s;
		throw new InvalidInputException(field.equals(DESCRIPTION) ? INVALID_DESCRIPTION : INVALID_STRING.formatted(field, max));
	}

	private static int limit(ACell input) { return (int) number(input, LIMIT, 20, 1, 200); }

	private static long number(ACell input, AString field, long fallback, long min, long max) {
		ACell value = RT.getIn(input, field);
		if (value == null) return fallback;
		if (value instanceof CVMLong n && n.longValue() >= min && n.longValue() <= max) return n.longValue();
		throw new InvalidInputException(INVALID_NUMBER.formatted(field, min, max));
	}
}
