package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 安装目录的原子写与 ZIP 安全解压；集中在一处避免各命令各写一套路径判断。 */
public final class McpFiles {

    /**
     * 解压后允许的最大总字节数。
     *
     * <p>解压发生在清单验签之前（验签需要先读到包里的 {@code manifest.json}），所以这一层是
     * "验签前唯一的体积闸门"：没有它，一个哈希对得上但内容恶意的包可以在被拒绝之前先把磁盘写满。
     * 512 MiB 覆盖真实分发包（含 Playwright driver-bundle，staging 约 267 MiB）并留有余量；
     * 排除 driver-bundle 会让浏览器档启动失败，所以选择上调闸门而不是把必需产物移出包。</p>
     */
    static final long MAX_UNZIPPED_BYTES = 512L * 1024 * 1024;

    /** 解压后允许的最大条目数：防"百万个空文件"型的目录炸弹。 */
    static final int MAX_UNZIPPED_ENTRIES = 4096;

    /** 单个条目上限：driver-bundle 约 218 MiB，256 MiB 既能容纳它也能挡住异常大条目。 */
    static final long MAX_ENTRY_BYTES = 256L * 1024 * 1024;

    private McpFiles() {
    }

    public static void atomicWrite(Path file, String content) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        //  路径里任何一段是符号链接都拒绝：先 createDirectories 再 rename 会顺着链接写到目标目录外，
        //  原子替换本身挡不住"父目录被换掉"这一类越界。
        requireNoSymlink(target);
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = parent == null ? target.resolveSibling(target.getFileName() + ".tmp")
                : parent.resolve(target.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
        try {
            //  先 force 再 rename：只 rename 不 force，掉电后可能留下"名字有了、内容空了"的文件
            //  （收据/current 指针都靠这个方法写，空文件比没有文件更难诊断）。
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(temp,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    //  write 不保证一次写完：返回后可能还有剩余，写尽再 force。
                    channel.write(buffer);
                }
                channel.force(true);
            }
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
        return unzip(archive, target, MAX_ENTRY_BYTES, MAX_UNZIPPED_BYTES);
    }

    /** 显式上限版本供契约测试把体积闸门缩到可用大小，生产路径只走默认值。 */
    static int unzip(Path archive, Path target, long maxEntryBytes, long maxUnzippedBytes)
            throws IOException {
        if (maxEntryBytes <= 0 || maxUnzippedBytes <= 0) {
            throw McpDistributionException.input("unzip limits must be positive");
        }
        requireNoSymlink(target);
        Files.createDirectories(target);
        int count = 0;
        int seen = 0;
        long total = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++seen > MAX_UNZIPPED_ENTRIES) {
                    throw McpDistributionException.input("archive contains more than "
                            + MAX_UNZIPPED_ENTRIES + " entries");
                }
                Path resolved = safeResolve(target, entry.getName());
                requireNoSymlink(resolved);
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                    continue;
                }
                //  声明大小先挡一道：离谱的 size 不必等到真写完才发现。
                if (entry.getSize() > maxEntryBytes) {
                    throw McpDistributionException.input("archive entry exceeds "
                            + (maxEntryBytes / (1024 * 1024)) + " MiB: " + entry.getName());
                }
                //  声明大小也要累加预检：不让明显会超总量的条目先落一份空壳再失败。
                if (total + Math.max(entry.getSize(), 0) > maxUnzippedBytes) {
                    throw McpDistributionException.input("archive expands beyond "
                            + (maxUnzippedBytes / (1024 * 1024)) + " MiB");
                }
                Path parent = resolved.getParent();
                if (parent != null) {
                    requireNoSymlink(parent);
                    Files.createDirectories(parent);
                }
                try (var input = zip.getInputStream(entry);
                     var output = Files.newOutputStream(resolved)) {
                    //  按实际字节数记账：ZIP 头里的 size 可以是假的，流里的才是真的。
                    total += copyBounded(input, output, entry.getName(), maxEntryBytes);
                }
                if (total > maxUnzippedBytes) {
                    throw McpDistributionException.input("archive expands beyond "
                            + (maxUnzippedBytes / (1024 * 1024)) + " MiB");
                }
                //  返回值沿用"落盘的文件数"口径（目录不计数），调用方的日志/回执按它展示。
                count++;
            }
        }
        return count;
    }

    /** 边拷边数：既守住单条目上限，也顺手挡住"声明很小、实际很大"的谎言。 */
    private static long copyBounded(java.io.InputStream input, java.io.OutputStream output,
                                    String name, long limit) throws IOException {
        byte[] buffer = new byte[8192];
        long written = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            written += read;
            if (written > limit) {
                throw McpDistributionException.input("archive entry expands beyond "
                        + (limit / (1024 * 1024)) + " MiB: " + name);
            }
            output.write(buffer, 0, read);
        }
        return written;
    }

    /** 受管路径的任何一段都不允许是符号链接；不跟随链接做存在性判断。 */
    public static void requireNoSymlink(Path path) throws IOException {
        if (path == null) {
            throw McpDistributionException.input("managed path must not be null");
        }
        Path absolute = path.toAbsolutePath().normalize();
        Path root = absolute.getRoot();
        Path current = root == null ? Path.of("") : root;
        for (Path segment : absolute) {
            if (segment.equals(root)) {
                continue;
            }
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw McpDistributionException.input("managed path must not contain a symbolic link: " + current);
            }
        }
    }

    /** 不跟随符号链接的 regular-file 判断：链接文件既不是普通文件，也不该被读/覆盖。 */
    public static boolean safeIsRegularFile(Path path) {
        return path != null && !Files.isSymbolicLink(path)
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    /** 不跟随符号链接的 directory 判断：链接目录不能被当成受管目录遍历或删除。 */
    public static boolean safeIsDirectory(Path path) {
        return path != null && !Files.isSymbolicLink(path)
                && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path safeResolve(Path root, String name) {
        Path relative = Path.of(name.replace('/', java.io.File.separatorChar)).normalize();
        if (relative.getRoot() != null || relative.startsWith("..")) {
            throw McpDistributionException.input("archive contains an illegal path: " + name);
        }
        return root.resolve(relative).normalize();
    }
}
