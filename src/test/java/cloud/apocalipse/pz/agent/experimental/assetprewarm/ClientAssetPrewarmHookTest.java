package cloud.apocalipse.pz.agent.experimental.assetprewarm;

import cloud.apocalipse.pz.agent.AgentModules;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.hotfixes.XmlCaseModule;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ClientAssetPrewarmHookTest {
    @TempDir Path directory;

    @Test void moduleTransformsOriginalSignaturesAndPreservesXmlCaseHook() throws Exception {
        assertTrue(AgentModules.all().stream().anyMatch(ClientAssetPrewarmModule.class::isInstance));
        var module = new ClientAssetPrewarmModule();
        String property = AgentConfiguration.CLIENT_ASSET_PREWARM_PROPERTY;
        String profile = AgentConfiguration.LAUNCHER_PROFILE_MODS_PROPERTY;
        String previous = System.getProperty(property);
        String previousProfile = System.getProperty(profile);
        try {
            System.clearProperty(property);
            System.clearProperty(profile);
            module.initialize();
            assertNotNull(module.disabledReason());
            System.setProperty(profile, "ZombieBuddy");
            module.initialize();
            assertNull(module.disabledReason());
            System.setProperty(property, "false");
            module.initialize();
            assertNotNull(module.disabledReason());
            System.setProperty(property, "true");
            module.initialize();
            var transformer = module.configure(new XmlCaseModule().configure(new AgentBuilder.Default().disableClassFormatChanges())).makeRaw();
            try (var locator = ClassFileLocator.ForJarFile.of(originalJar().toFile())) {
                for (String target : module.hookChecks().stream().map(check -> check.targetClass()).distinct().toList()) {
                    byte[] transformed = transformer.transform(getClass().getClassLoader(), target.replace('.', '/'),
                        null, null, locator.locate(target).resolve());
                    assertNotNull(transformed, target);
                    var calls = helperCalls(transformed);
                    for (var check : module.hookChecks()) {
                        if (target.equals(check.targetClass())) {
                            assertTrue(calls.contains(check.method() + ":" + check.helperClass() + ":" + check.helperMethod()), check.id());
                        }
                    }
                    if (target.equals(XmlCaseModule.TARGET)) {
                        assertTrue(calls.contains("parseXmlInternal:cloud.apocalipse.pz.agent.features.hotfixes.XmlCaseResolver:resolve"));
                    }
                }
            }
        } finally {
            restore(property, previous);
            restore(profile, previousProfile);
        }
    }

    @Test void reusesOriginalParserResultsAndInvalidatesChangedFiles() throws Exception {
        runOriginalFixture(true);
        runOriginalFixture(false);
    }

    @Test void cacheEvictsOldEntriesAndRejectsOversizeValues() {
        var cache = new ParseCache<String, String>(8, 2);
        cache.put("a", "one", 4);
        cache.put("b", "two", 4);
        assertEquals("one", cache.get("a"));
        cache.put("c", "three", 4);
        assertNull(cache.get("b"));
        cache.put("big", "four", 9);
        assertNull(cache.get("big"));
        assertEquals(2, cache.stats().entries());
        assertEquals(8, cache.stats().weight());
    }

    private void runOriginalFixture(boolean enabled) throws Exception {
        Path fixture = Files.createDirectory(directory.resolve(Boolean.toString(enabled)));
        Path agent = fixture.resolve("parser-fixture-agent.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", ClientAssetPrewarmSmokeMain.class.getName());
        try (var output = new JarOutputStream(Files.newOutputStream(agent), manifest)) { }
        Path log = fixture.resolve("client.log");
        String classpath = originalJar() + File.pathSeparator + System.getProperty("java.class.path");
        Process client = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-D" + AgentConfiguration.CLIENT_ASSET_PREWARM_PROPERTY + "=" + enabled, "-javaagent:" + agent,
            "-cp", classpath, ClientAssetPrewarmSmokeMain.class.getName())
            .directory(fixture.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(client.waitFor(30, TimeUnit.SECONDS), "parser fixture timed out");
            String output = Files.readString(log);
            assertEquals(0, client.exitValue(), output);
            assertTrue(output.contains("ORIGINAL_ASSET_PREWARM_PASS enabled=" + enabled), output);
            assertFalse(output.contains("[Byte Buddy] ERROR"), output);
        } finally {
            if (client.isAlive()) client.destroyForcibly();
        }
    }

    private static Path originalJar() throws Exception {
        return Path.of(se.krka.kahlua.vm.KahluaThread.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static void restore(String property, String value) {
        if (value == null) System.clearProperty(property);
        else System.setProperty(property, value);
    }

    private static HashSet<String> helperCalls(byte[] transformed) {
        var calls = new HashSet<String>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String descriptor, boolean isInterface) {
                        calls.add(name + ":" + owner.replace('/', '.') + ":" + method);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return calls;
    }
}
