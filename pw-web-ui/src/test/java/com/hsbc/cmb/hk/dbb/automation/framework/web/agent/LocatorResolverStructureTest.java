package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

/**
 * 结构定位（CSS / XPath）在真实浏览器里的解析契约。
 *
 * <p>{@code LocatorSpecStructureContractTest} 只证明"串解析对了"；这里证明"落到 Playwright 上真的能命中"：
 * CSS 的显式 nth 生效、XPath 补上引擎前缀后能查到节点、含分号的属性值不被截断。</p>
 *
 * <p><b>浏览器来源</b>：沿用仓库既有约定（见 {@code BrowserMcpE2ETest}）——优先本地 Chrome，其次 Edge，
 * 都没有才回退 Playwright 自带 chromium。同时给 driver 传 {@code PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1}：
 * 否则 {@code Playwright.create()} 会在首次运行尝试下载与 pom 版本对齐的 chromium，离线环境直接抛
 * {@code Failed to create driver}，把"代码问题"伪装成"环境问题"。</p>
 */
public class LocatorResolverStructureTest {

    private Playwright playwright;
    private Browser browser;
    private BrowserContext context;
    private Page page;

    @Before
    public void openPage() {
        try {
            playwright = Playwright.create(new Playwright.CreateOptions()
                    .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
            browser = launch();
            context = browser.newContext();
            page = context.newPage();
            page.setContent("<div class='row' id='r1'>A</div>"
                    + "<div class='row' id='r2'>B</div>"
                    + "<div class='row' id='r3'>C</div>"
                    + "<div data-k='v;1' id='semi'>S</div>"
                    + "<button id='ok'>OK</button>");
        } catch (RuntimeException e) {
            assumeNoException("no usable browser (local Chrome/Edge or bundled chromium)", e);
        }
    }

    @After
    public void close() {
        if (playwright != null) {
            playwright.close();
        }
    }

    @Test
    public void cssMatchesRepeatedElementsAndNthSelectsOne() {
        assertEquals(3, resolve(LocatorSpec.css(".row")).count());
        assertEquals("B", resolve(LocatorSpec.parse("css=.row;nth=1")).textContent().trim());
    }

    @Test
    public void xpathReachesNodesWithoutRole() {
        assertEquals("C", resolve(LocatorSpec.xpath("//div[@id='r3']")).textContent().trim());
        assertEquals(1, resolve(LocatorSpec.parse("xpath=//button[@id='ok']")).count());
    }

    @Test
    public void semicolonInsideAttributeValueIsPreserved() {
        LocatorSpec spec = LocatorSpec.parse("css=[data-k='v;1']");
        assertEquals("[data-k='v;1']", spec.css());
        assertEquals("S", resolve(spec).textContent().trim());
    }

    private Locator resolve(LocatorSpec spec) {
        return LocatorResolver.resolve(page, spec, null);
    }

    /**
     * 通道级计数探针：预检与结构探测都靠它，所以必须证明"数出来的就是页面上那几个"。
     *
     * <p>显式 nth 之后计数应为 1——这是预检放行的依据（{@code hasNth()} 时压根不查，但
     * 万一有人将来改成"先数再判"，这条断言能让错误立刻现形）。</p>
     */
    @Test
    public void channelCountsStructuralMatches() {
        PlaywrightChannel channel = channel();
        assertEquals(3, channel.count(LocatorSpec.css(".row")));
        assertEquals(1, channel.count(LocatorSpec.parse("css=.row;nth=1")));
        assertEquals(1, channel.count(LocatorSpec.xpath("//div[@id='r3']")));
    }

    /** 候选摘要要能分辨"是哪一行"：给到 id 与截断文本，模型才选得出 nth。 */
    @Test
    public void channelSummarisesEachHitForAmbiguityDiagnosis() {
        PlaywrightChannel channel = channel();
        List<String> matches = channel.matches(LocatorSpec.css(".row"), 2);
        assertEquals(2, matches.size());
        assertTrue(matches.get(0), matches.get(0).contains("#r1"));
        assertTrue(matches.get(0), matches.get(0).contains("\"A\""));
        assertTrue(matches.get(1), matches.get(1).contains("#r2"));
    }

    private PlaywrightChannel channel() {
        return new PlaywrightChannel(page, browser, context);
    }

    /** 优先本地 Chrome / Edge（channel + 明确可执行文件），都没有时回退 Playwright 自带 chromium。 */
    private Browser launch() {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = firstExisting(
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe");
        if (chrome != null) {
            return playwright.chromium().launch(options.setChannel("chrome").setExecutablePath(Path.of(chrome)));
        }
        String edge = firstExisting(
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe");
        if (edge != null) {
            return playwright.chromium().launch(options.setChannel("msedge").setExecutablePath(Path.of(edge)));
        }
        return playwright.chromium().launch(options);
    }

    private static String firstExisting(String... paths) {
        for (String path : paths) {
            if (java.nio.file.Files.isRegularFile(Path.of(path))) {
                return path;
            }
        }
        return null;
    }
}