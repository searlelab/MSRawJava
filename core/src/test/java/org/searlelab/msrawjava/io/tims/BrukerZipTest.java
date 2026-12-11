package org.searlelab.msrawjava.io.tims;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.searlelab.msrawjava.io.ConversionOptions;
import org.searlelab.msrawjava.io.ConversionRequest;
import org.searlelab.msrawjava.io.ConversionStatus;
import org.searlelab.msrawjava.io.OutputType;
import org.searlelab.msrawjava.io.RawFileConversion;
import org.searlelab.msrawjava.io.VendorFile;
import org.searlelab.msrawjava.io.VendorFileFinder;
import org.searlelab.msrawjava.logging.LoggingProgressIndicator;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.ScanSummary;
import org.sqlite.Function;

import com.google.common.io.BaseEncoding;

class BrukerZipTest {
	private static final Path TINY=Path.of("src/test/resources/rawdata/230711_idleflow_400-1000mz_25mz_diaPasef_10sec.d").toAbsolutePath();
	private static final Path DDA=Path.of("src/test/resources/rawdata/dda_test.d").toAbsolutePath();

	@TempDir Path temp;

	@Test
	void discoveryAndSpectraMatchForFlatAndWrappedInputs() throws Exception {
		Path staging=temp.resolve("stage");
		for (String prefix : List.of("", "dataset.d/")) {
			Path archive=zip(temp.resolve("sample.D.ZIP"), TINY, prefix);
			assertEquals(VendorFile.BRUKER, VendorFile.fromPath(archive).orElseThrow());
			assertEquals(List.of(archive), VendorFileFinder.findAndAddRawAndD(archive).getBrukerDirs());
			assertEquals(List.of(archive), VendorFileFinder.findAndAddRawAndD(temp).getBrukerDirs());
			try (BrukerTIMSFile zipped=new BrukerTIMSFile(); BrukerTIMSFile direct=new BrukerTIMSFile()) {
				zipped.openFile(archive, staging);
				direct.openFile(TINY);
				assertEquals(archive.toFile(), zipped.getFile());
				assertEquals("sample.D.ZIP", zipped.getOriginalFileName());
				assertNull(zipped.getReader());
				assertNotNull(direct.getReader());
				List<ScanSummary> summaries=zipped.getScanSummaries(0, Float.MAX_VALUE);
				List<ScanSummary> expected=direct.getScanSummaries(0, Float.MAX_VALUE);
				assertEquals(expected.size(), summaries.size());
				for (int i=0; i<expected.size(); i++) {
					ScanSummary a=expected.get(i);
					ScanSummary b=summaries.get(i);
					assertEquals(a.getSpectrumName(), b.getSpectrumName());
					assertEquals(a.getSpectrumIndex(), b.getSpectrumIndex());
					assertEquals(a.getScanStartTime(), b.getScanStartTime());
					assertEquals(a.getIsolationWindowLower(), b.getIsolationWindowLower());
					assertEquals(a.getIsolationWindowUpper(), b.getIsolationWindowUpper());
					assertEquals(a.getTic(), b.getTic());
				}
				assertEquals(List.of("analysis.tdf"), stagedFiles(staging));
				for (boolean precursor : List.of(true, false)) {
					ScanSummary summary=summaries.stream().filter(scan -> scan.isPrecursor()==precursor).findFirst().orElseThrow();
					AcquiredSpectrum a=direct.getSpectrum(summary);
					AcquiredSpectrum b=zipped.getSpectrum(summary);
					assertArrayEquals(a.getMassArray(), b.getMassArray());
					assertArrayEquals(a.getIntensityArray(), b.getIntensityArray());
					assertArrayEquals(a.getIonMobilityArray().orElseThrow(), b.getIonMobilityArray().orElseThrow());
				}
				assertEquals(List.of("analysis.tdf", "analysis.tdf_bin"), stagedFiles(staging));
			}
			assertTrue(stagedFiles(staging).isEmpty());
		}
	}

	@Test
	void simultaneousReadersShareBothStagesAndLastCloseDeletesThem() throws Exception {
		Path staging=temp.resolve("stage");
		Path archive=zip(temp.resolve("shared.d.zip"), TINY, "");
		var executor=Executors.newFixedThreadPool(2);
		CountDownLatch start=new CountDownLatch(1);
		try (BrukerTIMSFile summary=new BrukerTIMSFile(); BrukerTIMSFile preview=new BrukerTIMSFile()) {
			var first=executor.submit(() -> {
				start.await();
				summary.openFile(archive, staging);
				return summary.getScanSummaries(0, Float.MAX_VALUE).get(0);
			});
			var second=executor.submit(() -> {
				start.await();
				preview.openFile(archive, staging);
				return preview.getScanSummaries(0, Float.MAX_VALUE).get(0);
			});
			start.countDown();
			ScanSummary scan=first.get(10, TimeUnit.SECONDS);
			second.get(10, TimeUnit.SECONDS);
			assertEquals(List.of("analysis.tdf"), stagedFiles(staging));
			CountDownLatch spectrumStart=new CountDownLatch(1);
			var firstRead=executor.submit(() -> { spectrumStart.await(); return summary.getSpectrum(scan); });
			var secondRead=executor.submit(() -> { spectrumStart.await(); return preview.getSpectrum(scan); });
			spectrumStart.countDown();
			assertArrayEquals(firstRead.get(10, TimeUnit.SECONDS).getIntensityArray(), secondRead.get(10, TimeUnit.SECONDS).getIntensityArray());
			assertEquals(List.of("analysis.tdf", "analysis.tdf_bin"), stagedFiles(staging));
			summary.close();
			assertEquals(List.of("analysis.tdf", "analysis.tdf_bin"), stagedFiles(staging));
			assertNotNull(preview.getSpectrum(scan));
		} finally {
			executor.shutdownNow();
		}
		assertTrue(stagedFiles(staging).isEmpty());
	}

	@Test
	void interruptedWaiterDoesNotCancelStagingForAnotherLease() throws Exception {
		Path archive=zip(temp.resolve("waiting.d.zip"), DDA, "");
		Path staging=temp.resolve("stage");
		var field=TimsZipStaging.class.getDeclaredField("CLEANUP_PROCESSES");
		field.setAccessible(true);
		TimsZipStaging remaining;
		// Hold the startup monitor so the shared result is still pending when the first waiter is interrupted.
		synchronized (field.get(null)) {
			TimsZipStaging interrupted=TimsZipStaging.acquire(archive, staging);
			remaining=TimsZipStaging.acquire(archive, staging);
			Thread.currentThread().interrupt();
			try {
				assertThrows(java.io.InterruptedIOException.class, interrupted::metadata);
			} finally {
				Thread.interrupted();
				interrupted.release();
			}
		}
		try {
			assertTrue(Files.isRegularFile(remaining.metadata()));
			assertEquals(List.of("analysis.tdf"), stagedFiles(staging));
		} finally {
			remaining.release();
		}
		assertTrue(stagedFiles(staging).isEmpty());
	}

	@Test
	void closeWaitsForAnActiveTicQueryBeforeDeletingTheDatabase() throws Exception {
		Path staging=temp.resolve("stage");
		Path archive=zip(temp.resolve("active-tic.d.zip"), TINY, "");
		var executor=Executors.newFixedThreadPool(2);
		CountDownLatch queryEntered=new CountDownLatch(1);
		CountDownLatch finishQuery=new CountDownLatch(1);
		try (BrukerTIMSFile reader=new BrukerTIMSFile()) {
			reader.openFile(archive, staging);
			float expected=reader.getTIC();
			var field=BrukerTIMSFile.class.getDeclaredField("lifecycle");
			field.setAccessible(true);
			ReentrantReadWriteLock lifecycle=(ReentrantReadWriteLock)field.get(reader);
			AtomicInteger heldReadLocks=new AtomicInteger();
			// Shadow Frames only in this connection so the real TIC query pauses before it returns.
			Function.create(reader.connection(), "pause_tic", new Function() {
				@Override
				protected void xFunc() throws SQLException {
					heldReadLocks.set(lifecycle.getReadHoldCount());
					queryEntered.countDown();
					try {
						if (!finishQuery.await(10, TimeUnit.SECONDS)) throw new SQLException("Test did not release the TIC query");
					} catch (InterruptedException failure) {
						Thread.currentThread().interrupt();
						throw new SQLException(failure);
					}
					result(value_double(0));
				}
			});
			try (var statement=reader.connection().createStatement()) {
				statement.execute("CREATE TEMP VIEW Frames AS SELECT MsMsType, pause_tic(SummedIntensities) AS SummedIntensities FROM main.Frames");
			}

			var query=executor.submit(reader::getTIC);
			try {
				assertTrue(queryEntered.await(5, TimeUnit.SECONDS));
				assertTrue(heldReadLocks.get()>0);
				AtomicReference<Thread> closingThread=new AtomicReference<>();
				var close=executor.submit(() -> {
					closingThread.set(Thread.currentThread());
					reader.close();
				});
				await(() -> closingThread.get()!=null&&lifecycle.hasQueuedThread(closingThread.get()));
				assertEquals(List.of("analysis.tdf"), stagedFiles(staging));
				finishQuery.countDown();
				assertEquals(expected, query.get(5, TimeUnit.SECONDS));
				close.get(5, TimeUnit.SECONDS);
				assertTrue(stagedFiles(staging).isEmpty());
				assertThrows(IOException.class, reader::getTIC);
			} finally {
				finishQuery.countDown();
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	void closeWaitsForAnActiveNativeCallBeforeDeletingTheBinary() throws Exception {
		Path staging=temp.resolve("stage");
		Path archive=zip(temp.resolve("active.d.zip"), DDA, "");
		var executor=Executors.newFixedThreadPool(2);
		CountDownLatch inNativeCall=new CountDownLatch(1);
		CountDownLatch finishNativeCall=new CountDownLatch(1);
		try (BrukerTIMSFile reader=new BrukerTIMSFile()) {
			reader.openFile(archive, staging);
			reader.getSpectrum(reader.getScanSummaries(0, Float.MAX_VALUE).get(0));
			TimsReader nativeReader=reader.getReader();
			var guard=TimsReader.class.getDeclaredMethod("readNative", Supplier.class);
			guard.setAccessible(true);
			var nativeCall=executor.submit(() -> guard.invoke(nativeReader, (Supplier<Object>)() -> {
				inNativeCall.countDown();
				try {
					if (!finishNativeCall.await(10, TimeUnit.SECONDS)) throw new AssertionError("Test did not release the native call");
				} catch (InterruptedException failure) {
					throw new AssertionError(failure);
				}
				return TimsNative.readRawFrame(nativeReader.getDatasetHandle(), 0);
			}));
			try {
				assertTrue(inNativeCall.await(5, TimeUnit.SECONDS));
				CountDownLatch closing=new CountDownLatch(1);
				var close=executor.submit(() -> { closing.countDown(); reader.close(); });
				assertTrue(closing.await(5, TimeUnit.SECONDS));
				assertThrows(TimeoutException.class, () -> close.get(100, TimeUnit.MILLISECONDS));
				assertEquals(List.of("analysis.tdf", "analysis.tdf_bin"), stagedFiles(staging));
				finishNativeCall.countDown();
				assertNotNull(nativeCall.get(5, TimeUnit.SECONDS));
				close.get(5, TimeUnit.SECONDS);
				assertTrue(stagedFiles(staging).isEmpty());
			} finally {
				finishNativeCall.countDown();
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	void malformedInputsAreDiagnosedAndCorruptBinaryFailsLazily() throws Exception {
		Path archive=temp.resolve("bad.d.zip");
		Path staging=temp.resolve("stage");
		try (BrukerTIMSFile reader=new BrukerTIMSFile()) {
			for (List<String> names : List.of(List.of("analysis.tdf"), List.of("one.d/analysis.tdf", "two.d/analysis.tdf_bin"),
					List.of("analysis.tdf", "analysis.tdf_bin", "analysis.tdf-wal"))) {
				try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(archive))) {
					for (String name : names) write(out, name, new byte[] {1});
				}
				assertTrue(assertThrows(IOException.class, () -> reader.openFile(archive, staging)).getMessage().contains(archive.toString()));
				assertTrue(stagedFiles(staging).isEmpty());
			}
			try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(archive))) {
				write(out, "analysis.tsf", new byte[] {1});
			}
			assertThrows(BrukerTIMSFile.UnsupportedTsfException.class, () -> reader.openFile(archive, staging));
			try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(archive))) {
				write(out, "analysis.tdf", Files.readAllBytes(DDA.resolve("analysis.tdf")));
				ZipEntry binary=new ZipEntry("analysis.tdf_bin");
				binary.setMethod(ZipEntry.STORED);
				binary.setSize(4);
				binary.setCrc(0x2144df1cL);
				out.putNextEntry(binary);
				out.write(new byte[4]);
				out.closeEntry();
			}
			byte[] contents=Files.readAllBytes(archive);
			byte[] memberName="analysis.tdf_bin".getBytes(StandardCharsets.US_ASCII);
			for (int i=0; i<contents.length-memberName.length; i++) {
				if (java.util.Arrays.equals(contents, i, i+memberName.length, memberName, 0, memberName.length)) {
					contents[i+memberName.length]=1;
					break;
				}
			}
			Files.write(archive, contents);
			reader.openFile(archive, staging);
			ScanSummary scan=reader.getScanSummaries(0, Float.MAX_VALUE).get(0);
			IOException failure=assertThrows(IOException.class, () -> reader.getSpectrum(scan));
			assertTrue(failure.getMessage().contains("CRC"), failure::getMessage);
			assertSame(failure, assertThrows(IOException.class, () -> reader.getSpectrum(scan)));
			assertEquals(List.of("analysis.tdf"), stagedFiles(staging));
			reader.close();
			assertTrue(stagedFiles(staging).isEmpty());

			zip(archive, DDA, "");
			reader.openFile(archive, staging);
			assertNotNull(reader.getSpectrum(reader.getScanSummaries(0, Float.MAX_VALUE).get(0)));
		}
		IOException space=assertThrows(IOException.class, () -> TimsZipStaging.requireSpace(staging, 100, 99));
		assertTrue(space.getMessage().contains("need 100 bytes, have 99"));
	}

	@Test
	void exportsUseTheSameSpectraAndTdfChecksum(@TempDir Path output) throws Exception {
		Path staging=temp.resolve("stage");
		Path archive=zip(temp.resolve(TINY.getFileName()+".zip"), TINY, "");
		String sha1=BaseEncoding.base16().lowerCase().encode(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(TINY.resolve("analysis.tdf"))));
		for (OutputType format : List.of(OutputType.mgf, OutputType.mzML)) {
			ConversionOptions options=ConversionOptions.builder().outputType(format).timsStagingDirectory(staging).build();
			ConversionRequest packed=ConversionRequest.toDirectory(archive, output, 1, options, null);
			ConversionRequest unpacked=ConversionRequest.toDirectory(TINY, output, 1, options, null);
			var direct=RawFileConversion.convert(unpacked);
			var zipped=RawFileConversion.convert(packed);
			assertEquals(ConversionStatus.COMPLETED, zipped.getStatus());
			assertNotEquals(direct.getOutputPath(), zipped.getOutputPath());
			String a=Files.readString(direct.getOutputPath());
			String b=Files.readString(zipped.getOutputPath());
			if (format==OutputType.mzML) {
				for (String xml : List.of(a, b)) {
					assertTrue(xml.contains("MS:1002817"));
					assertTrue(xml.contains("name=\"analysis.tdf\""));
					assertTrue(xml.contains(sha1));
				}
				assertTrue(b.contains("location=\""+archive.toUri().toASCIIString()+"\""));
				assertEquals(a.substring(a.indexOf("<spectrumList")), b.substring(b.indexOf("<spectrumList")));
			} else {
				assertTrue(b.contains("# FILE_NAME="+archive.getFileName()));
				assertTrue(a.contains("BEGIN IONS")&&b.contains("BEGIN IONS"));
				assertEquals(a.substring(a.indexOf("BEGIN IONS")), b.substring(b.indexOf("BEGIN IONS")));
			}
			assertTrue(stagedFiles(staging).isEmpty());
		}
		ConversionOptions options=ConversionOptions.builder().timsStagingDirectory(staging).build();
		LoggingProgressIndicator canceled=new LoggingProgressIndicator(LoggingProgressIndicator.Mode.SILENT, false);
		try {
			canceled.setCanceled(true);
			assertEquals(ConversionStatus.CANCELED,
					RawFileConversion.convert(ConversionRequest.toDirectory(archive, output, 1, options, canceled)).getStatus());
		} finally {
			canceled.close();
		}
		assertTrue(stagedFiles(staging).isEmpty());
	}

	@Test
	void helperCleansAfterNormalExitAndKillWithoutAffectingSecondJvm() throws Exception {
		Path archive=zip(temp.resolve("two.d.zip"), DDA, "");
		Path staging=Files.createDirectory(temp.resolve("stage"));
		Path firstReady=temp.resolve("first.ready");
		Path secondReady=temp.resolve("second.ready");
		Process first=probe(archive, staging, firstReady);
		Process second=probe(archive, staging, secondReady);
		try {
			await(() -> Files.isRegularFile(firstReady)&&Files.isRegularFile(secondReady));
			await(() -> stagedFilesUnchecked(staging).size()==4);
			first.destroyForcibly();
			assertTrue(first.waitFor(10, TimeUnit.SECONDS));
			await(() -> stagedFilesUnchecked(staging).size()==2);
			assertTrue(second.isAlive());
			second.getOutputStream().close();
			assertTrue(second.waitFor(10, TimeUnit.SECONDS));
			assertEquals(0, second.exitValue());
			await(() -> {
				try (var roots=Files.list(staging)) {
					return roots.findAny().isEmpty();
				} catch (IOException failure) {
					throw new AssertionError(failure);
				}
			});
		} finally {
			if (first.isAlive()) first.destroyForcibly();
			if (second.isAlive()) second.destroyForcibly();
			first.waitFor(10, TimeUnit.SECONDS);
			second.waitFor(10, TimeUnit.SECONDS);
		}
	}

	private static Process probe(Path archive, Path stage, Path ready) throws IOException {
		String launcher=System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows")?"java.exe":"java";
		return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", launcher).toString(), "-cp",
				System.getProperty("java.class.path"), ExitProbe.class.getName(), archive.toString(), stage.toString(), ready.toString())
				.redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
	}

	public static class ExitProbe {
		public static void main(String[] args) throws Exception {
			BrukerTIMSFile reader=new BrukerTIMSFile();
			reader.openFile(Path.of(args[0]), Path.of(args[1]));
			reader.getSpectrum(reader.getScanSummaries(0, Float.MAX_VALUE).get(0));
			Files.createFile(Path.of(args[2]));
			System.in.read();
			// Deliberately leave the reader open so cleanup depends on process exit.
		}
	}

	private static void await(BooleanSupplier condition) {
		assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
			while (!condition.getAsBoolean()) Thread.sleep(20);
		});
	}

	private static List<String> stagedFilesUnchecked(Path staging) {
		try {
			return stagedFiles(staging);
		} catch (UncheckedIOException failure) {
			if (failure.getCause() instanceof java.nio.file.NoSuchFileException) return List.of();
			throw failure;
		} catch (IOException failure) {
			throw new AssertionError(failure);
		}
	}

	private static List<String> stagedFiles(Path staging) throws IOException {
		if (!Files.isDirectory(staging)) return List.of();
		try (var paths=Files.walk(staging)) {
			return paths.filter(Files::isRegularFile).map(path -> path.getFileName().toString()).sorted().collect(Collectors.toList());
		}
	}

	private static Path zip(Path archive, Path fixture, String prefix) throws IOException {
		try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(archive))) {
			for (String name : List.of("analysis.tdf", "analysis.tdf_bin")) {
				write(out, prefix+name, Files.readAllBytes(fixture.resolve(name)));
			}
			write(out, "__MACOSX/._analysis.tdf", new byte[] {1});
		}
		return archive;
	}

	private static void write(ZipOutputStream out, String name, byte[] contents) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(contents);
		out.closeEntry();
	}
}
