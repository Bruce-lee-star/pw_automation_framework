package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.ContextOutcomeBinding;
import com.microsoft.playwright.BrowserContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** HAR 收口：close 后落盘、递归脱敏、retention、异常 fail-open、并发归属。 */
public class ScenarioHarRecorderTest {

    private static final String ENABLED = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_ENABLED.key();
    private static final String DIR = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_DIR.key();
    private static final String DAYS = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_DAYS.key();
    private static final String MAX_FILES = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_MAX_FILES.key();
    private static final String CLOSE_TIMEOUT =
            ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_CLOSE_WAIT_TIMEOUT_SECONDS.key();

    private final Map<String, String> original = new HashMap<>();
    private Path dir;
    private ReportingBridge previousBridge;
    private ReportingBridge bridge;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("pw-har-recorder");
        for (String key : new String[]{ENABLED, DIR, DAYS, MAX_FILES, CLOSE_TIMEOUT}) {
            original.put(key, System.getProperty(key));
        }
        System.setProperty(ENABLED, "true");
        System.setProperty(DIR, dir.toString());
        System.setProperty(DAYS, "1");
        System.setProperty(MAX_FILES, "1");
        System.setProperty(CLOSE_TIMEOUT, "5");
        FrameworkConfigManager.clearCache();

        previousBridge = ReportingBridgeRegistry.get();
        bridge = mock(ReportingBridge.class);
        when(bridge.attachHar(anyString(), any(Path.class))).thenReturn(true);
        ReportingBridgeRegistry.install(bridge);
    }

    @After
    public void tearDown() {
        ReportingBridgeRegistry.install(previousBridge);
        for (Map.Entry<String, String> e : original.entrySet()) {
            if (e.getValue() == null) {
                System.clearProperty(e.getKey());
            } else {
                System.setProperty(e.getKey(), e.getValue());
            }
        }
        FrameworkConfigManager.clearCache();
    }

    private static String har(String marker, String token) {
        return "{\"log\":{\"entries\":[{\"marker\":\"" + marker + "\",\"request\":{"
                + "\"url\":\"https://bank.example/api?token=" + token + "\","
                + "\"headers\":[{\"name\":\"Authorization\",\"value\":\"Bearer " + token + "\"}]}}]}}";
    }

    @Test
    public void postCloseProcessingSanitizesAndAttaches() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(ctx, "case-1");
        Path raw = dir.resolve("har.raw.har");
        Files.writeString(raw, har("MARKER_OK", "SECRET_TOKEN_OK"), StandardCharsets.UTF_8);

        ScenarioHarRecorder.onContextCreated(ctx, raw);
        ScenarioHarRecorder.onContextClosing(ctx);

        ArgumentCaptor<Path> captured = ArgumentCaptor.forClass(Path.class);
        verify(bridge).attachHar(eq("case-1"), captured.capture());
        assertTrue("脱敏产物必须存在", Files.exists(captured.getValue()));
        assertFalse("原始 HAR 必须删除", Files.exists(raw));
        String sanitized = Files.readString(captured.getValue(), StandardCharsets.UTF_8);
        assertFalse(sanitized.contains("SECRET_TOKEN_OK"));
        assertTrue(sanitized.contains("MARKER_OK"));
    }

    @Test
    public void malformedHarIsFailOpenAndRawIsRemoved() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(ctx, "case-bad");
        Path raw = dir.resolve("bad.har");
        Files.writeString(raw, "{not-json", StandardCharsets.UTF_8);

        ScenarioHarRecorder.onContextCreated(ctx, raw);
        ScenarioHarRecorder.onContextClosing(ctx); // 不抛异常

        verify(bridge, never()).attachHar(anyString(), any(Path.class));
        assertFalse("坏文件不得留在磁盘", Files.exists(raw));
    }

    @Test
    public void failedReportMountRemovesSanitizedOrphan() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(ctx, "case-orphan");
        Path raw = dir.resolve("orphan.har");
        Files.writeString(raw, har("MARKER_ORPHAN", "SECRET_ORPHAN"), StandardCharsets.UTF_8);
        doThrow(new IllegalStateException("report down"))
                .when(bridge).attachHar(anyString(), any(Path.class));

        ScenarioHarRecorder.onContextCreated(ctx, raw);
        ScenarioHarRecorder.onContextClosing(ctx); // 不抛异常

        long leftovers;
        try (Stream<Path> paths = Files.list(dir)) {
            leftovers = paths.filter(path -> path.getFileName().toString().endsWith(".sanitized.har")).count();
        }
        assertEquals("报告挂载失败时不得留下脱敏孤儿文件", 0L, leftovers);
        assertFalse(Files.exists(raw));
    }

    @Test
    public void missingOutcomeBindingRemovesSanitizedOrphan() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        Path raw = dir.resolve("unbound.har");
        Files.writeString(raw, har("MARKER_UNBOUND", "SECRET_UNBOUND"), StandardCharsets.UTF_8);

        ScenarioHarRecorder.onContextCreated(ctx, raw);
        ScenarioHarRecorder.onContextClosing(ctx);

        verify(bridge, never()).attachHar(anyString(), any(Path.class));
        long leftovers;
        try (Stream<Path> paths = Files.list(dir)) {
            leftovers = paths.filter(path -> path.getFileName().toString().endsWith(".sanitized.har")).count();
        }
        assertEquals("无归属时不得留下脱敏孤儿", 0L, leftovers);
        assertFalse(Files.exists(raw));
    }

    @Test
    public void sanitizedFileNamesNeverCollide() {
        String first = HarRecordingConfig.sanitizedFileName(null, null, null, null, "UNKNOWN");
        String second = HarRecordingConfig.sanitizedFileName(null, null, null, null, "UNKNOWN");

        assertNotEquals("同一秒/同场景的脱敏文件不得覆盖", first, second);
        assertTrue(first.contains("unknown"));
    }

    @Test
    public void boundedWaitHandlesLateLanding() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(ctx, "case-late");
        Path raw = dir.resolve("late.har");
        ScenarioHarRecorder.onContextCreated(ctx, raw);

        Thread producer = new Thread(() -> {
            try {
                Thread.sleep(150L);
                Files.writeString(raw, har("MARKER_LATE", "SECRET_LATE"), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        producer.start();
        ScenarioHarRecorder.onContextClosing(ctx);
        producer.join(2000L);

        ArgumentCaptor<Path> captured = ArgumentCaptor.forClass(Path.class);
        verify(bridge).attachHar(eq("case-late"), captured.capture());
        assertFalse(Files.readString(captured.getValue(), StandardCharsets.UTF_8).contains("SECRET_LATE"));
    }

    @Test
    public void retentionPrunesOnlyStaleFiles() throws Exception {
        BrowserContext ctx = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(ctx, "case-retain");
        Path old = dir.resolve("old.har");
        Files.writeString(old, "{}", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(old, FileTime.fromMillis(0L));
        Path fresh = dir.resolve("fresh.har");
        Files.writeString(fresh, "{}", StandardCharsets.UTF_8);
        Path raw = dir.resolve("current.har");
        Files.writeString(raw, har("MARKER_RETAIN", "SECRET_RETAIN"), StandardCharsets.UTF_8);

        ScenarioHarRecorder.onContextCreated(ctx, raw);
        ScenarioHarRecorder.onContextClosing(ctx);

        assertFalse("上一轮旧文件应被治理", Files.exists(old));
        assertTrue("本轮产物不得被删", Files.exists(fresh));
        verify(bridge).attachHar(eq("case-retain"), any(Path.class));
    }

    @Test
    public void concurrentContextsKeepTheirOwnOutcomeAttribution() throws Exception {
        BrowserContext first = mock(BrowserContext.class);
        BrowserContext second = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(first, "case-A");
        ContextOutcomeBinding.bind(second, "case-B");
        Path rawA = dir.resolve("a.har");
        Path rawB = dir.resolve("b.har");
        Files.writeString(rawA, har("MARKER_A", "SECRET_A"), StandardCharsets.UTF_8);
        Files.writeString(rawB, har("MARKER_B", "SECRET_B"), StandardCharsets.UTF_8);
        ScenarioHarRecorder.onContextCreated(first, rawA);
        ScenarioHarRecorder.onContextCreated(second, rawB);

        // 关闭顺序与创建顺序相反，验证归属来自 context 绑定而非"最近活动用例"
        ScenarioHarRecorder.onContextClosing(second);
        ScenarioHarRecorder.onContextClosing(first);

        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Path> files = ArgumentCaptor.forClass(Path.class);
        verify(bridge, org.mockito.Mockito.times(2)).attachHar(ids.capture(), files.capture());
        Map<String, String> byOutcome = new HashMap<>();
        for (int i = 0; i < ids.getAllValues().size(); i++) {
            byOutcome.put(ids.getAllValues().get(i),
                    Files.readString(files.getAllValues().get(i), StandardCharsets.UTF_8));
        }
        assertTrue(byOutcome.get("case-A").contains("MARKER_A"));
        assertFalse(byOutcome.get("case-A").contains("MARKER_B"));
        assertTrue(byOutcome.get("case-B").contains("MARKER_B"));
        assertFalse(byOutcome.get("case-B").contains("MARKER_A"));
    }
}
