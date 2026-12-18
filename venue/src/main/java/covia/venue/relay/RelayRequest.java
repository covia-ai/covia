package covia.venue.relay;

import java.util.Map;
import java.util.Objects;

/**
 * A request a relay carries whole to a private venue.
 *
 * @param kind what it is for, which chooses the function that answers it: {@code "mcp"}, say
 * @param method its HTTP method
 * @param headers the headers to carry
 * @param body its body as text, empty for none
 */
public record RelayRequest(String kind, String method, Map<String, String> headers, String body) {

	public RelayRequest {
		Objects.requireNonNull(kind, "kind");
		Objects.requireNonNull(method, "method");
		headers = Map.copyOf(headers);
		body = (body == null) ? "" : body;
	}

	/** A header by name, whatever its case, or null. */
	public String header(String name) { return RelayWire.header(headers, name); }

	/** Names the request without what it carries, which may hold a credential. */
	@Override public String toString() { return "RelayRequest[" + method + " " + kind + "]"; }
}
