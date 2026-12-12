package cloud.apocalipse.pz.agent.integration.probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Locale;
import net.bytebuddy.asm.Advice;
import zombie.GameTime;
import zombie.SandboxOptions;
import zombie.core.properties.IsoPropertyType;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Food;
import zombie.iso.IsoChunk;
import zombie.iso.IsoChunkLevel;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.objects.IsoGenerator;
import zombie.iso.sprite.IsoSpriteManager;
import zombie.network.ServerMap;

/** Isolated experiment. Only chunk activation may defer eligibility. A coverage read drains the affected level. */
public final class GeneratorCoverageProbe {
    public static final String PROPERTY = "pz.it.generatorCoverage";
    public enum Mode { VANILLA, LAZY }
    private static final Mode MODE = mode(System.getProperty(PROPERTY));
    private static final int FRIDGE_X = 166 * 64;
    private static final int Y = 155 * 64 + 4;
    private static final String FRIDGE_SPRITE = "appliances_refrigeration_01_0";
    private static final IdentityHashMap<IsoChunkLevel, Pending> pending = new IdentityHashMap<>();
    private static final StringBuilder rows = new StringBuilder(
        "mode,cycle,eager,deferred,fridgeDeferred,lookupNs,levelsBuilt,objectsScanned,eligibleFound,buildNs,"
            + "activationNs,repeatNs,demand,repeatDemand,fuelUsed,unpoweredAge,poweredAge,loadsListed\n");
    private static long eager, deferred, fridgeDeferred, lookupNs, levelsBuilt, objectsScanned, eligibleFound, buildNs;
    private record Pending(IsoChunk chunk, int z) {}

    private GeneratorCoverageProbe() {}

    public static Mode mode(String value) {
        return value == null ? null : Mode.valueOf(value.toUpperCase(Locale.ROOT));
    }

    public static long beginEligibility() {
        return IntegrationWorkProbe.inBaseRegistration() ? System.nanoTime() : 0;
    }

    public static boolean deferEligibility(Object candidate) {
        var object = (IsoObject) candidate;
        if (MODE == Mode.LAZY && safeToDefer(object)) {
            var square = object.getSquare();
            var chunk = square == null ? null : square.getChunk();
            if (chunk != null) {
                int z = square.getZ();
                var level = chunk.getLevelData(z);
                if (level != null) {
                    if (!pending.containsKey(level)) pending.put(level, new Pending(chunk, z));
                    deferred++;
                    if (isFixtureFridge(object)) fridgeDeferred++;
                    return true;
                }
            }
        }
        eager++;
        return false;
    }

    public static void finishEligibility(long start) {
        if (start != 0) lookupNs += System.nanoTime() - start;
    }

    private static boolean safeToDefer(IsoObject object) {
        return object.getClass() == IsoObject.class && !object.hasModData()
            && (object.getSprite() == null || !object.getSprite().getProperties().has(IsoPropertyType.FUEL_AMOUNT));
    }

    public static void materialize(Object level) {
        if (!StreamingProbe.onStreamingOwner()) return;
        Pending work = pending.remove(level);
        if (work == null) return;
        long start = System.nanoTime();
        try {
            levelsBuilt++;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    var square = work.chunk().getGridSquare(x, y, work.z());
                    if (square == null) continue;
                    var objects = square.getObjects();
                    for (int i = 0; i < objects.size(); i++) {
                        var object = objects.get(i);
                        objectsScanned++;
                        if (safeToDefer(object) && object.couldBePoweredByGenerator()) {
                            work.chunk().addObjectPoweredByGenerator(object);
                            eligibleFound++;
                        }
                    }
                }
            }
        } finally {
            buildNs += System.nanoTime() - start;
        }
    }

    public static void unload(Object chunk) {
        if (StreamingProbe.onStreamingOwner() && !pending.isEmpty()) {
            var unloading = (IsoChunk) chunk;
            for (int z = unloading.getMinLevel(); z <= unloading.getMaxLevel(); z++) {
                pending.remove(unloading.getLevelData(z));
            }
        }
    }

    private static boolean isFixtureFridge(IsoObject object) {
        var square = object.getSquare();
        return square.getX() == FRIDGE_X && square.getY() == Y && square.getZ() == 0
            && object.getContainer() != null && "fridge".equals(object.getContainer().getType());
    }

    static void exercise(ServerMap map, int cycle) throws ReflectiveOperationException {
        if (MODE == null) return;
        var fridgeSquare = map.getGridSquare(FRIDGE_X, Y, 0);
        var generatorSquare = map.getGridSquare(FRIDGE_X - 1, Y, 0);
        require(fridgeSquare != null && generatorSquare != null, "fixture squares loaded");
        require(fridgeSquare.getChunk() != generatorSquare.getChunk(), "fixture crosses a chunk and server cell seam");
        IsoObject fridge = null;
        for (var object : fridgeSquare.getObjects()) {
            if (isFixtureFridge(object)) fridge = object;
        }
        if (cycle == 0) {
            require(fridge == null, "fixture location starts without a fridge");
            var sprite = IsoSpriteManager.instance.getSprite(FRIDGE_SPRITE);
            require(sprite != null, "fixture fridge sprite exists");
            fridge = new IsoObject(fridgeSquare.getCell(), fridgeSquare, sprite);
            fridge.setContainer(new ItemContainer("fridge", fridgeSquare, fridge));
            fridgeSquare.AddTileObject(fridge);
            fridge.getContainer().AddItem(InventoryItemFactory.CreateItem("Base.Apple"));
        }
        require(fridge != null && safeToDefer(fridge), "plain fridge persisted with no fuel state");
        var food = (Food) fridge.getContainer().getItems().getFirst();
        var options = SandboxOptions.instance;
        var electricity = options.elecShutModifier;
        int savedElectricity = electricity.getValue();
        boolean savedExterior = options.allowExteriorGenerator.getValue();
        electricity.setValue(-1);
        options.allowExteriorGenerator.setValue(true);
        IsoGenerator generator = null;
        try {
            require(!fridgeSquare.hasGridPower() && !fridgeSquare.haveElectricity() && !ItemContainer.isObjectPowered(fridge, true),
                "appliance starts without grid or generator power");
            require(cycle == 0 || levelsBuilt == 0, "no generator index work during generator-free warm activation");
            float unpoweredAge = ageOneHour(food);
            generator = new IsoGenerator(InventoryItemFactory.CreateItem("Base.Generator"), generatorSquare.getCell(),
                generatorSquare);
            generator.setConnected(true);
            generator.setCondition(100);
            generator.setFuel(8.0f);
            require(!generator.isActivated(), "new generator is off");
            long activationStart = System.nanoTime();
            generator.setActivated(true);
            long activationNs = System.nanoTime() - activationStart;
            require(fridgeSquare.haveElectricity(), "generator powers the cross-cell square");
            require(ItemContainer.isObjectPowered(fridge, true), "generator powers the fridge");
            float demand = generator.getTotalPowerUsing();
            var loads = generator.getItemsPowered();
            require(demand > 0.02f * options.generatorFuelConsumption.getValue() && !loads.isEmpty(),
                "generator records appliance load");
            float poweredAge = ageOneHour(food);
            require(poweredAge > 0 && poweredAge < unpoweredAge, "refrigeration slows food aging (" + unpoweredAge + " unpowered, " + poweredAge + " powered)");

            long firstBuilds = levelsBuilt;
            long repeatStart = System.nanoTime();
            generator.setSurroundingElectricity();
            long repeatNs = System.nanoTime() - repeatStart;
            float repeatDemand = generator.getTotalPowerUsing();
            require(repeatDemand == demand && levelsBuilt == firstBuilds && loads.equals(generator.getItemsPowered()),
                "repeat coverage reuses the same index and demand");

            var indexedObjects = new ArrayList<IsoObject>();
            fridgeSquare.getChunk().getLevelData(0).appendObjectsPoweredByGenerator(indexedObjects);
            require(indexedObjects.contains(fridge) && levelsBuilt == firstBuilds,
                "coverage already published the exact fixture fridge to the native index");

            var lastHour = IsoGenerator.class.getDeclaredField("lastHour");
            lastHour.setAccessible(true);
            lastHour.setInt(generator, (int) GameTime.getInstance().getWorldAgeHours() - 1);
            float fuelBefore = generator.getFuel();
            generator.update();
            float fuelUsed = fuelBefore - generator.getFuel();
            require(Math.abs(fuelUsed - demand) < 0.00001,
                "fuel catch-up includes the appliance demand");
            generator.setActivated(false);
            require(!fridgeSquare.haveElectricity() && !ItemContainer.isObjectPowered(fridge, true), "power clears when stopped");
            rows.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.8f,%.8f,%.8f,%.8f,%.8f,%d%n",
                MODE, cycle, eager, deferred, fridgeDeferred, lookupNs, levelsBuilt, objectsScanned, eligibleFound, buildNs,
                activationNs, repeatNs, demand, repeatDemand, fuelUsed, unpoweredAge, poweredAge, loads.size()));
        } finally {
            if (generator != null) {
                generator.setActivated(false);
                generatorSquare.RemoveTileObject(generator);
            }
            electricity.setValue(savedElectricity);
            options.allowExteriorGenerator.setValue(savedExterior);
        }
        eager = deferred = fridgeDeferred = lookupNs = levelsBuilt = objectsScanned = eligibleFound = buildNs = 0;
    }

    private static float ageOneHour(Food food) {
        food.setAge(0);
        food.setLastAged((float) GameTime.getInstance().getWorldAgeHours() - 1);
        food.updateAge(false);
        return food.getAge();
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new IllegalStateException("Generator coverage fixture: " + detail);
    }

    static void verifyUnloaded() {
        if (MODE != null) {
            require(pending.isEmpty(), "unload clears all pending chunk levels");
        }
    }

    static void write(Path directory) throws IOException {
        if (MODE != null) Files.writeString(directory.resolve("generator-coverage.csv"), rows);
    }

    public static final class Eligibility {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object object, @Advice.Local("generatorStart") long start) {
            start = beginEligibility();
            return start != 0 && deferEligibility(object);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Local("generatorStart") long start) {
            finishEligibility(start);
        }
    }

    public static final class CoverageRead {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object level) { materialize(level); }
    }

    public static final class Unload {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object chunk) { unload(chunk); }
    }
}
