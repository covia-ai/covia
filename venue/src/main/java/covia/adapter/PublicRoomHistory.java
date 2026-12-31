package covia.adapter;

import static covia.api.Fields.*;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeMap;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.lattice.Watch;
import convex.social.Room;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;

/** Observations belong to a single running node. A merge can add any number of
 * events in any position, so a count or newest post ID cannot identify a read. */
final class PublicRoomHistory {
	private record Position(AString actor, AString room, Room from, Room to, Blob after) {
		AString token() {
			return Strings.create(Vectors.of(actor, room, from.events().getHash(),
				to == null ? null : to.events().getHash(), after).getHash().toHexString());
		}
	}

	private final LinkedHashMap<AString, Position> positions = new LinkedHashMap<>(16, 0.75f, true);
	private final Set<Runnable> listeners = new HashSet<>();
	private boolean closed;

	synchronized Watch onStop(Runnable wake) {
		if (closed) throw new UnavailableException(P2PAdapter.NOT_JOINED);
		listeners.add(wake);
		return () -> { synchronized (this) { listeners.remove(wake); } };
	}

	synchronized void close() {
		closed = true;
		positions.clear();
		listeners.forEach(Runnable::run);
		listeners.clear();
	}

	private synchronized Position resolve(AString actor, AString room, AString token) {
		if (closed) throw new UnavailableException(P2PAdapter.NOT_JOINED);
		Position p = positions.get(token);
		if (p != null ? !actor.equals(p.actor) || !room.equals(p.room)
				: token.count() != 64 || Blob.fromHex(token.toString()) == null) {
			throw new InvalidInputException(RoomHistory.BAD_OBSERVATION);
		}
		return p;
	}

	private AString remember(Position p) {
		AString token = p.token();
		synchronized (this) {
			if (closed) throw new UnavailableException(P2PAdapter.NOT_JOINED);
			positions.put(token, p);
			if (positions.size() > RoomHistory.RETAIN) positions.pollFirstEntry();
		}
		return token;
	}

	ACell read(AString actor, AString room, Room current, AString token, Blob before, int limit) {
		if (token == null) {
			token = remember(new Position(actor, room, current, null, null));
		} else {
			Position p = resolve(actor, room, token);
			if (p == null) return gap(room, token);
			if (p.to != null) throw new InvalidInputException(RoomHistory.UNFINISHED);
			current = p.from;
		}
		var newest = current.history(before, limit + 1);
		AVector<ACell> posts = Vectors.empty();
		for (int i = Math.min(limit, newest.size()) - 1; i >= 0; i--) {
			posts = posts.conj(RoomHistory.post(newest.get(i), null));
		}
		return page(room, posts, token, newest.size() > limit);
	}

	/** A partial page pins both ends of the comparison. Bound scratch space
	 * even if the peer supplies a large backlog in one merge. */
	ACell changes(AString actor, AString room, Room current, AString token, int limit, boolean timedOut) {
		Position p = resolve(actor, room, token);
		if (p == null) return gap(room, token);
		Room end = p.to == null ? current : p.to;
		var added = new TreeMap<Blob, Room.Post>();
		end.visitNewPosts(p.from, post -> {
			if (p.after != null && post.id().compareTo(p.after) <= 0) return;
			added.put(post.id(), post);
			if (added.size() > limit + 1) added.pollLastEntry();
		});
		if (added.isEmpty()) return timedOut ? page(room, Vectors.empty(), token, false) : null;
		boolean more = added.size() > limit;
		if (more) added.pollLastEntry();
		AVector<ACell> posts = Vectors.empty();
		for (var post : added.values()) posts = posts.conj(RoomHistory.post(post, null));
		Position next = more ? new Position(actor, room, p.from, end, added.lastKey())
			: new Position(actor, room, end, null, null);
		return page(room, posts, remember(next), more);
	}

	private static AMap<AString, ACell> page(AString room, AVector<ACell> posts, AString token, boolean more) {
		return Maps.of(ROOM, room, POSTS, posts, OBSERVATION, token, MORE, more);
	}

	private static ACell gap(AString room, AString token) {
		return page(room, Vectors.empty(), token, false).assoc(GAP, CVMBool.TRUE);
	}
}
