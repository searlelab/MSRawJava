package org.searlelab.msrawjava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.UUID;
import java.util.prefs.Preferences;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class COREPreferencesMigrationTest {
	private static final String MS1="core.minMs1Intensity";
	private static final String MS2="core.minMs2Intensity";
	private final Preferences prefs=Preferences.userRoot().node("msrawjava-test-"+UUID.randomUUID());

	@AfterEach
	void removeIsolatedNode() throws Exception {
		prefs.removeNode();
	}

	@Test
	void missingKeysStayUnsetAndResolveToNewDefaults() {
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertNull(prefs.get(MS1, null));
		assertNull(prefs.get(MS2, null));
		assertPair(5f, 25f);
	}

	@Test
	void legacyPairMigratesOnceAndPreservesOtherPreferences() {
		putPair(3f, 1f);
		prefs.put("unrelated", "keep");
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertPair(5f, 25f);
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertPair(5f, 25f);
		assertEquals("keep", prefs.get("unrelated", null));
		putPair(3f, 1f);
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertPair(3f, 1f);
	}

	@Test
	void customCombinationsArePreserved() throws Exception {
		for (float[] pair : new float[][] {{3f, 2f}, {7f, 1f}, {0f, 0f}, {7.5f, 2.5f}, {5f, 25f}}) {
			prefs.clear();
			putPair(pair[0], pair[1]);
			COREPreferences.migrateTimsIntensityDefaults(prefs);
			assertPair(pair[0], pair[1]);
		}
	}

	@Test
	void partialLegacyKeysArePreserved() throws Exception {
		prefs.putFloat(MS1, 3f);
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertPair(3f, 25f);
		assertNull(prefs.get(MS2, null));
		prefs.clear();
		prefs.putFloat(MS2, 1f);
		COREPreferences.migrateTimsIntensityDefaults(prefs);
		assertPair(5f, 1f);
		assertNull(prefs.get(MS1, null));
	}

	private void putPair(float ms1, float ms2) {
		prefs.putFloat(MS1, ms1);
		prefs.putFloat(MS2, ms2);
	}

	private void assertPair(float ms1, float ms2) {
		assertEquals(ms1, prefs.getFloat(MS1, 5f));
		assertEquals(ms2, prefs.getFloat(MS2, 25f));
	}
}
