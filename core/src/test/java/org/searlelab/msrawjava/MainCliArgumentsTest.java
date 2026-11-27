package org.searlelab.msrawjava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.searlelab.msrawjava.algorithms.demux.DemuxConfig;
import org.searlelab.msrawjava.io.ConversionParameters;
import org.searlelab.msrawjava.io.OutputType;
import org.searlelab.msrawjava.logging.Logger;
import org.searlelab.msrawjava.model.PPMMassTolerance;

import picocli.CommandLine;

class MainCliArgumentsTest {

	@Test
	void intensityDefaultsAndExplicitOverrides() {
		Main.CliArguments unparsed=new Main.CliArguments();
		assertEquals(5f, unparsed.toParameters().getMinimumMS1Intensity());
		assertEquals(25f, unparsed.toParameters().getMinimumMS2Intensity());
		String[][] arguments= {{}, {"--min-ms1", "3"}, {"--min-ms2", "1"}, {"--min-ms1", "3", "--min-ms2", "1"},
				{"--min-ms1", "0", "--min-ms2", "0"}};
		float[][] expected= {{5f, 25f}, {3f, 25f}, {5f, 1f}, {3f, 1f}, {0f, 0f}};
		for (int i=0; i<arguments.length; i++) {
			Main.CliArguments args=new Main.CliArguments();
			new CommandLine(args).parseArgs(arguments[i]);
			assertEquals(expected[i][0], args.toParameters().getMinimumMS1Intensity());
			assertEquals(expected[i][1], args.toParameters().getMinimumMS2Intensity());
		}
	}

	@Test
	void helpDisplaysTimsIntensityDefaults() {
		String help=new CommandLine(new Main.CliArguments()).getUsageMessage(CommandLine.Help.Ansi.OFF).replaceAll("\\s+", " ");
		assertTrue(help.contains("timsTOF (default: 5.0)"), help);
		assertTrue(help.contains("timsTOF (default: 25.0)"), help);
	}

	@Test
	void toParameters_mapsCommandLineOptions(@TempDir Path tempDir) throws Exception {
		Main.CliArguments args=new Main.CliArguments();
		Path outputDir=tempDir.resolve("out");
		Path logFile=tempDir.resolve("log.txt");

		new CommandLine(args).parseArgs("--format", "mzml", "--output", outputDir.toString(), "--log-file", logFile.toString(), "--min-ms1", "5.5", "--min-ms2",
				"2.5", "--demux", "true", "--demux-k", "9", "--demux-interp", "logquadratic", "--demux-exclude-edges", "--demux-ppm", "12.5",
				"--precursorMarginSize", "0.25", "--discoverDIAFiles", "--batch", "--silent", "--no-ansi",
				"src/test/resources/rawdata/HeLa_16mzst_29to31min.dia");

		ConversionParameters params=args.toParameters();
		assertEquals(OutputType.mzML, params.getOutType());
		assertEquals(outputDir, params.getOutputDirPath());
		assertEquals(logFile, params.getLogFilePath());
		assertEquals(5.5f, params.getMinimumMS1Intensity(), 1e-6f);
		assertEquals(2.5f, params.getMinimumMS2Intensity(), 1e-6f);
		assertEquals(Optional.of(true), params.getDemultiplex());
		assertEquals(Optional.of(0.25), params.getPrecursorMarginSize());
		assertTrue(params.isDiscoverDIAFiles());
		assertTrue(params.isBatch());
		assertTrue(params.isSilent());
		assertTrue(params.isNoAnsi());

		assertNotNull(params.getDemuxConfig());
		assertEquals(9, params.getDemuxConfig().getK());
		assertEquals(DemuxConfig.InterpolationMethod.LOG_QUADRATIC, params.getDemuxConfig().getInterpolationMethod());
		assertFalse(params.getDemuxConfig().isIncludeEdgeSubWindows());

		assertTrue(params.getDemuxTolerance() instanceof PPMMassTolerance);
		assertEquals(12.5, ((PPMMassTolerance)params.getDemuxTolerance()).getPpmTolerance(), 1e-9);
	}

	@Test
	void toParametersRejectsNegativeIntensityAtParseBoundary() {
		Main.CliArguments args=new Main.CliArguments();
		assertThrows(CommandLine.ParameterException.class,
				() -> new CommandLine(args).parseArgs("--min-ms1", "-1", "src/test/resources/rawdata/HeLa_16mzst_demux.dia"));
	}

	@Test
	void configureLogging_respectsSilentFlag(@TempDir Path tempDir) throws Exception {
		Main.CliArguments args=new Main.CliArguments();
		ConversionParameters params=ConversionParameters.builder().silent(true).logFilePath(tempDir.resolve("log.txt")).build();

		boolean originalStdout=Logger.PRINT_TO_STDOUT;
		boolean originalStderr=Logger.PRINT_TO_STDERR;
		try {
			Method method=Main.CliArguments.class.getDeclaredMethod("configureLogging", ConversionParameters.class);
			method.setAccessible(true);
			method.invoke(args, params);
			assertFalse(Logger.PRINT_TO_STDOUT);
			assertTrue(Logger.PRINT_TO_STDERR);
		} finally {
			Logger.PRINT_TO_STDOUT=originalStdout;
			Logger.PRINT_TO_STDERR=originalStderr;
			Logger.close();
		}
	}

	@Test
	void configureLogging_defaultKeepsConsoleStatusNull() throws Exception {
		Main.CliArguments args=new Main.CliArguments();
		ConversionParameters params=ConversionParameters.builder().silent(false).noAnsi(true).batch(false).build();

		Method method=Main.CliArguments.class.getDeclaredMethod("configureLogging", ConversionParameters.class);
		method.setAccessible(true);
		method.invoke(args, params);

		assertEquals(null, Logger.getConsoleStatus());
	}

	@Test
	void outputFormat_mapsToOutputType() {
		assertEquals(OutputType.EncyclopeDIA, Main.OutputFormat.dia.toOutputType());
		assertEquals(OutputType.mgf, Main.OutputFormat.mgf.toOutputType());
		assertEquals(OutputType.mzML, Main.OutputFormat.mzml.toOutputType());
	}

	@Test
	void call_silentModeExecutesWithoutWelcomeLogs(@TempDir Path tempDir) throws Exception {
		Path inputDir=tempDir.resolve("empty");
		java.nio.file.Files.createDirectories(inputDir);

		Main.CliArguments args=new Main.CliArguments();
		new CommandLine(args).parseArgs("--silent", inputDir.toString());

		Integer exitCode=args.call();
		assertEquals(0, exitCode);
	}
}
