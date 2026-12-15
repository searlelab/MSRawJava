# Thermo RAW recovery between jobs

**Canonical plan document** `docs/uu-thermo-raw-recovery.md`

## Intent

When the Thermo child exits between jobs, the next RAW search or mzML export in the same JVM should start a replacement automatically and return the same spectrum counts. A failed RAW open must shut down its gRPC channel before returning the error.

## Current understanding

- Java compilation passed on the current macOS checkout. Both cases in EncyclopeDIA’s `ThermoRawRecoveryIT` reproduced gRPC `UNAVAILABLE` with `Connection refused` on the old port. The run also reproduced the warning about a channel collected without shutdown. [Recovery tests](/Users/searle.brian/Documents/java/encyclopedia/src/test/java/edu/washington/gs/maccoss/encyclopedia/filereaders/ThermoRawRecoveryIT.java:45)
- `ThermoServerPool.startAsync()` reuses a completed startup future after the child exits. Both search and export reach `ThermoRawFile.openFile()`, where a failed `Open` can leave its channel attached to the reader. [Pool startup](/Users/searle.brian/Documents/java/MSRawJava/core/src/main/java/org/searlelab/msrawjava/io/thermo/ThermoServerPool.java:53) · [RAW open](/Users/searle.brian/Documents/java/MSRawJava/core/src/main/java/org/searlelab/msrawjava/io/thermo/ThermoRawFile.java:121)

## Desired direction and scope

Recover on demand in the Java core when the pool’s child has exited. Keep the public APIs, indexing modes, and startup retry and timeout settings.

`RawFileConversion.convert(request)` will treat an exited server as a cold start when no replacement is underway. It will set the thread limit, start the replacement, and shut it down when the conversion finishes. The overload with a caller-supplied worker pool leaves server shutdown to the caller. Readiness indicators will show the exited child as unavailable. [Conversion ownership](/Users/searle.brian/Documents/java/MSRawJava/core/src/main/java/org/searlelab/msrawjava/io/RawFileConversion.java:24)

## Implementation approach

1. Save this plan verbatim to the canonical document before editing implementation files.
2. Make `GrpcServerLauncher.proc` volatile. Add a package-private `exitCodeIfExited()` that reads the process once without acquiring the launcher monitor. It returns an empty `OptionalInt` for a live or absent process and the exit code for a started process that has exited. This preserves readiness for existing process-free test launchers. Use the check before reusing a completed startup and before publishing readiness for a newly started child. If the new child has already exited, use the existing startup retry path. `portIfReady()` and `isReady()` report an exited child as unavailable without starting anything.
3. Install one replacement future under the pool lock so concurrent callers share it. Keep the retired launcher in `activeLauncher` so shutdown can still reach it. In one executor task, close the retired launcher, clear `activeLauncher` only if it still refers to that launcher, and recheck `launcherFuture == future`. If shutdown superseded the future, stop there. Otherwise log the exit code and launch the replacement.
4. Use a success flag and `finally` in `ThermoRawFile.openFile()` around channel creation, stub creation, the `Open` RPC, and reply application. On any unsuccessful exit, call the existing `close()` path to shut down the channel and clear the stub and session. Preserve the existing status propagation and invalid-instrument-index `IOException` mapping. Use a package-private constructor that accepts a channel factory, with the existing public constructor supplying the production Netty factory. Tests can pass the existing `FakeManagedChannel`, whose fake `Open` response can return either an error or a valid session.
5. Document automatic replacement and the lifetime of open sessions in the README’s Thermo architecture paragraph and the manual’s Thermo Reader Startup Issues section. Document the cold-start ownership behavior in the manual’s Stable Library API section.

## Validation approach

- Extend `ThermoServerPoolStateTest` with controllable launchers and latches. Verify live and process-free reuse, readiness after exit, one replacement shared by concurrent callers, deletion of the old work directory, and cancellation before replacement launch when shutdown occurs during cleanup. Run the existing JVM shutdown tests alongside these cases.
- Replace the permissive failed-open case in `ThermoRawFileStubTest` with deterministic assertions. Test `UNAVAILABLE` and invalid-instrument-index responses, verify channel shutdown and cleared reader state, and reopen the same reader successfully using a fresh fake channel.
- Extend `RawFileConversionTest` using its existing mocks. Verify that a public conversion with an unavailable server and no startup in progress sets the thread limit and shuts down the server on completion. Keep the existing case that verifies a ready server is left running.
- Run `mvn -pl core,gui -am -Dskip.build.natives=true -Dmaven.test.skip=true compile`, the focused Thermo and conversion tests, and `mvn -pl core,gui -am -Dskip.build.natives=true test`.
- Run both EncyclopeDIA recovery cases with `Exploris_DIA_16mzst.raw`. Use JUnitCore with the downstream test classpath and substitute the candidate `core/target/classes` for the released MSRawJava JAR. Require equal positive MS1 and MS2 counts for search and equal positive mzML spectrum counts for export before and after child exit.

## Risks, decisions, and reviewer focus

The cause of the reported weekend disconnects remains unknown. Readers that were already open lose their sessions when the child exits and must be reopened. If the child exits after the liveness check, that open can still fail. Its channel is cleaned up, and a later open can start a replacement. Review the cleanup and shutdown ordering to confirm that a superseded task cannot launch a child or clear a newer launcher.
