package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.lua.HookPreflight;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import cloud.apocalipse.pz.agent.features.postgres.PostgresChunkDatasets;
import cloud.apocalipse.pz.agent.features.postgres.PostgresMigrations;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Opt-in persistence for native dedicated-server map chunk worker paths. */
public final class PostgresChunksModule implements AgentModule {
    private static final String SERVER_LOADER = "zombie.network.ServerChunkLoader";
    private static final String LOAD_WORKER = SERVER_LOADER + "$LoaderThread";
    private static final String SAVE_WORKER = SERVER_LOADER + "$SaveChunkThread";
    private static final String DOWNLOAD_SERVER = "zombie.network.PlayerDownloadServer";
    private static final String DOWNLOAD_WORKER = DOWNLOAD_SERVER + "$WorkerThread";
    private static final String ISO_CHUNK = "zombie/iso/IsoChunk";
    private static final String REQUEST = "zombie/network/ClientChunkRequest";
    private static final String CHUNK_REQUEST = "L" + REQUEST + "$Chunk;";
    private static final String SAVE_TASK = "L" + SERVER_LOADER.replace('.', '/') + "$SaveTask;";
    private static final String CHUNK_SAVE_TASK = "L" + SERVER_LOADER.replace('.', '/') + "$ChunkSaveTask;";
    private static final String BUFFER = "Ljava/nio/ByteBuffer;";
    private static final String BLOCKING_QUEUE = "java/util/concurrent/LinkedBlockingQueue";
    private static final String LOAD = "(II" + BUFFER + ")Z";
    private static final List<String> TARGETS = List.of(SERVER_LOADER, LOAD_WORKER, SAVE_WORKER, DOWNLOAD_WORKER, DOWNLOAD_SERVER);
    private boolean enabled;

    @Override public String name() { return "experimental-postgres-chunks"; }

    @Override public void initialize() {
        enabled = AgentConfiguration.postgresChunksEnabled();
        if (!enabled) return;
        if (!AgentConfiguration.postgresSettings().enabled()) {
            throw new IllegalStateException("Experimental chunk persistence requires PostgreSQL");
        }
        int serverId = AgentConfiguration.postgresServerId();
        if (serverId < 1) {
            throw new IllegalStateException("Experimental chunk persistence requires a registered serverId");
        }
        validateHooks();
        PostgresMigrations.prepareChunkSchema(AgentConfiguration.postgresMigrationUrl());
        PostgresChunks.initialize(PostgresChunkDatasets.resolve(serverId));
        ChunkPersistenceMetrics.enable();
    }

    @Override public String disabledReason() {
        return enabled ? null : "Experimental PostgreSQL chunk persistence disabled by configuration";
    }

    void validateHooks() {
        HookPreflight.validate(TARGETS, hookChecks(), PostgresChunksModule::transform);
    }

    @Override public List<HookCheck> hookChecks() {
        String helper = PostgresChunks.class.getName();
        String downloads = PostgresChunkDownloads.class.getName();
        String metrics = ChunkPersistenceMetrics.class.getName();
        return List.of(
            new HookCheck("load-worker", LOAD_WORKER, "run", helper, "loadChunk", false),
            new HookCheck("load-cell-lease", LOAD_WORKER, "run", ChunkLoadConnection.class.getName(), "takeNextCell", false),
            new HookCheck("load-queue-metrics", LOAD_WORKER, "run", metrics, "bindLoadQueue", false),
            new HookCheck("save-queue-metrics", SAVE_WORKER, "run", metrics, "bindSaveQueue", false),
            new HookCheck("save-batch-start", SAVE_WORKER, "run", ChunkSaveDispatch.class.getName(), "begin", false),
            new HookCheck("save-batch-drain", SAVE_WORKER, "run", ChunkSaveDispatch.class.getName(), "finish", false),
            new HookCheck("save-batch-dispatch", SAVE_WORKER, "takeTask", ChunkSaveDispatch.class.getName(), "beforeTake", false),
            new HookCheck("pending-task-add", SAVE_WORKER, "addTask", ChunkPendingTasks.class.getName(), "add", false),
            new HookCheck("pending-task-finish", SAVE_WORKER, "finishTask", ChunkPendingTasks.class.getName(), "finish", false),
            new HookCheck("pending-task-lookup", SAVE_WORKER, "findPendingChunkTask", ChunkPendingTasks.class.getName(), "find", false),
            new HookCheck("pending-task-clear", SAVE_WORKER, "run", ChunkPendingTasks.class.getName(), "clear", false),
            new HookCheck("pending-detached-save", SAVE_WORKER, "getPendingChunkData", ChunkSaveDispatch.class.getName(), "pendingCopy", false),
            new HookCheck("pending-save-metrics", SAVE_WORKER, "getPendingChunkData", metrics, "pendingCopy", false),
            new HookCheck("save-worker", SERVER_LOADER, "writeChunk", helper, "writeChunk", false),
            new HookCheck("download-large-area", DOWNLOAD_WORKER, "sendLargeArea", helper, "downloadBuffer", true),
            new HookCheck("download-large-area-batch", DOWNLOAD_WORKER, "sendLargeArea", downloads, "beginBatch", true),
            new HookCheck("download-large-area-release", DOWNLOAD_WORKER, "sendLargeArea", downloads, "releaseBuffer", true),
            new HookCheck("download-array", DOWNLOAD_WORKER, "sendArray", helper, "downloadSquares", false),
            new HookCheck("download-array-batch", DOWNLOAD_WORKER, "sendArray", downloads, "beginBatch", false),
            new HookCheck("download-server-snapshot-selection", DOWNLOAD_SERVER, "update", downloads, "needsNativeSnapshot", true),
            new HookCheck("download-retry", DOWNLOAD_WORKER, "sendArray", downloads, "diskAvailable", true),
            new HookCheck("release-database-buffer", DOWNLOAD_WORKER, "sendArray", downloads, "releaseBuffer", true));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        return enabled ? builder.type(namedOneOf(TARGETS.toArray(String[]::new)))
            .transform((dynamic, type, loader, module, domain) -> transform(type.getName(), dynamic)) : builder;
    }

    static DynamicType.Builder<?> transform(String target, DynamicType.Builder<?> builder) {
        return switch (target) {
            case SERVER_LOADER -> builder.visit(Advice.to(Write.class).on(
                named("writeChunk").and(hasDescriptor("(" + CHUNK_REQUEST + ")V"))));
            case LOAD_WORKER -> builder.visit(OptimizationVisitor.method("run", "()V", LoadCall::new))
                .visit(Advice.to(LoadQueue.class).on(named("run").and(hasDescriptor("()V"))));
            case SAVE_WORKER -> builder.visit(Advice.to(SaveQueue.class).on(named("run").and(hasDescriptor("()V"))))
                .visit(Advice.to(SaveTake.class).on(named("takeTask").and(hasDescriptor("()" + SAVE_TASK))))
                .visit(OptimizationVisitor.method("addTask", "(" + SAVE_TASK + ")V", PendingTaskAdd::new))
                .visit(OptimizationVisitor.method("finishTask", "()V", PendingTaskFinish::new))
                .visit(Advice.to(PendingTaskLookup.class).on(named("findPendingChunkTask").and(hasDescriptor("(II)" + CHUNK_SAVE_TASK))))
                .visit(Advice.to(PendingCopy.class).on(named("getPendingChunkData").and(hasDescriptor("(II)" + BUFFER))));
            case DOWNLOAD_SERVER -> builder.visit(OptimizationVisitor.method("update", "()V", SnapshotSelection::new));
            case DOWNLOAD_WORKER -> builder
                .visit(OptimizationVisitor.method("sendLargeArea", "(L" + REQUEST + ";)V",
                    downstream -> new DownloadBuffer(downstream, 5, false)))
                .visit(OptimizationVisitor.method("sendArray", "(L" + REQUEST + ";)V",
                    downstream -> new DownloadBuffer(downstream, 10, true)))
                .visit(Advice.to(DownloadScope.class).on(namedOneOf("sendArray", "sendLargeArea")
                    .and(hasDescriptor("(L" + REQUEST + ";)V"))));
            default -> throw new IllegalArgumentException(target);
        };
    }

    public static class DownloadScope {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(0) Object request,
                                 @Advice.Origin("#m") String method) {
            PostgresChunkDownloads.beginBatch(request, method.equals("sendArray"));
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Argument(0) Object request) {
            PostgresChunkDownloads.endBatch(request);
        }
    }

    public static class LoadQueue {
        @Advice.OnMethodEnter
        public static void enter(@Advice.FieldValue("toThread") java.util.Queue<?> queue) {
            ChunkPersistenceMetrics.bindLoadQueue(queue);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit() { ChunkLoadConnection.release(); }
    }

    public static class SaveQueue {
        @Advice.OnMethodEnter
        public static void enter(@Advice.FieldValue("toThread") java.util.Queue<?> queue) {
            ChunkPersistenceMetrics.bindSaveQueue(queue);
            ChunkSaveDispatch.begin();
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.FieldValue("toThread") java.util.concurrent.LinkedBlockingQueue<?> queue,
                                @Advice.FieldValue("taskLock") Object taskLock) {
            try {
                ChunkSaveDispatch.finish();
            } finally {
                ChunkPendingTasks.clear(queue, taskLock);
            }
        }
    }

    public static class SaveTake {
        @Advice.OnMethodEnter
        public static void enter(@Advice.FieldValue("toThread") java.util.Queue<?> queue) {
            ChunkSaveDispatch.beforeTake(queue);
        }
    }

    public static class PendingCopy {
        @Advice.OnMethodEnter
        public static long enter() { return ChunkPersistenceMetrics.measurementStart(); }

        @Advice.OnMethodExit
        public static void exit(@Advice.Enter long started, @Advice.Argument(0) int x, @Advice.Argument(1) int y,
                                @Advice.Return(readOnly = false) java.nio.ByteBuffer bytes) {
            if (bytes == null) bytes = ChunkSaveDispatch.pendingCopy(x, y);
            ChunkPersistenceMetrics.pendingCopy(started, bytes != null);
        }
    }

    public static class PendingTaskLookup {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.FieldValue("toThread") java.util.concurrent.LinkedBlockingQueue<?> queue,
                                    @Advice.FieldValue("taskLock") Object taskLock,
                                    @Advice.Argument(0) int x, @Advice.Argument(1) int y,
                                    @Advice.Local("pending") Object pending) {
            pending = ChunkPendingTasks.find(queue, taskLock, x, y);
            return true;
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.Local("pending") Object pending,
                                @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object result) {
            result = pending;
        }
    }

    private static final class PendingTaskAdd extends MethodVisitor {
        private int sites;
        PendingTaskAdd(MethodVisitor downstream) { super(Opcodes.ASM9, downstream); }

        @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
            if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(BLOCKING_QUEUE) && name.equals("add")
                    && descriptor.equals("(Ljava/lang/Object;)Z")) {
                sites++;
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitTypeInsn(Opcodes.INSTANCEOF, CHUNK_SAVE_TASK.substring(1, CHUNK_SAVE_TASK.length() - 1));
                String task = SAVE_TASK.substring(1, SAVE_TASK.length() - 1);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, task, "wx", "()I", true);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, task, "wy", "()I", true);
                OptimizationVisitor.callStatic(mv, ChunkPendingTasks.class, "add",
                    "(L" + BLOCKING_QUEUE + ";Ljava/lang/Object;ZII)Z");
            } else super.visitMethodInsn(opcode, owner, name, descriptor, itf);
        }

        @Override public void visitMaxs(int maxStack, int maxLocals) { super.visitMaxs(maxStack + 3, maxLocals); }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("native pending-task enqueue", sites, 1);
            super.visitEnd();
        }
    }

    private static final class PendingTaskFinish extends MethodVisitor {
        private int sites;
        PendingTaskFinish(MethodVisitor downstream) { super(Opcodes.ASM9, downstream); }

        @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (opcode == Opcodes.PUTFIELD && owner.equals(SAVE_WORKER.replace('.', '/'))
                    && name.equals("currentTask") && descriptor.equals(SAVE_TASK)) {
                sites++;
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitFieldInsn(Opcodes.GETFIELD, owner, "toThread", "L" + BLOCKING_QUEUE + ";");
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitFieldInsn(Opcodes.GETFIELD, owner, "currentTask", SAVE_TASK);
                OptimizationVisitor.callStatic(mv, ChunkPendingTasks.class, "finish",
                    "(L" + BLOCKING_QUEUE + ";Ljava/lang/Object;)V");
            }
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override public void visitMaxs(int maxStack, int maxLocals) { super.visitMaxs(maxStack + 2, maxLocals); }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("native pending-task completion", sites, 1);
            super.visitEnd();
        }
    }

    public static class Write {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.Argument(0) Object request) throws java.io.IOException {
            PostgresChunks.writeChunk(request);
            return true;
        }
    }

    private static final class LoadCall extends MethodVisitor {
        private int sites, takes;

        LoadCall(MethodVisitor downstream) {
            super(Opcodes.ASM9, downstream);
        }

        @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
            if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(ISO_CHUNK)
                    && name.equals("LoadChunk") && descriptor.equals(LOAD)) {
                sites++;
                OptimizationVisitor.callStatic(mv, PostgresChunks.class, "loadChunk", "(L" + ISO_CHUNK + ";II" + BUFFER + ")Z");
            } else if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(BLOCKING_QUEUE)
                    && name.equals("take") && descriptor.equals("()Ljava/lang/Object;")) {
                takes++;
                OptimizationVisitor.callStatic(mv, ChunkLoadConnection.class, "takeNextCell",
                    "(L" + BLOCKING_QUEUE + ";)Ljava/lang/Object;");
            } else {
                super.visitMethodInsn(opcode, owner, name, descriptor, itf);
            }
        }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("native chunk load call", sites, 1);
            OptimizationVisitor.requireMatches("native load cell queue take", takes, 1);
            super.visitEnd();
        }
    }

    private static final class SnapshotSelection extends MethodVisitor {
        private int sites;
        SnapshotSelection(MethodVisitor downstream) { super(Opcodes.ASM9, downstream); }

        @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (opcode == Opcodes.GETFIELD && owner.equals(ISO_CHUNK) && name.equals("loaded") && descriptor.equals("Z")) {
                sites++;
                OptimizationVisitor.callStatic(mv, PostgresChunkDownloads.class, "needsNativeSnapshot", "(L" + ISO_CHUNK + ";)Z");
            } else super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("loaded chunk download snapshot", sites, 1);
            super.visitEnd();
        }
    }

    private static final class DownloadBuffer extends MethodVisitor {
        private final int expected;
        private final boolean squares;
        private int sites, diskSites, releaseSites;

        DownloadBuffer(MethodVisitor downstream, int expected, boolean squares) {
            super(Opcodes.ASM9, downstream);
            this.expected = expected;
            this.squares = squares;
        }

        @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            // The first buffer read per request tests the existing in-memory snapshot before the disk branch.
            if (opcode == Opcodes.GETFIELD && owner.equals(REQUEST + "$Chunk")
                    && name.equals("bb") && descriptor.equals(BUFFER) && sites++ == 0) {
                OptimizationVisitor.callStatic(mv, PostgresChunks.class, squares ? "downloadSquares" : "downloadBuffer",
                    "(" + CHUNK_REQUEST + ")" + BUFFER);
            } else {
                super.visitFieldInsn(opcode, owner, name, descriptor);
            }
        }

        @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
            if (squares && opcode == Opcodes.INVOKEVIRTUAL && owner.equals("java/io/File")
                    && name.equals("exists") && descriptor.equals("()Z")) {
                diskSites++;
                OptimizationVisitor.callStatic(mv, PostgresChunkDownloads.class, "diskAvailable", "(Ljava/io/File;)Z");
            } else if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(REQUEST)
                    && name.equals("releaseBuffer") && descriptor.equals("(" + CHUNK_REQUEST + ")V")) {
                releaseSites++;
                OptimizationVisitor.callStatic(mv, PostgresChunkDownloads.class, "releaseBuffer",
                    "(L" + REQUEST + ";" + CHUNK_REQUEST + ")V");
            } else super.visitMethodInsn(opcode, owner, name, descriptor, itf);
        }

        @Override public void visitEnd() {
            if (squares) {
                OptimizationVisitor.requireMatches("native disk retry branch", diskSites, 1);
            }
            OptimizationVisitor.requireMatches("native download buffer recycling", releaseSites, 2);
            OptimizationVisitor.requireMatches("native chunk download buffer reads", sites, expected);
            super.visitEnd();
        }
    }
}
