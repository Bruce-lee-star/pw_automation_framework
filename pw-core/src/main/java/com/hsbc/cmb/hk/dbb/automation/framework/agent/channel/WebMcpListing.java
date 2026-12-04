package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import java.util.List;

/**
 * 一次 WebMCP 工具列举的结果。
 *
 * <p>三个状态必须可区分，禁止合并成"空列表"：</p>
 * <ul>
 *   <li>{@code supported=true} + 空列表：浏览器支持 WebMCP，但页面当前没有注册任何工具；</li>
 *   <li>{@code supported=false}：浏览器/通道不支持 WebMCP（未开启 feature、非 Chromium 系等），
 *       {@link #reason()} 给出可读原因；</li>
 *   <li>{@code truncated=true}：部分工具未展示——条数超过 {@link WebMcpLimits#MAX_TOOLS}，
 *       或工具名超过 {@link WebMcpLimits#MAX_NAME_CHARS}（过长名字无法在边界内安全匹配，故整体不展示）。</li>
 * </ul>
 *
 * <p><b>frame 覆盖度</b>：{@link #frames()} 为实际尝试的 frame 数（主 frame + 子 frame），
 * {@link #framesFailed()} 为读取失败（跨域/已分离/不支持）的 frame 数。两者必须如实给出：
 * 子 frame 读取失败不等于"该 frame 没有工具"。</p>
 *
 * @param supported    通道是否具备 WebMCP 能力（以主 frame 探测为准）
 * @param reason       {@code supported=false} 时的原因；否则为空串
 * @param tools        有界工具列表（不可变，主 frame 在前）
 * @param truncated    是否有工具因条数/名称长度上限未展示
 * @param frames       实际尝试读取的 frame 数
 * @param framesFailed 读取失败的 frame 数（0 ≤ framesFailed ≤ frames）
 */
public record WebMcpListing(boolean supported, String reason, List<WebMcpTool> tools,
                            boolean truncated, int frames, int framesFailed) {

    public WebMcpListing {
        reason = reason == null ? "" : WebMcpLimits.truncate(reason, WebMcpLimits.MAX_REASON_CHARS);
        tools = tools == null ? List.of() : List.copyOf(tools);
        frames = Math.max(0, frames);
        framesFailed = Math.min(Math.max(0, framesFailed), frames);
    }

    /** 通道不支持 WebMCP：明确不可用，不是"没有工具"。 */
    public static WebMcpListing unsupported(String reason) {
        return new WebMcpListing(false, reason, List.of(), false, 0, 0);
    }

    /** 兼容入口：单 frame（主 frame）列举结果。 */
    public static WebMcpListing of(List<WebMcpTool> tools, boolean truncated) {
        return new WebMcpListing(true, "", tools, truncated, 1, 0);
    }

    /** 多 frame 列举结果。 */
    public static WebMcpListing of(List<WebMcpTool> tools, boolean truncated,
                                   int frames, int framesFailed) {
        return new WebMcpListing(true, "", tools, truncated, frames, framesFailed);
    }

    /** 工具条数。 */
    public int size() {
        return tools.size();
    }

    /** 成功读取的 frame 数。 */
    public int framesScanned() {
        return frames - framesFailed;
    }
}
