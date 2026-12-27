package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ScrubGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 迁移证据落盘（{@code pw-reports} 侧的唯一实现）。
 *
 * <p>职责链：<b>脱敏 → sidecar → 分片追加 → 退出时合并</b>。闸门只在这里出现（不变量 I2），
 * 目录只由 {@code pw.report.output} 决定（{@link PwReportsConfig}）。</p>
 *
 * <p>并发模型：每个线程持有自己的 part 文件与写入器，文件名含 {@code pid + threadId + seq}，
 * 因此并行写入天然互不覆盖；达到固定 flush 阈值（默认 200 条）即 flush 并换新分片。
 * JVM 退出时由 shutdown hook 合并成 {@code snapshot.json} 并删除分片。</p>
 *
 * <p>失败语义：采集异常只累加 {@code captureError} 计数，<b>不抛出</b>——绝不改变被测 API 的断言
 * 结果；比对器据 {@code captureError > 0} 把整体 verdict 降为 {@code INCONCLUSIVE}。</p>
 */
public final class MigrationEvidenceSink {

    private static final Logger LOGGER = LoggerFactory.getLogger(MigrationEvidenceSink.class);

    /** 快照 schema 版本；1.x（512 字符摘要模型）不兼容。 */
    public static final String SCHEMA_VERSION = "3.0";

    /** 扩展注入的 Reactor 根路径，仅用于派生模块目录键（内部协议，不是用户配置）。 */
    public static final String REACTOR_ROOT_PROPERTY = "pw.internal.reactor.root";

    /**
     * 运行级 schema 版本：{@code run.json} 的形态（run + cases 两层），与逐条记录的
     * {@link #SCHEMA_VERSION} 同步演进；报告读取时按它决定走哪套字段。
     */

    private static final MigrationEvidenceSink DEFAULT = new MigrationEvidenceSink();

    private final Object lock = new Object();
    private final AtomicLong captureErrors = new AtomicLong();
    /** 从 meta.json 继承的历史采集错误；跨 JVM / 新 sink 实例不再归零。 */
    private volatile long persistedCaptureErrors;
    private volatile boolean captureErrorsLoaded;
    private final AtomicLong recordCount = new AtomicLong();
    private final AtomicLong partSeq = new AtomicLong();
    private final AtomicLong orderSeq = new AtomicLong();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ThreadLocal<Part> parts = ThreadLocal.withInitial(this::newPart);
    /** 所有仍打开的分片：分片是 per-thread 的，合并时必须能一次关掉"别人的"分片。 */
    private final Set<Part> openParts = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private volatile Path roleDir;
    private volatile Path runDir;
    private volatile String runId;
    private volatile Role resolvedRole;
    private volatile boolean hookRegistered;
    /** Test-only overrides; production always uses fixed defaults. */
    private volatile Integer previewBytesOverride;
    private volatile Integer flushRecordsOverride;
    private volatile Integer bodyMaxBytesOverride;
    /** 运行级事件来源（总线存在时装配）；没有它时 case 维度退化为按 caseId 聚合。 */
    private volatile MigrationRunListener runListener;

    private MigrationEvidenceSink() {
    }

    public static MigrationEvidenceSink getDefault() {
        return DEFAULT;
    }

    /** 是否已经写出过至少一条记录（供测试与自检判断"是否真的采到了"）。 */
    public long recordedCount() {
        return recordCount.get();
    }

    /** 采集失败计数（历史持久化 + 本进程增量）；>0 时比对器必须把 verdict 降为 INCONCLUSIVE。 */
    public long captureErrorCount() {
        return persistedCaptureErrors + captureErrors.get();
    }

    /**
     * 采集一条证据：脱敏 → 正文旁路落盘 → 追加分片。
     *
     * @param evidence 原始证据；{@code null} 忽略
     */
    public void record(ApiCallEvidence evidence) {
        if (evidence == null) {
            return;
        }
        try {
            ensureInitialized();
            ApiCallEvidence scrubbed = new ScrubGate(
                    PwReportsConfig.load().getExtraScrubPatterns(), 256).scrub(evidence);
            BodySidecarStore store = new BodySidecarStore(roleDir, previewBytes());
            ObjectNode record = toRecord(scrubbed, store, currentCaseAttempt());
            append(record);
        } catch (Throwable t) {
            long total = captureErrors.incrementAndGet();
            LOGGER.debug("[migration] failed to persist evidence ({} total, test result unaffected): {}",
                    total, t.toString());
        }
    }

    /** 从总线读取当前用例 attempt；纯 API 进程无总线/无会话时按 1 兜底。 */
    private int currentCaseAttempt() {
        try {
            return Math.max(1, ReportBus.installed().currentCaseAttempt());
        } catch (RuntimeException ex) {
            return 1;
        }
    }

    /** 把证据序列化成快照记录（字段组与设计 §9.2 对齐，空值不省略字段组）。 */
    private ObjectNode toRecord(ApiCallEvidence e, BodySidecarStore store, int caseAttempt) {
        ObjectNode record = mapper.createObjectNode();
        record.put("runId", runId);
        record.put("caseId", e.getCaseId());
        record.put("logicalCaseKey", e.getLogicalCaseKey() == null ? "" : e.getLogicalCaseKey());
        record.put("caseAttempt", Math.max(1, caseAttempt));
        record.put("stepId", e.getStepId());
        record.put("occurrenceIndex", e.getOccurrenceIndex());
        record.put("order", orderSeq.incrementAndGet());
        record.put("startedAt", blankToEmpty(e.getStartedAt()));
        record.put("finishedAt", blankToEmpty(e.getFinishedAt()));
        record.put("entityName", e.getEntityName());
        record.put("method", e.getMethod());
        record.put("basePath", e.getBasePath());
        record.put("endpoint", e.getEndpoint());
        record.put("url", e.getUrl());
        record.put("kind", e.getKind());
        record.put("baseUri", e.getBaseUri());

        BodySidecarStore.BodyRef reqBody = store.write("req", e.getRequestBody());
        BodySidecarStore.BodyRef respBody = store.write("resp", e.getResponseBody());

        ObjectNode request = record.putObject("request");
        request.set("headers", mapper.valueToTree(e.getRequestHeaders()));
        request.set("pathParams", mapper.valueToTree(e.getPathParams()));
        request.set("queryParams", mapper.valueToTree(e.getQueryParams()));
        request.set("formParams", mapper.valueToTree(e.getFormParams()));
        request.set("cookies", mapper.valueToTree(e.getCookies()));
        request.set("body", bodyNode(reqBody, e.getRequestBody()));

        ObjectNode response = record.putObject("response");
        if (e.getExpectedStatus() != null) {
            response.put("expectedStatus", e.getExpectedStatus());
        }
        response.put("responseCode", e.getResponseCode());
        response.put("status", e.getStatus());
        response.put("error", e.getError());
        response.set("headers", mapper.valueToTree(e.getResponseHeaders()));
        response.set("cookies", mapper.valueToTree(e.getResponseCookies()));
        response.set("body", bodyNode(respBody, e.getResponseBody()));

        record.set("cookieAttributes", mapper.valueToTree(e.getCookieAttributes()));

        ObjectNode proxy = record.putObject("proxy");
        proxy.put("host", e.getProxyHost());
        proxy.put("schema", e.getProxySchema());
        proxy.put("port", e.getProxyPort());

        record.put("elapsedMs", e.getElapsedMs());
        record.put("bodyOverLimit", overLimit(reqBody, respBody));
        record.put("captureError", e.getCaptureError());
        writeComparisonPolicy(record.putObject("comparisonPolicy"), e.getComparisonPolicy());
        return record;
    }

    /** 把代码内 per-API 策略写入快照；空策略也写节点，便于区分“显式无策略”和旧快照。 */
    private void writeComparisonPolicy(ObjectNode node, ApiComparisonPolicy policy) {
        ApiComparisonPolicy effective = policy == null ? ApiComparisonPolicy.empty() : policy;
        node.put("source", "CODE");
        node.set("ignoreFields", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.ignoreFields())));
        node.set("ignorePaths", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.ignorePaths())));
        node.set("volatileFields", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.volatileFields())));
        node.set("ignoredHeaders", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.ignoredHeaders())));
        node.set("redactFields", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.redactFields())));
        node.set("redactPaths", mapper.valueToTree(ApiComparisonPolicy.sorted(effective.redactPaths())));
        ObjectNode patterns = node.putObject("headerValuePatterns");
        effective.headerValuePatterns().forEach((pattern, headers) ->
                patterns.set(pattern.token(), mapper.valueToTree(ApiComparisonPolicy.sorted(headers))));
    }

    /** 测试可注入正文上限；生产默认不限制。超限不截断，只标记（比对器据此降 INCONCLUSIVE）。 */
    private boolean overLimit(BodySidecarStore.BodyRef... refs) {
        Integer configured = bodyMaxBytesOverride;
        int max = configured == null ? 0 : configured;
        if (max <= 0) {
            return false;
        }
        for (BodySidecarStore.BodyRef ref : refs) {
            if (ref.getBytes() > max) {
                return true;
            }
        }
        return false;
    }

    private ObjectNode bodyNode(BodySidecarStore.BodyRef ref, String rawText) {
        ObjectNode body = mapper.createObjectNode();
        body.put("sha256", ref.getSha256());
        body.put("bytes", ref.getBytes());
        body.put("preview", ref.getPreview());
        body.put("sidecar", ref.getSidecar());
        if (inlineBody()) {
            body.put("text", rawText);
        }
        return body;
    }

    private void append(ObjectNode record) throws IOException {
        synchronized (lock) {
            // 分片的获取/新建必须在锁内：否则 merge 可能在 closeAllParts 之后、删除分片之前
            // 被另一个线程新建分片，写入随即被删除的文件（关停合并时尤其明显）。
            Part part = parts.get();
            if (part.closed) {
                // 上一次合并已关掉并删除该分片，重新开一个，避免写进已删除的文件
                part = newPart();
                parts.set(part);
            }
            part.writer.write(mapper.writeValueAsString(record));
            part.writer.newLine();
            part.count++;
            long total = recordCount.incrementAndGet();
            int threshold = flushRecords();
            if (part.count % threshold == 0) {
                part.writer.flush();
            }
            if (total % threshold == 0) {
                writeMeta(false);
            }
        }
    }

    private Part newPart() {
        ensureInitialized();
        int seq = (int) partSeq.incrementAndGet();
        String name = "snapshot.part-" + ProcessHandle.current().pid() + "-"
                + Thread.currentThread().threadId() + "-" + seq + ".json";
        Path path = roleDir.resolve(name);
        try {
            Files.createDirectories(roleDir);
            BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8);
            Part part = new Part(path, writer);
            openParts.add(part);
            return part;
        } catch (IOException ex) {
            throw new IllegalStateException("failed to open migration snapshot part: " + path, ex);
        }
    }

    private void ensureInitialized() {
        if (roleDir != null) {
            return;
        }
        synchronized (lock) {
            if (roleDir != null) {
                return;
            }
            if (runId == null) {
                runId = resolveRunId();
            }
            resolvedRole = resolveRole();
            String moduleKey = resolveModuleKey();
            runDir = PwReportsConfig.load().getOutputDir()
                    .resolve("migration").resolve(moduleKey).resolve(runId);
            roleDir = runDir.resolve(resolvedRole.name().toLowerCase(java.util.Locale.ROOT));
            try {
                Files.createDirectories(roleDir);
            } catch (IOException ex) {
                throw new IllegalStateException("failed to create migration dir: " + roleDir, ex);
            }
            loadPersistedCaptureErrors();
            if (!hookRegistered) {
                Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "migration-snapshot-merge"));
                hookRegistered = true;
            }
            if (runListener == null) {
                // 总线构造时已无条件安装则直接复用，保证 RunStarted / 首个 CaseStarted 没被漏掉；
                // 若进程里没有总线（纯 API 编程式调用），这里仍按当前开关补装。
                ReportBus bus = ReportBus.installed();
                runListener = MigrationRunListener.installed(bus);
                if (runListener == null) {
                    runListener = MigrationRunListener.installIfEnabled(bus);
                }
            }
        }
    }

    /** 从已有 meta.json 继承历史 captureError；只在初始化时读一次，避免本进程增量被重复计入。 */
    private void loadPersistedCaptureErrors() {
        if (captureErrorsLoaded) {
            return;
        }
        captureErrorsLoaded = true;
        Path meta = roleDir.resolve("meta.json");
        if (!Files.exists(meta)) {
            return;
        }
        try {
            JsonNode node = mapper.readTree(Files.readString(meta, StandardCharsets.UTF_8));
            persistedCaptureErrors = node == null ? 0L : node.path("captureError").asLong(0L);
        } catch (Exception e) {
            LOGGER.debug("[migration] failed to inherit captureError from {}: {}", meta, e.toString());
        }
    }


    /**
     * 模块维度键：优先按扩展注入的 reactor 根计算模块相对路径（斜杠编码为 {@code __}），
     * 无 Reactor 上下文（IDE / 单模块直接运行）时回退为 {@code root}。
     * 该键只用于目录隔离，不注册为用户配置。
     */
    static String resolveModuleKey() {
        String rootProp = System.getProperty(REACTOR_ROOT_PROPERTY);
        if (rootProp == null || rootProp.isBlank()) {
            return "root";
        }
        try {
            Path root = Path.of(rootProp).toAbsolutePath().normalize();
            String baseProp = System.getProperty("basedir");
            if (baseProp == null || baseProp.isBlank()) {
                baseProp = System.getProperty("user.dir", ".");
            }
            Path basedir = Path.of(baseProp).toAbsolutePath().normalize();
            if (!basedir.startsWith(root)) {
                return "root";
            }
            Path rel = root.relativize(basedir);
            if (rel.getNameCount() == 0) {
                return "root";
            }
            StringBuilder key = new StringBuilder();
            for (int i = 0; i < rel.getNameCount(); i++) {
                if (i > 0) {
                    key.append("__");
                }
                key.append(rel.getName(i).toString().replaceAll("[^A-Za-z0-9._-]", "_"));
            }
            return key.length() == 0 ? "root" : key.toString();
        } catch (RuntimeException e) {
            return "root";
        }
    }

    /**
     * 轮次标识：默认<b>每个进程各生成一个</b>（{@code yyyyMMdd-HHmmss-<pid>}），两轮天然两个 runId。
     *
     * <p>为什么带 pid：两轮由两次 JVM 启动，同一秒内起两次（CI 串得很紧、本地连跑）会撞目录名，
     * 撞了就是后一轮覆盖前一轮的快照——比"名字难看"严重得多。</p>
     */
    private String resolveRunId() {
        String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(java.time.ZoneId.systemDefault())
                .format(FrameworkClock.instant());
        return stamp + "-" + ProcessHandle.current().pid();
    }

    /**
     * 角色解析：显式 BASELINE / CANDIDATE 直接用；{@code AUTO} 按 {@code FULL_HOST_URL} 是否给出
     * 有效覆盖值推断（有 → candidate，无 → baseline），与两阶段流程（§4.2）一一对应。
     */
    private Role resolveRole() {
        String phase = MigrationSettings.phase().toUpperCase(java.util.Locale.ROOT);
        if ("BASELINE".equals(phase)) {
            return Role.BASELINE;
        }
        if ("TARGET".equals(phase) || "CANDIDATE".equals(phase)) {
            return Role.CANDIDATE;
        }
        // 配置了对比目标且不在编排器子进程中：当前运行就是框架自动触发的 Baseline 轮。
        if (ApiCompareConfig.enabled()) {
            return Role.BASELINE;
        }
        // 这里只能读 core 的 ConfigReader：pw-reports 不允许依赖 pw-api-core（不变量 I7），
        // 也就不能复用 ApiHostResolver。判空口径与它一致（null / 空白都算未设置）。
        String override = com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader
                .getProperty("FULL_HOST_URL");
        return override != null && !override.trim().isEmpty()
                ? Role.CANDIDATE : Role.BASELINE;
    }

    /**
     * 合并全部分片到 {@code snapshot.json}；已有快照作为只读历史先读入，再追加当前分片。
     *
     * <p>这样 {@code merge → record → merge} 是单调累积的：第二次合并不会用新分片覆盖掉
     * 已合并的记录，快照条数始终与 {@code recordCount} 对齐。幂等，可重复调用。</p>
     */
    public Path merge() throws IOException {
        synchronized (lock) {
            ensureInitialized();
            // 先把自己与其它线程打开的分片刷并关掉，否则缓冲区里的记录永远读不到
            closeAllParts();
            Path snapshot = roleDir.resolve("snapshot.json");
            ArrayNode array = mapper.createArrayNode();
            Set<String> seen = new HashSet<>();
            if (Files.exists(snapshot)) {
                JsonNode previous = mapper.readTree(Files.readString(snapshot, StandardCharsets.UTF_8));
                if (previous == null || !previous.isArray()) {
                    throw new IOException("existing migration snapshot is not a JSON array: " + snapshot);
                }
                previous.forEach(node -> {
                    if (seen.add(dedupeKey(node))) {
                        array.add(node);
                    }
                });
            }
            List<Path> partFiles = listParts(roleDir);
            for (Path part : partFiles) {
                // 字节读取后用替换解码：强杀可能把最后一个多字节 UTF-8 字符截成半个，
                // 严格 readAllLines 会在进入“跳过尾行”分支之前就抛 MalformedInputException。
                String raw = new String(Files.readAllBytes(part), StandardCharsets.UTF_8);
                List<String> lines = Arrays.asList(raw.split("\\R", -1));
                int lastNonBlank = -1;
                for (int i = lines.size() - 1; i >= 0; i--) {
                    if (!lines.get(i).isBlank()) {
                        lastNonBlank = i;
                        break;
                    }
                }
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.isBlank()) {
                        continue;
                    }
                    JsonNode node;
                    try {
                        node = mapper.readTree(line);
                    } catch (IOException e) {
                        // 进程被强杀时最后一个 part 行只写了一半；跳过这条未落定的记录，
                        // 但把证据缺口计入 captureError，让比对器降级为 INCONCLUSIVE。
                        if (i != lastNonBlank) {
                            throw new IOException("invalid migration snapshot part line: "
                                    + part + ":" + (i + 1), e);
                        }
                        long total = captureErrors.incrementAndGet();
                        LOGGER.warn("[migration] ignored truncated trailing record in part {} (captureError={}): {}",
                                part.getFileName(), total, e.getMessage());
                        continue;
                    }
                    // snapshot 已覆盖但 writeRun 失败 / 进程在删 part 前退出时，残留 part 会在下次
                    // merge 重放；按 runId + order 去重，保证 merge 幂等且不会伪造 occurrence 差异。
                    if (seen.add(dedupeKey(node))) {
                        array.add(node);
                    }
                }
            }
            // 计数只认本次合并后的数组：meta / run / 内存计数三者同源，异常恢复重放也不会分叉。
            long mergedRecords = array.size();
            recordCount.set(mergedRecords);
            Path tmp = roleDir.resolve("snapshot.json.tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(array),
                    StandardCharsets.UTF_8);
            Files.move(tmp, snapshot, StandardCopyOption.REPLACE_EXISTING);
            writeMeta(true, mergedRecords);
            writeRun(array, mergedRecords);
            for (Path part : partFiles) {
                Files.deleteIfExists(part);
            }
            return snapshot;
        }
    }

    private static String dedupeKey(JsonNode record) {
        long order = record.path("order").asLong(-1);
        String runId = record.path("runId").asText("");
        if (order > 0 && !runId.isBlank()) {
            return runId + '#' + order;
        }
        // 老记录没有 runId/order 时退化为整条 JSON 文本，保证纯重放去重而不是误删新记录。
        return "json:" + record.toString();
    }

    /** 关停钩子入口：只做当前测试 JVM 的单轮快照合并，跨轮编排由 Maven Reactor 层扩展负责。 */
    private void shutdown() {
        mergeQuietly();
    }

    /** 关停钩子入口：所有关闭分片动作都交给 {@link #merge()} 在同一把锁内完成。 */
    void mergeQuietly() {
        try {
            merge();
        } catch (Throwable t) {
            LOGGER.debug("[migration] snapshot merge failed at shutdown: {}", t.toString());
        }
    }

    /**
     * 写 {@code run.json}——本轮<b>运行级</b>文档（schema 3.0）：
     * <pre>
     * { schemaVersion, run{runId, role, host, startedAt, finishedAt, durationMs, mode, keyMode,
     *                      enabled, records, captureError, snapshotComplete},
     *   cases[ {caseId, feature, scenario, status, startedAt, finishedAt, durationMs, records} ] }
     * </pre>
     * 时间优先取总线监听器（真实 case 边界）；没有总线时按证据流首末记录兜底，
     * {@code caseId} 也只有 {@code "-"} 一个桶——这种情况在报告里如实标注，不假装有场景。
     */
    private void writeRun(ArrayNode records, long mergedRecords) throws IOException {
        ObjectNode doc = mapper.createObjectNode();
        doc.put("schemaVersion", SCHEMA_VERSION);

        String firstStarted = null;
        String lastFinished = null;
        Map<String, Agg> byCase = new LinkedHashMap<>();
        for (JsonNode record : records) {
            String started = text(record, "startedAt");
            String finished = text(record, "finishedAt");
            if (firstStarted == null || (!started.isEmpty() && started.compareTo(firstStarted) < 0)) {
                firstStarted = started.isEmpty() ? firstStarted : started;
            }
            if (finished != null && !finished.isEmpty()
                    && (lastFinished == null || finished.compareTo(lastFinished) > 0)) {
                lastFinished = finished;
            }
            String caseId = text(record, "caseId");
            byCase.computeIfAbsent(caseId.isEmpty() ? "-" : caseId, Agg::new).add(record, started, finished);
        }

        MigrationRunListener listener = runListener;
        Map<String, MigrationRunListener.CaseMeta> metas = listener == null ? Map.of() : listener.cases();
        String runStarted = listener == null ? null : listener.runStartedAt();
        String runFinished = listener == null ? null : listener.runFinishedAt();
        if (runStarted == null || runStarted.isEmpty()) {
            runStarted = firstStarted;
        }
        if (runFinished == null || runFinished.isEmpty()) {
            runFinished = lastFinished == null ? FrameworkClock.instant().toString() : lastFinished;
        }

        ObjectNode run = doc.putObject("run");
        run.put("runId", runId);
        run.put("role", resolvedRole == null ? "AUTO" : resolvedRole.name());
        run.put("host", hostOf(records));
        run.put("startedAt", nz(runStarted));
        run.put("finishedAt", nz(runFinished));
        run.put("durationMs", durationMs(runStarted, runFinished));
        run.put("mode", "COMPARE");
        run.put("keyMode", "CASE_STEP");
        run.put("enabled", ApiCompareConfig.captureActive());
        run.put("records", mergedRecords);
        run.put("captureError", captureErrorCount());
        run.put("snapshotComplete", true);
        // caseSource 表示用例维度来源：只有真拿到 case 边界才算总线来源。run 开跑事件
        // 在纯 API 进程里也会由 JUnit launcher 触发，不能仅凭它冒充"有场景边界"。
        boolean fromBus = !metas.isEmpty();
        run.put("caseSource", fromBus ? "REPORT_BUS" : "EVIDENCE");
        // L2 身份拆分：caseSource 保留既有取值兼容，kind/engine 单独落盘供报告解释来源。
        // 运行级只反映全 run 的共同事实；混合值写 MIXED，不做"取第一个"的失真摘要。
        run.put("caseKind", runLevelValue(metas.values(), false));
        run.put("caseEngine", runLevelValue(metas.values(), true));

        ArrayNode cases = doc.putArray("cases");
        Set<String> represented = new HashSet<>(byCase.keySet());
        for (Map.Entry<String, Agg> entry : byCase.entrySet()) {
            Agg agg = entry.getValue();
            // 证据 caseId 是 canonical 执行 ID；报告 outcomeId 可能带 -2/-3 后缀，
            // 两种 id 都允许命中同一份总线元数据。
            MigrationRunListener.CaseMeta meta = listener == null ? null : listener.lookup(entry.getKey());
            addCaseNode(cases, entry.getKey(), meta, agg);
            if (meta != null) {
                represented.add(nz(meta.outcomeId()));
                represented.add(nz(meta.canonicalCaseId()));
            }
        }
        // 前置失败 / 纯断言 / 跳过 / 无接口调用用例没有证据，但真实 case 元数据存在：
        // 必须补入 run.json，否则报告总 case 数偏小且漏报失败 / 跳过。
        for (MigrationRunListener.CaseMeta meta : metas.values()) {
            if (represented.contains(nz(meta.outcomeId()))
                    || represented.contains(nz(meta.canonicalCaseId()))) {
                continue;
            }
            String caseId = nz(meta.canonicalCaseId()).isEmpty()
                    ? nz(meta.outcomeId()) : meta.canonicalCaseId();
            addCaseNode(cases, caseId, meta, null);
        }

        Path tmp = roleDir.resolve("run.json.tmp");
        Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(doc),
                StandardCharsets.UTF_8);
        Files.move(tmp, roleDir.resolve("run.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void addCaseNode(ArrayNode cases, String caseId,
                                    MigrationRunListener.CaseMeta meta, Agg agg) {
        ObjectNode node = cases.addObject();
        node.put("caseId", caseId);
        node.put("logicalCaseKey", meta == null ? "" : nz(meta.logicalCaseKey()));
        node.put("outcomeId", meta == null ? "" : nz(meta.outcomeId()));
        node.put("feature", meta == null ? "" : meta.feature());
        node.put("scenario", meta == null ? "" : meta.scenario());
        // 真实用例状态（ReportBus meta）优先；没有 meta 时只按传输失败推断，
        // 并把推断标记写进 run.json，报告侧不得把它当成真实用例结果。
        node.put("status", meta == null ? agg.status() : meta.status());
        node.put("statusSource", meta == null ? "EVIDENCE" : "REPORT_BUS");
        node.put("statusInferred", meta == null);
        node.put("startedAt", meta != null && !nz(meta.startedAt()).isEmpty()
                ? meta.startedAt() : (agg == null ? "" : nz(agg.startedAt)));
        node.put("finishedAt", meta != null && !nz(meta.finishedAt()).isEmpty()
                ? meta.finishedAt() : (agg == null ? "" : nz(agg.finishedAt)));
        node.put("durationMs", meta != null && meta.durationMs() > 0
                ? meta.durationMs() : (agg == null ? 0L : durationMs(agg.startedAt, agg.finishedAt)));
        node.put("caseKind", meta == null ? "" : nz(meta.caseKind()));
        node.put("caseEngine", meta == null ? "" : nz(meta.caseEngine()));
        // 真实重试次数来自 L2 RETRIED 信号；无信号时按单次尝试计。
        node.put("attempts", meta == null ? 1 : Math.max(1, meta.attempts()));
        node.put("failureStack", meta == null ? "" : nz(meta.failureStack()));
        node.put("records", agg == null ? 0 : agg.count);
    }

    /** 运行级 kind/engine：全 run 一致时写该值，出现多个不同值时写 MIXED，未采集到写空串。 */
    private static String runLevelValue(Iterable<MigrationRunListener.CaseMeta> metas, boolean engine) {
        String first = null;
        for (MigrationRunListener.CaseMeta meta : metas) {
            String value = engine ? meta.caseEngine() : meta.caseKind();
            if (value == null || value.isBlank()) {
                continue;
            }
            if (first == null) {
                first = value;
            } else if (!first.equals(value)) {
                return "MIXED";
            }
        }
        return first == null ? "" : first;
    }

    /**
     * 按 case 聚合证据：起止时间取首末记录；状态只是无 case meta 时的兜底推断。
     *
     * <p>HTTP 业务状态码（含 4xx/5xx）不能推断用例失败——负向用例期望的正是它们。
     * 这里只认传输层事实：采集错误、调用状态 FAILED、没有响应码；否则按 PASSED 推断，
     * 并由 {@code statusInferred} 明确标注为推断值。</p>
     */
    private static final class Agg {
        private final String caseId;
        private int count;
        private String startedAt;
        private String finishedAt;
        private boolean inferredFailure;

        private Agg(String caseId) {
            this.caseId = caseId;
        }

        private void add(JsonNode record, String started, String finished) {
            count++;
            if (started != null && !started.isEmpty()
                    && (startedAt == null || started.compareTo(startedAt) < 0)) {
                startedAt = started;
            }
            if (finished != null && !finished.isEmpty()
                    && (finishedAt == null || finished.compareTo(finishedAt) > 0)) {
                finishedAt = finished;
            }
            JsonNode response = record.path("response");
            JsonNode captureError = record.path("captureError");
            boolean captureFailed = captureError.isBoolean()
                    ? captureError.asBoolean(false) : !text(record, "captureError").isBlank();
            if (captureFailed
                    || "FAILED".equalsIgnoreCase(text(response, "status"))
                    || response.path("responseCode").asInt(0) <= 0) {
                inferredFailure = true;
            }
        }

        private String status() {
            if (caseId.equals("-")) {
                return "UNKNOWN";
            }
            return inferredFailure ? "FAILED" : "PASSED";
        }
    }

    private String hostOf(ArrayNode records) {
        if (records.isEmpty()) {
            return "";
        }
        return text(records.get(0), "baseUri");
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    /** 证据里可为 null 的时间字段，落盘统一成空串，报告侧按"未知"展示。 */
    private static String blankToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static long durationMs(String from, String to) {
        if (from == null || to == null || from.isEmpty() || to.isEmpty()) {
            return 0L;
        }
        try {
            return Math.max(0L, java.time.Duration.between(
                    java.time.Instant.parse(from), java.time.Instant.parse(to)).toMillis());
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    /**
     * 关闭<b>所有</b>仍打开的分片（不限当前线程）：退出钩子跑在自己的线程上，只看
     * {@code parts.get()} 会漏掉业务线程缓冲的记录，并顺手建出一个空分片。
     */
    private void closeAllParts() {
        for (Part part : openParts) {
            try {
                part.writer.flush();
                part.writer.close();
            } catch (IOException ex) {
                LOGGER.debug("[migration] failed to close part {}: {}", part.path, ex.toString());
            }
            part.closed = true;
        }
        openParts.clear();
        parts.remove();
    }

    private void writeMeta(boolean complete) throws IOException {
        writeMeta(complete, recordCount.get());
    }

    private void writeMeta(boolean complete, long records) throws IOException {
        ObjectNode meta = mapper.createObjectNode();
        meta.put("schemaVersion", SCHEMA_VERSION);
        meta.put("runId", runId);
        meta.put("role", resolvedRole == null ? "AUTO" : resolvedRole.name());
        meta.put("mode", "COMPARE");
        meta.put("keyMode", "CASE_STEP");
        meta.put("enabled", ApiCompareConfig.captureActive());
        meta.put("records", records);
        meta.put("captureError", captureErrorCount());
        meta.put("snapshotComplete", complete);
        meta.put("mergedAt", FrameworkClock.instant().toString());
        Path tmp = roleDir.resolve("meta.json.tmp");
        Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta),
                StandardCharsets.UTF_8);
        Files.move(tmp, roleDir.resolve("meta.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    private static List<Path> listParts(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> parts = new ArrayList<>();
            stream.filter(p -> p.getFileName().toString().startsWith("snapshot.part-"))
                    .sorted()
                    .forEach(parts::add);
            return parts;
        }
    }

    /** 仅供单测隔离：清空内存计数并允许重新初始化目录。 */
    void resetForTest() {
        synchronized (lock) {
            closeAllParts();
            recordCount.set(0);
            captureErrors.set(0);
            persistedCaptureErrors = 0L;
            captureErrorsLoaded = false;
            roleDir = null;
            runDir = null;
            runId = null;
            resolvedRole = null;
            previewBytesOverride = null;
            flushRecordsOverride = null;
            bodyMaxBytesOverride = null;
            runListener = null;
            parts.remove();
        }
    }

    /** 仅供单测：固定 runId，避免断言随生成值变化。 */
    void useRunIdForTest(String id) {
        this.runId = id;
    }

    /** 仅供单测：调整预览/刷盘/正文上限；生产不暴露任何配置入口。 */
    void tuneForTest(Integer previewBytes, Integer flushRecords, Integer bodyMaxBytes) {
        this.previewBytesOverride = previewBytes;
        this.flushRecordsOverride = flushRecords;
        this.bodyMaxBytesOverride = bodyMaxBytes;
    }

    /** 当前 role 目录（测试与 CLI 用来定位产物）。 */
    public Path roleDir() {
        ensureInitialized();
        return roleDir;
    }

    /** 轮次角色：只影响产物目录名与报告标注。 */
    public enum Role { AUTO, BASELINE, CANDIDATE }

    /** 正文预览长度（字节）；默认 256。 */
    private int previewBytes() {
        Integer configured = previewBytesOverride;
        return configured == null || configured <= 0 ? MigrationSettings.DEFAULT_PREVIEW_BYTES : configured;
    }

    /** 分片 flush 阈值（记录数）；默认 200。 */
    private int flushRecords() {
        Integer configured = flushRecordsOverride;
        return configured == null || configured <= 0 ? MigrationSettings.DEFAULT_FLUSH_RECORDS : configured;
    }

    /** 正文是否内联进记录（{@code INLINE}）；其余一律走 sidecar。 */
    private static boolean inlineBody() {
        return false;
    }

    private static final class Part {
        private final Path path;
        private final BufferedWriter writer;
        private int count;
        private volatile boolean closed;

        private Part(Path path, BufferedWriter writer) {
            this.path = path;
            this.writer = writer;
        }
    }

}
