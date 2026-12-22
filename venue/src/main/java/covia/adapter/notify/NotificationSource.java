package covia.adapter.notify;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import covia.venue.RequestContext;

/**
 * Implemented by an adapter that publishes notifications. Called during reads
 * and retriable local transactions. Check the exact instance and current read
 * permission without I/O or side effects. False hides even the event count.
 */
public interface NotificationSource {
	boolean mayReadNotifications(RequestContext reader, AMap<AString, ACell> source);

	/** A separate right from reading one delivery. */
	default boolean mayInspectRecipients(RequestContext reader, AMap<AString, ACell> source) {
		return false;
	}
}
