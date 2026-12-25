package covia.adapter.tailscale;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.utils.SettingPaths;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.utils.NearestNames;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestTemp;

/**
 * The Tailscale adapter against a stand-in tailscaled: a Unix domain socket
 * answering LocalAPI requests with JSON shaped as tailscaled's source defines
 * it (ipnstate.Status, apitype.WhoIsResponse), field names, trailing dots,
 * host prefixes and omitted fields included.
 */
public class TailscaleAdapterTest {

	private static final AString STATUS = Strings.create("v/ops/tailscale/status");
	private static final AString PEERS = Strings.create("v/ops/tailscale/peers");
	private static final AString WHOIS = Strings.create("v/ops/tailscale/whois");
	private static final long WAIT_MS = 10_000;

	private static Path dir;
	private static FakeTailscaled daemon;
	private static Engine engine;

	@BeforeAll
	static void start() throws IOException {
		dir = TestTemp.dir("tailscale");
		daemon = new FakeTailscaled(dir.resolve("tailscaled.sock"));
		engine = venue(daemon.socket);
	}

	/** A venue whose adapter looks for the daemon at {@code socket}. */
	private static Engine venue(Path socket) {
		Engine e = Engine.createTemp(Maps.of(Config.ADAPTERS,
			Maps.of("tailscale", Maps.of("socket", socket.toString()))));
		Engine.addDemoAssets(e);
		return e;
	}

	@AfterAll
	static void stop() {
		engine.close();
		daemon.close();
		TestTemp.delete(dir);
	}

	private static ACell run(Engine e, AString op, ACell input) throws Exception {
		return e.jobs().invokeInternal(op, input, e.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS);
	}

	private static Throwable failure(Engine e, AString op, ACell input) {
		ExecutionException failed = assertThrows(ExecutionException.class, () -> run(e, op, input));
		return failed.getCause();
	}

	private static AMap<AString, ACell> map(ACell v) {
		AMap<AString, ACell> m = RT.ensureMap(v);
		assertNotNull(m, "expected a map: " + v);
		return m;
	}

	private static ACell get(ACell m, String key) {
		return map(m).get(Strings.create(key));
	}

	@Test
	public void testStatus() throws Exception {
		ACell status = run(engine, STATUS, Maps.empty());
		assertEquals(Strings.create("Running"), get(status, "state"));
		assertEquals(Strings.create("1.90.6-t1234"), get(status, "version"));
		assertNull(get(status, "authURL"), "an empty AuthURL is no login waiting");
		assertEquals(Vectors.of("The nyc relay server is unreachable"), get(status, "health"));

		ACell self = get(status, "self");
		assertEquals(Strings.create("nSELF1CNTRL"), get(self, "id"));
		assertEquals(Strings.create("venue"), get(self, "name"));
		assertEquals(Strings.create("venue.tail1234.ts.net"), get(self, "dnsName"), "no trailing dot");
		assertEquals(Vectors.of("100.64.0.1", "fd7a:115c:a1e0::1"), get(self, "addresses"));
		assertEquals(Strings.create("linux"), get(self, "os"));
		assertEquals(CVMBool.TRUE, get(self, "online"));
		assertEquals(Strings.create("alice@example.com"), get(get(self, "user"), "login"));
		assertEquals(Strings.create("Alice"), get(get(self, "user"), "displayName"));

		ACell tailnet = get(status, "tailnet");
		assertEquals(Strings.create("alice@example.com"), get(tailnet, "name"));
		assertEquals(Strings.create("tail1234.ts.net"), get(tailnet, "magicDNSSuffix"));

		assertEquals(LocalApi.HOST, daemon.hosts.get("/localapi/v0/status?peers=false"),
			"tailscaled accepts only its own Host name on the socket");
	}

	@Test
	public void testPeers() throws Exception {
		AVector<ACell> peers = RT.ensureVector(get(run(engine, PEERS, Maps.empty()), "peers"));
		assertNotNull(peers);
		assertEquals(2, peers.count());

		ACell box = peers.get(0);
		assertEquals(Strings.create("box"), get(box, "name"), "ordered by name");
		assertEquals(Vectors.of("tag:server"), get(box, "tags"));
		assertNull(get(box, "user"), "a tagged device is not listed under a user");
		assertEquals(CVMBool.FALSE, get(box, "online"));

		ACell muse = peers.get(1);
		assertEquals(Strings.create("nMUSE2CNTRL"), get(muse, "id"));
		assertEquals(Strings.create("muse"), get(muse, "name"));
		assertEquals(Strings.create("muse.tail1234.ts.net"), get(muse, "dnsName"));
		assertEquals(Vectors.of("100.64.0.2", "fd7a:115c:a1e0::2"), get(muse, "addresses"));
		assertEquals(CVMBool.TRUE, get(muse, "online"));
		assertNull(get(muse, "tags"));
		assertEquals(Strings.create("alice@example.com"), get(get(muse, "user"), "login"));
	}

	@Test
	public void testWhois() throws Exception {
		ACell muse = run(engine, WHOIS, Maps.of(Fields.ADDRESS, "100.64.0.2"));
		assertEquals(Strings.create("nMUSE2CNTRL"), get(muse, "id"));
		assertEquals(Strings.create("muse"), get(muse, "name"));
		assertEquals(Strings.create("muse.tail1234.ts.net"), get(muse, "dnsName"));
		assertEquals(Vectors.of("100.64.0.2", "fd7a:115c:a1e0::2"), get(muse, "addresses"), "host prefixes become addresses");
		assertEquals(Strings.create("linux"), get(muse, "os"));
		assertEquals(CVMBool.TRUE, get(muse, "online"));
		assertEquals(Strings.create("alice@example.com"), get(get(muse, "user"), "login"));

		ACell box = run(engine, WHOIS, Maps.of(Fields.ADDRESS, "100.64.0.3:443"));
		assertEquals(Vectors.of("tag:server"), get(box, "tags"));
		assertNull(get(box, "user"), "tailscaled's tagged-devices profile is not a user");
		assertNull(get(box, "online"), "absent when the daemon does not say");
	}

	@Test
	public void testWhoisFailures() {
		Throwable none = failure(engine, WHOIS, Maps.of(Fields.ADDRESS, "100.64.0.9"));
		assertInstanceOf(NotFoundException.class, none);
		assertEquals(TailscaleAdapter.NO_DEVICE.formatted("100.64.0.9"), none.getMessage());

		assertInstanceOf(InvalidInputException.class, failure(engine, WHOIS, Maps.of(Fields.ADDRESS, "bogus")));

		Throwable missing = failure(engine, WHOIS, Maps.empty());
		assertInstanceOf(InvalidInputException.class, missing);

		Throwable refused = failure(engine, WHOIS, Maps.of(Fields.ADDRESS, "100.64.0.4"));
		assertInstanceOf(UnavailableException.class, refused);
		assertTrue(refused.getMessage().contains("403"), refused.getMessage());

		Throwable unreadable = failure(engine, WHOIS, Maps.of(Fields.ADDRESS, "100.64.0.5"));
		assertInstanceOf(UnavailableException.class, unreadable);
		assertEquals(TailscaleAdapter.UNREADABLE.formatted(daemon.socket), unreadable.getMessage());
	}

	@Test
	public void testNotRunning() {
		Path absent = dir.resolve("absent.sock");
		Engine nowhere = venue(absent);
		try {
			Throwable down = failure(nowhere, STATUS, Maps.empty());
			assertInstanceOf(UnavailableException.class, down);
			assertTrue(down.getMessage().contains(absent.toString()), "names where it looked: " + down.getMessage());
		} finally {
			nowhere.close();
		}
	}

	@Test
	public void testRequiresVenueAuthority() throws Exception {
		AString user = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		engine.getVenueState().users().create(user);
		AString resource = Strings.create(engine.getDIDString() + "/" + TailscaleAdapter.RESOURCE);
		for (AString op : List.of(STATUS, PEERS, WHOIS)) {
			ExecutionException refused = assertThrows(ExecutionException.class, () -> engine.jobs()
				.invokeInternal(op, Maps.of(Fields.ADDRESS, "100.64.0.2"), RequestContext.of(user))
				.get(WAIT_MS, TimeUnit.MILLISECONDS));
			assertInstanceOf(AuthException.class, refused.getCause());
			assertTrue(refused.getCause().getMessage().contains(Abilities.TAILSCALE_READ.toString()));
			assertTrue(refused.getCause().getMessage().contains(resource.toString()));
		}
	}

	@Test
	public void testConfiguration() {
		assertEquals(LocalApi.defaultAddress(), TailscaleAdapter.socket(null, true));
		assertEquals("/run/ts.sock", TailscaleAdapter.socket(Maps.of("socket", "/run/ts.sock"), true));

		ConfigurationException unknown = assertThrows(ConfigurationException.class,
			() -> TailscaleAdapter.socket(Maps.of("sockett", "/run/ts.sock"), true));
		assertEquals("adapters.tailscale: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", NearestNames.DID_YOU_MEAN.formatted("socket"), "enabled, socket"), unknown.getMessage());
		assertEquals(LocalApi.defaultAddress(), TailscaleAdapter.socket(Maps.of("sockett", "/x"), false),
			"unknown settings are ignored unless strict");

		for (ACell bad : new ACell[] {Strings.EMPTY, RT.cvm(5)}) {
			ConfigurationException e = assertThrows(ConfigurationException.class,
				() -> TailscaleAdapter.socket(Maps.of("socket", bad), true));
			assertEquals(TailscaleAdapter.BAD_SOCKET, e.getMessage());
		}
	}

	// ========== LocalAPI client ==========

	@Test
	public void testAddresses() {
		assertTrue(LocalApi.isPipe(LocalApi.WINDOWS_PIPE));
		assertTrue(LocalApi.isPipe("\\\\.\\PIPE\\tailscale-dev"), "pipe names are case-insensitive");
		assertFalse(LocalApi.isPipe(LocalApi.UNIX_SOCKET));
		assertFalse(LocalApi.isPipe("C:\\temp\\tailscaled.sock"));
		assertTrue(List.of(LocalApi.WINDOWS_PIPE, LocalApi.MACOS_SOCKET, LocalApi.UNIX_SOCKET)
			.contains(LocalApi.defaultAddress()));
	}

	@Test
	public void testResponseFraming() throws IOException {
		LocalApi.Response sized = read("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello");
		assertEquals(200, sized.status());
		assertEquals("hello", sized.text());

		LocalApi.Response chunked = read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
			+ "3;ext=1\r\nhel\r\n2\r\nlo\r\n0\r\nX-Trailer: t\r\n\r\n");
		assertEquals("hello", chunked.text());

		LocalApi.Response toEnd = read("HTTP/1.0 404 Not Found\n\nno match");
		assertEquals(404, toEnd.status());
		assertEquals("no match", toEnd.text());

		IOException big = assertThrows(IOException.class,
			() -> read("HTTP/1.1 200 OK\r\nContent-Length: " + (LocalApi.MAX_BODY + 1) + "\r\n\r\n"));
		assertEquals(LocalApi.BODY_TOO_LARGE, big.getMessage());

		IOException garbled = assertThrows(IOException.class, () -> read("SSH-2.0-OpenSSH\r\n\r\n"));
		assertEquals(LocalApi.BAD_STATUS_LINE, garbled.getMessage());
	}

	@Test
	public void testTimeout() {
		LocalApi api = new LocalApi(daemon.socket.toString(), 1);
		IOException silent = assertThrows(IOException.class, () -> api.get(FakeTailscaled.SILENT));
		assertEquals(LocalApi.TIMED_OUT.formatted(1), silent.getMessage());
	}

	private static LocalApi.Response read(String raw) throws IOException {
		return LocalApi.read(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));
	}

	// ========== Stand-in daemon ==========

	/**
	 * A stand-in tailscaled on a Unix domain socket. Every answer is fixed by
	 * its request target, so tests running at once share it safely.
	 */
	static final class FakeTailscaled implements AutoCloseable {

		/** A target the daemon reads but never answers. */
		static final String SILENT = "/localapi/v0/whois?addr=100.64.0.6";

		private static final String ALICE = """
			{"ID":101,"LoginName":"alice@example.com","DisplayName":"Alice","ProfilePicURL":""}""";
		private static final String TAGGED = """
			{"ID":202,"LoginName":"tagged-devices","DisplayName":"Tagged Devices"}""";
		private static final String SELF = """
			{"ID":"nSELF1CNTRL","PublicKey":"nodekey:aa","HostName":"VENUE-HOST","DNSName":"venue.tail1234.ts.net.",
			 "OS":"linux","UserID":101,"TailscaleIPs":["100.64.0.1","fd7a:115c:a1e0::1"],"Online":true}""";

		private static String status(String peers) {
			return """
				{"Version":"1.90.6-t1234","TUN":true,"BackendState":"Running","HaveNodeKey":true,"AuthURL":"",
				 "TailscaleIPs":["100.64.0.1","fd7a:115c:a1e0::1"],"Self":%s,
				 "Health":["The nyc relay server is unreachable"],"MagicDNSSuffix":"tail1234.ts.net",
				 "CurrentTailnet":{"Name":"alice@example.com","MagicDNSSuffix":"tail1234.ts.net","MagicDNSEnabled":true},
				 "Peer":%s,"User":{"101":%s,"202":%s}}""".formatted(SELF, peers, ALICE, TAGGED);
		}

		private static final String PEER_MAP = """
			{"nodekey:bb":{"ID":"nMUSE2CNTRL","PublicKey":"nodekey:bb","HostName":"localhost",
			   "DNSName":"muse.tail1234.ts.net.","OS":"linux","UserID":101,
			   "TailscaleIPs":["100.64.0.2","fd7a:115c:a1e0::2"],"Online":true},
			 "nodekey:cc":{"ID":"nBOX3CNTRL","PublicKey":"nodekey:cc","HostName":"box",
			   "DNSName":"box.tail1234.ts.net.","OS":"linux","UserID":202,
			   "TailscaleIPs":["100.64.0.3"],"Tags":["tag:server"],"Online":false}}""";

		private static final String WHOIS_MUSE = """
			{"Node":{"ID":2,"StableID":"nMUSE2CNTRL","Name":"muse.tail1234.ts.net.","User":101,
			  "Addresses":["100.64.0.2/32","fd7a:115c:a1e0::2/128"],"Hostinfo":{"OS":"linux","Hostname":"localhost"},
			  "Online":true},
			 "UserProfile":%s,"CapMap":null}""".formatted(ALICE);
		private static final String WHOIS_BOX = """
			{"Node":{"ID":3,"StableID":"nBOX3CNTRL","Name":"box.tail1234.ts.net.","User":202,
			  "Addresses":["100.64.0.3/32"],"Hostinfo":{"OS":"linux"},"Tags":["tag:server"]},
			 "UserProfile":%s}""".formatted(TAGGED);

		private static final Map<String, byte[]> ROUTES = Map.of(
			"/localapi/v0/status?peers=false", reply(200, status("null"), false),
			"/localapi/v0/status", reply(200, status(PEER_MAP), true),
			"/localapi/v0/whois?addr=100.64.0.2", reply(200, WHOIS_MUSE, false),
			"/localapi/v0/whois?addr=100.64.0.3%3A443", reply(200, WHOIS_BOX, true),
			"/localapi/v0/whois?addr=100.64.0.9", reply(404, "no match for IP:port\n", false),
			"/localapi/v0/whois?addr=bogus", reply(400, "invalid 'addr' parameter\n", false),
			"/localapi/v0/whois?addr=100.64.0.4", reply(403, "whois access denied\n", false),
			"/localapi/v0/whois?addr=100.64.0.5", reply(200, "not json", false));
		private static final byte[] NOT_FOUND = reply(404, "404 page not found\n", false);

		/** An HTTP/1.1 answer, framed by Content-Length or as two chunks. */
		private static byte[] reply(int status, String body, boolean chunked) {
			StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(status).append(" X\r\n")
				.append("Content-Type: application/json\r\nConnection: close\r\n");
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			if (chunked) {
				int half = body.length() / 2;
				String a = body.substring(0, half), b = body.substring(half);
				sb.append("Transfer-Encoding: chunked\r\n\r\n");
				for (String part : new String[] {a, b}) {
					int n = part.getBytes(StandardCharsets.UTF_8).length;
					sb.append(Integer.toHexString(n)).append("\r\n").append(part).append("\r\n");
				}
				sb.append("0\r\n\r\n");
			} else {
				sb.append("Content-Length: ").append(bytes.length).append("\r\n\r\n").append(body);
			}
			return sb.toString().getBytes(StandardCharsets.UTF_8);
		}

		final Path socket;
		/** The Host header of the last request for each target. */
		final Map<String, String> hosts = new ConcurrentHashMap<>();
		private final ServerSocketChannel server;

		FakeTailscaled(Path socket) throws IOException {
			this.socket = socket;
			server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
			server.bind(UnixDomainSocketAddress.of(socket));
			Thread.ofVirtual().start(this::serve);
		}

		private void serve() {
			while (server.isOpen()) {
				SocketChannel conn;
				try {
					conn = server.accept();
				} catch (IOException e) {
					return; // closed
				}
				Thread.ofVirtual().start(() -> handle(conn));
			}
		}

		private void handle(SocketChannel conn) {
			try (conn) {
				BufferedReader in = new BufferedReader(new InputStreamReader(Channels.newInputStream(conn), StandardCharsets.ISO_8859_1));
				String requestLine = in.readLine();
				if (requestLine == null) return;
				String line;
				while ((line = in.readLine()) != null && !line.isEmpty()) {
					if (line.regionMatches(true, 0, "Host:", 0, 5)) hosts.put(requestLine.split(" ")[1], line.substring(5).trim());
				}
				String target = requestLine.split(" ")[1];
				if (target.equals(SILENT)) {
					while (in.read() >= 0) {
						// hold until the client gives up
					}
					return;
				}
				OutputStream out = Channels.newOutputStream(conn);
				out.write(ROUTES.getOrDefault(target, NOT_FOUND));
				out.flush();
			} catch (IOException e) {
				// the client went away
			}
		}

		@Override
		public void close() {
			try {
				server.close();
			} catch (IOException ignored) {
				// already closed
			}
		}
	}
}
