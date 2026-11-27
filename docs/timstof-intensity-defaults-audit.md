# timsTOF intensity default audit

Canonical scope: [approved plan](uu-timstof-intensity-defaults.md).

## Updated defaults and consumers

| Location / symbols | Classification and disposition |
| --- | --- |
| `core/.../io/ConversionOptionsBuilder.java`: field initializers | Updated behavior: canonical `DEFAULT_MINIMUM_MS1_INTENSITY=5.0f` and `DEFAULT_MINIMUM_MS2_INTENSITY=25.0f`. Explicit setters remain authoritative. |
| `core/.../io/ConversionParameters.java`: `Builder` initializers | Updated behavior: deprecated API callers that omit thresholds receive the shared defaults. Constructors and setters keep explicit values. |
| `core/.../Main.java`: `CliArguments` initializers, `@Option` defaults | Updated behavior: both parsed and programmatic CLI defaults use the constants. Help displays both values. |
| `core/.../COREPreferences.java`: intensity getters, setters, `resetAll`, migration helper | Updated behavior: missing keys use 5/25. A fully stored 3/1 pair migrates once. Other combinations are preserved. The completion marker survives reset. |
| `gui/.../gui/ConversionPane.java`: conversion request construction | Indirect consumer: already forwards both preference getters; no code change needed. |
| `gui/.../gui/PreferencesDialog.java`: `buildConversionTab`, `onOk` | Indirect consumer: getters populate fields and setters save them. Tooltips now identify timsTOF and shared defaults. |
| `gui/.../gui/visualization/RawBrowserSpectrumTools.java`: `peakPickSpectrumIfIMS` | Updated behavior: independent fixed 3/1 cutoffs now reference shared 5/25 defaults, preserving strict comparison and existing empty-result fallback. Conversion preferences still do not control this visualizer path. |
| `core/.../io/ConversionSettings.java`: `fromOptions`, `fromLegacy`; `RawFileConverters.writeTimsInternal`, `writeConversionParameterMetadata` | Indirect consumers: already forward supplied thresholds and record effective values; no literal defaults to change. |
| `MainHelperTest`, `ConversionParametersTest`, `COREPreferencesTest` | Default assertions updated. New tests cover builder parity, CLI help/overrides, isolated migration nodes, and raw-browser boundaries. |
| `README.md`; `docs/MANUAL.md`: Preferences, Intensity Thresholds, Full Option Reference | Updated documentation; includes migration policy and preservation of explicit options. |
| `docs/images/main-visualization-parameters.png`; `gui/MANUAL.pdf` | Updated visual documentation. Preferences image rendered from actual Swing tab builders on the EDT with isolated in-memory preferences. PDF regenerated with `docs/build_manual.sh`. |

Paths abbreviated with `...` refer to the existing `src/main/java/org/searlelab/msrawjava` package tree in the named module; test class names refer to the corresponding `src/test/java` tree.

## Retained explicit and historical values

| Location | Classification and reason retained |
| --- | --- |
| `MainSmokeTest`: explicit parameters and forwarding assertions | Explicit overrides, including 3/1 and 2/1. Verifies that supplied thresholds pass through unchanged. |
| `RawFileConvertersTest`, `RawFileConvertersIT`: explicit 1/1 | Explicit test inputs, not defaults. |
| `MainTest`, `MainCliArgumentsTest`, `MainCliArgumentsAdditionalTest`, `RawFileConvertersStandardTest`; README custom CLI example | Explicit custom thresholds exercising parsing, validation, or metadata. Lower-than-default values remain supported. |
| `TimsConversionReplay.main` | Historical full-conversion replay explicitly fixed at 3/1; comment explains preservation for bitwise comparisons. |
| `TIMSSquashReplay.validate`; `docs/uu-squash-across-ims.md` | Historical 3/1 validation protocol, preserved together with its source plan; replay comment identifies this relationship. |
| `PeakPickerReplay.fixtures`, `rebuiltDigest`; `TIMSPeakpickerTest` CSV selection | Historical fixture selection: CSV MS1 includes intensity >=3, native MS2 uses >1. Comments distinguish these from current defaults. |
| `core/src/test/resources/spectra/exact-reader-fixtures.json`: `point_selection`; `docs/exact-reader-optimization-results.json` | Historical fixture descriptions and measured results remain intact. Golden digests must not be regenerated merely to adopt new conversion defaults. |
| `TimsReaderTest` explicit MS2 threshold | Historical reader/peak-picker probe, annotated as independent of conversion defaults. |
| `COREPreferences.migrateTimsIntensityDefaults`; migration and override tests; upgrade documentation | Intentional references to the legacy pair are required to recognize and verify migration. |

## Unrelated numeric matches

`TIMSPeakPicker.IM_TOL_PCT=3.0f` is an ion-mobility tolerance. Its Gaussian arithmetic uses 1.0 as a mathematical constant. Neither is an intensity default. Raw-browser intensity-divider fallbacks, drawing stroke widths, demultiplexing cycle thresholds, model-test intensities/charges/retention times, and raw spectral fixture values of 1 or 3 also retain their existing meaning. No native/server intensity default was found to duplicate these Java conversion defaults.

## Verification

The semantic audit searched threshold names, getters/setters, CLI options, `getPeaks` calls, ternary cutoff selection, documentation, and PDF text. The only remaining production 3/1 intensity pair is migration recognition. Historical plans and explicit test inputs remain intentionally unchanged in value.

Validation performed:

- Focused regression suite: `mvn -pl core,gui -am -Dskip.build.natives=true -Dtest=ConversionIntensityDefaultsTest,ConversionParametersTest,COREPreferencesTest,COREPreferencesMigrationTest,MainCliArgumentsTest,MainHelperTest,RawBrowserSpectrumToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` — 21 tests, zero failures/errors.
- Full suite: `mvn -pl core,gui -am -Dskip.build.natives=true test` — core 978 tests (5 skipped), GUI 161 tests, zero failures/errors. The first sandboxed attempt exposed the obsolete `MainHelperTest` expectations, which were corrected; sandbox socket and Mockito attachment restrictions were resolved by running the suite with those capabilities available.
- The final focused run also checked the refined test cleanup, which restores only touched preference keys, including original key absence and migration state.
- Manual build: `cd docs` then `sh build_manual.sh`; required local-server/Chromium access outside the sandbox. `pdftotext` verified the new CLI values and absence of obsolete default examples. Rendered PDF pages 12, 13, 27, and 28 were visually inspected; the new screenshot was also inspected at full resolution.
- Final compile: `mvn -pl core,gui -am -Dskip.build.natives=true -Dmaven.test.skip=true compile` — passed for core and GUI.
- `git diff --check` and final semantic searches confirmed no stale production 3/1 defaults. The pre-existing `pom.xml` version edit was preserved; nothing staged, committed, or pushed.
