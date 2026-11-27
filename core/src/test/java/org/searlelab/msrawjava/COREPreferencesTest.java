package org.searlelab.msrawjava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.prefs.Preferences;

import org.junit.jupiter.api.Test;

class COREPreferencesTest {

	@Test
	void setGetAndReset_roundTripsValues() throws Exception {
		Preferences prefs=Preferences.userNodeForPackage(COREPreferences.class);
		Map<String, String> original=new HashMap<>();
		for (String key : new String[] {"core.verboseLogging", "core.demuxTolerancePpm", "core.minMs1Intensity", "core.minMs2Intensity",
				"core.processingThreads", "core.askProcessingOnStartup", "core.timsIntensityDefaults5And25Migrated"}) {
			original.put(key, prefs.get(key, null));
		}
		boolean originalVerbose=COREPreferences.isVerboseCoreLogging();

		try {
			COREPreferences.setVerboseCoreLogging(false);
			COREPreferences.setDemuxTolerancePpm(42.5);
			COREPreferences.setMinimumMS1Intensity(9.5f);
			COREPreferences.setMinimumMS2Intensity(4.25f);
			COREPreferences.setProcessingThreadLimit(2);
			COREPreferences.setAskProcessingOnStartup(false);

			assertFalse(COREPreferences.isVerboseCoreLogging());
			assertEquals(42.5, COREPreferences.getDemuxTolerancePpm(), 1e-9);
			assertEquals(9.5f, COREPreferences.getMinimumMS1Intensity(), 1e-6f);
			assertEquals(4.25f, COREPreferences.getMinimumMS2Intensity(), 1e-6f);
			assertEquals(2, COREPreferences.getProcessingThreadLimit());
			assertFalse(COREPreferences.isAskProcessingOnStartup());

			COREPreferences.setVerboseCoreLogging(true);
			assertTrue(COREPreferences.isVerboseCoreLogging());
			COREPreferences.getDemuxTolerancePpm();
			COREPreferences.getMinimumMS1Intensity();
			COREPreferences.getMinimumMS2Intensity();
			COREPreferences.setProcessingThreadLimit(null);
			assertEquals(null, COREPreferences.getProcessingThreadLimit());

			COREPreferences.resetAll();
			assertEquals(10.0, COREPreferences.getDemuxTolerancePpm(), 1e-9);
			assertEquals(5.0f, COREPreferences.getMinimumMS1Intensity(), 1e-6f);
			assertEquals(25.0f, COREPreferences.getMinimumMS2Intensity(), 1e-6f);
			assertEquals(null, COREPreferences.getProcessingThreadLimit());
			assertTrue(COREPreferences.isAskProcessingOnStartup());
			COREPreferences.setMinimumMS1Intensity(3f);
			COREPreferences.setMinimumMS2Intensity(1f);
			assertEquals(3f, COREPreferences.getMinimumMS1Intensity());
			assertEquals(1f, COREPreferences.getMinimumMS2Intensity());
		} finally {
			COREPreferences.setVerboseCoreLogging(originalVerbose);
			// Restore raw keys, including absence and migration state, rather than resolved defaults.
			for (Map.Entry<String, String> entry : original.entrySet()) {
				if (entry.getValue()==null) prefs.remove(entry.getKey());
				else prefs.put(entry.getKey(), entry.getValue());
			}
		}
	}
}
