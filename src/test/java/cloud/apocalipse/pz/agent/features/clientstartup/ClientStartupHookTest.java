package cloud.apocalipse.pz.agent.features.clientstartup;

import cloud.apocalipse.pz.agent.AgentModules;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ClientStartupHookTest {
    @Test void finalizationFadesToStaticArtworkAndStaysThere() {
        long start = TimeUnit.SECONDS.toNanos(5);
        var finalization = new ClientStartupScreen.Finalization(start);
        assertEquals(0f, finalization.progress(start));
        assertEquals(0.5f, finalization.progress(start + TimeUnit.MILLISECONDS.toNanos(175)));
        assertEquals(1f, finalization.progress(start + TimeUnit.MILLISECONDS.toNanos(350)));
        assertEquals(1f, finalization.progress(start + TimeUnit.SECONDS.toNanos(30)));
    }

    @Test void intermediateModelLoadingFramesStayCoveredUntilTheNormalFrameHandoff() {
        assertEquals(0f, ClientStartupScreen.vanillaFrameOpacity(false, false, 0));
        assertEquals(1f, ClientStartupScreen.vanillaFrameOpacity(true, false, 0));
        assertEquals(1f, ClientStartupScreen.vanillaFrameOpacity(true, false, TimeUnit.SECONDS.toNanos(10)));
        assertEquals(1f, ClientStartupScreen.vanillaFrameOpacity(true, true, 0));
        assertEquals(0.5f, ClientStartupScreen.vanillaFrameOpacity(true, true, TimeUnit.MILLISECONDS.toNanos(325)));
        assertEquals(0f, ClientStartupScreen.vanillaFrameOpacity(true, true, TimeUnit.MILLISECONDS.toNanos(650)));
        assertEquals(0f, ClientStartupScreen.vanillaFrameOpacity(true, true, TimeUnit.SECONDS.toNanos(1)));
    }

    @Test void registeredModuleTransformsTheOriginalBootLuaAndDisplayMethods() throws Exception {
        var module = AgentModules.all().stream().filter(ClientStartupModule.class::isInstance).findFirst().orElseThrow();
        var builder = new AgentBuilder.Default().disableClassFormatChanges();
        String key = AgentConfiguration.CLIENT_STARTUP_SCREEN_PROPERTY;
        String prior = System.getProperty(key);
        String delayKey = AgentConfiguration.CLIENT_STARTUP_DELAY_PROPERTY;
        String priorDelay = System.getProperty(delayKey);
        try {
            System.setProperty(key, "false");
            module.initialize();
            assertNotNull(module.disabledReason());
            assertSame(builder, module.configure(builder));

            System.clearProperty(key);
            System.clearProperty(delayKey);
            module.initialize();
            assertNull(module.disabledReason());
            assertEquals(0, AgentConfiguration.clientStartupDelayMillis());
            var transformer = module.configure(builder).makeRaw();
            Path game = Path.of(System.getProperty("pz.game.jar"));
            var calls = new HashSet<String>();
            try (var locator = ClassFileLocator.ForJarFile.of(game.toFile())) {
                for (String target : module.hookChecks().stream().map(check -> check.targetClass()).distinct().toList()) {
                    byte[] transformed = transformer.transform(getClass().getClassLoader(), target.replace('.', '/'),
                        null, null, locator.locate(target).resolve());
                    assertNotNull(transformed, target);
                    new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
                        @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                String signature, String[] exceptions) {
                            return new MethodVisitor(Opcodes.ASM9) {
                                @Override public void visitMethodInsn(int opcode, String owner, String method,
                                        String descriptor, boolean isInterface) {
                                    calls.add(call(target, name, owner.replace('/', '.'), method));
                                }
                            };
                        }
                    }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
            }
            for (var check : module.hookChecks()) {
                assertTrue(calls.contains(call(check.targetClass(), check.method(), check.helperClass(), check.helperMethod())),
                    check.id());
            }
            assertTrue(calls.contains(call("zombie.GameWindow", "init", "zombie.Lua.LuaManager", "LoadDirBase")));
            assertTrue(calls.contains(call("zombie.Lua.LuaManager", "RunLuaInternal", "zombie.ZomboidFileSystem", "getModIdForFile")));
            assertTrue(calls.contains(call("zombie.Lua.LuaManager", "RunLuaInternal", "se.krka.kahlua.luaj.compiler.LuaCompiler", "loadis")));
        } finally {
            if (prior == null) System.clearProperty(key);
            else System.setProperty(key, prior);
            if (priorDelay == null) System.clearProperty(delayKey);
            else System.setProperty(delayKey, priorDelay);
            module.initialize();
        }
    }

    private static String call(String target, String entry, String owner, String method) {
        return target + "." + entry + " -> " + owner + "." + method;
    }
}
