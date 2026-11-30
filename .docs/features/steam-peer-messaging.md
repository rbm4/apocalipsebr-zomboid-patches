# Steam peer messaging

The experimental `steam-peer-probe` module uses Steamworks `ISteamNetworkingMessages` through Java's Foreign Function & Memory API. It uses the Steam runtime already loaded by Project Zomboid. The feature is enabled by default. Set `-Dapocbr.steamPeer.enabled=false` to disable it.

## Nearby players

With the ApocalipseBR Peer-to-Peer Protocol mod active, client Lua reports loaded players every five seconds. Server Lua matches reciprocal reports and issues a grant through the game connection. The Java agent derives the Steam IDs from the connected players and opens the native Steam channel. A matching reply confirms readiness, and periodic probes check that the route is still usable. The prototype supports one active nearby peer per client.

The client mod exposes the route through `ApocBRSteamPeer.getRoute()`. The route can be `unavailable`, `connecting`, or `ready`. The Lua mod can submit small payloads on a dedicated Steam channel after the probe confirms the route. The payload worker keeps only the latest pending message per command and sends at up to 10 batches per second. Received payloads are checked against the authorized Steam identity and sequence, then dispatched to Lua on the game thread. Vanilla multiplayer packets continue through the game server.

## Java peer listeners

Client mods can register a public listener object using `cloud.apocalipse.pz.api.peer.PeerEvents.subscribe(listener)`. Mark public instance methods taking one `PeerMessage` and returning `void` with `@OnPeerMessage(command = "your.command", thread = DeliveryThread.WORKER)`. Subscribe once in the Java mod entry point. Close the returned subscription to remove its handlers. The agent JAR supplies the API at runtime.

Nearby peer deliveries reach the Java listener after native sender, frame and sequence validation. A separate daemon worker invokes listeners serially. Its bounded queue drops the oldest waiting delivery under pressure. Deliveries are checked again for route and age before a handler runs. Keep worker callbacks limited to plain data and thread-safe APIs. The Lua message event continues to run on the game thread. The dedicated-server stream diagnostic stays on its existing path.

### Local player updates

Register a public instance method with `@OnLocalPlayerUpdate` and the signature `void onLocalPlayerUpdate(LocalPlayerUpdate update)` through `PeerEvents.subscribe`. The agent captures the sample on the client game thread after `GameClient.sendPlayer2(IsoPlayer)` returns. It samples the single local player at most once every 100 ms while a nearby multiplayer route is ready or the dedicated-server diagnostic stream is armed. The callback runs on `ApocBR-PeerEvents`, the same worker used for incoming peer messages. Only the latest waiting local sample is retained.

`LocalPlayerUpdate` contains the player's online ID, a process-local monotonic timestamp, and a copy of the bytes written by vanilla `Prediction.write`. The byte array is empty when the on-foot prediction is ineligible. Sampling can happen between vanilla packets. Use `update.sendPrediction(command)` to send the vanilla bytes on the sampled route. Text-only routes use ASCII hex for compatibility. Use `update.sendLatest(command, payload)` for other text bodies on the same route. Both respect the snapshot's freshness deadline.

The player sync mod calls `update.sendPlayerPosition()`. A server grant enables `player.positionV2` when both nearby clients report support. Older grants and the dedicated diagnostic stream use `player.positionV1`. V2 repeats a full vanilla prediction followed by one locomotion byte. The low four bits represent deferred movement, running, sprinting, and sneaking in that order. The value 16 identifies a sample outside ordinary locomotion. An idle snapshot carries zero when all four flags are clear. Binary and ASCII hex routes carry the same fields.

### Compact command IDs

Mods pass the same command string to `PeerEvents.sendLatest(command, payload)` in Java or `ApocBRSteamPeer.sendLatest` in Lua. When both clients advertise support, the server includes a pairing token in its grant. On the first send of a command on that route, the worker buffers the latest payload and the game thread requests an ID through the regular game connection. The server assigns IDs `1–255` for its session, sends the mapping to the receiving peer, and confirms the sender only after the receiver acknowledges it. The worker then uses the one-byte command ID. Receivers resolve it back to the original string for Java and Lua subscribers.

For paced binary streams, `PeerEvents.sendLatestBytes(command, intervalMillis, producer)` registers a producer and returns its subscription. The existing byte-array overload keeps the 100 ms latest-value behavior. Once a nearby binary route confirms the command ID, the payload worker runs the producer on its 20 ms pump according to the command's interval. The callback receives the pairing ID, monotonic time, byte limit per body, and remaining message budget. It can return multiple fresh bodies within that budget. Missed intervals are skipped. Receivers using `@OnPeerMessage(allowReordering = true)` get distinct binary messages within a 64-sequence replay window and should track freshness per item when batches contain different objects.

`pending_command_id` means the latest payload was buffered while the mapping is pending. A newer payload for the same command replaces it. The usual 500 ms freshness limit applies. After resolution, sends return `queued`. `command_id_unavailable` indicates that the server's dictionary has no available ID for that name. A pairing change clears client route readiness and requires confirmation for the new peer. The server reuses IDs on the same session. The compact frame includes the pairing token so an old route's packet can't be decoded against a new mapping. Older peers and the dedicated player position diagnostic use the existing named frame.

### Binary and hex payloads

`PeerEvents.sendLatestBytes(command, bytes)` queues a copy of a raw binary body of up to 384 bytes. Binary frames use the existing compact command ID and a binary-specific frame marker. The server grants binary support only when both clients advertise it. The API returns `binary_body_unsupported` on a text-only route. Java listeners read `PeerMessage.binaryBody()` for binary deliveries and `PeerMessage.payload()` for text. The Lua message event receives text deliveries.

Java mods can use `cloud.apocalipse.pz.api.peer.HexCodec` to encode integer fields in the same ASCII format as the BPLib Lua codec. Compile the schema once and reuse the codec on send and receive:

```java
var codec = HexCodec.compile(new HexCodec.Field("position", 6), new HexCodec.Field("velocity", 2, true));
String payload = codec.pack(Map.of("position", 1200, "velocity", -3)); // 0004B0FD
Map<String, Integer> values = codec.unpack(payload);
```

Each field is one to six hex digits. Signed fields use two's complement. The schema determines field order and exact encoded size. Text frames continue to carry UTF-8 bodies with either a full command name or a compact command ID.

For fields already serialized by vanilla, `HexCodec.packBytes` and `HexCodec.unpackBytes` convert between those bytes and ASCII hex. Each original byte uses two hex digits. This preserves vanilla's byte layout for prediction bodies.

### Remote player predictions

The Java mod calls `PeerEvents.applyRemotePrediction(message, prediction)` from the worker callback for a validated `player.positionV1` delivery. The agent copies the motion fields and publishes them atomically for the authorized route. This callback makes no world-object writes and schedules no game-thread work. The regular `IsoPlayer.updateRemotePlayer` method can use the snapshot for its temporary movement target after processing vanilla network actions. Moving predictions extrapolate for up to 100 ms. The published sample expires with the delivery freshness limit or when the route changes. The target stays on the player's loaded square, within 0.75 tiles of both the current position and the vanilla movement target. Vanilla retains ownership of network state, collision, vehicles, and floor transitions.

The agent decodes V2 on the payload worker and publishes the prediction and locomotion flags together. After the game accepts the same-square target, the original animation callbacks can read those flags in ordinary idle, walk, run, and sprint states. A remaining positional correction can still keep the walk animation active. Vanilla owns the underlying movement flags and action transitions. Pathfinding, falling, climbing, vehicles, and other actions use vanilla animation values. Original-JAR fixtures exercise the sender hook, animation callbacks, a dropped stop sample, and route cleanup. Gait appearance and fall recovery still need live-client observation.

## Dedicated server probe

With server Lua and the mod enabled, run `servercommand steampeer <online username>` in the dedicated console or over RCON. The invitation travels over the game connection, then the client and dedicated server exchange the probe on a separate Steam channel. A client log containing `Lua confirmed Steam round trip with dedicated server` confirms that a Steam reply reached Lua. This check needs one player and does not test pairing between two players.

Run `servercommand steampeerstream <online username>` to test player and zombie delivery. The server sends its Steam ID, per-run token, and zombie batch capability through the game connection. The client confirms the invitation and waits for Steam to arm the stream. The peer mod then sends player snapshots in named text frames and locally owned zombie snapshots in binary `zombie.syncV1` batches tagged with the run token. Zombie pacing is the same as on a nearby route. This diagnostic temporarily uses the selected client's payload route. The nearby route can resume after the diagnostic ends.

Start the command while the client owns some live zombies. The dedicated server logs the first valid zombie batch and prints totals for batches, records, unique zombies, bytes, and invalid batches at the end of the roughly ten-second run. The Steam payload worker validates and counts the binary batches directly. Use matching client and server agents and load the Java peer mod on the client. Older servers can still run the player-only diagnostic. If `-Dapocbr.steamPeer.streamServerId=<SteamID64>` is set on the client, the invitation must match that ID.

## References

- [Steamworks ISteamNetworkingMessages](https://partner.steamgames.com/doc/api/ISteamNetworkingMessages)
- [Dedicated console and RCON command bridge](server-lua.md)
