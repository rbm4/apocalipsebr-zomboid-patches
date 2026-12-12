package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import zombie.entity.GameEntity;
import zombie.entity.events.EntityEventType;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.ItemContainer;
import zombie.iso.IsoObject;
import zombie.network.ServerMap;

/** Test-only candidates exercised on the dedicated-server owner thread. */
public final class ObjectRegistrationComparisonProbe {
    public static final String PROPERTY = "pz.it.objectRegistrationComparison";
    public static final String DETAIL_PROPERTY = "pz.it.objectRegistrationDetail";
    public enum Mode { VANILLA, SKIP_EMPTY_EVENTS, INDEX_ITEMS }
    public static final String EVENT_TYPE = "(Lzombie/entity/events/EntityEventType;)V";
    private static final boolean DETAIL = Boolean.getBoolean(DETAIL_PROPERTY);
    private static final Mode MODE = mode(System.getProperty(PROPERTY));
    private static final int X = 166 * 64 + 4, Y = 155 * 64;
    private static final int CONTAINERS = 8, ITEMS_PER_CONTAINER = 128;
    private static final String TYPE = "registrationFixture";
    private static final StringBuilder rows = new StringBuilder(
        "mode,cycle,emptyEvents,recipientEvents,skippedEvents,eventNs,containsCalls,containsHits,containsNs,"
            + "indexBuilds,indexBuildNs,maxListSize,fixtureItems\n");
    private static boolean activation;
    private static ArrayList<?> indexedList;
    private static int indexedSize;
    private static final HashSet<Object> members = new HashSet<>();
    private static long emptyEvents, recipientEvents, skippedEvents, eventNs, containsCalls, containsHits, containsNs;
    private static long indexBuilds, indexBuildNs, maxListSize;
    private static List<InventoryItem> fixtureItems = List.of();
    private static zombie.iso.IsoCell fixtureCell;

    private ObjectRegistrationComparisonProbe() {}

    public static Mode mode(String value) { return value == null ? null : Mode.valueOf(value); }

    public static boolean observedEvent(Object entity, Object event, boolean added) {
        if (!activation || !StreamingProbe.onStreamingOwner() || !(entity instanceof IsoObject)
                || event != EntityEventType.AddedToWorld) return false;
        require(added, "added-to-world flag must precede event");
        return true;
    }

    public static long startDetailTimer() { return DETAIL ? System.nanoTime() : 0; }

    public static boolean skipEvent(Object entity) {
        if (((GameEntity) entity).hasComponents()) {
            recipientEvents++;
            return false;
        }
        emptyEvents++;
        if (MODE != Mode.SKIP_EMPTY_EVENTS) return false;
        skippedEvents++;
        return true;
    }

    public static void finishEvent(long started) {
        if (started != 0) eventNs += System.nanoTime() - started;
    }

    public static void activationScope(boolean active) {
        if (MODE == null || !StreamingProbe.onStreamingOwner()) return;
        activation = active;
        if (!active && indexedList != null) {
            indexedList = null;
            members.clear();
        }
    }

    public static boolean contains(ArrayList<?> ordered, Object item) {
        if (!activation || !StreamingProbe.onStreamingOwner()) return ordered.contains(item);
        long started = startDetailTimer();
        boolean hit;
        if (MODE == Mode.INDEX_ITEMS) {
            if (indexedList != ordered || indexedSize != ordered.size()) {
                long buildStarted = startDetailTimer();
                members.clear();
                members.addAll(ordered);
                indexedList = ordered;
                indexedSize = ordered.size();
                indexBuilds++;
                if (buildStarted != 0) indexBuildNs += System.nanoTime() - buildStarted;
            }
            // On a miss vanilla appends this item immediately after the contains call.
            hit = !members.add(item);
            if (!hit) indexedSize++;
        } else {
            hit = ordered.contains(item);
        }
        containsCalls++;
        if (hit) containsHits++;
        maxListSize = Math.max(maxListSize, ordered.size());
        if (started != 0) containsNs += System.nanoTime() - started;
        return hit;
    }

    static MethodVisitor membershipVisitor(MethodVisitor visitor) {
        return new MethodVisitor(Opcodes.ASM9, visitor) {
            private int anchors;

            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals("java/util/ArrayList") && name.equals("contains")
                        && descriptor.equals("(Ljava/lang/Object;)Z")) {
                    anchors++;
                    OptimizationVisitor.callStatic(mv, ObjectRegistrationComparisonProbe.class, "contains",
                        "(Ljava/util/ArrayList;Ljava/lang/Object;)Z");
                } else {
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                }
            }

            @Override public void visitEnd() {
                OptimizationVisitor.requireMatches("IsoCell.addToProcessItems active membership", anchors, 1);
                super.visitEnd();
            }
        };
    }

    static void exercise(ServerMap map, int cycle) {
        if (MODE == null) return;
        var expected = new ArrayList<InventoryItem>(CONTAINERS * ITEMS_PER_CONTAINER);
        for (int offset = 0; offset < CONTAINERS; offset++) {
            var square = map.getGridSquare(X, Y + offset, 0);
            require(square != null && square.getFloor() != null, "fixture square is loaded");
            ItemContainer container = null;
            for (var object : square.getObjects()) {
                if (object.getContainer() != null && TYPE.equals(object.getContainer().getType())) {
                    require(container == null, "fixture container unique");
                    container = object.getContainer();
                }
            }
            if (cycle == 0) {
                require(container == null, "fixture tile starts clean");
                var object = new IsoObject(square.getCell(), square, square.getFloor().getSprite());
                container = new ItemContainer(TYPE, square, object);
                object.setContainer(container);
                square.AddTileObject(object);
                for (int item = 0; item < ITEMS_PER_CONTAINER; item++) {
                    container.AddItem(InventoryItemFactory.CreateItem("Base.Steak"));
                }
            }
            require(container != null && container.getItems().size() == ITEMS_PER_CONTAINER, "fixture items survive reload");
            expected.addAll(container.getItems());
            fixtureCell = square.getCell();
        }
        fixtureItems = expected;
        var watched = new IdentityHashMap<InventoryItem, Integer>();
        for (int i = 0; i < expected.size(); i++) watched.put(expected.get(i), i);
        int next = 0;
        for (InventoryItem item : fixtureCell.getProcessItems()) {
            Integer ordinal = watched.get(item);
            if (ordinal != null) require(ordinal == next++, "fixture item processing order and uniqueness");
        }
        require(next == expected.size(), "all saved fixture items are in the processing list");

        rows.append(MODE).append(',').append(cycle).append(',').append(emptyEvents).append(',').append(recipientEvents)
            .append(',').append(skippedEvents).append(',').append(eventNs).append(',').append(containsCalls)
            .append(',').append(containsHits).append(',').append(containsNs).append(',').append(indexBuilds)
            .append(',').append(indexBuildNs).append(',').append(maxListSize).append(',').append(next).append('\n');
        // Exercise the real transformed membership call with an already-listed item and a queued removal.
        var item = expected.getFirst();
        var ordered = fixtureCell.getProcessItems();
        int index = ordered.indexOf(item), size = ordered.size();
        activationScope(true);
        try {
            fixtureCell.addToProcessItems(item);
            require(ordered.size() == size && ordered.get(index) == item, "duplicate add keeps order");
            fixtureCell.addToProcessItemsRemove(item);
            require(fixtureCell.getProcessItemsRemove().contains(item), "native queued removal");
            fixtureCell.addToProcessItems(item);
            require(!fixtureCell.getProcessItemsRemove().contains(item) && ordered.size() == size
                && ordered.get(index) == item, "re-add cancels removal and keeps order");
        } finally {
            activationScope(false);
        }
        emptyEvents = recipientEvents = skippedEvents = eventNs = containsCalls = containsHits = containsNs = 0;
        indexBuilds = indexBuildNs = maxListSize = 0;
    }

    static void verifyUnloaded() {
        if (MODE == null) return;
        require(!activation && indexedList == null && members.isEmpty(), "scope released");
        var live = new HashSet<>(fixtureCell.getProcessItems());
        live.removeAll(fixtureCell.getProcessItemsRemove());
        for (InventoryItem item : fixtureItems) require(!live.contains(item), "unload unregisters saved items");
        fixtureItems = List.of();
        fixtureCell = null;
    }

    static void write(Path directory) throws IOException {
        if (MODE != null) Files.writeString(directory.resolve("object-registration-comparison.csv"), rows);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new IllegalStateException("Object registration fixture: " + detail);
    }

    public static final class Event {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object entity, @Advice.Argument(0) Object event,
                                    @Advice.FieldValue("addedToWorldOrEquipped") boolean added,
                                    @Advice.Local("eventStart") long started) {
            if (!observedEvent(entity, event, added)) return false;
            started = startDetailTimer();
            return skipEvent(entity);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Local("eventStart") long started) { finishEvent(started); }
    }
}
