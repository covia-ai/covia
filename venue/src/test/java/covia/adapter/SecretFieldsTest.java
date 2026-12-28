package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.Jobs;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestServer;

/**
 * Every bundled operation, those of the optional modules included, declares the
 * inputs and outputs that are secrets, in {@code operation.secretFields}, or
 * that take a reference to one, in {@code operation.secretRefs} (ADAPTERS.md,
 * Operation metadata), and job records keep neither a secret nor a literal
 * given for a reference.
 */
public class SecretFieldsTest {
	/** Names that say a field holds a secret, or a reference to one. */
	private static final Pattern SECRET = Pattern.compile(
		"seed|mnemonic|phrase|passw|token|secret|bearer|credential|private|api_?key|^auth$|^values$|^manifest$|^headers$", Pattern.CASE_INSENSITIVE);
	/** Names a reference to a stored secret goes by, which a record keeps to say which one was used. */
	private static final Set<String> REFERENCES = Set.of("secret", "bearerSecret", "tokenSecret", "passphraseSecret", "secretHeaders");
	/** Fields that hold no secret despite their names. */
	private static final Set<String> NOT_SECRET = Set.of(
		// Counts, and listings that show none
		"agent:summarise tokens", "goaltree:chat tokens", "llmagent:chat tokens", "langchain:anthropic maxTokens",
		"langchain:openai maxTokens", "langchain:gemini maxTokens", "langchain:xai maxTokens", "langchain:deepseek maxTokens",
		"langchain:mistral maxTokens", "langchain:openrouter maxTokens", "langchain:ollama maxTokens",
		"langchain:anthropic tokens", "token:list tokens", "mcp:token:list tokens", "crypto:list-keys mnemonics",
		"user:export secrets",
		// Data of any kind
		"covia:list values", "covia:slice values", "json:merge values",
		// The ID of a held phrase
		"crypto:remove-key mnemonic",
		// The reference a new secret was stored under
		"auth:identity-token secret", "convex:generate-key secret", "crypto:decrypt secret", "crypto:derive-key secret",
		"crypto:generate-key secret", "crypto:generate-mnemonic secret", "crypto:jwt-sign secret",
		// A grant, of use only to the audience it names
		"ucan:issue token", "ucan:verify token");

	private static final String LITERAL = "ab".repeat(32);

	@Test void bundledOperationsDeclareTheirSecrets() throws IOException {
		Path root = Path.of("").toAbsolutePath().getParent();
		List<String> undeclared = new ArrayList<>();
		int found = 0;
		try (Stream<Path> modules = Files.list(root)) {
			for (Path module : modules.toList()) {
				Path resources = module.resolve("src/main/resources");
				if (!Files.isDirectory(resources)) continue;
				try (Stream<Path> files = Files.walk(resources)) {
					for (Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
						ACell operation = RT.getIn(JSON.parse(Files.readString(file)), Fields.OPERATION);
						if (!(operation instanceof AMap)) continue;
						found++;
						check(operation, undeclared);
					}
				}
			}
		}
		assertTrue(found > 300, "expected the whole catalogue, found " + found);
		assertEquals(List.of(), undeclared, "declare these in secretFields or secretRefs, or say here why they hold no secret");
	}

	private static void check(ACell operation, List<String> undeclared) {
		Set<ACell> declared = new HashSet<>();
		for (AString key : List.of(Fields.SECRET_FIELDS, Fields.SECRET_REFS)) {
			AVector<ACell> fields = RT.ensureVector(RT.getIn(operation, key));
			if (fields != null) for (ACell field : fields) declared.add((field instanceof AVector<?> path) ? path.get(0) : field);
		}
		for (AString side : List.of(Fields.INPUT, Fields.OUTPUT)) {
			AMap<AString, ACell> fields = RT.ensureMap(RT.getIn(operation, side, Fields.PROPERTIES));
			if (fields == null) continue;
			for (AString field : fields.getKeys()) {
				String name = field.toString();
				String named = RT.getIn(operation, Fields.ADAPTER) + " " + name;
				if (SECRET.matcher(name).find() && !declared.contains(field)
						&& !NOT_SECRET.contains(named)) undeclared.add(named);
			}
		}
	}

	/** What a credential field was given is not recorded, though the call is refused or fails. */
	@Test void aFailedCallRecordsNoCredential(TestInfo info) {
		Engine engine = TestEngine.ENGINE;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		assertHidden(engine, "v/ops/convex/sign", Maps.of(Fields.SEED, LITERAL, Fields.VALUE, "0x00"), Fields.SEED, ctx);
		AMap<AString, ACell> server = Maps.of(Fields.NAME, "made-up", "url", "http://localhost:1", "auth", LITERAL);
		assertHidden(engine, "v/ops/mcp/add-server", server, Strings.create("auth"), ctx);
	}

	/** A signed token goes to the caller alone, not to the record, and nor does the signature of one taken apart. */
	@Test void aSignedTokenIsNotRecorded(TestInfo info) {
		Engine engine = TestEngine.ENGINE;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		engine.jobs().invokeOperation("v/ops/crypto/generate-key", Maps.of(Fields.NAME, "made-up"), ctx).awaitResult(10_000);
		Job signed = engine.jobs().invokeOperation("v/ops/crypto/jwt-sign",
			Maps.of(Fields.SEED, "s/made-up", "claims", Maps.of("sub", "made-up")), ctx);
		AString token = RT.ensureString(RT.getIn(signed.awaitResult(10_000), Fields.TOKEN));
		assertEquals(Fields.HIDDEN, RT.getIn(signed.getData(), Fields.OUTPUT, Fields.TOKEN));
		Job decoded = engine.jobs().invokeOperation("v/ops/crypto/jwt-decode", Maps.of(Fields.TOKEN, token), ctx);
		assertNotEquals(Fields.HIDDEN, RT.getIn(decoded.awaitResult(10_000), "signature"));
		assertEquals(Fields.HIDDEN, RT.getIn(decoded.getData(), Fields.OUTPUT, "signature"));
	}

	/** A reference stays in the record, to say which secret was used; a literal given for one doesn't, nor does the error repeat it. */
	@Test void aRecordKeepsReferencesOnly(TestInfo info) {
		Engine engine = TestServer.ENGINE;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		ACell url = Strings.create(TestServer.BASE_URL);
		AMap<AString, AMap<AString, ACell>> calls = Maps.of(
			"v/ops/http/get", Maps.of("url", url, "bearerSecret", "%s"),
			"v/ops/http/post", Maps.of("url", url, "secretHeaders", Maps.of("X-Plain", "%s")),
			"v/ops/a2a/raw/agent-card", Maps.of("url", url, "bearerSecret", "%s"),
			"v/ops/a2a/import-agent", Maps.of(Fields.NAME, "made-up", "url", url, "auth", Maps.of("kind", "bearer", "secret", "%s")),
			"v/ops/mcp/tools-list", Maps.of(Fields.SERVER, url, "bearerSecret", "%s"),
			"v/ops/mcp/add-server", Maps.of(Fields.NAME, "made-up", Fields.SERVER, url, "auth", "%s"),
			"v/ops/convex/sign", Maps.of(Fields.SEED, "%s", Fields.VALUE, "0x00"),
			"v/ops/crypto/public-key", Maps.of(Fields.SEED, "%s"),
			"v/ops/crypto/derive-key", Maps.of("mnemonic", "%s", "passphraseSecret", "%s", Fields.NAME, "made-up"),
			"v/ops/crypto/jwt-verify", Maps.of("tokenSecret", "%s"));
		for (var call : calls.entrySet()) {
			String operation = call.getKey().toString(), input = JSON.print(call.getValue()).toString();
			AMap<AString, ACell> record = failed(engine, operation, JSON.parse(input.replace("%s", LITERAL)), ctx);
			assertFalse(record.toString().contains(LITERAL), operation + ": " + record);
			ACell given = JSON.parse(input.replace("%s", "s/NOT_STORED"));
			record = failed(engine, operation, given, ctx);
			if (!operation.contains("/raw/")) assertEquals(given, record.get(Fields.INPUT), operation);
		}
	}

	/** Nor does the record or the error keep a literal from input of the wrong shape. */
	@Test void misshapenInputIsNotRecorded(TestInfo info) {
		Engine engine = TestServer.ENGINE;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		ACell url = Strings.create(TestServer.BASE_URL);
		ACell list = Vectors.of(Maps.of(Fields.NAME, "X", Fields.VALUE, LITERAL));
		for (ACell input : List.<ACell>of(Maps.of("url", url, "secretHeaders", list), Maps.of("url", url, "headers", list),
				Maps.of("url", url, "headers", Maps.of("Authorization", Vectors.of(LITERAL))),
				Maps.of("url", url, "headers", Maps.of("Authorization", LITERAL + "\n")),
				Strings.create("{\"bearerSecret\":\"" + LITERAL + "\"}"))) {
			AMap<AString, ACell> direct = failed(engine, "v/ops/http/get", input, ctx);
			assertFalse(direct.get(Fields.ERROR).toString().contains("unexpected"), direct.toString());
			assertThrows(RuntimeException.class, () -> engine.jobs().invokeOperation("v/ops/grid/run",
				Maps.of(Fields.OPERATION, "v/ops/http/get", Fields.INPUT, input), ctx).awaitResult(20_000));
		}
		Jobs jobs = engine.getVenueState().users().user(ctx.getUserDID()).jobs();
		assertEquals(15, jobs.getAll().count(), "each call's, and those of the calls grid:run made");
		for (var job : jobs.getAll().entrySet()) {
			String record = jobs.getRecord(job.getKey()).toString();
			assertFalse(record.contains(LITERAL), record);
		}
	}

	/** Of request and response headers, the record keeps those whose names don't suggest a credential; the caller gets all. */
	@Test void credentialHeadersAreNotRecorded(TestInfo info) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			exchange.getResponseHeaders().set("Set-Cookie", "session=" + exchange.getRequestHeaders().getFirst("X-Api-Key"));
			exchange.getResponseHeaders().set("X-Plain", "shown");
			exchange.sendResponseHeaders(204, -1);
			exchange.close();
		});
		server.start();
		try {
			Engine engine = TestServer.ENGINE;
			RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
			AMap<AString, ACell> get = Maps.of("url", "http://localhost:" + server.getAddress().getPort() + "/",
				"headers", Maps.of("authorization", "Bearer " + LITERAL, "X-Api-Key", LITERAL, "Accept", "text/plain"));
			AMap<AString, ACell> wrapped = Maps.of(Fields.OPERATION, "v/ops/http/get", Fields.INPUT, get);
			for (boolean wrapper : new boolean[] {false, true}) {
				Job job = engine.jobs().invokeOperation(wrapper ? "v/ops/grid/run" : "v/ops/http/get", wrapper ? wrapped : get, ctx);
				assertEquals("session=" + LITERAL, header(job.awaitResult(20_000), "set-cookie").toString());
				AMap<AString, ACell> record = record(engine, job, ctx);
				assertFalse(record.toString().contains(LITERAL), record.toString());
				ACell sent = wrapper ? RT.getIn(record, Fields.INPUT, Fields.INPUT) : record.get(Fields.INPUT);
				assertEquals(Maps.of("authorization", Fields.HIDDEN, "X-Api-Key", Fields.HIDDEN, "Accept", "text/plain"),
					RT.getIn(sent, Fields.HEADERS));
				assertEquals(Fields.HIDDEN, header(record.get(Fields.OUTPUT), "set-cookie"));
				assertEquals("shown", header(record.get(Fields.OUTPUT), "x-plain").toString());
			}
		} finally {
			server.stop(0);
		}
	}

	private static ACell header(ACell output, String name) {
		return RT.getIn(output, Fields.HEADERS, name);
	}

	private static AMap<AString, ACell> record(Engine engine, Job job, RequestContext ctx) {
		return engine.getVenueState().users().user(ctx.getUserDID()).jobs().getRecord(job.getID());
	}

	/** The record of a call that fails, whether at once or later. */
	private static AMap<AString, ACell> failed(Engine engine, String operation, ACell input, RequestContext ctx) {
		assertThrows(RuntimeException.class, () -> engine.jobs().invokeOperation(operation, input, ctx).awaitResult(20_000), operation);
		Jobs jobs = engine.getVenueState().users().user(ctx.getUserDID()).jobs();
		AMap<AString, ACell> record = jobs.getRecord(jobs.getAll().entryAt(jobs.getAll().count() - 1).getKey());
		assertEquals(Status.FAILED, record.get(Fields.STATUS), operation);
		assertTrue(record.get(Fields.OP).toString().endsWith(operation), operation);
		return record;
	}

	private static void assertHidden(Engine engine, String operation, ACell input, AString field, RequestContext ctx) {
		AMap<AString, ACell> record = failed(engine, operation, input, ctx);
		assertEquals(Fields.HIDDEN, RT.getIn(record, Fields.INPUT, field), operation);
		assertFalse(record.toString().contains(LITERAL), operation + ": " + record);
	}
}
