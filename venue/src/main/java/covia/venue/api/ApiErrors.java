package covia.venue.api;

import java.nio.charset.StandardCharsets;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.util.JSON;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;

/**
 * The REST API's error body (COG-21): an RFC 9457 problem details object,
 * {@code {"title", "status", "detail", "error"}}. {@code type} is left out,
 * which means {@code about:blank}: the status identifies the problem and
 * {@code title} is its reason phrase. {@code detail} is the reason, and the
 * extension member {@code error} repeats it. A failed run adds its job's
 * {@code errorCode} and {@code info}, when it has them. The status is the route's own: it
 * reports how the API layer handled the request, never a translation of
 * whatever failed below it.
 */
public final class ApiErrors {

	/** Media type of an error body. */
	public static final String PROBLEM_JSON = "application/problem+json";

	private ApiErrors() {}

	/** Writes an error response with the given 4xx or 5xx status and reason. */
	public static void write(Context ctx, int status, String reason) {
		write(ctx, status, reason, null, null);
	}

	/** As {@link #write(Context, int, String)}, with the code and info of the job that failed, each null for none. */
	public static void write(Context ctx, int status, String reason, String code, AMap<AString, ACell> info) {
		ctx.status(status)
			.header("Content-Type", PROBLEM_JSON + "; charset=utf-8")
			.result(body(status, reason, code, info).getBytes(StandardCharsets.UTF_8));
	}

	/** The error body for a status and reason, as JSON. */
	public static String body(int status, String reason) {
		return body(status, reason, null, null);
	}

	private static String body(int status, String reason, String code, AMap<AString, ACell> info) {
		StringBuilder sb = new StringBuilder("{");
		HttpStatus known = HttpStatus.forStatus(status);
		String title = (known != HttpStatus.UNKNOWN) ? known.getMessage() : null;
		if (title != null) sb.append("\"title\": \"").append(JSON.escape(title)).append("\", ");
		// A refusal raised without a reason still says what its status means
		boolean explained = reason != null && !reason.isBlank();
		String detail = JSON.escape(explained ? reason : (title != null ? title : "Error")).toString();
		sb.append("\"status\": ").append(status)
			.append(", \"detail\": \"").append(detail)
			.append("\", \"error\": \"").append(detail).append('"');
		if (code != null) sb.append(", \"errorCode\": \"").append(JSON.escape(code)).append('"');
		if (info != null) sb.append(", \"info\": ").append(JSON.print(info));
		return sb.append('}').toString();
	}
}
