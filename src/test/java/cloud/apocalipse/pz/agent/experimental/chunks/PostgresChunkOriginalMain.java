package cloud.apocalipse.pz.agent.experimental.chunks;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.zip.Deflater;
import net.bytebuddy.agent.builder.AgentBuilder;
import zombie.ZomboidFileSystem;
import zombie.core.Core;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.network.ClientChunkRequest;
import zombie.network.PlayerDownloadServer;
import zombie.network.ServerChunkLoader;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Exercises original native queue entry points without starting a game or a database. */
public final class PostgresChunkOriginalMain {
    private static final String LOADER = "zombie.network.ServerChunkLoader";
    private static final String WORKER = LOADER + "$SaveChunkThread";

    public static void premain(String ignored, Instrumentation instrumentation) {
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named(WORKER).or(named("zombie.network.PlayerDownloadServer$WorkerThread")))
            .transform((builder, type, loader, module, domain) -> PostgresChunksModule.transform(type.getName(), builder))
            .installOn(instrumentation);
    }

    public static void main(String[] args) throws Exception {
        ZomboidFileSystem.instance.setCacheDir(Path.of(args[1], "cache").toString());
        Core.gameSaveWorld("chunk-presence-fixture");
        var workerClass = Class.forName(WORKER);
        check(Path.of(args[0]).toRealPath().equals(
            Path.of(workerClass.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath()), "Wrong worker origin");
        // The outer constructor starts three game threads. Only the queue worker is needed here.
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        var unsafeField = unsafeType.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object loader = unsafeType.getMethod("allocateInstance", Class.class)
            .invoke(unsafeField.get(null), ServerChunkLoader.class);
        Object worker = constructor(workerClass, ServerChunkLoader.class).newInstance(loader);
        Class<?> task = Class.forName(LOADER + "$SaveTask");
        var add = method(workerClass, "addTask", task);
        var take = method(workerClass, "takeTask");
        var finish = method(workerClass, "finishTask");
        var find = method(workerClass, "findPendingChunkTask", int.class, int.class);
        var copy = method(workerClass, "getPendingChunkData", int.class, int.class);
        var loaded = constructor(Class.forName(LOADER + "$SaveLoadedTask"),
            ServerChunkLoader.class, ClientChunkRequest.class, ClientChunkRequest.Chunk.class);
        var quit = constructor(Class.forName(LOADER + "$QuitThreadTask"), ServerChunkLoader.class);
        var request = new ClientChunkRequest();
        var older = chunk(request, 0, 0, 7);
        var newer = chunk(request, 0, 0, 8);
        Object first = loaded.newInstance(loader, request, older);
        Object second = loaded.newInstance(loader, request, newer);
        Object control = quit.newInstance(loader);
        add.invoke(worker, first);
        check(take.invoke(worker) == first, "Native queue order changed");
        check(find.invoke(worker, 0, 0) == first, "Active native task was lost");
        add.invoke(worker, second);
        add.invoke(worker, control);
        check(find.invoke(worker, 0, 0) == second, "Newer queued task must win over active task");
        check(((ByteBuffer) copy.invoke(worker, 0, 0)).get() == 8, "Native copy did not select newest task");
        finish.invoke(worker);
        check(find.invoke(worker, 0, 0) == second, "Finishing older task removed newer entry");
        check(take.invoke(worker) == second, "Native second task was lost");
        // Simulate release/reuse of the native request before finishTask executes.
        newer.wx = 99;
        finish.invoke(worker);
        check(find.invoke(worker, 0, 0) == null, "Completed task retained its original coordinate");
        check(take.invoke(worker) == control, "Non-chunk task was lost");
        finish.invoke(worker);
        check(copy.invoke(worker, 0, 0) == null, "Non-chunk task or completed request was indexed");
        var chunk = new IsoChunk((IsoCell) null);
        chunk.wx = -3;
        chunk.wy = 4;
        var unloaded = constructor(Class.forName(LOADER + "$SaveUnloadedTask"),
            ServerChunkLoader.class, ClientChunkRequest.class, IsoChunk.class).newInstance(loader, request, chunk);
        add.invoke(worker, unloaded);
        check(find.invoke(worker, -3, 4) == unloaded, "Unloaded task was not indexed");
        check(take.invoke(worker) == unloaded, "Unloaded task was lost from the native queue");
        finish.invoke(worker);
        check(find.invoke(worker, -3, 4) == null, "Completed unloaded task stayed indexed");

        ChunkPresence.disable();
        var recovery = ChunkPresence.beginRebuild();
        ChunkPresence.publishRebuild(recovery, new ConcurrentHashMap<>());
        check(ChunkLoadBatch.read(null, 10, 20) == null, "Empty index queried PostgreSQL on the native load path");
        Object download = unsafeType.getMethod("allocateInstance", Class.class)
            .invoke(unsafeField.get(null), PlayerDownloadServer.class);
        var queuedField = PlayerDownloadServer.class.getDeclaredField("queuedByWorker");
        queuedField.setAccessible(true);
        var queued = new ConcurrentLinkedQueue<>();
        queuedField.set(download, queued);
        var downloadWorkerClass = PlayerDownloadServer.WorkerThread.class;
        Object downloadWorker = constructor(downloadWorkerClass, PlayerDownloadServer.class).newInstance(download);
        var compressor = downloadWorkerClass.getDeclaredField("compressor");
        compressor.setAccessible(true);
        try {
            var area = new ClientChunkRequest();
            area.largeArea = true;
            area.chunks.add(missing(10, 20));
            method(downloadWorkerClass, "sendLargeArea", ClientChunkRequest.class).invoke(downloadWorker, area);
            check(area.chunks.isEmpty(), "Native large-area miss did not finish");
            var array = new ClientChunkRequest();
            array.chunks.add(missing(11, 20));
            method(downloadWorkerClass, "sendArray", ClientChunkRequest.class).invoke(downloadWorker, array);
            check(array.chunks.isEmpty() && queued.size() == 1, "Native array miss did not requeue for generation");
        } finally {
            ((Deflater) compressor.get(downloadWorker)).end();
        }
        var missing = new ClientChunkRequest.Chunk();
        missing.wx = 10;
        missing.wy = 20;
        var batch = new ClientChunkRequest();
        batch.chunks.add(missing);
        PostgresChunkDownloads.beginBatch(batch, false);
        try {
            check(PostgresChunks.downloadBuffer(missing) == null, "Absent large-area chunk queried PostgreSQL");
        } finally {
            PostgresChunkDownloads.endBatch(batch);
        }
        PostgresChunkDownloads.beginBatch(batch, true);
        try {
            check(PostgresChunks.downloadSquares(missing) == null, "Absent array chunk returned bytes");
            var nativeBuffer = ByteBuffer.allocate(8).put((byte) 1);
            missing.bb = nativeBuffer;
            check(PostgresChunks.downloadSquares(missing) == nativeBuffer, "Native request bytes lost precedence");
            check(ChunkPersistenceMetrics.DOWNLOAD_INDEX_SKIPS.sum() == 4, "Index skips were not recorded");
            check(ChunkPersistenceMetrics.DOWNLOAD.borrow.fields("borrow").contains("borrowCount=0;"),
                "Absent coordinates acquired a database connection");
        } finally {
            PostgresChunkDownloads.endBatch(batch);
        }
        System.out.println("ORIGINAL_CHUNK_PRESENCE_PASS");
    }

    private static ClientChunkRequest.Chunk missing(int x, int y) {
        var chunk = new ClientChunkRequest.Chunk();
        chunk.wx = x;
        chunk.wy = y;
        return chunk;
    }

    private static ClientChunkRequest.Chunk chunk(ClientChunkRequest request, int x, int y, int marker) {
        var chunk = request.getChunk();
        chunk.wx = x;
        chunk.wy = y;
        chunk.bb = ByteBuffer.allocate(8).put((byte) marker);
        return chunk;
    }

    private static Constructor<?> constructor(Class<?> type, Class<?>... arguments) throws Exception {
        var constructor = type.getDeclaredConstructor(arguments);
        constructor.setAccessible(true);
        return constructor;
    }

    private static Method method(Class<?> type, String name, Class<?>... arguments) throws Exception {
        var method = type.getDeclaredMethod(name, arguments);
        method.setAccessible(true);
        return method;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
