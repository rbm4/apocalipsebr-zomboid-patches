package cloud.apocalipse.pz.agent.features.npcbridge;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CompanionNeedsLuaTest {
    private static final String RUNTIME_CLASS = "cloud.apocalipse.pz.agent.features.npcbridge.CompanionNeedsLua";

    @Test
    void packagedFishingPolicyUsesTheAuthoredSpeciesTable() throws Exception {
        try (var loader = RuntimeFixture.isolatedClassLoader()) {
            var policy = loader.loadClass("cloud.apocalipse.pz.agent.features.npcbridge.CompanionFishingLua");
            var constructor = policy.getDeclaredConstructor();
            constructor.setAccessible(true);
            var species = policy.getDeclaredMethod("species", double.class);
            species.setAccessible(true);
            var fishing = constructor.newInstance();
            Assertions.assertEquals("Base.LargemouthBass", species.invoke(fishing, 0.0));
            Assertions.assertEquals("Base.StripedBass", species.invoke(fishing, 0.99));
        }
    }

    @Test
    void drawsDistinctRosterNamesWithTheOriginalGameLuaInterpreter() throws Exception {
        try (var loader = RuntimeFixture.isolatedClassLoader()) {
            var names = loader.loadClass("cloud.apocalipse.pz.agent.features.npcbridge.CompanionNames");
            var draw = names.getDeclaredMethod("draw", java.util.function.Predicate.class);
            draw.setAccessible(true);
            var used = new java.util.HashSet<String>();
            java.util.function.Predicate<String> inUse = used::contains;
            for (int slot = 0; slot < 4; slot++) {
                var identity = draw.invoke(null, inUse);
                var name = identity.getClass().getDeclaredMethod("name");
                name.setAccessible(true);
                String value = (String) name.invoke(identity);
                Assertions.assertTrue(value.matches("[A-Za-z0-9_.-]{1,68}"));
                Assertions.assertTrue(used.add(value));
            }
        }
    }

    @Test
    @DisplayName("Advances shared needs and reanchors world time")
    void testAdvancesAndReanchorsNeeds() throws Exception {
        try (RuntimeFixture runtime = RuntimeFixture.open()) {
            Object initial = runtime.advance(null, 20);
            runtime.assertState(initial, 20, 10, 10, 10, 0);
            Object advanced = runtime.advance(initial, 22);
            runtime.assertState(advanced, 22, 18, 23, 19, 0);
            Object rollback = runtime.advance(advanced, 21);
            runtime.assertState(rollback, 21, 18, 23, 19, 0);
            Assertions.assertEquals(rollback, runtime.advance(rollback, 21));
        }
    }

    @Test
    @DisplayName("Relieves food, drink, and rest from detached checkpoints")
    void testRelievesNeedsAndForcesFreshEmission() throws Exception {
        try (RuntimeFixture runtime = RuntimeFixture.open()) {
            Object initial = runtime.advance(null, 20);
            Object settled = runtime.advance(initial, 30);
            Object food = runtime.relieve(settled, "food");
            Object drink = runtime.relieve(settled, "drink");
            Object rest = runtime.relieve(settled, "rest");
            runtime.assertState(settled, 30, 50, 75, 55, 0);
            runtime.assertState(food, 30, 15, 75, 55, 0);
            runtime.assertState(drink, 30, 50, 30, 55, 0);
            runtime.assertState(rest, 30, 50, 75, 25, 0);

            long now = 100;
            runtime.restoreTracker(settled);
            runtime.updateTracker(30, now, true);
            runtime.assertTrackerState(now, 30, 50, 75, 55, 0);
            Assertions.assertNull(runtime.pollTracker(now + 1));
            runtime.applyReliefTracker(food);
            runtime.assertTrackerState(now + 1, 30, 15, 75, 55, 0);
        }
    }

    @Test
    @DisplayName("Rejects nonfinite world time")
    void testRejectsNonfiniteWorldHours() throws Exception {
        try (RuntimeFixture runtime = RuntimeFixture.open()) {
            runtime.assertRejects(Double.NaN);
            runtime.assertRejects(Double.POSITIVE_INFINITY);
        }
    }

    @Test
    @DisplayName("Settles and emits needs independently and rebases after inactivity")
    void testTrackerCadenceAndInactiveRebase() throws Exception {
        try (RuntimeFixture runtime = RuntimeFixture.open()) {
            long refresh = TimeUnit.SECONDS.toNanos(1);
            long now = 100;
            runtime.updateTracker(20, now, true);
            runtime.assertTrackerState(now, 20, 10, 10, 10, 0);
            runtime.updateTracker(22, now + refresh / 2, true);
            Assertions.assertEquals(20, runtime.trackerHours());
            Assertions.assertNull(runtime.pollTracker(now + refresh / 2));
            runtime.updateTracker(22, now + refresh, true);
            runtime.assertTrackerState(now + refresh, 22, 18, 23, 19, 0);
            runtime.updateTracker(23, now + refresh + refresh / 2, true);
            runtime.settleTrackerNow(23, now + refresh + refresh / 2);
            runtime.assertState(runtime.trackerSnapshot(), 23, 22, 29.5f, 23.5f, 0);
            Assertions.assertNull(runtime.pollTracker(now + refresh + refresh / 2));
            runtime.updateTracker(30, now + refresh * 2, false);
            Assertions.assertNull(runtime.pollTracker(now + refresh * 2));
            runtime.updateTracker(50, now + refresh * 3, true);
            runtime.assertTrackerState(now + refresh * 3, 50, 22, 29.5f, 23.5f, 0);
        }
    }

    @Test
    @DisplayName("Rebases a restored tracker checkpoint on its first active update")
    void testTrackerRestoredStateIgnoresOfflineHours() throws Exception {
        try (RuntimeFixture runtime = RuntimeFixture.open()) {
            Object restored = runtime.advance(null, 20);
            runtime.restoreTracker(restored);
            runtime.updateTracker(200, 500, true);
            runtime.assertTrackerState(500, 200, 10, 10, 10, 0);
        }
    }

    private static final class RuntimeFixture implements AutoCloseable {
        private final URLClassLoader loader;
        private final Object runtime;
        private final Method advance;
        private final Method relieve;
        private final Object tracker;
        private final Method trackerUpdate;
        private final Method trackerPoll;
        private final Method trackerSnapshot;
        private final Method trackerRestore;
        private final Method trackerSettleNow;
        private final Method trackerApplyRelief;

        private RuntimeFixture(URLClassLoader loader, Object runtime, Method advance, Method relieve, Object tracker,
                               Method trackerUpdate, Method trackerPoll, Method trackerSnapshot, Method trackerRestore,
                               Method trackerSettleNow, Method trackerApplyRelief) {
            this.loader = loader;
            this.runtime = runtime;
            this.advance = advance;
            this.relieve = relieve;
            this.tracker = tracker;
            this.trackerUpdate = trackerUpdate;
            this.trackerPoll = trackerPoll;
            this.trackerSnapshot = trackerSnapshot;
            this.trackerRestore = trackerRestore;
            this.trackerSettleNow = trackerSettleNow;
            this.trackerApplyRelief = trackerApplyRelief;
        }

        private static RuntimeFixture open() throws Exception {
            URLClassLoader loader = isolatedClassLoader();
            boolean initialized = false;
            try {
                Class<?> runtimeClass = Class.forName(RUNTIME_CLASS, true, loader);
                Constructor<?> constructor = runtimeClass.getDeclaredConstructor();
                constructor.setAccessible(true);
                Object runtime = constructor.newInstance();
                Class<?> stateClass = Class.forName(RUNTIME_CLASS + "$State", true, loader);
                Method advance = runtimeClass.getDeclaredMethod("advance", stateClass, double.class);
                Method relieve = runtimeClass.getDeclaredMethod("relieve", stateClass, String.class);
                advance.setAccessible(true);
                relieve.setAccessible(true);
                Class<?> trackerClass = Class.forName(
                        "cloud.apocalipse.pz.agent.features.npcbridge.CompanionNeedsState", true, loader);
                Constructor<?> trackerConstructor = trackerClass.getDeclaredConstructor();
                trackerConstructor.setAccessible(true);
                Object tracker = trackerConstructor.newInstance();
                Method trackerUpdate = trackerClass.getDeclaredMethod(
                        "update", runtimeClass, double.class, long.class, boolean.class);
                Method trackerPoll = trackerClass.getDeclaredMethod("poll", long.class);
                Method trackerSnapshot = trackerClass.getDeclaredMethod("snapshotState");
                Method trackerRestore = trackerClass.getDeclaredMethod("restore", stateClass);
                Method trackerSettleNow = trackerClass.getDeclaredMethod(
                        "settleNow", runtimeClass, double.class, long.class);
                Method trackerApplyRelief = trackerClass.getDeclaredMethod("applyRelief", stateClass);
                trackerUpdate.setAccessible(true);
                trackerPoll.setAccessible(true);
                trackerSnapshot.setAccessible(true);
                trackerRestore.setAccessible(true);
                trackerSettleNow.setAccessible(true);
                trackerApplyRelief.setAccessible(true);
                RuntimeFixture fixture = new RuntimeFixture(loader, runtime, advance, relieve, tracker,
                        trackerUpdate, trackerPoll, trackerSnapshot, trackerRestore, trackerSettleNow,
                        trackerApplyRelief);
                initialized = true;
                return fixture;
            } finally {
                if (!initialized) {
                    loader.close();
                }
            }
        }

        private static URLClassLoader isolatedClassLoader() throws Exception {
            String gameJar = System.getProperty("pz.game.jar");
            if (gameJar == null || gameJar.isBlank()) {
                throw new IOException("The original game JAR test property is required");
            }
            Path testClasses = Path.of(CompanionNeedsLuaTest.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
            Path gameJarPath = Path.of(gameJar).toAbsolutePath().normalize();
            List<URL> urls = new ArrayList<>();
            urls.add(gameJarPath.toUri().toURL());
            String classPath = System.getProperty("surefire.test.class.path");
            if (classPath == null || classPath.isBlank()) {
                throw new IOException("Surefire test classpath is required");
            }
            for (String entry : classPath.split(Pattern.quote(java.io.File.pathSeparator))) {
                if (entry.isBlank()) {
                    continue;
                }
                Path path = Path.of(entry).toAbsolutePath().normalize();
                if (!path.equals(testClasses) && !path.equals(gameJarPath)) {
                    urls.add(path.toUri().toURL());
                }
            }
            return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
        }

        private Object advance(Object previous, double worldHours) throws InvocationTargetException, IllegalAccessException {
            return advance.invoke(runtime, previous, worldHours);
        }

        private Object relieve(Object previous, String kind) throws InvocationTargetException, IllegalAccessException {
            return relieve.invoke(runtime, previous, kind);
        }

        private void updateTracker(double hours, long now, boolean active)
                throws InvocationTargetException, IllegalAccessException {
            trackerUpdate.invoke(tracker, runtime, hours, now, active);
        }

        private Object pollTracker(long now) throws InvocationTargetException, IllegalAccessException {
            return trackerPoll.invoke(tracker, now);
        }

        private double trackerHours() throws ReflectiveOperationException {
            return number(trackerSnapshot.invoke(tracker), "atHours");
        }

        private void restoreTracker(Object state) throws InvocationTargetException, IllegalAccessException {
            trackerRestore.invoke(tracker, state);
        }

        private void settleTrackerNow(double hours, long now)
                throws InvocationTargetException, IllegalAccessException {
            trackerSettleNow.invoke(tracker, runtime, hours, now);
        }

        private void applyReliefTracker(Object relieved) throws InvocationTargetException, IllegalAccessException {
            trackerApplyRelief.invoke(tracker, relieved);
        }

        private Object trackerSnapshot() throws InvocationTargetException, IllegalAccessException {
            return trackerSnapshot.invoke(tracker);
        }

        private void assertTrackerState(long now, double atHours, float hunger, float thirst, float fatigue, float stress)
                throws ReflectiveOperationException {
            Object needs = pollTracker(now);
            Assertions.assertNotNull(needs);
            assertNeeds(needs, hunger, thirst, fatigue, stress);
            Assertions.assertEquals(atHours, trackerHours(), 0.0);
        }

        private void assertState(Object state, double atHours, float hunger, float thirst, float fatigue, float stress)
                throws ReflectiveOperationException {
            Assertions.assertEquals(atHours, number(state, "atHours"), 0.0);
            assertNeeds(accessor(state, "needs"), hunger, thirst, fatigue, stress);
        }

        private static void assertNeeds(Object needs, float hunger, float thirst, float fatigue, float stress)
                throws ReflectiveOperationException {
            Assertions.assertEquals(hunger, number(needs, "hunger"), 0.0f);
            Assertions.assertEquals(thirst, number(needs, "thirst"), 0.0f);
            Assertions.assertEquals(fatigue, number(needs, "fatigue"), 0.0f);
            Assertions.assertEquals(stress, number(needs, "stress"), 0.0f);
        }

        private void assertRejects(double worldHours) {
            InvocationTargetException failure = Assertions.assertThrows(InvocationTargetException.class,
                    () -> advance.invoke(runtime, null, worldHours));
            Assertions.assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        }

        private static double number(Object target, String accessor) throws ReflectiveOperationException {
            return ((Number) accessor(target, accessor)).doubleValue();
        }

        private static Object accessor(Object target, String name) throws ReflectiveOperationException {
            Method method = target.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        }

        @Override
        public void close() throws IOException {
            loader.close();
        }
    }
}
