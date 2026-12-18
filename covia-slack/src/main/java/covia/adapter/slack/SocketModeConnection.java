package covia.adapter.slack;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.util.JSON;
import covia.adapter.messaging.ChannelAuthentication;
import covia.adapter.messaging.MessagingConnection;
import covia.adapter.messaging.MessagingSettings;
import covia.adapter.messaging.WebhookBot;
import covia.exception.UnavailableException;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;

/**
 * One Slack Socket Mode WebSocket, shared by the bindings that hold its app
 * token. Each event goes to every binding of its installation, which applies
 * its own admission. Envelopes are handled one at a time and acknowledged only
 * after durable acceptance; an unacknowledged envelope is redelivered by Slack
 * and deduplicated on its payload's {@code event_id}.
 */
final class SocketModeConnection implements MessagingConnection, SocketListener {
	private static final Logger log = LoggerFactory.getLogger(SocketModeConnection.class);
	static final String CLOSED = "Slack closed the Socket Mode connection before it was ready";
	static final String ENDED = "Slack Socket Mode connection ended: %s";
	private final SlackAdapter adapter;
	private final Supplier<List<WebhookBot<BotSpec>>> members;
	private final CompletableFuture<Void> ended = new CompletableFuture<>();
	private volatile SocketConnection socket;
	private volatile boolean hello;

	private SocketModeConnection(SlackAdapter adapter, Supplier<List<WebhookBot<BotSpec>>> members) { this.adapter = adapter; this.members = members; }

	static SocketModeConnection open(SlackAdapter adapter, Supplier<List<WebhookBot<BotSpec>>> members, URI url) throws Exception {
		var connection = new SocketModeConnection(adapter, members);
		SocketConnection socket = SocketConnection.open(new SocketTarget(url, Map.of()), SocketSettings.DEFAULT.withPing(adapter.keepaliveMillis), connection);
		try { socket.opened().toCompletableFuture().get(30, TimeUnit.SECONDS); }
		catch (Exception e) { socket.close(); throw e; }
		return connection;
	}
	@Override public CompletionStage<Void> ended() { return ended; }
	/** Called once {@link #open} has returned, or by a message, so it is open. */
	@Override public void close() { ended.complete(null); socket.close(); }

	@Override public void opened(SocketConnection connection) { socket = connection; }

	/** The next envelope is read only after this one's acknowledgement is sent. */
	@Override public CompletionStage<?> message(SocketConnection connection, String text) {
		String ack = handle(text);
		return (ack == null) ? null : connection.send(ack);
	}
	@Override public void closed(SocketEnd end) {
		// A close after hello is a routine refresh; before it, the connection never worked.
		if (end.kind() == SocketEnd.Kind.CLOSED && hello) ended.complete(null);
		else ended.completeExceptionally(new UnavailableException(end.kind() == SocketEnd.Kind.CLOSED ? CLOSED : ENDED.formatted(end.reason())));
	}

	/** The acknowledgement to send, or null for none. Never throws. */
	private String handle(String text) {
		try {
			AMap<AString, ACell> envelope = MessagingSettings.object(JSON.parse(text));
			String type = MessagingSettings.required(envelope, "type");
			if (type.equals("hello")) {
				hello = true;
				// Two are normal while Slack hands over a refreshed connection; more mean another app token.
				log.debug("Slack Socket Mode connected; app has {} connection(s)", envelope.get(MessagingSettings.key("num_connections")));
				return null;
			}
			// Slack refreshes connections periodically and warns shortly before it closes one.
			if (type.equals("disconnect")) { close(); return null; }
			String id = MessagingSettings.optional(envelope, "envelope_id");
			if (id == null) return null;
			// Other envelope types (slash commands, interactivity) are acknowledged and ignored.
			if (type.equals("events_api")) {
				List<WebhookBot<BotSpec>> bots = members.get();
				// The last binding is leaving and none can accept: Slack redelivers elsewhere or later.
				if (bots.isEmpty()) return null;
				try {
					var payload = MessagingSettings.object(envelope.get(MessagingSettings.key("payload")));
					boolean bound = false;
					for (WebhookBot<BotSpec> bot : bots) bound |= adapter.admit(bot, payload, ChannelAuthentication.PROVIDER_SESSION);
					if (!bound) log.debug("Slack Socket Mode: dropped an event for an installation without a binding");
				} catch (IllegalArgumentException e) {
					log.debug("Slack Socket Mode: dropped a malformed event");
				}
			}
			return JSON.print(Maps.of("envelope_id", id)).toString();
		} catch (IllegalArgumentException e) {
			return null;
		} catch (RuntimeException e) {
			// Not durably accepted by every binding: leave it unacknowledged so Slack
			// redelivers it; bindings that did accept deduplicate the redelivery.
			log.warn("Slack Socket Mode: event not accepted: {}", e.toString());
			return null;
		}
	}
}
