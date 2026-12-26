package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.config.AgentConfiguration.NpcCompanionSpawn;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.HumanLog;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ZombieWire;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.NearbyWorldWire;
import cloud.apocalipse.pz.companion.ContainerActionWire;
import cloud.apocalipse.pz.companion.ModWire;
import cloud.apocalipse.pz.companion.FirearmWire;
import cloud.apocalipse.pz.companion.SelfCareWire;
import cloud.apocalipse.pz.companion.SelfCareWire.Kind;
import cloud.apocalipse.pz.companion.SelfCareWire.Status;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.LuaManager;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerMutations;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerRuntime;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerRuntime.CompanionProfile;
import se.krka.kahlua.j2se.J2SEPlatform;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import zombie.characters.Capability;
import zombie.characters.BodyDamage.BodyPart;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.animals.IsoAnimal;
import zombie.scripting.objects.ItemTag;
import zombie.characters.Roles;
import zombie.core.Core;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.concurrent.TimeUnit;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.inventory.InventoryItem;
import zombie.inventory.types.HandWeapon;
import zombie.GameTime;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.world.moddata.GlobalModData;

/** Native bodies and map relevance live on the dedicated server's simulation thread. */
final class CompanionActors {
    private static final int SPAWN_RADIUS = 4;
    private static final int FIREARM_ITEM_BUFFER_BYTES = 4096;
    private static final long ADMISSION_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long CONSUMPTION_DURATION_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long BANDAGE_DURATION_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long REST_DURATION_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long FIREARM_FIRE_CADENCE_NANOS = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int EQUIP_SCAN_LIMIT = 64;
    private static final float EAT_AT = 55.0F;
    private static final float DRINK_AT = 50.0F;
    private static final float REST_AT = 70.0F;
    private static final String NEEDS_MOD_DATA = "ApocBR.CompanionNeeds.v1";
    private static final String HUNGER = "hunger";
    private static final String THIRST = "thirst";
    private static final String FATIGUE = "fatigue";
    private static final String STRESS = "stress";
    private static final String AT_HOURS = "atHours";
    private static final class Lease {
        final String key;
        final Wire.ActorBaseline baseline;
        IsoPlayer loginProtectedPlayer;
        boolean previousGhostMode;
        long loginProtectionDeadline;
        long firstCompleteObservationAt;

        void protectLogin(IsoPlayer player, long now) {
            loginProtectedPlayer = player;
            previousGhostMode = player.isGhostMode();
            loginProtectionDeadline = now + TimeUnit.MINUTES.toNanos(2);
            player.setGhostMode(true);
        }

        void endLoginProtection() {
            if (loginProtectedPlayer == null) return;
            loginProtectedPlayer.setGhostMode(previousGhostMode);
            loginProtectedPlayer = null;
        }
        Wire.ActorBaseline lastPosition;
        final HashSet<Wire.ChunkPosition> streamed = new HashSet<>();
        final CompanionZombies zombies = new CompanionZombies();
        final CompanionNeedsState needs = new CompanionNeedsState();
        final CompanionSelfCareHistory selfCare = new CompanionSelfCareHistory();
        final CompanionMeleeHistory melee = new CompanionMeleeHistory();
        final CompanionFirearmHistory firearm = new CompanionFirearmHistory();
        final CompanionContainerActions containerActions = new CompanionContainerActions();
        final CompanionVehicle vehicle = new CompanionVehicle();
        final CompanionOutdoorWork outdoor = new CompanionOutdoorWork();
        long lastFortificationSurvey;
        CompanionFortification.Survey fortification;
        final CompanionFirearmTiming firearmTiming = new CompanionFirearmTiming();
        FirearmWire.Request presentedReload;
        FirearmWire.Request aimTarget;
        long aimExpiresAt;
        long lastFireAttemptNanos;
        boolean hasFireAttempt;
        Wire.ChunkPosition center;
        UUID creation;
        boolean persistent;
        boolean needsLoaded;
        long nextNearbyWorldAt;
        int nearbyFloor = Integer.MIN_VALUE;
        long nextDialogueAt;
        NearbyWorldWire.View lastNearbyWorld;
        cloud.apocalipse.pz.companion.StairWire.View stairPreview;
        long nextStairPreviewAt;

        Lease(String key, Wire.ActorBaseline baseline) {
            this.key = key;
            this.baseline = baseline;
            lastPosition = baseline;
            center = Wire.ChunkPosition.at(baseline.x(), baseline.y());
        }

        void recenter(Wire.MovementResult result) {
            rememberPosition(result.x(), result.y(), result.z());
            recenter(result.x(), result.y());
        }

        void rememberPosition(float x, float y, float z) {
            lastPosition = new Wire.ActorBaseline(baseline.onlineId(), baseline.keyId(), baseline.name(), x, y, z);
        }

        void recenter(float x, float y) {
            var next = Wire.ChunkPosition.at(x, y);
            if (center.equals(next)) return;
            center = next;
            streamed.removeIf(chunk -> !next.contains(chunk));
            ServerMap.instance.characterIn(next.x(), next.y(), 15);
        }

        boolean allowFireAttempt(long now) {
            if (hasFireAttempt && now - lastFireAttemptNanos < FIREARM_FIRE_CADENCE_NANOS) return false;
            lastFireAttemptNanos = now;
            hasFireAttempt = true;
            return true;
        }
    }

    private final NpcCompanionSpawn configuredSpawn;
    private final Map<CompanionListener.Session, Lease> leases = new HashMap<>();
    private CompanionFishingLua fishing;
    private final Map<CompanionListener.Session, CompletableFuture<CompanionProfile>> profiles = new HashMap<>();
    private final CompanionAccounts accounts;
    private ServerHumanFactory owner;
    private final CompanionWorld world = new CompanionWorld();
    private final CompanionNearbyWorld nearbyWorld = new CompanionNearbyWorld();
    private final CompanionWorldSounds worldSounds = new CompanionWorldSounds();
    private long lastWorldGeneration;
    private long lastChunkGeneration;
    private int ownerTicks;
    private long nextAdmission = System.nanoTime();
    private long lastAdmissionGeneration;
    private CompanionNeedsLua needsLua;
    private boolean needsDisabled;
    private boolean needsFailureLogged;

    CompanionActors(NpcCompanionSpawn configuredSpawn, CompanionAccounts accounts) {
        this.accounts = accounts;
        this.configuredSpawn = configuredSpawn;
    }

    void update(CompanionListener listener) {
        if (Thread.currentThread() != GameServer.mainThread) return;
        long now = System.nanoTime();
        if (!ServerHumanFactory.ready()) {
            leases.values().forEach(lease -> {
                lease.vehicle.close();
                lease.zombies.close();
                lease.needs.update(null, 0, now, false);
                lease.firearmTiming.clear();
            });
            return;
        }
        var factory = ServerHumanFactory.getInstance();
        if (owner != factory) {
            // The native actor runtime disposes its bodies before switching worlds.
            clearNeedsSubsystem();
            nearbyWorld.clear();
            worldSounds.clear();
            leases.forEach((session, lease) -> session.retireActor(lease.lastPosition));
            leases.values().forEach(lease -> {
                lease.vehicle.close();
                lease.zombies.close();
            });
            leases.values().forEach(lease -> {
                lease.firearmTiming.clear();
                lease.presentedReload = null;
            });
            leases.values().forEach(lease -> PlayerRuntime.forgetCompanionCreation(lease.creation));
            leases.clear();
            discardProfiles();
            owner = factory;
        }
        if (!leases.isEmpty()) {
            worldSounds.sample(now);
        }
        profiles.entrySet().removeIf(entry -> {
            if (listener.owns(entry.getKey())) return false;
            entry.getValue().cancel(false);
            return true;
        });
        for (var iterator = leases.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var lease = entry.getValue();
            boolean loginTimedOut = lease.loginProtectedPlayer != null && now - lease.loginProtectionDeadline >= 0;
            if (loginTimedOut || !listener.owns(entry.getKey()) || !factory.hasCompanion(lease.key, lease.baseline.onlineId())) {
                if (loginTimedOut) log("LOGIN_TIMEOUT", entry.getKey(), lease.baseline);
                lease.endLoginProtection();
                endReload(factory, lease);
                var firearm = entry.getKey().firearmRequest;
                if (firearm != null && !firearm.result().isDone()) {
                    firearm.result().complete(new FirearmWire.Result(firearm.request().operation(),
                            FirearmWire.Status.REJECTED));
                }
                lease.firearmTiming.clear();
                settleNeedsBeforeRelease(entry.getKey(), lease, factory, now);
                iterator.remove();
                lease.vehicle.close();
                lease.zombies.close();
                PlayerRuntime.forgetCompanionCreation(lease.creation);
                factory.removeCompanion(lease.key, lease.baseline.onlineId());
                entry.getKey().retireActor(lease.lastPosition);
                log("RELEASED", entry.getKey(), lease.baseline);
            } else {
                if (lease.aimTarget != null && now - lease.aimExpiresAt >= 0) clearAim(factory, lease);
                expireReload(factory, lease, now);
                if (lease.creation != null && PlayerRuntime.companionCreationCommitted(lease.creation)) {
                    PlayerRuntime.forgetCompanionCreation(lease.creation);
                    lease.creation = null;
                    activate(entry.getKey(), lease);
                }
                var body = factory.companionPlayer(lease.key, lease.baseline.onlineId());
                lease.vehicle.tick(body, lease.streamed, now);
                if (body != null && (lease.stairPreview != null
                        || factory.companionStairLandings(lease.key, lease.baseline.onlineId()) != null)) {
                    lease.rememberPosition(body.getX(), body.getY(), body.getZ());
                    lease.recenter(body.getX(), body.getY());
                }
                if (body != null && body.getVehicle() != null) {
                    CompanionVehicle.refreshSquare(body);
                    lease.rememberPosition(body.getX(), body.getY(), body.getZ());
                    lease.recenter(body.getX(), body.getY());
                }
                lease.zombies.prune(body, lease.streamed, now);
                ServerMap.instance.characterIn(lease.center.x(), lease.center.y(), entry.getKey().worldRequested ? 15 : 1);
                updateNeeds(entry.getKey(), lease, factory, now);
            }
        }

        // Keep one owner request per tick. Reserve every fourth opportunity for a
        // pending chunk so sustained movement cannot starve the streaming window.
        boolean chunkTurn = (++ownerTicks & 3) == 0;
        int bestPriority = 0;
        Map.Entry<CompanionListener.Session, Lease> first = null;
        Map.Entry<CompanionListener.Session, Lease> next = null;
        for (var entry : leases.entrySet()) {
            var chunk = entry.getKey().chunkRequest;
            var pending = entry.getKey().worldRequest;
            var movement = entry.getKey().movementRequest;
            var zombies = entry.getKey().zombieRequest;
            var mod = entry.getKey().modRequest;
            var selfCare = entry.getKey().selfCareRequest;
            var melee = entry.getKey().meleeRequest;
            var firearm = entry.getKey().firearmRequest;
            var container = entry.getKey().containerRequest;
            if (!listener.owns(entry.getKey())) continue;
            boolean hasChunk = chunk != null && !chunk.result().isDone();
            boolean urgent = movement != null && !movement.result().isDone()
                    || melee != null && !melee.result().isDone()
                    || firearm != null && !firearm.result().isDone();
            boolean foreground = urgent || pending != null && !pending.result().isDone()
                    || zombies != null && !zombies.result().isDone() || mod != null && !mod.result().isDone()
                    || selfCare != null && !selfCare.result().isDone()
                    || container != null && !container.result().isDone();
            int priority = hasChunk && chunkTurn ? 4 : urgent ? 3 : foreground ? 2 : hasChunk ? 1 : 0;
            if (priority == 0 || priority < bestPriority) continue;
            if (priority > bestPriority) {
                bestPriority = priority;
                first = null;
                next = null;
            }
            long generation = entry.getKey().generation();
            long previous = priority == 4 || priority == 1 ? lastChunkGeneration : lastWorldGeneration;
            if (first == null || generation < first.getKey().generation()) first = entry;
            if (generation > previous && (next == null || generation < next.getKey().generation())) next = entry;
        }
        var selected = next != null ? next : first;
        if (selected != null) {
            boolean chunkSelected = bestPriority == 4 || bestPriority == 1;
            if (chunkSelected) lastChunkGeneration = selected.getKey().generation();
            else lastWorldGeneration = selected.getKey().generation();
            var pending = selected.getKey().worldRequest;
            var lease = selected.getValue();
            var movement = selected.getKey().movementRequest;
            var zombies = selected.getKey().zombieRequest;
            var mod = selected.getKey().modRequest;
            var selfCare = selected.getKey().selfCareRequest;
            var melee = selected.getKey().meleeRequest;
            var firearm = selected.getKey().firearmRequest;
            var container = selected.getKey().containerRequest;
            if (chunkSelected) {
                var chunk = selected.getKey().chunkRequest;
                if (chunk != null && !chunk.result().isDone()) {
                    var position = new Wire.ChunkPosition(chunk.chunk().x(), chunk.chunk().y());
                    if (!lease.center.contains(position)) {
                        // The preceding movement may have retired this query's tile.
                        chunk.result().complete(new CompanionWorld.Capture(Wire.ChunkStatus.WAITING, null, null));
                    } else {
                        world.capture(chunk, lease.baseline, lease.center, lease.key, factory);
                        if (chunk.result().isDone() && !chunk.result().isCompletedExceptionally()) {
                            if (chunk.result().getNow(null).status() == Wire.ChunkStatus.SNAPSHOT) lease.streamed.add(position);
                            else lease.streamed.remove(position);
                        }
                    }
                }
            } else if (container != null && !container.result().isDone()) {
                lease.outdoor.interrupt();
                var session = selected.getKey();
                var request = container.request();
                var actor = session.actor;
                if (!listener.owns(session) || !session.actorControl.isALife()
                        || actor.status() != Wire.ActorStatus.ACTIVE || !lease.baseline.equals(actor.baseline())
                        || request.actorId() != lease.baseline.onlineId()) {
                    container.result().complete(CompanionContainerActions.result(request,
                            ContainerActionWire.Status.REJECTED, 0));
                } else {
                    var result = lease.containerActions.execute(request, () -> {
                        var player = factory.companionPlayer(lease.key, request.actorId());
                        return player != null && !lease.selfCare.running() && lease.firearmTiming.request() == null
                                && factory.companionActionStationary(lease.key, request.actorId(), player.getID())
                                ? CompanionContainerActions.apply(request, player, lease.lastNearbyWorld,
                                        lease.streamed, nearbyWorld)
                                : CompanionContainerActions.result(request, ContainerActionWire.Status.REJECTED, 0);
                    });
                    lease.nextNearbyWorldAt = 0;
                    container.result().complete(result);
                }
            } else if (firearm != null && !firearm.result().isDone()) {
                lease.outdoor.interrupt();
                firearm.result().complete(handleFirearm(listener, selected.getKey(), lease, factory,
                        firearm.request(), now));
            } else if (melee != null && !melee.result().isDone()) {
                lease.outdoor.interrupt();
                var session = selected.getKey();
                var request = melee.request();
                try {
                    melee.result().complete(listener.owns(session)
                            && session.actorControl.isALife()
                            && session.actor.status() == Wire.ActorStatus.ACTIVE
                            && lease.baseline.onlineId() == request.actorId()
                            && lease.melee.execute(request, now, () -> lease.streamed.contains(lease.center)
                                    && factory.meleeCompanion(lease.key, request, now)));
                } catch (RuntimeException | LinkageError failure) {
                    melee.result().completeExceptionally(failure);
                }
            } else if (mod != null && !mod.result().isDone()) {
                try {
                    var session = selected.getKey();
                    var player = factory.companionPlayer(lease.key, mod.request().actorId());
                    if (!listener.owns(session) || !lease.streamed.contains(lease.center)) {
                        mod.result().complete(ModWire.Result.REJECTED);
                    } else if ("ALifeStairs".equals(mod.request().module())) {
                        mod.result().complete(session.actorControl.isALife() && listener.owns(session)
                                ? stairs(factory, lease, mod.request(), now) : ModWire.Result.REJECTED);
                    } else if ("ALifeRoutine".equals(mod.request().module())
                            && "melee_equip".equals(mod.request().command())) {
                        var weapon = player == null ? null : preferredMelee(player);
                        boolean equipped = weapon != null && lease.presentedReload == null && session.actorControl.isALife()
                                && session.actor.status() == Wire.ActorStatus.ACTIVE && firearmAvailable(session, lease)
                                && factory.equipCompanionWeapon(lease.key, mod.request().actorId(), player.getID(), weapon.getID());
                        if (equipped) lease.aimTarget = null;
                        if (!equipped && player != null && session.actorControl.isALife()) {
                            System.out.printf("NPC_COMPANION_MELEE_EQUIP_REJECTED actor=%d reason=%s %s%n",
                                    mod.request().actorId(), weapon == null ? "no_usable_melee" : "equip_validation",
                                    meleeLoadout(player));
                        }
                        mod.result().complete(new ModWire.Result(true, equipped ? "equipped" : "failed"));
                    } else if ("ALifeRoutine".equals(mod.request().module())
                            && mod.request().command().startsWith("vehicle_")) {
                        var request = mod.request();
                        boolean boarding = "vehicle_enter".equals(request.command()) || "vehicle_passenger".equals(request.command());
                        boolean active = session.actorControl.isALife() && session.actor.status() == Wire.ActorStatus.ACTIVE;
                        if (!active || player == null || boarding && player.getVehicle() == null
                                && !factory.companionActionStationary(lease.key, request.actorId(), player.getID())) {
                            mod.result().complete(ModWire.Result.REJECTED);
                        } else {
                            lease.outdoor.interrupt();
                            var previous = player.getVehicle();
                            int seat = previous == null ? -1 : previous.getSeat(player);
                            String outcome = lease.vehicle.request(player, request.command(), request.payload(), lease.streamed, now);
                            var vehicle = player.getVehicle();
                            if (vehicle != previous) {
                                if (vehicle == null) {
                                    factory.companionVehicleSeat(lease.key, request.actorId(), previous, seat, false);
                                } else {
                                    factory.companionVehicleSeat(lease.key, request.actorId(), vehicle, vehicle.getSeat(player), true);
                                }
                                lease.recenter(player.getX(), player.getY());
                            }
                            mod.result().complete(new ModWire.Result(true, outcome));
                        }
                    } else if ("ALifeRoutine".equals(mod.request().module())) {
                        mod.result().complete(session.actorControl.isALife()
                                ? outdoor(factory, player, lease, mod.request(), now) : ModWire.Result.REJECTED);
                    } else {
                        mod.result().complete(dispatchMod(player, mod.request(), lease, session.actorControl.isALife()));
                    }
                } catch (RuntimeException | LinkageError failure) {
                    mod.result().completeExceptionally(failure);
                }
            } else if (selfCare != null && !selfCare.result().isDone()) {
                lease.outdoor.interrupt();
                SelfCareWire.Request request = selfCare.request();
                if (!listener.owns(selected.getKey())
                        || selected.getKey().actor.status() != Wire.ActorStatus.ACTIVE
                        || request.actorId() != lease.baseline.onlineId()) {
                    selfCare.result().complete(new SelfCareWire.Result(request.operation(), Status.FAILED));
                } else {
                    try {
                        SelfCareWire.Result result = lease.selfCare.execute(request, now, ignored -> {
                            IsoPlayer player = factory.companionPlayer(lease.key, request.actorId());
                            return beginSelfCare(selected.getKey(), lease, player, request);
                        });
                        selfCare.result().complete(result);
                    } catch (RuntimeException | LinkageError failure) {
                        selfCare.result().completeExceptionally(failure);
                    }
                }
            } else if (zombies != null && !zombies.result().isDone()) {
                try {
                    var request = zombies.request();
                    if (request.actorId() != lease.baseline.onlineId()) throw new java.io.IOException("Zombie actor lease changed");
                    var player = factory.companionPlayer(lease.key, request.actorId());
                    var grants = selected.getKey().slot() == 0
                            ? lease.zombies.exchange(request, player, lease.streamed, System.nanoTime())
                            : new ZombieWire.Result(request.actorId(), List.of());
                    var snapshot = zombies.observe() ? CompanionObservations.capture(player,
                            factory.companionGait(lease.key, request.actorId()), lease.streamed, grants) : null;
                    if (lease.aimTarget != null && zombies.observe() && (snapshot == null || !snapshot.alive()
                            || snapshot.asleep() || snapshot.onFloor() || snapshot.contacts().stream().noneMatch(contact ->
                            contact.kind() == ObservationWire.Kind.SERVER_ZOMBIE
                            && contact.id() == lease.aimTarget.targetId()
                            && contact.instance() == lease.aimTarget.targetInstance()))) clearAim(factory, lease);
                    var needs = snapshot != null && snapshot.alive() && !needsDisabled
                            ? lease.needs.poll(now) : null;
                    SelfCareWire.View selfCareView = needs != null && snapshot != null && snapshot.alive() && player != null
                            ? CompanionConsumables.observe(player) : null;
                    ObservationWire.MeleeEquipment meleeEquipment = null;
                    if (snapshot != null && snapshot.alive() && player != null
                            && player.getPrimaryHandItem() instanceof zombie.inventory.types.HandWeapon weapon
                            && weapon.getID() != 0 && weapon.getCondition() > 0 && !weapon.isRanged()
                            && player.getInventory().getItemWithID(weapon.getID()) == weapon) {
                        meleeEquipment = new ObservationWire.MeleeEquipment(player.getID(), weapon.getID());
                    }
                    var firearmEquipment = snapshot != null && snapshot.alive() && player != null
                            ? firearmEquipment(player) : null;
                    if (snapshot != null && snapshot.alive() && !snapshot.asleep() && !snapshot.onFloor()
                            && !snapshot.staggered() && selected.getKey().actorControl.isALife()
                            && selected.getKey().actor.status() == Wire.ActorStatus.ACTIVE
                            && listener.owns(selected.getKey()) && player.getVehicle() == null
                            && preferredMelee(player) == null) {
                        CompanionGroundMelee.pickUpCrowbar(player, lease.streamed);
                    }
                    var equipCandidate = snapshot != null && snapshot.alive() && snapshot.complete() && player != null
                            ? equipCandidate(player) : null;
                    NearbyWorldWire.View nearby = null;
                    if (!CompanionNearbyWorld.supports(snapshot) || player == null) {
                        // Stair movement carries fractional height. Nearby geometry belongs to one tile floor.
                        lease.lastNearbyWorld = null;
                        lease.nextNearbyWorldAt = 0;
                        lease.nearbyFloor = Integer.MIN_VALUE;
                    } else if (lease.nearbyFloor != (int) snapshot.z()
                            || lease.nextNearbyWorldAt == 0 || now - lease.nextNearbyWorldAt >= 0) {
                        nearby = nearbyWorld.capture(player, lease.streamed, worldSounds.nearby(player, now));
                        lease.lastNearbyWorld = nearby;
                        lease.nearbyFloor = (int) snapshot.z();
                        lease.nextNearbyWorldAt = now + TimeUnit.SECONDS.toNanos(1);
                    }
                    var landings = factory.companionStairLandings(lease.key, request.actorId());
                    if (landings == null || player == null || snapshot == null || !snapshot.alive()) {
                        lease.stairPreview = null;
                    } else if (lease.stairPreview == null || now >= lease.nextStairPreviewAt) {
                        lease.stairPreview = CompanionStairPreview.capture(player, landings, lease.streamed);
                        lease.nextStairPreviewAt = now + TimeUnit.MILLISECONDS.toNanos(400);
                    }
                    if (lease.loginProtectedPlayer != null && snapshot != null && snapshot.alive() && snapshot.complete()) {
                        // The normal client applies each reply before requesting another observation.
                        if (lease.firstCompleteObservationAt == 0) {
                            lease.firstCompleteObservationAt = now;
                        } else if (now - lease.firstCompleteObservationAt >= TimeUnit.SECONDS.toNanos(2)) {
                            lease.endLoginProtection();
                            log("LOGIN_READY", selected.getKey(), lease.baseline);
                        }
                    }
                    zombies.result().complete(new ObservationWire.Exchange(grants, snapshot, needs, selfCareView,
                            meleeEquipment, firearmEquipment, equipCandidate, nearby, lease.stairPreview));
                } catch (Exception | LinkageError error) {
                    zombies.result().completeExceptionally(error);
                }
            } else if (movement != null && !movement.result().isDone()) {
                try {
                    var request = movement.request();
                    if (request.actorId() != lease.baseline.onlineId()) throw new java.io.IOException("Movement actor lease changed");
                    if (request.speed() > 0) lease.outdoor.interrupt();
                    var destination = Wire.ChunkPosition.at(request.x(), request.y());
                    var result = factory.moveCompanion(lease.key, request, lease.streamed.contains(destination),
                            selected.getKey().actorControl.isALife(), System.nanoTime());
                    lease.recenter(result);
                    movement.result().complete(result);
                } catch (Exception | LinkageError error) {
                    movement.result().completeExceptionally(error);
                }
            } else if (pending != null && !pending.result().isDone()) {
                var door = pending.door();
                if (door != null && !lease.streamed.contains(Wire.ChunkPosition.at(door.x(), door.y()))) {
                    pending.result().complete(new CompanionWorld.Capture(Wire.ChunkStatus.MISSING, new byte[0], new byte[0]));
                } else {
                    world.capture(pending, lease.baseline, lease.center, lease.key, factory);
                }
            }
        }

        CompanionListener.Session firstAdmission = null;
        CompanionListener.Session nextAdmissionSession = null;
        for (var session : listener.sessions()) {
            if (session.actorControl == null || leases.containsKey(session)
                    || session.actor.status() == Wire.ActorStatus.UNAVAILABLE || !listener.owns(session)) continue;
            // Keep the saved cell requested during every native relevance pass while admission waits.
            var loading = profiles.get(session);
            var profile = loading != null && loading.isDone() && !loading.isCompletedExceptionally()
                    ? loading.getNow(null) : null;
            if (profile != null && profile.restores()) {
                keepLoaded((int) profile.coordinate("x"), (int) profile.coordinate("y"), 1);
            } else if (configuredSpawn != null) {
                keepLoaded(configuredSpawn.x(), configuredSpawn.y(), 1);
            }
            long generation = session.generation();
            if (firstAdmission == null || generation < firstAdmission.generation()) firstAdmission = session;
            if (generation > lastAdmissionGeneration && (nextAdmissionSession == null || generation < nextAdmissionSession.generation())) {
                nextAdmissionSession = session;
            }
        }
        var admission = nextAdmissionSession != null ? nextAdmissionSession : firstAdmission;
        if (admission != null && now - nextAdmission >= 0) {
            nextAdmission = now + ADMISSION_INTERVAL;
            lastAdmissionGeneration = admission.generation();
            admit(factory, listener, admission);
        }
    }

    private static ModWire.Result stairs(ServerHumanFactory factory, Lease lease, ModWire.Command request, long now) {
        if ("cancel".equals(request.command())) {
            factory.cancelCompanionStairs(lease.key, request.actorId(), now);
            return new ModWire.Result(true, "cancelled");
        }
        if (!"start".equals(request.command())) return ModWire.Result.REJECTED;
        String[] parts = request.payload().split(",", -1);
        if (parts.length != 6 || !(parts[5].equals("up") || parts[5].equals("down"))) return ModWire.Result.REJECTED;
        try {
            boolean started = factory.companionStairs(lease.key, request.actorId(), Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]),
                    Integer.parseInt(parts[4]), parts[5].equals("up"), lease.streamed, now);
            if (!started) return ModWire.Result.REJECTED;
            lease.stairPreview = null;
            return new ModWire.Result(true, "started");
        } catch (NumberFormatException invalid) {
            return ModWire.Result.REJECTED;
        }
    }

    private void admit(ServerHumanFactory factory, CompanionListener listener, CompanionListener.Session session) {
        String key = session.slot() == 0 ? "companion." + session.keyId() : "companion-slot:" + session.keyId() + ":" + session.slot();
        short id = -1;
        IsoPlayer restored = null;
        try {
            String worldName = Core.gameSaveWorld();
            CompanionProfile profile = null;
            if (accounts.enabled() && session.slot() == 0) {
                String username = accounts.username(session.keyId());
                if (username == null) throw new IllegalStateException("The host key has no companion account");
                if (!PlayerRuntime.companionReady()) throw new IllegalStateException("Player mutations are unavailable");
                var loading = profiles.computeIfAbsent(session, ignored -> accounts.load(worldName, username));
                if (!loading.isDone()) return;
                profile = loading.join();
                var role = Roles.getRoleById(profile.roleId());
                if (role == null || !role.hasCapability(Capability.LoginOnServer)) {
                    throw new IllegalStateException("Companion account cannot log in");
                }
                if (nativeUsernameInUse(profile.username())) throw new IllegalStateException("Companion username is in use");
            }
            boolean restore = profile != null && profile.restores();
            var square = restore
                    ? findSquare((int) profile.coordinate("x"), (int) profile.coordinate("y"), (int) profile.coordinate("z"))
                    : spawnSquare();
            if (square == null) return;
            boolean exact = restore && square.getX() == (int) profile.coordinate("x") && square.getY() == (int) profile.coordinate("y");
            float x = exact ? profile.coordinate("x") : square.getX() + 0.5f;
            float y = exact ? profile.coordinate("y") : square.getY() + 0.5f;
            int z = square.getZ();
            boolean randomized = profile == null && session.actorControl == Wire.ActorControl.ALIFE_ROSTER;
            var identity = randomized ? CompanionNames.draw(candidate -> nativeUsernameInUse(candidate)
                    || leases.values().stream().anyMatch(lease -> candidate.equalsIgnoreCase(lease.baseline.name()))) : null;
            String name = profile != null ? profile.username() : identity != null ? identity.name() : "NPC-" + session.keyId();
            var definition = new ServerHumanDefinition(key, name, name, x, y, z,
                    IsoDirections.S, identity != null && identity.female(), "Generic01", session.actorControl.isALife() ? "companion-alife" : "stationary");
            if (!listener.owns(session)) return;
            if (restore) restored = PlayerRuntime.reconstructCompanion(profile);
            id = factory.spawnCompanion(definition, square, restored, profile != null,
                    session.actorControl.isALife());
            var baseline = new Wire.ActorBaseline(id, session.keyId(), name, x, y, z);
            var lease = new Lease(key, baseline);
            if (session.actorControl.isALife() || profile != null) {
                var player = factory.companionPlayer(key, id);
                if (session.actorControl.isALife()) lease.protectLogin(player, System.nanoTime());
                boolean seeded = CompanionStarterLoadout.seed(player, session.actorControl.isALife(), restore);
                if (session.actorControl.isALife()) {
                    System.out.printf("NPC_COMPANION_MELEE_LOADOUT actor=%d name=%s restored=%s seeded=%s %s%n",
                            id, name, restore, seeded, meleeLoadout(player));
                }
                if (profile != null) {
                    lease.creation = PlayerRuntime.trackCompanion(player, worldName, profile);
                    factory.companionTracked(key, id);
                    lease.persistent = true;
                }
            }
            profiles.remove(session);
            leases.put(session, lease);
            if (lease.creation == null) activate(session, lease);
        } catch (RuntimeException | LinkageError error) {
            profiles.remove(session);
            if (id >= 0) factory.removeCompanion(key, id);
            else if (restored != null) PlayerRuntime.discard(restored);
            if (error instanceof CompletionException && error.getCause() instanceof java.sql.SQLException sql
                    && "55000".equals(sql.getSQLState())) return;
            session.actor = Wire.ActorState.UNAVAILABLE;
            System.err.println("NPC_COMPANION_ACTOR_REJECTED keyId=" + session.keyId() + " issue=" + error.getMessage());
        }
    }

    private ModWire.Result outdoor(ServerHumanFactory factory, IsoPlayer actor, Lease lease,
                                   ModWire.Command command, long now) {
        CompanionOutdoorWork.Request request;
        try {
            request = CompanionOutdoorWork.Request.parse(command.command(), command.payload());
        } catch (IllegalArgumentException invalid) {
            return ModWire.Result.REJECTED;
        }
        if ("survey".equals(request.kind())) {
            if (request.operation() > lease.lastFortificationSurvey) {
                lease.outdoor.interrupt();
                lease.lastFortificationSurvey = request.operation();
                lease.fortification = CompanionFortification.survey(actor, request, lease.streamed);
            }
            var survey = lease.fortification;
            if (survey == null || !survey.matches(request) || !survey.valid(lease.streamed)) {
                return new ModWire.Result(true, "failed");
            }
            return new ModWire.Result(true, "window " + survey.post().getX() + " " + survey.post().getY());
        }
        if ("fortify".equals(request.kind())) {
            var survey = lease.fortification;
            boolean surveyed = survey != null && survey.matches(request) && survey.valid(lease.streamed);
            var post = surveyed ? new CompanionOutdoorWork.Request(request.kind(), request.operation(),
                    survey.post().getX(), survey.post().getY(), survey.post().getZ()) : null;
            String result = lease.outdoor.execute(request, now,
                    post != null && outdoorReady(factory, actor, lease, post), ignored -> {
                        var build = CompanionFortification.prepare(actor, survey, lease.streamed);
                        if (build == null) return null;
                        return () -> {
                            if (!outdoorReady(factory, actor, lease, post)) return "failed";
                            String built = build.get();
                            if ("built".equals(built)) lease.nextNearbyWorldAt = 0;
                            return built;
                        };
                    });
            return new ModWire.Result(true, result);
        }
        boolean allowed = outdoorReady(factory, actor, lease, request);
        String result = lease.outdoor.execute(request, now, allowed, job -> "fish".equals(job.kind())
                ? prepareFish(factory, actor, lease, job) : prepareHunt(factory, actor, lease, job));
        return new ModWire.Result(true, result);
    }

    private static boolean outdoorReady(ServerHumanFactory factory, IsoPlayer actor, Lease lease,
                                        CompanionOutdoorWork.Request job) {
        if (actor == null || actor.isDead() || actor.isAsleep() || actor.isOnFloor() || actor.getZi() != job.z()
                || actor.getXi() != job.x() || actor.getYi() != job.y()
                || actor.getCurrentSquare() == null || lease.selfCare.running() || lease.firearmTiming.request() != null
                || !factory.companionActionStationary(lease.key, lease.baseline.onlineId(), actor.getID())
                || Math.hypot(actor.getX() - job.x() - .5, actor.getY() - job.y() - .5) > .8
                || !lease.streamed.contains(Wire.ChunkPosition.at(job.x(), job.y()))) return false;
        for (int y = job.y() - 3; y <= job.y() + 3; y++) {
            for (int x = job.x() - 3; x <= job.x() + 3; x++) {
                var square = ServerMap.instance.getGridSquare(x, y, job.z());
                if (square == null) continue;
                for (var body : square.getMovingObjects()) {
                    if (body instanceof IsoZombie zombie && !zombie.isDead()) return false;
                }
            }
        }
        return true;
    }

    private java.util.function.Supplier<String> prepareFish(ServerHumanFactory factory, IsoPlayer actor, Lease lease,
                                                            CompanionOutdoorWork.Request job) {
        var spear = actor.getPrimaryHandItem();
        var shore = actor.getCurrentSquare();
        var water = fishingWater(lease, job);
        if (!fishingSpear(actor, spear) || shore.isWaterSquare() || water == null) return null;
        return () -> {
            if (!outdoorReady(factory, actor, lease, job) || actor.getCurrentSquare() != shore
                    || shore.isWaterSquare() || !fishingSpear(actor, spear) || fishingWater(lease, job) != water) {
                return "failed";
            }
            if (zombie.core.random.Rand.Next(100) >= 18) return "empty";
            try {
                if (fishing == null) fishing = new CompanionFishingLua();
                String species = fishing.species(zombie.core.random.Rand.Next(1_000_000) / 1_000_000.0);
                return shore.AddWorldInventoryItem(species, .5f, .5f, 0, false, false) != null ? "caught" : "failed";
            } catch (java.io.IOException failure) {
                return "failed";
            }
        };
    }

    private static boolean fishingSpear(IsoPlayer actor, InventoryItem spear) {
        return spear != null && actor.getPrimaryHandItem() == spear && spear.getCondition() > 0
                && spear.hasTag(ItemTag.FISHING_SPEAR) && actor.getInventory().getItemWithID(spear.getID()) == spear;
    }

    private static IsoGridSquare fishingWater(Lease lease, CompanionOutdoorWork.Request job) {
        for (var offset : new int[][]{{-1, 0}, {1, 0}, {0, -1}, {0, 1}}) {
            int x = job.x() + offset[0], y = job.y() + offset[1];
            if (!lease.streamed.contains(Wire.ChunkPosition.at(x, y))) continue;
            var square = ServerMap.instance.getGridSquare(x, y, job.z());
            if (square != null && square.isWaterSquare()) return square;
        }
        return null;
    }

    private static java.util.function.Supplier<String> prepareHunt(ServerHumanFactory factory, IsoPlayer actor,
                                                                     Lease lease, CompanionOutdoorWork.Request job) {
        if (!(actor.getPrimaryHandItem() instanceof HandWeapon weapon) || !weapon.isRanged()
                || !weapon.isRoundChambered() || weapon.isJammed() || weapon.getCondition() <= 0
                || actor.getInventory().getItemWithID(weapon.getID()) != weapon) return null;
        IsoAnimal nearest = null;
        double best = Double.POSITIVE_INFINITY;
        int scanned = 0;
        for (int y = job.y() - 12; y <= job.y() + 12; y++) {
            for (int x = job.x() - 12; x <= job.x() + 12; x++) {
                if (!lease.streamed.contains(Wire.ChunkPosition.at(x, y))) continue;
                var square = ServerMap.instance.getGridSquare(x, y, job.z());
                if (square == null) continue;
                for (var body : square.getMovingObjects()) {
                    if (++scanned > 256) return null;
                    if (!(body instanceof IsoAnimal animal)) continue;
                    double distance = Math.hypot(actor.getX() - animal.getX(), actor.getY() - animal.getY());
                    if (distance < best && safePrey(actor, lease, weapon, animal)) {
                        nearest = animal;
                        best = distance;
                    }
                }
            }
        }
        if (nearest == null) return () -> "empty";
        var prey = nearest;
        int instance = prey.getID();
        short id = prey.getOnlineID();
        return () -> prey.getID() == instance && prey.getOnlineID() == id
                && outdoorReady(factory, actor, lease, job) && safePrey(actor, lease, weapon, prey)
                ? factory.huntCompanion(lease.key, lease.baseline.onlineId(), prey, weapon) : "failed";
    }

    private static boolean safePrey(IsoPlayer actor, Lease lease, HandWeapon weapon, IsoAnimal animal) {
        if (animal.isDead() || !animal.isWild() || animal.isBaby() || animal.getHutch() != null
                || animal.getDZone() != null || animal.getVehicle() != null || animal.getOnlineID() < 0
                || animal.getCurrentSquare() == null || animal.getZi() != actor.getZi()
                || !animal.getCurrentSquare().getMovingObjects().contains(animal)) return false;
        if (!switch (animal.getAnimalType()) {
            case "doe", "buck", "rabdoe", "rabbuck", "raccoonsow", "raccoonboar" -> true;
            default -> false;
        }) return false;
        double distance = Math.hypot(actor.getX() - animal.getX(), actor.getY() - animal.getY());
        float range = weapon.getMaxRange(actor);
        if (!Double.isFinite(distance) || !Float.isFinite(range) || distance > Math.min(12, range)
                || GameServer.Players.size() > 256
                || !CompanionObservations.visibleSquare(actor, animal.getXi(), animal.getYi(), lease.streamed)) return false;
        for (var observer : GameServer.Players) {
            if (observer != actor && !observer.isDead()
                    && Math.hypot(observer.getX() - animal.getX(), observer.getY() - animal.getY()) <= 20) return false;
        }
        return true;
    }

    private static ModWire.Result dispatchMod(IsoPlayer player, ModWire.Command request, Lease lease, boolean alife) {
        if ("ALife".equals(request.module()) && "dialogue".equals(request.command())) {
            return alife ? deliverDialogue(player, request.payload(), lease) : ModWire.Result.REJECTED;
        }
        if (player == null || player.isDead()
                || !(LuaManager.env.rawget("ApocBRCompanionCommands") instanceof KahluaTable routes)
                || !(routes.rawget(request.module()) instanceof KahluaTable module)
                || !(module.rawget(request.command()) instanceof LuaClosure handler)) return ModWire.Result.REJECTED;
        var result = LuaManager.caller.protectedCall(LuaManager.thread, handler, player, request.payload());
        if (!result.isSuccess() || result.isEmpty() || !(result.getFirst() instanceof String payload)
                || payload.length() > ModWire.MAX_VALUE) return ModWire.Result.REJECTED;
        return new ModWire.Result(true, payload);
    }

    private static ModWire.Result deliverDialogue(IsoPlayer speaker, String payload, Lease lease) {
        long now = System.nanoTime();
        if (speaker == null || speaker.isDead() || speaker.isAsleep() || speaker.isOnFloor()
                || (lease.nextDialogueAt != 0 && now - lease.nextDialogueAt < 0)) return ModWire.Result.REJECTED;
        String[] words = payload.split(" ", 2);
        if (words.length != 2 || words[1].isBlank() || words[1].codePoints().anyMatch(Character::isISOControl)) {
            return ModWire.Result.REJECTED;
        }
        String[] target = words[0].split(":", -1);
        if (target.length != 3 || !"p".equals(target[0])) return ModWire.Result.REJECTED;
        try {
            short id = Short.parseShort(target[1]);
            var listener = GameServer.IDToPlayerMap.get(id);
            if (listener == null || listener == speaker || listener.getID() != Integer.parseInt(target[2])
                    || listener.isDead() || listener.isInvisible() || listener.getZi() != speaker.getZi()
                    || GameServer.isDelayedDisconnect(listener)
                    || Math.hypot(speaker.getX() - listener.getX(), speaker.getY() - listener.getY()) > 6
                    || !CompanionObservations.visibleSquare(speaker, listener.getXi(), listener.getYi(), lease.streamed)) {
                return ModWire.Result.REJECTED;
            }
            var connection = GameServer.getConnectionFromPlayer(listener);
            if (connection == null || !connection.isFullyConnected()) return ModWire.Result.REJECTED;
            if (cloud.apocalipse.pz.agent.features.npc.NpcChat.send(id, speaker.getUsername(), words[1], false)) {
                lease.nextDialogueAt = now + TimeUnit.SECONDS.toNanos(2);
                return new ModWire.Result(true, "");
            }
        } catch (NumberFormatException malformed) {
            return ModWire.Result.REJECTED;
        }
        return ModWire.Result.REJECTED;
    }

    private static boolean nativeUsernameInUse(String username) {
        for (var connection : GameServer.udpEngine.connections) {
            for (String name : connection.usernames) if (username.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static void clearAim(ServerHumanFactory factory, Lease lease) {
        lease.aimTarget = null;
        factory.clearCompanionAim(lease.key, lease.baseline.onlineId());
    }

    private static void expireReload(ServerHumanFactory factory, Lease lease, long now) {
        if (lease.firearmTiming.expired(now)) {
            var request = lease.firearmTiming.request();
            lease.firearm.execute(request, () -> FirearmWire.Status.REJECTED);
            endReload(factory, lease);
        }
    }

    private static void endReload(ServerHumanFactory factory, Lease lease) {
        lease.firearmTiming.clear();
        var request = lease.presentedReload;
        lease.presentedReload = null;
        if (request == null) return;
        try {
            IsoPlayer player = factory.companionPlayer(lease.key, request.actorId());
            if (player != null && player.getID() == request.actorInstance()) {
                factory.presentCompanionReload(lease.key, request.actorId(), false);
            }
        } catch (RuntimeException | LinkageError failure) {
            logReloadPresentationFailure(lease, failure);
        }
    }

    private static void logReloadPresentationFailure(Lease lease, Throwable failure) {
        HumanLog.log(HumanLog.Level.WARN, () -> "NPC reload presentation failed key="
                + lease.key + " issue=" + failure.getClass().getSimpleName());
    }

    private FirearmWire.Result handleFirearm(CompanionListener listener, CompanionListener.Session session,
            Lease lease, ServerHumanFactory factory, FirearmWire.Request request, long now) {
        try {
            Wire.ActorBaseline activeBaseline = session.actor.baseline();
            if (!listener.owns(session) || leases.get(session) != lease
                    || !session.actorControl.isALife() || !session.contentValidated
                    || !session.worldBootstrapped || session.actor.status() != Wire.ActorStatus.ACTIVE
                    || activeBaseline == null || !activeBaseline.equals(lease.baseline)
                    || activeBaseline.onlineId() != request.actorId()
                    || lease.baseline.onlineId() != request.actorId()) {
                return new FirearmWire.Result(request.operation(), FirearmWire.Status.REJECTED);
            }
            if (request.kind() == FirearmWire.Kind.CANCEL_RELOAD) {
                var reload = request.withKind(FirearmWire.Kind.RELOAD);
                if (reload.equals(lease.firearmTiming.request())) {
                    var result = lease.firearm.execute(reload, () -> FirearmWire.Status.CANCELLED);
                    endReload(factory, lease);
                    return result;
                }
                return lease.firearm.isNew(reload)
                        ? new FirearmWire.Result(request.operation(), FirearmWire.Status.REJECTED)
                        : lease.firearm.execute(reload, () -> FirearmWire.Status.REJECTED);
            }
            if (!lease.firearm.isNew(request)) {
                return lease.firearm.execute(request, () -> FirearmWire.Status.REJECTED);
            }
            var activeReload = lease.firearmTiming.request();
            if (activeReload != null && !request.equals(activeReload)) {
                return new FirearmWire.Result(request.operation(), FirearmWire.Status.REJECTED);
            }
            if (request.kind() == FirearmWire.Kind.RELOAD) {
                return pollReload(session, lease, factory, request, now);
            }
            if (request.kind() == FirearmWire.Kind.EQUIP) {
                return lease.firearm.execute(request, () -> equip(session, lease, factory, request));
            }
            return lease.firearm.execute(request, () -> aimOrFire(session, lease, factory, request, now));
        } catch (RuntimeException | LinkageError failure) {
            return new FirearmWire.Result(request.operation(), FirearmWire.Status.REJECTED);
        }
    }

    private static boolean firearmAvailable(CompanionListener.Session session, Lease lease) {
        return (session.selfCareRequest == null || session.selfCareRequest.result().isDone())
                && !lease.selfCare.running() && lease.streamed.contains(lease.center);
    }

    private static FirearmWire.Status equip(CompanionListener.Session session, Lease lease,
            ServerHumanFactory factory, FirearmWire.Request request) {
        if (!firearmAvailable(session, lease) || !factory.equipCompanionWeapon(lease.key, request.actorId(),
                request.actorInstance(), request.weaponId())) return FirearmWire.Status.REJECTED;
        lease.aimTarget = null;
        return FirearmWire.Status.RESOLVED;
    }

    private FirearmWire.Status aimOrFire(CompanionListener.Session session, Lease lease,
            ServerHumanFactory factory, FirearmWire.Request request, long now) {
        var status = firearmAvailable(session, lease)
                ? factory.firearmCompanion(lease.key, request, now, lease::allowFireAttempt)
                : FirearmWire.Status.REJECTED;
        switch (status) {
            case RESOLVED, HIT, MISS -> {
                lease.aimTarget = request;
                lease.aimExpiresAt = now + TimeUnit.MILLISECONDS.toNanos(ObservationWire.MAX_AGE_MS);
            }
            default -> clearAim(factory, lease);
        }
        return status;
    }

    private FirearmWire.Result pollReload(CompanionListener.Session session, Lease lease,
            ServerHumanFactory factory, FirearmWire.Request request, long now) {
        IsoPlayer player = factory.companionPlayer(lease.key, request.actorId());
        if (!firearmAvailable(session, lease) || player == null || player.getID() != request.actorInstance()
                || !factory.companionActionStationary(lease.key, request.actorId(), request.actorInstance())
                || !(player.getPrimaryHandItem() instanceof HandWeapon weapon)
                || !CompanionFirearmReload.canInsert(player, weapon, request.weaponId(), request.reloadMagazineId())) {
            endReload(factory, lease);
            return lease.firearm.execute(request, () -> FirearmWire.Status.REJECTED);
        }
        if (lease.firearmTiming.request() == null) {
            clearAim(factory, lease);
            lease.firearmTiming.begin(request, now);
            try {
                lease.presentedReload = request;
                factory.presentCompanionReload(lease.key, request.actorId(), true);
            } catch (RuntimeException | LinkageError failure) {
                logReloadPresentationFailure(lease, failure);
            }
        }
        if (!lease.firearmTiming.ready(now)) {
            return new FirearmWire.Result(request.operation(), FirearmWire.Status.PENDING);
        }
        try {
            return lease.firearm.execute(request, () -> {
                if (!CompanionFirearmReload.insert(player, weapon, request.weaponId(), request.reloadMagazineId())) {
                    return FirearmWire.Status.REJECTED;
                }
                factory.publishCompanionEquipment(lease.key, request.actorId());
                return FirearmWire.Status.RESOLVED;
            });
        } finally {
            endReload(factory, lease);
        }
    }

    private static void activate(CompanionListener.Session session, Lease lease) {
        session.actor = new Wire.ActorState(Wire.ActorStatus.ACTIVE, lease.baseline);
        log("ADMITTED", session, lease.baseline);
    }

    private void updateNeeds(CompanionListener.Session session, Lease lease, ServerHumanFactory factory, long now) {
        if (!session.actorControl.isALife() || session.actor.status() != Wire.ActorStatus.ACTIVE) {
            lease.needs.update(null, 0, now, false);
            return;
        }
        try {
            IsoPlayer player = factory.companionPlayer(lease.key, lease.baseline.onlineId());
            if (player == null || player.isDead() || player.getCurrentSquare() == null) {
                lease.needs.update(null, 0, now, false);
                return;
            }
            CompanionNeedsLua lua = needsRuntime();
            if (lua == null) {
                lease.needs.update(null, 0, now, false);
                return;
            }
            double hours = GameTime.getInstance().getWorldAgeHours();
            loadNeeds(lease, hours);
            var before = lease.needs.snapshotState();
            lease.needs.update(lua, hours, now, true);
            persistNeedsIfChanged(lease, before);
        } catch (RuntimeException | LinkageError failure) {
            disableNeeds(failure);
        }
    }

    private CompanionSelfCareHistory.Execution beginSelfCare(CompanionListener.Session session, Lease lease,
            IsoPlayer player, SelfCareWire.Request request) {
        if (request == null || request.actorId() != lease.baseline.onlineId()
                || (request.kind() != Kind.DRINK && request.kind() != Kind.EAT
                        && request.kind() != Kind.BANDAGE && request.kind() != Kind.REST)) {
            return null;
        }
        if (player == null) {
            return null;
        }
        Kind kind = request.kind();
        boolean itemRequired = kind == Kind.DRINK || kind == Kind.EAT || kind == Kind.BANDAGE;
        InventoryItem item = itemRequired ? CompanionConsumables.resolve(player, request) : null;
        if (itemRequired && item == null) {
            return null;
        }
        BodyPart part = kind == Kind.BANDAGE
                ? CompanionConsumables.resolveBodyPart(player, request.bodyPart()) : null;
        if (kind == Kind.BANDAGE && !CompanionConsumables.needsBandage(part)) {
            return null;
        }
        if (kind == Kind.REST && (request.itemId() != 0 || request.bodyPart() != -1)) {
            return null;
        }
        float x = player.getX();
        float y = player.getY();
        float z = player.getZ();
        CompanionSelfCareHistory.Execution execution = new CompanionSelfCareHistory.Execution() {
            @Override
            public long durationNanos() {
                return switch (kind) {
                    case BANDAGE -> BANDAGE_DURATION_NANOS;
                    case REST -> REST_DURATION_NANOS;
                    case DRINK, EAT -> CONSUMPTION_DURATION_NANOS;
                    default -> 0;
                };
            }

            @Override
            public boolean valid() {
                return validSelfCare(session, lease, player, item, part, request, x, y, z);
            }

            @Override
            public boolean commit() {
                return commitSelfCare(lease, player, item, part, request.kind());
            }
        };
        return execution.valid() ? execution : null;
    }

    private boolean validSelfCare(CompanionListener.Session session, Lease lease, IsoPlayer player,
            InventoryItem item, BodyPart part, SelfCareWire.Request request, float x, float y, float z) {
        ServerHumanFactory currentOwner = owner;
        if (player == null || request == null || request.actorId() != lease.baseline.onlineId()
                || currentOwner == null || leases.get(session) != lease
                || !session.actorControl.isALife()
                || session.actor.status() != Wire.ActorStatus.ACTIVE) {
            return false;
        }
        Wire.ActorBaseline activeBaseline = session.actor.baseline();
        if (activeBaseline == null || activeBaseline.onlineId() != lease.baseline.onlineId()
                || !currentOwner.hasCompanion(lease.key, lease.baseline.onlineId())
                || currentOwner.companionPlayer(lease.key, lease.baseline.onlineId()) != player) {
            return false;
        }
        if (player.isDead() || player.getCurrentSquare() == null || player.isAsleep() || player.isOnFloor()
                || Float.compare(player.getX(), x) != 0
                || Float.compare(player.getY(), y) != 0
                || Float.compare(player.getZ(), z) != 0) {
            return false;
        }
        if (request.kind() == Kind.BANDAGE) {
            return CompanionConsumables.resolve(player, request) == item
                    && CompanionConsumables.resolveBodyPart(player, request.bodyPart()) == part
                    && CompanionConsumables.needsBandage(part);
        }
        if (request.kind() != Kind.DRINK && request.kind() != Kind.EAT && request.kind() != Kind.REST) {
            return false;
        }
        if (request.kind() != Kind.REST && CompanionConsumables.resolve(player, request) != item) {
            return false;
        }
        if (needsDisabled || needsLua == null) {
            return false;
        }
        CompanionNeedsLua.State state = lease.needs.snapshotState();
        if (state == null || state.needs() == null) {
            return false;
        }
        if (request.kind() == Kind.DRINK) {
            return state.needs().thirst() >= DRINK_AT;
        }
        if (request.kind() == Kind.EAT) {
            return state.needs().hunger() >= EAT_AT;
        }
        return request.kind() == Kind.REST && request.itemId() == 0 && request.bodyPart() == -1
                && state.needs().fatigue() >= REST_AT;
    }

    private boolean commitSelfCare(Lease lease, IsoPlayer player, InventoryItem item, BodyPart part, Kind kind) {
        if (kind == Kind.BANDAGE) {
            if (item == null || part == null) {
                return false;
            }
            part.setBandaged(true, Math.max(1.0F, item.getBandagePower() + 1.0F),
                    item.isAlcoholic(), item.getFullType());
            item.UseAndSync();
            return true;
        }
        CompanionNeedsLua lua = needsRuntime();
        if (lua == null) {
            return false;
        }
        CompanionNeedsLua.State before = lease.needs.snapshotState();
        double hours = GameTime.getInstance().getWorldAgeHours();
        try {
            lease.needs.settleNow(lua, hours, System.nanoTime());
            CompanionNeedsLua.State settled = lease.needs.snapshotState();
            if (kind == Kind.REST && settled.needs().fatigue() < REST_AT) {
                return false;
            }
            String reliefKind = switch (kind) {
                case DRINK -> "drink";
                case EAT -> "food";
                case REST -> "rest";
                default -> throw new IllegalArgumentException("Unsupported modeled self-care kind");
            };
            CompanionNeedsLua.State relieved = lua.relieve(settled, reliefKind);
            if (kind == Kind.REST) {
                lease.needs.applyRelief(relieved);
                return true;
            }
            boolean consumed = kind == Kind.DRINK ? CompanionConsumables.drink(player, item) : player.Eat(item);
            if (consumed) {
                lease.needs.applyRelief(relieved);
            }
            return consumed;
        } finally {
            persistNeedsIfChanged(lease, before);
        }
    }

    private void settleNeedsBeforeRelease(CompanionListener.Session session, Lease lease,
                                         ServerHumanFactory factory, long now) {
        if (Thread.currentThread() != GameServer.mainThread
                || !session.actorControl.isALife()
                || session.actor.status() != Wire.ActorStatus.ACTIVE) return;
        try {
            IsoPlayer player = factory.companionPlayer(lease.key, lease.baseline.onlineId());
            if (player == null || player.isDead() || player.getCurrentSquare() == null) return;
            CompanionNeedsLua lua = needsRuntime();
            if (lua == null) return;
            double hours = GameTime.getInstance().getWorldAgeHours();
            loadNeeds(lease, hours);
            var before = lease.needs.snapshotState();
            lease.needs.settleNow(lua, hours, now);
            persistNeedsIfChanged(lease, before);
        } catch (RuntimeException | LinkageError failure) {
            disableNeeds(failure);
        }
    }

    private CompanionNeedsLua needsRuntime() {
        if (needsDisabled) return null;
        if (needsLua != null) return needsLua;
        try {
            needsLua = new CompanionNeedsLua();
            return needsLua;
        } catch (java.io.IOException | RuntimeException | LinkageError failure) {
            disableNeeds(failure);
            return null;
        }
    }

    private void loadNeeds(Lease lease, double hours) {
        if (lease.needsLoaded) return;
        lease.needsLoaded = true;
        if (!lease.persistent) return;
        if (GlobalModData.instance == null) throw new IllegalStateException("Global ModData is unavailable");
        KahluaTable data = GlobalModData.instance.get(NEEDS_MOD_DATA);
        if (data == null) return;
        Object saved = data.rawget(lease.key);
        if (!(saved instanceof KahluaTable row) || row.size() != 5) return;
        Double hunger = needNumber(row.rawget(HUNGER));
        Double thirst = needNumber(row.rawget(THIRST));
        Double fatigue = needNumber(row.rawget(FATIGUE));
        Double stress = needNumber(row.rawget(STRESS));
        Double atHours = finiteNumber(row.rawget(AT_HOURS));
        if (hunger == null || thirst == null || fatigue == null || stress == null || atHours == null) return;
        var restored = new ObservationWire.Needs(hunger.floatValue(), thirst.floatValue(),
                fatigue.floatValue(), stress.floatValue());
        lease.needs.restore(new CompanionNeedsLua.State(restored, hours));
    }

    private static Double needNumber(Object value) {
        Double number = finiteNumber(value);
        return number != null && number >= 0 && number <= 100 ? number : null;
    }

    private static Double finiteNumber(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                ? number.doubleValue() : null;
    }

    private static boolean needsRowShape(KahluaTable row) {
        return row.size() == 5 && row.rawget(HUNGER) != null && row.rawget(THIRST) != null
                && row.rawget(FATIGUE) != null && row.rawget(STRESS) != null && row.rawget(AT_HOURS) != null;
    }

    private void persistNeedsIfChanged(Lease lease, CompanionNeedsLua.State before) {
        CompanionNeedsLua.State after = lease.needs.snapshotState();
        if (!lease.persistent || after == null || after == before) return;
        if (GlobalModData.instance == null) throw new IllegalStateException("Global ModData is unavailable");
        KahluaTable data = GlobalModData.instance.getOrCreate(NEEDS_MOD_DATA);
        if (data == null) throw new IllegalStateException("Global ModData table is unavailable");
        Object saved = data.rawget(lease.key);
        KahluaTable row = saved instanceof KahluaTable existing && needsRowShape(existing)
                ? existing : J2SEPlatform.getInstance().newTable();
        ObservationWire.Needs needs = after.needs();
        row.rawset(HUNGER, Double.valueOf(needs.hunger()));
        row.rawset(THIRST, Double.valueOf(needs.thirst()));
        row.rawset(FATIGUE, Double.valueOf(needs.fatigue()));
        row.rawset(STRESS, Double.valueOf(needs.stress()));
        row.rawset(AT_HOURS, Double.valueOf(after.atHours()));
        data.rawset(lease.key, row);
    }

    private void disableNeeds(Throwable failure) {
        if (!needsFailureLogged) {
            System.err.println("NPC_COMPANION_NEEDS_DISABLED cause=" + failure.getClass().getSimpleName());
            needsFailureLogged = true;
        }
        needsDisabled = true;
        needsLua = null;
        long now = System.nanoTime();
        leases.values().forEach(lease -> lease.needs.update(null, 0, now, false));
    }

    private void clearNeedsSubsystem() {
        needsLua = null;
        needsDisabled = false;
        needsFailureLogged = false;
    }

    void observePlayers() {
        if (!ServerHumanFactory.ready() || owner != ServerHumanFactory.getInstance()) return;
        for (var lease : leases.values()) {
            if (!lease.persistent || lease.creation != null) continue;
            var player = owner.companionPlayer(lease.key, lease.baseline.onlineId());
            if (player != null) PlayerMutations.observe(player);
        }
    }

    private void discardProfiles() {
        profiles.values().forEach(result -> result.cancel(false));
        profiles.clear();
    }

    private IsoGridSquare spawnSquare() {
        if (configuredSpawn != null) {
            return findSquare(configuredSpawn.x(), configuredSpawn.y(), configuredSpawn.z());
        }
        for (var connection : GameServer.udpEngine.connections) {
            if (!connection.isFullyConnected()) continue;
            for (int slot = 0; slot < 4; slot++) {
                var player = connection.getPlayerAt(slot);
                if (player == null || player.isDead() || player.getCurrentSquare() == null) continue;
                var square = findSquare(player.getXi(), player.getYi(), player.getZi());
                if (square != null && connection.isRelevantTo(square.getX() + 0.5f, square.getY() + 0.5f)) {
                    return square;
                }
            }
        }
        return null;
    }

    void shutdown() {
        discardProfiles();
        long now = System.nanoTime();
        if (owner != null && ServerHumanFactory.ready() && owner == ServerHumanFactory.getInstance()) {
            leases.forEach((session, lease) -> settleNeedsBeforeRelease(session, lease, owner, now));
        }
        leases.values().forEach(lease -> PlayerRuntime.forgetCompanionCreation(lease.creation));
        leases.values().forEach(lease -> {
            lease.endLoginProtection();
            lease.vehicle.close();
            lease.zombies.close();
        });
        if (owner != null && ServerHumanFactory.ready() && owner == ServerHumanFactory.getInstance()) {
            leases.forEach((session, lease) -> {
                try {
                    endReload(owner, lease);
                    owner.removeCompanion(lease.key, lease.baseline.onlineId());
                    log("RELEASED", session, lease.baseline);
                } catch (RuntimeException | LinkageError failure) {
                    System.err.println("NPC_COMPANION_ACTOR_REMOVE_FAILED " + failure.getClass().getSimpleName());
                }
            });
        }
        leases.clear();
        clearNeedsSubsystem();
        nearbyWorld.clear();
    }

    private IsoGridSquare findSquare(int x, int y, int z) {
        for (int distance = 0; distance <= SPAWN_RADIUS; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                for (int dy = -distance; dy <= distance; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != distance || x + dx < 0 || y + dy < 0) continue;
                    var square = ServerMap.instance.getGridSquare(x + dx, y + dy, z);
                    if (square != null && square.TreatAsSolidFloor() && square.isFree(true) && !square.HasStairs()
                            && square.getMovingObjects().stream().noneMatch(IsoPlayer.class::isInstance)) {
                        return square;
                    }
                }
            }
        }
        return null;
    }

    private static void keepLoaded(int x, int y, int width) {
        // One native server cell ahead of postupdate; no client-specified area or world reference crosses the wire.
        ServerMap.instance.characterIn(x / 8, y / 8, width);
    }

    private static String meleeLoadout(IsoPlayer player) {
        var inventory = player.getInventory();
        var crowbar = inventory.getFirstTypeRecurse(CompanionStarterLoadout.CROWBAR);
        var selected = preferredMelee(player);
        String crowbarStatus = crowbar == null ? "missing" : crowbar.getContainer() != inventory ? "stowed"
                : crowbar instanceof HandWeapon weapon && !weapon.isRanged() && weapon.getCondition() > 0
                        && weapon.getMaxDamage() > 0 && weapon.getID() != 0 ? "usable" : "unusable";
        return "crowbar=" + crowbarStatus + " condition=" + (crowbar == null ? "-" : crowbar.getCondition())
                + " candidate=" + (selected == null ? "none" : selected.getFullType());
    }

    private static HandWeapon preferredMelee(IsoPlayer player) {
        // Match A-Life Weapons.bestMelee: choose the usable melee weapon with the highest max damage.
        var inventory = player.getInventory();
        var items = inventory.getItems();
        HandWeapon best = null;
        for (int index = 0; index < Math.min(items.size(), EQUIP_SCAN_LIMIT); index++) {
            if (items.get(index) instanceof HandWeapon weapon && weapon != player.bareHands && !weapon.isRanged()
                    && weapon.getContainer() == inventory && weapon.getCondition() > 0 && weapon.getID() != 0
                    && weapon.getMaxDamage() > 0 && (best == null || weapon.getMaxDamage() > best.getMaxDamage())) {
                best = weapon;
            }
        }
        return best;
    }

    private static ObservationWire.EquipCandidate equipCandidate(IsoPlayer player) {
        if (player.getPrimaryHandItem() instanceof HandWeapon current && current.isRanged()) return null;
        var inventory = player.getInventory();
        var items = inventory.getItems();
        for (int index = 0; index < Math.min(items.size(), EQUIP_SCAN_LIMIT); index++) {
            if (items.get(index) instanceof HandWeapon weapon && weapon.isRanged() && weapon.getID() > 0
                    && weapon.getContainer() == inventory && weapon.getCondition() > 0 && !weapon.isJammed()
                    && weapon.usesExternalMagazine() && weapon.isRoundChambered()) {
                return new ObservationWire.EquipCandidate(player.getID(), weapon.getID());
            }
        }
        return null;
    }

    private static ObservationWire.FirearmEquipment firearmEquipment(IsoPlayer player) {
        if (!(player.getPrimaryHandItem() instanceof HandWeapon weapon) || !weapon.isRanged()
                || weapon.getID() == 0 || player.getInventory().getItemWithID(weapon.getID()) != weapon) {
            return null;
        }
        String magazineType = weapon.getMagazineType();
        if (magazineType == null || magazineType.isBlank()) {
            return null;
        }
        try {
            byte[] weaponBytes = serializeEquipmentItem(weapon);
            InventoryItem magazine = weapon.getBestMagazine(player);
            byte[] magazineBytes = magazine != null && magazine.getID() != 0 && magazine.getID() != weapon.getID()
                    && player.getInventory().getItemWithID(magazine.getID()) == magazine
                    ? serializeEquipmentItem(magazine) : null;
            return new ObservationWire.FirearmEquipment(player.getID(), weaponBytes, magazineBytes);
        } catch (java.io.IOException | BufferOverflowException failure) {
            return null;
        }
    }

    private static byte[] serializeEquipmentItem(InventoryItem item) throws java.io.IOException {
        ByteBuffer buffer = ByteBuffer.allocate(FIREARM_ITEM_BUFFER_BYTES);
        item.saveWithSize(buffer, false);
        return java.util.Arrays.copyOf(buffer.array(), buffer.position());
    }

    private static void log(String event, CompanionListener.Session session, Wire.ActorBaseline baseline) {
        System.out.println(String.format(java.util.Locale.ROOT,
                "NPC_COMPANION_ACTOR_%s keyId=%s session=%s onlineId=%d x=%.2f y=%.2f z=%.0f",
                event, session.keyId(), session.id(), (int) baseline.onlineId(), baseline.x(), baseline.y(),
                baseline.z()));
    }
}
