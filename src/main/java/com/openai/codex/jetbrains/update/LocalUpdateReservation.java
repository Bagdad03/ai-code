package com.openai.codex.jetbrains.update;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class LocalUpdateReservation {
    private LocalUpdateReservation() {}

    public static FileChannel acquire(Path plugins) throws IOException {
        FileChannel channel = FileChannel.open(lockFile(plugins), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) return channel;
        } catch (OverlappingFileLockException busy) {
            // Different versions of the plugin can have different classloaders.
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
        channel.close();
        throw new IOException("Another AI Code update is in progress.");
    }

    public static boolean isHeld(Path plugins) throws IOException {
        try (FileChannel channel = FileChannel.open(lockFile(plugins), StandardOpenOption.WRITE)) {
            return channel.tryLock() == null;
        } catch (OverlappingFileLockException busy) {
            return true;
        } catch (NoSuchFileException unused) {
            return false;
        }
    }

    private static Path lockFile(Path plugins) {
        return plugins.toAbsolutePath().normalize().resolveSibling(".ai-code-update.lock");
    }
}
