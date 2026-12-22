# AGENTS.md

## Purpose

Use the [root README](README.md) for the build and launch overview and the
[documentation index](.docs/README.md) for active feature guides, validation,
and migration status. This file defines repository rules for agents.

The repository is a Maven-based Byte Buddy agent. Develop in the root project
and treat the agent as production game-server code. Preserve vanilla behavior
unless the requested change explicitly alters it.

## Feature completion and vanilla hooks

**A game-integrated feature is complete when vanilla execution reaches its implementation through the installed agent and the required paths are verified.**

Cover the following for the selected feature scope.

1. Its feature module registered in the real `AgentRuntime` pipeline, with supported configuration and explicit enabled/disabled behavior.
2. Executable Byte Buddy instrumentation/advice registered for the relevant **original game classes and method signatures**, connecting vanilla execution to the feature implementation.
3. Every integration boundary required by that scope, including startup, recurring simulation, packet/callback handling, persistence and shutdown where applicable. A single working hook does not complete a feature whose other required paths remain disconnected.
4. Tests that execute the transformed entry points and verify that the hook actually reaches the production feature code, with the intended result, continued vanilla execution or deliberate skipping, failure behavior and resource/lifecycle cleanup. Test doubles can exercise behavior, but also validate transformation against the exact original JAR; doubles alone do not establish vanilla compatibility.
5. Packaging/linkage validation when the shaded artifact changes, and an explicit record of remaining live-server validation. Keep implementation, artifact validation, deployment and live-runtime acceptance separate; do not claim one proves the others.

If only infrastructure or part of the wiring is implemented, report it as **partial/in progress**, identify the missing hooks and paths, and keep the complete selected scope open. Do not present an unregistered feature, an empty module, an inactive helper library or disconnected persistence services as a completed feature.

## Original game JAR

Use JDK 25 and the original Project Zomboid **42.23.0** archive selected in
[`pom.xml`](pom.xml), unless the task selects another target. The original
archive defines the game API used for compilation, transformation validation,
and launch. Keep game dependencies external to the shaded agent.

Maven's `generate-sources` phase decompiles the archive selected by
`pz.game.jar` into the ignored `decompiled/vineflower-<version>-<jar-sha256>/`
cache. Use that snapshot to trace vanilla behavior. Confirm signatures and
bytecode-sensitive assumptions against the original archive. During a version
upgrade, select the intended archive explicitly and record its build and
SHA-256.

## Maven agent development

- Keep production code in `src/main/java`, runtime configuration in
  `src/main/resources`, and tests in `src/test/java`.
- Declare every JVM system property used by production code in
  `cloud.apocalipse.pz.agent.config.AgentConfiguration`, with a Javadoc comment
  identifying its owning feature and supported `-D` argument. Read properties
  through that class. Keep participating environment-variable names and their
  lookup in the same class.
- Keep the change within the requested scope. Inspect the agent entry point,
  feature registration, related advice and modules, tests, and documentation
  before changing a hook. Reuse established instrumentation and lifecycle
  patterns. If there is no safe or clear hook boundary, explain the constraint
  and ask for direction.
- Preserve vanilla behavior and call order for observational or additive
  changes. Document intentional behavior changes and test vanilla call-through
  or deliberate skipping as appropriate.
- Register each feature and its vanilla hooks as part of implementation. Plan
  the integration boundaries before moving support code.
- Use the smallest relevant Maven tests, normally `mvn test`. Use
  `mvn package` when validating the shaded artifact.
- Keep architecture, feature, migration, and validation guides under
  [`.docs/`](.docs/README.md). Record implementation points, compatibility
  decisions, test evidence, and remaining runtime checks when documentation is
  part of the task.

## Memory allocation on hot paths

- Treat allocation as a design cost in recurring server work. Identify how
  often a path runs, how its work scales with players, items, objects, or
  packets, and which thread pays the cost. Include the worker and any queue
  or cache when reviewing a change that moves work across threads.
- Keep unchanged work cheap. When the owner thread can establish the exact
  mutation and stable identity, prefer reading the affected values and
  handing off a small detached delta. Avoid capturing, serializing,
  projecting, or indexing unrelated state for a known edit. Preserve full
  reconciliation for unverified mutation coverage, uncertain identity, or
  recovery paths that require it.
- Preserve behavior across that shortcut. Read mutable game state on its
  owner thread and pass detached values to workers. Keep observed, pending,
  and committed state distinct. Coalesce updates by stable identity and
  field, and advance the persisted baseline only after commit or a confirmed
  idempotent replay. Preserve ordering, rollback, retries, lifecycle cleanup,
  and journal durability where applicable. Use the existing full path as a
  correctness oracle for unchanged state and exact changed rows.
- Reuse immutable schema layouts and resolved access metadata. In measured
  hot loops, look for repeated reflection, boxing, path splitting, temporary
  collections, and redundant copies. Keep retained caches and queues
  bounded. Reuse mutable scratch state only with clear ownership and
  lifetime. Detach state that a consumer needs beyond the producer's scope.
- Substantiate allocation claims with a matched before-and-after workload.
  Use thread allocation deltas to measure individual stages, process-wide
  JVM counters for explicitly bounded windows, and JFR allocation samples to
  identify types and call stacks. Record the workload, cadence, thread
  boundaries, JDK, heap, collector, and original game and agent builds.
  Compare warmed steady-state runs and measure cold startup separately when
  it is in scope. Report bytes per operation alongside rates and label JFR
  allocation weights as estimates.
  Separate allocation volume and rate, snapshot budget estimates, retained
  heap, native memory, and GC pauses. Include tick or worker latency if the
  change is intended to improve it.
- Set acceptance thresholds for a named workload and measured variance.
  Judge the result against correctness, tick and GC budgets, and queue
  drain where relevant. Treat synthetic stress rates as diagnostics for
  their workload. Keep routine validation focused and use opt-in server
  profiling when runtime evidence is part of the task.

The [player allocation report](.docs/reports/2026-11-30-player-jvm-allocation-test-plan.md#direct-item-condition-experiment)
shows how to compare full reconciliation with a direct update. The
test-only case proved row parity and retry behavior for a known item and
column using the production SQL delta writer with a JDBC double. Its
measurements are evidence for that isolated path. Production item discovery,
queue integration, journal replay, and real PostgreSQL acceptance require
their own verification.

## Opt-in real-server integration tests

The root Maven project has a `server-integration` profile. Read
[the integration guide](.docs/validation/server-integration.md) before running or
extending it. This is an optional validation tool, not a requirement for every
feature, port, or session. Do not expand an ordinary task into integration-test
work or repeatedly start the game unless that session calls for it. Continue
using focused unit tests for routine development; report integration coverage
and runtime gaps accurately.

The purpose is to close the gap between unit-test doubles/bytecode transformation
checks and execution of the packaged agent against the original game process.
JUnit owns one disposable dedicated-server child JVM per suite and runs separately
registered assertions sequentially against it. Never run `GameServer.main` in the
JUnit JVM: native state, static singletons, background threads, and `System.exit`
require process isolation. Resolve game classes from the original archive
and keep test classes and loose game classes out of the child classpath.

- Run explicitly with `mvn verify -Pserver-integration`; this packages the shaded
  agent before Maven Failsafe starts the suite. `mvn test` and normal packaging do
  not start a server. Explicit integration runs fail on missing runtime inputs
  rather than silently skipping them.
- Windows defaults to the original JAR at
  `Z:\SteamLibrary\steamapps\common\ProjectZomboid\projectzomboid.jar`.
  Linux defaults to `/opt/pzserver/java/projectzomboid.jar`, with runtime resources
  under `/opt/pzserver`. Override `pz.game.jar` and `pz.it.home` as needed; the
  JAR alone cannot run a complete server. Do not discover arbitrary installations
  or assume an installed Steam build remains unchanged.
- The suite creates a unique cache, server configuration, world, logs, and hook
  evidence under `target/server-integration/run-*`. It does not use `servertest`,
  production saves, or production connection settings. It disables PostgreSQL,
  Steam, Workshop downloads, and restart requests in the initial fixture; telemetry
  is captured by a local HTTP receiver. Do not enable database tests against a
  live database or use production credentials to make tests pass.
- To add coverage in a session dedicated to integration testing, implement
  `ServerAssertion` in a separate file under
  `src/test/java/cloud/apocalipse/pz/agent/integration/assertions/` and register its
  public no-argument class in the test `META-INF/services/...ServerAssertion` file.
  Reuse `ServerTestContext`; do not add a startup per assertion. Use unique names,
  bounded waits, meaningful observable assertions, and restore scenario state.
  Assertions must not rely on another assertion's success or execution order.
- Initial coverage checks actual injected telemetry/Workshop helper calls and
  original-JAR class origins using a test-only observer agent installed after the
  production agent. A lazy Workshop class is explicitly loaded without initializing
  it. This proves hook installation at startup, not Workshop updates, PostgreSQL,
  login, player profile persistence, or every feature's gameplay behavior.
- `AgentModules.all()` is the shared runtime module registry. Every `AgentModule`
  must declare `hookChecks()` and conditional modules must report their actual
  `disabledReason()`. Add a `HookCheck` for each new installation contract; the
  integration suite discovers these automatically and reports one test per check,
  with explicit skips for disabled modules. Do not maintain a second test target
  list. The probe also flags transformed target classes without declared checks,
  but cannot infer an omitted hook inside an already covered class or prove
  feature semantics. Hooks without agent-helper invocations need a deliberate
  alternative assertion. Use explicit non-initializing loads only when safe and
  documented; do not force gameplay-dependent classes into startup casually.
- Server output streams with `[PZ]` prefixes while raw logs are retained.
  Assertion results print green PASS, red FAIL, yellow SKIP and a summary. Use
  `-Dpz.it.serverLogs=false` to suppress streaming and `-Dpz.it.color=false` or
  `NO_COLOR` for plain output; explicit `-Dpz.it.color=true` overrides `NO_COLOR`.
  These options affect test presentation only.
- The user's global VS Code task **Integration test ApocBR agent - configured
  services** opts into `pz.it.useTaskConfiguration=true` and copies database/API
  settings from their existing run-task template. In that mode the launcher
  forwards supplied `apocbr.*` properties and recognized service environment
  overrides into the child; ordinary runs retain isolated defaults. Maintain
  these settings in the local task, never commit its credentials. Configured
  startup may write account/role data and send telemetry to its configured
  services; do not run that task merely to validate launcher wiring. Validate
  forwarding with synthetic settings and use the isolated mode for startup
  regression checks. Any actual database acceptance must follow the isolated
  database/role/schema rules above. Journal/world/cache state remains run-owned.
  On Windows, keep a JDBC URL with query parameters in the task's
  `options.env.APOCBR_POSTGRES_URL`; the shell/Maven command path can truncate
  `&password=...` in a `-D` argument even with task-level quoting. Never print
  credential-bearing arguments to diagnose forwarding; compare values or
  fingerprints without exposing them. `IntegrationConfigurationSmokeMain` can
  validate the configured parent/child forwarding without starting the game or
  opening a database connection.
- Future scenarios that need startup-time dependencies must extend the shared
  fixture deliberately before launch. Use isolated PostgreSQL with the real
  schema and distinct migration/engine roles, local HTTP receivers, and an actual
  client/protocol driver where end-to-end login is claimed. Do not replace real
  game classes with doubles or weaken the initial checks to bypass failures.
- Keep test observation/control in test sources; never ship test-only backdoors.
  Observe production hook installation without modifying the original archive.
  Document any new probe target, deliberate trigger, fixture dependency, side
  effect, or coverage limit in the integration guide.
- Preserve logs, JAR/agent hashes, evidence, and Failsafe results. Require graceful
  shutdown; timeout fallback terminates only the child created by this suite.
  Record the tested OS/build and do not imply cross-platform or feature acceptance
  from a single startup pass. Artifacts remain until deliberately cleaned.

## Investigation workflow

1. Inspect the relevant agent feature and tests, then trace vanilla behavior
   in the source snapshot generated from the selected archive.
2. Find the owning class and the entry point that invokes it. Check client,
   server, and dedicated-server guards.
3. Search for reads and writes of affected fields and callers of changed
   methods. Check thread ownership, queues, object pools, and lifecycle ordering.
4. For networking changes, trace packet declaration, serialization,
   transmission, receipt, validation, and state application.
5. For loading changes, trace requests, background work, main-thread
   integration, unload, reuse, and persistence.
6. Trace installed matchers and advice from original game entry points through
   the feature and verify the required paths execute.

## Lookup shortcuts by subsystem

The paths below are relative to the generated snapshot's `zombie/` package.
Exact classes vary by game build.

### Startup and main game loop

- `GameWindow.java`: process startup, core loop, and high-level lifecycle.
- `gameStates/IngameState.java`: in-game enter, update, render, and exit flow.
- `iso/IsoWorld.java`: world initialization and global world lifecycle.
- `GameTime.java`: game clock and time-driven simulation.

### Simulation and object updates

- `MovingObjectUpdateScheduler.java` and `MovingObjectUpdateSchedulerUpdateBucket.java`: moving-object update frequency and scheduling.
- `iso/IsoCell.java`: active cell contents and broad world simulation updates.
- `iso/IsoMovingObject.java`: common moving-object behavior.
- `characters/IsoPlayer.java`, `characters/IsoZombie.java`, and `characters/IsoGameCharacter.java`: player, zombie, and character simulation.
- `ai/`, `ai/states/`, and `pathfind/`: state machines, behavior, collision queries, and pathfinding.
- `popman/ZombiePopulationManager.java`: virtual zombie population and chunk-level population integration.

### Chunk loading, streaming, and unloading

- `iso/WorldStreamer.java`: client and single-player background chunk streaming.
- `iso/IsoChunk.java`: chunk data, load, save, object integration, and reuse lifecycle.
- `iso/IsoChunkMap.java`: per-player chunk window and chunk swapping.
- `iso/IsoCell.java`: adding and removing chunks and squares from the active world.
- `network/ServerMap.java`: server-side loaded-cell and chunk ownership.
- `network/ServerChunkLoader.java`: server chunk loading and save worker flow.
- `network/PlayerDownloadServer.java`: server delivery of map chunks to clients.
- `network/ClientChunkRequest.java` and `network/ClientServerMap.java`: client chunk requests and server-map state.
- `popman/ZombiePopulationManager.java`: population handling during chunk load and unload.

When investigating load or unload bugs, follow all of these phases: request, disk read or network receive, parse, main-thread add, simulation activation, save, removal, object reuse, and pool return.

### Networking and multiplayer

- `network/GameServer.java`: server packet dispatch, connection lifecycle, and authoritative multiplayer behavior.
- `network/GameClient.java`: client packet dispatch and replicated state handling.
- `network/PacketTypes.java`: packet registration and identifiers.
- `network/packets/`: packet payload parsing, validation, and processing where present.
- `network/PlayerDownloadServer.java`: map transfer from server to clients.
- `network/ServerMap.java`: server world visibility and loaded areas.
- `network/NetworkPlayerManager.java`: player network update management.
- `network/ServerWorldDatabase.java`, `network/ServerOptions.java`, and `network/RCONServer.java`: accounts/world database, configuration, and remote administration.
- `core/raknet/`: lower-level RakNet integration and connection transport.

Never change only one end of a packet contract without confirming the other end. Preserve field order, primitive widths, optional-field conditions, protocol version behavior, and validation.

### Save data and persistence

- `savefile/`: player database and save-file helpers.
- `network/ServerWorldDatabase.java`: multiplayer database state.
- `iso/IsoChunk.java`: map chunk serialization.
- `vehicles/VehiclesDB2.java`: vehicle persistence and its worker thread.
- `world/`: world dictionaries and persistent global world data.
- Search for `ByteBuffer`, `load`, `save`, `loadFromDisk`, `saveToDisk`, and version-number checks to locate serialization boundaries.

Backward compatibility matters. Do not reorder or reinterpret serialized fields without tracing format-version handling.

### PostgreSQL migrations and engine role permissions

Whenever a feature adds or changes PostgreSQL tables, sequences, or schemas, include the engine role's permissions in the migration/deployment work. The engine connects to `game_runtime` as `pz_server_01`; backend migrations normally run as `apocalipsebr`. Objects created by the backend do not automatically grant access to the engine role.

For `public` and `player_rel`, preserve the following grants. Execute them in `game_runtime` as an administrator or a role authorized to grant these privileges, after the schemas and objects exist:

```sql
GRANT USAGE, CREATE ON SCHEMA public, player_rel TO pz_server_01;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public, player_rel TO pz_server_01;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public, player_rel TO pz_server_01;

ALTER DEFAULT PRIVILEGES FOR ROLE apocalipsebr
IN SCHEMA public, player_rel
GRANT ALL PRIVILEGES ON TABLES TO pz_server_01;

ALTER DEFAULT PRIVILEGES FOR ROLE apocalipsebr
IN SCHEMA public, player_rel
GRANT ALL PRIVILEGES ON SEQUENCES TO pz_server_01;
```

- Include explicit grants for newly created objects in each migration, or verify that the actual object-creating role's default privileges already cover them. Default privileges affect future objects only; they do not repair existing objects.
- Default privileges belong to the role that actually creates the objects. If migrations create objects as `postgres` or another role, configure the same defaults with `FOR ROLE` naming that role. Defaults for `apocalipsebr` alone do not cover other creators.
- Apply the same schema, table, sequence, and creator-default policy when introducing a new engine-accessed schema. Include required function privileges when a feature introduces restricted routines.
- `ALL PRIVILEGES` does not confer ownership or the right to alter/drop another role's tables. Keep schema migrations under the migration owner; if the engine must execute DDL, explicitly design and document ownership requirements instead of granting superuser access.
- Validate migrations in an isolated PostgreSQL database with distinct migration and engine roles. Check the feature's actual queries as `pz_server_01`, including inserts using sequences and access to newly created objects; successful migration as an administrator does not verify engine access.
- Document the required grants, object-creating role, and any administrator bootstrap step with the feature. Grants take effect when committed and require no PostgreSQL configuration reload. Do not apply changes to a live database merely to validate a patch.

### Characters, zombies, and AI

- `characters/`: players, zombies, body damage, stats, skills, and character state.
- `characters/IsoPlayer.java`: player-specific update and interaction behavior.
- `characters/IsoZombie.java`: zombie-specific simulation and network behavior.
- `ai/` and `ai/states/`: state-machine logic.
- `popman/`: virtual population and spawning.
- `VirtualZombieManager.java`: creation and reuse of zombie instances.

### Inventory, items, and crafting

- `inventory/`: item containers, item instances, weapons, clothing, and inventory operations.
- `inventory/types/`: concrete item behavior.
- `inventory/ItemContainer.java`: container mutation and queries.
- `scripting/`: parsed item, recipe, vehicle, and other script definitions.
- `crafting/` and `entity/`: Build 42 crafting and entity-component systems where present.

### Vehicles

- `vehicles/BaseVehicle.java`: central vehicle simulation and interactions.
- `vehicles/VehicleManager.java`: vehicle networking and management.
- `vehicles/VehiclesDB2.java`: persistence and background database work.
- `vehicles/`: vehicle parts, physics integration, interpolation, and passenger behavior.

Vehicle behavior often crosses physics, character collision, networking, and persistence. Trace all four areas.

### Lua integration and mod-facing behavior

- `Lua/LuaManager.java`: Java classes and global methods exposed to Lua.
- `Lua/LuaEventManager.java`: regular Lua event registration and triggering.
- `Lua/LuaHookManager.java`: cancellable hooks.
- `Lua/MapObjects.java`: callbacks for map objects by sprite.
- `UsedFromLua.java` and `HiddenFromLua.java`: exposure markers.

For a Lua event, search for both its registration and every `triggerEvent` call to determine callback arguments and execution side. Vanilla Lua implementations themselves live in the game's `media/lua/` tree and may not be present in the decompiled Java source.

### Rendering and client-only behavior

- `core/SpriteRenderer.java`, `core/textures/`, and `core/skinnedmodel/`: rendering pipeline and GPU resources.
- `iso/fboRenderChunk/`, `iso/LightingJNI.java`, and `iso/LosUtil.java`: chunk rendering, lighting, and line of sight.
- `ui/`: Java-side UI classes.
- `gameStates/`: menus and game-state transitions.

Do not deploy rendering or UI classes as server patches unless the same class is genuinely required there.

### Climate, world systems, and randomized content

- `iso/weather/` and `iso/weather/fx/`: climate and weather effects.
- `erosion/`: erosion simulation and chunk data.
- `randomizedWorld/`: procedural stories and randomized world content.
- `iso/objects/`: world object implementations such as doors, generators, fires, and appliances.
- `radio/`: radio simulation and broadcasts.
- `worldMap/`: world map data and UI support.

## Safety and compatibility constraints

- Do not modify, replace, rename or delete the original game JAR. Deploy the agent only when explicitly requested.
- Do not commit generated `.class` files, downloaded JDKs, backups, temporary compiler output, or game files.
- Regenerate decompiled sources through Maven.
- Preserve public and package-visible contracts relied on by vanilla code when instrumenting it.
- Treat static mutable state, pools, queues, and background workers as concurrency-sensitive.
- Keep server-authoritative decisions on the server. Do not trust client-provided state without matching vanilla validation.
- Do not log credentials, access tokens, player passwords, or sensitive connection data.
- Make performance changes measurable and bounded. Avoid unbounded queues, scans, allocations, and per-tick logging.

## Agent handoff expectations

For a Byte Buddy feature change, report the original game entry points, affected
modules and hook behavior, the Maven validation run and its result, and the
remaining runtime checks. Identify incomplete integration paths explicitly.

## NPC engine object-oriented architecture

Use the [NPC engine guide](.docs/features/npc-engine.md) for runtime
ownership, native hooks, and persistence.
Game-independent behavioral policy and detached values live in the `npc-brain`
Maven library. Both the agent and standalone NPC engine consume this library.
Keep native game access, wire transport and authority adapters in their owning
runtime. Install the matching shared library (`mvn -f npc-shared/pom.xml install`)
before building either runtime after changing shared sources.

Keep lifecycle/composition, behavioral policy, content providers, immutable
commands, execution state, engine capabilities and transport/authority separate.
Use composition and injected ports for role-specific behavior. Do not add NPC
key checks, event/database policy or domain-specific announcements to generic
actuators/executors. Reuse the bounded `Sequence`, `Wait` and `Say` actions for
ordered behavior; preserve cancellation and exclusive dialogue/trade ownership.
Keep per-execution mutable state out of reusable action/content objects. Every
new capability must document its owner, dependencies, failure/cancellation
semantics and production-code regression tests, and compile against the target
build. This rule applies to all NPC features, not only speech.

Use the [NPC persistence guide](.docs/features/npc-engine.md#npc-persistence)
for the persistence boundary.
Select behavior by registered `profileId`, never logical actor key or display
name. Register immutable versioned profile data separately from allowlisted
factories; create fresh behavior/controller state per NPC. Shared interaction
services use the activity controller, not guide-specific states. The logical
lifecycle owns activation independently of presentation IDs. PostgreSQL intake
must publish validated detached configuration/state to the owning NPC runtime;
do not let database workers construct live actors or mutate world objects.
Profile/module configuration, NPC state and related semantic memories now have
implemented persistence boundaries; consult the indexed NPC persistence guide
instead of assuming they are absent. Persist detached logical facts, never native
IDs, live executors, connections or monotonic timers.
