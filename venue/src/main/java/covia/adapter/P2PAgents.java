package covia.adapter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DID;
import convex.auth.ucan.UCAN;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.InvalidInputException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.grid.Job;
import covia.venue.Admission;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.User;
import covia.venue.api.A2A;
import covia.venue.api.A2ACodec;

/** Experimental single-turn A2A exchange. One instance lives for one node launch. */
final class P2PAgents implements AutoCloseable {
	private static final Logger log = LoggerFactory.getLogger(P2PAgents.class);
	private static final Keyword OFFER = Keyword.intern("covia-a2a-v1");
	private static final AString TRANSPORT = Strings.intern("p2p");
	static final AString ASK = Strings.intern("covia-a2a-send-v1");
	static final AString REPLY = Strings.intern("covia-a2a-reply-v1");
	static final AString GENERATION = Strings.intern("generation");
	static final AString DENIED = Strings.intern("denied");
	private static final AString FAILED = Strings.intern("failed");
	static final AString UNKNOWN = Strings.intern("unknown");
	static final AString DONE = Strings.intern("done");

	static final String BAD_AGENTS = "adapters.p2p.agents must list up to 16 distinct <ownerDID>/g/<agentId> addresses";
	static final String BAD_INPUT = "A P2P send needs a remote did:key, an advertised agentId and 1 to 8192 bytes of text";
	static final String NOT_OFFERED = "The destination node has no current offer for this agent";
	static final String NO_ROUTE = "No route accepted the P2P request";
	static final String BUSY = "Too many P2P requests are awaiting replies";
	static final String REFUSED = "The destination refused the P2P agent request";
	static final String TASK_FAILED = "The destination could not complete the P2P agent task";
	static final String UNCERTAIN = "No confirmed P2P agent result. The request may have run";
	private static final int MAX_PENDING = 32;
	private static final int WAIT_SECONDS = 15;

	record Offer(AString generation, AVector<AString> addresses) {}
	private record Pending(AccountKey peer, AString address, CompletableFuture<ACell> result) {}
	private record Request(AccountKey peer, AString id) {}

	private final Engine engine;
	private final P2PNode node;
	private final AVector<AString> addresses;
	private final AString generation = newId();
	private final Map<AString, Pending> pending = new HashMap<>();
	private final Map<Request, Long> seen = new HashMap<>();
	private final Semaphore workers = new Semaphore(MAX_PENDING);
	private volatile boolean closed;

	P2PAgents(Engine engine, P2PNode node, AVector<AString> addresses) {
		this.engine = engine;
		this.node = node;
		this.addresses = addresses;
		node.setMessageHandler(this::receive);
	}

	private static AString newId() {
		return Strings.create(UUID.randomUUID().toString());
	}

	private static A2ACodec.AgentRef ref(AString address) {
		if (address == null || address.count() > 512) return null;
		var target = A2ACodec.parseAgentEndpoint("/a2a/" + address);
		if (target == null || !DID.isCanonicalBase(Strings.create(target.ownerDid()))) return null;
		return AgentAdapter.validNewId(target.agentId()) ? target : null;
	}

	private static AVector<AString> addresses(ACell value) {
		if (!(value instanceof AVector<?> list) || list.count() > 16) return null;
		AVector<AString> result = Vectors.empty();
		for (ACell entry : list) {
			if (!(entry instanceof AString address) || ref(address) == null || result.contains(address)) return null;
			result = result.conj(address);
		}
		return result;
	}

	static AVector<AString> parse(ACell value) {
		if (value == null) return Vectors.empty();
		var addresses = addresses(value);
		if (addresses == null) throw new ConfigurationException(BAD_AGENTS);
		return addresses;
	}

	AHashMap<Keyword, ACell> publish(AHashMap<Keyword, ACell> metadata) {
		if (addresses.isEmpty()) return metadata;
		if (metadata == null) metadata = Maps.empty();
		return metadata.assoc(OFFER, Maps.of(GENERATION, generation, Fields.AGENTS, addresses));
	}

	/** The venue speaks only for its own key. Never resolve an alias or a third-party list of nodes. */
	static Offer offer(ACell info, ACell identity) {
		if (RT.ensureVector(RT.getIn(info, Keywords.TRANSPORTS)) == null) return null;
		ACell raw = RT.getIn(identity, P2PLattice.ID_METADATA, OFFER);
		AString generation = RT.ensureString(RT.getIn(raw, GENERATION));
		if (!validId(generation)) return null;
		var addresses = addresses(RT.getIn(raw, Fields.AGENTS));
		return addresses == null || addresses.isEmpty() ? null : new Offer(generation, addresses);
	}

	private static boolean validId(AString value) {
		if (value == null || value.count() != 36) return false;
		try {
			return UUID.fromString(value.toString()).toString().equals(value.toString());
		} catch (IllegalArgumentException invalid) {
			return false;
		}
	}

	CompletableFuture<ACell> send(ACell input) {
		AString did = RT.ensureString(RT.getIn(input, Fields.DID));
		AccountKey peer = did == null ? null : UCAN.fromDIDKey(did);
		AString address = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));
		AString text = RT.ensureString(RT.getIn(input, Fields.TEXT));
		if (peer == null || peer.equals(engine.getAccountKey()) || ref(address) == null || !validText(text)) {
			throw new InvalidInputException(BAD_INPUT);
		}
		Offer offer = P2PAdapter.offer(node.getCursor().get(), peer);
		if (offer == null || !offer.addresses().contains(address)) {
			throw new UnavailableException(NOT_OFFERED);
		}
		AString id = newId();
		var result = new CompletableFuture<ACell>();
		synchronized (this) {
			if (closed) throw new UnavailableException(NO_ROUTE);
			if (pending.size() >= MAX_PENDING) throw new UnavailableException(BUSY);
			pending.put(id, new Pending(peer, address, result));
		}
		result.whenComplete((value, failure) -> {
			synchronized (this) { pending.remove(id); }
		});
		try {
			var request = Maps.of(Fields.TYPE, ASK, Fields.MESSAGE_ID, id, Fields.AGENT_ID, address,
				GENERATION, offer.generation(), Fields.TEXT, text);
			if (!node.sendPrivateMessage(peer, request)) result.completeExceptionally(new UnavailableException(NO_ROUTE));
		} catch (RuntimeException e) {
			result.completeExceptionally(new UnavailableException(UNCERTAIN, e));
		}
		return result.orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).exceptionallyCompose(error ->
			CompletableFuture.failedFuture(error instanceof TimeoutException ? new UnavailableException(UNCERTAIN) : error));
	}

	private static boolean validText(AString text) {
		return text != null && text.count() > 0 && text.count() <= 8192;
	}

	/** Convex checks destination, sender signature and expiry before calling this on its dispatcher. */
	private void receive(P2PNode.ReceivedMessage message) {
		if (closed || !message.encrypted() || !(message.value() instanceof AHashMap<?, ?> body)) return;
		AString id = RT.ensureString(body.get(Fields.MESSAGE_ID));
		AString address = RT.ensureString(body.get(Fields.AGENT_ID));
		if (!validId(id) || address == null || address.count() > 512) return;
		AccountKey sender = message.sender();
		if (REPLY.equals(body.get(Fields.TYPE))) {
			Pending call;
			synchronized (this) { call = pending.get(id); }
			if (call == null || !sender.equals(call.peer()) || !address.equals(call.address())) return;
			AAdapter.VIRTUAL_EXECUTOR.execute(() -> finish(call, id, body));
			return;
		}
		if (!ASK.equals(body.get(Fields.TYPE)) || addresses.isEmpty() || !workers.tryAcquire()) return;
		AAdapter.VIRTUAL_EXECUTOR.execute(() -> {
			try {
				answer(sender, id, address, body);
			} finally {
				workers.release();
			}
		});
	}

	private static void finish(Pending call, AString id, AHashMap<?, ?> body) {
		ACell status = body.get(Fields.STATUS);
		var result = call.result();
		if (DENIED.equals(status)) result.completeExceptionally(new AuthException(REFUSED));
		else if (FAILED.equals(status)) result.completeExceptionally(new ResponseException(TASK_FAILED));
		else if (UNKNOWN.equals(status)) result.completeExceptionally(new UnavailableException(UNCERTAIN));
		else if (DONE.equals(status) && body.get(Fields.TASK_ID) instanceof AString taskId
				&& taskId.count() == 32 && Blob.fromHex(taskId.toString()) != null && body.containsKey(Fields.OUTPUT)) {
			result.complete(Maps.of(Fields.DID, UCAN.toDIDKey(call.peer()), Fields.AGENT_ID, call.address(),
				Fields.MESSAGE_ID, id, Fields.TASK_ID, taskId, Fields.OUTPUT, body.get(Fields.OUTPUT)));
		}
	}

	/** Keep ids beyond the maximum Convex envelope lifetime and clock lead. Refuse overflow. */
	private synchronized boolean reserve(Request request) {
		long now = System.nanoTime();
		seen.values().removeIf(t -> now - t >= TimeUnit.MINUTES.toNanos(6));
		return !closed && seen.size() < 4096 && seen.putIfAbsent(request, now) == null;
	}

	private void answer(AccountKey sender, AString id, AString address, AHashMap<?, ?> body) {
		AMap<AString, ACell> reply = Maps.of(Fields.TYPE, REPLY, Fields.MESSAGE_ID, id, Fields.AGENT_ID, address);
		AString status;
		try {
			AString text = RT.ensureString(body.get(Fields.TEXT));
			if (!validText(text) || !generation.equals(body.get(GENERATION)) || !addresses.contains(address)) {
				throw new AuthException(REFUSED);
			}
			var target = ref(address);
			User owner = engine.getVenueState().users().user(target.ownerDid());
			Agent agent = owner == null ? null : owner.agent(target.agentId());
			AString caller = UCAN.toDIDKey(sender);
			var config = agent == null || !agent.exists() ? null : agent.getConfig();
			if (!AgentAdapter.acceptsTasks(config) || !Admission.admits(config.get(Fields.ACCEPTS), caller, false)) {
				throw new AuthException(REFUSED);
			}
			engine.admitUser(caller);
			RequestContext ctx = engine.requestContext(caller, null, TRANSPORT, Fields.A2A, Fields.DID);
			engine.requireLocalAccess(ctx, address, Abilities.AGENT_REQUEST);
			if (!reserve(new Request(sender, id))) {
				respond(sender, reply.assoc(Fields.STATUS, UNKNOWN));
				return;
			}
			Message ask = Message.builder().role(Message.Role.ROLE_USER).messageId(id.toString())
				.parts(List.of(new TextPart(text.toString(), null))).build();
			Job task = A2A.startAgentTask(engine, target, ask, ctx);
			ACell result = task.future().get(WAIT_SECONDS, TimeUnit.SECONDS);
			reply = reply.assoc(Fields.TASK_ID, Strings.create(task.getID().toHexString()))
				.assoc(Fields.OUTPUT, RT.getIn(result, Fields.OUTPUT));
			status = DONE;
		} catch (AuthException denied) {
			status = DENIED;
		} catch (ExecutionException | CoviaException failed) {
			status = FAILED;
		} catch (TimeoutException timeout) {
			status = UNKNOWN;
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			return;
		} catch (RuntimeException fault) {
			log.error("P2P A2A agent intake failed", fault);
			status = UNKNOWN;
		}
		respond(sender, reply.assoc(Fields.STATUS, status));
	}

	private void respond(AccountKey sender, AMap<AString, ACell> reply) {
		if (closed) return;
		try {
			node.sendPrivateMessage(sender, reply);
		} catch (IllegalArgumentException | IllegalStateException failed) {
			log.debug("P2P agent reply could not be sent", failed);
		}
	}

	@Override
	public void close() {
		closed = true;
		node.setMessageHandler(null);
		List<Pending> outstanding;
		synchronized (this) {
			outstanding = List.copyOf(pending.values());
			pending.clear();
		}
		for (Pending call : outstanding) call.result().completeExceptionally(new UnavailableException(UNCERTAIN));
	}
}
