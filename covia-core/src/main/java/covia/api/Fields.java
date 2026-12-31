package covia.api;

import convex.core.data.StringShort;
import convex.core.data.Strings;

/**
 * Static class for constant field name values used in Covia Grid API
 */
public class Fields {
	// Job related
	public static final StringShort CREATED=Strings.intern("created");
	public static final StringShort UPDATED = Strings.intern("updated");
	/** Who wrote a record: {@code {did, agentId?}} — the calling principal, and the agent when it wrote from an agent run. */
	public static final StringShort CREATED_BY = Strings.intern("createdBy");
	/** Non-fatal advisories attached to an operation result (a vector of message
	 *  strings, e.g. config sanity warnings). Absent when there are none. */
	public static final StringShort WARNINGS = Strings.intern("warnings");
	/** Configured operation tools that could not be offered in the current
	 *  capability context. Vector entries have {@code operation} and
	 *  {@code reason} fields. */
	public static final StringShort UNAVAILABLE_TOOLS = Strings.intern("unavailableTools");
	public static final StringShort REASON = Strings.intern("reason");
	/** What a refused use was of, as a capability's {@code with} names it. */
	public static final StringShort RESOURCE = Strings.intern("resource");
	/** What a refused use would have done, as a capability's {@code can} names it. */
	public static final StringShort ABILITY = Strings.intern("ability");
	public static final StringShort INPUT = Strings.intern("input");
	public static final StringShort OUTPUT = Strings.intern("output");
	/** Optional destination for structurally handing off an operation result. */
	public static final StringShort OUTPUT_PATH = Strings.intern("outputPath");
	/** Recursive CVM storage size of a value, used by small result receipts. */
	public static final StringShort BYTES = Strings.intern("bytes");
	public static final StringShort RESULT = Strings.intern("result");
	public static final StringShort OPERATION = Strings.intern("operation");
	/** Operation may execute through result-oriented/internal paths without a
	 * durable Job record. Only an explicit true opts in. */
	public static final StringShort READ_ONLY = Strings.intern("readOnly");
	/** Optional human-facing label for activity emitted while an operation tool runs. */
	public static final StringShort ACTIVITY_LABEL = Strings.intern("activityLabel");
	/** Whether an operation may use internal/result-only execution. An explicit
	 * false forces a durable Job even when the caller uses run/invokeInternal. */
	public static final StringShort INTERNAL = Strings.intern("internal");
	/** The fields of an operation's input and output that its job records hide. */
	public static final StringShort SECRET_FIELDS = Strings.intern("secretFields");
	/** {@code operation.secretRefs}: fields that take a reference to a secret, of which a job record keeps nothing else. */
	public static final StringShort SECRET_REFS = Strings.intern("secretRefs");
	public static final StringShort DEFAULT = Strings.intern("default");
	public static final StringShort MESSAGE = Strings.intern("message");
	/** What a running Job's work is doing now: {@code {message, data?}} (see {@code Job.progress}). */
	public static final StringShort PROGRESS = Strings.intern("progress");
	/** Additional structured detail beside a {@link #MESSAGE}, as in a progress record. */
	public static final StringShort DATA = Strings.intern("data");
	/** Stable caller-supplied message identity, used for idempotent A2A intake. */
	public static final StringShort MESSAGE_ID = Strings.intern("messageId");
	public static final StringShort DELAY = Strings.intern("delay");
	public static final StringShort ID = Strings.intern("id");
	public static final StringShort STATUS = Strings.intern("status");	
	public static final StringShort CANCELLATION = Strings.intern("cancellation");
	public static final StringShort OP = Strings.intern("op");
	/** A job's scratch area, reached as {@code t/} by work under the job. */
	public static final StringShort TEMP = Strings.intern("temp");

	/** Token usage map {@code {input, output, total}} — reported by LLM ops on
	 *  assistant messages, aggregated per cycle onto agent timeline entries,
	 *  session {@code meta.tokens} and job records (#217). Counts are
	 *  provider-measured, never estimated; absence means "not measured". */
	public static final StringShort TOKENS = Strings.intern("tokens");

	// List / pagination related
	public static final StringShort ITEMS = Strings.intern("items");
	public static final StringShort TOTAL = Strings.intern("total");
	/** Prompt-cache tokens served at the discounted read rate (provider-reported). */
	public static final StringShort CACHE_READ = Strings.intern("cacheRead");
	/** Prompt-cache tokens written at the write premium (provider-reported). */
	public static final StringShort CACHE_WRITE = Strings.intern("cacheWrite");
	public static final StringShort CACHE_WRITE_5M = Strings.intern("cacheWrite5m");
	public static final StringShort CACHE_WRITE_1H = Strings.intern("cacheWrite1h");
	public static final StringShort OFFSET = Strings.intern("offset");
	public static final StringShort LIMIT = Strings.intern("limit");
	
	// Content related
	public static final StringShort NAME =  Strings.intern("name");
	public static final StringShort DESCRIPTION = Strings.intern("description");
	public static final StringShort HANDLING_INSTRUCTIONS = Strings.intern("handlingInstructions");
	public static final StringShort IDENTITY_NOTES = Strings.intern("identityNotes");
	public static final StringShort CONTENT = Strings.intern("content");
	/** Canonical reference field used by content descriptors and reference-addressed APIs. */
	public static final StringShort REF = Strings.intern("ref");
	public static final StringShort CONTENT_TYPE = Strings.intern("contentType");
	public static final StringShort FILE_NAME = Strings.intern("fileName");
	public static final StringShort SHA256 =  Strings.intern("sha256");
	
	// Misc / general purpose
	public static final StringShort OK = Strings.intern("OK");
	public static final StringShort HIDDEN = Strings.intern("HIDDEN");
	public static final StringShort TS = Strings.intern("ts");
	
	// Orchestration related
	public static final StringShort STEPS = Strings.intern("steps");
	public static final StringShort CONST = Strings.intern("const");
	public static final StringShort CONCAT = Strings.intern("concat");
	/** Step-level ordered map specification. Its {@code in} binding must resolve
	 *  to an {@code ADataStructure}; each element is exposed through
	 *  {@code ["item", ...]} and its ordinal through {@code ["index"]}. */
	public static final StringShort FOREACH = Strings.intern("foreach");
	public static final StringShort IN = Strings.intern("in");
	public static final StringShort ITEM = Strings.intern("item");
	public static final StringShort INDEX = Strings.intern("index");
	public static final StringShort MAX_CONCURRENCY = Strings.intern("maxConcurrency");
	/** Orchestration binding head building an array whose ELEMENTS are computed.
	 *  A vector is otherwise always an expression, so this is the only way to
	 *  produce an array that references prior steps ({@code ["const", …]} freezes
	 *  its whole subtree and leaves inner bindings inert). */
	public static final StringShort ARRAY = Strings.intern("array");
	
	// HTTP related
	public static final StringShort HEADERS = Strings.intern("headers");
	public static final StringShort QUERY_PARAMS = Strings.intern("queryParams");
	/** http:* input: follow 3xx redirects (default true) — see HTTPAdapter (#423). */
	public static final StringShort FOLLOW_REDIRECTS = Strings.intern("followRedirects");
	/** http:* output: the redirects followed, each {status, from, to}. */
	public static final StringShort REDIRECTS = Strings.intern("redirects");
	public static final StringShort FROM = Strings.intern("from");
	public static final StringShort TO = Strings.intern("to");
	public static final StringShort BODY = Strings.intern("body");
	public static final StringShort METHOD = Strings.intern("method");
	public static final StringShort BEARER_SECRET = Strings.intern("bearerSecret");
	/** Map of outbound HTTP header name to a caller-visible secret reference.
	 * The resolved secret is the complete header value. Job records keep the
	 * references, never what they resolve to. */
	public static final StringShort SECRET_HEADERS = Strings.intern("secretHeaders");
	/** Literal bearer credential supplied directly to an outbound protocol
	 * adapter. Operation metadata must declare this as a secret field so the
	 * value never persists in a Job record. */
	public static final StringShort BEARER_TOKEN = Strings.intern("bearerToken");
	public static final StringShort INLINE = Strings.intern("inline");
	
	public static final StringShort PORT = Strings.intern("port");
	public static final StringShort HOSTNAME = Strings.intern("hostname");
	public static final StringShort DID = Strings.intern("did");
	public static final StringShort VENUES = Strings.intern("venues");
	public static final StringShort ERROR = Strings.intern("error");
	/** Optional adapter-specific failure code; absent for unclassified failures. */
	public static final StringShort ERROR_CODE = Strings.intern("errorCode");
	/** Optional map of structured facts beside an outcome, such as those that go with an {@link #ERROR_CODE}. */
	public static final StringShort INFO = Strings.intern("info");
	/** The kind of decline a model provider named, in a declined call's info. */
	public static final StringShort CATEGORY = Strings.intern("category");
	/** On a session frame, the entries a model provider declined; on a history entry as read, its own mark. */
	public static final StringShort DECLINED = Strings.intern("declined");
	/** On an assistant turn in a session, true when the reply broke off and {@code content} is only the part that arrived. */
	public static final StringShort INTERRUPTED = Strings.intern("interrupted");
	/** Input of a model operation: true to publish the reply as the job's progress while it is written. */
	public static final StringShort STREAM = Strings.intern("stream");
	
	// MCP stuff
	public static final StringShort ADAPTER = Strings.intern("adapter");
	public static final StringShort INPUT_SCHEMA = Strings.intern("inputSchema");
	public static final StringShort TITLE = Strings.intern("title");
	public static final StringShort MCP = Strings.intern("mcp");
	public static final StringShort SERVER = Strings.intern("server");
	public static final StringShort ARGUMENTS = Strings.intern("arguments");
	public static final StringShort REMOTE_TOOL_NAME = Strings.intern("remoteToolName");
	public static final StringShort TOOL_NAME = Strings.intern("toolName");
	/** The id a model gave one of its tool calls. */
	public static final StringShort TOOL_CALL_ID = Strings.intern("toolCallId");
	public static final StringShort TOOL = Strings.intern("tool");
	public static final StringShort TOOLS = Strings.intern("tools");
	public static final StringShort IS_ERROR = Strings.intern("isError");
	public static final StringShort TYPE = Strings.intern("type");
	public static final StringShort TEXT = Strings.intern("text");
	public static final StringShort STRUCTURED_CONTENT = Strings.intern("structuredContent");
	public static final StringShort PARAMS = Strings.intern("params");
	public static final StringShort TOKEN = Strings.intern("token");
	public static final StringShort UCANS = Strings.intern("ucans");
	public static final StringShort OBJECT = Strings.intern("object");
	public static final StringShort ANY = Strings.intern("any");
	public static final StringShort PROPERTIES = Strings.intern("properties");
	public static final StringShort ADDITIONAL_PROPERTIES = Strings.intern("additionalProperties");
	
	// A2A stuff — wire format goes through spec POJOs + gson; only keep
	// constants for fields that appear on both sides of the wire boundary
	// (in Covia-side storage/config as well as in A2A JSON).
	public static final StringShort A2A = Strings.intern("a2a");
	public static final StringShort URL = Strings.intern("url");
	public static final StringShort OUTPUT_SCHEMA = Strings.intern("outputSchema");

	// Asset related
	public static final StringShort DEFINITION = Strings.intern("definition");
	public static final StringShort METADATA = Strings.intern("metadata");
	public static final StringShort STORED = Strings.intern("stored");

	// JSON Schema
	public static final StringShort REQUIRED = Strings.intern("required");
	public static final StringShort DEFS = Strings.intern("$defs");
	public static final StringShort DEFINITIONS = Strings.intern("definitions");

	// Venue status
	public static final StringShort VERSION = Strings.intern("version");
	/** Venue lattice schema version reported in status (#790). */
	public static final StringShort VENUE_VERSION = Strings.intern("venueVersion");
	/** UCAN JWT profile emitted by this venue. Older tokens without an explicit
	 * profile marker may still be accepted through the compatibility boundary. */
	public static final StringShort UCAN_PROFILE = Strings.intern("ucanProfile");

	// Lattice navigation
	public static final StringShort PATH = Strings.intern("path");
	public static final StringShort VALUE = Strings.intern("value");
	/** DLFS drive name (#253) — distinct from the generic lattice PATH within it. */
	public static final StringShort DRIVE = Strings.intern("drive");

	// Agent related
	public static final StringShort AGENT_ID = Strings.intern("agentId");
	/** Derived counts of jobs awaiting input or authorisation. */
	public static final StringShort AWAITING = Strings.intern("awaiting");
	public static final StringShort AUTH = Strings.intern("auth");
	public static final StringShort CONFIG = Strings.intern("config");
	/** A time zone: the venue's in its config, a user's in the user's {@code config}. */
	public static final StringShort TIMEZONE = Strings.intern("timezone");
	/** Keys a change sets, each replacing that key's value. */
	public static final StringShort SET = Strings.intern("set");
	/** Target-side admission policy on an agent record (covia#447): who, besides
	 *  the owner, may talk to the agent without a delegation — {@code "owner"},
	 *  {@code "venue"} (the operator), or an array of exact principal DIDs. */
	public static final StringShort ACCEPTS = Strings.intern("accepts");
	public static final StringShort DELIVERED = Strings.intern("delivered");
	public static final StringShort MESSAGES = Strings.intern("messages");
	public static final StringShort TASKS = Strings.intern("tasks");
	public static final StringShort PENDING = Strings.intern("pending");
	public static final StringShort TASK_RESULTS = Strings.intern("taskResults");
	/** A cycle's exchange with the model — {context, tools, inferences} — on
	 *  the transition output; spread onto the timeline entry (#392). */
	public static final StringShort CYCLE = Strings.intern("cycle");
	/** A frame's standing context: the head and live surface as first
	 *  rendered — the prompt minus the conversation. */
	public static final StringShort CONTEXT = Strings.intern("context");
	/** One record per model call: {ts, ms, op, model?, sent?, tools?, reply | error, calls?}. */
	public static final StringShort INFERENCES = Strings.intern("inferences");
	/** The messages an inference sent for the first time in its cycle. */
	public static final StringShort SENT = Strings.intern("sent");
	/** The model's reply, verbatim. */
	public static final StringShort REPLY = Strings.intern("reply");
	/** The tool batch an inference requested: [{id, name, ms, result, isError?, frame?}]. */
	public static final StringShort CALLS = Strings.intern("calls");
	/** A subgoal call's child frame record: {context, tools, inferences}. */
	public static final StringShort FRAME = Strings.intern("frame");
	// Agent live events (#394) — see AGENT_LOOP.md §2.6
	/** Per-agent monotonic event sequence number (venue-process lifetime). */
	public static final StringShort SEQ = Strings.intern("seq");
	/** Run number: increments on every run loop launch of an agent. */
	public static final StringShort RUN = Strings.intern("run");
	/** Frame depth of an inference or tool event; absent at the root frame. */
	public static final StringShort DEPTH = Strings.intern("depth");
	/** Owner-authorised detail on a live event (tool input/result, appended
	 *  turns) — the part a display-safe consumer strips. */
	public static final StringShort DETAIL = Strings.intern("detail");
	public static final StringShort MODEL = Strings.intern("model");
	/** Optional opaque continuation data returned by an LLM provider on an
	 * assistant turn. Agent code preserves it verbatim; only the matching
	 * provider/model adapter may interpret it on a later inference. */
	public static final StringShort PROVIDER_STATE = Strings.intern("providerState");
	/** Why a model's reply ended, in OpenTelemetry's GenAI finish-reason
	 * vocabulary: {@code stop}, {@code length} or {@code tool_call}. */
	public static final StringShort FINISH_REASON = Strings.intern("finishReason");
	/** The provider's own value for why a model's reply ended, as it reported it. */
	public static final StringShort PROVIDER_FINISH_REASON = Strings.intern("providerFinishReason");
	public static final StringShort TOOL_CALLS = Strings.intern("toolCalls");
	public static final StringShort BUDGET = Strings.intern("budget");
	/** Job ids a cycle presented (chat envelopes drained this cycle). */
	public static final StringShort JOBS = Strings.intern("jobs");
	/** Where a queued message stands in its agent's queue: a venue sequence value, stamped at intake. */
	public static final StringShort QUEUED = Strings.intern("queued");
	public static final StringShort CYCLES = Strings.intern("cycles");
	/** Wall-clock milliseconds. */
	public static final StringShort MS = Strings.intern("ms");
	public static final StringShort JOB_ID = Strings.intern("jobId");
	public static final StringShort SNAPSHOT = Strings.intern("snapshot");
	public static final StringShort AUTO_WAKE = Strings.intern("autoWake");
	public static final StringShort WAIT = Strings.intern("wait");
	public static final StringShort FORCE = Strings.intern("force");
	public static final StringShort TIMEOUT = Strings.intern("timeout");
	public static final StringShort REMOVE = Strings.intern("remove");
	public static final StringShort REMOVED = Strings.intern("removed");
	public static final StringShort OVERWRITE = Strings.intern("overwrite");
	public static final StringShort INCLUDE_TERMINATED = Strings.intern("includeTerminated");
	public static final StringShort TASK_ID = Strings.intern("taskId");
	public static final StringShort CANCELLED = Strings.intern("cancelled");
	/** On an agent's timeline entry: the cycle failed, so its {@code result} is why. */
	public static final StringShort FAILED = Strings.intern("failed");
	public static final StringShort DELETED = Strings.intern("deleted");
	/** Path-write results: whether a value was already at the path, and whether missing parents were built. */
	public static final StringShort EXISTED = Strings.intern("existed");
	public static final StringShort PATH_CREATED = Strings.intern("pathCreated");
	/** Element count of a vector after an append. */
	public static final StringShort NEW_SIZE = Strings.intern("newSize");
	public static final StringShort RESPONSE_SCHEMA = Strings.intern("responseSchema");
	/** Requester opt-in: enforce {@link #RESPONSE_SCHEMA} at task completion (#376). */
	public static final StringShort STRICT = Strings.intern("strict");
	public static final StringShort T = Strings.intern("t");

	// Session related
	public static final StringShort SESSION_ID = Strings.intern("sessionId");
	public static final StringShort LOADS = Strings.intern("loads");
	public static final StringShort PRIVATE = Strings.intern("private");
	public static final StringShort HISTORY = Strings.intern("history");
	public static final StringShort PARTIES = Strings.intern("parties");
	/** Session metadata count and transition-output turn vector. In transition
	 *  output, contains non-terminal assistant/tool turns produced before the
	 *  final {@link #RESPONSE}; the framework inserts them between user input
	 *  and the terminal assistant response. */
	public static final StringShort TURNS = Strings.intern("turns");
	public static final StringShort C = Strings.intern("c");

	// Scheduler fields (B8.8) — per-thread on session/task records
	public static final StringShort WAKE_TIME = Strings.intern("wakeTime");
	public static final StringShort YIELD_COUNT = Strings.intern("yieldCount");
	/** Transition input field (S3b): the picked session record map
	 *  {id, parties, meta, c, history, pending} for the cycle's session. */
	public static final StringShort SESSION = Strings.intern("session");

	// Lean transition contract (Sub-stage 3)
	public static final StringShort NEW_INPUT = Strings.intern("newInput");
	public static final StringShort RESPONSE = Strings.intern("response");
	public static final StringShort TASK_COMPLETE = Strings.intern("taskComplete");
	/** Transition output field: updated session frame stack. When present,
	 *  mergeRunResult CAS-replaces session.frames with this value (the adapter
	 *  owns its own assistant/tool turns). When absent, the framework appends
	 *  the response as an assistant turn to frames[0].conversation. */
	public static final StringShort FRAMES = Strings.intern("frames");

	// Identity / authorization
	/** On a record of a call (a job, a scheduled event, a HITL request): the
	 *  principal that made the call — a user or one of a user's agents
	 *  ({@code <owner>:g:<id>}), or a {@code admin/sudo} delegate on a record
	 *  made before that acted as the user. Written with
	 *  {@link covia.grid.Attribution}. */
	public static final StringShort CALLER = Strings.intern("caller");
	/** On a record of a call: the namespace it belongs to, present only when that
	 *  differs from {@link #CALLER}. Ownership and access control key on it.
	 *  Read and written with {@link covia.grid.Attribution}. */
	public static final StringShort OWNER = Strings.intern("owner");
	/** In a gate's input: the request making the use the gate rules on, as
	 *  {@link #AUTHORITY}, {@link #CALLER}, {@link #ORIGIN}, {@link #ENTRY},
	 *  {@link #IN_PERSON}, {@link #DIRECT}, {@link #NARROWED}, {@link #TOKENS}
	 *  and {@link #CALLABLE} (UCAN.md §3.3). */
	public static final StringShort REQUEST = Strings.intern("request");
	/** Of a request: the principal it authenticated as where it entered the
	 *  venue; absent from work the venue starts itself (AUTHORITY.md). */
	public static final StringShort ORIGIN = Strings.intern("origin");
	/** Of a request: how it started. {@code "direct"} for trusted code in
	 *  process, else the name of the adapter that wrote its first route record,
	 *  such as {@code "auth"} or {@code "token"} (AUTHORITY.md, Provenance). */
	public static final StringShort ENTRY = Strings.intern("entry");
	/** Of a request: true when its authority is a user present in person
	 *  (VENUE_AUTHORITY.md, "In person"). */
	public static final StringShort IN_PERSON = Strings.intern("inPerson");
	/** Of a request: true when its authority is a user acting directly, in
	 *  person with nothing narrowing or carrying the request (RULES.md). */
	public static final StringShort DIRECT = Strings.intern("direct");
	/** Of a request: true when an access token or a callable narrows it. */
	public static final StringShort NARROWED = Strings.intern("narrowed");
	/** In a gate's input: where the use sends a value, when it sends one. */
	public static final StringShort DESTINATION = Strings.intern("destination");
	/** A lifecycle control was accepted; does not assert remote cessation. */
	public static final StringShort ACCEPTED = Strings.intern("accepted");
	/** On an agent: the principal whose authority its harness runs under, and
	 *  whose authority an update needs. Absent means the agent's owner. */
	public static final StringShort CONTROLLER = Strings.intern("controller");
	/** On a record whose work continues after the request that made it: the
	 *  verified UCAN proofs the caller presented, presented again when the work
	 *  continues. Dropped when the work ends and never shown to a caller. */
	public static final StringShort PROOFS = Strings.intern("proofs");
	/** On a record whose work continues after the request that made it, when
	 *  that request acted with another principal's authority (an agent's
	 *  harness under its controller): that authority, as its principal
	 *  ({@link #CALLER}), namespace ({@link #OWNER}) and {@link #PROOFS}. Never
	 *  shown to a caller. */
	public static final StringShort AUTHORITY = Strings.intern("authority");
	/** How the venue authenticated a caller through a channel binding (COG-3 §7),
	 *  as a binding's media and reply operations receive it. Attribution only,
	 *  never evidence. Agent turns stored before the route replaced it carry it
	 *  too. */
	public static final StringShort AUTHENTICATION = Strings.intern("authentication");
	/** Beside a request or message an agent receives, and on its history turn:
	 *  where the request started and each handover that carried it to the
	 *  agent, one record per adapter. Venue-internal: its shape is not a
	 *  contract, and only the agent's {@code From} element shows it. */
	public static final StringShort ROUTE = Strings.intern("route");
	/** On a route record: the name of the adapter that wrote it. */
	public static final StringShort VIA = Strings.intern("via");
	/** Verified ingress transport on a request's first route record. */
	public static final StringShort TRANSPORT = Strings.intern("transport");
	/** Application protocol known by the ingress endpoint, when any. */
	public static final StringShort PROTOCOL = Strings.intern("protocol");
	/** Credential class established by the verifier, never the bearer itself. */
	public static final StringShort CREDENTIAL_TYPE = Strings.intern("credentialType");
	/** On a route record: the principal it vouches for, which holds the request after it. */
	public static final StringShort PRINCIPAL = Strings.intern("principal");
	/** On the scheduler's route record: when the event that fired was due, in milliseconds since the epoch. */
	public static final StringShort DUE = Strings.intern("due");
	/** On a job record: the id of the nearest <em>recorded</em> job inside whose
	 *  execution this job was dispatched. Absent on top-level jobs. Only the
	 *  up-link is stored; a client reconstructs a job tree by tracing parents. */
	public static final StringShort PARENT = Strings.intern("parent");
	/** On the record of a job the scheduler started: the id of the scheduled event. */
	public static final StringShort SCHEDULE = Strings.intern("schedule");
	public static final StringShort ROLES = Strings.intern("roles");
	public static final StringShort REQUIRES = Strings.intern("requires");
	public static final StringShort EMAIL = Strings.intern("email");
	/** Stable pseudonymous OAuth identity derived from the normalised email. */
	public static final StringShort COVIA_UID = Strings.intern("covia_uid");
	public static final StringShort PROVIDER = Strings.intern("provider");
	/** In a failed model call's {@link #INFO}: the HTTP status the provider answered with. */
	public static final StringShort HTTP_STATUS = Strings.intern("httpStatus");
	/** In a failed model call's {@link #INFO}: the provider's own error code or type, as it sent it. */
	public static final StringShort PROVIDER_CODE = Strings.intern("providerCode");
	/** In a failed model call's {@link #INFO}: the {@code metadata} object of the provider's error, as it sent it. */
	public static final StringShort PROVIDER_METADATA = Strings.intern("providerMetadata");
	/** In a failed model call's {@link #INFO}: the seconds the provider asked its caller to wait. */
	public static final StringShort RETRY_AFTER = Strings.intern("retryAfter");
	public static final StringShort PROVIDER_SUB = Strings.intern("providerSub");
	public static final StringShort SUB = Strings.intern("sub");
	public static final StringShort KID = Strings.intern("kid");
	/** Venue-owned public authenticator registry on a named user record. */
	public static final StringShort AUTHENTICATION_KEYS = Strings.intern("authenticationKeys");
	public static final StringShort KEY = Strings.intern("key");
	public static final StringShort LABEL = Strings.intern("label");
	public static final StringShort ADDED_AT = Strings.intern("addedAt");
	/** Held keys (HELD_KEYS.md): {@code keyring: true} stores a new key or
	 *  phrase in a keyring instead of a secret. */
	public static final StringShort KEYRING = Strings.intern("keyring");
	public static final StringShort KEYS = Strings.intern("keys");
	public static final StringShort MNEMONICS = Strings.intern("mnemonics");
	public static final StringShort ADDED_BY = Strings.intern("addedBy");
	public static final StringShort REVOKED_AT = Strings.intern("revokedAt");
	public static final StringShort REVOKED_BY = Strings.intern("revokedBy");
	/** Whether a registered user is a venue-managed named account (has a
	 *  did:web identity minted from a username) vs. a plain registered DID. */
	public static final StringShort MANAGED = Strings.intern("managed");
	/** Curated public access-policy block on venue status (#255): admission
	 *  policy fields safe to state truthfully to any caller. */
	public static final StringShort ACCESS = Strings.intern("access");

	// Convex related
	public static final StringShort PEER = Strings.intern("peer");
	public static final StringShort NODE = Strings.intern("node");
	public static final StringShort MEMBERS = Strings.intern("members");
	public static final StringShort FOLLOWS = Strings.intern("follows");
	public static final StringShort ADDRESS = Strings.intern("address");
	public static final StringShort SOURCE = Strings.intern("source");
	public static final StringShort SEED = Strings.intern("seed");
	public static final StringShort VENUE = Strings.intern("venue");

	// Access tokens (venue/docs/ACCESS_TOKENS.md)
	/** A set of capabilities bounding what its holder may do: missing means
	 *  unrestricted, empty means none (covia.lattice.Caps). */
	public static final StringShort CAPS = Strings.intern("caps");
	/** When something stops being valid, in milliseconds since the epoch. */
	public static final StringShort EXPIRES = Strings.intern("expires");
	/** On an access token: the identity that created it, whose authority it narrows. */
	public static final StringShort ISSUER = Strings.intern("issuer");
	/** On an access token update: issue a new bearer, so the old one stops working. */
	public static final StringShort ROTATE = Strings.intern("rotate");
	/** On the job of a request to an agent: the access token it came through, as {@code {token, fingerprint}}. */
	public static final StringShort ASKED_WITH = Strings.intern("askedWith");
	/** A one-way hash that tells an access token from any other without showing its id. */
	public static final StringShort FINGERPRINT = Strings.intern("fingerprint");

	// Social rooms
	public static final StringShort ROOM = Strings.intern("room");
	public static final StringShort ROOMS = Strings.intern("rooms");
	public static final StringShort POSTS = Strings.intern("posts");
	public static final StringShort PUBLIC = Strings.intern("public");
	public static final StringShort COUNT = Strings.intern("count");
	public static final StringShort SIGNER = Strings.intern("signer");
	public static final StringShort REPLY_TO = Strings.intern("replyTo");
	public static final StringShort REQUEST_ID = Strings.intern("requestId");
	public static final StringShort BEFORE = Strings.intern("before");
	public static final StringShort OBSERVATION = Strings.intern("observation");
	public static final StringShort GAP = Strings.intern("gap");

	// Callables (venue/docs/CALLABLES.md)
	/** A callable, by reference; in kept authority, the callable whose call left the work running. */
	public static final StringShort CALLABLE = Strings.intern("callable");
	/** On a callable: the operation that decides who may call it, beyond those holding {@code callable/call}. */
	public static final StringShort GATE = Strings.intern("gate");
	/** On work done within a callable's call: each call it came through, outermost first, as {@code {callable, caller}}. */
	public static final StringShort CALLED_THROUGH = Strings.intern("calledThrough");
	/** On the callers gate: the principals and namespaces it admits. */
	public static final StringShort CALLERS = Strings.intern("callers");

	// The relay link (venue/docs/RELAY.md)
	/** Each side's first word on a WebSocket: it can carry calls. */
	public static final StringShort READY = Strings.intern("ready");
	/** On a relayed request: what it is for, such as {@code mcp}. */
	public static final StringShort KIND = Strings.intern("kind");
	/** On a post to a relay: the answer it brings, in place of a poll. */
	public static final StringShort ANSWER = Strings.intern("answer");
	/** On a piece of a request or an answer: more of its body follows. */
	public static final StringShort MORE = Strings.intern("more");
	/** On a poll: the first one since the venue last had a link. */
	public static final StringShort FRESH = Strings.intern("fresh");
	/** On a poll: the last one, as the venue is going. */
	public static final StringShort LEAVING = Strings.intern("leaving");

}
