package covia.venue.socket;

import java.util.concurrent.CompletionStage;

/**
 * What happens on a WebSocket. Every call is on a virtual thread, so it may
 * block, and an exception from {@link #opened} or {@link #message} ends the
 * socket.
 */
public interface SocketListener {

	/** It has opened. No message is read until this returns. */
	default void opened(SocketConnection connection) {}

	/**
	 * A whole text message arrived. The next one is read only once the returned
	 * stage completes, so messages come one at a time and a slow handler holds
	 * the other side back; meanwhile the socket is not taken for silent.
	 *
	 * @return when the message has been dealt with, or null if it has been
	 */
	CompletionStage<?> message(SocketConnection connection, String text);

	/** It has ended, or could not be opened. Called once, perhaps while a message is still being handled. */
	default void closed(SocketEnd end) {}
}
