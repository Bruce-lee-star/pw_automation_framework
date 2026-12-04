package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

/**
 * WebMCP 边界的唯一目录（设计：页面自述内容一律按不可信输入处理）。
 *
 * <p>页面能控制工具名、描述、inputSchema 与执行结果，因此每一处对外透出都必须先截断/限条数；
 * 截断从不静默发生——{@link WebMcpTool} / {@link WebMcpCallResult} 会把是否截断显式带给上层。</p>
 */
public final class WebMcpLimits {

    /** 单次列出的工具条数上限（超出的工具不展示，并标记 truncated）。 */
    public static final int MAX_TOOLS = 50;
    /** 工具名长度上限（工具名同时用于"最近一次列出"白名单匹配）；超长工具不展示，绝不被截断成假名字。 */
    public static final int MAX_NAME_CHARS = 64;
    /** 工具描述长度上限。 */
    public static final int MAX_DESCRIPTION_CHARS = 240;
    /** inputSchema 文本长度上限（只作字符串透出，不解析页面 JSON）。 */
    public static final int MAX_SCHEMA_CHARS = 4096;
    /** frame 引用长度上限（实现层生成的 {@code main} / {@code frame-N} 远小于此值）。 */
    public static final int MAX_FRAME_REF_CHARS = 64;
    /** frame URL 长度上限（仅作上下文展示，不参与调用解析）。 */
    public static final int MAX_FRAME_URL_CHARS = 200;
    /** 调用输入的 JSON 文本长度上限。 */
    public static final int MAX_INPUT_CHARS = 20_000;
    /** 单次调用结果文本长度上限。 */
    public static final int MAX_RESULT_CHARS = 20_000;
    /** 失败原因长度上限。 */
    public static final int MAX_REASON_CHARS = 200;

    /** 列出工具的固定超时（毫秒）：不允许 0 = 无超时。 */
    public static final long DEFAULT_LIST_TIMEOUT_MS = 5_000L;
    /** 调用工具的固定超时（毫秒）：页面脚本可能死循环，必须有上限。 */
    public static final long DEFAULT_CALL_TIMEOUT_MS = 30_000L;

    private WebMcpLimits() {
    }

    /**
     * 按字符数截断（不切 UTF-16 代理对之外的语义，仅保证长度有界）。
     *
     * @return 原串（未超限）或截断后的串；{@code null} 走空串
     */
    public static String truncate(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        if (maxChars <= 0 || value.length() <= maxChars) {
            return value;
        }
        int end = maxChars;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }

    /** 超时归一：任何非正值都收敛到 1ms，杜绝"无超时"的阻塞式调用。 */
    public static long positiveTimeout(long timeoutMillis, long fallback) {
        if (timeoutMillis > 0L) {
            return timeoutMillis;
        }
        return fallback > 0L ? fallback : 1L;
    }
}
