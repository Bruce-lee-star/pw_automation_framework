package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.SkillCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * {@code pw mcp setup}：把「装包 → 切版本 → 写配置 → 写 IDE 入口 → 自检」合成一条命令。
 *
 * <p>它只是编排既有四个操作，不新增任何校验逻辑：任一步失败立即停下并透传该步退出码，
 * 避免出现「装了一半却报告成功」的中间态。</p>
 */
public final class McpSetupOperation {

    private McpSetupOperation() {
    }

    /** 一条命令完成业务仓接入。 */
    public static int setup(McpRequest request, PrintStream out, PrintStream err) throws IOException {
        McpRequest effective = request;
        if (request.from() != null) {
            out.println("== Install distribution ==");
            McpRequest install = installRequest(request);
            McpInstallReceipt receipt = McpInstallOperation.installReceipt(install, out);
            effective = copy(request, "setup", receipt.version(), request.from(),
                    request.force(), true);
        } else {
            String version = resolveVersion(request);
            out.println("== Switch to version " + version + " ==");
            McpRequest use = copy(request, "use", version, null, request.force(), true);
            int code = McpUseOperation.use(use, out);
            if (code != PwCli.EXIT_OK) {
                return code;
            }
            effective = copy(request, "setup", version, null, request.force(), true);
        }

        out.println("== Generate config and client definition ==");
        int initCode = McpInitOperation.init(effective, out);
        if (initCode != PwCli.EXIT_OK) {
            return initCode;
        }
        out.println("== Skills ==");
        writeSkills(effective, out);
        out.println("== Doctor ==");
        return McpDoctorOperation.doctor(doctorRequest(effective), out, err);
    }

    /**
     * 把随包的能力 Skill 落到 {@code <state>\\skills}。
     *
     * <p>放进状态根而不是业务仓：接入阶段只该动 {@code ~\\.pw}，仓库里多出一个目录就得有人去 review 它。
     * 客户端要自动发现就 {@code pw skill install} 复制进自己的技能目录，要现读就 {@code pw skill show}。</p>
     *
     * <p>写失败不阻断 setup：Skill 是"让模型少走弯路"的增强，缺了它服务端仍然可用；但必须说出来，
     * 否则用户拿到的是一份没有说明书的工具面。</p>
     */
    private static void writeSkills(McpRequest request, PrintStream out) {
        try {
            Path state = McpProjectHome.configFile(request.repoRoot()).getParent();
            if (state == null) {
                out.println("skills: not written (the state root could not be resolved)");
                return;
            }
            Path skills = state.resolve("skills");
            int written = SkillCatalog.materialize(skills);
            out.println("skills: written=" + written + ", total=" + SkillCatalog.NAMES.size() + ", dir=" + skills);
            out.println("read one with: pw skill show " + SkillCatalog.NAMES.get(0));
        } catch (IOException | RuntimeException e) {
            out.println("skills: not written (" + e.getMessage() + "); server still works, run 'pw skill install --dir <path>' later");
        }
    }

    /**
     * 自检用统一的冷启动握手超时：默认与 doctor 共用 60 秒，不再维护第二套口径。
     *
     * <p>用户显式给了更大的 {@code --timeout} 时尊重用户值，并保留来源供诊断输出。</p>
     */
    static McpRequest doctorRequest(McpRequest request) {
        int requested = request.timeoutMs();
        int timeout = Math.max(requested, McpDoctor.DEFAULT_TIMEOUT_MS);
        McpDoctor.TimeoutSource source = timeout > requested
                ? McpDoctor.TimeoutSource.SETUP_MINIMUM
                : request.timeoutSource();
        return new McpRequest("doctor", request.repoRoot(), null, null, null, null,
                request.force(), false, false, request.portable(), request.ide(),
                request.config(), null, timeout, source, request.format());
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

    /**
     * {@code setup --from} 的安装子请求：force 必须沿用用户输入，不能无条件覆盖。
     * 否则不带 {@code --force} 也会把已安装版本静默替换，违背目标冲突语义。
     */
    static McpRequest installRequest(McpRequest request) {
        return copy(request, "install", request.version(), request.from(), request.force(), true);
    }

    private static McpRequest copy(McpRequest source, String operation, String version, java.nio.file.Path from,
                                   boolean force, boolean setCurrent) {
        return new McpRequest(operation, source.repoRoot(), version, from,
                source.expectedSha256(), source.checksum(), force, setCurrent, source.localOnly(),
                source.portable(), source.ide(), source.config(), source.origin(), source.timeoutMs(),
                source.timeoutSource(), source.format());
    }
}