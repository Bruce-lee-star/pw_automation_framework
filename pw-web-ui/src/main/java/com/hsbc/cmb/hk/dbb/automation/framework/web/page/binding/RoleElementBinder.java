package com.hsbc.cmb.hk.dbb.automation.framework.web.page.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElement;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElementList;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.RoleElement;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.LocatorFactory;
import com.hsbc.cmb.hk.dbb.automation.framework.web.utils.NLSUtils;
import com.hsbc.cmb.hk.dbb.automation.framework.web.utils.ReflectiveField;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.options.AriaRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 将 {@link RoleElement} 注解字段绑定为 {@link PageElement} 的运行时引擎。
 * <p>
 * 从 {@code BasePage} 抽离：RoleElement 是独立子系统（与 {@code scan} 包同源），
 * 其绑定逻辑（6+ 语义策略、NLS 跨文件解析、模板/可见文本归一）属于独立职责，
 * 抽离后便于在不启动浏览器的情况下做细粒度单测（直接对 {@link #bind} 验证策略选择与 key 解析）。
 * <p>
 * 所有 Locator 经由 {@code self}（持有该字段的 {@link BasePage}）的 {@code by*} 原语构建，
 * 因此绑定与页面生命周期、iframe 上下文保持一致；Locator 不缓存，页面切换后再次操作会自动重绑新 Page。
 */
public class RoleElementBinder {

    private static final Logger logger = LoggerFactory.getLogger(RoleElementBinder.class);

    /** 页面上下文宿主：用于构建 Locator / 取 Page（组合式下为 POJO 内部的委托 BasePage）。 */
    private final BasePage self;

    /** 注解字段的宿主对象：{@link #bind} 的写回目标（组合式下为业务 POJO，传统路径下即 BasePage 自身）。 */
    private final Object fieldOwner;

    private final Class<?> roleFileClass;

    /**
     * 传统路径：注解字段宿主与页面宿主都是 {@code BasePage} 自身。
     */
    public RoleElementBinder(BasePage self) {
        this(self, self, self.getClass());
    }

    /**
     * G1 组合式路径：字段宿主是业务 POJO，页面宿主是其内部委托 {@code BasePage}。
     *
     * <p>{@code @RoleFile} 声明在字段宿主类上，故 NLS 文件经 {@code fieldOwner.getClass()} 解析；
     * 而字段<b>写回必须落在 {@code fieldOwner} 上</b>（修复评审 F-01：原实现恒写回 {@code self}，
     * 导致组合式页面对象的 {@code @RoleElement} 字段永不绑定，并在运行期抛
     * {@code ClassCastException: Cannot cast AbstractManagedPage$1 to <业务Page>}）。</p>
     *
     * @param self       页面上下文宿主（Provider 委托 BasePage），用于构建 Locator / 取 Page
     * @param fieldOwner 持有 {@code @RoleElement} 字段的对象（业务 POJO）
     */
    public RoleElementBinder(BasePage self, Object fieldOwner) {
        this(self, fieldOwner, fieldOwner.getClass());
    }

    private RoleElementBinder(BasePage self, Object fieldOwner, Class<?> roleFileClass) {
        this.self = self;
        this.fieldOwner = fieldOwner;
        this.roleFileClass = roleFileClass;
    }

    /**
     * 创建 @RoleElement 注解字段对应的 PageElement 并写回字段。
     * 支持两种策略（通过动态 Locator 供应商绑定，不缓存、页面切换后自动重绑新 Page）：
     * <ul>
     *   <li>语义定位（text / altText / title / placeholder / testId / label）：任一属性非空即启用，
     *       对应 Playwright 的 getBy* 方法，忽略 role；多语言 {@code data-i18n} 属性则直接用
     *       {@code @Element("[data-i18n=\"key\"]")}（CSS 属性选择器）表达，无需专门字段；</li>
     *   <li>角色定位（role + nls key / 字面 name）：保留多语言能力，
     *       因此 {@code NLSUtils.setLanguage("xx")} 后下次操作会自动解析为对应语言的可访问名。</li>
     * </ul>
     */
    public void bind(Field field, RoleElement a) {
        try {
            Supplier<Locator> supplier;
            String desc;

            if (a.altText() != null && !a.altText().isEmpty()) {
                desc = a.description().isEmpty() ? "altText=" + a.altText() : a.description();
                final String v = a.altText();
                // 命中 NLS（key 优先）：解析为对应语言文本后 getByAltText，支持多语言。
                if (a.key() != null && !a.key().isEmpty()) {
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    desc = a.description().isEmpty() ? "altText[nls:" + files.get(0) + "#" + theKey + "]" : a.description();
                    supplier = () -> byNlsValue("altText", bundle.get(theKey), a.exact());
                } else {
                    supplier = () -> LocatorFactory.byAltText(self, v, a.exact());
                }
            } else  {if (a.title() != null && !a.title().isEmpty()) {
                desc = a.description().isEmpty() ? "title=" + a.title() : a.description();
                final String v = a.title();
                if (a.key() != null && !a.key().isEmpty()) {
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    desc = a.description().isEmpty() ? "title[nls:" + files.get(0) + "#" + theKey + "]" : a.description();
                    supplier = () -> byNlsValue("title", bundle.get(theKey), a.exact());
                } else {
                    supplier = () -> LocatorFactory.byTitle(self, v, a.exact());
                }
            } else  {if (a.placeholder() != null && !a.placeholder().isEmpty()) {
                desc = a.description().isEmpty() ? "placeholder=" + a.placeholder() : a.description();
                final String v = a.placeholder();
                if (a.key() != null && !a.key().isEmpty()) {
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    desc = a.description().isEmpty() ? "placeholder[nls:" + files.get(0) + "#" + theKey + "]" : a.description();
                    supplier = () -> byNlsValue("placeholder", bundle.get(theKey), a.exact());
                } else {
                    supplier = () -> LocatorFactory.byPlaceholder(self, v, a.exact());
                }
            } else  {if (a.testId() != null && !a.testId().isEmpty()) {
                desc = a.description().isEmpty() ? "testId=" + a.testId() : a.description();
                final String v = a.testId();
                supplier = () -> LocatorFactory.byTestId(self, v);
            } else  {if (a.label() != null && !a.label().isEmpty()) {
                // label 语义定位（对齐 page.pause() 的 getByLabel）：按关联 label 文本定位对应控件。
                // 与 role+name 是两条独立策略，但最终都定位到该 input 控件；label 文本本身用 text 定位。
                desc = a.description().isEmpty() ? "label=" + a.label() : a.description();
                final String v = a.label();
                if (a.key() != null && !a.key().isEmpty()) {
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    desc = a.description().isEmpty() ? "label[nls:" + files.get(0) + "#" + theKey + "]" : a.description();
                    supplier = () -> byNlsValue("label", bundle.get(theKey), a.exact());
                } else {
                    supplier = () -> LocatorFactory.byLabel(self, v, a.exact());
                }
            } else  {if (a.text() != null && !a.text().isEmpty()) {
                desc = a.description().isEmpty() ? "text=" + a.text() : a.description();
                final String v = a.text();
                if (a.key() != null && !a.key().isEmpty()) {
                    // 命中 NLS：key 优先，解析为对应语言可见文本后按 getByText 定位，支持多语言。
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    desc = a.description().isEmpty()
                            ? "text[nls:" + files.get(0) + "#" + theKey + "]"
                            : a.description();
                    supplier = () -> byNlsValue("text", bundle.get(theKey), a.exact());
                } else {
                    supplier = () -> LocatorFactory.byText(self, v, a.exact());
                }
            } else {
                // 无语义属性（text/altText/... 均未设）。此时优先按「角色定位」解析，
                // 否则退化为「仅 key 的 NLS 文本定位器」。注意：role + key 是 RoleElement 的
                // 主用场景，必须先判 role，否则 key 会被误当成 getByText 而永远走不到角色策略。
                AriaRole role = a.role();
                if (role != AriaRole.NONE) {
                    // 角色定位（role + 字面 name 或 nls key）：定位语义统一收敛于 RoleLocatorFactory，
                    // 与运行期 API（ManagedBasePage#elementByRole*）共用同一份实现，避免两条路径行为分叉。
                    final String literalName = a.name();
                    if (literalName != null && !literalName.isEmpty()) {
                        // name 字面量覆盖：该元素名称不在 nls 中（页面上少数找不到 key 的元素），
                        // 直接用字面名称定位，跳过 nls，因此该字段本身无需 @RoleFile。
                        desc = a.description().isEmpty()
                                ? RoleLocatorFactory.describeName(role, literalName)
                                : a.description();
                        supplier = () -> RoleLocatorFactory.byName(self, role, literalName,
                                a.exact(), a.level(), a.disabled(), a.pressed(), a.expanded());
                    } else  {if (a.key() != null && !a.key().isEmpty()) {
                        // role + key：走 nls 多语言解析。页面其余元素大多走这里，故类级 @RoleFile 仍需声明。
                        // 注意：resolveRoleFiles 跨文件查找（与 text/altText/title 等语义路径一致），
                        // 若只取首位文件，当 key 不在首位文件时就会报 missing key。
                        List<String> files = resolveRoleFiles(a);
                        final Supplier<String> nlsValue = RoleLocatorFactory.nlsValueSupplier(files, a.key());
                        desc = a.description().isEmpty()
                                ? RoleLocatorFactory.describeKey(role, files.get(0), a.key())
                                : a.description();
                        // 懒解析（与语义路径 byNlsValue 一致）：nlsValue.get() 放入 lambda，运行中
                        // NLSUtils.setLanguage 切语言后再次定位可解析到新语言的可访问名。
                        supplier = () -> RoleLocatorFactory.byNlsValue(self, role, nlsValue.get(),
                                a.exact(), a.level(), a.disabled(), a.pressed(), a.expanded());
                    } else {
                        // 纯 role 无 name（对齐 page.pause 的 roleWithoutName，score 510）：如
                        // <div role="listitem"> 无文本、role="img" 无 alt 的纯结构/装饰元素。
                        // 直接调用 getByRole(role) 不带 name。
                        desc = a.description().isEmpty()
                                ? RoleLocatorFactory.describeRole(role)
                                : a.description();
                        supplier = () -> RoleLocatorFactory.byRole(self, role);
                    }} 
                } else  {if (a.key() != null && !a.key().isEmpty()) {
                    // 仅声明 key（无 role、无语义属性）：视作 NLS 文本定位器，解析 key 为对应语言可见文本后
                    // 按 getByText 定位（与 text + key 等价，但注解更简洁）。
                    List<String> files = resolveRoleFiles(a);
                    final NLSUtils.NlsBundle bundle = NLSUtils.bind(files);
                    final String theKey = a.key();
                    String primaryFile = files.get(0);
                    desc = a.description().isEmpty()
                            ? "text[nls:" + primaryFile + "#" + theKey + "]"
                            : a.description();
                    supplier = () -> byNlsValue("text", bundle.get(theKey), a.exact());
                } else {
                    throw new ElementException("RoleElement requires a role or a semantic attribute "
                            + "(altText/title/placeholder/testId/label/text): " + field.getName());
                }} 
            }} } } } } 

            // ---- 可观测：把「实际采用的 Playwright 定位 API」写进描述并打 info 日志 ----
            // 此前 desc 只有语义标记（text=/role=...），使用者无法直接得知究竟走 getByRole
            // 还是 getByText；失败诊断、verbose 日志、getSelector() 现在都能看到 [via:getByXxx]。
            String strategy = describePlaywrightStrategy(a);
            desc = desc + " [via:" + strategy + "]";
            // debug 级别：默认不输出，避免每页几十个字段（PROTOTYPE 模式还会重复绑定）刷屏；
            // 排查定位问题时开启 debug 即可看到每个字段实际走哪条 Playwright locator。
            logger.debug("@RoleElement {}.{} -> Playwright {} | {}",
                    fieldOwner.getClass().getSimpleName(), field.getName(), strategy, desc);

            // ---- scope 父容器下钻 + visible 可见性过滤（在 frame 包裹之前构造最内层定位器）----
            // scope：page.locator(scope).locator(child)（收敛到指定父容器，避免跨容器同名歧义）；
            // visible=YES：Locator.visible() 快捷方式；visible=NO 仍用 filter(setVisible(false))。
            final String scopeSel = a.scope();
            if (scopeSel != null && !scopeSel.isEmpty()) {
                final Supplier<Locator> baseForScope = supplier;
                desc = desc + " >scope(" + scopeSel + ")";
                supplier = () -> self.getPage().locator(scopeSel).locator(baseForScope.get());
            }
            final RoleElement.State visibleState = a.visible();
            if (visibleState != RoleElement.State.ANY) {
                final Supplier<Locator> baseForVisible = supplier;
                desc = desc + (visibleState == RoleElement.State.YES ? " :visible" : " :hidden");
                supplier = visibleState == RoleElement.State.YES
                        ? () -> baseForVisible.get().visible()
                        : () -> baseForVisible.get()
                                .filter(new Locator.FilterOptions().setVisible(false));
            }

            // 对齐 page.pause() 的 frameLocator 录制：元素位于 iframe 内时，把底层 Locator 依次用
            // page.frameLocator(seg).locator(...) 包裹（自顶向下逐层下钻），否则在主框架上执行会找不到元素。
            String[] frames = a.frame();
            if (frames != null && frames.length > 0) {
                final Supplier<Locator> baseSupplier = supplier;
                final List<String> frameSegs = Arrays.asList(frames);
                StringBuilder fb = new StringBuilder();
                for (int i = 0; i < frameSegs.size(); i++) {
                    fb.append(i == 0 ? "" : ".");
                    fb.append("frameLocator(\"").append(frameSegs.get(i)).append("\")");
                }
                desc = desc + " [" + fb + "]";
                supplier = () -> {
                    Locator l = baseSupplier.get();
                    for (String seg : frameSegs) {
                        // FrameLocator.locator 返回下层 Locator，逐层下钻到 iframe 内的真实元素。
                        l = self.getPage().frameLocator(seg).locator(l);
                    }
                    return l;
                };
            }

            // 写回「字段宿主」而非页面宿主：组合式路径下两者不同（POJO vs 委托 BasePage），
            // 写错宿主会导致字段永不绑定 + ClassCastException（评审 F-01）。
            // 【列表字段】字段声明为 List（{@link PageElementList}）时构造列表对象——与
            // {@code PageContextState#createField} 的 {@code @Element} 路径对称，使角色/语义定位也能产出
            // 「一组元素」的列表（业务 {@code list.get(index)} 取单项，语义等价 Playwright {@code locator.nth(index)}）。
            if (List.class.isAssignableFrom(field.getType())) {
                ReflectiveField.set(field, fieldOwner, new PageElementList(supplier, desc, self));
            } else {
                ReflectiveField.set(field, fieldOwner, new PageElement(supplier, desc, self));
            }
        } catch (Exception e) {
            // 保留原始 cause，且把根因消息带进 message —— 外层（PageObjectFactory/@Steps）包装时
            // 只取 message，若这里只有字段名，"漏传 @RoleFile" 的根因就会丢失，只看到
            // "Init RoleElement field failed: xxx" 这种泛化错误。
            String root = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new ElementException("Init RoleElement field '" + field.getName() + "' failed: " + root, e);
        }
    }

    /**
     * 推导该 {@code @RoleElement} 实际走哪条 Playwright 定位 API，供运行期可观测（日志 + 描述串）。
     *
     * <p>分支顺序必须与 {@link #bind(Field, RoleElement)} 完全一致，否则日志会"说谎"。
     * 语义属性（altText/title/placeholder/testId/label/text）优先于 role；
     * 带 key 时值走 NLS/Pattern，但 API 类型不变（getByText(Pattern) 仍是 getByText）。
     */
    static String describePlaywrightStrategy(RoleElement a) {
        if (nonEmpty(a.altText())) {
            return "getByAltText";
        }
        if (nonEmpty(a.title())) {
            return "getByTitle";
        }
        if (nonEmpty(a.placeholder())) {
            return "getByPlaceholder";
        }
        if (nonEmpty(a.testId())) {
            return "getByTestId(.or locator)";
        }
        if (nonEmpty(a.label())) {
            return "getByLabel";
        }
        if (nonEmpty(a.text())) {
            return "getByText";
        }
        if (a.role() != AriaRole.NONE) {
            if (nonEmpty(a.name())) {
                return "getByRole(name:String)";
            }
            if (nonEmpty(a.key())) {
                return "getByRole(name:Pattern,nls)";
            }
            return "getByRole(no-name)";
        }
        if (nonEmpty(a.key())) {
            return "getByText(Pattern,nls)";
        }
        return "NONE(invalid)";
    }

    private static boolean nonEmpty(String v) {
        return v != null && !v.isEmpty();
    }

    /**
     * 语义定位的统一入口：把 attr（text/altText/title/placeholder/label）映射到对应的 getBy* 原语。
     * 模板值（含 {{var}}）走正则 setName(Pattern)；否则先按可见文本归一（剥离 <img>/&nbsp; 等渲染层标记），
     * 再按精确/模糊定位，与浏览器渲染后的真实可访问名对齐。
     */
    private Locator byNlsValue(String attr, String resolvedValue, boolean exact) {
        Pattern p = NLSUtils.isTemplate(resolvedValue) ? NLSUtils.templatePattern(resolvedValue) : null;
        if (p != null) {
            switch (attr) {
                case "altText":     return LocatorFactory.byAltText(self, p);
                case "title":       return LocatorFactory.byTitle(self, p);
                case "placeholder": return LocatorFactory.byPlaceholder(self, p);
                case "label":       return LocatorFactory.byLabel(self, p);
                case "text":
                default:            return LocatorFactory.byText(self, p);
            }
        }
        // 非模板值若内嵌 HTML/实体（<a>/<strong>/<img>/&nbsp; 等），必须按可见文本定位，
        // 与浏览器渲染后的实际文本对齐（否则如 tab_security_device 这类值会匹配失败）。
        String visible = NLSUtils.visibleText(resolvedValue);
        // 标点兼容：同份 NLS 值可能渲染成全角或半角标点，字面 exact 会 0 命中。
        // 编译为同时接受全/半角的正则并按 exact 语义锚定（可见文本整串，隐藏说明可挂首/尾），
        // 保持原有精确/模糊语义。
        Pattern p2 = RoleLocatorFactory.resolvePattern(NLSUtils.textPattern(visible), exact);
        switch (attr) {
            case "altText":     return LocatorFactory.byAltText(self, p2);
            case "title":       return LocatorFactory.byTitle(self, p2);
            case "placeholder": return LocatorFactory.byPlaceholder(self, p2);
            case "label":       return LocatorFactory.byLabel(self, p2);
            case "text":
            default:            return LocatorFactory.byText(self, p2);
        }
    }

    /**
     * 解析 @RoleElement 字段对应的 nls 文件有序列表（从主到次）。
     * 优先取字段 file() 覆盖（可指向任意文件，含不在类级列表中的，作为单文件列表）；
     * 否则取类级 @RoleFile 的全部 value()，并按 primary() 把主文件提到首位。
     * 运行时按此顺序跨文件查找 key（命中即止）。
     */
    private List<String> resolveRoleFiles(RoleElement a) {
        return RoleLocatorFactory.resolveFiles(roleFileClass, a.file(), "RoleElement field '" + a.key() + "'");
    }
}
