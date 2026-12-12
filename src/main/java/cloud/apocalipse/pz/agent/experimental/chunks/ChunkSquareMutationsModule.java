package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.lua.HookPreflight;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import cloud.apocalipse.pz.agent.features.postgres.PostgresMigrations;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import static net.bytebuddy.matcher.ElementMatchers.*;

public final class ChunkSquareMutationsModule implements AgentModule {
    private static final String OBJECT = "zombie.iso.IsoObject";
    private static final String MOVING_OBJECT = "zombie.iso.IsoMovingObject";
    private static final String SQUARE = "zombie.iso.IsoGridSquare";
    private static final String CHUNK = "zombie.iso.IsoChunk";
    private static final String REQUEST = "zombie.network.ClientChunkRequest";
    private static final String REQUEST_TYPE = "Lzombie/network/ClientChunkRequest$Chunk;";
    private static final String SAVE_THREAD = "zombie.network.ServerChunkLoader$SaveChunkThread";
    private static final String UNLOADED_SAVE = "zombie.network.ServerChunkLoader$SaveUnloadedTask";
    private static final String MAP = "zombie.network.ServerMap";
    private static final List<String> TARGETS = List.of(OBJECT, MOVING_OBJECT, SQUARE, CHUNK, REQUEST, SAVE_THREAD, UNLOADED_SAVE, MAP);
    private boolean enabled;

    @Override public String name() { return "experimental-chunk-square-mutations"; }

    @Override public void initialize() {
        enabled = AgentConfiguration.postgresChunksEnabled();
        if (!enabled) return;
        HookPreflight.validate(TARGETS, hookChecks(), ChunkSquareMutationsModule::transform);
        PostgresMigrations.verifyChunkSquareSchema();
        ChunkSquareMutations.initialize(PostgresChunks.dataset());
    }

    @Override public String disabledReason() {
        return enabled ? null : "Experimental chunk square mutation capture disabled by configuration";
    }

    @Override public List<HookCheck> hookChecks() {
        String helper = ChunkSquareMutations.class.getName();
        return List.of(
            new HookCheck("square-span", CHUNK, "Save", PostgresChunkSquares.class.getName(), "saveSquare", false),
            new HookCheck("loaded-square-spans", SAVE_THREAD, "addLoadedJob", PostgresChunkSquares.class.getName(), "captureSave", false),
            new HookCheck("unloaded-square-spans", UNLOADED_SAVE, "serialize", PostgresChunkSquares.class.getName(), "captureSave", false),
            new HookCheck("release-square-spans", REQUEST, "releaseChunk", PostgresChunkSquares.class.getName(), "release", false),
            new HookCheck("tile-placement", SQUARE, "AddTileObject", helper, "mark", false),
            new HookCheck("special-placement", SQUARE, "AddSpecialObject", helper, "mark", false),
            new HookCheck("square-hot-save", SQUARE, "flagForHotSave", helper, "mark", false),
            new HookCheck("object-hot-save", OBJECT, "flagForHotSave", helper, "markObject", false),
            new HookCheck("object-color", OBJECT, "setCustomColor", helper, "markObject", false),
            new HookCheck("object-sprite", OBJECT, "setSprite", helper, "markObject", false),
            new HookCheck("object-removal", OBJECT, "removeFromSquare", helper, "afterRemoval", false),
            new HookCheck("corpse-removal", MOVING_OBJECT, "removeFromSquare", helper, "afterRemoval", false),
            new HookCheck("frame-capture", MAP, "postupdate", helper, "captureFrame", false),
            new HookCheck("final-capture", MAP, "QueuedQuit", helper, "finishCapture", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        return enabled ? builder.type(namedOneOf(TARGETS.toArray(String[]::new)))
            .transform((dynamic, type, loader, module, domain) -> transform(type.getName(), dynamic)) : builder;
    }

    private static DynamicType.Builder<?> transform(String target, DynamicType.Builder<?> builder) {
        return switch (target) {
            case SQUARE -> builder.visit(Advice.to(SquareChanged.class).on(
                namedOneOf("AddTileObject", "AddSpecialObject").and(hasDescriptor("(Lzombie/iso/IsoObject;I)V"))
                    .or(named("flagForHotSave").and(hasDescriptor("()V")))));
            case OBJECT -> builder
                .visit(Advice.to(ObjectChanged.class).on(named("flagForHotSave").and(hasDescriptor("()V"))
                    .or(named("setCustomColor").and(hasDescriptor("(Lzombie/core/textures/ColorInfo;)V")))
                    .or(named("setSprite").and(hasDescriptor("(Lzombie/iso/sprite/IsoSprite;)V")
                        .or(hasDescriptor("(Ljava/lang/String;)V"))))))
                .visit(Advice.to(Removal.class).on(named("removeFromSquare").and(hasDescriptor("()V"))));
            case MOVING_OBJECT -> builder
                .visit(Advice.to(CorpseRemoval.class).on(named("removeFromSquare").and(hasDescriptor("()V"))));
            case CHUNK -> builder.visit(OptimizationVisitor.method("Save",
                "(Ljava/nio/ByteBuffer;Ljava/util/zip/CRC32;Z)Ljava/nio/ByteBuffer;", downstream -> replace(
                    downstream, "zombie/iso/IsoGridSquare", "save",
                    "(Ljava/nio/ByteBuffer;Ljava/io/ObjectOutputStream;Z)V", "saveSquare")));
            case SAVE_THREAD -> builder.visit(OptimizationVisitor.method("addLoadedJob", "(Lzombie/iso/IsoChunk;)V",
                ChunkSquareMutationsModule::captureSave));
            case UNLOADED_SAVE -> builder.visit(OptimizationVisitor.method("serialize", "()" + REQUEST_TYPE,
                ChunkSquareMutationsModule::captureSave));
            case REQUEST -> builder.visit(Advice.to(ReleaseLayout.class).on(named("releaseChunk").and(hasDescriptor("(" + REQUEST_TYPE + ")V"))));
            case MAP -> builder.visit(Advice.to(Frame.class).on(named("postupdate").and(hasDescriptor("()V"))))
                .visit(Advice.to(Quit.class).on(named("QueuedQuit").and(hasDescriptor("()V"))));
            default -> throw new IllegalArgumentException(target);
        };
    }

    private static MethodVisitor captureSave(MethodVisitor downstream) {
        return replace(downstream, "zombie/iso/IsoChunk", "SaveLoadedChunk",
            "(" + REQUEST_TYPE + "Ljava/util/zip/CRC32;)V", "captureSave");
    }

    private static MethodVisitor replace(MethodVisitor downstream, String targetOwner, String targetName,
                                         String targetDescriptor, String helper) {
        return new MethodVisitor(Opcodes.ASM9, downstream) {
            private int sites;

            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(targetOwner)
                        && name.equals(targetName) && descriptor.equals(targetDescriptor)) {
                    sites++;
                    OptimizationVisitor.callStatic(mv, PostgresChunkSquares.class, helper,
                        "(L" + targetOwner + ";" + descriptor.substring(1));
                } else {
                    super.visitMethodInsn(opcode, owner, name, descriptor, itf);
                }
            }

            @Override public void visitEnd() {
                OptimizationVisitor.requireMatches(targetName, sites, 1);
                super.visitEnd();
            }
        };
    }

    public static class ReleaseLayout {
        @Advice.OnMethodEnter public static void enter(@Advice.Argument(0) Object request) {
            PostgresChunkSquares.release(request);
        }
    }

    public static class SquareChanged {
        @Advice.OnMethodExit public static void exit(@Advice.This Object square, @Advice.Origin("#m") String source) {
            ChunkSquareMutations.mark(square, source);
        }
    }

    public static class ObjectChanged {
        @Advice.OnMethodExit public static void exit(@Advice.This Object object, @Advice.Origin("#m") String source) {
            ChunkSquareMutations.markObject(object, source);
        }
    }

    public static class Removal {
        @Advice.OnMethodEnter public static int enter(@Advice.This Object object, @Advice.FieldValue("square") Object storedSquare,
                                                      @Advice.Local("oldSquare") Object square) {
            square = ChunkSquareMutations.removalSquare(object, storedSquare, false);
            return ChunkSquareMutations.removalSize(square, false);
        }
        @Advice.OnMethodExit public static void exit(@Advice.This Object object, @Advice.Local("oldSquare") Object square,
                                                    @Advice.Enter int count) {
            ChunkSquareMutations.afterRemoval(object, square, count, false);
        }
    }

    public static class CorpseRemoval {
        @Advice.OnMethodEnter public static int enter(@Advice.This Object object, @Advice.FieldValue("square") Object storedSquare,
                                                      @Advice.Local("oldSquare") Object square) {
            square = ChunkSquareMutations.removalSquare(object, storedSquare, true);
            return ChunkSquareMutations.removalSize(square, true);
        }
        @Advice.OnMethodExit public static void exit(@Advice.This Object object, @Advice.Local("oldSquare") Object square,
                                                    @Advice.Enter int count) {
            ChunkSquareMutations.afterRemoval(object, square, count, true);
        }
    }

    public static class Frame {
        @Advice.OnMethodEnter public static void enter() { ChunkSquareMutations.captureFrame(); }
    }

    public static class Quit {
        @Advice.OnMethodEnter public static void enter() { ChunkSquareMutations.finishCapture(); }
    }
}
