package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/**
 * 工具执行面：协议层对"工具从哪来"的唯一依赖。
 *
 * <p>协议层只该知道三件事：怎么校验信封、怎么走治理、怎么组帧。它此前还知道
 * browser/api/skeleton 三个具体适配器的存在，并按工具名自己分支——结果是新增一类工具宿主
 * （WebMCP 独立通道、DB 工具、外部 provider）必须同时改协议层和 stdio server，
 * 协议层也因此无法脱离这三个适配器单独复用（未来换 streamable-http 传输会被拖住）。</p>
 *
 * <p>装配责任移到组合根：谁的程序集里有什么适配器，就装出对应的 {@link ToolInvoker}。
 * 协议层只调 {@link #capabilities()}、{@link #rejection(String)}、{@link #invoke(String, JsonNode)}。</p>
 */
public interface ToolInvoker {

    /** 工具面能力快照：协议层据此组 {@code initialize}/{@code tools/list}，并决定哪些调用要短路。 */
    record Capabilities(boolean browserAvailable, boolean browserPoisoned, String poisonReason,
                        boolean secretFilling, boolean apiAvailable) {
    }

    /** 不可执行原因；{@code code} 是 JSON-RPC 错误码，{@code reason} 原样给客户端。 */
    record Rejection(int code, String reason) {
    }

    /**
     * 一次工具执行的结果。
     *
     * <ul>
     *   <li>{@code argumentError} 非空：参数不合法，按 -32602 回错误帧（与 schema 拒绝同一口径）；</li>
     *   <li>{@code protocolErrorCode} 非 0：属于协议级失败（例如工具已暴露但未接线），按该码回错误帧；</li>
     *   <li>其余情况走工具结果帧，{@code isError} 表示这次调用本身是否失败。</li>
     * </ul>
     */
    record Result(String text, boolean isError, String imageBase64, String argumentError,
                  String failureReason, int protocolErrorCode, String protocolErrorMessage) {

        static Result ok(String text, boolean isError, String imageBase64, String failureReason) {
            return new Result(text, isError, imageBase64, null, failureReason, 0, null);
        }

        static Result argument(String message) {
            return new Result(null, false, null, message, "", 0, null);
        }

        static Result protocol(int code, String message) {
            return new Result(null, true, null, null, "", code, message);
        }
    }

    Capabilities capabilities();

    /** 该工具当前能否执行：{@code null} 表示可以，否则是与 schema 无关的装配缺失。 */
    Rejection rejection(String tool);

    /**
     * 该工具的实现身份（如 WebMCP 的 frame + 工具名 + URL 摘要），用于让审批绑定到真实实现。
     *
     * <p>只有执行面知道"这个工具名最终落到哪段代码"，所以由它提供；不涉及的宿主返回空表。</p>
     */
    default Map<String, String> governanceAttributes(String tool, JsonNode arguments) {
        return Map.of();
    }

    /** 与 {@link #governanceAttributes} 配套的阻断指纹；默认无。 */
    default Map<String, String> governanceDigests(String tool, JsonNode arguments) {
        return Map.of();
    }

    Result invoke(String tool, JsonNode arguments) throws Exception;
}