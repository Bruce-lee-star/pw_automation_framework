package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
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
import java.util.List;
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
 * 因此并行写入天然互不覆盖；达到 {@code api.migration.flush.records} 条即 flush 并换新分片。
 * JVM 退出时由 shutdown hook 合并成 {@code snapshot.json} 并删除分片。</p>
 *
 * <p>失败语义：采集异常只累加 {@code captureError} 计数，<b>不抛出</b>——绝不改变被测 API 的断言
 * 结果；比对器据 {@code captureError > 0} 把整体 verdict 降为 {@code INCONCLUSIVE}。</p>
 */
public final class MigrationEvidenceSink {

    private static final Logger LOGGER = LoggerFactory.getLogger(MigrationEvidenceSink.class);

    /** 快照 schema 版本；1.x（512 字符摘要模型）不兼容。 */
    public static final String SCHEMA_VERSION = "2.0";

    private static final MigrationEvidenceSink DEFAULT = new MigrationEvidenceSink();
    
    private final Object lock = new Object();
    private final AtomicLong captureErrors = new AtomicLong();
    private final AtomicLong recordCount = new AtomicLong();
    private final AtomicLong partSeq = new AtomicLong();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ThreadLocal<Part> parts = ThreadLocal.withInitial(this::newPart);
    /** 所有仍打开的分片：分片是 per-thread 的，合并时必须能一次关掉"别人的"分片。 */
    private final Set<Part> openParts = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private volatile Path roleDir;
    private volatile Path runDir;
    private volatile String runId;
    private volatile Role resolvedRole;
    private volatile boolean hookRegistered;

    private MigrationEvidenceSink() {
    }

    public static MigrationEvidenceSink getDefault() {
        return DEFAULT;
    }

    /** 是否已经写出过至少一条记录（供测试与自检判断"是否真的采到了"）。 */
    public long recordedCount() {
        return recordCount.get();
    }

    /** 采集失败计数；>0 时比对器必须把 verdict 降为 INCONCLUSIVE。 */
    public long captureErrorCount() {
        return captureErrors.get();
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
            ApiCallEvidence scrubbed = ScrubGate.defaults().scrub(evidence);
            BodySidecarStore store = new BodySidecarStore(roleDir, previewBytes());
            ObjectNode record = toRecord(scrubbed, store);
            append(record);
        } catch (Throwable t) {
            long total = captureErrors.incrementAndGet();
            LOGGER.debug("[migration] failed to persist evidence ({} total, test result unaffected): {}",
                    total, t.toString());
        }
    }

    /** 把证据序列化成快照记录（字段组与设计 §9.2 对齐，空值不省略字段组）。 */
    private ObjectNode toRecord(ApiCallEvidence e, BodySidecarStore store) {
        ObjectNode record = mapper.createObjectNode();
        record.put("caseId", e.getCaseId());
        record.put("stepId", e.getStepId());
        record.put("occurrenceIndex", e.getOccurrenceIndex());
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
        return record;
    }

    /** {@code api.migration.body.max.bytes > 0} 且单侧超限：不截断，只标记（比对器据此降 INCONCLUSIVE）。 */
    private boolean overLimit(BodySidecarStore.BodyRef... refs) {
        int max = ConfigRegistry.API_MIGRATION_BODY_MAX_BYTES.intValue();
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
        Part part = parts.get();
        synchronized (lock) {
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
            runId = resolveRunId();
            resolvedRole = resolveRole();
            runDir = PwReportsConfig.load().getOutputDir()
                    .resolve("migration").resolve(runId);
            roleDir = runDir.resolve(resolvedRole.name().toLowerCase(java.util.Locale.ROOT));
            try {
                Files.createDirectories(roleDir);
            } catch (IOException ex) {
                throw new IllegalStateException("failed to create migration dir: " + roleDir, ex);
            }
            if (!hookRegistered) {
                Runtime.getRuntime().addShutdownHook(new Thread(this::mergeQuietly, "migration-snapshot-merge"));
                hookRegistered = true;
            }
        }
    }

    /**
     * 轮次标识：默认<b>每个进程各生成一个</b>（{@code yyyyMMdd-HHmmss-<pid>}），两轮天然两个 runId。
     *
     * <p>为什么带 pid：两轮由两次 JVM 启动，同一秒内起两次（CI 串得很紧、本地连跑）会撞目录名，
     * 撞了就是后一轮覆盖前一轮的快照——比"名字难看"严重得多。</p>
     */
    private String resolveRunId() {
        String configured = ConfigRegistry.API_MIGRATION_RUN_ID.stringValue();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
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
        Role configured = ConfigRegistry.API_MIGRATION_ROLE.enumValue(Role.class, Role.AUTO);
        if (configured != Role.AUTO) {
            return configured;
        }
        // 这里只能读 core 的 ConfigReader：pw-reports 不允许依赖 pw-api-core（不变量 I7），
        // 也就不能复用 ApiHostResolver。判空口径与它一致（null / 空白都算未设置）。
        String override = com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader
                .getProperty("FULL_HOST_URL");
        return override != null && !override.trim().isEmpty()
                ? Role.CANDIDATE : Role.BASELINE;
    }

    /** 合并全部分片为 {@code snapshot.json}；幂等，可重复调用（JVM 退出钩子与测试都会用）。 */
    public Path merge() throws IOException {
        synchronized (lock) {
            ensureInitialized();
            ArrayNode array = mapper.createArrayNode();
            // 先把自己与其它线程打开的分片刷并关掉，否则缓冲区里的记录永远读不到
            closeAllParts();
            List<Path> partFiles = listParts(roleDir);
            Path snapshot = roleDir.resolve("snapshot.json");
            if (partFiles.isEmpty() && Files.exists(snapshot)) {
                return snapshot;
            }
            for (Path part : partFiles) {
                for (String line : Files.readAllLines(part, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    array.add(mapper.readTree(line));
                }
            }
            Path tmp = roleDir.resolve("snapshot.json.tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(array),
                    StandardCharsets.UTF_8);
            Files.move(tmp, snapshot, StandardCopyOption.REPLACE_EXISTING);
            writeMeta(true);
            for (Path part : partFiles) {
                Files.deleteIfExists(part);
            }
            return snapshot;
        }
    }

    private void mergeQuietly() {
        try {
            closeAllParts();
            merge();
        } catch (Throwable t) {
            LOGGER.debug("[migration] snapshot merge failed at shutdown: {}", t.toString());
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
        ObjectNode meta = mapper.createObjectNode();
        meta.put("schemaVersion", SCHEMA_VERSION);
        meta.put("runId", runId);
        meta.put("role", resolvedRole == null ? "AUTO" : resolvedRole.name());
        meta.put("mode", ConfigRegistry.API_MIGRATION_MODE.stringValue());
        meta.put("keyMode", ConfigRegistry.API_MIGRATION_KEY_MODE.stringValue());
        meta.put("enabled", ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
        meta.put("records", recordCount.get());
        meta.put("captureError", captureErrors.get());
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
            roleDir = null;
            runDir = null;
            parts.remove();
        }
    }

    /** 当前 role 目录（测试与 CLI 用来定位产物）。 */
    public Path roleDir() {
        ensureInitialized();
        return roleDir;
    }

    /** 轮次角色：只影响产物目录名与报告标注。 */
    public enum Role { AUTO, BASELINE, CANDIDATE }

    /** 正文预览长度（字节）；非法值按默认 256 处理。 */
    private static int previewBytes() {
        int value = ConfigRegistry.API_MIGRATION_PREVIEW_BYTES.intValue();
        return value <= 0 ? 256 : value;
    }

    /** 分片 flush 阈值（记录数）；非法值按默认 200 处理，避免 0 导致除零/永不落盘。 */
    private static int flushRecords() {
        int value = ConfigRegistry.API_MIGRATION_FLUSH_RECORDS.intValue();
        return value <= 0 ? 200 : value;
    }

    /** 正文是否内联进记录（{@code INLINE}）；其余一律走 sidecar。 */
    private static boolean inlineBody() {
        return "INLINE".equalsIgnoreCase(ConfigRegistry.API_MIGRATION_BODY_MODE.stringValue());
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