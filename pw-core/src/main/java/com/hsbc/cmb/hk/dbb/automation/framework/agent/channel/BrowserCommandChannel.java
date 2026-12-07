package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScope;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScopeGate;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 受限浏览器命令通道契约（设计 §4.1 / §3.1.3）。
 *
 * <p>仅暴露<b>类型化原语</b>，<b>不提供 evaluate / run_code_unsafe 等通用脚本入口</b>（R2 红线）。
 * 契约定义在 pw-core；真正的 Playwright 驱动实现由 pw-web-ui 提供，并复用 RouteTestBed 隔离靶场。
 *
 * <p>本通道是"执行底座"：验证驱动（AssetVerifier）与确定性执行（StepDriver）都经它驱动浏览器，
 * 自身不感知 LLM，因此运行期零 LLM（R6）。</p>
 *
 * <p><b>参数范围门禁（v3.7）</b>：{@link #execute(Command, ParamScope)} / {@link #executeAll(List, ParamScope)}
 * 是带参门禁边界——执行每步前先经 {@link ParamScopeGate} 做 fail-closed 取值域核对（未声明/越界即拒、该步不执行）。
 * 既有 {@link #execute(Command)} / {@link #executeAll(List)} 调用方不受影响（向后兼容）。</p>
 */
public interface BrowserCommandChannel {

    /** 采集有界 a11y 感知快照（role/name/ref + 元素状态）。 */
    Snapshot snapshot();

    /**
     * 最近一次快照中的纯文本节点（aria snapshot 的 {@code - text: ...} 行），保持顺序并去重。
     *
     * <p>这些文本节点按设计不进 {@link Snapshot} 元素树（无 role / 无可定位 ref），
     * 故不影响结构指纹与元素边界；仅供 MCP 等展示层做有界摘要。不支持的通道返回空列表即可。</p>
     */
    default List<String> ariaTextLines() {
        return List.of();
    }

    /**
     * 验证前静默窗口（D3 稳定语义，I-03）：等待当前页面稳定（网络/导航收敛），供 Verify 阶段断言前调用。
     *
     * <p>默认 no-op（无浏览器能力或无需 settle 的通道，行为与现状一致）；Playwright 实现覆写为
     * {@code waitForLoadState} + 导航感知 + 超时兜底。实现不得暴露 {@code evaluate}（R2 红线），
     * 且必须带超时上限（不无限等待）。本方法只做「稳定等待」，不构成断言本身。</p>
     *
     * @param windowMs 静默窗口下限（毫秒）；实现可在此之上叠加导航等待，但总时长受自身超时上限约束
     */
    default void settle(long windowMs) {
        // no-op by default
    }

    /**
     * 列出当前页面通过 WebMCP 注册的工具（浏览器实验特性，含主 frame 与可读子 frame）。
     *
     * <p>默认实现明确报告<b>不可用</b>（{@code supported=false} + 原因），而不是抛异常或返回空列表：
     * 调用方必须能区分"通道不支持"与"页面没有注册工具"。实现必须带超时上限
     * （{@code timeoutMillis <= 0} 一律不得被解释为"无超时"），并返回有界、不可变的列表。</p>
     *
     * @param timeoutMillis 列举总超时（毫秒）；非正值由实现收敛到 {@link WebMcpLimits} 的固定上限
     */
    default WebMcpListing webMcpTools(long timeoutMillis) {
        return WebMcpListing.unsupported("WebMCP is not supported by this browser channel");
    }

    /**
     * 调用当前页面注册的 WebMCP 工具（主 frame）。
     *
     * <p>默认实现返回 {@code isError=true} 的结构化失败，绝不伪装成功。实现须把页面返回的
     * {@code isError: true} 与自身异常（工具未注册 / 脚本抛错 / 超时）归一为同一形状。</p>
     *
     * @param name          工具名（来自最近一次 {@link #webMcpTools(long)} 的结果）
     * @param input         工具输入（已按 inputSchema 组装；{@code null} 视作空对象）
     * @param timeoutMillis 调用超时（毫秒）；非正值由实现收敛到固定上限
     */
    default WebMcpCallResult callWebMcpTool(String name, Map<String, Object> input, long timeoutMillis) {
        return WebMcpCallResult.failed("WebMCP is not supported by this browser channel");
    }

    /**
     * 调用指定 frame 注册的 WebMCP 工具。
     *
     * <p>默认实现只认主 frame（{@code main} / 空白），其它 frame 一律结构化失败：不感知 frame 的
     * 通道若被要求调用子 frame 工具，绝不能退化成"到主 frame 碰运气"。</p>
     *
     * @param frame         frame 引用（{@link WebMcpTool#MAIN_FRAME} 或实现层列举时给出的 {@code frame-N}）
     * @param name          工具名
     * @param input         工具输入；{@code null} 视作空对象
     * @param timeoutMillis 调用超时（毫秒）
     */
    default WebMcpCallResult callWebMcpTool(String frame, String name, Map<String, Object> input,
                                            long timeoutMillis) {
        if (frame == null || frame.isBlank() || WebMcpTool.MAIN_FRAME.equals(frame)) {
            return callWebMcpTool(name, input, timeoutMillis);
        }
        return WebMcpCallResult.failed(
                "this channel cannot call WebMCP tools from frame '" + frame + "'");
    }

    /** 执行一个类型化命令，返回结果（含执行后快照，供联动断言）。 */
    CommandResult execute(Command command);

    /**
     * 将敏感值填入真实的 {@code input[type=password]} 控件。
     *
     * <p>专用入口不把秘密放进普通 {@link Command}、快照或结构化动作结果。Supplier 应在通道
     * 确认目标为密码控件后才调用；通道负责清理返回的字符数组。默认拒绝，只有明确支持密码
     * 输入校验的通道才能执行。</p>
     */
    default CommandResult fillSecret(LocatorSpec target, Supplier<char[]> secretSupplier) {
        return CommandResult.fail("this channel does not support secure secret filling");
    }

    /** 便捷批量执行（用于联动序列的连续触发）。 */
    default List<CommandResult> executeAll(List<Command> commands) {
        List<CommandResult> results = new java.util.ArrayList<>(commands.size());
        for (Command c : commands) {
            results.add(execute(c));
        }
        return results;
    }

    /**
     * 执行一个类型化命令，并先用 {@link ParamScopeGate} 做参数范围门禁（fail-closed）。
     * scope 为 null 或空 = 无约束（门禁放行）；非空则未声明 / 越界参数被拒、该步不执行。
     * 既有的 {@link #execute(Command)} 调用链不变（向后兼容）。
     */
    default CommandResult execute(Command command, ParamScope scope) {
        ParamScopeGate.check(scope, command);
        return execute(command);
    }

    /** 便捷批量执行（带参数范围门禁）：每步执行前均过 {@link ParamScopeGate}。 */
    default List<CommandResult> executeAll(List<Command> commands, ParamScope scope) {
        List<CommandResult> results = new java.util.ArrayList<>(commands.size());
        for (Command c : commands) {
            results.add(execute(c, scope));
        }
        return results;
    }
}
