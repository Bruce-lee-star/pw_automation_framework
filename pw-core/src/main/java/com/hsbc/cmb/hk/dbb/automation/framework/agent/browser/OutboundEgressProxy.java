package com.hsbc.cmb.hk.dbb.automation.framework.agent.browser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 本机出站代理闸：浏览器会话的<b>每一条</b>出站请求都必须先过它。
 *
 * <p>存在的理由是 Playwright 路由层的实测边界：{@code context.route("**")} 只看得见浏览器发起的
 * 第一跳，服务端 302 之后的那一跳在浏览器网络栈内部完成，路由回调一次都不触发（靶场实测：
 * 白名单页面 302 跳到 {@code 169.254.169.254}，守卫计数不变，导航挂到 30s 超时；
 * {@code route.fetch(maxRedirects=0)} 也收不回跟随）。也就是说"每一跳都拦截"在路由层做不到，
 * 只能下移到网络层。</p>
 *
 * <p>判定点放在请求真正出网之前：CONNECT（HTTPS 隧道）按 {@code https://host/} 判定，
 * 明文请求按原始绝对 URI 判定，拒绝的连接<b>直接断开</b>——不回 403，因为回 403 会让浏览
 * 器把那条策略响应当成目标站点的响应渲染出来。判定复用 {@link OutboundRequestGuard}，
 * 与入口校验、路由层守卫同一套口径。</p>
 *
 * <p>只监听回环地址；连接数上限 32，超限直接关闭（不排队、不无限建线程）；
 * {@link #close()} 关闭监听与全部在途套接字。代理不解析 TLS 内容，也不改写响应。</p>
 */
public final class OutboundEgressProxy implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(OutboundEgressProxy.class);

    /** 请求头上限：超过即视为异常请求并断开，避免被慢速长头拖住。 */
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    /** 建连超时：拒绝与不通都要在有限时间内给浏览器答复。 */
    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    /** 同时处理的连接上限：浏览器单 host 通常 6 条，32 足够覆盖多标签页且不至于失控。 */
    private static final int MAX_CONNECTIONS = 32;
    /** 搬运缓冲区：8KB 足够跑满回环，又不至于把内存放大。 */
    private static final int RELAY_BUFFER_BYTES = 8 * 1024;
    /** 头部之后最多再看这么多字节用于定位 {@code \r\n\r\n}（边界重叠，不需第二次读）。 */
    private static final String HEAD_END = "\r\n\r\n";

    private final OutboundRequestGuard guard;
    private final ServerSocket serverSocket;
    private final ThreadPoolExecutor connections;
    private final Thread acceptor;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicReference<String> lastRejectedUrl = new AtomicReference<>("");

    private OutboundEgressProxy(OutboundRequestGuard guard, ServerSocket serverSocket) {
        this.guard = guard;
        this.serverSocket = serverSocket;
        this.connections = new ThreadPoolExecutor(0, MAX_CONNECTIONS, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "pw-egress-conn");
                    thread.setDaemon(true);
                    return thread;
                });
        this.acceptor = new Thread(this::acceptLoop, "pw-egress-accept");
        this.acceptor.setDaemon(true);
    }

    /**
     * 在回环地址的随机端口上启动代理。
     *
     * @param guard 逐请求判定；{@code null} 直接抛——没有判定的代理等于全通代理，不允许存在
     */
    public static OutboundEgressProxy start(OutboundRequestGuard guard) throws IOException {
        if (guard == null) {
            throw new IllegalArgumentException("an egress proxy without a guard would forward everything");
        }
        ServerSocket socket = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
        OutboundEgressProxy proxy = new OutboundEgressProxy(guard, socket);
        proxy.acceptor.start();
        LOGGER.info("Egress proxy listening at {}", proxy.url());
        return proxy;
    }

    /** Chromium 代理配置需要的形式，例如 {@code http://127.0.0.1:51234}。 */
    public String url() {
        return "http://127.0.0.1:" + serverSocket.getLocalPort();
    }

    /** 已被拒绝的出站请求数（供用例断言"确实拦到了东西"）。 */
    public long rejectedCount() {
        return rejected.get();
    }

    /** 最近一次被拒绝的目标（原始决策 URL）。 */
    public String lastRejectedUrl() {
        return lastRejectedUrl.get();
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        closeQuietly(serverSocket);
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        sockets.clear();
        connections.shutdownNow();
        try {
            acceptor.join(1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            Socket client;
            try {
                client = serverSocket.accept();
            } catch (IOException | RuntimeException e) {
                //  关停即退出；其余情况也退出，避免在坏监听上空转。
                return;
            }
            sockets.add(client);
            try {
                connections.execute(() -> handle(client));
            } catch (RejectedExecutionException e) {
                //  连接数已满：直接关掉比排队更安全，浏览器看到连接失败而不是静默挂住。
                sockets.remove(client);
                closeQuietly(client);
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            InputStream in = new BufferedInputStream(client.getInputStream());
            String head = readHead(in);
            if (head == null) {
                return;
            }
            int firstLineEnd = head.indexOf("\r\n");
            String requestLine = firstLineEnd < 0 ? head : head.substring(0, firstLineEnd);
            String[] parts = requestLine.split(" ");
            if (parts.length < 3) {
                writeStatusAndClose(client, 400, "Bad Request");
                return;
            }
            String method = parts[0];
            String target = parts[1];
            String version = parts[2];

            if ("CONNECT".equalsIgnoreCase(method)) {
                String decisionUrl = "https://" + target + "/";
                String rejection = guard.rejection(decisionUrl);
                if (rejection != null) {
                    reject(client, decisionUrl, rejection);
                    return;
                }
                upstream = connect(hostOf(target), portOf(target, 443));
                if (upstream == null) {
                    writeStatusAndClose(client, 502, "Bad Gateway");
                    return;
                }
                OutputStream out = client.getOutputStream();
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                relay(client, upstream);
                return;
            }

            URI uri;
            try {
                uri = new URI(target);
            } catch (Exception e) {
                writeStatusAndClose(client, 400, "Bad Request");
                return;
            }
            if (!uri.isAbsolute() || uri.getHost() == null) {
                //  没有绝对 URI 就无法判定目标，直接拒绝（不能当透明代理猜）。
                writeStatusAndClose(client, 400, "Bad Request");
                return;
            }
            String rejection = guard.rejection(target);
            if (rejection != null) {
                reject(client, target, rejection);
                return;
            }
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            upstream = connect(uri.getHost(), port);
            if (upstream == null) {
                writeStatusAndClose(client, 502, "Bad Gateway");
                return;
            }
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            String originForm = uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
            OutputStream out = upstream.getOutputStream();
            out.write((method + " " + originForm + " " + version + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(head.substring(firstLineEnd + 2).getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            relay(client, upstream);
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("egress proxy connection ended: {}", e.toString());
        } finally {
            //  try/finally 而不是 try-with-resources：relay 已经把两端关过一次，
            //  这里只兜"解析阶段就失败"的路径，重复关闭是幂等的。
            closeQuietly(upstream);
            closeQuietly(client);
            sockets.remove(client);
        }
    }

    /**
     * 读取请求头，返回<b>含</b>结尾空行的整段头（不含多余字节）。
     *
     * <p>逐字节读到 {@code \r\n\r\n} 为止：代理必须原样转发头部，任何按行解码都可能破坏头部字节；
     * 用滑动窗口而不是"读到 EOF"，否则不带 body 的请求会一直等到浏览器关连接。</p>
     */
    private static String readHead(InputStream in) throws IOException {
        byte[] buffer = new byte[MAX_HEADER_BYTES];
        int length = 0;
        while (length < MAX_HEADER_BYTES) {
            int read = in.read();
            if (read < 0) {
                //  连请求行都没读全就 EOF：不是 HTTP 流量（或客户端提前放弃）。
                return null;
            }
            buffer[length++] = (byte) read;
            if (length >= 4 && endsWithHeadEnd(buffer, length)) {
                return new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    private static boolean endsWithHeadEnd(byte[] buffer, int length) {
        byte[] tail = HEAD_END.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < tail.length; i++) {
            if (buffer[length - tail.length + i] != tail[i]) {
                return false;
            }
        }
        return true;
    }

    private static String hostOf(String authority) {
        int colon = authority.lastIndexOf(':');
        return colon < 0 ? authority : authority.substring(0, colon);
    }

    private static int portOf(String authority, int fallback) {
        int colon = authority.lastIndexOf(':');
        if (colon < 0) {
            return fallback;
        }
        try {
            return Integer.parseInt(authority.substring(colon + 1));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 拒绝：记一笔后<b>直接断开</b>。
     *
     * <p>刻意不回 403——回了 403，浏览器会把那条策略响应当成目标站点的响应渲染出来，
     * 页面就"停在"被拒绝的地址上；断开表现为网络失败，目标内容一个字节都拿不到。</p>
     */
    private void reject(Socket client, String url, String reason) {
        rejected.incrementAndGet();
        lastRejectedUrl.set(url);
        LOGGER.warn("Blocked outbound request at the egress proxy: {} ({})", url, reason);
        closeQuietly(client);
    }

    private Socket connect(String host, int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS);
            socket.setTcpNoDelay(true);
            sockets.add(socket);
            return socket;
        } catch (IOException | IllegalArgumentException e) {
            closeQuietly(socket);
            LOGGER.debug("egress proxy cannot reach {}:{}: {}", host, port, e.toString());
            return null;
        }
    }

    /** 双向搬运；任一方向 EOF 或出错即两端都关，让另一方向尽快收敛。 */
    private void relay(Socket client, Socket upstream) {
        Thread back = new Thread(() -> pump(upstream, client), "pw-egress-relay");
        back.setDaemon(true);
        back.start();
        pump(client, upstream);
        try {
            back.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void pump(Socket from, Socket to) {
        byte[] buffer = new byte[RELAY_BUFFER_BYTES];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("egress proxy relay ended: {}", e.toString());
        } finally {
            closeQuietly(to);
            sockets.remove(from);
        }
    }

    private static void writeStatusAndClose(Socket socket, int status, String message) throws IOException {
        byte[] body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + httpReason(status) + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static String httpReason(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 502 -> "Bad Gateway";
            default -> "Error";
        };
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            //  关停路径上不做补偿动作，但要留痕：套接字关闭失败是排查"端口占用"的唯一线索。
            LOGGER.trace("egress proxy close failed: {}", e.toString());
        }
    }
}