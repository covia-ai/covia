package covia.venue.relay;

import java.util.Map;

import covia.venue.api.ApiErrors;

/**
 * A private venue's answer to a relayed request.
 *
 * @param status its HTTP status
 * @param headers its headers
 * @param body its body as text, empty for none
 */
public record RelayAnswer(int status, Map<String, String> headers, String body) {

	public RelayAnswer {
		if (status < 100 || status > 599) throw new IllegalArgumentException("Not an HTTP status: " + status);
		headers = Map.copyOf(headers);
		body = (body == null) ? "" : body;
	}

	/** An error answer with a reason, as the venue's own API gives one. */
	public static RelayAnswer error(int status, String reason) {
		return new RelayAnswer(status, Map.of("Content-Type", ApiErrors.PROBLEM_JSON), ApiErrors.body(status, reason));
	}

	/** A header by name, whatever its case, or null. */
	public String header(String name) { return RelayWire.header(headers, name); }

	/** Names the answer without what it carries. */
	@Override public String toString() { return "RelayAnswer[" + status + "]"; }
}
