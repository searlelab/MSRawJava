package org.searlelab.msrawjava.gui.visualization;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;
import org.searlelab.msrawjava.model.AcquiredSpectrum;
import org.searlelab.msrawjava.model.FragmentScan;
import org.searlelab.msrawjava.model.PrecursorScan;

class RawBrowserSpectrumToolsTest {
	@Test
	void ms1AndMs2UseStrictNewThresholdsBeforePeakPicking() {
		for (boolean ms1 : new boolean[] {true, false}) {
			float cutoff=ms1?5f:25f;
			AcquiredSpectrum input=spectrum(ms1, new float[] {Math.nextDown(cutoff), cutoff, Math.nextUp(cutoff), cutoff+10f},
					new float[] {1f, 1f, 1f, 1f});
			AcquiredSpectrum picked=RawBrowserSpectrumTools.peakPickSpectrumIfIMS(input, true);
			assertArrayEquals(new double[] {600, 700}, picked.getMassArray());
			assertArrayEquals(new float[] {Math.nextUp(cutoff), cutoff+10f}, picked.getIntensityArray());
		}
	}

	@Test
	void disabledNonImsEmptyAndBelowThresholdFallbacksRemainUnchanged() {
		AcquiredSpectrum ims=spectrum(true, new float[] {1, 2, 3, 4}, new float[] {1, 1, 1, 1});
		assertSame(ims, RawBrowserSpectrumTools.peakPickSpectrumIfIMS(ims, false));
		assertSame(ims, RawBrowserSpectrumTools.peakPickSpectrumIfIMS(ims, true));
		AcquiredSpectrum noIms=spectrum(false, new float[] {30, 40, 50, 60}, null);
		assertSame(noIms, RawBrowserSpectrumTools.peakPickSpectrumIfIMS(noIms, true));
		AcquiredSpectrum empty=new PrecursorScan("empty", 0, 0f, 0, 400, 800, null, new double[0], new float[0], new float[0]);
		assertSame(empty, RawBrowserSpectrumTools.peakPickSpectrumIfIMS(empty, true));
		assertNull(RawBrowserSpectrumTools.peakPickSpectrumIfIMS(null, true));
	}

	private static AcquiredSpectrum spectrum(boolean ms1, float[] intensity, float[] ims) {
		double[] mz= {400, 500, 600, 700};
		return ms1?new PrecursorScan("ms1", 1, 0f, 0, 400, 800, null, mz, intensity, ims)
				:new FragmentScan("ms2", "precursor", 2, 500, 0f, 0, null, 490, 510, mz, intensity, ims, (byte)2, 400, 800);
	}
}
