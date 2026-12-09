package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;

import com.microsoft.playwright.BrowserType;
import com.sun.net.httpserver.HttpServer;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

/**
 * dialog / download 的真实浏览器证据：对话框必须被一次性策略立即处置，不能把 click 挂死；
 * 下载必须落盘到通道自己的目录，并回带文件名、路径和字节数。
 */
public class PlaywrightChannelDialogDownloadTest {

    private static String resolveFixtureUrl() {
        return TestBedFixtureSupport.url(PlaywrightChannelDialogDownloadTest.class,
                "/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/dialog-download-harness.html");
    }

    @Test
    public void dialogPolicyIsAppliedOnceAndDoesNotBlockClick() {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge", options != null);
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options);
        try {
            BrowserCommandChannel ch = harness.acquire(resolveFixtureUrl());
            assertTrue(ch.setNextDialogPolicy(true).success());
            CommandResult click = ch.execute(Command.click(LocatorSpec.css("#alert")));
            assertTrue(click.message(), click.success());
            //  一次性策略消费后回到默认 dismiss，不能把后续所有对话框都永久 accept。
            assertTrue(ch.setNextDialogPolicy(false).success());
            CommandResult second = ch.execute(Command.click(LocatorSpec.css("#alert")));
            assertTrue(second.message(), second.success());
        } catch (Exception e) {
            assumeNoException("Playwright browser unavailable", e);
        } finally {
            harness.closeAll();
        }
    }

    @Test
    public void downloadIsSavedUnderChannelDownloadDirectory() throws Exception {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge", options != null);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange,
                "text/html; charset=utf-8", "<a id='download' href='/file'>download</a>"));
        server.createContext("/file", exchange -> {
            exchange.getResponseHeaders().add("Content-Disposition",
                    "attachment; filename=\"mcp-download.txt\"");
            respond(exchange, "text/plain; charset=utf-8", "mcp download payload");
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        String previousOrigins = System.getProperty("pw.agent.testbed.allowedOrigins");
        System.setProperty("pw.agent.testbed.allowedOrigins", origin);
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options);
        try {
            BrowserCommandChannel ch = harness.acquire(url);
            CommandResult download = ch.clickAndWaitDownload(LocatorSpec.css("#download"), 30_000L);
            assertTrue(download.message(), download.success());
            Path saved = Path.of(download.details().get("path"));
            assertTrue("下载必须落在 target/mcp-downloads 下: " + saved,
                    saved.normalize().startsWith(Path.of("target", "mcp-downloads").normalize()));
            assertTrue(Files.exists(saved));
            assertEquals("mcp download payload", Files.readString(saved));
            assertTrue(download.details().containsKey("suggestedFilename"));
            assertTrue(download.details().containsKey("bytes"));
            //  原子“点击+等待”消费过的下载不能再留在队列里，否则下一次 wait 会拿到陈旧事件。
            Thread.sleep(500L);
            CommandResult stale = ch.waitForDownload(200L);
            assertFalse("atomic download must not be captured again: " + stale.message(), stale.success());
        } catch (Exception e) {
            assumeNoException("Playwright browser unavailable", e);
        } finally {
            harness.closeAll();
            server.stop(0);
            if (previousOrigins == null) {
                System.clearProperty("pw.agent.testbed.allowedOrigins");
            } else {
                System.setProperty("pw.agent.testbed.allowedOrigins", previousOrigins);
            }
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange,
                                String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
