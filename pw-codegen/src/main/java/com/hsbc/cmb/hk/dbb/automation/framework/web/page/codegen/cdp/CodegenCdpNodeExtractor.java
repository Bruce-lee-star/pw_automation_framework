package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.LocatorCoreScript;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.AriaRoles;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenFacts;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.TriState;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp.ElementRef.Frames;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.nls.NlsReverseLookup;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.CodegenScorer;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.LocatorCounter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 inspect 事件里的 {@code backendNodeId} 反查元素信息，组装 {@link CodegenEntry}。
 *
 * <p>事实收集（role/name/cssSelector/父级链）经 CDP {@code Runtime.callFunctionOn} 注入一段<b>自包含</b>
 * 函数（{@link #SELF_CONTAINED_GET_INFO_FN}），<b>不依赖</b>被测页是否预先注入 {@code window.__CODEGEN__}。
 * 这是支持<b>跨源 iframe</b> 的关键：Chromium 对跨源 iframe 做进程隔离，{@code addInitScript} 不会在其中运行，
 * 故原先依赖 {@code window.__CODEGEN__.getInfo} 的写法在跨源 iframe 内恒返回 null；自包含函数直接在元素所属的
 * frame 执行上下文里求值，跨源 iframe 内的元素同样可被拾取。
 *
 * <p>（注：{@code codegen-inject.js} 里的 {@code __CODEGEN__} 仍保留，供 recorder 录制真实操作——
 * 但 recorder 同样受跨源 iframe 隔离限制，跨源 iframe 内的 click/fill 暂不被录制，仅拾取可用。）
 *
 * <p>打分选择 / 唯一性校验 / 父级嵌套降级统一交给 {@link CodegenScorer}（纯 Java、可单测、不依赖浏览器）。
 *
 * <p><b>role 引擎复核不在拾取主路径上</b>：{@code page.getByRole(role,name).count()} 是"生成的
 * {@code @RoleElement} 真能命中"的唯一可信校验，但在按钮/链接密集的大页面上单次要 10~90ms（4k 元素实测 93ms），
 * 压在点击响应里明显发涩。故本类的 {@code extract} 只给出 AX 语义的 role <b>候选</b>；
 * {@link #requiresDeferredRoleVerification(CodegenEntry)} 告知调用方该条目是否欠一次复核，
 * 调用方必须在<b>任何产物输出前</b>用 {@link #countRoleMatches(CodegenEntry)} 补做，
 * {@code 1} 命中才保留 role，否则回退 CSS（见 {@code RoleRevision#toCss}）。
 * 这样拾取响应不随 DOM 规模增长，产物与"拾取时同步复核"逐字一致。
 *
 * <p><b>name 不再恒为 null</b>：可访问名缺失时回退到元素文本（单行、<=120 字符护栏），使 LabelText / generic /
 * StaticText 等"文本型"角色也能拿到 name（v2 旧实现用 {@code innerText} 属性兜底，恒为 null）。
 */
public final class CodegenCdpNodeExtractor {

    private static final Logger log = LoggerFactory.getLogger(CodegenCdpNodeExtractor.class);

    /**
     * 自包含的元素事实收集函数（经 CDP {@code Runtime.callFunctionOn} 注入，{@code this} 绑定到目标元素）。
     *
     * <p>必须<b>不依赖</b> {@code window.__CODEGEN__}：跨源 iframe 内 addInitScript 不会运行，只有自包含函数才能
     * 在元素所属的 frame 执行上下文里完成求值。
     *
     * <p>内容 = {@code codegen/locator-core.js}（公共定位逻辑，唯一来源）+ {@code codegen/cdp-extract-fn.js}
     * 模板，由 {@link LocatorCoreScript} 在类加载期拼装并做结构校验。禁止在本类或模板里另存一份公共定位逻辑——
     * 两份副本的漂移不会有编译错误，只会让注入路径与拾取路径对同一元素给出不同结论。
     */
    private static final String SELF_CONTAINED_GET_INFO_FN = LocatorCoreScript.cdp();

    /** 祖先 childAnchors 里的 NLS key：用于把 NLS_item_12 还原成当前语言的 "Authentication code"。 */
    private static final Pattern ANCHOR_NLS_KEY =
            Pattern.compile("data-i18n\\s*=\\s*[\"']([^\"']+)[\"']");
    /** 祖先 childAnchors 里的 label[for]：无 NLS 包时也能拿到稳定字段名。 */
    private static final Pattern ANCHOR_LABEL_FOR =
            Pattern.compile("\\bfor\\s*=\\s*[\"']([^\"']+)[\"']");
    /** 祖先 childAnchors 里的控件 id / name / 可读属性：tooltip 应以所属字段命名。 */
    private static final Pattern ANCHOR_FIELD_ATTR =
            Pattern.compile("\\[\\s*(?:id|name|aria-label|title|placeholder)\\s*=\\s*[\"']([^\"']+)[\"']\\s*\\]");
    /** bestAnchorSeg 对稳定 id 产出 {@code #id}。 */
    private static final Pattern ANCHOR_ID = Pattern.compile("^#([A-Za-z][A-Za-z0-9_-]*)$");

    /**
     * 跨 frame 穿透：给定 `<iframe>` 宿主元素（在父 frame 文档内），返回其"优先、可读<b>且唯一</b>"的 CSS 选择器。
     *
     * <p>优先级对齐 Playwright {@code generateFrameSelectorInParent}：{@code #id} →
     * {@code iframe[name="…"]} → {@code iframe[src="…"]} → 结构性后代链。但<b>每个候选都先做唯一性校验</b>
     * （{@code document.querySelectorAll(cand).length === 1}）：否则 {@code page.frameLocator(...)} 在严格模式下
     * 会因命中多个 iframe 而抛错（{@code iframe[src="…"]} 在广告位/重复组件上极易不唯一）。
     * 结构性回退边拼边校验，命中唯一即返回（最多 12 层，覆盖常规页面深度）。
     *
     * <p>自包含、不依赖 {@code window.__CODEGEN__}，可直接经 {@code Runtime.callFunctionOn} 在父 frame 执行上下文求值。
     */
    /**
     * 父 frame 里为 iframe 宿主求选择器的自包含函数（{@code Runtime.callFunctionOn} 直接执行）。
     *
     * <p><b>这是 {@code locator-core.js} 的第 3 份副本</b>（另两份经 {@code LocatorCoreScript} 装配进
     * 注入脚本与 CDP 脚本）。{@code isDynamicId} / {@code stableIdPrefix} / {@code stableIdSuffix}
     * 必须与核心逐字一致，否则同一个 id 在注入侧判「稳定」、在这里判「随机」，同一元素会得到两条
     * 不同定位器。契约由 {@code CodegenHasScopeContractTest#iframeOwnerFnStaysAlignedWithCore} 锁定。
     */
    static final String IFRAME_OWNER_FN =
            """
            function () {
                var el = this;
                function esc(v) { return window.CSS ? CSS.escape(v) : String(v); }
                function attrVal(v) { return String(v).replace(/"/g, '\\\\"'); }
                // 动态/随机 id（Radix/Headless UI/react-select/MUI/antd 等）：不参与选择器，降级结构链
                function isDynamicId(id) {
                    if (!id || !id.length) return false;
                    if (/^_R_/.test(id) || /_R_[A-Za-z0-9]{4,}_/.test(id)) return true;
                    if (/:r\\d+:/.test(id)) return true;
                    if (/^headlessui-/.test(id)) return true;
                    if (/^react-select-/.test(id)) return true;
                    if (/^mui-\\d+$/.test(id)) return true;
                    // H6：已知框架前缀的 1 位序号也是动态（mat-input-0 等）；与 locator-core.js 同源。
                    if (/^(el|ant|mat|mui|rc|downshift|ng-tns)[-_][a-z0-9_-]*\\d/i.test(id)) return true;
                    if (/^[a-z]+(-[a-z]+)*-\\d{4,}$/.test(id)) return true;
                    if (/\\d{4,}-id$/.test(id)) return true;
                    if (/^[a-z]+(-[a-z]+)*\\d{4,}$/.test(id)) return true; // 通用: 段前缀 + ≥4 位尾随数字（无连字符）
                    if (/[0-9a-f]{8,}/i.test(id)) return true;            // 十六进制/哈希 token
                    // 高熵 base62：≥12 位、≥3 数字、≥5 字母 —— 与 locator-core.js / Java isHighEntropy 同口径
                    // （旧副本用「≥8 位且含大小写」，会把 WP7UAT2_2 这类语义 id 误判成随机）。
                    if (/[A-Za-z0-9]{12,}/.test(id)) {
                        var d = (id.match(/[0-9]/g) || []).length;
                        var l = (id.match(/[A-Za-z]/g) || []).length;
                        if (d >= 3 && l >= 5) return true;
                    }
                    return false;
                }
                function unique(sel) {
                    try { return sel && document.querySelectorAll(sel).length === 1; } catch (e) { return false; }
                }
                // 稳定前缀/后缀与 locator-core.js 逐字对齐（改一处必须同步另一处，否则同一 id 在
                // 注入侧与 CDP 侧会得到不同选择器）。
                function stableIdPrefix(id) {
                    var m = id.match(/^(.*?)(?:_R_[A-Za-z0-9]{4,}_|:r\\d+:|\\d{4,}-|-\\d{4,}|\\d{4,}$|[0-9a-f]{8,})/i);
                    if (m && m[1]) return m[1];
                    // 已知框架前缀的 1~3 位序号也是生成型（mat-input-3）；通用规则要 ≥4 位才避开 step2 这类语义 id。
                    var fw = id.match(/^((?:el|ant|mat|mui|rc|downshift|ng-tns|react-select|headlessui)[-_][a-z0-9_-]*-)\\d{1,3}$/i);
                    return fw ? fw[1] : '';
                }
                // 动态 id 的稳定后缀：截掉开头随机段后，剩余尾部在组件语义上稳定。
                function stableIdSuffix(id) {
                    // UUID 整串都是随机值，没有稳定尾段（否则产出 [id$="-e29b-41d4-…"]）。
                    if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return '';
                    var m = id.match(/^(?:_R_[A-Za-z0-9]{4,}_?|:r\\d+:|\\d{4,}-?|-\\d{4,}-?|[0-9a-f]{8,}-?)(.*)$/i);
                    // 截断后会残留前导分隔符（550e8400-…），不能直接拼进 [id$=…]。
                    return m ? m[1].replace(/^[-_]+/, '') : '';
                }
                function attrEsc(v) {
                    return String(v).replace(/["\\\\]/g, function (c) { return '\\\\' + c; });
                }
                // 动态 id 的稳定前缀/后缀/包含选择器兜底（唯一才用）：dropdown-list-_R_x_ → button[id^="dropdown-list-"]；
                // a3f9-input-name → [id$="input-name"]。必须带标签：组件级前缀（触发器/列表框/选项共用）不加标签会一次命中多个。
                function dynamicIdFallbackSel(id, tag) {
                    var head = '';
                    if (typeof tag === 'string' && /^[a-z][a-z0-9-]{0,15}$/.test(tag.toLowerCase())) head = tag.toLowerCase();
                    var prefix = stableIdPrefix(id);
                    if (prefix) {
                        var byPrefix = head + '[id^="' + attrEsc(prefix) + '"]';
                        if (unique(byPrefix)) return byPrefix;
                    }
                    var suffix = stableIdSuffix(id);
                    if (suffix) {
                        var bySuffix = head + '[id$="' + attrEsc(suffix) + '"]';
                        if (unique(bySuffix)) return bySuffix;
                    }
                    var core = (prefix || suffix).replace(/^[-_]+|[-_]+$/g, '');
                    if (core) {
                        var byCore = head + '[id*="' + attrEsc(core) + '"]';
                        if (unique(byCore)) return byCore;
                    }
                    return '';
                }
                function cssStruct(e) {
                    if (!e || e.nodeType !== 1) return '';
                    var parts = []; var n = e; var depth = 0;
                    while (n && n.nodeType === 1 && depth < 12) {
                        depth++;
                        var t = n.tagName ? n.tagName.toLowerCase() : '';
                        var i = 1, sib = n.previousElementSibling;
                        while (sib) { if (sib.tagName && sib.tagName.toLowerCase() === t) i++; sib = sib.previousElementSibling; }
                        parts.unshift(t + ':nth-of-type(' + i + ')');
                        if (n.id && !isDynamicId(n.id)) {
                            var withId = '#' + esc(n.id) + (parts.length > 1 ? ' > ' + parts.slice(1).join(' > ') : '');
                            if (unique(withId)) return withId;
                        }
                        if (n.id) {
                            var pf = dynamicIdFallbackSel(n.id, t);
                            if (pf && parts.length === 1) return pf;
                            if (pf) { var withPf = pf + (parts.length > 1 ? ' > ' + parts.slice(1).join(' > ') : ''); if (unique(withPf)) return withPf; }
                        }
                        var chain = parts.join(' > ');
                        if (unique(chain)) return chain;
                        n = n.parentElement;
                    }
                    return parts.join(' > ');
                }
                var t = (el.tagName ? el.tagName.toLowerCase() : '');
                if (t !== 'iframe' && t !== 'frame') return cssStruct(el);
                if (el.id && !isDynamicId(el.id)) {
                    var byId = '#' + esc(el.id);
                    if (unique(byId)) return byId;
                }
                if (el.id) {
                    var byPf = dynamicIdFallbackSel(el.id, t);
                    if (byPf) return byPf;
                }
                var nm = el.getAttribute && el.getAttribute('name');
                if (nm && nm.trim()) {
                    var byName = 'iframe[name="' + attrVal(nm) + '"]';
                    if (unique(byName)) return byName;
                }
                var src = el.getAttribute && el.getAttribute('src');
                if (src && src.trim()) {
                    var bySrc = 'iframe[src="' + attrVal(src) + '"]';
                    if (unique(bySrc)) return bySrc;
                }
                return cssStruct(el);
            }
            """;

    /**
     * 元素身份 JS 函数：对传入的元素数组返回稳定 id，并用 WeakMap 绑定节点身份。
     *
     * <p>CDP 解析拾取元素与 Playwright 定位器解析文本/role 目标时共用同一函数，
     * 因此两边返回的 id 可直接比较；WeakMap 不污染 DOM，节点回收即释放。
     */
    private static final String STABLE_IDENTITY_FN = """
            function (elements) {
                var key = '__codegenSemanticIdentity__';
                if (!window[key]) { window[key] = new WeakMap(); window[key + 'Seq'] = 0; }
                var map = window[key];
                return Array.prototype.map.call(elements, function (el) {
                    var id = map.get(el);
                    if (!id) { id = 'codegen-' + (++window[key + 'Seq']); map.set(el, id); }
                    return id;
                });
            }
            """;

    private final CdpTransport sender;
    private final NlsReverseLookup nls;
    private final LocatorCounter counter;
    /** 同一页面 run 内 (role,name) 命中计数缓存；包括 -1 不可判定，避免重复 CDP 往返。 */
    private final ConcurrentHashMap<String, Integer> roleMatchCache = new ConcurrentHashMap<>();

    /** 无 Page 时（如纯 CDP 调试）默认不做唯一性校验，计数恒为 1（视为唯一）。 */
    public CodegenCdpNodeExtractor(CodegenCdpSession session, NlsReverseLookup nls) {
        this(session, nls, sel -> 1);
    }

    /** 带唯一定位数计数的构造（生产路径经被测页 {@code page.locator(css).count()} 注入）。 */
    public CodegenCdpNodeExtractor(CodegenCdpSession session, NlsReverseLookup nls, LocatorCounter counter) {
        this(session::send, nls, counter);
    }

    /** 测试 seam：直接注入 CDP 发送通道（单测无需真实浏览器）。 */
    CodegenCdpNodeExtractor(CdpTransport sender, NlsReverseLookup nls, LocatorCounter counter) {
        this.sender = Objects.requireNonNull(sender, "sender");
        this.nls = nls;
        this.counter = counter;
    }

    /** 从 backendNodeId 反查 role/name/cssSelector，装配成 CodegenEntry；任一环节失败返回 null。 */
    public CodegenEntry extract(long backendNodeId) {
        return extract(backendNodeId, null, ElementRef.FrameScope.UNKNOWN, null, null, null);
    }

    /**
     * 同上，并由调用方给出元素<b>所属 frameId</b>（{@link ElementRef#frameId()}）。
     *
     * <p>这是跨域 iframe 可运行的关键：{@code DOM.describeNode} 的 {@code node.frameId} 只对 frame owner 元素
     * 填充，普通元素拿不到归属；由定位过程（选择器逐 frame 求值）告知后，
     * 才能沿 {@code Page.getFrameTree} 的 {@code parentId} 链生成穿透路径。
     *
     * @param frameIdHint 元素所属 frameId；{@code null} 表示未知（回退 {@code node.frameId}，仅 frame owner 可靠）
     */
    public CodegenEntry extract(long backendNodeId, String frameIdHint) {
        return extract(backendNodeId, frameIdHint, ElementRef.FrameScope.UNKNOWN, null, null, null);
    }

    /**
     * 同上，并带上元素相对 frame 树的归属（{@link ElementRef.FrameScope}）。
     *
     * @param backendNodeId 目标元素
     * @param frameIdHint   元素所属 frameId；{@code null} 表示未知
     * @param scopeHint     归属结论（定位阶段给出）；{@link ElementRef.FrameScope#UNKNOWN} 表示未知
     */
    public CodegenEntry extract(long backendNodeId, String frameIdHint, ElementRef.FrameScope scopeHint) {
        return extract(backendNodeId, frameIdHint, scopeHint, null, null, null);
    }

    /**
     * 生产入口：直接消费定位阶段的 {@link ElementRef}。
     *
     * <p>比起 {@code extract(backendNodeId, frameId)} 多带两项结论：
     * <ul>
     *   <li><b>frame 归属 + frame 树快照</b>：省一次 {@code Page.getFrameTree}；子 frame 元素直接走 CSS（页级
     *       role 复核对它们恒 0 命中，纯浪费），且其穿透路径复用定位阶段顺带产出的 parent 映射、无需二次读树；</li>
     *   <li><b>{@code objectId}</b>：定位阶段求值命中的元素已经是一个 {@code RemoteObject}，直接
     *       {@code Runtime.callFunctionOn} 即可，省掉一次 {@code DOM.resolveNode}（失效时自动回退）。</li>
     * </ul>
     */
    public CodegenEntry extract(ElementRef ref) {
        return extract(ref, null);
    }

    /**
     * 生产入口（拾取路径）：附带<b>点击捕获阶段</b>的元素快照。
     *
     * <p>抽取是异步的（拾取引擎线程），等它执行时页面自身的 click 处理器早已跑完。提交类按钮
     * 「点一下就变 loading」，抽到的会是 loading 文案，产物因此变成
     * {@code @RoleElement(name = "Loading, please wait.")} + 字段名 {@code loadingPleaseWaitBtn}，
     * 回放时那一步的按钮其实叫 {@code "Continue"} ⇒ 定位器打空。
     *
     * <p>捕获阶段（window capture，先于页面处理器）同步采集的 {@code name} / {@code text} 才是
     * 「这一步要操作的那个元素」的样子；是否采信由 {@link PickNamePolicy} 判定（有证据才动）。
     *
     * @param ref 定位阶段给出的元素引用
     * @param preClick 捕获阶段快照；{@code null} 表示无证据（行为与 {@link #extract(ElementRef)} 完全一致）
     */
    public CodegenEntry extract(ElementRef ref, PreClickSnapshot preClick) {
        if (ref == null) return null;
        return extract(ref.backendNodeId(), ref.frameId(), ref.scope(), ref.objectId(), ref.frames(), preClick);
    }

    /**
     * 从「点击捕获阶段同步采集的 facts」直接构造条目——<b>点击即导航元素的兜底</b>。
     *
     * <p>某些按钮（如 HSBC 的 Cancel / reset_password_10）点击后<b>立即提交表单并跳页</b>。
     * 拾取引擎异步回查时，点击时算好的 cssSelector / xpath 指向的旧 DOM 已被新文档替换，
     * {@code elementBySelector} 全部落空（日志："page may have navigated"）。此时不能像常规元素那样
     * 回查再 extract——元素已经不在了。
     *
     * <p>好在页面侧 {@code infoOf(target)} 是在 window 捕获阶段（先于页面 click 处理器、先于导航）
     * <b>同步</b>算出的完整 facts（role/name/tag/cssSelector/xpath/attrs/childAnchors/text…），它就是
     * 「这一步要操作的那个元素」的快照。本方法把它包成 {@link CodegenFacts}，走与常规路径同一套
     * scorer + NLS 反查 + entry 构造，因此产出的定位器与常规拾取逐字一致，回放时（前面步骤重新走到
     * 该页面、按钮重新出现）能正常命中。
     *
     * <p>与常规 extract 的唯一差异：拿不到 AX 权威语义与实时唯一性计数（旧文档已销毁）——故用 JS
     * 侧 role/name，且 role 标记为待生成期复核（{@code roleHits=UNVERIFIED}）；这在导航场景是可接受的
     * 降级，总比丢掉整个元素强。
     *
     * @param info      点击 payload 的 {@code info}（self facts 平铺 Map）
     * @param preClick  捕获阶段 name/text 快照（修名用）
     * @param framePath 点击时记录的 frame 路径（导航后仍能用于回放产物）
     * @return 构造出的条目；info 无效返回 null
     */
    public CodegenEntry extractFromClickInfo(Map<String, Object> info, PreClickSnapshot preClick,
                                             List<Integer> framePath) {
        if (info == null || info.isEmpty()) return null;
        try {
            // info 是 self facts 的平铺 Map；CodegenFacts.fromJson 期望 {self:{...}, ancestors:[...]}。
            JsonObject selfJson = new Gson().toJsonTree(info).getAsJsonObject();
            JsonObject wrapped = new JsonObject();
            wrapped.add("self", selfJson);
            // 点击快照可能带「这是一组元素」的提示（集合项：option/listitem/row/tab…）。
            // 必须原样转交：导航后无法再采一次，丢了它就只能把组内每一项写成脆弱的单元素选择器。
            Object listRaw = info.get("list");
            if (listRaw != null) wrapped.add("list", new Gson().toJsonTree(listRaw));
            CodegenFacts facts = CodegenFacts.fromJson(wrapped);
            if (facts == null || facts.self == null) return null;

            // 名字归一：无 AX 语义可用，JS facts 兼作 ax/js 两侧；preClick 快照仍可还原点击前文案。
            CodegenFacts.Fact namedSelf = resolvePickedName(facts.self, facts.self, preClick);
            CodegenFacts scoredFacts = new CodegenFacts(namedSelf, facts.ancestors, facts.robustXpaths, facts.list);

            // 导航后旧文档已销毁：计数必然 0，仅用于让 scorer 正常产出候选（matchCount 不代表当前命中）。
            LocatorCounter noop = sel -> 0;
            CodegenScorer.ScoredLocator scored = CodegenScorer.score(scoredFacts, noop, !nls.enabled());
            CodegenFacts.Fact self = scoredFacts.self;

            String role = self.role;
            String name = self.name;
            // NLS 反查（data-i18n / 后代 key）：与常规路径同一逻辑，导航不影响（读的是点击时快照的 attrs）。
            // 定位键必须解析成实测可访问名（见 NlsReverseLookup#locatorKey）：子串反查只适合命名，
            // 用作 key 会把 "Close tooltip" 写成通用词条，运行期整串匹配落到 0 命中或另一个同名控件。
            String dataI18n = (self.attrs != null) ? self.attrs.get("data-i18n") : null;
            String nlsKey = nls.locatorKey(name, dataI18n, descendantI18nKey(self.childAnchors));

            // 集合项（option/listitem/row/tab…）在点击瞬间已由注入脚本算好「整组定位器 + 组内下标」：
            // 导航后无法重采，但这份提示是在旧 DOM 仍存活时校验过的（容器唯一 + 成员数 + 目标下标），
            // 因此可直接落成 PageElementList + get(index)，而不是给组内每一项硬凑单元素选择器。
            CodegenFacts.ListHint listHint = (scoredFacts.list != null && scoredFacts.list.usable())
                    ? scoredFacts.list : null;

            String css = listHint != null ? listHint.selector() : recoveredCss(info, scored, !nls.enabled());
            int index = listHint != null ? listHint.index() : self.nth;
            String sigKey = role + "|" + (name == null ? "" : name) + "#" + index;
            // P1-03：点击 payload 的 Integer 帧序号链不能丢。导航后旧 DOM 已销毁，无法再读 iframe 的
            // 稳定属性，但序号可映射成 iframe:nth-of-type(n) 作为 frameLocator 链——比写死主帧强：
            // 主 frame 上的同名 CSS 会命中错误元素，穿透链至少保留了「当时点在 iframe 里」这一事实。
            List<String> entryFramePath = frameSelectorsOf(framePath);
            boolean inFrame = !entryFramePath.isEmpty();
            if (inFrame && "html".equals(css)) css = "body";
            // 自动成组的条目不参与 role 策略：getByRole(role, name) 命中的是「某一个选项」，
            // 而 PageElementList 需要「命中整组」的定位器，两者语义冲突（与常规路径同口径）。
            boolean roleLocatable = scored.roleLocatable && !inFrame && listHint == null;
            String strategy = roleLocatable
                    ? ((nlsKey != null && !nlsKey.isEmpty()) ? LocatorStrategy.ROLE_WITH_NAME : LocatorStrategy.ROLE)
                    : LocatorStrategy.CSS;
            String selector = listHint != null ? css : buildSelector(role, name, nlsKey);
            // 导航恢复路径拿不到任何真实计数（旧文档已销毁），必须标「不可判定」而不是沿用打分阶段的 0：
            // 生成侧据此补 REVIEW，而不是把一条从未校验过的选择器当成已验证的唯一命中。
            // 唯一的例外是组提示：它的 count/index 是点击瞬间在活 DOM 里实测出来的，可直接采信。
            int matchCount = listHint != null ? listHint.count() : CodegenEntry.ROLE_HITS_UNDETERMINABLE;
            int roleHits = roleLocatable
                    ? CodegenEntry.ROLE_HITS_UNVERIFIED : CodegenEntry.ROLE_HITS_NOT_APPLICABLE;
            List<String> shadowHosts = self.shadowHosts == null ? List.of() : self.shadowHosts;
            String scopedCss = CdpJson.stringField(selfJson, "scopedCssSelector");

            CodegenEntry entry = applyNameHint(
                    new CodegenEntry(sigKey, role, name, strategy, scored.score, selector, css,
                            nlsKey, index, entryFramePath, shadowHosts,
                            matchCount, self.tag, self.checked, roleHits, listHint != null, false, scopedCss),
                    deriveNameHint(scoredFacts))
                    .withDynamicScopeCss(deriveRelationScopeCss(selector));
            log.info("[codegen][cdp] recovered nav element from pre-click facts: role={} name='{}' nlsKey={} "
                            + "strategy={} selector='{}' autoList={} index={} (old DOM already navigated away)",
                    role, name, nlsKey, strategy, selector, listHint != null, index);
            return entry;
        } catch (Exception e) {
            log.warn("[codegen][cdp] extractFromClickInfo failed: {}", e.toString(), e);
            return null;
        }
    }

    /**
     * 导航恢复路径的 CSS：<b>优先用点击时刻真正解析到元素的那条选择器</b>。
     *
     * <p>旧文档已销毁，打分用的计数器只能返回 0（{@code noop}），于是 {@code uniqueCss} 退化成
     * 「分数最高的一条候选」——<b>从未做过唯一性校验</b>。现场事故（2026-11-27）：语言下拉的
     * “中文(简体)”选项走了恢复路径，产出 {@code [id^="dropdown-list-"]}，而该前缀同时命中触发器与
     * 3 个选项（回放命中 4 个元素）；点击时刻真正命中的 {@code li:has(span[lang="zh-cn…"])} 被丢掉了。
     *
     * <p>调用顺序上，<b>集合项先用点击快照里的组提示</b>（{@link CodegenFacts.ListHint}：整组定位器 +
     * 组内下标，点击瞬间在活 DOM 里校验过），本方法只在「不是集合项」时兜底。只给组内某一项硬凑
     * 单元素选择器，正是把「同前缀 4 个元素」这类页面写成脆定位器的根因。
     *
     * @param info   点击 payload（{@code cssSelector} 为录制侧算出并实际用于解析元素的选择器）
     * @param scored 打分结果（兜底；其 {@code uniqueCss} 未经验证）
     */
    private static String recoveredCss(Map<String, Object> info, CodegenScorer.ScoredLocator scored,
                                       boolean textAttributesAllowed) {
        String clickCss = clickCssOf(info, textAttributesAllowed);
        if (clickCss != null) return clickCss;
        String fallback = (scored == null) ? null : scored.uniqueCss;
        // 打分结果在这条路径上从未校验过（旧文档已销毁，计数器恒 0）：只接受结构上站得住的选择器，
        // 否则宁可返回 html 占位（生成侧会补 REVIEW），也不写一条注定失效的死定位器。
        if (CodegenScorer.isReusableCss(fallback, textAttributesAllowed)) return fallback;
        return "html";
    }

    /**
     * 点击时刻用于解析元素的选择器；非 CSS（XPath）/ 占位形态 / 结构上必然失效的形态返回 {@code null}。
     *
     * <p>{@link CodegenScorer#isReusableCss} 负责剔除「当时能解析、下次渲染必失效」的四类选择器
     * （畸形串、生成型 id/class、图标 testid、多语言下的文案属性）。
     */
    private static String clickCssOf(Map<String, Object> info, boolean textAttributesAllowed) {
        Object raw = info == null ? null : info.get("cssSelector");
        if (!(raw instanceof String)) return null;
        String css = ((String) raw).trim();
        if (css.isEmpty() || css.length() > MAX_CLICK_CSS_LENGTH) return null;
        return CodegenScorer.isReusableCss(css, textAttributesAllowed) ? css : null;
    }

    /** 点击侧选择器的长度上限：正常 CSS 远小于此，超长只可能是畸形串。 */
    private static final int MAX_CLICK_CSS_LENGTH = 1000;

    /** 把注入侧 outer→inner 的 iframe 序号链映射成 frameLocator 选择器链（空/无效序号直接跳过）。 */
    private static List<String> frameSelectorsOf(List<Integer> framePath) {
        if (framePath == null || framePath.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(framePath.size());
        for (Integer idx : framePath) {
            if (idx == null || idx < 0) continue;
            out.add("iframe:nth-of-type(" + (idx + 1) + ")");
        }
        return out;
    }

    /**
     * 生成字段命名提示：短 NLS/自身属性优先；长文本按「所属上下文 + 文本角色」命名。
     *
     * <p>长文本不再一律叫 notice：tooltip 文案用所属字段 + tooltip text；表单内说明用所属字段 + hint text；
     * 通知/提示条用最近区块标题 + notice；其它介绍性正文用开头关键词 + description。
     *
     * <p>祖先一律从最近向外找，避免 header 的 `header_business=Business` 抢在 form-group 的
     * Principal Account Number 前面（历史 businessLabel / businessTooltipText 的根因）。
     */
    private NameHint deriveNameHint(CodegenFacts facts) {
        if (facts == null || facts.self == null) return null;
        TextHintKind kind = classifyTextHint(facts);
        boolean longSelf = isLongSelfNls(facts.self);
        // 文本角色后缀只给非交互元素：交互控件最终由 kindSuffix 追加 Btn/Input/Radio/Checkbox，
        // 再叠一层 "hint text" / "notice" 会产出 xxxHintTextBtn 这类双语义名。
        boolean textRoleSuffix = !isInteractiveControl(facts);

        // tooltip 关闭按钮的 AX 名常是 "Close tooltip"：它和提示正文/触发图标一样属于所属字段，
        // 不能因为没被判成 TOOLTIP 就直接退到最近的区块标题。
        boolean tooltipOwner = kind == TextHintKind.TOOLTIP || isTooltipClose(facts);
        if (tooltipOwner) {
            String owner = findFieldContextHint(facts, false);
            if (isUsableHint(owner)) {
                return nameHint(decorateHint(owner, facts), "field-context", TextHintKind.TOOLTIP);
            }
            // 只有页面级区块标题时，宁可不提供语义名：否则会生成 businessTooltipText
            // 这类看起来像业务字段、实际只是 header 文案的名字。
            return null;
        } else if (longSelf && kind == TextHintKind.NOTICE) {
            String section = findContextHint(facts);
            if (isUsableHint(section)) {
                return nameHint(textRoleSuffix ? section + " notice" : section, "context", kind);
            }
        } else if (kind == TextHintKind.FIELD_HELP) {
            String field = findFieldContextHint(facts);
            if (isUsableHint(field)) {
                // 字段上下文自身已带 hint（如 #newPasswordHint）时不再叠加 " hint text"，
                // 否则产物变成 newPasswordHintHintText。
                boolean needsSuffix = textRoleSuffix && !field.toLowerCase(Locale.ROOT).contains("hint");
                return nameHint(needsSuffix ? field + " hint text" : field, "field-context", kind);
            }
        } else if (longSelf && kind == TextHintKind.DESCRIPTION) {
            String lead = shortSelfNls(facts.self);
            if (isUsableHint(lead)) {
                return nameHint(textRoleSuffix ? lead + " description" : lead, "self-nls", kind);
            }
        }

        String selfHint = hintFromSelf(facts.self, true);
        if (isUsableHint(selfHint) && kind != TextHintKind.TOOLTIP) {
            // 词典文案（data-i18n）只说「这个控件叫什么」，容器标题才说「在哪个区域」。
            // 只留任一半都会让同一区域里的多个控件（Continue / Cancel / Close）重名，最终只能靠序号区分；
            // 故短文案控件在有明确边界容器时取「容器标题 + 控件文案」。
            String container = kind == TextHintKind.NONE && isNlsSelfHint(facts.self, selfHint)
                    ? findContainerTitleHint(facts) : null;
            if (isUsableHint(container)) {
                String merged = mergeContainerContext(container, selfHint);
                // 合并后超过 6 词会被规划侧整体丢弃（usableHintBase 的词数界线）：宁可保留控件文案本身。
                merged = withPartWord(merged, facts.self);
                if (semanticTokens(merged).size() <= 6) {
                    return nameHint(decorateHint(merged, facts), "container", kind);
                }
            }
            return nameHint(decorateHint(withPartWord(selfHint, facts.self), facts), "self", kind);
        }
        String context = findContextHint(facts);
        if (isUsableHint(context)) return nameHint(decorateHint(context, facts), "context", kind);
        // TOOLTIP 的自身文案描述的是提示气泡，不是字段；没有所属字段时宁可不命名。
        if (kind == TextHintKind.TOOLTIP) return null;
        return isUsableHint(selfHint) ? nameHint(decorateHint(selfHint, facts), "self", kind) : null;
    }

    /** 自身提示是否来自词典文案（只有这种才需要容器标题补足「区域」语义）。 */
    private boolean isNlsSelfHint(CodegenFacts.Fact self, String selfHint) {
        String fromNls = nlsHint(attr(self, "data-i18n"), true);
        return fromNls != null && fromNls.equals(selfHint);
    }

    /** 词条 key 尾部的「部件词」：它说明这是弹窗/区块的哪一部分，而词条文案常常只有标题本身。 */
    private static final Set<String> PART_WORDS = Set.of("title", "subtitle", "message");

    /**
     * 把词条 key 的部件词补进提示：{@code data-i18n="forgot_username_title"} 的文案是
     * {@code Forgot username}，{@code title} 只存在于 key 里；不补就会得到与弹窗、与触发按钮同基名的
     * {@code forgotUsername}，读产物的人分不清它是弹窗标题还是弹窗本身。
     *
     * <p>只在该元素确实用这个词条（文案与词条文案等价）、key 未被借用（见规划侧
     * {@code semanticNlsKeyBase} 的自证规则）且文案里还没有该词时补；只影响命名提示，不参与定位。
     */
    private String withPartWord(String hint, CodegenFacts.Fact self) {
        if (!isUsableHint(hint) || self == null || isLongSelfNls(self)) return hint;
        String key = attr(self, "data-i18n");
        if (key == null || key.isBlank() || !isNlsSelfHint(self, hint)) return hint;
        List<String> tokens = semanticTokens(key);
        if (tokens.isEmpty()) return hint;
        String part = tokens.get(tokens.size() - 1);
        if (!PART_WORDS.contains(part) || semanticTokens(hint).contains(part)) return hint;
        return hint + ' ' + part;
    }

    /**
     * 容器标题 + 控件文案：{@code "Forgot username"} + {@code "Close"} → {@code "Forgot username Close"}。
     *
     * <p>不是用标题覆盖文案：覆盖会得到只有区域、没有动作的名字（{@code forgotUsernameBtn}），
     * 同区域多个按钮又退回序号；拼起来才是「哪个区域的哪个动作」。
     * 二者互相包含（标题本身就是控件名，或反之）时不重复。
     */
    private static String mergeContainerContext(String container, String self) {
        String c = container == null ? "" : container.trim();
        String s = self == null ? "" : self.trim();
        if (c.isEmpty()) return s;
        if (s.isEmpty()) return c;
        String cl = c.toLowerCase(Locale.ROOT);
        String sl = s.toLowerCase(Locale.ROOT);
        if (cl.equals(sl) || cl.contains(sl)) return c;
        if (sl.contains(cl)) return s;
        return c + " " + s;
    }

    /** 有边界容器的 class / 角色 token：它们的标题才是「附近语义」，页面 header / 面包屑不算。 */
    private static final Set<String> CONTAINER_TOKENS = Set.of(
            "dialog", "modal", "popover", "drawer", "sheet", "overlay");

    /**
     * 只在有边界的容器里取标题（弹窗 / 抽屉 / 覆盖层）：页面级 header 的文案若被当成区域语义，
     * 会产出 {@code businessTooltipText} 这类看着像业务字段、实际只是页面标题的名字（见 tooltip 分支注释）。
     */
    private String findContainerTitleHint(CodegenFacts facts) {
        if (facts.ancestors == null) return null;
        for (CodegenFacts.Fact a : facts.ancestors) {
            if (!isBoundedContainer(a)) continue;
            String hint = hintFromFact(a);
            if (isUsableHint(hint)) return hint;
        }
        return null;
    }

    /** 弹窗/抽屉类容器判定：AX 角色优先，其次 {@code <dialog>} 与容器类名 token。 */
    private static boolean isBoundedContainer(CodegenFacts.Fact f) {
        if (f == null) return false;
        String role = f.role == null ? "" : f.role.toLowerCase(Locale.ROOT);
        if (role.equals("dialog") || role.equals("alertdialog")) return true;
        if (f.tag != null && f.tag.equalsIgnoreCase("dialog")) return true;
        for (String token : semanticTokens(f.className)) {
            if (CONTAINER_TOKENS.contains(token)) return true;
        }
        return false;
    }

    /** 元素自身提示：NLS 可见文案 > label > aria-label/title > id/name。 */
    private String hintFromSelf(CodegenFacts.Fact self, boolean allowLongNls) {
        String key = attr(self, "data-i18n");
        String fromNls = nlsHint(key, allowLongNls);
        if (fromNls != null) return fromNls;
        return firstNonBlank(self.label, attr(self, "aria-label"), attr(self, "title"),
                self.id, self.nameAttr);
    }

    private String hintFromFact(CodegenFacts.Fact f) {
        if (f == null) return null;
        // 先认 label[for] / id，再认祖先里的短 NLS 标题；最后是自身语义属性。
        String forHint = hintFromForAnchors(f.childAnchors);
        if (forHint != null) return forHint;
        String childNls = hintFromNlsAnchors(f.childAnchors);
        if (childNls != null) return childNls;
        String ownNls = nlsHint(attr(f, "data-i18n"), false);
        if (ownNls != null) return ownNls;
        return firstNonBlank(f.label, attr(f, "aria-label"), attr(f, "title"), f.id, f.nameAttr);
    }

    /** 最近祖先优先的上下文提示。 */
    private String findContextHint(CodegenFacts facts) {
        if (facts.ancestors == null) return null;
        // ancestorChain 是「从近到远」输出的；必须从 0 开始扫，否则页面 header 的
        // "HSBC HK Business Express" 会压过紧邻的 #newPasswordHint。
        for (int i = 0; i < facts.ancestors.size(); i++) {
            String hint = hintFromFact(facts.ancestors.get(i));
            if (isUsableHint(hint)) return hint;
        }
        return null;
    }

    /** 找所属业务控件：label[for] / input id / name 比说明文案更可靠。 */
    private String findFieldContextHint(CodegenFacts facts) {
        return findFieldContextHint(facts, true);
    }

    /** allowContextFallback=false 时只认字段锚点；tooltip 不能用页面级区块标题冒充所属字段。 */
    private String findFieldContextHint(CodegenFacts facts, boolean allowContextFallback) {
        if (facts.ancestors == null) return null;
        for (int i = 0; i < facts.ancestors.size(); i++) {
            CodegenFacts.Fact a = facts.ancestors.get(i);
            if (a == null) continue;
            String hint = firstNonBlank(hintFromForAnchors(a.childAnchors),
                    hintFromControlAnchors(a.childAnchors),
                    hintFromNlsAnchors(a.childAnchors));
            if (isUsableHint(hint)) return hint;
        }
        return allowContextFallback ? findContextHint(facts) : null;
    }

    private String hintFromForAnchors(List<String> anchors) {
        if (anchors == null) return null;
        for (String anchor : anchors) {
            if (anchor == null || anchor.isBlank()) continue;
            String forId = matchGroup(ANCHOR_LABEL_FOR, anchor);
            if (forId != null && !forId.isBlank()) return forId.trim();
        }
        return null;
    }

    private String hintFromNlsAnchors(List<String> anchors) {
        if (anchors == null) return null;
        for (String anchor : anchors) {
            if (anchor == null || anchor.isBlank()) continue;
            String hint = nlsHint(matchGroup(ANCHOR_NLS_KEY, anchor), false);
            if (hint != null) return hint;
        }
        return null;
    }

    /** 字段容器里的 input id / name / 可读属性比页面区块标题更贴近 tooltip 所属字段。 */
    private String hintFromControlAnchors(List<String> anchors) {
        if (anchors == null) return null;
        for (String anchor : anchors) {
            if (anchor == null || anchor.isBlank()) continue;
            String byId = matchGroup(ANCHOR_ID, anchor);
            if (byId != null && isSemanticFieldAnchor(byId)) return byId;
            String byAttr = matchGroup(ANCHOR_FIELD_ATTR, anchor);
            if (byAttr != null && isSemanticFieldAnchor(byAttr)) return byAttr;
        }
        return null;
    }

    private static boolean isSemanticFieldAnchor(String value) {
        if (value == null || value.isBlank()) return false;
        String lower = value.trim().toLowerCase(Locale.ROOT);
        // 框架自增 id / 组件运行时 id 每次渲染都会变，不能写进字段名。
        if (lower.matches("(el|field|item|row|col|idx|mat-input|r)[-_]?\\d+")
                || lower.startsWith(":r") || lower.startsWith("css-")) return false;
        boolean semantic = false;
        for (String token : semanticTokens(value)) {
            if (token.matches("\\d+") || GENERIC_FIELD_ANCHOR_TOKENS.contains(token)) {
                continue;
            }
            semantic = true;
        }
        return semantic;
    }

    private static final Set<String> GENERIC_FIELD_ANCHOR_TOKENS = Set.of(
            "tooltip", "popover", "trigger", "close", "dismiss", "hide", "open", "icon",
            "button", "btn", "link", "click", "here", "information", "info", "notice",
            "alert", "hint", "text", "control",
            "form", "input", "field", "textbox", "radio", "checkbox", "select",
            "element", "generic", "other", "nls", "item", "default", "wrapper", "container",
            "page", "header", "label");

    private boolean isLongSelfNls(CodegenFacts.Fact self) {
        String visible = nls.visible(attr(self, "data-i18n"));
        return visible != null && visible.trim().length() > 80;
    }

    private String shortSelfNls(CodegenFacts.Fact self) {
        return shortSemanticHint(nls.visible(attr(self, "data-i18n")));
    }

    private TextHintKind classifyTextHint(CodegenFacts facts) {
        if (isTooltipBody(facts) || isTooltipTrigger(facts)) return TextHintKind.TOOLTIP;
        if (containsClassTokenAny(facts, "notification", "notifications", "alert", "information")) {
            return TextHintKind.NOTICE;
        }
        if (containsClassTokenAny(facts, "form-group", "main-sub-title", "help-block")) {
            return TextHintKind.FIELD_HELP;
        }
        if (isLongSelfNls(facts.self)) return TextHintKind.DESCRIPTION;
        return TextHintKind.NONE;
    }

    private static boolean containsClassTokenAny(CodegenFacts facts, String... tokens) {
        if (facts == null || facts.self == null) return false;
        for (String token : tokens) {
            if (containsClassToken(facts.self.className, token)) return true;
        }
        if (facts.ancestors == null) return false;
        for (CodegenFacts.Fact a : facts.ancestors) {
            if (a == null) continue;
            for (String token : tokens) {
                if (containsClassToken(a.className, token)) return true;
            }
        }
        return false;
    }

    /** 长文本字段的命名角色；只影响 Java 变量名后缀。 */
    private enum TextHintKind { TOOLTIP, NOTICE, FIELD_HELP, DESCRIPTION, NONE }

    /** 命名提示及其来源/文本角色；后续规划与面板排查都读这一份结构。 */
    private record NameHint(String text, String source, String role) {}

    private static NameHint nameHint(String text, String source, TextHintKind kind) {
        if (text == null || text.isBlank()) return null;
        String role = switch (kind) {
            case TOOLTIP -> "tooltip";
            case NOTICE -> "notice";
            case FIELD_HELP -> "field-help";
            case DESCRIPTION -> "description";
            case NONE -> "context";
        };
        return new NameHint(text, source, role);
    }

    private static CodegenEntry applyNameHint(CodegenEntry entry, NameHint hint) {
        return hint == null ? entry : entry.withNameHint(hint.text(), hint.source(), hint.role());
    }

    /** 这些控件已有 Btn/Input/Radio/Checkbox/Label 等种类后缀，不再叠文本角色后缀。 */
    private static final Set<String> CONTROL_ROLES_FOR_NAME_SUFFIX = Set.of(
            "button", "link", "radio", "checkbox", "switch", "label",
            "textbox", "searchbox", "spinbutton", "combobox", "listbox");
    /** role 缺失时按标签兜底，避免 role=generic 的 <button> 得到 xxxNoticeBtn。 */
    private static final Set<String> CONTROL_TAGS_FOR_NAME_SUFFIX = Set.of(
            "button", "a", "input", "select", "textarea", "label");

    private static boolean isInteractiveControl(CodegenFacts facts) {
        if (facts == null || facts.self == null) return false;
        String role = facts.self.role == null ? "" : facts.self.role.toLowerCase(Locale.ROOT);
        String tag = facts.self.tag == null ? "" : facts.self.tag.toLowerCase(Locale.ROOT);
        return CONTROL_ROLES_FOR_NAME_SUFFIX.contains(role) || CONTROL_TAGS_FOR_NAME_SUFFIX.contains(tag);
    }

    private String nlsHint(String key, boolean allowLong) {
        if (key == null || key.isBlank()) return null;
        String visible = nls.visible(key);
        if (visible == null || visible.isBlank()) return null;
        if (visible.trim().length() > 80) {
            if (!allowLong) return null;
            String shortHint = shortSemanticHint(visible);
            return shortHint == null ? null : shortHint + " notice";
        }
        return shortSemanticHint(visible);
    }

    /** 把长文案压成 6 个词以内的语义线索；用于字段名，不用于定位。 */
    static String shortSemanticHint(String text) {
        if (text == null || text.isBlank()) return null;
        String flat = text.replaceAll("<br\\s*/?>", " ")
                .replaceAll("\\s+", " ").trim();
        flat = flat.replaceFirst("^\\d+[.)]\\s*", "");
        int cut = flat.length();
        for (String marker : new String[]{".", ";", ":", "(", " - "}) {
            int idx = flat.indexOf(marker);
            if (idx > 3 && idx < cut) cut = idx;
        }
        String[] words = flat.substring(0, cut).trim().split("\\s+");
        int limit = Math.min(6, words.length);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (out.length() > 0) out.append(' ');
            out.append(words[i]);
        }
        String s = out.toString().replaceAll("[^A-Za-z0-9 ]", "").trim();
        return s.isEmpty() ? null : s;
    }

    private static boolean isUsableHint(String hint) {
        if (hint == null || hint.isBlank()) return false;
        if (hint.trim().matches("[\\d\\W]+")) return false;
        // 全是控件种类词/提示角色词的短提示没有业务语义；按 token 类别判断，不枚举具体短语。
        for (String token : semanticTokens(hint)) {
            if (!GENERIC_HINT_TOKENS.contains(token) && !token.matches("\\d+")) return true;
        }
        return false;
    }

    private static final Set<String> GENERIC_HINT_TOKENS = Set.of(
            "tooltip", "popover", "trigger", "close", "dismiss", "hide", "open", "icon",
            "button", "btn", "link", "click", "here", "information", "info", "notice",
            "alert", "hint", "text", "control");

    /** 把空格/连字符/camelCase 统一切成语义 token，供通用词判定复用。 */
    private static List<String> semanticTokens(String text) {
        if (text == null || text.isBlank()) return List.of();
        String spaced = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        List<String> out = new ArrayList<>();
        for (String token : spaced.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.isEmpty()) continue;
            token = token.replaceFirst("\\d+$", "");
            if (!token.isEmpty()) out.add(token);
        }
        return out;
    }

    private static String decorateHint(String hint, CodegenFacts facts) {
        if (hint == null) return null;
        if (isInteractiveControl(facts)) return hint;
        String lower = hint.toLowerCase(Locale.ROOT);
        if (isTooltipBody(facts) && !lower.endsWith("tooltip text")) {
            return hint + " tooltip text";
        }
        if (isTooltipTrigger(facts) && !lower.contains("tooltip")) {
            return hint + " tooltip";
        }
        return hint;
    }

    private static boolean isTooltipBody(CodegenFacts facts) {
        String role = facts.self.role == null ? "" : facts.self.role.toLowerCase(Locale.ROOT);
        if ("button".equals(role) || "link".equals(role)) return false;
        if (semanticTokens(facts.self.className).contains("tooltip")) return true;
        if (facts.ancestors == null) return false;
        for (CodegenFacts.Fact a : facts.ancestors) {
            if (a != null && semanticTokens(a.className).contains("tooltip")) return true;
        }
        return false;
    }

    private static boolean isTooltipTrigger(CodegenFacts facts) {
        List<String> tokens = tooltipSelfTokens(facts);
        if (!tokens.contains("tooltip") || isTooltipCloseTokens(tokens)) return false;
        return tokens.contains("popover") || tokens.contains("trigger") || tokens.contains("icon")
                || tokens.size() == 1;
    }

    private static boolean isTooltipClose(CodegenFacts facts) {
        return isTooltipCloseTokens(tooltipSelfTokens(facts));
    }

    private static boolean isTooltipCloseTokens(List<String> tokens) {
        return tokens.contains("tooltip")
                && (tokens.contains("close") || tokens.contains("dismiss") || tokens.contains("hide"));
    }

    /** 触发/关闭角色按 class + aria-label + title + label + AX name 的 token 组合判定，不绑定单个类名。 */
    private static List<String> tooltipSelfTokens(CodegenFacts facts) {
        if (facts == null || facts.self == null) return List.of();
        CodegenFacts.Fact self = facts.self;
        return semanticTokens(String.join(" ",
                nullToEmpty(self.className), nullToEmpty(attr(self, "aria-label")),
                nullToEmpty(attr(self, "title")), nullToEmpty(self.label), nullToEmpty(self.name)));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static boolean containsClassToken(String className, String token) {
        if (className == null || token == null) return false;
        for (String cls : className.split("[\\s,]+")) {
            if (token.equalsIgnoreCase(cls)) return true;
        }
        return false;
    }

    private static String attr(CodegenFacts.Fact f, String key) {
        return f == null || f.attrs == null ? null : f.attrs.get(key);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String matchGroup(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 记录已被 scorer 以 {@code count==1} 验证过的「关系作用域」CSS。
     *
     * <p>这里不识别 show-/active 等具体值，也不生成新选择器；只判断最终 CSS 是否确实借用了
     * 父/子/兄弟关系（{@code :has(>)} / {@code :has(+)} / {@code :has(~)} / 关系前缀），
     * 供字段规划按「同语义 + 同结构锚点」合并互斥显示态元素。
     */
    private static String deriveRelationScopeCss(String uniqueCss) {
        if (uniqueCss == null || uniqueCss.isBlank()) return null;
        String lower = uniqueCss.toLowerCase(Locale.ROOT);
        boolean relationScope = lower.contains(":has(> ") || lower.contains(":has(+ ")
                || lower.contains(":has(~ ") || lower.contains("[class*=")
                || lower.contains(" > ");
        return relationScope ? uniqueCss : null;
    }

    /**
     * 抽取主流程。
     *
     * @param backendNodeId 目标元素
     * @param frameIdHint   元素所属 frameId（定位阶段给出）；{@code null} 表示未知
     * @param scopeHint     元素相对 frame 树的归属（定位阶段给出）；{@link ElementRef.FrameScope#UNKNOWN}
     *                      表示未知，此时自行读一次 frame 树判定（与引入 scope 之前的行为一致）
     * @param objectIdHint  定位阶段顺带得到的元素 {@code RemoteObject} id（加速提示）；{@code null} 表示未知。
     *                      该 id 随执行上下文销毁而失效，故只当提示：不可用时回退 {@code DOM.resolveNode}，
     *                      语义与不传完全一致（多一次往返，绝不失败）
     * @param framesHint    定位阶段顺带产出的 frame 树快照（主 frame id + parent 映射）；非 {@code null}
     *                      时抽取阶段直接复用，避免为生成穿透路径二次读取 {@code Page.getFrameTree}
     * @param preClick      点击捕获阶段的元素快照（见 {@link PreClickSnapshot}）；{@code null} 表示无证据
     * @return 抽取结果；任一环节失败返回 {@code null}（调用方按"未拾取"处理，绝不产出半成品）
     */
    public CodegenEntry extract(long backendNodeId, String frameIdHint, ElementRef.FrameScope scopeHint,
                                String objectIdHint, Frames framesHint, PreClickSnapshot preClick) {
        long startedNanos = FrameworkClock.nanoTime();
        String objectId = objectIdHint;
        try {
            JsonObject info = null;
            long afterResolve = startedNanos;
            if (objectId != null && !objectId.isEmpty()) {
                // 直传：定位阶段已经把元素做成了 RemoteObject，省掉一次 DOM.resolveNode。
                info = infoOf(objectId);
                afterResolve = FrameworkClock.nanoTime();
                if (info == null) {
                    log.debug("[codegen][cdp] objectId {} unusable (context destroyed?) - falling back to "
                            + "DOM.resolveNode", objectId);
                    objectId = null;
                }
            }
            if (objectId == null || objectId.isEmpty()) {
                JsonObject object = CdpJson.objectField(
                        sender.send("DOM.resolveNode", Map.of("backendNodeId", backendNodeId)), "object");
                if (object == null || !object.has("objectId")) return null;
                objectId = object.get("objectId").getAsString();
                info = infoOf(objectId);
                afterResolve = FrameworkClock.nanoTime();
            }
            if (info == null) return null;

            CodegenFacts facts = CodegenFacts.fromJson(info);
            if (facts == null || facts.self == null) return null;
            long afterFacts = FrameworkClock.nanoTime();

            // AX 权威语义：与 Playwright getByRole 同源。页面侧 roleOf 只是标签推断（label/div/span 会落到
            // AriaRole 里不存在或无语义的角色，最终只能生成又长又脆的结构 CSS）；AX 给出的才是浏览器实际
            // 暴露给辅助技术的 role（radio/link/textbox/...）与可访问名。
            CodegenFacts.Fact axSelf = withAxSemantics(facts.self, axSemantics(objectId));
            // 名字收窄（有证据才动，规则见 PickNamePolicy）：
            //   ① 状态播报区（aria-live）文本混进 AX 名 ⇒ 取稳定标签（"Loading, please wait. Continue" → "Continue"）；
            //   ② 点击改写了元素自身文案（按钮变 loading）⇒ 用捕获阶段的名字还原（否则产物与字段名都变成 loading）。
            // 必须早于打分/NLS 反查/字段命名：它们全部消费 name。
            CodegenFacts.Fact namedSelf = resolvePickedName(axSelf, facts.self, preClick);
            if (!Objects.equals(namedSelf.name, axSelf.name)) {
                log.info("[codegen][cdp] picked name normalized for role={}: '{}' -> '{}' "
                                + "(statusText='{}', preClickName='{}')",
                        namedSelf.role, axSelf.name, namedSelf.name, facts.self.statusText,
                        preClick == null ? null : preClick.name());
            }
            CodegenFacts scoredFacts = new CodegenFacts(namedSelf, facts.ancestors, facts.robustXpaths, facts.list);
            long afterAx = FrameworkClock.nanoTime();

            // frame 归属：主 frame 元素不必读 frame 树（定位阶段已告知），子 frame 元素才需要为穿透路径读一次。
            // 必须早于计数：唯一性计数要绑定元素自身作用域（frame + shadow 链），否则 iframe 内元素恒 0 命中。
            // 定位阶段顺带带出的 frame 树快照优先复用（避免二次读取同一棵 frame 树），缺失时再按需自读。
            Frames frames = (scopeHint == ElementRef.FrameScope.MAIN)
                    ? null : (framesHint != null ? framesHint : loadFramesSafely());
            String frameId = (frameIdHint != null) ? frameIdHint : frameIdOfNode(backendNodeId);
            ElementRef.FrameScope scope = resolveScope(scopeHint, frames, frameId);
            boolean inSubFrame = scope == ElementRef.FrameScope.SUB;

            // 多语言环境（配置了 nls 包）禁用文案属性定位：placeholder/alt/title 随语言变化，
            // 用它们生成的 @Element 换个语言就跑不通。此时只能用 testid/id/name/class/结构/XPath。
            // 计数绑定元素作用域：实现方可按 frame/shadow 计数并合并候选计数（页级计数只看主 frame）。
            CountingCounter counting = new CountingCounter(
                    counter.forFrame(frameId, facts.self.shadowHosts));
            CodegenScorer.ScoredLocator scored = CodegenScorer.score(scoredFacts, counting, !nls.enabled());
            long afterScore = FrameworkClock.nanoTime();
            CodegenFacts.Fact self = scoredFacts.self;

            String role = self.role;
            String name = self.name;
            // 容器根（document / RootWebArea / <html> / <body>）不是真实交互目标：命中它们，实际是点了
            // 页面背景或弹窗遮罩，生成出来的条目既无意义又会污染 Elements 面板，且其聚合出的整页文案还会触发
            // 巨名 / 伪 NLS 键（见 NlsReverseLookup.MAX_REVERSE_NAME 与 CodegenFieldPlanner.MAX_NAME_IDENTIFIER）。
            // 直接判为无效拾取：调用方据此跳过条目、动作（若此前未被拾取）一并忽略，背景点击不污染产物。
            if (isContainerRoot(self)) {
                log.info("[codegen][cdp] rejected container-root pick role='{}' tag='{}' - "
                                + "not a real interaction target (background/backdrop), entry skipped",
                        self.role, self.tag);
                return null;
            }
            // 优先用元素自身 data-i18n（字面即 key，最精确、消歧多 key 同值）；否则按可见文案反查。
            // 反查/后代 key 只有在解析出的文案与实测名一致时才可作定位键（见 NlsReverseLookup#locatorKey）：
            // 图标控件（本元素无文案、名字来自 aria-label）很容易被子串反查命中 "Close" 这类通用词条，
            // 产物写成该 key 后运行期整串匹配会落到 0 命中或页面里另一个同名控件。
            String dataI18n = (self.attrs != null) ? self.attrs.get("data-i18n") : null;
            String nlsKey = nls.locatorKey(name, dataI18n, descendantI18nKey(self.childAnchors));
            // 集合项自动成组：目标本身是 ARIA 集合里的一项（如密保问题下拉的 li[role=option]）时，
            // 旧的「多次拾取同一 role|name」成组判据永远不成立（每一项的名字都不同），产物只能退化成
            // 「点中第 5 个选项」的单元素。注入脚本已把「整组定位器 + 组内序号」一并带出，
            // 这里落成 autoList：Page 侧生成 PageElementList，Step 侧用 get(index) 指回用户实际点的那一项。
            CodegenFacts.ListHint listHint = facts.list != null && facts.list.usable() ? facts.list : null;
            // 自动成组时 css 是「命中整组」的定位器（来自注入脚本，相对元素自身文档 / shadow root）。
            String css = listHint != null
                    ? listHint.selector()
                    : (scored.uniqueCss == null || scored.uniqueCss.isEmpty() ? "html" : scored.uniqueCss);
            // 序号语义随成组来源而不同：自动成组 = 用户实际点的那一项在组内的序号；否则沿用同级兄弟位置。
            int index = listHint != null ? listHint.index() : self.nth;
            String sigKey = role + "|" + (name == null ? "" : name) + "#" + index;
            if (listHint != null) {
                log.info("[codegen][cdp] auto list detected: role={} index={} count={} selector='{}'",
                        role, index, listHint.count(), css);
            }

            if (scored.roleLocatable && inSubFrame) {
                log.debug("[codegen][cdp] role verification skipped (element lives in sub frame {}): "
                        + "page-level getByRole only searches the main frame", frameId);
            }

            // role 只作为「候选」给出，拾取阶段不做引擎复核：候选来自浏览器 AX 树，而 getByRole 走 Playwright
            // 自己的 ARIA 实现（roleUtils），边缘元素上两者并不等价（典型：generic 只有显式 role="generic" 才成立）。
            // 一次页级计数在按钮密集的大页面上要 10~90ms，压在点击响应里明显发涩；故改由调用方在任何产物
            // 输出前用 countRoleMatches 复核（1 命中才保留 role，否则 RoleRevision.toCss 回退 CSS）。
            // 子 frame 元素连候选都不给：页级 getByRole 对它们恒 0 命中，role 策略无从校验，直接走穿透 CSS。
            // 自动成组的条目同样不给 role 候选：getByRole(role, name) 命中的是「某一个选项」，
            // 而 PageElementList 需要「命中整组」的定位器，两者语义冲突，只能走整组 CSS。
            boolean roleLocatable = scored.roleLocatable && !inSubFrame && listHint == null;
            if (scored.roleLocatable && !inSubFrame && listHint == null) {
                log.debug("[codegen][cdp] role verification deferred to generation for role={} name='{}'",
                        role, name);
            }
            long afterRole = FrameworkClock.nanoTime();

            String strategy = roleLocatable
                    ? ((nlsKey != null && !nlsKey.isEmpty()) ? LocatorStrategy.ROLE_WITH_NAME : LocatorStrategy.ROLE)
                    : LocatorStrategy.CSS;
            // 自动成组时产物用的是整组 CSS，展示用的 selector 也必须跟着改，否则面板/日志会显示
            // 一条「role=option[name=第 5 项]」的误导信息。
            String selector = listHint != null ? css : buildSelector(role, name, nlsKey);
            // 自动成组的命中数取「整组成员数」（listHint 已在 usable() 里保证 >= 2）：
            // 它既让生成侧走 PageElementList，也让产物注释能说明整组有多大。
            int matchCount = listHint != null ? listHint.count() : scored.matchCount;

            // 可观测性：CSS 候选链最终 0 命中（或计数不可判定）时，运行期会一直等不到元素。
            // 不改变产物（拾取瞬间元素可能只是尚未渲染），但必须留下可检索的告警，
            // 而不是像以前那样把 0 命中当作「唯一」静默采用。
            if (!roleLocatable && matchCount <= 0) {
                log.warn("[codegen][cdp] locator '{}' matched {} element(s) at pick time{} - "
                                + "the generated locator may time out at replay",
                        css, matchCount, inSubFrame ? " (sub frame)" : "");
            }

            // 两个引擎的计数各归各的字段（评审 P0-1）：
            //   · matchCount = CSS 候选链唯一化后的命中数，无论最终策略是什么都如实保留（回退 CSS 时直接用得上）；
            //   · roleHits   = role 引擎还没跑 ⇒ UNVERIFIED；CSS 策略下不适用 ⇒ NOT_APPLICABLE。
            // 生成侧只经 CodegenEntry#effectiveMatchCount() 按「最终策略」取数，
            // 绝不会拿 CSS 计数去判 role 条目的单元素 / 一组语义。
            int roleHits = roleLocatable
                    ? CodegenEntry.ROLE_HITS_UNVERIFIED
                    : CodegenEntry.ROLE_HITS_NOT_APPLICABLE;

            // 跨 frame 穿透：元素若位于（跨源）iframe 内，沿父 frame 上行取每层 <iframe> 宿主选择器
            List<String> framePath = inSubFrame ? resolveFramePath(frames, frameId) : List.of();
            // shadow 宿主链随事实一并带出：CDP 侧按选择器反查时 document.querySelector 不穿透 shadow 边界
            JsonObject selfJson = CdpJson.objectField(info, "self");
            String scopedCss = CdpJson.stringField(selfJson, "scopedCssSelector");
            CodegenEntry entry = applyNameHint(
                    new CodegenEntry(sigKey, role, name, strategy, scored.score, selector, css,
                            nlsKey, index, framePath, self.shadowHosts, matchCount, self.tag, self.checked,
                            roleHits, listHint != null, false, scopedCss),
                    deriveNameHint(facts))
                    .withDynamicScopeCss(deriveRelationScopeCss(selector));
            logProfile(startedNanos, afterResolve, afterFacts, afterAx, afterScore, afterRole, counting, entry);
            return entry;
        } catch (Exception e) {
            log.warn("[codegen][cdp] extract failed: {}", e.toString(), e);
            return null;
        } finally {
            releaseRemoteObject(objectId);
        }
    }

    /** 抽取结束后释放 RemoteObject，避免长会话里 renderer 侧 objectId 持续累积。 */
    private void releaseRemoteObject(String objectId) {
        if (objectId == null || objectId.isEmpty()) return;
        try {
            sender.send("Runtime.releaseObject", Map.of("objectId", objectId));
        } catch (Exception e) {
            log.debug("[codegen][cdp] releaseObject failed: {}", e.getMessage());
        }
    }

    /** AX（Accessibility 域）给出的权威语义：浏览器实际暴露的 ARIA role + 可访问名。 */
    record AxSemantics(String role, String name) {
    }

    /**
     * 页面级容器根不是真实交互目标：命中它们实为点了页面背景 / 弹窗遮罩，不该生成条目。
     *
     * <p>覆盖两类等价情况：AX 树根角色（{@code document} / {@code RootWebArea} / {@code WebArea}）与
     * DOM 根标签（{@code <html>} / {@code <body>}）。二者都不会是用户真正想操作的元素。
     */
    private static boolean isContainerRoot(CodegenFacts.Fact self) {
        if (self == null) return true;
        String role = self.role == null ? "" : self.role.toLowerCase(Locale.ROOT);
        if (role.equals("document") || role.equals("rootwebarea") || role.equals("webarea")) return true;
        String tag = self.tag == null ? "" : self.tag.toLowerCase(Locale.ROOT);
        return tag.equals("html") || tag.equals("body");
    }

    /** {@code childAnchors} 里 {@code [data-i18n="xxx"]} 段的匹配式，捕获 key。 */
    private static final Pattern DESCENDANT_I18N_ANCHOR =
            Pattern.compile("\\[data-i18n=\"([^\"]+)\"]");

    /**
     * 从目标自身的后代锚点里取第一个显式 NLS key（{@code data-i18n}）。
     *
     * <p><b>为什么需要</b>：交互控件自身通常不带 {@code data-i18n} —— HSBC 把 i18n 标在按钮文案的
     * {@code <span>} 上（{@code <button><span data-i18n="continue">Continue</span></button>}）。
     * 拾取归一后拾取对象成了 button，自身属性里没有 key，只能按可见文案反查；而同一文案往往对应多个 key
     * （reset.json 里 8 个 key 的值都是 "Continue"），反查只能"文件顺序先到先得"，拿到的 key 语义不对
     * （例如拿到 {@code reset_password_5} 而不是 {@code continue}）。借后代锚点就能取回开发者显式绑定的那个 key。
     *
     * <p>后代锚点按 BFS 采集（浅层优先），故"最近的那个 data-i18n"胜出；最终是否采纳由
     * {@code NlsReverseLookup.lookupByDescendantKey} 用「值必须与该元素可访问名互相包含」再校验一次，
     * 防止把装饰性子节点的 key（图标 title 之类）误当成本元素的 key。
     *
     * @return 第一个后代 {@code data-i18n} 的值；没有则 {@code null}
     */
    static String descendantI18nKey(List<String> childAnchors) {
        if (childAnchors == null || childAnchors.isEmpty()) return null;
        for (String anchor : childAnchors) {
            if (anchor == null) continue;
            Matcher m = DESCENDANT_I18N_ANCHOR.matcher(anchor);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    /**
     * 读取元素的 AX 语义（{@code Accessibility.getPartialAXTree}）。
     *
     * <p>这是 role/name 的<b>权威来源</b>：页面侧 {@code roleOf} 只是标签推断，无法识别 {@code <label>}
     * 关联的 radio、自定义 {@code role} 之外的可交互语义；而 Playwright {@code getByRole} 走的就是同一棵 AX 树，
     * 用 AX 值生成的 {@code @RoleElement} 才能真正命中。
     *
     * <p>失败/被忽略（{@code ignored=true}，如纯装饰节点）一律返回 {@code null}，调用方回退页面侧推断——
     * 拾取不能因为 AX 不可用而中断。
     */
    private AxSemantics axSemantics(String objectId) {
        if (objectId == null || objectId.isEmpty()) return null;
        try {
            JsonObject payload = sender.send("Accessibility.getPartialAXTree",
                    Map.of("objectId", objectId, "fetchRelatives", false));
            JsonArray nodes = CdpJson.arrayField(payload, "nodes");
            if (nodes == null || nodes.isEmpty() || !nodes.get(0).isJsonObject()) return null;
            JsonObject node = nodes.get(0).getAsJsonObject();
            JsonElement ignored = CdpJson.field(node, "ignored");
            if (ignored != null && ignored.isJsonPrimitive() && ignored.getAsJsonPrimitive().isBoolean()
                    && ignored.getAsBoolean()) {
                return null;
            }
            String role = CdpJson.stringField(CdpJson.objectField(node, "role"), "value");
            String name = CdpJson.stringField(CdpJson.objectField(node, "name"), "value");
            if ((role == null || role.isBlank()) && (name == null || name.isBlank())) return null;
            return new AxSemantics(role, name);
        } catch (Exception e) {
            log.debug("[codegen][cdp] getPartialAXTree failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 用 AX 语义重写元素事实的 role/name，其余字段（tag/id/testid/placeholder/cssSelector/shadowHosts…）
     * 保留页面侧采集值。
     *
     * <p>取值规则：
     * <ul>
     *   <li>role：AX role 能映射到确切 {@code AriaRole} 时以 AX 为准（radio/link/textbox…）；
     *       否则保留页面侧推断（AX 对纯文本/装饰节点会报 StaticText/InlineTextBox，不能据此把可定位的推断弄丢）；</li>
     *   <li>name：AX 可访问名优先（含 {@code <label>} 关联文本、{@code aria-label}、{@code alt}），空则用推断值。</li>
     * </ul>
     *
     * @param ax {@code null} 表示 AX 不可用 ⇒ 原样返回
     */
    static CodegenFacts.Fact withAxSemantics(CodegenFacts.Fact js, AxSemantics ax) {
        if (js == null || ax == null) return js;
        String role = AriaRoles.isLocatable(ax.role()) ? ax.role() : js.role;
        String name = (ax.name() != null && !ax.name().isBlank()) ? ax.name() : js.name;
        if (Objects.equals(role, js.role) && Objects.equals(name, js.name)) return js;
        // 拷贝必须带 childAnchors / statusText：前者供 NLS 反查「后代 data-i18n 显式 key」
        // （HSBC 把 i18n 标在按钮文案的 <span> 上），后者供名字收窄校验。历史实现漏了它们，
        // 导致 AX 存在时（常规路径）后代 key 与播报文本双双丢失。
        return new CodegenFacts.Fact(role, name, js.tag, js.id, js.testid, js.type, js.placeholder,
                js.alt, js.title, js.value, js.text, js.label, js.nth, js.cssSelector, js.shadowHosts,
                js.className, js.xpath, js.nameAttr, js.attrs, js.src, js.checked,
                js.childAnchors, js.statusText);
    }

    /**
     * 把「AX 权威名 + 页面侧事实 + 点击捕获快照」收敛成最终名字。
     *
     * <p>规则全部委托 {@link PickNamePolicy}（纯函数、有证据才动）：
     * <ol>
     *   <li>状态播报区文本混进 AX 名 ⇒ 取稳定标签；</li>
     *   <li>点击改写了元素自身文案 ⇒ 用捕获阶段的名字还原。</li>
     * </ol>
     *
     * <p>无证据时返回<b>同一对象</b>{@code ax}（不拷贝、零行为变更）。
     *
     * @param ax  AX 语义合并后的事实（可含播报文本 / 点击后的 loading 文案）
     * @param js  页面侧事实（含 {@code statusText} 与点击后自身文本 {@code text}）
     * @param pre 捕获阶段快照；{@code null} 表示无证据
     */
    static CodegenFacts.Fact resolvePickedName(CodegenFacts.Fact ax, CodegenFacts.Fact js, PreClickSnapshot pre) {
        if (ax == null) return null;
        String stable = PickNamePolicy.stableName(ax.name,
                js == null ? null : js.name, js == null ? null : js.statusText);
        String name = PickNamePolicy.restorePreClickName(stable, js == null ? null : js.text, pre);
        if (Objects.equals(name, ax.name)) return ax;
        return new CodegenFacts.Fact(ax.role, name, ax.tag, ax.id, ax.testid, ax.type, ax.placeholder,
                ax.alt, ax.title, ax.value, ax.text, ax.label, ax.nth, ax.cssSelector, ax.shadowHosts,
                ax.className, ax.xpath, ax.nameAttr, ax.attrs, ax.src, ax.checked, ax.childAnchors, ax.statusText);
    }

    /**
     * 该条目是否需要在<b>生成前</b>补做 role 唯一性复核。
     *
     * <p>判据：策略是 role 系列、有可访问名（复核靠 {@code getByRole(role, name)}），且元素在主 frame
     * （子 frame 元素本就不会走 role 策略）。{@code extract} 从不做同步复核，故判据为真即表示<b>欠一次复核</b>。
     *
     * <p>调用方拿到 {@code true} 后必须保证：<b>任何产物输出前</b>都先用 {@link #countRoleMatches(CodegenEntry)}
     * 复核一次，非 1 命中则用 {@code RoleRevision#toCss} 回退 CSS。这是"生成的 {@code @RoleElement} 真能命中"
     * 的唯一保证。
     */
    public boolean requiresDeferredRoleVerification(CodegenEntry entry) {
        if (entry == null) return false;
        boolean roleStrategy = LocatorStrategy.ROLE.equals(entry.strategy)
                || LocatorStrategy.ROLE_WITH_NAME.equals(entry.strategy);
        return roleStrategy && entry.name != null && !entry.name.isEmpty() && entry.framePath.isEmpty();
    }

    /**
     * 用真实 Playwright 引擎复核条目的 role 定位是否唯一。
     *
     * <p><b>名字取产物将解析出的那一个</b>（见 {@link #roleNameToVerify(CodegenEntry)}）：条目带 NLS key 时是
     * 词条文案，否则是拾取名。引擎调用与 {@code @RoleElement} 运行期同源（同一 {@code getByRole}）：
     * <ul>
     *   <li>{@code 1} ⇒ 唯一命中，保留 role 策略；</li>
     *   <li>{@code 0} ⇒ 该 role/name 在引擎侧不成立（AX 与 {@code roleUtils} 口径分歧 / 元素对 ARIA 隐藏 /
     *       名字口径不同）；</li>
     *   <li>{@code >1} ⇒ 运行期会触发 strict mode violation；</li>
     *   <li>{@code -1} ⇒ <b>不可判定</b>（CDP/页面异常、入参缺失）。调用方必须按"放行"处理——
     *       环境抖动不该把可靠产物退化成结构 CSS。</li>
     * </ul>
     *
     * @param entry 拾取条目；{@code null} 视为不可判定
     * @return 命中数；{@code -1} 表示不可判定
     */
    public int countRoleMatches(CodegenEntry entry) {
        return entry == null ? -1 : countRoleMatches(entry.role, roleNameToVerify(entry));
    }

    /**
     * 产物运行期<b>实际会解析出的</b>可访问名：条目带 NLS key 时是词条在当前语言下的文案
     * （{@code @RoleElement} binder 走 {@code NLSUtils.get(key)}），否则就是拾取名。
     *
     * <p>复核必须用这个名字，而不是无条件用 {@code entry.name}：两者在「key 的文案与拾取名不等价」时
     * 指向不同定位器，会把一个实际 0 命中/命中别处的 key 判成唯一通过。词条不可用（未加载 / 语言未设置）
     * 时退回拾取名，保持复核的"尽力而为"语义。
     */
    private String roleNameToVerify(CodegenEntry entry) {
        if (entry.nlsKey == null || entry.nlsKey.isBlank() || !nls.enabled()) return entry.name;
        try {
            String visible = nls.visible(entry.nlsKey);
            return (visible == null || visible.isBlank()) ? entry.name : visible;
        } catch (RuntimeException e) {
            log.debug("[codegen][cdp] nls value unavailable for key '{}' - verifying with the picked name '{}'",
                    entry.nlsKey, entry.name);
            return entry.name;
        }
    }

    /**
     * 同上（直接给 role/name），供只有语义字段、没有完整条目的调用方复用。
     *
     * @return 命中数；{@code -1} 表示不可判定
     */
    public int countRoleMatches(String role, String name) {
        if (role == null || role.isBlank() || name == null || name.isBlank()) return -1;
        String key = role + '\u0000' + name;
        Integer cached = roleMatchCache.get(key);
        if (cached != null) return cached;
        int hits;
        try {
            hits = counter.countByRole(role, name);
            if (hits == 0) {
                log.info("[codegen][cdp] role locator does not resolve (role={}, name='{}') - "
                        + "AX and Playwright roleUtils disagree or element is ARIA-hidden, falling back to CSS", role, name);
            } else if (hits > 1) {
                log.info("[codegen][cdp] role locator is ambiguous (role={}, name='{}', hits={}) - falling back to CSS",
                        role, name, hits);
            } else if (hits < 0) {
                log.debug("[codegen][cdp] role count unavailable (role={}, name='{}', hits={}) - keeping role locator",
                        role, name, hits);
                hits = -1;
            }
        } catch (Exception | LinkageError e) {
            log.debug("[codegen][cdp] role count failed (role={}): {}", role, e.toString());
            hits = -1;
        }
        // 连 -1 一起缓存：引擎不可用时不应在生成期反复重试。
        roleMatchCache.put(key, hits);
        return hits;
    }

    /**
     * 供 Playwright {@code Locator.evaluateAll} 使用的元素身份函数（数组入参 → 稳定 id 数组）。
     *
     * <p>返回的是 JS 源码字符串，不暴露任何 Playwright 类型；与
     * {@link #resolveElementIdentities(String)} 共用同一身份空间。
     */
    public static String stableIdentityFunction() {
        return STABLE_IDENTITY_FN;
    }

    /**
     * 解析 CSS 定位器命中的元素身份集合（CDP 侧）。
     *
     * <p>不可判定（选择器非法 / 页面导航 / CDP 异常）返回空集合，调用方只接受
     * {@code size()==1} 的唯一结果，绝不把"查不到"当成"唯一"。
     */
    public Set<String> resolveElementIdentities(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) return Set.of();
        try {
            String expression = "(function (fn, css) { return fn(document.querySelectorAll(css)); })("
                    + STABLE_IDENTITY_FN + ", " + CdpJson.jsStringLiteral(cssSelector) + ")";
            JsonObject payload = sender.send("Runtime.evaluate",
                    Map.of("expression", expression, "returnByValue", true));
            JsonObject remote = CdpJson.remoteObject(payload);
            JsonArray values = remote == null ? null : CdpJson.arrayField(remote, "value");
            Set<String> identities = new LinkedHashSet<>();
            if (values != null) {
                for (JsonElement value : values) {
                    if (value != null && value.isJsonPrimitive()) {
                        identities.add(value.getAsString());
                    }
                }
            }
            return Set.copyOf(identities);
        } catch (Exception | LinkageError e) {
            log.debug("[codegen][cdp] element identity resolution failed for '{}': {}",
                    cssSelector, e.toString());
            return Set.of();
        }
    }

    /**
     * role/name 命中数与拾取元素身份必须同时唯一。
     *
     * <p>只检查 count 会放过"唯一命中但不是拾取元素"的假阳性；只检查身份集合则无法证明
     * role 定位器本身在 Playwright 引擎里唯一。两者缺一不可。
     */
    public boolean isRoleNameCountAndIdentityUnique(CodegenEntry entry) {
        if (entry == null) return false;
        if (countRoleMatches(entry) != 1) return false;
        return resolveElementIdentities(entry.cssSelector).size() == 1;
    }

    /** 页面状态变化 / 新一轮复核前调用，避免复用上一轮 DOM 的命中数。 */
    public void clearRoleMatchCache() {
        roleMatchCache.clear();
    }

    /**
     * 用 CSS 引擎计数（供「role 复核失败 ⇒ 回退 CSS」时刷新 {@code matchCount}）。
     *
     * <p>为什么必须刷新：拾取时的 {@code matchCount} 是那一刻的快照，而复核发生在生成前，
     * 期间页面可能已变化（SPA 渲染 / 面板展开 / 列表增删）。回退成 CSS 之后，
     * 生成侧要按 CSS 的<b>当前</b>命中数决定「单元素 / {@code PageElementList}」，
     * 缺了这一步会把一条本该是列表的定位器生成成单元素（运行期 strict violation），或反之。
     *
     * <p>只对主 frame 元素使用（role 复核本就只在主 frame 发生）；
     * 页级 {@code locator()} 会穿透 open shadow root，与生成物语义一致。
     *
     * @param cssSelector 回退后的 CSS/XPath 定位器；{@code null}/空白视为不可判定
     * @return 命中数；{@code -1} 表示不可判定
     */
    /** R5-18：文档切换后清空底层定位器计数缓存（由拾取线程在 docId 变化时调用）。 */
    public void clearLocatorCache() {
        counter.clearCache();
    }

    public int countCssMatches(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) return -1;
        try {
            return counter.count(cssSelector);
        } catch (Exception | LinkageError e) {
            log.debug("[codegen][cdp] css count failed for '{}': {}", cssSelector, e.toString());
            return -1;
        }
    }

    /**
     * 「拾取时的那个元素，此刻还在、还看得见吗」——用于判定 role 复核的 0 命中是否可信。
     *
     * <p><b>为什么必须有这一步</b>：role 复核被后置到生成前（省掉点击热路径上每次 10~90ms 的引擎计数），
     * 但生成往往发生在用户又点了几步之后。HSBC 重置密码是<b>同一 document 内</b>的多步向导：点 Continue 后
     * 同一个页面里的上一步被 {@code display:none} 隐藏，于是 {@code getByRole(BUTTON, "Continue")} 命中 0。
     * 若据此把定位器改写成 {@code div:nth-of-type(5) ... > button[class*='float-right']}，
     * 用户手里的 Continue 就永远拿不到 role 定位器——即使它在使用的那个步骤里确实唯一。
     *
     * <p>判据：拾取时的 CSS 当前仍命中元素（{@code count>0}）<b>且</b>该元素当前可见 ⇒ 状态未变，
     * 0 命中是真实的名字口径问题，可以回退 CSS；否则说明页面已推进，本次计数无意义。
     *
     * @return {@link TriState#TRUE}=状态未变；{@link TriState#FALSE}=元素已不在/不可见；
     *         {@link TriState#UNKNOWN}=不可判定（调用方须按保守方向处理：保留 role、标未校验）
     */
    public TriState isPickStateIntact(CodegenEntry entry) {
        if (entry == null || entry.cssSelector == null || entry.cssSelector.isBlank()) return TriState.UNKNOWN;
        int now = countCssMatches(entry.cssSelector);
        if (now < 0) return TriState.UNKNOWN;        // 计数不可判定：既不确认也不否认
        if (now == 0) return TriState.FALSE;
        return counter.isVisible(entry.cssSelector);
    }

    /**
     * 对元素对象求值自包含事实函数。
     *
     * @return 事实 JSON；{@code objectId} 已失效（上下文销毁）或求值失败时返回 {@code null}（由调用方回退）
     */
    private JsonObject infoOf(String objectId) {
        JsonObject remote = CdpJson.remoteObject(sender.send("Runtime.callFunctionOn", Map.of(
                "objectId", objectId,
                "functionDeclaration", SELF_CONTAINED_GET_INFO_FN,
                "returnByValue", true)));
        return CdpJson.objectField(remote, "value");
    }

    /** 跨 frame 穿透的最大层数（防御恶意/异常 DOM 形成的超深嵌套）。 */
    private static final int MAX_FRAME_DEPTH = 8;

    /**
     * 跨 frame 穿透路径（outermost-first）：元素位于（跨源）iframe 内时，沿父 frame 上行取每层
     * {@code <iframe>} 宿主元素的 CSS 选择器；元素在主 frame 时返回空列表。
     *
     * <p><b>归属来源</b>：优先用调用方给的 {@code frameIdHint}（由 {@link CdpFrameLocator} 逐 frame 求值给出，
     * <b>跨域 iframe 同样可靠</b>）；为空时回退
     * {@code DOM.describeNode} 的 {@code node.frameId}（CDP 只对 frame owner 元素填充，普通元素可能为空）。
     *
     * <p><b>上行链路</b>：不再逐层读 {@code describeNode.frameId}，改用 {@code Page.getFrameTree} 的
     * {@code parentId}，因此每一层（含跨源 iframe）都能正确走到主 frame；每层仍用 {@code DOM.getFrameOwner}
     * + 自包含 {@link #IFRAME_OWNER_FN} 生成宿主选择器。任一步失败即停止并回退（不伪造部分路径）。
     */
    private List<String> resolveFramePath(Frames frames, String frameId) {
        List<String> path = new ArrayList<>();
        if (frames == null || frameId == null) return path;
        try {
            if (frameId.equals(frames.mainFrameId())) return path;
            path = hostPathTo(frames, frameId);
            if (!path.isEmpty()) {
                log.info("[codegen][cdp] frame path resolved ({} level(s), outermost-first): {}", path.size(), path);
            }
        } catch (Exception e) {
            log.debug("[codegen][cdp] resolveFramePath failed: {}", e.getMessage());
        }
        return path;
    }

    /**
     * 读一次 frame 树（失败返回 {@code null}）。
     *
     * <p>不阻断拾取：读不到只是无法生成穿透路径、无法判定 frame 归属，此时按历史语义当主 frame 处理
     * （role 复核照旧执行，行为与引入 scope 之前一致）。
     */
    private Frames loadFramesSafely() {
        try {
            Frames frames = loadFrames();
            if (frames.mainFrameId() == null) {
                log.debug("[codegen][cdp] Page.getFrameTree returned no main frame");
                return null;
            }
            return frames;
        } catch (Exception e) {
            log.debug("[codegen][cdp] Page.getFrameTree failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 归并 {@link ElementRef.FrameScope}：定位阶段的结论优先，未知时才用 frame 树判定。
     *
     * @return 永不为 {@code null}；判不出时返回 {@link ElementRef.FrameScope#UNKNOWN}（按历史语义当主 frame）
     */
    private static ElementRef.FrameScope resolveScope(ElementRef.FrameScope hint, Frames frames, String frameId) {
        if (hint == ElementRef.FrameScope.MAIN || hint == ElementRef.FrameScope.SUB) return hint;
        if (frames == null || frames.mainFrameId() == null || frameId == null) {
            return ElementRef.FrameScope.UNKNOWN;
        }
        return frameId.equals(frames.mainFrameId())
                ? ElementRef.FrameScope.MAIN : ElementRef.FrameScope.SUB;
    }

    /** 从元素所在 frame 沿 {@code parentId} 上行，收集每层 iframe 宿主选择器，返回 outermost-first。 */
    private List<String> hostPathTo(Frames frames, String frameId) {
        List<String> path = new ArrayList<>();
        String current = frameId;
        int depth = 0;
        while (current != null && !current.equals(frames.mainFrameId()) && depth < MAX_FRAME_DEPTH) {
            depth++;
            Long ownerBn = CdpJson.longField(
                    sender.send("DOM.getFrameOwner", Map.of("frameId", current)), "backendNodeId");
            if (ownerBn == null) break;
            String ownerSel = iframeOwnerSelector(ownerBn);
            if (ownerSel == null || ownerSel.isEmpty()) break;
            path.add(ownerSel);
            current = frames.parentByFrame().get(current);
        }
        Collections.reverse(path); // outermost-first
        return path;
    }

    /** 读一次 {@code Page.getFrameTree}：主 frame id + 每个 frame 的父 frameId。 */
    private Frames loadFrames() {
        Map<String, String> parentByFrame = new HashMap<>();
        String[] mainFrameId = {null};
        JsonObject tree = CdpJson.objectField(sender.send("Page.getFrameTree", Map.of()), "frameTree");
        collectFrames(tree, null, parentByFrame, mainFrameId);
        return new Frames(mainFrameId[0], parentByFrame);
    }

    /** 深度优先展开 {@code FrameTree}，登记每个 frame 的父 frameId（首个子节点即主 frame）。 */
    private static void collectFrames(JsonObject frameTree, String parentFrameId,
                                      Map<String, String> parentByFrame, String[] mainFrameId) {
        if (frameTree == null) return;
        String id = CdpJson.stringField(CdpJson.objectField(frameTree, "frame"), "id");
        if (id != null && !id.isEmpty()) {
            if (mainFrameId[0] == null) mainFrameId[0] = id;
            if (parentFrameId != null) parentByFrame.put(id, parentFrameId);
        }
        JsonArray children = CdpJson.arrayField(frameTree, "childFrames");
        if (children == null) return;
        for (JsonElement child : children) {
            if (child != null && child.isJsonObject()) {
                collectFrames(child.getAsJsonObject(), id, parentByFrame, mainFrameId);
            }
        }
    }

    /**
     * 元素所属 frameId 的兜底来源（{@code DOM.describeNode} 的 {@code node.frameId}）。
     *
     * <p>CDP 仅对 frame owner 元素（{@code <iframe>/<frame>}）可靠填充该字段；普通元素的归属必须由定位过程
     * （{@link CdpFrameLocator} 逐 frame 求值）提供。
     */
    private String frameIdOfNode(long backendNodeId) {
        JsonObject desc = sender.send("DOM.describeNode", Map.of("backendNodeId", backendNodeId));
        JsonObject node = CdpJson.objectField(desc, "node");
        if (node == null) node = desc;
        return CdpJson.stringField(node, "frameId");
    }

    /** 用自包含函数求 iframe 宿主元素的 CSS 选择器。 */
    private String iframeOwnerSelector(long ownerBackendNodeId) {
        String objectId = null;
        try {
            JsonObject object = CdpJson.objectField(
                    sender.send("DOM.resolveNode", Map.of("backendNodeId", ownerBackendNodeId)), "object");
            if (object == null || !object.has("objectId")) return null;
            objectId = object.get("objectId").getAsString();
            JsonObject remote = CdpJson.remoteObject(sender.send("Runtime.callFunctionOn", Map.of(
                    "objectId", objectId,
                    "functionDeclaration", IFRAME_OWNER_FN,
                    "returnByValue", true)));
            return CdpJson.stringField(remote, "value");
        } catch (Exception e) {
            log.debug("[codegen][cdp] iframeOwnerSelector failed: {}", e.getMessage());
            return null;
        } finally {
            releaseRemoteObject(objectId);
        }
    }

    // ------------------------------------------------------------------
    // 性能可观测性（拾取耗时分解）
    // ------------------------------------------------------------------

    /** 单次拾取超过该阈值（毫秒）即以 WARN 输出分解，避免"偶发卡顿"无从定位；可用系统属性覆盖。 */
    private static final long SLOW_PICK_WARN_MS = Long.getLong("codegen.pick.slow.ms", 300L);

    /**
     * 记一次拾取的耗时分解（阶段纳秒差 + 计数器调用次数）。
     *
     * <p>常态 DEBUG（不污染生产日志），只有在超过 {@link #SLOW_PICK_WARN_MS} 时才 WARN。字段含义：
     * {@code resolve}=取对象、{@code facts}=页面侧事实、{@code ax}=Accessibility 语义、{@code score}=打分与
     * 唯一性计数、{@code role}=引擎复核、{@code tail}=frame 树与穿透路径；{@code cssCounts}/{@code roleCounts}
     * 用于区分「瓶颈在 CSS 计数」还是「瓶颈在 role 复核」——这两者的优化手段完全不同。
     */
    private void logProfile(long started, long afterResolve, long afterFacts, long afterAx,
                            long afterScore, long afterRole, CountingCounter counting, CodegenEntry entry) {
        long end = FrameworkClock.nanoTime();
        long totalMs = (end - started) / 1_000_000L;
        if (totalMs < SLOW_PICK_WARN_MS && !log.isDebugEnabled()) return;
        String detail = String.format(Locale.ROOT,
                "pick profile: total=%dms resolve=%dms facts=%dms ax=%dms score=%dms role=%dms tail=%dms"
                        + " | cssCounts=%d roleCounts=%d | strategy=%s framePath=%d",
                totalMs,
                (afterResolve - started) / 1_000_000L,
                (afterFacts - afterResolve) / 1_000_000L,
                (afterAx - afterFacts) / 1_000_000L,
                (afterScore - afterAx) / 1_000_000L,
                (afterRole - afterScore) / 1_000_000L,
                (end - afterRole) / 1_000_000L,
                counting.cssCalls, counting.roleCalls,
                entry.strategy, entry.framePath.size());
        if (totalMs >= SLOW_PICK_WARN_MS) {
            log.warn("[codegen][cdp] SLOW {}", detail);
        } else {
            log.debug("[codegen][cdp] {}", detail);
        }
    }

    /** 计数装饰器：只在一次 extract 内统计，把"慢"归因到 CSS 计数还是 role 复核。 */
    static final class CountingCounter implements LocatorCounter {
        private final LocatorCounter delegate;
        private int cssCalls;
        private int roleCalls;

        CountingCounter(LocatorCounter delegate) {
            this.delegate = delegate;
        }

        @Override
        public int count(String cssSelector) {
            cssCalls++;
            return delegate.count(cssSelector);
        }

        @Override
        public int countByRole(String role, String name) {
            roleCalls++;
            return delegate.countByRole(role, name);
        }

        /**
         * N-03/O-01：生产链路必须把 scorer 的批量预热透传给底层 {@code CdpLocatorCounter}，
         * 否则 {@link LocatorCounter#prefetch(Collection)} 默认空实现会让每阶段退化成逐候选 CDP 往返。
         */
        @Override
        public void prefetch(Collection<String> selectors) {
            delegate.prefetch(selectors);
        }
    }

    /** 组装展示/代码生成用的定位器字符串（role=...[name=...] 或 key=）。 */
    static String buildSelector(String role, String name, String nlsKey) {
        StringBuilder sb = new StringBuilder("role=").append(role);
        if (nlsKey != null && !nlsKey.isEmpty()) {
            sb.append("[name=Nls.t(\"").append(nlsKey).append("\")]");
        } else if (name != null && !name.isEmpty()) {
            sb.append("[name=\"").append(name.replace("\"", "\\\"")).append("\"]");
        }
        return sb.toString();
    }
}