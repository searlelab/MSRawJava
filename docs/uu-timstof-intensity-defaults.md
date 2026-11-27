# Update timsTOF intensity defaults to MS1=5 and MS2=25

**Canonical plan document:** `docs/uu-timstof-intensity-defaults.md` — create verbatim at implementation start.

## Intent

Propagate the new defaults throughout the Java API, legacy API, CLI, GUI, help, and manuals. Update callers that leave thresholds unset while preserving explicit conversion options. Apply the agreed one-time migration to an existing saved `3/1` pair.

## Current understanding

- `ConversionOptionsBuilder` and `ConversionParameters.Builder` independently initialize thresholds to `3/1`.
- `Main.CliArguments` repeats these values in fields and Picocli annotations.
- `COREPreferences.getMinimumMS1Intensity()` and `getMinimumMS2Intensity()` use `3/1` when preference keys are missing. `PreferencesDialog.onOk()` saves both fields even when unchanged, making historical intent indistinguishable.
- `ConversionPane` forwards preferences into conversion options. `RawBrowserSpectrumTools.peakPickSpectrumIfIMS()` independently uses fixed `3/1` thresholds.
- README, manual text, shipped PDF, and the Preferences screenshot show old defaults.
- Replay tools and fixtures also use `3/1` explicitly for historical reproducibility; these require classification rather than blanket replacement.
- The existing unrelated `pom.xml` version edit must remain untouched.

## Desired direction and scope

Use `5.0f/25.0f` consistently for default behavior. Preserve explicit API/CLI values, including `3/1`, zero, and custom combinations.

Migrate only an exact, fully stored legacy `3/1` preference pair. Preserve other stored combinations. Missing keys independently receive the new defaults.

Keep native readers, peak-picking algorithms, threshold comparison semantics, and existing output files unchanged.

## Implementation approach

1. **Record the plan and audit.** Create the canonical document before implementation edits. Include an inventory of old-default occurrences and classify each as updated behavior, explicit override, historical fixture, or unrelated numeric value.

2. **Centralize defaults.** Add documented public float constants for MS1 and MS2 defaults on `ConversionOptionsBuilder`. Reference them from both builders, preference fallbacks, CLI initializers and annotation defaults, and raw-browser thresholds. Preserve existing method signatures. Make CLI help and GUI threshold tooltips display the defaults and identify their timsTOF scope.

3. **Migrate saved preferences once.** Add a persistent migration marker and a synchronized helper in `COREPreferences`, invoked before either intensity getter or setter:
   - With no marker, inspect both stored keys before applying fallbacks.
   - Replace an exact stored `3/1` pair with `5/25`; preserve every other stored combination.
   - Record completion even when no migration is needed.
   - Retain completion across preference resets, preventing later explicit `3/1` choices from being migrated again.
   - Keep unrelated preferences unchanged. Make migration logic testable against an isolated preferences node.

4. **Update documentation and visual assets.** Update README and manual defaults, CLI reference, GUI preference descriptions, and migration guidance. Refresh the Preferences screenshot to show `5/25`, regenerate the shipped PDF with the existing manual build script, and verify its rendering. Preserve prior canonical plans and historical results; document their old thresholds in the new audit.

5. **Preserve historical regression intent.** Retain explicitly fixed thresholds in historical replay/golden fixtures, including `TimsConversionReplay` and `PeakPickerReplay`, with comments explaining their purpose. Update assertions that actually test defaults. Where default changes affect unrelated tests, supply explicit thresholds appropriate to their original purpose.

## Validation approach

- Test both builders for `5/25` defaults and preservation of explicit `3/1`, zero, custom values, and individual overrides.
- Test parsed and unparsed CLI arguments, omitted thresholds, individual overrides, and displayed help.
- Test preferences with absent keys, exact legacy pair, partial keys, custom combinations, repeated reads, reset, and explicit `3/1` after migration. Use isolated storage.
- Add deterministic raw-browser MS1/MS2 cases around the new thresholds; preserve disabled/non-IMS behavior.
- Run focused tests, then:
  - `mvn -pl core,gui -am -Dskip.build.natives=true test`
  - `mvn -pl core,gui -am -Dskip.build.natives=true -Dmaven.test.skip=true compile`
- Verify manual text extraction, inspect rendered pages, and repeat the semantic search for remaining old-default uses.

Baseline compile already passed. No implementation changes or tests have been performed.

## Risks, decisions, and reviewer focus

The approved migration intentionally changes deliberate historical `3/1` preferences because their provenance is unavailable. Other saved combinations remain intact, and users can select `3/1` again after migration.

Review migration ordering and idempotence, default consistency across entry points, and the classification of retained historical thresholds. Never stage, commit, or push.
