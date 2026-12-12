package cloud.apocalipse.pz.agent.integration.probe;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import net.bytebuddy.asm.Advice;
import zombie.core.raknet.RakNetPeerInterface;
import zombie.core.raknet.UdpConnection;
import zombie.network.ClientChunkRequest;
import zombie.network.PacketTypes.PacketType;
import zombie.network.PlayerDownloadServer;
import zombie.network.ServerMap;

/** Captures packets from native download workers while the players30 cells are loaded. */
public final class ChunkDownloadBurst {
    public static final String PROPERTY = "pz.it.chunkDownloadBurst";
    public static final String REPORT = "chunk-download-burst.csv";
    public static final String MOD_DATA_REPORT = "chunk-download-burst-mod-data.csv";
    private static final ThreadLocal<ChunkDownloadBurst> MEASURED_BURST = new ThreadLocal<>();
    public static final int CHUNKS_PER_LANE = 8;
    private static final int HEADER_SIZE = 17;
    private static final int FRAGMENT_SIZE = 1_000;

    private final List<PlayerDownloadServer> downloads = new ArrayList<>();
    private final ConcurrentLinkedQueue<Fragment> received = new ConcurrentLinkedQueue<>();
    private final Map<Integer, Expected> pending = new HashMap<>();
    private final Map<Integer, Assembly> assembling = new HashMap<>();
    private final StringBuilder csv = new StringBuilder("request,lane,wx,wy,bytes,fragments,update_ns,delivery_ns,serialize_ns,serialize_calls\n");
    private final String report;
    private final boolean checkCommittedSquare;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);

    ChunkDownloadBurst(String report) {
        this(report, false);
    }

    ChunkDownloadBurst(String report, boolean checkCommittedSquare) {
        this.report = report;
        this.checkCommittedSquare = checkCommittedSquare;
    }

    void start(ServerMap map, List<StreamingWorkload.Position> positions) throws IOException {
        var peer = new RecordingPeer();
        for (var position : positions) {
            int lane = downloads.size();
            var download = new PlayerDownloadServer(new UdpConnection(null, lane + 1L, 0) {
                @Override public RakNetPeerInterface getPeer() { return peer; }
            });
            downloads.add(download);
            var batch = download.getClientChunkRequest(false);
            for (int i = 0; i < CHUNKS_PER_LANE; i++) {
                var location = requestPosition(position, i);
                int wx = location.chunkX();
                int wy = location.chunkY();
                var chunk = map.getChunk(wx, wy);
                require(chunk != null && chunk.loaded, "Missing loaded probe chunk " + wx + "," + wy);
                ByteBuffer expected;
                if (checkCommittedSquare) {
                    expected = ByteBuffer.allocate(262_144);
                    chunk.getGridSquare(0, 0, 0).save(expected, null, false);
                } else {
                    var oracle = new ClientChunkRequest.Chunk();
                    oracle.bb = ByteBuffer.allocate(65_536);
                    chunk.SaveLoadedChunk(oracle, new CRC32());
                    expected = oracle.bb;
                }
                byte[] bytes = Arrays.copyOf(expected.array(), expected.position());

                var request = batch.getChunk();
                request.wx = wx;
                request.wy = wy;
                request.crc = 0;
                request.requestNumber = lane * CHUNKS_PER_LANE + i;
                batch.chunks.add(request);
                pending.put(request.requestNumber, new Expected(lane, wx, wy, bytes, download.workerThread));
            }
            download.ccrWaiting.add(batch);
        }

        for (int lane = 0; lane < downloads.size(); lane++) {
            MEASURED_BURST.set(this);
            long start = System.nanoTime();
            try {
                downloads.get(lane).update();
            } finally {
                MEASURED_BURST.remove();
            }
            long elapsed = System.nanoTime() - start;
            for (int i = 0; i < CHUNKS_PER_LANE; i++) {
                var expected = pending.get(lane * CHUNKS_PER_LANE + i);
                expected.started = start;
                expected.updateNanos = elapsed;
            }
        }
    }

    boolean poll(Path directory) throws Exception {
        for (Fragment fragment; (fragment = received.poll()) != null;) {
            var packet = ByteBuffer.wrap(fragment.bytes());
            require(Byte.toUnsignedInt(packet.get()) == 134, "Unexpected RakNet marker");
            require(PacketType.getById(packet.getShort()) == PacketType.SentChunk, "Expected SentChunk");
            int request = packet.getInt();
            int parts = packet.getInt();
            int index = packet.getInt();
            int length = packet.getInt();
            int offset = packet.getInt();
            int count = packet.getInt();
            Expected expected = pending.get(request);
            require(expected != null && fragment.guid() == expected.lane + 1L
                && fragment.sender() == expected.worker, "Unexpected request, recipient or sender for " + request);
            require(length > 0 && parts == (length - 1) / FRAGMENT_SIZE + 1
                && index >= 0 && index < parts && offset == index * FRAGMENT_SIZE
                && count == Math.min(FRAGMENT_SIZE, length - offset) && count == packet.remaining(),
                "Invalid SentChunk fragment for " + request);
            var assembly = assembling.computeIfAbsent(request, ignored -> new Assembly(length, parts));
            require(assembly.bytes.length == length && !assembly.seen[index], "Inconsistent or duplicate packet for " + request);
            packet.get(assembly.bytes, offset, count);
            assembly.seen[index] = true;
            if (++assembly.count == parts) {
                int decodedBytes = verifyChunk(assembly.bytes, expected.bytes, request);
                csv.append(request).append(',').append(expected.lane).append(',').append(expected.wx).append(',')
                    .append(expected.wy).append(',').append(decodedBytes).append(',').append(parts).append(',')
                    .append(expected.updateNanos).append(',').append(fragment.sentAt() - expected.started).append(',')
                    .append(expected.serializeNanos).append(',').append(expected.serializeCalls).append('\n');
                assembling.remove(request);
                pending.remove(request);
            }
        }
        require(pending.isEmpty() || System.nanoTime() < deadline, "Timed out waiting for " + pending.size() + " chunks");
        if (!pending.isEmpty()) return false;
        Files.writeString(directory.resolve(report), csv);
        return true;
    }

    void close() {
        for (var download : downloads) download.destroy();
        downloads.clear();
    }

    static StreamingWorkload.Position requestPosition(StreamingWorkload.Position origin, int index) {
        return new StreamingWorkload.Position(origin.chunkX() + index % 4 - 1, origin.chunkY() + index / 4);
    }

    public static long startSerializationSample() {
        return MEASURED_BURST.get() == null ? 0 : System.nanoTime();
    }

    public static void finishSerializationSample(int request, long started) {
        if (started != 0) {
            var expected = MEASURED_BURST.get().pending.get(request);
            expected.serializeNanos += System.nanoTime() - started;
            expected.serializeCalls++;
        }
    }

    public static class SerializationTiming {
        @Advice.OnMethodEnter
        public static long enter() { return startSerializationSample(); }

        @Advice.OnMethodExit
        public static void exit(@Advice.Enter long started, @Advice.Argument(0) ClientChunkRequest.Chunk request) {
            finishSerializationSample(request.requestNumber, started);
        }
    }

    private int verifyChunk(byte[] compressed, byte[] expected, int request) throws Exception {
        byte[] bytes;
        int length;
        try (var inflater = new Inflater()) {
            inflater.setInput(compressed);
            byte[] envelope = new byte[HEADER_SIZE];
            require(inflater.inflate(envelope) == HEADER_SIZE, "Missing chunk envelope for " + request);
            length = ByteBuffer.wrap(envelope).getInt(5);
            require(length >= HEADER_SIZE && length <= 8 * 1024 * 1024, "Invalid chunk size for " + request);
            bytes = Arrays.copyOf(envelope, length + 1);
            int offset = HEADER_SIZE;
            while (!inflater.finished() && offset < bytes.length) {
                int size = inflater.inflate(bytes, offset, bytes.length - offset);
                if (size == 0) break;
                offset += size;
            }
            require(inflater.finished() && inflater.getRemaining() == 0 && offset == length,
                "Chunk length or deflate stream changed for " + request);
        }
        var header = ByteBuffer.wrap(bytes);
        var crc = new CRC32();
        crc.update(bytes, HEADER_SIZE, length - HEADER_SIZE);
        require(header.get() == 0 && header.getInt() == 253 && header.getInt() == length
            && header.getLong() == crc.getValue(), "Invalid vanilla chunk envelope for " + request);
        if (checkCommittedSquare) {
            boolean found = false;
            for (int offset = HEADER_SIZE; offset + expected.length <= length; offset++) {
                if (Arrays.equals(bytes, offset, offset + expected.length, expected, 0, expected.length)) {
                    found = true;
                    break;
                }
            }
            require(found, "Download is missing the committed native square record for request " + request);
        } else {
            require(length == expected.length && Arrays.equals(bytes, 0, length, expected, 0, expected.length),
                "Payload differs from the original owner-thread serializer for request " + request);
        }
        return length;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record Fragment(long guid, Thread sender, long sentAt, byte[] bytes) {}

    private static final class Expected {
        final int lane;
        final int wx;
        final int wy;
        final byte[] bytes;
        final Thread worker;
        long started;
        long updateNanos;
        long serializeNanos;
        int serializeCalls;

        Expected(int lane, int wx, int wy, byte[] bytes, Thread worker) {
            this.lane = lane;
            this.wx = wx;
            this.wy = wy;
            this.bytes = bytes;
            this.worker = worker;
        }
    }

    private static final class Assembly {
        final byte[] bytes;
        final boolean[] seen;
        int count;

        Assembly(int length, int parts) {
            bytes = new byte[length];
            seen = new boolean[parts];
        }
    }

    private final class RecordingPeer extends RakNetPeerInterface {
        @Override public int SendRaw(ByteBuffer data, int priority, int reliability, byte ordering, long guid, boolean broadcast) {
            var copy = data.duplicate();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            received.add(new Fragment(guid, Thread.currentThread(), System.nanoTime(), bytes));
            return 1;
        }
    }
}

