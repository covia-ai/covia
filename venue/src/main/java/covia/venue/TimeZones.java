package covia.venue;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.lang.RT;

/**
 * Time zones as the venue and its users set them: whatever {@link ZoneId}
 * accepts, a region such as {@code Europe/London}, which keeps its clock
 * changes, or a fixed offset such as {@code +01:00} or {@code UTC}. A zone
 * only decides how a time is shown: every time the venue keeps is an instant.
 */
public final class TimeZones {

	private TimeZones() {}

	/** Why a value is not a time zone, given the value. */
	public static final String NOT_A_ZONE = "'%s' is not a time zone: give a zone name such as "
		+ "Europe/London, or an offset such as +01:00 or UTC";

	/** The zone {@code value} names, or null when it is not text naming one. */
	public static ZoneId parse(ACell value) {
		AString text = RT.ensureString(value);
		if (text == null) return null;
		try {
			return ZoneId.of(text.toString());
		} catch (DateTimeException e) {
			return null;
		}
	}

	/** Null when {@code value} names a zone, else the reason it does not. */
	public static String problem(ACell value) {
		if (parse(value) != null) return null;
		AString text = RT.ensureString(value);
		return NOT_A_ZONE.formatted((text != null) ? text : RT.toString(value));
	}

	/**
	 * The zone as a reader is told it at {@code at}: its name and its offset
	 * then, such as {@code Australia/Sydney, UTC+11}, or the offset alone for
	 * a zone that is one, such as {@code UTC} or {@code UTC+05:30}.
	 */
	public static String describe(ZoneId zone, Instant at) {
		ZoneOffset offset = zone.getRules().getOffset(at);
		String utc = utc(offset);
		return (zone.normalized() instanceof ZoneOffset) ? utc : zone.getId() + ", " + utc;
	}

	/** {@code UTC}, {@code UTC+11} or {@code UTC+05:30}. */
	private static String utc(ZoneOffset offset) {
		int seconds = offset.getTotalSeconds();
		if (seconds == 0) return "UTC";
		String id = offset.getId();   // +11:00, -03:30
		return "UTC" + (seconds % 3600 == 0 ? id.substring(0, 3) : id);
	}
}
