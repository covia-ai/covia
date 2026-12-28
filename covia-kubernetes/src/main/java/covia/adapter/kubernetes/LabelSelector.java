package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.at;
import static covia.adapter.kubernetes.KubeObject.list;
import static covia.adapter.kubernetes.KubeObject.map;
import static covia.adapter.kubernetes.KubeObject.str;
import static covia.adapter.kubernetes.KubeObject.strings;

import java.util.ArrayList;
import java.util.List;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;

/** Label selectors: how a workload or a Service finds its pods. */
final class LabelSelector {
	private LabelSelector() {}

	/**
	 * The selector by which {@code object} finds its pods, as a list's
	 * {@code labelSelector} takes it: a plain map of labels on a Service or
	 * ReplicationController, {@code matchLabels} and {@code matchExpressions}
	 * on any other kind. Null when it has none.
	 */
	static String of(ResourceType type, ACell object) {
		if (type.group().isEmpty()) return text(map(object, "spec", "selector"));
		List<String> terms = terms(map(object, "spec", "selector", "matchLabels"));
		for (ACell e : list(object, "spec", "selector", "matchExpressions")) {
			String key = str(e, "key");
			String values = " (" + String.join(",", strings(e, "values")) + ")";
			String operator = str(e, "operator");
			switch (operator == null ? "" : operator) {
				case "In" -> terms.add(key + " in" + values);
				case "NotIn" -> terms.add(key + " notin" + values);
				case "Exists" -> terms.add(key);
				case "DoesNotExist" -> terms.add("!" + key);
				// Leaving out a term would select pods that are not its own
				default -> { return null; }
			}
		}
		return terms.isEmpty() ? null : String.join(",", terms);
	}

	/** A plain map of labels as {@code k=v,…}; null when it is empty. */
	static String text(AMap<AString, ACell> labels) {
		return labels.isEmpty() ? null : String.join(",", terms(labels));
	}

	private static List<String> terms(AMap<AString, ACell> labels) {
		List<String> terms = new ArrayList<>();
		for (long i = 0; i < labels.count(); i++) terms.add(labels.entryAt(i).getKey() + "=" + labels.entryAt(i).getValue());
		terms.sort(null);
		return terms;
	}

	/** Whether {@code labels} has every label of {@code selector}, a plain map. */
	static boolean matches(AMap<AString, ACell> selector, ACell labels) {
		for (long i = 0; i < selector.count(); i++) {
			var e = selector.entryAt(i);
			ACell label = at(labels, e.getKey().toString());
			if (label == null || !label.equals(e.getValue())) return false;
		}
		return true;
	}
}
