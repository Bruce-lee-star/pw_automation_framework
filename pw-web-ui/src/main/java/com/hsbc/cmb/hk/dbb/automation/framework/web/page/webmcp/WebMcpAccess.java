package com.hsbc.cmb.hk.dbb.automation.framework.web.page.webmcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpLimits;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpToolHints;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.WebMCP;
import com.microsoft.playwright.options.WebMCPTool;
import com.microsoft.playwright.options.WebMCPToolAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 页面 WebMCP 的<b>唯一</b>访问实现：{@code page.webmcp()} / {@code frame.webmcp()} 只在这里出现。
 *
 * <p>两套对外表面刻意共用它，避免"页面对象 API 与 MCP 通道各写一套"的漂移：</p>
 * <ul>
 *   <li>{@link #rawTools} / {@link #rawCall}：供 {@code BasePage.webMcpTools()} 等页面对象 API 使用，
 *       保持 Playwright 原生类型（历史契约），但同样施加超时归一——{@code 0} 不再等于"永不等候"；</li>
 *   <li>{@link #listing} / {@link #call}：供 {@code PlaywrightChannel} / MCP 使用，返回有界 DTO。</li>
 * </ul>
 *
 * <p><b>frame 语义</b>：枚举主 frame + 可读子 frame，子 frame 引用为 {@code frame-<index>}（索引取自
 * {@link Page#frames()}，在同一页面会话内稳定）。子 frame 读取失败只计入 {@code framesFailed}，
 * 绝不伪装成"该 frame 没有工具"；主 frame 读取失败即 {@code supported=false}。</p>
 *
 * <p><b>超时</b>：列举是"总预算"——所有 frame 共享同一个截止时间；单个 frame 用剩余预算，预算耗尽即停并标记
 * {@code truncated}。任何非正值都收敛到固定上限，杜绝无超时调用。</p>
 *
 * <p>页面自述内容一律不可信：本类只做有界化与形状归一，不把页面声明当作放行依据。</p>
 */
public final class WebMcpAccess {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern FRAME_REF = Pattern.compile("^frame-(\\d+)$");

    private WebMcpAccess() {
    }

    /** 主 frame 的原始工具列表（页面对象 API 用）；{@code timeoutMs == null} 沿用 Playwright 默认 30s。 */
    public static List<WebMCPTool> rawTools(Page page, Double timeoutMs) {
        return webMcpOf(page).tools(toolsOptions(timeoutMs, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS));
    }

    /** 主 frame 的原始调用（页面对象 API 用）；结果原样返回，由调用方决定如何消费。 */
    public static Object rawCall(Page page, String name, Object input, Double timeoutMs) {
        return webMcpOf(page).callTool(name, input,
                callOptions(timeoutMs, WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS));
    }

    /** 列举主 frame + 子 frame 的工具（有界、带 frame 归属）。 */
    public static WebMcpListing listing(Page page, long timeoutMillis) {
        if (page == null) {
            return WebMcpListing.unsupported("no live page for WebMCP");
        }
        long timeout = WebMcpLimits.positiveTimeout(timeoutMillis, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        long deadline = FrameworkClock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        Frame main = page.mainFrame();
        List<WebMCPTool> mainTools;
        try {
            mainTools = tools(main, Math.max(1L, remainingMillis(deadline, timeout)));
        } catch (RuntimeException e) {
            return WebMcpListing.unsupported(describe(e));
        }

        List<WebMcpTool> tools = new ArrayList<>();
        boolean truncated = addFrameTools(tools, mainTools, WebMcpTool.MAIN_FRAME,
                urlOf(main), frameIdentity(main));
        int frames = 1;
        int failed = 0;

        List<Frame> all = framesOf(page);
        for (int i = 0; i < all.size(); i++) {
            Frame frame = all.get(i);
            if (frame == null || frame == main) {
                continue;
            }
            if (tools.size() >= WebMcpLimits.MAX_TOOLS) {
                truncated = true;
                break;
            }
            long remaining = remainingMillis(deadline, timeout);
            if (remaining <= 0L) {
                truncated = true;
                break;
            }
            frames++;
            String ref = "frame-" + i;
            try {
                List<WebMCPTool> frameTools = tools(frame, remaining);
                truncated |= addFrameTools(tools, frameTools, ref, urlOf(frame), frameIdentity(frame));
            } catch (RuntimeException e) {
                // 跨域 / 已分离 / 该 frame 未启用 WebMCP：如实计数，不当成"没有工具"
                failed++;
            }
        }
        return WebMcpListing.of(tools, truncated, frames, failed);
    }

    /** 调用指定 frame 的 WebMCP 工具（有界结果；页面 isError 与异常统一为失败形状）。 */
    public static WebMcpCallResult call(Page page, String frameRef, String name,
                                        Map<String, Object> input, long timeoutMillis) {
        if (page == null) {
            return WebMcpCallResult.failed("no live page for WebMCP");
        }
        if (name == null || name.isBlank()) {
            return WebMcpCallResult.failed("webmcp tool name is required");
        }
        Frame frame = resolveFrame(page, frameRef);
        if (frame == null) {
            return WebMcpCallResult.failed("frame '" + normalizeFrame(frameRef)
                    + "' is no longer available; call list_webmcp_tools again");
        }
        long timeout = WebMcpLimits.positiveTimeout(timeoutMillis, WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS);
        try {
            Object result = frame.webmcp().callTool(name, input == null ? Map.of() : input,
                    new WebMCP.CallToolOptions().setTimeout((double) timeout));
            return toCallResult(result);
        } catch (RuntimeException e) {
            return WebMcpCallResult.failed(describe(e));
        }
    }

    /** frame 引用 → 当前页面里的 frame；引用失效（frame 已移除/索引越界）返回 {@code null}。 */
    static Frame resolveFrame(Page page, String frameRef) {
        String ref = normalizeFrame(frameRef);
        Frame main = page.mainFrame();
        if (WebMcpTool.MAIN_FRAME.equals(ref)) {
            return main;
        }
        Matcher matcher = FRAME_REF.matcher(ref);
        if (!matcher.matches()) {
            return null;
        }
        int index;
        try {
            index = Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        List<Frame> all = framesOf(page);
        if (index < 0 || index >= all.size()) {
            return null;
        }
        Frame frame = all.get(index);
        return frame == null || frame == main ? null : frame;
    }

    static String normalizeFrame(String frameRef) {
        return frameRef == null || frameRef.isBlank() ? WebMcpTool.MAIN_FRAME : frameRef.trim();
    }

    private static WebMCP webMcpOf(Page page) {
        if (page == null) {
            throw new IllegalStateException("Cannot access WebMCP without a live page");
        }
        return page.webmcp();
    }

    private static List<WebMCPTool> tools(Frame frame, long timeoutMillis) {
        return frame.webmcp().tools(new WebMCP.ToolsOptions().setTimeout((double) timeoutMillis));
    }

    /**
     * frame 实例的稳定标识：由 frame 对象身份派生，与索引/URL 无关。
     *
     * <p>同一 {@code frame-N} 引用在 frame 顺序重排后可指向另一个物理 frame；若身份只由引用与
     * URL 构成（URL 可能相同），旧审批/白名单会被错误复用到新目标。这里沿用框架内
     * {@code OriginResolver} 的对象身份口径，让"换实例"必然改变实现身份。</p>
     */
    private static String frameIdentity(Frame frame) {
        return frame == null ? "" : "frame@" + Integer.toHexString(System.identityHashCode(frame));
    }

    /** 追加某 frame 的工具；返回是否因名称过长或总条数上限而有工具未展示。 */
    private static boolean addFrameTools(List<WebMcpTool> target, List<WebMCPTool> raw,
                                         String frameRef, String frameUrl, String frameIdentity) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        boolean truncated = false;
        for (WebMCPTool tool : raw) {
            if (tool == null || tool.name == null || tool.name.isBlank()) {
                continue;
            }
            if (tool.name.length() > WebMcpLimits.MAX_NAME_CHARS) {
                // 名称是调用身份，截断会得到"列得出、调不到"的假名字：整体不展示并标记 truncated
                truncated = true;
                continue;
            }
            if (target.size() >= WebMcpLimits.MAX_TOOLS) {
                return true;
            }
            target.add(WebMcpTool.of(tool.name, tool.description, schemaText(tool.inputSchema),
                    hintsOf(tool.annotations), frameRef, frameUrl, frameIdentity));
        }
        return truncated;
    }

    private static List<Frame> framesOf(Page page) {
        List<Frame> frames = page.frames();
        return frames == null ? List.of() : frames;
    }

    private static String urlOf(Frame frame) {
        try {
            return frame.url();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static long remainingMillis(long deadlineNanos, long totalMillis) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - FrameworkClock.nanoTime());
        return remaining <= 0L ? 0L : Math.min(remaining, totalMillis);
    }

    /**
     * 页面返回值 → 有界结果。页面工具正常返回形如 {@code {content:[...]}}；带 {@code isError:true}
     * 的返回按失败透传（内容保持原样，便于模型读取页面给出的诊断）。
     */
    static WebMcpCallResult toCallResult(Object raw) {
        if (raw == null) {
            return WebMcpCallResult.ok("null");
        }
        if (raw instanceof String text) {
            return WebMcpCallResult.ok(text);
        }
        boolean pageError = raw instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("isError"));
        String text;
        try {
            text = MAPPER.writeValueAsString(raw);
        } catch (JsonProcessingException | RuntimeException e) {
            // 页面返回了不可序列化的对象图：退化为 toString，仍然有界且不静默
            text = String.valueOf(raw);
        }
        return pageError ? WebMcpCallResult.failed(text) : WebMcpCallResult.ok(text);
    }

    /** 异常 → 单行有界原因（Playwright 报错常是多行堆栈）。 */
    public static String describe(Throwable e) {
        String message = e == null ? "" : e.getMessage();
        String firstLine = message == null || message.isBlank()
                ? "" : message.trim().lines().findFirst().orElse("");
        String text = (e == null ? "error" : e.getClass().getSimpleName())
                + (firstLine.isEmpty() ? "" : ": " + firstLine);
        return WebMcpLimits.truncate(text, WebMcpLimits.MAX_REASON_CHARS);
    }

    private static String schemaText(Object schema) {
        if (schema == null) {
            return "";
        }
        if (schema instanceof String text) {
            return text;
        }
        try {
            return MAPPER.writeValueAsString(schema);
        } catch (JsonProcessingException | RuntimeException e) {
            return String.valueOf(schema);
        }
    }

    private static WebMcpToolHints hintsOf(WebMCPToolAnnotations annotations) {
        if (annotations == null) {
            return WebMcpToolHints.unknown();
        }
        return new WebMcpToolHints(
                annotations.readOnly, annotations.untrustedContent, annotations.consequential);
    }

    /**
     * {@code null} 沿用 Playwright 默认（30s，仍有上限）；非正值一律收敛到固定上限，
     * 避免 {@code 0} 被解释为"永不超时"。
     */
    private static WebMCP.ToolsOptions toolsOptions(Double timeoutMs, long fallback) {
        if (timeoutMs == null) {
            return new WebMCP.ToolsOptions();
        }
        return new WebMCP.ToolsOptions()
                .setTimeout((double) WebMcpLimits.positiveTimeout(timeoutMs.longValue(), fallback));
    }

    private static WebMCP.CallToolOptions callOptions(Double timeoutMs, long fallback) {
        if (timeoutMs == null) {
            return new WebMCP.CallToolOptions();
        }
        return new WebMCP.CallToolOptions()
                .setTimeout((double) WebMcpLimits.positiveTimeout(timeoutMs.longValue(), fallback));
    }
}
