package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerRuntime;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Operator-provisioned bot identities and the detached account/profile reader. */
final class CompanionAccounts implements AutoCloseable {
    private final Map<String, String> usernames;
    private final Set<String> reserved;
    private final ThreadPoolExecutor reads = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().daemon().name("npc-companion-profiles").factory());

    CompanionAccounts(String setting, CompanionKeys keys) {
        var mappings = new HashMap<String, String>();
        var names = new HashSet<String>();
        if (!setting.isBlank()) {
            for (String entry : setting.split(",", -1)) {
                String[] pair = entry.strip().split("=", -1);
                if (pair.length != 2 || !keys.contains(pair[0]) || !pair[1].matches("[A-Za-z0-9_.-]{3,32}")
                        || !names.add(pair[1].toLowerCase(Locale.ROOT)) || mappings.putIfAbsent(pair[0], pair[1]) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate companion account binding");
                }
            }
        }
        usernames = Map.copyOf(mappings);
        reserved = Set.copyOf(names);
    }

    boolean enabled() { return !usernames.isEmpty(); }

    String username(String key) { return usernames.get(key); }

    boolean reserves(String username) { return username != null && reserved.contains(username.toLowerCase(Locale.ROOT)); }

    CompletableFuture<PlayerRuntime.CompanionProfile> load(String world, String username) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return PlayerRuntime.loadCompanion(world, username);
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        }, reads);
    }

    @Override public void close() { reads.shutdownNow(); }
}
