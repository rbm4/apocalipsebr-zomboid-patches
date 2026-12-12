package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanPlayerDamage;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.state.HumanMutation;
import cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore;
import cloud.apocalipse.pz.agent.features.npc.tasks.AssignedTaskModule;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanTaskCommand;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.ai.State;
import zombie.ai.states.player.PlayerMovementState;
import zombie.characters.BodyDamage.BodyPartType;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkPlayerVariables;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.iso.IsoDirections;
import zombie.iso.Vector2;
import zombie.network.ServerMap;
import zombie.network.GameClient;
import zombie.network.fields.character.CharacterID;
import zombie.network.packets.actions.StatePacket;
import zombie.network.packets.character.PlayerInjuriesPacket;
import zombie.network.packets.character.PlayerPacketReliable;
import zombie.pathfind.PolygonalMap2;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Drives authored tasks through the production tick and decodes emitted packet bodies with vanilla readers. */
public final class NpcHumanStrideProbe {
    public static final String PROPERTY = "pz.it.npcHumanStride";
    public static final String REQUEST = "npc-human-stride-request";
    public static final String COMPLETE = "npc-human-stride-complete";
    public static final String ERROR = "npc-human-stride-error.txt";
    private static final String KEY = "integration-human-stride";
    private static final String[] PACES = {"walk", "run", "sprint", "sprint", "sprint", "run"};
    private static final String[] STATES = {"movement", "run", "sprint", "movement", "movement", "run"};
    private static final List<String> trace = new ArrayList<>();
    private static final Vector2 root = new Vector2();
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static long started;
    private static boolean done, registered;
    private static int phase, startX, y, strideSamples;
    private static float previousX;
    private static Object human, movement;
    private static IsoPlayer player;
    private static AssignedTaskModule task;
    private static Method snapshot, gait, movementPacket;
    private static Constructor<?> gaitPacket;

    private NpcHumanStrideProbe() { }

    static void install(Path directory, Instrumentation instrumentation) {
        output = directory;
        cells = StreamingWorkload.from(new Properties()).cells();
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named("zombie.network.ServerMap"))
            .transform((builder,type,loader,module,domain) -> builder.visit(Advice.to(Tick.class)
                .on(named("preupdate").and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }

    public static final class Tick {
        @Advice.OnMethodExit public static void exit(@Advice.This Object map) { onTick((ServerMap) map); }
    }

    public static void onTick(ServerMap map) {
        if (done || started == 0 && !Files.isRegularFile(output.resolve(REQUEST))) return;
        if (started == 0) started = System.nanoTime();
        try {
            require(System.nanoTime() - started < 90_000_000_000L, "Timed out in phase " + phase);
            StreamingProbe.keepCellsRelevant(map, cells);
            if (!registered) {
                if (ServerHumanFactory.ready() && StreamingProbe.countChunks(map,cells) >= 256) setup(map);
                return;
            }
            var status = task.snapshot().status();
            require(status != AssignedTaskModule.Status.FAILED, "Route failed: " + task.snapshot().reason());
            float x = player.getX();
            if (status == AssignedTaskModule.Status.SUCCEEDED) {
                require(strideSamples >= 4, "Insufficient native stride samples in phase " + phase + ": " + strideSamples);
                verifyPackets(false, false);
                if (++phase == PACES.length) finish(null);
                else assign();
                return;
            }
            if (x == previousX) return;
            float delta = Math.abs(x - previousX);
            previousX = x;
            require(Math.abs(player.getY() - (y + .5F)) < .001F, "Left the checked route");
            require(player.getCurrentSquare() == map.getGridSquare(player.getXi(), y, 0), "Lost route square ownership");
            require(STATES[phase].equalsIgnoreCase(player.getAdvancedAnimator().getCurrentStateName()), "Wrong native locomotion state");
            float rootLength = player.getAnimationPlayer().getDeferredMovement(root, false).getLength();
            var tracks = player.getAnimationPlayer().getMultiTrack().getTracks();
            boolean expectedTrack = tracks.stream().anyMatch(track -> track.getBlendFieldWeight() > .1F && switch (phase) {
                case 0 -> track.getName().equals("Bob_Walk");
                case 1, 5 -> track.getName().equals("Bob_Run");
                case 2 -> track.getName().equals("Bob_Sprint");
                case 3 -> track.getName().contains("LimpR");
                default -> track.getName().contains("LimpL");
            });
            trace.add(phase + "," + x + "," + delta + "," + rootLength + "," + expectedTrack + ","
                + player.getVariableFloat("WalkInjury", 0));
            if (expectedTrack && rootLength > .002F && Math.abs(delta - rootLength) < .001F) {
                if (strideSamples++ == 0) verifyPackets(phase == 1 || phase == 5, phase == 2);
            }
        } catch (Exception | AssertionError | LinkageError failure) {
            finish(failure);
        }
    }

    private static void setup(ServerMap map) throws Exception {
        var cell = cells.getFirst();
        boolean found = false;
        for (int row = cell.y()*64 + 1; row < (cell.y()+1)*64 - 1 && !found; row++) {
            for (int col = cell.x()*64 + 1; col < (cell.x()+1)*64 - 10; col++) {
                if (openStrip(map, col, row)) {
                    startX = col;
                    y = row;
                    found = true;
                    break;
                }
            }
        }
        require(found, "No open route fixture");
        ServerHumanProfiles.registry().register(new HumanProfile(KEY,1,"modules",Map.of(),"","none",false,false,
            List.of(new HumanModuleBinding("assigned-task",100,100,Map.of())),8,100,true,
            List.of(new WalkingPatternSpec("background","area-wander",16,List.of()))));
        var factory = ServerHumanFactory.getInstance();
        factory.registerDormant(new ServerHumanDefinition(KEY,KEY,"Integration Human Stride",
            startX+.5F,y+.5F,0,IsoDirections.E,false,"HospitalPatient",KEY));
        registered = true;
        factory.activate(KEY);
        human = ((Map<?,?>) field(factory, "humans")).get(KEY);
        player = (IsoPlayer) field(human, "player");
        movement = field(human, "movement");
        snapshot = method(movement.getClass(), "snapshot");
        gait = method(snapshot.getReturnType(), "gait");
        movementPacket = method(Class.forName("cloud.apocalipse.pz.agent.features.npc.ServerHumanTransport"),
            "movementPacket",human.getClass(),snapshot.getReturnType());
        gaitPacket = Class.forName("cloud.apocalipse.pz.agent.features.npc.ServerHumanGaitPacket")
            .getDeclaredConstructor(IsoPlayer.class, gait.getReturnType());
        gaitPacket.setAccessible(true);
        task = (AssignedTaskModule) method(Class.forName("cloud.apocalipse.pz.agent.features.npc.ServerHumanTasks"),
            "module",human.getClass()).invoke(null,human);
        trace.add("phase,x,stepTiles,rootTiles,expectedTrack,walkInjury");
        assign();
    }

    private static boolean openStrip(ServerMap map, int x, int y) {
        for (int offset = 0; offset <= 8; offset++) {
            var square = map.getGridSquare(x+offset,y,0);
            if (square == null || square.getRoom() != null || !square.isFree(false)
                || !square.TreatAsSolidFloor() || square.HasStairs() || square.HasTree()) return false;
        }
        return !PolygonalMap2.instance.lineClearCollide(x+.5F,y+.5F,x+8.5F,y+.5F,0,null,false,true);
    }

    private static void assign() throws ReflectiveOperationException {
        if (phase >= 3) {
            var body = player.getBodyDamage();
            if (phase >= 4) {
                if (phase == 4) body.getBodyPart(BodyPartType.Foot_L).RestoreToFullHealth();
                ((HumanStateStore) field(human, "state")).dispatch(new HumanMutation.Treat(1,0,0));
            }
            float before = ServerHumanPlayerDamage.health(player);
            float legBefore = ServerHumanPlayerDamage.legInjury(player);
            // Vanilla's signed aggregate starts at Groin before alternating
            // across six limb entries. Keep the game's sign convention.
            var wound = body.getBodyPart(switch (phase) {
                case 3 -> BodyPartType.Foot_L;
                case 4 -> BodyPartType.Foot_R;
                default -> BodyPartType.Hand_L;
            });
            wound.setScratchTime(90F);
            wound.ReduceHealth(20F);
            ServerHumanPlayerDamage.importLoss(player,player,null,before,legBefore);
        }
        strideSamples = 0;
        previousX = player.getX();
        int destination = startX + (phase % 2 == 0 ? 8 : 0);
        task.assign(new HumanTaskCommand(HumanTaskCommand.Kind.MOVE_TO,
            Map.of("x",Integer.toString(destination),"y",Integer.toString(y),"z","0","pace",PACES[phase])),null);
    }

    private static void verifyPackets(boolean running, boolean sprinting) throws Exception {
        Object motion = snapshot.invoke(movement);
        var wire = ByteBuffer.allocate(2048);
        var injuryWire = ByteBuffer.allocate(128);
        var outgoing = (PlayerPacketReliable) movementPacket.invoke(null,human,motion);
        outgoing.write(new ByteBufferWriter(wire));
        wire.flip();
        var injuries = new PlayerInjuriesPacket();
        injuries.setData(player);
        injuries.write(new ByteBufferWriter(injuryWire));
        injuryWire.flip();
        var network = player.getNetworkCharacterAI();
        float expectedWalk = network.walkSpeed;
        float expectedRun = network.runSpeed;
        float expectedBlendSpeed = running || sprinting ? expectedRun : expectedWalk;
        network.walkSpeed = -100;
        network.runSpeed = -100;
        var decoded = new PlayerPacketReliable();
        boolean client = GameClient.client;
        var oldPlayer = GameClient.IDToPlayerMap.put(player.getOnlineID(),player);
        try {
            // Exercise the real client-side player-ID decoder without a client JVM.
            GameClient.client = true;
            decoded.parse(new ByteBufferReader(wire),null);
            new PlayerInjuriesPacket().parse(new ByteBufferReader(injuryWire),null);
        } finally {
            GameClient.client = client;
            if (oldPlayer == null) GameClient.IDToPlayerMap.remove(player.getOnlineID());
            else GameClient.IDToPlayerMap.put(player.getOnlineID(),oldPlayer);
        }
        require(decoded.player.getPlayer() == player, "Client failed to resolve the announced NPC ID");
        require(!wire.hasRemaining(), "Unexpected movement bytes");
        require(!injuryWire.hasRemaining() && network.walkSpeed == expectedWalk && network.runSpeed == expectedRun,
            "Injury packet did not carry the cached locomotion scales");
        require(decoded.prediction.x == player.getX() && decoded.prediction.y == player.getY(), "Wrong packet position");
        boolean expectedMoving = !gait.invoke(motion).toString().equals("IDLE");
        NetworkPlayerVariables.setBooleanVariables(player, decoded.booleanVariables);
        player.setVariable("WalkInjury", -100F);
        player.setVariable("WalkSpeed", -100F);
        decoded.variables.apply(player);
        require(player.isRunning() == running && player.isSprinting() == sprinting, "Wrong movement flags");
        require(network.moving == expectedMoving, "Wrong native movement bit");
        require(player.getVariableFloat("WalkSpeed", 0) == expectedBlendSpeed, "Wrong movement blend speed");
        float injury = player.getVariableFloat("WalkInjury", 0);
        require(phase == 3 ? injury > .1F : phase == 4 ? injury < -.1F : injury == 0,
            "Wrong signed injury in movement payload: " + injury);

        wire.clear();
        ((StatePacket) gaitPacket.newInstance(player,gait.invoke(motion))).write(new ByteBufferWriter(wire));
        wire.flip();
        var state = new StatePacket();
        state.parse(new ByteBufferReader(wire), null);
        require(!wire.hasRemaining() && state.getState() == PlayerMovementState.instance(), "Wrong movement state layout");
        // Normally CharacterID resolves against the observer's player map.
        ((CharacterID) field(state,"characterId")).set(player);
        state.apply();
        require(player.get(PlayerMovementState.RUN) == running && player.get(PlayerMovementState.SPRINT) == sprinting,
            "State packet omitted the native locomotion parameters");
        PlayerMovementState.instance().setParams(player,State.Stage.Enter);
        require(player.isRunning() == running && player.isSprinting() == sprinting, "Native transition lost gait");
    }

    private static Object field(Object object, String name) throws ReflectiveOperationException {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws ReflectiveOperationException {
        var method = type.getDeclaredMethod(name,parameters);
        method.setAccessible(true);
        return method;
    }

    private static void finish(Throwable failure) {
        done = true;
        try {
            if (registered) ServerHumanFactory.getInstance().remove(KEY);
            Files.write(output.resolve("npc-human-stride.csv"),trace);
            if (failure != null) {
                try (var writer = new PrintWriter(Files.newBufferedWriter(output.resolve(ERROR)))) {
                    failure.printStackTrace(writer);
                }
            }
            Files.createFile(output.resolve(COMPLETE));
        } catch (Exception writeFailure) {
            writeFailure.printStackTrace();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
