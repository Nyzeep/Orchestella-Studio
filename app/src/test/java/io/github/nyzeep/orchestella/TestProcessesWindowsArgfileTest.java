package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class TestProcessesWindowsArgfileTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void windowsLauncherLoadsChinesePathWithSpacesOrRejectsUnencodablePath() throws Exception {
        Assume.assumeTrue("Windows launcher contract", TestProcesses.isWindows());
        Path root = temporary.newFolder("中文 路径").toPath();
        Path args = temporary.newFile("classpath.args").toPath();
        String entry = NativeArgfileReadyProbe.class.getName();
        String resource = entry.replace('.', '/') + ".class";
        Path relocated = root.resolve(resource);
        Files.createDirectories(relocated.getParent());
        try (InputStream in = NativeArgfileReadyProbe.class.getResourceAsStream("/" + resource)) {
            assertNotNull(in);
            Files.copy(in, relocated);
        }
        if (!Charset.forName(System.getProperty("native.encoding")).newEncoder()
                .canEncode(root.toString())) {
            assertThrows(CharacterCodingException.class,
                    () -> TestProcesses.writeWindowsClasspath(args, root.toString()));
            return;
        }
        TestProcesses.writeWindowsClasspath(args, root.toString());
        assertReady("relocated", List.of(TestProcesses.javaExecutable(), "@" + args, entry));
    }

    @Test public void realWorkerChildCommandCanLoadAnActualTestClass() throws Exception {
        assertReady("worker", TestProcesses.javaChildCommand(NativeArgfileReadyProbe.class.getName()));
    }

    private static void assertReady(String route, List<String> command) throws Exception {
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertTrue("isolated classpath probe did not exit", child.waitFor(10, TimeUnit.SECONDS));
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            boolean ready = output.lines().anyMatch("READY"::equals);
            System.out.printf("host-fixture %s READY=%b exit=%d classNotFound=%b%n",
                    route, ready, child.exitValue(), output.contains("ClassNotFoundException"));
            assertEquals("child launcher could not load " + route + " fixture", 0, child.exitValue());
            assertTrue("missing child READY", ready);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue("probe still running", child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void malformedPathIsNotSilentlyReplaced() throws Exception {
        Path args = temporary.newFile("bad-classpath.args").toPath();
        String invalid = "fixture" + (char) 0xD800;
        assertThrows(CharacterCodingException.class,
                () -> TestProcesses.writeWindowsClasspath(args, invalid));
    }
}

// Deliberately JDK-only: the relocated child must not inherit Gradle or JUnit.
final class NativeArgfileReadyProbe {
    public static void main(String[] ignored) { System.out.println("READY"); }
}
