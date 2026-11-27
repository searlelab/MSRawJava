package org.searlelab.msrawjava.io;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ConversionIntensityDefaultsTest {
	@Test
	void bothBuildersUseNewDefaults() {
		assertPair(ConversionOptions.builder().build(), ConversionParameters.builder().build(), 5f, 25f);
	}

	@Test
	void bothBuildersPreserveExplicitAndIndividualOverrides() {
		for (float[] pair : new float[][] {{3f, 1f}, {0f, 0f}, {7.5f, 2.5f}}) {
			assertPair(ConversionOptions.builder().minimumMS1Intensity(pair[0]).minimumMS2Intensity(pair[1]).build(),
					ConversionParameters.builder().minimumMS1Intensity(pair[0]).minimumMS2Intensity(pair[1]).build(), pair[0], pair[1]);
		}
		assertPair(ConversionOptions.builder().minimumMS1Intensity(3f).build(),
				ConversionParameters.builder().minimumMS1Intensity(3f).build(), 3f, 25f);
		assertPair(ConversionOptions.builder().minimumMS2Intensity(1f).build(),
				ConversionParameters.builder().minimumMS2Intensity(1f).build(), 5f, 1f);
	}

	private static void assertPair(ConversionOptions options, ConversionParameters legacy, float ms1, float ms2) {
		assertEquals(ms1, options.getMinimumMS1Intensity());
		assertEquals(ms2, options.getMinimumMS2Intensity());
		assertEquals(ms1, legacy.getMinimumMS1Intensity());
		assertEquals(ms2, legacy.getMinimumMS2Intensity());
	}
}
