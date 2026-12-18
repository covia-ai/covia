package covia.venue.socket;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

import covia.exception.FaultException;
import covia.exception.UnavailableException;

/**
 * Keeps one outbound WebSocket open. When it ends, or cannot be opened, the
 * client connects again after a random wait, up to a limit that doubles with
 * each failure in a row until a connection works: the other side sends a
 * message or answers a ping. An opening alone does not count, so a server that
 * accepts and closes at once is not tried in a tight loop.
 *
 * <p>The listener hears of each connection in turn: {@code closed} for every
 * one that ended or failed to open, with the reason.</p>
 */
public final class SocketClient implements AutoCloseable {

	public enum State {
		/** Opening, for the first time or after a refresh, or not started. */
		CONNECTING,
		/** Open. */
		CONNECTED,
		/** The last connection failed: waiting to try again, or trying. */
		RETRYING,
		/** Closed for good. */
		CLOSED
	}

	/** What failed, when the address for a connection could not be made. */
	public static final String ADDRESSING = "Preparing a WebSocket connection";
	private static final String SUPPLIER = "its address supplier";

	private final Supplier<SocketTarget> targets;
	private final SocketSettings settings;
	private final SocketListener listener;
	private final DoubleSupplier random;

	// Guarded by this
	private State state = State.CONNECTING;
	private boolean started;
	private Attempt current;
	private Future<?> pending;
	private int failures;

	/**
	 * @param targets asked for the address and headers before each connection, on a virtual thread, so it may
	 *        block; an exception counts as a failure to connect
	 */
	public SocketClient(Supplier<SocketTarget> targets, SocketSettings settings, SocketListener listener) {
		this(targets, settings, listener, () -> ThreadLocalRandom.current().nextDouble());
	}

	/** @param random where in a wait's range it falls, from 0 up to 1 */
	SocketClient(Supplier<SocketTarget> targets, SocketSettings settings, SocketListener listener, DoubleSupplier random) {
		this.targets = Objects.requireNonNull(targets, "targets");
		this.settings = Objects.requireNonNull(settings, "settings");
		this.listener = Objects.requireNonNull(listener, "listener");
		this.random = random;
	}

	public synchronized State state() { return state; }

	/** Begins connecting. Does nothing once started or closed. */
	public synchronized void start() {
		if (started || state == State.CLOSED) return;
		started = true;
		connectAfter(0);
	}

	/** As {@link SocketConnection#send}, on the connection open now; fails when none is, and keeps nothing for the next. */
	public CompletableFuture<Void> send(String text) {
		SocketConnection connection;
		synchronized (this) { connection = (state == State.CONNECTED) ? current.connection : null; }
		if (connection == null) return CompletableFuture.failedFuture(new UnavailableException(SocketConnection.NOT_OPEN));
		return connection.send(text);
	}

	/**
	 * Replaces the connection at a random moment within the given time, which
	 * keeps many clients told to come back from doing so at once. Until then it
	 * carries messages as before. Does nothing while none is open.
	 */
	public synchronized void refresh(Duration within) {
		if (state != State.CONNECTED) return;
		Attempt attempt = current;
		Future<?> replaced = pending;
		if (replaced != null) replaced.cancel(false);
		pending = settings.clock().schedule((long) (random.getAsDouble() * within.toMillis()), () -> {
			synchronized (this) {
				if (current != attempt || state != State.CONNECTED) return;
				attempt.refreshed = true;
			}
			attempt.connection.close();
		});
	}

	/** Closes the connection and stops for good. Idempotent. */
	@Override
	public void close() {
		Attempt open;
		synchronized (this) {
			if (state == State.CLOSED) return;
			state = State.CLOSED;
			if (pending != null) pending.cancel(false);
			open = current;
		}
		if (open != null) open.connection.close();
	}

	/** Caller holds this. */
	private void connectAfter(long millis) {
		pending = settings.clock().schedule(millis, this::connect);
	}

	private void connect() {
		synchronized (this) { if (state == State.CLOSED) return; }
		SocketTarget target;
		try {
			target = Objects.requireNonNull(targets.get(), "target");
		} catch (RuntimeException | Error e) {
			String reason = FaultException.within(ADDRESSING, SUPPLIER, e).getMessage();
			try {
				listener.closed(new SocketEnd(SocketEnd.Kind.FAILED, null, String.valueOf(reason)));
			} finally {
				synchronized (this) { if (state != State.CLOSED) retry(); }
			}
			return;
		}
		Attempt attempt = new Attempt();
		synchronized (this) {
			if (state == State.CLOSED) return;
			attempt.connection = new SocketConnection(target, settings, attempt);
			current = attempt;
		}
		attempt.connection.connect();
	}

	/** Caller holds this. */
	private void retry() {
		state = State.RETRYING;
		long limit = settings.firstRetryMillis();
		for (int i = 0; i < failures && limit < settings.maxRetryMillis(); i++) limit *= 2;
		limit = Math.min(limit, settings.maxRetryMillis());
		failures++;
		connectAfter(limit / 2 + (long) (random.getAsDouble() * (limit - limit / 2)));
	}

	/** One connection, and what its end leads to. */
	private final class Attempt implements SocketListener {
		SocketConnection connection;
		boolean refreshed;

		@Override public void opened(SocketConnection opened) {
			synchronized (SocketClient.this) {
				if (current != this) return; // it has ended already, and its listener heard so
				if (state != State.CLOSED) state = State.CONNECTED;
			}
			listener.opened(opened);
		}

		@Override public CompletionStage<?> message(SocketConnection from, String text) {
			return listener.message(from, text);
		}

		@Override public void closed(SocketEnd end) {
			// Before the listener hears, so what it does next meets a client that is not connected
			synchronized (SocketClient.this) {
				current = null;
				if (state != State.CLOSED) state = refreshed ? State.CONNECTING : State.RETRYING;
			}
			try {
				listener.closed(end);
			} finally {
				synchronized (SocketClient.this) {
					if (state != State.CLOSED) {
						if (pending != null) pending.cancel(false);
						if (connection.worked()) failures = 0;
						if (refreshed) connectAfter(0); else retry();
					}
				}
			}
		}
	}
}
