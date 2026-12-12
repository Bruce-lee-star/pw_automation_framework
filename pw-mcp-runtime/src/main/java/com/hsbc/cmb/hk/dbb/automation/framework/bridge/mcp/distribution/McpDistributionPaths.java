package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.nio.file.Path;

/** 用户级版本化安装布局：{@code <runtimeHome>/mcp/}。 */
public record McpDistributionPaths(Path home) {

    /** 默认根目录：沿用运行时 home 的单一解析规则（PW_HOME / -Dpw.home）。 */
    public static McpDistributionPaths defaultPaths() {
        return new McpDistributionPaths(McpGovernanceConfig.runtimeHome().resolve("mcp"));
    }

    /** 显式根目录（测试或隔离环境）。 */
    public static McpDistributionPaths of(Path home) {
        return new McpDistributionPaths(home.toAbsolutePath().normalize());
    }

    /** 稳定 shim 目录。 */
    public Path bin() {
        return home.resolve("bin");
    }

    /** POSIX shim。 */
    public Path shimPosix() {
        return bin().resolve("pw-mcp");
    }

    /** Windows shim。 */
    public Path shimWindows() {
        return bin().resolve("pw-mcp.cmd");
    }

    /** 版本目录根。 */
    public Path versions() {
        return home.resolve("versions");
    }

    /** 指定版本的安装目录。 */
    public Path versionDir(String version) {
        return versions().resolve(McpVersion.validate(version));
    }

    /** 指定版本的 jar 目录。 */
    public Path libDir(String version) {
        return versionDir(version).resolve("lib");
    }

    /** 下载/解压缓存。 */
    public Path cache() {
        return home.resolve("cache");
    }

    /** 安装回执目录。 */
    public Path receipts() {
        return home.resolve("receipts");
    }

    /** 指定版本的安装回执。 */
    public Path receiptFile(String version) {
        return receipts().resolve(McpVersion.validate(version) + ".json");
    }

    /** 跨平台的当前版本指针。 */
    public Path currentVersionFile() {
        return home.resolve("current.version");
    }

    /** 并发安装/切换锁。 */
    public Path lockFile() {
        return home.resolve("locks").resolve("mcp.lock");
    }
}
