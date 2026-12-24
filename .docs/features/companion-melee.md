# Companion melee dispatch

Protocol 13 adds `ACTOR_MELEE` (36) and `ACTOR_MELEE_RESULT` (37). The
request contains only operation, actor, equipped item and zombie identities.
The response uses the same frame sequence and a single byte: 1 for a
committed attack, 0 for rejected. Update both peers together.
Observation version 7 adds an optional pair of server-confirmed actor
instance and equipped weapon IDs for a live body holding a valid melee
weapon. This is independent of needs and self-care settings.

The headless Lua decision runtime selects a visible, same-floor
`SERVER_ZOMBIE` within one tile. Java queues only a Lua-selected identity,
dispatches on the native owner thread, and permits one operation in flight
with a one-second local cooldown. It does not start a strike during
self-care, a door action, or unconfirmed movement. Threat retreat remains
the fallback when melee is not available. Neither side predicts damage;
the server's native attack resolver owns all combat effects.

Only a bootstrapped A-Life session can queue a strike. The owner thread
checks the active lease, exact actor and zombie instances, equipped
unbroken melee weapon, floor, melee range and obstruction. Damage and
presentation use the same native resolver as existing NPC combat. No
equipment is granted. Use increasing operation IDs per lease. An identical
retry of the latest operation returns its cached result; older IDs and
changed payloads are rejected. Strike attempts are at least one second apart.

Non-native-authority zombie targets remain gated. Ownership reconciliation
is not verified for native client owners, companion
grants (including stale grants awaiting cleanup), server zombie controllers,
handoffs or corpse drag. Those cases reject without revoking ownership or
attacking. No live server was used for verification; native hit presentation,
damage persistence and cross-authority interactions still need live acceptance.
