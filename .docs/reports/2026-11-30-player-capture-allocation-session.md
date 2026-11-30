# Player capture allocation session

On 2026-11-30, an isolated dedicated-server benchmark reproduced the production
`SNAPSHOT_SIZE_BUDGET` failure using 4,000 vanilla apples. The stack trace
crossed the snapshot's estimated byte budget during inventory projection. The
production inventory and modData contribution remains unknown. The ongoing
goal is to reduce JVM allocation pressure, including work on the game thread
and on the worker that builds and compares relational rows.

## Committed changes

- `bbfb6a5` added the opt-in `pz.it.playerCapture` scenarios and the exact
  single-item delta regression. The fixtures cover empty, inventory-only,
  player modData-only and combined captures on the original dedicated server.
- `445fcb2` introduced shared layouts for base-item and Food scalar fields,
  reused class metadata and reflected accessors, cached schema field paths,
  and removed an intermediate projected-row map. Each capture reads current
  item values and continues to detach mutable data. Journal serialization
  materializes the existing named-field format.
- A read-only follow-up found that the final row map still gets copied by
  `PlayerCapture.Row`. Other candidates include per-item writer reflection,
  identity-tracker allocations and boxed scalar storage. These are documented
  in the [next test plan](2026-11-30-player-jvm-allocation-test-plan.md).

## Before and after

Windows, Java 25.0.4, original Project Zomboid 42.22.2
(`3d39148846`). Values in the table are MiB from the second capture in each
workload, except where the baseline aborted before that capture. The
projection measurement includes indexing.

| Workload and metric | Baseline | Optimized |
|---|---:|---:|
| 2,000 apples, snapshot budget charged | 21.72 | 9.22 |
| 2,000 apples, thread allocation during capture | 60.08 | 10.55 |
| 2,000 apples, thread allocation during projection and indexing | 73.90 | 42.02 |
| 2,000 apples, thread allocation during comparison | 3.66 | 3.39 |
| 4,000 apples, snapshot outcome | Failed at 32 MiB | Completed at 18.32 MiB |
| 4,000 apples, thread allocation during capture | 84.60 before abort | 16.59 to complete |

The 2,000-apple fixture emitted 14,146 rows and four row changes in both runs.
The optimized text-heavy player modData case charged 8.27 MiB while allocating
0.27 MiB in capture. These are per-stage thread allocation totals from single
runs. The fixture projects and compares on the test thread and excludes SQL,
worker scheduling, and concurrent game load. The snapshot budget is a separate
estimated size and the CSV does not measure retained heap or GC impact.

## Validation and evidence

- `mvn verify -Pserver-integration "-Dpz.it.playerCapture=true" "-Dpz.it.verifyStartupHooks=false"`
  passed. Surefire ran 173 tests with three skipped. The two enabled Failsafe
  scenarios passed, and the isolated server shut down cleanly. The 4,000-item
  capacity check used the default 32 MiB budget.
- The correctness fixture changed one apple's condition, then its age. Each
  edit produced one update on the same stable item ID and exactly the expected
  column and values. Unchanged, restored and serialized captures produced
  zero extra row changes. A separate DTO smoke test read snapshot records in
  both directions between the baseline and optimized shaded JARs.
- The original game archive SHA-256 was
  `3c4a7c5f149d784758c6fb5f8fa85f3a21d572e38bc081400e89035f8120d287`.
  Each run's `runtime.properties` records its agent hash and JVM settings.
- Keep the local [baseline CSV](../../target/server-integration/run-13162018222522892762/player-capture.csv),
  [optimized CSV](../../target/server-integration/run-4180116300875292660/player-capture.csv)
  and [regression evidence](../../target/server-integration/run-4180116300875292660/player-capture-item-delta.txt).
  These artifacts live under Maven's `target/` directory, so preserve them
  before running `mvn clean`.

The release and production runtime still need their own acceptance. The
validation here used synthetic items and Lua data without connected clients,
live mods, or a PostgreSQL service.
