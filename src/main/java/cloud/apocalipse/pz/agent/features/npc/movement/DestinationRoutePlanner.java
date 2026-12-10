package cloud.apocalipse.pz.agent.features.npc.movement;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;

/** Bounded same-floor A* navigation to an objective. No objective selection or native movement. */
public final class DestinationRoutePlanner {
    public static final int MAX_TILES = 256;
    private static final int MAX_DEPTH = 64;
    private static final int[][] DIRECTIONS = {{1,0},{0,1},{-1,0},{0,-1}};
    public enum Outcome { FOUND, PARTIAL, BLOCKED, SEARCH_LIMIT, CAPTURE_LIMIT, EXPIRED }
    public record Search(List<Tile> route, Outcome outcome) {
        public Search { route = List.copyOf(route); }
    }

    private DestinationRoutePlanner() { }
    private record Node(Tile tile, Node parent, int depth, long cost, long order) { }
    public static List<Tile> plan(MovementGrid grid, Tile start, Tile destination) {
        return search(grid,start,destination,false).route();
    }
    /** A bounded progress leg is not arrival at the requested objective. */
    public static List<Tile> planLeg(MovementGrid grid,Tile start,Tile destination){return search(grid,start,destination,true).route();}
    public static Search search(MovementGrid grid,Tile start,Tile destination,boolean partial){
        return new Progress(start,destination,partial,MAX_TILES,MAX_DEPTH).advance(grid,MAX_TILES);
    }

    /** One search frontier. The owner supplies the traversal policy on each advance. */
    public static final class Progress {
        private final Tile destination;
        private final boolean partial;
        private final int maxTiles, maxDepth;
        private final Node root;
        private final Map<Tile, Node> best = new HashMap<>();
        private final PriorityQueue<Node> queue;
        private Node nearest;
        private long nearestDistance, order;
        private int expanded;
        private boolean limited;

        public Progress(Tile start, Tile destination, boolean partial, int maxTiles, int maxDepth) {
            this.destination = destination;
            this.partial = partial;
            this.maxTiles = maxTiles;
            this.maxDepth = maxDepth;
            queue = new PriorityQueue<>(Comparator.comparingLong((Node node) -> node.cost() + distance(node.tile()))
                .thenComparing(Comparator.comparingLong(Node::cost).reversed()).thenComparingLong(Node::order));
            root = new Node(start, null, 0, 0, order++);
            nearest = root;
            nearestDistance = distance(start);
            best.put(start, root);
            queue.add(root);
        }

        /** Returns null when the current slice is exhausted and work remains. */
        public Search advance(MovementGrid grid, int budget) {
            if (!grid.available() || !grid.walkable(root.tile()) || !partial && !grid.walkable(destination))
                return new Search(List.of(), Outcome.BLOCKED);

            for (int work = 0; work < budget && expanded < maxTiles && !queue.isEmpty(); work++, expanded++) {
                var node = queue.remove();
                if (best.get(node.tile()) != node) continue;
                long remaining = distance(node.tile());
                if (remaining < nearestDistance) {
                    nearest = node;
                    nearestDistance = remaining;
                }
                if (node.tile().equals(destination)) return result(node, Outcome.FOUND);
                expand(grid, node);
            }
            if (!queue.isEmpty() && expanded < maxTiles) return null;
            if (partial && nearest != root) return result(nearest, Outcome.PARTIAL);
            return new Search(List.of(), limited || !queue.isEmpty() ? Outcome.SEARCH_LIMIT : Outcome.BLOCKED);
        }

        private void expand(MovementGrid grid, Node node) {
            for (var direction : DIRECTIONS) {
                var next = new Tile(node.tile().x()+direction[0], node.tile().y()+direction[1]);
                if (!grid.walkable(next)) continue;
                int cost = grid.traversalCost(node.tile(), next);
                if (cost <= 0) continue;
                long total = node.cost()+cost;
                var previous = best.get(next);
                if (previous != null && previous.cost() <= total) continue;
                if (node.depth() >= maxDepth || previous == null && best.size() >= maxTiles) {
                    limited = true;
                    continue;
                }
                var child = new Node(next, node, node.depth()+1, total, order++);
                best.put(next, child);
                queue.add(child);
            }
        }

        private long distance(Tile tile) {
            return Math.abs((long)tile.x()-destination.x())+Math.abs((long)tile.y()-destination.y());
        }
    }

    private static Search result(Node end, Outcome outcome) {
        var route = new ArrayList<Tile>();
        for (var node = end; node != null; node = node.parent()) route.add(node.tile());
        Collections.reverse(route);
        return new Search(route, outcome);
    }
}
