package covia.venue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.grid.Job;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.venue.server.VenueServer;

/**
 * Seeds an authentic old-release store through authenticated HTTP APIs.
 * Deliberately uses only APIs present in every release in {@link #RELEASES},
 * so Java source-file mode can run this file against each released jar,
 * without loading current venue code.
 * All identities/secrets are public test data. Bind only to loopback.
 */
public final class VenueStoreFixture {

	public static final String AGENT = "migration-helper";
	public static final String SECRET = "MIGRATION_TEST_ONLY";
	public static final String VENUE_SEED = "42".repeat(32);
	public static final String FILE_TEXT = "Migration fixture: café, 日本語, 🌍\n".repeat(128);
	public static final String ASSET_TEXT = "Immutable migration fixture content\n";
	/** The key of an encrypted fixture's store. */
	public static final String STORE_KEY = "ab".repeat(32);
	/** In an unfinished fixture: an agent that answers a request at once, and one still on its requests. */
	public static final String QUICK = "quick", BUSY = "busy";
	/** The published covia.jar SHA-256 of each release that wrote a fixture. */
	public static final Map<String, String> RELEASES = Map.of(
		"0.9.7", "445a82c8a3deed307718a34a2618573de6f1c917cf29665be8fd33f4a567fadb",
		"0.9.11", "c5975145ff860c2d6d893ecfa832cdb9a7e532d71929f06a4d9b335d47269530",
		"0.10.0", "f0f4a4f369ac22482e414d1c0e5d64bd345e58eaeaa064c0f0b86118321eefc1",
		"0.11.0", "d3ed087ab99391f1698fe6f6fba2dbe363548de4d3b2ad5a01edba8de027937d",
		"0.12.0", "f89084332043d2d198b86e11fbcf241ed3449ec2eedd745d768c993f2ad2eea3",
		"0.12.1", "d12a05e2548e0fb9476fb628711bf804cb613d00fb60efa604347b8a315d1576");

	public static AKeyPair key(String hexByte) {
		return AKeyPair.create(Blob.fromHex(hexByte.repeat(32)));
	}

	public static AMap<AString, ACell> config(Path store) {
		return Maps.of("name", "Public-data migration test venue", "port", 0,
			"bindAddress", "127.0.0.1", "store", store.toAbsolutePath().toString(),
			"seed", VENUE_SEED, "users", Maps.of("autoCreate", true),
			"rateLimit", Maps.of("enabled", false),
			"auth", Maps.of("public", Maps.of("enabled", false)));
	}

	/** {@link #config} for an encrypted store, index included, as an embedder may keep it. */
	public static AMap<AString, ACell> encrypted(Path store) {
		return config(store).assoc(Strings.create("etch"), Maps.of("version", 3L,
			"cipher", "aes-256-ctr", "encryptIndex", true, "key", STORE_KEY));
	}

	public static VenueHTTP client(VenueServer server, String keyByte) {
		VenueHTTP client = VenueHTTP.create(URI.create("http://127.0.0.1:" + server.port()),
			VenueAuth.keyPair(key(keyByte)));
		client.setTimeout(20_000);
		return client;
	}

	public static ACell run(VenueHTTP client, String operation, ACell input) throws Exception {
		return client.run("v/ops/" + operation, input).get(20, TimeUnit.SECONDS);
	}

	public static ACell read(VenueHTTP client, String path) throws Exception {
		return RT.getIn(run(client, "covia/read", Maps.of("path", path)), "value");
	}

	public static void write(VenueHTTP client, String path, ACell value) throws Exception {
		run(client, "covia/write", Maps.of("path", path, "value", value));
	}

	public static void equal(Object expected, Object actual) {
		if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
	}

	public static void require(boolean condition, String reason) {
		if (!condition) throw new AssertionError(reason);
	}

	public static String text(ACell cell) {
		if (cell == null) throw new AssertionError("Expected a value");
		return cell.toString();
	}

	public static String sha256(Path path) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		try (var in = Files.newInputStream(path)) {
			byte[] buffer = new byte[64 * 1024];
			for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** The fixed expected values are independent of whichever build verifies them. */
	private static ACell profile(String name) {
		return Maps.of("name", name, "unicode", "café 日本語 🌍", "nullable", null,
			"nested", Maps.of("enabled", true, "values", Vectors.of(1L, 2L, 3L)),
			"emptyMap", Maps.empty(), "emptyVector", Vectors.empty());
	}

	private static AMap<AString, ACell> seedUser(VenueServer server, String name, String keyByte, String release) throws Exception {
		VenueHTTP client = client(server, keyByte);
		String did = VenueAuth.keyPair(key(keyByte)).getDID();
		write(client, "w/profile", profile(name));
		write(client, "w/events", Vectors.of("baseline"));
		write(client, "w/stored-null", null);
		write(client, "o/fixture-echo", Maps.of("name", "Fixture echo", "operation", Maps.of("adapter", "test:echo")));
		run(client, "secret/set", Maps.of("name", SECRET, "value", "test-only-" + name));
		run(client, "dlfs/create-drive", Maps.of("name", "documents"));
		run(client, "dlfs/write", Maps.of("drive", "documents", "path", "/notes.txt", "content", FILE_TEXT + name));
		run(client, "dlfs/write", Maps.of("drive", "documents", "path", "/bytes.bin", "bytes", "AAECA/7/"));
		ACell asset = run(client, "asset/store", Maps.of("metadata", Maps.of("name", "Fixture " + name), "contentText", ASSET_TEXT));
		Job job = client.invokeAndWait(Strings.create("v/test/ops/echo"), Maps.of("owner", name), 20_000);
		equal(Maps.of("owner", name), job.awaitResult(20_000));
		ACell jobRecord = client.getJobData(job.getID()).get(20, TimeUnit.SECONDS);
		// 0.9.11 wrote the pre-#611 history chain; 0.10.0 writes current state only.
		boolean legacyJob = release.equals("0.9.11");
		require((RT.getIn(jobRecord, "prev") != null) == legacyJob, "Job history must be in the form " + release + " wrote");
		run(client, "agent/create", Maps.of("agentId", AGENT, "config", Maps.of(
			"operation", "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm",
			"tools", Vectors.of("v/test/ops/echo"), "systemPrompt", "Deterministic migration fixture")));
		ACell chat = run(client, "agent/chat", Maps.of("agentId", AGENT, "message", "baseline message for " + name));
		String session = text(RT.getIn(chat, "sessionId"));
		require(text(RT.getIn(chat, "response")).contains("baseline message for " + name), "Mock chat must answer");
		run(client, "agent/rename-session", Maps.of("agentId", AGENT, "sessionId", session, "title", "Baseline " + name));
		return Maps.of("name", name, "keyByte", keyByte, "did", did,
			"sessionId", session, "jobId", job.getID().toHexString(),
			"assetRef", RT.getIn(asset, "ref"), "legacyJobHasPrev", legacyJob);
	}

	/** Starts an operation that does not finish while the fixture is written, and gives its job id once it is under way. */
	private static AString start(VenueHTTP client, String operation, ACell input) throws Exception {
		Job job = client.invoke(Strings.create(operation), input).get(20, TimeUnit.SECONDS);
		String id = job.getID().toHexString();
		for (int i = 0; i < 100; i++) {
			String status = text(RT.getIn(client.getJobData(id).get(20, TimeUnit.SECONDS), "status"));
			require(!status.equals("FAILED"), operation + " must be under way");
			if (!status.equals("PENDING") || operation.startsWith("v/ops/agent/")) break;
			Thread.sleep(20);
		}
		return Strings.create(id);
	}

	/**
	 * What a venue may be in the middle of when it is stopped for an upgrade:
	 * running, paused and queued jobs, an open question, a scheduled event, and
	 * agents with requests they have not answered.
	 */
	private static AMap<AString, ACell> seedUnfinished(VenueServer server, String release) throws Exception {
		VenueHTTP client = client(server, "11");
		String did = VenueAuth.keyPair(key("11")).getDID();
		run(client, "secret/set", Maps.of("name", SECRET, "value", "test-only-alice"));
		run(client, "dlfs/create-drive", Maps.of("name", "documents"));
		run(client, "dlfs/write", Maps.of("drive", "documents", "path", "/notes.txt", "content", FILE_TEXT));
		AMap<AString, ACell> jobs = Maps.of(
			"running", start(client, "v/test/ops/never", Maps.empty()),
			"paused", start(client, "v/test/ops/pause", Maps.of("a", 1L)),
			"question", start(client, "v/ops/hitl/request", Maps.of("title", "Go ahead?",
				"asks", Vectors.of(Maps.of("id", "ok", "type", "approval", "prompt", "Go ahead?")))));
		ACell event = run(client, "scheduler/schedule", Maps.of("operation", "v/test/ops/echo",
			"input", Maps.of("event", "fired"), "after", 100L * 365 * 24 * 3600 * 1000));

		run(client, "agent/create", Maps.of("agentId", QUICK, "config", Maps.of(
			"operation", "v/test/ops/taskcomplete", "acceptTasks", true)));
		run(client, "agent/create", Maps.of("agentId", BUSY, "config", Maps.of(
			"operation", "v/test/ops/taskcomplete", "acceptTasks", true, "delay", 600_000L)));
		jobs = jobs.assoc(Strings.create("request"), start(client, "v/ops/agent/request",
			Maps.of("agentId", BUSY, "input", "unfinished work", "outputPath", "w/answer")));
		// Releases before 0.12.0 took an empty session id, in either form, as a session's.
		if (release.startsWith("0.9.") || release.equals("0.11.0")) {
			run(client, "agent/request", Maps.of("agentId", QUICK, "input", "no session", "sessionId", ""));
			jobs = jobs.assoc(Strings.create("emptySession"), start(client, "v/ops/agent/request",
				Maps.of("agentId", BUSY, "input", "no session", "sessionId", "0x")));
		} else {
			jobs = jobs.assoc(Strings.create("followed"), start(client, "v/ops/remoteagent/request",
				Maps.of("agentId", did + "/g/" + BUSY, "input", Maps.of("work", "followed"))));
		}
		return Maps.of("did", did, "jobs", jobs, "event", RT.getIn(event, "handle"));
	}

	/** Read through public APIs, including decryption and conversation rendering. */
	public static void verifyUser(VenueServer server, ACell user, boolean updated) throws Exception {
		String name = text(RT.getIn(user, "name"));
		VenueHTTP client = client(server, text(RT.getIn(user, "keyByte")));
		equal(profile(name), read(client, "w/profile"));
		equal(updated ? Vectors.of("baseline", "upgraded") : Vectors.of("baseline"), read(client, "w/events"));
		equal("true", text(RT.getIn(run(client, "covia/read", Maps.of("path", "w/stored-null")), "exists")));
		equal(null, read(client, "w/stored-null"));
		equal(Maps.of("owner", name), client.run("o/fixture-echo", Maps.of("owner", name)).get(20, TimeUnit.SECONDS));
		equal("test-only-" + name + (updated ? "-updated" : ""), text(RT.getIn(run(client, "secret/extract", Maps.of("name", SECRET)), "value")));
		equal(FILE_TEXT + name + (updated ? "\nupdated" : ""), text(RT.getIn(run(client, "dlfs/read", Maps.of("drive", "documents", "path", "/notes.txt", "mode", "text")), "content")));
		equal("AAECA/7/", text(RT.getIn(run(client, "dlfs/read", Maps.of("drive", "documents", "path", "/bytes.bin", "mode", "bytes")), "content")));
		ACell content = RT.getIn(run(client, "asset/content", Maps.of("ref", RT.getIn(user, "assetRef"))), "value");
		equal(Blob.wrap(ASSET_TEXT.getBytes(StandardCharsets.UTF_8)), Blob.parse(content));
		ACell record = client.getJobData(text(RT.getIn(user, "jobId"))).get(20, TimeUnit.SECONDS);
		equal("COMPLETE", text(RT.getIn(record, "status")));
		equal(Maps.of("owner", name), RT.getIn(record, "output"));
		ACell history = run(client, "agent/history", Maps.of("agentId", AGENT,
			"sessionId", RT.getIn(user, "sessionId")));
		require(text(history).contains("baseline message for " + name), "Stored conversation missing for " + name);
		require(text(run(client, "agent/sessions", Maps.of("agentId", AGENT))).contains("Baseline " + name), "Session title missing for " + name);
		if (updated) require(text(history).contains("upgraded message for " + name), "Continued conversation missing");
	}

	public static void updateUser(VenueServer server, ACell user) throws Exception {
		String name = text(RT.getIn(user, "name"));
		VenueHTTP client = client(server, text(RT.getIn(user, "keyByte")));
		run(client, "covia/append", Maps.of("path", "w/events", "value", "upgraded"));
		run(client, "covia/copy", Maps.of("from", "w/profile", "to", "w/profile-copy"));
		equal(read(client, "w/profile"), read(client, "w/profile-copy"));
		run(client, "covia/delete", Maps.of("path", "w/profile-copy"));
		equal(null, read(client, "w/profile-copy"));
		run(client, "secret/set", Maps.of("name", SECRET, "value", "test-only-" + name + "-updated", "overwrite", true));
		run(client, "dlfs/write", Maps.of("drive", "documents", "path", "/notes.txt", "content", FILE_TEXT + name + "\nupdated"));
		ACell chat = run(client, "agent/chat", Maps.of("agentId", AGENT,
			"sessionId", RT.getIn(user, "sessionId"), "message", "upgraded message for " + name));
		// The same session, whichever form of its id the release that wrote the fixture returned.
		equal(Blob.parse(RT.getIn(user, "sessionId")), Blob.parse(RT.getIn(chat, "sessionId")));
		require(text(RT.getIn(chat, "response")).contains("upgraded message for " + name), "Continued mock chat must answer");
	}

	/** Seed only with the verified old release; verify opens a disposable copy with the selected jar. */
	public static void main(String[] args) throws Exception {
		if (args.length != 2) {
			throw new IllegalArgumentException("Usage: VenueStoreFixture.java <seed|seed-unfinished|seed-unfinished-encrypted|verify|verify-updated> <fixture directory>");
		}
		if (args[0].equals("verify") || args[0].equals("verify-updated")) {
			Path directory = Path.of(args[1]).toAbsolutePath();
			ACell manifest = JSON.parse(Files.readString(directory.resolve("manifest.json")));
			VenueServer server = VenueServer.launch(config(directory.resolve("venue.etch")));
			try {
				equal(RT.getIn(manifest, "venueDID"), server.getEngine().getDIDString());
				for (ACell user : RT.ensureVector(RT.getIn(manifest, "users"))) {
					verifyUser(server, user, args[0].equals("verify-updated"));
				}
			} finally {
				server.close();
			}
			System.out.println("FIXTURE VERIFIED " + directory);
			return;
		}
		boolean encrypted = args[0].equals("seed-unfinished-encrypted");
		boolean unfinished = encrypted || args[0].equals("seed-unfinished");
		if (!unfinished && !args[0].equals("seed")) throw new IllegalArgumentException("Unknown fixture command: " + args[0]);
		Path jar = Path.of(VenueServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		String jarSha256 = sha256(jar);
		String release = RELEASES.entrySet().stream().filter(e -> e.getValue().equals(jarSha256))
			.map(Map.Entry::getKey).findFirst()
			.orElseThrow(() -> new AssertionError("Not a published release jar: " + jar + " sha256=" + jarSha256));
		Path directory = Path.of(args[1]).toAbsolutePath();
		Files.createDirectory(directory);
		Path store = directory.resolve("venue.etch");
		AMap<AString, ACell> manifest;
		if (unfinished) {
			VenueServer server = VenueServer.launch(encrypted ? encrypted(store) : config(store));
			try {
				manifest = seedUnfinished(server, release).merge(Maps.of("fixtureVersion", 1L, "coviaVersion", release,
					"sourceJarSha256", jarSha256, "venueSeed", VENUE_SEED, "venueDID", server.getEngine().getDIDString(), "encrypted", encrypted));
				server.getEngine().flush();
			} finally {
				server.close();
			}
			// Not reopened with the old release, which would carry the work on.
			write(directory, manifest, release);
			return;
		}
		VenueServer server = VenueServer.launch(config(store));
		try {
			ACell alice = seedUser(server, "alice", "11", release);
			ACell bob = seedUser(server, "bob", "22", release);
			// The test adapter owns a synthetic scratch value of Alice's; no bot is
			// started. 0.9.11 kept it at the legacy w/adapters route, written via
			// the venue user; 0.10.0 keeps it in the adapter's own state, at x/.
			ACell scratch = Maps.of("origin", release);
			if (release.equals("0.9.11")) {
				write(client(server, "42"), "w/adapters/test", Maps.of("users", Maps.of(
					RT.getIn(alice, "did"), Maps.of("scratch", scratch))));
			} else {
				write(client(server, "11"), "x/test/scratch", scratch);
				equal(scratch, read(client(server, "11"), "x/test/scratch"));
			}
			verifyUser(server, alice, false);
			verifyUser(server, bob, false);
			manifest = Maps.of("fixtureVersion", 1L, "coviaVersion", release,
				"sourceJarSha256", jarSha256, "venueSeed", VENUE_SEED,
				"venueDID", server.getEngine().getDIDString(), "users", Vectors.of(alice, bob));
			server.getEngine().flush();
		} finally {
			server.close();
		}
		// A separate old-release open proves the baseline was durably written.
		server = VenueServer.launch(config(store));
		try {
			for (ACell user : RT.ensureVector(manifest.get(Strings.create("users")))) verifyUser(server, user, false);
		} finally {
			server.close();
		}
		write(directory, manifest, release);
	}

	/** Completes the manifest with the closed store's checksum, and archives both. */
	private static void write(Path directory, AMap<AString, ACell> manifest, String release) throws Exception {
		String storeSha256 = sha256(directory.resolve("venue.etch"));
		manifest = manifest.assoc(Strings.create("storeSha256"), Strings.create(storeSha256));
		Files.writeString(directory.resolve("manifest.json"), JSON.toString(manifest), StandardCharsets.UTF_8);
		System.out.println("FIXTURE OK " + archive(directory, release) + " sha256=" + storeSha256);
	}

	/** The fixture archive, {@code covia-<release>.zip}: the manifest and the store, as the tests unpack it. */
	private static Path archive(Path directory, String release) throws Exception {
		Path archive = directory.resolve("covia-" + release + ".zip");
		try (var out = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
			for (String name : new String[] { "manifest.json", "venue.etch" }) {
				out.putNextEntry(new ZipEntry(name));
				Files.copy(directory.resolve(name), out);
				out.closeEntry();
			}
		}
		return archive;
	}
}
