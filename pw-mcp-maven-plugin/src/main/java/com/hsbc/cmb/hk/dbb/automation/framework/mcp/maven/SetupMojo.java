package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpChecksums;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLauncher;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpApprovalKeys;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.apache.maven.plugin.MojoExecutionException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** {@code pw-mcp:setup}：业务仓只声明插件，即可完成版本安装与 IDE 接入。 */
public final class SetupMojo extends AbstractMcpMojo {

    /** 外部信任锚：业务仓显式声明的分发包 SHA-256；禁止从待安装 zip 自算。 */
    protected String expectedSha256;

    /** 写 {@code pw-mcp}（依赖 PATH）而不是本机 shim 绝对路径；默认关，以便免配环境变量。 */
    protected boolean portable;

    /** 是否覆盖客户端配置里已有的非托管 pw 条目；默认拒绝，避免悄悄改掉用户入口。 */
    protected boolean force;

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
            Path configPath = McpProjectHome.configFile(root);
            boolean configExists = Files.isRegularFile(configPath);
            McpProjectConfig config = configExists
                    ? McpProjectConfig.parse(configPath)
                    : McpProjectConfig.template(version, checksum);
            McpProjectConfig desired = config.withVersion(version, checksum);
            if (configExists) {
                McpProjectConfig.writeVersionAndChecksum(configPath, desired);
            } else {
                desired.write(configPath);
            }
            //  复用本地缓存也必须验签：回执 checksum 相同不代表 versions/<v> 内文件未被改动。
            McpLauncher.verifyDistribution(paths, desired);

            Path clientConfig = McpProjectHome.clientConfigFile(root);
            McpIdeConfigEditor.merge(clientConfig, configPath.toString(), force, portable);
            String keyState = McpApprovalKeys.ensure(McpGovernanceConfig.defaultSigningKeyFile());

            getLog().info("MCP server is ready: " + version);
            getLog().info("  config: " + configPath);
            getLog().info("  client: " + clientConfig);
            getLog().info("  checksum: " + checksum);
            getLog().info("  approval key: " + keyState);
        } catch (IOException | McpDistributionException e) {
            throw new MojoExecutionException("pw-mcp:setup failed: " + e.getMessage(), e);
        }
    }

    /** 规范化外部校验值；空值直接拒绝，避免形成“从制品自算再写回业务仓”的循环。 */
    protected String resolvedChecksum() throws MojoExecutionException {
        String raw = expectedSha256 == null ? "" : expectedSha256.trim();
        if (raw.isEmpty()) {
            throw new MojoExecutionException(
                    "configure <expectedSha256> or -Dpw.mcp.expectedSha256 explicitly;"
                            + " a checksum computed from the distribution itself is not accepted");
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
                getLog().info("MCP server " + version + " is already installed; reusing local cache");
                return;
            }
        }
        McpLocalState.install(paths, zip, version, checksum, true, true);
        getLog().info("MCP server installed: " + version);
    }
}
