package cloud.apocalipse.pz.agent.experimental.assetprewarm;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.clientstartup.ClientStartupModule;
import cloud.apocalipse.pz.agent.features.clientstartup.ClientStartupScreen;
import cloud.apocalipse.pz.agent.features.hotfixes.XmlCaseModule;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import org.w3c.dom.Element;
import zombie.GameWindow;
import zombie.ZomboidFileSystem;
import zombie.core.opengl.RenderThread;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.scripting.ScriptBucket;
import zombie.scripting.ScriptParser;
import zombie.util.PZXmlUtil;
import zombie.util.PZXmlParserException;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Forked original-JAR fixture for the transformed parser entry points. */
public final class ClientAssetPrewarmSmokeMain {
    public static void premain(String args, Instrumentation instrumentation) {
        var module = new ClientAssetPrewarmModule();
        module.initialize();
        var startupScreen = new ClientStartupModule();
        startupScreen.initialize();
        var builder = new XmlCaseModule().configure(new AgentBuilder.Default().disableClassFormatChanges())
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly());
        module.configure(startupScreen.configure(builder)).type(named("zombie.GameWindow")).transform((dynamic, type, loader, domain, protection) -> dynamic
            .visit(Advice.to(SkipNativeStartup.class).on(named("init").or(named("enter")).and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }

    /** The fixture initializes file discovery itself and stops the original startup before native graphics. */
    public static final class SkipNativeStartup {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter() { return true; }
    }

    public static void main(String[] args) throws Exception {
        boolean enabled = AgentConfiguration.clientAssetPrewarmEnabled();
        Path root = Path.of("media", "AnimSets", "fixture");
        Files.createDirectories(root);
        Path child = root.resolve("child.xml");
        Path parent = root.resolve("parent.xml");
        Path lazy = root.resolve("lazy.xml");
        Path override = root.resolve("override.xml");
        Files.writeString(child, "<animNode x_include=\"parent.xml\"><m_Name>Idle</m_Name></animNode>");
        Files.writeString(parent, "<animNode><m_AnimName>Old</m_AnimName></animNode>");
        Files.writeString(lazy, "<animNode><m_Name>Lazy</m_Name></animNode>");
        Files.writeString(override, "<animNode><m_AnimName>Override</m_AnimName></animNode>");
        ZomboidFileSystem.instance.setCacheDir(Path.of("cache").toAbsolutePath().toString());
        ZomboidFileSystem.instance.init();
        var startup = GameWindow.class.getDeclaredMethod("init");
        startup.setAccessible(true);
        startup.invoke(null);
        require(ClientAssetPrewarm.beginReload("ConnectedToServer").xml().entries() == (enabled ? 4 : 0),
            "startup hook did not prepare the effective XML paths");
        checkFinalization();

        var context = ScriptBucket.class.getDeclaredField("currentScriptObject");
        context.setAccessible(true);
        String raw = "/* comment */ module Base { item A { Weight = 1, } }";
        String script = "part Door { health = 1, }";
        String stripped = ScriptParser.stripComments(raw);
        var startupTokens = ScriptParser.parseTokens(stripped);
        startupTokens.clear();
        context.set(null, "Base.Car");
        var firstBlock = ScriptParser.parse(script);
        String firstUid = firstBlock.children.getFirst().getUid();
        require(firstUid != null && firstUid.contains("Base.Car"), "vanilla script UID");
        firstBlock.children.getFirst().values.getFirst().string = "health = 99";
        Element first = PZXmlUtil.parseXml(child.toString());
        require(text(first, "m_AnimName").equals("Old"), "startup XML include");
        first.getElementsByTagName("m_AnimName").item(0).setTextContent("dirty");

        GameClient.client = true;
        var before = ClientAssetPrewarm.beginReload("ConnectedToServer");
        require(ScriptParser.stripComments(raw).equals(stripped), "comment stripping parity");
        require(ScriptParser.parseTokens(stripped).equals(List.of(stripped.trim())), "token mutation escaped into cache");
        var secondBlock = ScriptParser.parse(script);
        require(secondBlock.children.getFirst().getUid().equals(firstUid), "cached UID changed");
        require(secondBlock.children.getFirst().values.getFirst().getValue().trim().equals("1"), "block mutation escaped into cache");
        context.set(null, "Base.OtherCar");
        require(ScriptParser.parse(script).children.getFirst().getUid().contains("Base.OtherCar"), "context was reused incorrectly");
        require(text(PZXmlUtil.parseXml(child.toString()), "m_AnimName").equals("Old"), "XML mutation escaped into cache");
        var modified = Files.getLastModifiedTime(parent);
        Files.writeString(parent, "<animNode><m_AnimName>New</m_AnimName></animNode>");
        Files.setLastModifiedTime(parent, modified);
        require(text(PZXmlUtil.parseXml(child.toString()), "m_AnimName").equals("New"), "stale include survived changed contents");
        require(text(PZXmlUtil.parseXml(lazy.toString()), "m_Name").equals("Lazy"), "startup-only XML preparation");
        var after = ClientAssetPrewarm.beginReload("ConnectedToServer");
        long expectedHits = enabled ? 1 : 0;
        require(after.comments().hits() - before.comments().hits() == expectedHits, "comment hook hit count");
        require(after.tokens().hits() - before.tokens().hits() == expectedHits, "token hook hit count");
        require(after.blocks().hits() - before.blocks().hits() == expectedHits, "block hook hit count");
        require(after.xml().hits() - before.xml().hits() == (enabled ? 4 : 0), "XML hook hit count");
        require(after.xml().entries() == before.xml().entries(), "reload replaced warmed XML entries");
        require(after.blocks().entries() == before.blocks().entries(), "reload replaced warmed script blocks");
        ClientAssetPrewarm.endReload(before);

        var activeFiles = ZomboidFileSystem.class.getDeclaredField("activeFileMap");
        activeFiles.setAccessible(true);
        @SuppressWarnings("unchecked")
        var mapping = (Map<String, String>) activeFiles.get(ZomboidFileSystem.instance);
        String parentKey = parent.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String previousPath = mapping.put(parentKey, override.toAbsolutePath().toString());
        try {
            require(text(PZXmlUtil.parseXml(child.toString()), "m_AnimName").equals("Override"),
                "XML include ignored the new resolved mod path");
        } finally {
            if (previousPath == null) mapping.remove(parentKey);
            else mapping.put(parentKey, previousPath);
        }
        Files.delete(lazy);
        try {
            PZXmlUtil.parseXml(lazy.toString());
            throw new AssertionError("removed XML was served from the cache");
        } catch (PZXmlParserException expected) { }

        GameServer.server = true;
        require(ScriptParser.parse(script).children.getFirst().getUid().contains("Base.OtherCar"), "server parser behavior");
        require(ClientAssetPrewarm.beginReload("ConnectedToServer") == null, "server cache scope");
        GameServer.server = false;
        GameClient.client = false;
        context.set(null, null);
        System.out.println("ORIGINAL_ASSET_PREWARM_PASS enabled=" + enabled);
    }

    private static void checkFinalization() throws Exception {
        var initialized = RenderThread.class.getDeclaredField("isInitialized");
        initialized.setAccessible(true);
        var active = ClientStartupScreen.class.getDeclaredField("startup");
        active.setAccessible(true);
        Object screen = active.get(null);
        require(screen != null, "startup screen did not begin on transformed init");
        var phase = screen.getClass().getDeclaredField("finalization");
        phase.setAccessible(true);
        require(phase.get(screen) == null, "finalization began before prewarm completed");
        var enter = GameWindow.class.getDeclaredMethod("enter");
        enter.setAccessible(true);
        try {
            // Simulate an initialized renderer that never acknowledges a frame. No native display is opened.
            initialized.setBoolean(null, true);
            long started = System.nanoTime();
            enter.invoke(null);
            long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            require(phase.get(screen) != null, "transformed enter did not start finalization");
            require(waited >= 350 && waited < 3000, "finalization wait was not bounded: " + waited);
        } finally {
            initialized.setBoolean(null, false);
            ClientStartupScreen.finish(new IllegalStateException("fixture cleanup"));
        }
        require(active.get(null) == null, "failed startup retained its screen state");
    }

    private static String text(Element root, String name) { return root.getElementsByTagName(name).item(0).getTextContent(); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
