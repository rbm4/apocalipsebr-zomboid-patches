package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.NpcZombieHooks;
import cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ZombieWire;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanCheats;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.survival.SurvivalSettings;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController;
import java.lang.instrument.Instrumentation;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.VirtualZombieManager;
import zombie.ai.State;
import zombie.ai.states.BumpedState;
import zombie.ai.states.ThumpState;
import zombie.characters.IsoZombie;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.types.HandWeapon;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.objects.IsoThumpable;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Observes NPC encounter authority and native zombie updates in the disposable dedicated server. */
public final class NpcZombieSimulationProbe {
    public static final String PROPERTY = "pz.it.npcZombieSimulation";
    public static final String GUARD_TARGETS = "pz.it.npcGuardProtectedTargets";
    public static final String SPRINT = "pz.it.npcZombieSprint";
    public static final String SPRINT_NODE = "ApocbrIntegrationSprintLunge";
    public static final String REQUEST = "npc-zombie-request";
    public static final String COMPLETE = "npc-zombie-complete";
    public static final String ERROR = "npc-zombie-error.txt";
    public static final String TRACE = "npc-zombie-trace.txt";
    private static final String NPC = "integration-zombie-victim";
    private static final String PROFILE = "integration-zombie-victim-profile";
    private static final String GUARD = "integration-zombie-guard";
    private static final List<String> trace = new ArrayList<>();
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static long started;
    private static boolean registered, done, walked, lunged, attacked, damaged, customLunge;
    private static IsoPlayer visionTarget;
    private static Field bonusSpotTime;
    private static int visionUpdate;
    private static float pursuitAfterVision;
    private static int reactionStartedAt = -1;
    private static int staggerUpdates;
    private static boolean reactionCompleted;
    private static int encounterState;
    private static int thumpUpdates;
    private static IsoThumpable fixtureObstacle;
    private static IsoZombie subject, sentinel;
    private static int subjectUpdates, sentinelUpdates;
    private static int previousUpdates;
    private static int releaseUpdates=-1;
    private static int releaseFrames;
    private static float previousX, previousY, distance;
    private static IsoGridSquare guardSquare;
    private static IsoZombie guardTarget;
    private static float guardTargetHealth;
    private static boolean guardRegistered, guardMode;
    private static State guardTargetState;

    private NpcZombieSimulationProbe() { }

    static void install(Path directory, Instrumentation instrumentation) {
        output = directory;
        cells = StreamingWorkload.from(new Properties()).cells();
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named("zombie.network.ServerMap"))
            .transform((dynamic, type, loader, module, domain) -> dynamic.visit(Advice.to(Tick.class)
                .on(named("preupdate").and(hasDescriptor("()V")))))
            .type(named("zombie.characters.IsoZombie"))
            .transform((dynamic, type, loader, module, domain) -> dynamic.visit(Advice.to(Update.class)
                .on(named("update").and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }

    public static class Tick {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object map) { NpcZombieSimulationProbe.onTick(map); }
    }

    public static class Update {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object body) { NpcZombieSimulationProbe.onUpdate(body); }
    }

    public static void onUpdate(Object body) {
        if (body == subject) {
            subjectUpdates++;
            if (!done && walked && visionTarget == null && subject.getTarget() instanceof IsoPlayer target) {
                try {
                    require(target.getIndex() == -1, "Vision fixture unexpectedly has a player slot");
                    var square = ServerMap.instance.getGridSquare(target.getXi(), target.getYi(), target.getZi());
                    require(square != null, "Vision fixture target square is unloaded");
                    target.setCurrentSquare(square);
                    subject.spottedLast = target;
                    bonusSpotTime.setFloat(subject, 6);
                    subject.visionRadiusResult = Float.NaN;
                    visionTarget = target;
                    visionUpdate = subjectUpdates;
                } catch (ReflectiveOperationException | AssertionError failure) {
                    finish(failure);
                }
            }
        }
        if (body == sentinel) sentinelUpdates++;
    }

    public static void onTick(Object serverMap) {
        if (done || started == 0 && !Files.isRegularFile(output.resolve(REQUEST))) return;
        var map = (ServerMap) serverMap;
        try {
            if (started == 0) {
                guardMode = "guard".equals(Files.readString(output.resolve(REQUEST)));
                started = System.nanoTime();
            }
            if (System.nanoTime()-started > Duration.ofSeconds(40).toNanos()) {
                throw new IllegalStateException(guardMode ? "Timed out waiting for guard damage in "+guardTargetState
                    : "Timed out waiting for native walk, lunge and attack against an NPC");
            }
            StreamingProbe.keepCellsRelevant(map, cells);
            if (guardMode) {
                if (guardTarget != null) checkGuardTarget(ServerZombieController.getInstance());
                else if (ServerHumanFactory.ready() && StreamingProbe.countChunks(map,cells)>0) startGuardEncounter(map);
                return;
            }
            if (subject == null) {
                if (ServerHumanFactory.ready() && StreamingProbe.countChunks(map, cells) > 0) startEncounter(map);
                return;
            }
            var controller = ServerZombieController.getInstance();
            require(!controller.nativeSimulation(sentinel) && sentinelUpdates == 0, "Uncontrolled zombie entered native simulation");
            require(subjectUpdates-previousUpdates<=1,"Encounter zombie updated twice in one frame");
            previousUpdates=subjectUpdates;
            if (releaseUpdates>=0) {
                require(subjectUpdates==releaseUpdates,"Zombie ran a native update after its NPC encounter ended");
                if (!controller.nativeSimulation(subject) && ++releaseFrames>=3) {
                    trace.add("# authority released, native updates stopped at "+releaseUpdates);
                    finish(null);
                }
                return;
            }
            if (subjectUpdates == 0) return;
            var animator = subject.getAdvancedAnimator();
            String state = animator.getCurrentStateName();
            var nodes = animator.getRootLayer().getLiveAnimNodes().stream().map(node -> node.getName()).toList();
            walked |= "walktoward".equals(state);
            lunged |= "lunge".equals(state);
            attacked |= "attack".equals(state);
            customLunge |= "lunge".equals(state) && nodes.contains(SPRINT_NODE);
            float x=subject.getX(), y=subject.getY();
            float step = (float)Math.hypot(x-previousX,y-previousY);
            if (visionTarget != null && subjectUpdates == visionUpdate) {
                require(Float.isFinite(subject.visionRadiusResult), "Native NPC sight check did not complete");
                require(subject.getTarget() == visionTarget, "Native NPC sight check lost the target");
                trace.add("# slotless NPC sight check completed at update " + visionUpdate
                    + "; visionRadius=" + subject.visionRadiusResult);
            } else if (visionTarget != null && subject.getTarget() == visionTarget) {
                pursuitAfterVision += step;
            }
            distance += step;
            previousX=x;previousY=y;
            float health=ServerHumanFactory.getInstance().state(NPC).vitals().health();
            trace.add(subjectUpdates + "," + state + "," + x + "," + y + "," + step + "," + health + "," + sentinelUpdates
                + "," + String.join("|", nodes) + "," + subject.getActionContext().getCurrentStateName()
                + "," + subject.getVariableBoolean("bAttack") + "," + subject.isFacingTarget()
                + "," + subject.vectorToTarget.getLength() + "," + subject.getAttackOutcome() + "," + subject.getTargetSeenTime());
            if (!reactionCompleted && !Boolean.getBoolean(SPRINT)) {
                if (reactionStartedAt < 0 && pursuitAfterVision > .5F) {
                    var weapon = (HandWeapon) InventoryItemFactory.CreateItem("Base.Crowbar");
                    subject.hitConsequences(weapon, visionTarget, true, 0, false);
                    require(controller.nativeSimulation(subject), "Weapon hit released NPC zombie authority");
                    subject.setStaggerBack(true);
                    reactionStartedAt = subjectUpdates;
                    trace.add("# native weapon hit retained authority at " + subjectUpdates);
                    return;
                }
                if (reactionStartedAt >= 0) {
                    require(controller.nativeSimulation(subject) && subject.getOwner() == null,
                        "Zombie lost server authority during its native hit reaction");
                    require(health == 1f, "Interrupted zombie applied damage during stagger");
                    if ("staggerback".equals(state)) {
                        staggerUpdates++;
                        trace.add("# stagger timer=" + subject.getStateEventDelayTimer()
                            + "; animationTimer=" + subject.getVariableFloat("stateeventdelaytimer", Float.NaN));
                        return;
                    }
                    reactionCompleted = staggerUpdates >= 3;
                    if (reactionCompleted) {
                        trace.add("# retained server authority through " + staggerUpdates + " native updates during stagger");
                    }
                    return;
                }
            }
            if (encounterState < 4 && !Boolean.getBoolean(SPRINT)) {
                checkEncounterStates(controller, state);
                return;
            }
            damaged |= health < 1;
            if (damaged && !"attack".equals(state)) {
                require(controller.nativeSimulation(subject), "NPC zombie lost native authority before striking");
                require(walked && lunged && attacked && distance > 3, "Native encounter did not walk, lunge, and attack");
                require(Boolean.getBoolean(SPRINT) || reactionCompleted, "NPC damage preceded the hit reaction regression");
                require(visionUpdate > 0 && pursuitAfterVision > .5F,
                    "Native zombie did not pursue the slotless NPC after rechecking vision");
                trace.add("# pursuit after slotless sight check: " + pursuitAfterVision + " tiles");
                require(!Boolean.getBoolean(SPRINT) || customLunge, "Native animator did not select the custom sprint lunge node");
                require(ServerHumanFactory.getInstance().deactivate(NPC),"NPC victim did not deactivate");
                releaseUpdates=subjectUpdates;
            }
        } catch (Exception | AssertionError | LinkageError failure) {
            finish(failure);
        }
    }

    private static void checkEncounterStates(ServerZombieController controller, String state) {
        require(controller.nativeSimulation(subject) && subject.getOwner() == null,
            "NPC zombie handed off while sitting or thumping: " + state);
        var action = subject.getActionContext();
        switch (encounterState) {
            case 0 -> {
                subject.setMoving(false);
                action.setCurrentState(action.getGroup().findState("sitting"));
                encounterState = 1;
            }
            case 1 -> {
                if (!"getup-fromSitting".equalsIgnoreCase(state)) return;
                trace.add("# seated zombie stood up while still owned by the server");
                encounterState = 2;
            }
            case 2 -> {
                if (!"walktoward".equals(state) && !"idle".equals(state)) return;
                var square = subject.getCurrentSquare();
                fixtureObstacle = new IsoThumpable(subject.getCell(), square, "fixtures_doors_01_0", true);
                fixtureObstacle.setHealth(1000);
                fixtureObstacle.setIsThumpable(true);
                square.AddSpecialObject(fixtureObstacle);
                subject.setThumpTarget(fixtureObstacle);
                action.setCurrentState(action.getGroup().findState("thump"));
                encounterState = 3;
            }
            case 3 -> {
                if (!"thump".equals(state) || ++thumpUpdates < 3) return;
                clearFixtureObstacle();
                trace.add("# retained server authority through " + thumpUpdates + " native thump updates");
                encounterState = 4;
            }
            default -> throw new IllegalStateException("Unexpected encounter fixture state " + encounterState);
        }
    }

    private static void clearFixtureObstacle() {
        if (fixtureObstacle == null) return;
        subject.setThumpTarget(null);
        var square = fixtureObstacle.getSquare();
        if (square != null) square.RemoveTileObject(fixtureObstacle);
        fixtureObstacle = null;
    }

    private static IsoGridSquare findStrip(ServerMap map) {
        var cell = cells.getFirst();
        IsoGridSquare start = null;
        for (int y=cell.y()*64+1; y<(cell.y()+1)*64-1 && start==null; y++) {
            for (int x=cell.x()*64+1; x<(cell.x()+1)*64-23; x++) {
                if (openStrip(map,x,y)) { start=map.getGridSquare(x,y,0); break; }
            }
        }
        require(start!=null,"No clear outdoor zombie fixture strip");
        return start;
    }

    private static void startEncounter(ServerMap map) throws ReflectiveOperationException {
        var start = findStrip(map);
        bonusSpotTime = IsoZombie.class.getDeclaredField("bonusSpotTime");
        bonusSpotTime.setAccessible(true);
        int x=start.getX(), y=start.getY();
        var factory=ServerHumanFactory.getInstance();
        ServerHumanProfiles.registry().register(new HumanProfile(PROFILE,1,"modules",Map.of(),"","none",false,false,
            List.of(),8,100,true,List.of(),new HumanCheats(false,false,false),SurvivalSettings.DEFAULT));
        factory.registerDormant(new ServerHumanDefinition(NPC,NPC,"Integration Zombie Victim",
            x+5.5f,y+.5f,0,IsoDirections.W,false,"HospitalPatient",PROFILE));
        registered=true;
        short victimId = factory.activate(NPC);
        checkCompanionTransfer(map, start, victimId);
        subject=spawn(start);
        subject.setWalkType(Boolean.getBoolean(SPRINT) ? "sprint1" : "2");
        subject.setSpeedTypeFromWalkType();
        subject.setSpeedMod(1F);
        sentinel=spawn(map.getGridSquare(x+20,y,0));
        previousX=subject.getX();previousY=subject.getY();
        trace.add("nativeUpdates,state,x,y,stepTiles,npcHealth,uncontrolledUpdates,animationNodes,actionState,attackIntent,facingTarget,targetDistance,attackOutcome,targetSeenSeconds");
    }

    /** Exercise a real grant, the installed vision hook, native takeover and a late report. */
    private static void checkCompanionTransfer(ServerMap map, IsoGridSquare start, short victimId)
            throws ReflectiveOperationException {
        var factory = ServerHumanFactory.getInstance();
        String key = "integration-companion-zombie";
        var square = map.getGridSquare(start.getX() + 10, start.getY(), 0);
        short companionId = factory.spawnCompanion(new ServerHumanDefinition(key, key, "Integration Companion",
                square.getX() + .5F, square.getY() + .5F, 0, IsoDirections.W, false, "HospitalPatient", "stationary"), square);
        var companion = factory.companionPlayer(key, companionId);
        var lease = new CompanionZombies();
        var exchange = CompanionZombies.class.getDeclaredMethod("exchange", ZombieWire.Request.class,
                IsoPlayer.class, Set.class, long.class);
        var close = CompanionZombies.class.getDeclaredMethod("close");
        exchange.setAccessible(true);
        close.setAccessible(true);
        IsoZombie transfer = null;
        try {
            transfer = spawn(start);
            IsoZombie body = transfer;
            var chunks = Set.of(Wire.ChunkPosition.at(body.getX(), body.getY()));
            var controller = ServerZombieController.getInstance();
            var initial = (ZombieWire.Result) exchange.invoke(lease, new ZombieWire.Request(companionId, List.of()),
                    companion, chunks, System.nanoTime());
            var grant = initial.grants().stream().filter(g -> g.id() == body.onlineId).findFirst().orElseThrow();
            require(CompanionZombies.owns(body) && !controller.controls(body), "Companion grant overlaps native authority");
            require(!controller.retainOrAcquire(body) && NpcZombieHooks.auth(body), "Roaming reassessment displaced an active companion grant");

            // Force the original private vision method against the detached companion.
            require(companion.getIndex() == -1, "Companion unexpectedly has a local lighting slot");
            body.setTarget(companion);
            body.visionRadiusResult = Float.NaN;
            var vision = IsoZombie.class.getDeclaredMethod("updateVisionRadius");
            vision.setAccessible(true);
            vision.invoke(body);
            require(Float.isFinite(body.visionRadiusResult), "Companion vision did not complete");
            require(Float.isFinite(NpcZombieHooks.visionLight(null, -1)), "Slotless lighting fallback depended on a registered target");
            trace.add("# native vision completed for companion with slot -1; radius=" + body.visionRadiusResult);

            require(controller.engage(body, victimId), "Validated NPC combat did not acquire the companion zombie");
            require(controller.controls(body) && !CompanionZombies.owns(body), "Native takeover did not revoke companion generation");
            float x = body.getX(), y = body.getY();
            var stale = new ZombieWire.Movement(grant.id(), grant.generation(), x + .1F, y,
                    body.getZ(), body.getDirectionAngleRadians());
            var response = (ZombieWire.Result) exchange.invoke(lease, new ZombieWire.Request(companionId, List.of(stale)),
                    companion, chunks, System.nanoTime());
            require(response.grants().stream().noneMatch(g -> g.id() == grant.id()), "Native-owned zombie was regranted");
            require(body.getX() == x && body.getY() == y && controller.controls(body), "Stale companion report changed native-owned zombie");
            trace.add("# companion grant revoked before native combat, stale report ignored and native regrant refused");
        } finally {
            try { close.invoke(lease); }
            finally {
                factory.removeCompanion(key, companionId);
                if (transfer != null && !transfer.isDead()) VirtualZombieManager.instance.removeZombieFromWorld(transfer);
                ServerZombieController.getInstance().beginFrame();
            }
        }
    }

    private static void startGuardEncounter(ServerMap map) {
        var start = findStrip(map);
        guardSquare = map.getGridSquare(start.getX()+5,start.getY(),0);
        var factory = ServerHumanFactory.getInstance();
        ServerHumanProfiles.registry().register(new HumanProfile(GUARD,1,"modules",Map.of(),"","none",false,false,
            List.of(new HumanModuleBinding("engage-zombies",100,100,Map.of())),8,100,true,
            List.of(new WalkingPatternSpec("background","area-wander",16,List.of()))));
        factory.registerDormant(new ServerHumanDefinition(GUARD,GUARD,"Integration Zombie Guard",
            guardSquare.getX()+.5f,guardSquare.getY()+.5f,0,IsoDirections.W,false,"HospitalPatient",GUARD));
        guardRegistered = true;
        factory.activate(GUARD);
        spawnGuardTarget(ThumpState.instance(),-1);
    }

    private static void spawnGuardTarget(State state,int offset) {
        var square = ServerMap.instance.getGridSquare(guardSquare.getX()+offset,guardSquare.getY(),0);
        guardTarget = spawn(square);
        guardTarget.changeState(state);
        guardTargetState = state;
        require(guardTarget.getCurrentState()==state,"Could not set fixture zombie state");
        guardTargetHealth = guardTarget.getHealth();
    }

    private static void checkGuardTarget(ServerZombieController controller) {
        require(!controller.controls(guardTarget),"Guard combat took ownership of "+guardTargetState.getClass().getSimpleName());
        if (guardTarget.getHealth() >= guardTargetHealth) {
            require(guardTarget.getCurrentState()==guardTargetState,"Fixture target left its initial state before taking damage");
            return;
        }
        trace.add("# guard damaged "+guardTargetState.getClass().getSimpleName()+" without taking ownership: "
            +guardTargetHealth+" -> "+guardTarget.getHealth());
        if (!guardTarget.isDead()) VirtualZombieManager.instance.removeZombieFromWorld(guardTarget);
        guardTarget = null;
        if (guardTargetState==ThumpState.instance()) spawnGuardTarget(BumpedState.instance(),1);
        else finish(null);
    }

    private static boolean openStrip(ServerMap map,int x,int y) {
        for(int offset=0;offset<=20;offset++){
            var square=map.getGridSquare(x+offset,y,0);
            if(square==null||square.getRoom()!=null||!square.isFree(false)||!square.TreatAsSolidFloor()||square.HasStairs())return false;
            if (offset<=6) {
                String movement=square.getProperties().get("Movement");
                if (square.HasTree() || "HedgeLow".equalsIgnoreCase(movement) || "HedgeHigh".equalsIgnoreCase(movement)) return false;
            }
        }
        return !PolygonalMap2.instance.lineClearCollide(x+.5f,y+.5f,x+20.5f,y+.5f,0,null,false,true);
    }

    private static IsoZombie spawn(IsoGridSquare square) {
        var manager=VirtualZombieManager.instance;
        var previous=List.copyOf(manager.choices);
        try {
            manager.choices.clear();
            manager.choices.add(square);
            var zombie=manager.createRealZombieAlways(IsoDirections.E,false);
            require(zombie!=null && zombie.getOnlineID()!=-1,"Fixture zombie did not spawn");
            zombie.setX(square.getX()+.5f);
            zombie.setY(square.getY()+.5f);
            zombie.setNextX(zombie.getX());
            zombie.setNextY(zombie.getY());
            return zombie;
        } finally {
            manager.choices.clear();
            manager.choices.addAll(previous);
        }
    }

    private static void finish(Throwable failure) {
        done=true;
        try {
            clearFixtureObstacle();
            if (guardRegistered) require(ServerHumanFactory.getInstance().remove(GUARD), "Fixture guard cleanup failed");
            if (guardTarget!=null && !guardTarget.isDead()) VirtualZombieManager.instance.removeZombieFromWorld(guardTarget);
            if (registered) require(ServerHumanFactory.getInstance().remove(NPC), "Fixture NPC cleanup failed");
            if (subject!=null && !subject.isDead()) VirtualZombieManager.instance.removeZombieFromWorld(subject);
            if (sentinel!=null && !sentinel.isDead()) VirtualZombieManager.instance.removeZombieFromWorld(sentinel);
        } catch (Exception | AssertionError | LinkageError cleanup) {
            if (failure==null) failure=cleanup;
            else failure.addSuppressed(cleanup);
        }
        try {
            Files.write(output.resolve(TRACE),trace);
            if(failure!=null)try(var writer=new PrintWriter(Files.newBufferedWriter(output.resolve(ERROR)))){
                failure.printStackTrace(writer);
            }
            Files.createFile(output.resolve(COMPLETE));
        } catch (Exception writing) {
            throw new IllegalStateException("Could not complete native zombie fixture",writing);
        }
    }

    private static void require(boolean condition,String message) {
        if(!condition)throw new IllegalStateException(message);
    }
}
