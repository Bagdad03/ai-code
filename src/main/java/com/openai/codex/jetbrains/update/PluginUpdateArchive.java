package com.openai.codex.jetbrains.update;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class PluginUpdateArchive {
    private static final Pattern ROOT = Pattern.compile("codex-cli-review(?:-[A-Za-z0-9._+-]+)?");
    private static final Pattern RESERVED = Pattern.compile(
        "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9\\u00b9\\u00b2\\u00b3]|LPT[1-9\\u00b9\\u00b2\\u00b3]) *(?:\\..*)?"
    );
    private static final Pattern INVALID = Pattern.compile("[\\x00-\\x1f<>:\"\\\\|?*]");

    static final String CODEX = "native/windows-x86_64/codex.exe";
    static final String CODE_MODE_HOST = "native/windows-x86_64/codex-code-mode-host.exe";

    private PluginUpdateArchive() {}

    public static void extract(Path archive, Path destination, Runnable checkCancelled) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            List<ArchivedFile> files = new ArrayList<>();
            String root = null;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                checkCancelled.run();
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                String path = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
                String[] parts = path.split("/", -1);
                if (!ROOT.matcher(parts[0]).matches() || (root != null && !root.equals(parts[0]))) {
                    throw new IOException("The ZIP must contain a single AI Code plugin directory.");
                }
                root = parts[0];
                Path target = destination;
                for (int i = 1; i < parts.length; i++) {
                    validatePathPart(parts[i]);
                    target = target.resolve(parts[i]);
                }
                if (!entry.isDirectory()) {
                    if (parts.length == 1) throw new IOException("The ZIP must contain an AI Code plugin directory.");
                    files.add(new ArchivedFile(entry, target));
                }
            }
            if (files.isEmpty()) throw new IOException("The AI Code ZIP is empty.");
            for (ArchivedFile file : files) {
                checkCancelled.run();
                Files.createDirectories(file.target().getParent());
                try (var input = new CheckedInputStream(zip.getInputStream(file.entry()), new CRC32())) {
                    Files.copy(input, file.target());
                    if (input.getChecksum().getValue() != file.entry().getCrc()) {
                        throw new IOException("The AI Code ZIP contains a damaged file.");
                    }
                }
            }
        }
    }

    public static boolean isWindowsSystemCodex(Path directory) {
        return Files.isRegularFile(directory.resolve("system-codex-only"), LinkOption.NOFOLLOW_LINKS);
    }

    public static void requireWindowsRuntime(Path directory) throws IOException {
        if (isWindowsSystemCodex(directory)) {
            if (Files.exists(directory.resolve("native"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("The System Codex ZIP contains an unexpected native runtime directory.");
            }
            return;
        }
        for (String file : List.of(CODEX, CODE_MODE_HOST)) {
            Path binary = directory.resolve(file);
            if (!Files.isRegularFile(binary)) {
                throw new IOException("The ZIP is missing bundled Windows Codex file " + binary.getFileName() + ".");
            }
            if (!hasWindowsX64Header(binary)) {
                throw new IOException("The ZIP contains an invalid Windows x64 executable " + binary.getFileName() + ".");
            }
        }
    }

    private static boolean hasWindowsX64Header(Path path) throws IOException {
        try (FileChannel file = FileChannel.open(path)) {
            ByteBuffer mz = readHeader(file, 64);
            if (mz == null || mz.getShort(0) != 0x5a4d) return false;
            long peOffset = Integer.toUnsignedLong(mz.getInt(60));
            if (peOffset < 64 || peOffset > file.size() - 26) return false;
            ByteBuffer pe = readHeader(file.position(peOffset), 26);
            return pe != null && pe.getInt(0) == 0x4550
                && Short.toUnsignedInt(pe.getShort(4)) == 0x8664 && pe.getShort(24) == 0x20b;
        }
    }

    private static ByteBuffer readHeader(FileChannel file, int size) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        while (data.hasRemaining()) {
            if (file.read(data) < 0) return null;
        }
        return data;
    }

    private static void validatePathPart(String part) throws IOException {
        if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ") ||
            INVALID.matcher(part).find() || RESERVED.matcher(part).matches()) {
            throw new IOException("The ZIP contains an invalid Windows file path.");
        }
    }

    private record ArchivedFile(ZipEntry entry, Path target) {}
}
