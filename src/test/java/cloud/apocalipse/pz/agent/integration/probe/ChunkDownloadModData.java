package cloud.apocalipse.pz.agent.integration.probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.KahluaTable;
import zombie.iso.IsoChunk;
import zombie.network.ServerMap;

/** Deliberately densifies existing chunks with shapes observed in the installed building mods. */
final class ChunkDownloadModData {
    static final String COVERAGE = "chunk-download-mod-data-coverage.csv";
    private final List<Edit> edits = new ArrayList<>();

    void seed(ServerMap map, List<StreamingWorkload.Position> players, Path output) throws IOException {
        var positions = new HashSet<StreamingWorkload.Position>();
        var coverage = new StringBuilder("wx,wy,min_z,max_z,squares,objects,containers,basement_markers\n");
        for (var player : players) {
            for (int i = 0; i < ChunkDownloadBurst.CHUNKS_PER_LANE; i++) {
                var position = ChunkDownloadBurst.requestPosition(player, i);
                if (!positions.add(position)) continue;
                var chunk = map.getChunk(position.chunkX(), position.chunkY());
                seedChunk(chunk, position, coverage);
            }
        }
        Files.writeString(output.resolve(COVERAGE), coverage);
    }

    private void seedChunk(IsoChunk chunk, StreamingWorkload.Position position, StringBuilder coverage) {
        int squares = 0;
        int objects = 0;
        int containers = 0;
        int markers = 0;
        for (int z = chunk.getMinLevel(); z <= chunk.getMaxLevel(); z++) {
            boolean markerPlaced = false;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    var square = chunk.getGridSquare(x, y, z);
                    if (square == null || !square.shouldSave()) continue;
                    squares++;
                    put(square.getModData(), "ConnectedToStairsfalse", Boolean.TRUE);
                    for (var object : square.getObjects()) {
                        if (!object.Serialize()) continue;
                        objects++;
                        var data = object.getModData();
                        var sprite = object.getSprite();
                        String tile = sprite == null || sprite.getName() == null ? "fixture_tile" : sprite.getName();
                        put(data, "builderEntry", tile);

                        var overlays = J2SEPlatform.getInstance().newTable();
                        for (int j = 0; j < 4; j++) {
                            overlays.rawset("floors_interior_tilesandwood_01_" + (j + objects % 16), Boolean.TRUE);
                        }
                        put(data, "builderOverlays", overlays);

                        if (object.getContainerCount() > 0) {
                            containers++;
                            var movable = J2SEPlatform.getInstance().newTable();
                            movable.rawset("builderEntry", tile);
                            movable.rawset("builderUid", position.chunkX() + "-" + position.chunkY() + "-" + objects);
                            put(data, "movableData", movable);
                        }
                        if (z < 0 && !markerPlaced) {
                            put(data, "aparosa_BD_LevelMarker", Boolean.TRUE);
                            markerPlaced = true;
                            markers++;
                        }
                    }
                }
            }
        }
        coverage.append(position.chunkX()).append(',').append(position.chunkY()).append(',')
            .append(chunk.getMinLevel()).append(',').append(chunk.getMaxLevel()).append(',').append(squares)
            .append(',').append(objects).append(',').append(containers).append(',').append(markers).append('\n');
    }

    private void put(KahluaTable table, String key, Object value) {
        edits.add(new Edit(table, key, table.rawget(key)));
        table.rawset(key, value);
    }

    void close() {
        for (int i = edits.size() - 1; i >= 0; i--) {
            var edit = edits.get(i);
            edit.table().rawset(edit.key(), edit.previous());
        }
        edits.clear();
    }

    private record Edit(KahluaTable table, String key, Object previous) {}
}
