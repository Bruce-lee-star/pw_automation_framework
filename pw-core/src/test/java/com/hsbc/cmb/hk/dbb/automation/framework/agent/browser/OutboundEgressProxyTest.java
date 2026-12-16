package com.hsbc.cmb.hk.dbb.automation.framework.agent.browser;

import org.junit.After;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 出站代理闸的协议层用例：不启浏览器，直接用套接字验证"放行的转发到位、拒绝的连不上"。
 *
 * <p>代理是浏览器唯一出网路径，它自身的正确性不能靠浏览器用例间接证明，所以这里用裸 HTTP 往返
 * 把两种形态（明文绝对 URI、HTTPS 的 CONNECT 隧道）各验一遍。</p>
 *
 * <p>2026-12-16 复修：上一版 {@code readHead} 等不到结束标志（把 {@code \r\n\r\n} 当成
 * "连续两个 {@code \n}"），于是"客户端写完了、代理还在等"→ 读到客户端关闭 → 表现为
 * "accept 两毫秒后 head 为 null"。现在按字节滑动窗口找 {@code \r\n\r\n}，并且在拿到头之后
 * 才建上游连接。</p>
 */
public class OutboundEgressProxyTest {

    private static final String BODY = "proxy-body";

    private FixtureServer fixture;
    private OutboundEgressProxy proxy;

    @After
    public void tearDown() {
        if (proxy != null) {
            proxy.close();
            proxy = null;
        }
        if (fixture != null) {
            fixture.close();
            fixture = null;
        }
    }

    @Test
    public void allowedPlainRequestIsForwardedAndTheBodyComesBack() throws Exception {
        fixture = FixtureServer.start();
        proxy = OutboundEgressProxy.start(url -> null);

        String response = roundTrip(proxy, "GET " + fixture.origin() + "/page HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n\r\n");

        assertTrue("放行的请求必须真的转发到目标并拿回响应，实际: " + response, response.contains("200 OK"));
        assertTrue("响应体必须完整回给客户端", response.contains(BODY));
        assertEquals("放行不应记账", 0L, proxy.rejectedCount());
        assertEquals("放行的请求必须到达靶场", 1, fixture.hits());
    }

    @Test
    public void rejectedPlainRequestGetsNoResponseAtAll() throws Exception {
        fixture = FixtureServer.start();
        proxy = OutboundEgressProxy.start(url -> "denied by policy");

        String response = roundTrip(proxy, "GET http://169.254.169.254/latest/meta-data/ HTTP/1.1\r\n"
                + "Host: 169.254.169.254\r\n\r\n");

        assertEquals("拒绝必须表现为连接直接断开，不回任何内容", "", response);
        assertEquals("拒绝必须记账", 1L, proxy.rejectedCount());
        assertEquals("必须记在被拒的目标上",
                "http://169.254.169.254/latest/meta-data/", proxy.lastRejectedUrl());
        assertEquals("被拒的请求不得到达任何目标", 0, fixture.hits());
    }

    @Test
    public void rejectedHttpsTunnelNeverReachesTheTarget() throws Exception {
        fixture = FixtureServer.start();
        proxy = OutboundEgressProxy.start(url -> url.startsWith("https://") ? "tls target not allowed" : null);

        String response = roundTrip(proxy, "CONNECT 127.0.0.1:" + fixture.port() + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + fixture.port() + "\r\n\r\n");

        assertEquals("CONNECT 被拒时不得返回 200 Connection Established", "", response);
        assertEquals("拒绝必须记账", 1L, proxy.rejectedCount());
        assertEquals("隧道不得建立", 0, fixture.hits());
    }

    @Test
    public void allowedHttpsTunnelIsEstablishedAndBytesFlow() throws Exception {
        fixture = FixtureServer.start();
        proxy = OutboundEgressProxy.start(url -> null);

        String url = proxy.url();
        int port = Integer.parseInt(url.substring(url.lastIndexOf(':') + 1));
        StringBuilder received = new StringBuilder();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("CONNECT 127.0.0.1:" + fixture.port() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            String established = readUntil(in, "\r\n\r\n");
            assertTrue("隧道必须建立，实际: " + established, established.contains("200"));
            out.write("GET /tunneled HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            byte[] buffer = new byte[2048];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                received.append(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
            }
        } catch (SocketTimeoutException e) {
            //  隧道保持打开时读到超时即可，已收到的内容仍然有效。
        }
        assertTrue("隧道内字节必须双向搬运，实际: " + received, received.toString().contains(BODY));
    }

    private static String readUntil(InputStream in, String marker) throws IOException {
        StringBuilder seen = new StringBuilder();
        int matched = 0;
        int read;
        while ((read = in.read()) >= 0) {
            seen.append((char) read);
            matched = read == marker.charAt(matched) ? matched + 1 : (read == marker.charAt(0) ? 1 : 0);
            if (matched == marker.length()) {
                return seen.toString();
            }
        }
        return seen.toString();
    }

    private static String roundTrip(OutboundEgressProxy proxy, String request) throws IOException {
        String url = proxy.url();
        int port = Integer.parseInt(url.substring(url.lastIndexOf(':') + 1));
        StringBuilder received = new StringBuilder();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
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

    /** 最小靶场：回一个 200 和固定正文，并记录被访问次数（用来断言"根本没到达"）。 */
    private static final class FixtureServer {

        private final ServerSocket serverSocket;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicInteger hits = new AtomicInteger();

        private FixtureServer(ServerSocket serverSocket) {
            this.serverSocket = serverSocket;
            Thread acceptor = new Thread(this::acceptLoop, "egress-proxy-fixture");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        static FixtureServer start() throws IOException {
            return new FixtureServer(new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")));
        }

        String origin() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        int hits() {
            return hits.get();
        }

        private void acceptLoop() {
            while (running.get()) {
                try (Socket socket = serverSocket.accept()) {
                    hits.incrementAndGet();
                    socket.setSoTimeout(3_000);
                    drainHead(socket.getInputStream());
                    byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
                    String head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n";
                    OutputStream out = socket.getOutputStream();
                    out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                    out.write(body);
                    out.flush();
                } catch (IOException e) {
                    if (!running.get()) {
                        return;
                    }
                }
            }
        }

        /** 读到 {@code \r\n\r\n} 为止：按"连续两个 {@code \n}"判定会把 GET 头一直读下去。 */
        private static void drainHead(InputStream in) throws IOException {
            int matched = 0;
            int read;
            while ((read = in.read()) >= 0) {
                if (read == '\n') {
                    matched++;
                    if (matched >= 2) {
                        return;
                    }
                } else if (read != '\r') {
                    matched = 0;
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