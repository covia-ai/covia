package covia.venue.api;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.HTTPAuthSecurityScheme;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.SecurityRequirement;
import org.a2aproject.sdk.spec.SecurityScheme;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.grid.Status;

/**
 * Stateless conversion between Covia's ACell world and the A2A spec POJOs.
 *
 * <p>Covia stays ACell-native internally (Job data, lattice records, etc).
 * A2A wire traffic is spec POJOs + gson. This class is the single membrane.
 * Every method is a pure function; test in isolation without Javalin or
 * any engine state.</p>
 */
public class A2ACodec {

	/** Internal record field name for an A2A message role. */
	public static final AString ROLE = Strings.intern("role");
	/** Internal record field name for an A2A message parts list. */
	public static final AString PARTS = Strings.intern("parts");
	/** Internal record field name for an A2A contextId (groups related tasks). */
	public static final AString CONTEXT_ID = Strings.intern("contextId");
	/** Internal record field name for an A2A messageId. */
	public static final AString MESSAGE_ID = Fields.MESSAGE_ID;
	private static final AString ARTIFACTS = Strings.intern("artifacts");
	/** Internal record field name for an artifactId. */
	public static final AString ARTIFACT_ID = Strings.intern("artifactId");

	private static final AString ROLE_USER = Strings.intern("user");
	private static final AString ROLE_AGENT = Strings.intern("agent");

	private A2ACodec() {}

	// ==================== Per-agent endpoint addressing (COG-14) ====================

	/** The venue's A2A root. Everything after it is a resource's grid address. */
	static final String A2A_PREFIX = "/a2a/";

	/** The lattice namespace agents live under: {@code <ownerDID>/g/<agentId>}. */
	static final String AGENT_NAMESPACE = "g";

	/**
	 * A resolved per-agent A2A endpoint: the owner's DID and the agent id, which
	 * together form the canonical grid address {@code <ownerDID>/g/<agentId>}.
	 */
	public record AgentRef(String ownerDid, String agentId) {
		/** The canonical Covia grid address {@code <ownerDID>/g/<agentId>}. */
		public String gridAddress() {
			return ownerDid + "/" + AGENT_NAMESPACE + "/" + agentId;
		}
	}

	/**
	 * Build the per-agent A2A endpoint URL. The path below the A2A root is the
	 * agent's canonical grid address verbatim, so a per-agent endpoint is exactly
	 * {@code <baseUrl>/a2a/<ownerDID>/g/<agentId>} — one addressing vocabulary
	 * shared with the rest of the lattice, not a parallel one.
	 *
	 * <p>The DID, the {@code g} namespace, and the agent id are each a single
	 * path segment; standard {@code did:key} / {@code did:web} DIDs carry no
	 * path-reserved slashes (a {@code did:web} port is already {@code %3A}-encoded),
	 * so they need no escaping.</p>
	 *
	 * @param baseUrl the venue's external base URL, without a trailing slash
	 */
	public static String agentEndpointUrl(String baseUrl, String ownerDid, String agentId) {
		return baseUrl + A2A_PREFIX + ownerDid + "/" + AGENT_NAMESPACE + "/" + agentId;
	}

	/**
	 * Parse a per-agent A2A endpoint path ({@code /a2a/<ownerDID>/g/<agentId>})
	 * into an {@link AgentRef}, or {@code null} if it is not a well-formed
	 * per-agent endpoint. The path below {@code /a2a/} must be an agent grid
	 * address: a DID, the {@code g} namespace segment, and a single agent id.
	 */
	public static AgentRef parseAgentEndpoint(String path) {
		if (path == null || !path.startsWith(A2A_PREFIX)) return null;
		String address = path.substring(A2A_PREFIX.length());   // <ownerDID>/g/<agentId>
		// Reject an encoded slash anywhere in the address. The venue's Jetty
		// rejects a raw %2F in the path by default (covia#153); this guard means
		// a per-agent endpoint can never smuggle a slash into a segment whatever
		// the transport's decode behaviour, keeping segment parsing unambiguous.
		// (A did:web port is %3A, not %2F, so it is unaffected.)
		if (address.toLowerCase(java.util.Locale.ROOT).contains("%2f")) return null;
		int firstSlash = address.indexOf('/');
		if (firstSlash <= 0) return null;
		String ownerDid = address.substring(0, firstSlash);
		if (!ownerDid.startsWith("did:")) return null;          // owner must be a DID
		String tail = address.substring(firstSlash + 1);        // g/<agentId>
		String nsPrefix = AGENT_NAMESPACE + "/";
		if (!tail.startsWith(nsPrefix)) return null;            // only the agent namespace
		String agentId = tail.substring(nsPrefix.length());
		if (agentId.isEmpty() || agentId.indexOf('/') >= 0) return null; // one final segment
		return new AgentRef(ownerDid, agentId);
	}

	// ==================== Agent Card rendering (COG-14) ====================

	/** The name an Agent Card gives the bearer token a venue takes. */
	static final String BEARER = "bearer";

	/** How a caller signs in, on every card. */
	private static final Map<String, SecurityScheme> SECURITY_SCHEMES = Map.of(BEARER,
		new HTTPAuthSecurityScheme(null, "Bearer", "A token this venue accepts, as for its REST API"));

	/** What a card requires when it can't be used without signing in. */
	private static final List<SecurityRequirement> SIGN_IN =
		List.of(SecurityRequirement.builder().scheme(BEARER, List.of()).build());

	/**
	 * Build an A2A Agent Card. Shared by the venue front-door card and per-agent
	 * cards (COG-14), so the capabilities / transports / modes stay consistent
	 * across both.
	 *
	 * @param name        the agent's display name
	 * @param description the agent's description
	 * @param version     the venue/agent version string
	 * @param provider    the hosting venue, as the card's {@code provider}
	 * @param endpointUrl the JSON-RPC endpoint clients POST to (the card's interface)
	 * @param signIn      whether a caller has to sign in
	 * @param skills      what the agent offers to do, on the venue's extended card the caller's agents too (#187)
	 */
	public static AgentCard agentCard(String name, String description, String version,
			AgentProvider provider, String endpointUrl, boolean signIn, List<AgentSkill> skills) {
		// extendedAgentCard = true: GetExtendedAgentCard is served on both the
		// front door (the authenticated catalogue, #187) and per-agent endpoints.
		AgentCapabilities capabilities = new AgentCapabilities(true, false, true, null);
		AgentInterface iface = new AgentInterface("JSONRPC", endpointUrl, "", "1.0");
		List<String> modes = List.of("text/plain", "application/json");
		// Not the SDK's builder: it adds preferredTransport, a field A2A 1.0 removed.
		// The last three are such fields: url, preferredTransport, additionalInterfaces.
		return new AgentCard(name, description, provider, version, null, capabilities, modes, modes, skills,
				SECURITY_SCHEMES, signIn ? SIGN_IN : null, null, List.of(iface), null,
				null, null, null);
	}

	/**
	 * An agent as one skill: its entry in the extended card's catalogue (#187),
	 * and what its own card lists when its config names no skills. The skill id is the agent's canonical grid address
	 * ({@code <ownerDID>/g/<agentId>}), which is also its A2A endpoint path —
	 * a client reaches the agent at {@code <origin>/a2a/<skill.id>} and fetches
	 * its card at the well-known path below that base.
	 */
	public static AgentSkill agentSkill(String gridAddress, String name, String description) {
		return new AgentSkill(gridAddress, name, description,
				List.of("covia-agent"), List.of(), List.of(), List.of(), List.of());
	}

	// ==================== TaskState mapping ====================

	/**
	 * Reverse mapping: A2A TaskState → Covia Status. Used by the outbound A2A
	 * adapter when mirroring a remote Task's lifecycle onto a local Job.
	 */
	public static AString fromTaskState(TaskState state) {
		if (state == null) return Status.PENDING;
		return switch (state) {
			case TASK_STATE_SUBMITTED      -> Status.PENDING;
			case TASK_STATE_WORKING        -> Status.STARTED;
			case TASK_STATE_COMPLETED      -> Status.COMPLETE;
			case TASK_STATE_FAILED         -> Status.FAILED;
			case TASK_STATE_CANCELED       -> Status.CANCELLED;
			case TASK_STATE_REJECTED       -> Status.REJECTED;
			case TASK_STATE_INPUT_REQUIRED -> Status.INPUT_REQUIRED;
			case TASK_STATE_AUTH_REQUIRED  -> Status.AUTH_REQUIRED;
			case TASK_STATE_UNSPECIFIED    -> Status.FAILED;
		};
	}

	/**
	 * Map a Covia Status string to an A2A TaskState.
	 *
	 * <p>Covia PAUSED has no A2A equivalent; we collapse it to WORKING so the
	 * client sees the task as still in progress. TIMEOUT folds into FAILED.</p>
	 */
	public static TaskState toTaskState(AString coviaStatus) {
		if (coviaStatus == null) return TaskState.TASK_STATE_SUBMITTED;
		if (Status.PENDING.equals(coviaStatus)) return TaskState.TASK_STATE_SUBMITTED;
		if (Status.STARTED.equals(coviaStatus)) return TaskState.TASK_STATE_WORKING;
		if (Status.COMPLETE.equals(coviaStatus)) return TaskState.TASK_STATE_COMPLETED;
		if (Status.FAILED.equals(coviaStatus)) return TaskState.TASK_STATE_FAILED;
		if (Status.TIMEOUT.equals(coviaStatus)) return TaskState.TASK_STATE_FAILED;
		if (Status.CANCELLED.equals(coviaStatus)) return TaskState.TASK_STATE_CANCELED;
		if (Status.REJECTED.equals(coviaStatus)) return TaskState.TASK_STATE_REJECTED;
		if (Status.INPUT_REQUIRED.equals(coviaStatus)) return TaskState.TASK_STATE_INPUT_REQUIRED;
		if (Status.AUTH_REQUIRED.equals(coviaStatus)) return TaskState.TASK_STATE_AUTH_REQUIRED;
		if (Status.PAUSED.equals(coviaStatus)) return TaskState.TASK_STATE_WORKING;
		return TaskState.TASK_STATE_UNSPECIFIED;
	}

	// ==================== Task construction ====================

	/**
	 * Build an A2A Task from a Covia Job data record.
	 *
	 * <p>Task.id = hex-encoded Job ID. contextId falls back to the Job ID if
	 * unset (a single-task conversation). Artifacts = output wrapped as one
	 * Artifact with a single Part. History = persisted message log.</p>
	 */
	public static Task toTask(AMap<AString, ACell> jobData) {
		return toTask(jobData, null);
	}

	/**
	 * As {@link #toTask(AMap)}, with no more of the history than a caller asks
	 * for (A2A 1.0 §3.2.4).
	 *
	 * @param historyLength how many of the most recent messages to carry, or null for all
	 */
	public static Task toTask(AMap<AString, ACell> jobData, Integer historyLength) {
		if (jobData == null) throw new IllegalArgumentException("jobData must not be null");

		Blob jobId = extractJobId(jobData);
		String id = jobId.toHexString();
		String contextId = extractContextId(jobData, id);
		TaskStatus status = toTaskStatus(jobData);
		List<Artifact> artifacts = toArtifacts(jobData);
		List<Message> history = toHistory(jobData, contextId, id);
		if (historyLength != null && historyLength < history.size()) {
			history = history.subList(history.size() - historyLength, history.size());
		}

		return new Task(id, contextId, status, artifacts, history, null);
	}

	/**
	 * Build a TaskStatus from a Job data record. A working Task's status
	 * carries the Job's progress as its message, and that of a Task that ended
	 * without completing carries why.
	 */
	public static TaskStatus toTaskStatus(AMap<AString, ACell> jobData) {
		TaskState state = toTaskState(RT.ensureString(jobData.get(Fields.STATUS)));
		OffsetDateTime ts = extractTimestamp(jobData);
		Message message = switch (state) {
			case TASK_STATE_WORKING -> progressMessage(jobData);
			case TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_REJECTED -> reasonMessage(jobData);
			default -> null;
		};
		return new TaskStatus(state, message, ts);
	}

	/** Why a Job did not complete, as an agent Message; null when its record gives no reason. */
	private static Message reasonMessage(AMap<AString, ACell> jobData) {
		ACell error = jobData.get(Fields.ERROR);
		String reason = (error == null) ? "" : error.toString();
		if (reason.isBlank()) return null;
		return statusMessage(jobData, List.of(new TextPart(reason, null)), extractJobId(jobData).toHexString() + "-error");
	}

	/** What a Task's status says, as an agent Message of that Task. */
	private static Message statusMessage(AMap<AString, ACell> jobData, List<Part<?>> parts, String messageId) {
		String taskId = extractJobId(jobData).toHexString();
		return Message.builder()
				.role(Message.Role.ROLE_AGENT)
				.parts(parts)
				.messageId(messageId)
				.contextId(extractContextId(jobData, taskId))
				.taskId(taskId)
				.build();
	}

	// ==================== Progress ====================

	/**
	 * A Job's progress as an agent Message: its line as a TextPart and its
	 * detail as a DataPart. Null when the Job reports none.
	 */
	static Message progressMessage(AMap<AString, ACell> jobData) {
		ACell progress = jobData.get(Fields.PROGRESS);
		String text = covia.grid.Job.progressMessage(progress);
		ACell data = covia.grid.Job.progressData(progress);
		List<Part<?>> parts = new ArrayList<>();
		if (text != null) parts.add(new TextPart(text, null));
		if (data != null) parts.add(new DataPart(JSON.json(data), null));
		if (parts.isEmpty()) return null;
		return statusMessage(jobData, parts, java.util.UUID.randomUUID().toString());
	}

	/**
	 * A remote Task's status message as Covia progress: its text parts are
	 * the line, its data parts the detail. Null when it has neither.
	 */
	public static ACell progressOf(Message message) {
		if (message == null || message.parts() == null) return null;
		StringBuilder text = new StringBuilder();
		List<ACell> data = new ArrayList<>();
		for (Part<?> p : message.parts()) {
			if (p instanceof TextPart t && t.text() != null && !t.text().isBlank()) {
				if (text.length() > 0) text.append(' ');
				text.append(t.text().strip());
			} else if (p instanceof DataPart) {
				ACell cell = fromPart(p);
				if (cell != null) data.add(cell);
			}
		}
		ACell detail = data.isEmpty() ? null : (data.size() == 1) ? data.get(0) : Vectors.create(data);
		if (text.length() > 0) return covia.grid.Job.progressRecord(text.toString(), detail);
		return (detail != null) ? Maps.of(Fields.DATA, detail) : null;
	}

	/**
	 * What a remote agent's reply, a Message or a Task in A2A's JSON, answers:
	 * the text of its parts joined by line breaks, or, when they have none, the
	 * value of a single data part. A Task's parts are those of its artifacts,
	 * which carry its results, or else of its status message. Null when the
	 * reply answers neither way, as one that is only a file.
	 */
	public static ACell replyAnswer(ACell reply) {
		AVector<ACell> results = partsOf(reply);
		AVector<?> artifacts = RT.ensureVector(RT.getIn(reply, ARTIFACTS));
		if (artifacts != null) {
			for (long i = 0; i < artifacts.count(); i++) results = results.concat(partsOf(artifacts.get(i)));
		}
		ACell answer = answerOf(results);
		return (answer != null) ? answer : answerOf(partsOf(RT.getIn(reply, Fields.STATUS, Fields.MESSAGE)));
	}

	private static AVector<ACell> partsOf(ACell holder) {
		AVector<ACell> parts = RT.ensureVector(RT.getIn(holder, PARTS));
		return (parts == null) ? Vectors.empty() : parts;
	}

	/** Reads parts by the fields every version of A2A gives them, {@code text} and {@code data}. */
	private static ACell answerOf(AVector<ACell> parts) {
		StringBuilder text = new StringBuilder();
		for (long i = 0; i < parts.count(); i++) {
			AString part = RT.ensureString(RT.getIn(parts.get(i), Fields.TEXT));
			if (part == null || part.toString().isBlank()) continue;
			if (text.length() > 0) text.append('\n');
			text.append(part);
		}
		if (text.length() > 0) return Strings.create(text.toString());
		return (parts.count() == 1) ? RT.getIn(parts.get(0), Fields.DATA) : null;
	}

	/**
	 * Build a {@link TaskStatusUpdateEvent} for a streaming SSE frame from a
	 * Job data record. The {@code final} flag is set when the state is terminal
	 * (COMPLETED / FAILED / CANCELED / REJECTED) — this tells the client the
	 * stream is ending.
	 */
	public static TaskStatusUpdateEvent toStatusUpdate(AMap<AString, ACell> jobData) {
		Blob jobId = extractJobId(jobData);
		String taskId = jobId.toHexString();
		String contextId = extractContextId(jobData, taskId);
		TaskStatus status = toTaskStatus(jobData);
		// a2a 1.0.0.Final: TaskStatusUpdateEvent.isFinal() is derived from the
		// status state (status.state().isFinal()), so the terminal flag is no
		// longer a constructor argument — the canonical constructor is
		// (taskId, status, contextId, metadata).
		return new TaskStatusUpdateEvent(taskId, status, contextId, null);
	}

	/**
	 * Wrap a Job's output as a single A2A Artifact. Returns empty list when the
	 * job has no output (i.e. not in a terminal state that produced one).
	 */
	private static List<Artifact> toArtifacts(AMap<AString, ACell> jobData) {
		ACell output = jobData.get(Fields.OUTPUT);
		if (output == null) return List.of();
		List<Part<?>> parts = new ArrayList<>(2);
		if (output instanceof AMap<?, ?> && RT.getIn(output, Fields.OUTPUT) instanceof AString text && !text.isEmpty()) {
			parts.add(new TextPart(text.toString(), null));
		}
		parts.add(toPart(output));
		Artifact artifact = Artifact.builder()
				.artifactId(extractJobId(jobData).toHexString())
				.parts(parts)
				.build();
		return List.of(artifact);
	}

	/**
	 * Build the message history for a Task. Each entry in the persistent
	 * {@link Fields#HISTORY} slot is a map with role + parts; we turn each
	 * into an A2A Message.
	 */
	@SuppressWarnings("unchecked")
	private static List<Message> toHistory(AMap<AString, ACell> jobData, String contextId, String taskId) {
		ACell h = jobData.get(Fields.HISTORY);
		if (!(h instanceof AMap || h instanceof convex.core.data.AVector)) return List.of();
		if (!(h instanceof convex.core.data.AVector)) return List.of();
		convex.core.data.AVector<ACell> hist = (convex.core.data.AVector<ACell>) h;
		List<Message> out = new ArrayList<>((int) hist.count());
		for (long i = 0; i < hist.count(); i++) {
			ACell e = hist.get(i);
			if (!(e instanceof AMap)) continue;
			Message m = fromMessageRecord((AMap<AString, ACell>) e, contextId, taskId);
			if (m != null) out.add(m);
		}
		return out;
	}

	// ==================== Message handling ====================

	/**
	 * Convert an inbound A2A Message (from SendMessage) to a Covia history
	 * record. Preserves role, parts, messageId, and any referenceTaskIds.
	 * Role is not trusted — inbound messages are always stored as "user".
	 */
	public static AMap<AString, ACell> toMessageRecord(Message m, boolean trustRole) {
		AString role = trustRole ? roleToCell(m.role()) : ROLE_USER;
		AMap<AString, ACell> record = Maps.of(
				ROLE, role,
				PARTS, partsToCell(m.parts())
		);
		if (m.messageId() != null) {
			record = record.assoc(MESSAGE_ID, Strings.create(m.messageId()));
		}
		if (m.contextId() != null) {
			record = record.assoc(CONTEXT_ID, Strings.create(m.contextId()));
		}
		if (m.taskId() != null) {
			record = record.assoc(Fields.TASK_ID, Strings.create(m.taskId()));
		}
		return record;
	}

	/**
	 * Convert a stored message record to an A2A Message. The stored record
	 * shape is {role, parts, messageId?, contextId?, taskId?} — fall back to
	 * the Task's contextId/taskId if the record didn't carry them.
	 */
	public static Message fromMessageRecord(AMap<AString, ACell> record,
			String defaultContextId, String defaultTaskId) {
		if (record == null) return null;
		Message.Role role = cellToRole(RT.ensureString(record.get(ROLE)));
		List<Part<?>> parts = cellToParts(record.get(PARTS));
		if (parts.isEmpty()) return null;

		String messageId = asString(record.get(MESSAGE_ID));
		if (messageId == null) messageId = java.util.UUID.randomUUID().toString();

		String contextId = asString(record.get(CONTEXT_ID));
		if (contextId == null) contextId = defaultContextId;
		String taskId = asString(record.get(Fields.TASK_ID));
		if (taskId == null) taskId = defaultTaskId;

		return Message.builder()
				.role(role)
				.parts(parts)
				.messageId(messageId)
				.contextId(contextId)
				.taskId(taskId)
				.build();
	}

	// ==================== Part handling ====================

	/**
	 * Wrap an arbitrary ACell as an A2A Part. Strings become TextPart;
	 * maps and everything else become DataPart (with the cell JSON-ified
	 * to a plain Java object for gson). FilePart construction is not
	 * synthesised from bare cells — callers produce FileParts explicitly
	 * when they have URL/bytes metadata.
	 */
	public static Part<?> toPart(ACell cell) {
		if (cell instanceof AString s) {
			return new TextPart(s.toString(), null);
		}
		Object jvm = JSON.json(cell);
		return new DataPart(jvm, null);
	}

	/**
	 * Convert an A2A Part to an ACell suitable for storage or return as
	 * Job input/output. TextPart → AString; DataPart → parsed JSON ACell;
	 * FilePart → map with url/bytes/filename/mediaType fields.
	 */
	public static ACell fromPart(Part<?> p) {
		if (p instanceof TextPart t) {
			return Strings.create(t.text());
		}
		if (p instanceof DataPart d) {
			Object data = d.data();
			if (data == null) return null;
			return JSON.parse(JSON.toString(data));
		}
		if (p instanceof FilePart f) {
			return fileContentToCell(f.file());
		}
		return null;
	}

	private static ACell fileContentToCell(Object fc) {
		if (fc instanceof FileWithUri uri) {
			AMap<AString, ACell> m = Maps.of(
					Fields.URL, Strings.create(uri.uri())
			);
			if (uri.name() != null) m = m.assoc(Fields.FILE_NAME, Strings.create(uri.name()));
			if (uri.mimeType() != null) m = m.assoc(Fields.CONTENT_TYPE, Strings.create(uri.mimeType()));
			return m;
		}
		if (fc instanceof FileWithBytes bytes) {
			AMap<AString, ACell> m = Maps.of(
					Fields.CONTENT, Strings.create(bytes.bytes())
			);
			if (bytes.name() != null) m = m.assoc(Fields.FILE_NAME, Strings.create(bytes.name()));
			if (bytes.mimeType() != null) m = m.assoc(Fields.CONTENT_TYPE, Strings.create(bytes.mimeType()));
			return m;
		}
		return null;
	}

	private static ACell partsToCell(List<Part<?>> parts) {
		if (parts == null || parts.isEmpty()) return Vectors.empty();
		ArrayList<ACell> items = new ArrayList<>(parts.size());
		for (Part<?> p : parts) {
			// Store as a typed descriptor so round-trip preserves kind.
			if (p instanceof TextPart t) {
				items.add(Maps.of(Fields.TYPE, Strings.intern("text"),
						Fields.TEXT, Strings.create(t.text())));
			} else if (p instanceof DataPart d) {
				Object data = d.data();
				ACell stored = data == null ? null : JSON.parse(JSON.toString(data));
				items.add(Maps.of(Fields.TYPE, Strings.intern("data"),
						Strings.intern("data"), stored));
			} else if (p instanceof FilePart f) {
				items.add(Maps.of(Fields.TYPE, Strings.intern("file"),
						Strings.intern("file"), fileContentToCell(f.file())));
			}
		}
		return Vectors.create(items);
	}

	@SuppressWarnings("unchecked")
	private static List<Part<?>> cellToParts(ACell partsCell) {
		if (!(partsCell instanceof convex.core.data.AVector)) return List.of();
		convex.core.data.AVector<ACell> v = (convex.core.data.AVector<ACell>) partsCell;
		List<Part<?>> out = new ArrayList<>((int) v.count());
		for (long i = 0; i < v.count(); i++) {
			ACell e = v.get(i);
			if (!(e instanceof AMap)) continue;
			AMap<AString, ACell> entry = (AMap<AString, ACell>) e;
			AString type = RT.ensureString(entry.get(Fields.TYPE));
			if (type == null) continue;
			String t = type.toString();
			if ("text".equals(t)) {
				AString text = RT.ensureString(entry.get(Fields.TEXT));
				if (text != null) out.add(new TextPart(text.toString(), null));
			} else if ("data".equals(t)) {
				ACell data = entry.get(Strings.intern("data"));
				Object jvm = data == null ? null : JSON.json(data);
				out.add(new DataPart(jvm, null));
			}
			// file round-trip intentionally one-way for now — Parts carrying
			// files are constructed by the server from asset metadata, not
			// reconstructed from stored records.
		}
		return out;
	}

	// ==================== Role mapping ====================

	private static Message.Role cellToRole(AString role) {
		if (role == null) return Message.Role.ROLE_USER;
		String s = role.toString();
		if ("agent".equalsIgnoreCase(s)) return Message.Role.ROLE_AGENT;
		if ("user".equalsIgnoreCase(s)) return Message.Role.ROLE_USER;
		return Message.Role.ROLE_UNSPECIFIED;
	}

	private static AString roleToCell(Message.Role role) {
		if (role == null) return ROLE_USER;
		return switch (role) {
			case ROLE_AGENT -> ROLE_AGENT;
			case ROLE_USER -> ROLE_USER;
			case ROLE_UNSPECIFIED -> ROLE_USER;
		};
	}

	// ==================== Extractors ====================

	private static Blob extractJobId(AMap<AString, ACell> jobData) {
		ACell id = jobData.get(Fields.ID);
		if (id instanceof Blob b) return b;
		if (id instanceof convex.core.data.ABlob b) return b.toFlatBlob();
		if (id instanceof AString s) return Blob.fromHex(s.toString());
		throw new IllegalArgumentException("Job record has no id");
	}

	private static String extractContextId(AMap<AString, ACell> jobData, String fallback) {
		// A2A contextId = the agent session (COG-14). A per-agent task Job records
		// its session under SESSION_ID; prefer that, then an explicit contextId,
		// then fall back to the Job id (front-door tasks carry neither). A local
		// agent's session is a Blob, shown in bare hex; a remote agent's is the
		// text its venue gave.
		ACell sid = jobData.get(Fields.SESSION_ID);
		if (sid instanceof convex.core.data.ABlob b) return b.toHexString();
		if (sid instanceof AString s) return s.toString();
		AString ctx = RT.ensureString(jobData.get(CONTEXT_ID));
		return ctx != null ? ctx.toString() : fallback;
	}

	private static OffsetDateTime extractTimestamp(AMap<AString, ACell> jobData) {
		ACell u = jobData.get(Fields.UPDATED);
		if (u instanceof CVMLong l) {
			return OffsetDateTime.ofInstant(Instant.ofEpochMilli(l.longValue()), ZoneOffset.UTC);
		}
		return OffsetDateTime.now(ZoneOffset.UTC);
	}

	private static String asString(ACell cell) {
		AString s = RT.ensureString(cell);
		return s == null ? null : s.toString();
	}

}
