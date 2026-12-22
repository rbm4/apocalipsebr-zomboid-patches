# NPC actors, gameplay adapters and persistence

Date: 2026-11-21. Status: **implementation in progress; the complete NPC port and runtime acceptance remain open**. The initial planner slice now connects the relocated factory/actor graph, native gameplay hooks and a durable NPC store path. Compilation and transformation do not establish full gameplay or database acceptance.

## Shared brain module

`npc-brain` is a separate Java 25 Maven library containing the game-independent behavior contracts, scheduler, actions, observation values, profile registry, policy modules and bounded planners. Both this agent and the standalone NPC engine consume `cloud.apocalipse.pz:apocbr-npc-brain:0.1.0-SNAPSHOT` from the matching checkout. Existing class names and packages remain stable. The `npc-locomotion` library shares the native animation-stride driver against the original game archive. The `npc-shared` reactor installs both libraries with `mvn -f npc-shared/pom.xml install` before packaging either consumer.

The server's registered native hooks, actors, persistence, perception and authority adapters stay in the agent. The standalone engine binds the `companion-roam` profile to its streamed same-floor collision grid and acknowledged movement transport. Other shared policies require corresponding perception and execution ports before they can be enabled. The `door-probe` profile remains available for the native action fixture. The brain runs on the session owner and cancels the owned movement action during shutdown.

Validation on 2026-12-21 used game 42.23.0 and Java 25. The shared module compiled 110 unchanged source files with no dependencies beyond `java.base`. Agent regression tests verified the native hooks and the 7.5-second zombie exchange timeout, including a subsequent heartbeat and clean close on the same listener connection. The standalone non-Steam game fixture `CompanionServerIT#sharedBrainRunsAutonomousRoaming` verified profile selection, server-confirmed movement, successful route completion and shutdown. The Steam/modpack soak remains separate runtime acceptance.

## Source and runtime ownership

The [dependency map](../reports/2026-11-21-npc-dependency-map.md) remains the compatibility checklist. Its 191 custom seed sources were relocated from `42.22.2/src` into `cloud.apocalipse.pz.agent.features.npc`, preserving human subpackages and placing related code under `zombies`, `pathfind` and `persistence`. Existing planner changes were retained. No native replacement class was copied into production packages; legacy trees were not edited.

Original target: `Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar`, SHA-256 `3c4a7c5f149d784758c6fb5f8fa85f3a21d572e38bc081400e89035f8120d287` (42.22.2).

`NpcModule` participates in `AgentModules.all()` and preflights enabled targets without defining game classes. `NpcRuntime` connects the simulation callback to `NpcEngine` and `NpcActorRuntime`. The factory receives the session's existing planner, avoiding a second worker. Native actions, world capture, inventory, Lua and checkpoint capture stay on the registered server owner. The worker receives only detached planning jobs.

`ServerHumanFactory` orchestrates registration, profile validation, activation, mutation admission, actor updates, visibility, deactivation, mortality/respawn and checkpoint capture. `ServerHuman` constructs the original `IsoPlayer` at zero coordinates, detaches constructor additions from cell/world membership, configures its identity and composes the migrated adapters. It does not create a connection/account or insert actors in native player ownership maps. Failed adapter initialization releases acquired body capabilities.

Presentation IDs remain 768–1023, with 64 active actors and a 256-ID process budget. Failed IDs are not recycled, including across factory/world session replacement. Logical identity, retirement and activation counts remain separate from wire identity.

Readiness requires server mode, transport, current cell and the installed membership adapter. A cell change creates a fresh factory/planner generation. Cleanup stops admissions/planning, closes activities, captures checkpoints, releases group/zombie/corpse state, removes presentations and stops store/journal workers. It attempts other actors after an individual cleanup failure. Off-owner/JVM fallback stops detached services without native body access or a fabricated final checkpoint.

## Connected original-game boundaries

All installation contracts are declared in `hookChecks()` for automatic discovery by the opt-in integration suite. No gameplay classes are forced into startup.

| Original boundary | Agent behavior |
| --- | --- |
| `GameServer.main(String[])`, after `LoginQueue.update()` | Production runtime callback in the active simulation branch, before later backup/social/world-map work; packet-only iterations do not supply this callback. |
| `ServerMap.QueuedQuit()` entry, main return/throw and before `System.exit(int)` in main and `ServerMap.preupdate()` | Console quit checkpoints and removes native actors on the simulation thread before JVM shutdown starts. The native quit hook stops NPC workers before vanilla teardown. Shared-pool shutdown also invokes the NPC callback. External JVM shutdown can reach the quit hook off-owner, where actor checkpoint and removal still require the simulation thread. |
| `IsoWorld.KillCell()` / `IsoCell.Dispose()` entry | Stop the native session before world disposal; later readiness can create another generation. |
| `GameServer.getFreeSlot()` | Preserve slot ordering while excluding connection slots 192–255, including not-yet-issued NPC IDs. |
| `PlayerDataRequestPacket.processServer(...)` | Consume known NPC requests and announce only to relevant connected recipients; otherwise continue ordinary lookup. |
| `IsoCell.objectList` initialization | Wrap the original set before the constructor publishes the cell/starts workers. Direct, bulk and iterator mutations track membership tokens, including remove/re-add. The existing field/type remains unchanged. |
| `LuaManager.Exposer.exposeAll()` | Register `contains`, `add` and `remove` for the wrapped cell set in each server Lua environment. The binding follows NPC actor activation, including when `apocbr.lua.enabled=false`. |
| `ServerMap.ServerCell.Unload()` | Retire issued furniture tokens for the cell on the server owner before native detachment. Restore the retirement scope on return or exception. |
| `IsoObject.setSquare/reset/addToWorld/removeFromWorld/removeFromSquare` | Invalidate an issued binding for an individual object change. Base `removeFromWorld` skips the binding lookup for objects in the retiring cell. Furniture scanning uses its supported untracked-list fallback. |
| `PMMover.set(PathFindRequest)` | Handle only agent-owned walk-only movers, copy level/bound restrictions, disable crawl/thump/fence capabilities; retain ordinary requests and the other overload. |
| Declaring `PlayerRequestPacket.parse(...)` | Resolve only destinations for six exact trading families after native sender parsing, covering inherited request/accept/reject parses. |
| Six trading `processServer(...)` methods | Consume handled/rejected NPC sessions through migrated authorization/activity/durable-sale logic; retain ordinary player-to-player behavior. |
| `PlayerHitPlayerPacket.parse/set/processTarget/process` | Reset agent-owned packet state; check raw player target type; fingerprint original bytes; resolve only the victim; sanitize NPC target/fall effects. |
| `PlayerHitPacket.processServer` / relay call | Filter invalid/duplicate NPC claims before common attack calculations, rebuild closest-target state and remove rejected relays, after native parse/consistency/anti-cheat. |
| Declaring default `HitCharacter.processServer(...)` | Guard intake and import actual before/after native health loss once; ordinary packets retain the native default body. No nonexistent child override is assumed. |
| `Hit.roll/process`, `BodyPart.ReduceHealth` | Retain rolled body-part/force data and pre-clamp NPC health scaling; bypass only delayed-disconnect handling. The separate PvP logging check remains native. Authored committed-hit subclasses retain no-reroll behavior. |
| `NetworkZombieManager.updateAuth/moveZombie` | Acquire/retain NPC/corpse control using native ownership-list bookkeeping and reject conflicting reassignment. |
| Packer `updateAuth/applyZombie/getZombieData`, `ZombiePacket.set`, character `hitConsequences` | Preserve frame ordering, accepted-owner receive handling and native packet preparation; append eligible controlled relays and NPC/corpse overlays. Frame relay selection is shared across viewers. |
| `MovingObjectUpdateScheduler.startFrame()`, `IsoGameCharacter` and `IsoZombie` simulation guards | Schedule only the live NPC encounter's controlled zombie in the vanilla full-update bucket. Give it local pathfinding, a private animation variable source and full animation cadence on the simulation thread. |
| `IsoZombie.setTarget/isTargetVisible`, `LungeState.execute`, `AttackState.enter/triggerPlayerReaction` | Limit targeting to the current encounter NPC, account for its detached line of sight, preserve facing at coincident positions and route the native attack animation's contact event through the NPC damage port once per attack. |
| `IsoZombie.updateVisionRadius()` | The server-side square-light lookup uses the native ambient calculation for any invalid local player lighting slot. Valid slots and client vision retain the original lookup. Weather, vision modifiers, and spotting remain native. |

`NpcChat` constructs native say/shout messages with original channel/member/range eligibility, without fake accounts or arbitrary broadcasts. Factory ticks reinstall trusted `ApocBRHumanAPI` version 5 and the seating facade when the Lua environment changes. Announcements use the existing agent Lua/events provider. These trusted server APIs do not authorize arbitrary client commands.

## NPC chest lamps

The [ApocBR NPC Lighting mod](../../mods/ApocBRNpcLighting) supplies a
battery-free item for both the dedicated server and its clients. Include the
`ApocBRNpcLighting` folder in the server's mod distribution and add its ID to
the server's `Mods` list. Restart with the updated agent. For a local test,
place the folder in `Zomboid/mods` on the server and client. Both sides need
the same item definition. The NPC engine and its actor runtime
must be enabled. If the mod item is unavailable, the server logs the first
failed mount in the NPC session and continues running the actors.

Each active NPC uses the stock black angle-head model on the right chest
attachment point, with the left point as a fallback if the right is occupied.
These are player-model attachments. The lamp keeps both hands free and
leaves worn equipment alone. Its directional beam is six tiles with strength
1.5, matching the vanilla angle-head's strength, and a cone dot threshold of
0.75. It turns on at 20:00 and off at 07:00 on the
server game clock. The item has no drainable battery. The server derives its
state at activation and checks it twice a second on the simulation thread.
This equipment capability runs independently of NPC behavior and planning.

The installed `GameServer.main(String[])` NPC tick drives the schedule.
`GameServer.sendPlayerConnected` publishes the attachment and active state to
new viewers. Established viewers receive the vanilla `SyncItemActivated`
packet at transitions. A returning or late viewer gets one follow-up of the
current state because the connection and activation packets use different
ordered channels. The client discovers the emitting attachment through
`IsoGameCharacter.getActiveLightItems` and aims it using the remote player's
look vector in `LightingJNI`. The lamp is derived state. Actor teardown
detaches it before corpse creation or world disposal and the ordinary
`PlayerTimeout` removes the remote presentation.

`NpcLightTest` uses the original JAR's item parser, attached-item and
activation-packet APIs to check after-dark activation, the dawn cutoff,
the announcement retry and teardown. On Windows with JDK 25, the 12 focused
NPC tests, shaded packaging and NPC linkage smoke passed against the original
42.23.0-RC1 archive. A connected-client run is still needed to verify the
chest model orientation, beam and visual overlap, late joins and despawn
cleanup in the rendered game.

## Indoor roaming routine

Indoor wandering chooses a random reachable tile on the current floor, using
the home building and any authored movement rectangle as the boundary. Loaded,
enclosed and roofed tiles inside the building can be selected even if they have
no room label. If the home has no building definition, local wandering uses
the home's enclosed and roofed game region. Open courtyards stay outside the
patrol scope.

The background walk module waits four real seconds after each indoor walk.
Other patterns use their configured pauseMs. For about one in three indoor
walks, the NPC tries an adjacent floor. It chooses a direction, looks for a
valid nearby stair flight, and pathfinds on its current floor to the bottom
or top landing. The stair mover handles the change in Z. After using the
stairs, the next walk favors a local destination on the new floor. A missing
stair flight falls back to local walking, and a blocked approach can try
another flight within the same scope.

Emergency retreat uses its own movement grid and can leave the building.
Corpse hauling uses its authored cleanup scope, which can include an outdoor
drop-off.

Profiles with `night-rest` follow the same 20:00–07:00 game clock. The module
announces the shift once when it can speak to a nearby player, then reserves
a free chair or a ground square on the actor's current floor. A shared
square reservation keeps nearby NPCs apart. Defense and other higher-priority
modules release the pose, and the indoor routine resumes in the morning.
Profiles using the local night routine wait for a settled room tile. This lets
an active walk continue through a stair flight or an area with no room
instead of repeatedly cancelling the walk to attempt a seat there.

Profiles with a positive `night-rest.homeRadiusTiles` return to their
configured spawn floor at 20:00. Nearby furniture discovery can include
rooms in the same building. Night rest filters seats to the spawn radius
and uses the native checked approach, reservation and get-up sequence.
The NPC waits and retries when no seat is usable. Defense can interrupt
the return or release a seat.

`assigned-task` profiles can set all three `corpseDropX`, `corpseDropY`
and `corpseDropZ` coordinates alongside a `corpse-cleanup` walking slot
and a configured night return. Three zero coordinates disable automatic
cleanup. At safe daytime observations, the module
uses the existing corpse executor to discover bodies within two tiles of
the NPC, haul them and return to patrol. Explicit orders take precedence
during the day. Nightfall pauses the task and releases the body and route.
Once pickup starts, the task keeps the drag through hauling and set-down,
including brief gaps in awareness. Higher-priority combat and survival can
interrupt it and release the body before acting.
The simulation thread owns all movement and native state. The manager's
V75 migration enables this routine for Ada and Jill using the existing
outdoor drop-off and a 10-tile night radius.
Focused tests cover discovery without an assigned order, release at nightfall,
daytime resumption, the route to the spawn floor and seat selection at the
radius boundary. NPC hook and shaded linkage checks passed against the
original 42.23.0-RC1 archive. Connected-client validation on the authored map
is still needed for the full day-to-night transition.

The manager's V76 profile enables a 10-tile night return for Carlos Oliveira.
With spawn-centered night rest configured, the regular `rest` module runs
only during the day and releases its seat at 20:00. Night rest attempts the
spawn tile before choosing furniture and can retry from a permitted nearby
tile if the spawn tile cannot be reached. Daytime behavior resumes at 07:00.

When dialogue releases the greeting module, its recovery action restores
the recorded stopping position, including its actual floor. The authoritative
network Z uses the same value. During checkpoint activation, the movement
adapter can also repair a saved position over open air when a loaded, clear
tile directly below is valid in the actor's walking scope. It runs on the
simulation thread before behavior selection and publishes the corrected
position through the existing movement transport. The dialogue regression
uses the original game actor and checks that the action leaves an NPC on
Z=0 when its spawn floor is Z=1.

On checkpoint restore, the server seating adapter can move an NPC off a
blocked furniture square. The live sprite must have native seating metadata
and be the square's sole solid object. The adapter selects the nearest of up
to four same-floor neighboring tile centers that pass the actor's movement
scope, native edge and standability checks, and body clearance. It waits for
streamed squares and retries once per second when the exit is blocked. The
correction is applied before behavior selection and the ordinary checkpoint
path records the resulting position. Recovery is scoped to the restored
position and ends after movement or when that square no longer qualifies.
`NpcAdaptersTest` checks the furniture classification with original game
square and object classes and a supplied seating catalog. The focused NPC
suite and shaded linkage smoke check passed against 42.23.0-RC1.
Live acceptance requires restoring a seated NPC at the affected furniture
and observing recovery and resumed walking with a connected client.

## Human NPC locomotion

Authored `MOVE_TO` accepts an optional `pace` of `walk`, `run` or
`sprint`. Existing commands and roaming default to walking. The server
resolves the permitted gait from health, endurance, stance and movement
settings. A leg wound or recovery can reduce a fast request to a walk.
Native damage imports the signed vanilla lower-body injury alongside health
loss so subsequent movement can select a limp. The NPC physiology store
continues to own injury persistence and treatment.

The installed NPC tick in `GameServer.main` drives flat travel through
`ServerHumanMovement`. While an actor is traveling, `NativeHumanStride`
advances the native player `AdvancedAnimator` and nonvisual
`AnimationPlayer` on the simulation thread. The resolved gait selects the
native `movement`, `run` or `sprint` animation state. The loaded nodes and
clips supply displacement, including the blend selected by `WalkInjury` and
`WalkSpeed`. The route mover spends only the step length, with the existing
scope, edge, occupancy, and collision checks. Prediction uses that step's
speed and the collision-checked stretch before the next turn. Stairs retain
the existing fractional-Z motor. Aiming, guarded movement, corpse dragging
and traverse actions retain their existing movement paths.

Set `-Dapocbr.npc.nativeHumanStride=false` to select the fixed-speed motor.
It also covers unavailable animation resources. A ready animator gets a
bounded transition window to produce displacement before the mover uses the
fixed-speed fallback, and motion returns to native stride once the tracks
produce usable displacement again. Stop, obstruction and traversal clear the
flat animation state. Actor teardown releases the animation player used by
the stride driver.

The server sends the stock `PlayerUpdateReliable` movement flags and native
`WalkInjury`/`WalkSpeed` variables from the same snapshot. Stock
`PlayerInjuries` supplies the cached movement scales. The ordered native
`State` packet carries the `PlayerMovementState` parameters `run` and
`sprint` on announcement and gait changes, including stop. One delayed
resend allows for a newly announced player joining the observer's cell.
Stock clients already read these packet layouts.

On December 10, 2026, the [isolated stride assertion](../validation/server-integration.md#human-npc-stride-and-player-packets)
and north/west stair assertion passed with the shaded agent, Windows JDK
25.0.1 and the installed original 42.23.0-RC4 JAR
(`c01e7275185421bf7f772853fc33024b111f6dac51ff8d5fa7e2dfc02943cb16`).
Run evidence is under `target/server-integration/run-5092165894644437198`.
The 42.23.0-RC1 archive and rendered playback on a connected client remain
to be validated.

## NPC stair movement

An authored `MOVE_TO` can request a loaded destination on another floor.
The NPC owner submits a bounded request through the configured vanilla pathfinder
using a per-actor mover. Vanilla owns its search worker and scratch state. The
callback consumes a pooled result on the server owner and extracts the first
standard north- or west-facing flight. ApocBR's ordinary mover handles the
approach and the walk from the landing to the destination. The engine requests
another route at a landing when more floors remain.

Ordinary walking and stair movement allow live NPCs managed by the same engine
to pass one another, including on a stair landing. Player and zombie bodies
still participate in travel occupancy checks. Guarded movement, window and
fence crossings, and seating retain their own occupancy rules and reservations.
The stair step validates live squares, profile scope, occupancy and the native
collision edge before committing X, Y, the native apparent height and current
square. A failed step reports which check failed and the destination tile it
tested. Its authoritative movement packet carries fractional Z. Flat
extrapolation pauses on the flight. Ordinary cancellation holds the last valid
position for a later move order. A failed step or a survival escape request
hands the flight back to the movement engine, which backs the NPC toward its
entry landing on the server simulation tick. It revalidates each tread and
collision edge on the way back. If the return is blocked, it waits at the last
valid position and checks again at a bounded cadence. The abandoned direction
has a five-second cooldown after landing and remains unavailable while the
recorded step is occupied. Checkpoints on the stairs retain the entry landing
for restoration.
After reaching a landing, a squad helper can engage a locally visible zombie
within immediate defense range on its own floor even when the shared threat
is on another floor. Mid-flight combat still requires a landing. Corpse cleanup
owns claim release and route retry, while the movement engine owns the backoff.
Both explicit move tasks and the indoor roaming routine use this capability.
Authored patrol circuits and combat keep their existing floor policies.

An assigned `CLEAR_CORPSES` task can use an upstairs source and a downstairs
dump tile, or the reverse. Approach, hauling and return requests use the
existing floor router with the assigned `corpse-cleanup` walking slot, falling
back to `background` when that slot is absent. Search still covers the configured
radius on the source floor, or on the NPC's current floor for mobile discovery.
Loaded landings and stair treads must pass the route's scope and collision checks.
Cleanup travel and pickup alignment can pass other registered NPCs. A valid
grapple-only corpse is nonblocking during ordinary NPC movement as well.
Cleanup pass-through covers approach, hauling, return, stairs and traversal landings. World geometry,
live zombies, player bodies, crossing reservations and exclusive corpse claims
still apply. Live validation should exercise two haulers passing in a corridor
and on a shared stair flight while both have independent claims.

For each grapple the server reads the loaded player animation nodes for the
selected head- or leg-end grip and the body's front or back pose.
Grip selection follows the vanilla client's `pickUpBody` transitions. A
bearing strictly between −90° and 90° selects the head end of a face-down
body and the leg end of a face-up body. Both boundary angles use the opposite
grip.
`CorpseDragAnimation` uses the pickup clip's playback scale and its
`SetSharedGrappleType` and target floor events to time the lift. The authored
grapple type includes the face-down variants. Pickup alignment uses the
node's signed offset, yaw and tween time, and stops at the last position that
passes route scope and collision checks. During hauling the server samples
the idle or walking node's body offset and yaw. The lay-down clip's
`GrapplerLetGo` event supplies the release time and result, and the body
settles on the task's drop tile. If the loaded nodes, clips or required
events are unavailable, the grab fails before the native corpse conversion
and uses the normal task retry policy.

Once conversion starts, the cleanup task follows the drag session by its
body token. Pickup alignment can cross a checked tile boundary before the
lift. The task refreshes the converted body's position and waits for the
session to report dragging before starting the haul route.

The server-owned drag session keeps the body on the NPC's checked stair square
at the same fractional height and waits for the NPC to finish the flight before
dropping at the destination. A failed route releases the body at the last
reached position and uses the existing retry policy. Flat hauling routes
exclude windows and fences during both route planning and live traversal
checks. Walking edges and doors the NPC can open remain eligible.

The simulation thread sends native drag-state transitions to relevant viewers.
The target ID resolves against the client's zombie map when the packet is
decoded, so a transition can arrive before the client has the target. After
entering the dragging phase, the session resends the current state twice, one
second after the transition and two seconds after the first resend. Resends
stop when putting the body down or releasing it. A viewer announcement still
includes the current state. Bounded retries limit animation resets on clients
that already attached the body. Verify late target arrival with a real client.

Flat hauling legs, including the last leg from a stair landing, advance the
existing weighted route search on the server thread. Each NPC brain update
can advance a pending haul by up to 64 queued candidates, using one of the
same four admissions shared with ordinary route captures. The NPC holds the
corpse while searching. The search keeps its explored paths and remaining
candidates until it succeeds, fails, is interrupted, or times out after five
seconds. It is bounded to 2,048 discovered tiles and queue visits, with up to
255 moves per leg. The mover still checks live squares and collision as the
NPC walks. Each new haul uses current terrain and the configured cleanup scope.

DEBUG leg rejections report the start, goal, floor, and reason. `blocked`
means the allowed grid could not supply a route within the explored area.
`search_limit` means a search bound was reached. `capture_limit` can still
occur on ordinary flat legs that use the detached 256-tile snapshot. Planning
timeouts, movement start rejections, and native stair discovery have separate
diagnostics.

The cleanup regression tests cover cross-floor delivery, return, landing
completion and unreachable routes through the production task executor.
Animation tests cover distinct face-up and face-down grapple types, clip event
timing, signed offsets, pickup tweening and missing metadata. The drag debug
line includes the original corpse object ID, replacement zombie ID and
current grapple type for tracing client synchronization. NPC
hook transformation and shaded linkage were checked against the original
42.23.0-RC1 JAR. A dedicated-server run with a compatible client is still needed
to verify live drag animation and body placement on stairs.

## Combat rating and independent squads

The NPC runtime resolves the published profile's `combat_rating` (0–100) and
`melee_enabled` values when composing the actor. Rating 0 preserves the
previous accuracy and timing. The first 30 points cover half of the gap to
each capability's maximum, and ratings 31–100 cover the other half.
Disabling melee excludes the crowbar from weapon selection while keeping
the fixed, finite pistol loadout and the existing reload behavior.

The shared server hit commitment blends the weapon's baseline chance
toward 100% after regular target and attack-line validation. At rating 100,
the pistol has a 320 ms windup and 280 ms recovery, compared to the
previous 480–720 ms windup and 560–840 ms recovery. Timing excludes approach,
initial equip, reload, and simulation-tick quantization. The rating also
reduces equip delay, movement unlock, spacing reaction, approach replan,
and survival retry and stall timings. Perception retains its scan and ray
budgets and adds up to eight visual tiles with a ceiling of 32.
A retreat keeps the route to its chosen fallback through target loss and
keeps recent threat positions for a bounded retry. Firing still needs a
current visual target. Arrival or route failure returns control to survival
for recovery or replanning.

The manager's V77 migration adds the combat fields and server-scoped
`npc_engine.combat_squad_member` rows. Apply the migration before deploying
the agent that reads the new schema. The migration grants the engine role
`pz_server_01` access to the membership table under the existing
`apocalipsebr` migration ownership and creator defaults. Combat-enabled members of existing
patrols are copied into combat rosters. The `apoc-dev` trio shares
`rpd-survivors` without a group patrol route. Jill has rating 40, Carlos 20,
and Ada 90. Their new revisions add survival and preserve the existing
walking, work, dialogue and rest configuration.

Responders run toward the squad report, then continue closing at run pace
until they can attack. A fresh report preempts night rest and waits for the
seating service to finish standing before starting a route. If the report is
on a different floor, helpers can use a validated stair route inside the
bounded assist area. The responder must be off the stairs, on the threat
floor, and acquire the target on its own before attacking. Patrol
membership continues to control shared patrol routes and group recovery.
Focused Windows/JDK 25 validation passed 30 agent tests, including the
existing NPC transformations against the original 42.23.0-RC1 JAR, and
built the shaded artifact. Manager validation passed 25 tests, including
the V77 upgrade and engine-role queries on PostgreSQL 17. The full agent
suite encountered signed-game-class and test-double conflicts in
`PostgresHookTest` and `TelemetryWorldSnapshotTest`. The telemetry conflict
also reproduced on the unchanged checkout. Live validation still needs a
reported zombie around a corner, the run-to-combat handoff, and withdrawal
through a temporary loss of sight.

## Zombie combat outside patrol territory

The zombie engagement module can engage a fresh, visible zombie while the NPC
is outside its patrol area, including during outdoor corpse hauling. Combat
can preempt cleanup according to the profile's module priorities. Ordinary
zombie combat can approach or reposition on traversable tiles beyond the
patrol boundary. Live perception still revalidates target identity, floor,
range and visibility, and the weapon checks reach and the attack line before
a hit. Survival retains priority where configured. When the target is lost,
the engagement module uses its existing watch and cancellation behavior.

The planner regression covers a visible zombie outside patrol territory, a
closer player contact, and loss of zombie visibility. The focused tests and
shaded linkage check passed against the original 42.23.0-RC1 archive. Live
validation still needs a corpse-hauling encounter with a visible zombie.

NPC fatal hits retain the target zombie's online ID through native corpse
conversion. When that conversion broadcasts a death synchronously, the
server sends the native `PlayerHit` first and then releases the matching
`ZombieDeath` through the stock sender. There are no client packet changes.

At NPC DEBUG level, `npc combat authority` lines correlate a zombie's
client-reported NPC target with the server's strike result and actual NPC
death. They include the NPC's presentation ID and the zombie ID. The
vanilla server zombie target lookup keeps its connected-player lookup first
and checks the active NPC registry for a detached player with the same
online ID. A vanilla client does not report its local death presentation.

The server uses attack presentation fields while building and applying each
NPC hit packet and clears them when the commit exits, including an exception.
Detached NPCs do not execute the vanilla swipe-state exit that normally clears
`AttackType`. A stale value blocks frontal bites in the original
`AttackState.animEvent` before the NPC contact advice can run. A standing hit deflects only frontal bites from the
zombie incarnation that was hit, during the rating-scaled 150–350 ms
follow-through. Other zombies, misses, floor attacks, and bites outside the
window use ordinary damage handling. A dead NPC's logical or native state
rejects outgoing commits.

The legacy zombie driver can present windups to clients without entering a
server Java attack state. When a legacy strike resolves, the server adds
reachable, unexpired windups missing from vanilla's crowd count. The count
honors vanilla drag-down settings, crawler eligibility, strength thresholds,
and distance. The existing authoritative death path handles the result.

The native attack collision event commits NPC bite damage on the server.
After a damaging bite or drag-down, the server sends the stock
`ZombieHitPlayer` packet to the NPC's relevant viewers. The client uses the
packet for its hit reaction and does not apply server body damage. A
nonfatal server bite reaction expires after 750 ms because a detached body
does not run the player animation state that normally clears it. This lets
an interrupted seat exit retry its normal geometry and occupancy checks.
Drag-down and a newer, different reaction retain their own state.

Combat spacing samples a 200–500 ms response delay. A nearby secondary
threat can schedule a retreat without waiting on the ordinary spacing timer.
If that threat clears before the response, the pending retreat is canceled.
The route still uses normal collision checks and the existing retreat duration.

## Native zombie simulation

`apocbr.npc.zombieControl.nativeSimulation` defaults to `true` and requires
`apocbr.npc.zombieControl`. Set it to `false` to use legacy steering and
strike timing. Control belongs to the existing encounter session on the
simulation thread. Admission requires a valid live zombie and an eligible
NPC. Vanilla ownership bookkeeping clears the client connection before the
session can use native simulation. When vanilla accepts and copies an update
from the current owner, the server can take over in that same handler if the
resolved target is the same live NPC on the same floor. This path has no tile
radius, line-of-sight, or roaming cooldown requirement. Native reactions,
traversal, and session capacity still constrain takeover. A distant encounter
uses pathfinding and retains the stall timeout. It returns to the ordinary
local perception budget once within 24 tiles. Damage still requires a current,
validated contact. DEBUG logs label the admission `owner_reported_npc` and use
the same zombie ID for `revocation_submitted` to the previous owner.

The session installs the native character and zombie animation callbacks in
its private variable source and handles the native animation's set and clear
variable events there. It then refreshes the NPC pursuit intent and uses
encounter geometry and accumulates native target-seen time because detached
NPCs have no player visibility cache. The full scheduler bucket drives
vanilla pathfinding, animation state transitions and
root motion using the loaded animation assets. The native attack callback
revalidates target identity and contact before applying NPC damage. Native
mode supplies ordinary zombie movement and prediction fields to the bounded
relay. A weapon hit cancels the current strike and pauses pursuit while the
native reaction plays. The encounter keeps server ownership and relays the
native state through stagger, knockdown and get-up. It resumes pursuit after
the reaction. An existing native encounter also retains ownership while a
seated zombie stands or a zombie thumps an obstacle. Sitting receives native
movement intent to stand. The dedicated server dispatches the native
`IsAlmostUp` callback to clear the floor and sitting flags, and thumping can
finish before pursuit replans. These states do not broaden admission to new
encounters. Invalid actors, range or target loss, incompatible states,
native traversal and stalled pursuit can still release ownership. Release discards the
animation variable source, clears pursuit, and returns reassignment to
vanilla. When threaded debug animation is enabled, newly acquired encounters
use the legacy driver, which hands weapon reactions back to vanilla.

Detached humans can have an invalid local player lighting slot, including
companion actors and other slotless targets. The NPC actor module intercepts
only the square lighting call inside `IsoZombie.updateVisionRadius` and returns
the vanilla ambient value for invalid slots on the dedicated server. Valid
slots and client lookups call the original square method. This avoids the
original `JNILighting(-1)` indexing failure even before NPC registration or
during an authority handoff. Advice preflight uses object parameters so it
cannot eagerly define `IsoZombie` and its superclass before the installed
agent has registered their transformations.

A live companion grant retains authority during ordinary native roaming
reassessment. A validated native NPC combat encounter may take over on the
simulation owner. It removes the companion lease and generation before
registering its native session; stale movement reports are discarded. Native
corpse drag and explicit vanilla ownership transfer revoke in the same order.
Companion eligibility also rejects native encounter, handoff, and corpse
control. The grant registry emits only currently authoritative zombie relays.

The [isolated zombie scenario](../validation/server-integration.md#npc-zombie-simulation)
exercises the installed slotless vision fallback, companion-to-native grant
revocation and stale report rejection, then the separate native movement,
combat and release sequence. On original build 42.23.0 with Java 25, the
2026-12-21 fixture completed both sight checks and the authority transfer,
then finished 113 native updates without lighting index exceptions. Connected-client playback and
reassignment to a real client require separate live validation.

## Furniture token lifetime

The dedicated server initializes vanilla seating before it loads server mods.
For enabled NPC actors, the agent reloads the native seating catalog on
successful return from `GameServer.doMinimumInit()` when mods are loaded.
The original startup call remains available to vanilla, and the reload
clears its earlier catalog before rebuilding to avoid duplicate entries.

For profiles with the `rest` module, the `GameServer.main` simulation hook
captures nearby seating metadata before the actor update. Rest selects the
nearest fresh, unoccupied seat on the actor's floor and tries its advertised
entry sides in front, left, right order. The seating adapter resolves the
token and validates the live room, occupancy, approach and exit before
starting movement. A refused entry side is temporarily skipped so another
side of the same seat can be tried. Profiles can keep walking when all
observed seats are unavailable.

The NPC seating planner samples the first and last deferred-bone frames
from the loaded human sit-down and get-up nodes. It uses the native axis
projection and caches the displacement for each entry side for the lifetime
of that actor. Missing or unusable clip data rejects the request before a
reservation or pose change. The existing approach, reservation, cancellation,
and collision checks still own the seating lifecycle. The calculation does
not run through vanilla player seating or change the server-wide animation
guard. The seat animations still use the existing transition timing.

Enable `-Dapocbr.npc.seatingDebug=true` to log the active profile revision,
chair discovery and coverage, and the outcomes of seating requests and phase
changes under `[ApocBR][NPC][Seating][DEBUG]`. Scan summaries are limited to
one per NPC every five seconds. The flag defaults to `false` and is independent
of the general NPC log level.

The regression test covers the handoff from metadata-only observations to the
seating request through the modular scheduler, including interruption of
walking, retry on another side, and cancellation when threat observations
become unavailable. On Windows with JDK 25, the 10 focused NPC tests and shaded
NPC linkage smoke passed against the original 42.23.0-RC1 archive
(`99e9d7c5f055ca66de6bdf8d415734b2dfa9b436fd17762dfd02763f3b5b98fc`).
The [opt-in NPC chair scenario](../validation/server-integration.md#npc-chair-routine)
also exercises a healthy actor's autonomous sit, stand and chair release in
a disposable dedicated-server world.
Live acceptance for Sargento G still needs his published
`rest` profile loaded in the military tent, a reachable seat with native
seating metadata, and an observing client to verify sitting and standing.

The NPC observer creates a detached token after discovery finds a usable
furniture candidate. The server-owned binding table indexes only issued
tokens, by native identity, generation and server cell. Observers and
reservations share the same generation for the same live seat. Rediscovery
of an unchanged seat reuses its detached token.
Eviction from the bounded table, individual native object changes and
cell retirement remove all corresponding lookup entries. There is no
world-wide object revision table.

The native cell hook invalidates the cell's bindings before detachment starts.
During that scope, furniture discovery cannot issue a token for the cell.
The ordinary object removal hook skips the identity lookup for that cell.
A callback affecting a different live cell still uses individual invalidation.
The scope closes even if vanilla throws, and invalidated tokens stay invalid.
When no furniture session exists, the hooks return before touching any
binding table. When a session has no issued bindings, the unload hook does
not look up an area or any object in the table.

Old detached tokens can still appear in observation frames until refresh.
Effect-time resolution rejects them. Reusing the same object at the same
coordinates after reload creates a new generation. Normal server chunk reuse
is handed to the worker after owner-thread detachment. New hooks only access
bindings on that owner. Seating validity and reservations continue to use
the existing owner-thread checks and cleanup paths.

Schema-3 counters `npc.furniture.bindingsInvalidatedByCell` and
`npc.furniture.bindingsInvalidatedByObject` count actual issued-token
invalidations. An unload with active actors, seating and connected viewers
still needs a dedicated scenario. See the
[previous unload attribution](../reports/2026-11-23-unload-attribution-plan.md#30-position-sampled-results)
for the historical WeakReference-map workload.

The transformed-hook fixture checked conditional object invalidation,
unchanged-token reuse, isolation between adjacent cell bindings, failure
unwinding, and rejection of the old token after the same object is rebound.
The packaged agent passed the original 42.22.2 `players30` streaming
fixture and graceful shutdown in `target/server-integration/run-9539608491399370042`.
Across five warm batches of 45 cells and 2,880 chunks each, median sampled
cell unload was 155.60 ms. The earlier sampled run reported 275.78 ms and
191 warm owner samples in the former tracker. The new recording contained
zero samples in that tracker. The runs used the same original game build
and fixture seed. The elapsed difference comes from sequential runs of
different agent builds.

## NPC persistence

The store hydrates profiles, instances, dialogues, relationships, speech and
mortality on a dedicated PostgreSQL session that holds the scope advisory lock.
Journal replay uses the shared query pool. Capture/application and JDBC remain
separate. Before acquiring the lock, the store sets PostgreSQL's idle session
and idle-in-transaction timeouts to 15 seconds on that session. The worker
normally verifies its epoch every second. If a connection drops without
PostgreSQL seeing it close, the timeout releases the orphaned session's lock
after it stops issuing SQL. This uses PostgreSQL 14 or newer.

After losing its connection, the store retries acquisition every five seconds
while the lock remains held and the epoch is unchanged. NPC activity resumes
once the journal is reachable and the worker reacquires the same epoch.
A changed or missing epoch stops the old worker and requires an NPC runtime
reload. This keeps the old worker from resuming with stale actors or
checkpoints. NPC persistence requires at least three shared pool leases.

`features.postgres.NpcPersistence` owns a server/world-scoped durable journal and replay worker. Startup replay precedes store admission. Pending checkpoint/flag/relationship/speech values are removed only after durable journal capture. Receipt claim and SQL writes share a PostgreSQL transaction; acknowledgement follows commit. Unknown operations remain unacknowledged. Unhealthy persistence pauses activity/mutations. Store shutdown precedes journal shutdown and both precede shared-pool release.

Sales retain stable UUIDs, native item/bundle IDs and MoneyBundle conversion. Local durable capture precedes inventory consumption, native removal notification, the real player's native save request and finalization. Nonmoney items retain the explicit discard contract. The external credit consumer and overall player-persistence migration remain separate dependencies.

The decoder recognizes relocated legacy sales, including the older record without `bundleItemIds`; compatibility tests retain journal-entry and sale UUIDs. Legacy shared journals are not silently imported, drained or discarded. The existing legacy PostgreSQL cutover guard still applies: format compatibility does not establish completed cutover.

The agent queries existing backend-owned tables; it performs no schema migration. The administrator bootstrap [grant script](../../src/main/resources/db/npc-engine-grants.sql) covers `public`, `player_rel`, `npc_engine`, existing tables/sequences and future objects created by `apocalipsebr`. Run only after objects exist, as an authorized grantor. Other object creators need their own default privileges. Grants do not confer ownership/DDL rights. No grants or database changes were applied in this session.

## Kill quests

The existing NPC actor lifecycle starts and stops the kill quest worker when
NPC persistence and `-Dapocbr.npc.quests.enabled=true` are enabled. The v5
server Lua bridge exposes additive quest calls. Offer, status and turn-in
require the authenticated visitor, an arrived dialogue session, proximity,
and an exact pending choice action. Use the stable scoped NPC key in the
configuration and the Steam account ID for progress.

ExtractionMapUtils forwards the original game `OnZombieDead` callback from
`IsoZombie.onKilled` and clears pooled-zombie deduplication on
`VirtualZombieManager`'s `OnZombieCreate`. The engine verifies the live
owner of the attributed player and captures death coordinates before
queuing detached values. The existing operation service remains independent.
The periodic quest-area catalog filters ordinary deaths before JDBC work.
The worker checks the accepted run's rectangle and floor again in PostgreSQL,
and claims a death receipt in the same transaction as the increment.
Committed counts survive process restart; evidence waiting in the bounded
worker queue does not. Rejected jobs and database failures are logged. Test
queue drain under the planned event load before deploying.

Turn-in requires the live player's authoritative runtime character binding.
PostgreSQL records the payout before the wallet bridge is called. The wallet
receives the same `npc-quest:<run UUID>` key at each retry. The worker marks
payment complete only on a matching successful wallet receipt. Offline pending
payouts retry after the reservation expires. A paid run remains readable.

See [manager setup and role grants](../../../apocalipsebr-manager/manager/docs/npc-kill-quests.md).

## Startup configuration

All settings are declared/read through `AgentConfiguration`.

| Setting | Default / purpose |
| --- | --- |
| `-Dapocbr.npc.enabled=true` | Master switch. Defaults to true. Disabling it skips NPC hooks and workers. |
| `-Dapocbr.npc.actors.enabled=false` | Default true; false retains only planner lifecycle. |
| `-Dapocbr.npc.async=false` | Default true; native authority stays server-owned in both modes. |
| `-Dapocbr.guide.enabled=true` | Guide bootstrap; default false. |
| `apocbr.guide.name/x/y/z/facing/female/outfit/profile` | Legacy-compatible settings; defaults include profile `lobby-guide`, position `14294,11862,0`, facing `E`. |
| `-Dapocbr.npc.persistence.enabled=true` | Default false; requires PostgreSQL, NPC schema/grants and pool budget. |
| `-Dapocbr.npc.quests.enabled=true` | Default false; requires NPC persistence and V67 in the game-runtime database. Credit delivery also requires the server API bridge and a runtime character binding. |
| `apocbr.npc.serverKey` | Native server name fallback; combined with native world name. |
| `apocbr.npc.journalDirectory` | `<cache>/apocbr-agent/npc-journal`; SHA-256 server/world scope directory appended. |
| `apocbr.npc.persistence.checkpointMs` | 30000, clamped to 1000–60000. |
| `apocbr.guide.trade.enabled` | true; also requires healthy durable persistence and native player-save availability. |
| `apocbr.npc.language/logLevel/playerHitTrace/zombieControl/combat.testWeapon` | Preserved defaults: `PTBR`, `ERROR`, `true`, `true`, `AUTO`. |

Shared PostgreSQL URL/pool/server-ID configuration remains in `AgentConfiguration`. Credentials stay outside documentation/source. These are startup settings, not hot toggles. Disabling the master switch and restarting rolls back without changing the archive or deleting journals.

The ExtractionMapUtils mod sandbox does not set `-Dapocbr.guide.enabled`; the
agent guide is a separate, opt-in server-side NPC. A successful activation logs
`[ApocBR][ServerHumans] Spawned key=guide`. When NPC persistence is enabled, the
guide is only loaded after the PostgreSQL NPC store has initialized successfully.
The store requests `REPEATABLE_READ` when borrowing its lease, before schema
selection starts a transaction; changing isolation afterward can fail with
SQLSTATE `25001` and prevent initial NPC loading.

## Validation and remaining acceptance

Focused tests cover planning bounds/cancellation/failure, transformed tick/quit/exception paths, actual factory registration/retirement, world reset/replacement, worker cleanup, set mutation paths, conditional object lifetime changes, journal restart/order, receipt retry and legacy sale descriptor evolution. Each declared actor hook is transformed against an explicit original-JAR-first locator and checked for its helper call and unchanged game structure.

The factory fixture uses a test-only unsigned loader for structural doubles plus reference class bytes. It reaches production factory orchestration but does not construct an active native body. A separate fixture executes the transformed original default `HitCharacter.processServer` and verifies ordinary call order and exception propagation. These fixtures are separate from original-JAR transformation/linkage validation, which excludes loose overrides from target resolution.

```powershell
mvn test "-Dtest=NpcEngineTest,NpcHookTest,NpcActorHookTest,NpcAdaptersTest,NpcPersistenceTest" "-Dpz.game.jar=Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"
mvn package "-Dpz.game.jar=Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"
java -Xverify:all -javaagent:target/apocbr-agent.jar -Dapocbr.npc.enabled=true -Dapocbr.postgres.enabled=false -Dapocbr.lua.enabled=false -cp "target/apocbr-agent.jar;Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar;target/test-classes" cloud.apocalipse.pz.agent.features.npc.NpcPackagingSmokeMain target/apocbr-agent.jar
java -Xverify:all -javaagent:target/apocbr-agent.jar -Dapocbr.npc.enabled=true -Dapocbr.npc.actors.enabled=false -Dapocbr.postgres.enabled=false -Dapocbr.lua.enabled=false -cp "target/apocbr-agent.jar;target/test-classes;Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar" cloud.apocalipse.pz.agent.features.npc.NpcPipelineSmokeMain
```

Packaging smoke checks all NPC helper signatures from the shaded artifact, rejects bundled game classes, executes its planner and preflights enabled actor hooks. The separate installed-agent fixture tests composition with telemetry and explicitly disables actor/Lua/account subpaths. Neither launches a real game or opens external services.

On Windows, `tools/Test-LuaAgent.ps1 -CellMembershipOnly` checks Lua `contains`, `add` and `remove` on the transformed original cell with default NPC actor settings and animal perception enabled. It runs with the server Lua module both enabled and disabled and verifies membership tokens on remove and re-add.

Executed on Windows/Java 25: 22 NPC-focused tests passed. Final `mvn package` reported 100 tests, zero failures/errors and one historical patched-runtime skip. Both packaged smoke commands passed. The tested shaded artifact SHA-256 was `f865e7ca865a352492becc1b68f1297eeb06c010638055797985d53869dded91`; it includes concurrent workspace feature work, not an NPC-only release. Evidence remains in `target/surefire-reports`, `target/npc-package-validation.log`, `target/npc-packaging-smoke.log`, `target/npc-pipeline-smoke.log`, `target/npc-default-hit.log` and `target/npc-hook-*.log`.

The selected full port stays open for:

- Executed native-body construction/rollback, visibility/data requests and ordinary-player preservation with active actors.
- Behavioral coverage of trade/intake authorization, damage once, zombie acquire/release and multi-viewer overlays; transformed helper calls alone do not prove semantics.
- Isolated PostgreSQL with distinct creator/engine roles: actual store queries, grants, locking/fencing, checkpoint/restart/outage recovery, sales and pending legacy cutover. Current SQL tests use JDBC doubles.
- Mortality/loot/respawn ordering and failure/replay with real world saves, plus external player-save and credit-consumer acceptance.
- Real server and compatible client/mod/animation assets for movement, combat, dialogue, seating, corpse dragging and shutdown/reload.

No real-server profile, configured-services task, deployment or live database was run. No new integration probe targets or production test-control backdoors were added. Implementation, artifact validation, deployment and runtime acceptance remain separate.
