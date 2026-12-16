package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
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

    /**
     * 能力面的<b>派生视图</b>：把"原始开关"折成"能不能用 / 是否降级 / 为什么降级"的唯一算法。
     *
     * <p>此前这段推导散在两处：{@code tools/list} 自己算 {@code browserAvailable && !poisoned}，
     * {@code pw/health} 只读生命周期状态，于是浏览器已置毒、脚本却从健康断面读到 {@code ok=true}，
     * 运维据此判断"还能继续调"。现在两边都只调 {@link ToolInvoker#view}。</p>
     *
     * <p>口径：置毒（运行中坏掉）算降级；工具未启用（装配时就没装）只是配置，不算降级——
     * 后者不该让健康检查变红，否则没开浏览器的纯 API 部署永远报警。</p>
     */
    record CapabilityView(boolean browserUsable, boolean secretFilling, boolean apiAvailable,
                          boolean degraded, List<String> reasons) {

        public CapabilityView {
            //  调用方递进来的可能是可变表：在这里钉死，视图就是真正不可变的。
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        /** 理由列表只被健康断面读一次，返回副本换"外部改不动"这句话成立。 */
        @Override
        public List<String> reasons() {
            return List.copyOf(reasons);
        }
    }

    /** 能力面的唯一推导入口；{@code caps} 为 {@code null} 时按"什么都不能用且未降级"处理。 */
    static CapabilityView view(Capabilities caps) {
        if (caps == null) {
            return new CapabilityView(false, false, false, false, List.of());
        }
        List<String> reasons = new ArrayList<>(1);
        if (caps.browserPoisoned()) {
            String reason = caps.poisonReason() == null ? "" : caps.poisonReason().trim();
            reasons.add(reason.isEmpty()
                    ? "browser session poisoned; call open_page to rebuild it"
                    : "browser session poisoned: " + reason);
        }
        return new CapabilityView(caps.browserAvailable() && !caps.browserPoisoned(),
                caps.secretFilling(), caps.apiAvailable(), caps.browserPoisoned(), List.copyOf(reasons));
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