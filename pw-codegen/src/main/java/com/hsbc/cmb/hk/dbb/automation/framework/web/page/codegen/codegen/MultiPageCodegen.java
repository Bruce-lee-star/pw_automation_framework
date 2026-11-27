package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 装配层：把「按会话拾取到的元素」翻译成三份产物（Page / Step / Assert）。
 *
 * <h2>产物模型：会话 = 一个 step</h2>
 * <p>用户的录制习惯是「点开始拾取 → 操作一串元素 → 点停止」，这个 <b>Start→Pause 区间就是一步</b>。
 * 因此：
 * <ul>
 *   <li><b>Page</b>：按「<b>拾取时的 URL</b>」归集字段——同一标签页内导航（A→B）会产出两个独立
 *       Page 类（{@code APage} / {@code BPage}），旧类不被吞掉；同 URL 跨会话合并、字段名稳定；</li>
 *   <li><b>Step</b>：<b>一个会话 = 一个 {@code @Step} 方法</b>（{@code step1} / {@code step2} …）；</li>
 *   <li><b>Assert</b>：同理，一个会话 = 一个 {@code @Step} 方法（{@code assert1} / {@code assert2} …）。</li>
 * </ul>
 *
 * <h2>同一步跨多页 / 同页导航怎么办</h2>
 * <p>一个会话里可能既操作了 A 页又操作了 B 页（例如点「个人中心」后进入新页再填表单）。
 * 此时该 step 方法<b>在方法体内同时实例化多个页面类</b>（局部变量），元素操作分别落到各自的
 * 页面对象上；跨标签页切换处生成 {@code aPage.waitForNewPage(() -> aPage.trigger.click())}，
 * 与 v2 的 {@code acceptNewPage} 语义一致（新页由框架接管为当前页，页面对象自动跟随）。
 * <b>同一标签页内的 URL 跳转（A→B）不算切页</b>：不生成 {@code waitForNewPage}，只在步骤体插入
 * 一条「已导航」注释，页面对象在方法顶部已实例化、直接复用即可（用户选择：不引入等待语义）。
 *
 * <p>本类只做<b>纯装配</b>（不依赖 Playwright）：Playwright 侧的页面/元素信息由
 * {@code CodegenLauncher} 先折算成 {@link PageUnit} / {@link SessionUnit} 再传进来，便于单测。
 */
public final class MultiPageCodegen {

    private MultiPageCodegen() {
    }

    /** 一页的 Page 类输入：元素字段按页归集（跨会话合并），{@code plan} 与 Step/Assert 同源。 */
    public static final class PageUnit {
        public final CodegenTarget target;
        /** 该页全部元素，按真实操作顺序（字段命名基准）。 */
        public final List<CodegenEntry> entries;
        /** 字段规划（Page 类 / Step 动作 / Assert 断言共用，保证字段名一致）。 */
        public final CodegenFieldPlanner.Plan plan;

        public PageUnit(CodegenTarget target, List<CodegenEntry> entries, CodegenFieldPlanner.Plan plan) {
            this.target = target;
            this.entries = entries == null ? List.of() : new ArrayList<>(entries);
            this.plan = plan;
        }
    }

    /** 会话内某一页的断言输入（只含本会话拾取的元素，保持操作顺序）。 */
    public static final class PageEntries {
        public final CodegenTarget target;
        public final List<CodegenEntry> entries;
        /** 该页的全局字段规划（保证断言里的字段名与 Page 类一致）。 */
        public final CodegenFieldPlanner.Plan plan;
        /**
         * 本会话内按 sigKey 的末次输入值（P0-2）：取值型元素的断言期望值必须取本会话录到的值，
         * 而非 plan 里被全局末值覆盖的 {@code spec.recordedValue}。空 map 表示无会话维度信息（兼容旧调用）。
         */
        public final Map<String, String> sessionFillValues;

        public PageEntries(CodegenTarget target, List<CodegenEntry> entries, CodegenFieldPlanner.Plan plan) {
            this(target, entries, plan, Map.of());
        }

        public PageEntries(CodegenTarget target, List<CodegenEntry> entries, CodegenFieldPlanner.Plan plan,
                           Map<String, String> sessionFillValues) {
            this.target = target;
            this.entries = entries == null ? List.of() : new ArrayList<>(entries);
            this.plan = plan;
            this.sessionFillValues = sessionFillValues == null ? Map.of() : sessionFillValues;
        }
    }

    /** 会话内动作种类。 */
    public enum ActionKind {
        /** 元素操作（{@code page.field.action}）。 */
        ELEMENT,
        /** 切 iframe（{@code page.switchToFrame("…")}）。 */
        FRAME_SWITCH,
        /** 处理浏览器 dialog（{@code page.acceptAlert()/dismissAlert()}）。 */
        DIALOG,
        /** 文件下载（C02）：{@code page.waitForDownload(() -> page.field.action())}。 */
        DOWNLOAD,
        /** 页面刷新（C05）：{@code page.refresh()}。 */
        RELOAD,
        /** 拖拽（C03）：{@code source.dragTo(target)}。 */
        DRAG,
        /** 跨页切换：{@code from.waitForNewPage(() -> from.trigger.action)}。 */
        PAGE_SWITCH,
        /** 手动关闭新标签页：生成 {@code newPageN.close()}，用 waitForNewPage 返回的 raw Page，无全局状态竞态。 */
        PAGE_CLOSE,
        /** 同标签页导航：不切页，但等待目标页 load 完成后再执行下一步（避免新页未就绪就操作）。 */
        NAVIGATION
    }

    /** 会话内的一条动作。 */
    public static final class SessionAction {
        public final ActionKind kind;
        /** 动作所属页面（PAGE_SWITCH 时为<b>来源页</b>）。 */
        public final CodegenTarget target;
        /** ELEMENT / PAGE_SWITCH 的元素字段名；DIALOG 包裹触发时为他触发元素字段名。 */
        public final String fieldName;
        /** ELEMENT / PAGE_SWITCH 的动作表达式；DIALOG 包裹触发时为他触发动作（{@code click()} …）。 */
        public final String action;
        /** 非空时在动作上方生成 {@code // TODO(review): …}。 */
        public final String todo;
        /** FRAME_SWITCH：iframe 定位选择器。 */
        public final String frameSelector;
        /** FRAME_SWITCH：frame 路径（仅用于注释可读性）。 */
        public final String framePath;
        /** DIALOG：true=accept，false=dismiss。 */
        public final boolean accept;
        /** PAGE_SWITCH：目标页。 */
        public final CodegenTarget toTarget;
        /** NAVIGATION：提示注释（同标签页 URL 跳转说明）。 */
        public final String note;
        /** NAVIGATION：目标页（生成 waitForPageFullyLoaded 的调用对象；{@link #review} 时为 null）。 */
        public final CodegenTarget navigationTarget;
        /**
         * 标签页身份（Playwright {@code Page} 对象）。同 URL 多标签共用同一 {@link CodegenTarget}，
         * 用此字段把 PAGE_CLOSE 精确匹配到打开它的 PAGE_SWITCH，避免关错页。
         */
        public final com.microsoft.playwright.Page pageIdentity;
        /**
         * 同一触发动作上捆绑的额外监听（DIALOG / DOWNLOAD），仅 ELEMENT 使用。
         *
         * <p>R5-03/R5-04：一个点击可能先触发 dialog、又伴随 download；链式 confirm→alert 也会
         * 产生多个 dialog。旧实现把触发动作就地替换成其中一种，后到的事件只能再追加一条带同一
         * 触发的独立动作，回放时触发被执行多次。现在把监听挂在原 ELEMENT 上，渲染时只保留一份
         * 触发调用，外层按需嵌套多个 once 监听。
         */
        public final List<SessionAction> wrappers = new ArrayList<>();

        /** 给该元素动作追加一个监听包装（不会重复执行触发动作）。 */
        public void addWrapper(SessionAction wrapper) {
            if (wrapper != null) wrappers.add(wrapper);
        }

        private SessionAction(ActionKind kind, CodegenTarget target, String fieldName, String action,
                              String todo, String frameSelector, String framePath, boolean accept,
                              CodegenTarget toTarget, String note) {
            this(kind, target, fieldName, action, todo, frameSelector, framePath, accept, toTarget, note, null);
        }

        private SessionAction(ActionKind kind, CodegenTarget target, String fieldName, String action,
                              String todo, String frameSelector, String framePath, boolean accept,
                              CodegenTarget toTarget, String note, CodegenTarget navigationTarget) {
            this(kind, target, fieldName, action, todo, frameSelector, framePath, accept, toTarget,
                    note, navigationTarget, null);
        }

        private SessionAction(ActionKind kind, CodegenTarget target, String fieldName, String action,
                              String todo, String frameSelector, String framePath, boolean accept,
                              CodegenTarget toTarget, String note, CodegenTarget navigationTarget,
                              com.microsoft.playwright.Page pageIdentity) {
            this.kind = kind;
            this.target = target;
            this.fieldName = fieldName;
            this.action = action;
            this.todo = todo;
            this.frameSelector = frameSelector;
            this.framePath = framePath;
            this.accept = accept;
            this.toTarget = toTarget;
            this.note = note;
            this.navigationTarget = navigationTarget;
            this.pageIdentity = pageIdentity;
        }

        public static SessionAction element(CodegenTarget target, String fieldName, String action, String todo) {
            return new SessionAction(ActionKind.ELEMENT, target, fieldName, action, todo, null, null, false, null, null);
        }

        public static SessionAction frameSwitch(CodegenTarget target, String selector, String path) {
            return new SessionAction(ActionKind.FRAME_SWITCH, target, null, null, null, selector, path, false, null, null);
        }

        public static SessionAction dialog(CodegenTarget target, boolean accept) {
            return new SessionAction(ActionKind.DIALOG, target, null, null, null, null, null, accept, null, null);
        }

        /**
         * dialog 包裹其触发动作：{@code page.acceptAlert(() -> page.field.action())}。
         *
         * <p>必须先武装 onceDialog 监听再执行点击，否则弹窗在 handler 挂上前就被 Playwright 默认 dismiss，
         * 「确定」分支被跑成「取消」。找不到触发动作时才退化为独立 {@link #dialog} 并打 TODO。
         */
        public static SessionAction dialogWithTrigger(CodegenTarget target, boolean accept,
                                                      String triggerField, String triggerAction) {
            return new SessionAction(ActionKind.DIALOG, target, triggerField, triggerAction,
                    null, null, null, accept, null, null);
        }

        /**
         * 文件下载包裹其触发动作（C02）：{@code page.waitForDownload(() -> page.field.action())}。
         * 与 dialog 同理——监听必须先武装再触发，否则下载事件在 handler 挂上前就溜走。
         */
        public static SessionAction downloadWithTrigger(CodegenTarget target,
                                                        String triggerField, String triggerAction,
                                                        String suggestedFilename) {
            return new SessionAction(ActionKind.DOWNLOAD, target, triggerField, triggerAction,
                    null, null, null, false, null, suggestedFilename);
        }

        /** 找不到触发动作的下载（定时器 / 异步）：Step 侧生成可编译的 BLOCKER，不产出无参 waitForDownload()。 */
        public static SessionAction download(CodegenTarget target, String suggestedFilename) {
            return new SessionAction(ActionKind.DOWNLOAD, target, null, null,
                    null, null, null, false, null, suggestedFilename);
        }

        /** 页面刷新（C05）。 */
        public static SessionAction reload(CodegenTarget target) {
            return new SessionAction(ActionKind.RELOAD, target, null, null,
                    null, null, null, false, null, null);
        }

        /** 拖拽（C03）：sourceField→targetField（可跨页：sourceTarget/targetTarget）。 */
        public static SessionAction drag(CodegenTarget sourceTarget, String sourceField,
                                         CodegenTarget targetTarget, String targetField) {
            return new SessionAction(ActionKind.DRAG, sourceTarget, sourceField, targetField,
                    null, null, null, false, targetTarget, null);
        }

        /** 拖拽降级（C03）：端点未进入字段表，note 带选择器摘要，产物只输出 TODO 注释。 */
        public static SessionAction dragUnresolved(CodegenTarget target, String note) {
            return new SessionAction(ActionKind.DRAG, target, null, null,
                    null, null, null, false, null, note);
        }

        public static SessionAction pageSwitch(CodegenTarget from, String triggerField, String triggerAction,
                                               CodegenTarget toTarget) {
            return pageSwitch(from, triggerField, triggerAction, toTarget, null);
        }

        /** 携带新标签页身份的切页：pageIdentity 用于同 URL 多标签时精确匹配后续关页。 */
        public static SessionAction pageSwitch(CodegenTarget from, String triggerField, String triggerAction,
                                               CodegenTarget toTarget,
                                               com.microsoft.playwright.Page newPageIdentity) {
            return new SessionAction(ActionKind.PAGE_SWITCH, from, triggerField, triggerAction, null, null, null,
                    false, toTarget, null, null, newPageIdentity);
        }

        /** 手动关闭新标签页：target = 被关闭页；pageIdentity 精确指向该标签（同 URL 多标签不混淆）。 */
        public static SessionAction pageClose(CodegenTarget closed) {
            return pageClose(closed, null);
        }

        public static SessionAction pageClose(CodegenTarget closed,
                                              com.microsoft.playwright.Page closedPageIdentity) {
            return new SessionAction(ActionKind.PAGE_CLOSE, closed, null, "close", null,
                    null, null, false, null, null, null, closedPageIdentity);
        }

        /** 同标签页导航：插入「已导航」注释，并等待目标页 load 完成，避免下一步在新页就绪前执行。 */
        public static SessionAction navigation(CodegenTarget from, CodegenTarget to) {
            String note = "[INFO] same-tab navigation: now on " + to.pageClassName
                    + " (was " + from.pageClassName + " on the same tab) - waited for the new page to load";
            return new SessionAction(ActionKind.NAVIGATION, null, null, null, null, null, null,
                    false, null, note, to);
        }

        /** 无归属的页面级事件：留一条 REVIEW 注释，绝不回退到任意 target（P1-05）。 */
        public static SessionAction review(String message) {
            return new SessionAction(ActionKind.NAVIGATION, null, null, null, null, null, null,
                    false, null, "[REVIEW] " + message);
        }
    }

    /**
     * 一次 {@code Start→Pause} 会话：产物里的一个 {@code stepN()} / {@code assertN()} 方法。
     */
    public static final class SessionUnit {
        /** 方法序号（从 1 开始；跳过空会话后连续编号）。 */
        public final int index;
        /** 命名来源（本会话第一个页面），决定 Step/Assert 类名与包名。 */
        public final CodegenTarget owner;
        /** 本会话涉及的页面（按首次出现顺序）——方法体内逐个实例化。 */
        public final List<CodegenTarget> pages;
        /** 本会话的动作序列（元素操作 / frame / dialog / 切页）。 */
        public final List<SessionAction> actions;
        /** 本会话各页的元素（断言用）。 */
        public final List<PageEntries> asserts;

        public SessionUnit(int index, CodegenTarget owner, List<CodegenTarget> pages,
                           List<SessionAction> actions, List<PageEntries> asserts) {
            this.index = index;
            this.owner = owner;
            this.pages = pages == null ? List.of() : new ArrayList<>(pages);
            this.actions = actions == null ? List.of() : new ArrayList<>(actions);
            this.asserts = asserts == null ? List.of() : new ArrayList<>(asserts);
        }
    }

    /** 一个独立的代码块（面板三栏各自的「页内切换器」切换单元）。 */
    public static final class CodeBlock {
        /** 切换器上显示的标签（页面/步骤/断言类名）。 */
        public final String label;
        /** 该块的完整代码文本。 */
        public final String code;

        public CodeBlock(String label, String code) {
            this.label = label;
            this.code = code;
        }
    }

    /** 三份拼接产物 + 供面板三栏渲染的块列表。 */
    public static final class MultiPageResult {
        public final String pageCode;
        public final String stepCode;
        public final String assertCode;
        /** Page 栏：一页一个块（标签 = 页面类名）。 */
        public final List<CodeBlock> pageBlocks;
        /** Step 栏：会话式 Step 类（单块）。 */
        public final List<CodeBlock> stepBlocks;
        /** Assert 栏：会话式 Assert 类（单块）。 */
        public final List<CodeBlock> assertBlocks;

        public MultiPageResult(String pageCode, String stepCode, String assertCode,
                               List<CodeBlock> pageBlocks, List<CodeBlock> stepBlocks, List<CodeBlock> assertBlocks) {
            this.pageCode = pageCode;
            this.stepCode = stepCode;
            this.assertCode = assertCode;
            this.pageBlocks = pageBlocks;
            this.stepBlocks = stepBlocks;
            this.assertBlocks = assertBlocks;
        }
    }

    /**
     * 装配三份产物。
     *
     * @param pages    每页的 Page 类输入（跨会话合并）
     * @param sessions 会话序列（一次 Start→Pause 一项，index 从 1 连续）
     * @param nlsFiles NLS bundle 路径（断言用；null/空表示无 NLS）
     */
    public static MultiPageResult build(List<PageUnit> pages, List<SessionUnit> sessions, String[] nlsFiles) {
        List<PageUnit> pageList = pages == null ? List.of() : pages;
        List<SessionUnit> sessionList = sessions == null ? List.of() : sessions;

        // 1) Page 类：一页一个块（元素字段跨会话合并后仍按页归集）。
        List<CodeBlock> pageBlocks = new ArrayList<>(pageList.size());
        StringBuilder pageCode = new StringBuilder();
        for (PageUnit u : pageList) {
            String code = PageClassGenerator.generate(u.target, u.entries, nlsFiles, u.plan);
            pageBlocks.add(new CodeBlock(u.target.pageClassName, code));
            if (pageCode.length() > 0) pageCode.append("\n\n");
            pageCode.append(code);
        }

        // 2) Step / Assert：整个录制一个类，一个会话一个方法。
        CodegenTarget header = headerOf(pageList, sessionList);
        String stepCode = "";
        String assertCode = "";
        List<CodeBlock> stepBlocks = new ArrayList<>();
        List<CodeBlock> assertBlocks = new ArrayList<>();
        if (header != null && !sessionList.isEmpty()) {
            stepCode = StepClassGenerator.generateSessions(header, sessionList);
            assertCode = AssertClassGenerator.generateSessions(header, sessionList, nlsFiles);
            stepBlocks.add(new CodeBlock(header.stepClassName, stepCode));
            assertBlocks.add(new CodeBlock(header.assertClassName, assertCode));
        }

        return new MultiPageResult(pageCode.toString(), stepCode, assertCode, pageBlocks, stepBlocks, assertBlocks);
    }

    /** 命名来源：优先本会话第一个页面；无会话时退回第一个页面。 */
    private static CodegenTarget headerOf(List<PageUnit> pages, List<SessionUnit> sessions) {
        for (SessionUnit s : sessions) {
            if (s.owner != null) return s.owner;
        }
        return pages.isEmpty() ? null : pages.get(0).target;
    }
}
