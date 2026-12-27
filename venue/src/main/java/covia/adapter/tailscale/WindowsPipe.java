package covia.adapter.tailscale;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;

/**
 * tailscaled's Windows named pipe, opened through kernel32 with the Foreign
 * Function and Memory API. Built only on Java 25 or later (the
 * {@code tailscale-pipe} profile) and loaded reflectively by {@link LocalApi},
 * so the venue still loads on older Java.
 *
 * <p>tailscaled identifies a client by impersonating it as the connection is
 * accepted, before it reads anything, which Windows allows only when the
 * client opened the pipe at the identification level. The JDK's file APIs
 * cannot ask for that, so the pipe is opened here with
 * {@code SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION}, as Tailscale's own
 * client opens it.</p>
 *
 * <p>The handle is synchronous. {@link #close()} from another thread, as
 * {@link LocalApi}'s deadline does, cancels a read or write in progress with
 * {@code CancelIoEx}; the handle is released only once no call is using it,
 * so a stale handle value is never read. A blocked call holds its carrier
 * thread until it returns or is cancelled.</p>
 */
final class WindowsPipe implements LocalApi.Connection {

	static final String NO_PIPE = "no such pipe (is tailscaled running?)";
	static final String ACCESS_DENIED = "access denied to the pipe";
	static final String PIPE_BUSY = "all instances of the pipe are busy";
	static final String WINDOWS_ERROR = "Windows error %d %s";
	static final String CANCELLED = "the pipe call was cancelled";
	static final String CLOSED = "the pipe is closed";

	private static final int GENERIC_READ = 0x80000000;
	private static final int GENERIC_WRITE = 0x40000000;
	private static final int OPEN_EXISTING = 3;
	private static final int SECURITY_SQOS_PRESENT = 0x00100000;
	private static final int SECURITY_IDENTIFICATION = 0x00010000;
	private static final int ERROR_FILE_NOT_FOUND = 2;
	private static final int ERROR_ACCESS_DENIED = 5;
	private static final int ERROR_BROKEN_PIPE = 109;
	private static final int ERROR_PIPE_BUSY = 231;
	private static final int ERROR_OPERATION_ABORTED = 995;
	private static final int BUFFER = 64 * 1024;

	private static final StructLayout STATE = Linker.Option.captureStateLayout();
	private static final VarHandle LAST_ERROR =
		STATE.varHandle(MemoryLayout.PathElement.groupElement("GetLastError"));
	private static final MethodHandle CREATE_FILE;
	private static final MethodHandle READ_FILE;
	private static final MethodHandle WRITE_FILE;
	private static final MethodHandle CANCEL_IO_EX;
	private static final MethodHandle CLOSE_HANDLE;

	static {
		Linker linker = Linker.nativeLinker();
		SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
		Linker.Option lastError = Linker.Option.captureCallState("GetLastError");
		CREATE_FILE = linker.downcallHandle(kernel32.find("CreateFileW").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS), lastError);
		FunctionDescriptor io = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
			ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS);
		READ_FILE = linker.downcallHandle(kernel32.find("ReadFile").orElseThrow(), io, lastError);
		WRITE_FILE = linker.downcallHandle(kernel32.find("WriteFile").orElseThrow(), io, lastError);
		CANCEL_IO_EX = linker.downcallHandle(kernel32.find("CancelIoEx").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
		CLOSE_HANDLE = linker.downcallHandle(kernel32.find("CloseHandle").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
	}

	private final MemorySegment handle;
	private final Arena arena = Arena.ofShared();
	private final MemorySegment buffer = arena.allocate(BUFFER);
	private final MemorySegment count = arena.allocate(ValueLayout.JAVA_INT);
	private final MemorySegment state = arena.allocate(STATE);
	private final InputStream in = new InputStream() {
		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return (read(one, 0, 1) < 0) ? -1 : one[0] & 0xFF;
		}
		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			return (len == 0) ? 0 : readInto(b, off, len);
		}
	};
	private final OutputStream out = new OutputStream() {
		@Override
		public void write(int b) throws IOException {
			write(new byte[] {(byte) b}, 0, 1);
		}
		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			writeFrom(b, off, len);
		}
	};

	/** Guards the handle's life: calls in flight, closing and release. */
	private final Object lock = new Object();
	private int inFlight;
	private boolean closed;
	private boolean released;

	private WindowsPipe(MemorySegment handle) {
		this.handle = handle;
	}

	/**
	 * Opens the pipe at the identification impersonation level.
	 *
	 * @throws IOException if it cannot be opened, saying why
	 */
	static LocalApi.Connection open(String name) throws IOException {
		try (Arena call = Arena.ofConfined()) {
			MemorySegment err = call.allocate(STATE);
			MemorySegment h = (MemorySegment) CREATE_FILE.invokeExact(err, call.allocateFrom(name, StandardCharsets.UTF_16LE),
				GENERIC_READ | GENERIC_WRITE, 0, MemorySegment.NULL, OPEN_EXISTING,
				SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, MemorySegment.NULL);
			if (h.address() == -1L) throw new IOException(reason((int) LAST_ERROR.get(err, 0L), "opening the pipe"));
			return new WindowsPipe(h);
		} catch (IOException | RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IOException(t);
		}
	}

	@Override
	public InputStream in() {
		return in;
	}

	@Override
	public OutputStream out() {
		return out;
	}

	/** Cancels any call in progress and releases the handle once none is using it. */
	@Override
	public void close() {
		synchronized (lock) {
			if (closed) return;
			closed = true;
			if (inFlight > 0) {
				invoke(() -> { int ignored = (int) CANCEL_IO_EX.invokeExact(handle, MemorySegment.NULL); });
			} else {
				release();
			}
		}
	}

	private int readInto(byte[] b, int off, int len) throws IOException {
		begin();
		try {
			int ok = (int) call(() -> (int) READ_FILE.invokeExact(state, handle, buffer, Math.min(len, BUFFER), count, MemorySegment.NULL));
			if (ok == 0) {
				int error = (int) LAST_ERROR.get(state, 0L);
				if (error == ERROR_BROKEN_PIPE) return -1;
				throw new IOException(reason(error, "reading the pipe"));
			}
			int n = count.get(ValueLayout.JAVA_INT, 0);
			if (n == 0) return -1;
			MemorySegment.copy(buffer, ValueLayout.JAVA_BYTE, 0, b, off, n);
			return n;
		} finally {
			end();
		}
	}

	private void writeFrom(byte[] b, int off, int len) throws IOException {
		while (len > 0) {
			int chunk = Math.min(len, BUFFER);
			begin();
			try {
				MemorySegment.copy(b, off, buffer, ValueLayout.JAVA_BYTE, 0, chunk);
				int ok = (int) call(() -> (int) WRITE_FILE.invokeExact(state, handle, buffer, chunk, count, MemorySegment.NULL));
				if (ok == 0) throw new IOException(reason((int) LAST_ERROR.get(state, 0L), "writing the pipe"));
				int n = count.get(ValueLayout.JAVA_INT, 0);
				off += n;
				len -= n;
			} finally {
				end();
			}
		}
	}

	private void begin() throws IOException {
		synchronized (lock) {
			if (closed) throw new IOException(CLOSED);
			inFlight++;
		}
	}

	private void end() {
		synchronized (lock) {
			inFlight--;
			if (closed && inFlight == 0) release();
		}
	}

	/** Closes the handle and frees the buffers; the lock is held and no call is in flight. */
	private void release() {
		if (released) return;
		released = true;
		invoke(() -> { int ignored = (int) CLOSE_HANDLE.invokeExact(handle); });
		arena.close();
	}

	private static String reason(int error, String doing) {
		return switch (error) {
			case ERROR_FILE_NOT_FOUND -> NO_PIPE;
			case ERROR_ACCESS_DENIED -> ACCESS_DENIED;
			case ERROR_PIPE_BUSY -> PIPE_BUSY;
			case ERROR_OPERATION_ABORTED -> CANCELLED;
			default -> WINDOWS_ERROR.formatted(error, doing);
		};
	}

	@FunctionalInterface
	private interface NativeCall {
		int run() throws Throwable;
	}

	@FunctionalInterface
	private interface NativeAction {
		void run() throws Throwable;
	}

	private static int call(NativeCall c) throws IOException {
		try {
			return c.run();
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IOException(t);
		}
	}

	private static void invoke(NativeAction a) {
		try {
			a.run();
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}
}
