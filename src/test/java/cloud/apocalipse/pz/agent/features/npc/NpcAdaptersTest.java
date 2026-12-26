package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import java.lang.reflect.InvocationTargetException;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Seat;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureBindings;
import cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.Test;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoDirections;
import zombie.iso.IsoObject;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.sprite.IsoSprite;
import static org.junit.jupiter.api.Assertions.*;

public class NpcAdaptersTest {
    @Test void restoresNpcPositionsUsingTheOriginalGameClasses() throws Exception {
        var log = java.nio.file.Path.of("target/npc-restored-seat-fixture.log");
        var classpath = System.getProperty("pz.game.jar") + java.io.File.pathSeparator + System.getProperty("java.class.path");
        var process = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Xverify:all", "-cp", classpath, NpcAdaptersTest.class.getName(), "restored-seat")
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "Restored seat fixture exceeded its timeout");
            assertEquals(0, process.exitValue(), java.nio.file.Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test void serverAttackClearsVanillaBiteGuardOnSuccessAndFailure() throws Exception {
        var log = java.nio.file.Path.of("target/npc-attack-presentation-fixture.log");
        var classpath = System.getProperty("pz.game.jar") + java.io.File.pathSeparator + System.getProperty("java.class.path");
        var process = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Xverify:all", "-cp", classpath, NpcAdaptersTest.class.getName(), "attack-presentation")
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "Attack presentation fixture timed out");
            assertEquals(0, process.exitValue(), java.nio.file.Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void checkAttackPresentation() throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) field.get(null);
        var actor = (zombie.characters.IsoPlayer) unsafe.allocateInstance(zombie.characters.IsoPlayer.class);
        setField(zombie.characters.IsoGameCharacter.class, actor, "gameVariables",
            new zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource());
        actor.setAttackType(zombie.AttackType.NONE);
        try (var attack = new ServerHumanCombatNetwork.AttackPresentation(actor, true, false)) {
            assertEquals(zombie.AttackType.SHOT, actor.getAttackType());
            actor.setVariable("ZombieHitReaction", "Shot");
        }
        assertEquals("", actor.getAttackType().toString());
        assertEquals("", actor.getVariableString("ZombieHitReaction"));
        assertThrows(IllegalStateException.class, () -> {
            try (var attack = new ServerHumanCombatNetwork.AttackPresentation(actor, false, true)) {
                assertEquals(zombie.AttackType.MELEE_TO_FLOOR, actor.getAttackType());
                assertTrue(actor.isAimAtFloor());
                throw new IllegalStateException("simulated packet failure");
            }
        });
        assertEquals(zombie.AttackType.NONE, actor.getAttackType());
        assertFalse(actor.isAimAtFloor());
    }

    private void checkBiteReactionExpiry() throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) field.get(null);
        var actor = (zombie.characters.IsoPlayer) unsafe.allocateInstance(zombie.characters.IsoPlayer.class);
        var reaction = new ServerHumanBiteReaction();
        long now = 2_000_000_000L;

        actor.setHitReaction("Bite");
        reaction.begin(actor.getHitReaction(), now);
        reaction.expire(actor, false, now + ServerHumanBiteReaction.HOLD_NANOS - 1);
        assertEquals("Bite", actor.getHitReaction());
        reaction.expire(actor, false, now + ServerHumanBiteReaction.HOLD_NANOS);
        assertEquals("", actor.getHitReaction());

        actor.setHitReaction("Bite");
        reaction.begin(actor.getHitReaction(), now);
        actor.setHitReaction("Shot");
        reaction.expire(actor, false, now + ServerHumanBiteReaction.HOLD_NANOS);
        assertEquals("Shot", actor.getHitReaction());

        actor.setHitReaction("EndDeath");
        actor.setDeathDragDown(true);
        reaction.begin(actor.getHitReaction(), now);
        reaction.expire(actor, true, now + ServerHumanBiteReaction.HOLD_NANOS);
        assertEquals("EndDeath", actor.getHitReaction());
    }

    private void checkRestoredSeatClassification() {
        var seatSprite = new IsoSprite();
        seatSprite.getProperties().set(IsoFlagType.solidtrans);
        var otherSprite = new IsoSprite();
        otherSprite.getProperties().set(IsoFlagType.solid);
        var metadata = new ServerHumanFurnitureWorld.Descriptor("W", new Seat(0, 0, 0, Set.of("Front")));
        var world = new ServerHumanFurnitureWorld(new ServerHumanFurnitureWorld.Catalog() {
            @Override public ServerHumanFurnitureWorld.Descriptor describe(IsoSprite sprite) {
                return sprite == seatSprite ? metadata : null;
            }
            @Override public void clear() { }
        });
        var square = new IsoGridSquare(null, null, 5, 6, 1);
        square.getProperties().set(IsoFlagType.solidfloor);
        square.getProperties().set(IsoFlagType.solidtrans);
        var furniture = new IsoObject(null, square, seatSprite);
        square.getObjects().add(furniture);
        assertTrue(world.blockedBySeat(square));

        var unrelatedBlocker = new IsoObject(null, square, otherSprite);
        square.getObjects().add(unrelatedBlocker);
        assertFalse(world.blockedBySeat(square));
        square.getObjects().remove(furniture);
        assertFalse(world.blockedBySeat(square));
        square.getObjects().remove(unrelatedBlocker);
        square.getObjects().add(furniture);
        square.getProperties().set(IsoFlagType.water);
        assertFalse(world.blockedBySeat(square));
    }

    public static class Cell {
        private final Set<Object> objectList=new HashSet<>();
        public Set<Object> objects(){return objectList;}
    }
    public static class Furniture {
        private Object square;
        public void setSquare(Object square){this.square=square;}
        public void reset(){square=null;}
        public void addToWorld(){}
        public void removeFromWorld(){}
        public void removeFromSquare(){square=null;}
    }
    @Test void transformedCellConstructorTracksEveryMutationWithoutChangingSetSemantics()throws Exception {
        var type=NpcModule.actorTransform("zombie.iso.IsoCell",new ByteBuddy().redefine(Cell.class))
            .make().load(getClass().getClassLoader(),ClassLoadingStrategy.Default.CHILD_FIRST).getLoaded();
        var cell=type.getConstructor().newInstance();var objects=(Set<Object>)type.getMethod("objects").invoke(cell);
        assertInstanceOf(NpcMembershipSet.class,objects);
        var tracked=(NpcMembershipSet<Object>)objects;Object a=new Object(),b=new Object(),c=new Object();
        assertTrue(objects.add(a));Object first=tracked.member(a);assertNotNull(first);
        assertFalse(objects.add(a));assertSame(first,tracked.member(a));
        objects.addAll(List.of(b,c));objects.removeIf(o->o==a);assertNull(tracked.member(a));
        objects.add(a);assertNotSame(first,tracked.member(a));
        var iterator=objects.iterator();Object removed=iterator.next();iterator.remove();assertNull(tracked.member(removed));
        assertThrows(IllegalStateException.class,iterator::remove);
        objects.retainAll(Set.of(a));assertNull(tracked.member(b));assertNull(tracked.member(c));
        objects.clear();assertTrue(objects.isEmpty());assertNull(tracked.member(a));
        objects.add(a);assertNotSame(first,tracked.member(a));
    }
    public static class NativeUnload {
        private final int wx;
        private final int wy;
        private final Runnable work;

        public NativeUnload(int wx, int wy, Runnable work) {
            this.wx = wx;
            this.wy = wy;
            this.work = work;
        }

        public void Unload() { work.run(); }
    }

    @Test void furnitureHooksRunInAnIsolatedGameFixture() throws Exception {
        var log = java.nio.file.Path.of("target/npc-furniture-fixture.log");
        var process = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Xverify:all", "-cp", System.getProperty("java.class.path"), NpcFactoryFixtureMain.class.getName(), "furniture")
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "Furniture fixture exceeded its timeout");
            assertEquals(0, process.exitValue(), java.nio.file.Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        var fixture = new NpcAdaptersTest();
        if (args.length > 0 && args[0].equals("attack-presentation")) {
            fixture.checkAttackPresentation();
            fixture.checkBiteReactionExpiry();
            return;
        }
        if (args.length > 0 && args[0].equals("restored-seat")) {
            fixture.checkRestoredSeatClassification();
            fixture.checkDialogueReleasePreservesStoppingFloor();
            fixture.checkCorpseCleanupOccupancy();
            return;
        }
        fixture.transformedFurnitureMutationsInvalidateIssuedBindingsOnly();
        fixture.transformedCellUnloadRejectsStaleTokensBeforeNativeWorkAndRestoresScopeOnFailure();
    }

    private void checkCorpseCleanupOccupancy() throws Exception {
        var singleton = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) singleton.get(null);
        var actor = (zombie.characters.IsoPlayer) unsafe.allocateInstance(zombie.characters.IsoPlayer.class);
        var peer = (zombie.characters.IsoPlayer) unsafe.allocateInstance(zombie.characters.IsoPlayer.class);
        var corpse = (zombie.characters.IsoZombie) unsafe.allocateInstance(zombie.characters.IsoZombie.class);
        var peerGrip = new zombie.core.skinnedmodel.BaseGrappleable(peer);
        var corpseGrip = new zombie.core.skinnedmodel.BaseGrappleable(corpse);
        setField(zombie.characters.IsoGameCharacter.class, peer, "grappleable", peerGrip);
        setField(zombie.characters.IsoGameCharacter.class, peer, "health", 1f);
        setField(zombie.characters.IsoGameCharacter.class, corpse, "grappleable", corpseGrip);
        setField(zombie.characters.IsoGameCharacter.class, corpse, "health", 1f);
        setField(zombie.core.skinnedmodel.BaseGrappleable.class, corpseGrip, "beingGrappled", true);
        setField(zombie.core.skinnedmodel.BaseGrappleable.class, corpseGrip, "grappledBy", peer);
        setField(zombie.core.skinnedmodel.BaseGrappleable.class, peerGrip, "grapplingTarget", corpse);
        setField(zombie.core.skinnedmodel.BaseGrappleable.class, peerGrip, "isGrappling", true);
        corpse.setReanimatedForGrappleOnly(true);

        var world = new cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld();
        var traversal = new cloud.apocalipse.pz.agent.features.npc.traversal.HumanTraversal(
            actor, world, (from, to) -> true, () -> true, entering -> {}, () -> {});
        world.add(peer);
        try {
            var square = new IsoGridSquare(null, null, 5, 6, 1);
            square.getProperties().set(IsoFlagType.solidfloor);
            square.getMovingObjects().add(peer);
            square.getMovingObjects().add(corpse);
            assertFalse(cloud.apocalipse.pz.agent.features.npc.traversal.BodyOccupancy.blocks(corpse, actor), "Guarded travel can pass a hauled corpse");
            assertTrue(traversal.clearForTravel(square));

            corpse.setReanimatedForGrappleOnly(false);
            assertFalse(traversal.clearForTravel(square), "A live zombie still blocks travel");
            assertFalse(traversal.clearForCompanionTravel(square), "A live zombie still blocks companions");
            corpse.setReanimatedForGrappleOnly(true);
            world.remove(peer);
            assertFalse(traversal.clearForTravel(square), "Ordinary travel respects player occupancy");
            assertTrue(traversal.clearForCompanionTravel(square), "Companions can pass through a player");
            square.getMovingObjects().remove(peer);
            assertTrue(traversal.clearForTravel(square), "A player-hauled corpse is also nonblocking");
            world.add(peer);
            setField(zombie.core.skinnedmodel.BaseGrappleable.class, peerGrip, "isGrappling", false);
            assertFalse(traversal.clearForTravel(square), "A stale grapple grants no exemption");

            var wall = new IsoGridSquare(null, null, 5, 7, 1);
            wall.getProperties().set(IsoFlagType.solidfloor);
            wall.getProperties().set(IsoFlagType.solid);
            wall.getMovingObjects().add(peer);
            assertFalse(traversal.clearForTravel(wall), "Solid geometry still blocks travel");
        } finally {
            world.remove(peer);
            traversal.close();
        }
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private void checkDialogueReleasePreservesStoppingFloor() throws Exception {
        var singleton = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) singleton.get(null);
        var human = (ServerHuman) unsafe.allocateInstance(ServerHuman.class);
        var body = (zombie.characters.IsoPlayer) unsafe.allocateInstance(zombie.characters.IsoPlayer.class);
        for (var entry : Map.of("authority",Thread.currentThread(),"player",body,"definition",
                new ServerHumanDefinition("floor-test","FloorTest","Floor Test",20.5f,20.5f,1,
                    IsoDirections.S,false,"Tourist")).entrySet()) {
            var field = ServerHuman.class.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(human,entry.getValue());
        }
        var forward = zombie.characters.IsoGameCharacter.class.getDeclaredField("forwardDirection");
        forward.setAccessible(true);
        forward.set(body,new zombie.iso.Vector2());
        body.setPosition(10.5f,12.5f,0);
        human.rememberPost();

        var execution = new cloud.apocalipse.pz.agent.features.npc.brain.HumanActionExecution(
            new cloud.apocalipse.pz.agent.features.npc.brain.HumanAction.ReturnHome());
        execution.update(1,new ServerHumanActuator(human));
        assertEquals(cloud.apocalipse.pz.agent.features.npc.brain.HumanActionExecution.Status.SUCCEEDED,execution.status());
        assertEquals(10.5f,body.getX());
        assertEquals(12.5f,body.getY());
        assertEquals(0f,body.getZ());
        assertEquals(0f,body.realz);
    }

    void transformedFurnitureMutationsInvalidateIssuedBindingsOnly() throws Exception {
        Class<?> type = transform("zombie.iso.IsoObject", Furniture.class);
        var object = type.getConstructor().newInstance();
        var equalLooking = type.getConstructor().newInstance();
        var square = new Object();
        try (var fixture = new FurnitureFixture()) {
            type.getMethod("removeFromWorld").invoke(object);
            assertTrue(fixture.bindings.isEmpty());
            type.getMethod("setSquare", Object.class).invoke(object, square);
            var token = fixture.bindings.bind(object, "chair", 0, 1, 1, 0, "S");
            var other = fixture.bindings.bind(equalLooking, "chair", 0, 2, 1, 0, "S");
            type.getMethod("setSquare", Object.class).invoke(object, square);
            assertSame(object, fixture.bindings.resolve(token), "The same square is a no-op");
            type.getMethod("setSquare", Object.class).invoke(object, new Object());
            assertNull(fixture.bindings.resolve(token));

            for (String method : List.of("removeFromSquare", "addToWorld", "removeFromWorld", "reset")) {
                var current = fixture.bindings.bind(object, "chair", 0, 1, 1, 0, "S");
                type.getMethod(method).invoke(object);
                assertNull(fixture.bindings.resolve(current), method);
                assertSame(equalLooking, fixture.bindings.resolve(other), method);
            }
        }
    }

    void transformedCellUnloadRejectsStaleTokensBeforeNativeWorkAndRestoresScopeOnFailure() throws Exception {
        Class<?> type = transform("zombie.network.ServerMap$ServerCell", NativeUnload.class);
        var constructor = type.getConstructor(int.class, int.class, Runnable.class);
        var unload = type.getMethod("Unload");
        var chair = new Object();
        var neighbor = new Object();
        try (var fixture = new FurnitureFixture()) {
            var old = fixture.bindings.bind(chair, "chair", 0, 63, 1, 0, "S");
            var adjacent = fixture.bindings.bind(neighbor, "chair", 1L << 32, 64, 1, 0, "S");
            var problem = new IllegalStateException("native unload failed");
            var cell = constructor.newInstance(0, 0, (Runnable) () -> {
                assertNull(fixture.bindings.resolve(old));
                assertSame(neighbor, fixture.bindings.resolve(adjacent));
                throw problem;
            });
            assertSame(problem, assertThrows(InvocationTargetException.class, () -> unload.invoke(cell)).getCause());
            assertTrue(fixture.scopeClosed(), "Exceptional native unload must close its retirement scope");
            assertSame(neighbor, fixture.bindings.resolve(adjacent));

            // Simulate rebind at the same coordinates with the exact same pooled object.
            var rebound = fixture.bindings.bind(chair, "chair", 0, 63, 1, 0, "S");
            assertNotEquals(old.generation(), rebound.generation());
            assertNull(fixture.bindings.resolve(old));
            assertSame(chair, fixture.bindings.resolve(rebound));

            var empty = constructor.newInstance(4, 4, (Runnable) () -> assertSame(chair, fixture.bindings.resolve(rebound)));
            unload.invoke(empty);
            assertTrue(fixture.scopeClosed());
            assertSame(chair, fixture.bindings.resolve(rebound));
        }
    }

    @Test void rebindingAndCapacityEvictionRemoveTheOldAreaIndex() {
        var bindings = new FurnitureBindings<Object>(1);
        Object chair = new String("chair"), equalChair = new String("chair");
        var old = bindings.bind(chair, "seat", 0, 1, 1, 0, "S");
        assertSame(old, bindings.bind(chair, "seat", 0, 1, 1, 0, "S"), "Rediscovery reuses the issued token");
        var moved = bindings.bind(chair, "seat", 1, 1, 65, 0, "S");
        assertEquals(0, bindings.removeArea(0));
        assertNull(bindings.resolve(old));
        assertSame(chair, bindings.resolve(moved));
        var replacement = bindings.bind(equalChair, "seat", 2, 1, 129, 0, "S");
        assertEquals(0, bindings.removeArea(1));
        assertNull(bindings.resolve(moved));
        assertSame(equalChair, bindings.resolve(replacement));
        assertEquals(1, bindings.removeArea(2));
        assertTrue(bindings.isEmpty());
    }

    private static Class<?> transform(String nativeName, Class<?> fixture) {
        return NpcModule.actorTransform(nativeName, new ByteBuddy().redefine(fixture))
            .make().load(fixture.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST).getLoaded();
    }

    private static final class FurnitureFixture implements AutoCloseable {
        private final ServerHumanFurnitureWorld world = new ServerHumanFurnitureWorld();
        private final java.lang.reflect.Field instance;
        private final Object previous;
        final FurnitureBindings<Object> bindings;

        @SuppressWarnings("unchecked")
        FurnitureFixture() throws ReflectiveOperationException {
            var bindingsField = ServerHumanFurnitureWorld.class.getDeclaredField("bindings");
            bindingsField.setAccessible(true);
            bindings = (FurnitureBindings<Object>) bindingsField.get(world);
            var constructor = ServerHumanFactory.class.getDeclaredConstructor(NpcDecisionPlanner.class);
            constructor.setAccessible(true);
            var factory = constructor.newInstance(new NpcDecisionPlanner(false));
            var owner = ServerHumanFactory.class.getDeclaredField("owner");
            owner.setAccessible(true);
            owner.set(factory, Thread.currentThread());
            var furniture = ServerHumanFactory.class.getDeclaredField("furniture");
            furniture.setAccessible(true);
            furniture.set(factory, new ServerHumanFurniture(world));
            instance = ServerHumanFactory.class.getDeclaredField("INSTANCE");
            instance.setAccessible(true);
            previous = instance.get(null);
            instance.set(null, factory);
        }

        boolean scopeClosed() throws ReflectiveOperationException {
            var scope = ServerHumanFurnitureWorld.class.getDeclaredField("unloading");
            scope.setAccessible(true);
            return scope.get(world) == null;
        }

        @Override public void close() throws IllegalAccessException {
            instance.set(null, previous);
            world.clear();
        }
    }
}
