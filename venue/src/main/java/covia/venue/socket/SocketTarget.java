package covia.venue.socket;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Where a WebSocket connects and what its opening request says.
 *
 * @param uri a {@code ws} or {@code wss} address
 * @param headers request headers, such as {@code Authorization}
 * @param protocols the subprotocols offered, the preferred one first; empty for none
 */
public record SocketTarget(URI uri, Map<String, String> headers, List<String> protocols) {

	public SocketTarget {
		Objects.requireNonNull(uri, "uri");
		headers = Map.copyOf(headers);
		protocols = List.copyOf(protocols);
	}

	public SocketTarget(URI uri, Map<String, String> headers) {
		this(uri, headers, List.of());
	}

	/** Without the headers, which may hold a credential. */
	@Override
	public String toString() {
		return uri.getScheme() + "://" + uri.getRawAuthority() + uri.getRawPath();
	}
}
