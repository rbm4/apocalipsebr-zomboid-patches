# Client animation XML and script prewarm

The client agent enables this feature for launcher sessions that specify
`-Dapocbr.launcher.mods`. Direct launches can opt in with
`-Dapocbr.clientAssetPrewarm.enabled=true`. The same property set to `false`
disables the module. It is independent of experimental async Lua preparation.
Dedicated-server execution bypasses all caches.

At the end of `GameWindow.init()`, the client thread enumerates the effective
XML paths in `media/AnimSets` and `media/actiongroups` through the original
`ZomboidFileSystem` mod resolution. The agent prepares raw DOM documents with
the game's secure document-builder configuration. Invalid, unreadable, oversized
or out-of-budget files are left to normal loading. The startup scan considers
at most 16,384 paths.

The installed `PZXmlUtil.parseXmlInternal(String)` advice caches the normalized
raw XML of animation and action-state files. A SHA-256 fingerprint of the actual
file bytes and its resolved path select the entry. It returns a detached document
copy. The original public XML loader still validates paths, resolves `x_include`
and `x_extends` through the current file map, applies inheritance, runs JAXB,
and constructs live animation objects. Changes to an included file use its new
contents even when its size and mtime are preserved. Direct `ActionGroup`
metadata parsing through `DocumentBuilder.parse(File)` remains vanilla.

The installed `ScriptParser.stripComments`, `parseTokens` and `parse` advice
captures ordinary startup script processing. Comment and token caches use exact
source strings. The syntax-tree cache additionally keys by the current
`ScriptBucket` object identifier so generated block UIDs stay consistent.
It returns fresh lists and deep copies of the parsed blocks and their values.
The original script loader still reads the selected files, checks their content,
registers script objects, applies templates and mod order, builds checksums,
and runs Lua and world callbacks.

The four caches are process-local and bounded. XML, comment, token and syntax
tree retention weights are capped at estimated 64, 16, 32 and 64 MiB,
respectively, with entry limits of 16,384, 8,192, 32,768 and 65,536. These weights
are estimates, not measured retained heap sizes. Files over 1 MiB and script
inputs over 2 Mi characters bypass caching. The original startup parser can
replace older entries using LRU. During multiplayer execution misses fall through
to vanilla without evicting the prepared startup set. No worker or live game
registry is retained by the cache. Process exit releases the cache.

`Core.ResetLua(String, String)` emits hit and miss deltas for the connected reload,
plus existing entry counts and total reset duration. Cache-ineligible inputs
are excluded from the counts. The startup log reports XML files prepared and
elapsed time. These figures permit matched cold-start and connection measurements
without changing the server handshake or the Lua reset lifecycle.

## Validation

Focused tests check the original 42.23.0-RC1 bytecode, the registered module,
the XML case hotfix, the bounded caches, exact source and UID reuse, detached
return values, modified XML includes, the startup hook with native graphics
suppressed, disabled behavior and dedicated-server bypass. The fixture exercises
the real `PZXmlUtil` and `ScriptParser` methods. A graphical client connection
with the production Workshop set remains necessary to assess end-to-end load
time, startup cost, cache coverage and retained memory.

### Parser comparison, 2026-12-18

Windows, original 42.23.0-RC1 archive SHA-256
`88987df1947615122ef2e565f16ea61ad8c090e32107efed7511416ca45e436f`,
JDK 25.0.1, G1, `-Xms512m -Xmx1024m`. Separate JVMs ran the same workload
using the production shaded agent with the asset cache explicitly enabled or
disabled (comparison agent SHA-256
`42a2db9a059daea55a1c473de937a3e4a83263882f383ab9f8975cd1233a9d52`):
the first 512 nonempty animation XML files and first 64 nonempty
script files in sorted base-game paths. The script pass strips comments,
tokenizes modules and their objects, and parses 72 object bodies under their
script-object identifiers. The first round captures parser results, followed
by four matching read-only rounds. The final three rounds give these medians,
with per-thread allocated bytes measured by the JVM thread management bean.

| Stage | Vanilla ms | Cache ms | Vanilla allocated bytes/op | Cache allocated bytes/op |
| --- | ---: | ---: | ---: | ---: |
| Raw animation XML (512 files) | 67.93 | 51.47 | 33,110 | 5,271 |
| Script lexical/tree parsing (72 object bodies, including module/file tokenization) | 9.47 | 5.24 | 5,519 | 2,941 |

All 512 XML, 64 comment, 128 token and 72 block lookups hit during each reused
round. Both arms produced the same result accumulator. The XML warm-round
latencies ranged from 66.44–70.22 ms and 49.54–71.68 ms, respectively. Script
latency ranged from 5.24–12.84 ms and 5.09–7.38 ms. The isolated on-demand
capture round took 184.82 vs 455.58 ms for XML and 21.50 vs 21.71 ms for
scripts. The proactive full startup scan is a different workload and its own
cost remains to be measured on the graphical client. No retained-memory or
GC-pause result is inferred from allocation volume.

The parser-only acceptance target for this matched corpus is exact results and
complete hits on unchanged inputs, with lower warmed allocation per operation
and no regression in the median parser-stage time. It passed this diagnostic.
Raw comparison logs and the standalone harness are under
`target/client-asset-prewarm-comparison/` in the local build directory. A
representative full-profile A/B remains necessary for client performance
acceptance.
