# NPC companion listener

The patched dedicated server accepts concurrent sessions from the NPC service. The service's managed TLS ingress exposes the public endpoint. The agent listens on IPv4 loopback behind that ingress and verifies externally provisioned API keys. Each key ID grants one active session and advertises one future bot allowance. Protocol v2 reports content as unavailable. See the [wire specification](../../../apocalipsebr-npc-engine/.docs/npc-companion-protocol-v2.md).

## Entering API keys

Set `APOCBR_NPC_COMPANION_API_KEYS` in the dedicated server's service environment. Use the issued key as-is for one engine, or a comma-separated list for multiple engines. Set the matching single key in each NPC engine's `NPC_COMPANION_API_KEY` service variable. Each key has the format `id.secret`. The issuer generates each secret from 32 random bytes and supplies it as unpadded Base64url. IDs are 1–64 letters, digits, hyphens or underscores. The server supports up to 32 distinct IDs and requires a distinct secret for each ID.

Adding the environment variable enables the listener. To rotate or revoke keys, update the list in the service environment and restart the dedicated server. A replacement key can keep the same ID. The agent stores key verifiers and logs public session and key IDs.

| Optional JVM argument | Meaning |
| --- | --- |
| `-Dapocbr.npcCompanion.port=16272` | Private loopback backend port. The fixture uses zero for an OS-selected port. |
| `-Dapocbr.npcCompanion.enabled=false` | Disable the backend even when keys are provisioned. |

Use the same original game JAR to package both the agent and the engine. Update both together for protocol v2.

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

The fixture exercises concurrent authenticated engines, duplicate and incorrect keys, server hostname validation, rotation across restart, native RakNet admission in the non-Steam lane, and shutdown cleanup. Production ingress provisioning and Linux deployment use the site's own infrastructure.

Both fixture modes passed on Windows 11 amd64 and Java 25.0.1 with original Project Zomboid 42.23.0 (Steam build 27379912, archive SHA-256 `88987df1947615122ef2e565f16ea61ad8c090e32107efed7511416ca45e436f`). Each mode verified two simultaneous engines through TLS and cleanup of both on native shutdown. The non-Steam fixture also verified key rotation and continued access by the second key.
