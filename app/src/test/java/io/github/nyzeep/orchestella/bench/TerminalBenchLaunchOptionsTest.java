package io.github.nyzeep.orchestella.bench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class TerminalBenchLaunchOptionsTest {
    @Rule public final TemporaryFolder installedFiles = new TemporaryFolder();

    @Test public void legacyAllKeepsItsFiveFixturesAndDefersRendererSelection() {
        TerminalBenchActivity.LaunchOptions options =
                TerminalBenchActivity.LaunchOptions.parse("all", null, null);

        assertEquals("all", options.requested());
        assertEquals(List.of("flood_seq", "flood_color", "scroll_2000", "type_100", "resize_font"),
                options.fixtures());
        assertNull(options.renderer());
        assertEquals("", options.alias());
    }

    @Test public void choosesTheRequestedRendererAndOptionalGraphemeFixture() {
        TerminalBenchActivity.LaunchOptions options =
                TerminalBenchActivity.LaunchOptions.parse("grapheme_scroll", "canvas", "bench-a");

        assertEquals(List.of("grapheme_scroll"), options.fixtures());
        assertEquals("grapheme_scroll", options.requested());
        assertEquals("canvas", options.renderer());
        assertEquals("bench-a", options.alias());
    }

    @Test public void rejectsAnInvalidAliasWithoutEchoingIt() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TerminalBenchActivity.LaunchOptions.parse("all", "textview", "invalid/alias"));

        assertEquals("invalid alias", failure.getMessage());
    }

    @Test public void hashesTheFullInstalledFileAgainAfterSamePathReplacement() throws IOException {
        Path sourceDir = installedFiles.newFile("base.apk").toPath();
        byte[] installed = new byte[1_000_000];
        Arrays.fill(installed, (byte) 'a');
        Files.write(sourceDir, installed);
        FileTime timestamp = Files.getLastModifiedTime(sourceDir);
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
                TerminalBenchActivity.hashInstalledApk(sourceDir.toString()));

        installed[installed.length - 1] = 'b';
        Path replacement = installedFiles.newFile("replacement.apk").toPath();
        Files.write(replacement, installed);
        Files.setLastModifiedTime(replacement, timestamp);
        Files.move(replacement, sourceDir, StandardCopyOption.REPLACE_EXISTING);

        assertEquals("cf2a0883bc4887b06cc0968bc96fdea9fe9334c0bfad872ee89b3e9156ba6269",
                TerminalBenchActivity.hashInstalledApk(sourceDir.toString()));
    }

    @Test public void refusesAnUnavailableOrEmptyInstalledApk() throws IOException {
        Path missing = installedFiles.getRoot().toPath().resolve("missing.apk");
        Path empty = installedFiles.newFile("empty.apk").toPath();

        assertThrows(IOException.class, () -> TerminalBenchActivity.hashInstalledApk(null));
        assertThrows(IOException.class, () -> TerminalBenchActivity.hashInstalledApk(missing.toString()));
        assertThrows(IOException.class, () -> TerminalBenchActivity.hashInstalledApk(empty.toString()));
    }

    @Test public void apkReadAbortsWhenTheWorkerIsInterrupted() throws IOException {
        Path installedApk = installedFiles.newFile("base.apk").toPath();
        Files.write(installedApk, new byte[] {1});
        FutureTask<String> digest = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            return TerminalBenchActivity.hashInstalledApk(installedApk.toString());
        });
        new Thread(digest).start();

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> digest.get(5L, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof ClosedByInterruptException);
    }
}
