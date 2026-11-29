package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.OutcomeIdFactory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.DownloadRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.FailureCause;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestAttachment;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单用例录制会话——每 scenario 一个，由 {@link ReportBus} 按 outcomeId 索引。
 *
 * <p>线程模型：步骤树只由场景线程顺序写（Cucumber 不变式：同 scenario 的 hook/step/glue
 * 同线程顺序执行）；evidence / apiOperations 允许异步线程通过显式句柄追加，故用
 * 写时复制列表 + 有界丢弃。句柄目标 {@code stepIndex} 用 ConcurrentHashMap。
 */
final class RecordingSession {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault());

    private final String outcomeId;
    private final String feature;
    private final String scenario;
    private final List<String> tags;
    private final String featurePath;
    /** 与 ReportBus 共用同一个脱敏器：轮次快照的失败信息口径必须与主 JSON 完全一致。 */
    private final ScrubGate scrub;
    /** 报告输出根：重跑覆盖前把上一轮产物归档到 attempt-&lt;n&gt;/。 */
    private final java.nio.file.Path outputDir;

    private final List<TestStep> rootSteps = new CopyOnWriteArrayList<>();
    private final Map<String, TestStep> stepIndex = new ConcurrentHashMap<>();
    private final Map<String, Long> stepStartMs = new ConcurrentHashMap<>();
    private final List<String> evidence = new CopyOnWriteArrayList<>();
    private final List<String> apiOperations = new CopyOnWriteArrayList<>();
    /** 结构化 REST 请求（与 apiOperations 并行；入 bus 前已经 ScrubGate 脱敏）。 */
    private final List<ApiOperationRecord> apiRequests = new CopyOnWriteArrayList<>();
    /** API 监控失败条目（独立于 apiOperations：这里只收失败，monitor-failures.html 数据源）。 */
    private final List<String> apiMonitorFailures = new CopyOnWriteArrayList<>();
    /**
     * RouteDsl 路由注册（API 注册）行；<b>用例级兜底</b>——注册发生在步骤上下文时归位到
     * {@code TestStep#routeRegistrations}，非步骤上下文（钩子等）才落本列表。
     */
    private final List<String> routeRegistrations = new CopyOnWriteArrayList<>();
    private final List<TestAttachment> attachments = new CopyOnWriteArrayList<>();
    /** 挂载到报告的下载文件（{@link DownloadRecord}）；对应 per-case 报告「Downloads」Tab。 */
    private final List<DownloadRecord> downloads = new CopyOnWriteArrayList<>();
    private volatile String tracePath;
    /** 场景录屏相对路径（{@code <outcomeId>/records/<name>.webm}），未采集到时保持 null。 */
    private volatile String videoPath;
    /** 失败时页面源码快照相对路径（{@code <outcomeId>/page-source.html}），未采集到时保持 null。 */
    private volatile String pageSourcePath;
    /** trace 录制窗口起点（{@code HH:mm:ss.SSS}），未提供时保持 null。 */
    private volatile String traceStartTime;
    /** trace 录制窗口终点（{@code HH:mm:ss.SSS}），未提供时保持 null。 */
    private volatile String traceEndTime;
    /** trace 录制时长（毫秒；0 表示未知）。 */
    private volatile long traceDurationMs;
    private final List<String> consoleOutput = new CopyOnWriteArrayList<>();
    private final List<String> consoleError = new CopyOnWriteArrayList<>();
    private final AtomicInteger stepCounter = new AtomicInteger();
    private final AtomicInteger screenshotCounter = new AtomicInteger();

    /** 手工用例标记（标签 @manual）：不执行、报告记录为手工。 */
    private volatile boolean manual;
    /** 浏览器控制台输出（page console，脱敏，完整保留）。additive-only。 */
    private final List<String> browserConsole = new CopyOnWriteArrayList<>();
    /** 浏览器错误（page-error，脱敏，完整保留）。additive-only。 */
    private final List<String> browserErrors = new CopyOnWriteArrayList<>();

    private final long startTimeMs = FrameworkClock.currentTimeMillis();
    /**
     * 首次执行的开始时刻。rerun 轮次覆盖同一用例时由上一轮继承
     * （{@link #inheritRunHistory}），使报告运行窗口的 Started 仍落在首轮。
     */
    private volatile long firstStartTimeMs = startTimeMs;
    /** 该用例被执行过的次数（1 = 未重跑）。 */
    private volatile int attemptCount = 1;
    /** 每轮执行结果历史（1..attemptCount），rerun 覆盖时从上一轮继承后追加本轮。 */
    private final List<AttemptRecord> attemptHistory = new CopyOnWriteArrayList<>();
    private volatile long endTimeMs;
    private volatile long durationOverride;
    private volatile TestResult result;
    private volatile Throwable error;
    /** @Before hook 失败（首个失败优先）——用例级根因，优先于步骤失败。 */
    private volatile Throwable rootFailure;
    // ---- Scenario Outline 一等模型（additive；默认不设 → 投影省略） ----
    private volatile boolean scenarioOutline;
    private volatile String outlineKey;
    private volatile List<String> exampleHeaders;
    private volatile List<String> exampleValues;
    private volatile int exampleRowNumber = -1;

    RecordingSession(String outcomeId, String feature, String scenario, List<String> tags,
                     String featurePath, ScrubGate scrub, java.nio.file.Path outputDir) {
        this.outcomeId = outcomeId;
        this.feature = feature;
        this.scenario = scenario;
        this.tags = tags == null ? List.of() : List.copyOf(tags);
        this.featurePath = featurePath;
        this.scrub = scrub == null ? ScrubGate.defaults() : scrub;
        this.outputDir = outputDir;
    }

    String outcomeId() {
        return outcomeId;
    }

    // ---------------------------------------------------------------- steps

    /** 新建步骤并挂到 parent 之下（parent 为 null 或 case 级 → 根层）。返回带 stepId 的 POJO。 */
    TestStep newStep(String description, Integer lineNumber, StepHandle parent) {
        TestStep step = new TestStep();
        step.setStepId("s" + stepCounter.incrementAndGet());
        step.setDescription(description);
        step.setLineNumber(lineNumber);
        step.setStartTime(ISO.format(FrameworkClock.instant()));
        if (parent != null && parent.stepId() != null) {
            TestStep p = stepIndex.get(parent.stepId());
            if (p != null) {
                p.getChildren().add(step);
            } else {
                rootSteps.add(step);
            }
        } else {
            rootSteps.add(step);
        }
        stepIndex.put(step.getStepId(), step);
        stepStartMs.put(step.getStepId(), FrameworkClock.currentTimeMillis());
        return step;
    }

    void finishStep(String stepId, TestResult result, Throwable error) {
        TestStep step = stepForWrite(stepId);
        if (step == null) {
            return;
        }
        step.setResult(result);
        Long start = stepStartMs.get(stepId);
        step.setDuration(start == null ? 0L : Math.max(0L, FrameworkClock.currentTimeMillis() - start));
        if (error != null) {
            FailureCause cause = FailureCause.from(error);
            step.setException(cause);
        }
    }

    /** 按 stepId 取步骤 POJO（截图挂载 / 收尾共用）。 */
    TestStep stepForWrite(String stepId) {
        return stepIndex.get(stepId);
    }

    // ---------------------------------------------------------------- evidence / api

    void appendEvidence(String scrubbedLine) {
        evidence.add(scrubbedLine);
    }

    void appendStepEvidence(String stepId, String scrubbedLine) {
        TestStep step = stepIndex.get(stepId);
        if (step == null) {
            appendEvidence(scrubbedLine);
            return;
        }
        step.getEvidence().add(scrubbedLine);
    }

    /**
     * API 操作记录：若已知所属步骤（{@code stepId} 非 null 且该步骤存在）则归位到步骤级，
     * 否则回落用例级列表（脱敏）。全部完整保留，不设上限。
     */
    void appendApiOperation(String stepId, String scrubbedLine) {
        TestStep step = (stepId != null) ? stepIndex.get(stepId) : null;
        if (step != null) {
            step.getApiOperations().add(scrubbedLine);
        } else {
            apiOperations.add(scrubbedLine);
        }
    }

    /** 结构化 REST 请求：归位规则与 {@link #appendApiOperation(String, String)} 完全一致。 */
    void appendApiOperation(String stepId, ApiOperationRecord scrubbedRecord) {
        if (scrubbedRecord == null) {
            return;
        }
        TestStep step = (stepId != null) ? stepIndex.get(stepId) : null;
        if (step != null) {
            step.getApiRequests().add(scrubbedRecord);
        } else {
            apiRequests.add(scrubbedRecord);
        }
    }

    /** API 监控失败条目：用例级（监控失败是端点级事实，不挂步骤树）。完整保留。 */
    void appendApiMonitorFailure(String scrubbedLine) {
        apiMonitorFailures.add(scrubbedLine);
    }

    /**
     * RouteDsl 路由注册（API 注册）行：注册发生在哪个步骤就归到哪个步骤
     * （{@code stepId} 为 null 或步骤不存在 → 回落用例级列表，如 {@code @Before} 钩子内注册）。
     * 完整保留，不设上限。
     */
    void appendRouteRegistration(String stepId, String scrubbedLine) {
        TestStep step = (stepId != null) ? stepIndex.get(stepId) : null;
        if (step != null) {
            step.getRouteRegistrations().add(scrubbedLine);
        } else {
            routeRegistrations.add(scrubbedLine);
        }
    }

    // ---------------------------------------------------------------- console

    /** 用例级控制台输出（stdout/stderr 经 ScrubGate 脱敏后入此）。console 不设行数上限，完整保留。 */
    void appendConsole(boolean isError, String scrubbedLine) {
        (isError ? consoleError : consoleOutput).add(scrubbedLine);
    }

    /** 步骤级控制台输出：归到指定步骤；步骤不存在则降级到用例级。不设上限。 */
    void appendStepConsole(String stepId, boolean isError, String scrubbedLine) {
        TestStep step = stepIndex.get(stepId);
        if (step == null) {
            appendConsole(isError, scrubbedLine);
            return;
        }
        (isError ? step.getConsoleError() : step.getConsoleOutput()).add(scrubbedLine);
    }

    /** 标注本 case 为手工用例（标签 @manual）：不执行、报告记录为手工。 */
    void markManual() {
        this.manual = true;
    }

    /** 浏览器控制台输出（page console / page-error，经脱敏入此）。不设上限，完整保留。 */
    void appendBrowserConsole(boolean isError, String scrubbedLine) {
        (isError ? browserErrors : browserConsole).add(scrubbedLine);
    }

    // ---------------------------------------------------------------- attachments

    void appendAttachment(TestAttachment attachment) {
        attachments.add(attachment);
    }

    void appendDownload(DownloadRecord download) {
        downloads.add(download);
    }

    void appendStepAttachment(String stepId, TestAttachment attachment) {
        TestStep step = stepIndex.get(stepId);
        if (step != null) {
            step.getAttachments().add(attachment);
        }
    }

    void setTracePath(String path) {
        this.tracePath = path;
    }

    void setVideoPath(String path) {
        this.videoPath = path;
    }

    void setPageSourcePath(String path) {
        this.pageSourcePath = path;
    }

    /**
     * 登记 trace 录制窗口（起止时刻 + 时长）。任一时点为 {@code null} 表示采集方未提供窗口，
     * 报告侧相应省略该行，不影响 path / 播放按钮。
     */
    void setTraceMeta(String startTime, String endTime, long durationMs) {
        if (startTime != null) {
            this.traceStartTime = startTime;
        }
        if (endTime != null) {
            this.traceEndTime = endTime;
        }
        if (durationMs > 0) {
            this.traceDurationMs = durationMs;
        }
    }

    // ---------------------------------------------------------------- screenshots

    /**
     * 可读截图名：无步骤描述时 {@code step-NNN.png}；有描述时 {@code step-NNN-<slug>.png}
     * （序号按采集顺序、三位零填充、超 999 自然进位；slug 由步骤描述折叠而来，更易认）。
     */
    String nextScreenshotName(String stepDescription) {
        int n = screenshotCounter.incrementAndGet();
        String slug = screenshotSlug(stepDescription);
        if (slug.isEmpty()) {
            return String.format(Locale.ROOT, "step-%03d.png", n);
        }
        return String.format(Locale.ROOT, "step-%03d-%s.png", n, slug);
    }

    /** 步骤描述 → 文件名字符串：小写、非 {@code [a-z0-9]} 段折叠为单个 {@code -}、去首尾 {@code -}、截断 60；空则 ""。 */
    private static String screenshotSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), 60));
        boolean pendingDash = false;
        for (int i = 0; i < lower.length() && sb.length() < 60; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                if (pendingDash && sb.length() > 0) {
                    sb.append('-');
                }
                pendingDash = false;
                sb.append(c);
            } else {
                pendingDash = true;
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- lifecycle

    void recordRootFailure(Throwable t) {
        if (t != null && rootFailure == null) {
            rootFailure = t;
        }
    }

    /** 标注本 case 为 Scenario Outline 行（供 OutlineAggregator 分组聚合）。 */
    void markOutline(String outlineKey, List<String> exampleHeaders, List<String> exampleValues,
                     int exampleRowNumber) {
        this.scenarioOutline = true;
        this.outlineKey = outlineKey;
        this.exampleHeaders = exampleHeaders;
        this.exampleValues = exampleValues;
        this.exampleRowNumber = exampleRowNumber;
    }

    void finish(TestResult result, Throwable error, long durationMs) {
        this.endTimeMs = FrameworkClock.currentTimeMillis();
        this.result = result;
        if (error != null) {
            this.error = error;
        }
        if (durationMs <= 0) {
            durationMs = endTimeMs - startTimeMs;
        }
        this.durationOverride = durationMs;
        recordAttempt();
    }

    /** 把当前这一轮的结果与完整证据快照追加进历史（attempt 号取当前 attemptCount）。 */
    private void recordAttempt() {
        AttemptRecord rec = metadataRecord(attemptCount,
                result == null ? null : result.name(),
                ISO.format(Instant.ofEpochMilli(startTimeMs)),
                ISO.format(Instant.ofEpochMilli(endTimeMs)),
                durationOverride);
        attemptHistory.add(rec);
        attachCurrentSnapshot(rec);
    }

    /** 生成 attempt 元数据记录（不含证据快照，避免快照投影时递归追加历史）。 */
    private static AttemptRecord metadataRecord(int attempt, String result, String start,
                                                String end, long duration) {
        AttemptRecord rec = new AttemptRecord();
        rec.setAttempt(attempt);
        rec.setResult(result);
        rec.setStartTime(start);
        rec.setEndTime(end);
        rec.setDuration(duration);
        return rec;
    }

    /** 把当前 session 的完整证据投影挂到 attempt 记录上（快照的 attemptHistory 刻意置空）。 */
    private void attachCurrentSnapshot(AttemptRecord rec) {
        TestOutcome snapshot = toOutcome(scrub);
        snapshot.setAttemptHistory(new CopyOnWriteArrayList<>());
        rec.setOutcome(snapshot);
    }

    /**
     * rerun 轮次覆盖同一用例时，继承上一轮的「首次开始时刻」、执行次数与全部 attempt 历史，
     * 并把上一轮产物归档到 {@code <outcomeId>/attempt-<n>/}。
     *
     * <p>步骤/API/日志等证据保存在上一轮 {@link AttemptRecord#getOutcome()} 快照中，故可完整继承；
     * 当前 session 仍是全新的，重跑轮的产物不会混入上一轮。</p>
     */
    void inheritRunHistory(RecordingSession previous) {
        if (previous == null) {
            return;
        }
        this.firstStartTimeMs = previous.firstStartTimeMs;
        this.attemptCount = previous.attemptCount + 1;
        // 继承上一轮已 finish 的全部结果历史，随后本轮 finish() 再追加一条，
        // 得到 1..attemptCount 的完整 per-round 序列（供 index 柱状图精确统计每轮成败）。
        if (previous.attemptHistory != null && !previous.attemptHistory.isEmpty()) {
            this.attemptHistory.addAll(previous.attemptHistory);
        } else if (previous.result != null) {
            // 兜底：上一轮未走标准 finish（异常路径）但已有结果，补其当前轮。
            AttemptRecord rec = metadataRecord(previous.attemptCount, previous.result.name(),
                    ISO.format(Instant.ofEpochMilli(previous.startTimeMs)),
                    ISO.format(Instant.ofEpochMilli(previous.endTimeMs == 0
                            ? previous.startTimeMs : previous.endTimeMs)),
                    previous.durationOverride);
            TestOutcome snapshot = previous.toOutcome(scrub);
            snapshot.setAttemptHistory(new CopyOnWriteArrayList<>());
            rec.setOutcome(snapshot);
            this.attemptHistory.add(rec);
        }
        archivePreviousRound(previous);
    }

    /** 归档上一轮已落盘的产物；任何 IO 失败都只告警，绝不阻断重跑。 */
    private void archivePreviousRound(RecordingSession previous) {
        if (outputDir == null) {
            return;
        }
        AttemptRecord last = null;
        for (AttemptRecord r : previous.attemptHistory) {
            if (r.getAttempt() == previous.attemptCount) {
                last = r;
            }
        }
        if (last == null || last.getOutcome() == null) {
            return;
        }
        archiveArtifacts(last.getOutcome(), previous.attemptCount);
    }

    /**
     * 把共用目录里的上一轮产物复制到 attempt 子目录，并改写快照里的引用路径。
     *
     * <p>截图文件名只有basename（模板以 screenshots/ 为基准），故保留其原始值，
     * 由轮次页的 screenshotBase 指向 attempt 子目录；trace/video/pageSource/download
     * 存的是运行根相对路径，这里直接改写到归档副本。</p>
     */
    private void archiveArtifacts(TestOutcome snapshot, int attempt) {
        String id = snapshot.getOutcomeId() == null ? outcomeId : snapshot.getOutcomeId();
        String relPrefix = id + "/attempt-" + attempt + "/";
        Path caseDir = outputDir.resolve(id);
        Path attemptDir = caseDir.resolve("attempt-" + attempt);
        try {
            java.nio.file.Files.createDirectories(attemptDir);
            copyScreenshots(snapshot, caseDir.resolve("screenshots"),
                    attemptDir.resolve("screenshots"));
            String trace = copyArtifact(relPrefix, outputDir.resolve(snapshot.getTracePath() == null
                    ? "" : snapshot.getTracePath()), attemptDir.resolve("trace.zip"));
            if (trace != null) {
                snapshot.setTracePath(trace);
            }
            copyNamedArtifacts(snapshot.getVideoPath(), outputDir, attemptDir.resolve("records"),
                    relPrefix + "records/", path -> snapshot.setVideoPath(path));
            String pageSource = copyArtifact(relPrefix,
                    outputDir.resolve(snapshot.getPageSourcePath() == null
                            ? "" : snapshot.getPageSourcePath()),
                    attemptDir.resolve("page-source.html"));
            if (pageSource != null) {
                snapshot.setPageSourcePath(pageSource);
            }
            archiveDownloads(snapshot, relPrefix, attemptDir);
        } catch (Throwable t) {
            org.slf4j.LoggerFactory.getLogger(RecordingSession.class)
                    .warn("archive attempt {} artifacts failed for {}", attempt, id, t);
        }
    }

    /** 只复制快照实际引用的截图，避免把同名覆盖后的其它轮次文件混进归档目录。 */
    private void copyScreenshots(TestOutcome snapshot, Path sourceDir, Path targetDir) {
        List<String> names = new ArrayList<>();
        collectScreenshots(snapshot.getTestSteps(), names);
        for (String name : names) {
            String safe = java.nio.file.Path.of(name).getFileName().toString();
            Path source = sourceDir.resolve(safe);
            if (java.nio.file.Files.isRegularFile(source)) {
                copyFile(source, targetDir.resolve(safe));
            }
        }
    }

    private void collectScreenshots(List<TestStep> steps, List<String> out) {
        if (steps == null) {
            return;
        }
        for (TestStep step : steps) {
            if (step == null) {
                continue;
            }
            if (step.getScreenshot() != null && !step.getScreenshot().isBlank()) {
                out.add(step.getScreenshot());
            }
            collectScreenshots(step.getChildren(), out);
        }
    }

    /** 归档 trace / pageSource 这类目标文件名固定的产物。 */
    private String copyArtifact(String relPrefix, Path source, Path target) {
        if (source == null || !java.nio.file.Files.isRegularFile(source)) {
            return null;
        }
        copyFile(source, target);
        return relPrefix + target.getFileName();
    }

    /** 归档录屏这类文件名由采集方决定的产物。 */
    private void copyNamedArtifacts(String relativePath, Path root, Path targetDir,
                                    String relPrefix, java.util.function.Consumer<String> onCopied) {
        if (relativePath == null || relativePath.isBlank()) {
            return;
        }
        Path source = root.resolve(relativePath);
        if (!java.nio.file.Files.isRegularFile(source)) {
            return;
        }
        String name = source.getFileName().toString();
        copyFile(source, targetDir.resolve(name));
        onCopied.accept(relPrefix + name);
    }

    /** 归档下载文件，并让快照的 relativePath 指向归档副本（fileName 保持不变，便于页面展示）。 */
    private void archiveDownloads(TestOutcome snapshot, String relPrefix, Path attemptDir) {
        List<DownloadRecord> downloads = snapshot.getDownloads();
        if (downloads == null || downloads.isEmpty()) {
            return;
        }
        List<DownloadRecord> archived = new ArrayList<>();
        for (DownloadRecord d : downloads) {
            String name = d.fileName() == null ? "" : java.nio.file.Path.of(d.fileName()).getFileName().toString();
            Path source = d.relativePath() == null ? null : outputDir.resolve(d.relativePath());
            if (!name.isEmpty() && source != null && java.nio.file.Files.isRegularFile(source)) {
                copyFile(source, attemptDir.resolve(name));
            }
            archived.add(new DownloadRecord(d.title(), d.fileName(),
                    !name.isEmpty() && source != null && java.nio.file.Files.isRegularFile(source)
                            ? relPrefix + name : d.relativePath(),
                    d.timestamp()));
        }
        snapshot.setDownloads(archived);
    }

    private static void copyFile(Path source, Path target) {
        try {
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.copy(source, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            org.slf4j.LoggerFactory.getLogger(RecordingSession.class)
                    .warn("artifact copy {} -> {} failed", source, target, t);
        }
    }

    boolean isFinished() {
        return result != null;
    }

    // ---------------------------------------------------------------- projection

    /** 投影为 JSON POJO；{@code scrub} 用于失败信息脱敏（失败消息同样是证据，R3）。 */
    TestOutcome toOutcome(ScrubGate scrub) {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId(outcomeId);
        o.setName(scenario);
        o.setTitle(scenario);
        o.setUserStory(new UserStory(feature, featureDisplayName(), featurePath));
        o.setTags(tags);
        o.setResult(result);
        o.setStartTime(ISO.format(Instant.ofEpochMilli(startTimeMs)));
        o.setFirstStartTime(ISO.format(Instant.ofEpochMilli(firstStartTimeMs)));
        o.setAttempt(attemptCount);
        // 投影每轮历史；若 session 未走 finish（collectOutcomes 对未结束 session 直接投影）且历史为空，
        // 补一条当前快照，保证 attemptHistory 至少有与本轮一致的一条结果。
        if (attemptHistory.isEmpty() && result != null) {
            recordAttempt();
        }
        o.setAttemptHistory(attemptHistory);
        o.setEndTime(ISO.format(Instant.ofEpochMilli(endTimeMs == 0 ? FrameworkClock.currentTimeMillis() : endTimeMs)));
        o.setDuration(durationOverride > 0 ? durationOverride : Math.max(0L, endTimeMs - startTimeMs));
        o.setTestSteps(rootSteps);
        o.setEvidence(evidence);
        o.setApiOperations(apiOperations);
        o.setApiRequests(apiRequests);
        o.setApiMonitorFailures(apiMonitorFailures);
        o.setRouteRegistrations(routeRegistrations);
        o.setAttachments(attachments);
        o.setDownloads(downloads);
        o.setConsoleOutput(consoleOutput);
        o.setConsoleError(consoleError);
        o.setManual(manual);
        o.setBrowserConsole(browserConsole);
        o.setBrowserErrors(browserErrors);
        o.setTracePath(tracePath);
        o.setVideoPath(videoPath);
        o.setPageSourcePath(pageSourcePath);
        o.setTraceStartTime(traceStartTime);
        o.setTraceEndTime(traceEndTime);
        o.setTraceDurationMs(traceDurationMs);
        if (scenarioOutline) {
            o.setScenarioOutline(Boolean.TRUE);
            o.setOutlineKey(outlineKey);
            o.setExampleHeaders(exampleHeaders);
            o.setExampleValues(exampleValues);
            o.setExampleRowNumber(exampleRowNumber >= 0 ? exampleRowNumber : null);
        }

        Throwable effective = rootFailure != null ? rootFailure : error;
        if (effective != null) {
            FailureCause cause = FailureCause.from(effective);
            String message = scrub.scrubLine(cause.getMessage());
            cause.setMessage(message);
            o.setTestFailureCause(cause);
            o.setTestFailureMessage(message);
            o.setTestFailureClassname(effective.getClass().getName());
            o.setTestFailureSummary(scrub.scrubStackTrace(toStackTrace(effective)));
        }
        return o;
    }

    /**
     * feature 展示名：取路径末段的完整文件名（含 {@code .feature}）。
     *
     * <p>与 {@code feature}（= storyName，稳定分组键 / slug 来源）刻意分离：
     * featurePath 缺失时才回退 {@code feature}，不再从展示名里抹掉扩展名。
     */
    private String featureDisplayName() {
        if (featurePath == null || featurePath.isBlank()) {
            return "feature";
        }
        return OutcomeIdFactory.featureFileName(featurePath);
    }

    private static String toStackTrace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
