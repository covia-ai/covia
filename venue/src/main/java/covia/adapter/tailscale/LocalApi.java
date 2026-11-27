package covia.adapter.tailscale;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import covia.adapter.AAdapter;

/**
 * A client for tailscaled's LocalAPI: HTTP/1.1 over the daemon's own local
 * socket, a Unix domain socket on Linux and macOS and a named pipe on Windows.
 * The JDK's HTTP client speaks over neither, so each request opens a
 * connection, sends one request with {@code Connection: close} and reads the
 * answer to its end.
 *
 * <p>tailscaled decides what the connecting OS user may do: on a Unix socket
 * every local user may read and only root or the configured operator may
 * change anything; on Windows any user allowed to connect may do both.</p>
 */
final class LocalApi {

	/** The Host header tailscaled accepts on its socket. */
	static final String HOST = "local-tailscaled.sock";

	/** tailscaled's default socket on each platform. */
	static final String WINDOWS_PIPE = "\\\\.\\pipe\\ProtectedPrefix\\Administrators\\Tailscale\\tailscaled";
	static final String MACOS_SOCKET = "/var/run/tailscaled.socket";
	static final String UNIX_SOCKET = "/var/run/tailscale/tailscaled.sock";

	/** Windows named pipes are addressed under this prefix. */
	static final String PIPE_PREFIX = "\\\\.\\pipe\\";

	/** The largest answer read; a status for a large tailnet is well under this. */
	static final int MAX_BODY = 16 * 1024 * 1024;
	/** The largest status line or header block read. */
	static final int MAX_HEAD = 64 * 1024;

	/** Reasons a response cannot be read. */
	static final String TIMED_OUT = "no answer within %d ms";
	static final String BAD_STATUS_LINE = "malformed HTTP status line";
	static final String HEAD_TOO_LARGE = "HTTP response head over " + MAX_HEAD + " bytes";
	static final String BODY_TOO_LARGE = "HTTP response body over " + MAX_BODY + " bytes";
	static final String BAD_CHUNK = "malformed chunk size in HTTP response";
	static final String BAD_LENGTH = "malformed Content-Length in HTTP response";

	/** One answer: its HTTP status and body. */
	record Response(int status, byte[] body) {
		String text() {
			return new String(body, StandardCharsets.UTF_8);
		}
	}

	private final String address;
	private final long timeoutMs;

	LocalApi(String address, long timeoutMs) {
		this.address = address;
		this.timeoutMs = timeoutMs;
	}

	/** tailscaled's default socket for the platform this JVM runs on. */
	static String defaultAddress() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.startsWith("windows")) return WINDOWS_PIPE;
		if (os.startsWith("mac")) return MACOS_SOCKET;
		return UNIX_SOCKET;
	}

	/** Whether an address names a Windows named pipe rather than a Unix domain socket. */
	static boolean isPipe(String address) {
		return address.regionMatches(true, 0, PIPE_PREFIX, 0, PIPE_PREFIX.length());
	}

	String address() {
		return address;
	}

	/**
	 * Sends {@code GET <pathAndQuery>} and reads the answer.
	 *
	 * @param pathAndQuery the request target, such as {@code /localapi/v0/status}
	 * @return the answer, whatever its status
	 * @throws NotReachable if the socket cannot be opened: the daemon is
	 *         not running, or this OS user may not connect
	 * @throws IOException if the exchange fails or the answer cannot be read
	 */
	Response get(String pathAndQuery) throws IOException {
		Connection conn = open();
		AtomicBoolean timedOut = new AtomicBoolean();
		CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> {
			timedOut.set(true);
			closeQuietly(conn);
		}, CompletableFuture.delayedExecutor(timeoutMs, TimeUnit.MILLISECONDS, AAdapter.VIRTUAL_EXECUTOR));
		try {
			String request = "GET " + pathAndQuery + " HTTP/1.1\r\n"
				+ "Host: " + HOST + "\r\n"
				+ "Accept: application/json\r\n"
				+ "Connection: close\r\n\r\n";
			conn.out().write(request.getBytes(StandardCharsets.US_ASCII));
			conn.out().flush();
			return read(new BufferedInputStream(conn.in()));
		} catch (IOException e) {
			if (timedOut.get()) throw new IOException(TIMED_OUT.formatted(timeoutMs), e);
			throw e;
		} finally {
			deadline.cancel(false);
			closeQuietly(conn);
		}
	}

	/** The socket could not be opened. */
	@SuppressWarnings("serial")
	static final class NotReachable extends IOException {
		NotReachable(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private interface Connection extends Closeable {
		InputStream in();
		OutputStream out();
	}

	private Connection open() throws NotReachable {
		try {
			return isPipe(address) ? openPipe(address) : openSocket(address);
		} catch (IOException e) {
			throw new NotReachable(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
		}
	}

	private static Connection openSocket(String path) throws IOException {
		SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
		try {
			channel.connect(UnixDomainSocketAddress.of(path));
		} catch (IOException e) {
			channel.close();
			throw e;
		}
		InputStream in = Channels.newInputStream(channel);
		OutputStream out = Channels.newOutputStream(channel);
		return new Connection() {
			public InputStream in() { return in; }
			public OutputStream out() { return out; }
			public void close() throws IOException { channel.close(); }
		};
	}

	/**
	 * A Windows named pipe, opened for overlapped I/O so that closing it
	 * cancels a read in progress: a pipe opened synchronously cannot be
	 * released from another thread, so the deadline could not end a read the
	 * daemon never answers. Positions are ignored on a pipe. The daemon
	 * frames every answer, so nothing reads past its end.
	 */
	private static Connection openPipe(String name) throws IOException {
		AsynchronousFileChannel pipe = AsynchronousFileChannel.open(Path.of(name),
			StandardOpenOption.READ, StandardOpenOption.WRITE);
		InputStream in = new InputStream() {
			public int read() throws IOException {
				byte[] one = new byte[1];
				return (read(one, 0, 1) < 0) ? -1 : one[0] & 0xFF;
			}
			public int read(byte[] b, int off, int len) throws IOException {
				if (len == 0) return 0;
				int n;
				while ((n = await(pipe.read(ByteBuffer.wrap(b, off, len), 0))) == 0) {
					// an empty read is not the end; wait for data
				}
				return n;
			}
		};
		OutputStream out = new OutputStream() {
			public void write(int b) throws IOException {
				write(new byte[] {(byte) b}, 0, 1);
			}
			public void write(byte[] b, int off, int len) throws IOException {
				ByteBuffer buf = ByteBuffer.wrap(b, off, len);
				while (buf.hasRemaining()) await(pipe.write(buf, 0));
			}
		};
		return new Connection() {
			public InputStream in() { return in; }
			public OutputStream out() { return out; }
			public void close() throws IOException { pipe.close(); }
		};
	}

	/** The result of one overlapped pipe read or write. */
	private static int await(Future<Integer> op) throws IOException {
		try {
			return op.get();
		} catch (ExecutionException e) {
			if (e.getCause() instanceof IOException io) throw io;
			throw new IOException(e.getCause());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException();
		}
	}

	private static void closeQuietly(Closeable c) {
		try {
			c.close();
		} catch (IOException ignored) {
			// closing after the exchange; nothing more to do
		}
	}

	// ========== HTTP/1.1 response ==========

	/**
	 * Reads one HTTP/1.1 response: the status line, the headers, then a body
	 * framed by chunked transfer coding, by Content-Length, or by the end of
	 * the connection.
	 */
	static Response read(InputStream in) throws IOException {
		int[] headBudget = {MAX_HEAD};
		String statusLine = line(in, headBudget);
		int status = statusCode(statusLine);
		boolean chunked = false;
		long length = -1;
		String header;
		while (!(header = line(in, headBudget)).isEmpty()) {
			int colon = header.indexOf(':');
			if (colon <= 0) continue;
			String name = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
			String value = header.substring(colon + 1).trim();
			if (name.equals("transfer-encoding")) {
				chunked = value.toLowerCase(Locale.ROOT).contains("chunked");
			} else if (name.equals("content-length")) {
				try {
					length = Long.parseLong(value);
				} catch (NumberFormatException e) {
					throw new IOException(BAD_LENGTH, e);
				}
				if (length < 0) throw new IOException(BAD_LENGTH);
			}
		}
		byte[] body;
		if (chunked) {
			body = chunkedBody(in);
		} else if (length >= 0) {
			if (length > MAX_BODY) throw new IOException(BODY_TOO_LARGE);
			body = in.readNBytes((int) length);
			if (body.length < length) throw new EOFException();
		} else {
			body = in.readNBytes(MAX_BODY + 1);
			if (body.length > MAX_BODY) throw new IOException(BODY_TOO_LARGE);
		}
		return new Response(status, body);
	}

	private static int statusCode(String statusLine) throws IOException {
		String[] parts = statusLine.split(" ", 3);
		if (parts.length < 2 || !parts[0].startsWith("HTTP/1.")) throw new IOException(BAD_STATUS_LINE);
		try {
			return Integer.parseInt(parts[1]);
		} catch (NumberFormatException e) {
			throw new IOException(BAD_STATUS_LINE, e);
		}
	}

	private static byte[] chunkedBody(InputStream in) throws IOException {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		while (true) {
			String sizeLine = line(in, new int[] {MAX_HEAD});
			int semi = sizeLine.indexOf(';');
			String hex = (semi < 0 ? sizeLine : sizeLine.substring(0, semi)).trim();
			long size;
			try {
				size = Long.parseLong(hex, 16);
			} catch (NumberFormatException e) {
				throw new IOException(BAD_CHUNK, e);
			}
			if (size < 0) throw new IOException(BAD_CHUNK);
			if (size == 0) break;
			if (body.size() + size > MAX_BODY) throw new IOException(BODY_TOO_LARGE);
			byte[] chunk = in.readNBytes((int) size);
			if (chunk.length < size) throw new EOFException();
			body.write(chunk);
			line(in, new int[] {MAX_HEAD});
		}
		int[] trailerBudget = {MAX_HEAD};
		while (!line(in, trailerBudget).isEmpty()) {
			// trailers carry nothing this client uses
		}
		return body.toByteArray();
	}

	/** One CRLF- or LF-terminated line, charged against a byte budget. */
	private static String line(InputStream in, int[] budget) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int b;
		while ((b = in.read()) != '\n') {
			if (b < 0) throw new EOFException();
			if (--budget[0] < 0) throw new IOException(HEAD_TOO_LARGE);
			line.write(b);
		}
		int n = line.size();
		byte[] bytes = line.toByteArray();
		if (n > 0 && bytes[n - 1] == '\r') n--;
		return new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
	}
}
