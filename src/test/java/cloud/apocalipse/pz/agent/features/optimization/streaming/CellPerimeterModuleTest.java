package cloud.apocalipse.pz.agent.features.optimization.streaming;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarFile;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import org.junit.jupiter.api.Test;
import static net.bytebuddy.jar.asm.Opcodes.ASM9;
import static org.junit.jupiter.api.Assertions.*;

class CellPerimeterModuleTest {
    @Test
    void defaultInstallsEveryDeclaredHookAgainstTheOriginalJarAndCanBeDisabled() throws Exception {
        String property = AgentConfiguration.CELL_PERIMETER_OPTIMIZATION;
        String previous = System.getProperty(property);
        String pairs = AgentConfiguration.CELL_PERIMETER_PAIR_REUSE;
        String previousPairs = System.getProperty(pairs);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path game = Path.of(System.getProperty("pz.game.jar", windows
            ? "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"
            : "/opt/pzserver/java/projectzomboid.jar"));
        var module = new CellPerimeterModule();
        try (var jar = new JarFile(game.toFile())) {
            System.clearProperty(property);
            System.clearProperty(pairs);
            assertNull(module.disabledReason());
            for (String target : module.hookChecks().stream().map(check -> check.targetClass()).distinct().toList()) {
                String name = target.replace('.', '/');
                try (var bytes = jar.getInputStream(jar.getJarEntry(name + ".class"))) {
                    byte[] input = bytes.readAllBytes();
                    byte[] output = transform(module, name, input);
                    assertNotNull(output, target);
                    var calls = helperCalls(output);
                    for (var check : module.hookChecks()) {
                        if (check.targetClass().equals(target)) {
                            assertTrue(calls.contains(check.method() + "/" + check.helperMethod()), check.id());
                        }
                    }
                    assertTrue(AgentConfiguration.cellPerimeterPairReuseEnabled());
                    if (target.equals("zombie.iso.IsoGridSquare")) {
                        System.setProperty(pairs, "false");
                        var disabledCalls = helperCalls(transform(module, name, input));
                        assertTrue(disabledCalls.stream().noneMatch(call -> call.endsWith("/skipMatrix")));
                        System.clearProperty(pairs);
                    }
                    System.setProperty(property, "false");
                    assertNotNull(module.disabledReason());
                    assertNull(transform(module, name, input));
                    System.clearProperty(property);
                }
            }
        } finally {
            if (previousPairs == null) System.clearProperty(pairs);
            else System.setProperty(pairs, previousPairs);
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }
    }

    private static byte[] transform(CellPerimeterModule module, String name, byte[] bytes) throws Exception {
        return module.configure(new AgentBuilder.Default().disableClassFormatChanges()).makeRaw()
            .transform(CellPerimeterModuleTest.class.getClassLoader(), name, null, null, bytes);
    }

    private static Set<String> helperCalls(byte[] bytes) {
        var calls = new HashSet<String>();
        String helper = CellPerimeterModule.class.getName().replace('.', '/');
        new ClassReader(bytes).accept(new ClassVisitor(ASM9) {
            @Override public MethodVisitor visitMethod(int access, String method, String desc,
                                                       String signature, String[] exceptions) {
                return new MethodVisitor(ASM9) {
                    @Override public void visitMethodInsn(int opcode, String owner, String invoked,
                                                          String descriptor, boolean itf) {
                        if (owner.equals(helper)) calls.add(method + "/" + invoked);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return calls;
    }
}
