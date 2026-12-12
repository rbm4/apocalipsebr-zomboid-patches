# Async chunk replies

In original 42.22.2, `PlayerDownloadServer.update()` handles download requests
on the server loop, snapshots loaded chunks, and submits the snapshots to the
per-connection download worker. The worker compresses the payload, reads
chunks from disk when needed, and sends `SentChunk`. The server loop also
sends some `NotRequiredInZip` and `ChunkNotReady` replies inline.

The agent routes those inline replies through the same worker. The worker
preserves the native packet header, fields, priority, reliability and ordering
channel, with its own direct buffer for the new replies. The status batch
precedes the payload command from the same update. The server does not take a
connection send-buffer lock or wait for a worker result when handing off the
batch. The existing native chunk serializers and compression paths still run
on their original threads.

Each connection can have one status batch in flight. The update stops taking
more bookkeeping items after 236 replies, with space for up to 20 additional
replies from serialization errors in the native chunk batch. Requests that
have yet to be processed stay in their native queues or lists. The following
updates for that connection yield while the worker is still sending its batch.
A transport failure is recorded and the worker continues. Client request
handling remains vanilla.

`UdpEngine.removeConnection` retires the exact connection's worker.
`PlayerDownloadServer.destroy()` detaches it without a join. Retirement
discards queued work and prevents subsequent send attempts. A send already
entering the native transport can finish. Final peer shutdown joins the
remaining workers before calling native `Shutdown` so the peer cannot be
freed during a send. Set
`-Dapocbr.optimization.chunkAsyncSend.enabled=false` to restore the vanilla
paths at JVM startup.

## Telemetry and validation

- `players.relevanceAndDownloads.downloadUpdate.serialize`,
  `.pending` and `.deduplicate` measure the corresponding server-thread
  work inside the download phase. Serialization still reads live world
  state and has no elapsed-time cap.
- `network.chunks.async.statusTransport` and `.payloadTransport` report
  worker wall time for packet preparation and transport. These window
  phases can overlap simulation. `network.chunks.async.backpressure`
  counts skipped connection updates while a status batch is in flight.
  `network.chunks.async.statusSendFailed` counts failed send attempts for
  the newly deferred replies.
- `ChunkAsyncSendTest` runs the installed hooks on the original game JAR
  with a controlled transport. It covers the enable flag, status packet
  headers and ordering, backpressure, transport failure, continued vanilla
  payload delivery, disconnect, and final peer shutdown.
- On Windows with Java 25, Maven packaging completed with 141 tests,
  no failures or errors, and 3 skipped. The isolated fixture also passed
  against the shaded agent with the feature enabled and disabled. The
  original game archive SHA-256 was
  `3C4A7C5F149D784758C6FB5F8FA85F3A21D572E38BC081400E89035F8120D287`.
- Live client streaming, RakNet behavior under congestion and impact on
  the production spike require live validation.


## Input ownership for loaded-chunk encoding

A download owns its output buffer. The dedicated-server simulation still owns
the loaded chunk, square membership, and gameplay state reachable through
each square. A single download worker serializes one command at a time for
its connection. Other workers can concurrently receive requests for the same
chunk.

- **Chunk lifetime and shape.** `IsoChunk.setSquare` can grow the Z range
  and replace the array of levels. `ServerMap.Unload` removes the chunk from
  the world before handing it to the save task. The task holds it until it
  releases it for recycling. That ownership handoff explains why native
  unload-time encoding can run off-thread. A reference retained by the
  download queue has no equivalent lifetime guarantee.
- **Square and object structure.** Lua gets live object, special-object,
  dropped-item, and corpse lists through the square getters. Lua can mutate
  exposed Java collections directly. Vanilla's shared `ISClearAshes` does
  this through `getObjects():remove(...)`. A square's flags and object
  record must describe the same object. Nested object saves can also read
  attached sprites, containers, corpse state, and entity components.
- **Lua tables and packet updates.** Square, object, and inventory-item
  `getModData` returns the live table. In the original JAR, ordinary Lua
  table assignments reach Kahlua `rawset`, and the default table wraps a
  `LinkedHashMap`. The byte-buffer save visits the table twice for the
  count and entries, then recurses into serializable nested tables.
  Square, object, and item mod-data packets also load directly into their
  targets. Hooking placement and removals, transmission, or
  `flagForHotSave` alone misses direct and nested edits. The vanilla
  `IsoChunk.revision` field does not track those mutations.
- **Native encoder state.** The square serializer can mark
  `GameEntityManager.needSave` when it sees a MetaTag component. Preserve
  that notification on the world owner when moving encoding. String
  encoding and identical-item compression already use thread-local
  scratch, and bit headers use concurrent pools. The inventory encoder
  already fills in its record count after writing and still retains live
  inventory item references in its temporary groups.

The locally installed ApocalipseBR mod fixes exercise these boundaries.
BasementDig can create negative-Z squares, attach marker modData and place
objects. Minidoracat can update a nested `builderOverlays` table on a live
object while editing attached sprites, and writes stair flags straight into
square modData. These paths are examples of applicable writes. Attribution
of a production stall still requires a measurement of the affected chunk.

Safe worker input can be detached records, previously encoded bytes with
verified freshness, or exclusively owned world data after a lifetime
handoff. An on-demand native encoding pass on the owner preserves custom
codec behavior but still pays the nested serialization cost there. A
detached model that moves that work off-thread needs coverage for concrete
object and component serializers. A revision-based cache needs verified
mutation coverage, including nested modData and direct list edits. A budget
checked between squares can spread native work over ticks, with a separate
cost bound needed for an expensive individual square.

The [download burst baseline](../validation/server-integration.md#chunk-download-format-and-burst-baseline)
provides a wire-format oracle for stable loaded chunks. Extend it with a
controlled second connection and a worker barrier for topology changes,
nested modData writes, inventory edits, cancellation, and unload or reuse
before claiming an offload is safe under those conditions.
