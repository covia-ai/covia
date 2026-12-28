package covia.venue.server;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;

import org.eclipse.jetty.ee10.servlet.ServletContextRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import covia.exception.CoviaException;
import covia.exception.FaultException;
import io.javalin.http.Context;

/**
 * Responses that fail after they have started (#963). Their status is sent
 * already, so the one way left to tell the caller is to cut the connection
 * before the response's end: ended normally, it would pass for whole.
 *
 * <p>The venue does this for whatever a handler throws. A stream given to
 * {@link Context#result(InputStream)} is read after the handler has returned,
 * where no exception handler sees it fail, so one that may fail goes to
 * {@link #send} instead.</p>
 */
public final class StreamedBody {

	private static final Logger log = LoggerFactory.getLogger(StreamedBody.class);

	/** Logged when a response is cut off: the request, then why. */
	public static final String CUT_OFF = "%s failed after its response had started, which was cut off: %s";

	private StreamedBody() {}

	/** How much of a body is read before its response starts. */
	private static final int FIRST_BLOCK = 8192;

	/**
	 * Sends {@code body} as the response, as {@link Context#result(InputStream)}
	 * does, and closes it. Its first block is read here, so a source that fails at
	 * once is answered with the error, like anything else a handler throws. If
	 * reading fails after that, the failure is logged with the request's id and
	 * the response is cut off ({@link #abort}).
	 *
	 * <p>For files, not live streams: nothing is sent until that block is full
	 * or the source ends.</p>
	 *
	 * @throws IOException if the first block cannot be read
	 */
	public static void send(Context ctx, InputStream body) throws IOException {
		byte[] first;
		try {
			first = body.readNBytes(FIRST_BLOCK);
		} catch (IOException | RuntimeException e) {
			try (body) {
				throw e;
			}
		}
		ctx.result(new Source(ctx, new SequenceInputStream(new ByteArrayInputStream(first), body)));
	}

	/**
	 * Cuts the response off: nothing more of it is sent and its connection is
	 * closed, so the caller sees that it is not whole. For a handler that finds
	 * its response wrong part-way; one that throws needs no call.
	 */
	public static void abort(Context ctx) {
		// The connector speaks HTTP/1.1 (VenueServer), so this response has the connection to itself
		ServletContextRequest.getServletContextRequest(ctx.req())
			.getConnectionMetaData().getConnection().getEndPoint().close();
	}

	/**
	 * Before an error is written in place of a handler's response: drops what the
	 * handler wrote that is not sent yet, or cuts the response off when it cannot
	 * be replaced.
	 *
	 * @param failure what the handler failed with, already logged when it is the venue's fault
	 * @return whether an error can be written
	 */
	static boolean replaceable(Context ctx, Exception failure) {
		var response = ctx.res();
		// A compressed body holds more than the response's buffer does, which a reset would leave
		if (!response.isCommitted() && !response.containsHeader("Content-Encoding")) {
			response.resetBuffer();
			response.setHeader("Content-Length", null);
			return true;
		}
		cutOff(ctx, failure);
		return false;
	}

	/** Aborts for a failure, which a fault's own report has already logged. */
	private static void cutOff(Context ctx, Exception failure) {
		if (!CoviaException.isVenueFailure(failure)) log.warn(CUT_OFF.formatted(request(ctx), failure.getMessage()));
		abort(ctx);
	}

	private static String request(Context ctx) {
		return VenueServer.REQUEST.formatted(ctx.method(), ctx.path(), RequestLog.id(ctx));
	}

	/** Ends when its source fails, having cut the response off. */
	private static final class Source extends FilterInputStream {
		private final Context ctx;

		Source(Context ctx, InputStream source) {
			super(source);
			this.ctx = ctx;
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return (read(one, 0, 1) < 0) ? -1 : one[0] & 0xff;
		}

		@Override
		public int read(byte[] bytes, int offset, int length) throws IOException {
			try {
				return super.read(bytes, offset, length);
			} catch (IOException | RuntimeException e) {
				cutOff(ctx, FaultException.within(request(ctx), FaultException.VENUE, e));
				return -1;
			}
		}
	}
}
