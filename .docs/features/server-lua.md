# Server Lua APIs and bounded service workers

Date: 2026-11-21. Target: original 42.22.2 JAR and the root Byte Buddy agent.
Status: implementation and targeted execution checks are present; full server/mod/database acceptance remains pending.

## Selected scope

This session ports the server-side Lua exposures requested from
`42.22.2/src/zombie/Lua/LuaManager.java`, plus their generator, streaming,
event, radio, market/API, account-worker and successful-login dependencies.
The matching `42.22.2/decompiled` owners establish original signatures and
native behavior. No version-directory implementation or original archive is modified.

PostgreSQL player reconstruction and async profile/player-connect continuations
belong to the separately registered [player module](postgresql-players.md).
The [Lua entity bridge](lua-mod-entities.md) connects the pack's Lua repository
facade to that player authority and to the shared PostgreSQL pool.
The successful-login observer runs after native player acceptance in either
storage mode. Its relational character UUID enrichment uses the authoritative
player binding when enabled; vanilla storage leaves it null.

## Lua compatibility

The server receives these same Lua global names:

| Lua global | Agent package below `cloud.apocalipse.pz.agent.features.lua` |
| --- | --- |
| `ApocBRLobbyStreaming` | `streaming` |
| `ApocBRManagedGenerators` | `streaming` |
| `ApocBREventControl` | `events` |
| `ApocBRRadioBridge` | `radio` |
| `ApocBrApiBridge`, its `Endpoint` enum and endpoint constants | `api` |
| `ApocBRPlayerLogin` | `login` |
| `IsoPowerBank`, `PowerBankBackup` | `power` |
| `ApocBRModEntities` | `entities` |

Classes live outside the signed native `zombie.*` packages. Mods using these
Lua globals retain their names. Hardcoded Java class-name strings must use the
agent package. Client Lua receives none of these server exposures.

The legacy backup patch added instance methods to `IsoGenerator`. The agent
keeps its JVM structure unchanged and binds those five method names into the
native generator Lua method table after vanilla exposure. Existing server Lua
colon calls continue to work:

```lua
generator:applyISABackupState(fuel, condition, supply)
local owner = generator:getISABackupOwner()
generator:resetISABackupClock()
generator:setISABackupOwner(coordinates) -- or nil
local allowed = generator:isISABackupActivationAllowed(supply)
```

The bindings delegate to `PowerBankBackup` static adapters, which are also
available to Java integrations and Lua callers that prefer explicit functions.
`claim` / `release`, `enable`, `isControlled`, `stop` and the backup update hook
remain available. Ownership getters return copies. Existing native Lua methods
are never overwritten; an unexpected method-table conflict fails initialization.
Server mod files have not been modified.

`IsoPowerBank` remains an agent-owned subclass of native `IsoGenerator`; its own
simulation methods remain instance methods. Its native object name, class
identifier 22, sprite detection, save representation and generator packet
layout remain unchanged. It uses narrow reflective adapters for the original
private refrigeration/electricity/hour mechanics rather than requiring patched
protected methods.

## Installed execution paths

`AgentModules.all()` registers `server-lua` and conditional `async-accounts`.
Each declares its installation contracts through `hookChecks()`. Enabled modules
preflight classpath bytecode and every declared helper invocation without
defining game classes before `AgentRuntime` installs the pipeline. Missing
signatures or changed invocation anchors abort startup. Native-linked cleanup callbacks
are registered after installation/startup; they must not preload native targets
before the transformer exists.

| Original owner / boundary | Production behavior |
| --- | --- |
| `LuaManager.Exposer.exposeAll()`, immediately before its collected-type iteration and at normal exit | Adds server classes only after all original registrations, preserving native network enum IDs. Uses native `setExposed`, then installs the Lua-only generator compatibility methods after vanilla exposure. |
| `LuaManager.init()` normal exit | Initializes server-owned generator/backup/streaming state and registers `OnPowerBankUpdate`, `OnPowerBankBackupUpdate`, `OnApocBRLobbyEventDue`. Original initialization runs first. |
| `CommandBase` static initializer and `LuaManager.init()` normal exit | Appends the annotated `servercommand` to the native registry and registers `OnApocBRServerCommand` in server Lua. |
| `GameServer.startServer()` entry | Starts configured event polling, API dispatch, radio delivery and login-audit journal before native `OnServerStarted`. Native socket/startup work continues. |
| `GameServer.main`, immediately before native `LoginQueue.update()` | Drains API callbacks, installs event snapshots, dispatches due events and reconciles managed generators even on empty/paused servers. A separate registered hook drains account/admin continuations. |
| `GameServer.main`, immediately after `ServerMap.preupdate()` | Renews active managed-generator cell requests after native pre-update clears the frame relevance set and before `ServerMap.postupdate()` can cancel out-of-range loading. |
| `LoadedAreas.set()`, before `compareWithPrev()` | Adds the temporary lobby population area only to the non-server-cell view. Native change detection includes the added area. |
| `IsoObject.factoryFromFileInput(IsoCell, ByteBuffer)` exit | Reconstructs the server solar subtype for native generator payloads with the solar sprite. Keeps the input at the native sprite boundary; ordinary generators and other factory results continue unchanged. |
| `IsoGenerator.update()` entry | Runs backup scheduling; tagged managed generators without an admitted/materialized source skip simulation. Ordinary generators retain vanilla execution. |
| `IsoGenerator.update()`, hourly depletion interval | Managed/owned backup sources bypass native fuel/wear/fire accounting. Native sound, toxicity, hour advancement, synchronization and deferred electricity work remain in their original order. |
| `IsoGenerator.addToWorld/removeFromWorld` | Tracks integrated managed generators and unload/removal. |
| `IsoGenerator.load/save` | Captures backup ownership from native deserialization and projects authoritative ownership during serialization, including chunk-worker load/save. Ownership is stored separately from incoming mod data. |
| Generator `remove`, setters and `syncIsoObjectReceive`; `GameServer.RemoveItemFromMap` | Protects managed objects and owned backup activation, rejects client authority over protected state, consumes the original packet payload and corrects the sender. Disconnecting an owned backup releases ownership. |
| `GameServer.receivePlayerConnect` normal exit | Observes accepted player slots, tracks same-connection respawns and queues one successful-login audit per accepted player object. Native player loading/acceptance stays with its existing owner. |
| `LoginPacket`, `GoogleAuthPacket`, `GoogleAuthKeyPacket.processServer` | With account workers enabled, snapshots packet values, runs bounded account JDBC work and resumes connection changes on the server thread. Two-factor proof is tied to its connection, user and expiry. Disabled hooks leave the native packet implementations in place. |

The `APBR` auth mode in the original `LoginPacket` uses the credential field
for a short-lived Steam authorization. The agent redeems it on a bounded virtual
thread with the username and Steam ID from the live connection, then checks
Steam user and owner bans plus exact username and Steam ownership in the current
world's whitelist. Admission and the existing second-factor flow resume on the
server thread. This path updates the last connection date without writing a
password or creating a whitelist account. Packet debug logging omits APBR login
payloads. When account workers are disabled, APBR is denied at packet entry.

The server uses `-Dapocbr.apiKey` with a backend integration
credential assigned to a runtime server. The default HTTPS redemption endpoint
is `https://plataforma.apocalipse.cloud/api/v1/client-menu/auth/redeem` and can
be set via `-Dapocbr.steamLogin.redeemUrl`. The backend authorizations are held
in process memory. Once the client menu resolves the username, it opens the
vanilla connection panel and passes the credential and APBR mode to the native
connection flow.
| `RequestUserLogPacket.processServer/setData` | Executes the user-log query on the bounded admin worker, rechecks permission when applying the result and supplies detached rows to native response serialization without issuing another query on the server thread. |
| Account class and its original `LogonResult` constructor | Uses worker-owned role copies and captured options, world, Steam mode, admin name and username validation. Date formatting/ASCII encoding receive independent worker instances. Server-thread reads retain their native behavior. |
| `ServerMap.QueuedQuit` entry/exit and the shared `GameServer$1.run()` exit | Stops services/workers, then clears world-owned state after vanilla final saves. Backup ownership survives final serialization. The native JVM shutdown thread stops any remaining registered services before closing the pool. |

All native members retain their original structure. Helpers, advice and the
bounded invocation visitors are agent-owned; there are no complete-class native replacements.

## Server command for Lua

Send `servercommand {"action":"event start"}` over the existing authenticated
RCON connection. The dedicated-server console accepts the same command.
Register a listener in a server-side Lua file under `media/lua/server`.

```lua
Events.OnApocBRServerCommand.Add(function(metadata)
    -- Handle the metadata string here.
end)
```

The event receives one string on the server thread. Leading whitespace between
the command name and the payload is skipped. The remaining text is preserved,
including quotes, internal spaces and trailing spaces. Empty payloads return
usage. `Server command dispatched.` acknowledges event dispatch. Lua callback
return values do not become RCON responses.

Vanilla RCON hands work to the server thread through its existing queue, so
dispatch requires no online players. In-game callers can run `/servercommand`
with the `DisplayServerMessage` capability, which `servermsg` also uses.
Setting `-Dapocbr.lua.enabled=false` disables the command
and event along with the other server Lua hooks.

The packaged Lua smoke fixture uses the original 42.22.2 JAR and exercises
`GameServer.rcon` and the command handler with an admin connection through
native command lookup and a real Lua listener. It checks help discovery,
payload preservation, rejected calls, and vanilla
`servermsg` registration. Live dedicated-server RCON socket acceptance remains
pending.

## Ownership, bounds and failure behavior

Lua, connection changes, generator mutations, source reconciliation and
population integration belong to the server thread. Native deserialization and
serialization may capture/project a detached backup-ownership copy on their
existing chunk worker. The ownership map uses weak keys and synchronized
publication; Lua receives copies, not its private table.

API dispatch has one virtual worker, 32 outstanding requests, admission and wire
pacing, queue-age expiry and a result/callback budget of eight per loop. Workers
receive URI/method/body values, never Lua closures. Endpoints remain allowlisted
balance/bind/debit/credit operations. Item custody uses the bounded native item
codec. Invalid parameters are rejected before HTTP; errors never expose backend
bodies. HTTP deadlines, response-size limits and cooldown handling are preserved.
Shutdown interrupts and joins the worker and discards callbacks.

Account/admin workers each use two daemon threads and bounded queues/admission
of 32 connections. Login phases are coalesced; conflicting phases fail closed.
Each continuation validates the original connection identity, world, Steam
identity and expiry. Login results retain their capacity until consumed or
cancelled. Each drain processes at most two callbacks / two milliseconds per
worker group. JDBC budgets share the existing agent account implementation.
SQL failures swallowed by vanilla are still detected by the enclosing workflow.
Worker shutdown cancels retained results and joins both worker groups.

Event polling publishes immutable validated snapshots; only the server loop
installs them and invokes Lua. Stale/regressing/conflicting revisions do not
release a lobby event. Acknowledgements retain the exact event/revision identity.
Radio uses the legacy bounded detached event delivery core, but this port wires
only the requested radio Lua observations. Other historical backend chat,
weather, population and NPC observations are not automatically registered.

Login audits use `SuccessfulLoginJournal`, a separate `login-history-agent`
journal generation. The SQL routine receives a stable event UUID, so retries
preserve audit identity. The worker commits before acknowledging the journal;
readiness is published only after the database decision. Pending work survives
graceful shutdown and reopening. This does not consume, discard or mark drained
an unported legacy mixed persistence journal. Login-history capture failures
leave gameplay acceptance intact and origin unknown, with a sanitized diagnostic.

## Configuration

All JVM properties and participating environment variables are declared/read
through `AgentConfiguration`. Configuration is selected at startup, not a hot-switch API.

| Setting | Default / requirement |
| --- | --- |
| `apocbr.lua.enabled` | `true`; false installs none of the Lua module's hooks/exposures. |
| `apocbr.postgres.async.enabled` | `true` with enabled PostgreSQL account hooks; independent of the Lua master flag. False retains synchronous native packet/account execution. |
| `apocbr.apiKey` | Shared server credential for the Lua API bridge, radio delivery, Steam login redemption, telemetry, and Workshop restart requests. |
| `apocbr.bridge.api.enabled` | `true`; missing or invalid API configuration disables this service with diagnostics. |
| `apocbr.bridge.api.requestIntervalMs` | 1500; range 1500..60000. |
| `apocbr.events.enabled` | `false`; requires enabled PostgreSQL and the existing event-control schema. |
| `apocbr.events.serverKey` | Native server name; matches the backend event-control scope. |
| `apocbr.events.pollMillis`, `freshMillis` | 30000 / 90000; validated bounds and freshness at least twice polling. |
| `apocbr.events.displayZone` | `America/Fortaleza`. |
| `apocbr.bridge.enabled`, `captureOnly` | `false` / `false`; radio observation/delivery switch and diagnostic capture-only mode. |
| `apocbr.bridge.radioServerKey` | Public server identifier included in radio events. Required for capture and delivery. |
| `apocbr.bridge.endpoint` | Required for radio delivery with `apocbr.apiKey`. `APOCBR_BRIDGE_ENDPOINT` takes precedence over the endpoint property. |
| `apocbr.bridge.connectTimeoutMs`, `requestTimeoutMs`, `requestIntervalMs`, `logDelivery` | 5000 / 10000 / 1500 / true; original HTTP configuration validation retained. |
| `apocbr.postgres.loginHistory.enabled` | `true` when PostgreSQL is enabled. |
| `apocbr.postgres.serverId` | Required registered positive server ID for successful audit capture. |
| `apocbr.postgres.loginHistory.journalDirectory` | Optional separate audit directory; default `<saveDir>/Multiplayer/<serverName>/login-history-agent`. |

For existing radio configurations, set `apocbr.bridge.radioServerKey` to the
public server identifier expected by the radio backend. The agent sends this
identifier in the event body and sends the shared API key in the authentication
header.
The engine role needs access to the existing event-control table and execution
of `player_rel.record_successful_login`, including all objects accessed by that
routine. Follow the PostgreSQL guide's separate migration/engine-role grant
policy. Actual routine/table permissions still need isolated database acceptance.

## Validation and remaining acceptance

The original archive used on Windows / Java 25 has SHA-256:

`3C4A7C5F149D784758C6FB5F8FA85F3A21D572E38BC081400E89035F8120D287`.

Focused tests cover all declared original-bytecode hook invocations and
unchanged native members, API endpoint validation/queue bounds/cooldown/cleanup,
event freshness/revisions and durable audit identity/reopening/prepared bindings.
The Lua hook test also verifies the pre-warm renewal is inserted immediately
after the original `ServerMap.preupdate()` invocation in `GameServer.main`.
Earlier root `mvn test` and packaging passed during implementation. Concurrent
sessions subsequently changed shared build inputs; the latest Lua sources were
compiled/tested in isolated output against the last packaged agent, without
building or rewriting those other sessions' work. That isolated artifact is
validation evidence, not a final merged deployment artifact. A fresh root
`mvn package` is still required after the shared tree stabilizes.

`tools/Test-LuaAgent.ps1` compiles only the smoke fixtures into a unique run,
copies the supplied agent artifact and launches two bounded child JVMs. The
original JAR precedes the agent and those fixtures; root `target/test-classes`
and loose native overrides are absent. Service environment overrides are
removed. The test never invokes `GameServer.main`, opens a real database/socket,
or loads a production world. Lua exposure uses game resources and an isolated
cache. Each run retains raw logs, artifact/original hashes and fixture hashes.

```powershell
# Run against a freshly packaged artifact when shared Maven work is idle:
.\tools\Test-LuaAgent.ps1 -AgentJar .\target\apocbr-agent.jar
```

The original-first premain checks execute real Lua exposure and initialization,
client exclusion and unchanged native enum IDs, power-bank reconstruction and
packet authority, backup claim/activation/sync/release and legacy Lua colon-call
compatibility, and ordinary/suspended generator update paths. A minimal
transformed lifecycle body verifies startup continuation, server-loop delivery
of an actual Kahlua API callback and registered due-event callback, plus cleanup.
The account check executes actual transformed admin/login packet and account
classes with fake JDBC/transport: detached role ownership, stale result discard,
admin response caching, failed-read suppression, denied authentication,
continuation ownership, active-worker cancellation and JDBC lease cleanup.

Remaining live acceptance is explicit: solar energy catch-up and backup behavior
with the real server mod; source prewarm/reconciliation, population activation,
chunk unload/reload and final saves; event polling/receipts/role grants against
an isolated schema; audit replay across crashes/commit-response loss with the
real routine; successful login/two-factor/account-write/backend market flows;
market item custody/credit/debit idempotency and radio delivery. No deployment,
production database change or complete live feature acceptance is claimed.
