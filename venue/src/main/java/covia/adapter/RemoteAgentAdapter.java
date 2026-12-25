package covia.adapter;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.remote.ARemoteAgentAdapter;
import covia.adapter.remote.RemoteInteraction;
import covia.adapter.remote.VenueRemoteAgent;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.ResponseException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.Venue;
import covia.venue.JobManager;
import covia.venue.LocalVenue;
import covia.venue.RemoteJobs;
import covia.venue.RequestContext;

/** Native Covia agent task proxy, sharing the external-agent interaction lifecycle. */
public class RemoteAgentAdapter extends ARemoteAgentAdapter<RemoteInteraction> {
	public static final String INVALID_INPUT = "Remote agent request requires an object input and agentId";
	public static final String INVALID_TASK = "Remote agent returned an invalid task identity or status";
	/**
	 * Why a recovered call to an agent on this venue ended: it keeps no caller
	 * context to resume in, or the restart came before it recorded the agent's
	 * task.
	 */
	public static final String LOCAL_INTERRUPTED = "Local agent proxy interrupted by restart; inspect the original task before retrying";
	/**
	 * Why a recovered call to an agent on this venue ended: its caller cannot
	 * act now. Formatted with the reason and the agent's task, which runs on.
	 */
	public static final String CALLER_CANNOT_ACT =
		"This venue restarted and the caller of this job cannot act now (%s), so it no longer follows the agent's task %s; inspect that task before retrying";
	public static final String UNKNOWN_OPERATION = "Unknown remoteagent operation";
	private static final AString PROTOCOL = Strings.intern("covia-agent");
	private static final AString LOCAL_PROTOCOL = Strings.intern("covia-agent-local");
	private static final AString AGENT = Strings.intern("remoteAgent");
	private static final AString AUTHENTICATE_AS = Strings.intern("authenticateAs");

	@Override public String getName() { return "remoteagent"; }
	@Override public String getDescription() { return "Request tasks from Covia agents on this or another venue, with continuation, progress and cancellation."; }
	@Override protected void installAssets() {
		installAsset("remoteagent/request", "/adapters/remoteagent/request.json");
	}
	@Override protected boolean isInteractionOperation(String operation) { return "request".equals(operation) || "chat".equals(operation); }
	@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		if (!isInteractionOperation(getSubOperation(meta))) throw new UnsupportedException(UNKNOWN_OPERATION);
		return engine.jobs().invokeInternal(meta, input, ctx);
	}

	@Override public void validateAgent(AMap<AString, ACell> definition) {
		AString id = RT.ensureString(definition.get(Fields.AGENT_ID));
		if (id == null || id.toString().isBlank()) throw new InvalidInputException(INVALID_INPUT);
	}

	@Override public AgentInvocation agentInvocation(String operation, AMap<AString, ACell> definition,
			ACell content, ACell session) {
		if (!"chat".equals(operation) && !"request".equals(operation))
			return super.agentInvocation(operation, definition, content, session);
		AMap<AString, ACell> input = definition.dissoc(Fields.ADAPTER).dissoc(Fields.SESSION_ID)
			.assoc("chat".equals(operation) ? Fields.MESSAGE : Fields.INPUT, content);
		if (session != null) input = input.assoc(Fields.SESSION_ID, session);
		return new AgentInvocation(operation, input);
	}

	@Override public ACell agentSession(Job job) { return job.getData().get(Fields.SESSION_ID); }
	@Override public ACell agentOutput(Job job) {
		AMap<AString, ACell> output = RT.ensureMap(job.getOutput());
		if (output == null) return job.getOutput();
		return output.containsKey(Fields.RESPONSE) ? output.get(Fields.RESPONSE)
			: output.containsKey(Fields.OUTPUT) ? output.get(Fields.OUTPUT) : output;
	}

	@Override protected void startInteraction(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		AMap<AString, ACell> params = RT.ensureMap(input);
		AString agent = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));
		if (params == null || agent == null || agent.toString().isBlank()
			|| ("request".equals(getSubOperation(meta)) && RT.ensureMap(params.get(Fields.INPUT)) == null)) throw new InvalidInputException(INVALID_INPUT);
		AString target = RT.ensureString(params.get(Fields.VENUE));
		Venue venue;
		AMap<AString, ACell> credentials;
		if (target == null) {
			venue = localVenue(ctx);
			credentials = Maps.empty();
		} else {
			engine.remoteJobs().requireNotClosing();
			VenueConnection connection = VenueConnection.connect(engine, ctx, target, input);
			venue = connection.venue();
			credentials = connection.credentials();
		}
		VenueRemoteAgent proxy = new VenueRemoteAgent(venue, agent);
		RemoteJobs observer = engine.remoteJobs();
		// Which agent recovery follows again is kept with the connection, not on the record
		observer.prepare(job, (target == null ? LOCAL_PROTOCOL : PROTOCOL).toString(),
			target == null ? engine.getDIDString().toString() : target.toString(), credentials.assoc(AGENT, agent));
		if (job.isFinished()) return;
		proxy.submit(getSubOperation(meta), params.dissoc(Fields.VENUE).dissoc(AUTHENTICATE_AS)).whenComplete((accepted, error) -> {
			observer.received(job, () -> {
				if (error != null) {
					if (target == null && unwrap(error) instanceof covia.exception.AuthException) job.fail(unwrap(error));
					else observer.submissionFailed(job, error);
					return;
				}
				try {
					observer.accepted(job, accepted.getID().toHexString(),
						() -> bind(job, proxy, accepted.getID(), target == null));
					if (job.isFinished()) return;
					apply(job, accepted.getData());
				} catch (RuntimeException | Error failure) { observer.submissionUnknown(job, failure); }
				finally {
					AString savedId = RemoteJobs.remoteId(job);
					Blob id = savedId == null ? null : Job.parseID(savedId);
					if (id != null && !job.isFinished()) {
						// A task on this venue is the live Job it was accepted as
						if (target == null) follow(job, proxy, id, accepted);
						else watch(job, proxy, id);
					}
				}
			});
		});
	}

	/**
	 * Binds the job's messages and cancellation to its task. A task on this
	 * venue ({@code local}) is reached in process, whatever shutdown is doing.
	 */
	private void bind(Job job, VenueRemoteAgent proxy, Blob id, boolean local) {
		bindInteraction(job, new RemoteInteraction() {
			@Override public void deliver(AMap<AString, ACell> record) {
				if (!local) engine.remoteJobs().requireNotClosing();
				AMap<AString, ACell> message = RT.ensureMap(record.get(Fields.MESSAGE));
				if (message == null) message = Maps.of(Fields.CONTENT, record.get(Fields.MESSAGE));
				proxy.deliver(id, message);
				// A task followed by its updates reports what the message did by them
				if (local && following.containsKey(job.getID())) return;
				// Discard any older poll that raced the acknowledged continuation.
				engine.remoteJobs().received(job, () -> { if (!job.isFinished()) watch(job, proxy, id); });
			}
			@Override public void cancel() {
				if (local) {
					proxy.cancel(id); // In-process child: propagate before returning.
					return;
				}
				engine.remoteJobs().attemptCancellation(job, id.toHexString(),
					() -> RemoteJobs.cancellationResult(id, proxy.cancel(id)));
			}
		});
	}

	private void watch(Job job, VenueRemoteAgent proxy, Blob id) {
		engine.remoteJobs().observe(job, () -> proxy.task(id), snapshot -> apply(job, snapshot));
	}

	/**
	 * Follows {@code task}, a Job on this venue, by its updates as they are
	 * made rather than by polling. Each update is read again through
	 * {@code proxy}, as the caller acts, and applied behind the job's fence
	 * ({@link RemoteJobs#received}), which takes one read at a time, so the
	 * job always ends on the task's latest state. A task the caller cannot
	 * read now is observed as a remote one is ({@link #watch}), which keeps
	 * trying and says how observation stands in the job's entry.
	 */
	private void follow(Job job, VenueRemoteAgent proxy, Blob id, Job task) {
		Following follow = new Following(job, proxy, id, task);
		Following old = following.put(job.getID(), follow);
		if (old != null) old.stop();
		task.subscribe(follow);
		JobManager.whenFinished(job, follow::stop);
		follow.accept(task); // an update made before the subscription
	}

	/** Calls to an agent on this venue followed by their task's updates, by job id. */
	private final ConcurrentHashMap<Blob, Following> following = new ConcurrentHashMap<>();

	/** Test hook: whether {@code job} follows its task by its updates. */
	boolean follows(Job job) {
		return following.containsKey(job.getID());
	}

	/** A call following its task's updates ({@link #follow}). */
	private final class Following implements Consumer<Job> {
		private final Job job;
		private final VenueRemoteAgent proxy;
		private final Blob id;
		private final Job task;
		private volatile boolean stopped;
		/** Whether a read is waiting to start: one read covers every update made before it. */
		private final AtomicBoolean queued = new AtomicBoolean();

		Following(Job job, VenueRemoteAgent proxy, Blob id, Job task) {
			this.job = job; this.proxy = proxy; this.id = id; this.task = task;
		}

		/** Runs on the thread that updated the task, which must not wait for this job's fence. */
		@Override public void accept(Job updated) {
			if (!stopped && queued.compareAndSet(false, true)) VIRTUAL_EXECUTOR.execute(this::read);
		}

		private void read() {
			queued.set(false);
			engine.remoteJobs().received(job, () -> {
				if (stopped || job.isFinished()) return;
				try {
					apply(job, proxy.task(id).join());
				} catch (RuntimeException unreadable) {
					stop();
					watch(job, proxy, id);
				}
			});
		}

		void stop() {
			stopped = true;
			task.unsubscribe(this);
			following.remove(job.getID(), this);
		}
	}

	private void apply(Job job, AMap<AString, ACell> snapshot) {
		Blob expected = Job.parseID(RemoteJobs.remoteId(job));
		AString status = RT.ensureString(snapshot.get(Fields.STATUS));
		if (expected == null || !expected.equals(Job.parseID(snapshot.get(Fields.ID)))
			|| !(Status.PENDING.equals(status) || Status.STARTED.equals(status) || Status.PAUSED.equals(status)
			|| Status.INPUT_REQUIRED.equals(status) || Status.AUTH_REQUIRED.equals(status) || Status.COMPLETE.equals(status)
			|| Status.FAILED.equals(status) || Status.REJECTED.equals(status) || Status.CANCELLED.equals(status))) {
			throw new ResponseException(INVALID_TASK);
		}
		if (Status.COMPLETE.equals(status)) {
			job.completeWith(snapshot.get(Fields.OUTPUT), data -> observation(data, snapshot, status));
		} else {
			job.update(data -> {
				AMap<AString, ACell> next = observation(data, snapshot, status)
					.assoc(Fields.STATUS, Status.PENDING.equals(status) ? Status.STARTED : status);
				if (snapshot.containsKey(Fields.OUTPUT)) next = next.assoc(Fields.OUTPUT, snapshot.get(Fields.OUTPUT));
				if (Job.isFinished(snapshot)) next = Job.withFailure(next, snapshot);
				return next;
			});
			// The remote Job's progress, as it is there, replaces this Job's in its record.
			job.setProgress(snapshot.get(PROGRESS));
		}
	}

	private static AMap<AString, ACell> observation(AMap<AString, ACell> data,
		AMap<AString, ACell> snapshot, AString status) {
		AMap<AString, ACell> next = RemoteJobs.observed(data, status);
		if (snapshot.containsKey(Fields.SESSION_ID)) next = next.assoc(Fields.SESSION_ID, snapshot.get(Fields.SESSION_ID));
		return next;
	}

	/** This venue, as {@code ctx}'s caller acts on it. */
	private LocalVenue localVenue(RequestContext ctx) {
		LocalVenue local = new LocalVenue(engine);
		local.setRequestContext(ctx);
		return local;
	}

	@Override public void recoverJob(Job job) {
		AMap<AString, ACell> kept = engine.remoteJobs().kept(job);
		if (kept == null) { super.recoverJob(job); return; }
		AString savedId = RemoteJobs.remoteId(job);
		Blob id = savedId == null ? null : Job.parseID(savedId);
		AString agent = RT.ensureString(kept.get(AGENT));
		if (LOCAL_PROTOCOL.equals(kept.get(RemoteJobs.PROTOCOL))) { recoverLocal(job, id, agent); return; }
		if (id == null) { engine.remoteJobs().submissionUnknown(job, null); return; }
		try {
			AMap<AString, ACell> saved = engine.remoteJobs().connection(job);
			if (!VenueConnection.resumable(saved)) { engine.remoteJobs().credentialNotKept(job); return; }
			Venue venue = VenueConnection.restore(engine, engine.jobs().callerContext(job), RT.ensureString(kept.get(RemoteJobs.TARGET)), saved);
			VenueRemoteAgent proxy = new VenueRemoteAgent(venue, agent);
			bind(job, proxy, id, false);
			watch(job, proxy, id);
		} catch (RuntimeException e) { engine.remoteJobs().unavailable(job, e); }
	}

	/**
	 * Follows a call to an agent on this venue again, as its caller acts now
	 * in the state the job keeps ({@link covia.venue.JobManager#callerContext}),
	 * exactly as it first followed it. One that recorded no task cannot be
	 * followed; nor can one that keeps no state, or whose caller cannot act
	 * now. Either way the agent's task runs on: the venue never acts on it
	 * without its caller's authority.
	 */
	private void recoverLocal(Job job, Blob id, AString agent) {
		if (id == null) {
			engine.remoteJobs().end(job, LOCAL_INTERRUPTED);
			return;
		}
		RequestContext caller;
		try {
			caller = engine.jobs().callerContext(job);
		} catch (AuthException cannot) {
			engine.remoteJobs().end(job, CALLER_CANNOT_ACT.formatted(cannot.getMessage(), id));
			return;
		}
		LocalVenue venue = localVenue(caller);
		VenueRemoteAgent proxy = new VenueRemoteAgent(venue, agent);
		bind(job, proxy, id, true);
		Job task;
		try {
			task = venue.getJob(id).join();
		} catch (RuntimeException unreadable) {
			watch(job, proxy, id);
			return;
		}
		follow(job, proxy, id, task);
	}

	@Override public void suspendJob(Job job) {
		Following follow = following.get(job.getID());
		if (follow != null) follow.stop();
		if (engine.remoteJobs().kept(job) != null) engine.remoteJobs().suspend(job);
		else super.suspendJob(job);
	}
}
