package covia.adapter.kubernetes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Several reads of one cluster, a few at a time: a survey or a discovery
 * neither waits for each in turn nor floods the API server.
 */
final class Reads {
	private Reads() {}

	/** Most reads sent to one cluster at once. */
	static final int CONCURRENT = 8;

	private static final String INTERRUPTED = "Interrupted while reading from a Kubernetes cluster";

	/** What each of {@code reads} found, in their order. A read that fails ends the others and its failure is thrown. */
	static <T> List<T> all(List<Supplier<T>> reads) {
		Semaphore permits = new Semaphore(CONCURRENT);
		try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<T>> futures = new ArrayList<>();
			for (Supplier<T> read : reads) {
				futures.add(exec.submit(() -> {
					permits.acquire();
					try {
						return read.get();
					} finally {
						permits.release();
					}
				}));
			}
			try {
				List<T> found = new ArrayList<>();
				for (Future<T> f : futures) found.add(f.get());
				return found;
			} catch (ExecutionException e) {
				exec.shutdownNow();
				if (e.getCause() instanceof RuntimeException failure) throw failure;
				throw new IllegalStateException(e.getCause());
			} catch (InterruptedException e) {
				exec.shutdownNow();
				Thread.currentThread().interrupt();
				throw new IllegalStateException(INTERRUPTED, e);
			}
		}
	}
}
