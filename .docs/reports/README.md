# Reports and historical evidence

New feature audits, validation records and measurements belong in this directory
and should be linked here and from the owning feature guide. Use dated filenames
such as `YYYY-MM-DD-<feature>-validation.md`.

[Room registration on the original dedicated server](2026-11-27-room-registration-validation.md) explains the native path and how to compare validation timings in CI.

[Scoped room commit A/B](2026-11-27-scoped-room-commit-validation.md) points to the workflow results for the dedicated-server Lua path with global and affected-cell ID passes.

[Player capture allocation session](2026-11-30-player-capture-allocation-session.md) records the original-JAR baseline, compact snapshot changes, and validation evidence. The [next JVM allocation test plan](2026-11-30-player-jvm-allocation-test-plan.md) covers allocation attribution and sustained load.

[PostgreSQL streaming and cell integration after a teleport](2026-12-01-postgresql-cell-integration.md) compares the production return tick and traces where to test an integration budget.

[Build 42 perk modifier map for BeyondTen](2026-12-03-beyondten-perk-modifier-map.md) traces native skill reads and the server mastery handoff before implementation.

## Historical references

Pre-port audit: [2026-11-21 bot engine vanilla dependency map](2026-11-21-npc-dependency-map.md), with a hashed source/API inventory, original-JAR compile probe and required native hook contracts. Report only; no NPC port implemented.

Integration infrastructure: [2026-11-21 real-server integration validation](2026-11-21-server-integration.md).

[Vehicle simulation and streaming pressure](2026-11-22-vehicle-simulation-pressure.md) traces the original dedicated-server vehicle load, update and relay boundaries and records the pressure fixture.

[Chunk integration and detachment](2026-11-22-chunk-lifecycle.md) measures the original-JAR hot paths and traces the world-owner and worker boundaries.

[Cell unload scan optimization and thread ownership](2026-11-23-unload-scan-and-async-review.md) records the scan ports and the async safety review.

[Unload attribution and worker decision](2026-11-23-unload-attribution-plan.md) documents the detailed integration telemetry and tests for evaluating thread ownership changes.

Current work: [2026-11-21 PostgreSQL and NPC vanilla compatibility audit](2026-11-21-postgresql-vanilla-audit.md).

Implementation follow-up: [2026-11-21 PostgreSQL module and account hook registration](2026-11-21-postgresql-hook-registration.md).

- [Legacy optimization patches: current-agent migration status](2026-11-21-legacy-optimization-migration-status.md): separates historical optimization implementations and remaining candidates from the root agent's current implementation.
- [2026-11-18 migration baseline and impact inventory](../../42.22.2/docs/reports/2026-11-18-byte-buddy-migration-baseline/2026-11-18-byte-buddy-migration-baseline.md): captured 375 implementation sources, including 109 modified vanilla counterparts and 266 custom sources. This is a historical source inventory, not completed migration or current runtime proof.
- [Per-source inventory](../../42.22.2/docs/reports/2026-11-18-byte-buddy-migration-baseline/2026-11-18-class-inventory.md): navigation into captured diffs; inspect current exact sources before implementing.
- [Historical telemetry basics guide](../../42.22.2/docs/features/2026-11-18-byte-buddy-server-telemetry-basics.md): records the first telemetry tranche and its runtime gaps. Current active status belongs in the [feature catalog](../features/README.md).

The baseline verifier was run on 2026-11-21 and stopped at
`Context file drift: pom.xml`. This does not establish that the captured legacy
source deltas changed, nor does it verify all current context. Keep the dated
snapshot unchanged; record fresh per-feature provenance and findings here.
