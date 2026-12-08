package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.movement.DestinationRoutePlanner;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.GameTime;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.BuildingDef;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Advances the isolated clock and observes the regular indoor-wander module. */
public final class NpcIndoorRoutineProbe {
    public static final String PROPERTY="pz.it.npcIndoorRoutine";
    public static final String REQUEST="npc-indoor-routine-request";
    public static final String COMPLETE="npc-indoor-routine-complete";
    public static final String ERROR="npc-indoor-routine-error.txt";
    public static final String TRACE="npc-indoor-routine.csv";
    private static final String KEY="integration-indoor-resident";
    private static final List<String> trace=new ArrayList<>();
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static long started;
    private static IsoGridSquare home;
    private static IsoPlayer player;
    private static float previousTime;
    private static boolean registered, clockChanged, done, traversed;
    private static int phase, stableFrames;
    private static float lastX,lastY,lastZ;

    private NpcIndoorRoutineProbe() { }
    static void install(Path directory,Instrumentation instrumentation) {
        output=directory;
        cells=new ArrayList<>(StreamingWorkload.from(new Properties()).cells());
        cells.addAll(List.of(new StreamingWorkload.Cell(165,154),new StreamingWorkload.Cell(166,154)));
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named("zombie.network.ServerMap"))
            .transform((builder,type,loader,module,domain)->builder.visit(Advice.to(Tick.class)
                .on(named("preupdate").and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }
    public static final class Tick {
        @Advice.OnMethodExit public static void exit(@Advice.This Object map) { onTick((ServerMap)map); }
    }

    public static void onTick(ServerMap map) {
        if (done || started==0 && !Files.isRegularFile(output.resolve(REQUEST))) return;
        if (started==0) started=System.nanoTime();
        try {
            require(System.nanoTime()-started<65_000_000_000L,"Timed out in routine phase "+phase);
            StreamingProbe.keepCellsRelevant(map,cells);
            if (player==null) {
                if (ServerHumanFactory.ready() && StreamingProbe.countChunks(map,cells)>=64*cells.size()) start(map);
                return;
            }
            var square=map.getGridSquare(player.getXi(),player.getYi(),player.getZi());
            String name=roomName(square);
            float x=player.getX(), y=player.getY(), z=player.getZ();
            trace.add(phase+","+GameTime.getInstance().getTimeOfDay()+","+x+","+y+","+z+","+name);
            if (z!=Math.floor(z)) traversed=true;
            require(square!=null && (square.getBuildingDef()==home.getBuildingDef() || z!=Math.floor(z) && square.HasStairs()),
                "Resident left the assigned building");
            if (x==lastX && y==lastY && z==lastZ) stableFrames++;
            else stableFrames=0;
            lastX=x; lastY=y; lastZ=z;
            if (phase==0) {
                require(z==home.getZ(),"Resident changed floors during the daytime dwell");
                if (stableFrames>=18) advance(21);
            } else if (phase==1 && traversed && stableFrames>=5 && z==1 && name.contains("bedroom")) {
                advance(8);
            } else if (phase==2 && traversed && stableFrames>=5 && z==0 && daytime(name)) {
                finish(null);
            }
        } catch (Exception | AssertionError | LinkageError failure) {
            finish(failure);
        }
    }

    private static void advance(float hour) {
        phase++;
        stableFrames=0;
        traversed=false;
        GameTime.getInstance().setTimeOfDay(hour);
    }

    private static void start(ServerMap map) throws ReflectiveOperationException {
        home=findHome(map);
        previousTime=GameTime.getInstance().getTimeOfDay();
        GameTime.getInstance().setTimeOfDay(12);
        clockChanged=true;
        var factory=ServerHumanFactory.getInstance();
        ServerHumanProfiles.registry().register(new HumanProfile(KEY,1,"modules",Map.of(),"","none",false,false,
            List.of(new HumanModuleBinding("walk",100,100,Map.of("pauseMs",0L))),8,100,true));
        factory.registerDormant(new ServerHumanDefinition(KEY,KEY,"Integration Indoor Resident",
            home.getX()+.5f,home.getY()+.5f,0,IsoDirections.N,false,"PrivateMilitia",KEY));
        registered=true;
        factory.activate(KEY);
        var humans=factory.getClass().getDeclaredField("humans");
        humans.setAccessible(true);
        var actor=((Map<?,?>)humans.get(factory)).get(KEY);
        var body=actor.getClass().getDeclaredField("player");
        body.setAccessible(true);
        player=(IsoPlayer)body.get(actor);
        trace.add("phase,hour,x,y,z,room");
    }

    private static IsoGridSquare findHome(ServerMap map) {
        for (var cell:cells) {
            for (int y=cell.y()*64;y<(cell.y()+1)*64;y++) {
                for (int x=cell.x()*64;x<(cell.x()+1)*64;x++) {
                    var square=map.getGridSquare(x,y,0);
                    if (square==null || !daytime(roomName(square)) || square.getBuildingDef()==null || square.HasStairs()
                        || !square.isFree(false) || !PolygonalMap2.instance.canStandAt(x+.5f,y+.5f,0,null,false,true)) continue;
                    var rooms=square.getBuildingDef().getRooms();
                    boolean bedroom=rooms.stream().anyMatch(r->r.getZ()==1 && r.getName().toLowerCase(Locale.ROOT).contains("bedroom"));
                    boolean downstairsBedroom=rooms.stream().anyMatch(r->r.getZ()!=1 && r.getName().toLowerCase(Locale.ROOT).contains("bedroom"));
                    if (bedroom && !downstairsBedroom && hasIndoorFlight(map,square)) return square;
                }
            }
        }
        throw new IllegalStateException("No loaded house with a downstairs day room and upstairs bedroom");
    }

    private static boolean hasIndoorFlight(ServerMap map,IsoGridSquare home) {
        BuildingDef building=home.getBuildingDef();
        for (int y=building.getY();y<building.getY2();y++) {
            for (int x=building.getX();x<building.getX2();x++) {
                var top=map.getGridSquare(x,y,0);
                if (top==null) continue;
                var kind=top.getStairs();
                if (kind!=IsoObjectType.stairsTN && kind!=IsoObjectType.stairsTW) continue;
                int dx=kind==IsoObjectType.stairsTW?-1:0,dy=kind==IsoObjectType.stairsTN?-1:0;
                var entry=map.getGridSquare(x-3*dx,y-3*dy,0);
                var exit=map.getGridSquare(x+dx,y+dy,1);
                if (entry!=null && exit!=null && entry.getBuildingDef()==building && exit.getBuildingDef()==building
                    && entry.isFree(false) && exit.isFree(false) && flatRoute(map,building,home,entry))
                    return true;
            }
        }
        return false;
    }

    private static boolean flatRoute(ServerMap map,BuildingDef building,IsoGridSquare from,IsoGridSquare to) {
        int z=from.getZ();
        var grid=new MovementGrid() {
            @Override public boolean available() { return true; }
            @Override public boolean walkable(Tile tile) {
                var square=map.getGridSquare(tile.x(),tile.y(),z);
                return square!=null && square.getBuildingDef()==building && square.isFree(false)
                    && square.TreatAsSolidFloor() && !square.HasStairs();
            }
            @Override public boolean connected(Tile a,Tile b) {
                return !map.getGridSquare(a.x(),a.y(),z).testCollideAdjacentAdvanced(b.x()-a.x(),b.y()-a.y(),0,false)
                    && !PolygonalMap2.instance.lineClearCollide(a.x()+.5f,a.y()+.5f,b.x()+.5f,b.y()+.5f,z,null,false,true);
            }
        };
        return !DestinationRoutePlanner.plan(grid,new Tile(from.getX(),from.getY()),new Tile(to.getX(),to.getY())).isEmpty();
    }
    private static String roomName(IsoGridSquare square) {
        var room=square==null?null:square.getRoomDef();
        return room==null?"":room.getName().toLowerCase(Locale.ROOT);
    }
    private static boolean daytime(String name) {
        return name.contains("livingroom") || name.contains("diningroom") || name.contains("kitchen");
    }
    private static void require(boolean condition,String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    private static void finish(Throwable failure) {
        done=true;
        try {
            if (clockChanged) GameTime.getInstance().setTimeOfDay(previousTime);
            if (registered) ServerHumanFactory.getInstance().remove(KEY);
        } catch (RuntimeException cleanup) {
            if (failure==null) failure=cleanup;
            else failure.addSuppressed(cleanup);
        }
        try {
            Files.write(output.resolve(TRACE),trace);
            if (failure!=null) try (var writer=new PrintWriter(Files.newBufferedWriter(output.resolve(ERROR)))) {
                failure.printStackTrace(writer);
            }
            Files.createFile(output.resolve(COMPLETE));
        } catch (Exception writing) {
            throw new IllegalStateException("Could not finish indoor routine assertion",writing);
        }
    }
}
