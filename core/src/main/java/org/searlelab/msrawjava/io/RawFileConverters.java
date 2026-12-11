package org.searlelab.msrawjava.io;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.Date;

import org.searlelab.msrawjava.API;
import org.searlelab.msrawjava.algorithms.CycleAssembler;
import org.searlelab.msrawjava.algorithms.StaggeredDemultiplexer;
import org.searlelab.msrawjava.algorithms.demux.DemuxConfig;
import org.searlelab.msrawjava.io.encyclopedia.EncyclopeDIAFile;
import org.searlelab.msrawjava.io.mzml.InstrumentComponent;
import org.searlelab.msrawjava.io.mzml.InstrumentId;
import org.searlelab.msrawjava.io.mzml.MzmlFile;
import org.searlelab.msrawjava.io.thermo.ThermoRawFile;
import org.searlelab.msrawjava.io.tims.BrukerTIMSFile;
import org.searlelab.msrawjava.io.tims.TIMSPeakPicker;
import org.searlelab.msrawjava.logging.Logger;
import org.searlelab.msrawjava.logging.ProgressIndicator;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.DemultiplexedFragmentScan;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.MassTolerance;
import org.searlelab.msrawjava.model.PeakInterface;
import org.searlelab.msrawjava.model.PeakWithIMS;
import org.searlelab.msrawjava.model.PPMMassTolerance;
import org.searlelab.msrawjava.model.PrecursorScan;
import org.searlelab.msrawjava.model.Range;
import org.searlelab.msrawjava.model.WindowData;
import org.searlelab.msrawjava.threading.ProcessingThreadPool;

import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.Multimap;

/**
 * RawFileConverters reads raw files using native readers, normalizes spectra and metadata into the shared model, and
 * directs output to the chosen writer (mzML, MGF, or EncyclopeDIA).
 */
public class RawFileConverters {
	private static final int NUMBER_OF_REPORTING_SECTIONS=100;
	private static final int MZML_STREAM_BATCH_SIZE=512;
	private static final int MZML_PROGRESS_UPDATE_INTERVAL=1024;

	/**
	 * Reads a Thermo RAW, batches spectra over time, attaches metadata and DIA ranges, streams MS1/MS2 to the chosen
	 * writer, and saves the file.
	 */
	public static boolean writeThermo(ProcessingThreadPool pool, Path rawFilePath, Path outputDirPath, ConversionParameters params, ProgressIndicator progress)
			throws Exception {
		ThermoRawFile rawFile=new ThermoRawFile();

		rawFile.openFile(rawFilePath);
		return writeStandardInternal(pool, rawFile, outputDirPath, ConversionSettings.fromLegacy(params), progress);
	}

	@API(status = API.Status.DEPRECATED, since = "v26.7.31")
	public static boolean writeStandard(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionParameters params,
			ProgressIndicator progress) throws Exception {
		return writeStandardInternal(pool, rawFile, outputDirPath, ConversionSettings.fromLegacy(params), progress);
	}

	static boolean writeStandardInternal(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress) throws Exception {
		return writeStandardInternal(pool, rawFile, outputDirPath, params, progress, true);
	}

	static boolean writeStandardInternal(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress, boolean closeSource) throws Exception {
		OutputSpectrumFile outFile=params.getOutType().getOutputSpectrumFile();
		ExecutorService writer=null;

		try {
			String originalFileName=rawFile.getFile().getName();
			progress.update("Started converting "+originalFileName+"...", 0.0f);
			long startTime=System.currentTimeMillis();

			outFile.addMetadata(rawFile.getMetadata());
			writeConversionParameterMetadata(outFile, params);
			setSourceFile(outFile, rawFile, originalFileName, rawFile.getFile().getAbsolutePath());
			outFile.setRanges(new HashMap<Range, WindowData>(rawFile.getRanges()));
			applyStructuredMetadata(rawFile, outFile);

			if (rawFile instanceof MzmlFile) {
				return writeStandardMzmlFastPath((MzmlFile)rawFile, outFile, outputDirPath, params, progress, originalFileName, startTime);
			}

			writer=Executors.newSingleThreadExecutor(namedFactory("sqlite-writer"));
			ArrayDeque<CompletableFuture<Void>> writeFutures=new ArrayDeque<>();
			AtomicReference<Throwable> firstWriteError=new AtomicReference<>();
			final ExecutorService writerRef=writer;
			final ArrayDeque<CompletableFuture<Void>> writeFuturesRef=writeFutures;
			final AtomicReference<Throwable> firstWriteErrorRef=firstWriteError;

			float gradientLength=rawFile.getGradientLength();
			int sections=NUMBER_OF_REPORTING_SECTIONS;
			float start=0.0f;
			float sectionTime=gradientLength/sections;
			double totalPrecursorTic=0.0;
			Set<Integer> emittedPrecursorIndices=new HashSet<>();
			Set<Integer> emittedFragmentIndices=new HashSet<>();
			for (int i=0; i<sections; i++) {
				boolean lastSection=i==sections-1;
				float stop=lastSection?Float.MAX_VALUE:start+sectionTime;
				float queryStop=sectionQueryStop(stop, lastSection);

				ArrayList<PrecursorScan> ms1s=rawFile.getPrecursors(start, queryStop);
				retainUnemitted(ms1s, emittedPrecursorIndices);
				totalPrecursorTic+=sumTic(ms1s);
				if (progress.isCanceled()) return false;
				ArrayList<FragmentScan> ms2s=rawFile.getStripes(new Range(0.0f, Float.MAX_VALUE), start, queryStop, false);
				retainUnemitted(ms2s, emittedFragmentIndices);
				if (progress.isCanceled()) return false;

				submitWrite(outFile, ms1s, ms2s, writerRef, writeFuturesRef, firstWriteErrorRef);

				float totalProgress=(i+1)/(float)(sections+NUMBER_OF_REPORTING_SECTIONS/20f); // only go up to 95%	
				progress.update("Found "+ms1s.size()+" MS1s and "+ms2s.size()+" MS2s in range: "+String.format("%.1f", start/60f)+" to "
						+String.format("%.1f", (start+sectionTime)/60f)+" minutes", totalProgress);

				drainWriteFutures(writeFuturesRef, 1, firstWriteErrorRef);

				start=stop;
				if (progress.isCanceled()) return false;
			}

			drainWriteFutures(writeFuturesRef, 0, firstWriteErrorRef);
			writerRef.shutdown();
			writerRef.awaitTermination(365, TimeUnit.DAYS);
			try {
				CompletableFuture.allOf(writeFuturesRef.toArray(new CompletableFuture[0])).join();
			} catch (CompletionException ce) {
				Throwable error=firstWriteErrorRef.get();
				if (error instanceof Exception) {
					throw (Exception)error;
				}
				throw new Exception(error);
			} finally {
				if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
					writer.shutdownNow();
				}
			}

			Path outputPath=params.getOutputFilePathOverride();
			if (outputPath==null) {
				outputPath=params.getOutType().getOutputFilePath(outputDirPath, originalFileName);
			}
			writeTotalPrecursorTicMetadata(outFile, totalPrecursorTic);
			outFile.saveAsFile(outputPath.toFile());
			outFile.close();

			String message="Total conversion took "+(System.currentTimeMillis()-startTime)/1000f+" seconds.";
			Logger.logLine(message);
			progress.update(message);
			progress.update("Finished converting "+originalFileName+"!", 1.0f);
			return true;

		} finally {
			if (closeSource) rawFile.close();
			outFile.close();
			if (writer!=null) {
				try {
					writer.shutdownNow();
				} catch (Throwable t) {
					Logger.errorException(t);
				}
			}
		}
	}

	@API(status = API.Status.DEPRECATED, since = "v26.7.31")
	public static boolean writeDemux(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionParameters params,
			ProgressIndicator progress) throws Exception {
		return writeDemuxInternal(pool, rawFile, outputDirPath, ConversionSettings.fromLegacy(params), progress);
	}

	static boolean writeDemuxInternal(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress) throws Exception {
		return writeDemuxInternal(pool, rawFile, outputDirPath, params, progress, true);
	}

	static boolean writeDemuxInternal(ProcessingThreadPool pool, StripeFileInterface rawFile, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress, boolean closeSource) throws Exception {
		OutputSpectrumFile outFile=params.getOutType().getOutputSpectrumFile();

		ExecutorService writer=null;
		try {
			String originalFileName=rawFile.getOriginalFileName();
			progress.update("Started converting "+originalFileName+"...", 0.0f);
			long startTime=System.currentTimeMillis();

			Map<Range, WindowData> ranges=rawFile.getRanges();

			outFile.addMetadata(rawFile.getMetadata());
			writeConversionParameterMetadata(outFile, params);
			setSourceFile(outFile, rawFile, originalFileName, rawFile.getFile().getAbsolutePath());
			applyStructuredMetadata(rawFile, outFile);

			ArrayList<Range> acquiredWindows=new ArrayList<>(ranges.keySet());
			acquiredWindows.sort(null);

			DemuxConfig demuxConfig=params.getDemuxConfig()==null?new DemuxConfig():params.getDemuxConfig();
			MassTolerance tolerance=params.getDemuxTolerance();
			StaggeredDemultiplexer demultiplexer=new StaggeredDemultiplexer(acquiredWindows, tolerance, demuxConfig);

			// Track per-sub-window retention times to compute ranges after demultiplexing
			HashMap<Range, ArrayList<Float>> subWindowRTs=new HashMap<>();

			CycleAssembler assembler=new CycleAssembler(acquiredWindows);
			ArrayDeque<ArrayList<FragmentScan>> last5=new ArrayDeque<>(5);
			ArrayDeque<Future<ArrayList<DemultiplexedFragmentScan>>> demuxQueue=new ArrayDeque<>();
			ExecutorService compute=pool.computePool();
			int workers=getWorkerCount(compute);
			int maxInflight=Math.max(1, workers*2);
			writer=Executors.newSingleThreadExecutor(namedFactory("demux-writer"));
			ArrayDeque<CompletableFuture<Void>> writeFutures=new ArrayDeque<>();
			AtomicReference<Throwable> firstWriteError=new AtomicReference<>();
			final ExecutorService writerRef=writer;
			final ArrayDeque<CompletableFuture<Void>> writeFuturesRef=writeFutures;
			final AtomicReference<Throwable> firstWriteErrorRef=firstWriteError;

			final Consumer<ArrayList<DemultiplexedFragmentScan>> publishDemuxedCycle=(cycleDemuxed) -> {
				if (cycleDemuxed!=null&&!cycleDemuxed.isEmpty()) {
					// Track retention times per sub-window for computing ranges later
					for (DemultiplexedFragmentScan fs : cycleDemuxed) {
						Range subRange=fs.getPrecursorRange();
						subWindowRTs.computeIfAbsent(subRange, k -> new ArrayList<>()).add(fs.getScanStartTime());
					}
					submitWrite(outFile, new ArrayList<PrecursorScan>(), new ArrayList<FragmentScan>(cycleDemuxed), writerRef, writeFuturesRef,
							firstWriteErrorRef);
				}
			};

			// Read in coarse time sections (unchanged), but use them only for:
			// 1) Progress reporting and MS1 publishing
			// 2) Feeding MS2 scans to the cycle assembler
			final int sections=NUMBER_OF_REPORTING_SECTIONS;
			final float gradientLength=rawFile.getGradientLength();
			float start=0f;
			final float sectionTime=gradientLength/sections;
			int currentScanNumber=1;
			double totalPrecursorTic=0.0;
			Set<Integer> emittedPrecursorIndices=new HashSet<>();
			Set<Integer> emittedFragmentIndices=new HashSet<>();

			for (int i=0; i<sections; i++) {
				boolean lastSection=i==sections-1;
				float stop=lastSection?Float.MAX_VALUE:start+sectionTime;
				float queryStop=sectionQueryStop(stop, lastSection);

				// Publish MS1s as-is (unchanged semantics)
				ArrayList<PrecursorScan> ms1s=rawFile.getPrecursors(start, queryStop);
				retainUnemitted(ms1s, emittedPrecursorIndices);
				totalPrecursorTic+=sumTic(ms1s);
				if (progress.isCanceled()) return false;

				// Gather MS2s for cycle assembly (don’t directly publish them)
				ArrayList<FragmentScan> ms2s=rawFile.getStripes(new Range(0.0f, Float.MAX_VALUE), start, queryStop, false);
				retainUnemitted(ms2s, emittedFragmentIndices);
				if (progress.isCanceled()) return false;

				// Feed MS2 scans into the cycle assembler in arrival order
				for (FragmentScan fs : ms2s) {
					assembler.add(fs);

					// Every time we complete one or more cycles, process them
					ArrayList<ArrayList<FragmentScan>> finished=assembler.drainCompleted();
					for (ArrayList<FragmentScan> cycle : finished) {
						last5.addLast(cycle);
						if (last5.size()>5) last5.removeFirst();

						if (last5.size()==5) {
							// Prepare inputs in order: M2, M1, C0, P1, P2
							ArrayList<FragmentScan> cM2=last5.stream().skip(0).findFirst().get();
							ArrayList<FragmentScan> cM1=last5.stream().skip(1).findFirst().get();
							ArrayList<FragmentScan> center=last5.stream().skip(2).findFirst().get();
							ArrayList<FragmentScan> cP1=last5.stream().skip(3).findFirst().get();
							ArrayList<FragmentScan> cP2=last5.stream().skip(4).findFirst().get();

							int baseScanNumber=currentScanNumber;
							currentScanNumber=currentScanNumber+2*cM1.size(); // split each window in two
							demuxQueue.addLast(compute.submit(() -> demultiplexer.demultiplex(cM2, cM1, center, cP1, cP2, baseScanNumber)));

							// Remove the oldest cycle (we just published it), keep the last 4
							last5.removeFirst();
						}
					}
				}

				// Publish the MS1s for this section (as before)
				submitWrite(outFile, ms1s, new ArrayList<FragmentScan>(), writerRef, writeFuturesRef, firstWriteErrorRef);

				float totalProgress=(i+1)/(float)(sections+NUMBER_OF_REPORTING_SECTIONS/20f); // only go up to 95%	
				progress.update("Processed "+String.format("%.1f–%.1f", start/60f, Math.min(stop, start+sectionTime)/60f)+" min: "+ms1s.size()+" MS1, "
						+ms2s.size()+" MS2", totalProgress);

				while (demuxQueue.size()>maxInflight) {
					ArrayList<DemultiplexedFragmentScan> demuxed=getDemuxResult(demuxQueue.removeFirst());
					publishDemuxedCycle.accept(demuxed);
				}
				drainWriteFutures(writeFuturesRef, maxInflight, firstWriteErrorRef);

				start=stop;
				if (progress.isCanceled()) return false;
			}

			// End-of-file flush:
			// 1) Close any partial cycle the assembler was holding.
			assembler.flushPartial();
			ArrayList<ArrayList<FragmentScan>> tailFinished=assembler.drainCompleted();
			for (ArrayList<FragmentScan> cycle : tailFinished) {
				last5.addLast(cycle);
				if (last5.size()>5) last5.removeFirst();

				if (last5.size()==5) {
					ArrayList<FragmentScan> cM2=last5.stream().skip(0).findFirst().get();
					ArrayList<FragmentScan> cM1=last5.stream().skip(1).findFirst().get();
					ArrayList<FragmentScan> center=last5.stream().skip(2).findFirst().get();
					ArrayList<FragmentScan> cP1=last5.stream().skip(3).findFirst().get();
					ArrayList<FragmentScan> cP2=last5.stream().skip(4).findFirst().get();

					// only flush if it's a full cycle
					if (cM2.size()==cM1.size()&&cM2.size()==cP1.size()&&cM2.size()==cP2.size()) {
						int baseScanNumber=currentScanNumber;
						currentScanNumber=currentScanNumber+2*cM1.size();
						demuxQueue.addLast(compute.submit(() -> demultiplexer.demultiplex(cM2, cM1, center, cP1, cP2, baseScanNumber)));
						last5.removeFirst();
					}
				}
			}

			while (!demuxQueue.isEmpty()) {
				ArrayList<DemultiplexedFragmentScan> demuxed=getDemuxResult(demuxQueue.removeFirst());
				publishDemuxedCycle.accept(demuxed);
			}
			drainWriteFutures(writeFuturesRef, 0, firstWriteErrorRef);

			writerRef.shutdown();
			writerRef.awaitTermination(365, TimeUnit.DAYS);
			try {
				CompletableFuture.allOf(writeFuturesRef.toArray(new CompletableFuture[0])).join();
			} catch (CompletionException ce) {
				Throwable error=firstWriteErrorRef.get();
				if (error instanceof Exception) {
					throw (Exception)error;
				}
				throw new Exception(error);
			} finally {
				if (!writerRef.awaitTermination(30, TimeUnit.SECONDS)) {
					writerRef.shutdownNow();
				}
			}

			// Build output ranges from demultiplexed sub-windows using observed data
			HashMap<Range, WindowData> demuxRanges=new HashMap<>();
			for (Map.Entry<Range, ArrayList<Float>> entry : subWindowRTs.entrySet()) {
				Range subRange=entry.getKey();
				ArrayList<Float> rts=entry.getValue();
				Collections.sort(rts);

				int numberOfMSMS=rts.size();
				float averageDutyCycle=0f;
				if (rts.size()>=2) {
					float totalDelta=rts.get(rts.size()-1)-rts.get(0);
					averageDutyCycle=totalDelta/(rts.size()-1);
				}

				Optional<Range> rtRange=Optional.of(new Range(rts.get(0), rts.get(rts.size()-1)));

				// Carry over ion mobility range from an original acquired window that contains this sub-window
				Optional<Range> ionMobilityRange=Optional.empty();
				for (Map.Entry<Range, WindowData> re : ranges.entrySet()) {
					if (re.getKey().contains(subRange.getMiddle())&&re.getValue().getIonMobilityRange().isPresent()) {
						ionMobilityRange=re.getValue().getIonMobilityRange();
						break;
					}
				}

				demuxRanges.put(subRange, new WindowData(averageDutyCycle, numberOfMSMS, ionMobilityRange, rtRange));
			}
			outFile.setRanges(demuxRanges);
			writeTotalPrecursorTicMetadata(outFile, totalPrecursorTic);

			// Save & close
			Path outputPath=params.getOutputFilePathOverride();
			if (outputPath==null) {
				outputPath=params.getOutType().getOutputFilePath(outputDirPath, originalFileName);
			}
			outFile.saveAsFile(outputPath.toFile());
			outFile.close();

			String message="Total conversion took "+(System.currentTimeMillis()-startTime)/1000f+" seconds.";
			Logger.logLine(message);
			progress.update(message);
			progress.update("Finished converting "+originalFileName+"!", 1.0f);
			return true;

		} finally {
			if (closeSource) {
				try {
					rawFile.close();
				} catch (Throwable t) {
					Logger.errorException(t);
				}
			}
			try {
				outFile.close();
			} catch (Throwable t) {
				Logger.errorException(t);
			}
			if (writer!=null) {
				try {
					writer.shutdownNow();
				} catch (Throwable t) {
					Logger.errorException(t);
				}
			}
		}
	}

	@API(status = API.Status.DEPRECATED, since = "v26.7.31")
	public static boolean writeTims(ProcessingThreadPool pool, Path timsFilePath, Path outputDirPath, ConversionParameters params, ProgressIndicator progress)
			throws Exception {
		return writeTimsInternal(pool, timsFilePath, outputDirPath, ConversionSettings.fromLegacy(params), progress);
	}

	static boolean writeTimsInternal(ProcessingThreadPool pool, Path timsFilePath, Path outputDirPath, ConversionSettings params, ProgressIndicator progress)
			throws Exception {
		try (BrukerTIMSFile timsFile=new BrukerTIMSFile()) {
			timsFile.openFile(timsFilePath, params.getTimsStagingDirectory());
			return writeOpenedTims(pool, timsFilePath, outputDirPath, params, progress, timsFile);
		}
	}

	private static boolean writeOpenedTims(ProcessingThreadPool pool, Path timsFilePath, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress, BrukerTIMSFile timsFile) throws Exception {
		float minimumMS1Intensity=params.getMinimumMS1Intensity();
		float minimumMS2Intensity=params.getMinimumMS2Intensity();
		if (params.getPrecursorMarginSize().isPresent()) {
			timsFile.setPrecursorMarginSize(params.getPrecursorMarginSize().get());
		}
		if (params.getDemultiplex().orElse(false)&&timsFile.getPrecursorMarginSize()!=0.0) {
			throw new IllegalArgumentException("--demux true cannot be used with --precursorMarginSize "+timsFile.getPrecursorMarginSize()
					+". Use staggered demultiplexing or precursor margins, not both.");
		}

		String originalFileName=timsFilePath.getFileName().toString();
		progress.update("Started converting "+originalFileName+"...", 0.0f);
		long startTime=System.currentTimeMillis();

		OutputSpectrumFile outFile=params.getOutType().getOutputSpectrumFile();

		ExecutorService computePool=pool.computePool();
		ExecutorService writer=Executors.newSingleThreadExecutor(namedFactory("sqlite-writer"));

		List<CompletableFuture<Void>> writeFutures=new ArrayList<>();
		AtomicReference<Throwable> firstWriteError=new AtomicReference<>();

		try {
			outFile.setRanges(new HashMap<Range, WindowData>(timsFile.getRanges()));
			outFile.addMetadata(timsFile.getMetadata());
			writeConversionParameterMetadata(outFile, params);
			setSourceFile(outFile, timsFile, originalFileName, timsFilePath.toString());
			applyStructuredMetadata(timsFile, outFile);

			int scanNumber=1;
			float gradientLength=timsFile.getGradientLength();
			int sections=NUMBER_OF_REPORTING_SECTIONS;
			float start=0.0f;
			float sectionTime=gradientLength/sections;
			double totalPrecursorTic=0.0;

			for (int i=0; i<sections; i++) {
				if (progress.isCanceled()) return false;
				boolean lastSection=i==sections-1;
				float stop=lastSection?Float.MAX_VALUE:start+sectionTime;
				float queryStop=sectionQueryStop(stop, lastSection);

				ArrayList<PrecursorScan> ms1s=timsFile.getPrecursors(start, queryStop);
				if (progress.isCanceled()) return false;
				ArrayList<FragmentScan> ms2s=timsFile.getStripes(new Range(0.0f, Float.MAX_VALUE), start, queryStop, false);
				if (progress.isCanceled()) return false;

				// Pre-allocate scan numbers (missing scans are OK)
				final int baseMs1Scan=scanNumber;
				scanNumber+=ms1s.size();
				final int baseMs2Scan=scanNumber;
				scanNumber+=ms2s.size();

				// Submit MS1 tasks
				ArrayList<Future<PrecursorScan>> ms1Futures=new ArrayList<>(ms1s.size());
				for (int j=0; j<ms1s.size(); j++) {
					final int idx=j;
					final int sn=baseMs1Scan+j;
					ms1Futures.add(computePool.submit(() -> {
						ArrayList<PeakInterface> peaks=ms1s.get(idx).getPeaks(minimumMS1Intensity);
						ArrayList<PeakWithIMS> imsPeaks=asImsPeaks(peaks);
						if (imsPeaks!=null&&!imsPeaks.isEmpty()) {
							imsPeaks=TIMSPeakPicker.peakPickAcrossIMS(imsPeaks);
							return withBrukerMergedSpectrumName(ms1s.get(idx).rebuild(sn, imsPeaks)); // never null for MS1
						}
						Collections.sort(peaks);
						return withBrukerMergedSpectrumName(ms1s.get(idx).rebuild(sn, peaks));
					}));
				}

				// Submit MS2 tasks
				ArrayList<Future<FragmentScan>> ms2Futures=new ArrayList<>(ms2s.size());
				for (int j=0; j<ms2s.size(); j++) {
					final int idx=j;
					final int sn=baseMs2Scan+j;
					ms2Futures.add(computePool.submit(() -> {
						ArrayList<PeakInterface> peaks=ms2s.get(idx).getPeaks(minimumMS2Intensity);
						ArrayList<PeakWithIMS> imsPeaks=asImsPeaks(peaks);
						if (imsPeaks!=null&&!imsPeaks.isEmpty()) {
							imsPeaks=TIMSPeakPicker.peakPickAcrossIMS(imsPeaks);
							if (timsFile.isPASEFDDA()&&imsPeaks.isEmpty()) return null; // don't worry about scan gaps
							return withBrukerMergedSpectrumName(ms2s.get(idx).rebuild(sn, imsPeaks));
						}

						if (timsFile.isPASEFDDA()&&peaks.isEmpty()) return null;
						return withBrukerMergedSpectrumName(ms2s.get(idx).rebuild(sn, peaks));
					}));
				}
				if (progress.isCanceled()) return false;

				// Collect results (join compute here)
				ArrayList<PrecursorScan> sortedMS1s=new ArrayList<>(ms1s.size());
				for (Future<PrecursorScan> f : ms1Futures) {
					PrecursorScan ps=getOrNull(f);
					if (ps!=null) sortedMS1s.add(ps);
				}
				totalPrecursorTic+=sumTic(sortedMS1s);
				if (progress.isCanceled()) return false;

				ArrayList<FragmentScan> sortedMS2s=new ArrayList<>(ms2s.size());
				for (Future<FragmentScan> f : ms2Futures) {
					FragmentScan fs=getOrNull(f);
					if (fs!=null) sortedMS2s.add(fs);
				}
				if (progress.isCanceled()) return false;

				// Serialize DB writes on a single writer thread 
				writeFutures.add(CompletableFuture.runAsync(() -> {
					try {
						outFile.addSpectra(sortedMS1s, sortedMS2s);
					} catch (Throwable t) {
						firstWriteError.compareAndSet(null, t);
						throw new CompletionException(t);
					}
				}, writer));
				float totalProgress=(i+1)/(float)(sections+NUMBER_OF_REPORTING_SECTIONS/20f); // only go up to 95%	

				progress.update("Found "+ms1s.size()+" MS1s and "+ms2s.size()+" MS2s in range: "+String.format("%.1f", start/60f)+" to "
						+String.format("%.1f", (start+sectionTime)/60f)+" minutes", totalProgress);
				if (progress.isCanceled()) return false;

				start=stop;
			}

			// Finish any pending writes before finalizing the DB
			writer.shutdown();
			writer.awaitTermination(365, TimeUnit.DAYS);
			try {
				CompletableFuture.allOf(writeFutures.toArray(new CompletableFuture[0])).join(); // wait for all writes (no per-iteration blocking)
			} catch (CompletionException ce) {
				throw (Exception)firstWriteError.get();
			} finally {
				if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
					writer.shutdownNow();
				}
			}

			writeTotalPrecursorTicMetadata(outFile, totalPrecursorTic);
			Path outputPath=params.getOutputFilePathOverride();
			if (outputPath==null) outputPath=params.getOutType().getOutputFilePath(outputDirPath, originalFileName);
			outFile.saveAsFile(outputPath.toFile());
			outFile.close();

			String message="Total conversion took "+(System.currentTimeMillis()-startTime)/1000f+" seconds.";
			Logger.logLine(message);
			progress.update(message);
			progress.update("Finished converting "+originalFileName+"!", 1.0f);

			return true;
		} finally {
			writer.shutdownNow();
			outFile.close();
		}
	}

	private static boolean writeStandardMzmlFastPath(MzmlFile mzmlFile, OutputSpectrumFile outFile, Path outputDirPath, ConversionSettings params,
			ProgressIndicator progress, String originalFileName, long startTime) throws Exception {
		ExecutorService writer=Executors.newSingleThreadExecutor(namedFactory("sqlite-writer"));
		try {
			ArrayDeque<CompletableFuture<Void>> writeFutures=new ArrayDeque<>();
			AtomicReference<Throwable> firstWriteError=new AtomicReference<>();
			final ExecutorService writerRef=writer;
			final ArrayDeque<CompletableFuture<Void>> writeFuturesRef=writeFutures;
			final AtomicReference<Throwable> firstWriteErrorRef=firstWriteError;

			final ArrayList<PrecursorScan> pendingMS1=new ArrayList<>(MZML_STREAM_BATCH_SIZE/2);
			final ArrayList<FragmentScan> pendingMS2=new ArrayList<>(MZML_STREAM_BATCH_SIZE/2);
			final double[] totalPrecursorTic= {0.0};
			final int totalSpectra=Math.max(1, mzmlFile.getSpectrumCount());
			final int[] parsedCount= {0};

			try {
				mzmlFile.streamAllSpectra((precursor, fragment) -> {
					if (progress.isCanceled()) {
						throw new StreamingCanceledException();
					}

					if (precursor!=null) {
						pendingMS1.add(precursor);
						totalPrecursorTic[0]+=precursor.getTIC();
					}
					if (fragment!=null) {
						pendingMS2.add(fragment);
					}
					parsedCount[0]++;

					if ((pendingMS1.size()+pendingMS2.size())>=MZML_STREAM_BATCH_SIZE) {
						submitWrite(outFile, new ArrayList<>(pendingMS1), new ArrayList<>(pendingMS2), writerRef, writeFuturesRef, firstWriteErrorRef);
						pendingMS1.clear();
						pendingMS2.clear();
						drainWriteFutures(writeFuturesRef, 2, firstWriteErrorRef);
					}

					if (parsedCount[0]%MZML_PROGRESS_UPDATE_INTERVAL==0||parsedCount[0]==totalSpectra) {
						float totalProgress=parsedCount[0]/(float)(totalSpectra+Math.max(1, totalSpectra/20)); // only go up to 95%
						progress.update("Parsed "+parsedCount[0]+" / "+totalSpectra+" mzML spectra", Math.min(totalProgress, 0.95f));
					}
				});
			} catch (StreamingCanceledException canceled) {
				return false;
			}

			if (progress.isCanceled()) return false;

			if (!pendingMS1.isEmpty()||!pendingMS2.isEmpty()) {
				submitWrite(outFile, new ArrayList<>(pendingMS1), new ArrayList<>(pendingMS2), writerRef, writeFuturesRef, firstWriteErrorRef);
			}

			drainWriteFutures(writeFuturesRef, 0, firstWriteErrorRef);
			writerRef.shutdown();
			writerRef.awaitTermination(365, TimeUnit.DAYS);
			try {
				CompletableFuture.allOf(writeFuturesRef.toArray(new CompletableFuture[0])).join();
			} catch (CompletionException ce) {
				Throwable error=firstWriteErrorRef.get();
				if (error instanceof Exception) {
					throw (Exception)error;
				}
				throw new Exception(error);
			} finally {
				if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
					writer.shutdownNow();
				}
			}

			Path outputPath=params.getOutputFilePathOverride();
			if (outputPath==null) {
				outputPath=params.getOutType().getOutputFilePath(outputDirPath, originalFileName);
			}
			writeTotalPrecursorTicMetadata(outFile, totalPrecursorTic[0]);
			outFile.saveAsFile(outputPath.toFile());
			outFile.close();

			String message="Total conversion took "+(System.currentTimeMillis()-startTime)/1000f+" seconds.";
			Logger.logLine(message);
			progress.update(message);
			progress.update("Finished converting "+originalFileName+"!", 1.0f);
			return true;
		} finally {
			try {
				writer.shutdownNow();
			} catch (Throwable t) {
				Logger.errorException(t);
			}
		}
	}

	private static void setSourceFile(OutputSpectrumFile outFile, StripeFileInterface rawFile, String name, String path) throws IOException, SQLException {
		if (outFile instanceof MZMLOutputFile&&rawFile instanceof BrukerTIMSFile) {
			((MZMLOutputFile)outFile).setBrukerSourceChecksum(((BrukerTIMSFile)rawFile).getAnalysisTdfSha1());
		}
		outFile.setFileName(name, path);
	}

	private static void applyStructuredMetadata(StripeFileInterface rawFile, OutputSpectrumFile outFile) throws Exception {
		if (!(outFile instanceof EncyclopeDIAFile)) {
			return;
		}
		if (!(rawFile instanceof StructuredMetadataProvider)) {
			return;
		}
		EncyclopeDIAFile encyclopediaFile=(EncyclopeDIAFile)outFile;
		StructuredMetadataProvider provider=(StructuredMetadataProvider)rawFile;
		Optional<Date> runStartTime=provider.getRunStartTime();
		if (runStartTime.isPresent()) {
			encyclopediaFile.setStartTime(runStartTime.get());
		}
		Multimap<String, String> softwareVersions=provider.getSoftwareAccessionIdToVersion();
		if (softwareVersions!=null&&!softwareVersions.isEmpty()) {
			encyclopediaFile.setSoftwareVersions(softwareVersions);
		}
		ImmutableMultimap<InstrumentId, InstrumentComponent> instrumentConfigurations=provider.getInstrumentConfigurations();
		if (instrumentConfigurations!=null&&!instrumentConfigurations.isEmpty()) {
			encyclopediaFile.setInstrumentConfiguration(instrumentConfigurations);
		}
	}

	private static void writeConversionParameterMetadata(OutputSpectrumFile outFile, ConversionSettings params) throws IOException, SQLException {
		if (!(outFile instanceof EncyclopeDIAFile)||params==null) {
			return;
		}
		HashMap<String, String> metadata=new HashMap<String, String>();
		metadata.put("conversion.outputType", String.valueOf(params.getOutType()));
		metadata.put("conversion.demultiplex", Boolean.toString(params.getDemultiplex().orElse(false)));
		params.getPrecursorMarginSize().ifPresent(value -> metadata.put("conversion.precursorMarginSize", Double.toString(value)));
		metadata.put("conversion.timsTOF.minimumMS1Intensity", Float.toString(params.getMinimumMS1Intensity()));
		metadata.put("conversion.timsTOF.minimumMS2Intensity", Float.toString(params.getMinimumMS2Intensity()));

		DemuxConfig demuxConfig=params.getDemuxConfig();
		if (demuxConfig!=null) {
			metadata.put("conversion.demux.k", Integer.toString(demuxConfig.getK()));
			metadata.put("conversion.demux.interpolation", demuxConfig.getInterpolationMethod().name());
			metadata.put("conversion.demux.includeEdgeSubWindows", Boolean.toString(demuxConfig.isIncludeEdgeSubWindows()));
		}

		MassTolerance tolerance=params.getDemuxTolerance();
		if (tolerance!=null) {
			metadata.put("conversion.demux.massTolerance.type", tolerance.getClass().getSimpleName());
			if (tolerance instanceof PPMMassTolerance) {
				metadata.put("conversion.demux.massTolerance.ppm", Double.toString(((PPMMassTolerance)tolerance).getPpmTolerance()));
			}
		}
		outFile.addMetadata(metadata);
	}

	static String addBrukerMergedPrefix(String spectrumName, int mergedIndex) {
		if (spectrumName!=null&&spectrumName.startsWith("merged=")) {
			return spectrumName;
		}
		String prefix="merged="+mergedIndex;
		if (spectrumName==null||spectrumName.isBlank()) {
			return prefix;
		}
		return prefix+" "+spectrumName.trim();
	}

	private static PrecursorScan withBrukerMergedSpectrumName(PrecursorScan scan) {
		String name=addBrukerMergedPrefix(scan.getSpectrumName(), scan.getSpectrumIndex());
		return copyPrecursorWithName(scan, name);
	}

	private static FragmentScan withBrukerMergedSpectrumName(FragmentScan scan) {
		String name=addBrukerMergedPrefix(scan.getSpectrumName(), scan.getSpectrumIndex());
		return copyFragmentWithName(scan, name);
	}

	private static PrecursorScan copyPrecursorWithName(PrecursorScan scan, String spectrumName) {
		return new PrecursorScan(spectrumName, scan.getSpectrumIndex(), scan.getScanStartTime(), scan.getFraction(), scan.getScanWindowLower(),
				scan.getScanWindowUpper(), scan.getIonInjectionTime(), scan.getMassArray(), scan.getIntensityArray(), scan.getIonMobilityArray().orElse(null));
	}

	private static FragmentScan copyFragmentWithName(FragmentScan scan, String spectrumName) {
		return new FragmentScan(spectrumName, scan.getPrecursorName(), scan.getSpectrumIndex(), scan.getPrecursorMZ(), scan.getScanStartTime(),
				scan.getFraction(), scan.getIonInjectionTime(), scan.getIsolationWindowLower(), scan.getIsolationWindowTarget(),
				scan.getIsolationWindowUpper(), scan.getMassArray(), scan.getIntensityArray(), scan.getIonMobilityArray().orElse(null), scan.getCharge(),
				scan.getScanWindowLower(), scan.getScanWindowUpper());
	}

	// Use non-overlapping section query windows while keeping the section progression unchanged.
	private static float sectionQueryStop(float stop, boolean isLastSection) {
		return isLastSection?Float.MAX_VALUE:Math.nextDown(stop);
	}

	private static void retainUnemitted(List<? extends AcquiredSpectrum> spectra, Set<Integer> emittedIndices) {
		spectra.removeIf(scan -> !emittedIndices.add(scan.getSpectrumIndex()));
	}

	private static ThreadFactory namedFactory(String base) {
		AtomicInteger n=new AtomicInteger(1);
		return r -> {
			Thread t=new Thread(r, base+"-"+n.getAndIncrement());
			t.setDaemon(true);
			return t;
		};
	}

	private static int getWorkerCount(ExecutorService pool) {
		if (pool instanceof java.util.concurrent.ThreadPoolExecutor) {
			return ((java.util.concurrent.ThreadPoolExecutor)pool).getCorePoolSize();
		}
		int cores=Runtime.getRuntime().availableProcessors();
		return Math.max(1, cores-1);
	}

	private static void submitWrite(OutputSpectrumFile outFile, ArrayList<PrecursorScan> ms1s, ArrayList<FragmentScan> ms2s, ExecutorService writer,
			ArrayDeque<CompletableFuture<Void>> writeFutures, AtomicReference<Throwable> firstWriteError) {
		writeFutures.add(CompletableFuture.runAsync(() -> {
			try {
				outFile.addSpectra(ms1s, ms2s);
			} catch (Throwable t) {
				firstWriteError.compareAndSet(null, t);
				throw new CompletionException(t);
			}
		}, writer));
	}

	private static void drainWriteFutures(ArrayDeque<CompletableFuture<Void>> writeFutures, int maxInflight, AtomicReference<Throwable> firstWriteError)
			throws Exception {
		while (writeFutures.size()>maxInflight) {
			CompletableFuture<Void> future=writeFutures.removeFirst();
			try {
				future.join();
			} catch (CompletionException ce) {
				Throwable error=firstWriteError.get();
				if (error instanceof Exception) {
					throw (Exception)error;
				}
				throw new Exception(error);
			}
		}
	}

	private static ArrayList<DemultiplexedFragmentScan> getDemuxResult(Future<ArrayList<DemultiplexedFragmentScan>> future) {
		try {
			return future.get();
		} catch (Exception e) {
			Logger.logLine("Error in demux");
			Logger.errorException(e);
			return new ArrayList<>();
		}
	}

	private static ArrayList<PeakWithIMS> asImsPeaks(ArrayList<PeakInterface> peaks) {
		if (peaks.isEmpty()) {
			return new ArrayList<>();
		}
		ArrayList<PeakWithIMS> out=new ArrayList<>(peaks.size());
		for (PeakInterface peak : peaks) {
			if (!(peak instanceof PeakWithIMS)) {
				return null;
			}
			out.add((PeakWithIMS)peak);
		}
		return out;
	}

	private static <T> T getOrNull(Future<T> f) {
		try {
			return f.get();
		} catch (Exception e) {
			return null;
		}
	}

	private static double sumTic(List<PrecursorScan> scans) {
		double sum=0.0;
		for (PrecursorScan scan : scans) {
			sum+=scan.getTIC();
		}
		return sum;
	}

	private static void writeTotalPrecursorTicMetadata(OutputSpectrumFile outFile, double totalPrecursorTic) throws IOException, SQLException {
		HashMap<String, String> totalTicMetadata=new HashMap<>();
		totalTicMetadata.put(EncyclopeDIAFile.TOTAL_PRECURSOR_TIC_ATTRIBUTE, Double.toString(totalPrecursorTic));
		outFile.addMetadata(totalTicMetadata);
	}

	private static final class StreamingCanceledException extends RuntimeException {
		private static final long serialVersionUID=1L;
	}
}
