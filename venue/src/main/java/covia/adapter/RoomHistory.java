package covia.adapter;

import static covia.api.Fields.*;

import java.util.ArrayList;
import java.util.Comparator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.lattice.cursor.Cursors;
import convex.social.Room;
import covia.exception.InvalidInputException;
import covia.venue.RequestContext;

/** Fixed pages over the last local admissions. Each commit adds exactly one post.
 * The count locates a retained snapshot, never a position in post ID order. */
record RoomHistory(AString id, Room current, AMap<AString, ACell> local) {
	static final int RETAIN = 256;
	static final String BAD_OBSERVATION = "Invalid observation for this reader and room";
	static final String UNFINISHED = "Drain the remaining wait pages before using this observation for history";

	/** Keep shared immutable Social values, never a copy per reader or per read. */
	static AVector<ACell> retaining(AMap<AString, ACell> local, ACell previous) {
		AVector<ACell> prior = RT.ensureVector(local.get(HISTORY));
		return (prior.count() == RETAIN ? prior.slice(1) : prior).conj(previous);
	}

	private Room snapshot(long count) {
		if (count == current.count()) return current;
		AVector<ACell> prior = RT.ensureVector(local.get(HISTORY));
		long at = prior.count() - (current.count() - count);
		if (at < 0 || at >= prior.count()) return null;
		return current.rebind(Cursors.immutable(RT.ensureHashMap(prior.get(at))));
	}

	static AString hex(Blob key) {
		return Strings.create(key.toHexString());
	}

	static AMap<AString, ACell> post(Room.Post p, ACell route) {
		AMap<AString, ACell> result = Maps.of(ID, hex(p.id()), FROM, p.actor(), SIGNER, convex.auth.did.DID.forKey(p.signer()),
			TS, p.timestamp(), TEXT, p.text());
		if (p.replyTo() != null) result = result.assoc(REPLY_TO, hex(p.replyTo()));
		if (route != null) result = result.assoc(VIA, RT.getIn(route, TOKEN)).assoc(FINGERPRINT, RT.getIn(route, FINGERPRINT));
		return result;
	}

	AMap<AString, ACell> post(Room.Post p) {
		return post(p, RT.getIn(local, ROUTE, p.id()));
	}

	Index<Blob, ACell> posts() {
		Index<Blob, ACell> result = Index.none();
		for (var e : current.events().entrySet()) {
			Room.Post text = current.get(e.getKey());
			if (text != null) result = result.assoc(e.getKey(), post(text));
		}
		return result;
	}

	/** An observation confers no authority. Bind it to the room and route to reject
	 * accidental reuse. A partial comparison carries both bounds and the next offset. */
	private record Position(long from, long to, int offset) {
		Position(long count) { this(count, count, 0); }

		AString token(RequestContext ctx, AString room) {
			var stamp = Vectors.of(room, ctx.getAuthorityDID(), ctx.getTokens(), ctx.getCallable(), from, to, offset).getHash();
			return Strings.create(from + "." + to + "." + offset + "." + stamp.toHexString());
		}

		static Position parse(RequestContext ctx, AString room, AString token) {
			String[] parts = token.toString().split("\\.", 4);
			if (parts.length == 4) {
				try {
					var p = new Position(Long.parseLong(parts[0]), Long.parseLong(parts[1]), Integer.parseInt(parts[2]));
					if (p.from >= 0 && p.from <= p.to && p.offset >= 0
							&& (p.from == p.to ? p.offset == 0 : p.offset < p.to - p.from)
							&& p.token(ctx, room).equals(token)) return p;
				} catch (NumberFormatException ignored) {
					// Same refusal for all malformed observations.
				}
			}
			throw new InvalidInputException(BAD_OBSERVATION);
		}
	}

	AMap<AString, ACell> read(RequestContext ctx, AString token, Blob before, int limit) {
		Position position = token == null ? new Position(current.count()) : Position.parse(ctx, id, token);
		if (position.from != position.to) throw new InvalidInputException(UNFINISHED);
		Room fixed = snapshot(position.from);
		if (fixed == null) return gap(token);
		var newest = fixed.history(before, limit + 1);
		AVector<ACell> posts = Vectors.empty();
		for (int i = Math.min(limit, newest.size()) - 1; i >= 0; i--) posts = posts.conj(post(newest.get(i)));
		return page(posts, position.token(ctx, id), newest.size() > limit);
	}

	/** Null means keep waiting. No mutable read pointer to advance on a lost response. */
	ACell changes(RequestContext ctx, AString token, int limit, boolean timedOut) {
		Position p = Position.parse(ctx, id, token);
		long end = p.from == p.to ? current.count() : p.to;
		Room from = snapshot(p.from);
		Room to = snapshot(end);
		if (from == null || to == null) return gap(token);
		if (p.from == end) return timedOut ? page(Vectors.empty(), token, false) : null;

		var added = new ArrayList<Room.Post>();
		to.visitNewPosts(from, added::add);
		added.sort(Comparator.comparing(Room.Post::id));
		int next = Math.min(added.size(), p.offset + limit);
		AVector<ACell> posts = Vectors.empty();
		for (int i = p.offset; i < next; i++) posts = posts.conj(post(added.get(i)));
		boolean more = next < added.size();
		var resume = more ? new Position(p.from, end, next) : new Position(end);
		return page(posts, resume.token(ctx, id), more);
	}

	private AMap<AString, ACell> page(AVector<ACell> posts, AString token, boolean more) {
		return Maps.of(ROOM, id, POSTS, posts, OBSERVATION, token, MORE, more);
	}

	private AMap<AString, ACell> gap(AString token) {
		return page(Vectors.empty(), token, false).assoc(GAP, convex.core.data.prim.CVMBool.TRUE);
	}
}
