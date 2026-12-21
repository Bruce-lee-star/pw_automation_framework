package com.hsbc.cmb.hk.dbb.automation.framework.report.integration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.CapturedScreenshot;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationEvidenceSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.StepHandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@link ReportingBridge} 的 v2 实现 —— 把框架层推送落到 {@link ReportBus}。
 *
 * <p>web / route 经 {@code ReportingBridgeRegistry.get()} 取得本实现（通过
 * {@code META-INF/services} SPI 发现），从而在不依赖 pw-reports 编译期类型的前提下，
 * 把截图 / 证据 / 场景结果写入 v2 报告。本实现不引入任何 serenity 依赖。
 *
 * <p>线程语义：所有写入均经 {@link ReportBus#captureHandle()} 解析当前步骤句柄
 * （场景线程内隐式嵌套），与 {@code ReportBus} 既有并发模型一致；非步骤上下文（如场景边界）
 * 句柄为 NOOP，写入安全跳过。
 */
public final class ReportingBridgeImpl implements ReportingBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReportingBridgeImpl.class);

    /**
     * 每次调用都解析当前默认总线：运行期 {@code ReportBus.installDefault} 替换总线后，
     * 桥不能继续写旧实例（评审 P3-6）。无总线时 {@code getDefault()} 会惰性建一条，
     * 因此这里永不返回 null。
     */
    private static ReportBus bus() {
        return ReportBus.getDefault();
    }

    @Override
    public boolean isReportingActive() {
        return bus().isEnabled();
    }

    @Override
    public void attachScreenshot(CapturedScreenshot screenshot) {
        if (screenshot == null || screenshot.pngFile() == null || !screenshot.pngFile().exists()) {
            return;
        }
        try {
            byte[] png = Files.readAllBytes(screenshot.pngFile().toPath());
            bus().attachScreenshot(bus().captureHandle(), png);
        } catch (IOException e) {
            LOGGER.warn("[ReportingBridgeImpl] attachScreenshot failed for {}: {}",
                    screenshot.name(), e.toString());
        }
    }

    @Override
    public void attachHtml(String name, String htmlContent) {
        if (htmlContent == null || htmlContent.isEmpty()) {
            return;
        }
        bus().attachHtml(bus().captureHandle(), name, htmlContent);
    }

    @Override
    public void attachEvidence(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        bus().attachEvidence(text);
    }

    @Override
    public void attachEvidence(String outcomeId, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        // 归属必须由调用方在证据产生时捕获；空 id 不得回退到收尾线程 ThreadLocal / 最近活动用例。
        if (outcomeId == null || outcomeId.isBlank()) {
            LOGGER.debug("[ReportingBridgeImpl] attachEvidence skipped: explicit outcomeId missing");
            return;
        }
        bus().attachEvidenceToOutcome(outcomeId, text);
    }

    @Override
    public void recordReportData(String key, Object value) {
        if (key == null) {
            return;
        }
        bus().attachEvidence(key + " = " + (value == null ? "null" : value));
    }

    @Override
    public void recordDownloadableFile(String title, Path file) {
        if (file == null || !Files.exists(file)) {
            return;
        }
        bus().attachDownloadableFile(file);
    }

    @Override
    public void attachTrace(Path traceZip) {
        if (traceZip == null || !Files.exists(traceZip)) {
            return;
        }
        //  无当前线程句柄时不猜测用例归属；异步收尾须调用带 outcomeId 的重载。
        bus().attachTrace(bus().captureHandle(), traceZip);
    }

    @Override
    public void attachTrace(Path traceZip, String traceStartTime, String traceEndTime, long traceDurationMs) {
        if (traceZip == null || !Files.exists(traceZip)) {
            return;
        }
        bus().attachTrace(bus().captureHandle(), traceZip, traceStartTime, traceEndTime, traceDurationMs);
    }

    @Override
    public Path traceTarget() {
        //  当前线程有上下文时，直接导出到 per-case；异步收尾应使用 traceTargetByOutcomeId。
        StepHandle handle = bus().captureHandle();
        return handle.isNoop() ? null : bus().traceTarget(handle);
    }

    @Override
    public Path traceTargetByOutcomeId(String outcomeId) {
        return bus().traceTargetByOutcomeId(outcomeId);
    }

    @Override
    public Path harTarget() {
        //  当前线程有上下文时指导 HAR 落到 per-case 暂存文件；异步收尾用 harTargetByOutcomeId。
        StepHandle handle = bus().captureHandle();
        return handle.isNoop() ? null : bus().harTarget(handle);
    }

    @Override
    public Path harTargetByOutcomeId(String outcomeId) {
        return bus().harTargetByOutcomeId(outcomeId);
    }

    @Override
    public void attachHar(Path har) {
        if (har == null || !Files.exists(har)) {
            return;
        }
        bus().attachHar(bus().captureHandle(), har);
    }

    @Override
    public boolean attachHar(String outcomeId, Path har) {
        if (har == null || !Files.exists(har)) {
            return false;
        }
        // HAR 归属必须来自 context 绑定；收尾线程不得回退到 ThreadLocal / 最近活动用例。
        if (outcomeId == null || outcomeId.isBlank()) {
            return false;
        }
        return bus().attachHarToOutcome(outcomeId, har);
    }

    @Override
    public Path screenshotTarget() {
        //  指导框架把截图写进 per-case（<outputDir>/<outcomeId>/screenshots），
        //   避免 sha256 命名的截图散落在 target/reports 根目录。
        StepHandle handle = bus().captureHandle();
        if (handle.isNoop()) {
            return null;
        }
        return bus().screenshotTarget(handle);
    }

    @Override
    public Path videoTarget() {
        //  当前线程有上下文时，直接导出到 per-case；异步收尾应使用 videoTargetByOutcomeId。
        StepHandle handle = bus().captureHandle();
        return handle.isNoop() ? null : bus().videoTarget(handle);
    }

    @Override
    public Path pageSourceTarget() {
        StepHandle handle = bus().captureHandle();
        return handle.isNoop() ? null : bus().pageSourceTarget(handle);
    }

    @Override
    public void attachPageSource(java.nio.file.Path html) {
        if (html == null || !java.nio.file.Files.exists(html)) {
            return;
        }
        bus().attachPageSource(bus().captureHandle(), html);
    }

    @Override
    public Path videoTargetByOutcomeId(String outcomeId) {
        return bus().videoTargetByOutcomeId(outcomeId);
    }

    @Override
    public void attachVideo(Path video) {
        if (video == null || !Files.exists(video)) {
            return;
        }
        //  无当前线程句柄时不猜测用例归属；异步收尾须调用带 outcomeId 的重载。
        bus().attachVideo(bus().captureHandle(), video);
    }

    @Override
    public String currentOutcomeId() {
        StepHandle handle = bus().captureHandle();
        return handle.isNoop() ? null : handle.outcomeId();
    }

    @Override
    public void attachVideo(String outcomeId, Path video) {
        if (video == null || !Files.exists(video)) {
            return;
        }
        //  显式 outcomeId（来自 context 绑定）→ 收尾线程也能精确归属，不再依赖 ThreadLocal 句柄 /
        //    全局"活动用例"最佳努力；id 缺失时回落句柄解析（既有语义）。
        if (outcomeId != null) {
            bus().attachVideoToOutcome(outcomeId, video);
            return;
        }
        bus().attachVideo(bus().captureHandle(), video);
    }

    @Override
    public void attachTrace(String outcomeId, Path traceZip) {
        if (traceZip == null || !Files.exists(traceZip)) {
            return;
        }
        if (outcomeId != null) {
            bus().attachTraceToOutcome(outcomeId, traceZip, null, null, 0L);
            return;
        }
        bus().attachTrace(bus().captureHandle(), traceZip);
    }

    @Override
    public void attachTrace(String outcomeId, Path traceZip,
                           String traceStartTime, String traceEndTime, long traceDurationMs) {
        if (traceZip == null || !Files.exists(traceZip)) {
            return;
        }
        if (outcomeId != null) {
            bus().attachTraceToOutcome(outcomeId, traceZip, traceStartTime, traceEndTime, traceDurationMs);
            return;
        }
        bus().attachTrace(bus().captureHandle(), traceZip, traceStartTime, traceEndTime, traceDurationMs);
    }

    @Override
    public void recordRouteRegistration(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        bus().recordRouteRegistration(line);
    }

    @Override
    public void recordApiOperation(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        bus().recordApiOperation(line);
    }

    @Override
    public String currentStepId() {
        return bus().activeStepId();
    }

    @Override
    public void recordApiOperation(ApiOperationRecord record) {
        if (record == null) {
            return;
        }
        bus().recordApiOperation(record);
    }

    /**
     * 迁移证据通道：转发给 {@link MigrationEvidenceSink}（脱敏 + sidecar + 分片落盘）。
     *
     * <p>与 {@link #recordApiOperation(ApiOperationRecord)} 完全并行——前者进单次调用明细，
     * 后者进迁移快照。开关判断在 {@code pw-api-core} 侧已完成，这里不再判一次，避免两处口径分叉。</p>
     */
    @Override
    public void recordApiEvidence(ApiCallEvidence evidence) {
        if (evidence == null) {
            return;
        }
        MigrationEvidenceSink.getDefault().record(evidence);
    }

    @Override
    public void recordApiOperation(String stepId, String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        if (stepId == null || stepId.isBlank()) {
            bus().recordApiOperation(line);
            return;
        }
        bus().recordApiOperationByStep(stepId, line);
    }

    @Override
    public void recordApiOperation(String stepId, ApiOperationRecord record) {
        if (record == null) {
            return;
        }
        if (stepId == null || stepId.isBlank()) {
            bus().recordApiOperation(record);
            return;
        }
        bus().recordApiOperationByStep(stepId, record);
    }

    @Override
    public void recordScenario(String scenarioName, String result, long durationMs) {
        bus().attachEvidence("SCENARIO: " + (scenarioName == null ? "" : scenarioName)
                + " result=" + result + " durationMs=" + durationMs);
    }

    @Override
    public void flushPendingApiOperations() {
        //  v2 的 API 操作证据由 NetworkEvidenceBridge 自治写入，无需主线程冲刷
    }

    @Override
    public void discardPendingApiOperations() {
        //  v2 无独立待报告队列，no-op
    }
}
