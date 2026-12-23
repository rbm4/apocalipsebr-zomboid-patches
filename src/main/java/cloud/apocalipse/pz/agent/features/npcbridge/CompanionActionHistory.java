package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ActionWire;
import cloud.apocalipse.pz.companion.Wire;
import java.io.IOException;

/** One socket worker owns this history for one lease. Operations advance monotonically. */
final class CompanionActionHistory {
    private ActionWire.Request previous;
    private ActionWire.Result result;

    ActionWire.Result execute(ActionWire.Request request, DoorExecutor executor) throws IOException {
        if (request.equals(previous)) return result;
        if (previous != null && request.operation() <= previous.operation()) {
            return new ActionWire.Result(request.operation(), new byte[0]);
        }
        byte[] state = executor.open(request.door());
        result = new ActionWire.Result(request.operation(), state);
        previous = request;
        return result;
    }

    @FunctionalInterface
    interface DoorExecutor {
        byte[] open(Wire.DoorRequest door) throws IOException;
    }
}
