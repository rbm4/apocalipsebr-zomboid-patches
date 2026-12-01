# PostgreSQL streaming and cell integration after a teleport

Main production, Project Zomboid 42.22, 1 December 2026. Times are from the
supplied production telemetry in the server operator's local time. The first
visit and return used the same destination. The snapshots show the slowest
tick in each 30-second window. They do not measure the full teleport from
request to a usable map on the client.

## What changed on the return

| Metric on the slowest tick | First visit, 02:28:41 | Return, 02:34:45 |
| --- | ---: | ---: |
| Whole tick | 5,593.278 ms | 2,403.848 ms |
| Server-thread download serialization | 2,882.016 ms | Absent from the supplied phase table |
| Map preupdate | 2,534.530 ms | 2,153.599 ms |
| Cell integration | 2,534.014 ms | 2,152.958 ms |
| Simulation update | 165.181 ms | 246.041 ms |
| Lua across the tick | 258.529 ms | 248.456 ms |

The peak tick was **57% shorter**. Integration itself was about **15% shorter**
and accounted for **90% of the return tick**. The missing download serialization
row is consistent with the return using the PostgreSQL-backed download path.
The supplied table does not establish zero server-thread serialization calls.
Cell integration is included in map preupdate. Lua may be included in multiple
phase totals. Adding those numbers would double-count work.

The surrounding journal heartbeats at frames 1918 and 5181 covered about
5½ minutes, including activity beyond the return teleport. Between them the
loader decoded 832 chunks, of which 576 used PostgreSQL square records and
256 skipped the database because the coordinate index did not contain them.
Player downloads added 25 database hits and 40 misses. The last heartbeat
showed no queued loads, queued saves, or detached save bytes. Those aggregates
support that the database path was active in the interval. They do not identify
the source or download outcome for the coordinates integrated on this tick.

## Where the database batch ends

1. The native loader takes a server cell. It walks the cell's 8 × 8 chunk grid,
   gives pending-save bytes precedence, and invokes `IsoChunk.LoadChunk` for
   each valid coordinate. The agent fetches up to 16 indexed coordinates within
   that cell in one SQL query, with an 8 MiB batch payload budget. A full cell can
   therefore span several SQL queries, along with local file or generation paths.
   The loader finishes decoding the whole cell before returning it.
   [Production batch reader](../../src/main/java/cloud/apocalipse/pz/agent/experimental/chunks/ChunkLoadBatch.java) · [Original loader](../../42.22.2/decompiled/zombie/network/ServerChunkLoader.java)
2. `ServerMap.preupdate` hands decoded cells to the native recalculation worker.
   It drains ready cells into `ServerCell.loaded2`, suspends server LOS, and
   calls `Load2()` in order. It removes each completed cell and drains more
   recalculated cells inside the same loop. Multiple cells can therefore be
   integrated in one tick, including cells that become ready while the loop is
   running. `Load2()` calls `RecalcAll2()` and then queues vehicle loads.
   [Original completion loop](../../42.22.2/decompiled/zombie/network/ServerMap.java) · [Agent phase hooks](../../src/main/java/cloud/apocalipse/pz/agent/features/telemetry/ServerPhaseTelemetryModule.java)
3. `RecalcAll2()` sets the cell's loaded flag early, prepares and repairs the
   perimeter, marks squares and chunks, calls `IsoChunk.doLoadGridsquare()` per
   chunk, and finishes room and indoor population bookkeeping.
   `doLoadGridsquare()` registers objects and runs native world hooks including
   Lua `LoadChunk`. This work runs on the simulation thread regardless of the
   storage source.
   [Original cell implementation](../../42.22.2/decompiled/zombie/network/ServerMap.java) · [Chunk integration audit](2026-11-22-chunk-lifecycle.md)

One SQL fetch can supply a useful group size for a later experiment. Its
completion does not by itself make those chunks ready to publish. The original
loader and recalculation stages hand off complete cells. The telemetry shows
the total wall time of all integration on the slowest tick. It cannot tell
whether one cell took most of 2.153 seconds or several cells accumulated that
time.

## Experiment for the next session

**Start with a whole-cell integration budget on the simulation thread.**
Instrument each `Load2()` call with cell coordinates, chunk count, elapsed and
thread CPU time, and time spent waiting since worker completion. Per tick,
record how many cells completed and the depth and age of the ready queue.
Reuse the existing chunk lifecycle probe to separate perimeter work,
`doLoadGridsquare()`, and room and population work. Capture whether the
`ServerLOS.suspend()` barrier contributes to map preupdate separately.
Record server-thread `SaveLoadedChunk()` calls in the same run to verify
download serialization remains low. Avoid per-square production logging.

Compare vanilla completion draining with a trial that integrates at most one
whole ready cell per tick. End the pass only **between** complete `Load2()` calls.
Keep deferred cells in the ready queue in order, preserve cancellation and
failed-cell cleanup, and always resume LOS before returning. Cap how many
decoded cells can wait for integration. Otherwise reducing tick work can build
up a queue of live chunk object graphs and increase teleport time. A limit
around the completion loop must leave deferred cells in native bookkeeping.
Simply skipping `Load2()` would still let the caller remove the cell from
`toLoad` and `loaded2`.

If one cell can account for most of the stall, a whole-cell budget will leave
that tail intact. The next experiment would split the owner-thread integration
into resumable stages. A group of 16 chunks is a starting test size, independent
of the SQL reader's batch size. Before exposing a partly integrated cell,
trace which native lookups need earlier visibility for neighbors and which
consumers require a fully usable cell. Preserve the order and count of object
registration, Lua callbacks, room accounting, population updates, and
vehicle loading. Check a single oversized chunk separately so a chunk-count
budget cannot hide an equally large one-chunk stall.

## Validation

- Repeat the same out-and-back teleport with the destination fully unloaded
  before each return. Record whether each destination chunk came from
  PostgreSQL, disk, generation, or a pending save. Compare warm revisits and
  first visits separately.
- Compare tick p95, p99 and maximum, slowest individual cell and chunk, and
  elapsed time from teleport request to server cell ready and client payload
  delivered. Judge the integration budget against both tick stalls and player
  wait time. Record queue depth, oldest ready-cell age, and post-GC heap during
  sustained streaming.
- Use the original 42.22.2 JAR with the shaded agent. Start with one driver and
  the heavy destination, then exercise shared and dispersed routes in the
  30-position fixture. Check adjacent cells, cancellation, unload and reload,
  and exactly-once integration callbacks during a burst. The current
  30-connection download fixture validates format and routing. A sustained
  multi-driver streaming workload still needs coverage.
  [Server integration guide](../validation/server-integration.md) · [PostgreSQL chunk feature](../features/postgresql-chunks.md)
