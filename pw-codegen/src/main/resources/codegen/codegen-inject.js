/*
 * codegen-inject.js —— 注入被测页（addInitScript，随导航自动重挂）
 *
 * 角色/可访问名计算保留自 Playwright roleUtils.ts 的"轻量"子集（role 判定 + accessible name 含文本回退）。
 * 本脚本只负责把元素事实（role / name / 属性 / 文本 / 同级序号）连同"上溯父级链"打包回 Java；
 * <b>打分选择 / 唯一性校验 / 父级嵌套降级</b>全部在 Java 侧 {@code CodegenScorer} 完成（可纯单元测试、不依赖浏览器）。
 * recorder 监听真实用户操作，经 window.__codegenEvent 桥回 Java（Step 生成后续迭代，见 CodegenRecorder）。
 */
(function () {
    'use strict';
    // 幂等保护必须校验「完整 API」，不能只看 window.__CODEGEN__ 是否是对象：
    // 若页面脚本/热更新只删掉 recorder 或 SET_STATUS，旧对象仍在时直接 return 会让补注永远修不好。
    if (window.__CODEGEN__
            && typeof window.__CODEGEN__.getInfo === 'function'
            && window.__CODEGEN__.recorder
            && typeof window.__CODEGEN__.recorder.start === 'function'
            && typeof window.__CODEGEN_SET_HIGHLIGHT__ === 'function'
            && typeof window.__CODEGEN_SET_LOCATOR__ === 'function'
            && typeof window.__CODEGEN_SET_STATUS__ === 'function') return;

    // 2026-11-13 / 2026-11-15：记录最近一次「会被 label 转发」的勾选类控件，用于抑制 label 默认行为
    // 向控件转发的「合成 click」——否则点一次 radio/checkbox 的 label（含 label 内任意文本/svg）
    // 会同时生成两条元素定位。
    var __codegenLastLabel = null;
    // 真实鼠标按下的目标：label 转发的合成 click 没有自己的 mousedown，
    // 用它区分「500ms 内真实二次点击」与「转发补偿 click」，避免误吞真实点击。
    var __codegenPointerDownTarget = null;

    /**
     * 元素身份（文档标识 + 元素标识）：供 Java 侧 {@code CodegenLauncher#matchFieldKey} 判定
     * 「这次操作的是不是<b>已经拾取过的那一个</b>元素」。
     *
     * <p><b>为什么不能用 role+name 判等</b>：页面里常有「双胞胎按钮」（同一表单的两处
     * {@code <button>Continue</button>}、分区各一个 Next/Cancel）。它们的 role+name 完全一致，
     * 用 role+name 反查会把<b>第二个按钮的操作记到第一个元素上</b>，用户看到的就是
     * 「点第二个按钮没有任何定位生成」——拾取被静默吞掉，且日志里连一行痕迹都没有。
     *
     * <p>文档标识每次文档加载重新生成（导航后元素集合完全不同，跨文档复用 eid 会误判成同一元素）；
     * eid 用 {@link WeakMap} 绑定节点对象，节点本身被回收即自动释放，不产生泄漏。
     * 两者一起构成「同一文档里的同一个节点」——这正是去重该用的粒度：<b>路径/文案变了仍认同一元素，
     * 路径不同（哪怕是同 role+name 的孪生元素）绝不合并</b>。
     */
    var __codegenDocId = (function () {
        try {
            if (window.crypto && typeof window.crypto.randomUUID === 'function') {
                return window.crypto.randomUUID();
            }
        } catch (e) { }
        return 'd' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
    })();
    var __codegenEidSeq = 0;
    var __codegenEids = (typeof WeakMap === 'function') ? new WeakMap() : null;

    /** 取（首次调用则分配）元素在本文档内的唯一标识；无 WeakMap 环境退化为空串（Java 侧回退旧判据）。 */
    function eidOf(el) {
        if (!el || el.nodeType !== 1 || !__codegenEids) return '';
        try {
            var id = __codegenEids.get(el);
            if (id) return id;
            id = 'e' + (++__codegenEidSeq);
            __codegenEids.set(el, id);
            return id;
        } catch (e) {
            return '';
        }
    }

    /*__LOCATOR_CORE__*/

    /**
     * 目标自身稳定属性谓词（XPath 形态）：{@code [@id="…"]} / {@code [@data-i18n="…"]} / {@code [@name="…"]} …
     * 用于构造锚定的 XPath。无稳定属性时返回空数组（由调用方补空串）。
     */
    function xpathSelfAttrPreds(e) {
        var preds = [];
        if (e.id && !isDynamicId(e.id)) preds.push('[@id="' + attrEsc(e.id) + '"]');
        var attrs = stableAttrs(e);
        for (var i = 0; i < attrs.length; i++) {
            if (attrs[i].rand) continue;
            preds.push('[@' + attrs[i].name + '="' + attrEsc(attrs[i].value) + '"]');
        }
        return preds;
    }

    /** 把 CSS 锚点段（{@code [data-i18n="X"]} / {@code #id}）转成 XPath 谓词；descendant 时用 {@code .//*} 后代轴。 */
    function cssAnchorToXpath(anchor, descendant) {
        if (!anchor) return null;
        var inner;
        if (anchor.charAt(0) === '#') {
            inner = '[@id="' + attrEsc(anchor.substring(1)) + '"]';
        } else if (anchor.charAt(0) === '[') {
            inner = '[@' + anchor.substring(1);   // [data-i18n="X"] → [@data-i18n="X"]
        } else {
            return null;
        }
        return descendant ? '[.//*' + inner + ']' : inner;
    }

    /** XPath 唯一性校验：结果类型 7（SNAPSHOT）+ {@code snapshotLength === 1}（结果类型 9 的 singleNodeValue 在
     * 快照类型上按规范抛 InvalidStateError，故用快照 + 长度判定，与 Java 侧 buildExpression 的快照分支同源）。 */
    function uniqueXPath(x) {
        try {
            var snap = document.evaluate(x, document, null, 7, null);
            return !!(snap && snap.snapshotLength === 1);
        } catch (e) { return false; }
    }

    /**
     * 稳健 XPath 兜底候选：借<b>父级 / 子级属性</b>定位唯一元素，避免退化为脆弱的绝对路径
     * （{@code /html/body/div[9]/div[10]/…} 随 modal 在 body 里的序号漂移而失效）。每个候选都在文档内
     * 校验「恰好命中 1 个」才返回。
     *
     * <p>两类：
     * <ul>
     *   <li>子级锚点——目标自身含稳定后代属性（如按钮内的 {@code data-i18n} span）：
     *       {@code //button[.//*[@data-i18n="forgot_username_button"]]}。</li>
     *   <li>父级锚点——祖先的稳定属性（id / data-testid / data-i18n / aria-label …）或祖先内部的后代锚点
     *       （面板标题的 data-i18n）把作用域收窄到正确容器，再配目标自身属性：
     *       {@code //div[@data-i18n="forgot_username_title"]//span[@data-i18n="forgot_username_button"]}。</li>
     * </ul>
     * 与 CSS 的 {@code :has()} 思路同源（父级作用域 + 目标），但 XPath 在「祖先作用域 + 目标」组合上表达更直接；
     * 仅在 CSS 候选（含 descendantAnchorSel / 祖先作用域前缀）都失效时才被 scorer 采用。
     */
    function robustXPaths(e) {
        if (!e || e.nodeType !== 1) return [];
        var selfTag = e.tagName.toLowerCase();
        var selfPreds = xpathSelfAttrPreds(e);
        if (selfPreds.length === 0) selfPreds = [''];
        var out = [];
        // 子级锚点：目标自身含稳定后代属性
        var childAnchors = descendantAnchorsOf(e, 3, 4);
        for (var ci = 0; ci < childAnchors.length && out.length === 0; ci++) {
            var cp = cssAnchorToXpath(childAnchors[ci], true);
            if (!cp) continue;
            for (var s = 0; s < selfPreds.length; s++) {
                var xc = '//' + selfTag + selfPreds[s] + cp;
                if (uniqueXPath(xc)) { out.push(xc); break; }
            }
        }
        // 父级锚点：祖先的稳定属性或祖先内部后代锚点 + 目标自身属性
        var p = e.parentElement, depth = 0;
        while (p && p.nodeType === 1 && depth < 8 && out.length === 0) {
            var ancTag = p.tagName.toLowerCase();
            var preds = xpathSelfAttrPreds(p);
            // 排除目标子树：父级锚点若取自目标内部的 span/aria 描述，产出的
            // `//div[.//*[@data-i18n="continue"]]//button` 与"按钮属于哪个分区"无关。
            var achild = descendantAnchorsOf(p, 3, 4, e);
            var real = [];
            for (var a = 0; a < preds.length; a++) real.push(preds[a]);
            for (var b = 0; b < achild.length; b++) {
                var acp = cssAnchorToXpath(achild[b], true);
                if (acp) real.push(acp);
            }
            if (real.length === 0) { p = p.parentElement; depth++; continue; }   // 祖先无锚点，跳过
            for (var c = 0; c < real.length && out.length === 0; c++) {
                for (var s2 = 0; s2 < selfPreds.length; s2++) {
                    var xp = '//' + ancTag + real[c] + '//' + selfTag + selfPreds[s2];
                    if (uniqueXPath(xp)) { out.push(xp); break; }
                }
            }
            p = p.parentElement; depth++;
        }
        return out;
    }

    /**
     * 本次点击是否会让浏览器向「勾选类控件」补发一次合成 click？
     *
     * <p>只有 {@code <label>} 的激活行为会对 radio/checkbox 派发 click（文本框只聚焦、不派发 click），
     * 且必须是 {@link nestedControlOf} 认定的<b>被包裹</b>控件。返回 {@code {ctrl, t}} 供随后的
     * 合成 click 抑制；其余情形返回 {@code null}。
     */
    function forwardedControl(target, resolved) {
        if (!target || !resolved || resolved === target) return null;
        var ty = ((resolved.getAttribute && resolved.getAttribute('type')) || '').toLowerCase();
        if (ty !== 'radio' && ty !== 'checkbox') return null;
        var lb = (target.tagName === 'LABEL') ? target
            : (target.closest ? target.closest('label') : null);
        if (!lb) return null;
        if (nestedControlOf(lb) !== resolved) return null;
        return { ctrl: resolved,
                 t: (typeof performance !== 'undefined') ? performance.now() : Date.now() };
    }

    /** 单个元素的事实快照（Java 侧打分所需原始材料）。 */
    function factsOf(el) {
        if (!el || el.nodeType !== 1) return null;
        var tag = el.tagName ? el.tagName.toLowerCase() : '';
        var css = cssSel(el);
        return {
            // 元素身份（文档 + 元素）：Java 侧据此判定「是不是已拾取过的同一个元素」。
            // 必须随每次事件回传——同一元素即使结构路径/文案被页面改写（loading、列表插入兄弟节点），
            // eid 不变；而 role+name 相同的孪生元素 eid 必然不同，不会被并成一条。
            docId: __codegenDocId,
            eid: eidOf(el),
            role: roleOf(el),
            name: accessibleName(el),
            tag: tag,
            id: el.id || '',
            testid: (el.getAttribute && el.getAttribute('data-testid')) || '',
            type: ((el.getAttribute && el.getAttribute('type')) || '').toLowerCase(),
            placeholder: (el.getAttribute && el.getAttribute('placeholder')) || '',
            alt: (el.getAttribute && el.getAttribute('alt')) || '',
            title: (el.getAttribute && el.getAttribute('title')) || '',
            value: (typeof el.value === 'string') ? el.value : '',
            checked: checkedStateOf(el),
            text: normalizedText(el),
            label: labelTextOf(el),
            nth: siblingIndex(el),
            cssSelector: css,
            // 歧义时预计算的稳定作用域 CSS：role 多命中 / 重复 id 时由生成侧自动启用。
            scopedCssSelector: scopedCssSel(el, css),
            shadowHosts: shadowHostsOf(el),
            className: (typeof el.className === 'string') ? el.className : '',
            xpath: absXPath(el),
            nameAttr: (el.getAttribute && el.getAttribute('name')) || '',
            src: (el.getAttribute && el.getAttribute('src')) || '',
            attrs: semanticAttrsOf(el, 10),
            // 目标自身的「后代锚点」：供 Java 侧 CodegenScorer 生成
            // `tag:has([data-i18n="x"])` 短形式（零结构层级、跨语言稳定）。
            // 历史缺口：该字段只在 ancestorFacts 里采集，self 侧恒为空 ⇒ scorer 无法为
            // 「自身无稳定属性、但内部有唯一语义锚点」的按钮/容器生成 :has() 短形式，
            // 只能退化成按 div 序号拼的长结构链（modal footer 这类 `button` 直接子级页面必成死链）。
            // 深度 3 / 最多 6 个与祖先侧口径一致，节点访问上限 200 保证成本可控。
            childAnchors: descendantAnchorsOf(el, 3, 6),
            // 关系事实：父级/子级/兄弟的唯一属性或组合属性由 Java 侧计数裁决（不做值白名单）。
            children: childFactsOf(el, 8),
            siblings: siblingFactsOf(el)
        };
    }

    /**
     * 父级嵌套降级候选：每项是「从该祖先到目标的完整路径」（段链以 {@code >} 连接、层级严格连续）。
     *
     * <p><b>必须整条替换 base，不能当 base 的前缀拼接</b>：{@link cssSel} 是"上溯最多 6 层"的<b>窗口</b>，
     * 两个窗口相拼会重叠，产出 {@code div:nth-of-type(7) > body:nth-of-type(1)} 这类不可能的层级，
     * 生成的 CSS 永远匹配不到元素（历史 bug）。
     *
     * <p>v2.12 收紧：<b>每一层</b>都必须有稳定 id / 动态 id 前缀 / 稳定属性段（含组内索引）——
     * 目标层或任一中间层是裸 tag:nth-of-type(n) 段时整条链作废（返回空数组），不再作为 CSS 候选，
     * 交给 Java 侧 XPath / role 兜底；「锚点 + 中间裸 tag 段」的链同样不产出。
     *
     * <p>只回传 {@code cssSelector}：祖先不需要 role/name/xpath/shadowHosts —— 为每层重复算全量事实
     * 是白付多轮 DOM 遍历。
     */
    
    // ------------------------------------------------------------------
    // 录制拾取快照（模块级：click/contextmenu/input/change/keydown/drag/hover 共用同一份缓存）
    // ------------------------------------------------------------------
    var __codegenLastInfoEl = null, __codegenLastInfo = null, __codegenLastInfoKey = '';

    /**
     * 事件入口：丢弃上一事件的「选择器 → 命中数」缓存。
     *
     * <p>缓存只在单个事件内有效：事件之间页面可能已经变化（面板展开、列表插入、状态 class 切换），
     * 复用上一事件的命中数会让唯一性判定把「现在已经多命中」的选择器当成唯一。
     * 此前只有 click/dblclick/input/change 清缓存，contextmenu/keydown/drag/hover 会读到过期计数。
     */
    function beginPick() {
        try { __CODEGEN_CLEAR_COUNT_CACHE__(); } catch (e) { }
    }

    /**
     * 结构性指纹：只取「会改变定位器身份」的廉价属性 + 父级子节点数。
     *
     * <p>同一输入框连续键入（每个按键一次 input）指纹不变 ⇒ 命中缓存，省掉整轮 DOM 遍历；
     * 页面切换了 class/type/aria 状态、或父级增删了兄弟节点 ⇒ 指纹变化 ⇒ 重新采事实。
     * 旧实现无条件复用快照，只刷新 value/checked/selected/disabled：密码框被「显示密码」改成
     * {@code type=text} 之后继续输入，产物仍写着 {@code input[type="password"]}，回放直接 0 命中。
     */
    function structureFingerprint(el) {
        try {
            var keys = ['id', 'class', 'type', 'name', 'role', 'aria-expanded', 'aria-hidden', 'disabled'];
            var parts = [];
            for (var i = 0; i < keys.length; i++) {
                parts.push((el.getAttribute && el.getAttribute(keys[i])) || '');
            }
            // 兄弟节点数量变化 ⇒ nth-of-type 路径可能已漂移。
            parts.push(el.parentElement ? String(el.parentElement.children.length) : '');
            return parts.join('\u0001');
        } catch (e) { return ''; }
    }

    /**
     * 附上「这是一组元素」的提示（{@code {selector, count, index}}）。
     *
     * <p><b>为什么点击快照必须带它</b>：语言/选项卡/菜单项这类点击会立即导航，拾取回查时旧 DOM
     * 已销毁，只剩这份点击瞬间的快照可用。缺了组提示，Java 侧只能给每个选项硬凑单元素选择器
     * （现场：3 个 {@code li[role=option]} 被写成 {@code li:has(span[lang="zh-cn"])}，
     * 而同前缀的 {@code button[id^="dropdown-list-"]} 又各自成立）——
     * 正确产物是「整组定位器 + get(下标)」。
     *
     * <p>非集合项时 listHintOf 只做一次 role 判定即返回，成本可忽略。
     */
    function attachListHint(info, node) {
        if (!info || info.list) return;
        try {
            var lh = listHintOf(node);
            if (lh) info.list = lh;
        } catch (ignoreList) { /* 成组提示失败不影响单元素拾取 */ }
    }

    /** 单个元素的拾取快照（同一元素、同一结构 ⇒ 复用，见 {@link structureFingerprint}）。 */
    function infoOf(node) {
        try {
            var picked = pickTarget(node);
            var key = structureFingerprint(picked);
            if (node === __codegenLastInfoEl && __codegenLastInfo && key === __codegenLastInfoKey) {
                var cached = __codegenLastInfo;
                cached.value = (typeof picked.value === 'string') ? picked.value : '';
                cached.checked = checkedStateOf(picked);
                cached.selected = !!(picked.selected);
                cached.disabled = !!(picked.disabled);
                // 组提示依赖容器内的成员集合，两次事件之间可能变化（选项增删）；重算一次，
                // 否则同组的 get(n) 会指向已不存在/已挪位的项。
                cached.list = null;
                attachListHint(cached, picked);
                return cached;
            }
            // 结构已变（或换了元素）：旧快照整体作废，连指针一起清掉，避免下次指纹相同却拿到旧对象。
            __codegenLastInfoEl = null;
            __codegenLastInfo = null;
            var info = factsOf(picked);
            if (info) {
                info.selected = !!(picked.selected);
                info.disabled = !!(picked.disabled);
                attachListHint(info, picked);
                __codegenLastInfoEl = node;
                __codegenLastInfo = info;
                __codegenLastInfoKey = key;
            }
            return info;
        } catch (e) { return null; }
    }

    /**
     * 元素所属 frame 的稳定路径：从内到外每层 iframe 在其父文档中的序号（outer→inner）。
     * 例：[2, 0] = 「顶层文档第 3 个 iframe」里的「第 1 个 iframe」。
     * 与 Java 侧 Page.getFrameTree 的 childFrames 文档顺序一致，可据此映射到 CDP frameId，从而只探命中帧、
     * 省掉全 frame 扫描（iframe 多时显著降低每拾取 CDP 往返）。
     * 跨源 iframe 内 frameElement 为 null（安全限制）⇒ 返回 null，Java 侧回退全帧扫描（保持跨源正确）；
     * 顶层文档返回 []（空路径 = 主 frame）。
     */
    function framePathOf() {
        try {
            var path = [];
            var w = window;
            while (w && w !== w.top) {
                var fe = w.frameElement;            // 父文档里的 <iframe>（跨源父时为 null）
                if (!fe) return null;
                var doc = fe.ownerDocument;
                if (!doc || !doc.querySelectorAll) return null;
                // iframe 与旧式 frameset 的 frame 同属「子浏览上下文」，序号映射到 CDP frameId 时
                // 由 Page.getFrameTree 的 childFrames 文档顺序对齐——只数 iframe 会漏 frame。
                var iframes = doc.querySelectorAll('iframe, frame');
                var idx = -1;
                for (var i = 0; i < iframes.length; i++) {
                    if (iframes[i] === fe) { idx = i; break; }
                }
                if (idx < 0) return null;
                path.unshift(idx);                  // 外层在前
                w = w.parent;
            }
            return path;
        } catch (e) { return null; }
    }

    /**
     * 事件归属 URL：优先取顶层文档的 location.href（元素归属按主页面 path 分组，
     * 与框架 PageUrl 口径一致）。
     * P1-15：跨域 iframe 既读不到 window.top.location，也不应回退到自身 href——
     * 那会把元素按 iframe 内容的 URL 归键（挂到与页面无关的类）。回退空串让 Java 侧
     * 用 page.url()（被测主页面 URL）兜底，framePath 仍保留元素在 iframe 内的定位链。
     */
    function eventUrlOf() {
        try {
            if (window.top && window.top.location && window.top.location.href) {
                return window.top.location.href;
            }
        } catch (e) { /* 跨域 iframe：fall through */ }
        // 同源 iframe 里 top 可读但就是自己时，也优先用 top.href（=自身，等价于旧行为）。
        // 跨域时返回空串，交由 Java 侧 page.url() 兜底，避免 iframe 自身 URL 污染归属。
        return '';
    }

    window.__CODEGEN__ = {
        /** 富事实：self + 父级链；Java 侧 CodegenScorer 据此打分/唯一性/嵌套。 */
        getInfo: function (el) {
            var target = pickTarget(el);
            var self = factsOf(target);
            if (!self) return null;
            return { self: self, ancestors: ancestorChain(target, 12), robustXpaths: robustXPaths(target) };
        },
        recorder: {
            /** 启动录制监听（幂等：脚本在每个新文档都会跑，重复 start 不得重复注册）。 */
            start: function () {
                if (window.__CODEGEN_RECORDER_STARTED__) return;
                window.__CODEGEN_RECORDER_STARTED__ = true;
                // 拾取快照（infoOf / beginPick）、framePathOf、eventUrlOf 均为模块级实现：
                // hover 结算（setTimeout 回调）在 start() 之外，若定义在这里会静默取不到。
                // 注意：这里绝不 preventDefault / stopPropagation —— 拾取必须与页面交互共存
                // （早先版本用 CDP Overlay.setInspectMode 拦截鼠标，导致「一进拾取页面就点不动」）。
                // 注册在 window 捕获层而非 document：跨域官网弹窗（如 business.hsbc.com.hk 的
                // privacy-and-security / terms-of-use）带 consent/analytics 全局脚本，会在更早阶段
                // stopPropagation 吞掉点击，document 捕获层监听收不到（症状：新页面 enable 后
                // 点击零日志、拾取无显示）。本脚本经 context.addInitScript 注入，先于页面任何脚本执行，
                // 故 window 捕获监听总是最早注册 —— 页面脚本的 stopImmediatePropagation 拦不到我们。
                // 记录真实左键按下目标：label 的默认行为只派发 click，不会再派发 mousedown。
                window.addEventListener('mousedown', function (ev) {
                    __codegenPointerDownTarget = (ev.isTrusted && ev.button === 0) ? ev.target : null;
                }, true);
                window.addEventListener('click', function (ev) {
                    try {
                        var target = ev.target;
                        // 本次 click 对应的真实按下目标；用完即清，避免跨事件残留。
                        var realPressTarget = __codegenPointerDownTarget;
                        __codegenPointerDownTarget = null;
                        // 框架自绘 UI（控制条按钮等）不参与录制与拾取：本监听在捕获阶段先于按钮自身
                        // 的 onclick 执行，若照常上报，「点暂停」会把暂停按钮自己拾取进面板
                        // （此刻 Java 侧 pickOn 尚未被 pause 命令置 false）。
                        if (isCodegenUi(target)) return;
                        // 双击序列的第二下 click（detail=2）不上报：浏览器随后必然派发 dblclick，
                        // 若照常上报，产物会变成 click() + doubleClick()（双击被拆成两个动作）。
                        if (ev.detail > 1) return;
                        // 2026-11-13 / 2026-11-15：<label> 被点击时，浏览器会向关联控件
                        // （radio/checkbox）再派发一次「合成 click」（label 默认行为）。该合成 click
                        // 与真实点击几乎同时、目标即控件；若照常上报会生成「label + 控件」两条记录
                        // （用户 2026-11-15 反馈：点 radio 的 label 会产出两个元素定位）。
                        // P1-14：仅按「时间窗 + 控件对象」会在 500ms 内吞掉用户对同一控件的真实二次点击。
                        // 用真实 mousedown 目标区分：用户真点控件一定有控件自身的 mousedown；label 转发
                        // 的补偿 click 没有。不能靠 ev.detail===0 / ev.isTrusted 判别——Chromium 中
                        // label 转发的 click 仍可能 detail>=1 且 isTrusted=true。
                        if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA'
                                || target.tagName === 'SELECT')) {
                            var now = (typeof performance !== 'undefined') ? performance.now() : Date.now();
                            var realPressOnControl = (realPressTarget === target);
                            if (__codegenLastLabel && __codegenLastLabel.ctrl === target
                                    && !realPressOnControl && (now - __codegenLastLabel.t) < 500) {
                                __codegenLastLabel = null;
                                return;
                            }
                        }
                        // select 的「点击」只表示展开下拉，不是可回放动作；选中值由 change 单一路径上报，
                        // 否则同一元素会先落 click 再落 fill，生成 click()+fill() 两步。
                        if (target && (target.tagName === 'SELECT'
                                || (target.closest && target.closest('select')))) return;
                        // 诊断计数：Java 侧事件泵据此区分「DOM 事件没进来」与「事件进来了但 binding 没派发」。
                        // 必须在 __codegenEvent 之前自增：桥本身不可达时 DOM +1 / bridge +0 正是要诊断的信号。
                        window.__CODEGEN_CLICK_COUNT__ = (window.__CODEGEN_CLICK_COUNT__ || 0) + 1;
                        // N-09：本次点击的 pickTarget/infoOf 共用一份选择器计数缓存，避免数百次全文档查询。
                        beginPick();
                        var resolved = null;
                        try { resolved = pickTarget(target); } catch (ignore) { resolved = null; }
                        // 每个诊断字段独立兜底：任一 facts 计算抛异常都不能吞掉整次 click 上报。
                        // 旧版把 framePathOf()/hoverSelectorOf()/eventUrlOf()/infoOf() 直接内联在对象字面量里，
                        // 其中一个抛错 ⇒ __codegenEvent 根本没调用 ⇒ DOM 计数 +1 但 bridge +0，面板步骤缺失。
                        // 只上报「事件目标 + 其事实（选择器 / XPath / frame 路径）」：拾取按选择器逐 frame 求值，
                        // 绝不带坐标——坐标随滚动/重排漂移，且对跨源 iframe 必然打空。
                        // hoverKey：与悬浮预览同一身份标识（轻量 nth 路径），Java 据此消费悬浮已裁决的定位器，
                        // 保证 tooltip 显示的与点击落库的逐字一致（page.pause 语义）。
                        // url：点击捕获阶段的 location.href——导航型元素（如 Cancel/Back）点击后立即跳页，
                        // 异步拾取时 page.url() 已是新页面；必须用这份「点击那一刻」的 URL 归属元素到正确的 Page。
                        var fp = [];
                        try { fp = framePathOf(); } catch (ignore) { fp = []; }
                        var hk = null;
                        try { hk = hoverSelectorOf(target); } catch (ignore) { hk = null; }
                        var eu = null;
                        try { eu = eventUrlOf(); } catch (ignore) { eu = null; }
                        var inf = null;
                        try { inf = infoOf(target); } catch (ignore) { inf = null; }
                        window.__codegenEvent({ type: 'click', tag: target && target.tagName,
                            framePath: fp, hoverKey: hk,
                            url: eu, ts: Date.now(),   // R7-03：点击→__onPicked 时延埋点
                            info: inf });
                        // 登记「即将到来的合成 click」：点包裹式 label（或其内部任意文本/svg）且归一到的控件是
                        // radio/checkbox 时，浏览器随后会向该控件补发一次 click，必须抑制掉（否则两条定位）。
                        // 直接点控件本身不会触发转发，故不做登记——避免把用户随后的真实点击误吞。
                        __codegenLastLabel = forwardedControl(target, resolved);
                    } catch (e) {}
                }, true);
                // 右键（contextmenu）：与 click 同层的拾取入口，动作由生成侧映射为 rightClick()。
                // 绝不 preventDefault —— 浏览器右键菜单照常弹出（拾取必须与页面交互共存）。
                // 不做 label 合成抑制（右键不会向关联控件转发 click），故不需要 __codegenLastLabel 登记。
                window.addEventListener('contextmenu', function (ev) {
                    try {
                        var target = ev.target;
                        if (isCodegenUi(target)) return;
                        beginPick();
                        window.__CODEGEN_CLICK_COUNT__ = (window.__CODEGEN_CLICK_COUNT__ || 0) + 1;
                        window.__codegenEvent({ type: 'contextmenu', tag: target && target.tagName,
                            framePath: framePathOf(), url: eventUrlOf(),
                            info: infoOf(target) });
                    } catch (e) {}
                }, true);
                // 双击（dblclick）：生成侧映射为 doubleClick()。双击序列的第一下 click 由 Java 端
                // 与紧随的 dblclick 合并为单个动作（CodegenLauncher#mergeDoubleClicks），第二下 click
                // 已在 click 处理器里按 detail>1 跳过。绝不 preventDefault —— 双击的页面默认行为照常发生。
                window.addEventListener('dblclick', function (ev) {
                    try {
                        var target = ev.target;
                        if (isCodegenUi(target)) return;
                        beginPick();
                        window.__CODEGEN_CLICK_COUNT__ = (window.__CODEGEN_CLICK_COUNT__ || 0) + 1;
                        window.__codegenEvent({ type: 'dblclick', tag: target && target.tagName,
                            framePath: framePathOf(), url: eventUrlOf(),
                            info: infoOf(target) });
                    } catch (e) {}
                }, true);
                window.addEventListener('input', function (ev) {
                    try {
                        if (isCodegenUi(ev.target)) return;   // 框架自绘 UI 不录制
                        beginPick();
                        var el = ev.target;
                        // 语义控件不走通用 fill：checkbox/radio 由 click 带 checked 表达，select 由 change
                        // 带语义值表达，color/range 不生成误导性的 fill，file 由 change 的 file 语义表达。
                        var tag = el && el.tagName ? String(el.tagName).toUpperCase() : '';
                        var kind = el && el.type ? String(el.type).toLowerCase() : '';
                        if (tag === 'SELECT' || kind === 'checkbox' || kind === 'radio'
                                || kind === 'color' || kind === 'range' || kind === 'file') return;
                        // P1-12：contenteditable 的 div 没有 value 属性（恒 undefined），必须取 innerText，
                        // 否则后端 actionValue 为空，产物 fill("") 会在回放时清空富文本正文。
                        var isEditable = el && (el.isContentEditable === true
                            || el.getAttribute && el.getAttribute('contenteditable') === 'true');
                        var value = isEditable ? (el.innerText || el.textContent || '')
                            : ((typeof el.value === 'string') ? el.value : '');
                        window.__codegenEvent({ type: 'fill', tag: el && el.tagName,
                            framePath: framePathOf(), url: eventUrlOf(),
                            value: value, contenteditable: isEditable ? true : false,
                            info: infoOf(el) });
                    } catch (e) {}
                }, true);
                // 语义事件（评审 P0-4 最小集）：change 是 select / 文本域 / file 的权威值事件，
                // 不再依赖 Chromium「select 变更会连带触发 input」这一实现细节。
                // checkbox / radio 不在此上报：click 已携带 checked，这里只会产生 value="on" 伪数据。
                window.addEventListener('change', function (ev) {
                    try {
                        if (isCodegenUi(ev.target)) return;   // 框架自绘 UI 不录制
                        beginPick();
                        var el = ev.target;
                        var kind = (el && el.type ? String(el.type).toLowerCase() : '');
                        if (kind === 'checkbox' || kind === 'radio' || kind === 'color' || kind === 'range') return;
                        var semantic = 'change';
                        var values = null;
                        if (kind === 'file') {
                            // 安全模型只暴露 C:\fakepath\xxx：这个值落进产物就是「录得出、跑不了」。
                            // 标记为 file 动作、值留空，由生成侧出 uploadFile("TODO…") 提示人工补资源路径。
                            semantic = 'file';
                        } else if (el && el.multiple && el.selectedOptions) {
                            // 多选 select 的 el.value 只是首项；全量放进 values，生成侧据此提示其余项。
                            values = Array.prototype.map.call(el.selectedOptions,
                                function (o) { return o.value; });
                            semantic = 'multiple';
                        }
                        var single = kind === 'file' ? ''
                            : (values && values.length ? values[0]
                                : ((typeof el.value === 'string') ? el.value : ''));
                        window.__codegenEvent({ type: 'fill', semantic: semantic, tag: el && el.tagName,
                            framePath: framePathOf(), url: eventUrlOf(),
                            value: single, valueCount: values ? values.length : 1,
                            // P1-13：多选 select 上报全部选中值，产物据此一次性回放所有选项；
                            // 单选 / 非 select 不发该字段（生成侧回退单值路径）。
                            values: values || undefined,
                            info: infoOf(el) });
                    } catch (e) {}
                }, true);
                // 键盘：导航键 / 功能键 / Enter·Escape·Tab 生成可回放动作（P1-16），逐字符输入
                // （字母 / 数字 / 符号）仍由 input 承载，不在 keydown 重复上报，避免一个字符两条动作。
                // 修饰键按 Playwright 的 "Control+Enter" 形式拼接，否则 Ctrl+Enter 会退化成普通回车。
                var RECORDED_KEYS = {
                    'Enter': 1, 'Escape': 1, 'Tab': 1, 'Backspace': 1, 'Delete': 1,
                    'Home': 1, 'End': 1, 'PageUp': 1, 'PageDown': 1,
                    'ArrowUp': 1, 'ArrowDown': 1, 'ArrowLeft': 1, 'ArrowRight': 1
                };
                for (var fi = 1; fi <= 12; fi++) RECORDED_KEYS['F' + fi] = 1;
                window.addEventListener('keydown', function (ev) {
                    try {
                        if (isCodegenUi(ev.target)) return;   // 控制条内的按键不录制
                        beginPick();
                        var key = RECORDED_KEYS[ev.key] ? ev.key : null;
                        // 数字 / 符号 / 单字母 / 空格：在输入框里由 input 承载，避免重复；
                        // 在按钮 / 容器等非输入元素上按下才是独立按键动作（P1-16 + P1-11）。
                        if (!key && (/^[0-9a-zA-Z]$/.test(ev.key) || ev.key === '/' || ev.key === ' ')) {
                            var tag = ev.target && ev.target.tagName;
                            var editable = ev.target && (ev.target.isContentEditable === true
                                || (ev.target.getAttribute && ev.target.getAttribute('contenteditable') === 'true'));
                            var isInput = tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || editable;
                            if (!isInput) key = (ev.key === ' ') ? 'Space' : ev.key;
                        }
                        if (!key) return;
                        var mods = [];
                        if (ev.ctrlKey) mods.push('Control');
                        if (ev.metaKey) mods.push('Meta');
                        if (ev.altKey) mods.push('Alt');
                        if (ev.shiftKey) mods.push('Shift');
                        var combo = mods.concat([key]).join('+');
                        var el2 = ev.target;
                        window.__codegenEvent({ type: 'press', value: combo, tag: el2 && el2.tagName,
                            framePath: framePathOf(), url: eventUrlOf(), info: infoOf(el2) });
                    } catch (e) {}
                }, true);

                // 滚动动作不再录制：page.scrollBy 只滚 window、容器滚动需要 locator.evaluate，
                // 自动生成的 scrollBy 无法可靠复现，还会制造大量噪声。高亮预览仍由 hlOnScroll 处理。
                // C05 刷新 / 关闭：pagehide 在「刷新 / 点链接跳页 / 关标签」都会触发，
                // 一律上报 reload 会让每次导航多一条 refresh()（P0-2；POST 页甚至会二次提交）。
                // 这里改为两段式：pagehide 只写标记；新文档启动时，只有 URL 未变且 Navigation Timing
                // 确认为 reload 才补报。跳页 URL 会变、关标签没有新文档，二者都不会产生 refresh()。
                var RELOAD_MARK = '__codegen_pagehide_url__';
                try {
                    var navEntry = performance.getEntriesByType && performance.getEntriesByType('navigation')[0];
                    var navType = navEntry ? navEntry.type
                            : ((performance.navigation && performance.navigation.type === 1) ? 'reload' : '');
                    var mark = sessionStorage.getItem(RELOAD_MARK);
                    sessionStorage.removeItem(RELOAD_MARK);
                    if (mark && navType === 'reload') {
                        var parts = mark.split('\u0001');
                        if (parts[0] === eventUrlOf() && (Date.now() - Number(parts[1] || 0)) < 5000) {
                            window.__codegenEvent({ type: 'reload', url: eventUrlOf(), reason: 'reload-detected' });
                        }
                    }
                } catch (e) {}

                window.addEventListener('pagehide', function () {
                    try {
                        sessionStorage.setItem(RELOAD_MARK, eventUrlOf() + '\u0001' + Date.now());
                    } catch (e) {}
                }, true);

                // C03 拖拽：dragstart 记源元素，drop 上报源+目标（关联成一条）。
                // 只在 dragstart 清计数缓存：drop 与 dragstart 属同一次拖拽，两处各清一次会让
                // __dragSource 的命中数与 drop 目标口径不一致（源元素快照可能已经变脏）。
                var __dragSource = null;
                window.addEventListener('dragstart', function (ev) {
                    try {
                        if (isCodegenUi(ev.target)) return;
                        beginPick();
                        __dragSource = infoOf(ev.target);
                    } catch (e) {}
                }, true);
                window.addEventListener('drop', function (ev) {
                    try {
                        if (isCodegenUi(ev.target) || !__dragSource) { __dragSource = null; return; }
                        window.__codegenEvent({ type: 'drag', sourceInfo: __dragSource,
                            info: infoOf(ev.target), url: eventUrlOf(), framePath: framePathOf() });
                    } catch (e) {}
                    __dragSource = null;
                }, true);
            }
        }
    };

    /**
     * 是否为框架自绘 UI（被测页内的控制条 / 拾取高亮框）。
     *
     * <p><b>为什么必须排除</b>：控制条按钮本身就在被测页 DOM 里，而录制监听注册在 window
     * <b>捕获</b>层——它先于按钮自身的 onclick（发送 control 命令）执行。于是「点暂停」这一下
     * 会先被当成业务点击上报给 Java，此时 Java 侧 {@code pickOn} 仍是 true，暂停按钮就被拾取进
     * 面板（停止 / 继续按钮同理）。这不是拾取门控失效，而是框架 UI 被当成业务元素录制，
     * 必须在事件源头排除。
     *
     * <p>判定用 {@code data-codegen-ui} 标记 + id 双保险：标记便于将来新增自绘 UI 复用；
     * id 兜底旧版本注入（或热更新前已存在的）节点。
     */
    function isCodegenUi(node) {
        try {
            var n = node;
            while (n && n.nodeType === 1) {
                if (n.hasAttribute && n.hasAttribute('data-codegen-ui')) return true;
                var id = n.id;
                if (id === '__codegen_statusbar__' || id === '__codegen_highlight__') return true;
                n = n.parentElement;
            }
        } catch (e) { }
        return false;
    }

    /**
     * N-04/T04：只有明确的「菜单/下拉触发器」悬停才录 hoverAction。
     * 普通按钮/链接即便停留再久也只更新定位提示，不新增 Elements/Steps。
     * 菜单语义来源：aria-haspopup / aria-expanded / Bootstrap data-toggle / role=menuitem、
     * nav 内条目，或显式 data-codegen-hover="1"（自绘组件兜底）。
     */
    function isMenuHoverTarget(el) {
        try {
            if (!el || el.nodeType !== 1) return false;
            if (el.hasAttribute && el.hasAttribute('data-codegen-hover')) return true;
            if (el.matches && el.matches('[aria-haspopup],[aria-expanded],'
                    + '[data-toggle="dropdown"],[data-bs-toggle="dropdown"],'
                    + '[role="menuitem"],nav a,nav button')) return true;
            var cls = (typeof el.className === 'string') ? el.className.toLowerCase() : '';
            return /menu|dropdown|nav-item|submenu/.test(cls);
        } catch (e) { return false; }
    }

    // ---- 拾取悬停高亮（纯 JS 自绘）----
    // 旧版靠 CDP Overlay.setInspectMode 顺带提供高亮，但那个模式会吞掉鼠标事件（页面点不动），
    // 故改为自绘：只画一个 pointer-events:none 的框，绝不参与事件流，不影响页面交互。
    var HL_ID = '__codegen_highlight__';
    var hlAttached = false;
    var hlLast = null;

    function hlBox() {
        var d = document.getElementById(HL_ID);
        if (d) return d;
        d = document.createElement('div');
        d.id = HL_ID;
        d.setAttribute('data-codegen-ui', '1');   // 标记为框架 UI：录制/拾取/悬停一律跳过
        d.style.cssText = 'position:fixed;z-index:2147483647;pointer-events:none;display:none;'
            + 'border:2px solid rgba(59,130,246,.95);background:rgba(59,130,246,.10);'
            + 'border-radius:2px;box-sizing:border-box;';
        var label = document.createElement('span');
        label.style.cssText = 'position:absolute;left:0;top:-19px;background:#2563eb;color:#fff;'
            + 'font:11px/17px -apple-system,"Segoe UI",sans-serif;padding:0 6px;border-radius:3px;'
            + 'white-space:nowrap;max-width:320px;overflow:hidden;text-overflow:ellipsis;';
        d.appendChild(label);
        // 第二行：Java 侧回显的「真实 locator」（对标 page.pause 悬浮 tooltip）。
        var hint = document.createElement('span');
        hint.id = '__codegen_locator_hint__';
        hint.style.cssText = 'position:absolute;left:0;top:22px;background:rgba(17,24,39,.94);color:#a7f3d0;'
            + 'font:11px/16px ui-monospace,Consolas,monospace;padding:2px 6px;border-radius:3px;'
            + 'white-space:pre;max-width:520px;overflow:hidden;text-overflow:ellipsis;display:none;';
        d.appendChild(hint);
        (document.body || document.documentElement).appendChild(d);
        return d;
    }

    // 高亮标签只取「便宜」的事实：标签名 + role + 可访问名（均不遍历兄弟/祖先链），
    // 绝不用 factsOf（会上溯 6 层算 cssSel、64 层算 absXPath、遍历属性）——否则每次 mouseover 都重做一遍 DOM 遍历，
    // 鼠标一移动浏览器主线程就被打满，整机随即是卡死。
    function hlLabelOf(el) {
        var text = el.tagName ? el.tagName.toLowerCase() : '';
        try {
            var role = roleOf(el);
            if (role && role !== 'generic') text += ' · ' + role;
            var name = accessibleName(el);
            if (name) text += ' "' + String(name).slice(0, 40) + '"';
        } catch (e) { }
        return text;
    }

    /**
     * hover 预览 / 点击对齐用的元素身份：稳定且唯一的 {@code #id} / {@code [name]} 优先，
     * 否则退到轻量结构路径（{@link hoverSelectorPathOf}）。
     *
     * <p>这条字符串是 <b>hover verdict 与点击的对齐键</b>（两侧同一函数），必须稳定：同一元素
     * 两次算出不同身份，点击就取不到悬浮已裁决的定位器。
     */
    function hoverSelectorOf(el) {
        var identity = stableIdentitySelOf(el);
        return identity || hoverSelectorPathOf(el);
    }

    /**
     * 纯结构路径：{@code html > body > div:nth-of-type(7) > … > input}。
     *
     * <p>只遍历祖先链与同级兄弟（O(深度×兄弟数)），不遍历后代、不算 cssSel/absXPath——
     * 与 hlLabelOf 同一约束：mouseover 高频重入时不能把主线程打满。
     *
     * <p><b>只作内部身份键，绝不回显给用户</b>：它不含任何属性、不是定位结论，展示出来必然被误读成
     * locator（用户反馈的"为什么一个属性都没有"）。披露给用户的只能是 Java 侧裁决出的最终定位器，
     * 或 {@link stableIdentitySelOf} 给出的真·属性选择器。
     *
     * <p><b>序号必须是「同标签」序号</b>：{@code :nth-of-type} 数的是 tag 相同的兄弟。历史上这里用
     * 全体元素兄弟序号，于是 {@code html} 下的 {@code head} 占掉 1，生成了
     * {@code body:nth-of-type(2)}——该选择器恒 0 命中（body 的 nth-of-type 永远是 1），
     * 而这条路径随后要被 {@code elementBySelector} 解析（hover 细定位）：解析失败 ⇒ 预览永远停在
     * 粗路径、点击永远对不上悬浮裁决。
     *
     * <p>同标签兄弟唯一时不写序号（{@code html} / {@code head} / {@code body} 与独占层），
     * 既短又不引入会漂移的噪声数字。
     */
    function hoverSelectorPathOf(el) {
        try {
            var parts = [], n = el;
            while (n && n.nodeType === 1) {
                if (n.nodeName === 'HTML') { parts.unshift('html'); break; }
                var parent = n.parentElement;
                if (!parent) break;   // shadow root 边界：宿主链由 Java 侧按 framePath/shadowHosts 处理
                var tag = (n.tagName || '').toLowerCase();
                if (!tag) return '';
                var k = 0, total = 0, s = parent.firstElementChild;
                while (s) {
                    if ((s.tagName || '').toLowerCase() === tag) {
                        total++;
                        if (s === n) k = total;
                    }
                    s = s.nextElementSibling;
                }
                parts.unshift(total > 1 ? tag + ':nth-of-type(' + k + ')' : tag);
                n = parent;
            }
            return parts.join(' > ');
        } catch (e) { return ''; }
    }

    /**
     * 目标自身的「稳定且唯一」身份选择器：{@code #id} → {@code [name="…"]}；不可用返回空串。
     *
     * <p>只做两次 `querySelectorAll` 与几个属性读取，成本远低于上溯祖先链，适合 mouseover 高频路径。
     * <b>必须校验唯一</b>：返回值既是 hover 预览的文本，又是 Java 侧 `elementBySelector` 的解析输入，
     * 命中多个会解析到「第一个同名元素」（典型：移动端/桌面端两套表单副本）。
     *
     * <p>动态 id（{@code :r1:} / {@code mat-input-3} / {@code el0}）与超长值一律不用——
     * 它们每次渲染都可能变，写进身份键会让点击取不到悬浮裁决。
     */
    function stableIdentitySelOf(el) {
        try {
            if (!el || el.nodeType !== 1) return '';
            var id = el.id;
            if (id && id.length <= 60 && !isDynamicId(id)) {
                var byId = '#' + (window.CSS ? CSS.escape(id) : id);
                if (singletonMatch(byId, el)) return byId;
            }
            var nm = el.getAttribute && el.getAttribute('name');
            if (nm) {
                nm = String(nm).trim();
                // 值里出现引号/反斜杠需要 CSS 转义，为免拼接出畸形选择器，这类值直接跳过。
                if (nm && nm.length <= 60 && !/["\\]/.test(nm)) {
                    var byName = '[name="' + nm + '"]';
                    if (singletonMatch(byName, el)) return byName;
                }
            }
            return '';
        } catch (e) { return ''; }
    }

    /** 选择器在全文档内是否恰好命中 {@code el} 本身。 */
    function singletonMatch(sel, el) {
        try {
            var all = document.querySelectorAll(sel);
            return all.length === 1 && all[0] === el;
        } catch (e) { return false; }
    }

    var hlCurrent = null;   // 当前已高亮的元素：同一元素重入 mouseover 直接跳过
    var hlPending = null;   // rAF 待刷新目标：合并同一帧内的多次 mouseover
    var hlRaf = 0;
    var hlRepositionRaf = 0; // 纯重定位 rAF：滚动时只挪高亮框，不发 hover / 不触发 CDP
    // hoverAction 只由「停留计时器」发出：鼠标扫过 / 滚动重定位只刷新预览（type=hover），不再录出动作。
    // 原先在 hlFlush 里同时发 hover + hoverAction，鼠标划过页面就会生成一串 hover()；
    // 滚动重定位现在走 hlReposition（只挪框，不发 hover），不再绕过同元素守卫。
    // N-04/O-03/R7-07：只读页面不应因为快速扫过就录 hover；菜单类元素 ≥600ms 且无移动才算一次动作，
    // 同一元素同一会话只上报一次，不同元素之间保留 300ms 最小间隔；进入新会话时清空 seen。
    var HL_HOVER_DWELL_MS = 600;
    var HL_HOVER_MIN_INTERVAL_MS = 300;
    var hlHoverActionTimer = 0;
    var hlArmedEl = null;
    var hlArmedX = 0;
    var hlArmedY = 0;
    var lastHoverActionAt = 0;
    var hlHoverSeen = (typeof WeakSet === 'function') ? new WeakSet() : null;

    function hlCancelHoverAction() {
        if (hlHoverActionTimer) { clearTimeout(hlHoverActionTimer); hlHoverActionTimer = 0; }
        hlArmedEl = null;
    }

    function hlHoverAlreadySeen(el) {
        return !!(hlHoverSeen && hlHoverSeen.has(el));
    }

    function hlArmHoverAction(el, ev) {
        hlCancelHoverAction();
        if (!el || el.nodeType !== 1 || isCodegenUi(el) || !isMenuHoverTarget(el)
                || hlHoverAlreadySeen(el)) return;
        if (Date.now() - lastHoverActionAt < HL_HOVER_MIN_INTERVAL_MS) return;
        hlArmedEl = el;
        hlArmedX = ev && typeof ev.clientX === 'number' ? ev.clientX : 0;
        hlArmedY = ev && typeof ev.clientY === 'number' ? ev.clientY : 0;
        hlHoverActionTimer = setTimeout(function () {
            hlHoverActionTimer = 0;
            // 停留期内元素已改变 / 已离开文档 ⇒ 不是一次有效的 hover 操作。
            if (hlCurrent !== el || !el.isConnected || hlArmedEl !== el) return;
            if (hlHoverAlreadySeen(el)) return;
            if (hlHoverSeen) hlHoverSeen.add(el);
            lastHoverActionAt = Date.now();
            hlArmedEl = null;
            try {
                // 停留计时器与上一次 DOM 事件隔着 600ms 以上，期间的页面变化会让旧计数失效。
                beginPick();
                window.__codegenEvent({ type: 'hoverAction', tag: el.tagName,
                    framePath: framePathOf(), url: eventUrlOf(), info: infoOf(el) });
            } catch (e) { }
        }, HL_HOVER_DWELL_MS);
    }

    function hlFlush() {
        hlRaf = 0;
        var el = hlPending;
        hlPending = null;
        if (!el || el.nodeType !== 1) return;
        hlCurrent = el;
        hlLast = el;
        // 换元素：清掉上一个元素的 locator 缓存，避免新元素短暂显示旧代码（Java 会异步补新的）。
        try {
            var box = document.getElementById(HL_ID);
            if (box) {
                var oldHint = box.querySelector('#__codegen_locator_hint__');
                if (oldHint) {
                    oldHint.removeAttribute('data-locator');
                    oldHint.removeAttribute('data-pending');
                    oldHint.style.opacity = '1';
                    oldHint.textContent = '';
                    oldHint.style.display = 'none';
                }
            }
        } catch (e) { }
        try { hlShow(el); } catch (e) { }
        // hover 预览（对标 page.pause 的「悬浮即显示代码」）：只发轻量元素标识，
        // 由 Java 侧唯一算法源算 locator 后回显。同元素守卫 + rAF 合并保证只在「换元素」时发一次。
        // identity 标记「这条 selector 是真·属性选择器（稳定且唯一）」：只有它可以直接当定位器展示；
        // 纯结构路径只做内部对齐键，Java 侧据此决定要不要立刻回显（否则用户会把结构路径当成产物）。
        try {
            var identity = stableIdentitySelOf(el);
            var sel = identity || hoverSelectorPathOf(el);
            if (sel) window.__codegenEvent({ type: 'hover', selector: sel,
                identity: !!identity, framePath: framePathOf() });
        } catch (e) { }
        // hoverAction 只由 hlArmHoverAction 的停留计时器发出，hlFlush 绝不发动作事件。
    }

    function hlSchedule(el) {
        hlPending = el;
        if (hlRaf !== 0) return;
        if (window.requestAnimationFrame) {
            hlRaf = window.requestAnimationFrame(hlFlush);
        } else {
            hlRaf = 1;
            setTimeout(hlFlush, 16);
        }
    }

    /** 滚动/缩放只更新高亮框位置：不换 hlCurrent、不清 locator 缓存、不发 hover 事件。 */
    function hlReposition() {
        if (hlRepositionRaf !== 0) return;
        var run = function () {
            hlRepositionRaf = 0;
            if (!hlCurrent || !hlCurrent.isConnected) return;
            try { hlShow(hlCurrent); } catch (e) { }
        };
        if (window.requestAnimationFrame) {
            hlRepositionRaf = window.requestAnimationFrame(run);
        } else {
            hlRepositionRaf = 1;
            setTimeout(run, 16);
        }
    }

    function hlShow(el) {
        if (!el || el.nodeType !== 1) return;
        var r = el.getBoundingClientRect();
        if (!r || (r.width === 0 && r.height === 0)) return;
        var d = hlBox();
        d.style.display = 'block';
        d.style.left = r.left + 'px';
        d.style.top = r.top + 'px';
        d.style.width = r.width + 'px';
        d.style.height = r.height + 'px';
        var label = d.firstElementChild;
        if (label) label.textContent = hlLabelOf(el);
        // 恢复缓存的 locator 回显：Java 回显可能先于 hlShow 到达（异步竞态），
        // 此时 hint 已写入 data-locator 但 display 未变；这里按缓存恢复，避免 tooltip 丢失。
        var hint = d.querySelector('#__codegen_locator_hint__');
        if (hint) {
            var cached = hint.getAttribute('data-locator') || '';
            if (cached) {
                hint.textContent = cached;
                hint.title = cached;
                hint.style.display = 'block';
                hint.style.opacity = hint.getAttribute('data-pending') === '1' ? '0.6' : '1';
            } else { hint.style.display = 'none'; hint.textContent = ''; }
        }
        hlPlaceTips(label, hint, r);
    }

    /** 提示条两行的高度（含内边距的最小占位，用于判断能否塞进元素下方）。 */
    var HL_TIP_LABEL_H = 19;
    var HL_TIP_HINT_H = 21;

    /**
     * 把标签行与 locator 行摆到元素<b>框外</b>。
     *
     * <p>旧实现把 locator 行放在 {@code left:0;top:2px}——相对高亮框就是元素内部，直接盖住目标
     * 输入框的文字、按钮的文案；拾取时看不到自己要点的内容，也容易误以为「元素被遮挡点不到」。
     * 现在两行都移到框外：优先元素下方（表单里元素上方通常是别的字段与标签），
     * 下方空间不足再整体翻到上方；两行相对顺序保持不变（标签在上、locator 在下）。
     */
    function hlPlaceTips(label, hint, r) {
        try {
            var vh = window.innerHeight
                || (document.documentElement && document.documentElement.clientHeight) || 0;
            var need = HL_TIP_LABEL_H + HL_TIP_HINT_H + 4;
            var below = (vh - r.bottom) >= need || r.top < need;
            var labelTop = below ? (r.height + 2) : -(HL_TIP_LABEL_H + 2);
            var hintTop = below ? (r.height + 2 + HL_TIP_LABEL_H)
                : -(HL_TIP_LABEL_H + HL_TIP_HINT_H + 2);
            if (label) label.style.top = labelTop + 'px';
            if (hint) hint.style.top = hintTop + 'px';
        } catch (e) { }
    }

    function hlOnOver(ev) {
        var el = ev.target;
        if (!el || el.nodeType !== 1 || el.id === HL_ID) return;
        if (isCodegenUi(el)) { hlCancelHoverAction(); return; }  // 别给框架自己的控制条画拾取框
        if (el === hlCurrent) return;          // 同一元素：mouseover 在元素内移动会高频重入，跳过
        hlSchedule(el);
        hlArmHoverAction(el, ev);              // 停留后才录一条 hoverAction
    }

    function hlOnMove(ev) {
        if (!hlHoverActionTimer) return;
        // N-10：停留期间鼠标还在动 ⇒ 用户在浏览而不是要录 hover，取消计时器。
        var dx = typeof ev.clientX === 'number' ? Math.abs(ev.clientX - hlArmedX) : 0;
        var dy = typeof ev.clientY === 'number' ? Math.abs(ev.clientY - hlArmedY) : 0;
        if (dx > 4 || dy > 4) hlCancelHoverAction();
    }

    function hlOnOut(ev) {
        var to = ev.relatedTarget;
        if (to && ev.target && ev.target.contains && ev.target.contains(to)) return;
        hlCancelHoverAction();                 // 离开元素/窗口：绝不补发 hoverAction
    }

    function hlOnVisibility() {
        if (document.visibilityState !== 'visible') hlCancelHoverAction();
    }

    function hlOnScroll() {
        if (hlCurrent) hlReposition();         // 滚动/缩放只挪高亮框；hover 预览只在换元素时发一次
        hlCancelHoverAction();                 // 页面内容在动，停留语义已失效
    }

    function hlAttach() {
        if (hlAttached) return;
        hlAttached = true;
        document.addEventListener('mouseover', hlOnOver, true);
        document.addEventListener('mousemove', hlOnMove, true);
        document.addEventListener('mouseout', hlOnOut, true);
        document.addEventListener('visibilitychange', hlOnVisibility, true);
        window.addEventListener('blur', hlCancelHoverAction, true);
        window.addEventListener('scroll', hlOnScroll, true);
        window.addEventListener('resize', hlOnScroll, true);
    }

    function hlDetach() {
        if (!hlAttached) return;
        hlAttached = false;
        hlCurrent = null;
        hlLast = null;
        hlPending = null;
        hlCancelHoverAction();
        if (hlRaf) {
            if (window.cancelAnimationFrame) window.cancelAnimationFrame(hlRaf);
            hlRaf = 0;
        }
        if (hlRepositionRaf) {
            if (window.cancelAnimationFrame) window.cancelAnimationFrame(hlRepositionRaf);
            hlRepositionRaf = 0;
        }
        document.removeEventListener('mouseover', hlOnOver, true);
        document.removeEventListener('mousemove', hlOnMove, true);
        document.removeEventListener('mouseout', hlOnOut, true);
        document.removeEventListener('visibilitychange', hlOnVisibility, true);
        window.removeEventListener('blur', hlCancelHoverAction, true);
        window.removeEventListener('scroll', hlOnScroll, true);
        window.removeEventListener('resize', hlOnScroll, true);
        var d = document.getElementById(HL_ID);
        if (d) d.style.display = 'none';
    }

    /**
     * 拾取高亮开关（幂等）。状态变更由命令处理直接 pushPickStatus：页面导航 / 新标签页注入后也会补推，
     * 靠它自动恢复；暂停拾取时立即隐藏，不留残框。
     */
    window.__CODEGEN_SET_HIGHLIGHT__ = function (on) {
        if (on === window.__CODEGEN_HL_ON__) return;
        window.__CODEGEN_HL_ON__ = on;
        // R7-07：每次开启拾取视为新会话，清空 hoverAction 去重表与节流时间，
        // 同一菜单元素在新会话里再次悬停仍能被录制。
        if (on) {
            hlHoverSeen = (typeof WeakSet === 'function') ? new WeakSet() : null;
            lastHoverActionAt = 0;
        }
        try { on ? hlAttach() : hlDetach(); } catch (e) { }
    };

    /**
     * Java 回显「当前悬浮元素最终会用的 locator」（对标 page.pause 的悬浮 tooltip）。
     *
     * <p>文本由 Java 侧唯一算法源（CodegenScorer + role 引擎复核）生成，因此这里显示的就是
     * 点击会落库、回放会使用的同一条定位器，而不是 JS 侧另算一套近似值。
     */
    window.__CODEGEN_SET_LOCATOR__ = function (text, note, pending) {
        try {
            var d = hlBox();   // 确保高亮框已创建（回显可能先于第一次 hlShow 到达）
            var hint = d.querySelector('#__codegen_locator_hint__');
            if (!hint) return;
            var value = (note ? note + '  ' : '') + (text || '');
            // 缓存到 hint 上：回显到达时高亮框可能暂未显示（异步竞态），
            // 由 hlShow 在下次显示时恢复，避免"Java 算了但 tooltip 没出现"。
            hint.setAttribute('data-locator', value);
            // pending = 页面侧粗预览（只按 tag:nth-of-type 指认元素，不读任何属性）：
            // 真正的 locator 由 Java 侧异步裁决后覆盖。降低不透明度把它与最终结果区分开，
            // 否则用户会把「临时结构路径」当成产物，并疑惑「为什么一个属性都没有」。
            hint.setAttribute('data-pending', pending ? '1' : '0');
            hint.textContent = value;
            hint.title = value;
            hint.style.opacity = pending ? '0.6' : '1';
            hint.style.display = text ? 'block' : 'none';
        } catch (e) { }
    };

    // ---- 被测页控制条（对标 page.pause 的调试栏）：开始 / 继续 / 停止，且实时显示拾取态 ----
    // 与面板命令同源：按钮经 window.__codegenEvent({type:'control', action:...}) 回传 Java，
    // 复用与面板 Start/Pause/Stop 完全相同的会话控制逻辑。state: 'loading' | 'ready' | 'picking' | 'paused' | 'hidden'。
    window.__CODEGEN_SET_STATUS__ = function (state) {
        try {
            if (state === 'hidden') {
                var old = document.getElementById('__codegen_statusbar__');
                if (old) old.parentNode && old.parentNode.removeChild(old);
                return;
            }
            var bar = document.getElementById('__codegen_statusbar__');
            if (!bar) {
                bar = document.createElement('div');
                bar.id = '__codegen_statusbar__';
                bar.setAttribute('data-codegen-ui', '1');   // 标记为框架 UI：其按钮的点击不录制、不拾取
                bar.style.cssText = 'position:fixed;left:0;right:0;top:0;z-index:2147483646;'
                    + 'pointer-events:none;display:flex;align-items:center;gap:10px;height:34px;padding:0 12px;'
                    + 'font:600 12px/34px -apple-system,"Segoe UI",sans-serif;letter-spacing:.2px;'
                    + 'background:#1f2937;color:#e5e7eb;box-shadow:0 1px 6px rgba(0,0,0,.45);';
                var txt = document.createElement('span');
                txt.style.cssText = 'flex:1;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
                var btnToggle = document.createElement('button');
                btnToggle.type = 'button';
                btnToggle.style.cssText = BTN_CSS();
                var btnStop = document.createElement('button');
                btnStop.type = 'button';
                btnStop.textContent = '停止';
                btnStop.style.cssText = BTN_CSS() + 'background:#7f1d1d;color:#fff;border-color:#b91c1c;';
                btnStop.onclick = function () { sendControl('stop'); };
                bar.appendChild(txt);
                bar.appendChild(btnToggle);
                bar.appendChild(btnStop);
                bar.__txt = txt;
                bar.__btnToggle = btnToggle;
                (document.body || document.documentElement).appendChild(bar);
            }
            var toggle = bar.__btnToggle;
            toggle.onclick = function () {
                sendControl(bar.dataset.state === 'picking' ? 'pause' : 'start');
            };
            if (state === 'ready') {
                bar.__txt.textContent = '就绪 · 点「开始拾取」后点击页面元素即被记录';
                toggle.textContent = '开始拾取';
            } else if (state === 'loading') {
                // 页面 load 未完成：控制条按钮禁用，避免用户先于面板刷新抢点 start。
                bar.__txt.textContent = '页面加载中 · 加载完成后才能开始拾取';
                toggle.textContent = '页面加载中';
            } else if (state === 'picking') {
                bar.__txt.textContent = '拾取中 · 点击元素加入 Elements；点「暂停」仅停止收集元素，交互与录制保持';
                toggle.textContent = '暂停拾取';
            } else { // paused
                // 措辞要能自解释「为什么点了页面按钮却没有新代码」：暂停 = 不收集新元素，
                // 只是页面交互与「已拾取元素」的操作仍被记录（旧文案"录制保持"容易被读成"点击照常收集"）。
                bar.__txt.textContent = '已暂停 · 不再收集新元素（页面可正常操作），点「继续拾取」恢复';
                toggle.textContent = '继续拾取';
            }
            toggle.disabled = (state === 'loading');
            toggle.style.opacity = (state === 'loading') ? '0.6' : '1';
            toggle.style.cursor = (state === 'loading') ? 'not-allowed' : 'pointer';
            bar.dataset.state = state;
        } catch (e) { }
    };

    function BTN_CSS() {
        return 'cursor:pointer;pointer-events:auto;border:1px solid #374151;border-radius:4px;padding:3px 12px;'
            + 'font:600 12px/1 -apple-system,"Segoe UI",sans-serif;background:#2563eb;color:#fff;';
    }
    function sendControl(action) {
        try { if (window.__codegenEvent) window.__codegenEvent({ type: 'control', action: action }); } catch (e) { }
    }

    // 录制器随脚本自动启动：本脚本经 addInitScript 在每个新文档运行（也由 inject 立即在当前文档求值），
    // 故导航/新页都会自动重挂监听，Java 侧不需要（也无法可靠地）逐页调用 start。
    // 若 __codegenEvent 绑定尚未建立，事件会被 internal try/catch 丢弃，不影响页面。
    try { window.__CODEGEN__.recorder.start(); } catch (e) { }
})();
