package covia.venue;

import java.net.URI;

import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.util.Shutdown;
import covia.api.Fields;
import covia.adapter.HTTPAdapter;
import covia.grid.client.VenueHTTP;
import covia.venue.server.VenueServer;

public class TestServer {

	public static final int PORT;
	public static final String BASE_URL;

	public static final VenueServer SERVER;
	public static final Engine ENGINE;
	public static final VenueHTTP COVIA;

	static {
		SERVER=VenueServer.launch(Maps.of(
				Strings.create("port"),0, // ephemeral port
				Config.ENABLE_PRIVATE_JOBS, true,
				Config.USERS, Maps.of(Config.AUTO_CREATE, true),
				Config.FILE, Maps.of(Config.ROOTS, Maps.of(TestEngine.TEMP_ROOT, Maps.of("temp", true))),
				Fields.MCP,Maps.of(
					Strings.create("includePathPrefixes"),
					convex.core.data.Vectors.of(Strings.create("v/ops/"), Strings.create("v/test/ops/")),
					Strings.create("includeAdapters"),
					convex.core.data.Vectors.of(Strings.create("*"))
				),
				Fields.A2A,Maps.of(
					Strings.create("defaultChatOp"), Strings.create("v/test/ops/chat")
				),
				Config.WEBDAV,Maps.of(Config.ENABLED,true),
				// Shared server for the functional suite: the parallel tests hit it
				// rapidly as one (public) caller, so disable rate limiting here.
				// Rate-limit behaviour is covered by RateLimiterTest + VenueHTTPRateLimitIT.
				Config.RATE_LIMIT,Maps.of(Config.ENABLED,false),
				// Closed only at JVM exit, when nothing in flight is waited on.
				Config.SHUTDOWN,Maps.of(Config.GRACE_MS,0),
				Config.AUTH,Maps.of(
					Config.PUBLIC,Maps.of(
						Config.ENABLED,true,
						// Functional tests exercise operations as the public caller,
						// so run public access unrestricted here. The secure read-only
						// default and authenticated access are covered explicitly by
						// PublicScopeTest.
						Config.CAPS,Strings.create("unrestricted"))
				)), TestTemp.etch("test-server"));
		PORT=SERVER.port();
		BASE_URL="http://localhost:"+PORT;
		ENGINE=SERVER.getEngine();

		// Allow localhost for HTTP adapter tests (SSRF protection blocks it by default)
		((HTTPAdapter) ENGINE.getAdapter("http")).addAllowedHost("localhost");

		COVIA = VenueHTTP.create(URI.create(BASE_URL));
		// Tests should not be waiting 30s on background polls. Anything
		// taking longer than this either has a bug or needs an explicit
		// invokeAndWait(opID, input, timeoutMs) override.
		COVIA.setTimeout(5000);

		// Close the shared server on JVM exit in Convex's shutdown sequence, as
		// MainVenue does, so it saves before Convex closes its store
		// (TestEngine says why that order matters).
		Shutdown.addHook(Shutdown.SERVICE, () -> {
			try { SERVER.close(); } catch (Exception ignored) {}
		});
	}
}
