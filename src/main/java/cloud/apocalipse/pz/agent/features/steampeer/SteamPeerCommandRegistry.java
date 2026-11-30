package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.HashMap;
import java.util.Map;

/** IDs are allocated on the server game thread and remain stable for its session. */
final class SteamPeerCommandRegistry {
    private final Map<String, Integer> ids = new HashMap<>();
    private final String[] names = new String[SteamPeerCommandTable.MAX_ID + 1];

    int resolve(String name) {
        if (!SteamPeerPayload.validCommand(name)) return SteamPeerCommandTable.UNKNOWN;
        Integer existing = ids.get(name);
        if (existing != null) return existing;
        if (ids.size() >= SteamPeerCommandTable.MAX_ID) return SteamPeerCommandTable.UNKNOWN;
        int id = ids.size() + 1;
        ids.put(name, id);
        names[id] = name;
        return id;
    }

    String name(int id) { return names[id]; }
}
