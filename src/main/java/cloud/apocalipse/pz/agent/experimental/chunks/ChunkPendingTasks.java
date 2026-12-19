package cloud.apocalipse.pz.agent.experimental.chunks;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/** Latest native chunk task per coordinate, including the task currently being saved. */
public final class ChunkPendingTasks {
    private static final Map<LinkedBlockingQueue<?>, Pending> INDEX = new ConcurrentHashMap<>();
    private static final class Pending {
        final Map<Long, Object> latest = new HashMap<>();
        final Map<Object, Long> keys = new IdentityHashMap<>();
    }

    private ChunkPendingTasks() { }

    /** Called in vanilla addTask while taskLock is held. */
    public static boolean add(LinkedBlockingQueue<Object> queue, Object task, boolean chunk, int wx, int wy) {
        boolean added = queue.add(task);
        if (added && chunk) {
            var pending = INDEX.computeIfAbsent(queue, ignored -> new Pending());
            long key = ChunkPresence.key(wx, wy);
            Object previous = pending.latest.put(key, task);
            if (previous != null) pending.keys.remove(previous);
            pending.keys.put(task, key);
        }
        return added;
    }

    /** Called before vanilla clears its current task, under the same lock. */
    public static void finish(LinkedBlockingQueue<?> queue, Object task) {
        if (task == null) return;
        var pending = INDEX.get(queue);
        if (pending == null) return;
        Long key = pending.keys.remove(task);
        if (key != null) pending.latest.remove(key, task);
        if (pending.latest.isEmpty()) INDEX.remove(queue);
    }

    public static Object find(LinkedBlockingQueue<?> queue, Object taskLock, int wx, int wy) {
        synchronized (taskLock) {
            var pending = INDEX.get(queue);
            return pending == null ? null : pending.latest.get(ChunkPresence.key(wx, wy));
        }
    }

    public static void clear(LinkedBlockingQueue<?> queue, Object taskLock) {
        synchronized (taskLock) {
            INDEX.remove(queue);
        }
    }
}
