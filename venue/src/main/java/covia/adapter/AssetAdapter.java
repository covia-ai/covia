package covia.adapter;

import java.util.concurrent.CompletableFuture;

import convex.auth.ucan.Capability;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.crypto.Hashing;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Asset;
import covia.grid.HexId;
import covia.lattice.CapabilityChecker;
import covia.lattice.CoviaPath;
import covia.lattice.Namespace;
import covia.venue.AssetStore;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Adapter for content-addressed asset operations.
 *
 * <p>Exposes the venue's asset store via MCP: store, get, and list
 * immutable assets identified by the CAD3 hash of their metadata.</p>
 */
public class AssetAdapter extends AAdapter {

	@Override
	public String getName() {
		return "asset";
	}

	@Override
	public String getDescription() {
		return "Store, retrieve, and list content-addressed assets. "
			+ "Assets are immutable, identified by the CAD3 hash of their metadata.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/assets lives and dies with this adapter.
		installSkill("data/assets", "/skills/assets.json");
		String BASE = "/adapters/asset/";
		installAsset("asset/store",   BASE + "store.json");
		installAsset("asset/get",     BASE + "get.json");
		installAsset("asset/content", BASE + "content.json");
		installAsset("asset/list",    BASE + "list.json");
		installAsset("asset/pin",     BASE + "pin.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		if (ctx.getAuthorityDID() == null) {
			return CompletableFuture.failedFuture(
				new AuthException("Asset operations require an authenticated caller"));
		}

		try {
			return switch (getSubOperation(meta)) {
				case "store"   -> CompletableFuture.completedFuture(handleStore(input, ctx));
				case "get"     -> CompletableFuture.completedFuture(handleGet(input, ctx));
				case "content" -> CompletableFuture.completedFuture(handleContent(input, ctx));
				case "list"    -> CompletableFuture.completedFuture(handleList(input, ctx));
				case "pin"     -> CompletableFuture.completedFuture(handlePin(input, ctx));
				default -> CompletableFuture.failedFuture(
					new UnsupportedException("Unknown asset operation: " + getSubOperation(meta)));
			};
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	@SuppressWarnings("unchecked")
	private ACell handleStore(ACell input, RequestContext ctx) {
		engine.requireAuthority(ctx, Namespace.A, Abilities.ASSET_STORE);
		ACell metaCell = RT.getIn(input, Fields.METADATA);
		// Accept metadata as a JSON object or a JSON string (parsed on the fly).
		// NB: instanceof check on the parsed value is required because RT.castMap(null)
		// returns an empty map — we need to reject non-object JSON (e.g. "[]", "null").
		AMap<AString, ACell> metadata;
		if (metaCell instanceof AMap) {
			metadata = (AMap<AString, ACell>) metaCell;
		} else if (metaCell instanceof AString s) {
			ACell parsed;
			try {
				parsed = convex.core.util.JSON.parse(s.toString());
			} catch (Exception e) {
				throw new InvalidInputException("metadata string is not valid JSON: " + e.getMessage());
			}
			metadata = (parsed instanceof AMap) ? (AMap<AString, ACell>) parsed : null;
		} else {
			metadata = null;
		}
		if (metadata == null) {
			throw new InvalidInputException("metadata is required and must be a JSON object or JSON string");
		}

		// Optional content — two explicit paths, no inference:
		//   "content" = hex Blob ("0x...")
		//   "contentText" = plain text string (auto-encoded to UTF-8 Blob)
		ACell contentCell = RT.getIn(input, Fields.CONTENT);
		ACell contentTextCell = RT.getIn(input, K_CONTENT_TEXT);
		if (contentCell != null && contentTextCell != null) {
			throw new InvalidInputException("Provide content (hex Blob) or contentText (string), not both");
		}
		ABlob content;
		if (contentTextCell != null) {
			AString text = RT.ensureString(contentTextCell);
			if (text == null) throw new InvalidInputException("contentText must be a string");
			content = Blob.wrap(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} else {
			content = toBlob(contentCell);
		}

		// If content provided, validate or inject content.sha256 in metadata.
		// Strict shape rules (#173): this is the ONLY place the venue writes into
		// caller metadata, so it is the only place metadata.content's shape is
		// policed — a `content` field of any shape is fine on a pure-metadata
		// asset (no bytes). The asset ID is the hash of the STORED metadata, so
		// any silent rewrite would change the asset's identity behind the
		// caller's back: every deviation throws instead.
		if (content != null) {
			Hash contentHash = Hashing.sha256(content.getBytes());
			AString hashHex = Strings.create(contentHash.toHexString());

			ACell contentField = RT.getIn(metadata, Fields.CONTENT);
			AMap<AString, ACell> contentMeta;
			if (contentField == null) {
				contentMeta = Maps.empty();
			} else if (contentField instanceof AMap) {
				contentMeta = (AMap<AString, ACell>) contentField;
			} else {
				throw new InvalidInputException(
					"metadata.content must be a JSON object when content bytes are supplied");
			}

			if (contentMeta.containsKey(Fields.SHA256)) {
				AString existingHash = RT.ensureString(contentMeta.get(Fields.SHA256));
				if (existingHash == null) {
					throw new InvalidInputException(
						"metadata.content.sha256 must be a hex string");
				}
				if (!existingHash.equals(hashHex)) {
					throw new InvalidInputException(
						"Content hash mismatch. Declared: " + existingHash + ", Actual: " + hashHex);
				}
				// Declared and matching — metadata is stored exactly as supplied.
			} else {
				// Inject content.sha256 — the one documented write into caller metadata.
				metadata = metadata.assoc(Fields.CONTENT, contentMeta.assoc(Fields.SHA256, hashHex));
			}
		}

		AString jsonString = JSON.printPretty(metadata);
		Hash id = engine.storeUserAsset(jsonString, content, ctx);

		// Return full DID URL: did:key:zCaller.../a/<hash>
		AString didUrl = ctx.getUserDID().append("/a/" +id.toHexString());
		return Maps.of(
			Fields.ID, didUrl,
			Fields.REF, didUrl,
			Fields.STORED, CVMBool.TRUE);
	}

	/**
	 * Converts a content value to a Blob. Strict typing:
	 * - null → null (no content)
	 * - ABlob → returned as-is (native Blob)
	 * - AString "0x..." → parsed as hex to Blob
	 * - Anything else → error
	 */
	private static ABlob toBlob(ACell cell) {
		if (cell == null) return null;
		if (cell instanceof ABlob b) return b;
		if (cell instanceof AString s) {
			String str = s.toString();
			if (str.startsWith("0x") || str.startsWith("0X")) {
				Blob b = Blob.fromHex(str.substring(2));
				if (b != null) return b;
			}
			throw new InvalidInputException("content string must be hex-encoded (0x...), got: " + str.substring(0, Math.min(20, str.length())) + "...");
		}
		throw new InvalidInputException("content must be a Blob (hex string 0x...), got: " + cell.getClass().getSimpleName());
	}

	private static final AString K_EXISTS = Strings.intern("exists");
	private static final AString K_HAS_CONTENT = Strings.intern("hasContent");
	private static final AString K_CONTENT_TEXT = Strings.intern("contentText");
	private static final AString K_MAX_SIZE = Strings.intern("maxSize");
	private static final AString K_TRUNCATED = Strings.intern("truncated");
	private static final AString K_SIZE = Strings.intern("size");

	/** Default max content size: 1 MB */
	private static final long DEFAULT_MAX_SIZE = 1_000_000;

	/** Canonical operation input is ref; older field names remain aliases. */
	/** The reference an input names, as {@code ref} or a legacy alias, a principal in short form expanded ({@link Engine#expandPath}). */
	private AString referenceArg(ACell input, AString... aliases) {
		AString ref = RT.ensureString(RT.getIn(input, Fields.REF));
		for (AString alias : aliases) {
			AString value = RT.ensureString(RT.getIn(input, alias));
			if (value == null) continue;
			if (ref != null && !ref.equals(value)) {
				throw new InvalidInputException("ref conflicts with legacy '" + alias + "'");
			}
			ref = value;
		}
		if (ref == null) throw new InvalidInputException("ref is required");
		return engine.expandPath(ref);
	}

	private static AMap<AString, ACell> withContentType(
			AMap<AString, ACell> result, String contentType) {
		return (contentType == null) ? result
			: result.assoc(Fields.CONTENT_TYPE, Strings.create(contentType));
	}

	/**
	 * The asset a reference names by hash: a bare hash, {@code a/<hash>} or
	 * {@code <did>/a/<hash>}, and nothing else; null for any other name, such
	 * as a path that merely has {@code a} among its segments.
	 */
	public static Hash parseAssetId(AString idStr) {
		if (idStr == null) return null;
		AString owner = Engine.ownerOf(idStr);
		String name = CapabilityChecker.canonicalResource(idStr.toString(), null);
		Path path = CoviaPath.parse((owner == null) ? name : name.substring(owner.toString().length()));
		if (path.count() == 2 && Namespace.A.equals(path.get(0))) return HexId.parseHash(path.get(1));
		return (path.count() == 1 && owner == null) ? HexId.parseHash(path.get(0)) : null;
	}

	/**
	 * Whether {@code ctx} may read {@code id}, and the store to read it from:
	 * an asset takes {@code asset/read} (a cross-user reference it can't cover
	 * is a denial, not a silent miss), and a path is read as data, where it
	 * lives ({@link Engine#requirePathRead}).
	 */
	private AString requireReadable(RequestContext ctx, AString id, Hash hash) {
		if (hash != null) return engine.requireLocalAccess(ctx, id, Abilities.ASSET_READ);
		engine.requirePathRead(ctx, id);
		AString owner = Engine.ownerOf(id);
		return (owner != null) ? owner : ctx.getUserDID();
	}

	@SuppressWarnings("unchecked")
	private ACell handleGet(ACell input, RequestContext ctx) {
		AString idStr = referenceArg(input, Fields.ID);
		Hash hash = parseAssetId(idStr);
		// Metadata by hash is read with either read ability over it, as every
		// metadata read is; content takes asset/read alone
		AString readAs = (hash != null) ? engine.requireLocalAssetRead(ctx, idStr) : requireReadable(ctx, idStr, null);

		// Hash-form refs go through the CAS record (preserves the canonical
		// metadata bytes). Other forms walk the universal resolver.
		AMap<AString, ACell> meta = null;
		if (hash != null) {
			AVector<?> record = engine.getAssetRecord(hash, readAs);
			if (record != null) {
				meta = RT.ensureMap(record.get(AssetStore.POS_META));
			}
		} else {
			ACell value = engine.resolvePathUnchecked(idStr, ctx);
			if (value instanceof AMap) meta = (AMap<AString, ACell>) value;
		}

		if (meta == null) {
			return Maps.of(Fields.REF, idStr, Fields.ID, idStr, K_EXISTS, CVMBool.FALSE);
		}

		return Maps.of(
			Fields.REF, idStr,
			Fields.ID, idStr,
			K_EXISTS, CVMBool.TRUE,
			Fields.VALUE, meta);
	}

	@SuppressWarnings("unchecked")
	private ACell handleContent(ACell input, RequestContext ctx) {
		AString idStr = referenceArg(input, Fields.ID);

		// Unified reference-addressed resolution first: CAS, lattice paths and
		// providers such as file:// and DLFS all enter through the same seam.
		try {
			covia.venue.storage.ContentProvider.Resolved resolved = engine.resolveContent(idStr, ctx);
			if (resolved != null) {
				long maxSz = DEFAULT_MAX_SIZE;
				ACell maxSzCell = RT.getIn(input, K_MAX_SIZE);
				if (maxSzCell instanceof CVMLong l) maxSz = Math.max(1, l.longValue());
				long sz = resolved.content().getSize();
				if (sz > maxSz) {
					AMap<AString, ACell> result = Maps.of(
						Fields.REF, idStr, Fields.ID, idStr, K_EXISTS, CVMBool.TRUE,
						K_HAS_CONTENT, CVMBool.TRUE,
						K_TRUNCATED, CVMBool.TRUE, K_SIZE, CVMLong.create(sz));
					return withContentType(result, resolved.contentType());
				}
				AMap<AString, ACell> result = Maps.of(
					Fields.REF, idStr, Fields.ID, idStr, K_EXISTS, CVMBool.TRUE,
					K_HAS_CONTENT, CVMBool.TRUE,
					Fields.VALUE, resolved.content().getBlob());
				return withContentType(result, resolved.contentType());
			}
		} catch (java.io.IOException e) {
			throw new UnavailableException("Failed to read content at " + idStr + ": " + e.getMessage(), e);
		}

		// CAS fallback: read the owner's record when authorised.
		Hash hash = parseAssetId(idStr);
		AString readAs = requireReadable(ctx, idStr, hash);

		// Locate the CAS record for the source. Hash-form refs name the record
		// directly. For non-hash refs we resolve the path, derive the CAD3 hash
		// of the resulting metadata, and look up the same record by hash —
		// non-CAS workspace values that have never been stored as assets won't
		// have a record, and the call returns exists: false.
		AVector<?> record = null;
		if (hash != null) {
			record = engine.getAssetRecord(hash, readAs);
		} else {
			ACell value = engine.resolvePathUnchecked(idStr, ctx);
			if (value instanceof AMap) {
				Hash derived = ((AMap<AString, ACell>) value).getHash();
				String source = CapabilityChecker.canonicalResource(idStr.toString(), null);
				AString recordOwner = source.startsWith("v/")
					? engine.getDIDString() : readAs;
				record = engine.getAssetRecord(derived, recordOwner);
			}
		}

		if (record == null) {
			return Maps.of(Fields.REF, idStr, Fields.ID, idStr, K_EXISTS, CVMBool.FALSE,
				K_HAS_CONTENT, CVMBool.FALSE);
		}

		ACell content = record.get(AssetStore.POS_CONTENT);
		if (content == null) {
			// The CAS record exists, but callers (especially tool-using models)
			// need an explicit distinction from a legitimately empty payload.
			return Maps.of(Fields.REF, idStr, Fields.ID, idStr, K_EXISTS, CVMBool.TRUE,
				K_HAS_CONTENT, CVMBool.FALSE,
				Fields.MESSAGE, Strings.create(
					"Asset metadata does not specify a content payload"));
		}

		// Size guard — consistent with covia:read maxSize pattern
		long maxSize = DEFAULT_MAX_SIZE;
		ACell maxSizeCell = RT.getIn(input, K_MAX_SIZE);
		if (maxSizeCell instanceof CVMLong l) maxSize = Math.max(1, l.longValue());

		// Content is always a Blob — check byte count
		long size = (content instanceof ABlob b) ? b.count() : content.getMemorySize();
		if (size > maxSize) {
			return Maps.of(
				Fields.REF, idStr,
				Fields.ID, idStr,
				K_EXISTS, CVMBool.TRUE,
				K_HAS_CONTENT, CVMBool.TRUE,
				K_TRUNCATED, CVMBool.TRUE,
				K_SIZE, CVMLong.create(size));
		}

		// Returns Blob, which JSON-serialises to "0x..." hex string
		return Maps.of(
			Fields.REF, idStr,
			Fields.ID, idStr,
			K_EXISTS, CVMBool.TRUE,
			K_HAS_CONTENT, CVMBool.TRUE,
			Fields.VALUE, content);
	}

	@SuppressWarnings("unchecked")
	/**
	 * The caller's own {@code a/} assets as a job-free listing
	 * ({@code {items, total, offset, limit}}, each item {@code {id, ref, name,
	 * type, description}}) — the same read as {@code asset:list}, exposed for the
	 * REST read surface so a client can list its assets without persisting a Job
	 * (#382). Honours {@code offset}/{@code limit}/{@code type} in {@code input}.
	 * With {@code expandMetadata}, each item also carries its full
	 * {@code metadata}, as {@code GET /assets?expand=metadata} does for the venue
	 * catalogue, so a client can tell a content artifact from a reference
	 * without reading each asset.
	 */
	public ACell listOwnAssets(RequestContext ctx, ACell input, boolean expandMetadata) {
		return handleList(input, ctx, expandMetadata);
	}

	private ACell handleList(ACell input, RequestContext ctx) {
		return handleList(input, ctx, false);
	}

	private ACell handleList(ACell input, RequestContext ctx, boolean expandMetadata) {
		engine.requireAuthority(ctx,Strings.create(""), Abilities.ASSET_READ);
		// The listing reads the caller's assets, so the rules on them are asked of it
		engine.requireRules(ctx, Namespace.A, Abilities.ASSET_READ, null);
		long offset = 0, limit = 100;
		ACell offsetCell = RT.getIn(input, Fields.OFFSET);
		if (offsetCell instanceof CVMLong l) offset = Math.max(0, l.longValue());
		ACell limitCell = RT.getIn(input, Fields.LIMIT);
		if (limitCell instanceof CVMLong l) limit = Math.max(1, Math.min(1000, l.longValue()));

		AString typeFilter = RT.ensureString(RT.getIn(input, Fields.TYPE));

		// List the caller's own pinned assets — the per-user a/ namespace.
		// Venue-level assets (the operation catalog) are discovered via
		// covia:functions / covia:adapters / covia:inspect, not here.
		covia.venue.User user = engine.getVenueState().users().user(ctx.getUserDID());
		AMap<ABlob, AVector<?>> userAssets = (user != null) ? user.assets().getAll() : null;
		long rawTotal = (userAssets != null) ? userAssets.count() : 0;

		AVector<ACell> items = Vectors.empty();
		long matched = 0;
		long emitted = 0;

		if (userAssets != null) {
			for (long i = 0; i < rawTotal; i++) {
				var entry = userAssets.entryAt(i);
				if (entry == null) continue;
				AVector<ACell> record = (AVector<ACell>) entry.getValue();
				AMap<AString, ACell> meta = RT.ensureMap(record.get(AssetStore.POS_META));
				if (meta == null) continue;

				// Apply type filter if specified
				if (typeFilter != null) {
					AString assetType = RT.ensureString(meta.get(Fields.TYPE));
					if (!typeFilter.equals(assetType)) continue;
				}

				matched++;

				// Skip entries before offset
				if (matched <= offset) continue;

				// Stop collecting after limit
				if (emitted >= limit) continue;

				Hash h = Hash.wrap(entry.getKey().getBytes());
				AMap<AString, ACell> summary = Maps.of(
					Fields.ID, Strings.create(h.toHexString()),
					Fields.REF, ctx.getUserDID().append("/a/" + h.toHexString()),
					Fields.NAME, meta.get(Fields.NAME),
					Fields.TYPE, meta.get(Fields.TYPE),
					Fields.DESCRIPTION, meta.get(Fields.DESCRIPTION));
				if (expandMetadata) summary = summary.assoc(Fields.METADATA, meta);
				items = items.conj(summary);
				emitted++;
			}
		}

		// Total reflects the number of listable assets (those with metadata),
		// narrowed to the type filter when one is supplied. The loop runs to
		// completion (continue, not break, past the page), so matched is exact.
		long total = matched;

		return Maps.of(
			Fields.ITEMS, items,
			Fields.TOTAL, CVMLong.create(total),
			Fields.OFFSET, CVMLong.create(offset),
			Fields.LIMIT, CVMLong.create(limit));
	}

	@SuppressWarnings("unchecked")
	private ACell handlePin(ACell input, RequestContext ctx) {
		AString pathStr = referenceArg(input, Fields.PATH, Fields.ID);
		// Pin has two distinct authority questions: may the caller read the
		// source, and may it create a durable asset in its own store? Do not ask
		// for asset/store on the source path — that both misses private-read
		// ownership and describes the wrong action.
		if (parseAssetId(pathStr) != null) {
			engine.requireResourceAccess(ctx, pathStr, Abilities.ASSET_READ);
		} else {
			engine.requirePathRead(ctx, pathStr);
		}
		engine.requireAuthority(ctx, Namespace.A, Abilities.ASSET_STORE);

		AString metaString;
		ACell content = null;

		// If the source is a hash-form reference (bare hex, /a/<hash>, or
		// did:.../a/<hash>), look up the existing asset record so we preserve
		// its content payload as well as the metadata. Resolving these via the
		// generic path resolver would only return the metadata.
		Hash existingHash = parseAssetId(pathStr);
		if (existingHash != null) {
			boolean explicitOwner = Engine.ownerOf(pathStr) != null;
			boolean local = !explicitOwner || engine.isLocalDIDResource(pathStr);
			AString owner = local
				? engine.requireLocalAccess(ctx, pathStr, Abilities.ASSET_READ) : null;
			AVector<?> record = local ? engine.getAssetRecord(existingHash, owner) : null;
			if (record != null) {
				metaString = RT.ensureString(record.get(AssetStore.POS_JSON));
				content = record.get(AssetStore.POS_CONTENT);
			} else if (explicitOwner) {
				// Remote adoption — pin IS the explicit act that makes a
				// remote definition durable. Metadata arrives hash-verified;
				// content (if the metadata declares any) sha256-verified.
				Asset fetched = engine.resolveAssetUnchecked(pathStr, ctx);   // source read checked above
				if (fetched == null) throw new NotFoundException("Asset not found: " + pathStr, pathStr.toString());
				metaString = fetched.getMetadata();
				content = engine.fetchRemoteContent(ctx, pathStr);
			} else {
				throw new NotFoundException("Asset not found: " + pathStr, pathStr.toString());
			}
		} else {
			// Non-hash reference: walk the universal resolver. The resolved
			// value is treated as inline metadata; non-asset paths produce
			// content-less pins. The source read is checked above.
			ACell value = engine.resolvePathUnchecked(pathStr, ctx);
			if (value != null) {
				if (!(value instanceof AMap)) {
					throw new InvalidInputException(
						"Cannot pin non-map value at " + pathStr
						+ " (got " + value.getClass().getSimpleName() + ")");
				}
				metaString = JSON.printPretty((AMap<AString, ACell>) value);
			} else if (Engine.ownerOf(pathStr) != null) {
				// Named remote reference (did:web:.../v/ops/...): adopt like
				// any other remote definition. resolvePath is local-only, so
				// a miss here is the expected route for remote bindings.
				Asset fetched = engine.resolveAssetUnchecked(pathStr, ctx);
				if (fetched == null) throw new NotFoundException("Path not found: " + pathStr, pathStr.toString());
				metaString = fetched.getMetadata();
				content = engine.fetchRemoteContent(ctx, pathStr);
			} else {
				throw new NotFoundException("Path not found: " + pathStr, pathStr.toString());
			}
		}

		// Store into the caller's /a/ namespace.
		Hash hash = engine.storeUserAsset(metaString, content, ctx);

		// Return the caller's DID URL plus the bare hex hash. The path is
		// directly usable as input to other read-side ops; the hash is
		// convenient for version comparison.
		AString didUrl = ctx.getUserDID().append("/a/" +hash.toHexString());
		return Maps.of(
			Fields.REF, didUrl,
			Fields.PATH, didUrl,
			Fields.ID, Strings.create(hash.toHexString()),
			Strings.intern("hash"), Strings.create(hash.toHexString()));
	}
}
