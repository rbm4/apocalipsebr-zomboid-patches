package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import java.util.Objects;
import java.util.function.Supplier;

final class CompanionFirearmHistory {
    private FirearmWire.Request latest;
    private FirearmWire.Status status;

    boolean isNew(FirearmWire.Request request) {
        return request != null && (latest == null || request.operation() > latest.operation());
    }

    FirearmWire.Result execute(FirearmWire.Request request, Supplier<FirearmWire.Status> apply) {
        if (latest != null && request.operation() <= latest.operation()) {
            FirearmWire.Status replayStatus = request.operation() == latest.operation() && request.equals(latest)
                    ? status : FirearmWire.Status.REJECTED;
            return new FirearmWire.Result(request.operation(), replayStatus);
        }
        latest = request;
        status = FirearmWire.Status.REJECTED;
        status = Objects.requireNonNull(apply.get());
        return new FirearmWire.Result(request.operation(), status);
    }
}
