package com.flipsmart;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;

/**
 * Debounces best-effort snapshot pushes onto one background thread.
 *
 * <p>The executor is rebuilt on demand rather than created once: the services that own this are
 * singletons and RuneLite reuses the plugin instance across disable/enable, so one terminated by
 * {@link #shutdown()} would otherwise stay terminated for the life of the client.
 */
@RequiredArgsConstructor
final class SnapshotPushScheduler
{
	private final String threadName;
	private final long debounceMs;
	private ScheduledExecutorService executor; // NOPMD DoNotUseThreads - desktop plugin, not J2EE
	private ScheduledFuture<?> pending;

	/** Run {@code push} after the debounce, replacing any push still waiting. */
	synchronized void schedule(Runnable push)
	{
		cancelPending();
		if (executor == null || executor.isShutdown())
		{
			executor = Executors.newSingleThreadScheduledExecutor(r -> // NOPMD DoNotUseThreads
			{
				Thread t = new Thread(r, threadName); // NOPMD DoNotUseThreads
				t.setDaemon(true);
				return t;
			});
		}
		pending = executor.schedule(push, debounceMs, TimeUnit.MILLISECONDS);
	}

	synchronized void shutdown()
	{
		cancelPending();
		if (executor != null)
		{
			executor.shutdownNow(); // NOPMD DoNotUseThreads
		}
	}

	private void cancelPending()
	{
		if (pending != null)
		{
			pending.cancel(false);
			pending = null;
		}
	}
}
