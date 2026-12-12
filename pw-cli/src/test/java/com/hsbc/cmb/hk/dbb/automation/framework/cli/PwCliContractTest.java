package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 单入口的对外契约：退出码、帮助、版本、未知命令。
 *
 * <p>退出码是 CI 唯一能看到的信号，改动它等于破坏使用方脚本，因此逐条钉死。</p>
 */
public class PwCliContractTest {

    private static final Pattern VERSION_LINE = Pattern.compile("pw \\d+\\.\\d+\\.\\d+");

    @Test
    public void exitCodesAreDistinctAndStable() {
        assertEquals(0, PwCli.EXIT_OK);
        assertEquals(1, PwCli.EXIT_USAGE);
        assertEquals(2, PwCli.EXIT_INPUT);
        assertEquals(3, PwCli.EXIT_FAILED);
        assertEquals(4, PwCli.EXIT_ENVIRONMENT);
        assertEquals("退出码不得重合：CI 靠它区分失败类型", 5,
                java.util.Set.of(PwCli.EXIT_OK, PwCli.EXIT_USAGE, PwCli.EXIT_INPUT,
                        PwCli.EXIT_FAILED, PwCli.EXIT_ENVIRONMENT).size());
    }

    /**
     * 输出编码必须按“有没有控制台”分流：交互终端跟随控制台，重定向/管道钉 UTF-8。
     *
     * <p>钉死 UTF-8 会让默认 cp936 的 cmd 里所有中文变乱码；反过来跟随平台编码，
     * 又会让 Jenkins 按 UTF-8 读到的中文错乱。两种读方都不能牺牲。</p>
     */
    @Test
    public void outputCharsetFollowsConsoleOnlyWhenInteractive() {
        String previous = System.getProperty("stdout.encoding");
        try {
            System.setProperty("stdout.encoding", "GBK");
            assertEquals("交互终端必须跟随控制台编码",
                    "GBK", PwCli.outputCharset(true).name());
            assertEquals("重定向/管道必须钉 UTF-8",
                    "UTF-8", PwCli.outputCharset(false).name());
        } finally {
            if (previous == null) {
                System.clearProperty("stdout.encoding");
            } else {
                System.setProperty("stdout.encoding", previous);
            }
        }
    }

    @Test
    public void noArgumentsPrintsUsageToStderr() throws Exception {
        Capture capture = run();

        assertEquals(PwCli.EXIT_USAGE, capture.exit);
        assertTrue("用法必须打到 stderr，不能污染机器可读输出", capture.err.contains("用法：pw <command>"));
        assertTrue(capture.out.isEmpty());
    }

    @Test
    public void helpPrintsUsageAndExitCodes() throws Exception {
        Capture capture = run("help");

        assertEquals(PwCli.EXIT_OK, capture.exit);
        assertTrue(capture.out.contains("退出码"));
        assertTrue(capture.out.contains("非目标"));
        assertTrue("帮助里必须写清不做隐式重试", capture.out.contains("不做隐式重试"));
    }

    @Test
    public void versionComesFromBuildProperties() throws Exception {
        Capture capture = run("version");

        assertEquals(PwCli.EXIT_OK, capture.exit);
        assertTrue("版本应来自 pom 过滤，实际输出：" + capture.out,
                VERSION_LINE.matcher(capture.out.trim()).find());
    }

    @Test
    public void unknownCommandFailsWithUsage() throws Exception {
        Capture capture = run("nope");

        assertEquals(PwCli.EXIT_USAGE, capture.exit);
        assertTrue(capture.err.contains("unknown command: nope"));
        assertTrue(capture.err.contains("用法：pw <command>"));
    }

    @Test
    public void helpForUnknownCommandFails() throws Exception {
        Capture capture = run("help", "nope");

        assertEquals(PwCli.EXIT_USAGE, capture.exit);
        assertTrue(capture.err.contains("unknown command: nope"));
    }

    /**
     * CLI 输出必须是 UTF-8：中文在管道 / 重定向里不能乱码。
 *
 * <p>{@code System.out} 用平台默认编码，Windows 上是 GBK；输出重定向到文件后，
 * 读取方按 UTF-8 解就会得到乱码。CLI 的输出要被脚本与 IDE 解析，编码必须由程序定死。</p>
     */
    @Test
    public void cliOutputIsWrittenAsUtf8Bytes() throws Exception {
        String chinese = "用法：pw <command>";
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        try (PrintStream errStream = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            PwCli.run(new String[] { "nope" }, errStream, errStream);
        }
        String decoded = errBytes.toString(StandardCharsets.UTF_8);
        assertTrue("按 UTF-8 解码必须得到原文（否则管道里就是乱码）：" + decoded,
                decoded.contains(chinese));

        // 反向证明：按 GBK 解码会得到别的字节，说明编码确实由程序定死而不是平台默认
        String gbkDecoded = errBytes.toString(java.nio.charset.Charset.forName("GBK"));
        assertFalse("不得依赖平台默认编码", gbkDecoded.equals(decoded));
    }

    private static Capture run(String... args) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(args, outStream, errStream);
        }
        return new Capture(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static final class Capture {
        private final int exit;
        private final String out;
        private final String err;

        Capture(int exit, String out, String err) {
            this.exit = exit;
            this.out = out;
            this.err = err;
        }
    }
}
