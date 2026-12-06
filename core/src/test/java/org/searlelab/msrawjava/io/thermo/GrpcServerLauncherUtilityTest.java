package org.searlelab.msrawjava.io.thermo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GrpcServerLauncherUtilityTest {

	private String originalOsName;
	private String originalOsArch;

	@TempDir
	Path tmp;

	@BeforeEach
	void setUp() {
		originalOsName=System.getProperty("os.name");
		originalOsArch=System.getProperty("os.arch");
	}

	@AfterEach
	void tearDown() {
		System.setProperty("os.name", originalOsName);
		System.setProperty("os.arch", originalOsArch);
	}

	@Test
	void ridResolvesForCommonPlatforms() {
		System.setProperty("os.name", "Windows 11");
		System.setProperty("os.arch", "amd64");
		assertTrue(GrpcServerLauncher.isWin());
		assertFalse(GrpcServerLauncher.isMac());
		assertEquals("win-x64", GrpcServerLauncher.rid());

		System.setProperty("os.name", "Mac OS X");
		System.setProperty("os.arch", "aarch64");
		assertTrue(GrpcServerLauncher.isMac());
		assertTrue(GrpcServerLauncher.isArm64());
		assertEquals("osx-x64", GrpcServerLauncher.rid());

		System.setProperty("os.name", "Linux");
		System.setProperty("os.arch", "x86_64");
		assertFalse(GrpcServerLauncher.isWin());
		assertFalse(GrpcServerLauncher.isMac());
		assertFalse(GrpcServerLauncher.isArm64());
		assertEquals("linux-x64", GrpcServerLauncher.rid());
	}

	@Test
	void closeHandlesNullsAndDeletesWorkDir() throws Exception {
		Path workDir=tmp.resolve("launcher-work");
		Files.createDirectories(workDir);
		Files.writeString(workDir.resolve("file.txt"), "data");

		GrpcServerLauncher launcher=allocateLauncher(0, null, workDir);
		launcher.close();

		assertFalse(Files.exists(workDir));
	}

	@Test
	void closedLauncherCannotStartAProcess() throws Exception {
		GrpcServerLauncher launcher=allocateLauncher(0, null, null);
		launcher.close();

		assertThrows(IOException.class, launcher::start);
	}

	@Test
	void closeForciblyStopsTheChildIfGracefulShutdownTimesOut() throws Exception {
		Process proc=mock(Process.class);
		when(proc.isAlive()).thenReturn(true);
		when(proc.waitFor(TimeUnit.SECONDS.toNanos(1), TimeUnit.NANOSECONDS)).thenReturn(false, true);
		GrpcServerLauncher launcher=allocateLauncher(0, proc, null);

		launcher.close();
		launcher.close();

		verify(proc).destroy();
		verify(proc).destroyForcibly();
		verify(proc, times(2)).waitFor(TimeUnit.SECONDS.toNanos(1), TimeUnit.NANOSECONDS);
	}

	@Test
	void closeWaitsBeforeDeletingWorkDirWhenCallerIsAlreadyInterrupted() throws Exception {
		Path workDir=Files.createDirectory(tmp.resolve("interrupted-launcher"));
		Process proc=mock(Process.class);
		when(proc.isAlive()).thenReturn(true);
		when(proc.waitFor(anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
			if (Thread.interrupted()) throw new InterruptedException();
			assertTrue(Files.exists(workDir));
			return true;
		});
		GrpcServerLauncher launcher=allocateLauncher(0, proc, workDir);

		try {
			Thread.currentThread().interrupt();
			launcher.close();
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}

		assertFalse(Files.exists(workDir));
		verify(proc, never()).destroyForcibly();
	}

	@Test
	void closeResumesWaitingIfInterruptedDuringShutdown() throws Exception {
		Process proc=mock(Process.class);
		when(proc.isAlive()).thenReturn(true);
		when(proc.waitFor(anyLong(), any(TimeUnit.class))).thenThrow(new InterruptedException()).thenReturn(true);
		GrpcServerLauncher launcher=allocateLauncher(0, proc, null);

		try {
			launcher.close();
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}

		verify(proc, times(2)).waitFor(anyLong(), eq(TimeUnit.NANOSECONDS));
		verify(proc, never()).destroyForcibly();
	}

	private static GrpcServerLauncher allocateLauncher(int port, Process proc, Path workDir) throws Exception {
		return GrpcServerLauncher.forTest(port, proc, workDir);
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field field=target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}
}
