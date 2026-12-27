package covia.venue.relay;

import covia.exception.UnavailableException;

/** A call that a relay could not bring an answer to, and whether the private venue may have run it. */
@SuppressWarnings("serial")
public final class RelayException extends UnavailableException {

	/** How far the call got. */
	public enum Ending {
		/** It never reached the private venue, so nothing has run. */
		NOT_REACHED,
		/** It was handed over, and the link or either side went away, or the answer could not be carried. It may have run. */
		LOST,
		/** It was handed over, and no answer came in time. It may have run. */
		TIMED_OUT
	}

	private final Ending ending;

	RelayException(Ending ending, String message) {
		super(message);
		this.ending = ending;
	}

	public Ending ending() { return ending; }

	/** Whether the private venue may have run the call. */
	public boolean mayHaveRun() { return ending != Ending.NOT_REACHED; }
}
