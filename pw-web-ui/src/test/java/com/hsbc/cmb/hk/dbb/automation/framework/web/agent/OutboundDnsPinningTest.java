package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundEgressProxy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.OutboundUrlPolicy;
import com.microsoft.playwright.Browser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * DNS 校验与代理建连必须钉在同一组地址上，且 STRICT 模式的网络层判据不得退化成纯字符串白名单。
 *
 * <p>入口校验拿到的是"当时"的 IP；若代理在建连时重新解析主机名，中间的 DNS 翻转就能把
 * 已校验的公网域名引到内网地址。这里直接对着代理发裸 HTTP 请求，证明校验过的地址就是
 * 实际建立 TCP 连接的地址，且原始 hostname 仍保留在 Host 头里。</p>
 */
public class OutboundDnsPinningTest {

    private static final String BODY = "pinned-response";

    private String previousGuardMode;
    private String previousAllowedOrigins;
    private String previousAllowLoopback;
    private String previousAllowUnresolved;
    private String previousSchemes;
    private String previousFileRoots;
    private FixtureServer fixture;
    private OutboundEgressProxy proxy;

    @Before
    public void saveProperties() {
        previousGuardMode = System.getProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY);
        previousAllowedOrigins = System.getProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY);
        previousAllowLoopback = System.getProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        previousAllowUnresolved = System.getProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY);
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
    }

    @After
    public void restore() {
        if (proxy != null) {
            proxy.close();
            proxy = null;
        }
        if (fixture != null) {
            fixture.close();
            fixture = null;
        }
        restore(RedirectValidationPolicy.REDIRECT_GUARD_KEY, previousGuardMode);
        restore(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, previousAllowedOrigins);
        restore(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, previousAllowLoopback);
        restore(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY, previousAllowUnresolved);
        restore(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        restore(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void validatedAddressIsTheAddressTheProxyConnectsTo() throws Exception {
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
        fixture = FixtureServer.start();
        List<String> validated = new CopyOnWriteArrayList<>();
        OutboundEgressProxy.AddressGuard policy = OutboundUrlPolicy.addressGuard();
        proxy = OutboundEgressProxy.start(url -> null, address -> {
            String rejection = policy.rejection(address);
            if (rejection == null) {
                validated.add(address.getHostAddress());
            }
            return rejection;
        });

        String authority = "localhost:" + fixture.port();
        String response = roundTrip(proxy, "GET http://" + authority + "/pin HTTP/1.1\r\n"
                + "Host: " + authority + "\r\n\r\n");

        assertTrue("钉住的解析地址必须完成转发: " + response, response.contains(BODY));
        assertFalse("校验过的地址不应被代理拒绝", validated.isEmpty());
        assertTrue("实际建连的 IP 必须来自已校验集合: " + validated + " vs " + proxy.lastConnectedAddress(),
                validated.contains(proxy.lastConnectedAddress()));
        assertEquals("回环靶场地址必须可达", "127.0.0.1", proxy.lastConnectedAddress());
        assertEquals("Host 头必须保留原始 hostname 而非 IP", "Host: " + authority, fixture.lastHost());
        assertEquals("放行路径不得记账", 0L, proxy.rejectedCount());
        assertNotNull("地址级判据必须挡住链路本地等内部段",
                policy.rejection(InetAddress.getByName("169.254.169.254")));
    }

    @Test
    public void strictModeEgressGuardStillAppliesDnsPolicy() throws Exception {
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "strict");
        System.clearProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        fixture = FixtureServer.start();
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY,
                "http://127.0.0.1:" + fixture.port() + ", http://169.254.169.254,"
                        + " http://unresolved-host.invalid");
        RouteTestBedHarness harness = new RouteTestBedHarness();
        proxy = harness.attachEgressProxy(new Browser.NewContextOptions());
        assertNotNull("STRICT 模式必须挂网络层出站代理", proxy);

        //  字符串白名单已经放行 127.0.0.1，但 OutboundUrlPolicy 的回环/IP 段判据必须继续生效。
        String response = roundTrip(proxy, "GET http://127.0.0.1:" + fixture.port() + "/probe HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + fixture.port() + "\r\n\r\n");
        assertEquals("白名单内的回环目标也必须被解析级判据挡住", "", response);
        assertEquals("拒绝必须记账", 1L, proxy.rejectedCount());
        assertEquals("被拒请求不得到达靶场", 0, fixture.hits());

        assertNotNull("STRICT 组合判据必须挡住元数据 IP",
                RouteTestBedHarness.strictEgressGuard().rejection("http://169.254.169.254/latest/"));
        assertNotNull("STRICT 组合判据必须挡住本地解析失败的域名",
                RouteTestBedHarness.strictEgressGuard().rejection("http://unresolved-host.invalid/"));
        assertNotNull("地址级判据必须挡住回环地址",
                OutboundUrlPolicy.addressGuard().rejection(InetAddress.getByName("127.0.0.1")));

        //  显式打开本机测试开关后，白名单内的回环靶场仍可正常访问（组合判据不是二选一）。
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
        assertNull("回环放行开关下白名单内目标应放行",
                RouteTestBedHarness.strictEgressGuard().rejection("http://127.0.0.1:" + fixture.port() + "/ok"));
        assertNotNull("回环开关不得放宽内部 IP 段",
                OutboundUrlPolicy.addressGuard().rejection(InetAddress.getByName("169.254.169.254")));
    }

    private static String roundTrip(OutboundEgressProxy proxy, String request) throws IOException {
        String url = proxy.url();
        int port = Integer.parseInt(url.substring(url.lastIndexOf(':') + 1));
        StringBuilder received = new StringBuilder();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(3_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                received.append(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
            }
        } catch (SocketTimeoutException e) {
            //  长连接未关闭时读到超时即可，已收到的内容仍然有效。
        }
        return received.toString();
    }

    /** 最小靶场：回一个 200 与固定正文，并记录 Host 头与命中次数。 */
    private static final class FixtureServer {
        private final ServerSocket serverSocket;
        private final java.util.concurrent.atomic.AtomicBoolean running =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        private final java.util.concurrent.atomic.AtomicInteger hits =
                new java.util.concurrent.atomic.AtomicInteger();
        private volatile String lastHost = "";

        private FixtureServer(ServerSocket serverSocket) {
            this.serverSocket = serverSocket;
            Thread acceptor = new Thread(this::acceptLoop, "dns-pinning-fixture");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        static FixtureServer start() throws IOException {
            return new FixtureServer(new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")));
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        int hits() {
            return hits.get();
        }

        String lastHost() {
            return lastHost;
        }

        private void acceptLoop() {
            while (running.get()) {
                try (Socket socket = serverSocket.accept()) {
                    hits.incrementAndGet();
                    socket.setSoTimeout(3_000);
                    StringBuilder head = new StringBuilder();
                    int matched = 0;
                    int read;
                    while ((read = socket.getInputStream().read()) >= 0) {
                        head.append((char) read);
                        if (read == '\n') {
                            matched++;
                            if (matched >= 2) {
                                break;
                            }
                        } else if (read != '\r') {
                            matched = 0;
                        }
                    }
                    for (String line : head.toString().split("\r\n")) {
                        if (line.startsWith("Host:")) {
                            lastHost = line;
                        }
                    }
                    byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
                    String response = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n";
                    OutputStream out = socket.getOutputStream();
                    out.write(response.getBytes(StandardCharsets.ISO_8859_1));
                    out.write(body);
                    out.flush();
                } catch (IOException e) {
                    if (!running.get()) {
                        return;
                    }
                }
            }
        }

        void close() {
            running.set(false);
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                //  端口随进程释放。
            }
        }
    }
}
