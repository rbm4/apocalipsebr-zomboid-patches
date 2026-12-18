package cloud.apocalipse.pz.agent.features.clientstartup;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.util.concurrent.TimeUnit;
import org.lwjglx.LWJGLException;
import org.lwjglx.opengl.Display;
import zombie.core.opengl.RenderThread;
import zombie.network.GameServer;

/** The game thread publishes startup status. Only the render thread draws or owns the raster. */
public final class ClientStartupScreen {
    private static final long FRAME_INTERVAL = TimeUnit.SECONDS.toNanos(1) / 30;
    private static final long HANDOFF = TimeUnit.MILLISECONDS.toNanos(650);
    private static final String PREPARING = "Preparando mods…";
    private static final String GAME_SCRIPTS = "Carregando scripts do jogo…";
    private static volatile Startup startup;
    private static StartupArtwork artwork;
    private static long lastIdleFrame;
    private static long fadeStart;

    private ClientStartupScreen() { }

    public static void begin() {
        if (!GameServer.server) startup = new Startup(System.nanoTime());
    }

    public static void beforeLua() {
        Startup current = startup;
        if (current == null || current.ready || current.luaStarted) return;
        current.luaStarted = true;
        long remaining = AgentConfiguration.clientStartupDelayMillis();
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(remaining);
        try {
            while (remaining > 0 && startup == current && !RenderThread.isCloseRequested()) {
                Thread.sleep(Math.min(remaining, 50));
                remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        current.status = GAME_SCRIPTS;
    }

    public static String preparingMod(String modId) {
        Startup current = startup;
        if (current == null || current.luaStarted || modId == null) return null;
        String previous = current.status;
        current.status = "Preparando mod " + modId;
        return previous;
    }

    public static void resumeStatus(String previous) {
        Startup current = startup;
        if (current != null && previous != null) current.status = previous;
    }

    public static void indexingModLua(String modId) {
        Startup current = startup;
        if (current != null && current.luaStarted && !current.luaFinished) {
            current.status = "Preparando scripts do mod " + modId;
        }
    }

    public static void indexingFinished() {
        Startup current = startup;
        if (current != null && current.luaStarted && !current.luaFinished) current.status = GAME_SCRIPTS;
    }

    public static String enterLuaFile() {
        Startup current = startup;
        if (current == null || !current.luaStarted || current.luaFinished) return null;
        return current.luaDepth++ == 0 ? null : current.status;
    }

    public static void exitLuaFile(String previous) {
        Startup current = startup;
        if (current == null || !current.luaStarted || current.luaFinished) return;
        current.luaDepth--;
        if (previous != null) current.status = previous;
    }

    public static void loadingMod(String modId) {
        Startup current = startup;
        if (current == null || !current.luaStarted || current.luaFinished) return;
        if (modId == null || "<untrusted>".equals(modId)) {
            current.status = GAME_SCRIPTS;
        } else {
            if (!modId.equals(current.lastLuaMod)) {
                current.lastLuaMod = modId;
                current.lastLuaStatus = "Carregando mod " + modId;
            }
            current.status = current.lastLuaStatus;
        }
    }

    public static void afterLua() {
        Startup current = startup;
        if (current != null) {
            current.luaFinished = true;
            current.status = "Finalizando a inicialização…";
        }
    }

    public static void finish(Throwable failure) {
        Startup current = startup;
        if (current == null) return;
        if (failure == null) current.ready = true;
        else startup = null;
    }

    public static void processMessages() {
        Display.processMessages();
        Startup current = startup;
        if (current == null) {
            releaseArtwork();
            return;
        }
        if (Display.isCloseRequested()) {
            clear();
            return;
        }
        if (current.ready) return;
        long now = System.nanoTime();
        if (lastIdleFrame != 0 && now - lastIdleFrame < FRAME_INTERVAL) return;
        lastIdleFrame = now;
        try {
            if (draw(current, now, 1f)) Display.swapBuffers();
        } catch (LWJGLException | RuntimeException | LinkageError failure) {
            disable(failure);
        }
    }

    public static void present(boolean processEvents) {
        Startup current = startup;
        if (current == null) {
            releaseArtwork();
        } else if (Display.isCloseRequested()) {
            clear();
        } else {
            boolean ready = current.ready;
            long now = System.nanoTime();
            if (ready && fadeStart == 0) fadeStart = now;
            float alpha = vanillaFrameOpacity(current.luaFinished, ready, now - fadeStart);
            if (ready && alpha <= 0) {
                clear();
            } else if (alpha > 0) {
                try {
                    draw(current, now, alpha);
                } catch (RuntimeException | LinkageError failure) {
                    disable(failure);
                }
            }
        }
        Display.update(processEvents);
    }

    static float vanillaFrameOpacity(boolean luaFinished, boolean ready, long fadeElapsed) {
        if (ready) return Math.max(0f, 1f - (float) fadeElapsed / HANDOFF);
        // Preserve the early vanilla warning. After Lua, ModelManager submits empty UI
        // frames while waiting for animation meshes, which must remain covered until handoff.
        return luaFinished ? 1f : 0f;
    }

    private static boolean draw(Startup current, long now, float alpha) {
        int width = Display.getFramebufferWidth();
        int height = Display.getFramebufferHeight();
        if (width <= 0 || height <= 0) return false;
        if (artwork == null) artwork = new StartupArtwork();
        artwork.draw(width, height, now - current.started, current.status, alpha);
        return true;
    }

    private static void disable(Throwable failure) {
        clear();
        System.err.println("[ApocBR-Agent] Client startup screen disabled: " + failure);
    }

    private static void clear() {
        startup = null;
        releaseArtwork();
    }

    private static void releaseArtwork() {
        if (artwork != null) artwork.close();
        artwork = null;
        lastIdleFrame = 0;
        fadeStart = 0;
    }

    private static final class Startup {
        private final long started;
        private volatile boolean ready;
        private volatile String status = PREPARING;
        private volatile boolean luaFinished;
        // The remaining fields are game-thread-only.
        private boolean luaStarted;
        private int luaDepth;
        private String lastLuaMod;
        private String lastLuaStatus;

        private Startup(long started) { this.started = started; }
    }
}
