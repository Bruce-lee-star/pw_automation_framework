package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 生成 Step 类源码（Tab2）：<b>一次 Start→Pause 会话 = 一个 {@code @Step} 方法</b>。
 *
 * <h2>产物形态</h2>
 * <pre>
 * public class LogonSteps {
 *
 *     private final LogonPage logonPage = PageObjectFactory.getPage(LogonPage.class);
 *     private final PopupPage popupPage = PageObjectFactory.getPage(PopupPage.class);
 *
 *     &#64;Step
 *     public void step1() {
 *         logonPage.userName.fill("dbb_1");
 *         logonPage.signIn.click();
 *     }
 *
 *     &#64;Step
 *     public void step2() {
 *         Page newPage1 = logonPage.waitForNewPage(() -> logonPage.openProfile.click());
 *         popupPage.switchToPage(newPage1);
 *         popupPage.ok.click();
 *     }
 * }
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>方法名 {@code step1..N}，与 Assert 的 {@code assert1..N} 一一对应（同一会话）；</li>
 *   <li>页面对象<b>声明为 private final 类字段</b>（{@code private final XxxPage xxxPage = PageObjectFactory.getPage(...)}，
 *       符合 {@code PageObjectFactory} 约定），一次声明供所有 step 复用，不在方法内重复实例化；
 *       同一次录制涉及的多个页面各自一个字段（而不是把不同页面塞进同一个 Page 类）；</li>
 *   <li>字段名/动作表达式由 {@link CodegenFieldPlanner} 统一规划，与 Page 类严格同源；</li>
 *   <li>页面切换处生成 {@code Page newPageN = from.waitForNewPage(() -> from.trigger.click())} 并接住返回值，
 *       随后 {@code to.switchToPage(newPageN)} 把新页显式绑定到目标页对象 —— 不使用任何
 *       "全局当前页"隐式状态，新页引用来自 waitForNewPage 的返回值。</li>
 * </ul>
 *
 * <p>模板：{@code codegen/templates/step-class-sessions.ftl}。
 */
public final class StepClassGenerator {

    private static final String TEMPLATE = "step-class-sessions.ftl";
    /** 同标签页导航后的等待上限（毫秒），对齐框架 waitForPageFullyLoaded(int) 的毫秒单位。 */
    private static final int NAVIGATION_WAIT_MS = 30_000;

    private StepClassGenerator() {
    }

    /**
     * @param header   命名来源（本会话第一个页面）：决定 Step 类名与包名
     * @param sessions 会话序列（一次 Start→Pause 一项）
     */
    public static String generateSessions(CodegenTarget header, List<MultiPageCodegen.SessionUnit> sessions) {
        if (header == null) {
            throw new IllegalArgumentException("codegen target must not be null");
        }
        List<String> imports = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> ambiguousPageNames = ambiguousPageNames(sessions);
        // Page 对象按框架约定声明为类字段（见 PageObjectFactory Javadoc）：所有 step 复用同一实例，
        // 不在每个方法内重复 getPage。多个会话涉及同一页类时只声明一次。
        List<String> fields = new ArrayList<>();
        Set<String> fieldClasses = new LinkedHashSet<>();
        List<Map<String, Object>> methods = new ArrayList<>(sessions.size());

        for (MultiPageCodegen.SessionUnit s : sessions) {
            for (CodegenTarget page : s.pages) {
                String fqn = page.packageName + "." + page.pageClassName;
                boolean ambiguous = ambiguousPageNames.contains(page.pageClassName);
                // 判重与 import 都用 FQN；同名 Page 不能同时 import，否则 Java 单类型导入直接冲突。
                if (seen.add(fqn) && !ambiguous) {
                    imports.add(fqn);
                }
                if (fieldClasses.add(fqn)) {
                    String type = ambiguous ? fqn : page.pageClassName;
                    fields.add("    private final " + type + " " + page.pageVar
                            + " = PageObjectFactory.getPage(" + type + ".class);");
                }
            }
            if (usesPageSwitch(s)) {
                // waitForNewPage 返回新页 Page，供 switchToPage(newPage) 显式绑定目标页对象。
                // P2-02：判重必须用 FQN——seen 集合里存的是 "包.类名"，混入简单名 "Page" 会与
                // 名为 Page 的页面类冲突，导致 com.microsoft.playwright.Page 导入被漏掉。
                if (seen.add("com.microsoft.playwright.Page")) {
                    imports.add("com.microsoft.playwright.Page");
                }
            }
            if (usesDownload(s) && seen.add("com.microsoft.playwright.Download")) {
                imports.add("com.microsoft.playwright.Download");
            }

            List<String> body = new ArrayList<>();
            int newPageSeq = 0;
            // newPageN ← 被 switchToPage 绑定的目标页，供后续 PAGE_CLOSE 精确关闭同一个 raw Page。
            // 必须在 render(PAGE_SWITCH) 之后登记（序号在 render 内已递增）。
            // 主键用 Page 对象身份：同 URL 多标签共用 CodegenTarget，按 target 会互相覆盖。
            Map<Object, String> newPageVars = new LinkedHashMap<>();
            // 同一步内所有下载（独立动作 + 触发包装）共享一个序号，保证 dlN 全局唯一。
            int[] downloadSeq = {0};
            Set<String> usedDownloadNames = new LinkedHashSet<>();
            for (MultiPageCodegen.SessionAction action : s.actions) {
                if (action.kind == MultiPageCodegen.ActionKind.PAGE_SWITCH) {
                    newPageSeq++;
                }
                body.addAll(render(action, newPageSeq, downloadSeq, usedDownloadNames, newPageVars));
                if (action.kind == MultiPageCodegen.ActionKind.PAGE_SWITCH) {
                    String var = "newPage" + newPageSeq;
                    if (action.pageIdentity != null) newPageVars.put(action.pageIdentity, var);
                    CodegenTarget bound = action.toTarget != null ? action.toTarget : action.target;
                    newPageVars.putIfAbsent(bound, var);   // 无身份时的兜底（旧测试/手工构造）
                }
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", "step" + s.index);
            m.put("bodyLines", body);
            methods.add(m);
        }

        // press 产物用 PressKey 枚举重载（避免字符串键名大小写不一致回放报错），按需注入 import。
        boolean usesPressKey = methods.stream()
                .flatMap(m -> ((List<?>) m.get("bodyLines")).stream())
                .anyMatch(line -> line instanceof String && ((String) line).contains("PressKey."));
        if (usesPressKey) {
            imports.add("com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PressKey");
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("generatedMarker", CodegenMarkers.GENERATED_MARKER);
        model.put("stepPackageName", header.stepPackageName);
        model.put("stepClassName", header.stepClassName);
        model.put("imports", imports);
        model.put("fields", fields);
        model.put("methods", methods);
        return CodegenTemplates.render(TEMPLATE, model);
    }

    /** 本会话是否存在跨标签页切换（决定是否引入 {@code com.microsoft.playwright.Page} import）。 */
    private static boolean usesPageSwitch(MultiPageCodegen.SessionUnit s) {
        for (MultiPageCodegen.SessionAction a : s.actions) {
            if (a.kind == MultiPageCodegen.ActionKind.PAGE_SWITCH
                    || a.kind == MultiPageCodegen.ActionKind.PAGE_CLOSE) {
                return true;
            }
        }
        return false;
    }

    /** 本会话是否存在文件下载动作（决定是否引入 Download import）。 */
    private static boolean usesDownload(MultiPageCodegen.SessionUnit s) {
        for (MultiPageCodegen.SessionAction a : s.actions) {
            if (a.kind == MultiPageCodegen.ActionKind.DOWNLOAD) return true;
            for (MultiPageCodegen.SessionAction w : a.wrappers) {
                if (w.kind == MultiPageCodegen.ActionKind.DOWNLOAD) return true;
            }
        }
        return false;
    }

    /** 单条会话动作 → 方法体行（含必要的 TODO / 注释）。 */
    private static List<String> render(MultiPageCodegen.SessionAction a, int newPageSeq, int[] downloadSeq,
                                       Set<String> usedDownloadNames, Map<Object, String> newPageVars) {
        List<String> out = new ArrayList<>(2);
        switch (a.kind) {
            case ELEMENT:
                if (a.todo != null && !a.todo.isEmpty()) {
                    out.add("        // [REVIEW]: " + a.todo);
                }
                if (a.wrappers.isEmpty()) {
                    out.add("        " + pageVar(a.target) + "." + a.fieldName + "." + a.action + ";");
                } else {
                    // R5-03/R5-04：同一触发只生成一份 field.action()，dialog/download 作为外层 once 监听嵌套。
                    // 链式 confirm→alert 也从「两条各自触发」收敛成「嵌套监听 + 一次触发」。
                    String pv = pageVar(a.target);
                    String expr = pv + "." + a.fieldName + "." + a.action;
                    List<MultiPageCodegen.SessionAction> dialogs = new ArrayList<>();
                    List<MultiPageCodegen.SessionAction> downloads = new ArrayList<>();
                    for (MultiPageCodegen.SessionAction w : a.wrappers) {
                        if (w.kind == MultiPageCodegen.ActionKind.DIALOG) dialogs.add(w);
                        else if (w.kind == MultiPageCodegen.ActionKind.DOWNLOAD) downloads.add(w);
                    }
                    for (int i = dialogs.size() - 1; i >= 0; i--) {
                        MultiPageCodegen.SessionAction d = dialogs.get(i);
                        expr = pv + "." + (d.accept ? "acceptAlert" : "dismissAlert") + "(() -> " + expr + ")";
                    }
                    MultiPageCodegen.SessionAction outerDownload = null;
                    for (int i = downloads.size() - 1; i >= 0; i--) {
                        expr = pv + ".waitForDownload(() -> " + expr + ")";
                        if (i == 0) outerDownload = downloads.get(i);
                    }
                    if (outerDownload != null) {
                        String dlVar = "dl" + ++downloadSeq[0];
                        String saveName = downloadName(outerDownload.note, dlVar, usedDownloadNames);
                        out.add("        Download " + dlVar + " = " + expr + ";");
                        out.addAll(downloadSaveLines(dlVar, saveName));
                        out.add("        // [INFO] downloaded: "
                                + (outerDownload.note == null || outerDownload.note.isBlank()
                                   ? "(name unknown)" : outerDownload.note));
                    } else {
                        out.add("        " + expr + ";");
                    }
                }
                break;
            case FRAME_SWITCH:
                out.add("        // [INFO] switch to frame: " + (a.framePath == null ? a.frameSelector : a.framePath));
                out.add("        " + pageVar(a.target) + ".switchToFrame(\""
                        + CodegenFieldPlanner.escapeJava(a.frameSelector) + "\");");
                break;
            case DIALOG:
                // 必须「先武装监听器再触发」：acceptAlert()/dismissAlert() 是一次性 onceDialog，
                // 独立成行时弹窗早已被 Playwright 默认 dismiss，录的「确定」会跑成「取消」。
                String dialogMethod = a.accept ? "acceptAlert" : "dismissAlert";
                if (a.fieldName != null && !a.fieldName.isBlank()
                        && a.action != null && !a.action.isBlank()) {
                    out.add("        " + pageVar(a.target) + "." + dialogMethod + "(() -> "
                            + pageVar(a.target) + "." + a.fieldName + "." + a.action + ");");
                } else {
                    // P1-02：无触发元素时独立 acceptAlert()/dismissAlert() 只会武装一个 onceDialog，
                    // 弹窗早已被 Playwright 默认 dismiss，甚至误接受下一次无关弹窗。
                    // 改为可编译的 BLOCKER：显式抛错，逼用户补录触发动作，而不是静默跑偏。
                    out.add("        // [BLOCKER] dialog not bound to a recorded trigger - "
                            + "arm " + dialogMethod + " BEFORE the real trigger");
                    out.add("        throw new IllegalStateException(\"[BLOCKER] dialog trigger was not captured; "
                            + "arm " + dialogMethod + " before the real trigger\");");
                }
                break;
            case DOWNLOAD:
                // C02：waitForDownload 必须先武装再触发；绑定触发动作时把 once 监听包在外面。
                if (a.fieldName != null && !a.fieldName.isBlank()
                        && a.action != null && !a.action.isBlank()) {
                    // R5-02：变量名带序号，同一步两次下载不再重复声明；saveAs 真正把文件落盘。
                    String dlVar = "dl" + ++downloadSeq[0];
                    String saveName = downloadName(a.note, dlVar, usedDownloadNames);
                    out.add("        Download " + dlVar + " = " + pageVar(a.target) + ".waitForDownload(() -> "
                            + pageVar(a.target) + "." + a.fieldName + "." + a.action + ");");
                    out.addAll(downloadSaveLines(dlVar, saveName));
                    out.add("        // [INFO] downloaded: " + (a.note == null || a.note.isBlank() ? "(name unknown)" : a.note));
                } else {
                    // P1-02：Playwright 1.62 / BasePage 均无无参 waitForDownload()，裸调用直接编译失败。
                    // 输出可编译的 BLOCKER，要求补录触发动作后重新生成。
                    out.add("        // [BLOCKER] download not bound to a recorded trigger - "
                            + "arm waitForDownload BEFORE the real trigger");
                    out.add("        throw new IllegalStateException(\"[BLOCKER] download trigger was not captured; "
                            + "wrap the real trigger with waitForDownload(Runnable)\");");
                }
                break;
            case RELOAD:
                // C05：刷新 / beforeunload。
                out.add("        " + pageVar(a.target) + ".refresh();");
                break;
            case DRAG:
                // C03：把源元素拖到目标元素（PageElement.dragTo）。降级路径（端点未进入字段表）时
                // action 为 null、note 带选择器摘要——只输出 TODO 注释，不生成非法源码。
                if (a.fieldName == null || a.action == null) {
                    out.add("        // [REVIEW]: " + (a.note == null ? "unresolved drag" : a.note));
                } else {
                    out.add("        " + pageVar(a.target) + "." + a.fieldName + ".dragTo("
                            + pageVar(a.toTarget) + "." + a.action + ");");
                }
                break;
            case PAGE_SWITCH:
                // waitForNewPage 返回新页 Page；必须接住返回值并显式 switchToPage(newPage) 绑定到
                // 目标页对象 —— 它自身的 owner.page 仍停在旧页（@Element 字段会解析到旧页），
                // 且不依赖任何"全局当前页"隐式状态。同方法多次切页时变量按序编号（newPage1..N）。
                out.add("        Page newPage" + newPageSeq + " = " + pageVar(a.target) + ".waitForNewPage(() -> "
                        + pageVar(a.target) + "." + a.fieldName + "." + a.action + ");");
                // P0-3：新标签与旧标签同 URL 时 toTarget == a.target（PageUrl 忽略标签身份），
                // 若据此跳过 switchToPage，newPageN 声明后无人使用、后续动作全打在旧页对象上。
                // 因此【总是生成切页绑定】：不同 URL 绑到新页类 toTarget；同页类新标签绑到来源页自身
                // 的 pageVar（把其 owner 指向新页）；toTarget 缺失时退回来源页，保证 newPageN 必被使用。
                CodegenTarget switchTarget = a.toTarget != null ? a.toTarget : a.target;
                out.add("        " + pageVar(switchTarget) + ".switchToPage(newPage" + newPageSeq + ");"
                        + (a.toTarget != null && a.toTarget.equals(a.target)
                           ? "  // [REVIEW]: same page class in a new tab - this rebinds the single "
                             + "page object to the new tab; keep both tabs only if the framework supports it"
                           : ""));
                break;
            case PAGE_CLOSE:
                // 关页顺序【先把全局注册表切到仍会打开的页，再 close 目标页】：
                // ① newPageN 是 context 最后一个标签时，用框架现有 switchToPage(-2) 直接切回倒数第二个；
                //    index<0 自带的 isClosed 回退可覆盖目标页已关闭的场景，不新增 getPageRaw()；
                // ② 关的是较早打开的标签时，-2 会选到待关页本身，改从 context.pages() 里取与
                //    newPageN 相邻的页，传给现有 switchToPage(Page)，避免 close 后注册表残留已关页；
                // ③ 只剩待关页时跳过 close，避免关掉 context 最后一页；切回全部发生在 close 之前，
                //    不存在「切到已关页」的竞态。
                {
                    String var = a.pageIdentity != null ? newPageVars.get(a.pageIdentity) : null;
                    if (var == null) var = newPageVars.get(a.target);
                    if (var != null) {
                        String suffix = var.startsWith("newPage") ? var.substring("newPage".length()) : "1";
                        String pagesVar = "__closePages" + suffix;
                        String idxVar = "__closeIdx" + suffix;
                        String switchIdxVar = "__closeSwitchIdx" + suffix;
                        String pv = pageVar(a.target);
                        out.add("        java.util.List<com.microsoft.playwright.Page> " + pagesVar + " = "
                                + pv + ".getContext().pages();");
                        out.add("        if (" + pagesVar + ".isEmpty()) {");
                        out.add("            // [INFO] context has no open page; skip close switch");
                        out.add("        } else {");
                        out.add("            int " + idxVar + " = " + pagesVar + ".indexOf(" + var + ");");
                        out.add("            if (" + idxVar + " >= 0 && " + pagesVar + ".size() == 1) {");
                        out.add("                // [REVIEW] skip closing the only remaining page in context");
                        out.add("            } else if (" + pagesVar + ".size() > 1 && "
                                + pagesVar + ".get(" + pagesVar + ".size() - 1) == " + var + ") {");
                        out.add("                " + pv + ".switchToPage(-2);");
                        out.add("            } else {");
                        out.add("                int " + switchIdxVar + " = " + idxVar + " > 0 ? "
                                + idxVar + " - 1 : (" + idxVar + " == 0 ? 1 : 0);");
                        out.add("                " + pv + ".switchToPage(" + pagesVar + ".get("
                                + switchIdxVar + "));");
                        out.add("            }");
                        out.add("        }");
                        out.add("        if (!" + var + ".isClosed() && " + pagesVar + ".size() > 1) "
                                + var + ".close();");
                    } else {
                        out.add("        // [REVIEW]: page close was recorded for "
                                + pageVar(a.target) + " but no newPageN handle exists in this step "
                                + "(page was opened without a recorded waitForNewPage) - add close() manually");
                    }
                }
                break;
            case NAVIGATION:
                // 同标签页内 URL 跳转：不切页，但必须等目标页 load 完成再跑下一步。
                // 否则点击触发的跨域跳转（如 Log on）尚未就绪，紧随其后的 fill/click 会 NOT_VISIBLE。
                out.add("        // " + (a.note == null ? "[INFO] same-tab navigation" : a.note));
                if (a.navigationTarget != null) {
                    out.add("        " + pageVar(a.navigationTarget) + ".waitForPageFullyLoaded("
                            + NAVIGATION_WAIT_MS + ");");
                }
                break;
            default:
                break;
        }
        return out;
    }

    /**
     * N-06：saveAs 前建目录并校验目标仍落在输出目录内。
     * 输出目录由系统属性 {@code codegen.download.dir} 覆盖，默认 {@code target/codegen-downloads}。
     * 全限定名写进产物，避免 Step 模板再追加 import。
     */
    private static List<String> downloadSaveLines(String dlVar, String saveName) {
        String suffix = dlVar.startsWith("dl") ? dlVar.substring(2) : "1";
        String dirVar = "__dlDir" + suffix;
        String targetVar = "__dlTarget" + suffix;
        String name = CodegenFieldPlanner.escapeJava(saveName);
        return List.of(
                "        java.nio.file.Path " + dirVar + " = java.nio.file.Paths.get("
                        + "System.getProperty(\"codegen.download.dir\", \"target/codegen-downloads\"))"
                        + ".toAbsolutePath().normalize();",
                "        java.nio.file.Files.createDirectories(" + dirVar + ");",
                "        java.nio.file.Path " + targetVar + " = " + dirVar + ".resolve(\"" + name
                        + "\").normalize();",
                "        if (!" + targetVar + ".getParent().equals(" + dirVar + ")) {",
                "            throw new IllegalStateException(\"[BLOCKER] download path escapes output dir: \" + "
                        + targetVar + ");",
                "        }",
                "        " + dlVar + ".saveAs(" + targetVar + ".toString());");
    }

    /**
     * N-06：下载文件名只保留 basename + ASCII 白名单，避免 {@code ../}、{@code C:\x} 把 saveAs 写到工作目录外。
     * 同一步内重名追加 {@code -2/-3}，防止后一次下载静默覆盖前一次。
     */
    static String downloadName(String note, String dlVar, Set<String> used) {
        String base = "download-" + dlVar + ".bin";
        if (note != null && !note.isBlank()) {
            String raw = note.trim().replace('\\', '/');
            raw = raw.substring(raw.lastIndexOf('/') + 1);
            raw = raw.replaceAll("[^A-Za-z0-9._-]", "_");
            while (raw.startsWith(".")) raw = raw.substring(1);
            if (!raw.isBlank()) base = raw;
        }
        String candidate = base;
        int n = 2;
        while (!used.add(candidate)) {
            int dot = base.lastIndexOf('.');
            candidate = (dot > 0 ? base.substring(0, dot) + "-" + n + base.substring(dot)
                                 : base + "-" + n);
            n++;
        }
        return candidate;
    }

    /** 不同包但简单类名相同的 Page：必须改用 FQN 引用，且不能同时 import。 */
    private static Set<String> ambiguousPageNames(List<MultiPageCodegen.SessionUnit> sessions) {
        Map<String, String> fqnBySimple = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        if (sessions == null) return ambiguous;
        for (MultiPageCodegen.SessionUnit s : sessions) {
            if (s == null || s.pages == null) continue;
            for (CodegenTarget page : s.pages) {
                if (page == null) continue;
                String fqn = page.packageName + "." + page.pageClassName;
                String prev = fqnBySimple.putIfAbsent(page.pageClassName, fqn);
                if (prev != null && !prev.equals(fqn)) ambiguous.add(page.pageClassName);
            }
        }
        return ambiguous;
    }

    private static String pageVar(CodegenTarget target) {
        return target == null ? "" : target.pageVar;
    }
}
