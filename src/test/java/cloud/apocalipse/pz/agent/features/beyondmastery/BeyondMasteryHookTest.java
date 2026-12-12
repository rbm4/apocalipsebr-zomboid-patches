package cloud.apocalipse.pz.agent.features.beyondmastery;

import cloud.apocalipse.pz.agent.ApocBrAgent;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.io.File;
import java.net.JarURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class BeyondMasteryHookTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"default", "true", "false"})
    void originalJarExecutesCarryHookAndLuaBridge(String setting) throws Exception {
        boolean enabled = !"false".equals(setting);
        String main = BeyondMasteryOriginalMain.class.getName();
        String classFile = main.replace('.', '/') + ".class";
        Path fixture = directory.resolve("fixture");
        Path destination = fixture.resolve(classFile);
        Files.createDirectories(destination.getParent());
        try (var resource = getClass().getClassLoader().getResourceAsStream(classFile)) {
            assertNotNull(resource);
            Files.copy(resource, destination);
        }
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", ApocBrAgent.class.getName());
        Path agent = directory.resolve("agent.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(agent), manifest)) { }

        var gameClass = getClass().getClassLoader().getResource("zombie/characters/IsoPlayer.class");
        assertNotNull(gameClass);
        Path original = Path.of(assertInstanceOf(JarURLConnection.class, gameClass.openConnection())
                .getJarFileURL().toURI()).toRealPath();
        // Kahlua opens this file during initialization. This fixture uses only its Java built-ins.
        Files.createFile(directory.resolve("stdlib.lua"));
        Path defines = directory.resolve("media/lua/shared/defines.lua");
        Files.createDirectories(defines.getParent());
        Files.createFile(defines);
        Path testClasses = Path.of("target/test-classes").toRealPath();
        String dependencies = Arrays.stream(System.getProperty("surefire.test.class.path")
                        .split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !Path.of(entry).toAbsolutePath().normalize().equals(testClasses))
                .collect(Collectors.joining(File.pathSeparator));
        Path log = directory.resolve("run.log");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xverify:all", "-javaagent:" + agent, "-Dapocbr.postgres.enabled=false"));
        if (!"default".equals(setting)) {
            command.add("-D" + AgentConfiguration.BEYOND_MASTERY_ENABLED + "=" + setting);
        }
        command.addAll(List.of("-cp", fixture + File.pathSeparator + dependencies,
                main, original.toString(), directory.toString(), Boolean.toString(enabled)));
        var child = new ProcessBuilder(command)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(45, TimeUnit.SECONDS), () -> "Original-JAR fixture timed out: " + log);
            String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            assertEquals(0, child.exitValue(), output);
            assertTrue(output.contains("ORIGINAL_BEYOND_MASTERY_PASS"), output);
            assertFalse(output.contains("[Byte Buddy] ERROR"), output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
