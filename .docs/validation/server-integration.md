# Opt-in dedicated-server integration suite

## Purpose and boundaries

Unit tests remain the default. They exercise feature logic quickly, but game
test doubles and transformation-only checks cannot prove that the shaded agent
links and installs its hooks during actual server startup. This optional suite
starts the real dedicated server with the packaged agent and keeps one process
alive while independently reported assertions run against it.

The server runs in a child JVM, not in memory inside JUnit. Native libraries,
world/resource loading, static state, background threads and game exit calls
require process isolation. Both the original JAR and its matching runtime
installation are required. No proprietary game binaries are copied into Git.

Integration coverage is not mandatory for ordinary feature/port work. Sessions
specifically assigned to integration testing can extend this suite as features
become ready. Passing this suite does not make all ports runtime-validated.

## Running

The NPC engine repository runs the companion listener's cross-project acceptance fixture with its `server-bridge-integration` profile. It verifies the packaged agent and engine against the same original archive and retains separate server and engine logs. See the [companion feature guide](../features/npc-companion.md) for both native server modes.

Run from the repository root with Java 25 and Maven:

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dpz.game.jar=Z:\SteamLibrary\steamapps\common\ProjectZomboid\projectzomboid.jar"
```

The Windows JAR path above is also the default. `pz.it.home` defaults to its
parent directory. Linux defaults match the production installation layout, but
the test uses its own configuration and world, not production data:

```sh
mvn verify -Pserver-integration \
  -Dpz.game.jar=/opt/pzserver/java/projectzomboid.jar \
  -Dpz.it.home=/opt/pzserver
```

Use a separate test installation/host when the production installation is busy;
this launches an additional resource-consuming server. Linux launch defaults
must be verified against that installation's native library layout. Matching
resources must exist at `pz.it.home/media`.

| Test setting | Default / purpose |
| --- | --- |
| `pz.game.jar` | Original Windows JAR path above, or `/opt/pzserver/java/projectzomboid.jar` on Linux |
| `pz.it.home` | Windows JAR directory, or `/opt/pzserver` on Linux; child working directory and resources |
| `pz.it.java` | Maven test JVM's `java.home/bin/java[.exe]`; explicit child executable override |
| `pz.it.nativePath` | Home, home/win64 or home/linux64, home/java, joined with the OS path separator |
| `pz.it.heap` | `2g` maximum child heap |
| `pz.it.startupSeconds` | `240` maximum readiness wait |
| `pz.it.shutdownSeconds` | `90` maximum graceful shutdown wait |
| `pz.it.serverLogs` | `true`; stream child output to Maven with a `[PZ]` prefix; `false` keeps only the raw log |
| `pz.it.color` | ANSI green/red/yellow result lines by default, unless `NO_COLOR` exists; explicit `true`/`false` overrides that default |
| `pz.it.useTaskConfiguration` | `false`; when `true`, forwards explicit runner `apocbr.*` properties and recognized service environment settings to the child |
| `pz.it.verifyStartupHooks` | `true`; generates the startup inventory checks. Set to `false` for a scenario-only run with strict scenario hook evidence still available. |
| `pz.it.steamPeerWorkshop` | Optional downloaded peer mod directory (Workshop item `3847446314`). Stages it inside the isolated cache and runs the Steam peer console dispatch assertion. |
| `pz.it.playerCapture` | `false`. Measures detached player capture, row projection and row diff using synthetic inventory and Lua data in the isolated server. |
| `pz.it.playerAllocation` | `false`. Profiles paired idle and sustained player capture windows, with JFR and separate server/worker counters. Use a dedicated isolated run. |
| `pz.it.npcSeating` | `false`. Starts the isolated NPC chair scenario with vanilla Muldraugh assets and NPC persistence disabled. |
| `pz.it.npcSeatingSimonMod` | Optional path to the Build 42 Simon MDs Tiles mod directory. Stages its assets and enables a second assertion for the exact overgrown folding chair. Requires `pz.it.npcSeating=true`. |
| `pz.it.npcSeatingLifestyleMod` | Optional path to the Build 42 Apocalipse Lifestyle mod directory. Loads its get-up XML in an isolated test mod. Requires `pz.it.npcSeating=true`. |
| `pz.it.npcZombieSimulation` | `false`. Streams an isolated map area and runs a native zombie encounter against a stationary NPC. |
| `pz.it.npcStairs` | `false`. Exercises stock north- and west-facing stairs using NPC move tasks in the isolated Muldraugh fixture. |
| `pz.it.npcIndoorRoutine` | `false`. Exercises an indoor resident choosing a downstairs day room, an upstairs bedroom and a morning return. |
| `pz.it.npcZombieSprint` | `false`. Stages a test mod overriding the sprint lunge XML and uses the `sprint1` gait. Requires `pz.it.npcZombieSimulation=true`. |

These are test-harness settings read only by test code. Production configuration
continues to belong in `AgentConfiguration`. Do not pass production database or
API settings into ordinary isolated runs. The configured-services task below
explicitly opts into its selected external settings.

### Human NPC stride and player packets

Run `mvn verify -Pserver-integration -Dpz.it.npcHumanStride=true` to enable
the human locomotion assertion. It uses an isolated, zombie-free world and
an assigned-task profile. A test-only observer at `ServerMap.preupdate`
issues `MOVE_TO` commands. The production NPC tick still owns pathfinding,
animation updates, and movement. The assertion compares native clip
displacement with committed steps on a clear route, checks square ownership
and stop, and covers walk, run, sprint, both signed limp blends, and running
after logical treatment with a subsequent unrelated hit. It removes the actor
on completion.

The observer serializes the production movement and gait packets and the
vanilla injury packet. It runs the native readers, binds the decoded state
to the fixture actor, and checks the flags, blend inputs, cached pace
modifiers, and the flags after the native movement-state transition.
`npc-human-stride.csv` records the steps, deferred movement, and selected
blend. This exercises the wire format and state application in the child
JVM. Delivery timing and rendered transitions on a connected client require
a separate client session.

### NPC indoor roaming

```powershell
mvn verify -Pserver-integration "-Dpz.it.npcIndoorRoutine=true" "-Dpz.it.verifyStartupHooks=false"
```

The test streams the Muldraugh fixture, registers an actor with a
`walk` module and the `indoor-wander` pattern, and changes the disposable
world clock from noon to evening to morning. It observes the actor's
normal scheduler without assigning a movement task. The resident must
settle on both floors, cross at fractional height, and stay in the home
building. The test restores the clock and writes `npc-indoor-routine.csv`.
The Windows run on Build `42.23.0-RC2` observed the resident reach an upstairs
bedroom after dusk and settle back in the downstairs living room after morning.
The fixture used stock Muldraugh rooms and a reachable indoor stair flight.

### NPC stairs

```powershell
mvn verify -Pserver-integration "-Dpz.it.npcStairs=true" "-Dpz.it.verifyStartupHooks=false"
```

After map streaming, a test-only observer registers stationary fixture NPCs and
assigns production `MOVE_TO` tasks on the simulation thread. Each actor ascends
and descends a stock flight. The observer checks incremental height, current
square, movement packet height, interruption and resumption, and settlement
at each landing. It also checks that combat territory follows the actor to
the new floor and rejects targets at the same coordinates on the other floor.
During descent it checks that a visible lower-floor zombie enters perception
before the NPC reaches the landing, that an occluded zombie stays unseen, and
that a visible zombie cannot be resolved as an attack target mid-flight.
A second detached NPC occupies the first upper landing while the mover
completes the ascent. The probe checks that both NPCs reach or remain at that
landing without the moving NPC having to retry. Evidence is written to `npc-stairs-trace.csv`.
The probe then puts a live zombie on the upper landing during ascent. It
checks that the blocked order fails, the NPC walks back down and settles on
the entry landing, and the occupied flight stays unavailable after the retry
cooldown. The focused corpse-cleanup regression separately exercises Jill
releasing a claim and each of Ada and Carlos selecting a nearby threat after
recovery. That regression uses world and combat doubles.
The blocked-flight probe passed on Windows with JDK 25 and game revision
`42.23.0 bda9fe80f6`. The disposable server shut down cleanly.
The fixture uses the default Java pathfinder and has no observing client.
With peer pass-through enabled, the Windows run on JDK 25 and game build
`42.23.0-RC4 07fd1381b1` completed both orientations, including the ascent
to the occupied landing.
Before the peer occupancy change, a run on Windows with JDK 25 and game build `42.23.0-RC2 a394c913e1`, both
orientations completed the round trip. The occupied landing stopped the NPC
at Z 0.993 and the same actor reached Z 1.0 after the blocker was removed.
The native zombie encounter scenario also passed in the shared server run.

### NPC zombie simulation

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dpz.it.npcZombieSimulation=true" "-Dpz.it.verifyStartupHooks=false"
mvn verify -Pserver-integration "-Dpz.it.npcZombieSimulation=true" "-Dpz.it.npcZombieSprint=true" "-Dpz.it.verifyStartupHooks=false"
```

The test-only observer runs on the owner thread after `ServerMap.preupdate()`
and counts calls to the original `IsoZombie.update()`. Each run streams the
Muldraugh fixture, selects an open strip, activates a stationary NPC and
spawns two real zombies. Ambient zombie spawning is disabled in the
disposable save. The encounter must walk, lunge, deal damage and complete the
native attack, while the zombie outside the encounter receives zero native
updates. The sprint variant requires the animator to select the test mod's
lunge node, which uses the stock `Zombie_Sprint06` clip with a custom scale.
Before the regular encounter, the fixture creates a separate companion actor
and zombie, obtains a real companion grant through the owner-thread exchange,
and executes the transformed `updateVisionRadius` with the companion's index
`-1`. A validated native NPC combat encounter must revoke the grant first;
a delayed movement report carrying the old token must neither move the zombie
nor obtain a new grant while native authority remains active. The fixture
retires those temporary actors before starting the original encounter.
After the zombie begins walking, the observer places the detached NPC on its
loaded square and seeds the zombie's remembered target and sight timer. The
next regular `IsoZombie.update()` must recalculate vision for player index
`-1`, keep the NPC target, advance toward it, and complete the native attack.
In the walking fixture, the observer calls the original weapon-hit entry point
and requests a native stagger. It verifies that
the zombie remains server-owned, applies no damage during stagger, and
then stands up from sitting and thumps a temporary fixture obstacle under
the same ownership. The observer removes that obstacle and verifies the
zombie resumes pursuit and damages the NPC. The sprint variant keeps its
uninterrupted lunge scenario.
The assertion deactivates the NPC and checks that the zombie leaves native
simulation before it removes the fixture actors. The run's
`npc-zombie-trace.txt` records states, animation nodes, movement and health.
This scenario uses no client connections.

On Windows with JDK 25, the selected original archive reported
`42.23.0-RC2 a394c913e1` (SHA-256
`99e9d7c5f055ca66de6bdf8d415734b2dfa9b436fd17762dfd02763f3b5b98fc`).
The stock encounter measured median increments of 0.098 tiles per update
in the unblended walk and 0.147 in the unblended lunge, 16 samples each.
The custom sprint node advanced 0.52 tiles per update in the two
unblended lunge samples. Both encounters dealt damage, completed the
attack, then stopped receiving updates when the NPC deactivated. The
uncontrolled zombie recorded zero native updates in both runs.

On December 10, 2026, the slotless-NPC sight check passed on Windows with
JDK 25.0.1 and the original 42.23.0-RC4 JAR
(`c01e7275185421bf7f772853fc33024b111f6dac51ff8d5fa7e2dfc02943cb16`).
The zombie retained its target, traveled another 4.62 tiles, and damaged the
NPC. The server logged no lighting index exception during this run and exited
cleanly. The probe, hook evidence, and console log are under
`target/server-integration/run-12642015869107305563`.

### NPC attacks on thumping and bumped zombies

```powershell
mvn verify -Pserver-integration "-Dpz.it.npcZombieSimulation=true" "-Dpz.it.npcGuardProtectedTargets=true" "-Dpz.it.verifyStartupHooks=false"
```

This mode uses the zombie fixture's streamed map with a guard running the normal
engagement and weapon modules. It presents one loaded zombie in ThumpState and
one in BumpedState. Each must take damage from the guard while remaining
outside the NPC zombie controller's ownership. The trace records the health
change for each target. There are no client connections in this fixture.

### NPC chair routine

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dpz.it.npcSeating=true" "-Dpz.it.verifyStartupHooks=false"
```

To also test Workshop item `2852704777`, point the fixture to a local copy of
its `mods/Simon-MDs-Tiles` directory:

```powershell
$simon = "Z:/SteamLibrary/steamapps/workshop/content/108600/2852704777/mods/Simon-MDs-Tiles"
mvn verify -Pserver-integration "-Dpz.it.npcSeating=true" "-Dpz.it.npcSeatingSimonMod=$simon" "-Dpz.it.verifyStartupHooks=false"
```

The fixture copies the Build 42 tile definitions and texture pack into its
disposable server cache and loads a companion mod with the exact `_60`
folding chair's seating entry from ApocalipseBR 10 Years Later. This fixture
requires no Steam connection. Both variants run in the shared server JVM as
independent assertions. Each requires native seating metadata for its placed
chair, checks the hook at `GameServer.doMinimumInit()`, and exercises the
same autonomous NPC lifecycle.

To cover the Lifestyle conflict, also pass `-Dpz.it.npcSeatingLifestyleMod=<path-to-mods/Lifestyle>`.
The test mod loads the original Lifestyle ground get-up XML without its Lua
or unrelated media. The assertion verifies the Lifestyle node is present
in the native `getup` state and records the loaded clip, deferred bone
frame count and measured displacement for each stock sit-down and get-up
direction. The production NPC must then seat and stand using those runtime
assets. The server-side assertion does not measure client animation playback.

After readiness, the test-only probe runs on the owner thread at the exit
of native `ServerMap.preupdate()`. It keeps the existing four Muldraugh
smoke cells relevant until their chunks integrate, places a stock chair
in a clear vanilla room, and registers and activates a healthy NPC with
the production `rest` profile module. The fixture starts with no zombie
population. The normal `GameServer.main` NPC hook drives sensing, behavior
selection, movement and seating, with a two-second seated interval.
The probe checks chair discovery, the seated and stand-up phases, the
native chair occupancy flag, and actor deactivation/removal. It removes
the chair and releases cell relevance after the scenario.

The run directory keeps `npc-seating-stock-trace.txt` and, when enabled,
`npc-seating-simon-trace.txt`, an error report on failure,
and the usual console, manifest and original-JAR hook evidence. The scenario
uses a synthetic profile registered in memory. It exercises the server-side
chair lifecycle. Published PostgreSQL profiles, Sargento G's tent, client
packet delivery and visible animations require separate coverage.

Validated on Windows with JDK 25 and the installed 42.23.0-RC2 archive
(`99e9d7c5f055ca66de6bdf8d415734b2dfa9b436fd17762dfd02763f3b5b98fc`).
In the Simon fixture run, the native catalog contained the companion mod
and the base game. Both assertions integrated 256 chunks, completed the sit
and stand phases, and released the chair. The dedicated server shut down
gracefully. Failsafe retains the agent hash and original-JAR hook evidence
with the run artifacts.

The run with both Simon MDs Tiles and the Lifestyle get-up fixture found
31 deferred-bone frames for each of the six sit-down and get-up clips.
Both chairs completed the front-entry lifecycle using the sampled
displacement. The left and right checks validate loaded animation data.

### GitHub Actions

Run **Project Zomboid server integration** from the repository's Actions tab.
The [workflow](../../.github/workflows/server-integration.yml) downloads Steam
app `380870` anonymously into a temporary Linux installation. The build job
uses the current runtime on the requested Steam branch (`public` by default)
and records its Steam build ID and original Linux JAR SHA-256. Each scenario
checks its download against those values. If Steam updates the branch during
the workflow and a scenario reports a mismatch, start a new workflow run so
the agent is built against the newer runtime.

The build job runs Surefire and packages the agent once. Each
[scenario job](../../.github/workflows/server-integration-scenario.yml) downloads
that agent and the compiled Maven classes, installs its own verified game
runtime, and calls Failsafe directly through the
[scenario script](../../tools/run-server-integration-ci.sh). Each server
records the agent hash, and the job verifies it against the build checksum.

The `players30-baseline` job runs the generic startup hook checks once and
uploads the baseline manifest, completion marker and measurements. Cell border,
entity removal off and LOS off wait for those inputs before running in parallel.
Moving-object attribution, parked vehicle cadence, chunk lifecycle, hook rollback,
PostgreSQL bootstrap and room registration can start after the build. Each job runs its registered
scenario assertions and retains the bytecode evidence they require. Experimental
world simulation and chunk storage replay remain outside the workflow.

GitHub-hosted runners can start up to five independent scenarios when the
build finishes and all three comparison scenarios once the baseline is ready.
The matrices can overlap on separate VMs. With a custom
`PZ_INTEGRATION_RUNNER` label, each matrix allows one active job. The setup
restores Maven dependencies as before and tries the runner's existing APT
indexes before refreshing them.
Each job runs at most one server at a time, with a 6 GiB heap limit by default
for streaming and room-registration workloads. Choose a heap that leaves room
for the operating system, JVM native memory and Maven. Cross-runner timing
deltas can include hardware variance.

The PostgreSQL check uses a fresh service container with a separate schema
owner and engine login. It applies the test copy of the manager's account
migration, `V2__Create_Server_Accounts.sql`, from `rbm4/pzmanager` commit
`622ccf093a0c592e46937fcffe4ae36b4c5e865f`. The engine starts through
Failsafe using local, disposable credentials. The workflow checks that
startup through the installed agent writes the administrator row with its
default role, and reads that row as the engine role. This covers account
bootstrap. Player persistence and dictionary storage require their own
schemas and scenarios. The streaming benchmarks use the isolated fixture
with PostgreSQL disabled.

The workflow run's **Summary** tab shows Surefire and per-job Failsafe totals,
with expandable results for named tests, startup hooks and gameplay assertions.
The PostgreSQL job outcome includes SQL verification. A failed matrix job
allows its peers to finish. Each job keeps its XML reports, runtime hashes,
hook evidence, telemetry and CSV measurements in a separate diagnostics artifact.

Pushes to `master` run all integration jobs and publish a GitHub release after
they pass. Manual runs are test-only by default. Select
**Publish the tested agent as the latest release** when dispatching from the
default branch to publish after a manual run.

Release builds use Maven version `0.1.<workflow run number>` and Git tag
`agent-v0.1.<workflow run number>`. Run numbers can skip when a run fails or
only validates. Reruns reuse the same version, and an older run cannot replace
a newer agent release as Latest. Local builds default to `0.1.0-SNAPSHOT`.
The publish job downloads the same build artifact verified by the scenario
jobs and checks its checksum again before attaching `apocbr-agent.jar`.
The release asset and local build output use the same filename.

#### Manual Steam prerelease

From the repository's **Actions** tab, open [**Release agent for Steam
pre-release**](../../.github/workflows/steam-prerelease-release.yml) and select
**Run workflow** on the default branch. You can use the default server heap
and run it without entering any values.

The build job downloads the current `pre-release` branch of dedicated server
app `380870` through SteamCMD. It records the installed Steam build ID and
the SHA-256 of `java/projectzomboid.jar`. Each server scenario verifies its
download against those values and fails if Steam has advanced the branch.
Start a new run to build and test the newer beta. After all integration jobs
pass on the default branch, the workflow
publishes `apocbr-agent.jar` as a GitHub prerelease tagged
`agent-v0.1.<workflow run number>-pre-release`. The release notes record the
Steam build and original JAR hash. GitHub's Latest link continues to point to
the regular release.

### VS Code configured-services task

The global file `C:\Users\ricar\AppData\Roaming\Code\User\tasks.json` contains
**Integration test ApocBR agent - configured services**, also the default test
task. Use VS Code's **Tasks: Run Test Task**, or select that label from **Run Task**.
It runs Maven `verify -Pserver-integration` from this repository, with the original
JAR, Java 25, streamed output and colors. Use the dedicated-server task as the
template for the PostgreSQL properties, database connection, local profile,
and shared API credential. The integration task explicitly enables the
account hooks with `apocbr.postgres.serverDatabase.enabled=true`.

The task sets `pz.it.useTaskConfiguration=true`. `IntegrationLaunchSettings`
then forwards its `apocbr.*` properties into the child JVM instead of forcing
PostgreSQL off or replacing the API endpoint/credential with the local receiver.
The task explicitly sets `apocbr.telemetry.endpoint` to
`https://plataforma.apocalipse.cloud/api/v1/telemetry`, overriding the local
profile's localhost default. Configure the shared credential with
`-Dapocbr.apiKey=...` in both local tasks. Recognized PostgreSQL and HTTP endpoint
environment overrides retain their runtime precedence. The isolated fixture
sets its own synthetic API key and disables the server Lua API bridge.

Edit database/API settings in this global task, following the run-task template.
The JDBC URL belongs in `options.env.APOCBR_POSTGRES_URL`, not a command-line
`-Dapocbr.postgres.url=...` argument. A captured failing Windows run received only
the URL through `?user=...`; its `&password=...` suffix was lost on the shell/Maven
command path despite the task's strong quoting. Passing the entire URL as an
environment value avoids that boundary and uses the agent's existing environment
override. The configured task's complete value was subsequently verified in a
real child JVM by fingerprint comparison without opening a connection or printing
credentials. Other ordinary `-Dapocbr.*` settings still pass through the task.
There is no `.integration-test.properties` loader. Credentials stay in the local
task configuration and are not copied into repository documentation. Task values
are a snapshot of the template, so update the integration task too when changing
the run task. Legacy PostgreSQL flags copied from that template do not activate
ports that the current agent has not implemented.

This opt-in task uses its configured database and APIs. Account bootstrap can
create/update `integration-admin` and server startup can make other account/role
queries or writes; it is not a read-only connection check. Supply the intended
test database with the real schema and grants before executing it. Its connection
configuration was wired and tested with synthetic settings; no connected-service
run was performed while adding the task. Integration runs with no opt-in keep the
original isolated defaults. Both modes retain a unique world/cache and force
PostgreSQL journal state into that run's artifact directory. Restart notification
remains off unless explicitly enabled in the supplied task settings.

`mvn test` and ordinary `mvn package` never run this suite. Use `verify` with the
profile so the shaded artifact exists before Failsafe executes. An explicit
integration run fails if its JAR/resources are absent; it does not report a
misleading success through skipped tests.
The profile forces a fresh unshaded project JAR before shading, so repeated
`verify` runs do not feed the previous shaded artifact back into the shader.

For colored interactive output, use `-Dpz.it.color=true` if your environment sets
`NO_COLOR`. Maven batch mode or output redirection may strip ANSI sequences even
when the test emits them; use an ANSI-capable interactive terminal, omit `-B`,
and, if necessary, set Maven's `-Dstyle.color=always`. PASS/FAIL/SKIP text remains
readable when colors are removed. The raw `console.log` is unaffected.

## Shared lifecycle

1. `ServerIntegrationIT` starts `ServerTestContext` once in `@BeforeAll`.
2. The context creates a unique directory under `target/server-integration/`,
   writes an isolated server configuration, allocates test ports and starts a
   loopback HTTP receiver. Test TCP/UDP ports are checked before launch; as with
   most external-process fixtures there is a brief allocation-to-bind race.
3. It packages only the test observer classes into `hook-probe.jar`, then launches
   the original game JAR with the production agent first and observer agent second.
   The child classpath contains only the selected game JAR and probe JAR. The JVM
   makes agent classes available through the agent mechanism. Unit-test doubles
   and JUnit classes are absent from the child.
4. With startup checks enabled, the probe reads the same `AgentModules` registry
   used by the production agent, writes its inventory, and loads enabled checks marked
   `loadBeforeStartup` without initialization, then invokes real `GameServer.main`.
   This includes the command registry `CommandBase` for `servercommand`.
   The probe loads that class without initializing the registry or issuing an
   RCON command. Scenario-only runs start the same server and observe naturally
   loaded classes.
5. The context waits for the vanilla `*** SERVER STARTED ****` message and checks
   child liveness and transformation/probe errors. This is a startup boundary,
   not a guarantee that a player has joined or every subsystem is ready.
6. `@TestFactory` discovers registered `ServerAssertion` providers for each run.
   With startup checks enabled, it also generates a test for each declared
   `HookCheck` and checks inventory coverage. They run sequentially against the
   same server. Disabled module checks are skipped with the configuration reason. Failures do not
   intentionally abort later assertions. Each result prints a colored status,
   name, and (for passes) elapsed time, followed by a suite summary.
7. `@AfterAll` sends `quit` through the child's console, waits for normal exit,
   and fails on a shutdown timeout or nonzero exit. Startup failure also invokes
   cleanup. A finally block terminates a remaining child and closes the receiver.

By default the fixture uses a fresh `agent-integration` server/world, `Public=false`,
`UPnP=false`, no mods/Workshop downloads, no RCON, Steam disabled, PostgreSQL
disabled, and automatic restart disabled. Agent HTTP endpoints are overridden
to loopback. Inherited `APOCBR_*`, `PZMANAGER_*`, Java option injection variables,
and `CLASSPATH` are removed from the child environment. With the explicit
configured-services opt-in, only recognized service environment overrides are
restored; Java option injection remains removed. The game installation is
used for runtime resources; ordinary game save/config output is redirected via
`-cachedir`. The fixture does not deploy patches or alter the original archive.

## Playerless streaming measurements

Set `-Dpz.it.streaming=true` to run the streaming assertion on the same
isolated child as the startup checks. The fixture uses a fixed world-generation
seed and four adjacent 64×64-tile server cells in Muldraugh. It requires an empty
server. Each of six cycles requests those cells, renews relevance for three
fully loaded simulation frames, withdraws the requests, and waits until the
cells have detached and the unload saves have drained. The first cycle records first-generation
work separately. The remaining five reload the saved area and contribute
to the reported median.

The `players30` profile requests the native relevance footprint of 30
synthetic positions in five clusters of six. Every renewal invokes
`ServerMap.characterIn(int,int,int)` with a 13-chunk grid width. The
positions are inside their overlap regions and request 45 distinct server
cells, with up to 2,880 chunks and 270 relevance calls per renewal. The five
clusters and their coordinates remain fixed between runs. The test still
uses an empty server, so this measures streaming volume and overlapping
relevance requests. Player LOS, player-driven spawning, packet downloads
and client state are outside the scenario.

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=players30" "-Dpz.it.heap=8g"
```

Run both sides of a comparison with the same profile and heap. The workload
ID, expected cell count, synthetic position count and heap are recorded in
`runtime.properties`. The existing four-cell fixture remains the default.
The test-only agent advises the original `ServerMap.preupdate()` and
`postupdate()` boundaries. After preupdate clears frame relevance, the driver
calls the same native `loadOrKeepRelevent(int,int)` method as the Lua streaming
bridge. It leaves disk load, worker recalc, cell integration, unload, chunk
save and release to the engine. It checks that every requested cell exposes
chunks, stays loaded during renewal, disappears after withdrawal, and that the
native integration, detach, save enqueue, worker save and release counts agree.
The request is a file in the run directory. The control code and its advice
live in the probe JAR and run only when explicitly enabled.

With the relevance and entity simulation hooks enabled, the scenario also
checks direct edits to the native relevance list and performs original-JAR
bucket removal with only the using-player index present. It verifies the native
tail swap and then removes the relocated tail. The run checks both optimization
counters and the two behavior checks in its artifacts. See the
[unload report](../reports/2026-11-23-unload-scan-and-async-review.md).

Use matched runs to evaluate a single optimization. The following example uses
the existing LOS worker implementation because cell integration and unload call
the LOS suspend/resume barrier:

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dapocbr.optimization.serverLos.enabled=false"
# Use the baseline directory printed by the first run.
$streamingBaseline = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dapocbr.optimization.serverLos.enabled=true" "-Dpz.it.streamingBaseline=$streamingBaseline"
```

The isolated streaming fixture forwards explicit boolean
`apocbr.optimization.<feature>.enabled` switches and records them in
`runtime.properties`. External service settings stay isolated. The comparison
checks the original game hash, seed, fixture ID, phase coverage and measured
chunk workload. The agent hash is recorded for each run so the same procedure
can also compare two builds. Change one optimization at a time and use identical
game files, JVM settings and host conditions. Repeat runs in alternating order
before attributing modest deltas to a patch.

`streaming.csv` contains cycle numbers, warmup markers, work counts and phase
calls, total nanoseconds and maximum call duration. The test prints the median
cycle total and maximum individual call duration, with baseline deltas when
requested. Phase timers are inclusive and can overlap. Map pre/post timers cover
all calls while a cycle is active, so their totals also respond to how many
frames a load or save takes. The three wall-time rows end at the server loop's
first observation of loaded, detached and save-drained state. They include
frame scheduling and wait time. The two cell handoff rows include queue wait,
background loading or recalculation, and the next server-thread handoff.
The loader measures native `LoadChunk` on the load worker, with separate
`LoadBrandNew`, `LoadFromDisk` and pending-buffer timings. `chunk.safeRead`
contains the `chunk.io.*` phases for lock lookup and read-lock acquisition,
path, open, size, buffer capacity, byte read, close and lock cleanup. The
file-open CPU sample is recorded where the JVM supports it and overlaps the
file-open wall sample. `chunk.writeWorker` measures native save-worker write
attempts and can be zero when every chunk is unchanged. The
`streaming-read-sizes.csv` file records total and percentile payload sizes
from the actual native reads. The probe requires
generation in the first cycle, matches the attempted load path to each loaded
chunk by count, and fails if a later cycle generates chunks or uses pending
save data after the prior drain. The save worker row separately measures
worker execution. First load refers to fresh game state and does not flush
the operating system's file cache. These timings are diagnostic, with correctness assertions as the
regression gate. The empty fixture covers native streaming without player
relevance, client downloads or live player LOS demand.
The initial Windows runs used Java 25.0.4 and original 42.22.2 JAR SHA-256
`3C4A7C5F149D784758C6FB5F8FA85F3A21D572E38BC081400E89035F8120D287`.
Both LOS settings passed all six cycles with 256 chunks per cycle and exited
cleanly. With LOS disabled, the median cycle took 2.52 s from request to
loaded, 86 ms in cell integration, 51 ms from release to detachment, and
204 ms from release to save drain. Time from the load queue to the recalc
queue was the largest measured load handoff. The LOS barrier was below
0.2 ms per cycle in both runs. The comparison exercises the barrier during
streaming with no player LOS jobs.
The first verified `players30` run loaded 2,880 chunks in all six
cycles. The generation cycle took 16.87 s from request to loaded and made
2,880 native generation calls. Each subsequent cycle read 2,880 saves and
made zero generation calls. Warm request-to-loaded median was 19.92 s.
The inclusive native saved-chunk method accounted for 19.38 s per warm cycle.
That method includes both file access and decode. Warm cell integration and
unload medians were 832 ms and 396 ms per cycle. The production slow-tick
telemetry attributed 1.14 s in one tick to cell integration and 513 ms in
another to cell unload during the simultaneous release. Use the raw phase
and telemetry files to distinguish load latency from work done in a single
simulation tick.
A matched `players30` run with
`-Dapocbr.optimization.entityRemoval.enabled=false` also passed all cycles.
Median cell unload rose from 396 ms with the index enabled to 515 ms with it
disabled. Chunk detachment moved from 381 ms to 501 ms. The initial run
recorded 16,206 indexed removals in one telemetry window. This is a scoped
unload comparison from one pair of runs. Saved-chunk read/decode time also
varied between runs, so total load-time differences lack isolated attribution.
Repeat in reverse order to check the unload effect.
## Vehicle pressure and seeded cell turnover

The `vehicles72` fixture initially loads 72 cells from a fixed Muldraugh
pool. Three warm cycles each select 54 previously generated cells using
`pz.it.vehicleSeed` (default `42220002`). The seed controls the request
and withdrawal order. Each cycle holds the complete selected area for 100
simulation frames, then withdraws relevance from nine cells every ten frames
while renewing the others. The final batch drains before the next cycle.

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=vehicles72" "-Dpz.it.heap=8g"
```

The isolated world uses `EnableVehicles=true` and `CarSpawnRate=5`.
The probe also enables the native test-only spawn override while this
scenario is active, so the fixture does not depend on the default spawn
probability. The run verifies at least 15 distinct native vehicles actually
update per cycle and checks the warm vehicle queue, worker SQLite load,
decode and owner-thread application. It also verifies normal chunk
integration, file reload without regeneration, unload and save drain.
`vehicle-pressure.csv` records the actual number of distinct vehicles updated,
held frames and staged withdrawal frames. `streaming.csv` records timed
vehicle stages and their invocation counts. The profile has no clients and
does not inject a synthetic callback delay.

Use the [42.22.2 vehicle audit](../reports/2026-11-22-vehicle-simulation-pressure.md)
for thread ownership, legacy optimization boundaries and the connected
packet and zombie scenarios.

### Chunk integration and detachment profiling

Add `-Dpz.it.chunkLifecycle=true` to the streaming command to time original
call sites inside `IsoChunk.doLoadGridsquare` and `removeFromWorld`. The
`chunk.lifecycle.*` rows contain owner-thread call counts and elapsed time,
including object callbacks, erosion and overlays, population, pathfinding,
and adjacency. Worker execution and file operations keep their own rows.

The three `chunk.lifecycle.load.*Traversal*` rows partition the chunk
activation body before, during, and after square traversal. The middle
segment includes the guarded erosion and global-object callbacks that
follow the square loop. The native pathfinding, global-object, reanimated
player, generator load, and loot callbacks also have individual rows.
Callback rows are nested in these segments. Sum only the three segments
when reconciling them against `chunk.integrate`.

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=vehicles72" "-Dpz.it.chunkLifecycleComparison=true" "-Dpz.it.heap=8g"
```

The comparison enables profiling and repeats the same 54-cell warm
footprint in four cycles. Its observer assigns chunks by coordinate parity
and reverses the assignment between cycles so both arms handle the same
locations. The vanilla arm uses the original operation while the optimized
arm executes the installed production hook. The test checks equal native
chunk work, comparable operation counts, less work, and lower normalized
wall time at the two changed call sites. The fixture also verifies retained
interior links and cleared cross-chunk reverse links, native container
fallback, saved reload, unload and save drain.
Results are in `chunk-lifecycle-comparison.csv` and `streaming.csv`.
See the [chunk lifecycle report](../reports/2026-11-22-chunk-lifecycle.md).

### Cell integration phases and object registration

On the original 42.23.0-RC1 JAR, add `-Dpz.it.cellIntegration=true` to measure
the seven phases of `ServerCell.RecalcAll2()` in `streaming.csv`. The probe
requires one sample per phase and requested cell. With
`-Dpz.it.chunkLifecycle=true`, `object-registration.csv` also records the
call count, total nanoseconds, and maximum call time by concrete object class
at the native `IsoObject.addToWorld()` dispatch site. The callback samples
are included in the chunk activation phase. The RC1 phase anchors are checked
against the original JAR by `CellIntegrationProbeTest`.

```powershell
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=players30" "-Dpz.it.cellIntegration=true" "-Dpz.it.chunkLifecycle=true" "-Dpz.it.heap=8g"
```

Add `-Dpz.it.cellIntegrationChecks=true` for a correctness run. At the first
activation boundary, the observer checks the cell and chunk flags, square
dirty flags, and exact set of distinct unexplored `RoomDef` instances. It
checks each room counter after load and unload. Use the same profiling flags
with checks disabled for both sides of a timing comparison. Pass the
control run directory as `-Dpz.it.streamingBaseline=...` on the candidate
run to report phase deltas. Keep the JAR, seed, heap, and workload matched.
The fixture uses synthetic player positions and the objects in the fixture
world. It exercises neither the user's mod workload nor the production
PostgreSQL network path.

Add `-Dpz.it.integrationWork=true` to enable cell and chunk profiling and
collect detail for the two warm integration hotspots. The observer counts
successful calls to `RecalcProperties()` and
`setBlockedGridPointers()` on the simulation thread inside the cell's
perimeter-neighbor phase. `perimeter-work.csv` reports calls, distinct square
instances, squares visited more than once, maximum visits per square, and
calls per distinct square. The probe releases the square references when
the fixture first observes all requested cells loaded.

The `cell.registration.*` rows in `streaming.csv` time the entity lifecycle,
container setup, container item processing, generator eligibility, and
generator index updates during the base `IsoObject.addToWorld()` path reached
from the chunk activation loop. These detail rows time the named native
implementations. Subtype overrides still appear in the existing whole-object
class totals. Native method timings are inclusive. The fixture requires
samples for the unconditional stages and reports zeroes for conditional
stages with no work. Use the same detail flags in both timing arms. Per-call
timing and square identity counting add overhead.

### Perimeter lookup and pointer A/B

Use the same 42.23.0-RC1 JAR, streaming profile, heap, seed and agent options
for all arms. The test-only `pz.it.perimeterComparison` flag enables integration
detail automatically.

- `VANILLA` calls the original getter on every request and checks whether
  repeated coordinates return the same square instance, including null reads.
- `REUSE` caches the default neighborhood getter's results within each
  synchronous perimeter-neighbor pass. The existing outer edge lookup and
  the preceding square-creation pass stay on their native paths.
- `REUSE_AND_FINAL_POINTERS` also queues the squares whose blocked pointers
  need rebuilding. It calls the native pointer method once per queued square
  after the pair updates and before chunk marking and activation.
- `PRODUCTION` observes the installed default-on agent module. Its assertion
  compares seam fingerprints against the same seeded `VANILLA` control.
  The other three modes disable the production module in the child JVM.

```powershell
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterComparison=VANILLA"
$seed = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterComparison=VANILLA" "-Dpz.it.perimeterSeed=$seed"
$baseline = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterComparison=REUSE" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.streamingBaseline=$baseline"
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterComparison=REUSE_AND_FINAL_POINTERS" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.streamingBaseline=$baseline"
```

The first run generates the source chunks. Each comparison arm copies those
same saved chunks into its own disposable world. Independently generated worlds
can have different square properties even with the same configured seed.
Add `-Dpz.it.streamingProfile=players30` to every command for the 45-cell
footprint. For registration and power profiling without the repeat-output
audit, use `-Dpz.it.integrationWork=true` on the streaming command.

`perimeter-comparison.csv` records requests and native lookups, requested and
executed pointer rebuilds, equal and changed repeat outputs, and a seam
fingerprint. The assertions compare each warm cell and cycle against the
VANILLA arm. The fingerprint includes the touched squares on both sides of the
seam, selected derived properties, collision/path/vision matrices, adjacency,
and blocked pointers. The candidate writes any differing cell and cycle IDs
to `perimeter-seam-differences.txt` and fails the assertion. The instrumentation
observes and fingerprints repeat outputs, so use the elapsed times for
diagnosis and the counts for work reduction. Keep equivalence and speed
acceptance separate when introducing a production hook.

Each audit run also records `cell.perimeter.audit.*` in `streaming.csv`.
The warm summary reconciles the outer `cell.integrate` timer with the
sum of its named phases. Audit setup and finalization run between phase
timers. Finalization includes boundary-square collection and fingerprint
encoding and hashing, which are nested timings. The assertions check
one sample per cell for each audit timer and report the remaining gap.
The seam probe also observes repeat outputs inside the perimeter phase.
Use a run without the seam audit to measure the installed game path.

The additional `cell.registration.*` rows cover per-item enqueue, insertion in
the simulation's process list, piped fuel lookup, and fridge/freezer lookup.
They overlap their enclosing registration timers. The `cell.power.*` rows
sample generator update and coverage, food aging, and container and square
power reads on the simulation thread during the full streaming cycle. These
rows can include work after activation and can legitimately have zero calls.

### Generator eligibility A/B

Both arms use the smoke streaming workload and the default production perimeter
module. A uses the vanilla eligibility check during chunk activation. B defers
the check for plain objects without mod data or a piped-fuel sprite. The test
probe records the affected chunk levels on the simulation thread. The original
generator coverage read builds the index for each pending level it visits and
uses the vanilla index thereafter. Unload discards pending levels outside that
coverage. The candidate lives in the integration-test agent.

On the first load, the probe places an unpowered fridge containing food. The
next five loads recover it from the save. After each integration, the probe
places a switched-off generator on the other side of the server-cell boundary,
switches it on, repeats coverage, advances its fuel accounting by one hour,
then turns it off and removes it. The probe checks fridge power at each
transition, refrigeration, stable repeated coverage, fuel use and cleanup
against the baseline. It also checks that the first coverage read materializes
the deferred fridge and a repeat does not rebuild its index.

Use an unmodified smoke seed, such as the source run of the perimeter A/B.
Both arms can regenerate the smoke world by omitting the seed argument.
For timing comparisons use the same saved chunks in both arms.

```powershell
$seed = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.generatorCoverage=VANILLA" "-Dpz.it.perimeterSeed=$seed"
$baseline = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.generatorCoverage=LAZY" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.streamingBaseline=$baseline"
```

`generator-coverage.csv` shows how much eligibility work remains during
integration and what first coverage pays back, with counts, elapsed times and
the gameplay results. The standard streaming output retains the same
registration, activation, food and container measures used by the perimeter
fixture. These timings describe an isolated smoke world with a forced generator
demand. Live PostgreSQL workloads and persisted active generators need their
own acceptance scenarios before adopting the candidate.

### Object registration A/B

The seeded smoke workload runs two independent candidates against a matched
`VANILLA` arm, with normal production perimeter settings. No seam audit
runs in these arms. The fixture saves eight containers holding 1,024 food
items and checks membership, native processing order and unload/reload.
It also drives duplicate additions and cancellation of a pending removal
through the transformed native item insertion method.

`SKIP_EMPTY_EVENTS` skips only the `AddedToWorld` event method when the
object has no receiving components. The hook checks that vanilla has
already set the lifecycle flag. `INDEX_ITEMS` indexes membership alongside
the vanilla ordered list for the synchronous chunk activation phase of one
cell. It measures index builds and cancels native pending removals through
the existing set. The fixture exercises native writes in this phase.
Before using an index with arbitrary mods, account for same-size direct
mutations of the exposed process list.

```powershell
$seed = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.objectRegistrationComparison=VANILLA"
$baseline = "target/server-integration/run-..."
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.streamingBaseline=$baseline" "-Dpz.it.objectRegistrationComparison=SKIP_EMPTY_EVENTS"
mvn verify -Pserver-integration "-Dit.test=ServerIntegrationIT" "-Dpz.it.streaming=true" "-Dpz.it.perimeterSeed=$seed" "-Dpz.it.streamingBaseline=$baseline" "-Dpz.it.objectRegistrationComparison=INDEX_ITEMS"
```

The default comparison records event and membership counts alongside total
cell integration, the perimeter and activation phases, the three chunk
activation segments, and pathfinding and collision registration. It leaves
per-call registration timers, per-object class profiling, and square audit
timers off. The component-recipient and item-order assertions still run.

For a separate diagnostic run, pass `-Dpz.it.objectRegistrationDetail=true`
to all arms. That adds event and membership times to
`object-registration-comparison.csv`, including index construction time in
the membership total, and enables `object-registration.csv` and the detailed
subphase timers. Compare arms with the same measurement mode. The candidates
and probes live in test sources.

### Cheap perimeter and square traversal diagnostics

Add `-Dpz.it.traversalDetail=true` to a streaming run. The diagnostic keeps
the cell and chunk phase timers, records counts in `traversal-detail.csv`,
and leaves per-call registration timings disabled by default. It does not
enable the seam fingerprint audit.

Perimeter counts track collision, pathfinding, vision, and navigation.
Distinct collision pairs are counted per cell pass using a reused primitive
set. A-to-B and B-to-A are separate entries. A pair shared by two independent
cell passes is counted once within each pass. There are no per-pair timestamps.

Chunk traversal counts square slots and present squares, object visits,
map and Lua callbacks, and static moving objects. The object-loop timer
starts at the first native object registration on each populated square
and stops before the tree check, covering the entire object loop including
inline fuel and water accounting. This time is nested inside
`chunk.lifecycle.load.squareTraversalAndCallbacks` in `streaming.csv`.
The diagnostic checks that counts reconcile and the object-loop time fits
within the traversal phase. Run comparisons with matching options.

For the test-only Lua bypass comparison, add `-Dpz.it.skipTraversalLua=true`.
This enables traversal diagnostics and bypasses only the square loop's
`LoadGridsquare` event. `MapObjects.loadGridSquare`, `LoadChunk`, and
new-square handling follow their native paths. The skip columns in
`traversal-detail.csv` distinguish the two square callback sites.

Directed matrix reuse defaults on. Use
`-Dapocbr.optimization.cellPerimeter.pairReuse=false` for its control arm. It tracks each
directed pair and matrix within the existing owner-thread perimeter pass.
The first calculation calls the original matrix method. Property refresh,
navigation and final blocked-pointer rebuild still run in their existing
order. The pair set scope ends at the perimeter boundary, and calculations
outside that pass use vanilla.

Use `-Dpz.it.perimeterComparison=PRODUCTION` with the matched vanilla
seam baseline for correctness. Run the seeded
`-Dpz.it.objectRegistrationComparison=VANILLA` fixture with the pair-reuse flag
toggled in separate processes to measure phase totals with seam fingerprinting
off. Use traversal diagnostics separately to count actual matrix writes
and verify Lua call-through.

### Detailed unload attribution

Enable `-Dpz.it.unloadBreakdown=true` with the isolated streaming fixture.
The test-only probe writes `unload-postupdate.csv`, `unload-cell.csv`,
`unload-phases.csv` and a UTC clock anchor. It reconciles exclusive owner
time and lifecycle counts with the independent streaming probe. The detailed
timers can affect fast callbacks, so pair the run with a probe-off control.
See the [unload attribution and worker decision](../reports/2026-11-23-unload-attribution-plan.md)
for stage definitions, search units and concurrency scenarios.

For a lower-overhead run enable `-Dpz.it.unloadSampling=true` instead.
The test child writes a JFR recording and the runner validates and exports
the native unload intervals and their samples. Add
`-Dpz.it.unloadSearchWork=true` to measure native array comparisons without
instrumenting individual comparison steps. Run an otherwise matched control
with the profiling settings omitted.

### Entity bucket removal A/B

Run the same packaged agent and fixture with the index disabled, then enabled.
The third probe records native bucket visits, append and remove calls,
native comparisons, fallback reasons, index builds, and elapsed time in bucket
fan-out, object entity ID lookup, unregistration and meta allocation.
The test also drives a real original-JAR bucket through a known sequence of
adds, tail swaps, re-addition and shrinkage and checks its ordering after
every operation.

```powershell
$fixture = @('-Dpz.it.streaming=true', '-Dpz.it.streamingProfile=players30',
    '-Dpz.it.heap=6g', '-Dpz.it.unloadSampling=true', '-Dpz.it.unloadSearchWork=true',
    '-Dpz.it.bucketUnload=true')
mvn verify -Pserver-integration @fixture '-Dapocbr.optimization.entityBucketRemoval.enabled=false'
$baseline = 'target/server-integration/run-...'
mvn verify -Pserver-integration @fixture "-Dpz.it.streamingBaseline=$baseline"
```

The focused CSVs are `unload-buckets.csv`, `unload-bucket-fallbacks.csv` and
`unload-entity-phases.csv`. Counts compare actual engine mutations; wall times
are diagnostic and exclude workers. Entity unregister, fan-out, ID work,
meta allocation, and mutation timers may nest. Use instrumented timing
comparisons only between runs with the same probe options.

### Experimental world simulation

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=vehicles72" "-Dpz.it.experimentalWorldSimulation=true" "-Dpz.it.heap=8g"
```

This opt-in scenario packages the experimental classes only into the test
observer JAR. It uses the original 42.22.2 vehicle update and part-update
entry points and forces a parts pass for matching engine doors in both arms.
The worker writes the existing part's elapsed-time field. The field is volatile
in this test JVM, including its direct vanilla save/load accesses. The worker
updates it only if it still matches the value at submission. One pending
result per part uses a volatile completion flag so the server can skip busy
work and consume a completion once without waiting during a scheduled pass.
The server can see the previous completed clock until the worker writes it.
A due result resets the vehicle's brake accumulator when the server consumes
it, which can be a later parts pass. The fixture drains results between
timing windows and before releasing cells.

The worker publishes the elapsed minutes with its result. The server then
resolves and invokes the existing `Vehicles.Update.EngineDoor` function with
the original vehicle, part and elapsed-minutes arguments. Existing overrides
use the same function name. This uses the experiment's completion handoff
because vanilla's queued event dispatcher handles event subscribers, while
vehicle scripts use named Lua functions. The callback can run on a later
parts pass or during the fixture drain. Results for a part no longer attached
to its vehicle are discarded. Spawn and other update hooks follow their
original paths. The held-job case substitutes an observed override through
the real Kahlua lookup and verifies the expected arguments, published native
timestamp, server thread, and exactly one delivery. Coverage is headless.

`experimental-world-simulation.csv` reports alternating inline and worker
32-frame windows within each warm cycle, with scheduler median and p95 time, the p95
span between the fixture's server-map preupdate and postupdate hooks, offers,
admissions, completions, busy observations, and the separate end-of-window
drain count and time. The scheduler and span timings include dispatch
and measurement overhead. They do not cover the entire server tick or measure
a full vehicle update offload. The assertion checks that both arms execute,
without requiring the worker to be faster.

### Parked vehicle cadence comparison

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=vehicles72" "-Dpz.it.parkedVehicleComparison=true" "-Dpz.it.heap=8g"
```

After 35 held frames in each cycle, the test observer alternates between the
production selector and the original selector result in four 16-frame
windows. It reverses the order on odd cycles. Both arms run in the same child
JVM against the same loaded world. The test requires equal vehicle-frame
opportunities, checks the actual scheduled callbacks against the original
bucket's frame and object ID, and verifies that motion and pending part work
restore full cadence before restoring the vehicle state. Over the three warm
pairs, the median on/off ratio must be below 1.0 for both vehicle callback
wall time and total scheduler wall time including setup. The test reports
setup and update plus postupdate separately and verifies the cadence counters
in telemetry from the child.
`vehicle-cadence.csv` retains all four windows for each cycle. The statistical
gate is opt-in and represents the controlled parked workload.

To start the server without the optimization installed, omit
`pz.it.parkedVehicleComparison` and pass
`-Dapocbr.optimization.parkedVehicle.enabled=false`. The paired observer is
test-only and requires the production hook to have been installed.

## Moving-object scheduler scenario

The moving-object test uses the 45-cell fixture for one full load and unload.
It holds the loaded area across a telemetry window boundary and delays
one native `BaseVehicle.update()` on the scheduler thread by 750 ms. The vehicle callback still runs. The
fixture verifies normal unload and save drain and looks for the spike in the
actual telemetry received from the child. It checks that `update.vehicle`
records the spike in the window and in that window's slowest tick, and that
the other three vehicle callbacks also report calls. The normal warm-cycle
streaming benchmark remains separate. The test-only delay is available only in the isolated test JVM.

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=players30" "-Dpz.it.movingObjects=true" "-Dpz.it.heap=8g"
```

The scenario forwards `-Dapocbr.telemetry.movingObjects.enabled=true` to the
child. Enable this independently on a dedicated server for detailed
attribution. The callback timers are reported as
`simulation.movingObjects.callbacks.<stage>.<kind>`, where the stages are
`preupdate`, `frameStep`, `update` and `postupdate`. Kinds are player,
vehicle, animal, zombie and other. Animals are classified before players
because they extend the player type. At the scheduler level,
`simulation.movingObjects.cpu.update` and `.cpu.postupdate` measure thread
CPU where available. The `startFrame` wall timer measures the preceding
bucket setup independently.

The callback rows report inclusive wall time and overlap the parent scheduler
phase and any nested Lua. CPU time measures the scheduler owner, and short
operations can fall below the JVM clock resolution. These hooks measure
server-loop execution, so postupdate on an optional animation worker is
outside their scope. The fixture exercises a real vehicle without players
and validates attribution for a controlled stall. It does not reproduce
the production mod set or establish the production stall's cause.

On Windows with the original 42.22.2 JAR, the fixture reported a
758.2 ms slowest tick, 755.4 ms in the scheduler update, and 753.9 ms in
`callbacks.update.vehicle` on that same tick. The window reported 293 CPU
samples for 293 scheduler updates. The injected callback returned normally,
and the fixture completed unload, save drain and graceful shutdown.

## Moving-object workload with simulated remote players

Run the isolated original-JAR server with the same 45 cells as the
`players30` streaming profile. This scenario registers real `IsoPlayer`
instances with the server player list, online-ID map, and LOS manager after
the cells load. It applies short remote position updates on the server
thread and emits periodic world sounds during movement. Nearby animals use
native behavior and forced zombies use the game's population path. Natural
chunk population and vehicles remain enabled.

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=players30" "-Dpz.it.movingObjectLoad=true" "-Dpz.it.heap=6g"
```

| Setting | Default | Accepted range |
| --- | --- | --- |
| `pz.it.movingObjectLoad.players` | 30 | 1–30 remote players |
| `pz.it.movingObjectLoad.animals` | 120 | 0–120 additional Angus cows |
| `pz.it.movingObjectLoad.zombies` | 120 | 0–300 additional zombies |
| `pz.it.movingObjectLoad.frames` | 360 | 30–600 measured frames per workload |
| `pz.it.movingObjectLoad.vehicle` | true | Add one vehicle and send physics updates during the moving workload |

Set both population inputs to zero to use whatever the loaded chunks
produce. Set `pz.it.movingObjectLoad.vehicle=false` to use their vehicle
population without the fixture car. The workload measures idle players
first, then moving players and the fixture vehicle,
with 60 warmup frames before each measurement. It uses one world, so game
state and population can evolve between workloads. The probe counts how many
of the forced animals and zombies are still active on each measured frame.
It then removes its actors and verifies native chunk unload and save drain.
The existing injected-delay test is a separate scenario.

- `moving-object-load.csv` has one row per measured simulation frame, using
  the production timer totals on the server thread after map postupdate.
  It includes surrounding simulation, cell and zombie population timers,
  elapsed and thread CPU scheduler timers, and each callback stage and kind.
  The `_ns` columns use nanoseconds. The timestamp is the sampling time after
  map postupdate, before the remaining server-loop work.
  The fixture also saves any collected rows if its workload times out.
  The vehicle columns capture observed movement, the original server
  packet dispatch duration, the fixture vehicle callback duration, and the
  number of Bullet substeps reached on that frame.
- `moving-object-load-summary.csv` gives p50, p95, max, total time and
  how many frames registered a sample for each phase. For a worst frame,
  compare CPU with wall time in that row, then inspect its callback columns.
  Parent, child, CPU and Lua measurements may overlap. On hosts with a coarse
  thread CPU clock, compare CPU and wall time across a group of frames.
  HTTP phase summaries include per-callback call counts and maximums for
  their reporting windows.
- The run retains the normal HTTP telemetry and startup hook evidence.
  Scheduler frames are recorded even when none reaches the production
  slow-tick threshold. The short runs can finish within an HTTP reporting
  window, so use the frame CSV for workload-specific timings.

The scenario starts after login. For the fixture car it serializes a vanilla
vehicle physics packet and invokes the original packet dispatcher with a
synthetic authorized sender. Dispatch runs after map preupdate, separately
from the incoming-queue phase. The empty RakNet connection list puts socket
ingress, outgoing relay, and the queue drop policy outside this scenario.
Coverage is remote-player simulation and LOS, world sounds, and native
moving-object stages on the vanilla map. Dedicated-server zombies normally
bypass the scheduler buckets. Consult the population and surrounding phase
rows alongside the scheduler callbacks.

In the original server, the socket receive loop runs on the network thread.
The main loop drains high-priority and player updates before vehicle physics.
Both vehicle physics packet types share the normal queue. The loop checks
its 70 ms elapsed budget before every group of ten physics packets and
discards the unprocessed tail when over budget. A drop therefore identifies
a saturated incoming iteration. The same warning can follow unrelated
high-priority packet work. Accepted physics packets can serialize state
for relevant connected recipients on the server thread and take the
connection send-buffer lock and the shared RakNet send lock before native
send. This fixture times the receive dispatcher with zero recipients.

The outer 100 ms update limiter resets its schedule when over three
periods behind. The incoming queue drains and the ready-cell integration
loop run without a per-iteration work cap. The active Bullet world has
a separate fixed-step accumulator for 10 ms substeps with no explicit
substep-count cap. Interpret that path using the recorded Bullet call
count and the server mode being profiled.

The Windows 42.22.2 run with 120 forced animals, 120 forced zombies and
one moving car measured 360 frames per workload. All 360 moving frames
applied an authorized vehicle update, moved the car, and ran its callback.
There were 135 active animals, 465 active zombies and 32 vehicles.
Scheduler update p95 was 7.64 ms idle and 7.22 ms moving. The moving peak
was 61.97 ms, with 57.59 ms in player updates, 0.11 ms in the vehicle packet
dispatch and 0.02 ms in the driven vehicle callback. The scheduler measured
15.63 ms of thread CPU on that frame. Bullet calls were zero throughout.
The 30-second telemetry window containing the peak reported 57 ms of
young-generation collection time. Window data cannot timestamp the pause
within the callback. The test completed chunk unload, save drain and
graceful shutdown.

An earlier Windows run with the original 42.22.2 JAR, 30 forced animals,
and no fixture vehicle completed
720 measured frames, unloaded the fixture cells, drained saves, and shut
down cleanly. All 30 players changed position on every measured moving
frame. There were 44 active animals, 28 vehicles, and 458 active zombies.
Scheduler update p95 was 4.80 ms idle and 3.30 ms moving. The longest
measured scheduler update was 9.77 ms. The largest whole tick in the
captured telemetry was 1,458.12 ms during cell integration. A separate
60-frame-per-workload run with both forced populations set to zero also
passed. Its loaded cells supplied 24 animals, 33 vehicles, and 328 active
zombies. Absolute timings depend on the runtime, hardware, and sampled
world state.

### Chunk download format and burst baseline

Run the opt-in format assertion on the players30 streaming workload:

```powershell
mvn verify -Pserver-integration "-Dpz.it.streaming=true" "-Dpz.it.streamingProfile=players30" "-Dpz.it.chunkDownloadBurst=true" "-Dpz.it.heap=4g"
```

The first loaded cycle queues eight requests per simulated connection at the
30 fixture positions. The dedicated server uses the original
`PlayerDownloadServer.update()`, download worker and `SentChunk` packet encoder.
The test supplies a recording RakNet peer and does not create live connections
or start clients. It checks recipient and worker identity, reassembles every
fragment, inflates the payload, checks the version, length and CRC, and compares
every byte against the original owner-thread serializer on the same loaded
chunk. Duplicate or missing responses fail the test.

After the baseline packets pass their format checks, the fixture seeds the
same distinct chunks with modData and submits the same 240 requests again.
It adds a stair flag to each saveable square, a builder entry and a nested
overlay table to each serializable object, and nested movable metadata to
objects with containers. It adds a BasementDig marker to one object per
populated negative-Z level when available. The fixture uses shapes from the
installed mods and deliberately applies them more broadly. It adds no tiles
or levels, runs neither mod, and restores the edited keys before releasing
the cells.

`chunk-download-burst.csv` and `chunk-download-burst-mod-data.csv` each
record one row per payload. Deduplicate `update_ns` by lane when reporting
server-thread download update time. `serialize_ns` times the exact
`IsoChunk.SaveLoadedChunk` call inside the lane's update. `delivery_ns` runs
from the start of the update to its last recorded fragment and includes
worker queueing. The owner-thread format oracle runs before the timed
updates in each arm. `chunk-download-mod-data-coverage.csv` records the
seeded square and object counts and Z range for each distinct chunk.
The baseline always runs first. This is a diagnostic comparison of one burst
per arm. Live client decoding, concurrent mutation, and the production
base's topology, objects and inventories require separate coverage.

On Windows with Java 25 and the original 42.22.2 JAR, run
`run-7014677649815155766` matched 240 native chunk payloads, including 32
multipart downloads. The 30 server-thread download updates totaled 48.01 ms.
Per-lane update p95 was 3.75 ms and max was 4.94 ms. Per-download delivery p95
was 5.01 ms and max was 7.22 ms. This is one baseline burst with the current
server-thread serialization path.

The paired run `run-14227127983473359492` covered 90 distinct chunks and
seeded 6,226 saveable squares, 10,144 serializable objects, and movable data on
82 container objects. It reached Z=-1 through Z=2 and placed one BasementDig
marker. All 240 requests per arm matched native bytes. Total uncompressed
payload across requests grew from 743,757 to 7,477,840 bytes. Serialization
p95 was 0.676 ms before seeding and 0.683 ms after. The maximum was 1.89 ms
in both arms. Delivery p95 was 5.37 ms before seeding and 7.75 ms after.
This fixture did not reproduce the multi-second serialization stall.

### JVM pauses and allocation during moving-object updates

The moving-object scenario adds UTC epoch milliseconds for the scheduler
update entry and exit to each frame row. Its child console includes GC and
safepoint events with epoch-millisecond timestamps. Match each event's
interval to `schedulerStartEpochMs` and `schedulerEndEpochMs`, then inspect
the scheduler CPU and callback wall timings for the same frame.

`schedulerAllocatedBytes` is the delta of the server thread's Java heap
allocation counter across that scheduler update. A value of `-1` means
the counter was unavailable. This covers the scheduler, including Java and
Lua work it calls. Native memory, worker allocations, and allocations
outside the scheduler are outside this counter.

Append `"-Dpz.it.movingObjectLoad.jfr=true"` to enable the Java Flight
Recorder profile in the isolated child. The recording is bounded to 128 MB
and written to `moving-object-load.jfr` on graceful shutdown. The profile
samples heap allocation stacks and CPU execution, and records GC pauses
and longer monitor and park events. Use the CSV timestamps to restrict
analysis to the relevant part of the workload because the recording also
includes startup, fixture setup and shutdown. An allocation sample's
weight is an estimate of bytes allocated at the sampled site. These JFR
views summarize the whole recording.

```powershell
& .\jdk\bin\jfr.exe view allocation-by-site <recording.jfr>
& .\jdk\bin\jfr.exe view contention-by-site <recording.jfr>
& .\jdk\bin\jfr.exe view gc-pauses <recording.jfr>
```

The profiled Windows 42.22.2 run completed 720 measured frames and graceful
shutdown. The scheduler allocated a median of approximately 212 KB per idle
frame and 211 KB per moving frame. Its 73.61 ms high frame contained a
66.82 ms G1 evacuation pause. The largest sampled allocation site was
`Float` boxing in `Stats.get` through thermoregulation.
`AnimalSynchronizationManager.setSendToClients` allocated set entries as
well. These sites describe the isolated fixture. Connected relay allocation
needs a workload with active clients and recipients.

#### Player and animal allocation breakdown

Add `"-Dpz.it.movingObjectLoad.entityAllocations=true"` to the moving-object
scenario to record allocation and call counts inside the native actor updates.
The test observer records only on the scheduler thread while the scheduler
update is active. It measures the player update, remote-player branch,
inherited character update and stat calculation. Animal columns also cover
behavior, data update, growth checks and perception. It uses the original
methods and their existing scheduling.

Each `*_bytes` column is the sum of allocations across all calls to that
scope on the frame. Divide by the corresponding `*_calls` total for bytes
per call. Child method totals overlap their parents. Growth is inside
animal data, stats are inside the character update, and the character
update is inside the corresponding entity update. A value of `-1` means
the JVM thread-allocation counter was unavailable. Use this opt-in probe
to locate allocations and use JFR to identify the allocating call stacks.
For scheduler timings comparable to the normal workload, leave this
per-call probe disabled.

In the Windows original 42.22.2 run with 30 simulated players and 135 active
animals, each actor ran once per frame over both 120-frame windows. The
moving window averaged 451 bytes per player update and 106 bytes per animal
update. Player stat calculation accounted for 147 bytes per player update
and animal perception for 34 bytes per animal update. Animal data and growth
recorded zero bytes in both windows. Use the per-call figures when comparing
against a server with a different actor cadence.

For an A/B comparison of the actor allocation module, run the same
`players30` moving-object profile and allocation probe twice with
`-Dapocbr.optimization.actorUpdateAllocation.enabled=false` and
`-Dapocbr.optimization.actorUpdateAllocation.enabled=true`. Keep the other
optimizations enabled. In the Windows original 42.22.2 comparison, each arm
measured 120 idle and 120 moving frames. Both arms ran 30 players per frame.
The off arm averaged 137 animal update calls per frame and the on arm 140.

| Moving window | Disabled | Enabled |
| --- | ---: | ---: |
| Player update bytes per call | 406.05 | 235.65 |
| Player stat calculation bytes per call | 147.20 | 68.55 |
| Animal update bytes per call | 103.64 | 87.86 |
| Animal perception bytes per call | 34.33 | 34.73 |
| Scheduler bytes per frame | 26,392.60 | 19,374.80 |

Both runs passed and shut down gracefully. The idle window measured
28,772 and 22,336 scheduler bytes per frame. Perception allocations were
approximately flat in this fixture. The packaged original-JAR smoke test
also exercised stat writes, saturated and changing animal acceptance, and
dirty-ID reuse with the feature off and on.

#### Character stat lookup comparison

Use the same packaged agent and run the scenario twice with
`-Dapocbr.optimization.characterStats.enabled=false` and
`-Dapocbr.optimization.characterStats.enabled=true`. Leave JFR on for both
runs. Each child starts from the same fixture settings in an isolated world.

```powershell
$fixture = @('-Pserver-integration', '-Dpz.it.streaming=true',
    '-Dpz.it.streamingProfile=players30', '-Dpz.it.movingObjectLoad=true',
    '-Dpz.it.movingObjectLoad.jfr=true', '-Dpz.it.heap=6g')
mvn '-Djar.forceCreation=true' package
mvn failsafe:integration-test failsafe:verify @fixture '-Dapocbr.optimization.characterStats.enabled=false'
mvn failsafe:integration-test failsafe:verify @fixture '-Dapocbr.optimization.characterStats.enabled=true'
```

Compare `schedulerAllocatedBytes` across the measured idle and moving
frames. Use the JFR pause intervals over the same measurement ranges.
The CSV separates scheduler-only allocation from process-wide collections.
The fixture checks default reads, updates, and a native save/load round trip
in both arms. The hook inventory confirms installation in the enabled arm.

On Windows with Java 25 and a 6 GiB heap, the two runs measured 720 frames
each. Both used the same game and agent JAR hashes, 30 simulated players,
120 forced cows, 120 forced zombies, and one fixture vehicle. Chunk-driven
populations varied between the isolated worlds.

| Scheduler measurement | Hook off | Hook on |
| --- | ---: | ---: |
| Median allocated bytes, idle | 209,632 | 40,656 |
| Median allocated bytes, moving | 208,768 | 38,688 |
| Total allocated bytes, both workloads | 159,139,272 | 32,686,472 |
| Moving update p95 | 6.614 ms | 6.924 ms |
| Moving update max | 12.845 ms | 11.981 ms |
| JFR stop-the-world GC pauses in the measured windows | 0 | 0 |

The heap-allocation difference was 79.5% over the sampled frames. JFR
captured 52 scheduler allocation samples whose stacks included
`Stats.get` in the baseline and zero in the enabled run. Remaining sampled
paths included region cell ID boxing, boxed writes through `Stats.set`,
and allocation of candidate arrays in the LOS hook. Pause frequency and
scheduler elapsed time need longer or more memory-constrained runs to
characterize separately. The test-only `pz.it.movingObjectLoad.youngMiB`
setting selects G1 and sets the young generation size with `-Xmn`.
For a constrained-heap comparison, use the same values in both arms, such
as `-Dpz.it.heap=3g` and `-Dpz.it.movingObjectLoad.youngMiB=64`. The runtime
manifest records both inputs.

With an adaptive 3 GiB heap, the 720-frame pair allocated 158.75 MB with
the hook off and 38.37 MB with it on. Neither run collected during the
measured windows.

The fixed-young-generation pair used a 3 GiB heap, a 64 MiB G1 young
generation, and 240 frames per workload. Both runs passed. The baseline
had 140 animals, 468 zombies, and 32 vehicles. The enabled run had 130
animals, 447 zombies, and 39 vehicles.

| Measured during the two workloads | Hook off | Hook on |
| --- | ---: | ---: |
| Median scheduler allocation, moving | 208,160 bytes | 39,096 bytes |
| Total scheduler allocation | 105.76 MB | 24.75 MB |
| JVM stop-the-world GC pauses | 3 | 1 |
| Total JVM GC pause time | 26.47 ms | 10.60 ms |
| Scheduler frames overlapping a GC pause | 2 | 0 |

These GC counts describe one short pair under controlled heap pressure.
The allocation drop repeated under adaptive and constrained settings. Region
cell ID boxing through `DataRoot.getCell` remained the largest sampled
scheduler allocation site with the hook enabled in all three comparisons.

#### Region cell lookup comparison

Run the moving-object fixture in both arms with
`-Dapocbr.optimization.characterStats.enabled=true` and JFR enabled.
Change only `-Dapocbr.optimization.regionCellLookup.enabled`. Repeat the
adaptive 6 GiB and 3 GiB runs with 360 frames per workload and the fixed
64 MiB young-generation run at 3 GiB with 240 frames per workload.

Before sampling, the child exercises the original region selector against
two independent roots. It checks misses, cell identity after creation,
vanilla chunk traversal, reset isolation and repopulation. The hook
inventory checks the constructor, lookup, insertion, and reset boundaries
against the original JAR. The worker still exchanges entire roots through
the existing buffer handoff.

The Java 25 Windows runs keep the character-stat lookup enabled and use
the same shaded agent and original game archive within each pair. Compare
server-thread allocation in measured scheduler frames and count JFR pause
events only inside the matching idle and moving measurement windows.
The seeded layout and forced populations are held constant. Vehicles and
naturally spawned populations can differ between disposable worlds.

| Adaptive heap | Median bytes per moving update, off → on | Total scheduler allocation, off → on | JVM GC pauses, off → on |
| --- | ---: | ---: | ---: |
| 6 GiB | 41,544 → 31,424 | 40.03 → 30.22 MB | 0 → 0 |
| 3 GiB | 40,024 → 31,848 | 38.18 → 32.47 MB | 0 → 1 |

The adaptive 3 GiB enabled run recorded a 57.28 ms GC pause that overlapped
an idle scheduler update. In the 3 GiB fixed-young pair, with a 64 MiB
young generation, the median moving allocation fell from 40,096 to
31,288 bytes. Total scheduler allocation went from 25.76 to 19.07 MB
across 480 frames per run. The baseline recorded one 11.72 ms JVM pause
and the enabled run recorded two totaling 23.00 ms. None overlapped a
scheduler update. Both fixed-young runs used the same saved agent JAR and
matching test probe in an isolated build directory.

All six integration runs passed with graceful shutdown. JFR sampled the
boxed cell lookup eight times across the three baseline runs and recorded
zero samples with that stack in the enabled runs. The allocation reduction
repeated across the pairs. The observed pause counts and elapsed scheduler
outliers varied across runs.

#### Combined allocation optimization comparison

The comparison switches the character-stat lookup, region-cell lookup,
animal growth gene key, blend direction reuse and LOS perception buckets
together. The fixture records `schedulerAllocatedBytes` and
`mapPostupdateAllocatedBytes` separately. The latter brackets native
`ServerMap.postupdate()` and includes the loaded-chunk blending path.

```powershell
$fixture = @('-Pserver-integration', '-Dpz.it.streaming=true',
    '-Dpz.it.streamingProfile=players30', '-Dpz.it.movingObjectLoad=true',
    '-Dpz.it.movingObjectLoad.jfr=true', '-Dpz.it.movingObjectLoad.youngMiB=64',
    '-Dpz.it.movingObjectLoad.frames=240', '-Dpz.it.heap=3g')
$gcOptions = @('characterStats', 'regionCellLookup', 'animalGrowthGene',
    'blendDirections', 'perceptionBuckets')
mvn '-Djar.forceCreation=true' package
foreach ($enabled in @('false', 'true')) {
    $flags = $gcOptions | ForEach-Object { "-Dapocbr.optimization.$_.enabled=$enabled" }
    mvn failsafe:integration-test failsafe:verify @fixture @flags
}
```

The fixture exercises the native growth calculation on a cow, verifies
the direction pairs and public enum array ownership, and checks perception
bucket ordering, misses, and invalidation. The real LOS and map updates
also run throughout the workload. The combined A/B measures the total
effect of the switches. Heap pressure, enabled features and natural
world populations affect the pause timings.

The Windows original-JAR A/B used the same shaded agent, a 3 GiB heap
and a 64 MiB G1 young generation. Each run completed 480 measured frames,
save drain and graceful shutdown. The baseline had 143 animals, 462 zombies
and 31 vehicles. The enabled run had 143 animals, 483 zombies and 26 vehicles.

| Measurement | All five off | All five on |
| --- | ---: | ---: |
| Moving scheduler median allocation | 209,464 bytes | 23,504 bytes |
| Total scheduler allocation | 105.86 MB | 13.61 MB |
| Median map postupdate allocation | 8,776 bytes | 1,256 bytes |
| Total map postupdate allocation | 4.14 MB | 0.52 MB |
| JVM GC pauses during measurement | 2 | 1 |
| Total JVM GC pause time | 10.67 ms | 13.27 ms |

The enabled run also recorded a 507.35 ms moving scheduler update.
It spent 31.25 ms of measured thread CPU and had no overlapping JFR GC
pause. Player update accounted for 342.02 ms elapsed and animal update
for 162.13 ms on that frame. This pair demonstrates lower allocation.
The cause of the wall-time gap and the production effect on latency remain
open.

## Chunk storage replay

After a completed playerless streaming run, the Windows
[replay script](../../tools/Test-ChunkStorageReplay.ps1) can compare the
retained chunk files with a fresh, loopback-only PostgreSQL instance. Supply
an existing PostgreSQL binaries directory. The script initializes a new
data directory under `target/chunk-storage-replay/`, loads serialized chunk
bytes as `bytea` with a migration role, and reads them with a separate
SELECT-only role. It stops that cluster on completion.

```powershell
./tools/Test-ChunkStorageReplay.ps1 -StreamingRun 'target/server-integration/run-...' -PostgresBin 'Z:/postgresql/bin'
```

The four modes reuse the same chunk payloads and check every returned byte.
The vanilla-shaped file baseline uses one open, length lookup and read per
chunk. The second file mode uses a read-only `FileChannel`. SQL uses
one reused loopback connection with either single-row or 64-row requests,
following `pg_prewarm` of the heap, index and TOAST relations. Each mode runs
one discarded warmup and five measured rounds. The replay prints total access
time and the median of round-level p95 request durations. Those request
percentiles refer to a file, a single SQL row, or a 64-row request,
respectively. The test excludes connection acquisition, persistence writes,
native decoding and simulation. The real-server comparison remains the
acceptance boundary for any storage change.

### Measured results and implementation boundary

The 45-cell Windows run exercised 2,880 native saved reads on each of five
reloads. Native `SafeRead` spent 22.00 s per median warm cycle. Of that,
the file-open phase took 21.34 s, byte reads 480 ms, length queries 86 ms,
and acquiring the read lock 1.4 ms. The final cycle carried 9.34 MB of
serialized bytes in total, with a 2,677 B median chunk, 7,440 B at p95,
and a 20,103 B maximum for that cycle. These values describe the fixture's
world state and its own serialized payloads.

The CPU-instrumented repeat measured 21.83 s of file-open wall time and
1.41 s of loader CPU time per median warm cycle. The metrics overlap and
the Windows thread CPU clock increments at a coarser granularity. The
difference is consistent with off-CPU delay or scheduling, without
identifying a particular filesystem filter or cause. In the same repeat,
four warm cycles rewrote all 2,880 files and the other rewrote 2,869.
The detached replay therefore has different recent-write conditions from
the live reload.

The replay checked 2,880 files totaling 9.36 MB from the completed run. On
local PostgreSQL 17.6 with 256 MB of shared buffers, the median for the full
set was 97 ms with batches of 64 and 342 ms with one query per chunk. The
resident file baselines were 154 ms for the vanilla-shaped calls and 153 ms
for `FileChannel`. The detached file replay preloads the fixture's expected
bytes and runs after the game exits. Its file timings cannot establish the
cause of the much longer file opens in the live loader. The timings also
exclude native decoding and world integration, so the SQL delta is a storage
comparison on this host.

The [live comparison](#live-chunk-storage-ab-benchmark) uses the native
`IsoChunk.LoadChunk(wx, wy, ByteBuffer)` buffer input. A batched variant
could fetch detached bytes at cell admission and let the native loader
own decode and handoff. Bound both pending data bytes and in-flight requests. Preserve
the current pending-save buffer's precedence, verify world/coordinate and
revision before consumption, and expire a result when its cell is cancelled
or an intervening write supersedes it. An isolated read-through experiment can
fall back to the current file path on misses and errors while retaining local
saves as authority. Database authority would also require durable revisions,
write ordering, transitional recovery, and tests for shutdown and restart.

Compare throughput and tails with concurrent writes and a working set that
exceeds cache. Prewarming is advisory and cached blocks can be evicted.
Virtual threads are an option for waiting on JDBC, while query count, pool
limits and round-trip time still govern the fetch. Keep decoding on the
native owner. [PostgreSQL pg_prewarm](https://www.postgresql.org/docs/17/pgprewarm.html) · [JDK 25 virtual threads](https://docs.oracle.com/en/java/javase/25/core/virtual-threads.html)

## Disk-to-PostgreSQL chunk migration

Run the four-cell disk fixture, then pass its completed run directory to the
existing replay script with the experimental engine verification switch.

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dpz.it.streaming=true"
./tools/Test-ChunkStorageReplay.ps1 -StreamingRun 'target/server-integration/run-...' -PostgresBin 'Z:/postgresql/bin' -VerifyEngineMigration
```

This keeps one original-JAR child per Maven invocation. In the second pass
the script creates a separate database and distinct migration-owner and
engine roles inside its disposable PostgreSQL cluster. The fixture creates
a minimal `player_rel.server` registry before startup and checks that the
engine provisions its dataset under the configured server ID. The fixture copies
255 of the baseline's 256 files into the new run directory. It requires the
first cycle to read the disk seed and generate the one absent chunk, then
requires five reload cycles to decode every chunk from a buffer after save
drain, with zero native file reads or writes. The verifier checks the exact
coordinate set in PostgreSQL, migration history and byte-identical legacy
files. All writes stay in the disposable database and test run directory.
The child shuts down through the regular suite lifecycle. The observer loads the
lazy map-download worker without initializing it to check the two transformed
methods. The scenario checks original-JAR origin and helper linkage after
streaming, including the loader and saver classes that load during the run.
It also verifies that the shared journal heartbeat reports native worker
queues, separate JDBC and assembly timings, committed baseline records,
database downloads, and mutation marks, coalescing, and changed rows with
player persistence disabled.
The mutation fixture executes native transient-object, ordinary-object,
and corpse removal paths. It checks that transient and no-op removals
leave the mark count unchanged while a removed corpse marks its square.
It checks that all 256 cold coordinates skip SQL, then checks 1,280 warm
map reads in 80 batches with one lease per cell. The download burst checks 240
native replies across 30 connections in 30 batched reads, including the
connection identity and request number. Detached scratch rows check a
database miss, a native-only chunk, an all-removed square set, a malformed
baseline, and a revision change between assembly and the native fallback.
The scratch probe compares the startup index scan with commit publication
for signed coordinates and checks cell invalidation on a square write.
The native-only batch probe checks window splitting, repeated coordinates,
prepared native buffers, and a missing coordinate.
Save checks verify cross-chunk commits, bounded lease use, detached pending
reads, and whole-checkpoint rollback when a square violates a constraint.
A scratch batch checks that failing one checkpoint retries its valid peer
and that a subsequent save of the same coordinate commits in order.
A scratch save sequence verifies that a metadata-only update sends no square
payloads, edited slots send only their delta, an identical cached save skips
JDBC, and a failed save leaves the committed comparison snapshot intact.
A watermark-only save verifies that earlier square mutations are covered and
a newer mutation remains visible.

Add `-VerifySaveBatches` to the replay command to benchmark detached
checkpoint writes after the migration fixture. It copies the captured native
blobs and square records into scratch tables in the disposable database.
Every run starts with half the coordinates absent and half with an older
checkpoint, including changed square bytes and obsolete slots. It compares
the per-chunk transaction pattern with bulk transactions on one and four
virtual threads. A transaction contains up to 16 chunks and 8 MiB of
detached data. The replay checks native bytes, baseline revisions and square
rows after each measured round. It reports loopback medians and a separate
64-chunk run with 50 ms injected before each measured JDBC call. This
experiment measures the SQL handoff after capture. The live queue, connection
pool contention, unload latency and recovery are outside its scope.

To exercise the manager-owned schema, pass `-ManagerMigration` with the paths to
the manager's V63 and V64 SQL files in order. The script applies both files in
the disposable database as `apocalipsebr`. The child then uses
`pz_server_01` without a migration URL. The fixture checks that engine schema
history was never created, the existing dataset is reused, and a second
registered server's row at the same chunk coordinate stays unchanged.

The migration fixture also enables the V3 square shadow projection. The owner
places objects in 48 distinct ground squares and applies four native color
changes per square for 12 frames. It removes one fixture object, waits for
the square writer to drain, and records a fresh vanilla encoding for each
square. The parent queries all 48 rows using the engine role and checks exact
byte parity, hook installation, coalescing, and zero capture gaps. The
`chunk-square-metrics.properties` artifact separates owner capture time,
detached payload bytes, worker commit time and worst capture-to-commit lag.
Both experimental projections are enabled in this fixture. The square
statistics cover this bounded synthetic workload and exclude JVM allocation
measurement, weather, direct Lua mutations, and database reads for downloads.

Windows, Java 25, original 42.22.2 and PostgreSQL 17.6 passed in
`run-2168610972228219217`. All 48 rows matched native square bytes. The
workload produced 2,357 dirty marks, 220 captures and 8,382 payload bytes.
Owner capture totaled 5.04 ms, with a 1.24 ms maximum frame. The writer spent
52.54 ms across 28 database batches, with a 10.70 ms maximum
capture-to-commit delay. There were zero capture gaps and no queued or
in-flight square writes at graceful shutdown.

With V4 enabled, `run-17948233268595816391` exercised 255 disk imports,
one generated miss, and 1,280 subsequent PostgreSQL reloads. All 1,280
reloads used the square records and passed the native length and CRC check.
There were 1,492 baseline publications and no rejected payloads.
`chunk-square-load-cost.csv` measures the loader call including the JDBC
lookup, reconstruction and native decode. The square-backed calls totaled
1.44 s wall time and 77,221,832 allocated bytes on the loader thread,
or 1.13 ms and 58.9 KiB per load. The separate fallback group is the initial
disk/generation cycle and is not a matched PostgreSQL blob comparison.
The square read fixture has no live clients and does not measure the
potential savings from changing unload serialization.

### PostgreSQL download burst

The isolated migration scenario enables the default-off PostgreSQL download
switch for its second streaming cycle. A recorded-peer fixture changes one
square in each of eight already published chunks and calls the native square
hot-save notification. It waits for the incremental writer to commit before
starting 30 connections with eight requests each. There is no native
checkpoint between those edits and the burst.

The fixture reassembles each native `SentChunk` stream, validates its
version, length and CRC, and checks that it contains the exact modified
native square bytes. Unrelated live square state can differ from the
committed checkpoint. Only `PlayerDownloadServer.update()` is included in
the main-thread serialization count. The JDBC-backed packets must make
zero `SaveLoadedChunk()` calls there. The fixture also checks that returning
the payloads does not grow the vanilla request-buffer pool.

On Windows with Java 25, original 42.22.2 and PostgreSQL 17.6,
`run-13381230682919971878` delivered all 240 payloads with zero
server-thread `SaveLoadedChunk()` calls and no pool growth. The 30 server
updates totaled 1.31 ms. Delivery p95 was 99.65 ms and the maximum was
103.48 ms, including worker queueing, database work and packet assembly in
the recording-peer fixture. The run also passed all 1,280 square-backed
map reloads and graceful shutdown. This is a hot-coordinate burst across
eight chunks, with no connected vanilla client or forced database failure.

## Live chunk storage A/B benchmark

One Failsafe test drives the same native streaming fixture with the shaded
agent and original game JAR. It starts one disposable loopback PostgreSQL
cluster at 256 MB of shared buffers and runs four worlds sequentially, with
one dedicated-server child alive at a time. Each child quits through the
normal server lifecycle before the next starts.

```powershell
$env:JAVA_HOME = (Resolve-Path ./jdk).Path
mvn verify -Pserver-integration "-Dit.test=ChunkStorageBenchmarkIT" "-Dpz.it.postgresBin=Z:/postgresql/bin"
```

The default workload is the 45-cell, 2,880-chunk `players30` fixture. Add
`-Dpz.it.streamingProfile=smoke` for four cells. Give the runner the location
of PostgreSQL's `initdb` and `pg_ctl` and an installation that provides
`pg_prewarm`. On Linux run under an ordinary OS account that can initialize
the disposable cluster. The engine and migration owner roles use generated
fixture databases. The test disconnects and stops the cluster on exit.

| Comparison | Disk control | Experimental PostgreSQL |
| --- | --- | --- |
| Generate and persist | Empty world, first generation and file saves | Empty world and database, first generation and PostgreSQL commits |
| Read legacy saves and persist | Read seeded files and save to disk | Read the same seeded files and migrate to an initially empty PostgreSQL table |
| Warm reload and persist | Five subsequent file reloads and saves | Five subsequent PostgreSQL reloads and saves |

Both seeded arms use the disk generation arm's exact set of chunk files.
The fixture pauses after each save drain. Before timing the next cycle, the
runner reads every file for disk cache preparation or calls `pg_prewarm` for
the PostgreSQL heap, primary index, and TOAST heap and index. Preparation time
and bytes or warmed blocks appear in separate CSVs. Prewarmed pages can be
evicted during the run. The live hook uses one query per coordinate and the
regular save worker. The 64-row query timing belongs to the detached replay.

The report under `target/chunk-storage-benchmark/run-*` contains the comparison
CSV, per-cycle timings, cache preparation and paths to each server's logs and
hook evidence. The generation and migration rows have one sample per arm.
Warm rows show the median of five cycles. The report includes request-to-loaded,
release-to-detached, release-to-save-drained, native chunk loading, integration,
save-task time, and storage-write time. Store timing includes the native
checksum/write check on disk or SQL upsert and commit on PostgreSQL.
`chunk.loadWorker` measures native `IsoChunk.LoadChunk`, so PostgreSQL lookup
time is included in request-to-loaded and excluded from that native-only row.
Save drain includes fixture frame observation. The correctness checks cover
source selection, full coordinate coverage, preserved legacy bytes, the
original-JAR hook invocations and normal shutdown. Timings are diagnostic.

The Windows run with original 42.22.2 and PostgreSQL 17.6 passed both
fixture sizes. The full 2,880-chunk run is
`target/chunk-storage-benchmark/run-15819614825557161225`. Its five prewarmed
reloads reached loaded state in a median 2.52 s for both stores at this
precision. Median release-to-save-drained time was 0.80 s for disk and 1.70 s
for PostgreSQL. The storage-write phase measured 0.51 s and 1.44 s,
respectively. The PostgreSQL cache preparation logged 534–1,404 warmed
blocks per reload outside the timed cycles.

### Chunk allocation and retention profiling

Add `-Dpz.it.chunkAllocation=true` to a streaming or chunk-storage benchmark
run. The child records `chunk-allocation.jfr` with the JDK 25 profile and
post-GC object counts. The test uses G1. Use the same seed, heap, and profile
for each comparison arm.

- `chunk-allocation-windows.csv` records process allocation counter deltas
  from request to loaded and from release to save drain. The timestamps
  bound matching windows in the JFR recording. The counters cover JVM work
  on all reported threads, including activity outside chunk code.
- `chunk-allocation-stages.csv` records platform-thread allocation deltas for
  cell integration, the synchronous perimeter pass, chunk activation,
  native load, detach, and save. Nested stage totals overlap. The
  platform-thread save counters exclude the asynchronous PostgreSQL batch
  workers. Use JFR stack samples to see allocation from those workers.
- Post-drain checkpoints after the first warm and final reload force GC
  outside the load and save windows. The CSV reports the resulting live heap
  and direct-buffer use. PostgreSQL rows also report pending save bytes,
  in-flight batches and retained checkpoint bytes. Fresh-only arms have a
  single post-drain checkpoint.
- JFR weights estimate allocation at sampled sites. Post-GC heap measures
  live objects at a checkpoint. Six loads of one footprint exercise drain
  and reuse. They cannot establish long-running retention under player churn.

```powershell
mvn verify -Pserver-integration "-Dit.test=ChunkStorageBenchmarkIT" "-Dpz.it.postgresBin=Z:/postgresql/bin" "-Dpz.it.streamingProfile=smoke" "-Dpz.it.heap=6g" "-Dpz.it.chunkAllocation=true"
```

#### RC1 allocation review on Windows

JDK 25.0.1, G1, 6 GiB maximum heap, original 42.23.0-RC1, and the same
shaded agent were used in each arm. The four-cell footprint had 256 chunks.
Warm results cover five reloads, or 20 cell integrations and 1,280 chunk
operations. All arms passed with graceful shutdown.

| Perimeter configuration | First perimeter pass across four cells | Warm perimeter bytes/cell | Warm cell integration bytes/cell |
| --- | ---: | ---: | ---: |
| Entire perimeter module off | 99,504 B | 24,527 B | 259,188 B |
| Lookup and pointer reuse, pair reuse off | 360,928 B | 24,559 B | 251,640 B |
| Default, all three enabled | 767,744 B | 13,079 B | 247,904 B |

Pair reuse added 406,816 B in the first measured perimeter cycle versus
lookup and pointer reuse alone. It lowered warm perimeter allocation on
every reload. The final post-GC heap was 0.61 MiB above the pair-off arm.
The pass clears square references and matrix entries at the boundary and
retains backing capacity on the owner thread.

PostgreSQL 17.6 used the disposable loopback server and prewarmed seeded
reloads. JVM-wide allocation in the load window was 51,072 B/chunk from
disk and 86,651 B/chunk from PostgreSQL. In the release-to-save-drain window
it was 32,722 B/chunk from disk and 60,695 B/chunk from PostgreSQL. On first
generation, the same save window allocated 31.66 MiB on disk and 46.75 MiB
on PostgreSQL. Those first-load figures are excluded from the warm averages.

JFR sampled PostgreSQL tuple buffers on the load worker and parameter
encoding and SQL parsing on the virtual batch-save threads. Sample weights
estimate allocation, and the stage counters from the native save worker
only cover that platform thread. The workload passed the drain check
with zero outstanding save bytes and batches after each PostgreSQL cycle.
The seeded checkpoint cache used 1.04–1.05 MB over the warm cycles, within
its 16 MiB cap. Final direct-buffer use was 2.06 MiB on both storage arms.
The full post-GC heap grew by 12.58 MiB on disk and 13.66 MiB on PostgreSQL
between the first and final warm checkpoints, so the short run does not
establish a long-running heap plateau.

Results are in
[`target/chunk-allocation-perimeter-summary.txt`](../../target/chunk-allocation-perimeter-summary.txt)
and the
[storage allocation summary](../../target/chunk-storage-benchmark/run-16701997652588200754/allocation-summary.txt).
The storage directory includes markers that identify the individual JFR
recordings and CSVs.

## Room registration

Open the [Project Zomboid server integration](https://github.com/rbm4/apocalipsebr-zomboid-patches/actions/workflows/server-integration.yml)
workflow and look for `room-registration-ab` under the independent scenarios.
The job runs three disposable dedicated servers sequentially on the same runner
using the same original game JAR and packaged agent.

| Arm | Indexed room lookup | Scoped Lua commit |
| --- | --- | --- |
| `room-registration-vanilla` | Off | Off |
| `room-registration-indexed` | On | Off |
| `room-registration-scoped` | On | On |

Compare vanilla with indexed to isolate lookup cost. Compare indexed with
scoped to isolate the removal of world-wide passes from explicit Lua commits.
The job summary displays both comparisons in a single timing table. Download
`pz-integration-room-registration-ab-<attempt>` for per-arm CSVs, runtime
hashes, test reports and server logs.

The test-only probe runs after readiness on the native server thread from
`ServerMap.preupdate`. It creates rooms through the direct editor, then grows
them through the real Lua VM. Seven cycles each cover interior and
cross-border growth. The border case verifies that both sides resolve to the
same room and that the neighboring cell's unrelated room keeps its ID and live
object. A separate prepared edit removes buildings from one owner and inserts a
building in another. The probe cleans up the fixture buildings. The scenario
uses an isolated world without connected clients, BasementDig, or loaded-square
repair.

`room-registration.csv` records full editor elapsed nanoseconds and pass
counts, including local checks and rebuilds outside the global passes. The
assertion requires the original three global validations and final global
rebuild on direct calls in all arms. Scoped Lua growth must run zero global
passes. The assertion also verifies the transformed original-JAR call sites.
There is no wall-clock pass threshold.

## Player capture measurements

```powershell
mvn verify -Pserver-integration "-Dpz.it.playerCapture=true" "-Dpz.it.verifyStartupHooks=false"
```

The test probe runs after readiness from the original `ServerMap.preupdate()` on
the server thread. It reconstructs disposable offline players and uses the
packaged live snapshot, item tracker, relational projection and row diff.
The fixture uses vanilla `Base.Apple` items and nested player Lua modData with
distinct text values. The CSV includes an empty baseline, inventory-only cases
with 250, 2,000 and 4,000 items, a modData-only case with 1,024 text values, and
a combined case. The warmup is recorded separately. Each case compares a baseline
with a fresh capture after adding a synthetic player modData marker. Temporary
players are discarded before the probe finishes. No login, mods, Steam, Workshop,
or PostgreSQL services are needed. The scenario uses the isolated fixture.

`player-capture.csv` reports elapsed nanoseconds, JVM thread-allocated bytes,
snapshot and graph budget estimates, and row counts where applicable. The JVM
counter is cumulative allocation during each stage, including objects that become
unreachable before it ends. Fixture creation and CSV output sit outside the timed
stages. Projection includes row indexing. Projection and diff are invoked directly
on the test thread so their samples exclude SQL, worker queueing and JDBC alias
lookups. The reported bytes are independent of retained heap and serialized size.
A budget failure keeps the attempted charge and the metrics collected up to that
point. The assertion requires the 4,000-item fixture to complete with the default
32 MiB snapshot ceiling. The measurements have no allocation or timing thresholds.

The same opt-in also runs a separately reported correctness fixture with two
vanilla apples. It changes one apple's condition and age in separate captures.
Each edit must produce exactly one update to the expected column and stable item
ID. An unchanged capture and a capture after restoring both values must produce
zero row changes. The probe projects the detached snapshots after the live item
has been restored to exercise snapshot isolation. The check writes
`player-capture-item-delta.txt` and runs outside the measured workloads. It also
compares rows before and after a round trip through the snapshot's journal serialization.

### Sustained player allocation

```powershell
$fixture = @('-Pserver-integration', '-Dpz.it.playerAllocation=true', '-Dpz.it.verifyStartupHooks=false')
mvn verify @fixture
mvn failsafe:integration-test failsafe:verify @fixture '-Dpz.it.reportsDirectory=target/failsafe-player-allocation-repeat'
```

The second invocation reuses the packaged agent, starts a fresh server and
retains a separate Failsafe report. Match the JAR, JDK, heap and fixture settings
when comparing builds. Run the one-shot player capture and exact condition/age
regression separately with `pz.it.playerCapture`.

The probe uses the same original `ServerMap.preupdate()` entry point. It warms
one idle, one full-graph and one direct-item window, then measures each arm
three times in a single isolated world with a fixed world seed. Each arm targets
four seconds. The full-graph arm offers a capture
every 250 ms for a disposable offline player with 2,000 apples. Captures
alternate between unchanged inventory and one condition edit. The server
captures live state and a test-owned platform worker projects, indexes and
compares the detached snapshot. It keeps one capture in flight, skips missed
slots and leaves one cadence interval for the last job to finish. Actual elapsed
time includes any remaining drain and the next vanilla tick. Idle windows hold
the same fixture and baseline without requesting captures. Vanilla ticks
continue throughout the comparison.

The direct-item arm uses the same inventory size, edit, cadence, and worker.
It reads the known item's condition on the server thread and hands a detached
scalar to the worker. The test-only cache compares against the last committed
condition. For a change, it calls the production delta SQL writer with one
row against a transactional JDBC double. The assertion requires zero snapshot,
projection, indexing, and diff work in the measured direct cycles. Outside
those windows, a full-graph oracle checks row parity and the fixture injects a
write failure to verify rollback, retry, and suppression of unchanged values.
`player-direct-condition.txt` records those assertions. This experiment covers
a known item and column. Production item discovery, scheduling, journaling,
and real PostgreSQL execution are outside its scope.

Four additional windows compare 250 plain apples with 250 items in a
mixed inventory with two nested bags, 250 apples with 1,024 small player and item
Lua values, and 250 apples with 64 opaque buffers of 4 KiB each. The fixture
checks projected inventory and Lua counts, opaque bytes and dictionary
provenance after a live buffer edit, and exact condition-column changes on the
same stable item ID. Captures and comparisons use packaged production code.
These windows exclude database calls, the production mutation queue and journal
I/O, connected clients and server mods.

Each run directory retains the recording, fixture settings, JAR hashes and CSVs.

- `player-allocation-windows.csv` reports process allocation rate, server-thread
  share, worker bytes, workload counts and allocation per capture, item and projection. GC
  pause durations are clipped to each window. The last naturally observed
  post-GC heap value is blank when unavailable.
- `player-allocation-stages.csv` records per-capture elapsed time and thread
  allocation for capture, projection, indexing and diff. It also records the
  snapshot and graph budget estimates and projected and changed row counts.
  For direct cycles, the capture columns measure the scalar read and the
  direct-write columns measure the worker operation, including the JDBC double.
- `player-allocation-sites.csv` and `player-allocation-classes.csv` rank JFR
  allocation samples by estimated bytes, with server, worker and other-thread
  lanes. Sampling weights and cumulative JVM allocation counters are different
  measurements. The process and thread counters include fixture and server work
  within the measurement window.
- `player-allocation-summary.csv` reports min, median and max across measured
  windows. The four 250-item shapes each have one window per run. Fixture
  correctness and evidence presence are asserted. Allocation, GC and timing
  values are diagnostic.

## Automatically discovered hook checks

`AgentModules.all()` is the single production module registry. `AgentModule`
requires a `hookChecks()` declaration; enabled modules use the default null
`disabledReason()`, and conditional modules report their actual configuration
state. This metadata is read from the already initialized module instances in
the child JVM, not separately instantiated or inferred from test configuration.
The declarations describe installation contracts only; they do not add runtime
control APIs or change instrumentation/lifecycle ordering.

Every new declaration automatically produces a separate test on the next run
with startup hook checks enabled. There is no second test-side target list or per-hook test file
to maintain. The probe rejects duplicate module/hook identifiers or empty module
check lists. The lightweight unit checks validate this inventory without starting
a server. Declare additional contracts when adding hooks to an existing module.

Generated tests are labeled `Startup hook`. Missing transformed-class evidence
is reported as SKIP with `Not observed at startup; hook installation unverified`.
This avoids failing startup checks for targets that load later; it does not prove
that an absent target is lazy or correctly instrumented. Observed targets still
fail for an incorrect original-JAR source or missing declared helper invocation.
Probe, transformation and server-health errors remain failures. Scenario-specific
`assertHook` calls remain strict and require evidence. This startup inventory does
not establish complete hook coverage; unobserved hooks need a later trigger or
dedicated validation.

The player/payload port also has a separate packaged-agent probe that deliberately
loads its original-JAR targets without initialization and verifies declared helper
invocations and class origins. That probe is not a server startup or gameplay
scenario; it does not add forced player-class loading to this shared fixture.
See the [player validation record](../features/postgresql-players.md#validation-and-remaining-acceptance).

Each generated test checks post-transformation bytecode observed inside the child
JVM. It verifies the target's code source is exactly the configured original JAR
and finds the declared method-to-helper invocation. Currently enabled checks are:

| Game method | Agent helper |
| --- | --- |
| `GameServer.main` | `TelemetryServerLoopMetrics.beginIteration`, `recordVanillaTick`, `finishVanillaIteration` |
| `Event.trigger` | `TelemetryRegistry.recordLuaEvent` |
| `ItemQueryJava.inform` | `ModUpdateRestartNotifier.onUpdateDetected` |

The lag diagnostics modules also declare checks for the original Workshop
entry point, Steam pump, shutdown thread, event context, Kahlua VM call and
server phase methods. Checks inspect classes observed during normal startup.
The suite does not force these gameplay classes to initialize or enable Steam
to trigger a Workshop query. Focused fixtures cover the query continuation and
Lua attribution paths.

This is stronger than matching a module-registration log: transformation can
fail or match no method after registration. The observer does not transform
bytes itself. It inspects loaded `zombie.*` classes after the production transformer
and records those containing calls into the agent, before JVM class definition.
`HookInstallationAssertion` also checks module-registration messages and rejects
observed transformed target classes with no active declared check. Server
readiness supplies the additional actual-startup check.

This is not automatic inference of intended behavior. An undeclared change inside
an already covered class can escape the target-coverage guard; the hook author
must add the corresponding `HookCheck`. Hooks that do not call agent helpers need
another meaningful assertion strategy. The current PostgreSQL declarations check
primary bootstrap/lifecycle/shutdown entry points, not every account operation;
they are skipped in the default fixture because PostgreSQL is disabled.

This assertion does not trigger Workshop updates or verify its HTTP behavior.
It does not establish PostgreSQL hook installation (disabled here), client
login/logoff, profile loading, persistence, mod downloads, or shutdown data
durability. Telemetry requests are captured if the server runs long enough for
the normal 30-second reporter interval, but delivery is not an initial assertion.

## Adding assertions in a dedicated integration-testing session

Create a public no-argument class in the `integration/assertions` package:

```java
public final class TelemetryDeliveryAssertion implements ServerAssertion {
    public String name() { return "Telemetry emitted by the running server"; }

    public void verify(ServerTestContext server) throws Exception {
        server.await("telemetry delivery", Duration.ofSeconds(60),
            () -> !server.telemetrySnapshots().isEmpty());
        // Parse the captured JSON and assert meaningful scenario-specific values.
    }
}
```

Add its fully qualified class name on its own line in:

```text
src/test/resources/META-INF/services/cloud.apocalipse.pz.agent.integration.ServerAssertion
```

Use a unique descriptive name. Providers are sorted by name for stable reports,
but assertions must not rely on that order or another assertion's success.
Do not start a server in the provider constructor or `verify`. Shared fixture
configuration belongs in `ServerTestContext` before launch; provider constructors
should have no side effects. All providers are instantiated before dynamic tests
are produced. A broken provider fails discovery.

Use bounded `server.await` calls instead of arbitrary long sleeps. Assert
observable results: SQL rows written by the actual hooked game path, a known
profile's applied state, local HTTP payloads after real activity, or a connected
client's outcome. Restore any temporary shared state and do not stop the server.
Dynamic tests do not each receive a fresh JUnit lifecycle/environment.

For a new installation contract, add a `HookCheck` to its production module:

```java
new HookCheck("unique-hook-id", "zombie.package.Target", "gameMethod",
    "cloud.apocalipse.pz.agent.features.feature.Helper", "agentMethod", false)
```

The last flag requests an explicit non-initializing class load before startup;
leave it false for naturally loaded targets. A new module also belongs in
`AgentModules.all()`. Do not add test-side entries for ordinary declared hook
checks. If a target loads only after gameplay, add an appropriate scenario/trigger
and installation assertion for that boundary rather than pretending startup
loads it naturally. Generated checks currently execute at startup, before custom
scenario providers; use `loadBeforeStartup` only when that non-initializing load
is safe. Document any deliberate load/trigger. Test probes remain in test sources
and never enter the production shaded artifact. Feature semantics still require
separate registered `ServerAssertion` providers.

The async chunk reply checks explicitly load `PlayerDownloadServer` and its
`WorkerThread` without initializing them. A server without clients need not
create a download worker. These checks observe installation only. The
original-JAR `ChunkAsyncSendTest` drives the worker and simulates blocked
transport without starting a dedicated server.

Future PostgreSQL scenarios must provision an isolated real database and actual
schema before startup, with distinct migration/engine roles and grants. Future
full login scenarios need a real client or validated protocol driver; direct
authentication calls cover only the invoked path. Steam/Workshop discovery
needs a deliberate Steam-enabled fixture. Do not silently enable these external
dependencies for all integration runs or add production backdoors to observe them.

## Evidence and troubleshooting

Each `target/server-integration/run-*` directory retains:

- `runtime.properties`: selected runtime paths, Java executable, JAR and agent
  SHA-256, allocated ports, startup hook verification setting.
- `pid.txt`, `console.log`, and the isolated `cache/` world/config/log files.
- `hook-probe.jar` and `evidence/*.properties`: observed method/helper invocations
  and original class code sources. On startup verification runs,
  `evidence/inventory.properties` records module state and hook contracts.
  Probe failures produce `probe-error.txt`.
- `telemetry-*.json` when snapshots arrive at the local receiver.
- `streaming.csv` and a completion or error marker for opt-in streaming runs.

JUnit results are under `target/failsafe-reports/`. Keep the console/artifact
path when reporting failures. Missing evidence is reported as unverified/SKIP by
startup inventory checks and fails strict scenario checks. It means the target did not load,
did not receive the expected transformation, or observation failed; diagnose
the logs rather than weakening the check. Readiness failure may instead mean a
native dependency/resource mismatch, invalid game configuration, or occupied
port. Preserve failed artifacts before `mvn clean` removes them.

The `console.log` path printed by a startup assertion points to retained output;
it is not itself a logging failure. For example, PostgreSQL account bootstrap
can fail before any hook assertions run. Connection-acquisition failures now
include a sanitized SQLState and stage without driver messages/credentials;
runtime initialization failures identify that stage separately. A startup failure
reports that assertions did not run, and cleanup does not add a duplicate
nonzero-exit assertion to the original startup failure. A later vanilla shutdown
exception after partial initialization should be distinguished from the first
startup exception. Failsafe's failure report remains necessary for Maven to
report a failed test even though the same child output is streamed to the console.

Record the tested OS, exact game build and hashes with results. A Windows pass
does not establish Linux acceptance. A manually killed Maven/test runner may
prevent JUnit teardown; identify any remaining child using that run's PID and
command line, never terminate unrelated game servers.

Initial Windows execution evidence is recorded in the
[2026-11-21 validation report](../reports/2026-11-21-server-integration.md).
