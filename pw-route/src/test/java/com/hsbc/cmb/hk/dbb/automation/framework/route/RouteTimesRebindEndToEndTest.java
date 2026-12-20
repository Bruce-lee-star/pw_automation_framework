package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * 真实浏览器验证：同 pattern 重复注册时，{@code times} 必须以最新规则为准同步到原生路由（评审 #90）。
 *
 * <p>用例先注册一条带 times 的 MOCK，再注册同 pattern 的新 times，随后用 fetch 连续发起请求：
 * 若驱动层仍沿用首次绑定的次数，后续请求的响应体会与 mock 不符（落到靶场真实响应）。
 * 覆盖「次数增大 / 次数减小 / times(0) 恢复不限」三种变更方向。
 *
 * <p><b>环境守卫</b>：靶场 8899 不可达或 Playwright 浏览器不可用时经 {@link Assume} 跳过，
 * 与 {@code RouteCaptureBodyEndToEndTest} 同口径，不污染默认单测门禁。
 */
public class RouteTimesRebindEndToEndTest {

    private static final String TESTBED = "http://127.0.0.1:8899";
    private static final String API = "/api/times-rebind";
    private static final String MOCK_BODY = "{\"marker\":\"mocked\"}";

    private Playwright playwright;
    private Browser browser;
    private BrowserContext ctx;

    @Before
    public void setup() {
        Assume.assumeTrue("route-testbed 8899 不可达 -> 跳过端到端", isTestbedReachable());
        Assume.assumeTrue("Playwright chromium 未安装（避免触发在线下载卡住） -> 跳过端到端",
                isChromiumInstalled());
        try {
            this.playwright = Playwright.create();
        } catch (Exception e) {
            Assume.assumeNoException("Playwright 浏览器不可用 -> 跳过端到端", e);
        }
        this.browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
        this.ctx = browser.newContext();
    }

    @After
    public void cleanup() {
        if (ctx != null) {
            try {
                RouteEngine.shutdown(ctx);
            } catch (Exception ignored) {
                // 收尾尽力而为
            }
            try {
                ctx.close();
            } catch (Exception ignored) {
                // 收尾尽力而为
            }
        }
        if (browser != null) {
            try {
                browser.close();
            } catch (Exception ignored) {
                // 收尾尽力而为
            }
        }
        if (playwright != null) {
            try {
                playwright.close();
            } catch (Exception ignored) {
                // 收尾尽力而为
            }
        }
    }

    private static boolean isTestbedReachable() {
        try (Socket ignored = new Socket("127.0.0.1", 8899)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isChromiumInstalled() {
        String configured = System.getenv("PLAYWRIGHT_BROWSERS_PATH");
        if (configured != null && !configured.isBlank() && !"0".equals(configured)
                && hasChromiumDir(Path.of(configured))) {
            return true;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path fallback = os.contains("win")
                ? Path.of(System.getProperty("user.home"), "AppData", "Local", "ms-playwright")
                : Path.of(System.getProperty("user.home"), ".cache", "ms-playwright");
        return hasChromiumDir(fallback);
    }

    private static boolean hasChromiumDir(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        try (Stream<Path> children = Files.list(root)) {
            return children.anyMatch(p -> Files.isDirectory(p)
                    && (p.getFileName().toString().startsWith("chromium-")
                    || p.getFileName().toString().startsWith("chromium_headless_shell-")));
        } catch (IOException e) {
            return false;
        }
    }

    private Page newApiPage() {
        Page page = ctx.newPage();
        page.navigate(TESTBED + "/login", new Page.NavigateOptions().setTimeout(15000));
        return page;
    }

    private static String fetchBody(Page page) {
        Object body = page.evaluate("fetch('" + API + "').then(r => r.text())");
        return String.valueOf(body);
    }

    private void registerMock(int times) {
        RouteDsl.on(ctx).api(API).mock().status(200).contentType("application/json")
                .mockBody(MOCK_BODY).times(times).register();
    }

    @Test
    public void increasedTimesTakeEffectOnSamePattern() {
        RouteEngine.runtimeOf(ctx);
        registerMock(1); // 旧绑定若被复用，只允许 1 次
        registerMock(3); // 新规则放宽到 3 次，必须同步到原生路由

        Page page = newApiPage();
        for (int i = 0; i < 3; i++) {
            assertEquals("第 " + (i + 1) + " 次请求必须仍被 mock 命中", MOCK_BODY, fetchBody(page));
        }
    }

    @Test
    public void decreasedTimesTakeEffectOnSamePattern() {
        RouteEngine.runtimeOf(ctx);
        registerMock(5); // 旧绑定若被复用，仍允许 5 次
        registerMock(1); // 新规则收紧到 1 次，必须同步到原生路由

        Page page = newApiPage();
        assertEquals("第 1 次请求被 mock 命中", MOCK_BODY, fetchBody(page));
        assertFalse("第 2 次请求不得再被 mock 命中（times 已降为 1）",
                fetchBody(page).contains("mocked"));
    }

    @Test
    public void timesZeroRestoresUnlimitedOnSamePattern() {
        RouteEngine.runtimeOf(ctx);
        registerMock(1);
        registerMock(0); // 显式恢复不限次数，必须撤销原生 times

        Page page = newApiPage();
        for (int i = 0; i < 3; i++) {
            assertEquals("times(0) 后第 " + (i + 1) + " 次请求仍应被 mock 命中",
                    MOCK_BODY, fetchBody(page));
        }
    }
}
