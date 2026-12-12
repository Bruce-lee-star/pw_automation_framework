package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpChecksums;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpVersion;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpApprovalKeys;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** {@code pw mcp init}：生成最小配置并安全合并 IDE 配置。 */
public final class McpInitOperation {

    private static final String CONFIG_RELATIVE = ".pw-mcp/config.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpInitOperation() {
    }

    /** 初始化配置。 */
    public static int init(McpRequest request, PrintStream out) throws IOException {
        if (!"vscode".equalsIgnoreCase(request.ide())) {
            throw McpDistributionException.usage("当前只支持 --ide vscode，实际：" + request.ide());
        }
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        String version = resolveVersion(request, paths);
        String checksum = resolveChecksum(request, paths, version);
        McpProjectConfig desired = McpProjectConfig.template(version, checksum);
        Path configPath = request.repoRoot().resolve(CONFIG_RELATIVE);
        Path idePath = request.repoRoot().resolve(McpConfig.IDE_CONFIG_RELATIVE);

        boolean configDrift = Files.isRegularFile(configPath)
                && !desired.equals(McpProjectConfig.parse(configPath));
        if (configDrift && !request.force()) {
            throw McpDistributionException.conflict(CONFIG_RELATIVE + " 与框架模板不同，需 --force 恢复");
        }
        rejectLegacyIdeEntry(idePath, request.force());
        Path keyFile = McpGovernanceConfig.defaultSigningKeyFile();
        String keyState = McpApprovalKeys.ensure(keyFile);

        if (configDrift || Files.notExists(configPath)) {
            desired.write(configPath);
        }
        McpIdeConfigEditor.MergeResult merge =
                McpIdeConfigEditor.merge(idePath, CONFIG_RELATIVE, request.force());
        out.println("MCP 配置已就绪：" + configPath);
        out.println("版本=" + version + ", checksum=" + checksum);
        out.println("IDE 配置：" + McpConfig.IDE_CONFIG_RELATIVE + " — " + merge.detail());
        out.println("审批密钥：" + keyFile + "（" + ("created".equals(keyState) ? "已生成" : "已存在") + "，内容不打印）");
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

    private static void rejectLegacyIdeEntry(Path idePath, boolean force) throws IOException {
        if (!Files.isRegularFile(idePath)) {
            return;
        }
        JsonNode node = MAPPER.readTree(Files.readString(idePath, StandardCharsets.UTF_8));
        JsonNode pw = node == null ? null : node.path("mcpServers").get(McpIdeConfigEditor.SERVER_KEY);
        boolean stable = McpIdeConfigEditor.isStable(pw, CONFIG_RELATIVE)
                || McpIdeConfigEditor.isStable(pw, McpIdeConfigEditor.WORKSPACE_PREFIX + CONFIG_RELATIVE);
        if (!stable && !force) {
            throw McpDistributionException.conflict(
                    McpConfig.IDE_CONFIG_RELATIVE + " 的 mcpServers.pw 不是稳定入口，需 --force");
        }
    }
}
