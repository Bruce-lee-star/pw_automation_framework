package com.hsbc.cmb.hk.dbb.automation.framework.agent.browser;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;

/**
 * 浏览器工具宿主端口：把「交互式页面会话」与「批量 StepPlan 执行」收敛为一组能力。
 *
 * <p>本接口位于 pw-core，只依赖既有通道 / 执行契约，<b>不含任何浏览器类型</b>。
 * 真实实现由 pw-web-ui 基于 {@code RouteTestBedHarness} + {@code AgentDriver} 提供，
 * IDE 助手侧的 MCP 桥只消费本接口，因此分析模块不会反向依赖 Web 模块。</p>
 *
 * <p><b>安全边界</b>：目标 URL 的沙箱校验由实现层（隔离靶场）负责，桥侧不自行放行；
 * 本接口不提供任意脚本执行（eval / run-code）能力，动作面收敛在 {@code Command.ActionType} 白名单内。</p>
 */
public interface BrowserToolHost {

    /**
     * 打开一个隔离页面并返回命令通道；实现须先完成目标 URL 的 fail-closed 校验。
     *
     * @throws RuntimeException 目标被拒绝、浏览器不可用或启动失败
     */
    BrowserCommandChannel open(String url);

    /** 释放一次 {@link #open(String)} 得到的通道。 */
    void close(BrowserCommandChannel channel);

    /**
     * 当前打开页面的观测提供方（脱敏、只读）；须在 {@link #open(String)} 之后调用。
     */
    PageObservationProvider observationProvider();

    /**
     * 用真实执行链跑一份 StepPlan（授权执行 + 联动断言），供 MCP 的批量执行工具使用。
     *
     * @param plan      已解析并通过参数治理域校验的计划
     * @param targetUrl 起始页面；实现应在隔离靶场内打开
     */
    StepVerificationResult runPlan(StepPlan plan, String targetUrl);

    /**
     * 标准取消：关闭当前会话但不改变宿主的可用性。
     *
     * <p>默认收口到 {@link #closeAll()}——宿主实现会释放 Playwright 实例与全部通道，
     * 下一次 {@link #open(String)} 可重新创建。与 MCP 的 {@code pw/inflight/reset} 不同，
     * 取消不应把浏览器工具永久置为不可用。</p>
     */
    default void cancelCurrentSession() {
        closeAll();
    }

    /**
     * 定向取消 {@code run_plan} 的执行会话：只收口批量计划靶场，绝不触碰交互会话。
     *
     * <p>{@link #runPlan(StepPlan, String)} 跑在与交互页面隔离的靶场上。取消一次 run_plan 时
     * 不能调用 {@link #cancelCurrentSession()}：那会关掉交互 harness 的 lastPage，使随后
     * 基于该页面的 snapshot / locate 全部落空。两个会话分别是谁、谁该被关，只有宿主知道，
     * 因此把"只关 plan 靶场"作为独立能力暴露出来。</p>
     *
     * <p>默认空实现：没有独立 plan 靶场的宿主（例如把 plan 与交互放在同一会话的实现）在
     * run_plan 被放弃时无需额外收口；这不会破坏任何已有实现，也绝不会误关交互页面。</p>
     */
    default void cancelPlanSession() {
        // no-op：不设默认 closeAll()/cancelCurrentSession()，避免误伤交互会话。
    }

    /**
     * 安装逐请求出站守卫：入口校验管不到子资源、302 与页面内 fetch，宿主必须把网络层也交出来。
     *
     * <p>默认空实现——不关心出站安全（例如纯离线靶场）的宿主可以不作实现；
     * 装了实现的宿主必须对<b>每一个</b>浏览器发起的请求问一次，并把拒绝原因写进日志。</p>
     */
    default void installOutboundGuard(OutboundRequestGuard guard) {
    }

    /** 关闭全部通道与底层浏览器实例（进程收尾兜底）。 */
    void closeAll();
}
