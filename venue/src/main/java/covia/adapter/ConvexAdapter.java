package covia.adapter;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.Convex;
import convex.core.Constants;
import convex.core.ErrorCodes;
import convex.core.cpos.CPoSConstants;
import convex.core.cvm.CVMEncoder;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.ABlob;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.ParseException;
import convex.core.exceptions.PartialMessageException;
import convex.core.lang.RT;
import convex.core.lang.Reader;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.ASignature;
import convex.core.cvm.Address;
import convex.net.Transports;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.utils.SettingPaths;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Adapter for interacting with the Convex network.
 *
 * Provides network queries and transactions plus local CAD3 encoding, decoding,
 * Ed25519 key generation and signing. Private seeds remain in the caller's
 * encrypted secret store.
 *
 * <p><b>Peers.</b> Queries and transactions go to the operator's peer
 * ({@code adapters.convex.peer}, default {@value #DEFAULT_PEER}). The operator
 * can select {@code local} to use the venue's embedded peer. A call that
 * names another peer, in its input or its operation's metadata, asks the venue
 * to relay: refused unless the operator sets {@code adapters.convex.anyPeer},
 * and then the peer's host passes the venue's outbound address guard
 * ({@link Engine#requireSafeHost}).</p>
 *
 * <p><b>Timeout.</b> A remote query or a transaction waits for its peer's result
 * through the Convex client's own timeout ({@code adapters.convex.timeoutMillis},
 * default the client's {@value #DEFAULT_TIMEOUT_MILLIS} ms); no result in time
 * is Convex's {@code TIMEOUT} result. The client bounds connecting itself.
 * An in-process query runs synchronously under the CVM juice limit.</p>
 */
public class ConvexAdapter extends AAdapter {

	private static final Logger log = LoggerFactory.getLogger(ConvexAdapter.class);

	// Operator configuration keys (adapters.convex.*)
	static final AString K_PEER = Fields.PEER;
	static final AString K_ANY_PEER = Strings.intern("anyPeer");
	static final AString K_TIMEOUT_MILLIS = Strings.intern("timeoutMillis");
	private static final Set<AString> SETTINGS = Set.of(Config.ENABLED, K_PEER, K_ANY_PEER, K_TIMEOUT_MILLIS);

	/** The peer a venue talks to when its operator names none. */
	public static final String DEFAULT_PEER = "peer.convex.live:18888";

	private static final AString LOCAL = Strings.intern("local");
	private static final URI EMBEDDED = URI.create("local:embedded");
	static final String LOCAL_NOT_SELECTED = "The embedded ledger is not selected. Ask the operator to check adapters.convex.peer before using local";

	/** How long a call waits for its peer's result when the operator sets no timeoutMillis: the Convex client's default. */
	public static final long DEFAULT_TIMEOUT_MILLIS = convex.peer.Config.DEFAULT_CLIENT_TIMEOUT;

	/** Why a timeoutMillis setting that is not a positive whole number is refused. */
	public static final String TIMEOUT_NOT_POSITIVE = "adapters.convex.timeoutMillis must be a positive whole number of milliseconds";

	/** Why a call naming another peer is refused while relaying is off. */
	public static final String OTHER_PEER =
		"is not this venue's Convex peer, and the operator has not enabled relaying to other peers (adapters.convex.anyPeer). Confirm the intended network before omitting peer to use the venue default";

	/** Why a peer value is refused before any policy applies. */
	public static final String NOT_A_PEER = "must be local or a Convex peer endpoint: host:port, tcp://host:port or tls://host:port";

	/** Why a call fails when no connection to its peer opens; the peer follows. */
	public static final String PEER_UNREACHABLE = "No request was sent. Check the endpoint and peer availability with the operator. Could not connect to ";

	/** The {@code errorCode} of a call refused its peer, or that never reached it, so nothing was submitted. */
	public static final String NOT_SENT = "convex:not-sent";

	/** Why a call ends when its thread is interrupted while it waits on its peer; the peer follows. */
	public static final String INTERRUPTED = "Interrupted waiting for the Convex peer ";

	/** Why an anyPeer setting that is not a boolean is refused. */
	public static final String ANY_PEER_NOT_BOOLEAN = "adapters.convex.anyPeer must be a boolean";

	/** Why an operation this adapter does not have is refused; its name follows. */
	public static final String UNSUPPORTED_OPERATION = "Unsupported Convex operation: ";

	/** The operator's settings, replaced whole on every {@link #configure}. */
	private record Settings(URI peer, boolean anyPeer, long timeoutMillis) {}

	private volatile Settings settings = new Settings(
		peerEndpoint(Strings.create(DEFAULT_PEER), "adapters.convex.peer"), false, DEFAULT_TIMEOUT_MILLIS);

	private static final AString K_ACCOUNT_KEY = Strings.intern("accountKey");
	private static final AString K_ENCODING = Strings.intern("encoding");
	private static final AString K_SECRET = Strings.intern("secret");
	private static final AString K_SIGNATURE = Strings.intern("signature");

	private Hash QUERY_OPERATION;
	private Hash TRANSACT_OPERATION;
	private Hash GENERATE_KEY_OPERATION;
	private Hash SIGN_OPERATION;
	private Hash DECODE_CAD3_OPERATION;
	private Hash ENCODE_CAD3_OPERATION;

	@Override
	public String getName() {
		return "convex";
	}

	@Override
	public String getDescription() {
		return "Query the Convex ledger, submit signed transactions and convert CAD3 data. Load the convex skill for examples.";
	}

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			String unknown = SettingPaths.unknown("adapters.convex", config, SETTINGS);
			if (unknown != null) throw new ConfigurationException(unknown);
		}
		ACell rawPeer = config.get(K_PEER);
		URI peer;
		try {
			peer = peerEndpoint((rawPeer != null) ? rawPeer : Strings.create(DEFAULT_PEER), "adapters.convex.peer");
		} catch (InvalidInputException e) {
			throw new ConfigurationException(e.getMessage(), e);
		}
		ACell rawAny = config.get(K_ANY_PEER);
		if (rawAny != null && !(rawAny instanceof CVMBool)) {
			throw new ConfigurationException(ANY_PEER_NOT_BOOLEAN);
		}
		ACell rawTimeout = config.get(K_TIMEOUT_MILLIS);
		long timeout = DEFAULT_TIMEOUT_MILLIS;
		if (rawTimeout != null) {
			CVMLong millis = RT.ensureLong(rawTimeout);
			if (millis == null || millis.longValue() < 1) {
				throw new ConfigurationException(TIMEOUT_NOT_POSITIVE);
			}
			timeout = millis.longValue();
		}
		settings = new Settings(peer, CVMBool.TRUE.equals(rawAny), timeout);
	}

	@Override
	protected void installAssets() {
		// The entry point is at its family path and the root mirror; it opens
		// the family, one skill per subject (SKILLS.md §4.2).
		installSkill("root/convex", "/skills/convex.json");
		for (String skill : new String[] {"convex", "convex-accounts", "convex-lisp", "convex-contracts",
				"convex-trust", "cns", "convex-costs", "cpos-consensus", "cad3-data", "protonet",
				"convex-ecosystem", "convex-lattice"}) {
			installSkill("convex/" + skill, "/skills/" + skill + ".json");
		}
		QUERY_OPERATION        = installAsset("convex/query",        "/adapters/convex/query.json");
		TRANSACT_OPERATION     = installAsset("convex/transact",     "/adapters/convex/transact.json");
		GENERATE_KEY_OPERATION = installAsset("convex/generate-key", "/adapters/convex/generateKey.json");
		SIGN_OPERATION         = installAsset("convex/sign",         "/adapters/convex/sign.json");
		DECODE_CAD3_OPERATION  = installAsset("convex/decode-cad3",  "/adapters/convex/decodeCad3.json");
		ENCODE_CAD3_OPERATION  = installAsset("convex/encode-cad3",  "/adapters/convex/encodeCad3.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String op = getSubOperation(meta);
		return switch (op) {
			case "query" -> invokeQuery(ctx, meta, input);
			case "transact" -> invokeTransact(ctx, meta, input);
			case "generate-key" -> CompletableFuture.supplyAsync(
				() -> generateKey(ctx, input), VIRTUAL_EXECUTOR);
			case "sign" -> CompletableFuture.supplyAsync(
				() -> sign(ctx, input), VIRTUAL_EXECUTOR);
			case "decode-cad3" -> CompletableFuture.supplyAsync(
				() -> decodeCAD3(input), VIRTUAL_EXECUTOR);
			case "encode-cad3" -> CompletableFuture.supplyAsync(
				() -> encodeCAD3(input), VIRTUAL_EXECUTOR);
			default -> CompletableFuture.failedFuture(
				new UnsupportedException(UNSUPPORTED_OPERATION + op));
		};
	}

	private CompletableFuture<ACell> invokeQuery(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		final Query request;
		try {
			request = query(input);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
		return withConvexClient(ctx, meta, input, null, convex -> convex.querySync(request.code(), request.address()));
	}

	private CompletableFuture<ACell> invokeTransact(RequestContext ctx,
			AMap<AString, ACell> meta, ACell input) {
		final Transaction request;
		try {
			request = transaction(ctx, input);
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
		return withConvexClient(ctx, meta, input, request, convex -> convex.transactSync(request.code()));
	}

	private record Query(Address address, ACell code) {}
	private record Transaction(Address address, AKeyPair keyPair, ACell code) {}

	/** Why a query or transaction without its source is refused. */
	public static final String NO_SOURCE = "Give source as a string containing one Convex Lisp expression, e.g. (+ 20 22)";

	/** Why a source that does not read as one Convex Lisp form is refused; the reader's reason follows. */
	public static final String UNREADABLE_SOURCE = "Give one Convex Lisp expression in source. Check brackets and quotes, remove Markdown fences and combine steps with (do ...). Reader error: ";

	/** Why an address that names no account, or a transaction without one, is refused. */
	public static final String NOT_AN_ADDRESS = "Give address as a Convex account number, e.g. #13. For a transaction use the sender here and put the recipient in source";

	/** A query without an address is sent without one: Convex runs it as the genesis account, and a query changes nothing either way. */
	private Query query(ACell input) {
		return new Query(address(input), readSource(input));
	}

	private Transaction transaction(RequestContext ctx, ACell input) {
		Address address = address(input);
		if (address == null) throw new InvalidInputException(NOT_AN_ADDRESS);
		ACell code = readSource(input);
		return new Transaction(address, transactionKeyPair(ctx, input), code);
	}

	/** The account a call's {@code address} names, or null when it gives none. */
	private static Address address(ACell input) {
		ACell named = RT.getIn(input, Fields.ADDRESS);
		if (named == null) return null;
		Address address = Address.parse(named);
		if (address == null) throw new InvalidInputException(NOT_AN_ADDRESS);
		return address;
	}

	/**
	 * The form a call's {@code source} reads as. A source of {@code nil} reads
	 * as null, the nil form, and is sent like any other; Convex's reader itself
	 * refuses empty, blank and malformed text.
	 */
	private static ACell readSource(ACell input) {
		AString source = RT.ensureString(RT.getIn(input, Fields.SOURCE));
		if (source == null) throw new InvalidInputException(NO_SOURCE);
		try {
			return Reader.read(source);
		} catch (ParseException e) {
			throw new InvalidInputException(UNREADABLE_SOURCE + e.getMessage(), e);
		}
	}

	static final AString K_HINT = Strings.intern("hint");
	static final String CHECK_OUTCOME = "Do not resubmit automatically. Check the intended effect on the same ledger first.";
	static final String UNKNOWN_OUTCOME = "The transaction may still take effect. " + CHECK_OUTCOME;
	static final String QUERY_INTERRUPTED = "The read-only query can be repeated once the peer is available.";
	static final String CHECK_FAILURE = "Check the returned value, any info.trace and the called program's rules.";
	private static final Set<Keyword> CONNECTION_ERRORS = Set.of(ErrorCodes.TIMEOUT, ErrorCodes.IO,
		ErrorCodes.CONNECT, ErrorCodes.CLOSED, ErrorCodes.INTERRUPTED, ErrorCodes.PEER);
	private static final Map<Keyword, String> REPAIRS = Map.ofEntries(
		Map.entry(ErrorCodes.UNDECLARED, "Check the name and scope. Bind temporary names in the same query with let. Earlier queries save nothing."),
		Map.entry(ErrorCodes.ARITY, "Check the function's expected argument count and order."),
		Map.entry(ErrorCodes.COMPILE, "Check the failing expression in info.trace. Test a smaller form with query and check the binding syntax."),
		Map.entry(ErrorCodes.EXPAND, "Check macro arguments and quoting. Try the smallest failing expression with query."),
		Map.entry(ErrorCodes.STATE, "Query the current state of the target. Check the operation's preconditions before changing anything."),
		Map.entry(ErrorCodes.CAST, "Check argument types in source. #123 is an address, 123 a number and \"123\" text."),
		Map.entry(ErrorCodes.NOBODY, "Check the network and account numbers. Query (account? #123) with the actual number and omit address."),
		Map.entry(ErrorCodes.TRUST, "Check the on-chain caller and controller. Ask the controller for authorisation."),
		Map.entry(ErrorCodes.SIGNATURE, "Compare the signer's public key with (:key (account #123)) using the actual sender number."),
		Map.entry(ErrorCodes.SEQUENCE, "Check outstanding transactions from this account and query its current sequence. The client selects the sequence."),
		Map.entry(ErrorCodes.FUNDS, "Check balances, units and fees. Native amounts use integer copper. Tokens have their own precision."),
		Map.entry(ErrorCodes.JUICE, "The computation exceeded its budget. Preview a smaller computation with query."),
		Map.entry(ErrorCodes.MEMORY, "Check the account's memory allowance and reduce the state being stored."));

	private static final AString CUSTOM_ERROR = Strings.intern("CUSTOM");

	/** Advice is local and never interpolates actor-supplied text. */
	static ACell resultCell(Result result, boolean transaction) {
		if (!result.isError()) return RT.cvm(result.toJSON());
		ACell code = result.getErrorCode();
		// CVM fail accepts any non-nil code. Convex 0.8.21 Result.toJSON requires a name.
		if (RT.name(code) == null) {
			AString printed = RT.print(code);
			result = Result.fromData(result.assoc(Keywords.ERROR, printed == null ? CUSTOM_ERROR : printed));
		}
		AMap<AString, ACell> answer = RT.ensureMap(RT.cvm(result.toJSON()));
		String hint;
		if (CONNECTION_ERRORS.contains(code)) {
			hint = transaction ? UNKNOWN_OUTCOME : QUERY_INTERRUPTED;
		} else {
			hint = REPAIRS.get(code);
			if (hint == null) {
				String description = code instanceof Keyword keyword ? ErrorCodes.getDescription(keyword) : null;
				hint = description == null ? CHECK_FAILURE : description + ". " + CHECK_FAILURE;
			}
			if (transaction) hint += " " + CHECK_OUTCOME;
		}
		return answer.assoc(K_HINT, Strings.create(hint));
	}

	public static final String NAME_REQUIRED = "Give the new seed a secret name, e.g. CONVEX_SIGNER. Use crypto:generate-key for new keys";
	public static final String OVERWRITE_NOT_BOOLEAN = "overwrite must be a boolean";
	public static final String MESSAGE_REQUIRED = "Give message as a string. For crypto:sign use data and set encoding explicitly";
	public static final String SIGN_ENCODING = "encoding must be 'utf8' or 'hex'";

	private ACell generateKey(RequestContext ctx, ACell input) {
		AString name = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (name == null || name.toString().isBlank()) {
			throw new InvalidInputException(NAME_REQUIRED);
		}
		ACell overwriteValue = RT.getIn(input, Fields.OVERWRITE);
		if (overwriteValue != null && !(overwriteValue instanceof CVMBool)) {
			throw new InvalidInputException(OVERWRITE_NOT_BOOLEAN);
		}

		AKeyPair keyPair = AKeyPair.generate();
		SecretAdapter.storeSecret(engine, ctx, name,
			Strings.create(keyPair.getSeed().toHexString()),
			CVMBool.TRUE.equals(overwriteValue));
		return Maps.of(
			K_SECRET, Strings.create("s/" + name),
			K_ACCOUNT_KEY, Strings.create(keyPair.getAccountKey().toHexString()));
	}

	private ACell sign(RequestContext ctx, ACell input) {
		AString message = RT.ensureString(RT.getIn(input, Fields.MESSAGE));
		if (message == null) throw new InvalidInputException(MESSAGE_REQUIRED);
		ACell encodingValue = RT.getIn(input, K_ENCODING);
		if (encodingValue != null && !(encodingValue instanceof AString)) throw new InvalidInputException(SIGN_ENCODING);
		String encoding = (encodingValue != null) ? encodingValue.toString() : "utf8";
		Blob bytes = switch (encoding) {
			case "utf8" -> Blob.wrap(message.toString().getBytes(StandardCharsets.UTF_8));
			case "hex" -> parseBlob(message, "message");
			default -> throw new InvalidInputException(SIGN_ENCODING);
		};
		AKeyPair keyPair = resolveKeyPair(ctx, input, true);
		ASignature signature = keyPair.sign(bytes);
		return Maps.of(
			K_ACCOUNT_KEY, Strings.create(keyPair.getAccountKey().toHexString()),
			K_SIGNATURE, Strings.create(signature.toHexString()));
	}

	public static final String CAD3_TOO_LARGE = "CAD3 encoding exceeds the maximum message size of "
		+ CPoSConstants.MAX_MESSAGE_LENGTH + " bytes";
	public static final String NOT_CAD3 = "Give encoding as the complete hexadecimal CAD3 message returned by encode-cad3, including all child cells";
	/** Why an encoding that refers to a cell it does not carry is refused; the cell's hash follows. */
	public static final String CAD3_INCOMPLETE = "Request the full CAD3 message from the sender. Missing referenced cell ";
	/** Why an encoding Convex cannot decode is refused; Convex's reason follows. */
	public static final String CAD3_INVALID = "Check that encoding contains a complete CAD3 message. Decoder error: ";
	public static final String NO_VALUE = "Give the data in value, e.g. {\"value\":42}. Use null for nil";
	public static final String NO_ROUND_TRIP = "CAD3 value did not round-trip exactly";
	public static final String VALUE_TOO_LARGE = "Value exceeds the maximum complete CAD3 message size";

	private ACell decodeCAD3(ACell input) {
		ACell supplied = RT.getIn(input, K_ENCODING);
		if (supplied instanceof AString text
				&& text.count() > (CPoSConstants.MAX_MESSAGE_LENGTH * 2L + 2L)) {
			throw new InvalidInputException(CAD3_TOO_LARGE);
		}
		ABlob parsed = Blobs.parse(supplied);
		if (parsed == null) {
			throw new InvalidInputException(NOT_CAD3);
		}
		if (parsed.count() > CPoSConstants.MAX_MESSAGE_LENGTH) {
			throw new InvalidInputException(CAD3_TOO_LARGE);
		}
		try {
			// Storeless multi-cell decoding is deliberate: every referenced child must
			// be carried by this encoding rather than resolved from ambient venue state.
			return CVMEncoder.INSTANCE.decodeMultiCell(parsed.toFlatBlob());
		} catch (PartialMessageException e) {
			throw new InvalidInputException(CAD3_INCOMPLETE + e.getMissingHash(), e);
		} catch (BadFormatException e) {
			throw new InvalidInputException(CAD3_INVALID + e.getMessage(), e);
		}
	}

	private ACell encodeCAD3(ACell input) {
		if (!(input instanceof AMap<?, ?> map) || !map.containsKey(Fields.VALUE)) {
			throw new InvalidInputException(NO_VALUE);
		}
		ACell value = map.get(Fields.VALUE);
		Blob encoding = Format.encodeMultiCell(value, true);
		try {
			// Format's size limit may stop traversal before every branch is included.
			// Never return a purported complete encoding that cannot stand alone.
			ACell roundTrip = CVMEncoder.INSTANCE.decodeMultiCell(encoding);
			if (!Cells.equals(value, roundTrip)) {
				throw new InvalidInputException(NO_ROUND_TRIP);
			}
		} catch (PartialMessageException e) {
			throw new InvalidInputException(VALUE_TOO_LARGE, e);
		} catch (BadFormatException e) {
			throw new IllegalStateException("Generated invalid CAD3 encoding", e);
		}
		return Maps.of(K_ENCODING, Strings.create("0x" + encoding.toHexString()));
	}

	public static final String KEY_OR_SEED = "Choose one signer. Give key for a held key or seed for an s/<name> reference. Remove the other field";

	/** Why a transaction with neither a seed nor a key is refused. */
	public static final String NO_SIGNER = "Give key with the sender's held did:key (requires key/sign/convex) or seed with an s/<name> reference. Never paste a private seed";

	/** Why a signing call without a seed is refused. */
	public static final String NO_SEED = "seed is required: an s/<name> secret reference holding an Ed25519 seed";

	/** Why a seed reference that resolves to no secret is refused; the reference follows. */
	public static final String SEED_UNAVAILABLE = "Check the secret name and access with its owner. No seed was available at ";

	public static final String SEED_REF_REQUIRED = "seed must be an s/<name> secret reference";
	public static final String WRONG_SEED_LENGTH = "Check that the referenced secret holds an Ed25519 seed of exactly " + AKeyPair.SEED_LENGTH + " bytes";

	/** Why a value that is not hexadecimal is refused; follows the field's name. */
	public static final String NOT_HEX = "must represent bytes in hexadecimal, two digits per byte";

	/** A transaction's signer: a held {@code key}, used under {@code key/sign/convex}, or its {@code seed}. */
	private AKeyPair transactionKeyPair(RequestContext ctx, ACell input) {
		ACell key = RT.getIn(input, Fields.KEY);
		ACell seed = RT.getIn(input, Fields.SEED);
		if (key == null && seed == null) throw new InvalidInputException(NO_SIGNER);
		if (key == null) return resolveKeyPair(ctx, input, false);
		if (seed != null) throw new InvalidInputException(KEY_OR_SEED);
		return CryptoAdapter.of(engine).heldKeyPair(ctx, key, covia.api.Abilities.KEY_SIGN_CONVEX);
	}

	/** Resolves a transaction/signing seed. Transactions retain literal-seed
	 * compatibility, but agent-facing signing accepts only a secret reference so
	 * raw private material never needs to enter its job input. */
	private AKeyPair resolveKeyPair(RequestContext ctx, ACell input, boolean requireSecretRef) {
		AString supplied = RT.ensureString(RT.getIn(input, Fields.SEED));
		if (supplied == null) throw new InvalidInputException(NO_SEED);
		String value = supplied.toString();
		boolean secretRef = Engine.isSecretRef(value);
		if (requireSecretRef && !secretRef) {
			throw new InvalidInputException(SEED_REF_REQUIRED);
		}
		if (secretRef) {
			String resolved = engine.resolveSecret(value, ctx);
			if (resolved == null) throw new NotFoundException(SEED_UNAVAILABLE + value, value);
			value = resolved;
		}
		Blob seed = parseBlob(Strings.create(value), "seed");
		if (seed.count() != AKeyPair.SEED_LENGTH) {
			throw new InvalidInputException(WRONG_SEED_LENGTH);
		}
		return AKeyPair.create(seed);
	}

	private static Blob parseBlob(AString value, String field) {
		ABlob parsed = Blobs.parse(value);
		if (parsed == null) throw new InvalidInputException(field + " " + NOT_HEX);
		return parsed.toFlatBlob();
	}

	/** One call on a connected client, answered by the peer's Result. */
	@FunctionalInterface
	private interface ConvexCall {
		Result call(Convex convex) throws InterruptedException;
	}

	/**
	 * Convex orders concurrent submissions on one client. Share only for the
	 * lifetime of overlapping calls with identical connection and signing
	 * settings. Each caller still resolves its own key and passes peer policy.
	 */
	private record Origin(URI endpoint, Address address, AccountKey signer, long timeout) {}
	private final Map<Origin, Client> submitting = new HashMap<>();

	private static final class Client {
		int users; // guarded by submitting
		final ReentrantLock opening = new ReentrantLock();
		Convex connection;
	}

	private Client acquire(Origin origin) {
		if (origin == null) return new Client(); // queries are uncredentialed
		synchronized (submitting) {
			Client client = submitting.computeIfAbsent(origin, key -> new Client());
			client.users++;
			return client;
		}
	}

	private void release(Origin origin, Client client) {
		if (origin != null) {
			synchronized (submitting) {
				if (--client.users > 0) return;
				submitting.remove(origin);
			}
		}
		closeQuietly(client.connection);
	}

	/** Only opening the client is serialised. Convex handles sequencing and waiting for replies. */
	private Convex open(Client client, URI endpoint, long timeout, Transaction tx) throws InterruptedException {
		client.opening.lockInterruptibly();
		try {
			if (client.connection == null) {
				Convex convex = connect(endpoint);
				convex.setTimeout(timeout);
				if (tx != null) convex.setAddress(tx.address(), tx.keyPair());
				client.connection = convex;
			}
			return client.connection;
		} finally {
			client.opening.unlock();
		}
	}

	/**
	 * Interrupting transactSync withdraws work still queued on the Convex
	 * client. Once sent, a cancellation or timeout leaves the outcome unknown.
	 * Never replay a transaction here.
	 */
	private CompletableFuture<ACell> withConvexClient(RequestContext ctx, AMap<AString, ACell> meta, ACell input,
			Transaction tx, ConvexCall action) {
		CompletableFuture<ACell> pending = new CompletableFuture<>();
		Settings s = settings;
		Future<?> worker = VIRTUAL_EXECUTOR.submit(() -> {
			try {
				URI endpoint;
				try {
					endpoint = permittedPeer(s, ctx, meta, input);
				} catch (CoviaException refused) {
					throw (refused.failureCode() == null) ? refused.recording(NOT_SENT, null) : refused;
				}
				Origin origin = tx == null ? null : new Origin(endpoint, tx.address(),
					tx.keyPair().getAccountKey(), s.timeoutMillis());
				Client client = acquire(origin);
				Result result;
				try {
					Convex convex = open(client, endpoint, s.timeoutMillis(), tx);
					// Connecting can finish even after an interrupt (e.g. a local peer's monitor).
					if (pending.isCancelled() || Thread.currentThread().isInterrupted()
							|| (ctx != null && ctx.getJob() != null && ctx.getJob().isFinished())) {
						throw new CancellationException(INTERRUPTED + endpoint);
					}
					result = action.call(convex);
				} finally {
					release(origin, client);
				}
				pending.complete(resultCell(result, tx != null));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				pending.cancel(false);
			} catch (Throwable t) {
				pending.completeExceptionally(t);
			}
		});
		pending.whenComplete((value, failure) -> {
			if (pending.isCancelled()) worker.cancel(true);
		});
		return pending;
	}

	/** A client connected to the endpoint. The Convex client bounds the attempt itself. */
	Convex connect(URI endpoint) throws InterruptedException {
		if (EMBEDDED.equals(endpoint)) {
			if (engine.getAdapter(ConvexPeerAdapter.NAME) instanceof ConvexPeerAdapter peer) return peer.connect();
			throw new UnavailableException(ConvexPeerAdapter.NOT_RUNNING).recording(NOT_SENT, null);
		}
		try {
			return Convex.connect(endpoint);
		} catch (IOException | TimeoutException e) {
			// The client's own text names local sockets and hosts, not the peer's answer
			throw new UnavailableException(PEER_UNREACHABLE + endpoint, e).recording(NOT_SENT, null);
		}
	}

	/**
	 * The peer this call may reach: the venue's own, unless the caller names
	 * another in its input or in its operation's metadata (operations are
	 * user-creatable assets, so both are the caller's choice). Another peer is a
	 * relay, refused unless the operator sets {@code anyPeer}; then its host
	 * passes the venue's outbound address guard like any caller-chosen target.
	 */
	private URI permittedPeer(Settings p, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		ACell named = RT.getIn(input, Fields.PEER);
		if (named == null && meta != null) named = RT.getIn(meta, Fields.OPERATION, Fields.PEER);
		if (named == null) return p.peer();
		URI target = peerEndpoint(named, "peer");
		if (target.equals(p.peer())) return target;
		if (EMBEDDED.equals(target)) throw new InvalidInputException(LOCAL_NOT_SELECTED);
		if (!p.anyPeer()) throw new InvalidInputException("Peer " + target + " " + OTHER_PEER);
		engine.requireSafeHost(ctx, target.getHost());
		return target;
	}

	/**
	 * The embedded peer selector, or a peer endpoint in one form, so two spellings of one peer compare equal:
	 * scheme {@code tcp} or {@code tls} and an explicit port ({@link URI#equals}
	 * ignores the case of scheme and host). Parsed by Convex's own
	 * {@link Transports#endpoint}, without DNS.
	 */
	static URI peerEndpoint(ACell value, String field) {
		if (LOCAL.equals(value)) return EMBEDDED;
		AString text = RT.ensureString(value);
		if (text == null) throw notAPeer(field);
		URI uri;
		try {
			uri = Transports.endpoint(text.toString());
		} catch (IllegalArgumentException e) {
			throw notAPeer(field);
		}
		String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
		if (!scheme.equals("tcp") && !scheme.equals("tls")) throw notAPeer(field);
		if ((uri.getRawPath() != null && !uri.getRawPath().isEmpty()) || uri.getRawQuery() != null) {
			throw notAPeer(field);
		}
		int port = (uri.getPort() < 0) ? Constants.DEFAULT_PEER_PORT : uri.getPort();
		try {
			return new URI(scheme, null, uri.getHost(), port, null, null, null);
		} catch (URISyntaxException e) {
			throw notAPeer(field);
		}
	}

	private static InvalidInputException notAPeer(String field) {
		return new InvalidInputException(field + " " + NOT_A_PEER);
	}

	private void closeQuietly(AutoCloseable closeable) {
		if (closeable == null) return;
		try {
			closeable.close();
		} catch (Exception e) {
			log.warn("Failed to close Convex client: {}", e.getMessage());
		}
	}

	public Hash getQueryOperation() {
		return QUERY_OPERATION;
	}

	public Hash getTransactOperation() {
		return TRANSACT_OPERATION;
	}

	public Hash getGenerateKeyOperation() {
		return GENERATE_KEY_OPERATION;
	}

	public Hash getSignOperation() {
		return SIGN_OPERATION;
	}

	public Hash getDecodeCAD3Operation() {
		return DECODE_CAD3_OPERATION;
	}

	public Hash getEncodeCAD3Operation() {
		return ENCODE_CAD3_OPERATION;
	}
}
