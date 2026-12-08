package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一个入站项：待处理请求、已组好的响应帧（解析错误 / 超限），或“输入结束”标记。
 *
 * <p>最后的 {@code stop} 项保留，是为了兼容 {@code poll} 的非阻塞取帧路径；分发循环判断
 * “可以退出”用的是 {@link StdinReader#isTerminated()} 加队列空，而不是依赖这个哨兵——
 * 哨兵投递本身可能被中断（关闭路径必然 interrupt 读线程），那时就不能再指望它送达。</p>
 */
record Inbound(JsonNode frame, boolean prebuilt, boolean stop) {

    static Inbound request(JsonNode frame) {
        return new Inbound(frame, false, false);
    }

    static Inbound prebuilt(JsonNode frame) {
        return new Inbound(frame, true, false);
    }

    static Inbound end() {
        return new Inbound(null, false, true);
    }

    boolean isEof() {
        return stop;
    }
}
