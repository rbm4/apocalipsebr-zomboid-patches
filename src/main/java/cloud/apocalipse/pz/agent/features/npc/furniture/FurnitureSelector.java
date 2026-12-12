package cloud.apocalipse.pz.agent.features.npc.furniture;

import java.util.*;
import java.util.function.Predicate;
import static cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;

/** Pure candidate choice. A reservation and live-world validation are still required. */
public final class FurnitureSelector {
    private FurnitureSelector() { }
    private static final List<String> ENTRY_SIDES = List.of("Front", "Left", "Right");

    public record Choice(Token target, String side) { }

    public static Choice choose(Frame frame, Kind kind, Position observer, long now, Set<Choice> refused) {
        return choose(frame, kind, observer, now, refused, token -> true);
    }

    public static Choice choose(Frame frame, Kind kind, Position observer, long now, Set<Choice> refused,
                                Predicate<Token> permitted) {
        if (!frame.fresh(now, 2_000_000_000L)) return null;
        Choice nearest = null;
        double nearestDistance = Double.POSITIVE_INFINITY;
        for (Candidate candidate : frame.candidates()) {
            Token token = candidate.token();
            if (candidate.kind() != kind || token.z() != observer.z() || !candidate.fresh(now) || candidate.occupied()
                || !permitted.test(token)) continue;
            double dx = token.x() + .5 - observer.x();
            double dy = token.y() + .5 - observer.y();
            double distance = dx * dx + dy * dy;
            if (nearest != null && (distance > nearestDistance
                || distance == nearestDistance && token.generation() >= nearest.target().generation())) continue;
            for (String side : ENTRY_SIDES) {
                if (!candidate.seat().sides().contains(side)) continue;
                var choice = new Choice(token, side);
                if (refused.contains(choice)) continue;
                nearest = choice;
                nearestDistance = distance;
                break;
            }
        }
        return nearest;
    }
}
