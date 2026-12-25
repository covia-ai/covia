package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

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
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * Every bundled operation, those of the optional modules included, declares in
 * {@code operation.secretFields} the inputs and outputs that are secrets
 * (ADAPTERS.md, Operation metadata).
 */
public class SecretFieldsTest {
	/** Names that say a field holds a secret, or a reference to one. */
	private static final Pattern SECRET = Pattern.compile(
		"seed|mnemonic|phrase|passw|token|secret|bearer|credential|private|api_?key|^auth$|^values$|^manifest$", Pattern.CASE_INSENSITIVE);
	/** Names a reference to a stored secret goes by, which a record keeps to say which one was used. */
	private static final Set<String> REFERENCES = Set.of("secret", "bearerSecret", "tokenSecret", "passphraseSecret", "secretHeaders");
	/** Fields that hold no secret despite their names. */
	private static final Set<String> NOT_SECRET = Set.of(
		// Counts, and listings that show none
		"agent:summarise tokens", "goaltree:chat tokens", "llmagent:chat tokens", "langchain:anthropic maxTokens",
		"langchain:anthropic tokens", "token:list tokens", "mcp:token:list tokens", "crypto:list-keys mnemonics",
		"user:export secrets",
		// Data of any kind
		"covia:list values", "covia:slice values", "json:merge values",
		// A map with a reference
		"a2a:importAgent auth",
		// A grant, of use only to the audience it names
		"ucan:issue token", "ucan:verify token");

	/** Of the {@code crypto} operations, whose records name the key each used: they take a reference and nothing else. */
	private static final Set<String> CRYPTO_REFERENCES = Set.of("seed", "mnemonic");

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
		assertEquals(List.of(), undeclared, "declare these in secretFields, or say here why they hold no secret");
	}

	private static void check(ACell operation, List<String> undeclared) {
		AVector<ACell> declared = RT.ensureVector(RT.getIn(operation, Fields.SECRET_FIELDS));
		if (declared == null) declared = Vectors.empty();
		for (AString side : List.of(Fields.INPUT, Fields.OUTPUT)) {
			AMap<AString, ACell> fields = RT.ensureMap(RT.getIn(operation, side, Fields.PROPERTIES));
			if (fields == null) continue;
			for (AString field : fields.getKeys()) {
				String name = field.toString();
				String named = RT.getIn(operation, Fields.ADAPTER) + " " + name;
				if (SECRET.matcher(name).find() && !declared.contains(field)
						&& !REFERENCES.contains(name) && !NOT_SECRET.contains(named)
						&& !(named.startsWith("crypto:") && CRYPTO_REFERENCES.contains(name))) undeclared.add(named);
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

	private static void assertHidden(Engine engine, String operation, ACell input, AString field, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(operation, input, ctx);
		assertThrows(JobFailedException.class, () -> job.awaitResult(20_000), operation);
		AMap<AString, ACell> record = engine.getVenueState().users().user(ctx.getUserDID()).jobs().getRecord(job.getID());
		assertEquals(Fields.HIDDEN, RT.getIn(record, Fields.INPUT, field), operation);
		assertFalse(record.toString().contains(LITERAL), operation + ": " + record);
	}
}
