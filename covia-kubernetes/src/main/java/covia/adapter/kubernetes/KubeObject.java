package covia.adapter.kubernetes;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * Reads an object as the cluster wrote it, or any part of one: a value by its
 * path from the cell given, and what objects of every kind have in common. A
 * value that is absent or of another type reads as null, false or empty.
 */
final class KubeObject {
	private KubeObject() {}

	static ACell at(ACell cell, String... path) {
		ACell v = cell;
		for (String p : path) {
			if (v == null) return null;
			v = RT.getIn(v, Strings.create(p));
		}
		return v;
	}

	/** Text that is not empty, else null. */
	static String str(ACell cell, String... path) {
		return at(cell, path) instanceof AString s && !s.isEmpty() ? s.toString() : null;
	}

	static long num(ACell cell, long absent, String... path) {
		return at(cell, path) instanceof CVMLong n ? n.longValue() : absent;
	}

	static boolean isTrue(ACell cell, String... path) {
		return at(cell, path) == CVMBool.TRUE;
	}

	static AVector<ACell> list(ACell cell, String... path) {
		AVector<ACell> v = RT.ensureVector(at(cell, path));
		return v == null ? Vectors.empty() : v;
	}

	static AMap<AString, ACell> map(ACell cell, String... path) {
		AMap<AString, ACell> m = RT.castMap(at(cell, path));
		return m == null ? Maps.empty() : m;
	}

	/** The text in a list, leaving out anything else. */
	static List<String> strings(ACell cell, String... path) {
		List<String> out = new ArrayList<>();
		for (ACell item : list(cell, path)) {
			String s = str(item);
			if (s != null) out.add(s);
		}
		return out;
	}

	/** Text as a list for a result. */
	static AVector<ACell> cells(Collection<String> values) {
		AVector<ACell> out = Vectors.empty();
		for (String v : values) out = out.conj(Strings.create(v));
		return out;
	}

	static String name(ACell object) {
		return str(object, "metadata", "name");
	}

	/** The object's namespace, or null for a cluster-wide one. */
	static String namespace(ACell object) {
		return str(object, "metadata", "namespace");
	}

	/** When the object was created, in milliseconds since the epoch. */
	static Long created(ACell object) {
		return millis(str(object, "metadata", "creationTimestamp"));
	}

	/** The condition of {@code type} in an object's {@code status.conditions}, matched without regard to case; null when it has none. */
	static ACell conditionOf(ACell object, String type) {
		for (ACell c : list(object, "status", "conditions")) {
			if (type.equalsIgnoreCase(str(c, "type"))) return c;
		}
		return null;
	}

	/** Whether the object has a condition of {@code type} that is True. */
	static boolean isSo(ACell object, String type) {
		return "True".equals(str(conditionOf(object, type), "status"));
	}

	/** The owner reference marked as the object's controller, or null. */
	static ACell controllerOf(ACell object) {
		for (ACell ref : list(object, "metadata", "ownerReferences")) {
			if (isTrue(ref, "controller")) return ref;
		}
		return null;
	}

	/** An RFC 3339 time as Kubernetes writes it, in milliseconds since the epoch; null when absent or unreadable. */
	static Long millis(String time) {
		if (time == null) return null;
		try {
			return Instant.parse(time).toEpochMilli();
		} catch (DateTimeParseException e) {
			return null;
		}
	}
}
