package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/** Client state for one server-authorized pairing. */
final class SteamPeerCommandTable {
    static final int MAX_ID = 255;
    static final int UNKNOWN = 0;
    static final int REJECTED = -1;
    private static final int MAX_REJECTIONS = 16;

    private final long routeId;
    private final boolean binaryBodies;
    private final boolean positionV2;
    private final String[] incoming = new String[MAX_ID + 1];
    private final Map<String, Integer> incomingIds = new HashMap<>();
    private final Map<String, Integer> outgoing = new HashMap<>();
    private final LinkedHashSet<String> rejected = new LinkedHashSet<>();

    SteamPeerCommandTable(long routeId) {
        this(routeId, false);
    }

    SteamPeerCommandTable(long routeId, boolean binaryBodies) {
        this(routeId, binaryBodies, false);
    }

    SteamPeerCommandTable(long routeId, boolean binaryBodies, boolean positionV2) {
        this.routeId = routeId;
        this.binaryBodies = binaryBodies;
        this.positionV2 = positionV2;
    }

    long routeId() { return routeId; }
    boolean binaryBodies() { return binaryBodies; }
    boolean positionV2() { return positionV2; }

    synchronized String incomingName(int id) { return incoming[id]; }

    synchronized int outgoingId(String name) {
        return rejected.contains(name) ? REJECTED : outgoing.getOrDefault(name, UNKNOWN);
    }

    synchronized boolean install(int id, String name) {
        if (id <= UNKNOWN || id > MAX_ID || !SteamPeerPayload.validCommand(name)) return false;
        Integer existing = incomingIds.get(name);
        if (existing != null && existing != id || incoming[id] != null && !incoming[id].equals(name)) return false;
        incoming[id] = name;
        incomingIds.put(name, id);
        return true;
    }

    synchronized void confirm(int id, String name) {
        if (install(id, name)) {
            rejected.remove(name);
            outgoing.put(name, id);
        } else if (id == UNKNOWN && !outgoing.containsKey(name) && rejected.add(name) && rejected.size() > MAX_REJECTIONS) {
            rejected.removeFirst();
        }
    }
}
