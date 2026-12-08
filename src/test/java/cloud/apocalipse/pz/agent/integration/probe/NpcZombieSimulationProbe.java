package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanCheats;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.survival.SurvivalSettings;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController;
import java.lang.instrument.Instrumentation;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.VirtualZombieManager;
import zombie.characters.IsoZombie;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Observes NPC encounter authority and native zombie updates in the disposable dedicated server. */
public final class NpcZombieSimulationProbe {
    public static final String PROPERTY = "pz.it.npcZombieSimulation";
    public static final String SPRINT = "pz.it.npcZombieSprint";
    public static final String SPRINT_NODE = "ApocbrIntegrationSprintLunge";
    public static final String REQUEST = "npc-zombie-request";
    public static final String COMPLETE = "npc-zombie-complete";
    public static final String ERROR = "npc-zombie-error.txt";
    public static final String TRACE = "npc-zombie-trace.txt";
    private static final String NPC = "integration-zombie-victim";
    private static final String PROFILE = "integration-zombie-victim-profile";
    private static final List<String> trace = new ArrayList<>();
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static long started;
    private static boolean registered, done, walked, lunged, attacked, damaged, customLunge;
    private static IsoZombie subject, sentinel;
    private static int subjectUpdates, sentinelUpdates;
    private static int previousUpdates;
    private static int releaseUpdates=-1;
    private static int releaseFrames;
    private static float previousX, previousY, distance;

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
        if (body == subject) subjectUpdates++;
        if (body == sentinel) sentinelUpdates++;
    }

    public static void onTick(Object serverMap) {
        if (done || started == 0 && !Files.isRegularFile(output.resolve(REQUEST))) return;
        if (started == 0) started = System.nanoTime();
        var map = (ServerMap) serverMap;
        try {
            if (System.nanoTime()-started > Duration.ofSeconds(40).toNanos()) {
                throw new IllegalStateException("Timed out waiting for native walk, lunge and attack against an NPC");
            }
            StreamingProbe.keepCellsRelevant(map, cells);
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
            distance += step;
            previousX=x;previousY=y;
            float health=ServerHumanFactory.getInstance().state(NPC).vitals().health();
            trace.add(subjectUpdates + "," + state + "," + x + "," + y + "," + step + "," + health + "," + sentinelUpdates
                + "," + String.join("|", nodes) + "," + subject.getActionContext().getCurrentStateName()
                + "," + subject.getVariableBoolean("bAttack") + "," + subject.isFacingTarget()
                + "," + subject.vectorToTarget.getLength() + "," + subject.getAttackOutcome() + "," + subject.getTargetSeenTime());
            damaged |= health < 1;
            if (damaged && !"attack".equals(state)) {
                require(controller.nativeSimulation(subject), "NPC zombie lost native authority before striking");
                require(walked && lunged && attacked && distance > 3, "Native encounter did not walk, lunge, and attack");
                require(!Boolean.getBoolean(SPRINT) || customLunge, "Native animator did not select the custom sprint lunge node");
                require(ServerHumanFactory.getInstance().deactivate(NPC),"NPC victim did not deactivate");
                releaseUpdates=subjectUpdates;
            }
        } catch (Exception | AssertionError | LinkageError failure) {
            finish(failure);
        }
    }

    private static void startEncounter(ServerMap map) {
        var cell = cells.getFirst();
        IsoGridSquare start = null;
        for (int y=cell.y()*64+1; y<(cell.y()+1)*64-1 && start==null; y++) {
            for (int x=cell.x()*64+1; x<(cell.x()+1)*64-23; x++) {
                if (openStrip(map,x,y)) { start=map.getGridSquare(x,y,0); break; }
            }
        }
        require(start!=null,"No clear outdoor zombie fixture strip");
        int x=start.getX(), y=start.getY();
        var factory=ServerHumanFactory.getInstance();
        ServerHumanProfiles.registry().register(new HumanProfile(PROFILE,1,"modules",Map.of(),"","none",false,false,
            List.of(),8,100,true,List.of(),new HumanCheats(false,false,false),SurvivalSettings.DEFAULT));
        factory.registerDormant(new ServerHumanDefinition(NPC,NPC,"Integration Zombie Victim",
            x+5.5f,y+.5f,0,IsoDirections.W,false,"HospitalPatient",PROFILE));
        registered=true;
        factory.activate(NPC);
        subject=spawn(start);
        subject.setWalkType(Boolean.getBoolean(SPRINT) ? "sprint1" : "2");
        subject.setSpeedTypeFromWalkType();
        subject.setSpeedMod(1F);
        sentinel=spawn(map.getGridSquare(x+20,y,0));
        previousX=subject.getX();previousY=subject.getY();
        trace.add("nativeUpdates,state,x,y,stepTiles,npcHealth,uncontrolledUpdates,animationNodes,actionState,attackIntent,facingTarget,targetDistance,attackOutcome,targetSeenSeconds");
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
