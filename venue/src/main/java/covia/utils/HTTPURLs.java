package covia.utils;

import java.net.URI;
import java.util.Locale;

import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.util.URIUtil;

import covia.exception.InvalidInputException;

/** One representation of an outbound HTTP destination, for policy and transport. */
public final class HTTPURLs {

	public static final String INVALID_URL = "URL must be an absolute HTTP(S) URL with a valid host and port";
	public static final String AMBIGUOUS_PATH = "URL path has ambiguous separators, encoding or dot parameters";
	public static final String INVALID_SOCKET_URL = "A WebSocket URL must be an absolute wss URL with a valid host and port, "
		+ "without user information or a fragment; ws is only for this machine";
	public static final String ABOVE_ROOT = "URL path traverses above its root";
	private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

	private HTTPURLs() { }

	/**
	 * Normalise before any destination check, and send this same URI. Decode
	 * unreserved path characters before removing dot segments; retain reserved
	 * escapes, path parameters, repeated slashes, query and fragment verbatim.
	 * Ambiguous paths are refused rather than interpreted differently by a
	 * downstream HTTP implementation. Diagnostics never include URL credentials.
	 */
	public static URI normalize(String url) {
		try {
			return normalize(URI.create(url));
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new InvalidInputException(INVALID_URL);
		}
	}

	/**
	 * {@link #normalize(String)} for a WebSocket's address: {@code wss}, or
	 * {@code ws} to this machine, since a plain socket elsewhere would carry
	 * its credentials and messages in the clear.
	 */
	public static URI normalizeSocket(String url) {
		URI uri;
		try {
			uri = URI.create(url);
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new InvalidInputException(INVALID_SOCKET_URL);
		}
		boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
		if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getPort() > 65535
				|| !(secure || ("ws".equalsIgnoreCase(uri.getScheme()) && loopback(uri.getHost())))) {
			throw new InvalidInputException(INVALID_SOCKET_URL);
		}
		return URI.create((secure ? "wss" : "ws") + normalize(httpForm(uri.toString())).toString().substring(secure ? 5 : 4));
	}

	private static boolean loopback(String host) {
		return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
	}

	/**
	 * A WebSocket address as the HTTP request that opens it is addressed:
	 * {@code ws} is {@code http} and {@code wss} is {@code https}. Any other
	 * URL is unchanged.
	 */
	public static String httpForm(String url) {
		if (url.regionMatches(true, 0, "ws://", 0, 5)) return "http" + url.substring(2);
		if (url.regionMatches(true, 0, "wss://", 0, 6)) return "https" + url.substring(3);
		return url;
	}

	/**
	 * The origin of {@code uri} with {@code /} as its path, in one form however
	 * the address is written: the scheme and host in lower case, and no port
	 * where it is the scheme's own, which clients leave out of what they send.
	 */
	public static String origin(URI uri) {
		URI root = normalize(uri.getScheme() + "://" + uri.getRawAuthority() + "/");
		String user = root.getRawUserInfo();
		int port = root.getPort();
		boolean implied = port == -1 || port == (root.getScheme().equals("https") ? 443 : 80);
		return root.getScheme() + "://" + (user == null ? "" : user + "@") + root.getHost().toLowerCase(Locale.ROOT)
			+ (implied ? "" : ":" + port) + "/";
	}

	public static URI normalize(URI uri) {
		String scheme = uri.getScheme();
		if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
				|| uri.getHost() == null || uri.getPort() > 65535) {
			throw new InvalidInputException(INVALID_URL);
		}
		String path = uri.getRawPath();
		if (path == null || path.isEmpty()) path = "/";
		try {
			HttpURI parsed = HttpURI.from(uri);
			if (parsed.hasAmbiguousSeparator() || parsed.hasAmbiguousEncoding()
					|| parsed.hasAmbiguousParameter() || uri.getPath().indexOf('\\') >= 0
					|| path.toLowerCase(Locale.ROOT).contains("%3b")) {
				throw new InvalidInputException(AMBIGUOUS_PATH);
			}
			path = URIUtil.normalizePath(URIUtil.decodeSpecific(path, UNRESERVED));
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(AMBIGUOUS_PATH);
		}
		if (path == null) throw new InvalidInputException(ABOVE_ROOT);
		// Components are already escaped. URI's multi-argument constructor would
		// quote '%' again, changing both the request and the caveat it matches.
		return URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority() + path
			+ (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())
			+ (uri.getRawFragment() == null ? "" : "#" + uri.getRawFragment()));
	}
}
