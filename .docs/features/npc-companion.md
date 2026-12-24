# NPC companion listener

The patched dedicated server accepts concurrent sessions from the NPC service. The service's managed TLS ingress exposes the public endpoint. The agent listens on IPv4 loopback behind that ingress and verifies externally provisioned API keys. Each key ID grants one active session and one native character when the NPC actor module is enabled. See the [wire specification](../../../apocalipsebr-npc-engine/.docs/npc-companion-protocol-v10.md).

## Entering API keys

Set `APOCBR_NPC_COMPANION_API_KEYS` in the dedicated server's service environment. Use the issued key as-is for one engine, or a comma-separated list for multiple engines. Set the matching single key in each NPC engine's `NPC_COMPANION_API_KEY` service variable. Each key has the format `id.secret`. The issuer generates each secret from 32 random bytes and supplies it as unpadded Base64url. IDs are 1–64 letters, digits, hyphens or underscores. The server supports up to 32 distinct IDs and requires a distinct secret for each ID.

Adding the environment variable enables the listener. To rotate or revoke keys, update the list in the service environment and restart the dedicated server. A replacement key can keep the same ID. The agent stores key verifiers and logs public session and key IDs.

| Optional JVM argument | Meaning |
| --- | --- |
| `-Dapocbr.npcCompanion.port=16272` | Private loopback backend port. The fixture uses zero for an OS-selected port. |
| `-Dapocbr.npcCompanion.enabled=false` | Disable the backend even when keys are provisioned. |
| `-Dapocbr.npcCompanion.spawn=11417,6877,0` | Optional server-owned spawn tile. The server searches for a nearby free tile in loaded map data. With the default unset, it searches near the first fully connected ordinary player. |

Use the same original game JAR to package both the agent and the engine. Update both together for protocol v12. Actor admission uses the existing `apocbr.npc.enabled` and `apocbr.npc.actors.enabled` features, which default to enabled. Run the NPC engine with its default `engine` command to synchronize, validate content and request the actor. `connect` checks host authentication alone and `validate-content` completes the content handshake without an actor.

The visible name is `NPC-<key ID>`. The server chooses a loaded, free tile and uses an ID from the native NPC pool shared with other agent actors. The body is temporary and stays stationary during the lease. Stopping the engine releases the body, and a reconnect creates a fresh presentation ID. The native ID pool does not recycle during a server process lifetime. An observer on the same Steam server should enter the world before starting the engine when no fixed spawn is configured.

The headless engine can declare A-Life control on its first actor acquisition. The authenticated session generation fixes the mode, and each body admitted under it skips the server NPC activity and recurring custom physiology updates. This applies to account-free and account-backed bodies. The companion bridge still owns admission, server movement validation and release, with the native server retaining damage, presentation and persistence. Closing or replacing the session retires its body through the existing lease cleanup. Changing control mode on a live session closes it. A-Life control requires the matching updated engine and agent. A-Life admission selects the vulnerable companion-alife profile, which retains the idle server behavior but disables NPC God Mode. Legacy stationary NPC profiles retain their configured cheats. Native damage projects health without overwriting the unrelated observed stats of a headless-controlled body.

## Managed TLS ingress

The service operator provisions a TLS 1.3 TCP endpoint for the DNS name each NPC engine uses as `NPC_HOST`. Use a certificate issued by a CA in Java's default trust and the issuer's automated renewal. Terminate TLS on the game server host and forward the TCP stream to `127.0.0.1:16272` in the same network namespace. The NPC engine defaults to public port `16271`. The backend bind is fixed to loopback so the public network can only reach the encrypted endpoint.

This example uses NGINX with its stream SSL and proxy modules. Place the `server` block in the site's `stream` context and point the certificate paths at the service's managed files. Reload the ingress after its certificate is renewed. [NGINX stream TLS](https://nginx.org/en/docs/stream/ngx_stream_ssl_module.html) · [NGINX stream proxy](https://nginx.org/en/docs/stream/ngx_stream_proxy_module.html) · [Let's Encrypt automation](https://letsencrypt.org/getting-started/)

```nginx
stream {
    server {
        listen 16271 ssl;
        ssl_protocols TLSv1.3;
        ssl_certificate /etc/letsencrypt/live/bridge.example.com/fullchain.pem;
        ssl_certificate_key /etc/letsencrypt/live/bridge.example.com/privkey.pem;
        ssl_handshake_timeout 10s;

        proxy_connect_timeout 2s;
        proxy_timeout 30s;
        proxy_pass 127.0.0.1:16272;
    }
}
```

The `NPC_COMPANION_LISTENING` server log identifies the backend port, native Steam mode, and original game SHA-256. A failed backend bind or archive check logs `NPC_COMPANION_START_FAILED` while the native game listener stays active. The agent closes all sessions on entry to native shutdown.

## Companion locomotion

The standalone engine and server NPCs share `NativeHumanStride` (native animation root displacement) and `MovementPrediction` (collision-clipped straight-line prediction quantization). The companion submits the latest position from a simulation clock independent of the bridge's reply time, retaining exact progress at turns and at arrival. The owner validates the walking budget, streamed destination and collision, then validates prediction up to the supported ten eighth-tile units before sending the native observer packet. The authoritative actor stays at the committed position. The NPC factory skips duplicate moving heartbeat packets for companion actors and publishes a stop when movement becomes stale. Validation on 2026-12-21 against the original 42.23.0 archive passed the isolated non-Steam door workflow with an ordinary observer and autonomous roaming. Both runs reported native stride displacement at approximately 1.474 tiles/s. The observer received 25 moving prediction packets (up to ten units) without consecutive duplicate positions; the median accepted movement interval was approximately 202 ms. The roaming fixture measured approximately 1.35 tiles/s on straight consecutive movement segments and completed multiple routes with orderly shutdown. Visual acceptance on the live Steam modpack remains pending.

## Owner-thread self-care

The headless A-Life brain sends self-care requests through the authenticated companion connection. The server validates and executes them from the existing per-owner-tick lease scheduler. A detached view is included only with a due needs sample for a live actor; it carries at most one safe root-inventory DRINK, EAT, and BANDAGE item, bleeding-part bits 0-16, and a `canRest` flag. `canRest` requires a live, standing, awake actor on a loaded square. `canSleep` is always false.

The engine prioritizes BANDAGE when a view has both an eligible one-use dressing and an unbandaged bleeding part. The server rechecks the exact root item and body-part reference on every poll, then calls native `BodyPart.setBandaged` and `InventoryItem.UseAndSync` at commit. Dressings are limited to `Base.Bandage` and `Base.RippedSheets`; infected items are rejected. `UseAndSync` consumes and synchronizes an item when its native `isDisappearOnUse` flag is true and its current use count is one, which the view and resolver require. DRINK and EAT retain native `IsoPlayer.Eat` behavior, with modeled need relief applied only after successful consumption.

REST is modeled only: it requires a live, stationary actor and modeled fatigue of at least 70, waits three seconds, then applies the bundled Lua `rest` relief (30 fatigue points) and persists the resulting modeled state. It does not change vanilla fatigue or set an asleep flag. DRINK/EAT and BANDAGE waits are one and two seconds. Unsafe or stale operations are canceled, and terminal results require a newer view before another start. Native SLEEP remains unsupported until a sleep/wake lifecycle is traced and accepted.

Focused regression coverage is in `CompanionNeedsLuaTest`, `CompanionSelfCareHistoryTest`, `ObservationWireTest`, `SelfCareWireTest`, and the engine `ALifeSelfCareTest`. This coverage does not establish live-server or Workshop acceptance.

## Temporary owner stalls

The listener waits 7.5 seconds for a zombie exchange on the simulation owner. A timeout cancels queued work and returns an empty complete authority list, allowing subsequent requests on the same connection. Existing grants expire independently. The server logs `NPC_COMPANION_ZOMBIE_TIMEOUT` with the session and request sequence. Other request failures include the request kind and wait duration. Movement and door commands retain their authoritative confirmation rules.

## Isolated verification

Install the shared library with `mvn -f npc-shared/pom.xml install`, then package the agent with `mvn package` against the selected original archive. From the NPC engine repository run:

```powershell
mvn verify -Pserver-bridge-integration "-Dpz.it.agent.jar=Z:/git/Github/apocalipsebr-zomboid-patches/target/apocbr-agent.jar" "-Dpz.steam.build=27379912"
```

The profile starts an isolated non-Steam server and a test-only TLS ingress. Add `-Dpz.it.mode=steam` for a runtime that can initialize Steam. The fixture generates a temporary ingress certificate and distinct API keys. It records the archive, Steam build ID when provided, platform, Java version, and package SHA-256 digests under the engine's `target/server-bridge-integration`.

The fixture exercises cold and warm mod synchronization, native checksum validation, rejection of an invalid proof and actor acquisition without validation, concurrent authenticated engines, actor leases, duplicate and incorrect keys, server hostname validation, rotation across restart, native RakNet admission in the non-Steam lane, and shutdown cleanup. The non-Steam observer checks native late announcement and removal. The Steam lane starts the real native Steam listener and verifies actor creation and teardown with Steam enabled. Graphical Steam observation is a manual acceptance step.

## December 21, 2026 validation

Original Project Zomboid 42.23.0, Steam build 27379912, Windows amd64, Java 25.0.1. The packaged Steam fixture verified two actors, reconnect and shutdown release with the native Steam listener active. The ordinary non-Steam observer received the native actor announcements after joining late and received both removal packets. Companion bodies use reserved native NPC IDs and stay outside the ordinary Steam account and connection registries.

## Server-driven content (v4)

The companion startup hook captures the loaded native mod order and selected Build 42 directories, plus the native Lua, script and animation checksums. A worker creates an immutable ZIP from those mod trees and serves bounded authenticated blocks by SHA-256 digest. Host content validation is mandatory for actor acquisition. Server-side content changes require restart and a new snapshot. `NPC_COMPANION_CONTENT_READY` reports the prepared digest and size; `NPC_COMPANION_CONTENT_VALIDATED` records accepted native content proofs. A failed snapshot leaves actor acquisition unavailable.

The M2 fixture uses a versioned mod with a shared Lua assertion against a native script item, and a dependent common-only mod containing an incompressible payload spanning multiple transfer blocks. Both Steam and non-Steam lanes validated an empty cache, a digest-verified warm cache, a rejected checksum proof, and the pre-validation actor gate against the original patched game archive. Production Workshop modpack validation remains a deployment acceptance check. The disposable integration server uses the native player anti-cheat log policy (`AntiCheatPlayer=3`) because the join-only observer does not send movement updates and must stay connected through repeated native content loads. Companion checksum comparison is enforced independently.

## Actor-centered world view (v5)

After native content acceptance, the companion server captures an admitted character's native world settings and saved player profile, retains the surrounding server cells, and serves the 13-by-13 chunk window via owner-thread capture. Each request is checked against the active lease and actor-centered bounds. Native chunk and object-state bytes are detached before leaving the game thread; the socket worker hashes and compresses the snapshot, and an equal client digest receives an unchanged reply. Captures are limited to one per server owner tick, shared fairly between leases. The host continually refreshes changed chunks and the game clock, releases its native actor view on session loss, and reports the locally reconstructed chunk/door/floor counts. Movement and delegated entity authority follow in later protocol phases.

The Steam M3 integration fixture reconstructed the complete 169-chunk window at the server-selected Muldraugh spawn, with 12,113 floors, 1,666 walls and 95 doors, and restored the local actor from its native profile. The fixture opened and closed the same door through server Lua. The remote view observed both states through the companion chunk refresh, synchronized the native clock and released its local world on shutdown. A stable sweep subsequently reported zero changed chunks. The Steam listener and original packaged agent are exercised without an ordinary RakNet login.

## Authoritative movement (v6)

The existing companion server owner hook handles authenticated movement requests within previously streamed chunks of the current window. The NPC movement adapter applies native walkability, adjacent collision and occupancy checks, bounds movement by elapsed server time and the supported walking speed, and updates native actor square membership. Accepted positions are published with the existing native NPC movement adapter; rejected positions return a correction. The client advances its walking tick after each accepted result. The client reconciles corrections and continues streaming. Protocol v7 shifts the chunk window on both peers when the accepted position enters another chunk. The companion also supports native timed door actions with authoritative confirmation.

The packaged M4.2b fixture completed a six-tile route with 42 accepted updates from spawn (11417.5, 6877.5, 0) to (11419.5, 6875.5, 0) in both Steam and non-Steam server modes. An independent ordinary account in the non-Steam lane received the final native position and actor removal. The fixture also exposed a correction when a test observer occupied the walking route, so the successful walking fixture uses a separate observer spawn. Graphical observation by an ordinary Steam player remains to be verified.

The packaged M4.3 fixture crossed from chunk (1426, 859) to (1427, 859) and then (1427, 860) in both server modes. After each accepted crossing the window kept 156 overlapping chunks, and the client loaded the final 13-chunk leading edge and completed the route.

## Authoritative door actions

The companion runs the existing `ISOpenCloseDoor` timed action locally and sends its commit through the authenticated lease. The server resolves the streamed door slot and sprite, checks adjacency and native door constraints, and invokes `IsoDoor.ToggleDoor`. The reply carries the native door state. The companion applies that state before advancing the workflow.

The packaged M4.4 test confirmed opening and closing door (11419, 6875, 0), object slot 3, in Steam and non-Steam modes. The NPC walked from (11419.5, 6875.5) to (11419.5, 6874.5) between the server commits and verified the closed door blocked the return step. The vanilla RakNet door test also passed.


## Delegated zombie movement (v9)

`ServerMap.postupdate` invokes the companion owner to assign and expire short-lived grants for eligible zombies in the streamed actor view. The existing NPC hooks in `NetworkZombieManager.updateAuth` and `NetworkZombiePacker.getZombieData` consult the grant registry, and the `IsoZombie` pre-update, update and post-update hooks bypass server movement simulation for a live grant while preserving the server Lua zombie update callback. Ordinary player relevance ends the grant and returns the zombie to native ownership selection. A validated native NPC combat encounter, native corpse-drag acquisition, or explicit vanilla owner transfer revokes both companion grant indexes before committing its authority. The next complete grant result omits the old generation. A late report using that token cannot modify the zombie; a currently native-owned or handoff-relayed zombie is ineligible for delegation. Revocations log `NPC_COMPANION_ZOMBIE_REVOKED` with actor, zombie, generation and reason. Ordinary roaming reassessment respects a live companion grant. The server applies only validated movement and facing; native combat, damage, world mutations and missing or expired grants remain server-controlled. A bot can hold up to 16 zombie grants within an 18-tile range and outside the 2.5-tile contact boundary. There are at most 64 live grants across the world.

The companion loads native `ZombiePacket` baselines and runs the existing RakNet client CPU simulation on its native owner thread. Each result confirms accepted movement, provides a corrected baseline with a fresh token, or removes authority by omitting the ID. Wire and original-JAR transformation tests cover the protocol and hook contracts. Live movement, handoff to an ordinary observer, and mixed-player cleanup remain in the gameplay acceptance suite. On 2026-12-21 the isolated native zombie fixture verified companion-to-native encounter takeover, stale generation rejection, and slotless vision; the standalone roaming fixture verified delegated zombie simulation, grant revocation, and orderly release using the updated agent. The live Steam modpack remains the deployment acceptance workload.

A-Life sessions use the versioned observation exchange on the same `ServerMap.postupdate` owner path. The server captures the actor's position, current vitals and wound counts alongside nearby visible player and zombie contacts. It includes zombies controlled by native clients, the server or companion leases without changing grant eligibility. The capture is bounded by streamed squares, a five-tile same-floor radius and a contact budget. A timed-out owner request returns an unavailable observation and follows the regular zombie grant expiry rules.

A-Life can open supported single doors on its walking route. The lease-scoped action reuses the companion door validator and native `IsoDoor.ToggleDoor` on `ServerMap.postupdate`. The socket worker remembers the latest operation and result for retries. The engine waits for a confirmed stop at the door and the server's native door state before sending crossing movement. The result of an already dispatched action may arrive after route cancellation, and the confirmed door state still applies to the local view.

A-Life leases can request walk, run, sprint or sneak through the native movement flags. The server checks the requested gait, native endurance for faster gaits, elapsed movement credit and native collision on the same floor. It sends the accepted gait and stance to ordinary clients and includes gait in observation version 2. The headless Lua policy uses a short sprint for a close threat when endurance allows, a run for more distant threats and a walk when winded. Upstream caution can select sneak for patrol.

Observation version 3 also carries the server username for visible same-floor player contacts. The companion engine's optional local stdin accepts hold, patrol, follow and profile selections. Follow uses the named contact from the current observation and holds when the contact is unavailable. The engine keeps the desired settings in its local cache. The server continues to validate movement and door actions under the authenticated lease.

Observation version 4 adds server-native facing in radians for the actor and each visible contact, plus the server-confirmed zombie target flag. A-Life can rotate a stationary player using the existing zero-speed movement validator and then reads back the accepted orientation. The headless zombie simulation is restricted to roaming grants. A validated approach step that crosses the 2.5-tile boundary retires the grant; an already server-targeted and visible zombie within 4.5 tiles is released to native encounter authority. The native NPC victim path remains responsible for the bite or scratch. A replica at the contact boundary pauses until the authority exchange settles.


## Bot accounts and player saves (v10)

Set `-Dapocbr.npcCompanion.accounts=key-one=fixturebot,key-two=anotherbot` using the IDs of provisioned companion keys. Each username must exist in the server world's ordinary account registry with the LoginOnServer capability and no account second factor. Use dedicated bot accounts. The configured usernames are reserved case-insensitively for companion login while the agent uses this mapping. The API key authenticates the host and the binding grants access to the corresponding username. When the mapping is present, unbound keys may connect for host or content operations but cannot admit an actor. An empty mapping retains transient fixture admission. PostgreSQL player authority, the dictionary and mutation engine must be ready for persistent admission.

The server reads the ordinary username identity and slot zero, reconstructs existing players through the relational loader, and binds live mutation observation to the same cursor used by native players. First login and dead characters use the standard creation receipt. Disconnect, timeout and native shutdown schedule a final sample and journal handoff. The player journal's pending-write gate prevents reconnect from loading a stale snapshot. The companion uses a disposable online presentation ID and has its own transport, independent of the durable username and character UUID.

Mods may opt into the bounded Lua command exchange documented in the wire specification. The isolated `verifiesModCyclesAndRestoresPlayerAccount` companion fixture uses the idle world stream, a local test mod, and an optional `NPC_IT_ISOLATED_POSTGRES_URL` pointing to a dedicated loopback `companion_fixture` database. For persistence coverage provision the existing backend schemas and a fixture server entry with ID 8001. The fixture checks correlated Lua results, an independent server-clock event, server-side item and thirst mutations, and restoration after a dedicated server restart.
