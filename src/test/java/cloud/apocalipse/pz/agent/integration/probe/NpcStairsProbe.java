package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanSenses;
import zombie.VirtualZombieManager;
import zombie.ai.states.ThumpState;
import zombie.characters.IsoZombie;
import zombie.iso.LosUtil;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.tasks.AssignedTaskModule;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanTaskCommand;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.network.ServerMap;
import zombie.network.packets.character.PlayerPacketReliable;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Issues real MOVE_TO tasks on the simulation thread; no production test API is installed. */
public final class NpcStairsProbe {
    public static final String PROPERTY="pz.it.npcStairs";
    public static final String REQUEST="npc-stairs-request";
    public static final String TRACE="npc-stairs-trace.csv";
    public static final String ERROR="npc-stairs-error.txt";
    public static final String COMPLETE="npc-stairs-complete";
    private static final String PROFILE="integration-stairs";
    private static final String BLOCKER=PROFILE+"-blocker";
    private static final List<String> trace=new ArrayList<>();
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static long started;
    private static boolean done;
    private static List<Flight> flights;
    private static int index;
    private static String actor;
    private static IsoPlayer player;
    private static AssignedTaskModule task;
    private static HumanActuator actuator;
    private static Object human;
    private static Object movement;
    private static Method snapshot;
    private static Method movementPacket;
    private static boolean up, cancelled;
    private static boolean blocker;
    private static int pausedFrames, heightSamples;
    private static float previousZ;
    private static Object perception;
    private static Method senses, resolve;
    private static IsoZombie visibleZombie, occludedZombie;
    private static boolean sawBeforeLanding;
    private static IsoZombie stairObstruction;
    private static boolean testingRecovery, reversed, retriedAfterCooldown;
    private static long settledAt;

    private record Flight(IsoGridSquare lower,IsoGridSquare upper,IsoDirections direction) { }
    private NpcStairsProbe() { }

    static void install(Path directory,Instrumentation instrumentation) {
        output=directory;
        cells=StreamingWorkload.from(new Properties()).cells();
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
            require(System.nanoTime()-started<65_000_000_000L,"Timed out waiting for stair tasks");
            StreamingProbe.keepCellsRelevant(map,cells);
            if (flights==null) {
                if (!ServerHumanFactory.ready() || StreamingProbe.countChunks(map,cells)<256) return;
                flights=List.of(find(map,true),find(map,false));
                ServerHumanProfiles.registry().register(new HumanProfile(PROFILE,1,"modules",Map.of(),"","none",false,false,
                    List.of(new HumanModuleBinding("assigned-task",100,100,Map.of())),8,100,true,
                    List.of(new WalkingPatternSpec("background","area-wander",16,List.of()))));
                trace.add("orientation,direction,status,x,y,z,squareZ,packetZ");
                start();
                return;
            }
            var flight=flights.get(index);
            var status=task.snapshot().status();
            float z=player.getZ();
            float packetZ=((PlayerPacketReliable)movementPacket.invoke(null,human,snapshot.invoke(movement))).prediction.z;
            var square=player.getCurrentSquare();
            trace.add(flight.direction()+","+(up?"up":"down")+","+status+","+player.getX()+","+player.getY()+","+z
                +","+(square==null?"":square.getZ())+","+packetZ);
            require(packetZ==z,"Movement packet lost fractional Z");
            if (testingRecovery) {
                checkRecovery(flight,z,square,status);
                return;
            }
            require(status!=AssignedTaskModule.Status.FAILED,"MOVE_TO failed: "+task.snapshot().reason());
            if (pausedFrames>0) {
                require(z==previousZ,"Cancelled stair motion kept moving");
                if (--pausedFrames==0) {
                    if (index==0) blockLanding(flight);
                    task.resume(null,System.nanoTime(),actuator);
                    assign(flight.upper());
                }
                return;
            }
            if (z!=previousZ) {
                require(up?z>previousZ:z<previousZ,"Height moved in the wrong direction");
                require(Math.abs(z-previousZ)<.30f,"NPC jumped between floors");
                if (z>flight.lower().getZ() && z<flight.upper().getZ()) {
                    heightSamples++;
                    require(square!=null && square.HasStairs() && square.getX()==player.getXi()
                        && square.getY()==player.getYi(),"Fractional position did not own its stair square");
                    if (up && !cancelled && heightSamples>=3) {
                        task.suspend(System.nanoTime(),actuator);
                        cancelled=true;
                        pausedFrames=3;
                    }
                }
                previousZ=z;
            }
            if (!up && z>flight.lower().getZ() && z<flight.upper().getZ()) checkStairSight();
            if (status!=AssignedTaskModule.Status.SUCCEEDED) return;
            var landing=up?flight.upper():flight.lower();
            require(heightSamples>=8 && player.getCurrentSquare()==landing && z==landing.getZ(),
                "Stair task did not settle on its landing");
            if (blocker) {
                var factory = ServerHumanFactory.getInstance();
                var peer = ((Map<?, ?>)field(factory, "humans")).get(BLOCKER);
                var peerBody = (IsoPlayer)field(peer, "player");
                // An idle detached actor owns coordinates without necessarily owning a native square reference.
                require(peerBody.getXi() == landing.x && peerBody.getYi() == landing.y && peerBody.getZi() == landing.z,
                    "Peer NPC did not remain on the target landing");
                require(factory.remove(BLOCKER), "Failed to remove the landing peer");
                blocker = false;
            }
            var territory=field(human,"territory");
            var contains=territory.getClass().getDeclaredMethod("contains",float.class,float.class,float.class);
            contains.setAccessible(true);
            require((boolean)contains.invoke(territory,player.getX(),player.getY(),z),
                "Combat territory excluded the actor's current landing");
            float otherFloor=(up?flight.lower():flight.upper()).getZ();
            require(!(boolean)contains.invoke(territory,player.getX(),player.getY(),otherFloor),
                "Combat territory accepted a target on the other floor");
            if (up) {
                up=false;
                heightSamples=0;
                prepareStairTargets(map,flight);
                assign(flight.lower());
            } else {
                require(sawBeforeLanding,"NPC never saw the visible lower-floor zombie from the stairs");
                clearStairTargets();
                if (index+1==flights.size()) {
                    testingRecovery=true;
                    up=true;
                    assign(flight.upper());
                } else {
                    require(ServerHumanFactory.getInstance().remove(actor),"Failed to remove stair fixture");
                    actor=null;
                    index++;
                    start();
                }
            }
        } catch (Exception | AssertionError | LinkageError failure) {
            finish(failure);
        }
    }

    private static void checkRecovery(Flight flight,float z,IsoGridSquare square,AssignedTaskModule.Status status) {
        require(Math.abs(z-previousZ)<.30f,"Blocked flight recovery jumped between floors");
        if (stairObstruction==null && z>flight.lower().z+.25f)
            stairObstruction=spawnStairTarget(flight.upper());
        if (stairObstruction!=null) {
            require(stairObstruction.getCurrentSquare()==flight.upper(),"Zombie left the blocked landing");
            require(z<flight.upper().z,"NPC crossed into the occupied landing");
            if (z<previousZ) reversed=true;
            if (reversed && square==flight.lower() && z==flight.lower().z) {
                boolean centered=Math.abs(player.getX()-square.x-.5f)<.01f && Math.abs(player.getY()-square.y-.5f)<.01f;
                require(centered || settledAt==0,"NPC left the entry landing for the refused flight");
                if (!centered) { previousZ=z; return; }
                if (settledAt==0) {
                    require(status==AssignedTaskModule.Status.FAILED,"Blocked order survived its retreat");
                    settledAt=System.nanoTime();
                    trace.add("# backed off blocked flight and settled on entry landing");
                    assign(flight.upper());
                } else if (!retriedAfterCooldown && System.nanoTime()-settledAt>=6_000_000_000L) {
                    require(status==AssignedTaskModule.Status.FAILED,"Immediate retry did not fail");
                    retriedAfterCooldown=true;
                    assign(flight.upper());
                } else if (retriedAfterCooldown && status==AssignedTaskModule.Status.FAILED) {
                    finish(null);
                }
            } else require(settledAt==0,"NPC reentered the occupied flight");
        }
        previousZ=z;
    }

    private static void start() throws ReflectiveOperationException {
        var flight=flights.get(index);
        var lower=flight.lower();
        actor=PROFILE+"-"+index;
        var factory=ServerHumanFactory.getInstance();
        factory.registerDormant(new ServerHumanDefinition(actor,actor,"Integration Stairs "+index,
            lower.getX()+.5f,lower.getY()+.5f,lower.getZ(),flight.direction(),false,"PrivateMilitia",PROFILE));
        factory.activate(actor);
        human=((Map<?,?>)field(factory,"humans")).get(actor);
        player=(IsoPlayer)field(human,"player");
        actuator=(HumanActuator)field(human,"actuator");
        movement=field(human,"movement");
        perception=field(human,"perception");
        senses=perception.getClass().getDeclaredMethod("snapshot");
        senses.setAccessible(true);
        resolve=perception.getClass().getDeclaredMethod("resolveZombie",HumanSenses.Identity.class);
        resolve.setAccessible(true);
        snapshot=movement.getClass().getDeclaredMethod("snapshot");
        snapshot.setAccessible(true);
        var transport=Class.forName("cloud.apocalipse.pz.agent.features.npc.ServerHumanTransport");
        movementPacket=transport.getDeclaredMethod("movementPacket",human.getClass(),snapshot.getReturnType());
        movementPacket.setAccessible(true);
        var tasks=Class.forName("cloud.apocalipse.pz.agent.features.npc.ServerHumanTasks");
        var module=tasks.getDeclaredMethod("module",human.getClass());
        module.setAccessible(true);
        task=(AssignedTaskModule)module.invoke(null,human);
        up=true;
        cancelled=false;
        previousZ=player.getZ();
        heightSamples=0;
        assign(flight.upper());
    }

    private static Object field(Object receiver,String name) throws ReflectiveOperationException {
        var field=receiver.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(receiver);
    }
    private static void blockLanding(Flight flight) {
        var square=flight.upper();
        var factory=ServerHumanFactory.getInstance();
        factory.registerDormant(new ServerHumanDefinition(BLOCKER,BLOCKER,"Integration Stair Blocker",
            square.getX()+.5f,square.getY()+.5f,square.getZ(),flight.direction(),false,"PrivateMilitia",PROFILE));
        factory.activate(BLOCKER);
        blocker=true;
    }
    private static void assign(IsoGridSquare square) {
        task.assign(new HumanTaskCommand(HumanTaskCommand.Kind.MOVE_TO,Map.of("x",Integer.toString(square.getX()),
            "y",Integer.toString(square.getY()),"z",Integer.toString(square.getZ()))),null);
    }

    private static void prepareStairTargets(ServerMap map,Flight flight) {
        sawBeforeLanding=false;
        var lower=flight.lower();
        int dx=flight.direction()==IsoDirections.W?-1:0,dy=dx==0?-1:0;
        var treads=new ArrayList<IsoGridSquare>();
        for(int i=1;i<=3;i++)treads.add(map.getGridSquare(lower.getX()+dx*i,lower.getY()+dy*i,lower.getZ()));
        IsoGridSquare visible=null, occluded=null;
        for(int y=lower.getY()-4;y<=lower.getY()+4;y++)for(int x=lower.getX()-4;x<=lower.getX()+4;x++){
            int distance=Math.abs(x-lower.getX())+Math.abs(y-lower.getY());
            if(distance<2||distance>4)continue;
            var target=map.getGridSquare(x,y,lower.getZ());
            if(!landing(target)||!target.getMovingObjects().isEmpty())continue;
            if(visible==null&&clearSight(lower,target)&&treads.stream().anyMatch(tread->clearSight(tread,target)))visible=target;
            if(occluded==null&&!clearSight(lower,target)&&!clearSight(flight.upper(),target)
                &&treads.stream().noneMatch(tread->clearSight(tread,target)))occluded=target;
        }
        require(visible!=null,"No visible lower-floor stair target square");
        if(index==0)require(occluded!=null,"No occluded lower-floor stair target square");
        visibleZombie=spawnStairTarget(visible);
        if(occluded!=null)occludedZombie=spawnStairTarget(occluded);
    }
    private static boolean clearSight(IsoGridSquare from,IsoGridSquare to) {
        var result=LosUtil.lineClear(from.getCell(),from.getX(),from.getY(),from.getZ(),to.getX(),to.getY(),to.getZ(),false);
        return result!=LosUtil.TestResults.Blocked&&result!=LosUtil.TestResults.ClearThroughClosedDoor;
    }
    private static IsoZombie spawnStairTarget(IsoGridSquare square) {
        var manager=VirtualZombieManager.instance;
        var previous=List.copyOf(manager.choices);
        try {
            manager.choices.clear();
            manager.choices.add(square);
            var zombie=manager.createRealZombieAlways(IsoDirections.E,false);
            require(zombie!=null,"Could not spawn stair target");
            zombie.changeState(ThumpState.instance());
            return zombie;
        } finally {
            manager.choices.clear();
            manager.choices.addAll(previous);
        }
    }
    private static void checkStairSight() throws ReflectiveOperationException {
        var frame=(HumanSenses.Frame)senses.invoke(perception);
        for(var contact:frame.contacts()){
            if(contact.identity().kind()!=HumanSenses.Kind.ZOMBIE||!contact.visible())continue;
            require(occludedZombie==null||contact.identity().onlineId()!=occludedZombie.getOnlineID(),
                "NPC saw a zombie through an occluded landing");
            if(contact.identity().onlineId()==visibleZombie.getOnlineID()){
                if(!sawBeforeLanding)trace.add("# saw lower-floor zombie while descending at z="+player.getZ());
                sawBeforeLanding=true;
                require(resolve.invoke(perception,contact.identity())==null,"NPC could attack before reaching the landing");
            }
        }
    }
    private static void clearStairTargets() {
        if(visibleZombie!=null)VirtualZombieManager.instance.removeZombieFromWorld(visibleZombie);
        if(occludedZombie!=null)VirtualZombieManager.instance.removeZombieFromWorld(occludedZombie);
        visibleZombie=occludedZombie=null;
    }

    private static Flight find(ServerMap map,boolean north) {
        int dx=north?0:-1,dy=north?-1:0;
        for (var cell:cells) {
            for (int y=cell.y()*64;y<(cell.y()+1)*64;y++) {
                for (int x=cell.x()*64;x<(cell.x()+1)*64;x++) {
                    var top=map.getGridSquare(x,y,0);
                    if (top==null || top.getStairs()!=(north?IsoObjectType.stairsTN:IsoObjectType.stairsTW)) continue;
                    var middle=map.getGridSquare(x-dx,y-dy,0);
                    var bottom=map.getGridSquare(x-2*dx,y-2*dy,0);
                    if (middle==null || middle.getStairs()!=(north?IsoObjectType.stairsMN:IsoObjectType.stairsMW)
                        || bottom==null || bottom.getStairs()!=(north?IsoObjectType.stairsBN:IsoObjectType.stairsBW)) continue;
                    var lower=map.getGridSquare(x-3*dx,y-3*dy,0);
                    var upper=map.getGridSquare(x+dx,y+dy,1);
                    if (landing(lower) && landing(upper)) return new Flight(lower,upper,north?IsoDirections.N:IsoDirections.W);
                }
            }
        }
        throw new IllegalStateException("No stock "+(north?"north":"west")+" stair flight in loaded fixture");
    }

    private static boolean landing(IsoGridSquare square) {
        return square!=null && square.isFree(false) && square.TreatAsSolidFloor() && !square.HasStairs();
    }
    private static void require(boolean condition,String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    private static void finish(Throwable failure) {
        done=true;
        try {
            clearStairTargets();
            if (stairObstruction!=null) VirtualZombieManager.instance.removeZombieFromWorld(stairObstruction);
            if (blocker) ServerHumanFactory.getInstance().remove(BLOCKER);
            if (actor!=null) ServerHumanFactory.getInstance().remove(actor);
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
            throw new IllegalStateException("Could not finish stair fixture",writing);
        }
    }
}
