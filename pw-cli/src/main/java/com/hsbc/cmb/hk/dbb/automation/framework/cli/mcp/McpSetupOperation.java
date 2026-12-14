package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;

/**
 * {@code pw mcp setup}：把「装包 → 切版本 → 写配置 → 写 IDE 入口 → 自检」合成一条命令。
 *
 * <p>它只是编排既有四个操作，不新增任何校验逻辑：任一步失败立即停下并透传该步退出码，
 * 避免出现「装了一半却报告成功」的中间态。</p>
 */
public final class McpSetupOperation {

    /** 冷启动握手超时：首次加载全部 jar 明显慢于常驻进程。 */
    private static final int COLD_START_TIMEOUT_MS = 60_000;

    private McpSetupOperation() {
    }

    /** 一条命令完成业务仓接入。 */
    public static int setup(McpRequest request, PrintStream out, PrintStream err) throws IOException {
        if (request.from() != null) {
            out.println("== Install distribution ==");
            McpRequest install = copy(request, "install", request.version(), request.from(),
                    true, true);
            int code = McpInstallOperation.install(install, out);
            if (code != PwCli.EXIT_OK) {
                return code;
            }
        } else {
            String version = resolveVersion(request);
            out.println("== Switch to version " + version + " ==");
            McpRequest use = copy(request, "use", version, null, request.force(), true);
            int code = McpUseOperation.use(use, out);
            if (code != PwCli.EXIT_OK) {
                return code;
            }
        }

        out.println("== Generate config and client definition ==");
        int initCode = McpInitOperation.init(request, out);
        if (initCode != PwCli.EXIT_OK) {
            return initCode;
        }
        out.println("== Doctor ==");
        return McpDoctorOperation.doctor(doctorRequest(request), out, err);
    }

    /**
     * 自检用更长的握手超时：首次启动要冷加载 65 个 jar，10 秒默认值会把「正常但慢」判成失败。
     *
     * <p>用户显式给了更大的 {@code --timeout} 时尊重用户值。</p>
     */
    private static McpRequest doctorRequest(McpRequest request) {
        int timeout = Math.max(request.timeoutMs(), COLD_START_TIMEOUT_MS);
        return new McpRequest("doctor", request.repoRoot(), null, null, null, null,
                request.force(), false, false, request.portable(), request.ide(),
                request.config(), null, timeout, request.format());
    }

    private static String resolveVersion(McpRequest request) throws IOException {
        if (request.version() != null && !request.version().isBlank()) {
            return request.version().trim();
        }
        try {
            return McpLocalState.currentVersion(McpDistributionPaths.defaultPaths());
        } catch (IOException | RuntimeException e) {
            throw McpDistributionException.environment(
                    "no installed version found: run 'pw mcp install <version> --from <zip>' or 'pw mcp setup <version> --from <zip>'");
        }
    }

    private static McpRequest copy(McpRequest source, String operation, String version, java.nio.file.Path from,
                                   boolean force, boolean setCurrent) {
        return new McpRequest(operation, source.repoRoot(), version, from,
                source.expectedSha256(), source.checksum(), force, setCurrent, source.localOnly(),
                source.portable(), source.ide(), source.config(), source.origin(), source.timeoutMs(), source.format());
    }
}