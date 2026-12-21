package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.google.gson.JsonObject;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.quiet.CodegenQuiet;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * 单页 CDP 会话封装（V3 重写，摒弃 v2 的 setContent 面板方案）。
 *
 * <p>基于 Playwright 的 {@code BrowserContext.newCDPSession(page)} 建立与渲染进程的直接通道，启用
 * {@code DOM}/{@code Accessibility}/{@code Runtime} 域，供「从点击捕获的 {@code ev.target} 抽取元素」使用：
 * 注入脚本在 DOM 捕获阶段上报真实点击的目标元素（cssSel / 绝对 XPath / role / name 等 facts），本类经
 * {@code DOM.getDocument}/{@code DOM.describeNode}/{@code DOM.requestNode} 反查 {@code backendNodeId}，再交给
 * {@code CodegenCdpNodeExtractor} 组装 {@code CodegenEntry}。<b>坐标反查（{@code DOM.getNodeForLocation}）已被移除</b>：
 * 它对着可能已变化的实时 DOM 重新命中、与 {@code ev.target} 已提供的信息重复，且曾产出死选择器（#alttext-container）。
 *
 * <p><b>刻意不使用 {@code Overlay.setInspectMode} 的 inspect 模式</b>：它会接管鼠标事件，使被测页
 * 完全无法交互（用户表现为「一进拾取页面就点不动」）。拾取与页面交互必须同时可用。
 *
 * <p>绝大多数 CDP 调用 fail-soft（{@link #send} 失败返回 {@code null}；{@link #disable}/{@link #close} 静默降级），
 * <b>唯独 {@link #enablePickChannel} 的成败必须上浮</b>：它返回 {@code true/false} 让调用方在面板显示
 * "inspecting" 或 "start failed"，避免「徽标显示拾取中、实际通道没建起来」的静默失效。
 */
public final class CodegenCdpSession {

    private static final Logger log = LoggerFactory.getLogger(CodegenCdpSession.class);

    /** 配置缺省值；真实值由 ConfigRegistry 读取，避免把超时硬编码成不可运维常量。 */
    private static final double DEFAULT_ENABLE_TIMEOUT_MS = 5_000d;
    private static final double DEFAULT_SEND_TIMEOUT_MS = 15_000d;

    private final Page page;
    private final CDPSession cdp;
    /** 跨 frame 选择器定位器（内含 frame→隔离世界 contextId 缓存，故随会话长期存在）。 */
    private final CdpFrameLocator frameLocator;
    /** 本会话是否真的启用过 Overlay；未启用时 disable 不再空发两条清理命令。 */
    private volatile boolean overlayTouched = false;

    /**
     * 在元素所属 frame 的隔离世界里批量统计选择器命中数（一次协议往返）。
     *
     * <p>供 {@link CdpLocatorCounter} 使用：把「唯一性校验」从页级（只看主 frame）改成
     * 「元素自身 frame + shadow 宿主链」作用域，并把 N 次计数合并成 1 次。
     *
     * @param frameId     元素所属 frameId（{@code null} 表示未知，返回空 Map 由调用方兜底）
     * @param shadowHosts 元素所在的 open shadow 宿主链（outermost-first）
     * @param selectors   待统计的选择器（支持 {@code xpath=} 前缀）
     * @return 选择器 → 命中数；整体不可判定时返回空 Map
     */
    public Map<String, Integer> countSelectorsInFrame(String frameId, List<String> shadowHosts,
                                                      List<String> selectors) {
        return frameLocator.countSelectors(frameId, shadowHosts, selectors);
    }

    public CodegenCdpSession(Page page, String nlsLang) {
        // 框架录制开启时 Page 会被包成 JDK 动态代理，newCDPSession 内部强转 PageImpl 会抛 ClassCastException，
        // 用 PageRefs 剥去代理取真实 PageImpl（剥不开原样回退，零行为变更）。
        Page real = (Page) com.hsbc.cmb.hk.dbb.automation.framework.common.route.PageRefs.unwrap(page);
        this.page = real;
        this.cdp = real.context().newCDPSession(real);
        this.frameLocator = new CdpFrameLocator(this);
        // R7-02/O-03：帧树改为事件驱动失效；普通拾取直接命中缓存，省掉每次 2 条 CDP。
        cdp.on("Page.frameNavigated", event -> frameLocator.invalidateTree());
        cdp.on("Page.frameAttached", event -> frameLocator.invalidateFrameTree());
        cdp.on("Page.frameDetached", event -> frameLocator.invalidateFrameTree());
    }

    /**
     * 启用拾取通道（只开 CDP 域，<b>不进入 Overlay inspect 模式</b>）。
     *
     * <p><b>为什么不再用 {@code Overlay.setInspectMode("searchForNode")}</b>：该模式让 Chromium 的 Overlay
     * 接管鼠标事件，被测页收不到任何 click/pointer 事件，用户侧表现就是「一进拾取，页面完全点不动」。
     * 而拾取的真实需求是<b>边操作页面、边把点到的元素记下来</b>，所以改为：注入脚本在 DOM 捕获阶段直接上报
     * 真实点击的目标元素事实（cssSel / 绝对 XPath / role / name / alt 等），Java 侧用选择器在对应 frame 求值得到
     * {@code backendNodeId}（跨 frame / shadow 由 {@code CdpFrameLocator} 处理），页面交互完全不受影响。
     * <b>不再使用 {@code DOM.getNodeForLocation} 坐标反查</b>：它对着可能已变化的实时 DOM 重新命中、且会与
     * 上报的点击事实重复，曾产出死选择器（#alttext-container）。
     *
     * <p><b>失败必须上浮，绝不静默吞掉</b>：返回 {@code true/false} 让调用方在面板显示 "inspecting"
     * 或 "start failed"，避免「徽标显示拾取中、实际没建立通道」的静默失效。
     *
     * @return {@code true} 表示 CDP 拾取通道已就绪；{@code false} 表示底层调用失败（原因见 ERROR 级日志）
     */
    public boolean enablePickChannel() {
        try {
            cdp.send("DOM.enable", null, sendOptions(enableTimeoutMs()));
            cdp.send("Accessibility.enable", null, sendOptions(enableTimeoutMs()));
            cdp.send("Runtime.enable", null, sendOptions(enableTimeoutMs()));
            // Page 事件域：frameAttached / frameDetached / frameNavigated 驱动 CdpFrameLocator 失效。
            cdp.send("Page.enable", null, sendOptions(enableTimeoutMs()));
            // 与 DOM.enable 成对：enable 只订阅事件，不会把文档树推给 DOM agent。缺这一步时
            // DOM.requestNode 恒返回 nodeId=0（按选择器反查整体失效——没有坐标兜底，本次拾取直接失败）。
            frameLocator.ensureDocument();
            log.info("[codegen][cdp] pick channel enabled on page: {}", page.url());
            return true;
        } catch (Exception e) {
            log.error("[codegen][cdp] failed to enable pick channel on {}: {}", page.url(), e.getMessage(), e);
            return false;
        }
    }

    /**
     * 把本页带到前台（浏览器窗口/标签聚焦），实现「拾取哪个页面的元素，就聚焦哪个页面」。
     *
     * <p>每次拾取动作前（及拾取中切换到活动页 / 新页就绪 / 业务弹窗）由拾取引擎线程调用：
     * Playwright {@code Page#bringToFront} 等价于 CDP {@code Page.bringToFront}，把目标页对应的
     * 标签（及所属浏览器窗口）激活到最前——多标签、多窗口下用户点击始终落在被拾取页面。
     *
     * <p><b>fail-soft</b>：页面已关闭 / 目标未 attach 等失败只记 debug，绝不阻断拾取链路。
     */
    public void bringToFront() {
        try {
            page.bringToFront();
        } catch (Exception e) {
            log.debug("[codegen][cdp] bringToFront failed on {}: {}", page.url(), e.getMessage());
        }
    }

    /**
     * 用 CSS 选择器在<b>所有 frame（含跨域 iframe）</b>里反查元素，并带回其所属 frameId。
     *
     * <p>页面侧上报的 {@code cssSelector} 是相对元素<b>自身文档</b>算出来的，所以在该 frame 的执行上下文里求值
     * 必然命中；主 frame 的 {@code document.querySelector} 对 iframe 内元素恒为 null（旧兜底因此永远失败）。
     * 详见 {@link CdpFrameLocator}。
     *
     * @return 命中元素（含所属 frameId）；选择器非法 / 未命中 / 调用失败返回 {@code null}
     */
    public ElementRef elementBySelector(String cssSelector) {
        return frameLocator.findBySelector(cssSelector, List.of());
    }

    /**
     * 同上，并穿透 <b>open shadow DOM</b>：{@code document.querySelector} 不跨 shadow 边界，
     * 必须用页面侧给出的宿主链拼成链式表达式求值。
     *
     * @param cssSelector 内层 CSS 选择器（相对其自身文档 / 最内层 shadow root）
     * @param shadowHosts 宿主选择器链（outermost-first）；{@code null}/空等价于普通查找
     * @return 命中元素（含所属 frameId）；未命中 / 宿主链不可用返回 {@code null}
     */
    public ElementRef elementBySelector(String cssSelector, List<String> shadowHosts) {
        return frameLocator.findBySelector(cssSelector, shadowHosts);
    }

    /**
     * 同上，并带入元素所属 frame 路径（outer→inner 的 iframe 序号）。
     * 路径非空且能映射到 CDP frameId 时只探那一帧（约 2 次 CDP）；为 null 时回退全帧扫描（跨源 iframe 正确）。
     *
     * @param framePath 浏览器侧 {@code framePathOf()} 算出的 iframe 序号链；{@code null}/不可信 ⇒ 回退
     */
    public ElementRef elementBySelector(String cssSelector, List<String> shadowHosts, List<Integer> framePath) {
        return frameLocator.findBySelector(cssSelector, shadowHosts, framePath);
    }

    /** 带点击身份校验：命中错误 frame 的同选择器元素时继续扫描，避免拾到错误元素。 */
    public ElementRef elementBySelector(String cssSelector, List<String> shadowHosts,
                                        List<Integer> framePath, CdpFrameLocator.ElementIdentity identity) {
        return frameLocator.findBySelector(cssSelector, shadowHosts, framePath, identity);
    }

    /** 上次选择器反查是否因导航态/CDP 失效而不可用（一次性读取）。 */
    public boolean consumeSelectorLookupInfraFailure() {
        return frameLocator.consumeLastLookupInfraFailure();
    }

    /** 发送 CDP 命令（带 Map 参数，自动转 Gson JsonObject），失败返回 null。 */
    JsonObject send(String method, Map<String, Object> params) {
        // 页面已关闭时不再向 driver 发送 CDP 命令，避免主动触碰即将/已经回收的协议对象。
        if (page == null || page.isClosed()) return null;
        try {
            return cdp.send(method, toJson(params), sendOptions(sendTimeoutMs()));
        } catch (PlaywrightException e) {
            // 导航期驱动对象失效 / 超时都按 null 走重试降级，但日志分级必须区分，避免误判为“未命中”。
            if (isTimeout(e)) {
                log.warn("[codegen][cdp] {} timed out after {}ms; caller will treat as retryable miss",
                        method, sendTimeoutMs());
            } else {
                log.trace("[codegen][cdp] driver object unavailable for {}: {}", method, e.getMessage());
            }
            return null;
        } catch (Exception e) {
            log.warn("[codegen][cdp] send {} failed unexpectedly: {}", method, e.toString(), e);
            return null;
        }
    }

    /**
     * 退出拾取通道（幂等）。
     *
     * <p>本类已不再进入 Overlay inspect 模式，故 {@code setInspectMode(none)} 只是<b>防御性收尾</b>：
     * 万一旧版本 jar 或外部脚本留下了 inspect 模式，这里能保证被测页恢复可交互（发一次失败也无副作用）。
     */
    public void disable() {
        if (!overlayTouched) return;   // 本会话从未启用 Overlay：关闭页时不必空发两条协议命令
        try {
            JsonObject none = new JsonObject();
            none.addProperty("mode", "none");
            cdp.send("Overlay.setInspectMode", none, sendOptions(sendTimeoutMs()));
        } catch (Exception ignore) {
            CodegenQuiet.ignore("CodegenCdpSession#disable", ignore);
        }
        try {
            cdp.send("Overlay.disable", null, sendOptions(sendTimeoutMs()));
        } catch (Exception ignore) {
            CodegenQuiet.ignore("CodegenCdpSession#overlayDisable", ignore);
        }
    }

    /**
     * 关闭 CDP 会话（释放渲染进程通道）。
     *
     * <p>拾取队列的优雅排空由调用方（{@code PageSession}）负责，本方法只做通道 detach。
     */
    public void close() {
        try {
            cdp.detach();
        } catch (Exception ignore) {
            CodegenQuiet.ignore("CodegenCdpSession#close", ignore);
        }
    }

    Page page() {
        return page;
    }

    /** Playwright 1.65 的 CDP 单命令超时选项；每次新建，避免跨线程共享可变 options。 */
    private static CDPSession.SendOptions sendOptions(double timeoutMs) {
        return new CDPSession.SendOptions().setTimeout(timeoutMs);
    }

    private static double enableTimeoutMs() {
        return configuredTimeout(ConfigRegistry.WEB_PLAYWRIGHT_CODEGEN_CDP_ENABLE_TIMEOUT_MS,
                DEFAULT_ENABLE_TIMEOUT_MS);
    }

    private static double sendTimeoutMs() {
        return configuredTimeout(ConfigRegistry.WEB_PLAYWRIGHT_CODEGEN_CDP_SEND_TIMEOUT_MS,
                DEFAULT_SEND_TIMEOUT_MS);
    }

    private static double configuredTimeout(ConfigRegistry key, double fallback) {
        String raw = ConfigReader.getProperty(key.key());
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            double parsed = Double.parseDouble(raw.trim());
            return parsed > 0d ? parsed : fallback;
        } catch (NumberFormatException e) {
            log.warn("[codegen][cdp] invalid {} value '{}'; using {}ms", key.key(), raw, fallback);
            return fallback;
        }
    }

    private static boolean isTimeout(PlaywrightException error) {
        String message = error.getMessage();
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("timeout");
    }

    /** 将简单 Map 参数转为 Gson JsonObject（CDPSession.send 第二参要求 JsonObject）。 */
    private static JsonObject toJson(Map<String, Object> params) {
        JsonObject jo = new JsonObject();
        if (params != null) {
            for (Map.Entry<String, Object> e : params.entrySet()) {
                Object v = e.getValue();
                if (v instanceof String) jo.addProperty(e.getKey(), (String) v);
                else if (v instanceof Number) jo.addProperty(e.getKey(), (Number) v);
                else if (v instanceof Boolean) jo.addProperty(e.getKey(), (Boolean) v);
                else if (v != null) jo.addProperty(e.getKey(), String.valueOf(v));
            }
        }
        return jo;
    }
}
