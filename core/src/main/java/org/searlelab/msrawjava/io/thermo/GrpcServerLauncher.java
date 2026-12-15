package org.searlelab.msrawjava.io.thermo;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.searlelab.msrawjava.io.utils.ResourceTreeExtractor;
import org.searlelab.msrawjava.logging.Logger;

/**
 * GrpcServerLauncher prepares and supervises the self-contained Thermo gRPC server used by the Java client: it extracts
 * the published server bundle from resources into a temporary work directory, selects a free TCP port, starts the child
 * process, blocks until the port is reachable, exposes the chosen port to callers, and on close tears down the process
 * and deletes the extracted files. Preparation and startup are separate so the pool can own the launcher before
 * the process is started.
 */
final class GrpcServerLauncher implements AutoCloseable {
	private static final String OS_LINUX="linux";
	private static final String OS_OSX="osx";
	private static final String OS_WIN="win";
	static final String ENV_PROCESSING_THREADS="MSRAW_THERMO_THREADS";
	private static final String COMMON_RAWFILEREADER_RESOURCE="/msraw/thermo/bin/common/ThermoFisher.CommonCore.RawFileReader.dll";
	private final int port;
	private final ProcessBuilder builder;
	private final Path workDir; // temp dir holding extracted publish tree
	private volatile Process proc;
	private boolean closed;

	static int pickFreePort() throws IOException {
		try (ServerSocket ss=new ServerSocket(0)) {
			ss.setReuseAddress(true);
			return ss.getLocalPort();
		}
	}

	static boolean isMac() {
		return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac");
	}

	static boolean isWin() {
		return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains(OS_WIN);
	}

	static boolean isArm64() {
		String a=System.getProperty("os.arch").toLowerCase(Locale.ROOT);
		return a.contains("aarch64")||a.contains("arm64");
	}

	static String rid() {
		String osPart=getOS();
		//String archPart = isArm64() ? "arm64" : "x64";

		if (osPart.equals(OS_WIN)) return "win-x64";

		// Force x64 server (Rosetta) on Apple Silicon until Thermo makes a compatible library
		//if (osPart.equals("osx")) return "osx-" + archPart;
		if (osPart.equals(OS_OSX)) return "osx-x64";

		return "linux-x64";
	}

	private static String getOS() {
		String os=System.getProperty("os.name").toLowerCase(Locale.ROOT);
		return os.contains(OS_WIN)?OS_WIN:(os.contains("mac")||os.contains("darwin"))?OS_OSX:OS_LINUX;
	}

	GrpcServerLauncher(int port, Integer processingThreads) throws IOException {
		this.port=port;
		this.workDir=Files.createTempDirectory("msraw-thermo-");
		boolean prepared=false;
		try {
			this.builder=prepare(processingThreads);
			prepared=true;
		} finally {
			if (!prepared) deleteWorkDir();
		}
	}

	private ProcessBuilder prepare(Integer processingThreads) throws IOException {
		// 1) Extract entire published folder from resources into a fresh temp dir
		String rid=rid();

		// Extract everything including runtimes/
		// 1.1) extract common managed DLLs
		Logger.logLine("Thermo server: extracting common runtime files...");
		long t0=System.nanoTime();
		ResourceTreeExtractor.extractDirectory(GrpcServerLauncher.class, "/msraw/thermo/bin/common", workDir);
		Logger.logLine(String.format(Locale.ROOT, "Thermo server: common files extracted in %.2f s", (System.nanoTime()-t0)/1_000_000_000.0));

		// 1.2) extract RID-specific payload (apphost, runtimes/, deps/runtimeconfig, etc.)
		Logger.logLine("Thermo server: extracting "+rid+" runtime files...");
		long t1=System.nanoTime();
		ResourceTreeExtractor.extractDirectory(GrpcServerLauncher.class, "/msraw/thermo/bin/"+rid, workDir);
		Logger.logLine(String.format(Locale.ROOT, "Thermo server: "+rid+" files extracted in %.2f s", (System.nanoTime()-t1)/1_000_000_000.0));

		// 2) Build command
		String exeName=isWin()?"MSRaw.Thermo.Server.exe":"MSRaw.Thermo.Server";
		Path exe=workDir.resolve(exeName);
		if (!Files.isRegularFile(exe)) throw new FileNotFoundException("Server exe not found: "+exe);

		List<String> cmd=new ArrayList<>();
		if (isMac()&&isArm64()) cmd.addAll(Arrays.asList("arch", "-x86_64")); // Rosetta
		cmd.add(exe.toAbsolutePath().toString());

		ProcessBuilder pb=new ProcessBuilder(cmd);
		pb.environment().put("MSRAW_THERMO_URL", "http://127.0.0.1:"+port);
		String threadLimit=threadLimitEnvironmentValue(processingThreads);
		if (threadLimit!=null) pb.environment().put(ENV_PROCESSING_THREADS, threadLimit);
		pb.directory(workDir.toFile()); // critical: loader probes base dir for ThermoFisher.*.dll + runtimes/
		boolean suppressChildLogs=Logger.getConsoleStatus()!=null&&Logger.getConsoleStatus().isEnabled();
		if (suppressChildLogs) {
			pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
			pb.redirectError(ProcessBuilder.Redirect.DISCARD);
		} else {
			pb.redirectOutput(ProcessBuilder.Redirect.PIPE);
			pb.redirectError(ProcessBuilder.Redirect.PIPE);
		}
		return pb;
	}

	void start() throws IOException {
		Logger.logLine("Thermo server: starting process...");
		long t2=System.nanoTime();
		Process proc=startProcess();
		if (builder.redirectOutput()==ProcessBuilder.Redirect.PIPE) {
			startStreamPump("thermo-server-stdout", proc.getInputStream(), System.out);
			startStreamPump("thermo-server-stderr", proc.getErrorStream(), System.err);
		}
		Logger.logLine(String.format(Locale.ROOT, "Thermo server: process started (pid %d) in %.2f s", proc.pid(), (System.nanoTime()-t2)/1_000_000_000.0));

		// 3) Wait for port readiness
		Logger.logLine("Thermo server: waiting for gRPC port "+port+" to accept connections...");
		long start=System.nanoTime();
		final long timeoutNs=60_000_000_000L;
		while (true) {
			try (Socket s=new Socket()) {
				s.connect(new InetSocketAddress("127.0.0.1", port), 250);
				break;
			} catch (IOException e) {
				if (!proc.isAlive()) {
					throw new IOException("Thermo server exited early with code "+proc.exitValue(), e);
				}
				if (System.nanoTime()-start>timeoutNs) {
					throw new IOException("Thermo server did not open port "+port+" within 60s", e);
				}
				try {
					Thread.sleep(150);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted while waiting for server", ie);
				}
			}
		}
		Logger.logLine(String.format(Locale.ROOT, "Thermo server: port "+port+" ready in %.2f s", (System.nanoTime()-start)/1_000_000_000.0));
	}

	private synchronized Process startProcess() throws IOException {
		if (closed) throw new IOException("Thermo server startup cancelled");
		proc=builder.start();
		return proc;
	}

	static String threadLimitEnvironmentValue(Integer processingThreads) {
		return processingThreads==null?null:Integer.toString(Math.max(1, processingThreads));
	}

	static boolean areThermoResourcesAvailable() {
		return GrpcServerLauncher.class.getResource(COMMON_RAWFILEREADER_RESOURCE)!=null
				&&GrpcServerLauncher.class.getResource("/msraw/thermo/bin/"+rid()+"/"+serverExecutableName())!=null;
	}

	private static String serverExecutableName() {
		return isWin()?"MSRaw.Thermo.Server.exe":"MSRaw.Thermo.Server";
	}

	private static Thread startStreamPump(String name, InputStream input, PrintStream output) {
		Thread t=new Thread(() -> {
			byte[] buffer=new byte[4096];
			try (InputStream in=input) {
				int n;
				while ((n=in.read(buffer))!=-1) {
					output.write(buffer, 0, n);
					output.flush();
				}
			} catch (IOException ignored) {
				Logger.errorException(ignored);
			}
		}, name);
		t.setDaemon(true);
		t.start();
		return t;
	}

	// Test-only constructor helper to avoid spinning up native processes.
	static GrpcServerLauncher forTest(int port, Process proc, Path workDir) {
		return new GrpcServerLauncher(port, proc, workDir);
	}

	private GrpcServerLauncher(int port, Process proc, Path workDir) {
		this.port=port;
		this.proc=proc;
		this.workDir=workDir;
		this.builder=null;
	}

	int port() {
		return port;
	}

	OptionalInt exitCodeIfExited() {
		Process process=proc;
		return process==null||process.isAlive()?OptionalInt.empty():OptionalInt.of(process.exitValue());
	}

	@Override
	public synchronized void close() {
		if (closed) return;
		closed=true;
		boolean interruptedAtEntry=Thread.interrupted();
		try {
			if (proc!=null&&proc.isAlive()) {
				proc.destroy();
				if (!waitForExit()) {
					proc.destroyForcibly();
					waitForExit();
				}
			}
		} catch (Exception ignored) {
			Logger.errorException(ignored);
		} finally {
			try {
				deleteWorkDir();
			} finally {
				if (interruptedAtEntry) Thread.currentThread().interrupt();
			}
		}
	}

	private boolean waitForExit() {
		long remaining=TimeUnit.SECONDS.toNanos(1);
		long deadline=System.nanoTime()+remaining;
		boolean interrupted=Thread.interrupted();
		try {
			while (remaining>0) {
				try {
					return proc.waitFor(remaining, TimeUnit.NANOSECONDS);
				} catch (InterruptedException e) {
					interrupted=true;
					remaining=deadline-System.nanoTime();
				}
			}
			return !proc.isAlive();
		} finally {
			if (interrupted) Thread.currentThread().interrupt();
		}
	}

	private void deleteWorkDir() {
		// Clean up temp directory tree
		if (workDir!=null) {
			try (Stream<Path> walk=Files.walk(workDir)) {
				walk.sorted(Comparator.reverseOrder()).forEach(p -> {
					try {
						Files.deleteIfExists(p);
					} catch (Exception ignored) {
						Logger.errorException(ignored);
					}
				});
			} catch (Exception ignored) {
				Logger.errorException(ignored);
			}
		}
	}
}
