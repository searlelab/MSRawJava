package org.searlelab.msrawjava.io.thermo;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.searlelab.msrawjava.io.thermo.rpc.PrecursorsRequest;
import org.searlelab.msrawjava.io.thermo.rpc.ScanMetadataReply;
import org.searlelab.msrawjava.io.thermo.rpc.ScanMetadataRequest;
import org.searlelab.msrawjava.io.thermo.rpc.Session;
import org.searlelab.msrawjava.io.thermo.rpc.Spectrum;
import org.searlelab.msrawjava.io.thermo.rpc.SpectrumSummary;
import org.searlelab.msrawjava.io.thermo.rpc.SummariesReply;
import org.searlelab.msrawjava.io.thermo.rpc.StripesRequest;
import org.searlelab.msrawjava.io.utils.Pair;
import org.searlelab.msrawjava.io.utils.RawFileStructureTools;
import org.searlelab.msrawjava.logging.Logger;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.PrecursorScan;
import org.searlelab.msrawjava.model.Range;
import org.searlelab.msrawjava.model.ScanSummary;

import io.grpc.Context;
import io.grpc.Context.CancellableContext;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

class ThermoRawSpectrumReader {
	private static final String STREAM_IDLE_TIMEOUT_PROPERTY="msrawjava.thermo.streamIdleTimeoutSec";
	private static final int DEFAULT_STREAM_IDLE_TIMEOUT_SEC=300;
	private static final Duration STREAM_IDLE_TIMEOUT=readStreamIdleTimeout();
	private static final boolean STREAM_PERF=Boolean.getBoolean("msrawjava.thermo.streamPerf");
	private static final ScheduledThreadPoolExecutor IDLE_CHECKER=createIdleChecker();

	private final ThermoRawFile owner;
	private final long idleTimeoutNanos;

	ThermoRawSpectrumReader(ThermoRawFile owner) {
		this(owner, STREAM_IDLE_TIMEOUT);
	}

	ThermoRawSpectrumReader(ThermoRawFile owner, Duration idleTimeout) {
		this.owner=owner;
		this.idleTimeoutNanos=idleTimeout.toNanos();
	}

	ArrayList<PrecursorScan> getPrecursors(float rtStart, float rtEnd) throws IOException {
		PrecursorsRequest req=PrecursorsRequest.newBuilder().setSessionId(owner.sessionId()).setRtMin(rtStart/60f).setRtMax(rtEnd/60f).setProfile(false)
				.build();

		ArrayList<PrecursorScan> out=new ArrayList<>();
		readSpectra("GetPrecursors", rtStart, rtEnd, null, () -> owner.stub().getPrecursors(req), s -> {
			double rawOvFtT=s.getRawOvFtt();
			double[] mz=new double[s.getMzCount()];
			for (int i=0; i<mz.length; i++) {
				mz[i]=s.getMz(i);
			}
			float[] intensity=new float[s.getIntensityCount()];
			for (int i=0; i<intensity.length; i++) {
				intensity[i]=s.getIntensity(i);
			}

			String spectrumName=buildDefaultSpectrumName(s.getScanNumber());
			out.add(new PrecursorScan(spectrumName, s.getScanNumber(), (float)s.getRtSeconds(), 0, s.getIsoLower(), s.getIsoUpper(),
					(float)s.getIonInjectionTimeS(), mz, intensity, null));
			consumePendingThermoSpectrumFields(rawOvFtT);
		});
		out.sort(Comparator.comparingDouble(PrecursorScan::getScanStartTime));
		return out;
	}

	ArrayList<FragmentScan> getStripes(Range targetMzRange, float minRT, float maxRT, boolean sqrt) throws IOException {
		if (owner.shouldDetermineStructureBeforeSpectrumExtraction()) {
			owner.ensureStructureDetermined();
		}
		StripesRequest req=StripesRequest.newBuilder().setSessionId(owner.sessionId()).setRtMin(minRT/60f).setRtMax(maxRT/60f)
				.setMzLo(targetMzRange.getStart()).setMzHi(targetMzRange.getStop()).setProfile(false).build();

		ArrayList<FragmentScan> out=new ArrayList<>();
		readSpectra("GetStripes", minRT, maxRT, targetMzRange, () -> owner.stub().getStripes(req), s -> {
			double rawOvFtT=s.getRawOvFtt();
			double[] mz=new double[s.getMzCount()];
			for (int i=0; i<mz.length; i++) {
				mz[i]=s.getMz(i);
			}
			float[] intensity=new float[s.getIntensityCount()];
			for (int i=0; i<intensity.length; i++) {
				float v=s.getIntensity(i);
				intensity[i]=sqrt?(float)Math.sqrt(Math.max(0f, v)):v;
			}
			double isolationWindowTarget=getIsolationWindowTarget(s);
			double precursorMz=isolationWindowTarget;
			String spectrumName=buildDefaultSpectrumName(s.getScanNumber());
			Range trimmed=RawFileStructureTools.trimRange(new Range(s.getIsoLower(), s.getIsoUpper()), owner.getPrecursorMarginSize());
			out.add(new FragmentScan(spectrumName, s.getPrecursorName(), s.getScanNumber(), precursorMz, (float)s.getRtSeconds(), 0,
					(float)s.getIonInjectionTimeS(), trimmed.getStart(), isolationWindowTarget, trimmed.getStop(), mz, intensity, null, (byte)s.getCharge(),
					s.getScanWindowLower(), s.getScanWindowUpper()));
			consumePendingThermoSpectrumFields(rawOvFtT);
		});
		out.sort(Comparator.comparingDouble(FragmentScan::getScanStartTime));
		return out;
	}

	ArrayList<FragmentScan> getStripes(double targetMz, float minRT, float maxRT, boolean sqrt) throws IOException {
		double half=1e-4;
		return getStripes(new Range(targetMz-half, targetMz+half), minRT, maxRT, sqrt);
	}

	ArrayList<ScanSummary> getScanSummaries(float minRT, float maxRT) throws IOException {
		owner.ensureStructureDetermined();
		Session req=Session.newBuilder().setSessionId(owner.sessionId()).build();
		SummariesReply reply=owner.stub().getScanSummaries(req);
		ArrayList<ScanSummary> out=new ArrayList<>(reply.getSummariesCount());
		for (SpectrumSummary s : reply.getSummariesList()) {
			double rawOvFtT=s.getRawOvFtt();
			boolean precursor=s.getMsLevel()==1;
			String spectrumName=buildDefaultSpectrumName(s.getScanNumber());
			Range window=precursor?new Range(s.getIsoLower(), s.getIsoUpper())
					:RawFileStructureTools.trimRange(new Range(s.getIsoLower(), s.getIsoUpper()), owner.getPrecursorMarginSize());
			out.add(new ScanSummary(spectrumName, s.getScanNumber(), (float)s.getRtSeconds(), 0, (float)s.getTic(),
					precursor?-1.0:getIsolationWindowTarget(s), precursor, (float)s.getIonInjectionTimeS(), window.getStart(), window.getStop(),
					s.getScanWindowLower(), s.getScanWindowUpper(), (byte)s.getCharge()));
			consumePendingThermoSpectrumFields(rawOvFtT);
		}
		out.sort(Comparator.comparingDouble(ScanSummary::getScanStartTime));
		return out;
	}

	Pair<String[], String[]> getScanMetadata(ScanSummary summary) {
		if (summary==null||owner.stub()==null||owner.sessionId()==null) return emptyScanMetadata();
		try {
			ScanMetadataRequest req=ScanMetadataRequest.newBuilder().setSessionId(owner.sessionId()).setScanNumber(summary.getSpectrumIndex()).build();
			ScanMetadataReply reply=owner.stub().getScanMetadata(req);
			int n=Math.min(reply.getPropertiesCount(), reply.getValuesCount());
			String[] properties=new String[n];
			String[] values=new String[n];
			for (int i=0; i<n; i++) {
				properties[i]=reply.getProperties(i);
				values[i]=reply.getValues(i);
			}
			return new Pair<>(properties, values);
		} catch (Exception e) {
			return emptyScanMetadata();
		}
	}

	AcquiredSpectrum getSpectrum(ScanSummary summary) throws IOException {
		if (summary==null) return null;
		float rt=summary.getScanStartTime();
		float delta=1.0f;
		if (summary.isPrecursor()) {
			ArrayList<PrecursorScan> scans=getPrecursors(rt-delta, rt+delta);
			for (PrecursorScan scan : scans) {
				if (scan.getSpectrumIndex()==summary.getSpectrumIndex()) return scan;
			}
			return scans.isEmpty()?null:scans.get(0);
		}
		Range range=new Range((float)summary.getIsolationWindowLower(), (float)summary.getIsolationWindowUpper());
		ArrayList<FragmentScan> scans=getStripes(range, rt-delta, rt+delta, false);
		for (FragmentScan scan : scans) {
			if (scan.getSpectrumIndex()==summary.getSpectrumIndex()) return scan;
		}
		return scans.isEmpty()?null:scans.get(0);
	}

	private void readSpectra(String operation, float startRt, float endRt, Range mzRange, Supplier<Iterator<Spectrum>> openStream,
			Consumer<Spectrum> decode) throws IOException {
		long checkInterval=Math.min(TimeUnit.SECONDS.toNanos(1), Math.max(1, idleTimeoutNanos/4));
		try (CancellableContext context=Context.current().withCancellation()) {
			StreamIdleCheck idleCheck=new StreamIdleCheck(context, idleTimeoutNanos);
			ScheduledFuture<?> check=IDLE_CHECKER.scheduleWithFixedDelay(idleCheck::cancelIfIdle, checkInterval, checkInterval, TimeUnit.NANOSECONDS);
			Context previous=context.attach();
			try {
				Iterator<Spectrum> stream=openStream.get();
				while (idleCheck.awaitResponse(stream)) {
					decode.accept(stream.next());
				}
				if (STREAM_PERF) {
					Logger.timelessLogLine("THERMO_STREAM "+describeRead(operation, startRt, endRt, mzRange)
							+" longestWaitMs="+TimeUnit.NANOSECONDS.toMillis(idleCheck.longestWaitNanos));
				}
			} catch (StatusRuntimeException e) {
				Throwable cause=context.cancellationCause();
				if (e.getStatus().getCode()==Status.Code.CANCELLED&&cause instanceof StreamIdleTimeout&&e.getStatus().getCause()==cause) {
					throw new IOException("Thermo "+describeRead(operation, startRt, endRt, mzRange)+" timed out after "
							+TimeUnit.NANOSECONDS.toMillis(((StreamIdleTimeout)cause).elapsedNanos)+" ms waiting for a response", e);
				}
				throw e;
			} finally {
				check.cancel(false);
				context.detach(previous);
			}
		}
	}

	private String describeRead(String operation, float startRt, float endRt, Range mzRange) {
		String rt=startRt==-Float.MAX_VALUE&&endRt==Float.MAX_VALUE?"all":
				(startRt==-Float.MAX_VALUE?"unbounded":Float.toString(startRt))+" to "+(endRt==Float.MAX_VALUE?"unbounded":Float.toString(endRt))+" s";
		return operation+" file="+owner.getFile()+" RT="+rt+(mzRange==null?"":" m/z="+mzRange);
	}

	private static Duration readStreamIdleTimeout() {
		String configured=System.getProperty(STREAM_IDLE_TIMEOUT_PROPERTY);
		if (configured!=null) {
			try {
				int seconds=Integer.parseInt(configured);
				if (seconds>0) return Duration.ofSeconds(seconds);
			} catch (NumberFormatException ignored) {
			}
			Logger.errorLine("Expected positive whole seconds for "+STREAM_IDLE_TIMEOUT_PROPERTY+". Using "+DEFAULT_STREAM_IDLE_TIMEOUT_SEC+".");
		}
		return Duration.ofSeconds(DEFAULT_STREAM_IDLE_TIMEOUT_SEC);
	}

	private static ScheduledThreadPoolExecutor createIdleChecker() {
		ScheduledThreadPoolExecutor executor=new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread=new Thread(runnable, "Thermo stream idle checker");
			thread.setDaemon(true);
			return thread;
		});
		executor.setRemoveOnCancelPolicy(true);
		return executor;
	}

	private static final class StreamIdleCheck {
		private final CancellableContext context;
		private final long timeoutNanos;
		private long nextWait;
		private long pendingWait;
		private long startedAt;
		private long longestWaitNanos;

		private StreamIdleCheck(CancellableContext context, long timeoutNanos) {
			this.context=context;
			this.timeoutNanos=timeoutNanos;
		}

		private boolean awaitResponse(Iterator<Spectrum> stream) {
			long wait=beginWait();
			try {
				return stream.hasNext();
			} finally {
				endWait(wait);
			}
		}

		private synchronized long beginWait() {
			startedAt=System.nanoTime();
			pendingWait=++nextWait;
			return pendingWait;
		}

		private synchronized void endWait(long wait) {
			if (pendingWait==wait) {
				pendingWait=0;
				longestWaitNanos=Math.max(longestWaitNanos, System.nanoTime()-startedAt);
			}
		}

		private synchronized void cancelIfIdle() {
			if (pendingWait==0) return;
			long elapsed=System.nanoTime()-startedAt;
			if (elapsed>=timeoutNanos) {
				// Claim this wait under the same lock that retires or starts a wait.
				pendingWait=0;
				context.cancel(new StreamIdleTimeout(elapsed));
			}
		}
	}

	private static final class StreamIdleTimeout extends RuntimeException {
		private static final long serialVersionUID=1L;
		private final long elapsedNanos;

		private StreamIdleTimeout(long elapsedNanos) {
			this.elapsedNanos=elapsedNanos;
		}
	}

	static double getIsolationWindowTarget(Spectrum s) {
		double target=s.getIsoTarget();
		if (target>0.0&&Double.isFinite(target)) return target;
		return (s.getIsoLower()+s.getIsoUpper())/2.0;
	}

	static double getIsolationWindowTarget(SpectrumSummary s) {
		double target=s.getIsoTarget();
		if (target>0.0&&Double.isFinite(target)) return target;
		return (s.getIsoLower()+s.getIsoUpper())/2.0;
	}

	static void consumePendingThermoSpectrumFields(double rawOvFtT) {
		// Transport-only for now. This verifies the Java client can read RawOvFtT
		// without changing the shared spectrum model until the fields have a defined downstream use.
		if (rawOvFtT==Double.NEGATIVE_INFINITY) {
			throw new IllegalStateException("Unreachable Thermo metadata sentinel");
		}
	}

	static Pair<String[], String[]> emptyScanMetadata() {
		return new Pair<>(new String[0], new String[0]);
	}

	static String buildDefaultSpectrumName(int scanNumber) {
		return "scan="+scanNumber;
	}
}
