package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.WorldKnowledgeWire;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import zombie.WorldSoundManager;
import zombie.characters.IsoPlayer;
import zombie.iso.LosUtil;

/** Server-thread samples of native world sounds, detached before pooled sounds are released. */
final class CompanionWorldSounds {
    private static final int HISTORY_LIMIT = 128;
    private static final int SCAN_LIMIT = 256;
    private static final int SOUND_LIMIT = 8;
    private final ArrayDeque<Sound> history = new ArrayDeque<>();
    private IdentityHashMap<WorldSoundManager.WorldSound, Boolean> seen = new IdentityHashMap<>();
    private long sequence;

    private record Sound(long id, int x, int y, int z, int radius, int sourceIdentity, long at) { }

    void clear() {
        history.clear();
        seen.clear();
    }

    void sample(long now) {
        List<WorldSoundManager.WorldSound> sounds = WorldSoundManager.instance.soundList;
        IdentityHashMap<WorldSoundManager.WorldSound, Boolean> current = new IdentityHashMap<>();
        synchronized (sounds) {
            for (int index = Math.max(0, sounds.size() - SCAN_LIMIT); index < sounds.size(); index++) {
                WorldSoundManager.WorldSound sound = sounds.get(index);
                if (sound == null) {
                    continue;
                }
                current.put(sound, Boolean.TRUE);
                if (seen.containsKey(sound) || sound.volume <= 0 || sound.radius < 4) {
                    continue;
                }
                if (history.size() == HISTORY_LIMIT) {
                    history.removeFirst();
                }
                history.addLast(new Sound(++sequence, sound.x, sound.y, sound.z, Math.min(20, sound.radius),
                        sound.source == null ? 0 : System.identityHashCode(sound.source), now));
            }
        }
        seen = current;
        while (!history.isEmpty() && now - history.getFirst().at() > 15_000_000_000L) {
            history.removeFirst();
        }
    }

    List<WorldKnowledgeWire.Clue> nearby(IsoPlayer player, long now) {
        List<WorldKnowledgeWire.Clue> result = new ArrayList<>(SOUND_LIMIT);
        for (Sound sound : history.reversed()) {
            long age = (now - sound.at()) / 1_000_000L;
            if (age < 0 || age > WorldKnowledgeWire.SOUND_MAX_AGE_MS || sound.z() != player.getZi()
                    || sound.sourceIdentity() == System.identityHashCode(player)
                    || !WorldKnowledgeWire.soundInRange(player.getX(), player.getY(),
                            sound.x(), sound.y(), sound.radius())) {
                continue;
            }
            result.add(new WorldKnowledgeWire.Clue(sound.id(), -1, WorldKnowledgeWire.Kind.SOUND,
                    sound.x(), sound.y(), sound.z(), sound.radius(), (int) age, occluded(player, sound)));
            if (result.size() == SOUND_LIMIT) {
                break;
            }
        }
        return result;
    }

    private static boolean occluded(IsoPlayer player, Sound sound) {
        if (player.getCell().getGridSquare(sound.x(), sound.y(), sound.z()) == null) {
            return true;
        }
        LosUtil.TestResults sight = LosUtil.lineClear(player.getCell(), player.getXi(), player.getYi(),
                player.getZi(), sound.x(), sound.y(), sound.z(), false);
        return sight == LosUtil.TestResults.Blocked || sight == LosUtil.TestResults.ClearThroughClosedDoor;
    }
}
