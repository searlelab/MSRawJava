package org.searlelab.msrawjava.io.tims;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.searlelab.msrawjava.logging.Logger;

/** Owns the two staged members shared by overlapping readers of an archive. */
final class TimsZipStaging {
	static final String TDF="analysis.tdf";
	static final String BINARY="analysis.tdf_bin";
	private static final String STAGING_PROPERTY="msrawjava.tims.stagingDir";
	private static final Map<ArchiveKey, TimsZipStaging> ACTIVE=new HashMap<>();
	private static final Map<Path, Future<CleanupProcess>> CLEANUP_PROCESSES=new HashMap<>();
	private static final ExecutorService WORKERS=Executors.newCachedThreadPool(task -> {
		Thread thread=new Thread(task, "MSRawJava-tims-zip");
		thread.setDaemon(true);
		return thread;
	});

	private final ArchiveKey key;
	private final Future<Path> metadata;
	private Future<Path> binary;
	private int leases=1;
	private volatile boolean stopping;
	// Metadata task publishes these fields before completing.
	private Path directory;
	private ZipFile zip;
	private ZipEntry binaryEntry;

	private TimsZipStaging(ArchiveKey key) {
		this.key=key;
		metadata=WORKERS.submit(this::stageMetadata);
	}

	static TimsZipStaging acquire(Path source, Path override) throws IOException {
		Path archive=source.toRealPath();
		BasicFileAttributes attrs=Files.readAttributes(archive, BasicFileAttributes.class);
		if (!attrs.isRegularFile()) throw new IOException("Expected a regular timsTOF archive file: "+source);
		String configured=System.getProperty(STAGING_PROPERTY);
		Path base=override!=null?override:Path.of(configured!=null&&!configured.isBlank()?configured:System.getProperty("java.io.tmpdir"));
		try {
			base=Files.createDirectories(base).toRealPath();
		} catch (IOException failure) {
			throw new IOException("Cannot use timsTOF staging directory "+base+" for "+source, failure);
		}
		ArchiveKey key=new ArchiveKey(archive, base, attrs);
		synchronized (ACTIVE) {
			TimsZipStaging existing=ACTIVE.get(key);
			if (existing!=null) {
				existing.leases++;
				return existing;
			}
			TimsZipStaging created=new TimsZipStaging(key);
			ACTIVE.put(key, created);
			return created;
		}
	}

	Path metadata() throws IOException {
		return await(metadata);
	}

	Path prepareNativeDirectory() throws IOException {
		metadata();
		Future<Path> pending;
		synchronized (this) {
			if (stopping) throw new IOException("timsTOF archive is closing: "+key.archive);
			if (binary==null) binary=WORKERS.submit(() -> copy(binaryEntry, BINARY));
			pending=binary;
		}
		return await(pending).getParent();
	}

	void cancelPendingIfUnshared() {
		synchronized (ACTIVE) {
			if (leases!=1) return;
			synchronized (this) {
				if (metadata.isDone()&&(binary==null||binary.isDone())) return;
				stopping=true;
				ACTIVE.remove(key, this);
			}
		}
	}

	void release() {
		synchronized (ACTIVE) {
			if (--leases!=0) return;
			stopping=true;
			ACTIVE.remove(key, this);
		}
		waitUntilFinished(metadata);
		Future<Path> pending;
		synchronized (this) {
			pending=binary;
		}
		if (pending!=null) waitUntilFinished(pending);
		try {
			if (zip!=null) zip.close();
		} catch (IOException failure) {
			Logger.errorException(failure);
		}
		try {
			TimsStagingCleanup.deleteTree(directory);
		} catch (IOException failure) {
			Logger.errorException(failure);
		}
	}

	private Path stageMetadata() throws IOException {
		try {
			zip=new ZipFile(key.archive.toFile());
			BasicFileAttributes attrs=Files.readAttributes(key.archive, BasicFileAttributes.class);
			if (!key.equals(new ArchiveKey(key.archive, key.base, attrs))) throw new IOException("Archive changed while being opened");
			Map<String, Map<String, ZipEntry>> datasets=new HashMap<>();
			var entries=zip.entries();
			while (entries.hasMoreElements()) {
				checkActive();
				ZipEntry entry=entries.nextElement();
				if (entry.isDirectory()) continue;
				String name=entry.getName();
				int delimiter=name.indexOf('/');
				String folder=delimiter<0?"":name.substring(0, delimiter);
				if (delimiter>=0&&!folder.toLowerCase(Locale.ROOT).endsWith(".d")) continue;
				String member=name.substring(delimiter+1).toLowerCase(Locale.ROOT);
				if (member.equals(TDF)||member.equals(BINARY)||member.equals("analysis.tsf")
						||member.equals(TDF+"-wal")||member.equals(TDF+"-journal")) {
					Map<String, ZipEntry> files=datasets.computeIfAbsent(folder, ignored -> new HashMap<>());
					if (files.putIfAbsent(member, entry)!=null) throw new IOException("Duplicate ZIP member "+name);
				}
			}
			if (datasets.size()>1) throw new IOException("Archive contains multiple timsTOF dataset locations");
			Map<String, ZipEntry> files=datasets.isEmpty()?Map.of():datasets.values().iterator().next();
			ZipEntry tdf=files.get(TDF);
			if (tdf==null&&files.containsKey("analysis.tsf")) throw new BrukerTIMSFile.UnsupportedTsfException(key.archive);
			binaryEntry=files.get(BINARY);
			if (tdf==null||binaryEntry==null) throw new IOException("Archive must contain analysis.tdf and analysis.tdf_bin in the same dataset folder");
			for (String sidecar : new String[] {TDF+"-wal", TDF+"-journal"}) {
				ZipEntry entry=files.get(sidecar);
				if (entry!=null&&entry.getSize()!=0) throw new IOException("Archive contains a SQLite journal ("+entry.getName()+"). Close or checkpoint the dataset before archiving.");
			}
			checkActive();
			Path root=cleanupRoot(key.base);
			checkActive();
			directory=Files.createTempDirectory(root, "run-");
			return copy(tdf, TDF);
		} catch (BrukerTIMSFile.UnsupportedTsfException failure) {
			throw failure;
		} catch (IOException failure) {
			throw new IOException("Cannot open timsTOF archive "+key.archive+": "+failure.getMessage(), failure);
		}
	}

	private Path copy(ZipEntry entry, String name) throws IOException {
		long expected=entry.getSize();
		if (expected<0||entry.getCrc()<0) throw new IOException("Missing ZIP size or CRC for "+entry.getName()+" in "+key.archive);
		long available=Files.getFileStore(directory).getUsableSpace();
		requireSpace(directory, expected, available);
		Path partial=directory.resolve(name+".partial");
		try {
			CRC32 crc=new CRC32();
			long bytes=0;
			byte[] buffer=new byte[128*1024];
			try (InputStream input=zip.getInputStream(entry); OutputStream output=Files.newOutputStream(partial)) {
				for (int count; (count=input.read(buffer))!=-1;) {
					checkActive();
					bytes+=count;
					if (bytes>expected) throw new IOException("ZIP member exceeded its declared size");
					crc.update(buffer, 0, count);
					output.write(buffer, 0, count);
				}
			}
			if (bytes!=expected||crc.getValue()!=entry.getCrc()) throw new IOException("ZIP member size or CRC mismatch");
			checkActive();
			Path target=directory.resolve(name);
			try {
				return Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException unsupported) {
				// The staged path is only published to readers after this future completes.
				return Files.move(partial, target);
			}
		} catch (IOException failure) {
			try {
				Files.deleteIfExists(partial);
			} catch (IOException cleanupFailure) {
				failure.addSuppressed(cleanupFailure);
			}
			throw new IOException("Cannot stage "+entry.getName()+" from "+key.archive+" in "+directory+": "+failure.getMessage(), failure);
		}
	}

	static void requireSpace(Path directory, long expected, long available) throws IOException {
		if (expected>available) {
			throw new IOException("Insufficient space in timsTOF staging directory "+directory+": need "+expected+" bytes, have "+available+" bytes available");
		}
	}

	private void checkActive() throws InterruptedIOException {
		if (stopping) throw new InterruptedIOException("timsTOF archive staging canceled");
	}

	private static Path cleanupRoot(Path base) throws IOException {
		Future<CleanupProcess> pending;
		synchronized (CLEANUP_PROCESSES) {
			pending=CLEANUP_PROCESSES.computeIfAbsent(base, path -> WORKERS.submit(() -> startCleanupProcess(path)));
		}
		try {
			CleanupProcess cleanup=await(pending);
			if (!cleanup.process.isAlive()) throw new IOException("timsTOF staging cleanup process exited");
			return cleanup.root;
		} catch (IOException failure) {
			if (pending.isDone()) {
				synchronized (CLEANUP_PROCESSES) {
					CLEANUP_PROCESSES.remove(base, pending);
				}
			}
			throw failure;
		}
	}

	private static CleanupProcess startCleanupProcess(Path base) throws IOException {
		Path classpath;
		try {
			classpath=Path.of(TimsStagingCleanup.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		} catch (URISyntaxException|RuntimeException failure) {
			throw new IOException("Cannot locate the timsTOF staging cleanup classpath", failure);
		}
		String launcher=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
		Path java=Path.of(System.getProperty("java.home"), "bin", launcher);
		Process process=new ProcessBuilder(java.toString(), "-Xmx32m", "-cp", classpath.toString(),
				TimsStagingCleanup.class.getName(), base.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
		Future<Path> ready=WORKERS.submit(() -> {
			try (DataInputStream input=new DataInputStream(process.getInputStream())) {
				return Path.of(input.readUTF());
			}
		});
		try {
			return new CleanupProcess(process, ready.get(15, TimeUnit.SECONDS));
		} catch (InterruptedException|ExecutionException|TimeoutException failure) {
			try {
				process.getOutputStream().close();
			} catch (IOException pipeFailure) {
				failure.addSuppressed(pipeFailure);
			}
			if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
			throw new IOException("timsTOF staging cleanup process did not start for "+base, failure);
		}
	}

	private static <T> T await(Future<T> pending) throws IOException {
		try {
			return pending.get();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			InterruptedIOException failure=new InterruptedIOException("Interrupted while waiting for timsTOF archive staging");
			failure.initCause(interrupted);
			throw failure;
		} catch (ExecutionException failure) {
			if (failure.getCause() instanceof IOException) throw (IOException) failure.getCause();
			throw new IOException("timsTOF archive staging failed", failure.getCause());
		}
	}

	private static void waitUntilFinished(Future<?> pending) {
		boolean interrupted=false;
		try {
			while (true) {
				try {
					pending.get();
					return;
				} catch (InterruptedException failure) {
					interrupted=true;
				} catch (ExecutionException failure) {
					return;
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt();
		}
	}

	private static final class CleanupProcess {
		final Process process;
		final Path root;

		CleanupProcess(Process process, Path root) {
			this.process=process;
			this.root=root;
		}
	}

	private static final class ArchiveKey {
		final Path archive;
		final Path base;
		final Object fileKey;
		final long size;
		final FileTime modified;
		final FileTime created;

		ArchiveKey(Path archive, Path base, BasicFileAttributes attrs) {
			this.archive=archive;
			this.base=base;
			fileKey=attrs.fileKey();
			size=attrs.size();
			modified=attrs.lastModifiedTime();
			created=attrs.creationTime();
		}

		@Override
		public boolean equals(Object other) {
			if (!(other instanceof ArchiveKey)) return false;
			ArchiveKey key=(ArchiveKey)other;
			return archive.equals(key.archive)&&base.equals(key.base)&&Objects.equals(fileKey, key.fileKey)&&size==key.size
					&&modified.equals(key.modified)&&created.equals(key.created);
		}

		@Override
		public int hashCode() {
			return Objects.hash(archive, base, fileKey, size, modified, created);
		}
	}
}
