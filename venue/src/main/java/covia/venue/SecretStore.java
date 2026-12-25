package covia.venue;

import java.nio.charset.StandardCharsets;

import convex.core.crypto.AESGCM;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.HKDF;
import convex.core.crypto.Hashing;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.lattice.Covia;
import covia.lattice.CoviaValue;
import convex.lattice.ALatticeComponent;
import convex.lattice.MapComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.PathCursor;
import covia.api.Fields;
import covia.exception.IntegrityException;

/**
 * Per-user encrypted secret storage.
 *
 * <p>Wraps a lattice cursor at the user's {@code /s/} namespace path.
 * Secrets are encrypted with AES-256-GCM under a key derived from the
 * venue's Ed25519 seed, so only the venue that encrypted them can decrypt.</p>
 *
 * <p>Each secret is stored as a map with {@code "encrypted"} (Blob),
 * {@code "updated"} (CVMLong, last-modified millis from the lattice write
 * clock) and {@code "keyVersion"} (CVMLong) fields. The key version names the
 * derivation that encrypted the blob (see {@link Keys}); a record without one
	 * predates versioning and is version 1. It does not identify a particular
	 * venue seed or rotated key generation; {@link Keys} derives both versions
	 * from one seed. Every write encrypts under
 * {@link #CURRENT_KEY_VERSION}, so an older secret migrates on its next
 * write.</p>
 */
public class SecretStore extends MapComponent<AString, ACell> implements TransactionalComponent<AHashMap<AString, ACell>, SecretStore> {
	@Override
	public SecretStore rebind(AForkableCursor<AHashMap<AString, ACell>> cursor) {
		return new SecretStore(context, cursor);
	}

	private final VenueContext context;

	public VenueContext getContext() { return context; }

	/**
	 * A path names one secret by its name, as its {@link Record}, and data in
	 * that record below it; all read-only, since only this store's operations
	 * change a secret.
	 */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		if (end - start != 1) return CoviaValue.within(this, cursor(), segments, start, end);
		return new Record(this, segments[start]);
	}

	/** One secret's stored record, as a path names it: read-only, and removed by its store. */
	public static final class Record extends CoviaValue<ACell> {
		private final SecretStore store;
		private final AString name;

		private Record(SecretStore store, AString name) {
			super(new PathCursor<ACell>(store.cursor().readOnly(), name));
			this.store = store;
			this.name = name;
		}

		/** The secret's name. */
		public AString name() {
			return name;
		}

		/**
		 * Removes the secret from its store.
		 *
		 * @return Whether it was there
		 */
		public boolean delete() {
			return store.deleteIfPresent(name);
		}
	}

	/** Key version 1: SHA-256 of the venue seed. Read only; nothing encrypts under it. */
	public static final int KEY_VERSION_1 = 1;

	/** Key version 2: HKDF-SHA256 of the venue seed under {@link #KEY_INFO_V2}. */
	public static final int KEY_VERSION_2 = 2;

	/** The key version every write encrypts under. */
	public static final int CURRENT_KEY_VERSION = KEY_VERSION_2;

	/** HKDF info label of the version 2 key, separating it from every other use of the seed. */
	public static final String KEY_INFO_V2 = "covia/secret-store/v2";

	/** Why a secret failed its integrity check: its record names a key version this venue cannot derive. */
	public static final String UNKNOWN_KEY_VERSION = "Secret is encrypted under an unknown key version";
	/** Why a secret failed its integrity check: its record is not a sealed secret. */
	public static final String INVALID_RECORD = "Secret store entry in wrong format";
	/** Why a secret failed its integrity check: its ciphertext does not open under its key. */
	public static final String DOES_NOT_DECRYPT = "Secret does not decrypt under its key";

	/**
	 * A secret that failed its integrity check: its name, then why. This venue
	 * sealed it, so only damage, tampering, a bug or a misconfigured venue key
	 * explains it.
	 */
	public static final String INTEGRITY_FAILED = "Secret '%s' failed its integrity check (%s): its stored record "
		+ "was altered or damaged, or this venue's key is not the one that sealed it";

	/** Refusal for the deprecated single-key API meeting a record it cannot read. */
	public static final String LEGACY_KEY_READS_V1_ONLY =
		"A key from SecretStore.deriveKey reads key version 1 secrets only; use SecretStore.keys";

	private static final AString ENCRYPTED_KEY = Strings.intern("encrypted");
	private static final AString UPDATED_KEY = Strings.intern("updated");
	private static final AString KEY_VERSION_KEY = Strings.intern("keyVersion");
	private static final CVMLong CURRENT_KEY_VERSION_CELL = CVMLong.create(CURRENT_KEY_VERSION);

	SecretStore(VenueContext context,
			AForkableCursor<AHashMap<AString, ACell>> cursor) {
		super(cursor);
		this.context = context;
	}

	/**
	 * The secret store keys of one venue: a key for every version it can
	 * decrypt, each derived from its Ed25519 seed. Holds no seed, and its key
	 * bytes never leave this package; obtain one with {@link SecretStore#keys(AKeyPair)}.
	 */
	public static final class Keys {
		private final byte[] v1;
		private final byte[] v2;

		private Keys(byte[] seed) {
			this(sha256Key(seed), HKDF.derive256(seed, null, KEY_INFO_V2.getBytes(StandardCharsets.UTF_8)));
		}

		private Keys(byte[] v1, byte[] v2) {
			this.v1 = v1;
			this.v2 = v2;
		}

		/** The key of one version, or null when there is no such version. */
		byte[] forVersion(long version) {
			if (version == KEY_VERSION_1) return v1;
			if (version == KEY_VERSION_2) return v2;
			return null;
		}

		@Override
		public String toString() {
			return "SecretStore.Keys[redacted]";
		}
	}

	/**
	 * Derives the secret store keys from the venue's Ed25519 seed.
	 *
	 * <p>Version 2, the one every write uses, is HKDF-SHA256 (RFC 5869) with
	 * the seed as input keying material, no salt and the info label
	 * {@link #KEY_INFO_V2}: domain separated, so no other use of the seed can
	 * produce it. Version 1, SHA-256 of the seed, still decrypts secrets
	 * written before key versions existed.</p>
	 *
	 * @param venueKeyPair Venue's key pair
	 * @return The venue's secret store keys
	 */
	public static Keys keys(AKeyPair venueKeyPair) {
		return new Keys(venueKeyPair.getSeed().getBytes());
	}

	/** Why {@link #sealingKeys} refused a label: it would derive this store's own key. */
	public static final String SEALING_LABEL_RESERVED = "A sealing label must differ from the secret store's own";

	/**
	 * Keys for a component that seals its own records ({@link #seal}) apart
	 * from this store: HKDF-SHA256 of the venue's seed under {@code label},
	 * at {@link #CURRENT_KEY_VERSION}. They have no key version 1, so nothing
	 * this store or any other label sealed opens under them.
	 *
	 * @param venueKeyPair Venue's key pair
	 * @param label The component's own HKDF info label
	 * @return Keys that open only what was sealed under the same label
	 * @throws IllegalArgumentException for the secret store's own label
	 */
	public static Keys sealingKeys(AKeyPair venueKeyPair, String label) {
		if (label == null || label.isEmpty() || KEY_INFO_V2.equals(label)) {
			throw new IllegalArgumentException(SEALING_LABEL_RESERVED);
		}
		return new Keys(null, HKDF.derive256(venueKeyPair.getSeed().getBytes(), null,
			label.getBytes(StandardCharsets.UTF_8)));
	}

	/**
	 * Derives the key version 1 secret key: SHA-256 of the venue's Ed25519 seed.
	 *
	 * <p>It decrypts only secrets with no key version, through
	 * {@link #decrypt(AString, byte[])}; nothing encrypts under it any more.</p>
	 *
	 * @param venueKeyPair Venue's key pair
	 * @return 32-byte AES-256 key of key version 1
	 * @deprecated Use {@link #keys(AKeyPair)} inside the venue, or the
	 * {@code secret} operations from outside it.
	 */
	@Deprecated(since = "0.10.0")
	public static byte[] deriveKey(AKeyPair venueKeyPair) {
		return sha256Key(venueKeyPair.getSeed().getBytes());
	}

	private static byte[] sha256Key(byte[] seed) {
		return Hashing.sha256(seed).getBytes();
	}

	/**
	 * Stores a secret, encrypting the plaintext with AES-256-GCM under the
	 * current key version.
	 *
	 * @param name Secret name
	 * @param plaintext Secret value in plaintext
	 * @param keys The venue's secret store keys (from {@link #keys})
	 */
	public void store(String name, String plaintext, Keys keys) {
		store(Strings.create(name), Strings.create(plaintext), keys);
	}

	public void store(AString name, AString plaintext, Keys keys) {
		Blob encryptedBlob = encrypt(plaintext, keys);
		CVMLong timestamp = getContext().currentTimestamp();
		entry(name).updateAndGet(current ->
			record(encryptedBlob, Covia.ratchet(RT.getIn(current, UPDATED_KEY), timestamp)));
	}

	/**
	 * Atomically stores a secret only if no entry with this name exists.
	 *
	 * <p>Uses cursor CAS — concurrent callers see a consistent winner. Does NOT
	 * call {@code sync()} on the cursor; propagation is the caller's concern.</p>
	 *
	 * @param name Secret name
	 * @param plaintext Secret value in plaintext
	 * @param keys The venue's secret store keys (from {@link #keys})
	 * @return true if this call wrote the entry; false if an entry already existed
	 */
	public boolean storeIfAbsent(AString name, AString plaintext, Keys keys) {
		AMap<AString, ACell> record = record(encrypt(plaintext, keys),
			getContext().currentTimestamp());
		return entry(name).getAndUpdate(current -> (current == null) ? record : current) == null;
	}

	/**
	 * A value sealed as a stored secret is, under the same keys and key
	 * versions, for a component other than this store to keep: credentials an
	 * adapter obtains and rotates for a user, such as OAuth grants
	 * (ADAPTERS.md). Opened with {@link #unseal}.
	 *
	 * @param plaintext Value to seal
	 * @param keys The venue's secret store keys (from {@link #keys})
	 * @return The sealed value: its ciphertext and key version
	 */
	public static AMap<AString, ACell> seal(AString plaintext, Keys keys) {
		return Maps.of(ENCRYPTED_KEY, encrypt(plaintext, keys), KEY_VERSION_KEY, CURRENT_KEY_VERSION_CELL);
	}

	/**
	 * Opens a value from {@link #seal} under the key of its version.
	 *
	 * @param sealed A sealed value, or null
	 * @param keys The venue's secret store keys (from {@link #keys})
	 * @return The plaintext, or null for null
	 * @throws IntegrityException with {@link #INTEGRITY_FAILED} when it does not
	 * open, as {@link #decrypt(AString, Keys)} says; not logged
	 */
	@SuppressWarnings("unchecked")
	public static AString unseal(ACell sealed, Keys keys) {
		if (sealed == null) return null;
		if (!(sealed instanceof AMap<?, ?> record)) throw integrityFailure(SEALED_VALUE, INVALID_RECORD, null);
		return open(SEALED_VALUE, (AMap<AString, ACell>) record, keys);
	}

	/** What {@link #unseal} calls the value it opens in {@link #INTEGRITY_FAILED}, having no name for it. */
	public static final String SEALED_VALUE = "sealed value";

	private static Blob encrypt(AString plaintext, Keys keys) {
		byte[] bytes = plaintext.toString().getBytes(StandardCharsets.UTF_8);
		return Blob.wrap(AESGCM.encrypt(keys.forVersion(CURRENT_KEY_VERSION), bytes));
	}

	private static AMap<AString, ACell> record(Blob encrypted, CVMLong updated) {
		return Maps.of(
			ENCRYPTED_KEY, encrypted,
			UPDATED_KEY, updated,
			KEY_VERSION_KEY, CURRENT_KEY_VERSION_CELL);
	}

	/**
	 * Decrypts and returns a secret value, under the key of the version that
	 * encrypted it.
	 *
	 * @param name Secret name
	 * @param keys The venue's secret store keys (from {@link #keys})
	 * @return Decrypted plaintext, or null if the secret does not exist
	 * @throws IntegrityException with {@link #INTEGRITY_FAILED} when the stored
	 * record does not open: it is not a sealed secret ({@link #INVALID_RECORD}),
	 * names a key version this venue cannot derive ({@link #UNKNOWN_KEY_VERSION})
	 * or does not decrypt ({@link #DOES_NOT_DECRYPT}); not logged, for whoever
	 * reports it knows whose secret it is
	 */
	public AString decrypt(String name, Keys keys) {
		return decrypt(Strings.create(name), keys);
	}

	public AString decrypt(AString name, Keys keys) {
		// One read: the blob and its version must come from the same record.
		return open(name, getRecord(name), keys);
	}

	/** Decrypts one stored record under the key of its version; null for no record. */
	private static AString open(Object name, AMap<AString, ACell> record, Keys keys) {
		Blob blob = encrypted(name, record);
		if (blob == null) return null;
		byte[] key = keys.forVersion(keyVersion(record));
		if (key == null) throw integrityFailure(name, UNKNOWN_KEY_VERSION, null);
		byte[] decrypted;
		try {
			decrypted = AESGCM.decrypt(key, blob.getBytes());
		} catch (RuntimeException e) {
			throw integrityFailure(name, DOES_NOT_DECRYPT, e);
		}
		return plaintext(decrypted);
	}

	/**
	 * A secret's integrity failure. Not logged here: the store does not know
	 * whose secrets it holds, so whoever reports the failure logs it.
	 */
	private static IntegrityException integrityFailure(Object name, String why, Throwable cause) {
		return new IntegrityException(INTEGRITY_FAILED.formatted(name, why), cause);
	}

	/**
	 * Every record of a stored secret map decrypted, as
	 * {@code name → {value, updated}}. Package-private: a user export seals the
	 * result to another key before it leaves the venue.
	 *
	 * @throws IntegrityException with {@link #INTEGRITY_FAILED} when any record
	 * does not open, as {@link #decrypt(AString, Keys)} says
	 */
	static AMap<AString, ACell> plaintexts(AMap<AString, ACell> records, Keys keys) {
		AMap<AString, ACell> out = Maps.empty();
		if (records == null) return out;
		for (var entry : records.entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
			if (record == null) throw integrityFailure(entry.getKey(), INVALID_RECORD, null);
			out = out.assoc(entry.getKey(), Maps.of(
				Fields.VALUE, open(entry.getKey(), record, keys),
				UPDATED_KEY, record.get(UPDATED_KEY)));
		}
		return out;
	}

	/**
	 * Stored records for {@link #plaintexts} output, encrypted under the current
	 * key version and keeping each secret's last-modified stamp.
	 */
	static AMap<AString, ACell> records(AMap<AString, ACell> plaintexts, Keys keys) {
		AMap<AString, ACell> out = Maps.empty();
		for (var entry : plaintexts.entrySet()) {
			AString value = RT.ensureString(RT.getIn(entry.getValue(), Fields.VALUE));
			if (!(entry.getKey() instanceof AString) || value == null) throw new IllegalArgumentException(INVALID_RECORD);
			CVMLong updated = RT.getIn(entry.getValue(), UPDATED_KEY) instanceof CVMLong stamp ? stamp : CVMLong.ZERO;
			out = out.assoc(entry.getKey(), record(encrypt(value, keys), updated));
		}
		return out;
	}

	/**
	 * Decrypts a key version 1 secret with a key from {@link #deriveKey}.
	 *
	 * @param name Secret name
	 * @param encryptionKey 32-byte AES-256 key of key version 1
	 * @return Decrypted plaintext, or null if the secret does not exist
	 * @throws IllegalStateException with {@link #LEGACY_KEY_READS_V1_ONLY} for
	 * a secret under any other key version
	 * @deprecated Use {@link #decrypt(String, Keys)}, which reads every key version.
	 */
	@Deprecated(since = "0.10.0")
	public AString decrypt(String name, byte[] encryptionKey) {
		return decrypt(Strings.create(name), encryptionKey);
	}

	/**
	 * @deprecated Use {@link #decrypt(AString, Keys)}, which reads every key version.
	 */
	@Deprecated(since = "0.10.0")
	public AString decrypt(AString name, byte[] encryptionKey) {
		AMap<AString, ACell> record = getRecord(name);
		Blob blob = encrypted(name, record);
		if (blob == null) return null;
		if (keyVersion(record) != KEY_VERSION_1) {
			throw new IllegalStateException(LEGACY_KEY_READS_V1_ONLY);
		}
		return plaintext(AESGCM.decrypt(encryptionKey, blob.getBytes()));
	}

	/**
	 * The ciphertext of a secret record, or null when there is none. A store
	 * decodes a ciphertext longer than one chunk as a tree of blobs, so any blob
	 * form is the same ciphertext.
	 *
	 * @throws IntegrityException with {@link #INVALID_RECORD} for a record that is not a sealed secret
	 */
	private static Blob encrypted(Object name, AMap<AString, ACell> record) {
		if (record == null) return null;
		if (record.get(ENCRYPTED_KEY) instanceof ABlob blob) return blob.toFlatBlob();
		throw integrityFailure(name, INVALID_RECORD, null);
	}

	/** A record's key version: absent predates versioning (version 1); malformed is -1, which no key matches. */
	private static long keyVersion(AMap<AString, ACell> record) {
		ACell version = record.get(KEY_VERSION_KEY);
		if (version == null) return KEY_VERSION_1;
		return (version instanceof CVMLong v) ? v.longValue() : -1;
	}

	private static AString plaintext(byte[] decrypted) {
		return Strings.create(new String(decrypted, StandardCharsets.UTF_8));
	}

	/**
	 * Checks whether a secret with the given name exists.
	 *
	 * @param name Secret name
	 * @return true if the secret exists
	 */
	public boolean exists(String name) {
		return exists(Strings.create(name));
	}

	public boolean exists(AString name) {
		return getRecord(name) != null;
	}

	/**
	 * Lists all secret names (not values).
	 *
	 * @return Vector of secret names, or empty vector if none
	 */
	public AVector<AString> list() {
		AHashMap<AString, ACell> all = get();
		if (all == null || all.isEmpty()) return Vectors.empty();
		return all.getKeys();
	}

	/**
	 * Deletes a secret by name.
	 *
	 * @param name Secret name to delete
	 */
	public void delete(String name) {
		delete(Strings.create(name));
	}

	public void delete(AString name) {
		deleteIfPresent(name);
	}

	/** Atomically removes an entry and reports whether it existed. */
	public boolean deleteIfPresent(AString name) {
		return remove(name) != null;
	}

	/**
	 * Gets the raw record for a secret (encrypted blob, updated timestamp, key version).
	 */
	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> getRecord(AString name) {
		AHashMap<AString, ACell> all = get();
		if (all == null) return null;
		ACell value = all.get(name);
		if (!(value instanceof AMap)) {
			if (!all.containsKey(name)) return null;
			throw integrityFailure(name, INVALID_RECORD, null);
		}
		return (AMap<AString, ACell>) value;
	}
}
