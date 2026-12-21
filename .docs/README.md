# ApocalipseBR agent documentation

Active documentation for the root Maven Byte Buddy agent. Version-directory
documentation and sources remain historical references.

## Current direction

As of 2026-11-21, new feature ports target the original game JAR with the agent.
Patched runtime coexistence is no longer the migration target. Legacy engine
optimizations are not present merely because the agent loads successfully.
Each session selects one bounded feature; no migration queue is authorized here.

## Index

- [Server hotfixes](features/hotfixes.md)
- [Server lag diagnostics and asynchronous Workshop checks](features/server-lag-diagnostics.md)
- [Server Lua APIs, solar power and bounded service workers](features/server-lua.md)
- [Opt-in client chunk-map cap](features/client-chunk-map.md)
- [Local client frame telemetry](features/client-frame-telemetry.md)
- [Opt-in client building reconciliation](features/client-building-reconciliation.md)
- [Client startup skips](features/client-menu-startup-logo-skip.md)
- [Client startup loading screen prototype](features/client-startup-screen.md)
- [Steam-authenticated client Lua API](features/client-menu-authenticated-api.md)
- [Steam peer messaging and dedicated server probe](features/steam-peer-messaging.md)
- [Java game events and local zombie updates](features/java-events.md)
- [Experimental client Lua preparation](features/async-client-lua-preparation.md)
- [Client animation XML and script prewarm](features/client-asset-prewarm.md)
- [BeyondMastery Strength encumbrance experiment](features/beyond-mastery.md)

- [Agent architecture and original-JAR development](architecture/README.md)
- [Feature implementation catalog](features/README.md)
- [PostgreSQL and NPC runtime migration](features/postgresql.md)
- [PostgreSQL dictionary setup](features/postgresql-dictionary.md)
- [PostgreSQL player authority and historical payload decoding](features/postgresql-players.md)
- [Experimental PostgreSQL chunk persistence](features/postgresql-chunks.md)
- [Experimental chunk object mutations](features/chunk-object-mutations.md)
- [Dictionary prerequisites and PostgreSQL player reconstruction](reports/2026-11-21-player-reconstruction-context.md)
- [Bot engine vanilla dependencies before porting](reports/2026-11-21-npc-dependency-map.md)
- [NPC actors, gameplay adapters and persistence](features/npc-engine.md)
- [Authenticated NPC companion listener](features/npc-companion.md)
- [Migration workflow and status](migrations/README.md)
- [Per-feature migration template](migrations/feature-template.md)
- [Validation and runtime checks](validation/README.md)
- [Opt-in real-server integration tests](validation/server-integration.md)
- [Reports and historical evidence](reports/README.md)

For each implemented feature, add its guide under `features/`, link it here or
from the feature catalog, and update its migration status with validation evidence.
