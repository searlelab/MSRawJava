package org.searlelab.msrawjava.io.thermo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.searlelab.msrawjava.io.thermo.rpc.CloseReply;
import org.searlelab.msrawjava.io.thermo.rpc.CloseRequest;
import org.searlelab.msrawjava.io.thermo.rpc.MetadataReply;
import org.searlelab.msrawjava.io.thermo.rpc.OpenReply;
import org.searlelab.msrawjava.io.thermo.rpc.PrecursorsRequest;
import org.searlelab.msrawjava.io.thermo.rpc.RangesReply;
import org.searlelab.msrawjava.io.thermo.rpc.RunSummary;
import org.searlelab.msrawjava.io.thermo.rpc.ScanMetadataReply;
import org.searlelab.msrawjava.io.thermo.rpc.Spectrum;
import org.searlelab.msrawjava.io.thermo.rpc.SpectrumSummary;
import org.searlelab.msrawjava.io.thermo.rpc.StripesRequest;
import org.searlelab.msrawjava.io.thermo.rpc.StructureReply;
import org.searlelab.msrawjava.io.thermo.rpc.ThermoRawServiceGrpc;
import org.searlelab.msrawjava.io.thermo.rpc.TicReply;
import org.searlelab.msrawjava.io.thermo.rpc.WindowRange;
import org.searlelab.msrawjava.io.utils.Pair;
import org.searlelab.msrawjava.io.utils.RawFileStructureTools;
import org.searlelab.msrawjava.io.mzml.InstrumentComponent;
import org.searlelab.msrawjava.io.mzml.InstrumentId;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.PrecursorScan;
import org.searlelab.msrawjava.model.Range;
import org.searlelab.msrawjava.model.ScanSummary;
import org.searlelab.msrawjava.model.WindowData;

import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.Multimap;

import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
class ThermoRawFileStubTest {

	@TempDir
	Path tmp;

	@Test
	void instrumentFromOpenReplyDoesNotFetchMetadataOrStructureAndResets() throws Exception {
		ThermoRawFile raw=new ThermoRawFile();
		FakeManagedChannel channel=new FakeManagedChannel(false);
		setField(raw, "stub", newBlockingStub(channel));
		Method apply=ThermoRawFile.class.getDeclaredMethod("applyOpenReply", Path.class, OpenReply.class);
		apply.setAccessible(true);
		apply.invoke(raw, tmp.resolve("first.raw"), OpenReply.newBuilder().setSessionId("first").setInstrumentModel("  Exploris 480  ").build());
		assertEquals("Exploris 480", raw.getInstrumentModelIfKnown().orElseThrow());
		assertEquals(0, channel.delegate.metadataCalls);
		assertEquals(0, channel.delegate.structureCalls);
		assertEquals(0, channel.delegate.rangesCalls);
		apply.invoke(raw, tmp.resolve("second.raw"), OpenReply.newBuilder().setSessionId("second").build());
		assertTrue(raw.getInstrumentModelIfKnown().isEmpty());
		apply.invoke(raw, tmp.resolve("third.raw"), OpenReply.newBuilder().setSessionId("third").setInstrumentModel("Astral").build());
		raw.close();
		assertTrue(raw.getInstrumentModelIfKnown().isEmpty());
	}

	@Test
	void readsMetadataSummaryRangesAndSpectraWithStubbedChannel() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");
		assertFalse(rawFile.getRunStartTime().isPresent());

		assertEquals("file.raw", rawFile.getFile().getName());
		assertEquals("file.raw", rawFile.getOriginalFileName());
		assertTrue(rawFile.isOpen());

		Map<String, String> metadata=rawFile.getMetadata();
		assertEquals("TestModel", metadata.get("instrument"));
		assertEquals("3", metadata.get("thermo.sample.injection_volume"));
		assertEquals("method.meth", metadata.get("thermo.sample.instrument_method_file"));
		assertEquals("75", metadata.get("thermo.run.expected_run_time"));
		assertEquals("MS method text", metadata.get("thermo.instrument_method.1.raw_text"));
		assertEquals("2000.00", metadata.get("thermo.tune.0.spray_voltage_positive"));

		Multimap<String, String> software=rawFile.getSoftwareAccessionIdToVersion();
		assertEquals(List.of("4.5.6"), List.copyOf(software.get("thermo.instrument.software")));

		ImmutableMultimap<InstrumentId, InstrumentComponent> configs=rawFile.getInstrumentConfigurations();
		assertEquals(2, configs.size());
		assertTrue(configs.entries().stream().anyMatch(e -> e.getKey().name.equals("Exploris 480")&&e.getValue().name.equals("Orbitrap")));
		assertTrue(configs.entries().stream().anyMatch(e -> e.getValue().name.equals("Ion Trap")));

		ThermoRawFile.RunSummary summary=rawFile.getRunSummary();
		assertEquals(120.0, summary.gradientLengthSeconds, 1e-6);
		assertEquals(500.0, summary.totalIonCurrent, 1e-6);
		assertEquals(120.0f, rawFile.getGradientLength(), 1e-6);
		assertEquals(500.0f, rawFile.getTIC(), 1e-6);

		Map<Range, WindowData> ranges=rawFile.getRanges();
		assertEquals(2, ranges.size());
		WindowData firstWindow=ranges.get(new Range(400.0, 401.0));
		assertNotNull(firstWindow);
		assertTrue(firstWindow.getRtRange().isPresent());
		assertEquals(10.0f, firstWindow.getRtRange().get().getStart(), 1e-6f);
		assertEquals(20.0f, firstWindow.getRtRange().get().getStop(), 1e-6f);

		float[] rt=rawFile.getTICTrace().getX();
		float[] tic=rawFile.getTICTrace().getY();
		assertArrayEquals(new float[] {10.0f, 20.0f}, rt, 1e-6f);
		assertArrayEquals(new float[] {100.0f, 200.0f}, tic, 1e-6f);

		List<PrecursorScan> precursors=rawFile.getPrecursors(0, 100);
		assertEquals(2, precursors.size());
		assertTrue(precursors.get(0).getScanStartTime()<=precursors.get(1).getScanStartTime());
		assertEquals("scan=1", precursors.get(0).getSpectrumName());

		List<FragmentScan> stripes=rawFile.getStripes(new Range(400.0, 402.0), 0, 100, true);
		assertEquals(2, stripes.size());
		assertEquals("scan=3", stripes.get(0).getSpectrumName());
		assertEquals("p1", stripes.get(0).getPrecursorName());
		assertEquals(400.75, stripes.get(0).getIsolationWindowTarget(), 1e-6);
		assertEquals(0.0f, stripes.get(0).getIntensityArray()[0], 1e-6f);
		assertEquals((float)Math.sqrt(9.0f), stripes.get(1).getIntensityArray()[0], 1e-6f);

		List<FragmentScan> stripesSingle=rawFile.getStripes(500.0, 0, 100, false);
		assertEquals(2, stripesSingle.size());
		assertEquals(-4.0f, stripesSingle.get(0).getIntensityArray()[0], 1e-6f);

		ScanSummary selected=new ScanSummary("scan=3", 3, 20.0f, 0, 0.0f, 400.5, false, 0.3f, 400.0, 401.0, 399.5, 401.5, (byte)2);
		Pair<String[], String[]> scanMetadata=rawFile.getScanMetadata(selected);
		assertArrayEquals(new String[] {"Status", "Performance"}, scanMetadata.getX());
		assertArrayEquals(new String[] {"Instrument status Ok", "Ok"}, scanMetadata.getY());
		assertEquals(0, rawFile.getScanMetadata(null).getX().length);

		rawFile.close();
		assertFalse(rawFile.isOpen());
		assertTrue(channel.shutdownCalled);
		assertEquals(1, channel.delegate.closeCalls);
	}

	@Test
	void extractRunStartTime_parsesIsoMetadataKey() {
		Optional<Date> acquired=ThermoRawFile.extractRunStartTime(Map.of("run.start_time_iso8601", "2024-01-02T03:04:05Z"));

		assertEquals(Date.from(Instant.parse("2024-01-02T03:04:05Z")), acquired.orElseThrow());
	}

	@Test
	void openReplyRunStartTimeAvoidsEagerMetadataAndRanges() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);
		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);

		Method applyOpenReply=ThermoRawFile.class.getDeclaredMethod("applyOpenReply", Path.class, OpenReply.class);
		applyOpenReply.setAccessible(true);
		applyOpenReply.invoke(rawFile, tmp.resolve("file.raw"),
				OpenReply.newBuilder().setSessionId("session-1").setRunStartTimeIso8601("2024-01-02T03:04:05Z").build());

		assertEquals(Date.from(Instant.parse("2024-01-02T03:04:05Z")), rawFile.getRunStartTimeIfKnown().orElseThrow());
		assertEquals(Date.from(Instant.parse("2024-01-02T03:04:05Z")), rawFile.getRunStartTime().orElseThrow());
		assertEquals(0, channel.delegate.metadataCalls);
		assertEquals(0, channel.delegate.rangesCalls);

		Map<Range, WindowData> ranges=rawFile.getRanges();
		assertEquals(2, ranges.size());
		assertEquals(1, channel.delegate.rangesCalls);
		assertEquals(0, channel.delegate.metadataCalls);

		Map<String, String> metadata=rawFile.getMetadata();
		assertEquals("TestModel", metadata.get("instrument"));
		assertEquals("DDA", metadata.get(RawFileStructureTools.METADATA_DATA_ACQUISITION_TYPE));
		assertEquals(1, channel.delegate.rangesCalls);
		assertEquals(1, channel.delegate.metadataCalls);
	}

	@Test
	void lazyStripesDoNotFetchRangesBeforeBoundedExtraction() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		List<FragmentScan> stripes=rawFile.getStripes(new Range(400.0, 402.0), 0, 100, false);

		assertEquals(2, stripes.size());
		assertEquals(0, channel.delegate.rangesCalls);
	}

	@Test
	void fullIndexStripesStillFetchRangesBeforeExtraction() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");
		setField(rawFile, "indexingMode", ThermoIndexingMode.FULL);

		List<FragmentScan> stripes=rawFile.getStripes(new Range(400.0, 402.0), 0, 100, false);

		assertEquals(2, stripes.size());
		assertEquals(1, channel.delegate.rangesCalls);
	}

	@Test
	void structureMetadataUsesDedicatedProbeWithoutRangesOrMetadata() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		Map<String, String> metadata=rawFile.getStructureMetadata();

		assertEquals("DIA", metadata.get(RawFileStructureTools.METADATA_DATA_ACQUISITION_TYPE));
		assertEquals("12", metadata.get("rawFileStructure.sampledMs2"));
		assertEquals(1, channel.delegate.structureCalls);
		assertEquals(0, channel.delegate.rangesCalls);
		assertEquals(0, channel.delegate.metadataCalls);
	}

	@Test
	void marginClampsAndFallbackInstrumentConfigurationUsesModel() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		channel.delegate.includeAnalyzers=false;
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		rawFile.setPrecursorMarginSize(-10.0);
		assertEquals(0.0, rawFile.getPrecursorMarginSize(), 0.0);

		ImmutableMultimap<InstrumentId, InstrumentComponent> configs=rawFile.getInstrumentConfigurations();
		assertEquals(1, configs.size());
		assertTrue(configs.entries().stream().anyMatch(e -> e.getKey().name.equals("Exploris 480")&&e.getValue().name.equals("Exploris 480")));
	}

	@Test
	void closeForcesShutdownNowOnTimeout() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(true);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		rawFile.close();

		assertTrue(channel.shutdownCalled);
		assertTrue(channel.shutdownNowCalled);
	}

	@Test
	void closeSendsRpcAndRestoresInterruptAfterCancellation() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		try {
			Thread.currentThread().interrupt();
			rawFile.close();
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}

		assertTrue(channel.shutdownCalled);
		assertEquals(1, channel.delegate.closeCalls);
		assertFalse(channel.delegate.closeCalledWithInterrupt);
	}

	@Test
	void closeSuppressesBestEffortCloseRpcFailures() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false, Status.DEADLINE_EXCEEDED.withDescription("close timed out"));
		ThermoRawServiceGrpc.ThermoRawServiceBlockingStub stub=newBlockingStub(channel);

		ThermoRawFile rawFile=new ThermoRawFile();
		setField(rawFile, "rawPath", tmp.resolve("file.raw"));
		setField(rawFile, "channel", channel);
		setField(rawFile, "stub", stub);
		setField(rawFile, "sessionId", "session-1");

		rawFile.close();

		assertTrue(channel.shutdownCalled);
		assertEquals(1, channel.delegate.closeCalls);
	}

	@Test
	void closeWithoutOpenCoversNullChannelCleanup() {
		new ThermoRawFile().close();
	}

	@ParameterizedTest
	@EnumSource(value = Status.Code.class, names = {"UNAVAILABLE", "INTERNAL"})
	void failedOpenShutsDownChannelAndAllowsReopen(Status.Code code) throws Exception {
		int port=12345;
		setLauncherFuture(GrpcServerLauncher.forTest(port, null, null));
		Status failure=Status.fromCode(code).withDescription(code==Status.Code.INTERNAL?"Invalid instrument index":"Connection refused");
		FakeManagedChannel failedChannel=new FakeManagedChannel(false);
		failedChannel.delegate.openStatus=failure;
		FakeManagedChannel nextChannel=new FakeManagedChannel(false);
		Iterator<ManagedChannel> channels=List.<ManagedChannel>of(failedChannel, nextChannel).iterator();
		Path rawPath=tmp.resolve("file.raw");
		try (ThermoRawFile rawFile=new ThermoRawFile(assignedPort -> {
			assertEquals(port, assignedPort);
			return channels.next();
		})) {
			if (code==Status.Code.INTERNAL) {
				IOException error=assertThrows(IOException.class, () -> rawFile.openFile(rawPath));
				assertEquals("Unable to open Thermo RAW 'file.raw': file did not have a valid instrument index.", error.getMessage());
				assertEquals(failure, ((StatusRuntimeException)error.getCause()).getStatus());
			} else {
				StatusRuntimeException error=assertThrows(StatusRuntimeException.class, () -> rawFile.openFile(rawPath));
				assertEquals(failure, error.getStatus());
			}
			assertTrue(failedChannel.isShutdown());
			assertFalse(rawFile.isOpen());
			assertNull(rawFile.stub());
			assertNull(rawFile.sessionId());
			assertEquals(0, failedChannel.delegate.closeCalls);

			rawFile.openFile(rawPath);
			assertTrue(rawFile.isOpen());
			assertEquals("session-1", rawFile.sessionId());
			assertFalse(nextChannel.isShutdown());
		} finally {
			ThermoServerPool.shutdown();
		}
		assertTrue(nextChannel.isShutdown());
	}

	@Test
	void privateHelperFallbacksCoverMalformedMetadataBranches() throws Exception {
		Method firstNonBlank=ThermoRawFile.class.getDeclaredMethod("firstNonBlank", String[].class);
		firstNonBlank.setAccessible(true);
		assertEquals("", firstNonBlank.invoke(null, (Object)new String[] {null, "  "}));

		Method parseDate=ThermoRawFile.class.getDeclaredMethod("parseDate", String.class);
		parseDate.setAccessible(true);
		assertEquals(Optional.empty(), parseDate.invoke(null, "not a date"));

		Method consume=ThermoRawFile.class.getDeclaredMethod("consumePendingThermoSpectrumFields", double.class);
		consume.setAccessible(true);
		assertThrows(Exception.class, () -> consume.invoke(null, Double.NEGATIVE_INFINITY));

		Method spectrumTarget=ThermoRawFile.class.getDeclaredMethod("getIsolationWindowTarget", Spectrum.class);
		spectrumTarget.setAccessible(true);
		Spectrum spectrum=Spectrum.newBuilder().setIsoLower(100.0).setIsoUpper(102.0).setIsoTarget(Double.NaN).build();
		assertEquals(101.0, (double)spectrumTarget.invoke(null, spectrum), 1e-6);

		Method summaryTarget=ThermoRawFile.class.getDeclaredMethod("getIsolationWindowTarget", SpectrumSummary.class);
		summaryTarget.setAccessible(true);
		SpectrumSummary summary=SpectrumSummary.newBuilder().setIsoLower(200.0).setIsoUpper(204.0).build();
		assertEquals(202.0, (double)summaryTarget.invoke(null, summary), 1e-6);
	}

	@ParameterizedTest
	@CsvSource({"GetPrecursors,false", "GetPrecursors,true", "GetStripes,false", "GetStripes,true"})
	void loopbackStreamIdleTimeoutReportsFirstOrSubsequentResponse(String operation, boolean partial) throws Exception {
		InetAddress loopback=InetAddress.getLoopbackAddress();
		CountDownLatch cancelled=new CountDownLatch(1);
		Server server=NettyServerBuilder.forAddress(new InetSocketAddress(loopback, 0))
				.addService(new ThermoRawServiceGrpc.ThermoRawServiceImplBase() {
					@Override
					public void getPrecursors(PrecursorsRequest request, StreamObserver<Spectrum> observer) {
						stall(observer);
					}

					@Override
					public void getStripes(StripesRequest request, StreamObserver<Spectrum> observer) {
						stall(observer);
					}

					@Override
					public void close(CloseRequest request, StreamObserver<CloseReply> observer) {
						observer.onNext(CloseReply.newBuilder().setOk(true).build());
						observer.onCompleted();
					}

					private void stall(StreamObserver<Spectrum> observer) {
						((ServerCallStreamObserver<Spectrum>)observer).setOnCancelHandler(cancelled::countDown);
						if (partial) observer.onNext(spectrum(1));
					}
				}).build().start();
		ExecutorService executor=newStreamTestExecutor();
		ManagedChannel channel=null;
		try {
			channel=NettyChannelBuilder.forAddress(loopback.getHostAddress(), server.getPort()).usePlaintext().build();
			try (ThermoRawFile raw=openSpectrumReader(channel)) {
				ThermoRawSpectrumReader reader=new ThermoRawSpectrumReader(raw, Duration.ofSeconds(1));
				Future<?> result=executor.submit(() -> readSpectra(reader, operation));
				Throwable failure=assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS)).getCause();
				assertTrue(failure instanceof IOException, failure.toString());
				String message=failure.getMessage();
				assertTrue(message.contains(operation), message);
				assertTrue(message.contains("file.raw"), message);
				String bounds=operation.equals("GetStripes")?"RT=all m/z=400.0 to 401.0":"RT=all timed out";
				assertTrue(message.contains(bounds), message);
				assertTrue(message.matches(".*timed out after [0-9]+ ms waiting for a response"), message);
				assertTrue(failure.getCause() instanceof StatusRuntimeException);
				assertEquals(Status.Code.CANCELLED, ((StatusRuntimeException)failure.getCause()).getStatus().getCode());
				assertTrue(cancelled.await(5, TimeUnit.SECONDS), "The server must observe cancellation of the stalled RPC");
			}
		} finally {
			executor.shutdownNow();
			if (channel!=null) channel.shutdownNow();
			server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void healthyStreamSurvivesSeveralWaitsAndAnotherStreamsTimeout() throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(false);
		ControlledSpectrumCall<Void, Spectrum> stalled=new ControlledSpectrumCall<>();
		ControlledSpectrumCall<Void, Spectrum> healthy=new ControlledSpectrumCall<>();
		channel.delegate.streamCalls.add(stalled);
		channel.delegate.streamCalls.add(healthy);
		ExecutorService executor=newStreamTestExecutor();
		try (ThermoRawFile raw=openSpectrumReader(channel)) {
			ThermoRawSpectrumReader shortWait=new ThermoRawSpectrumReader(raw, Duration.ofMillis(300));
			ThermoRawSpectrumReader longWait=new ThermoRawSpectrumReader(raw, Duration.ofMillis(750));
			Future<?> timedOut=executor.submit(() -> readSpectra(shortWait, "GetStripes"));
			stalled.awaitDemand();
			Future<List<?>> result=executor.submit(() -> readSpectra(longWait, "GetStripes"));
			for (int i=1; i<=9; i++) {
				healthy.awaitDemand();
				TimeUnit.MILLISECONDS.sleep(100);
				healthy.send(spectrum(i));
			}
			healthy.awaitDemand();
			healthy.finish(Status.OK);
			assertEquals(9, result.get(5, TimeUnit.SECONDS).size());
			assertEquals(Status.Code.OK, healthy.terminalStatus.getCode());
			assertTrue(assertThrows(ExecutionException.class, () -> timedOut.get(5, TimeUnit.SECONDS)).getCause() instanceof IOException);
		} finally {
			executor.shutdownNow();
		}
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void interruptAndReaderCloseRetainTransportCancellation(boolean interrupt) throws Exception {
		FakeManagedChannel channel=new FakeManagedChannel(true);
		ControlledSpectrumCall<Void, Spectrum> stream=new ControlledSpectrumCall<>();
		channel.delegate.streamCalls.add(stream);
		channel.streamToClose=stream;
		ThermoRawFile raw=openSpectrumReader(channel);
		ThermoRawSpectrumReader reader=new ThermoRawSpectrumReader(raw, Duration.ofSeconds(30));
		AtomicReference<Throwable> failure=new AtomicReference<>();
		AtomicBoolean interrupted=new AtomicBoolean();
		Thread worker=new Thread(() -> {
			try {
				readSpectra(reader, "GetPrecursors");
			} catch (Throwable t) {
				failure.set(t);
			} finally {
				interrupted.set(Thread.currentThread().isInterrupted());
			}
		});
		worker.setDaemon(true);
		try {
			worker.start();
			stream.awaitDemand();
			if (interrupt) {
				worker.interrupt();
			} else {
				raw.close();
			}
			worker.join(TimeUnit.SECONDS.toMillis(5));
			assertFalse(worker.isAlive());
			assertTrue(failure.get() instanceof StatusRuntimeException, String.valueOf(failure.get()));
			assertEquals(Status.Code.CANCELLED, ((StatusRuntimeException)failure.get()).getStatus().getCode());
			assertEquals(interrupt, interrupted.get());
		} finally {
			worker.interrupt();
			raw.close();
		}
	}

	private ThermoRawFile openSpectrumReader(ManagedChannel channel) throws Exception {
		ThermoRawFile raw=new ThermoRawFile();
		setField(raw, "rawPath", tmp.resolve("file.raw"));
		setField(raw, "sessionId", "session-1");
		setField(raw, "channel", channel);
		setField(raw, "stub", newBlockingStub(channel));
		return raw;
	}

	private static ExecutorService newStreamTestExecutor() {
		return Executors.newCachedThreadPool(runnable -> {
			Thread thread=new Thread(runnable);
			thread.setDaemon(true);
			return thread;
		});
	}

	private static List<?> readSpectra(ThermoRawSpectrumReader reader, String operation) throws IOException {
		if (operation.equals("GetPrecursors")) return reader.getPrecursors(-Float.MAX_VALUE, Float.MAX_VALUE);
		return reader.getStripes(new Range(400.0, 401.0), -Float.MAX_VALUE, Float.MAX_VALUE, false);
	}

	private static Spectrum spectrum(int scan) {
		return Spectrum.newBuilder().setScanNumber(scan).setRtSeconds(scan).setIsoLower(400.0).setIsoUpper(401.0).build();
	}

	private static ThermoRawServiceGrpc.ThermoRawServiceBlockingStub newBlockingStub(Channel channel) throws Exception {
		Constructor<ThermoRawServiceGrpc.ThermoRawServiceBlockingStub> ctor=ThermoRawServiceGrpc.ThermoRawServiceBlockingStub.class
				.getDeclaredConstructor(Channel.class, CallOptions.class);
		ctor.setAccessible(true);
		return ctor.newInstance(channel, CallOptions.DEFAULT);
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field field=target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static void setLauncherFuture(GrpcServerLauncher launcher) {
		try {
			Field field=ThermoServerPool.class.getDeclaredField("launcherFuture");
			field.setAccessible(true);
			field.set(null, java.util.concurrent.CompletableFuture.completedFuture(launcher));
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to set launcherFuture", e);
		}
	}

	private static final class FakeManagedChannel extends ManagedChannel {
		private final FakeChannel delegate=new FakeChannel();
		private boolean terminated;
		private boolean shutdown;
		private boolean shutdownNow;
		private final boolean firstAwaitReturnsFalse;
		private boolean awaitCalled;
		boolean shutdownCalled;
		boolean shutdownNowCalled;
		private ControlledSpectrumCall<?, ?> streamToClose;

		private FakeManagedChannel(boolean firstAwaitReturnsFalse) {
			this.firstAwaitReturnsFalse=firstAwaitReturnsFalse;
		}

		private FakeManagedChannel(boolean firstAwaitReturnsFalse, Status closeStatus) {
			this.firstAwaitReturnsFalse=firstAwaitReturnsFalse;
			this.delegate.closeStatus=closeStatus;
		}

		@Override
		public ManagedChannel shutdown() {
			shutdown=true;
			shutdownCalled=true;
			return this;
		}

		@Override
		public boolean isShutdown() {
			return shutdown;
		}

		@Override
		public boolean isTerminated() {
			return terminated;
		}

		@Override
		public ManagedChannel shutdownNow() {
			shutdownNow=true;
			shutdownNowCalled=true;
			shutdownCalled=true;
			if (streamToClose!=null) streamToClose.finish(Status.CANCELLED.withDescription("Reader closed"));
			return this;
		}

		@Override
		public boolean awaitTermination(long timeout, TimeUnit unit) {
			if (!awaitCalled&&firstAwaitReturnsFalse) {
				awaitCalled=true;
				return false;
			}
			terminated=true;
			return true;
		}

		@Override
		public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> methodDescriptor, CallOptions callOptions) {
			return delegate.newCall(methodDescriptor, callOptions);
		}

		@Override
		public String authority() {
			return "fake";
		}
	}

	private static final class FakeChannel extends Channel {
		private int closeCalls;
		private boolean closeCalledWithInterrupt;
		private int metadataCalls;
		private int rangesCalls;
		private int structureCalls;
		private Status openStatus=Status.OK;
		private Status closeStatus=Status.OK;
		private boolean includeAnalyzers=true;
		private final BlockingQueue<ControlledSpectrumCall<?, ?>> streamCalls=new LinkedBlockingQueue<>();

		@Override
		public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions) {
			String name=method.getFullMethodName();
			if (name.endsWith("/GetPrecursors")||name.endsWith("/GetStripes")) {
				ControlledSpectrumCall<?, ?> stream=streamCalls.poll();
				if (stream!=null) return (ClientCall<ReqT, RespT>)stream;
			}
			if (name.endsWith("/Open")) {
				if (!openStatus.isOk()) return FakeClientCall.failed(openStatus);
				OpenReply reply=OpenReply.newBuilder().setSessionId("session-1").build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/Close")) {
				closeCalls++;
				closeCalledWithInterrupt=Thread.currentThread().isInterrupted();
				if (!closeStatus.isOk()) {
					return FakeClientCall.failed(closeStatus);
				}
				CloseReply reply=CloseReply.newBuilder().setOk(true).build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetMetadata")) {
				metadataCalls++;
				MetadataReply reply=MetadataReply.newBuilder().putKv("instrument", "TestModel").putKv("thermo.sample.injection_volume", "3")
						.putKv("thermo.sample.instrument_method_file", "method.meth").putKv("thermo.run.expected_run_time", "75")
						.putKv("thermo.instrument_method.1.raw_text", "MS method text").putKv("thermo.tune.0.spray_voltage_positive", "2000.00")
						.putKv("instrument.software_version", "4.5.6").putKv("instrument.model", "Exploris 480")
						.putKv("acq.mass_analyzers", includeAnalyzers?" Orbitrap, Ion Trap ":"").build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetRunSummary")) {
				RunSummary reply=RunSummary.newBuilder().setGradientLengthSeconds(120.0).setTotalIonCurrent(500.0).build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetRanges")) {
				rangesCalls++;
				RangesReply reply=RangesReply.newBuilder()
						.addWindows(WindowRange.newBuilder().setLo(400.0).setHi(401.0).setAverageDutyCycleSeconds(0.1).setNumberOfMsms(2)
								.setRtStartSeconds(10.0).setRtEndSeconds(20.0))
						.addWindows(WindowRange.newBuilder().setLo(401.0).setHi(402.0).setAverageDutyCycleSeconds(0.2).setNumberOfMsms(3)
								.setRtStartSeconds(15.0).setRtEndSeconds(25.0))
						.build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetStructure")) {
				structureCalls++;
				StructureReply reply=StructureReply.newBuilder().setDataAcquisitionType("DIA").setIsStaggered(false).setPrecursorMarginSize(0.5)
						.setSampledScans(100).setSampledMs2(12).build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetMs1Tic")) {
				TicReply reply=TicReply.newBuilder().addAllRtSeconds(Arrays.asList(10.0, 20.0)).addAllTic(Arrays.asList(100.0, 200.0)).build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetScanMetadata")) {
				ScanMetadataReply reply=ScanMetadataReply.newBuilder().addProperties("Status").addValues("Instrument status Ok").addProperties("Performance")
						.addValues("Ok").build();
				return new FakeClientCall<>(List.of((RespT)reply));
			}
			if (name.endsWith("/GetPrecursors")) {
				Spectrum s1=Spectrum.newBuilder().addMz(100.0).addIntensity(10.0f).setScanNumber(2).setRtSeconds(30.0).setIsoLower(499.0).setIsoUpper(501.0)
						.setIonInjectionTimeS(0.2).setSpectrumName("s2").setRawOvFtt(123.4).build();
				Spectrum s2=Spectrum.newBuilder().addMz(101.0).addIntensity(11.0f).setScanNumber(1).setRtSeconds(10.0).setIsoLower(499.0).setIsoUpper(501.0)
						.setIonInjectionTimeS(0.1).setSpectrumName("s1").setRawOvFtt(234.5).build();
				return new FakeClientCall<>(List.of((RespT)s1, (RespT)s2));
			}
			if (name.endsWith("/GetStripes")) {
				Spectrum s1=Spectrum.newBuilder().addMz(400.5).addIntensity(-4.0f).setScanNumber(3).setRtSeconds(20.0).setIsoLower(400.0).setIsoUpper(401.0)
						.setIsoTarget(400.75).setCharge(2).setSpectrumName("f1").setPrecursorName("p1").setIonInjectionTimeS(0.3).setScanWindowLower(399.5)
						.setScanWindowUpper(401.5).setRawOvFtt(345.6).build();
				Spectrum s2=Spectrum.newBuilder().addMz(401.5).addIntensity(9.0f).setScanNumber(4).setRtSeconds(25.0).setIsoLower(401.0).setIsoUpper(402.0)
						.setIsoTarget(401.75).setCharge(2).setSpectrumName("f2").setPrecursorName("p2").setIonInjectionTimeS(0.4).setScanWindowLower(400.5)
						.setScanWindowUpper(402.5).setRawOvFtt(456.7).build();
				return new FakeClientCall<>(List.of((RespT)s1, (RespT)s2));
			}
			throw new IllegalArgumentException("Unhandled method: "+name);
		}

		@Override
		public String authority() {
			return "fake";
		}
	}

	private static final class ControlledSpectrumCall<ReqT, RespT> extends ClientCall<ReqT, RespT> {
		private final BlockingQueue<Integer> demand=new LinkedBlockingQueue<>();
		private final Context.CancellationListener cancellation=context -> finish(Contexts.statusFromCancelled(context));
		private Listener<RespT> listener;
		private Context context;
		private volatile Status terminalStatus;

		@Override
		public void start(Listener<RespT> listener, Metadata headers) {
			this.listener=listener;
			context=Context.current();
			context.addListener(cancellation, Runnable::run);
		}

		@Override
		public void request(int count) {
			demand.add(count);
		}

		private void awaitDemand() throws InterruptedException {
			assertNotNull(demand.poll(5, TimeUnit.SECONDS), "Expected the stream to request a response");
		}

		private synchronized void send(RespT response) {
			assertNull(terminalStatus);
			listener.onMessage(response);
		}

		private synchronized void finish(Status status) {
			if (terminalStatus!=null) return;
			terminalStatus=status;
			context.removeListener(cancellation);
			listener.onClose(status, new Metadata());
		}

		@Override
		public void cancel(String message, Throwable cause) {
			finish(Status.CANCELLED.withDescription(message).withCause(cause));
		}

		@Override
		public void halfClose() {
		}

		@Override
		public void sendMessage(ReqT message) {
		}
	}

	private static final class FakeClientCall<ReqT, RespT> extends ClientCall<ReqT, RespT> {
		private final List<RespT> responses;
		private final Status terminalStatus;
		private Listener<RespT> listener;
		private int requested;
		private int index;
		private boolean closed;

		private FakeClientCall(List<RespT> responses) {
			this(responses, Status.OK);
		}

		private FakeClientCall(List<RespT> responses, Status terminalStatus) {
			this.responses=responses;
			this.terminalStatus=terminalStatus;
		}

		private static <ReqT, RespT> FakeClientCall<ReqT, RespT> failed(Status status) {
			return new FakeClientCall<>(List.of(), status);
		}

		@Override
		public void start(Listener<RespT> listener, Metadata headers) {
			this.listener=listener;
			deliverIfRequested();
		}

		@Override
		public void request(int numMessages) {
			requested+=numMessages;
			deliverIfRequested();
		}

		@Override
		public void cancel(String message, Throwable cause) {
			if (!closed) {
				closed=true;
				listener.onClose(Status.CANCELLED.withDescription(message).withCause(cause), new Metadata());
			}
		}

		@Override
		public void halfClose() {
			deliverIfRequested();
		}

		@Override
		public void sendMessage(ReqT message) {
		}

		@Override
		public Attributes getAttributes() {
			return Attributes.EMPTY;
		}

		private void deliverIfRequested() {
			if (listener==null||closed) return;
			if (!terminalStatus.isOk()) {
				closed=true;
				listener.onClose(terminalStatus, new Metadata());
				return;
			}
			while (requested>0&&index<responses.size()) {
				listener.onMessage(responses.get(index++));
				requested--;
			}
			if (index>=responses.size()&&!closed) {
				closed=true;
				listener.onClose(Status.OK, new Metadata());
			}
		}
	}
}
