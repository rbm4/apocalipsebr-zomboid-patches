# Local client frame telemetry

The launcher can request local frame statistics for the most recent five
minutes of a Project Zomboid session. Collection defaults off. A compatible
agent needs both `-Dapocbr.clientTelemetry.enabled=true` and
`-Dapocbr.clientTelemetry.path=<local file>`. The launcher owns the destination
and clears the previous summary before starting an opted-in session.

`ClientFrameTelemetryModule` is registered in `AgentModules`. Its Byte Buddy
advice measures the original private static `zombie.GameWindow.frameStep()V`
from entry to normal return without changing vanilla logic. The hook covers
menu, loading and gameplay frame steps and skips the dedicated server.

The client game thread records elapsed time and frame-start cadence in a
fixed ring of 300 one-second buckets. There are no per-frame sample objects
or file operations. Once per second the daemon writer summarizes the ring
and atomically replaces a small schema-1 JSON file. A JVM shutdown hook
tries to publish the final window within one second. On write errors the
writer leaves any prior summary in place, reports the failure to the process
log and retries. No network service is involved.

The file includes frame count, total and maximum elapsed nanoseconds, count
of frames taking at least 50 ms, and cumulative cadence duration and count.
The launcher uses these counts for weighted mean time and game-thread frame
rate. Frame-step time measures game-thread work and waits inside that method.
Frame-start cadence can also reflect pacing and waits between frames.
The rolling window has one-second resolution. After graceful exit the last
published window remains available until the next opted-in launch.

## Earlier client probe

The 42.22.2 project had a more detailed patch-based probe. Browse the last
revision before removal in the 42.23 refactor.

- [Client implementation and build script](https://github.com/rbm4/apocalipsebr-zomboid-patches/tree/3aceec86cff5b0fe169ce42756cfd006f54f0e81/42.22.2-client)
- [Java harness and Python tests](https://github.com/rbm4/apocalipsebr-zomboid-patches/tree/3aceec86cff5b0fe169ce42756cfd006f54f0e81/42.22.2-client/tests)
- [Probe guide and capture reports](https://github.com/rbm4/apocalipsebr-zomboid-patches/tree/3aceec86cff5b0fe169ce42756cfd006f54f0e81/42.22.2-client/docs)

The historical probe emitted schema-8 client NDJSON with frame phases, file
and texture work, Lua callbacks, network timings and building reconciliation.
This launcher flow publishes only the aggregate schema documented above.

## Validation

On Windows with JDK 25.0.1, the original archive selected by the Maven
project had SHA-256
`f795b127496e2c5800909a72aecd48f732d5f40cb0ed5246b03d32fdc31a16e7`.
`mvn -Dtest=ClientFrameTelemetryTest -Dpz.build.directory=target/client-frame-validation package` exercises expiration and
aggregation and invokes the actual vanilla frame method in isolated child
JVMs with the production premain. The test checks that vanilla updates its
frame time, the opt-in writes the summary on shutdown, the default leaves
the destination absent, and an unavailable destination leaves vanilla
execution intact. The shaded artifact
(`b502a643647d3ee669223cf00db99892b2e8a8f9680716e806e4145a1ed90840`)
also recorded the original frame with JVM verification enabled. Live
graphical gameplay through the launcher remains to be validated.
