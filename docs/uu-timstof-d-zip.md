# timsTOF `.d.zip` support

**Canonical plan document** `docs/uu-timstof-d-zip.md`

## Intent

Open `.d.zip` through the MSRawJava library, CLI, and MSForest. Give archived and unpacked timsTOF runs the same scientific and export behavior. Load scan summaries without extracting the spectrum binary, share extraction between overlapping readers in one JVM, and remove staged data after the last reader closes or the application JVM exits.

## Evidence and timing

Both supplied archives contain `analysis.tdf` and `analysis.tdf_bin` with SHA-256 hashes matching their adjacent directories. Warm medians on this Mac were:

| Input | Inflate metadata | Inflate required pair | Inflate whole ZIP | Load metadata into SQLite memory |
|---|---:|---:|---:|---:|
| Tiny DIA | 1.5 ms | 8.4 ms | 8.4 ms | 2.0 ms |
| Plasma DIA | 40 ms | 371 ms | 1,003 ms | 52 ms |

The inflation measurements exclude disk writes. Stage the SQLite database once and defer the binary to first spectral access. This gives the summary and spectrum paths a common database and avoids extracting 238 MB of unrelated entries from the plasma archive. `BrukerTimsSpectrumReader.getScanSummaries` queries SQLite. `TdfBinFileReader::new` memory-maps the local binary, and `open_dataset` uses the staged folder without requiring a `.d` suffix or Rust changes.

## Discovery, display, and exports

- Save this plan verbatim before editing code. Extend `VendorFile.BRUKER` so `matchesName` recognizes case-insensitive `.d.zip` and `matchesPath` accepts it as a regular file. Keep the existing enum and document that `getBrukerDirs()` now returns both forms. Update explicit and recursive discovery, chooser filters, CLI help, README, and MSForest manual.
- Show **two rows** when both inputs exist, using the full names `sample.d` and `sample.d.zip`. Keep filtering, selection, cached summary metrics, preview, and conversion keyed to the selected path. Display the compressed file size for the ZIP. Keep `getFile()` and `getOriginalFileName()` tied to the original input and audit callers for directory assumptions.
- Use the same Bruker conversion path for all formats. Keep distinct default output names such as `sample.dia` and `sample.d.dia`. For mzML, use Bruker TDF format `MS:1002817`, source name `analysis.tdf`, and the SHA-1 of the actual TDF bytes in both cases. Identify the original input container in the source location and preserve the reader’s scan-number IDs. Resolve the lowercase TDF filename when hashing directories on case-sensitive filesystems.

## Staging and cleanup

- Support a single TDF pair at the archive root or inside one top-level `.d` folder. Report ambiguous, incomplete, TSF-only, and journal-dependent inputs against the original archive. Copy only the recognized pair to fixed local names. Write each member under a temporary name, verify byte count and CRC, then rename it within the same directory. Open the staged database with SQLite’s read-only mode. Start Rust only after both final paths exist.
- Add `--tims-staging-dir DIR` as a conversion-scoped override, with `-Dmsrawjava.tims.stagingDir=DIR` as the library and GUI setting and `java.io.tmpdir` as the default. Document the precedence. Check usable space before each copy using the member’s uncompressed size and report the staging path, bytes needed, and bytes available on failure. Handle copy failures if space changes during extraction.
- Give each reader a lease on a shared staging entry keyed by canonical archive path, file identity and modification attributes, and staging root. The table loader and preview wait on the same in-progress metadata copy and use independent SQLite connections. Concurrent spectral readers share the binary copy and initialize one native handle per reader. Canceling one waiter releases its lease. The last lease cancels any remaining copy, waits for it to stop, and removes staging. Separate JVMs use private roots, so they can read the same archive independently and each needs its own disk space.
- Keep eager native startup for `.d` directories. For archives, synchronize lazy startup. Remember a binary staging failure for the life of the shared entry and a JNI startup failure for the life of the reader. Reopening after the relevant owners close permits retry. Binary staging and startup errors surface on first spectral access. Document that the test accessor `getReader()` can return `null` before then. On close, reject new reads and drain active JNI calls before closing native and SQLite handles and releasing the staging lease. Cover preview cancellation and converter setup failures through the same ownership rules, with blocking work off the Swing EDT.
- Keep the cleanup helper because forced JVM termination is part of the requirement. Launch a dependency-free Java entry point using the bundled runtime under `java.home` and the core class’s code source. Require its readiness before extracting. It owns the private process root and cleans it when the application pipe reaches EOF, including after a forced kill of the application JVM. Retry transient Windows handle-release failures. Killing the helper and application together can leave staged files.

## Validation

- Use generated ZIPs from existing fixtures to cover discovery, the two-row GUI workflow, concurrent summary and preview, single-copy staging, close during a native read, independent JVMs, malformed inputs, insufficient space, and retry after reopen. Verify cleanup on ordinary exit and forced application kill. Smoke-test helper launch from the CLI package and the install4j GUI.
- Compare scan summaries and spectral arrays exactly between paired inputs. Verify DIA, MGF, and mzML export parity, distinct output names, and mzML source URI, TDF accession, and checksum. The acceptance check is reader and export parity. The FASTA is available for a downstream search.
- Produce a one-off timing report for the supplied tiny and plasma pairs covering summary load, first spectrum, full DIA conversion, and peak staged bytes. Keep the external inputs out of the test suite.
- Run focused core and GUI tests and the full skip-native-rebuild Maven suite. The baseline compile passed with `mvn -q -pl core,gui -am -Dskip.build.natives=true -Dmaven.test.skip=true compile`. Report which platforms were exercised and leave Git staging, commits, and pushes to the user.
