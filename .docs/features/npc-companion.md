# NPC companion listener

The patched dedicated server accepts concurrent sessions from the NPC service. The service's managed TLS ingress exposes the public endpoint. The agent listens on IPv4 loopback behind that ingress and verifies externally provisioned API keys. Each key ID grants one active session and one temporary native character when the NPC actor module is enabled. See the [wire specification](../../../apocalipsebr-npc-engine/.docs/npc-companion-protocol-v4.md).

## Entering API keys

Set `APOCBR_NPC_COMPANION_API_KEYS` in the dedicated server's service environment. Use the issued key as-is for one engine, or a comma-separated list for multiple engines. Set the matching single key in each NPC engine's `NPC_COMPANION_API_KEY` service variable. Each key has the format `id.secret`. The issuer generates each secret from 32 random bytes and supplies it as unpadded Base64url. IDs are 1–64 letters, digits, hyphens or underscores. The server supports up to 32 distinct IDs and requires a distinct secret for each ID.

Adding the environment variable enables the listener. To rotate or revoke keys, update the list in the service environment and restart the dedicated server. A replacement key can keep the same ID. The agent stores key verifiers and logs public session and key IDs.

| Optional JVM argument | Meaning |
| --- | --- |
| `-Dapocbr.npcCompanion.port=16272` | Private loopback backend port. The fixture uses zero for an OS-selected port. |
| `-Dapocbr.npcCompanion.enabled=false` | Disable the backend even when keys are provisioned. |
| `-Dapocbr.npcCompanion.spawn=11417,6877,0` | Optional server-owned spawn tile. The server searches for a nearby free tile in loaded map data. With the default unset, it searches near the first fully connected ordinary player. |

Use the same original game JAR to package both the agent and the engine. Update both together for protocol v4. Actor admission uses the existing `apocbr.npc.enabled` and `apocbr.npc.actors.enabled` features, which default to enabled. Run the NPC engine with its default `engine` command to synchronize, validate content and request the actor. `connect` checks host authentication alone and `validate-content` completes the content handshake without an actor.

The visible name is `NPC-<key ID>`. The server chooses a loaded, free tile and uses an ID from the native NPC pool shared with other agent actors. The body is temporary and stays stationary during the lease. Stopping the engine releases the body, and a reconnect creates a fresh presentation ID. The native ID pool does not recycle during a server process lifetime. An observer on the same Steam server should enter the world before starting the engine when no fixed spawn is configured.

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

## Isolated verification

Package the agent with `mvn package` against the selected original archive. From the NPC engine repository run:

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
