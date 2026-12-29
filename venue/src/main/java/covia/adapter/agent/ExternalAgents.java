package covia.adapter.agent;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import convex.core.data.*;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.remote.ARemoteAgentAdapter;
import covia.api.Fields;
import covia.exception.ConflictException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.*;

/** Optional agent facet dispatch. Absence alone selects the historical native runtime. */
public final class ExternalAgents {
	public static final String INVALID = "agent must be an object with a non-empty adapter name";
	public static final String UNAVAILABLE = "Agent adapter is unavailable or does not support agent definitions: ";
	public static final String UNSUPPORTED = "Operation is not supported for external agents: ";
	public static final String SESSION_BUSY = "External agent session has an active turn; continue or cancel that job first";
	public static final String UNKNOWN_SESSION = "Unknown sessionId; omit sessionId to start a new session";
	/** A turn whose backend job cannot tell whether the agent took it. Takes where it was sent. */
	public static final String NO_RESPONSE = "The agent at %s did not confirm this message, so it may have received it;"
		+ " it will not be sent again, so check with the agent before you repeat it";
	/** After the backend adapter's name, the error code of a turn that fails with {@link #NO_RESPONSE}. */
	public static final String NO_RESPONSE_CODE = ":no-response";
	public static final String MISSING_CHILD = "External agent backend job is unavailable; submission will not be replayed";
	public static final String IMMUTABLE_DEFINITION = "Changing agent metadata requires creating a new agent";
	public static final String NO_ACTIVE_TURN = "External agent message requires an active task or session turn";
	public static final String MISCONFIGURED = "Agent is misconfigured and cannot be reached until it is recreated: ";
	/** In the adapter's data for a job ({@link covia.venue.JobManager#adapterData}): the backend job serving it. */
	public static final AString CHILD = Strings.intern("agentBackendJob");
	/** In the adapter's data: the asking operation, {@code chat} or {@code request}. */
	public static final AString KIND = Strings.intern("agentInteraction");
	private static final AString CHAT = Strings.intern("chat");
	/** In the adapter's data: the DID of the user whose agent it is. */
	public static final AString OWNER = Strings.intern("agentOwner");
	/**
	 * In the adapter's data: the account the backend job is kept in, that of
	 * the agent's controller when the job started, since the harness starts it
	 * in its controller's frame ({@link Engine#harnessContext}). Absent from a
	 * job started before harness work was its controller's: the agent's owner.
	 */
	public static final AString CHILD_ACCOUNT = Strings.intern("agentBackendAccount");
	private final Engine engine;
	/** The backend job serving each running external turn, by the job asking: what {@link #stop} cancels. */
	private final ConcurrentHashMap<Blob, Job> children;

	/**
	 * @param children Backend jobs by asking job, kept by the adapter across these short-lived views
	 */
	public ExternalAgents(Engine engine, ConcurrentHashMap<Blob, Job> children) {
		this.engine = engine;
		this.children = children;
	}

	/** Cancelling a job that asked an external agent cancels the backend job serving it. */
	public void stop(Job parent) {
		Job child = children.remove(parent.getID());
		if (child != null) child.cancel();
	}

	/** Checks a definition offered for a new agent: a bad one is the caller's input. */
	public AMap<AString, ACell> validate(ACell value) {
		AMap<AString, ACell> definition = RT.ensureMap(value);
		AString name = definition == null ? null : RT.ensureString(definition.get(Fields.ADAPTER));
		if (name == null || name.toString().isBlank() || name.toString().contains(":"))
			throw new InvalidInputException(INVALID);
		backend(definition).validateAgent(definition);
		return definition;
	}

	/**
	 * An existing agent's definition, checked again before use. It passed
	 * {@link #validate} when the agent was created and cannot change, so a
	 * failure now is the agent's, not the caller's: the agent cannot be
	 * reached until it is recreated.
	 */
	public AMap<AString, ACell> stored(Agent agent) {
		try {
			return validate(agent.definition());
		} catch (InvalidInputException e) {
			throw new InvalidDefinitionException(MISCONFIGURED + e.getMessage(), e);
		}
	}

	public ARemoteAgentAdapter<?> backend(AMap<AString, ACell> definition) {
		AString name = definition == null ? null : RT.ensureString(definition.get(Fields.ADAPTER));
		AAdapter adapter = name == null ? null : engine.getAdapter(name.toString());
		if (!(adapter instanceof ARemoteAgentAdapter<?> remote))
			throw new UnavailableException(UNAVAILABLE + name);
		return remote;
	}

	public boolean isExternal(Agent agent) {
		return agent != null && agent.definition() != null;
	}

	public void start(Job job, RequestContext caller, AString owner, AString id, AString address,
			Agent agent, String operation, ACell input, Blob sid, boolean supplied) {
		AMap<AString, ACell> definition = stored(agent);
		ARemoteAgentAdapter<?> adapter = backend(definition);
		for (String option : new String[]{"loads", "sessionConfig", "outputPath", "responseSchema", "strict"}) {
			if (RT.getIn(input, option) != null) throw new UnsupportedException(UNSUPPORTED + option);
		}
		// A caller adds only to a session it may: one of its parties, or the agent's own
		// people, unless the venue chose the session (a binding's conversation, security#52).
		// Told only that the session is unknown, as for one that does not exist.
		if (supplied && (agent.session(sid).getRecord() == null
				|| (!caller.isVenueSession() && !agent.mayAddTo(sid, engine.sessionCaller(caller)))))
			throw new NotFoundException(UNKNOWN_SESSION, sid.toHexString());
		ACell content = RT.getIn(input, "chat".equals(operation) ? Fields.MESSAGE : Fields.INPUT);
		engine.jobs().updateAdapterData(job, d -> d.assoc(OWNER, owner).assoc(KIND, Strings.create(operation)));
		job.update(d -> AccessControl.recordAsk(d, caller, id, address, sid));
		if (job.isFinished()) return;
		if (!agent.claimExternalTurn(sid, job.getID(), caller.getAuthorityDID(), caller.getRoute(), content, !supplied))
			throw new ConflictException(SESSION_BUSY);
		if (job.isFinished()) { agent.session(sid).finishExternalTurn(job.getID(), null, null); return; }
		try {
			Session session = agent.session(sid);
			ACell remoteSession = session.remoteSession();
			// Asking the backend is the agent's harness at work, as calling the model is a native
			// agent's: it acts with the agent's controller's authority, never the asking caller's
			// grants, and the backend job keeps it for work it carries on after a restart.
			RequestContext harness = engine.harnessContext(owner, id);
			String from = from(harness, GoalTreeContext.activeConversation(session.rootFrame()), remoteSession == null);
			var invocation = adapter.agentInvocation(operation, definition, content, from, remoteSession);
			AString backendOp = Strings.create(adapter.getName() + ":" + invocation.operation());
			AMap<AString, ACell> meta = Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, backendOp));
			RequestContext execution = harness.withJob(job)
				.withOp(Strings.create("v/ops/" + adapter.getName() + "/" + invocation.operation()));
			var prepared = engine.jobs().prepareAgentInteraction(meta, invocation.input(), execution);
			// The child and the parent's record of it commit together
			try {
				engine.getVenueState().execute(draft -> {
					Blob childId = prepared.record(draft);
					engine.jobs().updateAdapterData(draft, job,
						d -> d.assoc(CHILD, childId).assoc(CHILD_ACCOUNT, execution.getUserDID()));
				});
			} catch (RuntimeException | Error e) {
				prepared.abandon();
				throw e;
			}
			Job child = prepared.accept();
			attach(job, child, agent, sid, adapter);
			if (job.isFinished()) child.cancel();
			else job.setStatus(Status.STARTED);
			prepared.start();
		} catch (RuntimeException | Error e) {
			agent.session(sid).finishExternalTurn(job.getID(), null, null);
			throw e;
		}
	}

	/**
	 * The line naming who sent the last turn of {@code turns}, the one just
	 * claimed, for the backend to show its model: the {@code From} element a
	 * native agent sees before it (AGENT_CONTEXT.md §1.2), rendered from the
	 * stored turn for the agent {@code harness} drives, or null where a native
	 * agent would see none ({@link TurnProvenance#continues}). Continuity is
	 * measured against what the backend has seen: a backend conversation not
	 * yet begun ({@code fresh}) starts from {@link TurnProvenance#START}, and
	 * the previous turn counts only when the backend answered it, so a turn it
	 * may never have received leaves the line in.
	 */
	private String from(RequestContext harness, AVector<ACell> turns, boolean fresh) {
		long n = (turns == null) ? 0 : turns.count();
		AMap<AString, ACell> turn = (n == 0) ? null : RT.ensureMap(turns.get(n - 1));
		TurnProvenance.Key key = (turn == null) ? null : TurnProvenance.key(turn);
		if (key == null) return null;
		TurnProvenance.Key last = null;
		if (fresh) last = TurnProvenance.START;
		else if (n >= 3 && Agent.ROLE_ASSISTANT.equals(RT.getIn(turns.get(n - 2), Agent.K_ROLE))) {
			AMap<AString, ACell> previous = RT.ensureMap(turns.get(n - 3));
			if (previous != null && Agent.ROLE_USER.equals(previous.get(Agent.K_ROLE))) last = TurnProvenance.key(previous);
		}
		if (TurnProvenance.continues(engine, harness, last, key)) return null;
		return TurnProvenance.element(Labels.BRACKET, engine, harness, turn);
	}

	/** Where a backend job's work was sent, as a message may name it: a URL's origin, or a venue's DID. */
	private String at(Job child) {
		AString target = engine.remoteJobs().target(child);
		String origin = (target == null) ? null : AAdapter.origin(target.toString());
		return (origin != null) ? origin : String.valueOf(target);
	}

	private void attach(Job parent, Job child, Agent agent, Blob sid, ARemoteAgentAdapter<?> adapter) {
		AtomicBoolean settled = new AtomicBoolean();
		boolean chat = CHAT.equals(kept(parent, KIND));
		Consumer<Job> listener = j -> {
			try {
				if (!j.isFinished() && RemoteJobs.acceptanceUnknown(j)) {
					// Nobody waits on the backend job itself. Failing it calls this listener again, to fail the turn
					j.fail(adapter.getName() + NO_RESPONSE_CODE, NO_RESPONSE.formatted(at(j)));
					return;
				}
				// A cancelled chat's backend job is left to be cancelled
				if (chat && !j.isFinished() && !parent.isFinished() && adapter.asksNextTurn(j)) {
					// Completing it calls this listener again, to end the turn
					j.completeWith(j.getData().get(Fields.OUTPUT));
					return;
				}
				if (j.isFinished()) {
					if (!settled.compareAndSet(false, true)) return;
					ACell response = Status.COMPLETE.equals(j.getStatus()) ? adapter.agentOutput(j) : null;
					agent.session(sid).finishExternalTurn(parent.getID(), adapter.agentSession(j), response);
					if (Status.COMPLETE.equals(j.getStatus())) {
						AMap<AString, ACell> data = parent.getData();
						AMap<AString, ACell> result = Maps.of(Fields.AGENT_ID, data.get(Fields.AGENT_ID),
							Fields.ADDRESS, data.get(Fields.ADDRESS), Fields.SESSION_ID, data.get(Fields.SESSION_ID));
						if (chat) {
							result = result.assoc(Fields.RESPONSE, response);
						} else {
							result = result.assoc(Fields.ID, parent.getID())
								.assoc(Fields.STATUS, Status.COMPLETE).assoc(Fields.OUTPUT, response);
						}
						ACell reply = adapter.agentReply(j);
						if (reply != null) result = result.assoc(Fields.REPLY, reply);
						parent.completeWith(result);
					} else if (Status.CANCELLED.equals(j.getStatus())) parent.cancel();
					else parent.fail(j.getErrorCode(), j.getErrorMessage() == null ? MISSING_CHILD : j.getErrorMessage(), j.getInfo());
				} else {
					// The parent records the child's status when it changes, and
					// its progress in place of the parent's own.
					AString status = Status.PENDING.equals(j.getStatus()) ? Status.STARTED : j.getStatus();
					parent.update(d -> status.equals(d.get(Fields.STATUS)) ? null : d.assoc(Fields.STATUS, status));
					parent.setProgress(j.getData().get(Fields.PROGRESS));
				}
			} catch (RuntimeException failure) {
				agent.session(sid).finishExternalTurn(parent.getID(), null, null);
				parent.fail(failure);
			}
		};
		child.subscribe(listener);
		children.put(parent.getID(), child);
		if (Status.CANCELLED.equals(parent.getStatus())) stop(parent);
		child.future().whenComplete((v, e) -> {
			child.unsubscribe(listener);
			children.remove(parent.getID(), child);
		});
		listener.accept(child);
	}

	/** Reattach by recorded handle only. The child adapter owns provider recovery. */
	public boolean recover(Job job) {
		if (!owns(job)) return false;
		AString owner = owner(job);
		User user = owner == null ? null : engine.getVenueState().users().user(owner);
		Agent agent = user == null ? null : user.agent(RT.ensureString(job.getData().get(Fields.AGENT_ID)));
		ACell childId = kept(job, CHILD);
		AString account = RT.ensureString(kept(job, CHILD_ACCOUNT));
		Job child = childId == null ? null
			: engine.jobs().getJob(Job.parseID(childId), engine.context((account != null) ? account : owner));
		Blob sid = Ids.stored(job.getData().get(Fields.SESSION_ID));
		if (agent == null || child == null) {
			job.fail(MISSING_CHILD);
			if (agent != null) agent.session(sid).finishExternalTurn(job.getID(), null, null);
			return true;
		}
		attach(job, child, agent, sid, backend(stored(agent)));
		return true;
	}

	/** No execution is replayed when startup finds an abandoned session claim. */
	public void reconcile(Agent agent) {
		for (var entry : agent.getSessions().entrySet()) {
			Blob id = Session.externalJob(RT.ensureMap(entry.getValue()));
			if (id != null && engine.jobs().getJob(id) == null)
				agent.session(entry.getKey()).finishExternalTurn(id, null, null);
		}
	}

	public void cancelAll(Agent agent) {
		for (var entry : agent.getSessions().entrySet()) {
			Blob id = Session.externalJob(RT.ensureMap(entry.getValue()));
			Job parent = id == null ? null : engine.jobs().getJob(id);
			if (parent != null) parent.cancel();
		}
	}

	/** Whether {@code job} is an unfinished call this component serves through an external agent's backend. */
	public boolean owns(Job job) { return kept(job, KIND) != null; }

	/** The DID of the user whose agent serves {@code job}, or null when this component does not serve it. */
	public AString owner(Job job) { return RT.ensureString(kept(job, OWNER)); }

	/** The backend job serving {@code job}, or null when none is started or this component does not serve it. */
	public Job child(Job job) {
		ACell id = kept(job, CHILD);
		return (id == null) ? null : engine.jobs().getJob(Job.parseID(id));
	}

	private ACell kept(Job job, AString key) {
		return RT.getIn(engine.jobs().adapterData(job), key);
	}

	public void deliver(Agent agent, ACell taskId, Blob sid, ACell content) {
		Blob turn = agent.session(sid).externalJob();
		ACell id = taskId != null ? taskId : turn;
		Job parent = id == null ? null : engine.jobs().getJob(Job.parseID(id));
		if (parent == null || !owns(parent) || parent.isFinished() || !parent.getID().equals(turn))
			throw new InvalidStateException(NO_ACTIVE_TURN);
		Job child = child(parent);
		if (child == null) throw new InvalidStateException(MISSING_CHILD);
		backend(stored(agent)).handleMessage(child, Maps.of(Fields.MESSAGE, content));
	}
}
