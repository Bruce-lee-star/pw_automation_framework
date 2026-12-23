package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;

import java.io.PrintStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 显式在途复位（{@code pw/inflight/reset}）的决策与响应帧。
 *
 * <p>复位会放弃卡死的 worker、换新一代执行器，并可能永久禁用浏览器工具；
 * 这些后果必须一次性说清楚，所以响应帧同时报告 {@code reset}、{@code inFlight}、
 * {@code browserPoisoned} 与 {@code capabilityDowngraded}，避免客户端把能力降级误读成可恢复故障。</p>
 */
final class McpReset {

    /** 复位入口自身的名字：没有可放弃的调用时，用它作为审计里的 tool 字段。 */
    static final String RESET_TOOL_NAME = "pw/inflight/reset";

    /** 复位次数上限：超过就不再复位，要求重启服务。 */
    private static final int MAX_INFLIGHT_RESETS = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpReset() {
    }

    /**
     * 显式复位在途状态：放弃卡死的 worker、换一个新的单线程执行器，并把浏览器侧置毒。
     *
     * <p>没有这个入口时，worker 若永不返回，{@code inFlight} 会让之后每次调用都立即失败，
     * 只能重启桥。复位后旧线程仍是 daemon，它的迟到结果照常写审计（标 {@code lateCompletion}），
     * 但不再占用后续调用的执行位。</p>
     *
     * <p><b>置毒的原因</b>：被放弃的 worker 仍可能握着同一个 Playwright page，而新 worker 拿到的是
     * 同一个 {@link BrowserToolAdapter}。两个线程同时驱动一个页面会让快照缓存与 ref 索引失效——
     * 这正是"单线程串行"这个前提要防的事。因此复位后浏览器工具一律拒绝，直到服务重启；
     * 文本类工具（prompt / check / analyze / verify）不受影响，仍可继续用。</p>
     *
     * <p>复位次数有上限：每次复位都会遗弃一个仍握着浏览器会话的 daemon 线程，
     * 反复复位等于一边泄漏会话一边让状态更乱。</p>
     */
    static JsonNode resetInFlight(JsonNode request, McpStdioServer.InFlight inFlight,
                                  ToolWorkerPool pool,
                                  BrowserToolAdapter browserAdapter,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  AtomicInteger resets, McpMetrics metrics, PrintStream err) {
        return resetInFlight(request, inFlight, pool, browserAdapter, governance, context,
                resets, metrics, err, new AtomicBoolean());
    }

    /**
     * 与上面同义，但把“是否真的认领到在途调用”回传调用方。
     *
     * <p>响应帧里的 {@code reset} 只有在请求带 id 时才存在；取消/复位作为通知处理时仍必须
     * 让调用方知道有没有放弃调用，不能靠解析响应帧猜。</p>
     */
    static JsonNode resetInFlight(JsonNode request, McpStdioServer.InFlight inFlight,
                                  ToolWorkerPool pool,
                                  BrowserToolAdapter browserAdapter,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  AtomicInteger resets, McpMetrics metrics, PrintStream err,
                                  AtomicBoolean claimedOut) {
        //  空转复位必须是纯查询：没有在途调用就没有“被放弃的 worker”，置毒只会让浏览器侧白白报废。
        if (!inFlight.busy()) {
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false, false,
                    "nothing in flight; no state changed (reset only abandons a running call)");
        }
        if (resets.get() >= MAX_INFLIGHT_RESETS) {
            McpProtocol.diagWarn(err, "[mcp][warn] in-flight reset refused: the limit of " + MAX_INFLIGHT_RESETS
                    + " resets per process is reached");
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false, false,
                    "reset limit reached; restart the bridge instead");
        }
        //  认领结局是复位的唯一线性化点：抢不到说明 worker 已先完成，页面有效，这次复位什么都没放弃。
        McpStdioServer.Call claimed = inFlight.claimReset();
        if (claimed == null) {
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false, false,
                    "the in-flight call already completed; no state changed");
        }
        boolean wasPoisoned = browserAdapter.isPoisoned();
        claimedOut.set(true);
        int count = resets.incrementAndGet();
        String abandonedTool = claimed.tool();
        //  只有被放弃的调用可能正握着"交互 page"时才需要置毒：prompt/check 这类纯文本调用
        //  没有浏览器会话，run_plan 跑在独立 plan 靶场（换代即可，迟到的 worker 由它自己
        //  做 plan 定向收口），两者都不该置毒交互面——误置毒会让整个桥只剩重启一条路。
        boolean browserTool = McpToolCatalog.isInteractiveBrowserTool(abandonedTool);
        try {
            pool.nextGeneration();
            metrics.reset();
            if (browserTool) {
                browserAdapter.poison("browser tools are disabled after an in-flight reset;"
                        + " the previous worker may still drive this page — restart the bridge");
            }
            boolean capabilityDowngraded = !wasPoisoned && browserTool && browserAdapter.isPoisoned();
            auditReset(governance, context, abandonedTool, claimed.requestId(), count,
                    browserAdapter.isPoisoned(), capabilityDowngraded, err);
            McpProtocol.diagInfo(err, "[mcp][info] in-flight tool call (" + abandonedTool + ") reset on request;"
                    + " the previous worker was abandoned (its late result will still be audited);"
                    + (browserAdapter.isPoisoned() ? " browser tools are now disabled until restart"
                            : " browser tools remain available"));
        } catch (RuntimeException e) {
            //  防御性上限/换代失败不能把分发循环打死；只有浏览器调用才需要保住置毒现场。
            if (browserTool) {
                browserAdapter.poison("in-flight reset claimed the call but worker rotation failed: " + e);
            }
            McpProtocol.diagError(err, "[mcp][error] in-flight reset could not rotate the worker: " + e);
        }
        //  list_changed 不在这里逐点发送：分发循环用工具面指纹统一比对，覆盖所有置毒路径。
        boolean browserPoisoned = browserAdapter.isPoisoned();
        boolean capabilityDowngraded = !wasPoisoned && browserTool && browserPoisoned;
        return resetFrame(request, inFlight, browserAdapter, count, true, capabilityDowngraded,
                "previous worker abandoned;"
                + (browserPoisoned
                        ? " browser tools disabled; reopen the page after restarting the bridge"
                        : " browser tools remain available")
                + "; late results are still audited");
    }

    /**
     * 复位响应帧：字段含义必须一致。
     *
     * <p>{@code reset} 表示“确实放弃了一个在途调用”，不是“当前没有在途调用”——两者在空闲复位时
     * 会给出互相矛盾的结论（reset=true 但什么都没做）。</p>
     */
    private static JsonNode resetFrame(JsonNode request, McpStdioServer.InFlight inFlight,
                                       BrowserToolAdapter browserAdapter, int resets,
                                       boolean abandoned, boolean capabilityDowngraded, String note) {
        if (!request.hasNonNull("id")) {
            return null;
        }
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", request.get("id"));
        ObjectNode result = frame.putObject("result");
        result.put("reset", abandoned);
        result.put("inFlight", inFlight.busy());
        result.put("browserPoisoned", browserAdapter.isPoisoned());
        //  这是一个"能力破坏"入口：复位一旦置毒，浏览器工具直到重启都不可用。
        //  只报 browserPoisoned 让调用方以为"重开页面即可"；把结论单列出来，
        //  任何不读 note 的客户端也能一眼看出这次调用永久改变了工具面。
        //  capabilityDowngraded 只表示"本次复位"造成的降级：对已经置毒的浏览器面
        //  再复位文本调用时不能把历史降级算到这次头上。
        result.put("capabilityDowngraded", capabilityDowngraded);
        result.put("resets", resets);
        result.put("resetLimit", MAX_INFLIGHT_RESETS);
        result.put("note", note);
        return frame;
    }

    /**
     * 复位审计：一次复位改变的是“桥的能力集”（浏览器工具被永久禁用），必须留痕。
     *
     * <p>只记“被放弃的调用”不够：事后排查看到一堆工具失败，却找不到是哪一次复位造成的。
     * 因此这里既记录被放弃的工具，也记录复位本身与置毒结果。</p>
     */
    private static void auditReset(AgentGovernanceHarness governance, GovernanceContext context,
                                   String abandonedTool, String rpcId, int resets,
                                   boolean browserPoisoned, boolean capabilityDowngraded,
                                   PrintStream err) {
        boolean abandoned = abandonedTool != null && !abandonedTool.isBlank();
        String tool = abandoned ? abandonedTool : RESET_TOOL_NAME;
        String disposition = capabilityDowngraded
                ? "browser tools disabled by reset until restart"
                : (browserPoisoned
                        ? "browser tools were already disabled before this reset;"
                                + " text tools unaffected"
                        : "browser tools remain available; text tools unaffected");
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), tool,
                    "mcp-server", ToolRiskCatalog.riskOf(tool),
                    GovernanceAction.RESET,
                    "in-flight call abandoned by pw/inflight/reset; " + disposition,
                    "", false, disposition, 0, 0, 0L, "", "",
                    McpStdioServer.withCallIdentity(Map.of("reset", "true",
                            "resets", String.valueOf(resets),
                            "browserPoisoned", String.valueOf(browserPoisoned),
                            "capabilityDowngraded", String.valueOf(capabilityDowngraded),
                            "abandoned", String.valueOf(abandoned)), rpcId)));
        } catch (RuntimeException e) {
            McpProtocol.diagError("audit write failed for reset event: " + e);
            if (err != null) {
                McpProtocol.diagError(err, "audit write failed for reset event: " + e);
            }
        }
    }
}
