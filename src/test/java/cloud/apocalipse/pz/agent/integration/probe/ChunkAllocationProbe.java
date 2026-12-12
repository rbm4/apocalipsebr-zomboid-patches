package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics;
import com.sun.management.ThreadMXBean;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.regex.Pattern;

/** Bounded streaming windows. Retained-heap diagnostics run after the measured save drain. */
public final class ChunkAllocationProbe {
    public static final String PROPERTY = "pz.it.chunkAllocation";
    static final boolean ENABLED = Boolean.getBoolean(PROPERTY);
    static final String PERIMETER = "cell.integration.borderNeighbors";
    private static final ThreadMXBean ALLOCATIONS = ENABLED ? allocations() : null;
    private static final Pattern STORAGE_FIELDS = Pattern.compile(
        "; (chunkSavePendingBytes|chunkSaveBatchesInFlight|chunkSaveDiffCacheBytes)=([0-9]+)");
    private static final BufferPoolMXBean DIRECT = ENABLED ? ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)
        .stream().filter(pool -> pool.getName().equals("direct")).findFirst().orElseThrow() : null;
    private static long perimeterBytes = -1;

    private ChunkAllocationProbe() {}

    private static ThreadMXBean allocations() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean) || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Chunk allocation profiling needs JVM allocation counters");
        }
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    public static long stageBytes(String phase, long timing) {
        if (!ENABLED || timing == 0 || Thread.currentThread().isVirtual()) return -1;
        return switch (phase) {
            case "cell.integrate", "chunk.integrate", "chunk.loadWorker", "chunk.detach",
                "chunk.saveWorker", "chunk.storageWrite" -> ALLOCATIONS.getCurrentThreadAllocatedBytes();
            default -> -1;
        };
    }

    public static long threadDelta(long started) {
        return started < 0 ? -1 : ALLOCATIONS.getCurrentThreadAllocatedBytes() - started;
    }

    static void beginPerimeter() {
        if (ENABLED && StreamingProbe.onStreamingOwner()) perimeterBytes = ALLOCATIONS.getCurrentThreadAllocatedBytes();
    }

    static void finishPerimeter() {
        if (ENABLED && perimeterBytes >= 0) {
            StreamingProbe.recordAllocation(PERIMETER, threadDelta(perimeterBytes));
            perimeterBytes = -1;
        }
    }

    static void abortPerimeter() { perimeterBytes = -1; }

    static final class Window {
        long startMs = System.currentTimeMillis();
        long startBytes = ALLOCATIONS.getTotalThreadAllocatedBytes();
        long loadedMs, loadedBytes, releaseMs, releaseBytes, drainedMs, drainedBytes;
        long liveHeap = -1, directBytes = -1, pendingBytes = -1, batches = -1, checkpointBytes = -1;

        void loaded() {
            loadedMs = System.currentTimeMillis();
            loadedBytes = ALLOCATIONS.getTotalThreadAllocatedBytes();
        }

        void release() {
            releaseMs = System.currentTimeMillis();
            releaseBytes = ALLOCATIONS.getTotalThreadAllocatedBytes();
        }

        void drained(boolean retentionCheckpoint) {
            drainedMs = System.currentTimeMillis();
            drainedBytes = ALLOCATIONS.getTotalThreadAllocatedBytes();
            if (loadedMs < startMs || releaseMs < loadedMs || drainedMs < releaseMs
                    || loadedBytes < startBytes || releaseBytes < loadedBytes || drainedBytes < releaseBytes) {
                throw new IllegalStateException("Invalid streaming allocation window");
            }
            var storage = STORAGE_FIELDS.matcher(ChunkPersistenceMetrics.journalFields());
            while (storage.find()) {
                long value = Long.parseLong(storage.group(2));
                switch (storage.group(1)) {
                    case "chunkSavePendingBytes" -> pendingBytes = value;
                    case "chunkSaveBatchesInFlight" -> batches = value;
                    case "chunkSaveDiffCacheBytes" -> checkpointBytes = value;
                    default -> throw new AssertionError(storage.group(1));
                }
            }
            if (retentionCheckpoint) {
                System.gc();
                liveHeap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
                directBytes = DIRECT.getMemoryUsed();
            }
        }

        String csv(int cycle, int chunks) {
            return cycle + "," + chunks + "," + startMs + "," + loadedMs + "," + releaseMs + "," + drainedMs + ","
                + (loadedBytes - startBytes) + "," + (drainedBytes - releaseBytes) + "," + liveHeap + "," + directBytes
                + "," + pendingBytes + "," + batches + "," + checkpointBytes + "\n";
        }
    }
}
