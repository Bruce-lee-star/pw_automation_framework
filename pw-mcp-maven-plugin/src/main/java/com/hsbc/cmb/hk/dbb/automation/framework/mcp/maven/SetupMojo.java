package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpChecksums;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpApprovalKeys;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.apache.maven.plugin.MojoExecutionException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** {@code pw-mcp:setup}：业务仓只声明插件，即可完成版本安装与 IDE 接入。 */
public final class SetupMojo extends AbstractMcpMojo {

    private static final String CONFIG_RELATIVE = ".pw-mcp/config.json";
    private static final String IDE_RELATIVE = ".vscode/mcp.json";

    /** 外部信任锚：业务仓显式声明的分发包 SHA-256；禁止从待安装 zip 自算。 */
    protected String expectedSha256;

    @Override
    public void execute() throws MojoExecutionException {
        try {
            Path zip = resolveDistribution();
            String version = resolvedVersion();
            String checksum = resolvedChecksum();
            McpChecksums.verifyArchive(zip, checksum);
            McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
            installIfNeeded(paths, zip, version, checksum);

            Path root = projectRoot();
            Path configPath = root.resolve(CONFIG_RELATIVE);
            McpProjectConfig config = Files.isRegularFile(configPath)
                    ? McpProjectConfig.parse(configPath)
                    : McpProjectConfig.template(version, checksum);
            config.withVersion(version, checksum).write(configPath);

            McpIdeConfigEditor.merge(root.resolve(IDE_RELATIVE), CONFIG_RELATIVE, true);
            String keyState = McpApprovalKeys.ensure(McpGovernanceConfig.defaultSigningKeyFile());

            getLog().info("MCP Server 已就绪：" + version);
            getLog().info("  配置：" + configPath);
            getLog().info("  IDE ：" + root.resolve(IDE_RELATIVE));
            getLog().info("  校验值：" + checksum);
            getLog().info("  审批密钥：" + keyState);
        } catch (IOException | McpDistributionException e) {
            throw new MojoExecutionException("pw-mcp:setup 失败：" + e.getMessage(), e);
        }
    }

    /** 规范化外部校验值；空值直接拒绝，避免形成“从制品自算再写回业务仓”的循环。 */
    protected String resolvedChecksum() throws MojoExecutionException {
        String raw = expectedSha256 == null ? "" : expectedSha256.trim();
        if (raw.isEmpty()) {
            throw new MojoExecutionException(
                    "必须显式配置 <expectedSha256> 或 -Dpw.mcp.expectedSha256；"
                            + "禁止使用从分发包自算的校验值");
        }
        String normalized = raw.startsWith("sha256:") ? raw : "sha256:" + raw;
        return "sha256:" + McpChecksums.parse(normalized);
    }

    private void installIfNeeded(McpDistributionPaths paths, Path zip, String version, String checksum)
            throws IOException {
        Path manifest = paths.versionDir(version).resolve("manifest.json");
        if (Files.isRegularFile(manifest) && Files.isRegularFile(paths.receiptFile(version))) {
            McpInstallReceipt receipt = McpInstallReceipt.read(paths.receiptFile(version));
            if (McpChecksums.same(checksum, receipt.archiveSha256())) {
                McpLocalState.use(paths, version);
                getLog().info("MCP Server " + version + " 已安装，复用本地缓存");
                return;
            }
        }
        McpLocalState.install(paths, zip, version, checksum, true, true);
        getLog().info("MCP Server 已安装：" + version);
    }
}
