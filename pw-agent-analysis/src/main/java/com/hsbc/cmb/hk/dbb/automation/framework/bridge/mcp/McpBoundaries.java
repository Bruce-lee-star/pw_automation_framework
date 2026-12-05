package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

/** MCP 边界常量的唯一目录；适配器与治理预算都从这里取值，避免重复字面量。 */
public final class McpBoundaries {

    public static final int MAX_URL_CHARS = 8192;
    public static final int MAX_TARGET_CHARS = 2000;
    public static final int MAX_INPUT_CHARS = 1_000_000;
    /** 单帧硬上限（字符）：先于 JSON 解析生效，避免超长行先吃掉内存再谈预算校验。 */
    public static final int MAX_FRAME_CHARS = 2_000_000;
    public static final int MAX_TEXT_CHARS = 200;
    public static final int MAX_SNAPSHOT_ELEMENTS = 200;
    /**
     * 单份快照的<b>总</b>元素硬上限：超过只保留前这么多节点，并在响应里声明不完整。
     *
     * <p>防的是无界页面（巨型 SPA）把快照一次性撑到几十 MB；超限时宁可少给元素并说清楚，
     * 也不让模型收到一份读不完、也定位不了的清单。</p>
     */
    public static final int MAX_SNAPSHOT_TOTAL_ELEMENTS = 20_000;
    public static final int MAX_DUPLICATE_GROUPS = 20;
    public static final int MAX_CONTEXT_DEPTH = 4;
    public static final int MAX_CONTEXT_CHARS = 200;
    public static final int MAX_SNAPSHOT_TEXT_BYTES = 2048;
    public static final int MAX_PLAN_DETAILS = 50;

    private McpBoundaries() {
    }
}
