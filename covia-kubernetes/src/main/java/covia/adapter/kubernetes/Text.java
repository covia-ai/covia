package covia.adapter.kubernetes;

import java.util.List;

/** Small text helpers for forgiving input and readable messages. */
final class Text {
	private Text() {}

	/** Levenshtein edit distance between two strings. */
	static int distance(String a, String b) {
		int[] prev = new int[b.length() + 1];
		int[] cur = new int[b.length() + 1];
		for (int j = 0; j <= b.length(); j++) prev[j] = j;
		for (int i = 1; i <= a.length(); i++) {
			cur[0] = i;
			for (int j = 1; j <= b.length(); j++) {
				int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
				cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
			}
			int[] t = prev;
			prev = cur;
			cur = t;
		}
		return prev[b.length()];
	}

	/** {@code "Deployment \"web\" in namespace \"shop\""}, or without the namespace when null. */
	static String object(String kind, String name, String namespace) {
		StringBuilder sb = new StringBuilder(kind).append(" \"").append(name).append('"');
		if (namespace != null) sb.append(" in namespace \"").append(namespace).append('"');
		return sb.toString();
	}

	/** A length of time as kubectl shows an age, to its largest whole unit: {@code 45s}, {@code 25m}, {@code 3h}, {@code 5d}. */
	static String age(long seconds) {
		if (seconds < 120) return seconds + "s";
		long minutes = seconds / 60;
		if (minutes < 120) return minutes + "m";
		long hours = minutes / 60;
		if (hours < 48) return hours + "h";
		return hours / 24 + "d";
	}

	/** Seconds as a caller would write them, exactly: {@code 1h}, {@code 5m}, {@code 90s}. */
	static String duration(long seconds) {
		if (seconds > 0 && seconds % 3600 == 0) return seconds / 3600 + "h";
		if (seconds > 0 && seconds % 60 == 0) return seconds / 60 + "m";
		return seconds + "s";
	}

	/** {@code a, b and c}. */
	static String series(List<String> items) {
		int last = items.size() - 1;
		return last < 1 ? String.join("", items) : String.join(", ", items.subList(0, last)) + " and " + items.get(last);
	}

	/** The root cause's message, or its type when it has none. */
	static String rootMessage(Throwable error) {
		Throwable current = error;
		while (current.getCause() != null && current.getCause() != current) current = current.getCause();
		String message = current.getMessage();
		return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
	}
}
