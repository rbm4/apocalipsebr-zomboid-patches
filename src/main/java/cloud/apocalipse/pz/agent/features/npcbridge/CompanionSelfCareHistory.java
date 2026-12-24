package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.SelfCareWire.Phase;
import cloud.apocalipse.pz.companion.SelfCareWire.Request;
import cloud.apocalipse.pz.companion.SelfCareWire.Result;
import cloud.apocalipse.pz.companion.SelfCareWire.Status;
import java.util.function.Function;

final class CompanionSelfCareHistory {
    private Request current;
    private Result result;
    private Execution execution;
    private long dueAt;

    boolean running() {
        return result != null && result.status() == Status.RUNNING;
    }

    Result execute(Request request, long now, Function<Request, Execution> begin) {
        if (current != null) {
            if (request.operation() < current.operation()) return failed(request.operation());
            if (request.operation() == current.operation()) {
                if (!samePayload(request, current)) return failed(request.operation());
                if (result.status() != Status.RUNNING) return result;
                if (request.phase() == Phase.START) return result;
                if (request.phase() == Phase.CANCEL) return finish(Status.CANCELLED);
                if (request.phase() == Phase.POLL) return poll(now);
                return failed(request.operation());
            }
        }
        if (request.phase() != Phase.START) return failed(request.operation());
        if (result != null && result.status() == Status.RUNNING) return failed(request.operation());

        current = request;
        result = failed(request.operation());
        execution = null;
        dueAt = 0;
        try {
            Execution candidate = begin.apply(request);
            if (candidate == null || !candidate.valid()) return result;
            long duration = candidate.durationNanos();
            if (duration < 0) return result;
            long candidateDueAt = now + duration;
            execution = candidate;
            dueAt = candidateDueAt;
            result = new Result(request.operation(), Status.RUNNING);
        } catch (RuntimeException failure) {
            execution = null;
            dueAt = 0;
        }
        return result;
    }

    interface Execution {
        long durationNanos();
        boolean valid();
        boolean commit();
    }

    private Result poll(long now) {
        Execution active = execution;
        if (active == null) return finish(Status.FAILED);
        try {
            if (!active.valid()) return finish(Status.FAILED);
        } catch (RuntimeException failure) {
            return finish(Status.FAILED);
        }
        if (now - dueAt < 0) return result;

        execution = null;
        dueAt = 0;
        result = failed(current.operation());
        try {
            if (active.commit()) result = new Result(current.operation(), Status.COMPLETED);
        } catch (RuntimeException failure) {
            return result;
        }
        return result;
    }

    private Result finish(Status status) {
        execution = null;
        dueAt = 0;
        result = new Result(current.operation(), status);
        return result;
    }

    private static Result failed(long operation) {
        return new Result(operation, Status.FAILED);
    }

    private static boolean samePayload(Request left, Request right) {
        return left.operation() == right.operation()
                && left.actorId() == right.actorId()
                && left.kind() == right.kind()
                && left.itemId() == right.itemId()
                && left.bodyPart() == right.bodyPart();
    }
}
