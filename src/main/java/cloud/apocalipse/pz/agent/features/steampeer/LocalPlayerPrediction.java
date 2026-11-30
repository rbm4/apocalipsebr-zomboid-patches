package cloud.apocalipse.pz.agent.features.steampeer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.Arrays;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkPlayerAI;
import zombie.iso.IsoObject;
import zombie.network.fields.character.Prediction;

/** Builds a fresh vanilla prediction using only state owned by the client game thread. */
final class LocalPlayerPrediction {
    private static final byte[] EMPTY = new byte[0];
    private static final Builders BUILDERS = findBuilders();

    private final Prediction prediction = new Prediction();
    // Vanilla writes 26 bytes, with 8 additional bytes for a pathfinding prediction.
    private final ByteBuffer buffer = ByteBuffer.allocate(34);

    byte[] capture(IsoPlayer player) {
        if (BUILDERS == null || player.getVehicle() != null || player.isClimbing() || player.getCurrentSquare() == null) return EMPTY;

        var ai = player.getNetworkCharacterAI();
        var path = player.getPathFindBehavior2();
        prediction.direction = player.getDirectionAngleRadians();
        prediction.moveDirection = 0;
        prediction.speed = 0;
        prediction.distance = 0;
        try {
            if (path.isMovingUsingPathFind() && path.pathNextIsSet) BUILDERS.pathFind().invokeExact(ai, prediction);
            else if (player.isPlayerMoving() && !player.isTurning()) BUILDERS.moving().invokeExact(ai, prediction);
            else BUILDERS.stationary().invokeExact(ai, prediction, (IsoObject) player);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not build local vanilla prediction", failure);
        }

        buffer.clear();
        prediction.write(buffer);
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    private static Builders findBuilders() {
        try {
            var lookup = MethodHandles.privateLookupIn(NetworkPlayerAI.class, MethodHandles.lookup());
            var type = MethodType.methodType(void.class, Prediction.class);
            return new Builders(
                lookup.findVirtual(NetworkPlayerAI.class, "setStatic", type.appendParameterTypes(IsoObject.class)),
                lookup.findVirtual(NetworkPlayerAI.class, "setMoving", type),
                lookup.findVirtual(NetworkPlayerAI.class, "setPathFind", type));
        } catch (ReflectiveOperationException unavailable) {
            System.err.println("[ApocBR-Agent][SteamPeer] Local prediction capture unavailable: " + unavailable);
            return null;
        }
    }

    private record Builders(MethodHandle stationary, MethodHandle moving, MethodHandle pathFind) {}
}
