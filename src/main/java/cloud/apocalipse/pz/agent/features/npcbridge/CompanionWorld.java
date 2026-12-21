package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.companion.Wire;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import zombie.GameTime;
import zombie.SandboxOptions;
import zombie.core.Core;
import zombie.core.network.ByteBufferWriter;
import zombie.erosion.ErosionMain;
import zombie.globalObjects.SGlobalObjects;
import zombie.iso.IsoWorld;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.network.ServerOptions;
import zombie.world.WorldDictionary;

/** Native capture on the server owner; socket workers receive detached, bounded byte arrays. */
final class CompanionWorld {
    record Request(short actorId, Wire.ChunkQuery chunk, boolean clock, Wire.DoorRequest door, CompletableFuture<Capture> result) {
        Request(short actorId, Wire.ChunkQuery chunk) { this(actorId, chunk, false, null, new CompletableFuture<>()); }
        static Request clock(short actorId) { return new Request(actorId, null, true, null, new CompletableFuture<>()); }
        static Request door(Wire.DoorRequest door) { return new Request(door.actorId(), null, false, door, new CompletableFuture<>()); }
    }
    record Capture(Wire.ChunkStatus status, byte[] data, byte[] objects) { }

    private final CRC32 crc = new CRC32();
    private ByteBuffer chunkBuffer = ByteBuffer.allocate(64 * 1024);
    private ByteBuffer worldBuffer;
    private final ByteBuffer objectBuffer = ByteBuffer.allocate(Wire.MAX_OBJECT_BYTES);

    void capture(Request request, Wire.ActorBaseline actor, Wire.ChunkPosition center, String key, ServerHumanFactory factory) {
        if (request.result().isDone()) return;
        try {
            if (request.actorId() != actor.onlineId() || !factory.hasCompanion(key, actor.onlineId())) {
                throw new IOException("World request has no active actor lease");
            }
            var query = request.chunk();
            if (request.door() != null) {
                request.result().complete(new Capture(Wire.ChunkStatus.SNAPSHOT, factory.operateCompanionDoor(key, request.door()), new byte[0]));
            } else {
                request.result().complete(request.clock() ? clock() : query == null ? bootstrap(actor, key, factory) : captureChunk(center, query));
            }
        } catch (Exception | LinkageError failure) {
            request.result().completeExceptionally(failure);
        }
    }

    private Capture bootstrap(Wire.ActorBaseline actor, String key, ServerHumanFactory factory) throws IOException {
        var nativeWorld = worldBuffer();
        var writer = new ByteBufferWriter(nativeWorld);
        writer.putInt((int) actor.x());
        writer.putInt((int) actor.y());
        writer.putInt((int) actor.z());
        writer.putInt(ServerOptions.instance.getPublicOptions().size());
        for (String option : ServerOptions.instance.getPublicOptions()) {
            writer.putUTF(option);
            writer.putUTF(ServerOptions.instance.getOption(option));
        }
        SandboxOptions.instance.save(nativeWorld);
        writeClock(writer);
        ErosionMain.getInstance().getConfig().save(writer);
        SGlobalObjects.saveInitialStateForClient(writer);
        writer.putInt(GameServer.resetId);
        writer.putUTF(Core.getInstance().getPoisonousBerry());
        writer.putUTF(Core.getInstance().getPoisonousMushroom());
        WorldDictionary.saveDataForClient(writer);
        var profile = ByteBuffer.allocate(Wire.MAX_CHUNK_BYTES);
        int bareHandsId = factory.saveCompanionProfile(key, actor.onlineId(), profile);
        var buffer = new ByteArrayOutputStream();
        var output = new DataOutputStream(buffer);
        output.writeShort(actor.onlineId());
        output.writeUTF(GameServer.gameMap);
        output.writeInt(IsoWorld.getWorldVersion());
        output.writeInt(bareHandsId);
        Wire.writeBytes(output, copy(nativeWorld), Wire.MAX_CHUNK_BYTES);
        Wire.writeBytes(output, copy(profile), Wire.MAX_CHUNK_BYTES);
        if (buffer.size() > Wire.MAX_PAYLOAD) throw new IOException("World bootstrap exceeds frame limit");
        return new Capture(Wire.ChunkStatus.SNAPSHOT, buffer.toByteArray(), new byte[0]);
    }

    private ByteBuffer worldBuffer() {
        if (worldBuffer == null) worldBuffer = ByteBuffer.allocate(Wire.MAX_CHUNK_BYTES);
        worldBuffer.clear();
        return worldBuffer;
    }

    private Capture clock() throws IOException {
        var buffer = worldBuffer();
        writeClock(new ByteBufferWriter(buffer));
        return new Capture(Wire.ChunkStatus.SNAPSHOT, copy(buffer), new byte[0]);
    }

    private static void writeClock(ByteBufferWriter writer) throws IOException {
        var clock = GameTime.getInstance();
        var data = clock.getModData();
        Object camping = data.rawget("camping");
        Object farming = data.rawget("farming");
        Object trapping = data.rawget("trapping");
        try {
            clock.saveToPacket(writer);
        } finally {
            // The vanilla serializer temporarily removes these entries before writing its packet.
            data.rawset("camping", camping);
            data.rawset("farming", farming);
            data.rawset("trapping", trapping);
        }
    }

    private Capture captureChunk(Wire.ChunkPosition center, Wire.ChunkQuery query) throws IOException {
        if (!center.contains(new Wire.ChunkPosition(query.x(), query.y()))) {
            throw new IOException("Chunk outside actor interest window");
        }
        var map = ServerMap.instance;
        int cellX = map.worldChunkToServerCellXY(query.x()) - map.getMinX();
        int cellY = map.worldChunkToServerCellXY(query.y()) - map.getMinY();
        var cell = map.getCell(cellX, cellY);
        if (map.isInvalidCell(cellX, cellY)) return new Capture(Wire.ChunkStatus.MISSING, null, null);
        if (cell == null || !cell.isLoaded) return new Capture(Wire.ChunkStatus.WAITING, null, null);
        var chunk = map.getChunk(query.x(), query.y());
        if (chunk == null) return new Capture(Wire.ChunkStatus.MISSING, null, null);
        chunkBuffer.clear();
        chunkBuffer = chunk.Save(chunkBuffer, crc, false);
        if (chunkBuffer.position() > Wire.MAX_CHUNK_BYTES) throw new IOException("Native chunk exceeds limit");
        byte[] data = copy(chunkBuffer);
        objectBuffer.clear();
        if (!chunk.saveObjectState(objectBuffer)) objectBuffer.putShort((short) -1);
        return new Capture(Wire.ChunkStatus.SNAPSHOT, data, copy(objectBuffer));
    }

    /** Compression and hashing do not consume the native server simulation thread. */
    static byte[] encodeChunk(Wire.ChunkQuery query, Capture capture) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var output = new DataOutputStream(buffer);
        output.writeInt(query.x());
        output.writeInt(query.y());
        String digest = capture.status() == Wire.ChunkStatus.SNAPSHOT ? Wire.chunkDigest(capture.data(), capture.objects()) : "";
        var status = capture.status();
        if (status == Wire.ChunkStatus.SNAPSHOT && digest.equals(query.digest())) status = Wire.ChunkStatus.UNCHANGED;
        output.writeByte(status.ordinal());
        if (status == Wire.ChunkStatus.SNAPSHOT) {
            output.writeUTF(digest);
            var compressed = new ByteArrayOutputStream();
            var deflater = new Deflater(Deflater.BEST_SPEED);
            try (var zip = new DeflaterOutputStream(compressed, deflater)) {
                zip.write(capture.data());
            } finally {
                deflater.end();
            }
            Wire.writeBytes(output, compressed.toByteArray(), Wire.MAX_CHUNK_BYTES + 64 * 1024);
            Wire.writeBytes(output, capture.objects(), Wire.MAX_OBJECT_BYTES);
        }
        return buffer.toByteArray();
    }

    private static byte[] copy(ByteBuffer buffer) {
        return Arrays.copyOf(buffer.array(), buffer.position());
    }
}
