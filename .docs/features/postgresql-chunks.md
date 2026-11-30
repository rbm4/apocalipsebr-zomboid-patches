# Experimental PostgreSQL chunk persistence

The root agent targets the original 42.22.2 dedicated server. The feature defaults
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
  names, and the loader configures repeatable-read isolation once per lease.
  The read transaction ends between chunks so each chunk gets its own
  snapshot. Download workers use qualified reads on separate pooled leases.
- Both loaded and unloaded native save tasks still serialize the chunk. The
  save worker replaces their shared file writer with a synchronous upsert
  and commits before native completion. The first save imports the chunk even
  if its bytes match its old disk file. Subsequent identical payloads skip the
  SQL update. Vanilla drains the save worker before shared pool shutdown.
- The native map-download worker accepts a database hit through its existing
  buffer branch when an in-memory request buffer is absent. Misses continue
  through the original fallback. Connected-client validation is still open.

### PostgreSQL journal heartbeat

The `[Player-Journal]` heartbeat appends `chunk*` fields when PostgreSQL
chunks are enabled. With player persistence disabled, the square writer
emits the same heartbeat with `state=CHUNK_WORKERS`. Queue depths and active
coordinates are point-in-time samples. Counts, elapsed milliseconds, and
maxima are cumulative since startup. The load queue counts cells and the
save queue counts native tasks. Neither includes the task already taken by
its worker.

`chunkLoadRead*` includes pool acquisition, SQL, and assembly.
`chunkLoadDecode*` includes native decoding, disk fallback, and generation.
`chunkPendingLookup*` covers native pending-save lookup and copying.
`chunkSaveSerialize*` covers normal native save serialization and span
capture. `chunkSaveWrite*` includes connection acquisition, the chunk upsert,
baseline writes, and commit. `chunkSaveCommit*` isolates the commit call.
`chunkBaselineRowsWritten` counts square records after commit. Square and
object mutation workers also expose queue depth, in-flight entries,
committed entries, and retries. `chunkDownloadDbHits` counts square-backed
array requests served from PostgreSQL, including native-payload fallback
from the database.

The load and download paths report `Borrow`, `MetadataQuery`,
`RecordsQuery`, `Assembly`, and `FallbackQuery` separately. `Borrow`
includes connection setup. The loader reports one borrow and return per
cell with database reads, and a transaction reset per chunk. Query time is
measured at the JDBC call and includes transport and result receipt.
`Assembly` covers consuming the square result and rebuilding bytes. The
load total also includes statement cleanup and the transaction reset.
`chunkLoadLeaseReturn*` measures pool return separately. Saves split out the chunk
upsert, savepoint operations, revision lookup, baseline advance or rebuild,
and commit. Compare counts and time deltas between consecutive heartbeats.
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
It checks a soft 1 ms budget between squares, visits at most 16 per frame,
keeps at most 512 dirty squares, and hands a detached payload of at most
256 KiB to a queue of 128. The writer batches up to 32 requests, keeps a
failed batch for retry, and skips an SQL update when payload bytes agree.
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
An unchanged blob with a matching baseline skips the square writes.
A savepoint lets the worker commit the native blob if the optional baseline
write fails. Blob changes advance the revision automatically.

Reloads read a matching baseline and its ordered records in one
repeatable-read transaction, assemble the native payload, and check its
original length and CRC before handing it to the native decoder. Missing,
outdated, or invalid square baselines use the current PostgreSQL blob.
A database miss uses vanilla fallback.

The assembler allocates one output buffer at the stored length. Recording
reuses primitive span arrays on the save threads and keeps at most 64
pending layouts. The JDBC writer streams slices from the existing detached
save payload and limits each insert batch to 64 records. There is no retained
chunk payload cache in the JVM. The derived path is capped at 8 MiB per chunk.

## PostgreSQL-backed player downloads

PostgreSQL chunk persistence also enables this download path. Provision the
database outside the game and use the existing engine connection settings.

A loaded chunk with a published square baseline bypasses the vanilla
`SaveLoadedChunk()` call in `PlayerDownloadServer.update()`. The existing
per-connection worker acquires the committed baseline and newer captured
square records in one repeatable-read transaction, assembles native
251-format bytes, updates level masks, length and CRC, and uses the
existing CRC comparison, compression and packet transport. Workers have
no reference to the live world and retain no chunk payload cache.
The server thread keeps only weak per-incarnation publication markers.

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
