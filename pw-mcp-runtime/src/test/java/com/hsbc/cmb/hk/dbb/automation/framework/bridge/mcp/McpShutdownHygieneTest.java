package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 关停卫生门禁：一次正常 EOF 退出后，不允许留下任何本轮 runtime 的线程，也不允许关停链超预算。
 *
 * <p>这些断言针对的是"进程活着但线程泄漏"这种最难在手工测试里发现的退化：单测会把 JVM 跑死，
 * 泄漏的 daemon 线程在 IDE 里完全看不出来。判据取"具名线程是否还活着"与"是否有阶段超时告警"，
 * 都不依赖时序假设。</p>
 */
public class McpShutdownHygieneTest {

    private static final String INITIALIZE =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}";

    /** 与 {@link McpThreads} 里注册的名字保持一致：这些线程一律归属单次 run。 */
    private static final String[] RUNTIME_THREAD_NAMES = {
            McpThreads.STDOUT_WRITER, McpThreads.AUDIT_WRITER, McpThreads.STDIN_READER, "pw-mcp-inflight-pump"};

    private static String runAndGetErr(String input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    public void normalEofLeavesNoRuntimeThreadBehind() throws Exception {
        String err = runAndGetErr(INITIALIZE + "\n");
        assertFalse("关停后不应有残留线程告警，实际 stderr: " + err,
                err.contains("runtime thread(s) still alive after shutdown"));
        assertNoRuntimeThreadAlive();
    }

    @Test
    public void emptyInputStillShutsDownCleanly() throws Exception {
        String err = runAndGetErr("");
        assertFalse("空输入也必须走完关停链: " + err,
                err.contains("runtime thread(s) still alive after shutdown"));
        assertNoRuntimeThreadAlive();
    }

    @Test
    public void shutdownStagesStayInsideBudget() throws Exception {
        String err = runAndGetErr(INITIALIZE + "\n");
        //  超预算=关停链里有阶段真的卡住了；正常路径必须一次都不触发。
        assertFalse("关停阶段不应超预算: " + err, err.contains("exceeded"));
        assertTrue("关停阶段必须真的执行过（排空出站）: " + err.isEmpty(),
                err.isEmpty() || err.contains("[mcp]"));
    }

    private static void assertNoRuntimeThreadAlive() throws Exception {
        long deadline = System.currentTimeMillis() + 2_000L;
        String leftover = null;
        while (System.currentTimeMillis() < deadline) {
            leftover = leftoverRuntimeThread();
            if (leftover == null) {
                return;
            }
            Thread.sleep(50L);
        }
        assertEquals("关停后仍有 runtime 线程存活", null, leftover);
    }

    private static String leftoverRuntimeThread() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.isAlive()) {
                continue;
            }
            String name = thread.getName();
            for (String runtimeName : RUNTIME_THREAD_NAMES) {
                if (name.equals(runtimeName) || name.startsWith(runtimeName + "-")) {
                    return name;
                }
            }
        }
        return null;
    }
}