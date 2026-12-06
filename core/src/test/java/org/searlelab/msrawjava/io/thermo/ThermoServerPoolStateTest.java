package org.searlelab.msrawjava.io.thermo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ThermoServerPoolStateTest {

	@TempDir
	Path tmp;

	@BeforeEach
	void setUp() {
		resetLauncherFuture();
	}

	@AfterEach
	void tearDown() {
		ThermoServerPool.shutdown();
		resetLauncherFuture();
	}

	@Test
	void portIfReadyIsEmptyWhenNotStarted() {
		OptionalInt port=ThermoServerPool.portIfReady();
		assertTrue(port.isEmpty());
		assertFalse(ThermoServerPool.isStarting());
		assertFalse(ThermoServerPool.isReady());
	}

	@Test
	void reportsReadyWhenLauncherFutureCompleted() throws Exception {
		GrpcServerLauncher launcher=allocateLauncher(43123, null, null);
		setLauncherFuture(CompletableFuture.completedFuture(launcher));

		OptionalInt port=ThermoServerPool.portIfReady();
		assertTrue(port.isPresent());
		assertEquals(43123, port.getAsInt());
		assertFalse(ThermoServerPool.isStarting());
		assertTrue(ThermoServerPool.isReady());
	}

	@Test
	void isStartingTrueWhenFuturePending() {
		CompletableFuture<GrpcServerLauncher> future=new CompletableFuture<>();
		setLauncherFuture(future);
		assertTrue(ThermoServerPool.isStarting());
		assertFalse(ThermoServerPool.isReady());
	}

	@Test
	void portReturnsFromPrecompletedFuture() throws Exception {
		GrpcServerLauncher launcher=allocateLauncher(45219, null, null);
		setLauncherFuture(CompletableFuture.completedFuture(launcher));

		int port=ThermoServerPool.port(Duration.ofMillis(50));
		assertEquals(45219, port);
	}

	@Test
	void shutdownClosesLauncherAndDeletesWorkDir() throws Exception {
		Path workDir=tmp.resolve("thermo-work");
		Files.createDirectories(workDir.resolve("nested"));
		Files.writeString(workDir.resolve("nested/file.txt"), "data");

		DummyProcess proc=new DummyProcess();
		GrpcServerLauncher launcher=allocateLauncher(50123, proc, workDir);
		setLauncherFuture(CompletableFuture.completedFuture(launcher));

		ThermoServerPool.shutdown();

		assertTrue(proc.destroyed);
		assertFalse(Files.exists(workDir));
	}

	@Test
	void shutdownStopsTheChildBeforeStartupCompletes() throws Exception {
		Path workDir=Files.createDirectory(tmp.resolve("thermo-startup"));
		DummyProcess proc=new DummyProcess();
		CompletableFuture<GrpcServerLauncher> future=new CompletableFuture<>();
		setLauncherFuture(future);
		Field field=ThermoServerPool.class.getDeclaredField("activeLauncher");
		field.setAccessible(true);
		field.set(null, allocateLauncher(50123, proc, workDir));

		ThermoServerPool.shutdown();

		assertTrue(future.isCancelled());
		assertTrue(proc.destroyed);
		assertFalse(Files.exists(workDir));
		assertFalse(ThermoServerPool.isStarting());
	}

	@Test
	void shutdownDuringPreparationClosesStaleLauncherWithoutStartingOrRetrying() throws Exception {
		GrpcServerLauncher stale=mock(GrpcServerLauncher.class);
		GrpcServerLauncher replacement=mock(GrpcServerLauncher.class);
		AtomicInteger attempts=new AtomicInteger();
		CountDownLatch preparing=new CountDownLatch(1);
		CountDownLatch finishPreparation=new CountDownLatch(1);
		CompletableFuture<Integer> startup=ThermoServerPool.startAsync(limit -> {
			attempts.incrementAndGet();
			preparing.countDown();
			await(finishPreparation);
			return stale;
		});

		CompletableFuture<Integer> next;
		try {
			assertTrue(preparing.await(5, TimeUnit.SECONDS));
			ThermoServerPool.shutdown();
			assertStartupCancelled(startup);
			next=ThermoServerPool.startAsync(limit -> replacement);
		} finally {
			finishPreparation.countDown();
		}

		next.get(5, TimeUnit.SECONDS);
		verify(stale).close();
		verify(stale, never()).start();
		verify(replacement).start();
		assertEquals(1, attempts.get());
	}

	@Test
	void shutdownDuringStartClosesLauncherAndDiscardsLateReadiness() throws Exception {
		GrpcServerLauncher launcher=mock(GrpcServerLauncher.class);
		CountDownLatch starting=new CountDownLatch(1);
		CountDownLatch finishStart=new CountDownLatch(1);
		doAnswer(invocation -> {
			starting.countDown();
			await(finishStart);
			return null;
		}).when(launcher).start();
		CompletableFuture<Integer> startup=ThermoServerPool.startAsync(limit -> launcher);

		try {
			assertTrue(starting.await(5, TimeUnit.SECONDS));
			ThermoServerPool.shutdown();
			verify(launcher).close();
			assertStartupCancelled(startup);
		} finally {
			finishStart.countDown();
		}

		// The next startup runs only after the cancelled task has returned from start().
		ThermoServerPool.startAsync(limit -> mock(GrpcServerLauncher.class)).get(5, TimeUnit.SECONDS);
		assertStartupCancelled(startup);
	}

	@Test
	void firstStartDuringJvmShutdownReturnsFailedFuture() throws Exception {
		assertJvmShutdownRejectsStartup("first-start");
	}

	@Test
	void lateStartAfterRegisteredShutdownHookReturnsFailedFuture() throws Exception {
		assertJvmShutdownRejectsStartup("restart");
	}

	private void assertJvmShutdownRejectsStartup(String mode) throws Exception {
		Path output=tmp.resolve(mode+".log");
		String java=Path.of(System.getProperty("java.home"), "bin", "java").toString();
		Process child=new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ShutdownProbe.class.getName(), mode)
				.redirectErrorStream(true).redirectOutput(output.toFile()).start();
		try {
			assertTrue(child.waitFor(10, TimeUnit.SECONDS), "JVM shutdown probe timed out");
			String log=Files.readString(output);
			assertEquals(0, child.exitValue(), log);
			assertTrue(log.contains("Thermo startup rejected during JVM shutdown"), log);
		} finally {
			if (child.isAlive()) child.destroyForcibly();
		}
	}

	public static class ShutdownProbe {
		public static void main(String[] args) {
			boolean restart=args[0].equals("restart");
			CountDownLatch finishPreparation=new CountDownLatch(1);
			CompletableFuture<Integer> startup=restart?ThermoServerPool.startAsync(limit -> {
				await(finishPreparation);
				throw new IOException("No server prepared for shutdown probe");
			}):null;
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				try {
					if (restart) startup.handle((port, failure) -> null).get(5, TimeUnit.SECONDS);
					CompletableFuture<Integer> lateStart=restart?ThermoServerPool.startAsync(limit -> {
						throw new AssertionError("Attempted to prepare a server during JVM shutdown");
					}):ThermoServerPool.startAsync();
					lateStart.get(5, TimeUnit.SECONDS);
				} catch (ExecutionException e) {
					Throwable cause=e.getCause();
					if (cause instanceof IOException&&cause.getMessage().contains("during JVM shutdown")) {
						System.out.println("Thermo startup rejected during JVM shutdown");
					}
				} catch (Exception e) {
					throw new AssertionError(e);
				} finally {
					finishPreparation.countDown();
				}
			}));
		}
	}

	private static void assertStartupCancelled(CompletableFuture<Integer> startup) {
		ExecutionException e=assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));
		assertTrue(e.getCause() instanceof CancellationException);
	}

	private static void await(CountDownLatch latch) throws IOException {
		try {
			if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for test to release startup");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException(e);
		}
	}

	private static void resetLauncherFuture() {
		try {
			Field field=ThermoServerPool.class.getDeclaredField("launcherFuture");
			field.setAccessible(true);
			field.set(null, null);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to reset launcherFuture", e);
		}
	}

	private static void setLauncherFuture(CompletableFuture<GrpcServerLauncher> future) {
		try {
			Field field=ThermoServerPool.class.getDeclaredField("launcherFuture");
			field.setAccessible(true);
			field.set(null, future);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to set launcherFuture", e);
		}
	}

	private static GrpcServerLauncher allocateLauncher(int port, Process proc, Path workDir) throws Exception {
		return GrpcServerLauncher.forTest(port, proc, workDir);
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field field=target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	static class DummyProcess extends Process {
		boolean destroyed=false;

		@Override
		public void destroy() {
			destroyed=true;
		}

		@Override
		public Process destroyForcibly() {
			destroyed=true;
			return this;
		}

		@Override
		public boolean isAlive() {
			return !destroyed;
		}

		@Override
		public int waitFor() throws InterruptedException {
			TimeUnit.MILLISECONDS.sleep(1);
			return 0;
		}

		@Override
		public int exitValue() {
			if (isAlive()) throw new IllegalThreadStateException("Process still running");
			return 0;
		}

		@Override
		public java.io.OutputStream getOutputStream() {
			return java.io.OutputStream.nullOutputStream();
		}

		@Override
		public java.io.InputStream getInputStream() {
			return java.io.InputStream.nullInputStream();
		}

		@Override
		public java.io.InputStream getErrorStream() {
			return java.io.InputStream.nullInputStream();
		}
	}
}
