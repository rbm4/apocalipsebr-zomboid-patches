# Steam peer messaging

The experimental `steam-peer-probe` module uses Steamworks `ISteamNetworkingMessages` through Java's Foreign Function & Memory API. It uses the Steam runtime already loaded by Project Zomboid. The feature is enabled by default. Set `-Dapocbr.steamPeer.enabled=false` to disable it.

## Nearby players

With the ApocalipseBR Peer-to-Peer Protocol mod active, client Lua reports loaded players every five seconds. Server Lua matches reciprocal reports and issues a grant through the game connection. The Java agent derives the Steam IDs from the connected players and opens the native Steam channel. A matching reply confirms readiness, and periodic probes check that the route is still usable. The prototype supports one active nearby peer per client.

The client mod exposes the route through `ApocBRSteamPeer.getRoute()`. The route can be `unavailable`, `connecting`, or `ready`. The Lua mod can submit small payloads on a dedicated Steam channel after the probe confirms the route. The payload worker keeps only the latest pending message per command and sends at up to 10 batches per second. Received payloads are checked against the authorized Steam identity and sequence, then dispatched to Lua on the game thread. Vanilla multiplayer packets continue through the game server.

## Dedicated server probe

With server Lua and the mod enabled, run `servercommand steampeer <online username>` in the dedicated console or over RCON. The invitation travels over the game connection, then the client and dedicated server exchange the probe on a separate Steam channel. A client log containing `Lua confirmed Steam round trip with dedicated server` confirms that a Steam reply reached Lua. This check needs one player and does not test pairing between two players.

Run `servercommand steampeerstream <online username>` to test Lua payload delivery. The server sends its current Steam ID and a per-run token through the game connection. The client confirms the invitation over Steam, the server arms the stream over Steam, and the client Lua can then send position snapshots through the payload worker. The server logs the decoded messages for ten seconds after the first payload. Both endpoints need the agent version that supports stream invitations. If `-Dapocbr.steamPeer.streamServerId=<SteamID64>` is set on the client, the invitation must match that ID.

## References

- [Steamworks ISteamNetworkingMessages](https://partner.steamgames.com/doc/api/ISteamNetworkingMessages)
- [Dedicated console and RCON command bridge](server-lua.md)
