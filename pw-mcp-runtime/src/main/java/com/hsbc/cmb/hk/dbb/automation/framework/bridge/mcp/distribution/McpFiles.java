package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 安装目录的原子写与 ZIP 安全解压；集中在一处避免各命令各写一套路径判断。 */
final class McpFiles {

    private McpFiles() {
    }

    static void atomicWrite(Path file, String content) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = parent == null ? target.resolveSibling(target.getFileName() + ".tmp")
                : parent.resolve(target.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            move(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void move(Path source, Path target) throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static int unzip(Path archive, Path target) throws IOException {
        Files.createDirectories(target);
        int count = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                Path resolved = safeResolve(target, entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                    continue;
                }
                Path parent = resolved.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (var input = zip.getInputStream(entry)) {
                    Files.copy(input, resolved, StandardCopyOption.REPLACE_EXISTING);
                }
                count++;
            }
        }
        return count;
    }

    private static Path safeResolve(Path root, String name) {
        Path relative = Path.of(name.replace('/', java.io.File.separatorChar)).normalize();
        if (relative.getRoot() != null || relative.startsWith("..")) {
            throw McpDistributionException.input("archive contains an illegal path: " + name);
        }
        return root.resolve(relative).normalize();
    }
}
