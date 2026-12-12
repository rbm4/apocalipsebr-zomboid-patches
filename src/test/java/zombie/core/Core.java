package zombie.core;

/** Structural double for the target Core version access; never packaged. */
public final class Core {
    private static final Core INSTANCE = new Core();
    private static String gameSaveWorld = "npc-fixture";

    public static Core getInstance() {
        return INSTANCE;
    }

    public static String gameSaveWorld() {
        return gameSaveWorld;
    }

    public static void gameSaveWorld(String world) {
        gameSaveWorld = world;
    }

    public String getVersionNumber() {
        return "42.23.0-RC1";
    }
}
