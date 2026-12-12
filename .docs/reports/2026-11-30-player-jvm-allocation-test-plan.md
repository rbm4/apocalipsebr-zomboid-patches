# Player JVM allocation test plan

Measure the allocation rate of the dedicated-server JVM and attribute
the largest costs to the relevant thread and call stack. Use the existing
snapshot budget as a diagnostic and preserve the current capture semantics.
The [session report](2026-11-30-player-capture-allocation-session.md) records
the baseline and first optimization.

The [sustained allocation fixture](../validation/server-integration.md#sustained-player-allocation)
implements the paired windows, worker attribution, and additional workload
shapes. The one-shot capture fixture provides the 4,000-item capacity check
and the condition, age, restore and journal regressions.

## Establish the measurement windows

1. Extend the opt-in [player capture integration fixture](../validation/server-integration.md#player-capture-measurements).
   Keep the existing CSV and the 250, 2,000 and 4,000 apple cases for continuity.
   Add repeated warm captures of unchanged inventories and captures after one
   controlled item edit. Capture on the server thread. Run projection, indexing
   and diff on a test-owned platform worker in the attribution run so their
   allocation can be reported separately. Retain the current correctness fixture.
2. Add a separate sustained-load scenario with fixed measurement windows.
   Compare an idle isolated server with the same server settings under repeated
   capture and projection. Keep the JAR, JDK, heap, collector, warmup, cadence
   and profiling settings matched. Collect several windows and report the
   median and spread. Repeat on a fresh child JVM before attributing small
   changes to a patch.
3. Add workload shapes that exercise different allocation paths. Start with
   nested containers and mixed item types, player and item Lua tables with many
   small entries, and items carrying opaque buffers. Keep the existing
   text-heavy modData case as a reference for reusing immutable strings. Use
   synthetic data to vary one shape at a time. Report counts and payload sizes
   so these windows remain reproducible.

## Record allocation and GC separately

- Reuse the [existing integration JFR approach](../validation/server-integration.md)
  to record workload boundaries and retain the recording. Use allocation
  samples to rank call stacks and allocated classes by estimated bytes. Keep
  stage-level `ThreadMXBean` allocation deltas for capture, projection,
  indexing and comparison. A process-wide profile includes the rest of the
  game and test harness, while sampled allocation weights are estimates.
- Report capture bytes per item and per snapshot, worker bytes per projection,
  process-wide allocated bytes per second, the game-thread share where
  observable, and allocation by the largest stacks. Keep wall time, capture
  count, projected row count and changed row count beside the allocation data.
- Record GC pause count and duration over the same windows, and post-GC heap
  when naturally observable. Keep retained heap, JVM cumulative allocation,
  and estimated snapshot budget as separate quantities. A short window with
  zero pauses still provides allocation evidence.
- Save the CSV, JFR, fixture settings, JAR hashes and Failsafe evidence
  together. Assert fixture and metric presence plus semantic correctness.
  Set performance thresholds only after repeat runs establish normal variance.

## Test candidates in order

1. **Row-map ownership.** `PlayerCapture.completeRow` builds a fresh map that
   `PlayerCapture.Row` copies immediately. Use the profile to quantify that
   second map and its entries. If it ranks highly, let the internal builder
   transfer ownership and retain defensive copying where callers supply maps.
   Verify null fields, row immutability, deterministic schema order and exact
   changed-column output. Measure projection and indexing independently.
2. **Repeated game-thread allocations.** Profile the per-class native writer
   check, transient lists or maps on items with no components or extras, and
   `ItemTracker`'s repeated records and weak references. Test writer caching
   separately. Test tracker reuse against duplicate native IDs, replacement of
   a native item instance, nested ownership and removal. Stable item IDs and
   detached snapshots are required.
3. **Boxed scalar storage and opaque payloads.** If scalar boxing dominates,
   prototype primitive storage for fixed slots and check whether it shifts
   allocation into projection. If payload copies dominate, trace ownership
   from the native buffer through the detached snapshot, relational row and
   journal before removing a copy. The payload fixture should verify bytes,
   provenance and snapshot isolation after a live buffer edit.

The first comparison should change only one candidate and preserve the
single-item condition and age deltas, unchanged capture, restore and journal
round trip. The decision criterion is a reproducible reduction in allocation
for equivalent captured state and projected rows.

## Row-map ownership comparison

The capture builder now transfers each fresh schema-ordered map when it
publishes a row. The row still exposes an unmodifiable view and defensively
copies any caller-supplied map. This also applies when the builder resolves a
forward object reference and publishes its replacement row.

The matched runs used Windows 11, Java 25.0.4, G1, a 256 MiB initial heap
and 2 GiB maximum heap, and the original Project Zomboid 42.22.2 archive
(`3d39148846`). The fixed world seed, 250 ms cadence and JFR settings matched.
Each build completed 45 measured captures of the 2,000-apple fixture, with
14,142 rows per projection and exactly 21 controlled one-column changes.
Allocation totals below are medians. Rate ranges give the minimum and maximum
of the three measured windows per arm.

| Metric | Baseline | Row-map transfer |
|---|---:|---:|
| Idle process allocation, MiB/s | 0.072 (0.059–0.073) | 0.068 (0.059–0.079) |
| Loaded process allocation, MiB/s | 197.43 (197.18–197.47) | 148.80 (145.47–148.86) |
| Capture, MiB per snapshot | 8.08 | 8.45 |
| Projection, MiB per capture | 36.29 | 23.00 |
| Indexing, MiB per capture | 5.45 | 5.45 |
| Diff, MiB per capture | 2.82 | 2.82 |
| Worker stages combined, MiB per capture | 44.55 | 31.27 |
| Snapshot / graph size estimates, MiB | 9.22 / 23.25 | 9.22 / 23.25 |

The worker allocated 29.8% less per capture and the loaded process rate was
24.6% lower. The baseline JFR attributed 34.1% of estimated worker allocation
weight to stacks that included both the copy map constructor and
`PlayerCapture.Row`. The optimized profile had zero samples for that path.
A preliminary baseline in another child JVM also measured 44.55 MiB per
worker cycle. A fresh run of the same optimized artifact measured 31.16 MiB
per worker cycle and a median loaded process rate of 158.04 MiB/s
(157.90–161.82 MiB/s). It produced the same row and edit counts and again
sampled zero row-map copy stacks. Capture allocation varied across the JVMs
and reached 11.98 MiB per snapshot in the optimized repeat. Six GC pauses
overlapped the baseline load windows for 56.2 ms total, and five overlapped
the optimized windows for 51.0 ms total. These short windows give limited GC
evidence.

Retained evidence includes the [baseline CSV](../../target/server-integration/run-16655822124554774350/player-allocation-windows.csv),
[baseline JFR](../../target/server-integration/run-16655822124554774350/player-allocation.jfr),
[optimized CSV](../../target/server-integration/run-13071828019164869325/player-allocation-windows.csv),
and [optimized JFR](../../target/server-integration/run-13071828019164869325/player-allocation.jfr).
The sibling CSVs include the stage counters and allocation stacks.
`runtime.properties` records both the original archive and shaded agent hashes.
The [baseline](../../target/failsafe-player-allocation-baseline/failsafe-summary.xml)
and [optimized](../../target/failsafe-player-allocation-optimized/failsafe-summary.xml)
Failsafe reports record one enabled assertion passing per run. Both servers
shut down gracefully. The [optimized repeat](../../target/server-integration/run-8013127604592945882/player-allocation-summary.csv)
also [passed Failsafe](../../target/failsafe-player-allocation-repeat/failsafe-summary.xml)
and shut down gracefully. A [preliminary baseline](../../target/server-integration/run-9180280101135909179/player-allocation-summary.csv)
used the original default world seed setting. Keep these local artifacts before
running `mvn clean`.

Eleven focused Maven tests passed, including the defensive row-map test and
the original-JAR player hook tests. The packaged agent also passed both
one-shot capture assertions. The 4,000-apple snapshot charged 18.32 MiB
against the 32 MiB ceiling. The condition and age edits each changed only the
expected column, and unchanged, restored and journal-round-tripped captures
produced zero extra changes. The projected rows retained schema order and
null columns and rejected mutation through their entry view. See the
[capacity CSV](../../target/server-integration/run-7335401537714152253/player-capture.csv),
[delta evidence](../../target/server-integration/run-7335401537714152253/player-capture-item-delta.txt)
and [Failsafe summary](../../target/failsafe-player-allocation-correctness/failsafe-summary.xml).
The [packaged hook probe](../../target/player-allocation-packaging-f3d8a15310024d4d9aedcdc0d97d1b24/console.log)
verified 45 player and dictionary-decode hook contracts against the original
archive through non-initializing class loads.

The fixture exercises the detached mutation stages with an offline player.
Production queue, journal I/O, SQL, and connected-player load remain outside
these allocation measurements.

## Schema-indexed row comparison

The worker stores each projected or JDBC-loaded row in an array that follows
the pinned schema's column order. The shared layout resolves named fields
for SQL, mutation keys, and diagnostics. Diff compares corresponding positions
and reports changed names in schema order. Forward-reference resolution,
inventory retention, and committed scalar updates replace a copy of the row
array. The graph budget and journal format are unchanged.

The control is the row-map transfer build from the previous comparison.
Both builds used the same Windows/JDK configuration, original game archive,
world seed, heap, and cadence. The original-archive and agent SHA-256 values
are in each run's `runtime.properties`. The test kept the workload at 45
measured captures of 2,000 apples, with 14,142 rows per projection and 21
single-column changes per run. The control profiles sampled 1,089 and 902
row-map allocations through `PlayerCapture.completeRow`. Both indexed
profiles sampled zero at that site and recorded allocations for the new
column arrays. Temporary field-override maps still appear in projection.

| 2,000-apple workload median | Row-map transfer, two runs | Indexed rows, two runs |
|---|---:|---:|
| Server-thread capture, MiB per snapshot | 8.45–12.00 | 7.75–8.12 |
| Worker projection, MiB per cycle | 22.89–23.00 | 11.02–11.18 |
| Worker indexing, MiB per cycle | 5.45 | 5.45 |
| Worker diff, MiB per cycle | 2.82 | 1.85 |
| Worker stages combined, MiB per cycle | 31.16–31.27 | 18.32–18.47 |
| Loaded process allocation, MiB/s | 148.80–158.04 | 96.89–98.38 |

Worker allocation fell about 41%. The live snapshot implementation did not
change, and capture allocation varied between JVMs. The process rate covers
the sustained test cadence. The benchmark excludes SQL, production queues,
journal I/O and connected clients.

Both indexed runs passed and shut down gracefully. The
[first CSV](../../target/server-integration/run-10434063018822772234/player-allocation-summary.csv),
[first JFR](../../target/server-integration/run-10434063018822772234/player-allocation.jfr),
[repeat CSV](../../target/server-integration/run-1739401341112463994/player-allocation-summary.csv),
and [repeat JFR](../../target/server-integration/run-1739401341112463994/player-allocation.jfr)
are retained beside their runtime manifests. The
[first Failsafe summary](../../target/failsafe-player-indexed-rows/failsafe-summary.xml)
and [repeat Failsafe summary](../../target/failsafe-player-indexed-rows-repeat/failsafe-summary.xml)
each show the enabled allocation assertion passing.

The 13 focused tests passed. Coverage includes JDBC baseline type conversion,
nullable composite keys and SQL binds, incomplete-graph inventory retention,
opaque payload equality, and replacement-column order. The packaged agent
passed the original capacity, item-delta, restore, and journal round-trip
scenarios. The [capacity CSV](../../target/server-integration/run-8249299015269759861/player-capture.csv),
[item-delta evidence](../../target/server-integration/run-8249299015269759861/player-capture-item-delta.txt),
and [Failsafe summary](../../target/failsafe-player-indexed-rows-correctness/failsafe-summary.xml)
record that run. The
[packaged hook probe](../../target/player-indexed-rows-packaging-eda1c0fb6ad445bb84dfee117adfc54c/console.log)
verified 45 player and dictionary-decode hook contracts. Live PostgreSQL and
connected-player acceptance remain open.

## Direct item-condition experiment

The allocation fixture now compares full capture with a direct update for
one known vanilla apple in an inventory of 2,000 items. It reads the live
condition on the original server thread. A test-owned worker uses the stable
row key from a seeded baseline and hands an exact one-column change to the
production SQL delta writer through a transactional JDBC double. The cache
advances after the simulated commit. The direct windows skip snapshot
creation, projection, indexing, and comparison.

An untimed full-graph oracle verified that the direct change produced the
same result across all 14,142 rows. A failed batch left the persisted and
cached condition unchanged. Retrying committed exactly one change.
Unchanged reads before and after the commit sent zero SQL batches.
The 10 focused tests passed. The original 4,000-item capacity and exact
condition, age, restore, and journal round-trip checks also passed.
[One-shot regression evidence](../../target/server-integration/run-7286291007253450396/player-capture-item-delta.txt).

Two fresh original 42.22.2 server processes each completed 45 cycles per arm,
with 21 exact condition edits and 24 unchanged reads. The values below show
the range of run medians at the same 250 ms fixture cadence.

| Metric | Full graph | Direct condition |
|---|---:|---:|
| Projected rows per cycle | 14,142 | 0 |
| Worker allocation per cycle, including unchanged reads | 18.47–18.53 MiB | 1.12 KiB |
| Process-wide allocation rate | 101.24–112.10 MiB/s | 64.71–71.92 KiB/s |

The measured direct-read stage allocated zero bytes. The direct worker stage
allocated 2,456 bytes per edit and zero bytes on unchanged reads. The paired
idle process rates were 64.73 and 73.19 KiB/s. Small direct-versus-idle rate
differences are within the variation of the short windows. Both servers shut
down gracefully. See the [first summary](../../target/server-integration/run-5506237276268424576/player-allocation-summary.csv),
[repeat summary](../../target/server-integration/run-3376770895754384628/player-allocation-summary.csv),
[row parity and retry evidence](../../target/server-integration/run-3376770895754384628/player-direct-condition.txt),
and [repeat JFR](../../target/server-integration/run-3376770895754384628/player-allocation.jfr).

The experiment represents an already-identified item and field. It excludes
production item discovery, mutation queue ordering, journal replay and real
PostgreSQL transactions. The production reconciliation path remains the
reference for changes outside this case.
