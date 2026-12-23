package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.AriaRoles;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.SelectorStability;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 字段规划（Page / Step / Assert 三个 Tab 的<b>唯一命名与定位来源</b>）。
 *
 * <p>把"去重 -> List 分组 -> 命名 -> 定位注解 -> 动作/断言表达式"收在一处，三个生成器都消费同一份
 * {@link Plan}，从根本上保证 Tab1(Page)、Tab2(Step)、Tab3(Assert) 引用的是完全相同的字段名。
 *
 * <h3>定位策略</h3>
 * <ol>
 *   <li><b>无 NLS 或反查不到 key ⇒ {@code name=}</b>（产物不依赖 NLS 表即可运行）；</li>
 *   <li><b>role 可定位</b>（role 能映射到确切的 {@code AriaRole} 常量、非 generic/none/presentation，且有可读
 *       name）⇒ {@code @RoleElement(role=…, name=/key=)}；未知角色<b>绝不</b>降级成 {@code AriaRole.GENERIC}
 *       （那种注解能编译但运行期定位不到元素），一律走下一条；</li>
 *   <li><b>role 定位不了</b> ⇒ 回退 {@code @Element("<cssSelector>")}（CSS 与 XPath 统一走 value）；
 *       连 CSS 都缺失的条目直接跳过，不产出无效定位器。</li>
 * </ol>
 */
public final class CodegenFieldPlanner {

    private CodegenFieldPlanner() {}

    /** 一次规划结果：字段清单 + 动作清单 + import 取舍所需的标志 + 类级注解。 */
    public static final class Plan {
        /** 字段声明清单：一组元素只留一条（Page 类用）。 */
        public final List<CodegenFieldSpec> fields;
        /**
         * 动作可查清单：每个拾取条目一条，含被字段声明去重掉的组内第 2..n 项。
         *
         * <p>2026-11-21 P1-01：过去只有 {@link #fields}，组内后续成员的 spec 被去重 continue 掉，
         * Launcher 再按 sigKey 查不到就静默跳过动作——用户点了 3 行只回放 1 行。字段去重与动作去重
         * 必须是两件事：Page 只声明一个 PageElementList，Step/Assert 仍逐条消费。</p>
         */
        public final List<CodegenFieldSpec> actionFields;
        public final boolean hasAriaRole;
        public final boolean hasRole;
        public final boolean hasElement;
        public final boolean hasList;
        /** 类级 {@code @RoleFile(...)}（含结尾换行）；无 NLS 或纯 CSS 页面时为 ""。 */
        public final String classAnnotation;

        Plan(List<CodegenFieldSpec> fields, List<CodegenFieldSpec> actionFields,
             boolean hasAriaRole, boolean hasRole,
             boolean hasElement, boolean hasList, String classAnnotation) {
            this.fields = fields;
            this.actionFields = actionFields == null ? fields : actionFields;
            this.hasAriaRole = hasAriaRole;
            this.hasRole = hasRole;
            this.hasElement = hasElement;
            this.hasList = hasList;
            this.classAnnotation = classAnnotation;
        }
    }

    public static Plan plan(Collection<CodegenEntry> entries, String[] nlsFiles) {
        return plan(entries, nlsFiles, Map.of());
    }

    /**
     * 字段规划（含录制回填值）。
     *
     * @param fillValues 字段键（= {@code sigKey}）→ 录制时输入的最终值；用于 Step 类回填真实 fill 值
     */
    public static Plan plan(Collection<CodegenEntry> entries, String[] nlsFiles, Map<String, String> fillValues) {
        return plan(entries, nlsFiles, fillValues, Set.of());
    }

    /**
     * 字段规划（含录制回填值 + <b>文本语义定位白名单</b>）。
     *
     * @param textSemanticSigs 已通过「NLS 文本定位唯一」校验的 {@code sigKey} 集合。命中且没有可用
     *                         ARIA role 时，生成 key-only {@code @RoleElement(key = "...")}（role 缺省 =
     *                         文本语义策略），而不是被迫退化成 CSS —— 这正是 label 这类"在 AriaRole 枚举里
     *                         没有对应常量、但 NLS 文案恰好唯一"的元素被误降级的原因
     *                         （2026-11-11 用户反馈：能匹配 NLS 却直接生成 CSS）。
     *                         <p><b>必须由调用方用真实引擎校验过</b>：文本/role 定位器与拾取元素
     *                         自身定位器必须各自唯一，且两侧元素身份交集恰好是拾取元素；
     *                         本方法不做计数、不信任未校验的入参。
     */
    public static Plan plan(Collection<CodegenEntry> entries, String[] nlsFiles,
                            Map<String, String> fillValues, Set<String> textSemanticSigs) {
        boolean allowNlsKey = (nlsFiles != null && nlsFiles.length > 0);
        Set<String> textSemantic = textSemanticSigs == null ? Set.of() : textSemanticSigs;

        // 1) 精确去重（同元素重复点选只留首条），保持首现顺序
        Map<String, CodegenEntry> bySig = new LinkedHashMap<>();
        for (CodegenEntry e : entries) {
            if (e != null && !bySig.containsKey(e.sigKey)) bySig.put(e.sigKey, e);
        }

        // 2) List 分组：base-sig + 定位器签名相同、且序号互异（≥2 条）⇒ 一组元素。
        //    仅靠 base-sig 会把「不同容器里同 role+name 的按钮」误判成一组，导致后一个字段被跳过。
        Set<String> listGroups = listGroupKeys(bySig.values());
        // 组内序号（见 listGroupOrdinals）：get(n) 的 n 必须是「该定位器的第 n 个匹配」，
        // 不能直接用 DOM 兄弟序号 —— 两者在「同名元素夹杂其它兄弟」时并不相等。
        Map<String, Integer> listOrdinals = listGroupOrdinals(bySig.values());
        // 组内是否共用同一个定位器串（见 listGroupSharedCss）：只有共用才存在「整组」语义。
        Map<String, Boolean> sharedCssGroups = listGroupSharedCss(bySig.values());

        // 2a) 动态显示态合并：同一套 UI 模式的多个实例（如不同 tooltip 的 Close 按钮）在不同时刻
        //     才显示；不能用各自文案做静态 scope（会生成 N 个字段），应合并成按当前显示态匹配的
        //     一个字段。只对识别出的状态类模式生效，普通 role+NLS 冲突仍走 2b。
        Map<String, String> dynamicCssBySig = new LinkedHashMap<>();
        Map<String, String> dynamicNameBySig = new LinkedHashMap<>();
        collectDynamicStateGroups(bySig.values(), dynamicCssBySig, dynamicNameBySig);
        Map<String, String> dynamicFieldNameBySig = new LinkedHashMap<>();
        Set<String> emittedDynamicGroups = new HashSet<>();
        // dynamicCss → sigKeys，避免动态组命名时对每个 sig 再全表扫描。
        Map<String, List<String>> sigKeysByDynamicCss = new LinkedHashMap<>();
        for (Map.Entry<String, String> en : dynamicCssBySig.entrySet()) {
            sigKeysByDynamicCss.computeIfAbsent(en.getValue(), k -> new ArrayList<>()).add(en.getKey());
        }

        // 2b) role+NLS key 冲突：不同 UI 上下文的元素可能反查到同一个 key（modal/page 都有
        //     data-i18n="continue" → button_continue）。若仍都生成 @RoleElement(key=...)，
        //     运行期 getByRole 会命中多个且两个字段完全同义；这类条目必须回退带作用域的 CSS。
        Map<String, Integer> roleKeyCounts = new LinkedHashMap<>();
        for (CodegenEntry e : bySig.values()) {
            if (e == null || e.nlsKey == null || e.nlsKey.isBlank() || !e.isRoleStrategy()) continue;
            if (AriaRoles.ariaConstant(e.role) == null || !AriaRoles.isLocatable(e.role)) continue;
            String key = roleKeyOf(e);
            roleKeyCounts.merge(key, 1, Integer::sum);
        }
        Set<String> collidingRoleKeys = new HashSet<>();
        for (Map.Entry<String, Integer> en : roleKeyCounts.entrySet()) {
            if (en.getValue() > 1) collidingRoleKeys.add(en.getKey());
        }

        // 2c) 预统计基础字段名：同名交互控件（多个 show/hide 按钮 role+name 相同）不能只靠序号区分，
        //     要用作用域 CSS 里的结构锚点（input#new-password 等）拼出可读名。
        Map<String, Integer> baseNameCounts = new LinkedHashMap<>();
        for (CodegenEntry e : bySig.values()) {
            if (e == null) continue;
            // 成组的多个成员只产出一个 PageElementList 字段，不构成"重名"；
            // 若也计入，会给列表字段误加结构前缀（formASubmitBtn 而非 submitBtn）。
            if (e.autoList || listGroups.contains(listGroupKey(e))) continue;
            String base = baseFieldName(e, hasNamingRoleFallback(e));
            baseNameCounts.merge(base, 1, Integer::sum);
        }

        List<CodegenFieldSpec> fields = new ArrayList<>();
        List<CodegenFieldSpec> actionFields = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
        Set<String> emittedListGroups = new HashSet<>();
        // 同一 List 只有一个 Page 字段；后续成员的动作/断言必须复用组首项的字段名，
        // 否则 actionFields 会产生 edit2/edit3，而 Page 类只声明 edit（产物编译失败）。
        Map<String, String> listFieldNames = new LinkedHashMap<>();
        // 同一最终定位器只声明一个字段：定位字符串完全相同 ⇒ 运行期必然命中同一个元素，
        // 再声明第二个字段既永不独立命中，又会让两个名字互相矛盾（例：同一颗 chevron 按钮
        // 分别叫 changeLanguageBtn / nextBtn）。字段名保留首条，动作逐条保留。
        Map<String, String> fieldNameByLocator = new LinkedHashMap<>();
        Map<String, List<String>> mergedNamesByLocator = new LinkedHashMap<>();
        Map<String, Integer> fieldIndexByLocator = new LinkedHashMap<>();
        boolean hasAriaRole = false;
        boolean hasRole = false;
        boolean hasElement = false;
        boolean hasList = false;

        for (CodegenEntry e : bySig.values()) {
            String groupKey = listGroupKey(e);

            // 角色可定位 = ①拾取阶段判定为角色策略 ②role 能映射到确切的 AriaRole 常量
            // （非 generic/none/presentation）③有可读 name ④元素位于主文档。任一条不满足就回退
            // @Element(css)：绝不把未知角色（如 label）降级成 AriaRole.GENERIC —— 那种产物能编译但
            // 运行期定位不到。跨 frame 同样不成立：getByRole 只查当前 frame，注解也不带 frame 穿透，
            // 产物分支早已强制走 @Element("frame=… :: css")，此处若仍算 role 可定位，语义/计数就会
            // 与实际产物不同源（roleHits=1 掩盖了内层 CSS 未校验的事实）。
            String dynamicCss = dynamicCssBySig.get(e.sigKey);
            boolean dynamicState = dynamicCss != null;
            boolean roleStrategy = e.isRoleStrategy();
            String ariaConst = AriaRoles.ariaConstant(e.role);
            boolean roleLocatable = e.framePath.isEmpty()
                    && !dynamicState && roleStrategy && ariaConst != null && AriaRoles.isLocatable(e.role)
                    && e.name != null && !e.name.isBlank();
            boolean hasNlsKey = allowNlsKey && e.nlsKey != null && !e.nlsKey.isEmpty();
            // 多语言环境（配置了 nls 包）下，反查不到 key 就没有跨语言稳定的标识：
            // 此时禁止用 name（可访问名）定位——它随语言变化，产物换个语言就跑不通。
            if (roleLocatable && allowNlsKey && !hasNlsKey) {
                roleLocatable = false;
            }

            // 文本语义定位：无可用 ARIA role + 命中 NLS key + 主文档 + 调用方已用真实引擎校验唯一。
            boolean textSemanticLocatable = !dynamicState && allowNlsKey && hasNlsKey && !roleLocatable
                    && e.framePath.isEmpty() && e.shadowHosts.isEmpty()
                    && textSemantic.contains(e.sigKey);
            // role 多命中 ≠ 一组：一个 modal footer 的 Continue 与页面底部 Continue 会同时被
            // getByRole(button, "Continue") 命中，但它们位于不同 UI 上下文，get(0)/get(1) 无意义。
            // 只有 ARIA 集合项（autoList）或「同一 base-sig + 同一上下文 + 多个互异 index」才是真组。
            boolean groupedList = e.autoList || listGroups.contains(groupKey);
            boolean roleKeyCollision = !dynamicState && allowNlsKey && hasNlsKey && !groupedList
                    && collidingRoleKeys.contains(roleKeyOf(e));
            boolean roleAmbiguous = roleLocatable && !groupedList && !textSemanticLocatable
                    && (e.roleHits > 1 || roleKeyCollision);
            if (roleAmbiguous) {
                roleLocatable = false;              // 本条按 CSS 输出，避免 @RoleElement 触发 strict violation
                textSemanticLocatable = false;      // role/name 已歧义，文本语义也不能冒充唯一
            }
            // 语义定位（role 或文本）：用于 List 组语义校验/字段命名，二者都优于 CSS 兜底
            boolean semantic = roleLocatable || textSemanticLocatable;
            // 优先使用页面侧预计算的全量唯一作用域 CSS（{@code scopedCssSel} 以 uniqueSel(count==1) 收敛）：
            //   · role 歧义：overlay / portal / dialog / 重复 id 等场景在浏览器实测中都能靠稳定祖先收敛；
            //   · CSS 本身多命中：典型是「11 个 tooltip 共用 a.tooltip-close」这类图标控件族——role 键因
            //     语义不符被丢弃后（见 NlsReverseLookup#locatorKey），若仍用裸 CSS 会被判成
            //     PageElementList 且 get(n) 指到别的实例；作用域版（div.show-tooltip > a.tooltip-close）
            //     才是"当前这一个"。
            boolean autoScoped = !dynamicState && e.framePath.isEmpty() && !semantic && !groupedList
                    && (roleAmbiguous || e.effectiveMatchCount(false) > 1)
                    && e.scopedCssSelector != null && !e.scopedCssSelector.isBlank();
            String fieldCss = dynamicState ? dynamicCss : (autoScoped ? e.scopedCssSelector : e.cssSelector);

            // 【唯一取数入口】按「产物里实际采用的定位引擎」选计数：
            // role → roleHits；其余（CSS / 文本语义）→ matchCount。role 歧义已改走 CSS，故读 matchCount。
            // 两类「产物选择器 ≠ e.cssSelector」的例外必须单独取数，不能直接沿用 matchCount：
            //   · autoScoped：产物是 scopedCssSelector，它由页面侧 {@code scopedCssSel} 以 uniqueSel(count==1)
            //     收敛得到，取证时就已确认唯一 —— 计数固定 1。若沿用未作用域 CSS 的 matchCount，
            //     可能是 0（未作用域前不唯一/不在场）或 >1，与产物无关。
            //   · 跨 frame：页面侧计数查的是主文档，iframe 内元素必然 0 命中，这个数字与产物
            //     （frame=… :: 内层 CSS）的真实命中数无关，按「不可判定」处理，绝不冒充 0 命中或 1 个。
            int finalCount = e.framePath.isEmpty()
                    ? (autoScoped ? 1 : e.effectiveMatchCount(roleLocatable))
                    : -1;
            // 自动成组（见 CodegenEntry#autoList）优先于计数判定；role 多命中但未被证明确属一组时
            // 一律不判 List，回退 CSS 单元素 + REVIEW，由人工补作用域，而不是生成语义错误的列表。
            //
            // 组语义要求「组内共用同一个定位器」：autoList 用页面侧实测的整组 CSS，role/文本语义用
            // 同一个 @RoleElement，其余情况只有成员 CSS 完全相同时才共享命中集合。成组键里的
            // contextKey 会抹平 nth，因此「仅序号不同、CSS 各自指向不同元素」的伪组也会并到一起；
            // 那种组每条产出各自唯一的 CSS，字段只声明首条、只命中 1 个元素——若仍判 List，
            // 第二条动作会生成 get(1) 并在回放时越界。
            boolean listLocatorShared = e.autoList || semantic
                    || Boolean.TRUE.equals(sharedCssGroups.get(groupKey));
            boolean isList = !dynamicState && ((groupedList && listLocatorShared)
                    || (!textSemanticLocatable && !roleAmbiguous && finalCount > 1));
            boolean emitField = true;
            if (dynamicState) {
                // 同一动态作用域只声明一个字段；每次拾取的动作仍全部保留在 actionFields。
                emitField = emittedDynamicGroups.add(dynamicCss);
            } else if (isList) {
                hasList = true;
                // 字段声明一组只出一条（R5-21：autoList 也不能例外，否则同定位器产出多个重复 List 字段）；
                // 动作仍逐条保留在 actionFields，用 list.get(n) 回放（P1-01）。
                emitField = emittedListGroups.add(groupKey);
            }
            // 取单项的组内序号：R5-06 —— 自动/手动成组统一用 CodegenEntry.index（DOM 兄弟序号）。
            // 旧实现按遍历/勾选顺序 merge 发号，用户乱序勾选时 get(n) 与实际 DOM 第 n 项错位。
            int listIndex = listIndexOf(e, isList, listOrdinals, finalCount);

            String annotation;
            String comment = null;
            // 占位定位器（无稳定 CSS）：body / frame 穿透的 body。占位不是「同一个元素」的证据，
            // 因此不能参与「同定位器合并」（见 locatorKeyOf）。这里用结构标志而不是比对注解文本，
            // 否则跨 frame 占位（@Element("frame=a :: body")）会绕过只认 @Element("body") 的旧判据。
            boolean placeholderLocator = false;
            if (!e.framePath.isEmpty()) {
                // 跨 frame（含跨源 iframe）：role 无法跨 frame，统一用 @Element + frame 穿透前缀 + 内层 CSS，
                // 由框架 LocatorFactory.bySelector 解析为 frameLocator 链（保证产物可运行）。
                String inner = (e.cssSelector == null || e.cssSelector.isBlank() || "html".equals(e.cssSelector))
                        ? null : e.cssSelector;
                if (inner == null) {
                    // P1-05：内层无 CSS 时不能整条 continue——那会让字段声明/动作/TODO 一起消失，
                    // 面板上表现为「点了没反应」。改为用 frame 内 body 作可编译占位 + 显式 TODO。
                    hasElement = true;
                    placeholderLocator = true;
                    annotation = "@Element(" + toJavaStringLiteral(framePiercing(e.framePath, "body")) + ")";
                    comment = "    // [REVIEW]: cross-frame element had no inner CSS at pick time - "
                            + "replace the 'body' placeholder with a real selector inside the iframe";
                } else {
                    hasElement = true;
                    annotation = "@Element(" + toJavaStringLiteral(framePiercing(e.framePath, inner)) + ")";
                    // 计数是在主文档上做的，iframe 内部没数过：产物必须显式提示，避免把
                    // 「主文档 0 命中」误读成内层选择器可用/不可用。
                    comment = "    // [REVIEW]: cross-frame element - uniqueness was counted on the main "
                            + "document, not inside the iframe; verify the inner selector at replay";
                }
            } else if (roleLocatable) {
                hasRole = true;
                hasAriaRole = true;
                StringBuilder ann = new StringBuilder("@RoleElement(role = AriaRole.").append(ariaConst);
                if (hasNlsKey) {
                    ann.append(", key = \"").append(escapeJava(e.nlsKey)).append("\"");
                } else {
                    ann.append(", name = \"").append(escapeJava(e.name)).append("\"");
                }
                ann.append(")");
                annotation = ann.toString();
                if (!allowNlsKey && containsCjk(e.name)) {
                    comment = "    // [REVIEW]: CJK element name has no English source "
                            + "(role-based placeholder used) - provide an English NLS key or rename for clarity";
                } else if (!allowNlsKey && containsDynamicDigit(e.name)) {
                    // M2：单语言/无 NLS 环境下 name 会被写死进注解；含数字的文案（"3 items"、
                    // "Balance: 1,234.56"）数字一变定位即失效。不擅自改写 name（会破坏语义匹配），
                    // 但必须显式标注，让人工复核时优先绑 NLS key 或改用 CSS。
                    comment = "    // [REVIEW]: element name contains digits - value may change at runtime; "
                            + "prefer an NLS key or a CSS locator";
                }
            } else if (textSemanticLocatable) {
                // role 缺省 = 框架的文本语义策略：运行期按 key 解析当前语言文案后 getByText 定位。
                // hasAriaRole 保持 false（不需要 AriaRole 常量 import）；hasRole 置 true 以输出 @RoleFile。
                hasRole = true;
                annotation = "@RoleElement(key = \"" + escapeJava(e.nlsKey) + "\")";
            } else {
                if (fieldCss == null || fieldCss.isBlank() || "html".equals(fieldCss)) {
                    // P2-02：过去直接 continue，用户点了背景/遮罩后「拾取成功但没有代码」。
                    // 改为可编译占位 + REVIEW 注释，把问题暴露出来而不是静默丢失。
                    hasElement = true;
                    placeholderLocator = true;
                    annotation = "@Element(\"body\")";
                    comment = "    // [REVIEW] no stable CSS captured for this pick - body is a placeholder; "
                            + "re-pick on the real element";
                } else {
                    hasElement = true;
                    annotation = "@Element(" + toJavaStringLiteral(fieldCss) + ")";
                }
            }

            if (dynamicState && comment == null) {
                comment = "    // Dynamic state scope: matches the currently shown tooltip's close button; "
                        + "multiple tooltip picks share this single field";
                // 动态作用域 CSS 可能来自导航恢复路径（旧 DOM 已销毁，计数只能标 -1），此前被
                // `!dynamicState` 排除在「计数 <= 0 必须 REVIEW」之外，导致从未校验的作用域选择器
                // 静默出现在产物里。命中数不可判定 / 0 命中时同样必须显式提示。
                if (finalCount <= 0) {
                    comment = "    // [REVIEW]: dynamic scope selector was "
                            + (finalCount < 0 ? "NOT counted at pick time (old DOM already navigated away)"
                                              : "matched 0 element(s) at pick time")
                            + " - verify before replay\n" + comment;
                }
            }

            // role 策略但未复核 / 复核不可判定：产物必须显式标注。
            // 这正是评审指出的"绕过 CodegenLauncher 复核链直接导出"路径的最后一道防线——
            // 即使生成侧没跑复核，也不会把"不知道命中几个"静默伪装成"恰好 1 个"。
            boolean roleUnverified = roleLocatable && e.roleHits < 0;
            if (roleUnverified && comment == null) {
                comment = "    // [REVIEW]: role locator was NOT verified by the Playwright engine "
                        + "before generation - run getByRole(role, name) uniqueness check before replay";
            }
            if (roleAmbiguous && autoScoped && comment == null) {
                comment = "    // role located " + e.roleHits + " elements; auto-scoped under a stable ancestor "
                        + "(dialog/portal/section/testid) to keep strict mode safe";
            } else if (roleAmbiguous && comment == null) {
                if (roleKeyCollision) {
                    comment = "    // [REVIEW]: role+NLS key '" + e.nlsKey + "' is shared by multiple elements "
                            + "in different UI contexts - using scoped CSS to avoid duplicate @RoleElement fields";
                } else {
                    comment = "    // [REVIEW]: role=button[name='" + e.name + "'] matched " + e.roleHits
                            + " elements in different UI contexts - using CSS locator for a single element; "
                            + "add an ancestor scope if replay still matches more than one";
                }
            }

            // 一组元素若拿不到 role 定位器（复核未通过 / 跨 frame），只能退化成组内首条的唯一 CSS：
            // 严格模式下不会报错，但这个 PageElementList 实际只命中 1 个元素（组语义丢失）。
            // 产物里显式标出来，避免评审时误以为它是"整组"。
            //  仅对「多次拾取合成的组」提示可能只命中 1 个；finalCount>1 的组本来就命中多个，不适用。
            //  自动成组的定位器本来就是整组 CSS，不存在「退化成组内首条」的问题，也不适用。
            if (isList && !e.autoList && !semantic && finalCount <= 1 && comment == null) {
                comment = "    // [REVIEW]: group could not use a role locator (verification failed or "
                        + "cross-frame); this @Element matches only one element of the group - review the selector";
            }

            String fieldName = isList ? listFieldNames.get(groupKey) : null;
            if (dynamicState) {
                fieldName = dynamicFieldNameBySig.get(e.sigKey);
                if (fieldName == null) {
                    fieldName = toFieldName(dynamicNameBySig.get(e.sigKey), usedNames);
                    for (String sig : sigKeysByDynamicCss.getOrDefault(dynamicCss, List.of())) {
                        dynamicFieldNameBySig.put(sig, fieldName);
                    }
                }
            } else if (fieldName == null) {
                String locatorKey = locatorKeyOf(annotation, isList, dynamicState, placeholderLocator);
                String sharedName = locatorKey == null ? null : fieldNameByLocator.get(locatorKey);
                if (sharedName != null) {
                    // 同一最终定位器的后续条目：复用首条字段名，不再占用新名字，也不再声明字段。
                    fieldName = sharedName;
                    emitField = false;
                    mergedNamesByLocator.computeIfAbsent(locatorKey, k -> new ArrayList<>())
                            .add(baseFieldName(e, hasNamingRoleFallback(e)));
                } else {
                    String base = baseFieldName(e, hasNamingRoleFallback(e));
                    // 同名交互控件（show/hide 按钮族）用作用域里的结构锚点区分，避免 showPasswordButton2/3/4
                    // 这种无信息量的序号名；结构前缀只在确实重名时才加，不改动唯一字段的命名。
                    if (baseNameCounts.getOrDefault(base, 0) > 1) {
                        String prefix = structuralNamePrefix(e.cssSelector);
                        if (!prefix.isEmpty()
                                && !base.toLowerCase(Locale.ROOT).contains(prefix.toLowerCase(Locale.ROOT))) {
                            base = prefix + Character.toUpperCase(base.charAt(0)) + base.substring(1);
                        }
                    }
                    fieldName = toFieldName(base, usedNames);
                    if (isList) listFieldNames.put(groupKey, fieldName);
                    if (locatorKey != null) fieldNameByLocator.put(locatorKey, fieldName);
                }
            }

            String verb = verbFor(e);
            String fillValue = (fillValues != null) ? fillValues.get(e.sigKey) : null;
            comment = dropdownComment(e, verb, fillValue, comment);
            if (comment == null && finalCount <= 0 && !dynamicState) {
                // 0 命中 / 计数不可判定：产物必须在显眼处提示人工核对，而不是静默给出死定位器。
                // 负数 = 从未校验过（导航恢复路径），与「当时确实 0 命中」分开表述，避免误读成 -1 个元素。
                comment = finalCount < 0
                        ? "    // [REVIEW]: locator was NOT verified at pick time (page had moved on) - "
                        + "verify the selector before replay"
                        : "    // [REVIEW]: locator matched " + finalCount
                        + " element(s) at pick time - verify the selector before replay";
            } else if (comment == null && isList && !e.autoList) {
                comment = "    // [REVIEW]: PageElementList - generated action targets get(" + listIndex
                        + ") only; add the remaining items manually";
            } else if (comment == null && isList) {
                // 自动成组：序号来自用户点的那一项，产物注释写清 get(n) 的来历，评审时不必回看录像。
                comment = "    // PageElementList: the recorded action targets get(" + listIndex
                        + ") - the item picked during recording";
            }
            // Playwright 1.65 codegen 路径：AI aria ref 经 normalize() 得到稳定 locator 代码，只作为
            // REVIEW 诊断输出；裸 ref 只对最近一次快照有效，绝不写进字段注解。
            String normalizedLocator = e.getNormalizedLocator();
            if (normalizedLocator != null && !normalizedLocator.isBlank()) {
                String normalizedComment = "    // [AI-REF][REVIEW] normalized Playwright locator: "
                        + normalizedLocator;
                comment = normalizedComment + (comment == null ? "" : "\n" + comment);
            }
            // P1-06：shadow DOM 内的元素，产物注解不带 shadow 链、框架侧 LocatorFactory 也不解析 shadow。
            // 无论落到 role / 文本语义 / CSS 哪种定位，都必须在字段上显式标注，避免静默生成脆弱定位器。
            // 用前置而非覆盖：保留上面更具体的 TODO（如跨 frame 无内层 CSS）。
            if (!e.shadowHosts.isEmpty()
                    && (comment == null || !comment.contains("shadow DOM"))) {
                String shadowTodo = "    // [REVIEW]: element is inside shadow DOM ("
                        + String.join(" :: ", e.shadowHosts)
                        + ") - shadow chain is not encoded in the locator; verify at replay\n";
                comment = shadowTodo + (comment == null ? "" : comment);
            }
            CodegenFieldSpec spec = new CodegenFieldSpec(fieldName,
                    isList ? "PageElementList" : "PageElement",
                    annotation, comment,
                    verb, actionFor(e, isList, listIndex, fillValue), assertionFor(e, isList, listIndex),
                    isList, semantic, e, fillValue, listIndex);
            // 动作清单每个人一条；字段清单只收首项，避免 Page 类重复声明同一个 PageElementList。
            actionFields.add(spec);
            if (emitField) {
                fields.add(spec);
                String keptLocatorKey = locatorKeyOf(annotation, isList, dynamicState, placeholderLocator);
                if (keptLocatorKey != null) fieldIndexByLocator.putIfAbsent(keptLocatorKey, fields.size() - 1);
            }
        }

        // 合并后的字段补一行 REVIEW：写明被并掉的条目名，评审时不必回看录像就知道为什么少了一个字段。
        // 仍保留「同一元素被拾取多次 ⇒ 只声明一个字段」的语义，但把定位器歧义暴露出来。
        for (Map.Entry<String, List<String>> merged : mergedNamesByLocator.entrySet()) {
            Integer index = fieldIndexByLocator.get(merged.getKey());
            if (index == null) continue;
            String mergedComment = "    // [REVIEW]: " + (merged.getValue().size() + 1)
                    + " picks resolved to the same locator; merged into one field (also picked as "
                    + String.join(", ", merged.getValue()) + ") - make the selector distinguish them "
                    + "if they are different elements";
            fields.set(index, withComment(fields.get(index), mergedComment));
        }

        String classAnnotation = (hasRole && allowNlsKey) ? buildClassAnnotation(nlsFiles) : "";
        return new Plan(fields, actionFields, hasAriaRole, hasRole, hasElement, hasList, classAnnotation);
    }

    // ------------------------------------------------------------------
    // 同一最终定位器只声明一个字段
    // ------------------------------------------------------------------

    /**
     * 条目的最终定位器键；<b>同键 ⇒ 运行期命中同一个元素</b>。
     *
     * <p>键直接取产物里那段注解：{@code @Element("css")} 已是「按实际采用的定位引擎」渲染后的结果，
     * 比再比较 {@code strategy} / {@code cssSelector} 更贴近运行期行为——role 回退 CSS、自动加作用域、
     * frame 前缀等分支都已体现在字符串里。
     *
     * <p><b>只合并 {@code @Element}</b>，不合并 {@code @RoleElement}：
     * CSS 定位器在严格模式下命中数 ≤1（{@code >1} 会先被判成 List），所以同一段 CSS 就是同一个元素；
     * 而 {@code @RoleElement} 的 role+name 可能命中多个同名控件（reset-password 页 5 个 show/hide 按钮），
     * 那里恰恰要靠作用域结构锚点区分字段，合并会把不同控件捆成一个。
     *
     * <p>另有三类条目<strong>不参与</strong>合并，返回 {@code null}：
     * <ul>
     *   <li>一组元素（{@code isList}）：其定位器本来就命中多个，字段语义是「集合」；</li>
     *   <li>动态显示态（{@code dynamicState}）：已按互斥作用域合并成一个字段，不能再与普通字段并；</li>
     *   <li>{@code body} 占位（拾取时没有稳定 CSS，含跨 frame 的 {@code frame=… :: body}）：
     *       占位不是真实定位，合并会把无关元素捆在一起。</li>
     * </ul>
     *
     * @param placeholder 该注解是否为占位定位器（由生成分支直接给出，不靠比对文本——
     *                    跨 frame 占位形如 {@code @Element("frame=x :: body")}，正则会漏）
     */
    private static String locatorKeyOf(String annotation, boolean isList, boolean dynamicState,
                                       boolean placeholder) {
        if (isList || dynamicState || placeholder) return null;
        if (annotation == null || annotation.isBlank()) return null;
        if (!annotation.startsWith("@Element(")) return null;
        if (BODY_PLACEHOLDER_ANNOTATION.equals(annotation)) return null;
        return annotation;
    }

    /** 无稳定 CSS 时的可编译占位注解；不是真实定位器，不能作为合并键。 */
    private static final String BODY_PLACEHOLDER_ANNOTATION = "@Element(\"body\")";

    /** 复制字段并追加一行注释（保留已有注释，含多行的 shadow / REVIEW 提示）。 */
    private static CodegenFieldSpec withComment(CodegenFieldSpec spec, String extra) {
        String comment = spec.comment == null || spec.comment.isBlank()
                ? extra : spec.comment + "\n" + extra;
        return new CodegenFieldSpec(spec.fieldName, spec.fieldType, spec.annotation, comment,
                spec.verb, spec.action, spec.assertion, spec.isList, spec.roleLocatable,
                spec.entry, spec.recordedValue, spec.listIndex);
    }

    // ------------------------------------------------------------------
    // 动态显示态合并（tooltip / popover / dropdown / accordion / tab panel 等同一类问题）
    // ------------------------------------------------------------------

    /**
     * 收集可合并的「同语义、互斥显示」元素组：role+NLS 语义相同、目标结构锚点相同，
     * 且组内至少一条在捕获时带 show-/active/expanded 等动态作用域。
     *
     * <p>tooltip 关闭按钮只是这类问题的一个实例：三个 tooltip 的 Close 按钮共享 button_close，
     * CSS 目标都是 tooltip-close，但只有当前展开的 tooltip 带 show-tooltip。按各自文案拆成
     * closeTooltipBtn/2/3 是错的，应合并成按当前显示态匹配的一个字段。
     */
    private static void collectDynamicStateGroups(Collection<CodegenEntry> entries,
                                                  Map<String, String> cssBySig,
                                                  Map<String, String> nameBySig) {
        Map<String, List<CodegenEntry>> groups = new LinkedHashMap<>();
        for (CodegenEntry e : entries) {
            String key = dynamicGroupKey(e);
            if (key == null) continue;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<String, List<CodegenEntry>> group : groups.entrySet()) {
            if (group.getValue().size() < 2) continue;
            String scope = null;
            for (CodegenEntry e : group.getValue()) {
                String dynamicScopeCss = e.getDynamicScopeCss();
                if (dynamicScopeCss != null && !dynamicScopeCss.isBlank()) {
                    scope = dynamicScopeCss;
                    break;
                }
            }
            if (scope == null) continue;
            // 组内成员的邻近提示可能不同；取出现次数最多的语义作为整组名，
            // 避免第一条的偶然文案（区块标题/上一状态残留）代表整组。平票时保留首次出现顺序。
            Map<String, Integer> nameVotes = new LinkedHashMap<>();
            for (CodegenEntry e : group.getValue()) {
                nameVotes.merge(preferredDynamicFieldName(e), 1, Integer::sum);
            }
            String name = null;
            int best = 0;
            for (Map.Entry<String, Integer> vote : nameVotes.entrySet()) {
                if (vote.getValue() > best) {
                    best = vote.getValue();
                    name = vote.getKey();
                }
            }
            for (CodegenEntry e : group.getValue()) {
                cssBySig.put(e.sigKey, scope);
                nameBySig.put(e.sigKey, name);
            }
        }
    }

    /** 同语义 + 同结构锚点才可能是互斥显示态；不同业务按钮即使共享 NLS key 也不能合并。 */
    private static String dynamicGroupKey(CodegenEntry e) {
        if (e == null) return null;
        String semantic = roleKeyOf(e);
        if (semantic == null || semantic.isBlank()) {
            semantic = String.join("|",
                    nullToEmpty(e.role), nullToEmpty(e.nlsKey), nullToEmpty(e.name)).trim();
        }
        String anchor = targetAnchorOf(e);
        if (semantic.isBlank() || anchor == null) return null;
        return semantic.toLowerCase(Locale.ROOT) + "|" + anchor.toLowerCase(Locale.ROOT);
    }

    /** 取 CSS 中最后一个语义 token 作为结构锚点；忽略纯标签名，避免 a/div 把不同控件混为一组。 */
    private static String targetAnchorOf(CodegenEntry e) {
        String css = e == null ? null : e.cssSelector;
        if (css == null || css.isBlank()) return null;
        String best = null;
        int i = 0;
        while (i < css.length()) {
            char c = css.charAt(i);
            if (!Character.isLetter(c)) { i++; continue; }
            int start = i;
            while (i < css.length() && (Character.isLetterOrDigit(css.charAt(i))
                    || css.charAt(i) == '-' || css.charAt(i) == '_')) i++;
            String token = css.substring(start, i).toLowerCase(Locale.ROOT);
            if (token.length() >= 3 && !HTML_TAG_NAMES.contains(token)) best = token;
        }
        return best;
    }

    private static final Set<String> HTML_TAG_NAMES = Set.of(
            "html", "body", "div", "span", "label", "input", "button", "select", "textarea",
            "section", "article", "header", "footer", "nav", "form", "table", "tbody", "thead",
            "tr", "td", "th", "ul", "ol", "li", "a", "p", "img", "h1", "h2", "h3", "h4", "h5", "h6");

    /** 动态组的字段名：从 anchor 里的 tooltip/close 语义 token 派生，后缀仍由控件种类决定。 */
    private static String preferredDynamicFieldName(CodegenEntry e) {
        String anchor = nullToEmpty(targetAnchorOf(e)).toLowerCase(Locale.ROOT);
        if (anchor.contains("tooltip")) {
            String base = anchor.contains("close") ? "tooltipClose" : "tooltip";
            return withKindSuffix(base, e);
        }
        String base = baseFieldName(e, false);
        return base == null || base.isBlank() ? "dynamicStateElement" : base;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    // ------------------------------------------------------------------
    // 方法名派生（Step / Assert 共用同一主干，保证 performXxx / assertXxx 成对）
    // ------------------------------------------------------------------

    /**
     * 由页面类名派生的方法名主干：{@code LogonPage → Logon}，类名不足以去后缀时原样返回。
     *
     * <p>一次 {@code Start→Stop} 会话只产出一个 Step 方法与一个 Assert 方法，二者共用本主干，
     * 于是产物天然成对（{@code performLogon()} / {@code assertLogon()}），业务侧一眼能看出配对的调用。
     */
    static String classNameBase(CodegenTarget target) {
        String cls = target.pageClassName;
        String base = (cls != null && cls.length() > 4 && cls.endsWith("Page"))
                ? cls.substring(0, cls.length() - 4) : cls;
        if (base == null || base.isBlank()) base = "Page";
        return base;
    }

    // ------------------------------------------------------------------
    // Step / Assert 表达式派生（按 role 选最自然的操作）
    // ------------------------------------------------------------------

    /**
     * Step 方法名的动词部分：按 role 派生（click/fill/check）。
     * 与 {@link #actionFor} 同源，避免"方法名叫 fillXxx、里面却是 click()"的错位。
     *
     * <p><b>公开给录制骨架转换复用</b>（{@code RecordedSkeletonConverter}）：同一份录制产物派生
     * 「生成代码的动词」与「骨架动作原语」时必须同一口径，否则 checkbox 会被代码侧生成
     * {@code check()}、却在骨架侧被记成 {@code CLICK}，两条消费链语义漂移。</p>
     */
    public static String verbFor(CodegenEntry e) {
        // 入参校验前置：过去方法尾部还留着一处 `e != null` 冗余判空（SpotBugs
        // RCN_REDUNDANT_NULLCHECK_WOULD_HAVE_BEEN_A_NPE），说明入口契约从未明确。
        // 统一为语义化失败，避免后续分支里出现"半路才判空"的错觉。
        java.util.Objects.requireNonNull(e, "entry must not be null");

        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        switch (role) {
            case "combobox":
            case "listbox":
                // 原生 <select> ⇒ selectByValue；自定义下拉（div role=combobox）⇒ 只能展开后点选项。
                // 两者都绝不能生成 fill()：Playwright 的 fill 只接受 input/textarea/contenteditable，
                // 对 <select> 与自定义下拉直接抛 "Element is not an <input> or <textarea>"（回放必挂）。
                return isNativeSelect(e) ? "select" : "click";
            case "textbox":
            case "searchbox":
            case "spinbutton":
                return "fill";
            case "checkbox":
                // 读拾取时刻的真实勾选态：录「取消勾选」（checked=false）必须生成 uncheck()，
                // 否则产物会把用户的取消动作回放成勾选，终态与录制相反。
                return e.checked ? "check" : "uncheck";
            case "radio":
                // 点击 radio 必然选中（同组旧选项自动取消），不存在「取消选中」的操作语义
                return "check";
            default:
                return "click";
        }
    }

    /** 原生 {@code <select>}：只有它有「选项列表」语义，可用 selectByValue 一次性选中。 */
    static boolean isNativeSelect(CodegenEntry e) {
        return e != null && "select".equals(e.tag);
    }

    /**
     * 一组元素时 Step / Assert 指向的组内序号（0 基）；单元素恒 {@code 0}。
     *
     * <p>自动成组（{@link CodegenEntry#autoList}）与手动成组统一使用 {@link CodegenEntry#index}
     * ——它是 DOM 兄弟序号，和用户勾选顺序无关。R5-06：旧实现给手动组按遍历顺序另发序号，
     * 乱序勾选会让 {@code get(n)} 指向错误的 DOM 项。
     */
    static int listIndexOf(CodegenEntry e, boolean isList) {
        return listIndexOf(e, isList, Map.of(), -1);
    }

    /**
     * 同上，但用<b>组内序号</b>作 get(n)，并保证 n 落在定位器实际匹配范围内。
     *
     * <p>为什么不能一律用 {@link CodegenEntry#index}：它是「该元素在其父节点下的兄弟序号」，
     * 而 {@code PageElementList.get(n)} 取的是「定位器第 n 个匹配」。同名按钮夹在其它兄弟之间时两者
     * 并不相等——例如两个同名按钮是第 6、第 9 个兄弟，{@code getByRole} 只命中 2 个，
     * 旧实现会生成 {@code get(8)}，回放时直接越界抛 {@link IndexOutOfBoundsException}。
     *
     * <p>三档规则：
     * <ol>
     *   <li>自动成组（{@code autoList}）：{@code index} 是页面侧在活 DOM 里实测的「组内下标」，直接可用；</li>
     *   <li>多次拾取合成的组（同名 role 多命中）：按组内 DOM 次序重新编号，n ∈ [0, 组大小)；</li>
     *   <li>未成组的单条多命中条目：{@code index} 无法对应匹配序号，夹到 [0, matchCount-1] 内，
     *       宁可指向最末一项也不生成必然越界的 {@code get(n)}（产物另有 REVIEW 提示人工确认）。</li>
     * </ol>
     *
     * @param groupOrdinals 组内序号表（{@link #listGroupOrdinals}），无组信息时传空表
     * @param matchCount    定位器的真实命中数（{@link CodegenEntry#effectiveMatchCount(boolean)}）；负数/0 = 不可判定
     */
    static int listIndexOf(CodegenEntry e, boolean isList, Map<String, Integer> groupOrdinals, int matchCount) {
        if (!isList || e == null) return 0;
        if (e.autoList) {
            // P2-01：负序号是数据异常（单元素定位为 -1；列表成员恒 >= 0），
            // 绝不能生成 get(-1)（运行期必抛）；归零到 get(0) 是唯一安全的编译期 fallback。
            return Math.max(0, e.index);
        }
        Integer ordinal = groupOrdinals == null ? null : groupOrdinals.get(e.sigKey);
        if (ordinal != null) return ordinal;
        int n = Math.max(0, e.index);
        return (matchCount > 0 && n >= matchCount) ? matchCount - 1 : n;
    }

    /**
     * 每个成组成员在组内的序号（0 基，按 DOM 次序）。
     *
     * <p>{@link #listGroupKeys} 认出的组共用同一「定位引擎 + 选择器 + 上下文」，{@code @RoleElement}
     * 因此命中整组；{@code get(n)} 必须按匹配次序编号。成员只有 {@link CodegenEntry#index}
     * （父级内兄弟序号）可用，同父容器下它正是 DOM 次序；跨容器时按序号排序是对文档次序的最佳近似
     * （且序号互异是成组条件之一，不会平票）。
     */
    static Map<String, Integer> listGroupOrdinals(Collection<CodegenEntry> entries) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (entries == null) return out;
        Set<String> keys = listGroupKeys(entries);
        Map<String, List<CodegenEntry>> groups = new LinkedHashMap<>();
        for (CodegenEntry e : entries) {
            if (e == null || e.autoList) continue;
            String key = listGroupKey(e);
            if (!keys.contains(key)) continue;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }
        for (List<CodegenEntry> group : groups.values()) {
            List<CodegenEntry> sorted = new ArrayList<>(group);
            sorted.sort((a, b) -> {
                int byIndex = Integer.compare(a.index, b.index);
                if (byIndex != 0) return byIndex;
                String ca = a.cssSelector == null ? "" : a.cssSelector;
                String cb = b.cssSelector == null ? "" : b.cssSelector;
                return ca.compareTo(cb);
            });
            for (int i = 0; i < sorted.size(); i++) {
                out.put(sorted.get(i).sigKey, i);
            }
        }
        return out;
    }

    /**
     * 每个成组团体内所有成员是否产出<b>同一个</b>定位器串（{@code true} ⇒ 共享命中集合，可当 List）。
     *
     * <p>{@link #listGroupKey} 里的 {@code contextKey} 会把 nth 序号抹平，所以「同一容器里两个不同
     * 兄弟」也会并成一个组。判断能不能当 {@code PageElementList} 必须看真正产物：成员落到不同的
     * {@code @Element} 串时，字段只声明首条、只命中 1 个元素，{@code get(1)} 必然越界。
     *
     * <p>作用域 CSS 优先于原始 CSS（与生成侧选用的注解一致）：两条各自的 {@code scopedCssSelector}
     * 不同，同样不共享命中集合。
     */
    static Map<String, Boolean> listGroupSharedCss(Collection<CodegenEntry> entries) {
        Map<String, Set<String>> cssByGroup = new LinkedHashMap<>();
        Map<String, Boolean> out = new LinkedHashMap<>();
        if (entries == null) return out;
        Set<String> keys = listGroupKeys(entries);
        for (CodegenEntry e : entries) {
            if (e == null || e.autoList) continue;
            String key = listGroupKey(e);
            if (!keys.contains(key)) continue;
            String css = (e.scopedCssSelector != null && !e.scopedCssSelector.isBlank())
                    ? e.scopedCssSelector : e.cssSelector;
            cssByGroup.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(css == null ? "" : css);
        }
        for (Map.Entry<String, Set<String>> en : cssByGroup.entrySet()) {
            out.put(en.getKey(), en.getValue().size() == 1);
        }
        return out;
    }

    /**
     * 最终会产出 {@code PageElementList} 的组：分组键 → 成员数。
     *
     * <p>与 {@code plan} 里的 {@code isList} <b>同一口径</b>：{@link #listGroupKeys} 认出的组，
     * 且 {@link #listGroupSharedCss} 判定成员共用同一个产物定位器。供复核侧
     * （{@code CodegenLauncher#verifyPendingRoles}）判定「本组要求 role 命中数 == 成员数」
     * 还是「每条各自要求恰好 1 命中」。
     *
     * <p><b>为什么不能只按 base-sig 分组</b>：同 role+name 但产物定位器互异的两条（不同容器的
     * Continue、各自被作用域 CSS 区分）不会合成 List，产物是两个单元素字段（各自 1 命中）。
     * 复核若按 base-sig 把它们当成一组、要求命中数 == 2，就会把<b>本来正确</b>的 role 定位器
     * 整体降级成 CSS——复核口径比生成口径更严，等于自伤。
     */
    public static Map<String, Integer> listGroupMemberCounts(Collection<CodegenEntry> entries) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (entries == null) return out;
        Set<String> groups = listGroupKeys(entries);
        Map<String, Boolean> shared = listGroupSharedCss(entries);
        Map<String, Set<Integer>> idxByGroup = new LinkedHashMap<>();
        for (CodegenEntry e : entries) {
            if (e == null || e.autoList) continue;
            String key = listGroupKey(e);
            if (!groups.contains(key) || !Boolean.TRUE.equals(shared.get(key))) continue;
            idxByGroup.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(e.index);
        }
        for (Map.Entry<String, Set<Integer>> en : idxByGroup.entrySet()) {
            out.put(en.getKey(), en.getValue().size());
        }
        return out;
    }

    /** 取单项前缀：一组元素 {@code get(n).}，单元素空串。 */
    static String listTarget(boolean isList, int listIndex) {
        // P2-01：listIndex 由 listIndexOf 保证非负；这里再兜一层，杜绝任何路径生成 get(-1)。
        return isList ? "get(" + Math.max(0, listIndex) + ")." : "";
    }

    /**
     * Step 动作：按 role 派生（click/fill/check），一组元素取 {@code get(n)} 单项
     * （n 见 {@link #listIndexOf(CodegenEntry, boolean)}）。
     * 输入框优先回填录制时输入的最终值（令产物开箱即用）；未录制到值才退化为 {@code ""} 占位 + TODO。
     *
     * @param fillValue 该字段录制到的最终输入值（key=sigKey），可为 null
     */
    static String actionFor(CodegenEntry e, boolean isList, int listIndex, String fillValue) {
        String target = listTarget(isList, listIndex);
        String verb = verbFor(e);
        if ("fill".equals(verb)) {
            String v = (fillValue != null) ? fillValue : "";
            return target + "fill(\"" + escapeJava(v) + "\")";
        }
        if ("select".equals(verb)) {
            // 录制值来自 <option value>；没有录制值时不能生成 selectByValue("")（必然匹配不到选项），
            // 退化为 click() 并在字段注释里标注需人工补值。
            if (fillValue != null && !fillValue.isEmpty()) {
                return target + "selectByValue(\"" + escapeJava(fillValue) + "\")";
            }
            return target + "click()";
        }
        return target + verb + "()";
    }

    /** Assert 表达式：复选框/单选看勾选态，其余看可见性（{@code PageElement} 均提供）。 */
    static String assertionFor(CodegenEntry e, boolean isList, int listIndex) {
        String target = listTarget(isList, listIndex);
        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        return target + (("checkbox".equals(role) || "radio".equals(role)) ? "isChecked()" : "isVisible()");
    }

    /**
     * 下拉类元素的可读性收尾：两种降级必须在产物里显式标注，否则用户会以为代码可用。
     *
     * <p>① 自定义下拉（div role=combobox）：产物只能 {@code click()} 展开，选值需人工补；
     * ② 原生 {@code <select>} 但没录到选项值：{@code selectByValue} 需要人工填。
     *
     * @param comment 已有的提示（CJK / 组降级）；非空时保持原样，不覆盖
     */
    private static String dropdownComment(CodegenEntry e, String verb, String fillValue, String comment) {
        if (comment != null) return comment;
        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        boolean dropdown = "combobox".equals(role) || "listbox".equals(role);
        if (!dropdown) return null;
        if ("click".equals(verb)) {
            return "    // [REVIEW]: custom dropdown - click() only expands it; "
                    + "add the option click manually (no native <select> for selectByValue)";
        }
        if ("select".equals(verb) && (fillValue == null || fillValue.isEmpty())) {
            return "    // [REVIEW]: no option value was recorded - fill selectByValue(\"...\") manually";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // List 分组（listGroupKey / listGroupMemberCounts 为复核侧唯一入口）
    // ------------------------------------------------------------------

    /**
     * 去掉签名末尾的 {@code #<数字>}（组内序号），得到「定位器级」基础签名。
     *
     * <p>供 {@link #listGroupKey} / {@link #listGroupMemberCounts} 使用。Inspector 的生成前复核经这两者
     * 判定「该条目属于一组」，必须与字段规划<b>同一口径</b>，否则复核会按单元素语义（必须恰好 1 命中）
     * 误杀本应作为 {@code PageElementList} 的 role 定位器。
     */
    public static String baseSigOf(String sigKey) {
        if (sigKey == null) return "";
        int h = sigKey.lastIndexOf('#');
        if (h > 0 && h < sigKey.length() - 1) {
            boolean digits = true;
            for (int i = h + 1; i < sigKey.length(); i++) {
                if (!Character.isDigit(sigKey.charAt(i))) { digits = false; break; }
            }
            if (digits) return sigKey.substring(0, h);
        }
        return sigKey;
    }

    /**
     * 成组的分组键集合（见 {@link #listGroupKey(CodegenEntry)}）：同一分组键下有 ≥2 个互异的有效序号。
     *
     * <p>供 {@link #plan} 精确判定「当前条目属于哪一组」。只按 base-sig 判定会把「不同容器里同
     * role+name 的按钮」误并成一组，后一个字段因此在 {@code emittedListGroups} 处被跳过。
     *
     * <p><b>自动成组（{@link CodegenEntry#autoList}）不参与本判据</b>：它的「一组」来自整组定位器，
     * 与 {@code role|name} 基座无关。若仍按 base-sig 合并，「两个不同下拉里名字都叫 Yes 的选项」
     * 会被并成一个字段、共用第一个下拉的定位器，第二个动作直接消失——序号语义也不同
     * （自动成组的是用户点的那一项，不是组成员号）。
     */
    public static Set<String> listGroupKeys(Collection<CodegenEntry> entries) {
        Map<String, Set<Integer>> idxByGroup = new LinkedHashMap<>();
        for (CodegenEntry e : entries) {
            if (e == null || e.autoList) continue;
            idxByGroup.computeIfAbsent(listGroupKey(e), k -> new LinkedHashSet<>()).add(e.index);
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Map.Entry<String, Set<Integer>> en : idxByGroup.entrySet()) {
            Set<Integer> idxs = en.getValue();
            if (idxs.size() < 2) continue;                 // 同一元素被重复点选 ⇒ 不成组
            boolean usable = true;
            for (Integer i : idxs) {
                if (i == null || i < 0) { usable = false; break; }
            }
            if (usable) keys.add(en.getKey());
        }
        return keys;
    }

    /**
     * List 分组键 = base-sig + 定位器签名（定位引擎 + 选择器）+ UI 上下文。
     *
     * <p>真·同一组的成员共用同一「定位引擎 + 选择器 + 上下文」，仅 {@code index} 互异。不同容器里同
     * role+name（modal footer vs 页面底部 Continue）的 CSS 上下文不同，分组键也不同，不会被误并成 List。
     */
    public static String listGroupKey(CodegenEntry e) {
        String strategy = e.strategy == null ? "" : e.strategy;
        String selector = e.selector == null ? "" : e.selector;
        // 用户显式标记的一组不再按 CSS 上下文拆开——这正是「不同容器也算一组」的人工授权。
        if (e.manualList) return baseSigOf(e.sigKey) + "|@|manual";
        return baseSigOf(e.sigKey) + "|@|" + strategy + '|' + selector + "|ctx|" + contextKey(e.cssSelector);
    }

    /** role + NLS key 的冲突键：两个不同元素共用同一注解时会产生同义重复字段。 */
    private static String roleKeyOf(CodegenEntry e) {
        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        return role + "|" + e.nlsKey;
    }

    /** CSS 上下文签名：动态值归一 + nth 序号抹平，保留 modal/页面等语义父级差异。 */
    private static String contextKey(String css) {
        if (css == null || css.isBlank()) return "";
        String s = SelectorStability.maskGeneratedHash(css);
        s = s.replaceAll("(?i)(:nth(?:-last)?-(?:child|of-type))\\(\\s*\\d+\\s*\\)", "$1(#)");
        s = s.replaceAll("\\[\\s*\\d+\\s*\\]", "[#]");
        return s;
    }

    // ------------------------------------------------------------------
    // 类级 @RoleFile
    // ------------------------------------------------------------------

    static String buildClassAnnotation(String[] nlsFiles) {
        if (nlsFiles.length == 1) {
            return "@RoleFile(\"" + escapeJava(nlsFiles[0]) + "\")\n";
        }
        StringBuilder sb = new StringBuilder("@RoleFile({");
        for (int i = 0; i < nlsFiles.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append('"').append(escapeJava(nlsFiles[i])).append('"');
        }
        sb.append("})\n");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 字段命名（camelCase + 保留字护栏）
    // ------------------------------------------------------------------

    /** 语义名转成标识符后的最大长度；超过即视为容器元素聚合出的整页文案，不可用语义名。 */
    private static final int MAX_NAME_IDENTIFIER = 60;
    private static final Pattern BR_TAG = Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern GENERATED_ID =
            Pattern.compile("(?i)^(el|ele|element|field|ctrl|control|item|row|col)[-_]?\\d+$");
    /** 模板私有 id 前缀形态：_{单字母}_ / _{短词}_ 不承载业务语义，命名时剥离（定位器仍用原值）。 */
    private static final Pattern TEMPLATE_ID_PREFIX = Pattern.compile("^_[A-Za-z]{1,4}_");

    /** label / input / radio / checkbox 等控件：关联文本（AX name）优先于属性。 */
    private static final Set<String> LINKED_CONTROL_ROLES = Set.of(
            "label", "textbox", "searchbox", "spinbutton", "combobox", "listbox",
            "radio", "checkbox", "switch");
    private static final Set<String> LINKED_CONTROL_TAGS = Set.of("input", "textarea", "select", "label");
    /** 这些角色没有字段命名语义，不能作为兜底名（但 label/heading 等有后缀语义，应保留）。 */
    private static final Set<String> GENERIC_NAMING_ROLES = Set.of(
            "generic", "none", "presentation",
            // 集合项角色只说明「它是容器里的第 N 项」，本身没有业务语义：name 不可用时叫
            // option / listitem 等于没命名（同页多个列表还会撞名，退化成 option2、option3）。
            "option", "listitem", "treeitem", "menuitem");

    /**
     * 允许把<b>整句 name</b> 当字段名的角色：它们的可访问名就是元素自身的文案语义。
     *
     * <ul>
     *   <li>标题/正文：{@code "New to online banking?"} 比 {@code h3.sub-title2:has(+ #enrol-now)}
     *       这类结构名可读得多；</li>
     *   <li>集合项（option / listitem / treeitem / menuitem）：选项文案本身就是这一项的语义——
     *       密保问题的选项 {@code "Name a memorable city or country"} 是整句，但它必须进字段名，
     *       否则只能退到 role 词（{@code option}），产物里就看不出这一项是什么。</li>
     * </ul>
     *
     * <p>不含 {@code generic}：generic 容器常聚合指令文案（"Please input the 6-digit code"），
     * 这类整句语义应由邻近提示/nlsKey 承担，提前采纳会覆盖更精准的提示。
     */
    private static final Set<String> SENTENCE_NAME_ROLES = Set.of(
            "heading", "statictext", "paragraph",
            "option", "listitem", "treeitem", "menuitem");

    private static boolean hasNamingRoleFallback(CodegenEntry e) {
        if (e == null || e.role == null) return false;
        String role = e.role.toLowerCase(Locale.ROOT);
        // 只看 role 本身是否可命名；定位策略 / roleHits / NLS 配置都不应改变字段名。
        return !role.isEmpty() && !GENERIC_NAMING_ROLES.contains(role);
    }

    /** 这些 token 出现在 id/name 里时，说明它只是控件种类或 DOM 结构，不是业务语义。 */
    private static final Set<String> GENERIC_CONTROL_ID_TOKENS = Set.of(
            "input", "field", "control", "textbox", "radio", "checkbox", "select",
            "form", "btn", "button", "link", "element", "generic", "other",
            // 通道/设备限定词：单独不是字段语义，和控件词组合时（mobile-input）仍是弱 id。
            "mobile", "security", "device", "channel", "web", "desktop", "app",
            // 布局位置词：#namecheck-right-heading-1 a.sub-title4 这类 id 描述的是页面布局，
            // 不是业务语义；判弱后让语义 NLS key（tab_hsbc_app）胜出，避免
            // namecheckRightHeading1ASubTitle4Link 这类结构名。
            // 注意：container / section / header 等通用词不能加入——它们是合法字段名（见 containerDiv 测试）。
            "heading", "namecheck",
            // 方位词也是布局描述：#namecheck-right-heading-1 的 right 不算业务语义。
            "right", "left", "top", "bottom");
    /** 自带业务语义、足以让整条选择器脱离「泛化 id」判定的可读属性。 */
    private static final Set<String> STRONG_NAMEABLE_ATTRS = Set.of(
            "aria-label", "title", "placeholder", "alt");

    /**
     * 选择字段名的基础来源（已转成 ASCII lowerCamelCase）。
     *
     * <p><b>{@code nlsKey} 是语言无关的稳定业务语义候选</b>：中文只是最常见的使用场景，并非唯一场景。
     * 当可读 name / 邻近提示 / 有语义选择器都拿不到更具体的 ASCII 语义时，取过滤结构词后的 key token；
     * 它同时仍用于 {@code @RoleElement(key=...)} 定位注解。
     *
     * <h3>联动控件（label/input/radio/checkbox/select…）</h3>
     * <ol>
     *   <li>AX name（label[for] / 包裹 label / aria-labelledby 产生的关联文本）；</li>
     *   <li>可读语义属性（aria-label / title / placeholder / alt / testid / id / name）；</li>
     *   <li>非弱选择器标签；</li>
     *   <li>邻近提示 {@code nameHint}；</li>
     *   <li>能被自身文案印证的 {@code nlsKey}；</li>
     *   <li>角色词兜底 / {@code element}。</li>
     * </ol>
     *
     * <h3>非联动控件</h3>
     * <ol>
     *   <li>可读语义属性；</li>
     *   <li>可读 {@code name}（整句除外）；</li>
     *   <li>非弱选择器标签；</li>
     *   <li>邻近提示 {@code nameHint}；</li>
     *   <li>标题/正文类角色的整句 {@code name}（仅在邻近提示不可用时退到它；
     *       提示已提炼过语义，比原始整句短，故不该压过提示）；</li>
     *   <li>能被自身文案印证的 {@code nlsKey}；</li>
     *   <li>角色词兜底 / {@code element}。</li>
     * </ol>
     *
     * <p>最终再由 {@link #withKindSuffix(String, CodegenEntry)} 按控件种类追加
     * {@code Btn / Input / Radio / Checkbox / Switch / Select / Tab / MenuItem / Option / Label /
     * Title / Subtitle}；
     * 元素自身的 AX 名若是纯通用控件名（{@code Close} / {@code Close tooltip}），同一处会把动作词
     * 并入语义名（{@link #withAffordanceAction(String, CodegenEntry)}），避免 {@code forgotUsernameBtn2}
     * 这类靠序号区分的产物。
     *
     * @param allowRoleFallback 是否允许用角色词兜底；由 {@link #hasNamingRoleFallback(CodegenEntry)}
     *                          按 role 本身判定，不依赖定位策略或 NLS 配置。
     */
    static String baseFieldName(CodegenEntry e, boolean allowRoleFallback) {
        if (e == null) return "element";

        // 联动控件：label[for] / 包裹 label / aria-labelledby 给出的 AX name 就是业务语义，
        // 必须压过 mobile-input / form-input / security-input 这类泛化属性。
        // 但 nameHint 可能只是区块标题：没有 AX name 时，先让语义属性 / 选择器出头，
        // 只有它们也拿不到业务语义时才退到邻近文本。
        if (isLinkedControl(e)) {
            String fromAssociatedText = shortLabelBase(e.name);
            if (!fromAssociatedText.isEmpty()) return withKindSuffix(fromAssociatedText, e);
            String fromLinkedAttr = semanticSelectorAttrBase(e.cssSelector);
            if (!fromLinkedAttr.isEmpty() && !isWeakControlId(e.cssSelector)) {
                return withKindSuffix(fromLinkedAttr, e);
            }
            String fromLinkedSelector = toIdentifier(selectorLabel(e.cssSelector));
            if (!fromLinkedSelector.isEmpty()
                    && !GENERIC_BASE_NAMES.contains(fromLinkedSelector.toLowerCase(Locale.ROOT))
                    && !isWeakControlId(e.cssSelector)) {
                return withKindSuffix(fromLinkedSelector, e);
            }
            String fromLinkedHint = usableHintBase(e);
            if (!fromLinkedHint.isEmpty()) return withKindSuffix(fromLinkedHint, e);
            String fromLinkedKey = semanticNlsKeyBase(e);
            if (!fromLinkedKey.isEmpty()) return withKindSuffix(fromLinkedKey, e);
        } else {
            String fromHint = usableHintBase(e);
            // "Tooltip" / "Close tooltip" / "Info icon" 这类通用控件词只描述控件种类，不是业务字段；
            // 抽取阶段已给出所属字段语义时必须让位，否则会生成与邻近字段无关的通用名。
            if (!fromHint.isEmpty() && isGenericAffordanceName(e.name)) {
                return withKindSuffix(fromHint, e);
            }
            String fromAttr = semanticSelectorAttrBase(e.cssSelector);
            if (!fromAttr.isEmpty() && !isWeakControlId(e.cssSelector)) {
                return withKindSuffix(fromAttr, e);
            }
            // 可读名比 #el0 / #container > div 这类选择器更能表达业务语义；
            // 但整句说明（"Please input the 6-digit code"）应让位给提炼过的邻近提示。
            String fromName = toIdentifier(e.name);
            boolean nameUsable = !fromName.isEmpty() && fromName.length() <= MAX_NAME_IDENTIFIER;
            if (nameUsable && !isSentenceLikeName(e.name)) return withKindSuffix(fromName, e);
            // 标题/正文与集合项的整句 name（如 "New to online banking?" / 密保问题选项）就是它自身的
            // 文案语义，比 h3.sub-title2:has(+ #enrol-now) 这类 CSS 结构名可读得多，应在 selector 之前采纳。
            // button/textbox 等交互控件仍跳过整句，继续退到 selector/key/role。
            if (nameUsable && SENTENCE_NAME_ROLES.contains(e.role == null ? "" : e.role.toLowerCase(Locale.ROOT))) {
                return withKindSuffix(fromName, e);
            }
            String fromSelectorEarly = toIdentifier(selectorLabel(e.cssSelector));
            if (!fromSelectorEarly.isEmpty()
                    && !GENERIC_BASE_NAMES.contains(fromSelectorEarly.toLowerCase(Locale.ROOT))
                    && !isWeakControlId(e.cssSelector)) {
                return withKindSuffix(fromSelectorEarly, e);
            }
            if (!fromHint.isEmpty()) return withKindSuffix(fromHint, e);
            String fromKey = semanticNlsKeyBase(e);
            if (!fromKey.isEmpty()) return withKindSuffix(fromKey, e);
        }

        if (allowRoleFallback) {
            String fromRole = toIdentifier(e.role);
            if (!fromRole.isEmpty()) return withKindSuffix(fromRole, e);
        }
        return "element";
    }

    /** 联动控件判定：AX 角色优先，历史载荷缺角色时看标签。 */
    private static boolean isLinkedControl(CodegenEntry e) {
        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        String tag = e.tag == null ? "" : e.tag.toLowerCase(Locale.ROOT);
        return LINKED_CONTROL_ROLES.contains(role) || LINKED_CONTROL_TAGS.contains(tag);
    }

    /** 把 label / AX name 压成最多 6 个语义词；只用于字段名，不参与定位。 */
    private static String shortLabelBase(String text) {
        if (text == null || text.isBlank()) return "";
        String flat = WHITESPACE.matcher(BR_TAG.matcher(text).replaceAll(" "))
                .replaceAll(" ").trim()
                .replaceFirst("^\\d+[.)]\\s*", "");
        int cut = flat.length();
        for (String marker : new String[]{".", ";", ":", "(", " - "}) {
            int idx = flat.indexOf(marker);
            if (idx > 3 && idx < cut) cut = idx;
        }
        String[] words = flat.substring(0, cut).trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        int limit = Math.min(6, words.length);
        for (int i = 0; i < limit; i++) {
            if (out.length() > 0) out.append(' ');
            out.append(words[i]);
        }
        String base = toIdentifier(out.toString());
        if (base.isEmpty() || GENERIC_BASE_NAMES.contains(base.toLowerCase(Locale.ROOT))) return "";
        return base.length() <= MAX_NAME_IDENTIFIER ? base : "";
    }

    /**
     * 泛化控件 id：只有种类词或种类词很少，不能压过邻近文本。
     *
     * <p><b>不能只看 id 判弱</b>：像 {@code [aria-label='Forgot username'][id='form-input']}
     * 同时带强可读属性与泛化 id，若仅因 id 弱就整条判弱，会把 aria-label 的业务语义误杀、退到
     * 邻近区块标题这类更泛的文本。故先扫强可读属性，有一段非泛化语义即视为强选择器。
     */
    private static boolean isWeakControlId(String selector) {
        if (selector == null || selector.isBlank()) return false;
        for (String attr : STRONG_NAMEABLE_ATTRS) {
            String value = cssAttrValue(selector, attr);
            if (value == null || value.isBlank()) continue;
            String base = toIdentifier(value);
            if (!base.isEmpty() && !GENERIC_BASE_NAMES.contains(base.toLowerCase(Locale.ROOT))) return false;
        }
        String s = selector.trim();
        String id = null;
        if (s.startsWith("#")) {
            id = s.substring(1).split("[ >:+.\\[]", 2)[0];
        } else {
            String[] attrs = {"id", "name"};
            for (String attr : attrs) {
                String prefix = "[" + attr + "=\"";
                int start = s.indexOf(prefix);
                if (start < 0) continue;
                int valueStart = start + prefix.length();
                int end = s.indexOf('"', valueStart);
                if (end > valueStart) {
                    id = s.substring(valueStart, end);
                    break;
                }
            }
        }
        if (id == null || id.isBlank()) return false;
        // 框架自增 id（el0 / field-3 / item_12）与框架运行时 id（mat-input-3 / :r1: / mui-42 /
        // css-1a2b3c / ng-tns-c12-4）都没有业务语义：后者含 "input" / "mat" 这类看着像语义的
        // token，按 token 计数会被判「强」，但序号每次渲染都可能变——写进字段名后名字与元素永久
        // 错位，评审还会把它当成业务字段。判据复用定位器侧同一份 SelectorStability，不另造正则族。
        if (!isNameableId(id)) return true;
        String[] tokens = id.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        int semanticTokens = 0;
        for (String token : tokens) {
            if (token.isEmpty() || token.matches("\\d+")) continue;
            // 不是按 id 总长度拍脑袋，而是按 token 判断：
            // 1~2 字符 token（#u、#ab）和结构词都不足以承载业务语义。
            if (token.length() < 3) continue;
            if (GENERIC_CONTROL_ID_TOKENS.contains(token)) continue;
            semanticTokens++;
        }
        return semanticTokens == 0;
    }

    /**
     * 元素种类后缀（用户 2026-11-15 命名规范）：{@code xxxBtn} / {@code xxxInput} / {@code xxxLink} /
     * {@code xxxLabel} / {@code xxxRadio} / {@code xxxCheckbox}，标题按层级 {@code xxxTitle} / {@code xxxSubtitle}。
     *
     * <h3>为什么按「角色优先、标签兜底」判定</h3>
     * <p>同一个 {@code <input>} 可能是按钮（{@code type=submit}）、单选框、复选框或文本框，只看标签无法区分；
     * 而 AX 角色（radio / checkbox / textbox / button …）正是运行期 {@code getByRole} 用的同一套语义，
     * 按它命名能让字段名与产物里的定位方式一一对应。角色缺失（历史构造 / 非标准元素）时才退回标签判定。
     *
     * <h3>映射表</h3>
     * <ul>
     *   <li>{@code button}（含 {@code <button>} / {@code input[type=submit|button]}）⇒ {@code Btn}</li>
     *   <li>{@code link}（{@code <a href>}）⇒ {@code Link}</li>
     *   <li>{@code textbox} / {@code searchbox} / {@code spinbutton} / {@code <textarea>} ⇒ {@code Input}</li>
     *   <li>{@code radio} ⇒ {@code Radio}；{@code checkbox} ⇒ {@code Checkbox}；{@code switch} ⇒ {@code Switch}</li>
     *   <li>{@code combobox} / {@code listbox} / {@code <select>} ⇒ {@code Select}</li>
     *   <li>{@code label} ⇒ {@code Label}</li>
     *   <li>{@code heading} / {@code <h1>}~{@code <h6>} ⇒ {@code Title}（h1/h2）/{@code Subtitle}（h3~h6）</li>
     *   <li>{@code tab} / {@code tablist} / {@code tabpanel} ⇒ {@code Tab} / {@code TabList} / {@code TabPanel}</li>
     *   <li>{@code menuitem} / {@code menuitemcheckbox} / {@code menuitemradio} ⇒ {@code MenuItem} 系</li>
     *   <li>{@code option} / {@code treeitem} / {@code tree} ⇒ {@code Option} / {@code TreeItem} / {@code Tree}</li>
     *   <li>{@code slider} / {@code scrollbar} / {@code progressbar} / {@code meter} / {@code separator} /
     *       {@code search} ⇒ 同名后缀（{@code Slider} / {@code Scrollbar} / {@code ProgressBar} /
     *       {@code Meter} / {@code Separator} / {@code Search}）</li>
     *   <li>{@code dialog} / {@code alertdialog} ⇒ {@code Dialog}</li>
     * </ul>
     *
     * <p>角色<b>已知</b>（能映射到 Playwright {@code AriaRole}）却没有形态词的元素不加后缀：它们的字段名
     * 本身就来自业务文案，硬加 {@code Div}/{@code Span} 只会制造噪声。标签兜底只服务<b>无角色</b>元素
     * （缺失 / generic / none / presentation）——否则 {@code role=tab} 的 {@code <a>} 会被标签兜底标成
     * {@code xxxLink}，字段名与控件形态、与产物里的 {@code getByRole(TAB)} 都对不上。
     */
    static String kindSuffix(CodegenEntry e) {
        if (e == null) return "";
        String role = e.role == null ? "" : e.role.toLowerCase(Locale.ROOT);
        String tag = e.tag == null ? "" : e.tag.toLowerCase(Locale.ROOT);
        switch (role) {
            case "button":
                return "Btn";
            case "link":
                return "Link";
            case "radio":
                return "Radio";
            case "checkbox":
                return "Checkbox";
            case "switch":
                return "Switch";
            case "textbox":
            case "searchbox":
            case "spinbutton":
                return "Input";
            case "combobox":
            case "listbox":
                return "Select";
            case "label":
                return "Label";
            case "heading":
                return headingSuffix(tag);
            case "tab":
                return "Tab";
            case "tablist":
                return "TabList";
            case "tabpanel":
                return "TabPanel";
            case "menuitem":
                return "MenuItem";
            case "menuitemcheckbox":
                return "MenuItemCheckbox";
            case "menuitemradio":
                return "MenuItemRadio";
            case "option":
                return "Option";
            case "treeitem":
                return "TreeItem";
            case "tree":
                return "Tree";
            case "slider":
                return "Slider";
            case "scrollbar":
                return "Scrollbar";
            case "progressbar":
                return "ProgressBar";
            case "meter":
                return "Meter";
            case "separator":
                return "Separator";
            case "search":
                return "Search";
            case "dialog":
            case "alertdialog":
                return "Dialog";
            default:
                break;
        }
        // 角色已知但没有形态词：不能用标签的形态顶替（role=tab 的 <a> 不该叫 xxxLink）。
        if (AriaRoles.isLocatable(role)) return "";
        switch (tag) {
            case "button":
                return "Btn";
            case "a":
                return "Link";
            case "input":
            case "textarea":
                return "Input";
            case "select":
                return "Select";
            case "label":
                return "Label";
            default:
                break;
        }
        return tag.matches("h[1-6]") ? headingSuffix(tag) : "";
    }

    /** 标题后缀：h1/h2 是页面/区块标题（{@code Title}），h3~h6 是子标题（{@code Subtitle}）。 */
    private static String headingSuffix(String tag) {
        switch (tag) {
            case "h3":
            case "h4":
            case "h5":
            case "h6":
                return "Subtitle";
            default:
                return "Title";
        }
    }

    /**
     * 把种类后缀拼到语义名后面；只有当 base <b>已经含同一种类词</b>时才不叠加。
     *
     * <p>过去用「任意已知种类词结尾」判断，会把 role=button + name="Privacy link" 压成
     * {@code privacyLink}（丢失 Btn）。现在按种类族判断：
     * {@code forgotUsernameButton + button → forgotUsernameButton}，
     * 但 {@code privacyLink + button → privacyLinkBtn}。
     */
    private static final Map<String, Set<String>> KIND_EQUIVALENTS = Map.ofEntries(
            Map.entry("Btn", Set.of("btn", "button")),
            Map.entry("Link", Set.of("link")),
            Map.entry("Input", Set.of("input", "textbox")),
            Map.entry("Select", Set.of("select", "combobox", "listbox")),
            Map.entry("Radio", Set.of("radio")),
            Map.entry("Checkbox", Set.of("checkbox")),
            Map.entry("Switch", Set.of("switch")),
            Map.entry("Label", Set.of("label")),
            Map.entry("Title", Set.of("title")),
            Map.entry("Subtitle", Set.of("subtitle")),
            Map.entry("Tab", Set.of("tab")),
            Map.entry("TabList", Set.of("tablist")),
            Map.entry("TabPanel", Set.of("tabpanel")),
            Map.entry("MenuItem", Set.of("menuitem")),
            Map.entry("MenuItemCheckbox", Set.of("menuitemcheckbox")),
            Map.entry("MenuItemRadio", Set.of("menuitemradio")),
            Map.entry("Option", Set.of("option")),
            Map.entry("TreeItem", Set.of("treeitem")),
            Map.entry("Tree", Set.of("tree")),
            Map.entry("Slider", Set.of("slider")),
            Map.entry("Scrollbar", Set.of("scrollbar")),
            Map.entry("ProgressBar", Set.of("progressbar", "progress")),
            Map.entry("Meter", Set.of("meter")),
            Map.entry("Separator", Set.of("separator")),
            Map.entry("Search", Set.of("search")),
            Map.entry("Dialog", Set.of("dialog")));

    static String withKindSuffix(String base, CodegenEntry e) {
        if (base == null || base.isEmpty()) return base;
        String merged = withAffordanceAction(base, e);
        String suffix = kindSuffix(e);
        String lower = merged.toLowerCase(Locale.ROOT);
        if (suffix.isEmpty() || GENERIC_BASE_NAMES.contains(lower)) return merged;
        Set<String> sameKind = KIND_EQUIVALENTS.get(suffix);
        if (sameKind != null) {
            for (String kind : sameKind) {
                if (lower.contains(kind)) return merged;
            }
        }
        return merged + suffix;
    }

    /**
     * 通用控件名里的「动作词」：其余 token（tooltip / icon / button / info …）是控件种类或修饰，不是动作。
     */
    private static final Set<String> AFFORDANCE_ACTION_TOKENS = Set.of(
            "close", "dismiss", "hide", "open", "show", "toggle");

    /**
     * 邻近语义 + 动作词：{@code "Forgot username"} + {@code "Close"} → {@code forgotUsernameClose}。
     *
     * <p>两者缺一都会让名字失真：只留邻近语义得到 {@code forgotUsernameBtn}，与同区域的业务按钮撞车后
     * 只能退化成无信息量的 {@code forgotUsernameBtn2}；只留 AX 名得到 {@code closeBtn}，
     * 页面上多个 Close 时同样分不清属于哪个弹窗/字段。故元素自身的 AX 名是纯通用控件名
     * （Close / Close tooltip / Dismiss popover）时，把其中的动作词并入语义名——
     * 「哪个区域的哪个动作」才是可读且唯一的字段名。
     *
     * <p>动作词已在语义里出现时不重复（{@code passwordClose} + Close）；基名本身就是控件种类词
     * （{@code button} / {@code element}）时保持原样，避免 {@code buttonCloseBtn}。
     */
    private static String withAffordanceAction(String base, CodegenEntry e) {
        if (base == null || base.isEmpty() || e == null) return base;
        if (GENERIC_BASE_NAMES.contains(base.toLowerCase(Locale.ROOT))) return base;
        if (!isGenericAffordanceName(e.name)) return base;
        Set<String> baseTokens = new HashSet<>(wordTokens(base));
        StringBuilder out = null;
        for (String token : wordTokens(e.name)) {
            if (!AFFORDANCE_ACTION_TOKENS.contains(token) || baseTokens.contains(token)) continue;
            if (out == null) out = new StringBuilder(base);
            out.append(Character.toUpperCase(token.charAt(0))).append(token.substring(1));
        }
        return out == null ? base : out.toString();
    }

    /** 「本身就是角色名」的兜底标识符：与后缀叠加会得到 {@code buttonBtn} / {@code textboxInput} 这类噪声。 */
    private static final Set<String> GENERIC_BASE_NAMES = Collections.unmodifiableSet(Set.of(
            "element", "button", "link", "radio", "checkbox", "switch", "textbox", "searchbox",
            "spinbutton", "combobox", "listbox", "label", "heading", "title", "subtitle",
            "input", "select", "textarea",
            "tab", "tablist", "tabpanel", "menuitem", "menuitemcheckbox", "menuitemradio",
            "option", "tree", "treeitem", "slider", "scrollbar", "progressbar", "meter",
            "separator", "search", "dialog", "alertdialog"));

    /**
     * 生成最终字段名（唯一化）。
     *
     * <p>{@code baseName} 约定已由 {@link #baseFieldName} / {@link #toIdentifier} 归一化为 ASCII
     * lowerCamelCase，这里<b>只做字符白名单与首字符兜底、不重跑大小写归一化</b>：否则会把
     * {@code signIn} 压成 {@code signin}（驼峰信息丢失、可读性下降），本方法也失去幂等性。
     */
    static String toFieldName(String baseName, Set<String> used) {
        String candidate = safeFieldName(sanitizeIdentifier(baseName));
        String unique = candidate;
        int n = 2;
        while (used.contains(unique)) unique = candidate + (n++);
        used.add(unique);
        return unique;
    }

    /**
     * 标识符兜底：只保留 {@code [A-Za-z0-9_$]}、首字符小写化、数字/非标识符起始时加 {@code field} 前缀。
     *
     * <p>刻意<b>不改变其余字符大小写</b>，保证对 {@link #toIdentifier} 的产物幂等。
     */
    private static String sanitizeIdentifier(String s) {
        if (s == null) return "element";
        String t = s.replaceAll("[^A-Za-z0-9_$]", "");
        if (t.isEmpty()) return "element";
        char c0 = t.charAt(0);
        if (c0 >= 'A' && c0 <= 'Z') return Character.toLowerCase(c0) + t.substring(1);
        if (!Character.isJavaIdentifierStart(c0)) return "field" + t;
        return t;
    }

    private static final Set<String> JAVA_RESERVED = Collections.unmodifiableSet(Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while", "true", "false", "null", "_"));

    static String safeFieldName(String candidate) {
        if (candidate == null || candidate.isEmpty()) return candidate;
        return JAVA_RESERVED.contains(candidate) ? candidate + "Field" : candidate;
    }

    /**
     * 把任意可读名转为合法 lowerCamelCase Java 标识符（<b>纯 ASCII</b>）。
     *
     * <p>只保留 ASCII 字母数字，其余字符（空格/标点/中文/日文/带音标字符…）一律作词边界丢弃。
     * 因此纯中文名会返回空串，由 {@link #baseFieldName} 顺延到邻近提示 / 语义 NLS key /
     * 角色 / 选择器标签——这是"不引入拼音依赖"前提下消除中文标识符的关键。
     *
     * <p>中英混合（{@code "Login 登录"}）会保留 {@code login}，仍有意义。
     */
    /**
     * NLS key 中不算业务语义的结构 token（按类别，不枚举具体 key）。
     * 全由这些 token/数字组成的 key（NLS_item_14 / button_close）不可用于命名。
     */
    private static final Set<String> NLS_STRUCTURAL_TOKENS = Set.of(
            "nls", "item", "button", "input", "link", "header", "text", "field", "control",
            "element", "default", "generic", "close", "page", "menu", "option", "row", "col");

    /**
     * NLS key 是语言无关的稳定语义候选；可读文本/选择器拿不到更具体的 ASCII 语义时启用。
     * 中文环境只是常见场景之一。只过滤结构词与数字，不写死任何具体 key。
     *
     * <p>启用前还要求 key <b>自证</b>：它的 token 必须出现在元素自身文案里（见 {@link #isBorrowedNlsKey}）。
     * key 只是词条 id，页面上借用别处词条的情况真实存在，按一个与文案无关的 id 命名会得到
     * 牛头不对马嘴的业务名。
     */
    private static String semanticNlsKeyBase(CodegenEntry e) {
        String raw = e == null ? null : e.nlsKey;
        if (raw == null || raw.isBlank()) return "";
        List<String> tokens = new ArrayList<>();
        for (String token : raw.trim().toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.isEmpty() || token.matches("\\d+")) continue;
            if (!NLS_STRUCTURAL_TOKENS.contains(token)) tokens.add(token);
        }
        if (tokens.isEmpty() || isBorrowedNlsKey(e, tokens)) return "";
        String base = toIdentifier(String.join(" ", tokens));
        return base.length() <= MAX_NAME_IDENTIFIER ? base : "";
    }

    /**
     * key 是否从别处「借」来的：{@code data-i18n} 只说明本元素用哪个词条，不保证词条描述本元素。
     *
     * <p>现场两例：{@code forgot_username_button} 的文案是 {@code Close}（弹窗里的关闭按钮复用了
     * 「忘记用户名」的词条），{@code tab_hsbc_app} 的文案是一整句安全设备提示。按 key 命名分别会产出
     * 与控件无关的 {@code forgotUsernameBtn}、与文案无关的 {@code tabHsbcAppLink}。
     *
     * <p>判据：元素自身文案（AX name，没有则邻近提示）的 ASCII token 与 key token 完全不相交。
     * 文案里没有 ASCII token（纯中文/日文等）时<b>不作判定</b>——中文页面上 key 是唯一的 ASCII 语义来源，
     * 用英文共享词硬门禁会让整站命名退化成 {@code element}。
     */
    private static boolean isBorrowedNlsKey(CodegenEntry e, List<String> keyTokens) {
        List<String> own = wordTokens(e.name);
        if (own.isEmpty()) own = wordTokens(e.getNameHint());
        if (own.isEmpty()) return false;
        for (String token : own) {
            if (keyTokens.contains(token)) return false;
        }
        return true;
    }

    /**
     * 邻近提示的唯一入口。CDP 侧会拼出 "Principal account number hint text" 这类 5 词
     * 精炼提示，所以 hint 的上限与 {@link #shortLabelBase(String)} 一致为 6 词；
     * raw name 没有经过提炼，仍用更严格的 {@link #isSentenceLikeName(String)}。
     */
    private static String usableHintBase(CodegenEntry e) {
        if (e == null) return "";
        String raw = e.getNameHint();
        if (raw == null || raw.isBlank() || wordCount(raw) > 6) return "";
        String base = shortLabelBase(raw);
        if (base.isEmpty() || GENERIC_BASE_NAMES.contains(base.toLowerCase(Locale.ROOT))) return "";
        if (isGenericAffordanceName(base)) return "";
        return base.length() <= MAX_NAME_IDENTIFIER ? base : "";
    }

    /** 控件种类词：本身不承载业务语义，整名只由这些 token 组成时必须让位给邻近语义。 */
    private static final Set<String> GENERIC_AFFORDANCE_TOKENS = Set.of(
            "tooltip", "popover", "trigger", "close", "dismiss", "hide", "open", "icon",
            "button", "btn", "link", "click", "here", "information", "info", "notice",
            "alert", "hint", "text", "control");

    /**
     * 按 token 判定通用控件名，而不是枚举具体短语：
     * {@code Tooltip} / {@code Close tooltip} / {@code TooltipIcon} / {@code Info button} 同类。
     */
    private static boolean isGenericAffordanceName(String text) {
        List<String> tokens = wordTokens(text);
        if (tokens.isEmpty()) return false;
        for (String token : tokens) {
            if (!GENERIC_AFFORDANCE_TOKENS.contains(token) && !token.matches("\\d+")) return false;
        }
        return true;
    }

    private static List<String> wordTokens(String text) {
        if (text == null || text.isBlank()) return List.of();
        String spaced = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        List<String> out = new ArrayList<>();
        for (String token : spaced.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.isEmpty()) continue;
            // Tooltip2 / close-icon3 的尾序号只用于区分实例，不改变控件种类语义。
            token = token.replaceFirst("\\d+$", "");
            if (!token.isEmpty()) out.add(token);
        }
        return out;
    }

    /** 未经提炼的 AX name：超过 4 词或带句读即视为整句说明，不是好字段名。 */
    private static boolean isSentenceLikeName(String text) {
        if (text == null || text.isBlank()) return false;
        String t = text.trim();
        if (t.contains("...") || t.contains(";") || t.contains(":")) return true;
        char last = t.charAt(t.length() - 1);
        if (last == '.' || last == '!' || last == '?') return true;
        return wordCount(t) > 4;
    }

    private static int wordCount(String text) {
        return text == null || text.isBlank() ? 0 : text.trim().split("\\s+").length;
    }

    /**
     * 转成 lowerCamelCase 标识符。
     *
     * <p><b>必须保留输入里已有的驼峰边界</b>：CSS id 常写作 {@code logoHeader} / {@code mobileNumber}，
     * 旧实现无条件 {@code toLowerCase}，把它们压成 {@code logoheader} / {@code mobilenumber}——
     * 既与选择器语义割裂，也让之前 {@code #mobileNumber} 的测试只能靠改成 {@code #mobile_number} 规避。
     * 现在遇到「大写字母紧跟小写/数字」视为词边界并保留大写，分隔符后的首字母仍大写，其余小写。
     */
    static String toIdentifier(String name) {
        if (name == null || name.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        char prev = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 128 && Character.isLetterOrDigit(c)) {
                if (sb.length() == 0) {
                    sb.append(Character.toLowerCase(c));
                } else {
                    boolean camelBoundary = Character.isUpperCase(c)
                            && (Character.isLowerCase(prev) || Character.isDigit(prev));
                    sb.append(upperNext || camelBoundary
                            ? Character.toUpperCase(c) : Character.toLowerCase(c));
                }
                upperNext = false;
                prev = c;
            } else {
                upperNext = true;
            }
        }
        String s = sb.toString();
        if (s.isEmpty()) return "";
        if (!Character.isJavaIdentifierStart(s.charAt(0))) s = "field" + s;
        return s;
    }

    /**
     * 字段名转 PascalCase（拼方法名用）。
     *
     * <p>只保留 ASCII：字段名本身已由 {@link #baseFieldName} 保证纯 ASCII，这里再兜一层，
     * 确保方法名（{@code clickSave()}）永不出现中文。
     */
    static String pascal(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) return "Element";
        String s = fieldName.replaceAll("[^A-Za-z0-9_$]", "");
        if (s.isEmpty()) return "Element";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /**
     * CSS 选择子里可直接承载<b>可读语义</b>的属性。
     * data-i18n / data-name / aria-labelledby / data-testid 只参与定位，不参与命名。
     */
    private static final Set<String> NAMEABLE_ATTRS = Set.of(
            "aria-label", "title", "placeholder", "alt", "name", "id");

    /** 从 CSS 语义属性里提取字段名；aria-label="Forgot username" → forgotUsername。 */
    private static String semanticSelectorAttrBase(String selector) {
        if (selector == null || selector.isBlank()) return "";
        // 只取目标元素自身的属性：祖先段（含 :has(...) 与普通属性选择器）里的是关系锚点，不是目标语义。
        // data-testid 是测试锚点，不是业务语义，先剥掉再扫。
        String self = removeNamingIgnoredAttrs(targetCompoundForNaming(selector));
        for (String attr : NAMEABLE_ATTRS) {
            String value = cssAttrValue(self, attr);
            if (value == null || value.isBlank()) continue;
            String base = identifierFromId(value);
            if (base.isEmpty() || base.length() > MAX_NAME_IDENTIFIER) continue;
            if (GENERIC_BASE_NAMES.contains(base.toLowerCase(Locale.ROOT))) continue;
            return base;
        }
        return "";
    }

    /**
     * 取 CSS 最后一个组合符之后的「目标复合选择器」用于命名；保留其自身的 {@code :has(...)}。
     *
     * <p>祖先段的一切属性（普通 {@code [data-testid='X']} 或 {@code :has(...)}）都是关系锚点，
     * 不能作为目标元素的名字。例：{@code .header[data-testid='X'] button[data-testid='Ok']} →
     * {@code button[data-testid='Ok']}，取到 Ok 而非 X。
     */
    private static String targetCompoundForNaming(String css) {
        if (css == null || css.isBlank()) return css;
        int bracket = 0;
        int paren = 0;
        int targetStart = 0;
        char quote = 0;
        for (int i = 0; i < css.length(); i++) {
            char c = css.charAt(i);
            if (quote != 0) {
                if (c == quote && (i == 0 || css.charAt(i - 1) != '\\')) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') { quote = c; continue; }
            if (c == '[') bracket++;
            else if (c == ']') bracket = Math.max(0, bracket - 1);
            else if (c == '(') paren++;
            else if (c == ')') paren = Math.max(0, paren - 1);
            else if (bracket == 0 && paren == 0 && (c == ' ' || c == '>' || c == '+' || c == '~')) {
                targetStart = i + 1;
            }
        }
        String target = css.substring(targetStart).trim();
        return target.isEmpty() ? css.trim() : target;
    }

    /**
     * 去掉 CSS <b>祖先段</b>的 {@code :has(...)} 作用域（支持嵌套括号），保留目标元素自身的段。
     *
     * <p>命名只能取目标自身的语义。{@code .header:has([data-testid='Icon-StatusInformationLight'])
     * button:has([data-i18n='button_logon'])} 中，头部的 testid 是祖先锚点，不该让 Log on 按钮
     * 被命名成 {@code iconStatusInformationLightBtn}；而 {@code button:has(...)} 里的后代锚点属于目标，
     * 可以保留。判定方式：最后一个组合符（空格 / {@code > + ~}）之后的段是目标段，只剥它之前的 {@code :has}。
     */
    private static String withoutAncestorHasScopes(String css) {
        if (css == null || css.isBlank()) return css;
        int bracket = 0;
        int paren = 0;
        int targetStart = 0;
        char quote = 0;
        for (int i = 0; i < css.length(); i++) {
            char c = css.charAt(i);
            if (quote != 0) {
                if (c == quote && (i == 0 || css.charAt(i - 1) != '\\')) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') { quote = c; continue; }
            if (c == '[') bracket++;
            else if (c == ']') bracket = Math.max(0, bracket - 1);
            else if (c == '(') paren++;
            else if (c == ')') paren = Math.max(0, paren - 1);
            else if (bracket == 0 && paren == 0 && (c == ' ' || c == '>' || c == '+' || c == '~')) {
                targetStart = i + 1;
            }
        }
        String prefix = css.substring(0, targetStart);
        String target = css.substring(targetStart);
        StringBuilder out = new StringBuilder(prefix.length() + target.length());
        int i = 0;
        while (i < prefix.length()) {
            if (prefix.regionMatches(true, i, ":has(", 0, 5)) {
                int depth = 1;
                i += 5;
                while (i < prefix.length() && depth > 0) {
                    char c = prefix.charAt(i++);
                    if (c == '(') depth++;
                    else if (c == ')') depth--;
                }
            } else {
                out.append(prefix.charAt(i++));
            }
        }
        return (out.toString().trim() + " " + target).trim();
    }

    /** 读取 CSS 属性选择器里的值，兼容双引号/单引号与反斜杠转义。 */
    private static String cssAttrValue(String selector, String attr) {
        for (char quote : new char[]{'"', '\''}) {
            String prefix = "[" + attr + "=" + quote;
            int start = selector.indexOf(prefix);
            if (start < 0) continue;
            int valueStart = start + prefix.length();
            StringBuilder out = new StringBuilder();
            for (int i = valueStart; i < selector.length(); i++) {
                char c = selector.charAt(i);
                if (c == '\\' && i + 1 < selector.length()) {
                    out.append(selector.charAt(++i));
                    continue;
                }
                if (c == quote) break;
                out.append(c);
            }
            return out.toString();
        }
        return null;
    }

    /** key / id / 测试锚点属性只用于定位，不能从选择器文本里溜进字段名。 */
    private static final Set<String> NON_NAMING_SELECTOR_ATTRS = Set.of(
            "data-i18n", "data-name", "aria-labelledby", "data-testid",
            // role 是控件<b>类型</b>，不是业务语义：[role="option"] / [role="dialog"] / [role="button"]
            // 读出来只会得到 option / dialog / button 这类无信息量的字段名（现场：密保问题下拉的
            // 一组选项被命名成 option），同页多个同类控件还会撞成 option2、option3。
            "role");

    /**
     * 从用于命名的 CSS 片段里剥掉所有「只定位、不命名」的属性选择器。
     * 不修改定位器本身，只防止 key / testid 的值或属性名通过 fallback 泄漏到变量名。
     */
    private static String removeNamingIgnoredAttrs(String css) {
        if (css == null || css.isBlank()) return css;
        StringBuilder out = new StringBuilder(css.length());
        int i = 0;
        while (i < css.length()) {
            char c = css.charAt(i);
            if (c == '[') {
                int close = i + 1;
                char quote = 0;
                while (close < css.length()) {
                    char d = css.charAt(close);
                    if (quote != 0) {
                        if (d == quote && css.charAt(close - 1) != '\\') quote = 0;
                    } else if (d == '"' || d == '\'') {
                        quote = d;
                    } else if (d == ']') {
                        break;
                    }
                    close++;
                }
                if (close < css.length()) {
                    String expr = css.substring(i + 1, close);
                    int eq = expr.indexOf('=');
                    String attr = (eq > 0 ? expr.substring(0, eq) : expr).trim();
                    if (NON_NAMING_SELECTOR_ATTRS.contains(attr)) {
                        i = close + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString().replaceAll(":has\\(\\s*\\)", "").trim();
    }

    /**
     * 从 CSS 里取<b>稳定的结构锚点</b>作为重名字段的区分前缀。
     *
     * <p>入口 CSS 已由 {@link CodegenScorer#uniqueCss} 复核过唯一性（count==1 才产出），
     * 但 data-testid 属于测试基础设施，不能成为业务字段名的一部分。
     * 两级：① 优先祖先直接子元素 :has(> #id / [name])；② 兜底扫描祖先段的 #id / [name]。
     * <b>必须用 {@link SelectorStability#isStable} 过滤</b>：剔除 #el0 / 随机 hash /
     * 框架生成 id（否则 {@code #el0} 会产出误导性的 {@code el0ContinueBtn}）。
     */
    private static final java.util.regex.Pattern STRUCTURAL_ANCHOR_HAS = java.util.regex.Pattern.compile(
            ":has\\(\\s*>\\s*(?:#([A-Za-z_][\\w-]*)"
                    + "|\\[(?:id|name)=[\"']([^\"']+)[\"']\\]\\s*\\))");
    private static final java.util.regex.Pattern STRUCTURAL_ANCHOR_ID = java.util.regex.Pattern.compile(
            "#([A-Za-z_][\\w-]*)");
    private static final java.util.regex.Pattern STRUCTURAL_ANCHOR_ATTR = java.util.regex.Pattern.compile(
            "\\[(?:id|name)=[\"']([^\"']+)[\"']\\]");

    static String structuralNamePrefix(String css) {
        if (css == null || css.isBlank()) return "";
        // 只看祖先段：目标自身 :has(...) 里的属性属于目标语义，不能当「作用域前缀」重复拼一遍。
        String target = targetCompoundForNaming(css);
        String scope = target.length() >= css.length() ? "" : css.substring(0, css.length() - target.length());
        if (scope.isBlank()) return "";
        java.util.regex.Matcher has = STRUCTURAL_ANCHOR_HAS.matcher(scope);
        while (has.find()) {
            String prefix = stablePrefix(has.group(1) != null ? has.group(1) : has.group(2));
            if (!prefix.isEmpty()) return prefix;
        }
        // 剥掉所有 :has(...) 后再找普通祖先 id/属性，避免关系锚点被当成结构锚点。
        String noHas = stripHasScopes(scope);
        java.util.regex.Matcher id = STRUCTURAL_ANCHOR_ID.matcher(noHas);
        while (id.find()) {
            String prefix = stablePrefix(id.group(1));
            if (!prefix.isEmpty()) return prefix;
        }
        java.util.regex.Matcher attr = STRUCTURAL_ANCHOR_ATTR.matcher(noHas);
        while (attr.find()) {
            String prefix = stablePrefix(attr.group(1));
            if (!prefix.isEmpty()) return prefix;
        }
        return "";
    }

    /** 去掉 CSS 中所有 {@code :has(...)}（支持括号嵌套与引号），用于结构前缀扫描。 */
    private static String stripHasScopes(String css) {
        StringBuilder out = new StringBuilder(css.length());
        int i = 0;
        while (i < css.length()) {
            if (css.regionMatches(true, i, ":has(", 0, 5)) {
                int depth = 1;
                char quote = 0;
                i += 5;
                while (i < css.length() && depth > 0) {
                    char c = css.charAt(i++);
                    if (quote != 0) {
                        if (c == quote && css.charAt(i - 2) != '\\') quote = 0;
                        continue;
                    }
                    if (c == '"' || c == '\'') quote = c;
                    else if (c == '(') depth++;
                    else if (c == ')') depth--;
                }
            } else {
                out.append(css.charAt(i++));
            }
        }
        return out.toString();
    }

    private static String stablePrefix(String raw) {
        if (raw == null || raw.isBlank() || !SelectorStability.isStable(raw)) return "";
        // 框架自增 id（el0 / field-3 / item_12）没有业务语义，不能当区分前缀。
        if (GENERATED_ID.matcher(raw).matches()) return "";
        String id = identifierFromId(raw);
        if (id.isEmpty() || GENERIC_BASE_NAMES.contains(id) || GENERIC_CONTROL_ID_TOKENS.contains(id)) return "";
        return id;
    }

    /** 剥离模板私有前缀后再转标识符：_n_inputPageDefaultNotification → inputPageDefaultNotification。 */
    private static String identifierFromId(String raw) {
        if (raw == null) return "";
        return toIdentifier(TEMPLATE_ID_PREFIX.matcher(raw).replaceFirst(""));
    }

    /**
     * id 是否可以作为字段名来源：既<b>稳定</b>（非框架运行时/随机值）也不是 {@code el0 / field-3}
     * 这类纯序号 id。
     *
     * <p>只用于命名，不影响定位：定位器侧是否接受该 id 由 {@code CodegenScorer} 按同一份
     * {@link SelectorStability} 判定。
     */
    private static boolean isNameableId(String id) {
        if (id == null) return false;
        String raw = id.replace("\\", "").trim();
        if (raw.isEmpty()) return false;
        return SelectorStability.isStable(raw) && !GENERATED_ID.matcher(raw).matches();
    }

    /** 取 {@code #id} 选择器开头的 id 文本（到组合符 / 类 / 伪类 / 属性段为止）。 */
    private static String leadingIdToken(String css) {
        int end = 1;
        while (end < css.length()) {
            char c = css.charAt(end);
            if (c == '\\' && end + 1 < css.length()) { end += 2; continue; }
            if (c == ' ' || c == '>' || c == '+' || c == '~' || c == ':'
                    || c == '[' || c == '.' || c == '#') break;
            end++;
        }
        return css.substring(1, end);
    }

    static String selectorLabel(String selector) {
        if (selector == null) return "element";
        if (selector.startsWith("xpath=")) return xpathLabel(selector.substring("xpath=".length()));
        // 祖先段（含 :has 与普通属性）属于关系锚点，属性只从目标复合段取。
        // 但 #id 兜底保留整条选择器：#save > span → saveSpan（目标段是 span，无 id 可读）。
        String self = withoutAncestorHasScopes(selector);
        if (self.startsWith("#")) {
            // 生成型 id（mat-input-3 / :r1: / el0）不是业务语义，不能经由此路漏进字段名。
            if (!isNameableId(leadingIdToken(self))) return "element";
            return TEMPLATE_ID_PREFIX.matcher(self.substring(1)).replaceFirst("");
        }
        String attrScope = removeNamingIgnoredAttrs(targetCompoundForNaming(self));
        int from = 0;
        while (from < attrScope.length()) {
            int open = attrScope.indexOf('[', from);
            if (open < 0) break;
            int close = attrScope.indexOf(']', open + 1);
            if (close < 0) break;
            String expr = attrScope.substring(open + 1, close);
            int eq = expr.indexOf('=');
            if (eq > 0) {
                String attr = expr.substring(0, eq).trim();
                if (!NON_NAMING_SELECTOR_ATTRS.contains(attr)) {
                    String raw = expr.substring(eq + 1).trim();
                    if (raw.length() >= 2) {
                        char q = raw.charAt(0);
                        if ((q == '"' || q == '\'') && raw.charAt(raw.length() - 1) == q) {
                            String value = raw.substring(1, raw.length() - 1);
                            if (!value.isBlank()) return value;
                        }
                    }
                }
            }
            from = close + 1;
        }
        // 纯属性存在选择器（如 [disabled]）没有可读值，不能把属性名当字段名。
        if (attrScope.startsWith("[") && attrScope.endsWith("]")) return "element";
        // 目标段只剩裸标签（{@code a:has(span[data-i18n="…"])} 剥掉锚点后就是 {@code a}、
        // 结构链末段也常是 {@code a} / {@code p}）时同样没有业务语义：
        // 返回标签名会让字段名退化成 {@code aLink} / {@code p} 这类噪声，必须顺延到邻近提示 / NLS key / 角色。
        if (isBareTagLabel(attrScope)) return "element";
        return attrScope;
    }

    /**
     * 选择器片段是否<b>只剩一个 HTML 标签名</b>（可带伪类/序号：{@code a} / {@code a:nth-of-type(1)} /
     * {@code div::before}）。
     *
     * <p>这类片段是「关系锚点被剥掉后的残渣」，不含任何业务语义。现场产物
     * {@code @Element("… a") public PageElement aLink;} 就是它造成的：{@code a} 加 {@code Link}
     * 后缀得到 {@code aLink}，而元素真实语义（页脚 Privacy and Security 链接）就在 NLS key 里。
     */
    private static boolean isBareTagLabel(String label) {
        if (label == null) return false;
        String t = label.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return false;
        int i = 0;
        while (i < t.length() && Character.isLetterOrDigit(t.charAt(i))) i++;
        String tag = t.substring(0, i);
        if (tag.isEmpty() || !HTML_TAG_NAMES.contains(tag)) return false;
        String rest = t.substring(i).trim();
        // 只允许伪类尾巴（:nth-of-type(1) / :first-child / ::before）；还有属性/类/组合符就不是裸标签。
        return rest.isEmpty() || rest.matches("^(?::[\\w-]+(?:\\([^)]*\\))?)+$");
    }

    /**
     * 从绝对 XPath 里提取可读的字段名片段：优先属性谓词（{@code @id='x'}），否则取最后一段标签名。
     * 直接把整条 {@code /html/body/div[1]} 当名字会得到 {@code xpathHtmlBodyDiv1} 这类无意义字段名。
     */
    private static String xpathLabel(String expr) {
        if (expr == null || expr.isBlank()) return "element";
        int at = expr.lastIndexOf('@');
        if (at >= 0) {
            int eq = expr.indexOf('=', at);
            String attr = eq > at ? expr.substring(at + 1, eq).trim() : "";
            if (eq > at && !NON_NAMING_SELECTOR_ATTRS.contains(attr)) {
                String tail = expr.substring(eq + 1).replaceFirst("^['\"]", "");
                int end = tail.indexOf('\'');
                int end2 = tail.indexOf('"');
                int cut = (end < 0) ? end2 : (end2 < 0 ? end : Math.min(end, end2));
                if (cut > 0) tail = tail.substring(0, cut);
                if (!tail.isBlank()) return tail;
            }
        }
        String[] segments = expr.split("/");
        for (int i = segments.length - 1; i >= 0; i--) {
            String seg = segments[i].replaceAll("\\[.*$", "").trim();
            if (!seg.isEmpty() && !"*".equals(seg)) return seg;
        }
        return "element";
    }

    // ------------------------------------------------------------------
    // 字符串转义
    // ------------------------------------------------------------------

    /**
     * Java 字符串字面量转义：所有 C0 控制字符 + 反斜杠 / 双引号 + Unicode 行分隔符。
     *
     * <p>public 供 {@code CodegenLauncher} 在「按本次操作值生成动作」时复用，
     * 避免同一套转义规则出现两份实现（两份必然漂移）。
     *
     * <p>P2-06：历史实现只处理 5 类字符，{@code \b}/{@code \f} 及其它 C0 控制字符原样进字面量，
     * 轻则源码不可读、重则生成非法 Java 字面量（如 U+0000 被某些编译器当作源文件终止）。这里统一转义。
     *
     * <p>U+0000 必须用 {@code \\u0000} 而非 {@code \\0}：后接 {@code 0~7} 时 {@code \\0}
     * 会被 javac 并入八进制转义（如 {@code "\\01"} 解码成 char 1 而非 NUL+'1'），生成字面量语义偏移。
     */
    public static String escapeJava(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\u001A': sb.append("\\u001a"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default:
                    if (c < 0x20 || c == 0x7F) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /**
     * 包成合法 Java 字符串字面量。
     *
     * <p>CSS 属性选择器优先用单引号保持产物可读；仅当属性值本身含单引号（如 {@code [title="it's"]}）
     * 时保留双引号并交给 {@link #escapeJava} 转义，避免换单引号后生成非法 CSS。
     *
     * <p>但「引号只作属性值定界」才允许换：属性值<b>内部</b>的双引号在 CSS 里必须写成
     * {@code \"}（如 {@code [data-x="a\"b"]} 表示值 {@code a"b}）。旧实现无脑换单引号，
     * 产物写成 {@code [data-x='a\'b']}，{@code \'} 在 CSS 里解码为 {@code '} ⇒ 运行时值从
     * {@code a"b} 变成 {@code a'b}，定位器 0 命中。这种含转义引号的选择器一律保留双引号，
     * 交由 Java 侧转义（产物略丑但语义逐字正确）。
     */
    static String toJavaStringLiteral(String s) {
        if (s == null) return "\"\"";
        if (s.indexOf('"') >= 0 && s.indexOf('\'') < 0 && quoteIsOnlyDelimiter(s)) {
            s = s.replace("\"", "'");
        }
        return "\"" + escapeJava(s) + "\"";
    }

    /**
     * 判断字符串里的双引号是否<b>只</b>用于定界（成对且无 {@code \"} 转义）。
     *
     * <p>出现 {@code \"} 说明有属性值内含引号，换定界符会改变解码结果；奇数个引号则说明
     * 字符串本身不完整（半截选择器），也不做改写。
     */
    private static boolean quoteIsOnlyDelimiter(String s) {
        if (s.contains("\\\"")) return false;
        int quotes = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '"') quotes++;
        }
        return quotes % 2 == 0;
    }

    /**
     * 拼接跨 frame 穿透定位器字符串：{@code frame=SELa :: SELb :: <内层 css>}。
     * 由框架 {@code LocatorFactory.bySelector} 解析为 {@code page.frameLocator(SELa).frameLocator(SELb).locator(<内层 css>)}。
     */
    static String framePiercing(java.util.List<String> framePath, String inner) {
        StringBuilder sb = new StringBuilder("frame=");
        sb.append(String.join(" :: ", framePath));
        sb.append(" :: ").append(inner);
        return sb.toString();
    }

    static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 0x4E00 && s.charAt(i) <= 0x9FFF) return true;
        }
        return false;
    }

    /** name 是否含数字（≥1 位，含千分位/小数）——用于 M2 的动态文案 TODO 标注。 */
    static boolean containsDynamicDigit(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) return true;
        }
        return false;
    }
}
