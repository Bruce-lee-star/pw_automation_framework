package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

/** MCP 边界常量的唯一目录；适配器与治理预算都从这里取值，避免重复字面量。 */
public final class McpBoundaries {

    public static final int MAX_URL_CHARS = 8192;
    public static final int MAX_TARGET_CHARS = 2000;
    public static final int MAX_INPUT_CHARS = 1_000_000;
    /** 单帧硬上限（字符）：先于 JSON 解析生效，避免超长行先吃掉内存再谈预算校验。 */
    public static final int MAX_FRAME_CHARS = 2_000_000;
    /**
     * stdout 异步队列的总预算（字节）。按块计数会让“256 块 × 单帧 6MB”变成约 1.5GB 常驻，
     * 因此背压必须按真实字节计价；超限的调用返回 -32603，而不是无限排队。
     */
    public static final int MAX_STDOUT_QUEUE_BYTES = 16 * 1024 * 1024;
    /** 为 -32603 错误回执预留的字节，避免预算耗尽后连拒绝都发不出去。 */
    public static final int RESERVED_STDOUT_ERROR_BYTES = 64 * 1024;
    /**
     * 为 {@code notifications/tools/list_changed} 等控制通知预留的字节。
     *
     * <p>它们由能力声明背书，不能因为数据帧吃满预算就被丢弃；与错误回执分池，
     * 避免大量控制通知挤占 -32603 的兜底窗口。</p>
     */
    public static final int RESERVED_STDOUT_CONTROL_BYTES = 64 * 1024;
    /** 单帧字节硬上限：整帧入队，避免超大响应吃掉全部预算或留下半帧。 */
    public static final int MAX_STDOUT_FRAME_BYTES = 8 * 1024 * 1024;
    public static final int MAX_TEXT_CHARS = 200;
    /**
     * 单页<b>默认</b>元素数：客户端不传 {@code maxElements} 时得到的窗口大小。
     *
     * <p>它决定每次快照进入上下文的默认成本，所以只作为缺省值，不再兼任校验上限。</p>
     */
    public static final int DEFAULT_SNAPSHOT_PAGE_ELEMENTS = 200;
    /**
     * 单页<b>允许请求</b>的最大元素数：只有客户端显式要更大的窗口时才生效。
     *
     * <p>与 {@link #DEFAULT_SNAPSHOT_PAGE_ELEMENTS} 拆开，是为了让"想一次看更多"的客户端
     * 不必靠改默认值来实现，也不会把成本悄悄压给所有客户端。</p>
     */
    public static final int MAX_SNAPSHOT_PAGE_ELEMENTS = 500;
    /**
     * 单份快照的<b>总</b>元素硬上限：超过只保留前这么多节点，并在响应里声明不完整。
     *
     * <p>防的是无界页面（巨型 SPA）把快照一次性撑到几十 MB；超限时宁可少给元素并说清楚，
     * 也不让模型收到一份读不完、也定位不了的清单。</p>
     */
    public static final int MAX_SNAPSHOT_TOTAL_ELEMENTS = 20_000;
    /**
     * 单节点 JSON 结构开销的保守上界（字段名/布尔值/分隔符）。与 {@link #MAX_TEXT_CHARS}、
     * {@link #MAX_SNAPSHOT_TOTAL_ELEMENTS} 一起守住 {@link #MAX_STDOUT_FRAME_BYTES}：
     * 默认一页快照最坏也必须装得进一个协议帧，否则模型只会收到大帧拒绝而不是可翻页的现场。
     */
    private static final int SNAPSHOT_NODE_JSON_OVERHEAD_BYTES = 128;

    static {
        long worstSnapshotBytes = (long) MAX_SNAPSHOT_TOTAL_ELEMENTS
                * (MAX_TEXT_CHARS + SNAPSHOT_NODE_JSON_OVERHEAD_BYTES);
        if (worstSnapshotBytes >= MAX_STDOUT_FRAME_BYTES) {
            throw new IllegalStateException("snapshot text/page limits can no longer fit one stdout frame: "
                    + worstSnapshotBytes + " >= " + MAX_STDOUT_FRAME_BYTES);
        }
    }

    public static final int MAX_DUPLICATE_GROUPS = 20;
    public static final int MAX_CONTEXT_DEPTH = 4;
    public static final int MAX_CONTEXT_CHARS = 200;
    public static final int MAX_SNAPSHOT_TEXT_BYTES = 2048;
    public static final int MAX_PLAN_DETAILS = 50;
    /** 动作后稳定窗口的硬上限：客户端可显式给 0 关闭，但不能把 worker 挂住。 */
    public static final int MAX_SETTLE_MS = 5_000;
    /** 单次 page_diagnostics 最多回传多少条 console / 失败请求摘要。 */
    public static final int MAX_DIAGNOSTIC_EVENTS = 50;

    private McpBoundaries() {
    }
}
