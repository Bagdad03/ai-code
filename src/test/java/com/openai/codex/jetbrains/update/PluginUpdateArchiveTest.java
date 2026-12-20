package com.openai.codex.jetbrains.update;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class PluginUpdateArchiveTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void acceptsExistingAndVersionedLayout() throws IOException {
        for (String root : new String[] {"codex-cli-review", "codex-cli-review-0.1.25-windows-x86_64"}) {
            Path archive = zip(Map.of(
                root + "/lib/plugin.jar", "plugin".getBytes(StandardCharsets.UTF_8),
                root + "/native/windows-x86_64/codex.exe", executable(0x8664),
                root + "/native/windows-x86_64/codex-code-mode-host.exe", executable(0x8664)
            ));
            Path destination = temporary.newFolder().toPath();
            PluginUpdateArchive.extract(archive, destination, () -> {});
            assertEquals("plugin", Files.readString(destination.resolve("lib/plugin.jar")));
            PluginUpdateArchive.requireWindowsRuntime(destination);
        }
    }

    @Test
    public void rejectsUnsafePathsAndArchivesWithMultipleRoots() throws IOException {
        Path destination = temporary.newFolder().toPath();
        for (String entry : new String[] {
            "codex-cli-review/../outside", "codex-cli-review/lib/file.jar:stream",
            "codex-cli-review/lib\\nested.jar", "other-root/lib/plugin.jar"
        }) {
            Path archive = zip(Map.of("codex-cli-review/lib/core.jar", new byte[1], entry, new byte[1]));
            assertThrows(IOException.class, () -> PluginUpdateArchive.extract(archive, destination, () -> {}));
            assertFalse(Files.exists(destination.getParent().resolve("outside")));
        }
    }

    @Test
    public void requiresTheBundledCodeModeHost() throws IOException {
        Path destination = temporary.newFolder().toPath();
        Path archive = zip(Map.of("codex-cli-review/native/windows-x86_64/codex.exe", executable(0x8664)));
        PluginUpdateArchive.extract(archive, destination, () -> {});
        assertThrows(IOException.class, () -> PluginUpdateArchive.requireWindowsRuntime(destination));
    }

    @Test
    public void rejectsWrongNativeArchitecture() throws IOException {
        Path destination = temporary.newFolder().toPath();
        Path archive = zip(Map.of(
            "codex-cli-review/native/windows-x86_64/codex.exe", executable(0x8664),
            "codex-cli-review/native/windows-x86_64/codex-code-mode-host.exe", executable(0xaa64)
        ));
        PluginUpdateArchive.extract(archive, destination, () -> {});
        assertThrows(IOException.class, () -> PluginUpdateArchive.requireWindowsRuntime(destination));
    }

    @Test
    public void acceptsTheWindowsSystemCodexPackageAndRejectsAnUnexpectedNativeRuntime() throws IOException {
        Path destination = temporary.newFolder().toPath();
        Path archive = zip(Map.of(
            "codex-cli-review/system-codex-only", new byte[0],
            "codex-cli-review/lib/plugin.jar", "plugin".getBytes(StandardCharsets.UTF_8)
        ));
        PluginUpdateArchive.extract(archive, destination, () -> {});
        assertTrue(PluginUpdateArchive.isWindowsSystemCodex(destination));
        PluginUpdateArchive.requireWindowsRuntime(destination);

        Files.createDirectory(destination.resolve("native"));
        assertThrows(IOException.class, () -> PluginUpdateArchive.requireWindowsRuntime(destination));
    }

    private static byte[] executable(int machine) {
        return ByteBuffer.allocate(90).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0, (short) 0x5a4d)
            .putInt(60, 64)
            .putInt(64, 0x4550)
            .putShort(68, (short) machine)
            .putShort(88, (short) 0x20b)
            .array();
    }

    private Path zip(Map<String, byte[]> entries) throws IOException {
        Path path = temporary.newFile().toPath();
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return path;
    }
}
