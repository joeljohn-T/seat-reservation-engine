package io.seatengine.support;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

/**
 * Runs N tasks on N threads and releases them at the same instant, to create maximum contention.
 *
 * <p>Two latches: {@code ready} lets the main thread wait until every worker thread is started
 * and parked; {@code start} is then opened once so they all begin together. Without this, the
 * first threads would finish before the last ones were even created, and there'd be no race.
 */
public final class ConcurrentRunner {

	/** What one task returned, or the exception it threw. Exactly one of the two is non-null. */
	public record Outcome<T>(T value, Throwable error) {
	}

	private ConcurrentRunner() {
	}

	public static <T> List<Outcome<T>> runConcurrently(int threads, IntFunction<T> task) {
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<T>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				int index = i;
				futures.add(pool.submit(() -> {
					ready.countDown();
					start.await();
					return task.apply(index);
				}));
			}
			ready.await();
			start.countDown();

			List<Outcome<T>> outcomes = new ArrayList<>();
			for (Future<T> future : futures) {
				try {
					outcomes.add(new Outcome<>(future.get(2, TimeUnit.MINUTES), null));
				} catch (ExecutionException e) {
					outcomes.add(new Outcome<>(null, e.getCause()));
				}
			}
			return outcomes;
		} catch (Exception e) {
			throw new IllegalStateException("concurrent run failed", e);
		} finally {
			pool.shutdownNow();
		}
	}
}
