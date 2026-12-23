package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpChecksums;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpVersion;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpApprovalKeys;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** {@code pw mcp init}：生成最小配置并安全合并 IDE 配置。 */
public final class McpInitOperation {

    /** 与 McpIdeConfigEditor.merge 共用的遗留稳定入口，预检与合并必须同一口径。 */
    private static final List<String> MIGRATABLE_CONFIG_RELATIVES =
            List.of(McpIdeConfigEditor.LEGACY_CONFIG_RELATIVE);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 同 JVM 内把"选名 + 占位 + 复制"串起来；跨进程仍由 createFile 的 CREATE_NEW 语义互斥。 */
    private static final Object BACKUP_LOCK = new Object();

    private McpInitOperation() {
    }

    /** 初始化配置；{@code --ide none} 只生成配置，不碰任何客户端的配置文件。 */
    public static int init(McpRequest request, PrintStream out) throws IOException {
        String ide = request.ide() == null ? "vscode" : request.ide().trim().toLowerCase(java.util.Locale.ROOT);
        boolean noIde = "none".equals(ide);
        if (!"vscode".equals(ide) && !noIde) {
            throw McpDistributionException.usage("--ide accepts vscode or none, got: " + request.ide());
        }
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        String version = resolveVersion(request, paths);
        String checksum = resolveChecksum(request, paths, version);
        McpProjectConfig desired = McpProjectConfig.template(version, checksum);
        Path configPath = McpProjectHome.configFile(request.repoRoot());
        String configArg = configPath.toAbsolutePath().normalize().toString();
        Path idePath = McpProjectHome.clientConfigFile(request.repoRoot());

        // A new package changes version and checksum. That alone is not an edit by the operator, so it
        // must not require --force; otherwise every repack makes people remember a flag. Only a real
        // change to the settings (principal, origins, aliases, ...) needs a reset.
        boolean writeConfig = Files.notExists(configPath);
        boolean resetRequired = false;
        if (!writeConfig) {
            McpProjectConfig existing = McpProjectConfig.parse(configPath);
            if (!desired.equals(existing)) {
                McpProjectConfig adopted = existing.withVersion(version, checksum);
                if (desired.equals(adopted)) {
                    desired = adopted;
                    writeConfig = true;
                } else {
                    resetRequired = true;
                }
            }
        }
        if (resetRequired && !request.force()) {
            throw McpDistributionException.conflict(configArg + " has settings that differ from the framework template; "
                    + "rerun with --force to reset it, or merge the two by hand");
        }
        //  IDE 侧先做只读校验：合并失败（畸形容器/不稳定 pw）时 config 与审批密钥都不该被动过。
        if (!noIde) {
            rejectLegacyIdeEntry(idePath, configArg, request.force());
        } else {
            validateClientConfig(idePath);
        }
        if (resetRequired) {
            // 重置会覆盖运维设置，必须先留一份可回滚的副本，再把改动逐项说出来。
            McpProjectConfig existing = McpProjectConfig.parse(configPath);
            Path backup = backupOf(configPath);
            McpProjectConfig preserved = desired.withPrincipalOf(existing);
            List<String> changed = preserved.differingFields(existing);
            desired = preserved;
            out.println("WARN  config reset by --force: " + configArg);
            out.println("      previous copy kept at " + backup.getFileName()
                    + "; fields reset to template: " + (changed.isEmpty() ? "(none)" : String.join(", ", changed)));
        }
        if (resetRequired || writeConfig) {
            desired.write(configPath);
        }
        out.println("MCP config ready: " + configPath);
        out.println("version=" + version + ", checksum=" + checksum);
        if (noIde) {
            // One command must leave the client importable: the definition lands in the state home,
            // so the repository stays free of client files and nobody copies output by hand.
            Path written = McpPrintOperation.writeClientDefinition(request, out);
            out.println("Client config: " + written.toAbsolutePath().normalize() + " - import it in your MCP client");
        } else {
            McpIdeConfigEditor.MergeResult merge = McpIdeConfigEditor.merge(
                    idePath, configArg, request.force(), request.portable(), MIGRATABLE_CONFIG_RELATIVES);
            out.println("Client config: " + idePath.toAbsolutePath().normalize() + " - " + merge.detail()
                    + " (entry: " + (request.portable()
                            ? McpIdeConfigEditor.PORTABLE_COMMAND + ", must be on PATH"
                            : McpIdeConfigEditor.defaultShimCommand() + ")"));
        }
        //  审批密钥放到客户端定义写完后再生成，避免 IDE 合并失败时留下半初始化状态。
        Path keyFile = McpGovernanceConfig.defaultSigningKeyFile();
        String keyState = McpApprovalKeys.ensure(keyFile);
        out.println("Approval key: " + keyFile + " (" + ("created".equals(keyState) ? "created" : "already present") + ", contents not printed)");
        out.println("next: pw mcp doctor");
        return PwCli.EXIT_OK;
    }

    private static String resolveVersion(McpRequest request, McpDistributionPaths paths) throws IOException {
        if (request.version() != null && !request.version().isBlank()) {
            return McpVersion.validate(request.version());
        }
        try {
            return McpLocalState.currentVersion(paths);
        } catch (IOException | McpDistributionException e) {
            return PwCli.version();
        }
    }

    private static String resolveChecksum(McpRequest request, McpDistributionPaths paths, String version)
            throws IOException {
        String raw = request.checksum() == null ? "" : request.checksum().trim();
        if (raw.isEmpty()) {
            try {
                return McpInstallReceipt.read(paths.receiptFile(version)).archiveSha256();
            } catch (IOException | RuntimeException e) {
                return McpProjectConfig.CHECKSUM_PLACEHOLDER;
            }
        }
        String normalized = raw.startsWith("sha256:") ? raw : "sha256:" + raw;
        McpChecksums.parse(normalized);
        return normalized;
    }

    /**
     * 原子创建一份不会覆盖旧备份的副本：{@code config.json.bak}，再重置则 {@code config.json.1.bak}。
     *
     * <p>先选名再复制的窗口会让并发 --force 拿到同一个名字并互相覆盖；这里用
     * {@code Files.copy} 的 CREATE_NEW 语义占住名字，成功后副本已经写完整才返回。</p>
     */
    static Path backupOf(Path configPath) throws IOException {
        synchronized (BACKUP_LOCK) {
            Path first = configPath.resolveSibling(configPath.getFileName() + ".bak");
            Path backup = copyIfAbsent(configPath, first);
            if (backup != null) {
                return backup;
            }
            for (int index = 1; index < 1000; index++) {
                Path candidate = configPath.resolveSibling(configPath.getFileName() + "." + index + ".bak");
                backup = copyIfAbsent(configPath, candidate);
                if (backup != null) {
                    return backup;
                }
            }
            throw McpDistributionException.environment("too many config backups next to " + configPath
                    + "; remove the old .bak files before resetting again");
        }
    }

    /** 返回已写好的副本；名字被并发占用时返回 null，让调用方换下一个序号。 */
    private static Path copyIfAbsent(Path configPath, Path candidate) throws IOException {
        try {
            Files.createFile(candidate);
        } catch (FileAlreadyExistsException e) {
            return null;
        }
        //  名字已经由 CREATE_NEW 占住，这里 REPLACE 只覆盖自己刚创建的空文件。
        Files.copy(configPath, candidate, StandardCopyOption.REPLACE_EXISTING);
        return candidate;
    }

    private static void rejectLegacyIdeEntry(Path idePath, String configArg, boolean force) throws IOException {
        if (!Files.isRegularFile(idePath)) {
            return;
        }
        JsonNode node = readClientConfig(idePath);
        JsonNode pw = McpIdeConfigEditor.serverOf(node, McpIdeConfigEditor.SERVER_KEY);
        //  容器缺失或没有 pw 键属于首次新增，交给 merge 完成；只有已存在的 pw 才需要判稳定性。
        if (pw == null) {
            return;
        }
        boolean stable = McpIdeConfigEditor.isStable(pw, configArg)
                || MIGRATABLE_CONFIG_RELATIVES.stream().anyMatch(relative ->
                        McpIdeConfigEditor.isStable(pw, relative)
                                || McpIdeConfigEditor.isStable(pw, McpIdeConfigEditor.WORKSPACE_PREFIX + relative));
        if (!stable && !force) {
            throw McpDistributionException.conflict(
                    idePath.toAbsolutePath().normalize() + " servers.pw is not the stable entry; rerun with --force");
        }
    }

    /** {@code --ide none} 仍会写 <state>/mcp.json；在重置前先确认它的容器不是畸形形态。 */
    private static void validateClientConfig(Path idePath) throws IOException {
        if (!Files.isRegularFile(idePath)) {
            return;
        }
        JsonNode node = readClientConfig(idePath);
        McpIdeConfigEditor.serverOf(node, McpIdeConfigEditor.SERVER_KEY);
    }

    private static JsonNode readClientConfig(Path idePath) throws IOException {
        JsonNode node = MAPPER.readTree(Files.readString(idePath, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input(
                    "client config must be a JSON object: " + idePath.toAbsolutePath().normalize());
        }
        return node;
    }
}
