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
     * 命中数探针：当前页面上该定位符命中多少个元素（结构定位的"先验后点"）。
     *
     * <p>返回 {@code -1} 表示<b>本通道不提供计数</b>——调用方必须把它与"命中 0 个"区分开：
     * 前者只能退回动作阶段的 strict 判定；后者说明元素此刻不在页面上（可能尚未渲染），
     * 不能当"找不到"直接失败，否则会把 SPA 的渲染延迟误判成资产写错。</p>
     *
     * <p>计数是<b>即时</b>的，不带自动等待：动作前的预检只用它拦"已经命中多个"这一种真歧义。</p>
     */
    default int count(LocatorSpec spec) {
        return -1;
    }

    /**
     * 命中元素的旧式简短摘要，最多 {@code limit} 条。
     *
     * <p>保留兼容形状：实现层返回 {@link MatchCandidate#primaryLocator()} 即可。新调用方应使用
     * {@link #matchCandidates(LocatorSpec, int)} 拿到携带 CSS / XPath 兜底的结构化候选。</p>
     *
     * <p>只服务歧义诊断：给出"到底命中了哪几个"，让调用方能在 {@code ;nth=<i>} 与更精确的选择器之间做选择。
     * 不返回 DOM 片段，避免变成读页面源码的旁路。默认空表 = 本通道不提供。</p>
     */
    default List<String> matches(LocatorSpec spec, int limit) {
        return List.of();
    }

    /**
     * 命中候选的结构化摘要，最多 {@code limit} 条。
     *
     * <p>与 {@link #matches(LocatorSpec, int)} 同源；默认实现把旧式字符串包成不可执行候选，保证只实现旧方法的
     * 通道仍可被新调用方消费，但不会把展示串伪装成可执行定位符。框架不自动选第一个，也不向调用方暴露任意 JS。</p>
     */
    default List<MatchCandidate> matchCandidates(LocatorSpec spec, int limit) {
        List<String> legacy = matches(spec, limit);
        List<MatchCandidate> out = new java.util.ArrayList<>(legacy.size());
        for (int i = 0; i < legacy.size(); i++) {
            out.add(MatchCandidate.fromLocator(legacy.get(i), i));
        }
        return List.copyOf(out);
    }

    /**
     * 当前页地址（含 popup 切换后的新地址）；{@code ""} 表示本通道不提供。
     *
     * <p>切换 popup 或导航后，调用方缓存的地址必须随之更新，否则后续观测拿旧 URL 当上下文，
     * 排障报告里的“在哪个页面出的错”就是错的。</p>
     */
    default String currentUrl() {
        return "";
    }

    /**
     * 导航目标校验钩子：执行 {@code NAVIGATE} 前由调用方触发，实现必须 fail-closed。
     *
     * <p>默认 no-op 只为兼容无浏览器的测试桩；真实实现（隔离靶场）必须覆写为
     * {@code RouteTestBedHarness.rejectNonSandboxTarget}，禁止把任意 URL 交给浏览器。
     * 校验抛出的运行时异常由调用方归一为失败结果，不构造成功。</p>
     */
    default void validateTarget(String url) {
        // no-op for in-memory stubs; browser-backed channels must override
    }

    /**
     * 排障快照：URL/标题 + 可视区截图 + 有界的 console / 网络失败摘要。
     *
     * <p>默认实现明确报告"不支持"，让 MCP 层能把它与"页面没有报错"区分开。
     * 真实浏览器实现必须限制列表条数与截图体积，且默认只截可视区。</p>
     */
    default PageDiagnostics diagnostics(int maxConsoleErrors, int maxFailedRequests,
                                        boolean includeScreenshot, boolean fullPage) {
        return PageDiagnostics.unsupported("this browser channel does not provide page diagnostics");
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

    /**
     * 设置“下一个 JavaScript 对话框”的处理策略。
     *
     * <p>对话框会阻塞页面线程，因此通道注册监听后必须立即 accept/dismiss；本方法只设置
     * <b>下一个</b>对话框的一次性策略，默认仍是 dismiss。返回失败表示通道不支持对话框。</p>
     *
     * @param acceptNext {@code true}=接受，{@code false}=关闭
     */
    default CommandResult setNextDialogPolicy(boolean acceptNext) {
        return CommandResult.fail("this browser channel does not support dialog handling");
    }

    /**
     * 原子“点击并等待下载”：点击与下载等待必须在同一个动作内完成，避免 click 返回后才
     * 注册等待而错过事件。目标定位仍走通道的 canonical 定位翻译。
     *
     * <p>默认实现明确报告不支持，调用方不得把它当作“没有下载”。超时必须收敛到固定上限，
     * 返回的路径只能是通道自己的下载目录，不能透传页面提供的任意路径。</p>
     *
     * @param locator       触发下载的定位符
     * @param timeoutMillis 等待上限（毫秒）；非正值由实现收敛到固定上限
     */
    default CommandResult clickAndWaitDownload(LocatorSpec locator, long timeoutMillis) {
        return CommandResult.fail("this browser channel does not support download capture");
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
