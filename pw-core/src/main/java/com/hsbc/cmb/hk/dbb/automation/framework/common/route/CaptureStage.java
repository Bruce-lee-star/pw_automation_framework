package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

/**
 * API 采集记录的生命周期阶段（route captured body 状态分层）。
 *
 * <p>一次被采集的请求按下面顺序单向推进，<b>不回退</b>：
 * <pre>
 *   MATCHED            请求命中采集规则、已登记 pending，等待响应到达
 *        │  响应到达（status/headers 已快照，响应句柄持有）
 *        ▼
 *   ARRIVED            响应已到，body 尚未在业务线程物化（body() 是协议调用）
 *        │  业务线程 drain / 采集查询入口完成 body 读取与留存
 *        ▼
 *   BODY_MATERIALIZED  body 已按采集策略完成处理并留存，记录对业务可见
 * </pre>
 *
 * <p><b>定案与阶段是两个维度</b>：阶段只描述 body 的处理进度；是否定案由采集侧的唯一入队点决定。
 * 仍在等待响应/等待物化的 <i>非终态</i> 不会进入业务只读查询；但 3xx / 流式 / 句柄被回收 /
 * 协议读取失败 / 超时等 <i>已定案但 body 不可读</i> 的终态必须进入业务视图——status、headers、
 * timing 与请求快照已经确定，业务需要据此判断调用是否发生，不能因为响应体缺失就假装"无此记录"。
 * 这类记录保持原阶段（{@code ARRIVED} / {@code MATCHED}），响应体为 null，并由
 * {@code bodyUnavailableReason} 说明原因。
 *
 * <p><b>{@code captureBody(false)} 的归属</b>：规则显式声明不需要体，属于"按配置完成物化流程"，
 * 推进到 {@code BODY_MATERIALIZED}（记录的 {@code responseBody} 为 null 是预期语义），
 * 否则该规则会整体从业务查询中消失，破坏既有行为。
 *
 * <p>本类型定义在 pw-core：pw-route 负责推进阶段，pw-web-ui 的业务只读视图
 * （{@link CapturedApiCallView}）携带它，保持"pw-web-ui 不依赖 pw-route"的模块方向。
 */
public enum CaptureStage {

    /** 请求已命中采集规则并登记，尚未等到响应。 */
    MATCHED,

    /** 响应已到达并持有句柄，响应体尚未在业务线程物化。 */
    ARRIVED,

    /** 响应体已按采集策略完成处理并留存（含按配置显式不读体）。 */
    BODY_MATERIALIZED;

    /**
     * 仅凭阶段即可判定"body 已物化"的口径。
     *
     * <p>{@link CapturedApiCallView#isBodyMaterialized()} 使用本口径：未物化终态虽然对业务可见，
     * 但不得伪装成 body 已物化。
     */
    public boolean isBusinessVisible() {
        return this == BODY_MATERIALIZED;
    }

    /**
     * 业务只读可见判据：已物化，或已定案且明确记录了 body 不可读原因。
     *
     * <p>调用方必须保证传入的 reason 只来自<b>已定案</b>记录（采集侧唯一入队点满足此约束）。
     * 仍在等待物化的非终态没有 reason，不会被本判据提前放行。
     *
     * @param bodyUnavailableReason 定案时记录的 body 不可用原因；null/空白表示没有已定案原因
     * @return 是否允许进入业务只读查询
     */
    public boolean isBusinessVisible(String bodyUnavailableReason) {
        return this == BODY_MATERIALIZED
                || (bodyUnavailableReason != null && !bodyUnavailableReason.isBlank());
    }
}
