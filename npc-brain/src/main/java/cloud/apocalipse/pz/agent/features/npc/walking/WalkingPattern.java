package cloud.apocalipse.pz.agent.features.npc.walking;

import java.util.List;
import java.util.function.Predicate;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;

/** Destination progression and navigation scope, independent of actors, packets and traversal mechanics. */
public interface WalkingPattern {
    interface World extends MovementGrid { Predicate<Tile> buildingScope(Tile home); }
    record Context(World world, Tile current, Tile home, int z, long sequence) { }
    MovementGrid scope(Context context);
    List<Tile> plan(Context context);
    default boolean indoor() { return false; }
    default void completed(boolean success) { }
}
