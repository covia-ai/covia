package covia.adapter.notify;

import static covia.api.Fields.*;

import java.util.List;
import java.util.function.Predicate;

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
import convex.core.util.Utils;
import covia.exception.ConflictException;
import covia.venue.AdapterState;

/**
 * One snapshot or transaction draft of :adapters/notify. Only active entries
 * carry delivery state. The original recipients cannot reconstruct that state.
 */
final class NotificationStore {
	static final AString EVENTS = Strings.intern("events");
	static final AString RECIPIENTS = Strings.intern("recipients");
	static final AString ACTIVE = Strings.intern("active");
	static final AString SUBSCRIPTIONS = Strings.intern("subscriptions");
	static final AString TYPES = Strings.intern("types");
	static final AString READ_AT = Strings.intern("readAt");
	static final AString NEXT = Strings.intern("next");
	static final AString TARGET = Strings.intern("target");
	static final AString DELIVERY = Strings.intern("delivery");
	static final AString WITHDRAWN_AT = Strings.intern("withdrawnAt");
	private static final AString LAST = Strings.intern("lastId");
	private static final AString EVENT = Strings.intern("event");
	private static final AString BY_SOURCE = Strings.intern("bySource");
	private static final AString BY_KEY = Strings.intern("byKey");
	static final String KEY_CONFLICT = "The source already published different content with this key. Set replace to publish this in its place";

	static final AMap<AString, ACell> EMPTY = Maps.of(EVENTS, Index.none());
	private AMap<AString, ACell> root;

	NotificationStore(ACell snapshot) {
		root = snapshot == null ? EMPTY : RT.ensureMap(snapshot);
	}

	void save(AdapterState draft) {
		draft.set(root);
	}

	static AMap<ACell, ACell> map(ACell value) {
		return value == null ? Maps.empty() : RT.ensureMap(value);
	}

	@SuppressWarnings("unchecked")
	private static Index<Blob, ACell> index(ACell value) {
		return value == null ? Index.none() : (Index<Blob, ACell>) value;
	}

	private void put(AString table, ACell key, AMap<?, ?> value) {
		AMap<ACell, ACell> entries = map(root.get(table));
		root = root.assoc(table, value.isEmpty() ? entries.dissoc(key) : entries.assoc(key, value));
	}

	private Index<Blob, ACell> events() { return index(root.get(EVENTS)); }

	Index<Blob, ACell> active(ACell target) {
		return index(RT.getIn(root, ACTIVE, target));
	}

	Index<Blob, ACell> history(ACell source) {
		return index(RT.getIn(root, BY_SOURCE, source));
	}

	AMap<ACell, ACell> subscriptions() { return map(root.get(SUBSCRIPTIONS)); }

	void subscribe(ACell source, ACell target, ACell options) {
		AMap<ACell, ACell> subs = map(subscriptions().get(source));
		put(SUBSCRIPTIONS, source, options == null ? subs.dissoc(target) : subs.assoc(target, options));
	}

	/** Even after pruning the newest event, an exclusive cursor never misses an insert. */
	static Blob nextId(Blob last, long now) {
		long millis = last == null ? -1 : created(last);
		byte[] bytes = new byte[16];
		Utils.writeLong(bytes, 0, Math.max(millis, now));
		if (now <= millis) Utils.writeLong(bytes, 8, last.slice(8, 16).longValue() + 1);
		return Blob.wrap(bytes);
	}

	private static long created(Blob id) { return id.slice(0, 8).longValue(); }

	static AString hex(Blob id) { return Strings.create(id.toHexString()); }

	/** The targets subscribed to events of {@code type} from {@code source} that are {@code eligible} for this one. */
	AVector<ACell> followers(ACell source, ACell type, Predicate<ACell> eligible) {
		AVector<ACell> out = Vectors.empty();
		for (var sub : map(subscriptions().get(source)).entrySet()) {
			AVector<ACell> types = RT.ensureVector(RT.getIn(sub.getValue(), TYPES));
			if ((types == null || types.contains(type)) && eligible.test(sub.getKey())) out = out.conj(sub.getKey());
		}
		return out;
	}

	/** @param replace whether different content under the event's key takes the place of what the source published there */
	Blob publish(AMap<AString, ACell> event, AVector<ACell> targets, boolean replace, long now) {
		ACell source = event.get(SOURCE);
		ACell key = event.get(KEY);
		if (key != null && RT.getIn(root, BY_KEY, source, key) instanceof Blob previous) {
			if (event.equals(RT.getIn(events().get(previous), EVENT))) return previous;
			if (!replace) throw new ConflictException(KEY_CONFLICT);
			withdraw(source, key, now);
		}
		AMap<ACell, ACell> keys = map(RT.getIn(root, BY_KEY, source));

		AMap<ACell, ACell> recipients = Maps.empty();
		for (ACell target : targets) recipients = recipients.assoc(target, CVMBool.TRUE);
		Blob id = nextId((Blob) root.get(LAST), now);
		ACell record = Maps.of(EVENT, event, RECIPIENTS, recipients);
		root = root.assoc(LAST, id).assoc(EVENTS, events().assoc(id, record));
		put(BY_SOURCE, source, history(source).assoc(id, CVMBool.TRUE));
		if (key != null) put(BY_KEY, source, keys.assoc(key, id));
		for (ACell target : recipients.keySet()) put(ACTIVE, target, active(target).assoc(id, Maps.empty()));
		return id;
	}

	/**
	 * Takes back what {@code source} published under {@code key}: nobody has it
	 * outstanding any more, history says when it was withdrawn, and the key is
	 * free for the next time the same thing happens.
	 *
	 * @return the withdrawn notification's id, or null when the key names none
	 */
	Blob withdraw(ACell source, ACell key, long now) {
		if (!(RT.getIn(root, BY_KEY, source, key) instanceof Blob id)) return null;
		put(BY_KEY, source, map(RT.getIn(root, BY_KEY, source)).dissoc(key));
		AMap<AString, ACell> record = RT.ensureMap(events().get(id));
		if (record == null) return null;
		for (ACell target : sentTo(id).keySet()) put(ACTIVE, target, active(target).dissoc(id));
		root = root.assoc(EVENTS, events().assoc(id, record.assoc(WITHDRAWN_AT, CVMLong.create(now))));
		return id;
	}

	/** How many notifications from {@code source} are unread at {@code target}. */
	long unread(ACell target, ACell source) {
		Index<Blob, ACell> entries = active(target);
		long unread = 0;
		for (long i = 0; i < entries.count(); i++) {
			var entry = entries.entryAt(i);
			if (RT.getIn(entry.getValue(), READ_AT) == null
				&& source.equals(RT.getIn(events().get(entry.getKey()), EVENT, SOURCE))) unread++;
		}
		return unread;
	}

	AMap<AString, ACell> event(Blob id) {
		AMap<AString, ACell> record = RT.ensureMap(events().get(id));
		if (record == null) return null;
		AMap<AString, ACell> event = RT.ensureMap(record.get(EVENT));
		event = event.assoc(ID, hex(id)).assoc(CREATED, CVMLong.create(created(id)));
		ACell withdrawn = record.get(WITHDRAWN_AT);
		return withdrawn == null ? event : event.assoc(WITHDRAWN_AT, withdrawn);
	}

	/** Token references stay private even in the publisher's history. */
	static AMap<AString, ACell> publicTarget(ACell target) {
		AMap<AString, ACell> t = RT.ensureMap(target);
		return t.get(TOKEN) == null ? t : t.assoc(TOKEN, RT.getIn(t, TOKEN, NAME));
	}

	AMap<ACell, ACell> sentTo(Blob id) { return map(RT.getIn(events().get(id), RECIPIENTS)); }

	AVector<ACell> recipients(Blob id) {
		AVector<ACell> out = Vectors.empty();
		for (ACell t : sentTo(id).keySet()) out = out.conj(publicTarget(t));
		return out;
	}

	void change(ACell target, Blob id, boolean archive, CVMLong time) {
		Index<Blob, ACell> entries = active(target);
		ACell delivery = entries.get(id);
		if (delivery == null) return;
		if (archive) put(ACTIVE, target, entries.dissoc(id));
		else if (RT.getIn(delivery, READ_AT) == null) {
			put(ACTIVE, target, entries.assoc(id, Maps.of(READ_AT, time)));
		}
	}

	static long start(Index<Blob, ACell> entries, Blob after) {
		if (after == null) return 0;
		return entries.seek(after) + (entries.containsKey(after) ? 1 : 0);
	}

	/** Bound work by entries examined, including protected events. */
	AMap<AString, ACell> prune(long before, Blob after, int limit, Predicate<ACell> dead) {
		Index<Blob, ACell> snapshot = events();
		long pos = start(snapshot, after);
		long end = Math.min(pos + limit, snapshot.count());
		long removed = 0;
		Blob last = null;
		while (pos < end) {
			var entry = snapshot.entryAt(pos++);
			Blob id = entry.getKey();
			if (created(id) >= before) return Maps.of(REMOVED, removed);
			last = id;
			boolean open = false;
			for (ACell t : map(RT.getIn(entry.getValue(), RECIPIENTS)).keySet()) {
				if (!active(t).containsKey(id)) continue;
				if (dead.test(t)) removeTargets(t::equals);
				else open = true;
			}
			if (open) continue;
			remove(id);
			removed++;
		}
		AMap<AString, ACell> result = Maps.of(REMOVED, removed);
		return pos < snapshot.count() && last != null ? result.assoc(NEXT, hex(last)) : result;
	}

	/** Removes an event and what finds it by source and key. A withdrawn event's key may name a later one, which keeps it. */
	private void remove(Blob id) {
		ACell event = RT.getIn(events().get(id), EVENT);
		ACell source = RT.getIn(event, SOURCE);
		ACell key = RT.getIn(event, KEY);
		put(BY_SOURCE, source, history(source).dissoc(id));
		if (key != null && RT.getIn(root, BY_KEY, source, key) instanceof Blob held && held.equals(id)) {
			put(BY_KEY, source, map(RT.getIn(root, BY_KEY, source)).dissoc(key));
		}
		root = root.assoc(EVENTS, events().dissoc(id));
	}

	/** Forgets the keys and subscribers of matching sources, whose names something new may take. What they sent stays. */
	void forgetSources(Predicate<ACell> matches) {
		for (AString table : List.of(BY_KEY, SUBSCRIPTIONS)) {
			for (ACell source : map(root.get(table)).keySet()) {
				if (matches.test(source)) put(table, source, Maps.empty());
			}
		}
	}

	/** Removes matching sources with everything they sent. */
	void removeSources(Predicate<ACell> matches) {
		forgetSources(matches);
		for (ACell source : map(root.get(BY_SOURCE)).keySet()) {
			if (!matches.test(source)) continue;
			Index<Blob, ACell> sent = history(source);
			for (long i = 0; i < sent.count(); i++) {
				Blob id = sent.entryAt(i).getKey();
				for (ACell target : sentTo(id).keySet()) put(ACTIVE, target, active(target).dissoc(id));
				remove(id);
			}
		}
	}

	void removeTargets(Predicate<ACell> matches) {
		for (ACell t : map(root.get(ACTIVE)).keySet()) {
			if (matches.test(t)) put(ACTIVE, t, Maps.empty());
		}
		for (var source : subscriptions().entrySet()) {
			for (ACell t : map(source.getValue()).keySet()) {
				if (matches.test(t)) subscribe(source.getKey(), t, null);
			}
		}
	}
}
