package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Server observations are independent of the zombie simulation grants carried in the same reply. */
public final class ObservationWire {
    public static final int CONTACT_LIMIT = 16;
    public static final int RADIUS = 5;
    public static final int MAX_AGE_MS = 1250;
    public static final int MAX_PLAYER_NAME = 68;
    private static final int MAX_EQUIPMENT_ITEM_BYTES = 4096;
    public static final int RESULT_BYTES = 3 + 32 + CONTACT_LIMIT * (26 + 3 * MAX_PLAYER_NAME)
            + ZombieWire.RESULT_BYTES + 4 * Float.BYTES + 2 * Byte.BYTES + SelfCareWire.VIEW_BYTES + 2 * Integer.BYTES
            + Byte.BYTES + Integer.BYTES + 2 * Short.BYTES + 2 * MAX_EQUIPMENT_ITEM_BYTES
            + 3 * Byte.BYTES + 2 * Integer.BYTES + NearbyWorldWire.MAX_BYTES + StairWire.MAX_BYTES;
    private static final int VERSION = 14;

    private ObservationWire() { }

    public enum Kind {
        PLAYER, SERVER_ZOMBIE, CLIENT_ZOMBIE, LEASE_ZOMBIE, OTHER_LEASE_ZOMBIE
    }

    public record Contact(Kind kind, short id, int instance, float x, float y, float z, String playerName, float direction, boolean targetingActor, boolean staggered) {
        public Contact(Kind kind, short id, int instance, float x, float y, float z, String playerName,
                       float direction, boolean targetingActor) {
            this(kind, id, instance, x, y, z, playerName, direction, targetingActor, false);
        }
        public Contact(Kind kind, short id, int instance, float x, float y, float z) {
            this(kind, id, instance, x, y, z, null, 0, false);
        }
        public Contact(Kind kind, short id, int instance, float x, float y, float z, String playerName) {
            this(kind, id, instance, x, y, z, playerName, 0, false);
        }
        public boolean zombie() { return kind != Kind.PLAYER; }
        public String identity() { return (zombie() ? "z:" : "p:") + id + ":" + instance; }
    }

    public static boolean validPlayerName(String name) {
        return name != null && !name.isBlank() && name.length() <= MAX_PLAYER_NAME
                && name.codePoints().noneMatch(Character::isISOControl);
    }

    public record Snapshot(float x, float y, float z, float health, float endurance,
                           boolean alive, boolean asleep, boolean onFloor, Wire.Gait gait, boolean complete,
                           int woundedParts, int bleedingParts, float direction, List<Contact> contacts, boolean staggered, int actorInstance) {
        public Snapshot(float x, float y, float z, float health, float endurance, boolean alive, boolean asleep,
                        boolean onFloor, Wire.Gait gait, boolean complete, int woundedParts, int bleedingParts,
                        float direction, List<Contact> contacts) {
            this(x, y, z, health, endurance, alive, asleep, onFloor, gait, complete, woundedParts, bleedingParts,
                    direction, contacts, false, 0);
        }
        public Snapshot { contacts = List.copyOf(contacts); }

        private void write(DataOutputStream out) throws IOException {
            out.writeFloat(x);
            out.writeFloat(y);
            out.writeFloat(z);
            out.writeFloat(health);
            out.writeFloat(endurance);
            out.writeFloat(direction);
            int flags = (alive ? 1 : 0) | (asleep ? 2 : 0) | (onFloor ? 4 : 0)
                    | (staggered ? 8 : 0) | (complete ? 16 : 0) | (gait.ordinal() << 5);
            out.writeByte(flags);
            out.writeByte(woundedParts);
            out.writeByte(bleedingParts);
            out.writeByte(contacts.size());
            for (var contact : contacts) {
                out.writeByte(contact.kind().ordinal());
                out.writeShort(contact.id());
                out.writeInt(contact.instance());
                out.writeFloat(contact.x());
                out.writeFloat(contact.y());
                out.writeFloat(contact.z());
                out.writeFloat(contact.direction());
                out.writeByte((contact.targetingActor() ? 1 : 0) | (contact.staggered() ? 2 : 0));
                if (!contact.zombie()) out.writeUTF(contact.playerName());
            }
            out.writeInt(actorInstance);
        }

        private static Snapshot read(DataInputStream in) throws IOException {
            float x = in.readFloat(), y = in.readFloat(), z = in.readFloat();
            float health = in.readFloat(), endurance = in.readFloat();
            float direction = in.readFloat();
            int flags = in.readUnsignedByte(), wounded = in.readUnsignedByte(), bleeding = in.readUnsignedByte();
            int count = in.readUnsignedByte();
            int gait = flags >>> 5;
            var gaits = Wire.Gait.values();
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                    || !validDirection(direction) || !ratio(health) || !ratio(endurance) || gait >= gaits.length
                    || count > CONTACT_LIMIT
                    || wounded > 32 || bleeding > wounded || (flags & 1) == 0 && count != 0) {
                throw new IOException("Invalid companion observation");
            }
            var contacts = new ArrayList<Contact>(count);
            var identities = new HashSet<String>();
            var kinds = Kind.values();
            for (int i = 0; i < count; i++) {
                int kind = in.readUnsignedByte();
                if (kind >= kinds.length) throw new IOException("Unknown companion contact kind");
                short id = in.readShort();
                int instance = in.readInt();
                float cx = in.readFloat(), cy = in.readFloat(), cz = in.readFloat();
                float contactDirection = in.readFloat();
                int reaction = in.readUnsignedByte();
                if (reaction > 3 || (reaction & 1) != 0 && kinds[kind] == Kind.PLAYER) {
                    throw new IOException("Invalid companion contact reaction");
                }
                boolean targetingActor = (reaction & 1) != 0;
                if (!validDirection(contactDirection)) throw new IOException("Invalid companion contact direction");
                String playerName = kinds[kind] == Kind.PLAYER ? in.readUTF() : null;
                if (kinds[kind] == Kind.PLAYER && !validPlayerName(playerName)) {
                    throw new IOException("Invalid companion player contact name");
                }
                var contact = new Contact(kinds[kind], id, instance, cx, cy, cz, playerName, contactDirection, targetingActor, (reaction & 2) != 0);
                if (contact.id() < 0 || contact.z() != z
                        || !(Math.hypot(contact.x() - x, contact.y() - y) <= RADIUS)
                        || !identities.add(contact.identity())) throw new IOException("Invalid companion contact");
                contacts.add(contact);
            }
            return new Snapshot(x, y, z, health, endurance, (flags & 1) != 0, (flags & 2) != 0,
                    (flags & 4) != 0, gaits[gait], (flags & 16) != 0, wounded, bleeding, direction, contacts, (flags & 8) != 0, in.readInt());
        }

        private static boolean validDirection(float value) { return Float.isFinite(value) && Math.abs(value) <= 2 * Math.PI; }
        private static boolean ratio(float value) { return value >= 0 && value <= 1; }
    }

    /** Four modeled needs carried as one companion observation snapshot. */
    public record Needs(float hunger, float thirst, float fatigue, float stress) {
        private boolean valid() {
            return hunger >= 0 && hunger <= 100
                    && thirst >= 0 && thirst <= 100
                    && fatigue >= 0 && fatigue <= 100
                    && stress >= 0 && stress <= 100;
        }
    }

    /** A bounded hint for one owned weapon, without cloning it into the headless inventory. */
    public record EquipCandidate(int actorInstance, int weaponId) { }

    public record MeleeEquipment(int actorInstance, int weaponId) { }

    public record FirearmEquipment(int actorInstance, byte[] weapon, byte[] magazine) {
        public FirearmEquipment {
            weapon = Objects.requireNonNull(weapon, "weapon").clone();
            magazine = magazine == null ? null : magazine.clone();
        }

        public byte[] weapon() { return weapon.clone(); }

        public byte[] magazine() { return magazine == null ? null : magazine.clone(); }
    }

    public record Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare,
                           MeleeEquipment meleeEquipment, FirearmEquipment firearmEquipment,
                           EquipCandidate equipCandidate, NearbyWorldWire.View nearbyWorld, StairWire.View stairs) {
        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare,
                        MeleeEquipment meleeEquipment, FirearmEquipment firearmEquipment,
                        EquipCandidate equipCandidate, NearbyWorldWire.View nearbyWorld) {
            this(zombies, snapshot, needs, selfCare, meleeEquipment, firearmEquipment, equipCandidate, nearbyWorld, null);
        }
        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare,
                        MeleeEquipment meleeEquipment, FirearmEquipment firearmEquipment, EquipCandidate equipCandidate) {
            this(zombies, snapshot, needs, selfCare, meleeEquipment, firearmEquipment, equipCandidate, null);
        }

        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare,
                        MeleeEquipment meleeEquipment, FirearmEquipment firearmEquipment) {
            this(zombies, snapshot, needs, selfCare, meleeEquipment, firearmEquipment, null);
        }

        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare,
                        MeleeEquipment meleeEquipment) {
            this(zombies, snapshot, needs, selfCare, meleeEquipment, null);
        }

        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs, SelfCareWire.View selfCare) {
            this(zombies, snapshot, needs, selfCare, null, null);
        }
        /** Creates an observation without a needs sample. */
        public Exchange(ZombieWire.Result zombies, Snapshot snapshot) {
            this(zombies, snapshot, null, null, null, null);
        }

        public Exchange(ZombieWire.Result zombies, Snapshot snapshot, Needs needs) {
            this(zombies, snapshot, needs, null, null, null);
        }

        public void write(DataOutputStream out) throws IOException {
            validateMelee(snapshot, meleeEquipment);
            validateFirearm(snapshot, firearmEquipment);
            validateEquipCandidate(snapshot, equipCandidate);
            validateNearbyWorld(snapshot, nearbyWorld);
            validateStairs(snapshot, stairs);
            if (selfCare != null && (snapshot == null || !snapshot.alive())) {
                throw new IOException("Self-care requires a live companion observation snapshot");
            }
            if (needs != null && snapshot == null) {
                throw new IOException("Needs require a companion observation snapshot");
            }
            if (needs != null && !needs.valid()) {
                throw new IOException("Invalid companion needs");
            }
            out.writeByte(VERSION);
            out.writeByte(snapshot == null ? 0 : 1);
            if (snapshot != null) snapshot.write(out);
            out.writeByte(needs == null ? 0 : 1);
            if (needs != null) {
                out.writeFloat(needs.hunger());
                out.writeFloat(needs.thirst());
                out.writeFloat(needs.fatigue());
                out.writeFloat(needs.stress());
            }
            out.writeByte(selfCare == null ? 0 : 1);
            if (selfCare != null) selfCare.write(out);
            out.writeByte(meleeEquipment == null ? 0 : 1);
            if (meleeEquipment != null) {
                out.writeInt(meleeEquipment.actorInstance());
                out.writeInt(meleeEquipment.weaponId());
            }
            out.writeByte(firearmEquipment == null ? 0 : 1);
            if (firearmEquipment != null) {
                out.writeInt(firearmEquipment.actorInstance());
                out.writeShort(firearmEquipment.weapon.length);
                out.write(firearmEquipment.weapon);
                if (firearmEquipment.magazine == null) {
                    out.writeShort(0);
                } else {
                    out.writeShort(firearmEquipment.magazine.length);
                    out.write(firearmEquipment.magazine);
                }
            }
            out.writeByte(equipCandidate == null ? 0 : 1);
            if (equipCandidate != null) {
                out.writeInt(equipCandidate.actorInstance());
                out.writeInt(equipCandidate.weaponId());
            }
            out.writeByte(nearbyWorld == null ? 0 : 1);
            if (nearbyWorld != null) nearbyWorld.write(out);
            out.writeBoolean(stairs != null);
            if (stairs != null) stairs.write(out);
            zombies.write(out);
        }

        public static Exchange read(DataInputStream in) throws IOException {
            int version = in.readUnsignedByte();
            if (version != VERSION) throw new IOException("Unsupported companion observation version");
            int present = in.readUnsignedByte();
            if (present > 1) throw new IOException("Invalid companion observation status");
            var snapshot = present == 1 ? Snapshot.read(in) : null;
            int needsPresent = in.readUnsignedByte();
            if (needsPresent > 1) throw new IOException("Invalid companion needs status");
            if (needsPresent == 1 && snapshot == null) {
                throw new IOException("Needs require a companion observation snapshot");
            }
            Needs needs = null;
            if (needsPresent == 1) {
                needs = new Needs(in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat());
                if (!needs.valid()) throw new IOException("Invalid companion needs");
            }
            int selfCarePresent = in.readUnsignedByte();
            if (selfCarePresent > 1) throw new IOException("Invalid companion self-care status");
            if (selfCarePresent == 1 && (snapshot == null || !snapshot.alive())) {
                throw new IOException("Self-care requires a live companion observation snapshot");
            }
            SelfCareWire.View selfCare = selfCarePresent == 1 ? SelfCareWire.View.readEmbedded(in) : null;
            int meleePresent = in.readUnsignedByte();
            if (meleePresent > 1) throw new IOException("Invalid companion melee equipment status");
            var melee = meleePresent == 1 ? new MeleeEquipment(in.readInt(), in.readInt()) : null;
            validateMelee(snapshot, melee);
            int firearmPresent = in.readUnsignedByte();
            if (firearmPresent > 1) {
                throw new IOException("Invalid companion firearm equipment status");
            }
            FirearmEquipment firearm = null;
            if (firearmPresent == 1) {
                int actorInstance = in.readInt();
                int weaponLength = in.readUnsignedShort();
                if (weaponLength == 0 || weaponLength > MAX_EQUIPMENT_ITEM_BYTES) {
                    throw new IOException("Invalid companion firearm item length");
                }
                byte[] weapon = new byte[weaponLength];
                in.readFully(weapon);
                int magazineLength = in.readUnsignedShort();
                if (magazineLength > MAX_EQUIPMENT_ITEM_BYTES) {
                    throw new IOException("Invalid companion firearm magazine length");
                }
                byte[] magazine = null;
                if (magazineLength > 0) {
                    magazine = new byte[magazineLength];
                    in.readFully(magazine);
                }
                firearm = new FirearmEquipment(actorInstance, weapon, magazine);
            }
            validateFirearm(snapshot, firearm);
            int equipPresent = in.readUnsignedByte();
            if (equipPresent > 1) throw new IOException("Invalid companion equip candidate status");
            var equip = equipPresent == 1 ? new EquipCandidate(in.readInt(), in.readInt()) : null;
            validateEquipCandidate(snapshot, equip);
            int worldPresent = in.readUnsignedByte();
            if (worldPresent > 1) throw new IOException("Invalid nearby world status");
            var nearbyWorld = worldPresent == 1 ? NearbyWorldWire.View.read(in) : null;
            validateNearbyWorld(snapshot, nearbyWorld);
            int stairPresent = in.readUnsignedByte();
            if (stairPresent > 1) throw new IOException("Invalid stair observation status");
            var stairs = stairPresent == 1 ? StairWire.View.read(in) : null;
            validateStairs(snapshot, stairs);
            ZombieWire.Result zombies = ZombieWire.Result.read(in);
            return new Exchange(zombies, snapshot, needs, selfCare, melee, firearm, equip, nearbyWorld, stairs);
        }

        private static void validateStairs(Snapshot snapshot, StairWire.View stairs) throws IOException {
            if (stairs == null) return;
            var source = stairs.source();
            var destination = stairs.destination();
            if (snapshot == null || !snapshot.alive()
                    || snapshot.x() < Math.min(source.x(), destination.x())
                    || snapshot.x() >= Math.max(source.x(), destination.x()) + 1.0
                    || snapshot.y() < Math.min(source.y(), destination.y())
                    || snapshot.y() >= Math.max(source.y(), destination.y()) + 1.0
                    || snapshot.z() < Math.min(source.z(), destination.z())
                    || snapshot.z() > Math.max(source.z(), destination.z())) {
                throw new IOException("Stair preview does not match the observed body");
            }
        }

        private static void validateNearbyWorld(Snapshot snapshot, NearbyWorldWire.View world) throws IOException {
            if (world == null) return;
            if (snapshot == null || !snapshot.alive()) throw new IOException("Nearby world requires a live body");
            int x = (int) Math.floor(snapshot.x()), y = (int) Math.floor(snapshot.y());
            for (var room : world.rooms()) {
                if (room.z() != snapshot.z() || room.minX() > (long) x + RADIUS || room.maxX() <= (long) x - RADIUS
                        || room.minY() > (long) y + RADIUS || room.maxY() <= (long) y - RADIUS) {
                    throw new IOException("Room outside nearby world");
                }
            }
            for (var container : world.containers()) {
                long dx = (long) container.x() - x, dy = (long) container.y() - y;
                if (container.z() != snapshot.z() || Math.abs(dx) > RADIUS || Math.abs(dy) > RADIUS
                        || dx * dx + dy * dy > RADIUS * RADIUS) throw new IOException("Container outside nearby world");
            }
            for (WorldKnowledgeWire.Square square : world.knowledge().squares()) {
                if (square.z() != snapshot.z() || !within(x, y, square.x(), square.y(), RADIUS)) {
                    throw new IOException("Square outside nearby world");
                }
            }
            for (WorldKnowledgeWire.Building building : world.knowledge().buildings()) {
                for (WorldKnowledgeWire.Goal goal : building.goals()) {
                    long distance = Math.abs((long) goal.x() - x) + Math.abs((long) goal.y() - y);
                    if (Math.abs((long) goal.z() - snapshot.z()) > 8 || distance > 20) {
                        throw new IOException("Building goal outside navigation range");
                    }
                }
            }
            for (WorldKnowledgeWire.Clue clue : world.knowledge().clues()) {
                boolean inRange = clue.kind() == WorldKnowledgeWire.Kind.SOUND
                        ? WorldKnowledgeWire.soundInRange(snapshot.x(), snapshot.y(), clue.x(), clue.y(), clue.radius())
                        : within(x, y, clue.x(), clue.y(), RADIUS);
                if (clue.z() != snapshot.z() || !inRange) {
                    throw new IOException("Clue outside observation range");
                }
            }
        }

        private static void validateEquipCandidate(Snapshot snapshot, EquipCandidate equip) throws IOException {
            if (equip != null && (snapshot == null || !snapshot.alive() || equip.weaponId() <= 0)) {
                throw new IOException("Invalid companion equip candidate");
            }
        }

        private static void validateMelee(Snapshot snapshot, MeleeEquipment melee) throws IOException {
            if (melee != null && (snapshot == null || !snapshot.alive() || melee.weaponId() == 0)) {
                throw new IOException("Invalid companion melee equipment");
            }
        }

        private static void validateFirearm(Snapshot snapshot, FirearmEquipment firearm) throws IOException {
            if (firearm != null && (snapshot == null || !snapshot.alive()
                    || firearm.weapon.length == 0 || firearm.weapon.length > MAX_EQUIPMENT_ITEM_BYTES
                    || firearm.magazine != null
                            && (firearm.magazine.length == 0 || firearm.magazine.length > MAX_EQUIPMENT_ITEM_BYTES))) {
                throw new IOException("Invalid companion firearm equipment");
            }
        }

    }

        private static boolean within(int x, int y, int targetX, int targetY, int radius) {
            long dx = (long) targetX - x, dy = (long) targetY - y;
            return Math.abs(dx) <= radius && Math.abs(dy) <= radius && dx * dx + dy * dy <= radius * radius;
        }
}
