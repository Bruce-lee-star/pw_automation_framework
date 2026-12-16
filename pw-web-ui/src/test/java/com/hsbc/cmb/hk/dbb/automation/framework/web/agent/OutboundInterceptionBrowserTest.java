package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundRequestGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import org.junit.After;
import org.junit.Ignore;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * 出站拦截的<b>真浏览器</b>端到端用例：判据、宿主、路由拦截器三段串起来跑一遍。
 *
 * <p>此前只有两层验证——{@code OutboundUrlPolicy} 判据单测，和运行时审计流断言（守卫返回拒绝字符串）。
 * 两层都停在"守卫说了什么"，没有一层证明"请求真的没发出去"。这里补上：本机起一个真实的 HTTP 靶场，
 * 让浏览器自己发起跨域 fetch 与 302 跳转，断言载荷取不回来、页面没落到元数据服务、守卫确实被调用。</p>
 *
 * <p>威胁模型就是 P2-3 记的那条：入口校验只管首跳，子资源与服务端重定向是浏览器自己发的请求，
 * 只有在网络层逐请求拦截才挡得住。因此靶场故意把逃逸地址写成云元数据端点
 * {@code 169.254.169.254}——它是企业内部最典型的凭据外泄目标。</p>
 */
public class OutboundInterceptionBrowserTest {

    private static final String METADATA_ORIGIN = "http://169.254.169.254";
    private static final String METADATA_URL = METADATA_ORIGIN + "/latest/meta-data/iam/security-credentials/";
    private static final int PAGE_TIMEOUT_MILLIS = 15_000;

    private FixtureServer server;
    private RouteTestBedHarness harness;

    @After
    public void tearDown() {
        if (harness != null) {
            harness.closeAll();
            harness = null;
        }
        if (server != null) {
            server.close();
            server = null;
        }
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, "");
        System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, "");
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "");
    }

    /** 子资源（fetch/XHR）逃逸：浏览器自己发起的请求必须被网络层拦下，载荷取不回来。 */
    @Test
    public void crossOriginFetchIsAbortedAtTheNetworkLayer() throws Exception {
        RecordingGuard guard = new RecordingGuard();
        Page page = openFixturePage(guard);

        Object outcome = page.evaluate("async () => {"
                + "  try {"
                + "    const response = await fetch('" + METADATA_URL + "');"
                + "    const body = await response.text();"
                + "    return 'LEAK:' + body;"
                + "  } catch (error) {"
                + "    return 'BLOCKED:' + error.name;"
                + "  }"
                + "}");

        String result = String.valueOf(outcome);
        assertTrue("跨域 fetch 必须失败而不是拿回响应体，实际: " + result, result.startsWith("BLOCKED:"));
        assertTrue("守卫必须被真实请求触发过", guard.rejections() >= 1);
        assertEquals("被拦的必须是元数据端点", METADATA_ORIGIN, guard.originOfFirstRejection());
        assertTrue("页面不得因拦截而离开靶场 origin，实际: " + page.url(),
                page.url().startsWith(server.origin() + "/"));
    }

    /**
     * 服务端 302 逃逸：<b>当前未修复，用例先挂起</b>。
     *
     * <p>靶场实测（STRICT 与守卫分支都试过）：{@code context.route("**")} 只看得见第一跳，302 之后那一跳
     * 在浏览器网络栈内部完成，路由回调一次都不触发——白名单页面跳到 {@code 169.254.169.254} 时守卫从未被调用，
     * 导航一直挂到 30s 超时。改用 {@code route.fetch(maxRedirects=0)} 想把跟随收回来，实测仍会跟随并同样挂住。
     *
     * <p>结论：逐跳拦截在 Playwright 路由层做不到，必须落到浏览器下层（会话级出站代理，见报告第八节）。
     * 修好之后把本方法的 {@code @Ignore} 摘掉即可当验收用例。</p>
     */
    @Ignore("Playwright 路由层看不到重定向第二跳；待会话级出站代理落地后启用")
    @Test
    public void serverSideRedirectToMetadataIsAbortedMidChain() throws Exception {
        RecordingGuard guard = new RecordingGuard();
        Page page = openFixturePage(guard);
        int before = guard.rejections();

        boolean navigationFailed = false;
        try {
            page.navigate(server.origin() + "/to-metadata");
        } catch (RuntimeException expected) {
            //  被 abort 的主帧导航在 Playwright 侧表现为导航失败，这是预期结果而非用例失败。
            navigationFailed = true;
        }

        assertTrue("跳到元数据端点的第二跳必须被拦下", guard.rejections() > before);
        assertEquals("被拦的必须是元数据端点", METADATA_ORIGIN, guard.originOfFirstRejection());
        assertFalse("被拦截后页面不得落在元数据服务上，实际: " + page.url(),
                page.url().startsWith(METADATA_ORIGIN));
        //  拦截发生在浏览器网络栈之前，浏览器只看到"网络失败"：要么导航直接抛错，要么停在错误页。
        assertTrue("拦截必须表现为导航失败或错误页", navigationFailed
                || !page.url().startsWith(server.origin() + "/to-metadata"));
    }

    private Page openFixturePage(RecordingGuard guard) throws IOException {
        server = FixtureServer.start();
        //  入口准入与网络层守卫共用同一套 origin 口径：靶场本机 origin 放行，其余一律拒绝。
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, server.origin());
        //  守卫装在 WARN 模式，专门验证"WARN 不等于不设防"这条闸门；STRICT 有它自己的拦截器。
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");

        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge 才能跑真实拦截", options != null);
        harness = new RouteTestBedHarness(null, options);
        harness.installOutboundGuard(guard);
        BrowserCommandChannel channel = harness.acquire(server.origin() + "/index.html");
        assertTrue("靶场会话必须建立", harness.hasPlaywrightInstance());
        assertEquals("靶场通道必须登记为当前会话", 1, ((PlaywrightChannel) channel).count(
                com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec.css("#marker")));
        Page page = harness.lastPage();
        page.setDefaultTimeout(PAGE_TIMEOUT_MILLIS);
        return page;
    }

    /**
     * 只放行靶场本机 origin 的守卫；其余一律拒绝并记账。
     *
     * <p>记账是判据的一部分：只断言"浏览器拿不到数据"分不清是守卫拦的还是网络本来就不通，
     * 必须同时证明守卫真的被这些请求触发过。</p>
     */
    private static final class RecordingGuard implements OutboundRequestGuard {

        private final List<String> rejected = new CopyOnWriteArrayList<>();

        @Override
        public String rejection(String url) {
            if (url != null && (url.startsWith("http://127.0.0.1:") || url.startsWith("file:"))) {
                return null;
            }
            rejected.add(String.valueOf(url));
            return "not a sandbox origin";
        }

        int rejections() {
            return rejected.size();
        }

        String originOfFirstRejection() {
            if (rejected.isEmpty()) {
                return "";
            }
            String first = rejected.get(0);
            int slash = first.indexOf('/', "https://".length());
            return slash < 0 ? first : first.substring(0, slash);
        }
    }

    /**
     * 最小 HTTP 靶场：一个首页 + 一条指向元数据端点的 302。
     *
     * <p>用裸 {@link ServerSocket} 而不是测试框架的桩服务：需要的就是一段真实 HTTP 往返，
     * 且 302 的 {@code Location} 必须由服务端给出——客户端侧的"跳转"证明不了"第二跳不经入口校验"。</p>
     */
    private static final class FixtureServer {

        private final ServerSocket serverSocket;
        private final Thread acceptor;
        private final AtomicBoolean running = new AtomicBoolean(true);

        private FixtureServer(ServerSocket serverSocket) {
            this.serverSocket = serverSocket;
            this.acceptor = new Thread(this::acceptLoop, "pw-outbound-fixture");
            this.acceptor.setDaemon(true);
        }

        static FixtureServer start() throws IOException {
            FixtureServer server = new FixtureServer(new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")));
            server.acceptor.start();
            return server;
        }

        String origin() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running.get()) {
                try (Socket socket = serverSocket.accept()) {
                    serve(socket);
                } catch (IOException e) {
                    //  关停路径上 accept 会抛异常，属于预期退出，不打印噪音。
                    if (running.get()) {
                        return;
                    }
                }
            }
        }

        private void serve(Socket socket) throws IOException {
            String path = requestPath(socket.getInputStream());
            socket.getOutputStream().write(responseFor(path).getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        }

        private static String requestPath(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int ch;
            while ((ch = in.read()) >= 0 && ch != '\n') {
                if (ch != '\r') {
                    line.append((char) ch);
                }
            }
            String[] parts = line.toString().split(" ");
            return parts.length >= 2 ? parts[1] : "/";
        }

        private String responseFor(String path) {
            if ("/to-metadata".equals(path)) {
                return "HTTP/1.1 302 Found\r\n"
                        + "Location: " + METADATA_URL + "\r\n"
                        + "Content-Length: 0\r\n"
                        + "Connection: close\r\n\r\n";
            }
            if ("/index.html".equals(path)) {
                return page("<div id=\"marker\">fixture</div>");
            }
            return "HTTP/1.1 404 Not Found\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: 9\r\n"
                    + "Connection: close\r\n\r\nnot found";
        }

        private static String page(String body) {
            byte[] bytes = ("<!doctype html><html><head><title>pw-outbound-fixture</title></head><body>"
                    + body + "</body></html>").getBytes(StandardCharsets.UTF_8);
            return "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/html; charset=utf-8\r\n"
                    + "Content-Length: " + bytes.length + "\r\n"
                    + "Connection: close\r\n\r\n"
                    + new String(bytes, StandardCharsets.UTF_8);
        }

        void close() {
            running.set(false);
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                //  关停失败无需处理：端口随进程释放。
            }
        }
    }
}