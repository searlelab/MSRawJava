package org.searlelab.msrawjava.io;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

import org.searlelab.msrawjava.API;
import org.searlelab.msrawjava.algorithms.demux.DemuxConfig;
import org.searlelab.msrawjava.model.MassTolerance;
import org.searlelab.msrawjava.model.PPMMassTolerance;

/** Builds per-conversion options without accepting batch or CLI concerns. */
@API(status = API.Status.STABLE, since = "v26.7.31")
public final class ConversionOptionsBuilder {
	/** Default minimum timsTOF MS1 intensity before peak picking. */
	public static final float DEFAULT_MINIMUM_MS1_INTENSITY=5.0f;
	/** Default minimum timsTOF MS2 intensity before peak picking. */
	public static final float DEFAULT_MINIMUM_MS2_INTENSITY=25.0f;

	private OutputType outputType=OutputType.EncyclopeDIA;
	private float minimumMS1Intensity=DEFAULT_MINIMUM_MS1_INTENSITY;
	private float minimumMS2Intensity=DEFAULT_MINIMUM_MS2_INTENSITY;
	private Optional<Boolean> demultiplex=Optional.empty();
	private Optional<Double> precursorMarginSize=Optional.empty();
	private MassTolerance demuxTolerance=new PPMMassTolerance(10.0);
	private Path timsStagingDirectory;
	private DemuxConfig demuxConfig=new DemuxConfig();

	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder outputType(OutputType value) { outputType=Objects.requireNonNull(value, "outputType"); return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder minimumMS1Intensity(float value) { minimumMS1Intensity=value; return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder minimumMS2Intensity(float value) { minimumMS2Intensity=value; return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder demultiplex(boolean value) { demultiplex=Optional.of(value); return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder demultiplex(Optional<Boolean> value) { demultiplex=value==null?Optional.empty():value; return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder precursorMarginSize(double value) { precursorMarginSize=Optional.of(value); return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder precursorMarginSize(Optional<Double> value) { precursorMarginSize=value==null?Optional.empty():value; return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder demuxTolerance(MassTolerance value) { demuxTolerance=Objects.requireNonNull(value, "demuxTolerance"); return this; }
	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptionsBuilder demuxConfig(DemuxConfig value) { demuxConfig=Objects.requireNonNull(value, "demuxConfig"); return this; }

	@API(status = API.Status.EXPERIMENTAL, since = "v26.12.06")
	public ConversionOptionsBuilder timsStagingDirectory(Path value) { timsStagingDirectory=value; return this; }

	@API(status = API.Status.STABLE, since = "v26.7.31")
	public ConversionOptions build() {
		if (!Float.isFinite(minimumMS1Intensity)||minimumMS1Intensity<0f) throw new IllegalArgumentException("minimumMS1Intensity must be finite and nonnegative");
		if (!Float.isFinite(minimumMS2Intensity)||minimumMS2Intensity<0f) throw new IllegalArgumentException("minimumMS2Intensity must be finite and nonnegative");
		if (precursorMarginSize.isPresent()&&(!Double.isFinite(precursorMarginSize.get())||precursorMarginSize.get()<0d)) {
			throw new IllegalArgumentException("precursorMarginSize must be finite and nonnegative");
		}
		return new ConversionOptions(outputType, minimumMS1Intensity, minimumMS2Intensity, demultiplex, precursorMarginSize, demuxTolerance, demuxConfig, timsStagingDirectory);
	}
}
