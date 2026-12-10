package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.npc.HumanLifecycle;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanProfiles;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.GameTime;
import zombie.characters.IsoPlayer;
import zombie.core.skinnedmodel.advancedanimation.AnimationSet;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.sprite.IsoSpriteManager;
import zombie.network.ServerMap;
import zombie.seating.SeatingManager;
import zombie.scripting.ScriptManager;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Drives an isolated fixture on the vanilla server thread and observes the NPC's autonomous updates. */
public final class NpcSeatingProbe {
    public static final String PROPERTY = "pz.it.npcSeating";
    public static final String SIMON_MOD_PROPERTY = "pz.it.npcSeatingSimonMod";
    public static final String LIFESTYLE_MOD_PROPERTY = "pz.it.npcSeatingLifestyleMod";
    public static final String LIFESTYLE_PROBE_PROPERTY = "pz.it.npcSeatingLifestyleGetUp";
    public enum Chair {
        STOCK("furniture_seating_indoor_02_0"),
        SIMON("furniture_seating_indoor_overgrown_01_Simon_MD_60");

        private final String sprite;
        Chair(String sprite) { this.sprite = sprite; }
        public String evidence(String suffix) {
            return "npc-seating-" + name().toLowerCase(java.util.Locale.ROOT) + "-" + suffix;
        }
    }

    private static final Duration LIMIT = Duration.ofSeconds(45);
    private static Path output;
    private static List<StreamingWorkload.Cell> cells;
    private static final List<Scenario> scenarios = List.of(new Scenario(Chair.STOCK), new Scenario(Chair.SIMON));
    private static final NightScenario night = new NightScenario();

    private NpcSeatingProbe() { }

    static void install(Path directory, Instrumentation instrumentation) {
        output = directory;
        cells = StreamingWorkload.from(new Properties()).cells();
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named("zombie.network.ServerMap"))
            .transform((dynamic, type, loader, module, domain) -> dynamic.visit(Advice.to(Tick.class)
                .on(named("preupdate").and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }

    public static final class Tick {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object map) { NpcSeatingProbe.onTick(map); }
    }

    public static void onTick(Object serverMap) {
        for (var scenario : scenarios) scenario.tick((ServerMap) serverMap);
        night.tick((ServerMap) serverMap);
    }

    private static final class NightScenario {
        private final List<String> keys = List.of("integration-night-first", "integration-night-second");
        private final List<IsoPlayer> actors = new ArrayList<>();
        private long started;
        private float previousHour = -1;
        private boolean morning, done;

        private void tick(ServerMap map) {
            if (done || !Files.isRegularFile(output.resolve("npc-night-rest-request"))) return;
            if (started == 0) started = System.nanoTime();
            try {
                require(System.nanoTime() - started <= LIMIT.toNanos(), "Timed out in night rest; morning=" + morning
                    + ", seats=" + actors.stream().map(actor -> actor.getXi() + "," + actor.getYi()
                    + ",ground=" + actor.isSitOnGround() + ",chair=" + actor.isSittingOnFurniture()).toList());
                StreamingProbe.keepCellsRelevant(map, cells);
                if (actors.isEmpty()) {
                    if (StreamingProbe.countChunks(map, cells) > 0 && ServerHumanFactory.ready()) activate(map);
                    return;
                }
                if (!morning && actors.stream().allMatch(IsoPlayer::isSitOnGround)) {
                    var first = actors.get(0);
                    var second = actors.get(1);
                    require(first.getXi() != second.getXi() || first.getYi() != second.getYi(),
                        "Night rest shared a ground square");
                    morning = true;
                    GameTime.getInstance().setTimeOfDay(7.5f);
                } else if (morning && actors.stream().noneMatch(IsoPlayer::isSitting)) {
                    finish(null);
                }
            } catch (Exception | AssertionError | LinkageError failure) {
                finish(failure);
            }
        }

        private void activate(ServerMap map) throws ReflectiveOperationException {
            var square = Scenario.findClearRoomSquare(map);
            var gameTime = GameTime.getInstance();
            previousHour = gameTime.getTimeOfDay();
            gameTime.setTimeOfDay(21);
            var profile = "integration-night-rest";
            ServerHumanProfiles.registry().register(new HumanProfile(profile, 1, "modules", Map.of(), "", "none",
                false, false, List.of(new HumanModuleBinding("night-rest", 500, 100, Map.of()),
                    new HumanModuleBinding("walk", 1000, 100, Map.of())), 1, 100, true));
            var factory = ServerHumanFactory.getInstance();
            var humans = ServerHumanFactory.class.getDeclaredField("humans");
            humans.setAccessible(true);
            for (String key : keys) {
                factory.registerDormant(new ServerHumanDefinition(key, key, key,
                    square.getX() + .5f, square.getY() + .5f, 0, IsoDirections.N, false, "PrivateMilitia", profile));
                factory.activate(key);
                var actor = ((Map<?, ?>) humans.get(factory)).get(key);
                var player = actor.getClass().getDeclaredField("player");
                player.setAccessible(true);
                actors.add((IsoPlayer) player.get(actor));
            }
        }

        private void finish(Throwable failure) {
            done = true;
            try {
                var factory = ServerHumanFactory.getInstance();
                for (String key : keys) if (factory.lifecycle(key) != null) factory.remove(key);
                if (previousHour >= 0) GameTime.getInstance().setTimeOfDay(previousHour);
            } catch (Exception | LinkageError cleanup) {
                if (failure == null) failure = cleanup;
                else failure.addSuppressed(cleanup);
            }
            try {
                if (failure != null) {
                    try (var writer = new PrintWriter(Files.newBufferedWriter(output.resolve("npc-night-rest-error.txt")))) {
                        failure.printStackTrace(writer);
                    }
                }
                Files.createFile(output.resolve("npc-night-rest-complete"));
            } catch (Exception writing) {
                if (failure != null) writing.addSuppressed(failure);
                throw new IllegalStateException("Could not finish NPC night rest fixture", writing);
            }
        }
    }

    private static final class Scenario {
        private final Chair variant;
        private final String npc;
        private final String profile;
        private final List<String> trace = new ArrayList<>();
        private boolean done;
        private long started;
        private IsoGridSquare chairSquare;
        private IsoObject chair;
        private boolean registered;
        private String lastStatus;
        private boolean seated, standing, discovered;

        private Scenario(Chair variant) {
            this.variant = variant;
            npc = "integration-chair-" + variant.name();
            profile = "integration-chair-routine-" + variant.name();
        }

        private void tick(ServerMap map) {
            if (done || started == 0 && !Files.isRegularFile(output.resolve(variant.evidence("request")))) return;
            if (started == 0) started = System.nanoTime();
            try {
                if (System.nanoTime() - started > LIMIT.toNanos()) {
                    throw new IllegalStateException("Timed out waiting for autonomous seating on " + variant.sprite + ". Last status=" + lastStatus
                        + ", chair discovered=" + discovered + ", chunks=" + StreamingProbe.countChunks(map, cells)
                        + (registered ? ", perception=" + ServerHumanFactory.getInstance().perception(npc) : ""));
                }
                StreamingProbe.keepCellsRelevant(map, cells);
                if (!registered) {
                    int chunks = StreamingProbe.countChunks(map, cells);
                    if (chunks > 0 && ServerHumanFactory.ready()) startActor(map, chunks);
                } else if (observe(ServerHumanFactory.getInstance())) {
                    finish(null);
                }
            } catch (Exception | AssertionError | LinkageError failure) {
                finish(failure);
            }
        }

        private void startActor(ServerMap map, int chunks) {
            verifyLoadedAnimationFrames();
            chairSquare = findClearRoomSquare(map);
            var sprite = IsoSpriteManager.instance.namedMap.get(variant.sprite);
            require(sprite != null, "Missing native chair sprite " + variant.sprite);
            chair = new IsoObject(chairSquare.getCell(), chairSquare, sprite);
            var seating = SeatingManager.getInstance();
            require(seating.getTilePositionCount(chair) > 0,
                "Native seating metadata is missing for " + variant.sprite + "; seating sources=" + seating.getModIDs());
            if (variant == Chair.SIMON) require(seating.getModIDs().contains("apocbrIntegrationSimonSeating"),
                "Native seating catalog did not ingest the companion mod");
            chairSquare.AddTileObject(chair);
            require(!chair.isSatChair(), "Fixture chair was already occupied");
            trace.add("Loaded " + chunks + " chunks, placed " + variant.sprite + " at " + chairSquare.getX() + "," + chairSquare.getY() + ",0");
            trace.add("Native seating sources=" + seating.getModIDs());

            ServerHumanProfiles.registry().register(new HumanProfile(profile, 1, "modules", Map.of(), "", "none",
                false, false, List.of(
                    new HumanModuleBinding("rest", 500, 100, Map.of("minSeatMs", 2000L, "maxSeatMs", 2000L, "radius", 3L)),
                    new HumanModuleBinding("walk", 1000, 100, Map.of("pauseMs", 60000L))),
                8, 100, true));
            var factory = ServerHumanFactory.getInstance();
            factory.registerDormant(new ServerHumanDefinition(npc, npc, npc,
                chairSquare.getX() + .5f, chairSquare.getY() + 2.5f, 0, IsoDirections.N, false, "PrivateMilitia", profile));
            registered = true;
            require(factory.lifecycle(npc).state() == HumanLifecycle.State.DORMANT, "NPC did not register dormant");
            factory.activate(npc);
            var lifecycle = factory.lifecycle(npc);
            require(lifecycle.state() == HumanLifecycle.State.ACTIVE && lifecycle.profileRevision() == 1
                && lifecycle.activations() == 1, "NPC did not activate with the fixture profile");
            var vitals = factory.state(npc).vitals();
            require(vitals.health() == 1 && vitals.endurance() == 1, "NPC did not start at full health and endurance");
            trace.add("Activated profile revision 1 at full health and endurance");
        }

        private void verifyLoadedAnimationFrames() {
            var set = AnimationSet.GetAnimationSet("player", false);
            var getUp = set.GetState("getup");
            if (Boolean.getBoolean(LIFESTYLE_PROBE_PROPERTY)) {
                require(getUp.nodes.stream().anyMatch(node -> node.name.equals("Bob_GetUpGroundSlow")),
                    "Lifestyle ground get-up node is absent from the native animation state");
                trace.add("Loaded Lifestyle ground get-up nodes alongside the furniture animations");
            }
            var skeleton = ScriptManager.instance.getAnimationsMesh("Human").modelMesh.skinningData;
            for (String side : List.of("Front", "Left", "Right")) {
                verifyFrames(set, skeleton, "sitonfurniture", "SitOnFurniture" + side);
                verifyFrames(set, skeleton, "getup", "fromSitOnFurniture" + side);
            }
        }

        private void verifyFrames(AnimationSet set, zombie.core.skinnedmodel.model.SkinningData skeleton, String state, String name) {
            var node = set.GetState(state).nodes.stream().filter(candidate -> name.equalsIgnoreCase(candidate.name))
                .findFirst().orElseThrow(() -> new IllegalStateException("Missing native animation node " + name));
            var clip = skeleton.animationClips.get(node.animName);
            var bone = skeleton.boneIndices.get(node.getDeferredBoneName());
            require(clip != null && bone != null, "Missing native animation clip or deferred bone for " + name);
            var frames = clip.getBoneFramesAt(bone);
            require(frames.length >= 2, "Missing endpoint bone frames for " + name);
            var manager = SeatingManager.getInstance();
            var first = manager.getDeferredMovement(node.getDeferredBoneAxis(), frames[0].position, new zombie.iso.Vector2());
            var last = manager.getDeferredMovement(node.getDeferredBoneAxis(), frames[frames.length - 1].position, new zombie.iso.Vector2());
            float dx = last.x - first.x, dy = last.y - first.y;
            require(Float.isFinite(dx) && Float.isFinite(dy) && (dx != 0 || dy != 0), "Invalid test displacement for " + name);
            trace.add(name + " clip=" + clip.name + " bone=" + node.getDeferredBoneName()
                + " frames=" + frames.length + " displacement=" + dx + "," + dy);
        }

        private static IsoGridSquare findClearRoomSquare(ServerMap map) {
            for (var cell : cells) {
                for (int y = cell.y() * 64; y < (cell.y() + 1) * 64; y++) {
                    for (int x = cell.x() * 64; x < (cell.x() + 1) * 64; x++) {
                        var square = map.getGridSquare(x, y, 0);
                        if (square != null && square.getRoom() != null && clearFootprint(map, square)) return square;
                    }
                }
            }
            throw new IllegalStateException("No clear indoor footprint in loaded Muldraugh fixture cells");
        }

        private static boolean clearFootprint(ServerMap map, IsoGridSquare center) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    var square = map.getGridSquare(center.getX() + dx, center.getY() + dy, 0);
                    // Keep other objects out of the seating and approach squares.
                    if (square == null || square.getRoom() != center.getRoom() || square.getFloor() == null
                        || !square.isFree(false) || square.HasStairs() || square.getObjects().size() != 1) return false;
                }
            }
            return true;
        }

        private boolean observe(ServerHumanFactory factory) {
            var frame = factory.furniturePerception(npc);
            if (!discovered && frame.candidates().stream().anyMatch(candidate -> candidate.token().x() == chairSquare.getX()
                    && candidate.token().y() == chairSquare.getY() && !candidate.occupied())) {
                discovered = true;
                trace.add("NPC discovered the unoccupied chair");
            }
            String status = factory.seatingStatus(npc);
            require(status != null, "NPC disappeared during the seating routine");
            if (!status.equals(lastStatus)) {
                trace.add(status + " chairOccupied=" + chair.isSatChair());
                lastStatus = status;
            }
            if (status.startsWith("SEATED:")) {
                require(discovered && chair.isSatChair(), "NPC seating did not occupy the fixture chair");
                seated = true;
            }
            if (status.startsWith("STAND_UP:")) {
                require(seated, "NPC started standing without reaching the seated phase");
                standing = true;
            }
            if (!status.equals("FINISHED:completed")) return false;
            require(seated && standing && !chair.isSatChair(), "Completed routine did not release the chair after sitting and standing");
            require(factory.deactivate(npc) && factory.lifecycle(npc).state() == HumanLifecycle.State.DORMANT,
                "NPC did not return to dormant state");
            return true;
        }

        private void finish(Throwable failure) {
            done = true;
            try {
                if (registered) {
                    var factory = ServerHumanFactory.getInstance();
                    require(factory.remove(npc) && factory.lifecycle(npc) == null, "NPC cleanup failed");
                }
            } catch (Exception | AssertionError | LinkageError cleanup) {
                if (failure == null) failure = cleanup;
                else failure.addSuppressed(cleanup);
            }
            try {
                if (chair != null && chairSquare.getObjects().contains(chair)) chairSquare.RemoveTileObject(chair);
                Files.write(output.resolve(variant.evidence("trace.txt")), trace);
                if (failure != null) {
                    try (var writer = new PrintWriter(Files.newBufferedWriter(output.resolve(variant.evidence("error.txt"))))) {
                        failure.printStackTrace(writer);
                    }
                }
                Files.createFile(output.resolve(variant.evidence("complete")));
            } catch (Exception writing) {
                if (failure != null) writing.addSuppressed(failure);
                throw new IllegalStateException("Could not finish NPC seating fixture", writing);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
