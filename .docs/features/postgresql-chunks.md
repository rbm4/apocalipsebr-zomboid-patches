# Experimental PostgreSQL chunk persistence

The root agent targets the original 42.23.0-RC1 dedicated server. The feature defaults
off and uses the existing shaded PostgreSQL driver and connection pool. It stores
the native serialized map payload, with one row per dataset and chunk coordinate.

## Configure the shared game-runtime database

Apply the manager's game-runtime Flyway migrations through
`V64__Bind_One_Chunk_Dataset_Per_Server.sql` as `apocalipsebr` before enabling the
feature. It uses the same database and existing server registry as other
PostgreSQL engine features. The engine connects as `pz_server_01` with the
grants in that migration.

| Setting | Purpose |
| --- | --- |
| `APOCBR_POSTGRES_URL` | Engine JDBC URL, for example `jdbc:postgresql://127.0.0.1:5432/game_runtime?user=pz_server_01` with the site's configured authentication |
| `-Dapocbr.postgres.enabled=true` | Enable shared PostgreSQL runtime support |
| `-Dapocbr.postgres.serverId=<id>` | Positive ID already registered in `player_rel.server` |
| `-Dapocbr.experimental.postgresChunks.enabled=true` | Enable chunk persistence, square and object capture, and database-backed downloads |

On startup the engine queries `apocbr_world.chunk_datasets` by server ID and
creates a UUID binding if the server has no dataset. Existing bindings keep
their dataset keys across restarts and changes to the local save name.
The V64 upgrade requires reconciling any server with
multiple prior dataset bindings before it can apply.
All chunk, square, and object operations use the resolved key for the lifetime
of the process. Start only one writer for a given server and save.

A loopback TCP connection works with the bundled driver on Linux. The migrated
chunk rows and the rest of the world save form a single logical backup. Keep
their data and dataset identity together. Disk files behind migrated coordinates
will age because saves go to PostgreSQL. Returning to file storage requires
exporting the current database payloads first.

The optional engine migration runner remains available for disposable databases.
Set `APOCBR_POSTGRES_MIGRATION_URL` to a separate owner connection to the same
database and provision `player_rel.server` first. Leave the migration URL unset
on manager-managed deployments. The engine verifies its chunk access before
installing the hooks in both modes.

The engine runner applies bundled versioned SQL at startup in a transaction
under an advisory lock. It records versions and SHA-256 checksums in
`apocbr_agent.schema_history` and keeps map rows in `apocbr_world.map_chunks`.
Updates add new versioned resources and entries to the ordered migration list.
The migration owner grants the engine usage/create and table/sequence access
in `apocbr_world`, including default privileges for that owner. The history
schema stays under the migration owner. Manager V63 creates a fresh chunk
schema. A database with prior engine-created chunk tables needs a schema
handoff or export/import before applying V63. For an engine-managed V5
upgrade, V6 keeps existing rows. Before reusing them, insert an explicit
`(dataset, server_id)` binding for each existing dataset, then
validate the three dataset foreign keys. The binding keeps the original
storage key and requires no rewrite of the chunk rows.

## Native worker flow

- The loader takes the vanilla pending-save buffer first, then queries
  PostgreSQL. A missing row goes through the original file-existence check,
  disk decode or new-chunk generation. A database hit uses the native buffer
  decoder after validating the payload header and CRC.
- The native loader borrows a single connection from the shared pool on the
  first database read for a cell. It reuses the session for that cell and
  returns it before taking the next job or exiting. Reads use qualified
  names and autocommit. At startup the agent reads one 64-bit coordinate
  mask per populated cell in the active dataset. The index contains only
  committed coordinates and retains no chunk payloads. An absent coordinate
  skips PostgreSQL after vanilla checks pending-save bytes.
- The loader fetches up to 16 indexed coordinates from the current cell in
  one statement, with an 8 MiB batch payload budget. Committed checkpoints
  and square writes invalidate prefetched bytes for the affected cell.
  The loader validates those bytes before using them and can read one
  coordinate again on invalidation, query failure, or budget overflow.
  The batch checks the stored baseline's byte length against its matching
  native checkpoint before applying incremental square records. Incomplete
  baselines return native bytes in that statement. If Java rejects a structurally
  valid-looking reconstruction, one revision-checked batch fetches the affected
  native payloads within the remaining byte budget. A changed revision or
  exhausted budget retains the individual recovery path.
  An unavailable or incomplete index, a failed commit with uncertain
  outcome, or an index over one million cells restores individual database
  reads. A dedicated worker attempts to rebuild an unavailable index every
  30 seconds. Recovery takes a fresh SQL snapshot after a transaction barrier
  on the chunk and square-mutation tables, with a one-second lock timeout.
  Readers continue through the ordinary SQL path during the rebuild. Confirmed
  checkpoint commits during the rebuild are merged into the new index before
  publication; a further uncertain commit discards that rebuild. A confirmed
  capacity overflow stops rebuild attempts until restart. The index
  assumes exclusive chunk writes for the active dataset.
  Imports from another process require a restart to rebuild it.
- Both loaded and unloaded native save tasks still serialize the chunk. The
  save worker hands off detached bytes and square offsets before the native
  task completes. The loader can use a pending copy until commit. Snapshots
  of the same coordinate persist in submission order. The native queue keeps
  a coordinate index of its latest queued or active chunk tasks, maintained
  under the vanilla task lock. Pending lookups use that index, then the
  detached pending-copy lookup, preserving the newest native task's precedence.
- Virtual threads borrow shared-pool leases and transact across up to 16
  chunks or 8 MiB at a time. Oversized payloads run in their own transaction.
  The writer count is one quarter of the configured pool size, rounded down
  and bounded to one through four. On saturation, the native save worker
  waits before taking more tasks. The original native queue can still grow.
  A failed bulk transaction rolls back and retries its checkpoints
  individually. The native save worker drains detached work before exiting.
- The native map-download worker accepts a database hit through its existing
  buffer branch when an in-memory request buffer is absent. Misses continue
  through the original fallback. Both array and large-area requests consult
  the committed coordinate index before querying PostgreSQL, and filter known
  absent coordinates out of batch windows. Prepared native buffers retain
  precedence, and an in-flight checkpoint keeps its coordinate eligible for
  a database read until publication. The async reply lane preserves all four
  native chunk result values and uses the vanilla enum encoding. The 42.23
  original-JAR preflight checks the PostgreSQL download and buffer-release
  hooks. PostgreSQL-backed delivery to a connected 42.23 client still needs
  runtime validation.

### PostgreSQL journal heartbeat

PostgreSQL diagnostics collect chunk timings, detailed counters, and the payload
fingerprint sample by default. Set `-Dapocbr.postgres.verboseDiagnostics=false`
on the server JVM at startup to disable them. The setting is independent of
chunk persistence and server/Lua telemetry. Failure reporting remains active.

When diagnostics and PostgreSQL chunks are enabled, the `[Player-Journal]`
heartbeat appends `chunk*` fields. With player persistence disabled, the square
writer emits the same heartbeat with `state=CHUNK_WORKERS`. The isolated
chunk migration and PostgreSQL benchmark fixtures opt in for their counter
assertions and reports. Queue depths and active
coordinates are point-in-time samples. Counts, elapsed milliseconds, and
maxima are cumulative since startup. The load queue counts cells and the
save queue counts native tasks. Neither includes the task already taken by
its worker.

`chunkLoadRead*` includes pool acquisition, SQL, and assembly.
`chunkLoadDecode*` includes native decoding, disk fallback, and generation.
`chunkPendingLookup*` covers native and detached pending-save lookup and copying.
`chunkSaveSerialize*` covers normal native save serialization and span
capture. `chunkSaveWrite*` includes connection acquisition, batched upserts,
baseline writes, and commit. `chunkSaveCommit*` isolates transaction commits.
`chunkSaveCommitted` counts checkpoints and `chunkSaveBatchCommits` counts
bulk transactions. `chunkSaveBatchKeys` counts checkpoints committed by those
transactions. `chunkSavePendingBytes` covers staged and in-flight detached
data. `chunkSaveBatchesInFlight` tracks active writers, and
`chunkSaveBatchRetries` counts failed bulk transactions sent to individual saves.
`chunkBaselineRowsWritten` counts inserted or changed baseline square records
after commit. `chunkBaselineRowsDeleted` counts slots removed from a baseline.
`chunkBaselinesPublished` includes metadata-only baseline refreshes.
Square and object mutation workers also expose queue depth, in-flight entries,
committed entries, and retries. `chunkDownloadDbHits` counts square-backed
array requests served from PostgreSQL, including native-payload fallback
from the database.

The load and download paths report `Borrow`, `CombinedQuery`,
`Assembly`, and `FallbackQuery` separately. `Borrow`
includes connection setup. The loader reports one borrow and return per
cell with database reads. It also reports `chunkLoadIndexWarm*`,
`chunkLoadIndexSkips`, and `chunkLoadBatch*` for warming, avoided misses,
batch size, and invalidations. `chunkLoadReadCount` counts loader decisions,
including skips. The SQL statement totals are the batch and combined query
counters. `chunkLoadIndexWarmCount` includes recovery attempts and
`chunkDownloadIndexSkips` counts requests that avoided SQL using confirmed
chunk absence. The load and download `IncompleteBaselines` counters measure
matching baseline metadata with missing or inconsistent record lengths that
returned native payloads in the original statement. `RejectedBaselines`
counts Java-side validation failures, and `FallbackBatchQuery`,
`FallbackBatchKeys` and `FallbackBatchFailures` describe residual batch
recovery. Query time is
measured at the JDBC call and includes transport and result receipt.
`Assembly` covers consuming the square result and rebuilding bytes. The
load total also includes statement cleanup.
`chunkLoadLeaseReturn*` measures pool return separately. Saves split out the chunk
upsert, revision lookup, baseline advance or reconciliation, and commit.
`chunkSaveRollback*` measures full transaction rollbacks after failed saves.
A matching baseline advances in one joined update. The native upsert returns
the new revision, and a separate lookup is used when an unchanged native row
requires baseline repair. `chunkSaveDiffHits` counts in-process checkpoint
references found, `chunkSaveSqlSkipped` counts saves that skipped JDBC,
and `chunkSaveSquareRowsSent` counts square payloads submitted before commit.
`chunkSaveDiffCacheBytes` measures the retained payload and span-array bytes.
`chunkSaveBorrowCount`,
`chunkSaveLeaseReturnCount`, and `chunkSaveMaxWritesPerLease` describe lease
reuse. Compare counts and time deltas between consecutive heartbeats.
To separate database execution and waits from client-side time, sample
`pg_stat_activity` for `application_name = 'ApocBR-game-persistence'`
during the same interval and inspect `state`, `wait_event_type`, and
`wait_event`.

For mutation activity, compare `chunkSquareMarkedFrames` to
`chunkSquareFrames`, then look at mark sources, coalesced marks, captured
entries, and frames that end with a dirty backlog. The square and object
writers distinguish committed entries from JDBC-reported changed rows,
skips, and unknown update counts. An upsert can change only the capture order.
The square writer therefore samples roughly one in sixteen coordinate keys
after confirmed writes and compares the CRC and length against the last
sample for the same coordinate in a bounded 1,024-slot table.
`chunkSquarePayloadFingerprintMatches` relative to
`chunkSquarePayloadComparable` estimates repeat payloads. The sample retains
fingerprints and coordinates and leaves write decisions unchanged.

A database error or corrupted database header surfaces as an I/O failure.
Only a successful query with zero rows enables file fallback. The experiment
relies on native worker error reporting, and a failed load can strand a cell
request. Durable retry and automatic recovery are outside the experiment.
Use it on isolated copies until outage, immediate reload, connected-client,
restart, and Linux-host acceptance are covered.

Each lookup checks one coordinate using PostgreSQL's usual buffer cache.
The 64-row replay timings cover a different query shape and exclude save
commits and native codecs.

## Validation

On Windows with JDK 25 and the original 42.23.0-RC1 archive (SHA-256
`88987df1947615122ef2e565f16ea61ad8c090e32107efed7511416ca45e436f`),
`mvn package -Dtest=PostgresChunkHookTest -Dmaven.jar.forceCreation=true`
passed all five tests. The original-JAR fixture executes the transformed
`SaveChunkThread.addTask`, `takeTask`, `finishTask`, and
`getPendingChunkData` paths for duplicate coordinates, unloaded tasks,
request reuse and non-chunk tasks. It also exercises both transformed
download worker commands against missing coordinates, including the native
array requeue, with no database borrows. Index tests cover commit merging
and rejection of a rebuild invalidated by an uncertain commit. The same
fixture passed with the shaded agent and JVM bytecode verification enabled.
A real PostgreSQL recovery after an interrupted commit and a matched
post-wipe multiplayer workload remain runtime validation work.

The 2026-12-19 chunk-loading investigation sampled 160 matching baselines in
the affected local-test dataset using read-only PostgreSQL transactions.
Sixty-four version-251 baselines retained their prefix, suffix and native
checkpoint but had zero square records. The other 96 version-253 baselines
reconstructed correctly. Using the same coordinates and production read
pipeline, the previous shaded agent executed 10 batch queries, 64 individual
combined queries and 64 individual fallback queries (8,658 ms cumulative JDBC
query time). The updated shaded agent executed 10 batch queries (774 ms),
classified all 64 incomplete baselines in SQL, reconstructed the other 96
and returned byte-identical native payloads for all 160. This is one bounded
read comparison against the configured database, not a multiplayer tick
benchmark or a database repair run. Existing rows are reconciled on the next
native checkpoint; no persistent data was modified by the diagnostic.

The [live storage comparison](../validation/server-integration.md#live-chunk-storage-ab-benchmark)
runs matched disk and PostgreSQL arms for generation, migration, and
prewarmed reloads through the shipped worker hooks.

Run the [two-pass integration fixture](../validation/server-integration.md#disk-to-postgresql-chunk-migration)
against the original game JAR. It imports 255 disk chunks and generates one
missing chunk, then checks PostgreSQL reloads, preserved disk bytes, schema
history, and save drain in a disposable database.

The Windows run with original 42.22.2 and PostgreSQL 17.6 passed using the
shaded agent. It reused disk baseline `run-16483898819448985441` and retained
the migration run as `run-2800062976259645545` under `target/server-integration`.
Five PostgreSQL reloads each decoded 256 chunks, and the server exited cleanly.

## Experimental square mutation capture

Square capture starts with the PostgreSQL chunk feature.
The engine migration runner applies `V3__chunk_square_mutations.sql`
and verifies engine-role access. The primary key starts with
`(dataset, wx, wy)` for future chunk reads, followed by the individual
square coordinates. PostgreSQL derives chunk coordinates from the world
coordinates. A null payload records a square that the native codec would omit.

The module observes tile and special-object placement, object removal, sprite
and color changes, and square/object hot-save notifications. It coalesces by
live square on the simulation owner and validates the chunk load ID and square
identity before encoding the square with the native codec at map postupdate.
Removal marks require a change to the serialized object list or the corpse
list. The heartbeat breaks out skipped transient moving-object removals,
skipped ordinary removals, and accepted or skipped corpse removals.
Capture checks a soft 1 ms budget between squares, visits at most 16 per frame,
keeps at most 512 dirty squares, and hands a detached payload of at most
256 KiB to a queue of 128. The writer uses qualified SQL, batches up to 32
requests, keeps a failed batch for retry, and skips older capture orders.
Shutdown attempts one final budgeted capture, logs remaining capture gaps,
and drains queued writes within a bounded wait.

This table is a shadow projection of observed mutations. Native chunk blobs
remain authoritative for disk import, reload and downloads. Unchanged squares
have no baseline in this table. Direct list mutations and arbitrary nested Lua
modData edits can bypass the hooks. Unloaded, oversized or otherwise
uncapturable work is counted as a gap. There is no crash-replay journal.
The native square codec can also set the game's entity-save flag when it sees
a MetaTag component. The experiment retains that native codec behavior.

The [isolated chunk migration integration](../validation/server-integration.md#disk-to-postgresql-chunk-migration)
also verifies engine-role access, exact native square bytes after placement,
repeated edits and removal, and queue drain. Capture wall time and payload
bytes are recorded separately from database commit wall time and lag.

## Square-backed map reloads

With square capture enabled, the map loader first honors a native pending-save
buffer. Otherwise it looks up the current PostgreSQL chunk row. A true database
miss still uses the original disk or generation path, and the existing save
worker imports that chunk to PostgreSQL.

V4 ties a complete set of square records to each current native blob revision.
The existing persistence serialization records the boundaries of the square
bytes it already writes. The storage worker publishes those records and the
non-square prefix and suffix with the whole blob in the same transaction.
The save worker retains up to 4,096 recent committed checkpoints, with a
combined 16 MiB limit for bytes and span arrays. This uses exact byte
comparisons and assumes one checkpoint writer per dataset. Cold and evicted
coordinates use the database reconciliation path. On a hit, an identical
checkpoint skips JDBC unless a square capture may require advancing the
baseline watermark. The watermark update preserves mutations newer than
the snapshot being published. Changed checkpoints send only new or changed
square slots and skip pruning if no slot disappeared. A metadata-only edit
sends zero square rows. The chunk and baseline each store one current revision.
The native blob and captured baseline commit together. A SQL failure rolls
back the entire checkpoint and leaves the previous committed data available.
Blob changes advance the revision automatically.

Reloads read a matching baseline, its ordered records, and newer mutations
in one statement. They verify the raw baseline record lengths against the
native checkpoint before applying mutations, then assemble and validate the
native payload before handing it to the native decoder. Missing, outdated or
incomplete square baselines return the last complete native blob in the same
statement. This prevents newer mutations from making an incomplete baseline
appear valid. If Java assembly fails validation, a single-coordinate fallback
query or a bounded batch retrieves the native blob for the original revision.
A revision change triggers a fresh combined read. A database miss uses
vanilla fallback.

For a cold checkpoint whose native bytes are unchanged, baseline watermark
advancement now requires a matching revision and complete baseline length.
An incomplete baseline is fully republished in the normal save transaction.
The in-process checkpoint cache retains the metadata-only optimization for
previously confirmed identical checkpoints.

The assembler keeps the stored format version. Vanilla decodes older chunks
with that version, then writes the current format on the next native save.
PostgreSQL commits the resulting blob and its new baseline through the usual
checkpoint path. For a legacy baseline, only square mutations from the same
writer epoch are applied because older mutation rows carry no format version.
Incremental square capture resumes after a current-format baseline commits.
The full native save persists live changes made before that checkpoint.

The assembler allocates one output buffer at the stored length. Recording
reuses primitive span arrays on the save threads and keeps at most 64
pending layouts. The JDBC writer streams slices from the existing detached
save payload and limits each insert batch to 64 records. The comparison cache
contains detached data only. The derived path is capped at 8 MiB per chunk.

## PostgreSQL-backed player downloads

PostgreSQL chunk persistence also enables this download path. Provision the
database outside the game and use the existing engine connection settings.

A loaded chunk with a published square baseline bypasses the vanilla
`SaveLoadedChunk()` call in `PlayerDownloadServer.update()`. The existing
per-connection worker acquires the committed baseline and newer captured
square records for a window of up to 16 queued chunks in one statement, assembles native
native bytes in the baseline's format, updates level masks, length and CRC, and uses the
existing CRC comparison, compression and packet transport. Workers have
no reference to the live world and retain no chunk payload cache.
The server thread keeps only weak per-incarnation publication markers.

Each worker loads the next window on demand and keeps results only until
their request is handled or the native command ends. Prepared native
snapshots still take precedence. The window carries at most 8 MiB of
chunk payload bytes from PostgreSQL. Results outside that budget, failed
batch queries, and rejected batch payloads use the existing individual read
and retry logic. The worker preserves native cancellation, per-connection
request numbering, CRC checks, and buffer ownership. Large-area commands
batch native-payload reads with the same limits.

The heartbeat reports `chunkDownloadBatchQueryCount` and
`chunkDownloadBatchKeys` for array commands. The corresponding
`chunkDownloadNativeBatch*` fields describe large-area commands. Individual
query counters still show exceptional reads. Map-loader queries are
reported separately.

V5 adds one ordering domain for native checkpoints and incremental square
records. A PostgreSQL sequence reserves a process epoch at startup. Square
overlays are eligible only if their order follows the checkpoint, and a
successful checkpoint also advances that boundary when the full blob bytes
are identical. The enabled map loader uses the same committed view.
A pending native save takes priority during map reload.

An initial loaded chunk without a usable published baseline can still use
the native snapshot path. A worker database miss or I/O failure requeues
through the native pending path and requests a native snapshot on retry.
The full blob is a compatibility fallback for a missing or invalid derived
baseline. Mutation coverage is still limited to the installed hooks, so a
committed view may lag live state. The current rollout keeps the full native
save path as the reconciliation checkpoint.
