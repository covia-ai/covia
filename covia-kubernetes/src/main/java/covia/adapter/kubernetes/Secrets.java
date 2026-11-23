package covia.adapter.kubernetes;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.regex.Pattern;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;

/**
 * Values {@code kubernetes:secret} generates inside the venue, so no model
 * sees them, and what it may say about a key without showing its value.
 */
final class Secrets {
	private Secrets() {}

	static final String PASSWORD = "password";
	static final String TOKEN = "token";
	static final String ED25519_SEED = "ed25519-seed";
	/** The kinds of value {@code generate} makes. */
	static final List<String> KINDS = List.of(PASSWORD, TOKEN, ED25519_SEED);

	/** A Secret key, as Kubernetes allows it. */
	static final Pattern KEY = Pattern.compile("[-._a-zA-Z0-9]{1,253}");

	static final AString BYTES = Strings.intern("bytes");
	static final AString SOURCE = Strings.intern("source");
	static final AString ACCOUNT_KEY = Strings.intern("accountKey");
	static final AString DID = Strings.intern("did");
	static final AString NOTE = Strings.intern("note");

	/** What a key asked to be a seed says when the value already there is not one. */
	public static final String NOT_A_SEED = "The value already here is not an Ed25519 seed; rotate this key to make one.";

	private static final String ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	private static final int PASSWORD_LENGTH = 32;
	private static final int TOKEN_BYTES = 32;
	private static final SecureRandom RANDOM = new SecureRandom();

	/**
	 * A new value of {@code kind}: a 32-character alphanumeric password, 32
	 * random bytes as hex, or an Ed25519 seed as hex (the form a venue's
	 * {@code seed} setting and {@code crypto:generate-key} use).
	 */
	static byte[] generate(String kind) {
		String value = switch (kind) {
			case PASSWORD -> {
				StringBuilder sb = new StringBuilder(PASSWORD_LENGTH);
				for (int i = 0; i < PASSWORD_LENGTH; i++) sb.append(ALPHANUMERIC.charAt(RANDOM.nextInt(ALPHANUMERIC.length())));
				yield sb.toString();
			}
			case TOKEN -> {
				byte[] bytes = new byte[TOKEN_BYTES];
				RANDOM.nextBytes(bytes);
				yield Blob.wrap(bytes).toHexString();
			}
			case ED25519_SEED -> AKeyPair.generate().getSeed().toHexString();
			default -> throw new IllegalArgumentException("no generator for " + kind);
		};
		return value.getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * What may be said about a key: its size, where its value came from, and
	 * for an Ed25519 seed the public key and {@code did:key} it identifies.
	 */
	static AMap<AString, ACell> describe(byte[] value, String source, String kind) {
		AMap<AString, ACell> out = Maps.of(BYTES, CVMLong.create(value.length), SOURCE, Strings.create(source));
		if (ED25519_SEED.equals(kind)) {
			AKeyPair key = seedKeyPair(value);
			out = key == null ? out.assoc(NOTE, Strings.create(NOT_A_SEED))
				: out.assoc(ACCOUNT_KEY, key.getAccountKey()).assoc(DID, UCAN.toDIDKey(key.getAccountKey()));
		}
		return out;
	}

	/** The key pair a stored hex seed makes, or null when the value is not one. */
	static AKeyPair seedKeyPair(byte[] value) {
		String hex = new String(value, StandardCharsets.UTF_8).trim();
		if (hex.startsWith("0x")) hex = hex.substring(2);
		if (!hex.matches("[0-9a-fA-F]{64}")) return null;
		return AKeyPair.create(Blob.fromHex(hex));
	}
}
