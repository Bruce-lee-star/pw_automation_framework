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
    public static final int MAX_DUPLICATE_GROUPS = 20;
    public static final int MAX_CONTEXT_DEPTH = 4;
    public static final int MAX_CONTEXT_CHARS = 200;
    public static final int MAX_SNAPSHOT_TEXT_BYTES = 2048;
    public static final int MAX_PLAN_DETAILS = 50;

    private McpBoundaries() {
    }
}
