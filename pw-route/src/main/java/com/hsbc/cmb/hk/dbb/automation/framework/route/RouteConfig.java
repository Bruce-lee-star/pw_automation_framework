package com.hsbc.cmb.hk.dbb.automation.framework.route;

/**
 * Route 运行时默认常量（纯常量表，无常驻实例）。
 *
 * <p>默认值面向企业级稳定性：挂起额度、IO 并发、预算并发都取保守值——
 * 越界行为一律 fail-open（fallback 放行），不会因配置失误阻塞业务请求。</p>
 *
 * <p>采集范围与响应体阈值由 {@code ConfigRegistry} 声明、{@code ConfigReader} 解析，
 * {@link RouteCapturePolicy} 在 RouteRuntime 构造期按「环境变量 → 系统属性 → 配置文件属性 → 默认值」
 * 解析一次并冻结（故运行期改配置需新 runtime）。</p>
 */
public final class RouteConfig {

    /** 每 context 最多同时挂起（等待 IO 延迟终结）的请求数。 */
    public static final int DEFAULT_MAX_PENDING = 16;
    /** GuardedRunner 最大并发（同步 fetch / pattern 重装类操作）。 */
    public static final int DEFAULT_GUARDED_RUNNER_MAX_CONCURRENT = 8;
    /** 挂起 claim 的超龄阈值（秒）：超过即被巡检强制 fallback。须大于 fetch 超时（30s）。 */
    public static final long DEFAULT_IO_AWAIT_TIMEOUT_SECONDS = 35L;
    /** 巡检周期（毫秒）。 */
    public static final long DEFAULT_SWEEP_INTERVAL_MS = 2_000L;
    /** 每 context 采集队列上限（条；超出丢弃新记录并计数，防内存失控）。 */
    public static final int DEFAULT_MAX_CAPTURED = 1_000;
    /** 未响应采集请求的超时定案窗口（毫秒，30s；与 monitor 默认超时一致）。 */
    public static final long DEFAULT_CAPTURE_TIMEOUT_MS = 30_000L;
    /** 采集范围默认值：只采 MONITOR；true 时追加 DELAY / MODIFY / MOCK（显式 .capture() 始终强制采集）。 */
    public static final boolean DEFAULT_CAPTURE_ALL_TYPES = false;
    /** 响应体内联阈值（字节）：不超过即原字节持内存。 */
    public static final int DEFAULT_CAPTURE_INLINE_MAX_BYTES = 262_144;
    /** 响应体文本型 gzip 上限（字节）：不超过即 gzip 持内存，否则落盘临时文件。 */
    public static final int DEFAULT_CAPTURE_GZIP_MAX_BYTES = 8_388_608;
    /** MONITOR 响应体<b>断言</b>上限（字节，默认 2 MB）：超限的 body 不再整体物化解析
     *  （JSONPath/包含/正则），自动降级为仅 status/headers 断言并记 inconclusive
     *  （{@code body-assert-skipped: too-large}）——不误判、不假绿、可观测。
     *  <b>与采集留存无关</b>：capture 侧仍整存不截断（{@link #DEFAULT_CAPTURE_GZIP_MAX_BYTES} 之上落盘），
     *  业务仍可取原始字节。 */
    public static final int DEFAULT_ASSERT_BODY_MAX_BYTES = 2_097_152;

    private RouteConfig() {
    }
}