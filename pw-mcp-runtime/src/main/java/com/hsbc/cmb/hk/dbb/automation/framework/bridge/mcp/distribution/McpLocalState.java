package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** 用户级版本安装、回执与当前版本指针；不包含 IDE 配置改写。 */
public final class McpLocalState {

    private static final Logger LOG = LoggerFactory.getLogger(McpLocalState.class);

    private McpLocalState() {
    }

    /** 安装归档，返回安装回执；安装状态写入受用户级锁保护。 */
    public static McpInstallReceipt install(McpDistributionPaths paths, Path archive,
                                            String requestedVersion, String expectedArchiveSha,
                                            boolean force, boolean setCurrent) throws IOException {
        return McpLocks.withLock(paths.lockFile(), () -> installInternal(
                paths, archive, requestedVersion, expectedArchiveSha, force, setCurrent));
    }

    private static McpInstallReceipt installInternal(McpDistributionPaths paths, Path archive,
                                                     String requestedVersion,
                                                     String expectedArchiveSha, boolean force,
                                                     boolean setCurrent) throws IOException {
        if (archive == null || !Files.isRegularFile(archive)) {
            throw McpDistributionException.input("distribution does not exist: " + archive);
        }
        String archiveSha = McpChecksums.sha256(archive);
        if (expectedArchiveSha != null && !expectedArchiveSha.isBlank()) {
            McpChecksums.verifyArchive(archive, expectedArchiveSha);
        }

        Files.createDirectories(paths.cache());
        Path temp = paths.cache().resolve("install-" + UUID.randomUUID());
        Files.createDirectories(temp);
        try {
            McpFiles.unzip(archive, temp);
            McpChecksums.verifyTree(temp, temp.resolve("SHA256SUMS"));
            //  SHA256SUMS 与 manifest 同包，只能证明自洽；签名才是包外信任锚。
            McpManifestSignatures.verify(temp);

            McpArtifactManifest manifest = McpArtifactManifest.parse(temp.resolve("manifest.json"));
            McpClasspath.validate(temp, manifest);
            String version = McpVersion.validate(manifest.version());
            if (requestedVersion != null && !requestedVersion.isBlank()
                    && !requestedVersion.equals(version)) {
                throw McpDistributionException.input("requested version does not match the distribution: requested="
                        + requestedVersion + ", manifest=" + version);
            }
            Path target = paths.versionDir(version);
            if (Files.exists(target) && !force) {
                throw McpDistributionException.conflict("version already installed; use --force to overwrite: " + version);
            }
            if (Files.exists(target)) {
                deleteRecursively(target);
            }
            McpFiles.move(temp, target);
            McpLauncherArgs.write(target);

            String manifestSha = McpChecksums.sha256(target.resolve("manifest.json"));
            McpInstallReceipt receipt = McpInstallReceipt.create(version, archive.toAbsolutePath().normalize().toString(),
                    "sha256:" + archiveSha, "sha256:" + manifestSha, manifest.configSchemaVersion());
            McpInstallReceipt.write(paths.receiptFile(version), receipt);
            installShims(paths, target, manifest);

            if (setCurrent) {
                use(paths, version);
            }
            return receipt;
        } finally {
            try {
                deleteRecursively(temp);
            } catch (IOException cleanupFailure) {
                //  清理失败不覆盖安装失败的主因；残留由下次安装继续使用唯一目录名隔离。
                LOG.warn("Could not clean temporary install directory {}: {}", temp,
                        cleanupFailure.getMessage());
            }
        }
    }

    /** 切换当前版本；只更新跨平台的 current.version 指针。 */
    public static void use(McpDistributionPaths paths, String version) throws IOException {
        McpLocks.withLock(paths.lockFile(), () -> {
            String validated = McpVersion.validate(version);
            ensureInstalled(paths, validated);
            McpFiles.atomicWrite(paths.currentVersionFile(), validated + "\n");
            return null;
        });
    }

    /** 读取当前版本；未设置时给出明确指引。 */
    public static String currentVersion(McpDistributionPaths paths) throws IOException {
        if (!Files.isRegularFile(paths.currentVersionFile())) {
            throw McpDistributionException.environment("no current version set; run pw mcp use <version> first");
        }
        String raw = Files.readString(paths.currentVersionFile(), java.nio.charset.StandardCharsets.UTF_8).trim();
        return McpVersion.validate(raw);
    }

    /** 已安装版本列表（按版本号排序）。 */
    public static List<String> installedVersions(McpDistributionPaths paths) throws IOException {
        List<String> versions = new ArrayList<>();
        if (!Files.isDirectory(paths.receipts())) {
            return versions;
        }
        try (Stream<Path> files = Files.list(paths.receipts())) {
            files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .forEach(path -> versions.add(McpInstallReceipt.readQuietly(path)));
        }
        versions.removeIf(String::isBlank);
        versions.sort(Comparator.naturalOrder());
        return versions;
    }

    /** 读取回执。 */
    public static McpInstallReceipt receipt(McpDistributionPaths paths, String version) throws IOException {
        ensureInstalled(paths, version);
        return McpInstallReceipt.read(paths.receiptFile(version));
    }

    /** 确认版本目录与回执都存在。 */
    public static void ensureInstalled(McpDistributionPaths paths, String version) throws IOException {
        String validated = McpVersion.validate(version);
        if (!Files.isDirectory(paths.versionDir(validated))
                || !Files.isRegularFile(paths.receiptFile(validated))) {
            throw McpDistributionException.environment("version not installed or receipt missing: " + validated);
        }
    }

    private static void installShims(McpDistributionPaths paths, Path target,
                                     McpArtifactManifest manifest) throws IOException {
        Files.createDirectories(paths.bin());
        copyShim(target.resolve(manifest.launchers().get("posix")), paths.shimPosix());
        copyShim(target.resolve(manifest.launchers().get("windows")), paths.shimWindows());
    }

    private static void copyShim(Path source, Path target) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw McpDistributionException.input("distribution is missing a launcher: " + source);
        }
        Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        target.toFile().setExecutable(true, false);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }
}
