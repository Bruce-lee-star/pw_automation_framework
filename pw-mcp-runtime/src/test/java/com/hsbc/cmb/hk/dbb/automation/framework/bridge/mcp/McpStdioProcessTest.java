package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 进程级验收：真的把 {@code main} 起起来，走 stdin/stdout，靠 EOF 收尾。
 *
 * <p>为什么单测不够：{@code serve} 的启动顺序（NLS 校验 → 适配器加载 → 治理装配 → 分发）
 * 与关闭顺序只存在于 {@code main/serve} 这条路径上，单测直接调 {@code run(...)} 永远覆盖不到。
 * 这里用一个独立 JVM 验证“能被 IDE 当 MCP server 启动、EOF 后能自己收敛并留下汇总”。</p>
 *
 * <p>平台限制：Windows 上 {@link Process#destroy()} 走 TerminateProcess，不会触发 shutdown hook，
 * 因此本用例只验 EOF 收尾；SIGTERM 钩子由 {@code McpServerRuntimeTest} 的幂等 close 间接保证。</p>
 */
public class McpStdioProcessTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test(timeout = 60_000L)
    public void serveProcessHandlesEofAndReportsThreadSummary() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Path auditFile = Files.createTempFile("pw-mcp-process", ".jsonl");

        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                //  ASK 档必须配审批文件；进程级用例只验协议与生命周期，显式 DENY 最省依赖。
                "-Dpw.mcp.governance.browserWrite=DENY",
                "-Dpw.mcp.governance.auditFile=" + auditFile.toAbsolutePath(),
                "-Dpw.mcp.governance.principal=process-test",
                "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer");
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n")
                    .getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }
        String stdout = readAll(process.getInputStream());
        String stderr = readAll(process.getErrorStream());
        assertTrue("桥进程必须在 EOF 后自行退出，实测未在 30s 内结束", process.waitFor(30, TimeUnit.SECONDS));
        assertEquals("退出码必须为 0（正常 EOF 收尾）", 0, process.exitValue());

        List<JsonNode> frames = new ArrayList<>();
        for (String line : stdout.split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals("两帧请求应各得一帧响应", 2, frames.size());
        assertFalse("initialize 不得报错", frames.get(0).has("error"));
        assertTrue("tools/list 必须返回工具清单，实际:\n" + frames.get(1),
                frames.get(1).at("/result/tools").isArray()
                        && frames.get(1).at("/result/tools").size() >= 6
                        && frames.get(1).at("/result/tools").toString().contains("\"check\""));

        assertTrue("进程收尾必须留下线程汇总（关闭现场可核对）:\n" + stderr,
                stderr.contains("[mcp][info] threads:"));
        assertFalse("stderr 不得遗留无级别前缀:\n" + stderr, stderr.contains("[mcp] "));
        assertTrue("读线程必须在 EOF 后标记为终止:\n" + stderr, stderr.contains("reader=terminated"));
        assertFalse("正常 EOF 不应留下“线程仍在跑”的告警:\n" + stderr,
                stderr.contains("still running after"));
        assertTrue("审计文件必须被创建（治理器真的完成了装配）", Files.exists(auditFile));
    }

    @Test(timeout = 60_000L)
    public void malformedAndUnknownRequestsDoNotKillTheBridge() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Path auditFile = Files.createTempFile("pw-mcp-process-bad", ".jsonl");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                "-Dpw.mcp.governance.browserWrite=DENY",
                "-Dpw.mcp.governance.auditFile=" + auditFile.toAbsolutePath(),
                "-Dpw.mcp.governance.principal=process-test",
                "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer");
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                    + "{not-a-json-frame}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"no_such_tool\",\"arguments\":{}}}\n")
                    .getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }
        String stdout = readAll(process.getInputStream());
        String stderr = readAll(process.getErrorStream());
        assertTrue("坏帧不能让桥卡死或退出非 0", process.waitFor(30, TimeUnit.SECONDS));
        assertEquals("坏帧必须被协议层吸收，而不是杀掉进程", 0, process.exitValue());

        List<JsonNode> frames = new ArrayList<>();
        for (String line : stdout.split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("坏 JSON 与未知工具都必须各得一帧错误响应，实际:\n" + stdout, frames.size() >= 3);
        boolean hasError = frames.stream().anyMatch(frame -> frame.has("error"));
        assertTrue("未知工具必须返回 error 帧，实际:\n" + stdout, hasError);
        assertTrue("坏帧之后桥仍须留下线程汇总:\n" + stderr, stderr.contains("[mcp][info] threads:"));
    }

    @Test(timeout = 60_000L)
    public void startupFailureKeepsLevelPrefixesOnEveryLine() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Path nlsFile = Files.createTempFile("pw-mcp-nls-broken-", ".json");
        Files.writeString(nlsFile, "{}", StandardCharsets.UTF_8);

        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                "-Dpw.mcp.nls.file=" + nlsFile.toAbsolutePath(),
                "-Dpw.mcp.governance.browserWrite=DENY",
                "-Dpw.mcp.governance.principal=process-test",
                "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer");
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            //  启动校验先于 stdin：这里关闭管道只是避免父进程被写端阻塞。
        }
        String stdout = readAll(process.getInputStream());
        String stderr = readAll(process.getErrorStream());

        assertTrue("启动失败也必须尽快退出", process.waitFor(30, TimeUnit.SECONDS));
        assertTrue("NLS 契约失败必须以非零退出码拒绝启动", process.exitValue() != 0);
        assertTrue("启动失败不得向 stdout 写协议帧:" + stdout, stdout.isEmpty());
        String[] lines = stderr.split("\n");
        assertTrue("首行必须是带级别的行动指引:" + stderr,
                lines.length > 0 && lines[0].startsWith("[mcp][error] startup failed: "));
        assertTrue("次行必须是带级别的原始原因:" + stderr,
                lines.length > 1 && lines[1].startsWith("[mcp][error] cause: "));
        assertFalse("stderr 不得遗留无级别前缀:" + stderr, stderr.contains("[mcp] "));
        assertTrue("行动指引必须指向 NLS 配置:" + stderr, stderr.contains("pw.mcp.nls.file"));
    }

    /**
     * 进程级 stdout 背压：真实 OS 管道写满、父进程暂不读时，分发线程仍要处理复位。
     *
     * <p>复位日志走 stderr，因此不依赖已经被堵死的 stdout；旧同步实现会停在
     * {@code tools/list} 的 println/flush 上，日志不会出现。</p>
     */
    @Test(timeout = 60_000L)
    public void resetIsProcessedWhileStdoutPipeIsFull() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(java.toString(), "-cp", classpath,
                McpStdioBackpressureHarness.class.getName()).start();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread stderrReader = new Thread(() -> {
            try {
                process.getErrorStream().transferTo(stderr);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }, "test-backpressure-stderr");
        stderrReader.setDaemon(true);
        stderrReader.start();
        try {
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                        .concat("\"params\":{\"name\":\"check\",\"arguments\":{}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                for (int i = 0; i < 40; i++) {
                    stdin.write(("{\"jsonrpc\":\"2.0\",\"id\":" + (i + 2)
                            + ",\"method\":\"tools/list\"}\n").getBytes(StandardCharsets.UTF_8));
                }
                stdin.flush();
                //  500ms 调用预算到点后先写超时结果，再连续写 tools/list，真实管道很快写满。
                Thread.sleep(1_000L);
                stdin.write("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"pw/inflight/reset\"}\n"
                        .getBytes(StandardCharsets.UTF_8));
                stdin.flush();

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!stderr.toString(StandardCharsets.UTF_8).contains("reset on request")
                        && System.nanoTime() < deadline) {
                    Thread.sleep(20L);
                }
                assertTrue("stdout 管道写满时复位未被处理，stderr:\n"
                        + stderr.toString(StandardCharsets.UTF_8),
                        stderr.toString(StandardCharsets.UTF_8).contains("reset on request"));
            }
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            Thread stdoutDrain = new Thread(() -> {
                try {
                    process.getInputStream().transferTo(stdout);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }, "test-backpressure-stdout");
            stdoutDrain.setDaemon(true);
            stdoutDrain.start();
            assertTrue("背压解除后桥进程必须在 30s 内收敛",
                    process.waitFor(30, TimeUnit.SECONDS));
            assertEquals("正常 EOF 收尾退出码必须为 0", 0, process.exitValue());
            stdoutDrain.join(1_000L);
            stderrReader.join(1_000L);
            assertTrue("stdout 应包含复位响应:\n" + stdout,
                    stdout.toString(StandardCharsets.UTF_8).contains("\"id\":99"));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readAll(java.io.InputStream stream) throws IOException {        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        }
        return text.toString();
    }
}
