package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.experimental.chunks.ChunkSquareMutations;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.ServerMap;

/** Repeated native writes to the same squares, followed by a detached JDBC oracle in the parent. */
final class ChunkSquareMutationProbe {
    static final int SQUARES = 48;
    private static final int FRAMES = 12;
    private final List<IsoObject> objects = new ArrayList<>(SQUARES);
    private final ChunkSquareMutations.Stats before = ChunkSquareMutations.stats();
    private final long started = System.nanoTime();
    private int frames;

    ChunkSquareMutationProbe(ServerMap map, StreamingWorkload.Cell cell) {
        int originX = cell.x() * 64;
        int originY = cell.y() * 64;
        for (int y = originY; y < originY + 64 && objects.size() < SQUARES; y++) {
            for (int x = originX; x < originX + 64 && objects.size() < SQUARES; x++) {
                var square = map.getGridSquare(x, y, 0);
                if (square == null || square.getFloor() == null) continue;
                var object = new IsoObject(square.getCell(), square, square.getFloor().getSprite());
                square.AddTileObject(object);
                objects.add(object);
            }
        }
        if (objects.size() != SQUARES) throw new IllegalStateException("Insufficient square mutation fixture coverage");
        verifyRemovalHooks(objects.getFirst().getSquare());
    }

    private static void verifyRemovalHooks(IsoGridSquare square) {
        var moving = new IsoMovingObject(false);
        moving.setSquare(square);
        moving.setMovingSquare(square);
        var absent = new IsoObject(square.getCell(), square, square.getFloor().getSprite());
        long marks = ChunkSquareMutations.stats().marks();
        moving.removeFromSquare();
        absent.removeFromSquare();
        require(!square.getMovingObjects().contains(moving), "Native transient removal did not run");
        require(ChunkSquareMutations.stats().marks() == marks, "Transient or absent removal dirtied the square");

        var persisted = new IsoObject(square.getCell(), square, square.getFloor().getSprite());
        square.getObjects().add(persisted);
        marks = ChunkSquareMutations.stats().marks();
        persisted.removeFromSquare();
        require(!square.getObjects().contains(persisted), "Native persisted object removal did not run");
        require(ChunkSquareMutations.stats().marks() == marks + 1, "Persisted object removal must dirty its square");

        var body = new IsoDeadBody(square.getCell());
        body.setSquare(square);
        square.getStaticMovingObjects().add(body);
        marks = ChunkSquareMutations.stats().marks();
        body.removeFromSquare();
        require(!square.getStaticMovingObjects().contains(body), "Native corpse removal did not run");
        require(ChunkSquareMutations.stats().marks() == marks + 1, "Corpse removal must dirty the persisted square");
        body.removeFromSquare();
        require(ChunkSquareMutations.stats().marks() == marks + 1, "Repeated corpse removal dirtied the square");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    boolean sample(Path directory) throws IOException {
        if (frames < FRAMES) {
            for (var object : objects) {
                for (int edit = 0; edit < 4; edit++) {
                    object.setCustomColor((frames + 1) / 16f, edit / 4f, 0.625f, 1f);
                }
            }
            frames++;
            if (frames == FRAMES) {
                var removed = objects.getLast();
                if (removed.getSquare().RemoveTileObject(removed) < 0) {
                    throw new IllegalStateException("Native square removal failed");
                }
            }
            return false;
        }
        var stats = ChunkSquareMutations.stats();
        if (stats.dirty() != 0 || stats.committed() < stats.captured()) {
            if (System.nanoTime() - started > 15_000_000_000L) {
                throw new IllegalStateException("Square projection did not drain: " + stats);
            }
            return false;
        }
        var expected = new StringBuilder();
        var buffer = ByteBuffer.allocate(262144);
        for (var object : objects) {
            var square = object.getSquare();
            buffer.clear();
            square.save(buffer, null, false);
            expected.append(square.getX()).append(',').append(square.getY()).append(',').append(square.getZ())
                .append(',').append(Base64.getEncoder().encodeToString(Arrays.copyOf(buffer.array(), buffer.position())))
                .append('\n');
        }
        Files.writeString(directory.resolve("chunk-square-expected.csv"), expected);
        Files.writeString(directory.resolve("chunk-square-metrics.properties"), """
            squares=%d
            workloadFrames=%d
            marks=%d
            captures=%d
            captureNanos=%d
            maxCaptureNanos=%d
            bytes=%d
            gaps=%d
            committed=%d
            batches=%d
            commitNanos=%d
            maxCommitLagNanos=%d
            """.formatted(SQUARES, frames, stats.marks() - before.marks(), stats.captured() - before.captured(),
                stats.captureNanos() - before.captureNanos(), stats.maxCaptureNanos(), stats.bytes() - before.bytes(),
                stats.gaps() - before.gaps(), stats.committed() - before.committed(), stats.batches() - before.batches(),
                stats.commitNanos() - before.commitNanos(), stats.maxCommitLagNanos()));
        return true;
    }
}
