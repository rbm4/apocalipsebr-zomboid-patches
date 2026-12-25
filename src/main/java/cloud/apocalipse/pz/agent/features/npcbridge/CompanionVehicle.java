package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.joml.Vector3f;
import zombie.characters.IsoPlayer;
import zombie.core.physics.Bullet;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;
import zombie.scripting.objects.VehicleScript;
import zombie.vehicles.BaseVehicle;
import zombie.vehicles.VehicleManager;

/** Native seat and short driving operations, called only on the server owner thread. */
final class CompanionVehicle {
    private static final float STOPPED = 1;
    private static final float MAX_SPEED = 12;
    private static final long HEARTBEAT = TimeUnit.MILLISECONDS.toNanos(900);
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(12);

    private long sequence;
    private String kind;
    private String result = "failed";
    private int x, y, z;
    private long deadline;
    private long renewed;
    private BaseVehicle driving;

    String request(IsoPlayer player, String command, String payload, Set<Wire.ChunkPosition> streamed, long now) {
        String[] fields = payload.split(" ", -1);
        if (fields.length != 4 || player == null || player.isDead()) return "failed";
        try {
            long operation = Long.parseLong(fields[0]);
            int tx = Integer.parseInt(fields[1]);
            int ty = Integer.parseInt(fields[2]);
            int tz = Integer.parseInt(fields[3]);
            if (operation <= 0 || operation < sequence) return "failed";
            if (operation == sequence) {
                if (!command.equals(kind) || tx != x || ty != y || tz != z) return "failed";
                renewed = now;
                return result;
            }
            stop("failed");
            sequence = operation;
            kind = command;
            x = tx;
            y = ty;
            z = tz;
            renewed = now;
            deadline = now + TIMEOUT;
            if ((int) player.getZ() != z || !available(x, y, z, streamed)) return result;
            result = switch (command) {
                case "vehicle_enter" -> enter(player, 0, streamed) ? "boarded" : "failed";
                case "vehicle_passenger" -> enter(player, 1, streamed) ? "boarded" : "failed";
                case "vehicle_exit" -> exit(player, streamed) ? "exited" : "failed";
                case "vehicle_drive" -> begin(player) ? "running" : "failed";
                default -> "failed";
            };
            return result;
        } catch (NumberFormatException invalid) {
            return "failed";
        }
    }

    private static boolean available(float x, float y, int z, Set<Wire.ChunkPosition> streamed) {
        var square = ServerMap.instance.getGridSquare((int) Math.floor(x), (int) Math.floor(y), z);
        return square != null && square.TreatAsSolidFloor() && !square.isSolid()
                && streamed.contains(Wire.ChunkPosition.at(x, y));
    }

    private boolean enter(IsoPlayer actor, int seat, Set<Wire.ChunkPosition> streamed) {
        if (actor.getVehicle() != null || actor.isAsleep() || !actor.isCollidable()) return false;
        BaseVehicle best = null;
        double distance = 3;
        for (BaseVehicle car : VehicleManager.instance.getVehicles()) {
            double candidate = Math.hypot(car.getX() - x - .5, car.getY() - y - .5);
            if (candidate < distance && (int) car.getZ() == z) {
                best = car;
                distance = candidate;
            }
        }
        if (best == null || !serverOwned(best) || !stopped(best)
                || best.getScript() == null || seat >= best.getScript().getPassengerCount()
                || !best.isSeatInstalled(seat) || best.isSeatOccupied(seat)
                || best.getCharacter(seat) != null || best.isEnterBlocked(actor, seat)) return false;
        var door = best.getPassengerDoor(seat);
        if (door != null && door.getDoor() != null && door.getDoor().isLocked() && !door.getDoor().isOpen()) return false;
        var outside = best.getPassengerPosition(seat, "outside");
        if (outside == null) return false;
        var pos = outsidePosition(best, outside);
        if (pos == null || Math.hypot(actor.getX() - pos.x, actor.getY() - pos.y) > 1.6
                || !available(pos.x, pos.y, z, streamed)
                || PolygonalMap2.instance.lineClearCollide(actor.getX(), actor.getY(), pos.x, pos.y, z, best, false, false)) {
            return false;
        }
        if (!best.enterRSync(seat, actor, best)) return false;
        var inside = best.getPassengerWorldPos(seat, new Vector3f());
        actor.setX(inside.x);
        actor.setY(inside.y);
        actor.setZ(inside.z);
        refreshSquare(actor);
        return true;
    }

    private static boolean exit(IsoPlayer actor, Set<Wire.ChunkPosition> streamed) {
        BaseVehicle car = actor.getVehicle();
        if (car == null || !stopped(car)) return false;
        int seat = car.getSeat(actor);
        if (seat < 0 || car.isExitBlocked(seat)) return false;
        var outside = car.getPassengerPosition(seat, "outside");
        if (outside == null) return false;
        var pos = outsidePosition(car, outside);
        if (pos == null || !available(pos.x, pos.y, (int) car.getZ(), streamed) || !car.exitRSync(actor)) {
            return false;
        }
        refreshSquare(actor);
        return true;
    }

    private static Vector3f outsidePosition(BaseVehicle car, VehicleScript.Position outside) {
        if (outside.area == null) return car.getPassengerPositionWorldPos(outside, new Vector3f());
        var area = car.getScript().getAreaById(outside.area);
        if (area == null) return null;
        var pos = car.areaPositionWorld4PlayerInteract(area);
        return pos == null ? null : new Vector3f(pos.x, pos.y, (int) car.getZ());
    }

    static void refreshSquare(IsoPlayer actor) {
        var square = ServerMap.instance.getGridSquare(actor.getXi(), actor.getYi(), actor.getZi());
        if (square == null) return;
        var previous = actor.getCurrentSquare();
        if (previous != null && previous != square) previous.getMovingObjects().remove(actor);
        actor.setCurrentSquare(square);
        if (!square.getMovingObjects().contains(actor)) square.getMovingObjects().add(actor);
        actor.realx = actor.getX();
        actor.realy = actor.getY();
        actor.realz = actor.getZ();
    }

    private boolean begin(IsoPlayer actor) {
        BaseVehicle car = actor.getVehicle();
        if (!canDrive(car, actor) || !stopped(car) || Math.hypot(x + .5 - car.getX(), y + .5 - car.getY()) > 12) {
            return false;
        }
        driving = car;
        return true;
    }

    void tick(IsoPlayer actor, Set<Wire.ChunkPosition> streamed, long now) {
        BaseVehicle car = driving;
        if (car == null) return;
        if (!canDrive(car, actor) || now - renewed > HEARTBEAT || now - deadline >= 0
                || (int) car.getZ() != z || !available(car.getX(), car.getY(), z, streamed)
                || !available(x, y, z, streamed)) {
            stop("failed");
            return;
        }
        float dx = x + .5f - car.getX();
        float dy = y + .5f - car.getY();
        double remaining = Math.hypot(dx, dy);
        if (remaining < 1.25) {
            brake(car);
            if (stopped(car)) stop("arrived");
            return;
        }
        var forward = car.getForwardVector(new Vector3f());
        double angle = Math.atan2(forward.x * dy - forward.z * dx, forward.x * dx + forward.z * dy);
        if (Math.abs(angle) > Math.PI / 3 || !streamedRoute(car, dx, dy, remaining, streamed)
                || PolygonalMap2.instance.lineClearCollide(car.getX(), car.getY(), x + .5f, y + .5f, z, car, false, false)) {
            stop("failed");
            return;
        }
        float speedLimit = remaining < 3 ? 5 : MAX_SPEED;
        float speed = Math.abs(car.getCurrentSpeedKmHour());
        float steering = (float) Math.clamp(-angle, -.25, .25);
        Bullet.setVehicleActive(car, true);
        Bullet.controlVehicle(car.getId(), speed < speedLimit ? Math.min(1600, car.getEnginePower()) : 0,
                speed > speedLimit ? car.getBrakingForce() : 0, steering);
    }

    private boolean streamedRoute(BaseVehicle car, float dx, float dy, double distance,
                                  Set<Wire.ChunkPosition> streamed) {
        int steps = (int) Math.ceil(distance * 2);
        for (int step = 1; step < steps; step++) {
            float fraction = (float) step / steps;
            if (!available(car.getX() + dx * fraction, car.getY() + dy * fraction, z, streamed)) return false;
        }
        return true;
    }

    void close() {
        stop("failed");
    }

    private void stop(String outcome) {
        if (driving != null && serverOwned(driving)) brake(driving);
        driving = null;
        result = outcome;
    }

    private static void brake(BaseVehicle car) {
        Bullet.controlVehicle(car.getId(), 0, car.getBrakingForce(), 0);
    }

    private static boolean stopped(BaseVehicle car) {
        return Math.abs(car.getCurrentSpeedKmHour()) < STOPPED;
    }

    private static boolean serverOwned(BaseVehicle car) {
        return VehicleManager.instance != null && VehicleManager.instance.getVehicleByID(car.getId()) == car
                && car.isNetPlayerAuthorization(BaseVehicle.Authorization.Server);
    }

    private static boolean canDrive(BaseVehicle car, IsoPlayer actor) {
        return car != null && actor != null && !actor.isDead() && actor.getVehicle() == car
                && car.getDriver() == actor && serverOwned(car) && car.isEngineRunning() && car.isOperational()
                && car.getController() != null && car.getVehicleTowedBy() == null && car.getVehicleTowing() == null;
    }
}
