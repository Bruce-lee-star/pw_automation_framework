package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.MatchCandidate;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
                    + "<button id='ok'>OK</button>"
                    + "<div data-testid='item'>T1</div><div data-testid='item'>T2</div>"
                    + "<div id='dup'>D1</div><div id='dup'>D2</div>"
                    + "<span class='label'>Repeated text</span><span class='label'>Repeated text</span>");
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

    /** nth 是定位符契约的一部分：任何策略声明 nth 都必须落到实际 locator，不能只作用于部分梯队。 */
    @Test
    public void nthAppliesToEveryLocatorStrategy() {
        assertEquals("T2", resolve(LocatorSpec.parse("testid=item;nth=1")).textContent().trim());
        assertEquals("D2", resolve(LocatorSpec.parse("id=dup;nth=1")).textContent().trim());
        assertEquals("Repeated text", resolve(LocatorSpec.parse("text=Repeated text;nth=1")).textContent().trim());
        assertEquals(1, resolve(LocatorSpec.parse("testid=item;nth=1")).count());
        assertEquals(1, resolve(LocatorSpec.parse("id=dup;nth=1")).count());
        assertEquals(1, resolve(LocatorSpec.parse("text=Repeated text;nth=1")).count());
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

    /** 候选不只是唯一，还必须解析回同一个 hit；用可见文本做低成本同一性对账。 */
    private void assertAlternativesResolveTo(List<String> alternatives, String expectedText) {
        assertFalse("至少应给出一个兜底候选", alternatives.isEmpty());
        for (String alternative : alternatives) {
            Locator resolved = resolve(LocatorSpec.parse(alternative));
            assertEquals("候选应唯一命中: " + alternative, 1, resolved.count());
            assertEquals("候选应指向当前 hit: " + alternative, expectedText, resolved.textContent().trim());
        }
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

    /** 候选摘要要能分辨"是哪一行"：主定位符带 nth，结构化兜底给 id，模型才选得出目标。 */
    @Test
    public void channelSummarisesEachHitForAmbiguityDiagnosis() {
        PlaywrightChannel channel = channel();
        List<MatchCandidate> matches = channel.matchCandidates(LocatorSpec.css(".row"), 2);
        assertEquals(2, matches.size());
        assertTrue("结构化候选必须声明可执行", matches.get(0).executable());
        assertEquals("css=.row;nth=0", matches.get(0).primaryLocator());
        assertTrue(matches.get(0).alternativeLocators().stream().anyMatch(s -> s.contains("id=\"r1\"")));
        assertAlternativesResolveTo(matches.get(0).alternativeLocators(), "A");
        assertEquals("css=.row;nth=1", matches.get(1).primaryLocator());
        assertTrue(matches.get(1).alternativeLocators().stream().anyMatch(s -> s.contains("id=\"r2\"")));
        assertAlternativesResolveTo(matches.get(1).alternativeLocators(), "B");
        assertEquals(List.of("css=.row;nth=0", "css=.row;nth=1"),
                channel.matches(LocatorSpec.css(".row"), 2));
    }

    /** 自身值随机时，借父级/子级语义锚点与 :has/:not 生成可执行兜底，而不是钉在随机值上。 */
    @Test
    public void candidatesUseAncestorsAndHasNotWhenSelfValuesAreGenerated() {
        page.setContent("<div id='panel-1729930000123' data-i18n='panel.login'>"
                + "<span data-i18n='panel.login.title'>Login</span>"
                + "<button class='css-1a2b3c' data-testid='btn-_R_kmub7m_'>Continue</button>"
                + "<button disabled class='css-9f3c1d2'>Continue</button></div>"
                + "<div id='panel-1729930000456' data-i18n='panel.payment'>"
                + "<span data-i18n='panel.payment.title'>Payment</span>"
                + "<button class='css-4f6e8a1b' data-testid='btn-_R_zzzzzzz_'>Continue</button></div>");

        List<MatchCandidate> matches = channel().matchCandidates(
                LocatorSpec.role("button", "Continue"), 3);
        assertEquals(3, matches.size());
        List<String> alternatives = matches.get(0).alternativeLocators();
        assertFalse("随机 id 不得整串进入候选",
                alternatives.stream().anyMatch(s -> s.contains("1729930000123")));
        assertFalse("Radix 随机段不得整串进入候选",
                alternatives.stream().anyMatch(s -> s.contains("_R_kmub7m_")));
        assertTrue("应利用父级/子级 data-i18n 锚点",
                alternatives.stream().anyMatch(s -> s.contains("data-i18n")));
        assertTrue("应给出 :has 或 :not 结构兜底",
                alternatives.stream().anyMatch(s -> s.contains(":has(") || s.contains(":not(")));
        assertTrue("应给出 XPath 锚定兜底: " + alternatives,
                alternatives.stream().anyMatch(s -> s.startsWith("xpath=")));
    }

    /** 直接子锚点用 {@code :has(> …)}，后代锚点不得冒充直接子节点。 */
    @Test
    public void anchorsDistinguishDirectChildFromDescendant() {
        page.setContent("<div id='panel'><section><span data-i18n='deep.title'>Title</span></section>"
                + "<button id='target'>Go</button></div>");
        List<String> alternatives = channel()
                .matchCandidates(LocatorSpec.role("button", "Go"), 1)
                .get(0).alternativeLocators();
        assertTrue("后代锚点应保持普通 :has()", alternatives.stream().anyMatch(s ->
                s.contains(":has(span[data-i18n=\"deep.title\"])") && !s.contains(":has(> span")));
        assertAlternativesResolveTo(alternatives, "Go");
    }

    @Test
    public void ordinaryFillRejectsConfirmedPasswordInput() {
        page.setContent("<input id='pwd' type='password'>");
        CommandResult result = channel().execute(Command.fill(LocatorSpec.css("#pwd"), "plain"));
        assertFalse(result.success());
        assertTrue(result.message().contains("SecretProvider"));
        assertEquals("", page.inputValue("#pwd"));
    }

    /** 取不到 tagName（如多命中导致严格模式失败）属于 UNKNOWN，必须和普通输入一样拒绝。 */
    @Test
    public void ordinaryFillRejectsWhenPasswordStatusIsUnknown() {
        CommandResult result = channel().execute(Command.fill(LocatorSpec.css(".row"), "plain"));
        assertFalse(result.success());
        assertTrue(result.message().contains("cannot verify"));
    }

    /** aria-hidden 会让 ARIA 快照为空；type=password 的确认不能依赖 ARIA 角色。 */
    @Test
    public void fillSecretAcceptsConfirmedPasswordEvenWhenAriaHidden() {
        page.setContent("<input id='pwd' type='password' aria-hidden='true'>");
        CommandResult result = channel().fillSecret(
                LocatorSpec.css("#pwd"), () -> "s3cret".toCharArray());
        assertTrue(result.message(), result.success());
        assertEquals("s3cret", page.inputValue("#pwd"));
    }

    /** 候选诊断只暴露框架固定脚本：PlaywrightChannel 自身不内联页面表达式。 */
    @Test
    public void candidateDiagnosisDoesNotInlineScriptsInChannel() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/PlaywrightChannel.java"));
        assertFalse("不得用 evaluate 取 tagName/DOM 摘要", source.contains(".evaluate("));
        assertFalse("不得内联页面脚本", source.contains("el =>"));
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