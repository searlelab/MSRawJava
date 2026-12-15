package org.searlelab.msrawjava.io.thermo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.searlelab.msrawjava.algorithms.MatrixMath;
import org.searlelab.msrawjava.io.ConversionOptions;
import org.searlelab.msrawjava.io.ConversionParameters;
import org.searlelab.msrawjava.io.ConversionRequest;
import org.searlelab.msrawjava.io.ConversionStatus;
import org.searlelab.msrawjava.io.OutputType;
import org.searlelab.msrawjava.io.RawFileConversion;
import org.searlelab.msrawjava.io.RawFileConverters;
import org.searlelab.msrawjava.io.utils.Pair;
import org.searlelab.msrawjava.logging.LoggingProgressIndicator;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.PrecursorScan;
import org.searlelab.msrawjava.model.Range;
import org.searlelab.msrawjava.model.ScanSummary;
import org.searlelab.msrawjava.threading.ProcessingThreadPool;

/**
 * Smoke test: can we open a Thermo RAW, read MS1s and MS2s in a few windows, and get sane counts and RT ranges without
 * throwing?
 */
public class ThermoRawFileSmokeIT {
	private static final boolean printFullReport=false;
	private static final Path EXPLORIS_RAW=Path.of("src/test/resources/rawdata/Exploris_DIA_16mzst.raw");

	@Test
	void standaloneConversionLeavesSharedReplacementRunning(@TempDir Path output) throws Exception {
		Integer previousThreadLimit=ThermoServerPool.getProcessingThreadLimit();
		try {
			ThermoServerPool.setProcessingThreadLimit(2);
			ThermoServerPool.port();
			ProcessHandle original=thermoChild();
			exportExplorisMzml(output.resolve("before.mzML"));
			assertEquals(original, thermoChild(), "Conversion should leave the live shared server running");

			assertTrue(original.destroyForcibly(), "Could not terminate the Thermo child launched by this JVM");
			original.onExit().get(10, TimeUnit.SECONDS);
			assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
				while (ThermoServerPool.isReady()) Thread.sleep(1);
			});
			assertFalse(ThermoServerPool.isStarting());

			exportExplorisMzml(output.resolve("after.mzML"));
			assertTrue(ThermoServerPool.isReady(), "Conversion should leave the shared replacement running");
			ProcessHandle replacement=thermoChild();
			assertNotEquals(original, replacement);
			assertEquals(2, ThermoServerPool.getProcessingThreadLimit());
			try (ThermoRawFile reader=new ThermoRawFile()) {
				reader.openFile(EXPLORIS_RAW);
				assertEquals(3, reader.getPrecursors(0, Float.POSITIVE_INFINITY).size());
				assertEquals(replacement, thermoChild(), "The next reader should use the same replacement");
			}
		} finally {
			ThermoServerPool.shutdown();
			ThermoServerPool.setProcessingThreadLimit(previousThreadLimit);
		}
	}

	@Test
	void standaloneConversionClosesServerItStartedFromCold(@TempDir Path output) throws Exception {
		Integer previousThreadLimit=ThermoServerPool.getProcessingThreadLimit();
		try {
			exportExplorisMzml(output.resolve("cold.mzML"));
			assertFalse(ThermoServerPool.isReady());
			assertFalse(ThermoServerPool.isStarting());
			assertEquals(1, ThermoServerPool.getProcessingThreadLimit());
		} finally {
			ThermoServerPool.shutdown();
			ThermoServerPool.setProcessingThreadLimit(previousThreadLimit);
		}
	}

	private static void exportExplorisMzml(Path output) throws Exception {
		ConversionOptions options=ConversionOptions.builder().outputType(OutputType.mzML).demultiplex(false).build();
		ConversionRequest request=ConversionRequest.toPath(EXPLORIS_RAW, output, 1, options, null);
		assertEquals(ConversionStatus.COMPLETED, RawFileConversion.convert(request).getStatus());
		try (Stream<String> lines=Files.lines(output)) {
			assertEquals(117, lines.filter(line -> line.trim().startsWith("<spectrum ")).count());
		}
	}

	private static ProcessHandle thermoChild() {
		try (Stream<ProcessHandle> children=ProcessHandle.current().descendants()) {
			List<ProcessHandle> matches=children.filter(child -> child.info().command().map(Path::of).map(Path::getFileName)
					.map(Path::toString).filter(name -> "MSRaw.Thermo.Server".equals(name)||"MSRaw.Thermo.Server.exe".equalsIgnoreCase(name))
					.isPresent()).collect(Collectors.toList());
			assertEquals(1, matches.size(), "Expected exactly one Thermo child launched by this JVM");
			return matches.get(0);
		}
	}

	@Test
	void openAndRead(@TempDir Path outDir) throws Exception {
		long startTime=System.currentTimeMillis();

		try {
			System.out.println("Setting up reader...");
			ThermoServerPool.port();
			System.out.println("Setup time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");

			testFile(EXPLORIS_RAW, 3, 114);
			testFile(Path.of("src/test/resources/rawdata/Astral_GPFDIA_2mz.raw"), 4, 134);
			testFile(Path.of("src/test/resources/rawdata/Stellar_DIA_4mz.raw"), 3, 375);
			testFile(Path.of("src/test/resources/rawdata/Stellar_DDA.raw"), 3, 60);

			writeRawSmokeMGF(EXPLORIS_RAW, outDir);
			writeRawSmokeMZML(Path.of("src/test/resources/rawdata/Stellar_DDA.raw"), outDir);
		} finally {
			ThermoServerPool.shutdown();
		}

		System.out.println("Total time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");
	}

	void writeRawSmokeMZML(Path raw, Path outDir) throws Exception {
		Assumptions.assumeTrue(Files.exists(raw), "Fixture .raw not present: "+raw);

		ThermoRawFile rawFile=new ThermoRawFile();
		rawFile.openFile(raw);
		ProcessingThreadPool threads=ProcessingThreadPool.createDefault();
		ConversionParameters params=ConversionParameters.builder().outType(OutputType.mzML).build();
		RawFileConverters.writeStandard(threads, rawFile, outDir, params, new LoggingProgressIndicator(LoggingProgressIndicator.Mode.SILENT, false));
		Path mzml=firstWithExt(outDir, ".mzml");
		assertNotNull(mzml, "Output .mzML should exist");
		assertTrue(Files.size(mzml)>0, "mzML should not be empty");

		String xml=Files.readString(mzml, StandardCharsets.UTF_8);

		// SpectrumList count equals total spectra written
		assertTrue(xml.contains("<spectrumList"), "spectrumList element should be present");

		// Presence of both ms levels
		long lvl1=xml.lines().filter(l -> l.contains("name=\"ms level\" value=\"1\"")).count();
		long lvl2=xml.lines().filter(l -> l.contains("name=\"ms level\" value=\"2\"")).count();
		assertTrue(lvl1>0, "ms level 1 lines should have MS1s");
		assertTrue(lvl2>0, "ms level 2 lines should have MS2s");

		// At least one precursor block present for MS2
		assertTrue(xml.contains("<precursorList"), "MS2 precursor information should be present");
		assertTrue(xml.contains("selected ion m/z"), "Selected ion m/z should be present");
		assertTrue(xml.contains("<binaryDataArrayList count=\"2\">"), "Binary arrays should be present");
		threads.close();
	}

	void writeRawSmokeMGF(Path raw, Path outDir) throws Exception {
		Assumptions.assumeTrue(Files.exists(raw), "Fixture .raw not present: "+raw);
		ProcessingThreadPool threads=ProcessingThreadPool.createDefault();
		ConversionParameters params=ConversionParameters.builder().outType(OutputType.mgf).build();
		RawFileConverters.writeThermo(threads, raw, outDir, params, new LoggingProgressIndicator(LoggingProgressIndicator.Mode.SILENT, false));
		Path mgf=firstWithExt(outDir, ".mgf");
		assertNotNull(mgf, "Output .mgf should exist");
		assertTrue(Files.size(mgf)>0, "MGF should not be empty");

		String content=readHead(mgf, 16384);
		assertTrue(content.contains("BEGIN IONS"));
		assertTrue(content.contains("END IONS"));
		threads.close();
	}

	private static Path firstWithExt(Path dir, String ext) throws IOException {
		try (var s=Files.list(dir)) {
			return s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(ext)).findFirst().orElse(null);
		}
	}

	private static String readHead(Path file, int max) throws IOException {
		byte[] b=Files.readAllBytes(file);
		int n=Math.min(b.length, max);
		return new String(b, 0, n, StandardCharsets.UTF_8);
	}

	private void testFile(Path raw, int expectedPrecursors, int expectedMS2s) throws Exception, IOException {
		long startTime=System.currentTimeMillis();
		System.out.println("Begin reading "+raw.toString()+"..."+" Processing time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");
		ThermoRawFile f=null;
		try {
			f=new ThermoRawFile();
			f.openFile(raw);

			assertTrue(f.getGradientLength()>0.0f);
			assertTrue(f.getRanges().size()>0);
			assertTrue(f.getMetadata().size()>0);

			assertTrue(MatrixMath.sum(f.getTICTrace().y)>0);
			assertTrue(f.getTIC()>0);

			ArrayList<ScanSummary> summaries=f.getScanSummaries(0, Float.POSITIVE_INFINITY);
			assertTrue(!summaries.isEmpty(), "Expected scan summaries");
			Pair<String[], String[]> observedMetadata=null;
			for (ScanSummary summary : summaries) {
				Pair<String[], String[]> metadata=f.getScanMetadata(summary);
				assertEquals(metadata.getX().length, metadata.getY().length, "Scan metadata arrays should stay parallel");
				if (metadata.getX().length>0) {
					observedMetadata=metadata;
					break;
				}
			}
			assertNotNull(observedMetadata, "Expected at least one real Thermo status-log metadata row");
			ScanSummary missingStatusSummary=new ScanSummary("missing", -999999, 0.0f, 0, 0.0f, -1.0, true, null, 0.0, 0.0, 0.0, 0.0, (byte)0);
			Pair<String[], String[]> missingMetadata=f.getScanMetadata(missingStatusSummary);
			assertEquals(missingMetadata.getX().length, missingMetadata.getY().length);

			System.out.println("Begin MS1 reading..."+" Processing time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");
			ArrayList<PrecursorScan> ms1s=f.getPrecursors(0, Float.POSITIVE_INFINITY);
			assertNotNull(ms1s, "MS1 list should not be null");
			assertTrue(ms1s.size()>0, "Expected at least one MS1 spectrum");

			// RT monotonicity
			float lastRt=-1f;
			for (AcquiredSpectrum ms1 : ms1s) {
				assertTrue(ms1.getScanStartTime()>=lastRt-1e-6, "MS1 RT should be non-decreasing");
				lastRt=ms1.getScanStartTime();
			}

			assertEquals(expectedPrecursors, ms1s.size(), "Expect "+expectedPrecursors+" MS2s");
			for (AcquiredSpectrum ms1 : ms1s) {
				assertTrue(sum(ms1.getIntensityArray())>0.0f, "Expect TIC>0");
				for (double mz : ms1.getMassArray()) {
					assertTrue(mz>0.0f, "Expect every m/z>0");
				}
				assertEquals(ms1.getMassArray().length, ms1.getIntensityArray().length);

				if (printFullReport) System.out.println("name: "+ms1.getSpectrumName()+", rtInSec: "+ms1.getScanStartTime()+", index: "+ms1.getSpectrumIndex()
						+", range: "+ms1.getIsolationWindowLower()+" to "+ms1.getIsolationWindowUpper()+", IIT: "+ms1.getIonInjectionTime()+", TIC: "
						+sum(ms1.getIntensityArray())+", N: "+ms1.getMassArray().length);
			}

			System.out.println("Begin MS2 reading..."+" Processing time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");
			ArrayList<FragmentScan> ms2s=f.getStripes(new Range(0, Float.POSITIVE_INFINITY), 0, Float.POSITIVE_INFINITY, false);
			assertNotNull(ms2s, "MS2 list should not be null");
			assertTrue(ms2s.size()>0, "Expected at least one MS2 spectrum");

			// RT monotonicity
			lastRt=-1f;
			for (FragmentScan ms2 : ms2s) {
				assertTrue(ms2.getScanStartTime()>=lastRt-1e-6, "MS2 RT should be non-decreasing");
				lastRt=ms2.getScanStartTime();
			}

			assertEquals(expectedMS2s, ms2s.size(), "Expect "+expectedPrecursors+" MS2s");
			for (FragmentScan ms2 : ms2s) {
				assertTrue(sum(ms2.getIntensityArray())>0.0f, "Expect TIC>0");
				for (double mz : ms2.getMassArray()) {
					assertTrue(mz>0.0f, "Expect every m/z>0");
				}
				assertEquals(ms2.getMassArray().length, ms2.getIntensityArray().length);

				if (printFullReport)
					System.out.println("name: "+ms2.getSpectrumName()+", rtInSec: "+ms2.getScanStartTime()+", precursor: "+ms2.getPrecursorName()+", index: "
							+ms2.getSpectrumIndex()+", range: "+ms2.getIsolationWindowLower()+" to "+ms2.getIsolationWindowUpper()+", z: "+ms2.getCharge()
							+", IIT: "+ms2.getIonInjectionTime()+", TIC: "+sum(ms2.getIntensityArray())+", N: "+ms2.getMassArray().length);
			}
			assertIndexedStripeQueries(f, ms2s);
			System.out.println("Finished! MS1:"+ms1s.size()+", MS2:"+ms2s.size()+" Closing down."+" Processing time: "
					+(System.currentTimeMillis()-startTime)/1000f+" sec");

			assertTrue(f.isOpen());
			assertEquals(raw.toFile(), f.getFile());

		} finally {
			if (f!=null) f.close();
		}
		assertTrue(f==null||!f.isOpen(), "Thermo session should close cleanly");

		System.out.println("Closed! Processing time: "+(System.currentTimeMillis()-startTime)/1000f+" sec");
	}

	private static void assertIndexedStripeQueries(ThermoRawFile file, ArrayList<FragmentScan> allMS2s) throws Exception {
		FragmentScan target=allMS2s.get(allMS2s.size()/2);
		double targetMz=target.getPrecursorMZ();
		float targetRt=target.getScanStartTime();
		ArrayList<FragmentScan> exact=file.getStripes(targetMz, targetRt, targetRt, false);
		ArrayList<FragmentScan> expected=new ArrayList<>();
		for (FragmentScan scan : allMS2s) {
			if (scan.getScanStartTime()==targetRt&&scan.getIsolationWindowLower()<=targetMz&&scan.getIsolationWindowUpper()>=targetMz) {
				expected.add(scan);
			}
		}
		assertEquals(expected.size(), exact.size(), "Exact RT and isolation-window query should be inclusive");
		for (int i=0; i<expected.size(); i++) {
			FragmentScan expectedScan=expected.get(i);
			FragmentScan actualScan=exact.get(i);
			assertEquals(expectedScan.getSpectrumIndex(), actualScan.getSpectrumIndex());
			assertEquals(expectedScan.getScanStartTime(), actualScan.getScanStartTime(), 1e-6);
			assertEquals(expectedScan.getIsolationWindowLower(), actualScan.getIsolationWindowLower(), 1e-9);
			assertEquals(expectedScan.getIsolationWindowUpper(), actualScan.getIsolationWindowUpper(), 1e-9);
			assertArrayEquals(expectedScan.getMassArray(), actualScan.getMassArray());
			assertArrayEquals(expectedScan.getIntensityArray(), actualScan.getIntensityArray());
		}

		float lastRt=allMS2s.get(allMS2s.size()-1).getScanStartTime();
		ArrayList<FragmentScan> empty=file.getStripes(new Range(0, Float.POSITIVE_INFINITY), lastRt+1.0f, lastRt+2.0f, false);
		assertTrue(empty.isEmpty(), "RT query beyond the final scan should be empty");
	}

	public static float sum(float[] v) {
		float sum=0.0f;
		for (int i=0; i<v.length; i++) {
			sum+=v[i];
		}
		return sum;
	}
}
