package covia.venue.api;

import static covia.venue.server.VenueRouteFeature.COVIA_API;
import static covia.venue.server.VenueRouteFeature.COVIA_DISCOVERY;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.ParseException;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.AssetAdapter;
import covia.adapter.CoviaAdapter;
import covia.adapter.UserAdapter;
import covia.adapter.DLFSAdapter;
import covia.adapter.SecretAdapter;
import convex.core.util.JSON;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.ShuttingDownException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.AContent;
import covia.grid.Asset;
import covia.grid.Attribution;
import covia.grid.Job;
import covia.grid.Venue;
import covia.lattice.Namespace;
import covia.venue.api.model.ErrorResponse;
import covia.venue.api.model.InvokeRequest;
import covia.venue.api.model.InvokeResult;
import covia.venue.AgentAddress;
import covia.venue.AssetStore;
import covia.venue.Config;
import covia.venue.JobManager;
import covia.venue.RequestContext;
import covia.venue.server.AuthMiddleware;
import covia.venue.server.SseServer;
import covia.venue.server.StreamedBody;
import io.javalin.config.RoutesConfig;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiExampleProperty;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;

public class CoviaAPI extends ACoviaAPI {
	
	public static final Logger log=LoggerFactory.getLogger(CoviaAPI.class);

	private static final String ROUTE = "/api/v1/";

	public static final String INVOKE = "invokeOperation";
	public static final String RUN = "runOperation";

	public static final String GET_ASSET = "getAsset";
	public static final String GET_ASSETS = "getAssets";
	public static final String ADAPTER_NOT_ACTIVE = "Adapter is not active: ";

	public static final String ADD_ASSET="addAsset";

	private static final String GET_CONTENT = "getContent";
	private static final String GET_CONTENT_REF = "getContentByRef";

	private static final String PUT_CONTENT = "putContent";
	public static final String CANCEL_JOB = "cancelJob";
	public static final String PAUSE_JOB = "pauseJob";
	public static final String RESUME_JOB = "resumeJob";
	public static final String DELETE_JOB = "deleteJob";
	public static final String SEND_MESSAGE = "sendMessage";

	private static final String GET_JOB = "getJob";

	public static final AString SERVICE_TYPE = Strings.intern("Covia.API.v1");
	/** The fragment naming the venue's API service in its DID document: {@code <document id>#covia}. */
	public static final String SERVICE_FRAGMENT = "#covia";
	/** The DID context, then the context defining {@code Multikey} and {@code publicKeyMultibase}. */
	public static final AVector<AString> MULTIKEY_DID_CONTEXT = Vectors.of(
		Strings.intern("https://www.w3.org/ns/did/v1"), Strings.intern("https://w3id.org/security/multikey/v1"));
	public static final AString STATS_FIELD = Strings.intern("stats");	
	
	private final SseServer sseServer;
	
	public CoviaAPI(Venue venue) {
		super(venue);
		this.sseServer=new SseServer(engine());

		// Wire SSE broadcasting into engine's job update listeners
		engine().jobs().addJobUpdateListener(job -> {
			Blob jobId = job.getID();
			if (jobId != null) {
				sseServer.broadcastJobUpdate(jobId.toHexString(), job);
			}
		});

		// Agent live events (#394) fan out to per-agent stream clients the same way.
		engine().agentEvents().subscribe(sseServer::broadcastAgentEvent);
	}

	public void addRoutes(RoutesConfig routes) {
		// Status is discovery: a client must be able to find and verify the venue
		// (its DID, name, version) before it can authenticate, so it answers
		// strangers even when public access is disabled.
		routes.get(ROUTE+"status", this::getStatus, COVIA_DISCOVERY);
		// assets/<ref> is metadata; content/<ref> is bytes. Do not reserve
		// assets/content/<ref>: that would make "content/..." impossible to
		// address as metadata.
		routes.get(ROUTE+"content/<ref>", this::getContentByRef, COVIA_API);
		// The single-segment {id}/content route survives for hash-form
		// compatibility. Non-hash matches are disambiguated as metadata (#368).
		routes.get(ROUTE+"assets/{id}/content", this::getContent, COVIA_API);
		routes.get(ROUTE+"assets/<ref>", this::getAsset, COVIA_API);
		routes.put(ROUTE+"assets/{id}/content", this::putContent, COVIA_API);

		routes.get(ROUTE+"assets", this::getAssets, COVIA_API);
		routes.post(ROUTE+"assets", this::addAsset, COVIA_API);
		routes.post(ROUTE+"invoke", this::invokeOperation, COVIA_API);
		routes.post(ROUTE+"run", this::runOperation, COVIA_API);
		routes.get(ROUTE+"operations", this::getOperations, COVIA_API);
		routes.get(ROUTE+"operations/{name}", this::getOperation, COVIA_API);
		routes.get(ROUTE+"adapters/{name}/operations", this::getAdapterOperations, COVIA_API);
		// Job ids are single-segment hex strings, so the job routes use the
		// segment matcher {id}: a greedy <id> on the GET route also matches
		// "…/sse", shadowing the SSE route and making job streaming
		// unreachable (#200).
		routes.get(ROUTE+"jobs/{id}", this::getJobStatus, COVIA_API);
		routes.post(ROUTE+"jobs/{id}", this::sendMessage, COVIA_API);
		routes.put(ROUTE+"jobs/{id}/cancel", this::cancelJob, COVIA_API);
		routes.put(ROUTE+"jobs/{id}/pause", this::pauseJob, COVIA_API);
		routes.put(ROUTE+"jobs/{id}/resume", this::resumeJob, COVIA_API);
		routes.put(ROUTE+"jobs/{id}/delete", this::deleteJob, COVIA_API);
		// Registered as a plain GET (not routes.sse): Javalin's SseHandler
		// silently no-ops into an empty 200 without an Accept:
		// text/event-stream header — the worst failure mode for an
		// integration surface (#222). The /sse path is unambiguous, so
		// jobSse defaults to streaming and 406s loudly on an explicit
		// non-SSE Accept.
		routes.get(ROUTE+"jobs/{id}/sse", this::jobSse, COVIA_API);
		routes.get(ROUTE+"jobs", this::getJobs, COVIA_API);

		// Job-free lattice value reads (#177) — synchronous, capability-checked,
		// no Job persisted. Shares CoviaAdapter's read accessors with covia:* ops.
		routes.get(ROUTE+"values/read", this::getValueRead, COVIA_API);
		routes.get(ROUTE+"values/list", this::getValueList, COVIA_API);
		routes.get(ROUTE+"values/slice", this::getValueSlice, COVIA_API);
		routes.get(ROUTE+"values/inspect", this::getValueInspect, COVIA_API);
		routes.get(ROUTE+"values/aggregate", this::getValueAggregate, COVIA_API);
		routes.get(ROUTE+"values/count", this::getValueCount, COVIA_API);

		// Agents — job-free reads (#180), the caller's own agents. Mirrors how
		// every other entity type is read via GET; no Job persisted.
		routes.get(ROUTE+"agents", this::getAgents, COVIA_API);
		routes.get(ROUTE+"agents/{id}", this::getAgentInfo, COVIA_API);
		routes.get(ROUTE+"agents/{id}/sse", this::agentSse, COVIA_API);

		// Schedules — job-free read of the caller's pending scheduled events
		// (#369), so a Scheduler UI can page/refresh without persisting a Job
		// per read. scheduler:list remains the operation form.
		routes.get(ROUTE+"schedules", this::getSchedules, COVIA_API);

		// Users — job-free reads (#255), operator-gated (a 403 here means "not
		// an operator", not a broken page). Reuses UserAdapter's own
		// requireVenueUserAuthority checks, so authorization never duplicates.
		routes.get(ROUTE+"users", this::getUsers, COVIA_API);
		routes.get(ROUTE+"users/{did}", this::getUserInfo, COVIA_API);
		routes.delete(ROUTE+"users/{did}", this::deleteUser, COVIA_API);
		routes.get(ROUTE+"users/{did}/authentications", this::getUserAuthentications, COVIA_API);

		// DLFS — job-free reads (#253), read-first MVP. Reuses DLFSAdapter's own
		// dispatch()/requireDlfsCap authority checks; a 403 relays the real
		// Capability-denied message, not a canned string. File content itself
		// is already job-free via the generic content/<ref> route below.
		routes.get(ROUTE+"dlfs/drives", this::getDlfsDrives, COVIA_API);
		routes.get(ROUTE+"dlfs/list", this::getDlfsList, COVIA_API);

		// Secrets
		routes.get(ROUTE+"secrets", this::listSecrets, COVIA_API);
		routes.put(ROUTE+"secrets/{name}", this::putSecret, COVIA_API);
		routes.delete(ROUTE+"secrets/{name}", this::deleteSecret, COVIA_API);

		// DIDs
		routes.get("/.well-known/did.json", this::getDIDDocument);
		routes.get("/a/{id}/did.json", this::getAssetDIDDocument);
	}
	 
	@OpenApi(path = ROUTE + "status", 
			methods = HttpMethod.GET, 
			tags = { "Covia"},
			summary = "Get a quick Covia status report", 
			operationId = "status")	
	protected void getStatus(Context ctx) {
		AMap<AString,ACell> result=engine().getStatus();

		// Add the external base URL
		result=result.assoc(Fields.URL,RT.cvm(getExternalBaseUrl(ctx, null, engine().config().getTrustedProxies())));

		// Add the stats, plus the caller's own job count (#229) — anonymous
		// callers see the shared public identity's count. A caller who may not
		// read its jobs gets no count; the status itself is for anyone.
		AMap<AString,ACell> stats = engine().getStats();
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		try {
			stats = stats.assoc(Strings.intern("userJobs"),
				RT.cvm(engine().jobs().countJobs(rctx)));
		} catch (AuthException e) {
			// no count
		}
		result=result.assoc(STATS_FIELD,stats);

		// Curated admission-policy fields (#255) — safe to state to any caller,
		// same accessors VenueAdapter.showConfig() already exposes via the
		// operation form. Lets a Users admin UI state autoCreate truthfully
		// without a dedicated show-config REST route.
		Config config = engine().config();
		result = result.assoc(Fields.ACCESS, Maps.of(
			Strings.intern("public"), CVMBool.create(config.isPublicAccess()),
			Strings.intern("publicCaps"), engine().getAuth().getPublicCapsMode(),
			Strings.intern("userAutoCreate"), CVMBool.create(config.isUserAutoCreate())));

		buildResult(ctx,200,result);
	}


	
	@OpenApi(path = ROUTE + "assets", 
			methods = HttpMethod.GET, 
			tags = { "Covia"},
			summary = "Get a list of Covia assets.", 
			operationId = CoviaAPI.GET_ASSETS,
			queryParams = {
		            @OpenApiParam(
		                name = "offset",
		                type = Long.class,
		                description = "The starting index of the assets to retrieve (0-based). Defaults to 0 if not specified.",
		                required = false,
		                example = "0"
		            ),
		            @OpenApiParam(
		                name = "limit",
		                type = Long.class,
		                description = "The maximum number of assets to return. Must be non-negative and not exceed 1000. If not specified, returns the first page (up to 1000 assets).",
		                required = false,
		                example = "100"
		            ),
		            @OpenApiParam(
		                name = "expand",
		                type = String.class,
		                description = "Set to 'metadata' to return each venue asset as {id, metadata} instead of an id string. With scope=own, each item also carries its metadata.",
		                required = false,
		                example = "metadata"
		            ),
		            @OpenApiParam(
		                name = "scope",
		                type = String.class,
		                description = "Set to 'own' to list the authenticated caller's own a/ assets instead of the venue catalogue: each item is {id, ref, name, type, description}, where ref is <caller DID>/a/<hash>.",
		                required = false,
		                example = "own"
		            ),
		            @OpenApiParam(
		                name = "kind",
		                type = String.class,
		                description = "Restrict the listing to 'operation' (assets carrying an operation) or 'data' (those that do not). Offsets and total apply to the filtered listing.",
		                required = false,
		                example = "data"
		            )
		        },
		        responses = {
		            @OpenApiResponse(
		                status = "200",
			            description = "A JSON object with total, offset, limit, and an items array of fully-qualified venue asset references.",
		                content = {
		                    @OpenApiContent(
		                        type = "application/json",
		                        from = Object.class
		                    )
		                }
		            ),
		            @OpenApiResponse(
		                status = "400",
		                description = "Bad request due to invalid offset, negative limit, or too many assets requested (exceeding 1000).",
		                content = {
		                    @OpenApiContent(
		                        type = ApiErrors.PROBLEM_JSON,
		                        from = ErrorResponse.class
		                    )
		                }
		            )
		        })
	protected void getAssets(Context ctx) {
		// scope=own|mine lists the authenticated caller's own a/ assets (populated
		// by asset:store / asset:pin), job-free (#382) — distinct from the default,
		// which lists the venue-level asset catalog.
		String scope = ctx.queryParam("scope");
		if ("own".equals(scope) || "mine".equals(scope)) {
			getOwnAssets(ctx);
			return;
		}
		String expand = ctx.queryParam("expand");
		boolean expandMetadata = "metadata".equals(expand);
		if (expand != null && !expandMetadata) {
			buildError(ctx, 400, "Unsupported asset expansion: " + expand);
			return;
		}
		long offset=-1;
		long limit=-1;
		Map<Object,Object> result=new HashMap<>();

		try {
			String off = ctx.queryParam("offset");
			if (off!=null) offset=Long.parseLong(off);
			String lim = ctx.queryParam("limit");
			if (lim!=null) {
				limit=Long.parseLong(lim);
				if (limit<0) throw new BadRequestResponse("Negative limit");
			}
		} catch (NumberFormatException | NullPointerException e) {
			buildError(ctx,400,"Invalid offset or limit");
			return;
		}

		// kind restricts the listing to assets that carry an operation, or to
		// those that do not. Without it nothing changes — same call, same cost.
		String kind = ctx.queryParam("kind");
		Boolean wantOperations;
		if (kind == null) {
			wantOperations = null;
		} else if ("operation".equals(kind)) {
			wantOperations = Boolean.TRUE;
		} else if ("data".equals(kind)) {
			wantOperations = Boolean.FALSE;
		} else {
			buildError(ctx, 400, "Unsupported asset kind: " + kind);
			return;
		}

		// A filtered listing is selected before it is paged: an offset has to
		// count entries the caller asked for, and `total` has to be the size of
		// the filtered listing, not of the catalogue it was drawn from. That
		// means classifying the whole catalogue here — a local pass over
		// in-memory records, and the point of the exercise is that it replaces
		// sending every operation definition to a client that discards them.
		List<Hash> matching = null;
		if (wantOperations != null) {
			matching = new ArrayList<>();
			for (Hash h : venue.listAssetIDs(0, venue.getAssetCount())) {
				try {
					Asset a = venue.getAsset(h);
					if (a == null) continue;
					boolean isOperation = a.meta().get(Fields.OPERATION) != null;
					if (isOperation == wantOperations.booleanValue()) matching.add(h);
				} catch (IOException e) {
					storageFailure(ctx, "Retrieving venue asset " + engine().assetDIDURL(h), e);
					return;
				}
			}
		}

		long n = (matching != null) ? matching.size() : venue.getAssetCount();
		result.put(Fields.TOTAL, n);

		long start=Math.max(0, offset);
		// No explicit limit → return the first page (capped at 1000) rather than
		// erroring on catalogs larger than the cap. An explicit over-cap limit is
		// still rejected so callers don't silently receive fewer than requested.
		long actualLimit;
		if (limit<0) {
			actualLimit=Math.min(Math.max(0, n-start), 1000);
		} else {
			if (limit>1000) throw new BadRequestResponse("Too many assets requested: "+limit);
			actualLimit=limit;
		}
		result.put(Fields.OFFSET, start);
		result.put(Fields.LIMIT, actualLimit);

		List<Hash> assetIDs = (matching != null)
			? matching.subList((int) Math.min(start, n), (int) Math.min(start + actualLimit, n))
			: venue.listAssetIDs(start, actualLimit);
		ArrayList<Object> assetsList=new ArrayList<>();
		for (Hash h : assetIDs) {
			// A venue-CAS listing must round-trip through the general resolver.
			// A bare hash is caller-relative (the caller's a/), so returning one
			// here would silently change namespace when passed to GET assets/<ref>.
			String id = engine().assetDIDURL(h).toString();
			if (!expandMetadata) {
				assetsList.add(id);
				continue;
			}
			try {
				Asset asset = venue.getAsset(h);
				if (asset == null) {
					buildError(ctx, 500, "Listed venue asset is unavailable: " + id);
					return;
				}
				Map<Object, Object> item = new HashMap<>();
				item.put(Fields.ID, id);
				item.put(Fields.METADATA, asset.meta());
				assetsList.add(item);
			} catch (IOException e) {
				storageFailure(ctx, "Retrieving venue asset " + id, e);
				return;
			}
		}
		result.put(Fields.ITEMS, assetsList);

		buildResult(ctx,result);
	}

	/** {@code GET /assets?scope=own}: the authenticated caller's own a/ assets,
	 *  the asset:list read exposed job-free (#382). */
	protected void getOwnAssets(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		AMap<AString, ACell> input = Maps.empty();
		try {
			String off = ctx.queryParam("offset");
			if (off != null) input = input.assoc(Fields.OFFSET, CVMLong.create(Long.parseLong(off)));
			String lim = ctx.queryParam("limit");
			if (lim != null) input = input.assoc(Fields.LIMIT, CVMLong.create(Long.parseLong(lim)));
		} catch (NumberFormatException e) {
			buildError(ctx, 400, "Invalid offset or limit");
			return;
		}
		String type = ctx.queryParam("type");
		if (type != null) input = input.assoc(Fields.TYPE, Strings.create(type));
		String expand = ctx.queryParam("expand");
		boolean expandMetadata = "metadata".equals(expand);
		if (expand != null && !expandMetadata) {
			buildError(ctx, 400, "Unsupported asset expansion: " + expand);
			return;
		}
		AssetAdapter asset = (AssetAdapter) engine().getAdapter("asset");
		buildResult(ctx, 200, asset.listOwnAssets(rctx, input, expandMetadata));
	}

	@OpenApi(path = ROUTE + "assets",
			methods = HttpMethod.POST,
			tags = { "Covia"},
			summary = "Add a Covia asset", 
			requestBody = @OpenApiRequestBody(
					description = "Asset metadata",
					content= @OpenApiContent(
							type = "application/json" ,
							from = Object.class
					)),
			operationId = CoviaAPI.ADD_ASSET,
			responses = {
					@OpenApiResponse(
							status = "201", 
							description = "Account metadata registered", 
							content = {
								@OpenApiContent(
										type = "application/json", 
										from = String.class) })
					})	
	protected void addAsset(Context ctx) {
		try {
			// Enforces the asset-store capability (consistent with the asset:store
			// operation, AssetAdapter.handleStore) — registering new metadata is a
			// write and must not be reachable by the default read-only public scope.
			RequestContext rctx = AuthMiddleware.callerContext(ctx);
			engine().requireAuthority(rctx, Namespace.A, Abilities.ASSET_STORE);

			AString meta=Strings.fromStream(ctx.bodyInputStream());
			// A caller-created asset belongs to that caller's /a namespace. Venue
			// catalog assets are installed internally and addressed explicitly.
			Hash id=engine().storeUserAsset(meta, null, rctx);
			buildResult(ctx,201,id.toHexString());
			ctx.header("Location",ROUTE+"assets/"+id.toHexString());
		} catch (AuthException e) {
			buildError(ctx,403,"Not authorised to register asset metadata");
		} catch (ClassCastException | IOException | ParseException e) {
			throw new BadRequestResponse("Unable to parse asset metadata: "+e.getMessage());
		}
	}
	

	@OpenApi(path = ROUTE + "assets/{ref}",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get Covia asset metadata given an asset reference.",
			operationId = CoviaAPI.GET_ASSET,
			queryParams = {
					@OpenApiParam(
							name = "namespace",
							description = "Set to \"venue\" to look a bare hash up in the venue's "
									+ "own asset catalog (equivalent to <venueDID>/a/<hash>) "
									+ "instead of the caller's namespace.",
							required = false,
							type = String.class,
							example = "venue") },
			pathParams = {
					@OpenApiParam(
							name = "ref",
							description = "Asset reference, resolved the same way invoke resolves "
									+ "operation references. A bare CAD3 hash or a/<hash> is "
									+ "caller-relative: it names the asset in the requesting "
									+ "caller's own a/ namespace (<callerDID>/a/<hash>), so a "
									+ "hash registered by another principal, or requested "
									+ "anonymously, is 404 here. There is no global lookup by "
									+ "hash. Address another owner's asset explicitly as "
									+ "<ownerDID>/a/<hash> (a UCAN grant is required for a "
									+ "non-public owner), or use ?namespace=venue for the venue "
									+ "catalog. Workspace/operation paths (w/…, o/…) and DID "
									+ "URLs resolve with their explicit owner semantics.",
							required = true,
							type = String.class,
							example = "a/1234567812345678123456781234567812345678123456781234567812345678") })
	protected void getAsset(Context ctx) {
		String ref=ctx.pathParam("ref");
		if (ref==null || ref.isEmpty()) throw new BadRequestResponse("Missing asset reference");
		if ("venue".equals(ctx.queryParam("namespace"))) {
			Hash hash = Hash.parse(ref);
			if (hash == null) {
				buildError(ctx,400,"Venue catalog lookup requires a bare asset hash");
				return;
			}
			try {
				Asset asset = venue.getAsset(hash);
				if (asset == null) {
					buildError(ctx,404,"Venue asset not found: "+ref);
					return;
				}
				ctx.header("ETag","\"0x"+hash.toHexString()+"\"");
				ctx.result(asset.getMetadata().toString());
				ctx.status(200);
			} catch (IOException e) {
				storageFailure(ctx, "Retrieving venue asset", e);
			}
			return;
		}

		serveAssetMeta(ctx, ref);
	}

	/**
	 * Serves the metadata for an asset reference (any lattice address form).
	 * The body of {@link #getAsset}, shared with the legacy content route's
	 * disambiguation path (a non-hash {@code {id}} there is really a metadata
	 * ref whose final segment is {@code content}, #368).
	 */
	private void serveAssetMeta(Context ctx, String ref) {
		// Caller identity comes from authentication; UCAN grants arrive separately.
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		rctx = engine().withTransportGrants(rctx,
			AuthMiddleware.headerUcans(ctx));

		try {
			Asset asset=resolveAssetReference(ref, rctx);
			if (asset==null) {
				buildError(ctx,404,"Asset not found: "+ref);
				return;
			}
			// Return the resolved content-addressed id alongside the metadata, so a
			// caller who asked by mutable path still gets a verifiable handle. The
			// CAD3 value hash is formatting-independent — an ETag is the idiomatic
			// home for it.
			Hash resolvedId=asset.getID();
			if (resolvedId!=null) ctx.header("ETag","\"0x"+resolvedId.toHexString()+"\"");
			ctx.result(asset.getMetadata().toString());
			ctx.status(200);
		} catch (AuthException e) {
			buildError(ctx,403,"Not authorised to read asset: "+ref);
		} catch (IOException e) {
			storageFailure(ctx, "Retrieving asset", e);
		}
	}

	/**
	 * Resolves an asset reference to an Asset, accepting any lattice address —
	 * a bare hash, {@code a/<hash>}, a workspace/operation path ({@code w/…},
	 * {@code o/…}), or a DID URL — the same addressing scheme {@code invoke}
	 * uses. An asset by hash is read as an asset's metadata, with
	 * {@code asset/read} or {@code crud/read} over it
	 * ({@link Engine#requireMetadataRead}, as the {@code asset:get} operation
	 * reads it), and any other lattice address as data, where it lives
	 * ({@link Engine#requirePathRead});
	 * cross-DID reads are satisfied by a UCAN grant presented through the
	 * request's proof channel.
	 *
	 * @param ref Asset reference (lattice address or bare hash)
	 * @param ctx Request context (caller identity, grant scope, proofs)
	 * @return the resolved Asset, or null if the reference resolves to nothing
	 *         or to a non-asset value
	 */
	private Asset resolveAssetReference(String given, RequestContext ctx) throws IOException {
		AString refStr = engine().expandPath(Strings.create(given));
		String ref = refStr.toString();
		if (covia.adapter.AssetAdapter.parseAssetId(refStr) != null) {
			engine().requireMetadataRead(ctx, refStr);
		} else if (ref.startsWith("did:") && !engine().isLocalDIDResource(refStr)) {
			engine().requireResourceAccess(ctx, refStr, Abilities.ASSET_READ);
		} else {
			engine().requirePathRead(ctx, refStr);
		}

		// Caller-relative content-addressed forms (bare hex and a/<hash>) — fetch
		// the stored record so the returned bytes are byte-identical to the legacy
		// assets/<hash> route, keeping content-addressed lookups self-verifying.
		Hash hash = parseCallerAssetId(ref);
		if (hash != null) {
			AString owner = engine().requireLocalAssetRead(ctx, refStr);
			AVector<?> record = engine().getAssetRecord(hash, owner);
			if (record == null) return null;
			AString metadata = RT.ensureString(record.get(AssetStore.POS_JSON));
			return (metadata != null) ? Asset.create(hash, metadata) : null;
		}

		// Any other lattice address — resolve via the universal resolver (the same
		// path invoke and covia:read use) and interpret the value as metadata.
		// Read checked above.
		ACell value = engine().resolvePathUnchecked(refStr, ctx);
		if (value instanceof AMap) {
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> meta = (AMap<AString, ACell>) value;
			return Asset.fromMeta(meta);
		}
		// Remote / named DID-URL bindings aren't in the local lattice — fetch the
		// hash-verified definition from the publishing venue.
		if (ref.startsWith("did:")) {
			return engine().resolveAssetUnchecked(refStr, ctx);
		}
		return null;
	}

	/**
	 * Strict parse of a caller-relative content-addressed asset id: a bare hex
	 * CAD3 hash or {@code a/<hash>}. DID URLs and mutable lattice paths return
	 * null and are resolved with their explicit owner/path semantics.
	 */
	private static Hash parseCallerAssetId(String ref) {
		if (ref == null) return null;
		AString name = Strings.create(ref);
		return (covia.venue.Engine.ownerOf(name) != null) ? null : covia.adapter.AssetAdapter.parseAssetId(name);
	}
	
	@OpenApi(path = ROUTE + "assets/{id}/content",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get the content of a Covia data asset by content-addressed hash. "
					+ "Legacy single-segment route: prefer content/{id}, which accepts any asset reference.",
			deprecated = true,
			operationId = CoviaAPI.GET_CONTENT,
			queryParams = {
					@OpenApiParam(
							name = "inline",
							description = "Add if the Content-Disposition should be set to inline",
							required = false,
							type = String.class,
							example = "true")
			},
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Asset ID, as a hex string.",
							required = true,
							type = String.class,
							example = "0x1234567812345678123456781234567812345678123456781234567812345678") },
			responses = {
					@OpenApiResponse(
							status = "200",
							description = "Content returned")
					})
	protected void getContent(Context ctx) {
		String id=ctx.pathParam("id");
		// {id} is single-segment, so only hash forms (bare hex, a/<hash>) ever
		// worked here. A non-hash id means this route's suffix grammar mis-ate a
		// metadata read for a ref whose final segment is "content" (e.g.
		// /assets/w/content is the metadata of w/content). Hash and path grammars
		// cannot collide, so the disambiguation is exact (#368).
		if (parseCallerAssetId(id)==null && !"venue".equals(ctx.queryParam("namespace"))) {
			serveAssetMeta(ctx, id+"/content");
			return;
		}
		serveContent(ctx, id);
	}

	@OpenApi(path = ROUTE + "content/{ref}",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get bytes for any resolvable content reference.",
			operationId = CoviaAPI.GET_CONTENT_REF,
			queryParams = {
					@OpenApiParam(
							name = "inline",
							description = "Add if the Content-Disposition should be set to inline",
							required = false,
							type = String.class,
							example = "true")
			},
			pathParams = {
					@OpenApiParam(
							name = "ref",
							description = "Content reference: an asset hash/path/DID URL, a workspace "
									+ "path, file:/<root>/<path>, dlfs/<drive>/<path>, or an "
									+ "owner-scoped DID/DLFS path.",
							required = true,
							type = String.class,
							example = "w/skills/reviewer") },
			responses = {
					@OpenApiResponse(
							status = "200",
							description = "Content returned")
					})
	protected void getContentByRef(Context ctx) {
		serveContent(ctx, ctx.pathParam("ref"));
	}

	/**
	 * Serves asset content for any reference form: the canonical
	 * {@code content/<ref>} route and the hash-form legacy route both
	 * land here. Hash-form refs read the caller's asset record directly
	 * (byte-identical to the historical route); every other lattice address
	 * resolves through the same universal resolver as the metadata route and
	 * serves whatever content the resolved value carries — inline, CAS blob,
	 * or provider-backed (file/DLFS), with a declared sha256 pin verified (#368).
	 */
	private void serveContent(Context ctx, String id) {
		try {
			if ("venue".equals(ctx.queryParam("namespace"))) {
				Hash venueAssetID=Hash.parse(id);
				if (venueAssetID==null) {
					buildError(ctx,400,"Venue catalog lookup requires a bare asset hash");
					return;
				}
				Asset asset=venue.getAsset(venueAssetID);
				if (asset==null) {
					buildError(ctx,404,"Venue asset not found: "+id);
					return;
				}
				AMap<AString,ACell> meta=asset.meta();
				if (!meta.containsKey(Fields.CONTENT)) {
					buildError(ctx,404,"Asset metadata does not specify any content object: "+id);
					return;
				}
				AContent content=asset.getContent();
				if (content==null) {
					buildError(ctx,404,"Asset did not have any content available: "+id);
					return;
				}
				sendContent(ctx, meta.get(Fields.CONTENT),
					new covia.venue.storage.ContentProvider.Resolved(content, null));
				return;
			}

			RequestContext rctx = AuthMiddleware.callerContext(ctx);
			rctx = engine().withTransportGrants(rctx,
				AuthMiddleware.headerUcans(ctx));
			AString ref = Strings.create(id);

			Hash assetID=parseCallerAssetId(id);
			if (assetID!=null) {
				AString readAs = engine().requireLocalAccess(rctx, ref, Abilities.ASSET_READ);
				AVector<?> record = engine().getAssetRecord(assetID, readAs);
				if (record==null) {
					buildError(ctx,404,"Asset not found: "+id);
					return;
				}

				AMap<AString,ACell> meta=RT.ensureMap(record.get(AssetStore.POS_META));
				if (meta==null) {
					buildError(ctx,500,"Stored asset metadata is invalid: "+id);
					return;
				}
				if (!meta.containsKey(Fields.CONTENT)) {
					buildError(ctx,404,"Asset metadata does not specify any content object: "+id);
					return;
				}

				covia.venue.storage.ContentProvider.Resolved resolved =
					engine().resolveContent(ref, rctx);
				if (resolved==null) {
					buildError(ctx,404,"Asset did not have any content available: "+id);
					return;
				}
				sendContent(ctx, meta.get(Fields.CONTENT), resolved);
				return;
			}

			// Any other lattice or provider address (w/…, v/…, o/…, file://,
			// dlfs/…, DID URL): resolve through the shared content seam. Providers
			// enforce their native capability; asset/lattice refs enforce asset/read
			// inside Engine.resolveContent. Metadata is resolved separately only for
			// content.contentType / fileName headers; a provider ref may have no
			// asset metadata at all. Content resolution checks access first.
			covia.venue.storage.ContentProvider.Resolved resolved =
				engine().resolveContent(ref, rctx);
			AMap<AString,ACell> meta = RT.ensureMap(engine().resolvePathUnchecked(ref, rctx));
			if (resolved==null) {
				if (meta==null) buildError(ctx,404,"Asset not found: "+id);
				else if (!meta.containsKey(Fields.CONTENT)) buildError(ctx,404,"Asset metadata does not specify any content object: "+id);
				else buildError(ctx,404,"Asset did not have any content available: "+id);
				return;
			}
			sendContent(ctx, (meta!=null)?meta.get(Fields.CONTENT):null, resolved);
		} catch (AuthException e) {
			// Relay the real Capability-denied message (#253) rather than a
			// canned string — this is the one job-free route DLFS content
			// preview/download go through, and callers need to see why.
			buildError(ctx,403,e.getMessage());
		} catch (IOException e) {
			storageFailure(ctx, "Retrieving asset content", e);
		}
	}

	/**
	 * Sets the content headers — {@code content.contentType} (falling back to
	 * the resolver's declared type), optional inline disposition and filename —
	 * and streams the resolved content.
	 */
	private void sendContent(Context ctx, ACell contentMeta,
			covia.venue.storage.ContentProvider.Resolved resolved) throws IOException {
		// Stored bytes leave as this origin: never let a browser sniff them into script.
		covia.venue.server.SecurityHeaders.content(ctx, engine().config());
		ACell contentType=(contentMeta==null)?null:RT.getIn(contentMeta,Fields.CONTENT_TYPE);
		if (contentType instanceof AString ct) {
			ctx.contentType(ct.toString());
		} else if (resolved.contentType()!=null) {
			ctx.contentType(resolved.contentType());
		}
		if (ctx.queryParam("inline")!=null) {
			ctx.header("Content-Disposition","inline");
		}
		ACell fileName=(contentMeta==null)?null:RT.getIn(contentMeta,Fields.FILE_NAME);
		if (fileName instanceof AString fn) {
			ctx.header("filename",fn.toString());
		}
		StreamedBody.send(ctx, resolved.content().getInputStream());
		ctx.status(200);
	}
	
	@OpenApi(path = ROUTE + "assets/{id}/content", 
			methods = HttpMethod.PUT, 
			tags = { "Covia"},
			summary = "Put the content of a Covia asset. This must match the content-hash stored in the asset.", 
			operationId = CoviaAPI.PUT_CONTENT,
			pathParams = {
					@OpenApiParam(
							name = "id", 
							description = "Asset ID, as a hex string.", 
							required = true, 
							type = String.class, 
							example = "0x1234567812345678123456781234567812345678123456781234567812345678") },
			responses = {
					@OpenApiResponse(
							status = "200", 
							description = "Content stored")
					})	
	protected void putContent(Context ctx) {
		String idString=ctx.pathParam("id");
		try {
			Hash assetID=parseCallerAssetId(idString);
			if (assetID==null) {
				buildError(ctx,400,"Invalid caller asset reference: "+idString);
				return;
			}

			RequestContext rctx = AuthMiddleware.callerContext(ctx);
			rctx = engine().withTransportGrants(rctx,
				AuthMiddleware.headerUcans(ctx));
			AString ref = Strings.create(idString);
			AString writeAs=engine().requireLocalAccess(rctx, ref, Abilities.ASSET_STORE);
			AVector<?> record=engine().getAssetRecord(assetID, writeAs);
			if (record==null) {
				buildError(ctx,404,"Asset not found: "+idString);
				return;
			}
			AString metadata=RT.ensureString(record.get(AssetStore.POS_JSON));
			if (metadata==null) {
				buildError(ctx,500,"Stored asset metadata is invalid: "+idString);
				return;
			}
			Asset asset=Asset.create(assetID, metadata);

			AMap<AString,ACell> meta=asset.meta();
			if (!meta.containsKey(Fields.CONTENT)) {
				buildError(ctx,404,"Asset metadata does not specify any content object: "+idString);
				return;
			}

			InputStream is=ctx.bodyInputStream();
			Hash contentHash= engine().putContent(asset,is);
			buildResult(ctx,200,contentHash);

		} catch (AuthException e) {
			buildError(ctx,403,"Not authorised to store asset content: "+idString);
		} catch (InvalidInputException e) {
			this.buildError(ctx, 400, "Cannot PUT asset content: "+e.getMessage());
		} catch (IOException e) {
			storageFailure(ctx, "Storing asset content", e);
		}
	}

	@OpenApi(path = ROUTE + "run",
			methods = HttpMethod.POST,
			tags = { "Covia"},
			summary = "Run a Covia operation and return its result",
			description = "Runs an operation and waits for its result. Unlike /invoke, "
					+ "this result-oriented API does not return a Job handle. Execution still "
					+ "uses the normal Job lifecycle internally: mutating or unclassified "
					+ "operations are recorded, while operation.readOnly=true may use a "
					+ "transient Job unless operation.internal=false or venue policy forces "
					+ "read-only recording. Set private=true to force a transient Job when the "
					+ "venue enables private jobs; the call must then run to completion because "
					+ "there is no persistent Job ID to recover or poll. The Java API is "
					+ "asynchronous (CompletableFuture); "
					+ "this HTTP request remains open until the operation completes.",
			requestBody = @OpenApiRequestBody(
				description = "Run request: operation reference and its input",
				content = @OpenApiContent(type = "application/json", from = InvokeRequest.class)),
			operationId = CoviaAPI.RUN,
			responses = {
				@OpenApiResponse(status = "200", description = "Operation output",
					content = @OpenApiContent(type = "application/json", from = Object.class)),
				@OpenApiResponse(status = "400", description = "Malformed request, or the job failed with "
					+ "the reason the message gives, an authority check inside the operation included. "
					+ "A failed job may have had side effects before it failed"),
				@OpenApiResponse(status = "403", description = "The venue refused the run before the operation started"),
				@OpenApiResponse(status = "500", description = "The job failed unexpectedly: a venue error. "
					+ "It may have had side effects before it failed"),
				@OpenApiResponse(status = "503", description = "Venue shutting down; retry once it is back")
			})
	protected void runOperation(Context ctx) {
		// Direct operation results may contain owner-requested plaintext secrets.
		ctx.header("Cache-Control", "private, no-store");
		ACell req;
		try {
			req = JSON.parseJSON5(ctx.body());
		} catch (Exception e) {
			buildError(ctx, 400, "Request body is not valid JSON: " + e.getMessage());
			return;
		}

		AString op = RT.ensureString(RT.getIn(req, Fields.OPERATION));
		if (op == null) {
			buildError(ctx, 400, "Run request requires an 'operation' parameter as a String");
			return;
		}
		ACell input = RT.getIn(req, Fields.INPUT);
		ACell privateCell = RT.getIn(req, Fields.PRIVATE);
		if (privateCell != null && !(privateCell instanceof CVMBool)) {
			buildError(ctx, 400, "Run request 'private' parameter must be a Boolean");
			return;
		}
		boolean privateJob = CVMBool.TRUE.equals(privateCell);
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		AVector<ACell> ucans;
		try {
			ucans = AuthMiddleware.bodyUcans(req);
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
			return;
		}
		rctx = engine().withTransportGrants(rctx, ucans);

		JobManager.Run run = engine().jobs().startRun(op, input, rctx, privateJob);
		try {
			ACell result = run.result().join();
			buildResult(ctx, 200, result);
		} catch (java.util.concurrent.CompletionException e) {
			Throwable cause = (e.getCause() != null) ? e.getCause() : e;
			if (run.job() != null) {
				// The venue accepted the run; the operation then failed. However
				// it failed, that is the job's outcome, not an HTTP refusal: the
				// venue's own failure (a fault the job reported, or its data
				// failing an integrity check), or the operation's stated reason.
				CoviaException reported = run.job().report(cause);
				boolean venueFailure = CoviaException.isVenueFailure(reported);
				ApiErrors.write(ctx, venueFailure ? 500 : 400,
					venueFailure ? reported.getMessage() : "Error running operation: " + reported.getMessage(),
					run.job().getErrorCode(), run.job().getInfo());
			} else if (cause instanceof AuthException) {
				buildError(ctx, 403, cause.getMessage());
			} else if (cause instanceof ShuttingDownException) {
				buildError(ctx, 503, cause.getMessage());
			} else if (cause instanceof covia.exception.RemoteFetchException) {
				buildError(ctx, 502, cause.getMessage());
			} else if (AAdapter.isExpectedFailure(cause)) {
				// The run was refused for its own stated reason.
				buildError(ctx, 400, "Error running operation: " + cause.getMessage());
			} else {
				// A fault reported where it happened, or the venue's own in
				// handling this request: the server answers both
				throw e;
			}
		}
	}
	
	@OpenApi(path = ROUTE + "invoke",
			methods = HttpMethod.POST,
			tags = { "Covia"},
			summary = "Invoke a Covia operation",
			description = "Looks up an operation reference and creates a Job that tracks its execution. "
					+ "Requires invoke on that reference or a containing operation tree. This grants "
					+ "no authority over resources used by the operation, which checks the caller's "
					+ "authority independently. Directly bound tools need their action authority "
					+ "without this arbitrary-reference permission. "
					+ "EVERY invocation is asynchronous by default: the response is the job "
					+ "record (201, with a Location header for the job), which the caller polls "
					+ "via GET /jobs/{id} (or subscribes via /jobs/{id}/sse) until it reaches a "
					+ "terminal status carrying the output. Pass wait (query parameter or body "
					+ "field) for a synchronous response: true waits up to the 120s cap, a "
					+ "non-negative integer waits up to that many milliseconds (clamped to the "
					+ "cap); any other value is rejected with 400. If the job finishes within "
					+ "the window the finished record is returned directly (200); otherwise the "
					+ "current record is returned (201) and the caller "
					+ "continues polling. This contract applies uniformly, including to "
					+ "meta-operations: e.g. grid:jobResult itself returns a local job that "
					+ "completes with the remote job's result (it supports an op-level timeout "
					+ "input for bounded waits). Invoke always creates a durable Job; callers "
					+ "that only want an operation result should use POST /api/v1/run.",
			queryParams = {
					@OpenApiParam(name = "wait", example = "true",
							description = "Synchronous invoke: 'true' waits up to the 120s cap; a non-negative integer waits up to that many milliseconds (clamped). May also be passed as a body field; any other value is a 400.")
			},
			requestBody = @OpenApiRequestBody(
					description = "Invoke request",
					content= @OpenApiContent(
							type = "application/json" ,
							from = InvokeRequest.class,
							exampleObjects = {
								@OpenApiExampleProperty(name = "operation", value = "random"),
								@OpenApiExampleProperty(name = "input",
										objects = {
												@OpenApiExampleProperty(name = "length", value = "8")
										})
							}
					)),
			operationId = CoviaAPI.INVOKE,
			responses = {
					@OpenApiResponse(
							status = "201",
							description = "Operation invoked asynchronously: a job status record is returned and the Location header names the job to poll. A Job ID is 16 bytes, written in hex.",
							content = {
								@OpenApiContent(
										type = "application/json",
										from = InvokeResult.class) }),
					@OpenApiResponse(
							status = "200",
							description = "With wait=true: the job completed within the wait window and the finished record (including output) is returned directly.",
							content = {
								@OpenApiContent(
										type = "application/json",
										from = InvokeResult.class) })
					})
	protected void invokeOperation(Context ctx) {
		// A malformed body is the caller's error: 400, never the generic 500.
		ACell req;
		try {
			req = JSON.parseJSON5(ctx.body());
		} catch (Exception e) {
			buildError(ctx, 400, "Request body is not valid JSON: " + e.getMessage());
			return;
		}

		AString op=RT.ensureString(RT.getIn(req, "operation"));
		if (op==null) {
			this.buildError(ctx, 400, "Invoke request requires an 'operation' parameter as a String");
			return;
		}
		ACell input=RT.getIn(req, "input");
		RequestContext rctx = AuthMiddleware.callerContext(ctx);

		// Authentication has already selected the caller. Body UCANs are grants
		// only: they cannot authenticate, select a namespace, or instruct execution.
		AVector<ACell> ucans;
		try {
			ucans = AuthMiddleware.bodyUcans(req);
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
			return;
		}
		rctx = engine().withTransportGrants(rctx, ucans);

		try {
			// Wait window: `wait` (query param or body field) is boolean or an
			// integer number of milliseconds — true = the full 120s window,
			// an integer = that many ms (clamped to the cap). Parsed BEFORE the
			// operation is invoked so a malformed value rejects with 400 without
			// creating a job. See parseWaitMs.
			long waitMs = parseWaitMs(ctx.queryParam("wait"), RT.getIn(req, "wait"));
			if (CVMBool.TRUE.equals(RT.getIn(req, Fields.PRIVATE))) {
				buildError(ctx, 400, "invoke always creates a durable Job; use /api/v1/run when only the result is required");
				return;
			}

			Job job=engine().jobs().submitOperation(op,input,rctx);
			boolean completedWithinWait = awaitCompletion(job, waitMs);

			this.buildResult(ctx, completedWithinWait ? 200 : 201, Attribution.inFull(job.getData(), JobManager.accountOf(job)));
			ctx.header("Location",ROUTE+"jobs/"+job.getID().toHexString());
		} catch (AuthException e) {
			this.buildError(ctx, 403, e.getMessage());
		} catch (ShuttingDownException e) {
			this.buildError(ctx, 503, e.getMessage());
		} catch (covia.exception.RemoteFetchException e) {
			// Resolving the operation required fetching a definition from another
			// venue, and that upstream fetch failed — a gateway error, not "the
			// operation does not exist" (#174). The message names the venue.
			this.buildError(ctx, 502, e.getMessage());
		} catch (FaultException e) {
			// A fault, reported where it happened, is the server handler's to answer
			throw e;
		} catch (CoviaException e) {
			// Any other expected refusal of the invocation; anything else is a
			// fault, which the server's handler reports
			this.buildError(ctx, 400, "Error invoking operation: " + e.getMessage());
		}
	}

	/** Max wait window for a synchronous invoke (ms). A waiting request holds a
	 *  server thread, so the cap is a resource guard, not a convenience — clients
	 *  wanting longer waits poll {@code /jobs/{id}} or subscribe via SSE. */
	static final long MAX_WAIT_MS = 120_000;

	/**
	 * Waits for successful completion and latches the outcome at the wait
	 * boundary. Do not decide from {@link Job#isComplete()} afterwards: under
	 * load the request thread may be descheduled after a timeout while the job
	 * finishes, which must still produce the asynchronous 201 response.
	 */
	static boolean awaitCompletion(Job job, long waitMs) {
		if (waitMs <= 0) return false;
		try {
			job.awaitResult(waitMs);
			return job.isComplete();
		} catch (Exception e) {
			// Timeout or failure — return the current record for polling.
			return false;
		}
	}

	/**
	 * Parses the invoke {@code wait} parameter, following the same convention as
	 * the op-level {@code wait} on {@code agent:request}/{@code agent:trigger}:
	 * absent/false = 0 (asynchronous, the default); boolean {@code true} = the
	 * full {@link #MAX_WAIT_MS} window; a non-negative integer = that many
	 * milliseconds, clamped to the cap. Accepted from the query string
	 * ({@code ?wait=true}, {@code ?wait=5000}) or the request body
	 * ({@code "wait": true}, {@code "wait": 5000}; boolean/numeric strings
	 * accepted for JSON-over-HTTP clients). Anything else — negative numbers,
	 * non-numeric strings, other types — is a malformed request and throws;
	 * bad inputs are rejected, never silently treated as absent.
	 *
	 * @param queryParam Raw {@code wait} query parameter (may be null)
	 * @param bodyField {@code wait} field from the request body (may be null)
	 * @return Wait window in ms; 0 for the default asynchronous behaviour
	 * @throws InvalidInputException if {@code wait} is present but malformed
	 */
	static long parseWaitMs(String queryParam, ACell bodyField) {
		if (queryParam != null) return parseWaitToken(queryParam);
		if (bodyField == null) return 0;
		if (convex.core.data.prim.CVMBool.TRUE.equals(bodyField)) return MAX_WAIT_MS;
		if (convex.core.data.prim.CVMBool.FALSE.equals(bodyField)) return 0;
		if (bodyField instanceof convex.core.data.prim.CVMLong l) return clampWait(l.longValue());
		if (bodyField instanceof AString s) return parseWaitToken(s.toString());
		throw new InvalidInputException(
			"Invalid wait value: expected boolean or milliseconds, got " + bodyField.getClass().getSimpleName());
	}

	/** Parses a textual {@code wait} token: {@code true}/{@code false} or a
	 *  non-negative integer (ms). Anything else throws. */
	private static long parseWaitToken(String token) {
		if ("true".equals(token)) return MAX_WAIT_MS;
		if ("false".equals(token)) return 0;
		try {
			return clampWait(Long.parseLong(token));
		} catch (NumberFormatException e) {
			throw new InvalidInputException(
				"Invalid wait value: expected true, false or milliseconds, got '" + token + "'");
		}
	}

	private static long clampWait(long ms) {
		if (ms < 0) throw new InvalidInputException("Invalid wait value: negative milliseconds " + ms);
		return Math.min(ms, MAX_WAIT_MS);
	}

	/** Optional lookup namespace, never a change of authenticated principal. */
	public static AString jobOwner(Context ctx) {
		String owner = ctx.queryParam("owner");
		return owner == null ? null : Strings.create(owner);
	}

	@OpenApi(path = ROUTE + "jobs/{id}",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get the current Covia job status.",
			operationId = CoviaAPI.GET_JOB,
			pathParams = {
					@OpenApiParam(
							name = "id", 
							description = "Job ID, as created by invoke request.", 
							required = true, 
							type = String.class, 
							example = "0x12345678123456781234567812345678") })	
	protected void getJobStatus(Context ctx) {
		Blob id=Blob.parse(ctx.pathParam("id"));
		if (id==null) {
			buildError(ctx,400,"Job request requires a job ID as a valid hex string");
			return;
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		try {
			AMap<AString,ACell> status=engine().jobs().getJobData(id, rctx, jobOwner(ctx));
			if (status==null) {
				buildError(ctx,404,"Job not found: "+id);
				return;
			}
			buildResult(ctx,200,status);
		} catch (AuthException e) {
			buildError(ctx,403,e.getMessage());
		}
	}
	
	@OpenApi(path = ROUTE + "jobs/{id}",
			methods = HttpMethod.POST,
			tags = { "Covia"},
			summary = "Send a message to a running job. Returns 202 Accepted once the job's adapter has taken the message; "
				+ "for a job mirroring remote work that means the remote end accepted it.",
			operationId = CoviaAPI.SEND_MESSAGE,
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Job ID, as created by invoke request.",
							required = true,
							type = String.class,
							example = "0x12345678123456781234567812345678") },
			requestBody = @OpenApiRequestBody(
					description = "Message content (arbitrary JSON)",
					content= @OpenApiContent(type = "application/json", from = Object.class)),
			responses = {
					@OpenApiResponse(status = "202", description = "Message accepted and queued"),
					@OpenApiResponse(status = "403", description = "Caller lacks job/message authority"),
					@OpenApiResponse(status = "404", description = "Job not found"),
					@OpenApiResponse(status = "400", description = "The id is not a job ID, or the body is not JSON"),
					@OpenApiResponse(status = "409", description = "Job has finished, is not active, does not take messages, or its adapter refused the message"),
					@OpenApiResponse(status = "502", description = "The remote end of a mirrored job did not acknowledge the message; delivery is unknown"),
					@OpenApiResponse(status = "503", description = "The job's backend cannot take the message: not available on this venue, or its agent is misconfigured")
					})
	protected void sendMessage(Context ctx) {
		Blob id = Blob.parse(ctx.pathParam("id"));
		if (id == null) {
			buildError(ctx, 400, "Message delivery requires a job ID as a valid hex string");
			return;
		}
		// A malformed body is the caller's error: 400, never the generic 500.
		ACell message;
		try {
			message = JSON.parseJSON5(ctx.body());
		} catch (Exception e) {
			buildError(ctx, 400, "Request body is not valid JSON: " + e.getMessage());
			return;
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		@SuppressWarnings("unchecked")
		AMap<AString, ACell> msgMap = (message instanceof AMap)
				? (AMap<AString, ACell>) message
				: Maps.of(Fields.CONTENT, message);

		try {
			engine().jobs().deliverMessage(id, msgMap, rctx, jobOwner(ctx));
			Map<String, Object> response = new HashMap<>();
			response.put("status", "queued");
			buildResult(ctx, 202, response);
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (NotFoundException e) {
			buildError(ctx, 404, e.getMessage());
		} catch (InvalidStateException | UnsupportedException e) {
			buildError(ctx, 409, e.getMessage());
		} catch (covia.exception.ResponseException e) {
			buildError(ctx, 502, e.getMessage());
		} catch (UnavailableException | InvalidDefinitionException e) {
			// The job's backend cannot take the message: unloaded, or its agent misconfigured
			buildError(ctx, 503, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "jobs/{id}/cancel", 
			methods = HttpMethod.PUT, 
			tags = { "Covia"},
			summary = "Cancels a job.",
			description = "Cancels a job. An optional JSON body {\"reason\": \"...\"} becomes the job's error, "
				+ "so readers see why it did not complete; without one the error names the job.",
			operationId = CoviaAPI.CANCEL_JOB,
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Job ID, as created by invoke request.",
							required = true,
							type = String.class,
							example = "0x12345678123456781234567812345678") })
	protected void cancelJob(Context ctx) {
		Blob id=Blob.parse(ctx.pathParam("id"));
		if (id==null) {
			buildError(ctx,400,"Job cancellation request requires a job ID as a valid hex string");
			return;
		}
		// The reason is optional: an empty body cancels as before; a body that
		// is present must be JSON — a malformed one is the caller's error.
		String reason = null;
		String body = ctx.body();
		if (body != null && !body.isBlank()) {
			ACell parsed;
			try {
				parsed = JSON.parseJSON5(body);
			} catch (Exception e) {
				buildError(ctx, 400, "Request body is not valid JSON: " + e.getMessage());
				return;
			}
			AString reasonCell = RT.ensureString(RT.getIn(parsed, Fields.REASON));
			if (reasonCell != null) reason = reasonCell.toString();
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		try {
			AMap<AString, ACell> status = engine().jobs().cancelJob(id, rctx, reason, jobOwner(ctx));
			if (status!=null) {
				buildResult(ctx,status);
				ctx.status(200);
			} else {
				buildError(ctx, 404, JobManager.JOB_NOT_FOUND + id);
			}
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidStateException | UnsupportedException e) {
			buildError(ctx, 409, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "jobs/{id}/pause",
			methods = HttpMethod.PUT,
			tags = { "Covia"},
			summary = "Pauses a running job.",
			operationId = CoviaAPI.PAUSE_JOB,
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Job ID, as created by invoke request.",
							required = true,
							type = String.class,
							example = "0x12345678123456781234567812345678") })
	protected void pauseJob(Context ctx) {
		Blob id=Blob.parse(ctx.pathParam("id"));
		if (id==null) {
			buildError(ctx,400,"Pause request requires a job ID");
			return;
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		try {
			AMap<AString, ACell> status = engine().jobs().pauseJob(id, rctx, jobOwner(ctx));
			if (status!=null) {
				buildResult(ctx,status);
				ctx.status(200);
			} else {
				buildError(ctx, 404, JobManager.JOB_NOT_FOUND + id);
			}
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidStateException | UnsupportedException e) {
			buildError(ctx, 409, e.getMessage());
		} catch (UnavailableException e) {
			// The job's adapter is not running here now, and may be again
			buildError(ctx, 503, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "jobs/{id}/resume",
			methods = HttpMethod.PUT,
			tags = { "Covia"},
			summary = "Resumes a paused job.",
			operationId = CoviaAPI.RESUME_JOB,
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Job ID, as created by invoke request.",
							required = true,
							type = String.class,
							example = "0x12345678123456781234567812345678") })
	protected void resumeJob(Context ctx) {
		Blob id=Blob.parse(ctx.pathParam("id"));
		if (id==null) {
			buildError(ctx,400,"Resume request requires a job ID");
			return;
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		try {
			AMap<AString, ACell> status = engine().jobs().resumeJob(id, rctx, jobOwner(ctx));
			if (status!=null) {
				buildResult(ctx,status);
				ctx.status(200);
			} else {
				buildError(ctx, 404, JobManager.JOB_NOT_FOUND + id);
			}
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidStateException | UnsupportedException e) {
			buildError(ctx, 409, e.getMessage());
		} catch (UnavailableException e) {
			// The job's adapter is not running here now, and may be again
			buildError(ctx, 503, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "jobs/{id}/delete",
			methods = HttpMethod.PUT,
			tags = { "Covia"},
			summary = "Deletes a job.",
			description = "Removes the job's record for good. A job that has not finished is cancelled first, "
				+ "as PUT /jobs/{id}/cancel cancels it, so its work stops.",
			operationId = CoviaAPI.DELETE_JOB,
			pathParams = {
					@OpenApiParam(
							name = "id", 
							description = "Job ID, as created by invoke request.", 
							required = true, 
							type = String.class, 
							example = "0x12345678123456781234567812345678") })	
	protected void deleteJob(Context ctx) {
		Blob id=Blob.parse(ctx.pathParam("id"));
		if (id==null) {
			buildError(ctx,400,"Job deletion request requires a job ID as a valid hex string");
			return;
		}
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));

		try {
			boolean deleted=engine().jobs().deleteJob(id, rctx, jobOwner(ctx));
			if (deleted) {
				ctx.status(200);
			} else {
				buildError(ctx, 404, JobManager.JOB_NOT_FOUND + id);
			}
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		}
	}
	
	@OpenApi(path = ROUTE + "jobs/{id}/sse",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "Server-sent events stream of job status updates",
			description = "Streams the job's status record as SSE frames on every status change until "
					+ "the job reaches a terminal state (the final record is the last frame; the stream "
					+ "then closes). Poll-free alternative to GET /jobs/{id} for watching a running job. "
					+ "Authenticated clients send the normal Authorization header; browser clients should "
					+ "consume the stream with fetch/ReadableStream because native EventSource cannot set headers. "
					+ "A missing or */* Accept header is treated as text/event-stream — the /sse path is "
					+ "unambiguous; an explicit non-SSE Accept is rejected with 406.",
			pathParams = { @OpenApiParam(name = "id", description = "Job ID (hex)") },
			operationId = "jobSse")
	protected void jobSse(Context ctx) {
		Blob id = Blob.parse(ctx.pathParam("id"));
		if (id == null) {
			buildError(ctx, 400, "Job request requires a job ID as a valid hex string");
			return;
		}
		// Ownership applies to the stream exactly as to GET /jobs/{id}: the
		// record resolves under the caller's context or not at all.
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		try {
			if (engine().jobs().getJobData(id, rctx, jobOwner(ctx)) == null) {
				buildError(ctx, 404, "Job not found: " + id);
				return;
			}
		} catch (AuthException e) {
			// Match GET /jobs/{id}: ownership denials are ordinary API errors,
			// never unhandled exceptions after an SSE client probes a foreign id.
			buildError(ctx, 403, e.getMessage());
			return;
		}

		// Accept negotiation (#222): default to SSE, never a silent 200.
		String accept = ctx.header("Accept");
		boolean acceptable = accept == null || accept.isBlank()
			|| accept.contains("text/event-stream") || accept.contains("*/*");
		if (!acceptable) {
			buildError(ctx, 406,
				"This endpoint streams Server-Sent Events; send Accept: text/event-stream (or omit the Accept header)");
			return;
		}

		// Mirror io.javalin.http.sse.SseHandler.handle — which hard-requires
		// the Accept header, hence this hand-rolled equivalent. (SseClient's
		// constructor is Kotlin-internal but public in bytecode; Javalin is
		// version-pinned.)
		ctx.res().setStatus(200);
		ctx.res().setCharacterEncoding("UTF-8");
		ctx.res().setContentType("text/event-stream");
		ctx.res().addHeader("Connection", "close");
		ctx.res().addHeader("Cache-Control", "no-cache");
		ctx.res().addHeader("X-Accel-Buffering", "no");
		try {
			ctx.res().flushBuffer();
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		ctx.async(cfg -> cfg.timeout = 0L,
			() -> sseServer.registerSSE.accept(new io.javalin.http.sse.SseClient(ctx)));
	}

	@OpenApi(path = ROUTE + "jobs",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "List the caller's jobs — a paged {items, total, offset, limit} envelope of "
				+ "job ids in chronological order (#229). The listing is always scoped to the "
				+ "authenticated caller's own jobs.",
			queryParams = {
					@OpenApiParam(name = "offset", type = Integer.class,
							description = "Starting index (default 0)."),
					@OpenApiParam(name = "limit", type = Integer.class,
							description = "Maximum ids returned (default first page of 1000; explicit max 1000).")
			})
	protected void getJobs(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		long offset=-1;
		long limit=-1;
		try {
			String off = ctx.queryParam("offset");
			if (off!=null) offset=Long.parseLong(off);
			String lim = ctx.queryParam("limit");
			if (lim!=null) {
				limit=Long.parseLong(lim);
				if (limit<0) throw new BadRequestResponse("Negative limit");
			}
		} catch (NumberFormatException e) {
			buildError(ctx,400,"Invalid offset or limit");
			return;
		}
		try {
			Index<Blob, ACell> jobs = engine().jobs().getJobs(rctx);
			// Same envelope and paging rules as GET /assets (#229).
			long n = jobs.count();
			long start = Math.max(0, offset);
			long actualLimit;
			if (limit<0) {
				actualLimit = Math.min(Math.max(0, n-start), 1000);
			} else {
				if (limit>1000) throw new BadRequestResponse("Too many jobs requested: "+limit);
				actualLimit = limit;
			}
			Map<Object,Object> result = new HashMap<>();
			result.put(Fields.TOTAL, n);
			result.put(Fields.OFFSET, start);
			result.put(Fields.LIMIT, actualLimit);
			long end = Math.min(n, start + actualLimit);
			ArrayList<Object> items = new ArrayList<>((int) Math.max(0, end - start));
			for (long i = start; i < end; i++) {
				items.add(jobs.entryAt(i).getKey().toHexString());
			}
			result.put(Fields.ITEMS, items);
			buildResult(ctx, result);
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "operations",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "List all named operations available on this venue.",
			operationId = "getOperations")
	protected void getOperations(Context ctx) {
		// Enumerate all primitives from each adapter's catalog entries.
		// This is the canonical "what's in /v/ops/ and /v/test/ops/" list.
		ArrayList<Object> result = new ArrayList<>();
		for (var adapter : engine().getAdapterNames()) {
			AAdapter aa = engine().getAdapter(adapter);
			if (aa == null) continue;
			for (var entry : aa.pendingCatalogEntries.entrySet()) {
				String catalogPath = entry.getKey();
				Hash assetHash = entry.getValue();
				Map<String, Object> opInfo = new HashMap<>();
				opInfo.put("name", catalogPath);
				opInfo.put("asset", assetHash.toHexString());

				Asset asset = engine().getAsset(assetHash);
				if (asset != null) {
					AMap<AString, ACell> meta = asset.meta();
					ACell desc = meta.get(Fields.DESCRIPTION);
					if (desc != null) opInfo.put("description", desc.toString());
					ACell opMeta = meta.get(Fields.OPERATION);
					if (opMeta instanceof AMap<?,?> opMap) {
						ACell input = ((AMap<AString,ACell>) opMap).get(Fields.INPUT);
						if (input != null) opInfo.put("input", input);
						ACell output = ((AMap<AString,ACell>) opMap).get(Fields.OUTPUT);
						if (output != null) opInfo.put("output", output);
					}
				}
				result.add(opInfo);
			}
		}
		buildResult(ctx, 200, result);
	}

	@OpenApi(path = ROUTE + "adapters/{name}/operations",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get an active adapter's operation names mapped to full asset metadata.",
			pathParams = {@OpenApiParam(name = "name", type = String.class, required = true,
					description = "Publishing adapter name, e.g. skills.")},
			operationId = "getAdapterOperations")
	protected void getAdapterOperations(Context ctx) {
		String name = ctx.pathParam("name");
		AAdapter adapter = engine().getAdapter(name);
		if (adapter == null) {
			buildError(ctx, 404, ADAPTER_NOT_ACTIVE + name);
			return;
		}
		buildResult(ctx, 200, adapter.getOperations());
	}

	@OpenApi(path = ROUTE + "operations/{name}",
			methods = HttpMethod.GET,
			tags = { "Covia"},
			summary = "Get details of a named operation.",
			operationId = "getOperation",
			pathParams = {
					@OpenApiParam(
							name = "name",
							description = "Operation name (e.g. test:echo).",
							required = true,
							type = String.class,
							example = "v/test/ops/echo") })
	protected void getOperation(Context ctx) {
		String name = ctx.pathParam("name");
		// Resolved as the caller, like assets/<ref>: an encoded name may be any
		// lattice path, so the read is the caller's to make, never the venue's.
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		try {
			Asset asset = engine().resolveAsset(Strings.create(name), rctx);
			if (asset == null) {
				buildError(ctx, 404, "Operation not found: " + name);
				return;
			}

			Map<String, Object> result = new HashMap<>();
			result.put("name", name);
			result.put("asset", asset.getID().toHexString());

			AMap<AString, ACell> meta = asset.meta();
			ACell desc = meta.get(Fields.DESCRIPTION);
			if (desc != null) result.put("description", desc.toString());
			ACell opMeta = meta.get(Fields.OPERATION);
			if (opMeta instanceof AMap<?,?> opMap) {
				ACell input = ((AMap<AString,ACell>) opMap).get(Fields.INPUT);
				if (input != null) result.put("input", input);
				ACell output = ((AMap<AString,ACell>) opMap).get(Fields.OUTPUT);
				if (output != null) result.put("output", output);
			}
			buildResult(ctx, 200, result);
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (covia.exception.RemoteFetchException e) {
			buildError(ctx, 502, e.getMessage());
		}
	}

	// ========== Lattice value reads (#177) ==========

	@OpenApi(path = ROUTE + "values/read", methods = HttpMethod.GET, tags = { "Values" },
			summary = "Read the literal value at a lattice path (job-free)", operationId = "valueRead",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "w/notes",
							description = "Lattice path to read, e.g. 'w/notes', 'g/my-agent/status', 'v/info/adapters'."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task", example = "0198abcdef0123456789abcdef012345",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session", example = "0198abcdef0123456789abcdef012345",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "maxSize", type = Long.class, example = "1000000",
							description = "Byte guard (default 1000000): a larger value is withheld and the response carries truncated:true with its size.")
			})
	protected void getValueRead(Context ctx) { handleValueRoute(ctx, "read"); }

	@OpenApi(path = ROUTE + "values/list", methods = HttpMethod.GET, tags = { "Values" },
			summary = "List the keys / structure of a lattice node (job-free)", operationId = "valueList",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "g",
							description = "Lattice path of the node to list."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "limit", type = Long.class, example = "100",
							description = "Maximum keys to return (default 1000). Keyed nodes only."),
					@OpenApiParam(name = "offset", type = Long.class, example = "0",
							description = "Keys to skip (default 0). Keyed nodes only."),
					@OpenApiParam(name = "fields", example = "status,meta/updated",
							description = "Field projection (#191): comma-separated subpaths to read from each listed child. "
									+ "Adds a 'values' map — per key on the page, each field's read result {exists, value, truncated?}. "
									+ "Max 16 fields; applies after limit/offset; requires a keyed node (else 400). Output shape only — no filtering or ordering."),
					@OpenApiParam(name = "maxSize", type = Long.class,
							description = "Per-projected-field byte guard when 'fields' is given (default 1000000).")
			})
	protected void getValueList(Context ctx) { handleValueRoute(ctx, "list"); }

	@OpenApi(path = ROUTE + "values/slice", methods = HttpMethod.GET, tags = { "Values" },
			summary = "Read a paginated slice of a lattice sequence (job-free)", operationId = "valueSlice",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "w/events",
							description = "Lattice path of the vector/sequence to slice."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "offset", type = Long.class, example = "0",
							description = "Starting element index (default 0)."),
					@OpenApiParam(name = "limit", type = Long.class, example = "100",
							description = "Maximum elements to return (default 100)."),
					@OpenApiParam(name = "maxSize", type = Long.class,
							description = "Max CAD3 encoding bytes of the returned page (default 1000000); "
									+ "an oversize page is a 400 (reduce limit) — slice returns exact values, never summarised.")
			})
	protected void getValueSlice(Context ctx) { handleValueRoute(ctx, "slice"); }

	@OpenApi(path = ROUTE + "values/inspect", methods = HttpMethod.GET, tags = { "Values" },
			summary = "Budget-controlled JSON5 render of a lattice value (job-free)", operationId = "valueInspect",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "g/my-agent",
							description = "Lattice path to render."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "budget", type = Long.class, example = "500",
							description = "Render budget in bytes (default 500): shape and sample values within the budget."),
					@OpenApiParam(name = "compact", type = Boolean.class,
							description = "Compact rendering (no whitespace).")
			})
	protected void getValueInspect(Context ctx) { handleValueRoute(ctx, "inspect"); }

	@OpenApi(path = ROUTE + "values/aggregate", methods = HttpMethod.GET, tags = { "Values" },
			summary = "Count entries at a depth, optionally grouped by a field (job-free)", operationId = "valueAggregate",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "j",
							description = "Lattice path of the collection to aggregate over."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "depth", type = Long.class, example = "1",
							description = "Get-steps below the path to count at (default 1)."),
					@OpenApiParam(name = "groupBy", example = "status",
							description = "Optional field (relative subpath) to partition the count by; adds a 'groups' breakdown.")
			})
	protected void getValueAggregate(Context ctx) { handleValueRoute(ctx, "aggregate"); }

	@OpenApi(path = ROUTE + "values/count", methods = HttpMethod.GET, tags = { "Values" },
			summary = "Fast-path count of entries at a depth (job-free)", operationId = "valueCount",
			queryParams = {
					@OpenApiParam(name = "path", required = true, example = "j",
							description = "Lattice path of the collection to count."),
					@OpenApiParam(name = "agent", example = "researcher",
							description = "Required for n/, t/, and c/: an agent reference, a bare id or g/<id> under the caller, <ownerDID>/g/<id>, or a full agent DID."),
					@OpenApiParam(name = "task",
							description = "Required for t/: task id, which is the agent:request Job id."),
					@OpenApiParam(name = "session",
							description = "Required for c/: the session id."),
					@OpenApiParam(name = "depth", type = Long.class, example = "1",
							description = "Get-steps below the path to count at (default 1).")
			})
	protected void getValueCount(Context ctx) { handleValueRoute(ctx, "count"); }

	/**
	 * Shared handler for the job-free {@code /values/*} read routes. Builds the
	 * caller context (identity + transport UCAN) exactly like the other GET reads,
	 * assembles the accessor input from query parameters, and dispatches to the
	 * matching {@link CoviaAdapter} read accessor — with <b>no Job created or
	 * persisted</b> (the fix for #177). Reads are local-only, so there is no
	 * remote-fetch surface here; capability enforcement is unchanged from the op path.
	 *
	 * @param op one of {@code read}, {@code list}, {@code slice}, {@code inspect}
	 */
	private void handleValueRoute(Context ctx, String op) {
		String path = ctx.queryParam("path");
		if (path == null || path.isEmpty()) {
			buildError(ctx, 400, "Missing 'path' query parameter");
			return;
		}

		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		rctx = engine().withTransportGrants(rctx,
			AuthMiddleware.headerUcans(ctx));

		AMap<AString, ACell> input;
		try {
			path = engine().expandPath(Strings.create(path)).toString();
			path = expandValueScope(ctx, rctx, path);
			input = buildValueInput(ctx, path);
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
			return;
		}

		CoviaAdapter covia = (CoviaAdapter) engine().getAdapter("covia");
		try {
			if (isExecutionScopedRequest(ctx)) {
				// Scoped state can contain private working memory. It is also
				// mutable despite the GET surface, so shared/browser caches must
				// never retain it.
				ctx.header("Cache-Control", "private, no-store");
			}
			ACell result = switch (op) {
				case "read"      -> covia.handleRead(rctx, input);
				case "list"      -> covia.handleList(rctx, input);
				case "slice"     -> covia.handleSlice(rctx, input);
				case "inspect"   -> covia.handleInspect(rctx, input);
				case "aggregate" -> covia.handleAggregate(rctx, input);
				// The count fast path is aggregate with no grouping.
				case "count"     -> covia.handleAggregate(rctx, input.dissoc(Strings.intern("groupBy")));
				default -> throw new IllegalStateException("Unknown values op: " + op);
			};
			// Content-addressed conditional read — only for `read`, where a path
			// resolves to a single value whose CAD3 hash is a free, exact validator.
			// Not applied to list/slice/aggregate/inspect: their bodies depend on
			// query params, and we deliberately do not hash params or computed
			// results. Truncated/absent reads carry no value, so no ETag (and thus
			// no wrong-304 when maxSize varies).
			if ("read".equals(op)) {
				// ETag any present value — including a stored null, whose canonical
				// CAD3 hash is Hash.NULL_HASH (Cells.getHash(null)). An absent path
				// (exists:false) and a truncated read (value withheld) carry no ETag.
				boolean exists = CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("exists")));
				boolean truncated = CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("truncated")));
				if (exists && !truncated) {
					ACell value = RT.getIn(result, Strings.intern("value"));
					String etag = "\"0x" + Cells.getHash(value).toHexString() + "\"";
					ctx.header("ETag", etag);
					if (etag.equals(ctx.header("If-None-Match"))) {
						ctx.status(304);
						return;
					}
				}
			}
			buildResult(ctx, 200, result);
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidInputException e) {
			// Bad request parameters (e.g. a fields projection on a non-keyed
			// node, or over the field cap) — the caller's error, not the venue's.
			buildError(ctx, 400, e.getMessage());
		}
	}

	/** Builds the CoviaAdapter read-accessor input map from the request query params. */
	private static AMap<AString, ACell> buildValueInput(Context ctx, String path) {
		AMap<AString, ACell> m = Maps.empty();
		m = m.assoc(Fields.PATH, Strings.create(path));
		m = putLongParam(m, ctx, "maxSize");
		m = putLongParam(m, ctx, "limit");
		m = putLongParam(m, ctx, "offset");
		m = putLongParam(m, ctx, "budget");
		m = putLongParam(m, ctx, "depth");
		String compact = ctx.queryParam("compact");
		if (compact != null) {
			m = m.assoc(Strings.intern("compact"),
					Boolean.parseBoolean(compact) ? CVMBool.TRUE : CVMBool.FALSE);
		}
		String groupBy = ctx.queryParam("groupBy");
		if (groupBy != null && !groupBy.isBlank()) {
			m = m.assoc(Strings.intern("groupBy"), Strings.create(groupBy));
		}
		// Field projection on list (#191): comma-separated subpaths, e.g.
		// fields=status,meta/updated — parsed and capped by the accessor.
		String fields = ctx.queryParam("fields");
		if (fields != null && !fields.isBlank()) {
			m = m.assoc(Strings.intern("fields"), Strings.create(fields));
		}
		return m;
	}

	private static AMap<AString, ACell> putLongParam(AMap<AString, ACell> m, Context ctx, String name) {
		String v = ctx.queryParam(name);
		if (v == null || v.isEmpty()) return m;
		try {
			return m.assoc(Strings.intern(name), CVMLong.create(Long.parseLong(v)));
		} catch (NumberFormatException e) {
			throw new InvalidInputException("Invalid integer query parameter '" + name + "': " + v);
		}
	}

	/** First path segment (namespace prefix) before the first {@code /}. */
	private static String firstSegment(String path) {
		int slash = path.indexOf('/');
		return (slash < 0) ? path : path.substring(0, slash);
	}

	/**
	 * True for the job/agent/session-scoped virtual namespaces ({@code t/},
	 * {@code n/}, {@code c/}) that are only meaningful inside a running job/agent.
	 */
	private static boolean isExecutionScopedNamespace(String path) {
		String seg = firstSegment(path);
		return seg.equals("t") || seg.equals("n") || seg.equals("c");
	}

	/** True when any explicit execution-scope selector is present. */
	private static boolean isExecutionScopedRequest(Context ctx) {
		return hasParam(ctx, "agent") || hasParam(ctx, "task") || hasParam(ctx, "session");
	}

	private static boolean hasParam(Context ctx, String name) {
		String value = ctx.queryParam(name);
		return value != null && !value.isBlank();
	}

	/**
	 * Expands the execution-scoped shorthands to the exact persistent lattice
	 * resource before the Covia accessor performs its capability check.
	 *
	 * <p>This deliberately does not mutate the authenticated RequestContext with
	 * caller-supplied scope ids. Authorisation therefore applies to the same
	 * canonical resource that is ultimately read, preventing selector
	 * substitution between sibling or foreign agents.</p>
	 */
	private String expandValueScope(Context ctx, RequestContext rctx, String path) {
		String namespace = firstSegment(path);
		boolean scopedPath = isExecutionScopedNamespace(path);
		if (!scopedPath) {
			if (isExecutionScopedRequest(ctx)) {
				throw new InvalidInputException(
					"'agent', 'task', and 'session' are only valid with n/, t/, or c/ paths");
			}
			return path;
		}

		AgentAddress agent = parseAgentScope(ctx.queryParam("agent"), rctx);
		String suffix = path.length() == namespace.length()
			? "" : path.substring(namespace.length()); // includes the leading '/'

		return switch (namespace) {
			case "n" -> {
				rejectParam(ctx, "task", "n/");
				rejectParam(ctx, "session", "n/");
				yield agent.address() + "/n" + suffix;
			}
			case "t" -> {
				rejectParam(ctx, "session", "t/");
				Blob taskId = parseBlobParam(ctx, "task", "t/");
				// A task is its agent:request Job, and its scratch is that Job's, named
				// by the Job's address while the task is open; the agent's task index
				// is a queue view.
				yield agent.owner() + "/j/" + taskId.toHexString() + "/temp" + suffix;
			}
			case "c" -> {
				rejectParam(ctx, "task", "c/");
				Blob sessionId = parseBlobParam(ctx, "session", "c/");
				yield agent.address() + "/sessions/" + sessionId.toHexString() + "/c" + suffix;
			}
			default -> throw new IllegalStateException("Unsupported scoped namespace: " + namespace);
		};
	}

	/** The agent an {@code agent} parameter names ({@link AgentAddress#parse}), relative to the caller's user. */
	private AgentAddress parseAgentScope(String ref, RequestContext rctx) {
		if (ref == null || ref.isBlank()) {
			throw new InvalidInputException(
				"Missing 'agent' query parameter for execution-scoped path");
		}
		return AgentAddress.parse((rctx == null) ? null : rctx.getUserDID(), engine().expandPath(Strings.create(ref)));
	}

	private static Blob parseBlobParam(Context ctx, String name, String namespace) {
		String raw = ctx.queryParam(name);
		if (raw == null || raw.isBlank()) {
			throw new InvalidInputException(
				"Missing '" + name + "' query parameter for " + namespace + " path");
		}
		Blob id = Blob.parse(raw.trim());
		if (id == null) throw new InvalidInputException("Invalid '" + name + "' query parameter: expected a hex id");
		return id;
	}

	private static void rejectParam(Context ctx, String name, String namespace) {
		if (hasParam(ctx, name)) {
			throw new InvalidInputException(
				"'" + name + "' is not valid with a " + namespace + " path");
		}
	}

	// ========== Agent endpoints ==========

	@OpenApi(path = ROUTE + "agents",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List the authenticated caller's agents (job-free, #180)",
			operationId = "getAgents",
			queryParams = {
					@OpenApiParam(name = "status", type = Boolean.class,
							description = "false → bare agent ids instead of the default status-annotated form ({agentId, status, tasks, error?})."),
					@OpenApiParam(name = "includeTerminated", type = Boolean.class,
							description = "true → include terminated agents (hidden by default).")
			})
	protected void getAgents(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		// One canonical shape across both transports (#233): default to the
		// same enriched entries agent:list returns — clients read .agentId,
		// .status, .tasks without an N+1 fan-out. status=false opts into the
		// lean bare-id form.
		boolean annotated = !"false".equals(ctx.queryParam("status"));
		boolean includeTerminated = "true".equals(ctx.queryParam("includeTerminated"));
		AgentAdapter agent = (AgentAdapter) engine().getAdapter("agent");
		try {
			buildResult(ctx, 200, agent.listAgents(rctx, includeTerminated, annotated));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "schedules",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List the authenticated caller's pending scheduled events, each "
				+ "{handle, op, time, track, caller?, owner?, input?, description?, created?, repeat?, lastFired?, "
				+ "lastJob?}, ordered by next fire time (job-free, #369). Includes events queued by the "
				+ "caller's agents; input hides the operation's secret fields as job records do. Read "
				+ "lastJob via /jobs/{id} for a tracked recurring event's most recent outcome.",
			operationId = "getSchedules")
	protected void getSchedules(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		buildResult(ctx, 200, Maps.of(
			Strings.intern("events"), engine().gridScheduler().list(rctx)));
	}

	@OpenApi(path = ROUTE + "agents/{id}",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "Get one of the authenticated caller's agents — the agent:info payload (job-free, #180).",
			operationId = "getAgentInfo",
			pathParams = { @OpenApiParam(name = "id", description = "Agent id") })
	protected void getAgentInfo(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String id = ctx.pathParam("id");
		AgentAdapter agent = (AgentAdapter) engine().getAdapter("agent");
		AMap<AString, ACell> info;
		try {
			info = agent.agentInfo(rctx, Strings.create(id));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
			return;
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
			return;
		}
		if (info == null) {
			buildError(ctx, 404, "Agent not found: " + id);
			return;
		}
		buildResult(ctx, 200, info);
	}

	@OpenApi(path = ROUTE + "users",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List registered venue users — the user:list payload (job-free, #255). "
				+ "Operator-only: a non-operator, signed-in caller gets 403, not a partial list.",
			operationId = "getUsers")
	protected void getUsers(Context ctx) {
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		UserAdapter user = (UserAdapter) engine().getAdapter("user");
		try {
			buildResult(ctx, 200, user.list(rctx));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "users/{did}",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "Get one registered user — the user:info payload (job-free, #255). "
				+ "The caller's own DID needs no operator authority; any other DID does.",
			operationId = "getUserInfo",
			pathParams = { @OpenApiParam(name = "did", description = "User DID") })
	protected void getUserInfo(Context ctx) {
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String did = ctx.pathParam("did");
		UserAdapter user = (UserAdapter) engine().getAdapter("user");
		AMap<AString, ACell> input = Maps.of(Fields.DID, Strings.create(did));
		try {
			buildResult(ctx, 200, user.info(rctx, input));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (NotFoundException e) {
			buildError(ctx, 404, e.getMessage());
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "users/{did}", methods = HttpMethod.DELETE,
			tags = { "Covia" }, operationId = "deleteUser",
			summary = "Delete an account with venue admin/user/delete authority. Self-deletion has no authority exemption.",
			pathParams = { @OpenApiParam(name = "did", description = "Exact account DID") })
	protected void deleteUser(Context ctx) {
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		try {
			ACell result = engine().jobs().invokeInternal("v/ops/user/delete",
				Maps.of(Fields.DID, Strings.create(ctx.pathParam("did"))), rctx).join();
			buildResult(ctx, 200, result);
		} catch (RuntimeException e) {
			Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
				? e.getCause() : e;
			// A venue error is the server handler's to log and answer
			if (!AAdapter.isExpectedFailure(cause)) throw e;
			buildError(ctx, cause instanceof AuthException ? 403
				: cause instanceof ShuttingDownException ? 503 : 400, cause.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "users/{did}/authentications",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List a user's authenticators, active and revoked "
				+ "tombstones alike — the user:authentication-list payload (job-free, #255). "
				+ "Only venue-managed users have any; a registered external DID returns an empty set. "
				+ "The caller's own DID needs no operator authority; any other DID does.",
			operationId = "getUserAuthentications",
			pathParams = { @OpenApiParam(name = "did", description = "User DID") })
	protected void getUserAuthentications(Context ctx) {
		RequestContext rctx = engine().withTransportGrants(AuthMiddleware.callerContext(ctx),
			AuthMiddleware.headerUcans(ctx));
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String did = ctx.pathParam("did");
		UserAdapter user = (UserAdapter) engine().getAdapter("user");
		AMap<AString, ACell> input = Maps.of(Fields.DID, Strings.create(did));
		try {
			buildResult(ctx, 200, user.authenticationList(rctx, input));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (NotFoundException e) {
			buildError(ctx, 404, e.getMessage());
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
		}
	}

	@OpenApi(path = ROUTE + "dlfs/drives",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List the caller's DLFS drives, vault included — the dlfs:listDrives "
				+ "payload (job-free, #253). Read-first MVP: no drive management here.",
			operationId = "getDlfsDrives")
	protected void getDlfsDrives(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		DLFSAdapter dlfs = (DLFSAdapter) engine().getAdapter("dlfs");
		try {
			buildResult(ctx, 200, dlfs.listDrives(rctx));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
		} catch (IOException e) {
			storageFailure(ctx, "Listing drives", e);
		}
	}

	@OpenApi(path = ROUTE + "dlfs/list",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "List one directory of a DLFS drive — the dlfs:list payload "
				+ "(job-free, #253). Read-first MVP: own drives by bare name only, "
				+ "no cross-user DID-URL drive addressing.",
			operationId = "getDlfsList",
			queryParams = {
					@OpenApiParam(name = "drive", required = true, description = "Drive name"),
					@OpenApiParam(name = "path", description = "Directory path within the drive; omit for the root")
			})
	protected void getDlfsList(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String drive = ctx.queryParam("drive");
		if (drive == null || drive.isEmpty()) {
			buildError(ctx, 400, "Missing 'drive' query parameter");
			return;
		}
		AMap<AString, ACell> input = Maps.of(Fields.DRIVE, Strings.create(drive));
		String path = ctx.queryParam("path");
		if (path != null) input = input.assoc(Fields.PATH, Strings.create(path));
		DLFSAdapter dlfs = (DLFSAdapter) engine().getAdapter("dlfs");
		try {
			buildResult(ctx, 200, dlfs.listDirectory(rctx, input));
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
		} catch (NotFoundException e) {
			buildError(ctx, 404, e.getMessage());
		} catch (InvalidInputException | UnavailableException e) {
			buildError(ctx, 400, e.getMessage());
		} catch (IOException e) {
			storageFailure(ctx, "Listing the directory", e);
		}
	}

	@OpenApi(path = ROUTE + "agents/{id}/sse",
			methods = HttpMethod.GET,
			tags = { "Covia" },
			summary = "Server-sent events stream of an agent's live run-loop activity",
			description = "Streams one frame per run-loop transition of the agent as it happens (#394): "
					+ "run and cycle boundaries, every inference and tool call, and status changes. The SSE "
					+ "event name is the event type (status, run:start, cycle:start, inference:start, "
					+ "inference:progress, inference:end, tool:start, tool:progress, tool:result, cycle:end, run:end) and the SSE id the agent's "
					+ "monotonic sequence number; the first frame is the current status. Owner-level — the same "
					+ "authority as GET /agents/{id}. Tool inputs, results and appended turns ride under 'detail', "
					+ "omitted with ?detail=false. The stream closes after the TERMINATED status frame. "
					+ "Accept negotiation matches /jobs/{id}/sse. Schema: AGENT_LOOP.md §2.6.",
			pathParams = { @OpenApiParam(name = "id", description = "Agent id") },
			queryParams = { @OpenApiParam(name = "detail", type = Boolean.class,
					description = "false to omit the owner-authorised detail (tool input/result, appended turns)."),
					@OpenApiParam(name = "sessionId", description = "Narrow the stream to one session (hex id): its cycle, inference and tool events plus the agent's status events; run boundaries and other sessions are omitted.") },
			operationId = "agentSse")
	protected void agentSse(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String id = ctx.pathParam("id");
		// Ownership applies to the stream exactly as to GET /agents/{id}: the
		// agent resolves under the caller's context or not at all.
		AgentAdapter agent = (AgentAdapter) engine().getAdapter("agent");
		try {
			if (agent == null || agent.agentInfo(rctx, Strings.create(id)) == null) {
				buildError(ctx, 404, "Agent not found: " + id);
				return;
			}
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
			return;
		} catch (InvalidInputException e) {
			buildError(ctx, 400, e.getMessage());
			return;
		}
		String sessionParam = ctx.queryParam("sessionId");
		if (sessionParam != null && !sessionParam.isBlank() && SseServer.sessionFilter(sessionParam) == null) {
			buildError(ctx, 400, "sessionId must be a hex string");
			return;
		}


		// Accept negotiation (#222): default to SSE, never a silent 200.
		String accept = ctx.header("Accept");
		boolean acceptable = accept == null || accept.isBlank()
			|| accept.contains("text/event-stream") || accept.contains("*/*");
		if (!acceptable) {
			buildError(ctx, 406,
				"This endpoint streams Server-Sent Events; send Accept: text/event-stream (or omit the Accept header)");
			return;
		}

		// Mirror jobSse: a hand-rolled SseHandler.handle, since Javalin's
		// hard-requires the Accept header.
		ctx.res().setStatus(200);
		ctx.res().setCharacterEncoding("UTF-8");
		ctx.res().setContentType("text/event-stream");
		ctx.res().addHeader("Connection", "close");
		ctx.res().addHeader("Cache-Control", "no-cache");
		ctx.res().addHeader("X-Accel-Buffering", "no");
		try {
			ctx.res().flushBuffer();
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		ctx.async(cfg -> cfg.timeout = 0L,
			() -> sseServer.registerAgentSSE.accept(new io.javalin.http.sse.SseClient(ctx)));
	}
	// ========== Secret endpoints ==========

	@OpenApi(path = ROUTE + "secrets",
			methods = HttpMethod.GET,
			tags = { "Secrets"},
			summary = "List secret names for the authenticated caller. Returns names only, never values.",
			operationId = "listSecrets")
	protected void listSecrets(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		SecretAdapter secrets = (SecretAdapter) engine().getAdapter("secret");
		if (secrets == null) {
			buildError(ctx, 404, ADAPTER_NOT_ACTIVE + "secret");
			return;
		}

		AVector<AString> names;
		try {
			names = secrets.listNames(rctx);
		} catch (AuthException e) {
			buildError(ctx, 403, e.getMessage());
			return;
		}
		ArrayList<Object> items = new ArrayList<>();
		for (long i = 0; i < names.count(); i++) {
			items.add(names.get(i).toString());
		}
		Map<String, Object> result = new HashMap<>();
		result.put("items", items);
		result.put("total", items.size());
		buildResult(ctx, 200, result);
	}

	@OpenApi(path = ROUTE + "secrets/{name}",
			methods = HttpMethod.PUT,
			tags = { "Secrets"},
			summary = "Store an encrypted secret under the caller's namespace.",
			operationId = "putSecret",
			pathParams = {
					@OpenApiParam(
							name = "name",
							description = "Secret name (e.g. openai-key).",
							required = true,
							type = String.class) },
			requestBody = @OpenApiRequestBody(
					description = "Secret value",
					content= @OpenApiContent(type = "application/json", from = Object.class)))
	protected void putSecret(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}

		String name = ctx.pathParam("name");
		// A malformed body is the caller's error: 400, never the generic 500.
		ACell body;
		try {
			body = JSON.parseJSON5(ctx.body());
		} catch (Exception e) {
			buildError(ctx, 400, "Request body is not valid JSON: " + e.getMessage());
			return;
		}
		ACell value = RT.getIn(body, "value");
		if (!(value instanceof AString)) {
			buildError(ctx, 400, "Request body must contain a 'value' string field");
			return;
		}

		// PUT already expresses replacement intent at the HTTP resource boundary.
		ACell input = Maps.of("name", name, "value", value,
			Fields.OVERWRITE, convex.core.data.prim.CVMBool.TRUE);
		Job job = engine().jobs().callOperation("v/ops/secret/set", input, rctx);
		ACell result = job.awaitResult();
		if (result == null) {
			buildError(ctx, 500, "Failed to store secret");
			return;
		}
		buildResult(ctx, 200, result);
	}

	@OpenApi(path = ROUTE + "secrets/{name}",
			methods = HttpMethod.DELETE,
			tags = { "Secrets"},
			summary = "Delete a secret from the caller's namespace.",
			operationId = "deleteSecret",
			pathParams = {
					@OpenApiParam(
							name = "name",
							description = "Secret name to delete.",
							required = true,
							type = String.class) })
	protected void deleteSecret(Context ctx) {
		RequestContext rctx = AuthMiddleware.callerContext(ctx);
		if (rctx.getAuthorityDID() == null) {
			buildError(ctx, 401, "Authentication required");
			return;
		}
		String name = ctx.pathParam("name");
		// The same pinned and audited path as covia:delete s/<name>: crud/delete
		// on the whole record, never a partial one (see CoviaAdapter).
		try {
			ACell result = engine().jobs().invokeInternal("v/ops/covia/delete",
				Maps.of(Fields.PATH, Strings.create("s/" + name)), rctx).join();
			if (!RT.bool(RT.getIn(result, "deleted"))) {
				buildError(ctx, 404, "Secret not found: " + name);
				return;
			}
			ctx.status(200);
		} catch (RuntimeException e) {
			Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
				? e.getCause() : e;
			// A venue error is the server handler's to log and answer
			if (!AAdapter.isExpectedFailure(cause)) throw e;
			buildError(ctx, cause instanceof AuthException ? 403 : 400, cause.getMessage());
		}
	}

	@OpenApi(path = "/.well-known/did.json",
			methods = HttpMethod.GET,
			tags = { "DID"},
			summary = "Get the DID document for this venue",
			operationId = "getDIDDocument",
			responses = {
					@OpenApiResponse(
							status = "200", 
							description = "DID document returned")
					})	
	protected void getDIDDocument(Context ctx) {
		// Create a complete DID document structure
		AMap<AString, ACell> didDocument = engine().getDIDDocument(getExternalBaseUrl(ctx, ROUTE, engine().config().getTrustedProxies()));

		// Set content type to application/did+json
		ctx.header("Content-Type", "application/did+json");

		// Return the DID document
		buildResult(ctx, 200, didDocument);
	}
	
	@OpenApi(path = "/a/{id}/did.json", 
			methods = HttpMethod.GET, 
			tags = { "DID"},
			summary = "Get the DID document for an asset", 
			operationId = "getAssetDIDDocument",
			pathParams = {
					@OpenApiParam(
							name = "id",
							description = "Asset identifier",
							required = true)
			},
			responses = {
					@OpenApiResponse(
							status = "200", 
							description = "DID document returned")
					})	
	protected void getAssetDIDDocument(Context ctx) {
		String id=ctx.pathParam("id");

		AString baseDID=engine().getDIDString();
		AString did=baseDID.append(Strings.create("/a/"+id));
		
		AMap<AString, ACell> didDocument = Maps.of(
				"@context", "https://www.w3.org/ns/did/v1",
				Fields.ID,did);

		// Set content type to application/did+json
		ctx.header("Content-Type", "application/did+json");
		
		// Return the DID document
		buildResult(ctx, 200, didDocument);
	}
}
