package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.companion.FirearmWire;
import cloud.apocalipse.pz.companion.Wire;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.text.Normalizer;
import cloud.apocalipse.pz.agent.features.npc.state.*;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.core.network.ByteBufferWriter;
import zombie.core.properties.IsoPropertyType;
import zombie.debug.DebugLog;
import zombie.iso.IsoWorld;
import zombie.iso.IsoGridSquare;
import zombie.iso.objects.IsoDoor;
import zombie.network.GameServer;
import zombie.network.ServerMap;

/**
 * Server-thread lifecycle/native authority. Async mode runs only detached planning
 * on its worker; neither live-world adapters nor Lua are worker capabilities.
 */
public final class ServerHumanFactory {
    // Stock 42.22 clients require PlayerHit envelope IDs below 1024.
    // GameServer excludes the matching whole connection slots from login allocation.
    // Do not recycle IDs: the 256-ID process budget is separate from 64 active actors.
    static final int FIRST_ID = ServerHumanPresentationIds.FIRST_ID;
    static final int LAST_ID = ServerHumanPresentationIds.LAST_ID;
    static final int MAX_ACTIVE = 64;
    static final long UPDATE_NANOS = 500_000_000L;
    static final long BRAIN_UPDATE_NANOS = 100_000_000L;
    static final boolean ASYNC = Boolean.parseBoolean(AgentConfiguration.systemProperty(AgentConfiguration.NPC_ASYNC_PROPERTY, "true"));
    static final long CHECKPOINT_NANOS = Math.max(1000,Math.min(60000,
        AgentConfiguration.longProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_PERSISTENCE_CHECKPOINTMS,30000L)))*1_000_000L;
    private static volatile ServerHumanFactory INSTANCE;
    private final Map<String, HumanLifecycle> instances = new LinkedHashMap<>();
    private final Map<String, ServerHuman> humans = new LinkedHashMap<>();
    private final Map<Short, ServerHuman> byId = new HashMap<>();
    private final ServerHumanGroups groups=new ServerHumanGroups();
    private ServerHumanFurniture furniture;
    private final ServerHumanZombieVictims zombieVictims = new ServerHumanZombieVictims();
    private final cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld traversalWorld = new cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld();
    private final Set<String> reservedNames = new HashSet<>();
    private final Set<String> companionKeys = new HashSet<>();
    private volatile Thread owner;
    private boolean shutdownComplete;
    private final cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner planner;
    private boolean planningFailureHandled;
    private volatile boolean stopping;
    private boolean configured;
    private cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore store;
    private final Map<String,cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.State> checkpoints=new HashMap<>();
    private long nextCheckpoint;
    private boolean persistencePaused;
    private boolean configurationRejected;
    private final Set<String> retiredKeys=new HashSet<>();
    private record Respawn(String key,long at,String deathId) { }
    private final java.util.PriorityQueue<Respawn> respawns=new java.util.PriorityQueue<>(java.util.Comparator.comparingLong(Respawn::at));
    public synchronized void reputationPort(cloud.apocalipse.pz.agent.features.npc.death.HumanReputationPort port){requireOwner();ServerHumanDeaths.reputation=java.util.Objects.requireNonNull(port);}
    private static int nextId = FIRST_ID;
    private long nextUpdate;
    private long nextBrainUpdate;
    private long nextLightingUpdate;
    private boolean lampUnavailableLogged;
    private record PendingMutation(String key,int activation,long revision,HumanMutation mutation,
                                   java.util.concurrent.CompletableFuture<HumanStateStore.Result> result) { }
    private final java.util.concurrent.ArrayBlockingQueue<PendingMutation> mutations=new java.util.concurrent.ArrayBlockingQueue<>(1024);
    private volatile boolean acceptMutations;

    private ServerHumanFactory(cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner planner) { this.planner=planner; }
    static void startSession(cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner planner) {
        if(INSTANCE!=null&&!INSTANCE.shutdownComplete)throw new IllegalStateException("NPC previous session not cleaned");
        INSTANCE=new ServerHumanFactory(planner);
    }
    public static boolean ready(){var current=INSTANCE;return current!=null&&current.owner==Thread.currentThread()&&!current.stopping;}

    static ServerHumanFurniture furnitureOnOwner() {
        var current = INSTANCE;
        return current != null && current.owner == Thread.currentThread() ? current.furniture : null;
    }

    public static ServerHumanFactory getInstance() {
        if(INSTANCE==null)throw new IllegalStateException("NPC factory not initialized");
        return INSTANCE;
    }

    public record SimulationStatus(boolean asynchronous,boolean started,boolean failed,long ticks,long lastDurationNanos,long overruns) { }
    /** Lock-free diagnostics; counters describe the last completed worker tick. */
    public static SimulationStatus simulationStatus() {
        var status=NpcRuntime.status();
        return new SimulationStatus(ASYNC,status!=null&&status.started(),status!=null&&status.failed(),
            status==null?0:status.workerTicks(),status==null?0:status.workerLastDurationNanos(),status==null?0:status.workerOverruns());
    }

    /** Called by GameServer once per active tick, after world initialization. */
    public static void update() {
        if (INSTANCE==null||INSTANCE.stopping) return;
        if (NpcWorldAccess.currentWorld()==null) return;
        // Bootstrap/configuration and Lua API installation remain on the calling server thread.
        INSTANCE.serverMedicalTick(System.nanoTime());
        INSTANCE.tick(System.nanoTime());
        cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController.getInstance().install(INSTANCE.zombieVictims);
    }


    /** Medical native observations, inventory commits and action packets stay on the world thread. */
    private synchronized void serverMedicalTick(long now) {
        if(owner==null)return;
        if(Thread.currentThread()!=owner)throw new IllegalStateException("NPC medicine requires the registered server thread");
        groups.capture(now);
        for(var human:humans.values())if(human.healing!=null){
            try {human.healing.serverTick(now);}
            catch(RuntimeException failure){
                human.healing.close();human.activity.stop(now,human.actuator);
                try {human.healing.serverTick(now);}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}
                HumanLog.log(HumanLog.Level.ERROR,()->"NPC medicine stopped key="+human.definition.key()+"; issue="+failure);
            }
        }
    }

    private void planningFailed(Throwable failure,long now) {
        requireOwner();
        if(planningFailureHandled)return;
        planningFailureHandled=true;
        acceptMutations=false;
        rejectPending(HumanStateStore.Status.UNAVAILABLE);
        for(var human:humans.values()){
            ServerHumanDialogue.close(human,"planning_unavailable");ServerHumanTrading.close(human);
            human.activity.setBlocked(true,now,human.actuator);human.speech.cancel();
            ServerHumanTransport.movement(human);
        }
        DebugLog.log("[ApocBR][NPC] detached planning failed; restart required");
        failure.printStackTrace();
    }

    public static void shutdown() {
        if(INSTANCE==null||INSTANCE.shutdownComplete)return;
        INSTANCE.stopping=true;
        INSTANCE.planner.stop();

        synchronized(INSTANCE) {
            INSTANCE.acceptMutations=false;
            INSTANCE.rejectPending(HumanStateStore.Status.UNAVAILABLE);
            if(Thread.currentThread()!=INSTANCE.owner){
                DebugLog.log("[ApocBR][NPC] planner stopped off-owner; native teardown/checkpoint requires server shutdown phase");
                return;
            }
            var failures=new java.util.ArrayList<Throwable>();
            for(var human:INSTANCE.humans.values())cleanup(failures,human::stopActivities);
            for(var human:INSTANCE.humans.values())if(human.healing!=null)cleanup(failures,human.healing::close);
            cleanup(failures,()->INSTANCE.serverMedicalTick(System.nanoTime()));
            for(String key:INSTANCE.instances.keySet())cleanup(failures,()->INSTANCE.checkpoint(key,false));
            cleanup(failures,NpcZombieHooks::reset);
            cleanup(failures,NpcCombatHooks::reset);
            for(var human:INSTANCE.humans.values())cleanup(failures,()->INSTANCE.groups.remove(human));
            for(var human:INSTANCE.humans.values())cleanup(failures,human::dispose);
            INSTANCE.humans.clear();INSTANCE.byId.clear();
            INSTANCE.furniture=null;
            INSTANCE.shutdownComplete=true;
            if(!failures.isEmpty()){
                var failure=new IllegalStateException("NPC cleanup completed with failures",failures.getFirst());
                failures.stream().skip(1).forEach(failure::addSuppressed);throw failure;
            }
        }
    }

    private static void cleanup(java.util.List<Throwable> failures,Runnable action){
        try{action.run();}catch(RuntimeException|LinkageError failure){failures.add(failure);}
    }

    synchronized void tick(long now) {
        if(stopping)return;
        if (owner == null) {
            owner = Thread.currentThread(); planner.bindOwner(); ServerHumanPlayerAttacks.ready();
            if(!ASYNC)DebugLog.log("[ApocBR][NPC] simulation=sync; targetHz=10; thread="+owner.getName());
        }
        requireOwner();
        if (!humans.isEmpty() && now >= nextLightingUpdate) {
            nextLightingUpdate = now + UPDATE_NANOS;
            float hour = zombie.GameTime.getInstance().getTimeOfDay();
            for (var human : humans.values()) {
                if (human.light != null) human.light.tick(human.viewers, hour, now);
            }
        }
        HumanFloorPath.updateResultsIfPending();
        ServerHumanDialogue.install();
        ServerHumanSeatingCommands.install();
        if(planner.failure()!=null){planningFailed(planner.failure(),now);return;}
        if(configurationRejected)return;
        if(!configured) {
            if(cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.enabled()) {
                if(store==null)try {
                    store=cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.start(AgentConfiguration.systemProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_SERVERKEY,GameServer.serverName),
                        zombie.core.Core.gameSaveWorld(),ServerHumanDefinition.configuredGuide());
                } catch(RuntimeException failure) {
                    configurationRejected=true;
                    DebugLog.log("[ApocBR][ServerHumans] NPC persistence configuration rejected: "+failure.getClass().getSimpleName());return;
                }
                if(!store.healthy())return;
                var loaded=store.takeLoaded();
                if(loaded==null)return;
                try {
                    ServerHumanProfiles.registry().install(loaded.profiles(),true);
                    Set<String> names=new HashSet<>();
                    long activeCount=loaded.instances().stream().filter(r->!r.state().retired()&&r.activate()&&r.state().lifecycle()!=HumanLifecycle.State.DEAD).count();
                    if(activeCount>MAX_ACTIVE)throw new IllegalArgumentException("Too many active NPCs");
                    for(var restored:loaded.instances()) {
                        var state=restored.state();if(state.retired())continue;
                        ServerHumanProfiles.registry().require(state.definition().profileId());checkOnlineName(state.definition());
                        if(!names.add(canonicalName(state.definition().displayName())))throw new IllegalArgumentException("Conflicting NPC names");
                    }
                } catch(RuntimeException failure) {
                    configurationRejected=true;
                    DebugLog.log("[ApocBR][ServerHumans] NPC startup configuration rejected: "+failure.getClass().getSimpleName()+"; repair configuration and restart");return;
                }
                configured=true;
                for(var restored:loaded.instances()) {
                    var state=restored.state();if(state.retired()){retiredKeys.add(state.definition().key());reservedNames.add(canonicalName(state.definition().displayName()));continue;}
                    registerDormant(state.definition());
                    instances.get(state.definition().key()).restore(state.lifecycle(),state.activations(),state.profileRevision());
                    instances.get(state.definition().key()).physiology().restore(state.physiology());
                    instances.get(state.definition().key()).restoreDeath(state.death());
                    checkpoints.put(state.definition().key(),state);
                    if(restored.activate()&&state.lifecycle()==HumanLifecycle.State.DEAD)scheduleRespawn(state.definition().key());
                    if(restored.activate()&&state.lifecycle()!=HumanLifecycle.State.DEAD)try{activate(state.definition().key());}
                        catch(RuntimeException failure){DebugLog.log("[ApocBR][ServerHumans] NPC activation deferred key="+state.definition().key()+" issue="+failure.getClass().getSimpleName());}
                }
                DebugLog.log("[ApocBR][ServerHumans] PostgreSQL NPC state loaded instances="+instances.size());
            } else {
                configured=true;
                try {var guide=ServerHumanDefinition.configuredGuide();if(guide!=null)spawn(guide);}
                catch(RuntimeException failure){DebugLog.log("[ApocBR][ServerHumans] Guide startup failed: "+failure);}
            }
        }
        if(store!=null) {
            var profiles=store.takeProfiles();
            if(profiles!=null)try{ServerHumanProfiles.registry().install(profiles,false);}
                catch(RuntimeException failure){DebugLog.log("[ApocBR][ServerHumans] Rejected database profile batch: "+failure.getClass().getSimpleName());}
            if(!store.healthy()) {
                acceptMutations=false;
                rejectPending(HumanStateStore.Status.UNAVAILABLE);
                if(!persistencePaused)for(var human:humans.values()) {
                    ServerHumanDialogue.close(human,"persistence_unavailable");ServerHumanTrading.close(human);
                    human.activity.setBlocked(true,now,human.actuator);
                    human.speech.cancel();
                    ServerHumanTransport.movement(human);
                }
                persistencePaused=true;return;
            }
            if(persistencePaused)for(var human:humans.values())human.activity.setBlocked(false,now,human.actuator);
            persistencePaused=false;
        }
        if (now < nextBrainUpdate) return;
        nextBrainUpdate = now + BRAIN_UPDATE_NANOS;
        planner.beginServerTick();
        respawnDue(System.currentTimeMillis());
        acceptMutations=true;
        for(int count=0;count<128;count++){
            var command=mutations.poll();if(command==null)break;
            command.result().complete(mutate(command.key(),command.activation(),command.revision(),command.mutation()));
        }
        boolean heartbeat = now >= nextUpdate;
        groups.update(now);
        if(furniture!=null)furniture.capture(now,IsoWorld.instance.currentCell,GameServer.Players);
        if (heartbeat) nextUpdate = now + UPDATE_NANOS;
        java.util.List<String> dead = null;
        for (ServerHuman human : humans.values()) {
            ServerHumanMovement.Presentation previousMotion = human.movement.presentation();
            if(human.player.isDead())human.state.dispatch(new HumanMutation.Kill());
            if (human.runsServerNpcRules) human.physiology.update(now);
            human.biteReaction.expire(human.player,human.state.snapshot().dead(),now);
            human.movement.recoverRestoredFloor(now);
            if(human.seating!=null)human.seating.tick(now);
            var inputs=human.movement.inputs();
            human.movement.derivedConditions(HumanConditionCalculator.movement(human.state.snapshot(),inputs.context(),inputs.effects(),human.healing!=null&&human.healing.recovering()));
            if (human.state.snapshot().dead()) {
                if (dead == null) dead = new java.util.ArrayList<>();
                dead.add(human.definition.key());
                continue;
            }
            human.perception.update(now);
            // Forget disconnected/replaced connection instances; do not retain them forever.
            Iterator<UdpConnection> iterator = human.viewers.iterator();
            while (iterator.hasNext()) {
                UdpConnection connection = iterator.next();
                if (!GameServer.udpEngine.connections.contains(connection) || !connection.isFullyConnected()) {
                    iterator.remove();
                    human.movementPresentation.remove(connection);
                    human.equipmentPresentation.remove(connection);
                    if (human.light != null) human.light.forget(connection);
                }
            }
            for (UdpConnection connection : GameServer.udpEngine.connections) {
                if (!human.isRelevant(connection)) continue;
                if (!human.viewers.contains(connection)) ServerHumanTransport.announce(human, connection);
            }
            float previousDirection = human.player.getDirectionAngleRadians();
            ServerHumanTrading.update(human, now);
            ServerHumanDialogue.update(human, now);
            if (human.runsServerNpcRules) human.activity.update(now, human.actuator::observe, human.actuator,human.state.snapshot());
            human.movement.updateStairRecovery(now);
            human.speech.update(now);
            human.actuator.updateCorpseDrag(now);
            human.movement.refresh(now);
            // Moving actors publish each actual simulation tick: clipped prediction can
            // expire before the idle heartbeat. Do not queue or replay missed updates.
            boolean turned = Float.compare(previousDirection, human.player.getDirectionAngleRadians()) != 0;
            if (companionKeys.contains(human.definition.key())) {
                if (human.movement.updateCompanionStairs(now)) {
                    ServerHumanTransport.movement(human);
                    continue;
                }
                // Accepted companion steps publish immediately. Repeating the same predicted
                // position on the brain tick resets observers' interpolation backwards.
                if (human.movement.expireCompanionMovement(now) || heartbeat && !human.movement.moving()) {
                    ServerHumanTransport.movement(human);
                }
            } else if (shouldPublishMotion(heartbeat, turned, previousMotion, human.movement.presentation())) {
                ServerHumanTransport.movement(human);
            }
        }
        if (dead != null) for (String key : dead) markDead(key);
        if(store!=null&&now>=nextCheckpoint){nextCheckpoint=now+CHECKPOINT_NANOS;for(String key:instances.keySet())checkpoint(key,false);}
    }

    static boolean shouldPublishMotion(boolean heartbeat, boolean turned,
            ServerHumanMovement.Presentation previous, ServerHumanMovement.Presentation current) {
        return heartbeat || turned || current.gait() != ServerHumanMovement.Gait.IDLE || !previous.equals(current);
    }

    /** Register logical state independently of a live presentation. Simulation thread only. */
    public synchronized void registerDormant(ServerHumanDefinition definition) {
        requireOwner();
        ServerHumanProfiles.registry().require(definition.profileId());
        if(instances.size()+retiredKeys.size()>=256)throw new IllegalStateException("NPC logical instance limit reached");
        if(retiredKeys.contains(definition.key()))throw new IllegalArgumentException("NPC key permanently retired");
        if (instances.containsKey(definition.key())) throw new IllegalArgumentException("Duplicate human key: " + definition.key());
        String name = canonicalName(definition.displayName());
        if (reservedNames.contains(name)) throw new IllegalArgumentException("Human username already used in this server process");
        checkOnlineName(definition);
        instances.put(definition.key(),new HumanLifecycle(definition,this::requireOwner));
        reservedNames.add(name);
    }

    /** Compatibility spawn creates a logical instance and activates it immediately. */
    public synchronized short spawn(ServerHumanDefinition definition) {
        registerDormant(definition);
        return activate(definition.key());
    }

    /** An authenticated connection owns this presentation for one lease. No NPC profile is saved. */
    public synchronized short spawnCompanion(ServerHumanDefinition definition, zombie.iso.IsoGridSquare square) {
        return spawnCompanion(definition, square, null, false);
    }

    public synchronized short spawnCompanion(ServerHumanDefinition definition, IsoGridSquare square,
                                              IsoPlayer restored, boolean playerAccount) {
        return spawnCompanion(definition, square, restored, playerAccount, false);
    }

    public synchronized short spawnCompanion(ServerHumanDefinition definition, IsoGridSquare square,
                                              IsoPlayer restored, boolean playerAccount, boolean alifeControlled) {
        requireOwner();
        if (square == null || square.getX() != (int) definition.x() || square.getY() != (int) definition.y()
                || square.getZ() != definition.z() || !square.isFree(true) || !square.TreatAsSolidFloor()) {
            throw new IllegalArgumentException("Companion spawn square is unavailable");
        }
        String key = definition.key();
        registerDormant(definition);
        companionKeys.add(key);
        try {
            short id = activate(key, false, System.currentTimeMillis(), restored, playerAccount, alifeControlled);
            ServerHuman human = humans.get(key);
            // A companion has no Steam account or UDP slot. Use the native remote player codec.
            human.player.setSteamID(0);
            human.player.setCurrentSquare(square);
            square.getMovingObjects().add(human.player);
            return id;
        } catch (RuntimeException | LinkageError failure) {
            short id = humans.containsKey(key) ? humans.get(key).player.getOnlineID() : -1;
            cleanupCompanion(key, id);
            throw failure;
        }
    }

    public synchronized boolean hasCompanion(String key, short onlineId) {
        requireOwner();
        var human = humans.get(key);
        return companionKeys.contains(key) && human != null && human.player.getOnlineID() == onlineId;
    }

    /** The companion world adapter borrows the body only on the simulation owner. */
    public synchronized IsoPlayer companionPlayer(String key, short onlineId) {
        return hasCompanion(key, onlineId) ? humans.get(key).player : null;
    }

    public synchronized boolean companionStairs(String key, short id, int x, int y, int z,
            int dx, int dy, boolean up, java.util.Set<Wire.ChunkPosition> streamed, long now) {
        if (!hasCompanion(key, id) || z < -32 || z >= 31 || !(dx == -1 && dy == 0 || dx == 0 && dy == -1)) return false;
        var human = humans.get(key);
        var actor = human.player;
        if (actor.isDead() || actor.isAsleep() || actor.isOnFloor() || actor.getVehicle() != null
                || Math.abs((long)x - actor.getXi()) > 4 || Math.abs((long)y - actor.getYi()) > 4) return false;
        var flight = new HumanStairFlight(new cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point(x, y, z), dx, dy);
        var scope = java.util.Set.copyOf(streamed);
        for (int index = 0; index <= 4; index++) {
            var point = flight.point(index);
            if (!scope.contains(Wire.ChunkPosition.at(point.x(), point.y()))
                    || flight.square(actor.getCell(), index) == null) return false;
        }
        return human.movement.beginCompanionStairs(flight, up,
                point -> scope.contains(Wire.ChunkPosition.at(point.x(), point.y())), now);
    }

    public synchronized void cancelCompanionStairs(String key, short id, long now) {
        if (hasCompanion(key, id)) humans.get(key).movement.cancelCompanionStairs(now);
    }

    public synchronized cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point[] companionStairLandings(
            String key, short id) {
        return hasCompanion(key, id) ? humans.get(key).movement.companionStairLandings() : null;
    }

    public synchronized void companionVehicleSeat(String key, short onlineId, zombie.vehicles.BaseVehicle car,
                                                   int seat, boolean entering) {
        requireOwner();
        if (!hasCompanion(key, onlineId)) return;
        var human = humans.get(key);
        for (var viewer : human.viewers) ServerHumanTransport.vehicleSeat(human, viewer, car, seat, entering);
        ServerHumanTransport.movement(human);
    }

    public synchronized boolean companionActionStationary(String key, short onlineId, int actorInstance) {
        if (!hasCompanion(key, onlineId)) return false;
        var human = humans.get(key);
        var player = human.player;
        return player.getID() == actorInstance && !player.isDead() && !player.isAsleep()
                && !player.isOnFloor() && player.getCurrentSquare() != null
                && player.getVehicle() == null && !human.state.snapshot().dead() && human.movement.stationary();
    }

    public synchronized boolean equipCompanionWeapon(String key, short onlineId, int actorInstance, int weaponId) {
        if (!companionActionStationary(key, onlineId, actorInstance)) return false;
        var human = humans.get(key);
        if (!human.inventory.equipOwnedWeapon(weaponId)) return false;
        ServerHumanTransport.aim(human, false);
        return true;
    }

    public synchronized void publishCompanionEquipment(String key, short onlineId) {
        if (!hasCompanion(key, onlineId)) return;
        ServerHumanTransport.equipment(humans.get(key));
    }

    public synchronized void presentCompanionReload(String key, short onlineId, boolean playing) {
        if (!hasCompanion(key, onlineId)) return;
        ServerHumanTransport.reload(humans.get(key), playing);
    }

    /** Resolves only identity-based melee intents against an uncontested server-owned zombie. */
    public synchronized boolean meleeCompanion(String key, cloud.apocalipse.pz.companion.MeleeWire.Request request, long now) {
        if (!hasCompanion(key, request.actorId())) return false;
        var human = humans.get(key);
        var actor = human.player;
        if (actor.getID() != request.actorInstance() || actor.isDead() || actor.isAsleep() || actor.isOnFloor()
                || human.state.snapshot().dead() || actor.isStaggerBack() || actor.hasHitReaction() || !human.motionAllowed()
                || !human.movement.stationary() || actor.getCurrentSquare() == null) return false;
        var weapon = request.shove() ? actor.bareHands
                : actor.getPrimaryHandItem() instanceof zombie.inventory.types.HandWeapon held ? held : null;
        if (weapon == null || !request.shove() && (weapon.getID() != request.weaponId()
                || weapon.getCondition() <= 0 || weapon.isRanged()
                || actor.getInventory().getItemWithID(request.weaponId()) != weapon)) return false;
        var map = zombie.network.ServerMap.instance;
        var target = map == null ? null : map.zombieMap.get(request.zombieId());
        if (target == null || target.getOnlineID() != request.zombieId() || target.getID() != request.zombieInstance()
                || target.isDead() || !(target.getHealth() > 0) || target.getCurrentSquare() == null
                || actor.getZi() != target.getZi()) return false;
        double distance = Math.hypot(actor.getX() - target.getX(), actor.getY() - target.getY());
        float range = request.shove() ? .85f : weapon.getMaxRange(actor);
        if (request.shove() && target.isOnFloor()) return false;
        if (!Float.isFinite(range) || !(distance <= Math.min(range, 3.F))
                || !ServerHumanAttackLine.clear(human, target, actor.getX(), actor.getY(), false)) return false;
        var los = zombie.iso.LosUtil.lineClear(actor.getCell(), actor.getXi(), actor.getYi(), actor.getZi(),
                target.getXi(), target.getYi(), target.getZi(), false);
        if (los == zombie.iso.LosUtil.TestResults.Blocked || los == zombie.iso.LosUtil.TestResults.ClearThroughClosedDoor) return false;
        if (!cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies
                .prepareCompanionMelee(target, actor, request.shove())) return false;
        if (request.shove()) {
            ServerHumanCombatNetwork.resolveOwnedShove(human, target, request.operation(), now);
            cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController.getInstance().hit(target);
        } else {
            actor.setUseHandWeapon(weapon);
            ServerHumanCombatNetwork.resolveOwnedAttack(human, weapon, target, target.isOnFloor(), request.operation(), 1,
                    now, ignored -> false);
        }
        cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies.recordCompanionMelee(target, actor, now);
        return true;
    }

    public synchronized void clearCompanionAim(String key, short actorId) {
        requireOwner();
        if (hasCompanion(key, actorId)) ServerHumanTransport.aim(humans.get(key), false);
    }

    public synchronized FirearmWire.Status firearmCompanion(String key, FirearmWire.Request request, long now,
            java.util.function.LongPredicate fireAttemptAllowed) {
        requireOwner();
        if (request == null || fireAttemptAllowed == null || !hasCompanion(key, request.actorId())) {
            return FirearmWire.Status.REJECTED;
        }
        var human = humans.get(key);
        var actor = human.player;
        if (actor.getOnlineID() != request.actorId() || actor.getID() != request.actorInstance()
                || actor.isDead() || actor.isAsleep() || actor.isOnFloor()
                || human.state.snapshot().dead() || human.movement.traversing() || actor.getCurrentSquare() == null) {
            return FirearmWire.Status.REJECTED;
        }
        if (!(actor.getPrimaryHandItem() instanceof zombie.inventory.types.HandWeapon weapon)
                || weapon.getID() != request.weaponId() || weapon.getCondition() <= 0 || !weapon.isRanged()
                || actor.getInventory().getItemWithID(request.weaponId()) != weapon) {
            return FirearmWire.Status.REJECTED;
        }
        var map = zombie.network.ServerMap.instance;
        var target = map == null ? null : map.zombieMap.get(request.targetId());
        if (target == null || target.getOnlineID() != request.targetId()
                || target.getID() != request.targetInstance() || target.isDead() || !(target.getHealth() > 0)
                || target.getCurrentSquare() == null || actor.getZi() != target.getZi()
                || !cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies.canStrikeServerOwned(target)) {
            return FirearmWire.Status.REJECTED;
        }
        double dx = target.getX() - actor.getX();
        double dy = target.getY() - actor.getY();
        double distance = Math.hypot(dx, dy);
        float range = weapon.getMaxRange(actor);
        if (!Double.isFinite(distance) || !Float.isFinite(range) || distance > Math.min(range, 12.0)
                || !ServerHumanAttackLine.clear(human, target, actor.getX(), actor.getY(), true)) {
            return FirearmWire.Status.REJECTED;
        }
        var los = zombie.iso.LosUtil.lineClear(actor.getCell(), actor.getXi(), actor.getYi(), actor.getZi(),
                target.getXi(), target.getYi(), target.getZi(), false);
        if (los == zombie.iso.LosUtil.TestResults.Blocked
                || los == zombie.iso.LosUtil.TestResults.ClearThroughClosedDoor) {
            return FirearmWire.Status.REJECTED;
        }
        if (request.kind() == FirearmWire.Kind.AIM) {
            actor.setDirectionAngle((float) Math.toDegrees(Math.atan2(dy, dx)));
            ServerHumanTransport.aim(human, true);
            ServerHumanTransport.movement(human);
            return FirearmWire.Status.RESOLVED;
        }
        if (request.kind() != FirearmWire.Kind.FIRE) return FirearmWire.Status.REJECTED;
        var forward = actor.getForwardDirection();
        double alignment = forward.x * dx / distance + forward.y * dy / distance;
        if (!Double.isFinite(alignment) || alignment < 0.95) return FirearmWire.Status.REJECTED;
        if (!weapon.isRoundChambered()) return FirearmWire.Status.EMPTY;
        if (weapon.isJammed() || !fireAttemptAllowed.test(now)) return FirearmWire.Status.REJECTED;
        if (!human.inventory.spendRound(request.weaponId())) return FirearmWire.Status.REJECTED;
        ServerHumanTransport.aim(human, true);
        actor.setUseHandWeapon(weapon);
        var outcome = ServerHumanCombatNetwork.resolveOwnedAttack(human, weapon, target, target.isOnFloor(),
                request.operation(), 1, now,
                ranged -> zombie.core.random.Rand.Next(100) < Math.clamp(ranged.getHitChance(), 0, 100));
        return outcome == ServerHumanCombatNetwork.AttackOutcome.HIT
                ? FirearmWire.Status.HIT : FirearmWire.Status.MISS;
    }

    public synchronized String huntCompanion(String key, short actorId, zombie.characters.animals.IsoAnimal target,
                                               zombie.inventory.types.HandWeapon weapon) {
        requireOwner();
        if (!hasCompanion(key, actorId)) return "failed";
        var human = humans.get(key);
        var actor = human.player;
        if (!companionActionStationary(key, actorId, actor.getID()) || target.isDead()
                || target.getCurrentSquare() == null || target.getZi() != actor.getZi()
                || actor.getPrimaryHandItem() != weapon || weapon.isJammed() || weapon.getCondition() <= 0
                || !weapon.isRanged() || !weapon.isRoundChambered()
                || actor.getInventory().getItemWithID(weapon.getID()) != weapon) return "failed";
        double dx = target.getX() - actor.getX(), dy = target.getY() - actor.getY();
        double distance = Math.hypot(dx, dy);
        float reach = weapon.getMaxRange(actor);
        if (!Double.isFinite(distance) || !Float.isFinite(reach) || distance > Math.min(reach, 12)
                || !ServerHumanAttackLine.clear(human, target, actor.getX(), actor.getY(), true)
                || !human.inventory.spendRound(weapon.getID())) return "failed";
        actor.setDirectionAngle((float) Math.toDegrees(Math.atan2(dy, dx)));
        ServerHumanTransport.movement(human);
        zombie.WorldSoundManager.instance.addSound(actor, actor.getXi(), actor.getYi(), actor.getZi(),
                weapon.getSoundRadius(), weapon.getSoundVolume());
        if (zombie.core.random.Rand.Next(100) >= Math.clamp(weapon.getHitChance(), 0, 100)) return "miss";
        target.hitConsequences(weapon, actor, false, weapon.getMaxDamage(), false);
        return "hit";
    }

    public synchronized void companionTracked(String key, short onlineId) {
        if (!hasCompanion(key, onlineId)) throw new IllegalStateException("Companion lease changed");
        humans.get(key).trackedPlayerAccount = true;
    }

    public synchronized Wire.Gait companionGait(String key, short onlineId) {
        return hasCompanion(key, onlineId) ? humans.get(key).movement.companionGait() : Wire.Gait.IDLE;
    }

    public static boolean isActiveNpcBody(IsoPlayer player) {
        var human = tradingHuman(player.getOnlineID());
        return human != null && human.player == player;
    }

    public synchronized Wire.MovementResult moveCompanion(String key, Wire.MovementRequest request, boolean inView,
                                                          boolean alife, long now)
            throws java.io.IOException {
        requireOwner();
        if (!hasCompanion(key, request.actorId())) throw new java.io.IOException("Movement has no active actor lease");
        var human = humans.get(key);
        boolean accepted = human.movement.companionStep(request, inView, alife, now);
        if (accepted && companionKeys.contains(key)) ServerHumanTransport.aim(human, false);
        ServerHumanTransport.movement(human);
        var player = human.player;
        return new Wire.MovementResult(request.actorId(), accepted ? Wire.MovementStatus.ACCEPTED : Wire.MovementStatus.CORRECTED,
                player.getX(), player.getY(), player.getZ());
    }

    public synchronized byte[] operateCompanionDoor(String key, Wire.DoorRequest request) throws java.io.IOException {
        requireOwner();
        if (!hasCompanion(key, request.actorId())) throw new java.io.IOException("Door action has no active actor lease");
        var human = humans.get(key);
        var player = human.player;
        var square = ServerMap.instance.getGridSquare(request.x(), request.y(), request.z());
        if (player.isDead() || !human.motionAllowed() || square == null || request.index() >= square.getObjects().size()
                || !(square.getObjects().get(request.index()) instanceof IsoDoor door)
                || door.getSquare() != square || door.getSprite() == null || door.getSprite().getID() != request.spriteId()
                || door.isOpen() == request.open() || door.isBarricaded()) return new byte[0];
        var properties = door.getSprite().getProperties();
        var side = player.getCurrentSquare();
        if (side == null || door.getOppositeSquare() == null || side != square && side != door.getOppositeSquare()
                || properties.has(IsoPropertyType.DOUBLE_DOOR) || properties.has(IsoPropertyType.GARAGE_DOOR)
                || door.isObstructed() || request.open() && !door.couldBeOpen(player)) return new byte[0];

        // This is the native ISOpenCloseDoor.complete effect, including collision and observer sync.
        door.ToggleDoor(player);
        if (door.isOpen() != request.open()) return new byte[0];
        var state = java.nio.ByteBuffer.allocate(Wire.DOOR_STATE_BYTES);
        door.syncIsoObjectSend(new ByteBufferWriter(state));
        System.out.printf("NPC_COMPANION_DOOR_APPLIED actor=%d door=%d %d %d %d open=%s%n",
                request.actorId(), request.x(), request.y(), request.z(), request.index(), door.isOpen());
        return state.array();
    }

    public synchronized int saveCompanionProfile(String key, short onlineId, java.nio.ByteBuffer output)
            throws java.io.IOException {
        requireOwner();
        if (!hasCompanion(key, onlineId)) throw new java.io.IOException("Companion profile lease is unavailable");
        var player = humans.get(key).player;
        player.save(output);
        return player.bareHands.getID();
    }

    public synchronized void removeCompanion(String key, short onlineId) {
        requireOwner();
        if (hasCompanion(key, onlineId)) retire(key, false);
    }

    public synchronized short activate(String key) {
        return activate(key,false,System.currentTimeMillis());
    }
    private short activate(String key,boolean respawn,long epochMs) {
        return activate(key, respawn, epochMs, null, false, false);
    }

    private short activate(String key, boolean respawn, long epochMs, IsoPlayer restoredPlayer, boolean playerAccount,
                           boolean alifeControlled) {
        requireOwner();
        if(configurationRejected||!companionKeys.contains(key)&&cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.enabled()
                &&(!configured||store==null||!store.healthy()))throw new IllegalStateException("NPC persistence not ready");
        if(humans.size()>=MAX_ACTIVE)throw new IllegalStateException("Active NPC limit reached");
        HumanLifecycle instance = instances.get(key);
        if (instance == null) throw new IllegalArgumentException("Unknown human key: " + key);
        ServerHumanDefinition definition = instance.definition();
        ServerHumanProfiles.registry().require(definition.profileId());
        checkOnlineName(definition);
        if(respawn)instance.respawning(epochMs);else instance.spawning();
        try {
            short id = allocateId();
            if(instance.physiology().snapshot().dead())throw new IllegalStateException("Dead NPC physical state cannot activate");
            ServerHuman human = new ServerHuman(definition,id,IsoWorld.instance.currentCell,instance.physiology(),
                    traversalWorld,restoredPlayer,playerAccount,alifeControlled);
            if (!playerAccount && human.light == null && !lampUnavailableLogged) {
                lampUnavailableLogged = true;
                DebugLog.log("[ApocBR][NPC] Chest lamp unavailable; check the ApocBRNpcLighting mod and chest attachment slots");
            }
            try{human.attachPlanning(planner);}catch(RuntimeException failure){human.dispose();throw failure;}
            try{groups.register(human);}catch(RuntimeException failure){human.dispose();throw failure;}
            var restored=checkpoints.get(key);
            if(restored!=null&&!respawn){
                human.player.setX(restored.x());human.player.setY(restored.y());human.player.setZ(restored.z());
                human.player.realx=restored.x();human.player.realy=restored.y();human.player.realz=restored.z();
                human.rememberPost();
                human.movement.checkRestoredFloor();
            }
            try{
                if(furniture==null)furniture=new ServerHumanFurniture();
                human.attachFurniture(furniture);
                if(restored!=null&&!respawn)human.restoreSeatingPosition();
            }catch(RuntimeException failure){groups.remove(human);human.dispose();throw failure;}
            humans.put(key,human); byId.put(id,human); instance.active(human.profile.revision());
            checkpoint(key,false);
            DebugLog.log("[ApocBR][ServerHumans] Spawned key=" + key + " profile=" + definition.profileId()
                + " id=" + id + " at=" + definition.x() + "," + definition.y() + "," + definition.z());
            ServerHumanDialogue.rosterChanged();
            return id;
        } catch (RuntimeException failure) {
            if (instance.state() == HumanLifecycle.State.SPAWNING) instance.spawnFailed();
            throw failure;
        }
    }

    private void checkOnlineName(ServerHumanDefinition definition) {
        String name = canonicalName(definition.displayName());
        for (zombie.characters.IsoPlayer player : GameServer.IDToPlayerMap.values()) {
            if (player.getUsername() != null && canonicalName(player.getUsername()).equals(name))
                throw new IllegalArgumentException("Human username conflicts with an online player");
        }
    }

    public synchronized HumanLifecycle.Snapshot lifecycle(String key) {
        requireOwner();
        HumanLifecycle instance = instances.get(key);
        return instance == null ? null : instance.snapshot();
    }

    public synchronized boolean deactivate(String key) { return retire(key,false); }
    public synchronized boolean markDead(String key) { return retire(key,true); }
    private boolean retire(String key, boolean death) {
        requireOwner();
        if (companionKeys.contains(key)) {
            var human = humans.get(key);
            cleanupCompanion(key, human == null ? -1 : human.player.getOnlineID());
            return human != null;
        }
        ServerHuman human = humans.remove(key);
        if (human == null) return false;
        groups.remove(human);
        byId.remove(human.player.getOnlineID());
        if (death) {instances.get(key).physiology().dispatch(new HumanMutation.Kill());instances.get(key).dead();}
        else instances.get(key).dormant();
        checkpoint(key,false,human);
        if(death){
            scheduleRespawn(key);
            try{ServerHumanDeaths.died(human,instances.get(key));}
            catch(RuntimeException failure){HumanLog.log(HumanLog.Level.ERROR,()->"NPC death effects failed key="+key+"; issue="+failure.getClass().getSimpleName());}
        }
        human.dispose();
        ServerHumanDialogue.rosterChanged();
        return true;
    }

    /** Permanent administrative removal; dormancy uses deactivate instead. */
    public synchronized boolean remove(String key) {
        requireOwner();
        if (companionKeys.contains(key)) return retire(key, false);
        if (!instances.containsKey(key)) return false;
        deactivate(key);
        checkpoint(key,true);
        instances.remove(key);retiredKeys.add(key);
        return true;
    }

    private void cleanupCompanion(String key, short onlineId) {
        var human = humans.remove(key);
        var logical = instances.remove(key);
        companionKeys.remove(key);
        if (logical != null) reservedNames.remove(canonicalName(logical.definition().displayName()));
        if (human == null) return;
        byId.remove(onlineId);
        ServerHumanTransport.aim(human, false);
        try {
            groups.remove(human);
        } finally {
            human.dispose();
        }
        ServerHumanDialogue.rosterChanged();
    }

    private void checkpoint(String key,boolean retired){checkpoint(key,retired,humans.get(key));}
    private void checkpoint(String key,boolean retired,ServerHuman human) {
        if(store==null || companionKeys.contains(key))return;
        var logical=instances.get(key);var d=logical.definition();var old=checkpoints.get(key);
        float x=human!=null?human.player.getX():old!=null?old.x():d.x();
        float y=human!=null?human.player.getY():old!=null?old.y():d.y();
        int z=human!=null?human.player.getZi():old!=null?old.z():d.z();
        if (human!=null && !logical.physiology().snapshot().dead()) {
            var safe=human.movement.stairCheckpoint();
            if (safe!=null) { x=safe.x()+.5f; y=safe.y()+.5f; z=safe.z(); }
        }
        if(human!=null&&human.seating!=null&&!logical.physiology().snapshot().dead()){
            var safe=human.seating.checkpoint();if(safe!=null){x=safe.x();y=safe.y();z=safe.z();}
        }
        long revision=old==null?1:old.revision();
        var state=new cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.State(d,logical.state(),logical.activations(),logical.snapshot().profileRevision(),x,y,z,revision,retired,logical.physiology().snapshot(),logical.death());
        if(old!=null&&old.equals(state))return;
        state=new cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore.State(d,state.lifecycle(),state.activations(),state.profileRevision(),x,y,z,revision+1,retired,state.physiology(),state.death());
        store.offer(state);checkpoints.put(key,state);
        HumanLog.checkpoint(old,state);
    }

    private void scheduleRespawn(String key){
        var logical=instances.get(key);if(logical.definition().deathPolicy().enabled()&&logical.death().respawnAtMs()>0)
            respawns.add(new Respawn(key,logical.death().respawnAtMs(),logical.death().deathId()));
    }
    private void respawnDue(long now){
        for(int budget=0;budget<8&&!respawns.isEmpty()&&respawns.peek().at()<=now;budget++){
            var ticket=respawns.remove();var logical=instances.get(ticket.key());
            if(logical==null||logical.state()!=HumanLifecycle.State.DEAD||!logical.death().deathId().equals(ticket.deathId())||!logical.definition().deathPolicy().enabled())continue;
            var d=logical.definition();
            if(humans.size()>=MAX_ACTIVE||IsoWorld.instance.currentCell.getGridSquare((int)Math.floor(d.x()),(int)Math.floor(d.y()),d.z())==null){
                respawns.add(new Respawn(ticket.key(),now+1000,ticket.deathId()));continue;
            }
            try{activate(ticket.key(),true,now);}
            catch(RuntimeException failure){
                respawns.add(new Respawn(ticket.key(),now+1000,ticket.deathId()));
                HumanLog.log(HumanLog.Level.ERROR,()->"NPC respawn deferred key="+ticket.key()+"; issue="+failure.getClass().getSimpleName());
            }
        }
    }

    /** Fallback for vanilla clients discovering/reloading an unknown remote-player ID. */
    public static boolean handleDataRequest(short onlineId, UdpConnection connection) {
        synchronized(INSTANCE){return INSTANCE.dataRequest(onlineId,connection);}
    }
    private boolean dataRequest(short onlineId,UdpConnection connection) {
        if (!GameServer.server || INSTANCE.owner == null) return false;
        INSTANCE.requireOwner();
        ServerHuman human = INSTANCE.byId.get(onlineId);
        if (human == null) return false;
        if (connection != null && human.isRelevant(connection)) {
            ServerHumanTransport.announce(human, connection);
            ServerHumanTransport.idle(human, connection);
        }
        return true;
    }

    private short allocateId() {
        // Do not recycle IDs during a process lifetime: delayed client packets may
        // still refer to a removed actor. A later transport can add generations.
        while (nextId <= LAST_ID) {
            short id = (short)nextId++;
            if (!GameServer.IDToPlayerMap.containsKey(id) && !GameServer.IDToAddressMap.containsKey(id)) return id;
        }
        throw new IllegalStateException("Server-human presentation ID range exhausted; restart required");
    }

    static java.util.Collection<ServerHuman> dialogueHumans() {
        synchronized(INSTANCE){return INSTANCE.dialogueSnapshot();}
    }
    private java.util.Collection<ServerHuman> dialogueSnapshot() {
        INSTANCE.requireOwner();
        return java.util.List.copyOf(INSTANCE.humans.values());
    }

    static java.util.Collection<ServerHuman> activeZombieVictims() {
        synchronized(INSTANCE){return INSTANCE.zombieSnapshot();}
    }
    private java.util.Collection<ServerHuman> zombieSnapshot() {
        if (INSTANCE.owner == null || !INSTANCE.acceptMutations || INSTANCE.persistencePaused) return java.util.List.of();
        INSTANCE.requireOwner();
        return java.util.List.copyOf(INSTANCE.humans.values());
    }

    static ServerHuman activeZombieVictim(short id) {
        synchronized(INSTANCE){return INSTANCE.zombieVictim(id);}
    }
    private ServerHuman zombieVictim(short id) {
        if (INSTANCE.owner == null || !INSTANCE.acceptMutations || INSTANCE.persistencePaused) return null;
        INSTANCE.requireOwner();
        return INSTANCE.byId.get(id);
    }

    /** Trusted simulation-thread entry point. Network adapters must validate sender/target before calling. */
    public synchronized HumanStateStore.Result mutate(String key,int activation,long expectedRevision,HumanMutation mutation){
        requireOwner();java.util.Objects.requireNonNull(mutation);
        var logical=instances.get(key);
        if(logical==null||logical.state()!=HumanLifecycle.State.ACTIVE)return new HumanStateStore.Result(HumanStateStore.Status.INACTIVE,null);
        var state=logical.physiology().snapshot();
        if(!acceptMutations)return new HumanStateStore.Result(HumanStateStore.Status.UNAVAILABLE,state);
        if(logical.snapshot().activations()!=activation)return new HumanStateStore.Result(HumanStateStore.Status.STALE_ACTIVATION,state);
        return logical.physiology().dispatch(expectedRevision,mutation);
    }

    /** Bounded inbox for trusted off-thread producers; acknowledgement is in-memory, not crash durability. */
    public java.util.concurrent.CompletableFuture<HumanStateStore.Result> submitMutation(String key,int activation,long revision,HumanMutation mutation){
        java.util.Objects.requireNonNull(mutation);
        if(key==null||key.isBlank()||key.length()>128)throw new IllegalArgumentException("Invalid NPC key");
        var result=new java.util.concurrent.CompletableFuture<HumanStateStore.Result>();
        if(!acceptMutations)result.complete(new HumanStateStore.Result(HumanStateStore.Status.UNAVAILABLE,null));
        else {
            var pending=new PendingMutation(key,activation,revision,mutation,result);
            if(!mutations.offer(pending))result.complete(new HumanStateStore.Result(HumanStateStore.Status.QUEUE_FULL,null));
            else if(!acceptMutations&&mutations.remove(pending))result.complete(new HumanStateStore.Result(HumanStateStore.Status.UNAVAILABLE,null));
        }
        return result;
    }
    private void rejectPending(HumanStateStore.Status status){
        for(int i=0;i<1024;i++){var command=mutations.poll();if(command==null)break;command.result().complete(new HumanStateStore.Result(status,null));}
    }
    public synchronized HumanState state(String key){requireOwner();var logical=instances.get(key);return logical==null?null:logical.physiology().snapshot();}
    /** Latest immutable sensor sample; reading does not scan or change contact memory. */
    public synchronized cloud.apocalipse.pz.agent.features.npc.brain.HumanSenses.Frame perception(String key){
        requireOwner();var human=humans.get(key);return human==null?null:human.perception.snapshot();
    }
    /** Latest detached furniture capture; never scans or exposes native bindings. */
    public synchronized cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Frame furniturePerception(String key){
        requireOwner();var human=humans.get(key);return human==null?null:human.furnitureSnapshot();
    }
    /** Trusted server/Lua command. Accepted means queued under exclusive activity ownership. */
    public synchronized boolean sitAt(String key,int x,int y,int z,String side,long durationMs){
        requireOwner();var human=humans.get(key);
        if(human==null||side==null||!java.util.Set.of("Front","Left","Right").contains(side)||durationMs<1||durationMs>86_400_000L)return false;
        var candidate=furniture.candidateAt(human,x,y,z,side,System.nanoTime());if(candidate==null)return false;
        var request=new cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating.Request(candidate.token(),side,durationMs);
        return human.activity.beginAction(new cloud.apocalipse.pz.agent.features.npc.brain.HumanAction.Sit(request),System.nanoTime(),human.actuator);
    }
    public synchronized boolean stand(String key){requireOwner();var human=humans.get(key);return human!=null&&human.seating!=null&&human.seating.finish();}
    public synchronized String seatingStatus(String key){requireOwner();var human=humans.get(key);return human==null?null:human.seating==null?"NOT_STARTED":human.seating.status();}

    static ServerHuman tradingHuman(short id) {
        synchronized(INSTANCE){return INSTANCE.findTradingHuman(id);}
    }
    static void authenticatedAggression(ServerHuman victim,cloud.apocalipse.pz.agent.features.npc.brain.HumanObservation.Identity attacker,long now){
        synchronized(INSTANCE){
            INSTANCE.requireOwner();
            if(INSTANCE.humans.get(victim.definition.key())!=victim)return;
            var retaliation=ServerHumanRetaliation.module(victim);if(retaliation!=null)retaliation.attacked(attacker,now);
            INSTANCE.groups.attacked(victim,attacker,now);
        }
    }
    private ServerHuman findTradingHuman(short id) {
        if (!GameServer.server || INSTANCE.owner == null) return null;
        INSTANCE.requireOwner();
        return INSTANCE.byId.get(id);
    }

    private static String canonicalName(String name) {
        return Normalizer.normalize(name.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private void requireOwner() {
        if (!GameServer.server || owner == null || Thread.currentThread() != owner) {
            throw new IllegalStateException("ServerHumanFactory requires the initialized server thread");
        }
    }
}
