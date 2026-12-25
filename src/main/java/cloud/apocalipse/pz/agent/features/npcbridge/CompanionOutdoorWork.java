package cloud.apocalipse.pz.agent.features.npcbridge;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** One timed job per lease. A final result is recorded before any effect is attempted. */
final class CompanionOutdoorWork {
    private static final long POLL_LIMIT = TimeUnit.SECONDS.toNanos(4);

    record Request(String kind, long operation, int x, int y, int z) {
        static Request parse(String kind, String payload) {
            String[] fields = payload.split(" ", -1);
            if (fields.length != 4 || !("fish".equals(kind) || "hunt".equals(kind)
                    || "survey".equals(kind) || "fortify".equals(kind))) {
                throw new IllegalArgumentException("Invalid outdoor request");
            }
            var request = new Request(kind, Long.parseLong(fields[0]), Integer.parseInt(fields[1]),
                    Integer.parseInt(fields[2]), Integer.parseInt(fields[3]));
            if (request.operation <= 0 || request.x < 0 || request.y < 0 || request.z < -32 || request.z > 31) {
                throw new IllegalArgumentException("Invalid outdoor post");
            }
            return request;
        }
    }

    private Request current;
    private long dueAt;
    private long polledAt;
    private Supplier<String> commit;
    private String result = "failed";

    void interrupt() {
        if (commit != null) {
            commit = null;
            result = "failed";
        }
    }

    String execute(Request request, long now, boolean allowed, Function<Request, Supplier<String>> prepare) {
        if (current != null && request.operation() <= current.operation()) {
            if (!request.equals(current)) return "failed";
            if (commit == null) return result;
            if (!allowed || now - polledAt >= POLL_LIMIT) interrupt();
            else if (now - dueAt >= 0) {
                var effect = commit;
                interrupt();
                result = effect.get();
            } else polledAt = now;
            return result;
        }
        interrupt();
        current = request;
        result = "failed";
        if (!allowed) return result;
        commit = prepare.apply(request);
        if (commit != null) {
            long duration = switch (request.kind()) {
                case "fish" -> 6000;
                case "fortify" -> 2600;
                default -> 1500;
            };
            dueAt = now + TimeUnit.MILLISECONDS.toNanos(duration);
            polledAt = now;
            result = "running";
        }
        return result;
    }
}
