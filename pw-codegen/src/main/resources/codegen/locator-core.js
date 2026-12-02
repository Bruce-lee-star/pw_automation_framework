// ===== locator-core (single source of truth) =====
// 注入脚本与 CDP 提取脚本的公共定位逻辑（唯一来源）。两端在加载期拼接，禁止直接改建后产物。

// N-09/O-05：一次事件 flush 内选择器→命中数缓存。注入侧在每次 click 入口清空，
// CDP 侧每次 evaluate 都是新作用域，天然不跨拾取复用。
var __CODEGEN_COUNT_CACHE__ = Object.create(null);
var __CODEGEN_VISIBLE_COUNT_CACHE__ = Object.create(null);
var __CODEGEN_SEG_CACHE__ = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
var __CODEGEN_ANCESTOR_CACHE__ = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
function __CODEGEN_CLEAR_COUNT_CACHE__() {
    __CODEGEN_COUNT_CACHE__ = Object.create(null);
    __CODEGEN_VISIBLE_COUNT_CACHE__ = Object.create(null);
    // segOf / ancestorChain 只缓存当前事件内的 DOM 快照；下一事件整体丢弃，避免结构漂移后复用旧段。
    __CODEGEN_SEG_CACHE__ = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
    __CODEGEN_ANCESTOR_CACHE__ = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
}

/** ARIA role 判定（显式 role 或 HTML 标签映射）。 */
    function roleOf(e) {
        var r = e.getAttribute && e.getAttribute('role');
        if (r) return r.toLowerCase();
        var t = e.tagName ? e.tagName.toLowerCase() : '';
        if (t === 'button') return 'button';
        if (t === 'a' && e.getAttribute('href')) return 'link';
        if (t === 'input') {
            // 按 HTML-AAM 的隐式 role 映射。绝不能一律兜底成 textbox：
            // hidden/file/color/date 等没有隐式 role，判成 textbox 会生成
            // @RoleElement(role = TEXTBOX)，而 Playwright 的 getByRole 对它们恒 0 命中（静默失效）。
            var ty = (e.getAttribute('type') || 'text').toLowerCase();
            if (ty === 'checkbox') return 'checkbox';
            if (ty === 'radio') return 'radio';
            if (ty === 'submit' || ty === 'button' || ty === 'reset' || ty === 'image') return 'button';
            if (ty === 'range') return 'slider';
            if (ty === 'number') return 'spinbutton';
            if (ty === 'search') return 'searchbox';
            // 无隐式 role（含 hidden）：归为 generic（下游按"无语义角色"回退 CSS）；
            // hidden 元素同时不在 AX 树里，role 定位永远不成立。
            if (ty === 'hidden' || ty === 'file' || ty === 'color'
                    || ty === 'date' || ty === 'time' || ty === 'month'
                    || ty === 'week' || ty === 'datetime-local') return 'generic';
            return 'textbox';
        }
        if (t === 'textarea') return 'textbox';
        if (t === 'select') return e.getAttribute('multiple') != null ? 'listbox' : 'combobox';
        if (/^h[1-6]$/.test(t)) return 'heading';
        if (t === 'img') return 'img';
        if (t === 'nav') return 'navigation';
        if (t === 'main') return 'main';
        if (t === 'table') return 'table';
        if (t === 'li') return 'listitem';
        if (t === 'label') return 'label';
        // 其余隐式 role 按 HTML-AAM 补齐：此前只映射 11 个 tag，dialog / 表格子元素 / 列表容器
        // 等恒为 generic，只能退化成 CSS/结构链。只收「隐式 role 明确且 Playwright getByRole 支持」的映射。
        if (t === 'dialog') return 'dialog';
        if (t === 'progress') return 'progressbar';
        if (t === 'meter') return 'meter';
        if (t === 'details' || t === 'fieldset') return 'group';
        if (t === 'figure') return 'figure';
        if (t === 'form') return 'form';
        if (t === 'header') return 'banner';
        if (t === 'footer') return 'contentinfo';
        if (t === 'aside') return 'complementary';
        if (t === 'article') return 'article';
        // section 只有带可访问名时才成为 region，否则仍是通用容器
        if (t === 'section') {
            return (e.getAttribute('aria-label') || e.getAttribute('aria-labelledby')) ? 'region' : 'generic';
        }
        if (t === 'ul' || t === 'ol') return 'list';
        if (t === 'tr') return 'row';
        if (t === 'td') return 'cell';
        if (t === 'th') return (e.getAttribute('scope') === 'row') ? 'rowheader' : 'columnheader';
        if (t === 'output') return 'status';
        if (t === 'hr') return 'separator';
        return 'generic';
    }

/**
     * 元素是否「状态播报区」（{@code aria-live} / {@code role=status|alert|log}）。
     *
     * <p>这类节点是给读屏器播报「正在加载 / 出错」的公告，<b>不是控件标签</b>，算可访问名时必须跳过。
     * HSBC 的按钮里常驻一个 {@code aria-live} 的 {@code "Loading, please wait."} span：
     * 算进名字会得到 {@code name = "Loading, please wait. Continue"}（字段名 {@code loadingPleaseWaitContinueBtn}），
     * 而点击后标签被 loading 文案顶掉，名字进一步只剩 {@code "Loading, please wait."}——定位器直接失效。
     *
     * <p>必须与 {@code CodegenCdpNodeExtractor} 内自包含脚本的 {@code isStatusRegion} 保持同源（改一处须同步另一处）。
     */
    function isStatusRegion(n) {
        if (!n || !n.getAttribute) return false;
        var live = n.getAttribute('aria-live');
        if (live && String(live).toLowerCase() !== 'off') return true;
        var r = (n.getAttribute('role') || '').toLowerCase();
        return r === 'status' || r === 'alert' || r === 'log';
    }

/**
     * 节点是否被<b>渲染树剔除</b>（同时从可访问性树剔除）：{@code hidden} 属性、
     * {@code aria-hidden="true"}、计算样式 {@code display:none} / {@code visibility:hidden|collapse}。
     *
     * <p>这是 name from content 的通用规则（规范要求跳过隐藏在 AX 树之外的子树），此前只做了
     * status region 一条特例：藏在 {@code d-none} 面板里的错误提示文案会被拼进控件名，
     * 生成的名字在回放时对不上。
     *
     * <p>刻意<b>不</b>排除 {@code .sr-only} / {@code role=presentation}：前者仍在 AX 树里（常是唯一
     * 名字来源），后者只移除语义、子内容仍参与 name from content。
     */
    function isRenderingHidden(n) {
        if (!n || n.nodeType !== 1) return false;
        if (n.hidden) return true;
        if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true;
        if (typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
            try {
                var cs = window.getComputedStyle(n);
                if (cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse')) return true;
            } catch (e) { }
        }
        return false;
    }

/**
     * name from content：拼接后代文本，<b>跳过状态播报区与渲染剔除子树</b>。
     *
     * <p>保留 {@code textContent} 的拼接语义（不额外插入分隔符），只是把无关节点整段剔除——
     * 这样 {@code "<span aria-live>Loading, please wait.</span>Continue"} 得到 {@code "Continue"}。
     */
    function nameTextOf(e) {
        var parts = [];
        (function walk(node) {
            var kids = node.childNodes || [];
            for (var i = 0; i < kids.length; i++) {
                var c = kids[i];
                if (!c) continue;
                if (c.nodeType === 3) { parts.push(c.nodeValue || ''); continue; }
                if (c.nodeType !== 1) continue;
                if (isStatusRegion(c)) continue;
                if (isRenderingHidden(c)) continue;
                walk(c);
            }
        })(e);
        return parts.join('').replace(/\s+/g, ' ').trim();
    }

/**
     * {@code aria-labelledby} 的文本（空格分隔的 id 列表 → 逐个取元素文本拼接）。
     *
     * <p>这是「一类」而非单个：属性值天然可以是多个 id，历史实现只做
     * {@code document.getElementById(e.id)}（恒等于 e 自身，等价于什么都没做），等于把整类命名来源丢掉。
     */
    function labelledByText(e) {
        var ids = (e.getAttribute && e.getAttribute('aria-labelledby') || '').trim();
        if (!ids) return '';
        var parts = [], list = ids.split(/\s+/);
        for (var i = 0; i < list.length; i++) {
            if (!list[i]) continue;
            var n = document.getElementById(list[i]);
            if (!n) continue;
            var t = (n.textContent || '').replace(/\s+/g, ' ').trim();
            if (t) parts.push(t);
        }
        return parts.join(' ').trim();
    }

/**
     * 可访问名（accessible name），按规范优先级：
     * {@code aria-labelledby} → {@code aria-label} → {@code label[for]} → 包裹 label →
     * img[alt] / 提交类控件的 value / caption|legend|figcaption → name from content →
     * {@code placeholder} → {@code title}。
     */
    function accessibleName(e) {
        var by = labelledByText(e);
        if (by) return by;
        var a = e.getAttribute && e.getAttribute('aria-label');
        if (a && a.trim()) return a.trim();
        if (e.id) {
            var l = document.querySelector('label[for="' + (window.CSS ? CSS.escape(e.id) : e.id) + '"]');
            if (l && l.textContent.trim()) return l.textContent.trim();
        }
        // 包裹式 label：文本在祖先里，name from content 只看后代，必须单独处理
        var lb = e.closest ? e.closest('label') : null;
        if (lb && lb !== e && lb.textContent.trim()) return lb.textContent.trim();
        var tag = e.tagName ? e.tagName.toLowerCase() : '';
        if (tag === 'img') {
            var alt = e.getAttribute('alt');
            if (alt && alt.trim()) return alt.trim();
        }
        // 提交类控件的显示值就是它的名字（input[type=submit|button|reset]），此前整类漏掉
        if (tag === 'input') {
            var ty = ((e.getAttribute('type') || 'text') + '').toLowerCase();
            if (ty === 'submit' || ty === 'button' || ty === 'reset') {
                var val = (typeof e.value === 'string') ? e.value.trim() : '';
                if (val) return val;
            }
        }
        // 表格 / 图 / 字段集的名字来源
        var cap = e.querySelector ? e.querySelector('caption, legend, figcaption') : null;
        if (cap) {
            var ct = (cap.textContent || '').replace(/\s+/g, ' ').trim();
            if (ct) return ct;
        }
        // name from content（button/link/heading 等允许从子内容算 name；不截断长度，完整文本才利于 NLS 反查）
        // 跳过状态播报区与渲染剔除子树（见 nameTextOf）。
        var t = nameTextOf(e);
        if (t) return t;
        var ph = e.getAttribute && e.getAttribute('placeholder');
        if (ph && ph.trim()) return ph.trim();
        var title = e.getAttribute && e.getAttribute('title');
        if (title && title.trim()) return title.trim();
        return '';
    }

/** 折叠空白、去换行后的可见文本（截断护栏）。 */
    function normalizedText(e) {
        var t = (e.textContent || '').replace(/\s+/g, ' ').trim();
        return t.length > 240 ? t.substring(0, 240) : t;
    }

/** 关联 <label> 文本（含 label[for] 与包裹 label）。 */
    function labelTextOf(e) {
        if (e.id) {
            var l = document.querySelector('label[for="' + (window.CSS ? CSS.escape(e.id) : e.id) + '"]');
            if (l && l.textContent.trim()) return l.textContent.trim();
        }
        var p = e.parentElement;
        if (p && p.tagName && p.tagName.toLowerCase() === 'label' && p.textContent.trim()) {
            return p.textContent.trim();
        }
        return '';
    }

/**
     * 动态/随机 id 识别：此类 id 每次渲染都会变（Radix、Headless UI、react-select、MUI、antd 等），
     * 直接落进 CSS 选择器会产出「录制时唯一、回放必挂」的定位器。命中即视为无稳定 id，
     * 由调用方降级为 tag:nth-of-type 结构链或 role/name 定位。规则取保守前缀黑名单，避免误伤
     * password / username 这类稳定 id。
     */
    function isDynamicId(id) {
        if (!id || !id.length) return false;
        if (/^_R_/.test(id) || /_R_[A-Za-z0-9]{4,}_/.test(id)) return true; // Radix: _R_kmub7m_ / dropdown-list-_R_kmub7m_
        if (/:r\d+:/.test(id)) return true;                                // Radix v1/v2: :r1:
        if (/^headlessui-/.test(id)) return true;    // Headless UI
        if (/^react-select-/.test(id)) return true;  // react-select
        if (/^mui-\d+$/.test(id)) return true;       // MUI: mui-12345
        // H6：已知框架前缀的序号哪怕只有 1 位也是动态（mat-input-0 / ant-input-1 / el-input_2）。
        // 与 Java FRAMEWORK_GENERATED 白名单同源；通用规则仍要求 ≥4 位，避免误伤 step2 这类语义 id。
        if (/^(el|ant|mat|mui|rc|downshift|ng-tns)[-_][a-z0-9_-]*\d/i.test(id)) return true;
        if (/^[a-z]+(-[a-z]+)*-\d{4,}$/.test(id)) return true; // 通用: 任意段前缀 + ≥4 位数字（antd 类）
        if (/\d{4,}-id$/.test(id)) return true;                // 通用: 段内随机数字 + 字面量 -id 后缀（如 modal-forgot_username_title46223-id）
        if (/^[a-z]+(-[a-z]+)*\d{4,}$/.test(id)) return true;  // 通用: 段前缀 + ≥4 位尾随数字（无连字符，如 listitem1234）
        if (/[0-9a-f]{8,}/i.test(id)) return true;             // 十六进制/哈希 token（如 a1b2c3d4e5 / deadbeef）
        if (/[A-Za-z0-9]{12,}/.test(id)) {                      // 高熵 base62：与 Java isHighEntropy 同口径（≥12 位、≥3 数字、≥5 字母）
            var d = (id.match(/[0-9]/g) || []).length;
            var l = (id.match(/[A-Za-z]/g) || []).length;
            if (d >= 3 && l >= 5) return true;
        }
        return false;
    }

/**
     * 动态 id 的稳定前缀：截掉随机夹心（Radix {@code _R_xxxx_}/ {@code :rN:}、数字后缀）后，
     * 剩余部分在组件语义上稳定（如 {@code dropdown-list-_R_kmub7m_} → {@code dropdown-list-}）。
     * 无稳定前缀时返回空串。
     *
     * <p>已知框架前缀的序号哪怕只有 1~3 位也是生成型（{@code mat-input-3} / {@code ant-input-1}）：
     * 通用规则要求 ≥4 位是为了避开 {@code step2} 这类语义 id，框架前缀可以精确放行。
     * 不补这一档时，这类 id 会完全没有前缀候选，只能退回结构链。
     */
    function stableIdPrefix(id) {
        var m = id.match(/^(.*?)(?:_R_[A-Za-z0-9]{4,}_|:r\d+:|\d{4,}-|-\d{4,}|\d{4,}$|[0-9a-f]{8,})/i);
        if (m && m[1]) return m[1];
        var fw = id.match(/^((?:el|ant|mat|mui|rc|downshift|ng-tns|react-select|headlessui)[-_][a-z0-9_-]*-)\d{1,3}$/i);
        return fw ? fw[1] : '';
    }

/**
     * 动态 id 的稳定后缀：截掉开头随机段（Radix 夹心/`:rN:`/数字段+连字符）后，剩余尾部在组件语义上稳定。
     *
     * <p>两条护栏：
     * <ul>
     *   <li>UUID（{@code 550e8400-e29b-41d4-a716-446655440000}）整串都是随机值，不存在稳定尾段——
     *       否则会产出 {@code [id$="-e29b-41d4-a716-446655440000"]} 这种「看似有语义、实则逐次失效」的选择器；</li>
     *   <li>截断后必须去掉残留的前导分隔符：{@code 550e8400-...} 截掉 hex 段后剩 {@code -e29b-…}，
     *       直接拼进 {@code [id$=…]} 会多出一个运行期不存在的连字符。</li>
     * </ul>
     */
    function stableIdSuffix(id) {
        if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return '';
        var m = id.match(/^(?:_R_[A-Za-z0-9]{4,}_?|:r\d+:|\d{4,}-?|-\d{4,}-?|[0-9a-f]{8,}-?)(.*)$/i);
        return m ? m[1].replace(/^[-_]+/, '') : '';
    }

function attrEsc(v) {
        return String(v).replace(/["\\]/g, function (c) { return '\\' + c; });
    }

/** CSS clip 是否「裁成零尺寸」：rect(t r b l) 四个值全 0（px / % 均可，逗号或空格分隔）。 */
    function isZeroClip(clip) {
        var m = /^rect\(([^)]*)\)$/i.exec(String(clip || '').trim());
        if (!m) return false;
        var parts = m[1].split(/[\s,]+/);
        if (parts.length !== 4) return false;
        for (var i = 0; i < 4; i++) {
            if (!/^0(?:px|%)?$/i.test(parts[i])) return false;
        }
        return true;
    }

/** clip-path 是否「裁成零尺寸」：四边全 0 的 inset / inset(50%) / circle(0) / 全 0 的 polygon。 */
    function isZeroClipPath(cp) {
        var s = String(cp || '').trim().toLowerCase();
        if (!s) return false;
        if (/^inset\(\s*(?:0(?:px|%)?[\s,]*){4}\)$/.test(s)) return true;
        if (/^inset\(\s*0(?:px|%)?\s*\)$/.test(s)) return true;
        if (/^inset\(\s*50%\s*\)$/.test(s)) return true;
        if (/^circle\(\s*0(?:px|%)?\s*(?:at\b[^)]*)?\)$/.test(s)) return true;
        if (/^polygon\(\s*(?:0(?:px|%)?\s+0(?:px|%)?\s*,?\s*)+\)$/.test(s)) return true;
        return false;
    }

/** 可见性判定：hidden、aria-hidden="true"、display:none / visibility:hidden（含祖先，经计算样式）、
 * visibility:collapse、opacity:0（含祖先链，不继承需逐级查）、clip 裁零 / clip-path 裁零、
 * 零尺寸或整体移出视口（响应式/移动端隐藏副本常见）均视为隐藏。
 *
 * <p><b>祖先链必须逐级查 display / visibility</b>（2026-11-11）：{@code getComputedStyle(child).display}
 * 返回的是该元素自身的计算值，父级 {@code display:none} 不会传递下来——只看自身会把「藏在
 * {@code style="display: none;"} 面板里的副本」判成可见。祖先深度上限 10 层（5 层截断会漏判）。
 *
 * <p><b>本函数只回答「渲染是否可见」，不等于「应从候选排除」</b>：{@code class="accessibleHidden"} /
 * {@code .sr-only} 这类元素渲染不可见，但<b>仍在可访问性树里</b>（{@code getByRole} 能命中，往往是唯一的
 * 可访问名来源）。把「不可见」当成「垃圾副本」去排除，等于丢掉无障碍语义。
 * 只有「从渲染树剔除 ⇒ 同时从 AX 树剔除」的形态（{@code display:none} / {@code visibility:hidden} /
 * {@code hidden} 属性 / {@code aria-hidden="true"}）才可以作为排除依据。
 */
function isVisible(e) {
        if (!e || e.nodeType !== 1) return false;
        if (e.hidden) return false;
        if (e.getAttribute && e.getAttribute('aria-hidden') === 'true') return false;
        if (e.style && (e.style.display === 'none' || e.style.visibility === 'hidden')) return false;
        if (typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
            try {
                var cs = window.getComputedStyle(e);
                if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
                if (cs.opacity === '0' || cs.opacity === '0.0' || cs.opacity === '0.00') return false;
                if (cs.clip && isZeroClip(cs.clip)) return false;
                if (cs.clipPath && isZeroClipPath(cs.clipPath)) return false;
                var p = e.parentElement, d = 0;
                while (p && p.nodeType === 1 && d < 10) {
                    var pcs = window.getComputedStyle(p);
                    if (pcs.display === 'none' || pcs.visibility === 'hidden' || pcs.visibility === 'collapse') return false;
                    if (pcs.opacity === '0' || pcs.opacity === '0.0' || pcs.opacity === '0.00') return false;
                    p = p.parentElement; d++;
                }
            } catch (err) { }
        }
        if (typeof e.getBoundingClientRect === 'function') {
            try {
                var r = e.getBoundingClientRect();
                if (!r || (r.width === 0 && r.height === 0)) return false;
                var vw = (typeof window !== 'undefined' && window.innerWidth) || 0;
                var vh = (typeof window !== 'undefined' && window.innerHeight) || 0;
                if (vw > 0 && vh > 0 && (r.right <= 0 || r.bottom <= 0 || r.left >= vw || r.top >= vh)) return false;
            } catch (err) { }
        }
        return true;
    }

/**
     * 匹配总数（<b>含隐藏元素</b>）。
     *
     * <p>Playwright 的 {@code locator(sel)} 不做可见性过滤，strict mode 下多匹配直接抛错，
     * 故唯一性必须按 DOM 全量计数。只数可见会漏掉隐藏的重复副本——典型如隐藏面板里那个
     * 同名 "Continue" 按钮：拾取时被判唯一，运行期面板一显示立刻变成多匹配
     * （2026-11-11：重复面板定位不准的根因）。
     */
    function totalCount(sel) {
        if (!sel) return 0;
        if (Object.prototype.hasOwnProperty.call(__CODEGEN_COUNT_CACHE__, sel)) {
            return __CODEGEN_COUNT_CACHE__[sel];
        }
        var n = 0;
        try { n = document.querySelectorAll(sel).length; } catch (e) { n = 0; }
        __CODEGEN_COUNT_CACHE__[sel] = n;
        return n;
    }

/**
     * 唯一性校验：DOM 全量匹配恰好 1 个（隐藏元素同样参与计数，对齐 Playwright strict mode）。
     * 绝不使用 Playwright 专有可见性伪类（原生 {@code document} 不识别，会抛 SyntaxError）。
     */
    function uniqueSel(sel) {
        return totalCount(sel) === 1;
    }

/**
     * CSS 选择器<b>语法合法性护栏</b>：拦截一切非法选择器，杜绝"未定位到"的畸形串——
     * 典型如把两个属性塞进同一个方括号 {@code [data-i18n="x" data-i18n="x"]}（缺 {@code ][}，属非法 CSS，
     * {@code querySelectorAll} 抛 {@code SyntaxError} 或零匹配）。
     *
     * <p>两层校验：
     * <ul>
     *   <li><b>结构探针（零误伤）</b>：单个 {@code [ ]} 内出现「属性条件 + 空白 + 属性条件」（中间无 {@code ]}）
     *       即非法，直接判废。引号内的空格不算（{@code =} 与下一个 {@code =} 之间无空白），
     *       故 {@code [class*="btn primary"]} 这类合法选择器不受影响。</li>
     *   <li><b>浏览器解析兜底</b>：{@code document.querySelectorAll(sel)} 在语法错误时抛 {@code SyntaxError}，
     *       捕获即判废，覆盖结构探针未穷举的其它畸形形态。</li>
     * </ul>
     *
     * <p>只校验<b>语法</b>，不校验唯一性 / 匹配数量（那由 {@link uniqueSel} 等负责）。本函数为纯防御层：
     * 即便上游构造器出现回归式畸形拼接，{@link cssSel} 也会将其判废并继续走下一层级 / XPath 兜底，
     * 绝不把畸形串写进 {@code CodegenEntry.cssSelector}。
     */
    function validCssSel(sel) {
        if (typeof sel !== 'string' || !sel) return false;
        // 单括号内多属性条件（缺 ][）：[ ...=... 空白 ...=... ]
        if (/\[[^\]]*=[^\]]*\s+[^\]]*=/.test(sel)) return false;
        try {
            document.querySelectorAll(sel);
            return true;
        } catch (e) {
            return false;
        }
    }

/**
     * 动态 id 的 CSS 兜底：优先稳定前缀 {@code tag[id^="…"]}（组件语义前缀，如 {@code dropdown-list-}），
     * 前缀不唯一时再试后缀 {@code $=} / 包含 {@code *=}（去尾部分隔符的核心词）。每个候选都做文档唯一性校验，
     * 唯一才采用 —— 保证生成的选择器回放时命中且不歧义；全部不唯一则返回空串交给结构链兜底。
     *
     * <p><b>必须带标签</b>：动态 id 的稳定片段通常是<b>组件级</b>前缀（React {@code useId}、Radix 组件名），
     * 同一组件里的触发器、列表框、每个选项共享它。裸 {@code [id^="dropdown-list-"]} 现场一次命中 4 个
     * （语言按钮 + 3 个语言选项）；{@code button[id^="dropdown-list-"]} 只剩按钮本身。
     *
     * @param id  元素 id
     * @param tag 元素标签（可选；非法标签名会被忽略，退化为原来的裸属性选择器）
     */
    function dynamicIdFallbackSel(id, tag) {
        var head = '';
        if (typeof tag === 'string' && /^[a-z][a-z0-9-]{0,15}$/.test(tag.toLowerCase())) {
            head = tag.toLowerCase();
        }
        var prefix = stableIdPrefix(id);
        if (prefix) {
            var byPrefix = head + '[id^="' + attrEsc(prefix) + '"]';
            if (uniqueSel(byPrefix)) return byPrefix;
        }
        var suffix = stableIdSuffix(id);
        if (suffix) {
            var bySuffix = head + '[id$="' + attrEsc(suffix) + '"]';
            if (uniqueSel(bySuffix)) return bySuffix;
        }
        var core = (prefix || suffix).replace(/^[-_]+|[-_]+$/g, '');
        if (core) {
            var byCore = head + '[id*="' + attrEsc(core) + '"]';
            if (uniqueSel(byCore)) return byCore;
        }
        return '';
    }

/**
 * 资源 URL 锚点池：标签 → 承载 URL 的属性（同类问题一次覆盖，新增标签只加一行）。
 *
 * <p>含 {@code a[href]}：文档链接（PDF/指南）尾段是语义文件名，比 {@code :nth-of-type} 稳定得多；
 * 与 SPA 路由的区分由 {@link resourceUrlTail} 负责——{@code javascript:/#/mailto:} 等返回空串直接跳过，
 * 只有形如 {@code .../BIB_Registration_user_guide_EN.pdf} 的路径尾段才进锚点池，并复用
 * {@link srcLocaleNeutralPrefix} 去掉尾部语言段，使 {@code a[href*="BIB_Registration_user_guide"]}
 * 在 en/zh-HK/zh-CN 三语下都命中（真实 HSBC 注册页两个 "Click here" 即靠此唯一定位）。
 */
    var RESOURCE_URL_ATTRS = {
        a: ['href'], img: ['src'], video: ['poster', 'src'], audio: ['src'], source: ['src'],
        embed: ['src'], object: ['data'], form: ['action'], track: ['src']
    };

/** 资源 URL 的尾部文件名（img.src / video.poster / form.action … 共用）；非路径型 URL 返回空串。 */
    function resourceUrlTail(url) {
        var s = String(url || '').trim();
        if (!s) return '';
        if (/^(javascript:|#|mailto:|tel:|data:|blob:)/i.test(s)) return '';
        return srcTail(s);
    }

/** 取 src 尾部文件名（URL 末段，去 query/hash）；data URI / 空值返回空串。 */
    function srcTail(s) {
        if (!s) return '';
        s = String(s).trim();
        if (s.indexOf('data:') === 0) return '';
        var q = s.indexOf('?'); if (q >= 0) s = s.substring(0, q);
        var h = s.indexOf('#'); if (h >= 0) s = s.substring(0, h);
        var sl = s.lastIndexOf('/'); if (sl >= 0) s = s.substring(sl + 1);
        return s.length >= 3 ? s : '';
    }

var SRC_TRAILING_LOCALE = /^(.{4,}?)[._-](?:en|zh|tc|sc|hk|cn|tw|ja|jp|ko|kr|fr|de|es|pt|it|nl|ru|ar|th|vi|id|ms|hi|tr|pl|sv|da|fi|no|cs|el|he|hu|ro|sk|uk)(?:[._-](?:us|gb|uk|hk|cn|tw|sg|au|ca|in|jp|kr|de|fr|es|pt|br|mx|it|nl|ru|ae|sa|th|vn|id|my|tr|pl|hans|hant))?$/i;

/**
 * 语言无关的 {@code src} 文件名前缀：文件名尾部带语言/地区段（{@code _EN} / {@code _zh-HK} /
 * {@code .en_US}）时返回该段<b>之前</b>的部分，否则返回空串。
 *
 * <p>动机：HSBC 图片按语言分文件——{@code img_username_EN.png} / {@code img_username_ZH.png} /
 * {@code img_username_TC.png}。用 {@code [src$="img_username_EN.png"]} 定位，用户一切语言整条就失效。
 * 改成 {@code img[src*="img_username"]} 可覆盖全部语言变体。
 *
 * <p>只吃<b>最后一个</b>语言段：{@code Search_HSBC_HK_Business_Express_EN} → 保留到
 * {@code Search_HSBC_HK_Business_Express}（中间 {@code _HK} 属业务名）。
 * 前缀 &lt; 4 字符不归一化（{@code *=} 过宽，易在日后资源增多时误命中）。
 * 新增语言/地区只改 {@code SRC_TRAILING_LOCALE} 一处。
 */
function srcLocaleNeutralPrefix(tail) {
        if (!tail) return '';
        var stem = String(tail).replace(/[.][A-Za-z0-9]{1,5}$/, '');
        var m = SRC_TRAILING_LOCALE.exec(stem);
        if (!m) return '';
        var prefix = m[1].replace(/[._-]+$/, '');
        return prefix.length >= 4 ? prefix : '';
    }

/** CSS Modules 类名尾 hash：{@code DropdownList_dropdown-list__uZDO8 → DropdownList_dropdown-list}。 */
    function cssModuleStableToken(t) {
        var m = /^(.*)__([A-Za-z0-9]{4,8})$/.exec(t || '');
        if (!m || !m[1]) return t;
        var h = m[2];
        // 4~8 位混合大小写+数字（webpack/css-loader 常见）或短 hex 片段，都是构建期 hash。
        var mixedHash = /[A-Z]/.test(h) && /[a-z]/.test(h) && /[0-9]/.test(h);
        var hexHash = /^[0-9a-f]{4,8}$/i.test(h) && /[0-9]/.test(h);
        return (mixedHash || hexHash) ? m[1] : t;
    }

/** class 里的稳定类名（空格切分，滤掉框架随机 token 与过短碎片）。 */
    function stableClassTokens(cls) {
        var out = [], seen = {};
        if (!cls) return out;
        var raw = String(cls).trim().split(/\s+/);
        for (var i = 0; i < raw.length; i++) {
            var t = cssModuleStableToken(raw[i]);
            if (t.length < 3) continue;
            // 随机 token 判据与 id / 属性值同源（RAND_RE）：此前 class 自有一套更宽的正则，导致
            // 同一字符串「作 id 判随机、作 class 判稳定」（如 aZ3kM9xQ），且会把 container 这类
            // 长语义类名当 hash 删掉（/^[a-z0-9]{8,}$/ 的误伤）。
            if (RAND_RE.test(t)) continue;                          // Radix 夹心 / 数字段 / 长 hash / 高熵 base62
            if (/^(css|sc)-[a-z0-9]{4,}$/i.test(t)) continue;      // Emotion css-xxx
            if (/^[a-z]{16,}$/.test(t)) continue;                   // 无数字的长纯字母 hash（RAND_RE 无法判定）
            if (seen[t]) continue;
            seen[t] = true;
            out.push(t);
        }
        return out;
    }

/**
     * 共享「随机属性值/动态段」判定（单一事实来源，被 {@link attrValueSegments} 与 {@link stableAttrs} 复用，避免两处正则漂移）。
     * 命中即视为随机段：Radix 夹心、React useId、日期/版本号、框架自增序号、UUID、十六进制/leet hash，
     * 以及高熵 base62 token（≥12 位、≥3 数字、≥5 字母）。规则与 Java {@code SelectorStability} 对齐。
     */
    // 动态值规则与 Java SelectorStability 对齐：UUID / 日期 / 版本 / 框架序号 / hex / leet hex / 高熵。
    // 高熵阈值由 8 提到 12，并要求 ≥3 数字 + ≥5 字母，避免把 camelCase 语义名误判成 hash。
    // Radix 夹心不要求尾随下划线：{@code _R_kmub7m}（id 恰好以随机段结尾）同样是生成值。
    // ⚠ 本正则必须保持<b>无捕获组</b>：{@code attrValueSegments} 用 {@code split(rand)} 切分，
    //    一旦出现捕获组，split 结果会混入匹配片段本身，下标错位、op 判成 '^=' / '$=' 全错。
    var RAND_RE = /_R_[A-Za-z0-9]{4,}|:r\d+:|\d{4,}-|-\d{4,}|\d{6,}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|^\d{4}[-_]\d{1,2}[-_]\d{1,2}(?:[T ]\d{1,2}:\d{2}(?::\d{2})?)?$|v?\d+\.\d+\.\d+(?:[-+][A-Za-z0-9.]+)?|^(?:ember|ext-gen|gwt-|yui_|j_id_|__bvid__|react-select-|headlessui-|radix-|rc-|downshift-|ng-tns-|_ngcontent-|el-|ant-|mat-|mui-)[A-Za-z0-9_:\-]*\d+.*$|^(?:css|sc)-[a-z0-9]{4,}$|^\d+-\d+$|(?=(?:[A-Za-z0-9]*[0-9]){3})(?=(?:[A-Za-z0-9]*[A-Za-z]){5})[A-Za-z0-9]{12,}|(?=[0-9a-f]{4,7}$)(?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{4,7}|(?=[0-9a-fo]{6,}$)(?=[0-9a-fo]*[0-9])[0-9a-fo]{6,}|[0-9a-f]{8,}/i;

/** 属性值稳定段：值无随机段 → 精确(=)；含随机段 → 输出每段真实连续文本的 ^= / *= / $=，
 * 不再把非连续片段 join(' ') 拼成页面上不存在的伪值（abc_R_xxx_def → "abc def"）。 */
function attrValueSegments(v) {
        if (!v) return [];
        v = String(v).trim();
        if (!v || v.length > 40) return [];
        var rand = RAND_RE;
        if (!rand.test(v)) return [{ op: '=', seg: v }];
        var parts = v.split(rand);
        var out = [];
        for (var i = 0; i < parts.length; i++) {
            var seg = (parts[i] || '').replace(/^[-_ :]+|[-_ :]+$/g, '');
            if (seg.length < 2 || seg.length > 40 || rand.test(seg)) continue;
            var op = i === 0 ? '^=' : (i === parts.length - 1 ? '$=' : '*=');
            var duplicate = false;
            for (var j = 0; j < out.length; j++) {
                if (out[j].op === op && out[j].seg === seg) { duplicate = true; break; }
            }
            if (!duplicate) out.push({ op: op, seg: seg });
        }
        return out;
    }

/**
     * 状态类 ARIA：值恒为 {@code true}/{@code false}/枚举态，页面上到处都是
     * （{@code aria-hidden="true"} 遍布装饰节点与隐藏副本）。用它当定位锚点<b>毫无区分度</b>：
     * 唯一性只能靠再叠 {@code :nth-of-type} 补位来凑，产物「看起来唯一」却只在拾取那一刻的 DOM 成立。
     *
     * <p>与 Java 侧 {@code CodegenScorer#ARIA_STATE_ONLY} 完全同口径（那边规定「只允许进组合、
     * 绝不生成独立候选」）；页面侧若不同口径，就会把 {@code :has(hr[aria-hidden="true"])} 这种
     * 空语义锚点当"稳定锚点"喂给打分器，正是 2026-11-16 「第一个 Continue 定位回放不可用」的成因。
     * 身份类 ARIA（{@code aria-label}/{@code aria-labelledby}/{@code aria-describedby}/
     * {@code aria-roledescription}/{@code aria-placeholder}）不在此列，仍是合法锚点。
     */
    var STATE_ONLY_ARIA = {
        'aria-hidden': 1, 'aria-modal': 1, 'aria-expanded': 1, 'aria-selected': 1, 'aria-checked': 1,
        'aria-pressed': 1, 'aria-disabled': 1, 'aria-invalid': 1, 'aria-readonly': 1, 'aria-required': 1,
        'aria-busy': 1, 'aria-multiselectable': 1, 'aria-grabbed': 1, 'aria-dropeffect': 1,
        'aria-orientation': 1, 'aria-haspopup': 1, 'aria-live': 1, 'aria-atomic': 1, 'aria-relevant': 1,
        'aria-sort': 1, 'aria-valuemax': 1, 'aria-valuemin': 1, 'aria-valuenow': 1
    };

/** 纯装饰/无语义标签：作为 {@code :has()} 锚点没有任何业务区分度（{@code hr} 只是分隔线）。 */
    var DECORATIVE_TAGS = {
        'hr': 1, 'br': 1, 'script': 1, 'style': 1, 'meta': 1, 'link': 1, 'source': 1, 'track': 1, 'wbr': 1
    };

/**
     * 状态 / 布尔属性：值随页面状态变化（{@code aria-expanded}、{@code data-state}），
     * 或本身只是存在性标记（{@code hidden}、{@code disabled}、{@code style=""}）。
     *
     * <p>它们进锚点池但固定最低档：能唯一命中，但语义上标识的是「当前处于什么状态」而非「这是哪个区块」，
     * 页面推进后值可能变。真正的判据仍是数据/文案类属性（{@code data-i18n}、{@code data-testid}、{@code name}…）。
     */
    var STATE_ATTRS = {
        'style': 1, 'hidden': 1, 'disabled': 1, 'readonly': 1, 'required': 1, 'multiple': 1,
        'selected': 1, 'open': 1, 'checked': 1, 'novalidate': 1, 'tabindex': 1, 'autofocus': 1,
        'data-state': 1, 'data-status': 1, 'data-active': 1, 'data-selected': 1, 'data-open': 1,
        'data-collapsed': 1, 'data-expanded': 1, 'data-loading': 1, 'data-disabled': 1, 'data-visible': 1
    };

/** 状态/存在性属性判定（状态属性表 + 状态类 ARIA 的单一判据，三处调用共用，避免口径漂移）。 */
    function isStateAttr(name) {
        return !!(STATE_ATTRS[name] || STATE_ONLY_ARIA[name]);
    }

/**
 * 锚点属性优先级（越小越优先）：<b>语义身份 > 通用属性 > 状态/存在性</b>。
 *
 * <p>这是「一类问题」的统一解法：不再按属性名白名单挑锚点，而是让<b>所有属性</b>进候选池，
 * 由这里的档位决定尝试顺序，最终唯一性由 Playwright 引擎裁决。换一个属性（{@code title}、
 * {@code aria-labelledby}、{@code data-state}、任意自定义属性）都不需要再改代码。
 */
    /** 是否 URL/path 类属性（值可能带 ?query/#hash，需做语言中性化）。 */
    function isUrlAttr(name) {
        return name === 'href' || name === 'action' || name === 'formaction'
            || name === 'data-url' || name === 'data-href' || name === 'data-link'
            || name === 'poster' || name === 'cite' || name === 'srcset'
            || name === 'background' || name === 'xlink:href' || name === 'data';
    }
    /**
     * URL 属性值的「语言中性前缀」：返回 query/hash 之前的稳定 path；
     * 若 path 为空（值本身只有 query）则返回空串表示不可用。非 URL 属性原样返回。
     *
     * <p>例：{@code /portalserver/tokenReplacement?lang=en_US} → {@code /portalserver/tokenReplacement}，
     * 切到 zh-HK 后锚点前缀不变。整段 query 都剥掉（而非按个删参数）：query 里的参数名/顺序本身也随
     * 服务端版本漂移，path 才是稳定身份。
     */
    function urlStablePrefix(name, value) {
        if (!isUrlAttr(name)) return value;
        var cut = value.length;
        var q = value.indexOf('?');
        var h = value.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        var path = value.slice(0, cut);
        return path || '';
    }

function attrAnchorPriority(name) {
        if (name === 'data-testid') return 0;
        if (name === 'data-i18n') return 1;
        if (name === 'name') return 2;
        if (name.indexOf('data-') === 0) return 4;
        if (name === 'aria-label' || name === 'aria-labelledby' || name === 'aria-describedby') return 6;
        if (name === 'title' || name === 'alt' || name === 'placeholder' || name === 'for'
            || name === 'type' || name === 'role' || name === 'scope' || name === 'colspan') return 8;
        if (isStateAttr(name)) return 40;
        return 10;
    }

/** 锚点段里的属性名（`[attr="v"]` / `tag[attr="v"]` / `#id` → 小写属性名，`#id` 返回 `id`）。 */
    function segAttrName(seg) {
        if (!seg) return '';
        if (seg.charAt(0) === '#') return 'id';
        // 兼容 = / ^= / $= / *=：URL 属性剥 query 后用 ^= 前缀匹配，属性名仍要能识别（去重/优先级用）。
        var m = /\[\s*([A-Za-z_:][A-Za-z0-9_:.\-]*)\s*(?:\^|\$|\*)?=/.exec(seg);
        return m ? m[1].toLowerCase() : '';
    }

/** 该锚点段是否属状态/存在性档（值可变，或空值存在性）——统一由属性名与值判定。 */
    function isStateAnchorSeg(seg) {
        var name = segAttrName(seg);
        if (!name) return false;
        if (isStateAttr(name)) return true;
        var m = /=\"\s*\]/.exec(seg);
        return !!m;   // 空值 = 存在性锚点
    }

/** 稳定属性候选（id/class/style/src 各走专档）：值非空且 ≤40 字符、非纯数字长串；含随机段的属性不再丢弃，
 * 标 rand=1（值用 ^=/*=$= 变体）；稳定（rand=0）排前、按文档顺序，上限 6。 */
function stableAttrs(e, withState) {
        var out = [], seen = {};
        var attrs = e.attributes;
        if (!attrs) return out;
        var rand = RAND_RE;
        for (var i = 0; i < attrs.length; i++) {
            var a = attrs[i];
            var n = a.name;
            // H2：value（输入框当前值/余额）、title/placeholder/aria-label 等文案属性随语言与用户输入漂移，
            // 绝不进锚点池（多语言下 [title="…"] 会胜出）。id/class/src 走各自专档，value 直接排除。
            if (n === 'id' || n === 'class' || n === 'src' || n === 'value') continue;
            var state = isStateAttr(n);
            var v = (a.value == null) ? '' : String(a.value);
            v = v.trim();
            // URL 类属性：整段 query/hash 随语言/会话/租户漂移，剥掉后只用稳定 path 做 ^= 前缀匹配。
            // 例：href="/portalserver/tokenReplacement?lang=en_US" → path="/portalserver/tokenReplacement"，
            // 切到 zh-HK 后前缀不变（属性候选仍是原始整值，供需要精确匹配的场景使用）。
            var urlPrefix = isUrlAttr(n) ? urlStablePrefix(n, v) : '';
            var usePrefix = !!(urlPrefix && urlPrefix !== v);
            if (usePrefix) v = urlPrefix;   // 锚点池用中性 path，配 ^= 前缀匹配
            // 非空 style 不猜：`display:block` / `; display: none` 之类随组件版本漂移。
            // 空值（`style=""`）作为「存在性锚点」保留，见下。
            if (n === 'style' && v) continue;
            if (!v) {
                // 空值只在锚点池里、且只收状态/布尔属性（`style=""`、`hidden=""`、`readonly=""`…）：
                // 其它属性的空值（`alt=""`、`value=""`）遍布全站，零区分度。
                if (!withState || !state || seen[n]) continue;
                seen[n] = true;
                out.push({ name: n, value: '', rand: 0, pri: 40, state: 1 });
                continue;
            }
            if (v.length > (withState ? 60 : 40)) continue;
            if (/^[\d.,-]+$/.test(v) && v.length > 6) continue;
            if (!withState && state) continue;
            if (seen[n]) continue;
            seen[n] = true;
            out.push({
                name: n, value: v, rand: rand.test(v) ? 1 : 0,
                pri: withState ? attrAnchorPriority(n) : 0,
                state: state ? 1 : 0,
                prefix: usePrefix ? 1 : 0   // URL 属性已剥 query ⇒ 生成 ^= 前缀匹配
            });
        }
        out.sort(function (x, y) { return (x.pri - y.pri) || (x.rand - y.rand); });
        if (out.length > 6) out.length = 6;
        return out;
    }

/**
     * 单节点的「属性锚点候选段」（按 attrAnchorPriority 排序；withState 时状态/存在性锚点排最后）。
     *
     * <p><b>锚点收集的唯一事实来源</b>：{@link descendantAnchorsOf} / {@link descendantAnchorCandidates}
     * / {@link scopeUnderUniqueAncestor} 此前各写一遍「取哪个属性」，口径漂移（一处含状态锚点、
     * 一处不含、一处不排序），同一元素在不同兜底层会选到不同属性。新增属性只需在
     * {@link attrAnchorPriority} 定档，这里自动跟随。
     */
    function anchorSegsOf(n, withState) {
        var out = [], states = [];
        if (!n || !n.attributes) return out;
        var attrs = stableAttrs(n, !!withState);
        for (var i = 0; i < attrs.length; i++) {
            if (attrs[i].rand) continue;
            var op = attrs[i].prefix ? '^=' : '=';
            var seg = '[' + attrs[i].name + op + '"' + attrEsc(attrs[i].value) + '"]';
            if (isStateAnchorSeg(seg)) {
                if (withState) states.push({ seg: seg, state: 1 });
                continue;
            }
            out.push({ seg: seg, state: 0 });
        }
        return out.concat(states);
    }

/** 单节点的最佳锚点段（稳定 id 优先；动态 id 由调用方走 {@link dynamicIdFallbackSel}）。 */
    function bestAnchorSeg(n, withState) {
        if (!n) return { seg: '', state: 0 };
        if (n.id && !isDynamicId(n.id)) {
            return { seg: '#' + (window.CSS ? CSS.escape(n.id) : n.id), state: 0 };
        }
        var list = anchorSegsOf(n, withState);
        return list.length ? list[0] : { seg: '', state: 0 };
    }

/** 可见匹配计数（唯一性之外，用于识别"一组元素"场景）。 */
    function visibleCount(sel) {
        try {
            if (!sel) return 0;
            if (Object.prototype.hasOwnProperty.call(__CODEGEN_VISIBLE_COUNT_CACHE__, sel)) {
                return __CODEGEN_VISIBLE_COUNT_CACHE__[sel];
            }
            var nodes = document.querySelectorAll(sel), n = 0;
            for (var i = 0; i < nodes.length; i++) if (isVisible(nodes[i])) n++;
            __CODEGEN_VISIBLE_COUNT_CACHE__[sel] = n;
            return n;
        } catch (e) { return 0; }
    }

/** 组内索引：候选在父下同 tag 兄弟中的第 k 个（1 起），产出 {@code sel:nth-of-type(k)}；无父/无 tag 返回空串。 */
    function groupIndexSel(sel, el) {
        var parent = el && el.parentElement;
        if (!parent || !el.tagName) return '';
        var tag = el.tagName.toLowerCase();
        var k = 0, sibs = parent.children || [];
        for (var i = 0; i < sibs.length; i++) {
            var c = sibs[i];
            if (c && c.nodeType === 1 && c.tagName && c.tagName.toLowerCase() === tag) {
                k++;
                if (c === el) return sel + ':nth-of-type(' + k + ')';
            }
        }
        return '';
    }

/**
 * 隐藏副本 class 工具类词表 + Bootstrap 响应式断点（供 {@link HIDDEN_EXCLUDES} 生成判别符）。
 *
 * <p><b>这是一类问题，不是五个字面量</b>：能表达「该副本被隐藏」的形态有 class 工具类
 * （{@code d-none} / {@code hide} / {@code hidden} / {@code invisible}）、Bootstrap 响应式变体
 * （{@code d-sm-none} …）。逐条硬编码必漏，故词表化，新增工具类只需加进本数组。
 *
 * <p>词表必须在 {@link HIDDEN_EXCLUDES} <b>之前</b>声明——后者是立即执行的 IIFE，
 * 依赖这两个常量已完成初始化（否则注入期即抛 ReferenceError，整个脚本不生效）。
 */
var HIDDEN_CLASS_TOKENS = ['d-none', 'hide', 'hidden', 'is-hidden', 'u-hidden', 'invisible'];
var HIDDEN_RESPONSIVE_BREAKPOINTS = ['sm', 'md', 'lg', 'xl', 'xxl'];

/** 隐藏副本判别符（按优先级）：class 工具类 × 响应式变体 + ARIA + 布尔属性 + 行内 style。 */
var HIDDEN_EXCLUDES = (function () {
        var out = [];
        for (var i = 0; i < HIDDEN_CLASS_TOKENS.length; i++) out.push(':not(.' + HIDDEN_CLASS_TOKENS[i] + ')');
        for (var j = 0; j < HIDDEN_RESPONSIVE_BREAKPOINTS.length; j++) {
            out.push(':not(.d-' + HIDDEN_RESPONSIVE_BREAKPOINTS[j] + '-none)');
        }
        out.push(':not([aria-hidden="true"])');
        out.push(':not([hidden])');
        out.push(':not([style*="display: none"])');
        out.push(':not([style*="display:none"])');
        out.push(':not([style*="visibility: hidden"])');
        out.push(':not([style*="visibility:hidden"])');
        return out;
    })();
// N-09/O-05：一次查询取交集——所有 :not(...) 判别符拼接后只发一次 totalCount，
// 循环逐条试会把 12 个排除符变成 12 次全文档查询。
var HIDDEN_EXCLUDES_ALL = HIDDEN_EXCLUDES.join('');

/**
 * 给作用域祖先段附加「排除隐藏副本」判别符，只有一个组合判别符，返回更窄者；无则空串。
 * <p>覆盖本项目常见的隐藏模态/面板形态：自身或容器带 {@code d-none}（Bootstrap/Tailwind）、{@code aria-hidden="true"}、
 * {@code hidden} 属性、行内 {@code display:none}。仅当附加后该段确实更窄（{@code totalCount} 下降）才采纳，
 * 组合后的<b>全局唯一性</b>由调用方复核——不破坏 Playwright strict mode。
 */
function scopeSegExcludingHidden(seg) {
        if (!seg) return '';
        var s2 = seg + HIDDEN_EXCLUDES_ALL;
        // 仅在「判别符确实剔除了隐藏副本（总匹配下降且仍 >0）」时采纳，避免误把可见副本也排除。
        var c2 = totalCount(s2);
        return (c2 > 0 && c2 < totalCount(seg)) ? s2 : '';
    }

/**
 * 祖先作用域收窄（隐藏副本短路的补丁）。
 *
 * <p>当候选 {@code sel} 只因「隐藏副本」全量非唯一、且同级 {@code :nth-of-type} 无法区分（目标在父级内是唯一同 tag
 * 元素、没有同级兄弟）时，把 {@code sel} 挂到最近的、能让「组合选择器全量计数 === 1」的祖先作用域上，例如
 * {@code .modal-abc button[aria-label="Close"]} 或 {@code div:nth-of-type(2) button[aria-label="Close"]}。
 *
 * <p><b>关键约束</b>：只接受组合后全量唯一的结果——既解除隐藏副本导致的短路，又不破坏 Playwright strict mode
 * （绝不引入 2026-11-11 重复面板 bug：隐藏面板一旦显示立刻变多匹配的回归）。祖先段在此函数内<b>自包含计算</b>，
 * 不回调 {@link attrFallbackSel}（避免与 {@link uniqueOrGroup} 互为递归）；祖先段优先稳定 id → 动态 id 前缀/包含
 * → 单稳定 class token → 单稳定属性 → 兜底 {@code :nth-of-type}（位置），由内向外逐级尝试。
 *
 * <p><b>子元素锚点</b>：当 {@code sel} 本身不是 {@code :has} 形式时，候选集额外叠加「后代锚点」候选
 * （{@link descendantAnchorCandidates}）——在全局同类元素众多、目标自身属性被隐藏副本淹没时，按钮内的子元素
 * （如图标 {@code span[data-i18n="X"]}）往往更精确；它们同样只在「组合后全量唯一」时才会被接受。
 */
/** 活动覆盖层（dialog / modal / popover / portal）的唯一作用域段；只取仍位于 AX/渲染树中的顶层容器。 */
    function activeOverlaySeg(e) {
        var n = e && e.parentElement, guard = 0;
        while (n && n.nodeType === 1 && guard++ < 12) {
            var tag = n.tagName ? n.tagName.toLowerCase() : '';
            var role = n.getAttribute ? n.getAttribute('role') : '';
            var modal = role === 'dialog' && n.getAttribute('aria-modal') === 'true';
            var nativeDialog = tag === 'dialog' && !!n.open;
            var popover = false;
            try { popover = typeof n.matches === 'function' && n.matches(':popover-open'); } catch (err) { }
            var tid = n.getAttribute ? n.getAttribute('data-testid') : '';
            var looksLikeOverlay = tid && /overlay|portal|modal|dialog|popup/i.test(tid);
            if (!modal && !nativeDialog && !popover && !looksLikeOverlay) {
                n = n.parentElement;
                continue;
            }
            var seg = '';
            if (n.id && !isDynamicId(n.id)) {
                seg = '#' + (window.CSS ? CSS.escape(n.id) : n.id);
            } else if (tid) {
                seg = '[data-testid="' + attrEsc(tid) + '"]';
            } else if (modal) {
                seg = '[role="dialog"][aria-modal="true"]';
            } else if (nativeDialog) {
                seg = 'dialog[open]';
            } else if (popover) {
                seg = '[popover]:popover-open';
            }
            if (seg && uniqueSel(seg)) return seg;
            n = n.parentElement;
        }
        return '';
    }

/** 歧义时预计算的稳定作用域 CSS：活动覆盖层优先，其次通用祖先作用域；全量唯一才返回。 */
    function scopedCssSel(e, sel) {
        if (!e || !sel || uniqueSel(sel)) return '';
        var overlay = activeOverlaySeg(e);
        if (overlay) {
            var scoped = overlay + ' ' + sel;
            if (uniqueSel(scoped)) return scoped;
        }
        var ancestor = scopeUnderUniqueAncestor(sel, e);
        return (ancestor && uniqueSel(ancestor)) ? ancestor : '';
    }

function scopeUnderUniqueAncestor(sel, e) {
        if (!sel || !e) return '';
        // 活动覆盖层优先于普通祖先：overlay/portal/dialog 的 data-testid、aria-modal、dialog[open]
        // 是 UI 上下文边界，比就近布局 div 更能表达「当前用户正在操作哪一层」。
        var active = activeOverlaySeg(e);
        if (active) {
            var c0 = descendantAnchorCandidates(e);
            var ac = [sel].concat(c0.plain.slice(0, 4), c0.hard.slice(0, 2));
            for (var ai = 0; ai < ac.length; ai++) {
                var as = active + ' ' + ac[ai];
                if (uniqueSel(as)) return as;
            }
        }
        // R7-08/O-01：候选分批。第一批保留加固位（纯 :has 4 + AND 加固 2），
        // 常规页面第一批即命中；只有不唯一时才发第二批，纯 :has ≥7 也不再把加固层挤掉。
        var c = descendantAnchorCandidates(e);
        var b1 = [sel].concat(c.plain.slice(0, 4), c.hard.slice(0, 2));
        var hit = tryScopeCandidates(b1, e);
        if (hit) return hit;
        var b2 = c.plain.slice(4, 8).concat(c.hard.slice(2, 6));
        return b2.length ? tryScopeCandidates(b2, e) : '';
    }

/** 对一批候选逐祖先尝试；命中即返回，彻底不命中返回空串。 */
function tryScopeCandidates(cands, e) {
        var n = e.parentElement;
        var guard = 0;
        while (n && n.nodeType === 1 && guard++ < 12) {
            var t = n.tagName ? n.tagName.toLowerCase() : '';
            if (!t || t === 'html') break;
            var seg = '';
            if (n.id && !isDynamicId(n.id)) {
                seg = '#' + (window.CSS ? CSS.escape(n.id) : n.id);
            } else if (n.id) {
                var pf = dynamicIdFallbackSel(n.id, t);
                if (pf) seg = pf;
            }
            if (!seg && t) {
                var cls = (typeof n.className === 'string') ? n.className : '';
                var toks = stableClassTokens(cls);
                for (var i = 0; i < toks.length && !seg; i++) {
                    var ts = t + '[class*="' + attrEsc(toks[i]) + '"]';
                    if (uniqueSel(ts)) seg = ts;
                }
            }
            if (!seg && t) {
                var aSegs = anchorSegsOf(n, false);
                for (var a = 0; a < aSegs.length && !seg; a++) {
                    var as = t + aSegs[a].seg;
                    if (uniqueSel(as)) seg = as;
                }
            }
            if (!seg) {
                var f = fallbackSeg(n);
                if (f) seg = f;
            }
            if (seg) {
                var isDirectParent = (n === e.parentElement);
                for (var c = 0; c < cands.length; c++) {
                    var combined = seg + ' ' + cands[c];
                    if (uniqueSel(combined)) return combined;
                    if (isDirectParent) {
                        var childCombined = seg + ' > ' + cands[c];
                        if (uniqueSel(childCombined)) return childCombined;
                        var parentRefined = scopeSegExcludingHidden(seg);
                        if (parentRefined) {
                            var prc = parentRefined + ' > ' + cands[c];
                            if (uniqueSel(prc)) return prc;
                        }
                    }
                    if (visibleCount(combined) === 1) {
                        var refined = scopeSegExcludingHidden(seg);
                        if (refined) {
                            var rc = refined + ' ' + cands[c];
                            if (uniqueSel(rc)) return rc;
                        }
                    }
                }
            }
            n = n.parentElement;
        }
        return '';
    }

/**
 * 唯一或组内索引。
 *
 * <p>① 全量唯一（含隐藏）直接用；② 否则只要存在「有限个可见匹配」就尝试 {@code :nth-of-type(k)} 收窄，
 * 再用全量计数复核。② 的下界是 {@code > 0} 而非 {@code > 1}：隐藏面板 + 可见面板各一个同名
 * "Continue" 时可见计数只有 1（旧逻辑直接放弃 → 退化成长结构路径），组内索引能稳定收窄。
 */
function uniqueOrGroup(sel, e, allowScope) {
        if (allowScope === undefined) allowScope = true;
        if (!sel || !e) return '';
        if (uniqueSel(sel)) return sel;
        if (!allowScope) return '';
        var cnt = visibleCount(sel);
        if (cnt > 0 && cnt <= 10) {
            var g = groupIndexSel(sel, e);
            if (g && uniqueSel(g)) return g;
            // 隐藏副本导致的非唯一：尝试祖先作用域收窄（组合后须仍全量唯一，严格模式安全）。
            var sc = scopeUnderUniqueAncestor(sel, e);
            if (sc) return sc;
            // 祖先作用域也失效时（隐藏副本与可见副本祖先结构相同）：本层自身即「可见命中恰 1」，
            // 直接用排除隐藏副本的判别符收窄本层自身段，恢复 strict mode 唯一性（如可见模态 div.forgot-x:not(.d-none)）。
            if (cnt === 1) {
                var refined = scopeSegExcludingHidden(sel);
                if (refined) return refined;
            }
        }
        return '';
    }

/**
     * 目标元素属性兜底（在结构链之前）：无 id / 动态 id 无法唯一时，先试
     * {@code img[src$="文件名"]}、稳定 class token / class 双 token AND，然后按「最稳定优先」用属性：
     * ① 稳定属性（值无随机段）精确 {@code [name="value"]}；② 稳定属性双→三精确 AND；③ 含随机值属性
     * 用开头 {@code ^=}、包含 {@code *=}、结尾 {@code $=} 变体（段自身无随机值）；④ 组合层：单属性仍
     * 不唯一时多个属性共同定位——稳定属性精确 AND 随机变体（最稳定优先）、随机变体 × 随机变体 AND。
     * 每个候选先做可见唯一性校验——唯一即采用；可见不唯一（一组元素）时取组内索引；全部失败返回空串交给结构链/XPath。
     *
     * <p>{@code allowScope} 控制是否允许在「自身选择器不可见唯一」时挂到祖先作用域收窄
     * （见 {@link uniqueOrGroup} / {@link scopeUnderUniqueAncestor}）：{@code true}（默认，结构链分段与 CDP
     * 路径使用）允许祖先作用域兜底；{@code false}（{@code cssSel} 的「自身」层使用）只接受不挂祖先即全局唯一的
     * 自身选择器，从而把「子元素锚点」「父/祖先作用域」两档严格排在它之后——先自身、再子元素、最后父元素。
     */
    function attrFallbackSel(e, allowScope) {
        if (allowScope === undefined) allowScope = true;
        if (!e || e.nodeType !== 1) return '';
        var t = e.tagName.toLowerCase();
        // 资源 URL 锚点（a[href]/img/video/audio/source/embed/object/form/track）：用尾部文件名（去语言段）
        // 作锚点，抗资源换版本；a[href] 的 SPA 路由值由 resourceUrlTail 过滤为空，不进本层。
        var urlAttrs = RESOURCE_URL_ATTRS[t];
        if (urlAttrs) {
            for (var u = 0; u < urlAttrs.length; u++) {
                var tail = resourceUrlTail(e.getAttribute && e.getAttribute(urlAttrs[u]));
                if (!tail || RAND_RE.test(tail)) continue;
                // 语言变体文件名（xxx_EN.png）改锚定语言段之前的前缀，否则切语言后 src 换名即失效
                var neutral = srcLocaleNeutralPrefix(tail);
                var byTail = t + '[' + urlAttrs[u] + (neutral ? '*=' : '$=') + '"'
                    + attrEsc(neutral || tail) + '"]';
                var s0 = uniqueOrGroup(byTail, e, allowScope);
                if (s0) return s0;
            }
        }
        var cls = (typeof e.className === 'string') ? e.className : '';
        var toks = stableClassTokens(cls);
        for (var i = 0; i < toks.length; i++) {
            var byCls = t + '[class*="' + attrEsc(toks[i]) + '"]';
            var s1 = uniqueOrGroup(byCls, e, allowScope);
            if (s1) return s1;
        }
        // class 双 token AND：单 token 不唯一时，两个稳定 token 组合常能收敛。
        for (var i = 0; i < toks.length && i < 4; i++) {
            for (var j = i + 1; j < toks.length && j < 4; j++) {
                var byCls2 = t + '[class*="' + attrEsc(toks[i]) + '"][class*="' + attrEsc(toks[j]) + '"]';
                var s2 = uniqueOrGroup(byCls2, e, allowScope);
                if (s2) return s2;
            }
        }
        // 跨属性：按「最稳定优先」用属性——稳定属性（值无随机段）单精确 → 双/三精确 AND → 含随机值属性 ^=/*=$= 变体。
        var names = stableAttrs(e);
        for (var i = 0; i < names.length && !names[i].rand; i++) {
            var by1 = t + '[' + names[i].name + '="' + attrEsc(names[i].value) + '"]';
            var s3 = uniqueOrGroup(by1, e, allowScope);
            if (s3) return s3;
        }
        for (var i = 0; i < names.length && !names[i].rand; i++) {
            for (var j = i + 1; j < names.length && !names[j].rand; j++) {
                var by2 = t + '[' + names[i].name + '="' + attrEsc(names[i].value) + '"][' + names[j].name + '="' + attrEsc(names[j].value) + '"]';
                var s4 = uniqueOrGroup(by2, e, allowScope);
                if (s4) return s4;
            }
        }
        for (var i = 0; i < names.length && !names[i].rand; i++) {
            for (var j = i + 1; j < names.length && !names[j].rand; j++) {
                for (var k = j + 1; k < names.length && !names[k].rand; k++) {
                    var by3 = t + '[' + names[i].name + '="' + attrEsc(names[i].value) + '"][' + names[j].name + '="' + attrEsc(names[j].value) + '"][' + names[k].name + '="' + attrEsc(names[k].value) + '"]';
                    var s6 = uniqueOrGroup(by3, e, allowScope);
                    if (s6) return s6;
                }
            }
        }
        for (var i = 0; i < names.length; i++) {
            if (!names[i].rand) continue;
            var segs = attrValueSegments(names[i].value);
            for (var m = 0; m < segs.length; m++) {
                var byV = t + '[' + names[i].name + segs[m].op + '"' + attrEsc(segs[m].seg) + '"]';
                var s5 = uniqueOrGroup(byV, e, allowScope);
                if (s5) return s5;
            }
        }
        // 组合层：单属性仍不唯一时多个属性共同定位——① 稳定属性精确 AND 随机属性变体
        // （稳定取前 2、随机取前 2，随机变体按 ^= → *= → $=）；② 随机变体 × 随机变体 AND。
        // 全部经可见唯一校验（含组内索引）；命中即返回。
        var randNames = [], stabNames = [];
        for (var i = 0; i < names.length; i++) if (names[i].rand) randNames.push(names[i]);
        for (var i = 0; i < names.length && !names[i].rand && i < 2; i++) stabNames.push(names[i]);
        for (var a = 0; a < stabNames.length; a++) {
            for (var b = 0; b < randNames.length && b < 2; b++) {
                var rbSegs = attrValueSegments(randNames[b].value);
                for (var m = 0; m < rbSegs.length; m++) {
                    var byMix = t + '[' + stabNames[a].name + '="' + attrEsc(stabNames[a].value) + '"][' + randNames[b].name + rbSegs[m].op + '"' + attrEsc(rbSegs[m].seg) + '"]';
                    var s7 = uniqueOrGroup(byMix, e, allowScope);
                    if (s7) return s7;
                }
            }
        }
        for (var b = 0; b < randNames.length && b < 2; b++) {
            for (var c = b + 1; c < randNames.length && c < 2; c++) {
                var rb2Segs = attrValueSegments(randNames[b].value);
                var rcSegs = attrValueSegments(randNames[c].value);
                for (var m = 0; m < rb2Segs.length; m++) {
                    for (var m2 = 0; m2 < rcSegs.length; m2++) {
                        var byRand = t + '[' + randNames[b].name + rb2Segs[m].op + '"' + attrEsc(rb2Segs[m].seg) + '"][' + randNames[c].name + rcSegs[m2].op + '"' + attrEsc(rcSegs[m2].seg) + '"]';
                        var s8 = uniqueOrGroup(byRand, e, allowScope);
                        if (s8) return s8;
                    }
                }
            }
        }
        return '';
    }

/** 结构链上溯层数上限。深层页面（弹窗套卡片套表格）6 层常不足以覆盖到带 id 的容器。 */
    var MAX_PATH_DEPTH = 8;

/**
     * 结构链里允许的「裸 {@code tag:nth-of-type(n)}」补位层数上限。
     *
     * <p>历史策略是「任何一层无锚点即整条作废」（v2.12 收紧），理由是纯 tag 链又长又脆。
     * 但复杂页面里第 3~5 层常是纯布局 {@code div}（无 id / 无 data-*），整条作废后只能退到
     * <b>绝对 XPath</b>（全 nth 路径，更脆）或干脆无候选。折中：允许 ≤2 层补位，且整条链
     * 仍须至少有 1 个锚点——「锚点 + 2 层 nth」远比「绝对路径」可控。
     */
    var MAX_FILLER_LAYERS = 4;

/** 单层兜底段：{@code tag:nth-of-type(k)}（无父级时退化为裸 tag，如 {@code html}）。 */
    function fallbackSeg(n) {
        if (!n || !n.tagName) return '';
        var tag = n.tagName.toLowerCase();
        return groupIndexSel(tag, n) || tag;
    }

/**
     * 收集目标的「子元素锚点」候选（不判定唯一性）：用目标后代（深度 ≤3、稳定属性元素）构造
     * {@code t:has(后代[稳定属性="值"])} 形式的选择器。供 {@link scopeUnderUniqueAncestor} 在「自身属性被全局同类 +
     * 隐藏副本淹没」时作为更精确的锚点；同一属性名只取首个稳定值（去重），层数与访问数有界以防爆炸。
     *
     * <p>加固层（AND 复合，非 {@code :is} 的 OR）：在纯 {@code :has} 候选之后，追加目标自身稳定信号与后代锚点的复合——
     * {@code t[自身稳定属性]:has(后代[...])}、双属性复合、{@code t[自身稳定class token]:has(后代[...])}、双 token 复合，
     * 以及「自身属性 × 自身 class token」交叉复合。纯 {@code :has} 已够窄时会先返回（更短）；仅当纯 {@code :has}
     * 因「自身属性被全局同类 + 隐藏副本」而非唯一时，更窄的 AND 复合才作为兜底收敛为唯一。自身稳定属性与 class token
     * 各取前 2 个非随机项，组合数有界。
     */
    function descendantAnchorCandidates(e) {
        var t = e.tagName ? e.tagName.toLowerCase() : '';
        var plain = [], hard = [];
        if (!t || t === 'html' || t === 'body') return { plain: plain, hard: hard };
        // R7-08/O-01：加固层单独返回，避免被纯 :has 候选挤掉；同时封顶，防止组合爆炸。
        function addHard(s) { if (hard.length < 8) hard.push(s); }
        // 目标自身稳定属性（非随机值）+ 稳定 class token，用于与 :has 后代锚点做 AND 复合加固。
        // 自身层（Tier 1）已排除「全局唯一即返回」的情况，故走到此处时自身信号多半非全局唯一；
        // 但与后代锚点复合（t[own]:has(后代) / t[class*=tok]:has(后代)）会更窄，常在「自身信号被全局同类 + 隐藏副本淹没」时收敛为唯一。
        var selfAttrs = [];
        var sa = stableAttrs(e);
        for (var z = 0; z < sa.length && selfAttrs.length < 2; z++) {
            if (!sa[z].rand) selfAttrs.push(sa[z]);
        }
        var selfCls = [];
        var cls = (typeof e.className === 'string') ? e.className : '';
        var ctoks = stableClassTokens(cls);
        for (var c0 = 0; c0 < ctoks.length && selfCls.length < 2; c0++) {
            selfCls.push(ctoks[c0]);
        }
        var plainDescs = [];
        var queue = [], visited = 0, seen = new Set();
        for (var i = 0; i < e.children.length; i++) queue.push({ n: e.children[i], d: 1 });
        while (queue.length && visited < 120) {
            var cur = queue.shift();
            var n = cur.n;
            if (!n || n.nodeType !== 1) continue;
            // 装饰标签不产 :has 候选（同 descendantAnchorsOf：hr 的分隔线语义不能当锚点）。
            if (DECORATIVE_TAGS[(n.tagName || '').toLowerCase()]) continue;
            visited++;
            var segs = anchorSegsOf(n, false);
            for (var j = 0; j < segs.length; j++) {
                var key = segAttrName(segs[j].seg);
                if (!key || seen.has(key)) continue;
                seen.add(key);
                plainDescs.push({
                    ds: t + ':has(' + n.tagName.toLowerCase() + segs[j].seg + ')',
                    pri: anchorPriority(n, segs[j].seg)
                });
            }
            if (cur.d < 3) {
                for (var k = 0; k < n.children.length; k++) queue.push({ n: n.children[k], d: cur.d + 1 });
            }
        }
        // 标题型锚点（分区标识）优先于任意后代（见 anchorPriority）；同优先级保持 DOM 顺序。
        plainDescs.sort(function (a, b) { return a.pri - b.pri; });
        for (var q0 = 0; q0 < plainDescs.length; q0++) plain.push(plainDescs[q0].ds);
        // 加固层（AND 复合，非 :is 的 OR）：把目标自身稳定属性 / 稳定 class token 与每个后代锚点复合。
        // 纯 :has 与加固层分批返回，由调用方先试「纯 4 + 加固 2」，不唯一再放第二批。
        for (var p = 0; p < plainDescs.length; p++) {
            var idx = plainDescs[p].ds.indexOf(':has(');
            if (idx < 0) continue;
            var hasPart = plainDescs[p].ds.slice(idx); // ':has(...)'
            // 自身属性复合：t[ownA]:has(...) 与 t[ownA][ownB]:has(...)
            for (var a = 0; a < selfAttrs.length; a++) {
                var ownA = '[' + selfAttrs[a].name + '="' + attrEsc(selfAttrs[a].value) + '"]';
                addHard(t + ownA + hasPart);
                for (var b = a + 1; b < selfAttrs.length; b++) {
                    var ownB = '[' + selfAttrs[b].name + '="' + attrEsc(selfAttrs[b].value) + '"]';
                    addHard(t + ownA + ownB + hasPart);
                }
            }
            // 自身 class token 复合：t[class*=tok]:has(...) 与 t[class*=tok1][class*=tok2]:has(...)
            for (var x = 0; x < selfCls.length; x++) {
                var ownC = '[class*="' + attrEsc(selfCls[x]) + '"]';
                addHard(t + ownC + hasPart);
                for (var y = x + 1; y < selfCls.length; y++) {
                    var ownD = '[class*="' + attrEsc(selfCls[y]) + '"]';
                    addHard(t + ownC + ownD + hasPart);
                }
            }
            // 自身属性 × 自身 class token 交叉复合（进一步收窄）
            for (var a2 = 0; a2 < selfAttrs.length; a2++) {
                var oa = '[' + selfAttrs[a2].name + '="' + attrEsc(selfAttrs[a2].value) + '"]';
                for (var x2 = 0; x2 < selfCls.length; x2++) {
                    var oc = '[class*="' + attrEsc(selfCls[x2]) + '"]';
                    addHard(t + oa + oc + hasPart);
                }
            }
        }
        return { plain: plain, hard: hard };
    }

/**
 * 子代锚点兜底：元素自身无稳定属性时，若其浅层后代（深度 ≤3、最多访问 120 节点）携带稳定语义属性
 * （data-i18n / data-testid / aria-label / name / type 等），用 {@code :has()} 把元素与后代的业务标签
 * 绑定成唯一选择器，例如 {@code button:has(span[data-i18n="forgot_username_button"])}。
 *
 * <p>这覆盖了「点击落在按钮本体（而非带 data-i18n 的子 span）」等情形——直接定位元素自身，
 * 不依赖爬到带稳定 class 的祖先（2 层 {@code :nth-of-type} 补位上限常挡在中间布局 div 上）。
 * 仅当结果在文档内全局唯一时才返回，否则空串（交给结构链 / Java 侧 XPath 兜底）。
 * {@code :has()} 不被支持的环境里 {@link uniqueSel} 的 try/catch 会让其安静返回空串，不报错。
 */
function descendantAnchorSel(e) {
        // 复用后代锚点候选生成：自身可唯一则直接返回；只因隐藏副本非唯一时，挂到最近的、组合后全量唯一的祖先作用域
        // （如 .modal-x button:has(span[data-i18n="X"])），解除"没通过子元素定位到"的短路。
        var dc = descendantAnchorCandidates(e);
        var cands = dc.plain.concat(dc.hard);
        for (var i = 0; i < cands.length; i++) {
            if (uniqueSel(cands[i])) return cands[i];
            var vc = visibleCount(cands[i]);
            if (vc > 0 && vc <= 10) {
                var sc = scopeUnderUniqueAncestor(cands[i], e);
                if (sc) return sc;
            }
        }
        return '';
    }

/**
     * 稳定 CSS 选择器：稳定 id 优先；动态 id 先试稳定前缀/包含选择器（唯一才用）；
     * 否则结构链逐层上溯——每层优先接受稳定 id / 动态 id 前缀 / 稳定属性段（含组内索引），
     * 无锚点层用 {@code :nth-of-type} 补位（上限 {@link MAX_FILLER_LAYERS} 层）；
     * 补位超限才返回空串，交给 Java 侧 XPath 兜底（属性优先：稳定属性精确 → 双/三精确 AND →
     * 含随机值属性 ^=/*=$= 变体）。
     */
    function cssSel(e) {
        if (!e || e.nodeType !== 1) return '';
        if (e.id && !isDynamicId(e.id)) {
            var idSel = '#' + (window.CSS ? CSS.escape(e.id) : e.id);
            if (validCssSel(idSel)) return idSel;
        }
        if (e.id) {
            var fb = dynamicIdFallbackSel(e.id);
            if (fb && validCssSel(fb)) return fb;
        }
        // 自身层（Tier 1）：只接受不挂祖先即全局唯一的自身选择器（属性 / 组合，均经严格唯一校验）。
        var selfNoScope = attrFallbackSel(e, false);
        if (selfNoScope && validCssSel(selfNoScope)) return selfNoScope;
        // 子代锚点层（Tier 2）：元素自身无稳定属性时，借后代的 data-i18n/data-testid/aria-label 等经 :has() 唯一定位。
        var da = descendantAnchorSel(e);
        if (da && validCssSel(da)) return da;
        // 父/祖先作用域层（Tier 3）：把自身选择器挂到最近的、组合后全量唯一的祖先上（隐藏副本短路补丁）。
        var ab = attrFallbackSel(e, true);
        if (ab && validCssSel(ab)) return ab;
        var parts = [];
        var n = e;
        var anchored = false;
        var filler = 0;
        while (n && n.nodeType === 1 && parts.length < MAX_PATH_DEPTH) {
            if (n.id && !isDynamicId(n.id)) { parts.unshift('#' + (window.CSS ? CSS.escape(n.id) : n.id)); anchored = true; break; }
            if (n.id) {
                var pf = dynamicIdFallbackSel(n.id);
                if (pf) { parts.unshift(pf); anchored = true; break; }
            }
            var seg = attrFallbackSel(n);
            // 2026-11-13：祖先的稳定 class/属性段（如 modal 的 forgot-username-modal）本身已是全量唯一锚点，
            // 直接作为作用域锚点并停止上溯——即便目标自身属性因"隐藏副本"全局不唯一（全量计数仍计入隐藏），
            // 也能靠父类/祖先类的差异把选择器收窄到正确作用域，而非退化成又长又脆的整链结构选择器。
            if (seg) { parts.unshift(seg); anchored = true; break; }
            // 该层无稳定锚点也无可用属性段：用 :nth-of-type 补位，超过上限才整条作废。
            if (filler >= MAX_FILLER_LAYERS) return '';
            var fs = fallbackSeg(n);
            if (!fs) return '';
            // 加固：若该层有稳定 class token，给位置段加 class 收窄
            // （tag[class*=tok]:nth-of-type(k) 比裸 tag:nth-of-type(k) 更抗 DOM 重排；元素确有该 class，匹配关系不变，零回归）。
            var fcls = (typeof n.className === 'string') ? n.className : '';
            var ftoks = stableClassTokens(fcls);
            if (ftoks.length) {
                var ftag = n.tagName.toLowerCase();
                fs = fs.replace(ftag, ftag + '[class*="' + attrEsc(ftoks[0]) + '"]');
            }
            parts.unshift(fs);
            filler++;
            n = n.parentElement;
        }
        if (!anchored) return '';
        var pathSel = parts.join(' > ');
        // 终极护栏（双重）：① 语法非法（回归式畸形拼接）⇒ 作废；② <b>当前零命中</b> ⇒ 同样作废。
        // ② 是本轮新增：此前的结构链分支只校验语法，能把一条「层级错位 / 元素已不在该位置」的死链
        // 写进 cssSelector（典型症状：`… > div:nth-of-type(3) button:has(…)` 而父级直接子元素其实是
        // button —— 生成即 0 命中，回放必然等不到元素）。语法合法但零命中的链对下游毫无价值：
        // 交给 Java 侧 XPath / role 兜底（它们各自带唯一性校验），比留一条死 CSS 更好。
        if (!validCssSel(pathSel) || totalCount(pathSel) <= 0) return '';
        return pathSel;
    }

/** 同级兄弟元素中的序号（0 起），供"一组元素（List）"识别。 */
    function siblingIndex(e) {
        var i = 0, s = e.previousElementSibling;
        while (s) { i++; s = s.previousElementSibling; }
        return i;
    }

/** 身份锚点档位上限（与 attrAnchorPriority 同源）：≤ 此档才算「足以唯一定位的强语义属性」。 */
    var IDENTITY_MAX_PRIORITY = 6;

/**
     * 被点元素自身是否带「身份锚点」属性（足以唯一定位的强语义属性）。
     *
     * <p>判据不再维护第二份属性白名单，直接复用 {@link attrAnchorPriority} 的档位：语义身份档
     * （data-testid / data-i18n / name / 业务 data-* / aria-label / aria-labelledby / aria-describedby）
     * 才算；状态与存在性档（aria-hidden / aria-expanded / hidden / style="" …）不算；
     * 形态属性（title / alt / placeholder / type …）也不算——它们不足以唯一定位，且装饰性元素常带，
     * 误判会破坏「装饰性节点上溯」。新增属性时只需在 attrAnchorPriority 定档，这里自动跟随。
     */
    function hasIdentityAttr(e) {
        if (!e || e.nodeType !== 1) return false;
        if (e.id && !isDynamicId(e.id)) return true;
        var attrs = stableAttrs(e, true);
        for (var i = 0; i < attrs.length; i++) {
            if (attrs[i].rand || attrs[i].state) continue;
            if (attrAnchorPriority(attrs[i].name) <= IDENTITY_MAX_PRIORITY) return true;
        }
        return false;
    }

/**
     * label 包裹的控件（仅当控件是 label 后代时成立）。
     *
     * <p>点 label 区域 = 操作被包裹的控件（浏览器默认行为，radio/checkbox 还会补发一次合成 click）；
     * 而 {@code label[for]} 指向 label <b>之外</b>的控件时，那个控件是另一个 DOM 对象，绝不替换点击对象。
     */
    function nestedControlOf(lb) {
        if (!lb || !lb.querySelector) return null;
        var c = lb.querySelector('input:not([type=hidden]), select, textarea');
        return (c && lb.contains(c)) ? c : null;
    }

/**
     * 交互目标归一：点击落在交互控件的装饰性子节点上时，返回控件本身。
     *
     * <p>覆盖的「类似场景」（均属同一根因：可点区域是容器，文案/图标是叶子）：
     * <ul>
     *   <li>{@code <button><span data-i18n>...</span><svg/></button>} ⇒ 返回 button；</li>
     *   <li>{@code <a href><span>...</span><img/></a>} ⇒ 返回 a（含链接卡片整块文本）；</li>
     *   <li>{@code <label><input type=radio>...</label>} 内任意文本/svg ⇒ 返回被包裹的控件；</li>
     *   <li>自定义控件 {@code <div role="radio|checkbox|tab|option|combobox">} 内的子节点 ⇒ 返回该 div；</li>
     *   <li>{@code <input type=hidden>} 不是交互目标（命中即停，避免把隐藏域当控件）。</li>
     * </ul>
     *
     * @return 可交互控件；{@code null} 表示上溯链上没有可交互元素（交回既有锚点/上溯逻辑）
     */
    function interactiveAncestor(e) {
        // 交互角色（一类）：补 treeitem / gridcell / row —— 树、表格行/单元格常是点击目标，
        // 此前不在名单里会被继续上溯到外层容器，丢掉行级语义。
        var INTERACTIVE_ROLE = /^(button|link|checkbox|radio|switch|tab|menuitem|menuitemcheckbox|menuitemradio|option|combobox|listbox|textbox|searchbox|spinbutton|treeitem|gridcell|row)$/;
        var n = e, depth = 0;
        while (n && n.nodeType === 1 && depth < 6) {
            var t = n.tagName ? n.tagName.toLowerCase() : '';
            if (t === 'input') {
                var ty = ((n.getAttribute && n.getAttribute('type')) || '').toLowerCase();
                return ty === 'hidden' ? null : n;
            }
            if (t === 'select' || t === 'textarea' || t === 'button') return n;
            if (t === 'a') {
                if (n.getAttribute && n.getAttribute('href')) return n;
            } else if (t === 'label') {
                return nestedControlOf(n);
            } else {
                var r = n.getAttribute && n.getAttribute('role');
                if (r && INTERACTIVE_ROLE.test(String(r).toLowerCase())) return n;
            }
            n = n.parentElement;
            depth++;
        }
        return null;
    }

/**
 * 拾取目标归一化：先把「交互控件内的装饰性子节点」归一到控件本身
 * （见 {@link interactiveAncestor}），再处理装饰性图标 / 带可访问名的语义容器。
 *
 * <p><b>2026-11-15 用户反馈修订</b>：HSBC 的按钮/链接文案几乎都包在 {@code <span data-i18n>} 里，
 * 而 radio / checkbox 的可点区域是 {@code <label>} 包裹的整块（含 svg / h2 / 文本 div）。若仍按
 * 「点哪个 DOM 对象就拾取哪个」处理，会得到两个坏结果：
 * <ul>
 *   <li>点按钮文案 ⇒ 拾取到 {@code role=generic} 的 {@code <span>}，AriaRole 里没有对应常量，
 *       只能退化成 {@code div:nth-of-type(3) > button[class*="float-right"]} 这类长结构链；</li>
 *   <li>点 radio 的 label 文本 ⇒ 记录「label 内文本」+ 浏览器补发的「控件 click」两条定位。</li>
 * </ul>
 * 故先归一到<b>可交互控件本身</b>（button / a[href] / 包裹式 label 的被包裹控件 / 自定义控件 role）。
 * 键位规则不变：<b>{@code label[for]} 指向 label 之外控件的场景仍保留 label 自身</b>（那个控件是另一个
 * DOM 对象，替换它会让产物定位到用户没点的元素）。
 *
 * <p>装饰性节点（如 {@code <img alt="" aria-hidden="true">} 信息图标、空 {@code <span>}）：自身无可访问名，
 * 拾取只会产出 {@code role=img} 这类既无名又易碎的定位器。故当<b>被点元素自身无可访问名</b>时，继续上溯到
 * 最近一个带可访问名（含 textContent 兜底，不再截断长度）的祖先，使产物落到其所在的语义容器（如提示区
 * {@code <div id="newPasswordHint">}），从而带回完整提示文本——既能反查出 NLS 文案 key，又能回退到稳定的
 * {@code #id} 定位器。<b>注意</b>：{@code eHasName} 守卫保证「自身已有名的元素」（文本 div、按钮、带 data-i18n
 * 的 span 等）行为完全不变，避免无谓上溯。
 */
function pickTarget(e) {
        // 交互控件优先：点按钮文案 span / 链接内 img / 包裹式 label 内文本时，产物必须落在控件上
        // （否则 role 恒为 generic，只能退化成结构 CSS；点 radio 的 label 还会产出两条定位）。
        var interactive = interactiveAncestor(e);
        if (interactive) return interactive;
        // 被点元素自身若已带身份锚点（data-i18n / data-testid / aria-label / name / type / 稳定 id）足以唯一定位，
        // 直接保留——不无意义上溯到祖先控件，避免丢失业务锚点。典型场景：modal「Close」按钮内带
        // data-i18n 的 <span> 被点，若上溯到 <button> 会丢掉 data-i18n、且按钮自身 class 不唯一，
        // 导致 cssSel 退化为空串、只能依赖脆弱的绝对 XPath 兜底（甚至可能抛错）；保留 span 即可产出
        // span[data-i18n="forgot_username_button"] 这类稳定、唯一、位置无关的定位器。
        if (e && e.nodeType === 1 && hasIdentityAttr(e)) return e;
        var eHasName = (accessibleName(e) || '').trim();
        var n = e, depth = 0;
        while (n && n.nodeType === 1 && depth < 5) {
            var t = n.tagName ? n.tagName.toLowerCase() : '';
            if (t === 'input' || t === 'select' || t === 'textarea' || t === 'button') return n;
            // 点 <label> 就保留 <label> 本身：绝不转发到 label.control（关联控件是另一个 DOM 对象，
            // 转发会让拾取对象 != 用户点击对象）。label 自身带可访问名，命中 NLS 可走文本语义策略。
            if (t === 'label') return n;
            if (t === 'a' && n.getAttribute && n.getAttribute('href')) return n;
            // 2026-11-13：容器/地标类 role（document/dialog/group/region/...）不是可交互目标，
            // 不应把「用户点的标题/正文」上溯到它们——Bootstrap .modal-dialog=role=document、.modal=role=dialog
            // 会把 modal 内点击提升为对话框容器，再被 isContainerRoot 当背景误杀，导致 modal 内拾取静默无结果。
            // 仅对交互/语义控件角色（button/tab/checkbox/...）保留上溯提升。
            var __role = n.getAttribute && n.getAttribute('role');
            if (__role) {
                var __rl = String(__role).toLowerCase();
                var __containerRole = /^(document|dialog|alertdialog|application|group|region|banner|main|navigation|contentinfo|complementary|form|section|generic|none|presentation|article|aside|header|footer|search|tooltip|status|log|list|listitem|figure|tree|tablist|menu|menubar|toolbar|grid|table|rowgroup|row|columnheader|rowheader|feed|timer)$/.test(__rl);
                if (!__containerRole) return n;
            }
            // 2026-11-12：上溯只接受「带稳定 #id 的语义容器」，拒绝无 id 的纯布局容器（content-wrapper / section /
            // 大段文本 div / span）——它们只是把大段文本包起来，落到这类容器会让产物定位过广。找不到稳定 id 容器
            // 则保留点击对象本身（precise = 用户实际点击的 DOM 对象）。
            if (depth > 0 && !eHasName && (accessibleName(n) || '').trim() && n.id && !isDynamicId(n.id)) return n;
            n = n.parentElement;
            depth++;
        }
        return e;
    }

/**
     * 元素所在的 open shadow 宿主链（outermost-first；主文档元素返回空数组）。
     *
     * <p>每层宿主的选择器都相对其<b>自身文档 / 外层 shadow root</b> 计算，与 {@link cssSel} 口径一致。
     * Java 侧据此拼出 {@code document.querySelector(h0).shadowRoot.querySelector(h1)…} 的链式求值——
     * 因为 {@code document.querySelector} <b>无法穿透 shadow 边界</b>，这正是 shadow 内元素拾取失败的根因。
     */
    function shadowHostsOf(e) {
        var hosts = [];
        try {
            var node = e;
            while (node) {
                var root = node.getRootNode ? node.getRootNode() : null;
                if (!root || !root.host) break;   // 已到 Document（或游离节点）
                hosts.unshift(cssSel(root.host));
                node = root.host;
            }
        } catch (ignore) {
            return [];
        }
        return hosts;
    }

/**
     * 绝对 XPath（结构 CSS 无法唯一时的兜底定位器）。
     *
     * <p>shadow root 内返回空串：XPath 无法表达"穿透 shadow 边界"的路径，那种场景由 shadowHosts + CSS 负责。
     */
    function absXPath(e) {
        if (!e || e.nodeType !== 1) return '';
        var root = e.getRootNode ? e.getRootNode() : null;
        if (root && root.nodeType === 11) return '';
        var parts = [], n = e, guard = 0;
        while (n && n.nodeType === 1 && guard++ < 64) {
            var t = n.tagName.toLowerCase();
            if (t === 'html') { parts.unshift('/html'); break; }
            var same = 0, idx = 0, sib = n.parentElement ? n.parentElement.firstElementChild : null;
            while (sib) {
                if (sib.tagName === n.tagName) { same++; if (sib === n) idx = same; }
                sib = sib.nextElementSibling;
            }
            parts.unshift('/' + t + (same > 1 ? '[' + idx + ']' : ''));
            n = n.parentElement;
        }
        return parts.join('');
    }

/**
     * 可定位的语义属性集合（{@code data-*} + {@code aria-label}），供 CSS 属性定位使用。
     *
     * <p><b>为什么必须采集整族</b>：{@code data-i18n} / {@code data-qa} / {@code data-test} /
     * {@code data-automation-id} 这类业务自写属性值稳定、语义清晰，通常一个就能唯一定位；ARIA 属性
     * （{@code aria-label} / {@code aria-labelledby} / {@code aria-describedby} / {@code aria-roledescription} /
     * {@code aria-placeholder} 等身份类，以及 {@code aria-modal} / {@code aria-hidden} / {@code aria-expanded} 等
     * 状态类）同样可作为定位依据。只回传 name/value（trim、限长）；值是否随机由 Java 侧
     * {@code SelectorStability} 判定后，再决定用精确还是部分匹配。
     *
     * <p>{@code data-testid} 已由 {@code testid} 字段单独消费（优先级最高），这里跳过以免重复；
     * {@code id} / {@code class} / {@code style} 等由其它字段单独处理，也不在此收集。
     */
    function semanticAttrsOf(e, limit) {
        var out = {};
        if (!e || !e.attributes) return out;
        var used = 0;
        for (var i = 0; i < e.attributes.length && used < limit; i++) {
            var a = e.attributes[i];
            if (!a || !a.name) continue;
            var name = a.name.toLowerCase();
            if (name.indexOf('data-') !== 0 && name.indexOf('aria-') !== 0) continue;
            if (name === 'data-testid') continue;
            var v = (a.value || '').replace(/\s+/g, ' ').trim();
            if (!v || v.length > 120) continue;
            out[name] = v;
            used++;
        }
        return out;
    }

/**
     * 勾选态（评审 N-02）。<b>语义边界 = checkbox / radio 族的勾选状态</b>：
     * Java 侧用它决定 {@code check() / uncheck()} 与 {@code isChecked()} 断言
     * （{@code CodegenFieldPlanner#actionFor}），因此不能把「任何激活态」都塞进来。
     *
     * <p>同类但<b>不同语义</b>的激活态 —— {@code aria-pressed}（toggle 按钮）、
     * {@code aria-selected}（tab / option）、{@code aria-current}（导航当前项）、
     * {@code aria-expanded}（折叠面板）—— 刻意<b>不</b>计入：混入会让 role=button 的 toggle
     * 被生成 {@code check() / isChecked()}，回放语义错误。它们由各自 role 的 click 动作表达。
     *
     * <p>原生 input 读 {@code .checked}；组件库常用的 {@code <div role="checkbox" aria-checked="true">}
     * 没有 {@code .checked} 属性，必须回退到 aria-checked，否则「已选中项再点一次取消」会被两边
     * 都读成 false，产物恒出 check() + 断言恒 true。{@code aria-checked="mixed"} 不算选中。
     * 捕获阶段读到的是「点击前」状态，Java 侧据此推导终态。
     */
    var CHECKABLE_STATE_ATTRS = ['aria-checked'];

function checkedStateOf(el) {
        if (!el) return false;
        if (typeof el.checked === 'boolean') return el.checked;
        if (!el.getAttribute) return false;
        for (var i = 0; i < CHECKABLE_STATE_ATTRS.length; i++) {
            if (el.getAttribute(CHECKABLE_STATE_ATTRS[i]) === 'true') return true;
        }
        return false;
    }

/** 单层选择器段：稳定 id 优先，动态 id 试稳定前缀（唯一才用），否则稳定属性段（含组内索引）；
     * 一律不产出裸 tag:nth-of-type(n) 段——纯 tag 段既无锚点也无属性，不作 CSS 候选（交 Java 侧 XPath/role 兜底）。 */
    function segOf(n) {
        if (!n) return '';
        if (__CODEGEN_SEG_CACHE__ && __CODEGEN_SEG_CACHE__.has(n)) return __CODEGEN_SEG_CACHE__.get(n);
        var seg;
        if (n.id && !isDynamicId(n.id)) {
            seg = '#' + (window.CSS ? CSS.escape(n.id) : n.id);
        } else if (n.id) {
            seg = dynamicIdFallbackSel(n.id);
        } else {
            seg = attrFallbackSel(n);
        }
        seg = seg || '';
        if (__CODEGEN_SEG_CACHE__) __CODEGEN_SEG_CACHE__.set(n, seg);
        return seg;
    }

/**
     * 后代锚点（供 Java 侧拼 {@code 祖先:has(锚点) 目标}）。
     *
     * <p>结构相同、文案相同的双胞胎靠祖先自身属性区分不了；但祖先内部通常有唯一子锚点
     * （面板标题的 {@code data-i18n}、表格行的 {@code data-testid}）。深度取 4、最多 4 个、
     * 最多访问 200 个节点——账户卡片/分页容器常嵌套 3~4 层，再深收益低而扫描成本线性上升。
     * 值是否真稳定仍由 Java 侧 {@code SelectorStability} 复核，这里只做形态过滤。
     */
    function descendantAnchorsOf(root, maxDepth, maxCount, exclude) {
        var out = [];
        if (!root || !root.children) return out;
        var items = [], queue = [], visited = 0;
        for (var i = 0; i < root.children.length; i++) queue.push({ n: root.children[i], d: 1 });
        // 收集上限放宽到 maxCount*3：先收全再按「锚点质量」排序（标题 > 任意后代），最后截断。
        while (queue.length && items.length < maxCount * 3 && visited < 200) {
            var cur = queue.shift();
            var n = cur.n;
            if (!n || n.nodeType !== 1) continue;
            // 父级锚点必须来自「目标子树之外」：目标 button 内部的 span 也会被广度遍历收进来
            // （`button > span[data-i18n="continue"]`、`#please-wait-loading`），把它当父级锚点会产出
            // `div:has(span[data-i18n="continue"]) button:has(span[data-i18n="continue"])` ——
            // 父谓词与子谓词同指目标内部，对「该按钮属于哪个分区」零区分度，还白占候选额度，
            // 把真正有区分力的外层标题锚点（`h1[data-i18n="title_triage"]`）挤出额度。
            if (exclude && (n === exclude || (n.contains && n.contains(exclude)))) continue;
            // 装饰标签（hr/br/…）不产锚点：`hr[aria-hidden="true"]` 这类"锚点"零区分度，
            // 只会让打分器误以为找到了作用域，再多叠几层 nth-of-type 去凑唯一。
            if (DECORATIVE_TAGS[(n.tagName || '').toLowerCase()]) continue;
            visited++;
            // 锚点选段统一走 bestAnchorSeg（泛化池 + 状态锚点兜底，单一事实来源）。
            var pick = bestAnchorSeg(n, true);
            if (pick.seg) {
                items.push({ seg: pick.seg, pri: anchorPriority(n, pick.seg), st: pick.state });
            }
            if (cur.d < maxDepth) {
                for (var k = 0; k < n.children.length; k++) queue.push({ n: n.children[k], d: cur.d + 1 });
            }
        }
        // 稳定排序：同优先级保持 DOM 顺序（近的先），避免同一页面两次拾取产出不同选择器。
        items.sort(function (a, b) { return a.pri - b.pri; });
        // 状态型锚点（`[style=""]`、`[data-state="active"]`…）单独保底：分区容器里语义锚点往往
        // 超过 maxCount（列表行、卡片、单选项文案…），按序号截断会把它丢掉，而它恰恰是
        // 「没有任何语义锚点」时的兜底。语义锚点让出 1 个名额给它，它固定排在最后（最低优先）。
        // 判据用收集时打好的 `st` 标记，不再特判具体形态。
        var stateAnchor = '';
        items = items.filter(function (it) {
            if (!it.st) return true;
            if (!stateAnchor) stateAnchor = it.seg;
            return false;
        });
        var limit = stateAnchor ? Math.max(0, maxCount - 1) : maxCount;
        for (var m = 0; m < items.length && out.length < limit; m++) out.push(items[m].seg);
        if (stateAnchor && out.length < maxCount) out.push(stateAnchor);
        return out;
    }

/**
     * 锚点质量排序（数值越小越优先）：决定 {@code 祖先:has(锚点)} 里该用哪个后代做作用域标识。
     *
     * <p><b>为什么必须排序</b>：原先按 DOM 广度优先取「第一个带稳定属性的后代」，于是
     * {@code <span data-i18n="back">}（分区里一个"返回"链接）会排在分区标题之前被选中——生成出
     * {@code div:has(span[data-i18n='back'])} 这种「锚点与目标无关、只能靠序号凑唯一」的链。
     * 真正能标识分区的是**标题**（{@code h1~h6}/{@code legend}/{@code caption}/{@code label}/
     * {@code role=heading}），所以它们固定排最前；同类型里再按属性语义排（{@code data-i18n} 是 NLS key，
     * 跨语言稳定；{@code data-testid}/{@code id}/{@code aria-label} 次之）。
     *
     * <p>只做便宜的形态判断，不在这里查文档计数（那会把一次拾取放大成几十次查询）；
     * 是否真唯一仍由下游（Java 侧 Playwright 引擎计数）裁决。
     */
    function anchorPriority(n, seg) {
        var t = (n.tagName || '').toLowerCase();
        var role = ((n.getAttribute && n.getAttribute('role')) || '').toLowerCase();
        var heading = /^h[1-6]$/.test(t) || t === 'legend' || t === 'caption' || t === 'label'
            || role === 'heading';
        var p = heading ? 0 : 20;
        // 状态型锚点（`[style=""]`、`[data-state="active"]`、`[aria-expanded="true"]`…）最低优先：
        // 它标识的是「当前激活态」，不是区块语义，只在没有任何语义/标题锚点时才该被采用。
        // 判据统一交给 isStateAnchorSeg（属性名 + 空值存在性），不再逐个特判具体形态。
        if (isStateAnchorSeg(seg)) return p + 40;
        if (seg.indexOf('[data-i18n=') === 0) return p;
        if (seg.indexOf('[data-testid=') === 0) return p + 2;
        if (seg.charAt(0) === '#') return p + 4;
        if (seg.indexOf('[aria-label=') === 0) return p + 6;
        return p + 10;
    }

    /**
     * 单个关系节点的事实：只采原始 tag/id/class/语义属性，不按具体值（show/active…）特判。
     * 是否稳定、是否唯一由 Java 侧 SelectorStability + LocatorCounter 裁决。
     */
    function relationFactOf(n) {
        if (!n || n.nodeType !== 1) return null;
        return {
            tag: n.tagName ? n.tagName.toLowerCase() : '',
            id: n.id || '',
            className: (typeof n.className === 'string') ? n.className : '',
            attrs: semanticAttrsOf(n, 10)
        };
    }

    /** 目标的子级兄弟事实（直接 children，最多 8 个），用于 `base:has(> seg)` 唯一性候选。 */
    function childFactsOf(el, maxCount) {
        var out = [];
        if (!el || !el.children) return out;
        for (var i = 0; i < el.children.length && out.length < maxCount; i++) {
            var f = relationFactOf(el.children[i]);
            if (f) out.push(f);
        }
        return out;
    }

    /** 目标的相邻/后继兄弟事实，用于 `base:has(+ seg)` / `base:has(~ seg)` 唯一性候选。 */
    function siblingFactsOf(el) {
        var out = [];
        var p = el && el.previousElementSibling;
        var n = el && el.nextElementSibling;
        var pf = relationFactOf(p), nf = relationFactOf(n);
        if (pf) out.push(pf);
        if (nf) out.push(nf);
        return out;
    }

    /**
     * 容器作用域段：只返回「全文档唯一」的稳定段（#id → tag[稳定属性] → tag[class*=稳定类]）。
     *
     * <p>为什么不直接拼整条祖先链：列表选择器必须能<i>唯一定位到这一个容器</i>，
     * 否则会跨到同类容器里（HSBC 重置密码页有两个 security-question 下拉，不设作用域就是 20 命中）。
     * 找不到唯一段就返回空串 ⇒ 放弃成组（宁可不生成列表，也不生成会点错项的序号）。
     */
    function listScopeSeg(n) {
        var t = n.tagName ? n.tagName.toLowerCase() : '';
        if (!t) return '';
        if (n.id && !isDynamicId(n.id)) {
            var byId = '#' + (window.CSS ? CSS.escape(n.id) : n.id);
            if (uniqueSel(byId)) return byId;
        }
        var attrs = stableAttrs(n);
        for (var i = 0; i < attrs.length && !attrs[i].rand; i++) {
            var s = t + '[' + attrs[i].name + '="' + attrEsc(attrs[i].value) + '"]';
            if (uniqueSel(s)) return s;
        }
        var toks = stableClassTokens((typeof n.className === 'string') ? n.className : '');
        for (var j = 0; j < toks.length; j++) {
            var sc = t + '[class*="' + attrEsc(toks[j]) + '"]';
            if (uniqueSel(sc)) return sc;
        }
        return '';
    }

    /**
     * 列表项成组提示（2026-11-15 用户规则）：ARIA 集合里的一项 ⇒ 应生成 {@code PageElementList}。
     *
     * <p>现场：10 个 {@code li[role=option]} 的可访问名各不相同（"Name a memorable city or country"…），
     * 以 {@code role|name} 为基座的组判定永远不成立，于是点一个选项只得到单元素
     * {@code @Element("#security-question-1_option_4")}，既看不到整组，也无法 {@code get(i)} 按题号取项。
     *
     * <p><b>唯一来源</b>：本函数被两侧共用——CDP 抽取模板（{@code cdp-extract-fn.js#collect}）与
     * 注入侧点击快照（{@code codegen-inject.js#infoOf}）。后者是「点击即导航」元素的唯一存活证据：
     * 旧 DOM 在拾取回查时已销毁，只有点击瞬间算出的组提示还能保住组语义（现场：语言下拉的
     * 3 个 {@code li[role=option]} 各带 {@code dropdown-list-_R_x_-0/1/2}，丢失组提示后只能给每一项硬凑
     * {@code li:has(span[lang="zh-cn"])} 这种依赖内容的单元素选择器）。
     *
     * <p>三条同时成立才给提示（缺一就放弃，退回单元素——组语义错误比"没有组"更糟）：
     * <ol>
     *   <li>目标 role 是集合项（option/listitem/row/cell/tab/treeitem/menuitem…）；</li>
     *   <li>最近的集合容器（listbox/list/grid/table/tablist/tree/menu/ul/ol/table/tbody/select）可唯一分段；</li>
     *   <li>容器内同类项 ≥2，且能算出用户点中项在组内的下标。</li>
     * </ol>
     * 显式 {@code role="option"} 的自定义下拉常被 div 包一层、且混有头/尾节点：按「子节点必须同标签」
     * 判定会漏掉整组。此时按 role 选后代项，下标仍与 Playwright {@code PageElementList.nth} 一致；
     * 隐式角色（ul&gt;li / table&gt;tr）仍只按同标签直接子节点，避免深层后代错位。
     *
     * @return {@code {selector, count, index}} 或 {@code null}
     */
    function listHintOf(x) {
        var ITEM = { option: 1, listitem: 1, row: 1, cell: 1, tab: 1, treeitem: 1, radio: 1,
                     menuitem: 1, menuitemcheckbox: 1, menuitemradio: 1 };
        var role = roleOf(x);
        if (!ITEM[role]) return null;
        var tag = x.tagName ? x.tagName.toLowerCase() : '';
        if (!tag) return null;
        var COLL = { listbox: 1, list: 1, grid: 1, table: 1, tablist: 1, tree: 1, menu: 1,
                     rowgroup: 1, radiogroup: 1 };
        var p = x.parentElement, pr = '', depth = 0, found = false;
        while (p && p.nodeType === 1 && depth < 4) {
            pr = ((p.getAttribute && p.getAttribute('role')) || '').toLowerCase();
            var pt = p.tagName ? p.tagName.toLowerCase() : '';
            if (COLL[pr] || pt === 'ul' || pt === 'ol' || pt === 'table' || pt === 'tbody' || pt === 'select') {
                found = true;
                break;
            }
            p = p.parentElement;
            depth++;
        }
        // 深度耗尽时 p 停在某个普通 div 上（无集合语义）。此前会把它当容器，凭空拼出
        // `#outer [role="option"]` 这种「看起来是整组」的提示，count/index 也只是后代序号——
        // 组语义错误比"没有组"更糟，必须放弃提示退回单元素。
        if (!found || !p || p.nodeType !== 1) return null;
        // 容器自身有显式集合 role 时优先用 [role=...]：比动态 id 前缀（[id^='dropdown-list-']）
        // 更稳定，也不会在 DOM 重建后失配；仅当该 role 选择器和 id/属性都不唯一时才放弃成组。
        var scope = '';
        if (COLL[pr]) {
            var roleScope = '[role="' + attrEsc(pr) + '"]';
            if (uniqueSel(roleScope)) scope = roleScope;
        }
        if (!scope) scope = listScopeSeg(p);
        if (!scope) return null;
        var explicitRole = ((x.getAttribute && x.getAttribute('role')) || '').toLowerCase();
        var rel, suffix;
        if (explicitRole && ITEM[explicitRole]) {
            rel = '[role="' + attrEsc(explicitRole) + '"]';
            suffix = ' ' + rel;
        } else {
            rel = ':scope > ' + tag;
            suffix = ' > ' + tag;
        }
        var items = [];
        try {
            items = p.querySelectorAll ? Array.prototype.slice.call(p.querySelectorAll(rel)) : [];
        } catch (ignore) { return null; }
        var idx = items.indexOf(x);
        if (items.length < 2 || idx < 0) return null;
        return { selector: scope + suffix, count: items.length, index: idx };
    }

/** 祖先事实（比 factsOf 轻）：供 Java 侧 {@code :has()} 作用域与祖先属性前缀使用。 */
    function ancestorFacts(n, path, target) {
        return {
            cssSelector: path,
            id: n.id || '',
            tag: n.tagName ? n.tagName.toLowerCase() : '',
            testid: (n.getAttribute && n.getAttribute('data-testid')) || '',
            // 稳定 class token 是「作用域头」的中间档（Java 侧取第一个稳定 token 拼 `div.page`）：
            // 裸 tag 头 `div:has(标题)` 会命中 html/body/分区容器等所有含该标题的祖先层，
            // 计数必然 > 1 而被丢弃；带上分区容器的 class 才是真作用域。
            // SVG 元素的 className 是 SVGAnimatedString（非字符串），此处按空串处理。
            className: (typeof n.className === 'string') ? n.className : '',
            attrs: semanticAttrsOf(n, 6),
            // 深度 6 / 最多 6 个：4 层时「卡片 > 列表 > 行 > 单元格 > 标题」这类行级锚点采不到，
            // 而 :has() 作用域恰恰依赖这些深层锚点。节点访问上限 200 不变，成本可控。
            // target 作为排除子树传入：父级锚点不得取自目标自身内部（见 descendantAnchorsOf）。
            childAnchors: descendantAnchorsOf(n, 6, 6, target)
        };
    }

/**
     * 祖先链：从近到远的「从该祖先到目标的完整路径」。
     *
     * <p><b>无锚点层改为补位而非整条作废</b>（2026-11-11）：历史上任一层 {@code segOf} 失败即
     * 返回空数组，复杂页面（中间 2~3 层是纯布局 div）因此<strong>一条祖先候选都产不出</strong>，
     * 唯一性降级只能落到绝对 XPath。现在该层用 {@code :nth-of-type} 补位，累计超过
     * {@link MAX_FILLER_LAYERS} 层才停止上溯（<strong>截断而非清空</strong>：已收集的近端路径仍有效）。
     */
    function ancestorChain(el, maxDepth) {
        if (__CODEGEN_ANCESTOR_CACHE__) {
            var byDepth = __CODEGEN_ANCESTOR_CACHE__.get(el);
            if (byDepth && byDepth[maxDepth]) return byDepth[maxDepth];
        }
        var first = segOf(el) || fallbackSeg(el);
        if (!first) return [];
        var chain = [first], out = [], last = '';
        var filler = segOf(el) ? 0 : 1;
        var p = el.parentElement, d = 0;
        while (p && p.nodeType === 1) {
            var seg = segOf(p);
            if (!seg) {
                if (filler >= MAX_FILLER_LAYERS) break;   // 补位超限：截断，保留已有近端路径
                seg = fallbackSeg(p);
                if (!seg) break;
                filler++;
            }
            chain.unshift(seg);
            last = chain.join(' > ');
            if (d < maxDepth) out.push(ancestorFacts(p, last, el));
            p = p.parentElement;
            d++;
        }
        if (d > maxDepth && out.length && last !== out[out.length - 1].cssSelector) {
            out.push({ cssSelector: last, id: '' });
        }
        if (__CODEGEN_ANCESTOR_CACHE__) {
            var slot = __CODEGEN_ANCESTOR_CACHE__.get(el);
            if (!slot) { slot = {}; __CODEGEN_ANCESTOR_CACHE__.set(el, slot); }
            slot[maxDepth] = out;
        }
        return out;
    }
