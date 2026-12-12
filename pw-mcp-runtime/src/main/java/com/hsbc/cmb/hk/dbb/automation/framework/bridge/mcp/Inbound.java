package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一个入站项：待处理请求，或已组好的响应帧（解析错误 / 超限）。
 *
 * <p>不再有“输入结束”哨兵：结束事实只由 {@link StdinReader#isTerminated()} 表达，
 * 队列的关闭由 {@link InboundQueue#markClosed()} 表达。哨兵投递本身依赖 {@code put}，
 * 而关闭路径一定会 interrupt 读线程——用哨兵表示结束，正好在最需要它的路径上最容易丢。</p>
 */
record Inbound(JsonNode frame, boolean prebuilt) {

    static Inbound request(JsonNode frame) {
        return new Inbound(frame, false);
    }

    static Inbound prebuilt(JsonNode frame) {
        return new Inbound(frame, true);
    }
}
