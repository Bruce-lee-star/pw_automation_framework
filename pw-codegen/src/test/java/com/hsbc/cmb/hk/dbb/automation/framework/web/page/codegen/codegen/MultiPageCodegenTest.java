package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 会话式生成引擎的纯单元测试（不依赖 Playwright / 浏览器）。
 *
 * <p>锁定的产品契约：
 * <ul>
 *   <li><b>一次 Start→Pause = 一个 step</b>：{@code step1} / {@code step2}，Assert 同构 {@code assert1} / {@code assert2}；</li>
 *   <li>涉及的页面类<b>声明为类字段</b>（一次声明、所有 step 复用），元素字段仍各归各的 Page 类；</li>
 *   <li>切页内联 {@code waitForNewPage(() -> from.trigger.action)}，不再有独立流程类；</li>
 *   <li>frame 切换 / dialog 落在真实发生位置（同一个 step 内）。</li>
 * </ul>
 */
public class MultiPageCodegenTest {

    private static CodegenEntry entry(String sigKey, String role, String name, String css, int index,
                                      List<String> framePath) {
        return new CodegenEntry(sigKey, role, name, "role", 100, null, css, null, index, framePath);
    }

    private static CodegenEntry entry(String sigKey, String role, String name, String css) {
        return entry(sigKey, role, name, css, -1, List.of());
    }

    private static CodegenFieldSpec spec(CodegenFieldPlanner.Plan plan, CodegenEntry e) {
        for (CodegenFieldSpec f : plan.fields) {
            if (f.entry == e) return f;
        }
        return null;
    }

    @Test
    public void oneSessionPerStepAndMultiPageStepInstantiatesBothPageClasses() {
        // ---- 页面 A：登录页 ----
        CodegenEntry aUser = entry("textbox#u", "textbox", "username", "#u");
        CodegenEntry aOpen = entry("button#o", "button", "openPopup", "#o");   // 触发切到 B
        List<CodegenEntry> pageA = List.of(aUser, aOpen);

        // ---- 页面 B：弹窗页 ----
        CodegenEntry bNext = entry("link#n", "link", "next", "#n");
        List<CodegenEntry> pageB = List.of(bNext);

        String[] nls = new String[0];
        CodegenFieldPlanner.Plan planA = CodegenFieldPlanner.plan(pageA, nls, Map.of("textbox#u", "dbb_1"));
        CodegenFieldPlanner.Plan planB = CodegenFieldPlanner.plan(pageB, nls, Map.of());
        CodegenTarget tA = CodegenTarget.ofNamed("com.example.pages", "LogonPage");
        CodegenTarget tB = CodegenTarget.ofNamed("com.example.pages", "PopupPage");

        CodegenFieldSpec user = spec(planA, aUser);
        CodegenFieldSpec open = spec(planA, aOpen);
        CodegenFieldSpec next = spec(planB, bNext);
        assertNotNull(user);
        assertNotNull(open);
        assertNotNull(next);

        // 会话 1（step1）：A 页填用户名 → 点 openPopup 切到 B 页 → B 页点 next（同一步跨两页）
        List<MultiPageCodegen.SessionAction> actions1 = List.of(
                MultiPageCodegen.SessionAction.element(tA, user.fieldName, user.action, ""),
                MultiPageCodegen.SessionAction.pageSwitch(tA, open.fieldName, open.action, tB),
                MultiPageCodegen.SessionAction.element(tB, next.fieldName, next.action, ""));
        MultiPageCodegen.SessionUnit s1 = new MultiPageCodegen.SessionUnit(1, tA, List.of(tA, tB), actions1,
                List.of(new MultiPageCodegen.PageEntries(tA, pageA, planA),
                        new MultiPageCodegen.PageEntries(tB, pageB, planB)));

        // 会话 2（step2）：只操作 A 页
        List<MultiPageCodegen.SessionAction> actions2 = List.of(
                MultiPageCodegen.SessionAction.element(tA, user.fieldName, user.action, ""));
        MultiPageCodegen.SessionUnit s2 = new MultiPageCodegen.SessionUnit(2, tA, List.of(tA), actions2,
                List.of(new MultiPageCodegen.PageEntries(tA, pageA, planA)));

        MultiPageCodegen.MultiPageResult result = MultiPageCodegen.build(
                List.of(new MultiPageCodegen.PageUnit(tA, pageA, planA),
                        new MultiPageCodegen.PageUnit(tB, pageB, planB)),
                List.of(s1, s2), nls);

        // Page：仍按页面归集字段（两个页面类）
        assertTrue("Page 产物应包含两个页面类",
                result.pageCode.contains("class LogonPage") && result.pageCode.contains("class PopupPage"));

        // Step：一个类 + 两个方法（一次 Start→Pause 一步），不再生成流程类
        assertTrue("Step 产物应为单个 LogonSteps 类", result.stepCode.contains("class LogonSteps"));
        assertTrue("第一次 Start->Pause 应是 step1", result.stepCode.contains("public void step1()"));
        assertTrue("第二次 Start->Pause 应是 step2", result.stepCode.contains("public void step2()"));
        assertFalse("切页已内联进 step 方法，不应再有流程类",
                result.stepCode.contains("ScenarioFlowSteps"));

        // 页面对象声明为类字段（框架约定），方法体内不再重复实例化
        assertTrue("类字段应声明 LogonPage",
                result.stepCode.contains("private final LogonPage logonPage = PageObjectFactory.getPage(LogonPage.class);"));
        assertTrue("类字段应声明 PopupPage",
                result.stepCode.contains("private final PopupPage popupPage = PageObjectFactory.getPage(PopupPage.class);"));
        String step1 = methodBody(result.stepCode, "step1");
        assertFalse("step1 方法体内不应再实例化页面类", step1.contains("PageObjectFactory.getPage"));
        // 切页用 waitForNewPage 包住触发器（触发器不重复点击），并接住返回的新页 Page
        assertTrue("step1 应以 waitForNewPage 编排切页并接收返回值",
                step1.contains("Page newPage1 = logonPage.waitForNewPage(() -> logonPage."
                        + open.fieldName + "." + open.action + ");"));
        // 切页后必须把 waitForNewPage 返回的新页显式绑定到目标页对象（不依赖全局当前页）
        assertTrue("切页后应把新页绑定到目标页对象（switchToPage(newPage1)）",
                step1.contains("popupPage.switchToPage(newPage1);"));
        assertTrue("切换后应继续操作新页元素",
                step1.contains("popupPage." + next.fieldName + "." + next.action + ";"));

        String step2 = methodBody(result.stepCode, "step2");
        assertFalse("step2 方法体内不应实例化任何页面类", step2.contains("PageObjectFactory.getPage"));

        // Assert：与 Step 严格同构
        assertTrue("Assert 产物应为单个 LogonAssertions 类",
                result.assertCode.contains("class LogonAssertions"));
        assertTrue("断言方法应为 assert1", result.assertCode.contains("public void assert1()"));
        assertTrue("断言方法应为 assert2", result.assertCode.contains("public void assert2()"));

        // 面板三栏的块：Page 一页一块；Step / Assert 各单块
        assertEquals("Page 栏应按页给出两个块", 2, result.pageBlocks.size());
        assertEquals("LogonSteps", result.stepBlocks.get(0).label);
        assertEquals(1, result.assertBlocks.size());
        assertEquals("LogonAssertions", result.assertBlocks.get(0).label);
    }

    @Test
    public void sameTabNavigationInsertsCommentInsteadOfWaitForNewPage() {
        // 同一标签页内导航：A 页点链接后 URL 跳到 B 页（而非弹新窗）。
        // 此时不应生成 waitForNewPage（那是跨标签页语义），只插入「已导航」注释，两个页类都声明为类字段。
        CodegenEntry aClick = entry("link#go", "link", "goToB", "#go");
        CodegenEntry bSubmit = entry("button#s", "button", "submit", "#s");
        List<CodegenEntry> pageA = List.of(aClick);
        List<CodegenEntry> pageB = List.of(bSubmit);
        String[] nls = new String[0];
        CodegenFieldPlanner.Plan planA = CodegenFieldPlanner.plan(pageA, nls, Map.of());
        CodegenFieldPlanner.Plan planB = CodegenFieldPlanner.plan(pageB, nls, Map.of());
        CodegenTarget tA = CodegenTarget.ofNamed("com.example.pages", "PrivacyAndSecurityPage");
        CodegenTarget tB = CodegenTarget.ofNamed("com.example.pages", "BusinessIntegratedAccountPage");
        CodegenFieldSpec go = spec(planA, aClick);
        CodegenFieldSpec submit = spec(planB, bSubmit);
        assertNotNull(go);
        assertNotNull(submit);

        // 同一步内：在 A 页点击 → 同标签页跳到 B 页 → 在 B 页提交
        List<MultiPageCodegen.SessionAction> actions = List.of(
                MultiPageCodegen.SessionAction.element(tA, go.fieldName, go.action, ""),
                MultiPageCodegen.SessionAction.navigation(tA, tB),
                MultiPageCodegen.SessionAction.element(tB, submit.fieldName, submit.action, ""));
        MultiPageCodegen.SessionUnit s = new MultiPageCodegen.SessionUnit(1, tA, List.of(tA, tB), actions,
                List.of(new MultiPageCodegen.PageEntries(tA, pageA, planA),
                        new MultiPageCodegen.PageEntries(tB, pageB, planB)));

        MultiPageCodegen.MultiPageResult result = MultiPageCodegen.build(
                List.of(new MultiPageCodegen.PageUnit(tA, pageA, planA),
                        new MultiPageCodegen.PageUnit(tB, pageB, planB)),
                List.of(s), nls);

        // 两个页面类都产出（不再被吞掉）
        assertTrue("Page 产物应包含两个页面类",
                result.pageCode.contains("class PrivacyAndSecurityPage")
                        && result.pageCode.contains("class BusinessIntegratedAccountPage"));

        // 两个页类都声明为类字段，方法体内不再实例化
        assertTrue("类字段应声明 PrivacyAndSecurityPage",
                result.stepCode.contains("private final PrivacyAndSecurityPage privacyAndSecurityPage = PageObjectFactory.getPage(PrivacyAndSecurityPage.class);"));
        assertTrue("类字段应声明 BusinessIntegratedAccountPage",
                result.stepCode.contains("private final BusinessIntegratedAccountPage businessIntegratedAccountPage = PageObjectFactory.getPage(BusinessIntegratedAccountPage.class);"));
        String step1 = methodBody(result.stepCode, "step1");
        assertFalse("step1 方法体内不应再实例化页面类", step1.contains("PageObjectFactory.getPage"));
        // 同标签页导航：不生成 waitForNewPage，但生成「已导航」注释 + 目标页 load 等待
        assertFalse("同标签页导航不应生成 waitForNewPage", step1.contains("waitForNewPage"));
        assertTrue("同标签页导航应插入「已导航」注释",
                step1.contains("same-tab navigation: now on BusinessIntegratedAccountPage"));
        assertTrue("同标签页导航应等待目标页 load 完成",
                step1.contains("businessIntegratedAccountPage.waitForPageFullyLoaded(30000);"));
        // 等待必须排在后续新页操作之前
        assertTrue("load 等待须早于新页操作",
                step1.indexOf("waitForPageFullyLoaded") < step1.indexOf(
                        "businessIntegratedAccountPage." + submit.fieldName + "." + submit.action + ";"));
        // 导航后继续操作新页元素
        assertTrue("导航后应继续操作 B 页元素",
                step1.contains("businessIntegratedAccountPage." + submit.fieldName + "." + submit.action + ";"));
    }

    @Test
    public void closingNewTabSwitchesBackBeforeClosingRawPageHandle() {
        // 打开新标签 → 拾取元素 → 手动关闭新标签：先用框架现有 switchToPage（-2 或 context 中相邻页）
        // 把全局当前页切到仍会打开的标签，再用 waitForNewPage 接住的 raw Page 关闭新标签，
        // 避免注册表残留已关页；不新增 getPageRaw()。
        CodegenEntry aClick = entry("link#go", "link", "goToPopup", "#go");
        CodegenEntry bSubmit = entry("button#s", "button", "submit", "#s");
        List<CodegenEntry> pageA = List.of(aClick);
        List<CodegenEntry> pageB = List.of(bSubmit);
        String[] nls = new String[0];
        CodegenFieldPlanner.Plan planA = CodegenFieldPlanner.plan(pageA, nls, Map.of());
        CodegenFieldPlanner.Plan planB = CodegenFieldPlanner.plan(pageB, nls, Map.of());
        CodegenTarget tA = CodegenTarget.ofNamed("com.example.pages", "MainPage");
        CodegenTarget tB = CodegenTarget.ofNamed("com.example.pages", "PopupPage");
        CodegenFieldSpec go = spec(planA, aClick);
        CodegenFieldSpec submit = spec(planB, bSubmit);
        assertNotNull(go);
        assertNotNull(submit);

        List<MultiPageCodegen.SessionAction> actions = List.of(
                MultiPageCodegen.SessionAction.pageSwitch(tA, go.fieldName, go.action, tB),
                MultiPageCodegen.SessionAction.element(tB, submit.fieldName, submit.action, ""),
                MultiPageCodegen.SessionAction.pageClose(tB));
        MultiPageCodegen.SessionUnit s = new MultiPageCodegen.SessionUnit(1, tA, List.of(tA, tB), actions,
                List.of(new MultiPageCodegen.PageEntries(tA, pageA, planA),
                        new MultiPageCodegen.PageEntries(tB, pageB, planB)));

        MultiPageCodegen.MultiPageResult result = MultiPageCodegen.build(
                List.of(new MultiPageCodegen.PageUnit(tA, pageA, planA),
                        new MultiPageCodegen.PageUnit(tB, pageB, planB)),
                List.of(s), nls);

        String step1 = methodBody(result.stepCode, "step1");
        assertTrue("应生成 newPage1.close() 关页",
                step1.contains("if (!newPage1.isClosed() && __closePages1.size() > 1) newPage1.close();"));
        assertTrue("关页 mustFollow 新页操作",
                step1.indexOf("newPage1.close()") > step1.indexOf(
                        "popupPage." + submit.fieldName + "." + submit.action + ";"));
        assertTrue("应从 context.pages() 判断切回目标（不新增 getPageRaw）",
                step1.contains("java.util.List<com.microsoft.playwright.Page> __closePages1 = "
                        + "popupPage.getContext().pages();"));
        assertTrue("最后一个标签时用现有 switchToPage(-2) 切回倒数第二个标签",
                step1.contains("popupPage.switchToPage(-2);"));
        assertTrue("切回须发生在 close 之前",
                step1.indexOf("popupPage.switchToPage(-2);") < step1.indexOf("newPage1.close()"));
        assertFalse("不得新增 getPageRaw 捕获原始页",
                step1.contains("getPageRaw") || step1.contains("originPage"));
    }

    @Test
    public void sameUrlMultiTabCloseTargetsTheExactPageHandle() {
        // 两个同 URL 新标签共用 CodegenTarget；关第一个必须关 newPage1 而非被覆盖的 newPage2。
        CodegenEntry aClick = entry("link#go", "link", "goToPopup", "#go");
        CodegenEntry bSubmit = entry("button#s", "button", "submit", "#s");
        List<CodegenEntry> pageA = List.of(aClick);
        List<CodegenEntry> pageB = List.of(bSubmit);
        String[] nls = new String[0];
        CodegenFieldPlanner.Plan planA = CodegenFieldPlanner.plan(pageA, nls, Map.of());
        CodegenFieldPlanner.Plan planB = CodegenFieldPlanner.plan(pageB, nls, Map.of());
        CodegenTarget tA = CodegenTarget.ofNamed("com.example.pages", "MainPage");
        CodegenTarget tB = CodegenTarget.ofNamed("com.example.pages", "PopupPage");
        CodegenFieldSpec go = spec(planA, aClick);
        CodegenFieldSpec submit = spec(planB, bSubmit);

        com.microsoft.playwright.Page id1 = pageIdentity();
        com.microsoft.playwright.Page id2 = pageIdentity();
        List<MultiPageCodegen.SessionAction> actions = List.of(
                MultiPageCodegen.SessionAction.pageSwitch(tA, go.fieldName, go.action, tB, id1),
                MultiPageCodegen.SessionAction.pageSwitch(tA, go.fieldName, go.action, tB, id2),
                MultiPageCodegen.SessionAction.element(tB, submit.fieldName, submit.action, ""),
                MultiPageCodegen.SessionAction.pageClose(tB, id1));
        MultiPageCodegen.SessionUnit s = new MultiPageCodegen.SessionUnit(1, tA, List.of(tA, tB), actions,
                List.of(new MultiPageCodegen.PageEntries(tA, pageA, planA),
                        new MultiPageCodegen.PageEntries(tB, pageB, planB)));
        MultiPageCodegen.MultiPageResult result = MultiPageCodegen.build(
                List.of(new MultiPageCodegen.PageUnit(tA, pageA, planA),
                        new MultiPageCodegen.PageUnit(tB, pageB, planB)),
                List.of(s), nls);

        String step1 = methodBody(result.stepCode, "step1");
        assertTrue("关第一个标签应关 newPage1",
                step1.contains("if (!newPage1.isClosed() && __closePages1.size() > 1) newPage1.close();"));
        assertFalse("不应关成 newPage2",
                step1.contains("newPage2.close()"));
        assertTrue("switchToPage(-2) 仅用于待关页是最后一个标签的场景",
                step1.contains("__closePages1.get(__closePages1.size() - 1) == newPage1"));
        assertTrue("关较早标签时须切到 context 中相邻的其它页（不能停在待关页）",
                step1.contains("popupPage.switchToPage(__closePages1.get(__closeSwitchIdx1));"));
    }

    @Test
    public void frameSwitchAndDialogAreInlinedInTheSameStep() {
        CodegenEntry inFrame = entry("textbox#f", "textbox", "frameField", "#inner", -1, List.of("iframe#f"));
        List<CodegenEntry> page = List.of(inFrame);
        String[] nls = new String[0];
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(page, nls, Map.of());
        CodegenTarget t = CodegenTarget.ofNamed("com.example.pages", "SoloPage");
        CodegenFieldSpec f = spec(plan, inFrame);
        assertNotNull(f);

        List<MultiPageCodegen.SessionAction> actions = List.of(
                MultiPageCodegen.SessionAction.frameSwitch(t, "iframe#f", "iframe#f"),
                MultiPageCodegen.SessionAction.element(t, f.fieldName, f.action, ""),
                MultiPageCodegen.SessionAction.dialog(t, true));
        MultiPageCodegen.SessionUnit session = new MultiPageCodegen.SessionUnit(1, t, List.of(t), actions,
                List.of(new MultiPageCodegen.PageEntries(t, page, plan)));

        MultiPageCodegen.MultiPageResult result = MultiPageCodegen.build(
                List.of(new MultiPageCodegen.PageUnit(t, page, plan)), List.of(session), nls);

        String step1 = methodBody(result.stepCode, "step1");
        assertTrue("frame 内元素前应生成 switchToFrame", step1.contains("switchToFrame(\"iframe#f\")"));
        assertTrue("无触发 dialog 必须生成可编译 BLOCKER（P1-02）",
                step1.contains("[BLOCKER] dialog not bound to a recorded trigger"));
        assertFalse("无触发 dialog 不得再生成裸 acceptAlert()", step1.contains("acceptAlert();"));
        assertFalse("单页单会话不应出现 waitForNewPage", step1.contains("waitForNewPage"));
    }

    /** 构造一个仅用于身份区分的 Page 代理（本测试不调用任何 Page 方法）。 */
    private static com.microsoft.playwright.Page pageIdentity() {
        return (com.microsoft.playwright.Page) java.lang.reflect.Proxy.newProxyInstance(
                MultiPageCodegenTest.class.getClassLoader(),
                new Class<?>[]{com.microsoft.playwright.Page.class},
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) return "page@" + System.identityHashCode(proxy);
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return null;
                });
    }

    /** 从生成源码里抽出某个方法的完整方法体（含花括号）。 */
    private static String methodBody(String all, String methodName) {
        int sig = all.indexOf("void " + methodName + "()");
        if (sig < 0) return "";
        int brace = all.indexOf('{', sig);
        int depth = 0, end = brace;
        for (int i = brace; i < all.length(); i++) {
            if (all.charAt(i) == '{') depth++;
            else if (all.charAt(i) == '}') {
                depth--;
                if (depth == 0) {
                    end = i + 1;
                    break;
                }
            }
        }
        return all.substring(sig, end);
    }
}
