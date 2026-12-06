package org.searlelab.msrawjava.io.thermo;

import java.io.IOException;
import java.time.Duration;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.searlelab.msrawjava.API;
import org.searlelab.msrawjava.logging.Logger;

/**
 * ThermoServerPool provides a synchronized way to access a single GrpcServerLauncher instance, lazily starting
 * the local Thermo server on first use and exposing its listening port to clients.
 */
public final class ThermoServerPool {
	private static final int MAX_START_ATTEMPTS=3;
	private static final long RETRY_SLEEP_MS=250L;
	private static final Duration DEFAULT_START_TIMEOUT=Duration.ofSeconds(180);
	// Single daemon thread so it won't keep the JVM alive
	private static final ExecutorService EXEC=Executors.newSingleThreadExecutor(r -> {
		Thread t=new Thread(r, "thermo-server-launcher");
		t.setDaemon(true);
		return t;
	});

	// One shared future for the singleton launcher
	private static volatile CompletableFuture<GrpcServerLauncher> launcherFuture;
	private static GrpcServerLauncher activeLauncher;
	private static boolean shutdownHookRegistered;
	private static boolean jvmShuttingDown;
	private static volatile Integer processingThreadLimit=null;

	@FunctionalInterface
	interface LauncherFactory {
		GrpcServerLauncher create(Integer threadLimit) throws IOException;
	}

	private ThermoServerPool() {
	}

	/** Lazily start the Thermo server in the background (idempotent). The future fails if the JVM is shutting down. */
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public static CompletableFuture<Integer> startAsync() {
		return startAsync(limit -> new GrpcServerLauncher(GrpcServerLauncher.pickFreePort(), limit));
	}

	static synchronized CompletableFuture<Integer> startAsync(LauncherFactory factory) {
		if (jvmShuttingDown) {
			return CompletableFuture.failedFuture(new IOException("Cannot start Thermo server during JVM shutdown"));
		}
		if (launcherFuture==null||launcherFuture.isCompletedExceptionally()||launcherFuture.isCancelled()) {
			if (!shutdownHookRegistered) {
				try {
					Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(true), "MSRawJava-thermo-shutdown"));
				} catch (IllegalStateException e) {
					jvmShuttingDown=true;
					return CompletableFuture.failedFuture(new IOException("Cannot start Thermo server during JVM shutdown", e));
				}
				shutdownHookRegistered=true;
			}
			Integer threadLimit=processingThreadLimit;
			CompletableFuture<GrpcServerLauncher> future=new CompletableFuture<>();
			launcherFuture=future;
			EXEC.execute(() -> {
				try {
					GrpcServerLauncher launcher=launch(future, threadLimit, factory);
					if (launcherFuture!=future||!future.complete(launcher)) launcher.close();
				} catch (Exception | Error e) {
					future.completeExceptionally(e);
				}
			});
		}
		return launcherFuture.thenApply(GrpcServerLauncher::port);
	}

	private static GrpcServerLauncher launch(CompletableFuture<GrpcServerLauncher> future, Integer threadLimit, LauncherFactory factory)
			throws Exception {
		for (int attempt=1; launcherFuture==future; attempt++) {
			try {
				GrpcServerLauncher launcher=factory.create(threadLimit);
				boolean ready=false;
				try {
					synchronized (ThermoServerPool.class) {
						if (launcherFuture!=future) throw new CancellationException();
						activeLauncher=launcher;
					}
					launcher.start();
					ready=true;
					return launcher;
				} finally {
					if (!ready) {
						launcher.close();
						synchronized (ThermoServerPool.class) {
							if (activeLauncher==launcher) activeLauncher=null;
						}
					}
				}
			} catch (Exception e) {
				if (launcherFuture!=future) throw new CancellationException();
				Logger.logLine("Thermo server: startup attempt "+attempt+" failed: "+e.getClass().getSimpleName()+" - "+e.getMessage());
				if (attempt>=MAX_START_ATTEMPTS) throw e;
				try {
					Thread.sleep(RETRY_SLEEP_MS);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw ie;
				}
			}
		}
		throw new CancellationException();
	}

	public static synchronized void setProcessingThreadLimit(Integer threadLimit) {
		processingThreadLimit=threadLimit==null?null:Math.max(1, threadLimit);
	}

	public static Integer getProcessingThreadLimit() {
		return processingThreadLimit;
	}

	/** Whether the packaged Thermo server resources needed to read .raw files are present on the classpath. */
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public static boolean isThermoReaderAvailable() {
		return GrpcServerLauncher.areThermoResourcesAvailable();
	}

	/** blocking call with a sensible timeout. */
	public static int port() throws IOException, InterruptedException {
		try {
			return port(DEFAULT_START_TIMEOUT);
		} catch (TimeoutException e) {
			throw new IOException("Timed out waiting for Thermo server to start.", e);
		}
	}

	/** Block for readiness with an explicit timeout. */
	public static int port(Duration timeout) throws IOException, InterruptedException, TimeoutException {
		CompletableFuture<Integer> f=startAsync();
		try {
			return f.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
		} catch (ExecutionException ex) {
			Throwable cause=ex.getCause();
			if (cause instanceof IOException) throw (IOException)cause;
			if (cause instanceof InterruptedException) {
				Thread.currentThread().interrupt();
				throw (InterruptedException)cause;
			}
			// Wrap any other startup failure
			throw new IOException("Failed to start Thermo server.", cause);
		}
	}

	/** Non-blocking peek: returns a port if ready, otherwise empty. */
	public static OptionalInt portIfReady() {
		CompletableFuture<GrpcServerLauncher> f=launcherFuture;
		if (f==null||!f.isDone()||f.isCompletedExceptionally()||f.isCancelled()) {
			return OptionalInt.empty();
		}

		GrpcServerLauncher l=f.getNow(null);
		if (l==null) return OptionalInt.empty(); // defensive
		return OptionalInt.of(l.port());
	}

	/** Whether startup has begun but not yet finished. */
	public static boolean isStarting() {
		CompletableFuture<GrpcServerLauncher> f=launcherFuture;
		return f!=null&&!f.isDone();
	}

	/** Whether the server is up and the port is available. */
	public static boolean isReady() {
		return portIfReady().isPresent();
	}

	/** Shut down the server (safe to call any time). */
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public static void shutdown() {
		shutdown(false);
	}

	private static void shutdown(boolean jvmShutdown) {
		CompletableFuture<GrpcServerLauncher> future;
		synchronized (ThermoServerPool.class) {
			if (jvmShutdown) jvmShuttingDown=true;
			future=launcherFuture;
			launcherFuture=null;
			// Keep JVM shutdown synchronized with any explicit shutdown still closing the process.
			if (activeLauncher!=null) activeLauncher.close();
			activeLauncher=null;
		}
		if (future!=null&&!future.cancel(false)) future.thenAccept(GrpcServerLauncher::close);
	}
}
