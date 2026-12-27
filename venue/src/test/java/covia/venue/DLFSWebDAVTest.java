package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.DLFSAdapter;
import covia.venue.server.VenueServer;

/**
 * Tests DLFS WebDAV endpoint on the venue server.
 * Uses the shared TestServer with ephemeral port.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class DLFSWebDAVTest {

	static final String BASE_URL = TestServer.BASE_URL;
	VenueServer server;
	HttpClient http;

	@BeforeAll
	public void setup() throws Exception {
		server = TestServer.SERVER;
		http = TestHTTP.CLIENT;
		// Only MKCOL creates a drive; the tests below write into this one.
		assertEquals(201, request("MKCOL", "test-drive/", null).statusCode(), "MKCOL should create the drive");
	}

	/** The drive is the shared server's public identity's, so it goes with this class. */
	@AfterAll
	public void removeDrive() {
		RequestContext publicCtx = RequestContext.of(Strings.create(server.getEngine().getDIDString() + ":public"));
		server.getEngine().jobs().invokeOperation("v/ops/dlfs/delete-drive",
			Maps.of("drive", "test-drive"), publicCtx).awaitResult(5000);
	}

	private HttpResponse<String> request(String method, String path, String body) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
			.uri(URI.create(BASE_URL + "/dlfs/" + path))
			.timeout(Duration.ofSeconds(5));

		if (body != null) {
			builder.method(method, HttpRequest.BodyPublishers.ofString(body));
		} else {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		}
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<byte[]> requestBytes(String method, String path, byte[] body) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
			.uri(URI.create(BASE_URL + "/dlfs/" + path))
			.timeout(Duration.ofSeconds(5));

		if (body != null) {
			builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
		} else {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		}
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
	}

	@Test
	public void testPutAndGetTextFile() throws Exception {
		// PUT a text file
		HttpResponse<String> putRes = request("PUT", "test-drive/test.txt", "Hello DLFS!");
		assertEquals(201, putRes.statusCode(), "PUT should return 201 Created");

		// GET it back
		HttpResponse<String> getRes = request("GET", "test-drive/test.txt", null);
		assertEquals(200, getRes.statusCode());
		assertEquals("Hello DLFS!", getRes.body());
	}

	@Test
	public void testPutAndGetBinaryFile() throws Exception {
		// PUT binary content
		byte[] binary = new byte[] { 0x00, 0x50, 0x44, 0x46, (byte) 0xFF, (byte) 0xD8, 0x01, 0x02, 0x03 };
		HttpResponse<byte[]> putRes = requestBytes("PUT", "test-drive/binary.bin", binary);
		assertTrue(putRes.statusCode() == 201 || putRes.statusCode() == 204,
			"PUT binary should succeed, got " + putRes.statusCode());

		// GET it back as bytes
		HttpResponse<byte[]> getRes = requestBytes("GET", "test-drive/binary.bin", null);
		assertEquals(200, getRes.statusCode());
		assertArrayEquals(binary, getRes.body());
	}

	/** WebDAV serves the public identity's drives, so only that caller's read gives a URL. */
	@Test
	public void testReadGivesAUrlOnlyWhereWebDAVServesTheFile() throws Exception {
		byte[] binary = new byte[] { (byte) 0x89, 0x00, (byte) 0xFF };
		AMap<AString, ACell> file = Maps.of("drive", "test-drive", "path", "photo 1.png");
		assertEquals(201, requestBytes("PUT", "test-drive/photo%201.png", binary).statusCode());
		var engine = server.getEngine();
		ACell read = engine.jobs().invokeOperation("v/ops/dlfs/read", file,
			RequestContext.of(engine.publicPrincipal())).awaitResult(5000);
		String url = RT.getIn(read, "url").toString();
		assertTrue(url.startsWith("/dlfs/"), url);
		assertArrayEquals(binary, requestBytes("GET", url.substring("/dlfs/".length()), null).body());

		// Another user's drive of the same name holds another file
		RequestContext user = RequestContext.of(TestEngine.uniqueDID("webdav-reader"));
		engine.jobs().invokeOperation("v/ops/dlfs/create-drive", Maps.of("drive", "test-drive"), user).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/dlfs/write",
			file.assoc(Strings.create("bytes"), Strings.create("AP8=")), user).awaitResult(5000);
		ACell own = engine.jobs().invokeOperation("v/ops/dlfs/read", file, user).awaitResult(5000);
		assertNull(RT.getIn(own, "url"));
		assertEquals("dlfs/test-drive/photo 1.png", RT.getIn(own, "ref").toString());
	}

	@Test
	public void testMkdirAndWriteInDir() throws Exception {
		// Create directory via MKCOL
		HttpResponse<String> mkRes = request("MKCOL", "test-drive/records/", null);
		assertEquals(201, mkRes.statusCode(), "MKCOL should return 201");

		// PUT file in directory
		HttpResponse<String> putRes = request("PUT", "test-drive/records/report.json", "{\"status\": \"ok\"}");
		assertEquals(201, putRes.statusCode());

		// Read it back
		HttpResponse<String> getRes = request("GET", "test-drive/records/report.json", null);
		assertEquals(200, getRes.statusCode());
		assertEquals("{\"status\": \"ok\"}", getRes.body());
	}

	@Test
	public void testDeleteFile() throws Exception {
		request("PUT", "test-drive/to-delete.txt", "temporary");

		HttpResponse<String> delRes = request("DELETE", "test-drive/to-delete.txt", null);
		assertEquals(204, delRes.statusCode());

		// GET should now 404
		HttpResponse<String> getRes = request("GET", "test-drive/to-delete.txt", null);
		assertEquals(404, getRes.statusCode());
	}

	@Test
	public void testOverwrite() throws Exception {
		request("PUT", "test-drive/overwrite.txt", "version 1");
		request("PUT", "test-drive/overwrite.txt", "version 2");

		HttpResponse<String> getRes = request("GET", "test-drive/overwrite.txt", null);
		assertEquals(200, getRes.statusCode());
		assertEquals("version 2", getRes.body());
	}

	@Test
	public void testOverwriteKeepsMetadata() throws Exception {
		request("PUT", "test-drive/kept.txt", "version 1");
		RequestContext publicCtx = RequestContext.of(Strings.create(server.getEngine().getDIDString() + ":public"));
		AMap<AString, ACell> facts = Maps.of("source", "camera");
		server.getEngine().jobs().invokeOperation("v/ops/dlfs/set-metadata",
			Maps.of("drive", "test-drive", "path", "kept.txt", "metadata", facts), publicCtx).awaitResult(5000);

		request("PUT", "test-drive/kept.txt", "version 2");
		assertEquals("version 2", request("GET", "test-drive/kept.txt", null).body());
		ACell stat = server.getEngine().jobs().invokeOperation("v/ops/dlfs/stat",
			Maps.of("drive", "test-drive", "path", "kept.txt"), publicCtx).awaitResult(5000);
		assertEquals(facts, RT.getIn(stat, "metadata"));
	}

	@Test
	public void testGetNonexistent() throws Exception {
		HttpResponse<String> res = request("GET", "test-drive/does-not-exist.txt", null);
		assertEquals(404, res.statusCode());
	}

	@Test
	public void testMissingDriveIsNotCreated() throws Exception {
		// Requests to a drive that does not exist answer 404 and leave it so.
		assertEquals(404, request("GET", "no-such-drive/a.txt", null).statusCode());
		assertEquals(404, request("PROPFIND", "no-such-drive/", null).statusCode());
		assertEquals(404, request("PUT", "no-such-drive/a.txt", "data").statusCode());
		DLFSAdapter dlfs = (DLFSAdapter) server.getEngine().getAdapter("dlfs");
		String publicDID = server.getEngine().getDIDString() + ":public";
		assertNull(dlfs.getDriveForIdentity(publicDID, "no-such-drive"));
	}

	@Test
	public void testMkcolOnExistingDriveIsRefused() throws Exception {
		assertEquals(405, request("MKCOL", "test-drive/", null).statusCode());
	}

	@Test
	public void testOptionsReturnsDAVHeaders() throws Exception {
		HttpResponse<String> res = request("OPTIONS", "test-drive/", null);
		assertEquals(200, res.statusCode());

		String dav = res.headers().firstValue("DAV").orElse("");
		assertTrue(dav.contains("1"), "DAV header should include class 1");
		// Convex 0.8.9 deliberately stopped advertising class 2: LOCK/UNLOCK/
		// PROPPATCH now fail explicitly instead of returning unenforced fake
		// success, which is unsafe for clients. Pin the honest advertisement.
		assertFalse(dav.contains("2"), "DAV header must not advertise unenforced class 2 (locking)");

		String msAuthor = res.headers().firstValue("MS-Author-Via").orElse("");
		assertEquals("DAV", msAuthor, "MS-Author-Via should be DAV");

		String allow = res.headers().firstValue("Allow").orElse("");
		assertTrue(allow.contains("PROPFIND"), "Allow should include PROPFIND");
		assertTrue(allow.contains("MKCOL"), "Allow should include MKCOL");
		assertTrue(allow.contains("PUT"), "Allow should include PUT");
	}

	@Test
	public void testOptionsBarePathReturnsDAVHeaders() throws Exception {
		HttpResponse<String> res = request("OPTIONS", "", null);
		assertEquals(200, res.statusCode());

		String dav = res.headers().firstValue("DAV").orElse("");
		assertTrue(dav.contains("1"), "DAV header should include class 1 on bare /dlfs path");
	}

	@Test
	public void testWriteReachesRootCursor() throws Exception {
		// Write via WebDAV
		HttpResponse<String> putRes = request("PUT", "test-drive/sync-verify.txt", "verify sync");
		assertEquals(201, putRes.statusCode());

		// The root cursor should have DLFS data with the file content
		var rootValue = TestServer.SERVER.getEngine().getRootCursor().get();
		assertNotNull(rootValue, "Root cursor should have value");
		var dlfsRegion = rootValue.get(convex.core.data.Keyword.intern("dlfs"));
		assertNotNull(dlfsRegion, ":dlfs region should exist in root after WebDAV PUT");
	}

	@Test
	public void testPropfindReturnsMultistatus() throws Exception {
		// Ensure at least one file exists
		request("PUT", "test-drive/propfind-test.txt", "content");

		HttpResponse<String> res = request("PROPFIND", "test-drive/", null);
		assertEquals(207, res.statusCode(), "PROPFIND should return 207 Multi-Status");
		assertTrue(res.body().contains("multistatus"), "Response should be WebDAV multistatus XML");
		assertTrue(res.body().contains("propfind-test.txt"), "Response should list the test file");
	}
}
