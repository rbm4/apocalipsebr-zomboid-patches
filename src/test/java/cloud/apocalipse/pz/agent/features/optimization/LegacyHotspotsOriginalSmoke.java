package cloud.apocalipse.pz.agent.features.optimization;

import cloud.apocalipse.pz.agent.AgentModules;
import cloud.apocalipse.pz.agent.features.npc.NpcZombieHooks;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.state.HumanState;
import cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController;
import cloud.apocalipse.pz.agent.features.optimization.entity.EntityDueIndex;
import cloud.apocalipse.pz.agent.features.optimization.entity.EntitySimulationClock;
import cloud.apocalipse.pz.agent.features.optimization.los.ServerLosModule;
import cloud.apocalipse.pz.agent.features.optimization.zombie.transmission.ZombieWorldRemovalModule;
import cloud.apocalipse.pz.agent.features.telemetry.OptimizationTelemetry;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import zombie.GameTime;
import zombie.ai.astar.AStarPathFinderResult;
import zombie.characters.DummyCharacterSoundEmitter;
import zombie.characters.Imposter;
import zombie.characters.IsoGameCharacter.LightInfo;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.Stats;
import zombie.characters.component.NetworkZombieComponent;
import zombie.characters.component.StateMachineComponent;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.skinnedmodel.BaseGrappleable;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.debug.AnimationPlayerRecorder;
import zombie.iso.IsoMovingObject;
import zombie.core.raknet.RakNetPeerInterface;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.entity.Engine;
import zombie.entity.EngineSystem;
import zombie.entity.EntityBucket;
import zombie.entity.EntitySimulation;
import zombie.entity.GameEntity;
import zombie.entity.GameEntityManager;
import zombie.entity.GameEntityType;
import zombie.entity.MetaEntity;
import zombie.entity.UsingPlayerUpdateSystem;
import zombie.entity.util.ImmutableArray;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.iso.Vector3;
import zombie.iso.Vector2;
import zombie.iso.WorldReuserThread;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.NetworkVariables.WalkType;
import zombie.network.NetworkVariables.ZombieState;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.PacketTypes.PacketType;
import zombie.network.packets.character.ZombieListPacket;
import zombie.network.packets.character.ZombiePacket;
import zombie.network.packets.character.ZombieSimulationPacket;
import zombie.network.fields.hit.Zombie;
import zombie.network.packets.hit.PlayerHitZombiePacket;
import zombie.network.ServerLOS;
import zombie.network.ServerMap;
import zombie.popman.NetworkZombiePacker;
import zombie.popman.NetworkZombieManager;
import zombie.popman.NetworkZombieSimulator;

import static cloud.apocalipse.pz.agent.features.optimization.OptimizationOriginalSmokeMain.allocate;
import static cloud.apocalipse.pz.agent.features.optimization.OptimizationOriginalSmokeMain.check;
import static cloud.apocalipse.pz.agent.features.optimization.OptimizationOriginalSmokeMain.field;
import static cloud.apocalipse.pz.agent.features.optimization.OptimizationOriginalSmokeMain.gameClass;

final class LegacyHotspotsOriginalSmoke {
    private LegacyHotspotsOriginalSmoke() {
    }

    static void run(Path evidenceDirectory, boolean enabled) throws Exception {
        checkHooks(evidenceDirectory, enabled);
        if (enabled) {
            entityRemovalAndSimulation();
            serverLos();
            asyncTransmission();
        }
    }

    private static void checkHooks(Path directory, boolean enabled) throws Exception {
        Set<String> scoped = Set.of("entity-removal-index", "entity-simulation-catchup", "server-los-workers",
            "zombie-async-transmission");
        for (var module : AgentModules.all()) {
            if (!scoped.contains(module.name())) {
                continue;
            }
            check((module.disabledReason() == null) == enabled, "Wrong hotspot configuration: " + module.name());
            for (var hook : module.hookChecks()) {
                gameClass(hook.targetClass()).getDeclaredMethods();
                Properties evidence = new Properties();
                Path evidenceFile = directory.resolve(hook.targetClass() + ".properties");
                if (Files.isRegularFile(evidenceFile)) {
                    try (var input = Files.newInputStream(evidenceFile)) {
                        evidence.load(input);
                    }
                }
                String key = hook.method() + "|" + hook.helperClass().replace('.', '/') + "|" + hook.helperMethod();
                check(evidence.containsKey(key) == enabled, "Wrong hotspot hook evidence: " + module.name() + "/" + hook.id());
            }
        }
    }

    private static void entityRemovalAndSimulation() throws Exception {
        Engine engine = new Engine();
        var add = Engine.class.getDeclaredMethod("addEntity", GameEntity.class);
        var remove = Engine.class.getDeclaredMethod("removeEntity", GameEntity.class);
        var entities = Engine.class.getDeclaredMethod("getEntities");
        var addSystem = Engine.class.getDeclaredMethod("addSystem", EngineSystem.class);
        for (var method : List.of(add, remove, entities, addSystem)) {
            method.setAccessible(true);
        }

        IsoObject first = new IsoObject();
        IsoObject middle = new IsoObject();
        IsoObject tail = new IsoObject();
        var ensureComponents = GameEntity.class.getDeclaredMethod("ensureComponents");
        ensureComponents.setAccessible(true);
        for (GameEntity entity : List.of(first, middle, tail)) {
            ensureComponents.invoke(entity);
        }
        add.invoke(engine, first);
        add.invoke(engine, middle);
        add.invoke(engine, tail);
        @SuppressWarnings("unchecked")
        ImmutableArray<GameEntity> view = (ImmutableArray<GameEntity>) entities.invoke(engine);
        remove.invoke(engine, first);
        check(view.size() == 2 && view.get(0) == tail && view.get(1) == middle, "Vanilla tail swap changed");
        remove.invoke(engine, tail);
        check(view.size() == 1 && view.get(0) == middle, "Swapped identity position was not updated");
        add.invoke(engine, first);

        EntityBucket bucket = engine.registerCustomBucket("hotspot-original-fixture", entity -> true);
        var constructor = MetaEntity.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        MetaEntity due = constructor.newInstance();
        MetaEntity deferred = constructor.newInstance();
        ensureComponents.invoke(due);
        ensureComponents.invoke(deferred);
        field(MetaEntity.class, "entityNetId").setLong(due, 9);
        field(MetaEntity.class, "entityNetId").setLong(deferred, 5);
        add.invoke(engine, due);
        add.invoke(engine, deferred);

        List<Integer> elapsed = new ArrayList<>();
        List<List<GameEntity>> chosen = new ArrayList<>();
        addSystem.invoke(engine, new EngineSystem(false, true, 0) {
            @Override
            public void updateSimulation() {
                elapsed.add(EntitySimulationClock.effectiveTicks());
                List<GameEntity> frame = new ArrayList<>();
                for (GameEntity entity : EntityDueIndex.select(bucket)) {
                    frame.add(entity);
                }
                chosen.add(frame);
            }
        });
        field(GameEntityManager.class, "engine").set(null, engine);
        float oldMultiplier = field(GameTime.class, "multiplier").getFloat(GameTime.getInstance());
        try {
            GameTime.getInstance().setMultiplier(19.0F);
            GameEntityManager.Update();
            check(EntitySimulation.getSimulationTicksThisFrame() == 3, "Fixture did not produce three native ticks");
            check(elapsed.equals(List.of(3)), "Catch-up did not collapse three native ticks into one pass");
            check(chosen.equals(List.of(List.of(middle, first, due))), "Wrong phase selection or bucket order");
            remove.invoke(engine, middle);
            check(!bucket.getEntities().contains(middle, true), "Native bucket retained the removed entity");
            field(MetaEntity.class, "entityNetId").setLong(deferred, 6);
            EntityDueIndex.refresh(deferred);
            GameTime.getInstance().setMultiplier(6.0F);
            GameEntityManager.Update();
            check(elapsed.equals(List.of(3, 1)), "Next frame inherited the previous delta");
            List<GameEntity> currentOrder = new ArrayList<>();
            for (GameEntity entity : bucket.getEntities()) {
                if (entity == first || entity == deferred) {
                    currentOrder.add(entity);
                }
            }
            check(currentOrder.size() == 2 && chosen.get(1).equals(currentOrder),
                "Due index missed removal or a phase change: " + chosen.get(1).stream().map(GameEntity::getEntityNetID).toList()
                    + " instead of " + currentOrder.stream().map(GameEntity::getEntityNetID).toList());
            check(EntitySimulationClock.effectiveTicks() == 1, "Simulation delta leaked out of the frame");
            usingPlayer(engine, bucket);
        } finally {
            GameTime.getInstance().setMultiplier(oldMultiplier);
            GameEntityManager.Reset();
        }
    }

    private static void usingPlayer(Engine engine, EntityBucket bucket) throws Exception {
        IsoObject entity = new IsoObject() {
            @Override public GameEntityType getGameEntityType() { return GameEntityType.VehiclePart; }
            @Override public float getX() { return 0; }
            @Override public float getY() { return 0; }
            @Override public float getZ() { return 0; }
        };
        var ensureComponents = GameEntity.class.getDeclaredMethod("ensureComponents");
        ensureComponents.setAccessible(true);
        ensureComponents.invoke(entity);
        var add = Engine.class.getDeclaredMethod("addEntity", GameEntity.class);
        add.setAccessible(true);
        add.invoke(engine, entity);

        var system = new UsingPlayerUpdateSystem(0);
        field(UsingPlayerUpdateSystem.class, "isoEntities").set(system, bucket);
        system.update(); // Build the index before the native setter activates this member.
        IsoPlayer player = allocate(IsoPlayer.class);
        field(zombie.characters.IsoGameCharacter.class, "health").setFloat(player, 1);
        entity.setUsingPlayer(player);
        system.update();
        check(entity.getUsingPlayer() == player, "The using-player index cleared an in-range player");
        player.setX(11);
        system.update();
        check(entity.getUsingPlayer() == null, "The using-player index missed a member activated by the setter");
    }

    private static void serverLos() throws Exception {
        ServerMap previous = ServerMap.instance;
        IsoCell cell = new IsoCell(1, 1);
        IsoGridSquare square = new IsoGridSquare(cell, null, 0, 0, 0);
        field(IsoGridSquare.class, "chunk").set(square, allocate(IsoChunk.class));
        ServerMap.instance = new ServerMap() {
            @Override
            public IsoGridSquare getGridSquare(int x, int y, int z) {
                return x == 0 && y == 0 && z == 0 ? square : null;
            }
        };
        LosPlayer player = allocate(LosPlayer.class);
        player.light = new LightInfo();
        player.light.square = square;
        try {
            ServerLOS.init();
            ServerLOS los = ServerLOS.instance;
            los.addPlayer(player);
            los.doServerZombieLOS(player);
            await(() -> {
                los.updateLOS(player);
                return player.completions == 1;
            }, "LOS result was not applied");
            check(los.isCouldSee(player, square), "Native visibility was not published");
            los.suspend();
            check(!los.isCouldSee(player, square), "Vanilla suspend hook retained visibility across world mutation");
            los.doServerZombieLOS(player);
            los.updateLOS(player);
            check(player.completions == 1, "Suspended LOS accepted work");
            los.resume();
            los.doServerZombieLOS(player);
            await(() -> {
                los.updateLOS(player);
                return player.completions == 2;
            }, "LOS resume did not schedule a fresh result");
            los.removePlayer(player);
            check(!los.isCouldSee(player, square), "Player removal retained LOS");
            spatialPerception(cell, square);
        } finally {
            ServerLosModule.shutdown();
            WorldReuserThread.instance.stop();
            ServerMap.instance = previous;
        }
    }

    private static void spatialPerception(IsoCell cell, IsoGridSquare square) throws Exception {
        IsoPlayer player = allocate(IsoPlayer.class);
        field(zombie.characters.IsoGameCharacter.class, "stats").set(player, new Stats());
        field(IsoPlayer.class, "spottedList").set(player, new Stack<>());
        field(IsoPlayer.class, "lastSpotted").set(player, new Stack<>());
        player.setCurrent(square);

        IsoZombie nearby = allocate(IsoZombie.class);
        IsoZombie distant = allocate(IsoZombie.class);
        distant.setX(1000);
        cell.getZombieList().add(nearby);
        cell.getZombieList().add(distant);
        player.updateLOS();
        check(losCandidateCounter() == 1, "Dedicated LOS did not restrict candidates by tile");
        distant.setX(0);
        player.updateLOS();
        check(losCandidateCounter() == 2, "Cross-tile movement did not refresh the shared zombie view");
        nearby.setX(1000);
        cell.getZombieList().set(1, nearby);
        player.updateLOS();
        check(losCandidateCounter() == 0, "Same-size list replacement retained stale zombie candidates");
    }

    private static long losCandidateCounter() throws ReflectiveOperationException {
        var takeSnapshot = OptimizationTelemetry.class.getDeclaredMethod("snapshotAndReset");
        takeSnapshot.setAccessible(true);
        Object snapshot = takeSnapshot.invoke(null);
        var counters = snapshot.getClass().getDeclaredMethod("counters");
        counters.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> values = (Map<String, Long>) counters.invoke(snapshot);
        return values.getOrDefault("players.los.zombieCandidates", 0L);
    }

    static void checkZombieRemovalHooks(Path directory) throws Exception {
        for (var hook : new ZombieWorldRemovalModule().hookChecks()) {
            gameClass(hook.targetClass()).getDeclaredConstructors();
            var evidence = new Properties();
            try (var input = Files.newInputStream(directory.resolve(hook.targetClass() + ".properties"))) {
                evidence.load(input);
            }
            var key = hook.method() + "|" + hook.helperClass().replace('.', '/') + "|" + hook.helperMethod();
            check(evidence.containsKey(key), "Missing removal hook on original JAR: " + hook.id());
        }
    }

    static void asyncTransmission() throws Exception {
        zombieTransmission(true, false);
    }

    static void zombieTransmission(boolean async, boolean handoff) throws Exception {
        if (handoff) {
            DebugLog.getInstance().setStdOut(System.out);
            DebugType.General.setLogSeverity(LogSeverity.General);
        }
        Class<?> server = gameClass("zombie.network.GameServer");
        IsoCell cell = allocate(IsoCell.class);
        field(IsoCell.class, "zombieList").set(cell, new ArrayList<>());
        for (String name : List.of("objectList", "removeList", "addList", "processIsoObjectRemove", "processIsoObjectSet", "staticUpdaterObjectSet")) {
            field(IsoCell.class, name).set(cell, new HashSet<>());
        }
        field(IsoCell.class, "staticUpdaterObjectList").set(cell, new ArrayList<>());
        field(gameClass("zombie.iso.IsoWorld"), "currentCell").set(IsoWorld.instance, cell);
        var serverGrid = field(ServerMap.class, "grid");
        Object previousGrid = serverGrid.get(ServerMap.instance);
        serverGrid.set(ServerMap.instance, allocate(serverGrid.getType()));
        UdpEngine engine = allocate(UdpEngine.class);
        RecordingPeer peer = new RecordingPeer();
        field(UdpEngine.class, "peer").set(engine, peer);
        field(UdpEngine.class, "thread").set(engine, new Thread());
        field(UdpEngine.class, "server").setBoolean(engine, true);
        field(UdpEngine.class, "connections").set(engine, new ArrayList<>());
        field(UdpEngine.class, "connectionMap").set(engine, new HashMap<>());
        field(UdpEngine.class, "connectionArray").set(engine, new UdpConnection[256]);
        field(server, "udpEngine").set(null, engine);

        var add = UdpEngine.class.getDeclaredMethod("addConnection", int.class, long.class);
        add.setAccessible(true);
        UdpConnection connection = (UdpConnection) add.invoke(engine, 0, 71L);
        field(UdpConnection.class, "fullyConnected").setBoolean(connection, true);
        engine.connections.add(connection);
        connection.timerSendZombie.reset(0L);
        NetworkZombiePacker packer = NetworkZombiePacker.getInstance();
        try {
            if (async) checkAsyncRetry(packer, peer);
            if (handoff) sendsServerOwnedSprinter(packer, connection, peer, cell);
            sendsWorldRemoval(packer, peer, handoff ? connection : null);
            if (handoff) checksFatalHitContract(connection);
            engine.Shutdown();
            check(peer.stopped && !peer.sending.get(), "Native peer shut down with active transmission");
        } finally {
            peer.allowFirst.countDown();
            if (!peer.stopped) engine.Shutdown();
            field(server, "udpEngine").set(null, null);
            serverGrid.set(ServerMap.instance, previousGrid);
        }
    }

    private static void checksFatalHitContract(UdpConnection viewer) throws Exception {
        var body = removalZombie();
        body.onlineId = 712;
        field(zombie.characters.IsoGameCharacter.class, "gameVariables").set(body, new AnimationVariableSource());
        var hitType = gameClass("cloud.apocalipse.pz.agent.features.npc.ServerHumanHitPacket");
        var hit = allocate(hitType);
        var target = new Zombie();
        target.set(body);
        field(PlayerHitZombiePacket.class, "target").set(hit, target);
        field(hitType, "targetId").setShort(hit, body.onlineId);
        body.onlineId = -1;
        field(zombie.characters.IsoGameCharacter.class, "health").setFloat(body, 0f);
        var refresh = hitType.getDeclaredMethod("refreshTarget");
        refresh.setAccessible(true);
        refresh.invoke(hit);
        var bytes = ByteBuffer.allocate(256);
        target.write(new ByteBufferWriter(bytes));
        bytes.flip();
        var received = new Zombie();
        received.parse(new ByteBufferReader(bytes), viewer);
        check(received.getID() == 712 && !bytes.hasRemaining(), "Fatal hit changed the native target identity on the wire");

        var deathType = gameClass("cloud.apocalipse.pz.agent.features.npc.ServerHumanCombatDeath");
        var scope = deathType.getDeclaredConstructor(short.class);
        scope.setAccessible(true);
        var corpse = allocate(IsoDeadBody.class);
        field(IsoDeadBody.class, "wasZombie").setBoolean(corpse, true);
        field(IsoDeadBody.class, "characterOnlineId").setShort(corpse, (short) 712);
        corpse.setX(2000f);
        corpse.setY(2000f);
        var send = GameServer.class.getMethod("sendCharacterDeath", IsoDeadBody.class);
        try (var deferred = (AutoCloseable) scope.newInstance((short) 712)) {
            send.invoke(null, corpse);
            check(field(deathType, "death").get(deferred) == corpse, "Transformed death sender did not defer the fatal corpse");
        }
        check(!(boolean) deathType.getMethod("defer", Object.class).invoke(null, corpse),
            "Fatal hit left the native death sender deferred");
    }

    private static void checkAsyncRetry(NetworkZombiePacker packer, RecordingPeer peer) throws Exception {
        packer.setExtraUpdate();
        packer.postupdate();
        check(peer.firstAttempt.await(4, TimeUnit.SECONDS), "Vanilla postupdate never reached async transport");
        check(peer.ids.peek() == PacketType.ZombieList.getId(), "Wrong first wire packet");
        packer.postupdate();
        check(peer.ids.size() == 2, "A second sync batch bypassed the session's in-flight limit");
        peer.allowFirst.countDown();
        await(() -> {
            packer.postupdate();
            return peer.ids.size() >= 4;
        }, "Transport failure did not trigger an authorization retry and sync");
        check(peer.ids.stream().filter(id -> id == PacketType.ZombieList.getId()).count() == 2,
            "Authorization retry count changed");
        check(peer.workerThread.get(), "Wire serialization did not reach worker transport");
    }

    private static void sendsServerOwnedSprinter(NetworkZombiePacker packer, UdpConnection viewer,
            RecordingPeer peer, IsoCell cell) throws Exception {
        var sprinter = allocate(IsoZombie.class);
        field(IsoObject.class, "ecsComponentMap").set(sprinter, new HashMap<>());
        sprinter.onlineId = 707;
        sprinter.setHealth(3.5f);
        sprinter.setECSComponent(new NetworkZombieComponent(sprinter));
        sprinter.setECSComponent(new StateMachineComponent(sprinter));
        field(IsoMovingObject.class, "animationRecorder").set(sprinter, new AnimationPlayerRecorder(sprinter));
        field(zombie.characters.IsoGameCharacter.class, "forwardDirection").set(sprinter, new Vector2(1, 0));
        field(zombie.characters.IsoGameCharacter.class, "grappleable").set(sprinter, new BaseGrappleable(sprinter));
        sprinter.zombiePacket = new ZombiePacket() {
            @Override public void set(IsoZombie body) {
                id = body.onlineId;
                walkType = WalkType.fromString("sprint1");
                health = 3500;
            }
        };
        ServerMap.instance.zombieMap.put(sprinter.onlineId, sprinter);
        var relevantPositions = (Vector3[]) field(UdpConnection.class, "releventPos").get(viewer);
        relevantPositions[0] = new Vector3(0, 0, 0);
        viewer.setRelevantRange((byte)10);

        var factoryField = field(ServerHumanFactory.class, "INSTANCE");
        var factory = allocate(ServerHumanFactory.class);
        field(ServerHumanFactory.class, "owner").set(factory, Thread.currentThread());
        factoryField.set(null, factory);
        var controller = ServerZombieController.getInstance();
        @SuppressWarnings("unchecked")
        var sessions = (Map<IsoZombie, Object>) field(ServerZombieController.class, "sessions").get(controller);
        var adapter = allocate(gameClass("cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieNativeAdapter"));
        field(adapter.getClass(), "onlineId").setShort(adapter, sprinter.onlineId);
        field(adapter.getClass(), "zombie").set(adapter, sprinter);
        field(adapter.getClass(), "navigation").set(adapter,
            allocate(gameClass("cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombiePath")));
        field(adapter.getClass(), "instanceId").setInt(adapter, sprinter.getID());
        var session = allocate(gameClass("cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieSession"));
        field(session.getClass(), "nativeBody").set(session, adapter);
        NetworkZombieManager.getInstance().moveZombie(sprinter, viewer, null);
        packer.postupdate();
        check(peer.authLists.getLast().equals(List.of(sprinter.onlineId)), "Initial owner did not receive the zombie");
        byte[] initialGrant = peer.lastAuthorization;
        sessions.put(sprinter, session);
        try {
            int authCount = peer.authLists.size();
            NetworkZombieManager.getInstance().moveZombie(sprinter, null, null);
            check(peer.authLists.size() == authCount + 1 && peer.authLists.getLast().isEmpty(),
                "Takeover did not submit an empty reliable revocation list to the former owner");
            byte[] revocation = peer.lastAuthorization;
            check(sprinter.getOwner() == null, "Fixture did not revoke the native owner");
            peer.zombieIds.clear();
            await(() -> {
                packer.postupdate();
                return peer.zombieIds.contains(sprinter.onlineId);
            }, "Server-owned sprinter was omitted from the native synchronization packet");

            var release = ServerZombieController.class.getDeclaredMethod("release", IsoZombie.class, String.class, long.class);
            release.setAccessible(true);
            // A temporarily null square does not make a registered, live zombie disappear.
            release.invoke(controller, sprinter, "native_stairs", System.nanoTime());
            check(!controller.controls(sprinter) && controller.relayingHandoff(sprinter),
                "Release failed to preserve the live unowned zombie's relay");
            peer.zombieIds.clear();
            await(() -> {
                packer.postupdate();
                return peer.zombieIds.contains(sprinter.onlineId);
            }, "Live zombie stopped syncing during the owner handoff");
            NetworkZombieManager.getInstance().moveZombie(sprinter, viewer, null);
            peer.zombieIds.clear();
            check(controller.relayingHandoff(sprinter), "Assigning a client owner prematurely stopped the relay");
            await(() -> {
                packer.postupdate();
                return peer.authLists.getLast().contains(sprinter.onlineId) && peer.zombieIds.contains(sprinter.onlineId);
            }, "Pending handoff did not send authorization and movement to its new owner");
            peer.zombieIds.clear();
            await(() -> {
                packer.postupdate();
                return peer.zombieIds.contains(sprinter.onlineId);
            }, "Periodic movement stopped after the owner grant and initial snapshot");
            sprinter.setHealth(1.75f);
            completeClientHandoff(viewer, sprinter, initialGrant, revocation, peer.lastAuthorization);
            check(!controller.relayingHandoff(sprinter), "First accepted native owner update did not complete the handoff");
            check(sprinter.getHealth() == 1.75f && sprinter.zombiePacket.health == 1750,
                "First owner packet restored zombie health");
            replayMovement(sprinter.onlineId, viewer, 0f, (short) 3500, (short) -1);
            check(sprinter.getHealth() == 1.75f, "Second stale owner packet restored zombie health");
            checkDetachedTarget(factory, sprinter, viewer);
        } finally {
            sessions.remove(sprinter);
            cell.getZombieList().remove(sprinter);
            cell.getObjectList().remove(sprinter);
            NetworkZombieManager.getInstance().moveZombie(sprinter, null, null);
            NpcZombieHooks.beginFrame();
            factoryField.set(null, null);
            ServerMap.instance.zombieMap.remove(sprinter.onlineId);
        }
    }

    private static void checkDetachedTarget(ServerHumanFactory factory, IsoZombie zombie, UdpConnection owner) throws Exception {
        var player = allocate(IsoPlayer.class);
        player.setOnlineID((short) 972);
        player.setHealth(100f);
        var human = allocate(gameClass("cloud.apocalipse.pz.agent.features.npc.ServerHuman"));
        field(human.getClass(), "player").set(human, player);
        field(human.getClass(), "state").set(human, new HumanStateStore(HumanState.INITIAL));
        field(ServerHumanFactory.class, "byId").set(factory, Map.of(player.getOnlineID(), human));
        field(ServerHumanFactory.class, "acceptMutations").setBoolean(factory, true);
        // Mark this as a continuation sample so no fake profile is needed for diagnostic logging.
        zombie.target = player;
        zombie.realState = ZombieState.Idle;
        replayMovement(zombie.onlineId, owner, 0f, (short) 1500, player.getOnlineID());
        check(zombie.target == player && !GameServer.IDToPlayerMap.containsKey(player.getOnlineID()),
            "Native server did not resolve the detached NPC through its online target ID");
        check(zombie.getHealth() == 1.5f, "Owner damage was discarded during handoff");
    }

    private static void completeClientHandoff(UdpConnection owner, IsoZombie serverBody,
            byte[] initialGrant, byte[] revocation, byte[] newGrant) throws Exception {
        var clientBody = allocate(IsoZombie.class);
        field(IsoObject.class,"ecsComponentMap").set(clientBody,new HashMap<>());
        clientBody.setECSComponent(new NetworkZombieComponent(clientBody));
        clientBody.onlineId = serverBody.onlineId;
        clientBody.zombiePacket = serverBody.zombiePacket;
        var clients = NetworkZombieSimulator.getInstance();
        var wire = ByteBuffer.allocate(2048);
        GameClient.IDToZombieMap.put(clientBody.onlineId,clientBody);
        GameClient.connection = owner;
        try {
            GameClient.client = true;
            new ZombieListPacket().parse(new ByteBufferReader(ByteBuffer.wrap(initialGrant)), owner);
            check(clientBody.getOwner() == owner,"Fixture client did not start as owner");
            new ZombieListPacket().parse(new ByteBufferReader(ByteBuffer.wrap(revocation)), owner);
            check(clientBody.getOwner() == null,"Native client did not apply the empty revocation list");
            new ZombieListPacket().parse(new ByteBufferReader(ByteBuffer.wrap(newGrant)), owner);
            check(clientBody.getOwner() == owner,"Native client authorization did not enter local simulation");
            wire.clear();
            var update = new ZombieSimulationPacket();
            update.sendQueue.add(clientBody);
            update.write(new ByteBufferWriter(wire));
            wire.flip();
        } finally {
            clients.reset();
            GameClient.IDToZombieMap.remove(clientBody.onlineId);
            GameClient.connection = null;
            GameClient.client = false;
        }
        // Native intake must reject a packet from the wrong peer without
        // completing the handoff, then accept the same bytes from the owner.
        var wrong = new UdpConnection((UdpEngine) field(GameServer.class, "udpEngine").get(null), 72L, 1);
        new ZombieSimulationPacket().parse(new ByteBufferReader(wire.duplicate()),wrong);
        check(NpcZombieHooks.awaitingOwnerUpdate(serverBody),"Rejected owner packet completed the handoff");
        new ZombieSimulationPacket().parse(new ByteBufferReader(wire),owner);
        check(!wire.hasRemaining(),"Native server did not consume the zombie update");
        check(serverBody.zombiePacketUpdated, "Native server did not store the owner update");
    }

    private static void sendsWorldRemoval(NetworkZombiePacker packer, RecordingPeer peer, UdpConnection tracedOwner) throws Exception {
        field(GameEntityManager.class, "engine").set(null, new Engine());
        var removed = removalZombie();
        var registry = ServerMap.instance.zombieMap;
        removed.onlineId = 708;
        registry.put(removed.onlineId, removed);
        if (tracedOwner != null) {
            removed.setECSComponent(new NetworkZombieComponent(removed));
            removed.setECSComponent(new StateMachineComponent(removed));
            field(zombie.characters.IsoGameCharacter.class, "forwardDirection").set(removed, new Vector2(1, 0));
            removed.zombiePacket = new ZombiePacket();
            var manager = NetworkZombieManager.getInstance();
            manager.moveZombie(removed, tracedOwner, null);
            replayMovement(removed.onlineId, tracedOwner, 8.5f);
            check(removed.zombiePacketUpdated, "Removal fixture did not accept the owner packet");
            manager.moveZombie(removed, null, null);
            replayMovement(removed.onlineId, tracedOwner, 99.5f);
            check(removed.zombiePacket.x == 8.5f, "Native server accepted a late packet from the revoked owner");
            removed.zombiePacket.x = 88.5f; // Simulate reuse of the native packet buffer for outbound state.
        }
        removed.removeFromWorld();
        check(registry.get((short)708) == null, "Native registry removal was skipped");

        var explicit = removalZombie();
        explicit.onlineId = 709;
        registry.put(explicit.onlineId, explicit);
        packer.deleteZombie(explicit);
        explicit.removeFromWorld();

        var reanimated = removalZombie();
        reanimated.onlineId = 710;
        registry.put(reanimated.onlineId, reanimated);
        ZombieWorldRemovalModule.retireForCorpse(reanimated);
        check(registry.get((short)710) == null, "Corpse conversion skipped registry removal");

        await(() -> {
            packer.postupdate();
            return peer.deletionIds.contains((short)708) && peer.deletionIds.contains((short)709);
        }, "World removal did not send the original IDs in the native deletion packet");
        check(peer.deletionIds.stream().filter(id -> id == 709).count() == 1, "Duplicate explicit deletion");
        check(!peer.deletionIds.contains((short)710), "Corpse conversion sent a conflicting explicit deletion");
    }

    private static void replayMovement(short id, UdpConnection sender, float predictedX) {
        replayMovement(id, sender, predictedX, (short) 3500, (short) -1);
    }

    private static void replayMovement(short id, UdpConnection sender, float predictedX, short health, short target) {
        var packet = new ZombiePacket();
        packet.id = id;
        packet.update = 64 | 4; // Z position and prediction fields.
        if (target != -1) {
            packet.update |= 2;
            packet.target = target;
        }
        packet.x = predictedX;
        packet.y = 9.25f;
        packet.z = 1;
        packet.realX = 1.5f;
        packet.realY = 2.25f;
        packet.health = health;
        packet.speedMod = 1000;
        packet.predictionType = 2;
        packet.walkType = WalkType.fromString("sprint1");
        var wire = ByteBuffer.allocate(256);
        var writer = new ByteBufferWriter(wire);
        writer.putShort((short) 1);
        packet.write(writer);
        wire.flip();
        new ZombieSimulationPacket().parse(new ByteBufferReader(wire), sender);
    }

    private static IsoZombie removalZombie() throws Exception {
        var zombie = allocate(IsoZombie.class);
        zombie.setHealth(3.5f);
        zombie.imposter = new Imposter();
        field(IsoObject.class, "ecsComponentMap").set(zombie, new HashMap<>());
        field(zombie.characters.IsoGameCharacter.class, "emitter").set(zombie, new DummyCharacterSoundEmitter(zombie));
        field(zombie.characters.IsoGameCharacter.class, "finder").set(zombie, new AStarPathFinderResult());
        field(zombie.characters.IsoGameCharacter.class, "animPlayer").set(zombie, allocate(AnimationPlayer.class));
        field(IsoMovingObject.class, "animationRecorder").set(zombie, new AnimationPlayerRecorder(zombie));
        return zombie;
    }

    private static void await(BooleanSupplier condition, String failure) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() - until < 0, failure);
            Thread.sleep(5L);
        }
    }

    private static final class LosPlayer extends IsoPlayer {
        LightInfo light;
        int completions;

        LosPlayer() {
            super(null);
        }

        @Override public LightInfo initLightInfo2() { return light; }
        @Override public LightInfo getLightInfo2() { return light; }
        @Override public void updateLOS() { completions++; }
    }

    private static final class RecordingPeer extends RakNetPeerInterface {
        final CountDownLatch firstAttempt = new CountDownLatch(1);
        final CountDownLatch allowFirst = new CountDownLatch(1);
        final ConcurrentLinkedQueue<Short> ids = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Short> zombieIds = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Short> deletionIds = new ConcurrentLinkedQueue<>();
        final java.util.concurrent.ConcurrentLinkedDeque<List<Short>> authLists = new java.util.concurrent.ConcurrentLinkedDeque<>();
        final AtomicBoolean firstWorker = new AtomicBoolean(true);
        final AtomicBoolean sending = new AtomicBoolean();
        final AtomicBoolean workerThread = new AtomicBoolean();
        volatile byte[] lastAuthorization;
        volatile boolean stopped;

        @Override
        public String getIPFromGUID(long guid) {
            return "127.0.0.1|16261";
        }

        @Override
        public int Send(ByteBuffer data, int priority, int reliability, byte orderingChannel, long guid, boolean broadcast) {
            check(!stopped && guid == 71L && !broadcast, "Wrong authorization destination");
            check(data.get() == (byte) 134, "Wrong vanilla packet marker");
            short packet = data.getShort();
            if (packet != PacketType.ZombieList.getId()) {
                recordPacket(data, packet);
                return 1;
            }
            check(reliability == PacketReliability_RELIABLE_ORDERED, "ZombieList used unreliable transport");
            var payload = data.duplicate();
            lastAuthorization = new byte[payload.remaining()];
            payload.get(lastAuthorization);
            List<Short> list = new ArrayList<>();
            int count = data.getShort();
            for (int i = 0; i < count; i++) list.add(data.getShort());
            authLists.add(List.copyOf(list));
            ids.add(PacketType.ZombieList.getId());
            return 1;
        }

        private void recordPacket(ByteBuffer data, short packet) {
            ids.add(packet);
            if (packet == PacketType.ZombieSynchronizationReliable.getId()
                || packet == PacketType.ZombieSynchronizationUnreliable.getId()) {
                data.get(); // Neighbor-player flag.
                int count = data.getShort();
                var reader = new ByteBufferReader(data);
                for (int i = 0; i < count; i++) {
                    var zombie = new ZombiePacket();
                    zombie.parse(reader, null);
                    zombieIds.add(zombie.id);
                }
            } else if (packet == PacketType.ZombieDeleteOnClient.getId()) {
                int count = data.getShort();
                for (int i = 0; i < count; i++) deletionIds.add(data.getShort());
            }
        }

        @Override
        public int SendRaw(ByteBuffer data, int priority, int reliability, byte orderingChannel, long guid, boolean broadcast) {
            check(!stopped && guid == 71L && !broadcast && data.isDirect(), "Wrong captured transport endpoint");
            check(data.get() == (byte) 134, "Wrong vanilla packet marker");
            workerThread.set(Thread.currentThread().getName().startsWith("ApocBR-ZombieSend-"));
            sending.set(true);
            try {
                recordPacket(data, data.getShort());
                if (firstWorker.getAndSet(false)) {
                    firstAttempt.countDown();
                    check(allowFirst.await(4, TimeUnit.SECONDS), "Fixture did not release the first send");
                    return 0;
                }
                return 1;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            } finally {
                sending.set(false);
            }
        }

        @Override
        public void Shutdown() {
            check(!sending.get(), "Peer shutdown ran before worker cleanup");
            stopped = true;
        }
    }
}
