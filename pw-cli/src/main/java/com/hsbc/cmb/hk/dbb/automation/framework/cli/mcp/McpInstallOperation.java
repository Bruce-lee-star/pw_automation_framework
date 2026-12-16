package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;

/** {@code pw mcp install}：只做装配与输出。 */
public final class McpInstallOperation {

    private McpInstallOperation() {
    }

    /** 安装版本化分发包。 */
    public static int install(McpRequest request, PrintStream out) throws IOException {
        installReceipt(request, out);
        return PwCli.EXIT_OK;
    }

    /** 安装并返回回执；版本留空时由 manifest 决定，供 setup 后续步骤复用。 */
    public static McpInstallReceipt installReceipt(McpRequest request, PrintStream out)
            throws IOException {
        if (request.from() == null) {
            throw McpDistributionException.usage("install requires --from <zip>");
        }
        String expected = resolveExpectedSha256(request.expectedSha256(), request.from());
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        McpInstallReceipt receipt = McpLocalState.install(paths, request.from(),
                request.version(), expected, request.force(), request.setCurrent());
        out.println("MCP server installed: " + receipt.version());
        out.println("  archive=" + receipt.archiveSha256());
        out.println("  source=" + receipt.source());
        out.println("  home=" + paths.home());
        if (!request.setCurrent()) {
            out.println("next: pw mcp use " + receipt.version());
        }
        return receipt;
    }

    /**
     * 解析外部校验值：显式参数 > {@code @<file>} > zip 同目录的 {@code <zip>.sha256} 旁路文件。
     *
     * <p>三种来源都是「包外信息」；唯一被禁止的是从待安装 zip 现算——那等于没校验。
     * 发布流水线应当把 {@code .sha256} 与 zip 一起分发，使用者就不必手抄 64 位值。</p>
     */
    static String resolveExpectedSha256(String raw, java.nio.file.Path archive) throws IOException {
        String value = raw == null ? "" : raw.trim();
        if (value.startsWith("@")) {
            value = readChecksumFile(java.nio.file.Path.of(value.substring(1).trim()));
        } else if (value.isEmpty()) {
            value = readChecksumFile(sidecarOf(archive));
        }
        if (value.isBlank()) {
            throw McpDistributionException.usage("install requires --expected-sha256 <sha>; "
                    + "or put the checksum in the sidecar file " + sidecarOf(archive) + " (computing it from the zip is refused)");
        }
        //  旁路文件与 @file 里都是裸十六进制；下游按 sha256:<hex> 约定解析，这里统一补齐前缀。
        String normalized = value.startsWith("sha256:") ? value : "sha256:" + value.trim();
        return "sha256:" + com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution
                .McpChecksums.parse(normalized);
    }

    private static java.nio.file.Path sidecarOf(java.nio.file.Path archive) {
        return archive.resolveSibling(archive.getFileName() + ".sha256");
    }

    private static String readChecksumFile(java.nio.file.Path file)
            throws IOException {
        if (!java.nio.file.Files.isRegularFile(file)) {
            return "";
        }
        String content = java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("[0-9a-fA-F]{64}").matcher(content);
        String hex = null;
        while (matcher.find()) {
            if (hex != null) {
                throw McpDistributionException.input("checksum file contains more than one SHA-256, cannot pick one: " + file);
            }
            hex = matcher.group();
        }
        if (hex == null) {
            throw McpDistributionException.input("checksum file has no 64-hex SHA-256: " + file);
        }
        return hex;
    }
}
